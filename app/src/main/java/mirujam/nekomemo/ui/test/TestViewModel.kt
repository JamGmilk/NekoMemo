package mirujam.nekomemo.ui.test

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import mirujam.nekomemo.R
import mirujam.nekomemo.data.preferences.TestPreferenceRepository
import mirujam.nekomemo.data.repository.QuestionRepository
import mirujam.nekomemo.domain.model.QuestionType
import mirujam.nekomemo.ui.model.QuestionUiModel
import mirujam.nekomemo.ui.model.ScoreModel
import mirujam.nekomemo.ui.model.UiText
import timber.log.Timber
import javax.inject.Inject
import kotlin.time.Duration.Companion.milliseconds

private const val AUTO_NEXT_DELAY_MS = 300L
private const val QUESTIONS_LOAD_TIMEOUT_MS = 10_000L

data class TestUiState(
    val currentIndex: Int = 0,
    val selectedAnswers: Map<Int, Set<Int>> = emptyMap(),
    val revealedQuestions: Set<Int> = emptySet(),
    val isFinished: Boolean = false,
    val isReviewing: Boolean = false,
    val isLoading: Boolean = true,
    val bankTitle: UiText = UiText.StringResource(R.string.test_mode_title),
    val questions: List<QuestionUiModel> = emptyList()
)

@HiltViewModel
class TestViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val repository: QuestionRepository,
    testPreferenceRepository: TestPreferenceRepository
) : ViewModel() {

    private val bankId: Long = savedStateHandle["bankId"] ?: -1L
    private val questionCount: Int = savedStateHandle["questionCount"] ?: 0
    private val shuffleQuestions: Boolean = savedStateHandle["shuffleQuestions"] ?: false
    private val shuffleOptions: Boolean = savedStateHandle["shuffleOptions"] ?: false

    /**
     * 数据库题目流。初始值为 null，用于区分"尚未从数据库收到结果"与"题库确实为空"，
     * 避免空题库时一直等待非空列表。
     */
    private val rawQuestions: StateFlow<List<QuestionUiModel>?> = repository.getQuestionsForBank(bankId)
        .map { domainQuestions ->
            val models = QuestionUiModel.fromDomainModels(domainQuestions)
            if (shuffleOptions) {
                models.map { model ->
                    if (model.type == QuestionType.SINGLE_CHOICE || model.type == QuestionType.MULTIPLE_CHOICE) {
                        shuffleOptionsForModel(model)
                    } else {
                        model
                    }
                }
            } else {
                models
            }
        }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val directAnswer: StateFlow<Boolean> = testPreferenceRepository.directAnswer
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    val autoNextOnCorrect: StateFlow<Boolean> = testPreferenceRepository.autoNextOnCorrect
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    private var autoNextJob: Job? = null

    private val _uiState = MutableStateFlow(TestUiState())
    val uiState: StateFlow<TestUiState> = _uiState.asStateFlow()

    /** 按测试配置生成题目列表：可选打乱，并截取用户选择的数量。 */
    private fun buildTestQuestions(models: List<QuestionUiModel>): List<QuestionUiModel> {
        val base = if (shuffleQuestions) models.shuffled() else models
        return if (questionCount in 1 until base.size) base.take(questionCount) else base
    }

    init {
        viewModelScope.launch {
            val bank = repository.getBankById(bankId)
            _uiState.update { it.copy(bankTitle = bank?.title?.let(UiText::DynamicString) ?: UiText.StringResource(R.string.test_mode_title)) }
        }

        viewModelScope.launch {
            try {
                val models = withTimeout(QUESTIONS_LOAD_TIMEOUT_MS.milliseconds) {
                    rawQuestions.filterNotNull().first()
                }
                val finalQuestions = buildTestQuestions(models)
                _uiState.update { it.copy(isLoading = false, questions = finalQuestions) }
            } catch (e: Exception) {
                Timber.e(e, "Error loading questions for test")
                _uiState.update { it.copy(isLoading = false) }
            }
        }
    }

    fun toggleAnswer(questionIndex: Int, optionIndex: Int, isSingleChoice: Boolean = false) {
        val shouldReveal = directAnswer.value
        _uiState.update { state ->
            val current = state.selectedAnswers[questionIndex] ?: emptySet()
            val newSet = if (optionIndex in current) {
                current - optionIndex
            } else if (isSingleChoice) {
                setOf(optionIndex)
            } else {
                current + optionIndex
            }
            state.copy(selectedAnswers = state.selectedAnswers.toMutableMap().apply { this[questionIndex] = newSet })
        }
        if (shouldReveal && isSingleChoice) {
            revealAnswer(questionIndex)
        }
    }

    fun revealAnswer(questionIndex: Int) {
        _uiState.update { it.copy(revealedQuestions = it.revealedQuestions + questionIndex) }
        scheduleAutoNextIfCorrect(questionIndex)
    }

    private fun scheduleAutoNextIfCorrect(questionIndex: Int) {
        autoNextJob?.cancel()
        if (!autoNextOnCorrect.value) return
        val state = _uiState.value
        // 复习模式只查看答案，不应自动跳题
        if (state.isReviewing) return
        val question = state.questions.getOrNull(questionIndex) ?: return
        val selected = state.selectedAnswers[questionIndex]
        if (selected.isNullOrEmpty()) return
        if (selected != question.correctIndices.toSet()) return
        autoNextJob = viewModelScope.launch {
            delay(AUTO_NEXT_DELAY_MS.milliseconds)
            nextQuestion(state.questions.size)
        }
    }

    fun nextQuestion(total: Int) {
        autoNextJob?.cancel()
        _uiState.update { state ->
            if (state.currentIndex < total - 1) state.copy(currentIndex = state.currentIndex + 1) else state
        }
    }

    fun previousQuestion() {
        autoNextJob?.cancel()
        _uiState.update { state ->
            if (state.currentIndex > 0) state.copy(currentIndex = state.currentIndex - 1) else state
        }
    }

    fun finishTest() {
        autoNextJob?.cancel()
        _uiState.update { it.copy(isFinished = true) }
    }

    fun startReview() {
        _uiState.update { it.copy(isReviewing = true, currentIndex = 0) }
    }

    fun exitReview() {
        _uiState.update { it.copy(isReviewing = false) }
    }

    fun resetTest() {
        autoNextJob?.cancel()
        val finalQuestions = buildTestQuestions(rawQuestions.value ?: emptyList())
        _uiState.update {
            it.copy(
                selectedAnswers = emptyMap(),
                revealedQuestions = emptySet(),
                currentIndex = 0,
                isFinished = false,
                isReviewing = false,
                questions = finalQuestions
            )
        }
    }

    fun calculateScore(questions: List<QuestionUiModel>): ScoreModel {
        return ScoreModel.calculate(questions, _uiState.value.selectedAnswers)
    }

    private fun shuffleOptionsForModel(model: QuestionUiModel): QuestionUiModel {
        // 用下标置换保证答案映射正确：选项文本重复时 indexOf 会映射到错误位置
        val permutation = model.options.indices.shuffled()
        val shuffledOptions = permutation.map { model.options[it] }
        val newCorrectIndices = permutation.indices.filter { position ->
            permutation[position] in model.correctIndices
        }
        return model.copy(options = shuffledOptions, correctIndices = newCorrectIndices)
    }
}

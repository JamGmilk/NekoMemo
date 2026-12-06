package mirujam.nekomemo.ui.settings

import android.content.ContentResolver
import android.net.Uri
import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mirujam.nekomemo.BuildConfig
import mirujam.nekomemo.R
import mirujam.nekomemo.domain.model.Category
import mirujam.nekomemo.data.preferences.TestPreferenceRepository
import mirujam.nekomemo.data.preferences.ThemeMode
import mirujam.nekomemo.data.preferences.ThemePreferenceRepository
import mirujam.nekomemo.data.repository.CategoryRepository
import mirujam.nekomemo.data.repository.QuestionRepository
import mirujam.nekomemo.ui.fetcher.FetcherViewModel
import mirujam.nekomemo.ui.model.UiText
import mirujam.nekomemo.ui.shared.SharedDataStore
import org.json.JSONObject
import timber.log.Timber
import java.net.HttpURLConnection
import java.net.URL
import java.text.Collator
import java.util.Locale
import javax.inject.Inject

sealed class CategoryOperationResult {
    data class Added(val name: String) : CategoryOperationResult()
    data class Renamed(val name: String) : CategoryOperationResult()
    data class Deleted(val name: String) : CategoryOperationResult()
    data class Error(val message: UiText) : CategoryOperationResult()
}

sealed class LoadLocalHtmlResult {
    data object Success : LoadLocalHtmlResult()
    data object Empty : LoadLocalHtmlResult()
    data class TooLarge(val sizeBytes: Int) : LoadLocalHtmlResult()
    data object ReadFailed : LoadLocalHtmlResult()
}

sealed class UpdateCheckResult {
    data class UpdateAvailable(val version: String, val url: String) : UpdateCheckResult()
    data object UpToDate : UpdateCheckResult()
    data object Error : UpdateCheckResult()
}

private fun categoryErrorMessage(@StringRes resId: Int, vararg args: Any): CategoryOperationResult.Error =
    CategoryOperationResult.Error(UiText.StringResource(resId, arrayOf(*args)))

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val repository: QuestionRepository,
    private val categoryRepository: CategoryRepository,
    private val themePreferenceRepository: ThemePreferenceRepository,
    private val testPreferenceRepository: TestPreferenceRepository,
    private val sharedDataStore: SharedDataStore
) : ViewModel() {

    val bankCount: StateFlow<Int> = repository.getBankCount()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    val totalQuestionCount: StateFlow<Int> = repository.getTotalQuestionCount()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    val themeMode: StateFlow<ThemeMode> = themePreferenceRepository.themeMode
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), ThemeMode.SYSTEM)

    val directAnswer: StateFlow<Boolean> = testPreferenceRepository.directAnswer
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    val autoNextOnCorrect: StateFlow<Boolean> = testPreferenceRepository.autoNextOnCorrect
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    val categories: StateFlow<List<Category>> = categoryRepository.getAllCategories()
        .map { list -> sortCategoriesWithGeneralFirst(list) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val bankCountsByCategory: StateFlow<Map<Long, Int>> = categoryRepository.getBankCountsByCategory()
        .map { list -> list.associate { it.categoryId to it.count } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    private val _categoryError = MutableStateFlow<UiText?>(null)
    val categoryError: StateFlow<UiText?> = _categoryError.asStateFlow()

    private val _categoryEvent = Channel<CategoryOperationResult>(Channel.BUFFERED)
    val categoryEvent = _categoryEvent.receiveAsFlow()

    private val _isCheckingUpdate = MutableStateFlow(false)
    val isCheckingUpdate: StateFlow<Boolean> = _isCheckingUpdate.asStateFlow()

    private val _updateCheckResult = Channel<UpdateCheckResult>(Channel.BUFFERED)
    val updateCheckResult = _updateCheckResult.receiveAsFlow()

    init {
        viewModelScope.launch {
            categoryRepository.ensureDefaultCategory()
        }
    }

    fun setThemeMode(mode: ThemeMode) {
        viewModelScope.launch {
            themePreferenceRepository.setThemeMode(mode)
        }
    }

    fun setDirectAnswer(enabled: Boolean) {
        viewModelScope.launch {
            testPreferenceRepository.setDirectAnswer(enabled)
        }
    }

    fun setAutoNextOnCorrect(enabled: Boolean) {
        viewModelScope.launch {
            testPreferenceRepository.setAutoNextOnCorrect(enabled)
        }
    }

    fun clearAllData() {
        viewModelScope.launch {
            repository.deleteAllData()
        }
    }

    /** 检查 GitHub 上的最新 release，结果通过 [updateCheckResult] 下发。 */
    fun checkForUpdate() {
        if (_isCheckingUpdate.value) return
        viewModelScope.launch {
            _isCheckingUpdate.value = true
            val result = withContext(Dispatchers.IO) {
                val release = fetchLatestRelease()
                when {
                    release == null -> UpdateCheckResult.Error
                    compareVersions(release.first, BuildConfig.VERSION_NAME) > 0 ->
                        UpdateCheckResult.UpdateAvailable(release.first, release.second)
                    else -> UpdateCheckResult.UpToDate
                }
            }
            _isCheckingUpdate.value = false
            _updateCheckResult.send(result)
        }
    }

    /** 返回 (tag_name, html_url)，失败返回 null。 */
    private fun fetchLatestRelease(): Pair<String, String>? {
        var connection: HttpURLConnection? = null
        return try {
            val url = URL(GITHUB_LATEST_RELEASE_URL)
            connection = url.openConnection() as HttpURLConnection
            connection.requestMethod = "GET"
            connection.connectTimeout = 10_000
            connection.readTimeout = 10_000
            connection.setRequestProperty("Accept", "application/vnd.github+json")
            connection.setRequestProperty("User-Agent", "NekoMemo")
            if (connection.responseCode != HttpURLConnection.HTTP_OK) return null
            val body = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val json = JSONObject(body)
            val tag = json.optString("tag_name").orEmpty()
            val htmlUrl = json.optString("html_url").orEmpty()
            if (tag.isBlank() || htmlUrl.isBlank()) null else tag to htmlUrl
        } catch (e: Exception) {
            Timber.w(e, "checkForUpdate: failed to fetch latest release")
            null
        } finally {
            connection?.disconnect()
        }
    }

    /** 比较两个语义化版本字符串，忽略前导 v/V。返回 a 与 b 的比较结果。 */
    private fun compareVersions(a: String, b: String): Int {
        fun toParts(version: String): List<Int> = version
            .trim()
            .trimStart('v', 'V')
            .split('.')
            .map { part -> part.takeWhile { it.isDigit() }.toIntOrNull() ?: 0 }

        val partsA = toParts(a)
        val partsB = toParts(b)
        val length = maxOf(partsA.size, partsB.size)
        for (i in 0 until length) {
            val x = partsA.getOrElse(i) { 0 }
            val y = partsB.getOrElse(i) { 0 }
            if (x != y) return x.compareTo(y)
        }
        return 0
    }

    /** 调试用：把从本地文件读取的 HTML 交给 Fetcher 流程解析。 */
    fun setPendingLocalHtml(html: String) {
        sharedDataStore.setPendingLocalHtml(html)
    }

    /**
     * 调试用：读取本地 HTML 文件，校验后写入 SharedDataStore，交由 Fetcher 流程解析。
     * 在 IO 线程执行，避免阻塞主线程。
     */
    suspend fun loadLocalHtml(contentResolver: ContentResolver, uri: Uri): LoadLocalHtmlResult {
        return withContext(Dispatchers.IO) {
            try {
                val html = contentResolver.openInputStream(uri)
                    ?.bufferedReader(Charsets.UTF_8)
                    ?.use { it.readText() }
                    ?: return@withContext LoadLocalHtmlResult.ReadFailed

                when {
                    html.isBlank() -> LoadLocalHtmlResult.Empty
                    html.length > FetcherViewModel.MAX_HTML_SIZE -> LoadLocalHtmlResult.TooLarge(html.length)
                    else -> {
                        setPendingLocalHtml(html)
                        LoadLocalHtmlResult.Success
                    }
                }
            } catch (e: Exception) {
                Timber.w(e, "loadLocalHtml: failed to read uri=$uri")
                LoadLocalHtmlResult.ReadFailed
            }
        }
    }

    fun addCategory(name: String) {
        val trimmedName = name.trim()
        if (trimmedName.isBlank()) {
            val err = categoryErrorMessage(R.string.settings_category_empty_name)
            _categoryError.value = err.message
            viewModelScope.launch {
                _categoryEvent.send(err)
            }
            return
        }
        viewModelScope.launch {
            val result = categoryRepository.addCategory(trimmedName)
            result.onSuccess {
                _categoryError.value = null
                _categoryEvent.send(CategoryOperationResult.Added(trimmedName))
            }.onFailure { error ->
                val err = error.toCategoryError()
                _categoryError.value = err.message
                _categoryEvent.send(err)
            }
        }
    }

    fun renameCategory(categoryId: Long, newName: String) {
        val trimmedNewName = newName.trim()
        if (trimmedNewName.isBlank()) {
            val err = categoryErrorMessage(R.string.settings_category_empty_name)
            _categoryError.value = err.message
            viewModelScope.launch {
                _categoryEvent.send(err)
            }
            return
        }
        viewModelScope.launch {
            val result = categoryRepository.renameCategory(categoryId, trimmedNewName)
            result.onSuccess {
                _categoryError.value = null
                _categoryEvent.send(CategoryOperationResult.Renamed(trimmedNewName))
            }.onFailure { error ->
                val err = error.toCategoryError()
                _categoryError.value = err.message
                _categoryEvent.send(err)
            }
        }
    }

    fun deleteCategory(categoryId: Long) {
        viewModelScope.launch {
            val category = categoryRepository.getCategoryById(categoryId)
            val oldName = category?.name ?: ""
            val result = categoryRepository.deleteCategory(categoryId)
            result.onSuccess {
                _categoryError.value = null
                _categoryEvent.send(CategoryOperationResult.Deleted(oldName))
            }.onFailure { error ->
                val err = error.toCategoryError()
                _categoryError.value = err.message
                _categoryEvent.send(err)
            }
        }
    }

    fun clearCategoryError() {
        _categoryError.value = null
    }

    private fun Throwable.toCategoryError(): CategoryOperationResult.Error {
        val message = this.message.orEmpty()
        @StringRes val resId = when {
            message.contains("default category", ignoreCase = true) -> R.string.settings_delete_category_default_error
            message.contains("existing banks", ignoreCase = true) -> R.string.settings_delete_category_error
            message.contains("reserved", ignoreCase = true) -> R.string.settings_category_reserved_name
            message.contains("already exists", ignoreCase = true) -> R.string.settings_category_name_exists
            message.contains("not found", ignoreCase = true) -> R.string.settings_category_name_exists
            else -> R.string.settings_category_name_exists
        }
        return categoryErrorMessage(resId)
    }

    // Collator 依赖系统语言，语言切换后需重建；按 Locale 缓存避免重复创建。
    private var collatorLocale: Locale? = null
    private var collator: Collator? = null

    private fun categoryNameComparator(): Comparator<Category> {
        val locale = Locale.getDefault()
        if (collatorLocale != locale || collator == null) {
            collator = Collator.getInstance(locale).apply { strength = Collator.PRIMARY }
            collatorLocale = locale
        }
        val current = collator!!
        return Comparator { a, b -> current.compare(a.name, b.name) }
    }

    private fun sortCategoriesWithGeneralFirst(list: List<Category>): List<Category> {
        val (general, others) = list.partition { it.isDefault }
        return general + others.sortedWith(categoryNameComparator())
    }

    companion object {
        private const val GITHUB_LATEST_RELEASE_URL =
            "https://api.github.com/repos/JamGmilk/NekoMemo/releases/latest"
    }
}

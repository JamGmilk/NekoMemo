package mirujam.nekomemo.domain.usecase

import mirujam.nekomemo.domain.model.ExtractedQuestion
import mirujam.nekomemo.domain.model.ExtractedQuestionBank
import mirujam.nekomemo.domain.model.QuestionType
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import timber.log.Timber

import javax.inject.Inject

class HtmlParserUseCase @Inject constructor() {

    companion object {
        private val NUMBER_PREFIX_REGEX = Regex("^\\d+\\.\\s*")
        private val LETTER_PREFIX_REGEX = Regex("^[A-Ha-h]\\.\\s*")
        private val CORRECT_ANSWER_REGEX = Regex("正确答案[:\\s]*([A-Ha-h]+)")
        private val LETTER_REGEX = Regex("[A-Ha-h]")
    }

    /**
     * 解析作业 HTML。
     * @param useStudentAnswerAsFallback 当页面未公布正确答案时，是否使用"我的答案"(stuAnswerContent)作为正确答案回退。
     *                                   首次解析应传 false，以便统计 missingCorrectAnswerCount 交由 UI 提示用户确认；
     *                                   用户确认后再传 true 重新解析。
     */
    fun parse(html: String, useStudentAnswerAsFallback: Boolean = false): ExtractedQuestionBank {
        Timber.d("Starting parse, HTML length: ${html.length}, useStudentAnswerAsFallback=$useStudentAnswerAsFallback")
        val startTime = System.currentTimeMillis()

        val doc: Document = try {
            Jsoup.parse(html)
        } catch (e: Exception) {
            Timber.e(e, "Failed to parse HTML")
            return ExtractedQuestionBank("", emptyList())
        }

        val bankName = doc.select("h2.mark_title").text().trim()
        Timber.d("Bank name: '$bankName'")

        val questionDivs = doc.select("div.questionLi")
        val totalQuestions = questionDivs.size
        Timber.d("Found $totalQuestions question div(s)")

        if (totalQuestions == 0) {
            Timber.w("No questions found!")
            return ExtractedQuestionBank(bankName, emptyList())
        }

        val questions = mutableListOf<ExtractedQuestion>()
        var skippedCount = 0
        var missingCorrectAnswerCount = 0
        var processedCount = 0

        for ((index, div) in questionDivs.withIndex()) {
            try {
                when (val type = parseQuestionType(div, useStudentAnswerAsFallback)) {
                    QuestionType.SINGLE_CHOICE, QuestionType.MULTIPLE_CHOICE, QuestionType.TRUE_FALSE -> {
                        val content = ExtractedQuestion.sanitizeContent(parseQuestionContent(div))
                        val options = parseOptions(div)
                        val correctAnswer = parseCorrectAnswer(div, useStudentAnswerAsFallback)
                        val correctIndices = answerToIndices(correctAnswer, options)

                        when {
                            content.isNotBlank() && options.isNotEmpty() && correctIndices.isNotEmpty() -> {
                                questions.add(
                                    ExtractedQuestion(
                                        type = type,
                                        content = content,
                                        options = options,
                                        correctAnswer = correctAnswer,
                                        correctIndices = correctIndices
                                    )
                                )
                                processedCount++
                            }
                            // 有题目和选项、但没有正确答案（作业未公布答案）
                            content.isNotBlank() && options.isNotEmpty() -> {
                                missingCorrectAnswerCount++
                            }
                            else -> {
                                skippedCount++
                            }
                        }
                    }
                    QuestionType.FILL_BLANK -> {
                        val content = ExtractedQuestion.sanitizeContent(parseQuestionContent(div))
                        val fillAnswers = parseFillBlankAnswers(div)
                        val correctAnswer = fillAnswers.joinToString("; ")

                        if (content.isNotBlank() && fillAnswers.isNotEmpty()) {
                            questions.add(
                                ExtractedQuestion(
                                    type = type,
                                    content = content,
                                    options = fillAnswers,
                                    correctAnswer = correctAnswer,
                                    correctIndices = fillAnswers.indices.toList()
                                )
                            )
                            processedCount++
                        } else {
                            skippedCount++
                        }
                    }
                    QuestionType.SHORT_ANSWER -> {
                        val content = ExtractedQuestion.sanitizeContent(parseQuestionContent(div))
                        val answerText = parseShortAnswerText(div)

                        if (content.isNotBlank() && answerText.isNotBlank()) {
                            questions.add(
                                ExtractedQuestion(
                                    type = type,
                                    content = content,
                                    options = listOf(answerText),
                                    correctAnswer = answerText,
                                    correctIndices = listOf(0)
                                )
                            )
                            processedCount++
                        } else {
                            skippedCount++
                        }
                    }
                }
            } catch (e: Exception) {
                Timber.w("Error parsing question $index: ${e.message}")
                skippedCount++
            }

            if (index % 50 == 0 && index > 0) {
                Timber.d("Progress: $index/$totalQuestions processed")
            }
        }

        val elapsed = System.currentTimeMillis() - startTime
        Timber.d("Parse complete in ${elapsed}ms. Valid: $processedCount/$totalQuestions, Missing correct answer: $missingCorrectAnswerCount, Skipped: $skippedCount")

        return ExtractedQuestionBank(
            name = bankName,
            questions = questions,
            skippedCount = skippedCount,
            missingCorrectAnswerCount = missingCorrectAnswerCount
        )
    }

    private fun parseQuestionType(div: org.jsoup.nodes.Element, useStudentAnswerAsFallback: Boolean): QuestionType {
        val typeSpan = div.select("span.colorShallow").first()
        val typeText = typeSpan?.text()?.trim() ?: return inferTypeFromStructure(div, useStudentAnswerAsFallback)
        return when {
            typeText.contains("单选题") -> QuestionType.SINGLE_CHOICE
            typeText.contains("多选题") -> QuestionType.MULTIPLE_CHOICE
            typeText.contains("判断题") -> QuestionType.TRUE_FALSE
            typeText.contains("填空题") -> QuestionType.FILL_BLANK
            typeText.contains("简答题") -> QuestionType.SHORT_ANSWER
            else -> inferTypeFromStructure(div, useStudentAnswerAsFallback)
        }
    }

    /**
     * 当 HTML 中没有明确的题型标识时，从数据结构推断题型：
     * - 有 dl.mark_fill（填空答案区）→ 填空题
     * - 正确答案有多个字母 → 多选题
     * - 正确答案只有一个字母 → 单选题
     */
    private fun inferTypeFromStructure(div: org.jsoup.nodes.Element, useStudentAnswerAsFallback: Boolean): QuestionType {
        // 有填空答案区 → 填空题
        if (div.select("dl.mark_fill dd.rightAnswerContent").isNotEmpty()) {
            return QuestionType.FILL_BLANK
        }
        // 从正确答案推断：多个字母才是多选题，避免把“正确/错误”等中文答案误判为多选
        val correctAnswer = parseCorrectAnswer(div, useStudentAnswerAsFallback)
        if (lettersToIndices(correctAnswer).size > 1) {
            return QuestionType.MULTIPLE_CHOICE
        }
        return QuestionType.SINGLE_CHOICE
    }

    private fun parseQuestionContent(div: org.jsoup.nodes.Element): String {
        val contentSpan = div.select("span.qtContent").first()
        if (contentSpan != null) {
            return contentSpan.text().trim()
        }

        val h3 = div.select("h3.mark_name").first() ?: return ""
        val typeSpan = h3.select("span.colorShallow").first()
        if (typeSpan != null) {
            val fullText = h3.text().trim()
            val typeText = typeSpan.text().trim()
            val contentStart = fullText.indexOf(typeText)
            if (contentStart >= 0) {
                val afterType = fullText.substring(contentStart + typeText.length).trim()
                return NUMBER_PREFIX_REGEX.replace(afterType, "").trim()
            }
        }
        return h3.text().trim()
    }

    private fun parseOptions(div: org.jsoup.nodes.Element): List<String> {
        val optionLis = div.select("ul.mark_letter li")
        if (optionLis.isNotEmpty()) {
            return optionLis.mapNotNull { li ->
                val text = li.text().trim()
                val cleanText = LETTER_PREFIX_REGEX.replace(text, "")
                cleanText.takeIf { it.isNotBlank() }
            }
        }

        val answerDivs = div.select("div.stem_answer div.answerBg")
        if (answerDivs.isNotEmpty()) {
            return answerDivs.mapNotNull { answerDiv ->
                try {
                    val textDiv = answerDiv.select("div.answer_p").first()
                    val text = textDiv?.text()?.trim() ?: ""
                    val cleanText = LETTER_PREFIX_REGEX.replace(text, "")
                    cleanText.takeIf { it.isNotBlank() }
                } catch (e: Exception) {
                    Timber.w(e, "Failed to parse answer div")
                    null
                }
            }
        }

        return emptyList()
    }

    private fun parseCorrectAnswer(div: org.jsoup.nodes.Element, useStudentAnswerAsFallback: Boolean): String {
        // 优先查找正确答案标注
        val correctSpan = div.select("span.rightAnswerContent").first()
        if (correctSpan != null) {
            return correctSpan.text().trim()
        }

        val greenSpan = div.select("span.colorGreen").first()
        if (greenSpan != null) {
            val text = greenSpan.text().trim()
            val match = CORRECT_ANSWER_REGEX.find(text)
            if (match != null) {
                return match.groupValues[1].uppercase()
            }
            val letterMatch = LETTER_REGEX.find(text)
            if (letterMatch != null) {
                return letterMatch.value.uppercase()
            }
        }

        // 回退：某些作业查看页不公布正确答案，只显示学生答案（我的答案）。
        // 仅在用户确认后（useStudentAnswerAsFallback=true）才使用学生答案作为正确答案。
        if (useStudentAnswerAsFallback) {
            val stuAnswerSpan = div.select("span.stuAnswerContent").first()
            if (stuAnswerSpan != null) {
                val text = stuAnswerSpan.text().trim()
                if (text.isNotBlank()) {
                    Timber.d("parseCorrectAnswer: 未找到正确答案元素，使用学生答案作为回退: '$text'")
                    return text.uppercase()
                }
            }
        }

        return ""
    }

    private fun parseFillBlankAnswers(div: org.jsoup.nodes.Element): List<String> {
        val rightAnswerDds = div.select("dl.mark_fill dd.rightAnswerContent")
        if (rightAnswerDds.isNotEmpty()) {
            return rightAnswerDds.mapNotNull { dd ->
                val text = dd.text().trim()
                    .replace(Regex("^\\(\\d+\\)\\s*"), "")
                text.takeIf { it.isNotBlank() }
            }
        }
        return emptyList()
    }

    /**
     * 解析简答题答案文本
     * 简答题答案可能位于 dd.rightAnswerContent（非填空题区域）、span.rightAnswerContent 或 div.answer_p 中
     */
    private fun parseShortAnswerText(div: org.jsoup.nodes.Element): String {
        // 排除填空题区域，查找简答题答案
        val shortAnswerDds = div.select("dd.rightAnswerContent").filter { dd ->
            dd.parents().none { it.hasClass("mark_fill") }
        }
        if (shortAnswerDds.isNotEmpty()) {
            val text = shortAnswerDds.mapNotNull { dd ->
                dd.text().trim()
                    .replace(Regex("^\\(\\d+\\)\\s*"), "")
                    .takeIf { it.isNotBlank() }
            }.joinToString("; ")
            if (text.isNotBlank()) return text
        }

        // 尝试 span.rightAnswerContent（完整文本）
        val answerSpan = div.select("span.rightAnswerContent").first()
        if (answerSpan != null) {
            val text = answerSpan.text().trim()
            if (text.isNotBlank()) return text
        }

        // 尝试 div.answer_p
        val answerDivs = div.select("div.answer_p")
        if (answerDivs.isNotEmpty()) {
            val text = answerDivs.map { it.text().trim() }
                .filter { it.isNotBlank() }
                .joinToString("; ")
            if (text.isNotBlank()) return text
        }

        return ""
    }

    private fun lettersToIndices(letters: String): List<Int> {
        if (letters.isBlank()) return emptyList()
        return letters.mapNotNull { ch ->
            val index = "ABCDEFGH".indexOf(ch.uppercaseChar())
            if (index >= 0) index else null
        }
    }

    /**
     * 将正确答案转换为选项索引：
     * 1. 优先按 A–H 字母解析，并过滤越界索引；
     * 2. 字母解析失败时（如判断题的“正确/错误”），按选项文本匹配；
     * 3. 仍无法匹配则返回空列表，调用方会将其视为“未公布正确答案”，不会带着空答案入库。
     */
    private fun answerToIndices(correctAnswer: String, options: List<String>): List<Int> {
        val letterIndices = lettersToIndices(correctAnswer).filter { it in options.indices }
        if (letterIndices.isNotEmpty() || correctAnswer.isBlank()) return letterIndices

        val answer = correctAnswer.trim()
        val matchedIndex = options.indexOfFirst { option ->
            option.contains(answer, ignoreCase = true) || answer.contains(option, ignoreCase = true)
        }
        return if (matchedIndex >= 0) listOf(matchedIndex) else emptyList()
    }

    fun decodeHtmlFromJs(raw: String?): String {
        if (raw == null) {
            Timber.w("decodeHtmlFromJs: input is null")
            return ""
        }
        
        if (raw.isBlank()) {
            Timber.w("decodeHtmlFromJs: input is blank")
            return ""
        }
        
        val trimmedInput = raw.trim()
        
        return try {
            val decoded = org.json.JSONObject("{\"v\":$trimmedInput}").getString("v")
            
            if (decoded.isBlank()) {
                Timber.w("decodeHtmlFromJs: decoded result is blank for input length=${trimmedInput.length}")
                return ""
            }
            
            Timber.d("decodeHtmlFromJs: successfully decoded ${decoded.length} chars from input ${trimmedInput.length} chars")
            decoded
        } catch (e: org.json.JSONException) {
            Timber.e(e, "decodeHtmlFromJs: JSON parsing failed for input (length=${trimmedInput.length}, preview=${trimmedInput.take(100)})")
            
            try {
                val fallbackDecoded = raw.replace("\\\"", "\"")
                    .replace("\\'", "'")
                    .replace("\\n", "\n")
                    .replace("\\t", "\t")
                    .replace("\\\\", "\\")
                
                if (fallbackDecoded != raw) {
                    Timber.d("decodeHtmlFromJs: fallback decoding succeeded, result length=${fallbackDecoded.length}")
                    fallbackDecoded
                } else {
                    Timber.w("decodeHtmlFromJs: both JSON and fallback decoding failed, returning sanitized input")
                    raw.take(10000)
                }
            } catch (e2: Exception) {
                Timber.e(e2, "decodeHtmlFromJs: fallback decoding also failed")
                raw.take(10000)
            }
        } catch (e: Exception) {
            Timber.e(e, "decodeHtmlFromJs: unexpected error for input (length=${raw.length})")
            raw.take(10000)
        }
    }
}

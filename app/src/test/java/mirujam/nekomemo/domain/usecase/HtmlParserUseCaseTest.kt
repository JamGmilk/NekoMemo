package mirujam.nekomemo.domain.usecase

import mirujam.nekomemo.domain.model.QuestionType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import timber.log.Timber
import java.io.File

/**
 * 本地解析工具 + 回归测试。
 *
 * 当"工具"用：丢一个 HTML 文件，打印解析结果，方便肉眼核对是否解析正确。
 *   gradlew :app:testDebugUnitTest --tests "*HtmlParserUseCaseTest.parseAndPrint" -Dhtml.path=D:\Downloads\default.html
 *
 * 不传 -Dhtml.path 时，默认读取 src/test/resources/sample.html（内置样本）。
 */
class HtmlParserUseCaseTest {

    @Before
    fun setup() {
        if (Timber.treeCount == 0) {
            // 本地 JVM 没有 android.util.Log，把 Timber 日志重定向到 stdout 方便调试
            Timber.plant(object : Timber.Tree() {
                override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
                    println("[${tag ?: "Timber"}] $message")
                    t?.printStackTrace()
                }
            })
        }
    }

    private fun resolveHtmlFile(): File {
        val prop = System.getProperty("html.path")
        if (!prop.isNullOrBlank()) {
            val f = File(prop)
            require(f.exists() && f.isFile) { "html.path 指向的文件不存在: $prop" }
            return f
        }
        // 回退到内置样本
        val url = javaClass.classLoader?.getResource("sample.html")
            ?: throw IllegalStateException(
                "未找到 HTML：请通过 -Dhtml.path=<文件路径> 指定，或在 src/test/resources/ 放置 sample.html"
            )
        return File(url.toURI())
    }

    private fun printResult(label: String, bank: mirujam.nekomemo.domain.model.ExtractedQuestionBank) {
        println("\n===== $label =====")
        println("bankName = '${bank.name}'")
        println("questions=${bank.questions.size}  missingCorrectAnswer=${bank.missingCorrectAnswerCount}  skipped=${bank.skippedCount}")
        bank.questions.forEachIndexed { i, q ->
            println("  Q${i + 1} [${q.type}]  correctAnswer='${q.correctAnswer}'  indices=${q.correctIndices}")
            println("      content: ${q.content.take(70)}")
            q.options.forEachIndexed { oi, o -> println("      ${'A' + oi}. ${o.take(50)}") }
        }
    }

    /** 工具方法：解析并打印，便于肉眼核对 */
    @Test
    fun parseAndPrint() {
        val html = resolveHtmlFile().readText(Charsets.UTF_8)
        val parser = HtmlParserUseCase()

        println("解析文件: ${resolveHtmlFile().absolutePath}  (HTML 长度=${html.length})")

        printResult("fallback=false（首次解析，统计未公布答案数）", parser.parse(html, useStudentAnswerAsFallback = false))
        printResult("fallback=true（用我的答案回退）", parser.parse(html, useStudentAnswerAsFallback = true))
    }

    /** 回归：内置样本在不回退时，应识别出未公布正确答案的题目（issue #7） */
    @Test
    fun sampleHtml_fallbackFalse_reportsMissingCorrectAnswers() {
        val html = File(javaClass.classLoader!!.getResource("sample.html")!!.toURI()).readText(Charsets.UTF_8)
        val result = HtmlParserUseCase().parse(html, useStudentAnswerAsFallback = false)

        // 样本 3 题：Q1 有正确答案，Q2/Q3 只有我的答案
        assertEquals("有正确答案的题应被解析", 1, result.questions.size)
        assertEquals("未公布正确答案的题数", 2, result.missingCorrectAnswerCount)
        assertEquals("应触发对话框条件", true, result.missingCorrectAnswerCount > 0)
    }

    /** 回归：启用回退后，仅有我的答案的题也应被解析出来 */
    @Test
    fun sampleHtml_fallbackTrue_usesStudentAnswers() {
        val html = File(javaClass.classLoader!!.getResource("sample.html")!!.toURI()).readText(Charsets.UTF_8)
        val result = HtmlParserUseCase().parse(html, useStudentAnswerAsFallback = true)

        assertEquals("回退后全部 3 题应被解析", 3, result.questions.size)
        assertEquals("回退后不应再有缺答案题", 0, result.missingCorrectAnswerCount)

        val q2 = result.questions.find { it.type == QuestionType.MULTIPLE_CHOICE }!!
        assertEquals("多选题应使用我的答案 AD", "AD", q2.correctAnswer)
        assertEquals("AD 应映射到索引 [0,3]", listOf(0, 3), q2.correctIndices)

        val singles = result.questions.filter { it.type == QuestionType.SINGLE_CHOICE }
        val q3 = singles.single { it.correctAnswer == "B" }
        assertTrue("Q3 选项数应为 2", q3.options.size == 2)
    }
}

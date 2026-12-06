package mirujam.nekomemo.ui.fetcher

import mirujam.nekomemo.ui.model.UiText

data class FetcherUiState(
    val isParsing: Boolean = false,
    val parseResult: UiText? = null,
    val currentUrl: String = "https://i.chaoxing.com",
    val urlInput: String = "https://i.chaoxing.com",
    val navigateToExtract: Boolean = false,
    val extractedJson: String? = null,
    /** 是否显示"未找到正确答案，是否使用我的答案"确认对话框 */
    val showFallbackDialog: Boolean = false,
    /** 对话框中展示的缺少正确答案的题目数量 */
    val fallbackMissingCount: Int = 0,
    /** 是否为调试用本地 HTML 模式（隐藏 WebView，直接解析本地文件） */
    val isLocalMode: Boolean = false
)

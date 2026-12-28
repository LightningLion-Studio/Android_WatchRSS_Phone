package com.lightningstudio.watchrss.phone.data.importer

/** Mirrors WatchRSS_Backend `rss::placeholder`: a standalone WAF/loading status, never a news story. */
object WafPlaceholder {
    private val STATUS = setOf(
        "正在加载", "页面加载中", "正在加载，请稍候", "正在加载，请稍后",
        "请完成安全验证", "请先完成验证", "正在检测当前网络环境，请耐心等待"
    )
    private val LATIN = setOf(
        "justamoment", "pleasewait", "loading", "checkingyourbrowser",
        "pleaseenablejavascriptandcookiestocontinue", "verifyyouarehuman"
    )
    private val WHITESPACE = Regex("\\s+")
    private val TRAILING = Regex("[.…。!！]+$")

    fun matches(text: String): Boolean {
        if (text.toByteArray(Charsets.UTF_8).size > 1536) return false
        val compact = text.replace(WHITESPACE, "").replace(TRAILING, "")
        val status = compact.removePrefix("火山引擎")
        if (status.startsWith("正在进行安全检测") &&
            (status == "正在进行安全检测" || listOf("请耐心等待", "请稍候", "请稍后").any(status::endsWith))
        ) return true
        return status in STATUS || compact.lowercase() in LATIN
    }

    fun matches(article: ImportedWebArticle): Boolean = matches(article.contentText)
}

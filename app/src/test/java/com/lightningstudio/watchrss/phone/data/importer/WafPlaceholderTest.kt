package com.lightningstudio.watchrss.phone.data.importer

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WafPlaceholderTest {
    @Test
    fun matchesWaitingPagesLikeTheBackend() {
        listOf(
            "火山引擎\n\n正在进行安全检测...\n\n为保障您的访问安全，系统正在检测当前网络环境，该过程通常需要几秒钟，请耐心等待",
            "正在进行安全检测",
            "Just a moment...",
            "  请完成安全验证。 "
        ).forEach { assertTrue(it, WafPlaceholder.matches(it)) }
    }

    @Test
    fun keepsRealNews() {
        listOf(
            "",
            "36氪获悉，工信部要求防雷安全检测管理办公室推进标准制定。",
            "正在进行安全检测" + "新闻正文".repeat(200),
            "安全检测".repeat(400)
        ).forEach { assertFalse(it, WafPlaceholder.matches(it)) }
    }
}

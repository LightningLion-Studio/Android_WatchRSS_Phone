package com.lightningstudio.watchrss.phone.support

import org.junit.Assert.*
import org.junit.Test

class SupportLogPrivacyTest {
    @Test fun removesCredentialsWhileKeepingDiagnosticErrors() {
        val text = """sync failed status=500 Authorization: Bearer abc-secret
            {"access_token":"json-secret","password":"pass-secret"}
            request=https://example.com/sync?token=url-secret
            eyJhbGciOiJIUzI1NiJ9.payload.signature"""
        val result = redactSupportLog(text)
        for (secret in listOf("abc-secret", "json-secret", "pass-secret", "url-secret", "payload.signature")) assertFalse(result.contains(secret))
        assertTrue(result.contains("sync failed status=500"))
    }

    @Test fun redactsEveryPairOnCookieAndSetCookieLines() {
        val text = """D/Http: Cookie: a=first-secret; b=second-secret; c=third-secret
            D/Http: Set-Cookie: sid_guard=guard-secret; Path=/; HttpOnly
            D/Http: status=200"""
        val result = redactSupportLog(text)
        for (secret in listOf("first-secret", "second-secret", "third-secret", "guard-secret")) assertFalse(result, result.contains(secret))
        assertTrue(result.contains("D/Http: Cookie: [redacted]"))
        assertTrue(result.contains("D/Http: Set-Cookie: [redacted]"))
        assertTrue(result.contains("D/Http: status=200"))
    }

    @Test fun redactsBareBilibiliAndDouyinCookieNames() {
        val text = "login ok SESSDATA=bili-sess, bili_jct=bili-csrf DedeUserID=12345 " +
            "sessionid=dy-sess sessionid_ss=dy-ss sid_tt=dy-sid uid_tt=dy-uid passport_csrf_token=dy-csrf " +
            "ttwid=dy-ttwid msToken=dy-ms odin_tt=dy-odin {\"sid_guard\":\"dy-guard\"}"
        val result = redactSupportLog(text)
        for (secret in listOf(
            "bili-sess", "bili-csrf", "12345", "dy-sess", "dy-ss", "dy-sid", "dy-uid", "dy-csrf",
            "dy-ttwid", "dy-ms", "dy-odin", "dy-guard"
        )) assertFalse("$secret in $result", result.contains(secret))
        assertTrue(result.contains("login ok SESSDATA=[redacted]"))
    }

    @Test fun redactsMainlandPhoneNumbersButKeepsLongerDigitRuns() {
        val result = redactSupportLog("user 13812345678 bound; ts=1734567890123 id=219876543210 code=12345678901")
        assertFalse(result.contains("13812345678"))
        assertTrue(result.contains("user [redacted-phone] bound"))
        assertTrue(result.contains("ts=1734567890123"))
        assertTrue(result.contains("id=219876543210"))
        assertTrue(result.contains("code=12345678901"))
    }
}

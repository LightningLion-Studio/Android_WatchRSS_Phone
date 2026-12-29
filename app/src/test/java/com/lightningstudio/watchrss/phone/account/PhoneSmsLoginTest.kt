package com.lightningstudio.watchrss.phone.account

import java.io.IOException
import java.security.KeyStoreException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONException
import org.junit.Assert.*
import org.junit.Test

class PhoneSmsLoginTest {
    private val first = LoginProgress("first", 1, emptyList(), false, null)
    private val phone = "13800000000"

    @Test fun invalidNumberStopsBeforeOpeningLogin() = runBlocking {
        val result = requestLoginSms("123", null, { error("unexpected login") }, { error("unexpected SMS") })
        assertTrue(result.error.orEmpty().contains("手机号"))
        assertNull(result.progress)
    }

    @Test fun truncatedOrPastedNumberShowsItsLocalDigitCountBeforeAnyNetworkCall() = runBlocking {
        for ((input, count) in listOf("1380000000" to 10, "+86 138-0000-000" to 10,
            "861380000000" to 10, "138000000000" to 12)) {
            var calls = 0
            val result = requestLoginSms(input, null, { calls++; first }, { calls++ })
            assertEquals("手机号应为 11 位，当前 $count 位（L10）", result.error)
            assertEquals(0, calls)
            assertNull(result.progress)
        }
        val invalid = requestLoginSms("12345678901", null, { error("started") }, { error("sent") })
        assertEquals("请检查中国大陆手机号（L10）", invalid.error)
    }

    @Test fun failureBeforeTransactionNeverSaysSmsWasSentOrFailed() = runBlocking {
        for ((exception, marker) in listOf(
            KeyStoreException("private") to "设备",
            IOException("private") to "网络",
            JSONException("private") to "响应",
            PhoneAccountHttpException(403, "private") to "403",
            IllegalStateException("private") to "登录"
        )) {
            var calls = 0
            val result = requestLoginSms(phone, null, { throw exception }, { calls++ })
            assertEquals(0, calls)
            assertNull(result.progress)
            val text = requireNotNull(result.error)
            assertTrue(text, marker in text && "L1" in text)
            assertFalse("private" in text || "验证码发送失败" in text)
        }
    }

    @Test fun retryAfterInterruptedSmsUsesSameTransaction() = runBlocking {
        val codes = mutableListOf<String>()
        val attempt = requestLoginSms(phone, null, { first }) {
            codes += it
            throw IOException("private")
        }
        assertEquals(first, attempt.progress)
        val text = requireNotNull(attempt.error)
        assertTrue("L2" in text && "private" !in text)
        val retry = requestLoginSms(phone, attempt.progress, { error("restarted") }, { codes += it })
        assertEquals(listOf("first", "first"), codes)
        assertNull(retry.error)
        assertSame(first, retry.progress)
    }

    @Test fun onlyExplicitlyExpiredTransactionReturnsToStart() = runBlocking {
        val mfa = first.copy(completedFactors = listOf("password"))
        for (status in listOf(401, 429, 502)) {
            val result = requestLoginSms("", mfa, { error("restarted") }) {
                throw PhoneAccountHttpException(status, """{"error":"invalid_or_expired_login_transaction"}""")
            }
            if (status == 401) assertNull(result.progress) else assertEquals(mfa, result.progress)
            assertTrue("L2" in result.error.orEmpty())
        }
    }

    @Test fun cancellationIsNotAnSmsError() = runBlocking {
        for (progress in listOf(null, first)) {
            try {
                requestLoginSms(phone, progress, { throw CancellationException() }, { throw CancellationException() })
                fail("cancellation consumed")
            } catch (_: CancellationException) { }
        }
    }

    @Test fun ordinaryLoginRequestsOnce() = runBlocking {
        var calls = 0
        val result = requestLoginSms(phone, null, { first }) {
            assertEquals(first.transactionId, it)
            calls++
        }
        assertNull(result.error)
        assertEquals(1, calls)
        assertSame(first, result.progress)
    }
}

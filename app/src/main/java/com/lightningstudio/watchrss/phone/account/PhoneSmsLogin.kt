package com.lightningstudio.watchrss.phone.account

import java.io.IOException
import java.security.GeneralSecurityException
import java.security.ProviderException
import kotlinx.coroutines.CancellationException
import org.json.JSONException

internal class LoginSmsResult(
    val progress: LoginProgress?,
    val error: String?,
    val invalidPhone: Boolean = false
)

/** Count the local part only. The account client remains the authority on valid numbers. */
internal fun loginPhoneDigitCount(phone: String): Int? {
    val compact = phone.trim().filterNot { it == ' ' || it == '-' }
    val local = when {
        compact.startsWith("+86") -> compact.drop(3)
        compact.startsWith("86") -> compact.drop(2)
        else -> compact
    }
    return local.length.takeIf { local.all { c -> c in '0'..'9' } }
}

/** A transaction can survive an uncertain send. Never resend or restart MFA automatically. */
internal suspend fun requestLoginSms(
    phone: String,
    existing: LoginProgress?,
    startLogin: suspend (String) -> LoginProgress,
    requestPhoneOtpFactor: suspend (String) -> Unit
): LoginSmsResult {
    val progress = existing ?: run {
        val normalized = try {
            normalizeAccountPhone(phone)
        } catch (_: IllegalArgumentException) {
            val count = loginPhoneDigitCount(phone)
            val message = if (count != null && count != 11) {
                "手机号应为 11 位，当前 $count 位（L10）"
            } else "请检查中国大陆手机号（L10）"
            return LoginSmsResult(null, message, invalidPhone = true)
        }
        try {
            startLogin(normalized)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            return LoginSmsResult(null, loginStartMessage(failure))
        }
    }
    return try {
        requestPhoneOtpFactor(progress.transactionId)
        LoginSmsResult(progress, null)
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (failure: Exception) {
        val http = failure.findAccountHttpException()
        when {
            http?.statusCode == 401 && http.accountHttpErrorCode() == "invalid_or_expired_login_transaction" ->
                LoginSmsResult(null, "本次登录已过期，请重新获取验证码（L20）")
            http == null && failure is IOException ->
                LoginSmsResult(progress, "网络中断，短信发送结果未知。收到验证码后可直接输入（L21）")
            http?.statusCode == 429 ->
                LoginSmsResult(progress, "发送过于频繁，请稍后重试（L22）")
            else -> LoginSmsResult(progress,
                accountLoginErrorMessage(AccountLoginAction.REQUEST_OTP, failure) + "（L23）")
        }
    }
}

private fun loginStartMessage(failure: Exception): String {
    val http = failure.findAccountHttpException()
    return when {
        http?.statusCode == 429 -> "登录过于频繁，请稍后重试（L14）"
        http != null -> "登录请求未通过，请稍后重试（L14 · HTTP ${http.statusCode}）"
        failure is GeneralSecurityException || failure is ProviderException ->
            "无法读取设备凭据，请解锁手机后重试（L12）"
        failure is IOException -> "登录服务连接失败，请检查网络后重试（L11）"
        failure is JSONException -> "登录响应异常，请切换网络后重试（L13）"
        else -> "无法开始登录，请重试并向客服提供错误码 L19"
    }
}

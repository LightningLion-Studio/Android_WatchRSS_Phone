package com.lightningstudio.watchrss.phone.support

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.security.KeyFactory
import java.security.SecureRandom
import java.security.spec.MGF1ParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource

const val LOG_CONSENT_VERSION = "log-upload-2026-11"

private const val MAX_CIPHERTEXT_BYTES = 256 * 1024 + 29
private const val MAX_LOG_CHARS = 5 * 1024 * 1024
private const val RETRY_LOG_CHARS = 120_000

private const val LOG_PUBLIC_KEY = """-----BEGIN PUBLIC KEY-----
MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEArll0b+JkTEP1TR7Q0JMq
mVW6OjxRH+EE4jsiNB1F5wFMCckKWsfiKFxob45vC0RIl8mc3pfh6cxG+nVlAbss
8IV/QKAh0BCOy3AS7CfHuGC+gyMvLsGzR7SM3J/ofOdU0mzGGegZX3fjef4r8PuP
jAkdCGAEuhlQQtVzw91msVpXR1c3qTosErUSzwo2jlS4dQlLJOI7Z2viC4ihPoab
UzJ4nTZcDmM5/0aJ+ODrWHbUaTilhFF7Shr4TaIofKtaXMsmo8Bs+WN9kosIZbRG
WOvtLXLD/t7Y6jDVqAQap+vZjG86g8SEowTzOWnEEuQkkNceS1SU5XPkKaSPTZMn
RQIDAQAB
-----END PUBLIC KEY-----"""

data class DiagnosticLogReceipt(
    val id: String,
    val code: String,
    val createdAt: String,
    val expiresAt: String,
    val fileSize: Int,
    val charCount: Int,
    val deleteToken: String
)

class DiagnosticLogReporter(context: Context, private val baseUrl: String) {
    private val appContext = context.applicationContext
    private val receipts = appContext.getSharedPreferences("diagnostic_log_receipts", Context.MODE_PRIVATE)
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()
    private val random = SecureRandom()

    suspend fun upload(text: String, progress: (String) -> Unit): DiagnosticLogReceipt =
        withContext(Dispatchers.IO) {
            require(text.isNotBlank()) { "日志内容为空" }
            require(text.length <= MAX_LOG_CHARS) { "日志超过 5 MiB 上限" }
            require(baseUrl.isNotBlank()) { "日志服务地址未配置" }

            progress("正在压缩并加密日志…")
            var uploadText = text
            var encrypted = encrypt(uploadText)
            if (encrypted.bytes.size > MAX_CIPHERTEXT_BYTES) {
                progress("日志较大，正在裁剪…")
                uploadText = text.takeLast(RETRY_LOG_CHARS)
                encrypted = encrypt(uploadText)
                require(encrypted.bytes.size <= MAX_CIPHERTEXT_BYTES) { "日志压缩后仍超过上传上限，请重试" }
            }

            progress("正在上传到腕上RSS服务器…")
            val request = Request.Builder()
                .url("${baseUrl.trimEnd('/')}/functions/v1/log-uploads")
                .header("content-type", OCTET_STREAM)
                .header("x-log-key-envelope", encrypted.keyEnvelope)
                .header("x-log-char-count", uploadText.length.toString())
                .header("x-log-consent-version", LOG_CONSENT_VERSION)
                .post(encrypted.bytes.toRequestBody(OCTET_STREAM_MEDIA_TYPE))
                .build()

            http.newCall(request).execute().use { response ->
                val raw = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    throw IllegalStateException(
                        when (response.code) {
                            429 -> "上传过于频繁（每小时 20 次），请稍后重试或直接找工作人员"
                            else -> "日志上传失败（HTTP ${response.code}），请重试"
                        }
                    )
                }
                val json = JSONObject(raw)
                val receipt = DiagnosticLogReceipt(
                    id = json.getString("id"),
                    code = json.getString("code"),
                    createdAt = json.getString("createdAt"),
                    expiresAt = json.getString("expiresAt"),
                    fileSize = json.getInt("fileSize"),
                    charCount = json.getInt("charCount"),
                    deleteToken = json.getString("deleteToken")
                )
                require(receipt.code.matches(PICKUP_CODE_PATTERN)) { "服务未返回有效排查码" }
                require(receipt.deleteToken.matches(DELETE_TOKEN_PATTERN)) { "服务未返回有效删除凭据" }
                if (!receipts.edit()
                        .putString(receipt.id, "${receipt.code}|${receipt.deleteToken}")
                        .commit()
                ) {
                    runCatching { delete(receipt) }
                    throw IllegalStateException("无法保存排查回执，本次上传已撤销")
                }
                receipt
            }
        }

    suspend fun delete(receipt: DiagnosticLogReceipt) = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/functions/v1/log-uploads/${receipt.id}")
            .header("authorization", "Bearer ${receipt.deleteToken}")
            .delete()
            .build()
        http.newCall(request).execute().use { response ->
            if (response.code != 204 && response.code != 404) error("撤回失败")
        }
        receipts.edit().remove(receipt.id).apply()
    }

    private fun encrypt(text: String): EncryptedLog {
        val compressed = ByteArrayOutputStream().use { output ->
            GZIPOutputStream(output).use { it.write(text.toByteArray(Charsets.UTF_8)) }
            output.toByteArray()
        }
        val key = ByteArray(32).also(random::nextBytes)
        val iv = ByteArray(12).also(random::nextBytes)
        return try {
            val aes = Cipher.getInstance("AES/GCM/NoPadding")
            aes.init(Cipher.ENCRYPT_MODE, javax.crypto.spec.SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
            val ciphertext = aes.doFinal(compressed)
            val publicKeyBytes = Base64.getDecoder().decode(
                LOG_PUBLIC_KEY.lineSequence()
                    .filterNot { it.startsWith("-----") }
                    .joinToString("")
            )
            val publicKey = KeyFactory.getInstance("RSA")
                .generatePublic(X509EncodedKeySpec(publicKeyBytes))
            val rsa = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding")
            rsa.init(
                Cipher.ENCRYPT_MODE,
                publicKey,
                OAEPParameterSpec(
                    "SHA-256",
                    "MGF1",
                    MGF1ParameterSpec.SHA256,
                    PSource.PSpecified.DEFAULT
                )
            )
            val wrappedKey = rsa.doFinal(key)
            require(wrappedKey.size == 256) { "日志密钥封装无效" }
            val body = ByteArray(1 + iv.size + ciphertext.size).also { output ->
                output[0] = iv.size.toByte()
                iv.copyInto(output, 1)
                ciphertext.copyInto(output, 1 + iv.size)
            }
            EncryptedLog(body, Base64.getEncoder().encodeToString(wrappedKey))
        } finally {
            key.fill(0)
        }
    }

    private data class EncryptedLog(val bytes: ByteArray, val keyEnvelope: String)

    private companion object {
        val PICKUP_CODE_PATTERN = Regex("[1-9][0-9]{5}")
        val DELETE_TOKEN_PATTERN = Regex("[0-9a-f]{64}")
        val OCTET_STREAM_MEDIA_TYPE = "application/octet-stream".toMediaType()
        const val OCTET_STREAM = "application/octet-stream"
    }
}

package com.lightningstudio.watchrss.phone.help

import android.content.Context
import androidx.core.content.edit
import com.lightningstudio.watchrss.phone.account.AccountEnvironment
import com.lightningstudio.watchrss.phone.network.withWatchRssAppVersionHeader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** Fetches project-maintained help separately from version-bound release announcements. */
class PhoneHelpRepository(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("watchrss_phone_announcement", Context.MODE_PRIVATE)
    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .build()

    fun cachedMarkdown(): String? = prefs.getString(cacheKey(AccountEnvironment.active(appContext)), null)
        ?.takeIf { it.isNotBlank() && it.length <= MAX_MARKDOWN_LENGTH }

    suspend fun refresh(): String? = withContext(Dispatchers.IO) {
        val environment = AccountEnvironment.active(appContext)
        val baseUrl = environment.backendBaseUrl
        if (baseUrl.isBlank()) return@withContext null
        val destinationCacheKey = cacheKey(environment)
        runCatching {
            client.newCall(
                Request.Builder()
                    .url("$baseUrl/functions/v1/phone/help")
                    .withWatchRssAppVersionHeader()
                    .get()
                    .build()
            ).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val body = response.body?.string() ?: return@use null
                if (body.length > MAX_RESPONSE_LENGTH) return@use null
                val markdown = JSONObject(body).optString("content_markdown").trim()
                    .takeIf { it.isNotEmpty() && it.length <= MAX_MARKDOWN_LENGTH }
                    ?: return@use null
                prefs.edit { putString(destinationCacheKey, markdown) }
                markdown
            }
        }.getOrNull()
    }

    private fun cacheKey(environment: AccountEnvironment): String =
        "help_markdown${environment.storageSuffix}"

    private companion object {
        const val MAX_MARKDOWN_LENGTH = 64_000
        const val MAX_RESPONSE_LENGTH = 70_000
    }
}

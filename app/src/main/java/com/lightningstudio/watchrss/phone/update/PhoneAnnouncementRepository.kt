package com.lightningstudio.watchrss.phone.update

import android.content.Context
import android.util.Log
import androidx.core.content.edit
import com.lightningstudio.watchrss.phone.BuildConfig
import com.lightningstudio.watchrss.phone.account.AccountEnvironment
import com.lightningstudio.watchrss.phone.network.withWatchRssAppVersionHeader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class PhoneAnnouncement(
    val version: String,
    val changelogMarkdown: String,
    val forceUpdate: Boolean,
    val downloadUrl: String
)

class PhoneAnnouncementRepository(private val context: Context) {
    private val prefs = context.getSharedPreferences("watchrss_phone_announcement", Context.MODE_PRIVATE)
    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .build()

    fun cachedLatest(): PhoneAnnouncement? = runCatching {
        prefs.getString(helpCacheKey(), null)?.let { parse(JSONObject(it)) }
    }.getOrNull()

    private fun helpCacheKey() = "help_latest${AccountEnvironment.active(context).storageSuffix}"

    suspend fun check(includeDismissed: Boolean = false, onlyNewer: Boolean = true): PhoneAnnouncement? = withContext(Dispatchers.IO) {
        val baseUrl = AccountEnvironment.active(context).backendBaseUrl
        if (baseUrl.isBlank()) return@withContext null
        runCatching {
            client.newCall(
                Request.Builder()
                    .url("$baseUrl/functions/v1/announcement?client=android_phone")
                    .withWatchRssAppVersionHeader()
                    .get()
                    .build()
            ).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val body = response.body?.string() ?: return@use null
                val announcement = parse(JSONObject(body)) ?: return@use null
                prefs.edit {
                    putString(helpCacheKey(), JSONObject().apply {
                        put("version", announcement.version)
                        put("changelog_md", announcement.changelogMarkdown)
                        put("force_update", announcement.forceUpdate)
                        put("download_url", announcement.downloadUrl)
                    }.toString())
                }
                if (!visibleForVersion(announcement.version, BuildConfig.VERSION_NAME, onlyNewer)) return@use null
                if (!includeDismissed &&
                    !announcement.forceUpdate &&
                    prefs.getString("dismissed_version", null) == announcement.version
                ) return@use null
                announcement
            }
        }.onFailure { Log.w("PhoneAnnouncement", "Unable to check update", it) }.getOrNull()
    }

    fun dismiss(version: String) {
        prefs.edit { putString("dismissed_version", version) }
    }

    companion object {
        internal fun visibleForVersion(version: String, installed: String, onlyNewer: Boolean): Boolean =
            !onlyNewer || compareVersions(version, installed) > 0

        internal fun parse(json: JSONObject): PhoneAnnouncement? {
            val version = json.optString("version").trim()
            val changelog = json.optString("changelog_md").trim()
            val url = json.optString("download_url").trim()
            if (version.isEmpty() || version.length > 128 || changelog.isEmpty() || changelog.length > 64_000 || url.isEmpty()) return null
            return PhoneAnnouncement(version, changelog, json.optBoolean("force_update"), url)
        }

        internal fun compareVersions(left: String, right: String): Int {
            val a = Regex("\\d+").findAll(left).map { it.value.toLongOrNull() ?: 0 }.toList()
            val b = Regex("\\d+").findAll(right).map { it.value.toLongOrNull() ?: 0 }.toList()
            for (index in 0 until maxOf(a.size, b.size)) {
                val result = a.getOrElse(index) { 0 }.compareTo(b.getOrElse(index) { 0 })
                if (result != 0) return result
            }
            return 0
        }
    }
}

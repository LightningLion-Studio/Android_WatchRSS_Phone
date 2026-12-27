package com.lightningstudio.watchrss.phone.cloud

import androidx.room.withTransaction
import com.lightningstudio.watchrss.phone.data.book.bookSourceUrl
import com.lightningstudio.watchrss.phone.data.db.AppMetaEntity
import com.lightningstudio.watchrss.phone.data.db.PhoneArticleEntity
import com.lightningstudio.watchrss.phone.data.db.PhoneCompanionDatabase
import com.lightningstudio.watchrss.phone.data.db.PhoneRssSourceEntity
import com.lightningstudio.watchrss.phone.data.importer.ImportedRssSource
import com.lightningstudio.watchrss.phone.data.model.ImportedContentIds
import com.lightningstudio.watchrss.phone.data.repo.PhoneCompanionRepository
import com.lightningstudio.watchrss.phone.syncv3.stampTime
import com.lightningstudio.watchrss.phone.syncv3.strings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import okhttp3.HttpUrl.Companion.toHttpUrl

private fun isPublicRssCandidate(source: PhoneRssSourceEntity): Boolean {
    val url = source.url
    if (source.deleted || ImportedContentIds.isImportedContentUrl(url)) return false
    val canonical = try { CloudRssSourceIdentity.canonicalUrl(url) } catch (_: IllegalArgumentException) { return false }
    val host = canonical.toHttpUrl().host.trimEnd('.')
    return host != "localhost" && !host.endsWith(".local") && !host.endsWith(".localhost")
}

internal data class RssAttempt(val time: Long, val failures: Int) {
    fun due(now: Long): Boolean {
        // Coalesce catch-up and periodic jobs without skipping the next six-hour period.
        val interval = if (failures == 0) 30L else (15L shl (failures - 1).coerceIn(0, 5)).coerceAtMost(360L)
        return now < time || now - time >= TimeUnit.MINUTES.toMillis(interval)
    }

    companion object {
        fun decode(value: String?): RssAttempt? {
            val time = value?.substringBefore(':')?.toLongOrNull() ?: return null
            val failures = value.substringAfter(':').toIntOrNull()?.takeIf { it in 0..6 } ?: return null
            return RssAttempt(time, failures)
        }
    }
}

// The catalog can arrive before RSS entries. Only initialize newly inserted rows.
// Never replay a remote cursor over an existing local read or unread action.
internal class InitialRssReading(cursor: JSONObject?) {
    private val stamps = cursor?.optJSONObject("itemStamps")
    private val extra = cursor?.optJSONArray("extraReadItemIds")?.strings().orEmpty().toSet()
    private val unread = cursor?.optJSONArray("unreadExceptionItemIds")?.strings().orEmpty().toSet()
    private val floor = cursor?.optLong("readCursorTimeMs") ?: 0L
    private val clock = stampTime(cursor?.optString("readCursorHlc").orEmpty())

    fun apply(article: PhoneArticleEntity): PhoneArticleEntity {
        val id = article.articleId
        val read = stamps?.optJSONObject(id)?.optJSONObject("read")
        if (read != null) return article.copy(isRead = read.getInt("v") == 1,
            readingPositionChangedAt = stampTime(read.getString("hlc")))
        if (id !in extra && (id in unread || article.importedAt !in 1..floor)) return article
        return article.copy(isRead = true, readingPositionChangedAt = clock)
    }
}

internal class BackgroundRssRefresh(
    private val database: PhoneCompanionDatabase,
    private val repository: PhoneCompanionRepository,
    private val scope: String,
    private val mode: (String) -> CloudRssInventoryMode,
    private val allowed: () -> Boolean,
    private val fetch: suspend (String, CloudRssInventoryMode) -> ImportedRssSource,
    private val now: () -> Long = System::currentTimeMillis
) {
    private val meta = database.appMetaDao()
    private val db get() = database.openHelper.readableDatabase

    private suspend fun bookUrls(): Set<String> = buildSet {
        database.bookDao().all().forEach { book ->
            book.sourceUrl?.let(::add)
            bookSourceUrl(book.stateJson)?.let(::add)
        }
        database.bookDao().mappedSources().forEach { add(it.sourceUrl) }
    }

    private fun empty(url: String) = db.query(
        "SELECT 1 FROM phone_articles WHERE rssSourceUrl=? AND deleted=0 LIMIT 1", arrayOf(url)
    ).use { !it.moveToFirst() }

    private fun cursor(url: String): JSONObject? {
        if (!db.query("SELECT 1 FROM sqlite_master WHERE type='table' AND name='syncv3_entity'").use { it.moveToFirst() }) return null
        db.query("""SELECT ch.payload,cur.payload FROM syncv3_entity ch JOIN syncv3_entity cur
            ON ch.scope=cur.scope AND ch.id=cur.id WHERE ch.scope=? AND ch.type='channel'
            AND cur.type='channel_cursor' AND ch.deleted=0 AND cur.deleted=0 AND ch.conflict=0 AND cur.conflict=0""",
            arrayOf(scope)).use { rows ->
            while (rows.moveToNext()) {
                val channel = JSONObject(rows.getString(0))
                if (channel.optString("url", channel.optString("canonicalUrl")) == url) return JSONObject(rows.getString(1))
            }
        }
        return null
    }

    suspend fun run(emptyOnly: Boolean): Boolean {
        if (!allowed()) return true
        val sources = database.phoneRssSourceDao().getAllForSync().filter {
            isPublicRssCandidate(it) && (!emptyOnly || empty(it.url))
        }
        if (sources.isEmpty()) return false
        val books = bookUrls()
        var retry = false
        for (source in sources) {
            currentCoroutineContext().ensureActive()
            if (source.url in books) continue
            val choice = mode(source.url)
            val key = "rss_auto_v1:" + CloudSnapshotCodec.sha256("$scope\n${source.url}\n${source.createdAt}\n$choice".toByteArray())
            val previous = RssAttempt.decode(meta.getString(key))
            if (previous != null && !previous.due(now())) {
                if (previous.failures > 0) retry = true
                continue
            }
            if (!allowed()) return true
            try {
                val feed = fetch(source.url, choice)
                check(feed.url == source.url)
                currentCoroutineContext().ensureActive()
                if (!allowed()) return true
                database.withTransaction {
                    if (database.phoneRssSourceDao().getByUrl(source.url) != source ||
                        source.url in bookUrls() || mode(source.url) != choice) return@withTransaction
                    check(allowed())
                    val reading = InitialRssReading(cursor(source.url))
                    repository.cacheNewRssEntries(source, feed, reading::apply)
                    val stillEmpty = empty(source.url)
                    check(allowed())
                    val failures = if (stillEmpty) ((previous?.failures ?: 0) + 1).coerceAtMost(6) else 0
                    meta.set(AppMetaEntity(key, "${now()}:$failures"))
                    if (stillEmpty) retry = true
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (!allowed()) return true
                val failures = ((previous?.failures ?: 0) + 1).coerceAtMost(6)
                meta.set(AppMetaEntity(key, "${now()}:$failures"))
                retry = true
                if (failure is CloudTrustException ||
                    failure is CloudHttpException && failure.status in setOf(401, 403, 426)) return true
            }
        }
        return retry
    }
}

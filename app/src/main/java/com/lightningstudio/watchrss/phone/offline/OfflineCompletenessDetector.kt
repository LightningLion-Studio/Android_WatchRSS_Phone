package com.lightningstudio.watchrss.phone.offline

import androidx.sqlite.db.SupportSQLiteDatabase
import com.lightningstudio.watchrss.phone.data.book.BookPackageFiles
import com.lightningstudio.watchrss.phone.data.book.BookSync
import com.lightningstudio.watchrss.phone.data.book.SMALL_BOOK_JSON
import com.lightningstudio.watchrss.phone.data.book.readStoredBookJson
import com.lightningstudio.watchrss.phone.data.db.PhoneCompanionDatabase
import com.lightningstudio.watchrss.phone.data.local.ARTICLE_CONTENT_MARKER_PREFIX
import com.lightningstudio.watchrss.phone.data.local.ArticleContentStore
import com.lightningstudio.watchrss.phone.data.model.ImportedContentIds
import com.lightningstudio.watchrss.phone.syncv3.stringOrNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

data class IncompleteBookInfo(
    val bookId: String,
    val sourceUrls: Set<String>,
    val chapterArticleIds: Set<String>,
    val hasBodyManifestCid: Boolean,
    val hasLegacyBody: Boolean,
    val expectedChapters: Int,
    val localReadableChapters: Int,
    val packageOnDisk: Boolean
)

data class IncompleteArticleInfo(
    val articleId: String,
    val bodyManifestCid: String?,
    val url: String?,
    val bookId: String? = null
)

data class OfflineCompletenessSnapshot(
    val incompleteBooks: Map<String, IncompleteBookInfo> = emptyMap(),
    val incompleteArticles: Map<String, IncompleteArticleInfo> = emptyMap(),
    val sourceUrlToBookId: Map<String, String> = emptyMap(),
    val articleIdToBookId: Map<String, String> = emptyMap()
) {
    fun cloudOnlyKeys(): Set<String> = buildSet {
        for (book in incompleteBooks.values) {
            add(OfflineItemKey.book(book.bookId))
            book.sourceUrls.forEach { url ->
                if (url.isNotBlank()) add(OfflineItemKey.source(url))
            }
            book.chapterArticleIds.forEach { articleId ->
                if (articleId.isNotBlank()) add(OfflineItemKey.article(articleId))
            }
        }
        for (article in incompleteArticles.values) {
            add(OfflineItemKey.article(article.articleId))
        }
    }

    fun keysForBook(bookId: String): Set<String> = buildSet {
        add(OfflineItemKey.book(bookId))
        incompleteBooks[bookId]?.let { info ->
            info.sourceUrls.forEach { url ->
                if (url.isNotBlank()) add(OfflineItemKey.source(url))
            }
            info.chapterArticleIds.forEach { articleId ->
                if (articleId.isNotBlank()) add(OfflineItemKey.article(articleId))
            }
        }
    }
}

/**
 * Inspects Sync v3 metadata + local Room/disk storage off the main thread to determine which
 * books and articles are NOT 100% locally persisted on disk.
 *
 * All SQLite queries read only byte lengths and short content markers, never loading full
 * article/chapter bodies into CursorWindow.
 */
class OfflineCompletenessDetector(
    private val database: PhoneCompanionDatabase,
    private val booksDirectory: File,
    private val articleContentStore: ArticleContentStore?,
    private val activeScope: () -> String?
) {
    suspend fun scan(): OfflineCompletenessSnapshot = withContext(Dispatchers.IO) {
        val scope = activeScope()?.takeIf { it.isNotBlank() } ?: return@withContext OfflineCompletenessSnapshot()
        val db = database.openHelper.readableDatabase
        if (!hasTable(db, "syncv3_entity")) {
            return@withContext OfflineCompletenessSnapshot()
        }

        val incompleteBooks = linkedMapOf<String, IncompleteBookInfo>()
        val incompleteArticles = linkedMapOf<String, IncompleteArticleInfo>()
        val sourceUrlToBookId = linkedMapOf<String, String>()
        val articleIdToBookId = linkedMapOf<String, String>()

        // 1. Scan Sync v3 books
        val remoteBooks = querySyncV3Entities(db, scope, "book")
        if (remoteBooks.isNotEmpty()) {
            val localBooks = queryLocalBooks(db)
            for ((bookId, payload) in remoteBooks) {
                val bodyManifestCid = payload.stringOrNull("bodyManifestCid")
                val legacyBody = payload.optJSONObject("legacyBody")?.stringOrNull("carrierId")
                if (bodyManifestCid == null && legacyBody == null) continue

                val local = localBooks[bookId]
                val sourceUrls = linkedSetOf<String>()
                payload.stringOrNull("sourceUrl")?.takeIf { it.isNotBlank() }?.let(sourceUrls::add)
                local?.sourceUrl?.takeIf { it.isNotBlank() }?.let(sourceUrls::add)
                if (sourceUrls.isEmpty()) sourceUrls.add("watchrss://book/$bookId")
                sourceUrls.forEach { sourceUrlToBookId[it] = bookId }

                val remoteSourceHash = payload.stringOrNull("sourceHash")
                val packageOnDisk = isBookPackageOnDisk(db, bookId, local, remoteSourceHash)

                val chapterCount = payload.optInt("chapterCount", local?.chapterCount ?: 0).coerceAtLeast(0)
                val deletedChapters = local?.deletedChapters.orEmpty()
                val expectedActiveChapters = (chapterCount - deletedChapters.size).coerceAtLeast(0)

                val chapterStats = inspectBookChapters(db, bookId, sourceUrls)
                chapterStats.allArticleIds.forEach { articleIdToBookId[it] = bookId }

                val chaptersComplete = if (expectedActiveChapters <= 0) {
                    true
                } else {
                    chapterStats.readableActiveChapters >= expectedActiveChapters
                }

                val isOfflineComplete = packageOnDisk && chaptersComplete
                if (!isOfflineComplete) {
                    val incompleteChapterIds = if (!packageOnDisk) {
                        chapterStats.allActiveArticleIds
                    } else {
                        chapterStats.unreadableActiveArticleIds
                    }
                    incompleteBooks[bookId] = IncompleteBookInfo(
                        bookId = bookId,
                        sourceUrls = sourceUrls,
                        chapterArticleIds = incompleteChapterIds,
                        hasBodyManifestCid = bodyManifestCid != null,
                        hasLegacyBody = legacyBody != null,
                        expectedChapters = expectedActiveChapters,
                        localReadableChapters = chapterStats.readableActiveChapters,
                        packageOnDisk = packageOnDisk
                    )
                    for (articleId in incompleteChapterIds) {
                        articleIdToBookId[articleId] = bookId
                    }
                }
            }
        }

        // 2. Scan Sync v3 bookmarks / articles
        val remoteBookmarks = querySyncV3Entities(db, scope, "bookmark")
        for ((_, payload) in remoteBookmarks) {
            val articleId = payload.stringOrNull("articleId")
                ?: payload.stringOrNull("itemId")
                ?: continue
            if (articleId in articleIdToBookId) continue
            val bodyManifestCid = payload.stringOrNull("bodyManifestCid")
            val url = payload.stringOrNull("url")
            val hasFetchableRemote = bodyManifestCid != null ||
                (url != null && (url.startsWith("http://", ignoreCase = true) ||
                    url.startsWith("https://", ignoreCase = true)) &&
                    !ImportedContentIds.isImportedContentUrl(url))
            if (!hasFetchableRemote) continue

            val rowState = inspectArticleBody(db, articleId)
            // Only show cloud state for articles currently present (non-deleted) in phone_articles
            // whose body is NOT locally persisted.
            if (rowState != null && !rowState.deleted && !rowState.hasReadableBody) {
                incompleteArticles[articleId] = IncompleteArticleInfo(
                    articleId = articleId,
                    bodyManifestCid = bodyManifestCid,
                    url = rowState.url.ifBlank { url }
                )
            }
        }

        OfflineCompletenessSnapshot(
            incompleteBooks = incompleteBooks,
            incompleteArticles = incompleteArticles,
            sourceUrlToBookId = sourceUrlToBookId,
            articleIdToBookId = articleIdToBookId
        )
    }

    private data class LocalBookRecord(
        val bookId: String,
        val packageSha256: String,
        val packageBytes: Long,
        val sourceUrl: String?,
        val chapterCount: Int,
        val deletedChapters: Set<Int>
    )

    private data class BookChapterStats(
        val allArticleIds: Set<String>,
        val allActiveArticleIds: Set<String>,
        val unreadableActiveArticleIds: Set<String>,
        val readableActiveChapters: Int
    )

    private data class ArticleBodyRowState(
        val articleId: String,
        val url: String,
        val deleted: Boolean,
        val hasReadableBody: Boolean
    )

    private fun hasTable(db: SupportSQLiteDatabase, name: String): Boolean =
        db.query("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?", arrayOf(name)).use {
            it.moveToFirst()
        }

    private fun querySyncV3Entities(
        db: SupportSQLiteDatabase,
        scope: String,
        type: String
    ): List<Pair<String, JSONObject>> =
        db.query(
            "SELECT id, payload FROM syncv3_entity WHERE scope=? AND type=? AND deleted=0",
            arrayOf(scope, type)
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val id = cursor.getString(0)
                    val payload = runCatching { JSONObject(cursor.getString(1)) }.getOrNull() ?: continue
                    if (!payload.optBoolean("deleted", false)) {
                        add(id to payload)
                    }
                }
            }
        }

    private fun queryLocalBooks(db: SupportSQLiteDatabase): Map<String, LocalBookRecord> =
        db.query(
            "SELECT bookId, packageSha256, packageBytes, sourceUrl, $SMALL_BOOK_JSON FROM imported_books"
        ).use { cursor ->
            buildMap {
                while (cursor.moveToNext()) {
                    val bookId = cursor.getString(0)
                    val sha = cursor.getString(1).orEmpty()
                    val bytes = cursor.getLong(2)
                    val sourceUrl = if (cursor.isNull(3)) null else cursor.getString(3)
                    val rawState = runCatching {
                        readStoredBookJson({ sql, args -> db.query(sql, args) }, bookId, cursor.getString(4).orEmpty())
                    }.getOrNull()
                    val json = rawState?.let { runCatching { JSONObject(it) }.getOrNull() }
                    val chapterCount = json?.optInt("chapterCount", 0) ?: 0
                    val deletedChapters = json?.let { runCatching { BookSync.deletions(it) }.getOrNull() }.orEmpty()
                    val resolvedSource = sourceUrl ?: json?.stringOrNull("sourceUrl")
                    put(
                        bookId,
                        LocalBookRecord(
                            bookId = bookId,
                            packageSha256 = sha,
                            packageBytes = bytes,
                            sourceUrl = resolvedSource,
                            chapterCount = chapterCount,
                            deletedChapters = deletedChapters
                        )
                    )
                }
            }
        }

    private fun isBookPackageOnDisk(
        db: SupportSQLiteDatabase,
        bookId: String,
        local: LocalBookRecord?,
        remoteSourceHash: String?
    ): Boolean {
        if (local == null) return false
        if (local.packageSha256.isBlank() || local.packageBytes <= 0L) return false
        if (!remoteSourceHash.isNullOrBlank() && local.packageSha256 != remoteSourceHash) return false
        val revision = BookPackageFiles.Revision(local.packageSha256, local.packageBytes)
        val publication = BookPackageFiles.publication(db, bookId)
        return BookPackageFiles.candidates(booksDirectory, bookId, revision, publication)
            .any { candidate -> candidate.isFile && candidate.length() == local.packageBytes }
    }

    private fun inspectBookChapters(
        db: SupportSQLiteDatabase,
        bookId: String,
        sourceUrls: Set<String>
    ): BookChapterStats {
        val allIds = linkedSetOf<String>()
        val activeIds = linkedSetOf<String>()
        val unreadableActiveIds = linkedSetOf<String>()
        var readableCount = 0

        val prefixLen = ARTICLE_CONTENT_MARKER_PREFIX.length
        db.query(
            """SELECT c.articleId, a.url, a.deleted,
                      length(CAST(a.contentText AS BLOB)) AS textBytes,
                      CASE WHEN substr(a.contentText, 1, ?) = ? THEN a.contentText ELSE NULL END AS textMarker,
                      COALESCE(length(CAST(a.contentHtml AS BLOB)), 0) AS htmlBytes,
                      CASE WHEN a.contentHtml IS NOT NULL AND substr(a.contentHtml, 1, ?) = ? THEN a.contentHtml ELSE NULL END AS htmlMarker
               FROM imported_book_chapters c
               JOIN phone_articles a ON a.articleId = c.articleId
               WHERE c.bookId = ?""",
            arrayOf<Any>(prefixLen, ARTICLE_CONTENT_MARKER_PREFIX, prefixLen, ARTICLE_CONTENT_MARKER_PREFIX, bookId)
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val articleId = cursor.getString(0)
                val url = cursor.getString(1).orEmpty()
                val deleted = cursor.getInt(2) != 0
                val textBytes = cursor.getLong(3)
                val textMarker = if (cursor.isNull(4)) null else cursor.getString(4)
                val htmlBytes = cursor.getLong(5)
                val htmlMarker = if (cursor.isNull(6)) null else cursor.getString(6)
                allIds.add(articleId)
                if (!deleted) {
                    activeIds.add(articleId)
                    if (isBodyReadable(url, textBytes, textMarker, htmlBytes, htmlMarker)) {
                        readableCount++
                    } else {
                        unreadableActiveIds.add(articleId)
                    }
                }
            }
        }

        // Also catch single-text imported articles matching the book's sourceUrl that aren't mapped yet
        for (sourceUrl in sourceUrls) {
            if (!ImportedContentIds.isImportedTextArticleUrl(sourceUrl)) continue
            db.query(
                """SELECT articleId, url, deleted,
                          length(CAST(contentText AS BLOB)) AS textBytes,
                          CASE WHEN substr(contentText, 1, ?) = ? THEN contentText ELSE NULL END AS textMarker,
                          COALESCE(length(CAST(contentHtml AS BLOB)), 0) AS htmlBytes,
                          CASE WHEN contentHtml IS NOT NULL AND substr(contentHtml, 1, ?) = ? THEN contentHtml ELSE NULL END AS htmlMarker
                   FROM phone_articles WHERE url = ?""",
                arrayOf<Any>(prefixLen, ARTICLE_CONTENT_MARKER_PREFIX, prefixLen, ARTICLE_CONTENT_MARKER_PREFIX, sourceUrl)
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val articleId = cursor.getString(0)
                    if (articleId in allIds) continue
                    val url = cursor.getString(1).orEmpty()
                    val deleted = cursor.getInt(2) != 0
                    val textBytes = cursor.getLong(3)
                    val textMarker = if (cursor.isNull(4)) null else cursor.getString(4)
                    val htmlBytes = cursor.getLong(5)
                    val htmlMarker = if (cursor.isNull(6)) null else cursor.getString(6)
                    allIds.add(articleId)
                    if (!deleted) {
                        activeIds.add(articleId)
                        if (isBodyReadable(url, textBytes, textMarker, htmlBytes, htmlMarker)) {
                            readableCount++
                        } else {
                            unreadableActiveIds.add(articleId)
                        }
                    }
                }
            }
        }

        return BookChapterStats(
            allArticleIds = allIds,
            allActiveArticleIds = activeIds,
            unreadableActiveArticleIds = unreadableActiveIds,
            readableActiveChapters = readableCount
        )
    }

    private fun inspectArticleBody(db: SupportSQLiteDatabase, articleId: String): ArticleBodyRowState? {
        val prefixLen = ARTICLE_CONTENT_MARKER_PREFIX.length
        return db.query(
            """SELECT url, deleted,
                      length(CAST(contentText AS BLOB)) AS textBytes,
                      CASE WHEN substr(contentText, 1, ?) = ? THEN contentText ELSE NULL END AS textMarker,
                      COALESCE(length(CAST(contentHtml AS BLOB)), 0) AS htmlBytes,
                      CASE WHEN contentHtml IS NOT NULL AND substr(contentHtml, 1, ?) = ? THEN contentHtml ELSE NULL END AS htmlMarker
               FROM phone_articles WHERE articleId = ? LIMIT 1""",
            arrayOf<Any>(prefixLen, ARTICLE_CONTENT_MARKER_PREFIX, prefixLen, ARTICLE_CONTENT_MARKER_PREFIX, articleId)
        ).use { cursor ->
            if (!cursor.moveToFirst()) return null
            val url = cursor.getString(0).orEmpty()
            val deleted = cursor.getInt(1) != 0
            val textBytes = cursor.getLong(2)
            val textMarker = if (cursor.isNull(3)) null else cursor.getString(3)
            val htmlBytes = cursor.getLong(4)
            val htmlMarker = if (cursor.isNull(5)) null else cursor.getString(5)
            ArticleBodyRowState(
                articleId = articleId,
                url = url,
                deleted = deleted,
                hasReadableBody = isBodyReadable(url, textBytes, textMarker, htmlBytes, htmlMarker)
            )
        }
    }

    private fun isBodyReadable(
        url: String,
        textBytes: Long,
        textMarker: String?,
        htmlBytes: Long,
        htmlMarker: String?
    ): Boolean {
        val textReadable = when {
            textMarker != null -> articleContentStore?.textChunkHandle(textMarker)?.let { it.byteLength > 0 } == true
            else -> textBytes > 0L
        }
        if (ImportedContentIds.isImportedTextArticleUrl(url) && textMarker != null) {
            return textReadable
        }
        val htmlReadable = when {
            htmlMarker != null -> articleContentStore?.textChunkHandle(htmlMarker)?.let { it.byteLength > 0 } == true
            else -> htmlBytes > 0L
        }
        return textReadable || htmlReadable
    }
}

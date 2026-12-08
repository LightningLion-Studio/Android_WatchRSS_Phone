package com.lightningstudio.watchrss.phone.data.book

import androidx.room.Room
import androidx.room.RoomDatabase
import com.lightningstudio.watchrss.phone.cloud.CloudSnapshotCodec
import com.lightningstudio.watchrss.phone.data.db.PhoneArticleEntity
import com.lightningstudio.watchrss.phone.data.db.PhoneCompanionDatabase
import com.lightningstudio.watchrss.phone.data.model.ImportedContentIds
import java.io.File
import java.util.Collections
import java.util.concurrent.Executor
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class ImportedBookStoreBatchImportTest {

    private data class BuiltPackage(
        val bookId: String,
        val sourceUrl: String,
        val chapterUrls: List<String>,
        val payload: String,
        val revision: BookPackageFiles.Revision
    )

    private fun buildLegacyBookPackage(bookKey: String, chapterCount: Int): BuiltPackage {
        val sourceUrl = ImportedContentIds.txtNovelSourceUrl(bookKey)
        val hashes = mutableListOf<String>()
        val chapterUrls = mutableListOf<String>()
        val lines = StringBuilder()
        lines.append(
            JSONObject()
                .put("format", "watchrss-book")
                .put("version", 1)
                .put("title", "Batch Test Novel")
                .put("sourceUrl", sourceUrl)
                .put("kind", "txt")
                .put("chapterCount", chapterCount)
                .toString()
        ).append('\n')
        for (index in 1..chapterCount) {
            val title = "Chapter $index"
            val contentText = "Body text for chapter $index."
            val url = ImportedContentIds.txtNovelChapterUrl(bookKey, index, "k$index")
            chapterUrls += url
            hashes += BookSync.chapterHash(index, title, contentText)
            lines.append(
                JSONObject()
                    .put("chapterIndex", index)
                    .put("title", title)
                    .put("url", url)
                    .put("contentText", contentText)
                    .put("contentHtml", JSONObject.NULL)
                    .toString()
            ).append('\n')
        }
        val payload = lines.toString()
        val bytes = payload.toByteArray(Charsets.UTF_8)
        val bookId = BookSync.id(BookSync.fingerprint(hashes))
        val revision = BookPackageFiles.Revision(CloudSnapshotCodec.sha256(bytes), bytes.size.toLong())
        return BuiltPackage(bookId, sourceUrl, chapterUrls, payload, revision)
    }

    private fun sampleArticle(
        articleId: String,
        url: String,
        title: String,
        contentText: String,
        rssSourceUrl: String?
    ): PhoneArticleEntity = PhoneArticleEntity(
        articleId = articleId,
        sourceDeviceId = "phone",
        url = url,
        title = title,
        siteName = "Test",
        excerpt = "",
        contentHtml = null,
        contentText = contentText,
        imageUrl = null,
        contentHash = CloudSnapshotCodec.sha256(contentText.toByteArray()),
        importedAt = 1L,
        updatedAt = 1L,
        independentSaved = false,
        independentChangedAt = 0L,
        independentSortOrder = 0L,
        rssSourceUrl = rssSourceUrl,
        rssSourceTitle = "Test Source",
        favoriteSaved = false,
        favoriteChangedAt = 0L,
        favoriteSortOrder = 0L,
        watchLaterSaved = false,
        watchLaterChangedAt = 0L,
        watchLaterSortOrder = 0L,
        deleted = false,
        deletedAt = 0L
    )

    @Test
    fun legacyPackageImportBatchesUrlLookupWithoutFullLibraryScan() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val root = File(context.cacheDir, "book-batch-${System.nanoTime()}").apply { mkdirs() }
        val executedQueries = Collections.synchronizedList(mutableListOf<Pair<String, Int>>())
        val recordingCallback = RoomDatabase.QueryCallback { sqlQuery, bindArgs ->
            executedQueries += sqlQuery to bindArgs.size
        }
        val db = Room.inMemoryDatabaseBuilder(context, PhoneCompanionDatabase::class.java)
            .allowMainThreadQueries()
            .setQueryCallback(recordingCallback, Executor { it.run() })
            .build()
        try {
            val pkg = buildLegacyBookPackage("batch-book", chapterCount = 600)

            // Seed unrelated RSS articles and existing legacy chapter rows across both 500-URL batches.
            val unrelatedArticle = sampleArticle(
                articleId = "rss-unrelated-1",
                url = "https://example.com/unrelated-1",
                title = "Unrelated RSS",
                contentText = "Unrelated content",
                rssSourceUrl = "https://example.com/feed.xml"
            )
            val legacyCh1 = sampleArticle(
                articleId = "legacy-article-ch-1",
                url = pkg.chapterUrls[0],
                title = "Chapter 1",
                contentText = "",
                rssSourceUrl = pkg.sourceUrl
            )
            val legacyCh500 = sampleArticle(
                articleId = "legacy-article-ch-500",
                url = pkg.chapterUrls[499],
                title = "Chapter 500",
                contentText = "Body text for chapter 500.",
                rssSourceUrl = pkg.sourceUrl
            )
            val legacyCh501 = sampleArticle(
                articleId = "legacy-article-ch-501",
                url = pkg.chapterUrls[500],
                title = "Chapter 501",
                contentText = "",
                rssSourceUrl = pkg.sourceUrl
            )
            val legacyCh600 = sampleArticle(
                articleId = "legacy-article-ch-600",
                url = pkg.chapterUrls[599],
                title = "Chapter 600",
                contentText = "Body text for chapter 600.",
                rssSourceUrl = pkg.sourceUrl
            )
            db.phoneArticleDao().upsertAll(
                listOf(unrelatedArticle, legacyCh1, legacyCh500, legacyCh501, legacyCh600)
            )

            executedQueries.clear()

            val stage = File(root, "pkg.jsonl").apply { writeText(pkg.payload) }
            val store = ImportedBookStore(db, File(root, "books"), null, "phone")
            val changed = store.receiveVerifiedPackage(pkg.bookId, stage, pkg.revision) {}
            assertTrue("Expected rows to be written", changed > 0)

            // Verify no full-library getAllMetadataForSync scan occurred during import.
            val fullLibraryScans = executedQueries.filter { (sql, _) ->
                sql.contains("substr(contentHtml, 1, 1024)", ignoreCase = true) &&
                    !sql.contains("WHERE", ignoreCase = true)
            }
            assertTrue(
                "Expected no full-library article metadata scan inside write transaction, found: $fullLibraryScans",
                fullLibraryScans.isEmpty()
            )

            // Verify batched URL lookup was executed in chunks <= 500 (600 chapters -> 500 + 100).
            val batchedUrlQueries = executedQueries.filter { (sql, _) ->
                sql.contains("SELECT articleId, url FROM phone_articles WHERE url IN", ignoreCase = true)
            }
            assertEquals("Expected 2 batched URL lookup queries for 600 chapters", 2, batchedUrlQueries.size)
            assertTrue(batchedUrlQueries.all { (_, argCount) -> argCount in 1..500 })
            assertEquals(listOf(500, 100), batchedUrlQueries.map { it.second })

            // Verify book metadata, chapter mappings, reused legacy IDs, repaired bodies, and unrelated row.
            assertNotNull(db.bookDao().get(pkg.bookId))
            val chapters = db.bookDao().chapters(pkg.bookId).associateBy { it.chapterIndex }
            assertEquals(600, chapters.size)
            assertEquals("legacy-article-ch-1", chapters[1]?.articleId)
            assertEquals("legacy-article-ch-500", chapters[500]?.articleId)
            assertEquals("legacy-article-ch-501", chapters[501]?.articleId)
            assertEquals("legacy-article-ch-600", chapters[600]?.articleId)
            assertEquals(BookSync.articleId(pkg.bookId, 2), chapters[2]?.articleId)

            assertEquals("Body text for chapter 1.", db.phoneArticleDao().getById("legacy-article-ch-1")?.contentText)
            assertEquals("Body text for chapter 501.", db.phoneArticleDao().getById("legacy-article-ch-501")?.contentText)
            assertEquals("Unrelated content", db.phoneArticleDao().getById("rss-unrelated-1")?.contentText)
        } finally {
            db.close()
            root.deleteRecursively()
        }
    }

    @Test
    fun legacyPackageImportRollsBackAtomicallyWhenCommitDenied() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val root = File(context.cacheDir, "book-atomic-${System.nanoTime()}").apply { mkdirs() }
        val db = Room.inMemoryDatabaseBuilder(context, PhoneCompanionDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val pkg = buildLegacyBookPackage("atomic-book", chapterCount = 12)
            val preExisting = sampleArticle(
                articleId = "keep-me",
                url = "https://example.com/keep",
                title = "Keep",
                contentText = "Original",
                rssSourceUrl = "https://example.com/feed.xml"
            )
            db.phoneArticleDao().upsert(preExisting)

            val stage = File(root, "pkg.jsonl").apply { writeText(pkg.payload) }
            val dir = File(root, "books")
            val store = ImportedBookStore(db, dir, null, "phone")

            val result = runCatching {
                store.receiveVerifiedPackage(
                    id = pkg.bookId,
                    input = stage,
                    revision = pkg.revision,
                    admitCommit = { throw IllegalStateException("abort_whole_book") }
                ) {}
            }
            assertTrue(result.isFailure)
            assertEquals("abort_whole_book", result.exceptionOrNull()?.message)

            // Whole book must be rolled back atomically; pre-existing library article untouched.
            assertNull(db.bookDao().get(pkg.bookId))
            assertTrue(db.bookDao().chapters(pkg.bookId).isEmpty())
            assertEquals(listOf("keep-me"), db.phoneArticleDao().getAllIds())
            assertFalse(File(dir, "${pkg.bookId}.jsonl").exists())
        } finally {
            db.close()
            root.deleteRecursively()
        }
    }
}

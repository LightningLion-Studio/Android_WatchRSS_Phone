package com.lightningstudio.watchrss.phone.data.db

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.lightningstudio.watchrss.phone.data.book.BookEntity
import com.lightningstudio.watchrss.phone.data.book.BookReadingEntity
import com.lightningstudio.watchrss.phone.syncv2.SyncV2Fixtures
import com.lightningstudio.watchrss.phone.syncv2.SyncV2Projection
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35], application = android.app.Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class ChunkedInQuerySafetyTest {

    private lateinit var database: PhoneCompanionDatabase

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            PhoneCompanionDatabase::class.java
        ).allowMainThreadQueries().build()
    }

    @After
    fun tearDown() {
        database.close()
    }

    private fun testArticle(id: String, url: String, title: String, hash: String, time: Long) =
        PhoneArticleEntity(
            articleId = id,
            sourceDeviceId = "phone",
            url = url,
            title = title,
            siteName = "Example",
            excerpt = "",
            contentHtml = null,
            contentText = "",
            imageUrl = null,
            contentHash = hash,
            importedAt = time,
            updatedAt = time,
            independentSaved = false,
            independentChangedAt = 0L,
            independentSortOrder = 0L,
            rssSourceUrl = "https://example.com/feed.xml",
            rssSourceTitle = "Example",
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
    fun upsertRssIdentityRowsDeletesMoreThan1000RetiredIdsWithoutSqliteLimitError() = runTest {
        val articleDao = database.phoneArticleDao()
        val retiredIds = (1..1200).map { "legacy-article-$it" }
        val legacyRows = retiredIds.map { id ->
            testArticle(id, "https://example.com/$id", "Title $id", "hash-$id", 100L)
        }
        articleDao.upsertAll(legacyRows)

        val replacement = testArticle(
            "replacement-article-1",
            "https://example.com/replacement-1",
            "Replacement",
            "hash-rep",
            200L
        )
        articleDao.upsertRssIdentityRows(listOf(replacement), retiredIds)

        val remainingCount = database.openHelper.readableDatabase
            .query("SELECT COUNT(*) FROM phone_articles")
            .use {
                it.moveToFirst()
                it.getInt(0)
            }
        assertEquals(1, remainingCount)
    }

    @Test
    fun bookReadingBatchHandlesMoreThan1000ChapterIndicesWithoutSqliteLimitError() = runTest {
        val bookDao = database.bookDao()
        val bookId = "book-chunk-test"
        bookDao.put(
            BookEntity(
                bookId = bookId,
                stateJson = """{"bookId":"$bookId","title":"Big Book","chapterCount":1200,"deleted":false}""",
                packageSha256 = "sha",
                packageBytes = 1024L
            )
        )
        val indices = (1..1200).toList()
        for (idx in indices) {
            bookDao.putReading(
                BookReadingEntity(
                    bookId = bookId,
                    chapterIndex = idx,
                    stateJson = """{"chapterIndex":$idx,"isRead":true}"""
                )
            )
        }

        val batch = bookDao.readingBatch(bookId, indices)
        assertEquals(1200, batch.size)
        assertEquals(indices, batch.map { it.chapterIndex }.sorted())
    }

    @Test
    fun syncV2ProjectionSelectionHandlesMoreThan1000EntityKeysWithoutSqliteLimitError() {
        val projection = SyncV2Projection(
            db = database.openHelper.writableDatabase,
            identity = SyncV2Fixtures.identity(),
            localKey = SyncV2Fixtures.localKey,
            enabled = true
        ).also { it.install() }
        val ids = (1..1200).mapTo(linkedSetOf()) { "entity-key-%04d".format(it) }

        // These all route through SyncV2Projection's chunked IN (...) helper.
        assertTrue(projection.cloudRows(ids).isEmpty())
        assertTrue(projection.accountOriginalCandidateIds(ids).isEmpty())
        assertTrue(projection.accountBindings(ids).isEmpty())
        projection.close()
    }
}

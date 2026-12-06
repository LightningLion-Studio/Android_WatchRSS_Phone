package com.lightningstudio.watchrss.phone.data.repo

import android.app.Application
import android.content.Context
import androidx.room.Room
import com.lightningstudio.watchrss.phone.data.db.PhoneArticleEntity
import com.lightningstudio.watchrss.phone.data.db.PhoneCompanionDatabase
import com.lightningstudio.watchrss.phone.data.local.FileArticleContentStore
import com.lightningstudio.watchrss.phone.data.model.ImportedContentIds
import kotlinx.coroutines.runBlocking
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
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35], application = Application::class)
class RssArticleRetentionTest {
    @Test
    fun defaultRetentionLimitIs200Mb() {
        assertEquals(200L * 1024L * 1024L, PhoneCompanionRepository.DEFAULT_RSS_ARTICLE_RETENTION_BYTES)
    }

    @Test
    fun prunesOldestOrdinaryRssArticlesBeyondLimitAndProtectsSavedImportedAndBookChapters() = runBlocking {
        val context: Context = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(context, PhoneCompanionDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val textDir = File(context.filesDir, "test_rss_retention_text_${System.nanoTime()}")
            val contentStore = FileArticleContentStore(textDir)
            val repository = PhoneCompanionRepository(
                savedItemDao = db.phoneSavedItemDao(),
                articleDao = db.phoneArticleDao(),
                rssSourceDao = db.phoneRssSourceDao(),
                deviceId = "phone-test",
                syncChangeLogDao = db.syncChangeLogDao(),
                syncPeerStateDao = db.syncPeerStateDao(),
                articleContentStore = contentStore,
                appMetaDao = db.appMetaDao()
            )

            val payload = "A".repeat(4_000)
            val newestMarker = contentStore.storeText("rss-newest", "N".repeat(2_000))
            val oldMarker = contentStore.storeText("rss-oldest", "O".repeat(2_000))

            val rssNewest = rssArticle("rss-newest", updatedAt = 5_000L, contentText = newestMarker)
            val rssMiddle = rssArticle("rss-middle", updatedAt = 4_000L, contentText = payload)
            val rssOlder = rssArticle("rss-older", updatedAt = 3_000L, contentText = payload)
            val rssOldest = rssArticle("rss-oldest", updatedAt = 2_000L, contentText = oldMarker)
            val rssTinyAncient = rssArticle("rss-ancient-tiny", updatedAt = 1_000L, contentText = "tiny")

            val favoriteOld = rssArticle("rss-favorite", updatedAt = 100L, contentText = payload, favoriteSaved = true)
            val watchLaterOld = rssArticle("rss-watchlater", updatedAt = 100L, contentText = payload, watchLaterSaved = true)
            val independentOld = rssArticle("rss-independent", updatedAt = 100L, contentText = payload, independentSaved = true)
            val importedArticle = rssArticle(
                id = "imported-txt",
                updatedAt = 100L,
                contentText = payload,
                url = ImportedContentIds.txtArticleUrl("sample"),
                rssSourceUrl = ImportedContentIds.ROOT_SOURCE_URL
            )
            val bookChapterArticle = rssArticle("book-chapter-1", updatedAt = 100L, contentText = payload)

            db.phoneArticleDao().upsertAll(
                listOf(
                    rssNewest,
                    rssMiddle,
                    rssOlder,
                    rssOldest,
                    rssTinyAncient,
                    favoriteOld,
                    watchLaterOld,
                    independentOld,
                    importedArticle,
                    bookChapterArticle
                )
            )
            db.openHelper.writableDatabase.execSQL(
                "INSERT INTO imported_book_chapters (bookId, chapterIndex, articleId) VALUES (?, ?, ?)",
                arrayOf<Any>("book-1", 0, bookChapterArticle.articleId)
            )

            // Budget allows rssNewest (~2.4 KB) + rssMiddle (~4.4 KB) = ~6.8 KB, but NOT rssOlder (~4.4 KB).
            val evicted = repository.pruneRssArticlesToByteLimit(maxBytes = 8_000L)
            assertEquals(3, evicted)

            assertNotNull(db.phoneArticleDao().getBodyMetadataById("rss-newest"))
            assertNotNull(db.phoneArticleDao().getBodyMetadataById("rss-middle"))
            assertNull(db.phoneArticleDao().getBodyMetadataById("rss-older"))
            assertNull(db.phoneArticleDao().getBodyMetadataById("rss-oldest"))
            assertNull(db.phoneArticleDao().getBodyMetadataById("rss-ancient-tiny"))

            // Protected records must remain intact.
            assertNotNull(db.phoneArticleDao().getBodyMetadataById("rss-favorite"))
            assertNotNull(db.phoneArticleDao().getBodyMetadataById("rss-watchlater"))
            assertNotNull(db.phoneArticleDao().getBodyMetadataById("rss-independent"))
            assertNotNull(db.phoneArticleDao().getBodyMetadataById("imported-txt"))
            assertNotNull(db.phoneArticleDao().getBodyMetadataById("book-chapter-1"))

            // Externalized file for retained article stays; evicted article's file is pruned.
            assertTrue(contentStore.loadText(newestMarker) != null)
            assertFalse(contentStore.loadText(oldMarker) != null)
        } finally {
            db.close()
        }
    }

    private fun rssArticle(
        id: String,
        updatedAt: Long,
        contentText: String,
        url: String = "https://example.com/posts/$id",
        rssSourceUrl: String? = "https://example.com/feed.xml",
        favoriteSaved: Boolean = false,
        watchLaterSaved: Boolean = false,
        independentSaved: Boolean = false
    ): PhoneArticleEntity = PhoneArticleEntity(
        articleId = id,
        sourceDeviceId = "phone-test",
        url = url,
        title = "Title $id",
        siteName = "Example",
        excerpt = "Excerpt $id",
        contentHtml = null,
        contentText = contentText,
        imageUrl = null,
        contentHash = "hash-$id",
        importedAt = updatedAt,
        updatedAt = updatedAt,
        independentSaved = independentSaved,
        independentChangedAt = if (independentSaved) updatedAt else 0L,
        independentSortOrder = 0L,
        rssSourceUrl = rssSourceUrl,
        rssSourceTitle = "Example Feed",
        favoriteSaved = favoriteSaved,
        favoriteChangedAt = if (favoriteSaved) updatedAt else 0L,
        favoriteSortOrder = 0L,
        watchLaterSaved = watchLaterSaved,
        watchLaterChangedAt = if (watchLaterSaved) updatedAt else 0L,
        watchLaterSortOrder = 0L,
        deleted = false,
        deletedAt = 0L
    )
}

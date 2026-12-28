package com.lightningstudio.watchrss.phone.data.repo

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.lightningstudio.watchrss.phone.data.db.PhoneArticleEntity
import com.lightningstudio.watchrss.phone.data.db.PhoneCompanionDatabase
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35], application = Application::class)
class LegacyReadingProgressMigrationTest {

    private lateinit var database: PhoneCompanionDatabase
    private lateinit var repository: PhoneCompanionRepository

    @Before
    fun setUp() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        database = Room.inMemoryDatabaseBuilder(app, PhoneCompanionDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repository = PhoneCompanionRepository(
            savedItemDao = database.phoneSavedItemDao(),
            articleDao = database.phoneArticleDao(),
            rssSourceDao = database.phoneRssSourceDao(),
            deviceId = "phone-test",
            syncChangeLogDao = database.syncChangeLogDao(),
            syncPeerStateDao = database.syncPeerStateDao(),
            appMetaDao = database.appMetaDao()
        )
    }

    @After
    fun tearDown() {
        database.close()
    }

    private fun sampleArticle(
        articleId: String,
        progress: Float,
        body: String = "a".repeat(100)
    ) = PhoneArticleEntity(
        articleId = articleId,
        url = "https://example.com/$articleId",
        title = "Title $articleId",
        siteName = "example.com",
        excerpt = body.take(20),
        contentText = body,
        contentHtml = null,
        imageUrl = null,
        contentHash = "hash-$articleId",
        sourceDeviceId = "phone-test",
        importedAt = 1000L,
        updatedAt = 1000L,
        independentSaved = true,
        independentChangedAt = 1000L,
        independentSortOrder = 0L,
        rssSourceUrl = null,
        rssSourceTitle = null,
        favoriteSaved = false,
        favoriteChangedAt = 0L,
        favoriteSortOrder = 0L,
        watchLaterSaved = false,
        watchLaterChangedAt = 0L,
        watchLaterSortOrder = 0L,
        deleted = false,
        deletedAt = 0L,
        readingProgress = progress,
        readingPositionBytes = 0L,
        readingPositionContentHash = ""
    )

    @Test
    fun tinyPositiveProgressRoundingToZeroDoesNotWriteOrLoop() = runBlocking {
        val article = sampleArticle("article-zero-round", progress = 0.001f)
        database.phoneArticleDao().upsert(article)

        // Repeated reads and Flow observation must not write or grow sync_change_log.
        repeat(5) {
            val loaded = repository.getArticle("article-zero-round")
            assertNotNull(loaded)
            assertEquals(0L, loaded!!.readingPositionBytes)
        }
        val emitted = withTimeout(2_000L) {
            repository.observeArticle("article-zero-round").take(1).toList()
        }
        assertEquals(1, emitted.size)
        assertEquals(0L, emitted.single()!!.readingPositionBytes)
        assertEquals(0L, database.syncChangeLogDao().maxSeq())
    }

    @Test
    fun nonZeroRoundedProgressMigratesOnceAndDoesNotRepeat() = runBlocking {
        val article = sampleArticle("article-half", progress = 0.5f)
        database.phoneArticleDao().upsert(article)

        val first = repository.getArticle("article-half")
        assertNotNull(first)
        assertEquals(50L, first!!.readingPositionBytes)

        val second = repository.getArticle("article-half")
        assertNotNull(second)
        assertEquals(50L, second!!.readingPositionBytes)

        assertEquals(1L, database.syncChangeLogDao().maxSeq())
        val changedIds = database.syncChangeLogDao().entityIdsChangedAfter("article", 0L)
        assertEquals(listOf("article-half"), changedIds)
    }
}

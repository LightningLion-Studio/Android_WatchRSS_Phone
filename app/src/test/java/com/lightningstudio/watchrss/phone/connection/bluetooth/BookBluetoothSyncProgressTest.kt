package com.lightningstudio.watchrss.phone.connection.bluetooth

import androidx.room.Room
import com.lightningstudio.watchrss.phone.data.book.BookSync
import com.lightningstudio.watchrss.phone.data.book.ImportedBookStore
import com.lightningstudio.watchrss.phone.data.db.PhoneArticleEntity
import com.lightningstudio.watchrss.phone.data.db.PhoneCompanionDatabase
import com.lightningstudio.watchrss.phone.data.db.PhoneRssSourceEntity
import com.lightningstudio.watchrss.phone.data.model.ImportedContentIds
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class BookBluetoothSyncProgressTest {
    private lateinit var root: File
    private lateinit var db: PhoneCompanionDatabase
    private lateinit var store: ImportedBookStore

    @Before
    fun setUp() {
        root = File(RuntimeEnvironment.getApplication().cacheDir, "book-prog-${System.nanoTime()}").apply { mkdirs() }
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), PhoneCompanionDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        store = ImportedBookStore(db, File(root, "books"), null, "phone")
    }

    @After
    fun tearDown() {
        db.close()
        root.deleteRecursively()
    }

    @Test
    fun chunkedBookUploadReportsLiveMonotonicProgressBeforeCompletion() = runBlocking {
        // Create a multi-chunk book (> 3 * 64KB = ~220KB so it splits into 4 chunks)
        val sourceUrl = ImportedContentIds.epubSourceUrl("progress-book")
        db.phoneRssSourceDao().upsert(
            PhoneRssSourceEntity(
                url = sourceUrl,
                sourceDeviceId = "phone",
                title = "长篇测试书",
                description = "EPUB",
                siteUrl = null,
                imageUrl = null,
                createdAt = 100L,
                updatedAt = 100L,
                sortOrder = 100L,
                isPinned = false,
                deleted = false,
                deletedAt = 0L
            )
        )
        val chapterText = "测试正文内容".repeat(12_000) // ~216KB UTF-8
        val chapterUrl = ImportedContentIds.epubChapterUrl("progress-book", 1, "ch1")
        db.phoneArticleDao().upsert(
            PhoneArticleEntity(
                articleId = "art-prog-1",
                sourceDeviceId = "phone",
                url = chapterUrl,
                title = "第一章",
                siteName = "",
                excerpt = "测试",
                contentHtml = null,
                contentText = chapterText,
                imageUrl = null,
                contentHash = "h1",
                importedAt = 100L,
                updatedAt = 100L,
                independentSaved = false,
                independentChangedAt = 0L,
                independentSortOrder = 0L,
                rssSourceUrl = sourceUrl,
                rssSourceTitle = "长篇测试书",
                favoriteSaved = false,
                favoriteChangedAt = 0L,
                favoriteSortOrder = 0L,
                watchLaterSaved = false,
                watchLaterChangedAt = 0L,
                watchLaterSortOrder = 0L,
                deleted = false,
                deletedAt = 0L
            )
        )
        store.ensureRegistered()
        val book = store.manifests().single()
        val bookId = book.getString("bookId")
        val (_, _) = requireNotNull(store.packageForSync(bookId))

        val reportedProgress = mutableListOf<Int>()
        val chunksReceived = mutableListOf<Int>()
        val sync = BookBluetoothSync(store, "phone", File(root, "staging")) { req ->
            val phase = req.getString("phase")
            val reply = JSONObject().put("action", "syncBooks").put("version", 1).put("success", true).put("phase", phase)
            when (phase) {
                "manifest" -> reply
                    .put("books", JSONArray())
                    .put("missingBookIds", JSONArray().put(bookId))
                "body" -> {
                    val idx = req.getInt("chunkIndex")
                    val cnt = req.getInt("chunkCount")
                    chunksReceived.add(idx)
                    reply
                        .put("received", true)
                        .put("complete", idx == cnt - 1)
                }
                "reading" -> reply
                    .put("states", JSONArray())
                    .put("hasMore", false)
                    .put("nextAfter", 0)
                else -> error("Unexpected phase $phase")
            }
        }
        sync.onProgress = { pct -> reportedProgress.add(pct) }

        sync.sync()

        assertTrue("Expected multi-chunk upload, got ${chunksReceived.size} chunks", chunksReceived.size >= 3)
        // Must have reported intermediate live percentages strictly between 5 and 90, NOT stuck at 0%!
        val intermediate = reportedProgress.filter { it in 6..89 }
        assertTrue("Expected live intermediate progress ticks, got $reportedProgress", intermediate.size >= 2)
        // Must be strictly monotonic and reach 100
        assertEquals(reportedProgress.sorted().distinct(), reportedProgress)
        assertEquals(100, reportedProgress.last())
    }
}

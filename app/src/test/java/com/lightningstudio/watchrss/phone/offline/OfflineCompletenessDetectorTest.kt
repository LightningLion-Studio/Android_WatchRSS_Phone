package com.lightningstudio.watchrss.phone.offline

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.lightningstudio.watchrss.phone.data.book.BookChapterEntity
import com.lightningstudio.watchrss.phone.data.book.BookEntity
import com.lightningstudio.watchrss.phone.data.book.BookPackageFiles
import com.lightningstudio.watchrss.phone.data.db.PhoneArticleEntity
import com.lightningstudio.watchrss.phone.data.db.PhoneCompanionDatabase
import com.lightningstudio.watchrss.phone.data.local.FileArticleContentStore
import com.lightningstudio.watchrss.phone.syncv2.SyncV2Codec
import com.lightningstudio.watchrss.phone.syncv3.SyncV3Entity
import com.lightningstudio.watchrss.phone.syncv3.SyncV3EntityKey
import com.lightningstudio.watchrss.phone.syncv3.SyncV3Keys
import com.lightningstudio.watchrss.phone.syncv3.SyncV3RoomStore
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class OfflineCompletenessDetectorTest {
    private lateinit var database: PhoneCompanionDatabase
    private lateinit var tempDir: File
    private lateinit var booksDir: File
    private lateinit var contentStore: FileArticleContentStore
    private lateinit var v3Store: SyncV3RoomStore
    private val scope = "acct-scope"
    private val keys = SyncV3Keys("11111111-2222-4333-8444-555555555555") { ByteArray(32) }
    private val hlc = "1735689600000-0000-watch"

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("offline-detector-test-").toFile()
        booksDir = File(tempDir, "imported_books").apply { mkdirs() }
        contentStore = FileArticleContentStore(File(tempDir, "imported_text").apply { mkdirs() })
        database = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            PhoneCompanionDatabase::class.java
        ).allowMainThreadQueries().build()
    }

    @After
    fun tearDown() {
        database.close()
        tempDir.deleteRecursively()
    }

    private fun initV3Store(): SyncV3RoomStore {
        if (!::v3Store.isInitialized) {
            v3Store = SyncV3RoomStore(database, scope, keys, "phone", {})
        }
        return v3Store
    }

    private fun detector(activeScope: String? = scope) = OfflineCompletenessDetector(
        database = database,
        booksDirectory = booksDir,
        articleContentStore = contentStore,
        activeScope = { activeScope }
    )

    @Test
    fun freshDatabaseWithoutSyncV3TableReturnsEmptySnapshot() = runTest {
        val snapshot = detector().scan()
        assertTrue(snapshot.incompleteBooks.isEmpty())
        assertTrue(snapshot.incompleteArticles.isEmpty())
        assertTrue(snapshot.cloudOnlyKeys().isEmpty())
    }

    @Test
    fun bookDetectsMissingPackagePartialChaptersMissingMarkerAndCompleteOffline() = runTest {
        val store = initV3Store()
        val bookId = "a".repeat(64)
        val sourceUrl = "https://watchrss.local/import-txt-novel/test-book"
        val packageBytes = "sample-package-content".toByteArray(Charsets.UTF_8)
        val packageSha = SyncV2Codec.hex(SyncV2Codec.sha(packageBytes))

        val bookPayload = JSONObject()
            .put("bookId", bookId)
            .put("title", "三体")
            .put("sourceUrl", sourceUrl)
            .put("fingerprint", "f".repeat(64))
            .put("chapterCount", 2)
            .put("kind", "txt")
            .put("sourceHash", packageSha)
            .put("plainTotalBytes", packageBytes.size)
            .put("bodyManifestCid", "b".repeat(64))

        store.adopt(
            library = "lib-1",
            after = "1",
            entities = listOf(SyncV3Entity(SyncV3EntityKey("book", bookId), "1", hlc, bookPayload)),
            union = false
        )

        // 1. Metadata synced only (no local package, no chapters) -> CloudOnly
        val snap1 = detector().scan()
        assertTrue(bookId in snap1.incompleteBooks)
        assertTrue(OfflineItemKey.book(bookId) in snap1.cloudOnlyKeys())
        assertTrue(OfflineItemKey.source(sourceUrl) in snap1.cloudOnlyKeys())
        assertFalse(snap1.incompleteBooks.getValue(bookId).packageOnDisk)

        // 2. Write local package file + imported_books metadata, but only 1 of 2 chapters -> still CloudOnly
        val pkgFile = BookPackageFiles.legacy(booksDir, bookId)
        pkgFile.writeBytes(packageBytes)
        val bookState = JSONObject()
            .put("bookId", bookId)
            .put("fingerprint", "f".repeat(64))
            .put("title", "三体")
            .put("chapterCount", 2)
            .put("sourceUrl", sourceUrl)
            .put("kind", "txt")
            .put("deleted", false)
            .put("deletedAt", 0)
            .put("deletionClock", 0)
            .put("deletedChapters", JSONArray())
            .put("updatedAt", 100)
            .put("sourceDeviceId", "watch")
        database.bookDao().put(BookEntity(bookId, bookState.toString(), packageSha, packageBytes.size.toLong(), sourceUrl))
        database.phoneArticleDao().upsert(sampleArticle("ch-1", "$sourceUrl/chapter/0001", "第一章", "正文一", sourceUrl))
        database.bookDao().putChapters(listOf(BookChapterEntity(bookId, 1, "ch-1")))

        val snap2 = detector().scan()
        assertTrue(bookId in snap2.incompleteBooks)
        assertTrue(snap2.incompleteBooks.getValue(bookId).packageOnDisk)
        assertTrue(snap2.incompleteBooks.getValue(bookId).localReadableChapters == 1)

        // 3. Add chapter 2 with a marker pointing to a missing disk file -> still CloudOnly
        val missingMarker = contentStore.markerFor("ch-2-missing")
        database.phoneArticleDao().upsert(sampleArticle("ch-2", "$sourceUrl/chapter/0002", "第二章", missingMarker, sourceUrl))
        database.bookDao().putChapters(listOf(BookChapterEntity(bookId, 2, "ch-2")))

        val snap3 = detector().scan()
        assertTrue(bookId in snap3.incompleteBooks)
        assertTrue("ch-2" in snap3.incompleteBooks.getValue(bookId).chapterArticleIds)
        assertTrue(OfflineItemKey.article("ch-2") in snap3.cloudOnlyKeys())

        // 4. Persist chapter 2 body locally on disk -> 100% offline-complete!
        val realMarker = contentStore.storeText("ch-2", "第二章完整正文内容")
        database.phoneArticleDao().upsert(sampleArticle("ch-2", "$sourceUrl/chapter/0002", "第二章", realMarker, sourceUrl))

        val snap4 = detector().scan()
        assertFalse(bookId in snap4.incompleteBooks)
        assertFalse(OfflineItemKey.book(bookId) in snap4.cloudOnlyKeys())
        assertFalse(OfflineItemKey.source(sourceUrl) in snap4.cloudOnlyKeys())
        assertFalse(OfflineItemKey.article("ch-2") in snap4.cloudOnlyKeys())
    }

    @Test
    fun articleBookmarkDetectsCloudOnlyUntilBodyPersistedLocally() = runTest {
        val store = initV3Store()
        val articleId = "art-cloud-1"
        val bookmarkPayload = JSONObject()
            .put("bookmarkId", "bm-1")
            .put("itemId", articleId)
            .put("articleId", articleId)
            .put("title", "云端文章")
            .put("url", "https://example.com/posts/1")
            .put("starred", true)
            .put("independent", true)
            .put("bodyManifestCid", "c".repeat(64))

        store.adopt(
            library = "lib-1",
            after = "1",
            entities = listOf(SyncV3Entity(SyncV3EntityKey("bookmark", "bm-1"), "1", hlc, bookmarkPayload)),
            union = false
        )

        // Synced bookmark row in phone_articles has empty contentText/contentHtml -> CloudOnly
        val snapBefore = detector().scan()
        assertTrue(articleId in snapBefore.incompleteArticles)
        assertTrue(OfflineItemKey.article(articleId) in snapBefore.cloudOnlyKeys())

        // Persist body locally -> transitions cleanly to Offline (removed from map)
        database.phoneArticleDao().upsert(
            sampleArticle(articleId, "https://example.com/posts/1", "云端文章", "离线落盘正文", null)
        )
        val snapAfter = detector().scan()
        assertFalse(articleId in snapAfter.incompleteArticles)
        assertFalse(OfflineItemKey.article(articleId) in snapAfter.cloudOnlyKeys())
    }

    private fun sampleArticle(
        articleId: String,
        url: String,
        title: String,
        contentText: String,
        rssSourceUrl: String?
    ) = PhoneArticleEntity(
        articleId = articleId,
        sourceDeviceId = "phone",
        url = url,
        title = title,
        siteName = "test",
        excerpt = "",
        contentHtml = null,
        contentText = contentText,
        imageUrl = null,
        contentHash = "h",
        importedAt = 100L,
        updatedAt = 100L,
        independentSaved = rssSourceUrl == null,
        independentChangedAt = 100L,
        independentSortOrder = 100L,
        rssSourceUrl = rssSourceUrl,
        rssSourceTitle = null,
        favoriteSaved = true,
        favoriteChangedAt = 100L,
        favoriteSortOrder = 100L,
        watchLaterSaved = false,
        watchLaterChangedAt = 0L,
        watchLaterSortOrder = 0L,
        deleted = false,
        deletedAt = 0L
    )
}

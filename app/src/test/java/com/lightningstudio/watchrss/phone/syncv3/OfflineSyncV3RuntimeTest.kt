package com.lightningstudio.watchrss.phone.syncv3

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.lightningstudio.watchrss.phone.data.book.BookSync
import com.lightningstudio.watchrss.phone.data.book.ImportedBookStore
import com.lightningstudio.watchrss.phone.data.db.PhoneCompanionDatabase
import com.lightningstudio.watchrss.phone.data.local.FileArticleContentStore
import com.lightningstudio.watchrss.phone.data.model.ImportedContentIds
import com.lightningstudio.watchrss.phone.offline.OfflineCompletenessDetector
import com.lightningstudio.watchrss.phone.offline.OfflineItemKey
import com.lightningstudio.watchrss.phone.syncv2.SyncV2Codec
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class OfflineSyncV3RuntimeTest {
    @get:Rule val scratch = TemporaryFolder()
    private val account = "11111111-2222-4333-8444-555555555555"
    private val library = "66666666-7777-4888-8999-aaaaaaaaaaaa"
    private val scope = "account"
    private val hlc = "1735689600000-0000-watch"
    private val rootKey = ByteArray(32) { (it + 1).toByte() }
    private val keys = SyncV3Keys(account) { rootKey.copyOf() }
    private val blobCodec = SyncV3BlobCodec(keys)

    private lateinit var room: PhoneCompanionDatabase
    private lateinit var store: SyncV3RoomStore
    private lateinit var booksDir: File
    private lateinit var contentStore: FileArticleContentStore
    private lateinit var bookStore: ImportedBookStore

    @Before
    fun setUp() {
        room = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            PhoneCompanionDatabase::class.java
        ).allowMainThreadQueries().build()
        store = SyncV3RoomStore(room, scope, keys, "phone", {})
        booksDir = scratch.newFolder("imported_books")
        contentStore = FileArticleContentStore(scratch.newFolder("imported_text"))
        bookStore = ImportedBookStore(room, booksDir, contentStore, "phone")
    }

    @After
    fun tearDown() {
        room.close()
    }

    private fun mockHttp(blobs: Map<String, ByteArray>): SyncV3Http =
        SyncV3Http("https://example.invalid", "phone") { builder ->
            val req = builder.build()
            val path = req.url.encodedPath.substringAfter("/sync/v3/")
            val responseBuilder = Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
            when {
                path == "status" -> {
                    val body = JSONObject()
                        .put("migrationState", "v3_ready")
                        .put("libraryId", library)
                        .put("activeKeyVersion", 1)
                        .put("writable", true)
                        .toString()
                    responseBuilder.code(200).message("OK").body(body.toResponseBody())
                }
                path.startsWith("blobs/") -> {
                    val cid = path.substringAfter("blobs/").substringBefore("/")
                    val bytes = blobs[cid]
                    if (bytes == null) {
                        responseBuilder.code(404).message("Not Found")
                            .body(JSONObject().put("error", "not_found").toString().toResponseBody())
                    } else {
                        val range = req.header("Range")?.removePrefix("bytes=")?.split('-')?.map(String::toInt)
                        val slice = if (range == null) bytes else bytes.copyOfRange(range[0], range[1] + 1)
                        val code = if (range == null) 200 else 206
                        responseBuilder.code(code).message("OK")
                            .header("ETag", "\"$cid\"")
                            .header("Content-Length", slice.size.toString())
                            .apply { if (range != null) header("Content-Range", "bytes ${range[0]}-${range[1]}/${bytes.size}") }
                            .body((if (req.method == "HEAD") ByteArray(0) else slice).toResponseBody())
                    }
                }
                else -> responseBuilder.code(404).message("Not Found").body("{}".toResponseBody())
            }.build()
        }

    @Test
    fun downloadBookOfflinePersistsAllChaptersAndClearsCloudOnlyStatus() = runBlocking {
        val sourceUrl = ImportedContentIds.txtNovelSourceUrl("demo-novel")
        val ch1Url = ImportedContentIds.txtNovelChapterUrl("demo-novel", 1, "ch1")
        val ch2Url = ImportedContentIds.txtNovelChapterUrl("demo-novel", 2, "ch2")
        val ch1Text = "第一章正文内容".repeat(120)
        val ch2Text = "第二章正文内容".repeat(120)
        val fingerprint = BookSync.fingerprint(
            listOf(
                BookSync.chapterHash(1, "第一章", ch1Text),
                BookSync.chapterHash(2, "第二章", ch2Text)
            )
        )
        val bookId = BookSync.id(fingerprint)
        val packageFile = scratch.newFile("source-book.jsonl")
        packageFile.bufferedWriter(Charsets.UTF_8).use { out ->
            out.append(
                BookSync.canonical(
                    JSONObject()
                        .put("format", "watchrss-book")
                        .put("version", 1)
                        .put("title", "测试小说")
                        .put("chapterCount", 2)
                        .put("sourceUrl", sourceUrl)
                        .put("kind", "txt")
                )
            ).append('\n')
            out.append(
                BookSync.canonical(
                    JSONObject()
                        .put("chapterIndex", 1)
                        .put("title", "第一章")
                        .put("contentText", ch1Text)
                        .put("contentHtml", JSONObject.NULL)
                        .put("url", ch1Url)
                )
            ).append('\n')
            out.append(
                BookSync.canonical(
                    JSONObject()
                        .put("chapterIndex", 2)
                        .put("title", "第二章")
                        .put("contentText", ch2Text)
                        .put("contentHtml", JSONObject.NULL)
                        .put("url", ch2Url)
                )
            ).append('\n')
        }
        val sourceHash = SyncV2Codec.hex(SyncV2Codec.sha(packageFile.readBytes()))
        val serverBlobs = linkedMapOf<String, ByteArray>()
        val packed = SyncV3Books.repack(
            source = packageFile,
            scratch = scratch.root,
            expectedHash = sourceHash,
            expectedChapters = 2,
            codec = blobCodec,
            version = 1L
        ) { cid, wire ->
            serverBlobs[cid] = wire
        }

        val bookPayload = JSONObject()
            .put("bookId", bookId)
            .put("title", "测试小说")
            .put("sourceUrl", sourceUrl)
            .put("fingerprint", fingerprint)
            .put("chapterCount", 2)
            .put("kind", "txt")
            .put("sourceHash", sourceHash)
            .put("plainTotalBytes", packageFile.length())
            .put("bodyManifestCid", packed.body.cid)
            .put("catalogCid", packed.catalog.cid)

        store.adopt(
            library = library,
            after = "1",
            entities = listOf(SyncV3Entity(SyncV3EntityKey("book", bookId), "1", hlc, bookPayload)),
            union = false
        )

        val detector = OfflineCompletenessDetector(room, booksDir, contentStore) { scope }
        val before = detector.scan()
        assertTrue(bookId in before.incompleteBooks)
        assertTrue(OfflineItemKey.source(sourceUrl) in before.cloudOnlyKeys())

        var yieldChecks = 0
        val progressSteps = mutableListOf<Float>()
        SyncV3PhoneRuntime(
            http = mockHttp(serverBlobs),
            database = room,
            scope = scope,
            accountId = account,
            device = "phone",
            roots = mapOf(1 to rootKey.copyOf()),
            scratch = scratch.newFolder("rt-scratch"),
            files = scratch.root,
            books = bookStore,
            check = {}
        ).use { runtime ->
            val ok = runtime.downloadBookOffline(
                bookId = bookId,
                beforeChunk = { yieldChecks++ },
                onProgress = { progressSteps.add(it) }
            )
            assertTrue(ok)
        }

        assertTrue(yieldChecks >= 2)
        assertTrue(progressSteps.isNotEmpty())
        assertEquals(1f, progressSteps.last(), 0.001f)
        assertEquals(2, room.bookDao().chapters(bookId).size)

        val after = detector.scan()
        assertFalse(bookId in after.incompleteBooks)
        assertFalse(OfflineItemKey.source(sourceUrl) in after.cloudOnlyKeys())
    }

    @Test
    fun downloadArticleBodyOfflineDecryptsRssBodyBlob() = runBlocking {
        val articleId = "article-v3-1"
        val bodyJson = JSONObject()
            .put("contentText", "这是一篇云端同步文章的完整离线正文。")
            .put("contentHtml", "<p>这是一篇云端同步文章的完整离线正文。</p>")
            .put("excerpt", "这是一篇云端同步文章")
            .toString()
            .toByteArray(Charsets.UTF_8)

        val serverBlobs = linkedMapOf<String, ByteArray>()
        val packed = SyncV3BlobPacker.pack(
            codec = blobCodec,
            kind = SyncV3BlobKind.RSS_BODY,
            version = 1L,
            hash = SyncV2Codec.sha(bodyJson),
            total = bodyJson.size.toLong(),
            group = 4,
            read = { index, length -> bodyJson.copyOfRange(index * V3_BLOCK, index * V3_BLOCK + length) },
            write = { cid, wire -> serverBlobs[cid] = wire }
        )

        val bookmarkPayload = JSONObject()
            .put("bookmarkId", "bm-v3-1")
            .put("itemId", articleId)
            .put("articleId", articleId)
            .put("title", "云端文章")
            .put("url", "https://example.com/article-v3-1")
            .put("starred", true)
            .put("independent", true)
            .put("bodyManifestCid", packed.cid)

        store.adopt(
            library = library,
            after = "1",
            entities = listOf(SyncV3Entity(SyncV3EntityKey("bookmark", "bm-v3-1"), "1", hlc, bookmarkPayload)),
            union = false
        )

        val detector = OfflineCompletenessDetector(room, booksDir, contentStore) { scope }
        assertTrue(articleId in detector.scan().incompleteArticles)

        val downloaded = SyncV3PhoneRuntime(
            http = mockHttp(serverBlobs),
            database = room,
            scope = scope,
            accountId = account,
            device = "phone",
            roots = mapOf(1 to rootKey.copyOf()),
            scratch = scratch.newFolder("rt-art-scratch"),
            files = scratch.root,
            books = bookStore,
            check = {}
        ).use { runtime ->
            runtime.downloadArticleBodyOffline(articleId)
        }

        assertNotNull(downloaded)
        assertEquals("这是一篇云端同步文章的完整离线正文。", downloaded!!.contentText)
        assertEquals("<p>这是一篇云端同步文章的完整离线正文。</p>", downloaded.contentHtml)
    }
}

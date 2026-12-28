package com.lightningstudio.watchrss.phone.syncv3

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.lightningstudio.watchrss.phone.data.book.BookPackageFiles
import com.lightningstudio.watchrss.phone.data.book.ImportedBookStore
import com.lightningstudio.watchrss.phone.data.db.PhoneArticleEntity
import com.lightningstudio.watchrss.phone.data.db.PhoneCompanionDatabase
import com.lightningstudio.watchrss.phone.data.db.PhoneRssSourceEntity
import com.lightningstudio.watchrss.phone.data.model.ImportedContentIds
import com.lightningstudio.watchrss.phone.data.note.NoteAssetFiles
import com.lightningstudio.watchrss.phone.data.repo.PhoneCompanionRepository
import com.lightningstudio.watchrss.phone.syncv2.SyncV2Codec
import kotlinx.coroutines.runBlocking
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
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
class SyncV3ChaosReliabilityTest {
    @get:Rule val scratch = TemporaryFolder()
    private val account = "11111111-2222-4333-8444-555555555555"
    private val library = "66666666-7777-4888-8999-aaaaaaaaaaaa"
    private val rootKey1 = ByteArray(32) { 17 }
    private lateinit var room: PhoneCompanionDatabase

    @Before
    fun open() {
        room = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            PhoneCompanionDatabase::class.java
        ).allowMainThreadQueries().build()
    }

    @After
    fun close() = room.close()

    private fun keys() = SyncV3Keys(account) { if (it == 1L) rootKey1 else null }

    private fun http(respond: (Request) -> Response) =
        SyncV3Http("https://example.invalid", "phone") { builder ->
            respond(builder.build())
        }

    private fun jsonResponse(request: Request, code: Int, body: JSONObject): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("fixture")
            .body(body.toString().toResponseBody())
            .build()

    private fun bytesResponse(request: Request, cid: String, bytes: ByteArray): Response {
        val range = request.header("Range")?.removePrefix("bytes=")?.split("-")?.map(String::toInt)
        val slice = if (range == null) bytes else bytes.copyOfRange(range[0], range[1] + 1)
        val code = if (range == null) 200 else 206
        return Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("fixture")
            .header("ETag", "\"$cid\"")
            .header("Content-Length", slice.size.toString())
            .apply {
                if (range != null) {
                    header("Content-Range", "bytes ${range[0]}-${range[1]}/${bytes.size}")
                }
            }
            .body((if (request.method == "HEAD") ByteArray(0) else slice).toResponseBody())
            .build()
    }

    private val Request.path get() = url.encodedPath.removePrefix("/functions/v1/sync/v3/")
    private fun Request.json() = Buffer().let {
        checkNotNull(body).writeTo(it)
        JSONObject(it.readUtf8())
    }

    @Test
    fun a5_deletingImportedBookImmediatelyProducesSyncV3TombstoneOnFirstRound() = runBlocking {
        val booksDir = scratch.newFolder("books")
        val bookStore = ImportedBookStore(room, booksDir, null, "phone")
        val repo = PhoneCompanionRepository(
            savedItemDao = room.phoneSavedItemDao(),
            articleDao = room.phoneArticleDao(),
            rssSourceDao = room.phoneRssSourceDao(),
            deviceId = "phone",
            books = bookStore
        )

        val sourceUrl = ImportedContentIds.epubSourceUrl("chaos-book-a5")
        room.phoneRssSourceDao().upsert(
            PhoneRssSourceEntity(
                url = sourceUrl,
                sourceDeviceId = "phone",
                title = "混沌测试书 A5",
                description = "EPUB",
                siteUrl = null,
                imageUrl = null,
                createdAt = 1_000L,
                updatedAt = 1_000L,
                sortOrder = 1_000L,
                isPinned = false,
                deleted = false,
                deletedAt = 0L
            )
        )
        room.phoneArticleDao().upsert(
            PhoneArticleEntity(
                articleId = "a5-ch-1",
                sourceDeviceId = "phone",
                url = ImportedContentIds.epubChapterUrl("chaos-book-a5", 1, "c1"),
                title = "第一章",
                siteName = "",
                excerpt = "第一章",
                contentHtml = null,
                contentText = "第一章完整正文内容",
                imageUrl = null,
                contentHash = "h-a5-1",
                importedAt = 1_000L,
                updatedAt = 1_000L,
                independentSaved = false,
                independentChangedAt = 0L,
                independentSortOrder = 0L,
                rssSourceUrl = sourceUrl,
                rssSourceTitle = "混沌测试书 A5",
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
        bookStore.ensureRegistered()
        val bookId = bookStore.manifests().single().getString("bookId")

        // Simulate the book having already been synced once (baseline recorded in SyncV3RoomStore)
        val syncStore = SyncV3RoomStore(room, "account", keys(), "phone", {})
        val initialIntent = syncStore.pending().single { it.entity.key == SyncV3EntityKey("book", bookId) }
        assertFalse(initialIntent.entity.deleted)
        syncStore.acknowledge(initialIntent, initialIntent.entity.copy(version = "1"))
        assertTrue(syncStore.pending().none { it.entity.key == SyncV3EntityKey("book", bookId) })

        // User deletes the book channel on Phone
        repo.deleteRssSource(sourceUrl)

        // Immediately on the VERY FIRST sync check (without any extra manual pass),
        // SyncV3RoomStore.pending() MUST emit a deleted=true tombstone for this book!
        val pendingAfterDelete = syncStore.pending()
        val tombstone = pendingAfterDelete.singleOrNull { it.entity.key == SyncV3EntityKey("book", bookId) }
        assertNotNull("Expected immediate book deletion tombstone in Sync v3 outbox", tombstone)
        assertTrue(tombstone!!.entity.deleted)
        assertEquals("1", tombstone.expectedVersion)
    }

    @Test
    fun p2_clientBlobUnavailableIsShelvedAsPoisonPillWithoutBlockingOtherOutboxIntents() = runBlocking {
        val codec = SyncV3OpCodec(keys())
        val missingCid = "f".repeat(64)
        val postedOpEntityIds = mutableListOf<String>()
        val shelved = mutableListOf<Pair<SyncV3EntityKey, String>>()
        val acknowledged = mutableListOf<SyncV3EntityKey>()

        val badIntent = SyncV3Intent(
            entity = SyncV3Entity(
                key = SyncV3EntityKey("note", "note-bad"),
                version = "0",
                hlc = "1735689600001-0000-phone",
                payload = JSONObject().put("noteId", "note-bad").put("title", "bad")
            ),
            expectedVersion = "0",
            references = listOf(missingCid),
            localToken = "tok-bad"
        )
        val goodIntent = SyncV3Intent(
            entity = SyncV3Entity(
                key = SyncV3EntityKey("folder", "folder-good"),
                version = "0",
                hlc = "1735689600002-0000-phone",
                payload = JSONObject()
                    .put("folderId", "folder-good")
                    .put("name", "Good Folder")
                    .put("sortOrder", 1L)
                    .put("createdAtMs", 1L)
                    .put("updatedAtMs", 1L)
                    .put("deletedAtMs", 0L)
                    .put("deleted", false)
            ),
            expectedVersion = "0",
            references = emptyList(),
            localToken = "tok-good"
        )

        val store = object : SyncV3Store {
            override fun cursor() = SyncV3Store.Cursor(library, "1")
            override fun invalidateLibrary() {}
            override fun adopt(library: String, after: String, entities: List<SyncV3Entity>, union: Boolean, writable: Boolean) = true
            override fun apply(library: String, after: String, entities: List<SyncV3Entity>) {}
            override fun pending() = listOf(badIntent, goodIntent)
            override fun dropMissingLocalBody(intent: SyncV3Intent) {}
            override fun acknowledge(original: SyncV3Intent, uploaded: SyncV3Entity) {
                acknowledged.add(original.entity.key)
            }
            override fun saveConflictCopy(intent: SyncV3Intent) {}
            override fun blob(cid: String): ByteArray? = null // Missing! Causes client_blob_unavailable
            override fun itemTimes(channelId: String) = emptyMap<String, Long>()
            override fun shelvePublish(intent: SyncV3Intent, reason: String, keyVersion: Long) {
                shelved.add(intent.entity.key to reason)
            }
        }

        val fakeHttp = http { req ->
            when {
                req.path == "updates" -> jsonResponse(
                    req, 200, JSONObject()
                        .put("libraryId", library)
                        .put("nextAfter", "1")
                        .put("hasMore", false)
                        .put("ops", JSONArray())
                )
                req.path == "blobs/check" -> jsonResponse(
                    req, 200, JSONObject()
                        .put("libraryId", library)
                        .put("present", JSONArray())
                        .put("missing", JSONArray().put(missingCid))
                )
                req.path == "ops" -> {
                    val ops = req.json().getJSONArray("ops")
                    val results = JSONArray()
                    for (i in 0 until ops.length()) {
                        val op = ops.getJSONObject(i)
                        postedOpEntityIds.add(op.getString("entityId"))
                        results.put(
                            JSONObject()
                                .put("opId", op.getString("opId"))
                                .put("status", "applied")
                                .put("newVersion", "1")
                        )
                    }
                    jsonResponse(req, 200, JSONObject().put("libraryId", library).put("results", results))
                }
                else -> error("Unexpected path: ${req.path}")
            }
        }

        val engine = SyncV3Engine(fakeHttp, codec, store)
        val status = JSONObject()
            .put("libraryId", library)
            .put("activeKeyVersion", 1L)
            .put("writable", true)
            .put("headSeq", "1")

        // Round must NOT abort with SyncV3Error("client_blob_unavailable")!
        assertTrue(engine.round(status))
        assertEquals(listOf(SyncV3EntityKey("note", "note-bad") to "client_blob_unavailable"), shelved)
        assertEquals(listOf("folder-good"), postedOpEntityIds)
        assertEquals(listOf(SyncV3EntityKey("folder", "folder-good")), acknowledged)
    }

    @Test
    fun p2_hydrateIncomingNoteSkipsDownloadingExistingLocalAttachment() = runBlocking {
        verifyLocalAttachment(corrupt = false)
    }

    @Test
    fun p2_wrongBytesAtTheExpectedDigestAreRepairedWithoutOverwritingTheFile() = runBlocking {
        verifyLocalAttachment(corrupt = true)
    }

    private suspend fun verifyLocalAttachment(corrupt: Boolean) {
        val roundsDir = scratch.newFolder("rounds")
        val filesDir = scratch.newFolder("files")
        val blobCodec = SyncV3BlobCodec(keys())

        val attachmentBytes = "existing-image-payload-bytes".toByteArray(Charsets.UTF_8)
        val attachmentSha = v3Cid(attachmentBytes)
        val assetKey = "img_existing_01.png"

        // Pre-install the attachment on disk & publish its reference in NoteAssetFiles
        NoteAssetFiles.ensureCandidateDirectory(filesDir)
        val originalFile = NoteAssetFiles.candidate(filesDir, attachmentSha)
        originalFile.writeBytes(if (corrupt) ByteArray(attachmentBytes.size) else attachmentBytes)
        room.runInTransaction {
            NoteAssetFiles.publish(
                room.openHelper.writableDatabase,
                assetKey,
                BookPackageFiles.Revision(attachmentSha, attachmentBytes.size.toLong())
            )
        }

        // The note body always comes from the server.
        val blobs = mutableMapOf<String, ByteArray>()
        val markdown = "Edited remote text\n\n![](assets/$assetKey)"
        val bodyBytes = markdown.toByteArray(Charsets.UTF_8)
        val bodyHash = v3Cid(bodyBytes)
        val bodyManifestCid = SyncV3BlobPacker.pack(
            blobCodec,
            SyncV3BlobKind.NOTE_BODY,
            1L,
            SyncV2Codec.sha(bodyBytes),
            bodyBytes.size.toLong(),
            4,
            { idx, len -> bodyBytes.copyOfRange(idx * V3_BLOCK, idx * V3_BLOCK + len) },
            { cid, wire -> blobs[cid] = wire }
        ).cid
        // Matching length is insufficient. Only a corrupt local candidate needs the segments.
        val attachmentBlobs = mutableMapOf<String, ByteArray>()
        val attachmentManifestCid = SyncV3BlobPacker.pack(
            blobCodec, SyncV3BlobKind.ATTACHMENT, 1L, SyncV2Codec.sha(attachmentBytes),
            attachmentBytes.size.toLong(), 4, { _, _ -> attachmentBytes },
            { cid, wire -> attachmentBlobs[cid] = wire }
        ).cid
        blobs[attachmentManifestCid] = attachmentBlobs.getValue(attachmentManifestCid)
        if (corrupt) blobs.putAll(attachmentBlobs)

        val codec = SyncV3OpCodec(keys())
        val notePayload = JSONObject()
            .put("noteId", "note-remote-edit")
            .put("folderId", JSONObject.NULL)
            .put("title", "Edited Note")
            .put("pinned", false)
            .put("createdAtMs", 100L)
            .put("updatedAtMs", 200L)
            .put("deletedAtMs", 0L)
            .put("deleted", false)
            .put("contentSha256", bodyHash)
            .put("contentBytes", bodyBytes.size)
            .put("contentCid", bodyManifestCid)
            .put("excerpt", "Edited remote text")
            .put(
                "attachments",
                JSONArray().put(
                    JSONObject()
                        .put("assetId", assetKey)
                        .put("mime", "image/png")
                        .put("originalFilename", assetKey)
                        .put("bytes", attachmentBytes.size)
                        .put("manifestCid", attachmentManifestCid)
                        .put("legacyCarrierId", JSONObject.NULL)
                )
            )
        val envelope = codec.seal("note", "note-remote-edit", 1L, "1735689600200-0000-watch", notePayload, false)
            .put("revision", "2")
            .put("deleted", false)

        val downloadedCids = mutableListOf<String>()
        val fakeHttp = http { req ->
            when {
                req.path == "bootstrap" -> jsonResponse(
                    req, 200, JSONObject()
                        .put("libraryId", library)
                        .put("snapshotSeq", "2")
                        .put("hasMore", false)
                        .put("entities", JSONArray().put(envelope))
                )
                req.path == "updates" -> jsonResponse(
                    req, 200, JSONObject()
                        .put("libraryId", library)
                        .put("nextAfter", "2")
                        .put("hasMore", false)
                        .put("ops", JSONArray())
                )
                req.path.startsWith("blobs/") -> {
                    val cid = req.path.removePrefix("blobs/")
                    downloadedCids.add(cid)
                    if (!corrupt && cid in attachmentBlobs && cid != attachmentManifestCid) {
                        error("Attachment already exists locally and must NOT be downloaded!")
                    }
                    bytesResponse(req, cid, requireNotNull(blobs[cid]))
                }
                else -> error("Unexpected path: ${req.path}")
            }
        }

        val status = JSONObject()
            .put("libraryId", library)
            .put("activeKeyVersion", 1L)
            .put("writable", false)
            .put("headSeq", "2")

        SyncV3PhoneRuntime(
            http = fakeHttp,
            database = room,
            scope = "account",
            accountId = account,
            device = "phone",
            roots = mapOf(1 to rootKey1.copyOf()),
            scratch = roundsDir,
            files = filesDir,
            books = null,
            check = {}
        ).use { runtime ->
            assertTrue(runtime.round(status))
        }

        assertTrue(attachmentManifestCid in downloadedCids)
        assertEquals(corrupt, downloadedCids.any { it in attachmentBlobs && it != attachmentManifestCid })
        val db = room.openHelper.readableDatabase
        assertFalse("note-remote-edit" in pendingSyncV3NoteIds(db))
        assertTrue(attachmentBytes.contentEquals(NoteAssetFiles.current(db, filesDir, assetKey).readBytes()))
        if (corrupt) assertTrue(ByteArray(attachmentBytes.size).contentEquals(originalFile.readBytes()))
        assertEquals(markdown, room.noteDao().note("note-remote-edit")?.markdown)
    }

    @Test
    fun p2_cleanOrphanedRoundsDeletesStaleRoundsButPreservesCiphertextAndActiveSpools() {
        val roundsDir = scratch.newFolder("sync-v3-rounds")
        val stale1 = File(roundsDir, "round-stale-1").apply { mkdirs(); File(this, "tmp.bin").writeText("old") }
        val stale2 = File(roundsDir, "round-stale-2").apply { mkdirs() }
        val cipherDir = File(roundsDir, "ciphertext/scope").apply { mkdirs(); File(this, "keep").writeText("ok") }

        val removed = SyncV3PhoneRuntime.cleanOrphanedRounds(roundsDir)
        assertEquals(2, removed)
        assertFalse(stale1.exists())
        assertFalse(stale2.exists())
        assertTrue(File(cipherDir, "keep").isFile)
    }
}

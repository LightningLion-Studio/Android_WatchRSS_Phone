package com.lightningstudio.watchrss.phone.syncv3

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.lightningstudio.watchrss.phone.data.book.ImportedBookStore
import com.lightningstudio.watchrss.phone.data.book.BookEntity
import com.lightningstudio.watchrss.phone.data.db.PhoneCompanionDatabase
import com.lightningstudio.watchrss.phone.syncv2.SyncV2BodyCodec
import com.lightningstudio.watchrss.phone.syncv2.SyncV2PhoneApply
import com.lightningstudio.watchrss.phone.syncv2.SyncV2PhoneProduct
import kotlinx.coroutines.runBlocking
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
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
class SyncV3PhoneRecoveryTest {
    @get:Rule val scratch = TemporaryFolder()
    private val account = "11111111-2222-4333-8444-555555555555"
    private val library = "66666666-7777-4888-8999-aaaaaaaaaaaa"
    private val hlc = "1735689600000-0000-watch"
    private val keys = SyncV3Keys(account) { ByteArray(32) }
    private val codec = SyncV3OpCodec(keys)
    private val legacy = "f".repeat(32)
    private val book = "a".repeat(64)
    private val missingBook = "b".repeat(64)
    private val markdown = "![Photo](assets/photo.png)"
    private lateinit var room: PhoneCompanionDatabase
    private lateinit var store: SyncV3RoomStore
    private lateinit var books: File
    private val db get() = room.openHelper.writableDatabase
    private val writer get() = SyncV2PhoneApply(db)

    @Before fun open() {
        room = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), PhoneCompanionDatabase::class.java)
            .allowMainThreadQueries().build()
        store = SyncV3RoomStore(room, "account", keys, "phone", {})
        books = scratch.newFolder("books")
    }

    @After fun close() = room.close()

    private fun status() = JSONObject().put("libraryId", library).put("activeKeyVersion", 1).put("writable", true)

    private fun runtime(server: Server, diagnostic: (String) -> Unit = {}) = SyncV3PhoneRuntime(
        server.http, room, "account", account, "phone", mapOf(1 to ByteArray(32), 3 to ByteArray(32)), scratch.root,
        scratch.root, ImportedBookStore(room, books, null, "phone"), {}, diagnostic
    )

    private fun writeNote(text: String) {
        writer.upsert("notes", listOf("noteId"), JSONObject().put("noteId", "note").put("markdown", text)
            .put("contentHash", v3Cid(text.toByteArray())).put("updatedAt", 100))
    }

    private suspend fun writeBook(id: String, available: Boolean) {
        val original = """{"format":"watchrss-book","version":1,"chapterCount":1}
            |{"chapterIndex":1,"title":"Chapter","contentText":"Body"}
            |""".trimMargin().toByteArray()
        if (available) File(books, "$id.jsonl").writeBytes(original)
        val state = JSONObject().put("bookId", id).put("title", "Local title").put("chapterCount", 1)
            .put("updatedAt", 100).put("deleted", false).put("deletedChapters", JSONArray()).put("deletionClock", 0)
        room.bookDao().put(BookEntity(id, state.toString(), v3Cid(original), original.size.toLong()))
    }

    private fun writeBookReading(id: String) {
        val reading = JSONObject().put("bookId", id).put("chapterIndex", 1).put("sourceDeviceId", "phone")
            .put("isRead", false).put("readingProgress", 0.42).put("readingPositionBytes", 128)
            .put("readingPositionContentHash", "").put("readingPositionChangedAt", 200)
        writer.upsert("imported_book_reading", listOf("bookId", "chapterIndex"),
            JSONObject().put("bookId", id).put("chapterIndex", 1).put("stateJson", reading.toString()))
    }

    @Test fun fencedMigrationSkipsShellBookAndItsProgressPreservingRoomAndSubsequentV3Rounds() = runBlocking {
        val localBook = "c".repeat(64)
        val carrierHash = "d".repeat(64)
        writeBook(book, available = false)
        db.execSQL("UPDATE imported_books SET packageSha256=? WHERE bookId=?", arrayOf(carrierHash, book))
        writeBookReading(book)
        writeBook(localBook, available = true)
        writeBook(missingBook, available = false)
        writeBookReading(missingBook)
        writeNote("![Missing](assets/missing.png)\nKeep markdown body")
        writer.upsert("note_folders", listOf("folderId"), JSONObject().put("folderId", "folder").put("name", "Folder"))

        val diagnostics = mutableListOf<String>()
        val server = Server()
        val head = SyncV2PhoneProduct.V3FenceHead(
            mapOf(book to SyncV2BodyCodec.MigrationCarrier(legacy, carrierHash, 321)),
            emptyMap(), emptyList()
        )
        val outcome = runtime(server, diagnostics::add).use {
            it.migration(status(), SyncV3Migration.Admission(true, true, true, true, 100)) { head }
        }

        assertEquals("active", outcome.status)
        val importedKeys = server.ops.map { it.getString("entityType") to it.getString("entityId") }.toSet()
        assertEquals(
            setOf("book" to book, "book_progress" to book, "book" to localBook, "folder" to "folder", "note" to "note"),
            importedKeys
        )
        val notePayload = codec.open(server.ops.single { it.getString("entityType") == "note" && it.getString("entityId") == "note" })
        assertEquals(0, notePayload.getJSONArray("attachments").length())
        assertTrue(server.ops.none { it.getString("entityId") == missingBook })
        assertTrue(diagnostics.contains("sync_v3_migration_skipped_missing_book:books=1:progress=1"))
        assertTrue(diagnostics.contains("sync_v3_missing_note_attachment_skipped:count=1"))
        assertTrue(diagnostics.none { it.contains("Local title") || it.contains("missing.png") })
        assertEquals(3, db.v3Rows("SELECT bookId FROM imported_books").size)
        assertEquals(2, db.v3Rows("SELECT bookId FROM imported_book_reading").size)

        val opCountAfterMigration = server.ops.size
        runtime(server, diagnostics::add).use { assertTrue(it.round(status())) }
        assertEquals(opCountAfterMigration, server.ops.size)
        assertTrue(store.pending().isEmpty())
        val diagnosticCountAfterFirstRound = diagnostics.size

        runtime(server, diagnostics::add).use { assertTrue(it.round(status())) }
        assertEquals(opCountAfterMigration, server.ops.size)
        assertEquals(diagnosticCountAfterFirstRound, diagnostics.size)
        assertEquals(3, db.v3Rows("SELECT bookId FROM imported_books").size)
        assertEquals(2, db.v3Rows("SELECT bookId FROM imported_book_reading").size)
    }

    @Test fun fencedMigrationUploadsLocalBookAndLinksMissingAttachmentToOldCarrier() = runBlocking {
        writeBook(book, available = true)
        writeNote(markdown)
        val server = Server()
        val head = SyncV2PhoneProduct.V3FenceHead(emptyMap(), emptyMap(), emptyList(),
            mapOf("photo.png" to SyncV2BodyCodec.MigrationCarrier(legacy, "c".repeat(64), 123)))
        val outcome = runtime(server).use {
            it.migration(status(), SyncV3Migration.Admission(true, true, true, true, 100)) { head }
        }

        assertEquals("active", outcome.status)
        assertTrue(server.ops.all { it.getLong("keyVersion") == 3L })
        assertTrue(server.blobBytes.values.all { SyncV3BlobCodec.parseHeader(it).version == 3L })
        val bookOp = server.ops.single { it.getString("entityId") == book }
        val payload = codec.open(bookOp)
        val bodyCid = payload.getString("bodyManifestCid")
        val catalogCid = payload.getString("catalogCid")
        assertTrue(payload.isNull("legacyBody"))
        assertTrue(setOf(bodyCid, catalogCid).all { it in server.blobs })
        assertEquals(4, bookOp.getJSONArray("referencedCids").length())
        val noteOp = server.ops.single { it.getString("entityId") == "note" }
        assertEquals(listOf(legacy), noteOp.getJSONArray("legacyCarrierIds").strings())
        val attachment = codec.open(noteOp).getJSONArray("attachments").getJSONObject(0)
        assertTrue(attachment.isNull("manifestCid"))
        assertEquals(legacy, attachment.getString("legacyCarrierId"))
        assertEquals(123, attachment.getInt("bytes"))
    }

    @Test fun replacedLibraryRebuildsAvailableBodyAndDropsMissingIntentsWithoutDeletingMetadata() = runBlocking {
        val hash = v3Cid(markdown.toByteArray())
        store.rememberNote(hash, markdown)
        fun oldBook(id: String) = SyncV3Entity(SyncV3EntityKey("book", id), "1", hlc,
            JSONObject().put("bookId", id).put("title", "Remote title").put("chapterCount", 1)
                .put("legacyBody", JSONObject().put("carrierId", legacy)))
        val oldNote = SyncV3Entity(SyncV3EntityKey("note", "note"), "1", hlc, JSONObject()
            .put("noteId", "note").put("contentSha256", hash).put("contentCid", "d".repeat(64))
            .put("attachments", JSONArray().put(JSONObject().put("assetId", "photo.png").put("legacyCarrierId", legacy))))
        store.adopt("old-library", "1", listOf(oldBook(book), oldBook(missingBook), oldNote), union = false)
        writeBook(book, available = true)
        writeBook(missingBook, available = false)
        writeNote("$markdown\nLocal edit")
        writer.upsert("note_folders", listOf("folderId"), JSONObject().put("folderId", "folder").put("name", "Folder"))

        val diagnostics = mutableListOf<String>()
        val server = Server()
        runtime(server, diagnostics::add).use { assertTrue(it.round(status())) }
        assertEquals(setOf(book, "folder"), server.ops.map { it.getString("entityId") }.toSet())
        assertTrue(server.ops.all { it.getJSONArray("legacyCarrierIds").length() == 0 })
        assertTrue(codec.open(server.ops.single { it.getString("entityId") == book }).has("bodyManifestCid"))
        assertEquals(setOf("sync_v3_rebase_dropped:book:client_blob_unavailable",
            "sync_v3_rebase_dropped:note:client_blob_unavailable"), diagnostics.toSet())
        assertEquals("$markdown\nLocal edit", db.v3Rows("SELECT markdown FROM notes WHERE noteId='note'").single().getString("markdown"))
        assertEquals(2, db.v3Rows("SELECT bookId FROM imported_books").size)
        assertTrue(store.pending().isEmpty())

        // The drop survives a new runtime and only suppresses this captured edit.
        runtime(server, diagnostics::add).use { assertTrue(it.round(status())) }
        assertEquals(2, diagnostics.size)
        writeNote("New edit without the missing attachment")
        runtime(server, diagnostics::add).use { assertTrue(it.round(status())) }
        assertEquals("note", server.ops.last().getString("entityId"))
        assertTrue(store.pending().isEmpty())
    }

    private inner class Server {
        val blobBytes = java.util.concurrent.ConcurrentHashMap<String, ByteArray>()
        val blobs get() = blobBytes.keys
        val ops = mutableListOf<JSONObject>()
        val http = SyncV3Http("https://example.invalid", "phone") { builder ->
            val request = builder.build()
            val path = request.url.encodedPath.substringAfter("/sync/v3/")
            fun input(): JSONObject = Buffer().let { buffer ->
                checkNotNull(request.body).writeTo(buffer)
                JSONObject(buffer.readUtf8())
            }
            if (path.startsWith("blobs/") && request.method in setOf("HEAD", "GET")) {
                val cid = path.substringAfter('/')
                val bytes = checkNotNull(blobBytes[cid]) { "missing blob $cid" }
                val range = request.header("Range")?.removePrefix("bytes=")?.split('-')?.map(String::toInt)
                val slice = if (range == null) bytes else bytes.copyOfRange(range[0], range[1] + 1)
                val code = if (range == null) 200 else 206
                return@SyncV3Http Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("fixture")
                    .header("ETag", "\"$cid\"")
                    .header("Content-Length", slice.size.toString())
                    .apply { if (range != null) header("Content-Range", "bytes ${range[0]}-${range[1]}/${bytes.size}") }
                    .body((if (request.method == "HEAD") ByteArray(0) else slice).toResponseBody()).build()
            }
            val reply = when {
                path == "migration/begin" -> JSONObject().put("status", "granted").put("libraryId", library).put("state", "precopy")
                path == "status" -> status().put("serverTimeMs", System.currentTimeMillis()).put("migrationState", "migrating").put("activeKeyVersion", 3)
                path == "migration/fence" -> JSONObject().put("libraryId", library)
                    .put("fenceDeadlineMs", System.currentTimeMillis() + 120_000)
                path == "migration/activate" -> {
                    assertEquals(1, input().getJSONObject("expected").getInt("legacyRefs"))
                    JSONObject().put("status", "active").put("libraryId", library)
                }
                path == "bootstrap" -> JSONObject().put("libraryId", library).put("snapshotSeq", "0")
                    .put("hasMore", false).put("entities", JSONArray(ops))
                path == "updates" -> JSONObject().put("libraryId", library).put("nextAfter", request.url.queryParameter("after"))
                    .put("hasMore", false).put("ops", JSONArray())
                path == "blobs/check" -> {
                    val (present, missing) = input().getJSONArray("cids").strings().partition { it in blobs }
                    JSONObject().put("missing", JSONArray(missing))
                        .put("present", JSONArray(present.map { JSONObject().put("cid", it) }))
                }
                path.startsWith("blobs/") && request.method == "PUT" -> {
                    val raw = Buffer().also { checkNotNull(request.body).writeTo(it) }.readByteArray()
                    blobBytes[path.substringAfter('/')] = raw
                    JSONObject()
                }
                path in setOf("migration/import", "ops") -> JSONObject().put("results",
                    JSONArray(input().getJSONArray("ops").objects().map { op ->
                        val revision = (ops.size + 1).toString()
                        ops.add(op.copyJson().put("revision", revision))
                        JSONObject().put("opId", op.getString("opId")).put("status", "applied").put("newVersion", revision)
                    }))
                else -> error(path)
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("fixture")
                .body(reply.toString().toResponseBody()).build()
        }
    }
}

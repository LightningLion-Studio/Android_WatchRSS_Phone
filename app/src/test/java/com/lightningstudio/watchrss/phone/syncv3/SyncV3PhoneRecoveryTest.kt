package com.lightningstudio.watchrss.phone.syncv3

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.lightningstudio.watchrss.phone.data.book.ImportedBookStore
import com.lightningstudio.watchrss.phone.data.book.BookEntity
import com.lightningstudio.watchrss.phone.data.db.PhoneCompanionDatabase
import com.lightningstudio.watchrss.phone.data.note.NoteAssetFiles
import com.lightningstudio.watchrss.phone.data.note.NoteRepository
import com.lightningstudio.watchrss.phone.syncv2.SyncV2Signing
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

    @Test fun unsupportedChapterStateDoesNotSpendAttemptsOrRemoveEdits() = runBlocking {
        writeBook(book, true)
        val source = JSONObject().put("watchLaterSaved", true).put("readingPositionBytes", 89).toString()
        writer.upsert("imported_book_reading", listOf("bookId", "chapterIndex"),
            JSONObject().put("bookId", book).put("chapterIndex", 1).put("stateJson", source))
        val server = Server()
        repeat(7) {
            runtime(server).use { phone ->
                val outcome = phone.migration(status(), SyncV3Migration.Admission(true, true, true, true, 100)) {
                    error("fence must never be requested")
                }
                assertEquals("defer", outcome.status)
            }
        }
        assertEquals(0, server.begins)
        assertEquals(0, server.aborts)
        assertEquals(source, db.v3Rows("SELECT stateJson FROM imported_book_reading").single().getString("stateJson"))
        writeBookReading(book)
        org.junit.Assert.assertNull(SyncV3MigrationPreflight.localBlocker(db))
    }

    private suspend fun expectRetry(head: SyncV2PhoneProduct.V3FenceHead) {
        val server = Server()
        val outcome = runtime(server).use {
            it.migration(status(), SyncV3Migration.Admission(true, true, true, true, 100)) { head }
        }
        assertEquals("retry", outcome.status)
        assertTrue(server.ops.isEmpty())
        assertEquals(1, server.aborts)
    }

    @Test fun missingBookOrWrongCarrierCannotActivateWithoutBookAndProgress() = runBlocking {
        writeBook(book, false)
        writeBookReading(book)
        expectRetry(SyncV2PhoneProduct.V3FenceHead(emptyMap(), emptyMap(), emptyList()))
        expectRetry(SyncV2PhoneProduct.V3FenceHead(
            mapOf(book to SyncV2BodyCodec.MigrationCarrier(legacy, "d".repeat(64), 321)),
            emptyMap(), emptyList()))
        assertEquals(1, db.v3Rows("SELECT bookId FROM imported_books").size)
        assertEquals(1, db.v3Rows("SELECT bookId FROM imported_book_reading").size)
    }

    @Test fun missingNoteAttachmentCannotActivateAsPlainText() = runBlocking {
        writeNote(markdown)
        expectRetry(SyncV2PhoneProduct.V3FenceHead(emptyMap(), emptyMap(), emptyList()))
        assertEquals(markdown, db.v3Rows("SELECT markdown FROM notes").single().getString("markdown"))
    }

    @Test fun sameLengthWrongAssetCannotSubstituteForRegisteredRevision() = runBlocking {
        writeNote(markdown)
        writer.upsert("note_assets", listOf("assetId"), JSONObject().put("assetId", "asset")
            .put("storageKey", "photo.png").put("noteId", "note").put("mimeType", "image/png")
            .put("displayName", "photo.png").put("createdAt", 100).put("deleted", false)
            .put("sha256", v3Cid(byteArrayOf(1, 2, 3))).put("byteCount", 3))
        val wrong = byteArrayOf(3, 2, 1)
        val head = SyncV2PhoneProduct.V3FenceHead(emptyMap(), emptyMap(), emptyList(),
            mapOf("photo.png" to SyncV2BodyCodec.MigrationCarrier(legacy, v3Cid(wrong), 3)))
        expectRetry(head)
        File(scratch.root, "notes/assets/photo.png").apply { parentFile!!.mkdirs(); writeBytes(wrong) }
        expectRetry(head)
        assertArrayEquals(wrong, File(scratch.root, "notes/assets/photo.png").readBytes())
    }

    @Test fun oldInlineLinksAndHtmlAssetsRemainInScope() {
        assertEquals(setOf("a.pdf", "b.png", "c.jpg"),
            syncV3AssetKeys("""[file](assets/a.pdf) <img src="assets/b.png"> ![](assets/c.jpg)"""))
    }

    @Test fun restoredFileRetriesSameTokenAndProgressAfterRestartExactlyOnce() = runBlocking {
        writeBook(book, true)
        val file = File(books, "$book.jsonl")
        val original = file.readBytes()
        assertTrue(file.delete())
        writeBookReading(book)
        val server = Server()
        runtime(server).use {
            assertTrue(it.round(status()))
            assertEquals(SyncV3PendingReason.MISSING_BODY, it.pendingReason)
        }
        assertTrue(server.ops.isEmpty())
        assertTrue(db.v3Rows("SELECT droppedToken FROM syncv3_rebase WHERE droppedToken IS NOT NULL").isNotEmpty())
        assertEquals(setOf("book", "book_progress"), store.pending().map { it.entity.key.type }.toSet())
        file.writeBytes(original)
        repeat(2) { runtime(server).use { assertTrue(it.round(status())) } }
        assertEquals(listOf("book", "book_progress"), server.ops.map { it.getString("entityType") })
        assertTrue(store.pending().isEmpty())
    }

    @Test fun unverifiedBodyStaysPendingWithoutBlockingAnotherEdit() = runBlocking {
        val repo = NoteRepository(room.noteDao(), "phone")
        val digest = v3Cid("\uFFFE旧稿".toByteArray())
        writeNote("other")
        db.execSQL("UPDATE notes SET contentHash=? WHERE noteId='note'", arrayOf(digest))
        repo.save("note", "rename", "other")
        repo.save("ready", "ready", "正常改稿\uFFFD")
        val server = Server()
        runtime(server).use {
            assertTrue(it.round(status()))
            assertEquals(SyncV3PendingReason.MISSING_BODY, it.pendingReason)
        }
        assertEquals("ready", server.ops.single().getString("entityId"))
        assertEquals("note", store.pending().single().entity.key.id)
        val held = requireNotNull(repo.note("note"))
        assertEquals("other", held.markdown)
        assertEquals(digest, held.contentHash)
        repo.save("note", "rename", "新改稿")
        runtime(server).use { assertTrue(it.round(status())) }
        assertEquals(v3Cid("新改稿".toByteArray()), codec.open(server.ops.last()).getString("contentSha256"))
        assertTrue(store.pending().isEmpty())
    }

    @Test fun renamedHistoricalNotePublishesOriginalBytesAndOwnAttachment() = runBlocking {
        val body = "\uFEFF旧稿😀\r\n$markdown"
        val raw = body.toByteArray()
        val digest = v3Cid(raw)
        // Exact on-disk shape from the old Android string binding.
        writeNote(body.drop(1))
        db.execSQL("UPDATE notes SET contentHash=?,baseContentHash=?,baseMarkdown=markdown", arrayOf(digest, digest))
        val repo = NoteRepository(room.noteDao(), "phone")
        repo.save("note", "rename", repo.note("note")!!.markdown)
        val photo = byteArrayOf(1, 2, 3)
        writer.upsert("note_assets", listOf("assetId"), JSONObject().put("assetId", "photo").put("noteId", "note")
            .put("storageKey", "photo.png").put("mimeType", "image/png").put("displayName", "photo.png")
            .put("sha256", v3Cid(photo)).put("byteCount", photo.size).put("createdAt", 100))
        NoteAssetFiles.legacy(scratch.root, "photo.png").apply { parentFile!!.mkdirs(); writeBytes(photo) }
        val server = Server()
        repeat(2) { runtime(server).use { assertTrue(it.round(status())) } }
        val sent = codec.open(server.ops.single())
        assertEquals("rename", sent.getString("title"))
        assertEquals(digest, sent.getString("contentSha256"))
        assertEquals(raw.size, sent.getInt("contentBytes"))
        val reader = SyncV3BlobReader(server.http, SyncV3BlobCodec(keys)) { server.blobBytes[it] }
        val manifest = reader.manifest(library, sent.getString("contentCid"))
        assertArrayEquals(raw, reader.plainChunk(library, manifest, 0))
        val attachment = sent.getJSONArray("attachments").objects().single()
        assertEquals("photo.png", attachment.getString("assetId"))
        assertArrayEquals(photo, reader.plainChunk(library, reader.manifest(library, attachment.getString("manifestCid")), 0))
        assertTrue(store.pending().isEmpty())
    }

    @Test fun verifiedSiblingCanRepairMissingAttachmentWithoutChangingMarkdown() = runBlocking {
        val names = com.lightningstudio.watchrss.phone.syncv2.SyncV2NoteAssetNames
        val text = "$markdown\n![Duplicate](assets/duplicate.png)"
        writeNote(text)
        com.lightningstudio.watchrss.phone.data.db.installCloudLocalChanges(db)
        names.install(db)
        val raw = byteArrayOf(1, 2, 3)
        val meta = JSONObject().put("assetId", "primary").put("noteId", "note")
            .put("storageKey", "photo.png").put("mimeType", "image/png")
            .put("displayName", "photo.png").put("createdAt", 100).put("deleted", false)
            .put("sha256", v3Cid(raw)).put("byteCount", raw.size)
        writer.upsert("note_assets", listOf("assetId"), meta)
        names.saveAlias(db, meta.copyJson().apply { remove("assetId"); put("storageKey", "duplicate.png") })
        val body = NoteAssetFiles.legacy(scratch.root, "photo.png")
        body.parentFile!!.mkdirs()
        val server = Server()
        // A same-size file with a mismatched digest may not be substituted.
        body.writeBytes(byteArrayOf(3, 2, 1))
        runtime(server).use { assertTrue(it.round(status())); assertEquals(SyncV3PendingReason.MISSING_BODY, it.pendingReason) }
        assertTrue(server.ops.isEmpty())
        assertFalse(NoteAssetFiles.current(db, scratch.root, "duplicate.png").exists())
        body.writeBytes(raw)
        repeat(2) { runtime(server).use { assertTrue(it.round(status())); assertNull(it.pendingReason) } }
        val uploaded = codec.open(server.ops.single())
        assertEquals(v3Cid(text.toByteArray()), uploaded.getString("contentSha256"))
        assertEquals(setOf("photo.png", "duplicate.png"),
            uploaded.getJSONArray("attachments").objects().map { it.getString("assetId") }.toSet())
        assertArrayEquals(raw, NoteAssetFiles.readable(db, scratch.root, "duplicate.png")!!.readBytes())
        assertEquals(text, db.v3Rows("SELECT markdown FROM notes WHERE noteId='note'").single().getString("markdown"))
        assertTrue(store.pending().isEmpty())
    }

    private fun acknowledgedNoteWithoutList(text: String): Server {
        val raw = text.toByteArray()
        val hash = v3Cid(raw)
        val server = Server()
        val content = SyncV3BlobPacker.pack(SyncV3BlobCodec(keys), SyncV3BlobKind.NOTE_BODY, 1,
            java.security.MessageDigest.getInstance("SHA-256").digest(raw), raw.size.toLong(), 4,
            { _, _ -> raw }, { cid, bytes -> server.blobBytes[cid] = bytes })
        store.rememberNote(hash, text)
        val note = SyncV3Entity(SyncV3EntityKey("note", "note"), "1", hlc, JSONObject()
            .put("noteId", "note").put("contentSha256", hash).put("contentBytes", raw.size)
            .put("contentCid", content.cid).put("attachments", JSONArray()))
        store.adopt(library, "1", listOf(note), union = false)
        return server
    }

    @Test fun historicalGapCannotHideAnotherUploadableImageOrUnrelatedMissingBook() = runBlocking {
        val key = "12345678-abcd-4567-8aaa-abcdefabcdef.jpg"
        val other = "22345678-abcd-4567-8aaa-abcdefabcdef.jpg"
        val text = "![Photo](assets/$key)\n![Other](assets/$other)"
        val server = acknowledgedNoteWithoutList(text)
        runtime(server).use { assertTrue(it.round(status())); assertEquals(SyncV3PendingReason.ATTACHMENT_RECOVERY, it.pendingReason) }
        val file = NoteAssetFiles.legacy(scratch.root, other)
        file.parentFile!!.mkdirs()
        file.writeBytes(byteArrayOf(1, 2, 3))
        runtime(server).use { assertTrue(it.round(status())); assertEquals(SyncV3PendingReason.MISSING_BODY, it.pendingReason) }
        assertTrue(file.delete())
        writeBook(missingBook, false)
        runtime(server).use { assertTrue(it.round(status())); assertEquals(SyncV3PendingReason.MISSING_BODY, it.pendingReason) }
        assertTrue(server.ops.isEmpty())
        assertEquals(setOf("book", "note"), store.pending().map { it.entity.key.type }.toSet())
    }

    @Test fun historicalImageCannotMaskSecondLinkWithSameName() = runBlocking {
        val key = "12345678-abcd-4567-8aaa-abcdefabcdef.jpg"
        val server = acknowledgedNoteWithoutList("![Photo](assets/$key)\n[File](assets/$key)")
        runtime(server).use { assertTrue(it.round(status())); assertEquals(SyncV3PendingReason.MISSING_BODY, it.pendingReason) }
        assertTrue(server.ops.isEmpty())
    }

    @Test fun historicalImageGapKeepsReferencePendingAndResumesOnlyAfterRealBytes() = runBlocking {
        val key = "12345678-abcd-4567-8aaa-abcdefabcdef.jpg"
        val text = "![Photo](assets/$key)"
        val server = acknowledgedNoteWithoutList(text)
        repeat(2) {
            runtime(server).use {
                assertTrue(it.round(status()))
                assertEquals(SyncV3PendingReason.ATTACHMENT_RECOVERY, it.pendingReason)
            }
            assertTrue(server.ops.isEmpty())
            assertEquals(text, db.v3Rows("SELECT markdown FROM notes").single().getString("markdown"))
            assertEquals("note", store.pending().single().entity.key.id)
        }
        writeNote("$text\nNew local edit")
        runtime(server).use {
            assertTrue(it.round(status()))
            assertEquals(SyncV3PendingReason.MISSING_BODY, it.pendingReason)
        }
        assertTrue(server.ops.isEmpty())
        NoteAssetFiles.legacy(scratch.root, key).apply { parentFile!!.mkdirs(); writeBytes(byteArrayOf(1, 2, 3)) }
        repeat(2) { runtime(server).use { assertTrue(it.round(status())); assertNull(it.pendingReason) } }
        val uploaded = codec.open(server.ops.single())
        assertEquals(v3Cid("$text\nNew local edit".toByteArray()), uploaded.getString("contentSha256"))
        assertEquals(key, uploaded.getJSONArray("attachments").getJSONObject(0).getString("assetId"))
        assertTrue(store.pending().isEmpty())
    }

    @Test fun watchRepairsMissingListThenPhoneRestoresBytesWithoutReupload() = runBlocking {
        val server = Server()
        fun blob(kind: SyncV3BlobKind, raw: ByteArray) =
            SyncV3BlobPacker.pack(SyncV3BlobCodec(keys), kind, 1,
                java.security.MessageDigest.getInstance("SHA-256").digest(raw), raw.size.toLong(), 4,
                { _, _ -> raw }, { cid, bytes -> server.blobBytes[cid] = bytes })
        val raw = markdown.toByteArray()
        val hash = v3Cid(raw)
        store.rememberNote(hash, markdown)
        val note = SyncV3Entity(SyncV3EntityKey("note", "note"), "1", hlc, JSONObject()
            .put("noteId", "note").put("contentSha256", hash).put("contentBytes", raw.size)
            .put("contentCid", blob(SyncV3BlobKind.NOTE_BODY, raw).cid).put("attachments", JSONArray()))
        store.adopt(library, "1", listOf(note), union = false)
        val diagnostics = mutableListOf<String>()
        runtime(server, diagnostics::add).use {
            assertTrue(it.round(status()))
            assertEquals(SyncV3PendingReason.MISSING_BODY, it.pendingReason)
        }
        assertEquals(listOf("sync_v3_asset_gap:same:image:other:absent"), diagnostics.filter { it.startsWith("sync_v3_asset_gap:") })
        assertTrue(server.ops.isEmpty())
        val image = byteArrayOf(1, 2, 3)
        val descriptor = JSONObject().put("assetId", "photo.png").put("bytes", image.size)
            .put("manifestCid", blob(SyncV3BlobKind.ATTACHMENT, image).cid).put("legacyCarrierId", JSONObject.NULL)
            .put("originalFilename", "photo.png").put("mime", "application/octet-stream")
        store.apply(library, "2", listOf(note.copy(version = "2", hlc = "1735689600001-0000-watch",
            payload = note.payload.copyJson().put("attachments", JSONArray().put(descriptor)))))
        repeat(2) { runtime(server).use { assertTrue(it.round(status())); assertNull(it.pendingReason) } }
        assertTrue(server.ops.isEmpty())
        assertArrayEquals(image, NoteAssetFiles.readable(db, scratch.root, "photo.png")!!.readBytes())
        assertEquals(markdown, db.v3Rows("SELECT markdown FROM notes").single().getString("markdown"))
        assertTrue(store.pending().isEmpty())
    }

    @Test fun previouslyAcknowledgedMarkdownRepairsMissingLocatorEvenWhenBodyIsUnchanged() = runBlocking {
        val hash = v3Cid(markdown.toByteArray())
        store.rememberNote(hash, markdown)
        val server = Server()
        val raw = markdown.toByteArray()
        val content = SyncV3BlobPacker.pack(SyncV3BlobCodec(keys), SyncV3BlobKind.NOTE_BODY, 1,
            java.security.MessageDigest.getInstance("SHA-256").digest(raw), raw.size.toLong(), 4,
            { _, _ -> raw }, { cid, bytes -> server.blobBytes[cid] = bytes })
        val note = SyncV3Entity(SyncV3EntityKey("note", "note"), "1", hlc, JSONObject()
            .put("noteId", "note").put("contentSha256", hash).put("contentBytes", markdown.toByteArray().size)
            .put("contentCid", content.cid).put("attachments", JSONArray()))
        store.adopt(library, "1", listOf(note), union = false)
        runtime(server).use { assertTrue(it.round(status())) }
        assertTrue(server.ops.isEmpty())
        assertTrue(store.pending().any { it.entity.key.id == "note" })
        File(scratch.root, "notes/assets/photo.png").apply { parentFile!!.mkdirs(); writeBytes(byteArrayOf(1, 2, 3)) }
        repeat(2) { runtime(server).use { assertTrue(it.round(status())) } }
        val uploaded = codec.open(server.ops.single())
        assertEquals(hash, uploaded.getString("contentSha256"))
        assertFalse(uploaded.getJSONArray("attachments").getJSONObject(0).isNull("manifestCid"))
        assertTrue(store.pending().isEmpty())
    }

    @Test fun fencedMigrationUploadsLocalBookAndLinksMissingAttachmentToOldCarrier() = runBlocking {
        writeBook(book, available = true)
        writeNote(markdown)
        val server = Server()
        val raw = ByteArray(123) { it.toByte() }
        val scope = JSONObject().put("repoId", "ab".repeat(16)).put("libraryEpoch", "1").put("contentGeneration", "1")
        val anchor = JSONObject().put("commitOid", "commit:sha256:" + "aa".repeat(32))
            .put("revision", "1").put("rollbackGeneration", "0")
        val entity = "cc".repeat(32)
        writer.upsert("note_assets", listOf("assetId"), JSONObject().put("assetId", "v2-placeholder")
            .put("noteId", "note").put("storageKey", "photo.png").put("mimeType", "image/png")
            .put("displayName", "photo.png").put("createdAt", 100).put("deleted", false)
            .put("sha256", "syncv2:$entity").put("byteCount", 0))
        val binding = SyncV2BodyCodec.Binding("asset", "photo.png", entity, SyncV2BodyCodec.revision("asset", entity, v3Cid(raw)))
        val prepared = SyncV2Signing.fromPrivate(ByteArray(32) { 1 }, "bb".repeat(16), "ee".repeat(16)).use {
            SyncV2BodyCodec.prepare(scope, anchor, binding, ByteArray(32), 1, it, raw)
        }
        val body = prepared.descriptor.getJSONObject("body")
        val carrier = body.getString("carrierId")
        val descriptor = JSONObject()
        for (field in listOf("carrierId", "manifest", "chunks", "sourceSnapshotId", "keyVersion")) {
            descriptor.put(field, body.get(field))
        }
        server.descriptors[carrier] = descriptor
        val head = SyncV2PhoneProduct.V3FenceHead(emptyMap(), emptyMap(), emptyList(),
            mapOf("photo.png" to SyncV2BodyCodec.MigrationCarrier(carrier, v3Cid(raw), 123)))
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
        assertEquals(listOf(carrier), noteOp.getJSONArray("legacyCarrierIds").strings())
        val attachment = codec.open(noteOp).getJSONArray("attachments").getJSONObject(0)
        assertTrue(attachment.isNull("manifestCid"))
        assertEquals(carrier, attachment.getString("legacyCarrierId"))
        assertEquals(123, attachment.getInt("bytes"))
        server.blobBytes.putAll(prepared.objects)
        assertTrue(runCatching {
            SyncV2BodyCodec.migratedAsset(descriptor, carrier, "other.png", ByteArray(32)) { sha, _ -> prepared.objects.getValue(sha) }
        }.isFailure)
        assertTrue(runCatching {
            SyncV2BodyCodec.migratedAsset(descriptor, carrier, "photo.png", ByteArray(32)) { sha, _ ->
                prepared.objects.getValue(sha).clone().also { it[0] = 0 }
            }
        }.isFailure)
        // An old client already acknowledged this note without installing its V2 attachment.
        val note = SyncV3Entity(SyncV3EntityKey("note", "note"), "1", hlc, codec.open(noteOp))
        store.rememberNote(v3Cid(markdown.toByteArray()), markdown)
        store.adopt(library, "1", listOf(note), union = false)
        db.execSQL("DELETE FROM syncv3_pending_body")
        db.execSQL("UPDATE syncv3_meta SET legacyAssetsQueued=0")
        runtime(server).use {
            assertTrue(store.isNotePendingHydration("note"))
            assertTrue(it.hydrateNote(library, "note"))
        }
        assertArrayEquals(raw, NoteAssetFiles.current(db, scratch.root, "photo.png").readBytes())
        assertEquals(v3Cid(raw), db.v3Rows("SELECT sha256 FROM note_assets WHERE assetId='v2-placeholder'")
            .single().getString("sha256"))
        runtime(server).use { assertFalse(it.hydrateNote(library, "note")) }
        assertFalse(store.isNotePendingHydration("note"))
    }

    @Test fun replacedLibraryRebuildsAvailableBodyAndRetainsMissingIntents() = runBlocking {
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
        assertEquals(setOf("sync_v3_missing_body_pending:book:client_blob_unavailable",
            "sync_v3_missing_body_pending:note:client_blob_unavailable",
            "sync_v3_body_missing:BOOK_NO_CHAPTERS", "sync_v3_body_missing:NOTE_UNAVAILABLE"), diagnostics.toSet())
        assertEquals("$markdown\nLocal edit", db.v3Rows("SELECT markdown FROM notes WHERE noteId='note'").single().getString("markdown"))
        assertEquals(2, db.v3Rows("SELECT bookId FROM imported_books").size)
        assertEquals(setOf(missingBook, "note"), store.pending().map { it.entity.key.id }.toSet())

        // A retry keeps both edits and reports only the fixed missing-source classes.
        runtime(server, diagnostics::add).use { assertTrue(it.round(status())) }
        assertEquals(2, diagnostics.count { it.startsWith("sync_v3_missing_body_pending:") })
        assertEquals(2, diagnostics.count { it == "sync_v3_body_missing:BOOK_NO_CHAPTERS" })
        assertEquals(2, diagnostics.count { it == "sync_v3_body_missing:NOTE_UNAVAILABLE" })
        writeNote("New edit without the missing attachment")
        runtime(server, diagnostics::add).use { assertTrue(it.round(status())) }
        assertEquals("note", server.ops.last().getString("entityId"))
        assertEquals(listOf(missingBook), store.pending().map { it.entity.key.id })
    }

    private inner class Server {
        var begins = 0
        var aborts = 0
        val descriptors = mutableMapOf<String, JSONObject>()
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
            if ((path.startsWith("blobs/") || path.contains("/objects/")) && request.method in setOf("HEAD", "GET")) {
                val cid = path.substringAfterLast('/')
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
                path == "migration/abort" -> { aborts++; JSONObject() }
                path.startsWith("legacy/carriers/") -> descriptors.getValue(path.substringAfterLast('/'))
                path == "migration/begin" -> JSONObject().also { begins++ }.put("status", "granted").put("libraryId", library).put("state", "precopy")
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

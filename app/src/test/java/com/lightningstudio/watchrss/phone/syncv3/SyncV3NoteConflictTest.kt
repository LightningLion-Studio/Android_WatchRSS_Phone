package com.lightningstudio.watchrss.phone.syncv3

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.lightningstudio.watchrss.phone.connection.bluetooth.NoteSyncPayload
import com.lightningstudio.watchrss.phone.data.db.PhoneCompanionDatabase
import com.lightningstudio.watchrss.phone.data.note.MarkdownMergeResult
import com.lightningstudio.watchrss.phone.data.note.NoteRepository
import kotlinx.coroutines.runBlocking
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class SyncV3NoteConflictTest {
    private val room = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), PhoneCompanionDatabase::class.java)
        .allowMainThreadQueries().build()
    private val notes = NoteRepository(room.noteDao(), "phone")
    private val keys = SyncV3Keys("11111111-2222-4333-8444-555555555555") { ByteArray(32) }
    private val codec = SyncV3OpCodec(keys)
    private val library = "66666666-7777-4888-8999-aaaaaaaaaaaa"
    private val key = SyncV3EntityKey("note", "n")
    private fun reopen() = SyncV3RoomStore(room, "account", keys, "phone", {})
    private var store = reopen()

    @After fun close() = room.close()

    private fun hash(body: String) = v3Cid(body.toByteArray())
    private fun cloud(body: String, version: String = "1"): SyncV3Entity {
        store.rememberNote(hash(body), body)
        return SyncV3Entity(key, version, "1735689600000-0000-watch", JSONObject()
            .put("noteId", key.id).put("title", "title").put("pinned", false)
            .put("contentSha256", hash(body)).put("deleted", false))
    }

    private fun start() = assertTrue(store.adopt(library, "1", listOf(cloud("A")), union = false))

    private fun prepared(body: String): SyncV3Intent {
        val pending = store.pending().single()
        store.rememberNote(hash(body), body)
        return pending.copy(entity = pending.entity.copy(payload = pending.entity.payload.copyJson()
            .put("contentSha256", hash(body))))
    }

    private fun engine(reply: (JSONObject) -> JSONObject): SyncV3Engine {
        val http = SyncV3Http("https://example.invalid", "phone") { builder ->
            val request = builder.build()
            val body = if (request.url.encodedPath.endsWith("/updates")) {
                JSONObject().put("libraryId", library).put("nextAfter", "1").put("hasMore", false).put("ops", JSONArray())
            } else {
                val buffer = Buffer()
                checkNotNull(request.body).writeTo(buffer)
                val op = JSONObject(buffer.readUtf8()).getJSONArray("ops").getJSONObject(0)
                JSONObject().put("results", JSONArray().put(reply(op).put("opId", op.getString("opId"))))
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("test")
                .body(body.toString().toResponseBody()).build()
        }
        return SyncV3Engine(http, codec, store, prepareOutgoing = { _, _, _ ->
            prepared("B").also { it.entity.payload.put("contentCid", "a".repeat(64)).put("contentBytes", 1) }
        })
    }

    @Test fun historicalBtAndBleEchoCannotReplaceCloudAdvanceOrHideAFork() = runBlocking {
        start()
        val old = notes.note("n")!!
        val payload = NoteSyncPayload.manifest("watch", listOf(old))
        store.apply(library, "2", listOf(cloud("B", "2")))
        val current = notes.note("n")!!
        val bt = NoteSyncPayload.decodeNotes(payload).single()
        val ble = NoteSyncPayload.fromJson(payload).single()
        assertTrue(notes.applyRemoteWithChanges(bt, "bt", true).mergeResult is MarkdownMergeResult.Merged)
        assertTrue(notes.applyRemote(ble, "ble") is MarkdownMergeResult.Merged)
        assertEquals(current, notes.note("n"))
        assertTrue(room.noteDao().conflictsFor("n").isEmpty())
        val fork = old.copy(markdown = "C", contentHash = hash("C"))
        assertEquals(MarkdownMergeResult.Conflict, notes.applyRemote(fork, "bt"))
        assertEquals("C", room.noteDao().conflictsFor("n").single().remoteMarkdown)
        assertEquals("B", notes.note("n")!!.markdown)
    }

    @Test fun adoptionKeepsUnilateralEditPendingEvenWhenCloudClockIsNewer() = runBlocking {
        notes.save("n", "title", "A")
        notes.save("n", "local title", "B")
        val remote = cloud("A", "7").copy(hlc = "9999999999999-0000-watch")
        assertTrue(store.adopt(library, "8", listOf(remote), union = false, writable = false))
        assertEquals("B", notes.allNotes().single().markdown)
        assertEquals("local title", notes.note("n")!!.title)
        assertEquals("7", reopen().pending().single().expectedVersion)
    }

    @Test fun ackWithoutCachedBodyAdvancesBothBaseFields() = runBlocking {
        start()
        notes.save("n", "title", "B")
        val upload = prepared("B")
        reopen().acknowledge(upload, upload.entity.copy(version = "2"))
        assertEquals("B", notes.note("n")!!.baseMarkdown)
        assertEquals(hash("B"), notes.note("n")!!.baseContentHash)
    }

    @Test fun lostBatchAckThenEditAndRestartRebasesWithoutCopy() = runBlocking {
        start()
        notes.save("n", "title", "B")
        lateinit var applied: JSONObject
        val first = engine { op ->
            applied = op.put("revision", "2")
            throw IOException("lost ack")
        }
        val status = JSONObject().put("libraryId", library).put("activeKeyVersion", 1).put("writable", true)
        assertTrue(runCatching { first.round(status) }.exceptionOrNull() is IOException)
        notes.save("n", "title", "C")
        store = reopen()
        val retry = engine { op ->
            assertEquals("2", op.getString("expectedVersion"))
            assertEquals(hash("C"), codec.open(op).getString("contentSha256"))
            JSONObject().put("status", "applied").put("newVersion", "3")
        }
        store.apply(library, "2", listOf(retry.decode(applied)))
        assertEquals("2", store.pending().single().expectedVersion)
        assertTrue(store.isNotePendingHydration("n"))
        retry.submit(library, 1, prepared("C"))
        assertFalse(store.isNotePendingHydration("n"))
        assertEquals("C", notes.allNotes().single().markdown)
        assertTrue(store.pending().isEmpty())
    }

    @Test fun metadataOnlyCasConflictKeepsLocalBodyAndRemoteMetadata() = runBlocking {
        start()
        notes.save("n", "title", "B")
        val remote = cloud("A", "2").payload.put("title", "renamed").put("folderId", "folder").put("pinned", true)
        val envelope = codec.seal("note", "n", 1, "1735689600001-0000-watch", remote)
            .put("revision", "2").put("deleted", false)
        var calls = 0
        engine { op ->
            if (++calls == 1) JSONObject().put("status", "conflict").put("currentVersion", "2").put("latestEntity", envelope)
            else {
                assertEquals("2", op.getString("expectedVersion"))
                assertEquals(hash("B"), codec.open(op).getString("contentSha256"))
                JSONObject().put("status", "applied").put("newVersion", "3")
            }
        }.submit(library, 1, prepared("B"))
        assertEquals(2, calls)
        val note = notes.allNotes().single()
        assertEquals("B", note.markdown)
        assertEquals("renamed", note.title)
        assertEquals("folder", note.folderId)
        assertTrue(note.pinned)
        assertTrue(store.pending().isEmpty())
    }

    @Test fun firstUploadRacingAnInsertUsesTheLocalAncestor() = runBlocking {
        assertTrue(store.adopt(library, "1", emptyList(), union = false))
        notes.save("n", "title", "A")
        notes.save("n", "local title", "B")
        val remote = cloud("A").payload.put("pinned", true)
        val envelope = codec.seal("note", "n", 1, "1735689600001-0000-watch", remote)
            .put("revision", "1").put("deleted", false)
        var calls = 0
        engine { op ->
            if (++calls == 1) JSONObject().put("status", "conflict").put("currentVersion", "1").put("latestEntity", envelope)
            else {
                assertEquals("1", op.getString("expectedVersion"))
                assertEquals(hash("B"), codec.open(op).getString("contentSha256"))
                JSONObject().put("status", "applied").put("newVersion", "2")
            }
        }.submit(library, 1, prepared("B"))
        val note = notes.allNotes().single()
        assertEquals("B", note.markdown)
        assertEquals("local title", note.title)
        assertTrue(note.pinned)
        assertTrue(store.pending().isEmpty())
    }

    @Test fun genuineCasForkPreservesBothBodies() = runBlocking {
        start()
        notes.save("n", "title", "B")
        val remote = cloud("C", "2")
        val envelope = codec.seal("note", "n", 1, remote.hlc, remote.payload).put("revision", "2").put("deleted", false)
        engine { JSONObject().put("status", "conflict").put("currentVersion", "2").put("latestEntity", envelope) }
            .submit(library, 1, prepared("B"))
        assertEquals(setOf("B", "C"), notes.allNotes().map { it.markdown }.toSet())
        assertEquals("n", store.pending().single().entity.payload.getString("conflictOfNoteId"))
    }

    @Test fun lostSingleAckIsRecognizedDuringCasButAnotherOpIsNot() = runBlocking {
        start()
        notes.save("n", "title", "B")
        lateinit var applied: JSONObject
        val first = engine { op ->
            applied = op.put("revision", "2")
            throw IOException("lost ack")
        }
        assertTrue(runCatching { first.submit(library, 1, prepared("B")) }.exceptionOrNull() is IOException)
        notes.save("n", "title", "C")
        store = reopen()
        var calls = 0
        val retry = engine { op ->
            if (++calls == 1) JSONObject().put("status", "conflict").put("currentVersion", "2").put("latestEntity", applied)
            else {
                assertEquals("2", op.getString("expectedVersion"))
                assertEquals(hash("C"), codec.open(op).getString("contentSha256"))
                JSONObject().put("status", "applied").put("newVersion", "3")
            }
        }
        val prior = retry.decode(applied)
        assertTrue(store.isOwnNoteCommit(library, prior))
        assertFalse(store.isOwnNoteCommit(library, prior.copy(opId = java.util.UUID.randomUUID().toString())))
        assertFalse(store.isOwnNoteCommit(library, prior.copy(payload = cloud("other").payload)))
        assertFalse(store.isOwnNoteCommit(library, prior.copy(version = "1")))
        assertFalse(store.isOwnNoteCommit("other", prior))
        retry.submit(library, 1, prepared("C"))
        assertEquals(2, calls)
        assertEquals("C", notes.allNotes().single().markdown)
        assertFalse(store.isOwnNoteCommit(library, prior))
    }

    @Test fun historicalHashCannotMaskAnExplicitRevertOrMismatchedBytes() = runBlocking {
        start()
        val old = notes.note("n")!!
        store.apply(library, "2", listOf(cloud("B", "2")))
        val forged = old.copy(markdown = "C")
        assertEquals(MarkdownMergeResult.Conflict, notes.applyRemote(forged, "watch"))
        val revert = old.copy(baseMarkdown = "B", baseContentHash = hash("B"))
        assertTrue(notes.applyRemote(revert, "watch") is MarkdownMergeResult.Merged)
        assertEquals("A", notes.note("n")!!.markdown)
    }
}

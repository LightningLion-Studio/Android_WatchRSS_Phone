package com.lightningstudio.watchrss.phone.syncv3

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.lightningstudio.watchrss.phone.data.db.PhoneCompanionDatabase
import com.lightningstudio.watchrss.phone.syncv2.SyncV2PhoneApply
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
class SyncV3RoomStoreIncrementalTest {

    private lateinit var room: PhoneCompanionDatabase
    private lateinit var store: SyncV3RoomStore
    private val db get() = room.openHelper.writableDatabase
    private val writer get() = SyncV2PhoneApply(db)
    private val keys = SyncV3Keys("11111111-2222-4333-8444-555555555555") { ByteArray(32) }
    private val baseHlc = "1735689600000-0000-watch"

    @Before
    fun setUp() {
        room = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            PhoneCompanionDatabase::class.java
        ).allowMainThreadQueries().build()
        store = SyncV3RoomStore(room, "account-inc", keys, "phone", {})
    }

    @After
    fun tearDown() {
        room.close()
    }

    private fun noteEntity(id: String, text: String, folderId: String? = null, revision: String = "1"): SyncV3Entity {
        val digest = v3Cid(text.toByteArray())
        store.rememberNote(digest, text)
        val payload = JSONObject()
            .put("noteId", id)
            .put("title", "Title-$id")
            .put("contentSha256", digest)
            .put("folderId", folderId ?: JSONObject.NULL)
        return SyncV3Entity(SyncV3EntityKey("note", id), revision, baseHlc, payload)
    }

    private fun folderEntity(id: String, name: String, deleted: Boolean = false, revision: String = "1"): SyncV3Entity =
        SyncV3Entity(
            SyncV3EntityKey("folder", id),
            revision,
            baseHlc,
            JSONObject()
                .put("folderId", id)
                .put("name", name)
                .put("sortOrder", 0)
                .put("deleted", deleted),
            deleted = deleted
        )

    @Test
    fun noteRecoveryIsScopedAndOnlyRetriesTransientOrAvailableKeyFailures() {
        fun pending() = hasPendingSyncV3NoteRecovery(db, "account-inc")
        val note = SyncV3EntityKey("note", "n1")
        store.releasePullQuarantineOnKeyRingChange(1) { true }
        store.quarantinePull(note, "1", "client_aead_invalid", 1)
        assertFalse(pending())
        assertFalse(store.releasePullQuarantineOnKeyRingChange(2) { true })
        store.quarantinePull(note, "1", "client_key_unavailable", 2)
        assertTrue(pending())
        assertFalse(hasPendingSyncV3NoteRecovery(db, "other-account"))
        assertFalse(store.releasePullQuarantineOnKeyRingChange(2) { false })
        assertTrue(store.releasePullQuarantineOnKeyRingChange(2) { it == 2L })
        assertTrue(store.adopt("lib", "1", listOf(noteEntity("n1", "Recovered")), false, true))
        assertFalse(pending())
        store.quarantinePull(note, "2", "SocketTimeoutException", 2)
        assertTrue(pending())
        assertTrue(store.releasePullQuarantineOnKeyRingChange(2) { true })
        assertTrue(store.adopt("lib", "2", listOf(noteEntity("n1", "Retried", revision = "2")), false, true))
        assertFalse(pending())
        val body = noteEntity("n2", "local").also {
            it.payload.put("contentSha256", v3Cid("pending".toByteArray())).put("contentCid", "a".repeat(64))
        }
        store.apply("lib", "3", listOf(body))
        assertTrue(pending())
        store.rememberNote(body.payload.getString("contentSha256"), "pending")
        store.applyHydratedNote(body)
        assertFalse(pending())
    }

    @Test
    fun incrementalApplyUpdatesScopedEntitiesAndCascadesFolderDelete() {
        val folder = folderEntity("f1", "Work", revision = "1")
        val note1 = noteEntity("n1", "hello 1", folderId = "f1", revision = "1")
        val note2 = noteEntity("n2", "hello 2", folderId = null, revision = "1")

        assertTrue(store.adopt("lib-1", "1", listOf(folder, note1, note2), union = false, writable = true))
        assertTrue(store.pending().isEmpty())

        // Incremental page updates only n2; n1 and f1 remain intact.
        val note2Updated = noteEntity("n2", "hello 2 updated", folderId = null, revision = "2")
        store.apply("lib-1", "2", listOf(note2Updated))

        assertEquals("2", store.cursor()?.after)
        val bodies = db.v3Rows("SELECT noteId, markdown, folderId FROM notes WHERE deleted=0")
            .associate { it.getString("noteId") to (it.getString("markdown") to it.stringOrNull("folderId")) }
        assertEquals("hello 1" to "f1", bodies["n1"])
        assertEquals("hello 2 updated" to null, bodies["n2"])
        assertTrue(store.pending().isEmpty())

        // Incremental page deletes folder f1; note n1 must be detached (folderId=NULL) and baseline updated.
        val folderDeleted = folderEntity("f1", "Work", deleted = true, revision = "3")
        store.apply("lib-1", "3", listOf(folderDeleted))

        val n1Folder = db.v3Rows("SELECT folderId FROM notes WHERE noteId=?", "n1").single().stringOrNull("folderId")
        assertNull(n1Folder)
        assertTrue(store.pending().isEmpty())
    }

    @Test
    fun pendingReusesStableHlcWithoutRedundantWritesAndClearsStaleQuarantine() {
        writer.upsert(
            "notes",
            listOf("noteId"),
            JSONObject()
                .put("noteId", "local-note")
                .put("title", "Draft 1")
                .put("markdown", "Body 1")
                .put("contentHash", v3Cid("Body 1".toByteArray()))
                .put("baseContentHash", "")
                .put("baseMarkdown", "")
                .put("updatedAt", 1000L)
        )

        val firstPending = store.pending()
        assertEquals(1, firstPending.size)
        val firstHlc = firstPending.single().entity.hlc
        val firstToken = firstPending.single().localToken

        // Second pending() call with unchanged local state takes read-only path and keeps exact HLC.
        val secondPending = store.pending()
        assertEquals(1, secondPending.size)
        assertEquals(firstHlc, secondPending.single().entity.hlc)
        assertEquals(firstToken, secondPending.single().localToken)

        // Shelve publish for current token, then modify note locally: pending() must clear quarantine & emit new HLC.
        store.shelvePublish(secondPending.single(), "transient_error", 1L)
        assertTrue(store.pending().isEmpty())

        writer.upsert(
            "notes",
            listOf("noteId"),
            JSONObject()
                .put("noteId", "local-note")
                .put("title", "Draft 2")
                .put("markdown", "Body 2")
                .put("contentHash", v3Cid("Body 2".toByteArray()))
                .put("baseContentHash", "")
                .put("baseMarkdown", "")
                .put("updatedAt", 2000L)
        )

        val thirdPending = store.pending()
        assertEquals(1, thirdPending.size)
        assertFalse(thirdPending.single().localToken == firstToken)
        assertTrue(store.shelvedPublishKeys().isEmpty())
    }
}

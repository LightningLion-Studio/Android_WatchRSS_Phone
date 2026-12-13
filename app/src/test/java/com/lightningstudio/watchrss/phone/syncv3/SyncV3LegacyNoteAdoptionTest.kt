package com.lightningstudio.watchrss.phone.syncv3

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.lightningstudio.watchrss.phone.data.db.PhoneCompanionDatabase
import com.lightningstudio.watchrss.phone.syncv2.SyncV2PhoneApply
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class SyncV3LegacyNoteAdoptionTest {
    private lateinit var room: PhoneCompanionDatabase
    private lateinit var store: SyncV3RoomStore
    private val db get() = room.openHelper.writableDatabase
    private val writer get() = SyncV2PhoneApply(db)
    private val hash = v3Cid("main".toByteArray())
    private val copyId = "619e12b440f0d0523a0e95812420cd942eadb8754443547ac26f58bb8c670aec"
    private val body = "第一行\n第二行🌿"
    private val key = SyncV3EntityKey("note", "n-1")
    private val cloud get() = SyncV3Entity(key, "5", "1735689600000-0000-watch", JSONObject()
        .put("contentSha256", hash).put("noteId", key.id).put("updatedAtMs", 100)
        .put("title", "memo").put("pinned", false).put("deleted", false))

    @Before fun open() {
        room = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), PhoneCompanionDatabase::class.java)
            .allowMainThreadQueries().build()
        store = SyncV3RoomStore(room, "account", SyncV3Keys("11111111-2222-4333-8444-555555555555") { ByteArray(32) }, "phone", {})
        writer.upsert("notes", listOf("noteId"), JSONObject().put("noteId", key.id).put("markdown", "main")
            .put("title", "memo").put("baseMarkdown", "main").put("modifiedBy", "phone")
            .put("updatedAt", 100).put("contentHash", hash).put("baseContentHash", hash))
        store.rememberNote(hash, "main")
    }

    @After fun close() = room.close()

    @Test fun laterMetadataOnlyEditSurvivesMigrationClockAndTakesRemoteCasBase() {
        db.execSQL("UPDATE notes SET pinned=1,title='renamed',updatedAt=120")
        assertFalse(store.adopt("library", "1", listOf(cloud), union = false, writable = false))
        assertNull(store.cursor())
        assertTrue(store.adopt("library", "1", listOf(cloud), union = false, writable = true))
        val pending = store.pending().single()
        assertEquals("5", pending.expectedVersion)
        assertTrue(pending.entity.payload.getBoolean("pinned"))
        assertEquals("renamed", pending.entity.payload.getString("title"))
        assertEquals(pending.localToken, store.pending().single().localToken)
    }

    @Test fun laterDeleteSurvivesAdoptionAndAnOlderAckCannotCoverIt() {
        db.execSQL("UPDATE notes SET deleted=1,deletedAt=119,updatedAt=119")
        assertTrue(store.adopt("library", "1", listOf(cloud), union = false, writable = true))
        val deletion = store.pending().single()
        assertTrue(deletion.entity.deleted)
        assertEquals("5", deletion.expectedVersion)
        db.execSQL("UPDATE notes SET deleted=0,deletedAt=0,updatedAt=150,pinned=1")
        store.acknowledge(deletion, deletion.entity.copy(version = "6"))
        assertTrue(store.pending().single().entity.payload.flag("pinned"))
    }

    private fun editedCloud() = cloud.also {
        val digest = v3Cid(body.toByteArray())
        it.payload.put("contentSha256", digest)
        store.rememberNote(digest, body)
    }

    @Test fun laterPinMergesWithChangedRemoteText() {
        db.execSQL("UPDATE notes SET pinned=1,updatedAt=120")
        store.adopt("library","1",listOf(editedCloud()),union=false)
        val pending = store.pending().single()
        assertEquals("5", pending.expectedVersion)
        assertTrue(pending.entity.payload.flag("pinned"))
        assertEquals(body,db.v3Rows("SELECT markdown FROM notes").single().getString("markdown"))
    }

    @Test fun laterDeleteKeepsConcurrentRemoteTextAsAStableCopy() {
        db.execSQL("UPDATE notes SET deleted=1,updatedAt=120,deletedAt=120")
        val edited = editedCloud()
        assertFalse(store.adopt("library","1",listOf(edited),union=false,writable=false))
        assertTrue(store.adopt("library","1",listOf(edited),union=false,writable=true))
        val pending = store.pending().associateBy { it.entity.key.id }
        assertEquals(setOf(key.id,copyId),pending.keys)
        assertTrue(pending.getValue(key.id).entity.deleted)
        assertEquals("5",pending.getValue(key.id).expectedVersion)
        assertEquals("0",pending.getValue(copyId).expectedVersion)
        assertEquals(body,db.v3Rows("SELECT markdown FROM notes WHERE noteId=?",copyId).single().getString("markdown"))
    }

    @Test fun remoteMetadataNewerThanUnmodifiedLocalIsApplied() {
        store.adopt("library", "1", listOf(cloud.also {
            it.payload.put("updatedAtMs", 110).put("pinned", true)
        }), union = false)
        assertTrue(db.v3Rows("SELECT pinned FROM notes").single().flag("pinned"))
        assertTrue(store.pending().isEmpty())
    }

    private fun conflict(id: String, remote: String, resolved: Long = 0) = JSONObject()
        .put("conflictId", id).put("noteId", key.id).put("baseMarkdown", "base").put("localMarkdown", "main")
        .put("remoteMarkdown", remote).put("remoteDeviceId", "other").put("createdAt", 80).put("resolvedAt", resolved)

    @Test fun frozenAndRoomSourcesDeriveTheSameIdAndDoNotResendAfterReceipt() {
        val rows = listOf(conflict("a",body), conflict("b",body), conflict("c","old", 120))
        for (record in rows) writer.upsert("note_conflicts", listOf("conflictId"), record)
        val record = JSONObject().put("meta", JSONObject().put("kind","note").put("logicalId", key.id)
            .put("payload",JSONObject().put("title", "memo"))).put("state", JSONObject().put("payload",JSONObject()
                .put("contentHash", hash).put("deleted", false)
                .put("noteConflicts", JSONObject().put("version",1).put("records",JSONArray(rows)))))
        val copies = SyncV3LegacyNotes.fromControl(listOf(record))
        assertEquals(setOf(copyId), copies.keys)
        assertEquals(setOf(copyId, key.id), store.migrationIntents().map { it.entity.key.id }.toSet())
        store.adopt("library","1",listOf(cloud),union=false)
        assertFalse(hasAdoptedCleanLibrary(db,"account","library"))
        val copy = store.pending().single()
        assertEquals(copyId, copy.entity.key.id)
        assertEquals(key.id, copy.entity.payload.getString("conflictOfNoteId"))
        assertEquals(body, copy.conflictMarkdown)
        assertTrue(store.isCurrent(copy))
        store.rememberNote(v3Cid(body.toByteArray()), body)
        store.acknowledge(copy, copy.entity.copy(version="1"))
        assertEquals(body, db.v3Rows("SELECT markdown FROM notes WHERE noteId=?",copyId).single().getString("markdown"))
        assertTrue(store.pending().isEmpty())
        assertTrue(hasAdoptedCleanLibrary(db,"account","library"))
    }

    @Test fun alreadyMigratedLibraryCanRecoverConflictButNotAfterResolution() {
        store.adopt("library","1",listOf(cloud),union=false)
        writer.upsert("note_conflicts", listOf("conflictId"), conflict("a",body))
        val copy = store.pending().single()
        db.execSQL("UPDATE note_conflicts SET resolvedAt=500")
        assertFalse(store.isCurrent(copy))
        assertTrue(store.pending().isEmpty())
        assertTrue(hasAdoptedCleanLibrary(db,"account","library"))
    }
}

package com.lightningstudio.watchrss.phone.syncv3

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.lightningstudio.watchrss.phone.connection.bluetooth.NoteSyncPayload
import com.lightningstudio.watchrss.phone.data.db.PhoneCompanionDatabase
import com.lightningstudio.watchrss.phone.data.note.MarkdownNoteCodec
import com.lightningstudio.watchrss.phone.data.note.NoteConflictEntity
import com.lightningstudio.watchrss.phone.data.note.NoteEditorPreferenceMigration
import com.lightningstudio.watchrss.phone.data.note.NoteRepository
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34, 35], application = Application::class, manifest = Config.NONE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class SyncV3NoteBytesTest {
    private val room = Room.inMemoryDatabaseBuilder(
        ApplicationProvider.getApplicationContext(), PhoneCompanionDatabase::class.java
    ).addCallback(NoteEditorPreferenceMigration).allowMainThreadQueries().build()
    private val dao = room.noteDao()
    private val notes = NoteRepository(dao, "phone")
    private val db = room.openHelper.writableDatabase
    private val keys = SyncV3Keys("11111111-2222-4333-8444-555555555555") { ByteArray(32) }
    private val model = SyncV3RoomModel(room, keys, "phone")
    private val samples = listOf(
        "\uFEFF中文😀\r\n![图](assets/image.png)", "\uFEFF\uFEFFdouble", "\uFEFF",
        "\uFFFE甲😀乙", "\uFFFF乙", "\uFFFD丙", "\u0000甲", "甲\uFFFE\uFFFF\uFFFD\uFEFF乙",
        "普通文字🚲", "**\uFEFFplain**", "\uFEFF" + "a".repeat(65532) + "🚲乙"
    )

    @After fun close() = room.close()

    private fun hash(text: String) = v3Cid(text.toByteArray())
    private fun remote(text: String) = SyncV3Entity(
        SyncV3EntityKey("note", "n"), "1", "1735689600000-0000-watch",
        JSONObject().put("noteId", "n").put("title", "title").put("contentSha256", hash(text))
            .put("createdAtMs", 10L).put("updatedAtMs", 20L).put("contentBytes", text.toByteArray().size)
    )

    private suspend fun assertContent(text: String, base: String = text) {
        val row = requireNotNull(notes.note("n"))
        val plain = MarkdownNoteCodec.toPlainText(text)
        assertEquals(text, row.markdown)
        assertEquals(hash(text), row.contentHash)
        assertEquals(base, row.baseMarkdown)
        assertEquals(hash(base), row.baseContentHash)
        assertEquals(plain, row.plainText)
        assertEquals(row, notes.noteForExport("n"))
        assertEquals(text, model.noteMarkdown("n"))
        db.query("""SELECT typeof(markdown),CAST(markdown AS BLOB),typeof(baseMarkdown),
            CAST(baseMarkdown AS BLOB),typeof(plainText),CAST(plainText AS BLOB) FROM notes WHERE noteId='n'""").use {
            assertTrue(it.moveToFirst())
            for ((index, expected) in listOf(text, base, plain).withIndex()) {
                assertEquals("text", it.getString(2 * index))
                assertArrayEquals(expected.toByteArray(), it.getBlob(2 * index + 1))
            }
        }
    }

    @Test fun localWriteRenameAndAppendPreserveBaseAndProjection() = runBlocking {
        for (body in samples) {
            dao.clearNotes()
            val original = notes.save("n", "\uFEFFtitle", body)
            assertContent(body)
            assertEquals(original, notes.note("n"))
            notes.save("n", "second", original.markdown, editorSourceMode = true)
            assertContent(body)
            notes.setPinned("n", true)
            assertContent(body)
            notes.save("n", "second", notes.note("n")!!.markdown + "!", pinned = true)
            assertContent(body + "!", body)
        }
    }

    @Test fun receiveInsertReplaceAndHydrateRoundTripAsText() = runBlocking {
        for (body in samples) {
            val entity = remote(body)
            val map = mapOf(hash(body) to body)
            dao.clearNotes()
            model.apply(entity, emptyMap(), map)
            assertContent(body)
            notes.save("n", "local", "seed")
            model.apply(entity, emptyMap(), map)
            assertContent(body)
            dao.clearNotes()
            model.apply(entity, emptyMap(), emptyMap())
            assertTrue(NoteSyncPayload.isUnhydratedPlaceholder(notes.note("n")!!))
            model.applyHydratedBody(entity, map)
            assertContent(body)
            notes.save("n", "rename", notes.note("n")!!.markdown, editorSourceMode = true)
            assertContent(body)
        }
    }

    @Test fun historicalRepairNeedsEachRealBodyAndItsOwnDigest() = runBlocking {
        notes.save("n", "title", "seed")
        val body = "\uFEFF现稿"
        val base = "\uFEFF基线"
        db.execSQL("""UPDATE notes SET markdown='现稿',baseMarkdown='基线',
            plainText='现稿',contentHash=?,baseContentHash=? WHERE noteId='n'""", arrayOf(hash(body), hash(base)))
        val row = requireNotNull(notes.note("n"))
        assertEquals(body, row.markdown)
        assertEquals(base, row.baseMarkdown)
        assertEquals(body, model.noteMarkdown("n"))
        assertEquals(row, notes.noteForExport("n"))
        notes.save("n", "rename", row.markdown, editorSourceMode = true)
        assertContent(body, base)

        // A local edit is independent of an older missing prefix in the merge base.
        notes.save("n", "rename", "未同步改稿")
        db.execSQL("UPDATE notes SET baseMarkdown='基线' WHERE noteId='n'")
        notes.setPinned("n", true)
        assertContent("未同步改稿", base)
        model.applyHydratedBody(remote(body), mapOf(hash(body) to body))
        assertContent("未同步改稿", body)
        assertFalse(dao.commitNote("n", row, row))
        assertContent("未同步改稿", body)
    }

    @Test fun placeholderAndUnrelatedDigestNeverSupplyMissingBytes() = runBlocking {
        val body = "\uFEFF"
        model.apply(remote(body), emptyMap(), emptyMap())
        val placeholder = requireNotNull(notes.note("n"))
        assertTrue(NoteSyncPayload.isUnhydratedPlaceholder(placeholder))
        assertEquals("", placeholder.baseMarkdown)
        assertEquals("", model.noteMarkdown("n"))
        notes.save("n", "rename", placeholder.markdown)
        assertTrue(NoteSyncPayload.isUnhydratedPlaceholder(notes.note("n")!!))
        model.applyHydratedBody(remote(body), mapOf(hash(body) to body))
        assertContent(body)
        db.execSQL("UPDATE notes SET markdown='其他',plainText='其他',baseMarkdown='基线' WHERE noteId='n'")
        val other = requireNotNull(notes.note("n"))
        assertEquals("其他", other.markdown)
        assertEquals("基线", other.baseMarkdown)
        assertEquals("其他", model.noteMarkdown("n"))
        assertEquals(other, notes.noteForExport("n"))
    }

    @Test fun unverifiedConflictDefersOnlyThatRowAndCanRetryAfterAnEdit() = runBlocking {
        notes.save("n", "title", "本机原稿")
        val broken = hash("\uFEFF别的内容")
        db.execSQL("UPDATE notes SET contentHash=? WHERE noteId='n'", arrayOf(broken))
        val store = SyncV3RoomStore(room, "account", keys, "phone", {})
        val library = "66666666-7777-4888-8999-aaaaaaaaaaaa"
        val peer = remote("另一篇").let { it.copy(key = it.key.copy(id = "other"), payload = it.payload.put("noteId", "other")) }
        val rows = listOf(remote("云端"), peer)
        for (body in listOf("云端", "另一篇")) store.rememberNote(hash(body), body)
        assertFalse(store.adopt(library, "1", rows, union = false))
        assertEquals("本机原稿", notes.note("n")!!.markdown)
        assertEquals(broken, notes.note("n")!!.contentHash)
        assertEquals("另一篇", notes.note("other")!!.markdown)
        notes.save("n", "title", "\uFEFF新稿")
        assertTrue(store.adopt(library, "1", rows, union = false))
        assertEquals(setOf("云端", "另一篇", "\uFEFF新稿"), notes.allNotes().map { it.markdown }.toSet())
    }

    @Test fun conflictBodiesStayDistinctAndOpenAcrossReads() = runBlocking {
        val conflict = NoteConflictEntity("c", "n", "\uFEFF祖先", "\uFEFF甲", "\uFFFE乙", "watch", 1L)
        dao.upsertConflicts(listOf(conflict, conflict.copy(remoteMarkdown = "discarded")))
        assertEquals(listOf(conflict), dao.conflictsFor("n"))
        assertTrue(dao.hasConflictContent("n", conflict.baseMarkdown, conflict.localMarkdown, conflict.remoteMarkdown, "watch"))
        assertFalse(dao.hasConflictContent("n", conflict.baseMarkdown, "甲", conflict.remoteMarkdown, "watch"))
        val copies = SyncV3LegacyNotes.fromLocal(db).values
        assertEquals(setOf(conflict.localMarkdown, conflict.remoteMarkdown), copies.map { it.markdown }.toSet())
        assertTrue(copies.all { it.stillOpen(db) })
        dao.resolveConflict(conflict.conflictId, 2L)
        assertTrue(copies.none { it.stillOpen(db) })
    }
}

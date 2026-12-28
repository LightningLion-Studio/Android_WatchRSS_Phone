package com.lightningstudio.watchrss.phone.data.note

import android.app.Application
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.lightningstudio.watchrss.phone.data.db.PhoneCompanionDatabase
import com.lightningstudio.watchrss.phone.syncv3.SyncV3Entity
import com.lightningstudio.watchrss.phone.syncv3.SyncV3EntityKey
import com.lightningstudio.watchrss.phone.syncv3.SyncV3Keys
import com.lightningstudio.watchrss.phone.syncv3.SyncV3RoomModel
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.io.ByteArrayOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class LargeNoteCursorWindowTest {

    private lateinit var database: PhoneCompanionDatabase
    private val db: SupportSQLiteDatabase get() = database.openHelper.writableDatabase
    private val app: Application get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(app, PhoneCompanionDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun largeNoteMetadataChunkedReadOwnerKeysSyncV3AndZipExportDoNotThrowCursorWindowException() = runBlocking {
        // Combined columns > 2.7 MiB (markdown + baseMarkdown + plainText) exceed Android's 2 MiB CursorWindow.
        val assetKey = "pic-large-1.jpg"
        val largeMarkdown = "![photo](assets/$assetKey)\n" + "M".repeat(950 * 1024)
        val largeBase = "![photo](assets/$assetKey)\n" + "B".repeat(950 * 1024)
        val largePlain = "P".repeat(950 * 1024)
        val hash = MarkdownNoteCodec.sha256(largeMarkdown)
        val baseHash = MarkdownNoteCodec.sha256(largeBase)

        val note = NoteEntity(
            noteId = "large-note-1",
            folderId = null,
            title = "Large Note",
            markdown = largeMarkdown,
            plainText = largePlain,
            contentHash = hash,
            baseContentHash = baseHash,
            baseMarkdown = largeBase,
            pinned = false,
            createdAt = 100L,
            updatedAt = 200L,
            modifiedBy = "phone-1",
            deleted = false,
            deletedAt = 0L
        )
        database.noteDao().upsertNotes(listOf(note))

        val conflict = NoteConflictEntity(
            conflictId = noteConflictId("large-note-1", largeBase, largeMarkdown, largePlain, "watch-1"),
            noteId = "large-note-1",
            baseMarkdown = largeBase,
            localMarkdown = largeMarkdown,
            remoteMarkdown = "![photo](assets/$assetKey)\n" + "R".repeat(950 * 1024),
            remoteDeviceId = "watch-1",
            createdAt = 300L,
            resolvedAt = 0L
        )
        database.noteDao().upsertConflicts(listOf(conflict))

        // Scalar metadata + chunked DAO reads must not throw SQLiteBlobTooBigException.
        val metadata = database.noteDao().syncNoteMetadata()
        assertEquals(1, metadata.size)
        assertEquals("large-note-1", metadata.single().noteId)

        val loaded = database.noteDao().note("large-note-1")
        assertNotNull(loaded)
        assertEquals(largeMarkdown.length, loaded!!.markdown.length)
        assertEquals(largeBase.length, loaded.baseMarkdown.length)
        assertEquals(largePlain.length, loaded.plainText.length)

        val allNotes = database.noteDao().allNotes()
        assertEquals(1, allNotes.size)
        assertEquals(largeMarkdown, allNotes.single().markdown)

        val conflicts = database.noteDao().conflictsFor("large-note-1")
        assertEquals(1, conflicts.size)
        assertEquals(conflict.conflictId, conflicts.single().conflictId)

        val allConflicts = database.noteDao().allConflicts()
        assertEquals(1, allConflicts.size)

        // NoteAssetFiles.ownerKeys must find both the note and the conflict without CursorWindow overflow.
        val owners = NoteAssetFiles.ownerKeys(db, assetKey)
        assertEquals(listOf("note:large-note-1", "conflict:${conflict.conflictId}"), owners)

        // SyncV3RoomModel.noteMarkdown and apply/applyHydratedBody must not overflow CursorWindow.
        val model = SyncV3RoomModel(
            database,
            SyncV3Keys("00000000-0000-4000-8000-000000000001") { ByteArray(32) { 1 } },
            "phone-1"
        )
        assertEquals(largeMarkdown, model.noteMarkdown("large-note-1"))

        val entity = SyncV3Entity(
            key = SyncV3EntityKey("note", "large-note-1"),
            hlc = "0000000000400-0000-watch-1",
            version = "1",
            deleted = false,
            payload = JSONObject()
                .put("noteId", "large-note-1")
                .put("title", "Large Note Updated")
                .put("pinned", false)
                .put("createdAtMs", 100L)
                .put("contentSha256", hash)
                .put("excerpt", "excerpt")
        )
        model.apply(entity, emptyMap(), emptyMap())
        model.applyHydratedBody(entity, mapOf(hash to largeMarkdown))
        assertEquals(largeMarkdown, model.noteMarkdown("large-note-1"))

        // Streaming ZIP export must succeed for large notes.
        val repo = NoteRepository(database.noteDao(), "phone-1")
        val service = NoteImportExportService(app, repo)
        val out = ByteArrayOutputStream()
        service.exportZipTo(out)
        val entries = MarkdownNoteArchive.read(out.toByteArray())
        assertEquals(1, entries.size)
        assertEquals("notes/large-note-1.md", entries.single().path)
    }

    @Test
    fun importMarkdownRejectsOversizedBodyWithClearError() = runBlocking {
        val repo = NoteRepository(database.noteDao(), "phone-1")
        val service = NoteImportExportService(app, repo)
        val oversized = ByteArray(MAX_IMPORT_MARKDOWN_BYTES + 1) { 'a'.code.toByte() }
        try {
            service.importMarkdown("huge.md", "text/markdown", oversized)
            fail("Expected IllegalArgumentException for oversized Markdown import")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message.orEmpty().contains("4 MB"))
        }
    }
}

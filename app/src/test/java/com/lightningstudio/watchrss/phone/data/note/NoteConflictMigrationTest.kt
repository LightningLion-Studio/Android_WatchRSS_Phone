package com.lightningstudio.watchrss.phone.data.note

import android.database.Cursor
import android.database.sqlite.SQLiteBlobTooBigException
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteQuery
import androidx.test.core.app.ApplicationProvider
import com.lightningstudio.watchrss.phone.data.db.PhoneCompanionDatabase
import org.junit.After
import org.junit.Assert.assertEquals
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
class NoteConflictMigrationTest {

    private lateinit var database: PhoneCompanionDatabase
    private val db: SupportSQLiteDatabase get() = database.openHelper.writableDatabase

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            PhoneCompanionDatabase::class.java
        ).allowMainThreadQueries().build()
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun singleOversizedConflictRowDoesNotThrowCursorWindowException() {
        // 3 * 900 KiB = ~2.7 MiB in one row, exceeding Android's 2 MiB CursorWindow limit.
        val largeBase = "B".repeat(900 * 1024)
        val largeLocal = "L".repeat(900 * 1024)
        val largeRemote = "R".repeat(900 * 1024)
        val conflictId = noteConflictId("note-huge", largeBase, largeLocal, largeRemote, "watch-1")

        db.execSQL(
            """INSERT INTO note_conflicts(conflictId, noteId, baseMarkdown, localMarkdown, remoteMarkdown, remoteDeviceId, createdAt, resolvedAt)
               VALUES(?, ?, ?, ?, ?, ?, ?, ?)""",
            arrayOf<Any>(conflictId, "note-huge", largeBase, largeLocal, largeRemote, "watch-1", 100L, 0L)
        )

        normalizeStoredNoteConflicts(db)

        val count = db.query("SELECT COUNT(*) FROM note_conflicts WHERE noteId = ?", arrayOf("note-huge")).use {
            it.moveToFirst()
            it.getInt(0)
        }
        assertEquals(1, count)
    }

    @Test
    fun duplicateOversizedConflictAliasesDeduplicateViaChunkedReads() {
        // 3 * 850 KiB = ~2.55 MiB per row (>2 MiB CursorWindow limit).
        val largeBase = "A".repeat(850 * 1024)
        val largeLocal = "C".repeat(850 * 1024)
        val largeRemote = "D".repeat(850 * 1024)
        val noteId = "note-huge-dup"
        val deviceId = "watch-2"
        val legacyId = MarkdownNoteCodec.sha256(
            listOf(noteId, largeBase, largeLocal, largeRemote, deviceId).joinToString("\u0000")
        )
        val newId = noteConflictId(noteId, largeBase, largeLocal, largeRemote, deviceId)
        assertTrue(legacyId != newId)

        db.execSQL(
            """INSERT INTO note_conflicts(conflictId, noteId, baseMarkdown, localMarkdown, remoteMarkdown, remoteDeviceId, createdAt, resolvedAt)
               VALUES(?, ?, ?, ?, ?, ?, ?, ?)""",
            arrayOf<Any>(legacyId, noteId, largeBase, largeLocal, largeRemote, deviceId, 500L, 0L)
        )
        db.execSQL(
            """INSERT INTO note_conflicts(conflictId, noteId, baseMarkdown, localMarkdown, remoteMarkdown, remoteDeviceId, createdAt, resolvedAt)
               VALUES(?, ?, ?, ?, ?, ?, ?, ?)""",
            arrayOf<Any>(newId, noteId, largeBase, largeLocal, largeRemote, deviceId, 200L, 900L)
        )

        normalizeStoredNoteConflicts(db)

        val remaining = db.query(
            "SELECT conflictId, createdAt, resolvedAt FROM note_conflicts WHERE noteId = ?",
            arrayOf(noteId)
        ).use { c ->
            buildList {
                while (c.moveToNext()) {
                    add(Triple(c.getString(0), c.getLong(1), c.getLong(2)))
                }
            }
        }
        assertEquals(1, remaining.size)
        assertEquals(Triple(legacyId, 200L, 900L), remaining.single())
    }

    @Test
    fun onOpenSwallowsConflictMigrationFailureWithoutBrickingStartup() {
        var sawConflictQuery = false
        val failingDb = object : SupportSQLiteDatabase by db {
            override fun query(query: String): Cursor {
                if (query.contains("FROM note_conflicts")) {
                    sawConflictQuery = true
                    throw SQLiteBlobTooBigException("Row too big to fit into CursorWindow")
                }
                return db.query(query)
            }

            override fun query(query: String, bindArgs: Array<out Any?>): Cursor {
                if (query.contains("FROM note_conflicts")) {
                    sawConflictQuery = true
                    throw SQLiteBlobTooBigException("Row too big to fit into CursorWindow")
                }
                return db.query(query, bindArgs)
            }

            override fun query(query: SupportSQLiteQuery): Cursor {
                if (query.sql.contains("FROM note_conflicts")) {
                    sawConflictQuery = true
                    throw SQLiteBlobTooBigException("Row too big to fit into CursorWindow")
                }
                return db.query(query)
            }
        }
        // Must not throw even if normalizeStoredNoteConflicts encounters SQLiteBlobTooBigException.
        PhoneCompanionDatabase.ARTICLE_PROVENANCE_CALLBACK.onOpen(failingDb)
        assertTrue(sawConflictQuery)
    }
}

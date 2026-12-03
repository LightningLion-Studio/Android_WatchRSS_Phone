package com.lightningstudio.watchrss.phone.data.note

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.lightningstudio.watchrss.phone.data.db.PhoneCompanionDatabase
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/** Review acceptance assertions. Red assertions deliberately describe the required behavior. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class NoteMergeReviewTest {
    @Test fun RVM08_oldAncestorAfterARevertCannotBecomeTheDescendant() = runBlocking {
        val db = database()
        try {
            val dao = db.noteDao(); val repo = NoteRepository(dao, "phone") { 100 }
            repo.save("n", "T", "a")
            val b = repo.save("n", "T", "b")
            repo.applyRemote(peer(b, "a", "b"), "peer")
            assertEquals("b", dao.note("n")!!.markdown) // superseded: "a"; r3 retains current cycle branch.
            repo.applyRemote(b, "phone")
            assertEquals("RVM-08: cycle must retain current branch", "b", dao.note("n")!!.markdown)
            assertTrue(dao.conflictsFor("n").any { it.resolvedAt == 0L && it.localMarkdown == "b" && it.remoteMarkdown == "a" })
        } finally { db.close() }
    }
    @Test fun segmentedSyncReadsAndReplayPreserveLongUnicodeAndBothBodies() = runBlocking {
        val db = database()
        try {
            val dao = db.noteDao()
            val repo = NoteRepository(dao, "phone")
            val markdown = "正文🙂\u0000".repeat(170_000)
            val base = "原稿🙂\n".repeat(115_000)
            val incoming = NoteEntity("large", null, "标题", markdown, markdown,
                MarkdownNoteCodec.sha256(markdown), MarkdownNoteCodec.sha256(base), base, false, 1, 2, "watch")
            assertTrue(markdown.toByteArray().size+base.toByteArray().size > 2*1024*1024)
            assertEquals(1, repo.applyRemoteWithChanges(incoming,"watch",segmentedReads=true).changedNotes)
            assertEquals(incoming, repo.syncNote(incoming.noteId))
            assertEquals("", repo.syncNoteMetadata().single().markdown)
            assertEquals(0, repo.applyRemoteWithChanges(incoming,"watch",segmentedReads=true).changedNotes)
            val saved = repo.save(incoming.noteId,"标题",markdown+"尾")
            assertEquals(base,saved.baseMarkdown)
            assertEquals(saved,repo.note(incoming.noteId))
            assertEquals(saved,dao.search("正文").single())
            assertTrue(dao.observeNotes().first().single().markdown.isEmpty())

            val conflict = NoteConflictEntity("conflict", saved.noteId, base, saved.markdown, markdown, "watch", 3)
            dao.upsertConflicts(listOf(conflict, conflict.copy(conflictId = "second")))
            val summary = repo.observeConflicts().first().single()
            assertEquals("", summary.remoteMarkdown)
            assertEquals(conflict, repo.captureConflict(summary)?.conflict)
        } finally { db.close() }
    }

    @Test fun segmentedImageInventoryMatchesLegacyFormatAndOrder() = runBlocking {
        val db = database()
        try {
            val repo = NoteRepository(db.noteDao(), "phone")
            repo.save("n", "笔记", "![a](assets/body.png)\n![b](assets/attached.png)\n![c](assets/ignored.png)")
            val fixtures = listOf(
                NoteAssetEntity("attachment", "n", "1".repeat(64), "attached.png", "image/png", 12, "attached.png", true, 1),
                NoteAssetEntity("inline-only", "n", "2".repeat(64), "body.png", "image/png", 23, "body.png", true, 1),
            )
            repo.registerAsset(fixtures.first())
            val files = fixtures.associate {
                it.storageKey to com.lightningstudio.watchrss.phone.connection.bluetooth.NoteAssetInventoryEntry(it.storageKey, it.sha256, it.byteCount)
            }
            val codec = com.lightningstudio.watchrss.phone.connection.bluetooth.NoteAssetSyncPayload
            val expected = codec.inventory(repo.allNotes(), repo::assets) { files[it] }
            val actual = codec.inventory(repo.syncNoteMetadata(), repo::assets, repo::syncNote) { files[it] }
            assertEquals(fixtures.map { files.getValue(it.storageKey) }, expected)
            assertEquals(expected, actual)
        } finally { db.close() }
    }

    @Test fun staleCommitAdmissionRollsBackTheNoteAndItsReceipt() = runBlocking {
        val db = database()
        try {
            val repo = NoteRepository(db.noteDao(), "phone")
            val note = NoteEntity("old-response", null, "title", "body", "body", "hash", "base", "", false, 1, 2, "watch")
            var admissions = 0
            val failure = runCatching {
                repo.applyRemoteWithChanges(note, "watch", segmentedReads = true) {
                    if (++admissions == 2) error("AUTH_REVOKED")
                }
            }.exceptionOrNull()
            assertEquals("AUTH_REVOKED", failure?.message)
            assertNull(repo.note(note.noteId))
            assertFalse(db.noteDao().hasRemoteReceipt(noteRemoteSnapshotHash(note, "watch")))
        } finally { db.close() }
    }

    private fun database() = Room.inMemoryDatabaseBuilder(
        ApplicationProvider.getApplicationContext<Context>(), PhoneCompanionDatabase::class.java
    ).allowMainThreadQueries().build()
    private fun peer(a: NoteEntity, body: String, base: String = a.baseMarkdown) = a.copy(
        markdown = body, plainText = body, contentHash = MarkdownNoteCodec.sha256(body),
        baseMarkdown = base, baseContentHash = MarkdownNoteCodec.sha256(base),
        modifiedBy = "peer", updatedAt = 300
    )

    @Test fun RVM01_resolvedDifferentBaseReplayDoesNotReopen() = runBlocking {
        val db = database()
        try {
            val dao = db.noteDao(); val repo = NoteRepository(dao, "phone") { 1000 }
            val a = repo.save("n", "T", "a"); repo.save("n", "T", "b")
            val remote = peer(a, "c", "z")
            repo.applyRemote(remote, "peer")
            repo.resolveConflict(dao.conflictsFor("n").single(), "resolved")
            repo.applyRemote(remote, "peer")
            assertTrue("RVM-01: identical remote reopened a resolved incident", dao.conflictsFor("n").all { it.resolvedAt > 0 })
        } finally { db.close() }
    }

    @Test fun RVM02_newDeleteIsNotAnOldBodyReplay() = runBlocking {
        val db = database()
        try {
            val dao = db.noteDao(); val repo = NoteRepository(dao, "phone") { 1000 }
            val a = repo.save("n", "T", "a"); repo.save("n", "T", "b")
            val remote = peer(a, "c")
            repo.applyRemote(remote, "peer")
            repo.resolveConflict(dao.conflictsFor("n").single(), "c")
            repo.applyRemote(remote.copy(deleted = true, deletedAt = 5000, updatedAt = 5000), "peer")
            assertTrue("RVM-02: peer deleted the chosen body; delete was silently ignored",
                dao.note("n")!!.deleted || dao.conflictsFor("n").any { it.resolvedAt == 0L })
        } finally { db.close() }
    }

    @Test fun RVM03_capturedResolutionCannotEraseLaterLocalEdit() = runBlocking {
        val db = database()
        try {
            val dao = db.noteDao(); val repo = NoteRepository(dao, "phone") { 1000 }
            val a = repo.save("n", "T", "a"); repo.save("n", "T", "b")
            repo.applyRemote(peer(a, "c"), "peer")
            val captured = dao.conflictsFor("n").single()
            repo.save("n", "T", "new unsent edit")
            val failure = runCatching { repo.resolveConflict(captured, captured.localMarkdown) }.exceptionOrNull()
            assertEquals("RVM-03: stale conflict dialog overwrote a newer local save", "new unsent edit", dao.note("n")!!.markdown)
            assertEquals("notes_stale", failure?.message)
        } finally { db.close() }
    }

    @Test fun RVM04_unchangedLiveSnapshotCannotResurrectTombstone() = runBlocking {
        val db = database()
        try {
            val dao = db.noteDao(); val repo = NoteRepository(dao, "a-device") { 100 }
            val a = repo.save("n", "T", "a"); val dead = repo.delete("n")
            repo.applyRemote(a.copy(updatedAt = dead.updatedAt + 1, modifiedBy = "z-compose", pinned = true), "z-compose")
            assertTrue("RVM-04: metadata-only live peer resurrected an unchanged deleted body", dao.note("n")!!.deleted)
        } finally { db.close() }
    }
    @Test fun RVM03_capturedNoteRejectsAnABAReturnToTheSameBody() = runBlocking {
        val db = database()
        try {
            val dao=db.noteDao();val repo=NoteRepository(dao,"phone"){1000}
            val a=repo.save("n","T","a");repo.save("n","T","b")
            repo.applyRemote(peer(a,"c"),"peer")
            val conflict=dao.conflictsFor("n").single();val captured=dao.note("n")!!
            repo.save("n","T","later");val latest=repo.save("n","T","b")
            val failure=runCatching { repo.resolveConflict(conflict,"c",captured) }.exceptionOrNull()
            assertEquals("notes_stale",failure?.message);assertEquals(latest,dao.note("n"))
            assertEquals(0L,dao.conflictsFor("n").single().resolvedAt)
        } finally { db.close() }
    }
    @Test fun RVM08_bothCycleVersionsRemainRecoverable() = runBlocking {
        val db=database()
        try {
            val dao=db.noteDao();val repo=NoteRepository(dao,"phone"){100}
            repo.save("n","T","a");val b=repo.save("n","T","b")
            repo.applyRemote(peer(b,"a","b"),"peer")
            repo.applyRemote(b,"phone")
            val bodies=dao.conflictsFor("n").flatMap { listOf(it.localMarkdown,it.remoteMarkdown) }
            assertTrue(bodies.containsAll(listOf("a","b")));assertEquals("b",dao.note("n")!!.markdown) // superseded: "a"; r3 retains current cycle branch.
        } finally { db.close() }
    }

    @Test fun RVM04_sameWriterRestoreAndForeignMetadataConvergeInEitherOrder() = runBlocking {
        val db=database()
        try {
            val dao=db.noteDao();val repo=NoteRepository(dao,"phone"){100}
            val a=repo.save("n","T","a")
            for(source in listOf("peer","other","")) for(reverse in listOf(false,true)) {
                val dead=a.copy(deleted=true,deletedAt=101,updatedAt=101,modifiedBy="peer")
                val live=a.copy(updatedAt=102,modifiedBy=source,pinned=true)
                dao.upsertNotes(listOf(if(reverse)live else dead))
                repo.applyRemote(if(reverse)dead else live,if(reverse)"peer" else source)
                // superseded: source!="peer"; deletion state never follows writer/clock heuristics.
                assertEquals(!reverse,dao.note("n")!!.deleted)
                assertTrue(dao.conflictsFor("n").any { it.resolvedAt == 0L })
            }
        } finally { db.close() }
    }

}

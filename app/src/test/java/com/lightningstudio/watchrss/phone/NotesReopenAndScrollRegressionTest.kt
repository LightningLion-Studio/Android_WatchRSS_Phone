package com.lightningstudio.watchrss.phone

import com.lightningstudio.watchrss.phone.data.note.MarkdownNoteCodec
import com.lightningstudio.watchrss.phone.data.note.NoteEntity
import com.lightningstudio.watchrss.phone.data.note.NoteRepository
import com.lightningstudio.watchrss.phone.data.note.NoteRepositoryTest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NotesReopenAndScrollRegressionTest {

    @Test
    fun `resolveEditorNote preserves selected markdown when observeNotes preview has empty markdown`() {
        val fullMarkdown = "# 长笔记\n\n第一段正文\n\n第二段正文"
        val selected = NoteEntity(
            noteId = "note-1",
            folderId = "folder-old",
            title = "长笔记",
            markdown = fullMarkdown,
            plainText = MarkdownNoteCodec.toPlainText(fullMarkdown),
            contentHash = MarkdownNoteCodec.sha256(fullMarkdown),
            baseContentHash = MarkdownNoteCodec.sha256(fullMarkdown),
            baseMarkdown = fullMarkdown,
            pinned = false,
            createdAt = 100L,
            updatedAt = 200L,
            modifiedBy = "phone",
            deleted = false,
            deletedAt = 0L
        )
        // Mirrors NoteDao.observeNotes() projection: '' AS markdown, '' AS baseMarkdown
        val listPreview = selected.copy(
            folderId = "folder-new",
            pinned = true,
            markdown = "",
            baseMarkdown = ""
        )

        val resolved = resolveEditorNote(selected, listOf(listPreview))

        assertEquals(fullMarkdown, resolved?.markdown)
        assertEquals(fullMarkdown, resolved?.baseMarkdown)
        assertEquals("folder-new", resolved?.folderId)
        assertEquals(true, resolved?.pinned)
    }

    @Test
    fun `resolveEditorNote returns null for new note and falls back when preview is absent`() {
        assertNull(resolveEditorNote(null, emptyList()))

        val full = NoteEntity(
            noteId = "note-2",
            folderId = null,
            title = "独立笔记",
            markdown = "正文内容",
            plainText = "正文内容",
            contentHash = MarkdownNoteCodec.sha256("正文内容"),
            baseContentHash = MarkdownNoteCodec.sha256("正文内容"),
            baseMarkdown = "正文内容",
            pinned = false,
            createdAt = 1L,
            updatedAt = 2L,
            modifiedBy = "phone",
            deleted = false,
            deletedAt = 0L
        )

        assertEquals(full, resolveEditorNote(full, emptyList()))
    }

    @Test
    fun `resolveNoteEditorMarkdown hydrates full body when given observeNotes projection stub`() = runBlocking {
        val dao = NoteRepositoryTest.FakeNoteDao()
        val repository = NoteRepository(dao, deviceId = "phone", now = { 1000L })
        val fullBody = (1..40).joinToString("\n") { "第 $it 行内容" }
        val saved = repository.save(title = "长文本", markdown = fullBody)
        val previewStub = saved.copy(markdown = "", baseMarkdown = "")

        val resolved = resolveNoteEditorMarkdown(previewStub, repository)

        assertEquals(fullBody, resolved)
    }

    @Test
    fun `resolveNoteEditorMarkdown refuses to mount unhydrated stub when repository still lacks body`() = runBlocking {
        val dao = NoteRepositoryTest.FakeNoteDao()
        val repository = NoteRepository(dao, deviceId = "phone", now = { 1000L })
        val unhydrated = NoteEntity(
            noteId = "pending-note",
            folderId = null,
            title = "未下载正文",
            markdown = "",
            plainText = "摘要",
            contentHash = MarkdownNoteCodec.sha256("远端完整正文"),
            baseContentHash = "",
            baseMarkdown = "",
            pinned = false,
            createdAt = 1L,
            updatedAt = 2L,
            modifiedBy = "watch",
            deleted = false,
            deletedAt = 0L
        )
        dao.notes[unhydrated.noteId] = unhydrated

        assertNull(resolveNoteEditorMarkdown(unhydrated, repository))
    }

    @Test
    fun `resolveNoteEditorMarkdown allows genuinely empty body note`() = runBlocking {
        val dao = NoteRepositoryTest.FakeNoteDao()
        val repository = NoteRepository(dao, deviceId = "phone", now = { 1000L })
        val saved = repository.save(title = "仅标题笔记", markdown = "")

        val resolved = resolveNoteEditorMarkdown(saved, repository)

        assertEquals("", resolved)
    }

    @Test
    fun `computeCursorScrollTarget scrolls down when cursor moves past bottom of viewport`() {
        val target = computeCursorScrollTarget(
            cursorTopPx = 1800f,
            cursorBottomPx = 1840f,
            currentScrollPx = 0,
            viewportHeightPx = 600,
            maxScrollPx = 2000,
            verticalPaddingPx = 48f
        )

        assertEquals(1288, target)
    }

    @Test
    fun `computeCursorScrollTarget scrolls up when cursor moves above top of viewport`() {
        val target = computeCursorScrollTarget(
            cursorTopPx = 200f,
            cursorBottomPx = 240f,
            currentScrollPx = 1000,
            viewportHeightPx = 600,
            maxScrollPx = 2000,
            verticalPaddingPx = 48f
        )

        assertEquals(152, target)
    }

    @Test
    fun `computeCursorScrollTarget returns null when cursor is already visible or clamped at edge`() {
        assertNull(
            computeCursorScrollTarget(
                cursorTopPx = 300f,
                cursorBottomPx = 340f,
                currentScrollPx = 100,
                viewportHeightPx = 600,
                maxScrollPx = 2000,
                verticalPaddingPx = 48f
            )
        )
        assertNull(
            computeCursorScrollTarget(
                cursorTopPx = 10f,
                cursorBottomPx = 40f,
                currentScrollPx = 0,
                viewportHeightPx = 600,
                maxScrollPx = 2000,
                verticalPaddingPx = 48f
            )
        )
        assertNull(
            computeCursorScrollTarget(
                cursorTopPx = 2540f,
                cursorBottomPx = 2590f,
                currentScrollPx = 2000,
                viewportHeightPx = 600,
                maxScrollPx = 2000,
                verticalPaddingPx = 48f
            )
        )
        assertNull(
            computeCursorScrollTarget(
                cursorTopPx = 100f,
                cursorBottomPx = 140f,
                currentScrollPx = 0,
                viewportHeightPx = 600,
                maxScrollPx = 0,
                verticalPaddingPx = 48f
            )
        )
    }
}

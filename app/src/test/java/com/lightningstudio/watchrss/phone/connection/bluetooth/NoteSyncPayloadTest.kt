package com.lightningstudio.watchrss.phone.connection.bluetooth

import com.lightningstudio.watchrss.phone.data.note.MarkdownNoteCodec
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class NoteSyncPayloadTest {
    @Test
    fun decodedWatchNote_rebuildsPlainTextForPhoneListAndSearch() {
        val markdown = "# 标题\n\n**正文**"
        val response = JSONObject().apply {
            put("action", NoteSyncPayload.ACTION_SYNC_NOTES)
            put("notes", JSONArray().put(JSONObject().apply {
                put("noteId", "note-1")
                put("folderId", JSONObject.NULL)
                put("title", "标题")
                put("markdown", markdown)
                put("contentHash", "hash")
                put("baseContentHash", "hash")
                put("baseMarkdown", markdown)
                put("pinned", false)
                put("createdAt", 1L)
                put("updatedAt", 2L)
                put("modifiedBy", "watch")
                put("deleted", false)
                put("deletedAt", 0L)
            }))
        }

        val decoded = NoteSyncPayload.decodeNotes(response).single()

        assertEquals(MarkdownNoteCodec.toPlainText(markdown), decoded.plainText)
    }

    @Test fun droppedApplyReplyReplaysReceiptWithoutResendingLongNote() = kotlinx.coroutines.runBlocking {
        val scope = java.nio.file.Files.createTempDirectory("note-parts").toFile()
        try {
            val markdown = "手表🙂".repeat(140_000)
            val ancestor = "原稿🙂".repeat(100_000)
            val note = com.lightningstudio.watchrss.phone.data.note.NoteEntity(
                "large",null,"标题",markdown,markdown,MarkdownNoteCodec.sha256(markdown),
                MarkdownNoteCodec.sha256(ancestor),ancestor,false,1,2,"phone"
            )
            val bytes = NoteSyncPayload.encodeNote(note).toString().toByteArray()
            org.junit.Assert.assertTrue(bytes.size>2*1024*1024)
            val chunks = (bytes.size + NotePartsSync.CHUNK_BYTES-1) / NotePartsSync.CHUNK_BYTES
            val upload = java.io.ByteArrayOutputStream()
            var committed = false
            var puts = 0
            var queries = 0
            fun peer() = NotePartsSync("phone","watch",scope) { frame ->
                val phase = frame.getString("phase")
                val response = JSONObject().put("success",true).put("phase",phase)
                    .put("action","syncNotes").put("deviceId","watch")
                for (key in listOf("noteId","sha256","totalBytes")) if (frame.has(key)) response.put(key,frame.get(key))
                when (phase) {
                    "notePage" -> response.put("noteManifest",if(committed)NoteSyncPayload.summaries(listOf(note)) else JSONArray())
                        .put("more",false).put("nextAfter",if(committed)note.noteId else "")
                    "noteStatus" -> {
                        queries++
                        response.put("nextIndex",if(committed) chunks else puts).put("committed",committed).put("applied",if(committed)1 else 0)
                    }
                    "notePut" -> {
                        org.junit.Assert.assertTrue(frame.toString().toByteArray().size<512*1024)
                        assertEquals(puts,frame.getInt("chunkIndex"))
                        upload.write(java.util.Base64.getDecoder().decode(frame.getString("data")))
                        response.put("nextIndex",++puts)
                    }
                    "noteApply" -> {
                        org.junit.Assert.assertArrayEquals(bytes,upload.toByteArray())
                        committed = true
                        throw java.io.EOFException("lost apply reply")
                    }
                    else -> error("Unexpected phase $phase")
                }
            }
            val failure=runCatching { peer().sync({listOf(note)},{ note }) { error("unexpected download") } }.exceptionOrNull()
            org.junit.Assert.assertTrue(failure is java.io.EOFException)
            assertEquals(1 to 1,peer().sync({listOf(note)},{ note }) { error("unexpected download") })
            assertEquals(2,queries)
            assertEquals(chunks,puts)
        } finally { scope.deleteRecursively() }
        Unit
    }

    @Test fun droppedDownloadReceiptReplaysAfterPhoneApplicationWithoutReReadingParts() = kotlinx.coroutines.runBlocking {
        val scope = java.nio.file.Files.createTempDirectory("note-receive").toFile()
        try {
            val note = com.lightningstudio.watchrss.phone.data.note.NoteEntity("watch-note",null,"标题",
                "正文", "正文","hash","ancestor","原稿",false,1,2,"watch")
            val data = NoteSyncPayload.encodeNote(note).toString().toByteArray()
            val hash = com.lightningstudio.watchrss.phone.cloud.CloudSnapshotCodec.sha256(data)
            var local: com.lightningstudio.watchrss.phone.data.note.NoteEntity? = null
            var chunks = 0
            var receipts = 0
            fun peer() = NotePartsSync("phone","watch",scope) { request ->
                val phase = request.getString("phase")
                val response = JSONObject().put("success",true).put("phase",phase).put("action","syncNotes").put("deviceId","watch")
                    .put("noteId",note.noteId).put("sha256",hash).put("totalBytes",data.size)
                when (phase) {
                    "notePage" -> response.put("noteManifest",NoteSyncPayload.summaries(listOf(note)))
                        .put("more",false).put("nextAfter",note.noteId)
                    "noteInfo" -> response.put("chunkBytes",NotePartsSync.CHUNK_BYTES)
                    "notePull" -> {
                        chunks++
                        response.put("chunkIndex",0).put("chunkSha256",hash)
                            .put("data",java.util.Base64.getEncoder().encodeToString(data))
                    }
                    "noteReceived" -> {
                        if (++receipts==1) throw java.io.EOFException("lost receipt reply")
                        response.put("committed",true)
                    }
                    else -> error("Unexpected phase $phase")
                }
            }
            suspend fun sync() = peer().sync({ listOfNotNull(local) },{ local }) { response ->
                val incoming=NoteSyncPayload.decodeNotes(response).single()
                if(local==null)local=incoming
                else assertEquals(local,incoming)
            }
            org.junit.Assert.assertTrue(runCatching { sync() }.exceptionOrNull() is java.io.EOFException)
            assertEquals(note,local)
            assertEquals(0 to 0,sync())
            assertEquals(1,chunks)
            assertEquals(2,receipts)
        } finally { scope.deleteRecursively() }
        Unit
    }
    @Test fun lateNoteChunkIsDiscardedAfterAccountChange() = rejectLateChunk(changeOwner = true)

    @Test fun lateNoteChunkIsDiscardedAfterGenerationChange() = rejectLateChunk(changeOwner = false)

    private fun rejectLateChunk(changeOwner: Boolean) = kotlinx.coroutines.runBlocking {
        val directory = java.nio.file.Files.createTempDirectory("note-fenced").toFile()
        try {
            var owner = "before"
            var generation = com.lightningstudio.watchrss.phone.account.B2AccountFence()
            val fence = NotePartsAccountFence(owner, generation, { owner }, { generation }, { true })
            val note = com.lightningstudio.watchrss.phone.data.note.NoteEntity("watch-note", null, "title",
                "body", "body", "hash", "base-hash", "base", false, 1, 2, "watch")
            val bytes = NoteSyncPayload.encodeNote(note).toString().toByteArray()
            val hash = com.lightningstudio.watchrss.phone.cloud.CloudSnapshotCodec.sha256(bytes)
            val phases = mutableListOf<String>()
            val peer = NotePartsSync("phone", "watch", directory, fence::check) { request ->
                val phase = request.getString("phase")
                phases += phase
                val response = JSONObject().put("action", "syncNotes").put("success", true)
                    .put("phase", phase).put("deviceId", "watch").put("noteId", note.noteId)
                    .put("sha256", hash).put("totalBytes", bytes.size)
                when (phase) {
                    "notePage" -> response.put("noteManifest", NoteSyncPayload.summaries(listOf(note)))
                        .put("more", false).put("nextAfter", note.noteId)
                    "noteInfo" -> response.put("chunkBytes", NotePartsSync.CHUNK_BYTES)
                    "notePull" -> {
                        if (changeOwner) owner = "after"
                        else generation = com.lightningstudio.watchrss.phone.account.B2AccountFence()
                        response.put("chunkIndex", 0).put("chunkSha256", hash)
                            .put("data", java.util.Base64.getEncoder().encodeToString(bytes))
                    }
                    else -> error("A stale operation must not send a receipt")
                }
            }
            val failure = runCatching {
                peer.sync({ emptyList() }, { null }) { error("A stale response must not call the writer") }
            }.exceptionOrNull()
            assertEquals("AUTH_REVOKED", failure?.message)
            assertEquals(listOf("notePage", "notePage", "noteInfo", "notePull"), phases)
            org.junit.Assert.assertFalse(java.io.File(directory, "receive.pending").exists())
            org.junit.Assert.assertTrue(directory.listFiles().orEmpty().all { it.length() == 0L })
        } finally {
            directory.deleteRecursively()
        }
    }

}

package com.lightningstudio.watchrss.phone.connection.bluetooth

import com.lightningstudio.watchrss.phone.cloud.CloudSnapshotCodec
import com.lightningstudio.watchrss.phone.data.note.NoteEntity
import java.nio.file.Files
import java.util.Base64
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class NotePartsPendingTest {
    @Test fun pendingIdsAreNotOfferedOrReplacedByAWatchCopy() = runBlocking<Unit> {
        val staging = Files.createTempDirectory("note-parts").toFile()
        try {
            val note = NoteEntity("deferred", null, "title", "old", "", CloudSnapshotCodec.sha256("old".toByteArray()),
                "", "", false, 1L, 2L, "phone")
            val pages = mutableListOf<String>()
            val sync = NotePartsSync("phone", "watch", staging, pendingNoteIds = setOf(note.noteId)) { frame ->
                pages += frame.getString("phase")
                require(frame.getString("phase") == "notePage")
                JSONObject(frame.toString()).put("deviceId", "watch").put("success", true)
                    .put("nextAfter", note.noteId).put("more", false)
                    .put("noteManifest", NoteSyncPayload.summaries(listOf(note.copy(title = "remote"))))
            }
            val result = sync.sync({ listOf(note) }, { error("pending body read") }) { error("pending note replaced") }
            assertEquals(0 to 0, result)
            assertEquals(listOf("notePage", "notePage"), pages)
        } finally {
            staging.deleteRecursively()
        }
    }

    @Test fun metadataWithoutDownloadedBodyNeverCreatesAnEmptyReceipt() = runBlocking<Unit> {
        val staging = Files.createTempDirectory("note-parts").toFile()
        try {
            val sent = mutableListOf<JSONObject>()
            val sync = NotePartsSync("phone", "watch", staging) { frame ->
                val reply = JSONObject(frame.toString()).put("deviceId", "watch").put("success", true)
                when (frame.getString("phase")) {
                    "notePage" -> reply.put("nextAfter", "").put("more", false).put("noteManifest", JSONArray())
                    "noteStatus" -> reply.put("nextIndex", 0)
                    "notePut" -> {
                        val data = Base64.getDecoder().decode(frame.getString("data"))
                        sent += JSONObject(String(data, Charsets.UTF_8))
                        reply.put("nextIndex", 1)
                    }
                    "noteApply" -> reply.put("committed", true).put("nextIndex", 1).put("applied", 1)
                    else -> error("unexpected note request")
                }
            }
            val body = "分片缺正文时，不能确认这个版本"
            val header = NoteEntity("pending", null, "title", "", "", CloudSnapshotCodec.sha256(body.toByteArray()),
                "", "", false, 1L, 2L, "phone")
            val blank = header.copy(noteId = "blank", contentHash = CloudSnapshotCodec.sha256(byteArrayOf()))
            val first = sync.sync({ listOf(header, blank) }, { if (it == "blank") blank else header }, { fail() })
            assertEquals(listOf("blank"), sent.map { it.getString("noteId") })
            assertEquals(1 to 1, first)
            assertEquals("", sent.single().getString("markdown"))
            assertFalse(staging.resolve("upload.pending").exists())
            sent.clear()
            val second = sync.sync({ listOf(header) }, { header.copy(markdown = body) }, { fail() })
            assertEquals(1 to 1, second)
            assertEquals(body, sent.single().getString("markdown"))
        } finally {
            staging.deleteRecursively()
        }
    }
}

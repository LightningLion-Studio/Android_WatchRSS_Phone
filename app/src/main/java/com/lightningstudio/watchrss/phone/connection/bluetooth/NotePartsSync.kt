package com.lightningstudio.watchrss.phone.connection.bluetooth

import com.lightningstudio.watchrss.phone.account.B2AccountFence
import com.lightningstudio.watchrss.phone.connection.bluetooth.b2.B2Exception
import com.lightningstudio.watchrss.phone.cloud.CloudSnapshotCodec
import com.lightningstudio.watchrss.phone.data.note.NoteEntity
import kotlinx.coroutines.currentCoroutineContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.Base64

internal class NotePartsAccountFence(
    val owner: String?,
    private val generation: B2AccountFence?,
    private val currentOwner: () -> String?,
    private val currentGeneration: () -> B2AccountFence?,
    private val canSyncAccount: () -> Boolean
) {
    fun check() {
        if (owner == null || generation == null || currentOwner() != owner ||
            currentGeneration() !== generation || !canSyncAccount()) throw B2Exception("AUTH_REVOKED")
        generation.check()
    }

    // The app supplies a generation even with binary transfers switched off.
    // Older standalone clients must at least keep the same authorized owner.
    fun checkOrdinary() {
        if (generation != null) return check()
        if (currentGeneration() != null || currentOwner()?.takeIf { it.isNotBlank() } != owner ||
            !canSyncAccount()) throw B2Exception("AUTH_REVOKED")
    }

    fun admitCommit(validate: () -> Unit) {
        if (generation == null) {
            checkOrdinary()
            validate()
        } else generation.commitFence.admitCommit {
            check()
            validate()
        }
    }
}

/** Exchanges one immutable note at a time. A receiver can reuse its staged
 * prefix after reconnecting, even if the sender did not receive the last ACK. */
internal class NotePartsSync(
    private val deviceId: String,
    private val peerId: String,
    private val staging: File,
    private val check: () -> Unit = {},
    private val pendingNoteIds: Set<String> = emptySet(),
    private val exchange: suspend (JSONObject) -> JSONObject
) {
    private data class ObjectVersion(val noteId: String, val hash: String, val size: Int) {
        init {
            require(noteId.isNotEmpty() && noteId.length <= 4096)
            require(hash.matches(Regex("[a-f0-9]{64}")) && size in 1..MAX_OBJECT_BYTES)
        }
        val count: Int get() = (size + CHUNK_BYTES - 1) / CHUNK_BYTES
        fun chunkSize(index: Int): Int = minOf(CHUNK_BYTES, size - index * CHUNK_BYTES)
        fun put(target: JSONObject): JSONObject =
            target.put("noteId", noteId).put("sha256", hash).put("totalBytes", size)

        fun requireMatch(response: JSONObject) {
            require(response.getString("noteId") == noteId && response.getString("sha256") == hash &&
                response.getLong("totalBytes") == size.toLong())
        }
    }

    private fun request(phase: String) = JSONObject().put("action", NoteSyncPayload.ACTION_SYNC_NOTES)
        .put("phase", phase).put("version", NoteSyncPayload.PROTOCOL_VERSION)
        .put("deviceId", deviceId).put(FEATURE, true)

    private suspend fun send(request: JSONObject): JSONObject {
        check()
        return exchange(request).also {
            check()
            require(it.optBoolean("success")) { it.optString("message", "手表备忘录同步失败") }
            require(it.optString("action") == NoteSyncPayload.ACTION_SYNC_NOTES &&
                it.optString("phase") == request.getString("phase") && it.optString("deviceId") == peerId)
        }
    }

    private suspend fun pages(consume: suspend (JSONArray) -> Unit) {
        var after = ""
        while (true) {
            val response = send(request("notePage").put("after", after))
            val rows = response.getJSONArray("noteManifest")
            require(rows.length() <= 128)
            val next = response.getString("nextAfter")
            require(if (rows.length() > 0) next == rows.getJSONObject(rows.length() - 1).getString("noteId") &&
                next != after else next == after)
            consume(rows)
            if (!response.getBoolean("more")) return
            require(rows.length() > 0)
            after = next
        }
    }

    suspend fun sync(local: suspend () -> List<NoteEntity>, read: suspend (String) -> NoteEntity?, receive: suspend (JSONObject) -> Unit): Pair<Int, Int> {
        check()
        staging.mkdirs()
        if (receivePending.isFile) {
            require(receivePending.length() in 1..32768)
            val row = JSONObject(receivePending.readText())
            // Keep the staged body and its receipt until the local version can be compared.
            check(row.getString("noteId") !in pendingNoteIds) { "笔记正文正在下载，请稍后重新同步" }
            applyDownload(ObjectVersion(row.getString("noteId"),row.getString("sha256"),row.getInt("totalBytes")),receive)
        }
        // Metadata queries intentionally omit Markdown, even for complete notes.
        val deferred = pendingNoteIds.toMutableSet()
        val byId = local().filterNot { it.noteId in deferred }.associateBy { it.noteId }
        val changed = byId.toMutableMap()
        pages { rows ->
            for (i in 0 until rows.length()) {
                val row = rows.getJSONObject(i)
                val note = byId[row.getString("noteId")] ?: continue
                if (NoteSyncPayload.differingNotes(listOf(note), JSONArray().put(row)).isEmpty()) {
                    changed.remove(note.noteId)
                }
            }
        }

        val pendingFile = File(staging, "upload.pending")
        if (pendingFile.isFile && pendingFile.length() in 1..16384) {
            val pending = runCatching { JSONObject(pendingFile.readText()) }.getOrNull()
            val note = pending?.optString("noteId")?.let(byId::get)
            if (note != null && NoteSyncPayload.stateHash(note) == pending?.optString("stateHash")) changed[note.noteId] = note
        }
        var sent = 0
        var applied = 0
        for (summary in changed.values) {
            val note = read(summary.noteId)
            check(note != null && NoteSyncPayload.stateHash(note) == NoteSyncPayload.stateHash(summary)) {
                "备忘录版本已变化，请重新同步"
            }
            if (NoteSyncPayload.isUnhydratedPlaceholder(note)) {
                deferred += note.noteId
                continue
            }
            savePending(pendingFile,JSONObject().put("noteId",note.noteId).put("stateHash",NoteSyncPayload.stateHash(note)))
            applied += upload(note)
            check()
            sent++
            pendingFile.delete()
        }
        pages { rows ->
            for (i in 0 until rows.length()) {
                val row = rows.getJSONObject(i)
                val id = row.getString("noteId")
                if (id in deferred) continue
                val note = byId[id]
                if (note == null || NoteSyncPayload.differingNotes(listOf(note), JSONArray().put(row)).isNotEmpty()) {
                    download(row, receive)
                }
            }
        }
        return sent to applied
    }

    suspend fun complete() {
        require(send(request("notesComplete")).getBoolean("complete"))
    }

    private suspend fun upload(note: NoteEntity): Int {
        val bytes = NoteSyncPayload.encodeNote(note).toString().toByteArray(Charsets.UTF_8)
        val obj = ObjectVersion(note.noteId, CloudSnapshotCodec.sha256(bytes), bytes.size)
        val status = send(obj.put(request("noteStatus"))).also(obj::requireMatch)
        if (status.optBoolean("committed")) return status.getInt("applied")
        val next = status.getInt("nextIndex")
        require(next in 0..obj.count)
        for (index in next until obj.count) {
            val offset = index * CHUNK_BYTES
            val data = bytes.copyOfRange(offset, offset + obj.chunkSize(index))
            val ack = send(obj.put(request("notePut")).put("chunkIndex", index)
                .put("chunkSha256", CloudSnapshotCodec.sha256(data))
                .put("data", Base64.getEncoder().encodeToString(data)))
            obj.requireMatch(ack)
            require(ack.getInt("nextIndex") == index + 1)
            currentCoroutineContext()[LibrarySyncRecovery]?.confirmedProgress("sendNoteChunk", "${obj.hash}:$index")
        }
        val receipt = send(obj.put(request("noteApply"))).also(obj::requireMatch)
        require(receipt.getBoolean("committed") && receipt.getInt("nextIndex") == obj.count)
        currentCoroutineContext()[LibrarySyncRecovery]?.confirmedProgress("applyNote", obj.hash)
        return receipt.getInt("applied")
    }

    private val receivePending = File(staging,"receive.pending")

    private fun savePending(target: File, value: JSONObject) {
        check()
        val temp = File(staging,"${target.name}.tmp")
        java.io.FileOutputStream(temp).use { out ->
            out.write(value.toString().toByteArray(Charsets.UTF_8))
            out.fd.sync()
        }
        check()
        java.nio.file.Files.move(temp.toPath(),target.toPath(),
            java.nio.file.StandardCopyOption.ATOMIC_MOVE,java.nio.file.StandardCopyOption.REPLACE_EXISTING)
    }

    private fun fileKey(id: String) = CloudSnapshotCodec.sha256(id.toByteArray(Charsets.UTF_8))
    private fun partial(obj: ObjectVersion) = File(staging,"${fileKey(obj.noteId)}-${obj.hash}-${obj.size}.part")

    private suspend fun download(row: JSONObject, receive: suspend (JSONObject) -> Unit) {
        val id = row.getString("noteId")
        val info = send(request("noteInfo").put("noteId", id).put("stateHash", row.getString("stateHash")))
        val obj = ObjectVersion(id, info.getString("sha256"), info.getInt("totalBytes"))
        require(info.getString("noteId") == id && info.getInt("chunkBytes") == CHUNK_BYTES)
        val key = fileKey(id)
        val partial = partial(obj)
        staging.listFiles()?.filter { it.name.startsWith("$key-") && it != partial }?.forEach(File::delete)
        RandomAccessFile(partial, "rw").use { output ->
            val prefix = output.length().let { if (it == obj.size.toLong()) it else it / CHUNK_BYTES * CHUNK_BYTES }
            require(prefix in 0..obj.size.toLong())
            output.setLength(prefix)
            output.seek(prefix)
            val first = if (prefix == obj.size.toLong()) obj.count else (prefix / CHUNK_BYTES).toInt()
            for (index in first until obj.count) {
                val part = send(obj.put(request("notePull")).put("chunkIndex", index))
                obj.requireMatch(part)
                require(part.getInt("chunkIndex") == index)
                val encoded = part.getString("data")
                require(encoded.length <= (CHUNK_BYTES + 2) / 3 * 4)
                val bytes = Base64.getDecoder().decode(encoded)
                require(bytes.size == obj.chunkSize(index) && CloudSnapshotCodec.sha256(bytes) == part.getString("chunkSha256"))
                check()
                output.write(bytes)
                output.fd.sync()
                currentCoroutineContext()[LibrarySyncRecovery]?.confirmedProgress("receiveNoteChunk", "${obj.hash}:$index")
            }
        }
        savePending(receivePending,obj.put(JSONObject()))
        applyDownload(obj,receive)
    }

    private suspend fun applyDownload(obj: ObjectVersion, receive: suspend (JSONObject) -> Unit) {
        val partial = partial(obj)
        if (!partial.isFile || partial.length() != obj.size.toLong()) {
            receivePending.delete()
            partial.delete()
            error("备忘录暂存已变化")
        }
        val hash = MessageDigest.getInstance("SHA-256")
        partial.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                hash.update(buffer, 0, count)
            }
        }
        if (hash.digest().joinToString("") { "%02x".format(it) } != obj.hash) {
            receivePending.delete()
            partial.delete()
            error("备忘录正文校验失败")
        }
        val body = JSONObject(partial.readText())
        require(body.getString("noteId") == obj.noteId)
        check()
        receive(JSONObject().put("success", true).put("action", NoteSyncPayload.ACTION_SYNC_NOTES)
            .put("phase", "delta").put("deviceId", peerId).put("objectHash", obj.hash).put("notes", JSONArray().put(body)))
        val receipt = send(obj.put(request("noteReceived"))).also(obj::requireMatch)
        require(receipt.getBoolean("committed") || receipt.optBoolean("offerMissing"))
        receivePending.delete()
        partial.delete()
    }

    companion object {
        const val FEATURE = "supportsNotePartsV1"
        const val CHUNK_BYTES = 256 * 1024
        const val MAX_OBJECT_BYTES = 16 * 1024 * 1024
    }
}

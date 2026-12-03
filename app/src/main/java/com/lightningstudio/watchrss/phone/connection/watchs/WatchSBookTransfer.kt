package com.lightningstudio.watchrss.phone.connection.watchs

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.RandomAccessFile

internal enum class BookSendPhase {
    WAITING, CONFIRM, SENDING, RECONNECTING, DONE, EXISTS, NO_SPACE, FAILED
}

internal data class BookSendStatus(val phase: BookSendPhase, val percent: Int = 0, val reason: String? = null) {
    val finished get() = phase in setOf(BookSendPhase.DONE, BookSendPhase.EXISTS, BookSendPhase.NO_SPACE, BookSendPhase.FAILED)
}

internal class WatchSBookTransfer(
    private val snapshot: WatchSBookSnapshot,
    private val now: () -> Long
) {
    val title get() = snapshot.title
    private val id = snapshot.offer.getString("transferId")
    private val version = snapshot.offer.getString("version")
    private val total = snapshot.offer.getInt("totalBytes")
    private val current = MutableStateFlow(BookSendStatus(BookSendPhase.WAITING))
    val status = current.asStateFlow()
    private var next = 0
    private var requested = -1
    private var accepted = false
    private var cancelled = false
    private var recorded: String? = null
    private var everAccepted = false
    private var searches = 0
    private val disconnects = ArrayDeque<Long>()

    fun connected() {
        searches = 0
        accepted = false
        requested = -1
    }

    fun disconnected() {
        if (status.value.finished) return
        val time = now()
        while (disconnects.firstOrNull()?.let { time - it >= 10_000 } == true) disconnects.removeFirst()
        disconnects.addLast(time)
        if (disconnects.size >= 3) fail("蓝牙连接中断")
        else {
            show(BookSendPhase.RECONNECTING)
        }
    }

    fun attemptFailed() {
        if (!status.value.finished && ++searches >= 3) fail("蓝牙连接失败")
    }

    fun cancel() {
        if (status.value.finished) return
        cancelled = true
        fail("已取消")
    }

    fun fail(reason: String) { show(BookSendPhase.FAILED, reason) }

    suspend fun exchange(message: JSONObject): ByteArray? {
        val type = message.getString("type")
        if (type == "bookPoll") {
            if (cancelled || status.value.finished) return if (message.has("transferId")) response("cancel", "phone_cancelled") else idle()
            if (message.has("transferId")) return idle()
            if (!everAccepted && status.value.phase != BookSendPhase.RECONNECTING) show(BookSendPhase.CONFIRM)
            return WatchSBookWire.json(snapshot.offer)
        }
        if (message.optString("transferId") != id) return if (type == "chunkReq") response("cancel", "invalid_transfer") else null
        if (type == "commit") { commit(message); return null }
        if (cancelled || status.value.finished) return if (type == "chunkReq") response("cancel", "phone_cancelled") else null
        return when (type) {
            "offerReply" -> { offerReply(message); null }
            "chunkReq" -> chunk(message.getInt("offset"))
            "chunkAck" -> { acknowledge(message); null }
            "cancel" -> { fail("手表已取消接收"); null }
            else -> null
        }
    }

    private fun offerReply(message: JSONObject) {
        when (message.getString("decision")) {
            "accept" -> {
                val resume = message.getInt("resumeFrom")
                require(resume in 0..total)
                next = resume
                accepted = true
                everAccepted = true
                show(BookSendPhase.SENDING)
            }
            "exists" -> show(BookSendPhase.EXISTS)
            "noSpace" -> show(BookSendPhase.NO_SPACE)
            "reject" -> fail(when (message.optString("reason")) {
                "shelfFull" -> "手表书架已满"
                "tooManyChapters" -> "章节过多，无法发送"
                else -> "手表拒绝接收"
            })
            "busy" -> fail("手表正在接收另一本书")
            else -> error("invalid_decision")
        }
    }

    private suspend fun chunk(offset: Int): ByteArray {
        require(accepted && offset == next && offset < total)
        val length = minOf(WatchSBookWire.CHUNK_BYTES, total - offset)
        val body = withContext(Dispatchers.IO) {
            RandomAccessFile(snapshot.body, "r").use { file ->
                file.seek(offset.toLong())
                ByteArray(length).also(file::readFully)
            }
        }
        if (cancelled || status.value.finished) return response("cancel", "phone_cancelled")
        requested = offset
        return WatchSBookWire.chunk(id, offset, body)
    }

    private fun acknowledge(message: JSONObject) {
        val offset = message.getInt("offset")
        val end = message.getInt("next")
        require(accepted && offset >= 0 && offset < total &&
            end == minOf(offset.toLong() + WatchSBookWire.CHUNK_BYTES, total.toLong()).toInt() &&
            (offset == requested || end <= next))
        next = maxOf(next, end)
        show(BookSendPhase.SENDING)
    }

    private fun commit(message: JSONObject) {
        val result = message.getString("status")
        require(message.getString("version") == version && result in setOf("ok", "hashMismatch", "ioError"))
        recorded?.let {
            require(it == result)
            return
        }
        check(everAccepted)
        when (result) {
            "ok" -> {
                require(next == total)
                show(BookSendPhase.DONE)
            }
            "hashMismatch" -> fail("手表校验失败")
            "ioError" -> fail("手表写入失败")
        }
        recorded = result
    }

    private fun show(phase: BookSendPhase, reason: String? = null) {
        val ratio = if (total == 0) (if (phase == BookSendPhase.DONE) 100 else 0) else (next.toLong() * 100 / total).toInt()
        current.value = BookSendStatus(phase, maxOf(current.value.percent, ratio), reason)
    }

    private fun idle() = WatchSBookWire.json(JSONObject().put("type", "bookIdle"))

    private fun response(type: String, reason: String? = null): ByteArray {
        val json = JSONObject().put("type", type).put("transferId", id)
        if (reason != null) json.put("reason", reason)
        return WatchSBookWire.json(json)
    }

    fun close() { snapshot.body.delete() }

}

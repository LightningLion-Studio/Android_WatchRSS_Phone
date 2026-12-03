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
    private val tocTotal = snapshot.offer.getInt("tocBytes")
    private val total = snapshot.offer.getInt("totalBytes")
    private val current = MutableStateFlow(BookSendStatus(BookSendPhase.WAITING))
    val status = current.asStateFlow()
    private var next = 0
    private var requested = -1
    private var tocNext: Int? = null
    private var tocRequested = -1
    private var accepted = false
    private var cancelled = false
    private var recorded: String? = null
    private var everAccepted = false
    private var searches = 0
    private var advertisingFailures = 0
    private val disconnects = ArrayDeque<Long>()

    fun connected() {
        searches = 0
        accepted = false
        requested = -1
        tocNext = null
        tocRequested = -1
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

    fun advertisingStarted() { advertisingFailures = 0 }

    fun advertisingFailed() {
        if (!status.value.finished && ++advertisingFailures >= 5) fail("无法开始蓝牙广播")
    }

    fun bluetoothDisabled() {
        if (!status.value.finished) fail("手机蓝牙已关闭")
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
        if (type == "commit") { prepareCommit(message)?.invoke(); return null }
        if (cancelled || status.value.finished) return if (type == "chunkReq") response("cancel", "phone_cancelled") else null
        return when (type) {
            "offerReply" -> { offerReply(message); null }
            "chunkReq" -> chunk(message.getInt("offset"), part(message))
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
                tocNext = null
                tocRequested = -1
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

    private fun part(message: JSONObject): String =
        (if (message.has("part")) message.getString("part") else "body").also { require(it == "toc" || it == "body") }

    private suspend fun chunk(offset: Int, part: String): ByteArray {
        val toc = part == "toc"
        val size = if (toc) tocTotal else total
        require(accepted && offset in 0 until size && (if (toc) tocNext?.let { it == offset } ?: true else offset == next))
        val length = WatchSBookWire.chunkLength(size, offset)
        val body = withContext(Dispatchers.IO) {
            RandomAccessFile(if (toc) snapshot.toc else snapshot.body, "r").use { file ->
                file.seek(offset.toLong())
                ByteArray(length).also(file::readFully)
            }
        }
        if (cancelled || status.value.finished) return response("cancel", "phone_cancelled")
        if (toc) {
            tocNext = offset
            tocRequested = offset
        } else requested = offset
        show(BookSendPhase.SENDING)
        return WatchSBookWire.chunk(id, offset, body, part)
    }

    private fun acknowledge(message: JSONObject) {
        val toc = part(message) == "toc"
        val size = if (toc) tocTotal else total
        val cursor = if (toc) requireNotNull(tocNext) else next
        val lastRequest = if (toc) tocRequested else requested
        val offset = message.getInt("offset")
        val end = message.getInt("next")
        require(accepted && offset in 0 until size &&
            end == offset + WatchSBookWire.chunkLength(size, offset) &&
            (offset == lastRequest || end <= cursor))
        if (toc) tocNext = maxOf(cursor, end) else next = maxOf(cursor, end)
        show(BookSendPhase.SENDING)
    }

    fun prepareTerminal(message: JSONObject): (() -> Unit)? {
        if (message.optString("transferId") != id || cancelled) return null
        return when (message.optString("type")) {
            "commit" -> prepareCommit(message)
            "offerReply" -> if (message.optString("decision") == "accept" || status.value.finished) null
                else ({ offerReply(message) })
            "cancel" -> if (status.value.finished) null else ({ fail("手表已取消接收") })
            else -> null
        }
    }

    private fun prepareCommit(message: JSONObject): (() -> Unit)? {
        if (message.optString("transferId") != id || cancelled) return null
        val result = message.getString("status")
        require(message.getString("version") == version && result in setOf("ok", "hashMismatch", "ioError"))
        recorded?.let {
            require(it == result)
            return null
        }
        return {
            if (!cancelled) {
                recorded = result
                when (result) {
                    "ok" -> {
                        next = total
                        show(BookSendPhase.DONE)
                    }
                    "hashMismatch" -> fail("手表校验失败")
                    "ioError" -> fail("手表写入失败")
                }
            }
        }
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

    fun close() { snapshot.close() }

}

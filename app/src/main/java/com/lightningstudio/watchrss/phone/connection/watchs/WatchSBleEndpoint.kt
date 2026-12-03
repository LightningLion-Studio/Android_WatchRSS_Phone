package com.lightningstudio.watchrss.phone.connection.watchs

import org.json.JSONArray
import org.json.JSONObject

internal class WatchSBleEndpoint(
    private val bindings: WatchSBleBindings,
    private val transfer: () -> WatchSBookTransfer?,
    private val alive: () -> Boolean,
    private val phoneName: String = android.os.Build.MODEL.orEmpty().ifBlank { "手机" }
) : AutoCloseable {
    data class Reply(
        val bytes: ByteArray?, val nextMtu: Int? = null, val disconnect: Boolean = false,
        val pending: WatchSBleBindings.Request? = null, val establishes: Boolean = false
    )

    private var id: String? = null
    private var pending: WatchSBleBindings.Request? = null
    private var active: WatchSBookTransfer? = transfer()
    private var helloComplete = false
    private var rejected = false

    fun canSend(): Boolean = alive() && (rejected || pending != null || bindings.ui.value.watch?.id == id)
    fun pendingRemaining(request: WatchSBleBindings.Request) = bindings.remaining(request)

    fun prepareTerminal(bytes: ByteArray): (() -> Unit)? {
        if (!helloComplete || rejected || pending != null || !canSend()) return null
        val message = WatchSBookWire.parse(bytes)
        return transfer()?.prepareTerminal(message)
    }

    suspend fun exchange(requestId: Long, attMtu: Int, bytes: ByteArray): Reply {
        val message = WatchSBookWire.parse(bytes)
        if (id == null) {
            check(requestId == 1L && alive())
            return hello(message, attMtu)
        }
        check(canSend() && !rejected && pending == null)
        val type = message.optString("type", message.optString("op"))
        if (type == "error") return Reply(null)
        if (type !in COMMANDS) return json(JSONObject().put("type", "error").put("code", "unsupported"))
        if (type == "forget") {
            rejected = true
            bindings.unbind()
            return json(JSONObject().put("op", "forgotten"), disconnect = true)
        }
        val selected = transfer()
        if (selected == null) return if (type == "bookPoll") json(JSONObject().put("type", "bookIdle")) else Reply(null)
        if (active !== selected) {
            active = selected
            if (helloComplete) selected.connected()
        }
        return Reply(selected.exchange(message))
    }

    private fun hello(message: JSONObject, attMtu: Int): Reply {
        check(message.getString("op") == "hello" && message.getInt("version") == 3)
        val watchId = message.getString("watchId").also { check(it.matches(Regex("[a-f0-9]{32}"))) }
        val name = message.getString("watchName").also { check(it.isNotBlank() && it.length <= 128) }
        val requested = message.getInt("mtu")
        check(requested in 23..517 && attMtu >= 23)
        val mtu = minOf(attMtu, requested, WatchSBleFrames.MAX_MTU)
        val features = message.optJSONArray("features") ?: JSONArray()
        val compatible = (0 until features.length()).any { features.optString(it) == WatchSBookWire.FEATURE }
        id = watchId
        val mode = when {
            !compatible -> "rejected"
            bindings.ui.value.watch?.id == watchId -> "sync"
            else -> {
                pending = bindings.hello(watchId, name)
                if (pending != null) "pending" else "rejected"
            }
        }
        rejected = mode == "rejected"
        val response = JSONObject().put("op", "hello").put("version", 3).put("mode", mode)
            .put("mtu", mtu).put("features", JSONArray().put(WatchSBookWire.FEATURE))
            .put("phoneName", phoneName)
        return Reply(WatchSBookWire.json(response), mtu, rejected, pending, mode == "sync")
    }

    fun completePending(request: WatchSBleBindings.Request, allowed: Boolean?): Reply {
        check(pending === request && alive())
        if (allowed == null) bindings.decide(request, false)
        pending = null
        rejected = allowed != true
        return json(JSONObject().put("op", if (rejected) "rejected" else "ready"), disconnect = rejected)
            .copy(establishes = !rejected)
    }

    fun delivered(reply: Reply) {
        if (!helloComplete && reply.establishes) {
            helloComplete = true
            active?.connected()
        }
    }

    override fun close() {
        pending?.let { bindings.decide(it, false) }
        active?.let { if (helloComplete) it.disconnected() else it.attemptFailed() }
        pending = null
        active = null
    }

    private fun json(value: JSONObject, disconnect: Boolean = false) = Reply(WatchSBookWire.json(value), disconnect = disconnect)

    private companion object {
        val COMMANDS = setOf("forget", "bookPoll", "offerReply", "chunkReq", "chunkAck", "commit", "cancel")
    }
}

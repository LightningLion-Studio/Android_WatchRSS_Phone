package com.lightningstudio.watchrss.phone.connection.watchs

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

/** Local binding. The prefs format retains the active watch from the v3 build. */
internal class WatchSBleBindings(
    private val now: () -> Long,
    private val read: () -> JSONObject,
    private val write: (JSONObject) -> Unit
) {
    data class Watch(val id: String, val name: String)
    class Request(val watch: Watch, val expiresAt: Long) {
        val name get() = watch.name
        val decision = CompletableDeferred<Boolean>()
    }
    data class Status(val watch: Watch? = null, val waiting: Boolean = false, val request: Request? = null) {
        val boundName get() = watch?.name
    }
    private var window: Long? = null
    private var request: Request? = null
    private var watch = read().optJSONObject("active")?.let {
        Watch(it.getString("watchId"), it.getString("name"))
    }
    private val status = MutableStateFlow(Status(watch))
    val ui = status.asStateFlow()

    fun begin() {
        check(watch == null && request == null)
        window = now() + WINDOW_MS
        update()
    }

    fun expire() {
        if (window?.let { now() >= it } == true) {
            window = null
            update()
        }
        request?.takeIf { remaining(it) == 0L }?.let { decide(it, false) }
    }

    fun hello(id: String, name: String): Request? {
        expire()
        if (watch != null || window == null || request != null) return null
        return Request(Watch(id, name), now() + WINDOW_MS).also { request = it; update() }
    }

    fun decide(candidate: Request, allow: Boolean) {
        if (request !== candidate) return
        try {
            if (allow && remaining(candidate) > 0) {
                val next = candidate.watch
                write(JSONObject().put("active", JSONObject().put("watchId", next.id).put("name", next.name)))
                watch = next
            }
        } finally {
            window = null
            request = null
            candidate.decision.complete(watch == candidate.watch)
            update()
        }
    }

    fun disconnected(candidate: Request) {
        if (request !== candidate) return
        request = null
        candidate.decision.complete(false)
        if (window?.let { now() >= it } == true) window = null
        update()
    }

    fun remaining(candidate: Request) = (candidate.expiresAt - now()).coerceAtLeast(0)

    fun cancel() {
        window = null
        request?.decision?.complete(false)
        request = null
        update()
    }

    fun unbind() {
        write(JSONObject())
        watch = null
        cancel()
    }

    private fun update() {
        status.value = Status(watch, window != null && request == null, request)
    }

    companion object {
        private const val WINDOW_MS = 120_000L
        fun android(context: Context): WatchSBleBindings {
            val prefs = context.getSharedPreferences("watchrss-watchs-bindings", Context.MODE_PRIVATE)
            return WatchSBleBindings(SystemClock::elapsedRealtime,
                { JSONObject(prefs.getString("bindings", "{}") ?: "{}") },
                { check(prefs.edit().putString("bindings", it.toString()).commit()) })
        }
    }
}

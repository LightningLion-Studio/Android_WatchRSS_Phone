package com.lightningstudio.watchrss.phone.connection.bili

import org.json.JSONObject

internal data class BiliBaseStationRequest(
    val id: Int,
    val method: String,
    val cookieHeader: String,
    val params: JSONObject
) {
    companion object {
        fun decode(bytes: ByteArray): BiliBaseStationRequest {
            val root = JSONObject(bytes.toString(Charsets.UTF_8))
            return BiliBaseStationRequest(
                id = root.getInt("id"),
                method = root.getString("method"),
                cookieHeader = root.optString("cookie"),
                params = root.optJSONObject("params") ?: JSONObject()
            )
        }
    }
}

internal fun successResponse(id: Int, data: JSONObject): ByteArray = JSONObject()
    .put("id", id)
    .put("ok", true)
    .put("data", data)
    .toString()
    .toByteArray(Charsets.UTF_8)

internal class WatchRssAccountRequired : IllegalStateException("请先登录腕上 RSS")

internal fun handleWatchBiliAuth(
    method: String,
    hasUsableSession: Boolean,
    showAccountLogin: () -> Unit,
    onCredentials: (Long) -> Unit = {},
    openBiliLogin: () -> String
): JSONObject {
    if (!hasUsableSession) {
        WatchBiliLoginSession.clear()
        if (method == "auth.open") showAccountLogin()
        throw WatchRssAccountRequired()
    }
    return when (method) {
        "auth.open" -> JSONObject().put("status", openBiliLogin())
        "auth.poll" -> WatchBiliLoginSession.watchResponse(onCredentials)
        else -> error("未知登录请求")
    }
}

internal fun failureResponse(id: Int, error: Throwable): ByteArray = JSONObject()
    .put("id", id)
    .put("ok", false)
    .put("error", error.message ?: error.javaClass.simpleName)
    .apply { if (error is WatchRssAccountRequired) put("errorCode", "accountRequired") }
    .toString()
    .toByteArray(Charsets.UTF_8)

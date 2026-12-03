package com.lightningstudio.watchrss.phone.connection.watchs

import org.json.JSONObject
import java.security.MessageDigest

internal object WatchSBookWire {
    const val CHUNK_BYTES = 8192
    const val MAX_JSON_BYTES = 16 * 1024
    const val FEATURE = "bookXfer1"

    fun json(value: JSONObject): ByteArray = value.toString().toByteArray(Charsets.UTF_8).also {
        require(it.size in 1..MAX_JSON_BYTES)
    }

    fun parse(bytes: ByteArray): JSONObject {
        require(bytes.size in 1..MAX_JSON_BYTES)
        return JSONObject(Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString())
    }

    fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }
    fun sha(bytes: ByteArray) = hex(MessageDigest.getInstance("SHA-256").digest(bytes))

    // Compact JSON header, LF, and the raw bytes. No base64 conversion of book text.
    fun chunk(id: String, offset: Int, bytes: ByteArray): ByteArray {
        require(bytes.size in 1..CHUNK_BYTES)
        val header = "{\"type\":\"chunk\",\"transferId\":${JSONObject.quote(id)}," +
            "\"offset\":$offset,\"bytes\":${bytes.size},\"sha256\":\"${sha(bytes)}\"}\n"
        return header.toByteArray(Charsets.UTF_8) + bytes
    }
}

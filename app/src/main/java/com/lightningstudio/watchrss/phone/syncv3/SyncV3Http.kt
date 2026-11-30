package com.lightningstudio.watchrss.phone.syncv3

import com.lightningstudio.watchrss.phone.syncv2.SyncV2Codec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject

internal const val V3_OP_BATCH_BYTES = 480 * 1024
internal const val V3_OP_BATCH_COUNT = 64

internal class SyncV3HttpError(val status: Int, val code: String, val details: JSONObject?, val retryMillis: Long?) :
    IllegalStateException(code) {
    val reason get() = details?.optString("reason")
}

internal class SyncV3Http(baseUrl: String, private val device: String,
                          private val execute: suspend (Request.Builder) -> Response) {
    private val endpoint = baseUrl.trimEnd('/').toHttpUrl().newBuilder()
        .addPathSegments("functions/v1/sync/v3").build()

    private fun request(path: String, query: Map<String, String> = emptyMap(), library: String? = null) =
        Request.Builder().url(endpoint.newBuilder().addPathSegments(path).apply {
            query.forEach { (key, value) -> addQueryParameter(key, value) }
        }.build()).header("X-WatchRSS-Device-Id", device).header("X-WatchRSS-Sync-Capability", "3")
            .apply { library?.let { header("X-WatchRSS-Library-Id", it) } }

    private suspend fun <T> call(builder: Request.Builder, read: (Response) -> T): T =
        withContext(Dispatchers.IO) {
            execute(builder).use { response ->
                if (!response.isSuccessful) {
                    val error = runCatching { JSONObject(response.peekBody(32 * 1024L).string()).getJSONObject("error") }.getOrNull()
                    val code = error?.optString("code")?.takeIf(String::isNotBlank)
                        ?: if (response.code == 426) "protocol_upgrade_required" else "service_unavailable"
                    val retry = error?.optLong("retryAfterMillis")?.takeIf { it > 0 }
                        ?: error?.optJSONObject("details")?.optLong("retryAfterMillis")?.takeIf { it > 0 }
                        ?: response.header("Retry-After")?.toLongOrNull()?.takeIf { it in 1..86400 }?.times(1000)
                    throw SyncV3HttpError(response.code, code, error?.optJSONObject("details"), retry)
                }
                read(response)
            }
        }

    private fun readJson(response: Response): JSONObject {
        val bytes = response.body?.byteStream()?.let { input ->
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (out.size() + count > 2 * 1024 * 1024) throw SyncV3Error("client_response_limit")
                out.write(buffer, 0, count)
            }
            out.toByteArray()
        } ?: throw SyncV3Error("client_response_invalid")
        return JSONObject(Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString())
    }
    private suspend fun get(path: String, query: Map<String, String> = emptyMap(), library: String? = null) =
        call(request(path, query, library), ::readJson)
    private suspend fun post(path: String, body: JSONObject = JSONObject(), library: String? = null) =
        call(request(path, library = library).post(jsonBytes(body).toRequestBody("application/json".toMediaType())), ::readJson)

    suspend fun status() = get("status")
    suspend fun provision() = post("provision")
    suspend fun bootstrap(library: String, cursor: String? = null, snapshot: String? = null): JSONObject {
        require((cursor == null) == (snapshot == null))
        val query = if (cursor == null) emptyMap() else mapOf("cursor" to cursor, "snapshotSeq" to requireNotNull(snapshot))
        return get("bootstrap", query, library)
    }
    suspend fun updates(library: String, after: String) =
        get("updates", mapOf("after" to after), library)
    suspend fun ops(library: String, ops: List<JSONObject>, importing: Boolean = false): JSONObject {
        require(ops.size in 1..V3_OP_BATCH_COUNT)
        val bytes = jsonBytes(JSONObject().put("ops", JSONArray(ops)))
        if (bytes.size > V3_OP_BATCH_BYTES) throw SyncV3Error("client_batch_limit")
        val path = if (importing) "migration/import" else "ops"
        val builder = request(path, library = if (importing) null else library)
            .post(bytes.toRequestBody("application/json".toMediaType()))
        return call(builder, ::readJson)
    }
    suspend fun recent(sourceIds: List<String>) =
        post("public/recent", JSONObject().put("sourceIds", JSONArray(sourceIds.also { require(it.size <= 64) }.map(::uuid))))
    suspend fun items(sourceId: String, before: String?, limit: Int = 20) = get("public/sources/${uuid(sourceId)}/items",
        mapOf("limit" to limit.also { require(it in 1..50) }.toString()) + before?.let { mapOf("before" to it) }.orEmpty())

    suspend fun beginMigration() = post("migration/begin")
    suspend fun heartbeat(progress: JSONObject) = post("migration/heartbeat", JSONObject().put("progress", progress))
    suspend fun fence(mode: String) = post("migration/fence", JSONObject().put("mode", mode))
    suspend fun activate(expected: JSONObject) = post("migration/activate", JSONObject().put("expected", expected))
    suspend fun abort(reason: String) = post("migration/abort", JSONObject().put("reason", reason))

    suspend fun checkBlobs(library: String, cids: List<String>): Set<String> {
        if (cids.isEmpty()) return emptySet()
        require(cids.size <= 256 && cids.distinct().size == cids.size)
        cids.forEach { id(it, 32) }
        val response = post("blobs/check", JSONObject().put("cids", JSONArray(cids)), library)
        val missing = response.getJSONArray("missing").strings()
        val present = response.getJSONArray("present").objects().map { it.getString("cid") }
        if ((missing + present).sorted() != cids.sorted()) throw SyncV3Error("client_response_invalid")
        return missing.toSet()
    }

    suspend fun putBlob(library: String, cid: String, wire: ByteArray) {
        require(v3Cid(wire) == id(cid, 32) && wire.size in 80..524928)
        val builder = request("blobs/$cid", library = library)
            .put(wire.toRequestBody("application/octet-stream".toMediaType()))
        call(builder) { }
    }

    suspend fun headBlob(library: String, cid: String): Int =
        call(request("blobs/${id(cid, 32)}", library = library).head()) { response ->
            response.header("Content-Length")?.toIntOrNull()?.takeIf { it in 80..524928 }
                ?: throw SyncV3Error("client_response_invalid")
        }

    suspend fun blob(library: String, cid: String, size: Int): ByteArray {
        require(size in 80..524928)
        return bytes("blobs/${id(cid, 32)}", library, size).also {
            if (v3Cid(it) != cid) throw SyncV3Error("client_chunk_corrupt")
        }
    }

    suspend fun chunk(library: String, range: SyncV3BlobPacker.Range): ByteArray {
        require(range.start >= 0 && range.end - range.start + 1 in 80..65616)
        return bytes("blobs/${id(range.cid, 32)}", library, range.end - range.start + 1, range)
    }

    suspend fun legacy(carrier: String) = get("legacy/carriers/${id(carrier, 16)}")
    suspend fun legacyObject(carrier: String, sha: String, size: Int): ByteArray {
        require(size in 51..16_777_216)
        return bytes("legacy/carriers/${id(carrier, 16)}/objects/${id(sha, 32)}", null, size).also {
            if (v3Cid(it) != sha) throw SyncV3Error("client_chunk_corrupt")
        }
    }

    private suspend fun bytes(path: String, library: String?, size: Int, range: SyncV3BlobPacker.Range? = null): ByteArray =
        call(request(path, library = library).apply { range?.let { header("Range", it.toString()) } }) { response ->
            val contentRange = response.header("Content-Range")
            val valid = if (range == null) response.code == 200 else response.code == 206 &&
                contentRange?.startsWith("bytes ${range.start}-${range.end}/") == true &&
                (contentRange.substringAfter('/').toIntOrNull() ?: 0) > range.end
            if (!valid || response.header("Content-Length")?.toIntOrNull() != size ||
                response.header("ETag")?.removeSurrounding("\"") != path.substringAfterLast('/')
            )
                throw SyncV3Error("client_response_invalid")
            response.body?.byteStream()?.let { input ->
                input.readExact(size).also { if (input.read() != -1) throw SyncV3Error("client_response_invalid") }
            } ?: throw SyncV3Error("client_response_invalid")
        }

    private fun uuid(value: String) = value.also { require(java.util.UUID.fromString(it).toString() == it) }

    private fun id(value: String, size: Int): String = value.also { SyncV2Codec.unhex(it, size) }
}

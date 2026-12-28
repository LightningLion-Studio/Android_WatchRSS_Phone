package com.lightningstudio.watchrss.phone.syncv3

import com.lightningstudio.watchrss.phone.network.executeBufferedCloudResponse
import com.lightningstudio.watchrss.phone.syncv2.SyncV2Codec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Dispatcher
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest
import java.time.Instant
import java.time.format.DateTimeParseException
import java.util.Base64
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal const val V3_OP_BATCH_BYTES = 480 * 1024
internal const val V3_OP_BATCH_COUNT = 64
internal const val MAX_CONCURRENT_BLOB_UPLOADS = 4
internal const val V3_DIRECT_UPLOAD_CONCURRENCY = MAX_CONCURRENT_BLOB_UPLOADS
internal const val V3_CHECK_BLOBS_BATCH_SIZE = 256
internal const val V3_BLOB_TRANSIENT_RETRY_DELAY_MS = 500L
internal const val V3_BLOB_TRANSIENT_MAX_RETRY_MILLIS = 5_000L
internal const val V3_DIRECT_URL_EARLY_EXPIRY_MILLIS = 60_000L
internal const val V3_REPORT_CORRUPT_COOLDOWN_MS = 60_000L

internal class SyncV3HttpError(val status: Int, val code: String, val details: JSONObject?, val retryMillis: Long?) :
    IllegalStateException(code) {
    val reason get() = details?.optString("reason")
}

internal class SyncV3DirectHttpError(val status: Int, message: String = "direct_http_$status") :
    IOException(message)

internal data class SyncV3BlobTransport(
    val directUpload: Boolean = false,
    val directDownload: Boolean = false,
    val maxIntentBatch: Int = 32,
    val maxDownloadBatch: Int = 64,
    val presignTtlSeconds: Long = 300L
) {
    companion object {
        val DISABLED = SyncV3BlobTransport()

        fun fromStatus(status: JSONObject?): SyncV3BlobTransport {
            val raw = status?.optJSONObject("blobTransport") ?: return DISABLED
            return SyncV3BlobTransport(
                directUpload = raw.optBoolean("directUpload", false),
                directDownload = raw.optBoolean("directDownload", false),
                maxIntentBatch = raw.optInt("maxIntentBatch", 32).coerceIn(1, 32),
                maxDownloadBatch = raw.optInt("maxDownloadBatch", 64).coerceIn(1, 64),
                presignTtlSeconds = raw.optLong("presignTtlSeconds", 300L).coerceIn(1L, 604_800L)
            )
        }
    }
}

internal data class SyncV3UploadIntentItem(
    val cid: String,
    val blobKind: Int,
    val wireBytes: Int,
    val contentMd5: String
)

internal data class SyncV3DirectUpload(
    val method: String,
    val url: String,
    val headers: Map<String, String>
)

internal sealed class SyncV3UploadIntentResult {
    abstract val cid: String
    abstract val wireBytes: Int

    data class Stored(override val cid: String, override val wireBytes: Int) : SyncV3UploadIntentResult()
    data class Upload(
        override val cid: String,
        override val wireBytes: Int,
        val uploadToken: String,
        val expiresAtMillis: Long,
        val upload: SyncV3DirectUpload
    ) : SyncV3UploadIntentResult()
}

internal data class SyncV3CommitBlobItem(val cid: String, val uploadToken: String)
internal data class SyncV3CommitBlobResult(val cid: String, val status: String, val wireBytes: Int? = null)

internal sealed class SyncV3DownloadUrlEntry {
    abstract val cid: String
    abstract val wireBytes: Int

    data class Direct(
        override val cid: String,
        override val wireBytes: Int,
        val url: String,
        val headers: Map<String, String>,
        val expiresAtMillis: Long
    ) : SyncV3DownloadUrlEntry()

    data class Proxy(
        override val cid: String,
        override val wireBytes: Int
    ) : SyncV3DownloadUrlEntry()
}

internal data class SyncV3DownloadUrlsResponse(
    val items: List<SyncV3DownloadUrlEntry>,
    val missing: Set<String>
)

internal class SyncV3DownloadUrlCache(private val maxEntries: Int = 256) {
    private data class CachedEntry(val entry: SyncV3DownloadUrlEntry, val usableUntilMillis: Long)

    private var activeLibrary: String? = null
    private val entries = LinkedHashMap<String, CachedEntry>(64, 0.75f, true)

    @Synchronized
    fun observeLibrary(library: String?) {
        if (library.isNullOrBlank()) return
        if (activeLibrary != null && activeLibrary != library) {
            entries.clear()
        }
        activeLibrary = library
    }

    @Synchronized
    fun get(library: String, cid: String, nowMillis: Long): SyncV3DownloadUrlEntry? {
        if (activeLibrary != null && activeLibrary != library) {
            entries.clear()
            activeLibrary = library
            return null
        }
        val cached = entries[cid] ?: return null
        if (nowMillis >= cached.usableUntilMillis) {
            entries.remove(cid)
            return null
        }
        return cached.entry
    }

    @Synchronized
    fun put(library: String, entry: SyncV3DownloadUrlEntry, nowMillis: Long, proxyTtlMillis: Long = 240_000L) {
        if (activeLibrary != null && activeLibrary != library) {
            entries.clear()
        }
        activeLibrary = library
        val usableUntil = when (entry) {
            is SyncV3DownloadUrlEntry.Direct -> entry.expiresAtMillis - V3_DIRECT_URL_EARLY_EXPIRY_MILLIS
            is SyncV3DownloadUrlEntry.Proxy -> nowMillis + proxyTtlMillis
        }
        if (usableUntil <= nowMillis) {
            entries.remove(entry.cid)
            return
        }
        entries[entry.cid] = CachedEntry(entry, usableUntil)
        while (entries.size > maxEntries) {
            val oldest = entries.keys.firstOrNull() ?: break
            entries.remove(oldest)
        }
    }

    @Synchronized
    fun invalidate(cid: String) {
        entries.remove(cid)
    }

    @Synchronized
    fun clear() {
        entries.clear()
        activeLibrary = null
    }

    @Synchronized
    internal fun size(): Int = entries.size
}

internal fun v3Md5Base64(bytes: ByteArray): String =
    Base64.getEncoder().encodeToString(MessageDigest.getInstance("MD5").digest(bytes))

internal class SyncV3Http(
    baseUrl: String,
    private val device: String,
    private val directExecute: (suspend (Request) -> Response)? = null,
    private val downloadCache: SyncV3DownloadUrlCache = SyncV3DownloadUrlCache(),
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val onServerTime: (Long) -> Unit = {},
    private val relayRetryDelayMillis: Long = V3_BLOB_TRANSIENT_RETRY_DELAY_MS,
    private val execute: suspend (Request.Builder) -> Response
) {
    private val endpoint = baseUrl.trimEnd('/').toHttpUrl().newBuilder()
        .addPathSegments("functions/v1/sync/v3").build()
    private val corruptReportAt = LinkedHashMap<String, Long>(32, 0.75f, true)

    @Volatile
    var blobTransport: SyncV3BlobTransport = SyncV3BlobTransport.DISABLED
        private set

    fun observeStatus(status: JSONObject) {
        blobTransport = SyncV3BlobTransport.fromStatus(status)
        if (status.has("libraryId") && !status.isNull("libraryId")) {
            downloadCache.observeLibrary(status.optString("libraryId"))
        }
        status.optLong("serverTimeMs", 0L).takeIf { it > 0L }?.let(onServerTime)
    }

    fun clearDownloadUrlCache() {
        downloadCache.clear()
    }

    private fun request(path: String, query: Map<String, String> = emptyMap(), library: String? = null) =
        Request.Builder().url(endpoint.newBuilder().addPathSegments(path).apply {
            query.forEach { (key, value) -> addQueryParameter(key, value) }
        }.build()).header("X-WatchRSS-Device-Id", device).header("X-WatchRSS-Sync-Capability", "3")
            .header("X-WatchRSS-Sync-Revision", "1")
            .apply {
                library?.let { header("X-WatchRSS-Library-Id", it) }
                if (path == "status" || path.startsWith("migration/") || path.startsWith("public/")) header("X-WatchRSS-Migration-Integrity", "1")
            }

    private suspend fun <T> call(builder: Request.Builder, read: (Response) -> T): T =
        withContext(Dispatchers.IO) {
            execute(builder).use { response ->
                response.headers.getInstant("Date")?.toEpochMilli()?.let(onServerTime)
                if (!response.isSuccessful) {
                    val error = runCatching { JSONObject(response.peekBody(32 * 1024L).string()).getJSONObject("error") }.getOrNull()
                    val code = error?.optString("code")?.takeIf(String::isNotBlank)
                        ?: if (response.code == 426) "protocol_upgrade_required" else "service_unavailable"
                    val retry = error?.optLong("retryAfterMillis")?.takeIf { it > 0 }
                        ?: error?.optJSONObject("details")?.optLong("retryAfterMillis")?.takeIf { it > 0 }
                        ?: response.header("Retry-After")?.toLongOrNull()?.takeIf { it in 1..86400 }?.times(1000)
                    if (code == "library_changed" || code == "device_revoked" || response.code == 401) {
                        downloadCache.clear()
                    }
                    val details = error?.optJSONObject("details")
                    details?.optLong("serverTimeMs", 0L)?.takeIf { it > 0L }?.let(onServerTime)
                    throw SyncV3HttpError(response.code, code, details, retry)
                }
                read(response)
            }
        }

    private suspend fun executeDirect(request: Request): Response = withContext(Dispatchers.IO) {
        val runner = directExecute
        if (runner != null) {
            runner(request)
        } else {
            val call = defaultBareDirectHttp.newCall(request)
            if (request.method == "PUT") call.executeBufferedCloudResponse() else call.execute()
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
        if (bytes.isEmpty()) throw SyncV3Error("client_response_invalid")
        val text = try {
            Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString()
        } catch (error: java.nio.charset.CharacterCodingException) {
            throw SyncV3Error("client_response_invalid", error)
        }
        return try {
            JSONObject(text)
        } catch (error: org.json.JSONException) {
            throw SyncV3Error("client_response_invalid", error)
        }
    }
    private suspend fun get(path: String, query: Map<String, String> = emptyMap(), library: String? = null) =
        call(request(path, query, library), ::readJson)
    private suspend fun post(path: String, body: JSONObject = JSONObject(), library: String? = null) =
        call(request(path, library = library).post(jsonBytes(body).toRequestBody("application/json".toMediaType())), ::readJson)

    suspend fun status(library: String? = null): JSONObject = get("status", library = library).also(::observeStatus)
    suspend fun provision() = post("provision")
    suspend fun bootstrap(library: String, cursor: String? = null, snapshot: String? = null): JSONObject {
        require((cursor == null) == (snapshot == null))
        val query = if (cursor == null) emptyMap() else mapOf("cursor" to cursor, "snapshotSeq" to requireNotNull(snapshot))
        return get("bootstrap", query, library)
    }
    suspend fun updates(library: String, after: String) =
        get("updates", mapOf("after" to after), library)
    suspend fun ops(library: String, ops: List<JSONObject>, migrationAttempt: Int? = null): JSONObject {
        require(ops.size in 1..V3_OP_BATCH_COUNT)
        val bytes = jsonBytes(JSONObject().put("ops", JSONArray(ops)))
        if (bytes.size > V3_OP_BATCH_BYTES) throw SyncV3Error("client_batch_limit")
        val path = if (migrationAttempt != null) "migration/import" else "ops"
        val builder = request(path, library = library)
            .apply { migrationAttempt?.let { header("X-WatchRSS-Migration-Attempt", it.toString()) } }
            .post(bytes.toRequestBody("application/json".toMediaType()))
        return call(builder, ::readJson)
    }
    suspend fun recent(sourceIds: List<String>) =
        post("public/recent", JSONObject().put("sourceIds", JSONArray(sourceIds.also { require(it.size <= 64) }.map(::uuid))))
    suspend fun items(sourceId: String, before: String?, limit: Int = 20) = get("public/sources/${uuid(sourceId)}/items",
        mapOf("limit" to limit.also { require(it in 1..50) }.toString()) + before?.let { mapOf("before" to it) }.orEmpty())

    suspend fun beginMigration() = post("migration/begin")
    // Keep the binding in the owner coroutine. A late heartbeat or abort must
    // never use a newer attempt's credentials from shared transport state.
    private suspend fun migration(path: String, lease: SyncV3Migration.Lease, body: JSONObject) =
        call(request("migration/$path", library = lease.library)
            .header("X-WatchRSS-Migration-Attempt", lease.attempt.toString())
            .post(jsonBytes(body).toRequestBody("application/json".toMediaType())), ::readJson)
    suspend fun heartbeat(lease: SyncV3Migration.Lease, progress: JSONObject) =
        migration("heartbeat", lease, JSONObject().put("progress", progress))
    suspend fun fence(lease: SyncV3Migration.Lease, mode: String) =
        migration("fence", lease, JSONObject().put("mode", mode))
    suspend fun activate(lease: SyncV3Migration.Lease, expected: JSONObject, manifest: JSONObject?) =
        migration("activate", lease, JSONObject().put("expected", expected).apply {
            if (manifest != null) put("sourceManifest", manifest)
        })
    suspend fun abort(lease: SyncV3Migration.Lease, reason: String) =
        migration("abort", lease, JSONObject().put("reason", reason))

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

    suspend fun uploadIntent(library: String, items: List<SyncV3UploadIntentItem>): List<SyncV3UploadIntentResult> {
        require(items.size in 1..32 && items.map { it.cid }.distinct().size == items.size)
        val blobs = JSONArray()
        for (item in items) {
            id(item.cid, 32)
            require(item.blobKind in 1..5 && item.wireBytes in 80..524928 && item.contentMd5.length == 24)
            blobs.put(
                JSONObject()
                    .put("cid", item.cid)
                    .put("blobKind", item.blobKind)
                    .put("wireBytes", item.wireBytes)
                    .put("contentMd5", item.contentMd5)
            )
        }
        val expectedByCid = items.associateBy { it.cid }
        val response = post("blobs/upload-intent", JSONObject().put("blobs", blobs), library)
        val rawItems = response.optJSONArray("items")?.objects() ?: throw SyncV3Error("client_response_invalid")
        val results = rawItems.map { obj ->
            val cid = obj.optString("cid").takeIf(String::isNotBlank) ?: throw SyncV3Error("client_response_invalid")
            val expected = expectedByCid[cid] ?: throw SyncV3Error("client_response_invalid")
            val wireBytes = obj.optInt("wireBytes", -1)
            if (wireBytes != expected.wireBytes) throw SyncV3Error("client_response_invalid")
            when (obj.optString("status")) {
                "stored" -> SyncV3UploadIntentResult.Stored(cid, wireBytes)
                "upload" -> {
                    val token = obj.optString("uploadToken").takeIf(String::isNotBlank)
                        ?: throw SyncV3Error("client_response_invalid")
                    val expiresAt = parseRfc3339Millis(obj.optString("expiresAt"))
                    val upload = obj.optJSONObject("upload") ?: throw SyncV3Error("client_response_invalid")
                    val method = upload.optString("method")
                    val url = upload.optString("url")
                    if (method != "PUT") throw SyncV3Error("client_response_invalid")
                    validateDirectUrl(url)
                    val headers = parseHeadersMap(upload.optJSONObject("headers"))
                    SyncV3UploadIntentResult.Upload(
                        cid = cid,
                        wireBytes = wireBytes,
                        uploadToken = token,
                        expiresAtMillis = expiresAt,
                        upload = SyncV3DirectUpload(method, url, headers)
                    )
                }
                else -> throw SyncV3Error("client_response_invalid")
            }
        }
        if (results.map { it.cid }.sorted() != items.map { it.cid }.sorted()) {
            throw SyncV3Error("client_response_invalid")
        }
        return results
    }

    suspend fun directPut(url: String, headers: Map<String, String>, bytes: ByteArray) {
        require(bytes.size in 80..524928)
        val parsed = validateDirectUrl(url)
        val contentType = headers.entries.firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }?.value
            ?: "application/octet-stream"
        val mediaType = try {
            contentType.toMediaType()
        } catch (error: IllegalArgumentException) {
            throw SyncV3Error("client_response_invalid", error)
        }
        val requestBuilder = Request.Builder()
            .url(parsed)
            .put(bytes.toRequestBody(mediaType))
        for ((key, value) in headers) {
            if (isForbiddenDirectHeader(key)) continue
            try {
                requestBuilder.header(key, value)
            } catch (error: IllegalArgumentException) {
                throw SyncV3Error("client_response_invalid", error)
            }
        }
        executeDirect(requestBuilder.build()).use { response ->
            if (response.code in 200..299 || response.code == 409) return
            throw SyncV3DirectHttpError(response.code)
        }
    }

    suspend fun commitBlobs(library: String, items: List<SyncV3CommitBlobItem>): List<SyncV3CommitBlobResult> {
        require(items.size in 1..32 && items.map { it.cid }.distinct().size == items.size)
        val blobs = JSONArray()
        for (item in items) {
            id(item.cid, 32)
            require(item.uploadToken.isNotBlank())
            blobs.put(JSONObject().put("cid", item.cid).put("uploadToken", item.uploadToken))
        }
        val response = post("blobs/commit", JSONObject().put("blobs", blobs), library)
        val rawResults = response.optJSONArray("results")?.objects() ?: throw SyncV3Error("client_response_invalid")
        val results = rawResults.map { obj ->
            val cid = obj.optString("cid").takeIf(String::isNotBlank) ?: throw SyncV3Error("client_response_invalid")
            when (val status = obj.optString("status")) {
                "stored" -> {
                    val wireBytes = obj.optInt("wireBytes", -1)
                    if (wireBytes !in 80..524928) throw SyncV3Error("client_response_invalid")
                    SyncV3CommitBlobResult(cid, status, wireBytes)
                }
                "missing" -> SyncV3CommitBlobResult(cid, status, null)
                else -> throw SyncV3Error("client_response_invalid")
            }
        }
        if (results.map { it.cid }.sorted() != items.map { it.cid }.sorted()) {
            throw SyncV3Error("client_response_invalid")
        }
        return results
    }

    suspend fun downloadUrls(library: String, cids: List<String>): SyncV3DownloadUrlsResponse {
        require(cids.size in 1..64 && cids.distinct().size == cids.size)
        cids.forEach { id(it, 32) }
        downloadCache.observeLibrary(library)
        val response = post("blobs/download-urls", JSONObject().put("cids", JSONArray(cids)), library)
        val rawItems = response.optJSONArray("items")?.objects() ?: throw SyncV3Error("client_response_invalid")
        val missing = response.optJSONArray("missing")?.strings() ?: throw SyncV3Error("client_response_invalid")
        val items = rawItems.map { obj ->
            val cid = obj.optString("cid").takeIf(String::isNotBlank) ?: throw SyncV3Error("client_response_invalid")
            val wireBytes = obj.optInt("wireBytes", -1)
            if (wireBytes !in 80..524928) throw SyncV3Error("client_response_invalid")
            when (obj.optString("mode")) {
                "direct" -> {
                    val url = obj.optString("url")
                    validateDirectUrl(url)
                    val expiresAt = parseRfc3339Millis(obj.optString("expiresAt"))
                    val headers = parseHeadersMap(obj.optJSONObject("headers"))
                    SyncV3DownloadUrlEntry.Direct(cid, wireBytes, url, headers, expiresAt)
                }
                "proxy" -> SyncV3DownloadUrlEntry.Proxy(cid, wireBytes)
                else -> throw SyncV3Error("client_response_invalid")
            }
        }
        if ((items.map { it.cid } + missing).sorted() != cids.sorted()) {
            throw SyncV3Error("client_response_invalid")
        }
        val now = nowMillis()
        val proxyTtl = maxOf(60_000L, (blobTransport.presignTtlSeconds * 1000L) - V3_DIRECT_URL_EARLY_EXPIRY_MILLIS)
        for (entry in items) {
            downloadCache.put(library, entry, now, proxyTtl)
        }
        return SyncV3DownloadUrlsResponse(items, missing.toSet())
    }

    suspend fun prefetchDownloadUrls(library: String, cids: List<String>): Map<String, SyncV3DownloadUrlEntry> {
        if (!blobTransport.directDownload || cids.isEmpty()) return emptyMap()
        val unique = cids.distinct()
        unique.forEach { id(it, 32) }
        downloadCache.observeLibrary(library)
        val now = nowMillis()
        val resolved = LinkedHashMap<String, SyncV3DownloadUrlEntry>(unique.size)
        val uncached = mutableListOf<String>()
        for (cid in unique) {
            val hit = downloadCache.get(library, cid, now)
            if (hit != null) resolved[cid] = hit else uncached.add(cid)
        }
        if (uncached.isEmpty()) return resolved
        val batchSize = blobTransport.maxDownloadBatch.coerceIn(1, 64)
        for (batch in uncached.chunked(batchSize)) {
            val response = try {
                downloadUrls(library, batch)
            } catch (error: SyncV3HttpError) {
                if (isDirectEndpointUnavailable(error)) return resolved
                throw error
            }
            for (entry in response.items) {
                resolved[entry.cid] = entry
            }
        }
        return resolved
    }

    private suspend fun resolveDownloadUrl(
        library: String,
        cid: String,
        forceRefresh: Boolean = false
    ): SyncV3DownloadUrlEntry? {
        if (!blobTransport.directDownload) return null
        downloadCache.observeLibrary(library)
        if (!forceRefresh) {
            downloadCache.get(library, cid, nowMillis())?.let { return it }
        } else {
            downloadCache.invalidate(cid)
        }
        val response = try {
            downloadUrls(library, listOf(cid))
        } catch (error: SyncV3HttpError) {
            if (isDirectEndpointUnavailable(error)) return null
            throw error
        }
        if (cid in response.missing) {
            throw SyncV3HttpError(404, "not_found", null, null)
        }
        return response.items.singleOrNull { it.cid == cid } ?: throw SyncV3Error("client_response_invalid")
    }

    suspend fun putBlob(library: String, cid: String, wire: ByteArray) {
        require(v3Cid(wire) == id(cid, 32) && wire.size in 80..524928)
        val builder = request("blobs/$cid", library = library)
            .put(wire.toRequestBody("application/octet-stream".toMediaType()))
        call(builder) { }
    }

    /**
     * Uploads any missing blobs in [cids] with bounded concurrency (default [MAX_CONCURRENT_BLOB_UPLOADS]).
     * When `blobTransport.directUpload` is enabled, uses `upload-intent` -> concurrent direct OSS PUT ->
     * `commit`, with per-blob graceful fallback to bounded concurrent relay `PUT /v3/blobs/{cid}` on
     * network/OSS failures. When direct upload is disabled, checks missing CIDs in batches of up to
     * [V3_CHECK_BLOBS_BATCH_SIZE] and uploads via bounded concurrent relay PUTs, lazily reading each blob
     * only after acquiring a concurrency permit so RAM stays bounded.
     * Returns `false` if [canContinue] became false before completion.
     */
    suspend fun uploadBlobs(
        library: String,
        cids: List<String>,
        forceUpload: Set<String> = emptySet(),
        readBlob: (String) -> ByteArray?,
        canContinue: () -> Boolean = { true },
        maxConcurrency: Int = MAX_CONCURRENT_BLOB_UPLOADS,
        onBlobCompleted: (String) -> Unit = {}
    ): Boolean {
        val unique = cids.distinct()
        if (unique.isEmpty()) return true
        unique.forEach { id(it, 32) }
        val concurrency = maxConcurrency.coerceIn(1, 8)
        if (!blobTransport.directUpload) {
            return uploadBlobsViaRelay(library, unique, forceUpload, readBlob, canContinue, concurrency, onBlobCompleted)
        }
        val batchSize = blobTransport.maxIntentBatch.coerceIn(1, 32)
        for (batch in unique.chunked(batchSize)) {
            currentCoroutineContext().ensureActive()
            if (!canContinue()) return false
            val intentItems = mutableListOf<SyncV3UploadIntentItem>()
            val localCids = mutableListOf<String>()
            val remoteOnly = mutableListOf<String>()
            for (cid in batch) {
                currentCoroutineContext().ensureActive()
                if (!canContinue()) return false
                val bytes = readBlob(cid)
                if (bytes != null) {
                    require(v3Cid(bytes) == cid && bytes.size in 80..524928)
                    localCids.add(cid)
                    intentItems.add(
                        SyncV3UploadIntentItem(
                            cid = cid,
                            blobKind = SyncV3BlobCodec.parseHeader(bytes).kind.code,
                            wireBytes = bytes.size,
                            contentMd5 = v3Md5Base64(bytes)
                        )
                    )
                } else {
                    if (cid in forceUpload) throw SyncV3Error("client_blob_unavailable")
                    remoteOnly.add(cid)
                }
            }
            if (remoteOnly.isNotEmpty()) {
                if (checkBlobs(library, remoteOnly).isNotEmpty()) {
                    throw SyncV3Error("client_blob_unavailable")
                }
                remoteOnly.forEach(onBlobCompleted)
            }
            if (intentItems.isEmpty()) continue
            val intentResults = try {
                uploadIntent(library, intentItems)
            } catch (error: SyncV3HttpError) {
                if (!isDirectEndpointUnavailable(error)) throw error
                if (!uploadBlobsViaRelay(library, localCids, forceUpload, readBlob, canContinue, concurrency, onBlobCompleted)) {
                    return false
                }
                continue
            }
            for (stored in intentResults.filterIsInstance<SyncV3UploadIntentResult.Stored>()) {
                onBlobCompleted(stored.cid)
            }
            val toUpload = intentResults.filterIsInstance<SyncV3UploadIntentResult.Upload>()
            if (toUpload.isEmpty()) continue

            val stopped = AtomicBoolean(false)
            val outcomes = coroutineScope {
                val semaphore = Semaphore(concurrency)
                toUpload.map { item ->
                    async(Dispatchers.IO) {
                        if (stopped.get() || !canContinue()) {
                            stopped.set(true)
                            return@async DirectPutOutcome.Stopped
                        }
                        semaphore.withPermit {
                            currentCoroutineContext().ensureActive()
                            if (stopped.get() || !canContinue()) {
                                stopped.set(true)
                                return@withPermit DirectPutOutcome.Stopped
                            }
                            val bytes = readBlob(item.cid) ?: throw SyncV3Error("client_blob_unavailable")
                            require(v3Cid(bytes) == item.cid && bytes.size in 80..524928)
                            if (directPutWithRetry(item.upload, bytes, canContinue)) {
                                onBlobCompleted(item.cid)
                                DirectPutOutcome.Uploaded(item)
                            } else if (!canContinue()) {
                                stopped.set(true)
                                DirectPutOutcome.Stopped
                            } else {
                                DirectPutOutcome.Fallback(item.cid)
                            }
                        }
                    }
                }.awaitAll()
            }
            if (stopped.get() || outcomes.any { it is DirectPutOutcome.Stopped }) return false

            val uploaded = outcomes.filterIsInstance<DirectPutOutcome.Uploaded>().map { it.item }
            val fallbackCids = outcomes.filterIsInstance<DirectPutOutcome.Fallback>().map { it.cid }.toMutableList()
            if (uploaded.isNotEmpty()) {
                currentCoroutineContext().ensureActive()
                if (!canContinue()) return false
                val commitResults = try {
                    commitBlobs(library, uploaded.map { SyncV3CommitBlobItem(it.cid, it.uploadToken) })
                } catch (error: SyncV3HttpError) {
                    if (isDirectEndpointUnavailable(error)) {
                        fallbackCids.addAll(uploaded.map { it.cid })
                        emptyList()
                    } else {
                        throw error
                    }
                }
                for (result in commitResults) {
                    if (result.status == "missing") fallbackCids.add(result.cid)
                }
            }
            val distinctFallback = fallbackCids.distinct()
            if (distinctFallback.isNotEmpty()) {
                if (!putBlobsConcurrently(library, distinctFallback, readBlob, canContinue, concurrency, onBlobCompleted)) {
                    return false
                }
            }
        }
        return true
    }

    private sealed class DirectPutOutcome {
        data class Uploaded(val item: SyncV3UploadIntentResult.Upload) : DirectPutOutcome()
        data class Fallback(val cid: String) : DirectPutOutcome()
        object Stopped : DirectPutOutcome()
    }

    private suspend fun directPutWithRetry(
        upload: SyncV3DirectUpload,
        bytes: ByteArray,
        canContinue: () -> Boolean
    ): Boolean {
        var retried = false
        while (true) {
            currentCoroutineContext().ensureActive()
            if (!canContinue()) return false
            try {
                directPut(upload.url, upload.headers, bytes)
                return true
            } catch (error: CancellationException) {
                throw error
            } catch (error: SyncV3DirectHttpError) {
                if (error.status >= 500 && !retried) {
                    retried = true
                    continue
                }
                return false
            } catch (_: IOException) {
                if (!retried) {
                    retried = true
                    continue
                }
                return false
            }
        }
    }

    private suspend fun uploadBlobsViaRelay(
        library: String,
        cids: List<String>,
        forceUpload: Set<String>,
        readBlob: (String) -> ByteArray?,
        canContinue: () -> Boolean,
        concurrency: Int,
        onBlobCompleted: (String) -> Unit
    ): Boolean {
        for (batch in cids.chunked(V3_CHECK_BLOBS_BATCH_SIZE)) {
            currentCoroutineContext().ensureActive()
            if (!canContinue()) return false
            val missing = checkBlobs(library, batch)
            val toUpload = batch.filter { it in missing || it in forceUpload }
            val toUploadSet = toUpload.toHashSet()
            for (cid in batch) {
                if (cid !in toUploadSet) {
                    onBlobCompleted(cid)
                }
            }
            if (toUpload.isEmpty()) continue
            if (!putBlobsConcurrently(library, toUpload, readBlob, canContinue, concurrency, onBlobCompleted)) {
                return false
            }
        }
        return true
    }

    private suspend fun putBlobsConcurrently(
        library: String,
        cids: List<String>,
        readBlob: (String) -> ByteArray?,
        canContinue: () -> Boolean,
        concurrency: Int,
        onBlobCompleted: (String) -> Unit
    ): Boolean {
        if (cids.isEmpty()) return true
        val stopped = AtomicBoolean(false)
        val semaphore = Semaphore(concurrency)
        val completed = coroutineScope {
            cids.map { cid ->
                async(Dispatchers.IO) {
                    if (stopped.get() || !canContinue()) {
                        stopped.set(true)
                        return@async false
                    }
                    semaphore.withPermit {
                        currentCoroutineContext().ensureActive()
                        if (stopped.get() || !canContinue()) {
                            stopped.set(true)
                            return@withPermit false
                        }
                        // Acquire concurrency permit BEFORE reading blob bytes from disk/cache to bound RAM.
                        val bytes = readBlob(cid) ?: throw SyncV3Error("client_blob_unavailable")
                        val uploaded = putBlobWithTransientRetry(library, cid, bytes, canContinue, stopped)
                        if (uploaded) {
                            onBlobCompleted(cid)
                        }
                        uploaded
                    }
                }
            }.awaitAll()
        }
        return !stopped.get() && completed.all { it }
    }

    private suspend fun putBlobWithTransientRetry(
        library: String,
        cid: String,
        bytes: ByteArray,
        canContinue: () -> Boolean,
        stopped: AtomicBoolean
    ): Boolean {
        var retried = false
        while (true) {
            currentCoroutineContext().ensureActive()
            if (stopped.get() || !canContinue()) {
                stopped.set(true)
                return false
            }
            try {
                putBlob(library, cid, bytes)
                return true
            } catch (error: CancellationException) {
                throw error
            } catch (error: SyncV3HttpError) {
                // Never retry 429 rate limits, 507/quota errors, disabled/migrating, or 4xx:
                // fail promptly so coroutineScope cancels siblings and upper backoff respects Retry-After.
                val retryable5xx = error.status in 500..599 &&
                    error.status != 507 &&
                    error.code != "quota_exceeded" &&
                    error.reason !in setOf("disabled", "migrating") &&
                    (error.retryMillis == null || error.retryMillis <= V3_BLOB_TRANSIENT_MAX_RETRY_MILLIS)
                if (retryable5xx && !retried) {
                    retried = true
                    val delayMs = (error.retryMillis ?: relayRetryDelayMillis).coerceAtLeast(0L)
                    if (delayMs > 0L) delay(delayMs)
                    continue
                }
                throw error
            } catch (error: IOException) {
                if (!retried) {
                    retried = true
                    if (relayRetryDelayMillis > 0L) delay(relayRetryDelayMillis)
                    continue
                }
                throw error
            }
        }
    }

    suspend fun headBlob(library: String, cid: String): Int =
        call(request("blobs/${id(cid, 32)}", library = library).head()) { response ->
            response.header("Content-Length")?.toIntOrNull()?.takeIf { it in 80..524928 }
                ?: throw SyncV3Error("client_response_invalid")
        }

    suspend fun reportCorruptBlob(library: String, cid: String): JSONObject? {
        id(cid, 32)
        val now = nowMillis()
        val throttled = synchronized(corruptReportAt) {
            val last = corruptReportAt[cid]
            if (last != null && now - last < V3_REPORT_CORRUPT_COOLDOWN_MS) {
                true
            } else {
                corruptReportAt[cid] = now
                while (corruptReportAt.size > 128) {
                    val oldest = corruptReportAt.keys.firstOrNull() ?: break
                    corruptReportAt.remove(oldest)
                }
                false
            }
        }
        if (throttled) return null
        downloadCache.invalidate(cid)
        return post("blobs/$cid/report-corrupt", JSONObject(), library)
    }

    internal suspend fun reportCorruptBestEffort(library: String, cid: String) {
        try {
            reportCorruptBlob(library, cid)
        } catch (error: CancellationException) {
            throw error
        } catch (error: SyncV3HttpError) {
            if (error.code == "library_changed") throw error
        } catch (_: Exception) {
        }
    }

    /**
     * Reads a full blob without requiring a prior `headBlob()` RTT when direct download is enabled
     * (`download-urls` returns `wireBytes` alongside the presigned URL or proxy mode).
     */
    suspend fun readBlob(library: String, cid: String): ByteArray {
        id(cid, 32)
        if (blobTransport.directDownload) {
            when (val entry = resolveDownloadUrl(library, cid)) {
                is SyncV3DownloadUrlEntry.Direct -> {
                    val direct = directDownloadWithRetry(library, cid, entry.wireBytes, null, entry)
                    if (direct != null) {
                        if (v3Cid(direct) == cid) return direct
                        downloadCache.invalidate(cid)
                        val refreshed = resolveDownloadUrl(library, cid, forceRefresh = true)
                        val retried = if (refreshed is SyncV3DownloadUrlEntry.Direct) {
                            directDownloadWithRetry(library, cid, refreshed.wireBytes, null, refreshed)
                        } else null
                        if (retried != null && v3Cid(retried) == cid) return retried
                        reportCorruptBestEffort(library, cid)
                        throw SyncV3Error("client_chunk_corrupt")
                    }
                    return proxyBlobWithCorruptCheck(library, cid, entry.wireBytes)
                }
                is SyncV3DownloadUrlEntry.Proxy -> return proxyBlobWithCorruptCheck(library, cid, entry.wireBytes)
                null -> Unit
            }
        }
        return proxyBlobWithCorruptCheck(library, cid, headBlob(library, cid))
    }

    suspend fun blob(library: String, cid: String, size: Int): ByteArray {
        id(cid, 32)
        require(size in 80..524928)
        if (blobTransport.directDownload) {
            when (val entry = resolveDownloadUrl(library, cid)) {
                is SyncV3DownloadUrlEntry.Direct -> {
                    if (entry.wireBytes != size) throw SyncV3Error("client_response_invalid")
                    val direct = directDownloadWithRetry(library, cid, size, null, entry)
                    if (direct != null) {
                        if (v3Cid(direct) == cid) return direct
                        downloadCache.invalidate(cid)
                        val refreshed = resolveDownloadUrl(library, cid, forceRefresh = true)
                        val retried = if (refreshed is SyncV3DownloadUrlEntry.Direct && refreshed.wireBytes == size) {
                            directDownloadWithRetry(library, cid, size, null, refreshed)
                        } else null
                        if (retried != null && v3Cid(retried) == cid) return retried
                        reportCorruptBestEffort(library, cid)
                        throw SyncV3Error("client_chunk_corrupt")
                    }
                }
                is SyncV3DownloadUrlEntry.Proxy -> {
                    if (entry.wireBytes != size) throw SyncV3Error("client_response_invalid")
                }
                null -> Unit
            }
        }
        return proxyBlobWithCorruptCheck(library, cid, size)
    }

    suspend fun chunk(library: String, range: SyncV3BlobPacker.Range): ByteArray {
        id(range.cid, 32)
        val size = range.end - range.start + 1
        require(range.start >= 0 && size in 80..65616)
        if (blobTransport.directDownload) {
            when (val entry = resolveDownloadUrl(library, range.cid)) {
                is SyncV3DownloadUrlEntry.Direct -> {
                    if (range.end >= entry.wireBytes) throw SyncV3Error("client_response_invalid")
                    val direct = directDownloadWithRetry(library, range.cid, size, range, entry)
                    if (direct != null) return direct
                }
                is SyncV3DownloadUrlEntry.Proxy -> {
                    if (range.end >= entry.wireBytes) throw SyncV3Error("client_response_invalid")
                }
                null -> Unit
            }
        }
        return proxyChunk(library, range)
    }

    private suspend fun proxyBlobWithCorruptCheck(
        library: String,
        cid: String,
        size: Int,
        alreadyRetried: Boolean = false
    ): ByteArray {
        val first = bytes("blobs/${id(cid, 32)}", library, size)
        if (v3Cid(first) == cid) return first
        if (!alreadyRetried) {
            val second = bytes("blobs/$cid", library, size)
            if (v3Cid(second) == cid) return second
        }
        reportCorruptBestEffort(library, cid)
        throw SyncV3Error("client_chunk_corrupt")
    }

    private suspend fun proxyChunk(library: String, range: SyncV3BlobPacker.Range): ByteArray =
        bytes("blobs/${id(range.cid, 32)}", library, range.end - range.start + 1, range)

    private suspend fun directDownloadWithRetry(
        library: String,
        cid: String,
        size: Int,
        range: SyncV3BlobPacker.Range?,
        initialEntry: SyncV3DownloadUrlEntry.Direct
    ): ByteArray? {
        var entry = initialEntry
        var refreshedOn403 = false
        var retriedTransient = false
        while (true) {
            try {
                return directGet(entry.url, entry.headers, size, range)
            } catch (error: CancellationException) {
                throw error
            } catch (error: SyncV3DirectHttpError) {
                if (error.status == 403 && !refreshedOn403) {
                    refreshedOn403 = true
                    downloadCache.invalidate(cid)
                    val refreshed = resolveDownloadUrl(library, cid, forceRefresh = true)
                    if (refreshed is SyncV3DownloadUrlEntry.Direct) {
                        if (range == null && refreshed.wireBytes != size) throw SyncV3Error("client_response_invalid")
                        if (range != null && range.end >= refreshed.wireBytes) throw SyncV3Error("client_response_invalid")
                        entry = refreshed
                        continue
                    }
                    return null
                }
                if (error.status >= 500 && !retriedTransient) {
                    retriedTransient = true
                    continue
                }
                downloadCache.invalidate(cid)
                return null
            } catch (_: IOException) {
                if (!retriedTransient) {
                    retriedTransient = true
                    continue
                }
                return null
            }
        }
    }

    private suspend fun directGet(
        url: String,
        headers: Map<String, String>,
        size: Int,
        range: SyncV3BlobPacker.Range?
    ): ByteArray {
        val parsed = validateDirectUrl(url)
        val requestBuilder = Request.Builder().url(parsed).get()
        for ((key, value) in headers) {
            if (isForbiddenDirectHeader(key)) continue
            try {
                requestBuilder.header(key, value)
            } catch (error: IllegalArgumentException) {
                throw SyncV3Error("client_response_invalid", error)
            }
        }
        range?.let { requestBuilder.header("Range", it.toString()) }
        return executeDirect(requestBuilder.build()).use { response ->
            if (response.code == 403 || response.code == 404 || response.code >= 500 || response.code in 300..399) {
                throw SyncV3DirectHttpError(response.code)
            }
            val contentRange = response.header("Content-Range")
            val valid = if (range == null) response.code == 200 else response.code == 206 &&
                contentRange?.startsWith("bytes ${range.start}-${range.end}/") == true &&
                (contentRange.substringAfter('/').toIntOrNull() ?: 0) > range.end
            // Direct OSS returns MD5 ETag (not SHA-256 cid); integrity is enforced by SHA-256 == cid
            // for full blobs and AES-256-GCM AEAD + WRC3 header validation for Range 206 chunks.
            if (!valid || response.header("Content-Length")?.toIntOrNull() != size) {
                throw SyncV3DirectHttpError(response.code, "direct_response_invalid")
            }
            response.body?.byteStream()?.let { input ->
                input.readExact(size).also { if (input.read() != -1) throw SyncV3Error("client_response_invalid") }
            } ?: throw SyncV3Error("client_response_invalid")
        }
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

    private fun isDirectEndpointUnavailable(error: SyncV3HttpError): Boolean =
        error.status == 404 || (error.status == 503 && error.reason == "disabled")

    private fun validateDirectUrl(url: String): HttpUrl {
        val parsed = url.toHttpUrlOrNull() ?: throw SyncV3Error("client_response_invalid")
        if (parsed.scheme != "https" || parsed.host.isBlank() ||
            parsed.username.isNotEmpty() || parsed.password.isNotEmpty()
        ) {
            throw SyncV3Error("client_response_invalid")
        }
        return parsed
    }

    private fun parseRfc3339Millis(value: String): Long = try {
        if (value.isBlank()) throw SyncV3Error("client_response_invalid")
        Instant.parse(value).toEpochMilli()
    } catch (error: DateTimeParseException) {
        throw SyncV3Error("client_response_invalid", error)
    }

    private fun parseHeadersMap(raw: JSONObject?): Map<String, String> {
        if (raw == null) return emptyMap()
        val result = LinkedHashMap<String, String>()
        val keys = raw.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val value = raw.opt(key) as? String ?: throw SyncV3Error("client_response_invalid")
            result[key] = value
        }
        return result
    }

    private fun isForbiddenDirectHeader(name: String): Boolean {
        val lower = name.lowercase(Locale.ROOT)
        return lower == "authorization" ||
            lower == "apikey" ||
            lower == "cookie" ||
            lower == "host" ||
            lower == "content-length" ||
            lower.startsWith("x-watchrss-")
    }

    private fun uuid(value: String) = value.also { require(java.util.UUID.fromString(it).toString() == it) }

    private fun id(value: String, size: Int): String = value.also { SyncV2Codec.unhex(it, size) }

    companion object {
        private val defaultBareDirectHttp: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .dispatcher(Dispatcher().apply {
                    maxRequests = 64
                    maxRequestsPerHost = 8
                })
                .connectTimeout(20, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .writeTimeout(60, TimeUnit.SECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .authenticator(okhttp3.Authenticator.NONE)
                .proxyAuthenticator(okhttp3.Authenticator.NONE)
                .build()
        }
    }
}

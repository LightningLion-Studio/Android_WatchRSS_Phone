package com.lightningstudio.watchrss.phone.syncv3

import com.lightningstudio.watchrss.phone.account.AccountEnvironment
import com.lightningstudio.watchrss.phone.account.PhoneAccountSession
import com.lightningstudio.watchrss.phone.cloud.PhoneCloudClient
import com.lightningstudio.watchrss.phone.syncv2.SyncV2Codec
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.security.MessageDigest
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class SyncV3DirectOssTest {
    @get:Rule val scratch = TemporaryFolder()
    private val account = "11111111-2222-4333-8444-555555555555"
    private val library = "66666666-7777-4888-8999-aaaaaaaaaaaa"
    private val library2 = "77777777-8888-4999-8aaa-bbbbbbbbbbbb"
    private val keys = SyncV3Keys(account) { ByteArray(32) { 7 } }
    private val blobCodec = SyncV3BlobCodec(keys)
    private val opCodec = SyncV3OpCodec(keys)
    private val hlc = "1735689600000-0000-phone"

    private val Request.syncPath get() = url.encodedPath.removePrefix("/functions/v1/sync/v3/")

    private fun Request.jsonBody(): JSONObject = Buffer().let { buf ->
        checkNotNull(body).writeTo(buf)
        JSONObject(buf.readUtf8())
    }

    private fun Request.rawBody(): ByteArray = Buffer().let { buf ->
        checkNotNull(body).writeTo(buf)
        buf.readByteArray()
    }

    private fun jsonResponse(request: Request, status: Int, body: JSONObject): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(status)
            .message("fixture")
            .body(body.toString().toResponseBody())
            .build()

    private fun binaryResponse(
        request: Request,
        status: Int,
        bytes: ByteArray,
        etag: String,
        contentRange: String? = null,
        contentLength: Int = bytes.size
    ): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(status)
            .message("fixture")
            .header("ETag", "\"$etag\"")
            .header("Content-Length", contentLength.toString())
            .apply { contentRange?.let { header("Content-Range", it) } }
            .body(bytes.toResponseBody())
            .build()

    private fun md5Hex(bytes: ByteArray): String =
        SyncV2Codec.hex(MessageDigest.getInstance("MD5").digest(bytes))

    private fun makeWrc3Record(tag: Int, kind: SyncV3BlobKind = SyncV3BlobKind.NOTE_BODY): Pair<String, ByteArray> {
        val plain = ByteArray(128) { ((tag * 31 + it) and 0xff).toByte() }
        val hash = SyncV2Codec.sha(plain)
        val identity = blobCodec.identity(kind, 1L, hash)
        val wire = blobCodec.seal(identity, 0L, plain.size.toLong(), plain.size, 1, plain)
        return v3Cid(wire) to wire
    }

    private fun statusJson(
        directUpload: Boolean = false,
        directDownload: Boolean = false,
        libraryId: String = library,
        includeTransport: Boolean = true,
        maxIntentBatch: Int = 32,
        maxDownloadBatch: Int = 64,
        presignTtlSeconds: Long = 300L
    ): JSONObject = JSONObject()
        .put("protocolVersion", 3)
        .put("accountId", account)
        .put("libraryId", libraryId)
        .put("headSeq", "1")
        .put("retentionFloor", "1")
        .put("activeKeyVersion", 1)
        .put("writable", true)
        .put("migrationState", "v3_ready")
        .apply {
            if (includeTransport) {
                put(
                    "blobTransport",
                    JSONObject()
                        .put("directUpload", directUpload)
                        .put("directDownload", directDownload)
                        .put("maxIntentBatch", maxIntentBatch)
                        .put("maxDownloadBatch", maxDownloadBatch)
                        .put("presignTtlSeconds", presignTtlSeconds)
                )
            }
        }

    private fun assertNoWatchRssAuthHeaders(request: Request) {
        val names = request.headers.names().map { it.lowercase() }
        assertFalse("Direct request must not carry Authorization", "authorization" in names)
        assertFalse("Direct request must not carry apikey", "apikey" in names)
        assertFalse("Direct request must not carry Cookie", "cookie" in names)
        assertTrue(
            "Direct request must not carry X-WatchRSS-* headers: $names",
            names.none { it.startsWith("x-watchrss-") }
        )
    }

    @Test
    fun blobTransportNegotiationDefaultsDisabledAndParsesCapabilities() = runBlocking {
        var currentStatus = statusJson(includeTransport = false)
        val http = SyncV3Http("https://api.watchrss.invalid", "phone") { builder ->
            val req = builder.build()
            assertEquals("status", req.syncPath)
            jsonResponse(req, 200, currentStatus)
        }

        // Before calling status(), defaults to disabled.
        assertFalse(http.blobTransport.directUpload)
        assertFalse(http.blobTransport.directDownload)

        // Old backend omitting blobTransport keeps direct paths disabled.
        http.status()
        assertFalse(http.blobTransport.directUpload)
        assertFalse(http.blobTransport.directDownload)

        // New backend advertising capabilities updates negotiated transport.
        currentStatus = statusJson(
            directUpload = true,
            directDownload = true,
            maxIntentBatch = 16,
            maxDownloadBatch = 48,
            presignTtlSeconds = 180
        )
        currentStatus.put("protocol", JSONObject().put("rev", 2)).put("future", true)
        currentStatus.getJSONObject("blobTransport").put("futureMode", "next")
        http.status()
        assertTrue(http.blobTransport.directUpload)
        assertTrue(http.blobTransport.directDownload)
        assertEquals(16, http.blobTransport.maxIntentBatch)
        assertEquals(48, http.blobTransport.maxDownloadBatch)
        assertEquals(180L, http.blobTransport.presignTtlSeconds)

        // Kill switch turning it back off disables direct transport on next status().
        currentStatus = statusJson(directUpload = false, directDownload = false)
        http.status()
        assertFalse(http.blobTransport.directUpload)
        assertFalse(http.blobTransport.directDownload)
    }

    @Test
    fun batchDirectUploadHandlesDedupConflict409ConcurrencyLimitAndCommit() = runBlocking {
        val blobs = (0 until 8).map { makeWrc3Record(it) }.toMap()
        val cids = blobs.keys.toList()
        val dedupCids = setOf(cids[0], cids[1])
        val conflictCid = cids[2]
        val nowMs = 1_700_000_000_000L
        val expiresAt = Instant.ofEpochMilli(nowMs + 300_000L).toString()

        val activePuts = AtomicInteger(0)
        val maxActivePuts = AtomicInteger(0)
        val directPutCids = CopyOnWriteArrayList<String>()
        val committedCids = CopyOnWriteArrayList<String>()
        val controlPaths = CopyOnWriteArrayList<String>()
        val tokensByCid = ConcurrentHashMap<String, String>()

        val http = SyncV3Http(
            baseUrl = "https://api.watchrss.invalid",
            device = "phone",
            nowMillis = { nowMs },
            directExecute = { req ->
                assertNoWatchRssAuthHeaders(req)
                assertEquals("https", req.url.scheme)
                assertEquals("oss.watchrss.invalid", req.url.host)
                assertEquals("PUT", req.method)
                assertEquals("application/octet-stream", req.header("Content-Type"))
                assertEquals("true", req.header("x-oss-forbid-overwrite"))

                val cid = req.url.pathSegments.last().substringBefore('.')
                val raw = req.rawBody()
                assertEquals(v3Md5Base64(raw), req.header("Content-MD5"))
                assertArrayEquals(blobs[cid], raw)

                val current = activePuts.incrementAndGet()
                maxActivePuts.accumulateAndGet(current, ::maxOf)
                try {
                    Thread.sleep(40)
                } finally {
                    activePuts.decrementAndGet()
                }
                directPutCids.add(cid)
                val code = if (cid == conflictCid) 409 else 200
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message(if (code == 409) "Conflict" else "OK")
                    .header("ETag", "\"${md5Hex(raw)}\"")
                    .body(ByteArray(0).toResponseBody())
                    .build()
            }
        ) { builder ->
            val req = builder.build()
            controlPaths.add(req.syncPath)
            when (req.syncPath) {
                "status" -> jsonResponse(req, 200, statusJson(directUpload = true, directDownload = false))
                "blobs/upload-intent" -> {
                    val requested = req.jsonBody().getJSONArray("blobs").objects()
                    val items = JSONArray()
                    for ((idx, item) in requested.withIndex()) {
                        val cid = item.getString("cid")
                        val raw = checkNotNull(blobs[cid])
                        assertEquals(SyncV3BlobKind.NOTE_BODY.code, item.getInt("blobKind"))
                        assertEquals(raw.size, item.getInt("wireBytes"))
                        assertEquals(v3Md5Base64(raw), item.getString("contentMd5"))
                        if (cid in dedupCids) {
                            items.put(
                                JSONObject()
                                    .put("cid", cid)
                                    .put("status", "stored")
                                    .put("wireBytes", raw.size)
                            )
                        } else {
                            val token = "%016x".format(idx + 1)
                            tokensByCid[cid] = token
                            items.put(
                                JSONObject()
                                    .put("cid", cid)
                                    .put("status", "upload")
                                    .put("wireBytes", raw.size)
                                    .put("uploadToken", token)
                                    .put("expiresAt", expiresAt)
                                    .put(
                                        "upload",
                                        JSONObject()
                                            .put("method", "PUT")
                                            .put("url", "https://oss.watchrss.invalid/watchrss/sync3-v3c/$cid.$token.bin?x-oss-signature=sig")
                                            .put(
                                                "headers",
                                                JSONObject()
                                                    .put("Content-Type", "application/octet-stream")
                                                    .put("Content-MD5", v3Md5Base64(raw))
                                                    .put("x-oss-forbid-overwrite", "true")
                                            )
                                    )
                            )
                        }
                    }
                    jsonResponse(req, 200, JSONObject().put("items", items))
                }
                "blobs/commit" -> {
                    val requested = req.jsonBody().getJSONArray("blobs").objects()
                    val results = JSONArray()
                    for (item in requested) {
                        val cid = item.getString("cid")
                        assertEquals(tokensByCid[cid], item.getString("uploadToken"))
                        committedCids.add(cid)
                        results.put(
                            JSONObject()
                                .put("cid", cid)
                                .put("status", "stored")
                                .put("wireBytes", checkNotNull(blobs[cid]).size)
                        )
                    }
                    jsonResponse(req, 200, JSONObject().put("results", results))
                }
                else -> error("Unexpected path: ${req.syncPath}")
            }
        }

        http.status()
        assertTrue(http.uploadBlobs(library, cids, readBlob = blobs::get))

        assertEquals(listOf("status", "blobs/upload-intent", "blobs/commit"), controlPaths)
        // Deduped blobs were neither PUT nor committed; 409 blob was still committed idempotently.
        assertEquals((cids - dedupCids).toSet(), directPutCids.toSet())
        assertEquals((cids - dedupCids).toSet(), committedCids.toSet())
        assertTrue("Expected concurrent direct PUTs, maxActive=${maxActivePuts.get()}", maxActivePuts.get() in 2..4)
    }

    @Test
    fun directUploadFailureAndPartialCommitMissingFallbackToRelayButIntegrityMismatchPropagates() = runBlocking {
        val (cidIoFail, wireIoFail) = makeWrc3Record(10)
        val (cidCommitMissing, wireCommitMissing) = makeWrc3Record(11)
        val (cidOk, wireOk) = makeWrc3Record(12)
        val blobs = mapOf(cidIoFail to wireIoFail, cidCommitMissing to wireCommitMissing, cidOk to wireOk)
        val nowMs = 1_700_000_000_000L
        val expiresAt = Instant.ofEpochMilli(nowMs + 300_000L).toString()

        val relayPutCids = CopyOnWriteArrayList<String>()
        val ioFailAttempts = AtomicInteger(0)

        val http = SyncV3Http(
            baseUrl = "https://api.watchrss.invalid",
            device = "phone",
            nowMillis = { nowMs },
            directExecute = { req ->
                val cid = req.url.pathSegments.last().substringBefore('.')
                if (cid == cidIoFail) {
                    ioFailAttempts.incrementAndGet()
                    throw IOException("simulated OSS TLS failure")
                }
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(ByteArray(0).toResponseBody())
                    .build()
            }
        ) { builder ->
            val req = builder.build()
            when {
                req.syncPath == "status" -> jsonResponse(req, 200, statusJson(directUpload = true))
                req.syncPath == "blobs/upload-intent" -> {
                    val items = JSONArray()
                    for ((idx, item) in req.jsonBody().getJSONArray("blobs").objects().withIndex()) {
                        val cid = item.getString("cid")
                        val raw = checkNotNull(blobs[cid])
                        val token = "%016x".format(idx + 1)
                        items.put(
                            JSONObject()
                                .put("cid", cid)
                                .put("status", "upload")
                                .put("wireBytes", raw.size)
                                .put("uploadToken", token)
                                .put("expiresAt", expiresAt)
                                .put(
                                    "upload",
                                    JSONObject()
                                        .put("method", "PUT")
                                        .put("url", "https://oss.watchrss.invalid/watchrss/sync3-v3c/$cid.$token.bin")
                                        .put("headers", JSONObject().put("Content-Type", "application/octet-stream"))
                                )
                        )
                    }
                    jsonResponse(req, 200, JSONObject().put("items", items))
                }
                req.syncPath == "blobs/commit" -> {
                    val results = JSONArray()
                    for (item in req.jsonBody().getJSONArray("blobs").objects()) {
                        val cid = item.getString("cid")
                        if (cid == cidCommitMissing) {
                            results.put(JSONObject().put("cid", cid).put("status", "missing"))
                        } else {
                            results.put(
                                JSONObject().put("cid", cid).put("status", "stored").put("wireBytes", checkNotNull(blobs[cid]).size)
                            )
                        }
                    }
                    jsonResponse(req, 200, JSONObject().put("results", results))
                }
                req.syncPath.startsWith("blobs/") && req.method == "PUT" -> {
                    val cid = req.syncPath.substringAfter("blobs/")
                    assertArrayEquals(blobs[cid], req.rawBody())
                    relayPutCids.add(cid)
                    jsonResponse(req, 201, JSONObject().put("cid", cid).put("wireBytes", checkNotNull(blobs[cid]).size).put("created", true))
                }
                else -> error("Unexpected path: ${req.syncPath}")
            }
        }

        http.status()
        assertTrue(http.uploadBlobs(library, listOf(cidIoFail, cidCommitMissing, cidOk), readBlob = blobs::get))
        // Direct PUT retried once on IOException before falling back to relay.
        assertEquals(2, ioFailAttempts.get())
        // Both IO-failed and commit-missing blobs fell back to PUT /v3/blobs/{cid}; cidOk did not.
        assertEquals(setOf(cidIoFail, cidCommitMissing), relayPutCids.toSet())

        // 422 integrity_mismatch on commit must NOT fall back silently to relay.
        val relayOnIntegrity = AtomicInteger(0)
        val mismatchHttp = SyncV3Http(
            baseUrl = "https://api.watchrss.invalid",
            device = "phone",
            nowMillis = { nowMs },
            directExecute = { req ->
                Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(ByteArray(0).toResponseBody()).build()
            }
        ) { builder ->
            val req = builder.build()
            when {
                req.syncPath == "status" -> jsonResponse(req, 200, statusJson(directUpload = true))
                req.syncPath == "blobs/upload-intent" -> {
                    val item = req.jsonBody().getJSONArray("blobs").getJSONObject(0)
                    val cid = item.getString("cid")
                    jsonResponse(
                        req, 200, JSONObject().put(
                            "items", JSONArray().put(
                                JSONObject().put("cid", cid).put("status", "upload")
                                    .put("wireBytes", item.getInt("wireBytes"))
                                    .put("uploadToken", "0000000000000001")
                                    .put("expiresAt", expiresAt)
                                    .put("upload", JSONObject().put("method", "PUT").put("url", "https://oss.watchrss.invalid/obj").put("headers", JSONObject()))
                            )
                        )
                    )
                }
                req.syncPath == "blobs/commit" -> jsonResponse(
                    req, 422, JSONObject().put("error", JSONObject().put("code", "integrity_mismatch"))
                )
                req.syncPath.startsWith("blobs/") && req.method == "PUT" -> {
                    relayOnIntegrity.incrementAndGet()
                    jsonResponse(req, 200, JSONObject())
                }
                else -> error(req.syncPath)
            }
        }
        mismatchHttp.status()
        val error = runCatching { mismatchHttp.uploadBlobs(library, listOf(cidOk), readBlob = blobs::get) }.exceptionOrNull()
        assertTrue(error is SyncV3HttpError && error.status == 422 && error.code == "integrity_mismatch")
        assertEquals(0, relayOnIntegrity.get())

        // Non-HTTPS URL must be rejected.
        val httpUrlError = runCatching {
            http.directPut("http://oss.watchrss.invalid/insecure", emptyMap(), wireOk)
        }.exceptionOrNull()
        assertTrue(httpUrlError is SyncV3Error && httpUrlError.code == "client_response_invalid")
    }

    @Test
    fun directDownloadCachesPresignedUrlEliminatesHeadAndSupportsRange206WithMd5Etag() = runBlocking {
        // Pack a 3-chunk note body into 1 segment + 1 manifest so Range 206 hits the same segment 3 times.
        val plain = ByteArray(V3_BLOCK * 2 + 1234) { ((it * 17) and 0xff).toByte() }
        val stored = LinkedHashMap<String, ByteArray>()
        val packed = SyncV3BlobPacker.pack(
            blobCodec,
            SyncV3BlobKind.NOTE_BODY,
            1L,
            SyncV2Codec.sha(plain),
            plain.size.toLong(),
            group = 4,
            read = { index, length -> plain.copyOfRange(index * V3_BLOCK, index * V3_BLOCK + length) },
            write = { cid, bytes -> stored[cid] = bytes }
        )
        val manifestCid = packed.cid
        val segmentCid = packed.manifest.getJSONArray("segments").getJSONObject(0).getString("cid")

        var clockMs = 1_700_000_000_000L
        val downloadUrlCalls = CopyOnWriteArrayList<List<String>>()
        val headCalls = AtomicInteger(0)
        val directRanges = CopyOnWriteArrayList<String?>()

        val http = SyncV3Http(
            baseUrl = "https://api.watchrss.invalid",
            device = "phone",
            nowMillis = { clockMs },
            directExecute = { req ->
                assertNoWatchRssAuthHeaders(req)
                assertEquals("GET", req.method)
                assertEquals("https", req.url.scheme)
                val cid = req.url.pathSegments.last().substringBefore('.')
                val bytes = checkNotNull(stored[cid])
                val rangeHeader = req.header("Range")
                directRanges.add(rangeHeader)
                // Deliberately return MD5 ETag (32 hex chars != 64 hex SHA-256 cid) just like Aliyun OSS!
                val ossEtag = md5Hex(bytes)
                assertNotEquals(cid, ossEtag)
                if (rangeHeader == null) {
                    binaryResponse(req, 200, bytes, etag = ossEtag)
                } else {
                    val (start, end) = rangeHeader.removePrefix("bytes=").split('-').map(String::toInt)
                    val slice = bytes.copyOfRange(start, end + 1)
                    binaryResponse(
                        req,
                        206,
                        slice,
                        etag = ossEtag,
                        contentRange = "bytes $start-$end/${bytes.size}"
                    )
                }
            }
        ) { builder ->
            val req = builder.build()
            when {
                req.syncPath == "status" -> jsonResponse(req, 200, statusJson(directDownload = true))
                req.syncPath == "blobs/download-urls" -> {
                    val cids = req.jsonBody().getJSONArray("cids").strings()
                    downloadUrlCalls.add(cids)
                    val items = JSONArray()
                    val missing = JSONArray()
                    val exp = Instant.ofEpochMilli(clockMs + 300_000L).toString()
                    for (cid in cids) {
                        val bytes = stored[cid]
                        if (bytes == null) {
                            missing.put(cid)
                        } else {
                            items.put(
                                JSONObject()
                                    .put("cid", cid)
                                    .put("wireBytes", bytes.size)
                                    .put("mode", "direct")
                                    .put("expiresAt", exp)
                                    .put("url", "https://oss.watchrss.invalid/watchrss/sync3-v3c/$cid.0001.bin?x-oss-signature=ok")
                                    .put("headers", JSONObject())
                            )
                        }
                    }
                    jsonResponse(req, 200, JSONObject().put("items", items).put("missing", missing))
                }
                req.syncPath.startsWith("blobs/") && req.method == "HEAD" -> {
                    headCalls.incrementAndGet()
                    error("HEAD must not be called when directDownload is enabled")
                }
                else -> error("Unexpected control request: ${req.method} ${req.syncPath}")
            }
        }

        http.status()
        val reader = SyncV3BlobReader(http, blobCodec)
        val manifest = reader.manifest(library, manifestCid)
        assertEquals(3, manifest.count)
        assertEquals(0, headCalls.get())

        // Read all 3 chunks from the same segment: download-urls should be called ONLY ONCE for segmentCid!
        val reconstructed = java.io.ByteArrayOutputStream()
        for (i in 0 until manifest.count) {
            reconstructed.write(reader.plainChunk(library, manifest, i))
        }
        assertArrayEquals(plain, reconstructed.toByteArray())
        assertEquals(listOf(listOf(manifestCid), listOf(segmentCid)), downloadUrlCalls)
        assertEquals(4, directRanges.size)
        assertNull(directRanges[0])
        assertTrue(directRanges.drop(1).all { it != null && it.startsWith("bytes=") })

        // Verify cache early expiry at expiresAt - 60s:
        // At +239s (61s remaining): cache HIT -> still only 2 download-urls calls.
        clockMs += 239_000L
        reader.plainChunk(library, manifest, 0)
        assertEquals(2, downloadUrlCalls.size)

        // At +240s (60s remaining): cache EXPIRED -> re-fetches download-urls!
        clockMs += 1_000L
        reader.plainChunk(library, manifest, 1)
        assertEquals(3, downloadUrlCalls.size)
        assertEquals(listOf(segmentCid), downloadUrlCalls.last())
    }

    @Test
    fun directDownloadRefreshesOnceOn403FallsBackToRelayOnFailureAndRejectsCorruptFullBlob() = runBlocking {
        val (cid, wire) = makeWrc3Record(42)
        val range = SyncV3BlobPacker.Range(cid, 0, wire.size - 1)
        var clockMs = 1_700_000_000_000L

        // Case 1: 403 once -> refresh URL once -> succeeds on refreshed URL (no relay).
        val downloadUrlCount = AtomicInteger(0)
        val directCount = AtomicInteger(0)
        val relayCount = AtomicInteger(0)
        var directMode = "403_once"

        val http = SyncV3Http(
            baseUrl = "https://api.watchrss.invalid",
            device = "phone",
            nowMillis = { clockMs },
            directExecute = { req ->
                val attempt = directCount.incrementAndGet()
                val version = req.url.queryParameter("v")?.toInt() ?: 0
                when (directMode) {
                    "403_once" -> if (version == 1) {
                        Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(403).message("Forbidden")
                            .body(ByteArray(0).toResponseBody()).build()
                    } else {
                        binaryResponse(req, 206, wire, etag = md5Hex(wire), contentRange = "bytes 0-${wire.size - 1}/${wire.size}")
                    }
                    "403_always" -> Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(403).message("Forbidden")
                        .body(ByteArray(0).toResponseBody()).build()
                    "io_always" -> throw IOException("DNS failure attempt $attempt")
                    "corrupt_full" -> {
                        val tampered = wire.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }
                        binaryResponse(req, 200, tampered, etag = md5Hex(tampered))
                    }
                    else -> error(directMode)
                }
            }
        ) { builder ->
            val req = builder.build()
            when {
                req.syncPath == "status" -> jsonResponse(req, 200, statusJson(directDownload = true))
                req.syncPath == "blobs/download-urls" -> {
                    val v = downloadUrlCount.incrementAndGet()
                    val exp = Instant.ofEpochMilli(clockMs + 300_000L).toString()
                    val item = if (directMode == "proxy_mode") {
                        JSONObject().put("cid", cid).put("wireBytes", wire.size).put("mode", "proxy")
                    } else {
                        JSONObject().put("cid", cid).put("wireBytes", wire.size).put("mode", "direct")
                            .put("expiresAt", exp)
                            .put("url", "https://oss.watchrss.invalid/watchrss/sync3-v3c/$cid.bin?v=$v")
                            .put("headers", JSONObject())
                    }
                    jsonResponse(req, 200, JSONObject().put("items", JSONArray().put(item)).put("missing", JSONArray()))
                }
                req.syncPath == "blobs/$cid" && req.method == "GET" -> {
                    relayCount.incrementAndGet()
                    val isRange = req.header("Range") != null
                    binaryResponse(
                        req,
                        if (isRange) 206 else 200,
                        wire,
                        etag = cid,
                        contentRange = if (isRange) "bytes 0-${wire.size - 1}/${wire.size}" else null
                    )
                }
                req.syncPath == "updates" -> jsonResponse(
                    req, 409, JSONObject().put("error", JSONObject().put("code", "library_changed"))
                )
                else -> error("Unexpected: ${req.method} ${req.syncPath}")
            }
        }

        http.status()
        assertArrayEquals(wire, http.chunk(library, range))
        assertEquals(2, downloadUrlCount.get()) // initial + 1 refresh on 403
        assertEquals(2, directCount.get())
        assertEquals(0, relayCount.get())

        // Verify library_changed clears download URL cache.
        assertTrue(runCatching { http.updates(library, "0") }.exceptionOrNull() is SyncV3HttpError)
        // Next chunk fetch must call download-urls again (cache was cleared).
        downloadUrlCount.set(0)
        directCount.set(0)
        directMode = "403_always"
        assertArrayEquals(wire, http.chunk(library, range))
        assertEquals(2, downloadUrlCount.get()) // initial + max 1 refresh on 403
        assertEquals(2, directCount.get())
        assertEquals(1, relayCount.get()) // graceful fallback to relay

        // Case 3: IOException retries direct once, then gracefully falls back to relay.
        downloadUrlCount.set(0)
        directCount.set(0)
        relayCount.set(0)
        directMode = "io_always"
        assertArrayEquals(wire, http.readBlob(library, cid))
        assertEquals(1, downloadUrlCount.get())
        assertEquals(2, directCount.get())
        assertEquals(1, relayCount.get())

        // Case 4: mode == "proxy" skips direct GET and HEAD, goes straight to relay with known wireBytes.
        http.clearDownloadUrlCache()
        downloadUrlCount.set(0)
        directCount.set(0)
        relayCount.set(0)
        directMode = "proxy_mode"
        assertArrayEquals(wire, http.readBlob(library, cid))
        assertEquals(1, downloadUrlCount.get())
        assertEquals(0, directCount.get())
        assertEquals(1, relayCount.get())

        // Case 5: Tampered full blob throws client_chunk_corrupt (SHA-256 != cid) despite valid MD5 ETag.
        http.clearDownloadUrlCache()
        directMode = "corrupt_full"
        val corruptError = runCatching { http.readBlob(library, cid) }.exceptionOrNull()
        assertTrue(corruptError is SyncV3Error && corruptError.code == "client_chunk_corrupt")
    }

    @Test
    fun phoneCloudClientBareDirectHttpNeverLeaksAuthHeadersAndClearsCacheOnAccountSwitch() = runBlocking {
        val (cid, wire) = makeWrc3Record(77)
        val controlRequests = CopyOnWriteArrayList<Request>()
        val directRequests = CopyOnWriteArrayList<Request>()
        val downloadUrlCalls = AtomicInteger(0)
        val expiresAt = Instant.now().plusSeconds(300).toString()

        val controlHttp = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            controlRequests.add(req)
            assertEquals("1", req.header("X-WatchRSS-Sync-Revision"))
            // Control plane MUST have WatchRSS auth headers.
            assertEquals("Bearer secret-bearer-a", req.header("authorization") ?: req.header("Authorization"))
            assertEquals("secret-anon-key", req.header("apikey"))
            assertEquals("Bearer secret-device-token", req.header("x-watchrss-device-authorization"))
            val path = req.syncPath
            when (path) {
                "status" -> jsonResponse(req, 200, statusJson(directUpload = true, directDownload = true))
                "blobs/upload-intent" -> {
                    val item = req.jsonBody().getJSONArray("blobs").getJSONObject(0)
                    jsonResponse(
                        req, 200, JSONObject().put(
                            "items", JSONArray().put(
                                JSONObject().put("cid", item.getString("cid")).put("status", "upload")
                                    .put("wireBytes", item.getInt("wireBytes"))
                                    .put("uploadToken", "0123456789abcdef")
                                    .put("expiresAt", expiresAt)
                                    .put(
                                        "upload", JSONObject()
                                            .put("method", "PUT")
                                            .put("url", "https://oss.watchrss.invalid/watchrss/sync3-v3c/$cid.bin")
                                            .put(
                                                "headers", JSONObject()
                                                    .put("Content-Type", "application/octet-stream")
                                                    .put("Content-MD5", v3Md5Base64(wire))
                                                    .put("x-oss-forbid-overwrite", "true")
                                            )
                                    )
                            )
                        )
                    )
                }
                "blobs/commit" -> jsonResponse(
                    req, 200, JSONObject().put(
                        "results", JSONArray().put(
                            JSONObject().put("cid", cid).put("status", "stored").put("wireBytes", wire.size)
                        )
                    )
                )
                "blobs/download-urls" -> {
                    downloadUrlCalls.incrementAndGet()
                    jsonResponse(
                        req, 200, JSONObject()
                            .put(
                                "items", JSONArray().put(
                                    JSONObject().put("cid", cid).put("wireBytes", wire.size).put("mode", "direct")
                                        .put("expiresAt", expiresAt)
                                        .put("url", "https://oss.watchrss.invalid/watchrss/sync3-v3c/$cid.bin")
                                        .put("headers", JSONObject())
                                )
                            )
                            .put("missing", JSONArray())
                    )
                }
                else -> error("Unexpected control path: $path")
            }
        }.build()

        val directMockHttp = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            directRequests.add(req)
            assertNoWatchRssAuthHeaders(req)
            when (req.method) {
                "PUT" -> Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(ByteArray(0).toResponseBody()).build()
                "GET" -> binaryResponse(req, 200, wire, etag = md5Hex(wire))
                else -> error(req.method)
            }
        }.build()

        val client = PhoneCloudClient(
            environment = AccountEnvironment(
                backendBaseUrl = "https://api.watchrss.invalid",
                supabaseAnonKey = "secret-anon-key"
            ),
            deviceAccessToken = { "secret-device-token" },
            http = controlHttp,
            directHttp = directMockHttp
        ).also { it.currentDeviceId = "phone-device-1" }

        assertFalse(client.bareDirectHttp.followRedirects)
        assertFalse(client.bareDirectHttp.followSslRedirects)

        val sessionA = PhoneAccountSession(
            userId = account,
            phoneMasked = "138****0001",
            accessToken = "secret-bearer-a",
            refreshToken = "refresh-a",
            expiresAtMillis = System.currentTimeMillis() + 3_600_000L
        )
        val sessionB = PhoneAccountSession(
            userId = "22222222-3333-4444-8555-666666666666",
            phoneMasked = "138****0002",
            accessToken = "secret-bearer-a",
            refreshToken = "refresh-b",
            expiresAtMillis = System.currentTimeMillis() + 3_600_000L
        )

        val httpA = client.syncV3(sessionA)
        httpA.status()
        assertTrue(httpA.uploadBlobs(library, listOf(cid), readBlob = { if (it == cid) wire else null }))
        assertArrayEquals(wire, httpA.readBlob(library, cid))
        // Second read on a new SyncV3Http for the same session reuses PhoneCloudClient's scoped cache!
        val httpA2 = client.syncV3(sessionA)
        httpA2.observeStatus(statusJson(directUpload = true, directDownload = true))
        assertArrayEquals(wire, httpA2.readBlob(library, cid))
        assertEquals(1, downloadUrlCalls.get())
        assertEquals(3, directRequests.size) // 1 PUT + 2 GETs

        // Switching to sessionB clears sessionA's cached presigned URLs.
        client.syncV3(sessionB)
        val httpA3 = client.syncV3(sessionA)
        httpA3.observeStatus(statusJson(directUpload = true, directDownload = true))
        assertArrayEquals(wire, httpA3.readBlob(library, cid))
        assertEquals(2, downloadUrlCalls.get())

        // forgetEpoch(sessionA) also clears sessionA's cache.
        client.forgetEpoch(sessionA)
        val httpA4 = client.syncV3(sessionA)
        httpA4.observeStatus(statusJson(directUpload = true, directDownload = true))
        assertArrayEquals(wire, httpA4.readBlob(library, cid))
        assertEquals(3, downloadUrlCalls.get())
    }

    @Test
    fun engineMigrationAndRepackUseDirectUploadWhenEnabled() = runBlocking {
        val (noteCid, noteWire) = makeWrc3Record(99, SyncV3BlobKind.NOTE_BODY)
        val nowMs = 1_700_000_000_000L
        val expiresAt = Instant.ofEpochMilli(nowMs + 300_000L).toString()
        val storedBlobs = ConcurrentHashMap<String, ByteArray>()
        val directPutUrls = CopyOnWriteArrayList<String>()
        val intentCalls = AtomicInteger(0)
        val commitCalls = AtomicInteger(0)
        val relayPutCalls = AtomicInteger(0)
        val appliedOps = CopyOnWriteArrayList<JSONObject>()

        val http = SyncV3Http(
            baseUrl = "https://api.watchrss.invalid",
            device = "phone",
            nowMillis = { nowMs },
            directExecute = { req ->
                assertNoWatchRssAuthHeaders(req)
                val cid = req.url.pathSegments.last().substringBefore('.')
                val raw = req.rawBody()
                storedBlobs[cid] = raw
                directPutUrls.add(req.url.toString())
                Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(ByteArray(0).toResponseBody()).build()
            }
        ) { builder ->
            val req = builder.build()
            when (req.syncPath) {
                "bootstrap" -> jsonResponse(
                    req, 200, JSONObject().put("libraryId", library).put("snapshotSeq", appliedOps.size.toString())
                        .put("hasMore", false).put("entities", JSONArray(appliedOps))
                )
                "updates" -> jsonResponse(
                    req, 200, JSONObject().put("libraryId", library).put("nextAfter", req.url.queryParameter("after"))
                        .put("hasMore", false).put("ops", JSONArray())
                )
                "blobs/upload-intent" -> {
                    intentCalls.incrementAndGet()
                    val items = JSONArray()
                    for ((idx, item) in req.jsonBody().getJSONArray("blobs").objects().withIndex()) {
                        val cid = item.getString("cid")
                        val size = item.getInt("wireBytes")
                        if (storedBlobs.containsKey(cid)) {
                            items.put(JSONObject().put("cid", cid).put("status", "stored").put("wireBytes", size))
                        } else {
                            val token = "%016x".format(idx + 1)
                            items.put(
                                JSONObject().put("cid", cid).put("status", "upload").put("wireBytes", size)
                                    .put("uploadToken", token).put("expiresAt", expiresAt)
                                    .put(
                                        "upload", JSONObject().put("method", "PUT")
                                            .put("url", "https://oss.watchrss.invalid/watchrss/sync3-v3c/$cid.$token.bin")
                                            .put("headers", JSONObject().put("Content-Type", "application/octet-stream"))
                                    )
                            )
                        }
                    }
                    jsonResponse(req, 200, JSONObject().put("items", items))
                }
                "blobs/commit" -> {
                    commitCalls.incrementAndGet()
                    val results = JSONArray()
                    for (item in req.jsonBody().getJSONArray("blobs").objects()) {
                        val cid = item.getString("cid")
                        results.put(
                            JSONObject().put("cid", cid).put("status", "stored")
                                .put("wireBytes", checkNotNull(storedBlobs[cid]).size)
                        )
                    }
                    jsonResponse(req, 200, JSONObject().put("results", results))
                }
                "blobs/check" -> {
                    val cids = req.jsonBody().getJSONArray("cids").strings()
                    val (present, missing) = cids.partition { storedBlobs.containsKey(it) }
                    jsonResponse(
                        req, 200, JSONObject()
                            .put("present", JSONArray(present.map { JSONObject().put("cid", it) }))
                            .put("missing", JSONArray(missing))
                    )
                }
                "ops", "migration/import" -> {
                    val rows = req.jsonBody().getJSONArray("ops").objects()
                    val results = JSONArray()
                    for (op in rows) {
                        val rev = (appliedOps.size + 1).toString()
                        appliedOps.add(op.copyJson().put("revision", rev))
                        results.put(JSONObject().put("opId", op.getString("opId")).put("status", "applied").put("newVersion", rev))
                    }
                    jsonResponse(req, 200, JSONObject().put("results", results))
                }
                "status" -> jsonResponse(req, 200, statusJson(directUpload = true, directDownload = true)
                    .put("serverTimeMs", nowMs).put("migrationState", "migrating"))
                "migration/begin" -> jsonResponse(
                    req, 200, JSONObject().put("status", "granted").put("state", "precopy").put("libraryId", library)
                )
                "migration/fence" -> jsonResponse(
                    req, 200, JSONObject().put("libraryId", library).put("fenceDeadlineMs", nowMs + 120_000L)
                )
                "migration/activate" -> jsonResponse(
                    req, 200, JSONObject().put("status", "active").put("libraryId", library)
                )
                else -> {
                    if (req.syncPath.startsWith("blobs/") && req.method == "PUT") {
                        relayPutCalls.incrementAndGet()
                        val cid = req.syncPath.substringAfter("blobs/")
                        storedBlobs[cid] = req.rawBody()
                        jsonResponse(req, 201, JSONObject())
                    } else error("Unexpected path: ${req.syncPath}")
                }
            }
        }

        // 1) SyncV3Engine.round(status with directUpload=true) uploads via direct OSS.
        val noteEntity = SyncV3Entity(SyncV3EntityKey("note", "n1"), "0", hlc, JSONObject().put("noteId", "n1"))
        val noteIntent = SyncV3Intent(noteEntity, "0", references = listOf(noteCid))
        var acked = false
        val store = object : SyncV3Store {
            var cur: SyncV3Store.Cursor? = SyncV3Store.Cursor(library, "0")
            override fun cursor() = cur
            override fun invalidateLibrary() { cur = null }
            override fun adopt(library: String, after: String, entities: List<SyncV3Entity>, union: Boolean, writable: Boolean) = true
            override fun apply(library: String, after: String, entities: List<SyncV3Entity>) { cur = SyncV3Store.Cursor(library, after) }
            override fun pending() = if (acked) emptyList() else listOf(noteIntent)
            override fun dropMissingLocalBody(intent: SyncV3Intent) = Unit
            override fun acknowledge(original: SyncV3Intent, uploaded: SyncV3Entity) { acked = true }
            override fun saveConflictCopy(intent: SyncV3Intent) = Unit
            override fun blob(cid: String) = if (cid == noteCid) noteWire else null
            override fun itemTimes(channelId: String) = emptyMap<String, Long>()
        }
        val engine = SyncV3Engine(http, opCodec, store)
        assertTrue(engine.round(statusJson(directUpload = true, directDownload = true)))
        assertTrue(acked)
        assertEquals(1, intentCalls.get())
        assertEquals(1, commitCalls.get())
        assertEquals(0, relayPutCalls.get())
        assertTrue(storedBlobs.containsKey(noteCid))

        // 2) SyncV3Migration uploads fresh blobs via direct OSS when directUpload=true.
        appliedOps.clear()
        val (migCid, migWire) = makeWrc3Record(101, SyncV3BlobKind.NOTE_BODY)
        val migration = SyncV3Migration(
            http = http,
            engine = engine,
            codec = opCodec,
            input = object : SyncV3Migration.Input {
                override suspend fun preCopy(library: String) = Unit
                override suspend fun project(fence: JSONObject, version: Long) = listOf(
                    SyncV3Intent(
                        SyncV3Entity(SyncV3EntityKey("note", "n-mig"), "0", hlc, JSONObject().put("noteId", "n-mig")),
                        "0",
                        references = listOf(migCid)
                    )
                )
            },
            now = { nowMs },
            blob = { if (it == migCid) migWire else null }
        )
        assertEquals(
            "active",
            migration.drive(SyncV3Migration.Admission(true, true, true, true, 100), "head").status
        )
        assertEquals(2, intentCalls.get())
        assertEquals(2, commitCalls.get())
        assertEquals(0, relayPutCalls.get())
        assertTrue(storedBlobs.containsKey(migCid))

        // 3) SyncV3Repack uploads packed book segments & manifests via direct OSS (and checks remote-only coverCid).
        val (coverCid, coverWire) = makeWrc3Record(102, SyncV3BlobKind.ATTACHMENT)
        storedBlobs[coverCid] = coverWire
        val source = scratch.newFile()
        source.writeText(
            "{\"format\":\"watchrss-book\",\"version\":1,\"chapterCount\":1}\n" +
                "{\"chapterIndex\":1,\"title\":\"Chapter 1\",\"contentText\":\"Hello Direct OSS\"}\n"
        )
        val repack = SyncV3Repack(http, blobCodec, scratch.root) { true }
        val bookPayload = JSONObject()
            .put("legacyBody", JSONObject().put("carrierId", "11".repeat(16)))
            .put("chapterCount", 1)
            .put("coverCid", coverCid)
            .put("sourceHash", SyncV2Codec.hex(SyncV2Codec.sha(source.readBytes())))
        val book = SyncV3Entity(SyncV3EntityKey("book", "book-direct"), "2", hlc, bookPayload)
        var submittedIntent: SyncV3Intent? = null
        assertTrue(repack.run(library, 1, book, source) { submittedIntent = it })
        assertNotNull(submittedIntent)
        assertEquals(5, checkNotNull(submittedIntent).references.size) // 4 packed blobs + 1 coverCid
        assertEquals(3, intentCalls.get())
        assertEquals(3, commitCalls.get())
        assertEquals(0, relayPutCalls.get())
        assertTrue(checkNotNull(submittedIntent).references.all { storedBlobs.containsKey(it) })
    }
}

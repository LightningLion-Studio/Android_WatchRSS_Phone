package com.lightningstudio.watchrss.phone.syncv3

import com.lightningstudio.watchrss.phone.account.AccountEnvironment
import com.lightningstudio.watchrss.phone.cloud.PhoneCloudClient
import com.lightningstudio.watchrss.phone.syncv2.SyncV2Codec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class SyncV3ConcurrentBlobUploadTest {
    private val account = "11111111-2222-4333-8444-555555555555"
    private val library = "66666666-7777-4888-8999-aaaaaaaaaaaa"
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

    private fun jsonResponse(
        request: Request,
        status: Int,
        body: JSONObject,
        retryAfterSeconds: Int? = null
    ): Response = Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(status)
        .message("fixture")
        .apply { retryAfterSeconds?.let { header("Retry-After", it.toString()) } }
        .body(body.toString().toResponseBody())
        .build()

    private fun makeWrc3Record(tag: Int, kind: SyncV3BlobKind = SyncV3BlobKind.BOOK_BODY): Pair<String, ByteArray> {
        val plain = ByteArray(256) { ((tag * 37 + it) and 0xff).toByte() }
        val hash = SyncV2Codec.sha(plain)
        val identity = blobCodec.identity(kind, 1L, hash)
        val wire = blobCodec.seal(identity, 0L, plain.size.toLong(), plain.size, 1, plain)
        return v3Cid(wire) to wire
    }

    private fun statusJson(directUpload: Boolean = false): JSONObject = JSONObject()
        .put("protocolVersion", 3)
        .put("accountId", account)
        .put("libraryId", library)
        .put("headSeq", "1")
        .put("retentionFloor", "1")
        .put("activeKeyVersion", 1)
        .put("writable", true)
        .put("migrationState", "v3_ready")
        .put(
            "blobTransport",
            JSONObject()
                .put("directUpload", directUpload)
                .put("directDownload", false)
                .put("maxIntentBatch", 32)
                .put("maxDownloadBatch", 64)
                .put("presignTtlSeconds", 300)
        )

    private fun singleBookStore(
        cids: List<String>,
        readBlob: (String) -> ByteArray?,
        onAck: () -> Unit = {}
    ): SyncV3Store {
        val entity = SyncV3Entity(
            SyncV3EntityKey("book", "book-large"),
            "0",
            hlc,
            JSONObject().put("bookId", "book-large")
        )
        val intent = SyncV3Intent(entity, "0", references = cids)
        val acked = AtomicBoolean(false)
        return object : SyncV3Store {
            var cur: SyncV3Store.Cursor? = SyncV3Store.Cursor(library, "0")
            override fun cursor() = cur
            override fun invalidateLibrary() { cur = null }
            override fun adopt(library: String, after: String, entities: List<SyncV3Entity>, union: Boolean, writable: Boolean) = true
            override fun apply(library: String, after: String, entities: List<SyncV3Entity>) { cur = SyncV3Store.Cursor(library, after) }
            override fun pending() = if (acked.get()) emptyList() else listOf(intent)
            override fun dropMissingLocalBody(intent: SyncV3Intent) = Unit
            override fun acknowledge(original: SyncV3Intent, uploaded: SyncV3Entity) {
                acked.set(true)
                onAck()
            }
            override fun saveConflictCopy(intent: SyncV3Intent) = Unit
            override fun blob(cid: String): ByteArray? = readBlob(cid)
            override fun itemTimes(channelId: String) = emptyMap<String, Long>()
        }
    }

    @Test
    fun relayUploadsRunConcurrentlyUpToBoundAndOutperformSerial() = runBlocking {
        val blobCount = 16
        val perPutLatencyMs = 80L
        val blobs = (0 until blobCount).associate { makeWrc3Record(it) }
        val cids = blobs.keys.toList()

        val activePuts = AtomicInteger(0)
        val maxActivePuts = AtomicInteger(0)
        val checkCalls = AtomicInteger(0)
        val stored = ConcurrentHashMap<String, ByteArray>()

        val http = SyncV3Http(
            baseUrl = "https://api.watchrss.invalid",
            device = "phone",
            relayRetryDelayMillis = 10L
        ) { builder ->
            val req = builder.build()
            when {
                req.syncPath == "blobs/check" -> {
                    checkCalls.incrementAndGet()
                    val requested = req.jsonBody().getJSONArray("cids").strings()
                    jsonResponse(
                        req,
                        200,
                        JSONObject().put("present", JSONArray()).put("missing", JSONArray(requested))
                    )
                }
                req.syncPath.startsWith("blobs/") && req.method == "PUT" -> {
                    val cid = req.syncPath.substringAfter("blobs/")
                    val raw = req.rawBody()
                    val current = activePuts.incrementAndGet()
                    maxActivePuts.accumulateAndGet(current, ::maxOf)
                    try {
                        delay(perPutLatencyMs)
                    } finally {
                        activePuts.decrementAndGet()
                    }
                    stored[cid] = raw
                    jsonResponse(req, 201, JSONObject().put("cid", cid).put("wireBytes", raw.size).put("created", true))
                }
                else -> error("Unexpected path: ${req.method} ${req.syncPath}")
            }
        }

        val startNanos = System.nanoTime()
        assertTrue(http.uploadBlobs(library, cids, readBlob = blobs::get))
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)

        assertEquals(1, checkCalls.get())
        assertEquals(blobCount, stored.size)
        for ((cid, expected) in blobs) {
            assertArrayEquals(expected, stored[cid])
        }
        assertTrue(
            "Expected concurrent relay PUTs in 2..$MAX_CONCURRENT_BLOB_UPLOADS, got ${maxActivePuts.get()}",
            maxActivePuts.get() in 2..MAX_CONCURRENT_BLOB_UPLOADS
        )
        val serialLowerBoundMs = blobCount * perPutLatencyMs
        assertTrue(
            "Expected concurrent upload ($elapsedMs ms) to be much faster than serial ($serialLowerBoundMs ms)",
            elapsedMs < serialLowerBoundMs * 2 / 3
        )
    }

    @Test
    fun relayAndDirectUploadsReadBlobsLazilyWithinConcurrencyBound() = runBlocking {
        // 1) Relay mode: permit acquired BEFORE readBlob(), so at most MAX_CONCURRENT_BLOB_UPLOADS blobs in memory.
        val relayBlobs = (0 until 20).associate { makeWrc3Record(100 + it) }
        val relayCids = relayBlobs.keys.toList()
        val outstandingRelayReads = AtomicInteger(0)
        val maxOutstandingRelayReads = AtomicInteger(0)
        val totalRelayReads = AtomicInteger(0)

        val relayHttp = SyncV3Http(
            baseUrl = "https://api.watchrss.invalid",
            device = "phone",
            relayRetryDelayMillis = 10L
        ) { builder ->
            val req = builder.build()
            when {
                req.syncPath == "blobs/check" -> {
                    val requested = req.jsonBody().getJSONArray("cids").strings()
                    jsonResponse(req, 200, JSONObject().put("present", JSONArray()).put("missing", JSONArray(requested)))
                }
                req.syncPath.startsWith("blobs/") && req.method == "PUT" -> {
                    val cid = req.syncPath.substringAfter("blobs/")
                    val raw = req.rawBody()
                    delay(35)
                    outstandingRelayReads.decrementAndGet()
                    jsonResponse(req, 201, JSONObject().put("cid", cid).put("wireBytes", raw.size))
                }
                else -> error("Unexpected path: ${req.syncPath}")
            }
        }

        assertTrue(
            relayHttp.uploadBlobs(
                library = library,
                cids = relayCids,
                readBlob = { cid ->
                    totalRelayReads.incrementAndGet()
                    val now = outstandingRelayReads.incrementAndGet()
                    maxOutstandingRelayReads.accumulateAndGet(now, ::maxOf)
                    relayBlobs[cid]
                }
            )
        )
        assertEquals(20, totalRelayReads.get())
        assertEquals(0, outstandingRelayReads.get())
        assertTrue(
            "Expected lazy relay reads bounded to <= $MAX_CONCURRENT_BLOB_UPLOADS, got ${maxOutstandingRelayReads.get()}",
            maxOutstandingRelayReads.get() in 1..MAX_CONCURRENT_BLOB_UPLOADS
        )

        // 2) Direct OSS mode: upload phase also reads lazily per permit, never holding entire batch in RAM.
        val directBlobs = (0 until 12).associate { makeWrc3Record(200 + it) }
        val directCids = directBlobs.keys.toList()
        val nowMs = 1_700_000_000_000L
        val expiresAt = Instant.ofEpochMilli(nowMs + 300_000L).toString()
        val inUploadPhase = AtomicBoolean(false)
        val outstandingDirectReads = AtomicInteger(0)
        val maxOutstandingDirectReads = AtomicInteger(0)

        val directHttp = SyncV3Http(
            baseUrl = "https://api.watchrss.invalid",
            device = "phone",
            nowMillis = { nowMs },
            directExecute = { req ->
                delay(35)
                outstandingDirectReads.decrementAndGet()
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
            when (req.syncPath) {
                "status" -> jsonResponse(req, 200, statusJson(directUpload = true))
                "blobs/upload-intent" -> {
                    val items = JSONArray()
                    for ((idx, item) in req.jsonBody().getJSONArray("blobs").objects().withIndex()) {
                        val cid = item.getString("cid")
                        val token = "%016x".format(idx + 1)
                        items.put(
                            JSONObject()
                                .put("cid", cid)
                                .put("status", "upload")
                                .put("wireBytes", item.getInt("wireBytes"))
                                .put("uploadToken", token)
                                .put("expiresAt", expiresAt)
                                .put(
                                    "upload",
                                    JSONObject()
                                        .put("method", "PUT")
                                        .put("url", "https://oss.watchrss.invalid/watchrss/$cid.$token.bin")
                                        .put("headers", JSONObject().put("Content-Type", "application/octet-stream"))
                                )
                        )
                    }
                    inUploadPhase.set(true)
                    jsonResponse(req, 200, JSONObject().put("items", items))
                }
                "blobs/commit" -> {
                    val results = JSONArray()
                    for (item in req.jsonBody().getJSONArray("blobs").objects()) {
                        val cid = item.getString("cid")
                        results.put(
                            JSONObject().put("cid", cid).put("status", "stored")
                                .put("wireBytes", checkNotNull(directBlobs[cid]).size)
                        )
                    }
                    jsonResponse(req, 200, JSONObject().put("results", results))
                }
                else -> error("Unexpected path: ${req.syncPath}")
            }
        }

        directHttp.status()
        assertTrue(
            directHttp.uploadBlobs(
                library = library,
                cids = directCids,
                readBlob = { cid ->
                    if (inUploadPhase.get()) {
                        val now = outstandingDirectReads.incrementAndGet()
                        maxOutstandingDirectReads.accumulateAndGet(now, ::maxOf)
                    }
                    directBlobs[cid]
                }
            )
        )
        assertEquals(0, outstandingDirectReads.get())
        assertTrue(
            "Expected lazy direct reads bounded to <= $MAX_CONCURRENT_BLOB_UPLOADS, got ${maxOutstandingDirectReads.get()}",
            maxOutstandingDirectReads.get() in 1..MAX_CONCURRENT_BLOB_UPLOADS
        )
    }

    @Test
    fun rateLimit429AndQuota507FailFastCancelSiblingsAndPreventOpsSubmit() = runBlocking {
        val blobs = (0 until 12).associate { makeWrc3Record(300 + it) }
        val cids = blobs.keys.toList()
        val failingCid = cids[0]

        // Subcase A: HTTP 429 with Retry-After fails immediately (no retries), cancels siblings, skips /ops.
        val opsCalls429 = AtomicInteger(0)
        val failingCidAttempts429 = AtomicInteger(0)
        val totalStartedPuts429 = AtomicInteger(0)
        val http429 = SyncV3Http(
            baseUrl = "https://api.watchrss.invalid",
            device = "phone",
            relayRetryDelayMillis = 10L
        ) { builder ->
            val req = builder.build()
            when {
                req.syncPath == "updates" -> jsonResponse(
                    req, 200, JSONObject().put("libraryId", library).put("nextAfter", "0").put("hasMore", false).put("ops", JSONArray())
                )
                req.syncPath == "blobs/check" -> {
                    val requested = req.jsonBody().getJSONArray("cids").strings()
                    jsonResponse(req, 200, JSONObject().put("present", JSONArray()).put("missing", JSONArray(requested)))
                }
                req.syncPath.startsWith("blobs/") && req.method == "PUT" -> {
                    val cid = req.syncPath.substringAfter("blobs/")
                    totalStartedPuts429.incrementAndGet()
                    if (cid == failingCid) {
                        failingCidAttempts429.incrementAndGet()
                        jsonResponse(
                            req,
                            429,
                            JSONObject().put("error", JSONObject().put("code", "rate_limited")),
                            retryAfterSeconds = 30
                        )
                    } else {
                        delay(500)
                        jsonResponse(req, 201, JSONObject().put("cid", cid))
                    }
                }
                req.syncPath == "ops" -> {
                    opsCalls429.incrementAndGet()
                    error("POST /ops must not run when blob upload failed with 429")
                }
                else -> error("Unexpected path: ${req.syncPath}")
            }
        }

        val engine429 = SyncV3Engine(http429, opCodec, singleBookStore(cids, blobs::get))
        val err429 = runCatching { engine429.round(statusJson(directUpload = false)) }.exceptionOrNull()
        assertTrue("Expected SyncV3HttpError(429), got $err429", err429 is SyncV3HttpError && err429.status == 429)
        assertEquals(30_000L, (err429 as SyncV3HttpError).retryMillis)
        assertEquals("429 must not retry and hammer the server", 1, failingCidAttempts429.get())
        assertEquals(0, opsCalls429.get())
        assertTrue(
            "Siblings should be cancelled promptly without starting all 12 blobs, started=${totalStartedPuts429.get()}",
            totalStartedPuts429.get() <= MAX_CONCURRENT_BLOB_UPLOADS + 1
        )

        // Subcase B: HTTP 507 quota_exceeded fails immediately without retrying and prevents /ops for meta entity.
        val opsCalls507 = AtomicInteger(0)
        val failingCidAttempts507 = AtomicInteger(0)
        val http507 = SyncV3Http(
            baseUrl = "https://api.watchrss.invalid",
            device = "phone",
            relayRetryDelayMillis = 10L
        ) { builder ->
            val req = builder.build()
            when {
                req.syncPath == "updates" -> jsonResponse(
                    req, 200, JSONObject().put("libraryId", library).put("nextAfter", "0").put("hasMore", false).put("ops", JSONArray())
                )
                req.syncPath == "blobs/check" -> {
                    val requested = req.jsonBody().getJSONArray("cids").strings()
                    jsonResponse(req, 200, JSONObject().put("present", JSONArray()).put("missing", JSONArray(requested)))
                }
                req.syncPath.startsWith("blobs/") && req.method == "PUT" -> {
                    val cid = req.syncPath.substringAfter("blobs/")
                    if (cid == failingCid) {
                        failingCidAttempts507.incrementAndGet()
                        jsonResponse(
                            req,
                            507,
                            JSONObject().put("error", JSONObject().put("code", "quota_exceeded"))
                        )
                    } else {
                        delay(500)
                        jsonResponse(req, 201, JSONObject().put("cid", cid))
                    }
                }
                req.syncPath == "ops" -> {
                    opsCalls507.incrementAndGet()
                    error("POST /ops must not run when meta blobs hit 507 quota_exceeded")
                }
                else -> error("Unexpected path: ${req.syncPath}")
            }
        }

        val engine507 = SyncV3Engine(http507, opCodec, singleBookStore(cids, blobs::get))
        // SyncV3Engine catches quota_exceeded on meta plane and skips the meta batch cleanly without calling /ops.
        assertTrue(engine507.round(statusJson(directUpload = false)))
        assertEquals("507 quota_exceeded must not retry", 1, failingCidAttempts507.get())
        assertEquals(0, opsCalls507.get())
    }

    @Test
    fun transient5xxAndIoErrorRetryOnceAndSubmitOpsOnlyAfterAllBlobsUploaded() = runBlocking {
        val blobs = (0 until 8).associate { makeWrc3Record(400 + it) }
        val cids = blobs.keys.toList()
        val cid502 = cids[1]
        val cidIo = cids[5]

        val attempts = ConcurrentHashMap<String, AtomicInteger>()
        val uploaded = ConcurrentHashMap.newKeySet<String>()
        val opsCalls = AtomicInteger(0)
        val uploadedCountAtOps = AtomicInteger(-1)
        val acked = AtomicBoolean(false)

        val http = SyncV3Http(
            baseUrl = "https://api.watchrss.invalid",
            device = "phone",
            relayRetryDelayMillis = 15L
        ) { builder ->
            val req = builder.build()
            when {
                req.syncPath == "updates" -> jsonResponse(
                    req, 200, JSONObject().put("libraryId", library).put("nextAfter", "0").put("hasMore", false).put("ops", JSONArray())
                )
                req.syncPath == "blobs/check" -> {
                    val requested = req.jsonBody().getJSONArray("cids").strings()
                    jsonResponse(req, 200, JSONObject().put("present", JSONArray()).put("missing", JSONArray(requested)))
                }
                req.syncPath.startsWith("blobs/") && req.method == "PUT" -> {
                    val cid = req.syncPath.substringAfter("blobs/")
                    val attempt = attempts.computeIfAbsent(cid) { AtomicInteger(0) }.incrementAndGet()
                    if (cid == cid502 && attempt == 1) {
                        return@SyncV3Http jsonResponse(
                            req, 502, JSONObject().put("error", JSONObject().put("code", "service_unavailable"))
                        )
                    }
                    if (cid == cidIo && attempt == 1) {
                        throw IOException("transient socket reset")
                    }
                    delay(20)
                    uploaded.add(cid)
                    jsonResponse(req, 201, JSONObject().put("cid", cid))
                }
                req.syncPath == "ops" -> {
                    opsCalls.incrementAndGet()
                    uploadedCountAtOps.set(uploaded.size)
                    val ops = req.jsonBody().getJSONArray("ops").objects()
                    val results = JSONArray(ops.map { op ->
                        JSONObject().put("opId", op.getString("opId")).put("status", "applied").put("newVersion", "1")
                    })
                    jsonResponse(req, 200, JSONObject().put("results", results))
                }
                else -> error("Unexpected path: ${req.syncPath}")
            }
        }

        val engine = SyncV3Engine(http, opCodec, singleBookStore(cids, blobs::get) { acked.set(true) })
        assertTrue(engine.round(statusJson(directUpload = false)))
        assertTrue(acked.get())
        assertEquals(2, attempts[cid502]?.get())
        assertEquals(2, attempts[cidIo]?.get())
        assertEquals(1, opsCalls.get())
        assertEquals("POST /ops must only run after all 8 blobs finished uploading", 8, uploadedCountAtOps.get())
    }

    @Test
    fun coroutineCancellationAndBluetoothFenceAbortUploadsAndPreventOpsSubmit() = runBlocking {
        val blobs = (0 until 12).associate { makeWrc3Record(500 + it) }
        val cids = blobs.keys.toList()

        // Subcase A: Coroutine cancellation (matching bluetoothFence cancelling automaticJob) aborts promptly.
        val firstWaveStarted = CountDownLatch(MAX_CONCURRENT_BLOB_UPLOADS)
        val startedCountCancel = AtomicInteger(0)
        val opsCallsCancel = AtomicInteger(0)

        val cancelHttp = SyncV3Http(
            baseUrl = "https://api.watchrss.invalid",
            device = "phone",
            relayRetryDelayMillis = 10L
        ) { builder ->
            val req = builder.build()
            when {
                req.syncPath == "updates" -> jsonResponse(
                    req, 200, JSONObject().put("libraryId", library).put("nextAfter", "0").put("hasMore", false).put("ops", JSONArray())
                )
                req.syncPath == "blobs/check" -> {
                    val requested = req.jsonBody().getJSONArray("cids").strings()
                    jsonResponse(req, 200, JSONObject().put("present", JSONArray()).put("missing", JSONArray(requested)))
                }
                req.syncPath.startsWith("blobs/") && req.method == "PUT" -> {
                    startedCountCancel.incrementAndGet()
                    firstWaveStarted.countDown()
                    delay(5_000)
                    jsonResponse(req, 201, JSONObject())
                }
                req.syncPath == "ops" -> {
                    opsCallsCancel.incrementAndGet()
                    error("POST /ops must not run after cancellation")
                }
                else -> error("Unexpected path: ${req.syncPath}")
            }
        }

        val cancelEngine = SyncV3Engine(cancelHttp, opCodec, singleBookStore(cids, blobs::get))
        val job = async(Dispatchers.IO) { cancelEngine.round(statusJson(directUpload = false)) }
        assertTrue("First wave of 4 concurrent PUTs should start promptly", firstWaveStarted.await(3, TimeUnit.SECONDS))
        val cancelStartNanos = System.nanoTime()
        job.cancel(CancellationException("foreground Bluetooth sync"))
        val cancelErr = runCatching { job.await() }.exceptionOrNull()
        val cancelElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - cancelStartNanos)

        assertTrue("Expected CancellationException, got $cancelErr", cancelErr is CancellationException)
        assertTrue("Cancellation should abort promptly, took $cancelElapsedMs ms", cancelElapsedMs < 1_000L)
        assertEquals(0, opsCallsCancel.get())
        assertEquals(MAX_CONCURRENT_BLOB_UPLOADS, startedCountCancel.get())

        // Subcase B: canContinue() flipping to false mid-upload stops remaining blobs and prevents /ops.
        val allowContinue = AtomicBoolean(true)
        val completedPutsFence = AtomicInteger(0)
        val startedPutsFence = AtomicInteger(0)
        val opsCallsFence = AtomicInteger(0)

        val fenceHttp = SyncV3Http(
            baseUrl = "https://api.watchrss.invalid",
            device = "phone",
            relayRetryDelayMillis = 10L
        ) { builder ->
            val req = builder.build()
            when {
                req.syncPath == "updates" -> jsonResponse(
                    req, 200, JSONObject().put("libraryId", library).put("nextAfter", "0").put("hasMore", false).put("ops", JSONArray())
                )
                req.syncPath == "blobs/check" -> {
                    val requested = req.jsonBody().getJSONArray("cids").strings()
                    jsonResponse(req, 200, JSONObject().put("present", JSONArray()).put("missing", JSONArray(requested)))
                }
                req.syncPath.startsWith("blobs/") && req.method == "PUT" -> {
                    startedPutsFence.incrementAndGet()
                    delay(40)
                    if (completedPutsFence.incrementAndGet() >= 1) {
                        allowContinue.set(false)
                    }
                    jsonResponse(req, 201, JSONObject())
                }
                req.syncPath == "ops" -> {
                    opsCallsFence.incrementAndGet()
                    error("POST /ops must not run when bluetoothFence/canContinue stopped upload")
                }
                else -> error("Unexpected path: ${req.syncPath}")
            }
        }

        val fenceEngine = SyncV3Engine(
            fenceHttp,
            opCodec,
            singleBookStore(cids, blobs::get),
            canContinue = allowContinue::get
        )
        val fenceErr = runCatching { fenceEngine.round(statusJson(directUpload = false)) }.exceptionOrNull()
        assertNotNull(fenceErr)
        assertTrue("Expected CancellationException when upload stopped, got $fenceErr", fenceErr is CancellationException)
        assertEquals(0, opsCallsFence.get())
        assertTrue(
            "Remaining queued blobs must not start after fence tripped, started=${startedPutsFence.get()}",
            startedPutsFence.get() < cids.size
        )
    }

    @Test
    fun phoneCloudClientConfiguresOkHttpDispatcherForConcurrentBlobUploads() {
        val client = PhoneCloudClient(
            environment = AccountEnvironment(
                backendBaseUrl = "https://api.watchrss.invalid",
                supabaseAnonKey = "test-anon-key"
            )
        )
        assertTrue(
            "Control OkHttp maxRequestsPerHost must be >= 6 for 4 concurrent PUTs + headroom, got ${client.controlHttpDispatcher.maxRequestsPerHost}",
            client.controlHttpDispatcher.maxRequestsPerHost >= 6
        )
        assertTrue(
            "Direct OkHttp maxRequestsPerHost must be >= 6 for 4 concurrent PUTs + headroom, got ${client.bareDirectHttp.dispatcher.maxRequestsPerHost}",
            client.bareDirectHttp.dispatcher.maxRequestsPerHost >= 6
        )
    }
}

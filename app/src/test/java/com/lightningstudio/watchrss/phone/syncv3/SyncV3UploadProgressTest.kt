package com.lightningstudio.watchrss.phone.syncv3

import com.lightningstudio.watchrss.phone.offline.OfflineDownloadState
import com.lightningstudio.watchrss.phone.offline.OfflineItemKey
import com.lightningstudio.watchrss.phone.syncv2.SyncV2Codec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class SyncV3UploadProgressTest {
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

    private fun jsonResponse(request: Request, status: Int, body: JSONObject): Response = Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(status)
        .message("fixture")
        .body(body.toString().toResponseBody())
        .build()

    private fun makeWrc3Record(tag: Int, kind: SyncV3BlobKind = SyncV3BlobKind.BOOK_BODY): Pair<String, ByteArray> {
        val plain = ByteArray(256) { ((tag * 41 + it) and 0xff).toByte() }
        val hash = SyncV2Codec.sha(plain)
        val identity = blobCodec.identity(kind, 1L, hash)
        val wire = blobCodec.seal(identity, 0L, plain.size.toLong(), plain.size, 1, plain)
        return v3Cid(wire) to wire
    }

    private fun statusJson(directUpload: Boolean): JSONObject = JSONObject()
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

    private fun singleIntentStore(
        intent: SyncV3Intent,
        readBlob: (String) -> ByteArray?,
        onAck: () -> Unit = {}
    ): SyncV3Store {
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
    fun relayBookUploadReportsDeterministicProgressAndClearsAfterOpsCommit() = runBlocking {
        val bookId = "book-upload-1"
        val sourceUrl = "https://watchrss.local/import-txt-novel/$bookId"
        val (cid1, wire1) = makeWrc3Record(1)
        val (cid2, wire2) = makeWrc3Record(2)
        val blobs = mapOf(cid1 to wire1, cid2 to wire2)
        val intent = SyncV3Intent(
            entity = SyncV3Entity(
                key = SyncV3EntityKey("book", bookId),
                version = "0",
                hlc = hlc,
                payload = JSONObject().put("bookId", bookId).put("sourceUrl", sourceUrl)
            ),
            expectedVersion = "0",
            references = listOf(cid1, cid2)
        )

        val tracker = SyncV3UploadProgressTracker()
        val observedBookStates = Collections.synchronizedList(mutableListOf<OfflineDownloadState?>())
        val observedSourceStates = Collections.synchronizedList(mutableListOf<OfflineDownloadState?>())
        val bookKey = OfflineItemKey.book(bookId)
        val sourceKey = OfflineItemKey.source(sourceUrl)
        val cid1Finished = CompletableDeferred<Unit>()
        val allowCid2Finish = CompletableDeferred<Unit>()
        var stateAtOpsCommit: OfflineDownloadState? = null

        val collector = launch(Dispatchers.Unconfined) {
            tracker.states.collect { map ->
                val b = map[bookKey]
                val s = map[sourceKey]
                if (observedBookStates.isEmpty() || observedBookStates.last() != b) {
                    observedBookStates.add(b)
                }
                if (observedSourceStates.isEmpty() || observedSourceStates.last() != s) {
                    observedSourceStates.add(s)
                }
            }
        }

        val http = SyncV3Http(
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
                    if (cid == cid2) {
                        cid1Finished.await()
                        allowCid2Finish.await()
                    }
                    jsonResponse(req, 201, JSONObject().put("cid", cid))
                }
                req.syncPath == "ops" -> {
                    stateAtOpsCommit = tracker.states.value[bookKey]
                    val ops = req.jsonBody().getJSONArray("ops").objects()
                    val results = JSONArray(ops.map { op ->
                        JSONObject().put("opId", op.getString("opId")).put("status", "applied").put("newVersion", "1")
                    })
                    jsonResponse(req, 200, JSONObject().put("results", results))
                }
                else -> error("Unexpected path: ${req.method} ${req.syncPath}")
            }
        }

        val acked = AtomicBoolean(false)
        val engine = SyncV3Engine(
            http = http,
            codec = opCodec,
            store = singleIntentStore(intent, blobs::get) { acked.set(true) },
            uploadProgress = tracker
        )

        val roundJob = async(Dispatchers.IO) { engine.round(statusJson(directUpload = false)) }
        // Wait until cid1 finishes and tracker reflects 0.5f before letting cid2 complete
        val deadline = System.currentTimeMillis() + 5_000L
        while (tracker.states.value[bookKey] != OfflineDownloadState.Uploading(0.5f) && System.currentTimeMillis() < deadline) {
            delay(10)
        }
        assertEquals(OfflineDownloadState.Uploading(0.5f), tracker.states.value[bookKey])
        assertEquals(OfflineDownloadState.Uploading(0.5f), tracker.states.value[sourceKey])
        cid1Finished.complete(Unit)
        allowCid2Finish.complete(Unit)

        assertTrue(roundJob.await())
        collector.cancel()

        assertTrue(acked.get())
        assertEquals(OfflineDownloadState.Uploading(1f), stateAtOpsCommit)
        assertTrue("Upload states must clear after ops commit", tracker.states.value.isEmpty())
        assertEquals(
            listOf(
                null,
                OfflineDownloadState.Uploading(0f),
                OfflineDownloadState.Uploading(0.5f),
                OfflineDownloadState.Uploading(1f),
                null
            ),
            observedBookStates
        )
        assertEquals(observedBookStates, observedSourceStates)
    }

    @Test
    fun directOssBookmarkUploadReportsProgressAndClearsAfterOpsCommit() = runBlocking {
        val articleId = "art-upload-1"
        val bookmarkId = "bm-upload-1"
        val (cid1, wire1) = makeWrc3Record(11, SyncV3BlobKind.RSS_BODY)
        val (cid2, wire2) = makeWrc3Record(12, SyncV3BlobKind.RSS_BODY)
        val blobs = mapOf(cid1 to wire1, cid2 to wire2)
        val intent = SyncV3Intent(
            entity = SyncV3Entity(
                key = SyncV3EntityKey("bookmark", bookmarkId),
                version = "0",
                hlc = hlc,
                payload = JSONObject().put("bookmarkId", bookmarkId).put("articleId", articleId)
            ),
            expectedVersion = "0",
            references = listOf(cid1, cid2)
        )

        val tracker = SyncV3UploadProgressTracker()
        val articleKey = OfflineItemKey.article(articleId)
        val observed = Collections.synchronizedList(mutableListOf<OfflineDownloadState?>())
        val collector = launch(Dispatchers.Unconfined) {
            tracker.states.collect { map ->
                val state = map[articleKey]
                if (observed.isEmpty() || observed.last() != state) {
                    observed.add(state)
                }
            }
        }

        val nowMs = 1_700_000_000_000L
        val expiresAt = Instant.ofEpochMilli(nowMs + 300_000L).toString()
        val firstPutDone = CompletableDeferred<Unit>()
        val putOrder = AtomicInteger(0)

        val http = SyncV3Http(
            baseUrl = "https://api.watchrss.invalid",
            device = "phone",
            nowMillis = { nowMs },
            directExecute = { req ->
                val seq = putOrder.incrementAndGet()
                if (seq == 2) {
                    firstPutDone.await()
                    delay(20)
                }
                val resp = Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(ByteArray(0).toResponseBody())
                    .build()
                if (seq == 1) {
                    firstPutDone.complete(Unit)
                }
                resp
            }
        ) { builder ->
            val req = builder.build()
            when (req.syncPath) {
                "updates" -> jsonResponse(
                    req, 200, JSONObject().put("libraryId", library).put("nextAfter", "0").put("hasMore", false).put("ops", JSONArray())
                )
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
                    jsonResponse(req, 200, JSONObject().put("items", items))
                }
                "blobs/commit" -> {
                    val results = JSONArray()
                    for (item in req.jsonBody().getJSONArray("blobs").objects()) {
                        val cid = item.getString("cid")
                        results.put(
                            JSONObject().put("cid", cid).put("status", "stored")
                                .put("wireBytes", checkNotNull(blobs[cid]).size)
                        )
                    }
                    jsonResponse(req, 200, JSONObject().put("results", results))
                }
                "ops" -> {
                    val ops = req.jsonBody().getJSONArray("ops").objects()
                    val results = JSONArray(ops.map { op ->
                        JSONObject().put("opId", op.getString("opId")).put("status", "applied").put("newVersion", "1")
                    })
                    jsonResponse(req, 200, JSONObject().put("results", results))
                }
                else -> error("Unexpected path: ${req.syncPath}")
            }
        }

        val engine = SyncV3Engine(
            http = http,
            codec = opCodec,
            store = singleIntentStore(intent, blobs::get),
            uploadProgress = tracker
        )

        assertTrue(engine.round(statusJson(directUpload = true)))
        collector.cancel()

        assertNull(tracker.states.value[articleKey])
        assertEquals(
            listOf(
                null,
                OfflineDownloadState.Uploading(0f),
                OfflineDownloadState.Uploading(0.5f),
                OfflineDownloadState.Uploading(1f),
                null
            ),
            observed
        )
    }

    @Test
    fun uploadFailureClearsUploadingStateWithoutGettingStuck() = runBlocking {
        val bookId = "book-fail-1"
        val sourceUrl = "https://watchrss.local/import-txt-novel/$bookId"
        val (cid1, wire1) = makeWrc3Record(21)
        val (cid2, wire2) = makeWrc3Record(22)
        val blobs = mapOf(cid1 to wire1, cid2 to wire2)
        val intent = SyncV3Intent(
            entity = SyncV3Entity(
                key = SyncV3EntityKey("book", bookId),
                version = "0",
                hlc = hlc,
                payload = JSONObject().put("bookId", bookId).put("sourceUrl", sourceUrl)
            ),
            expectedVersion = "0",
            references = listOf(cid1, cid2)
        )

        val tracker = SyncV3UploadProgressTracker()
        val cid1Done = CompletableDeferred<Unit>()
        var sawHalfProgress = false

        val http = SyncV3Http(
            baseUrl = "https://api.watchrss.invalid",
            device = "phone",
            relayRetryDelayMillis = 5L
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
                    if (cid == cid1) {
                        val resp = jsonResponse(req, 201, JSONObject().put("cid", cid))
                        cid1Done.complete(Unit)
                        resp
                    } else {
                        cid1Done.await()
                        delay(20)
                        sawHalfProgress = tracker.states.value[OfflineItemKey.book(bookId)] == OfflineDownloadState.Uploading(0.5f)
                        jsonResponse(req, 429, JSONObject().put("error", JSONObject().put("code", "rate_limited")))
                    }
                }
                else -> error("Unexpected path: ${req.syncPath}")
            }
        }

        val engine = SyncV3Engine(
            http = http,
            codec = opCodec,
            store = singleIntentStore(intent, blobs::get),
            uploadProgress = tracker
        )

        val err = runCatching { engine.round(statusJson(directUpload = false)) }.exceptionOrNull()
        assertTrue("Expected SyncV3HttpError(429), got $err", err is SyncV3HttpError && err.status == 429)
        assertTrue("Expected 0.5f progress to be observed before failure", sawHalfProgress)
        assertTrue("Uploading badge must clear cleanly on failure", tracker.states.value.isEmpty())
    }

    @Test
    fun uploadCancellationClearsUploadingStateWithoutGettingStuck() = runBlocking {
        val bookId = "book-cancel-1"
        val sourceUrl = "https://watchrss.local/import-txt-novel/$bookId"
        val (cid1, wire1) = makeWrc3Record(31)
        val (cid2, wire2) = makeWrc3Record(32)
        val blobs = mapOf(cid1 to wire1, cid2 to wire2)
        val intent = SyncV3Intent(
            entity = SyncV3Entity(
                key = SyncV3EntityKey("book", bookId),
                version = "0",
                hlc = hlc,
                payload = JSONObject().put("bookId", bookId).put("sourceUrl", sourceUrl)
            ),
            expectedVersion = "0",
            references = listOf(cid1, cid2)
        )

        val tracker = SyncV3UploadProgressTracker()
        val cid2Started = CountDownLatch(1)

        val http = SyncV3Http(
            baseUrl = "https://api.watchrss.invalid",
            device = "phone",
            relayRetryDelayMillis = 5L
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
                    if (cid == cid1) {
                        jsonResponse(req, 201, JSONObject().put("cid", cid))
                    } else {
                        cid2Started.countDown()
                        delay(5_000)
                        jsonResponse(req, 201, JSONObject().put("cid", cid))
                    }
                }
                else -> error("Unexpected path: ${req.syncPath}")
            }
        }

        val engine = SyncV3Engine(
            http = http,
            codec = opCodec,
            store = singleIntentStore(intent, blobs::get),
            uploadProgress = tracker
        )

        val job = async(Dispatchers.IO) { engine.round(statusJson(directUpload = false)) }
        assertTrue(cid2Started.await(3, TimeUnit.SECONDS))
        // Wait briefly for cid1 completion to update tracker
        val deadline = System.currentTimeMillis() + 3_000L
        while (tracker.states.value[OfflineItemKey.book(bookId)] != OfflineDownloadState.Uploading(0.5f) &&
            System.currentTimeMillis() < deadline
        ) {
            delay(10)
        }
        assertEquals(OfflineDownloadState.Uploading(0.5f), tracker.states.value[OfflineItemKey.book(bookId)])

        job.cancel(CancellationException("user_cancelled"))
        val err = runCatching { job.await() }.exceptionOrNull()
        assertTrue("Expected CancellationException, got $err", err is CancellationException)
        assertTrue("Uploading badge must clear cleanly on cancellation", tracker.states.value.isEmpty())
    }
}

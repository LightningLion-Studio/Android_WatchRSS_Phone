package com.lightningstudio.watchrss.phone.syncv3

import com.lightningstudio.watchrss.phone.syncv2.SyncV2Codec
import kotlinx.coroutines.runBlocking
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

class SyncV3WorkflowTest {
    @get:Rule val scratch = TemporaryFolder()
    private val library = "66666666-7777-4888-8999-aaaaaaaaaaaa"
    private val keys = SyncV3Keys("11111111-2222-4333-8444-555555555555") { ByteArray(32) { 42 } }
    private val codec = SyncV3OpCodec(keys)
    private val hlc = "1735689600000-0000-phone"

    private fun http(respond: (Request) -> Pair<Int, JSONObject>) = SyncV3Http("https://example.invalid", "phone") { builder ->
        val request = builder.build()
        assertEquals("1", request.header("X-WatchRSS-Sync-Revision"))
        assertEquals("3", request.header("X-WatchRSS-Sync-Capability"))
        assertEquals("phone", request.header("X-WatchRSS-Device-Id"))
        val (status, body) = respond(request)
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("fixture")
            .body(body.toString().toResponseBody()).build()
    }

    private fun fencedStatus(version: Long = 1) = JSONObject().put("serverTimeMs", 1000L)
        .put("migrationState", "migrating").put("libraryId", library).put("activeKeyVersion", version)

    private val Request.path get() = url.encodedPath.removePrefix("/functions/v1/sync/v3/")
    private fun Request.json() = Buffer().let {
        checkNotNull(body).writeTo(it)
        JSONObject(it.readUtf8())
    }

    private class State : SyncV3Store {
        var cursor: SyncV3Store.Cursor? = null
        var adopts = 0
        var ack: SyncV3Entity? = null
        override fun cursor() = cursor
        override fun invalidateLibrary() { cursor = null }
        override fun adopt(library: String, after: String, entities: List<SyncV3Entity>, union: Boolean, writable: Boolean): Boolean {
            cursor = SyncV3Store.Cursor(library, after)
            adopts++
            return true
        }
        override fun apply(library: String, after: String, entities: List<SyncV3Entity>) {
            cursor = SyncV3Store.Cursor(library, after)
        }
        override fun pending() = emptyList<SyncV3Intent>()
        override fun dropMissingLocalBody(intent: SyncV3Intent) = error("unexpected drop")
        override fun acknowledge(original: SyncV3Intent, uploaded: SyncV3Entity) { ack = uploaded }
        override fun saveConflictCopy(intent: SyncV3Intent) = error("unexpected copy")
        override fun blob(cid: String): ByteArray? = null
        override fun itemTimes(channelId: String) = emptyMap<String, Long>()
    }

    @Test fun bluetoothReusesCachedRecordsAndSkipsBitmapHits() {
        val phoneRx = java.io.PipedInputStream(131072)
        val watchTx = java.io.PipedOutputStream(phoneRx)
        val watchRx = java.io.PipedInputStream(131072)
        val phoneTx = java.io.PipedOutputStream(watchRx)
        val blobCodec = SyncV3BlobCodec(keys)
        val first = ByteArray(V3_BLOCK) { 3 }
        val last = byteArrayOf(5, 7)
        val identity = blobCodec.identity(SyncV3BlobKind.BOOK_BODY, 1, SyncV2Codec.sha(first + last))
        val fullSize = (first.size + last.size).toLong()
        val record = blobCodec.seal(identity, 0, fullSize, first.size, 0, first)
        val blobId = SyncV2Codec.hex(identity.id)
        val sender = SyncV3Bluetooth.Sender(phoneRx, phoneTx)
        val watches = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            val watch = watches.submit {
                fun readControl(stream: Int): JSONObject {
                    val frame = SyncV3Bluetooth.read(watchRx)
                    assertEquals(SyncV3Bluetooth.CONTROL, frame.type)
                    assertEquals(stream, frame.stream)
                    return JSONObject(String(frame.payload, Charsets.UTF_8))
                }
                fun control(stream: Int, value: JSONObject) = SyncV3Bluetooth.write(watchTx,
                    SyncV3Bluetooth.Frame(SyncV3Bluetooth.CONTROL, 0, stream, jsonBytes(value)))
                val hello = readControl(0)
                val nonce = "ac".repeat(16)
                val session = hello.getString("sessionId")
                val phoneNonce = hello.getString("nonce")
                control(0, hello.copyJson().put("deviceId", "watch").put("nonce", nonce))
                assertEquals(SyncV2Codec.b64(SyncV3Bluetooth.proof(keys, 1, session, "phone", "watch",
                    phoneNonce, nonce)), readControl(0).getString("proof"))
                control(0, JSONObject().put("action", "AUTH_PROOF").put("proof",
                    SyncV2Codec.b64(SyncV3Bluetooth.proof(keys, 1, session, "watch", "phone", nonce, phoneNonce))))
                assertEquals(blobId, readControl(1).getString("blobId"))
                control(1, JSONObject().put("action", "v3.haveChunksAck").put("presentBitmap",
                    SyncV2Codec.b64(byteArrayOf(2))))
                val chunk = SyncV3Bluetooth.read(watchRx)
                assertEquals(1, chunk.flags)
                assertEquals(65616, record.size)
                assertArrayEquals(record, chunk.payload.copyOfRange(36, chunk.payload.size))
                val ack = java.nio.ByteBuffer.allocate(16).putInt(7).putInt(0).putInt(0).putInt(1).array()
                SyncV3Bluetooth.write(watchTx, SyncV3Bluetooth.Frame(SyncV3Bluetooth.ACK, 0, 1, ack))
            }
            val phone = java.util.concurrent.Executors.newSingleThreadExecutor()
            try {
                val sent = phone.submit<Int> {
                    sender.authenticate(keys, 1, "phone", "watch")
                    runBlocking { sender.send(blobId, 2, 0..1, 7, 1) { index -> assertEquals(0, index); record } }
                }
                watch.get(5, java.util.concurrent.TimeUnit.SECONDS)
                assertEquals(1, sent.get(5, java.util.concurrent.TimeUnit.SECONDS))
            } finally {
                phone.shutdownNow()
            }
        } finally {
            watches.shutdownNow()
            phoneRx.close()
            watchRx.close()
            phoneTx.close()
            watchTx.close()
        }
        assertFalse(SyncV3Bluetooth.supported(JSONObject().put("supportsBookSyncV1", true)))
        assertTrue(SyncV3Bluetooth.supported(JSONObject().put("syncV3", SyncV3Bluetooth.capability())))
        assertFalse(SyncV3Bluetooth.supported(JSONObject().put("syncV3", SyncV3Bluetooth.capability().put("maxChunkWireBytes", 65536))))
    }

    private fun track(value: String) = JSONObject().put("migrationState", value)

    @Test fun readOnlyWithoutLibrarySkipsBothProvisionAndV2Fallback() = runBlocking {
        val client = http { request ->
            assertEquals("status", request.path)
            200 to track("no_library").put("writable", false)
        }
        val router = SyncV3DualTrack(client, { error("v2 invoked") }, { error("v3 invoked") }, { error("migration invoked") },
            accountWritable = false)
        assertEquals(SyncV3Track.NO_LIBRARY_READ_ONLY, router.round())
    }

    @Test fun writableAccountProvisionsEvenThoughNoLibraryStatusIsNotWritable() = runBlocking {
        var provisioned = false
        var synced = false
        val client = http { request ->
            200 to when (request.path) {
                "status" -> if (provisioned) track("v3_ready").put("writable", true)
                    else track("no_library").put("writable", false)
                "provision" -> {
                    provisioned = true
                    JSONObject().put("status", "active")
                }
                else -> error(request.path)
            }
        }
        val router = SyncV3DualTrack(client, { error("v2 invoked") }, { synced = true }, { error("migration invoked") },
            accountWritable = true)
        assertEquals(SyncV3Track.V3, router.round())
        assertTrue(provisioned && synced)
    }

    @Test fun writableNoLibrarySkipsProvisionWhenSync3FeatureDisabled() = runBlocking {
        val paths = mutableListOf<String>()
        var v2Runs = 0
        val client = http { request ->
            paths.add(request.path)
            200 to when (request.path) {
                "status" -> track("no_library").put("writable", false)
                "provision" -> error("provision invoked while sync3_v1 is disabled")
                else -> error(request.path)
            }
        }
        val flag = com.lightningstudio.watchrss.phone.features.FeatureRegistry.sync3
        val disabledConfig = com.lightningstudio.watchrss.phone.rollout.parseClientConfig(
            JSONObject().put("configVersion", 1).put("ttlSeconds", 10).put("features",
                JSONObject().put("sync3_v1", JSONObject().put("percent", 0)
                    .put("salt", "test").put("minAppVersionCode", 0))))
        val sync3Enabled = com.lightningstudio.watchrss.phone.features.FeatureRolloutPolicy.decide(
            disabledConfig.rollout(flag), "install", true, 1, null
        ).enabled
        assertFalse(sync3Enabled)
        val router = SyncV3DualTrack(
            client,
            v2 = { v2Runs++ },
            v3 = { error("v3 invoked") },
            migrate = { error("migration invoked") },
            allowProvision = { sync3Enabled },
            accountWritable = true
        )
        assertEquals(SyncV3Track.V2, router.round())
        assertEquals(1, v2Runs)
        assertEquals(listOf("status"), paths)
    }

    @Test fun trackUsesV2UntilActivationAndNeverUsesItDuringFence() = runBlocking {
        var state = "not_started"
        val client = http { request -> assertEquals("status", request.path); 200 to track(state) }
        val calls = mutableListOf<String>()
        val router = SyncV3DualTrack(client, { calls.add("v2") }, { calls.add("v3") }, { false })
        assertEquals(SyncV3Track.V2, router.round())
        state = "migrating"
        assertEquals(SyncV3Track.FENCED, router.round())
        state = "v3_ready"
        assertEquals(SyncV3Track.V3, router.round())
        assertEquals(listOf("v2", "v3"), calls)
    }

    @Test fun upgradeRequiredDoesNotFallBackToV2() = runBlocking {
        val client = http { 426 to JSONObject().put("error", JSONObject().put("code", "protocol_upgrade_required")) }
        val router = SyncV3DualTrack(client, { error("v2 invoked") }, { error("v3 invoked") }, { false })
        try {
            router.round()
            fail("426 accepted")
        } catch (error: SyncV3HttpError) {
            assertEquals(426, error.status)
            assertTrue(com.lightningstudio.watchrss.phone.cloud.serverRequiresCloudClientUpgrade(error))
        }
    }

    @Test fun expiredCursorBootstrapsThenPatchesFromSnapshotBoundary() = runBlocking {
        val called = mutableListOf<String>()
        val client = http { request ->
            assertEquals(library, request.header("X-WatchRSS-Library-Id"))
            called.add(request.path + ":" + request.url.encodedQuery.orEmpty())
            when {
                request.url.queryParameter("after") == "4" ->
                    410 to JSONObject().put("error", JSONObject().put("code", "cursor_expired"))
                request.path == "bootstrap" -> 200 to JSONObject().put("libraryId", library)
                    .put("snapshotSeq", "12").put("hasMore", false).put("entities", JSONArray())
                request.url.queryParameter("after") == "12" -> 200 to JSONObject().put("libraryId", library)
                    .put("nextAfter", "13").put("hasMore", false).put("ops", JSONArray())
                else -> error(request.url)
            }
        }
        val store = State().apply { cursor = SyncV3Store.Cursor(library, "4") }
        SyncV3Engine(client, codec, store).round(track("v3_ready").put("libraryId", library)
            .put("activeKeyVersion", 1).put("writable", false))
        assertEquals(1, store.adopts)
        assertEquals("13", store.cursor?.after)
        assertEquals(listOf("updates:after=4", "bootstrap:", "updates:after=12"), called)
    }

    @Test fun repeatedConflictsRetainExtensionsFromPreviousAttempts() = runBlocking {
        val store = State()
        var calls = 0
        val client = http { request ->
            val op = request.json().getJSONArray("ops").getJSONObject(0)
            val result = JSONObject().put("opId", op.getString("opId"))
            calls++
            if (calls <= 2) {
                val payload = JSONObject().put("folderId", "id").put("name", "remote").put("xx", calls)
                if (calls == 1) payload.put("yy", JSONArray("[3,2,1]"))
                val remote = codec.seal("folder", "id", 1, "1735689500000-0000-watch", payload)
                    .put("revision", calls.toString()).put("deleted", false)
                result.put("status", "conflict").put("currentVersion", calls.toString()).put("latestEntity", remote)
            } else {
                val sent = codec.open(op)
                assertEquals("local", sent.getString("name"))
                assertEquals(2, sent.getInt("xx"))
                assertEquals("[3,2,1]", sent.getJSONArray("yy").toString())
                result.put("status", "applied").put("newVersion", "3")
            }
            200 to JSONObject().put("results", JSONArray().put(result))
        }
        val local = JSONObject().put("folderId", "id").put("name", "local")
        val entity = SyncV3Entity(SyncV3EntityKey("folder", "id"), "0", hlc, local)
        SyncV3Engine(client, codec, store).submit(library, 1, SyncV3Intent(entity, "0"))
        assertEquals(3, calls)
    }

    @Test fun missingConflictEntityResetsExpectedVersion() = runBlocking {
        val expected = mutableListOf<String>()
        val client = http { request ->
            assertEquals("ops", request.path)
            val op = request.json().getJSONArray("ops").getJSONObject(0)
            expected.add(op.getString("expectedVersion"))
            val result = JSONObject().put("opId", op.getString("opId"))
            if (expected.size == 1) result.put("status", "conflict").put("currentVersion", "0")
                .put("latestEntity", JSONObject.NULL)
            else result.put("status", "applied").put("newVersion", "1")
            200 to JSONObject().put("results", JSONArray(listOf(result)))
        }
        val store = State()
        val entity = SyncV3Entity(SyncV3EntityKey("book", "book-1"), "3", hlc, JSONObject().put("title", "title"))
        SyncV3Engine(client, codec, store).submit(library, 1, SyncV3Intent(entity, "3"))
        assertEquals(listOf("3", "0"), expected)
        assertEquals("1", store.ack?.version)
    }

    @Test fun admissionAndMigrationPrecopyUseElectedLibrary() = runBlocking {
        val paths = mutableListOf<String>()
        val client = http { request ->
            paths.add(request.path)
            if (request.path in setOf("migration/begin", "status")) {
                assertEquals("1", request.header("X-WatchRSS-Migration-Integrity"))
            }
            if (request.path.startsWith("migration/") && request.path != "migration/begin") {
                assertEquals(library, request.header("X-WatchRSS-Library-Id"))
                assertEquals("7", request.header("X-WatchRSS-Migration-Attempt"))
            }
            200 to when (request.path) {
                "migration/begin" -> JSONObject().put("status", "granted").put("libraryId", library).put("state", "precopy").put("attempt", 7)
                "status" -> fencedStatus()
                "migration/fence" -> JSONObject().put("libraryId", library).put("fenceDeadlineMs", 999_999)
                "bootstrap" -> JSONObject().put("libraryId", library).put("snapshotSeq", "0").put("entities", JSONArray())
                    .put("hasMore", false)
                "migration/activate" -> {
                    assertEquals(0, request.json().getJSONObject("expected").getInt("refs"))
                    JSONObject().put("status", "active").put("libraryId", library)
                }
                else -> error(request.path)
            }
        }
        var copied: String? = null
        val engine = SyncV3Engine(client, codec, State())
        val driver = SyncV3Migration(client, engine, codec, object : SyncV3Migration.Input {
            override suspend fun preCopy(library: String) { copied = library }
            override suspend fun project(fence: JSONObject, version: Long) = emptyList<SyncV3Intent>()
        }, now = { 0L })
        val admission = SyncV3Migration.Admission(true, true, true, false, 19)
        assertEquals("defer", driver.drive(admission, "head").status)
        assertTrue(paths.isEmpty())
        val flag = com.lightningstudio.watchrss.phone.features.FeatureRegistry.sync3
        fun enabled(percent: Int): Boolean {
            val config = com.lightningstudio.watchrss.phone.rollout.parseClientConfig(
                JSONObject().put("configVersion", 1).put("ttlSeconds", 10).put("features",
                    JSONObject().put("sync3_v1", JSONObject().put("percent", percent)
                        .put("salt", "test").put("minAppVersionCode", 0))))
            return com.lightningstudio.watchrss.phone.features.FeatureRolloutPolicy.decide(
                config.rollout(flag), "install", true, 1, null
            ).enabled
        }
        assertEquals("defer", driver.drive(admission.copy(enabled = enabled(0), charging = true), "head").status)
        assertTrue(paths.isEmpty())
        assertEquals("active", driver.drive(admission.copy(enabled = enabled(100), charging = true), "head").status)
        assertEquals(library, copied)
        assertEquals(listOf("migration/begin", "migration/fence", "status", "bootstrap", "migration/activate"), paths)
    }

    @Test fun mismatchedV2FenceNeverImportsAndMatchingFenceActivates() = runBlocking {
        var observedRevision = "41"
        val head = "a".repeat(64)
        val calls = mutableListOf<String>()
        val client = http { request ->
            calls.add(request.path)
            200 to when (request.path) {
                "migration/begin" -> JSONObject().put("status", "granted").put("state", "precopy").put("libraryId", library)
                "status" -> fencedStatus()
                "migration/fence" -> JSONObject().put("libraryId", library).put("fenceDeadlineMs", 999_999)
                    .put("serverRevision", "42").put("commitOid", head)
                "bootstrap" -> JSONObject().put("libraryId", library).put("snapshotSeq", "0")
                    .put("entities", JSONArray()).put("hasMore", false)
                "migration/activate" -> JSONObject().put("status", "active").put("libraryId", library)
                "migration/abort" -> JSONObject()
                else -> error(request.path)
            }
        }
        val driver = SyncV3Migration(client, SyncV3Engine(client, codec, State()), codec, object : SyncV3Migration.Input {
            override suspend fun preCopy(library: String) = Unit
            override suspend fun project(fence: JSONObject, version: Long): List<SyncV3Intent> {
                com.lightningstudio.watchrss.phone.syncv2.verifyV3FenceHead(fence, observedRevision, head)
                return emptyList()
            }
        }, now = { 0L })
        val power = SyncV3Migration.Admission(true, true, true, false, 80)
        assertEquals("retry", driver.drive(power, "head").status)
        assertEquals(listOf("migration/begin", "migration/fence", "status", "migration/abort"), calls)
        calls.clear()
        observedRevision = "42"
        assertEquals("active", driver.drive(power, "head").status)
        assertEquals(listOf("migration/begin", "migration/fence", "status", "bootstrap", "migration/activate"), calls)
    }

    @Test fun migrationPropagatesV2UpgradeRequiredWithoutRetry() = runBlocking {
        val rejection = com.lightningstudio.watchrss.phone.syncv2.SyncV2CloudError(
            "unsupported_feature", httpStatus = 426)
        val client = http { request ->
            200 to when (request.path) {
                "migration/begin" -> JSONObject().put("status", "granted").put("libraryId", library)
                "status" -> fencedStatus()
                "migration/fence" -> JSONObject().put("libraryId", library).put("fenceDeadlineMs", 999_999)
                "migration/abort" -> JSONObject()
                else -> error(request.path)
            }
        }
        val driver = SyncV3Migration(client, SyncV3Engine(client, codec, State()), codec, object : SyncV3Migration.Input {
            override suspend fun preCopy(library: String) = Unit
            override suspend fun project(fence: JSONObject, version: Long): List<SyncV3Intent> = throw rejection
        }, now = { 0L })
        val failure = runCatching { driver.drive(SyncV3Migration.Admission(true, true, true, true, 100), "head") }.exceptionOrNull()
        assertSame(rejection, failure)
        assertTrue(com.lightningstudio.watchrss.phone.cloud.serverRequiresCloudClientUpgrade(rejection))
    }

    @Test fun migrationFailureLogsAndAbortsWithRealErrorCode() = runBlocking {
        for (rejection in listOf(SyncV3Error("client_blob_unavailable"),
            com.lightningstudio.watchrss.phone.syncv2.SyncV2ProtocolError("client_migration_v2_busy"))) {
            var abortReason: String? = null
            val diagnostics = mutableListOf<String>()
            val client = http { request ->
                200 to when (request.path) {
                    "migration/begin" -> JSONObject().put("status", "granted").put("state", "precopy").put("libraryId", library)
                    "status" -> fencedStatus()
                    "migration/fence" -> JSONObject().put("libraryId", library).put("fenceDeadlineMs", 999_999)
                    "migration/abort" -> {
                        abortReason = request.json().getString("reason")
                        JSONObject().put("status", "aborted")
                    }
                    else -> error(request.path)
                }
            }
            val driver = SyncV3Migration(client, SyncV3Engine(client, codec, State()), codec, object : SyncV3Migration.Input {
                override suspend fun preCopy(library: String) = Unit
                override suspend fun project(fence: JSONObject, version: Long): List<SyncV3Intent> {
                    throw rejection
                }
            }, now = { 0L }, diagnostic = diagnostics::add)
            val outcome = driver.drive(SyncV3Migration.Admission(true, true, true, true, 100), "head")
            assertEquals("retry", outcome.status)
            assertEquals(rejection.message, abortReason)
            assertEquals(listOf("sync_v3_migration_failed:fenced=true:error=${rejection.javaClass.simpleName}:code=${rejection.message}"), diagnostics)
        }
    }

    @Test fun migrationAbortPreservesV2ProtocolErrorCode() = runBlocking {
        var abortReason: String? = null
        val diagnostics = mutableListOf<String>()
        val client = http { request ->
            200 to when (request.path) {
                "migration/begin" -> JSONObject().put("status", "granted").put("state", "precopy").put("libraryId", library)
                "status" -> fencedStatus()
                "migration/fence" -> JSONObject().put("libraryId", library).put("fenceDeadlineMs", 999_999)
                "migration/abort" -> {
                    abortReason = request.json().getString("reason")
                    JSONObject().put("status", "aborted")
                }
                else -> error(request.path)
            }
        }
        val driver = SyncV3Migration(client, SyncV3Engine(client, codec, State()), codec, object : SyncV3Migration.Input {
            override suspend fun preCopy(library: String) = Unit
            override suspend fun project(fence: JSONObject, version: Long): List<SyncV3Intent> =
                com.lightningstudio.watchrss.phone.syncv2.SyncV2Codec.fail("client_migration_v2_busy")
        }, now = { 0L }, diagnostic = diagnostics::add)
        assertEquals("retry", driver.drive(SyncV3Migration.Admission(true, true, true, true, 100), "head").status)
        assertEquals("client_migration_v2_busy", abortReason)
        assertEquals(listOf(
            "sync_v3_migration_failed:fenced=true:error=SyncV2ProtocolError:code=client_migration_v2_busy"
        ), diagnostics)
    }

    @Test fun unavailableV3StatusKeepsExistingV2OnlyUntilV3WasObserved() = runBlocking {
        var knownV3 = false
        var legacy = 0
        val client = http { 503 to JSONObject().put("error", JSONObject().put("code", "service_unavailable")
            .put("details", JSONObject().put("reason", "disabled"))) }
        val router = SyncV3DualTrack(client, { legacy++ }, { error("unexpected v3") }, { false },
            alreadyV3 = { knownV3 })
        assertEquals(SyncV3Track.V2, router.round())
        knownV3 = true
        assertEquals(503, runCatching { router.round() }.exceptionOrNull().let { (it as SyncV3HttpError).status })
        assertEquals(1, legacy)
    }

    @Test fun movedHeadStopsThisAttemptBeforeReprojecting() = runBlocking {
        val calls = mutableListOf<String>()
        val client = http { request ->
            calls.add(request.path)
            if (request.path != "migration/begin") assertEquals(library, request.header("X-WatchRSS-Library-Id"))
            when (request.path) {
                "migration/begin" -> 200 to JSONObject().put("status", "granted").put("attempt", 8)
                    .put("libraryId", library).put("state", "precopy")
                "status" -> 200 to fencedStatus()
                "migration/fence" -> 200 to JSONObject().put("libraryId", library).put("fenceDeadlineMs", 999_999)
                "bootstrap" -> 200 to JSONObject().put("libraryId", library).put("snapshotSeq", "0")
                    .put("entities", JSONArray()).put("hasMore", false)
                "migration/activate" -> 409 to JSONObject().put("error", JSONObject().put("code", "conflict")
                    .put("details", JSONObject().put("reason", "v2_head_moved")))
                "migration/abort" -> {
                    assertEquals("8", request.header("X-WatchRSS-Migration-Attempt"))
                    200 to JSONObject()
                }
                else -> error(request.path)
            }
        }
        val driver = SyncV3Migration(client, SyncV3Engine(client, codec, State()), codec, object : SyncV3Migration.Input {
            override suspend fun preCopy(library: String) = Unit
            override suspend fun project(fence: JSONObject, version: Long) = emptyList<SyncV3Intent>()
        }, now = { 0L })
        assertEquals("retry", driver.drive(SyncV3Migration.Admission(true,true,true,true,100), "head").status)
        assertEquals(listOf("migration/begin", "migration/fence", "status", "bootstrap", "migration/activate", "migration/abort"), calls)
    }

    @Test fun lostActivationReplyDoesNotAbortOrTryASecondMigration() = runBlocking {
        val calls = mutableListOf<String>()
        val client = http { request ->
            calls.add(request.path)
            200 to when (request.path) {
                "migration/begin" -> JSONObject().put("status","resumed").put("attempt", 4)
                    .put("libraryId", library).put("state","fenced")
                "status" -> fencedStatus()
                "migration/fence" -> JSONObject().put("libraryId", library).put("fenceDeadlineMs", 999_999)
                    .put("sourceManifestVersion", 1).put("commitOid", JSONObject.NULL).put("serverRevision", "0")
                "bootstrap" -> JSONObject().put("libraryId", library).put("snapshotSeq", "0")
                    .put("entities", JSONArray()).put("hasMore", false)
                "migration/activate" -> {
                    val manifest = request.json().getJSONObject("sourceManifest")
                    assertEquals(1, manifest.getInt("version"))
                    assertEquals(0, manifest.getInt("sourceCount"))
                    assertEquals(4, request.header("X-WatchRSS-Migration-Attempt")!!.toInt())
                    throw java.io.IOException("response lost")
                }
                else -> error(request.path)
            }
        }
        val driver = SyncV3Migration(client, SyncV3Engine(client, codec, State()), codec, object : SyncV3Migration.Input {
            override suspend fun preCopy(library: String) = error("already frozen")
            override suspend fun project(fence: JSONObject, version: Long) = emptyList<SyncV3Intent>()
            override fun sourceManifest() = SyncV3SourceManifest.empty()
        }, now = { 0L })
        assertEquals("retry", driver.drive(SyncV3Migration.Admission(true,true,true,true,100), "head").status)
        assertEquals(listOf("migration/begin", "migration/fence", "status", "bootstrap", "migration/activate"), calls)
    }

    @Test fun migrationSplitsLargeOpsAndImportsOwnersFirst() = runBlocking {
        val applied = mutableListOf<JSONObject>()
        val sizes = mutableListOf<Int>()
        val client = http { request ->
            200 to when (request.path) {
                "migration/begin" -> JSONObject().put("status", "granted").put("state", "precopy")
                    .put("libraryId", library).put("attempt", 9)
                "status" -> fencedStatus(3)
                "migration/fence" -> JSONObject().put("libraryId", library).put("fenceDeadlineMs", 999_999)
                "migration/import" -> {
                    assertEquals(library, request.header("X-WatchRSS-Library-Id"))
                    assertEquals("9", request.header("X-WatchRSS-Migration-Attempt"))
                    val rows = request.json().getJSONArray("ops").objects()
                    assertTrue(rows.all { it.getLong("keyVersion") == 3L })
                    val bytes = checkNotNull(request.body).contentLength()
                    assertTrue(rows.size <= V3_OP_BATCH_COUNT)
                    assertTrue(bytes <= V3_OP_BATCH_BYTES)
                    sizes.add(rows.size)
                    applied.addAll(rows.mapIndexed { index, row ->
                        row.copyJson().put("revision", "1").put("lastSeq", (applied.size + 1 + index).toString())
                    })
                    JSONObject().put("results", JSONArray(rows.map {
                        JSONObject().put("opId", it.getString("opId")).put("status", "applied")
                    }))
                }
                "bootstrap" -> JSONObject().put("libraryId", library).put("snapshotSeq", applied.size.toString())
                    .put("entities", JSONArray(applied)).put("hasMore", false)
                "migration/activate" -> JSONObject().put("status", "active").put("libraryId", library)
                else -> error(request.path)
            }
        }
        fun intent(type: String, id: String, payload: JSONObject) =
            SyncV3Intent(SyncV3Entity(SyncV3EntityKey(type, id), "0", hlc, payload), "0")
        val engine = SyncV3Engine(client, codec, State())
        val driver = SyncV3Migration(client, engine, codec, object : SyncV3Migration.Input {
            override suspend fun preCopy(library: String) = Unit
            override suspend fun project(fence: JSONObject, version: Long) = listOf(
                intent("book_progress", "a", JSONObject().put("synthetic", "x".repeat(230_000))),
                intent("book_progress", "b", JSONObject().put("synthetic", "x".repeat(230_000))),
                intent("book", "a", JSONObject()),
                intent("book", "b", JSONObject())
            )
        }, now = { 0L })
        val admission = SyncV3Migration.Admission(true, true, true, true, 100)
        assertEquals("active", driver.drive(admission, "head").status)
        assertEquals(listOf(3, 1), sizes)
        assertEquals(listOf("book", "book", "book_progress", "book_progress"),
            applied.map { it.getString("entityType") })
    }

    @Test fun repackWaitsForWifiAndReusesStoredSegments() = runBlocking {
        var wifi = false
        val transferred = mutableListOf<String>()
        val source = scratch.newFile()
        source.writeText("{\"format\":\"watchrss-book\",\"version\":1,\"chapterCount\":1}\n" +
            "{\"chapterIndex\":1,\"title\":\"one\"}\n")
        val client = http { request ->
            transferred.add(request.path)
            assertEquals(library, request.header("X-WatchRSS-Library-Id"))
            val cids = request.json().getJSONArray("cids").strings()
            200 to JSONObject().put("present", JSONArray(cids.map { JSONObject().put("cid", it) }))
                .put("missing", JSONArray())
        }
        val task = SyncV3Repack(client, SyncV3BlobCodec(keys), scratch.root) { wifi }
        val payload = JSONObject().put("legacyBody", JSONObject().put("carrierId", "11".repeat(16)))
            .put("chapterCount", 1).put("sourceHash", SyncV2Codec.hex(SyncV2Codec.sha(source.readBytes())))
        val book = SyncV3Entity(SyncV3EntityKey("book", "book-1"), "5", hlc, payload)
        assertFalse(task.run(library, 1, book, source) { error("submitted off Wi-Fi") })
        assertTrue(transferred.isEmpty())
        wifi = true
        var intent: SyncV3Intent? = null
        assertTrue(task.run(library, 1, book, source) { intent = it })
        assertEquals(listOf("blobs/check"), transferred)
        val update = checkNotNull(intent)
        assertTrue(update.entity.payload.isNull("legacyBody"))
        assertEquals("5", update.expectedVersion)
        assertEquals(4, update.references.size)
    }

    private fun fenceBoundary(resumed: Boolean, ttl: Long, latency: Long, expected: String) = runBlocking {
        var elapsed = 8_000_000_000L
        val server = 1_000_000L
        val client = http { req -> 200 to when (req.path) {
            "migration/begin" -> JSONObject().put("status", if (resumed) "resumed" else "granted")
                .put("state", if (resumed) "fenced" else "precopy").put("libraryId", library)
                .put("fenceDeadlineMs", server + ttl)
            "migration/fence" -> JSONObject().put("libraryId", library).put("fenceDeadlineMs", server + ttl)
            "status" -> { elapsed += latency; fencedStatus().put("serverTimeMs", server) }
            "bootstrap" -> JSONObject().put("libraryId", library).put("snapshotSeq", "0")
                .put("entities", JSONArray()).put("hasMore", false)
            "migration/activate" -> JSONObject().put("status", "active").put("libraryId", library)
            "migration/abort" -> { assertEquals("fence_expired", req.json().getString("reason")); JSONObject() }
            else -> error(req.path)
        } }
        val driver = SyncV3Migration(client, SyncV3Engine(client, codec, State()), codec, object : SyncV3Migration.Input {
            override suspend fun preCopy(library: String) { assertFalse(resumed) }
            override suspend fun project(fence: JSONObject, version: Long) = emptyList<SyncV3Intent>()
        }, now = { elapsed })
        assertEquals(expected, driver.drive(SyncV3Migration.Admission(true, true, true, true, 80), "head").status)
    }

    @Test fun freshFenceSurvivesArbitraryMonotonicOrigin() = fenceBoundary(false, 600_000, 1, "active")
    @Test fun freshFenceExpiresAtResponseBoundary() = fenceBoundary(false, 500, 500, "retry")
    @Test fun resumedFenceKeepsExactlyOneMinute() = fenceBoundary(true, 60_123, 123, "active")
    @Test fun resumedFenceBelowOneMinuteAborts() = fenceBoundary(true, 60_123, 124, "retry")

}

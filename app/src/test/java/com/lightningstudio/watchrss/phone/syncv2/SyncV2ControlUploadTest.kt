package com.lightningstudio.watchrss.phone.syncv2

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONObject
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class SyncV2ControlUploadTest {
    private fun oid(number: Int) = "state:sha256:" + number.toString(16).padStart(64, '0')

    @Test fun keepLocalRenewsExpiredWindowAndSignsAtFirstPublish() = SyncV2P5Fixture().use { live ->
        live.pending()
        val actions = live.actions()
        val preview = actions.preview()
        val expired = AtomicBoolean()
        live.enforcePublishExpiry = true
        live.uploadHook = { route ->
            if (route == "objects/have-want" && expired.compareAndSet(false, true)) {
                live.f.now += 301_000
                live.windowId = "34".repeat(16)
                live.error("window_expired", 410)
            } else null
        }

        actions.choose(preview, "local")

        assertTrue(expired.get())
        val have = live.requests.indexOf("objects/have-want")
        assertEquals(listOf("negotiate", "objects/have-want"), live.requests.drop(have + 1).take(2))
        assertEquals(1, live.publishCalls)
        assertTrue(live.projection.state().body.isNull("pendingAccountAction"))
        assertEquals("offline\nline\n", live.text())
    }

    @Test fun resumedUploadUsesReceiptWhenPriorPublishCommitsDuringWindowRenewal() =
        resumeAfterDelayedPublish(receiptVisible = true)

    @Test fun resumedUploadReplaysOriginalRequestWhenReceiptStillUnknownAfterWindowRenewal() =
        resumeAfterDelayedPublish(receiptVisible = false)

    private fun resumeAfterDelayedPublish(receiptVisible: Boolean) = SyncV2P5Fixture().use { live ->
        live.pending()
        val actions = live.actions()
        val dispatch = checkNotNull(live.f.route)
        var delayedPublish: RecordedRequest? = null
        var originalBody: String? = null
        var requestLookups = 0
        var renewalTriggered = false
        live.f.route = { request ->
            val route = request.requestUrl!!.encodedPath.substringAfter("/functions/v1/sync/v2/")
            when {
                route.startsWith("requests/") -> {
                    requestLookups++
                    if (renewalTriggered && !receiptVisible) {
                        live.f.response(live.f.dto().put("status", "unknown").put("response", JSONObject.NULL))
                    } else dispatch(request)
                }
                route == "account/publish" && delayedPublish == null -> {
                    delayedPublish = request
                    originalBody = request.body.clone().readUtf8()
                    live.error("temporarily_unavailable", 503)
                }
                route == "negotiate" && delayedPublish != null && !renewalTriggered -> {
                    assertEquals(2, requestLookups)
                    dispatch(checkNotNull(delayedPublish))
                    assertEquals(1, live.results.size)
                    renewalTriggered = true
                    live.windowId = "34".repeat(16)
                    dispatch(request)
                }
                route == "account/publish" -> {
                    assertEquals(originalBody, request.body.clone().readUtf8())
                    dispatch(request)
                }
                else -> dispatch(request)
            }
        }

        val error = assertThrows(SyncV2CloudError::class.java) { actions.choose(actions.preview(), "local") }
        assertEquals("temporarily_unavailable", error.code)
        val pending = live.projection.state().body.getJSONObject("pendingAccountAction")
        assertTrue(pending.getBoolean("publicationAttempted"))
        assertTrue(live.results.isEmpty())
        val id = pending.getString("id")
        val expectedOid = pending.getJSONObject("request").getJSONObject("account")
            .getJSONObject("body").getString("newCommitOid")
        live.reopen()

        val result = checkNotNull(live.actions().resume())

        assertTrue(renewalTriggered)
        assertEquals(3, requestLookups)
        assertEquals(if (receiptVisible) 1 else 2, live.publishCalls)
        assertEquals(expectedOid, result.getJSONObject("account").getString("commitOid"))
        assertTrue(result.getBoolean("localCommitted"))
        val state = live.projection.state().body
        assertTrue(state.isNull("pendingAccountAction"))
        assertTrue(state.isNull("accountActionError"))
        assertEquals(id, state.getJSONObject("accountActionReceipt").getString("id"))
        assertEquals(id, state.getString("appliedRequestId"))
        assertEquals("offline\nline\n", live.text())
    }

    @Test fun restartSkipsReserveAndHaveWantForCompletedObjects() = SyncV2P5Fixture().use { live ->
        stageLocal(live, "before-publication-mark")
        assertTrue(live.requests.any { it.endsWith("/complete") })
        live.reopen()
        live.requests.clear()

        assertTrue(live.actions().resume()!!.getBoolean("localCommitted"))

        assertFalse(live.requests.any { it == "objects/reserve" || it == "objects/have-want" })
    }

    @Test fun stateRefsRegisterOneAtATime() = SyncV2P5Fixture().use { live ->
        stageLocal(live, "action-staged") { addLocalFolders(live) }
        val overlapping = CountDownLatch(1)
        val active = AtomicInteger()
        val dispatch = checkNotNull(live.f.route)
        live.f.route = { request ->
            if (request.requestUrl!!.encodedPath.endsWith("/state-refs")) {
                try {
                    if (active.incrementAndGet() > 1) overlapping.countDown()
                    overlapping.await(200, TimeUnit.MILLISECONDS)
                    dispatch(request)
                } finally {
                    active.decrementAndGet()
                }
            } else dispatch(request)
        }

        assertTrue(live.actions().resume()!!.getBoolean("localCommitted"))

        assertTrue(live.requests.count { it == "state-refs" } >= 2)
        assertEquals(1L, overlapping.count)
    }

    @Test fun restartSkipsRegisteredStateRefsAfterAnInterruptedBatch() = SyncV2P5Fixture().use { live ->
        stageLocal(live, "action-staged") { addLocalFolders(live) }
        val dispatch = checkNotNull(live.f.route)
        val registered = java.util.Collections.synchronizedList(mutableListOf<String>())
        val attempts = AtomicInteger()
        live.f.route = { request ->
            if (request.requestUrl!!.encodedPath.endsWith("/state-refs")) {
                if (attempts.incrementAndGet() == 2) live.error("invalid_schema", 400) else {
                    registered.add(stateRefOid(request))
                    dispatch(request)
                }
            } else dispatch(request)
        }
        assertEquals("invalid_schema", assertThrows(SyncV2CloudError::class.java) {
            live.actions().resume()
        }.code)
        assertEquals(2, attempts.get())
        val completed = registered.single()
        live.reopen()
        registered.clear()

        assertTrue(live.actions().resume()!!.getBoolean("localCommitted"))

        assertTrue(registered.isNotEmpty())
        assertFalse(completed in registered)
    }

    @Test fun stateRefsRetryTransientFailureBeforeRegisteringTheNextRef() = SyncV2P5Fixture().use { live ->
        stageLocal(live, "action-staged") { addLocalFolders(live) }
        val dispatch = checkNotNull(live.f.route)
        val attempts = java.util.Collections.synchronizedList(mutableListOf<Pair<String, Long>>())
        live.f.route = { request ->
            if (request.requestUrl!!.encodedPath.endsWith("/state-refs")) {
                attempts.add(stateRefOid(request) to System.nanoTime())
                if (attempts.size == 1) live.error("temporarily_unavailable", 503) else dispatch(request)
            } else dispatch(request)
        }

        assertTrue(live.actions().resume()!!.getBoolean("localCommitted"))

        assertTrue(attempts.size >= 3)
        assertEquals(attempts[0].first, attempts[1].first)
        assertTrue(attempts[1].second - attempts[0].second >= TimeUnit.MILLISECONDS.toNanos(250))
        assertEquals(attempts.drop(1).size, attempts.drop(1).map { it.first }.toSet().size)
    }

    @Test fun missingObjectReRegistersStateRefs() = publishWithMissingStateRefs("object_missing", 404)

    @Test fun incompleteClosureReRegistersStateRefs() = publishWithMissingStateRefs("closure_incomplete", 409)

    private fun publishWithMissingStateRefs(code: String, status: Int) = SyncV2P5Fixture().use { live ->
        val id = stageLocal(live, "before-publication-mark") { addLocalFolders(live) }
        val stagedRefs = live.sql.query(
            "SELECT oid, body FROM syncv2_p5_objects WHERE scope=? AND action_id=? AND oid LIKE 'state-refs:%'",
            arrayOf(live.projection.scope, id)
        ).use { cursor ->
            buildMap {
                while (cursor.moveToNext()) {
                    val body = SyncV2Wire.parse(cursor.getBlob(1), 262144, true).getJSONObject("body")
                    put(cursor.getString(0), body.getString("stateOid"))
                }
            }
        }
        assertTrue(stagedRefs.size >= 2)
        for ((oid, state) in stagedRefs) {
            live.f.objects.remove(oid)
            live.refs.remove(state)
        }
        live.reopen()
        val dispatch = checkNotNull(live.f.route)
        val registrations = java.util.Collections.synchronizedList(mutableListOf<String>())
        val publications = mutableListOf<String>()
        val registrationCountsAtPublish = mutableListOf<Int>()
        live.f.route = { request ->
            when {
                request.requestUrl!!.encodedPath.endsWith("/state-refs") -> {
                    registrations.add(stateRefOid(request))
                    dispatch(request)
                }
                request.requestUrl!!.encodedPath.endsWith("/account/publish") -> {
                    publications.add(request.body.clone().readUtf8())
                    registrationCountsAtPublish.add(registrations.size)
                    val closurePresent = stagedRefs.keys.all(live.f.objects::containsKey) &&
                        stagedRefs.values.all(live.refs::containsKey)
                    if (closurePresent) dispatch(request) else live.error(code, status)
                }
                else -> dispatch(request)
            }
        }

        assertTrue(live.actions().resume()!!.getBoolean("localCommitted"))

        assertEquals(2, publications.size)
        assertEquals(publications.first(), publications.last())
        assertEquals(listOf(0, stagedRefs.size), registrationCountsAtPublish)
        assertEquals(stagedRefs.keys, registrations.toSet())
        assertEquals(stagedRefs.size, registrations.size)
    }

    private fun addLocalFolders(live: SyncV2P5Fixture) {
        for (id in listOf("folder-a", "folder-b")) {
            live.sql.execSQL("INSERT INTO note_folders VALUES(?,?,0,0,'synthetic',0,0)", arrayOf(id, id))
        }
        live.drain()
    }

    private fun stateRefOid(request: RecordedRequest): String =
        SyncV2Codec.oid("state-refs", SyncV2Wire.parse(request.body.clone().readByteArray(), 262144, true))

    @Test fun missingObjectOnPublishRechecksCompletedTransfersAndRepairsTheSameRequest() =
        SyncV2P5Fixture().use { live ->
            val actionId = stageLocal(live, "before-publication-mark")
            val commit = live.projection.state().body.getJSONObject("pendingAccountAction").getJSONObject("request")
                .getJSONObject("account").getJSONObject("body").getString("newCommitOid")
            val raw = live.f.objects.remove(commit)!!
            live.f.prefix.remove(commit)
            live.reopen()
            assertTrue(checkpoint(live, actionId, commit)!!.getBoolean("completed"))
            live.requests.clear()
            val dispatch = checkNotNull(live.f.route)
            val publications = mutableListOf<String>()
            live.f.route = { request ->
                if (request.requestUrl!!.encodedPath.endsWith("/account/publish")) {
                    publications.add(request.body.clone().readUtf8())
                    if (!live.f.objects.containsKey(commit)) live.error("object_missing", 404) else dispatch(request)
                } else dispatch(request)
            }

            assertTrue(live.actions().resume()!!.getBoolean("localCommitted"))

            assertEquals(2, publications.size)
            assertEquals(publications.first(), publications.last())
            assertArrayEquals(raw, live.f.objects.getValue(commit))
            val sequences = live.requests.filter {
                it in setOf("objects/reserve", "objects/have-want") || it.endsWith("/complete")
            }
            assertEquals(listOf("objects/reserve", "objects/have-want", "objects/$commit/complete"), sequences)
            assertEquals(listOf(commit), live.f.putOids.takeLast(1))
            assertTrue(live.projection.state().body.isNull("pendingAccountAction"))
        }

    @Test fun legacyFullPrefixWaitsForOutstandingUploadThenPersistsHaveWantCompletion() =
        SyncV2P5Fixture().use { live ->
            val id = stageLocal(live, "action-staged") {
                val raw = ByteArray(180_000).also { java.util.Random(5943).nextBytes(it) }
                val name = java.util.Base64.getEncoder().encodeToString(raw)
                live.sql.execSQL("INSERT INTO note_folders VALUES('large-folder',?,0,0,'synthetic',0,0)", arrayOf(name))
                live.drain()
            }
            val objects = live.sql.query("SELECT oid, body FROM syncv2_p5_objects WHERE action_id=? ORDER BY oid",
                arrayOf(id)).use { cursor ->
                buildMap {
                    while (cursor.moveToNext()) {
                        val key = cursor.getString(0)
                        if (key.substringBefore(':') in setOf("meta", "state", "tree", "commit")) {
                            put(key, cursor.getBlob(1))
                        }
                    }
                }
            }
            val unfinished = objects.entries.first { it.value.size > 65_536 }.key
            assertNotEquals(objects.keys.first(), unfinished)
            for ((key, bytes) in objects) {
                val offset = if (key == unfinished) 65_536 else bytes.size
                val body = JSONObject().put("oid", key).put("totalBytes", bytes.size).put("durableOffset", offset)
                live.sql.execSQL("INSERT INTO syncv2_p5_objects VALUES(?,?,?,?)",
                    arrayOf(live.projection.scope, id, "upload/$key", live.projection.accountSeal("transfer", body)))
                live.f.prefix[key] = bytes.copyOf(offset)
            }
            live.f.objects.remove(unfinished)
            live.reopen()
            live.requests.clear()
            val stopped = live.actions { if (it == "before-publication-mark") throw IOException("pause") }

            assertThrows(IOException::class.java) { stopped.resume() }

            val uploadRequests = live.requests.filter {
                it == "objects/have-want" || it.endsWith("/complete")
            }
            assertEquals(listOf("objects/have-want", "objects/$unfinished/complete", "objects/have-want"), uploadRequests)
            assertEquals(65_536, live.f.putOffsets[live.f.putOids.indexOf(unfinished)])
            for (key in objects.keys) assertTrue(checkpoint(live, id, key)!!.getBoolean("completed"))
            live.reopen()
            live.requests.clear()

            assertTrue(live.actions().resume()!!.getBoolean("localCommitted"))
            assertFalse(live.requests.any { it == "objects/reserve" || it == "objects/have-want" })
        }

    @Test fun legacyPrefixConfirmationBatchesAtTheBackendLimitWithoutReadingObjectBytes() =
        SyncV2P5Fixture().use { live ->
            val client = live.f.client()
            client.capabilities()
            val account = live.current
            val upload = SyncV2ControlUpload(client, account.getString("commitOid"), account.getString("revision"),
                account.getString("rollbackGeneration"), { live.f.now },
                { SyncV2Codec.hex(SyncV2Codec.random(16)) }, "ref_conflict")
            val sizes = (0..64).associate { oid(it) to 1 }
            val dispatch = checkNotNull(live.f.route)
            val counts = mutableListOf<Int>()
            live.f.route = { request ->
                if (request.requestUrl!!.encodedPath.endsWith("/objects/have-want")) {
                    counts.add(JSONObject(request.body.clone().readUtf8()).getJSONArray("oids").length())
                }
                dispatch(request)
            }
            for (key in sizes.keys) live.f.prefix[key] = byteArrayOf(1)
            val confirmed = mutableListOf<String>()

            upload.objects(sizes.keys.toList(), { error("read completed bytes") },
                completed = { batch -> confirmed.addAll(batch.map { it.first }) }, confirmedSizes = sizes)

            assertEquals(listOf(64, 1), counts)
            assertEquals(sizes.keys.toList(), confirmed)
        }

    private fun stageLocal(live: SyncV2P5Fixture, stopAt: String, prepare: () -> Unit = {}): String {
        live.pending()
        prepare()
        val actions = live.actions { if (it == stopAt) throw IOException("pause") }
        val error = assertThrows(IOException::class.java) { actions.choose(actions.preview(), "local") }
        assertEquals("pause", error.message)
        return live.projection.state().body.getJSONObject("pendingAccountAction").getString("id")
    }

    private fun checkpoint(live: SyncV2P5Fixture, id: String, oid: String): JSONObject? =
        live.sql.query("SELECT body FROM syncv2_p5_objects WHERE scope=? AND action_id=? AND oid=?",
            arrayOf(live.projection.scope, id, "upload/$oid")).use {
            if (it.moveToFirst()) live.projection.accountOpen("transfer", it.getBlob(0)) else null
        }

    @Test fun retriesOnlyUnsettledObjectsAndOrdersPartsWithinAnObject() = SyncV2P5Fixture().use { live ->
        val client = live.f.client()
        client.capabilities()
        val account = live.current
        val upload = SyncV2ControlUpload(client, account.getString("commitOid"), account.getString("revision"),
            account.getString("rollbackGeneration"), { live.f.now },
            { SyncV2Codec.hex(SyncV2Codec.random(16)) }, "ref_conflict")
        val objects = (0..9).associate { index ->
            oid(index) to ByteArray(if (index == 1) 131073 else if (index == 2) 65537 else 1) { index.toByte() }
        }
        live.f.objects[oid(0)] = objects.getValue(oid(0))
        val concurrent = CountDownLatch(2)
        val settled = CountDownLatch(1)
        val expired = AtomicBoolean()
        val completionCount = AtomicInteger()
        live.uploadHook = { route ->
            when {
                route == "objects/${oid(1)}/parts/0" || route == "objects/${oid(2)}/parts/0" -> {
                    concurrent.countDown()
                    check(concurrent.await(5, TimeUnit.SECONDS))
                    null
                }
                route == "objects/${oid(1)}/parts/65536" && expired.compareAndSet(false, true) -> {
                    check(settled.await(5, TimeUnit.SECONDS))
                    live.windowId = "34".repeat(16)
                    live.error("window_expired", 410)
                }
                route == "objects/${oid(2)}/complete" -> {
                    live.f.objects[oid(2)] = live.f.prefix.getValue(oid(2))
                    completionCount.incrementAndGet()
                    settled.countDown()
                    null
                }
                else -> null
            }
        }

        upload.objects(objects.keys.sorted(), objects::getValue)

        assertTrue(expired.get())
        assertEquals(0L, concurrent.count)
        assertEquals(1, completionCount.get())
        assertFalse(oid(0) in live.f.putOids)
        for ((key, bytes) in objects) {
            assertArrayEquals(bytes, live.f.objects.getValue(key))
            val offsets = live.f.putOids.indices.filter { live.f.putOids[it] == key }.map { live.f.putOffsets[it] }
            assertEquals(if (key == oid(0)) emptyList() else (bytes.indices step 65536).toList(), offsets)
        }
    }

    @Test fun nonRetryableFailureCancelsAnInFlightSibling() = SyncV2P5Fixture().use { live ->
        val client = live.f.client()
        client.capabilities()
        val account = live.current
        val upload = SyncV2ControlUpload(client, account.getString("commitOid"), account.getString("revision"),
            account.getString("rollbackGeneration"), { live.f.now },
            { SyncV2Codec.hex(SyncV2Codec.random(16)) }, "ref_conflict")
        val blocked = CountDownLatch(1)
        live.uploadHook = { route ->
            when (route) {
                "objects/${oid(1)}/parts/0" -> {
                    blocked.countDown()
                    MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
                }
                "objects/${oid(2)}/parts/0" -> {
                    check(blocked.await(5, TimeUnit.SECONDS))
                    live.error("quota_exceeded", 507)
                }
                else -> null
            }
        }

        val start = System.nanoTime()
        val error = assertThrows(SyncV2CloudError::class.java) {
            upload.objects(listOf(oid(1), oid(2)), { byteArrayOf(1) })
        }
        assertEquals("quota_exceeded", error.code)
        assertTrue(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start) < 10)
        assertTrue(live.f.putOids.isEmpty())
    }

    @Test fun renewalStopsOnChangedAccountGenerationOrRevision() {
        for (change in listOf("revision", "rollbackGeneration")) SyncV2P5Fixture().use { live ->
            val client = live.f.client()
            client.capabilities()
            val account = live.current
            val upload = SyncV2ControlUpload(client, account.getString("commitOid"), account.getString("revision"),
                account.getString("rollbackGeneration"), { live.f.now },
                { SyncV2Codec.hex(SyncV2Codec.random(16)) }, "ref_conflict")
            val expired = AtomicBoolean()
            live.uploadHook = { route ->
                if (route == "objects/have-want" && expired.compareAndSet(false, true)) {
                    live.current.put(change, "100")
                    live.windowId = "34".repeat(16)
                    live.error("window_expired", 410)
                } else null
            }

            val error = assertThrows(SyncV2CloudError::class.java) {
                upload.objects(listOf(oid(1)), { byteArrayOf(1) })
            }
            assertEquals("ref_conflict", error.code)
            assertTrue(live.f.putOids.isEmpty())
        }
    }

    @Test fun coldStartResumeAuthenticatesCapabilitiesBeforeUploading() = SyncV2P5Fixture().use { live ->
        stageLocal(live, "action-staged")
        val capabilitiesCalls = AtomicInteger()
        live.uploadHook = { route ->
            when (route) {
                "capabilities" -> { capabilitiesCalls.incrementAndGet(); null }
                "checkpoint" -> live.f.response(
                    live.f.signer.signed(
                        "wrss.sync.v2/checkpoint-sign",
                        live.window().apply {
                            remove("version")
                            put("checkpointId", "33".repeat(16))
                            put("issuedAtMillis", live.f.now)
                            put("expiresAtMillis", live.f.now + 120_000)
                            put("historyFloorMillis", 0)
                        }
                    ).put("version", 2).put("scope", live.identity.scope)
                )
                else -> null
            }
        }
        val freshClient = live.f.client()
        val unauth = assertThrows(SyncV2ProtocolError::class.java) { freshClient.checkpoint(live.f.now) }
        assertEquals("authentication_required", unauth.code)
        assertEquals(0, capabilitiesCalls.get())

        freshClient.ensureCapabilities()
        assertEquals(1, capabilitiesCalls.get())
        live.f.now += 1_000
        freshClient.checkpoint(live.f.now)
        freshClient.ensureCapabilities()
        assertEquals(1, capabilitiesCalls.get())

        val resumed = SyncV2AccountActions(
            freshClient, live.identity, live.projection, live.f.signer, { live.key },
            { it == "synthetic-phone" }, live.root, true, { live.f.now }, 32L * 1024 * 1024
        )
        resumed.use { actions ->
            actions.resume()
        }
        assertTrue(live.projection.state().body.isNull("pendingAccountAction"))
        assertEquals("offline\nline\n", live.text())
    }
}

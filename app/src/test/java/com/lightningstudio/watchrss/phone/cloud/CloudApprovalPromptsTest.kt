package com.lightningstudio.watchrss.phone.cloud

import android.app.Activity
import android.app.Application
import com.lightningstudio.watchrss.phone.account.AccountEnvironment
import com.lightningstudio.watchrss.phone.account.PhoneAccountSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
@OptIn(ExperimentalCoroutinesApi::class)
class CloudApprovalPromptsTest {
    private val session = PhoneAccountSession("user-1", "***", "token-1", "", Long.MAX_VALUE)
    private val requesterKey = CloudProtocolV2.signingKey()
    private val requesterNonce = ByteArray(32) { 5 }

    private fun pendingRequest(id: String = "req-1") = JSONObject()
        .put("requestId", id)
        .put("deviceId", "new-device")
        .put("displayName", "Watch")
        .put("publicKeySpki", requesterKey.public.encoded.base64())
        .put("commitment", CloudProtocolV2.approvalCommitment(requesterKey.public.encoded, requesterNonce))

    private fun okJson(request: Request, body: JSONObject): Response = Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(200)
        .message("OK")
        .body(body.toString().toResponseBody("application/json".toMediaType()))
        .build()

    private fun approvalClient(
        handle: (Request) -> Response
    ): PhoneCloudClient = PhoneCloudClient(
        AccountEnvironment(backendBaseUrl = "https://test.invalid"),
        http = OkHttpClient.Builder().addInterceptor { chain -> handle(chain.request()) }.build()
    ).also {
        it.useEpoch(session, "epoch-1")
    }

    private fun TestScope.awaitCondition(timeoutMs: Long = 5_000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            runCurrent()
            if (condition()) return
            if (System.currentTimeMillis() >= deadline) break
            Thread.sleep(5)
        }
        runCurrent()
    }

    @Test
    fun immediateDiscoverOnResumeRepeatsEveryThreeSecondsAndStopsOnPause() = runTest {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val pollTimes = java.util.Collections.synchronizedList(mutableListOf<Long>())
        val waitIntervals = java.util.Collections.synchronizedList(mutableListOf<Long>())
        var prepareCalls = 0
        val client = approvalClient { request ->
            assertEquals("/functions/v1/cloud/approvals/v2/pending", request.url.encodedPath)
            pollTimes += testScheduler.currentTime
            okJson(request, JSONObject().put("requests", JSONArray()))
        }
        val approvals = CloudApprovalV2(
            client = client,
            deviceId = "approver-phone",
            session = { session },
            spki = { requesterKey.public.encoded.base64() },
            prepare = { prepareCalls++ },
            deliverPayload = { _, _, _ -> "{}" },
            receivePayload = { _, _ -> }
        )
        val prompts = CloudApprovalPrompts(
            approvalsProvider = { approvals },
            owner = { "user-1:token-1" },
            allowed = { true },
            canApprove = { true },
            scope = TestScope(StandardTestDispatcher(testScheduler)),
            onWait = { waitIntervals += it }
        )

        prompts.resume(activity)
        awaitCondition { waitIntervals.size >= 1 }
        assertEquals(listOf(0L), pollTimes.toList())
        assertEquals(listOf(3_000L), waitIntervals.toList())
        assertEquals(0, prepareCalls)

        advanceTimeBy(2_999)
        runCurrent()
        assertEquals(listOf(0L), pollTimes.toList())

        advanceTimeBy(1)
        awaitCondition { waitIntervals.size >= 2 }
        assertEquals(listOf(0L, 3_000L), pollTimes.toList())

        advanceTimeBy(3_000)
        awaitCondition { waitIntervals.size >= 3 }
        assertEquals(listOf(0L, 3_000L, 6_000L), pollTimes.toList())

        prompts.pause()
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(listOf(0L, 3_000L, 6_000L), pollTimes.toList())
        assertEquals(0, prepareCalls)
    }

    @Test
    fun slowDiscoverRequestRunsSingleFlightAndDelaysAfterCompletion() = runTest {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val inFlight = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val startedCount = AtomicInteger(0)
        val waitCount = AtomicInteger(0)
        val client = approvalClient { request ->
            val current = inFlight.incrementAndGet()
            maxConcurrent.accumulateAndGet(current, ::maxOf)
            try {
                if (startedCount.incrementAndGet() == 1) {
                    firstStarted.complete(Unit)
                    kotlinx.coroutines.runBlocking { releaseFirst.await() }
                }
                okJson(request, JSONObject().put("requests", JSONArray()))
            } finally {
                inFlight.decrementAndGet()
            }
        }
        val approvals = CloudApprovalV2(
            client = client,
            deviceId = "approver-phone",
            session = { session },
            spki = { requesterKey.public.encoded.base64() },
            prepare = {},
            deliverPayload = { _, _, _ -> "{}" },
            receivePayload = { _, _ -> }
        )
        val prompts = CloudApprovalPrompts(
            approvalsProvider = { approvals },
            owner = { "user-1:token-1" },
            allowed = { true },
            canApprove = { true },
            scope = TestScope(StandardTestDispatcher(testScheduler)),
            onWait = { waitCount.incrementAndGet() }
        )

        prompts.resume(activity)
        runCurrent()
        firstStarted.await()
        // Even after >3s while the first request is still running, no second request starts.
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(1, startedCount.get())
        assertEquals(1, maxConcurrent.get())
        assertEquals(0, waitCount.get())

        releaseFirst.complete(Unit)
        awaitCondition { waitCount.get() >= 1 }
        assertEquals(1, startedCount.get())

        // Sequential delay starts after completion: still 1 before +3_000ms, then 2 at +3_000ms.
        advanceTimeBy(2_999)
        runCurrent()
        assertEquals(1, startedCount.get())

        advanceTimeBy(1)
        awaitCondition { waitCount.get() >= 2 }
        assertEquals(2, startedCount.get())
        assertEquals(1, maxConcurrent.get())
        prompts.pause()
    }

    @Test
    fun skipsDiscoverWhenLoggedOutOrUnauthorizedApproverAndWakesOnNudge() = runTest {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val requests = AtomicInteger(0)
        var currentOwner: String? = null
        var approverReady = false
        val client = approvalClient { request ->
            requests.incrementAndGet()
            okJson(request, JSONObject().put("requests", JSONArray()))
        }
        val approvals = CloudApprovalV2(
            client = client,
            deviceId = "approver-phone",
            session = { session },
            spki = { requesterKey.public.encoded.base64() },
            prepare = {},
            deliverPayload = { _, _, _ -> "{}" },
            receivePayload = { _, _ -> }
        )
        val prompts = CloudApprovalPrompts(
            approvalsProvider = { approvals },
            owner = { currentOwner },
            allowed = { true },
            canApprove = { approverReady },
            scope = TestScope(StandardTestDispatcher(testScheduler))
        )

        prompts.resume(activity)
        advanceTimeBy(15_000)
        runCurrent()
        assertEquals(0, requests.get())

        // Logged in, but not yet an authorized approver (no local cloud key): still zero requests.
        currentOwner = "user-1:token-1"
        advanceTimeBy(15_000)
        runCurrent()
        assertEquals(0, requests.get())

        // Becomes an authorized approver and nudged: polls immediately without waiting 3s.
        approverReady = true
        prompts.nudge()
        awaitCondition { requests.get() >= 1 }
        assertEquals(1, requests.get())
        prompts.pause()
    }

    @Test
    fun clearsDiscoveredStateWhenPendingRequestsDisappear() = runTest {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        var hasPending = true
        val waitCount = AtomicInteger(0)
        val client = approvalClient { request ->
            val rows = JSONArray().apply { if (hasPending) put(pendingRequest()) }
            okJson(request, JSONObject().put("requests", rows))
        }
        val approvals = CloudApprovalV2(
            client = client,
            deviceId = "approver-phone",
            session = { session },
            spki = { requesterKey.public.encoded.base64() },
            prepare = {},
            deliverPayload = { _, _, _ -> "{}" },
            receivePayload = { _, _ -> }
        )
        val prompts = CloudApprovalPrompts(
            approvalsProvider = { approvals },
            owner = { "user-1:token-1" },
            allowed = { true },
            canApprove = { true },
            scope = TestScope(StandardTestDispatcher(testScheduler)),
            onWait = { waitCount.incrementAndGet() }
        )

        prompts.resume(activity)
        awaitCondition { waitCount.get() >= 1 }
        assertEquals(CloudApprovalPhase.DISCOVERED, approvals.state.value.phase)
        assertTrue(approvals.pendingRequests.value.isNotEmpty())

        hasPending = false
        advanceTimeBy(3_000)
        awaitCondition { waitCount.get() >= 2 }
        assertEquals(CloudApprovalPhase.IDLE, approvals.state.value.phase)
        assertTrue(approvals.pendingRequests.value.isEmpty())
        prompts.pause()
    }
}

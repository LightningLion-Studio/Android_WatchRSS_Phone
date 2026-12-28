@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
package com.lightningstudio.watchrss.phone.pairing

import com.lightningstudio.watchrss.phone.account.WatchDeviceToken
import com.lightningstudio.watchrss.phone.account.WatchEntitlementSnapshot
import com.lightningstudio.watchrss.phone.connection.bluetooth.WatchQrRequest
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class WatchPairingDeepLinkTest {
    private val data = PairingTestData

    @Test
    fun normalizeAcceptsCaseInsensitiveSchemeAndRejectsOtherSchemes() {
        assertEquals(data.raw, WatchPairingDeepLink.normalize("  ${data.raw}  "))
        val upperScheme = "WRSS-PAIR:" + data.raw.removePrefix("wrss-pair:")
        assertEquals(data.raw, WatchPairingDeepLink.normalize(upperScheme))
        assertNull(WatchPairingDeepLink.normalize("https://example.com/wrss-pair:abc"))
        assertNull(WatchPairingDeepLink.normalize("watchrss://payment-return"))
        assertNull(WatchPairingDeepLink.normalize("   "))
        assertNull(WatchPairingDeepLink.normalize(null))
    }

    @Test
    fun coldLaunchValidDeepLinkPairsDirectlyWithoutCameraPermissionEvenWhenCloudOff() = runTest {
        val ports = DeepLinkPorts(cloudEnabled = false)
        val vm = WatchPairingViewModel(ports, backgroundScope, { data.now }, { testScheduler.currentTime })

        val accepted = vm.startDeepLinkPairing(data.raw)
        runCurrent()

        assertTrue(accepted)
        assertTrue(
            "Valid DeepLink must enter Confirming directly without Scanning/camera permission",
            vm.state.value is WatchPairingState.Confirming
        )
        assertEquals(1, ports.opens)
        assertEquals(0, ports.qrRequests)

        vm.confirmSas(true)
        runCurrent()
        assertEquals(WatchPairingState.Done(bound = true, cloudReady = false), vm.state.value)
        vm.cancel()
    }

    @Test
    fun warmLaunchIgnoresDuplicateSameUriAndReplacesWithNewDistinctUri() = runTest {
        val ports = DeepLinkPorts(cloudEnabled = false, watchConfirmed = false)
        val vm = WatchPairingViewModel(ports, backgroundScope, { data.now }, { testScheduler.currentTime })

        assertTrue(vm.startDeepLinkPairing(data.raw))
        runCurrent()
        assertTrue(vm.state.value is WatchPairingState.Confirming)
        assertEquals(1, ports.opens)

        // Duplicate same URI (even with uppercase scheme / whitespace) must be safely ignored.
        val duplicateVariant = "  WRSS-PAIR:${data.raw.removePrefix("wrss-pair:")}  "
        assertFalse(vm.startDeepLinkPairing(duplicateVariant))
        runCurrent()
        assertEquals(1, ports.opens)
        assertEquals(0, ports.closes)

        // New distinct valid URI cancels the previous session and opens a fresh one.
        val secondRaw = secondValidPairingUri()
        assertTrue(vm.startDeepLinkPairing(secondRaw))
        runCurrent()
        assertTrue(vm.state.value is WatchPairingState.Confirming)
        assertEquals(2, ports.opens)
        assertEquals(1, ports.closes)
        vm.cancel()
    }

    @Test
    fun invalidMalformedAndExpiredDeepLinksShowFriendlyErrorAndRetryFallsBackToCamera() = runTest {
        val ports = DeepLinkPorts()
        val vm = WatchPairingViewModel(ports, backgroundScope, { data.now }, { testScheduler.currentTime })

        assertTrue(vm.startDeepLinkPairing("wrss-pair:invalid-test"))
        runCurrent()
        val malformed = vm.state.value as WatchPairingState.Failed
        assertEquals("请扫描手表上未过期的联网配对码", malformed.message)
        assertTrue(malformed.canRetry)
        assertEquals(0, ports.opens)

        // Duplicate invalid URI is ignored while already showing error.
        assertFalse(vm.startDeepLinkPairing("wrss-pair:invalid-test"))

        // A new expired URI replaces the error cleanly without crashing.
        val expiredDescriptor = JSONObject(data.fixture.getJSONObject("descriptor").toString())
            .put("expiresAt", data.now - 1_000L)
        val expiredRaw = "wrss-pair:" + Base64.getUrlEncoder().withoutPadding()
            .encodeToString(expiredDescriptor.toString().toByteArray(Charsets.UTF_8))
        assertTrue(vm.startDeepLinkPairing(expiredRaw))
        runCurrent()
        val expired = vm.state.value as WatchPairingState.Failed
        assertEquals("请扫描手表上未过期的联网配对码", expired.message)
        assertTrue(expired.canRetry)

        // Tapping retry transitions smoothly into camera scanning.
        vm.retry(cameraPermissionGranted = true)
        runCurrent()
        assertEquals(WatchPairingState.Scanning(PairingCameraPermission.GRANTED), vm.state.value)
        vm.cancel()
    }

    @Test
    fun unauthenticatedDeepLinkPromptsLoginAndResumesAfterSignIn() = runTest {
        val ports = DeepLinkPorts(owner = null, cloudEnabled = false)
        val vm = WatchPairingViewModel(ports, backgroundScope, { data.now }, { testScheduler.currentTime })

        assertTrue(vm.startDeepLinkPairing(data.raw))
        runCurrent()
        assertTrue(vm.state.value is WatchPairingState.NeedsLogin)
        assertEquals(0, ports.opens)

        // Returning without logging in stays gracefully in NeedsLogin.
        assertFalse(vm.resumePendingDeepLinkIfLoggedIn())
        assertTrue(vm.state.value is WatchPairingState.NeedsLogin)

        // Once the user signs in, resuming proceeds directly to pairing.
        ports.owner = data.owner
        assertTrue(vm.resumePendingDeepLinkIfLoggedIn())
        runCurrent()
        assertTrue(vm.state.value is WatchPairingState.Confirming)
        assertEquals(1, ports.opens)
        vm.cancel()
    }

    private fun secondValidPairingUri(): String {
        val modified = JSONObject(data.fixture.getJSONObject("descriptor").toString())
            .put("expiresAt", data.now + 120_000L)
        return "wrss-pair:" + Base64.getUrlEncoder().withoutPadding()
            .encodeToString(modified.toString().toByteArray(Charsets.UTF_8))
    }

    private inner class DeepLinkPorts(
        var owner: PairingOwner? = data.owner,
        var cloudEnabled: Boolean = true,
        var watchConfirmed: Boolean = true
    ) : WatchPairingPorts {
        override val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
        var opens = 0
        var closes = 0
        var qrRequests = 0

        override fun currentOwner(): PairingOwner? = owner

        override suspend fun prepareCloud(owner: PairingOwner): PairingCloudPreparation =
            if (cloudEnabled) PairingCloudPreparation.Ready(data.epoch) else PairingCloudPreparation.AccountOnly

        override fun openChannel(qr: WatchPairingQr, owner: PairingOwner): WatchPairingChannel {
            opens++
            return object : WatchPairingChannel {
                override suspend fun connect() = Unit
                override suspend fun request(message: JSONObject): JSONObject = when (message.getString("action")) {
                    "prepare" -> JSONObject()
                        .put("success", true)
                        .put("userId", data.user)
                        .put("deviceId", data.device)
                        .put("installId", data.install)
                        .put("publicKeySpki", data.spki)
                        .put("pairingUxVersion", 1)
                        .put("messageSequenceMax", 255)
                        .put("capabilities", JSONObject().put("pairingConfirmV1", true).put("pairingReplaceAccountV1", true))
                        .put("confirmation", JSONObject().put("phone", "pending").put("watch", if (watchConfirmed) "confirmed" else "pending"))
                        .put("accountConflict", false)
                    "pairingStatus" -> JSONObject()
                        .put("success", true)
                        .put("action", "pairingStatus")
                        .put("confirmation", JSONObject().put("phone", message.getString("decision")).put("watch", if (watchConfirmed) "confirmed" else "pending"))
                        .put("accountConflict", false)
                    "configure" -> JSONObject()
                        .put("success", true)
                        .put("bound", true)
                        .put("userId", data.user)
                        .put("deviceId", data.device)
                    "finish" -> JSONObject().put("success", true)
                    else -> error("unexpected action: ${message.optString("action")}")
                }

                override fun invalidate() = Unit
                override suspend fun close() {
                    closes++
                    qr.destroy()
                }
            }
        }

        override suspend fun issueCredentials(qr: WatchPairingQr, owner: PairingOwner): WatchDeviceToken =
            WatchDeviceToken("access", data.now + 100_000, "refresh", data.now + 200_000, WatchEntitlementSnapshot())

        override suspend fun grantCloud(qr: WatchPairingQr, preparedSpki: String, owner: PairingOwner): PairingCloudGrant =
            data.grant(qr)

        override suspend fun requestWatchQr(): WatchQrRequest {
            qrRequests++
            return WatchQrRequest.Opened
        }
    }
}

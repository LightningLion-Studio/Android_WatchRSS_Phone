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
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class UniversalQrScanRouterTest {
    private val data = PairingTestData

    @Test
    fun validWatchPairingQrRoutesToWatchPairingAndRedactsToString() {
        val router = UniversalQrScanRouter(now = { data.now })

        val route = router.route(data.raw)

        assertTrue(route is UniversalQrScanRoute.WatchPairing)
        val pairing = route as UniversalQrScanRoute.WatchPairing
        assertEquals(data.device, pairing.qr.deviceId)
        assertEquals(data.install, pairing.qr.installId)
        val secret = data.fixture.getJSONObject("descriptor").getString("secret")
        assertFalse(pairing.toString().contains(secret))
        pairing.qr.destroy()
    }

    @Test
    fun watchPairingQrWithSurroundingWhitespaceStillRoutesToWatchPairing() {
        val router = UniversalQrScanRouter(now = { data.now })

        val route = router.route("  \n${data.raw}\t  ")

        assertTrue(route is UniversalQrScanRoute.WatchPairing)
        val pairing = route as UniversalQrScanRoute.WatchPairing
        assertEquals(data.device, pairing.qr.deviceId)
        pairing.qr.destroy()
    }

    @Test
    fun unrecognizedUrlsPlainTextMalformedAndBlankRouteToUnsupportedWithFriendlyMessage() {
        val router = UniversalQrScanRouter(now = { data.now })
        val unsupportedPayloads = listOf(
            "https://example.com/article/123",
            "http://rss.example.com/feed.xml",
            "weixin://wxpay/bizpayurl?pr=123456",
            "hello world",
            "1234567890",
            "{not valid json}",
            "",
            "   \n\t  "
        )

        for (payload in unsupportedPayloads) {
            val route = router.route(payload)
            assertTrue("Expected Unsupported for '$payload'", route is UniversalQrScanRoute.Unsupported)
            val unsupported = route as UniversalQrScanRoute.Unsupported
            assertEquals(UniversalQrScanRoute.DEFAULT_UNSUPPORTED_MESSAGE, unsupported.message)
            assertFalse(unsupported.toString().contains("wxpay"))
        }
    }

    @Test
    fun malformedOrExpiredWatchPairingPrefixRoutesToUnsupportedWithPairingHint() {
        val router = UniversalQrScanRouter(now = { data.now })

        val malformed = router.route("wrss-pair:not-valid-base64!!!")
        assertTrue(malformed is UniversalQrScanRoute.Unsupported)
        assertEquals("请扫描手表上未过期的联网配对码", (malformed as UniversalQrScanRoute.Unsupported).message)

        val expiredDescriptor = JSONObject(data.fixture.getJSONObject("descriptor").toString())
            .put("expiresAt", data.now - 1_000L)
        val expiredRaw = "wrss-pair:" + Base64.getUrlEncoder().withoutPadding()
            .encodeToString(expiredDescriptor.toString().toByteArray(Charsets.UTF_8))
        val expired = router.route(expiredRaw)
        assertTrue(expired is UniversalQrScanRoute.Unsupported)
        assertEquals("请扫描手表上未过期的联网配对码", (expired as UniversalQrScanRoute.Unsupported).message)
    }

    @Test
    fun customHandlersCanBeRegisteredWithoutReplacingWatchPairingHandler() {
        val customHandler = UniversalQrScanHandler { raw, _ ->
            if (raw.startsWith("https://rss.example.com/")) {
                UniversalQrScanRoute.Unsupported(rawText = raw, message = "custom-rss-handler")
            } else {
                null
            }
        }
        val router = UniversalQrScanRouter(
            handlers = UniversalQrScanRouter.defaultHandlers() + customHandler,
            now = { data.now }
        )

        val watchRoute = router.route(data.raw)
        assertTrue(watchRoute is UniversalQrScanRoute.WatchPairing)
        (watchRoute as UniversalQrScanRoute.WatchPairing).qr.destroy()

        val customRoute = router.route("https://rss.example.com/feed.xml")
        assertTrue(customRoute is UniversalQrScanRoute.Unsupported)
        assertEquals("custom-rss-handler", (customRoute as UniversalQrScanRoute.Unsupported).message)

        val fallbackRoute = router.route("plain text")
        assertTrue(fallbackRoute is UniversalQrScanRoute.Unsupported)
        assertEquals(UniversalQrScanRoute.DEFAULT_UNSUPPORTED_MESSAGE, (fallbackRoute as UniversalQrScanRoute.Unsupported).message)
    }

    @Test
    fun viewModelUniversalQrCallbackKeepsScanningOnUnsupportedAndPairsOnValidWatchQrEvenWithoutCloud() = runTest {
        val ports = AccountOnlyPorts()
        val vm = WatchPairingViewModel(ports, backgroundScope, { data.now }, { testScheduler.currentTime })
        vm.startScan(cameraPermissionGranted = true)
        runCurrent()
        assertEquals(WatchPairingState.Scanning(PairingCameraPermission.GRANTED), vm.state.value)

        val unsupportedEvents = mutableListOf<UniversalQrScanRoute.Unsupported>()
        val callback = vm.universalQrCallback(
            router = UniversalQrScanRouter(now = { data.now }),
            onUnsupported = { unsupportedEvents += it }
        )

        callback("https://example.com/not-a-watch-qr")
        runCurrent()
        assertEquals(1, unsupportedEvents.size)
        assertEquals(UniversalQrScanRoute.DEFAULT_UNSUPPORTED_MESSAGE, unsupportedEvents.single().message)
        assertEquals(WatchPairingState.Scanning(PairingCameraPermission.GRANTED), vm.state.value)
        assertEquals(0, ports.opens)

        callback(data.raw)
        runCurrent()
        assertTrue(vm.state.value is WatchPairingState.Confirming)
        assertEquals(1, ports.opens)
        vm.cancel()
    }

    private inner class AccountOnlyPorts : WatchPairingPorts {
        override val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
        var opens = 0

        override fun currentOwner(): PairingOwner = data.owner
        override suspend fun prepareCloud(owner: PairingOwner): PairingCloudPreparation =
            PairingCloudPreparation.AccountOnly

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
                        .put("confirmation", JSONObject().put("phone", "pending").put("watch", "pending"))
                        .put("accountConflict", false)
                    "pairingStatus" -> JSONObject()
                        .put("success", true)
                        .put("action", "pairingStatus")
                        .put("confirmation", JSONObject().put("phone", message.getString("decision")).put("watch", "pending"))
                        .put("accountConflict", false)
                    else -> error("unexpected action: ${message.optString("action")}")
                }

                override fun invalidate() = Unit
                override suspend fun close() {
                    qr.destroy()
                }
            }
        }

        override suspend fun issueCredentials(qr: WatchPairingQr, owner: PairingOwner): WatchDeviceToken =
            WatchDeviceToken("access", data.now + 100_000, "refresh", data.now + 200_000, WatchEntitlementSnapshot())

        override suspend fun grantCloud(qr: WatchPairingQr, preparedSpki: String, owner: PairingOwner): PairingCloudGrant =
            data.grant(qr)

        override suspend fun requestWatchQr(): WatchQrRequest = WatchQrRequest.Opened
    }
}

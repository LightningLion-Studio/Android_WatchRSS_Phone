package com.lightningstudio.watchrss.phone

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import com.lightningstudio.watchrss.phone.pairing.WatchPairingDeepLink
import com.lightningstudio.watchrss.phone.pairing.WatchPairingState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowApplication
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(
    application = PhoneCompanionApplication::class,
    sdk = [35],
    shadows = [WatchPairingActivityTest.OfflineApplicationShadow::class]
)
class WatchPairingActivityTest {
    @Test
    fun pairingStaysOpenWithoutCloudEntryAccess() {
        val application = RuntimeEnvironment.getApplication() as PhoneCompanionApplication
        assertFalse(application.container.cloudSyncService.canOpenCloudSync())

        val controller = Robolectric.buildActivity(
            WatchPairingActivity::class.java,
            WatchPairingActivity.createIntent(application)
        ).create().start().visible()
        try {
            ShadowLooper.idleMainLooper(500L)
            assertFalse("Account-only pairing must stay open", controller.get().isFinishing)
        } finally {
            controller.stop().destroy()
        }
    }

    @Test
    fun universalScannerStaysOpenWithoutCloudEntryAccess() {
        val application = RuntimeEnvironment.getApplication() as PhoneCompanionApplication
        assertFalse(application.container.cloudSyncService.canOpenCloudSync())

        val controller = Robolectric.buildActivity(
            WatchPairingActivity::class.java,
            WatchPairingActivity.createUniversalScannerIntent(application)
        ).create().start().visible()
        try {
            ShadowLooper.idleMainLooper(500L)
            assertFalse("Universal scanner must stay open without cloud entry access", controller.get().isFinishing)
        } finally {
            controller.stop().destroy()
        }
    }

    @Test
    fun deepLinkColdAndWarmLaunchHandlesNewIntentAndDoesNotCrash() {
        val application = RuntimeEnvironment.getApplication() as PhoneCompanionApplication
        val coldIntent = WatchPairingActivity.createDeepLinkIntent(application, "wrss-pair:invalid-test")
        assertEquals("wrss-pair:invalid-test", WatchPairingDeepLink.extractRawUri(coldIntent))

        val controller = Robolectric.buildActivity(WatchPairingActivity::class.java, coldIntent)
            .create().start().resume().visible()
        try {
            ShadowLooper.idleMainLooper(500L)
            val activity = controller.get()
            assertFalse("DeepLink pairing activity must stay open", activity.isFinishing)
            // Offline test container has no logged-in owner, so it must enter NeedsLogin (not Scanning).
            assertTrue(
                "Expected NeedsLogin or Failed instead of Scanning, got ${activity.pairingViewModel.state.value}",
                activity.pairingViewModel.state.value is WatchPairingState.NeedsLogin ||
                    activity.pairingViewModel.state.value is WatchPairingState.Failed
            )

            // Warm launch via onNewIntent updates activity intent cleanly without crashing.
            val warmIntent = Intent(Intent.ACTION_VIEW, Uri.parse("wrss-pair:v1?t=2"))
            controller.newIntent(warmIntent)
            ShadowLooper.idleMainLooper(500L)
            assertFalse(activity.isFinishing)
            assertEquals("wrss-pair:v1?t=2", activity.intent.dataString)

            // Saving instance state records the consumed DeepLink URI to avoid re-triggering on rotation.
            val outState = Bundle()
            controller.saveInstanceState(outState)
            assertEquals("wrss-pair:v1?t=2", outState.getString("consumed_deep_link_uri"))
        } finally {
            controller.stop().destroy()
        }
    }

    @Implements(PhoneCompanionApplication::class)
    class OfflineApplicationShadow : ShadowApplication() {
        // Keep app-wide startup, account refresh and telemetry out of this activity test.
        @Implementation
        fun onCreate() = Unit
    }
}

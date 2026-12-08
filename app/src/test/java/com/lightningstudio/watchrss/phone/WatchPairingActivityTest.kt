package com.lightningstudio.watchrss.phone

import org.junit.Assert.assertFalse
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

    @Implements(PhoneCompanionApplication::class)
    class OfflineApplicationShadow : ShadowApplication() {
        // Keep app-wide startup, account refresh and telemetry out of this activity test.
        @Implementation
        fun onCreate() = Unit
    }
}

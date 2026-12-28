package com.lightningstudio.watchrss.phone.ui

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.lightningstudio.watchrss.phone.ui.theme.WatchRssPhoneTheme
import com.lightningstudio.watchrss.phone.viewmodel.MainSyncProgressUi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], qualifiers = "w320dp-h720dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SyncStatusCardTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun narrowCardKeepsAccessibleDetailsInHeaderDuringSync() = verifyDetails(busy = true)

    @Test
    @Config(qualifiers = "w412dp-h915dp-xhdpi")
    fun idleCardOpensDetailsWithoutAnExtraRow() = verifyDetails(busy = false)

    private fun verifyDetails(busy: Boolean) {
        var opens = 0
        compose.setContent {
            WatchRssPhoneTheme {
                Box(Modifier.fillMaxWidth().padding(16.dp)) {
                    SyncStatusCard(
                        transportLabel = "RFCOMM",
                        message = null,
                        error = null,
                        syncProgress = if (busy) MainSyncProgressUi("正在传输", 40) else null,
                        isBusy = busy,
                        onSyncLibrary = {},
                        onForceFullSync = {},
                        onReplaceWatchWithPhone = {},
                        onReplacePhoneWithWatch = {},
                        onClearPhoneLibrary = {},
                        onClearWatchLibrary = {},
                        onExportBluetoothLog = {},
                        onDismissMessage = {},
                        onOpenTaskDetails = { opens++ }
                    )
                }
            }
        }
        val details = compose.onNodeWithTag("dashboard_sync_details")
            .assertContentDescriptionEquals("同步任务详情")
            .assertHasClickAction().assertIsEnabled().assertIsDisplayed()
            .assertWidthIsEqualTo(48.dp).assertHeightIsEqualTo(48.dp)
        compose.onNodeWithText("同步任务详情").assertDoesNotExist()
        val title = compose.onNodeWithText("手表同步").fetchSemanticsNode().boundsInRoot
        val icon = details.fetchSemanticsNode().boundsInRoot
        assertTrue(title.right <= icon.left && title.bottom > icon.top && title.top < icon.bottom)
        if (busy) compose.onNodeWithText("40%").assertIsDisplayed()
        for (tag in listOf("dashboard_sync_watch", "dashboard_export_log")) {
            val action = compose.onNodeWithTag(tag).assertIsDisplayed()
            if (busy) action.assertIsNotEnabled() else action.assertIsEnabled()
        }
        details.performClick()
        compose.runOnIdle { assertEquals(1, opens) }
    }
}

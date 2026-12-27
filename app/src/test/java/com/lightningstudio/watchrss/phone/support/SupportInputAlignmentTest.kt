package com.lightningstudio.watchrss.phone.support

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.lightningstudio.watchrss.phone.PhoneCompanionApplication
import com.lightningstudio.watchrss.phone.SupportScreen
import com.lightningstudio.watchrss.phone.WatchPairingActivityTest.OfflineApplicationShadow
import com.lightningstudio.watchrss.phone.account.AccountEnvironment
import com.lightningstudio.watchrss.phone.account.PhoneAccountSession
import com.lightningstudio.watchrss.phone.data.ai.AiDisclosureRepository
import com.lightningstudio.watchrss.phone.ui.theme.WatchRssPhoneTheme
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.util.ReflectionHelpers
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(application = PhoneCompanionApplication::class, sdk = [35],
    shadows = [OfflineApplicationShadow::class], qualifiers = "w347dp-h754dp-560dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SupportInputAlignmentTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private var cursor = 0
    private fun open() {
        val app = compose.activity.application as PhoneCompanionApplication
        val offline = OkHttpClient.Builder().addInterceptor { throw IOException("offline fixture") }.build()
        ReflectionHelpers.setField(app.container, "aiDisclosureRepository\$delegate", lazy {
            AiDisclosureRepository("https://example.invalid", offline, { null }, {}, { null })
        })
        val sessions = MutableStateFlow<PhoneAccountSession?>(null)
        val client = SupportClient(AccountEnvironment(backendBaseUrl = "http://127.0.0.1:1", supabaseAnonKey = "test"), sessions)
        lateinit var vm: SupportViewModel
        compose.runOnUiThread { vm = SupportViewModel(app, sessions, client) }
        compose.setContent {
            WatchRssPhoneTheme(dynamicColor = false) {
                cursor = MaterialTheme.colorScheme.primary.toArgb()
                SupportScreen(SupportState(user = "fixture", loading = false, accepted = true), vm, {}, {}, {})
            }
        }
    }

    private fun capture(): Bitmap = compose.runOnIdle {
        val view = compose.activity.window.decorView
        Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { bitmap ->
            view.draw(Canvas(bitmap))
        }
    }

    @Test fun placeholderAndCaretAlignWithSendButton() {
        open()
        val input = compose.onNodeWithTag("support_input").performClick()
        val send = compose.onNodeWithTag("support_send").assertIsNotEnabled()
        val center = send.fetchSemanticsNode().boundsInWindow.center.y
        val hint = compose.onNodeWithText("描述您的问题", useUnmergedTree = true)
            .fetchSemanticsNode().boundsInWindow
        // Check the actual rendered caret, including the typed state without a placeholder.
        val image = capture()
        assertEquals(center, hint.center.y, 1f)
        input.performTextInput("测试")
        send.assertIsEnabled()
        val filled = capture()
        for (frame in listOf(image, filled)) {
            val rows = (hint.top.toInt() - 20..hint.bottom.toInt() + 20).filter { y ->
                (hint.left.toInt()..hint.right.toInt()).any { x -> frame.getPixel(x, y) == cursor }
            }
            assertTrue("Missing caret", rows.isNotEmpty())
            assertEquals(center, (rows.first() + rows.last() + 1) / 2f, 1f)
        }
    }

    @Test @Config(qualifiers = "w320dp-h720dp-xhdpi")
    fun fieldGrowsToFiveLinesAndThenScrolls() {
        open()
        val field = compose.onNodeWithTag("support_input").performClick()
        fun height() = field.fetchSemanticsNode().boundsInRoot.height
        val single = height()
        field.performTextInput("第一行\n第二行")
        val two = height()
        field.performTextReplacement("一\n二\n三\n四\n五")
        val five = height()
        field.performTextReplacement("一\n二\n三\n四\n五\n六")
        assertTrue(single < two && two < five)
        assertEquals(five, height(), 1f)
        field.assertTextEquals("一\n二\n三\n四\n五\n六")
        compose.onNodeWithTag("support_send").assertIsEnabled()
    }
}

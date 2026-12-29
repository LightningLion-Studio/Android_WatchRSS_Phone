package com.lightningstudio.watchrss.phone

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.lightningstudio.watchrss.phone.privacy.PhonePrivacyConsentStore
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PhoneLoginSmsDeviceTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun sendFailureIsVisibleAtTheInputWithoutAnOtpOrCooldown() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue("Requires an isolated phone with initial setup complete",
            PhonePrivacyConsentStore(context).isOobeComplete() &&
                (context.applicationContext as PhoneCompanionApplication).container.accountRepository.session.value == null)
        val login = AccountActivity.createIntent(context, finishAfterLogin = true, reauthenticate = true)
        ActivityScenario.launch<AccountActivity>(login).use {
            compose.waitUntil(10_000) {
                compose.onAllNodesWithText("发送验证码").fetchSemanticsNodes().size == 1
            }
            val phone = compose.onAllNodes(hasSetTextAction())[0]
            phone.performClick()
            phone.performTextInput("1380000000")
            compose.onNodeWithText("10/11").assertIsDisplayed()
            compose.onNodeWithText("发送验证码").assertIsEnabled().performClick()
            val error = "手机号应为 11 位，当前 10 位（L10）"
            compose.waitUntil(5_000) {
                compose.onAllNodesWithText(error).fetchSemanticsNodes().size == 1
            }
            compose.onNodeWithText(error).assertIsDisplayed()
            compose.onNodeWithText("发送验证码").assertIsEnabled()
            phone.assertIsEnabled().performTextInput("0")
            compose.onNodeWithText(error).assertDoesNotExist()
            compose.onNodeWithText("11/11").assertIsDisplayed()
        }
    }
}

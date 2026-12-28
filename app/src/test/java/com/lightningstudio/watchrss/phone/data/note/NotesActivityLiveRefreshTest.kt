package com.lightningstudio.watchrss.phone.data.note

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.lifecycle.Lifecycle
import com.lightningstudio.watchrss.phone.NotesActivity
import com.lightningstudio.watchrss.phone.PhoneCompanionApplication
import com.lightningstudio.watchrss.phone.WatchPairingActivityTest.OfflineApplicationShadow
import com.lightningstudio.watchrss.phone.data.db.PhoneCompanionDatabase
import com.lightningstudio.watchrss.phone.syncv3.SyncV3Entity
import com.lightningstudio.watchrss.phone.syncv3.SyncV3EntityKey
import com.lightningstudio.watchrss.phone.syncv3.SyncV3Keys
import com.lightningstudio.watchrss.phone.syncv3.SyncV3RoomStore
import com.lightningstudio.watchrss.phone.syncv3.v3Cid
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(application = PhoneCompanionApplication::class, sdk = [35], shadows = [OfflineApplicationShadow::class])
class NotesActivityLiveRefreshTest {
    @get:Rule val compose = createAndroidComposeRule<NotesActivity>()

    @Test fun observeNotesRendersRemoteInsertAndEditInTheSameResumedActivity() {
        val activity = compose.activity
        val container = (activity.application as PhoneCompanionApplication).container
        val room = ReflectionHelpers.callInstanceMethod<PhoneCompanionDatabase>(container, "getDatabase")
        val keys = SyncV3Keys("11111111-2222-4333-8444-555555555555") { ByteArray(32) }
        val store = runBlocking(Dispatchers.IO) { SyncV3RoomStore(room, "live", keys, "phone", {}) }
        compose.waitForIdle()
        for (revision in 1..2) {
            val title = "Remote note $revision"
            runBlocking(Dispatchers.IO) {
                val body = "Remote text $revision"
                val hash = v3Cid(body.toByteArray())
                store.rememberNote(hash, body)
                val note = SyncV3Entity(SyncV3EntityKey("note", "live-note"), revision.toString(),
                    "173568960000$revision-0000-watch", JSONObject().put("noteId", "live-note")
                        .put("title", title).put("contentSha256", hash))
                if (revision == 1) store.adopt("library", "1", listOf(note), union = false, writable = true)
                else store.apply("library", "2", listOf(note))
            }
            compose.waitUntil(10_000) { compose.onAllNodesWithText(title).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(title).assertIsDisplayed()
            assertSame(activity, compose.activity)
            compose.runOnIdle { assertEquals(Lifecycle.State.RESUMED, activity.lifecycle.currentState) }
        }
        compose.onNodeWithText("Remote note 1").assertDoesNotExist()
    }
}

package com.lightningstudio.watchrss.phone.syncv3

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.lightningstudio.watchrss.phone.data.db.PhoneCompanionDatabase
import com.lightningstudio.watchrss.phone.syncv2.SyncV2PhoneApply
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class SyncV3CursorBudgetTest {
    private lateinit var room: PhoneCompanionDatabase
    private val db get() = room.openHelper.writableDatabase
    private val keys = SyncV3Keys("11111111-2222-4333-8444-555555555555") { ByteArray(32) }
    private val codec = SyncV3OpCodec(keys)
    private val device = "11111111-2222-4333-8444-555555555556"
    private val clock = 1735689600000L

    @Before fun open() {
        room = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), PhoneCompanionDatabase::class.java)
            .allowMainThreadQueries().build()
    }
    @After fun close() = room.close()

    private fun store() = SyncV3RoomStore(room, "scope", keys, device, {})
    private fun item(i: Int) = v3Cid("article-$i".toByteArray())
    private fun fill(groups: Int, count: Int) {
        val writer = SyncV2PhoneApply(db)
        room.runInTransaction(Runnable {
            repeat(groups) { group ->
                val feed = "https://example.org/feed/$group"
                writer.upsert("phone_rss_sources", listOf("url"), JSONObject().put("url", feed))
                for (i in group until count step groups) {
                    writer.upsert("phone_articles", listOf("articleId"), JSONObject().put("articleId", item(i))
                        .put("url", "https://example.org/articles/$i").put("rssSourceUrl", feed)
                        .put("importedAt", clock - 1000L + i).put("isRead", false)
                        .put("readingPositionChangedAt", clock + i % 867))
                }
            }
        })
    }

    private fun set(i: Int, read: Boolean, time: Long) = db.execSQL(
        "UPDATE phone_articles SET isRead=?, readingPositionChangedAt=? WHERE articleId=?",
        arrayOf<Any>(if (read) 1 else 0, time, item(i)))

    private fun snapshot() = SyncV3RoomModel(room, keys, device).capture(emptyMap()).map {
        it.entity.copy(version = "1", hlc = SyncV3HlcClock.format(clock + 1_000, 0, device))
    }

    @Test fun sevenNormalizedWatchCursorsSurvivePhonePullAndRestartWithoutEcho() {
        fill(7, 885)
        set(0, true, clock + 900)
        val incoming = snapshot()
        val cursors = incoming.filter { it.key.type == "channel_cursor" }
        assertEquals(7, cursors.size)
        assertEquals(1, cursors.sumOf { it.payload.getJSONObject("itemStamps").length() })
        val sealed = incoming.map { entity ->
            val wire = SyncV3Intent(entity, "0").write(codec, 1)
            entity.copy(payload = codec.open(wire))
        }
        set(0, false, clock)
        val store = store()
        assertTrue(store.adopt("library", "1", sealed, union = false, writable = true))
        assertEquals(1, db.v3Rows("SELECT articleId FROM phone_articles WHERE isRead=1").size)
        assertEquals(884, db.v3Rows("SELECT articleId FROM phone_articles WHERE isRead=0 AND readingPositionChangedAt>0").size)
        assertTrue(store.pending().isEmpty())
        val reopened = store()
        reopened.apply("library", "2", sealed.map { it.copy(version = "2") })
        assertTrue(reopened.pending().isEmpty())
        assertTrue(reopened.shelvedPublishKeys().isEmpty())
        set(2, true, clock + 1200)
        val one = reopened.pending().single()
        assertEquals("channel_cursor", one.entity.key.type)
        assertEquals(1, codec.open(one.write(codec, 1)).getJSONObject("itemStamps").length())
        reopened.acknowledge(one, one.entity.copy(version = "3"))
        assertTrue(store().pending().isEmpty())
    }

    @Test fun revertingShelvedReadDoesNotLeaveStaleBlocker() {
        fill(1, 3)
        val store = store()
        assertTrue(store.adopt("library", "1", snapshot(), union = false, writable = true))
        set(1, true, clock + 1100)
        val one = store.pending().single()
        store.shelvePublish(one, "client_state_limit")
        assertTrue(store.pending().isEmpty())
        assertEquals("client_state_limit", store.shelvedPublishKeys()[one.entity.key])
        set(1, false, clock + 1200)
        val reopened = store()
        assertTrue(reopened.pending().isEmpty())
        assertTrue(reopened.shelvedPublishKeys().isEmpty())
    }

    @Test fun redundantDefaultStampsDoNotBlockTheNextRead() {
        fill(1, 109)
        val incoming = snapshot()
        val cursor = incoming.single { it.key.type == "channel_cursor" }
        val payload = cursor.payload
        db.execSQL("UPDATE phone_articles SET readingPositionChangedAt=0")
        repeat(108) { i -> payload.getJSONObject("itemStamps").put(item(i), JSONObject()
            .put("read", JSONObject().put("hlc", payload.getString("readCursorHlc")).put("v", 0))) }
        assertTrue(jsonBytes(payload).size <= 16368)
        val store = store()
        assertTrue(store.adopt("library", "1", incoming, union = false, writable = true))
        set(108, true, clock + 1100)
        val one = store.pending().single()
        val decoded = codec.open(one.write(codec, 1))
        assertEquals(listOf(item(108)), decoded.getJSONArray("extraReadItemIds").strings())
        assertEquals(1, decoded.getJSONObject("itemStamps").length())
    }

    @Test fun lateReadDoesNotSilentlyAcknowledgeNewerUnread() {
        fill(1, 3)
        val store = store()
        assertTrue(store.adopt("library", "1", snapshot(), union = false, writable = true))
        set(1, true, clock + 1000)
        val late = snapshot().single { it.key.type == "channel_cursor" }.copy(version = "2")
        set(1, false, clock + 1200)
        store.apply("library", "2", listOf(late))
        assertEquals(0, db.v3Rows("SELECT articleId FROM phone_articles WHERE isRead=1").size)
        val repair = store().pending().single()
        assertEquals("2", repair.expectedVersion)
        val payload = codec.open(repair.write(codec, 1))
        assertTrue(payload.getJSONArray("extraReadItemIds").strings().isEmpty())
        val stamp = payload.getJSONObject("itemStamps").getJSONObject(item(1)).getJSONObject("read")
        assertEquals(0, stamp.getInt("v"))
        assertEquals(clock + 1200, stampTime(stamp.getString("hlc")))
        store.acknowledge(repair, repair.entity.copy(version = "3"))
        assertTrue(store().pending().isEmpty())
    }

    @Test fun independentClocksAreNotCollapsedEvenWhenTheCursorRemainsTooLarge() {
        fill(1, 109)
        val incoming = snapshot()
        val payload = incoming.single { it.key.type == "channel_cursor" }.payload
        db.execSQL("UPDATE phone_articles SET readingPositionChangedAt=0")
        repeat(108) { i ->
            val stamp = SyncV3HlcClock.format(clock + i, 0, device)
            payload.getJSONObject("itemStamps").put(item(i), JSONObject()
                .put("read", JSONObject().put("hlc", stamp).put("v", 0)))
        }
        val store = store()
        assertTrue(store.adopt("library", "1", incoming, union = false, writable = true))
        set(108, true, clock + 1100)
        val one = store.pending().single()
        assertEquals(109, one.entity.payload.getJSONObject("itemStamps").length())
        assertEquals("client_state_limit", assertThrows(SyncV3Error::class.java) { one.write(codec, 1) }.code)
        store.shelvePublish(one, "client_state_limit")
        val reopened = store()
        assertTrue(reopened.pending().isEmpty())
        assertEquals("client_state_limit", reopened.shelvedPublishKeys()[one.entity.key])
    }

    @Test fun twoConsecutiveConflictsDoNotResurrectOlderRead() {
        fill(1, 3)
        set(1, true, clock + 1000)
        val incoming = snapshot()
        val before = incoming.single { it.key.type == "channel_cursor" }
        val store = store()
        assertTrue(store.adopt("library", "1", incoming, union = false, writable = true))
        set(1, false, clock + 1500)
        val correction = store.pending().single()
        val times = mapOf(item(1) to clock)
        val first = SyncV3Merge.channelCursor(correction.entity.payload, before.payload, times)
        val late = before.payload.copyJson()
        late.getJSONObject("itemStamps").getJSONObject(item(1)).getJSONObject("read")
            .put("hlc", SyncV3HlcClock.format(clock + 1200, 0, device))
        val result = SyncV3Merge.channelCursor(first, late, times)
        assertTrue(result.getJSONArray("extraReadItemIds").strings().isEmpty())
        assertEquals(clock + 1500, stampTime(result.getJSONObject("itemStamps").getJSONObject(item(1))
            .getJSONObject("read").getString("hlc")))
    }
}

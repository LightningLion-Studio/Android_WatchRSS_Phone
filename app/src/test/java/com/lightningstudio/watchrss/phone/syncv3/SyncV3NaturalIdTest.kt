package com.lightningstudio.watchrss.phone.syncv3

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.lightningstudio.watchrss.phone.data.db.PhoneCompanionDatabase
import com.lightningstudio.watchrss.phone.syncv2.SyncV2PhoneApply
import com.lightningstudio.watchrss.phone.syncv2.SyncV2PhoneProduct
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
class SyncV3NaturalIdTest {
    private lateinit var room: PhoneCompanionDatabase
    private val db get() = room.openHelper.writableDatabase
    private val writer get() = SyncV2PhoneApply(db)
    private val feed = "https://example.org/feed"
    private val account = "11111111-2222-4333-8444-555555555555"
    private val keys = SyncV3Keys(account) { version ->
        if (version in 3L..4L) ByteArray(32) { version.toByte() } else null
    }
    private val status = JSONObject().put("naturalIdKeyVersion", 3).put("activeKeyVersion", 4)
    private val channel = "bb2ff1b1866477ba8188ff79c5e4f938"
    private val bookmark = "4498dd6394d01bc88eb86d7f19e4bd48"
    private val hash = v3Cid("cached".toByteArray())

    @Before fun open() {
        room = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), PhoneCompanionDatabase::class.java)
            .allowMainThreadQueries().build()
    }
    @After fun close() = room.close()

    private fun insertFeed() = writer.upsert("phone_rss_sources", listOf("url"), JSONObject().put("url", feed))
    private fun article(star: Boolean, changed: Long, source: String = feed) =
        writer.upsert("phone_articles", listOf("articleId"), JSONObject().put("articleId", "cached")
            .put("url", "https://example.org/cached").put("rssSourceUrl", source).put("importedAt", 100)
            .put("favoriteSaved", star).put("favoriteChangedAt", changed))

    @Test fun verifiedChainHeadOnlyAndRotationKeepsIdentity() {
        val classic = SyncV3Keys(account) { ByteArray(32) }
        classic.selectNaturalIdVersion(JSONObject(), 1)
        assertEquals(classic.entityId(1, "channel", feed), classic.naturalId("channel", feed))
        for (v in listOf(null, "3", 3.5, 0, -1, 1, 4)) {
            keys.selectNaturalIdVersion(JSONObject().put("naturalIdKeyVersion", v), 3)
            assertNull(keys.naturalId("channel", feed))
        }
        keys.selectNaturalIdVersion(status, null)
        assertNull(keys.naturalId("channel", feed))
        keys.selectNaturalIdVersion(status, 3)
        assertEquals(channel, keys.naturalId("channel", feed))
        assertEquals(bookmark, keys.naturalId("bookmark", "$channel\ncached"))
    }

    @Test fun missingRootDefersOnlyNewNaturalIdsAndBlocksIncompleteMigration() {
        insertFeed()
        article(true, 200)
        writer.upsert("note_folders", listOf("folderId"), JSONObject().put("folderId", "folder")
            .put("name", "Folder").put("updatedAt", 11))
        val model = SyncV3RoomModel(room, keys, "phone")
        keys.selectNaturalIdVersion(JSONObject(), 3)
        assertEquals(listOf("folder"), model.capture(emptyMap()).map { it.entity.key.type })
        assertTrue(model.naturalIdPending)
        val pending = SyncV3RoomStore(room, "account", keys, "phone", {})
        assertEquals(listOf("folder"), pending.pending().map { it.entity.key.type })
        assertEquals(SyncV3PendingReason.NATURAL_ID, pending.pendingReason())
        try {
            model.capture(emptyMap(), fence = SyncV2PhoneProduct.V3FenceHead(emptyMap(), emptyMap(), emptyList()))
            fail("must not activate an incomplete projection")
        } catch (error: SyncV3Error) { assertEquals("natural_id_unavailable", error.code) }
        keys.selectNaturalIdVersion(status, 3)
        val resumed = model.capture(emptyMap()).associate { it.entity.key to it.entity }
        assertFalse(model.naturalIdPending)
        assertTrue(resumed.containsKey(SyncV3EntityKey("channel", channel)))
        assertTrue(resumed.containsKey(SyncV3EntityKey("bookmark", bookmark)))
        // Reopen as a later synchronization round. No extra local edit is needed.
        val reopened = SyncV3RoomStore(room, "account", keys, "phone", {})
        assertEquals(resumed.keys, reopened.pending().map { it.entity.key }.toSet())
        assertNull(reopened.pendingReason())
        keys.selectNaturalIdVersion(JSONObject(), 3)
        assertEquals(resumed.keys, model.capture(resumed).map { it.entity.key }.toSet())
        assertFalse(model.naturalIdPending)
    }

    @Test fun frozenSparseFavoriteAndIndependentArticleProduceOneCompleteBookmark() {
        keys.selectNaturalIdVersion(status, 3)
        insertFeed()
        article(false, 0)
        db.execSQL("UPDATE phone_articles SET independentSaved=1, independentChangedAt=190")
        val sparse = JSONObject().put("sourceId", "feed").put("articleIdHash", hash)
            .put("favoriteSaved", true).put("favoriteChangedAt", 240)
        val head = SyncV2PhoneProduct.V3FenceHead(emptyMap(), mapOf(feed to "feed"), listOf(sparse))
        val entry = SyncV3RoomModel(room, keys, "phone").capture(emptyMap(), fence = head)
            .single { it.entity.key.type == "bookmark" }.entity
        assertEquals(bookmark, entry.key.id)
        assertTrue(entry.payload.flag("starred"))
        assertTrue(entry.payload.flag("independent"))
        assertEquals("cached", entry.payload.getString("articleId"))
    }

    @Test fun sameArticleInAnotherFeedNeverBorrowsTheFirstBookmarkId() {
        keys.selectNaturalIdVersion(status, 3)
        insertFeed()
        article(true, 100)
        val model = SyncV3RoomModel(room, keys, "phone")
        val first = model.capture(emptyMap()).associate { it.entity.key to it.entity }
        val other = "https://second.example.org/feed"
        writer.upsert("phone_rss_sources", listOf("url"), JSONObject().put("url", other))
        db.execSQL("UPDATE phone_articles SET rssSourceUrl=?", arrayOf(other))
        val next = model.capture(first).single { it.entity.key.type == "bookmark" }.entity
        val otherChannel = keys.entityId(3, "channel", other)
        assertEquals(keys.entityId(3, "bookmark", "$otherChannel\ncached"), next.key.id)
        assertNotEquals(bookmark, next.key.id)
    }

    @Test fun cursorAdvancePreservesUnreadGapsOrRefusesOverflow() {
        keys.selectNaturalIdVersion(status, 3)
        insertFeed()
        article(false, 0)
        fun insert(prefix: String, count: Int, read: Boolean) = room.runInTransaction(Runnable {
            repeat(count) { index ->
                val id = prefix + index
                writer.upsert("phone_articles", listOf("articleId"), JSONObject().put("articleId", id)
                    .put("url", "https://example.org/$id").put("rssSourceUrl", feed)
                    .put("importedAt", if (read) 200 + index else 100).put("isRead", read)
                    .put("readingPositionChangedAt", if (read) 1000 + index else 0))
            }
        })
        insert("read", 257, true)
        val model = SyncV3RoomModel(room, keys, "phone")
        val cursor = model.capture(emptyMap()).single { it.entity.key.type == "channel_cursor" }.entity
        assertEquals(200L, cursor.payload.getLong("readCursorTimeMs"))
        assertEquals(listOf("cached"), cursor.payload.getJSONArray("unreadExceptionItemIds").strings())
        assertEquals(0, cursor.payload.getJSONObject("itemStamps").getJSONObject("cached").getJSONObject("read").getInt("v"))
        insert("gap", 256, false)
        assertEquals("client_state_limit", assertThrows(SyncV3Error::class.java) { model.capture(emptyMap()) }.code)
    }

    @Test fun lateFeedRestoresHashOnlyReadAndPreservesNewerUnread() {
        keys.selectNaturalIdVersion(status, 3)
        insertFeed()
        val store = SyncV3RoomStore(room, "account", keys, "phone", {})
        val sparse = JSONObject().put("sourceId", "feed").put("articleIdHash", hash)
            .put("isRead", true).put("readingPositionChangedAt", 240)
        val snapshot = store.migrationIntents(SyncV2PhoneProduct.V3FenceHead(emptyMap(), mapOf(feed to "feed"), listOf(sparse)))
            .map { it.entity.copy(version = "1") }
        assertTrue(store.adopt("library", "1", snapshot, union = false, writable = true))
        article(false, 0)
        assertTrue(store.pending().none { it.entity.key.type == "channel_cursor" })
        assertTrue(db.v3Rows("SELECT isRead FROM phone_articles").single().flag("isRead"))
        db.execSQL("UPDATE phone_articles SET isRead=0, readingPositionChangedAt=500")
        val intent = store.pending().single { it.entity.key.type == "channel_cursor" }
        assertEquals(0, intent.entity.payload.getJSONArray("extraReadItemIds").length())
        assertFalse(db.v3Rows("SELECT isRead FROM phone_articles").single().flag("isRead"))
    }

    private fun adoptSparse(mini: Boolean = false): SyncV3RoomStore {
        keys.selectNaturalIdVersion(status, 3)
        insertFeed()
        val store = SyncV3RoomStore(room, "account", keys, "phone", {})
        val sparse = JSONObject().put("sourceId", "feed").put("articleIdHash", hash)
            .put("favoriteSaved", true).put("favoriteChangedAt", 240)
        val snapshot = store.migrationIntents(SyncV2PhoneProduct.V3FenceHead(emptyMap(), mapOf(feed to "feed"), listOf(sparse)))
            .map { it.entity.copy(version = "1") }
        if (mini) snapshot.single { it.key.type == "bookmark" }.payload.put("articleId", hash).put("url", "")
        assertTrue(store.adopt("library", "1", snapshot, union = false, writable = true))
        return store
    }

    @Test fun lateFeedRefreshReusesSparseCloudIdentityAndAcknowledgesOnce() {
        val store = adoptSparse()
        assertTrue(db.v3Rows("SELECT articleId FROM phone_articles").isEmpty())
        article(false, 0)
        db.execSQL("UPDATE phone_articles SET independentSaved=1, independentChangedAt=190")
        val match = store.pending().single { it.entity.key.type == "bookmark" }
        assertEquals(keys.entityId(3, "bookmark", "$channel\n$hash"), match.entity.key.id)
        assertEquals("cached", match.entity.payload.getString("articleId"))
        assertEquals(hash, match.entity.payload.getString("itemId"))
        assertTrue(match.entity.payload.flag("starred"))
        assertTrue(match.entity.payload.flag("independent"))
        assertTrue(db.v3Rows("SELECT favoriteSaved FROM phone_articles").single().flag("favoriteSaved"))
        store.acknowledge(match, match.entity.copy(version = "2"))
        assertTrue(store.pending().none { it.entity.key.type == "bookmark" })
    }

    @Test fun miniHashOnlyBookmarkWaitsForTheRightFeed() {
        val store = adoptSparse(mini = true)
        assertTrue(db.v3Rows("SELECT articleId FROM phone_articles").isEmpty())
        article(false, 0, "https://other.example.org/feed")
        assertTrue(store.pending().none { it.entity.key.type == "bookmark" })
        assertEquals(SyncV3PendingReason.BOOKMARK_METADATA, store.pendingReason())
        db.execSQL("UPDATE phone_articles SET rssSourceUrl=?", arrayOf(feed))
        val match = store.pending().single { it.entity.key.type == "bookmark" }
        assertEquals("cached", match.entity.payload.getString("articleId"))
        assertEquals(hash, match.entity.payload.getString("itemId"))
        assertNull(store.pendingReason())
    }

    @Test fun sparseProjectionDoesNotRevertNewerLocalRemoval() {
        val store = adoptSparse()
        article(false, 500)
        val match = store.pending().single { it.entity.key.type == "bookmark" }
        assertTrue(match.entity.deleted)
        assertEquals(keys.entityId(3, "bookmark", "$channel\n$hash"), match.entity.key.id)
        assertFalse(db.v3Rows("SELECT favoriteSaved FROM phone_articles").single().flag("favoriteSaved"))
    }
}

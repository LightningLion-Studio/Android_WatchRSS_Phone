package com.lightningstudio.watchrss.phone.syncv3

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.NetworkType
import com.lightningstudio.watchrss.phone.data.db.PhoneCompanionDatabase
import com.lightningstudio.watchrss.phone.syncv2.SyncV2PhoneApply
import org.json.JSONArray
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
class SyncV3PhoneRoomTest {
    private lateinit var room: PhoneCompanionDatabase
    private lateinit var store: SyncV3RoomStore
    private val db get() = room.openHelper.writableDatabase
    private val writer get() = SyncV2PhoneApply(db)
    private val hlc = "1735689600000-0000-watch"
    private val book = "a".repeat(64)

    @Before fun open() {
        room = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), PhoneCompanionDatabase::class.java)
            .allowMainThreadQueries().build()
        val keys = SyncV3Keys("11111111-2222-4333-8444-555555555555") { ByteArray(32) }
        store = SyncV3RoomStore(room, "account", keys, "phone", {})
    }

    @After fun close() { room.close() }

    private fun row(type: String, id: String, value: JSONObject, revision: String = "1") =
        SyncV3Entity(SyncV3EntityKey(type, id), revision, hlc, value)

    private fun progress(id: String) = JSONObject().put("bookId", id).put("readMaxOrdinal", 70_000)
        .put("readMaxHlc", hlc).put("currentOrdinal", 99_999).put("cursorHlc", hlc)
        .put("currentOffsetBytes", 6).put("currentProgressMicros", 10_000)
        .put("unreadExceptions", JSONArray()).put("extraRead", JSONArray()).put("starredOrdinals", JSONArray())
        .put("deletedOrdinals", JSONArray()).put("ordinalStamps", JSONObject())

    @Test fun writesBusinessRowsAndCascadesOwnerTombstonesWithoutExpandingThePrefix() {
        val feed = "https://example.org/feed"
        val noteId = "note"
        val text = "plain text"
        val digest = v3Cid(text.toByteArray())
        store.rememberNote(digest, text)
        val cursor = JSONObject().put("channelId", "channel").put("readCursorTimeMs", 0).put("readCursorHlc", hlc)
            .put("itemStamps", JSONObject()).put("extraReadItemIds", JSONArray()).put("unreadExceptionItemIds", JSONArray())
        store.adopt("library", "1", listOf(
            row("book_progress", book, progress(book)),
            row("channel_cursor", "channel", cursor),
            row("bookmark", "bookmark", JSONObject().put("channelId", "channel").put("itemId", "article")
                .put("articleId", "article").put("url", "https://example.org/article").put("starred", true)),
            row("note", noteId, JSONObject().put("noteId", noteId).put("folderId", "folder").put("contentSha256", digest)),
            row("book", book, JSONObject().put("bookId", book).put("chapterCount", 100_000).put("title", "Book")
                .put("legacyBody", JSONObject().put("carrierId", "f".repeat(32)))),
            row("channel", "channel", JSONObject().put("url", feed).put("title", "Feed")),
            row("folder", "folder", JSONObject().put("folderId", "folder").put("name", "Folder"))
        ), union = false)

        assertEquals("Book", JSONObject(db.v3Rows("SELECT stateJson FROM imported_books").single().getString("stateJson")).getString("title"))
        assertEquals(99_999, db.v3Rows("SELECT chapterIndex FROM imported_book_reading").single().getInt("chapterIndex"))
        assertEquals(feed, db.v3Rows("SELECT url FROM phone_rss_sources").single().getString("url"))
        assertTrue(db.v3Rows("SELECT favoriteSaved FROM phone_articles").single().flag("favoriteSaved"))
        assertEquals(text, db.v3Rows("SELECT markdown FROM notes").single().getString("markdown"))
        assertTrue(store.pending().isEmpty())

        val gone = JSONObject().put("deleted", true)
        store.apply("library", "2", listOf(
            row("book_progress", book, progress(book), "2"),
            row("channel_cursor", "channel", cursor, "2"),
            row("book", book, gone, "2"), row("channel", "channel", gone, "2"), row("folder", "folder", gone, "2")
        ))
        assertTrue(db.v3Rows("SELECT bookId FROM imported_book_reading").isEmpty())
        assertTrue(store.entities().none { it.key.type in setOf("book_progress", "channel_cursor") })
        assertTrue(db.v3Rows("SELECT folderId FROM notes").single().isNull("folderId"))
        assertEquals("2", store.cursor()?.after)

        store.invalidateLibrary()
        assertNull(store.cursor())
        assertTrue(store.entities().none { it.payload.has("legacyBody") || it.payload.has("legacyCarrierIds") })
        assertTrue(store.migrationIntents().none { it.entity.payload.has("legacyBody") })
    }

    @Test fun capturesOnlyArticlesWithStateAndKeepsTheOldCasBaseForConcurrentEdits() {
        val url = "https://example.org/feed"
        writer.upsert("phone_rss_sources", listOf("url"), JSONObject().put("url", url))
        repeat(300) { index ->
            writer.upsert("phone_articles", listOf("articleId"), JSONObject().put("articleId", "item-$index")
                .put("url", "https://example.org/$index").put("rssSourceUrl", url).put("importedAt", index + 1)
                .put("favoriteSaved", index == 5))
        }
        val local = store.pending()
        assertEquals(setOf("channel", "bookmark"), local.map { it.entity.key.type }.toSet())
        assertEquals(2, local.size)
        val channel = local.single { it.entity.key.type == "channel" }.entity.copy(version = "1")
        store.adopt("library", "1", listOf(channel), union = false)

        db.execSQL("UPDATE phone_rss_sources SET title='local',updatedAt=1735689600100")
        store.apply("library", "2", listOf(channel.copy(version = "2", payload = channel.payload.copyJson().put("title", "remote"))))
        val pending = store.pending().single { it.entity.key == channel.key }
        assertEquals("1", pending.expectedVersion)
        assertEquals("local", pending.entity.payload.getString("title"))
        assertEquals("2", store.cursor()?.after)
    }

    @Test fun storesConflictCopyAndSchedulesOnlyOnUnmeteredNetwork() {
        val body = "local edit"
        val sha = v3Cid(body.toByteArray())
        store.rememberNote(sha, body)
        val value = JSONObject().put("noteId", "copy").put("conflictOfNoteId", "original").put("contentSha256", sha)
        val copy = row("note", "copy", value, "0")
        repeat(2) { store.saveConflictCopy(SyncV3Intent(copy, "0")) }
        assertEquals("copy", db.v3Rows("SELECT noteId FROM notes").single().getString("noteId"))
        assertEquals("original", store.pending().single().entity.payload.getString("conflictOfNoteId"))
        assertEquals(NetworkType.UNMETERED, SyncV3RepackWorker.constraints().requiredNetworkType)
    }
}

package com.lightningstudio.watchrss.phone.syncv3

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.NetworkType
import com.lightningstudio.watchrss.phone.data.db.PhoneCompanionDatabase
import com.lightningstudio.watchrss.phone.syncv2.SyncV2PhoneApply
import com.lightningstudio.watchrss.phone.syncv2.SyncV2PhoneProduct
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
    private val keys = SyncV3Keys("11111111-2222-4333-8444-555555555555") { ByteArray(32) }
    private val hlc = "1735689600000-0000-watch"
    private val book = "a".repeat(64)

    @Before fun open() {
        room = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), PhoneCompanionDatabase::class.java)
            .allowMainThreadQueries().build()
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

    @Test fun fencedRssProjectsReadStateAndUsesBookmarkNaturalKey() {
        val feed = "https://example.org/feed"
        val source = "public-source-id"
        writer.upsert("phone_rss_sources", listOf("url"), JSONObject().put("url", feed))
        writer.upsert("phone_articles", listOf("articleId"), JSONObject().put("articleId", "cached")
            .put("url", "https://example.org/cached").put("rssSourceUrl", feed).put("importedAt", 100)
            .put("isRead", true).put("readingPositionChangedAt", 200).put("favoriteChangedAt", 170))
        fun detached(item: String) = JSONObject().put("sourceId", source).put("articleIdHash", item)
        val local = store.migrationIntents(SyncV2PhoneProduct.V3FenceHead(emptyMap(), mapOf(feed to source), listOf(
            detached("read-only").put("isRead", true).put("readingPositionChangedAt", 220),
            detached("saved").put("favoriteSaved", true).put("favoriteChangedAt", 240),
            detached("later").put("watchLaterSaved", true).put("watchLaterChangedAt", 250),
            detached("standalone").put("independentSaved", true).put("independentChangedAt", 260)
        )))
        val channel = local.single { it.entity.key.type == "channel" }.entity.key.id
        val cursor = local.single { it.entity.key.type == "channel_cursor" }.entity
        assertEquals(channel, cursor.key.id)
        assertEquals(listOf("cached", "read-only"), cursor.payload.getJSONArray("extraReadItemIds").strings())
        val bookmarks = local.filter { it.entity.key.type == "bookmark" }.associateBy { it.entity.payload.getString("itemId") }
        assertEquals(setOf("saved", "later", "standalone"), bookmarks.keys)
        for ((item, intent) in bookmarks) {
            assertEquals(channel, intent.entity.payload.getString("channelId"))
            assertEquals(keys.entityId(1, "bookmark", "$channel\n$item"), intent.entity.key.id)
        }
    }

    @Test fun firstReadOnlyAdoptionDefersDirtyNoteButProjectsCloudOnlyNote() {
        writeLocalNote("shared", "local unsynced", "common ancestor")
        val remote = cloudNote("shared", "remote")
        val cloudOnly = cloudNote("cloud-only", "from cloud")
        assertFalse(store.adopt("library", "1", listOf(remote, cloudOnly), union = false, writable = false))
        assertNull(store.cursor())
        assertEquals(mapOf("shared" to "local unsynced", "cloud-only" to "from cloud"), noteBodies())

        assertFalse(store.adopt("library", "1", listOf(remote, cloudOnly), union = false, writable = false))
        assertEquals("local unsynced", noteBodies().getValue("shared"))
        assertTrue(store.adopt("library", "1", listOf(remote, cloudOnly), union = false, writable = true))
        assertEquals("1", store.cursor()?.after)
        assertEquals("remote", noteBodies().getValue("shared"))
        assertEquals("local unsynced", noteBodies().getValue(store.pending().single().entity.key.id))
    }

    @Test fun firstWritableAdoptionCopiesLocalNoteBeforeNewerRemoteTombstone() {
        writeLocalNote("shared", "local unsynced", "common ancestor")
        val remoteDelete = row("note", "shared", JSONObject().put("noteId", "shared").put("deleted", true))
        assertTrue(store.adopt("library", "1", listOf(remoteDelete), union = true, writable = true))
        val copy = store.pending().single().entity
        assertEquals("shared", copy.payload.getString("conflictOfNoteId"))
        assertEquals(mapOf(copy.key.id to "local unsynced"), noteBodies())
    }

    @Test fun folderCaptureIncludesCreationTime() {
        writer.upsert("note_folders", listOf("folderId"), JSONObject().put("folderId", "folder")
            .put("name", "Folder").put("updatedAt", 11))
        assertEquals(11L, store.migrationIntents().single().entity.payload.getLong("createdAtMs"))
    }

    private fun writeLocalNote(id: String, text: String, base: String) {
        writer.upsert("notes", listOf("noteId"), JSONObject().put("noteId", id).put("markdown", text)
            .put("contentHash", v3Cid(text.toByteArray())).put("baseContentHash", v3Cid(base.toByteArray()))
            .put("baseMarkdown", base).put("updatedAt", 100))
    }

    private fun cloudNote(id: String, text: String): SyncV3Entity {
        val digest = v3Cid(text.toByteArray())
        store.rememberNote(digest, text)
        return row("note", id, JSONObject().put("noteId", id).put("contentSha256", digest))
    }

    private fun noteBodies() = db.v3Rows("SELECT noteId,markdown FROM notes WHERE deleted=0")
        .associate { it.getString("noteId") to it.getString("markdown") }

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
        ).onEach { it.payload.put("future", JSONArray("[1,null,3]")) }, union = false)

        assertEquals("Book", JSONObject(db.v3Rows("SELECT stateJson FROM imported_books").single().getString("stateJson")).getString("title"))
        assertEquals(99_999, db.v3Rows("SELECT chapterIndex FROM imported_book_reading").single().getInt("chapterIndex"))
        assertEquals(setOf(feed, "watchrss://book/$book"),
            db.v3Rows("SELECT url FROM phone_rss_sources").map { it.getString("url") }.toSet())
        assertTrue(db.v3Rows("SELECT favoriteSaved FROM phone_articles").single().flag("favoriteSaved"))
        assertEquals(text, db.v3Rows("SELECT markdown FROM notes").single().getString("markdown"))
        assertTrue(store.pending().isEmpty())

        // TV-22: Rebuild all seven types from Room, including a book whose package changed.
        db.execSQL("UPDATE imported_books SET packageSha256=?,packageBytes=100", arrayOf("b".repeat(64)))
        val captured = SyncV3RoomModel(room, keys, "phone").capture(store.entities().associateBy { it.key })
        assertEquals(setOf("book", "book_progress", "channel", "channel_cursor", "folder", "note", "bookmark"),
            captured.map { it.entity.key.type }.toSet())
        for (intent in captured) {
            assertEquals(intent.entity.key.type, "[1,null,3]", intent.entity.payload.getJSONArray("future").toString())
        }
        assertFalse(captured.single { it.entity.key.type == "book" }.entity.payload.has("legacyBody"))
        db.execSQL("UPDATE imported_books SET packageSha256='',packageBytes=0")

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

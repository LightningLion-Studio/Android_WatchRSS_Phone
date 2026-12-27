package com.lightningstudio.watchrss.phone.cloud

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.lightningstudio.watchrss.phone.data.book.BookEntity
import com.lightningstudio.watchrss.phone.data.db.PhoneCompanionDatabase
import com.lightningstudio.watchrss.phone.data.db.PhoneRssSourceEntity
import com.lightningstudio.watchrss.phone.data.importer.ImportedRssItem
import com.lightningstudio.watchrss.phone.data.importer.ImportedRssSource
import com.lightningstudio.watchrss.phone.data.repo.PhoneCompanionRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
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
class BackgroundRssRefreshTest {
    private lateinit var room: PhoneCompanionDatabase
    private lateinit var repo: PhoneCompanionRepository
    private var now = 1_800_000_000_000L
    private var allowed = true
    private var choice = CloudRssInventoryMode.RECENT_128
    private val calls = mutableListOf<String>()
    private fun source(url: String) = PhoneRssSourceEntity(url, "watch", "label", "", null, null, 1, 2, 3, true, false, 0)
    private fun feed(url: String, vararg ids: String) = ImportedRssSource(url, "different", "changed", null, null,
        ids.map { ImportedRssItem("https://example.org/post/$it", "title", "summary", null, "body", null, it) })
    private fun runner(action: suspend (String) -> ImportedRssSource = { feed(it, it) }) =
        BackgroundRssRefresh(room, repo, "scope", { choice }, { allowed }, { url, mode ->
            assertEquals(choice, mode)
            calls.add(url)
            action(url)
        }, { now })
    private val url = "https://example.org/rss"

    @Before fun open() {
        room = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), PhoneCompanionDatabase::class.java)
            .allowMainThreadQueries().build()
        repo = PhoneCompanionRepository(room.phoneSavedItemDao(), room.phoneArticleDao(), room.phoneRssSourceDao(), "test")
    }

    @After fun close() = room.close()

    @Test fun eightEmptyFeedsFillOnceWithNoSubscriptionOrJournalWrites() = runBlocking {
        val sources = (1..8).map { source("$url/$it") }
        room.phoneRssSourceDao().upsertAll(sources)
        assertFalse(runner().run(true))
        assertFalse(runner().run(false))
        assertEquals(8, calls.size)
        assertEquals(8, room.phoneArticleDao().getAllIds().size)
        assertEquals(sources.toSet(), room.phoneRssSourceDao().getAllForSync().toSet())
        assertEquals(0L,room.syncChangeLogDao().maxSeq())
    }

    @Test fun importedBookAliasCredentialsAndTombstonesNeverFetched() = runBlocking {
        val skip = listOf("https://watchrss.local/import-content/txt/x", "https://watchrss.local/import-epub/a",
            "watchrss://book/a", "https://watchrss.local/import-txt-novel/b", "https://user:pass@example.org/rss",
            "http://127.0.0.1/rss", "https://example.org/legacy")
        room.bookDao().upsertBook(BookEntity("b","{\"sourceUrl\":\"${skip.last()}\"}"))
        room.phoneRssSourceDao().upsertAll(skip.map(::source) + source(url).copy(deleted=true))
        assertFalse(runner().run(false))
        assertTrue(calls.isEmpty())
    }

    @Test fun noResurrectionAfterRemovalOrOwnerChange() = runBlocking {
        val dao = room.phoneRssSourceDao()
        dao.upsert(source(url))
        runner { dao.upsert(source(it).copy(deleted=true)); feed(it,"one") }.run(false)
        assertTrue(dao.getByUrl(url)!!.deleted)
        dao.upsert(source(url))
        runner { dao.deleteByUrls(listOf(it)); feed(it,"one") }.run(false)
        assertNull(dao.getByUrl(url))
        dao.upsert(source(url))
        runner { allowed=false; feed(it,"one") }.run(false)
        assertTrue(room.phoneArticleDao().getAllIds().isEmpty())
    }

    @Test fun retryAfterRestartIsPerSourceAndRespectsMode() = runBlocking {
        room.phoneRssSourceDao().upsertAll(listOf(source(url),source("$url/2")))
        assertTrue(runner { if(it==url) throw CloudHttpException(429,"") else feed(it,"two") }.run(false))
        assertEquals(2,calls.size)
        now += 899_999
        assertTrue(runner().run(true))
        assertEquals(2,calls.size)
        now++
        assertFalse(runner().run(true))
        assertEquals(url,calls.last())
        assertEquals(3,calls.size)
        choice = CloudRssInventoryMode.ALL
        assertFalse(runner().run(false))
        assertEquals(5,calls.size)
    }

    @Test fun periodicAddsNewOnlyWithoutReplacingSavedReadOrDeletedRows() = runBlocking {
        room.phoneRssSourceDao().upsert(source(url))
        runner { feed(it,"one","two") }.run(true)
        val dao = room.phoneArticleDao()
        val rows = dao.getAllForSync().sortedBy { it.url }
        val saved = rows[0].copy(favoriteSaved=true,isRead=true,readingPositionChangedAt=123,contentText="original")
        val deleted = rows[1].copy(deleted=true,deletedAt=100)
        dao.upsertAll(listOf(saved,deleted))
        now += 21_600_000
        runner().run(true)
        assertEquals(1,calls.size)
        runner { feed(it,"one","two","three","three") }.run(false)
        assertEquals(3,dao.getAllIds().size)
        assertEquals(saved,dao.getById(saved.articleId))
        assertEquals(deleted,dao.getById(deleted.articleId))
    }

    @Test fun scopedCursorRestoredWhenInventoryArrivesSecond() = runBlocking {
        room.phoneRssSourceDao().upsert(source(url))
        val id = CloudRssEntryIdentity.id("one",null,null,"")
        val db = room.openHelper.writableDatabase
        db.execSQL("CREATE TABLE syncv3_entity(scope TEXT,type TEXT,id TEXT,payload TEXT,deleted INTEGER,conflict INTEGER)")
        db.execSQL("INSERT INTO syncv3_entity VALUES('scope','channel','ch',?,0,0)",arrayOf("{\"url\":\"$url\"}"))
        db.execSQL("INSERT INTO syncv3_entity VALUES('scope','channel_cursor','ch',?,0,0)",
            arrayOf("{\"itemStamps\":{\"$id\":{\"read\":{\"v\":1,\"hlc\":\"1700000000000-0000-a\"}}}}"))
        runner { feed(it,"one") }.run(true)
        val article = room.phoneArticleDao().getById(id)!!
        assertTrue(article.isRead)
        assertEquals(1700000000000L,article.readingPositionChangedAt)
    }

    @Test fun emptyResponseBacksOffAndCancellationEscapes() = runBlocking {
        room.phoneRssSourceDao().upsert(source(url))
        assertTrue(runner { feed(it) }.run(true))
        now += 900_000
        try { runner { throw CancellationException() }.run(true); fail() } catch (_: CancellationException) {}
        assertFalse(runner().run(true))
        assertEquals(3,calls.size)
    }

    @Test fun sameUrlDifferentGuidsRemainDistinctAcrossRetries() = runBlocking {
        room.phoneRssSourceDao().upsert(source(url))
        fun shared(vararg ids: String) = feed(url, *ids).let { feed ->
            feed.copy(items=feed.items.map { it.copy(url="https://example.org/post",identityLink="https://example.org/post") })
        }
        runner { shared("a") }.run(false)
        now += 21_600_000
        runner { shared("a","b","b") }.run(false)
        assertEquals(2,room.phoneArticleDao().getAllIds().size)
    }

    @Test fun timestampsUsePublicationThenDiscoveryAndApplyCursorExceptions() = runBlocking {
        val time = JSONObject().put("publishedAt","2025-01-01T08:00:00+08:00").put("discoveredAt","2025-01-02T00:00:00Z")
        val published = requireNotNull(rssInventoryTime(time))
        assertEquals(1735689600000L, published)
        assertEquals(1735776000000L, rssInventoryTime(time.put("publishedAt","invalid")))
        assertNull(rssInventoryTime(JSONObject()))
        room.phoneRssSourceDao().upsert(source(url))
        runner { feed(it,"one").let { r -> r.copy(items=r.items.map { item -> item.copy(publishedAtMs=published) }) } }.run(true)
        val article = room.phoneArticleDao().getAllForSync().single()
        assertEquals(published,article.importedAt)
        val boundary = JSONObject().put("readCursorTimeMs",published).put("readCursorHlc","1735689600100-0000-a")
        assertTrue(InitialRssReading(boundary).apply(article).isRead)
        assertFalse(InitialRssReading(boundary).apply(article.copy(importedAt=published+1)).isRead)
        assertFalse(InitialRssReading(boundary.put("unreadExceptionItemIds",org.json.JSONArray().put(article.articleId))).apply(article).isRead)
    }

    @Test fun revokedAccessAndCallbackFailureDoNotMutateSubscriptions() = runBlocking {
        room.phoneRssSourceDao().upsert(source(url))
        allowed = false
        assertTrue(runner().run(false))
        assertTrue(calls.isEmpty())
        allowed = true
        assertTrue(runner { error("callback failed") }.run(false))
        assertTrue(runner().run(false))
        assertEquals(1,calls.size)
        now += 900_000
        assertFalse(runner().run(false))
        assertEquals(source(url),room.phoneRssSourceDao().getByUrl(url))
    }

    @Test fun workerConstraintsTrackAllNetworkPolicies() {
        for (policy in CloudNetworkPolicy.entries) {
            val periodic = PhoneRssRefreshWorker.periodic(policy).workSpec
            val catchUp = PhoneRssRefreshWorker.catchUp(policy).workSpec
            assertEquals(21_600_000L, periodic.intervalDuration)
            assertFalse(periodic.input.getBoolean("emptyOnly",false))
            assertTrue(catchUp.input.getBoolean("emptyOnly",false))
            for (spec in listOf(periodic,catchUp)) {
                assertEquals(900_000L,spec.backoffDelayDuration)
                assertEquals(androidx.work.BackoffPolicy.EXPONENTIAL,spec.backoffPolicy)
                assertEquals(policy == CloudNetworkPolicy.WIFI_AND_CHARGING,spec.constraints.requiresCharging())
                assertEquals(if (policy == CloudNetworkPolicy.ANY_NETWORK) androidx.work.NetworkType.CONNECTED
                    else androidx.work.NetworkType.UNMETERED,spec.constraints.requiredNetworkType)
            }
        }
    }

    @Test fun inventoryBatchBoundaryPreservesForeignArticleAndPinnedSource() = runBlocking {
        room.phoneRssSourceDao().upsert(source(url))
        runner { feed(it,"first") }.run(false)
        val existing = room.phoneArticleDao().getAllForSync().single()
        room.phoneRssSourceDao().upsert(source("$url/second"))
        runner { feed(it,"first",*(1..257).map { n -> "extra$n" }.toTypedArray()) }.run(true)
        assertEquals(258, room.phoneArticleDao().getAllIds().size)
        assertEquals(existing,room.phoneArticleDao().getById(existing.articleId))
        assertTrue(room.phoneRssSourceDao().getByUrl(url)!!.isPinned)
    }
}

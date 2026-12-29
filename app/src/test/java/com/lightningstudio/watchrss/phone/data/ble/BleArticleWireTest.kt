package com.lightningstudio.watchrss.phone.data.ble

import androidx.room.Room
import com.lightningstudio.watchrss.phone.connection.bluetooth.ArticleBodyRequest
import com.lightningstudio.watchrss.phone.connection.bluetooth.ArticleSyncBody
import com.lightningstudio.watchrss.phone.connection.bluetooth.BluetoothArticleIdentityProjection
import com.lightningstudio.watchrss.phone.connection.bluetooth.LibrarySyncPayload
import com.lightningstudio.watchrss.phone.data.importer.WebArticleImporter
import com.lightningstudio.watchrss.phone.data.book.BookCaptureMetaEntity
import com.lightningstudio.watchrss.phone.data.db.PhoneArticleEntity
import com.lightningstudio.watchrss.phone.data.db.PhoneCompanionDatabase
import com.lightningstudio.watchrss.phone.data.repo.PhoneCompanionRepository
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/** Exercise the production identity index, Room manifest cache and both v14 wire frames together. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class BleArticleWireTest {
    private val context = RuntimeEnvironment.getApplication()
    private val directory = File(context.cacheDir, "ble-wire-${System.nanoTime()}").also { it.mkdirs() }
    private val db = Room.inMemoryDatabaseBuilder(context, PhoneCompanionDatabase::class.java)
        .allowMainThreadQueries().build()
    private val phone = "12345678-1234-1234-1234-123456789abc"
    private val now = 1798528588200L
    private val article = PhoneArticleEntity(
        articleId = "a".repeat(64), sourceDeviceId = phone, url = "https://fixture.invalid/story",
        title = "单篇文章", siteName = "fixture", excerpt = "摘要", contentHtml = "<p>正文</p>",
        contentText = "正文", imageUrl = null, contentHash = "b".repeat(64), importedAt = now,
        updatedAt = now, independentSaved = true, independentChangedAt = now, independentSortOrder = 0,
        rssSourceUrl = null, rssSourceTitle = null, favoriteSaved = false, favoriteChangedAt = 0,
        favoriteSortOrder = 0, watchLaterSaved = false, watchLaterChangedAt = 0, watchLaterSortOrder = 0,
        deleted = false, deletedAt = 0
    )

    private fun repository(store: BleDomainStore = BleDomainStore(db, directory)) =
        PhoneCompanionRepository(db.phoneSavedItemDao(), db.phoneArticleDao(), db.phoneRssSourceDao(),
            phone, db.syncChangeLogDao(), db.syncPeerStateDao(), appMetaDao = db.appMetaDao(), bleDomains = store)

    @Before fun registered() = runBlocking<Unit> {
        db.bookReadingDao().putRegistration(BookCaptureMetaEntity(checkedRevision = 0))
    }

    @After fun close() {
        db.close()
        directory.deleteRecursively()
    }

    private suspend fun roundTrip(
        repo: PhoneCompanionRepository,
        expected: PhoneArticleEntity,
        canonical: Boolean = true,
        books: Boolean = true,
        metadataOnly: Boolean = false
    ): String {
        val projection = repo.bluetoothIdentityProjection(canonical)
        val window = repo.prepareLibrarySyncWindow("watch", 0, books)
        val offer = LibrarySyncPayload.buildManifestRequestFromEntries(
            phone, window.fullArticleManifest.map(projection::manifest), compactDefaults = true
        )
        val manifest = LibrarySyncPayload.parseArticleManifest(JSONObject(offer.toString())).single()
        val indexes = if (metadataOnly || manifest.deleted) emptyList() else manifest.chunkHashes.indices.toList()
        val request = ArticleBodyRequest(manifest.articleId, manifest.bodyHash, indexes, metadataOnly)
        val sent = repo.getArticlesForSync(listOf(projection.local(request.articleId))).map(projection::outgoing)
        val frame = LibrarySyncPayload.buildChunkedArticleRequestFrames(
            phone, sent, listOf(request), emptyList(), true, projection.outgoingAliases(sent)
        ).single()
        val member = LibrarySyncPayload.parseChunkedArticles(JSONObject(frame.toString())).single()
        val row = member.article
        assertEquals(expected.title.trim().ifBlank { expected.url.trim() }, row.title)
        assertEquals(expected.excerpt.trim(), row.excerpt)
        assertEquals(expected.deleted, row.deleted)
        assertEquals(manifest.articleId, row.articleId)
        assertEquals(manifest.sourceDeviceId, row.sourceDeviceId)
        assertEquals(manifest.bodyHash, member.bodyHash)
        assertEquals(metadataOnly, member.metadataOnly)
        assertEquals(metadataOnly, member.chunks.isEmpty())
        assertEquals(ArticleSyncBody.metadataHashFor(row), manifest.metadataHash)
        return manifest.metadataHash
    }

    @Test fun firstCanonicalUploadAndReopenMatchBodyMetadata() = runBlocking<Unit> {
        db.phoneArticleDao().upsert(article)
        val first = roundTrip(repository(), article)
        assertEquals(first, roundTrip(repository(), article))
    }

    @Test fun deletionWithRetainedBodyAndReadingPositionUsesRealClocks() = runBlocking<Unit> {
        val read = article.copy(readingProgress = 0.25f, readingPositionBytes = 12,
            readingPositionChangedAt = now, readingPositionContentHash = article.contentHash)
        db.phoneArticleDao().upsert(read)
        val repo = repository()
        repo.deleteArticle(read.articleId)
        val deleted = db.phoneArticleDao().getById(read.articleId)!!
        assertTrue(deleted.deleted)
        roundTrip(repo, deleted)
    }

    @Test fun changedMetadataUsesSameProjectionForFullAndMetadataOnlyFrames() = runBlocking<Unit> {
        val row = article.copy(title = "   ", excerpt = " 摘要\u3000", siteName = " site ",
            imageUrl = "  ", rssSourceUrl = "https://fixture.invalid/feed", rssSourceTitle = " 新闻 ")
        db.phoneArticleDao().upsert(row)
        val repo = repository()
        val first = roundTrip(repo, row)
        val updated = db.phoneArticleDao().getById(row.articleId)!!.copy(title = " 新标题 ",
            updatedAt = now + 9, favoriteChangedAt = now + 9, favoriteSaved = true)
        db.phoneArticleDao().upsert(updated)
        val next = roundTrip(repo, updated, metadataOnly = true)
        assertNotEquals(first, next)
        assertEquals(next, roundTrip(repository(), updated, books = false))
        assertEquals(updated.title, db.phoneArticleDao().getById(row.articleId)!!.title)
        assertEquals(updated.contentText, db.phoneArticleDao().getById(row.articleId)!!.contentText)
    }

    @Test fun legacyUrlAliasStillRehashesAfterIdChange() = runBlocking<Unit> {
        val row = article.copy(rssSourceUrl = "https://fixture.invalid/feed", excerpt = "摘要 ")
        db.phoneArticleDao().upsert(row)
        val legacy = roundTrip(repository(), row, canonical = false)
        assertNotEquals(ArticleSyncBody.metadataHashFor(row), legacy)
    }

    @Test fun independentWebIdIsNotAnAliasForAnUnsavedFeedRow() = runBlocking<Unit> {
        val web = article.copy(articleId = WebArticleImporter.stableArticleId(article.url))
        val feed = article.copy(rssSourceUrl = "https://fixture.invalid/feed", independentSaved = false,
            independentChangedAt = 0, title = "另一篇")
        db.phoneArticleDao().upsert(web)
        db.phoneArticleDao().upsert(feed)
        val repo = repository()
        assertEquals(0, repo.repairBluetoothRssDuplicates())
        roundTrip(repo, web)
        val saved = feed.copy(favoriteSaved = true, favoriteChangedAt = now + 1)
        db.phoneArticleDao().upsert(saved)
        for (canonical in listOf(true, false)) {
            val projection = repo.bluetoothIdentityProjection(canonical)
            val entries = repo.prepareLibrarySyncWindow("watch", 0, true).fullArticleManifest.map(projection::manifest)
            assertEquals(setOf(web.articleId, feed.articleId), entries.map { it.articleId }.toSet())
            assertTrue(entries.all { it.legacyArticleIds.isEmpty() })
            assertTrue(projection.outgoingAliases(listOf(web, saved)).isEmpty())
            for (row in listOf(web, saved)) {
                assertEquals(row.articleId, projection.local(row.articleId))
                assertEquals(ArticleSyncBody.metadataHashFor(row),
                    entries.single { it.articleId == row.articleId }.metadataHash)
            }
        }
    }

    @Test fun reintroducedLocalIdTakesPrecedenceOverStaleAlias() {
        val web = article.copy(articleId = WebArticleImporter.stableArticleId(article.url))
        val feed = article.copy(rssSourceUrl = "https://fixture.invalid/feed")
        val projection = BluetoothArticleIdentityProjection(listOf(web, feed),
            mapOf(web.articleId to feed.articleId), canonical = true)
        assertEquals(web.articleId, projection.local(web.articleId))
        assertTrue(projection.outgoingAliases(listOf(feed)).isEmpty())
        projection.acceptAliases(mapOf(web.articleId to feed.articleId))
        assertEquals(feed.articleId, projection.local(web.articleId))
        assertEquals(listOf(web.articleId), projection.outgoingAliases(listOf(feed))[feed.articleId])
    }

    @Test fun versionSevenReceiptCannotSkipFirstCorrectedTransfer() = runBlocking<Unit> {
        val row = article.copy(excerpt = " 摘要 ", title = " ")
        db.phoneArticleDao().upsert(row)
        val old = BleDomainStore(db, directory, BleDomainStore.DOMAINS.associateWith {
            if (it == "library") 7 else 1
        })
        repository(old).prepareLibrarySyncWindow("watch", 0, true)
        // The previous cache held the stored digest even when trimming changed the v14 member.
        db.openHelper.writableDatabase.execSQL(
            "UPDATE ble_fast_manifest SET json=json_set(json,'$.metadataHash',?)",
            arrayOf(ArticleSyncBody.metadataHashFor(row))
        )
        old.acknowledgeLibraryDefinition("watch", old.libraryDefinition())
        assertTrue(old.libraryBaselineMatches("watch"))
        val next = BleDomainStore(db, directory)
        next.initialize()
        assertFalse(next.libraryBaselineMatches("watch"))
        val corrected = roundTrip(repository(next), row)
        assertNotEquals(ArticleSyncBody.metadataHashFor(row), corrected)
        assertEquals(corrected, next.manifests().single().metadataHash)
        assertEquals(row.title, db.phoneArticleDao().getById(row.articleId)!!.title)
        assertEquals(row.contentHtml, db.phoneArticleDao().getById(row.articleId)!!.contentHtml)
    }
}

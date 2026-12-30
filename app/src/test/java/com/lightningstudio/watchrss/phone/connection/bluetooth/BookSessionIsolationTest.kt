package com.lightningstudio.watchrss.phone.connection.bluetooth

import androidx.room.Room
import com.lightningstudio.watchrss.phone.BuildConfig
import com.lightningstudio.watchrss.phone.account.B2AccountFence
import com.lightningstudio.watchrss.phone.connection.bluetooth.b2.B2CommitWindow
import com.lightningstudio.watchrss.phone.cloud.CloudSnapshotCodec
import com.lightningstudio.watchrss.phone.data.book.ImportedBookStore
import com.lightningstudio.watchrss.phone.data.ble.BleDomainStore
import com.lightningstudio.watchrss.phone.data.db.*
import com.lightningstudio.watchrss.phone.data.log.BluetoothDebugLog
import com.lightningstudio.watchrss.phone.data.note.NoteRepository
import com.lightningstudio.watchrss.phone.data.reader.ReaderPresetRepository
import com.lightningstudio.watchrss.phone.data.repo.PhoneCompanionRepository
import kotlinx.coroutines.*
import org.json.*
import org.junit.*
import org.junit.Assert.*
import org.junit.Assume.assumeFalse
import org.junit.Assume.assumeTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.*
import java.util.Base64

/** The production manager, session framing, ACKs and SQLite; no radios or credentials. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest=Config.NONE,sdk=[35])
class BookSessionIsolationTest {
    private val context=RuntimeEnvironment.getApplication()
    private val root=File(context.cacheDir,"book-session-${System.nanoTime()}").apply{mkdirs()}
    private val db=Room.inMemoryDatabaseBuilder(context,PhoneCompanionDatabase::class.java).allowMainThreadQueries().build()
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.Default)
    private val domains=BleDomainStore(db,root)
    private val books=ImportedBookStore(db,File(root,"books"),null,"phone")
    private val repo=PhoneCompanionRepository(db.phoneSavedItemDao(),db.phoneArticleDao(),db.phoneRssSourceDao(),"phone",db.syncChangeLogDao(),db.syncPeerStateDao(),appMetaDao=db.appMetaDao(),books=books,bleDomains=domains)
    private val log=BluetoothDebugLog(context)
    private val device=PhoneBluetoothWatchDevice("watch","11:22:33:44:55:66",1,"watch",supportsPersistentSession=true)
    private val frames=mutableListOf<JSONObject>()
    private val fixture=JSONObject(requireNotNull(javaClass.getResource("/book/cli-single-txt-book.json")).readText())
    private fun state()=JSONObject().put("bookId",fixture.getString("bookId")).put("fingerprint",fixture.getString("fingerprint")).put("title","CLI book").put("chapterCount",1)
        .put("sourceUrl",fixture.getString("sourceUrl")).put("kind","txt").put("deletedChapters",JSONArray()).put("deletionClock",0).put("deleted",false).put("deletedAt",0).put("updatedAt",1).put("sourceDeviceId","cli").put("contentAvailable",true)
    private fun reply(action:String,phase:String)=JSONObject().put("success",true).put("action",action).put("phase",phase).put("version",if(action=="syncDomains")2 else if(action=="syncBooks")1 else 14).put("deviceId","watch")
    @After fun close(){scope.cancel();db.close();root.deleteRecursively()}
    private suspend fun runSession(invalid:Boolean,fatalLibrary:Boolean=false,onPull:()->Unit={},owner:()->String?={"owner"},
        transportOwner: String = "test", invalidManifest: Boolean = false, syncReading: Boolean = false,
        heldArticles: Any? = null, protectedCount: Any? = null, offerProtection: Boolean = true,
        pendingCount: Any? = null, offerPending: Boolean = true,
        heldSources: Any? = null, offerSources: Boolean = true,
        overflow: Any? = null,
        configure: (PhoneBluetoothSyncManager) -> Unit = {}):PhoneBluetoothSyncResult {
        books.manifests()
        if (heldSources != null) {
            repo.mergeRssSourcesFromSync(listOf(PhoneRssSourceEntity("https://fixture.invalid/rss", "phone",
                "订阅", "", null, null, 1, 2, 2, false, false, 0)))
        }
        if (protectedCount != null) {
            val body = "article"
            repo.mergeArticlesFromSync(listOf(PhoneArticleEntity("7".repeat(64), "phone",
                "https://entry.test/item", "title", "site", "summary", null, body, null,
                CloudSnapshotCodec.sha256(body.toByteArray()), 1, 10, false, 0, 0,
                "https://feed.test/rss", "feed", true, 10, 0, false, 0, 0, false, 0)))
        }
        repo.markLibrarySyncSuccess("watch",0,0,14,true,true,domains.libraryDefinition())
        // A remote merge seeds the baseline. A local operation puts this URL in the next delta.
        if (heldSources != null) repo.setRssSourcePinned("https://fixture.invalid/rss", true)
        val initial=domains.roots("account");val remote=BleDomainStore.DOMAINS.associateWith{"b".repeat(64)}
        domains.publish("scope","watch",initial.mapValues{it.value to remote.getValue(it.key)})
        for(domain in listOf("books","library","notes"))db.openHelper.writableDatabase.execSQL("DELETE FROM ble_fast_receipts WHERE domain=?",arrayOf(domain))
        if (syncReading) db.openHelper.writableDatabase.execSQL("DELETE FROM ble_fast_receipts WHERE domain='bookReading'")
        val bytes=fixture.getString("packageUtf8").let{if(invalid)it.replace(fixture.getString("sourceUrl"),"javascript:bad")else it}.toByteArray()
        val incoming=ArrayDeque<Byte>()
        val output=object:ByteArrayOutputStream() {
            override fun flush() {
                if(size()==0)return
                val q=BluetoothSyncProtocol.readFrame(ByteArrayInputStream(toByteArray()));reset();frames+=q
                val action=q.optString("action");val phase=q.optString("phase");if(action=="ack")return
                val a=when(action) {
                    "syncLibrary"->when(phase) {
                        "probe"->reply(action,phase).asLegacyPodJsProbe(readerResources = false).put("account",JSONObject().put("bound",true).put("userIdHash",CloudSnapshotCodec.sha256("owner".toByteArray())))
                            .put("supportsPersistentSession",true).put("persistentSessionAccepted",true).advertiseBleSyncV2()
                        "cursor"->LibrarySyncPayload.buildCursorResponse("watch",LibrarySyncCursor(0,0,0))
                            .put("supportsArticleHolds", heldArticles != null || protectedCount != null || pendingCount != null || heldSources != null)
                            .put("supportsProtectedArticleHolds", (protectedCount != null || pendingCount != null || heldSources != null) && offerProtection)
                            .put("supportsPendingArticleHolds", (pendingCount != null || heldSources != null) && offerPending)
                            .put("supportsSourceHolds", heldSources != null && offerSources)
                        "manifest"->if(fatalLibrary)reply(action,phase).put("success",false).put("fatalSession",true).put("errorCode","library_exchange_failed")
                            else LibrarySyncPayload.buildManifestRequestFromEntries("watch",emptyList(),emptyList()).put("success",true).apply {
                                val stats = JSONObject()
                                heldArticles?.let { stats.put("heldArticleGroups", it) }
                                heldSources?.let { stats.put("heldSources", it) }
                                pendingCount?.let { stats.put("heldPendingArticles", it) }
                                overflow?.let { stats.put("heldPendingArticlesOverflow", it) }
                                if (stats.length() > 0) put("stats", stats)
                                if (protectedCount != null) {
                                    val row = q.getJSONArray("articleManifest").getJSONObject(0)
                                    put("bodyRequests", JSONArray().put(JSONObject()
                                        .put("articleId", row.getString("articleId")).put("bodyHash", row.getString("bodyHash"))
                                        .put("chunkIndexes", JSONArray().put(0))))
                                }
                            }
                        "articles","complete"->reply(action,"complete").put("articles",JSONArray()).apply {
                            if (protectedCount != null) put("stats", JSONObject().put("heldProtectedArticles", protectedCount))
                        }
                        else->error("unexpected library phase $phase")
                    }.put("supportsReaderPresets",false).put("supportsNoteManifestV2",false).put("supportsNoteAssetInventory",false).put("supportsBookReadingDeltaV1",phase=="probe")
                    "syncDomains"->reply(action,phase).put("windowId","window").put("roots",JSONObject(remote)).put("projectionVersions",JSONObject().apply{domains.projectionVersions().forEach{(d,p)->put(d,p.json())}}).apply {
                        if(phase=="summary")put("skipDomains",JSONArray(q.getJSONObject("known").keys().asSequence().toList()))
                        else {
                            val done=q.getJSONArray("completedDomains").let{a->(0 until a.length()).map{a.getString(it)}}
                            val stable=done.filter{initial[it]==q.getJSONObject("roots").optString(it)}
                            put("committedDomains",JSONArray(stable));put("retryDomains",JSONArray(done-stable.toSet()))
                        }
                    }
                    "syncBooks"->when(phase) {
                        "manifest"->reply(action,phase).put("books",JSONArray().put(state().apply { if (invalidManifest) put("chapterCount", 0) })).put("missingBookIds",JSONArray())
                        "pull"->{onPull();reply(action,"body").put("bookId",fixture.getString("bookId")).put("fingerprint",fixture.getString("fingerprint")).put("packageSha256",CloudSnapshotCodec.sha256(bytes))
                            .put("byteCount",bytes.size).put("chunkIndex",0).put("chunkCount",1).put("dataBase64",Base64.getEncoder().encodeToString(bytes))}
                        "reading"->reply(action,phase).put("states",JSONArray()).put("hasMore",false).put("nextAfter",0)
                        else->error("unexpected book phase")
                    }
                    "syncAccount"->reply(action,phase)
                    "syncNotes"->NoteSyncPayload.manifest("watch",emptyList()).put("success",true)
                    "syncSession"->reply(action,phase)
                    else->error("unexpected action $action/$phase")
                }
                ByteArrayOutputStream().also{BluetoothSyncProtocol.writeFrame(it,a)}.toByteArray().forEach{incoming.addLast(it)}
            }
        }
        val input=object:InputStream(){override fun read()=if(incoming.isEmpty())-1 else incoming.removeFirst().toInt() and 255}
        val session=PhoneSyncSession(PhoneBluetoothSyncClient(context,log),device,"phone",PhoneSyncSession.Transport(input,output,transportOwner,false,{}),true,false,false)
        val manager=PhoneBluetoothSyncManager(context,repo,NoteRepository(db.noteDao(),"phone"),ReaderPresetRepository(context,db,db.readerPresetDao(),"phone",scope),PhoneLlmTokenUsageRepository(db.llmTokenUsageDao()),"phone",log,
            canSyncAccount={true},buildAccountSyncRequest={_,_,_->JSONObject().put("action","syncAccount")},currentPhoneUserId=owner,domainScope={"scope"},accountDomainWitness={"account"},
            b2Database={db},b2AccountScope={"a".repeat(64)})
        manager.reconnectDelay={};manager.reconnectSession={_,_->error("must not reconnect for invalid items")}
        configure(manager)
        return manager.syncAll(device,reusableSession=session)
    }

    @Test fun heldArticlesStillSyncNotesWithoutAcknowledgingTheLibrary() = runBlocking<Unit> {
        val result = runSession(false, heldArticles = 5) {
            db.openHelper.writableDatabase.execSQL("UPDATE sync_peer_state SET updatedAt=1 WHERE peerDeviceId='watch'")
        }
        assertEquals(5, result.heldArticleGroups)
        assertTrue(frames.any { it.optString("action") == "syncLibrary" && it.opt("supportsArticleHolds") == true })
        assertTrue(frames.any { it.optString("action") == "syncNotes" })
        assertTrue(frames.any { it.optString("action") == "syncSession" && it.optString("phase") == "complete" })
        val commit = frames.single { it.optString("action") == "syncDomains" && it.optString("phase") == "commit" }
        assertFalse(commit.getJSONArray("completedDomains").toString().contains("\"library\""))
        assertFalse(domains.receipts("scope","watch").containsKey("library"))
        assertEquals(1L, db.syncPeerStateDao().get("watch")!!.updatedAt)
        val diagnostic = com.lightningstudio.watchrss.phone.diagnostics.SyncDiagnostics.open(context).last(1).getJSONObject(0)
        assertEquals("partial", diagnostic.getString("result"))
        assertTrue(log.snapshot().contains("sync.library.isolated"))
    }

    @Test fun malformedHeldCountCannotAdvanceLibraryReceipts() = runBlocking<Unit> {
        assertTrue(runCatching { runSession(false, heldArticles = "5") }.isFailure)
        assertFalse(domains.receipts("scope","watch").containsKey("library"))
        assertFalse(frames.any { it.optString("action") == "syncSession" && it.optString("phase") == "complete" })
    }

    @Test fun pendingBodyInWatchInventoryIsNotAConfirmedLibrary() = runBlocking<Unit> {
        val result = runSession(false, pendingCount = 2) {
            db.openHelper.writableDatabase.execSQL("UPDATE sync_peer_state SET updatedAt=1 WHERE peerDeviceId='watch'")
        }
        assertTrue(result.hasArticleHolds)
        assertEquals(0,result.heldArticleGroups)
        assertEquals(2, result.heldPendingArticles)
        assertEquals(1L,db.syncPeerStateDao().get("watch")!!.updatedAt)
        assertTrue(frames.any { it.optString("phase") == "manifest" && it.opt("supportsPendingArticleHolds") == true })
        assertTrue(frames.any { it.optString("action") == "syncNotes" })
        assertFalse(domains.receipts("scope","watch").containsKey("library"))
        assertTrue(frames.any { it.optString("action") == "syncSession" && it.optString("phase") == "complete" })
    }

    @Test fun conflictingSourceCannotAcknowledgeTheLibraryOrBlockNotes() = runBlocking<Unit> {
        val result = runSession(false, heldSources = 1) {
            db.openHelper.writableDatabase.execSQL("UPDATE sync_peer_state SET updatedAt=1 WHERE peerDeviceId='watch'")
        }
        assertEquals(1L, db.syncPeerStateDao().get("watch")!!.updatedAt)
        assertEquals(1, result.heldSources)
        assertTrue(result.hasLibraryHolds)
        assertFalse(result.hasArticleHolds)
        assertTrue(frames.any { it.optString("phase") == "manifest" && it.opt("supportsSourceHolds") == true })
        assertTrue(frames.any { it.optString("action") == "syncNotes" })
        assertFalse(domains.receipts("scope", "watch").containsKey("library"))
        assertTrue(frames.any { it.optString("action") == "syncSession" && it.optString("phase") == "complete" })
    }

    @Test fun unnegotiatedSourceHoldsAreRejected() = runBlocking<Unit> {
        assertTrue(runCatching { runSession(false, heldSources = 1, offerSources = false) }.isFailure)
        assertFalse(domains.receipts("scope", "watch").containsKey("library"))
    }

    @Test fun cannotHoldMoreSourcesThanSent() = runBlocking<Unit> {
        assertTrue(runCatching { runSession(false, heldSources = 2) }.isFailure)
        assertFalse(domains.receipts("scope", "watch").containsKey("library"))
    }

    @Test fun invalidSourceCountIsNeverCoercedFromText() = runBlocking<Unit> {
        val error = runCatching { runSession(false, heldSources = "1") }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
        assertEquals("手表返回的暂缓订阅数无效", error?.message)
        assertFalse(domains.receipts("scope", "watch").containsKey("library"))
    }

    @Test fun saturatedPendingCountStillSyncsNotesWithoutAReceipt() = runBlocking<Unit> {
        val result = runSession(false, pendingCount = 32768, overflow = true, heldSources = 1)
        assertEquals(1, result.heldSources)
        assertTrue(result.heldPendingArticlesOverflow)
        assertEquals(32768, result.heldPendingArticles)
        assertTrue(frames.any { it.optString("action") == "syncNotes" })
        assertFalse(domains.receipts("scope", "watch").containsKey("library"))
    }

    @Test fun pendingOverflowCannotHideABadCount() = runBlocking<Unit> {
        assertTrue(runCatching { runSession(false, pendingCount = 1, overflow = true) }.isFailure)
        assertFalse(domains.receipts("scope", "watch").containsKey("library"))
    }

    @Test fun pendingCountRequiresASeparateCapability() = runBlocking<Unit> {
        assertTrue(runCatching { runSession(false, pendingCount = 1, offerPending = false) }.isFailure)
        assertFalse(domains.receipts("scope","watch").containsKey("library"))
    }

    @Test fun pendingCountCannotBeAString() = runBlocking<Unit> {
        assertTrue(runCatching { runSession(false, pendingCount = "2") }.isFailure)
        assertFalse(domains.receipts("scope","watch").containsKey("library"))
    }

    @Test fun blockedBodyAtCommitDoesNotAdvanceTheCursorOrStopNotes() = runBlocking<Unit> {
        val result = runSession(false, protectedCount = 1) {
            db.openHelper.writableDatabase.execSQL("UPDATE sync_peer_state SET updatedAt=1 WHERE peerDeviceId='watch'")
        }
        assertTrue(result.hasArticleHolds)
        assertEquals(1, result.heldProtectedArticles)
        assertTrue(frames.any { it.optString("phase") == "manifest" && it.opt("supportsProtectedArticleHolds") == true })
        assertTrue(frames.any { it.optString("phase") == "articles" && it.getJSONArray("articles").length() == 1 })
        assertEquals(1L, db.syncPeerStateDao().get("watch")!!.updatedAt)
        assertTrue(frames.any { it.optString("action") == "syncNotes" })
        assertFalse(domains.receipts("scope","watch").containsKey("library"))
        val diagnostic = com.lightningstudio.watchrss.phone.diagnostics.SyncDiagnostics.open(context).last(1).getJSONObject(0)
        assertEquals("partial", diagnostic.getString("result"))
        // The same session imports a book chapter. Check both originals by identity.
        val rows = repo.getArticlesForSync()
        assertEquals(2, rows.size)
        assertEquals("article", rows.single { it.articleId == "7".repeat(64) }.contentText)
        assertEquals(fixture.getJSONObject("chapter").getString("contentText"),
            rows.single { it.articleId != "7".repeat(64) }.contentText)
    }

    @Test fun unnegotiatedBodyHoldCannotConfirmAnExchange() = runBlocking<Unit> {
        assertTrue(runCatching { runSession(false, protectedCount = 1, offerProtection = false) }.isFailure)
        assertFalse(domains.receipts("scope","watch").containsKey("library"))
    }

    @Test fun countLargerThanTheOutgoingBodySetIsRejected() = runBlocking<Unit> {
        assertTrue(runCatching { runSession(false, protectedCount = 2) }.isFailure)
        assertFalse(domains.receipts("scope","watch").containsKey("library"))
    }

    @Test fun oldPeerDoesNotReceiveThePartialInventoryExtension() = runBlocking<Unit> {
        val result = runSession(false)
        assertEquals(0, result.heldArticleGroups)
        assertFalse(frames.any { it.has("supportsArticleHolds") })
        assertFalse(frames.any { it.has("supportsProtectedArticleHolds") })
        assertFalse(frames.any { it.has("supportsPendingArticleHolds") })
        val commit = frames.single { it.optString("action") == "syncDomains" && it.optString("phase") == "commit" }
        assertTrue(commit.getJSONArray("completedDomains").toString().contains("\"library\""))
    }

    @Test fun legacyPeerNeedsNoAuthenticatedProjectionWindow() = runBlocking<Unit> {
        var windowCalls = 0
        val generation = B2AccountFence()
        runSession(false) { manager ->
            manager.b2AccountFence = { generation }
            manager.captureBinaryWindow = { windowCalls++; null }
        }
        assertEquals(0, windowCalls)
        assertLegacyBookAcks()
    }

    @Test fun legacyPeerWithAProjectionKeepsTheOriginalAppliedBookAck() = runBlocking<Unit> {
        val version = B2CommitWindow.Version(B2CommitWindow.Head("scope", "head", "1", "0"), "1", "business")
        val generation = B2AccountFence()
        runSession(false) { manager ->
            manager.b2AccountFence = { generation }
            manager.captureBinaryWindow = { B2CommitWindow { version } }
        }
        assertLegacyBookAcks()
    }

    @Test fun localBinaryReadinessDoesNotReplaceAnOldPeerIpSession() = runBlocking<Unit> {
        assumeTrue(BuildConfig.B2_ENABLED)
        runSession(false, transportOwner = "ip:legacy-fixture") { manager ->
            manager.binaryWindowKey = { "authenticated-window" }
        }
        assertFalse(frames.any { it.has("supportedGuardedLibraryVersions") || it.optString("action") == "syncLibraryBinary" })
        assertLegacyBookAcks()
    }

    private fun assertLegacyBookAcks() {
        val replies = frames.zipWithNext().filter { (request, _) -> request.optString("action") == "syncBooks" }
        assertTrue("fixture must exchange v1 book data", replies.isNotEmpty())
        for ((_, ack) in replies) {
            assertEquals("ack", ack.optString("action"))
            assertTrue("ed3df08 ACKs v1 book replies as applied", ack.getBoolean("applied"))
        }
    }
    @Test fun invalidBookContinuesLibraryNotesAndFinalAckWithoutABooksDomainReceipt()=runBlocking<Unit> {
        val result=runSession(true, syncReading = true)
        assertTrue(frames.any { it.optString("phase") == "reading" })
        val diagnostic=com.lightningstudio.watchrss.phone.diagnostics.SyncDiagnostics.open(context).last(1).getJSONObject(0)
        assertEquals("partial",diagnostic.getString("result"));assertTrue(diagnostic.getLong("totalBytes")>0)
        val rejected=diagnostic.getJSONArray("items").getJSONObject(0)
        assertEquals(fixture.getString("bookId").take(8),rejected.getString("bookIdPrefix"));assertEquals("book_package_invalid",rejected.getString("code"));assertEquals("package_invalid",rejected.getString("reason"));assertEquals("CLI book",rejected.getString("title"))
        assertFalse(diagnostic.toString().contains("javascript:"))
        assertEquals(1,result.bookSyncIssues.size);assertNotNull(result.bookSyncWarning)
        assertTrue(frames.any{it.optString("action")=="syncLibrary"&&it.optString("phase")=="cursor"})
        assertTrue(frames.any{it.optString("action")=="syncNotes"})
        assertTrue(frames.any{it.optString("action")=="syncSession"&&it.optString("phase")=="complete"})
        assertFalse(frames.any{it.optString("phase")=="abort"})
        val commit=frames.single{it.optString("action")=="syncDomains"&&it.optString("phase")=="commit"}
        assertFalse(commit.getJSONArray("completedDomains").toString().contains("\"books\""))
        assertFalse(commit.getJSONArray("completedDomains").toString().contains("\"bookReading\""))
        assertFalse(domains.receipts("scope","watch").containsKey("bookReading"))
        assertFalse(domains.receipts("scope","watch").containsKey("books"));assertTrue(db.bookDao().chapters().isEmpty())
        assertTrue(log.snapshot().contains("sync.book.isolated"));assertFalse(log.snapshot().contains("javascript:"))
    }
    @Test fun rejectedBookKeepsPreviouslyNegotiatedReadingSkip() = runBlocking<Unit> {
        runSession(true)
        val commit = frames.single { it.optString("action") == "syncDomains" && it.optString("phase") == "commit" }
        assertTrue(commit.getJSONArray("completedDomains").toString().contains("\"bookReading\""))
        assertTrue(domains.receipts("scope","watch").containsKey("bookReading"))
        assertFalse(frames.any { it.optString("phase").startsWith("reading") })
    }

    @Test fun isolatedBookDoesNotDowngradeFatalLibraryToWarningOrPublishDomainReceipts()=runBlocking<Unit> {
        val failure=runCatching{runSession(true,fatalLibrary=true)}.exceptionOrNull()
        assertTrue("fatal library must fail even after isolated book: $failure",failure is IllegalArgumentException)
        assertTrue(log.snapshot().contains("sync.book.isolated"))
        assertFalse(frames.any{it.optString("action")=="syncDomains"&&it.optString("phase")=="commit"})
        assertFalse(frames.any{it.optString("action")=="syncSession"&&it.optString("phase")=="complete"})
        assertFalse(domains.receipts("scope","watch").containsKey("library"))
    }
    @Test fun manifestRejectionExportsTitleAndSubcodeToLocalLogAndLogcat()=runBlocking<Unit> {
        val result=runSession(false,invalidManifest=true)
        val issue=result.bookSyncIssues.single()
        assertEquals("CLI book",issue.title);assertEquals("manifest_chapter_count_range",issue.reason)
        val line=log.snapshot().lineSequence().single{it.contains("event=\"sync.book.isolated\"")}
        for(field in listOf("kind=\"book\"","id=\"${issue.bookIdPrefix}\"","bookIdPrefix=\"${issue.bookIdPrefix}\"","title=\"CLI book\"","reason=\"manifest_chapter_count_range\""))assertTrue(field,line.contains(field))
        val logcat=org.robolectric.shadows.ShadowLog.getLogsForTag("WatchRSSBluetooth").map{it.msg}.single{it.contains("event=sync.book.isolated")}
        assertTrue(logcat.contains("title=\"CLI book\""));assertTrue(logcat.contains("reason=\"manifest_chapter_count_range\""))
        assertFalse(line.contains("sourceUrl"));assertFalse(line.contains("contentText"));assertFalse(line.contains("watchrss://"))
        assertTrue(result.bookSyncWarning!!.contains("CLI book"))
        assertTrue(frames.any{it.optString("action")=="syncSession"&&it.optString("phase")=="complete"})
    }
    @Test fun realCliPackageContinuesAllPhasesAndHasNoBookWarning()=runBlocking<Unit> {
        val result=runSession(false)
        val diagnostic=com.lightningstudio.watchrss.phone.diagnostics.SyncDiagnostics.open(context).last(1).getJSONObject(0)
        assertEquals("success",diagnostic.getString("result"));assertTrue(diagnostic.getLong("totalBytes")>0)
        assertTrue(result.bookSyncIssues.isEmpty());assertNull(result.bookSyncWarning)
        assertEquals(fixture.getJSONObject("chapter").getString("contentText"),db.phoneArticleDao().getAllForSync().single().contentText)
        assertTrue(frames.any{it.optString("action")=="syncNotes"})
        assertTrue(frames.any{it.optString("action")=="syncSession"&&it.optString("phase")=="complete"})
    }
    @Test fun finalV1PartAfterAccountClearedDoesNotCommit() = runBlocking<Unit> {
        var revoked = false
        val result = runCatching { runSession(false, onPull = { revoked = true }, owner = { if (revoked) null else "owner" }) }
        val chapters = db.bookDao().chapters().size
        val files = File(root, "books").listFiles()?.count { it.extension == "jsonl" } ?: 0
        assertTrue(revoked)
        assertEquals(0, chapters)
        assertEquals(0, files)
        assertEquals("AUTH_REVOKED", result.exceptionOrNull()?.message)
        println("v1 final part after owner cleared: chapters=$chapters, originals=$files, sessionSuccess=${result.isSuccess}")
    }

    @Test fun reviewNormalV1TranscriptAndRoomProjection() = runBlocking<Unit> {
        assumeFalse("Requires the B2-off configuration", BuildConfig.B2_ENABLED)
        val result = runSession(false)
        val trace = frames.filter { it.optString("action") != "syncDomains" }.map {
            val copy = JSONObject(it.toString())
            copy.remove("timestamp")
            copy.remove("sessionId")
            copy.remove("sessionToken")
            copy
        }
        val bookFrames = trace.filter { it.optString("action") == "syncBooks" }
        val out = ByteArrayOutputStream()
        bookFrames.forEach { BluetoothSyncProtocol.writeFrame(out, it) }
        val row = db.bookDao().get(fixture.getString("bookId"))!!
        val file = books.packageFile(fixture.getString("bookId"))!!
        val article = db.phoneArticleDao().getAllForSync().single()
        println("v1-parity bookFrameSha=${CloudSnapshotCodec.sha256(out.toByteArray())} phases=${bookFrames.map { it.getString("phase") }} " +
            "bookStateSha=${CloudSnapshotCodec.sha256(row.stateJson.toByteArray())} originalSha=${CloudSnapshotCodec.sha256(file.readBytes())} " +
            "registeredSha=${row.packageSha256} chapters=${db.bookDao().chapters().size} chapterTextSha=${article.contentHash} issues=${result.bookSyncIssues.size}")
    }
}

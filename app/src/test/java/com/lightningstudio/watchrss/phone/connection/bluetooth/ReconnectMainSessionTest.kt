package com.lightningstudio.watchrss.phone.connection.bluetooth

import androidx.room.Room
import com.lightningstudio.watchrss.phone.account.B2AccountFence
import com.lightningstudio.watchrss.phone.data.db.*
import com.lightningstudio.watchrss.phone.data.log.BluetoothDebugLog
import com.lightningstudio.watchrss.phone.data.note.MarkdownNoteCodec
import com.lightningstudio.watchrss.phone.data.note.NoteEntity
import com.lightningstudio.watchrss.phone.data.note.NoteRepository
import com.lightningstudio.watchrss.phone.data.reader.ReaderPresetRepository
import com.lightningstudio.watchrss.phone.data.repo.PhoneCompanionRepository
import kotlinx.coroutines.*
import org.json.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Real main manager, framing and schema 20 SQLite. All transports are host fixtures. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class ReconnectMainSessionTest {
    private val context = RuntimeEnvironment.getApplication()
    private val db = Room.inMemoryDatabaseBuilder(context, PhoneCompanionDatabase::class.java).allowMainThreadQueries().build()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val repo = PhoneCompanionRepository(db.phoneSavedItemDao(), db.phoneArticleDao(), db.phoneRssSourceDao(), "phone",
        db.syncChangeLogDao(), db.syncPeerStateDao(), appMetaDao = db.appMetaDao())
    private val log = BluetoothDebugLog(context)
    private val client = PhoneBluetoothSyncClient(context, log)
    private val device = PhoneBluetoothWatchDevice("watch", "11:22:33:44:55:66", 1, "watch", supportsPersistentSession = true)
    private var owner: String? = "owner"
    private val manager = PhoneBluetoothSyncManager(context, repo, NoteRepository(db.noteDao(), "phone"),
        ReaderPresetRepository(context, db, db.readerPresetDao(), "phone", scope), PhoneLlmTokenUsageRepository(db.llmTokenUsageDao()),
        "phone", log, currentPhoneUserId = { owner }, canSyncAccount = { owner != null },
        buildAccountSyncRequest = { _, _, _ -> JSONObject().put("action", "syncAccount") })
    init { manager.reconnectDelay = {} }
    private val requests = mutableListOf<String>()
    private var replyNotes: () -> List<NoteEntity> = { emptyList() }
    private val completeEntered = CountDownLatch(1)
    private var closed = 0

    @After fun close() { scope.cancel(); db.close() }
    private fun ok(action: String, phase: String) = JSONObject().put("success", true).put("version", 14)
        .put("deviceId", "watch").put("action", action).put("phase", phase)
    private fun session(dropAt: String? = null, blockComplete: Boolean = false,
        changeOwner: Boolean = false, checkpoints: Boolean = false, loseFinalAck: Boolean = false): PhoneSyncSession {
        val pending = ArrayDeque<Byte>()
        var blocking = false
        val releaseRead = CountDownLatch(1)
        val input = object : InputStream() {
            override fun read(): Int {
                if (blocking) { completeEntered.countDown(); check(releaseRead.await(5, TimeUnit.SECONDS)); throw IOException("closed") }
                return if (pending.isEmpty()) -1 else pending.removeFirst().toInt() and 255
            }
        }
        val output = object : ByteArrayOutputStream() {
            override fun flush() {
                if (size() == 0) return
                val q = BluetoothSyncProtocol.readFrame(toByteArray().inputStream()); reset()
                val action = q.optString("action"); val phase = q.optString("phase")
                if (action == "ack") {
                    if (loseFinalAck && requests.lastOrNull() == "syncSession:complete") {
                        throw IOException("lost final acknowledgement")
                    }
                    if (phase == "libraryBatch") {
                        LibrarySyncPayload.requireArticleBatchAck(q, "watchToPhone", 0, 0)
                        requests += "ack:libraryBatch"
                    }
                    return
                }
                if (checkpoints && action == "syncLibrary" && phase == "manifest") {
                    assertTrue(q.getBoolean(LibrarySyncPayload.ARTICLE_CHECKPOINT_FEATURE))
                }
                if (checkpoints && action == "syncLibrary" && phase == "articles") {
                    assertTrue(q.getBoolean("libraryCheckpoint"))
                    val ack = ByteArrayOutputStream()
                    BluetoothSyncProtocol.writeFrame(ack, LibrarySyncPayload.articleBatchAck("phoneToWatch", 0, 0))
                    ack.toByteArray().forEach { pending.addLast(it) }
                }
                requests += "$action:$phase"
                if (phase == dropAt) throw IOException("socket closed")
                if (changeOwner && phase == "manifest") owner = "other"
                if (blockComplete && action == "syncSession") { blocking = true; return }
                val response = when (action) {
                    "syncLibrary" -> when (phase) {
                        "probe" -> ok(action, phase).asLegacyPodJsProbe(readerResources = false)
                            .put("supportsPersistentSession", true).put("persistentSessionAccepted", true)
                            .put("account", JSONObject().put("bound", true).put("userIdHash",
                                com.lightningstudio.watchrss.phone.cloud.CloudSnapshotCodec.sha256("owner".toByteArray())))
                        "cursor" -> LibrarySyncPayload.buildCursorResponse("watch", LibrarySyncCursor(0, 0, 0)).apply {
                            if (checkpoints) {
                                assertTrue(q.getBoolean(LibrarySyncPayload.ARTICLE_CHECKPOINT_FEATURE))
                                put(LibrarySyncPayload.ARTICLE_CHECKPOINT_FEATURE, true)
                            }
                        }
                        "manifest" -> LibrarySyncPayload.buildManifestResponse("watch", emptyList()).put("supportsReaderPresets", false)
                            .put("supportsNoteManifestV2", false).put("supportsNoteAssetInventory", false)
                        "articles" -> ok(action, "complete").put("articles", JSONArray()).apply {
                            if (checkpoints) put("libraryCheckpoint", true)
                        }
                        else -> error("unexpected $phase")
                    }
                    "syncAccount" -> ok(action, phase)
                    "syncNotes" -> NoteSyncPayload.manifest("watch", replyNotes()).put("success", true)
                    "syncLlmTokenUsage" -> ok(action, phase).put("records", JSONArray())
                    "syncSession" -> BluetoothSyncProtocol.buildSessionControlResponse(14, phase)
                    else -> error("unexpected $action")
                }
                val wire = ByteArrayOutputStream().also { BluetoothSyncProtocol.writeFrame(it, response) }
                wire.toByteArray().forEach { pending.addLast(it) }
            }
        }
        return PhoneSyncSession(client, device, "phone", PhoneSyncSession.Transport(input, output, "rfcomm", false,
            closeTransport = { closed++; releaseRead.countDown() }), true, false, false)
    }

    @Test fun ordinaryNoteReplyAfterLogoutCannotCommit() = checkStaleNoteReply(null)
    @Test fun ordinaryNoteReplyAfterSwitchCannotCommit() = checkStaleNoteReply("other")
    @Test fun ordinaryNoteReplyAfterReloginCannotCommit() = checkStaleNoteReply("owner")

    private fun checkStaleNoteReply(newOwner: String?) = runBlocking<Unit> {
        var generation = B2AccountFence()
        manager.b2AccountFence = { generation }
        manager.reconnectSession = { _, _ -> throw IOException("unavailable") }
        val note = NoteEntity("from-watch", null, "title", "test", "test",
            MarkdownNoteCodec.sha256("test"), MarkdownNoteCodec.sha256(""), "", false, 1, 2, "watch")
        replyNotes = {
            generation.revoke()
            owner = newOwner
            generation = B2AccountFence()
            listOf(note)
        }
        val old = runCatching { manager.syncAll(device, forceFull = true, reusableSession = session()) }
        assertTrue(requests.contains("syncNotes:"))
        assertNull("a stale reply was written", db.noteDao().note(note.noteId))
        assertTrue(old.isFailure)
        assertFalse(requests.contains("syncSession:complete"))
        owner = "owner"
        replyNotes = { listOf(note) }
        manager.syncAll(device, forceFull = true, reusableSession = session())
        assertEquals(note.markdown, db.noteDao().note(note.noteId)?.markdown)
    }

    @Test fun fullTransferCannotClaimCompletionAfterFinalAckWriteFailed() = runBlocking<Unit> {
        manager.reconnectSession = { _, _ -> throw IOException("unavailable") }
        val result = runCatching {
            manager.syncAll(device, forceFull = true, reusableSession = session(loseFinalAck = true))
        }
        assertTrue(requests.contains("syncSession:complete"))
        assertTrue("phone incorrectly confirmed a failed write", result.isFailure)
        assertTrue(closed > 0)
        manager.syncAll(device, forceFull = true, reusableSession = session())
        assertTrue(requests.count { it == "syncSession:complete" } >= 2)
    }

    @Test fun missingPersistentTransportCannotConfirmButLegacyDoesNotRequireFinalAck() = runBlocking<Unit> {
        val interrupted = session()
        interrupted.transport?.close()
        interrupted.transport = null
        assertTrue(runCatching { interrupted.complete("lost") }.isFailure)
        interrupted.abort("cleanup")
        session().apply { legacyFallback = true }.complete("legacy")
    }

    @Test fun interruptedManifestReconnectsSameSessionAndStartsFreshCursor() = runBlocking<Unit> {
        var searches = 0
        manager.reconnectSession = { _, _ -> searches++; session() }
        val result = manager.syncAll(device, reusableSession = session(dropAt = "manifest"))
        assertEquals(1, searches)
        assertEquals(0, result.libraryStats!!.merged)
        assertEquals(2, requests.count { it == "syncLibrary:cursor" })
        assertEquals(2, requests.count { it == "syncLibrary:manifest" })
        assertEquals(1, requests.count { it == "syncSession:complete" })
        assertEquals(21, db.openHelper.readableDatabase.version)
    }

    @Test fun capablePeerExchangesBothCheckpointAcknowledgmentsBeforeSessionCompletion() = runBlocking<Unit> {
        manager.syncAll(device, reusableSession = session(checkpoints = true))
        assertTrue(requests.indexOf("ack:libraryBatch") > requests.indexOf("syncLibrary:articles"))
        assertTrue(requests.indexOf("ack:libraryBatch") < requests.indexOf("syncSession:complete"))
    }

    @Test fun threeSearchFailuresStopWithoutAnotherDataFrame() = runBlocking<Unit> {
        var searches = 0
        manager.reconnectSession = { _, _ -> searches++; null }
        val failure = runCatching { manager.syncAll(device, reusableSession = session(dropAt = "manifest")) }.exceptionOrNull()
        assertTrue("$failure", failure is LibraryReconnectLimit)
        assertEquals(3, searches)
        assertEquals(1, requests.count { it == "syncLibrary:cursor" })
        assertFalse(requests.contains("syncSession:complete"))
    }

    @Test fun accountChangeDuringIoNeverSearchesOrCompletes() = runBlocking<Unit> {
        var searches = 0
        manager.reconnectSession = { _, _ -> searches++; error("must not search") }
        val failure = runCatching { manager.syncAll(device, reusableSession = session(changeOwner = true)) }.exceptionOrNull()
        assertTrue("$failure", failure is IllegalStateException)
        assertEquals(0, searches)
        assertFalse(requests.contains("syncSession:complete"))
    }

    @Test fun completeCancellationReleasesSameClientMutexForNextTask() = runBlocking<Unit> {
        val job = launch(Dispatchers.Default) { manager.syncAll(device, reusableSession = session(blockComplete = true)) }
        try {
            assertTrue(withContext(Dispatchers.IO) { completeEntered.await(5, TimeUnit.SECONDS) })
            job.cancel(); withTimeout(1500) { job.join() }
            assertTrue(closed > 0)
            withTimeout(2000) { manager.syncAll(device, reusableSession = session()) }
        } finally { job.cancelAndJoin() }
    }
}

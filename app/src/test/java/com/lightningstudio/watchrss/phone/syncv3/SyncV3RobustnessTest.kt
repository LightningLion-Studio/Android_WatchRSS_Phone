package com.lightningstudio.watchrss.phone.syncv3

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.lightningstudio.watchrss.phone.data.db.PhoneCompanionDatabase
import com.lightningstudio.watchrss.phone.syncv2.SyncV2Codec
import com.lightningstudio.watchrss.phone.syncv2.SyncV2PhoneApply
import kotlinx.coroutines.runBlocking
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class SyncV3RobustnessTest {
    @get:Rule val scratch = TemporaryFolder()
    private val account = "11111111-2222-4333-8444-555555555555"
    private val library = "66666666-7777-4888-8999-aaaaaaaaaaaa"
    private val rootKey1 = ByteArray(32) { 11 }
    private val rootKey2 = ByteArray(32) { 22 }
    private lateinit var room: PhoneCompanionDatabase
    private val db get() = room.openHelper.writableDatabase
    private val writer get() = SyncV2PhoneApply(db)

    @Before fun open() {
        room = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            PhoneCompanionDatabase::class.java
        ).allowMainThreadQueries().build()
    }

    @After fun close() = room.close()

    private fun keys(vararg versions: Pair<Long, ByteArray>): SyncV3Keys {
        val map = versions.toMap()
        return SyncV3Keys(account) { map[it] }
    }

    private fun http(respond: (Request) -> Pair<Int, JSONObject>) =
        SyncV3Http("https://example.invalid", "phone") { builder ->
            val request = builder.build()
            val (status, body) = respond(request)
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("fixture")
                .body(body.toString().toResponseBody()).build()
        }

    private val Request.path get() = url.encodedPath.removePrefix("/functions/v1/sync/v3/")
    private fun Request.json() = Buffer().let {
        checkNotNull(body).writeTo(it)
        JSONObject(it.readUtf8())
    }

    private fun sealEnvelope(
        codec: SyncV3OpCodec,
        type: String,
        id: String,
        revision: String,
        hlc: String,
        payload: JSONObject,
        deleted: Boolean = payload.optBoolean("deleted", false),
        keyVersion: Long = 1L
    ): JSONObject = codec.seal(type, id, keyVersion, hlc, payload, deleted)
        .put("revision", revision)
        .put("deleted", deleted)

    // --- P0-1 & P0-2: Unified tombstone compaction & bookmark merge tolerance ---

    @Test fun p01_tombstoneCompactionFits512ByteWireLimitEvenAfterMerge() {
        val codec = SyncV3OpCodec(keys(1L to rootKey1))
        val longTitle = "这是一本非常非常长的测试书籍标题".repeat(12)
        val localBook = JSONObject()
            .put("bookId", "book-001")
            .put("title", longTitle)
            .put("sourceUrl", "https://example.com/books/very-long-path/" + "x".repeat(200))
            .put("sourceHash", "a".repeat(64))
            .put("bodyManifestCid", "b".repeat(64))
            .put("catalogCid", "c".repeat(64))
            .put("deleted", true)
            .put("deletedAtMs", 1735689600000L)
        val remoteBook = localBook.copyJson().put("deleted", false).put("title", "$longTitle-remote")

        val merged = SyncV3Merge.resolve(
            "book", localBook, remoteBook,
            "1735689600000-0000-phone", "1735689605000-0000-watch", "unused"
        )
        assertTrue(merged.original.getBoolean("deleted"))
        assertEquals("book-001", merged.original.getString("bookId"))
        assertFalse(merged.original.has("title"))
        assertFalse(merged.original.has("sourceHash"))
        val plainBytes = jsonBytes(merged.original)
        assertTrue("plain=${plainBytes.size}", plainBytes.size <= 496)

        val sealed = SyncV3Intent(
            SyncV3Entity(SyncV3EntityKey("book", "book-001"), "1", "1735689605000-0000-phone", localBook, deleted = true),
            "1"
        ).write(codec, 1L)
        val wire = SyncV2Codec.decode64(sealed.getString("ciphertext"))
        assertTrue("wire=${wire.size}", wire.size <= 512)
        assertEquals("book-001", codec.open(sealed).getString("bookId"))
    }

    @Test fun p02_bookmarkTombstoneHasEmptyArraysAndMergeToleratesMissingFields() {
        val hlc = "1735689601000-0000-phone"
        val raw = JSONObject()
            .put("bookmarkId", "bm-1")
            .put("channelId", "ch-1")
            .put("itemId", "item-1")
            .put("articleId", "art-1")
            .put("title", "Long article title ".repeat(30))
            .put("deleted", true)
        val compacted = compactTombstone("bookmark", raw, hlc)
        assertTrue(compacted.getBoolean("deleted"))
        assertEquals(0, compacted.getJSONArray("highlights").length())
        assertEquals(0, compacted.getJSONArray("deletedHighlightIds").length())
        assertTrue(jsonBytes(compacted).size <= 496)

        // Merge with a remote tombstone missing highlights/deletedHighlightIds/updatedHlc completely.
        val legacyRemoteTombstone = JSONObject()
            .put("bookmarkId", "bm-1")
            .put("channelId", "ch-1")
            .put("itemId", "item-1")
            .put("deleted", true)
        val localEdit = JSONObject()
            .put("bookmarkId", "bm-1")
            .put("channelId", "ch-1")
            .put("itemId", "item-1")
            .put("updatedHlc", "1735689600000-0000-watch")
            .put("deleted", false)
            .put("highlights", JSONArray().put(JSONObject().put("id", "h1").put("text", "quote")))
            .put("deletedHighlightIds", JSONArray())

        val resolved = SyncV3Merge.resolve(
            "bookmark", localEdit, legacyRemoteTombstone,
            "1735689600000-0000-watch", "1735689602000-0000-phone", "unused"
        )
        assertTrue(resolved.original.getBoolean("deleted"))
        assertEquals(0, resolved.original.getJSONArray("highlights").length())
        assertEquals(0, resolved.original.getJSONArray("deletedHighlightIds").length())
    }

    // --- P0-3 (Pull) & P1-5 (Envelope deleted mismatch): Quarantine & Auto-release ---

    @Test fun p03_p15_pullQuarantinesPoisonPillAdvancesCursorAndReleasesOnKeyOrRevision() = runBlocking {
        var availableKeys = mapOf(1L to rootKey1)
        val dynamicKeys = SyncV3Keys(account) { availableKeys[it] }
        val codec1 = SyncV3OpCodec(keys(1L to rootKey1))
        val codec2 = SyncV3OpCodec(keys(2L to rootKey2))
        val engineCodec = SyncV3OpCodec(dynamicKeys)
        val diagnostics = mutableListOf<String>()
        val store = SyncV3RoomStore(room, "acct", dynamicKeys, "phone", {}, diagnostic = diagnostics::add)

        // Entity 1: healthy folder
        val healthyFolder = sealEnvelope(
            codec1, "folder", "f-good", "1", "1735689600000-0000-watch",
            JSONObject().put("folderId", "f-good").put("name", "Good").put("sortOrder", 1).put("deleted", false)
        )
        // Entity 2: encrypted with keyVersion 2 (unavailable initially)
        val missingKeyFolder = sealEnvelope(
            codec2, "folder", "f-k2", "1", "1735689600001-0000-watch",
            JSONObject().put("folderId", "f-k2").put("name", "Key2").put("sortOrder", 2).put("deleted", false),
            keyVersion = 2L
        )
        // Entity 3: P1-5 envelope deleted=true but plaintext deleted=false
        val tamperedFolder = sealEnvelope(
            codec1, "folder", "f-tampered", "1", "1735689600002-0000-watch",
            JSONObject().put("folderId", "f-tampered").put("name", "Tampered").put("sortOrder", 3).put("deleted", false),
            deleted = false
        ).put("deleted", true)

        var phase = 1
        var bootstrapCount = 0
        val client = http { req ->
            when (req.path) {
                "bootstrap" -> {
                    bootstrapCount++
                    val list = if (phase == 1) listOf(healthyFolder, missingKeyFolder, tamperedFolder)
                    else listOf(healthyFolder, missingKeyFolder)
                    200 to JSONObject().put("libraryId", library).put("snapshotSeq", "10")
                        .put("hasMore", false).put("entities", JSONArray(list))
                }
                "updates" -> {
                    val ops = if (phase == 2) {
                        // Higher revision for f-tampered that is now valid
                        listOf(
                            sealEnvelope(
                                codec1, "folder", "f-tampered", "2", "1735689601000-0000-watch",
                                JSONObject().put("folderId", "f-tampered").put("name", "Fixed").put("sortOrder", 3).put("deleted", false)
                            )
                        )
                    } else emptyList()
                    val nextAfter = if (phase == 2) "11" else req.url.queryParameter("after")!!
                    200 to JSONObject().put("libraryId", library).put("nextAfter", nextAfter)
                        .put("hasMore", false).put("ops", JSONArray(ops))
                }
                else -> error(req.path)
            }
        }
        val engine = SyncV3Engine(client, engineCodec, store, diagnostic = diagnostics::add)
        val status1 = JSONObject().put("libraryId", library).put("activeKeyVersion", 1).put("writable", false)

        // Round 1: healthy folder applies, cursor advances to 10, 2 poison pills quarantined.
        assertTrue(engine.round(status1))
        assertEquals("10", store.cursor()?.after)
        assertEquals(listOf("f-good"), db.v3Rows("SELECT folderId FROM note_folders").map { it.getString("folderId") })
        val quarantined1 = store.pullQuarantined().associateBy { it.key.id }
        assertEquals(setOf("f-k2", "f-tampered"), quarantined1.keys)
        assertEquals("client_key_unavailable", quarantined1.getValue("f-k2").reason)
        assertEquals("client_envelope_deleted_mismatch", quarantined1.getValue("f-tampered").reason)

        // Round 2: higher revision for f-tampered arrives -> clears quarantine and applies!
        phase = 2
        assertTrue(engine.round(status1))
        assertEquals("11", store.cursor()?.after)
        assertEquals(setOf("f-k2"), store.pullQuarantined().map { it.key.id }.toSet())
        assertTrue(db.v3Rows("SELECT folderId FROM note_folders WHERE folderId='f-tampered'").isNotEmpty())

        // Round 3: keyVersion 2 becomes available -> auto-releases f-k2 and re-bootstraps to apply it!
        phase = 3
        availableKeys = mapOf(1L to rootKey1, 2L to rootKey2)
        val status2 = JSONObject().put("libraryId", library).put("activeKeyVersion", 2).put("writable", false)
        assertTrue(engine.round(status2))
        assertEquals(2, bootstrapCount)
        assertTrue(store.pullQuarantined().isEmpty())
        assertEquals(setOf("f-good", "f-tampered", "f-k2"), db.v3Rows("SELECT folderId FROM note_folders").map { it.getString("folderId") }.toSet())
    }

    // --- P0-3 (Publish): Quota skips meta but keeps state; poison pill shelved; retryable throws ---

    @Test fun p03_publishQuotaSkipsMetaContinuesStateAndPoisonPillIsShelved() = runBlocking {
        val codec = SyncV3OpCodec(keys(1L to rootKey1))
        val uploadedIds = mutableListOf<String>()
        val shelved = mutableMapOf<SyncV3EntityKey, String>()
        val hlc = "1735689600000-0000-phone"

        fun intent(type: String, id: String, payload: JSONObject = JSONObject().put("id", id)) =
            SyncV3Intent(SyncV3Entity(SyncV3EntityKey(type, id), "0", hlc, payload), "0", localToken = "tok-$id")

        // Case A: quota_exceeded on meta plane skips remaining meta but still uploads state plane
        val pendingA = listOf(
            intent("folder", "meta-1"),
            intent("folder", "meta-2"),
            intent("bookmark", "state-1")
        )
        val storeA = MemoryStore(pendingA, shelved)
        val clientA = http { req ->
            when (req.path) {
                "updates" -> 200 to JSONObject().put("libraryId", library).put("nextAfter", "1").put("hasMore", false).put("ops", JSONArray())
                "ops" -> {
                    val ops = req.json().getJSONArray("ops").objects()
                    if (ops.any { it.getString("entityType") == "folder" }) {
                        402 to JSONObject().put("error", JSONObject().put("code", "quota_exceeded"))
                    } else {
                        uploadedIds.addAll(ops.map { it.getString("entityId") })
                        200 to JSONObject().put("results", JSONArray(ops.map {
                            JSONObject().put("opId", it.getString("opId")).put("status", "applied").put("newVersion", "1")
                        }))
                    }
                }
                else -> error(req.path)
            }
        }
        val engineA = SyncV3Engine(clientA, codec, storeA)
        val status = JSONObject().put("libraryId", library).put("activeKeyVersion", 1).put("writable", true)
        assertTrue(engineA.round(status))
        assertEquals(listOf("state-1"), uploadedIds)

        // Case B: deterministic poison pill in a multi-op batch falls back and shelves only the bad item
        uploadedIds.clear()
        shelved.clear()
        val pendingB = listOf(
            intent("folder", "good-1"),
            intent("folder", "bad-clock"),
            intent("folder", "good-2")
        )
        val storeB = MemoryStore(pendingB, shelved)
        val clientB = http { req ->
            when (req.path) {
                "updates" -> 200 to JSONObject().put("libraryId", library).put("nextAfter", "1").put("hasMore", false).put("ops", JSONArray())
                "ops" -> {
                    val ops = req.json().getJSONArray("ops").objects()
                    if (ops.any { it.getString("entityId") == "bad-clock" }) {
                        400 to JSONObject().put("error", JSONObject().put("code", "clock_skew_exceeded"))
                    } else {
                        uploadedIds.addAll(ops.map { it.getString("entityId") })
                        200 to JSONObject().put("results", JSONArray(ops.map {
                            JSONObject().put("opId", it.getString("opId")).put("status", "applied").put("newVersion", "1")
                        }))
                    }
                }
                else -> error(req.path)
            }
        }
        assertTrue(SyncV3Engine(clientB, codec, storeB).round(status))
        assertEquals(listOf("good-1", "good-2"), uploadedIds)
        assertEquals(mapOf(SyncV3EntityKey("folder", "bad-clock") to "clock_skew_exceeded"), shelved)

        // Case C: retryable 503 throws and aborts batch
        val storeC = MemoryStore(listOf(intent("folder", "retry-1")), mutableMapOf())
        val clientC = http { req ->
            when (req.path) {
                "updates" -> 200 to JSONObject().put("libraryId", library).put("nextAfter", "1").put("hasMore", false).put("ops", JSONArray())
                "ops" -> 503 to JSONObject().put("error", JSONObject().put("code", "service_unavailable"))
                else -> error(req.path)
            }
        }
        val err = assertThrows(SyncV3HttpError::class.java) {
            runBlocking { SyncV3Engine(clientC, codec, storeC).round(status) }
        }
        assertEquals(503, err.status)
    }

    // --- P1-1: Note delete vs edit conflict preserves edit as copy ---

    @Test fun p11_noteDeleteVsEditNeverLosesEdits() {
        val h1 = "1735689600000-0000-phone"
        val h2 = "1735689605000-0000-watch"
        val liveNote = JSONObject()
            .put("noteId", "n1").put("title", "Edited").put("contentSha256", "a".repeat(64))
            .put("folderId", "f1").put("deleted", false)
        val deletedNote = JSONObject()
            .put("noteId", "n1").put("title", "Old").put("contentSha256", "b".repeat(64))
            .put("folderId", "f1").put("deleted", true)

        // 1. Both deleted -> compact tombstone, no copy
        val bothDeleted = SyncV3Merge.resolve("note", deletedNote, deletedNote, h1, h2, "copy-1")
        assertTrue(bothDeleted.original.getBoolean("deleted"))
        assertNull(bothDeleted.copy)
        assertFalse(bothDeleted.original.has("title"))

        // 2. Local deleted, remote edited -> original is compact tombstone, remote saved as copy
        val localDelRemoteEdit = SyncV3Merge.resolve("note", deletedNote, liveNote, h1, h2, "copy-2")
        assertTrue(localDelRemoteEdit.original.getBoolean("deleted"))
        assertEquals("n1", localDelRemoteEdit.original.getString("noteId"))
        val remoteCopy = requireNotNull(localDelRemoteEdit.copy)
        assertEquals("copy-2", remoteCopy.getString("noteId"))
        assertEquals("n1", remoteCopy.getString("conflictOfNoteId"))
        assertFalse(remoteCopy.getBoolean("deleted"))
        assertEquals("Edited", remoteCopy.getString("title"))

        // 3. Local edited, remote deleted -> original is compact tombstone, local saved as copy
        val localEditRemoteDel = SyncV3Merge.resolve("note", liveNote, deletedNote, h1, h2, "copy-3")
        assertTrue(localEditRemoteDel.original.getBoolean("deleted"))
        val localCopy = requireNotNull(localEditRemoteDel.copy)
        assertEquals("copy-3", localCopy.getString("noteId"))
        assertEquals("n1", localCopy.getString("conflictOfNoteId"))
        assertFalse(localCopy.getBoolean("deleted"))
        assertEquals("Edited", localCopy.getString("title"))
    }

    // --- P1-2: Real persistent HLC with counter, server offset & 24h drift guard ---

    @Test fun p12_hlcMonotonicCounterPersistenceOffsetAndFutureDriftGuard() {
        var now = 1_735_689_600_000L
        val k = keys(1L to rootKey1)
        val store1 = SyncV3RoomStore(room, "acct", k, "phone", {}, nowMillis = { now })

        val h1 = store1.nextHlc()
        val h2 = store1.nextHlc()
        val h3 = store1.nextHlc()
        assertEquals("1735689600000-0000-phone", h1)
        assertEquals("1735689600000-0001-phone", h2)
        assertEquals("1735689600000-0002-phone", h3)

        // Apply server clock offset (+5s) and verify persistence across a new store instance
        store1.setServerClockOffsetMs(5_000L)
        val h4 = store1.nextHlc()
        assertEquals("1735689605000-0000-phone", h4)

        // Observe valid remote HLC (+1h within 24h limit) -> advances lastHlc
        val validRemote = "1735693200000-0007-watch"
        store1.observeRemoteHlc(validRemote)
        // Observe malicious far-future remote HLC (+48h > 24h limit) -> ignored!
        val farFuture = SyncV3HlcClock.format(now + 48L * 3600L * 1000L, 0, "evil")
        store1.observeRemoteHlc(farFuture)

        // Reopen store on same DB -> loads persisted lastHlc & offset
        val store2 = SyncV3RoomStore(room, "acct", k, "phone", {}, nowMillis = { now })
        assertEquals(5_000L, store2.hlcClock.serverClockOffsetMs)
        val h5 = store2.nextHlc()
        assertEquals("1735693200000-0008-phone", h5)
        assertTrue(h5 > validRemote)
        assertTrue(h5 < farFuture)
    }

    // --- P1-3 & P2-3: book_progress readRanges & associativity ---

    @Test fun p13_p23_bookProgressReadRangesHandlesMidBookAndIsAssociative() {
        // Reading chapters 3000..5100 previously threw client_state_limit; now compresses to 1 range
        val midRead = (3000..5100).toList()
        val sparse = SyncV3Merge.compressRead(6000, midRead, emptyList())
        assertEquals(listOf(3000..5100), sparse.ranges)

        fun rangePayload(ranges: List<IntRange>, hlc: String, stamps: JSONObject = JSONObject()) = JSONObject()
            .put("bookId", "book-1")
            .put("readMaxOrdinal", 0)
            .put("readMaxHlc", hlc)
            .put("currentOrdinal", 3000)
            .put("cursorHlc", hlc)
            .put("currentOffsetBytes", 0)
            .put("currentProgressMicros", 0)
            .put("extraRead", JSONArray())
            .put("unreadExceptions", JSONArray())
            .put("starredOrdinals", JSONArray())
            .put("deletedOrdinals", JSONArray())
            .put("readRanges", SyncV3Merge.rangesToJson(ranges))
            .put("ordinalStamps", stamps)

        val a = rangePayload(listOf(3000..4500), "1735689601000-0000-phone")
        val b = rangePayload(listOf(4000..5100), "1735689602000-0000-watch")
        val cStamps = JSONObject().put("4200", JSONObject().put("read", JSONObject().put("hlc", "1735689603000-0000-mini").put("v", 0)))
        val c = rangePayload(listOf(5000..5500), "1735689601500-0000-mini", cStamps)

        val ab_c = SyncV3Merge.bookProgress(SyncV3Merge.bookProgress(a, b), c)
        val a_bc = SyncV3Merge.bookProgress(a, SyncV3Merge.bookProgress(b, c))
        assertEquals(SyncV2Codec.canonical(ab_c), SyncV2Codec.canonical(a_bc))
        assertEquals(listOf(3000..4199, 4201..5500), SyncV3Merge.parseReadRanges(ab_c.getJSONArray("readRanges")))

        // > 2048 disjoint ranges after legacy overflow throws client_state_limit
        val tooManyDisjoint = (1..8200 step 2).toList() // 4100 disjoint single-chapter ranges
        assertEquals("client_state_limit", assertThrows(SyncV3Error::class.java) {
            SyncV3Merge.compressRead(9000, tooManyDisjoint, emptyList())
        }.code)
    }

    // --- P1-4: channel_cursor retains unknown item stamps ---

    @Test fun p14_channelCursorRetainsUnknownItemsWithoutThrowing() {
        val h1 = "1735689601000-0000-phone"
        val h2 = "1735689602000-0000-watch"
        val a = JSONObject()
            .put("channelId", "ch-1")
            .put("readCursorTimeMs", 1000L)
            .put("readCursorHlc", h1)
            .put("extraReadItemIds", JSONArray(listOf("unknown-read")))
            .put("unreadExceptionItemIds", JSONArray())
            .put("itemStamps", JSONObject().put("unknown-read", JSONObject().put("read", JSONObject().put("hlc", h1).put("v", 1))))
        val b = JSONObject()
            .put("channelId", "ch-1")
            .put("readCursorTimeMs", 1000L)
            .put("readCursorHlc", h2)
            .put("extraReadItemIds", JSONArray())
            .put("unreadExceptionItemIds", JSONArray(listOf("unknown-unread")))
            .put("itemStamps", JSONObject().put("unknown-unread", JSONObject().put("read", JSONObject().put("hlc", h2).put("v", 0))))

        val merged = SyncV3Merge.channelCursor(a, b, mapOf("known-1" to 500L))
        assertEquals(listOf("unknown-read"), merged.getJSONArray("extraReadItemIds").strings())
        assertEquals(listOf("unknown-unread"), merged.getJSONArray("unreadExceptionItemIds").strings())
        assertEquals(1, merged.getJSONObject("itemStamps").getJSONObject("unknown-read").getJSONObject("read").getInt("v"))
        assertEquals(0, merged.getJSONObject("itemStamps").getJSONObject("unknown-unread").getJSONObject("read").getInt("v"))
    }

    // --- P1-6: Sequence rollback triggers re-bootstrap ---

    @Test fun p16_sequenceRollbackTriggersRebootstrap() = runBlocking {
        val codec = SyncV3OpCodec(keys(1L to rootKey1))
        val calls = mutableListOf<String>()
        val store = MemoryStore(emptyList(), mutableMapOf()).apply {
            cursor = SyncV3Store.Cursor(library, "50")
        }
        val client = http { req ->
            calls.add(req.path + ":" + req.url.encodedQuery.orEmpty())
            when {
                req.path == "updates" && req.url.queryParameter("after") == "50" ->
                    200 to JSONObject().put("libraryId", library).put("nextAfter", "50")
                        .put("headSeq", "12").put("hasMore", false).put("ops", JSONArray())
                req.path == "bootstrap" ->
                    200 to JSONObject().put("libraryId", library).put("snapshotSeq", "12")
                        .put("hasMore", false).put("entities", JSONArray())
                req.path == "updates" && req.url.queryParameter("after") == "12" ->
                    200 to JSONObject().put("libraryId", library).put("nextAfter", "14")
                        .put("headSeq", "14").put("hasMore", false).put("ops", JSONArray())
                else -> error(req.url)
            }
        }
        val status = JSONObject().put("libraryId", library).put("activeKeyVersion", 1).put("writable", false)
        assertTrue(SyncV3Engine(client, codec, store).round(status))
        assertEquals("14", store.cursor?.after)
        assertEquals(listOf("updates:after=50", "bootstrap:", "updates:after=12"), calls)
    }

    // --- P1-7: Publish batching (64 ops / 480 KiB) & acknowledge single-row read ---

    @Test fun p17_publishBatchesBy64OpsAndAcknowledgeWorksPerRow() = runBlocking {
        val codec = SyncV3OpCodec(keys(1L to rootKey1))
        val k = keys(1L to rootKey1)
        val store = SyncV3RoomStore(room, "acct", k, "phone", {})
        store.adopt(library, "1", emptyList(), union = false)
        repeat(70) { i ->
            writer.upsert(
                "note_folders", listOf("folderId"),
                JSONObject().put("folderId", "f-%03d".format(i)).put("name", "Folder $i").put("updatedAt", 1000L + i)
            )
        }
        val batchSizes = mutableListOf<Int>()
        val client = http { req ->
            when (req.path) {
                "updates" -> 200 to JSONObject().put("libraryId", library).put("nextAfter", "1").put("hasMore", false).put("ops", JSONArray())
                "ops" -> {
                    val ops = req.json().getJSONArray("ops").objects()
                    batchSizes.add(ops.size)
                    200 to JSONObject().put("results", JSONArray(ops.mapIndexed { idx, op ->
                        JSONObject().put("opId", op.getString("opId")).put("status", "applied").put("newVersion", (idx + 1).toString())
                    }))
                }
                else -> error(req.path)
            }
        }
        val status = JSONObject().put("libraryId", library).put("activeKeyVersion", 1).put("writable", true)
        assertTrue(SyncV3Engine(client, codec, store).round(status))
        assertEquals(listOf(64, 6), batchSizes)
        assertTrue(store.pending().isEmpty())
        assertEquals(70, store.entities().size)
    }

    // --- P1-12: First-time adoption commits metadata & cursor before note hydration ---

    @Test fun p112_firstAdoptionCommitsMetadataAndCursorBeforeNoteHydration() = runBlocking {
        val k = keys(1L to rootKey1)
        val codec = SyncV3OpCodec(k)
        val blobCodec = SyncV3BlobCodec(k)
        val noteText = "# Hello from cloud\nDeferred body content"
        val noteBytes = noteText.toByteArray(Charsets.UTF_8)
        val noteHash = v3Cid(noteBytes)
        val blobStore = linkedMapOf<String, ByteArray>()
        val packed = SyncV3BlobPacker.pack(
            blobCodec, SyncV3BlobKind.NOTE_BODY, 1L, SyncV2Codec.sha(noteBytes),
            noteBytes.size.toLong(), 4,
            { index, len -> noteBytes.copyOfRange(index * V3_BLOCK, index * V3_BLOCK + len) },
            blobStore::put
        )
        blobStore[packed.cid] = packed.record
        val notePayload = JSONObject()
            .put("noteId", "n-deferred")
            .put("title", "Deferred Note")
            .put("excerpt", "Hello from cloud")
            .put("pinned", false)
            .put("createdAtMs", 100L)
            .put("updatedAtMs", 200L)
            .put("deleted", false)
            .put("deletedAtMs", 0L)
            .put("contentSha256", noteHash)
            .put("contentCid", packed.cid)
            .put("contentBytes", noteBytes.size)
            .put("attachments", JSONArray())
        val noteEnv = sealEnvelope(codec, "note", "n-deferred", "1", "1735689600000-0000-watch", notePayload)

        var failBlobs = true
        var bootstrapCalls = 0
        val client = SyncV3Http("https://example.invalid", "phone") { builder ->
            val req = builder.build()
            val path = req.url.encodedPath.substringAfter("/sync/v3/")
            if (path.startsWith("blobs/")) {
                if (failBlobs) throw IOException("simulated weak network drop")
                val cid = path.substringAfter('/')
                val bytes = checkNotNull(blobStore[cid])
                val range = req.header("Range")?.removePrefix("bytes=")?.split('-')?.map(String::toInt)
                val slice = if (range == null) bytes else bytes.copyOfRange(range[0], range[1] + 1)
                return@SyncV3Http Response.Builder().request(req).protocol(Protocol.HTTP_1_1)
                    .code(if (range == null) 200 else 206).message("ok")
                    .header("ETag", "\"$cid\"")
                    .header("Content-Length", slice.size.toString())
                    .apply { if (range != null) header("Content-Range", "bytes ${range[0]}-${range[1]}/${bytes.size}") }
                    .body((if (req.method == "HEAD") ByteArray(0) else slice).toResponseBody()).build()
            }
            val reply = when (path) {
                "bootstrap" -> {
                    bootstrapCalls++
                    JSONObject().put("libraryId", library).put("snapshotSeq", "7")
                        .put("hasMore", false).put("entities", JSONArray(listOf(noteEnv)))
                }
                "updates" -> JSONObject().put("libraryId", library).put("nextAfter", req.url.queryParameter("after"))
                    .put("hasMore", false).put("ops", JSONArray())
                else -> error(path)
            }
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("ok")
                .body(reply.toString().toResponseBody()).build()
        }

        val status = JSONObject().put("libraryId", library).put("activeKeyVersion", 1).put("writable", false)
        // Round 1: blob download fails with IOException, yet metadata + cursor ARE committed!
        SyncV3PhoneRuntime(
            client, room, "acct", account, "phone", mapOf(1 to rootKey1.copyOf()),
            scratch.root, scratch.root, null, {}
        ).use { runtime ->
            assertTrue(runtime.round(status))
        }
        assertEquals(1, bootstrapCalls)
        val storeCheck = SyncV3RoomStore(room, "acct", k, "phone", {})
        assertEquals("7", storeCheck.cursor()?.after)
        val rowBefore = db.v3Rows("SELECT title,markdown,plainText FROM notes WHERE noteId='n-deferred'").single()
        assertEquals("Deferred Note", rowBefore.getString("title"))
        assertEquals("", rowBefore.getString("markdown"))
        assertEquals("Hello from cloud", rowBefore.getString("plainText"))
        assertEquals(1, storeCheck.pendingHydrationNotes().size)

        // Round 2: network recovers -> does NOT re-bootstrap; hydrates the pending note body!
        failBlobs = false
        SyncV3PhoneRuntime(
            client, room, "acct", account, "phone", mapOf(1 to rootKey1.copyOf()),
            scratch.root, scratch.root, null, {}
        ).use { runtime ->
            assertTrue(runtime.round(status))
        }
        assertEquals(1, bootstrapCalls)
        val rowAfter = db.v3Rows("SELECT title,markdown FROM notes WHERE noteId='n-deferred'").single()
        assertEquals(noteText, rowAfter.getString("markdown"))
        assertTrue(storeCheck.pendingHydrationNotes().isEmpty())
    }

    private class MemoryStore(
        private val pendingIntents: List<SyncV3Intent>,
        private val shelved: MutableMap<SyncV3EntityKey, String>
    ) : SyncV3Store {
        var cursor: SyncV3Store.Cursor? = SyncV3Store.Cursor("66666666-7777-4888-8999-aaaaaaaaaaaa", "1")
        override fun cursor() = cursor
        override fun invalidateLibrary() { cursor = null }
        override fun adopt(library: String, after: String, entities: List<SyncV3Entity>, union: Boolean, writable: Boolean): Boolean {
            cursor = SyncV3Store.Cursor(library, after)
            return true
        }
        override fun apply(library: String, after: String, entities: List<SyncV3Entity>) {
            cursor = SyncV3Store.Cursor(library, after)
        }
        override fun pending() = pendingIntents
        override fun dropMissingLocalBody(intent: SyncV3Intent) {}
        override fun acknowledge(original: SyncV3Intent, uploaded: SyncV3Entity) {}
        override fun saveConflictCopy(intent: SyncV3Intent) {}
        override fun blob(cid: String): ByteArray? = null
        override fun itemTimes(channelId: String) = emptyMap<String, Long>()
        override fun shelvePublish(intent: SyncV3Intent, reason: String, keyVersion: Long) {
            shelved[intent.entity.key] = reason
        }
    }
}

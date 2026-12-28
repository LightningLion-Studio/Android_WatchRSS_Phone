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
        assertEquals(SyncV3PendingReason.KEY, engine.pendingReason)
        assertEquals("10", store.cursor()?.after)
        assertEquals(listOf("f-good"), db.v3Rows("SELECT folderId FROM note_folders").map { it.getString("folderId") })
        val quarantined1 = store.pullQuarantined().associateBy { it.key.id }
        assertEquals(setOf("f-k2", "f-tampered"), quarantined1.keys)
        assertEquals("client_key_unavailable", quarantined1.getValue("f-k2").reason)
        assertEquals("client_envelope_deleted_mismatch", quarantined1.getValue("f-tampered").reason)

        // Round 2: higher revision for f-tampered arrives -> clears quarantine and applies!
        phase = 2
        assertTrue(engine.round(status1))
        assertEquals(SyncV3PendingReason.KEY, engine.pendingReason)
        assertEquals("11", store.cursor()?.after)
        assertEquals(setOf("f-k2"), store.pullQuarantined().map { it.key.id }.toSet())
        assertTrue(db.v3Rows("SELECT folderId FROM note_folders WHERE folderId='f-tampered'").isNotEmpty())

        // Round 3: keyVersion 2 becomes available -> auto-releases f-k2 and re-bootstraps to apply it!
        phase = 3
        availableKeys = mapOf(1L to rootKey1, 2L to rootKey2)
        val status2 = JSONObject().put("libraryId", library).put("activeKeyVersion", 2).put("writable", false)
        assertTrue(engine.round(status2))
        assertEquals(2, bootstrapCount)
        assertNull(engine.pendingReason)
        assertFalse(store.hasUnpublishedEdits())
        assertTrue(store.pullQuarantined().isEmpty())
        assertEquals(setOf("f-good", "f-tampered", "f-k2"), db.v3Rows("SELECT folderId FROM note_folders").map { it.getString("folderId") }.toSet())
    }

    @Test fun TV25_unknownTypesInSnapshotAndUpdatesAreSilent() = runBlocking {
        val keyRing = keys(1L to rootKey1)
        val codec = SyncV3OpCodec(keyRing)
        val diagnostics = mutableListOf<String>()
        val store = SyncV3RoomStore(room, "acct", keyRing, "phone", {}, diagnostic = diagnostics::add)
        fun page(prefix: String): JSONArray {
            fun folder(id: String) = sealEnvelope(codec, "folder", id, "1", "1735689600000-0000-watch",
                JSONObject().put("folderId", id).put("name", id))
            fun future(deleted: Boolean) = JSONObject().put("entityType", "future").put("entityId", "$prefix-$deleted")
                .put("deleted", deleted) // No decryption metadata.
            return JSONArray().put(folder("${prefix}1")).put(future(false)).put(future(true)).put(folder("${prefix}2"))
        }
        val client = http { req ->
            val response = JSONObject().put("libraryId", library).put("hasMore", false)
            when (req.path) {
                "bootstrap" -> 200 to response.put("entities", page("s")).put("snapshotSeq", "4")
                "updates" -> {
                    assertEquals("4", req.url.queryParameter("after"))
                    200 to response.put("ops", page("u")).put("nextAfter", "8")
                }
                else -> error(req.path)
            }
        }
        val engine = SyncV3Engine(client, codec, store, diagnostic = diagnostics::add)
        assertTrue(engine.round(JSONObject().put("libraryId", library).put("activeKeyVersion", 1).put("writable", true)))
        assertNull(engine.pendingReason)
        assertEquals(mapOf("future" to 4), engine.skippedUnknownTypes())
        assertEquals(setOf("s1", "s2", "u1", "u2"), store.entities().map { it.key.id }.toSet())
        assertEquals("8", store.cursor()?.after)
        assertTrue(store.pullQuarantined().isEmpty())
        assertTrue(diagnostics.toString(), diagnostics.isEmpty())
        assertTrue(store.pending().isEmpty())
        val empty = http { req ->
            assertEquals("updates", req.path)
            assertEquals("8", req.url.queryParameter("after"))
            200 to JSONObject().put("libraryId", library).put("hasMore", false)
                .put("ops", JSONArray()).put("nextAfter", "8")
        }
        val restarted = SyncV3Engine(empty, codec, SyncV3RoomStore(room, "acct", keyRing, "phone", {}))
        assertTrue(restarted.round(JSONObject().put("libraryId", library).put("activeKeyVersion", 1).put("writable", true)))
        assertTrue(restarted.skippedUnknownTypes().isEmpty())
        assertNull(restarted.pendingReason)
    }

    @Test fun schemaUpgradeRetriesSnapshotAcrossRestartAndKeepsOfflineEdits() = runBlocking {
        val keyRing = keys(1L to rootKey1)
        val codec = SyncV3OpCodec(keyRing)
        fun reopen() = SyncV3RoomStore(room, "acct", keyRing, "phone", {})
        val old = reopen()
        assertTrue(old.adopt(library, "4", emptyList(), union = false))
        writer.upsert("note_folders", listOf("folderId"),
            JSONObject().put("folderId", "offline").put("name", "Local").put("updatedAt", 1000L))
        db.execSQL("UPDATE syncv3_meta SET schemaEpoch=? WHERE scope='acct'",
            arrayOf(SyncV3RoomStore.SCHEMA_EPOCH - 1))
        val status = JSONObject().put("libraryId", library).put("activeKeyVersion", 1).put("writable", false)
        var snapshots = 0
        val client = http { req ->
            val response = JSONObject().put("libraryId", library).put("hasMore", false)
            when (req.path) {
                "bootstrap" -> {
                    if (++snapshots == 1) throw IOException("offline")
                    val recovered = sealEnvelope(codec, "folder", "recovered", "1", "1735689600000-0000-watch",
                        JSONObject().put("folderId", "recovered").put("name", "Recovered"))
                    200 to response.put("entities", JSONArray().put(recovered)).put("snapshotSeq", "5")
                }
                "updates" -> {
                    assertEquals("5", req.url.queryParameter("after"))
                    200 to response.put("ops", JSONArray()).put("nextAfter", "5")
                }
                else -> error(req.path)
            }
        }
        assertTrue(runCatching { SyncV3Engine(client, codec, reopen()).round(status) }.isFailure)
        assertTrue(reopen().needsBootstrap())
        assertEquals("4", reopen().cursor()?.after)
        repeat(2) {
            val engine = SyncV3Engine(client, codec, reopen())
            assertTrue(engine.round(status))
            assertEquals(SyncV3PendingReason.READ_ONLY, engine.pendingReason)
            assertFalse(reopen().needsBootstrap())
            assertTrue(db.v3Rows("SELECT id FROM syncv3_pending_hlc").isEmpty())
        }
        assertEquals(2, snapshots)
        assertTrue(reopen().entities().any { it.key.id == "recovered" })
        assertTrue(reopen().pending().any { it.entity.key.id == "offline" })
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
            intent("book", "new-book"),
            intent("book_progress", "new-book"),
            intent("bookmark", "state-1")
        )
        var full = true
        val storeA = MemoryStore(pendingA, shelved)
        val clientA = http { req ->
            when (req.path) {
                "updates" -> 200 to JSONObject().put("libraryId", library).put("nextAfter", "1").put("hasMore", false).put("ops", JSONArray())
                "ops" -> {
                    val ops = req.json().getJSONArray("ops").objects()
                    if (full && ops.any { it.getString("entityType") == "folder" }) {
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
        assertEquals(SyncV3PendingReason.QUOTA, engineA.pendingReason)
        assertEquals(listOf("meta-1", "meta-2", "new-book", "new-book"), storeA.pending().map { it.entity.key.id })
        full = false
        repeat(2) {
            assertTrue(engineA.round(status))
            assertEquals(null, engineA.pendingReason)
        }
        assertEquals(listOf("state-1", "meta-1", "meta-2", "new-book", "new-book"), uploadedIds)

        // Case B: deterministic poison pill in a multi-op batch falls back and shelves only the bad item
        uploadedIds.clear()
        shelved.clear()
        val pendingB = listOf(
            intent("folder", "good-1"),
            intent("folder", "bad-payload"),
            intent("folder", "good-2")
        )
        val storeB = MemoryStore(pendingB, shelved)
        val clientB = http { req ->
            when (req.path) {
                "updates" -> 200 to JSONObject().put("libraryId", library).put("nextAfter", "1").put("hasMore", false).put("ops", JSONArray())
                "ops" -> {
                    val ops = req.json().getJSONArray("ops").objects()
                    if (ops.any { it.getString("entityId") == "bad-payload" }) {
                        413 to JSONObject().put("error", JSONObject().put("code", "payload_too_large"))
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
        val engineB = SyncV3Engine(clientB, codec, storeB)
        assertTrue(engineB.round(status))
        assertEquals(SyncV3PendingReason.QUARANTINE, engineB.pendingReason)
        assertEquals(listOf("good-1", "good-2"), uploadedIds)
        assertEquals(mapOf(SyncV3EntityKey("folder", "bad-payload") to "payload_too_large"), shelved)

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

    // --- R2 N-P0-1 / Astra P0-1 / P2-17: Unhydrated note metadata edit never wipes cloud body ---

    @Test fun r2_p01_unhydratedNoteTitleEditNeverOverwritesCloudBodyAndHydratesSafely() = runBlocking {
        val k = keys(1L to rootKey1)
        val codec = SyncV3OpCodec(k)
        val blobCodec = SyncV3BlobCodec(k)
        val cloudBody = "# Cloud Body\nImportant content that must never be wiped"
        val cloudBytes = cloudBody.toByteArray(Charsets.UTF_8)
        val cloudHash = v3Cid(cloudBytes)
        val blobStore = linkedMapOf<String, ByteArray>()
        val packed = SyncV3BlobPacker.pack(
            blobCodec, SyncV3BlobKind.NOTE_BODY, 1L, SyncV2Codec.sha(cloudBytes),
            cloudBytes.size.toLong(), 4,
            { index, len -> cloudBytes.copyOfRange(index * V3_BLOCK, index * V3_BLOCK + len) },
            blobStore::put
        )
        blobStore[packed.cid] = packed.record
        val notePayload = JSONObject()
            .put("noteId", "n-pending")
            .put("title", "Original Title")
            .put("excerpt", "Cloud Body")
            .put("pinned", false)
            .put("createdAtMs", 100L)
            .put("updatedAtMs", 200L)
            .put("deleted", false)
            .put("deletedAtMs", 0L)
            .put("contentSha256", cloudHash)
            .put("contentCid", packed.cid)
            .put("contentBytes", cloudBytes.size)
            .put("attachments", JSONArray())
        val noteEnv = sealEnvelope(codec, "note", "n-pending", "1", "1735689600000-0000-watch", notePayload)

        var failBlobs = true
        val uploadedPayloads = mutableListOf<JSONObject>()
        val client = SyncV3Http("https://example.invalid", "phone") { builder ->
            val req = builder.build()
            val path = req.url.encodedPath.substringAfter("/sync/v3/")
            if (path.startsWith("blobs/")) {
                if (path == "blobs/check") {
                    val cids = req.json().getJSONArray("cids").strings()
                    val present = JSONArray(cids.filter { it in blobStore }.map { JSONObject().put("cid", it) })
                    val missing = JSONArray(cids.filterNot { it in blobStore })
                    return@SyncV3Http Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("ok")
                        .body(JSONObject().put("present", present).put("missing", missing).toString().toResponseBody()).build()
                }
                if (failBlobs) throw IOException("blob download unavailable")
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
                "bootstrap" -> JSONObject().put("libraryId", library).put("snapshotSeq", "1")
                    .put("hasMore", false).put("entities", JSONArray(listOf(noteEnv)))
                "updates" -> JSONObject().put("libraryId", library).put("nextAfter", req.url.queryParameter("after"))
                    .put("hasMore", false).put("ops", JSONArray())
                "ops" -> {
                    val ops = req.json().getJSONArray("ops").objects()
                    ops.forEach { uploadedPayloads.add(codec.open(it)) }
                    JSONObject().put("results", JSONArray(ops.map {
                        JSONObject().put("opId", it.getString("opId")).put("status", "applied").put("newVersion", "2")
                    }))
                }
                else -> error(path)
            }
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("ok")
                .body(reply.toString().toResponseBody()).build()
        }

        val status = JSONObject().put("libraryId", library).put("activeKeyVersion", 1).put("writable", true)
        // Round 1: bootstrap adopts metadata, blob download fails -> note is in syncv3_pending_body.
        SyncV3PhoneRuntime(
            client, room, "acct", account, "phone", mapOf(1 to rootKey1.copyOf()),
            scratch.root, scratch.root, null, {}
        ).use { runtime ->
            assertTrue(runtime.round(status))
        }
        val storeCheck = SyncV3RoomStore(room, "acct", k, "phone", {})
        assertTrue(storeCheck.isNotePendingHydration("n-pending"))
        assertEquals("n-pending", storeCheck.pendingHydrationNote("n-pending")?.key?.id)

        // Bluetooth export skips unhydrated placeholder note.
        val placeholderEntity = room.noteDao().note("n-pending")!!
        val btManifest = com.lightningstudio.watchrss.phone.connection.bluetooth.NoteSyncPayload.manifest(
            "phone", listOf(placeholderEntity)
        )
        assertEquals(0, btManifest.getJSONArray("notes").length())

        // User renames title & pins while body is still unhydrated.
        db.execSQL("UPDATE notes SET title='Renamed Title', pinned=1, updatedAt=500 WHERE noteId='n-pending'")

        // Round 2: blobs still fail -> MUST NOT publish empty markdown to cloud!
        assertThrows(IOException::class.java) {
            runBlocking {
                SyncV3PhoneRuntime(
                    client, room, "acct", account, "phone", mapOf(1 to rootKey1.copyOf()),
                    scratch.root, scratch.root, null, {}
                ).use { runtime -> runtime.round(status) }
            }
        }
        assertTrue("Must not upload empty body while blobs unavailable", uploadedPayloads.isEmpty())
        assertTrue(storeCheck.isNotePendingHydration("n-pending"))

        // Round 3: blobs recover -> hydrates body while preserving Renamed Title & pinned=1, then publishes intact body!
        failBlobs = false
        SyncV3PhoneRuntime(
            client, room, "acct", account, "phone", mapOf(1 to rootKey1.copyOf()),
            scratch.root, scratch.root, null, {}
        ).use { runtime ->
            assertTrue(runtime.round(status))
        }
        assertFalse(storeCheck.isNotePendingHydration("n-pending"))
        val localAfter = room.noteDao().note("n-pending")!!
        assertEquals("Renamed Title", localAfter.title)
        assertTrue(localAfter.pinned)
        assertEquals(cloudBody, localAfter.markdown)
        assertEquals(1, uploadedPayloads.size)
        val uploaded = uploadedPayloads.single()
        assertEquals("Renamed Title", uploaded.getString("title"))
        assertEquals(cloudHash, uploaded.getString("contentSha256"))
        assertEquals(packed.cid, uploaded.getString("contentCid"))
        assertEquals(cloudBytes.size, uploaded.getInt("contentBytes"))
    }

    // --- R2 Astra P0-5 / Fable N-P1-6: Snapshot rebuild never deletes quarantined entity ---

    @Test fun r2_p05_snapshotRebuildPreservesQuarantinedEntityLocalProjection() = runBlocking {
        val codec1 = SyncV3OpCodec(keys(1L to rootKey1))
        val codec2 = SyncV3OpCodec(keys(2L to rootKey2))
        val store = SyncV3RoomStore(room, "acct", keys(1L to rootKey1), "phone", {})

        val folderV1 = sealEnvelope(
            codec1, "folder", "f-protected", "1", "1735689600000-0000-watch",
            JSONObject().put("folderId", "f-protected").put("name", "Readable V1").put("sortOrder", 1).put("deleted", false)
        )
        val folderV2MissingKey = sealEnvelope(
            codec2, "folder", "f-protected", "2", "1735689605000-0000-watch",
            JSONObject().put("folderId", "f-protected").put("name", "Key2 V2").put("sortOrder", 1).put("deleted", false),
            keyVersion = 2L
        )
        var phase = 1
        val client = http { req ->
            when (req.path) {
                "bootstrap" -> {
                    val list = if (phase == 1) listOf(folderV1) else listOf(folderV2MissingKey)
                    200 to JSONObject().put("libraryId", library).put("snapshotSeq", if (phase == 1) "5" else "10")
                        .put("hasMore", false).put("entities", JSONArray(list))
                }
                "updates" -> {
                    if (phase == 2 && req.url.queryParameter("after") == "5") {
                        410 to JSONObject().put("error", JSONObject().put("code", "cursor_expired"))
                    } else {
                        200 to JSONObject().put("libraryId", library).put("nextAfter", req.url.queryParameter("after")!!)
                            .put("hasMore", false).put("ops", JSONArray())
                    }
                }
                else -> error(req.path)
            }
        }
        val engine = SyncV3Engine(client, codec1, store)
        val status = JSONObject().put("libraryId", library).put("activeKeyVersion", 1).put("writable", false)

        // Round 1: initial bootstrap projects Readable V1.
        assertTrue(engine.round(status))
        assertEquals("Readable V1", db.v3Rows("SELECT name,deleted FROM note_folders WHERE folderId='f-protected'").single().getString("name"))

        // Round 2: cursor expires -> re-bootstrap gets V2 encrypted with unavailable key2.
        // V2 is quarantined, and local Readable V1 MUST NOT be pruned/deleted!
        phase = 2
        assertTrue(engine.round(status))
        val row = db.v3Rows("SELECT name,deleted FROM note_folders WHERE folderId='f-protected'").single()
        assertEquals("Readable V1", row.getString("name"))
        assertEquals(0L, row.getLong("deleted"))
        assertEquals(listOf("f-protected"), store.pullQuarantined().map { it.key.id })
    }

    // --- R2 Fable N-P1-5: Sequence rollback preserves post-backup local data for re-upload ---

    @Test fun r2_p15_sequenceRollbackPreservesPostBackupLocalDataAndMarksForReupload() = runBlocking {
        val codec = SyncV3OpCodec(keys(1L to rootKey1))
        val store = SyncV3RoomStore(room, "acct", keys(1L to rootKey1), "phone", {})

        val oldFolder = sealEnvelope(
            codec, "folder", "f-old", "1", "1735689600000-0000-watch",
            JSONObject().put("folderId", "f-old").put("name", "Before Backup").put("sortOrder", 1).put("deleted", false)
        )
        val newFolder = sealEnvelope(
            codec, "folder", "f-post-backup", "2", "1735689610000-0000-phone",
            JSONObject().put("folderId", "f-post-backup").put("name", "Created Today").put("sortOrder", 2).put("deleted", false)
        )

        var rolledBack = false
        val reuploaded = mutableListOf<Pair<String, String>>()
        val client = http { req ->
            when (req.path) {
                "bootstrap" -> {
                    val entities = if (!rolledBack) listOf(oldFolder, newFolder) else listOf(oldFolder)
                    val seq = if (!rolledBack) "50" else "10"
                    200 to JSONObject().put("libraryId", library).put("snapshotSeq", seq)
                        .put("hasMore", false).put("entities", JSONArray(entities))
                }
                "updates" -> {
                    val after = req.url.queryParameter("after")!!
                    if (rolledBack && after == "50") {
                        200 to JSONObject().put("libraryId", library).put("nextAfter", "50")
                            .put("headSeq", "10").put("hasMore", false).put("ops", JSONArray())
                    } else {
                        200 to JSONObject().put("libraryId", library).put("nextAfter", after)
                            .put("headSeq", after).put("hasMore", false).put("ops", JSONArray())
                    }
                }
                "ops" -> {
                    val ops = req.json().getJSONArray("ops").objects()
                    ops.forEach { reuploaded.add(it.getString("entityId") to it.getString("expectedVersion")) }
                    200 to JSONObject().put("results", JSONArray(ops.map {
                        JSONObject().put("opId", it.getString("opId")).put("status", "applied").put("newVersion", "11")
                    }))
                }
                else -> error(req.path)
            }
        }
        val engine = SyncV3Engine(client, codec, store)
        val status = JSONObject().put("libraryId", library).put("activeKeyVersion", 1).put("writable", true)

        assertTrue(engine.round(status))
        assertEquals("50", store.cursor()?.after)
        assertEquals(setOf("f-old", "f-post-backup"), db.v3Rows("SELECT folderId FROM note_folders WHERE deleted=0").map { it.getString("folderId") }.toSet())

        // Server restores backup to seq 10 (missing f-post-backup).
        rolledBack = true
        assertTrue(engine.round(status))
        assertEquals("10", store.cursor()?.after)
        // f-post-backup MUST remain alive locally and be re-uploaded with expectedVersion="0"!
        assertEquals(setOf("f-old", "f-post-backup"), db.v3Rows("SELECT folderId FROM note_folders WHERE deleted=0").map { it.getString("folderId") }.toSet())
        assertEquals(listOf("f-post-backup" to "0"), reuploaded)
    }

    // --- R2 Astra P1-9: Quarantine recovery atomicity via persistent needsBootstrap ---

    @Test fun r2_p19_quarantineRecoveryPersistsNeedsBootstrapUntilCommit() = runBlocking {
        var availableKeys = mapOf(1L to rootKey1)
        val dynamicKeys = SyncV3Keys(account) { availableKeys[it] }
        val codec2 = SyncV3OpCodec(keys(2L to rootKey2))
        val k2Folder = sealEnvelope(
            codec2, "folder", "f-k2", "1", "1735689600000-0000-watch",
            JSONObject().put("folderId", "f-k2").put("name", "Recovered").put("sortOrder", 1).put("deleted", false),
            keyVersion = 2L
        )

        var failBootstrap = false
        val client = http { req ->
            when (req.path) {
                "bootstrap" -> {
                    if (failBootstrap) throw IOException("network drop mid-recovery")
                    200 to JSONObject().put("libraryId", library).put("snapshotSeq", "5")
                        .put("hasMore", false).put("entities", JSONArray(listOf(k2Folder)))
                }
                "updates" -> 200 to JSONObject().put("libraryId", library).put("nextAfter", req.url.queryParameter("after")!!)
                    .put("hasMore", false).put("ops", JSONArray())
                else -> error(req.path)
            }
        }
        val store1 = SyncV3RoomStore(room, "acct", dynamicKeys, "phone", {})
        val status1 = JSONObject().put("libraryId", library).put("activeKeyVersion", 1).put("writable", false)
        assertTrue(SyncV3Engine(client, SyncV3OpCodec(dynamicKeys), store1).round(status1))
        assertEquals(listOf("f-k2"), store1.pullQuarantined().map { it.key.id })

        // Key 2 arrives, but bootstrap fails mid-flight!
        availableKeys = mapOf(1L to rootKey1, 2L to rootKey2)
        failBootstrap = true
        val status2 = JSONObject().put("libraryId", library).put("activeKeyVersion", 2).put("writable", false)
        assertThrows(IOException::class.java) {
            runBlocking { SyncV3Engine(client, SyncV3OpCodec(dynamicKeys), store1).round(status2) }
        }
        // After crash/restart: quarantine row is STILL intact AND needsBootstrap is persisted!
        val store2 = SyncV3RoomStore(room, "acct", dynamicKeys, "phone", {})
        assertTrue(store2.needsBootstrap())
        assertEquals(listOf("f-k2"), store2.pullQuarantined().map { it.key.id })

        // Next round succeeds: re-bootstraps, applies f-k2, clears needsBootstrap and quarantine!
        failBootstrap = false
        assertTrue(SyncV3Engine(client, SyncV3OpCodec(dynamicKeys), store2).round(status2))
        assertFalse(store2.needsBootstrap())
        assertTrue(store2.pullQuarantined().isEmpty())
        assertEquals(listOf("f-k2"), db.v3Rows("SELECT folderId FROM note_folders WHERE deleted=0").map { it.getString("folderId") })
    }

    // --- R2 Astra P0-7 / Fable N-P1-1, N-P1-2, N-P1-3: 4-digit hex HLC, future fallback, fixed pending HLC & 422 retry ---

    @Test fun r2_p07_hlcHexCounterOverflowFutureFallbackAndFixedPendingHlc() {
        var now = 1_764_796_800_000L
        val clock = SyncV3HlcClock("phone", nowMillis = { now })

        // 0009 -> 000a
        assertTrue(clock.observeRemote("1764796800000-0009-z"))
        assertEquals("1764796800000-000a-phone", clock.next())

        // 000f -> 0010 (Astra P0-7 exact counterexample)
        assertTrue(clock.observeRemote("1764796800000-000f-z"))
        assertEquals("1764796800000-0010-phone", clock.next())

        // ffff -> (ms + 1)-0000
        assertTrue(clock.observeRemote("1764796800000-ffff-z"))
        assertEquals("1764796800001-0000-phone", clock.next())

        // Persisted future HLC (> correctedNow + 24h) falls back to correctedNow with counter 0000
        val threeDaysFuture = SyncV3HlcClock.format(now + 3L * 24L * 3600L * 1000L, 0x0042, "phone")
        val stuckClock = SyncV3HlcClock("phone", initialLastHlc = threeDaysFuture, nowMillis = { now })
        assertEquals("1764796800000-0000-phone", stuckClock.next())

        // pending() must keep fixed HLC across rounds while localToken is unchanged
        val store = SyncV3RoomStore(room, "acct", keys(1L to rootKey1), "phone", {}, nowMillis = { now })
        store.adopt(library, "1", emptyList(), union = false)
        writer.upsert("note_folders", listOf("folderId"), JSONObject().put("folderId", "f-hlc").put("name", "Fixed").put("updatedAt", now))
        val firstPending = store.pending().single()
        now += 60_000L
        val secondPending = store.pending().single()
        assertEquals(firstPending.entity.hlc, secondPending.entity.hlc)
        assertEquals(syncV3ConflictId(firstPending), syncV3ConflictId(secondPending))
    }

    @Test fun r2_p13_clockSkew422CalibratesAndRetriesNeverShelved() = runBlocking {
        var now = 1_764_796_800_000L + 3L * 24L * 3600L * 1000L // device clock +3 days fast
        val serverNow = 1_764_796_800_000L
        val k = keys(1L to rootKey1)
        val codec = SyncV3OpCodec(k)
        val store = SyncV3RoomStore(room, "acct", k, "phone", {}, nowMillis = { now })
        store.adopt(library, "1", emptyList(), union = false)
        writer.upsert("note_folders", listOf("folderId"), JSONObject().put("folderId", "f-skew").put("name", "Skewed").put("updatedAt", now))

        var attempts = 0
        val client = http { req ->
            when (req.path) {
                "updates" -> 200 to JSONObject().put("libraryId", library).put("nextAfter", "1").put("hasMore", false).put("ops", JSONArray())
                "ops" -> {
                    attempts++
                    val ops = req.json().getJSONArray("ops").objects()
                    if (attempts == 1) {
                        422 to JSONObject().put("error", JSONObject().put("code", "clock_skew_exceeded")
                            .put("details", JSONObject().put("serverTimeMs", serverNow)))
                    } else {
                        200 to JSONObject().put("results", JSONArray(ops.map {
                            JSONObject().put("opId", it.getString("opId")).put("status", "applied").put("newVersion", "2")
                        }))
                    }
                }
                else -> error(req.path)
            }
        }
        val status = JSONObject().put("libraryId", library).put("activeKeyVersion", 1).put("writable", true)
        val err = assertThrows(SyncV3HttpError::class.java) {
            runBlocking { SyncV3Engine(client, codec, store).round(status) }
        }
        assertEquals("clock_skew_exceeded", err.code)
        assertTrue("clock_skew_exceeded must NEVER be shelved", store.shelvedPublishKeys().isEmpty())
        assertEquals(serverNow - now, store.hlcClock.serverClockOffsetMs)

        // Second round succeeds with calibrated HLC!
        assertTrue(SyncV3Engine(client, codec, store).round(status))
        assertTrue(store.pending().isEmpty())
    }

    // --- R2 Fable N-P1-4 / Astra P1-10, P1-11: 402 not poison pill, backoff + appVersion clear, 507 allows meta tombstones ---

    @Test fun r2_p14_p110_402NeverShelvedAndShelveBacksOffAndClearsOnAppVersionChange() = runBlocking {
        var now = 1_764_796_800_000L
        val k = keys(1L to rootKey1)
        val codec = SyncV3OpCodec(k)
        val storeV1 = SyncV3RoomStore(room, "acct", k, "phone", {}, nowMillis = { now }, appVersion = "1.0.0")
        storeV1.adopt(library, "1", emptyList(), union = false)
        writer.upsert("note_folders", listOf("folderId"), JSONObject().put("folderId", "f-402").put("name", "Paid").put("updatedAt", now))

        val client402 = http { req ->
            when (req.path) {
                "updates" -> 200 to JSONObject().put("libraryId", library).put("nextAfter", "1").put("hasMore", false).put("ops", JSONArray())
                "ops" -> 402 to JSONObject().put("error", JSONObject().put("code", "membership_required"))
                else -> error(req.path)
            }
        }
        val status = JSONObject().put("libraryId", library).put("activeKeyVersion", 1).put("writable", true)
        val err402 = assertThrows(SyncV3HttpError::class.java) {
            runBlocking { SyncV3Engine(client402, codec, storeV1).round(status) }
        }
        assertEquals(402, err402.status)
        assertTrue("402 membership_required must NOT be shelved", storeV1.shelvedPublishKeys().isEmpty())
        assertEquals(1, storeV1.pending().size)

        // Shelve a deterministic poison pill -> skipped during backoff, retried after backoff, cleared on appVersion change
        val intent = storeV1.pending().single()
        storeV1.shelvePublish(intent, "payload_too_large", 1L)
        assertTrue(storeV1.pending().isEmpty())
        now += SyncV3RoomStore.BASE_SHELVE_BACKOFF_MS + 1L
        assertEquals(1, storeV1.pending().size)

        // Shelve again (attempt 2 -> 2x backoff)
        storeV1.shelvePublish(intent, "payload_too_large", 1L)
        assertTrue(storeV1.pending().isEmpty())

        // App upgrade to 1.0.1 clears shelved publish quarantine immediately
        val storeV2 = SyncV3RoomStore(room, "acct", k, "phone", {}, nowMillis = { now }, appVersion = "1.0.1")
        assertTrue(storeV2.shelvedPublishKeys().isEmpty())
        assertEquals(1, storeV2.pending().size)
    }

    @Test fun r2_p111_quota507AllowsMetaTombstonesAndStatePlane() = runBlocking {
        val codec = SyncV3OpCodec(keys(1L to rootKey1))
        val hlc = "1735689600000-0000-phone"
        val uploadedIds = mutableListOf<String>()
        val pending = listOf(
            SyncV3Intent(SyncV3Entity(SyncV3EntityKey("folder", "f-create"), "0", hlc, JSONObject().put("folderId", "f-create").put("deleted", false), deleted = false), "0", localToken = "t1"),
            SyncV3Intent(SyncV3Entity(SyncV3EntityKey("folder", "f-delete"), "1", hlc, JSONObject().put("folderId", "f-delete").put("deleted", true), deleted = true), "1", localToken = "t2"),
            SyncV3Intent(SyncV3Entity(SyncV3EntityKey("bookmark", "bm-state"), "0", hlc, JSONObject().put("bookmarkId", "bm-state").put("deleted", false), deleted = false), "0", localToken = "t3")
        )
        val store = MemoryStore(pending, mutableMapOf())
        val client = http { req ->
            when (req.path) {
                "updates" -> 200 to JSONObject().put("libraryId", library).put("nextAfter", "1").put("hasMore", false).put("ops", JSONArray())
                "ops" -> {
                    val ops = req.json().getJSONArray("ops").objects()
                    if (ops.any { it.getString("entityType") == "folder" && !it.getBoolean("deleted") }) {
                        507 to JSONObject().put("error", JSONObject().put("code", "quota_exceeded"))
                    } else {
                        uploadedIds.addAll(ops.map { it.getString("entityId") })
                        200 to JSONObject().put("results", JSONArray(ops.map {
                            JSONObject().put("opId", it.getString("opId")).put("status", "applied").put("newVersion", "2")
                        }))
                    }
                }
                else -> error(req.path)
            }
        }
        val status = JSONObject().put("libraryId", library).put("activeKeyVersion", 1).put("writable", true)
        val engine = SyncV3Engine(client, codec, store)
        assertTrue(engine.round(status))
        assertEquals(SyncV3PendingReason.QUOTA, engine.pendingReason)
        assertEquals(listOf("f-delete", "bm-state"), uploadedIds)
    }

    @Test fun blockedBodiesReportDirectionAndCountsWithoutPayloadOrIdentifiers() = runBlocking {
        val diagnostics = mutableListOf<String>()
        val memory = MemoryStore(emptyList(), mutableMapOf())
        val store = object : SyncV3Store by memory {
            override fun shelvedPublishKeys() = mapOf(
                SyncV3EntityKey("book", "private-key") to "client_blob_unavailable",
                SyncV3EntityKey("book", "private-other") to "client_blob_unavailable",
                SyncV3EntityKey("note", "private-note") to "client_state_limit")
            override fun pullQuarantined() = listOf(SyncV3Store.QuarantineRecord(
                SyncV3EntityKey("untrusted", "private-id"), "1", "client_blob_unavailable", 1, 22))
        }
        val client = http { request ->
            check(request.path == "updates")
            200 to JSONObject().put("libraryId", library).put("nextAfter", "1")
                .put("hasMore", false).put("ops", JSONArray())
        }
        val engine = SyncV3Engine(client, SyncV3OpCodec(keys(1L to rootKey1)), store, diagnostic = diagnostics::add)
        assertTrue(engine.round(JSONObject().put("libraryId", library).put("activeKeyVersion", 1).put("writable", false)))
        assertEquals(SyncV3PendingReason.MISSING_BODY, engine.pendingReason)
        assertEquals(listOf("sync_v3_body_blocked:pull:unknown:1", "sync_v3_body_blocked:publish:book:2"), diagnostics)
    }

    @Test fun missingContentAndAnEditDuringAcknowledgementRemainPendingUntilRecovered() = runBlocking {
        val codec = SyncV3OpCodec(keys(1L to rootKey1))
        val status = JSONObject().put("libraryId", library).put("activeKeyVersion", 1).put("writable", true)
        val sent = mutableListOf<String>()
        fun intent(type: String, id: String) = SyncV3Intent(
            SyncV3Entity(SyncV3EntityKey(type, id), "0", "1735689600000-0000-phone", JSONObject().put("id", id)),
            "0", localToken = id
        )
        val rows = listOf(intent("book", "b"), intent("book_progress", "b"), intent("folder", "f"))
        val store = MemoryStore(rows, mutableMapOf())
        var available = false
        val client = http { request ->
            when (request.path) {
                "updates" -> 200 to JSONObject().put("libraryId", library).put("nextAfter", "1")
                    .put("hasMore", false).put("ops", JSONArray())
                "ops" -> {
                    val ops = request.json().getJSONArray("ops").objects()
                    sent.addAll(ops.map { it.getString("entityType") })
                    if (sent.size == 2) store.queue(intent("folder", "concurrent"))
                    200 to JSONObject().put("results", JSONArray(ops.map {
                        JSONObject().put("opId", it.getString("opId")).put("status", "applied").put("newVersion", "1")
                    }))
                }
                else -> error(request.path)
            }
        }
        val engine = SyncV3Engine(client, codec, store, prepareOutgoing = { _, _, row ->
            if (!available && row.entity.key.type == "book") throw SyncV3MissingLocalBody()
            row
        })
        assertTrue(engine.round(status))
        assertEquals(SyncV3PendingReason.MISSING_BODY, engine.pendingReason)
        assertEquals(listOf("folder"), sent)
        available = true
        assertTrue(engine.round(status))
        assertEquals(SyncV3PendingReason.LOCAL_EDITS, engine.pendingReason)
        assertEquals(listOf("folder", "book", "book_progress"), sent)
        repeat(2) {
            assertTrue(engine.round(status))
            assertNull(engine.pendingReason)
        }
        assertEquals(listOf("folder", "book", "book_progress", "folder"), sent)
    }

    // --- R2 Astra P1-15 / P0-6 / P0-3 / P2-a: Strict boolean deleted, bookmark tombstone trimming, readRanges associativity ---

    @Test fun r2_p115_decodeEnforcesStrictBooleanDeletedField() {
        val codec = SyncV3OpCodec(keys(1L to rootKey1))
        val store = MemoryStore(emptyList(), mutableMapOf())
        val engine = SyncV3Engine(http { error("unused") }, codec, store)

        for (badValue in listOf("true", 1, JSONObject.NULL)) {
            val env = sealEnvelope(
                codec, "folder", "f-bad", "1", "1735689600000-0000-watch",
                JSONObject().put("folderId", "f-bad").put("deleted", badValue),
                deleted = (badValue == "true" || badValue == 1)
            )
            val err = assertThrows(SyncV3Error::class.java) { engine.decode(env) }
            assertEquals("client_envelope_deleted_mismatch", err.code)
        }
    }

    @Test fun r2_p2a_p03_compactTombstoneTrimsLongBookmarkAndReadRangesPreservesExplicitStamps() {
        val hlc = "1764796800000-000a-" + "d".repeat(64)
        val hugeBookmark = JSONObject()
            .put("bookmarkId", "b".repeat(64))
            .put("channelId", "c".repeat(64))
            .put("itemId", "i".repeat(64))
            .put("articleId", "a".repeat(64))
            .put("deleted", true)
            .put("deletedAtMs", 123L)
        val compacted = compactTombstone("bookmark", hugeBookmark, hlc)
        assertEquals(1764796800000L, compacted.getLong("deletedAtMs"))
        assertTrue("size=${jsonBytes(compacted).size}", jsonBytes(compacted).size <= 496)
        assertFalse("channelId should be trimmed first", compacted.has("channelId"))

        // Astra P0-3 exact associativity vector: (A+B)+C == A+(B+C)
        fun bp(ranges: List<IntRange>, maxHlc: String, stamps: JSONObject = JSONObject()) = JSONObject()
            .put("bookId", "book-p03")
            .put("readMaxOrdinal", 0)
            .put("readMaxHlc", maxHlc)
            .put("currentOrdinal", 0)
            .put("cursorHlc", maxHlc)
            .put("currentOffsetBytes", 0)
            .put("currentProgressMicros", 0)
            .put("extraRead", JSONArray())
            .put("unreadExceptions", JSONArray())
            .put("starredOrdinals", JSONArray())
            .put("deletedOrdinals", JSONArray())
            .put("readRanges", SyncV3Merge.rangesToJson(ranges))
            .put("ordinalStamps", stamps)

        val a = bp(
            listOf(7..7), "1764796800001-0000-a",
            JSONObject().put("7", JSONObject().put("read", JSONObject().put("hlc", "1764796800003-0000-a").put("v", 1)))
        )
        val b = bp(emptyList(), "1764796800003-0000-b")
        val c = bp(
            emptyList(), "1764796800001-0000-c",
            JSONObject().put("7", JSONObject().put("read", JSONObject().put("hlc", "1764796800002-0000-c").put("v", 0)))
        )
        val ab_c = SyncV3Merge.bookProgress(SyncV3Merge.bookProgress(a, b), c)
        val a_bc = SyncV3Merge.bookProgress(a, SyncV3Merge.bookProgress(b, c))
        assertEquals(SyncV2Codec.canonical(ab_c), SyncV2Codec.canonical(a_bc))
        assertEquals(listOf(7..7), SyncV3Merge.parseReadRanges(ab_c.getJSONArray("readRanges")))
        assertEquals(0, ab_c.getInt("readMaxOrdinal"))
    }

    // --- R2 Astra P1-14: report-corrupt triggered on full-blob SHA-256 mismatch and rate-limited ---

    @Test fun r2_p114_reportCorruptBlobTriggeredOnRepeatedSha256MismatchAndRateLimited() = runBlocking {
        var now = 1_764_796_800_000L
        val good = ByteArray(100) { 7 }
        val cid = v3Cid(good)
        val bad = good.copyOf().also { it[0] = 8 }
        var reportCount = 0
        var getCount = 0
        val client = SyncV3Http("https://example.invalid", "phone", nowMillis = { now }) { builder ->
            val req = builder.build()
            val path = req.url.encodedPath.removePrefix("/functions/v1/sync/v3/")
            when {
                path == "blobs/$cid" && req.method == "HEAD" ->
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("ok")
                        .header("Content-Length", bad.size.toString())
                        .body(ByteArray(0).toResponseBody()).build()
                path == "blobs/$cid" && req.method == "GET" -> {
                    getCount++
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("ok")
                        .header("ETag", "\"$cid\"")
                        .header("Content-Length", bad.size.toString())
                        .body(bad.toResponseBody()).build()
                }
                path == "blobs/$cid/report-corrupt" && req.method == "POST" -> {
                    reportCount++
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("ok")
                        .body(JSONObject().put("cid", cid).put("status", "reverted").toString().toResponseBody()).build()
                }
                else -> error("${req.method} $path")
            }
        }

        // First read retries once bypassing cache, then reports corrupt and throws client_chunk_corrupt.
        val err1 = assertThrows(SyncV3Error::class.java) { runBlocking { client.readBlob(library, cid) } }
        assertEquals("client_chunk_corrupt", err1.code)
        assertEquals(2, getCount)
        assertEquals(1, reportCount)

        // Immediate second failure is rate-limited (still 1 report-corrupt call).
        assertThrows(SyncV3Error::class.java) { runBlocking { client.readBlob(library, cid) } }
        assertEquals(1, reportCount)

        // After cooldown expires, report-corrupt can fire again.
        now += V3_REPORT_CORRUPT_COOLDOWN_MS + 1L
        assertThrows(SyncV3Error::class.java) { runBlocking { client.readBlob(library, cid) } }
        assertEquals(2, reportCount)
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
        private val remaining = pendingIntents.toMutableList()
        fun queue(intent: SyncV3Intent) { remaining.add(intent) }
        override fun pending() = remaining.toList()
        override fun dropMissingLocalBody(intent: SyncV3Intent) {}
        override fun acknowledge(original: SyncV3Intent, uploaded: SyncV3Entity) { remaining.remove(original) }
        override fun saveConflictCopy(intent: SyncV3Intent) {}
        override fun blob(cid: String): ByteArray? = null
        override fun itemTimes(channelId: String) = emptyMap<String, Long>()
        override fun shelvePublish(intent: SyncV3Intent, reason: String, keyVersion: Long) {
            shelved[intent.entity.key] = reason
        }
    }
}

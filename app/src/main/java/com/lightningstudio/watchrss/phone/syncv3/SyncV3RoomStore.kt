package com.lightningstudio.watchrss.phone.syncv3

import android.database.Cursor
import com.lightningstudio.watchrss.phone.connection.bluetooth.NoteAssetSyncPayload
import com.lightningstudio.watchrss.phone.syncv2.SyncV2BodyRepository
import com.lightningstudio.watchrss.phone.syncv2.SyncV2NoteAssetNames
import com.lightningstudio.watchrss.phone.data.book.BookPackageFiles
import androidx.sqlite.db.SupportSQLiteDatabase
import com.lightningstudio.watchrss.phone.data.db.PhoneCompanionDatabase
import com.lightningstudio.watchrss.phone.syncv2.SyncV2Codec
import com.lightningstudio.watchrss.phone.syncv2.SyncV2PhoneProduct
import kotlinx.coroutines.CancellationException
import org.json.JSONException
import org.json.JSONObject

/** Account-scoped wire state and the existing Room business tables share a write transaction. */
internal class SyncV3RoomStore(
    private val room: PhoneCompanionDatabase,
    private val scope: String,
    keys: SyncV3Keys,
    private val device: String,
    private val check: () -> Unit,
    private val diagnostic: (String) -> Unit = {},
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val appVersion: String = "",
    private val readBlob: (String) -> ByteArray? = { null }
) : SyncV3Store {
    private val db get() = room.openHelper.writableDatabase
    private val model = SyncV3RoomModel(room, keys, device)
    private val markdown = mutableMapOf<String, String>()
    private val assets = mutableMapOf<String, SyncV3RoomModel.DownloadedAsset>()
    internal val hlcClock: SyncV3HlcClock

    init {
        var initialLastHlc = ""
        var initialOffset = 0L
        transaction {
            db.execSQL("""CREATE TABLE IF NOT EXISTS syncv3_rebase (
                scope TEXT NOT NULL, type TEXT NOT NULL, id TEXT NOT NULL, droppedToken TEXT,
                PRIMARY KEY(scope,type,id))""")
            db.execSQL("CREATE TABLE IF NOT EXISTS syncv3_cursor (scope TEXT PRIMARY KEY, library TEXT NOT NULL, seq TEXT NOT NULL)")
            db.execSQL("""CREATE TABLE IF NOT EXISTS syncv3_entity (
                scope TEXT NOT NULL, type TEXT NOT NULL, id TEXT NOT NULL, revision TEXT NOT NULL,
                hlc TEXT NOT NULL, payload TEXT NOT NULL, deleted INTEGER NOT NULL,
                baseline TEXT, conflict INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(scope,type,id))""")
            db.execSQL("""CREATE TABLE IF NOT EXISTS sync3_quarantine (
                scope TEXT NOT NULL, entityType TEXT NOT NULL, entityId TEXT NOT NULL, revision TEXT NOT NULL,
                reason TEXT NOT NULL, keyVersion INTEGER NOT NULL DEFAULT 0, updatedAt INTEGER NOT NULL,
                PRIMARY KEY(scope,entityType,entityId))""")
            db.execSQL("""CREATE TABLE IF NOT EXISTS sync3_publish_quarantine (
                scope TEXT NOT NULL, entityType TEXT NOT NULL, entityId TEXT NOT NULL, localToken TEXT NOT NULL,
                reason TEXT NOT NULL, keyVersion INTEGER NOT NULL DEFAULT 0, updatedAt INTEGER NOT NULL,
                attempts INTEGER NOT NULL DEFAULT 1, nextRetryAt INTEGER NOT NULL DEFAULT 0,
                appVersion TEXT NOT NULL DEFAULT '',
                PRIMARY KEY(scope,entityType,entityId))""")
            ensureColumn("sync3_publish_quarantine", "attempts", "INTEGER NOT NULL DEFAULT 1")
            ensureColumn("sync3_publish_quarantine", "nextRetryAt", "INTEGER NOT NULL DEFAULT 0")
            ensureColumn("sync3_publish_quarantine", "appVersion", "TEXT NOT NULL DEFAULT ''")
            db.execSQL("""CREATE TABLE IF NOT EXISTS syncv3_meta (
                scope TEXT PRIMARY KEY, lastHlc TEXT NOT NULL DEFAULT '',
                serverClockOffsetMs INTEGER NOT NULL DEFAULT 0, keyRingVersion INTEGER NOT NULL DEFAULT 0,
                needsBootstrap INTEGER NOT NULL DEFAULT 0)""")
            ensureColumn("syncv3_meta", "needsBootstrap", "INTEGER NOT NULL DEFAULT 0")
            // Existing cursors predate epochs and know the original seven types. Keep this default fixed.
            ensureColumn("syncv3_meta", "schemaEpoch", "INTEGER NOT NULL DEFAULT 1")
            db.execSQL("""CREATE TABLE IF NOT EXISTS syncv3_pending_body (
                scope TEXT NOT NULL, noteId TEXT NOT NULL, contentSha256 TEXT NOT NULL,
                PRIMARY KEY(scope,noteId))""")
            db.execSQL("""CREATE TABLE IF NOT EXISTS syncv3_asset_scan (
                scope TEXT NOT NULL, noteId TEXT NOT NULL, revision TEXT NOT NULL,
                PRIMARY KEY(scope,noteId))""")
            ensureColumn("syncv3_meta", "legacyAssetsQueued", "INTEGER NOT NULL DEFAULT 0")
            db.execSQL("INSERT OR IGNORE INTO syncv3_meta(scope) VALUES(?)", arrayOf(scope))
            if (db.query("SELECT legacyAssetsQueued FROM syncv3_meta WHERE scope=?", arrayOf(scope)).use {
                    it.moveToFirst() && it.getInt(0) == 0
                }) {
                // Old readers advanced their cursor even when only a V2 attachment locator existed.
                val rows = db.v3Rows("""SELECT id,payload FROM syncv3_entity WHERE scope=? AND type='note'
                    AND deleted=0 AND instr(payload,'legacyCarrierId')>0""", scope)
                for (row in rows) {
                    val payload = JSONObject(row.getString("payload"))
                    if (payload.optJSONArray("attachments")?.objects().orEmpty().any {
                            it.isNull("manifestCid") && !it.isNull("legacyCarrierId")
                        }) {
                        db.execSQL("INSERT OR IGNORE INTO syncv3_pending_body VALUES(?,?,?)",
                            arrayOf(scope, row.getString("id"), payload.getString("contentSha256")))
                    }
                }
                db.execSQL("UPDATE syncv3_meta SET legacyAssetsQueued=1 WHERE scope=?", arrayOf(scope))
            }
            db.execSQL("""CREATE TABLE IF NOT EXISTS syncv3_note_commit (
                scope TEXT NOT NULL, library TEXT NOT NULL, noteId TEXT NOT NULL, opId TEXT NOT NULL,
                baseVersion TEXT NOT NULL, contentHash TEXT NOT NULL, localToken TEXT NOT NULL,
                PRIMARY KEY(scope,library,noteId,opId))""")
            db.execSQL("""CREATE TABLE IF NOT EXISTS syncv3_pending_hlc (
                scope TEXT NOT NULL, type TEXT NOT NULL, id TEXT NOT NULL,
                localToken TEXT NOT NULL, hlc TEXT NOT NULL,
                PRIMARY KEY(scope,type,id))""")
            if (appVersion.isNotEmpty()) {
                db.execSQL(
                    "DELETE FROM sync3_publish_quarantine WHERE scope=? AND appVersion!=?",
                    arrayOf(scope, appVersion)
                )
            }
            db.query(
                "SELECT lastHlc,serverClockOffsetMs FROM syncv3_meta WHERE scope=?",
                arrayOf(scope)
            ).use { rows ->
                if (rows.moveToFirst()) {
                    initialLastHlc = rows.getString(0)
                    initialOffset = rows.getLong(1)
                }
            }
        }
        hlcClock = SyncV3HlcClock(
            device = device,
            initialLastHlc = initialLastHlc,
            initialServerClockOffsetMs = initialOffset,
            nowMillis = nowMillis
        ) { lastHlc, offsetMs ->
            persistHlcMeta(lastHlc, offsetMs)
        }
    }

    private fun ensureColumn(table: String, column: String, definition: String) {
        val exists = db.query("PRAGMA table_info($table)").use { rows ->
            var found = false
            while (rows.moveToNext()) {
                if (rows.getString(1) == column) {
                    found = true
                    break
                }
            }
            found
        }
        if (!exists) {
            db.execSQL("ALTER TABLE $table ADD COLUMN $column $definition")
        }
    }

    private fun persistHlcMeta(lastHlc: String, offsetMs: Long) {
        db.execSQL(
            """INSERT INTO syncv3_meta(scope,lastHlc,serverClockOffsetMs,keyRingVersion,needsBootstrap) VALUES(?,?,?,0,0)
               ON CONFLICT(scope) DO UPDATE SET lastHlc=excluded.lastHlc, serverClockOffsetMs=excluded.serverClockOffsetMs""",
            arrayOf<Any>(scope, lastHlc, offsetMs)
        )
    }

    private fun <T> transaction(work: () -> T): T {
        check()
        // Use Room's transaction boundary so observers receive business-row invalidations.
        return room.runInTransaction(java.util.concurrent.Callable {
            check()
            work().also { check() }
        })
    }

    override fun cursor(): SyncV3Store.Cursor? = adoptionRecord()?.takeIf { it.after.isNotEmpty() }

    override fun observedLibrary(): String? = adoptionRecord()?.library

    private fun adoptionRecord(): SyncV3Store.Cursor? {
        check()
        return db.query("SELECT library,seq FROM syncv3_cursor WHERE scope=?", arrayOf(scope)).use {
            if (it.moveToFirst()) SyncV3Store.Cursor(it.getString(0), it.getString(1)) else null
        }
    }

    private data class Saved(val entity: SyncV3Entity, val baseline: String?, val conflict: Boolean)
    private fun saved(): Map<SyncV3EntityKey, Saved> = db.query(
        "SELECT type,id,revision,hlc,payload,deleted,baseline,conflict FROM syncv3_entity WHERE scope=?", arrayOf(scope)
    ).use { rows ->
        buildMap {
            while (rows.moveToNext()) {
                val key = SyncV3EntityKey(rows.getString(0), rows.getString(1))
                put(key, Saved(SyncV3Entity(key, rows.getString(2), rows.getString(3), JSONObject(rows.getString(4)),
                    rows.getInt(5) != 0), rows.getString(6), rows.getInt(7) != 0))
            }
        }
    }

    private fun savedOne(key: SyncV3EntityKey): Saved? = db.query(
        "SELECT revision,hlc,payload,deleted,baseline,conflict FROM syncv3_entity WHERE scope=? AND type=? AND id=?",
        arrayOf(scope, key.type, key.id)
    ).use { rows ->
        if (!rows.moveToFirst()) return null
        Saved(
            SyncV3Entity(key, rows.getString(0), rows.getString(1), JSONObject(rows.getString(2)), rows.getInt(3) != 0),
            rows.getString(4),
            rows.getInt(5) != 0
        )
    }

    private fun savedContext(entity: SyncV3Entity): Pair<Saved?, Map<SyncV3EntityKey, SyncV3Entity>> {
        val own = savedOne(entity.key)
        val map = linkedMapOf<SyncV3EntityKey, SyncV3Entity>()
        if (own != null) map[entity.key] = own.entity
        when (entity.key.type) {
            "book" -> if (!entity.deleted) {
                savedOne(SyncV3EntityKey("book_progress", entity.key.id))?.let { map[it.entity.key] = it.entity }
            }
            "book_progress" -> {
                savedOne(SyncV3EntityKey("book", entity.key.id))?.let { map[it.entity.key] = it.entity }
            }
            "channel" -> if (!entity.deleted) {
                savedOne(SyncV3EntityKey("channel_cursor", entity.key.id))?.let { map[it.entity.key] = it.entity }
            }
            "channel_cursor" -> {
                savedOne(SyncV3EntityKey("channel", entity.key.id))?.let { map[it.entity.key] = it.entity }
            }
            "bookmark" -> {
                val channelId = entity.payload.stringOrNull("channelId") ?: own?.entity?.payload?.stringOrNull("channelId")
                if (channelId != null) {
                    savedOne(SyncV3EntityKey("channel", channelId))?.let { map[it.entity.key] = it.entity }
                }
            }
            "note" -> {
                val folderId = entity.payload.stringOrNull("folderId") ?: own?.entity?.payload?.stringOrNull("folderId")
                if (folderId != null) {
                    savedOne(SyncV3EntityKey("folder", folderId))?.let { map[it.entity.key] = it.entity }
                }
            }
        }
        return own to map
    }

    private fun savedForPage(entities: List<SyncV3Entity>): Map<SyncV3EntityKey, Saved> {
        val result = linkedMapOf<SyncV3EntityKey, Saved>()
        fun load(key: SyncV3EntityKey): Saved? =
            if (key in result) result[key] else savedOne(key)?.also { result[key] = it }

        val deletedFolderIds = linkedSetOf<String>()
        for (entity in entities) {
            val own = load(entity.key)
            when (entity.key.type) {
                "book" -> load(SyncV3EntityKey("book_progress", entity.key.id))
                "book_progress" -> load(SyncV3EntityKey("book", entity.key.id))
                "channel" -> load(SyncV3EntityKey("channel_cursor", entity.key.id))
                "channel_cursor" -> load(SyncV3EntityKey("channel", entity.key.id))
                "bookmark" -> {
                    entity.payload.stringOrNull("channelId")?.let { load(SyncV3EntityKey("channel", it)) }
                    own?.entity?.payload?.stringOrNull("channelId")?.let { load(SyncV3EntityKey("channel", it)) }
                }
                "note" -> {
                    entity.payload.stringOrNull("folderId")?.let { load(SyncV3EntityKey("folder", it)) }
                    own?.entity?.payload?.stringOrNull("folderId")?.let { load(SyncV3EntityKey("folder", it)) }
                }
                "folder" -> if (entity.deleted) {
                    deletedFolderIds.add(entity.key.id)
                }
            }
        }
        if (deletedFolderIds.isNotEmpty()) {
            db.query(
                "SELECT id,revision,hlc,payload,deleted,baseline,conflict FROM syncv3_entity WHERE scope=? AND type='note' AND deleted=0",
                arrayOf(scope)
            ).use { rows ->
                while (rows.moveToNext()) {
                    val payload = JSONObject(rows.getString(3))
                    val folderId = payload.stringOrNull("folderId")
                    if (folderId != null && folderId in deletedFolderIds) {
                        val key = SyncV3EntityKey("note", rows.getString(0))
                        result.putIfAbsent(
                            key,
                            Saved(
                                SyncV3Entity(key, rows.getString(1), rows.getString(2), payload, rows.getInt(4) != 0),
                                rows.getString(5),
                                rows.getInt(6) != 0
                            )
                        )
                    }
                }
            }
        }
        return result
    }

    fun entities(): List<SyncV3Entity> = transaction { saved().values.map { it.entity } }
    fun entity(key: SyncV3EntityKey): SyncV3Entity? = transaction { savedOne(key)?.entity }
    fun bookmarkByArticleId(articleId: String): SyncV3Entity? = transaction {
        db.query(
            "SELECT id,revision,hlc,payload,deleted FROM syncv3_entity WHERE scope=? AND type='bookmark' AND deleted=0",
            arrayOf(scope)
        ).use { rows ->
            while (rows.moveToNext()) {
                val payload = JSONObject(rows.getString(3))
                val match = payload.stringOrNull("articleId") == articleId ||
                    payload.stringOrNull("itemId") == articleId
                if (match) {
                    return@transaction SyncV3Entity(
                        SyncV3EntityKey("bookmark", rows.getString(0)),
                        rows.getString(1),
                        rows.getString(2),
                        payload,
                        rows.getInt(4) != 0
                    )
                }
            }
            null
        }
    }
    fun migrationIntents(head: SyncV2PhoneProduct.V3FenceHead? = null): List<SyncV3Intent> =
        transaction {
            includeLegacyNotes(model.capture(emptyMap(), fence = head), emptySet(), head?.frozenNoteCopies.orEmpty())
        }

    // Do not create user-visible rows until the server returns a receipt. A
    // device already on V3 can still repair V2 branches missed by an old driver.
    private fun includeLegacyNotes(
        captured: List<SyncV3Intent>, known: Set<SyncV3EntityKey>,
        frozen: Map<String, SyncV3LegacyNotes.Copy> = emptyMap()
    ): List<SyncV3Intent> {
        val branches = SyncV3LegacyNotes.fromLocal(db) + frozen
        if (branches.isEmpty()) return captured
        val existing = captured.mapTo(hashSetOf()) { it.entity.key }
        return captured + branches.values.mapNotNull { copy ->
            val key = SyncV3EntityKey("note",copy.copyId)
            if (key in known || key in existing) null else copy.intent(device)
        }
    }

    private fun currentBranch(intent: SyncV3Intent): Boolean {
        val branch = intent.legacyBranch ?: return false
        return branch.stillOpen(db) &&
            db.query("SELECT 1 FROM notes WHERE noteId=?", arrayOf(branch.copyId)).use { !it.moveToFirst() }
    }

    override fun observeRemoteHlc(remoteHlc: String) {
        transaction { hlcClock.observeRemote(remoteHlc) }
    }

    override fun observeServerTime(serverTimeMs: Long) {
        transaction {
            hlcClock.observeServerTime(serverTimeMs)
            val staleKeys = db.query(
                "SELECT type,id,hlc FROM syncv3_pending_hlc WHERE scope=?",
                arrayOf(scope)
            ).use { rows ->
                buildList {
                    while (rows.moveToNext()) {
                        val hlc = rows.getString(2)
                        if (hlcClock.isExcessivelyFuture(hlc)) {
                            add(SyncV3EntityKey(rows.getString(0), rows.getString(1)))
                        }
                    }
                }
            }
            for (key in staleKeys) {
                clearPendingHlc(key)
            }
        }
    }

    override fun nextHlc(): String = transaction { hlcClock.next() }

    fun setServerClockOffsetMs(offsetMs: Long) {
        transaction { hlcClock.setServerClockOffsetMs(offsetMs) }
    }

    override fun needsBootstrap(): Boolean = transaction {
        db.query("SELECT needsBootstrap,schemaEpoch FROM syncv3_meta WHERE scope=?", arrayOf(scope)).use {
            !it.moveToFirst() || it.getInt(0) != 0 || it.getInt(1) != SCHEMA_EPOCH
        }
    }

    override fun quarantinePull(key: SyncV3EntityKey, revision: String, reason: String, keyVersion: Long) = transaction {
        db.execSQL(
            "INSERT OR REPLACE INTO sync3_quarantine VALUES(?,?,?,?,?,?,?)",
            arrayOf<Any>(scope, key.type, key.id, revision, reason, keyVersion, nowMillis())
        )
    }

    override fun clearPullQuarantine(key: SyncV3EntityKey) = transaction {
        db.execSQL(
            "DELETE FROM sync3_quarantine WHERE scope=? AND entityType=? AND entityId=?",
            arrayOf(scope, key.type, key.id)
        )
    }

    override fun pullQuarantined(): List<SyncV3Store.QuarantineRecord> = transaction {
        db.query(
            "SELECT entityType,entityId,revision,reason,keyVersion,updatedAt FROM sync3_quarantine WHERE scope=?",
            arrayOf(scope)
        ).use { rows ->
            buildList {
                while (rows.moveToNext()) {
                    add(
                        SyncV3Store.QuarantineRecord(
                            key = SyncV3EntityKey(rows.getString(0), rows.getString(1)),
                            revision = rows.getString(2),
                            reason = rows.getString(3),
                            keyVersion = rows.getLong(4),
                            updatedAt = rows.getLong(5)
                        )
                    )
                }
            }
        }
    }

    override fun releasePullQuarantineOnKeyRingChange(activeKeyVersion: Long, hasKey: (Long) -> Boolean): Boolean =
        transaction {
            var prevKeyVersion = 0L
            var currentNeedsBootstrap = false
            db.query("SELECT keyRingVersion,needsBootstrap FROM syncv3_meta WHERE scope=?", arrayOf(scope)).use {
                if (it.moveToFirst()) {
                    prevKeyVersion = it.getLong(0)
                    currentNeedsBootstrap = it.getInt(1) != 0
                }
            }
            val keyVersionChanged = prevKeyVersion != 0L && prevKeyVersion != activeKeyVersion
            val hasReleasablePull = db.query(
                "SELECT entityType,keyVersion,reason FROM sync3_quarantine WHERE scope=?",
                arrayOf(scope)
            ).use { rows ->
                while (rows.moveToNext()) {
                    val reason = rows.getString(2)
                    val version = rows.getLong(1).takeUnless { it == 0L } ?: activeKeyVersion
                    if (reason == "client_key_unavailable" && hasKey(version)) return@use true
                    if (rows.getString(0) == "note") {
                        if (reason in TRANSIENT_NOTE_FAILURES) return@use true
                    } else if (keyVersionChanged) return@use true
                }
                false
            }
            val nextNeedsBootstrap = currentNeedsBootstrap || hasReleasablePull
            if (prevKeyVersion != activeKeyVersion || nextNeedsBootstrap != currentNeedsBootstrap) {
                db.execSQL(
                    """INSERT INTO syncv3_meta(scope,lastHlc,serverClockOffsetMs,keyRingVersion,needsBootstrap) VALUES(?,?,?,?,?)
                       ON CONFLICT(scope) DO UPDATE SET keyRingVersion=excluded.keyRingVersion, needsBootstrap=excluded.needsBootstrap""",
                    arrayOf<Any>(scope, hlcClock.lastHlc(), hlcClock.serverClockOffsetMs, activeKeyVersion, if (nextNeedsBootstrap) 1 else 0)
                )
            }
            if (keyVersionChanged) {
                db.execSQL(
                    "DELETE FROM sync3_publish_quarantine WHERE scope=? AND reason='client_key_unavailable'",
                    arrayOf(scope)
                )
            } else {
                val pubRecords = db.query(
                    "SELECT entityType,entityId,keyVersion FROM sync3_publish_quarantine WHERE scope=? AND reason='client_key_unavailable'",
                    arrayOf(scope)
                ).use { rows ->
                    buildList {
                        while (rows.moveToNext()) {
                            add(SyncV3EntityKey(rows.getString(0), rows.getString(1)) to rows.getLong(2))
                        }
                    }
                }
                for ((key, kv) in pubRecords) {
                    if ((kv > 0L && hasKey(kv)) || hasKey(activeKeyVersion)) {
                        db.execSQL(
                            "DELETE FROM sync3_publish_quarantine WHERE scope=? AND entityType=? AND entityId=?",
                            arrayOf(scope, key.type, key.id)
                        )
                    }
                }
            }
            nextNeedsBootstrap
        }

    override fun shelvePublish(intent: SyncV3Intent, reason: String, keyVersion: Long) = transaction {
        val key = intent.entity.key
        val token = intent.localToken ?: v3Cid(jsonBytes(intent.entity.payload))
        val now = nowMillis()
        var attempts = 1
        db.query(
            "SELECT localToken,attempts FROM sync3_publish_quarantine WHERE scope=? AND entityType=? AND entityId=?",
            arrayOf(scope, key.type, key.id)
        ).use { rows ->
            if (rows.moveToFirst() && rows.getString(0) == token) {
                attempts = rows.getInt(1) + 1
            }
        }
        val backoffMs = minOf(MAX_SHELVE_BACKOFF_MS, BASE_SHELVE_BACKOFF_MS shl (attempts - 1).coerceAtMost(10))
        val nextRetryAt = now + backoffMs
        db.execSQL(
            "INSERT OR REPLACE INTO sync3_publish_quarantine(scope,entityType,entityId,localToken,reason,keyVersion,updatedAt,attempts,nextRetryAt,appVersion) VALUES(?,?,?,?,?,?,?,?,?,?)",
            arrayOf<Any>(scope, key.type, key.id, token, reason, keyVersion, now, attempts, nextRetryAt, appVersion)
        )
    }

    override fun shelvedPublishKeys(): Map<SyncV3EntityKey, String> = transaction {
        db.query(
            "SELECT entityType,entityId,reason FROM sync3_publish_quarantine WHERE scope=?",
            arrayOf(scope)
        ).use { rows ->
            buildMap {
                while (rows.moveToNext()) {
                    put(SyncV3EntityKey(rows.getString(0), rows.getString(1)), rows.getString(2))
                }
            }
        }
    }

    private data class ShelvedPublish(val localToken: String, val nextRetryAt: Long)

    private fun publishQuarantineEntries(): Map<SyncV3EntityKey, ShelvedPublish> = db.query(
        "SELECT entityType,entityId,localToken,nextRetryAt FROM sync3_publish_quarantine WHERE scope=?",
        arrayOf(scope)
    ).use { rows ->
        buildMap {
            while (rows.moveToNext()) {
                put(
                    SyncV3EntityKey(rows.getString(0), rows.getString(1)),
                    ShelvedPublish(rows.getString(2), rows.getLong(3))
                )
            }
        }
    }

    private fun clearPublishQuarantine(key: SyncV3EntityKey) =
        db.execSQL(
            "DELETE FROM sync3_publish_quarantine WHERE scope=? AND entityType=? AND entityId=?",
            arrayOf(scope, key.type, key.id)
        )

    private fun rebases(): Map<SyncV3EntityKey, String?> = db.query(
        "SELECT type,id,droppedToken FROM syncv3_rebase WHERE scope=?", arrayOf(scope)
    ).use { rows ->
        buildMap {
            while (rows.moveToNext()) put(SyncV3EntityKey(rows.getString(0), rows.getString(1)), rows.getString(2))
        }
    }

    override fun invalidateLibrary() = transaction {
        // Keep the local edit witness while removing every locator authorized by the old library.
        val old = saved()
        val prior = model.capture(old.mapValues { it.value.entity }).associateBy { it.entity.key }
        val scrubbed = old.mapValues { (_, saved) -> scrubRemoteLocators(saved.entity) }
        val local = model.capture(scrubbed).associateBy { it.entity.key }
        for ((key, oldRow) in old) {
            val pending = dirty(prior[key], oldRow)
            save(scrubbed.getValue(key), local[key]?.localToken.takeUnless { pending }, oldRow.conflict)
            if (pending && key.type in setOf("book", "note")) {
                db.execSQL("INSERT OR IGNORE INTO syncv3_rebase VALUES(?,?,?,NULL)", arrayOf(scope, key.type, key.id))
            }
        }
        db.execSQL("DELETE FROM syncv3_note_commit WHERE scope=?", arrayOf(scope))
        db.execSQL("DELETE FROM syncv3_cursor WHERE scope=?", arrayOf(scope))
        db.execSQL("DELETE FROM syncv3_pending_body WHERE scope=?", arrayOf(scope))
        db.execSQL("DELETE FROM syncv3_pending_hlc WHERE scope=?", arrayOf(scope))
    }

    private fun scrubRemoteLocators(entity: SyncV3Entity): SyncV3Entity {
        val p = entity.payload.copyJson()
        for (field in listOf("legacyBody", "legacyCarrierIds", "coverCid", "bodyManifestCid", "catalogCid",
            "privateHistoryHeadCid", "contentCid")) p.remove(field)
        for (attachment in p.optJSONArray("attachments")?.objects().orEmpty()) {
            attachment.remove("legacyCarrierId")
            attachment.remove("manifestCid")
        }
        return entity.copy(version = "0", payload = p)
    }

    override fun adopt(
        library: String, after: String, entities: List<SyncV3Entity>, union: Boolean, writable: Boolean
    ): Boolean = adopt(
        library = library,
        after = after,
        entities = entities,
        union = union,
        writable = writable,
        presentKeys = entities.mapTo(hashSetOf()) { it.key },
        rollback = false
    )

    override fun adopt(
        library: String,
        after: String,
        entities: List<SyncV3Entity>,
        union: Boolean,
        writable: Boolean,
        presentKeys: Set<SyncV3EntityKey>,
        rollback: Boolean
    ) = applyPage(
        library = library,
        after = after,
        entities = entities,
        snapshot = !union,
        writable = writable,
        presentKeys = presentKeys,
        rollback = rollback,
        isAdopt = true
    )

    override fun apply(library: String, after: String, entities: List<SyncV3Entity>) {
        applyPage(
            library = library,
            after = after,
            entities = entities,
            snapshot = false,
            writable = true,
            presentKeys = emptySet(),
            rollback = false,
            isAdopt = false
        )
    }

    private fun isNotePendingHydrationInternal(noteId: String): Boolean =
        db.query("SELECT 1 FROM syncv3_pending_body WHERE scope=? AND noteId=? LIMIT 1", arrayOf(scope, noteId)).use {
            it.moveToFirst()
        }

    override fun isNotePendingHydration(noteId: String): Boolean = transaction {
        isNotePendingHydrationInternal(noteId)
    }

    private fun needsNoteHydration(entity: SyncV3Entity): Boolean {
        if (entity.key.type != "note" || entity.deleted) return false
        val p = entity.payload
        val hash = p.stringOrNull("contentSha256") ?: return false
        val expectsNonEmptyBody = p.optLong("contentBytes", -1L) != 0L && hash != EMPTY_SHA256
        val bodyMissing = expectsNonEmptyBody && hash !in markdown && p.stringOrNull("contentCid") != null &&
            !hasNoteBody(entity.key.id, hash)
        if (bodyMissing) return true
        for (attachment in p.optJSONArray("attachments")?.objects().orEmpty()) {
            val cid = attachment.syncV3AttachmentLocator() ?: continue
            if (cid !in assets) return true
        }
        return false
    }

    private fun hasNoteBody(id: String, hash: String): Boolean =
        db.query("""SELECT 1 FROM notes WHERE noteId=? AND
            ((contentHash=? AND length(CAST(markdown AS BLOB))>0)
                OR (baseContentHash=? AND length(CAST(baseMarkdown AS BLOB))>0))""",
            arrayOf(id, hash, hash)).use { it.moveToFirst() }

    private fun isNoteHydratedOnDisk(entity: SyncV3Entity): Boolean {
        if (entity.key.type != "note" || entity.deleted) return true
        val p = entity.payload
        val hash = p.stringOrNull("contentSha256") ?: return true
        val expectsNonEmptyBody = p.optLong("contentBytes", -1L) != 0L && hash != EMPTY_SHA256
        if (expectsNonEmptyBody && p.stringOrNull("contentCid") != null) {
            if (!hasNoteBody(entity.key.id, hash)) return false
        }
        for (attachment in p.optJSONArray("attachments")?.objects().orEmpty()) {
            val cid = attachment.syncV3AttachmentLocator() ?: continue
            if (cid !in assets) return false
        }
        return true
    }

    override fun pendingHydrationNote(noteId: String): SyncV3Entity? = transaction {
        db.query(
            """SELECT e.revision,e.hlc,e.payload,e.deleted
               FROM syncv3_pending_body p
               JOIN syncv3_entity e ON p.scope=e.scope AND e.type='note' AND p.noteId=e.id
               WHERE p.scope=? AND p.noteId=? AND e.deleted=0
               LIMIT 1""",
            arrayOf(scope, noteId)
        ).use { rows ->
            if (!rows.moveToFirst()) return@transaction null
            SyncV3Entity(
                SyncV3EntityKey("note", noteId),
                rows.getString(0),
                rows.getString(1),
                JSONObject(rows.getString(2)),
                rows.getInt(3) != 0
            )
        }
    }

    override fun pendingHydrationNotes(): List<SyncV3Entity> = transaction {
        db.query(
            """SELECT e.id,e.revision,e.hlc,e.payload,e.deleted
               FROM syncv3_pending_body p
               JOIN syncv3_entity e ON p.scope=e.scope AND e.type='note' AND p.noteId=e.id
               WHERE p.scope=? AND e.deleted=0""",
            arrayOf(scope)
        ).use { rows ->
            buildList {
                while (rows.moveToNext()) {
                    add(
                        SyncV3Entity(
                            SyncV3EntityKey("note", rows.getString(0)),
                            rows.getString(1),
                            rows.getString(2),
                            JSONObject(rows.getString(3)),
                            rows.getInt(4) != 0
                        )
                    )
                }
            }
        }
    }

    override fun applyHydratedNote(entity: SyncV3Entity) = transaction {
        val (own, context) = savedContext(entity)
        val current = own?.entity ?: return@transaction
        if (current.version != entity.version) return@transaction
        if (current.deleted || current.key != entity.key) {
            db.execSQL("DELETE FROM syncv3_pending_body WHERE scope=? AND noteId=?", arrayOf(scope, entity.key.id))
            return@transaction
        }
        val capturedBefore = model.capture(context, current.key).singleOrNull()
        if (!dirty(capturedBefore, own)) {
            model.apply(current, context, markdown, assets)
            val baseline = model.capture(context + (current.key to current), current.key).singleOrNull()
            save(current, baseline?.localToken)
        } else {
            // Preserve local metadata edits (title/pinned/folder) while safely persisting the remote body.
            model.applyHydratedBody(current, markdown, assets)
        }
        if (isNoteHydratedOnDisk(current)) {
            db.execSQL("DELETE FROM syncv3_pending_body WHERE scope=? AND noteId=?", arrayOf(scope, current.key.id))
        }
    }

    private fun applyPage(
        library: String,
        after: String,
        entities: List<SyncV3Entity>,
        snapshot: Boolean,
        writable: Boolean,
        presentKeys: Set<SyncV3EntityKey>,
        rollback: Boolean,
        isAdopt: Boolean
    ): Boolean = transaction {
        val active = adoptionRecord()
        if (active != null && active.library != library) throw SyncV3Error("library_changed")
        if (entities.isEmpty() && !snapshot && !rollback && !isAdopt) {
            writeCursor(library, after)
            return@transaction true
        }
        val fullScan = snapshot || rollback
        val before = if (fullScan) saved() else savedForPage(entities)
        val initial = active?.after.isNullOrEmpty()
        var deferred = false
        val effective = before.mapValuesTo(linkedMapOf()) { it.value.entity }
        val local = if (fullScan) {
            model.capture(effective).associateBy { it.entity.key }
        } else {
            val pageKeys = entities.mapTo(linkedSetOf()) { it.key }
            model.capture(effective, pageKeys).associateBy { it.entity.key }
        }
        val changed = mutableSetOf<SyncV3EntityKey>()
        val rebasedNotes = mutableSetOf<SyncV3EntityKey>()
        val quarantinedKeys = if (snapshot) {
            db.query(
                "SELECT entityType,entityId FROM sync3_quarantine WHERE scope=?",
                arrayOf(scope)
            ).use { rows ->
                buildSet {
                    while (rows.moveToNext()) add(SyncV3EntityKey(rows.getString(0), rows.getString(1)))
                }
            }
        } else {
            emptySet()
        }
        val present = if (snapshot) {
            buildSet {
                addAll(presentKeys)
                entities.forEach { add(it.key) }
                addAll(quarantinedKeys)
            }
        } else {
            emptySet()
        }
        if (snapshot) {
            for ((key, old) in before) {
                if (key !in present && !dirty(local[key], old)) {
                    model.remove(old.entity, effective)
                    // Remember the pruned local footprint so it cannot be uploaded as a
                    // new tombstone on the next round.
                    effective[key] = old.entity.copy(version = "0", deleted = true)
                    changed.add(key)
                    if (key.type == "note") {
                        db.execSQL("DELETE FROM syncv3_pending_body WHERE scope=? AND noteId=?", arrayOf(scope, key.id))
                    }
                    clearPendingHlc(key)
                }
            }
        } else if (rollback) {
            // Sequence rollback must never destructively delete local data created after the backup point.
            // Keep local-only rows intact and reset their revision to 0 so they re-upload cleanly.
            val serverPresent = presentKeys + entities.map { it.key }
            for ((key, old) in before) {
                if (key !in serverPresent && !old.entity.deleted) {
                    val reset = if (key.type == "note" && isNotePendingHydrationInternal(key.id)) {
                        old.entity.copy(version = "0")
                    } else {
                        scrubRemoteLocators(old.entity)
                    }
                    effective[key] = reset
                    save(reset, null, old.conflict)
                    clearPendingHlc(key)
                }
            }
        }
        for (entity in entities.sortedBy { it.key.order }) {
            val key = entity.key
            val prior = before[key]
            if (rollback && prior != null && !prior.entity.deleted && revision(prior.entity) > revision(entity)) {
                // Local entity has post-backup changes at a higher revision than the rolled-back server.
                // Preserve local business state and rebase expected version to server's revision for re-upload.
                val payload = SyncV3Payload.overlay(key.type, prior.entity.payload, entity.payload, prior.entity.payload, prior.entity.hlc)
                val rebased = prior.entity.copy(version = entity.version, payload = payload)
                effective[key] = rebased
                save(rebased, null, prior.conflict)
                clearPendingHlc(key)
                continue
            }
            if (!snapshot && !rollback && effective[key]?.let { revision(entity) <= revision(it) } == true) continue
            if (model.ownerDeleted(entity, effective)) continue
            val candidate = local[key]
            val unsynced = if (initial && key.type == "note") model.unsyncedNote(key.id) else null
            val localHash = unsynced?.stringOrNull("contentHash")
            val localNote = candidate?.entity?.payload
            val remote = entity.payload
            val ownToken = if (dirty(candidate, prior)) ownNoteCommitToken(library, entity) else null
            val ancestor = unsynced?.stringOrNull("baseContentHash")
            val unilateral = !entity.deleted && !ancestor.isNullOrEmpty() && ancestor == remote.stringOrNull("contentSha256")
            // Business timestamps distinguish metadata edits from the migration clock.
            val newerMetadata = if (initial && prior == null && key.type == "note" && !entity.deleted &&
                candidate != null && unsynced == null) model.newerNoteMetadata(key.id, remote) else null
            val metadataOnly = newerMetadata != null
            val preserveRemoteCopy = newerMetadata?.flag("deleted") == true &&
                newerMetadata.stringOrNull("contentHash") != remote.stringOrNull("contentSha256")
            val rebaseNote = unilateral || metadataOnly || (ownToken != null && ownToken != candidate?.localToken)
            val divergentNote = !unilateral && ownToken == null && localHash != null && localNote != null && (
                entity.deleted || localHash != remote.stringOrNull("contentSha256") ||
                    localNote.optString("title") != remote.optString("title") ||
                    localNote.stringOrNull("folderId") != remote.stringOrNull("folderId") ||
                    localNote.flag("pinned") != remote.flag("pinned")
                )
            if ((divergentNote || metadataOnly) && !writable) {
                deferred = true
                continue
            }
            if (divergentNote) {
                val copyId = syncV3ConflictId(candidate, witness = candidate.localToken)
                val copyKey = key.copy(id = copyId)
                val body = model.noteMarkdown(key.id)
                val hash = v3Cid(body.toByteArray(Charsets.UTF_8))
                if (localHash?.length == 64 && localHash != hash) {
                    // An unverified conflict copy cannot preserve this edit. Keep the
                    // original row and retry the snapshot after recovery.
                    deferred = true
                    continue
                }
                rememberNote(hash, body)
                val copy = SyncV3Payload.overlay("note", candidate.entity.payload, remote, candidate.entity.payload, candidate.entity.hlc)
                    .put("noteId", copyId)
                    .put("contentSha256", hash).put("contentCid", JSONObject.NULL).put("conflictOfNoteId", key.id)
                saveConflictCopy(candidate.entity.copy(key = copyKey, version = "0", payload = copy), effective)
                // A copy whose old locators were removed must follow the same recovery rules.
                db.execSQL("""INSERT OR IGNORE INTO syncv3_rebase
                    SELECT scope,type,?,NULL FROM syncv3_rebase WHERE scope=? AND type=? AND id=?""",
                    arrayOf(copyId, scope, key.type, key.id))
            }
            // During initial adoption local rows newer than the cloud remain pending.
            val preserve = !divergentNote && !(entity.deleted && key.type in OWNERS) && if (initial && prior == null)
                candidate?.entity?.hlc?.let { it > entity.hlc } == true
            else dirty(candidate, prior)
            // Retain the old CAS base. The server will return the newer version when
            // the dirty intent submits, so state registers and concurrent notes can merge.
            if (preserve && !rebaseNote && ownToken == null) continue
            try {
                if (rebaseNote) {
                    if (preserveRemoteCopy) {
                        // A later local tombstone wins the original id. Preserve the
                        // concurrent remote edit and its authenticated blob references.
                        val hash = remote.getString("contentSha256")
                        val copyId = SyncV3LegacyNotes.idForHash(key.id, hash)
                        val copy = entity.copy(key = key.copy(id = copyId), version = "0",
                            payload = remote.copyJson().put("noteId", copyId).put("conflictOfNoteId", key.id))
                        if (copy.key !in effective && copy.key !in local && entities.none { it.key == copy.key }) {
                            saveConflictCopy(copy, effective)
                            if (needsNoteHydration(copy)) db.execSQL(
                                "INSERT OR REPLACE INTO syncv3_pending_body VALUES(?,?,?)", arrayOf(scope, copyId, hash))
                        }
                    } else if (newerMetadata != null && !newerMetadata.flag("deleted")) {
                        val merged = remote.copyJson().put("title", newerMetadata.getString("title"))
                            .put("folderId", newerMetadata.stringOrNull("folderId") ?: JSONObject.NULL)
                            .put("pinned", newerMetadata.flag("pinned"))
                        model.apply(entity.copy(payload = merged, hlc = requireNotNull(candidate).entity.hlc),
                            effective, markdown, assets)
                    } else {
                        model.applyHydratedBody(entity, markdown, assets)
                    }
                    // Never mark a later edit clean, even if a folder was detached in this page.
                    rebasedNotes.add(key)
                } else {
                    model.apply(entity, effective, markdown, assets)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: SyncV3Error) {
                if (error.code == "library_changed") throw error
                quarantineApplyFailure(key, entity.version, error.code)
                continue
            } catch (error: JSONException) {
                quarantineApplyFailure(key, entity.version, error.javaClass.simpleName)
                continue
            } catch (error: IllegalArgumentException) {
                quarantineApplyFailure(key, entity.version, error.javaClass.simpleName)
                continue
            }
            hlcClock.observeRemote(entity.hlc)
            db.execSQL(
                "DELETE FROM sync3_quarantine WHERE scope=? AND entityType=? AND entityId=?",
                arrayOf(scope, key.type, key.id)
            )
            clearRebase(key)
            clearPendingHlc(key)
            clearNoteCommits(key)
            if (!rebaseNote) changed.add(key)
            effective[key] = entity
            save(entity, null)
            if (key.type == "note") {
                if (!preserveRemoteCopy && !entity.deleted && needsNoteHydration(entity)) {
                    db.execSQL(
                        "INSERT OR REPLACE INTO syncv3_pending_body VALUES(?,?,?)",
                        arrayOf(scope, key.id, entity.payload.optString("contentSha256"))
                    )
                } else {
                    db.execSQL("DELETE FROM syncv3_pending_body WHERE scope=? AND noteId=?", arrayOf(scope, key.id))
                }
            }
            if (entity.deleted) {
                for (child in effective.values.filter { it.key != key && model.ownedBy(it, entity) }) {
                    if (child.key.type == "note") {
                        // A folder tombstone detaches live notes and preserves their content.
                        changed.add(child.key)
                    } else {
                        delete(child.key)
                        effective.remove(child.key)
                    }
                }
            }
        }
        // Backfill matched URLs through the same entity ID, never a new bookmark.
        val sparse = SyncV3SparseBookmarks(db)
        for (resolved in sparse.resolve(effective)) {
            effective[resolved.key] = resolved
            changed.remove(resolved.key)
            save(resolved, null)
        }
        if (fullScan) model.sparseBookmarkPending = sparse.unresolved(effective.values)
        if (changed.isNotEmpty()) {
            val projected = if (fullScan) {
                model.capture(effective).associateBy { it.entity.key }
            } else {
                model.capture(effective, changed).associateBy { it.entity.key }
            }
            for (key in changed) {
                if (key in rebasedNotes) continue
                val entity = effective[key] ?: continue
                val projectedIntent = projected[key]
                // A late remote read may have lost to a newer local unread. Do not
                // acknowledge the corrective projection until the server confirms it.
                val correctingRead = key.type == "channel_cursor" && !entity.deleted &&
                    entity.payload.optLong("readCursorTimeMs") == 0L && projectedIntent != null &&
                    entity.payload.optJSONArray("extraReadItemIds")?.strings()?.any { id ->
                        val vote = projectedIntent.entity.payload.optJSONObject("itemStamps")
                            ?.optJSONObject(id)?.optJSONObject("read")
                        vote?.optInt("v") == 0
                    } == true
                save(entity, projectedIntent?.localToken.takeUnless { correctingRead })
            }
        }
        // A deferred snapshot still owns the locators projected from it.
        // Keep its library identity without advancing the updates checkpoint.
        writeCursor(library, if (deferred) "" else after)
        if (isAdopt && !deferred) {
            db.execSQL(
                """INSERT INTO syncv3_meta(scope,lastHlc,serverClockOffsetMs,keyRingVersion,needsBootstrap) VALUES(?,?,?,0,0)
                   ON CONFLICT(scope) DO UPDATE SET needsBootstrap=0""",
                arrayOf<Any>(scope, hlcClock.lastHlc(), hlcClock.serverClockOffsetMs)
            )
            // Mark coverage only when the snapshot and cursor commit in this same transaction.
            db.execSQL("UPDATE syncv3_meta SET schemaEpoch=? WHERE scope=?", arrayOf<Any>(SCHEMA_EPOCH, scope))
            if (snapshot && presentKeys.isNotEmpty()) {
                for (qKey in quarantinedKeys) {
                    if (qKey !in presentKeys) {
                        db.execSQL(
                            "DELETE FROM sync3_quarantine WHERE scope=? AND entityType=? AND entityId=?",
                            arrayOf(scope, qKey.type, qKey.id)
                        )
                    }
                }
            }
        }
        !deferred
    }

    private fun quarantineApplyFailure(key: SyncV3EntityKey, version: String, reason: String) {
        db.execSQL(
            "INSERT OR REPLACE INTO sync3_quarantine VALUES(?,?,?,?,?,?,?)",
            arrayOf<Any>(scope, key.type, key.id, version, reason, 0L, nowMillis())
        )
        diagnostic("sync_v3_pull_quarantined:${key.type}:$reason")
    }

    private fun writeCursor(library: String, after: String) =
        db.execSQL("INSERT OR REPLACE INTO syncv3_cursor VALUES(?,?,?)", arrayOf(scope, library, after))

    private fun pendingHlcs(): Map<SyncV3EntityKey, Pair<String, String>> = db.query(
        "SELECT type,id,localToken,hlc FROM syncv3_pending_hlc WHERE scope=?",
        arrayOf(scope)
    ).use { rows ->
        buildMap {
            while (rows.moveToNext()) {
                put(SyncV3EntityKey(rows.getString(0), rows.getString(1)), rows.getString(2) to rows.getString(3))
            }
        }
    }

    private fun savePendingHlc(key: SyncV3EntityKey, localToken: String, hlc: String) {
        db.execSQL(
            "INSERT OR REPLACE INTO syncv3_pending_hlc(scope,type,id,localToken,hlc) VALUES(?,?,?,?,?)",
            arrayOf(scope, key.type, key.id, localToken, hlc)
        )
    }

    private fun clearPendingHlc(key: SyncV3EntityKey) {
        db.execSQL(
            "DELETE FROM syncv3_pending_hlc WHERE scope=? AND type=? AND id=?",
            arrayOf(scope, key.type, key.id)
        )
    }

    private fun needsAttachmentRepair(entity: SyncV3Entity?): Boolean {
        if (entity == null || entity.deleted || entity.version == "0" || isNotePendingHydrationInternal(entity.key.id)) return false
        val located = entity.payload.optJSONArray("attachments")?.objects().orEmpty()
            .filter { it.syncV3AttachmentLocator() != null }.map { it.getString("assetId") }.toSet()
        val text = model.noteMarkdown(entity.key.id)
        if (v3Cid(text.toByteArray()) != entity.payload.stringOrNull("contentSha256")) return false
        return syncV3AssetKeys(text).any { it !in located }
    }

    private fun unscannedAssetNotes() = db.v3Rows("""SELECT e.id FROM syncv3_entity e
            JOIN notes n ON n.noteId=e.id AND n.deleted=0
            LEFT JOIN syncv3_asset_scan s ON s.scope=e.scope AND s.noteId=e.id AND s.revision=e.revision
            LEFT JOIN syncv3_pending_body p ON p.scope=e.scope AND p.noteId=e.id
            WHERE e.scope=? AND e.type='note' AND e.deleted=0 AND e.revision!='0'
            AND s.noteId IS NULL AND p.noteId IS NULL AND instr(n.markdown,'assets/')>0""", scope)

    /** Read-only receipt check. Never acknowledge an edit or exempt it from future scans. */
    fun onlyHistoricalAssetGaps(library: String, gaps: Map<SyncV3EntityKey, Pair<String, String>>): Boolean {
        if (gaps.isEmpty() || pullQuarantined().isNotEmpty() || shelvedPublishKeys().isNotEmpty() ||
            pendingHydrationNotes().isNotEmpty()) return false
        val known = transaction { saved() }
        val entities = known.mapValues { it.value.entity }
        val local = includeLegacyNotes(model.capture(entities), known.keys)
        if (pendingReason() != null || local.any { dirty(it, known[it.entity.key]) } ||
            rebases().keys.any { it !in gaps }) return false
        return transaction {
            cursor()?.library == library && gaps.all { (key, witness) ->
                val (version, token) = witness
                val row = savedOne(key) ?: return@all false
                key.type == "note" && !row.conflict && !row.entity.deleted && row.entity.version == version &&
                    row.baseline == token && !isNotePendingHydrationInternal(key.id) &&
                    model.capture(mapOf(key to row.entity), key).singleOrNull()?.localToken == token
            }
        }
    }

    override fun hasUnpublishedEdits(): Boolean {
        val known = transaction { saved() }
        val entities = known.mapValues { it.value.entity }
        model.sparseBookmarkPending = SyncV3SparseBookmarks(db).unresolved(entities.values)
        val local = includeLegacyNotes(model.capture(entities), known.keys)
        check()
        return local.any { dirty(it, known[it.entity.key]) } || rebases().isNotEmpty() ||
            unscannedAssetNotes().any { needsAttachmentRepair(entities[SyncV3EntityKey("note", it.getString("id"))]) }
    }

    override fun pendingReason(): SyncV3PendingReason? = when {
        model.naturalIdPending -> SyncV3PendingReason.NATURAL_ID
        model.sparseBookmarkPending -> SyncV3PendingReason.BOOKMARK_METADATA
        else -> null
    }

    override fun pending(): List<SyncV3Intent> {
        check()
        val known = transaction {
            val rows = saved().toMutableMap()
            val sparse = SyncV3SparseBookmarks(db)
            val entities = rows.mapValues { it.value.entity }
            model.applyLateCursorAliases(entities)
            for (resolved in sparse.resolve(entities)) {
                val updated = rows.getValue(resolved.key).copy(entity = resolved, baseline = null)
                rows[resolved.key] = updated
                save(resolved, null, updated.conflict)
            }
            model.sparseBookmarkPending = sparse.unresolved(rows.values.map { it.entity })
            rows
        }
        val recovering = rebases()
        val shelved = publishQuarantineEntries()
        val savedHlcs = pendingHlcs()
        val now = nowMillis()
        val captured = includeLegacyNotes(model.capture(known.mapValues { it.value.entity }), known.keys)
        check()
        // V2 resolution can retire a virtual branch between capture and CAS.
        // Clear only its obsolete clock, never a later edit to a materialized note.
        val virtualClocks = savedHlcs.filterValues { it.first.startsWith("v2-conflict:") }
        if (virtualClocks.isNotEmpty()) {
            val live = captured.mapTo(hashSetOf()) { it.entity.key }
            for ((key, stamp) in virtualClocks) if (key !in live) transaction {
                db.execSQL("""DELETE FROM syncv3_pending_hlc WHERE scope=? AND type='note' AND id=? AND localToken=?
                    AND NOT EXISTS (SELECT 1 FROM notes WHERE noteId=?)""",
                    arrayOf(scope, key.id, stamp.first, key.id))
            }
        }
        // Older clients silently omitted missing assets while acknowledging the full text.
        // Recheck only changed or incomplete receipts. Never parse large Markdown in a write transaction.
        val repairNotes = mutableSetOf<SyncV3EntityKey>()
        val scanned = mutableListOf<SyncV3Entity>()
        for (row in unscannedAssetNotes()) {
            val key = SyncV3EntityKey("note", row.getString("id"))
            val entity = known[key]?.entity ?: continue
            if (needsAttachmentRepair(entity)) repairNotes.add(key) else scanned.add(entity)
        }
        if (scanned.isNotEmpty()) transaction {
            for (entity in scanned) {
                db.execSQL("INSERT OR REPLACE INTO syncv3_asset_scan VALUES(?,?,?)",
                    arrayOf(scope, entity.key.id, entity.version))
            }
        }

        data class PendingCandidate(
            val intent: SyncV3Intent,
            val existingHlc: String?,
            val needsClearQuarantine: Boolean,
            val rebasing: Boolean
        )

        val candidates = captured.mapNotNull { intent ->
            val key = intent.entity.key
            val shelvedEntry = shelved[key]
            if (shelvedEntry != null && shelvedEntry.localToken == intent.localToken && now < shelvedEntry.nextRetryAt) null
            else if (!dirty(intent, known[key]) && key !in repairNotes) {
                if (key.type == "channel_cursor" && shelvedEntry != null &&
                    shelvedEntry.localToken != intent.localToken) transaction {
                    // An edit reverted to the confirmed baseline has no subsequent
                    // upload ACK to retire its obsolete size-limit marker.
                    val (own, context) = savedContext(intent.entity)
                    if (own != null && !own.conflict && own.baseline == intent.localToken &&
                        model.capture(context, key).singleOrNull()?.localToken == own.baseline) {
                        db.execSQL("""DELETE FROM sync3_publish_quarantine WHERE scope=? AND entityType='channel_cursor'
                            AND entityId=? AND localToken=? AND reason IN ('client_state_limit','payload_too_large')""",
                            arrayOf(scope, key.id, shelvedEntry.localToken))
                    }
                }
                null
            }
            else {
                val token = intent.localToken
                val existingHlc = if (token != null) {
                    savedHlcs[key]?.takeIf { it.first == token }?.second
                } else {
                    null
                }
                val needsClearQuarantine = shelvedEntry != null && shelvedEntry.localToken != intent.localToken
                PendingCandidate(
                    intent = intent,
                    existingHlc = existingHlc,
                    needsClearQuarantine = needsClearQuarantine,
                    rebasing = key in recovering
                )
            }
        }
        if (candidates.isEmpty()) return emptyList()
        val needsWrite = candidates.any { it.existingHlc == null || it.needsClearQuarantine }
        if (!needsWrite) {
            return candidates.map { candidate ->
                val fixedHlc = candidate.existingHlc!!
                val updatedPayload = if (candidate.intent.entity.key.type == "bookmark" && !candidate.intent.entity.deleted) {
                    candidate.intent.entity.payload.copyJson().put("updatedHlc", fixedHlc)
                } else {
                    candidate.intent.entity.payload
                }
                candidate.intent.copy(
                    entity = candidate.intent.entity.copy(hlc = fixedHlc, payload = updatedPayload),
                    rebasing = candidate.rebasing
                )
            }
        }
        return transaction {
            val currentRecovering = rebases()
            val currentShelved = publishQuarantineEntries()
            val currentSavedHlcs = pendingHlcs()
            val txNow = nowMillis()
            candidates.mapNotNull { candidate ->
                val intent = candidate.intent
                val key = intent.entity.key
                if (!candidate.needsClearQuarantine && candidate.existingHlc != null) {
                    val fixedHlc = candidate.existingHlc
                    val updatedPayload = if (key.type == "bookmark" && !intent.entity.deleted) {
                        intent.entity.payload.copyJson().put("updatedHlc", fixedHlc)
                    } else {
                        intent.entity.payload
                    }
                    return@mapNotNull intent.copy(
                        entity = intent.entity.copy(hlc = fixedHlc, payload = updatedPayload),
                        rebasing = key in currentRecovering
                    )
                }
                val (own, context) = savedContext(intent.entity)
                val verified = if (intent.legacyBranch != null) {
                    intent.takeIf { own == null && currentBranch(it) }
                } else model.capture(context, key).singleOrNull()
                if (verified == null || verified.localToken != intent.localToken) return@mapNotNull null
                if (!dirty(verified, own) && !(key in repairNotes && own?.entity?.version == known[key]?.entity?.version)) return@mapNotNull null
                val shelvedEntry = currentShelved[key]
                if (shelvedEntry != null && shelvedEntry.localToken == verified.localToken && txNow < shelvedEntry.nextRetryAt) {
                    return@mapNotNull null
                }
                if (shelvedEntry != null && shelvedEntry.localToken != verified.localToken) {
                    clearPublishQuarantine(key)
                }
                val token = verified.localToken
                val fixedHlc = if (token != null) {
                    val existing = currentSavedHlcs[key]
                    if (existing != null && existing.first == token) {
                        existing.second
                    } else {
                        hlcClock.next().also { savePendingHlc(key, token, it) }
                    }
                } else {
                    hlcClock.next()
                }
                val updatedPayload = if (key.type == "bookmark" && !verified.entity.deleted) {
                    verified.entity.payload.copyJson().put("updatedHlc", fixedHlc)
                } else {
                    verified.entity.payload
                }
                verified.copy(
                    entity = verified.entity.copy(hlc = fixedHlc, payload = updatedPayload),
                    rebasing = key in currentRecovering
                )
            }
        }
    }

    override fun dropMissingLocalBody(intent: SyncV3Intent) {
        if (intent.entity.key.type !in setOf("book", "note") || intent.localToken == null) return
        val recorded = transaction {
            val key = intent.entity.key
            if (rebases()[key] == intent.localToken) return@transaction false
            val (_, context) = savedContext(intent.entity)
            if (model.capture(context, key).singleOrNull()?.localToken != intent.localToken) {
                return@transaction false
            }
            // The token is diagnostic only. A restored file does not change the Room row.
            db.execSQL("INSERT OR REPLACE INTO syncv3_rebase VALUES(?,?,?,?)",
                arrayOf(scope, key.type, key.id, intent.localToken))
            true
        }
        if (recorded) diagnostic("sync_v3_missing_body_pending:${intent.entity.key.type}:client_blob_unavailable")
    }

    override fun recordNoteCommits(library: String, batch: List<Pair<SyncV3Intent, JSONObject>>) {
        val notes = batch.filter { (intent, _) -> intent.entity.key.type == "note" && !intent.entity.deleted }
        if (notes.isEmpty()) return
        transaction {
            for ((intent, op) in notes) {
                val id = intent.entity.key.id
                val hash = intent.entity.payload.stringOrNull("contentSha256") ?: continue
                // An ambiguous transport error must survive process death and a subsequent edit.
                db.execSQL("INSERT INTO syncv3_note_commit VALUES(?,?,?,?,?,?,?)",
                    arrayOf(scope, library, id, op.getString("opId"), intent.expectedVersion, hash, intent.localToken.orEmpty()))
                db.execSQL("""DELETE FROM syncv3_note_commit WHERE rowid IN (
                    SELECT rowid FROM syncv3_note_commit WHERE scope=? AND library=? AND noteId=?
                    ORDER BY rowid DESC LIMIT -1 OFFSET 16)""", arrayOf(scope, library, id))
            }
        }
    }

    private fun ownNoteCommitToken(library: String, remote: SyncV3Entity): String? {
        if (remote.key.type != "note" || remote.deleted) return null
        val opId = remote.opId ?: return null
        val hash = remote.payload.stringOrNull("contentSha256") ?: return null
        return db.query("""SELECT baseVersion,localToken FROM syncv3_note_commit
            WHERE scope=? AND library=? AND noteId=? AND opId=? AND contentHash=?""",
            arrayOf(scope, library, remote.key.id, opId, hash)).use { row ->
            if (row.moveToFirst() && revision(remote) > SyncV2Codec.d64(row.getString(0)))
                row.getString(1) else null
        }
    }

    override fun isOwnNoteCommit(library: String, remote: SyncV3Entity): Boolean =
        transaction { ownNoteCommitToken(library, remote) != null }

    private fun clearNoteCommits(key: SyncV3EntityKey) {
        if (key.type == "note") db.execSQL("DELETE FROM syncv3_note_commit WHERE scope=? AND noteId=?", arrayOf(scope, key.id))
    }

    private fun dirty(candidate: SyncV3Intent?, saved: Saved?): Boolean =
        candidate != null && (saved?.conflict == true || candidate.localToken != saved?.baseline) &&
            !(saved?.entity?.deleted == true && candidate.entity.key.type in OWNERS)

    override fun acknowledge(original: SyncV3Intent, uploaded: SyncV3Entity) = transaction {
        clearNoteCommits(uploaded.key)
        val (own, current) = savedContext(uploaded)
        val captured = model.capture(current, uploaded.key).singleOrNull()
        // WorkManager submits a CAS against the wire state. It may run after a local rename.
        val matches = if (original.legacyBranch != null) captured == null && own == null
            else if (original.localToken != null) captured?.localToken == original.localToken
            else !dirty(captured, own)
        if (matches || uploaded.deleted && uploaded.key.type in OWNERS) {
            model.apply(uploaded, current, markdown, assets)
            val baseline = model.capture(current + (uploaded.key to uploaded), uploaded.key).singleOrNull()
            save(uploaded, baseline?.localToken)
            clearRebase(uploaded.key)
            clearPublishQuarantine(uploaded.key)
            clearPendingHlc(uploaded.key)
        } else {
            // Acknowledge the uploaded version without covering a later edit.
            if (uploaded.key.type == "note" && !uploaded.deleted) model.applyHydratedBody(uploaded, markdown, assets)
            save(uploaded, own?.baseline)
        }
        if (uploaded.key.type == "note" && !uploaded.deleted) {
            // A later local body may have been uploaded while the recovered base was offline.
            db.execSQL("DELETE FROM syncv3_pending_body WHERE scope=? AND noteId=? AND contentSha256<>?",
                arrayOf(scope, uploaded.key.id, uploaded.payload.getString("contentSha256")))
        }
        if (uploaded.deleted) {
            when (uploaded.key.type) {
                "book" -> delete(SyncV3EntityKey("book_progress", uploaded.key.id))
                "channel" -> delete(SyncV3EntityKey("channel_cursor", uploaded.key.id))
                "note" -> db.execSQL("DELETE FROM syncv3_pending_body WHERE scope=? AND noteId=?", arrayOf(scope, uploaded.key.id))
            }
        }
    }

    override fun saveConflictCopy(intent: SyncV3Intent) = transaction {
        val (_, context) = savedContext(intent.entity)
        saveConflictCopy(intent.entity, context)
    }

    private fun saveConflictCopy(entity: SyncV3Entity, current: Map<SyncV3EntityKey, SyncV3Entity>) {
        if (current[entity.key] == null && savedOne(entity.key) == null) {
            model.apply(entity, current, markdown, assets)
            save(entity, null, conflict = true)
        }
    }

    fun isCurrent(intent: SyncV3Intent): Boolean = transaction {
        if (intent.legacyBranch != null) return@transaction currentBranch(intent)
        val (_, context) = savedContext(intent.entity)
        model.capture(context, intent.entity.key).singleOrNull()?.localToken == intent.localToken
    }

    fun hasNote(hash: String) = hash in markdown

    fun hasAsset(cid: String) = cid in assets
    fun rememberAsset(cid: String, asset: SyncV3RoomModel.DownloadedAsset) { assets[cid] = asset }

    fun rememberNote(hash: String, value: String) { markdown[hash] = value }
    override fun blob(cid: String): ByteArray? = readBlob(cid)
    override fun itemTimes(channelId: String): Map<String, Long> = transaction {
        val channel = savedOne(SyncV3EntityKey("channel", channelId))?.entity
        val known = buildList {
            if (channel != null) add(channel)
            db.query(
                "SELECT type,id,revision,hlc,payload,deleted FROM syncv3_entity WHERE scope=? AND type='bookmark'",
                arrayOf(scope)
            ).use { rows ->
                while (rows.moveToNext()) {
                    add(
                        SyncV3Entity(
                            SyncV3EntityKey(rows.getString(0), rows.getString(1)),
                            rows.getString(2),
                            rows.getString(3),
                            JSONObject(rows.getString(4)),
                            rows.getInt(5) != 0
                        )
                    )
                }
            }
        }
        model.itemTimes(known, channelId)
    }

    private fun clearRebase(key: SyncV3EntityKey) =
        db.execSQL("DELETE FROM syncv3_rebase WHERE scope=? AND type=? AND id=?", arrayOf(scope, key.type, key.id))

    private fun delete(key: SyncV3EntityKey) {
        clearRebase(key)
        clearPublishQuarantine(key)
        clearPendingHlc(key)
        db.execSQL("DELETE FROM syncv3_entity WHERE scope=? AND type=? AND id=?", arrayOf(scope, key.type, key.id))
    }

    private fun save(entity: SyncV3Entity, baseline: String?, conflict: Boolean = false) {
        if (entity.key.type == "note") {
            db.execSQL("DELETE FROM syncv3_asset_scan WHERE scope=? AND noteId=?", arrayOf(scope, entity.key.id))
        }
        db.execSQL("INSERT OR REPLACE INTO syncv3_entity VALUES(?,?,?,?,?,?,?,?,?)",
            arrayOf<Any?>(scope, entity.key.type, entity.key.id, entity.version, entity.hlc,
                entity.payload.toString(), entity.deleted, baseline, conflict))
    }

    private fun revision(entity: SyncV3Entity) = SyncV2Codec.d64(entity.version)

    companion object {
        // N1–N5: bump when adding support for a previously skipped entity type.
        internal const val SCHEMA_EPOCH = 1
        private val OWNERS = setOf("book", "channel", "folder")
        private const val EMPTY_SHA256 = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        internal const val BASE_SHELVE_BACKOFF_MS = 60_000L
        internal const val MAX_SHELVE_BACKOFF_MS = 24L * 60L * 60L * 1000L
    }
}

// Decode failures persist their protocol code or exception class. Malformed payloads
// wait for a new revision. A missing key may arrive through the next authenticated bootstrap.
private val TRANSIENT_NOTE_FAILURES = setOf(
    "IOException", "SocketTimeoutException", "UnknownHostException", "ConnectException",
    "client_blob_unavailable", "service_unavailable", "sync_timeout"
)

internal fun hasPendingSyncV3NoteRecovery(db: SupportSQLiteDatabase, scope: String): Boolean {
    // These tables are installed together when the first v3 runtime opens.
    val installed = db.query(
        "SELECT 1 FROM sqlite_master WHERE type='table' AND name='sync3_quarantine'"
    ).use { it.moveToFirst() }
    if (!installed) return false
    val pending = db.query(
        """SELECT 1 FROM syncv3_meta WHERE scope=? AND needsBootstrap!=0
           UNION ALL SELECT 1 FROM syncv3_pending_body WHERE scope=? LIMIT 1""",
        arrayOf(scope, scope)
    ).use { it.moveToFirst() }
    if (pending) return true
    return db.query("SELECT reason FROM sync3_quarantine WHERE scope=? AND entityType='note'",
        arrayOf(scope)).use { rows ->
        while (rows.moveToNext()) {
            val reason = rows.getString(0)
            if (reason == "client_key_unavailable" || reason in TRANSIENT_NOTE_FAILURES) return@use true
        }
        false
    }
}

internal fun pendingSyncV3NoteIds(db: SupportSQLiteDatabase): Set<String> {
    val exists = db.query(
        "SELECT 1 FROM sqlite_master WHERE type='table' AND name='syncv3_pending_body' LIMIT 1"
    ).use { it.moveToFirst() }
    if (!exists) return emptySet()
    return db.query("SELECT DISTINCT noteId FROM syncv3_pending_body").use { rows ->
        buildSet {
            while (rows.moveToNext()) add(rows.getString(0))
        }
    }
}

internal fun SupportSQLiteDatabase.v3Rows(query: String, vararg args: Any): List<JSONObject> =
    query(query, args).use { rows ->
        buildList {
            while (rows.moveToNext()) {
                add(JSONObject().apply {
                    for (i in 0 until rows.columnCount) put(rows.getColumnName(i), when (rows.getType(i)) {
                        Cursor.FIELD_TYPE_NULL -> JSONObject.NULL
                        Cursor.FIELD_TYPE_INTEGER -> rows.getLong(i)
                        Cursor.FIELD_TYPE_FLOAT -> rows.getDouble(i)
                        else -> rows.getString(i)
                    })
                })
            }
        }
    }

internal fun JSONObject.stringOrNull(key: String): String? = opt(key) as? String
internal fun JSONObject.flag(key: String): Boolean = optBoolean(key) || optLong(key) == 1L
internal fun stampTime(value: String): Long = value.take(13).toLongOrNull() ?: 0

internal fun hasAdoptedCleanLibrary(db: SupportSQLiteDatabase, scope: String, library: String): Boolean =
    db.query("""SELECT 1 FROM syncv3_cursor c WHERE c.scope=? AND c.library=? AND c.seq!=''
        AND NOT EXISTS (SELECT 1 FROM syncv3_meta WHERE scope=c.scope AND needsBootstrap!=0)
        AND NOT EXISTS (SELECT 1 FROM sync3_quarantine WHERE scope=c.scope)
        AND NOT EXISTS (SELECT 1 FROM sync3_publish_quarantine WHERE scope=c.scope)
        AND NOT EXISTS (SELECT 1 FROM syncv3_pending_body WHERE scope=c.scope)
        AND NOT EXISTS (SELECT 1 FROM syncv3_rebase WHERE scope=c.scope AND droppedToken IS NOT NULL)
        AND NOT EXISTS (SELECT 1 FROM syncv3_pending_hlc WHERE scope=c.scope)""",
        arrayOf(scope, library)).use { it.moveToFirst() } &&
        SyncV3LegacyNotes.fromLocal(db).keys.all { id ->
            db.query("""SELECT 1 FROM syncv3_entity WHERE scope=? AND type='note' AND id=?
                    AND revision!='0' AND conflict=0 AND baseline IS NOT NULL""",
                arrayOf(scope, id)).use { it.moveToFirst() }
        }


internal fun JSONObject.syncV3AttachmentLocator(): String? =
    stringOrNull("manifestCid") ?: stringOrNull("legacyCarrierId")?.let { "legacy:$it:" + getString("assetId") }


// The V2 archive also accepts linked files, HTML images and longer storage keys.
internal fun syncV3AssetKeys(text: String): Set<String> =
    NoteAssetSyncPayload.referencedStorageKeys(text) + SyncV2BodyRepository.assetKeys(text)

// SyncV2PhoneApply creates a synthetic digest while only the control row exists.
// It is not a body revision. Never ignore a registered real digest or a tombstone.
private val V2_ASSET_PLACEHOLDER = Regex("syncv2:[0-9a-f]{64}")
internal fun JSONObject.syncV3MatchesAsset(digest: String, size: Long): Boolean {
    val hash = stringOrNull("sha256") ?: return true
    val bytes = optLong("byteCount", size)
    return !flag("deleted") && (hash == digest && bytes == size || bytes == 0L && V2_ASSET_PLACEHOLDER.matches(hash))
}

internal fun SupportSQLiteDatabase.syncV3MayPublishAsset(key: String, revision: BookPackageFiles.Revision): Boolean {
    val source = SyncV2NoteAssetNames.metadataSource(this)
    return v3Rows("SELECT sha256,byteCount,deleted FROM $source WHERE storageKey=?", key)
        .all { it.syncV3MatchesAsset(revision.sha256, revision.bytes) }
}

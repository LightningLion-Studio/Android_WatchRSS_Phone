package com.lightningstudio.watchrss.phone.syncv3

import android.database.Cursor
import androidx.sqlite.db.SupportSQLiteDatabase
import com.lightningstudio.watchrss.phone.data.db.PhoneCompanionDatabase
import com.lightningstudio.watchrss.phone.syncv2.SyncV2PhoneProduct
import org.json.JSONObject

/** Account-scoped wire state and the existing Room business tables share a write transaction. */
internal class SyncV3RoomStore(
    private val room: PhoneCompanionDatabase,
    private val scope: String,
    keys: SyncV3Keys,
    device: String,
    private val check: () -> Unit,
    private val diagnostic: (String) -> Unit = {},
    private val readBlob: (String) -> ByteArray? = { null }
) : SyncV3Store {
    private val db get() = room.openHelper.writableDatabase
    private val model = SyncV3RoomModel(room, keys, device)
    private val markdown = mutableMapOf<String, String>()
    private val assets = mutableMapOf<String, SyncV3RoomModel.DownloadedAsset>()

    init {
        transaction {
            db.execSQL("""CREATE TABLE IF NOT EXISTS syncv3_rebase (
                scope TEXT NOT NULL, type TEXT NOT NULL, id TEXT NOT NULL, droppedToken TEXT,
                PRIMARY KEY(scope,type,id))""")
            db.execSQL("CREATE TABLE IF NOT EXISTS syncv3_cursor (scope TEXT PRIMARY KEY, library TEXT NOT NULL, seq TEXT NOT NULL)")
            db.execSQL("""CREATE TABLE IF NOT EXISTS syncv3_entity (
                scope TEXT NOT NULL, type TEXT NOT NULL, id TEXT NOT NULL, revision TEXT NOT NULL,
                hlc TEXT NOT NULL, payload TEXT NOT NULL, deleted INTEGER NOT NULL,
                baseline TEXT, conflict INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(scope,type,id))""")
        }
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

    fun entities(): List<SyncV3Entity> = transaction { saved().values.map { it.entity } }
    fun migrationIntents(head: SyncV2PhoneProduct.V3FenceHead? = null): List<SyncV3Intent> =
        transaction { model.capture(emptyMap(), fence = head) }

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
        val scrubbed = old.mapValues { (_, saved) ->
            val p = saved.entity.payload.copyJson()
            for (field in listOf("legacyBody", "legacyCarrierIds", "coverCid", "bodyManifestCid", "catalogCid",
                "privateHistoryHeadCid", "contentCid")) p.remove(field)
            for (attachment in p.optJSONArray("attachments")?.objects().orEmpty()) {
                attachment.remove("legacyCarrierId")
                attachment.remove("manifestCid")
            }
            saved.entity.copy(version = "0", payload = p)
        }
        val local = model.capture(scrubbed).associateBy { it.entity.key }
        for ((key, oldRow) in old) {
            val pending = dirty(prior[key], oldRow)
            save(scrubbed.getValue(key), local[key]?.localToken.takeUnless { pending }, oldRow.conflict)
            if (pending && key.type in setOf("book", "note")) {
                db.execSQL("INSERT OR IGNORE INTO syncv3_rebase VALUES(?,?,?,NULL)", arrayOf(scope, key.type, key.id))
            }
        }
        db.execSQL("DELETE FROM syncv3_cursor WHERE scope=?", arrayOf(scope))
    }

    override fun adopt(
        library: String, after: String, entities: List<SyncV3Entity>, union: Boolean, writable: Boolean
    ) = applyPage(library, after, entities, snapshot = !union, writable = writable)

    override fun apply(library: String, after: String, entities: List<SyncV3Entity>) {
        applyPage(library, after, entities, snapshot = false, writable = true)
    }

    private fun applyPage(
        library: String, after: String, entities: List<SyncV3Entity>, snapshot: Boolean, writable: Boolean
    ): Boolean = transaction {
        val active = adoptionRecord()
        if (active != null && active.library != library) throw SyncV3Error("library_changed")
        if (entities.isEmpty() && !snapshot) {
            writeCursor(library, after)
            return@transaction true
        }
        val before = saved()
        val initial = active?.after.isNullOrEmpty()
        var deferred = false
        val local = model.capture(before.mapValues { it.value.entity }).associateBy { it.entity.key }
        val changed = mutableSetOf<SyncV3EntityKey>()
        val effective = before.mapValuesTo(linkedMapOf()) { it.value.entity }
        if (snapshot) {
            val present = entities.mapTo(hashSetOf()) { it.key }
            for ((key, old) in before) {
                if (key !in present && !dirty(local[key], old)) {
                    model.remove(old.entity, effective)
                    // Remember the pruned local footprint so it cannot be uploaded as a
                    // new tombstone on the next round.
                    effective[key] = old.entity.copy(version = "0", deleted = true)
                    changed.add(key)
                }
            }
        }
        for (entity in entities.sortedBy { it.key.order }) {
            val key = entity.key
            val prior = before[key]
            if (!snapshot && effective[key]?.let { revision(entity) <= revision(it) } == true) continue
            if (model.ownerDeleted(entity, effective)) continue
            val candidate = local[key]
            val localHash = if (initial && key.type == "note") model.unsyncedNoteHash(key.id) else null
            val localNote = candidate?.entity?.payload
            val remote = entity.payload
            val divergentNote = localHash != null && localNote != null && (
                entity.deleted || localHash != remote.stringOrNull("contentSha256") ||
                    localNote.optString("title") != remote.optString("title") ||
                    localNote.stringOrNull("folderId") != remote.stringOrNull("folderId") ||
                    localNote.flag("pinned") != remote.flag("pinned")
                )
            if (divergentNote && !writable) {
                deferred = true
                continue
            }
            if (divergentNote) {
                val copyId = syncV3ConflictId(candidate, witness = candidate.localToken)
                val copyKey = key.copy(id = copyId)
                val body = model.noteMarkdown(key.id)
                val hash = v3Cid(body.toByteArray(Charsets.UTF_8))
                rememberNote(hash, body)
                val copy = candidate.entity.payload.copyJson().put("noteId", copyId)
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
            if (preserve) continue
            model.apply(entity, effective, markdown, assets)
            clearRebase(key)
            changed.add(key)
            effective[key] = entity
            save(entity, null)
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
        if (changed.isNotEmpty()) {
            val projected = model.capture(effective).associateBy { it.entity.key }
            for (key in changed) {
                val entity = effective[key] ?: continue
                save(entity, projected[key]?.localToken)
            }
        }
        // A deferred snapshot still owns the locators projected from it.
        // Keep its library identity without advancing the updates checkpoint.
        writeCursor(library, if (deferred) "" else after)
        !deferred
    }

    private fun writeCursor(library: String, after: String) =
        db.execSQL("INSERT OR REPLACE INTO syncv3_cursor VALUES(?,?,?)", arrayOf(scope, library, after))

    override fun pending(): List<SyncV3Intent> = transaction {
        val known = saved()
        val recovering = rebases()
        val captured = model.capture(known.mapValues { it.value.entity })
        val suppressedBooks = captured.asSequence()
            .filter { it.entity.key.type == "book" && it.localToken == recovering[it.entity.key] }
            .filter { known[it.entity.key]?.let { row -> !row.entity.deleted && row.entity.version != "0" } != true }
            .map { it.entity.key.id }
            .toSet()
        captured.mapNotNull { intent ->
            val key = intent.entity.key
            if (key.type == "book_progress" && key.id in suppressedBooks) null
            else if (!dirty(intent, known[key]) || intent.localToken == recovering[key]) null
            else intent.copy(rebasing = key in recovering)
        }
    }

    override fun dropMissingLocalBody(intent: SyncV3Intent) {
        if ((!intent.rebasing && intent.entity.key.type != "book") || intent.localToken == null) return
        val dropped = transaction {
            val key = intent.entity.key
            val known = saved().mapValues { it.value.entity }
            if (model.capture(known, key).singleOrNull()?.localToken != intent.localToken) {
                return@transaction false
            }
            db.execSQL("INSERT OR REPLACE INTO syncv3_rebase VALUES(?,?,?,?)",
                arrayOf(scope, key.type, key.id, intent.localToken))
            true
        }
        if (dropped) {
            val event = if (intent.rebasing) "sync_v3_rebase_dropped" else "sync_v3_missing_body_skipped"
            diagnostic("$event:${intent.entity.key.type}:client_blob_unavailable")
        }
    }

    private fun dirty(candidate: SyncV3Intent?, saved: Saved?): Boolean =
        candidate != null && (saved?.conflict == true || candidate.localToken != saved?.baseline) &&
            !(saved?.entity?.deleted == true && candidate.entity.key.type in OWNERS)

    override fun acknowledge(original: SyncV3Intent, uploaded: SyncV3Entity) = transaction {
        val rows = saved()
        val current = rows.mapValues { it.value.entity }
        val captured = model.capture(current, uploaded.key).singleOrNull()
        // WorkManager submits a CAS against the wire state. It may run after a local rename.
        val matches = if (original.localToken != null) captured?.localToken == original.localToken
            else !dirty(captured, rows[uploaded.key])
        if (matches || uploaded.deleted && uploaded.key.type in OWNERS) {
            model.apply(uploaded, current, markdown, assets)
            val baseline = model.capture(current + (uploaded.key to uploaded), uploaded.key).singleOrNull()
            save(uploaded, baseline?.localToken)
            clearRebase(uploaded.key)
        } else {
            // Acknowledge the uploaded version without covering a later edit.
            save(uploaded, rows[uploaded.key]?.baseline)
        }
        if (uploaded.deleted) current.values.filter {
            it.key.type != "note" && model.ownedBy(it, uploaded)
        }.forEach { delete(it.key) }
    }

    override fun saveConflictCopy(intent: SyncV3Intent) = transaction {
        val current = saved().mapValues { it.value.entity }
        saveConflictCopy(intent.entity, current)
    }

    private fun saveConflictCopy(entity: SyncV3Entity, current: Map<SyncV3EntityKey, SyncV3Entity>) {
        if (current[entity.key] == null) {
            model.apply(entity, current, markdown, assets)
            save(entity, null, conflict = true)
        }
    }

    fun isCurrent(intent: SyncV3Intent): Boolean = transaction {
        val known = saved().mapValues { it.value.entity }
        model.capture(known, intent.entity.key).singleOrNull()?.localToken == intent.localToken
    }

    fun hasNote(hash: String) = hash in markdown

    fun hasAsset(cid: String) = cid in assets
    fun rememberAsset(cid: String, asset: SyncV3RoomModel.DownloadedAsset) { assets[cid] = asset }

    fun rememberNote(hash: String, value: String) { markdown[hash] = value }
    override fun blob(cid: String): ByteArray? = readBlob(cid)
    override fun itemTimes(channelId: String): Map<String, Long> = transaction {
        model.itemTimes(saved().values.map { it.entity }, channelId)
    }

    private fun clearRebase(key: SyncV3EntityKey) =
        db.execSQL("DELETE FROM syncv3_rebase WHERE scope=? AND type=? AND id=?", arrayOf(scope, key.type, key.id))

    private fun delete(key: SyncV3EntityKey) {
        clearRebase(key)
        db.execSQL("DELETE FROM syncv3_entity WHERE scope=? AND type=? AND id=?", arrayOf(scope, key.type, key.id))
    }

    private fun save(entity: SyncV3Entity, baseline: String?, conflict: Boolean = false) {
        db.execSQL("INSERT OR REPLACE INTO syncv3_entity VALUES(?,?,?,?,?,?,?,?,?)",
            arrayOf<Any?>(scope, entity.key.type, entity.key.id, entity.version, entity.hlc,
                entity.payload.toString(), entity.deleted, baseline, conflict))
    }

    private fun revision(entity: SyncV3Entity) = com.lightningstudio.watchrss.phone.syncv2.SyncV2Codec.d64(entity.version)

    companion object {
        private val OWNERS = setOf("book", "channel", "folder")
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

package com.lightningstudio.watchrss.phone.syncv2

import androidx.sqlite.db.SupportSQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONException

/** One rejected action per scope. All copied journal entries remain bound to their original OID. */
internal class SyncV2RejectedChoiceObjects(
    private val projection: SyncV2Projection,
    private val identity: SyncV2Identity,
    private val clock: () -> Long,
) {
    private val db get() = projection.accountDatabase
    private val scope get() = projection.scope

    fun clear() = clear(db, scope)
    fun purge() = purge(db, clock())

    /** Called inside the same writer that discards the rejected action. */
    fun replace(actionId: String) {
        clear()
        val expires = clock() + ttlMillis
        db.compileStatement("INSERT OR REPLACE INTO $table VALUES(?,?,?,?,?,?)").use { insert ->
            db.controlQuery(
                """SELECT object.oid, object.body, transfer.body
                   FROM syncv2_p5_objects object JOIN syncv2_p5_objects transfer
                     ON transfer.scope=object.scope AND transfer.action_id=object.action_id
                    AND transfer.oid=(CASE WHEN object.oid LIKE 'state-refs:%'
                         THEN 'state-ref/' ELSE 'upload/' END) || object.oid
                   WHERE object.scope=? AND object.action_id=?
                     AND (object.oid LIKE 'meta:%' OR object.oid LIKE 'state:%' OR object.oid LIKE 'state-refs:%')""",
                arrayOf(scope, actionId)
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val oid = cursor.getString(0)
                    val bytes = cursor.getBlob(1)
                    val checkpoint = cursor.getBlob(2)
                    if (!confirmed(oid, bytes.size, checkpoint)) continue
                    val lookup = readCache {
                        if (oid.startsWith("state-refs:")) {
                            SyncV2Wire.oid(oid, "state-refs")
                        } else {
                            val header = SyncV2Envelope.header(bytes)
                            objectKey(header.getString("type"), header.getLong("keyVersion"), header.getString("opaqueContentId"))
                        }
                    } ?: continue
                    insert.bindString(1, scope)
                    insert.bindString(2, lookup)
                    insert.bindString(3, oid)
                    insert.bindBlob(4, bytes)
                    insert.bindBlob(5, checkpoint)
                    insert.bindLong(6, expires)
                    insert.executeInsert()
                }
            }
        }
    }

    inner class Plan(private val version: Long, private val signer: SyncV2Signing, private val contentKey: () -> ByteArray) {
        private val available = db.controlQuery(
            "SELECT lookup FROM $table WHERE scope=? AND expires_at>?", arrayOf(scope, clock().toString())
        ).use { cursor -> buildSet { while (cursor.moveToNext()) add(cursor.getString(0)) } }
        private val checkpoints = mutableMapOf<String, ByteArray>()

        fun seal(type: String, canonical: ByteArray): Pair<String, ByteArray> {
            if (available.isNotEmpty()) {
                // opaque() binds the SHA-256 of the canonical bytes to this scope and type.
                val hit = find(objectKey(type, version, identity.opaque(type, canonical)))
                if (hit != null && hit.oid.startsWith("$type:")) {
                    val key = contentKey()
                    val matches = readCache {
                        SyncV2Envelope.open(identity, key, hit.oid, hit.bytes, version).contentEquals(canonical)
                    } == true
                    if (matches) {
                        checkpoints["upload/${hit.oid}"] = hit.checkpoint
                        return hit.oid to hit.bytes
                    }
                }
            }
            val sealed = SyncV2Envelope.seal(identity, contentKey(), version, type, canonical)
            return sealed.oid to sealed.bytes
        }

        fun refs(stateOid: String, segments: JSONArray, objects: MutableMap<String, ByteArray>): JSONObject {
            // Signed refs have a deterministic OID. Match the entire signed object so a
            // segment carried from another author cannot supply this device's registration.
            val signed = SyncV2Index.refs(identity, signer, stateOid, segments)
            val canonical = SyncV2Codec.utf8(SyncV2Codec.canonical(signed))
            val oid = "state-refs:sha256:${SyncV2Codec.hex(SyncV2Codec.sha(canonical))}"
            val hit = find(oid)
            if (hit != null && hit.oid == oid && hit.bytes.contentEquals(canonical)) {
                objects[oid] = hit.bytes
                checkpoints["state-ref/$oid"] = hit.checkpoint
            } else {
                objects[oid] = canonical
            }
            return signed
        }

        fun stage(objects: MutableMap<String, ByteArray>, inheritedFromCloud: Set<String>) {
            for ((key, checkpoint) in checkpoints) {
                val oid = key.substringAfter('/')
                if (oid !in inheritedFromCloud && objects.containsKey(oid)) objects[key] = checkpoint
            }
        }

        private fun find(lookup: String): Entry? {
            if (lookup !in available) return null
            return db.controlQuery(
                "SELECT oid, body, checkpoint FROM $table WHERE scope=? AND lookup=? AND expires_at>?",
                arrayOf(scope, lookup, clock().toString())
            ).use { cursor ->
                if (cursor.moveToFirst()) Entry(cursor.getString(0), cursor.getBlob(1), cursor.getBlob(2))
                else null
            }?.takeIf { confirmed(it.oid, it.bytes.size, it.checkpoint) }
        }
    }

    private fun confirmed(oid: String, size: Int, checkpoint: ByteArray): Boolean = readCache {
        val progress = projection.accountOpen("transfer", checkpoint)
        progress.getString("oid") == oid && (oid.startsWith("state-refs:") ||
            progress.optBoolean("completed") && progress.getInt("totalBytes") == size &&
            progress.getInt("durableOffset") == size)
    } == true

    private data class Entry(val oid: String, val bytes: ByteArray, val checkpoint: ByteArray)

    private fun objectKey(type: String, version: Long, hash: String) = "$type/$version/$hash"

    // Old or damaged optional cache entries are misses. Database failures still propagate.
    private inline fun <T> readCache(read: () -> T?): T? = try {
        read()
    } catch (_: SyncV2ProtocolError) {
        null
    } catch (_: JSONException) {
        null
    }

    companion object {
        const val table = "syncv2_p5_rejected_objects"
        private const val ttlMillis = 24 * 60 * 60 * 1000L
        const val schema = """CREATE TABLE IF NOT EXISTS $table(
            scope TEXT NOT NULL, lookup TEXT NOT NULL, oid TEXT NOT NULL, body BLOB NOT NULL,
            checkpoint BLOB NOT NULL, expires_at INTEGER NOT NULL, PRIMARY KEY(scope, lookup))"""
        const val expiryIndex = "CREATE INDEX IF NOT EXISTS ${table}_expiry ON $table(expires_at)"

        fun clear(db: SupportSQLiteDatabase, scope: String) =
            db.execSQL("DELETE FROM $table WHERE scope=?", arrayOf(scope))

        fun clearAccount(db: SupportSQLiteDatabase, accountId: String) {
            if (exists(db)) db.execSQL(
                "DELETE FROM $table WHERE scope IN (SELECT scope FROM syncv2_state WHERE account_id=?)",
                arrayOf(accountId)
            )
        }

        fun purge(db: SupportSQLiteDatabase, now: Long = System.currentTimeMillis()) {
            if (exists(db)) db.execSQL("DELETE FROM $table WHERE expires_at<=? OR expires_at>?", arrayOf(now, now + ttlMillis))
        }

        private fun exists(db: SupportSQLiteDatabase) =
            db.controlQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?", arrayOf(table)).use { it.moveToFirst() }
    }
}

package com.lightningstudio.watchrss.phone.syncv3

import com.lightningstudio.watchrss.phone.syncv2.SyncV2Codec
import org.json.JSONArray
import org.json.JSONObject


internal data class SyncV3EntityKey(val type: String, val id: String) {
    val order get() = when (type) {
        "folder", "book", "channel" -> 0
        else -> 1
    }
}

internal data class SyncV3Entity(
    val key: SyncV3EntityKey, val version: String, val hlc: String, val payload: JSONObject,
    val deleted: Boolean = payload.optBoolean("deleted")
)

internal data class SyncV3Intent(
    val entity: SyncV3Entity, val expectedVersion: String,
    val references: List<String> = emptyList(), val legacyCarriers: List<String> = emptyList(),
    val localToken: String? = null, val rebasing: Boolean = false
) {
    fun write(codec: SyncV3OpCodec, keyVersion: Long): JSONObject = codec.seal(
        entity.key.type, entity.key.id, keyVersion, entity.hlc, entity.payload, entity.deleted
    ).put("expectedVersion", expectedVersion).put("deleted", entity.deleted)
        .put("referencedCids", JSONArray(if (entity.deleted) emptyList() else references.distinct().sorted()))
        .put("legacyCarrierIds", JSONArray(if (entity.deleted) emptyList() else legacyCarriers.distinct().sorted()))
}

internal class SyncV3MissingLocalBody : IllegalStateException("client_blob_unavailable")

/** The business store owns the transaction between projection, dirty intents, and the cursor. */
internal interface SyncV3Store {
    data class Cursor(val library: String, val after: String)
    fun cursor(): Cursor?
    fun observedLibrary(): String? = cursor()?.library
    /** Drop remote-origin carrier pointers and preserve local edits when the scope changes. */
    fun invalidateLibrary()
    /** Replace the remote projection, prune synced rows in head mode, and preserve dirty rows. */
    fun adopt(library: String, after: String, entities: List<SyncV3Entity>, union: Boolean, writable: Boolean = true): Boolean
    /** Apply the page and its cursor atomically, including owner tombstone cascades. */
    fun apply(library: String, after: String, entities: List<SyncV3Entity>)
    /** Capture immutable intents with their local edit revisions. */
    fun pending(): List<SyncV3Intent>
    /** Stop retrying a captured edit whose body cannot be rebuilt after a library change. */
    fun dropMissingLocalBody(intent: SyncV3Intent)
    /** Acknowledge only the captured edit, preserving later local edits. */
    fun acknowledge(original: SyncV3Intent, uploaded: SyncV3Entity)
    fun saveConflictCopy(intent: SyncV3Intent)
    fun blob(cid: String): ByteArray?
    fun itemTimes(channelId: String): Map<String, Long>
}

internal class SyncV3Engine(
    private val http: SyncV3Http, private val codec: SyncV3OpCodec, private val store: SyncV3Store,
    private val manifestReader: ((ByteArray) -> JSONObject)? = null,
    private val prepareIncoming: suspend (String, List<SyncV3Entity>) -> Unit = { _, _ -> },
    private val prepareOutgoing: suspend (String, Long, SyncV3Intent) -> SyncV3Intent = { _, _, intent -> intent }
) {
    fun decode(envelope: JSONObject): SyncV3Entity {
        val key = SyncV3EntityKey(envelope.getString("entityType"), envelope.getString("entityId"))
        return SyncV3Entity(key, envelope.getString("revision"), envelope.getString("hlc"),
            codec.open(envelope), envelope.getBoolean("deleted"))
    }

    suspend fun snapshot(library: String): Pair<String, List<SyncV3Entity>> {
        var token: String? = null
        var after: String? = null
        val entities = mutableListOf<SyncV3Entity>()
        do {
            val page = http.bootstrap(library, token, after)
            checkLibrary(page, library)
            val snapshot = page.getString("snapshotSeq")
            if (after != null && after != snapshot) throw SyncV3Error("client_response_invalid")
            entities.addAll(page.getJSONArray("entities").objects().map(::decode))
            val more = page.getBoolean("hasMore")
            val next = if (more) page.getString("nextCursor") else null
            if (more && (next.isNullOrEmpty() || next == token)) throw SyncV3Error("client_response_invalid")
            token = next
            after = snapshot
        } while (token != null)
        return requireNotNull(after) to entities
    }

    suspend fun round(status: JSONObject): Boolean {
        http.observeStatus(status)
        val library = status.getString("libraryId")
        val keyVersion = status.getLong("activeKeyVersion")
        try {
            val observed = store.observedLibrary()
            if (observed != null && observed != library) {
                http.clearDownloadUrlCache()
                store.invalidateLibrary()
            }
            if (store.cursor() == null && !adopt(library, status)) return false
            try {
                pull(library)
            } catch (error: SyncV3HttpError) {
                if (error.status != 410) throw error
                if (!adopt(library, status)) return false
                pull(library)
            }
            if (status.getBoolean("writable")) {
                val intents = store.pending().sortedBy { it.entity.key.order }
                val skippedBooks = mutableSetOf<String>()
                for (intent in intents) {
                    if (intent.entity.key.type == "book_progress" && intent.entity.key.id in skippedBooks) {
                        continue
                    }
                    val prepared = try {
                        prepareOutgoing(library, keyVersion, intent)
                    } catch (_: SyncV3MissingLocalBody) {
                        if (intent.entity.key.type == "book") skippedBooks.add(intent.entity.key.id)
                        store.dropMissingLocalBody(intent)
                        continue
                    }
                    submit(library, keyVersion, prepared)
                }
            }
        } catch (error: SyncV3HttpError) {
            if (error.code == "library_changed") {
                http.clearDownloadUrlCache()
                store.invalidateLibrary()
            }
            throw error
        }
        return true
    }

    private suspend fun adopt(library: String, status: JSONObject): Boolean {
        val (after, entities) = snapshot(library)
        prepareIncoming(library, entities)
        return store.adopt(library, after, entities,
            union = status.optJSONObject("migration")?.optString("adoptMode") == "union",
            writable = status.getBoolean("writable"))
    }

    private suspend fun pull(library: String) {
        var after = checkNotNull(store.cursor()).after
        do {
            val page = http.updates(library, after)
            checkLibrary(page, library)
            val next = page.getString("nextAfter")
            val more = page.getBoolean("hasMore")
            if (SyncV2Codec.d64(next) < SyncV2Codec.d64(after) || (more && next == after))
                throw SyncV3Error("client_response_invalid")
            val entities = page.getJSONArray("ops").objects().map(::decode)
            prepareIncoming(library, entities)
            store.apply(library, next, entities.sortedBy { it.key.order })
            after = next
        } while (more)
    }

    suspend fun submit(library: String, keyVersion: Long, original: SyncV3Intent) {
        var intent = original
        repeat(4) {
            refreshBlobs(library, intent.references)
            val op = intent.write(codec, keyVersion)
            val response = try {
                http.ops(library, listOf(op))
            } catch (error: SyncV3HttpError) {
                if (error.code != "blob_missing" || error.reason == "legacy_carrier") throw error
                val missing = error.details?.optJSONArray("missingCids")?.strings().orEmpty()
                if (missing.any { it !in intent.references }) throw SyncV3Error("client_response_invalid")
                refreshBlobs(library, intent.references, missing.toSet())
                http.ops(library, listOf(op))
            }
            val result = response.getJSONArray("results").objects().single()
            if (result.getString("opId") != op.getString("opId")) throw SyncV3Error("client_response_invalid")
            when (result.getString("status")) {
                "applied", "duplicate_applied" -> {
                    store.acknowledge(original, intent.entity.copy(version = result.getString("newVersion")))
                    return
                }
                "conflict" -> {
                    val revision = result.getString("currentVersion")
                    val envelope = result.optJSONObject("latestEntity")
                    if (envelope == null) {
                        if (revision != "0") throw SyncV3Error("client_response_invalid")
                        intent = intent.copy(expectedVersion = "0")
                        return@repeat
                    }
                    val remote = decode(envelope)
                    prepareIncoming(library, listOf(remote))
                    if (remote.key != original.entity.key || remote.version != revision) throw SyncV3Error("client_response_invalid")
                    if (remote.deleted && remote.key.type in setOf("book", "channel", "folder")) {
                        store.acknowledge(original, remote)
                        return
                    }
                    // The sparse registers lose redundant votes during normalization.
                    // Every CAS conflict starts again from the original local intent.
                    val local = original.entity
                    val resolution = SyncV3Merge.resolve(local.key.type, local.payload, remote.payload, local.hlc,
                        remote.hlc, syncV3ConflictId(original), if (local.key.type == "channel_cursor") store.itemTimes(local.key.id) else emptyMap())
                    resolution.copy?.let { copy ->
                        val key = local.key.copy(id = copy.getString("noteId"))
                        store.saveConflictCopy(intent.copy(entity = local.copy(key = key, version = "0", payload = copy),
                            expectedVersion = "0"))
                    }
                    val deleted = resolution.original.optBoolean("deleted", local.deleted)
                    if (deleted == remote.deleted &&
                        jsonBytes(resolution.original).contentEquals(jsonBytes(remote.payload))
                    ) {
                        store.acknowledge(original, remote)
                        return
                    }
                    val references = if (deleted) emptyList() else references(library, resolution.original)
                    val carriers = if (deleted) emptyList() else carriers(resolution.original)
                    intent = SyncV3Intent(local.copy(payload = resolution.original, hlc = maxOf(local.hlc, remote.hlc),
                        deleted = deleted), revision, references, carriers)
                }
                else -> throw SyncV3Error("client_response_invalid")
            }
        }
        throw SyncV3Error("client_conflict_retry")
    }

    private suspend fun refreshBlobs(library: String, references: List<String>, reportedMissing: Set<String> = emptySet()) {
        http.uploadBlobs(
            library = library,
            cids = references,
            forceUpload = reportedMissing,
            readBlob = store::blob
        )
    }

    internal suspend fun references(library: String, payload: JSONObject): List<String> {
        val fields = listOf("bodyManifestCid", "catalogCid", "privateHistoryHeadCid", "contentCid")
        val manifests = fields.mapNotNull { field -> payload.opt(field) as? String } +
            payload.optJSONArray("attachments")?.objects().orEmpty().mapNotNull { it.opt("manifestCid") as? String }
        val result = mutableSetOf<String>()
        for (cid in manifests) {
            result.add(cid)
            val bytes = store.blob(cid) ?: http.readBlob(library, cid)
            val reader = manifestReader ?: throw SyncV3Error("client_key_unavailable")
            result.addAll(reader(bytes).getJSONArray("segments").objects().map { it.getString("cid") })
        }
        (payload.opt("coverCid") as? String)?.let(result::add)
        return result.sorted()
    }

    internal fun carriers(payload: JSONObject) = (
        listOfNotNull(payload.optJSONObject("legacyBody")?.opt("carrierId") as? String) +
            payload.optJSONArray("attachments")?.objects().orEmpty().mapNotNull { it.opt("legacyCarrierId") as? String }
        ).distinct().sorted()

    private fun checkLibrary(message: JSONObject, library: String) {
        if (message.getString("libraryId") != library) throw SyncV3HttpError(409, "library_changed", null, null)
    }
}

internal fun syncV3ConflictId(intent: SyncV3Intent, witness: String? = null): String =
    java.util.UUID.nameUUIDFromBytes(jsonBytes(JSONArray(listOf(
        intent.entity.key.id, intent.entity.hlc, witness ?: intent.entity.payload
    )))).toString()

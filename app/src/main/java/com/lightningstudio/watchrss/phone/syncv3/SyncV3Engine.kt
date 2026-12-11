package com.lightningstudio.watchrss.phone.syncv3

import com.lightningstudio.watchrss.phone.syncv2.SyncV2Codec
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException


internal data class SyncV3EntityKey(val type: String, val id: String) {
    val order get() = when (type) {
        "folder", "book", "channel" -> 0
        else -> 1
    }
}

internal data class SyncV3Entity(
    val key: SyncV3EntityKey, val version: String, val hlc: String, val payload: JSONObject,
    val deleted: Boolean = payload.optBoolean("deleted"),
    val opId: String? = null
)

internal data class SyncV3Intent(
    val entity: SyncV3Entity, val expectedVersion: String,
    val references: List<String> = emptyList(), val legacyCarriers: List<String> = emptyList(),
    val localToken: String? = null, val rebasing: Boolean = false,
    // Local-only three-way merge input. Never include it in the encrypted payload.
    val noteBase: JSONObject? = null
) {
    fun write(codec: SyncV3OpCodec, keyVersion: Long): JSONObject {
        val payload = if (entity.deleted) compactTombstone(entity.key.type, entity.payload, entity.hlc) else entity.payload
        return codec.seal(
            entity.key.type, entity.key.id, keyVersion, entity.hlc, payload, entity.deleted
        ).put("expectedVersion", expectedVersion).put("deleted", entity.deleted)
            .put("referencedCids", JSONArray(if (entity.deleted) emptyList() else references.distinct().sorted()))
            .put("legacyCarrierIds", JSONArray(if (entity.deleted) emptyList() else legacyCarriers.distinct().sorted()))
    }
}

internal class SyncV3MissingLocalBody : IllegalStateException("client_blob_unavailable")
private class SyncV3SequenceRollbackException : IllegalStateException("client_sequence_rollback")

/** The business store owns the transaction between projection, dirty intents, and the cursor. */
internal interface SyncV3Store {
    data class Cursor(val library: String, val after: String)
    data class QuarantineRecord(
        val key: SyncV3EntityKey,
        val revision: String,
        val reason: String,
        val keyVersion: Long,
        val updatedAt: Long
    )
    fun cursor(): Cursor?
    fun observedLibrary(): String? = cursor()?.library
    /** Drop remote-origin carrier pointers and preserve local edits when the scope changes. */
    fun invalidateLibrary()
    /** Replace the remote projection, prune synced rows in head mode, and preserve dirty rows. */
    fun adopt(library: String, after: String, entities: List<SyncV3Entity>, union: Boolean, writable: Boolean = true): Boolean
    fun adopt(
        library: String,
        after: String,
        entities: List<SyncV3Entity>,
        union: Boolean,
        writable: Boolean,
        presentKeys: Set<SyncV3EntityKey>,
        rollback: Boolean
    ): Boolean = adopt(library, after, entities, union, writable)
    /** Apply the page and its cursor atomically, including owner tombstone cascades. */
    fun apply(library: String, after: String, entities: List<SyncV3Entity>)
    /** Capture immutable intents with their local edit revisions. */
    fun pending(): List<SyncV3Intent>
    /** Stop retrying a captured edit whose body cannot be rebuilt after a library change. */
    fun dropMissingLocalBody(intent: SyncV3Intent)
    fun recordNoteCommits(library: String, batch: List<Pair<SyncV3Intent, JSONObject>>) {}
    fun isOwnNoteCommit(library: String, remote: SyncV3Entity): Boolean = false
    /** Acknowledge only the captured edit, preserving later local edits. */
    fun acknowledge(original: SyncV3Intent, uploaded: SyncV3Entity)
    fun saveConflictCopy(intent: SyncV3Intent)
    fun blob(cid: String): ByteArray?
    fun itemTimes(channelId: String): Map<String, Long>
    fun quarantinePull(key: SyncV3EntityKey, revision: String, reason: String, keyVersion: Long = 0L) {}
    fun clearPullQuarantine(key: SyncV3EntityKey) {}
    fun pullQuarantined(): List<QuarantineRecord> = emptyList()
    fun releasePullQuarantineOnKeyRingChange(activeKeyVersion: Long, hasKey: (Long) -> Boolean): Boolean = false
    fun needsBootstrap(): Boolean = false
    fun shelvePublish(intent: SyncV3Intent, reason: String, keyVersion: Long = 0L) {}
    fun observeRemoteHlc(remoteHlc: String) {}
    fun observeServerTime(serverTimeMs: Long) {}
    fun nextHlc(): String? = null
    fun isNotePendingHydration(noteId: String): Boolean = false
    fun pendingHydrationNote(noteId: String): SyncV3Entity? = null
    fun pendingHydrationNotes(): List<SyncV3Entity> = emptyList()
    fun applyHydratedNote(entity: SyncV3Entity) {}
}

internal class SyncV3Engine(
    private val http: SyncV3Http, private val codec: SyncV3OpCodec, private val store: SyncV3Store,
    private val manifestReader: ((ByteArray) -> JSONObject)? = null,
    private val prepareIncoming: suspend (String, List<SyncV3Entity>) -> Unit = { _, _ -> },
    private val prepareOutgoing: suspend (String, Long, SyncV3Intent) -> SyncV3Intent = { _, _, intent -> intent },
    private val hydrateNote: (suspend (String, SyncV3Entity) -> Boolean)? = null,
    private val diagnostic: (String) -> Unit = {},
    private val canContinue: () -> Boolean = { true },
    private val uploadProgress: SyncV3UploadProgressTracker? = null,
    private val resolveUploadCardKeys: (SyncV3Intent) -> Set<String> = ::defaultSyncV3UploadCardKeys
) {
    private val skippedTypeCounts = mutableMapOf<String, Int>()
    fun skippedUnknownTypes(): Map<String, Int> = skippedTypeCounts.toMap()

    private data class DecodedBatch(
        val entities: List<SyncV3Entity>,
        val allKeys: Set<SyncV3EntityKey>
    )

    private data class SnapshotResult(
        val after: String,
        val entities: List<SyncV3Entity>,
        val presentKeys: Set<SyncV3EntityKey>
    )

    fun decode(envelope: JSONObject): SyncV3Entity {
        val key = SyncV3EntityKey(envelope.getString("entityType"), envelope.getString("entityId"))
        val envelopeDeleted = envelope.getBoolean("deleted")
        val payload = codec.open(envelope)
        val payloadDeleted = if (!payload.has("deleted")) {
            false
        } else {
            val raw = payload.opt("deleted")
            if (raw !is Boolean) throw SyncV3Error("client_envelope_deleted_mismatch")
            raw
        }
        if (envelopeDeleted != payloadDeleted) {
            throw SyncV3Error("client_envelope_deleted_mismatch")
        }
        val hlc = envelope.getString("hlc")
        store.observeRemoteHlc(hlc)
        return SyncV3Entity(key, envelope.getString("revision"), hlc, payload, envelopeDeleted, envelope.getString("opId"))
    }

    private fun decodeOrQuarantine(envelopes: List<JSONObject>, clearOnSuccess: Boolean = true): DecodedBatch {
        val decoded = mutableListOf<SyncV3Entity>()
        val allKeys = linkedSetOf<SyncV3EntityKey>()
        for (envelope in envelopes) {
            val rawType = envelope.optString("entityType")
            if (envelope.opt("entityType") is String && rawType.isNotEmpty() && !SyncV3Payload.supports(rawType)) {
                val count = skippedTypeCounts[rawType]
                if (count != null && count < Int.MAX_VALUE) skippedTypeCounts[rawType] = count + 1
                else if (count == null && skippedTypeCounts.size < 16) skippedTypeCounts[rawType] = 1
                continue
            }
            val rawId = envelope.optString("entityId")
            if (rawType.isNotEmpty() && rawId.isNotEmpty()) {
                allKeys.add(SyncV3EntityKey(rawType, rawId))
            }
            try {
                val entity = decode(envelope)
                if (clearOnSuccess) store.clearPullQuarantine(entity.key)
                decoded.add(entity)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                val type = rawType.ifEmpty { "unknown" }
                val id = rawId.ifEmpty { "unknown" }
                val revision = envelope.optString("revision", "0")
                val keyVersion = envelope.optLong("keyVersion", 0L)
                val reason = errorReason(error)
                store.quarantinePull(SyncV3EntityKey(type, id), revision, reason, keyVersion)
                diagnostic("sync_v3_pull_quarantined:$type:$reason")
            }
        }
        return DecodedBatch(decoded, allKeys)
    }

    suspend fun snapshot(library: String): Pair<String, List<SyncV3Entity>> {
        val result = snapshotWithKeys(library)
        return result.after to result.entities
    }

    private suspend fun snapshotWithKeys(library: String): SnapshotResult {
        var token: String? = null
        var after: String? = null
        val entities = mutableListOf<SyncV3Entity>()
        val presentKeys = linkedSetOf<SyncV3EntityKey>()
        do {
            val page = http.bootstrap(library, token, after)
            checkLibrary(page, library)
            val snapshot = page.getString("snapshotSeq")
            if (after != null && after != snapshot) throw SyncV3Error("client_response_invalid")
            val batch = decodeOrQuarantine(page.getJSONArray("entities").objects(), clearOnSuccess = false)
            entities.addAll(batch.entities)
            presentKeys.addAll(batch.allKeys)
            val more = page.getBoolean("hasMore")
            val next = if (more) page.getString("nextCursor") else null
            if (more && (next.isNullOrEmpty() || next == token)) throw SyncV3Error("client_response_invalid")
            token = next
            after = snapshot
        } while (token != null)
        return SnapshotResult(requireNotNull(after), entities, presentKeys)
    }

    suspend fun round(status: JSONObject): Boolean {
        http.observeStatus(status)
        status.optLong("serverTimeMs", 0L).takeIf { it > 0L }?.let(store::observeServerTime)
        val library = status.getString("libraryId")
        val keyVersion = status.getLong("activeKeyVersion")
        try {
            val observed = store.observedLibrary()
            if (observed != null && observed != library) {
                http.clearDownloadUrlCache()
                store.invalidateLibrary()
            }
            val keyRingReleased = store.releasePullQuarantineOnKeyRingChange(keyVersion, codec::hasKey)
            val needsBootstrap = store.needsBootstrap() || keyRingReleased
            val currentCursor = store.cursor()
            val statusHeadSeq = status.stringOrNull("headSeq")?.takeIf(String::isNotBlank)?.let(SyncV2Codec::d64)
            val statusRollback = currentCursor != null && statusHeadSeq != null &&
                statusHeadSeq < SyncV2Codec.d64(currentCursor.after)
            if (currentCursor == null || needsBootstrap || statusRollback) {
                if (statusRollback) diagnostic("sync_v3_sequence_rollback_rebootstrap")
                if (!adopt(library, status, rollback = statusRollback)) return false
            }
            try {
                pull(library)
            } catch (error: SyncV3HttpError) {
                if (error.status != 410) throw error
                if (!adopt(library, status, rollback = false)) return false
                pull(library)
            } catch (_: SyncV3SequenceRollbackException) {
                diagnostic("sync_v3_sequence_rollback_rebootstrap")
                if (!adopt(library, status, rollback = true)) return false
                pull(library)
            }
            hydratePending(library)
            if (status.getBoolean("writable")) {
                publishPending(library, keyVersion)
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

    private suspend fun adopt(library: String, status: JSONObject, rollback: Boolean = false): Boolean {
        val snap = snapshotWithKeys(library)
        val union = rollback || status.optJSONObject("migration")?.optString("adoptMode") == "union"
        val writable = status.getBoolean("writable")
        if (hydrateNote == null) {
            prepareIncoming(library, snap.entities)
            return store.adopt(
                library, snap.after, snap.entities,
                union = union, writable = writable, presentKeys = snap.presentKeys, rollback = rollback
            )
        }
        // P1-12: Commit metadata and cursor atomically first; hydrate note bodies/attachments afterwards.
        val adopted = store.adopt(
            library, snap.after, snap.entities,
            union = union, writable = writable, presentKeys = snap.presentKeys, rollback = rollback
        )
        if (adopted) hydratePending(library)
        return adopted
    }

    private suspend fun pull(library: String) {
        var after = checkNotNull(store.cursor()).after
        do {
            val page = http.updates(library, after)
            checkLibrary(page, library)
            val next = page.getString("nextAfter")
            val more = page.getBoolean("hasMore")
            val localSeq = SyncV2Codec.d64(after)
            val nextSeq = SyncV2Codec.d64(next)
            val headSeq = page.stringOrNull("headSeq")?.takeIf(String::isNotBlank)?.let(SyncV2Codec::d64)
            if (nextSeq < localSeq || (headSeq != null && headSeq < localSeq)) {
                throw SyncV3SequenceRollbackException()
            }
            if (more && next == after) throw SyncV3Error("client_response_invalid")
            val entities = decodeOrQuarantine(page.getJSONArray("ops").objects(), clearOnSuccess = true).entities
            if (hydrateNote == null) {
                prepareIncoming(library, entities)
                store.apply(library, next, entities.sortedBy { it.key.order })
            } else {
                store.apply(library, next, entities.sortedBy { it.key.order })
            }
            after = next
        } while (more)
    }

    private suspend fun hydratePending(library: String) {
        val hydrator = hydrateNote ?: return
        val pending = store.pendingHydrationNotes()
        for (note in pending) {
            try {
                if (hydrator(library, note)) {
                    store.applyHydratedNote(note)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: SyncV3HttpError) {
                if (error.code == "library_changed") throw error
                diagnostic("sync_v3_hydrate_deferred:${note.key.id}:${error.code}")
                if (isBatchRetryable(error)) break
            } catch (error: IOException) {
                diagnostic("sync_v3_hydrate_deferred:${note.key.id}:${errorReason(error)}")
                break
            } catch (error: Exception) {
                diagnostic("sync_v3_hydrate_deferred:${note.key.id}:${errorReason(error)}")
            }
        }
    }

    private fun trackUploadIntent(intent: SyncV3Intent, includeEmptyRefs: Boolean = false): String? {
        val tracker = uploadProgress ?: return null
        if (intent.entity.deleted) return null
        if (!includeEmptyRefs && intent.references.isEmpty()) return null
        val cardKeys = resolveUploadCardKeys(intent)
        if (cardKeys.isEmpty()) return null
        val itemId = syncV3UploadItemId(intent.entity.key)
        tracker.beginItem(itemId, cardKeys, intent.references.toSet())
        return itemId
    }

    private suspend fun publishPending(library: String, keyVersion: Long) {
        val intents = store.pending().sortedWith(
            compareBy<SyncV3Intent> { it.entity.key.order }
                .thenBy { if (SyncV3OpCodec.plane(it.entity.key.type) == "meta") 0 else 1 }
        )
        val skippedBooks = mutableSetOf<String>()
        var skipQuotaMeta = false
        val batch = mutableListOf<Pair<SyncV3Intent, JSONObject>>()
        var batchBytes = 10 // {"ops":[]}
        var batchPlane: String? = null
        val roundTrackedIds = linkedSetOf<String>()

        suspend fun flushBatch() {
            if (batch.isEmpty()) return
            val plane = requireNotNull(batchPlane)
            val current = batch.toList()
            batch.clear()
            batchBytes = 10
            batchPlane = null
            val metaQuotaHit = submitBatch(library, keyVersion, current, plane, skippedBooks)
            if (metaQuotaHit) skipQuotaMeta = true
        }

        try {
            for (intent in intents) {
                val plane = SyncV3OpCodec.plane(intent.entity.key.type)
                if (skipQuotaMeta && !isQuotaExempt(intent)) continue
                if (intent.entity.key.type == "book_progress" && intent.entity.key.id in skippedBooks) {
                    continue
                }
                if (batchPlane != null && batchPlane != plane) {
                    flushBatch()
                    if (skipQuotaMeta && !isQuotaExempt(intent)) continue
                }
                val needsBookRepack = !intent.entity.deleted &&
                    intent.entity.key.type == "book" &&
                    intent.entity.payload.isNull("legacyBody") &&
                    intent.entity.payload.isNull("bodyManifestCid")
                val preparingId = if (needsBookRepack) {
                    trackUploadIntent(intent, includeEmptyRefs = true)?.also(roundTrackedIds::add)
                } else {
                    null
                }
                val prepared = try {
                    prepareOutgoing(library, keyVersion, intent)
                } catch (_: SyncV3MissingLocalBody) {
                    preparingId?.let { uploadProgress?.clearItem(it) }
                    if (intent.entity.key.type == "book") skippedBooks.add(intent.entity.key.id)
                    store.dropMissingLocalBody(intent)
                    continue
                } catch (error: Exception) {
                    preparingId?.let { uploadProgress?.clearItem(it) }
                    observeClockSkew(error)
                    if (isQuotaExceeded(error)) {
                        if (!isQuotaExempt(intent)) skipQuotaMeta = true
                        diagnostic("sync_v3_publish_quota_skipped:${intent.entity.key.type}")
                        continue
                    }
                    if (isBatchRetryable(error)) throw error
                    if (isDeterministicPoisonPill(error)) {
                        if (intent.entity.key.type == "book") skippedBooks.add(intent.entity.key.id)
                        shelve(intent, error, keyVersion)
                        continue
                    }
                    throw error
                }
                val op = try {
                    prepared.write(codec, keyVersion)
                } catch (error: Exception) {
                    preparingId?.let { uploadProgress?.clearItem(it) }
                    if (isDeterministicPoisonPill(error)) {
                        if (intent.entity.key.type == "book") skippedBooks.add(intent.entity.key.id)
                        shelve(intent, error, keyVersion)
                        continue
                    }
                    throw error
                }
                val opBytes = jsonBytes(op).size
                if (10 + opBytes > V3_OP_BATCH_BYTES) {
                    preparingId?.let { uploadProgress?.clearItem(it) }
                    if (intent.entity.key.type == "book") skippedBooks.add(intent.entity.key.id)
                    shelve(intent, SyncV3Error("payload_too_large"), keyVersion)
                    continue
                }
                if (batch.size == V3_OP_BATCH_COUNT || (batch.isNotEmpty() && batchBytes + opBytes + 1 > V3_OP_BATCH_BYTES)) {
                    flushBatch()
                    if (skipQuotaMeta && !isQuotaExempt(intent)) {
                        preparingId?.let { uploadProgress?.clearItem(it) }
                        continue
                    }
                }
                if (preparingId != null && prepared.references.isEmpty()) {
                    uploadProgress?.clearItem(preparingId)
                }
                batchPlane = plane
                batchBytes += opBytes + if (batch.isEmpty()) 0 else 1
                batch.add(prepared to op)
            }
            flushBatch()
        } finally {
            uploadProgress?.clearItems(roundTrackedIds)
        }
    }

    private suspend fun submitBatch(
        library: String,
        keyVersion: Long,
        batch: List<Pair<SyncV3Intent, JSONObject>>,
        plane: String,
        skippedBooks: MutableSet<String>
    ): Boolean {
        val batchTrackedIds = linkedMapOf<SyncV3EntityKey, String>()
        for ((intent, _) in batch) {
            trackUploadIntent(intent)?.let { batchTrackedIds[intent.entity.key] = it }
        }
        try {
            val refs = batch.flatMap { if (it.first.entity.deleted) emptyList() else it.first.references }.distinct()
            if (refs.isNotEmpty()) {
                try {
                    refreshBlobs(library, refs)
                } catch (error: Exception) {
                    observeClockSkew(error)
                    if (isQuotaExceeded(error)) {
                        uploadProgress?.clearItems(batchTrackedIds.values)
                        batchTrackedIds.clear()
                        val exempt = batch.map { it.first }.filter(::isQuotaExempt)
                        if (exempt.isNotEmpty()) {
                            submitFallbackIndividually(library, keyVersion, exempt, plane, skippedBooks)
                        }
                        if (batch.any { !isQuotaExempt(it.first) }) {
                            diagnostic("sync_v3_publish_quota_skipped:meta_blobs")
                            return true
                        }
                        return false
                    }
                    if (isBatchRetryable(error)) throw error
                    if (batch.size > 1) {
                        uploadProgress?.clearItems(batchTrackedIds.values)
                        batchTrackedIds.clear()
                        return submitFallbackIndividually(library, keyVersion, batch.map { it.first }, plane, skippedBooks)
                    }
                    val single = batch.single().first
                    if (isDeterministicPoisonPill(error)) {
                        if (single.entity.key.type == "book") skippedBooks.add(single.entity.key.id)
                        shelve(single, error, keyVersion)
                        return false
                    }
                    throw error
                }
            }
            val ops = batch.map { it.second }
            store.recordNoteCommits(library, batch)
            val response = try {
                http.ops(library, ops)
            } catch (error: SyncV3HttpError) {
                observeClockSkew(error)
                if (error.code == "blob_missing" && error.reason != "legacy_carrier") {
                    val missing = error.details?.optJSONArray("missingCids")?.strings().orEmpty()
                    if (missing.any { it !in refs }) throw SyncV3Error("client_response_invalid")
                    refreshBlobs(library, refs, missing.toSet())
                    http.ops(library, ops)
                } else if (isQuotaExceeded(error)) {
                    uploadProgress?.clearItems(batchTrackedIds.values)
                    batchTrackedIds.clear()
                    val exempt = batch.map { it.first }.filter(::isQuotaExempt)
                    if (exempt.isNotEmpty() && batch.size > 1) {
                        submitFallbackIndividually(library, keyVersion, exempt, plane, skippedBooks)
                    }
                    if (batch.any { !isQuotaExempt(it.first) }) {
                        diagnostic("sync_v3_publish_quota_skipped:meta_ops")
                        return true
                    }
                    diagnostic("sync_v3_publish_quota_skipped:${batch.first().first.entity.key.type}")
                    return false
                } else if (isBatchRetryable(error)) {
                    throw error
                } else if (isDeterministicPoisonPill(error)) {
                    if (batch.size > 1) {
                        uploadProgress?.clearItems(batchTrackedIds.values)
                        batchTrackedIds.clear()
                        return submitFallbackIndividually(library, keyVersion, batch.map { it.first }, plane, skippedBooks)
                    }
                    val single = batch.single().first
                    if (single.entity.key.type == "book") skippedBooks.add(single.entity.key.id)
                    shelve(single, error, keyVersion)
                    return false
                } else {
                    throw error
                }
            }
            val results = response.getJSONArray("results").objects()
            if (results.size != batch.size) throw SyncV3Error("client_response_invalid")
            var metaQuotaHit = false
            for ((pair, result) in batch.zip(results)) {
                val (original, op) = pair
                if (result.getString("opId") != op.getString("opId")) throw SyncV3Error("client_response_invalid")
                when (result.getString("status")) {
                    "applied", "duplicate_applied" -> {
                        store.acknowledge(original, original.entity.copy(version = result.getString("newVersion")))
                        batchTrackedIds.remove(original.entity.key)?.let { uploadProgress?.clearItem(it) }
                    }
                    "conflict" -> {
                        batchTrackedIds.remove(original.entity.key)?.let { uploadProgress?.clearItem(it) }
                        try {
                            val next = resolveConflict(library, original, result) ?: continue
                            submit(library, keyVersion, next, original)
                        } catch (error: Exception) {
                            observeClockSkew(error)
                            if (isQuotaExceeded(error)) {
                                if (!isQuotaExempt(original)) {
                                    diagnostic("sync_v3_publish_quota_skipped:${original.entity.key.type}")
                                    metaQuotaHit = true
                                }
                                continue
                            }
                            if (isBatchRetryable(error)) throw error
                            if (isDeterministicPoisonPill(error)) {
                                if (original.entity.key.type == "book") skippedBooks.add(original.entity.key.id)
                                shelve(original, error, keyVersion)
                                continue
                            }
                            throw error
                        }
                    }
                    "error" -> {
                        batchTrackedIds.remove(original.entity.key)?.let { uploadProgress?.clearItem(it) }
                        val code = result.optString("code").ifEmpty { "invalid_request" }
                        val statusCode = result.optInt("statusCode", 400)
                        val err = SyncV3HttpError(statusCode, code, result.optJSONObject("details"), null)
                        observeClockSkew(err)
                        if (isQuotaExceeded(err)) {
                            if (!isQuotaExempt(original)) {
                                diagnostic("sync_v3_publish_quota_skipped:${original.entity.key.type}")
                                metaQuotaHit = true
                            }
                            continue
                        }
                        if (isBatchRetryable(err)) throw err
                        if (isDeterministicPoisonPill(err)) {
                            if (original.entity.key.type == "book") skippedBooks.add(original.entity.key.id)
                            shelve(original, err, keyVersion)
                            continue
                        }
                        throw err
                    }
                    else -> throw SyncV3Error("client_response_invalid")
                }
            }
            return metaQuotaHit
        } finally {
            uploadProgress?.clearItems(batchTrackedIds.values)
        }
    }

    private suspend fun submitFallbackIndividually(
        library: String,
        keyVersion: Long,
        intents: List<SyncV3Intent>,
        plane: String,
        skippedBooks: MutableSet<String>
    ): Boolean {
        var metaQuotaHit = false
        for (intent in intents) {
            if (metaQuotaHit && !isQuotaExempt(intent)) continue
            try {
                submit(library, keyVersion, intent)
            } catch (error: Exception) {
                observeClockSkew(error)
                if (isQuotaExceeded(error)) {
                    if (!isQuotaExempt(intent)) {
                        diagnostic("sync_v3_publish_quota_skipped:${intent.entity.key.type}")
                        metaQuotaHit = true
                    }
                    continue
                }
                if (isBatchRetryable(error)) throw error
                if (isDeterministicPoisonPill(error)) {
                    if (intent.entity.key.type == "book") skippedBooks.add(intent.entity.key.id)
                    shelve(intent, error, keyVersion)
                    continue
                }
                throw error
            }
        }
        return metaQuotaHit
    }

    suspend fun submit(library: String, keyVersion: Long, original: SyncV3Intent) {
        submit(library, keyVersion, original, original)
    }

    private suspend fun submit(
        library: String,
        keyVersion: Long,
        initial: SyncV3Intent,
        original: SyncV3Intent
    ) {
        var intent = initial
        var activeTrackedId: String? = null
        try {
            repeat(4) {
                val nextTrackedId = trackUploadIntent(intent)
                if (activeTrackedId != null && activeTrackedId != nextTrackedId) {
                    uploadProgress?.clearItem(activeTrackedId!!)
                }
                activeTrackedId = nextTrackedId
                refreshBlobs(library, intent.references)
                val op = intent.write(codec, keyVersion)
                store.recordNoteCommits(library, listOf(intent to op))
                val response = try {
                    http.ops(library, listOf(op))
                } catch (error: SyncV3HttpError) {
                    observeClockSkew(error)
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
                        val resolved = resolveConflict(library, original, result, intent.entity.payload) ?: return
                        intent = resolved
                    }
                    "error" -> {
                        val code = result.optString("code").ifEmpty { "invalid_request" }
                        val statusCode = result.optInt("statusCode", 400)
                        val err = SyncV3HttpError(statusCode, code, result.optJSONObject("details"), null)
                        observeClockSkew(err)
                        throw err
                    }
                    else -> throw SyncV3Error("client_response_invalid")
                }
            }
            throw SyncV3Error("client_conflict_retry")
        } finally {
            activeTrackedId?.let { uploadProgress?.clearItem(it) }
        }
    }

    private suspend fun resolveConflict(
        library: String,
        original: SyncV3Intent,
        result: JSONObject,
        attempted: JSONObject = original.entity.payload
    ): SyncV3Intent? {
        val local = original.entity
        // Recompute known registers from the original intent. Carry extensions learned on earlier retries.
        val base = if (attempted === local.payload) local.payload else
            SyncV3Payload.overlay(local.key.type, local.payload, attempted, local.payload, local.hlc)
        val revision = result.getString("currentVersion")
        val envelope = result.optJSONObject("latestEntity")
        if (envelope == null) {
            if (revision != "0") throw SyncV3Error("client_response_invalid")
            return original.copy(entity = local.copy(payload = base), expectedVersion = "0")
        }
        val remote = decode(envelope)
        prepareIncoming(library, listOf(remote))
        if (remote.key != original.entity.key || remote.version != revision) throw SyncV3Error("client_response_invalid")
        if (remote.deleted && remote.key.type in setOf("book", "channel", "folder")) {
            store.acknowledge(original, remote)
            return null
        }
        // The sparse registers lose redundant votes during normalization.
        // Every CAS conflict starts again from the original local intent.
        val resolution = SyncV3Merge.resolve(
            local.key.type, base, remote.payload, local.hlc,
            remote.hlc, syncV3ConflictId(original, witness = original.localToken),
            if (local.key.type == "channel_cursor") store.itemTimes(local.key.id) else emptyMap(),
            noteBase = if (local.key.type == "note" && store.isOwnNoteCommit(library, remote)) remote.payload
                else original.noteBase
        )
        val mergedHlc = store.nextHlc()?.let { maxOf(it, local.hlc, remote.hlc) } ?: maxOf(local.hlc, remote.hlc)
        resolution.copy?.let { copy ->
            val key = local.key.copy(id = copy.getString("noteId"))
            store.saveConflictCopy(
                original.copy(
                    entity = local.copy(key = key, version = "0", hlc = mergedHlc, payload = copy, deleted = false),
                    expectedVersion = "0"
                )
            )
        }
        val deleted = resolution.original.optBoolean("deleted", local.deleted)
        val finalPayload = if (deleted) compactTombstone(local.key.type, resolution.original, mergedHlc) else resolution.original
        if (deleted == remote.deleted &&
            jsonBytes(finalPayload).contentEquals(jsonBytes(remote.payload))
        ) {
            store.acknowledge(original, remote)
            return null
        }
        val references = if (deleted) emptyList() else references(library, finalPayload)
        val carriers = if (deleted) emptyList() else carriers(finalPayload)
        return SyncV3Intent(
            local.copy(payload = finalPayload, hlc = mergedHlc, deleted = deleted),
            revision, references, carriers
        )
    }

    private fun shelve(intent: SyncV3Intent, error: Throwable, keyVersion: Long) {
        val reason = errorReason(error)
        store.shelvePublish(intent, reason, keyVersion)
        diagnostic("sync_v3_publish_shelved:${intent.entity.key.type}:$reason")
    }

    private fun observeClockSkew(error: Throwable) {
        if (error is SyncV3HttpError && error.code == "clock_skew_exceeded") {
            error.details?.optLong("serverTimeMs", 0L)?.takeIf { it > 0L }?.let(store::observeServerTime)
        }
    }

    private fun isQuotaExceeded(error: Throwable): Boolean =
        error is SyncV3HttpError && (error.status == 507 || error.code == "quota_exceeded")

    private fun isQuotaExempt(intent: SyncV3Intent): Boolean =
        intent.entity.deleted || SyncV3OpCodec.plane(intent.entity.key.type) == "state"

    private fun isBatchRetryable(error: Throwable): Boolean = when (error) {
        is CancellationException -> true
        is IOException -> true
        is SyncV3Error -> error.code == "client_response_invalid"
        is SyncV3HttpError -> error.status >= 500 ||
            error.status in setOf(401, 402, 403, 404, 426, 429) ||
            error.code in setOf("library_changed", "device_revoked", "service_unavailable", "clock_skew_exceeded")
        else -> false
    }

    private fun isDeterministicPoisonPill(error: Throwable): Boolean = when (error) {
        is SyncV3HttpError -> error.code in setOf(
            "payload_too_large",
            "client_state_limit",
            "client_envelope_deleted_mismatch"
        )
        is SyncV3Error -> error.code in setOf(
            "payload_too_large",
            "client_state_limit",
            "client_envelope_deleted_mismatch",
            "client_canonical_invalid",
            "client_blob_unavailable"
        )
        is JSONException, is IllegalArgumentException -> true
        else -> false
    }

    private fun errorReason(error: Throwable): String = when (error) {
        is SyncV3Error -> error.code
        is SyncV3HttpError -> error.code
        else -> error.javaClass.simpleName.ifBlank { "unknown_error" }
    }

    private suspend fun refreshBlobs(library: String, references: List<String>, reportedMissing: Set<String> = emptySet()) {
        val uploaded = http.uploadBlobs(
            library = library,
            cids = references,
            forceUpload = reportedMissing,
            readBlob = store::blob,
            canContinue = canContinue,
            onBlobCompleted = { cid -> uploadProgress?.onCidCompleted(cid) }
        )
        if (!uploaded) throw CancellationException("sync_v3_upload_stopped")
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

internal fun syncV3ConflictId(intent: SyncV3Intent, witness: String? = null): String {
    val stableWitness = witness ?: intent.localToken
    val parts = if (stableWitness != null) {
        listOf(intent.entity.key.id, stableWitness)
    } else {
        listOf(intent.entity.key.id, intent.entity.hlc, intent.entity.payload)
    }
    return java.util.UUID.nameUUIDFromBytes(jsonBytes(JSONArray(parts))).toString()
}

package com.lightningstudio.watchrss.phone.syncv3

import com.lightningstudio.watchrss.phone.cloud.serverRequiresCloudClientUpgrade
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

internal class SyncV3Migration(
    private val http: SyncV3Http,
    private val engine: SyncV3Engine,
    private val codec: SyncV3OpCodec,
    private val input: Input,
    private val now: () -> Long = android.os.SystemClock::elapsedRealtime,
    private val diagnostic: (String) -> Unit = {},
    private val blob: (String) -> ByteArray? = { null },
    private val canContinue: () -> Boolean = { true }
) {
    /** Implemented by the phone business projection under its account and sync locks. */
    interface Input {
        fun sourceManifest(): SyncV3SourceManifest? = null
        suspend fun preCopy(library: String)
        /** Pull the fenced v2 head and include the current local dirty set in the projection. */
        suspend fun project(fence: JSONObject, version: Long): List<SyncV3Intent>
    }

    data class Admission(val enabled: Boolean, val hasKey: Boolean, val v2Idle: Boolean,
                         val charging: Boolean, val batteryPercent: Int) {
        val canDrive get() = enabled && hasKey && v2Idle && (charging || batteryPercent >= 20)
    }

    data class Lease(val library: String, val attempt: Int) {
        init { if (library.isBlank() || attempt <= 0) throw SyncV3Error("client_response_invalid") }
    }

    data class Outcome(val status: String, val retryMillis: Long? = null)

    suspend fun drive(admission: Admission, mode: String): Outcome {
        require(mode in setOf("head", "local"))
        if (!admission.canDrive) return Outcome("defer")
        val lease = http.beginMigration()
        val status = lease.getString("status")
        if (status == "already_active") return Outcome("active")
        if (status !in setOf("granted", "resumed")) return Outcome(status,
            lease.optLong("retryAfterMillis").takeIf { it > 0 })
        val library = lease.getString("libraryId")
        val binding = Lease(library, if (lease.has("attempt")) lease.getInt("attempt") else 1)
        val activationSent = AtomicBoolean(false)
        val fenced = AtomicBoolean(lease.optString("state") == "fenced")
        try {
            return coroutineScope {
                val heartbeat = launch {
                    while (true) {
                        delay(30_000)
                        http.heartbeat(binding, JSONObject().put("stage", if (fenced.get()) "fenced" else "precopy"))
                    }
                }
                try {
                    if (!fenced.get()) input.preCopy(library)
                    val resumedFence = fenced.get()
                    // The backend's fence operation is idempotent for the elected driver.
                    val frozen = http.fence(binding, mode)
                    fenced.set(true)
                    if (frozen.getString("libraryId") != library) throw SyncV3Error("library_changed")
                    val statusStarted = now()
                    val statusAfterFence = http.status(library)
                    if (syncV3Track(statusAfterFence) != SyncV3Track.FENCED ||
                        statusAfterFence.getString("libraryId") != library) throw SyncV3Error("library_changed")
                    // Both timestamps come from the backend. Charge the full status RTT conservatively.
                    val remaining = frozen.getLong("fenceDeadlineMs") - statusAfterFence.getLong("serverTimeMs") -
                        (now() - statusStarted)
                    if (remaining <= 0 || resumedFence && remaining < 60_000) throw SyncV3Error("fence_expired")
                    withTimeout(minOf(remaining, 300_000)) {
                        val version = statusAfterFence.getLong("activeKeyVersion")
                        if (!codec.hasKey(version)) throw SyncV3Error("client_key_unavailable")
                        val intents = input.project(frozen, version).sortedBy { it.entity.key.order }
                        val source = input.sourceManifest()
                        val proof = source?.verify(frozen, intents)
                        val manifest = if (mode == "head" && frozen.has("sourceManifestVersion")) {
                            if (frozen.getInt("sourceManifestVersion") != 1 || proof == null || !lease.has("attempt"))
                                throw SyncV3Error("client_migration_head_unavailable")
                            proof
                        } else null
                        val expected = import(binding, version, intents)
                        try {
                            activationSent.set(true)
                            val active = http.activate(binding, expected, manifest)
                            if (active.getString("status") != "active" || active.getString("libraryId") != library)
                                throw SyncV3Error("client_response_invalid")
                            return@withTimeout Outcome("active")
                        } catch (error: SyncV3HttpError) {
                            if (error.status in 400..499) activationSent.set(false)
                            // A moved V2 head invalidates this entire frozen plan. Re-elect on the next round.
                            throw error
                        }
                    }
                } finally {
                    heartbeat.cancel()
                }
            }
        } catch (error: Exception) {
            val reason = abortReason(error)
            diagnostic("sync_v3_migration_failed:fenced=${fenced.get()}:error=${error.javaClass.simpleName}:code=$reason")
            // The POST may have committed before the reply was lost. A fresh
            // status read on the next round resolves ambiguity without aborting it.
            if (!activationSent.get()) withContext(NonCancellable) {
                runCatching {
                    withTimeout(10_000) { http.abort(binding, reason) }
                }
            }
            if (error is CancellationException && error !is kotlinx.coroutines.TimeoutCancellationException) throw error
            if (serverRequiresCloudClientUpgrade(error)) throw error
            val serverDelay = (error as? SyncV3HttpError)?.retryMillis
            val attempt = lease.optInt("attempt", 1).coerceIn(1, 5)
            return Outcome("retry", serverDelay ?: if (fenced.get()) 300_000L shl (attempt - 1) else 30_000L)
        }
    }

    private fun abortReason(error: Exception): String {
        val raw = when (error) {
            is SyncV3Error -> error.code
            is SyncV3HttpError -> listOfNotNull(
                "http_${error.status}",
                error.code.takeIf(String::isNotBlank),
                error.reason?.takeIf(String::isNotBlank)
            ).joinToString(":")
            is com.lightningstudio.watchrss.phone.syncv2.SyncV2ProtocolError -> error.code
            is com.lightningstudio.watchrss.phone.syncv2.SyncV2CloudError -> error.code
            is kotlinx.coroutines.TimeoutCancellationException -> "fence_timeout"
            is CancellationException -> "migration_cancelled"
            else -> error.javaClass.simpleName.ifBlank { "phone_migration_interrupted" }
        }
        return raw.filter { it in ' '..'~' }.take(128).ifEmpty { "phone_migration_interrupted" }
    }

    private suspend fun import(lease: Lease, version: Long, intents: List<SyncV3Intent>): JSONObject {
        val library = lease.library
        val expected = intents.associateBy { it.entity.key }
        if (expected.size != intents.size) throw SyncV3Error("client_duplicate_entity")
        for (batch in batches(intents, version)) {
            val references = batch.map { it.first }.filterNot { it.entity.deleted }.flatMap { it.references }.distinct()
            if (references.isNotEmpty()) {
                val uploaded = http.uploadBlobs(library, references, readBlob = blob, canContinue = canContinue)
                if (!uploaded) throw CancellationException("sync_v3_upload_stopped")
            }
            val operations = batch.map { it.second }
            val response = http.ops(library, operations, migrationAttempt = lease.attempt)
                .getJSONArray("results").objects()
            if (response.size != batch.size) throw SyncV3Error("client_response_invalid")
            for ((index, result) in response.withIndex()) {
                if (result.getString("opId") != operations[index].getString("opId"))
                    throw SyncV3Error("client_response_invalid")
                when (result.getString("status")) {
                    "applied", "duplicate_applied" -> Unit
                    "conflict" -> {
                        val remote = result.optJSONObject("latestEntity")?.let(engine::decode)
                            ?: throw SyncV3Error("client_migration_projection_changed")
                        val local = batch[index].first
                        if (remote.key != local.entity.key) throw SyncV3Error("client_response_invalid")
                        if (!same(remote, local.entity)) {
                            val replace = local.copy(expectedVersion = remote.version).write(codec, version)
                            val retry = http.ops(library, listOf(replace), migrationAttempt = lease.attempt)
                                .getJSONArray("results").objects().single()
                            if (retry.getString("opId") != replace.getString("opId") ||
                                retry.getString("status") !in setOf("applied", "duplicate_applied"))
                                throw SyncV3Error("client_migration_projection_changed")
                        }
                    }
                    else -> throw SyncV3Error("client_response_invalid")
                }
            }
        }
        val (_, actual) = engine.snapshot(library)
        if (actual.size != expected.size || actual.any { entity ->
            expected[entity.key]?.let { same(it.entity, entity) } != true
        }) throw SyncV3Error("client_migration_projection_changed")
        val live = intents.filterNot { it.entity.deleted }
        val counts = JSONObject(live.groupingBy { it.entity.key.type }.eachCount())
        return JSONObject().put("entities", counts).put("refs", live.sumOf { it.references.distinct().size })
            .put("legacyRefs", live.sumOf { it.legacyCarriers.distinct().size })
    }

    private fun batches(intents: List<SyncV3Intent>, version: Long) = sequence {
        var batch = mutableListOf<Pair<SyncV3Intent, JSONObject>>()
        val baseBytes = 10 // {"ops":[]}
        var size = baseBytes
        for (intent in intents) {
            val op = intent.copy(expectedVersion = "0").write(codec, version)
            val bytes = jsonBytes(op).size
            if (baseBytes + bytes > V3_OP_BATCH_BYTES) throw SyncV3Error("client_batch_limit")
            if (batch.size == V3_OP_BATCH_COUNT || size + bytes + 1 > V3_OP_BATCH_BYTES) {
                yield(batch)
                batch = mutableListOf()
                size = baseBytes
            }
            size += bytes + if (batch.isEmpty()) 0 else 1
            batch.add(intent to op)
        }
        if (batch.isNotEmpty()) yield(batch)
    }

    private fun same(a: SyncV3Entity, b: SyncV3Entity) =
        a.deleted == b.deleted && jsonBytes(a.payload).contentEquals(jsonBytes(b.payload))
}

internal enum class SyncV3Track { V2, FENCED, V3, PROVISION, NO_LIBRARY_READ_ONLY }

internal fun syncV3Track(status: JSONObject): SyncV3Track = when (status.getString("migrationState")) {
    "no_library" -> SyncV3Track.PROVISION
    "not_started" -> SyncV3Track.V2
    "migrating" -> SyncV3Track.FENCED
    "v3_ready", "v2_retired" -> SyncV3Track.V3
    else -> throw SyncV3Error("client_response_invalid")
}

internal class SyncV3DualTrack(
    private val http: SyncV3Http, private val v2: suspend () -> Unit,
    private val v3: suspend (JSONObject) -> Unit,
    private val migrate: suspend (JSONObject) -> Boolean,
    private val elapsedMillis: () -> Long = { System.nanoTime() / 1_000_000 },
    private val alreadyV3: () -> Boolean = { false },
    private val allowProvision: () -> Boolean = { true },
    private val accountWritable: Boolean = true
) {
    private var blockedUntil: Long? = null
    private var failures = 0
    private val mutex = kotlinx.coroutines.sync.Mutex()

    suspend fun round(): SyncV3Track = mutex.withLock {
        val remaining = blockedUntil?.let { it - elapsedMillis() } ?: 0L
        if (remaining > 0) throw SyncV3HttpError(503, "service_unavailable", null, remaining)
        try {
            runRound().also { failures = 0 }
        } catch (error: SyncV3HttpError) {
            if (error.reason in setOf("disabled", "migrating") || error.status == 429) {
                val delay = error.retryMillis ?: (5_000L shl failures.coerceAtMost(6))
                blockedUntil = elapsedMillis() + delay.coerceIn(1000L, 86_400_000L)
                failures = (failures + 1).coerceAtMost(6)
            }
            throw error
        }
    }

    private fun route(status: JSONObject): SyncV3Track {
        val track = syncV3Track(status)
        // Status writability describes an active v3 library. Provisioning uses account writability.
        return if (track == SyncV3Track.PROVISION && !accountWritable) SyncV3Track.NO_LIBRARY_READ_ONLY else track
    }

    private suspend fun runRound(): SyncV3Track {
        val status = try {
            http.status()
        } catch (error: SyncV3HttpError) {
            if (!alreadyV3() && (error.status == 404 || error.status == 503 && error.reason == "disabled")) {
                try { v2() } catch (v2Error: com.lightningstudio.watchrss.phone.syncv2.SyncV2CloudError) {
                    if (v2Error.code != "feature_disabled") throw v2Error
                }
                return SyncV3Track.V2
            }
            throw error
        }
        return when (val track = route(status)) {
            SyncV3Track.V2 -> {
                if (!migrate(status)) {
                    runV2()
                } else afterProvision()
            }
            SyncV3Track.FENCED -> if (migrate(status)) afterProvision() else track
            SyncV3Track.V3 -> { v3(status); track }
            SyncV3Track.NO_LIBRARY_READ_ONLY -> track
            SyncV3Track.PROVISION -> if (!allowProvision()) runV2() else when (provision()) {
                "active" -> afterProvision()
                "has_v2", "has_v1" -> runV2()
                else -> throw SyncV3Error("client_response_invalid")
            }
        }
    }
    private suspend fun provision(): String = try {
        http.provision().getString("status")
    } catch (error: SyncV3HttpError) {
        if (error.status == 503 && error.reason == "disabled" || error.status == 403 || error.status == 402) "has_v2"
        else throw error
    }
    private suspend fun runV2(): SyncV3Track {
        try {
            v2()
            return SyncV3Track.V2
        } catch (error: com.lightningstudio.watchrss.phone.syncv2.SyncV2CloudError) {
            if (error.code != "feature_disabled") throw error
            val status = http.status()
            return when (val track = route(status)) {
                SyncV3Track.V3 -> { v3(status); track }
                else -> track
            }
        }
    }

    private suspend fun afterProvision(): SyncV3Track {
        val status = http.status()
        if (syncV3Track(status) != SyncV3Track.V3) throw SyncV3Error("client_response_invalid")
        v3(status)
        return SyncV3Track.V3
    }
}

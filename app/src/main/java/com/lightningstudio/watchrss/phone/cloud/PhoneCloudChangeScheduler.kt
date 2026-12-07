package com.lightningstudio.watchrss.phone.cloud

import com.lightningstudio.watchrss.phone.data.db.PhoneCompanionDatabase
import com.lightningstudio.watchrss.phone.data.db.CloudLocalChanges
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.flow
import com.lightningstudio.watchrss.phone.data.db.CloudSchedulingSequence
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal class PhoneCloudChangeScheduler(
    database: PhoneCompanionDatabase,
    private val cloudSyncService: PhoneCloudSyncService,
    private val scope: CoroutineScope,
    private val fastMode: Flow<Boolean>,
    private val fastEnabled: () -> Boolean
) {
    private val changes=CloudLocalChanges(database)
    private var job: Job? = null
    val isRunning: Boolean get() = job?.isActive == true
    private val bluetoothGate=BluetoothCloudChangeGate()
    fun setBluetoothSyncActive(active:Boolean) {bluetoothGate.setActive(active)}
    suspend fun acknowledgeBluetoothChanges() = withContext(Dispatchers.IO) {bluetoothGate.acknowledge(changes.sequence())}
    suspend fun currentChangeSequence(): Long = withContext(Dispatchers.IO) { changes.sequence() }
    fun acknowledgeSyncedSequence(sequence: Long) { bluetoothGate.acknowledge(sequence) }
    fun start() {
        if (job != null) return
        job = scope.launch {
            debounceScheduledCloudChanges(changes.observeSchedulingSequence(), fastMode, android.os.SystemClock::elapsedRealtime)
                .collect { (sequence, observedAt) ->
                    if (!bluetoothGate.awaitAutomaticSync(sequence)) return@collect
                    if (!fastEnabled()) {
                        delay((observedAt + FALLBACK_CHANGE_INTERVAL_MS - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0))
                        if (!bluetoothGate.awaitAutomaticSync(sequence)) return@collect
                    }
                    android.util.Log.i("WatchRSSCloud", "sync.origin=changeLogDebounce")
                    try {
                        cloudSyncService.syncDebouncedChanges(fastEnabled())
                    } catch (_: Exception) {
                        currentCoroutineContext().ensureActive()
                    }
                }
        }
    }

    fun stop() { job?.cancel(); job = null }
}

private const val FALLBACK_CHANGE_INTERVAL_MS = 45_000L
private const val FAST_CHANGE_INTERVAL_MS = 1_500L

@OptIn(ExperimentalCoroutinesApi::class)
internal fun debounceCloudChanges(
    changes: Flow<Long>,
    fastMode: Flow<Boolean>,
    elapsed: () -> Long
): Flow<Pair<Long, Long>> = changes
    .map { sequence -> sequence to elapsed() }
    .combine(fastMode.distinctUntilChanged()) { change, fast -> change to fast }
    .transformLatest { (change, fast) ->
        val interval = if (fast) FAST_CHANGE_INTERVAL_MS else FALLBACK_CHANGE_INTERVAL_MS
        delay((change.second + interval - elapsed()).coerceAtLeast(0))
        emit(change)
    }
    .distinctUntilChanged()

private const val CURSOR_CHANGE_INTERVAL_MS = 45_000L

@OptIn(ExperimentalCoroutinesApi::class)
internal fun debounceScheduledCloudChanges(
    changes: Flow<CloudSchedulingSequence>,
    fastMode: Flow<Boolean>,
    elapsed: () -> Long
): Flow<Pair<Long, Long>> {
    val acknowledged = AtomicLong(0)
    val observed = flow {
        var previous: CloudSchedulingSequence? = null
        var lastNonCursorAt = 0L
        var cursorBatchStartedAt = 0L
        changes.collect { change ->
            val prior = previous
            previous = change
            if (prior == null) {
                acknowledged.set(change.sequence)
                return@collect
            }
            val now = elapsed()
            if (change.lastNonCursor != prior.lastNonCursor) lastNonCursorAt = now
            if (prior.sequence <= acknowledged.get()) cursorBatchStartedAt = now
            emit(Triple(change, lastNonCursorAt, cursorBatchStartedAt))
        }
    }
    return observed.combine(fastMode.distinctUntilChanged()) { change, fast -> change to fast }
        .transformLatest { (observedChange, fast) ->
            val (change, nonCursorAt, cursorAt) = observedChange
            if (change.sequence <= acknowledged.get()) return@transformLatest
            val seenAt = if (change.lastNonCursor > acknowledged.get()) nonCursorAt else cursorAt
            val interval = when {
                !fast -> FALLBACK_CHANGE_INTERVAL_MS
                change.lastNonCursor > acknowledged.get() -> FAST_CHANGE_INTERVAL_MS
                else -> CURSOR_CHANGE_INTERVAL_MS
            }
            delay((seenAt + interval - elapsed()).coerceAtLeast(0))
            acknowledged.set(change.sequence)
            emit(change.sequence to seenAt)
        }
}

/** Keeps the independent debounce from racing a long Bluetooth merge or its completion callback. */
internal class BluetoothCloudChangeGate {
    private val active=MutableStateFlow(false)
    private val acknowledged=AtomicLong(0)
    fun setActive(value:Boolean) {active.value=value}
    fun acknowledge(sequence:Long) {acknowledged.updateAndGet{maxOf(it,sequence)}}
    suspend fun awaitAutomaticSync(sequence:Long):Boolean {
        active.filter{!it}.first()
        return sequence>acknowledged.get()
    }
}

/** Coalesces immediate cloud sync triggers for explicit local mutations (imports, saves, deletes). */
internal class LocalChangeCloudSyncTrigger(
    private val scope: CoroutineScope,
    private val canSync: () -> Boolean,
    private val currentSequence: suspend () -> Long?,
    private val syncNow: suspend () -> Boolean,
    private val acknowledgeSequence: (Long) -> Unit
) {
    private val requested = AtomicBoolean(false)
    private val lock = Any()
    private var job: Job? = null

    fun request() {
        if (!canSync()) return
        requested.set(true)
        synchronized(lock) {
            if (job?.isActive == true) return
            launchLocked()
        }
    }

    private fun launchLocked() {
        job = scope.launch {
            try {
                while (requested.getAndSet(false)) {
                    if (!canSync()) break
                    val sequence = try {
                        currentSequence()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                    val completed = try {
                        syncNow()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        false
                    }
                    if (completed && sequence != null) {
                        acknowledgeSequence(sequence)
                    }
                }
            } finally {
                synchronized(lock) {
                    job = null
                    if (requested.get() && canSync() && scope.coroutineContext[Job]?.isActive != false) {
                        launchLocked()
                    }
                }
            }
        }
    }
}

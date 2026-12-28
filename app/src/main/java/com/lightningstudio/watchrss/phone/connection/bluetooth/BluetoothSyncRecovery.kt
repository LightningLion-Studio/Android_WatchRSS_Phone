package com.lightningstudio.watchrss.phone.connection.bluetooth

import org.json.JSONObject
import java.io.IOException
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** One retry budget for the entire user operation, including failed reconnects. */
internal class BluetoothSyncRecovery(
    private val pause: suspend (Long) -> Unit,
    private val reconnect: suspend () -> Unit,
    private val onRetry: (Int, Long, Throwable) -> Unit
) {
    private var attempts = 0
    suspend fun <T> run(operation: suspend () -> T): T {
        var needsReconnect = false
        while (true) {
            try {
                if (needsReconnect) reconnect()
                return operation()
            } catch (failure: Throwable) {
                // A child operation timeout can be retried; cancelling the user operation cannot.
                currentCoroutineContext().ensureActive()
                if (!isRetryableBluetoothDisconnect(failure)) throw failure
                if (attempts == BACKOFF.size) throw IOException(
                    "连接中断，重连未成功。可直接点“同步”重试。", failure
                )
                val wait = BACKOFF[attempts++]
                onRetry(attempts, wait, failure)
                pause(wait)
                needsReconnect = true
            }
        }
    }
    companion object { private val BACKOFF = longArrayOf(2_000, 5_000, 10_000) }
}

internal class LibraryBluetoothUnavailable : IOException("蓝牙未开启")
internal class LibraryReconnectLimit(cause: Throwable) : IOException("连续 3 次搜索或重新连接手表失败", cause)
internal class LibraryDisconnectLimit(cause: Throwable) : IOException("10 秒内同步连接断开 3 次", cause)

/** Shared by discovery and every wire route owned by one user operation. */
internal data class BleFeatureSnapshot(
    val noteParts: Boolean = false,
    val chunkResume: Boolean = false,
    val syncOperation: Boolean = false
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<BleFeatureSnapshot>
}

internal class BluetoothOperationBudget(private val now: () -> Long) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<BluetoothOperationBudget>
    val id: String = java.util.UUID.randomUUID().toString()
    var negotiated = false
    var verifiedAddresses: Set<String> = emptySet()
    private val disconnectTimes = ArrayDeque<Long>()
    private var consecutiveSearchFailures = 0

    @Synchronized fun disconnected(failure: Throwable) {
        val at = now()
        while (disconnectTimes.isNotEmpty() && at - disconnectTimes.first() > 10_000L) disconnectTimes.removeFirst()
        disconnectTimes.addLast(at)
        if (disconnectTimes.size >= 3) throw LibraryDisconnectLimit(failure)
    }

    @Synchronized fun nextSearch(): Int = consecutiveSearchFailures + 1

    @Synchronized fun searchFailed(failure: Throwable, report: (Int) -> Unit = {}) {
        val failures = ++consecutiveSearchFailures
        report(failures)
        if (failures >= 3) throw LibraryReconnectLimit(failure)
    }

    @Synchronized fun ready() { consecutiveSearchFailures = 0 }
}

internal suspend fun discoverLibraryWithRetry(
    budget: BluetoothOperationBudget,
    pause: suspend (Long) -> Unit,
    probe: suspend (Int) -> PhoneBluetoothProbeTargets
): PhoneBluetoothProbeTargets {
    while (true) {
        currentCoroutineContext().ensureActive()
        val target = try {
            probe(budget.nextSearch())
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            if (failure is LibraryBluetoothUnavailable || !isRetryableBluetoothDisconnect(failure)) throw failure
            budget.searchFailed(failure)
            pause(8_000L)
            continue
        }
        if (target.devices.isNotEmpty()) {
            budget.ready()
            return target
        }
        target.sessionLease?.close()
        budget.searchFailed(IOException("未找到已打开 WatchRSS 的已配对手表"))
        pause(8_000L)
    }
}

internal fun withOperationProbe(
    request: JSONObject,
    budget: BluetoothOperationBudget?,
    enabled: Boolean = true
): JSONObject = request.apply {
    if (enabled && budget != null) put("syncOperationId", budget.id)
}

internal class PhysicalSyncDisconnect(cause: IOException) : IOException(cause.message, cause)

internal fun isPhysicalSyncDisconnect(failure: Throwable): Boolean =
    failure is PhysicalSyncDisconnect || failure is com.lightningstudio.watchrss.phone.syncv3.Wrb3TransportFailure ||
        failure is LibraryTransportFailure && failure.cause.let { it is IOException && isSocketTermination(it) }

internal fun isSocketTermination(failure: IOException): Boolean =
    failure !is java.net.SocketTimeoutException && (failure is java.io.EOFException ||
        failure is java.net.SocketException || failure.message.orEmpty().let {
            it.startsWith("bt socket closed",ignoreCase=true) ||
                it.startsWith("socket closed",ignoreCase=true) || it.startsWith("connection reset",ignoreCase=true) ||
                it.startsWith("broken pipe",ignoreCase=true)
        })

/** Keeps one rolling disconnect window across all stages of the same sync. */
internal class LibrarySyncRecovery(
    private val now: () -> Long,
    private val pause: suspend (Long) -> Unit,
    private val reconnect: suspend (confirmAccount: Boolean) -> Unit,
    private val onInterrupted: (Throwable) -> Unit,
    private val onSearch: (Int) -> Unit,
    private val onSearchFailed: (Int) -> Unit = {},
    private val onReady: () -> Unit,
    private val onProgressConfirmed: () -> Unit = {},
    private val budget: BluetoothOperationBudget? = null
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<LibrarySyncRecovery>

    private val disconnectTimes = ArrayDeque<Long>()
    private val progress = LibraryReconnectProgress()
    private val confirmed = mutableSetOf<Pair<String, String>>()
    val bodyTransferStats = LibraryBodyTransferStats()

    fun confirmedProgress() {
        progress.confirmed()
        onProgressConfirmed()
    }

    fun confirmedProgress(kind: String, identity: String) {
        if (confirmed.add(kind to identity)) confirmedProgress()
    }

    suspend fun <T> run(operation: suspend () -> T): T {
        while (true) {
            try {
                return withContext(this) { operation() }
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                if (!isRetryableBluetoothDisconnect(failure)) throw failure
                if (budget != null && !isPhysicalSyncDisconnect(failure)) throw failure
                onInterrupted(failure)
                if (budget != null) {
                    budget.disconnected(failure)
                    search()
                    continue
                }
                val at = now()
                while (disconnectTimes.isNotEmpty() && at - disconnectTimes.first() > 10_000L) {
                    disconnectTimes.removeFirst()
                }
                disconnectTimes.addLast(at)
                if (disconnectTimes.size >= 3) throw LibraryDisconnectLimit(failure)
                progress.disconnected(failure)
            }
            search()
            progress.ready()
        }
    }

    suspend fun search(confirmAccount: Boolean = true) {
        for (attempt in 1..3) {
            currentCoroutineContext().ensureActive()
            onSearch(budget?.nextSearch() ?: attempt)
            try {
                reconnect(confirmAccount)
                currentCoroutineContext().ensureActive()
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                if (!isRetryableBluetoothDisconnect(failure)) throw failure
                if (budget == null) {
                    onSearchFailed(attempt)
                    if (attempt == 3) throw LibraryReconnectLimit(failure)
                } else {
                    if (failure is LibraryBluetoothUnavailable) throw failure
                    budget.searchFailed(failure, onSearchFailed)
                }
                // Let the adapter or the watch's previous session settle before the next search.
                pause(8_000L)
                continue
            }
            budget?.ready()
            onReady()
            return
        }
    }
}

internal fun isRetryableBluetoothDisconnect(failure: Throwable): Boolean {
    if (failure is CancellationException && failure !is TimeoutCancellationException) return false
    // Protocol rejection/validation is deliberately not matched by its human-readable message.
    if (failure is IllegalArgumentException || isTerminalAccountSyncFailure(failure)) return false
    // DNS/routing/connect failures establish an IP failure. Socket read timeouts
    // remain retryable here: RFCOMM deadlines use the same timeout classes. HTTP
    // timeouts are classified at the account boundary before reaching recovery.
    val causes = mutableSetOf<Throwable>()
    var cause: Throwable? = failure
    while (cause != null && causes.add(cause)) {
        if (isTerminalAccountSyncFailure(cause) || cause is java.nio.file.FileSystemException ||
            cause is java.net.UnknownHostException ||
            cause is java.net.NoRouteToHostException || cause is java.net.ConnectException) return false
        cause = cause.cause
    }
    var current: Throwable? = failure
    val seen = mutableSetOf<Throwable>()
    while (current != null && seen.add(current)) {
        if (current is IOException || current is TimeoutCancellationException) return true
        if (current is IllegalStateException && current.message in setOf("持久同步连接已关闭", "IP 同步连接已关闭", "IP 同步通道已关闭")) return true
        current = current.cause
    }
    return false
}

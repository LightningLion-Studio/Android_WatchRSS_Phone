package com.lightningstudio.watchrss.phone.cloud

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import java.io.IOException
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.asStateFlow

internal sealed interface CloudHeadReply {
    data class Head(val etag: String, val pollAfterMs: Long?) : CloudHeadReply
    data object Unchanged : CloudHeadReply
    data object Unsupported : CloudHeadReply
    data object Disabled : CloudHeadReply
    data class RateLimited(val retryAfterMs: Long?) : CloudHeadReply
}

internal enum class CloudHeadSyncOutcome { COMPLETE, AWAITING_CHOICE, MISSING_BODY, RETRY }

internal class PhoneCloudHeadPoller(
    private val elapsed: () -> Long,
    private val jitter: () -> Long = { Random.nextLong(-MAX_POLL_JITTER_MS, 1L) }
) {
    private var unsupportedOwner: List<String>? = null
    private val _available = MutableStateFlow(false)
    val available = _available.asStateFlow()

    private data class ObservedHead(val owner: List<String>, val etag: String, val awaitingChoice: Boolean)

    private data class BodyRetry(
        val owner: List<String>, val etag: String, val networkHandle: Long?, val delayMs: Long, val due: Long
    )
    private var bodyRetry: BodyRetry? = null
    private var observedHead: ObservedHead? = null
    private var intervalMs = DEFAULT_INTERVAL_MS
    private var retryMs = 0L
    private var nextAttemptAt = 0L
    private var recoveryOwner: List<String>? = null
    private var nextRecoveryAt = 0L
    private var recoveryDelayMs = 0L

    suspend fun run(
        lifecycle: Lifecycle,
        enabled: Flow<Boolean>,
        attempt: suspend () -> Boolean
    ) = lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
        enabled.distinctUntilChanged().collectLatest { allowed ->
            if (!allowed) return@collectLatest
            while (true) {
                delay((nextAttemptAt - elapsed()).coerceAtLeast(0))
                val polled = try {
                    attempt()
                } catch (_: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    false
                }
                if (!polled) delay(1_000)
            }
        }
    }

    /** The service already holds the automatic sync lock. Never wait for it again here. */
    suspend fun recoverRuntime(initialize: suspend () -> Boolean): Boolean {
        if (elapsed() < nextAttemptAt) return false
        _available.value = false
        observedHead = null
        bodyRetry = null
        val ready = try {
            initialize()
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            false
        }
        if (ready) {
            retryMs = 0
            nextAttemptAt = elapsed()
        } else {
            backOff(null)
        }
        return true
    }

    // Recovery can fetch a whole snapshot. Throttle it independently of fast status probes.
    fun recoveryDue(owner: List<String>, pending: () -> Boolean): Boolean {
        val now = elapsed()
        if (owner != recoveryOwner) {
            recoveryOwner = owner
            recoveryDelayMs = 0
        } else if (now < nextRecoveryAt) return false
        if (!pending()) {
            recoveryDelayMs = 0
            nextRecoveryAt = now + DEFAULT_INTERVAL_MS
            return false
        }
        recoveryDelayMs = (recoveryDelayMs * 2).coerceIn(DEFAULT_INTERVAL_MS, MAX_RETRY_MS)
        nextRecoveryAt = now + recoveryDelayMs
        return true
    }

    /** Call under the same admission lock as a full sync. False means no head request was sent. */
    suspend fun check(
        owner: List<String>,
        probe: suspend (String?) -> CloudHeadReply?,
        sync: suspend () -> CloudHeadSyncOutcome,
        pendingLocal: suspend () -> Boolean,
        networkHandle: Long? = null,
        awaitingChoice: () -> Boolean = { false }
    ): Boolean {
        if (unsupportedOwner == owner && elapsed() < nextAttemptAt) return false
        unsupportedOwner = null
        if (bodyRetry?.owner != owner) bodyRetry = null
        var previous = observedHead?.takeIf { it.owner == owner }
        if (previous?.awaitingChoice == true && !awaitingChoice()) {
            // A choice can be applied without changing the remote ETag.
            observedHead = null
            previous = null
        }
        val etag = previous?.etag
        val reply = try {
            probe(etag)
        } catch (_: IOException) {
            currentCoroutineContext().ensureActive()
            bodyRetry = null
            backOff(null)
            return true
        } ?: return false

        suspend fun syncHead(tag: String?) {
            // Keep probing for new data without mistaking a missing file for a new head.
            // Manual and local-edit triggers do not go through this polling path.
            val retry = bodyRetry?.takeIf { it.etag == tag && it.networkHandle == networkHandle }
            if (retry != null && elapsed() < retry.due) return
            val outcome = sync()
            bodyRetry = null
            if (tag != null && outcome == CloudHeadSyncOutcome.MISSING_BODY) {
                val wait = ((retry?.delayMs ?: 0L) * 2).coerceIn(DEFAULT_INTERVAL_MS, MAX_RETRY_MS)
                observedHead = null // Even a previously observed head still needs recovery.
                bodyRetry = BodyRetry(owner, tag, networkHandle, wait, elapsed() + wait)
            } else if (tag != null && outcome != CloudHeadSyncOutcome.RETRY) {
                observedHead = ObservedHead(owner, tag, outcome == CloudHeadSyncOutcome.AWAITING_CHOICE)
            }
        }

        when (reply) {
            CloudHeadReply.Unsupported, CloudHeadReply.Disabled -> {
                if (reply == CloudHeadReply.Unsupported) unsupportedOwner = owner
                _available.value = false
                observedHead = null
                bodyRetry = null
                retryMs = 0
                nextAttemptAt = elapsed() + DISABLED_RECHECK_MS
            }
            is CloudHeadReply.RateLimited -> backOff(reply.retryAfterMs)
            CloudHeadReply.Unchanged -> {
                accept(intervalMs)
                if (previous?.awaitingChoice != true && pendingLocal()) syncHead(etag)
            }
            is CloudHeadReply.Head -> {
                accept(reply.pollAfterMs ?: DEFAULT_INTERVAL_MS)
                if (reply.etag != etag) recoveryOwner = null
                if (reply.etag != etag || (previous?.awaitingChoice != true && pendingLocal())) {
                    syncHead(reply.etag)
                }
            }
        }
        return true
    }

    private fun accept(interval: Long) {
        _available.value = true
        retryMs = 0
        intervalMs = interval.coerceIn(2_001L, Long.MAX_VALUE / 2)
        val maxJitter = minOf(MAX_POLL_JITTER_MS, intervalMs / 5)
        nextAttemptAt = elapsed() + intervalMs + jitter().coerceIn(-maxJitter, 0L)
    }

    private fun backOff(hint: Long?) {
        retryMs = (retryMs * 2).coerceIn(DEFAULT_INTERVAL_MS, MAX_RETRY_MS)
        val waitMs = hint ?: (retryMs + jitter()).coerceIn(1_000L, MAX_RETRY_MS)
        val now = elapsed()
        nextAttemptAt = now + waitMs.coerceAtMost(Long.MAX_VALUE - now)
    }

    private companion object {
        const val DISABLED_RECHECK_MS = 600_000L
        const val DEFAULT_INTERVAL_MS = 20_000L
        const val MAX_RETRY_MS = 300_000L
        const val MAX_POLL_JITTER_MS = 2_000L
    }
}

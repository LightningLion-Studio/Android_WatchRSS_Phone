package com.lightningstudio.watchrss.phone.offline

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update

/**
 * UI-facing offline availability / download state for a book, source card, or article card.
 * Items that are 100% persisted locally (or have no remote body) are omitted from the state map.
 */
sealed class OfflineDownloadState {
    /** Remote body exists, and NOT all chunks / chapters / body are persisted locally on disk. */
    data object CloudOnly : OfflineDownloadState()

    /** User tapped to download offline; waiting in Priority 2 queue (after Priority 1). */
    data object Queued : OfflineDownloadState()

    /** Actively downloading chunks / body to local storage. [progress] is in 0f..1f. */
    data class Downloading(val progress: Float) : OfflineDownloadState()

    /** Actively uploading local chunks / body to Sync v3 cloud. [progress] is in 0f..1f. */
    data class Uploading(val progress: Float) : OfflineDownloadState()
}

/**
 * Canonical lookup keys in `StateFlow<Map<String, OfflineDownloadState>>`.
 */
object OfflineItemKey {
    fun book(bookId: String): String = "book:$bookId"
    fun source(sourceUrl: String): String = "source:$sourceUrl"
    fun article(articleId: String): String = "article:$articleId"
}

/** One-shot events emitted by [OfflineDownloadManager] for transient user feedback (e.g. Toast). */
sealed class OfflineDownloadEvent {
    data class Failed(val targetKey: String, val message: String) : OfflineDownloadEvent()
}

/**
 * Strict 3-tier download priority ordering:
 * 1. [CATALOG_AND_FOREGROUND] — Catalog / TOC / metadata sync & foreground on-demand reading.
 * 2. [USER_EXPLICIT_OFFLINE] — User-tapped explicit per-book / per-article offline download.
 * 3. [BACKGROUND_FULL_PREFETCH] — Background full-library prefetch/download.
 */
enum class DownloadPriority(val rank: Int) {
    CATALOG_AND_FOREGROUND(1),
    USER_EXPLICIT_OFFLINE(2),
    BACKGROUND_FULL_PREFETCH(3)
}

/**
 * Zero-polling coroutine gate enforcing strict 3-tier preemption:
 * - Tier 1 ([DownloadPriority.CATALOG_AND_FOREGROUND]) never waits for Tier 2 or Tier 3.
 * - Tier 2 ([DownloadPriority.USER_EXPLICIT_OFFLINE]) yields immediately whenever Tier 1 is active.
 * - Tier 3 ([DownloadPriority.BACKGROUND_FULL_PREFETCH]) yields immediately whenever Tier 1 OR Tier 2
 *   has any active or queued request, and resumes automatically once both are empty.
 */
class DownloadPriorityGate {
    private val tier1Active = MutableStateFlow(0)
    private val tier2ActiveOrQueued = MutableStateFlow(0)

    val isTier1Active: Boolean get() = tier1Active.value > 0
    val isTier2ActiveOrQueued: Boolean get() = tier2ActiveOrQueued.value > 0

    suspend fun <T> withCatalogOrForeground(block: suspend () -> T): T {
        tier1Active.update { it + 1 }
        return try {
            block()
        } finally {
            tier1Active.update { (it - 1).coerceAtLeast(0) }
        }
    }

    fun onUserDownloadEnqueued() {
        tier2ActiveOrQueued.update { it + 1 }
    }

    fun onUserDownloadFinished() {
        tier2ActiveOrQueued.update { (it - 1).coerceAtLeast(0) }
    }

    fun isPreempted(priority: DownloadPriority): Boolean = when (priority) {
        DownloadPriority.CATALOG_AND_FOREGROUND -> false
        DownloadPriority.USER_EXPLICIT_OFFLINE -> tier1Active.value > 0
        DownloadPriority.BACKGROUND_FULL_PREFETCH -> tier1Active.value > 0 || tier2ActiveOrQueued.value > 0
    }

    suspend fun awaitTurn(priority: DownloadPriority) {
        when (priority) {
            DownloadPriority.CATALOG_AND_FOREGROUND -> return
            DownloadPriority.USER_EXPLICIT_OFFLINE -> {
                if (tier1Active.value > 0) {
                    tier1Active.first { it == 0 }
                }
            }
            DownloadPriority.BACKGROUND_FULL_PREFETCH -> {
                if (tier1Active.value > 0 || tier2ActiveOrQueued.value > 0) {
                    combine(tier1Active, tier2ActiveOrQueued) { t1, t2 ->
                        t1 == 0 && t2 == 0
                    }.first { it }
                }
            }
        }
    }
}

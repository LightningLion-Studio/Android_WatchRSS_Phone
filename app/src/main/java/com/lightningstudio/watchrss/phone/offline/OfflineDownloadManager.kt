package com.lightningstudio.watchrss.phone.offline

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Coordinates reactive offline-completeness state, Priority 2 user-tapped offline downloads,
 * and Priority 3 background full-library prefetch behind Priority 1 catalog/foreground work.
 */
class OfflineDownloadManager(
    val priorityGate: DownloadPriorityGate,
    private val detector: suspend () -> OfflineCompletenessSnapshot,
    private val downloadBook: suspend (
        bookId: String,
        beforeChunk: suspend () -> Unit,
        onProgress: (Float) -> Unit
    ) -> Unit,
    private val downloadArticle: suspend (
        articleId: String,
        beforeChunk: suspend () -> Unit,
        onProgress: (Float) -> Unit
    ) -> Unit,
    private val canRunBackgroundPrefetch: () -> Boolean = { true },
    private val scope: CoroutineScope,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO
) {
    sealed class Target {
        abstract val canonicalKey: String

        data class Book(val bookId: String) : Target() {
            override val canonicalKey: String = OfflineItemKey.book(bookId)
        }

        data class Article(val articleId: String) : Target() {
            override val canonicalKey: String = OfflineItemKey.article(articleId)
        }
    }

    private val stateLock = Any()
    private val refreshMutex = Mutex()

    private var latestSnapshot = OfflineCompletenessSnapshot()
    private var latestUploadStates: Map<String, OfflineDownloadState.Uploading> = emptyMap()
    private val userQueue = ArrayDeque<Target>()
    private val userTargetKeys = linkedMapOf<Target, Set<String>>()
    private var activeUserTarget: Target? = null
    private var activeUserProgress: Float = 0f
    private var userWorkerJob: Job? = null

    private var backgroundLoopJob: Job? = null
    private var activeBackgroundTarget: Target? = null
    private var activeBackgroundItemJob: Job? = null
    private val failedBackgroundTargets = linkedSetOf<Target>()

    private val _states = MutableStateFlow<Map<String, OfflineDownloadState>>(emptyMap())
    val states: StateFlow<Map<String, OfflineDownloadState>> = _states.asStateFlow()

    private val _events = MutableSharedFlow<OfflineDownloadEvent>(extraBufferCapacity = 8)
    val events: SharedFlow<OfflineDownloadEvent> = _events.asSharedFlow()

    fun updateUploadStates(uploads: Map<String, OfflineDownloadState.Uploading>) {
        val quantized = if (uploads.isEmpty()) {
            emptyMap()
        } else {
            uploads.mapValues { (_, state) ->
                OfflineDownloadState.Uploading(quantizeProgress(state.progress))
            }
        }
        synchronized(stateLock) {
            if (latestUploadStates == quantized) return
            latestUploadStates = quantized
            rebuildStatesLocked()
        }
    }

    fun bindUploadStates(
        source: StateFlow<Map<String, OfflineDownloadState.Uploading>>,
        collectScope: CoroutineScope = scope
    ): Job {
        updateUploadStates(source.value)
        return collectScope.launch(dispatcher) {
            source.collect { uploads ->
                updateUploadStates(uploads)
            }
        }
    }

    fun refreshOfflineStates() {
        scope.launch(dispatcher) {
            runCatching { refreshOfflineStatesNow() }
        }
    }

    suspend fun refreshOfflineStatesNow(): OfflineCompletenessSnapshot = refreshMutex.withLock {
        val snapshot = detector()
        synchronized(stateLock) {
            latestSnapshot = snapshot
            rebuildStatesLocked()
        }
        snapshot
    }

    /** Priority 2: User tapped a book card to make it 100% offline-available. */
    fun downloadBookOffline(bookId: String) {
        if (bookId.isBlank()) return
        enqueueUserTarget(Target.Book(bookId))
    }

    /** Priority 2: User tapped a source/book card identified by its sourceUrl. */
    fun downloadSourceOffline(sourceUrl: String) {
        if (sourceUrl.isBlank()) return
        val knownBookId = synchronized(stateLock) { latestSnapshot.sourceUrlToBookId[sourceUrl] }
        if (knownBookId != null) {
            enqueueUserTarget(Target.Book(knownBookId))
            return
        }
        scope.launch(dispatcher) {
            val snapshot = runCatching { refreshOfflineStatesNow() }.getOrNull() ?: return@launch
            val resolvedBookId = snapshot.sourceUrlToBookId[sourceUrl] ?: return@launch
            enqueueUserTarget(Target.Book(resolvedBookId))
        }
    }

    /** Priority 2: User tapped an article card to make it 100% offline-available. */
    fun downloadArticleOffline(articleId: String) {
        if (articleId.isBlank()) return
        val parentBookId = synchronized(stateLock) { latestSnapshot.articleIdToBookId[articleId] }
        if (parentBookId != null) {
            enqueueUserTarget(Target.Book(parentBookId))
        } else {
            enqueueUserTarget(Target.Article(articleId))
        }
    }

    private fun enqueueUserTarget(target: Target) {
        val jobToStart: Job? = synchronized(stateLock) {
            if (activeUserTarget == target || target in userQueue) {
                return
            }
            failedBackgroundTargets.remove(target)
            userTargetKeys[target] = keysForTargetLocked(target)
            userQueue.addLast(target)
            priorityGate.onUserDownloadEnqueued()
            var promotedFromBgJob: Job? = null
            if (activeBackgroundTarget == target) {
                promotedFromBgJob = activeBackgroundItemJob
                activeBackgroundItemJob?.cancel()
            }
            rebuildStatesLocked()
            if (userWorkerJob?.isCompleted != false) {
                createUserWorkerLocked(promotedFromBgJob)
            } else {
                null
            }
        }
        jobToStart?.start()
    }

    private fun createUserWorkerLocked(initialBgCancelJob: Job?): Job {
        lateinit var job: Job
        job = scope.launch(dispatcher, start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                initialBgCancelJob?.join()
                while (true) {
                    val next = synchronized(stateLock) {
                        val item = userQueue.removeFirstOrNull()
                        if (item == null) {
                            activeUserTarget = null
                            activeUserProgress = 0f
                            if (userWorkerJob === job) {
                                userWorkerJob = null
                            }
                            rebuildStatesLocked()
                            null
                        } else {
                            activeUserTarget = item
                            activeUserProgress = 0f
                            // Keep Queued visible while waiting behind Priority 1.
                            rebuildStatesLocked()
                            item
                        }
                    } ?: break

                    // If Priority 3 was touching the same target right before promotion, wait for its cancel to settle.
                    val sameBgJob = synchronized(stateLock) {
                        if (activeBackgroundTarget == next) activeBackgroundItemJob else null
                    }
                    sameBgJob?.join()

                    try {
                        // Priority 2 yields immediately to Priority 1 (catalog sync / foreground read).
                        priorityGate.awaitTurn(DownloadPriority.USER_EXPLICIT_OFFLINE)
                        synchronized(stateLock) {
                            if (activeUserTarget == next) {
                                activeUserProgress = 0f
                                rebuildStatesLocked(forceActiveDownloading = true)
                            }
                        }

                        var emittedDownloadingProgress = 0f
                        val beforeChunk: suspend () -> Unit = {
                            priorityGate.awaitTurn(DownloadPriority.USER_EXPLICIT_OFFLINE)
                        }
                        val onProgress: (Float) -> Unit = { raw ->
                            val quantized = quantizeProgress(raw)
                            synchronized(stateLock) {
                                if (activeUserTarget == next && quantized != emittedDownloadingProgress) {
                                    emittedDownloadingProgress = quantized
                                    activeUserProgress = quantized
                                    rebuildStatesLocked(forceActiveDownloading = true)
                                }
                            }
                        }

                        when (next) {
                            is Target.Book -> downloadBook(next.bookId, beforeChunk, onProgress)
                            is Target.Article -> downloadArticle(next.articleId, beforeChunk, onProgress)
                        }

                        // Re-scan disk/Room so completed item transitions cleanly to Offline (removed from map).
                        val refreshed = runCatching { refreshOfflineStatesNow() }.getOrNull()
                        synchronized(stateLock) {
                            if (activeUserTarget == next) {
                                activeUserTarget = null
                                activeUserProgress = 0f
                            }
                            userTargetKeys.remove(next)
                            if (refreshed != null) {
                                latestSnapshot = refreshed
                            }
                            rebuildStatesLocked()
                        }
                    } catch (cancelled: CancellationException) {
                        synchronized(stateLock) {
                            if (activeUserTarget == next) {
                                activeUserTarget = null
                                activeUserProgress = 0f
                            }
                            userTargetKeys.remove(next)
                            rebuildStatesLocked()
                        }
                        priorityGate.onUserDownloadFinished()
                        throw cancelled
                    } catch (error: Throwable) {
                        val friendly = friendlyErrorMessage(error)
                        synchronized(stateLock) {
                            if (activeUserTarget == next) {
                                activeUserTarget = null
                                activeUserProgress = 0f
                            }
                            userTargetKeys.remove(next)
                            rebuildStatesLocked()
                        }
                        runCatching { refreshOfflineStatesNow() }
                        _events.tryEmit(OfflineDownloadEvent.Failed(next.canonicalKey, friendly))
                    }
                    priorityGate.onUserDownloadFinished()
                }
            } finally {
                val restartJob = synchronized(stateLock) {
                    if (userWorkerJob === job) {
                        userWorkerJob = null
                        if (userQueue.isNotEmpty() && scope.coroutineContext[Job]?.isActive != false) {
                            createUserWorkerLocked(null)
                        } else {
                            null
                        }
                    } else {
                        null
                    }
                }
                restartJob?.start()
            }
        }
        userWorkerJob = job
        return job
    }

    /**
     * Priority 3: Background full-library prefetch/download.
     * Runs strictly AFTER Priority 1 (catalog sync / foreground read) AND Priority 2 (user explicit downloads),
     * pausing immediately whenever Priority 1 or Priority 2 becomes active and resuming automatically when empty.
     */
    fun scheduleBackgroundFullLibraryPrefetch() {
        val jobToStart: Job? = synchronized(stateLock) {
            if (backgroundLoopJob?.isCompleted == false) return
            failedBackgroundTargets.clear()
            lateinit var job: Job
            job = scope.launch(dispatcher, start = kotlinx.coroutines.CoroutineStart.LAZY) {
                try {
                    runBackgroundFullLibraryPrefetchLoop()
                } finally {
                    synchronized(stateLock) {
                        if (backgroundLoopJob === job) {
                            activeBackgroundTarget = null
                            activeBackgroundItemJob = null
                            backgroundLoopJob = null
                        }
                    }
                }
            }
            backgroundLoopJob = job
            job
        }
        jobToStart?.start()
    }

    fun cancelBackgroundPrefetch() {
        synchronized(stateLock) {
            activeBackgroundItemJob?.cancel()
            activeBackgroundItemJob = null
            activeBackgroundTarget = null
            backgroundLoopJob?.cancel()
            backgroundLoopJob = null
        }
    }

    private suspend fun runBackgroundFullLibraryPrefetchLoop() {
        while (true) {
            if (!canRunBackgroundPrefetch()) return
            // Yield strictly to Priority 1 AND Priority 2 before picking the next item.
            priorityGate.awaitTurn(DownloadPriority.BACKGROUND_FULL_PREFETCH)
            if (!canRunBackgroundPrefetch()) return

            val snapshot = runCatching { refreshOfflineStatesNow() }.getOrNull() ?: return
            val nextTarget = synchronized(stateLock) {
                pickNextBackgroundTargetLocked(snapshot)
            } ?: return

            // Double-check priority gate right before launching the item.
            priorityGate.awaitTurn(DownloadPriority.BACKGROUND_FULL_PREFETCH)
            if (!canRunBackgroundPrefetch()) return

            val promoted = synchronized(stateLock) {
                nextTarget == activeUserTarget || nextTarget in userQueue
            }
            if (promoted) continue

            var itemFailed = false
            val itemJob = scope.launch(dispatcher, start = kotlinx.coroutines.CoroutineStart.LAZY) {
                try {
                    val beforeChunk: suspend () -> Unit = {
                        if (!canRunBackgroundPrefetch()) {
                            throw BackgroundPrefetchPausedException()
                        }
                        priorityGate.awaitTurn(DownloadPriority.BACKGROUND_FULL_PREFETCH)
                        if (!canRunBackgroundPrefetch()) {
                            throw BackgroundPrefetchPausedException()
                        }
                    }
                    when (nextTarget) {
                        is Target.Book -> downloadBook(nextTarget.bookId, beforeChunk) {}
                        is Target.Article -> downloadArticle(nextTarget.articleId, beforeChunk) {}
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    itemFailed = true
                }
            }

            synchronized(stateLock) {
                activeBackgroundTarget = nextTarget
                activeBackgroundItemJob = itemJob
            }
            itemJob.start()

            try {
                itemJob.join()
                if (itemJob.isCancelled) {
                    // Either promoted to Priority 2 or explicitly cancelled; loop will re-check.
                    continue
                }
                runCatching { refreshOfflineStatesNow() }
            } catch (cancelled: CancellationException) {
                itemJob.cancel()
                throw cancelled
            } finally {
                synchronized(stateLock) {
                    if (activeBackgroundItemJob === itemJob) {
                        activeBackgroundTarget = null
                        activeBackgroundItemJob = null
                    }
                }
            }

            // If item failed in background (not cancelled), avoid hot-looping on the same failing target in this pass.
            val stillIncomplete = itemFailed || (runCatching { refreshOfflineStatesNow() }.getOrNull()?.let { latest ->
                when (nextTarget) {
                    is Target.Book -> nextTarget.bookId in latest.incompleteBooks
                    is Target.Article -> nextTarget.articleId in latest.incompleteArticles
                }
            } ?: false)
            if (stillIncomplete) {
                synchronized(stateLock) {
                    failedBackgroundTargets.add(nextTarget)
                }
            }
        }
    }

    private fun pickNextBackgroundTargetLocked(snapshot: OfflineCompletenessSnapshot): Target? {
        for (bookId in snapshot.incompleteBooks.keys) {
            val candidate = Target.Book(bookId)
            if (candidate != activeUserTarget && candidate !in userQueue && candidate !in failedBackgroundTargets) {
                return candidate
            }
        }
        for (articleId in snapshot.incompleteArticles.keys) {
            val candidate = Target.Article(articleId)
            if (candidate != activeUserTarget && candidate !in userQueue && candidate !in failedBackgroundTargets) {
                return candidate
            }
        }
        return null
    }

    private fun keysForTargetLocked(target: Target): Set<String> = when (target) {
        is Target.Book -> latestSnapshot.keysForBook(target.bookId)
        is Target.Article -> setOf(OfflineItemKey.article(target.articleId))
    }

    private fun rebuildStatesLocked(forceActiveDownloading: Boolean = false) {
        val next = linkedMapOf<String, OfflineDownloadState>()
        for (key in latestSnapshot.cloudOnlyKeys()) {
            next[key] = OfflineDownloadState.CloudOnly
        }
        for (queued in userQueue) {
            val keys = userTargetKeys[queued].orEmpty() + keysForTargetLocked(queued)
            for (key in keys) {
                next[key] = OfflineDownloadState.Queued
            }
        }
        val active = activeUserTarget
        if (active != null) {
            val keys = userTargetKeys[active].orEmpty() + keysForTargetLocked(active)
            val state = if (!forceActiveDownloading && priorityGate.isTier1Active && activeUserProgress == 0f) {
                OfflineDownloadState.Queued
            } else {
                OfflineDownloadState.Downloading(activeUserProgress)
            }
            for (key in keys) {
                next[key] = state
            }
        }
        // Active Sync v3 uploads take precedence over download / cloud-only indicators.
        for ((key, uploading) in latestUploadStates) {
            next[key] = OfflineDownloadState.Uploading(uploading.progress.coerceIn(0f, 1f))
        }
        _states.value = next
    }

    private fun quantizeProgress(raw: Float): Float {
        val clamped = raw.coerceIn(0f, 1f)
        return kotlin.math.round(clamped * 100f) / 100f
    }

    private fun friendlyErrorMessage(error: Throwable): String {
        val detail = error.message?.trim()?.takeIf { it.isNotEmpty() }
        return if (detail != null) "离线下载失败：$detail" else "离线下载失败，请稍后重试"
    }

    private class BackgroundPrefetchPausedException : CancellationException("background_prefetch_paused")
}

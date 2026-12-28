package com.lightningstudio.watchrss.phone.offline

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class OfflineDownloadManagerTest {

    private fun bookInfo(bookId: String, sourceUrl: String = "https://watchrss.local/import-txt-novel/$bookId") =
        IncompleteBookInfo(
            bookId = bookId,
            sourceUrls = setOf(sourceUrl),
            chapterArticleIds = emptySet(),
            hasBodyManifestCid = true,
            hasLegacyBody = false,
            expectedChapters = 3,
            localReadableChapters = 0,
            packageOnDisk = false
        )

    private fun articleInfo(articleId: String) = IncompleteArticleInfo(
        articleId = articleId,
        bodyManifestCid = "d".repeat(64),
        url = "https://example.com/$articleId"
    )

    @Test
    fun progressStateTransitionsFromCloudOnlyToQueuedDownloadingAndOffline() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val gate = DownloadPriorityGate()
        val bookId = "book-1"
        val sourceUrl = "https://watchrss.local/import-txt-novel/$bookId"
        val remainingBooks = linkedMapOf(bookId to bookInfo(bookId, sourceUrl))

        val chunk1Gate = CompletableDeferred<Unit>()
        val chunk2Gate = CompletableDeferred<Unit>()
        val observedStates = mutableListOf<OfflineDownloadState?>()

        val manager = OfflineDownloadManager(
            priorityGate = gate,
            detector = {
                OfflineCompletenessSnapshot(
                    incompleteBooks = remainingBooks.toMap(),
                    sourceUrlToBookId = remainingBooks.values.flatMap { info ->
                        info.sourceUrls.map { it to info.bookId }
                    }.toMap()
                )
            },
            downloadBook = { id, beforeChunk, onProgress ->
                beforeChunk()
                onProgress(0.25f)
                chunk1Gate.await()
                beforeChunk()
                onProgress(0.75f)
                chunk2Gate.await()
                remainingBooks.remove(id)
                onProgress(1.0f)
            },
            downloadArticle = { _, _, _ -> },
            scope = this,
            dispatcher = dispatcher
        )

        manager.refreshOfflineStatesNow()
        assertEquals(OfflineDownloadState.CloudOnly, manager.states.value[OfflineItemKey.book(bookId)])
        assertEquals(OfflineDownloadState.CloudOnly, manager.states.value[OfflineItemKey.source(sourceUrl)])
        observedStates.add(manager.states.value[OfflineItemKey.book(bookId)])

        // Tap cloud icon on source card -> immediately Queued
        manager.downloadSourceOffline(sourceUrl)
        assertEquals(OfflineDownloadState.Queued, manager.states.value[OfflineItemKey.book(bookId)])
        assertEquals(OfflineDownloadState.Queued, manager.states.value[OfflineItemKey.source(sourceUrl)])
        observedStates.add(manager.states.value[OfflineItemKey.book(bookId)])

        // Worker starts -> Downloading(0.25f)
        runCurrent()
        assertEquals(OfflineDownloadState.Downloading(0.25f), manager.states.value[OfflineItemKey.book(bookId)])
        assertEquals(OfflineDownloadState.Downloading(0.25f), manager.states.value[OfflineItemKey.source(sourceUrl)])
        observedStates.add(manager.states.value[OfflineItemKey.book(bookId)])

        // Advance chunk 1 -> Downloading(0.75f)
        chunk1Gate.complete(Unit)
        runCurrent()
        assertEquals(OfflineDownloadState.Downloading(0.75f), manager.states.value[OfflineItemKey.book(bookId)])
        observedStates.add(manager.states.value[OfflineItemKey.book(bookId)])

        // Complete chunk 2 -> Offline (removed from map!)
        chunk2Gate.complete(Unit)
        advanceUntilIdle()
        assertNull(manager.states.value[OfflineItemKey.book(bookId)])
        assertNull(manager.states.value[OfflineItemKey.source(sourceUrl)])
        observedStates.add(manager.states.value[OfflineItemKey.book(bookId)])

        assertEquals(
            listOf(
                OfflineDownloadState.CloudOnly,
                OfflineDownloadState.Queued,
                OfflineDownloadState.Downloading(0.25f),
                OfflineDownloadState.Downloading(0.75f),
                null
            ),
            observedStates
        )
    }

    @Test
    fun errorRecoveryRevertsCleanlyToCloudOnlyAndAllowsRetry() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val gate = DownloadPriorityGate()
        val articleId = "art-1"
        val remainingArticles = linkedMapOf(articleId to articleInfo(articleId))
        var attempts = 0
        val events = mutableListOf<OfflineDownloadEvent>()

        val manager = OfflineDownloadManager(
            priorityGate = gate,
            detector = { OfflineCompletenessSnapshot(incompleteArticles = remainingArticles.toMap()) },
            downloadBook = { _, _, _ -> },
            downloadArticle = { id, beforeChunk, onProgress ->
                attempts++
                beforeChunk()
                onProgress(0.3f)
                if (attempts == 1) {
                    throw IOException("network timeout")
                }
                remainingArticles.remove(id)
                onProgress(1f)
            },
            scope = this,
            dispatcher = dispatcher
        )

        val eventJob = launch(dispatcher) {
            manager.events.collect { events.add(it) }
        }
        runCurrent()

        manager.refreshOfflineStatesNow()
        assertEquals(OfflineDownloadState.CloudOnly, manager.states.value[OfflineItemKey.article(articleId)])

        // First attempt fails -> reverts to CloudOnly + emits failure event
        manager.downloadArticleOffline(articleId)
        advanceUntilIdle()
        assertEquals(OfflineDownloadState.CloudOnly, manager.states.value[OfflineItemKey.article(articleId)])
        assertEquals(1, events.size)
        assertTrue((events.first() as OfflineDownloadEvent.Failed).message.contains("network timeout"))

        // Second tap retries and succeeds -> Offline (removed from map)
        manager.downloadArticleOffline(articleId)
        advanceUntilIdle()
        assertNull(manager.states.value[OfflineItemKey.article(articleId)])
        assertEquals(2, attempts)
        eventJob.cancel()
    }

    @Test
    fun priority1CatalogAndForegroundPreemptsPriority2UserOfflineDownload() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val gate = DownloadPriorityGate()
        val bookId = "book-p2"
        val remainingBooks = linkedMapOf(bookId to bookInfo(bookId))
        val trace = mutableListOf<String>()
        val catalogGate = CompletableDeferred<Unit>()
        val p2Chunk1Done = CompletableDeferred<Unit>()
        val p2ContinueToChunk2 = CompletableDeferred<Unit>()
        val foregroundGate = CompletableDeferred<Unit>()

        val manager = OfflineDownloadManager(
            priorityGate = gate,
            detector = { OfflineCompletenessSnapshot(incompleteBooks = remainingBooks.toMap()) },
            downloadBook = { id, beforeChunk, onProgress ->
                beforeChunk()
                trace.add("P2:chunk1")
                onProgress(0.5f)
                p2Chunk1Done.complete(Unit)
                p2ContinueToChunk2.await()
                beforeChunk()
                trace.add("P2:chunk2")
                remainingBooks.remove(id)
                onProgress(1f)
            },
            downloadArticle = { _, _, _ -> },
            scope = this,
            dispatcher = dispatcher
        )
        manager.refreshOfflineStatesNow()

        // 1. Priority 1 catalog sync starts first
        val catalogJob = launch(dispatcher) {
            gate.withCatalogOrForeground {
                trace.add("P1:catalog:start")
                catalogGate.await()
                trace.add("P1:catalog:end")
            }
        }
        runCurrent()

        // User taps book while Priority 1 catalog sync is running -> stays Queued until catalog sync finishes
        manager.downloadBookOffline(bookId)
        runCurrent()
        assertEquals(listOf("P1:catalog:start"), trace)
        assertEquals(OfflineDownloadState.Queued, manager.states.value[OfflineItemKey.book(bookId)])

        // Finish catalog sync -> Priority 2 runs chunk 1
        catalogGate.complete(Unit)
        catalogJob.join()
        p2Chunk1Done.await()
        assertEquals(listOf("P1:catalog:start", "P1:catalog:end", "P2:chunk1"), trace)

        // 2. Priority 1 foreground reader starts between chunk 1 and chunk 2 -> preempts Priority 2 immediately!
        val readerJob = launch(dispatcher) {
            gate.withCatalogOrForeground {
                trace.add("P1:reader:start")
                foregroundGate.await()
                trace.add("P1:reader:end")
            }
        }
        runCurrent()
        p2ContinueToChunk2.complete(Unit)
        runCurrent()
        // Priority 2 MUST NOT execute chunk 2 while foreground reader holds Priority 1!
        assertFalse("P2:chunk2" in trace)

        // Finish foreground reader -> Priority 2 resumes and completes chunk 2
        foregroundGate.complete(Unit)
        readerJob.join()
        advanceUntilIdle()
        assertEquals(
            listOf("P1:catalog:start", "P1:catalog:end", "P2:chunk1", "P1:reader:start", "P1:reader:end", "P2:chunk2"),
            trace
        )
        assertNull(manager.states.value[OfflineItemKey.book(bookId)])
    }

    @Test
    fun priority2UserDownloadPreemptsPriority3BackgroundPrefetchAndResumesAfterward() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val gate = DownloadPriorityGate()
        val bookA = "book-user-tap"
        val bookB = "book-bg-prefetch"
        val remainingBooks = linkedMapOf(
            bookB to bookInfo(bookB),
            bookA to bookInfo(bookA)
        )
        val trace = mutableListOf<String>()
        val bgChunk1Started = CompletableDeferred<Unit>()
        val allowBgNextStep = CompletableDeferred<Unit>()

        val manager = OfflineDownloadManager(
            priorityGate = gate,
            detector = { OfflineCompletenessSnapshot(incompleteBooks = remainingBooks.toMap()) },
            downloadBook = { id, beforeChunk, onProgress ->
                if (id == bookB) {
                    beforeChunk()
                    trace.add("P3:$id:chunk1")
                    bgChunk1Started.complete(Unit)
                    allowBgNextStep.await()
                    beforeChunk()
                    trace.add("P3:$id:chunk2")
                    remainingBooks.remove(id)
                } else {
                    beforeChunk()
                    trace.add("P2:$id:chunk1")
                    onProgress(0.5f)
                    beforeChunk()
                    trace.add("P2:$id:chunk2")
                    remainingBooks.remove(id)
                    onProgress(1f)
                }
            },
            downloadArticle = { _, _, _ -> },
            canRunBackgroundPrefetch = { true },
            scope = this,
            dispatcher = dispatcher
        )

        manager.refreshOfflineStatesNow()
        // Start Priority 3 background full-library prefetch -> begins bookB chunk 1
        manager.scheduleBackgroundFullLibraryPrefetch()
        runCurrent()
        bgChunk1Started.await()
        assertEquals(listOf("P3:$bookB:chunk1"), trace)

        // User taps bookA (Priority 2) -> Priority 3 pauses before chunk 2, Priority 2 runs bookA to completion!
        manager.downloadBookOffline(bookA)
        allowBgNextStep.complete(Unit)
        advanceUntilIdle()

        assertEquals(
            listOf(
                "P3:$bookB:chunk1",
                "P2:$bookA:chunk1",
                "P2:$bookA:chunk2",
                "P3:$bookB:chunk2"
            ),
            trace
        )
        assertTrue(manager.states.value.isEmpty())
    }

    @Test
    fun strictThreeTierOrderingRunsCatalogBeforeUserTapBeforeBackgroundPrefetch() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val gate = DownloadPriorityGate()
        val bookUser = "book-tier2"
        val bookBg = "book-tier3"
        val remainingBooks = linkedMapOf(
            bookBg to bookInfo(bookBg),
            bookUser to bookInfo(bookUser)
        )
        val order = mutableListOf<String>()
        val tier1Release = CompletableDeferred<Unit>()

        val manager = OfflineDownloadManager(
            priorityGate = gate,
            detector = { OfflineCompletenessSnapshot(incompleteBooks = remainingBooks.toMap()) },
            downloadBook = { id, beforeChunk, onProgress ->
                beforeChunk()
                order.add(if (id == bookUser) "tier2:$id" else "tier3:$id")
                remainingBooks.remove(id)
                onProgress(1f)
            },
            downloadArticle = { _, _, _ -> },
            canRunBackgroundPrefetch = { true },
            scope = this,
            dispatcher = dispatcher
        )
        manager.refreshOfflineStatesNow()

        // Hold Priority 1 active while enqueueing BOTH Priority 3 and Priority 2
        val tier1Job = launch(dispatcher) {
            gate.withCatalogOrForeground {
                order.add("tier1:catalog")
                tier1Release.await()
            }
        }
        runCurrent()

        manager.scheduleBackgroundFullLibraryPrefetch()
        manager.downloadBookOffline(bookUser)
        runCurrent()
        // Neither Tier 2 nor Tier 3 may start while Tier 1 is running
        assertEquals(listOf("tier1:catalog"), order)

        // Release Tier 1 -> Tier 2 runs BEFORE Tier 3!
        tier1Release.complete(Unit)
        tier1Job.join()
        advanceUntilIdle()

        assertEquals(
            listOf("tier1:catalog", "tier2:$bookUser", "tier3:$bookBg"),
            order
        )
        assertTrue(manager.states.value.isEmpty())
    }

    @Test
    fun tappingActivePriority3ItemPromotesToPriority2WithoutConcurrentCollision() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val gate = DownloadPriorityGate()
        val bookId = "book-promoted"
        val remainingBooks = linkedMapOf(bookId to bookInfo(bookId))
        val bgStarted = CompletableDeferred<Unit>()
        val bgWait = CompletableDeferred<Unit>()
        var concurrentCount = 0
        var maxConcurrent = 0
        val trace = mutableListOf<String>()

        val manager = OfflineDownloadManager(
            priorityGate = gate,
            detector = { OfflineCompletenessSnapshot(incompleteBooks = remainingBooks.toMap()) },
            downloadBook = { id, beforeChunk, onProgress ->
                concurrentCount++
                maxConcurrent = maxOf(maxConcurrent, concurrentCount)
                try {
                    beforeChunk()
                    if (!bgStarted.isCompleted) {
                        trace.add("bg:start")
                        bgStarted.complete(Unit)
                        bgWait.await()
                    } else {
                        trace.add("user:start")
                        onProgress(0.5f)
                        beforeChunk()
                        remainingBooks.remove(id)
                        onProgress(1f)
                        trace.add("user:done")
                    }
                } finally {
                    concurrentCount--
                }
            },
            downloadArticle = { _, _, _ -> },
            canRunBackgroundPrefetch = { true },
            scope = this,
            dispatcher = dispatcher
        )
        manager.refreshOfflineStatesNow()
        manager.scheduleBackgroundFullLibraryPrefetch()
        runCurrent()
        bgStarted.await()

        // User taps the exact book currently being prefetched in background
        manager.downloadBookOffline(bookId)
        advanceUntilIdle()

        assertEquals(1, maxConcurrent)
        assertEquals(listOf("bg:start", "user:start", "user:done"), trace)
        assertTrue(manager.states.value.isEmpty())
    }

    @Test
    fun uploadingStateTakesPrecedenceOverCloudOnlyQueuedAndDownloadingAndClearsCleanly() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val gate = DownloadPriorityGate()
        val cloudBookId = "book-cloud-only"
        val downloadingBookId = "book-downloading"
        val localOnlyBookId = "book-local-upload"
        val localSourceUrl = "https://watchrss.local/import-txt-novel/$localOnlyBookId"
        val remainingBooks = linkedMapOf(
            cloudBookId to bookInfo(cloudBookId),
            downloadingBookId to bookInfo(downloadingBookId)
        )
        val downloadHold = CompletableDeferred<Unit>()
        val uploadFlow = MutableStateFlow<Map<String, OfflineDownloadState.Uploading>>(emptyMap())

        val manager = OfflineDownloadManager(
            priorityGate = gate,
            detector = {
                OfflineCompletenessSnapshot(
                    incompleteBooks = remainingBooks.toMap(),
                    sourceUrlToBookId = remainingBooks.values.flatMap { info ->
                        info.sourceUrls.map { it to info.bookId }
                    }.toMap()
                )
            },
            downloadBook = { id, beforeChunk, onProgress ->
                beforeChunk()
                onProgress(0.4f)
                downloadHold.await()
                remainingBooks.remove(id)
                onProgress(1f)
            },
            downloadArticle = { _, _, _ -> },
            scope = this,
            dispatcher = dispatcher
        )
        val bindJob = manager.bindUploadStates(uploadFlow, backgroundScope)

        manager.refreshOfflineStatesNow()
        assertEquals(OfflineDownloadState.CloudOnly, manager.states.value[OfflineItemKey.book(cloudBookId)])
        assertEquals(OfflineDownloadState.CloudOnly, manager.states.value[OfflineItemKey.book(downloadingBookId)])
        assertNull(manager.states.value[OfflineItemKey.book(localOnlyBookId)])

        // Start downloading downloadingBookId so it is actively Downloading(0.4f)
        manager.downloadBookOffline(downloadingBookId)
        runCurrent()
        assertEquals(OfflineDownloadState.Downloading(0.4f), manager.states.value[OfflineItemKey.book(downloadingBookId)])

        // Emit Uploading states for CloudOnly, Downloading, and locally-complete items (including out-of-range clamp check)
        uploadFlow.value = mapOf(
            OfflineItemKey.book(cloudBookId) to OfflineDownloadState.Uploading(0.25f),
            OfflineItemKey.book(downloadingBookId) to OfflineDownloadState.Uploading(0.6f),
            OfflineItemKey.book(localOnlyBookId) to OfflineDownloadState.Uploading(1.5f),
            OfflineItemKey.source(localSourceUrl) to OfflineDownloadState.Uploading(-0.2f)
        )
        runCurrent()

        assertEquals(OfflineDownloadState.Uploading(0.25f), manager.states.value[OfflineItemKey.book(cloudBookId)])
        assertEquals(OfflineDownloadState.Uploading(0.6f), manager.states.value[OfflineItemKey.book(downloadingBookId)])
        assertEquals(OfflineDownloadState.Uploading(1f), manager.states.value[OfflineItemKey.book(localOnlyBookId)])
        assertEquals(OfflineDownloadState.Uploading(0f), manager.states.value[OfflineItemKey.source(localSourceUrl)])

        // Clear upload states -> CloudOnly and Downloading resume cleanly, local-only item hides badge
        uploadFlow.value = emptyMap()
        runCurrent()

        assertEquals(OfflineDownloadState.CloudOnly, manager.states.value[OfflineItemKey.book(cloudBookId)])
        assertEquals(OfflineDownloadState.Downloading(0.4f), manager.states.value[OfflineItemKey.book(downloadingBookId)])
        assertNull(manager.states.value[OfflineItemKey.book(localOnlyBookId)])
        assertNull(manager.states.value[OfflineItemKey.source(localSourceUrl)])

        downloadHold.complete(Unit)
        advanceUntilIdle()
        bindJob.cancel()
        assertNull(manager.states.value[OfflineItemKey.book(downloadingBookId)])
    }

    @Test
    fun backToBackUserEnqueuesNeverRunTwoWorkersConcurrently() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val gate = DownloadPriorityGate()
        val remaining = linkedMapOf(
            "book-1" to bookInfo("book-1"),
            "book-2" to bookInfo("book-2"),
            "book-3" to bookInfo("book-3")
        )
        var inFlight = 0
        var maxConcurrent = 0
        val completedOrder = mutableListOf<String>()
        val firstGate = CompletableDeferred<Unit>()

        val manager = OfflineDownloadManager(
            priorityGate = gate,
            detector = { OfflineCompletenessSnapshot(incompleteBooks = remaining.toMap()) },
            downloadBook = { id, beforeChunk, onProgress ->
                beforeChunk()
                inFlight++
                if (inFlight > maxConcurrent) maxConcurrent = inFlight
                try {
                    onProgress(0.5f)
                    if (id == "book-1") firstGate.await()
                    remaining.remove(id)
                    completedOrder.add(id)
                    onProgress(1f)
                } finally {
                    inFlight--
                }
            },
            downloadArticle = { _, _, _ -> },
            scope = this,
            dispatcher = dispatcher
        )

        manager.refreshOfflineStatesNow()
        // Enqueue 3 targets back-to-back BEFORE dispatcher runs the LAZY worker.
        manager.downloadBookOffline("book-1")
        manager.downloadBookOffline("book-2")
        manager.downloadBookOffline("book-3")
        runCurrent()

        assertEquals(1, maxConcurrent)
        assertEquals(OfflineDownloadState.Downloading(0.5f), manager.states.value[OfflineItemKey.book("book-1")])
        assertEquals(OfflineDownloadState.Queued, manager.states.value[OfflineItemKey.book("book-2")])
        assertEquals(OfflineDownloadState.Queued, manager.states.value[OfflineItemKey.book("book-3")])

        firstGate.complete(Unit)
        advanceUntilIdle()

        assertEquals(1, maxConcurrent)
        assertEquals(listOf("book-1", "book-2", "book-3"), completedOrder)
    }

    @Test
    fun cancelledBackgroundPrefetchFinallyDoesNotWipeNewlyScheduledPrefetch() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val gate = DownloadPriorityGate()
        val remaining = linkedMapOf("book-bg" to bookInfo("book-bg"))
        val firstStarted = CompletableDeferred<Unit>()
        val secondHold = CompletableDeferred<Unit>()
        var starts = 0

        val manager = OfflineDownloadManager(
            priorityGate = gate,
            detector = { OfflineCompletenessSnapshot(incompleteBooks = remaining.toMap()) },
            downloadBook = { id, beforeChunk, _ ->
                starts++
                beforeChunk()
                if (starts == 1) {
                    firstStarted.complete(Unit)
                    CompletableDeferred<Unit>().await()
                } else {
                    secondHold.await()
                    remaining.remove(id)
                }
            },
            downloadArticle = { _, _, _ -> },
            scope = this,
            dispatcher = dispatcher
        )

        manager.scheduleBackgroundFullLibraryPrefetch()
        runCurrent()
        assertTrue(firstStarted.isCompleted)

        // Cancel old prefetch and immediately schedule a new one before old finally executes.
        manager.cancelBackgroundPrefetch()
        manager.scheduleBackgroundFullLibraryPrefetch()
        runCurrent()

        // Calling schedule again while the new job is active must NOT spawn a 3rd loop
        // (would happen if the old cancelled job's finally had nulled backgroundLoopJob!).
        manager.scheduleBackgroundFullLibraryPrefetch()
        runCurrent()
        assertEquals(2, starts)

        secondHold.complete(Unit)
        advanceUntilIdle()
        assertEquals(2, starts)
        assertTrue(remaining.isEmpty())
    }

    @Test
    fun progressNotificationsQuantizeSubPercentTicksToOnePercentSteps() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val gate = DownloadPriorityGate()
        val remaining = linkedMapOf("book-q" to bookInfo("book-q"))
        val emissions = mutableListOf<OfflineDownloadState?>()

        val manager = OfflineDownloadManager(
            priorityGate = gate,
            detector = { OfflineCompletenessSnapshot(incompleteBooks = remaining.toMap()) },
            downloadBook = { id, beforeChunk, onProgress ->
                beforeChunk()
                // Multiple sub-1% ticks around 12% should coalesce to a single 0.12f emission
                onProgress(0.121f)
                onProgress(0.122f)
                onProgress(0.124f)
                // Jump to 13% -> emits 0.13f
                onProgress(0.131f)
                remaining.remove(id)
                onProgress(1f)
            },
            downloadArticle = { _, _, _ -> },
            scope = this,
            dispatcher = dispatcher
        )

        manager.refreshOfflineStatesNow()
        val collectJob = launch(kotlinx.coroutines.Dispatchers.Unconfined) {
            manager.states.collect { map ->
                emissions.add(map[OfflineItemKey.book("book-q")])
            }
        }
        try {
            manager.downloadBookOffline("book-q")
            advanceUntilIdle()
        } finally {
            collectJob.cancel()
        }

        val downloadingEmissions = emissions.filterIsInstance<OfflineDownloadState.Downloading>()
        assertEquals(
            listOf(
                OfflineDownloadState.Downloading(0f),
                OfflineDownloadState.Downloading(0.12f),
                OfflineDownloadState.Downloading(0.13f),
                OfflineDownloadState.Downloading(1f)
            ),
            downloadingEmissions
        )
    }
}

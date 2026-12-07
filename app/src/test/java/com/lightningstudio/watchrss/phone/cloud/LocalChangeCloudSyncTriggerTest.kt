package com.lightningstudio.watchrss.phone.cloud

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LocalChangeCloudSyncTriggerTest {
    @Test fun triggersImmediatelyAndAcknowledgesSyncedSequenceOnCompletion() = runTest {
        val gate = BluetoothCloudChangeGate()
        val sequence = AtomicLong(42L)
        val calls = AtomicInteger(0)
        val trigger = LocalChangeCloudSyncTrigger(
            scope = backgroundScope,
            canSync = { true },
            currentSequence = { sequence.get() },
            syncNow = {
                calls.incrementAndGet()
                true
            },
            acknowledgeSequence = gate::acknowledge
        )

        trigger.request()
        runCurrent()

        assertEquals(1, calls.get())
        assertFalse(gate.awaitAutomaticSync(42L))
        assertTrue(gate.awaitAutomaticSync(43L))
    }

    @Test fun skipsWhenSessionIsUnavailable() = runTest {
        val calls = AtomicInteger(0)
        val trigger = LocalChangeCloudSyncTrigger(
            scope = backgroundScope,
            canSync = { false },
            currentSequence = { 10L },
            syncNow = {
                calls.incrementAndGet()
                true
            },
            acknowledgeSequence = {}
        )

        trigger.request()
        runCurrent()

        assertEquals(0, calls.get())
    }

    @Test fun doesNotAcknowledgeSequenceWhenSyncFailsOrIsIncomplete() = runTest {
        val gate = BluetoothCloudChangeGate()
        var shouldThrow = false
        val trigger = LocalChangeCloudSyncTrigger(
            scope = backgroundScope,
            canSync = { true },
            currentSequence = { 15L },
            syncNow = {
                if (shouldThrow) throw IllegalStateException("offline")
                false
            },
            acknowledgeSequence = gate::acknowledge
        )

        trigger.request()
        runCurrent()
        assertTrue(gate.awaitAutomaticSync(15L))

        shouldThrow = true
        trigger.request()
        runCurrent()
        assertTrue(gate.awaitAutomaticSync(15L))
    }

    @Test fun coalescesConcurrentRequestsDuringInFlightSyncIntoSingleFollowUpRound() = runTest {
        val gate = BluetoothCloudChangeGate()
        val sequence = AtomicLong(100L)
        val firstSyncStarted = CompletableDeferred<Unit>()
        val releaseFirstSync = CompletableDeferred<Unit>()
        val calls = AtomicInteger(0)
        val trigger = LocalChangeCloudSyncTrigger(
            scope = backgroundScope,
            canSync = { true },
            currentSequence = { sequence.get() },
            syncNow = {
                val round = calls.incrementAndGet()
                if (round == 1) {
                    firstSyncStarted.complete(Unit)
                    releaseFirstSync.await()
                }
                true
            },
            acknowledgeSequence = gate::acknowledge
        )

        trigger.request()
        runCurrent()
        assertTrue(firstSyncStarted.isCompleted)
        assertEquals(1, calls.get())

        // Multiple new imports finish while round 1 is still uploading.
        sequence.set(101L)
        trigger.request()
        sequence.set(102L)
        trigger.request()
        sequence.set(103L)
        trigger.request()
        runCurrent()
        assertEquals(1, calls.get())

        // Releasing round 1 runs exactly one coalesced follow-up round and acknowledges 103.
        releaseFirstSync.complete(Unit)
        runCurrent()

        assertEquals(2, calls.get())
        assertFalse(gate.awaitAutomaticSync(103L))
        assertTrue(gate.awaitAutomaticSync(104L))
    }
}

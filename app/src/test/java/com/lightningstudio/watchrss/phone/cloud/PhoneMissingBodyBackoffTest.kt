package com.lightningstudio.watchrss.phone.cloud

import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class PhoneMissingBodyBackoffTest {
    @Test fun repeatedMissingBodyDoesNotReplayAnUnchangedHeadEveryFourSeconds() = runBlocking {
        var now = 0L
        val poller = PhoneCloudHeadPoller({ now }) { -1_000 }
        val probes = mutableListOf<Long>()
        val attempts = mutableListOf<Long>()
        for (tick in 0..225) {
            now = tick * 4000L
            poller.check(listOf("v3", "owner"), {
                assertEquals(null, it) // never acknowledge an incomplete round
                probes.add(now)
                CloudHeadReply.Head("A", 5_000)
            }, { attempts.add(now); CloudHeadSyncOutcome.MISSING_BODY }, { false })
            if (tick == 7) assertEquals(listOf(0L, 20_000L), attempts)
        }
        assertEquals(226, probes.size)
        assertEquals(listOf(0L, 20_000L, 60_000L, 140_000L, 300_000L, 600_000L, 900_000L), attempts)
    }

    @Test fun changedHeadOwnerAndNetworkRecoveryBypassOnlyTheMissingBodyDelay() = runBlocking {
        var now = 0L
        val poller = PhoneCloudHeadPoller({ now }) { 0 }
        val attempts = mutableListOf<Long>()
        suspend fun step(owner: String, tag: String, result: CloudHeadSyncOutcome = CloudHeadSyncOutcome.MISSING_BODY) {
            poller.check(listOf("v3", owner), { CloudHeadReply.Head(tag, 5_000) },
                { attempts += now; result }, { false })
            now += 5_000
        }
        step("A", "first")
        step("A", "first")
        step("A", "second")
        step("B", "second")
        step("B", "second")
        step("B", "second")
        step("B", "second")
        step("B", "second")
        poller.check(listOf("v3", "B"), { throw IOException("offline") }, { error("offline") }, { false })
        now += 20_000
        step("B", "second", CloudHeadSyncOutcome.COMPLETE)
        step("B", "second")
        step("B", "third", CloudHeadSyncOutcome.RETRY)
        step("B", "third", CloudHeadSyncOutcome.COMPLETE)
        assertEquals(listOf(0L, 10_000L, 15_000L, 35_000L, 60_000L, 70_000L, 75_000L), attempts)
    }

    @Test fun missingDuringLocalRecoveryDoesNotKeepAnOldAcknowledgement() = runBlocking {
        var now = 0L
        val poller = PhoneCloudHeadPoller({ now }) { 0 }
        val attempts = mutableListOf<Long>()
        for (tick in 0..6) {
            now = tick * 5_000L
            poller.check(listOf("v3", "A"), { tag ->
                if (tick in 2..5) assertEquals(null, tag)
                CloudHeadReply.Head("same", 5_000)
            }, {
                attempts += now
                if (tick == 1) CloudHeadSyncOutcome.MISSING_BODY else CloudHeadSyncOutcome.COMPLETE
            }, { tick == 1 })
        }
        assertEquals(listOf(0L, 5_000L, 25_000L), attempts)
    }

    @Test fun newDefaultNetworkCanRecoverAnUnchangedHeadImmediately() = runBlocking {
        var now = 0L
        val poller = PhoneCloudHeadPoller({ now }) { 0 }
        val attempts = mutableListOf<Long>()
        for (network in listOf(1L, 1L, 2L, 2L)) {
            poller.check(listOf("v3", "A"), { CloudHeadReply.Head("same", 5_000) }, {
                attempts += now
                if (network == 1L) CloudHeadSyncOutcome.MISSING_BODY else CloudHeadSyncOutcome.COMPLETE
            }, { false }, networkHandle = network)
            now += 5_000
        }
        assertEquals(listOf(0L, 10_000L), attempts)
    }
}

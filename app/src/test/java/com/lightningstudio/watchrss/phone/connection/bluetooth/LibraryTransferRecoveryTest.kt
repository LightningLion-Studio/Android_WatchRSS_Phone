package com.lightningstudio.watchrss.phone.connection.bluetooth

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LibraryTransferRecoveryTest {
    @Test
    fun discoveryRetriesEmptySearchesUntilThirdFailureOrDeviceFound() = runBlocking {
        for (found in listOf(false, true)) {
            val waits = mutableListOf<Long>()
            val searches = mutableListOf<Int>()
            val watch = PhoneBluetoothWatchDevice("watch", "00:00:00:00:00:01", 1, "watch")
            val result = runCatching {
                discoverLibraryWithRetry(BluetoothOperationBudget { 0L }, { waits += it }) { attempt ->
                    searches += attempt
                    PhoneBluetoothProbeTargets(if (found && attempt == 3) listOf(watch) else emptyList())
                }
            }
            assertEquals(listOf(1, 2, 3), searches)
            assertEquals(listOf(8_000L, 8_000L), waits)
            if (found) assertEquals(listOf(watch), result.getOrThrow().devices)
            else assertTrue(result.exceptionOrNull() is LibraryReconnectLimit)
        }
    }

    @Test
    fun thirdDisconnectWithinTenSecondsStopsBeforeSearchingAgain() = runBlocking {
        var clock = 0L
        val searches = mutableListOf<Int>()
        val recovery = LibrarySyncRecovery(
            now = { clock }, pause = { error("a successful search needs no pause") },
            reconnect = { assertTrue(it) }, onInterrupted = {}, onSearch = { searches += it },
            onReady = {}
        )
        val failure = runCatching {
            recovery.run {
                clock += 5_000L
                throw IOException("link lost")
            }
        }.exceptionOrNull()
        assertTrue(failure is LibraryDisconnectLimit)
        assertEquals(listOf(1, 1), searches)
    }

    @Test
    fun newConfirmedProgressResetsTheStreakDespitePreviouslyFailedSearches() = runBlocking {
        var clock = 0L
        var units = 0
        var unavailable = true
        val waits = mutableListOf<Long>()
        val searches = mutableListOf<Int>()
        val recovery = LibrarySyncRecovery(
            now = { clock }, pause = { waits += it; clock += it },
            reconnect = { if (unavailable) { unavailable = false; throw LibraryBluetoothUnavailable() } },
            onInterrupted = { unavailable = true }, onSearch = { searches += it }, onReady = {}
        )
        val result = recovery.run {
            if (units++ < 4) {
                if (units == 3) recovery.confirmedProgress("receiveBookChunk", "book|hash|0")
                clock += 6_000L
                throw IOException("link lost")
            }
            "resumed"
        }
        assertEquals("resumed", result)
        assertEquals(List(4) { 8_000L }, waits)
        assertEquals(List(4) { listOf(1, 2) }.flatten(), searches)
    }

    @Test
    fun legacyAndBinaryShareTheTenSecondWindowAcrossHandoff() = runBlocking {
        var clock = 0L
        val budget = BluetoothOperationBudget { clock }
        var attempts = 0
        val legacy = LibrarySyncRecovery(
            now = { clock }, pause = {}, reconnect = {}, onInterrupted = {},
            onSearch = {}, onReady = {}, budget = budget
        )
        legacy.run {
            if (attempts++ < 2) { clock += 4_000L; throw PhysicalSyncDisconnect(java.io.EOFException("legacy link lost")) }
        }
        val binary = LibraryTransferRecovery({ clock }, {}, {}, budget)
        val stopped = runCatching {
            binary.handoff(openReady = { binary.observe(1) }) {
                clock += 2_000L
                throw LibraryTransportFailure(1, java.io.EOFException("binary link lost"))
            }
        }.exceptionOrNull()
        assertTrue(stopped is LibraryDisconnectLimit)
    }

    @Test
    fun thirdFailedSearchStopsWithoutAnotherPause() = runBlocking {
        val waits = mutableListOf<Long>()
        val failed = mutableListOf<Int>()
        val recovery = LibrarySyncRecovery(
            now = { 0L }, pause = { waits += it }, reconnect = { throw IOException("no peer") },
            onInterrupted = {}, onSearch = {}, onSearchFailed = { failed += it }, onReady = { error("no peer") }
        )
        val result = runCatching { recovery.search(confirmAccount = false) }.exceptionOrNull()
        assertTrue(result is LibraryReconnectLimit)
        assertEquals(listOf(1, 2, 3), failed)
        assertEquals(listOf(8_000L, 8_000L), waits)
    }

    @Test
    fun cancellationAndProtocolRejectionNeverStartAReconnect() = runBlocking {
        val recovery = LibrarySyncRecovery(
            now = { 0L }, pause = { error("no pause expected") }, reconnect = { error("no reconnect expected") },
            onInterrupted = { error("no transport failure expected") }, onSearch = {}, onReady = {}
        )
        val cancellation = runCatching { recovery.run { throw CancellationException("cancelled") } }.exceptionOrNull()
        val rejection = runCatching { recovery.run { throw IllegalArgumentException("socket closed") } }.exceptionOrNull()
        assertTrue(cancellation is CancellationException)
        assertTrue(rejection is IllegalArgumentException)
    }

    @Test fun onlyTaggedWireBreaksEnterAnOperationRecoveryWindow() = runBlocking {
        val failures = listOf(IOException("local file"), java.io.EOFException("local file"),
            java.net.SocketTimeoutException("request deadline"), LibraryBluetoothUnavailable())
        val recovery = LibrarySyncRecovery({0L},{},{error("unexpected reconnect")},{error("not a link break")},{},
            onReady={}, budget=BluetoothOperationBudget {0L})
        for (failure in failures) {
            val thrown = runCatching { recovery.run { throw failure } }.exceptionOrNull()
            assertEquals(failure.javaClass, thrown?.javaClass)
            assertEquals(failure.message, thrown?.message)
        }
    }
}

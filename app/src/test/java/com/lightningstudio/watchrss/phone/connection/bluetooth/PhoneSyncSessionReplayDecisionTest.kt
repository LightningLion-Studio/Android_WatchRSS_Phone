package com.lightningstudio.watchrss.phone.connection.bluetooth

import com.lightningstudio.watchrss.phone.connection.ip.IpTransportKind
import com.lightningstudio.watchrss.phone.connection.ip.PhoneIpSyncSession
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.SocketTimeoutException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

class PhoneSyncSessionReplayDecisionTest {
    @Test
    fun openingPairingUi_isNotTransparentlyReplayedAfterAnAmbiguousResponse() {
        assertFalse(isSessionOperationSafeForTransparentReplay(BluetoothSyncProtocol.ACTION_OPEN_PAIRING))
    }
    @Test
    fun libraryExchange_isNotSafeForTransparentReplay() {
        assertFalse(
            isSessionOperationSafeForTransparentReplay(
                BluetoothSyncProtocol.ACTION_SYNC_LIBRARY
            )
        )
    }

    @Test
    fun bookWindowsAreNeverTransparentlyReplayedOnANewConnection() {
        assertFalse(isSessionOperationSafeForTransparentReplay("syncBooks"))
    }

    @Test
    fun ordinarySessionAction_remainsSafeForTransparentReplay() {
        assertTrue(
            isSessionOperationSafeForTransparentReplay(
                BluetoothSyncProtocol.ACTION_SYNC_ACCOUNT
            )
        )
    }

    @Test
    fun syncBooksManifestAndFinalBodyChunkUseExtendedReadTimeoutWithoutSlowingProbes() {
        assertEquals(
            PhoneBluetoothSyncClient.BOOK_MANIFEST_READ_TIMEOUT_MS,
            sessionReadInitialTimeoutMs(JSONObject().put("action", "syncBooks").put("phase", "manifest"))
        )
        assertEquals(
            PhoneBluetoothSyncClient.BOOK_MANIFEST_READ_TIMEOUT_MS,
            sessionReadInitialTimeoutMs(JSONObject().put("action", "syncBooks").put("phase", "body").put("chunkIndex", 2).put("chunkCount", 3))
        )
        assertNull(
            sessionReadInitialTimeoutMs(JSONObject().put("action", "syncBooks").put("phase", "body").put("chunkIndex", 0).put("chunkCount", 3))
        )
        assertNull(
            sessionReadInitialTimeoutMs(JSONObject().put("action", "syncBooks").put("phase", "readingSummary"))
        )
        assertNull(
            sessionReadInitialTimeoutMs(JSONObject().put("action", BluetoothSyncProtocol.ACTION_SYNC_ACCOUNT))
        )
    }

    @Test
    fun transportReadDeadlineBudgetExtendsInitialReadEvenWithBinaryAuthorizationWrapper() {
        val ipSession = PhoneIpSyncSession("watch", "book-manifest", IpTransportKind.WIFI_LAN, "192.0.2.1", {}, {}, readIdleTimeoutMs = 120L)
        val transport = PhoneSyncSession.Transport(
            inputStream = ipSession.inputStream,
            outputStream = ByteArrayOutputStream(),
            owner = "test",
            closeOnLegacyFallback = false,
            ipSession = ipSession,
            closeTransport = { ipSession.close() }
        ).apply {
            binaryAuthorization = {}
        }
        val task = FutureTask {
            transport.withReadDeadlineBudget(initialMs = 800L, progressMs = 120L) {
                transport.inputStream.read()
            }
        }
        val reader = Thread(task).apply { start() }
        try {
            Thread.sleep(250L)
            assertFalse("extended manifest budget must keep IP session alive past default 120ms timeout", ipSession.isClosed)
            ipSession.acceptBinary(byteArrayOf(42))
            assertEquals(42, task.get(2, TimeUnit.SECONDS))
        } finally {
            transport.close()
            reader.join(2_000L)
        }
    }

    @Test
    fun libraryBatchAckAndResponseUseExtendedFirstByteReadBudgetWithoutAffectingCursorOrProbes() {
        assertEquals(
            PhoneBluetoothSyncClient.LIBRARY_BATCH_ACK_READ_TIMEOUT_MS,
            libraryReadInitialTimeoutMs("libraryBatchAck")
        )
        assertEquals(
            PhoneBluetoothSyncClient.LIBRARY_RESPONSE_READ_TIMEOUT_MS,
            libraryReadInitialTimeoutMs("libraryResponse")
        )
        assertTrue(PhoneBluetoothSyncClient.LIBRARY_BATCH_ACK_READ_TIMEOUT_MS >= 90_000L)
        assertTrue(PhoneBluetoothSyncClient.LIBRARY_RESPONSE_READ_TIMEOUT_MS >= 90_000L)
        assertEquals(30_000L, PhoneBluetoothSyncClient.DEFAULT_READ_PROGRESS_TIMEOUT_MS)
        assertNull(libraryReadInitialTimeoutMs("sessionCursorResponse"))
        assertNull(libraryReadInitialTimeoutMs("probe"))
    }

    @Test
    fun libraryBatchAckReadBudgetAllowsSlowWatchCommitWhileKeepingMidFrameProgressTimeout() {
        val ackBytes = ByteArrayOutputStream().also { out ->
            BluetoothSyncProtocol.writeFrame(out, LibrarySyncPayload.articleBatchAck("phoneToWatch", 0, 5))
        }.toByteArray()

        val ipSession = PhoneIpSyncSession("watch", "library-batch-ack", IpTransportKind.WIFI_LAN, "192.0.2.1", {}, {}, readIdleTimeoutMs = 120L)
        val transport = PhoneSyncSession.Transport(
            inputStream = ipSession.inputStream,
            outputStream = ByteArrayOutputStream(),
            owner = "test",
            closeOnLegacyFallback = false,
            ipSession = ipSession,
            closeTransport = { ipSession.close() }
        ).apply {
            binaryAuthorization = {}
        }
        val readAckTask = FutureTask {
            transport.withReadDeadlineBudget(initialMs = 800L, progressMs = 120L) {
                BluetoothSyncProtocol.readFrame(transport.inputStream)
            }
        }
        val reader = Thread(readAckTask).apply { start() }
        try {
            Thread.sleep(250L)
            assertFalse("libraryBatchAck read budget must keep IP session alive past default 120ms timeout", ipSession.isClosed)
            ipSession.acceptBinary(ackBytes)
            val frame = readAckTask.get(2, TimeUnit.SECONDS)
            LibrarySyncPayload.requireArticleBatchAck(frame, "phoneToWatch", 0, 5)
        } finally {
            transport.close()
            reader.join(2_000L)
        }

        val stalledSession = PhoneIpSyncSession("watch", "library-batch-ack-stall", IpTransportKind.WIFI_LAN, "192.0.2.1", {}, {}, readIdleTimeoutMs = 120L)
        val stalledTransport = PhoneSyncSession.Transport(
            inputStream = stalledSession.inputStream,
            outputStream = ByteArrayOutputStream(),
            owner = "test",
            closeOnLegacyFallback = false,
            ipSession = stalledSession,
            closeTransport = { stalledSession.close() }
        ).apply {
            binaryAuthorization = {}
        }
        val stalledTask = FutureTask<Throwable?> {
            try {
                stalledTransport.withReadDeadlineBudget(initialMs = 800L, progressMs = 120L) {
                    BluetoothSyncProtocol.readFrame(stalledTransport.inputStream)
                }
                null
            } catch (error: Throwable) {
                error
            }
        }
        val stalledReader = Thread(stalledTask).apply { start() }
        try {
            Thread.sleep(250L)
            assertFalse(stalledSession.isClosed)
            stalledSession.acceptBinary(ackBytes.copyOf(2))
            val failure = stalledTask.get(2, TimeUnit.SECONDS)
            assertTrue(
                "stalled body after first bytes must still fail at progressMs, got $failure (cause=${failure?.cause})",
                failure is SocketTimeoutException || failure?.cause is SocketTimeoutException
            )
            assertTrue(stalledSession.isClosed)
        } finally {
            stalledTransport.close()
            stalledReader.join(2_000L)
        }
    }
}

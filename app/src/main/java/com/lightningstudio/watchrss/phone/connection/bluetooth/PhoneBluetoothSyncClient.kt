package com.lightningstudio.watchrss.phone.connection.bluetooth

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import com.lightningstudio.watchrss.phone.BuildConfig
import com.lightningstudio.watchrss.phone.connection.ip.PhoneIpSyncSession
import com.lightningstudio.watchrss.phone.connection.ip.PhoneIpSyncSessionRegistry
import com.lightningstudio.watchrss.phone.PhoneCompanionApplication
import com.lightningstudio.watchrss.phone.connection.bluetooth.b2.B2Routing
import com.lightningstudio.watchrss.phone.data.log.BluetoothDebugLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.isActive
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import com.lightningstudio.watchrss.phone.connection.ip.IpReadDeadline
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import com.lightningstudio.watchrss.phone.account.B2AccountFence
import com.lightningstudio.watchrss.phone.connection.bluetooth.b2.B2Exception
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resume

data class BluetoothSyncExchange(
    val deviceName: String,
    val deviceAddress: String,
    val request: JSONObject,
    val response: JSONObject,
    val appliedAckWritten: Boolean = false
)

data class BluetoothLibrarySyncExchange(
    val deviceName: String,
    val deviceAddress: String,
    val cursorResponse: JSONObject? = null,
    val request: JSONObject,
    val manifestResponse: JSONObject,
    val articleRequestFrameCount: Int,
    val responseFrameCount: Int,
    val response: JSONObject
)

/** A protocol rejection is not a reconnectable IO error and cannot confirm any cursor. */
internal class LibrarySyncRejectedException(response: JSONObject) :
    IllegalArgumentException(watchBluetoothFailureMessage(response)) {
    // Keep only the classification. A peer's message, IDs or payload are not diagnostic codes.
    val metadataMismatch = response.isArticleMetadataMismatch()
    val busy = response.optString("errorCode") == "library_busy"
}

private fun requireLibraryFrameAccepted(response: JSONObject) {
    requireAccountAccepted(response)
    if (!response.optBoolean("success", true) || response.optBoolean("fatalSession", false)) {
        throw LibrarySyncRejectedException(response)
    }
}

private fun requireBookFrameAccepted(request: JSONObject, response: JSONObject) {
    if (request.opt("action") != "syncBooks") return
    // A terminal rejection closes the watch connection. A positive ACK here hides
    // the actual failure behind an IOException and falsely confirms application.
    requireAccountAccepted(response)
    // A pull returns a package chunk, with the same body envelope as a push.
    val expectedPhase = when (val phase = request.optString("phase")) {
        "pull" -> "body"
        else -> phase
    }
    if (response.opt("success") != true || response.optBoolean("fatalSession") ||
        response.opt("action") != "syncBooks" || response.optInt("version") != 1 ||
        expectedPhase.isBlank() || response.opt("phase") != expectedPhase) {
        throw LibrarySyncRejectedException(response)
    }
}

private data class LibraryFrameStats(
    val frameCount: Int,
    val totalBytes: Long,
    val totalWireBytes: Long,
    val maxFrameBytes: Int,
    val articleCount: Int
)

private data class LibraryResponseRead(
    val response: JSONObject,
    val stats: LibraryFrameStats
)

internal fun isSessionOperationSafeForTransparentReplay(action: String): Boolean =
    action != BluetoothSyncProtocol.ACTION_CLEAR_LIBRARY && action != BluetoothSyncProtocol.ACTION_SYNC_LIBRARY && action != BluetoothSyncProtocol.ACTION_OPEN_PAIRING && action != "syncBooks" && action != "syncDomains"

internal fun sessionReadInitialTimeoutMs(request: JSONObject, installReadMs: Long? = null): Long? {
    if (installReadMs != null) return installReadMs
    if (request.optString("action") != "syncBooks") return null
    val phase = request.optString("phase")
    val finishingBody = phase == "body" &&
        request.optInt("chunkCount", 0) > 0 &&
        request.optInt("chunkIndex", -1) + 1 == request.optInt("chunkCount", 0)
    return if (phase == "manifest" || finishingBody) PhoneBluetoothSyncClient.BOOK_MANIFEST_READ_TIMEOUT_MS else null
}

internal fun libraryReadInitialTimeoutMs(label: String): Long? = when (label) {
    "libraryBatchAck" -> PhoneBluetoothSyncClient.LIBRARY_BATCH_ACK_READ_TIMEOUT_MS
    "libraryResponse" -> PhoneBluetoothSyncClient.LIBRARY_RESPONSE_READ_TIMEOUT_MS
    else -> null
}

private class PreviewStreamStats {
    private var windowStartedAt = SystemClock.elapsedRealtime()
    private var sentFrames = 0
    private var sentBytes = 0L
    private var sendElapsedMs = 0L
    private var receivedFrames = 0
    private var receivedBytes = 0L
    private var receiveElapsedMs = 0L

    @Synchronized
    fun recordSend(bytes: Long, elapsedMs: Long): Map<String, Any?>? {
        sentFrames += 1
        sentBytes += bytes
        sendElapsedMs += elapsedMs
        return snapshotIfDue()
    }

    @Synchronized
    fun recordReceive(bytes: Long, elapsedMs: Long): Map<String, Any?>? {
        receivedFrames += 1
        receivedBytes += bytes
        receiveElapsedMs += elapsedMs
        return snapshotIfDue()
    }

    private fun snapshotIfDue(): Map<String, Any?>? {
        val now = SystemClock.elapsedRealtime()
        val durationMs = now - windowStartedAt
        if (durationMs < REPORT_INTERVAL_MS) return null
        val snapshot = mapOf(
            "durationMs" to durationMs,
            "sentFrames" to sentFrames,
            "sentFps" to framesPerSecond(sentFrames, durationMs),
            "sentBytes" to sentBytes,
            "averageSendMs" to average(sendElapsedMs, sentFrames),
            "receivedFrames" to receivedFrames,
            "receivedFps" to framesPerSecond(receivedFrames, durationMs),
            "receivedBytes" to receivedBytes,
            "averageReceiveMs" to average(receiveElapsedMs, receivedFrames)
        )
        windowStartedAt = now
        sentFrames = 0
        sentBytes = 0L
        sendElapsedMs = 0L
        receivedFrames = 0
        receivedBytes = 0L
        receiveElapsedMs = 0L
        return snapshot
    }

    private fun framesPerSecond(frames: Int, durationMs: Long): Double =
        if (durationMs <= 0L) 0.0 else frames * 1_000.0 / durationMs

    private fun average(total: Long, count: Int): Double =
        if (count <= 0) 0.0 else total.toDouble() / count

    private companion object {
        const val REPORT_INTERVAL_MS = 1_000L
    }
}

data class PhoneBluetoothWatchDevice(
    val name: String,
    val address: String,
    val uuidCount: Int,
    val remoteDeviceId: String = "",
    val bluetoothAddress: String = address,
    val supportsPersistentSession: Boolean = false,
    val appVersion: String? = null,
    val appVersionCode: Int? = null
) {
    val readerPreviewAddress: String
        get() = bluetoothAddress.ifBlank { address }
}

data class PhoneBluetoothWatchProbeResult(
    val device: PhoneBluetoothWatchDevice,
    val reachable: Boolean,
    val message: String? = null,
    val capabilities: PhoneWatchCapabilities? = null,
    val failureCode: String? = null,
    val supportsSyncOperation: Boolean = false
)

internal data class PhoneBluetoothWatchProbeBatch(
    val results: List<PhoneBluetoothWatchProbeResult>,
    val sessionLease: PhoneSyncSession? = null
)

data class PhoneWatchVideoDecoder(
    val name: String,
    val mime: String,
    val hardwareAccelerated: Boolean,
    val maxWidth: Int,
    val maxHeight: Int,
    val maxFrameRate: Double,
    val profileLevels: List<Pair<Int, Int>>
)

data class PhoneWatchCapabilities(
    val widthPx: Int,
    val heightPx: Int,
    val refreshRateHz: Double,
    val availableBytes: Long,
    val videoDecoders: List<PhoneWatchVideoDecoder>
) {
    val supportsReaderPresetSync: Boolean
        get() = widthPx > 0 && heightPx > 0
}

internal data class ProbeIdentity(
    val deviceId: String,
    val capabilities: PhoneWatchCapabilities?,
    val ipUpgradeAccepted: Boolean,
    val supportsPersistentSession: Boolean,
    val persistentSessionAccepted: Boolean,
    val session: PhoneSyncSession? = null,
    val appVersion: String? = null,
    val appVersionCode: Int? = null
)

private data class ProbedWatch(
    val result: PhoneBluetoothWatchProbeResult,
    val sessionLease: PhoneSyncSession? = null
)

internal class PhoneSyncSession internal constructor(
    internal val client: PhoneBluetoothSyncClient,
    device: PhoneBluetoothWatchDevice,
    internal val localDeviceId: String,
    internal var transport: Transport?,
    internal var persistentAccepted: Boolean,
    internal var negotiationPending: Boolean,
    internal var ipUpgradeExpected: Boolean
) : Closeable {
    var device: PhoneBluetoothWatchDevice = device
        internal set

    internal class Transport(
        inputStream: InputStream,
        outputStream: OutputStream,
        val owner: String,
        val closeOnLegacyFallback: Boolean,
        internal val ipSession: PhoneIpSyncSession?,
        private val closeTransport: () -> Unit
    ) : Closeable {
        constructor(inputStream: InputStream, outputStream: OutputStream, owner: String,
            closeOnLegacyFallback: Boolean, closeTransport: () -> Unit) :
            this(inputStream, outputStream, owner, closeOnLegacyFallback, null, closeTransport)

        private val rawInput = inputStream
        private val rawOutput = outputStream
        @Volatile var binaryAuthorization: (() -> Unit)? = null
        @Volatile var operationAware = false

        private inline fun <T> socket(block: () -> T): T = try { block() } catch (failure: IOException) {
            if (isSocketTermination(failure)) throw PhysicalSyncDisconnect(failure)
            throw failure
        }
        private val operationInput = object : InputStream() {
            override fun read(): Int = socket {
                rawInput.read().also { if(it < 0) throw EOFException("同步连接已关闭") }
            }
            override fun read(b: ByteArray, off: Int, len: Int): Int = socket {
                rawInput.read(b,off,len).also { if(it < 0) throw EOFException("同步连接已关闭") }
            }
            override fun close() = rawInput.close()
        }
        private val operationOutput = object : OutputStream() {
            override fun write(b: Int) = socket { rawOutput.write(b) }
            override fun write(b: ByteArray, off: Int, len: Int) = socket { rawOutput.write(b,off,len) }
            override fun flush() = socket { rawOutput.flush() }
            override fun close() = rawOutput.close()
        }
        val inputStream: InputStream get() = binaryAuthorization?.let(::binaryInputStream) ?: if(operationAware)operationInput else rawInput
        val outputStream: OutputStream get() = binaryAuthorization?.let(::binaryOutputStream) ?: if(operationAware)operationOutput else rawOutput
        val generation: Long = nextGeneration.incrementAndGet()
        @Volatile private var closed = false
        @Volatile private var binaryRevoked = false
        @Volatile private var binaryAccountFence: B2AccountFence? = null
        @Volatile internal var legacyResponseAdmission: (() -> Unit)? = null
        @Volatile internal var guardedLibraryProbeResponse: JSONObject? = null
        @Volatile internal var guardedLibrarySelected = false

        fun bindBinaryAuthorization(authorize: () -> Unit, fence: B2AccountFence?): Closeable? {
            binaryAccountFence = fence
            binaryAuthorization = authorize
            return fence?.onRevoke(::revokeBinaryAuthorization)
        }

        fun checkBinaryRevocation() {
            binaryAccountFence?.check()
            if (binaryRevoked) throw B2Exception("AUTH_REVOKED")
        }

        @Synchronized
        fun revokeBinaryAuthorization() {
            binaryRevoked = true
            close()
        }

        private fun <T> binaryIo(authorize: () -> Unit, operation: () -> T): T {
            checkBinaryRevocation()
            try {
                authorize()
            } catch (failure: B2Exception) {
                if (failure.code == "AUTH_REVOKED") revokeBinaryAuthorization()
                throw failure
            }
            // Admission and revocation share a monitor. An admitted operation runs
            // on the RFCOMM socket so close can interrupt it, even before it enters
            // the socket. Holding the monitor through blocking I/O would defeat close.
            synchronized(this) {
                checkBinaryRevocation()
                if (closed) throw LibraryTransportFailure(generation, EOFException("B2 connection closed"))
            }
            return try {
                operation().also { checkBinaryRevocation() }
            } catch (failure: IOException) {
                checkBinaryRevocation()
                if (failure is java.net.ProtocolException) throw failure
                throw LibraryTransportFailure(generation, failure)
            }
        }

        private fun binaryInputStream(authorize: () -> Unit): InputStream = object : InputStream() {
            override fun read(): Int = binaryIo(authorize) {
                rawInput.read().also { if (it < 0) throw EOFException("B2 connection closed") }
            }

            override fun read(bytes: ByteArray, offset: Int, length: Int): Int = binaryIo(authorize) {
                rawInput.read(bytes, offset, length).also {
                    if (length > 0 && it < 0) throw EOFException("B2 connection closed")
                }
            }
        }

        private fun binaryOutputStream(authorize: () -> Unit): OutputStream = object : OutputStream() {
            override fun write(value: Int) = binaryIo(authorize) { rawOutput.write(value) }
            override fun write(bytes: ByteArray, offset: Int, length: Int) =
                binaryIo(authorize) { rawOutput.write(bytes, offset, length) }
            override fun flush() = binaryIo(authorize) { rawOutput.flush() }
        }

        companion object {
            private val nextGeneration = java.util.concurrent.atomic.AtomicLong()
        }


        @Synchronized
        internal fun admitLegacyCommit(check: () -> Unit) {
            if (closed) throw B2Exception("STALE_EPOCH")
            check()
        }

        internal fun <T> withReadDeadlineBudget(initialMs: Long?, progressMs: Long = 30_000L, block: () -> T): T {
            val deadline = (rawInput as? IpReadDeadline) ?: (ipSession?.inputStream as? IpReadDeadline)
            return if (initialMs != null && deadline != null) deadline.withBudget(initialMs, progressMs, block) else block()
        }

        val isClosed: Boolean
            get() = closed

        @Synchronized
        override fun close() {
            if (closed) return
            closed = true
            closeTransport()
        }
    }

    internal var bindingProbe:JSONObject?=null
    internal var notePartsAccount: NotePartsAccountFence? = null
    internal var supportsOperationHandoff=false
        set(value) {
            field=value
            transport?.operationAware=value
        }
    internal fun requireTransport():Transport = transport ?: if(supportsOperationHandoff)
        throw PhysicalSyncDisconnect(EOFException("持久同步连接已关闭")) else error("持久同步连接已关闭")
    internal var legacyFallback: Boolean = false
    internal val recoveryGate = SingleSessionRecoveryGate()
    @Volatile private var closed: Boolean = false

    val isPersistent: Boolean
        get() = persistentAccepted && !closed

    suspend fun exchange(request: JSONObject, sessionId: String, readInitialMs: Long? = null): BluetoothSyncExchange =
        client.exchangeInSession(this, request, sessionId, readInitialMs)

    internal suspend fun exchangeApplied(request:JSONObject,sessionId:String,validate:suspend (JSONObject)->Unit):BluetoothSyncExchange =
        client.exchangeAppliedInSession(this,request,sessionId,validate)

    suspend fun exchangeLibrary(
        cursorRequest: JSONObject,
        buildManifestRequest: suspend (String, JSONObject?) -> JSONObject,
        buildArticleRequests: suspend (JSONObject, Boolean) -> List<JSONObject>,
        sessionId: String,
        onProgress: (PhoneBluetoothSyncProgress) -> Unit,
        applyResponse: suspend (BluetoothLibrarySyncExchange) -> Unit
    ): BluetoothLibrarySyncExchange = client.exchangeLibraryInSession(
        session = this,
        cursorRequest = cursorRequest,
        buildManifestRequest = buildManifestRequest,
        buildArticleRequests = buildArticleRequests,
        sessionId = sessionId,
        onProgress = onProgress,
        applyResponse = applyResponse
    )

    suspend fun complete(sessionId: String, pendingBinaryRoutes: Int = 0, businessComplete:Boolean = false, handoff: Boolean = false) {
        client.finishSession(this, BluetoothSyncProtocol.SESSION_PHASE_COMPLETE, sessionId, pendingBinaryRoutes, businessComplete, handoff = handoff)
    }

    suspend fun abort(sessionId: String, failed:Boolean = false) {
        client.finishSession(this, BluetoothSyncProtocol.SESSION_PHASE_ABORT, sessionId, failed = failed)
    }

    internal fun requestForExchange(request: JSONObject): JSONObject {
        if (!negotiationPending) return request
        return BluetoothSyncProtocol.withPersistentSessionRequest(request)
    }

    internal fun recordNegotiation(response: JSONObject) {
        if(response.optString("action")=="syncLibrary"&&response.optString("phase")=="probe"){
            bindingProbe=JSONObject(response.toString())
            supportsOperationHandoff=response.optBoolean("supportsSyncOperationV1")
        }
        if (!negotiationPending) return
        negotiationPending = false
        persistentAccepted = BluetoothSyncProtocol.acceptsPersistentSession(response)
        if (!persistentAccepted) {
            legacyFallback = true
            transport?.takeIf { it.closeOnLegacyFallback }?.close()
            if (transport?.isClosed == true) transport = null
        }
    }

    @Synchronized
    internal fun replaceWith(replacement: PhoneSyncSession) {
        if (closed) { replacement.close(); throw CancellationException("同步会话已取消") }
        transport?.close()
        transport = replacement.transport
        replacement.transport = null
        persistentAccepted = replacement.persistentAccepted
        negotiationPending = replacement.negotiationPending
        legacyFallback = replacement.legacyFallback
        bindingProbe=replacement.bindingProbe
        if (notePartsAccount == null) notePartsAccount = replacement.notePartsAccount
        supportsOperationHandoff=replacement.supportsOperationHandoff
        ipUpgradeExpected = replacement.ipUpgradeExpected
        device = replacement.device
    }

    private val cancellationBindings = mutableListOf<DisposableHandle>()

    @OptIn(InternalCoroutinesApi::class)
    @Synchronized
    internal fun bindCancellation(owner: Job?) {
        if (closed || owner == null) return
        val handle = owner.invokeOnCompletion(onCancelling = true, invokeImmediately = true) { cause ->
            if (cause is CancellationException) close()
        }
        if (closed) handle.dispose() else cancellationBindings += handle
    }

    @Synchronized
    internal fun detachCancellation() {
        cancellationBindings.forEach { it.dispose() }
        cancellationBindings.clear()
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        detachCancellation()
        try { transport?.close() } finally { transport = null }
    }
}

/** The sampled library sync decision follows discovery, IP refresh and reconnect. */
internal class LibraryB2ProbeOffer(val enabled: Boolean) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<LibraryB2ProbeOffer>
}

internal suspend fun b2Probe(request: JSONObject): JSONObject =
    B2Routing.probe(
        request, !BuildConfig.SYNC_V2 &&
            currentCoroutineContext()[LibraryB2ProbeOffer]?.enabled == true
    )

class PhoneBluetoothSyncClient(
    private val context: Context,
    private val debugLog: BluetoothDebugLog,
    // Installed repo only. The default leaves every legacy probe byte unchanged.
    private val syncObjectsCapability: (() -> JSONObject?)? = null,
    private val offerSyncV3: () -> Boolean = { false }
) {
    private val capabilitiesByAddress = mutableMapOf<String, PhoneWatchCapabilities>()
    private val connectionMutex = Mutex()

    internal var loadBleFeatureSnapshot: suspend () -> BleFeatureSnapshot = { BleFeatureSnapshot() }

    internal suspend fun withSyncObjectsProbe(original:JSONObject):JSONObject {
        val flags = currentCoroutineContext()[BleFeatureSnapshot] ?: loadBleFeatureSnapshot()
        if (flags.noteParts) original.put(NotePartsSync.FEATURE, true)
        if (flags.chunkResume) original.put("supportsLegacyChunkResumeV1", true)
        val request = withOperationProbe(b2Probe(original), currentCoroutineContext()[BluetoothOperationBudget])
        if (offerSyncV3()) request.put("syncV3",
            com.lightningstudio.watchrss.phone.syncv3.SyncV3Bluetooth.capability().apply {
                if (currentCoroutineContext()[BluetoothOperationBudget]?.negotiated == true) put("maxControlBytes", 4096)
            })
        if(!com.lightningstudio.watchrss.phone.BuildConfig.SYNC_OBJECTS_V2_LOCAL_OBJECTS)return request
        val capability=syncObjectsCapability?.invoke()?:return request
        if(capability.opt("supportsSyncObjectsV2")!=true)return request
        com.lightningstudio.watchrss.phone.syncv2.SyncV2Codec.exact(capability,setOf("supportsSyncObjectsV2","syncObjectsVersions","requiredFeatures","supportedFeatures","scope","maxPartBytes"))
        for(key in capability.keys())request.put(key,capability.get(key))
        return request
    }

    /** Dedicated content client only. Consume this socket exclusively; never transparently
     * replay a framing switch. The host supplies repo/member evidence from its binding gate.
     * Closing retains all legacy pairing, business data and durable cursor state. */
    internal suspend fun <T> withSyncObjectsTransport(session:PhoneSyncSession,sessionId:String,
        open:(InputStream,OutputStream,()->Unit)->com.lightningstudio.watchrss.phone.syncv2.SyncV2LocalConnection,
        block:(com.lightningstudio.watchrss.phone.syncv2.SyncV2LocalConnection)->T):T = withContext(Dispatchers.IO) {
        if(!com.lightningstudio.watchrss.phone.BuildConfig.SYNC_OBJECTS_V2_LOCAL_OBJECTS)com.lightningstudio.watchrss.phone.syncv2.SyncV2Codec.fail("feature_disabled")
        check(session.isPersistent && !session.legacyFallback && session.bindingProbe?.optBoolean("success")==true){"authenticated persistent probe required"}
        executeSessionOperation(session,sessionId,"syncObjectsV2.negotiate",allowTransparentReplay=false) {
            connectionMutex.withLock {
                val transport=session.transport?:error("persistent transport closed")
                try {open(transport.inputStream,transport.outputStream,session::close).use(block)}finally{session.close()}
            }
        }
    }
    /** The caller keeps the existing JSON transfer path when this probe lacks WRB3. */
    internal suspend fun <T> withSyncV3Transport(
        session: PhoneSyncSession, sessionId: String,
        keys: com.lightningstudio.watchrss.phone.syncv3.SyncV3Keys, version: Long,
        phoneDeviceId: String, watchDeviceId: String,
        block: suspend (com.lightningstudio.watchrss.phone.syncv3.SyncV3Bluetooth.Sender) -> T
    ): T? = withContext(Dispatchers.IO) {
        val probe = session.bindingProbe ?: return@withContext null
        val protocol = com.lightningstudio.watchrss.phone.syncv3.SyncV3Bluetooth
        if (!offerSyncV3() || !protocol.supported(probe)) return@withContext null
        check(session.isPersistent && !session.legacyFallback && probe.optBoolean("success"))
        executeSessionOperation(session, sessionId, "syncV3", allowTransparentReplay = false) {
            connectionMutex.withLock {
                val transport = session.transport ?: error("persistent transport closed")
                check(!transport.owner.startsWith("ip:"))
                try {
                    val operationNegotiated = session.supportsOperationHandoff &&
                        currentCoroutineContext()[BluetoothOperationBudget]?.negotiated == true
                    val sender = com.lightningstudio.watchrss.phone.syncv3.SyncV3Bluetooth.Sender(
                        transport.inputStream, transport.outputStream, operationNegotiated,
                        operationNegotiated && probe.optJSONObject("syncV3")?.optInt("maxControlBytes") == 4096
                    )
                    sender.authenticate(keys, version, phoneDeviceId, watchDeviceId)
                    block(sender)
                } finally {
                    session.close()
                }
            }
        }
    }

    /** Explicit B2 handoff. The same raw streams retain trailing switch bytes.
     * This connection is closed after B2; it never returns to the legacy exchange loop. */
    internal suspend fun <T> withBinaryTransport(session: PhoneSyncSession, generation: Long,
        block: suspend (InputStream, OutputStream, () -> Unit) -> T): T = withContext(Dispatchers.IO) {
        connectionMutex.withLock {
            val transport = session.transport
                ?: throw LibraryTransportFailure(generation, EOFException("B2 connection closed"))
            transport.checkBinaryRevocation()
            if (transport.isClosed) throw LibraryTransportFailure(transport.generation, EOFException("B2 connection closed"))
            check(transport.binaryAuthorization != null && transport.generation == generation && session.isPersistent && !session.legacyFallback &&
                !transport.owner.startsWith("ip:"))
            session.detachCancellation()
            try {
                currentCoroutineContext().ensureActive()
                block(transport.inputStream, transport.outputStream, session::close)
            } catch (failure: com.lightningstudio.watchrss.phone.connection.bluetooth.b2.B2NetworkTimeout) {
                transport.checkBinaryRevocation()
                throw LibraryTransportFailure(transport.generation, failure)
            } finally {
                session.close()
            }
        }
    }

    internal var probeSocketFactory: (BluetoothDevice) -> BluetoothSocket = {
        it.createRfcommSocketToServiceRecord(BluetoothSyncProtocol.SERVICE_UUID)
    }

    fun capabilitiesFor(deviceAddress: String): PhoneWatchCapabilities? =
        synchronized(capabilitiesByAddress) { capabilitiesByAddress[deviceAddress] }

    /** Inspect only: never launch a permission request or Bluetooth enable/pairing UI. */
    @SuppressLint("MissingPermission")
    internal suspend fun pairingTargets(sessionId: String, sessionAddress: String?): List<PhoneBluetoothWatchDevice> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && ContextCompat.checkSelfPermission(
                context, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED)
            throw WatchQrUnavailable(WatchQrNotOpenedReason.PERMISSION_MISSING)
        val manager = context.getSystemService(BluetoothManager::class.java)
        val adapter = manager?.adapter ?: throw WatchQrUnavailable(WatchQrNotOpenedReason.BLUETOOTH_OFF)
        if (!adapter.isEnabled) throw WatchQrUnavailable(WatchQrNotOpenedReason.BLUETOOTH_OFF)
        val bonded = adapter.bondedDevices.orEmpty()
        val active = activeWatchDeviceAddresses(manager, adapter, bonded, sessionId)
        val candidates = probeCandidateWatchDevices(bonded, active)
        val sessionDevice = bonded.firstOrNull { it.address.equals(sessionAddress, ignoreCase = true) }
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val previous = prefs.getString(KEY_PAIRING_START, null)
        val offset = candidates.indexOfFirst { it.address == previous } + 1
        val rotated = candidates.drop(offset) + candidates.take(offset)
        val ordered = (listOfNotNull(sessionDevice) + rotated).distinctBy { it.address }
        // Persist before opening the socket. Cancellation at the deadline still advances a retry.
        ordered.firstOrNull()?.let { prefs.edit().putString(KEY_PAIRING_START, it.address).apply() }
        return ordered.map { it.toWatchDevice() }
    }

    internal fun rememberOpenedPairing(address: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_LAST_DEVICE_ADDRESS, address).remove(KEY_PAIRING_START).apply()
    }
    @SuppressLint("MissingPermission")
    internal suspend fun probeLibrarySyncDevices(
        deviceId: String,
        sessionId: String = BluetoothDebugLog.newSessionId("bt-library-probe"),
        perDeviceTimeoutMs: Long = DEFAULT_DEVICE_PROBE_TIMEOUT_MS,
        allowIpUpgrade: Boolean = true,
        keepRfcomm: (suspend (PhoneSyncSession, String) -> Boolean)? = null,
        onProbe: (completed: Int, total: Int, result: PhoneBluetoothWatchProbeResult) -> Unit = { _, _, _ -> }
    ): PhoneBluetoothWatchProbeBatch {
        val startedAt = SystemClock.elapsedRealtime()
        debugLog.appendEvent(
            event = "bt.library.probe.start",
            sessionId = sessionId,
            fields = mapOf("perDeviceTimeoutMs" to perDeviceTimeoutMs)
        )
        val previousIpSessions = PhoneIpSyncSessionRegistry.activeSessions()
        if (previousIpSessions.isNotEmpty()) {
            debugLog.appendEvent(
                event = "ip.library.probe.sessions.invalidated",
                sessionId = sessionId,
                fields = mapOf("count" to previousIpSessions.size)
            )
            // A Bluetooth-proxy WebSocket can remain locally open after the watch has already
            // reclaimed its background route. A manual sync therefore always revalidates the
            // paired watch over RFCOMM and obtains a fresh signed IP endpoint descriptor.
            PhoneIpSyncSessionRegistry.closeAll()
        }
        requireBluetoothConnectPermission()
        val bluetoothManager = context.getSystemService(BluetoothManager::class.java)
            ?: error("此设备没有蓝牙适配器")
        val adapter = bluetoothManager.adapter ?: error("此设备没有蓝牙适配器")
        if (!adapter.isEnabled) throw LibraryBluetoothUnavailable()

        val bondedDevices = adapter.bondedDevices.orEmpty()
        logAdapterSnapshot(sessionId, adapter, bondedDevices)
        val activeWatchAddresses = activeWatchDeviceAddresses(
            bluetoothManager = bluetoothManager,
            adapter = adapter,
            bondedDevices = bondedDevices,
            sessionId = sessionId
        )
        val allCandidates = probeCandidateWatchDevices(
            devices = bondedDevices,
            activeWatchAddresses = activeWatchAddresses
        )
        val activeCandidates = allCandidates.filter { device ->
            device.address.uppercase() in activeWatchAddresses
        }
        val cachedAddress = cachedDeviceAddress()
        val cachedCandidates = allCandidates.filter { device ->
            cachedAddress != null && device.address.equals(cachedAddress, ignoreCase = true)
        }
        val prioritizedCandidates = (cachedCandidates + activeCandidates)
            .distinctBy { it.address.uppercase() }
        val probeWindow = rotatingProbeCandidateWindow(
            candidates = allCandidates,
            maxCandidates = MAX_DEVICE_PROBE_CANDIDATES,
            startOffset = probeCandidateOffset(),
            prioritizedCandidates = prioritizedCandidates
        )
        val candidates = probeWindow.candidates
        debugLog.appendEvent(
            event = "bt.library.probe.candidates",
            sessionId = sessionId,
            fields = mapOf(
                "candidates" to allCandidates.size,
                "probedCandidates" to candidates.size,
                "skippedCandidates" to (allCandidates.size - candidates.size).coerceAtLeast(0),
                "startOffset" to probeWindow.startOffset,
                "nextOffset" to probeWindow.nextOffset,
                "cachedAddress" to cachedAddress.orEmpty(),
                "activeCandidates" to activeCandidates.size,
                "activeAddresses" to activeCandidates.joinToString(",") { it.address },
                "prioritizedAddresses" to prioritizedCandidates.joinToString(",") { it.address },
                "probeOrder" to candidates.joinToString(",") { it.address }
            )
        )
        if (candidates.isEmpty()) {
            debugLog.appendEvent(
                event = "bt.library.probe.complete",
                sessionId = sessionId,
                fields = mapOf(
                    "candidates" to 0,
                    "reachable" to 0,
                    "elapsedMs" to elapsedSince(startedAt)
                )
            )
            return PhoneBluetoothWatchProbeBatch(emptyList())
        }

        val results = mutableListOf<PhoneBluetoothWatchProbeResult>()
        var sessionLease: PhoneSyncSession? = null
        var stoppedAfterPrioritizedReachable = false
        var handedOff = false
        try {
        for ((index, device) in candidates.withIndex()) {
            if (probeCapacity(LIBRARY_PROBE_TIMEOUT_MS - elapsedSince(startedAt), perDeviceTimeoutMs) == 0) break
            // Advance only for candidates actually attempted, including an interrupted socket.
            if (device !in prioritizedCandidates) {
                val rotating = allCandidates.filterNot { it in prioritizedCandidates }
                rememberProbeCandidateOffset((rotating.indexOf(device) + 1) % rotating.size)
            }
            val retainSession = shouldRetainProbeSession(
                candidateCount = candidates.size,
                candidateAddress = device.address,
                activeWatchAddresses = activeWatchAddresses,
                cachedWatchAddress = cachedAddress
            )
            val probed = probeLibrarySyncDevice(
                device = device,
                deviceId = deviceId,
                sessionId = "$sessionId-${index + 1}",
                timeoutMs = perDeviceTimeoutMs,
                retainSession = retainSession,
                allowIpUpgrade = allowIpUpgrade,
                keepRfcomm = keepRfcomm
            )
            val result = probed.result
            results += result
            probed.sessionLease?.let { next ->
                if (sessionLease !== next) sessionLease?.close()
                sessionLease = next
            }
            onProbe(index + 1, candidates.size, result)
            if (
                shouldStopAfterPrioritizedWatchProbe(
                    candidateAddress = device.address,
                    activeWatchAddresses = activeWatchAddresses,
                    cachedWatchAddress = cachedAddress,
                    reachable = results.any { it.reachable },
                    morePrioritized = candidates.getOrNull(index + 1)?.let { next ->
                        next in prioritizedCandidates || allCandidates.size == 2
                    } == true
                )
            ) {
                stoppedAfterPrioritizedReachable = true
                debugLog.appendEvent(
                    event = "bt.library.probe.prioritized-reachable-stop",
                    sessionId = sessionId,
                    fields = deviceFields(device) + mapOf(
                        "active" to (device.address.uppercase() in activeWatchAddresses),
                        "cached" to device.address.equals(cachedAddress, ignoreCase = true),
                        "attemptedCandidates" to results.size,
                        "skippedCandidates" to (candidates.size - results.size).coerceAtLeast(0)
                    )
                )
                break
            }
        }
        debugLog.appendEvent(
            event = "bt.library.probe.complete",
            sessionId = sessionId,
            fields = mapOf(
                "candidates" to candidates.size,
                "attemptedCandidates" to results.size,
                "reachable" to results.count { it.reachable },
                "stoppedAfterPrioritizedReachable" to stoppedAfterPrioritizedReachable,
                "elapsedMs" to elapsedSince(startedAt)
            )
        )
        if (shouldReleaseProbeSession(results.count { it.reachable })) {
            sessionLease?.runCatching {
                complete("$sessionId-probe-release")
            }
            sessionLease?.close()
            sessionLease = null
        }
        currentCoroutineContext().ensureActive()
        return PhoneBluetoothWatchProbeBatch(results, sessionLease).also { handedOff = true }
        } finally { if (!handedOff) sessionLease?.close() }
    }

    @SuppressLint("MissingPermission")
    suspend fun exchange(
        request: JSONObject,
        deviceAddress: String? = null,
        deviceNameHint: String? = null,
        sessionId: String = BluetoothDebugLog.newSessionId("bt-quick"),
        rememberDeviceOnSuccess: Boolean = true
    ): BluetoothSyncExchange = connectionMutex.withLock {
        exchangeUnlocked(
            request = request,
            deviceAddress = deviceAddress,
            deviceNameHint = deviceNameHint,
            sessionId = sessionId,
            rememberDeviceOnSuccess = rememberDeviceOnSuccess
        )
    }

    @SuppressLint("MissingPermission")
    internal suspend fun openPersistentSession(
        device: PhoneBluetoothWatchDevice,
        localDeviceId: String,
        sessionId: String = BluetoothDebugLog.newSessionId("sync-session-open"),
        allowIpUpgrade: Boolean = true,
        keepRfcomm: (suspend (PhoneSyncSession, String) -> Boolean)? = null
    ): PhoneSyncSession? {
        var opened: PhoneSyncSession? = null
        return try {
            withContext(Dispatchers.IO) {
                if (!device.supportsPersistentSession) return@withContext null
                requireBluetoothConnectPermission()
                val adapter = context.getSystemService(BluetoothManager::class.java)
                    ?.adapter
                    ?: error("此设备没有蓝牙适配器")
                if (!adapter.isEnabled) throw LibraryBluetoothUnavailable()
                val bluetoothDevice = connectionMutex.withLock {
                    selectBondedWatchDevice(
                        devices = adapter.bondedDevices.orEmpty(),
                        deviceAddress = device.bluetoothAddress.ifBlank {
                            device.address.takeUnless { it.startsWith(PhoneIpSyncSessionRegistry.IP_DEVICE_PREFIX) }
                        },
                        deviceNameHint = device.name
                    )
                }
                cancelDiscoveryLogged(adapter, sessionId)
                val identity = connectionMutex.withLock {
                    probeDirectWithPersistentSessionSdpRecovery(
                        device = bluetoothDevice,
                        deviceId = localDeviceId,
                        sessionId = sessionId,
                        allowIpUpgrade = allowIpUpgrade
                    )
                } ?: return@withContext null
                val rfcommSession = identity.session ?: return@withContext null
                opened = rfcommSession
                val ipSession = identity.takeIf { allowIpUpgrade && it.ipUpgradeAccepted && it.deviceId.isNotBlank() &&
                    keepRfcomm?.invoke(rfcommSession, sessionId) != true }
                    ?.let { awaitIpSession(it.deviceId, IP_UPGRADE_WAIT_MS) }
                val session = if (ipSession != null) {
                    runCatching { rfcommSession.complete("$sessionId-rfcomm-upgrade") }
                    rfcommSession.close()
                    createIpPhoneSyncSession(bluetoothDevice, localDeviceId, identity, ipSession)
                } else {
                    rfcommSession
                }
                opened = session
                rememberSuccessfulDevice(bluetoothDevice, sessionId)
                debugLog.appendEvent(
                    event = "sync.session.opened",
                    sessionId = sessionId,
                    fields = mapOf(
                        "deviceAddress" to session.device.address,
                        "bluetoothAddress" to session.device.bluetoothAddress,
                        "persistentAccepted" to session.persistentAccepted,
                        "negotiationPending" to session.negotiationPending
                    )
                )
                session
            }
        } catch (failure: Throwable) {
            // withContext can discard the result when the original dispatcher is cancelled.
            opened?.close()
            throw failure
        }
    }

    internal suspend fun promoteLateIpSession(
        session: PhoneSyncSession,
        sessionId: String,
        descriptorProvider:(String)->JSONObject? = {watchId->(context.applicationContext as? PhoneCompanionApplication)?.currentIpEndpointDescriptorForSync(watchId)},
        awaitSession:suspend(String,Long)->PhoneIpSyncSession? = ::awaitIpSession
    ): PhoneSyncSession {
        val remoteDeviceId = pendingLateIpUpgradeDeviceId(
            ipUpgradeExpected = session.ipUpgradeExpected,
            remoteDeviceId = session.device.remoteDeviceId,
            transportOwner = session.transport?.owner
        ) ?: return session
        debugLog.appendEvent(
            event = "sync.session.ip-upgrade.recheck",
            sessionId = sessionId,
            fields = mapOf(
                "bluetoothAddress" to session.device.bluetoothAddress,
                "remoteDeviceId" to remoteDeviceId,
                "waitMs" to LATE_IP_UPGRADE_WAIT_MS
            )
        )
        var ipSession = awaitSession(remoteDeviceId, LATE_IP_UPGRADE_WAIT_MS)
        if(ipSession==null && session.isPersistent && session.bindingProbe?.opt("supportsDomainFastPathV2")==true) {
            val descriptor=descriptorProvider(remoteDeviceId)
            if(descriptor!=null && descriptor.optJSONArray("endpoints")?.length()?.let{it>0}==true) {
                // Re-offer once on the already authenticated RFCOMM session. A Wi-Fi transition
                // can invalidate the first signed address before the asynchronous watch dial.
                debugLog.appendEvent("sync.session.ip-upgrade.refresh",sessionId)
                val refreshed=withTimeout(DIRECT_PROBE_TIMEOUT_MS) {
                    session.exchange(withSyncObjectsProbe(LibrarySyncPayload.buildProbeRequest(session.localDeviceId)).put(FIELD_IP_ENDPOINT_DESCRIPTOR,descriptor),"$sessionId-refresh")
                }.response
                require(refreshed.opt("success")==true && refreshed.optString("deviceId")==remoteDeviceId) {"IP 路由刷新返回了其他设备"}
                if(refreshed.opt(FIELD_IP_UPGRADE_ACCEPTED)==true)ipSession=awaitSession(remoteDeviceId,IP_UPGRADE_WAIT_MS)
            }
        }
        if (ipSession == null) {
            debugLog.appendEvent(
                event = "sync.session.ip-upgrade.recheck-miss",
                sessionId = sessionId,
                fields = mapOf(
                    "bluetoothAddress" to session.device.bluetoothAddress,
                    "remoteDeviceId" to remoteDeviceId
                )
            )
            return session
        }
        val confirmedIp=ipSession
        debugLog.appendEvent(
            event = "sync.session.ip-upgrade.late-takeover",
            sessionId = sessionId,
            fields = mapOf(
                "bluetoothAddress" to session.device.bluetoothAddress,
                "remoteDeviceId" to remoteDeviceId,
                "route" to confirmedIp.routeKind.wireName,
                "remoteAddress" to confirmedIp.remoteAddress
            )
        )
        runCatching { session.complete("$sessionId-rfcomm-upgrade") }
            .onFailure { throwable ->
                debugLog.appendEvent(
                    event = "sync.session.ip-upgrade.rfcomm-complete-failed",
                    sessionId = sessionId,
                    fields = failureFields(throwable) + mapOf(
                        "bluetoothAddress" to session.device.bluetoothAddress,
                        "remoteDeviceId" to remoteDeviceId
                    ),
                    throwable = throwable
                )
            }
        session.close()
        return try {
            createIpPhoneSyncSession(
                device = session.device,
                localDeviceId = session.localDeviceId,
                ipSession = confirmedIp
            ).also { it.supportsOperationHandoff=session.supportsOperationHandoff }
        } catch (throwable: Throwable) {
            confirmedIp.close()
            throw throwable
        }
    }

    internal suspend fun exchangeInSession(
        session: PhoneSyncSession,
        request: JSONObject,
        sessionId: String,
        readInitialMs: Long? = null
    ): BluetoothSyncExchange {
        if (session.legacyFallback) {
            return exchange(
                request = request,
                deviceAddress = session.device.address,
                deviceNameHint = session.device.name,
                sessionId = sessionId
            )
        }
        val action = request.optString("action")
        return executeSessionOperation(
            session = session,
            sessionId = sessionId,
            action = action,
            allowTransparentReplay = isSessionOperationSafeForTransparentReplay(action)
        ) {
            connectionMutex.withLock {
                val transport = session.requireTransport()
                val wireRequest = session.requestForExchange(request)
                writeFrameLogged(transport.outputStream, sessionId, "sessionRequest", wireRequest)
                val response = transport.withReadDeadlineBudget(sessionReadInitialTimeoutMs(request, readInitialMs)) {
                    readFrameLogged(transport.inputStream, sessionId, "sessionResponse")
                }
                constrainOptionalBleCapabilities(wireRequest, response)
                requireBookFrameAccepted(wireRequest, response)
                val guardedBook = transport.guardedLibrarySelected &&
                    action == "syncBooks" && transport.legacyResponseAdmission != null
                if (guardedBook) transport.legacyResponseAdmission?.invoke()
                val ackFailure = writeResponseAck(
                    transport.outputStream,
                    sessionId,
                    success = true,
                    applied = !guardedBook
                )
                session.recordNegotiation(response)
                ackFailure?.let { throwable ->
                    invalidateSessionTransportAfterCommittedResponse(
                        session = session,
                        sessionId = sessionId,
                        action = request.optString("action"),
                        throwable = throwable
                    )
                }
                BluetoothSyncExchange(
                    deviceName = session.device.name,
                    deviceAddress = session.device.address,
                    request = request,
                    response = response
                )
            }
        }
    }

    /** R46 windows are connection-bound. Never transparently replay or ACK invalid commit data. */
    internal suspend fun exchangeAppliedInSession(session:PhoneSyncSession,request:JSONObject,sessionId:String,
        validate:suspend (JSONObject)->Unit):BluetoothSyncExchange {
        check(!session.legacyFallback && session.isPersistent){"阅读增量需要持久同步连接"}
        return executeSessionOperation(session,sessionId,request.optString("action"),allowTransparentReplay=false) {
            connectionMutex.withLock {
                val transport=session.requireTransport()
                writeFrameLogged(transport.outputStream,sessionId,"sessionRequest",session.requestForExchange(request))
                val decoder = if (request.has(B2Routing.GUARDED_OFFER)) B2Routing::decodeGuardedReply else null
                val response=try {
                    val response=readFrameLogged(transport.inputStream,sessionId,"sessionResponse", decode = decoder)
                    validateAndWriteAppliedAck(response,validate) {
                        transport.legacyResponseAdmission?.invoke()
                        writeResponseAck(transport.outputStream,sessionId,success=true,applied=true)
                    }
                    response
                } catch(failure:Throwable) {
                    session.close()
                    throw failure
                }
                BluetoothSyncExchange(session.device.name,session.device.address,request,response,appliedAckWritten=true)
            }
        }
    }

    internal suspend fun exchangeLibraryInSession(
        session: PhoneSyncSession,
        cursorRequest: JSONObject,
        buildManifestRequest: suspend (String, JSONObject?) -> JSONObject,
        buildArticleRequests: suspend (JSONObject, Boolean) -> List<JSONObject>,
        sessionId: String,
        onProgress: (PhoneBluetoothSyncProgress) -> Unit,
        applyResponse: suspend (BluetoothLibrarySyncExchange) -> Unit
    ): BluetoothLibrarySyncExchange {
        if (session.legacyFallback) {
            return exchangeLibrary(
                cursorRequest = cursorRequest,
                buildManifestRequest = buildManifestRequest,
                buildArticleRequests = buildArticleRequests,
                deviceAddress = session.device.address,
                deviceNameHint = session.device.name,
                sessionId = sessionId,
                onProgress = onProgress,
                applyResponse = applyResponse
            )
        }
        return executeSessionOperation(
            session = session,
            sessionId = sessionId,
            action = BluetoothSyncProtocol.ACTION_SYNC_LIBRARY,
            allowTransparentReplay = isSessionOperationSafeForTransparentReplay(
                BluetoothSyncProtocol.ACTION_SYNC_LIBRARY
            )
        ) {
            connectionMutex.withLock {
                exchangeLibraryOnSessionTransport(
                    session = session,
                    cursorRequest = cursorRequest,
                    buildManifestRequest = buildManifestRequest,
                    buildArticleRequests = buildArticleRequests,
                    sessionId = sessionId,
                    onProgress = onProgress,
                    applyResponse = applyResponse
                )
            }
        }
    }

    internal suspend fun finishSession(
        session: PhoneSyncSession,
        phase: String,
        sessionId: String,
        pendingBinaryRoutes: Int = 0,
        businessComplete: Boolean = false,
        failed:Boolean = false,
        handoff: Boolean = false
    ) = withContext(Dispatchers.IO) {
        val completing = phase == BluetoothSyncProtocol.SESSION_PHASE_COMPLETE
        if (session.legacyFallback || (!completing && session.transport == null)) {
            session.close()
            return@withContext
        }
        val cancellationHandle = installSessionCancellationLogger(session, sessionId, BluetoothSyncProtocol.ACTION_SYNC_SESSION)
        try {
            connectionMutex.withLock {
                val transport = session.transport ?: if (completing) {
                    throw EOFException("同步连接已断开，未确认完成，请重新同步")
                } else return@withLock
                val request = session.requestForExchange(
                    BluetoothSyncProtocol.buildSessionControlRequest(
                        version = LibrarySyncPayload.PROTOCOL_VERSION,
                        phase = phase
                    ).apply { if (businessComplete && session.supportsOperationHandoff) {
                        put("operationResult","applied")
                        if (pendingBinaryRoutes > 0) put("pendingBinaryRoutes",pendingBinaryRoutes)
                    } else if(failed && session.supportsOperationHandoff) {
                        put("operationResult","failed")
                    } else if (handoff && session.supportsOperationHandoff) {
                        put("operationResult", "handoff")
                    } }
                )
                writeFrameLogged(transport.outputStream, sessionId, "sessionFinishRequest", request)
                val response = readFrameLogged(
                    transport.inputStream,
                    sessionId,
                    "sessionFinishResponse"
                )
                require(response.optBoolean("success", false)) {
                    response.optString("message").ifBlank { "手表未确认结束同步会话" }
                }
                require(response.optString("action") == BluetoothSyncProtocol.ACTION_SYNC_SESSION) {
                    "手表返回了错误的同步会话结束响应"
                }
                require(response.optString("phase") == phase) { "手表同步会话结束阶段不匹配" }
                if (completing) transport.legacyResponseAdmission?.invoke()
                val ackFailure = writeResponseAck(transport.outputStream, sessionId, success = true, applied = true)
                if (completing && ackFailure != null) throw IOException("未能确认同步完成，请重新同步", ackFailure)
                session.recordNegotiation(response)
            }
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            throw failure
        } finally {
            cancellationHandle?.dispose()
            debugLog.appendEvent(
                event = "sync.session.closed",
                sessionId = sessionId,
                fields = mapOf("phase" to phase, "deviceAddress" to session.device.address)
            )
            session.close()
        }
    }

    private suspend fun <T> executeSessionOperation(
        session: PhoneSyncSession,
        sessionId: String,
        action: String,
        allowTransparentReplay: Boolean,
        block: suspend () -> T
    ): T {
        val cancellationHandle = installSessionCancellationLogger(session, sessionId, action)
        try {
            currentCoroutineContext().ensureActive()
            return block()
        } catch (throwable: Throwable) {
            if (throwable is LibrarySyncRejectedException) session.close()
            // Socket close caused by cancellation must retain the timeout/cancel cause.
            currentCoroutineContext().ensureActive()
            if (
                throwable is CancellationException ||
                !allowTransparentReplay ||
                !isSessionTransportFailure(throwable) ||
                !session.recoveryGate.tryAcquire()
            ) {
                throw throwable
            }
            debugLog.appendEvent(
                event = "sync.session.recover",
                sessionId = sessionId,
                fields = failureFields(throwable) + mapOf("action" to action),
                throwable = throwable
            )
            session.transport?.close()
            session.transport = null
            val replacement = openPersistentSession(
                device = session.device,
                localDeviceId = session.localDeviceId,
                sessionId = "$sessionId-recovery"
            ) ?: throw throwable
            session.replaceWith(replacement)
            return block()
        } finally {
            cancellationHandle?.dispose()
        }
    }

    @SuppressLint("MissingPermission")
    suspend fun streamReaderPresetPreview(
        initialRequest: JSONObject,
        deviceAddress: String,
        sessionId: String,
        nextRequest: suspend () -> JSONObject,
        onResponse: (deviceName: String, response: JSONObject) -> Unit,
        authorizeConnection: suspend (suspend (JSONObject) -> JSONObject) -> Unit = {}
    ): BluetoothSyncExchange = connectionMutex.withLock {
        requireBluetoothConnectPermission()
        val adapter = context.getSystemService(BluetoothManager::class.java)
            ?.adapter
            ?: error("此设备没有蓝牙适配器")
        require(adapter.isEnabled) { "蓝牙未开启" }
        val device = selectBondedWatchDevice(
            devices = adapter.bondedDevices.orEmpty(),
            deviceAddress = deviceAddress,
            deviceNameHint = null
        )
        cancelDiscoveryLogged(adapter, sessionId)
        var socket: BluetoothSocket? = null
        val cancellationHandle = installSocketCancellationLogger(
            sessionId = sessionId,
            owner = "readerPreviewStream",
            socketProvider = { socket }
        )
        try {
            socket = device.createRfcommSocketToServiceRecord(BluetoothSyncProtocol.SERVICE_UUID)
            currentCoroutineContext().ensureActive()
            connectLogged(socket, sessionId, device)
            val connected = socket
            authorizeConnection { accountRequest ->
                writeFrameLogged(connected, sessionId, "previewAccountRequest", accountRequest)
                readFrameLogged(connected, sessionId, "previewAccountResponse").also {
                    require(it.optBoolean("success")) { watchBluetoothFailureMessage(it) }
                    writeResponseAck(connected, sessionId, success = true, applied = true)
                }
            }
            var request = initialRequest
            writeFrameLogged(socket, sessionId, "previewFrame", request)
            var response = readFrameLogged(socket, sessionId, "previewResponse")
            require(response.optBoolean("success")) {
                response.optString("message").ifBlank { "手表实时预览失败" }
            }
            onResponse(device.name.orEmpty(), response)
            coroutineScope {
                val previewStats = PreviewStreamStats()
                val sender = launch {
                    var lastWriteAt = SystemClock.elapsedRealtime()
                    while (true) {
                        request = nextRequest()
                        val remaining = PREVIEW_MIN_FRAME_INTERVAL_MS -
                            (SystemClock.elapsedRealtime() - lastWriteAt)
                        if (remaining > 0L) delay(remaining)
                        writePreviewFrame(socket, sessionId, request, previewStats)
                        lastWriteAt = SystemClock.elapsedRealtime()
                        val phase = request.optString("phase")
                        if (
                            phase == ReaderPresetPreviewPayload.PHASE_STOP ||
                            phase == ReaderPresetPreviewPayload.PHASE_RESOURCE_HANDOFF
                        ) {
                            return@launch
                        }
                    }
                }
                val receiver = launch {
                    while (true) {
                        response = readPreviewFrame(socket, sessionId, previewStats)
                        require(response.optBoolean("success")) {
                            response.optString("message").ifBlank { "手表实时预览失败" }
                        }
                        onResponse(device.name.orEmpty(), response)
                        val phase = response.optString("phase")
                        if (
                            phase == ReaderPresetPreviewPayload.PHASE_STOP ||
                            phase == ReaderPresetPreviewPayload.PHASE_RESOURCE_HANDOFF
                        ) {
                            return@launch
                        }
                    }
                }
                sender.invokeOnCompletion { cause ->
                    if (cause != null) runCatching { socket.close() }
                }
                receiver.invokeOnCompletion { cause ->
                    if (cause != null) runCatching { socket.close() }
                }
                joinAll(sender, receiver)
            }
            rememberSuccessfulDevice(device, sessionId)
            BluetoothSyncExchange(
                deviceName = device.name.orEmpty(),
                deviceAddress = device.address,
                request = request,
                response = response
            )
        } finally {
            cancellationHandle?.dispose()
            socket?.let { closeSocketLogged(it, sessionId, "readerPreviewStream") }
        }
    }

    private fun writePreviewFrame(
        socket: BluetoothSocket,
        sessionId: String,
        payload: JSONObject,
        stats: PreviewStreamStats
    ) {
        val startedAt = SystemClock.elapsedRealtime()
        var transferredBytes = 0L
        try {
            BluetoothSyncProtocol.writeFrame(socket.outputStream, payload) { bytes ->
                transferredBytes += bytes
            }
            stats.recordSend(
                bytes = transferredBytes,
                elapsedMs = elapsedSince(startedAt)
            )?.let { fields ->
                debugLog.appendEvent("bt.preview.stream.stats", sessionId, fields)
            }
        } catch (throwable: Throwable) {
            debugLog.appendEvent(
                event = "bt.preview.frame.write.failed",
                sessionId = sessionId,
                fields = failureFields(throwable),
                throwable = throwable
            )
            throw throwable
        }
    }

    private fun readPreviewFrame(
        socket: BluetoothSocket,
        sessionId: String,
        stats: PreviewStreamStats
    ): JSONObject {
        val startedAt = SystemClock.elapsedRealtime()
        var transferredBytes = 0L
        return try {
            BluetoothSyncProtocol.readFrame(socket.inputStream) { bytes ->
                transferredBytes += bytes
            }.also { payload ->
                requireAccountAccepted(payload)
                stats.recordReceive(
                    bytes = transferredBytes,
                    elapsedMs = elapsedSince(startedAt)
                )?.let { fields ->
                    debugLog.appendEvent("bt.preview.stream.stats", sessionId, fields)
                }
            }
        } catch (throwable: Throwable) {
            debugLog.appendEvent(
                event = "bt.preview.frame.read.failed",
                sessionId = sessionId,
                fields = failureFields(throwable),
                throwable = throwable
            )
            throw throwable
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun exchangeUnlocked(
        request: JSONObject,
        deviceAddress: String?,
        deviceNameHint: String?,
        sessionId: String,
        rememberDeviceOnSuccess: Boolean
    ): BluetoothSyncExchange {
        val ipSession = PhoneIpSyncSessionRegistry.session(deviceAddress)
        if (ipSession != null) {
            try {
                return exchangeIpUnlocked(ipSession, request, sessionId)
            } catch (throwable: Throwable) {
                if (throwable is CancellationException || !isIpTransportFailure(throwable)) throw throwable
                debugLog.appendEvent(
                    event = "ip.exchange.fallback.bluetooth",
                    sessionId = sessionId,
                    fields = failureFields(throwable)
                )
            }
        }
        val bluetoothDeviceAddress = deviceAddress
            ?.takeUnless { it.startsWith(PhoneIpSyncSessionRegistry.IP_DEVICE_PREFIX) }
        val totalStartedAt = SystemClock.elapsedRealtime()
        var socket: BluetoothSocket? = null
        var selectedDevice: BluetoothDevice? = null
        val cancellationHandle = installSocketCancellationLogger(
            sessionId = sessionId,
            owner = "exchange",
            socketProvider = { socket }
        )
        debugLog.appendEvent(
            event = "bt.exchange.start",
            sessionId = sessionId,
            fields = payloadFields("request", request) + mapOf(
                "uuid" to BluetoothSyncProtocol.SERVICE_UUID,
                "deviceNameHint" to deviceNameHint.orEmpty(),
                "targetAddress" to bluetoothDeviceAddress.orEmpty(),
                "ipFallback" to (deviceAddress != bluetoothDeviceAddress)
            )
        )
        try {
            requireBluetoothConnectPermission()
            val adapter = context.getSystemService(BluetoothManager::class.java)
                ?.adapter
                ?: error("此设备没有蓝牙适配器")
            require(adapter.isEnabled) { "蓝牙未开启" }

            val bondedDevices = adapter.bondedDevices.orEmpty()
            logAdapterSnapshot(sessionId, adapter, bondedDevices)
            val device = selectBondedWatchDevice(
                devices = bondedDevices,
                deviceAddress = bluetoothDeviceAddress,
                deviceNameHint = deviceNameHint
            )
            selectedDevice = device
            debugLog.appendEvent("bt.device.selected", sessionId, deviceFields(device))
            Log.i(TAG, "connecting to name=${device.name} address=${device.address} uuid=${BluetoothSyncProtocol.SERVICE_UUID}")
            cancelDiscoveryLogged(adapter, sessionId)

            val createStartedAt = SystemClock.elapsedRealtime()
            socket = device.createRfcommSocketToServiceRecord(BluetoothSyncProtocol.SERVICE_UUID)
            debugLog.appendEvent(
                event = "bt.socket.create.success",
                sessionId = sessionId,
                fields = deviceFields(device) + mapOf("elapsedMs" to elapsedSince(createStartedAt))
            )
            currentCoroutineContext().ensureActive()
            connectLogged(socket, sessionId, device)
            writeFrameLogged(socket, sessionId, "request", request)
            val response = readFrameLogged(socket, sessionId, "response")
            requireBookFrameAccepted(request, response)
            if (request.optString("action") == BluetoothSyncProtocol.ACTION_CLEAR_LIBRARY) requireWatchLibraryCleared(response)
            writeResponseAck(socket, sessionId, success = true, applied = true)
            if (rememberDeviceOnSuccess) {
                rememberSuccessfulDevice(device, sessionId)
            }
            Log.i(TAG, "exchange complete response=$response")
            debugLog.appendEvent(
                event = "bt.exchange.complete",
                sessionId = sessionId,
                fields = deviceFields(device) + payloadFields("response", response) +
                    mapOf("elapsedMs" to elapsedSince(totalStartedAt))
            )
            return BluetoothSyncExchange(
                deviceName = device.name.orEmpty(),
                deviceAddress = device.address,
                request = request,
                response = response
            )
        } catch (throwable: Throwable) {
            debugLog.appendEvent(
                event = "bt.exchange.failed",
                sessionId = sessionId,
                fields = payloadFields("request", request) + (selectedDevice?.let { deviceFields(it) } ?: emptyMap()) +
                    mapOf(
                        "elapsedMs" to elapsedSince(totalStartedAt),
                        "errorClass" to throwable::class.java.name,
                        "message" to throwable.message.orEmpty()
                    ),
                throwable = throwable
            )
            throw throwable
        } finally {
            cancellationHandle?.dispose()
            socket?.let { closeSocketLogged(it, sessionId, "exchange") }
        }
    }

    private suspend fun exchangeIpUnlocked(
        ipSession: PhoneIpSyncSession,
        request: JSONObject,
        sessionId: String
    ): BluetoothSyncExchange {
        val startedAt = SystemClock.elapsedRealtime()
        val cancellationHandle = installIpCancellationLogger(ipSession, sessionId, "exchange")
        debugLog.appendEvent(
            event = "ip.exchange.start",
            sessionId = sessionId,
            fields = payloadFields("request", request) + mapOf(
                "watchDeviceId" to ipSession.watchDeviceId,
                "route" to ipSession.routeKind.wireName
            )
        )
        try {
            writeFrameLogged(ipSession.outputStream, sessionId, "request", request)
            val initialTimeoutMs = sessionReadInitialTimeoutMs(request)
            val deadline = ipSession.inputStream as? IpReadDeadline
            val response = if (initialTimeoutMs != null && deadline != null) {
                deadline.withBudget(initialTimeoutMs, progressMs = 30_000L) {
                    readFrameLogged(ipSession.inputStream, sessionId, "response")
                }
            } else {
                readFrameLogged(ipSession.inputStream, sessionId, "response")
            }
            if (request.optString("action") == BluetoothSyncProtocol.ACTION_CLEAR_LIBRARY) requireWatchLibraryCleared(response)
            requireBookFrameAccepted(request, response)
            writeResponseAck(ipSession.outputStream, sessionId, success = true, applied = true)
            debugLog.appendEvent(
                event = "ip.exchange.complete",
                sessionId = sessionId,
                fields = payloadFields("response", response) +
                    mapOf("elapsedMs" to elapsedSince(startedAt))
            )
            return BluetoothSyncExchange(
                deviceName = "WatchRSS 手表",
                deviceAddress = PhoneIpSyncSessionRegistry.IP_DEVICE_PREFIX + ipSession.watchDeviceId,
                request = request,
                response = response
            )
        } catch (throwable: Throwable) {
            ipSession.close()
            debugLog.appendEvent(
                event = "ip.exchange.failed",
                sessionId = sessionId,
                fields = failureFields(throwable),
                throwable = throwable
            )
            throw throwable
        } finally {
            cancellationHandle?.dispose()
        }
    }

    @SuppressLint("MissingPermission")
    suspend fun exchangeLibrary(
        cursorRequest: JSONObject? = null,
        manifestRequest: JSONObject? = null,
        buildManifestRequest: (suspend (String, JSONObject?) -> JSONObject)? = null,
        buildArticleRequests: suspend (JSONObject, Boolean) -> List<JSONObject>,
        deviceAddress: String? = null,
        deviceNameHint: String? = null,
        sessionId: String = BluetoothDebugLog.newSessionId("bt-library"),
        onProgress: (PhoneBluetoothSyncProgress) -> Unit = {},
        applyResponse: suspend (BluetoothLibrarySyncExchange) -> Unit = {},
        ackApplied: Boolean = true,
        rememberDeviceOnSuccess: Boolean = true
    ): BluetoothLibrarySyncExchange = connectionMutex.withLock {
        exchangeLibraryUnlocked(
            cursorRequest = cursorRequest,
            manifestRequest = manifestRequest,
            buildManifestRequest = buildManifestRequest,
            buildArticleRequests = buildArticleRequests,
            deviceAddress = deviceAddress,
            deviceNameHint = deviceNameHint,
            sessionId = sessionId,
            onProgress = onProgress,
            applyResponse = applyResponse,
            ackApplied = ackApplied,
            rememberDeviceOnSuccess = rememberDeviceOnSuccess
        )
    }

    @SuppressLint("MissingPermission")
    private suspend fun exchangeLibraryUnlocked(
        cursorRequest: JSONObject?,
        manifestRequest: JSONObject?,
        buildManifestRequest: (suspend (String, JSONObject?) -> JSONObject)?,
        buildArticleRequests: suspend (JSONObject, Boolean) -> List<JSONObject>,
        deviceAddress: String?,
        deviceNameHint: String?,
        sessionId: String,
        onProgress: (PhoneBluetoothSyncProgress) -> Unit,
        applyResponse: suspend (BluetoothLibrarySyncExchange) -> Unit,
        ackApplied: Boolean,
        rememberDeviceOnSuccess: Boolean
    ): BluetoothLibrarySyncExchange {
        val ipSession = PhoneIpSyncSessionRegistry.session(deviceAddress)
        if (ipSession != null) {
            try {
                return exchangeLibraryIpUnlocked(
                    ipSession = ipSession,
                    cursorRequest = cursorRequest,
                    manifestRequest = manifestRequest,
                    buildManifestRequest = buildManifestRequest,
                    buildArticleRequests = buildArticleRequests,
                    sessionId = sessionId,
                    onProgress = onProgress,
                    applyResponse = applyResponse,
                    ackApplied = ackApplied
                )
            } catch (throwable: Throwable) {
                if (throwable is CancellationException || !isIpTransportFailure(throwable)) throw throwable
                debugLog.appendEvent(
                    event = "ip.library.fallback.bluetooth",
                    sessionId = sessionId,
                    fields = failureFields(throwable)
                )
            }
        }
        val bluetoothDeviceAddress = deviceAddress
            ?.takeUnless { it.startsWith(PhoneIpSyncSessionRegistry.IP_DEVICE_PREFIX) }
        val totalStartedAt = SystemClock.elapsedRealtime()
        var socket: BluetoothSocket? = null
        var selectedDevice: BluetoothDevice? = null
        val tracker = ByteTransferTracker().apply { start() }
        var lastProgressStage: PhoneBluetoothSyncStage? = null
        var lastProgressPercent = -1
        fun report(stage: PhoneBluetoothSyncStage, percent: Int, force: Boolean = false) {
            val clampedPercent = percent.coerceIn(0, 100)
            if (!force && lastProgressStage == stage && lastProgressPercent == clampedPercent) return
            lastProgressStage = stage
            lastProgressPercent = clampedPercent
            onProgress(
                PhoneBluetoothSyncProgress(
                    stage = stage,
                    percent = clampedPercent,
                    bytesTransferred = tracker.bytesTransferred(),
                    bytesPerSecond = tracker.bytesPerSecond()
                )
            )
        }
        val cancellationHandle = installSocketCancellationLogger(
            sessionId = sessionId,
            owner = "library",
            socketProvider = { socket }
        )
        report(PhoneBluetoothSyncStage.CONNECTING, 5, force = true)
        debugLog.appendEvent(
            event = "bt.library.start",
            sessionId = sessionId,
            fields = (manifestRequest?.let { payloadFields("manifestRequest", it) } ?: emptyMap()) + mapOf(
                "uuid" to BluetoothSyncProtocol.SERVICE_UUID,
                "deviceNameHint" to deviceNameHint.orEmpty(),
                "targetAddress" to bluetoothDeviceAddress.orEmpty(),
                "ipFallback" to (deviceAddress != bluetoothDeviceAddress)
            )
        )
        try {
            requireBluetoothConnectPermission()
            val adapter = context.getSystemService(BluetoothManager::class.java)
                ?.adapter
                ?: error("此设备没有蓝牙适配器")
            require(adapter.isEnabled) { "蓝牙未开启" }

            val bondedDevices = adapter.bondedDevices.orEmpty()
            logAdapterSnapshot(sessionId, adapter, bondedDevices)
            val device = selectBondedWatchDevice(
                devices = bondedDevices,
                deviceAddress = bluetoothDeviceAddress,
                deviceNameHint = deviceNameHint
            )
            selectedDevice = device
            debugLog.appendEvent("bt.device.selected", sessionId, deviceFields(device))
            Log.i(TAG, "connecting library sync to name=${device.name} address=${device.address} uuid=${BluetoothSyncProtocol.SERVICE_UUID}")
            cancelDiscoveryLogged(adapter, sessionId)

            val connectedSocket = connectLibrarySocketWithSdpRecovery(
                device = device,
                sessionId = sessionId,
                onSocketChanged = { socket = it }
            )
            report(PhoneBluetoothSyncStage.CONNECTING, 20)
            val cursorResponse = cursorRequest?.let { cursorPayload ->
                writeFrameLogged(connectedSocket, sessionId, "cursorRequest", cursorPayload, tracker)
                readFrameLogged(connectedSocket, sessionId, "cursorResponse", tracker).also { response ->
                    requireLibraryFrameAccepted(response)
                    require(response.optBoolean("success", false)) {
                        response.optString("message").ifBlank { "手表游标握手失败" }
                    }
                    requireSupportedLibraryProtocol(response)
                    require(response.optString("phase") == LibrarySyncPayload.PHASE_CURSOR) {
                        "手表未返回资料库游标"
                    }
                }
            }
            val peerDeviceId = cursorResponse?.optString("deviceId")?.trim().orEmpty()
                .ifBlank { device.address.ifBlank { device.name.orEmpty().ifBlank { "watch" } } }
            val request = manifestRequest
                ?: buildManifestRequest?.invoke(peerDeviceId, cursorResponse)
                ?: error("缺少资料库同步请求")
            debugLog.appendEvent("bt.library.manifest.prepared", sessionId, payloadFields("manifestRequest", request))
            val manifestRequests = if (cursorResponse?.let(LibrarySyncPayload::supportsManifestBatches) == true) {
                LibrarySyncPayload.buildManifestFrames(request)
            } else {
                listOf(request)
            }
            val manifestResponse = exchangeManifest(manifestRequests, write = { index, frame ->
                writeFrameLogged(
                    connectedSocket,
                    sessionId,
                    batchLabel("manifestRequest", index, manifestRequests.size),
                    frame,
                    tracker
                )
            }) { attempt ->
                report(PhoneBluetoothSyncStage.TRANSFERRING, 25)
                readManifestFrames(connectedSocket.inputStream, sessionId, tracker, attempt) { connectedSocket.close() }
            }
            // Every manifest frame was validated before any success ACK or callback.
            val supportsArticleBatches = manifestResponse.optBoolean("supportsArticleBatches", false)
            var articleRequestStats = EMPTY_FRAME_STATS
            var articleRequestFrameCount = 0
            run {
                val articleRequests = buildArticleRequests(manifestResponse, supportsArticleBatches)
                articleRequestStats = frameStats(articleRequests)
                articleRequestFrameCount = articleRequests.size
                debugLog.appendEvent(
                    event = "bt.library.articles.request.built",
                    sessionId = sessionId,
                    fields = frameStatsFields("articlesRequest", articleRequestStats)
                )
                var requestWireBytesSent = 0L
                val requestTotalWireBytes = articleRequestStats.totalWireBytes.coerceAtLeast(1L)
                report(PhoneBluetoothSyncStage.TRANSFERRING, 30)
                articleRequests.forEachIndexed { index, articleRequest ->
                    writeFrameLogged(
                        socket = connectedSocket,
                        sessionId = sessionId,
                        label = batchLabel("articlesRequest", index, articleRequestFrameCount),
                        payload = articleRequest,
                        byteTracker = tracker,
                        onBytesTransferred = { bytes ->
                            requestWireBytesSent += bytes
                            report(
                                PhoneBluetoothSyncStage.TRANSFERRING,
                                percentBetweenBytes(30, 58, requestWireBytesSent, requestTotalWireBytes)
                            )
                        }
                    )
                }
                report(PhoneBluetoothSyncStage.TRANSFERRING, 58)
            }
            val responseRead = readLibraryResponse(connectedSocket.inputStream, sessionId, onProgress, tracker)
            val response = responseRead.response
            report(PhoneBluetoothSyncStage.VERIFYING, 88)
            val exchange = BluetoothLibrarySyncExchange(
                deviceName = device.name.orEmpty(),
                deviceAddress = device.address,
                cursorResponse = cursorResponse,
                request = request,
                manifestResponse = manifestResponse,
                articleRequestFrameCount = articleRequestFrameCount,
                responseFrameCount = responseRead.stats.frameCount,
                response = response
            )
            if (manifestResponse.optBoolean("supportsReceivedAck", false)) {
                writeResponseAck(
                    socket = connectedSocket,
                    sessionId = sessionId,
                    success = true,
                    applied = false,
                    phase = BluetoothSyncProtocol.ACK_PHASE_RECEIVED
                )?.let { throw it }
            }
            try {
                applyResponse(exchange)
                writeResponseAck(
                    connectedSocket,
                    sessionId,
                    success = true,
                    applied = ackApplied
                )?.let { throw it }
                if (rememberDeviceOnSuccess) {
                    rememberSuccessfulDevice(device, sessionId)
                }
            } catch (throwable: Throwable) {
                writeResponseAck(
                    socket = connectedSocket,
                    sessionId = sessionId,
                    success = false,
                    applied = false,
                    message = throwable.message
                )
                throw throwable
            }
            Log.i(TAG, "library exchange complete manifest=$manifestResponse response=$response")
            debugLog.appendEvent(
                event = "bt.library.complete",
                sessionId = sessionId,
                fields = deviceFields(device) + payloadFields("manifestResponse", manifestResponse) +
                    frameStatsFields("articlesRequest", articleRequestStats) +
                    frameStatsFields("libraryResponse", responseRead.stats) +
                    payloadFields("combinedLibraryResponse", response) +
                    mapOf("elapsedMs" to elapsedSince(totalStartedAt))
            )
            return exchange
        } catch (throwable: Throwable) {
            debugLog.appendEvent(
                event = "bt.library.failed",
                sessionId = sessionId,
                fields = (manifestRequest?.let { payloadFields("manifestRequest", it) } ?: emptyMap()) +
                    (selectedDevice?.let { deviceFields(it) } ?: emptyMap()) +
                    mapOf(
                        "elapsedMs" to elapsedSince(totalStartedAt),
                        "errorClass" to throwable::class.java.name,
                        "message" to throwable.message.orEmpty()
                    ),
                throwable = throwable
            )
            throw throwable
        } finally {
            cancellationHandle?.dispose()
            socket?.let { closeSocketLogged(it, sessionId, "library") }
        }
    }

    private suspend fun exchangeLibraryIpUnlocked(
        ipSession: PhoneIpSyncSession,
        cursorRequest: JSONObject?,
        manifestRequest: JSONObject?,
        buildManifestRequest: (suspend (String, JSONObject?) -> JSONObject)?,
        buildArticleRequests: suspend (JSONObject, Boolean) -> List<JSONObject>,
        sessionId: String,
        onProgress: (PhoneBluetoothSyncProgress) -> Unit,
        applyResponse: suspend (BluetoothLibrarySyncExchange) -> Unit,
        ackApplied: Boolean
    ): BluetoothLibrarySyncExchange {
        val totalStartedAt = SystemClock.elapsedRealtime()
        val tracker = ByteTransferTracker().apply { start() }
        var lastProgressStage: PhoneBluetoothSyncStage? = null
        var lastProgressPercent = -1
        fun report(stage: PhoneBluetoothSyncStage, percent: Int, force: Boolean = false) {
            val clamped = percent.coerceIn(0, 100)
            if (!force && lastProgressStage == stage && lastProgressPercent == clamped) return
            lastProgressStage = stage
            lastProgressPercent = clamped
            onProgress(
                PhoneBluetoothSyncProgress(
                    stage = stage,
                    percent = clamped,
                    bytesTransferred = tracker.bytesTransferred(),
                    bytesPerSecond = tracker.bytesPerSecond()
                )
            )
        }
        val cancellationHandle = installIpCancellationLogger(ipSession, sessionId, "library")
        val ipAddress = PhoneIpSyncSessionRegistry.IP_DEVICE_PREFIX + ipSession.watchDeviceId
        report(PhoneBluetoothSyncStage.CONNECTING, 5, force = true)
        debugLog.appendEvent(
            event = "ip.library.start",
            sessionId = sessionId,
            fields = (manifestRequest?.let { payloadFields("manifestRequest", it) } ?: emptyMap()) + mapOf(
                "watchDeviceId" to ipSession.watchDeviceId,
                "route" to ipSession.routeKind.wireName
            )
        )
        try {
            report(PhoneBluetoothSyncStage.CONNECTING, 20)
            val cursorResponse = cursorRequest?.let { cursorPayload ->
                writeFrameLogged(ipSession.outputStream, sessionId, "cursorRequest", cursorPayload, tracker)
                readFrameLogged(ipSession.inputStream, sessionId, "cursorResponse", tracker).also { response ->
                    requireLibraryFrameAccepted(response)
                    require(response.optBoolean("success", false)) {
                        response.optString("message").ifBlank { "手表游标握手失败" }
                    }
                    requireSupportedLibraryProtocol(response)
                    require(response.optString("phase") == LibrarySyncPayload.PHASE_CURSOR) {
                        "手表未返回资料库游标"
                    }
                }
            }
            val peerDeviceId = cursorResponse?.optString("deviceId")?.trim().orEmpty()
                .ifBlank { ipSession.watchDeviceId }
            val request = manifestRequest
                ?: buildManifestRequest?.invoke(peerDeviceId, cursorResponse)
                ?: error("缺少资料库同步请求")
            val manifestRequests = if (cursorResponse?.let(LibrarySyncPayload::supportsManifestBatches) == true) {
                LibrarySyncPayload.buildManifestFrames(request)
            } else {
                listOf(request)
            }
            val manifestResponse = exchangeManifest(manifestRequests, write = { index, frame ->
                writeFrameLogged(
                    ipSession.outputStream,
                    sessionId,
                    batchLabel("manifestRequest", index, manifestRequests.size),
                    frame,
                    tracker
                )
            }) { attempt ->
                report(PhoneBluetoothSyncStage.TRANSFERRING, 25)
                readManifestFrames(ipSession.inputStream, sessionId, tracker, attempt) { ipSession.close() }
            }
            // Every manifest frame was validated before any success ACK or callback.
            val supportsArticleBatches = manifestResponse.optBoolean("supportsArticleBatches", false)
            val articleRequests = buildArticleRequests(manifestResponse, supportsArticleBatches)
            val articleRequestStats = frameStats(articleRequests)
            var requestWireBytesSent = 0L
            val requestTotalWireBytes = articleRequestStats.totalWireBytes.coerceAtLeast(1L)
            report(PhoneBluetoothSyncStage.TRANSFERRING, 30)
            articleRequests.forEachIndexed { index, articleRequest ->
                writeFrameLogged(
                    outputStream = ipSession.outputStream,
                    sessionId = sessionId,
                    label = batchLabel("articlesRequest", index, articleRequests.size),
                    payload = articleRequest,
                    byteTracker = tracker,
                    onBytesTransferred = { bytes ->
                        requestWireBytesSent += bytes
                        report(
                            PhoneBluetoothSyncStage.TRANSFERRING,
                            percentBetweenBytes(30, 58, requestWireBytesSent, requestTotalWireBytes)
                        )
                    }
                )
            }
            report(PhoneBluetoothSyncStage.TRANSFERRING, 58)
            val responseRead = readLibraryResponse(
                inputStream = ipSession.inputStream,
                sessionId = sessionId,
                onProgress = onProgress,
                byteTracker = tracker,
                readWithBudget = { read ->
                    val deadline = ipSession.inputStream as? IpReadDeadline
                    val initialTimeoutMs = libraryReadInitialTimeoutMs("libraryResponse")
                    if (deadline != null && initialTimeoutMs != null) {
                        deadline.withBudget(initialTimeoutMs, progressMs = DEFAULT_READ_PROGRESS_TIMEOUT_MS, read = read)
                    } else {
                        read()
                    }
                }
            )
            val response = responseRead.response
            report(PhoneBluetoothSyncStage.VERIFYING, 88)
            val exchange = BluetoothLibrarySyncExchange(
                deviceName = "WatchRSS 手表",
                deviceAddress = ipAddress,
                cursorResponse = cursorResponse,
                request = request,
                manifestResponse = manifestResponse,
                articleRequestFrameCount = articleRequests.size,
                responseFrameCount = responseRead.stats.frameCount,
                response = response
            )
            if (manifestResponse.optBoolean("supportsReceivedAck", false)) {
                writeResponseAck(
                    outputStream = ipSession.outputStream,
                    sessionId = sessionId,
                    success = true,
                    applied = false,
                    phase = BluetoothSyncProtocol.ACK_PHASE_RECEIVED
                )?.let { throw it }
            }
            try {
                applyResponse(exchange)
                writeResponseAck(
                    ipSession.outputStream,
                    sessionId,
                    success = true,
                    applied = ackApplied
                )?.let { throw it }
            } catch (throwable: Throwable) {
                writeResponseAck(
                    outputStream = ipSession.outputStream,
                    sessionId = sessionId,
                    success = false,
                    applied = false,
                    message = throwable.message
                )
                throw throwable
            }
            debugLog.appendEvent(
                event = "ip.library.complete",
                sessionId = sessionId,
                fields = payloadFields("manifestResponse", manifestResponse) +
                    frameStatsFields("articlesRequest", articleRequestStats) +
                    frameStatsFields("libraryResponse", responseRead.stats) +
                    mapOf("elapsedMs" to elapsedSince(totalStartedAt))
            )
            return exchange
        } catch (throwable: Throwable) {
            ipSession.close()
            debugLog.appendEvent(
                event = "ip.library.failed",
                sessionId = sessionId,
                fields = (manifestRequest?.let { payloadFields("manifestRequest", it) } ?: emptyMap()) + failureFields(throwable),
                throwable = throwable
            )
            throw throwable
        } finally {
            cancellationHandle?.dispose()
        }
    }

    private suspend fun exchangeLibraryOnSessionTransport(
        session: PhoneSyncSession,
        cursorRequest: JSONObject,
        buildManifestRequest: suspend (String, JSONObject?) -> JSONObject,
        buildArticleRequests: suspend (JSONObject, Boolean) -> List<JSONObject>,
        sessionId: String,
        onProgress: (PhoneBluetoothSyncProgress) -> Unit,
        applyResponse: suspend (BluetoothLibrarySyncExchange) -> Unit
    ): BluetoothLibrarySyncExchange {
        val transport = session.requireTransport()
        val recovery = currentCoroutineContext()[LibrarySyncRecovery]
        val bodyStats = recovery?.bodyTransferStats?.also { it.beginAttempt() }
        val ipSession = transport.ipSession
        val ioGuard = if (recovery != null && (ipSession != null || transport.owner.startsWith("rfcomm"))) {
            ipSession?.enableWireWriteTracking?.invoke()
            LibraryIoGuard(transport.generation, enabled = { true }, close = transport::close,
                remotelyClosed = { ipSession?.isClosed == true },
                beforeIo = transport::checkBinaryRevocation,
                wireWriteActivityNanos = ipSession?.wireWriteActivityNanos,
                wireConnectionId = ipSession?.wireConnectionId ?: 0L)
        } else null
        // IP already has a read deadline that follows activity before WebSocket buffering.
        val input = if (ipSession == null && ioGuard != null) ioGuard.input(transport.inputStream) else transport.inputStream
        val output = ioGuard?.output(transport.outputStream) ?: transport.outputStream
        val startedAt = SystemClock.elapsedRealtime()
        val tracker = ByteTransferTracker().apply { start() }
        var lastProgressStage: PhoneBluetoothSyncStage? = null
        var lastProgressPercent = -1
        fun report(stage: PhoneBluetoothSyncStage, percent: Int, force: Boolean = false) {
            val clamped = percent.coerceIn(0, 100)
            if (!force && lastProgressStage == stage && lastProgressPercent == clamped) return
            lastProgressStage = stage
            lastProgressPercent = clamped
            onProgress(
                PhoneBluetoothSyncProgress(
                    stage = stage,
                    percent = clamped,
                    bytesTransferred = tracker.bytesTransferred(),
                    bytesPerSecond = tracker.bytesPerSecond()
                )
            )
        }
        report(PhoneBluetoothSyncStage.CONNECTING, 5, force = true)
        val checkpoint = currentCoroutineContext()[LibraryArticleCheckpointExchange]
        val wireCursorRequest = session.requestForExchange(cursorRequest)
        if (checkpoint != null) wireCursorRequest.put(LibrarySyncPayload.ARTICLE_CHECKPOINT_FEATURE, true)
        writeFrameLogged(
            output,
            sessionId,
            "sessionCursorRequest",
            wireCursorRequest,
            tracker
        )
        val cursorResponse = readFrameLogged(
            input,
            sessionId,
            "sessionCursorResponse",
            tracker
        ).also { response ->
            requireLibraryFrameAccepted(response)
            require(response.optBoolean("success", false)) {
                response.optString("message").ifBlank { "手表游标握手失败" }
            }
            requireSupportedLibraryProtocol(response)
            require(response.optString("phase") == LibrarySyncPayload.PHASE_CURSOR) {
                "手表未返回资料库游标"
            }
            session.recordNegotiation(response)
            require(!session.legacyFallback) { "手表未接受持久同步会话" }
        }
        val peerDeviceId = cursorResponse.optString("deviceId").trim()
            .ifBlank { session.device.remoteDeviceId.ifBlank { session.device.address } }
        val checkpointEnabled = checkpoint != null && cursorResponse.optBoolean(LibrarySyncPayload.ARTICLE_CHECKPOINT_FEATURE)
        val request = buildManifestRequest(peerDeviceId, cursorResponse)
        if (checkpointEnabled) request.put(LibrarySyncPayload.ARTICLE_CHECKPOINT_FEATURE, true)
        val manifestRequests = if (LibrarySyncPayload.supportsManifestBatches(cursorResponse)) {
            LibrarySyncPayload.buildManifestFrames(request)
        } else {
            listOf(request)
        }
        val manifestResponse = exchangeManifest(manifestRequests, write = { index, frame ->
            writeFrameLogged(
                output,
                sessionId,
                batchLabel("sessionManifestRequest", index, manifestRequests.size),
                frame,
                tracker
            )
        }) { attempt ->
            report(PhoneBluetoothSyncStage.TRANSFERRING, 25)
            readManifestFrames(transport.inputStream, sessionId, tracker, attempt) { transport.close() }
        }
        // Every manifest frame was validated before any success ACK or callback.
        val supportsArticleBatches = manifestResponse.optBoolean("supportsArticleBatches", false)
        val articleRequests = buildArticleRequests(manifestResponse, supportsArticleBatches)
        val articleRequestStats = frameStats(articleRequests)
        var requestWireBytesSent = 0L
        val requestTotalWireBytes = articleRequestStats.totalWireBytes.coerceAtLeast(1L)
        report(PhoneBluetoothSyncStage.TRANSFERRING, 30)
        val sentIds = mutableSetOf<String>()
        val newlySent = linkedMapOf<String, String>()
        articleRequests.forEachIndexed { index, articleRequest ->
            val checkpointBoundary = checkpointEnabled && LibrarySyncPayload.wantsArticleCheckpoint(articleRequests, index)
            if (checkpointEnabled) articleRequest.put("libraryCheckpoint", checkpointBoundary)
            val startOfFrame = requestWireBytesSent
            try {
                writeFrameLogged(
                    outputStream = output,
                    sessionId = sessionId,
                    label = batchLabel("sessionArticlesRequest", index, articleRequests.size),
                    payload = articleRequest,
                    byteTracker = tracker,
                    onBytesTransferred = { bytes ->
                        requestWireBytesSent += bytes
                        report(
                            PhoneBluetoothSyncStage.TRANSFERRING,
                            percentBetweenBytes(30, 58, requestWireBytesSent, requestTotalWireBytes)
                        )
                    }
                )
            } catch (failure: IOException) {
                bodyStats?.partialWire(requestWireBytesSent - startOfFrame)
                throw failure
            }
            bodyStats?.frame("send", articleRequest)
            if (checkpointEnabled) {
                val articles = articleRequest.optJSONArray("articles") ?: JSONArray()
                for (entry in 0 until articles.length()) {
                    val article = articles.getJSONObject(entry)
                    val id = article.getString("articleId")
                    sentIds += id
                    newlySent[id] = article.optString("contentHash")
                }
                if (checkpointBoundary) {
                    LibrarySyncPayload.requireArticleBatchAck(
                        transport.withReadDeadlineBudget(
                            initialMs = libraryReadInitialTimeoutMs("libraryBatchAck"),
                            progressMs = DEFAULT_READ_PROGRESS_TIMEOUT_MS
                        ) {
                            readFrameLogged(input, sessionId, "libraryBatchAck")
                        },
                        "phoneToWatch", index, sentIds.size
                    )
                    newlySent.forEach { (id, hash) -> recovery?.confirmedProgress("sendArticle", "$id|$hash") }
                    newlySent.clear()
                }
            }
        }
        report(PhoneBluetoothSyncStage.TRANSFERRING, 58)
        val receivedIds = mutableSetOf<String>()
        val responseRead = readLibraryResponse(
            inputStream = input,
            sessionId = sessionId,
            onProgress = onProgress,
            byteTracker = tracker,
            readWithBudget = { read ->
                transport.withReadDeadlineBudget(
                    initialMs = libraryReadInitialTimeoutMs("libraryResponse"),
                    progressMs = DEFAULT_READ_PROGRESS_TIMEOUT_MS,
                    block = read
                )
            }
        ) { frame, index ->
            bodyStats?.frame("receive", frame)
            if (checkpoint != null) {
                checkpoint.receiveFrame(frame, checkpointEnabled)
                if (checkpointEnabled) {
                    val articles = frame.optJSONArray("articles") ?: JSONArray()
                    for (entry in 0 until articles.length()) receivedIds += articles.getJSONObject(entry).getString("articleId")
                    if (frame.optBoolean("libraryCheckpoint")) {
                        require(receivedIds.all(checkpoint.isApplied)) { "资料批次正文尚未完整应用" }
                        writeFrameLogged(output, sessionId, "libraryBatchAck",
                            LibrarySyncPayload.articleBatchAck("watchToPhone", index, receivedIds.size))
                    }
                }
            }
        }
        val exchange = BluetoothLibrarySyncExchange(
            deviceName = session.device.name,
            deviceAddress = session.device.address,
            cursorResponse = cursorResponse,
            request = request,
            manifestResponse = manifestResponse,
            articleRequestFrameCount = articleRequests.size,
            responseFrameCount = responseRead.stats.frameCount,
            response = responseRead.response
        )
        report(PhoneBluetoothSyncStage.VERIFYING, 88)
        if (manifestResponse.optBoolean("supportsReceivedAck", false)) {
            writeResponseAck(
                outputStream = output,
                sessionId = sessionId,
                success = true,
                applied = false,
                phase = BluetoothSyncProtocol.ACK_PHASE_RECEIVED
            )?.let { throw it }
        }
        try {
            applyResponse(exchange)
            transport.legacyResponseAdmission?.invoke()
            writeResponseAck(
                output,
                sessionId,
                success = true,
                applied = true
            )?.let { throw it }
        } catch (throwable: Throwable) {
            writeResponseAck(
                outputStream = output,
                sessionId = sessionId,
                success = false,
                applied = false,
                message = throwable.message
            )
            throw throwable
        }
        debugLog.appendEvent(
            event = "sync.session.library.complete",
            sessionId = sessionId,
            fields = frameStatsFields("articlesRequest", articleRequestStats) +
                frameStatsFields("libraryResponse", responseRead.stats) +
                bodyStats?.snapshot().orEmpty() +
                mapOf(
                    "deviceAddress" to session.device.address,
                    "elapsedMs" to elapsedSince(startedAt)
                )
        )
        return exchange
    }

    @SuppressLint("MissingPermission")
    private suspend fun probeLibrarySyncDevice(
        device: BluetoothDevice,
        deviceId: String,
        sessionId: String,
        timeoutMs: Long,
        retainSession: Boolean,
        allowIpUpgrade: Boolean = true,
        keepRfcomm: (suspend (PhoneSyncSession, String) -> Boolean)? = null
    ): ProbedWatch {
        debugLog.appendEvent(
            event = "bt.library.probe.device.start",
            sessionId = sessionId,
            fields = deviceFields(device) + mapOf("timeoutMs" to timeoutMs)
        )
        val result = runCatching {
            probeLibrarySyncDeviceWithManifestFallback(
                device = device,
                deviceId = deviceId,
                sessionId = sessionId,
                fallbackTimeoutMs = timeoutMs,
                allowIpUpgrade = allowIpUpgrade
            )
        }
        if (result.exceptionOrNull() is CancellationException) currentCoroutineContext().ensureActive()
        if (currentCoroutineContext()[BluetoothOperationBudget]?.negotiated == true && result.isFailure) {
            result.exceptionOrNull()?.let { failure ->
                if (failure is SecurityException || failure is LibraryBluetoothUnavailable) throw failure
            }
            requireBluetoothConnectPermission()
            if (context.getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled == false)
                throw LibraryBluetoothUnavailable()
        }
        val identity = result.getOrNull()
        var ipSession: PhoneIpSyncSession? = null
        var sessionLease = identity?.session
        var handedOff = false
        try {
        ipSession = identity
            ?.takeIf { it.ipUpgradeAccepted && it.deviceId.isNotBlank() &&
                !(retainSession && sessionLease?.let { lease -> keepRfcomm?.invoke(lease, sessionId) } == true) }
            ?.let { awaitIpSession(it.deviceId, IP_UPGRADE_WAIT_MS) }
        if (ipSession != null && sessionLease != null) {
            runCatching { sessionLease.complete("$sessionId-rfcomm-upgrade") }
            sessionLease.close()
            sessionLease = if (retainSession) {
                createIpPhoneSyncSession(device, deviceId, identity, ipSession)
            } else {
                ipSession.close()
                null
            }
        } else if (!retainSession) {
            sessionLease?.let { lease ->
                runCatching { lease.complete("$sessionId-probe-complete") }
                lease.close()
            }
            sessionLease = null
            ipSession?.close()
        }
        val keepLegacyIpSession =
            retainSession && sessionLease == null && ipSession != null &&
                identity?.supportsPersistentSession == false
        val probe = result.fold(
            onSuccess = { identity ->
                PhoneBluetoothWatchProbeResult(
                    device = (sessionLease?.device ?: ipSession?.takeIf { keepLegacyIpSession }?.let { session ->
                        PhoneBluetoothWatchDevice(
                            name = "${device.name.orEmpty()} (${session.routeKind.wireName})",
                            address = PhoneIpSyncSessionRegistry.IP_DEVICE_PREFIX + identity.deviceId,
                            uuidCount = device.uuids?.size ?: 0,
                            remoteDeviceId = identity.deviceId,
                            bluetoothAddress = device.address,
                            supportsPersistentSession = identity.supportsPersistentSession
                        )
                    } ?: device.toWatchDevice(
                        remoteDeviceId = identity.deviceId,
                        supportsPersistentSession = identity.supportsPersistentSession
                    )).copy(appVersion = identity.appVersion, appVersionCode = identity.appVersionCode),
                    reachable = true,
                    message = if (sessionLease?.device?.address?.startsWith(
                            PhoneIpSyncSessionRegistry.IP_DEVICE_PREFIX
                        ) == true || keepLegacyIpSession
                    ) {
                        "已通过蓝牙升级到 IP"
                    } else {
                        null
                    },
                    capabilities = identity.capabilities,
                    supportsSyncOperation = identity.session?.supportsOperationHandoff == true
                )
            },
            onFailure = { throwable ->
                PhoneBluetoothWatchProbeResult(
                    device = device.toWatchDevice(),
                    reachable = false,
                    message = probeFailureMessage(throwable),
                    failureCode = watchLibraryClearFailure(throwable, WatchLibraryClearPhase.PROBING).errorCode
                )
            }
        )
        probe.capabilities?.let {
            synchronized(capabilitiesByAddress) {
                capabilitiesByAddress[device.address] = it
                if (probe.device.address.startsWith(PhoneIpSyncSessionRegistry.IP_DEVICE_PREFIX)) {
                    capabilitiesByAddress[probe.device.address] = it
                }
            }
        }
        debugLog.appendEvent(
            event = "bt.library.probe.device.complete",
            sessionId = sessionId,
            fields = deviceFields(device) + mapOf(
                "reachable" to probe.reachable,
                "message" to probe.message.orEmpty()
            )
        )
        sessionLease?.bindCancellation(currentCoroutineContext()[Job])
        currentCoroutineContext().ensureActive()
        return ProbedWatch(probe, sessionLease).also { handedOff = true }
        } finally {
            if (!handedOff) { sessionLease?.close(); ipSession?.close() }
        }
    }

    private suspend fun probeLibrarySyncDeviceWithManifestFallback(
        device: BluetoothDevice,
        deviceId: String,
        sessionId: String,
        fallbackTimeoutMs: Long,
        allowIpUpgrade: Boolean = true,
        connectionAlreadyLocked: Boolean = false
    ): ProbeIdentity {
        val direct = probeDirectWithPersistentSessionSdpRecovery(device, deviceId, sessionId, allowIpUpgrade)
        if (direct != null) {
            debugLog.appendEvent(
                event = "bt.library.probe.direct.success",
                sessionId = sessionId,
                fields = mapOf(
                    "deviceId" to direct.deviceId,
                    "persistentSessionAccepted" to direct.persistentSessionAccepted
                )
            )
            return direct
        }
        debugLog.appendEvent(
            event = "bt.library.probe.direct.compat.fallback",
            sessionId = sessionId,
            fields = emptyMap()
        )
        return withTimeout(fallbackTimeoutMs) {
            suspend fun readManifest() = exchangeLibraryUnlocked(
                cursorRequest = null,
                buildManifestRequest = null,
                deviceNameHint = null,
                applyResponse = {},
                manifestRequest = buildProbeManifestRequest(deviceId),
                buildArticleRequests = { _, _ ->
                    listOf(LibrarySyncPayload.buildEmptyArticlesProbeRequest(deviceId))
                },
                deviceAddress = device.address,
                sessionId = "$sessionId-manifest",
                onProgress = {},
                ackApplied = false,
                rememberDeviceOnSuccess = false
            ).manifestResponse
            val response = if (connectionAlreadyLocked) readManifest() else connectionMutex.withLock { readManifest() }
            response.let {
                requireSupportedLibraryProtocol(it)
                ProbeIdentity(
                    it.optString("deviceId").trim(),
                    it.optJSONObject("watchCapabilities")?.toWatchCapabilities(),
                    it.optBoolean(FIELD_IP_UPGRADE_ACCEPTED, false),
                    it.optBoolean(BluetoothSyncProtocol.FIELD_SUPPORTS_PERSISTENT_SESSION, false),
                    false,
                    appVersion = watchAppVersion(it),
                    appVersionCode = watchAppVersionCode(it)
                )
            }
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun probeDirectWithPersistentSessionSdpRecovery(
        device: BluetoothDevice,
        deviceId: String,
        sessionId: String,
        allowIpUpgrade:Boolean=true
    ): ProbeIdentity? {
        val owner = currentCoroutineContext()[Job]
        var fastFailureRetries = 0
        while (true) {
            val attempt = fastFailureRetries + 1
            val attemptStartedAt = SystemClock.elapsedRealtime()
            val attemptSessionId = if (attempt == 1) {
                "$sessionId-direct"
            } else {
                "$sessionId-direct-retry${attempt - 1}"
            }
            var pending: ProbeIdentity? = null
            val result = runCatching {
                withTimeout(DIRECT_PROBE_TIMEOUT_MS) {
                    probeDirectPersistentOnce(device, deviceId, attemptSessionId, allowIpUpgrade).also {
                        pending = it
                        it?.session?.bindCancellation(owner)
                        currentCoroutineContext().ensureActive()
                    }
                }
            }
            if (result.isFailure) pending?.session?.close()
            if (result.isSuccess) return result.getOrThrow()
            val throwable = result.exceptionOrNull() ?: error("蓝牙探测失败但没有异常")
            if (currentCoroutineContext()[BluetoothOperationBudget]?.negotiated == true &&
                (throwable is SecurityException || throwable is LibraryBluetoothUnavailable)) throw throwable
            if (throwable is CancellationException) currentCoroutineContext().ensureActive()
            val elapsedMs = elapsedSince(attemptStartedAt)
            val recovery = sdpProbeFailureRecovery(
                elapsedMs = elapsedMs,
                timedOut = throwable is TimeoutCancellationException,
                completedFastFailureRetries = fastFailureRetries,
                stageElapsedMs = (throwable as? ProbeTransportException)?.stageElapsedMs
            )
            debugLog.appendEvent(
                event = "bt.library.probe.direct.failed",
                sessionId = sessionId,
                fields = failureFields(throwable) + mapOf(
                    "attempt" to attempt,
                    "elapsedMs" to elapsedMs,
                    "stageElapsedMs" to (throwable as? ProbeTransportException)?.stageElapsedMs,
                    "recoveryDelayMs" to recovery.delayMs,
                    "retrySameCandidate" to recovery.retrySameCandidate
                ),
                throwable = throwable
            )
            delay(recovery.delayMs)
            if (recovery.retrySameCandidate) {
                fastFailureRetries += 1
                continue
            }
            throw throwable
        }
    }

    @SuppressLint("MissingPermission")
    internal suspend fun probeDirectPersistentOnce(
        device: BluetoothDevice,
        deviceId: String,
        sessionId: String,
        allowIpUpgrade:Boolean=true
    ): ProbeIdentity? {
        var socket: BluetoothSocket? = null
        var cancellationHandle: DisposableHandle? = null
        var transferred: PhoneSyncSession? = null
        var stage = "connect"
        var stageStartedAt = SystemClock.elapsedRealtime()
        return try {
            val created = probeSocketFactory(device)
            socket = created
            cancellationHandle = installSocketCancellationLogger(sessionId, "directProbe") { created }
            currentCoroutineContext().ensureActive()
            connectLogged(created, sessionId, device)
            stage = "read"
            stageStartedAt = SystemClock.elapsedRealtime()
            val request = BluetoothSyncProtocol.withPersistentSessionRequest(
                withSyncObjectsProbe(LibrarySyncPayload.buildProbeRequest(deviceId))
            ).apply {
                if(allowIpUpgrade)(context.applicationContext as? PhoneCompanionApplication)
                    ?.currentIpEndpointDescriptorForSync()
                    ?.let { put(FIELD_IP_ENDPOINT_DESCRIPTOR, it) }
            }
            writeFrameLogged(socket, sessionId, "probeRequest", request)
            val response = readFrameLogged(socket, sessionId, "probeResponse")
            constrainOptionalBleCapabilities(request, response)
            B2Routing.checkDiscovery(response)
            writeResponseAck(socket, sessionId, success = true, applied = true)
            val connectedSocket = checkNotNull(socket)
            if (!response.optBoolean("success", false)) {
                closeSocketLogged(connectedSocket, sessionId, "probe-rejected")
                socket = null
                null
            } else {
                requireSupportedLibraryProtocol(response)
                val supportsPersistent = response.optBoolean(
                    BluetoothSyncProtocol.FIELD_SUPPORTS_PERSISTENT_SESSION,
                    false
                )
                val accepted = supportsPersistent && response.optBoolean(
                    BluetoothSyncProtocol.FIELD_PERSISTENT_SESSION_ACCEPTED,
                    false
                )
                ProbeIdentity(
                    deviceId = response.optString("deviceId").trim(),
                    capabilities = response.optJSONObject("watchCapabilities")?.toWatchCapabilities(),
                    ipUpgradeAccepted = response.optBoolean(FIELD_IP_UPGRADE_ACCEPTED, false),
                    supportsPersistentSession = supportsPersistent,
                    persistentSessionAccepted = accepted,
                    appVersion = watchAppVersion(response),
                    appVersionCode = watchAppVersionCode(response),
                    session = if (accepted) {
                        createBluetoothPhoneSyncSession(
                            device,
                            deviceId,
                            response,
                            connectedSocket
                        ).also {
                            transferred = it
                            socket = null
                        }
                    } else {
                        closeSocketLogged(connectedSocket, sessionId, "probe-legacy")
                        socket = null
                        null
                    }
                )
            }
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            if (failure is java.net.ProtocolException) throw failure
            if (failure is IOException) throw ProbeTransportException(stage, failure, elapsedSince(stageStartedAt))
            throw failure
        } finally {
            cancellationHandle?.dispose()
            if (!currentCoroutineContext().isActive) transferred?.close()
            socket?.let { closeSocketLogged(it, sessionId, "probe") }
        }
    }

    private suspend fun probeDirectWithSdpRecovery(
        device: BluetoothDevice,
        deviceId: String,
        sessionId: String
    ): BluetoothSyncExchange {
        var fastFailureRetries = 0
        while (true) {
            val attempt = fastFailureRetries + 1
            val attemptStartedAt = SystemClock.elapsedRealtime()
            val attemptSessionId = if (attempt == 1) {
                "$sessionId-direct"
            } else {
                "$sessionId-direct-retry${attempt - 1}"
            }
            val result = runCatching {
                withTimeout(DIRECT_PROBE_TIMEOUT_MS) {
                    exchange(
                        request = withSyncObjectsProbe(LibrarySyncPayload.buildProbeRequest(deviceId)).apply {
                            (context.applicationContext as? PhoneCompanionApplication)
                                ?.currentIpEndpointDescriptorForSync()
                                ?.let { put(FIELD_IP_ENDPOINT_DESCRIPTOR, it) }
                        },
                        deviceAddress = device.address,
                        sessionId = attemptSessionId,
                        rememberDeviceOnSuccess = false
                    )
                }
            }
            if (result.isSuccess) return result.getOrThrow()

            val throwable = result.exceptionOrNull() ?: error("蓝牙探测失败但没有异常")
            if (currentCoroutineContext()[BluetoothOperationBudget]?.negotiated == true &&
                (throwable is SecurityException || throwable is LibraryBluetoothUnavailable)) throw throwable
            if (throwable is CancellationException) {
                currentCoroutineContext().ensureActive()
            }
            val elapsedMs = elapsedSince(attemptStartedAt)
            val recovery = sdpProbeFailureRecovery(
                elapsedMs = elapsedMs,
                timedOut = throwable is TimeoutCancellationException,
                completedFastFailureRetries = fastFailureRetries
            )
            debugLog.appendEvent(
                event = "bt.library.probe.direct.failed",
                sessionId = sessionId,
                fields = failureFields(throwable) + mapOf(
                    "attempt" to attempt,
                    "elapsedMs" to elapsedMs,
                    "recoveryDelayMs" to recovery.delayMs,
                    "retrySameCandidate" to recovery.retrySameCandidate
                ),
                throwable = throwable
            )
            delay(recovery.delayMs)
            if (recovery.retrySameCandidate) {
                fastFailureRetries += 1
                continue
            }
            throw throwable
        }
    }

    private suspend fun awaitIpSession(deviceId: String, timeoutMs: Long): PhoneIpSyncSession? {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            PhoneIpSyncSessionRegistry.session(deviceId)?.let { return it }
            delay(IP_UPGRADE_POLL_INTERVAL_MS)
        }
        return PhoneIpSyncSessionRegistry.session(deviceId)
    }

    @SuppressLint("MissingPermission")
    private fun createBluetoothPhoneSyncSession(
        device: BluetoothDevice,
        localDeviceId: String,
        response: JSONObject,
        socket: BluetoothSocket
    ): PhoneSyncSession {
        val remoteDeviceId = response.optString("deviceId").trim()
        val watchDevice = device.toWatchDevice(
            remoteDeviceId = remoteDeviceId,
            supportsPersistentSession = true
        )
        return PhoneSyncSession(
            client = this,
            device = watchDevice,
            localDeviceId = localDeviceId,
            transport = PhoneSyncSession.Transport(
                inputStream = socket.inputStream,
                outputStream = socket.outputStream,
                owner = "rfcomm",
                closeOnLegacyFallback = true,
                closeTransport = { runCatching { socket.close() } }
            ),
            persistentAccepted = true,
            negotiationPending = false,
            ipUpgradeExpected = response.optBoolean(FIELD_IP_UPGRADE_ACCEPTED, false)
        ).also {
            it.bindingProbe=JSONObject(response.toString())
            it.supportsOperationHandoff=response.optBoolean("supportsSyncOperationV1")
        }
    }

    @SuppressLint("MissingPermission")
    private fun createIpPhoneSyncSession(
        device: BluetoothDevice,
        localDeviceId: String,
        identity: ProbeIdentity,
        ipSession: PhoneIpSyncSession
    ): PhoneSyncSession = createIpPhoneSyncSession(
        device = PhoneBluetoothWatchDevice(
            name = device.name.orEmpty(),
            address = PhoneIpSyncSessionRegistry.IP_DEVICE_PREFIX + identity.deviceId,
            uuidCount = device.uuids?.size ?: 0,
            remoteDeviceId = identity.deviceId,
            bluetoothAddress = device.address,
            supportsPersistentSession = true
        ),
        localDeviceId = localDeviceId,
        ipSession = ipSession
    ).also { it.supportsOperationHandoff=identity.session?.supportsOperationHandoff==true }

    private fun createIpPhoneSyncSession(
        device: PhoneBluetoothWatchDevice,
        localDeviceId: String,
        ipSession: PhoneIpSyncSession
    ): PhoneSyncSession {
        val remoteDeviceId = device.remoteDeviceId.ifBlank { ipSession.watchDeviceId }
        val watchDevice = device.copy(
            name = "${device.name} (${ipSession.routeKind.wireName})",
            address = PhoneIpSyncSessionRegistry.IP_DEVICE_PREFIX + remoteDeviceId,
            remoteDeviceId = remoteDeviceId,
            supportsPersistentSession = true
        )
        return PhoneSyncSession(
            client = this,
            device = watchDevice,
            localDeviceId = localDeviceId,
            transport = PhoneSyncSession.Transport(
                inputStream = ipSession.inputStream,
                outputStream = ipSession.outputStream,
                owner = "ip:${ipSession.routeKind.wireName}",
                closeOnLegacyFallback = false,
                ipSession = ipSession,
                closeTransport = { ipSession.close() }
            ),
            persistentAccepted = false,
            negotiationPending = true,
            ipUpgradeExpected = false
        )
    }

    private fun requireSupportedLibraryProtocol(payload: JSONObject) {
        val version = payload.optInt("version", 0)
        require(version >= LibrarySyncPayload.MIN_SUPPORTED_WATCH_PROTOCOL_VERSION) {
            "手表资料库同步协议为 v$version，至少需要 v${LibrarySyncPayload.MIN_SUPPORTED_WATCH_PROTOCOL_VERSION}；请先升级手表端"
        }
    }

    private suspend fun readLibraryResponse(
        inputStream: InputStream,
        sessionId: String,
        onProgress: (PhoneBluetoothSyncProgress) -> Unit,
        byteTracker: ByteTransferTracker,
        readWithBudget: (() -> JSONObject) -> JSONObject = { it() },
        onFrame: suspend (JSONObject, Int) -> Unit = { _, _ -> }
    ): LibraryResponseRead {
        var lastPercent = -1
        fun report(percent: Int) {
            val clampedPercent = percent.coerceIn(0, 100)
            if (clampedPercent == lastPercent) return
            lastPercent = clampedPercent
            onProgress(
                PhoneBluetoothSyncProgress(
                    PhoneBluetoothSyncStage.TRANSFERRING,
                    clampedPercent,
                    byteTracker.bytesTransferred(),
                    byteTracker.bytesPerSecond()
                )
            )
        }

        report(60)
        var responseWireBytesRead = 0L
        val first = readWithBudget {
            readFrameLogged(
                inputStream = inputStream,
                sessionId = sessionId,
                label = "libraryResponse",
                byteTracker = byteTracker,
                onBytesTransferred = { bytes ->
                    responseWireBytesRead += bytes
                }
            )
        }
        requireLibraryFrameAccepted(first)
        val batchCount = validateBatchFrame(
            frame = first,
            label = "libraryResponse",
            expectedPhase = PHASE_COMPLETE,
            expectedIndex = 0,
            expectedBatchCount = null
        )
        onFrame(first, 0)
        val accumulator = CombinedLibraryResponse(first)
        var stats = frameStats(first)
        var completed = 1
        val responseTotalWireBytes = first
            .optPositiveLong(LibrarySyncPayload.FIELD_BATCH_TOTAL_WIRE_BYTES)
            ?.takeIf { it >= responseWireBytesRead }
        if (responseTotalWireBytes != null) {
            report(percentBetweenBytes(60, 100, responseWireBytesRead, responseTotalWireBytes))
        } else {
            report(percentBetween(60, 100, completed, batchCount))
        }
        while (completed < batchCount) {
            val index = completed
            val frame = readWithBudget {
                readFrameLogged(
                    inputStream = inputStream,
                    sessionId = sessionId,
                    label = batchLabel("libraryResponse", index, batchCount),
                    byteTracker = byteTracker,
                    onBytesTransferred = { bytes ->
                        responseWireBytesRead += bytes
                        if (responseTotalWireBytes != null) {
                            report(percentBetweenBytes(60, 100, responseWireBytesRead, responseTotalWireBytes))
                        }
                    }
                )
            }
            requireLibraryFrameAccepted(frame)
            validateBatchFrame(
                frame = frame,
                label = "libraryResponse",
                expectedPhase = PHASE_COMPLETE,
                expectedIndex = index,
                expectedBatchCount = batchCount
            )
            onFrame(frame, index)
            accumulator.append(frame)
            stats = stats + frameStats(frame)
            completed += 1
            if (responseTotalWireBytes == null) {
                report(percentBetween(60, 100, completed, batchCount))
            }
        }
        report(100)
        return LibraryResponseRead(
            response = accumulator.toPayload(),
            stats = stats
        )
    }

    private fun readManifestFrames(
        inputStream: InputStream,
        sessionId: String,
        byteTracker: ByteTransferTracker,
        attempt: LibraryManifestRetry.Attempt?,
        disconnect: () -> Unit
    ): JSONObject {
        val guard = inputStream as? IpReadDeadline ?: IpReadDeadline(
            inputStream, timeoutMessage = { "同步连接读取无进展（${it}ms）" }
        ) { runCatching(disconnect) }
        return guard.withBudget(MANIFEST_PREPARATION_TIMEOUT_MS, progressMs = 30_000L) {
            readManifestFramesBody(guard, sessionId, byteTracker, attempt)
        }
    }

    private fun readManifestFramesBody(
        inputStream: InputStream,
        sessionId: String,
        byteTracker: ByteTransferTracker,
        attempt: LibraryManifestRetry.Attempt?
    ): JSONObject {
        attempt?.reading(0)
        val first = readFrameLogged(
            inputStream = inputStream,
            sessionId = sessionId,
            label = "manifestResponse",
            byteTracker = byteTracker
        )
        requireLibraryFrameAccepted(first)
        val batchCount = LibrarySyncPayload.manifestBatchCount(first)
        if (batchCount <= 1) return first
        require(batchCount <= LibrarySyncPayload.MAX_MANIFEST_BATCH_COUNT) { "资料库清单批次数过多" }
        val frames = ArrayList<JSONObject>(batchCount)
        frames += first
        for (index in 1 until batchCount) {
            attempt?.reading(index)
            frames += readFrameLogged(
                inputStream = inputStream,
                sessionId = sessionId,
                label = batchLabel("manifestResponse", index, batchCount),
                byteTracker = byteTracker
            ).also(::requireLibraryFrameAccepted)
        }
        return LibrarySyncPayload.combineManifestFrames(frames)
    }

    private class CombinedLibraryResponse(first: JSONObject) {
        private val firstFrame = first
        private val articles = JSONArray()
        private val sources = JSONArray()
        private val bodyRequests = JSONArray()
        private var success = true

        init {
            append(first)
        }

        fun append(frame: JSONObject) {
            success = success && frame.optBoolean("success", true)
            copyArray(frame.optJSONArray("articles"), articles)
            copyArray(frame.optJSONArray("rssSources"), sources)
            copyArray(frame.optJSONArray("bodyRequests"), bodyRequests)
        }

        fun toPayload(): JSONObject {
            return JSONObject().apply {
                put("success", success)
                put("version", firstFrame.optInt("version", LibrarySyncPayload.PROTOCOL_VERSION))
                put("action", BluetoothSyncProtocol.ACTION_SYNC_LIBRARY)
                put("phase", firstFrame.optString("phase").ifBlank { PHASE_COMPLETE })
                put("deviceId", firstFrame.optString("deviceId"))
                put("sentAt", firstFrame.optLong("sentAt"))
                put("articles", articles)
                if (sources.length() > 0) {
                    put("rssSources", sources)
                }
                if (bodyRequests.length() > 0) {
                    put("bodyRequests", bodyRequests)
                }
                firstFrame.optJSONObject("stats")?.let { put("stats", it) }
                firstFrame.optString("message").takeIf { it.isNotBlank() }?.let { put("message", it) }
            }
        }

        private fun copyArray(source: JSONArray?, target: JSONArray) {
            if (source == null) return
            for (index in 0 until source.length()) {
                source.optJSONObject(index)?.let(target::put)
            }
        }
    }

    @SuppressLint("MissingPermission")
    internal suspend fun selectBondedWatchDevice(
        devices: Set<BluetoothDevice>,
        deviceAddress: String?,
        deviceNameHint: String?
    ): BluetoothDevice {
        devices.forEach { device ->
            Log.i(
                TAG,
                "bonded device name=${device.name} address=${device.address} uuids=${device.uuids?.joinToString()}"
            )
        }
        val normalizedAddress = deviceAddress?.trim()?.uppercase()
        if (!normalizedAddress.isNullOrEmpty()) {
            return devices.firstOrNull { it.address.uppercase() == normalizedAddress }
                ?: error("未找到指定蓝牙设备：$deviceAddress")
        }
        val hint = deviceNameHint?.trim()?.lowercase().orEmpty()
        if (hint.isNotEmpty()) {
            devices.firstOrNull { it.name.orEmpty().lowercase().contains(hint) }?.let { return it }
        }
        cachedDeviceAddress()?.let { cachedAddress ->
            devices.firstOrNull { it.address.equals(cachedAddress, ignoreCase = true) }?.let { return it }
        }
        val watches = sortedWatchDevices(devices)
        if (watches.isEmpty()) error("未找到已配对手表蓝牙设备")
        if (watches.size == 1) return watches.single()
        val phone = com.lightningstudio.watchrss.phone.data.local.PhoneDeviceIdentity(context).deviceId
        val window = rotatingProbeCandidateWindow(watches, probeCapacity(LIBRARY_PROBE_TIMEOUT_MS, DEFAULT_DEVICE_PROBE_TIMEOUT_MS),
            probeCandidateOffset())
        rememberProbeCandidateOffset(window.nextOffset)
        val reachable = window.candidates.filter { device ->
            val identity = try {
                probeLibrarySyncDeviceWithManifestFallback(device, phone, "select-watch", DEFAULT_DEVICE_PROBE_TIMEOUT_MS,
                    allowIpUpgrade = false, connectionAlreadyLocked = true)
            } catch (disabled: LibraryBluetoothUnavailable) {
                throw disabled
            } catch (incompatible: IllegalArgumentException) {
                null
            } catch (failure: IOException) {
                null
            } catch (timeout: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                null
            }
            identity?.session?.close()
            identity != null
        }
        return reachable.singleOrNull() ?: if (reachable.isEmpty()) error("没有手表响应蓝牙探测")
            else error("多块手表正在监听，请在同步页选择目标手表")
    }

    @SuppressLint("MissingPermission")
    private fun sortedWatchDevices(devices: Set<BluetoothDevice>): List<BluetoothDevice> =
        devices
            .sortedBy { it.name.orEmpty() }
            .filter(::looksLikeWatchDevice)

    @SuppressLint("MissingPermission")
    private fun probeCandidateWatchDevices(
        devices: Set<BluetoothDevice>,
        activeWatchAddresses: Set<String>
    ): List<BluetoothDevice> {
        val cachedAddress = cachedDeviceAddress()
        val watchDevices = sortedWatchDevices(devices).toMutableList()
        if (!cachedAddress.isNullOrBlank()) {
            val cachedDevice = devices.firstOrNull { it.address.equals(cachedAddress, ignoreCase = true) }
            if (cachedDevice != null && watchDevices.none { it.address.equals(cachedDevice.address, ignoreCase = true) }) {
                watchDevices.add(0, cachedDevice)
            }
        }
        return orderWatchCandidates(
            watchDevices.distinctBy { it.address.uppercase() }, activeWatchAddresses, cachedAddress
        ) { it.address }
    }

    @SuppressLint("MissingPermission")
    private suspend fun activeWatchDeviceAddresses(
        bluetoothManager: BluetoothManager,
        adapter: BluetoothAdapter,
        bondedDevices: Set<BluetoothDevice>,
        sessionId: String
    ): Set<String> {
        val watchAddresses = sortedWatchDevices(bondedDevices)
            .mapTo(mutableSetOf()) { it.address.uppercase() }
        if (watchAddresses.isEmpty()) return emptySet()

        val gattDevices = listOf(BluetoothProfile.GATT_SERVER, BluetoothProfile.GATT)
            .flatMap { profile ->
                runCatching { bluetoothManager.getConnectedDevices(profile) }
                    .onFailure { throwable ->
                        logActiveProfileFailure(sessionId, profile, throwable)
                    }
                    .getOrDefault(emptyList())
            }
        val profileDevices = coroutineScope {
            ACTIVE_WATCH_PROFILE_IDS
                .map { profile ->
                    async { connectedProfileDevices(adapter, profile, sessionId) }
                }
                .awaitAll()
                .flatten()
        }
        val activeAddresses = (gattDevices + profileDevices)
            .map { it.address.uppercase() }
            .filterTo(linkedSetOf()) { it in watchAddresses }
        debugLog.appendEvent(
            event = "bt.library.probe.active-devices",
            sessionId = sessionId,
            fields = mapOf(
                "activeCandidates" to activeAddresses.size,
                "activeAddresses" to activeAddresses.joinToString(",")
            )
        )
        return activeAddresses
    }

    @SuppressLint("MissingPermission")
    private suspend fun connectedProfileDevices(
        adapter: BluetoothAdapter,
        profile: Int,
        sessionId: String
    ): List<BluetoothDevice> {
        val devices = withTimeoutOrNull(ACTIVE_WATCH_PROFILE_QUERY_TIMEOUT_MS) {
            suspendCancellableCoroutine { continuation ->
                val listener = object : BluetoothProfile.ServiceListener {
                    override fun onServiceConnected(
                        connectedProfile: Int,
                        proxy: BluetoothProfile
                    ) {
                        val connectedDevices = runCatching { proxy.connectedDevices }
                            .onFailure { throwable ->
                                logActiveProfileFailure(sessionId, connectedProfile, throwable)
                            }
                            .getOrDefault(emptyList())
                        runCatching { adapter.closeProfileProxy(connectedProfile, proxy) }
                        if (continuation.isActive) continuation.resume(connectedDevices)
                    }

                    override fun onServiceDisconnected(disconnectedProfile: Int) {
                        if (continuation.isActive) continuation.resume(emptyList())
                    }
                }
                val requested = runCatching {
                    adapter.getProfileProxy(context.applicationContext, listener, profile)
                }.onFailure { throwable ->
                    logActiveProfileFailure(sessionId, profile, throwable)
                }.getOrDefault(false)
                if (!requested && continuation.isActive) continuation.resume(emptyList())
            }
        }
        if (devices == null) {
            debugLog.appendEvent(
                event = "bt.library.probe.active-profile-timeout",
                sessionId = sessionId,
                fields = mapOf("profile" to bluetoothProfileName(profile))
            )
        }
        return devices.orEmpty()
    }

    private fun logActiveProfileFailure(
        sessionId: String,
        profile: Int,
        throwable: Throwable
    ) {
        debugLog.appendEvent(
            event = "bt.library.probe.active-profile-failed",
            sessionId = sessionId,
            fields = mapOf(
                "profile" to bluetoothProfileName(profile),
                "errorClass" to throwable::class.java.name,
                "message" to throwable.message.orEmpty()
            ),
            throwable = throwable
        )
    }

    private fun bluetoothProfileName(profile: Int): String =
        when (profile) {
            BluetoothProfile.GATT_SERVER -> "GATT_SERVER"
            BluetoothProfile.GATT -> "GATT"
            BluetoothProfile.A2DP -> "A2DP"
            BluetoothProfile.HEADSET -> "HEADSET"
            else -> profile.toString()
        }

    @SuppressLint("MissingPermission")
    private fun looksLikeWatchDevice(device: BluetoothDevice): Boolean {
        val name = device.name.orEmpty().lowercase()
        val classMajor = device.bluetoothClass?.majorDeviceClass
        return classMajor == BluetoothClass.Device.Major.WEARABLE ||
            name.contains("watch") ||
            name.contains("wear") ||
            name.contains("手表") ||
            name.contains("腕")
    }

    private fun requireBluetoothConnectPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.BLUETOOTH_CONNECT
        ) == PackageManager.PERMISSION_GRANTED
        require(granted) { "缺少 BLUETOOTH_CONNECT 权限" }
    }

    private fun canCancelDiscovery(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.BLUETOOTH_SCAN
        ) == PackageManager.PERMISSION_GRANTED
    }

    @SuppressLint("MissingPermission")
    private fun logAdapterSnapshot(
        sessionId: String,
        adapter: BluetoothAdapter,
        devices: Set<BluetoothDevice>
    ) {
        val deviceSummaries = devices
            .sortedBy { it.name.orEmpty() }
            .joinToString(separator = "|") { device ->
                "${device.name.orEmpty()}@${device.address}#uuids=${device.uuids?.size ?: 0}"
            }
        debugLog.appendEvent(
            event = "bt.adapter.snapshot",
            sessionId = sessionId,
            fields = mapOf(
                "enabled" to adapter.isEnabled,
                "bondedCount" to devices.size,
                "bondedDevices" to deviceSummaries
            )
        )
    }

    @SuppressLint("MissingPermission")
    private fun cancelDiscoveryLogged(adapter: BluetoothAdapter, sessionId: String) {
        if (!canCancelDiscovery()) {
            debugLog.appendEvent(
                event = "bt.discovery.cancel.skipped",
                sessionId = sessionId,
                fields = mapOf("reason" to "missing BLUETOOTH_SCAN permission")
            )
            return
        }
        val startedAt = SystemClock.elapsedRealtime()
        runCatching { adapter.cancelDiscovery() }
            .onSuccess { canceled ->
                debugLog.appendEvent(
                    event = "bt.discovery.cancel.success",
                    sessionId = sessionId,
                    fields = mapOf(
                        "result" to canceled,
                        "elapsedMs" to elapsedSince(startedAt)
                    )
                )
            }
            .onFailure { throwable ->
                Log.w(TAG, "cancelDiscovery skipped: ${throwable.message}")
                debugLog.appendEvent(
                    event = "bt.discovery.cancel.failed",
                    sessionId = sessionId,
                    fields = mapOf(
                        "elapsedMs" to elapsedSince(startedAt),
                        "errorClass" to throwable::class.java.name,
                        "message" to throwable.message.orEmpty()
                    ),
                    throwable = throwable
                )
            }
    }

    @SuppressLint("MissingPermission")
    private fun connectLogged(socket: BluetoothSocket, sessionId: String, device: BluetoothDevice) {
        val startedAt = SystemClock.elapsedRealtime()
        debugLog.appendEvent("bt.socket.connect.start", sessionId, deviceFields(device))
        try {
            socket.connect()
            debugLog.appendEvent(
                event = "bt.socket.connect.success",
                sessionId = sessionId,
                fields = deviceFields(device) + mapOf("elapsedMs" to elapsedSince(startedAt))
            )
        } catch (throwable: Throwable) {
            debugLog.appendEvent(
                event = "bt.socket.connect.failed",
                sessionId = sessionId,
                fields = deviceFields(device) + mapOf(
                    "elapsedMs" to elapsedSince(startedAt),
                    "errorClass" to throwable::class.java.name,
                    "message" to throwable.message.orEmpty()
                ),
                throwable = throwable
            )
            throw throwable
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun connectLibrarySocketWithSdpRecovery(
        device: BluetoothDevice,
        sessionId: String,
        onSocketChanged: (BluetoothSocket?) -> Unit
    ): BluetoothSocket {
        var completedFastFailureRetries = 0
        while (true) {
            val attempt = completedFastFailureRetries + 1
            val createStartedAt = SystemClock.elapsedRealtime()
            val candidate = device.createRfcommSocketToServiceRecord(BluetoothSyncProtocol.SERVICE_UUID)
            onSocketChanged(candidate)
            currentCoroutineContext().ensureActive()
            debugLog.appendEvent(
                event = "bt.socket.create.success",
                sessionId = sessionId,
                fields = deviceFields(device) + mapOf(
                    "attempt" to attempt,
                    "elapsedMs" to elapsedSince(createStartedAt)
                )
            )

            val connectStartedAt = SystemClock.elapsedRealtime()
            val result = runCatching { connectLogged(candidate, sessionId, device) }
            if (result.isSuccess) {
                if (completedFastFailureRetries > 0) {
                    debugLog.appendEvent(
                        event = "bt.library.connect.recovered",
                        sessionId = sessionId,
                        fields = deviceFields(device) + mapOf("attempt" to attempt)
                    )
                }
                return candidate
            }

            currentCoroutineContext().ensureActive()
            val throwable = result.exceptionOrNull() ?: error("蓝牙连接失败但没有异常")
            val elapsedMs = elapsedSince(connectStartedAt)
            val recovery = sdpSyncConnectFailureRecovery(
                elapsedMs = elapsedMs,
                completedFastFailureRetries = completedFastFailureRetries,
                retryableIoFailure = throwable is IOException
            )
            debugLog.appendEvent(
                event = "bt.library.connect.recovery",
                sessionId = sessionId,
                fields = failureFields(throwable) + deviceFields(device) + mapOf(
                    "attempt" to attempt,
                    "elapsedMs" to elapsedMs,
                    "recoveryDelayMs" to recovery.delayMs,
                    "retrySameDevice" to recovery.retrySameCandidate
                ),
                throwable = throwable
            )
            if (!recovery.retrySameCandidate) throw throwable

            closeSocketLogged(candidate, sessionId, "library-connect-failed")
            onSocketChanged(null)
            completedFastFailureRetries += 1
            delay(recovery.delayMs)
        }
    }

    internal var diagnosticBytes:(Long)->Unit={}
    internal var diagnosticRequest:(JSONObject)->Unit={}
    internal var diagnosticResponse:(JSONObject)->Unit={}
    private fun writeFrameLogged(
        socket: BluetoothSocket,
        sessionId: String,
        label: String,
        payload: JSONObject,
        byteTracker: ByteTransferTracker? = null,
        onBytesTransferred: ((Long) -> Unit)? = null
    ) = writeFrameLogged(
        outputStream = socket.outputStream,
        sessionId = sessionId,
        label = label,
        payload = payload,
        byteTracker = byteTracker,
        onBytesTransferred = onBytesTransferred
    )

    private fun writeFrameLogged(
        outputStream: OutputStream,
        sessionId: String,
        label: String,
        payload: JSONObject,
        byteTracker: ByteTransferTracker? = null,
        onBytesTransferred: ((Long) -> Unit)? = null
    ) {
        val startedAt = SystemClock.elapsedRealtime()
        val fields = payloadFields(label, payload)
        var wireBytes=0L
        debugLog.appendEvent("bt.frame.write.start", sessionId, mapOf("label" to label) + fields)
        try {
            diagnosticRequest(payload)
            BluetoothSyncProtocol.writeFrame(outputStream, payload) { bytes ->
                wireBytes+=bytes
                diagnosticBytes(bytes)
                byteTracker?.add(bytes)
                onBytesTransferred?.invoke(bytes)
            }
            debugLog.appendEvent(
                event = "bt.frame.write.success",
                sessionId = sessionId,
                fields = mapOf("label" to label, "elapsedMs" to elapsedSince(startedAt),"wireBytes" to wireBytes) + fields
            )
        } catch (throwable: Throwable) {
            debugLog.appendEvent(
                event = "bt.frame.write.failed",
                sessionId = sessionId,
                fields = mapOf(
                    "label" to label,
                    "elapsedMs" to elapsedSince(startedAt),
                    "errorClass" to throwable::class.java.name,
                    "message" to throwable.message.orEmpty()
                ) + fields,
                throwable = throwable
            )
            throw throwable
        }
    }

    private fun readFrameLogged(
        socket: BluetoothSocket,
        sessionId: String,
        label: String,
        byteTracker: ByteTransferTracker? = null,
        onBytesTransferred: ((Long) -> Unit)? = null
    ): JSONObject = readFrameLogged(
        inputStream = socket.inputStream,
        sessionId = sessionId,
        label = label,
        byteTracker = byteTracker,
        onBytesTransferred = onBytesTransferred
    )

    private fun readFrameLogged(
        inputStream: InputStream,
        sessionId: String,
        label: String,
        byteTracker: ByteTransferTracker? = null,
        onBytesTransferred: ((Long) -> Unit)? = null,
        decode: ((ByteArray) -> JSONObject)? = null
    ): JSONObject {
        val startedAt = SystemClock.elapsedRealtime()
        debugLog.appendEvent("bt.frame.read.start", sessionId, mapOf("label" to label))
        var wireBytes=0L
        return try {
            val onRead: (Long) -> Unit = { bytes ->
                wireBytes+=bytes
                diagnosticBytes(bytes)
                byteTracker?.add(bytes)
                onBytesTransferred?.invoke(bytes)
            }
            val decoded = if (decode == null) BluetoothSyncProtocol.readFrame(inputStream, onRead)
                else BluetoothSyncProtocol.readFrameDecoded(inputStream, onRead, decode)
            decoded.also { payload ->
                diagnosticResponse(payload)
                debugLog.appendEvent(
                    event = "bt.frame.read.success",
                    sessionId = sessionId,
                    fields = mapOf("label" to label, "elapsedMs" to elapsedSince(startedAt),"wireBytes" to wireBytes) +
                        payloadFields(label, payload)
                )
                requireAccountAccepted(payload)
            }
        } catch (throwable: Throwable) {
            debugLog.appendEvent(
                event = "bt.frame.read.failed",
                sessionId = sessionId,
                fields = mapOf(
                    "label" to label,
                    "elapsedMs" to elapsedSince(startedAt),
                    "errorClass" to throwable::class.java.name,
                    "message" to throwable.message.orEmpty()
                ),
                throwable = throwable
            )
            throw throwable
        }
    }

    private fun writeResponseAck(socket: BluetoothSocket, sessionId: String): Throwable? {
        return writeResponseAck(socket, sessionId, success = true, applied = true)
    }

    private fun writeResponseAck(
        socket: BluetoothSocket,
        sessionId: String,
        success: Boolean,
        applied: Boolean,
        phase: String = BluetoothSyncProtocol.ACK_PHASE_APPLIED,
        message: String? = null
    ): Throwable? = writeResponseAck(
        outputStream = socket.outputStream,
        sessionId = sessionId,
        success = success,
        applied = applied,
        phase = phase,
        message = message
    )

    private fun writeResponseAck(
        outputStream: OutputStream,
        sessionId: String,
        success: Boolean,
        applied: Boolean,
        phase: String = BluetoothSyncProtocol.ACK_PHASE_APPLIED,
        message: String? = null
    ): Throwable? {
        val failure = captureResponseAckFailure {
            writeFrameLogged(
                outputStream = outputStream,
                sessionId = sessionId,
                label = "ack",
                payload = JSONObject().apply {
                    put("action", BluetoothSyncProtocol.ACTION_ACK)
                    put("phase", phase)
                    put("success", success)
                    put("applied", applied)
                    message?.takeIf { it.isNotBlank() }?.let { put("message", it) }
                }
            )
        }
        failure?.let { throwable ->
            Log.w(TAG, "response ack skipped: ${throwable.message}")
        }
        return failure
    }

    private fun invalidateSessionTransportAfterCommittedResponse(
        session: PhoneSyncSession,
        sessionId: String,
        action: String,
        throwable: Throwable
    ) {
        debugLog.appendEvent(
            event = "sync.session.ack.failed.response-committed",
            sessionId = sessionId,
            fields = failureFields(throwable) + mapOf(
                "action" to action,
                "deviceAddress" to session.device.address
            ),
            throwable = throwable
        )
        session.transport?.close()
        session.transport = null
    }

    private fun closeSocketLogged(socket: BluetoothSocket, sessionId: String, owner: String) {
        val startedAt = SystemClock.elapsedRealtime()
        runCatching {
            socket.close()
        }.onSuccess {
            debugLog.appendEvent(
                event = "bt.socket.close.success",
                sessionId = sessionId,
                fields = mapOf("owner" to owner, "elapsedMs" to elapsedSince(startedAt))
            )
        }.onFailure { throwable ->
            Log.w(TAG, "socket close ignored after $owner exchange: ${throwable.message}")
            debugLog.appendEvent(
                event = "bt.socket.close.failed",
                sessionId = sessionId,
                fields = mapOf(
                    "owner" to owner,
                    "elapsedMs" to elapsedSince(startedAt),
                    "errorClass" to throwable::class.java.name,
                    "message" to throwable.message.orEmpty()
                ),
                throwable = throwable
            )
        }
    }

    @OptIn(InternalCoroutinesApi::class)
    private suspend fun installSessionCancellationLogger(
        session: PhoneSyncSession,
        sessionId: String,
        action: String
    ) = currentCoroutineContext()[Job]?.invokeOnCompletion(
        onCancelling = true,
        invokeImmediately = true
    ) { cause ->
        if (cause !is CancellationException) return@invokeOnCompletion
        val transport = session.transport ?: return@invokeOnCompletion
        runCatching { transport.close() }
        if (session.transport === transport) session.transport = null
        debugLog.appendEvent(
            event = "sync.session.close.cancelled",
            sessionId = sessionId,
            fields = mapOf(
                "action" to action,
                "owner" to transport.owner,
                "message" to cause.message.orEmpty()
            )
        )
    }

    @OptIn(InternalCoroutinesApi::class)
    private suspend fun installSocketCancellationLogger(
        sessionId: String,
        owner: String,
        socketProvider: () -> BluetoothSocket?
    ) = currentCoroutineContext()[Job]?.invokeOnCompletion(
        onCancelling = true,
        invokeImmediately = true
    ) { cause ->
        if (cause !is CancellationException) return@invokeOnCompletion
        val socket = socketProvider() ?: return@invokeOnCompletion
        val startedAt = SystemClock.elapsedRealtime()
        runCatching {
            socket.close()
        }.onSuccess {
            debugLog.appendEvent(
                event = "bt.socket.close.cancelled",
                sessionId = sessionId,
                fields = mapOf(
                    "owner" to owner,
                    "elapsedMs" to elapsedSince(startedAt),
                    "message" to cause.message.orEmpty()
                )
            )
        }.onFailure { throwable ->
            debugLog.appendEvent(
                event = "bt.socket.close.cancelled.failed",
                sessionId = sessionId,
                fields = mapOf(
                    "owner" to owner,
                    "elapsedMs" to elapsedSince(startedAt),
                    "errorClass" to throwable::class.java.name,
                    "message" to throwable.message.orEmpty()
                ),
                throwable = throwable
            )
        }
    }

    @OptIn(InternalCoroutinesApi::class)
    private suspend fun installIpCancellationLogger(
        ipSession: PhoneIpSyncSession,
        sessionId: String,
        owner: String
    ) = currentCoroutineContext()[Job]?.invokeOnCompletion(
        onCancelling = true,
        invokeImmediately = false
    ) { cause ->
        if (cause !is CancellationException) return@invokeOnCompletion
        runCatching { ipSession.close() }
        debugLog.appendEvent(
            event = "ip.session.close.cancelled",
            sessionId = sessionId,
            fields = mapOf(
                "owner" to owner,
                "watchDeviceId" to ipSession.watchDeviceId,
                "message" to cause.message.orEmpty()
            )
        )
    }

    private fun validateBatchFrame(
        frame: JSONObject,
        label: String,
        expectedPhase: String,
        expectedIndex: Int,
        expectedBatchCount: Int?
    ): Int {
        require(frame.optString("action") == BluetoothSyncProtocol.ACTION_SYNC_LIBRARY) {
            "$label 批次动作异常：${frame.optString("action")}"
        }
        require(frame.optString("phase") == expectedPhase) {
            "$label 批次阶段异常：${frame.optString("phase")}"
        }
        val batchCount = frame.optInt("batchCount", 1)
        require(batchCount in 1..LibrarySyncPayload.MAX_ARTICLE_REQUEST_BATCH_COUNT) {
            "$label 批次数异常：$batchCount"
        }
        expectedBatchCount?.let { expected ->
            require(batchCount == expected) {
                "$label 批次数不一致：$batchCount/$expected"
            }
        }
        if (batchCount > 1 || frame.has("batchIndex") || frame.has("batchCount")) {
            require(frame.has("batchIndex") && frame.has("batchCount")) {
                "$label 批次字段不完整"
            }
            require(frame.optInt("batchIndex") == expectedIndex) {
                "$label 批次序号异常：${frame.optInt("batchIndex")}，期望 $expectedIndex"
            }
        }
        return batchCount
    }

    private fun cachedDeviceAddress(): String? =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_LAST_DEVICE_ADDRESS, null)
            ?.takeIf { it.isNotBlank() }

    private fun probeCandidateOffset(): Int =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_PROBE_CANDIDATE_OFFSET, 0)

    private fun rememberProbeCandidateOffset(offset: Int) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_PROBE_CANDIDATE_OFFSET, offset)
            .apply()
    }

    private fun buildProbeManifestRequest(deviceId: String): JSONObject =
        LibrarySyncPayload.buildManifestRequestFromEntries(
            deviceId = deviceId,
            articleManifest = emptyList(),
            rssSources = emptyList(),
            changeSequence = LibraryChangeSequence(
                fromSeqExclusive = 0L,
                toSeqInclusive = 0L,
                fullSnapshot = true,
                fallbackReason = "probe"
            )
        )

    private fun probeFailureMessage(throwable: Throwable): String =
        when (throwable) {
            is TimeoutCancellationException -> "探测超时"
            else -> throwable.message?.takeIf { it.isNotBlank() }
                ?: throwable::class.java.simpleName
        }

    private fun failureFields(throwable: Throwable): Map<String, Any?> =
        mapOf(
            "errorClass" to throwable::class.java.name,
            "message" to throwable.message.orEmpty()
        )

    private fun isIpTransportFailure(throwable: Throwable): Boolean {
        var current: Throwable? = throwable
        while (current != null) {
            if (current is IOException) return true
            if (current is IllegalStateException) {
                val message = current.message.orEmpty().lowercase()
                if (
                    message.contains("ip 同步连接已关闭") ||
                    message.contains("ip 同步通道已关闭") ||
                    message.contains("pipe closed") ||
                    message.contains("write end dead") ||
                    message.contains("read end dead")
                ) return true
            }
            current = current.cause
        }
        return false
    }

    private fun isSessionTransportFailure(throwable: Throwable): Boolean {
        if (isIpTransportFailure(throwable)) return true
        var current: Throwable? = throwable
        while (current != null) {
            val message = current.message.orEmpty().lowercase()
            if (
                message.contains("connection reset") ||
                message.contains("bluetooth socket failure") ||
                message.contains("socket closed") ||
                message.contains("持久同步连接已关闭")
            ) {
                return true
            }
            current = current.cause
        }
        return false
    }

    @SuppressLint("MissingPermission")
    private fun rememberSuccessfulDevice(device: BluetoothDevice, sessionId: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LAST_DEVICE_ADDRESS, device.address)
            .apply()
        debugLog.appendEvent("bt.device.cache.updated", sessionId, deviceFields(device))
    }

    private class ByteTransferTracker {
        private var totalBytes = 0L
        private var startTime = 0L

        fun start() {
            totalBytes = 0L
            startTime = SystemClock.elapsedRealtime()
        }

        fun add(bytes: Long) {
            totalBytes += bytes
        }

        fun bytesTransferred(): Long = totalBytes

        fun bytesPerSecond(): Long {
            val elapsed = SystemClock.elapsedRealtime() - startTime
            if (elapsed <= 0) return 0L
            return (totalBytes * 1000L) / elapsed
        }
    }

    @SuppressLint("MissingPermission")
    private fun deviceFields(device: BluetoothDevice): Map<String, Any?> {
        return mapOf(
            "deviceName" to device.name.orEmpty(),
            "deviceAddress" to device.address,
            "deviceUuidCount" to (device.uuids?.size ?: 0)
        )
    }

    @SuppressLint("MissingPermission")
    private fun BluetoothDevice.toWatchDevice(
        remoteDeviceId: String = "",
        supportsPersistentSession: Boolean = false
    ): PhoneBluetoothWatchDevice =
        PhoneBluetoothWatchDevice(
            name = name.orEmpty(),
            address = address,
            uuidCount = uuids?.size ?: 0,
            remoteDeviceId = remoteDeviceId,
            supportsPersistentSession = supportsPersistentSession
        )

    private fun payloadFields(prefix: String, payload: JSONObject): Map<String, Any?> {
        return buildMap {
            put("${prefix}Bytes", runCatching { BluetoothSyncProtocol.encodedSize(payload) }.getOrDefault(-1))
            put("${prefix}Action", payload.optString("action").ifBlank { null })
            put("${prefix}Version", if (payload.has("version")) payload.optInt("version") else null)
            put("${prefix}Phase", payload.optString("phase").ifBlank { null })
            put("${prefix}Success", if (payload.has("success")) payload.optBoolean("success") else null)
            put("${prefix}Message", payload.optString("message").ifBlank { null })
            put("${prefix}ArticleManifestCount", payload.optJSONArray("articleManifest")?.length())
            put("${prefix}ArticleCount", payload.optJSONArray("articles")?.length())
            put("${prefix}BodyRequestCount", payload.optJSONArray("bodyRequests")?.length())
            put("${prefix}RssSourceCount", payload.optJSONArray("rssSources")?.length())
            put("${prefix}ItemCount", payload.optJSONArray("items")?.length())
            put("${prefix}Count", if (payload.has("count")) payload.optInt("count") else null)
            put("${prefix}Applied", if (payload.has("applied")) payload.optInt("applied") else null)
            put("${prefix}SourcesApplied", if (payload.has("sourcesApplied")) payload.optInt("sourcesApplied") else null)
            put("${prefix}BatchIndex", if (payload.has("batchIndex")) payload.optInt("batchIndex") else null)
            put("${prefix}BatchCount", if (payload.has("batchCount")) payload.optInt("batchCount") else null)
            put(
                "${prefix}BatchWireBytes",
                if (payload.has(LibrarySyncPayload.FIELD_BATCH_WIRE_BYTES)) {
                    payload.optLong(LibrarySyncPayload.FIELD_BATCH_WIRE_BYTES)
                } else {
                    null
                }
            )
            put(
                "${prefix}BatchTotalWireBytes",
                if (payload.has(LibrarySyncPayload.FIELD_BATCH_TOTAL_WIRE_BYTES)) {
                    payload.optLong(LibrarySyncPayload.FIELD_BATCH_TOTAL_WIRE_BYTES)
                } else {
                    null
                }
            )
            put("${prefix}TotalArticles", if (payload.has("totalArticles")) payload.optInt("totalArticles") else null)
        }
    }

    private fun frameStats(payloads: List<JSONObject>): LibraryFrameStats {
        return payloads.fold(EMPTY_FRAME_STATS) { stats, payload ->
            stats + frameStats(payload)
        }
    }

    private fun frameStats(payload: JSONObject): LibraryFrameStats {
        val bytes = runCatching { BluetoothSyncProtocol.encodedSize(payload) }.getOrDefault(0)
        return LibraryFrameStats(
            frameCount = 1,
            totalBytes = bytes.toLong(),
            totalWireBytes = BluetoothSyncProtocol.wireSize(payload),
            maxFrameBytes = bytes,
            articleCount = payload.optJSONArray("articles")?.length() ?: 0
        )
    }

    private operator fun LibraryFrameStats.plus(other: LibraryFrameStats): LibraryFrameStats {
        return LibraryFrameStats(
            frameCount = frameCount + other.frameCount,
            totalBytes = totalBytes + other.totalBytes,
            totalWireBytes = totalWireBytes + other.totalWireBytes,
            maxFrameBytes = maxOf(maxFrameBytes, other.maxFrameBytes),
            articleCount = articleCount + other.articleCount
        )
    }

    private fun frameStatsFields(prefix: String, stats: LibraryFrameStats): Map<String, Any?> {
        return mapOf(
            "${prefix}FrameCount" to stats.frameCount,
            "${prefix}TotalBytes" to stats.totalBytes,
            "${prefix}TotalWireBytes" to stats.totalWireBytes,
            "${prefix}MaxFrameBytes" to stats.maxFrameBytes,
            "${prefix}ArticleCount" to stats.articleCount
        )
    }

    private fun batchLabel(prefix: String, index: Int, count: Int): String {
        if (count <= 1) return prefix
        return "$prefix[${index + 1}/$count]"
    }

    private fun percentBetween(start: Int, end: Int, completed: Int, total: Int): Int {
        val safeTotal = total.coerceAtLeast(1)
        val ratio = completed.coerceIn(0, safeTotal).toFloat() / safeTotal.toFloat()
        return (start + ((end - start) * ratio)).toInt().coerceIn(0, 100)
    }

    private fun percentBetweenBytes(start: Int, end: Int, completedBytes: Long, totalBytes: Long): Int {
        val safeTotal = totalBytes.coerceAtLeast(1L)
        val ratio = completedBytes.coerceIn(0L, safeTotal).toDouble() / safeTotal.toDouble()
        return (start + ((end - start) * ratio)).toInt().coerceIn(0, 100)
    }

    private fun JSONObject.optPositiveLong(name: String): Long? =
        optLong(name, 0L).takeIf { it > 0L }

    private fun elapsedSince(startedAt: Long): Long =
        SystemClock.elapsedRealtime() - startedAt

    companion object {
        // A delta request can force the watch to rebuild a cold, full inventory.
        // The first byte has a generation deadline; subsequent bytes use the usual idle timeout.
        private const val MANIFEST_PREPARATION_TIMEOUT_MS = 300_000L
        // Large book libraries (~40 books) can take >30s for the watch to process manifest/final body frames.
        internal const val BOOK_MANIFEST_READ_TIMEOUT_MS = 60_000L
        // Watch may need >30s to parse/commit a library article batch or prepare the library response.
        internal const val LIBRARY_BATCH_ACK_READ_TIMEOUT_MS = 120_000L
        internal const val LIBRARY_RESPONSE_READ_TIMEOUT_MS = 300_000L
        internal const val DEFAULT_READ_PROGRESS_TIMEOUT_MS = 30_000L
        private const val PREVIEW_MIN_FRAME_INTERVAL_MS = 32L
        private const val TAG = "WatchRSS_BtSyncClient"
        private const val PHASE_COMPLETE = "complete"
        private const val MAX_DEVICE_PROBE_CANDIDATES = 9
        // A late read failure can cause a second full connect, followed by manifest and IP fallback.
        internal fun probeCapacity(remainingMs: Long, manifestTimeoutMs: Long): Int {
            val worst = 2 * (DIRECT_PROBE_TIMEOUT_MS + SDP_STACK_DRAIN_DELAY_MS) +
                manifestTimeoutMs + IP_UPGRADE_WAIT_MS
            return (remainingMs.coerceAtLeast(0) / worst).coerceAtMost(MAX_DEVICE_PROBE_CANDIDATES.toLong()).toInt()
        }

        private const val DEFAULT_DEVICE_PROBE_TIMEOUT_MS = 2_000L
        private const val ACTIVE_WATCH_PROFILE_QUERY_TIMEOUT_MS = 750L
        // ColorOS reports PAGE_TIMEOUT after roughly 5.2 seconds. Closing the socket before that
        // leaves the global SDP slot busy and makes later watch probes fail without starting.
        private const val DIRECT_PROBE_TIMEOUT_MS = 7_000L
        private const val PROBE_FAILURE_COOLDOWN_MS = 250L
        private const val SDP_BUSY_FAST_FAILURE_THRESHOLD_MS = 1_000L
        private const val SDP_STACK_DRAIN_DELAY_MS = 1_500L
        private const val MAX_FAST_SDP_FAILURE_RETRIES = 1
        // The paired RFCOMM probe has already proved reachability. Keep the initial wait bounded;
        // a route that arrives after it is checked once more by remoteDeviceId before transfer.
        private const val IP_UPGRADE_WAIT_MS = 3_000L
        private const val LATE_IP_UPGRADE_WAIT_MS = 1_000L
        private const val IP_UPGRADE_POLL_INTERVAL_MS = 50L
        private const val FIELD_IP_ENDPOINT_DESCRIPTOR = "ipEndpointDescriptor"
        private const val FIELD_IP_UPGRADE_ACCEPTED = "ipUpgradeAccepted"
        private const val PREFS_NAME = "watchrss_bluetooth_sync"
        private const val KEY_PAIRING_START = "pairing_start_address"
        private const val KEY_LAST_DEVICE_ADDRESS = "last_successful_device_address"
        private const val KEY_PROBE_CANDIDATE_OFFSET = "probe_candidate_offset"
        private val ACTIVE_WATCH_PROFILE_IDS = listOf(
            BluetoothProfile.A2DP,
            BluetoothProfile.HEADSET
        )
        private val EMPTY_FRAME_STATS = LibraryFrameStats(
            frameCount = 0,
            totalBytes = 0L,
            totalWireBytes = 0L,
            maxFrameBytes = 0,
            articleCount = 0
        )

        internal fun sdpProbeFailureRecovery(
            elapsedMs: Long,
            timedOut: Boolean,
            completedFastFailureRetries: Int,
            stageElapsedMs: Long? = null
        ): SdpProbeFailureRecovery {
            // A probe can connect slowly and then see an immediate EOF. Give
            // the peer one chance to rearm, just as after a fast connect failure.
            val fastFailure = !timedOut && (stageElapsedMs ?: elapsedMs) < SDP_BUSY_FAST_FAILURE_THRESHOLD_MS
            return SdpProbeFailureRecovery(
                delayMs = if (timedOut || fastFailure) {
                    SDP_STACK_DRAIN_DELAY_MS
                } else {
                    PROBE_FAILURE_COOLDOWN_MS
                },
                retrySameCandidate = fastFailure &&
                    completedFastFailureRetries < MAX_FAST_SDP_FAILURE_RETRIES
            )
        }

        internal fun sdpSyncConnectFailureRecovery(
            elapsedMs: Long,
            completedFastFailureRetries: Int,
            retryableIoFailure: Boolean
        ): SdpProbeFailureRecovery {
            val recovery = sdpProbeFailureRecovery(
                elapsedMs = elapsedMs,
                timedOut = false,
                completedFastFailureRetries = completedFastFailureRetries
            )
            return recovery.copy(
                delayMs = if (retryableIoFailure && recovery.retrySameCandidate) {
                    recovery.delayMs
                } else {
                    0L
                },
                retrySameCandidate = retryableIoFailure && recovery.retrySameCandidate
            )
        }
    }
}

internal const val LIBRARY_PROBE_TIMEOUT_MS = 90_000L

internal data class SdpProbeFailureRecovery(
    val delayMs: Long,
    val retrySameCandidate: Boolean
)

internal class SingleSessionRecoveryGate {
    private var acquired = false

    fun tryAcquire(): Boolean {
        if (acquired) return false
        acquired = true
        return true
    }
}

internal inline fun captureResponseAckFailure(writeAck: () -> Unit): Throwable? =
    runCatching(writeAck).exceptionOrNull()

internal fun pendingLateIpUpgradeDeviceId(
    ipUpgradeExpected: Boolean,
    remoteDeviceId: String,
    transportOwner: String?
): String? = remoteDeviceId.trim().takeIf {
    ipUpgradeExpected &&
        it.isNotEmpty() &&
        transportOwner == "rfcomm"
}

/** Last successful watch first, then connected watches. The given order breaks ties. */
internal fun <T> orderWatchCandidates(
    candidates: List<T>,
    activeWatchAddresses: Set<String>,
    cachedWatchAddress: String?,
    address: (T) -> String
): List<T> = candidates.sortedBy { candidate ->
    when {
        cachedWatchAddress != null && address(candidate).equals(cachedWatchAddress, ignoreCase = true) -> 0
        address(candidate).uppercase() in activeWatchAddresses -> 1
        else -> 2
    }
}

internal fun shouldRetainProbeSession(
    candidateCount: Int,
    candidateAddress: String,
    activeWatchAddresses: Set<String>,
    cachedWatchAddress: String?
): Boolean = candidateCount == 1 ||
    candidateAddress.uppercase() in activeWatchAddresses ||
    candidateAddress.equals(cachedWatchAddress, ignoreCase = true)

internal fun shouldReleaseProbeSession(reachableCount: Int): Boolean = reachableCount != 1

internal fun shouldStopAfterPrioritizedWatchProbe(
    candidateAddress: String,
    activeWatchAddresses: Set<String>,
    cachedWatchAddress: String?,
    reachable: Boolean,
    morePrioritized: Boolean = false
): Boolean = reachable && !morePrioritized && (
    candidateAddress.uppercase() in activeWatchAddresses ||
        candidateAddress.equals(cachedWatchAddress, ignoreCase = true)
)

internal data class RotatingProbeCandidateWindow<T>(
    val candidates: List<T>,
    val startOffset: Int,
    val nextOffset: Int
)

internal fun <T> rotatingProbeCandidateWindow(
    candidates: List<T>,
    maxCandidates: Int,
    startOffset: Int,
    prioritizedCandidates: List<T> = emptyList()
): RotatingProbeCandidateWindow<T> {
    if (candidates.isEmpty() || maxCandidates <= 0) {
        return RotatingProbeCandidateWindow(emptyList(), startOffset = 0, nextOffset = 0)
    }
    val candidateSet = candidates.toSet()
    val fixedCandidates = prioritizedCandidates
        .filter { it in candidateSet }
        .distinct()
        .take(maxCandidates)
    val fixedSet = fixedCandidates.toSet()
    val rotatingCandidates = candidates.filterNot { it in fixedSet }
    val rotatingCapacity = maxCandidates - fixedCandidates.size
    if (rotatingCapacity <= 0) {
        return RotatingProbeCandidateWindow(fixedCandidates, startOffset = 0, nextOffset = 0)
    }
    if (rotatingCandidates.size <= rotatingCapacity) {
        return RotatingProbeCandidateWindow(
            candidates = fixedCandidates + rotatingCandidates,
            startOffset = 0,
            nextOffset = 0
        )
    }
    val normalizedOffset = Math.floorMod(startOffset, rotatingCandidates.size)
    val selected = List(rotatingCapacity) { index ->
        rotatingCandidates[(normalizedOffset + index) % rotatingCandidates.size]
    }
    return RotatingProbeCandidateWindow(
        candidates = fixedCandidates + selected,
        startOffset = normalizedOffset,
        nextOffset = (normalizedOffset + rotatingCapacity) % rotatingCandidates.size
    )
}

internal fun watchAppVersion(response: JSONObject): String? =
    BluetoothDebugLog.safeAppVersion(response.optJSONObject("libraryPeer")?.optString("appVersion"))
        ?: BluetoothDebugLog.safeAppVersion(response.optString("appVersion"))
        ?: BluetoothDebugLog.safeAppVersion(response.optString("appVersionName"))

internal fun watchAppVersionCode(response: JSONObject): Int? =
    when (val value = response.opt("appVersionCode") ?: response.optJSONObject("watchCapabilities")?.opt("appVersionCode")) {
        is Int -> value.takeIf { it >= 0 }
        is Long -> value.takeIf { it in 0..Int.MAX_VALUE.toLong() }?.toInt()
        else -> null
    }

private fun JSONObject.toWatchCapabilities(): PhoneWatchCapabilities {
    val decoders = optJSONArray("videoDecoders")
    return PhoneWatchCapabilities(
        widthPx = optInt("widthPx").coerceAtLeast(0),
        heightPx = optInt("heightPx").coerceAtLeast(0),
        refreshRateHz = optDouble("refreshRateHz", 0.0).coerceAtLeast(0.0),
        availableBytes = optLong("availableBytes", 0L).coerceAtLeast(0L),
        videoDecoders = buildList {
            for (index in 0 until (decoders?.length() ?: 0)) {
                val decoder = decoders?.optJSONObject(index) ?: continue
                val profiles = decoder.optJSONArray("profiles")
                add(
                    PhoneWatchVideoDecoder(
                        name = decoder.optString("name"),
                        mime = decoder.optString("mime"),
                        hardwareAccelerated = decoder.optBoolean("hardwareAccelerated"),
                        maxWidth = decoder.optInt("maxWidth"),
                        maxHeight = decoder.optInt("maxHeight"),
                        maxFrameRate = decoder.optDouble("maxFrameRate"),
                        profileLevels = buildList {
                            for (profileIndex in 0 until (profiles?.length() ?: 0)) {
                                val profile = profiles?.optJSONObject(profileIndex) ?: continue
                                add(profile.optInt("profile") to profile.optInt("level"))
                            }
                        }
                    )
                )
            }
        }
    )
}

internal fun constrainOptionalBleCapabilities(request: JSONObject, response: JSONObject) {
    if (request.optString("action") != "syncLibrary" || request.optString("phase") != "probe") return
    if (request.opt(NotePartsSync.FEATURE) != true) response.remove(NotePartsSync.FEATURE)
    if (request.opt("supportsLegacyChunkResumeV1") != true) response.remove("supportsLegacyChunkResumeV1")
    if (!request.has("syncOperationId")) response.remove("supportsSyncOperationV1")
}

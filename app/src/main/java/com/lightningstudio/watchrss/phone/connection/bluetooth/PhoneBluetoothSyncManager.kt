package com.lightningstudio.watchrss.phone.connection.bluetooth

import androidx.room.withTransaction
import android.annotation.SuppressLint
import android.content.Context
import com.lightningstudio.watchrss.phone.account.findAccountHttpException
import com.lightningstudio.watchrss.phone.account.requireReady
import com.lightningstudio.watchrss.phone.account.accountHttpErrorCode
import com.lightningstudio.watchrss.phone.account.watchAccountConflictMessage
import com.lightningstudio.watchrss.phone.data.db.PhoneArticleEntity
import com.lightningstudio.watchrss.phone.data.db.PhoneLlmTokenUsageRepository
import com.lightningstudio.watchrss.phone.data.log.BluetoothDebugLog
import com.lightningstudio.watchrss.phone.data.log.BluetoothDebugLog.WatchLogCode
import com.lightningstudio.watchrss.phone.data.log.BluetoothDebugLog.WatchLogStage
import com.lightningstudio.watchrss.phone.data.model.PhoneSavedItemType
import com.lightningstudio.watchrss.phone.data.note.MarkdownMergeResult
import com.lightningstudio.watchrss.phone.data.note.NoteRepository
import com.lightningstudio.watchrss.phone.data.repo.PhoneLibrarySyncWindow
import com.lightningstudio.watchrss.phone.data.repo.PhoneCompanionRepository
import com.lightningstudio.watchrss.phone.data.reader.ReaderPresetRepository
import com.lightningstudio.watchrss.phone.data.reader.ReaderPreset
import com.lightningstudio.watchrss.phone.data.reader.ReaderPresetSnapshot
import com.lightningstudio.watchrss.phone.data.reader.ReaderBackgroundType
import com.lightningstudio.watchrss.phone.data.reader.ReaderTypographyRole
import com.lightningstudio.watchrss.phone.data.reader.WatchBackgroundPreparationException
import com.lightningstudio.watchrss.phone.data.reader.WatchBackgroundTranscoder
import android.os.SystemClock
import com.lightningstudio.watchrss.phone.BuildConfig
import com.lightningstudio.watchrss.phone.account.B2AccountFence
import com.lightningstudio.watchrss.phone.connection.bluetooth.b2.B2CommitWindow
import com.lightningstudio.watchrss.phone.connection.bluetooth.b2.B2Exception
import com.lightningstudio.watchrss.phone.connection.bluetooth.b2.B2Routing
import com.lightningstudio.watchrss.phone.data.note.NoteAssetFiles
import com.lightningstudio.watchrss.phone.data.telemetry.BtSyncProtocol
import com.lightningstudio.watchrss.phone.data.telemetry.BtSyncSession
import com.lightningstudio.watchrss.phone.data.telemetry.BtSyncStage
import com.lightningstudio.watchrss.phone.data.telemetry.BtSyncTelemetry
import com.lightningstudio.watchrss.phone.data.telemetry.BtSyncTrigger
import com.lightningstudio.watchrss.phone.features.FeatureRegistry
import com.lightningstudio.watchrss.phone.features.RegisteredFeature
import com.lightningstudio.watchrss.phone.rollout.B2Cohort
import com.lightningstudio.watchrss.phone.rollout.B2RolloutDecision
import com.lightningstudio.watchrss.phone.rollout.ClientConfig
import com.lightningstudio.watchrss.phone.rollout.ClientConfigRepository
import com.lightningstudio.watchrss.phone.rollout.SESSION_CONFIG_WAIT_MS
import com.lightningstudio.watchrss.phone.rollout.b2Decision
import com.lightningstudio.watchrss.phone.rollout.isB2RolloutEligible
import com.lightningstudio.watchrss.phone.rollout.unavailableB2Rollout
import com.lightningstudio.watchrss.phone.data.telemetry.runBtSync
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.channels.ReceiveChannel
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException

data class PhoneBluetoothSyncResult(
    val deviceName: String,
    val deviceAddress: String = "",
    val importedCount: Int? = null,
    val libraryStats: LibrarySyncStats? = null,
    val noteStats: NoteSyncStats? = null,
    val accountSync: AccountSyncResult? = null,
    val accountSyncWarning: String? = null,
    val readerSyncWarning: String? = null,
    val tokenUsageSyncWarning: String? = null,
    val bookSyncIssues: List<BookSyncIssue> = emptyList(),
    val heldArticleGroups: Int = 0,
    val heldProtectedArticles: Int = 0,
    val heldPendingArticles: Int = 0,
    val heldPendingArticlesOverflow: Boolean = false,
    val heldSources: Int = 0
) {
    val hasArticleHolds: Boolean get() = heldArticleGroups > 0 || heldProtectedArticles > 0 || heldPendingArticles > 0
    val hasLibraryHolds: Boolean get() = hasArticleHolds || heldSources > 0
    val bookSyncWarning:String? get()=BookSyncWarningText.format(bookSyncIssues)
}

private fun heldCount(response: JSONObject, key: String, negotiated: Boolean, limit: Int = 32768): Int {
    val count = response.optJSONObject("stats")?.opt(key) ?: return 0
    require(negotiated && response.optInt("version") == LibrarySyncPayload.PROTOCOL_VERSION &&
        (count is Int || count is Long) && (count as Number).toLong() in 1L..limit.toLong()) {
        if (key == "heldSources") "手表返回的暂缓订阅数无效" else "手表返回的暂缓文章数无效"
    }
    return (count as Number).toInt()
}

internal data class PhoneBluetoothProbeTargets(
    val devices: List<PhoneBluetoothWatchDevice>,
    val sessionLease: PhoneSyncSession? = null,
    val failureCode: String? = null,
    val rollout: B2RolloutDecision? = null,
    val operationCapableAddresses: Set<String> = emptySet()
)

data class NoteSyncStats(
    val sent: Int,
    val received: Int,
    val appliedOnWatch: Int,
    val conflictsOnPhone: Int,
    val appliedOnPhone: Int = 0
)

data class WatchDebugLog(
    val text: String,
    val truncated: Boolean
)

enum class LibrarySyncMode(val protocolValue: String) {
    MERGE(BluetoothSyncProtocol.LIBRARY_MODE_MERGE),
    PHONE_TO_WATCH_REPLACE(BluetoothSyncProtocol.LIBRARY_MODE_PHONE_TO_WATCH_REPLACE),
    WATCH_TO_PHONE_REPLACE(BluetoothSyncProtocol.LIBRARY_MODE_WATCH_TO_PHONE_REPLACE)
}

enum class PhoneBluetoothSyncStage(val displayName: String) {
    CONNECTING("建立连接中"),
    RECONNECTING("连接中断，正在重连"),
    SYNCING_ACCOUNT("账号授权同步中"),
    TRANSFERRING("信息传输中"),
    SYNCING_READER_RESOURCES("阅读器资源同步中"),
    SYNCING_NOTES("备忘录同步中"),
    SYNCING_BOOKS("书籍同步中"),
    VERIFYING("校验中")
}

private fun java.io.InputStream.readNoteAssetChunk(maxBytes: Int): ByteArray {
    val buffer = ByteArray(maxBytes)
    var size = 0
    while (size < maxBytes) {
        val count = read(buffer, size, maxBytes - size)
        if (count < 0) break
        if (count == 0) continue
        size += count
    }
    return if (size == buffer.size) buffer else buffer.copyOf(size)
}

data class PhoneBluetoothSyncProgress(
    val stage: PhoneBluetoothSyncStage,
    val percent: Int,
    val bytesTransferred: Long = 0L,
    val bytesPerSecond: Long = 0L,
    val reconnectAttempt: Int = 0
)

internal data class BleSyncBindingSnapshot(val address:String?,val owner:String?,val session:PhoneSyncSession?,val response:JSONObject) {
    val capabilities:BleSyncCapabilities get()=BleSyncCapabilities.read(response)
}

class PhoneBluetoothSyncManager(
    context: Context,
    private val repository: PhoneCompanionRepository,
    private val noteRepository: NoteRepository,
    private val readerPresetRepository: ReaderPresetRepository,
    private val llmTokenUsageRepository: PhoneLlmTokenUsageRepository,
    private val deviceId: String,
    private val debugLog: BluetoothDebugLog,
    private val buildAccountSyncRequest: suspend (watchDeviceId: String, watchInstallId: String?, watchDisplayName: String?) -> JSONObject =
        { _, _, _ -> error("账号同步未配置") },
    private val canSyncAccount: () -> Boolean = { false },
    private val onLibrarySyncCompleted: suspend () -> Unit = {},
    private val currentPhoneUserId: () -> String? = { null },
    private val onSyncActiveChanged: (Boolean) -> Unit = {},
    private val domainScope:()->String={""},
    private val accountDomainWitness:suspend(String)->String?={null},
    private val prepareAccountDomain:suspend(String,String?)->Unit={_,_->},
    private val acknowledgeAccountDomain:suspend(String,String)->Unit={_,_->},
    private val b2Database: () -> com.lightningstudio.watchrss.phone.data.db.PhoneCompanionDatabase? = { null },
    private val b2AccountScope: () -> String = { "" },
    private val sessionInitScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
) {
    private val syncDiagnostics=com.lightningstudio.watchrss.phone.diagnostics.SyncDiagnostics.open(context.applicationContext)
    internal var b2AccountFence: () -> B2AccountFence? = { null }
    internal var bookRollbackWindow: () -> String? = { null }
    internal var binaryWindowKey: () -> String? = { null }
    internal var captureBinaryWindow: ((String) -> B2CommitWindow?)? = null
    internal var onDeferredBluetoothBody: () -> Unit = {}
    internal var b2RolloutConfig: () -> ClientConfigRepository? = { null }
    internal var btSyncTelemetry: () -> BtSyncTelemetry? = { null }

    // Initialization can block in Android preferences. Its lifetime belongs to the
    // application, so timing out a session can stop awaiting it immediately.
    private val rolloutRepository = sessionInitScope.async(Dispatchers.IO, start = CoroutineStart.LAZY) {
        b2RolloutConfig()
    }

    /** The offer must come from the guarded probe after validation. */
    internal suspend fun decideLibraryRollout(
        binaryMerge: Boolean,
        guardedOffer: JSONObject? = null
    ): B2RolloutDecision = loadLibraryRollout(isB2RolloutEligible(binaryMerge, guardedOffer))

    private suspend fun loadLibraryRollout(eligible: Boolean): B2RolloutDecision {
        var repository: ClientConfigRepository? = null
        withTimeoutOrNull(SESSION_CONFIG_WAIT_MS) {
            val loaded = rolloutRepository.await()
            repository = loaded
            loaded?.awaitSessionConfig(waitForRefresh = eligible)
        }
        val loaded = repository
        return loaded?.b2Decision(loaded.currentSnapshot(), eligible) ?: unavailableB2Rollout(eligible)
    }

    internal suspend fun beginBtSync(trigger: BtSyncTrigger = BtSyncTrigger.MANUAL): BtSyncSession? {
        sessionInitScope.launch(Dispatchers.IO) { rolloutRepository.await()?.refreshIfStale() }
        return BtSyncTelemetry.beginWithBudget(appContext, sessionInitScope, trigger, SESSION_CONFIG_WAIT_MS, btSyncTelemetry)
            ?.also { session ->
                session.failureDiagnostic = { stage, code, version, versionCode ->
                    withContext(NonCancellable + Dispatchers.IO) {
                        debugLog.recordSyncFailure(stage, code, version, versionCode)
                    }
                }
            }
    }
    /** P1 optional local projection copy; null leaves the legacy path byte-for-byte unchanged. */
    internal var recordLegacyProjection:((peer:String,version:Int,cursor:String,payload:JSONObject)->Unit)?=null
    private val appContext = context.applicationContext
    private val assetHashes=NoteAssetHashCache(appContext.getSharedPreferences("watchrss_ble_asset_hashes",android.content.Context.MODE_PRIVATE))
    internal suspend fun loadBleFeatureSnapshot(): BleFeatureSnapshot {
        var config: ClientConfigRepository? = null
        withTimeoutOrNull(SESSION_CONFIG_WAIT_MS) {
            config = rolloutRepository.await()
            config?.awaitSessionConfig(waitForRefresh = false)
        }
        val loaded = config ?: return BleFeatureSnapshot()
        val snapshot = loaded.currentSnapshot().takeUnless { it.stale } ?: ClientConfig()
        fun enabled(feature: RegisteredFeature) = loaded.decideOptionalBle(snapshot, feature).enabled
        return BleFeatureSnapshot(
            noteParts = enabled(FeatureRegistry.bleNoteParts),
            chunkResume = enabled(FeatureRegistry.bleLegacyChunkResume),
            syncOperation = enabled(FeatureRegistry.bleSyncOperation)
        )
    }

    private val client = PhoneBluetoothSyncClient(appContext, debugLog).also {
        it.loadBleFeatureSnapshot = ::loadBleFeatureSnapshot
    }

    // Radio boundary; production discovery and cancellation still run inside the manager IO deadline.
    internal var probeDevices: (suspend (String, Boolean, (Int, Int) -> Unit) -> PhoneBluetoothWatchProbeBatch)? = null
    private val watchBackgroundTranscoder =
        WatchBackgroundTranscoder(context.applicationContext, readerPresetRepository)

    internal fun requirePhoneLogin() {
        if (!canSyncAccount()) throw PhoneLoginRequired()
    }

    /** All independent data actions and all nested frames enter the same connection gate. */
    private suspend fun <T> withAccountDataSession(
        address: String?, supplied: PhoneSyncSession?, allowUnboundClear: Boolean = false, completeSession: Boolean = true,
        block: suspend (PhoneSyncSession) -> T
    ): T = withAccountOperation {
        val enclosing = currentCoroutineContext()[AccountDataSession]?.session
        if (enclosing != null && (supplied == null || supplied === enclosing)) return@withAccountOperation block(enclosing)
        if (!allowUnboundClear) requirePhoneLogin()
        val id = BluetoothDebugLog.newSessionId("accountDataSession")
        suspend fun open(target: PhoneBluetoothWatchDevice?): PhoneSyncSession {
            val selected = target ?: address?.let {
                PhoneBluetoothWatchDevice("手表", it, 0, supportsPersistentSession = true)
            }
            if (selected != null) return (reconnectSession?.invoke(selected, id)
                ?: client.openPersistentSession(selected, deviceId, id))
                ?: error("手表未支持账号资料会话，请升级手表端")
            val targets = probeLibrarySyncTargets()
            if (targets.devices.size != 1) { targets.sessionLease?.close(); error("请选择一块可同步手表") }
            return targets.sessionLease ?: open(targets.devices.single())
        }
        val noteAccount = supplied?.notePartsAccount ?: captureNotePartsAccount()
        val session = supplied ?: open(null)
        session.notePartsAccount = noteAccount
        session.recoveryGate.tryAcquire() // This operation owns every reconnect and its account confirmation.
        val gate = AccountSyncGate(syncAccount = {
            val binding = bindingSnapshot(id, session.device.address, session, allowUnboundClear = allowUnboundClear)
            if (!(allowUnboundClear && binding.response.optJSONObject("account")?.opt("bound") == false)) {
                requirePhoneLogin()
                check(session.isPersistent && !session.legacyFallback) { "手表未支持账号资料会话，请升级手表端" }
                syncAccount(session.device, session, false, binding)
            }
        }, reconnect = {
            val replacement = open(session.device)
            session.replaceWith(replacement)
            session.recoveryGate.tryAcquire()
        }, budget = requireNotNull(currentCoroutineContext()[AccountRepairBudget]))
        val recovery = BluetoothSyncRecovery(reconnectDelay, {
            session.replaceWith(open(session.device)); session.recoveryGate.tryAcquire(); gate.invalidate()
        }) { _, _, _ -> }
        try {
            suspend fun attempt(): T = gate.run { withContext(AccountDataSession(session)) { block(session) } }
            // Clear retains its staged, manual transport retry policy. Only explicit account refusal is repaired.
            val result = if (allowUnboundClear) attempt() else recovery.run { attempt() }
            if (supplied == null && completeSession) session.complete("$id-complete")
            result
        } finally { if (supplied == null) session.close() }
    }

    fun foregroundSyncStarted() {
        debugLog.appendEvent("sync.ui.click",fields=mapOf("elapsedNanos" to SystemClock.elapsedRealtimeNanos()))
        onSyncActiveChanged(true)
    }
    fun foregroundSyncFinished() {
        debugLog.appendEvent("sync.ui.final",fields=mapOf("elapsedNanos" to SystemClock.elapsedRealtimeNanos()))
        onSyncActiveChanged(false)
    }

    // Injectable radio/scheduler boundary; production uses the paired device and cancellable delay.
    internal var reconnectSession: (suspend (PhoneBluetoothWatchDevice, String) -> PhoneSyncSession?)? = null
    internal var openLibrarySession: suspend (
        PhoneBluetoothWatchDevice, String, Boolean, (suspend (PhoneSyncSession, String) -> Boolean)?
    ) -> PhoneSyncSession? = { watch, id, allowIpUpgrade, keepRfcomm ->
        val fixture = reconnectSession
        if (fixture != null) fixture(watch, id)
        else client.openPersistentSession(watch, deviceId, id, allowIpUpgrade, keepRfcomm)
    }
    internal var reconnectDelay: suspend (Long) -> Unit = { delay(it) }

    /** No sync-binding gate here: an unbound watch is precisely the target of this optional action. */
    internal suspend fun requestWatchPairingQr(reusableSession: PhoneSyncSession? = null): WatchQrRequest {
        val sessionId = BluetoothDebugLog.newSessionId("openPairing")
        var selectedAddress = reusableSession?.device?.bluetoothAddress.orEmpty()
        debugLog.appendEvent(
            event = "bt.open_pairing.start",
            sessionId = sessionId,
            fields = mapOf("reusableSession" to (reusableSession != null), "hintAddress" to selectedAddress)
        )
        return OpenPairingRequest(
            selectTargets = {
                withContext(Dispatchers.IO) { client.pairingTargets(sessionId, reusableSession?.device?.bluetoothAddress) }
            },
            exchange = { target, request ->
                selectedAddress = target.address
                withContext(Dispatchers.IO) {
                    val session = reusableSession?.takeIf { it.device.bluetoothAddress.equals(target.address, ignoreCase = true) }
                    (session?.exchange(request, sessionId) ?: client.exchange(request,
                        deviceAddress = target.address, sessionId = sessionId, rememberDeviceOnSuccess = false)).response
                }
            }
        ).send().also { result ->
            if (result == WatchQrRequest.Opened) client.rememberOpenedPairing(selectedAddress)
            val reason = (result as? WatchQrRequest.NotOpened)?.reason?.name
            debugLog.appendEvent(
                event = "bt.open_pairing.result",
                sessionId = sessionId,
                fields = mapOf(
                    "opened" to (result is WatchQrRequest.Opened),
                    "reason" to (reason ?: "OPENED"),
                    "targetAddress" to selectedAddress
                )
            )
        }
    }

    /** Read-only probe on the selected session/route, before sending library data or issuing watch tokens. */
    private suspend fun requireWatchBinding(sessionId: String, deviceAddress: String? = null,
        syncSession: PhoneSyncSession? = null): String? = try {
        checkWatchSyncBinding(currentPhoneUserId) {
            exchange(LibrarySyncPayload.buildProbeRequest(deviceId), sessionId = "$sessionId-binding",
                deviceAddress = deviceAddress, syncSession = syncSession)
        } ?: deviceAddress
    } catch (blocked: WatchSyncBlocked) {
        debugLog.appendEvent(
            event = "sync.binding.blocked",
            sessionId = sessionId,
            fields = mapOf("reason" to blocked.event::class.simpleName.orEmpty(), "deviceAddress" to deviceAddress.orEmpty())
        )
        throw blocked
    }

    private fun captureNotePartsAccount(): NotePartsAccountFence {
        val generation = b2AccountFence()
        val owner = currentPhoneUserId()?.takeIf { it.isNotBlank() }
        return NotePartsAccountFence(owner, generation, currentPhoneUserId, b2AccountFence, canSyncAccount)
    }

    private suspend fun bindingSnapshot(sessionId:String,address:String?,session:PhoneSyncSession?,cached:BleSyncBindingSnapshot?=null, allowUnboundClear:Boolean=false):BleSyncBindingSnapshot {
        val owner=currentPhoneUserId()?.takeIf { it.isNotBlank() }
        if(cached!=null) {
            check(cached.owner==owner && cached.session===session && (address==null || cached.address==address)) { "蓝牙会话或手机账号已变化，请重新同步" }
            if (cached.capabilities.noteParts) session?.notePartsAccount?.check()
            return cached
        }
        if (session != null && session.notePartsAccount == null) session.notePartsAccount = captureNotePartsAccount()
        val probe=session?.takeIf{it.isPersistent}?.bindingProbe
        val result=if(probe!=null)BluetoothSyncExchange(session.device.name,session.device.address,LibrarySyncPayload.buildProbeRequest(deviceId),probe)
            else exchange(client.withSyncObjectsProbe(LibrarySyncPayload.buildProbeRequest(deviceId)),sessionId="$sessionId-binding",deviceAddress=address,syncSession=session)
        if (probe == null) constrainOptionalBleCapabilities(result.request, result.response)
        currentCoroutineContext()[BtSyncSession]?.observePeer(result.response)
        requireSuccess(result.response)
        B2Routing.checkDiscovery(result.response)
        if (result.response.optBoolean(NotePartsSync.FEATURE)) session?.notePartsAccount?.check()
        check(currentPhoneUserId()?.takeIf { it.isNotBlank() }==owner) { "手机账号已变化，请重新同步" }
        if(owner!=null && !(allowUnboundClear && result.response.optJSONObject("account")?.opt("bound")==false)) {
            try {
                requireWatchSyncBinding(result.response,owner)
            } catch (blocked: WatchSyncBlocked) {
                debugLog.appendEvent(
                    event = "sync.binding.blocked",
                    sessionId = sessionId,
                    fields = mapOf(
                        "reason" to blocked.event::class.simpleName.orEmpty(),
                        "deviceAddress" to result.deviceAddress.ifBlank { address.orEmpty() },
                        "watchBound" to (result.response.optJSONObject("account")?.opt("bound") ?: "absent")
                    )
                )
                throw blocked
            }
        }
        return BleSyncBindingSnapshot(result.deviceAddress.ifBlank { address.orEmpty() },owner,session,result.response)
    }

    private fun knownLegacyLibraryPeer(probe: JSONObject): Boolean {
        if (probe.optBoolean("supportsAccountDataSpaces")) return true
        val peer = probe.optJSONObject("libraryPeer") ?: return false
        val version = peer.optString("appVersion").substringBefore('-')
        return peer.optString("implementation") == "podjs" && version in setOf("2.0.0", "2.0.1")
    }

    internal suspend fun guardedLibraryProbe(binding: BleSyncBindingSnapshot, sessionId: String): JSONObject? {
        val session = binding.session ?: return null
        val transport = session.transport ?: return null
        val peer = session.device.remoteDeviceId
        if (!session.isPersistent || session.legacyFallback || transport.owner.startsWith("ip:")) return null
        if (peer.isBlank() || binding.response.opt("deviceId") != peer) throw B2Exception("CAPABILITY_MISMATCH")
        val discovered = B2Routing.classify(binding.response, B2Routing.Ready(true, true, true))
        if (discovered == B2Routing.Peer.COMPOSE_V14) return null
        val request = B2Routing.guardedProbe(LibrarySyncPayload.buildProbeRequest(deviceId))
        return withTimeout(QUICK_EXCHANGE_TIMEOUT_MS) {
            withContext(Dispatchers.IO) {
                session.exchangeApplied(request, "$sessionId-guarded-probe") { reply ->
                    val implementation = B2Routing.classify(reply, B2Routing.Ready(true, true, true), guardedOffered = true)
                    if (implementation == B2Routing.Peer.COMPOSE_V14 || reply.opt("deviceId") != peer ||
                        session.transport !== transport) throw B2Exception("CAPABILITY_MISMATCH")
                    val owner = binding.owner ?: throw B2Exception("ACCOUNT_REQUIRED")
                    if (currentPhoneUserId() != owner) throw B2Exception("AUTH_REVOKED")
                    requireWatchSyncBinding(reply, owner)
                }.response
            }
        }
    }

    private suspend fun guardedOfferForSession(binding: BleSyncBindingSnapshot, sessionId: String): JSONObject? {
        val transport = binding.session?.transport ?: return null
        return transport.guardedLibraryProbeResponse ?: guardedLibraryProbe(binding, sessionId)?.also {
            transport.guardedLibraryProbeResponse = it
        }
    }

    private suspend fun keepGuardedRfcomm(session: PhoneSyncSession, sessionId: String): Boolean {
        val binding = bindingSnapshot(sessionId, session.device.address, session)
        if (knownLegacyLibraryPeer(binding.response)) return false
        val offer = guardedOfferForSession(binding, sessionId) ?: return false
        return !B2KindRoute.select(offer, includeNoteAssets = true, libraryReady = repository.binaryArticleStorageReady(),
            booksReady = repository.books?.binaryReady() == true, guarded = true).isEmpty
    }

    internal suspend fun discoverLibrarySyncTargets(
        mode: LibrarySyncMode,
        budget: BluetoothOperationBudget,
        onSearch: (Int) -> Unit,
        onProbe: (Int, Int) -> Unit
    ) = discoverLibraryWithRetry(budget, reconnectDelay) { attempt ->
        onSearch(attempt)
        probeLibrarySyncTargets(onProbe, libraryMode = mode)
    }

    internal suspend fun probeLibrarySyncTargets(
        onProbe: (completed: Int, total: Int) -> Unit = { _, _ -> },
        allowIpUpgrade: Boolean = true,
        libraryMode: LibrarySyncMode? = null
    ): PhoneBluetoothProbeTargets {
        val sessionId = BluetoothDebugLog.newSessionId("syncLibraryProbe")
        debugLog.appendEvent(
            event = "sync.library.probe.start",
            sessionId = sessionId,
            fields = mapOf("protocol" to LibrarySyncPayload.PROTOCOL_VERSION)
        )
        val owner = currentCoroutineContext()[Job]
        val noteAccount = captureNotePartsAccount()
        return runCatching {
            val rollout = libraryMode?.let {
                requirePhoneLogin()
                loadLibraryRollout(binaryLibraryAvailable(it))
            }
            if (rollout != null) currentCoroutineContext()[BtSyncSession]?.decision = rollout
            val keepRfcomm = if (rollout?.enabled == true && BuildConfig.SYNC_V2) ::keepGuardedRfcomm else null
            withTimeout(LIBRARY_PROBE_TIMEOUT_MS) {
                withContext(Dispatchers.IO + LibraryB2ProbeOffer(rollout?.enabled == true)) {
                    val batch = probeDevices?.invoke(sessionId, allowIpUpgrade, onProbe)
                        ?: client.probeLibrarySyncDevices(deviceId, sessionId, allowIpUpgrade = allowIpUpgrade,
                            keepRfcomm = keepRfcomm, onProbe = { done, total, _ -> onProbe(done, total) })
                    batch.also {
                        batch.sessionLease?.notePartsAccount = noteAccount
                        batch.sessionLease?.bindCancellation(owner)
                        currentCoroutineContext().ensureActive()
                    }
                }
            }.let { batch ->
                PhoneBluetoothProbeTargets(
                    devices = batch.results.filter { it.reachable }.map { it.device },
                    sessionLease = batch.sessionLease,
                    failureCode = batch.results.firstOrNull { !it.reachable }?.failureCode,
                    rollout = rollout,
                    operationCapableAddresses = batch.results.filter { it.reachable && it.supportsSyncOperation }
                        .mapTo(mutableSetOf()) { it.device.address }
                )
            }.also { targets ->
                    debugLog.appendEvent(
                        event = "sync.library.probe.complete",
                        sessionId = sessionId,
                        fields = mapOf(
                            "reachable" to targets.devices.size,
                            "reusableSession" to (targets.sessionLease != null)
                        )
                    )
                }
        }.onFailure { throwable ->
            debugLog.appendEvent(
                event = "sync.library.probe.failed",
                sessionId = sessionId,
                fields = failureFields(throwable),
                throwable = throwable
            )
        }.getOrElse { throwable ->
            if (throwable is TimeoutCancellationException) {
                throw IllegalStateException(
                    "探测手表超时，请确认手表端应用已打开并保持亮屏后重试",
                    throwable
                )
            }
            throw throwable
        }
    }

    /** Returns the newest part of the watch log. This is deliberately optional for sharing. */
    suspend fun collectWatchDebugLog(): WatchDebugLog = withContext(Dispatchers.IO) {
        val sessionId = BluetoothDebugLog.newSessionId("pullWatchLog")
        var stage = WatchLogStage.PROBE
        var code = WatchLogCode.PROBE_FAILED
        var watchVersion: String? = null
        var watchVersionCode: Int? = null
        var lease: PhoneSyncSession? = null
        try {
            val targets = probeLibrarySyncTargets()
            lease = targets.sessionLease
            val device = targets.devices.singleOrNull() ?: if (targets.devices.isEmpty()) {
                code = WatchLogCode.NO_WATCH
                error("未连接到可用手表")
            } else {
                code = WatchLogCode.MULTIPLE_WATCHES
                error("发现多块手表，请先通过同步选择目标手表")
            }
            watchVersion = device.appVersion ?: lease?.bindingProbe?.let(::watchAppVersion)
            watchVersionCode = device.appVersionCode ?: lease?.bindingProbe?.let(::watchAppVersionCode)
            stage = WatchLogStage.PULL
            code = WatchLogCode.TRANSPORT_FAILED
            val request = JSONObject().apply {
                put("version", LibrarySyncPayload.PROTOCOL_VERSION)
                put("action", BluetoothSyncProtocol.ACTION_PULL_DEBUG_LOG)
                put("maxChars", 700_000)
            }
            val exchange = lease?.exchange(request, sessionId)
                ?: client.exchange(
                    request = request,
                    deviceAddress = device.address,
                    deviceNameHint = device.name,
                    sessionId = sessionId
                )
            val response = exchange.response
            watchVersion = watchAppVersion(response) ?: watchVersion
            watchVersionCode = watchAppVersionCode(response) ?: watchVersionCode
            code = WatchLogCode.PEER_REJECTED
            if (watchDebugLogForegroundRestricted(response)) {
                code = WatchLogCode.FOREGROUND_RESTRICTED
                throw WatchDebugLogForegroundRestricted()
            }
            requireSuccess(response)
            stage = WatchLogStage.NONE
            code = WatchLogCode.NONE
            WatchDebugLog(
                text = response.optString("log"),
                truncated = response.optBoolean("truncated")
            )
        } catch (cancelled: CancellationException) {
            code = WatchLogCode.CANCELLED
            throw cancelled
        } finally {
            debugLog.recordWatchLogCollection(stage, code, watchVersion, watchVersionCode)
            lease?.runCatching { complete("$sessionId-complete") }
            lease?.close()
        }
    }

    suspend fun sendRemoteInput(url: String, deviceAddress: String? = null): PhoneBluetoothSyncResult {
        val sessionId = BluetoothDebugLog.newSessionId("remoteInput")
        debugLog.appendEvent(
            event = "sync.remoteInput.start",
            sessionId = sessionId,
            fields = mapOf("urlBytes" to url.toByteArray(Charsets.UTF_8).size)
        )
        return runCatching {
            requirePhoneLogin()
            val targetAddress: String? = deviceAddress
            val exchange = exchange(
                JSONObject().apply {
                    put("version", 1)
                    put("action", BluetoothSyncProtocol.ACTION_REMOTE_INPUT)
                    put("nonce", System.currentTimeMillis().toString())
                    put("url", url)
                },
                sessionId = sessionId,
                deviceAddress = targetAddress
            )
            requireSuccess(exchange.response)
            debugLog.appendEvent(
                event = "sync.remoteInput.complete",
                sessionId = sessionId,
                fields = mapOf("device" to exchange.deviceName)
            )
            PhoneBluetoothSyncResult(deviceName = exchange.deviceName)
        }.onFailure { throwable ->
            debugLog.appendEvent(
                event = "sync.remoteInput.failed",
                sessionId = sessionId,
                fields = failureFields(throwable),
                throwable = throwable
            )
        }.getOrThrow()
    }

    /** Read-only state check on the same connection which will receive the account. */
    private suspend fun prepareAccountGrant(
        watchDeviceId: String, probe: JSONObject, persistent: Boolean,
        send: suspend (JSONObject) -> JSONObject
    ) {
        val domains = repository.bleDomains
        val witness = if (domains != null && probe.optJSONObject("account")?.opt("bound") == true &&
            DomainFastPath.enabled(BleSyncCapabilities.read(probe), persistent, false, LibrarySyncMode.MERGE)) {
            val window = DomainFastPath(deviceId, watchDeviceId, emptyMap(), emptyMap(), domains.projectionVersions())
            window.acceptSummary(send(window.summaryRequest()))
            window.accountGrantWitness(window.remoteAccountRoot)
        } else null
        // Missing proof also invalidates the cached grant. An old watch must never
        // receive credentials it may have independently rotated/revoked.
        prepareAccountDomain(watchDeviceId, witness)
    }

    internal suspend fun syncAccount(
        device: PhoneBluetoothWatchDevice,
        reusableSession: PhoneSyncSession? = null,
        finishSession: Boolean = true,
        binding: BleSyncBindingSnapshot? = null
    ): PhoneBluetoothSyncResult {
        val sessionId = BluetoothDebugLog.newSessionId("syncAccount")
        var syncSession = reusableSession ?: client.openPersistentSession(
            device,
            deviceId,
            "$sessionId-open"
        )
        if (finishSession && syncSession != null) {
            syncSession = client.promoteLateIpSession(
                session = syncSession,
                sessionId = "$sessionId-ip-upgrade"
            )
        }
        val effectiveDevice = syncSession?.device ?: device
        val watchDeviceId = effectiveDevice.remoteDeviceId.ifBlank { effectiveDevice.address }
        debugLog.appendEvent(
            event = "sync.account.start",
            sessionId = sessionId,
            fields = mapOf(
                "targetAddress" to effectiveDevice.address,
                "watchDeviceId" to watchDeviceId
            )
        )
        val result = runCatching {
            val activeBinding = bindingSnapshot(sessionId,effectiveDevice.address,syncSession,binding)
            prepareAccountGrant(watchDeviceId, activeBinding.response, syncSession?.isPersistent == true) { request ->
                exchange(request, deviceAddress = effectiveDevice.address,
                    sessionId = "$sessionId-account-state", syncSession = syncSession).response
            }
            val request = try {
                buildAccountSyncRequest(watchDeviceId, null, effectiveDevice.name.ifBlank { "手表" })
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Throwable) {
                if (isTerminalAccountSyncFailure(failure)) throw failure
                if (failure is java.io.IOException && failure.findAccountHttpException() == null) {
                    com.lightningstudio.watchrss.phone.account.accountSyncFailureResult(failure).requireReady()
                }
                throw PhoneAccountSyncFailed(failure)
            }
            val exchange = exchange(
                request = request,
                deviceAddress = effectiveDevice.address,
                sessionId = sessionId,
                syncSession = syncSession
            )
            requireSuccess(exchange.response)
            val accountSync = AccountSyncPayload.parseResponse(exchange.response)
            debugLog.appendEvent(
                event = "sync.account.complete",
                sessionId = sessionId,
                fields = mapOf(
                    "device" to exchange.deviceName,
                    "boundUserId" to accountSync.boundUserId,
                    "watchDeviceId" to accountSync.watchDeviceId,
                    "telemetryBacklog" to accountSync.telemetryBacklog
                )
            )
            PhoneBluetoothSyncResult(
                deviceName = exchange.deviceName,
                accountSync = accountSync
            )
        }.onFailure { throwable ->
            debugLog.appendEvent(
                event = "sync.account.failed",
                sessionId = sessionId,
                fields = failureFields(throwable),
                throwable = throwable
            )
        }
        if (finishSession && syncSession != null) {
            if (result.isSuccess) {
                runCatching { syncSession.complete("$sessionId-complete") }
            } else {
                runCatching { syncSession.abort("$sessionId-abort") }
            }
            syncSession.close()
        }
        return result.getOrThrow()
    }

    internal suspend fun confirmBinaryAccount(binding: BleSyncBindingSnapshot): AccountSyncResult? {
        val session = requireNotNull(binding.session)
        return syncAccount(session.device, session, false, binding).accountSync
    }

    internal suspend fun syncAll(
        device: PhoneBluetoothWatchDevice,
        forceFull: Boolean = false,
        mode: LibrarySyncMode = LibrarySyncMode.MERGE,
        reusableSession: PhoneSyncSession? = null,
        sessionRollout: B2RolloutDecision? = null,
        includeNoteAssets: Boolean = true,
        onProgress: (PhoneBluetoothSyncProgress) -> Unit = {},
        resolveDeleteConflicts: suspend (List<PhoneSyncDeleteConflict>) -> Map<String, PhoneSyncConflictResolution> = {
            emptyMap()
        }
    ): PhoneBluetoothSyncResult {
        val telemetry = currentCoroutineContext()[BtSyncSession] ?: beginBtSync()
        return telemetry.runBtSync {
            withAccountOperation {
                withContext(LibraryManifestRetry()) {
                    syncAllData(device, forceFull, mode, reusableSession, sessionRollout, includeNoteAssets, onProgress, resolveDeleteConflicts)
                }
            }
        }
    }

    private suspend fun syncAllData(
        device: PhoneBluetoothWatchDevice,
        forceFull: Boolean = false,
        mode: LibrarySyncMode = LibrarySyncMode.MERGE,
        reusableSession: PhoneSyncSession? = null,
        sessionRollout: B2RolloutDecision? = null,
        includeNoteAssets: Boolean = true,
        onProgress: (PhoneBluetoothSyncProgress) -> Unit = {},
        resolveDeleteConflicts: suspend (List<PhoneSyncDeleteConflict>) -> Map<String, PhoneSyncConflictResolution> = {
            emptyMap()
        }
    ): PhoneBluetoothSyncResult {
        val telemetry = currentCoroutineContext()[BtSyncSession]
        val trace=syncDiagnostics.begin()
        val diagnosticClients=mutableSetOf<PhoneBluetoothSyncClient>()
        fun observeDiagnostics(session:PhoneSyncSession?) {
            val observed=session?.client?:client
            diagnosticClients+=observed
            observed.diagnosticBytes={trace.bytes(it);telemetry?.bytes(it)}
            var diagnosticRequest=JSONObject();val diagnosticTitles=linkedMapOf<String,String>()
            observed.diagnosticRequest={request->diagnosticRequest=request
                telemetry?.legacyRequest(request)
                if(request.optString("action")=="syncBooks"){val rows=request.optJSONArray("books");if(rows!=null)for(i in 0 until minOf(rows.length(),256)){val row=rows.optJSONObject(i)?:continue;val id=com.lightningstudio.watchrss.phone.diagnostics.DiagnosticFields.id(row.optString("bookId"))?:continue;val title=com.lightningstudio.watchrss.phone.diagnostics.DiagnosticFields.rejectionTitle(row.optString("title"))?:continue;if(id in diagnosticTitles||diagnosticTitles.size<256)diagnosticTitles[id]=title}}
            }
            observed.diagnosticResponse={response->com.lightningstudio.watchrss.phone.diagnostics.DiagnosticFields.recordResponse(trace,diagnosticRequest,response){diagnosticTitles[it]};diagnosticRequest=JSONObject()}
            trace.channel(session?.transport?.owner?.startsWith("ip:")==true)
        }
        observeDiagnostics(null);observeDiagnostics(reusableSession)
        var diagnosticSuccess=false
        onSyncActiveChanged(true)
        var syncSession = reusableSession
        try {
        val sessionId = BluetoothDebugLog.newSessionId("syncAll")
        var effectiveDevice = device
        trace.channel(reusableSession?.transport?.owner?.startsWith("ip:")==true)
        var diagnosticConnections=if(reusableSession!=null)1 else 0
        var opened = reusableSession != null
        lateinit var accountGate: AccountSyncGate
        var sharedBinding: BleSyncBindingSnapshot? = null
        var libraryDeclarations: JSONObject? = null
        var fastPath:DomainFastPath?=null
        var rootWindow:com.lightningstudio.watchrss.phone.data.ble.BleDomainStore.RootWindow?=null
        var fastPeer:String?=null
        var fastScope:String?=null
        val owner = currentPhoneUserId()
        val bookAccount = b2AccountFence()
        val noteAccount = reusableSession?.notePartsAccount ?: captureNotePartsAccount()
        val completedDomains=linkedSetOf<String>()
        suspend fun localRoots(peer:String):Map<String,String> = withContext(Dispatchers.IO) {
            check(currentPhoneUserId()==owner){"手机账号已变化，请重新同步"}
            val start=SystemClock.elapsedRealtimeNanos()
            // Only persisted version counters + resource witnesses here. R44 registration/R46
            // projection are prepared inside a non-skipped original domain, never by summary.
            val store=repository.bleDomains
            val roots=if(store==null)emptyMap()else {
                val window=rootWindow?:store.beginRootWindow(accountDomainWitness(peer)).also {rootWindow=it}
                val current=window.current(accountDomainWitness(peer))
                if(repository.libraryFastPathAllowed(peer))current else current-"library"
            }
            check(currentPhoneUserId()==owner){"手机账号已变化，请重新同步"}
            debugLog.appendEvent("sync.domains.local",sessionId,mapOf("prepareMs" to (SystemClock.elapsedRealtimeNanos()-start)/1_000_000,"rootCount" to roots.size))
            roots
        }
        fun skipped(domain:String)=fastPath?.skipped?.contains(domain)==true
        var bluetoothOnlyRecovery=false
        var booksApplied = 0
        var bookSyncIssues:List<BookSyncIssue> = emptyList()
        // Fix the cohort before any transport decision. A guarded offer can
        // only be verified after connecting and never changes the rollout snapshot.
        telemetry?.stage = BtSyncStage.ACCOUNT
        requirePhoneLogin()
        val binaryMerge = mode == LibrarySyncMode.MERGE && (sessionRollout?.enabled == true || b2BuildEligible())
        val guardedBinary = binaryMerge && BuildConfig.SYNC_V2
        val guardedScope = if (guardedBinary) currentBinaryScope() else null
        val binaryAssetsReady = binaryMerge && b2Database() != null &&
            (!guardedBinary || guardedScope != null && b2AccountScope().isNotBlank())
        val rollout = sessionRollout ?: loadLibraryRollout(binaryAssetsReady &&
            reusableSession?.bindingProbe?.let(::knownLegacyLibraryPeer) != true)
        telemetry?.decision = rollout
        // Keep the sampled cohort for an existing IP lease, whose transport stays on v1.
        val leasedIp = reusableSession?.transport?.owner?.startsWith("ip:") == true
        val binaryAllowed = rollout.enabled && binaryAssetsReady && !(guardedBinary && leasedIp)
        val guardedTransport = guardedBinary && binaryAllowed
        val binaryLibraryReady = binaryAllowed && repository.binaryArticleStorageReady()
        val binaryBooksReady = binaryAllowed && repository.books?.binaryReady() == true
        var binaryProbe: JSONObject? = null
        var binaryRouteChosen = false
        var binaryRoute = B2KindRoute.legacy
        val operationBudget = currentCoroutineContext()[BluetoothOperationBudget]?.takeIf { budget ->
            budget.negotiated = reusableSession?.supportsOperationHandoff == true || device.address in budget.verifiedAddresses
            budget.negotiated
        }
        val onSearch: (Int) -> Unit = {
            onProgress(PhoneBluetoothSyncProgress(PhoneBluetoothSyncStage.RECONNECTING, 0, reconnectAttempt = it))
        }
        val binaryRecovery = if (binaryAllowed) LibraryTransferRecovery(SystemClock::elapsedRealtime, reconnectDelay, onSearch, operationBudget) else null
        var locallyApplied = false
        val expectedPeerId = reusableSession?.device?.remoteDeviceId.orEmpty().ifBlank { device.remoteDeviceId }
        val targetDevice = (reusableSession?.device ?: device).copy(remoteDeviceId = expectedPeerId)
        // WRB3 acknowledges an evictable cache, so install books through B2 or the legacy package.
        fun selectBinary(probe: JSONObject) = B2KindRoute.select(probe, includeNoteAssets = binaryAllowed && includeNoteAssets,
            libraryReady = binaryLibraryReady, booksReady = binaryBooksReady, guarded = guardedBinary)
        suspend fun connect() {
            telemetry?.stage = BtSyncStage.CONNECT
            syncSession?.close()
            syncSession = null
            check(currentPhoneUserId() == owner) { "手机账号已变化，请重新同步" }
            val replacement = openLibrarySession(targetDevice, "$sessionId-open",
                !bluetoothOnlyRecovery && !(guardedTransport && !binaryRoute.isEmpty),
                if (guardedTransport && (!binaryRouteChosen || !binaryRoute.isEmpty)) ::keepGuardedRfcomm else null)
                ?: throw IOException("未找到可重新连接的原手表")
            if (expectedPeerId.isNotBlank() && replacement.device.remoteDeviceId != expectedPeerId) {
                replacement.close()
                throw IllegalStateException("手表身份已变化，请重新选择")
            }
            replacement.notePartsAccount = noteAccount
            syncSession = replacement
            if (diagnosticConnections++ > 0) trace.reconnect()
            // All recovery for this operation uses the visible, bounded manager budget.
            replacement.recoveryGate.tryAcquire()
            observeDiagnostics(replacement)
            effectiveDevice = replacement.device
            accountGate.invalidate()
            sharedBinding = null
            binaryProbe = null
            libraryDeclarations = null
            fastPath=null;rootWindow=null;fastPeer=null;fastScope=null;completedDomains.clear()
            opened = true
        }
        suspend fun binding(): BleSyncBindingSnapshot {
            check(currentPhoneUserId()==owner){"手机账号已变化，请重新同步"}
            return sharedBinding ?: bindingSnapshot(sessionId, effectiveDevice.address, syncSession).also { active ->
                binaryProbe = when {
                    !binaryAllowed || knownLegacyLibraryPeer(active.response) -> null
                    !guardedBinary -> active.response
                    !binaryRouteChosen || !binaryRoute.isEmpty -> guardedOfferForSession(active, sessionId)
                    else -> null
                }
                if (!binaryRoute.isEmpty &&
                    binaryProbe?.let { selectBinary(it).contains(binaryRoute) } != true) {
                    throw B2Exception("CAPABILITY_MISMATCH")
                }
                active.session?.transport?.guardedLibrarySelected =
                    guardedBinary && binaryProbe?.let { !selectBinary(it).isEmpty } == true
                sharedBinding = active
            }
        }
        val manifestRetry = currentCoroutineContext()[LibraryManifestRetry]
        val recovery = LibrarySyncRecovery(
            now = SystemClock::elapsedRealtime,
            pause = reconnectDelay,
            reconnect = { confirmAccount ->
                connect()
                if (confirmAccount) accountGate.ensure()
            },
            onInterrupted = { failure ->
                telemetry?.disconnected()
                if (syncSession?.transport?.owner?.startsWith("ip:") == true) bluetoothOnlyRecovery = true
                syncSession?.close()
                debugLog.appendEvent("library.connection.interrupted", sessionId, fields = failureFields(failure) +
                    mapOf("monotonicMillis" to SystemClock.elapsedRealtime()), throwable = failure)
            },
            onSearch = { attempt ->
                debugLog.appendEvent("library.reconnect.search", sessionId, fields = mapOf("attempt" to attempt))
                if (opened || attempt > 1) {
                    onProgress(PhoneBluetoothSyncProgress(PhoneBluetoothSyncStage.RECONNECTING, 0, reconnectAttempt = attempt))
                }
            },
            onSearchFailed = { attempt ->
                debugLog.appendEvent("library.reconnect.search.failed", sessionId, fields = mapOf("consecutiveFailures" to attempt))
            },
            onReady = { debugLog.appendEvent("library.reconnect.ready", sessionId) },
            onProgressConfirmed = { manifestRetry?.confirmedProgress() },
            budget = operationBudget
        )
        var checkpointLocalArticle: suspend (String) -> PhoneArticleEntity? = { null }
        val articleCheckpoint = PhoneArticleReceiveCheckpoint(
            File(appContext.cacheDir, "library-receive/$sessionId"),
            owner.orEmpty(), effectiveDevice.remoteDeviceId.ifBlank { effectiveDevice.address },
            localArticle = { checkpointLocalArticle(it) },
            confirmed = recovery::confirmedProgress
        )
        fun recordApplied(count: Int) {
            if (count > 0) {
                locallyApplied = true
                recovery.confirmedProgress()
            }
        }
        var accountSync: AccountSyncResult? = null
        var tokenUsageSyncWarning: String? = null
        var readerSyncWarning: String? = null
        suspend fun warningOrThrow(failure: Throwable, fallback: String): String {
            if (failure is CancellationException || failure is WatchSyncBlocked || isTerminalAccountSyncFailure(failure) || isRetryableBluetoothDisconnect(failure)) throw failure
            // Explicit peer rejection is a terminal error, not a successful sync with a warning.
            if (failure is IllegalArgumentException) throw failure
            return failure.message ?: fallback
        }
        accountGate = AccountSyncGate(syncAccount = {
            telemetry?.stage = BtSyncStage.ACCOUNT
            requirePhoneLogin()
            check(syncSession?.isPersistent == true && syncSession?.legacyFallback == false) { "手表未支持账号资料会话，请升级手表端" }
            reportProgress(onProgress, PhoneBluetoothSyncStage.SYNCING_ACCOUNT, 0)
            accountSync = syncAccount(effectiveDevice, syncSession, false, binding()).accountSync
            completedDomains.add("account")
        }, reconnect = ::connect, budget = requireNotNull(currentCoroutineContext()[AccountRepairBudget]))
        suspend fun <T> accountRecovery(block: suspend () -> T): T = recovery.run {
            accountGate.run { withContext(AccountDataSession(requireNotNull(syncSession) { "手表未支持账号资料会话，请升级手表端" })) { block() } }
        }
        suspend fun syncLibraryTransport(): PhoneBluetoothSyncResult = try {
            if (!opened) recovery.search(confirmAccount = false)
            val initialBinding = recovery.run {
                telemetry?.stage = BtSyncStage.READY
                val initial = syncSession
                // A previously negotiated guarded route stays on its RFCOMM transport.
                // Otherwise let the late IP upgrade finish before sending any extra probe on RFCOMM.
                val keepGuardedRfcomm = guardedTransport &&
                    initial?.transport?.guardedLibraryProbeResponse?.let { !selectBinary(it).isEmpty } == true
                if (!keepGuardedRfcomm) {
                    syncSession = initial?.let { client.promoteLateIpSession(it, "$sessionId-ip-upgrade") }
                    syncSession?.notePartsAccount = noteAccount
                    if (syncSession !== initial) {
                        sharedBinding = null
                        binaryProbe = null
                    }
                }
                observeDiagnostics(syncSession)
                effectiveDevice = syncSession?.device ?: device
                syncSession?.recoveryGate?.tryAcquire()
                binding()
            }
            telemetry?.stage = BtSyncStage.NEGOTIATE
            telemetry?.protocol = if (initialBinding.response.optBoolean("supportsAccountDataSpaces"))
                BtSyncProtocol.COMPOSE else BtSyncProtocol.V1
            if (!binaryAssetsReady || knownLegacyLibraryPeer(initialBinding.response) ||
                (rollout.enabled && guardedBinary && !isB2RolloutEligible(true, binaryProbe))) {
                telemetry?.decision = rollout.copy(enabled = false, cohort = B2Cohort.INELIGIBLE)
            }
            val binaryRuntimes = if (binaryRecovery != null) {
                val active = accountRecovery { binding() }
                val probe = binaryProbe
                val eligible = probe != null && if (guardedBinary) {
                    isB2RolloutEligible(true, probe)
                } else {
                    probe.has("libraryBinary")
                }
                if (!eligible || probe == null) {
                    telemetry?.decision = rollout.copy(enabled = false, cohort = B2Cohort.INELIGIBLE)
                    emptyList()
                } else {
                    telemetry?.decision = rollout
                    val route = selectBinary(probe)
                    if (!route.isEmpty && (effectiveDevice.remoteDeviceId.isBlank() ||
                            active.response.optString("deviceId") != effectiveDevice.remoteDeviceId)) {
                        throw B2Exception("CAPABILITY_MISMATCH")
                    }
                    if (!route.isEmpty && guardedBinary && currentBinaryScope() != guardedScope) {
                        throw B2Exception("AUTH_REVOKED")
                    }
                    val peerPackages = if (route.hasBinaryBooks && B2BookState.negotiated(probe)) {
                        accountRecovery {
                            val bookSession = binding().session
                            val currentProbe = binaryProbe
                            if (bookSession?.isPersistent != true || currentProbe == null ||
                                !selectBinary(currentProbe).contains(route)) throw B2Exception("CAPABILITY_MISMATCH")
                            if (guardedBinary && currentBinaryScope() != guardedScope) throw B2Exception("AUTH_REVOKED")
                            if (!B2BookState.negotiated(currentProbe)) emptyMap()
                            else withTimeout(QUICK_EXCHANGE_TIMEOUT_MS) {
                                withContext(Dispatchers.IO) { B2BookState.exchange(bookSession, sessionId) }
                            }
                        }
                    } else emptyMap()
                    route.plans().mapNotNull { plan ->
                        val (selected, runtime) = prepareBinaryRoute(plan, binaryProbe ?: probe, effectiveDevice, peerPackages,
                            binaryRecovery::confirmedProgress)
                        if (runtime == null) null else (selected to runtime).also { binaryRoute += selected }
                    }
                }
            } else emptyList()
            binaryRouteChosen = true
            accountRecovery {
            val active=binding()
            if(binaryRoute.isEmpty && repository.bleDomains!=null && DomainFastPath.enabled(active.capabilities,syncSession?.isPersistent==true,forceFull,mode)) {
                val peer=active.response.getString("deviceId")
                val scope=domainScope()
                if(scope.isNotBlank()) {
                    val started=SystemClock.elapsedRealtimeNanos()
                    val roots=localRoots(peer)
                    val receipts=withContext(Dispatchers.IO){repository.bleDomains.receipts(scope,peer)}
                    val window=DomainFastPath(deviceId,peer,roots,receipts,requireNotNull(rootWindow).projectionVersions)
                    val preparedMs=(SystemClock.elapsedRealtimeNanos()-started)/1_000_000
                    withTimeout(READER_EXCHANGE_TIMEOUT_MS) {withContext(Dispatchers.IO) {
                        requireNotNull(syncSession).exchangeApplied(window.summaryRequest(),"$sessionId-domains-summary",window::acceptSummary)
                    }}
                    fastPath=window;fastPeer=peer;fastScope=scope;completedDomains.addAll(window.skipped)
                    debugLog.appendEvent("sync.domains.summary",sessionId,fields=mapOf("prepareMs" to preparedMs,"elapsedMs" to (SystemClock.elapsedRealtimeNanos()-started)/1_000_000,"rootCount" to roots.size,"remoteRootCount" to window.remoteRootCount,"missingRemote" to window.missingRemote.joinToString(","),"skipped" to window.skipped.joinToString(",")))
                }
            }
            }
            accountRecovery {
                val active = binding()
                if (!binaryRoute.hasBinaryBooks && active.capabilities.books && repository.books != null && (!skipped("books") || !skipped("bookReading"))) {
                    reportProgress(onProgress,PhoneBluetoothSyncStage.SYNCING_BOOKS,0)
                    val legacyCommit = syncSession?.let(::captureLegacyCommit)
                    val resumeBooks = active.session?.isPersistent == true && active.capabilities.legacyChunkResume
                    val bookStaging = if (resumeBooks) {
                        val scope = com.lightningstudio.watchrss.phone.cloud.CloudSnapshotCodec.sha256(
                            com.lightningstudio.watchrss.phone.cloud.CloudProtocolV2.lp(owner.orEmpty(), active.response.getString("deviceId"))
                        )
                        File(appContext.filesDir, "$BLE_PRIVATE_STAGING_DIRECTORY/books/$scope")
                    } else File(appContext.cacheDir, "ble-books")
                    val bookSync = BookBluetoothSync(requireNotNull(repository.books), deviceId, bookStaging) { request ->
                        val finishingMissingBody = request.remove("finishingMissingBody") == true
                        val finishingBody=request.optString("phase")=="body" && (finishingMissingBody || request.optInt("chunkIndex")+1==request.optInt("chunkCount"))
                        val timeout=if(request.optString("phase")=="manifest" || finishingBody)LIBRARY_FULL_SYNC_TIMEOUT_MS else READER_EXCHANGE_TIMEOUT_MS
                        exchange(request,timeoutMs=timeout, deviceAddress = effectiveDevice.address, sessionId = "$sessionId-books", syncSession = syncSession,
                            readInitialMs = PhoneBluetoothSyncClient.BOOK_MANIFEST_READ_TIMEOUT_MS.takeIf { finishingMissingBody }).response.also { response ->
                            if ((legacyCommit != null || recordLegacyProjection != null) && request.optString("phase") != "body") {
                                requireSuccess(response)
                                val peer = active.response.optString("deviceId")
                                val version = active.response.optInt("version")
                                if (legacyCommit != null) legacyCommit.rejectIfAffected(peer, version, "books", response)
                                else recordLegacyProjection?.invoke(peer, version, "books:$sessionId:"+
                                    com.lightningstudio.watchrss.phone.cloud.CloudSnapshotCodec.sha256(request.toString().toByteArray()), response)
                            }
                        }
                    }
                    val bookConnection = syncSession?.transport
                    bookSync.domainFastPath = fastPath != null
                    bookSync.resumeChunks = resumeBooks
                    if (legacyCommit != null) bookSync.commitOwner = { legacyCommit.commit(it) }
                    bookSync.checkOwner = {
                        legacyCommit?.check()
                        if (bookConnection != null && (syncSession?.transport !== bookConnection || bookConnection.isClosed)) {
                            throw B2Exception("STALE_EPOCH")
                        }
                        check(canSyncAccount() && currentPhoneUserId() == owner) { "AUTH_REVOKED" }
                        bookAccount?.check()
                    }
                    bookSync.admitOwnerCommit = {
                        val admit = { bookAccount?.commitFence?.admitCommit(bookSync.checkOwner) ?: bookSync.checkOwner() }
                        if (legacyCommit != null) legacyCommit.admit()
                        else bookConnection?.admitLegacyCommit(admit) ?: admit()
                    }
                    bookSync.rollbackWindow = bookRollbackWindow
                    bookSync.diagnosticItem={id,result,code->trace.item("book",id,result,code)}
                    bookSync.onApplied = ::recordApplied
                    bookSync.onProgress = { percent ->
                        reportProgress(onProgress, PhoneBluetoothSyncStage.SYNCING_BOOKS, percent)
                    }
                    bookSync.onIssue = { issue ->
                        trace.item("book", issue.bookIdPrefix, "rejected", issue.code, issue.title, issue.reason)
                        debugLog.appendEvent("sync.book.isolated", sessionId, fields = mapOf(
                            "kind" to "book", "id" to issue.bookIdPrefix, "bookIdPrefix" to issue.bookIdPrefix,
                            "bookId" to issue.bookIdPrefix, "code" to issue.code,
                            "title" to issue.title, "reason" to issue.reason
                        ))
                    }
                    bookSync.trace={stage->debugLog.appendEvent("sync.book.stage",sessionId,fields=mapOf("stage" to stage))}
                    val physicalSession=syncSession
                    if(active.capabilities.bookReadingDelta && physicalSession?.isPersistent==true) {
                        bookSync.enableReadingDelta(active.response.getString("deviceId")) { request,validate ->
                            withTimeout(READER_EXCHANGE_TIMEOUT_MS) {
                                withContext(Dispatchers.IO) { physicalSession.exchangeApplied(request,"$sessionId-books-commit") { response ->
                                    validate(response)
                                    recordLegacyProjection?.invoke(active.response.optString("deviceId"),active.response.optInt("version"),"book-reading:$sessionId:"+com.lightningstudio.watchrss.phone.cloud.CloudSnapshotCodec.sha256(request.toString().toByteArray()),response)
                                } }
                            }
                        }
                    }
                    booksApplied += bookSync.sync(syncBooks=!skipped("books"),syncReading=!skipped("bookReading"))
                    bookSyncIssues=bookSync.issues
                    if (bookSync.booksComplete) {
                        completedDomains.add("books")
                        completedDomains.add("bookReading")
                    }
                    reportProgress(onProgress,PhoneBluetoothSyncStage.SYNCING_BOOKS,100)
                }
            }
            // A retry starts a NEW cursor handshake. Never replay an old manifest/body closure.
            var libraryResult = if(!binaryRoute.needsLegacyLibrary || skipped("library")) PhoneBluetoothSyncResult(effectiveDevice.name,effectiveDevice.address,libraryStats=LibrarySyncStats(0,0,0)) else accountRecovery {
                syncLibrary(deviceAddress = effectiveDevice.address, syncSession = syncSession,
                    forceFull = forceFull || mode != LibrarySyncMode.MERGE, mode = mode,
                    onProgress = onProgress, binding = binding(), syncAuxiliary = false,
                    onLocalApplied = ::recordApplied,
                    onLibraryManifest = { libraryDeclarations = it },
                    booksPrepared = true,
                    domainWitness = rootWindow,
                    binaryRoute = binaryRoute,
                    resolveDeleteConflicts = resolveDeleteConflicts,
                    articleCheckpoint = articleCheckpoint,
                    bindCheckpointLocalArticle = { checkpointLocalArticle = it }).also {
                        if (!it.hasLibraryHolds) completedDomains.add("library")
                        it.libraryStats?.let { stats ->
                            telemetry?.legacyObjects(stats.sent + stats.received, stats.sourcesSent + stats.sourcesReceived, 0)
                        }
                    }
            }
            var noteStats: NoteSyncStats? = null
            if (mode == LibrarySyncMode.MERGE) {
                runCatching { accountRecovery {
                    val active = binding()
                    if (!skipped("reader") && (libraryDeclarations ?: active.response).optInt("version") >= 11 && (libraryDeclarations ?: active.response).optBoolean("supportsReaderPresets", true)) {
                        val confirmed=syncReaderPresets(effectiveDevice.address, sessionId, syncSession, active,onLocalApplied=::recordApplied) { done, total ->
                            reportProgress(onProgress, PhoneBluetoothSyncStage.SYNCING_READER_RESOURCES, if (total <= 0) 100 else done * 100 / total)
                        }
                        if(confirmed)completedDomains.add("reader")
                    }
                } }.onFailure {
                    debugLog.appendEvent("sync.reader.failed",sessionId,fields=mapOf("errorClass" to it.javaClass.simpleName,"readerError" to it.message.orEmpty().replace(Regex("[0-9a-fA-F]{24,}"),"<id>").take(180)),throwable=it)
                    readerSyncWarning = warningOrThrow(it, "阅读器资源同步失败")
                }
                noteStats = if(skipped("notes")) NoteSyncStats(0,0,0,0) else accountRecovery {
                    reportProgress(onProgress, PhoneBluetoothSyncStage.SYNCING_NOTES, 0)
                    syncNotes(effectiveDevice.address, sessionId, syncSession, libraryDeclarations?.let { binding().capabilities.withDeclarations(it) } ?: binding().capabilities,
                        onLocalApplied = ::recordApplied, legacyVersion = binding().response.optInt("version"),
                        syncAssets = includeNoteAssets && B2_NOTE_ASSET !in binaryRoute.send).also {
                            if (it.appliedOnWatch > 0) recovery.confirmedProgress()
                            if (includeNoteAssets && !binaryRoute.hasBinaryAssets) completedDomains.add("notes")
                            telemetry?.legacyObjects(0, 0, it.sent + it.received)
                        }
                }
                runCatching { accountRecovery { if(!skipped("usage")){syncLlmTokenUsage(effectiveDevice, syncSession, binding());completedDomains.add("usage")} } }
                    .onFailure { tokenUsageSyncWarning = warningOrThrow(it, "词元用量同步失败") }
            }
            accountRecovery { fastPath?.let { window->
                val roots=localRoots(requireNotNull(fastPeer))
                val request=window.commitRequest(roots,completedDomains)
                withTimeout(READER_EXCHANGE_TIMEOUT_MS) {withContext(Dispatchers.IO) {
                    requireNotNull(syncSession).exchangeApplied(request,"$sessionId-domains-commit") {window.acceptCommit(it,roots,completedDomains)}
                    debugLog.appendEvent("sync.domains.commit",sessionId,window.diagnostics(roots))
                }}
            }
            }
            accountRecovery {
                binding()
                telemetry?.stage = BtSyncStage.ACK
                withTimeout(QUICK_EXCHANGE_TIMEOUT_MS) {
                    if(fastPath!=null) {
                        val ack=withContext(Dispatchers.IO){requireNotNull(syncSession).exchangeApplied(
                            BluetoothSyncProtocol.buildSessionControlRequest(LibrarySyncPayload.PROTOCOL_VERSION,BluetoothSyncProtocol.SESSION_PHASE_COMPLETE).apply {
                                if(operationBudget != null) {
                                    put("operationResult","applied")
                                    if(binaryRuntimes.isNotEmpty())put("pendingBinaryRoutes",binaryRuntimes.size)
                                }
                            },"$sessionId-complete") {response->
                            require(response.opt("success")==true&&response.optString("action")=="syncSession"&&response.optString("phase")=="complete"&&response.optInt("version")==LibrarySyncPayload.PROTOCOL_VERSION){"手表未确认结束同步会话"}
                        }}
                        val proofs=requireNotNull(fastPath).publishable(localRoots(requireNotNull(fastPeer)),ack.appliedAckWritten)
                        withContext(Dispatchers.IO){requireNotNull(repository.bleDomains).publish(requireNotNull(fastScope),requireNotNull(fastPeer),proofs,completedDomains-requireNotNull(fastPath).skipped)}
                        if("account" in completedDomains)(accountSync?.accountStateRoot ?: fastPath?.finalRemoteAccountRoot)?.let{acknowledgeAccountDomain(requireNotNull(fastPeer),requireNotNull(fastPath?.accountGrantWitness(it)))}
                        debugLog.appendEvent("sync.domains.published",sessionId,fields=mapOf("domains" to proofs.keys.joinToString(",")))
                    } else syncSession?.complete("$sessionId-complete", binaryRuntimes.size, businessComplete = operationBudget != null)
                }
            }
            for ((plan, runtime) in binaryRuntimes) {
                val stage = if (plan.hasBinaryLibrary) PhoneBluetoothSyncStage.TRANSFERRING
                    else if (plan.hasBinaryBooks) PhoneBluetoothSyncStage.SYNCING_BOOKS
                    else PhoneBluetoothSyncStage.SYNCING_NOTES
                reportProgress(onProgress, stage, 0)
                syncSession?.close()
                syncSession = null
                val binaryStats = syncBinaryKinds(effectiveDevice, "$sessionId-b2", requireNotNull(binaryRecovery), plan,
                    runtime, guardedScope)
                val legacyStats = requireNotNull(libraryResult.libraryStats)
                libraryResult = libraryResult.copy(libraryStats = LibrarySyncStats(
                    legacyStats.sent + binaryStats.sent, legacyStats.received + binaryStats.received,
                    legacyStats.merged + binaryStats.merged, legacyStats.sourcesSent + binaryStats.sourcesSent,
                    legacyStats.sourcesReceived + binaryStats.sourcesReceived, legacyStats.sourcesMerged + binaryStats.sourcesMerged
                ))
                bookSyncIssues = (bookSyncIssues + runtime.bookIssues).distinct()
                locallyApplied = true
                reportProgress(onProgress, stage, 100)
            }
            libraryResult.copy(accountSync = accountSync,
                tokenUsageSyncWarning = tokenUsageSyncWarning, readerSyncWarning = readerSyncWarning, noteStats = noteStats, bookSyncIssues=bookSyncIssues)
        } catch (failure: Throwable) {
            if (operationBudget != null) {
                withContext(kotlinx.coroutines.NonCancellable) {
                    val failed = failure !is CancellationException || failure is TimeoutCancellationException
                    runCatching { withTimeout(1_000L) { syncSession?.abort("$sessionId-abort", failed = failed) } }
                }
            } else if (failure !is PhoneLoginRequired && !isRetryableBluetoothDisconnect(failure)) {
                runCatching { withTimeout(QUICK_EXCHANGE_TIMEOUT_MS) { syncSession?.abort("$sessionId-abort") } }
            }
            throw failure
        } finally {
            syncSession?.close()
            syncSession = null
            debugLog.appendEvent("sync.session.closed", sessionId)
        }
        val completed = try {
            withContext(LibraryB2ProbeOffer(binaryAllowed)) { syncLibraryTransport() }
        } finally {
            articleCheckpoint.close()
        }
        onSyncActiveChanged(false) // The physical session is closed before any asynchronous cloud enqueue.
        val changed = completed.hasActualLibraryChanges() || locallyApplied || booksApplied > 0
        debugLog.appendEvent("sync.cloud.decision", sessionId, mapOf("actualChanges" to changed,"articlesMerged" to (completed.libraryStats?.merged?:0),"sourcesMerged" to (completed.libraryStats?.sourcesMerged?:0),"booksApplied" to booksApplied,"localApplied" to locallyApplied,"notesPhone" to (completed.noteStats?.appliedOnPhone?:0),"notesWatch" to (completed.noteStats?.appliedOnWatch?:0)))
        if (changed) runCatching { onLibrarySyncCompleted() }.onFailure {
            debugLog.appendEvent("sync.cloud.schedule.failed", sessionId, fields = failureFields(it), throwable = it)
        }
        if (completed.heldSources > 0) trace.item("library", null, "rejected", "peer_rejected")
        if (completed.hasArticleHolds) trace.item("article", null, "rejected", "peer_rejected")
        if(completed.readerSyncWarning!=null)trace.item("reader",null,"rejected","unknown")
        if(completed.tokenUsageSyncWarning!=null)trace.item("unknown",null,"rejected","unknown")
        if(completed.accountSyncWarning!=null)trace.item("account",null,"rejected","unknown")
        diagnosticSuccess=true
        return completed
        } finally {
            syncSession?.close()
            trace.finish(diagnosticSuccess)
            diagnosticClients.forEach { it.diagnosticBytes = {}; it.diagnosticRequest = {}; it.diagnosticResponse = {} }
            onSyncActiveChanged(false)
        }
    }

    suspend fun syncSavedItems(type: PhoneSavedItemType, deviceAddress: String? = null): PhoneBluetoothSyncResult {
        val sessionId = BluetoothDebugLog.newSessionId("savedItems")
        debugLog.appendEvent(
            event = "sync.savedItems.start",
            sessionId = sessionId,
            fields = mapOf("type" to type.name)
        )
        return runCatching {
            requirePhoneLogin()
            val targetAddress: String? = deviceAddress
            val exchange = exchange(
                JSONObject().apply {
                    put("version", 1)
                    put("action", BluetoothSyncProtocol.ACTION_PULL_SAVED_ITEMS)
                    put("nonce", System.currentTimeMillis().toString())
                    put("type", type.name)
                },
                sessionId = sessionId,
                deviceAddress = targetAddress
            )
            requireSuccess(exchange.response)
            val items = exchange.response.optJSONArray("items") ?: JSONArray()
            val importedCount = repository.replaceSavedItems(type, items)
            debugLog.appendEvent(
                event = "sync.savedItems.complete",
                sessionId = sessionId,
                fields = mapOf(
                    "device" to exchange.deviceName,
                    "type" to type.name,
                    "receivedItems" to items.length(),
                    "imported" to importedCount
                )
            )
            PhoneBluetoothSyncResult(
                deviceName = exchange.deviceName,
                importedCount = importedCount
            )
        }.onFailure { throwable ->
            debugLog.appendEvent(
                event = "sync.savedItems.failed",
                sessionId = sessionId,
                fields = mapOf("type" to type.name) + failureFields(throwable),
                throwable = throwable
            )
        }.getOrThrow()
    }

    internal suspend fun clearWatchLibrary(deviceAddress: String, syncSession: PhoneSyncSession? = null): PhoneBluetoothSyncResult {
        if (currentCoroutineContext()[AccountDataSession]?.session !== syncSession || syncSession == null) return try {
            withAccountDataSession(deviceAddress, syncSession, allowUnboundClear = true, completeSession = false) { active -> clearWatchLibrary(active.device.address, active) }
        } finally { syncSession?.close() }
        val sessionId = BluetoothDebugLog.newSessionId("clearWatchLibrary")
        val request = JSONObject().put("version", LibrarySyncPayload.PROTOCOL_VERSION)
            .put("action", BluetoothSyncProtocol.ACTION_CLEAR_LIBRARY).put("nonce", System.currentTimeMillis().toString())
        debugLog.appendEvent("sync.clear.start",sessionId,fields=mapOf("reusableSession" to (syncSession != null)))
        try {
            val result = withTimeout(CLEAR_LIBRARY_TIMEOUT_MS) {
                withContext(Dispatchers.IO) {
                    val response = if (syncSession != null) {
                        syncSession.exchangeApplied(request, sessionId, ::requireWatchLibraryCleared)
                    } else client.exchange(request, deviceAddress = deviceAddress, sessionId = sessionId)
                    requireWatchLibraryCleared(response.response)
                    // The clear response is not the terminal frame of a persistent probe session.
                    if (syncSession != null) withTimeout(5_000) { syncSession.complete("$sessionId-complete") }
                    PhoneBluetoothSyncResult(response.deviceName, response.deviceAddress)
                }
            }
            debugLog.appendEvent("sync.clear.complete",sessionId)
            return result
        } catch (failure: Throwable) {
            if (isTerminalAccountSyncFailure(failure)) throw failure
            val classified = watchLibraryClearFailure(failure, WatchLibraryClearPhase.CLEARING)
            debugLog.appendEvent("sync.clear.failed",sessionId,fields=mapOf("errorCode" to classified.errorCode,"retryable" to classified.retryable))
            if (failure is CancellationException && failure !is TimeoutCancellationException) throw failure
            throw classified
        }
    }

    internal suspend fun syncLibrary(
        deviceAddress: String? = null,
        syncSession: PhoneSyncSession? = null,
        forceFull: Boolean = false,
        mode: LibrarySyncMode = LibrarySyncMode.MERGE,
        onProgress: (PhoneBluetoothSyncProgress) -> Unit = {},
        binding: BleSyncBindingSnapshot? = null,
        syncAuxiliary: Boolean = true,
        booksPrepared:Boolean=false,
        domainWitness:com.lightningstudio.watchrss.phone.data.ble.BleDomainStore.RootWindow?=null,
        onLocalApplied: (Int) -> Unit = {},
        onLibraryManifest: (JSONObject) -> Unit = {},
        binaryRoute: B2KindRoute = B2KindRoute.legacy,
        resolveDeleteConflicts: suspend (List<PhoneSyncDeleteConflict>) -> Map<String, PhoneSyncConflictResolution> = {
            emptyMap()
        },
        articleCheckpoint: PhoneArticleReceiveCheckpoint? = null,
        bindCheckpointLocalArticle: (suspend (String) -> PhoneArticleEntity?) -> Unit = {}
    ): PhoneBluetoothSyncResult {
        val enclosing = currentCoroutineContext()[AccountDataSession]?.session
        if (enclosing == null || (syncSession != null && enclosing !== syncSession)) return withAccountDataSession(deviceAddress, syncSession) { active ->
            syncLibrary(active.device.address, active, forceFull, mode, onProgress, null, syncAuxiliary, booksPrepared,
                domainWitness, onLocalApplied, onLibraryManifest, binaryRoute, resolveDeleteConflicts,
                articleCheckpoint, bindCheckpointLocalArticle)
        }
        val splitLibrary = binaryRoute.hasBinaryLibrary
        val legacySendArticles = binaryRoute.sendLegacyArticles
        val legacyReceiveArticles = binaryRoute.receiveLegacyArticles
        val legacySendSources = binaryRoute.sendLegacySources
        val sessionId = BluetoothDebugLog.newSessionId("syncLibrary")
        val activeBinding=bindingSnapshot(sessionId,deviceAddress,syncSession,binding)
        val legacyCommit = captureLegacyCommit(enclosing)
        val targetAddress = activeBinding.address
        val compactManifest=LibrarySyncPayload.compactManifestEnabled(activeBinding.capabilities,syncSession?.isPersistent==true)
        reportProgress(onProgress, PhoneBluetoothSyncStage.CONNECTING, 0)
        repository.repairImportedContentSourceStates()
        repository.repairBluetoothRssDuplicates()
        val bookStore=repository.books?.takeIf{activeBinding.capabilities.books}
        if(!booksPrepared)bookStore?.ensureRegistered()
        val exclusions=bookStore?.bluetoothExclusions()
        val bookChapterIds=exclusions?.first.orEmpty()
        val bookSources=exclusions?.second.orEmpty()
        var canonicalIds=activeBinding.capabilities.canonicalRssIds
        lateinit var identityProjection:BluetoothArticleIdentityProjection
        reportProgress(onProgress, PhoneBluetoothSyncStage.CONNECTING, 8)
        var sentArticles = emptyList<PhoneArticleEntity>()
        var receivedArticles = 0
        var merged = 0
        var receivedSourcesCount = 0
        var mergedSources = 0
        var remoteSeqApplied = 0L
        var activePeerDeviceId = ""
        var conflictMergeResolutions = emptyMap<String, PhoneSyncConflictResolution>()
        var syncWindow: PhoneLibrarySyncWindow? = null
        var remoteFullManifest = emptyList<ArticleSyncManifestEntry>()
        var allowArticleHolds = false
        var heldArticleGroups = 0
        var allowProtectedHolds = false
        var allowPendingHolds = false
        var heldPendingArticles = 0
        var heldPendingArticlesOverflow = false
        var allowSourceHolds = false
        var heldSources = 0
        fun protectedCount(response: JSONObject) =
            heldCount(response, "heldProtectedArticles", allowProtectedHolds, sentArticles.size)
        debugLog.appendEvent(
            event = "sync.library.start",
            sessionId = sessionId,
            fields = mapOf(
                "protocol" to LibrarySyncPayload.PROTOCOL_VERSION,
                "targetAddress" to deviceAddress.orEmpty()
            )
        )
        // Guarded sessions retain the whole-response account commit boundary.
        val checkpoint = articleCheckpoint?.takeIf {
            mode == LibrarySyncMode.MERGE && legacyReceiveArticles &&
                legacyCommit == null && syncSession?.isPersistent == true
        }
        val mergedBeforeAttempt = checkpoint?.merged ?: 0
        val checkpointOwner = currentPhoneUserId()
        val checkpointFence = b2AccountFence()
        var checkpointChunked = false
        suspend fun applyCheckpoint(payload: ChunkedArticlePayload): Boolean {
            checkpointFence?.check()
            check(checkpointOwner == currentPhoneUserId() && canSyncAccount()) { "AUTH_REVOKED" }
            return try {
                requireNotNull(checkpoint).apply(payload) { verified ->
                    repository.mergeChunkedArticlesFromSync(listOf(identityProjection.incoming(verified)),
                        conflictMergeResolutions).also(onLocalApplied)
                }
            } catch (failure: java.io.IOException) {
                android.util.Log.e("WatchRSSBluetooth", "checkpoint.apply IOException articleId=${payload.article.articleId} bodyHash=${payload.bodyHash} bytes=${payload.bodyByteCount}", failure)
                throw IllegalArgumentException("保存同步正文检查点失败(${failure.javaClass.simpleName}: ${failure.message})", failure)
            }
        }
        val checkpointExchange = checkpoint?.let { cache ->
            LibraryArticleCheckpointExchange(receiveFrame = { frame, apply ->
                if (checkpointChunked) {
                    try {
                        LibrarySyncPayload.parseChunkedArticles(frame).forEach { payload ->
                            if (apply) applyCheckpoint(payload) else cache.stage(payload)
                        }
                    } catch (failure: java.io.IOException) {
                        android.util.Log.e("WatchRSSBluetooth", "checkpoint.stage IOException apply=$apply", failure)
                        throw IllegalArgumentException("保存同步正文检查点失败(${failure.javaClass.simpleName}: ${failure.message})", failure)
                    }
                }
            }, isApplied = cache::isApplied)
        }
        return runCatching {
            val initialCursor = repository.getLibrarySyncCursor(null)
            val exchange = exchangeLibrary(
                // A normal merge may become full only after cursor/identity negotiation.
                // Use the bounded full-transfer budget for that entire transaction too.
                timeoutMs = LIBRARY_FULL_SYNC_TIMEOUT_MS,
                cursorRequest = LibrarySyncPayload.buildCursorRequest(
                    deviceId = deviceId,
                    cursor = LibrarySyncCursor(
                        localMaxSeq = initialCursor.localMaxSeq,
                        lastRemoteSeqApplied = 0L,
                        lastLocalSeqAckedByPeer = 0L
                    )
                ),
                buildManifestRequest = { peerDeviceId, cursorResponse ->
                    activePeerDeviceId = peerDeviceId
                    allowArticleHolds = !splitLibrary && mode == LibrarySyncMode.MERGE &&
                        cursorResponse?.opt("supportsArticleHolds") == true &&
                        cursorResponse.optInt("version") == LibrarySyncPayload.PROTOCOL_VERSION
                    allowProtectedHolds = allowArticleHolds && cursorResponse?.opt("supportsProtectedArticleHolds") == true
                    allowPendingHolds = allowProtectedHolds && cursorResponse?.opt("supportsPendingArticleHolds") == true
                    allowSourceHolds = allowPendingHolds && cursorResponse?.opt("supportsSourceHolds") == true
                    canonicalIds=cursorResponse?.let { activeBinding.capabilities.withDeclarations(it).canonicalRssIds }?:activeBinding.capabilities.canonicalRssIds
                    identityProjection=repository.bluetoothIdentityProjection(canonicalIds)
                    val identityChanged=repository.bluetoothIdentityModeChanged(peerDeviceId,canonicalIds)
                    val remoteCursor = cursorResponse
                        ?.let(LibrarySyncPayload::parseCursor)
                        ?: LibrarySyncCursor(0L, 0L, 0L)
                    if (mode != LibrarySyncMode.MERGE) {
                        require(cursorResponse?.optBoolean("supportsAuthoritativeLibraryReplace") == true) {
                            "手表端版本不支持单向覆盖，请先升级手表端"
                        }
                    }
                    val window = if (splitLibrary) {
                        PhoneLibrarySyncWindow(
                            articleManifest = if (legacySendArticles) repository.getArticleManifestsForSync()
                                .filterNot { it.articleId in bookChapterIds }.map(identityProjection::manifest) else emptyList(),
                            fullArticleManifest = emptyList(),
                            rssSources = if (legacySendSources) repository.getRssSourcesForSync().filterNot {
                                it.url in bookSources || activeBinding.capabilities.books &&
                                    it.url == com.lightningstudio.watchrss.phone.data.model.ImportedContentIds.ROOT_SOURCE_URL
                            } else emptyList(),
                            fromSeqExclusive = 0L, toSeqInclusive = 0L, peerAckedSeq = 0L,
                            fullSnapshot = false, fallbackReason = "binarySubset"
                        )
                    } else {
                        val preparedWindow = repository.prepareLibrarySyncWindow(
                            peerDeviceId = peerDeviceId,
                            peerAppliedLocalSeq = if (forceFull || identityChanged) 0L else remoteCursor.lastRemoteSeqApplied,
                            excludeRegisteredBooks=activeBinding.capabilities.books
                        )
                        val localWindow = if (forceFull || identityChanged || mode != LibrarySyncMode.MERGE) {
                            preparedWindow.copy(
                                articleManifest = preparedWindow.fullArticleManifest,
                                rssSources = repository.getRssSourcesForSync(),
                                fullSnapshot = true,
                                fromSeqExclusive = 0L,
                                fallbackReason = if (mode == LibrarySyncMode.MERGE) "forcedFull" else mode.protocolValue
                            )
                        } else preparedWindow
                        localWindow.copy(articleManifest=localWindow.articleManifest.filterNot{it.articleId in bookChapterIds}.map(identityProjection::manifest),
                            fullArticleManifest=localWindow.fullArticleManifest.filterNot{it.articleId in bookChapterIds}.map(identityProjection::manifest),
                            rssSources=localWindow.rssSources.filterNot{it.url in bookSources || (activeBinding.capabilities.books && it.url==com.lightningstudio.watchrss.phone.data.model.ImportedContentIds.ROOT_SOURCE_URL)})
                    }
                    window.also {
                        syncWindow = window
                        debugLog.appendEvent(
                            event = "sync.library.window.prepared",
                            sessionId = sessionId,
                            fields = mapOf(
                                "peer" to peerDeviceId,
                                "deltaArticles" to window.articleManifest.size,
                                "fullArticles" to window.fullArticleManifest.size,
                                "deltaSources" to window.rssSources.size,
                                "fullSnapshot" to window.fullSnapshot,
                                "fromSeqExclusive" to window.fromSeqExclusive,
                                "toSeqInclusive" to window.toSeqInclusive,
                                "peerAckedSeq" to window.peerAckedSeq,
                                "remoteLocalMaxSeq" to remoteCursor.localMaxSeq,
                                "remoteLastRemoteSeqApplied" to remoteCursor.lastRemoteSeqApplied,
                                "remoteLastLocalSeqAckedByPeer" to remoteCursor.lastLocalSeqAckedByPeer,
                                "fallbackReason" to window.fallbackReason
                            )
                        )
                    }.let {
                        val localCursor = repository.getLibrarySyncCursor(peerDeviceId)
                        LibrarySyncPayload.buildManifestRequestFromEntries(
                            deviceId = deviceId,
                            articleManifest = window.articleManifest,
                            rssSources = window.rssSources,
                            changeSequence = LibraryChangeSequence(
                                fromSeqExclusive = window.fromSeqExclusive,
                                toSeqInclusive = window.toSeqInclusive,
                                fullSnapshot = window.fullSnapshot,
                                fallbackReason = window.fallbackReason
                            ),
                            cursor = LibrarySyncCursor(
                                localMaxSeq = localCursor.localMaxSeq,
                                lastRemoteSeqApplied = if (splitLibrary) 0L else localCursor.lastRemoteSeqApplied,
                                lastLocalSeqAckedByPeer = if (splitLibrary) 0L else localCursor.lastLocalSeqAckedByPeer
                            ),
                            compactDefaults = compactManifest
                        ).apply {
                            put("forceFull", splitLibrary || forceFull || mode != LibrarySyncMode.MERGE)
                            put("libraryMode", mode.protocolValue)
                            if (allowArticleHolds) put("supportsArticleHolds", true)
                            if (allowProtectedHolds) put("supportsProtectedArticleHolds", true)
                            if (allowPendingHolds) put("supportsPendingArticleHolds", true)
                            if (allowSourceHolds) put("supportsSourceHolds", true)
                        }
                    }
                },
                buildArticleRequests = { manifestResponse, supportsArticleBatches ->
                    requireSuccess(manifestResponse)
                    if (splitLibrary && LibrarySyncPayload.parseChangeSequence(manifestResponse) !=
                        LibraryChangeSequence(0L, 0L, false, "binarySubset")) throw B2Exception("CAPABILITY_MISMATCH")
                    val remoteProtocolVersion = manifestResponse.optInt("version", 0)
                    heldArticleGroups = heldCount(manifestResponse, "heldArticleGroups", allowArticleHolds)
                    heldPendingArticles = heldCount(manifestResponse, "heldPendingArticles", allowPendingHolds)
                    val overflow = manifestResponse.optJSONObject("stats")?.opt("heldPendingArticlesOverflow")
                    require(overflow == null || (overflow == true && heldPendingArticles == 32768)) {
                        "手表返回的待核对文章计数无效"
                    }
                    heldPendingArticlesOverflow = overflow == true
                    heldSources = heldCount(manifestResponse, "heldSources", allowSourceHolds,
                        checkNotNull(syncWindow).rssSources.size)
                    legacyCommit?.rejectIfAffected(activePeerDeviceId, remoteProtocolVersion, "libraryManifest", manifestResponse)
                    require(remoteProtocolVersion >= LibrarySyncPayload.MIN_SUPPORTED_WATCH_PROTOCOL_VERSION) {
                        "手表资料库同步协议为 v$remoteProtocolVersion，至少需要 v${LibrarySyncPayload.MIN_SUPPORTED_WATCH_PROTOCOL_VERSION}；请先升级手表端"
                    }
                    val window = syncWindow ?: error("同步窗口尚未准备")
                    val remoteManifest = if (legacyReceiveArticles) LibrarySyncPayload.parseArticleManifest(manifestResponse) else emptyList()
                    if(canonicalIds && remoteManifest.isNotEmpty()) {
                        val migrations = if (legacyCommit == null) repository.acceptBluetoothAliases(remoteManifest)
                            else legacyCommit.commit { repository.acceptBluetoothAliases(remoteManifest) }
                        // Only proven migrations amend the projection; no second whole-database read.
                        identityProjection.acceptAliases(migrations)
                    }
                    remoteFullManifest = remoteManifest
                    checkpoint?.bind(remoteManifest)
                    bindCheckpointLocalArticle { id -> repository.getArticlesForSync(listOf(identityProjection.local(id)))
                        .firstOrNull()?.let(identityProjection::outgoing) }
                    val supportsChunkedBodies = manifestResponse.optBoolean("supportsChunkedBodies", false) &&
                        manifestResponse.optInt("version") > LibrarySyncPayload.LEGACY_PROTOCOL_VERSION
                    checkpointChunked = supportsChunkedBodies
                    val supportsMetadataOnlyArticles = LibrarySyncPayload.supportsMetadataOnlyArticles(manifestResponse)
                    reportProgress(onProgress, PhoneBluetoothSyncStage.TRANSFERRING, 28)
                    val deleteConflicts = if (legacySendArticles && legacyReceiveArticles && mode == LibrarySyncMode.MERGE) {
                        repository.findDeleteConflicts(remoteManifest.map(identityProjection::localManifest))
                    } else {
                        emptyList()
                    }
                    val conflictResolutions = if (deleteConflicts.isNotEmpty()) {
                        resolveDeleteConflicts(deleteConflicts)
                    } else {
                        emptyMap()
                    }
                    val conflictPlan = repository.prepareDeleteConflictResolutions(
                        remoteManifest = remoteManifest.map(identityProjection::localManifest),
                        resolutions = conflictResolutions
                    )
                    conflictMergeResolutions = conflictPlan.mergeResolutions
                    if (supportsChunkedBodies) {
                        val watchRequests = if (legacySendArticles) LibrarySyncPayload.parseBodyRequests(manifestResponse) else emptyList()
                        // The sync window was captured before the remote manifest round trip. Refresh
                        // the relevant local rows so a body deleted in the meantime cannot be treated
                        // as reusable and incorrectly turn a full-body request into metadata-only.
                        val remoteIds=remoteManifest.map { identityProjection.local(it.articleId) }
                        val currentLocalManifest = (if(activeBinding.capabilities.books && canonicalIds)repository.bluetoothManifestsForRequests(remoteIds,domainWitness)
                            else repository.getArticleManifestsForSync(remoteIds)).map(identityProjection::manifest)
                        val phoneRequests = if (!legacyReceiveArticles || mode == LibrarySyncMode.PHONE_TO_WATCH_REPLACE) {
                            emptyList()
                        } else mergeBodyRequests(
                            defaultRequests = LibrarySyncPayload.buildBodyRequestsForRemoteArticles(
                                localManifest = currentLocalManifest,
                                remoteManifest = remoteManifest,
                                maxBodyRequestChunks = LibrarySyncPayload.MAX_BODY_REQUEST_CHUNKS_PER_SYNC,
                                supportsMetadataOnlyArticles = supportsMetadataOnlyArticles,
                                supportsFullMetadataOnlyArticles = activeBinding.capabilities.withDeclarations(manifestResponse).fullMetadataOnly
                            ).filterNot { identityProjection.local(it.articleId) in conflictPlan.suppressedRemoteArticleIds },
                            forcedRequests = conflictPlan.forcedRemoteRequests.map(identityProjection::request)
                        ).let { requests ->
                            if (checkpoint == null) requests else try {
                                requests.map(checkpoint::remaining)
                            } catch (failure: java.io.IOException) {
                                throw IllegalArgumentException("读取同步正文检查点失败", failure)
                            }
                        }
                        val requestedIds = watchRequests.mapTo(linkedSetOf()) { identityProjection.local(it.articleId) }
                        // A choice about a watch deletion can update the phone after our
                        // manifest has already been sent. Never append an unrequested body
                        // to a strict v14 exchange. Keep the decision and its change record
                        // for a fresh manifest without acknowledging this library window.
                        val defer = if (allowPendingHolds && conflictPlan.outgoingArticleIds.isNotEmpty()) {
                            remoteManifest.asSequence().filter { it.deleted }
                                .map { identityProjection.local(it.articleId) }
                                .filter { it in conflictPlan.outgoingArticleIds && it !in requestedIds }.toSet()
                        } else emptySet()
                        heldPendingArticles += defer.size
                        sentArticles = repository.getArticlesForSync(
                            (requestedIds + (conflictPlan.outgoingArticleIds - defer)).filterNot {it in bookChapterIds}
                        ).map(identityProjection::outgoing)
                        checkpoint?.allowResponseChanges(sentArticles.mapTo(mutableSetOf()) { it.articleId })
                        debugLog.appendEvent(
                            event = "sync.library.manifest.received",
                            sessionId = sessionId,
                            fields = mapOf(
                                "remoteManifest" to remoteManifest.size,
                                "watchBodyRequests" to watchRequests.size,
                                "phoneBodyRequests" to phoneRequests.size,
                                "phoneMetadataOnlyRequests" to phoneRequests.count { it.metadataOnly },
                                "phoneBodyRequestChunks" to phoneRequests.sumOf { it.chunkIndexes.size },
                                "diffArticles" to sentArticles.size,
                                "deleteConflicts" to deleteConflicts.size,
                                "conflictOutgoing" to conflictPlan.outgoingArticleIds.size,
                                "conflictRemoteRequests" to conflictPlan.forcedRemoteRequests.size,
                                "chunked" to true
                            )
                        )
                        return@exchangeLibrary LibrarySyncPayload.buildChunkedArticleRequestFrames(
                            deviceId = deviceId,
                            articles = sentArticles,
                            articleRequests = watchRequests,
                            bodyRequests = phoneRequests,
                            useBatches = supportsArticleBatches,
                            articleAliases = identityProjection.outgoingAliases(sentArticles)
                        )
                    }
                    if (splitLibrary) throw B2Exception("CAPABILITY_MISMATCH")
                    if (conflictPlan.forcedRemoteRequests.isNotEmpty()) {
                        error("手表端版本不支持本次删除冲突处理，请更新手表端后重试")
                    }
                    val localArticles = repository.getArticlesForSync().filterNot {it.articleId in bookChapterIds}.map(identityProjection::outgoing)
                    val diffArticleIds = LibrarySyncPayload.filterArticlesNeedingSync(localArticles, remoteManifest)
                        .filterNot { identityProjection.local(it.articleId) in conflictPlan.suppressedRemoteArticleIds }
                        .mapTo(linkedSetOf()) { it.articleId }
                    diffArticleIds += conflictPlan.outgoingArticleIds.map(identityProjection::wire)
                    sentArticles = repository.getArticlesForSync(diffArticleIds.map(identityProjection::local)).map(identityProjection::outgoing)
                    debugLog.appendEvent(
                        event = "sync.library.manifest.received",
                        sessionId = sessionId,
                        fields = mapOf(
                            "remoteManifest" to remoteManifest.size,
                            "diffArticles" to sentArticles.size,
                            "deleteConflicts" to deleteConflicts.size,
                            "conflictOutgoing" to conflictPlan.outgoingArticleIds.size,
                            "chunked" to false
                        )
                    )
                    val frames = LibrarySyncPayload.buildArticleRequestFrames(
                        deviceId = deviceId,
                        articles = sentArticles,
                        useBatches = supportsArticleBatches,
                        articleAliases = identityProjection.outgoingAliases(sentArticles)
                    )
                    if (!supportsArticleBatches && frames.any { BluetoothSyncProtocol.encodedSize(it) > BluetoothSyncProtocol.MAX_FRAME_BYTES }) {
                        error("手表端版本不支持分批同步，当前资料库超过蓝牙单帧限制，请更新手表端后重试")
                    }
                    frames
                },
                deviceAddress = targetAddress,
                syncSession = syncSession,
                onProgress = onProgress,
                sessionId = sessionId,
                checkpointExchange = checkpointExchange,
                applyResponse = { exchange ->
                    val window = syncWindow ?: error("同步窗口尚未准备")
                    reportProgress(onProgress, PhoneBluetoothSyncStage.VERIFYING, 90)
                    requireSuccess(exchange.response)
                    protectedCount(exchange.response)
                    currentCoroutineContext()[BtSyncSession]?.stage = BtSyncStage.COMMIT
                    if ((exchange.response.optJSONObject("stats")?.optInt("applied") ?: 0) > 0) {
                        currentCoroutineContext()[LibrarySyncRecovery]?.confirmedProgress()
                    }
                    legacyCommit?.rejectIfAffected(activePeerDeviceId.ifBlank { exchange.deviceAddress },
                        exchange.manifestResponse.optInt("version"), "libraryResponse", exchange.response)
                    if (!splitLibrary && legacyCommit == null) recordLegacyProjection?.invoke(activePeerDeviceId.ifBlank{exchange.deviceAddress},exchange.manifestResponse.optInt("version"),"library:$sessionId:$remoteSeqApplied",JSONObject().put("manifest",exchange.manifestResponse).put("response",exchange.response))
                    suspend fun applyLibrary() {
                        val chunkedResponse = exchange.response.optInt("version") > LibrarySyncPayload.LEGACY_PROTOCOL_VERSION &&
                            exchange.response.optJSONArray("articles") != null &&
                            (exchange.response.optJSONArray("articles")?.let { array ->
                                (0 until array.length()).any { index ->
                                    array.optJSONObject(index)?.has("body") == true
                                }
                            } == true)
                        val phoneIsTarget = mode != LibrarySyncMode.PHONE_TO_WATCH_REPLACE
                        val received = if (!legacyReceiveArticles || !phoneIsTarget) {
                            receivedArticles = 0
                            0
                        } else if (chunkedResponse) {
                            val chunked = LibrarySyncPayload.parseChunkedArticles(exchange.response)
                            if (checkpoint == null) {
                                receivedArticles = chunked.size
                                repository.mergeChunkedArticlesFromSync(chunked.map(identityProjection::incoming),
                                    conflictMergeResolutions, authoritative = mode == LibrarySyncMode.WATCH_TO_PHONE_REPLACE)
                            } else {
                                chunked.forEach { check(applyCheckpoint(it)) { "同步正文尚未完整接收" } }
                                receivedArticles = chunked.size
                                checkpoint.merged - mergedBeforeAttempt
                            }
                        } else {
                            val articles = LibrarySyncPayload.parseArticles(exchange.response).map(identityProjection::incoming)
                            receivedArticles = articles.size
                            repository.mergeArticlesFromSync(
                                articles,
                                conflictMergeResolutions,
                                authoritative = mode == LibrarySyncMode.WATCH_TO_PHONE_REPLACE
                            )
                        }
                        val receivedSources = LibrarySyncPayload.parseRssSources(exchange.manifestResponse)
                        reportProgress(onProgress, PhoneBluetoothSyncStage.VERIFYING, 94)
                        merged = received
                        receivedSourcesCount = receivedSources.size
                        mergedSources = when (mode) {
                            LibrarySyncMode.PHONE_TO_WATCH_REPLACE -> 0
                            LibrarySyncMode.WATCH_TO_PHONE_REPLACE -> repository.mergeAuthoritativeRssSources(receivedSources)
                            LibrarySyncMode.MERGE -> repository.mergeRssSourcesFromSync(receivedSources) { before,after ->
                                val fields=listOf(
                                    "sourceDeviceId" to (before?.sourceDeviceId!=after.sourceDeviceId),"title" to (before?.title!=after.title),
                                    "description" to (before?.description!=after.description),"siteUrl" to (before?.siteUrl!=after.siteUrl),
                                    "imageUrl" to (before?.imageUrl!=after.imageUrl),"createdAt" to (before?.createdAt!=after.createdAt),
                                    "updatedAt" to (before?.updatedAt!=after.updatedAt),"sortOrder" to (before?.sortOrder!=after.sortOrder),
                                    "isPinned" to (before?.isPinned!=after.isPinned),"deleted" to (before?.deleted!=after.deleted),
                                    "deletedAt" to (before?.deletedAt!=after.deletedAt),"useOriginalContent" to (before?.useOriginalContent!=after.useOriginalContent),
                                    "continuePlaybackInBackground" to (before?.continuePlaybackInBackground!=after.continuePlaybackInBackground)
                                ).filter{it.second}.joinToString(","){it.first}
                                debugLog.appendEvent("sync.source.merge",sessionId,mapOf("sourceTag" to com.lightningstudio.watchrss.phone.cloud.CloudSnapshotCodec.sha256(after.url.toByteArray()).take(12),
                                    "changedFields" to fields,"localClock" to (before?.updatedAt?:0),"remoteClock" to after.updatedAt,
                                    "localOrder" to (before?.sortOrder?:0),"remoteOrder" to after.sortOrder))
                            }
                        }
                        if (mode == LibrarySyncMode.WATCH_TO_PHONE_REPLACE) {
                            val pruned=repository.finalizeAuthoritativeLibrarySnapshot(
                                retainedArticleIds = remoteFullManifest.map { identityProjection.local(it.articleId) }+bookChapterIds,
                                retainedSourceUrls = receivedSources.map { it.url }+bookSources,
                                prune = legacyCommit == null
                            )
                            merged+=pruned.first;mergedSources+=pruned.second
                        }
                        val remoteChangeSequence = LibrarySyncPayload.parseChangeSequence(exchange.manifestResponse)
                        remoteSeqApplied = remoteChangeSequence.toSeqInclusive
                        if (mode != LibrarySyncMode.MERGE) {
                            repository.resetLibrarySyncPeerState()
                        }
                    }
                    if (legacyCommit == null) applyLibrary() else legacyCommit.commit(::applyLibrary)
                    if (legacyCommit != null && mode == LibrarySyncMode.WATCH_TO_PHONE_REPLACE) {
                        repository.pruneUnreferencedArticleContent()
                    }
                    onLocalApplied((if (checkpoint != null && checkpointChunked) 0 else merged) + mergedSources)
                    reportProgress(onProgress, PhoneBluetoothSyncStage.VERIFYING, 96)
                }
            )
            // Choosing a live watch copy is resolved only after its verified body arrives.
            // Return the newly persisted decision in this same user sync, before success.
            // On lost ACK the durable row/change journal is replayed idempotently next sync.
            val heldProtectedArticles = protectedCount(exchange.response)
            // A held retraction can also have returned the verified surviving copy.
            // Its new phone clocks require another ordinary manifest. A forced
            // conflict-return exchange would send them even if not requested.
            if (conflictMergeResolutions.isNotEmpty() && !(allowPendingHolds && heldProtectedArticles > 0)) {
                val resolved = repository.getArticlesForSync(conflictMergeResolutions.keys.toList()).map(identityProjection::outgoing)
                check(resolved.size == conflictMergeResolutions.size) { "冲突正文尚未完整保存，请直接重试同步" }
                val returnedDecision = exchangeLibrary(
                    timeoutMs = LIBRARY_SYNC_TIMEOUT_MS,
                    cursorRequest = LibrarySyncPayload.buildCursorRequest(deviceId, LibrarySyncCursor(0L, 0L, 0L)),
                    buildManifestRequest = { _, _ ->
                        LibrarySyncPayload.buildManifestRequestFromEntries(
                            deviceId = deviceId,
                            articleManifest = repository.getArticleManifestsForSync(conflictMergeResolutions.keys.toList()).map(identityProjection::manifest),
                            rssSources = emptyList(),
                            changeSequence = LibraryChangeSequence(0L, 0L, false, "conflictDecision"),
                            compactDefaults = compactManifest
                        )
                    },
                    buildArticleRequests = { response, batches ->
                        requireSuccess(response)
                        LibrarySyncPayload.buildChunkedArticleRequestFrames(deviceId, resolved, emptyList(), emptyList(), batches,
                            identityProjection.outgoingAliases(resolved))
                    },
                    deviceAddress = targetAddress,
                    syncSession = syncSession,
                    onProgress = onProgress,
                    sessionId = "$sessionId-conflict-return",
                    applyResponse = { response -> requireSuccess(response.response) }
                )
                requireSuccess(returnedDecision.manifestResponse)
                requireSuccess(returnedDecision.response)
                sentArticles = (sentArticles + resolved).distinctBy { it.articleId }
                debugLog.appendEvent("sync.library.conflict.returned", sessionId, mapOf("count" to resolved.size))
            }
            // Defense at the durability boundary as well as in the transport's per-frame reader.
            // Rejections must never publish cursor/known-manifest/echo or global domain proofs.
            requireSuccess(exchange.manifestResponse)
            requireSuccess(exchange.response)
            legacyCommit?.check()
            onLibraryManifest(exchange.manifestResponse)
            val window = syncWindow ?: error("同步窗口尚未准备")
            // Only a successful library response ACK may publish peer cursors/echo proof.
            if (heldSources > 0 || heldArticleGroups > 0 || heldProtectedArticles > 0 || heldPendingArticles > 0) {
                // A single omitted subscription or article keeps the library window unacknowledged.
                debugLog.appendEvent("sync.library.isolated", sessionId, fields = mapOf(
                    "count" to heldSources + heldArticleGroups + heldProtectedArticles + heldPendingArticles,
                    "heldSources" to heldSources, "pendingOverflow" to heldPendingArticlesOverflow,
                    "heldArticleGroups" to heldArticleGroups, "heldProtectedArticles" to heldProtectedArticles,
                    "heldPendingArticles" to heldPendingArticles
                ))
            } else if (!splitLibrary) {
                suspend fun publishCursors() {
                    repository.rememberBluetoothReceipts(activePeerDeviceId,remoteFullManifest.map(identityProjection::localManifest))
                    repository.markLibrarySyncSuccess(
                        peerDeviceId = activePeerDeviceId.ifBlank {
                            exchange.deviceAddress.ifBlank { exchange.deviceName }
                        },
                        localSeqToInclusive = if (mode == LibrarySyncMode.WATCH_TO_PHONE_REPLACE) 0L else window.toSeqInclusive,
                        remoteSeqToInclusive = if (mode == LibrarySyncMode.PHONE_TO_WATCH_REPLACE) 0L else remoteSeqApplied,
                        remoteProtocolVersion = exchange.manifestResponse.optInt("version"),
                        fullSnapshot = window.fullSnapshot,
                        canonicalIds = canonicalIds,
                        projectionDefinition = window.projectionDefinition
                    )
                }
                if (legacyCommit == null) publishCursors() else legacyCommit.commit(::publishCursors)
            }
            debugLog.appendEvent(
                event = "sync.library.complete",
                sessionId = sessionId,
                fields = mapOf(
                    "device" to exchange.deviceName,
                    "sent" to sentArticles.size,
                    "received" to receivedArticles,
                    "merged" to merged,
                    "sourcesSent" to window.rssSources.size,
                    "sourcesReceived" to receivedSourcesCount,
                    "sourcesMerged" to mergedSources,
                    "localSeqMax" to window.toSeqInclusive,
                    "peerAckedSeq" to window.peerAckedSeq,
                    "remoteSeqApplied" to remoteSeqApplied,
                    "deltaArticleCount" to window.articleManifest.size,
                    "deltaSourceCount" to window.rssSources.size,
                    "fullSnapshot" to window.fullSnapshot,
                    "fallbackReason" to window.fallbackReason
                )
            )
            val readerSyncWarning = if (syncAuxiliary && mode == LibrarySyncMode.MERGE && exchange.manifestResponse.optInt("version") >= 11 &&
                exchange.manifestResponse.optBoolean("supportsReaderPresets", true)
            ) {
                runCatching {
                    syncReaderPresets(
                        deviceAddress = exchange.deviceAddress,
                        parentSessionId = sessionId,
                        syncSession = syncSession,
                        binding = activeBinding
                    ) { completed, total ->
                        val percent = if (total <= 0) 100 else (completed * 100 / total)
                        reportProgress(
                            onProgress,
                            PhoneBluetoothSyncStage.SYNCING_READER_RESOURCES,
                            percent
                        )
                    }
                }.exceptionOrNull()?.let { throwable ->
                    if (throwable is WatchSyncBlocked) throw throwable
                    debugLog.appendEvent(
                        event = "sync.reader.failed",
                        sessionId = sessionId,
                        fields = failureFields(throwable),
                        throwable = throwable
                    )
                    throwable.message ?: "阅读器资源同步失败"
                }
            } else {
                null
            }
            val noteStats = if (syncAuxiliary && mode == LibrarySyncMode.MERGE) {
                reportProgress(onProgress, PhoneBluetoothSyncStage.SYNCING_NOTES, 0)
                syncNotes(
                    deviceAddress = exchange.deviceAddress,
                    parentSessionId = sessionId,
                    syncSession = syncSession,
                    capabilities = activeBinding.capabilities.withDeclarations(exchange.manifestResponse),
                    legacyVersion=exchange.manifestResponse.optInt("version")
                ).also {
                    reportProgress(onProgress, PhoneBluetoothSyncStage.SYNCING_NOTES, 100)
                }
            } else null
            reportProgress(onProgress, PhoneBluetoothSyncStage.VERIFYING, 100)
            PhoneBluetoothSyncResult(
                deviceName = exchange.deviceName,
                deviceAddress = exchange.deviceAddress,
                libraryStats = LibrarySyncStats(
                    sent = sentArticles.size,
                    received = receivedArticles,
                    merged = merged,
                    sourcesSent = window.rssSources.size,
                    sourcesReceived = receivedSourcesCount,
                    sourcesMerged = mergedSources
                ),
                noteStats = noteStats,
                heldArticleGroups = heldArticleGroups,
                heldProtectedArticles = heldProtectedArticles,
                heldPendingArticles = heldPendingArticles,
                heldPendingArticlesOverflow = heldPendingArticlesOverflow,
                heldSources = heldSources,
                readerSyncWarning = readerSyncWarning
            )
        }.onFailure { throwable ->
            debugLog.appendEvent(
                event = "sync.library.failed",
                sessionId = sessionId,
                fields = mapOf(
                    "errorClass" to throwable::class.java.name,
                    "message" to throwable.message.orEmpty()
                ),
                throwable = throwable
            )
        }.getOrThrow()
    }

    internal suspend fun syncNotes(
        deviceAddress: String,
        parentSessionId: String,
        syncSession: PhoneSyncSession? = null,
        capabilities: BleSyncCapabilities = BleSyncCapabilities(),
        onLocalApplied: (Int) -> Unit = {},
        legacyVersion:Int=14,
        syncAssets: Boolean = true
    ): NoteSyncStats = withContext(Dispatchers.IO) {
        val enclosing = currentCoroutineContext()[AccountDataSession]?.session
        if (enclosing == null || (syncSession != null && enclosing !== syncSession)) return@withContext withAccountDataSession(deviceAddress, syncSession) { active ->
            syncNotes(active.device.address, parentSessionId, active, capabilities, onLocalApplied, legacyVersion, syncAssets)
        }
        val sessionId="$parentSessionId-notes"
        val legacyCommit = captureLegacyCommit(enclosing)
        val useParts = capabilities.noteParts && enclosing.isPersistent
        val noteAccount = enclosing.notePartsAccount ?: run {
            // A generation-aware connection must use the owner captured at discovery.
            // Direct legacy sessions without a generation bind at their first note frame.
            if (useParts || b2AccountFence() != null) throw B2Exception("AUTH_REVOKED")
            captureNotePartsAccount().also { enclosing.notePartsAccount = it }
        }
        val noteTransport = enclosing.transport
        fun checkNoteTransfer() {
            if (useParts) {
                noteAccount.check()
                if (noteTransport == null || enclosing.transport !== noteTransport) throw B2Exception("AUTH_REVOKED")
            } else noteAccount.checkOrdinary()
        }
        checkNoteTransfer()
        var remoteAssets=emptyMap<String,NoteAssetInventoryEntry>()
        var received = 0
        var conflicts = 0
        var applied = 0
        suspend fun acceptNotes(response: JSONObject) {
            checkNoteTransfer()
            requireSuccess(response)
            require(response.optString("action") == NoteSyncPayload.ACTION_SYNC_NOTES) { "手表不支持备忘录同步，请升级手表端" }
            if (capabilities.noteManifest) require(response.optString("phase") == "delta") { "手表笔记差量响应无效" }
            if (capabilities.noteAssets && !capabilities.noteManifest) {
                remoteAssets = NoteAssetInventoryEntry.read(response.optJSONArray("assetManifest"))
            }
            val remoteDevice = response.optString("deviceId").ifBlank { "watch" }
            fun captureProjection() {
                checkNoteTransfer()
                val cursor = "notes:$sessionId" + response.optString("objectHash").takeIf { it.isNotEmpty() }?.let { ":$it" }.orEmpty()
                recordLegacyProjection?.invoke(remoteDevice, legacyVersion, cursor, response)
            }
            if (legacyCommit == null && !useParts) captureProjection()
            val incoming = NoteSyncPayload.decodeNotes(response)
            received += incoming.size
            legacyCommit?.rejectIfAffected(remoteDevice, legacyVersion, "notes", response)
            suspend fun applyNotes() {
                for (note in incoming) {
                    checkNoteTransfer()
                    val changes = noteRepository.applyRemoteWithChanges(note, remoteDevice, useParts) {
                        noteAccount.admitCommit(::checkNoteTransfer)
                    }
                    if (changes.mergeResult is MarkdownMergeResult.Conflict) conflicts++
                    applied += changes.changedNotes + changes.addedConflicts
                }
            }
            if (legacyCommit == null) {
                applyNotes()
                if (useParts) captureProjection()
            } else legacyCommit.commit(::applyNotes)
        }
        val pendingSyncV3Notes = b2Database()?.let {
            com.lightningstudio.watchrss.phone.syncv3.pendingSyncV3NoteIds(it.openHelper.readableDatabase)
        }.orEmpty()
        if (useParts) {
            checkNoteTransfer()
            val peer = enclosing.device.remoteDeviceId
            require(peer.isNotBlank()) { "手表身份缺失" }
            val scope = com.lightningstudio.watchrss.phone.cloud.CloudSnapshotCodec.sha256(
                com.lightningstudio.watchrss.phone.cloud.CloudProtocolV2.lp(requireNotNull(noteAccount.owner), peer)
            )
            val parts = NotePartsSync(deviceId, peer, File(appContext.filesDir, "$BLE_PRIVATE_STAGING_DIRECTORY/notes/$scope"),
                ::checkNoteTransfer, pendingNoteIds = pendingSyncV3Notes) { request ->
                val phase = request.getString("phase")
                val timeout = if (phase == "noteInfo" || phase == "noteApply") READER_EXCHANGE_TIMEOUT_MS else QUICK_EXCHANGE_TIMEOUT_MS
                exchange(request, timeoutMs = timeout, sessionId = "$sessionId-$phase", deviceAddress = deviceAddress,
                    syncSession = enclosing).response
            }
            val localAssets = if (syncAssets) noteAssetInventory(
                noteRepository.syncNoteMetadata().filterNot { it.noteId in pendingSyncV3Notes }, noteRepository::syncNote
            ) else emptyList()
            val (sent, appliedOnWatch) = parts.sync(noteRepository::syncNoteMetadata, noteRepository::syncNote, ::acceptNotes)
            checkNoteTransfer()
            onLocalApplied(applied)
            if (syncAssets) syncNoteAssets(localAssets, emptyMap(), deviceAddress, sessionId, enclosing, ::checkNoteTransfer)
            parts.complete()
            return@withContext NoteSyncStats(sent, received, appliedOnWatch, conflicts, applied)
        }
        val localNotes = NoteSyncPayload.excludePendingNotes(noteRepository.allNotes(), pendingSyncV3Notes)
        val localAssets = if (syncAssets) noteAssetInventory(localNotes) else emptyList()
        val changed=if(capabilities.noteManifest) {
            checkNoteTransfer()
            val inventory=exchange(NoteSyncPayload.inventory(deviceId,localNotes,localAssets.takeIf { capabilities.noteAssets && syncAssets }),
                sessionId="$sessionId-manifest",deviceAddress=deviceAddress,syncSession=syncSession).response
            checkNoteTransfer()
            requireSuccess(inventory)
            require(inventory.optString("action")==NoteSyncPayload.ACTION_SYNC_NOTES && inventory.optString("phase")=="manifest") { "手表笔记清单响应无效" }
            if(capabilities.noteAssets)remoteAssets=NoteAssetInventoryEntry.read(inventory.optJSONArray("assetManifest"))
            NoteSyncPayload.differingNotes(localNotes,inventory.getJSONArray("noteManifest"))
        } else localNotes
        val request=if(capabilities.noteManifest)NoteSyncPayload.delta(deviceId,localNotes,changed)
            else NoteSyncPayload.manifest(deviceId,localNotes).apply { if(capabilities.noteAssets && syncAssets)put("assetManifest",org.json.JSONArray().apply { localAssets.forEach { put(it.json()) } }) }
        checkNoteTransfer()
        val response = if (legacyCommit == null) {
            exchange(request, sessionId = sessionId, deviceAddress = deviceAddress, syncSession = syncSession)
                .response.also { acceptNotes(it) }
        } else {
            enclosing.exchangeApplied(request, sessionId, ::acceptNotes).response
        }
        onLocalApplied(applied)
        checkNoteTransfer()
        if (syncAssets) syncNoteAssets(localAssets,remoteAssets,deviceAddress,sessionId,syncSession,::checkNoteTransfer)
        checkNoteTransfer()
        NoteSyncStats(changed.size,received,response.optInt("applied"),conflicts,applied).also { stats ->
            debugLog.appendEvent("sync.notes.complete",sessionId,fields=mapOf("sent" to stats.sent,"received" to stats.received,
                "appliedOnWatch" to stats.appliedOnWatch,"appliedOnPhone" to applied,"assetChunksSkipped" to localAssets.count { remoteAssets[it.storageKey]==it }))
        }
    }

    private suspend fun binaryAssetInventory(route: B2KindRoute): List<NoteAssetInventoryEntry> {
        if (B2_NOTE_ASSET !in route.send) return emptyList()
        return try {
            noteAssetInventory(noteRepository.syncNoteMetadata(), noteRepository::syncNote)
        } catch (_: java.io.IOException) {
            throw B2Exception("LOCAL_IO")
        }
    }

    private class LegacyCommit(
        private val db: com.lightningstudio.watchrss.phone.data.db.PhoneCompanionDatabase,
        private val window: B2CommitWindow,
        private val account: B2AccountFence,
        private val session: PhoneSyncSession,
        private val connection: PhoneSyncSession.Transport,
        private val authorize: () -> Unit
    ) {
        fun check() {
            authorize()
            if (session.transport !== connection || connection.isClosed) throw B2Exception("STALE_EPOCH")
            window.checkHead()
        }

        fun admit() = account.commitFence.admitCommit { connection.admitLegacyCommit(::check) }

        suspend fun rejectIfAffected(peer: String, version: Int, action: String, payload: JSONObject) {
            val inbox = window.prepareLegacy(B2CommitWindow.LegacyInput(peer, version, action, payload), ::check)
                ?: return
            val caller = currentCoroutineContext()
            withContext(kotlinx.coroutines.NonCancellable) {
                var committed = false
                try {
                    db.withTransaction {
                        caller.ensureActive()
                        check()
                        window.check()
                        inbox.commit()
                        caller.ensureActive()
                        admit()
                    }
                    committed = true
                } finally {
                    inbox.finish(committed)
                }
            }
            throw B2Exception("BUSINESS_REJECTED")
        }

        suspend fun <T> commit(block: suspend () -> T): T {
            lateinit var version: B2CommitWindow.Version
            val result = db.withTransaction {
                check()
                window.check()
                val value = block()
                version = window.afterBusinessWrite()
                admit()
                value
            }
            window.committed(version)
            return result
        }
    }

    private fun captureLegacyCommit(session: PhoneSyncSession): LegacyCommit? {
        if (!BuildConfig.B2_ENABLED && session.transport?.guardedLibrarySelected != true) return null
        val transport = session.transport ?: return null
        if (!transport.guardedLibrarySelected) return null
        val capture = captureBinaryWindow ?: return null
        val fence = b2AccountFence() ?: throw B2Exception("ACCOUNT_REQUIRED")
        val owner = currentPhoneUserId() ?: throw B2Exception("ACCOUNT_REQUIRED")
        val (_, authorize) = binaryAuthorization(fence)
        authorize()
        val window = capture(owner) ?: throw B2Exception("ACCOUNT_REQUIRED")
        val db = b2Database() ?: throw B2Exception("LOCAL_IO")
        return LegacyCommit(db, window, fence, session, transport, authorize).also {
            transport.legacyResponseAdmission = it::admit
        }
    }

    private fun binaryAuthorization(fence: B2AccountFence?): Pair<String, () -> Unit> {
        val owner = currentPhoneUserId() ?: throw B2Exception("ACCOUNT_REQUIRED")
        val scope = b2AccountScope().takeIf { it.isNotBlank() } ?: throw B2Exception("ACCOUNT_REQUIRED")
        return scope to {
            fence?.check()
            if (currentPhoneUserId() != owner || b2AccountScope() != scope || !canSyncAccount()) {
                throw B2Exception("AUTH_REVOKED")
            }
        }
    }

    internal suspend fun prepareBinaryRoute(
        requested: B2KindRoute,
        probe: JSONObject,
        device: PhoneBluetoothWatchDevice,
        peerPackages: Map<String, JSONObject> = emptyMap(),
        progress: (String) -> Unit = {}
    ): Pair<B2KindRoute, B2KindSync?> {
        if (requested.isEmpty) return B2KindRoute.legacy to null
        val database = b2Database() ?: throw B2Exception("LOCAL_IO")
        val capabilities = BleSyncCapabilities.read(probe)
        // Check readiness while the library is still read-only. In particular, v1 alias repair can
        // hydrate both old bodies and must run only once the legacy library route has been chosen.
        val candidate = if (requested.hasBinaryLibrary && repository.binaryLibraryNeedsLegacyPreparation(capabilities.books)) {
            requested.withoutLibrary()
        } else requested
        for (route in listOf(candidate, candidate.withoutLibrary(), candidate.assetsOnly()).distinct()) {
            if (route.isEmpty) break
            val runtime = createBinaryRuntime(database, device, capabilities, route, progress)
            try {
                runtime.withDeadline(close = {}) { runtime.prepare(probe, binaryAssetInventory(route), peerPackages) }
                return route to runtime
            } catch (failure: B2Exception) {
                if (failure.code != "LIMIT_EXCEEDED" || route.hasBinaryBooks && !route.hasBinaryLibrary) throw failure
                // v14's library cursor covers the whole library. Keep the affected article/source
                // scope on v1 and retry independent note assets before sending anything on either.
            }
        }
        return B2KindRoute.legacy to null
    }

    private suspend fun createBinaryRuntime(
        db: com.lightningstudio.watchrss.phone.data.db.PhoneCompanionDatabase,
        device: PhoneBluetoothWatchDevice,
        capabilities: BleSyncCapabilities,
        route: B2KindRoute,
        progress: (String) -> Unit
    ): B2KindSync {
        val fence = b2AccountFence()
        val (scope, authorize) = binaryAuthorization(fence)
        val owner = currentPhoneUserId() ?: throw B2Exception("ACCOUNT_REQUIRED")
        authorize()
        val assets = File(appContext.filesDir, "notes/assets")
        val store = B2RoomStore(db)
        val identity = if (route.hasBinaryLibrary) repository.bluetoothIdentityProjection(capabilities.canonicalRssIds, readOnly = true)
            else BluetoothArticleIdentityProjection(emptyList(), emptyMap(), false)
        val business = B2InheritedKinds(db, repository, identity,
            B2NoteAssetBusiness(store, scope, assets, authorize),
            route.receive, capabilities.books || route.hasBinaryBooks, authorize,
            canonicalIds = capabilities.canonicalRssIds,
            books = if (route.hasBinaryBooks) B2BookBusiness(store, scope, requireNotNull(repository.books), authorize) else null)
        val bootCount = try {
            android.provider.Settings.Global.getInt(appContext.contentResolver, android.provider.Settings.Global.BOOT_COUNT, -1)
        } catch (_: SecurityException) {
            -1
        }
        return B2KindSync(store, File(appContext.filesDir, "library-binary-v2"), assets, scope, deviceId,
            device.remoteDeviceId, authorize, progress, route, business,
            retentionGeneration = bootCount.takeIf { it >= 0 }?.let { "boot-$it" },
            accountFence = fence,
            assetFile = ::noteAssetFile,
            captureWindow = captureBinaryWindow?.let { capture ->
                { authorize(); capture(owner) ?: throw B2Exception("ACCOUNT_REQUIRED") }
            },
            onBookIssue = { issue ->
                debugLog.appendEvent("sync.book.isolated", fields = mapOf(
                    "kind" to "book", "bookIdPrefix" to issue.bookIdPrefix, "code" to issue.code))
            })
    }

    private suspend fun b2BuildEligible(): Boolean =
        BuildConfig.B2_ENABLED || withTimeoutOrNull(SESSION_CONFIG_WAIT_MS) {
            val repository = rolloutRepository.await() ?: return@withTimeoutOrNull false
            repository.awaitSessionConfig(waitForRefresh = false)
            repository.b2BuildEligible()
        } == true

    private suspend fun binaryLibraryAvailable(mode: LibrarySyncMode): Boolean =
        mode == LibrarySyncMode.MERGE && b2BuildEligible() && b2Database() != null &&
            (!BuildConfig.SYNC_V2 || currentBinaryScope() != null && b2AccountScope().isNotBlank())

    private suspend fun currentBinaryScope(): String? = withContext(Dispatchers.IO) { binaryWindowKey() }

    private suspend fun syncBinaryKinds(
        device: PhoneBluetoothWatchDevice,
        parent: String,
        recovery: LibraryTransferRecovery,
        route: B2KindRoute,
        runtime: B2KindSync,
        scope: String?
    ): LibrarySyncStats = withTimeout(if(currentCoroutineContext()[BluetoothOperationBudget]?.negotiated==true)
        LIBRARY_FULL_SYNC_TIMEOUT_MS else Long.MAX_VALUE) {
        val telemetry = currentCoroutineContext()[BtSyncSession]
        val authorize = runtime.authorize
        val guarded = BuildConfig.SYNC_V2
        recovery.onDisconnect = { telemetry?.disconnected() }
        var session: PhoneSyncSession? = null
        var probe: JSONObject? = null
        var revocation: java.io.Closeable? = null

        fun closeSession() {
            try {
                session?.close()
            } finally {
                revocation?.close()
                revocation = null
            }
        }

        suspend fun openReady() {
            telemetry?.stage = BtSyncStage.CONNECT
            authorize()
            if (guarded && (scope == null || currentBinaryScope() != scope)) throw B2Exception("AUTH_REVOKED")
            closeSession()
            val opened = try {
                openLibrarySession(device, "$parent-open", false, null)
                    ?: throw LibraryBinaryOpenFailure()
            } catch (failure: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                throw LibraryBinaryOpenFailure(failure)
            } catch (failure: IOException) {
                if (failure is LibraryBinaryOpenFailure || failure is LibraryBluetoothUnavailable ||
                    failure is java.net.ProtocolException || failure is java.nio.file.FileSystemException) throw failure
                throw LibraryBinaryOpenFailure(failure)
            }
            session = opened
            try {
                if (opened.device.remoteDeviceId != device.remoteDeviceId) throw B2Exception("CAPABILITY_MISMATCH")
                val transport = requireNotNull(opened.transport)
                if (!opened.isPersistent || opened.legacyFallback || transport.owner.startsWith("ip:")) {
                    throw B2Exception("CAPABILITY_MISMATCH")
                }
                opened.recoveryGate.tryAcquire()
                revocation = transport.bindBinaryAuthorization(authorize, runtime.accountFence)
                authorize()
                recovery.observe(transport.generation)
                telemetry?.stage = BtSyncStage.READY
                val binding = bindingSnapshot(parent, opened.device.address, opened)
                telemetry?.stage = BtSyncStage.NEGOTIATE
                val offer = if (guarded) guardedLibraryProbe(binding, parent)
                    ?: throw B2Exception("CAPABILITY_MISMATCH") else binding.response
                val available = B2KindRoute.select(offer, route.hasBinaryAssets, route.hasBinaryLibrary,
                    route.hasBinaryBooks, guarded = guarded)
                if (!available.contains(route)) {
                    throw B2Exception("CAPABILITY_MISMATCH")
                }
                telemetry?.stage = BtSyncStage.ACCOUNT
                val ready = confirmBinaryAccount(binding)
                if (guarded && (ready == null || ready.boundUserId != binding.owner || ready.watchDeviceId != device.remoteDeviceId)) {
                    throw B2Exception("AUTH_REVOKED")
                }
                authorize()
                if (guarded && currentBinaryScope() != scope) throw B2Exception("AUTH_REVOKED")
                if (opened.transport !== transport || transport.isClosed) {
                    throw LibraryTransportFailure(transport.generation, java.io.EOFException("B2 account connection closed"))
                }
                probe = offer
            } catch (failure: Throwable) {
                closeSession()
                authorize()
                throw failure
            }
        }

        try {
            while (true) {
                try {
                    return@withTimeout recovery.handoff(::openReady) {
                        val active = requireNotNull(session)
                        val transport = requireNotNull(active.transport)
                        runtime.withDeadline(active::close) {
                            val inventory = binaryAssetInventory(route)
                            val response = requireNotNull(probe)
                            val peerPackages = if (route.hasBinaryBooks && B2BookState.negotiated(response)) {
                                try {
                                    runtime.exchangeBookState(active, parent, QUICK_EXCHANGE_TIMEOUT_MS)
                                } catch (failure: TimeoutCancellationException) {
                                    currentCoroutineContext().ensureActive()
                                    throw LibraryTransportFailure(transport.generation,
                                        java.net.SocketTimeoutException("B2 book state exchange timed out").apply { initCause(failure) })
                                }
                            } else emptyMap()
                            active.client.withBinaryTransport(active, transport.generation) { input, output, close ->
                                scope?.let { B2BodyHandoff.open(appContext.filesDir, it, onDeferredBluetoothBody) }.use { handoff ->
                                    runtime.run(input, output, response, inventory, handoff, peerPackages, close)
                                }
                            }
                        }
                    }
                } catch (failure: B2Exception) {
                    if (failure.code !in setOf("NOT_FOUND", "EXPIRED", "SOURCE_CHANGED", "PLAN_RETIRED", "SEQUENCE_EXHAUSTED")) {
                        throw failure
                    }
                    closeSession()
                    if (failure.code !in setOf("PLAN_RETIRED", "SEQUENCE_EXHAUSTED")) runtime.resetPlan()
                }
            }
        } finally {
            closeSession()
        }
        @Suppress("UNREACHABLE_CODE")
        error("unreachable B2 termination")
    }

    private fun noteAssetFile(key: String): File? {
        val sql = b2Database()?.openHelper?.readableDatabase
        return if (sql == null) NoteAssetFiles.legacy(appContext.filesDir, key)
            else NoteAssetFiles.readable(sql, appContext.filesDir, key)
    }

    private suspend fun noteAssetInventory(
        notes: List<com.lightningstudio.watchrss.phone.data.note.NoteEntity>,
        read: (suspend (String) -> com.lightningstudio.watchrss.phone.data.note.NoteEntity?)? = null
    ): List<NoteAssetInventoryEntry> =
        NoteAssetSyncPayload.inventory(notes, noteRepository::assets, read) { key ->
            noteAssetFile(key)?.let { assetHashes.inventory(it, key) }
        }

    private suspend fun syncNoteAssets(
        localAssets:List<NoteAssetInventoryEntry>,remoteAssets:Map<String,NoteAssetInventoryEntry>,
        deviceAddress:String,parentSessionId:String,syncSession:PhoneSyncSession?,check:()->Unit={}
    ) {
        for(asset in localAssets) {
            if(remoteAssets[asset.storageKey]==asset)continue
            check()
            val file = checkNotNull(noteAssetFile(asset.storageKey)) { "笔记图片已变化，请重试" }
            check(assetHashes.inventory(file,asset.storageKey)==asset) { "笔记图片已变化，请重试" }
            val chunks=((asset.size+NoteAssetSyncPayload.CHUNK_BYTES-1)/NoteAssetSyncPayload.CHUNK_BYTES).toInt().coerceAtLeast(1)
            file.inputStream().buffered().use { input ->
                for(index in 0 until chunks) {
                    if(syncSession==null)delay(READER_RECONNECT_DELAY_MS)
                    check()
                    val response=exchange(NoteAssetSyncPayload.chunk(asset.storageKey,asset.sha256,index,chunks,input.readNoteAssetChunk(NoteAssetSyncPayload.CHUNK_BYTES)),
                        deviceAddress=deviceAddress,sessionId="$parentSessionId-asset-${asset.storageKey}-$index",syncSession=syncSession).response
                    check()
                    requireSuccess(response);require(response.optString("action")==NoteAssetSyncPayload.ACTION) { "手表不支持备忘录图片同步，请升级手表端" }
                    if(response.optBoolean("alreadyPresent"))break
                    currentCoroutineContext()[LibrarySyncRecovery]?.confirmedProgress(
                        "sendImageChunk", "${asset.storageKey}|${asset.sha256}|$index")
                }
            }
        }
    }

    internal suspend fun syncReaderPresets(
        deviceAddress: String,
        parentSessionId: String = BluetoothDebugLog.newSessionId("syncReader"),
        syncSession: PhoneSyncSession? = null,
        binding: BleSyncBindingSnapshot? = null,
        onLocalApplied:(Int)->Unit={},
        onResourceProgress: (completed: Int, total: Int) -> Unit = { _, _ -> }
    ):Boolean {
        val enclosing = currentCoroutineContext()[AccountDataSession]?.session
        if (enclosing == null || (syncSession != null && enclosing !== syncSession)) return withAccountDataSession(deviceAddress, syncSession) { active ->
            syncReaderPresets(active.device.address, parentSessionId, active, null, onLocalApplied, onResourceProgress)
        }
        val readerBinding = bindingSnapshot(parentSessionId,deviceAddress,syncSession,binding)
        val resumeChunks = readerBinding.session?.isPersistent == true &&
            readerBinding.capabilities.legacyChunkResume
        if (readerPresetRepository.exportSnapshot().backgrounds.any {
                !it.deleted && readerPresetRepository.resourceStore.backgroundFile(it.masterFileName) != null
            }) {
            val capabilities = client.capabilitiesFor(deviceAddress)
                ?: throw WatchBackgroundPreparationException("未获取到手表能力，请重新连接手表")
            watchBackgroundTranscoder.prepareAll(capabilities)
        }
        val snapshot = readerPresetRepository.exportSnapshot()
        if (syncSession == null) delay(READER_RECONNECT_DELAY_MS)
        val manifest = exchangeReaderFrame(
            request = ReaderPresetSyncPayload.buildManifest(snapshot, deviceId),
            sessionId = "$parentSessionId-reader-manifest",
            deviceAddress = deviceAddress,
            syncSession = syncSession
        ).response
        requireSuccess(manifest)
        ReaderPresetSyncPayload.mergeManifest(manifest, readerPresetRepository)

        var resourcesToPush = ReaderPresetSyncPayload.missingResources(manifest)
        val resourcesToPull = ReaderPresetSyncPayload.locallyMissing(readerPresetRepository)
        fun describe(rows:List<ResourceDescriptor>)=rows.joinToString(","){"${it.kind}:${it.sha256.take(8)}:${it.byteCount}"}
        debugLog.appendEvent("sync.reader.inventory",parentSessionId,mapOf("phoneMissing" to describe(resourcesToPull),"watchMissing" to describe(resourcesToPush)) + ReaderPresetSyncPayload.backgroundInventory(manifest))
        val totalChunks = (resourcesToPush + resourcesToPull).sumOf { resource ->
            ((resource.byteCount + ReaderPresetSyncPayload.CHUNK_BYTES - 1L) /
                ReaderPresetSyncPayload.CHUNK_BYTES).toInt().coerceAtLeast(1)
        }
        var completedChunks = 0
        onResourceProgress(completedChunks, totalChunks)

        resourcesToPull.forEachIndexed { resourceIndex, resource ->
                check(resourcesToPush.none{it.kind==resource.kind&&it.fileName==resource.fileName&&it.sha256==resource.sha256}) {
                    "两端均缺少${if(resource.kind=="background")"背景原图" else "字体"}（${resource.sha256.take(8)}），请重新导入原文件；资源记录已保留"
                }
                var chunkIndex = if (resumeChunks) ReaderPresetSyncPayload.nextPullIndex(readerPresetRepository, resource) else 0
                completedChunks += chunkIndex
                val firstIndex = chunkIndex
                var complete = false
                while (!complete) {
                    if (syncSession == null) delay(READER_RECONNECT_DELAY_MS)
                    val response = exchangeReaderFrame(
                        request = ReaderPresetSyncPayload.pullRequest(resource, chunkIndex, resumeChunks).apply {
                            if (resumeChunks && chunkIndex == firstIndex) put("verifyVersion",true)
                        },
                        sessionId = "$parentSessionId-reader-pull-$resourceIndex-$chunkIndex",
                        deviceAddress = deviceAddress,
                        syncSession = syncSession
                    ).response
                    requireSuccess(response)
                    if (resumeChunks) require(response.getInt("chunkIndex") == chunkIndex && response.getString("sha256") == resource.sha256)
                    complete = ReaderPresetSyncPayload.applyPulledChunk(
                        response,
                        resource,
                        readerPresetRepository,
                        strict = resumeChunks
                    )
                    if(complete)onLocalApplied(1)
                    currentCoroutineContext()[LibrarySyncRecovery]?.confirmedProgress(
                        "receiveReaderChunk", "${resource.kind}|${resource.fileName}|${resource.sha256}|${response.getInt("chunkIndex")}")
                    chunkIndex += 1
                    completedChunks += 1
                    onResourceProgress(completedChunks.coerceAtMost(totalChunks), totalChunks)
                }
            }
        // Pull a peer's master before trying to push a derived variant that is missing locally.
        // Otherwise two complementary inventories can fail despite holding every required original.
        if(resourcesToPull.any{it.kind=="background"}) {
            val capabilities=client.capabilitiesFor(deviceAddress)
                ?: throw WatchBackgroundPreparationException("未获取到手表能力，请重新连接手表")
            watchBackgroundTranscoder.prepareAll(capabilities)
            val refreshed=exchangeReaderFrame(ReaderPresetSyncPayload.buildManifest(readerPresetRepository.exportSnapshot(),deviceId),"$parentSessionId-reader-recovered-manifest",deviceAddress,syncSession).response
            requireSuccess(refreshed);ReaderPresetSyncPayload.mergeManifest(refreshed,readerPresetRepository)
            resourcesToPush=ReaderPresetSyncPayload.missingResources(refreshed)
        }
        resourcesToPush.forEachIndexed { resourceIndex, resource ->
            val start = if (resumeChunks) {
                val response = exchangeReaderFrame(ReaderPresetSyncPayload.missingChunksRequest(resource),
                    "$parentSessionId-reader-missing-$resourceIndex",deviceAddress,syncSession).response
                requireSuccess(response)
                ReaderPresetSyncPayload.nextPushIndex(response, resource)
            } else 0
            completedChunks += start
            onResourceProgress(completedChunks.coerceAtMost(totalChunks), totalChunks)
            ReaderPresetSyncPayload.sendResourceChunks(readerPresetRepository, resource, start) { frame ->
                    val chunkIndex = frame.getInt("chunkIndex")
                    if (syncSession == null) delay(READER_RECONNECT_DELAY_MS)
                    val ack = exchangeReaderFrame(
                        request = frame.apply { if(resumeChunks)put("supportsLegacyChunkResumeV1",true) },
                        sessionId = "$parentSessionId-reader-push-$resourceIndex-$chunkIndex",
                        deviceAddress = deviceAddress,
                        syncSession = syncSession
                    ).response
                    requireSuccess(ack)
                    require(ack.optBoolean("received")) { "手表未确认收到资源分块" }
                    require(ack.optString("chunkSha256") == frame.optString("chunkSha256")) {
                        "手表资源分块 ACK 校验失败"
                    }
                    if (chunkIndex == frame.optInt("chunkCount") - 1) {
                        require(ack.optBoolean("applied")) { "手表未确认资源完整落盘" }
                    }
                    currentCoroutineContext()[LibrarySyncRecovery]?.confirmedProgress(
                        "sendReaderChunk", "${resource.kind}|${resource.fileName}|${resource.sha256}|$chunkIndex")
                    completedChunks += 1
                    onResourceProgress(completedChunks, totalChunks)
                }
        }

        if(resourcesToPush.isNotEmpty() && binding?.capabilities?.domainFastPath==true) {
            val confirmed=exchangeReaderFrame(ReaderPresetSyncPayload.buildManifest(readerPresetRepository.exportSnapshot(),deviceId),"$parentSessionId-reader-confirm",deviceAddress,syncSession).response
            requireSuccess(confirmed)
            ReaderPresetSyncPayload.mergeManifest(confirmed,readerPresetRepository)
            return ReaderPresetSyncPayload.missingResources(confirmed).isEmpty()
        }
        return resourcesToPush.isEmpty()
    }

    private suspend fun exchangeReaderFrame(
        request: JSONObject,
        sessionId: String,
        deviceAddress: String,
        syncSession: PhoneSyncSession? = null
    ): BluetoothSyncExchange {
        var lastFailure: Throwable? = null
        repeat(READER_EXCHANGE_ATTEMPTS) { attempt ->
            if (attempt > 0) {
                delay(READER_EXCHANGE_RETRY_DELAY_MS)
            }
            val attemptSessionId = if (attempt == 0) sessionId else "$sessionId-retry-$attempt"
            try {
                return exchange(
                    request = request,
                    timeoutMs = READER_EXCHANGE_TIMEOUT_MS,
                    sessionId = attemptSessionId,
                    deviceAddress = deviceAddress,
                    syncSession = syncSession
                )
            } catch (throwable: Throwable) {
                if (throwable is CancellationException || throwable is IllegalArgumentException || isTerminalAccountSyncFailure(throwable)) throw throwable
                if (currentCoroutineContext()[BluetoothOperationBudget]?.negotiated == true && isPhysicalSyncDisconnect(throwable)) throw throwable
                lastFailure = throwable
                debugLog.appendEvent(
                    event = "sync.reader.exchange.retry",
                    sessionId = attemptSessionId,
                    fields = failureFields(throwable) + mapOf(
                        "attempt" to attempt + 1,
                        "maxAttempts" to READER_EXCHANGE_ATTEMPTS
                    ),
                    throwable = throwable
                )
            }
        }
        throw checkNotNull(lastFailure)
    }

    suspend fun updateReaderPresetPreview(
        deviceAddress: String,
        sessionId: String,
        sequence: Long,
        preset: ReaderPreset
    ): String {
        requirePhoneLogin()
        delay(READER_RECONNECT_DELAY_MS)
        val exchange = exchange(
            request = ReaderPresetPreviewPayload.update(sessionId, sequence, preset),
            timeoutMs = PREVIEW_EXCHANGE_TIMEOUT_MS,
            sessionId = "$sessionId-preview-$sequence",
            deviceAddress = deviceAddress
        )
        requireSuccess(exchange.response)
        require(exchange.response.optString("sessionId") == sessionId) {
            "手表预览会话校验失败"
        }
        require(exchange.response.optLong("sequence") == sequence) {
            "手表预览更新序号校验失败"
        }
        return exchange.deviceName
    }

    suspend fun streamReaderPresetPreview(
        deviceAddress: String,
        sessionId: String,
        initialPreset: ReaderPreset,
        updates: ReceiveChannel<ReaderPreset>,
        onConnected: (String) -> Unit,
        onApplied: (Long) -> Unit,
        onStage: (String) -> Unit = {}
    ) {
        withAccountOperation {
        requirePhoneLogin()
        try {
            try {
                streamPreparedReaderPresetPreview(deviceAddress, sessionId, initialPreset, updates, onConnected, onApplied, onStage)
            } catch (failure: WatchAccountSyncRequired) {
                val budget = requireNotNull(currentCoroutineContext()[AccountRepairBudget])
                if (budget.repaired) throw failure
                budget.repaired = true
                streamPreparedReaderPresetPreview(deviceAddress, sessionId, initialPreset, updates, onConnected, onApplied, onStage)
            }
        } catch (failure: Exception) {
            if (isTerminalAccountSyncFailure(failure)) throw failure
            // Preparation can be cancelled before a streaming socket exists. Clear the
            // watch's transfer state as well instead of leaving it until its idle timeout.
            withContext(kotlinx.coroutines.NonCancellable) {
                withTimeoutOrNull(3_000L) {
                    runCatching { stopReaderPresetPreview(deviceAddress, sessionId) }
                }
            }
            throw failure
        }
        }
    }

    private suspend fun streamPreparedReaderPresetPreview(
        deviceAddress: String,
        sessionId: String,
        initialPreset: ReaderPreset,
        updates: ReceiveChannel<ReaderPreset>,
        onConnected: (String) -> Unit,
        onApplied: (Long) -> Unit,
        onStage: (String) -> Unit
    ) {
        var sequence = 0L
        var latestPreset = initialPreset
        var lastSentPreset = initialPreset
        var connected = false
        var lastPresetChangeAt = SystemClock.elapsedRealtime()
        while (true) {
            sequence = syncReaderPreviewResources(deviceAddress, latestPreset, sessionId, onStage, sequence)
            val queued = updates.tryReceive().getOrNull() ?: break
            val resourceChanged = queued.previewResourceSignature() != latestPreset.previewResourceSignature()
            latestPreset = queued
            lastSentPreset = queued
            if (!resourceChanged) break
        }
        onStage("正在连接预览…")
        delay(READER_RECONNECT_DELAY_MS)
        withContext(Dispatchers.IO) {
            client.streamReaderPresetPreview(
                authorizeConnection = { send ->
                    requirePhoneLogin()
                    val probe = send(BluetoothSyncProtocol.withPersistentSessionRequest(LibrarySyncPayload.buildProbeRequest(deviceId)))
                    requireSuccess(probe)
                    require(BluetoothSyncProtocol.acceptsPersistentSession(probe)) { "手表未支持账号预览会话，请升级手表端" }
                    currentPhoneUserId()?.let { requireWatchSyncBinding(probe, it) }
                    prepareAccountGrant(probe.getString("deviceId"), probe, true, send)
                    val request = try { buildAccountSyncRequest(probe.getString("deviceId"), null, "手表") }
                    catch (failure: Throwable) {
                        if (failure is CancellationException || isTerminalAccountSyncFailure(failure)) throw failure
                        if (failure is java.io.IOException && failure.findAccountHttpException() == null) com.lightningstudio.watchrss.phone.account.accountSyncFailureResult(failure).requireReady()
                        throw PhoneAccountSyncFailed(failure)
                    }
                    val response = send(request)
                    requireSuccess(response)
                    AccountSyncPayload.parseResponse(response)
                },
                initialRequest = ReaderPresetPreviewPayload.streamStart(
                    sessionId = sessionId,
                    sequence = sequence,
                    preset = latestPreset
                ),
                deviceAddress = deviceAddress,
                sessionId = "$sessionId-preview-stream",
                nextRequest = {
                    val active = SystemClock.elapsedRealtime() - lastPresetChangeAt <
                        PREVIEW_ACTIVE_TAIL_MS
                    val next = withTimeoutOrNull(
                        if (active) PREVIEW_ACTIVE_FRAME_INTERVAL_MS else PREVIEW_HEARTBEAT_MS
                    ) {
                        updates.receiveCatching()
                    }
                    if (next == null) {
                        sequence += 1L
                        ReaderPresetPreviewPayload.heartbeat(sessionId, sequence)
                    } else {
                        val preset = next.getOrNull()
                        if (preset == null) {
                            ReaderPresetPreviewPayload.stop(sessionId)
                        } else {
                            val resourceChanged =
                                preset.previewResourceSignature() !=
                                    lastSentPreset.previewResourceSignature()
                            latestPreset = preset
                            lastPresetChangeAt = SystemClock.elapsedRealtime()
                            sequence += 1L
                            val nextFrame = if (resourceChanged) {
                                ReaderPresetPreviewPayload.resourceHandoff(
                                    sessionId = sessionId,
                                    sequence = sequence,
                                    preset = latestPreset
                                )
                            } else {
                                ReaderPresetPreviewPayload.delta(
                                    sessionId = sessionId,
                                    sequence = sequence,
                                    previous = lastSentPreset,
                                    current = latestPreset
                                )
                            }
                            lastSentPreset = latestPreset
                            if (
                                nextFrame.optString("phase") ==
                                ReaderPresetPreviewPayload.PHASE_UPDATE &&
                                nextFrame.getJSONObject("changes").length() == 0
                            ) {
                                ReaderPresetPreviewPayload.heartbeat(sessionId, sequence)
                            } else {
                                nextFrame
                            }
                        }
                    }
                },
                onResponse = { deviceName, response ->
                    require(response.optString("sessionId") == sessionId) {
                        "手表预览会话校验失败"
                    }
                    if (!connected) {
                        connected = true
                        onConnected(deviceName)
                    }
                    if (response.optString("phase") == ReaderPresetPreviewPayload.PHASE_UPDATE) {
                        onApplied(response.optLong("sequence"))
                    }
                }
            )
        }
    }

    private suspend fun syncReaderPreviewResources(
        deviceAddress: String,
        preset: ReaderPreset,
        parentSessionId: String,
        onStage: (String) -> Unit,
        startSequence: Long
    ): Long {
        val sequence = java.util.concurrent.atomic.AtomicLong(startSequence)
        val referencedFontIds = buildSet {
            preset.body.fontAssetId?.let(::add)
            ReaderTypographyRole.entries.forEach { role ->
                preset.resolvedStyle(role).fontAssetId?.let(::add)
            }
        }
        val referencedBackgroundIds = buildSet {
            preset.background.assetId?.let(::add)
            preset.background.posterAssetId?.let(::add)
        }
        val resourceTransferStarted =
            referencedFontIds.isNotEmpty() || referencedBackgroundIds.isNotEmpty()
        if (resourceTransferStarted) {
            delay(READER_RECONNECT_DELAY_MS)
            val transferResponse = exchangeReaderFrame(
                request = ReaderPresetPreviewPayload.resourceTransfer(
                    sessionId = parentSessionId,
                    sequence = sequence.get(),
                    preset = preset
                ),
                sessionId = "$parentSessionId-preview-resource-status",
                deviceAddress = deviceAddress
            ).response
            requireSuccess(transferResponse)
        }
        var fullSnapshot = readerPresetRepository.exportSnapshot()
        val backgrounds = fullSnapshot.backgrounds.filter { it.id in referencedBackgroundIds && !it.deleted }
        if (backgrounds.isNotEmpty()) {
            onStage("正在预处理背景…")
            val capabilities = client.capabilitiesFor(deviceAddress)
                ?: throw WatchBackgroundPreparationException("未获取到手表能力，请重新连接手表")
            kotlinx.coroutines.coroutineScope {
                val keepAlive = launch {
                    while (true) {
                        delay(30_000L)
                        val heartbeat = exchangeReaderFrame(
                            request = ReaderPresetPreviewPayload.resourceTransfer(parentSessionId,
                                sequence.incrementAndGet(), preset),
                            sessionId = "$parentSessionId-preview-preparation-keepalive",
                            deviceAddress = deviceAddress
                        ).response
                        requireSuccess(heartbeat)
                    }
                }
                try { backgrounds.forEach { watchBackgroundTranscoder.prepare(it, capabilities) } }
                finally { keepAlive.cancel(); keepAlive.join() }
            }
            fullSnapshot = readerPresetRepository.exportSnapshot()
        }
        onStage("正在传输预览资源…")
        val previewSnapshot = ReaderPresetSnapshot(
            presets = emptyList(),
            fonts = fullSnapshot.fonts.filter { it.id in referencedFontIds && !it.deleted },
            backgrounds = fullSnapshot.backgrounds.filter {
                it.id in referencedBackgroundIds && !it.deleted
            },
            deletions = emptyList()
        )
        if (previewSnapshot.fonts.isEmpty() && previewSnapshot.backgrounds.isEmpty()) {
            return if (resourceTransferStarted) sequence.incrementAndGet() else sequence.get()
        }
        delay(READER_RECONNECT_DELAY_MS)
        val manifest = exchangeReaderFrame(
            request = ReaderPresetSyncPayload.buildManifest(previewSnapshot, deviceId),
            sessionId = "$parentSessionId-preview-resource-manifest",
            deviceAddress = deviceAddress
        ).response
        requireSuccess(manifest)
        val previewFontFiles = previewSnapshot.fonts.mapTo(mutableSetOf()) { it.fileName }
        val previewBackgroundFiles = buildSet {
            previewSnapshot.backgrounds.forEach { background ->
                val variants = runCatching { JSONObject(background.variantsJson) }.getOrNull()
                if (background.kind == ReaderBackgroundType.VIDEO.name) {
                    listOf("watch", "watchPoster").forEach { key ->
                        variants?.optJSONObject(key)?.optString("fileName")
                            ?.takeIf(String::isNotBlank)
                            ?.let(::add)
                    }
                } else {
                    val watchVariant = variants?.optJSONObject("watch")?.optString("fileName")
                        ?.takeIf(String::isNotBlank)
                    add(requireNotNull(watchVariant) { "缺少已预处理的图片版本" })
                }
            }
        }
        val missing = ReaderPresetSyncPayload.missingResources(manifest).filter { resource ->
            (resource.kind == "font" && resource.fileName in previewFontFiles) ||
                (resource.kind in setOf("background", "variant") &&
                    resource.fileName in previewBackgroundFiles)
        }
        val fontResources = missing.filter { it.kind == "font" }
        val backgroundResources = missing.filter { it.kind != "font" }
        pushReaderPreviewResources(
            deviceAddress = deviceAddress,
            parentSessionId = parentSessionId,
            label = "font",
            resources = fontResources
        )
        pushReaderPreviewResources(
            deviceAddress = deviceAddress,
            parentSessionId = parentSessionId,
            label = "background",
            resources = backgroundResources
        )
        return if (resourceTransferStarted) sequence.incrementAndGet() else sequence.get()
    }

    private suspend fun pushReaderPreviewResources(
        deviceAddress: String,
        parentSessionId: String,
        label: String,
        resources: List<ResourceDescriptor>
    ) {
        resources.forEachIndexed { resourceIndex, resource ->
            ReaderPresetSyncPayload.sendResourceChunks(readerPresetRepository, resource) { frame ->
                    val chunkIndex=frame.getInt("chunkIndex")
                    delay(READER_RECONNECT_DELAY_MS)
                    val ack = exchangeReaderFrame(
                        request = frame,
                        sessionId =
                            "$parentSessionId-preview-$label-$resourceIndex-$chunkIndex",
                        deviceAddress = deviceAddress
                    ).response
                    requireSuccess(ack)
                    require(ack.optBoolean("received")) { "手表未确认收到预览资源分块" }
                    require(ack.optString("chunkSha256") == frame.optString("chunkSha256")) {
                        "手表预览资源分块 ACK 校验失败"
                    }
                    if (chunkIndex == frame.optInt("chunkCount") - 1) {
                        require(ack.optBoolean("applied")) { "手表未确认预览资源完整落盘" }
                    }
                }
        }
    }

    suspend fun stopReaderPresetPreview(
        deviceAddress: String,
        sessionId: String
    ) {
        delay(READER_RECONNECT_DELAY_MS)
        val response = exchange(
            request = ReaderPresetPreviewPayload.stop(sessionId),
            timeoutMs = PREVIEW_EXCHANGE_TIMEOUT_MS,
            sessionId = "$sessionId-preview-stop",
            deviceAddress = deviceAddress
        ).response
        requireSuccess(response)
    }

    internal suspend fun syncLlmTokenUsage(
        device: PhoneBluetoothWatchDevice,
        reusableSession: PhoneSyncSession? = null,
        binding: BleSyncBindingSnapshot? = null
    ): PhoneBluetoothSyncResult {
        val enclosing = currentCoroutineContext()[AccountDataSession]?.session
        if (enclosing == null || (reusableSession != null && enclosing !== reusableSession)) return withAccountDataSession(device.address, reusableSession) { active ->
            syncLlmTokenUsage(active.device, active, null)
        }
        val sessionId = BluetoothDebugLog.newSessionId("syncLlmTokenUsage")
        debugLog.appendEvent(
            event = "sync.llmTokenUsage.start",
            sessionId = sessionId,
            fields = mapOf("targetAddress" to device.address)
        )
        return runCatching {
            val activeBinding=bindingSnapshot(sessionId,device.address,reusableSession,binding)
            val peer="${activeBinding.owner.orEmpty()}:${device.remoteDeviceId.ifBlank { device.address }}"
            var recordsCount=0;var deviceName=device.name
            do {
                val cursor=if(activeBinding.capabilities.tokenCursor)llmTokenUsageRepository.cursor(peer)else null
                val request=JSONObject().put("version",1).put("action",BluetoothSyncProtocol.ACTION_SYNC_LLM_TOKEN_USAGE).put("limit",200)
                if(activeBinding.capabilities.tokenCursor) {
                    request.put("afterId",cursor?.afterId?:0L)
                    cursor?.let { request.put("usageEpoch",it.usageEpoch) }
                }
                val response=exchange(request,deviceAddress=device.address,sessionId=sessionId,timeoutMs=60_000L,syncSession=reusableSession)
                requireSuccess(response.response);deviceName=response.deviceName
                require(response.response.optString("action")==BluetoothSyncProtocol.ACTION_SYNC_LLM_TOKEN_USAGE) { "手表词元用量响应无效" }
                val records=response.response.getJSONArray("records")
                recordsCount+=records.length()
                if(activeBinding.capabilities.tokenCursor)llmTokenUsageRepository.applyIncremental(peer,response.response)
                else llmTokenUsageRepository.replaceRecords((0 until records.length()).map { records.getJSONObject(it) })
                val more=activeBinding.capabilities.tokenCursor && response.response.getBoolean("hasMore")
            } while(more)
            debugLog.appendEvent(
                event = "sync.llmTokenUsage.complete",
                sessionId = sessionId,
                fields = mapOf(
                    "device" to deviceName,
                    "records" to recordsCount
                )
            )
            PhoneBluetoothSyncResult(
                deviceName = deviceName,
                importedCount = recordsCount
            )
        }.onFailure { throwable ->
            debugLog.appendEvent(
                event = "sync.llmTokenUsage.failed",
                sessionId = sessionId,
                fields = failureFields(throwable),
                throwable = throwable
            )
        }.getOrThrow()
    }

    private suspend fun exchange(
        request: JSONObject,
        timeoutMs: Long = QUICK_EXCHANGE_TIMEOUT_MS,
        sessionId: String,
        deviceAddress: String? = null,
        syncSession: PhoneSyncSession? = null,
        readInitialMs: Long? = null
    ): BluetoothSyncExchange {
        val dataAction = request.optString("action") in setOf("remoteInput", "pullSavedItems", "syncReader", "previewReader", "syncNotes", "syncNoteAsset", "syncBooks", "syncLlmTokenUsage", "clearLibrary")
        if (dataAction && currentCoroutineContext()[AccountDataSession] == null) return withAccountDataSession(deviceAddress, syncSession, request.optString("action") == "clearLibrary") { active ->
            exchange(request, timeoutMs, sessionId, active.device.address, active, readInitialMs)
        }
        val activeSession = syncSession ?: currentCoroutineContext()[AccountDataSession]?.session
        val binaryTransport = activeSession?.transport?.takeIf { it.binaryAuthorization != null }
        return try {
            withTimeout(timeoutMs) {
                withContext(Dispatchers.IO) {
                    activeSession?.exchange(request, sessionId, readInitialMs) ?: client.exchange(
                        request = request,
                        deviceAddress = deviceAddress,
                        sessionId = sessionId
                    )
                }
            }
        } catch (exception: TimeoutCancellationException) {
            if (binaryTransport != null) {
                currentCoroutineContext().ensureActive()
                throw LibraryTransportFailure(binaryTransport.generation,
                    java.net.SocketTimeoutException("B2 account exchange timed out").apply { initCause(exception) })
            }
            debugLog.appendEvent(
                event = "sync.exchange.timeout",
                sessionId = sessionId,
                fields = mapOf("timeoutMs" to timeoutMs),
                throwable = exception
            )
            throw IllegalStateException(
                "蓝牙同步超时，请确认手表端应用已打开并保持亮屏后重试",
                exception
            )
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun exchangeLibrary(
        timeoutMs: Long,
        cursorRequest: JSONObject,
        buildManifestRequest: suspend (String, JSONObject?) -> JSONObject,
        buildArticleRequests: suspend (JSONObject, Boolean) -> List<JSONObject>,
        deviceAddress: String? = null,
        syncSession: PhoneSyncSession? = null,
        onProgress: (PhoneBluetoothSyncProgress) -> Unit,
        sessionId: String,
        checkpointExchange: LibraryArticleCheckpointExchange? = null,
        applyResponse: suspend (BluetoothLibrarySyncExchange) -> Unit
    ): BluetoothLibrarySyncExchange {
        return try {
            withTimeout(timeoutMs) {
                withContext(Dispatchers.IO + (checkpointExchange ?: kotlin.coroutines.EmptyCoroutineContext)) {
                    syncSession?.exchangeLibrary(
                        cursorRequest = cursorRequest,
                        buildManifestRequest = buildManifestRequest,
                        buildArticleRequests = buildArticleRequests,
                        sessionId = sessionId,
                        onProgress = onProgress,
                        applyResponse = applyResponse
                    ) ?: client.exchangeLibrary(
                        cursorRequest = cursorRequest,
                        buildManifestRequest = buildManifestRequest,
                        buildArticleRequests = buildArticleRequests,
                        deviceAddress = deviceAddress,
                        sessionId = sessionId,
                        onProgress = onProgress,
                        applyResponse = applyResponse
                    )
                }
            }
        } catch (exception: TimeoutCancellationException) {
            debugLog.appendEvent(
                event = "sync.library.timeout",
                sessionId = sessionId,
                fields = mapOf("timeoutMs" to timeoutMs),
                throwable = exception
            )
            throw IllegalStateException(
                "蓝牙同步超时，请确认手表端应用已打开并保持亮屏后重试",
                exception
            )
        }
    }

    private fun requireSuccess(response: JSONObject) {
        requireAccountAccepted(response)
        require(response.optBoolean("success") && !response.optBoolean("fatalSession", false)) {
            watchBluetoothFailureMessage(response)
        }
    }

    private fun failureFields(throwable: Throwable): Map<String, Any?> {
        return mapOf(
            "errorClass" to throwable::class.java.name,
            "message" to throwable.message.orEmpty(),
            "errorCode" to throwable.accountHttpErrorCode()
        )
    }

    private fun reportProgress(
        onProgress: (PhoneBluetoothSyncProgress) -> Unit,
        stage: PhoneBluetoothSyncStage,
        percent: Int
    ) {
        onProgress(PhoneBluetoothSyncProgress(stage, percent.coerceIn(0, 100)))
    }

    private fun mergeBodyRequests(
        defaultRequests: List<ArticleBodyRequest>,
        forcedRequests: List<ArticleBodyRequest>
    ): List<ArticleBodyRequest> {
        if (forcedRequests.isEmpty()) return defaultRequests
        val byId = linkedMapOf<String, ArticleBodyRequest>()
        defaultRequests.forEach { request ->
            byId[request.articleId] = request
        }
        forcedRequests.forEach { request ->
            byId[request.articleId] = request
        }
        return byId.values.toList()
    }

    companion object {
        private const val CLEAR_LIBRARY_TIMEOUT_MS = 75_000L
        private const val QUICK_EXCHANGE_TIMEOUT_MS = 30_000L
        // Allow the initial exchange plus the single supported recovery attempt.
        private const val LIBRARY_SYNC_TIMEOUT_MS =
            BluetoothSyncProtocol.PERSISTENT_SESSION_IDLE_TIMEOUT_MS * 2
        // A real 5,378-chapter authoritative transfer delivered all 134 body
        // frames just before the 30-minute deadline, leaving no time to apply.
        private const val LIBRARY_FULL_SYNC_TIMEOUT_MS = 60 * 60 * 1_000L
        private const val READER_EXCHANGE_TIMEOUT_MS = 90_000L
        private const val READER_RECONNECT_DELAY_MS = 180L
        private const val READER_EXCHANGE_RETRY_DELAY_MS = 700L
        private const val READER_EXCHANGE_ATTEMPTS = 3
        private const val PREVIEW_EXCHANGE_TIMEOUT_MS = 15_000L
        private const val PREVIEW_HEARTBEAT_MS = 10_000L
        // Aim slightly above 30 Hz so RFCOMM write overhead does not pull the stream below it.
        private const val PREVIEW_ACTIVE_FRAME_INTERVAL_MS = 30L
        private const val PREVIEW_ACTIVE_TAIL_MS = 250L
    }
}

internal class WatchDebugLogForegroundRestricted :
    IllegalStateException("请在手表上打开蓝牙连接页，然后重试收集手表日志。")

internal fun watchDebugLogForegroundRestricted(response: JSONObject): Boolean {
    if (response.optBoolean("success")) return false
    val code = response.optString("errorCode").ifBlank { response.optString("error") }
    return code == "foreground_restricted" || code == "foreground_required" ||
        response.optString("message").contains("当前前台自动同步不支持此操作")
}

internal fun JSONObject.isArticleMetadataMismatch(): Boolean =
    opt("errorCode") == "library_exchange_failed" && opt("reason") == "article_metadata_mismatch"

internal fun watchBluetoothFailureMessage(response: JSONObject): String {
    val code = response.optString("error").ifBlank { response.optString("errorCode") }
    if (code == "library_owner_mismatch" || response.optString("errorCode") == "library_owner_mismatch")
        return requireNotNull(watchAccountConflictMessage("library_owner_mismatch"))
    if (response.isArticleMetadataMismatch())
        return "文章清单与正文信息不一致，请更新手机端后重新同步。"
    if (response.opt("action") == "syncBooks") {
        return if (response.opt("reason") == "book_conflict")
            "书籍记录有冲突，已保留两端数据。请核对书籍版本。"
        else "手表未确认书籍同步，请核对两端的书籍记录。"
    }
    if (response.optBoolean("fatalSession", false) || code == "library_exchange_failed") {
        return "手表资料库同步失败，可直接点“同步”重试。"
    }
    return watchAccountConflictMessage(code) ?: response.optString("message").ifBlank { "手表返回蓝牙同步失败" }
}

internal fun PhoneBluetoothSyncResult.hasActualLibraryChanges():Boolean =
    (libraryStats?.merged?:0)>0 || (libraryStats?.sourcesMerged?:0)>0 ||
        (noteStats?.appliedOnPhone?:0)>0 || (noteStats?.appliedOnWatch?:0)>0

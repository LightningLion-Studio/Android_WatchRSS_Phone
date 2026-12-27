package com.lightningstudio.watchrss.phone.cloud

import com.lightningstudio.watchrss.phone.pairing.*
import com.lightningstudio.watchrss.phone.data.local.CloudExportFileWitness
import androidx.room.withTransaction
import com.lightningstudio.watchrss.phone.syncv2.SyncV2CloudError
import com.lightningstudio.watchrss.phone.syncv2.SyncV2NoteAssetNames
import com.lightningstudio.watchrss.phone.syncv2.SyncV2RejectedChoiceObjects
import com.lightningstudio.watchrss.phone.syncv2.SyncV2RoundBudget
import com.lightningstudio.watchrss.phone.syncv2.SyncV2PhoneProduct
import com.lightningstudio.watchrss.phone.network.CloudHttpDeadline
import com.lightningstudio.watchrss.phone.network.LogoutHttpTimeout
import com.lightningstudio.watchrss.phone.syncv3.SyncV3DualTrack
import com.lightningstudio.watchrss.phone.syncv3.SyncV3HttpError
import com.lightningstudio.watchrss.phone.syncv3.SyncV3Migration
import com.lightningstudio.watchrss.phone.syncv3.SyncV3PhoneRuntime
import com.lightningstudio.watchrss.phone.syncv3.SyncV3PendingReason
import com.lightningstudio.watchrss.phone.syncv3.SyncV3RepackWorker
import com.lightningstudio.watchrss.phone.syncv3.SyncV3Track
import com.lightningstudio.watchrss.phone.syncv3.hasPendingSyncV3NoteRecovery
import com.lightningstudio.watchrss.phone.syncv3.syncV3Track
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.sync.withPermit

import android.content.Context
import com.lightningstudio.watchrss.phone.data.storage.TransferTemporaryFiles
import java.time.Instant
import android.os.Build
import com.lightningstudio.watchrss.phone.account.PhoneAccountRepository
import com.lightningstudio.watchrss.phone.account.PhoneAccountSession
import com.lightningstudio.watchrss.phone.account.PhoneAccountTemporarilyUnavailable
import com.lightningstudio.watchrss.phone.account.PhoneDeviceVerificationRequired
import com.lightningstudio.watchrss.phone.connection.bluetooth.PhoneLoginRequired
import com.lightningstudio.watchrss.phone.data.backup.CloudRestoreWarning
import com.lightningstudio.watchrss.phone.data.backup.BackupImportMode
import com.lightningstudio.watchrss.phone.data.backup.WatchRssBackupService
import com.lightningstudio.watchrss.phone.data.note.NoteCloudStateCodec
import com.lightningstudio.watchrss.phone.data.note.NoteImportExportService
import com.lightningstudio.watchrss.phone.data.note.NoteRepository
import com.lightningstudio.watchrss.phone.data.repo.PhoneCompanionRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.security.SecureRandom
import org.json.JSONObject
import org.json.JSONArray

enum class CloudSyncPhase {
    IDLE,
    BLOCKED,
    PAUSED,
    CHECKING,
    NEEDS_RECOVERY,
    WAITING_FOR_WIFI,
    DOWNLOADING,
    MERGING,
    UPLOADING,
    COMPLETE,
    ERROR
}

data class PhoneCloudSyncState(
    val phase: CloudSyncPhase = CloudSyncPhase.IDLE,
    val message: String = "",
    val member: CloudMemberState? = null,
    val uploadedBytes: Long = 0,
    val downloadedBytes: Long = 0,
    val lastCompletedAt: Long = 0,
    val pendingSnapshotUntil: Long = 0,
    val errorCode:String? = null
)

data class PhoneCloudSyncResult(
    val uploadedBytes: Long,
    val downloadedBytes: Long,
    val snapshotsApplied: Int,
    val snapshotUploaded: Boolean,
    val pendingArticleStates: Int,
    val outcome: PhoneCloudSyncState? = null
) {
    val completed: Boolean get() = outcome?.phase == CloudSyncPhase.COMPLETE
}

data class CloudTransferEstimate(
    val uploadBytes: Long,
    val downloadBytes: Long
)

class PhoneCloudSyncService(
    context: Context,
    private val accountRepository: PhoneAccountRepository,
    private val backupService: WatchRssBackupService,
    private val repository: PhoneCompanionRepository,
    private val noteRepository: NoteRepository,
    private val deviceId: String,
    private val client: PhoneCloudClient,
    private val keyManager: CloudKeyManager = CloudKeyManager(context),
    val settings: PhoneCloudStateStore = PhoneCloudStateStore(context),
    private val cache: CloudLocalCache = CloudLocalCache(context),
    private val uploader: SupabaseTusUploader = SupabaseTusUploader(context),
    private val networkGate: CloudNetworkGate = CloudNetworkGate(context),
    private val rssInventoryPreferences: CloudRssInventoryPreferences =
        CloudRssInventoryPreferences(context),
    private val codec: CloudSnapshotCodec = CloudSnapshotCodec(),
    private val legacyDeviceId: String? = null,
    private val formatWritePolicy:CloudFormatWritePolicy = CloudFormatWritePolicy(),
    private val migrationWorkerTrust:CloudWorkerTrust = CloudWorkerTrust.bundled,
    private val migrationPreferences:CloudMigrationPreferences = CloudMigrationPreferences(context),
    private val syncV2Database:(()->com.lightningstudio.watchrss.phone.data.db.PhoneCompanionDatabase)?=null,
    private val syncV2RoundTimeoutMillis: Long = SYNC_V2_ROUND_TIMEOUT_MS,
    private val cloudEntryEnabled: () -> Boolean = { true },
    private val cloudResetAllowed: () -> Boolean = { true },
    private val syncV3MigrationEnabled: () -> Boolean = { false }
) {
    private val appContext = context.applicationContext
    private val traceLog = com.lightningstudio.watchrss.phone.data.log.BluetoothDebugLog(context.applicationContext)
    private val debugTrace = java.io.File(context.cacheDir, "cloud-sync-debug.trace")
    private fun traceSync(stage: String) {
        val safe = safeCloudTrace(stage)
        runCatching {
            if (debugTrace.length() > 65536) debugTrace.writeText("")
            debugTrace.appendText("${System.currentTimeMillis()} $safe\n")
            android.util.Log.i("WatchRSSCloud", safe)
            traceLog.appendEvent("cloud.sync",fields=mapOf("stage" to safe))
        }
    }
    private val recordStore = PhoneCloudRecordStore(context.applicationContext)
    private val _formatStatus=MutableStateFlow(CloudFormatStatus())
    val formatStatus:kotlinx.coroutines.flow.StateFlow<CloudFormatStatus> = _formatStatus
    private fun observeFormat(session:PhoneAccountSession,manifest:CloudSnapshotManifest) {
        val scope=client.scopeId(session)
        recordStore.saveDocument(scope,"snapshot:${manifest.snapshotId}","0",manifest.toRawString(),manifest.access)
        manifest.objects.forEach {recordStore.saveDocument(scope,"object:${manifest.snapshotId}:${it.name}","0",it.toRawString(),it.access)}
        _formatStatus.value=recordStore.formatStatus(scope)
        manifest.requireReadable()
    }
    private fun pendingFormat(session:PhoneAccountSession,id:String) {
        recordStore.pending(client.scopeId(session),id,"local-edit-preserved")
        _formatStatus.value=recordStore.formatStatus(client.scopeId(session))
    }
    private val recordSync = PhoneCloudRecordSync(client, recordStore,
        backupService::cloudRecordPages, { session, kind, value ->
            if (kind != "rss-state") backupService.applyCloudRecord(kind, value) { checkApprovalOwner(session) }
        },
        keyManager::currentKeyVersion, keyManager::getAccountKey, ::checkApprovalOwner,
        anchorVersion = { trustedBootstrap?.keyCommitments?.minOfOrNull { it.keyVersion } ?: error("缺少锚定密钥") },
        refreshKeys = { session -> validatedBootstrap(session) },
        keepArticle = backupService::keepCloudArticle,
        canonicalArticleId = backupService::canonicalCloudArticleId,
        bookForArticle = backupService::bookRecordForLegacyArticle,
        onHash = { backupService.cloudWork.recordHashes++ },
        afterPull = { session -> backupService.applyRssInteractions(recordStore.rssStates(client.scopeId(session))) { checkApprovalOwner(session) } })
    private val noteTransfer = NoteImportExportService(context, noteRepository)
    private val syncMutex = CloudSyncSingleFlight()
    private var legacyFenceScope: String? = null
    private val _state = MutableStateFlow(PhoneCloudSyncState())
    val state: StateFlow<PhoneCloudSyncState> = _state
    private val syncStateLock = accountRepository.cloudSessionLock
    @Volatile private var accountGeneration = 0L
    private val operationGeneration = ThreadLocal<Long>()
    private val releasingCloudAuthorization = ThreadLocal<Boolean>()

    private fun updateSyncState(change: (PhoneCloudSyncState) -> PhoneCloudSyncState) {
        synchronized(syncStateLock) {
            val generation = operationGeneration.get()
            if (!accountRepository.cloudSessionChanging && (generation == null || generation == accountGeneration)) {
                _state.value = change(_state.value)
            }
        }
    }

    private val cloudActivationChanges = MutableStateFlow(0L)
    internal val cloudEntryChanges = combine(keyManager.changes, cloudActivationChanges) { key, activation -> key + activation }
    private val pairingEpochState = MutableStateFlow<String?>(null)
    val pairingChanges: kotlinx.coroutines.flow.Flow<Unit> = merge(keyManager.changes.map { Unit }, pairingEpochState.map { Unit })
    fun pairingEpoch(): String? = accountRepository.session.value?.let { client.knownEpoch(it) }
    val pairingBackendBaseUrl: String get() = client.backendBaseUrl
    @Volatile private var trustedBootstrap: CloudBootstrap? = null
    private val syncV2Product by lazy {
        SyncV2PhoneProduct(appContext,{requireNotNull(syncV2Database).invoke()},keyManager,
            current={
                val authentication=accountRepository.cloudAuthentication()
                val session=authentication.session
                val bootstrap=trustedBootstrap
                val generation= session?.let{client.knownContentGeneration(it)}
                if(session==null || accountRepository.cloudSessionChanging || !session.isUsableForAuthentication || bootstrap==null || generation==null ||
                    cloudResetPaused(session) && initializingCloudReset != (session.userId to bootstrap.libraryEpoch))null
                else client.syncV2Account(session,bootstrap.libraryEpoch,generation).copy(sessionGeneration=authentication.generation,
                    resetScope=bootstrap.syncV2ResetScope?.let(com.lightningstudio.watchrss.phone.syncv2.SyncV2Codec::scope))
            },
            verifyKeys={account,keys->val bootstrap=trustedBootstrap?:error("authentication_required")
                CloudKeyTrust.validate(account.userId,bootstrap.libraryEpoch,bootstrap.keyVersionFloor,bootstrap.keyCommitments,keys)},
            approved={id->val session=accountRepository.session.value;val bootstrap=trustedBootstrap
                session!=null && bootstrap!=null && bootstrap.devices.any{it.deviceId==id && it.revokedAt==null && deviceAuthenticated(session,bootstrap,it)}},
            onAuthenticationResponse=accountRepository::recordAuthenticationResponse,
            cloudResetSupported=true,
            onCloudReset={ owner, upgrade ->
                accountRepository.session.value?.takeIf { it.userId == owner && !accountRepository.cloudSessionChanging }
                    ?.let { stopForCloudReset(it, upgrade) }
            })
    }
    internal val usesSyncV2 get() = syncV2Database != null && syncV2Product.productEnabled
    internal val syncV2UiPort get()=syncV2Product.uiPort
    internal fun syncV2BookRollbackWindow() = syncV2Product.legacyRollbackWindow()
    internal fun syncV2BinaryWindowKey() = syncV2Product.binaryWindowKey()
    internal fun captureSyncV2BluetoothWindow(owner: String) = syncV2Product.captureBluetoothWindow(owner)
    internal fun captureSyncV2Legacy(peer:String,version:Int,cursor:String,payload:JSONObject)=syncV2Product.captureLegacyMetadata(peer,version,cursor,payload)

    @Volatile private var initializingCloudReset: Pair<String, String>? = null
    private val resetConfirmationMutex = Mutex()
    private val approvalMutex = Mutex()
    private var pendingSetup: RecoveryKeySetup? = null
    private var pendingSetupOwner: String? = null
    private var pendingSetupEpoch: String? = null
    private var pendingRotation: RecoveryKeySetup? = null
    private var pendingRotationOwner: String? = null
    private var pendingRotationEpoch: String? = null
    private fun migrationContext():CloudMigrationContext {
        val session=requireSession()
        return CloudMigrationContext(client.scopeId(session),session.userId,deviceId,client.epoch(session),requireNotNull(client.knownContentGeneration(session)))
    }
    private val _migrationState=MutableStateFlow(CloudMigrationUiState("unavailable",errorCode="migration_feature_disabled"))
    val formatMigrationState:StateFlow<CloudMigrationUiState> = _migrationState
    private var currentMigration:Pair<CloudMigrationContext,CloudMigrationInitiator>?=null
    val formatMigration:CloudMigrationInitiator get() = synchronized(this) {
        val frozen=migrationContext()
        currentMigration?.takeIf{it.first==frozen}?.let{return@synchronized it.second}
        fun fence() { require(migrationContext()==frozen) { "migration_scope_changed" };checkApprovalOwner(requireSession()) }
        val initiator=CloudMigrationInitiator(::migrationContext,PhoneCloudMigrationApi(client,::requireSession,::fence),migrationPreferences,migrationWorkerTrust,
            inputKey={ input -> fence();requireNotNull(keyManager.getAccountKey(frozen.userId,input.keyVersion)) },
            publisher=object:CloudMigrationPublisher {
                override suspend fun retryPublication(draft:CloudMigrationDraft,intent:JSONObject) = retryMigrationPublication(draft,intent)
                override suspend fun publish(draft:CloudMigrationDraft,jobId:String,receiptHash:String,batchId:String,outputs:List<CloudMigrationOutput>,root:ByteArray,validation:JSONObject,beforeComplete:(String,JSONObject)->Unit):String? =
                    publishMigration(draft,jobId,receiptHash,batchId,outputs,root,validation,beforeComplete)
            },policy=formatWritePolicy,stateOverride=_migrationState,observer=CloudMigrationObserver { event ->
                traceLog.appendEvent("cloud.r48",fields=event.fields())
                android.util.Log.i("WatchRSSCloudR48",org.json.JSONObject(event.fields()).toString())
            })
        currentMigration=frozen to initiator
        initiator
    }

    /** UI supplies only selected authenticated logical names, never arbitrary descriptors or keys. */
    suspend fun prepareFormatMigration(snapshotId:String,names:Set<String>,transform:JSONObject,mode:String="sample"):CloudMigrationDraft = withContext(Dispatchers.IO) {
        val session=requireSession();val bootstrap=validatedBootstrap(session);checkCloudEpoch(session,bootstrap.libraryEpoch)
        val frozen=migrationContext()
        fun fence() { require(migrationContext()==frozen) { "migration_scope_changed" };checkApprovalOwner(session) }
        fence()
        val remote=client.snapshot(session,snapshotId);fence()
        val encrypted=client.download(remote.manifestSignedUrl,remote.head.manifestSizeBytes,remote.head.manifestSha256);fence()
        val key=requireNotNull(keyManager.getAccountKey(session.userId,remote.head.keyVersion))
        try {
            val manifest=CloudSnapshotReuse.authenticate(codec,key,remote.head,encrypted)
            manifest.requireReadable()
            val owner=CloudSnapshotReuse.Owner(deviceId,session.userId,bootstrap.libraryEpoch,client.scopeId(session),frozen.generation)
            val rejection=if(manifest.sourceDeviceId!=deviceId)"migration_foreign_head" else if(!owner.current(manifest))"migration_ownership_upgrade_required" else null
            if(rejection!=null) {
                _migrationState.value=CloudMigrationUiState("unavailable",errorCode=rejection,retryable=false)
                throw IllegalArgumentException(rejection)
            }
            require(names.isNotEmpty() && names.all{n->manifest.objects.any{it.name==n}})
            val selected=manifest.objects.filter{it.name in names}
            require(selected.sumOf{it.chunks.sumOf{c->c.ciphertextBytes.toLong()}}<=8_388_608) { "migration_not_suitable" }
            cache.storeManifest(client.scopeId(session),snapshotId,encrypted,markAsLocalHead=false)
            val inputs=selected.map { descriptor ->
                require(descriptor.access==CloudFormatAccess.WRITABLE && descriptor.entryRef==null && descriptor.originalBytes<=8_388_608)
                val type=when {
                    descriptor.name.startsWith("private/articles/") -> "private-article-body"
                    descriptor.privateBook!=null -> "private-book"
                    descriptor.privateArticle!=null && descriptor.name.startsWith("reader/") -> "private-article-body"
                    else -> error("migration_not_suitable") // Unknown app_meta/Cookie scope is never granted.
                }
                val bytes=materializeObject(session,key,manifest,descriptor,listOf(remote.head));fence()
                if(descriptor.name.startsWith("private/articles/")) {
                    val index=manifest.objects.single{it.name==CloudPrivateOverlay.NAME}
                    val entry=CloudPrivateOverlay.decode(materializeObject(session,key,manifest,index,listOf(remote.head))).single{it.objectName==descriptor.name}
                    backupService.validatePrivateOverlayArticle(bytes,entry.id)
                }
                val categories=if(type=="private-book")setOf("book-original","book-directory")else if(descriptor.name.endsWith(".wrss"))setOf("article-metadata","article-txt","article-html")else setOf("article-txt")
                CloudMigrationInput(snapshotId,remote.head.manifestSha256,descriptor,CloudSnapshotCodec.sha256(bytes),type,categories,true,remote.head.keyVersion)
            }
            fence()
            CloudMigrationPlanBuilder.create(frozen.userId,frozen.installationId,frozen.epoch,frozen.generation,transform,inputs,System.currentTimeMillis(),mode)
        } finally {key.fill(0)}
    }

    private suspend fun publishMigration(draft:CloudMigrationDraft,jobId:String,receiptHash:String,batchId:String,outputs:List<CloudMigrationOutput>,root:ByteArray,validation:JSONObject,beforeComplete:(String,JSONObject)->Unit):String? = syncMutex.withLock {
        settings.invalidateCycleCheckpoint()
        val session=requireSession();val bootstrap=validatedBootstrap(session)
        require(migrationContext().let{it.userId==draft.plan.getString("userId")&&it.epoch==draft.plan.getString("libraryEpoch")&&it.generation==draft.plan.getString("contentGeneration")})
        require(formatWritePolicy.canMigrate(client.formatCapabilities(session))) { "migration_feature_disabled" }
        val keyVersion=keyManager.currentKeyVersion(session.userId);val key=requireNotNull(keyManager.getAccountKey(session.userId,keyVersion))
        try {
            val heads=client.snapshotHeads(session)
            val manifests=heads.filter{it.keyVersion==keyVersion && !it.sourceDeviceId.startsWith("reader-migration-")}.map { head ->
                val download=client.snapshot(session,head.id,manifestOnly=true);validateCloudManifestHeadIdentity(head,download.head)
                val bytes=client.download(download.manifestSignedUrl,head.manifestSizeBytes,head.manifestSha256)
                CloudSnapshotReuse.authenticate(codec,key,head,bytes)
            }
            val owner=CloudSnapshotReuse.Owner(deviceId,session.userId,bootstrap.libraryEpoch,client.scopeId(session),requireNotNull(client.knownContentGeneration(session)))
            val ownManifests=manifests.filter(owner::current)
            val base=ownManifests.firstOrNull() ?: throw CloudMigrationPublicationObsolete()
            CloudSnapshotReuse.requireOwnPublicationWritable(base)
            // A concurrent own head holding a different descriptor wins. Never flatten newer user work.
            val eligible=outputs.filter { output -> ownManifests.flatMap{it.objects}.filter{it.name==output.input.descriptor.name}.all{it.toRawString()==output.input.descriptor.toRawString()} }
            val rebased=CloudMigrationResult.rebase(base,eligible,key,root,draft.plan.getString("planId"))
            val changed=rebased.filterIndexed{index,d->d.toRawString()!=base.objects[index].toRawString()}
            if(changed.isEmpty())throw CloudMigrationPublicationObsolete()
            if(changed.size!=outputs.size && validation.getString("mode")!="full")throw CloudMigrationPublicationObsolete()
            val actualValidation=if(changed.size==outputs.size)validation else JSONObject().put("mode","full").put("verifiedObjects",changed.size).put("totalObjects",changed.size)
            val carried=CloudSnapshotReuse.preserveObjects(ownManifests,changed.map{it.name}.toSet(),changed,owner)
            val snapshot=codec.create(key,keyVersion,deviceId,settings.nextSequence(bootstrap.devices.firstOrNull{it.deviceId==deviceId}?.lastSequence ?: 0),emptyList(),
                parentHeads=heads.associate{it.sourceDeviceId to it.id},observedHeads=heads.associate{it.sourceDeviceId to it.deviceSequence},previousManifest=base,
                carryForwardObjects=carried,snapshotSettings=base.settings)
            val migration=JSONObject().put("jobId",jobId).put("planHash",draft.planHash).put("batchId",batchId).put("receiptSha256",receiptHash)
                .put("outputCiphertextSha256s",JSONArray(changed.flatMap{it.chunks}.map{it.ciphertextSha256}.distinct().sorted())).put("validation",actualValidation)
            checkCloudEpoch(session,bootstrap.libraryEpoch)
            val reservation=client.reserveSnapshot(session,snapshot,settings.retentionDays,bootstrap.libraryEpoch,migration)
            require(reservation.missingObjects.all{it.kind=="manifest"}) { "migration_candidate_missing" }
            for(target in reservation.missingObjects) {
                val fresh=client.refreshUpload(session,target,bootstrap.libraryEpoch)
                if(!fresh.alreadyUploaded)client.uploadCiphertext(session,fresh,snapshot.encryptedManifest,bootstrap.libraryEpoch)
            }
            checkCloudEpoch(session,bootstrap.libraryEpoch)
            require(formatWritePolicy.canMigrate(client.formatCapabilities(session))) { "migration_feature_disabled" }
            cache.storeManifest(client.scopeId(session),snapshot.manifest.snapshotId,snapshot.encryptedManifest,markAsLocalHead=false)
            beforeComplete(snapshot.manifest.snapshotId,migration)
            client.completeSnapshot(session,snapshot,bootstrap.libraryEpoch,migration)
            checkCloudEpoch(session,bootstrap.libraryEpoch)
            cache.storeManifest(client.scopeId(session),snapshot.manifest.snapshotId,snapshot.encryptedManifest,markAsLocalHead=true)
            snapshot.manifest.snapshotId
        } finally {key.fill(0)}
    }

    private suspend fun retryMigrationPublication(draft:CloudMigrationDraft,intent:JSONObject):Unit = syncMutex.withLock {
        settings.invalidateCycleCheckpoint()
        val session=requireSession();val ctx=migrationContext()
        require(ctx.userId==draft.plan.getString("userId") && ctx.epoch==draft.plan.getString("libraryEpoch") && ctx.generation==draft.plan.getString("contentGeneration"))
        require(formatWritePolicy.canMigrate(client.formatCapabilities(session))) { "migration_feature_disabled" }
        val id=intent.getString("snapshotId")
        val bytes=cache.loadManifest(ctx.scope,id) ?: throw CloudMigrationPublicationObsolete()
        val key=requireNotNull(keyManager.getAccountKey(session.userId))
        try {
            val manifest=codec.decryptManifest(key,id,bytes)
            val owner=CloudSnapshotReuse.Owner(deviceId,ctx.userId,ctx.epoch,ctx.scope,ctx.generation)
            if(!owner.current(manifest))throw CloudMigrationPublicationObsolete()
            CloudSnapshotReuse.requireOwnPublicationWritable(manifest)
            val snapshot=EncryptedCloudSnapshot(manifest,bytes,emptyMap())
            val migration=intent.getJSONObject("migrationContext")
            require(migration.getString("jobId")==intent.getString("jobId") && migration.getString("planHash")==draft.planHash)
            try {client.completeSnapshot(session,snapshot,ctx.epoch,migration)}
            catch(error:CloudHttpException) {
                if(!discardedCloudTransfer(error))throw error
                checkCloudEpoch(session,ctx.epoch)
                val reserve=client.reserveSnapshot(session,snapshot,settings.retentionDays,ctx.epoch,migration)
                require(reserve.missingObjects.all{it.kind=="manifest"}) { "migration_candidate_missing" }
                for(target in reserve.missingObjects) {
                    val fresh=client.refreshUpload(session,target,ctx.epoch)
                    if(!fresh.alreadyUploaded)client.uploadCiphertext(session,fresh,bytes,ctx.epoch)
                }
                checkCloudEpoch(session,ctx.epoch)
                client.completeSnapshot(session,snapshot,ctx.epoch,migration)
            }
            cache.storeManifest(ctx.scope,id,bytes,markAsLocalHead=true)
        } finally {key.fill(0)}
    }

    private val approvalsDelegate = lazy { CloudApprovalV2(client, deviceId, ::requireSession,
        { keyManager.devicePublicKeySpki(it.userId, deviceId) },
        { session ->
            requireCloudSyncEntry()
            val bootstrap = validatedBootstrap(session)
            try {
                if (!keyManager.hasAccountKey(session.userId) && _deviceRegistrationConflict.value) {
                    reregisterCurrentDevice()
                } else {
                    registerCurrentDevice(session, bootstrap.libraryEpoch)
                }
            } catch (conflict: CloudHttpException) {
                val isKeyConflict = conflict.status == 409 &&
                    runCatching { JSONObject(conflict.detail).optString("error") }.getOrDefault("") == "device_key_conflict"
                if (isKeyConflict && !keyManager.hasAccountKey(session.userId)) {
                    _deviceRegistrationConflict.value = true
                    reregisterCurrentDevice()
                } else {
                    throw conflict
                }
            }
        },
        ::approvalPayload, ::acceptApprovalPayload) }
    val approvals: CloudApprovalV2 get() = approvalsDelegate.value
    private val _needsReapproval = MutableStateFlow<List<RegisteredCloudDevice>>(emptyList())
    val needsReapproval: StateFlow<List<RegisteredCloudDevice>> = _needsReapproval
    private val _keyWarning = MutableStateFlow<String?>(null)
    val keyWarning: StateFlow<String?> = _keyWarning
    private val _deviceRegistrationConflict = MutableStateFlow(false)
    val deviceRegistrationConflict: StateFlow<Boolean> = _deviceRegistrationConflict
    private val _restoreWarnings=MutableStateFlow<List<CloudRestoreWarning>>(emptyList())
    val restoreWarnings: StateFlow<List<CloudRestoreWarning>> = _restoreWarnings
    private val _rssRefreshWarnings=MutableStateFlow<List<String>>(emptyList())
    val rssRefreshWarnings: StateFlow<List<String>> = _rssRefreshWarnings

    private val _recordError = MutableStateFlow<String?>(null)
    val recordError: StateFlow<String?> = _recordError

    init {
        client.allowR48Writes={formatWritePolicy.localWrite}
        client.blockLegacyBusiness = { usesSyncV2 }
        client.cloudResetSupported = { usesSyncV2 }
        client.onCloudReset = { session, generation, upgrade ->
            if (generation == accountGeneration && accountRepository.session.value?.userId == session.userId &&
                !accountRepository.cloudSessionChanging) stopForCloudReset(session, upgrade)
        }
        client.onUploadTransportEvent = { traceSync("upload-transport:$it") }
        client.checkSession = ::checkApprovalOwner
        client.currentDeviceId = deviceId
        keyManager.bindBackend(client.backendBaseUrl)
        synchronized(syncStateLock) {
            // The container can create this service for the first time during account cleanup.
            if (!accountRepository.cloudSessionChanging) {
                accountRepository.session.value?.let {
                    bindScope(it)
                    settings.claimLegacyOwner(it.userId)
                }
            }
        }
        accountRepository.onReleaseCloudAuthorization = ::releaseCloudAuthorization
        accountRepository.onClearCloudState = ::discardSessionCloudState
        client.onDeviceKeyConflict = { session ->
            synchronized(syncStateLock) {
                checkApprovalOwner(session)
                _deviceRegistrationConflict.value = true
            }
        }
        client.epochRequestGeneration = { operationGeneration.get() ?: accountGeneration }
        client.onEpochMismatch = { session, generation ->
            synchronized(syncStateLock) {
                if (!accountRepository.cloudSessionChanging && generation == accountGeneration &&
                    accountRepository.session.value?.userId == session.userId
                ) {
                    invalidateEpoch(session, "server_epoch_mismatch")
                }
            }
        }
        client.onDeviceAuthorizationRejected = { session, generation ->
            synchronized(syncStateLock) {
                if (!accountRepository.cloudSessionChanging && generation == accountGeneration &&
                    accountRepository.session.value?.userId == session.userId) {
                    invalidateEpoch(session, "device_session_authorization")
                }
            }
        }
        client.onBootstrap = { session, bootstrap -> observeBootstrap(session, bootstrap) }
        client.onContentMetadata = { session, metadata ->
            synchronized(syncStateLock) {
                bindScope(session)
                if (settings.observeContentGeneration(metadata.generation, metadata.empty) { clearContentSyncState(session) }) {
                    traceSync("content-rebuild:metadata")
                    updateSyncState { it.copy(pendingSnapshotUntil = 0) }
                }
            }
        }
        client.onRecordMetadata = { session, json ->
            if (json.has("libraryEpoch")) {
                val current = trustedBootstrap ?: error("请先读取云资料库")
                observeBootstrap(session, current.copy(libraryEpoch = json.getString("libraryEpoch"),
                    keyVersionFloor = json.getInt("keyVersionFloor"), keyCommitments = client.parseCommitments(json)))
            }
        }
    }
    internal suspend fun releaseCloudAuthorization(session: PhoneAccountSession) =
        withContext(releasingCloudAuthorization.asContextElement(true) + CloudAuthorizationRelease) {
            syncV2Product.release()
            clearRejectedChoiceObjects(session)
            releaseCloudDevice(
                revokeRemote = {
                    CloudHttpDeadline.runOrNull<Unit>(LogoutHttpTimeout.CLOUD_DEVICE_MILLIS) {
                        val bootstrap = runCatching { client.bootstrap(session, observeResult = false) }.getOrNull()
                        val expectedEpoch = bootstrap?.libraryEpoch?.takeIf(String::isNotBlank) ?: client.knownEpoch(session)
                        if (expectedEpoch != null) {
                            runCatching { client.revokeDevice(session, deviceId, expectedEpoch) }
                            legacyDeviceId?.takeIf { it != deviceId }?.let { legacy ->
                                val remote = bootstrap?.devices?.firstOrNull { it.deviceId == legacy }
                                val owned = remote != null && runCatching {
                                    remote.publicKeySpki.base64Bytes().contentEquals(
                                        keyManager.devicePublicKeySpki(session.userId, legacy).base64Bytes()
                                    )
                                }.getOrDefault(false)
                                if (owned) runCatching { client.revokeDevice(session, legacy, expectedEpoch) }
                            }
                        }
                    }
                },
                clearDevicePrivateKey = {
                    keyManager.clearDeviceKey(session.userId, deviceId)
                    legacyDeviceId?.takeIf { it != deviceId }?.let { keyManager.clearDeviceKey(session.userId, it) }
                }
            )
        }
    /** R45 clears synchronization bookkeeping, never local data, login or key trust. */
    private fun clearContentSyncState(session: PhoneAccountSession) {
        checkApprovalOwner(session)
        currentMigration=null
        _migrationState.value=CloudMigrationUiState("unavailable",errorCode="migration_scope_changed")
        settings.clearLibraryState(preserveDeviceSequence = true)
        recordStore.clear(client.scopeId(session))
        _formatStatus.value=CloudFormatStatus()
        cache.clear(client.scopeId(session))
        uploader.clearScope(client.scopeId(session))
        synchronized(readingManifests) { readingManifests.clear() }
        synchronized(ownPublicationManifests) { ownPublicationManifests.clear() }
    }
    internal fun discardSessionCloudState(session: PhoneAccountSession) = synchronized(syncStateLock) {
        clearCloudScope(session)
    }
    private fun bindScope(session: PhoneAccountSession) {
        synchronized(syncStateLock) {
            checkApprovalOwner(session)
            settings.bindScope(client.backendBaseUrl, session.userId)
            _formatStatus.value = recordStore.formatStatus(client.scopeId(session))
            settings.contentGeneration?.let { client.useContentGeneration(session, it) }
        }
    }
    private fun clearRejectedChoiceObjects(session: PhoneAccountSession) {
        val database = syncV2Database?.invoke()?.openHelper?.writableDatabase ?: return
        SyncV2RejectedChoiceObjects.clearAccount(database, session.userId.replace("-", "").lowercase())
    }

    private fun clearCloudScope(session: PhoneAccountSession, reason: String = "account_release") {
        traceSync("cloud-scope-clear:$reason")
        // Migrate existing installations before removing the only local evidence.
        if (keyManager.hasAccountKey(session.userId)) rememberCloudActivation(session)
        if (reason == "account_release") synchronized(syncStateLock) {
            accountGeneration++
            _state.value = PhoneCloudSyncState()
        }
        syncV2Product.release()
        clearRejectedChoiceObjects(session)
        currentMigration=null
        _migrationState.value=CloudMigrationUiState("unavailable",errorCode="migration_scope_changed")
        settings.bindScope(client.backendBaseUrl, session.userId)
        settings.claimLegacyOwner(session.userId)
        val scope = client.scopeId(session)
        val releaseAuthorization = reason in setOf("account_release", "cloud_device_revoked",
            "device_session_authorization", "device_reregistration")
        if (!releaseAuthorization && (pendingCloudReset(session.userId) != null || cloudResetPaused(session))) {
            keyManager.archiveCloudResetKeys(session.userId, settings.libraryEpoch)
        } else {
            settings.clearResetAuthorization(scope)
            keyManager.clearAccountKeys(session.userId, clearResetArchives = releaseAuthorization)
            settings.clearScope()
            recordStore.clear(scope); cache.clear(scope)
            recordStore.clear(session.userId); cache.clear(session.userId)
            uploader.clearScope(scope)
        }
        if (releaseAuthorization && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            keyManager.clearDeviceKey(session.userId, deviceId)
            legacyDeviceId?.takeIf { it != deviceId }?.let { keyManager.clearDeviceKey(session.userId, it) }
        }
        synchronized(readingManifests) { readingManifests.clear() }
        synchronized(ownPublicationManifests) { ownPublicationManifests.clear() }
        pendingSetup?.pendingKey?.fill(0); pendingSetup = null; pendingRotation?.pendingKey?.fill(0); pendingRotation = null
        trustedBootstrap = null
        _deviceRegistrationConflict.value = false
        _restoreWarnings.value=emptyList();_rssRefreshWarnings.value=emptyList();
        _keyWarning.value = null; _recordError.value = null; _needsReapproval.value = emptyList(); _formatStatus.value=CloudFormatStatus()
        client.forgetEpoch(session)
        pairingEpochState.value = null
        pendingSetupOwner = null; pendingSetupEpoch = null
        if (approvalsDelegate.isInitialized()) approvals.clear()
    }
    private fun invalidateEpoch(session: PhoneAccountSession, reason: String = "epoch_invalidated") {
        synchronized(syncStateLock) {
            checkApprovalOwner(session)
            clearCloudScope(session, reason)
            update(CloudSyncPhase.NEEDS_RECOVERY, "云资料库已重置或密钥失效，请恢复或重新批准")
        }
    }
    private fun localKeys(session: PhoneAccountSession): Map<Int, ByteArray> = keyManager.keyVersions(session.userId)
        .associateWith { requireNotNull(keyManager.getAccountKey(session.userId, it)) }
    private fun verifyKeys(session: PhoneAccountSession, bootstrap: CloudBootstrap, keys: Map<Int, ByteArray>) =
        CloudKeyTrust.validate(session.userId, bootstrap.libraryEpoch, bootstrap.keyVersionFloor, bootstrap.keyCommitments, keys)
    private fun verifyLocalKeys(session: PhoneAccountSession, bootstrap: CloudBootstrap) {
        val keys = localKeys(session)
        try { verifyKeys(session, bootstrap, keys) } finally { keys.values.forEach { it.fill(0) } }
    }
    private fun observeBootstrap(session: PhoneAccountSession, bootstrap: CloudBootstrap) = synchronized(syncStateLock) {
        bindScope(session)
        require(bootstrap.libraryEpoch.isNotBlank()) { "云服务需要升级到同步协议 v2" }
        val ownRevoked = bootstrap.devices.any { it.deviceId == deviceId && it.revokedAt != null }
        if (ownRevoked && (keyManager.hasAccountKey(session.userId) ||
                settings.resetReady(client.scopeId(session)) != null || settings.appliedResetEpoch != null)) {
            invalidateEpoch(session, "cloud_device_revoked")
            throw CloudTrustException()
        }
        if (ownRevoked && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) keyManager.clearDeviceKey(session.userId, deviceId)
        if (bootstrap.syncV2ResetScope != null && usesSyncV2) observeResetBootstrap(session, bootstrap)
        if (bootstrap.syncV2ResetScope == null && settings.libraryEpoch != null &&
            settings.libraryEpoch != bootstrap.libraryEpoch &&
            (settings.resetReady(client.scopeId(session)) != null || settings.appliedResetEpoch != null)) {
            throw CloudTrustException()
        }
        if (bootstrap.hasCloudActivationHistory()) rememberCloudActivation(session)
        val changed = settings.observeEpoch(bootstrap.libraryEpoch) { invalidateEpoch(session,"observed_epoch_change") }
        client.useEpoch(session, bootstrap.libraryEpoch)
        pairingEpochState.value = bootstrap.libraryEpoch
        if (changed) throw CloudTrustException()
        if (syncV2Database != null) syncV2Product.observeBootstrap(bootstrap.syncV2)
        val keys = localKeys(session)
        try {
            if (keys.isNotEmpty() && bootstrap.keyCommitments.isNotEmpty()) {
                val verified = CloudKeyTrust.verifiedSubset(session.userId, bootstrap.libraryEpoch,
                    bootstrap.keyVersionFloor, bootstrap.keyCommitments, keys)
                val rejected = keys.keys - verified.keys
                if (rejected.isNotEmpty()) {
                    if (bootstrap.syncV2ResetScope != null && cloudResetPaused(session)) {
                        trustedBootstrap = bootstrap
                        return@synchronized
                    }
                    // Same-epoch failure must not destroy other verified versions or device identity.
                    if (verified.isEmpty()) {
                        clearCloudScope(session,"key_commitment_rejected")
                        settings.observeEpoch(bootstrap.libraryEpoch) {}
                        client.useEpoch(session, bootstrap.libraryEpoch)
                    } else keyManager.replaceVerifiedKeys(session.userId, verified)
                    rejected.forEach { settings.quarantineKey(it, "local_key_validation_failed") }
                    _keyWarning.value = "部分密钥版本验证失败，已隔离；请恢复或重新批准"
                    if (verified.isEmpty()) { update(CloudSyncPhase.NEEDS_RECOVERY, _keyWarning.value!!); throw CloudTrustException() }
                }
            }
        } finally { keys.values.forEach { it.fill(0) } }
        trustedBootstrap = bootstrap
        _needsReapproval.value = if (keyManager.hasAccountKey(session.userId)) bootstrap.devices.filter { it.revokedAt == null && !it.deviceId.startsWith("reader-migration-") && !deviceAuthenticated(session, bootstrap, it) } else emptyList()
    }
    private suspend fun validatedBootstrap(session: PhoneAccountSession, requireV2Announcement: Boolean = false): CloudBootstrap {
        val versionsBefore=keyManager.keyVersions(session.userId).toSet()
        var bootstrap = client.bootstrap(session)
        if (bootstrap.syncV2ResetScope != null && cloudResetPaused(session)) return bootstrap
        if (requireV2Announcement && bootstrap.syncV2 == null) return bootstrap
        val operationEpoch = bootstrap.libraryEpoch
        // The observer can quarantine a bad local version. Re-read the server after that
        // transition, rather than validating a stale bootstrap against the reduced key set.
        if(keyManager.keyVersions(session.userId).toSet()!=versionsBefore) {
            bootstrap=client.bootstrap(session)
            checkCloudEpoch(session,operationEpoch)
            if (requireV2Announcement && bootstrap.syncV2 == null) return bootstrap
        }
        // The first v2 writer claims every legacy key, in order. Conflicts are re-read and verified.
        val keys = localKeys(session)
        try {
            if (keys.isNotEmpty() && bootstrap.keyCommitments.isEmpty()) {
                if (!legacyMigrationHasCompleteKeySet(bootstrap, keys.keys)) {
                    update(CloudSyncPhase.NEEDS_RECOVERY, "请等待持有全部密钥的设备迁移，或使用24词恢复")
                    throw CloudLegacyMigrationPendingException()
                }
                // Legacy migration needs an existing server-authorized envelope. A reset
                // removes it, so an unscoped pre-v2 key cannot claim the new empty epoch.
                val ownerDevice = listOfNotNull(deviceId, legacyDeviceId).distinct().firstOrNull { id ->
                    legacyMigrationAuthorized(bootstrap, id, keyManager.devicePublicKeySpki(session.userId, id), keys) {
                        keyManager.unwrapDeviceEnvelope(session.userId, id, it)
                    }
                }
                if (ownerDevice == null) throw CloudLegacyMigrationPendingException()
                if (bootstrap.devices.none { it.deviceId == deviceId && it.revokedAt == null }) {
                    client.registerDevice(session, deviceId, "手机 · ${Build.MODEL}", keyManager.devicePublicKeySpki(session.userId, deviceId), keys.keys.max(), expectedEpoch = bootstrap.libraryEpoch)
                }
                val rows = keys.toSortedMap().map { (version, key) ->
                    val commitment = CloudProtocolV2.commitment(key, session.userId, bootstrap.libraryEpoch, version)
                    val proof = if (version == keys.keys.min()) null else CloudProtocolV2.rotationProof(
                        requireNotNull(keys[version - 1]), session.userId, bootstrap.libraryEpoch, version, commitment)
                    CloudKeyCommitment(version, commitment, proof)
                }
                storeLegacyCommitments(client, session, deviceId, rows, bootstrap.libraryEpoch)
                bootstrap = client.bootstrap(session)
                checkCloudEpoch(session, operationEpoch)
            }
            if (keys.isNotEmpty()) {
                verifyKeys(session, bootstrap, keys)
                val candidates = keys.toMutableMap()
                try {
                    deviceApprovalEnvelopes(bootstrap, deviceId).filter { it.envelope.keyVersion !in candidates }.forEach { stored ->
                        val version = stored.envelope.keyVersion
                        var unwrapped: ByteArray? = null
                        try {
                            unwrapped = keyManager.unwrapDeviceEnvelope(session.userId, deviceId, stored.envelope)
                            verifyKeys(session, bootstrap, candidates + (version to unwrapped))
                            candidates[version] = unwrapped; unwrapped = null
                        } catch (error: Exception) {
                            if (error is CancellationException) throw error
                            settings.quarantineKey(version, "untrusted_device_envelope")
                            _keyWarning.value = "新版本密钥已隔离，需要重新批准"
                        } finally { unwrapped?.fill(0) }
                    }
                    checkApprovalOwner(session)
                    keyManager.saveVerifiedKeys(session.userId, candidates)
                } finally { candidates.filterKeys { it !in keys }.values.forEach { it.fill(0) } }
            }
            trustedBootstrap = bootstrap
            return bootstrap
        } finally { keys.values.forEach { it.fill(0) } }
    }
    private fun deviceAuthenticated(session: PhoneAccountSession, bootstrap: CloudBootstrap, target: RegisteredCloudDevice): Boolean {
        val v = target.attestationKeyVersion ?: return false
        val key = keyManager.getAccountKey(session.userId, v) ?: return false
        return try { CloudProtocolV2.equal(target.attestation, CloudProtocolV2.attestation(key, session.userId,
            bootstrap.libraryEpoch, target.deviceId, target.publicKeySpki.base64Bytes())) } catch (_: Exception) { false }
        finally { key.fill(0) }
    }
    private suspend fun approvalPayload(session: PhoneAccountSession, targetId: String, targetSpki: String): String {
        val bootstrap = validatedBootstrap(session); val keys = localKeys(session)
        try {
            verifyKeys(session, bootstrap, keys)
            require(keys.keys == bootstrap.keyCommitments.map { it.keyVersion }.toSet()) { "缺少部分云密钥版本，请恢复后再批准新设备" }
            val values = JSONArray()
            keys.toSortedMap().forEach { (v, k) -> values.put(JSONObject().put("keyVersion", v).put("envelope",
                CloudKeyEnvelopeCodec.createDeviceEnvelope(k, session.userId, targetId, CloudKeyEnvelopeCodec.decodeP256PublicKey(targetSpki), v).wireJson().put("recipientType", "device").put("recipientDeviceId", targetId).put("createdByDeviceId", deviceId))) }
            val latest = keys.keys.max()
            return JSONObject().put("envelopes", values).put("attestation", JSONObject().put("keyVersion", latest)
                .put("mac", CloudProtocolV2.attestation(keys.getValue(latest), session.userId, bootstrap.libraryEpoch, targetId, targetSpki.base64Bytes()))).toString()
        } finally { keys.values.forEach { it.fill(0) } }
    }
    private suspend fun acceptApprovalPayload(session: PhoneAccountSession, payload: String) {
        requireCloudSyncEntry()
        val bootstrap = client.bootstrap(session); val data = JSONObject(payload); val envelopes = data.getJSONArray("envelopes")
        val keys = linkedMapOf<Int, ByteArray>()
        try {
            for (i in 0 until envelopes.length()) {
                val item = envelopes.getJSONObject(i); val envelope = item.getJSONObject("envelope").cloudEnvelope()
                require(item.getInt("keyVersion") == envelope.keyVersion && envelope.keyVersion !in keys)
                keys[envelope.keyVersion] = keyManager.unwrapDeviceEnvelope(session.userId, deviceId, envelope)
            }
            verifyKeys(session, bootstrap, keys)
            require(keys.keys == bootstrap.keyCommitments.map { it.keyVersion }.toSet())
            val attest = data.getJSONObject("attestation"); val v = attest.getInt("keyVersion")
            require(v == keys.keys.max() && CloudProtocolV2.equal(attest.getString("mac"), CloudProtocolV2.attestation(keys.getValue(v),
                session.userId, bootstrap.libraryEpoch, deviceId, keyManager.devicePublicKeySpki(session.userId, deviceId).base64Bytes())))
            checkApprovalOwner(session)
            keyManager.saveVerifiedKeys(session.userId, keys)
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            checkApprovalOwner(session)
            keys.keys.forEach { settings.quarantineKey(it, "approval_validation_failed") }
            _keyWarning.value = "授权密钥验证失败，已全部丢弃"
            throw error
        } finally { keys.values.forEach { it.fill(0) } }
        if (bootstrap.syncV2ResetScope != null && cloudResetPaused(session)) {
            // Approval delivery may also be invoked by a sync round that already holds syncMutex.
            resumeResetWithKey(session, bootstrap)
            syncAfterCloudStorageReset()
        } else {
            _keyWarning.value = null
            _deviceRegistrationConflict.value = false
            if (paused.value) {
                update(CloudSyncPhase.PAUSED, "已暂停同步", bootstrap.member)
            } else {
                update(CloudSyncPhase.IDLE, "已授权，正在同步…", bootstrap.member)
                PhoneCloudSyncWorker.scheduleFollowUp(appContext)
            }
        }
    }

    /** No new key is generated here: if cloud sync is disabled or not ready on this phone, fall back to account-only pairing. */
    suspend fun prepareWatchPairingCloud(expectedUserId: String): PairingCloudPreparation {
        val session = requireSession(); check(session.userId == expectedUserId) { "账号已切换，请重新配对" }
        if (!canOpenCloudSync() || !hasTrustedCloudKey(session) || paused.value) return PairingCloudPreparation.AccountOnly
        val bootstrap = validatedBootstrap(session)
        if (!keyManager.hasAccountKey(session.userId) || keyManager.keyVersions(session.userId).toSet() != bootstrap.keyCommitments.map { it.keyVersion }.toSet()) return PairingCloudPreparation.AccountOnly
        verifyLocalKeys(session, bootstrap)
        ensureApprovalIdentity(session, bootstrap)
        checkCloudEpoch(session, bootstrap.libraryEpoch)
        return PairingCloudPreparation.Ready(bootstrap.libraryEpoch)
    }

    suspend fun grantWatchPairingCloud(qr: WatchPairingQr, preparedSpki: String, expectedEpoch: String, expectedUserId: String): PairingCloudGrant {
        requireCloudSyncEntry()
        val session = requireSession(); check(session.userId == expectedUserId) { "账号已切换，请重新配对" }; checkCloudEpoch(session, expectedEpoch)
        val bootstrap = validatedBootstrap(session); checkCloudEpoch(session, expectedEpoch)
        val keys = localKeys(session)
        val grant = try { buildPairingCloudGrant(session.userId, deviceId, bootstrap, qr, preparedSpki, keys) }
            finally { keys.values.forEach { it.fill(0) } }
        checkCloudEpoch(session, expectedEpoch)
        if (grant.registered.attestation != grant.attestation || grant.registered.attestationKeyVersion != grant.keyVersion) {
            client.attestPairingWatch(session, grant.registered, grant.attestation, grant.keyVersion, expectedEpoch)
            checkCloudEpoch(session, expectedEpoch)
        }
        for (envelope in grant.envelopes) {
            val exists = bootstrap.keyEnvelopes.any { it.recipientType == "device" && it.recipientDeviceId == qr.deviceId && it.envelope.keyVersion == envelope.keyVersion }
            if (!exists) client.storeDeviceEnvelope(session, qr.deviceId, deviceId, envelope, expectedEpoch)
            checkCloudEpoch(session, expectedEpoch)
        }
        return grant
    }

    /** True while the local private library belongs to another account; uploads stay blocked until resolved. */
    fun libraryOwnerConflict(): Boolean =
        accountRepository.session.value?.userId?.let(::libraryOwnerConflict) ?: false

    private fun libraryOwnerConflict(userId: String): Boolean =
        settings.ownerUserId.let { it != null && it != userId }

    /** Nothing local to lose: adopt the signed-in account without asking. Returns true when no choice remains. */
    suspend fun resolveLibraryOwnerIfEmpty(
        expectedUserId: String? = accountRepository.session.value?.userId
    ): Boolean {
        if (!libraryOwnerConflict()) return true
        if (repository.hasLibraryContent() || noteRepository.hasAny()) return false
        resolveLibraryOwner(merge = false, expectedUserId = expectedUserId)
        return !libraryOwnerConflict()
    }

    /** Explicit user action only; the clear callback must remove the entire local private library. */
    suspend fun resolveLibraryOwner(
        merge: Boolean,
        expectedUserId: String? = accountRepository.session.value?.userId
    ) = syncMutex.withLock {
        val session = requireSession(expectedUserId)
        if (!merge) {
            repository.clearLibrary()
            val pendingBluetooth = java.io.File(appContext.filesDir,
                com.lightningstudio.watchrss.phone.connection.bluetooth.BLE_PRIVATE_STAGING_DIRECTORY)
            check(!pendingBluetooth.exists() || pendingBluetooth.deleteRecursively()) { "蓝牙同步暂存清理失败" }
            val database = syncV2Database?.invoke()
            if (database == null) noteRepository.clearForAccountSwitch() else database.withTransaction {
                noteRepository.clearForAccountSwitch()
                SyncV2NoteAssetNames.clear(database.openHelper.writableDatabase)
            }
        }
        synchronized(syncStateLock) {
            checkApprovalOwner(session)
            settings.ownerUserId = session.userId
        }
    }

    private val pauseGate = CloudSyncPauseGate(settings.syncPaused) { settings.syncPaused = it }
    val paused: StateFlow<Boolean> = pauseGate.state

    /** Finish the current snapshot atomically; no subsequent snapshot/transfer starts. */
    fun setSyncPaused(value: Boolean, expectedUserId: String): Unit = synchronized(syncStateLock) {
        check(accountRepository.session.value?.userId == expectedUserId &&
            !accountRepository.cloudSessionChanging
        ) { ACCOUNT_CHANGED }
        pauseGate.setPaused(value)
        if (!syncMutex.isLocked) {
            update(if (value) CloudSyncPhase.PAUSED else CloudSyncPhase.IDLE,
                if (value) "已暂停同步" else "等待同步")
        }
    }

    /** Quota-only request: never starts a backup, download or approval flow. */
    suspend fun refreshDashboardMembership(): CloudMemberState = loadMembership()

    suspend fun loadMembership(expectedUserId: String? = null): CloudMemberState =
        withContext(operationGeneration.asContextElement(accountGeneration)) {
            val session = requireSession(expectedUserId)
            val member = client.membership(session)
            currentCoroutineContext().ensureActive()
            checkApprovalOwner(session)
            updateSyncState { it.copy(member = member) }
            member
        }

    private fun hasTrustedCloudKey(session: PhoneAccountSession): Boolean =
        keyManager.hasAccountKey(session.userId) && !cloudResetPaused(session)

    fun hasLocalAccountKey(): Boolean =
        // Local possession survives process recreation/offline startup. First activation only
        // persists after the server confirms its recovery envelope; every sync still validates
        // the epoch and commitments before using any key.
        accountRepository.session.value?.let(::hasTrustedCloudKey) == true

    internal fun canApprovePendingRequests(): Boolean {
        val session = accountRepository.session.value ?: return false
        if (!accountRepository.hasUsableSession || accountRepository.cloudSessionChanging) return false
        if (!hasTrustedCloudKey(session)) return false
        val bootstrap = trustedBootstrap
        if (bootstrap != null && bootstrap.devices.any { it.deviceId == deviceId && it.revokedAt != null }) {
            return false
        }
        return true
    }

    internal fun hasCloudEntryAccess(): Boolean = accountRepository.session.value?.let { session ->
        settings.wasCloudSyncEnabled(client.scopeId(session)) || cloudResetPaused(session) ||
            keyManager.hasAccountKey(session.userId) || (usesSyncV2 && pendingCloudReset(session.userId) != null)
    } == true

    internal fun canOpenCloudSync(): Boolean = hasCloudEntryAccess() || cloudEntryEnabled()

    private fun CloudBootstrap.hasCloudActivationHistory(): Boolean = libraryEpoch.isNotBlank() &&
        (keyCommitments.isNotEmpty() || keyEnvelopes.isNotEmpty() || legacyKeyVersions.isNotEmpty() || keyVersionFloor > 0)

    // Call with the session lock held. The marker grants UI access only.
    private fun rememberCloudActivation(session: PhoneAccountSession) {
        if (settings.rememberCloudSyncEnabled(client.scopeId(session))) cloudActivationChanges.value++
    }

    internal suspend fun refreshCloudEntryEligibility(expectedUserId: String) =
        withContext(operationGeneration.asContextElement(accountGeneration)) {
            val session = accountRepository.session.value ?: return@withContext
            if (session.userId != expectedUserId || !accountRepository.hasUsableSession || canOpenCloudSync()) return@withContext
            val bootstrap = client.bootstrap(session, observeResult = false)
            currentCoroutineContext().ensureActive()
            synchronized(syncStateLock) {
                checkApprovalOwner(session)
                if (bootstrap.hasCloudActivationHistory()) rememberCloudActivation(session)
            }
        }

    private fun requireCloudSyncEntry() {
        check(canOpenCloudSync()) { "此手机暂未开放云同步入口" }
    }

    fun rssInventoryMode(sourceUrl: String): CloudRssInventoryMode =
        rssInventoryPreferences.mode(sourceUrl)

    fun setRssInventoryMode(sourceUrl: String, mode: CloudRssInventoryMode) {
        settings.invalidateCycleCheckpoint()
        rssInventoryPreferences.setMode(sourceUrl, mode)
    }

    suspend fun estimateManualSync(): CloudTransferEstimate {
        val session = requireSession()
        validatedBootstrap(session)
        require(keyManager.hasAccountKey(session.userId)) { "当前设备尚未获得云端解密密钥" }
        val heads = client.snapshotHeads(session)
        var downloadBytes = 0L
        heads.filter {
            it.deviceSequence > settings.appliedSequence(it.sourceDeviceId, full = true)
        }.forEach { head ->
            val snapshot = client.snapshot(session, head.id)
            downloadBytes += head.manifestSizeBytes
            downloadBytes += snapshot.chunks.sumOf(CloudDownloadObject::sizeBytes)
        }
        val uploadBytes = backupService.createCloudPrivateArchiveExport().use {
            it.file.length() + 128 * 1024L
        }
        return CloudTransferEstimate(uploadBytes, downloadBytes)
    }

    suspend fun loadBootstrap(expectedUserId: String? = null): CloudBootstrap =
        withContext(operationGeneration.asContextElement(accountGeneration)) {
            val session = requireSession(expectedUserId)
            val bootstrap = if (cloudResetPaused(session) || pendingCloudReset(session.userId) != null) {
                client.bootstrap(session)
            } else validatedBootstrap(session)
            if (cloudResetPaused(session) || pendingCloudReset(session.userId) != null) {
                return@withContext bootstrap
            }
            ensureApprovalIdentity(session, bootstrap)
            client.bootstrap(session).also {
                currentCoroutineContext().ensureActive()
                checkCloudEpoch(session, bootstrap.libraryEpoch)
                updateSyncState { current -> current.copy(member = it.member) }
            }
        }

    suspend fun listSnapshotHeads(): List<CloudSnapshotHead> =
        client.snapshotHeads(requireSession())

    suspend fun listSnapshotHistory(expectedUserId: String? = null): List<CloudSnapshotHead> =
        client.snapshotHistory(requireSession(expectedUserId))

    suspend fun inspectSnapshot(snapshotId: String): CloudSnapshotRestorePreview {
        val session = requireSession()
        val decoded = downloadSnapshotObjects(session, snapshotId)
        val privatePreview = decoded.objects[PRIVATE_LIBRARY_OBJECT]
            ?.let(backupService::inspectCloudPrivateLibrary)
        val statePreview = decoded.objects[RSS_STATE_OBJECT]
            ?.let(backupService::inspectCloudRssState)
            ?: (0 to 0)
        val relayPreview = decoded.objects[RELAY_LIBRARY_OBJECT]
            ?.let(backupService::inspectCloudRelayLibrary)
            ?: (0 to 0)
        return CloudSnapshotRestorePreview(
            snapshotId = decoded.download.head.id,
            sourceDeviceId = decoded.download.head.sourceDeviceId,
            deviceSequence = decoded.download.head.deviceSequence,
            sourceCount = maxOf(
                privatePreview?.sourceCount ?: 0,
                statePreview.first,
                relayPreview.first
            ),
            privateArticleCount = if(decoded.objects.containsKey(CloudPrivateOverlay.NAME)) backupService.inspectPrivateOverlayCount(decoded.objects) else privatePreview?.articleCount ?: 0,
            relayArticleCount = relayPreview.second,
            rssStateCount = statePreview.second,
            encryptedDownloadBytes = decoded.download.head.manifestSizeBytes +
                decoded.download.chunks.sumOf(CloudDownloadObject::sizeBytes),
            hasPrivateArchive = privatePreview != null
        )
    }

    suspend fun restoreSnapshot(
        snapshotId: String,
        mode: BackupImportMode = BackupImportMode.MERGE
    ): CloudSnapshotRestoreResult = syncMutex.withLock {
        val session = requireSession()
        val expectedEpoch = client.epoch(session)
        settings.ensureRestoreFailureClassificationV2()
        val decoded = downloadSnapshotObjects(session, snapshotId)
        checkCloudEpoch(session, expectedEpoch)
        _restoreWarnings.value=emptyList()
        val privateArchive = decoded.objects[PRIVATE_LIBRARY_OBJECT]
        readRecordsForRestore(session, expectedEpoch)
        require(mode != BackupImportMode.REPLACE || privateArchive != null) {
            "该手表快照没有完整私有归档，不能执行覆盖恢复"
        }
        if (mode == BackupImportMode.MERGE) backupService.createSafetySnapshot()
        update(CloudSyncPhase.MERGING, "正在恢复云快照")
        val manualOverlay=decoded.objects[CloudPrivateOverlay.NAME]?.let(CloudPrivateOverlay::decode).orEmpty()
        for(entry in manualOverlay.filter{it.kind=="article"&&it.objectName!=null})backupService.validatePrivateOverlayArticle(
            decoded.objects[entry.objectName] ?: throw java.io.IOException("私有覆盖正文暂不可用"),entry.id)
        val privateResult = privateArchive?.let {
            decodeCloudObject(snapshotId,PRIVATE_LIBRARY_OBJECT) { backupService.restorePrivateLibrary(it, mode,excludedCloudArticles=manualOverlay.filter{e->e.kind=="article"}.map{e->e.id}.toSet(),excludedCloudBooks=manualOverlay.filter{e->e.kind=="book"}.map{e->e.id}.toSet()) { checkCloudEpoch(session,expectedEpoch) } }
        }
        _restoreWarnings.value=privateResult?.warnings.orEmpty()
        for(entry in manualOverlay.filter{it.kind=="article"&&it.objectName!=null}) {
            val result=backupService.restorePrivateLibrary(decoded.objects.getValue(requireNotNull(entry.objectName)),BackupImportMode.MERGE){checkCloudEpoch(session,expectedEpoch)}
            _restoreWarnings.value+=result.warnings
        }
        if (privateArchive != null && mode == BackupImportMode.REPLACE) {
            recordStore.clear(client.scopeId(session))
            readRecordsForRestore(session, expectedEpoch)
        }
        backupService.applyRssInteractions(recordStore.rssStates(client.scopeId(session))) { checkCloudEpoch(session, expectedEpoch) }
        decoded.manifest.objects.filter { it.name in decoded.objects }.filter { it.name.startsWith("reader/") && it.privateArticle != null }.forEach { descriptor ->
            restoreReaderObject(session,expectedEpoch,snapshotId,descriptor,decoded.objects.getValue(descriptor.name))?.let { _restoreWarnings.value += it }
        }
        decoded.manifest.objects.filter{it.name in decoded.objects&&it.privateBook!=null}.forEach{descriptor->
            require(descriptor.name==requireNotNull(descriptor.privateBook).getString("packagePath"))
            backupService.restorePrivateBook(requireNotNull(descriptor.privateBook),decoded.objects.getValue(descriptor.name)){checkCloudEpoch(session,expectedEpoch)}
        }
        backupService.applyRssInteractions(recordStore.rssStates(client.scopeId(session))) { checkCloudEpoch(session, expectedEpoch) }
        val relayChanged = decoded.objects[RELAY_LIBRARY_OBJECT]
            ?.let { backupService.restoreCloudRelayLibrary(it) }
            ?: 0
        val stateResult = decoded.objects[RSS_STATE_OBJECT]
            ?.let { backupService.applyCloudRssState(it, restoreAsNewChange = true) }
            ?: (0 to 0)
        val settled=settleCloudRestoreWarnings(settings,snapshotId,_restoreWarnings.value) { checkCloudEpoch(session,expectedEpoch) }
        _restoreWarnings.value=settled.visible
        if (settled.pending.isEmpty() && stateResult.second==0) {
        checkApprovalOwner(session); settings.markApplied(
            decoded.download.head.sourceDeviceId,
            decoded.download.head.deviceSequence,
            full = true
        )
        checkApprovalOwner(session); settings.markApplied(
            decoded.download.head.sourceDeviceId,
            decoded.download.head.deviceSequence,
            full = false
        )
        client.acknowledge(session, snapshotId, deviceId, expectedEpoch = expectedEpoch)
        }
        update(
            if (settled.pending.isEmpty() && stateResult.second==0) CloudSyncPhase.COMPLETE else CloudSyncPhase.IDLE,
            if (settled.pending.isNotEmpty()) "已恢复可用资料；${settled.pending.size} 项正文待重试" else if (_restoreWarnings.value.any { it.permanent }) "已恢复可用资料；${_restoreWarnings.value.count { it.permanent }} 项损坏资料已跳过" else if (mode == BackupImportMode.REPLACE) {
                "覆盖恢复完成，已先创建本地安全快照"
            } else {
                "合并恢复完成"
            },
            completedAt = System.currentTimeMillis()
        )
        CloudSnapshotRestoreResult(
            privateArticlesChanged = privateResult?.changedArticleCount ?: 0,
            sourcesChanged = privateResult?.changedSourceCount ?: 0,
            relayItemsChanged = relayChanged,
            rssStatesApplied = stateResult.first,
            rssStatesPending = stateResult.second+_restoreWarnings.value.size
        )
    }

    suspend fun deleteSnapshot(snapshotId: String) {
        val session = requireSession()
        client.deleteSnapshot(session, snapshotId)
        cache.deleteSnapshot(client.scopeId(session), snapshotId)
    }

    internal fun cloudResetEntryAvailable(bootstrap: CloudBootstrap?, userId: String): Boolean =
        cloudResetEntry(bootstrap, hasLocalAccountKey(),
            usesSyncV2 && canOpenCloudSync() && cloudResetAllowed() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S,
            !accountRepository.hasUsableSession || accountRepository.session.value?.userId != userId ||
                pendingCloudReset(userId) != null || cloudResetBluetoothPaused(userId))

    internal fun cloudResetBluetoothPaused(userId: String): Boolean =
        accountRepository.session.value?.takeIf { it.userId == userId }?.let {
            settings.resetPause(client.scopeId(it)) == RESET_BLUETOOTH
        } == true

    internal fun prepareCloudStorageReset(userId: String): RecoveryKeySetup =
        keyManager.createRecoverySetup(requireSession(userId).userId, keyVersion = 1)

    private fun pendingCloudReset(userId: String): CloudResetPending? =
        keyManager.cloudResetAttempt(userId)?.let { CloudResetPending(JSONObject(it)) }

    internal fun hasPendingCloudStorageReset(userId: String): Boolean = pendingCloudReset(userId) != null

    private fun persistCloudReset(userId: String, pending: CloudResetPending?) =
        keyManager.syncV2Write(userId, "cloud-reset-attempt", pending?.encode())

    private fun cloudResetPaused(session: PhoneAccountSession): Boolean =
        settings.resetPause(client.scopeId(session)) != null

    private fun stopForCloudReset(session: PhoneAccountSession, upgrade: Boolean) = synchronized(syncStateLock) {
        checkApprovalOwner(session)
        val scope = client.scopeId(session)
        val prior = settings.resetPause(scope)
        if (upgrade && prior != RESET_UPGRADE) settings.setResetPause(scope, RESET_UPGRADE)
        else if (prior != RESET_UPGRADE && prior != RESET_RECOVERY && prior != RESET_BLUETOOTH) settings.setResetPause(scope, RESET_RECOVERY)
        update(CloudSyncPhase.NEEDS_RECOVERY,
            when {
                upgrade || prior == RESET_UPGRADE -> "云存储已重置，请升级后输入新的恢复词"
                prior == RESET_BLUETOOTH -> CLOUD_RESET_BLUETOOTH_PENDING
                else -> CLOUD_RESET_OTHER_DEVICE
            },
            errorCode = "cloud_reset")
    }

    private fun observeResetBootstrap(session: PhoneAccountSession, bootstrap: CloudBootstrap) {
        val resetScope = bootstrap.syncV2ResetScope ?: return
        require(!bootstrap.cloudResetAt.isNullOrBlank() && !bootstrap.contentGeneration.isNullOrBlank())
        com.lightningstudio.watchrss.phone.syncv2.SyncV2Codec.scope(resetScope)
        val initialized = settings.isResetInitialized(client.scopeId(session), bootstrap.libraryEpoch)
        if (!initialized || settings.libraryEpoch != bootstrap.libraryEpoch || cloudResetPaused(session)) {
            stopForCloudReset(session, upgrade = false)
            clearRejectedChoiceObjects(session)
            keyManager.archiveCloudResetKeys(session.userId, settings.libraryEpoch)
            settings.libraryEpoch = bootstrap.libraryEpoch
        }
        val generation = requireNotNull(bootstrap.contentGeneration)
        settings.observeContentGeneration(generation, false) {}
        client.useContentGeneration(session, generation)
    }

    private suspend fun hasActiveResetLibrary(session: PhoneAccountSession, bootstrap: CloudBootstrap): Boolean {
        val status = try {
            client.syncV3(session).status()
        } catch (error: SyncV3HttpError) {
            if (error.code == "device_revoked") invalidateEpoch(session, "cloud_device_revoked")
            if (!syncV3Activated(session) && (error.status == 404 || error.status == 503 && error.reason == "disabled")) {
                return false
            }
            throw error
        }
        checkCloudEpoch(session, bootstrap.libraryEpoch)
        when (syncV3Track(status)) {
            SyncV3Track.PROVISION, SyncV3Track.V2 -> return false
            SyncV3Track.V3 -> Unit
            else -> throw CloudResetUiFailure("云端资料库正在迁移，请稍后重试")
        }

        // Status exposes a library ID, not the cloud epoch. The committed key version
        // increases across resets and binds this library to the verified bootstrap.
        val library = status.getString("libraryId")
        val version = status.getLong("activeKeyVersion")
        if (status.getString("accountId") != session.userId ||
            java.util.UUID.fromString(library).toString() != library ||
            version != bootstrap.keyCommitments.maxOfOrNull { it.keyVersion }?.toLong() ||
            version.toInt() !in keyManager.keyVersions(session.userId)) throw CloudTrustException()
        return true
    }

    private suspend fun resumeResetWithKey(session: PhoneAccountSession, bootstrap: CloudBootstrap) {
        verifyLocalKeys(session, bootstrap)
        registerCurrentDevice(session, bootstrap.libraryEpoch)
        storeEnvelopeForCurrentDevice(session, bootstrap.libraryEpoch)
        initializingCloudReset = session.userId to bootstrap.libraryEpoch
        try {
            stageResetSources(session, bootstrap)
            val activeV3 = hasActiveResetLibrary(session, bootstrap)
            if (!activeV3) {
                val ready = syncV2Product.sync(bootstrap.syncV2, expectedUserId = session.userId, initializeOnly = true)
                if (!ready.enabled) throw CloudResetUiFailure("当前无法初始化新云存储，本机待同步内容已保留")
            }
            synchronized(syncStateLock) {
                checkCloudEpoch(session, bootstrap.libraryEpoch)
                if (activeV3) keyManager.syncV2Write(session.userId, "sync-v3-active", "1")
                settings.setResetReady(client.scopeId(session), bootstrap.libraryEpoch)
                settings.setResetPause(client.scopeId(session), null)
            }
        } catch (error: SyncV2CloudError) {
            if (error.code == "device_revoked") invalidateEpoch(session, "cloud_device_revoked")
            throw error
        } catch (error: IllegalStateException) {
            if (error.message != "reset_bluetooth_pending") throw error
            synchronized(syncStateLock) {
                checkCloudEpoch(session, bootstrap.libraryEpoch)
                settings.setResetPause(client.scopeId(session), RESET_BLUETOOTH)
                update(CloudSyncPhase.NEEDS_RECOVERY, CLOUD_RESET_BLUETOOTH_PENDING, errorCode = "cloud_reset")
            }
            throw CloudResetUiFailure(CLOUD_RESET_BLUETOOTH_PENDING)
        } finally { initializingCloudReset = null }
        update(CloudSyncPhase.IDLE, "本机待同步内容已保留", bootstrap.member)
    }

    internal fun syncAfterCloudStorageReset() = PhoneCloudSyncWorker.scheduleResetUpload(appContext)

    internal suspend fun executeCloudStorageReset(userId: String, setup: RecoveryKeySetup) =
        withContext(operationGeneration.asContextElement(accountGeneration)) {
            syncMutex.withLock {
                val session = requireSession(userId)
                if (settings.resetRateLimit(client.scopeId(session)) > System.currentTimeMillis()) {
                    throw CloudResetUiFailure("重置操作过于频繁，请稍后再试")
                }
                val bootstrap = client.bootstrap(session)
                if (!cloudResetEntryAvailable(bootstrap, userId)) throw CloudResetUiFailure("当前无法重置云存储，请稍后再试")
                val spki = keyManager.devicePublicKeySpki(userId, deviceId)
                if (bootstrap.devices.none { it.deviceId == deviceId && it.revokedAt == null }) {
                    registerCurrentDevice(session, bootstrap.libraryEpoch)
                } else if (!CloudProtocolV2.equal(
                        bootstrap.devices.first { it.deviceId == deviceId }.publicKeySpki, spki)) {
                    throw CloudResetUiFailure("本机云端授权无效，请重新登记本机")
                }
                val intent = try { client.resetIntent(session, bootstrap.libraryEpoch) }
                catch (error: CloudHttpException) {
                    applyResetRejection(session, error)
                    throw error
                }
                if (Instant.now() >= intent.expires || requireSession(userId).accessToken != session.accessToken) {
                    throw CloudResetUiFailure("重置确认已过期，请重新确认")
                }
                val version = intent.version
                val entropy = RecoveryWords.decode(setup.words)
                val recovery = try { CloudKeyEnvelopeCodec.createRecoveryEnvelope(setup.pendingKey, userId, version, entropy) }
                finally { entropy.fill(0) }
                val device = CloudKeyEnvelopeCodec.createDeviceEnvelope(setup.pendingKey, userId, deviceId,
                    CloudKeyEnvelopeCodec.decodeP256PublicKey(spki), version)
                val commitment = CloudProtocolV2.commitment(setup.pendingKey, userId, intent.nextEpoch, version)
                fun verifyUnwrapped(key: ByteArray) {
                    try { require(CloudProtocolV2.equal(commitment, CloudProtocolV2.commitment(key, userId, intent.nextEpoch, version))) }
                    finally { key.fill(0) }
                }
                val verificationEntropy = RecoveryWords.decode(setup.words)
                try { verifyUnwrapped(CloudKeyEnvelopeCodec.unwrapRecoveryEnvelope(recovery, userId, verificationEntropy)) }
                finally { verificationEntropy.fill(0) }
                verifyUnwrapped(keyManager.unwrapDeviceEnvelope(userId, deviceId, device))
                val body = JSONObject().put("resetToken", intent.token).put("confirmation", "DELETE_CLOUD_LIBRARY")
                    .put("keyVersion", version).put("commitment", commitment)
                    .put("recoveryEnvelope", recovery.wireJson().put("recipientType", "recovery").put("createdByDeviceId", deviceId))
                    .put("deviceEnvelope", device.wireJson().put("recipientType", "device")
                        .put("recipientDeviceId", deviceId).put("createdByDeviceId", deviceId))
                checkApprovalOwner(session)
                stageResetSources(session, null)
                val pending = CloudResetPending.stage(intent, setup, commitment)
                executeCloudResetOnce(
                    pending = pending,
                    stage = {
                        synchronized(syncStateLock) {
                            if (requireSession(userId).accessToken != session.accessToken || Instant.now() >= intent.expires) {
                                throw CloudResetUiFailure("重置确认已过期，请重新确认")
                            }
                            checkCloudEpoch(session, intent.oldEpoch)
                            persistCloudReset(userId, pending)
                            settings.setResetPause(client.scopeId(session), RESET_ATTEMPT)
                        }
                        syncV2Product.release()
                        clearRejectedChoiceObjects(session)
                    },
                    execute = {
                        val deadline = CloudHttpDeadline.after(30_000)
                        withContext(deadline) { client.executeReset(session, intent.oldEpoch, body) }
                    },
                    confirmed = { persistCloudReset(userId, it) },
                    rejected = { error ->
                        persistCloudReset(userId, null)
                        val scope = client.scopeId(session)
                        if (settings.resetPause(scope) == RESET_ATTEMPT) settings.setResetPause(scope, null)
                        applyResetRejection(session, error)
                    }
                )
            }
        }

    private fun applyResetRejection(session: PhoneAccountSession, error: CloudHttpException) {
        if (cloudErrorCode(error) in setOf("cloud_reset_disabled", "cloud_reset_repo_init_unavailable")) {
            trustedBootstrap = trustedBootstrap?.copy(cloudResetEnabled = false)
        }
        if (error.status == 429) {
            val until = System.currentTimeMillis() + (error.retryAfterSeconds ?: 60L).coerceIn(1L, 86_400L) * 1_000
            settings.setResetRateLimit(client.scopeId(session), until)
        }
    }

    internal suspend fun confirmCloudStorageReset(userId: String): Boolean =
        withContext(operationGeneration.asContextElement(accountGeneration)) {
            if (!resetConfirmationMutex.tryLock()) return@withContext false
            try {
                val deadline = CloudHttpDeadline.after(60_000)
                withTimeoutOrNull(60_000) {
                    withContext(deadline) { awaitCloudResetConfirmation(userId) }
                } ?: false
            } finally { resetConfirmationMutex.unlock() }
        }

    private suspend fun awaitCloudResetConfirmation(userId: String): Boolean {
        val pending = pendingCloudReset(userId) ?: return false
        val observed = pollCloudReset(
            pending = pending,
            userId = userId,
            active = { accountRepository.hasUsableSession && accountRepository.session.value?.userId == userId },
            elapsed = android.os.SystemClock::elapsedRealtime,
            read = {
                val session = requireSession(userId)
                client.readBootstrap(session, observe = false)
            }
        ) ?: return false
        val session = requireSession(userId)
        if (!pending.matches(userId, observed)) {
            // A different reset won. Preserve the staged attempt until the user recovers this epoch.
            if (observed.syncV2ResetScope != null) observeBootstrap(session, observed)
            return false
        }
        return syncMutex.withLock {
            synchronized(syncStateLock) {
                checkApprovalOwner(session)
                observeResetBootstrap(session, observed)
                val key = pending.key
                try { keyManager.saveVerifiedKeys(userId, mapOf(pending.version to key)) }
                finally { key.fill(0) }
                observeBootstrap(session, observed)
            }
            resumeResetWithKey(session, observed)
            persistCloudReset(userId, null)
            true
        }
    }

    private suspend fun stageResetSources(session: PhoneAccountSession, bootstrap: CloudBootstrap?) =
        withContext(Dispatchers.IO) {
            checkApprovalOwner(session)
            val room = requireNotNull(syncV2Database).invoke()
            com.lightningstudio.watchrss.phone.connection.bluetooth.B2RoomStore.withJournalLane(room) {
                checkApprovalOwner(session)
                val database = room.openHelper.writableDatabase
                val binaryScope = com.lightningstudio.watchrss.phone.connection.bluetooth.b2.B2Digests
                    .account(client.backendBaseUrl, session.userId)
                val sources = com.lightningstudio.watchrss.phone.syncv2.SyncV2ResetSources
                if (sources.pinUnconfirmedBluetooth(database, appContext.filesDir, binaryScope)) {
                    throw IllegalStateException("reset_bluetooth_pending")
                }
                sources.stage(database, keyManager, session.userId, bootstrap?.syncV2ResetScope, appContext.filesDir)
            }
        }


    suspend fun resetCloudLibrary(confirmationPhrase: String): CloudLibraryResetResult =
        syncMutex.withLock {
            check(!usesSyncV2) { "此云端操作当前不可用" }
            require(isCloudLibraryDeleteConfirmed(confirmationPhrase)) {
                "请输入“$CLOUD_LIBRARY_DELETE_PHRASE”确认"
            }
            val session = requireSession()
            update(CloudSyncPhase.CHECKING, "正在永久删除云端资料库")
            val result = client.resetLibrary(session)
            try {
                withContext(Dispatchers.IO) {
                    keyManager.clearAccountKeys(session.userId)
                    settings.clearScope()
                    client.forgetEpoch(session)
                    pairingEpochState.value = null
                    uploader.clearScope(client.scopeId(session))
                    cache.clear(client.scopeId(session))
                    recordStore.clear(client.scopeId(session))
                }
            } catch (error: Exception) {
                update(CloudSyncPhase.ERROR, "云端资料库已删除，但本机云状态清理失败")
                throw IllegalStateException(
                    "云端资料库已删除，但本机云状态清理失败：${error.message.orEmpty()}",
                    error
                )
            }
            update(CloudSyncPhase.IDLE, "云端资料库已删除，本机资料仍保留")
            result
        }

    suspend fun cloudRecordSyncEnabled(expectedUserId: String): Boolean = approvalMutex.withLock {
        val session = requireSession()
        check(session.userId == expectedUserId) { "账号已切换，请重新操作" }
        val bootstrap = client.bootstrap(session)
        checkCloudEpoch(session, bootstrap.libraryEpoch)
        val page = client.recordPage(session, "0") ?: throw CloudRecordsUnavailableException()
        checkCloudEpoch(session, bootstrap.libraryEpoch)
        when (page.opt("formatVersion")) {
            0 -> false
            1 -> true
            else -> error("云端状态同步协议不受支持，请升级手机端")
        }
    }

    suspend fun enableCloudRecordSync(confirmed: Boolean, expectedUserId: String, expectedEpoch: String): Boolean {
        if (!confirmed) return false
        return approvalMutex.withLock {
            val session = requireSession()
            check(session.userId == expectedUserId) { "账号已切换，请重新操作" }
            val bootstrap = client.bootstrap(session)
            checkCloudEpoch(session, expectedEpoch)
            check(bootstrap.libraryEpoch == expectedEpoch) { "云端资料库已变化，请重新确认" }
            check(hasLocalAccountKey()) { "请先授权此手机解密云备份" }
            verifyLocalKeys(session, bootstrap)
            client.consentRecords(session, true, expectedEpoch)
            checkCloudEpoch(session, expectedEpoch)
            true
        }
    }

    suspend fun prepareFirstDevice(): RecoveryKeySetup = approvalMutex.withLock {
        requireCloudSyncEntry()
        val session = requireSession(); val bootstrap = client.bootstrap(session)
        requireCloudFirstActivationAllowed(bootstrap)
        keyManager.createRecoverySetup(session.userId, keyVersion = bootstrap.keyVersionFloor + 1).also {
            pendingSetup?.pendingKey?.fill(0); pendingSetup = it; pendingSetupOwner = session.userId; pendingSetupEpoch = bootstrap.libraryEpoch
        }
    }
    fun discardRecoverySetup() {
        pendingSetup?.pendingKey?.fill(0); pendingSetup = null; pendingSetupOwner = null; pendingSetupEpoch = null
    }
    private fun checkSetup(session: PhoneAccountSession, setup: RecoveryKeySetup, words: List<String>) {
        check(pendingSetup === setup && pendingSetupOwner == session.userId && pendingSetupEpoch == client.epoch(session)) { "恢复词准备已失效，请重新开始" }
        require(setup.pendingKey.size == 32 && setup.words.map { it.lowercase() } == words.map { it.trim().lowercase() }) { "24词恢复密钥确认不一致" }
        settings.requireUploadOwner(session.userId)
    }
    suspend fun activateFirstDevice(setup: RecoveryKeySetup, confirmedWords: List<String>) = approvalMutex.withLock {
        requireCloudSyncEntry()
        val session = requireSession(); val bootstrap = client.bootstrap(session); checkSetup(session, setup, confirmedWords)
        val key = setup.pendingKey; val version = setup.envelope.keyVersion
        if (bootstrap.keyCommitments.isNotEmpty()) {
            verifyKeys(session, bootstrap, mapOf(version to key))
            require(isCloudKeySetupComplete(bootstrap.keyEnvelopes, bootstrap.devices, deviceId, version))
            keyManager.saveAccountKey(session.userId, version, key, true); key.fill(0); pendingSetup = null
            return@withLock
        }
        requireCloudFirstActivationAllowed(bootstrap)
        client.registerDevice(session, deviceId, "手机 · ${Build.MODEL}", keyManager.devicePublicKeySpki(session.userId, deviceId), version,
            CloudProtocolV2.attestation(key, session.userId, bootstrap.libraryEpoch, deviceId, keyManager.devicePublicKeySpki(session.userId, deviceId).base64Bytes()), version, expectedEpoch = bootstrap.libraryEpoch)
        client.rotate(session, rotationBody(session, bootstrap, setup, null), bootstrap.libraryEpoch)
        checkApprovalOwner(session)
        val accepted = client.bootstrap(session)
        verifyKeys(session, accepted, mapOf(version to key))
        keyManager.saveAccountKey(session.userId, version, key, true)
        key.fill(0); pendingSetup = null
    }
    internal suspend fun recoverWithEntropy(entropy: ByteArray) = approvalMutex.withLock {
        requireCloudSyncEntry()
        val session = requireSession(); val bootstrap = client.bootstrap(session)
        if (pendingCloudReset(session.userId)?.oldEpoch == bootstrap.libraryEpoch) {
            throw CloudResetUiFailure(CLOUD_RESET_UNCONFIRMED)
        }
        val recovery = bootstrap.keyEnvelopes.filter { it.recipientType == "recovery" }.map { it.envelope }
        if (bootstrap.keyCommitments.isEmpty()) {
            val recovered = linkedMapOf<Int, ByteArray>()
            try {
                recovery.sortedBy { it.keyVersion }.forEach { recovered[it.keyVersion] = CloudKeyEnvelopeCodec.unwrapRecoveryEnvelope(it, session.userId, entropy) }
                require(recovered.isNotEmpty()) { "账号没有恢复密钥" }
                if (!legacyMigrationHasCompleteKeySet(bootstrap, recovered.keys)) throw CloudLegacyMigrationPendingException()
                client.registerDevice(session, deviceId, "手机 · ${Build.MODEL}", keyManager.devicePublicKeySpki(session.userId, deviceId), recovered.keys.max(), expectedEpoch = bootstrap.libraryEpoch)
                val rows = recovered.toSortedMap().map { (v,k) ->
                    val commitment = CloudProtocolV2.commitment(k, session.userId, bootstrap.libraryEpoch, v)
                    CloudKeyCommitment(v, commitment, if(v == recovered.keys.min()) null else CloudProtocolV2.rotationProof(requireNotNull(recovered[v-1]), session.userId, bootstrap.libraryEpoch, v, commitment))
                }
                storeLegacyCommitments(client, session, deviceId, rows, bootstrap.libraryEpoch)
                val current = client.bootstrap(session); verifyKeys(session, current, recovered); checkApprovalOwner(session)
                keyManager.saveVerifiedKeys(session.userId, recovered)
            } finally { recovered.values.forEach { it.fill(0) } }
        } else keyManager.recoverWithEntropy(session.userId, entropy, recovery) {
            verifyKeys(session, bootstrap, it)
            checkApprovalOwner(session)
        }
        entropy.fill(0)
        checkCloudEpoch(session, bootstrap.libraryEpoch)
        if (bootstrap.syncV2ResetScope != null) {
            syncMutex.withLock { finishCloudResetRecovery(session, bootstrap) }
        } else {
            registerCurrentDevice(session, bootstrap.libraryEpoch); storeEnvelopeForCurrentDevice(session, bootstrap.libraryEpoch)
        }
    }
    private suspend fun finishCloudResetRecovery(session: PhoneAccountSession, bootstrap: CloudBootstrap) {
        resumeResetWithKey(session, bootstrap)
        pendingCloudReset(session.userId)?.let {
            if (!it.matches(session.userId, bootstrap)) {
                keyManager.syncV2Write(session.userId, "cloud-reset-superseded/${it.nextEpoch}", it.encode())
            }
            persistCloudReset(session.userId, null)
        }
        syncAfterCloudStorageReset()
    }

    private fun checkCloudEpoch(session: PhoneAccountSession, epoch: String) {
        checkApprovalOwner(session)
        if (client.knownEpoch(session) != epoch) throw CloudTrustException()
    }
    private fun checkApprovalOwner(session: PhoneAccountSession) {
        check((operationGeneration.get()?.let { it == accountGeneration } != false) &&
            accountRepository.session.value?.userId == session.userId &&
            (!accountRepository.cloudSessionChanging || releasingCloudAuthorization.get() == true)
        ) { ACCOUNT_CHANGED }
    }
    suspend fun requestDeviceApproval(expectedEpoch: String? = null, expectedUserId: String? = null): CloudBootstrap {
        requireCloudSyncEntry()
        val session = requireSession(expectedUserId); val bootstrap = client.bootstrap(session)
        checkCloudEpoch(session, expectedEpoch ?: bootstrap.libraryEpoch)
        registerCurrentDevice(session, expectedEpoch ?: bootstrap.libraryEpoch)
        update(CloudSyncPhase.NEEDS_RECOVERY, "请使用恢复词或设备审批 v2", bootstrap.member)
        return bootstrap
    }
    suspend fun acceptDeviceApproval(expectedUserId: String? = null): Boolean {
        requireCloudSyncEntry()
        val session = requireSession(expectedUserId); validatedBootstrap(session)
        return keyManager.hasAccountKey(session.userId)
    }
    suspend fun approveDevice(recipientDeviceId: String) {
        val session = requireSession(); val bootstrap = validatedBootstrap(session)
        require(!recipientDeviceId.startsWith("reader-migration-")) { "阅读迁移虚拟设备不能审批" }
        val target = bootstrap.devices.firstOrNull { it.deviceId == recipientDeviceId && it.revokedAt == null } ?: error("设备不存在")
        require(deviceAuthenticated(session, bootstrap, target)) { "设备需要重新批准，请核对显示码" }
        distributeMissing(session, bootstrap, listOf(target))
    }
    private suspend fun distributeMissing(session: PhoneAccountSession, bootstrap: CloudBootstrap, targets: List<RegisteredCloudDevice> = bootstrap.devices, expectedEpoch: String = bootstrap.libraryEpoch) {
        checkCloudEpoch(session, expectedEpoch)
        val rejected = mutableListOf<RegisteredCloudDevice>()
        targets.filter { it.revokedAt == null && !it.deviceId.startsWith("reader-migration-") }.forEach { target ->
            if (!deviceAuthenticated(session, bootstrap, target)) { rejected += target; return@forEach }
            keyManager.keyVersions(session.userId).forEach { version ->
                if (bootstrap.keyEnvelopes.any { it.recipientDeviceId == target.deviceId && it.envelope.keyVersion == version }) return@forEach
                val key = requireNotNull(keyManager.getAccountKey(session.userId, version))
                try { checkApprovalOwner(session); client.storeDeviceEnvelope(session, target.deviceId, deviceId,
                    CloudKeyEnvelopeCodec.createDeviceEnvelope(key, session.userId, target.deviceId, CloudKeyEnvelopeCodec.decodeP256PublicKey(target.publicKeySpki), version), expectedEpoch) }
                finally { key.fill(0) }
            }
        }
        _needsReapproval.value = bootstrap.devices.filter { it.revokedAt == null && !it.deviceId.startsWith("reader-migration-") && !deviceAuthenticated(session, bootstrap, it) }
    }
    private fun rotationBody(session: PhoneAccountSession, bootstrap: CloudBootstrap, setup: RecoveryKeySetup, previous: ByteArray?): JSONObject {
        return cloudRotationBody(session.userId, bootstrap.libraryEpoch, deviceId,
            keyManager.devicePublicKeySpki(session.userId, deviceId), setup, previous)
    }
    /** R2: one recovery entropy covers every version; retry an interrupted atomic write in memory. */
    suspend fun rotateAccountKey(words: List<String>): Int = approvalMutex.withLock {
        val session = requireSession(); val initial = validatedBootstrap(session)
        registerCurrentDevice(session, initial.libraryEpoch)
        val bootstrap = client.bootstrap(session)
        checkCloudEpoch(session, initial.libraryEpoch)
        val latest = bootstrap.keyEnvelopes.filter { it.recipientType == "recovery" }.maxBy { it.envelope.keyVersion }.envelope
        val entropy = RecoveryWords.decode(words)
        try {
            val recovered = CloudKeyEnvelopeCodec.unwrapRecoveryEnvelope(latest, session.userId, entropy)
            val current = requireNotNull(keyManager.getAccountKey(session.userId, latest.keyVersion))
            try { require(recovered.contentEquals(current)) { "恢复词不匹配" } } finally { recovered.fill(0); current.fill(0) }
            distributeMissing(session, bootstrap)
            checkApprovalOwner(session); settings.requireUploadOwner(session.userId)
            var setup = pendingRotation?.takeIf { pendingRotationOwner == session.userId && pendingRotationEpoch == bootstrap.libraryEpoch }
            if (setup == null) {
                pendingRotation?.pendingKey?.fill(0)
                val v = keyManager.currentKeyVersion(session.userId) + 1
                val key = ByteArray(32).also(SecureRandom()::nextBytes)
                setup = RecoveryKeySetup(pendingKey = key, words = words.toList(), envelope = CloudKeyEnvelopeCodec.createRecoveryEnvelope(key, session.userId, v, entropy))
                pendingRotation = setup; pendingRotationOwner = session.userId; pendingRotationEpoch = bootstrap.libraryEpoch
            }
            val previous = requireNotNull(keyManager.getAccountKey(session.userId, setup.envelope.keyVersion - 1))
            try {
                val existing = bootstrap.keyCommitments.firstOrNull { it.keyVersion == setup.envelope.keyVersion }
                if (existing == null) client.rotate(session, rotationBody(session, bootstrap, setup, previous), bootstrap.libraryEpoch)
                else if (!CloudProtocolV2.equal(existing.commitment, CloudProtocolV2.commitment(setup.pendingKey, session.userId, bootstrap.libraryEpoch, setup.envelope.keyVersion))) {
                    setup.pendingKey.fill(0); pendingRotation = null
                    error("轮换版本已被其他设备使用，请重新开始")
                }
            } catch (e: CloudHttpException) {
                if (e.status == 409) { setup.pendingKey.fill(0); pendingRotation = null }
                throw e
            } finally { previous.fill(0) }
            checkApprovalOwner(session)
            val keys = localKeys(session).toMutableMap(); keys[setup.envelope.keyVersion] = setup.pendingKey.copyOf()
            try { verifyKeys(session, client.bootstrap(session), keys); keyManager.saveVerifiedKeys(session.userId, keys) }
            finally { keys.values.forEach { it.fill(0) } }
            setup.pendingKey.fill(0); pendingRotation = null
            try { distributeMissing(session, client.bootstrap(session), expectedEpoch = bootstrap.libraryEpoch) }
            catch (e: Exception) { if (e is CancellationException) throw e; _keyWarning.value = "密钥已轮换，设备信封等待补发" }
            setup.envelope.keyVersion
        } finally { entropy.fill(0) }
    }
    suspend fun resumeKeyDistribution() { val session = requireSession(); distributeMissing(session, validatedBootstrap(session)) }

    suspend fun revokeDevice(deviceId: String) =
        withContext(operationGeneration.asContextElement(accountGeneration)) {
            require(deviceId != this@PhoneCloudSyncService.deviceId) { "不能在当前设备上撤销自己" }
            client.revokeDevice(requireSession(), deviceId)
        }

    suspend fun reregisterCurrentDevice() = approvalMutex.withLock {
        check(_deviceRegistrationConflict.value) { "本机无需重新登记" }
        val session = requireSession(); val expectedEpoch = client.epoch(session)
        reregisterCloudDevice(
            revokeRemote = { client.revokeDevice(session, deviceId, expectedEpoch); checkCloudEpoch(session, expectedEpoch) },
            replaceIdentity = {
                synchronized(syncStateLock) {
                    checkCloudEpoch(session, expectedEpoch)
                    clearCloudScope(session, "device_reregistration")
                }
            },
            registerReplacement = {
                val bootstrap = client.bootstrap(session)
                checkCloudEpoch(session, expectedEpoch)
                registerCurrentDevice(session, bootstrap.libraryEpoch)
            }
        )
        update(CloudSyncPhase.NEEDS_RECOVERY, "本机已重新登记，请使用恢复词或设备授权")
    }

    internal val priorityGate = com.lightningstudio.watchrss.phone.offline.DownloadPriorityGate()
    internal val uploadProgressTracker = com.lightningstudio.watchrss.phone.syncv3.SyncV3UploadProgressTracker()
    val uploadStates: StateFlow<Map<String, com.lightningstudio.watchrss.phone.offline.OfflineDownloadState.Uploading>>
        get() = uploadProgressTracker.states
    internal var onSyncV3CatalogSynced: () -> Unit = {}
    private val readingPriority = CloudReadingPriority(priorityGate)
    private val readingManifests = object : LinkedHashMap<String, CloudSnapshotManifest>(4, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CloudSnapshotManifest>?) = size > 4
    }

    private val ownPublicationManifests = object : LinkedHashMap<String, CloudSnapshotManifest>(4, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CloudSnapshotManifest>?) = size > 128
    }

    /** Foreground reads bypass the bulk-sync lock. Bulk transfers yield between chunks. */
    suspend fun loadArticleForReading(articleId: String): com.lightningstudio.watchrss.phone.data.db.PhoneArticleEntity? =
        withContext(Dispatchers.IO) {
            val article = repository.getArticleForReading(articleId) ?: return@withContext null
            val legacyFlatEpub = article.url.contains("/import-epub/") && article.contentHtml.isNullOrBlank() &&
                article.contentText.isNotBlank() && !article.contentText.contains('\n') && article.contentText.length > 280 &&
                !com.lightningstudio.watchrss.phone.data.local.isArticleContentMarker(article.contentText)
            if (com.lightningstudio.watchrss.phone.BuildConfig.DEBUG) android.util.Log.d("WatchRssBody", "open textChars=${article.contentText.length} html=${!article.contentHtml.isNullOrBlank()} legacyFlat=$legacyFlatEpub deleted=${article.deleted}")
            if (article.deleted) return@withContext article
            val isImported = com.lightningstudio.watchrss.phone.data.model.ImportedContentIds.isImportedContentUrl(article.url)
            if (!isImported && repository.repairPlaceholderWebBody(article)) {
                return@withContext repository.getArticle(articleId) ?: article
            }
            if (!legacyFlatEpub && repository.hasReadableLocalArticleBody(articleId)) return@withContext article
            if (!isImported) {
                // Cloud-only bookmark / article whose body hasn't been persisted locally yet: fetch at Priority 1.
                val session = accountRepository.session.value
                if (session != null && session.isUsableForAuthentication && syncV3Activated(session)) {
                    priorityGate.withCatalogOrForeground {
                        runCatching {
                            downloadSyncV3ArticleOffline(articleId, beforeChunk = {}, onProgress = {})
                        }
                    }
                    return@withContext repository.getArticle(articleId) ?: article
                }
                return@withContext article
            }
            if (usesSyncV2) {
                val session = accountRepository.session.value
                if (session != null && session.isUsableForAuthentication && syncV3Activated(session)) {
                    priorityGate.withCatalogOrForeground {
                        val parentBookId = repository.bookIdForArticle(articleId)
                        if (parentBookId != null) {
                            downloadSyncV3BookOffline(parentBookId, beforeChunk = {}, onProgress = {})
                        } else {
                            downloadSyncV3ArticleOffline(articleId, beforeChunk = {}, onProgress = {})
                        }
                    }
                    val restored = repository.getArticle(articleId) ?: throw MissingCloudBodyException()
                    if (!restored.deleted && !repository.hasReadableImportedArticleBody(articleId)) {
                        throw MissingCloudBodyException()
                    }
                    return@withContext restored
                }
                priorityGate.withCatalogOrForeground {
                    restoreCurrentLibrary()
                }
                val restored = repository.getArticle(articleId) ?: throw MissingCloudBodyException()
                if (!restored.deleted && !repository.hasReadableImportedArticleBody(articleId)) {
                    throw MissingCloudBodyException()
                }
                return@withContext restored
            }
            val session = requireSession()
            validatedBootstrap(session)
            readingPriority.foreground {
                try {
                    restoreArticleBody(session, article, readingHeads(session), foreground = true)
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    if (com.lightningstudio.watchrss.phone.BuildConfig.DEBUG) android.util.Log.w("WatchRssBody", "reading failed: ${error.javaClass.simpleName}" + if (error is CloudHttpException) " status=${error.status}" else "")
                    if (!legacyFlatEpub) throw error
                }
                checkApprovalOwner(session)
                repository.getArticle(articleId)?.also { restored ->
                    if (!legacyFlatEpub && !restored.deleted && !repository.hasReadableImportedArticleBody(articleId)) {
                        throw MissingCloudBodyException()
                    }
                }
            }
        }

    // The normal native heads endpoint deliberately hides reader projections.
    // The authorized history endpoint includes them; keep only each device's latest head.
    private suspend fun readingHeads(session: PhoneAccountSession): List<CloudSnapshotHead> =
        client.snapshotHistory(session).groupBy { it.sourceDeviceId }.values.map { rows -> rows.maxBy { it.deviceSequence } }

    private suspend fun yieldToReading() {
        readingPriority.awaitBackgroundTurn()
    }

    private suspend fun restoreArticleBody(
        session: PhoneAccountSession,
        article: com.lightningstudio.watchrss.phone.data.db.PhoneArticleEntity,
        heads: List<CloudSnapshotHead>,
        foreground: Boolean = false
    ) {
        val expectedEpoch=client.epoch(session)
        val hash = CloudSnapshotCodec.sha256(article.articleId.toByteArray()).take(32)
        val version = CloudSnapshotCodec.sha256((article.contentHash.ifBlank { article.updatedAt.toString() }).toByteArray()).take(32)
        val name = "reader/$hash/$version.txt"
        for (head in heads.sortedWith(compareByDescending<CloudSnapshotHead> { it.sourceDeviceId.startsWith("reader-migration-") }.thenByDescending { it.completedAt ?: "" })) {
            if (!foreground) yieldToReading()
            checkApprovalOwner(session)
            val key = keyManager.getAccountKey(session.userId, head.keyVersion) ?: continue
            val cacheKey = "${session.userId}:${head.id}"
            val manifest = synchronized(readingManifests) { readingManifests[cacheKey] } ?: run {
                val encrypted = cache.loadManifest(client.scopeId(session), head.id) ?: run {
                    val remote = client.snapshot(session, head.id, manifestOnly = true)
                    client.download(remote.manifestSignedUrl, head.manifestSizeBytes, head.manifestSha256)
                }
                decodeCloudObject(head.id,"manifest") { codec.decryptManifest(key, head.id, encrypted) }.also {
                    validateCloudManifestHead(it, head)
                    checkApprovalOwner(session)
                    synchronized(readingManifests) { readingManifests[cacheKey] = it }
                }
            }
            if (com.lightningstudio.watchrss.phone.BuildConfig.DEBUG && foreground) android.util.Log.d("WatchRssBody", "manifest projection=${head.sourceDeviceId.startsWith("reader-migration-")} total=${manifest.objects.size} versions=${manifest.objects.count { it.name.startsWith("reader/$hash/") }} exact=${manifest.objects.any { it.name == name }}")
            val descriptor = manifest.objects.firstOrNull { it.name == name } ?: continue
            if (cloudObjectDiagnosticId(head.id,descriptor.name) in settings.abandonedRestoreIds(head.id)) continue
            if (com.lightningstudio.watchrss.phone.BuildConfig.DEBUG && foreground) android.util.Log.d("WatchRssBody", "matched chapter chunks=${descriptor.chunks.size} bytes=${descriptor.originalBytes}")
            require(descriptor.originalBytes in 0..16L * 1024 * 1024 && descriptor.chunks.size <= 4096) { "章节过大，请稍后通过完整同步恢复" }
            val chunks = mutableMapOf<String, ByteArray>()
            for (chunk in manifest.chunksFor(descriptor)) {
                if (!foreground) yieldToReading()
                checkApprovalOwner(session)
                require(chunk.ciphertextBytes in 1..(17 * 1024 * 1024))
                val encrypted = cache.loadChunk(client.scopeId(session), chunk.ciphertextSha256) ?: run {
                    val remote = client.snapshot(session, head.id, chunk = chunk.ciphertextSha256)
                        .chunks.firstOrNull { it.sha256 == chunk.ciphertextSha256 }
                        ?: throw java.io.IOException("云对象块列表暂不完整，请稍后重试")
                    require(remote.sizeBytes == chunk.ciphertextBytes.toLong())
                    client.download(remote.signedUrl, remote.sizeBytes, remote.sha256)
                }
                chunks[chunk.ciphertextSha256] = encrypted
            }
            val text = try { decodeCloudObject(head.id,descriptor.name) {
                codec.restoreObjects(key, manifest.objectSubset(listOf(descriptor))) { chunks.getValue(it) }
                    .getValue(name).toString(Charsets.UTF_8)
            } } catch (error: Exception) {
                checkCloudEpoch(session,expectedEpoch)
                if (!permanentCloudRestoreFailure(error) || !recoverablePrivateFailure(error)) throw error
                val settled=settleCloudRestoreWarnings(settings,head.id,listOf(cloudPrivateObjectWarning(head.id,descriptor.name,error))) { checkCloudEpoch(session,expectedEpoch) }
                _restoreWarnings.value += settled.visible
                continue
            }
            checkApprovalOwner(session)
            if (article.contentText.isNotEmpty()) {
                val whitespace = Regex("\\s+")
                require(article.contentText.replace(whitespace, "") == text.replace(whitespace, "")) { "正文版本不一致" }
            }
            repository.fillMissingCloudBody(article, text) { checkApprovalOwner(session) }
            return
        }
        throw MissingCloudBodyException()
    }

    private val bluetoothFence=BluetoothAutomaticCloudFence()
    private fun droppedOwnKeyHead(session:PhoneAccountSession,head:CloudSnapshotHead):Boolean =
        head.sourceDeviceId==deviceId && head.keyVersion<keyManager.currentKeyVersion(session.userId) &&
            head.keyVersion !in keyManager.keyVersions(session.userId)
    fun setBluetoothSyncActive(active:Boolean) {bluetoothFence.setActive(active)}
    internal fun deferBluetoothBodyRetry() { bluetoothFence.deferBodyRetry() }
    val hasDeferredBluetoothSync:Boolean get()=bluetoothFence.needsResume

    private suspend fun prepareCloudSyncKeys(session: PhoneAccountSession, bootstrap: CloudBootstrap): CloudBootstrap {
        if (keyManager.hasAccountKey(session.userId)) return bootstrap
        requestDeviceApproval(bootstrap.libraryEpoch, session.userId)
        if (!acceptDeviceApproval(session.userId)) {
            error("当前设备尚未获得云端解密密钥，请在其他已登录设备上批准后重试")
        }
        val refreshed = client.bootstrap(session)
        checkCloudEpoch(session, bootstrap.libraryEpoch)
        return refreshed
    }

    private fun hasSyncV3HeadRuntime(session: PhoneAccountSession): Boolean =
        syncV3Activated(session) && hasTrustedCloudKey(session) &&
            trustedBootstrap?.let { bootstrap ->
                bootstrap.member.readable && bootstrap.devices.any { it.deviceId == deviceId && it.revokedAt == null }
            } == true

    internal fun hasCloudHeadRuntime(): Boolean = usesSyncV2 &&
        accountRepository.session.value?.let {
            !cloudResetPaused(it) && (hasSyncV3HeadRuntime(it) || syncV2Product.hasHeadRuntimeFor(it.userId))
        } == true

    internal suspend fun pollCloudHead(poller: PhoneCloudHeadPoller, enabled: () -> Boolean): Boolean =
        withContext(Dispatchers.IO + operationGeneration.asContextElement(accountGeneration)) {
            syncMutex.run(false, { false }) {
                val session = accountRepository.session.value ?: return@run false
                fun allowed() = enabled() && session.isUsableForAuthentication && accountRepository.hasUsableSession &&
                    !accountRepository.cloudSessionChanging && accountRepository.session.value?.userId == session.userId &&
                    usesSyncV2 && !paused.value && !cloudResetPaused(session) && !bluetoothFence.active &&
                    !libraryOwnerConflict(session.userId) && canOpenCloudSync()
                if (!allowed()) return@run false
                suspend fun recover() = poller.recoverRuntime {
                    if (!allowed()) return@recoverRuntime false
                    syncUnderLock(manual = false, restoreCurrent = false, expectedUserId = session.userId)
                    if (!allowed()) return@recoverRuntime false
                    if (syncV3Activated(session)) hasSyncV3HeadRuntime(session)
                    else syncV2Product.headOwner(session.userId) != null
                }
                val bootstrap = trustedBootstrap ?: return@run recover()
                if (!bootstrap.member.readable || bootstrap.devices.any { it.deviceId == deviceId && it.revokedAt != null })
                    return@run false
                if (syncV3Activated(session)) {
                    if (!hasSyncV3HeadRuntime(session)) return@run recover()
                    return@run pollSyncV3Head(poller, session, bootstrap, ::allowed)
                }
                val owner = syncV2Product.headOwner(session.userId) ?: return@run recover()
                val approved = bootstrap.devices.any {
                    it.deviceId == deviceId && it.revokedAt == null && deviceAuthenticated(session, bootstrap, it)
                }
                if (!approved) return@run false
                fun eligible() = allowed() && syncV2Product.headOwner(session.userId) == owner
                poller.check(
                    owner = owner,
                    probe = headProbe@{ etag ->
                        try {
                            withContext(kotlinx.coroutines.CoroutineName("Cloud head request")) probe@{
                                val job = currentCoroutineContext()[kotlinx.coroutines.Job]!!
                                if (!bluetoothFence.startHeadProbe(job)) return@probe null
                                try {
                                    client.withAccountHeadSession(session.userId) { token ->
                                        if (eligible()) {
                                            val header = token?.takeIf { it.isNotBlank() }?.let { "Bearer $it" }
                                            syncV2Product.probeHead(owner, etag, header)
                                        } else null
                                    }
                                } finally {
                                    bluetoothFence.finishHeadProbe(job)
                                }
                            }
                        } catch (error: SyncV2CloudError) {
                            if (error.code == "device_revoked" && eligible()) {
                                invalidateEpoch(session, "cloud_device_revoked")
                                return@headProbe null
                            }
                            if (!cloudResetPaused(session)) throw error
                            syncV2Product.release()
                            null
                        } catch (_: CancellationException) {
                            currentCoroutineContext().ensureActive()
                            null
                        } catch (_: IllegalStateException) {
                            // The live runtime may have been released while the request was in flight.
                            null
                        }
                    },
                    sync = {
                        if (!eligible()) CloudHeadSyncOutcome.RETRY else try {
                            traceSync("sync-request")
                            val result = syncUnderLock(manual = false, restoreCurrent = false, expectedUserId = session.userId)
                            when {
                                result.completed -> CloudHeadSyncOutcome.COMPLETE
                                result.outcome?.errorCode == "pending_choice" -> CloudHeadSyncOutcome.AWAITING_CHOICE
                                else -> CloudHeadSyncOutcome.RETRY
                            }
                        } catch (_: Exception) {
                            currentCoroutineContext().ensureActive()
                            CloudHeadSyncOutcome.RETRY
                        }
                    },
                    pendingLocal = {
                        eligible() && try {
                            syncV2Product.hasPendingHeadPublication(owner)
                        } catch (_: IllegalStateException) {
                            false
                        }
                    },
                    awaitingChoice = { syncV2Product.uiPort.value?.state?.value?.choice != null }
                )
            }
        }

    private suspend fun pollSyncV3Head(
        poller: PhoneCloudHeadPoller,
        session: PhoneAccountSession,
        bootstrap: CloudBootstrap,
        enabled: () -> Boolean
    ): Boolean {
        val owner = listOf("v3", client.scopeId(session), session.userId, deviceId, bootstrap.libraryEpoch)
        fun eligible() = enabled() && hasSyncV3HeadRuntime(session) &&
            trustedBootstrap?.libraryEpoch == bootstrap.libraryEpoch
        return poller.check(
            owner = owner,
            networkHandle = appContext.getSystemService(android.net.ConnectivityManager::class.java)?.activeNetwork?.networkHandle,
            probe = headProbe@{ _ ->
                try {
                    withContext(kotlinx.coroutines.CoroutineName("Cloud v3 head request")) probe@{
                        val job = currentCoroutineContext()[kotlinx.coroutines.Job]!!
                        if (!bluetoothFence.startHeadProbe(job)) return@probe null
                        try {
                            if (!eligible()) return@probe null
                            val status = client.syncV3(session).status()
                            if (!eligible()) return@probe null
                            syncV3HeadReply(status)
                        } finally {
                            bluetoothFence.finishHeadProbe(job)
                        }
                    }
                } catch (error: SyncV3HttpError) {
                    when {
                        error.code == "device_revoked" && eligible() -> {
                            invalidateEpoch(session, "cloud_device_revoked")
                            null
                        }
                        error.status == 429 -> CloudHeadReply.RateLimited(error.retryMillis)
                        error.status == 503 && error.reason == "disabled" -> CloudHeadReply.Disabled
                        error.status == 404 -> CloudHeadReply.Unsupported
                        error.status >= 500 || error.status == 408 -> throw java.io.IOException(error.code, error)
                        else -> null
                    }
                } catch (error: PhoneAccountTemporarilyUnavailable) {
                    CloudHeadReply.RateLimited(error.retryAfterMillis)
                } catch (_: CloudDeviceAuthorizationException) {
                    null
                } catch (error: CloudDeviceSessionRefreshException) {
                    throw java.io.IOException(error.message, error)
                } catch (error: PhoneLoginRequired) {
                    throw java.io.IOException(error.message, error)
                } catch (error: PhoneDeviceVerificationRequired) {
                    throw java.io.IOException(error.message, error)
                } catch (_: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    null
                } catch (error: com.lightningstudio.watchrss.phone.syncv3.SyncV3Error) {
                    if (error.code == "client_response_invalid" || error.code == "client_response_limit") {
                        throw java.io.IOException(error.code, error)
                    }
                    null
                } catch (_: IllegalStateException) {
                    null
                }
            },
            sync = {
                if (!eligible()) CloudHeadSyncOutcome.RETRY else try {
                    traceSync("sync-request")
                    val result = syncUnderLock(manual = false, restoreCurrent = false, expectedUserId = session.userId)
                    when {
                        result.completed || result.outcome?.errorCode == "migrating" -> CloudHeadSyncOutcome.COMPLETE
                        result.outcome?.errorCode == SyncV3PendingReason.MISSING_BODY.code ||
                            result.outcome?.errorCode == SyncV3PendingReason.ATTACHMENT_RECOVERY.code -> CloudHeadSyncOutcome.MISSING_BODY
                        else -> CloudHeadSyncOutcome.RETRY
                    }
                } catch (_: Exception) {
                    currentCoroutineContext().ensureActive()
                    CloudHeadSyncOutcome.RETRY
                }
            },
            pendingLocal = {
                eligible() && poller.recoveryDue(owner) {
                    try {
                        val database = requireNotNull(syncV2Database).invoke()
                        hasPendingSyncV3NoteRecovery(database.openHelper.readableDatabase, client.scopeId(session))
                    } catch (_: android.database.sqlite.SQLiteException) {
                        // A busy database must not end the foreground polling coroutine.
                        false
                    }
                }
            }
        )
    }

    internal suspend fun syncDebouncedChanges(fast: Boolean): PhoneCloudSyncResult {
        if (fast) bluetoothFence.cancelHeadProbe()
        return syncNow(manual = false, restoreCurrent = false, expectedUserId = accountRepository.session.value?.userId,
            waitForLock = fast)
    }

    internal suspend fun syncAfterLocalChange(
        expectedUserId: String? = accountRepository.session.value?.userId
    ): PhoneCloudSyncResult {
        bluetoothFence.cancelHeadProbe()
        return syncNow(
            manual = false,
            restoreCurrent = false,
            expectedUserId = expectedUserId,
            waitForLock = true
        )
    }

    suspend fun syncNow(
        manual: Boolean = false,
        expectedUserId: String? = accountRepository.session.value?.userId
    ): PhoneCloudSyncResult = syncNow(manual, restoreCurrent = false, expectedUserId = expectedUserId)

    internal suspend fun restoreCurrentLibrary(
        expectedUserId: String? = accountRepository.session.value?.userId
    ): PhoneCloudSyncResult = syncNow(manual = true, restoreCurrent = true, expectedUserId = expectedUserId)

    private suspend fun syncNow(
        manual: Boolean, restoreCurrent: Boolean, expectedUserId: String?, waitForLock: Boolean = false
    ): PhoneCloudSyncResult = withContext(Dispatchers.IO + operationGeneration.asContextElement(accountGeneration)) {
        check(!restoreCurrent || usesSyncV2) { "当前云端资料库恢复不可用" }
        if(!manual && bluetoothFence.active)return@withContext PhoneCloudSyncResult(0,0,0,false,0)
        traceSync("sync-request")
        syncMutex.run(manual || waitForLock, { PhoneCloudSyncResult(0, 0, 0, false, 0) }) {
            syncUnderLock(manual, restoreCurrent, expectedUserId)
        }
    }

    private suspend fun syncUnderLock(
        manual: Boolean, restoreCurrent: Boolean, expectedUserId: String?
    ): PhoneCloudSyncResult = kotlinx.coroutines.coroutineScope {
        val automaticJob = if (manual) null else coroutineContext[kotlinx.coroutines.Job]
        if (!manual && bluetoothFence.active) return@coroutineScope PhoneCloudSyncResult(0, 0, 0, false, 0)
        if (!canOpenCloudSync()) return@coroutineScope PhoneCloudSyncResult(0, 0, 0, false, 0)
        // The confirmation belongs to this account even when a different round held the lock.
        val session = requireSession(expectedUserId)
        bluetoothFence.started(manual, automaticJob)
        var retryingTransfer = false
        var legacyAttemptScope: String? = null
        try {
            if (!manual && bluetoothFence.active) return@coroutineScope PhoneCloudSyncResult(0, 0, 0, false, 0)
            val roundResult=retryDiscardedCloudTransfer(rebuild = { failure ->
                checkApprovalOwner(session)
                if (failure.status == 409) clearContentSyncState(session)
                // A current-generation expired plan keeps authenticated immutable bytes for
                // reuse only. The new reserve's missingObjects are the sole upload authority.
                retryingTransfer = true
                traceSync("transfer-rebuild:server-discarded")
                update(CloudSyncPhase.CHECKING,"云端内容已清理，正在从本机重建同步")
                client.bootstrap(session)
            }, attempt = {
                checkApprovalOwner(session)
                val empty = PhoneCloudSyncResult(0, 0, 0, false, 0)
                val product = if (usesSyncV2) syncV2Product else null
                if (product != null && libraryOwnerConflict(session.userId)) {
                    update(CloudSyncPhase.BLOCKED, "本机资料属于其他账号，请先清空本机资料或明确确认合并",
                        errorCode = "library_owner_conflict")
                    return@retryDiscardedCloudTransfer empty
                }
                if (cloudResetPaused(session) || pendingCloudReset(session.userId)?.let {
                    !settings.isResetInitialized(client.scopeId(session), it.nextEpoch)
                } == true) {
                    val text = when {
                        settings.resetPause(client.scopeId(session)) == RESET_BLUETOOTH -> CLOUD_RESET_BLUETOOTH_PENDING
                        pendingCloudReset(session.userId) != null -> CLOUD_RESET_UNCONFIRMED
                        else -> CLOUD_RESET_OTHER_DEVICE
                    }
                    update(CloudSyncPhase.NEEDS_RECOVERY, text, errorCode = "cloud_reset")
                    return@retryDiscardedCloudTransfer empty
                }
                if (paused.value) {
                    update(CloudSyncPhase.PAUSED, "已暂停同步")
                    return@retryDiscardedCloudTransfer empty
                }
                require(networkGate.isConnected()) { "当前没有可用网络" }
                val scope = client.scopeId(session)
                if (product == null && legacyFenceScope == scope) {
                    update(CloudSyncPhase.IDLE, "旧同步通道已关闭，本机资料已保留")
                    return@retryDiscardedCloudTransfer empty
                }

                val admission = if (product == null) settings.admitCycle() else null
                update(CloudSyncPhase.CHECKING, "正在检查云端")
                if (product != null) {
                    syncCurrentTrack(session, product, manual, restoreCurrent)
                    empty
                } else {
                    val bootstrap = validatedBootstrap(session)
                    legacyAttemptScope = scope
                    client.inContentGeneration(session) { syncOnePass(manual, retryingTransfer, bootstrap, admission) }
                }
            })
            checkApprovalOwner(session)
            roundResult.copy(outcome = _state.value)
        } catch (error: Exception) {
            if (operationGeneration.get() != accountGeneration || accountRepository.cloudSessionChanging ||
                accountRepository.session.value?.userId != session.userId) throw error
            if (error is CancellationException) {
                update(if (paused.value) CloudSyncPhase.PAUSED else CloudSyncPhase.IDLE, "等待继续同步")
                throw error
            }
            if ((error is SyncV2CloudError && error.code == "device_revoked") ||
                (error is SyncV3HttpError && error.code == "device_revoked")) {
                invalidateEpoch(session, "cloud_device_revoked")
                throw error
            }
            if (error is CloudDeviceAuthorizationException) throw error
            if (cloudResetPaused(session)) {
                syncV2Product.release()
                return@coroutineScope PhoneCloudSyncResult(0, 0, 0, false, 0, _state.value)
            }
            if (error is SyncV2CloudError && error.code == "quota_exceeded" &&
                trustedBootstrap?.syncV2ResetScope != null) {
                update(CloudSyncPhase.ERROR, CLOUD_RESET_QUOTA, errorCode = "quota_exceeded")
                return@coroutineScope PhoneCloudSyncResult(0, 0, 0, false, 0, _state.value)
            }
            val transientRebuildFailure = retryingTransfer && error is java.io.IOException &&
                (error !is CloudHttpException || error.status in setOf(408,429,500,502,503,504))
            if (error is CloudDeviceSessionRefreshException) {
                // App-login/session renewal is not an authenticated cloud-key revocation.
                // Keep the epoch, keys and applied cursors; the backend still rejects access.
                traceSync("device-session-refresh:key-preserved")
                update(CloudSyncPhase.NEEDS_RECOVERY, error.message.orEmpty())
            } else if (transientRebuildFailure || error is CloudHttpException && (discardedCloudTransfer(error) || cloudErrorCode(error) == "cloud_storage_cleanup_pending")) {
                update(CloudSyncPhase.IDLE, "云端内容正在重建，已排队重试；本机资料已保留")
                PhoneCloudSyncWorker.scheduleFollowUp(appContext)
            } else if (_state.value.phase !in setOf(CloudSyncPhase.NEEDS_RECOVERY,CloudSyncPhase.ERROR)) {
                val code = when {
                    error is com.lightningstudio.watchrss.phone.syncv2.SyncV2ProtocolError -> error.code
                    error is SyncV2CloudError -> error.code
                    error is SyncV3HttpError -> error.code
                    error is com.lightningstudio.watchrss.phone.syncv3.SyncV3Error -> error.code
                    error is java.net.SocketTimeoutException ||
                        (error is java.io.InterruptedIOException && error.message == "timeout") -> "sync_timeout"
                    error.message == "device_alias_recovery_required" -> "device_alias_recovery_required"
                    error.message == "reset_record_conflict" -> "reset_record_conflict"
                    else -> null
                }
                val frames = error.stackTrace.take(4).joinToString("<-") {
                    "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}"
                }
                traceSync("sync-error:${error.javaClass.simpleName}:${code ?: "none"}:$frames")
                update(CloudSyncPhase.ERROR, code?.let(SyncV2View::errorText) ?: error.message ?: "云同步失败",
                    errorCode = code)
            }
            if (isLegacySyncFence(error)) legacyAttemptScope?.let { legacyFenceScope = it }
            if(serverRequiresCloudClientUpgrade(error)) {
                settings.formatUpgradeRequiredVersion=com.lightningstudio.watchrss.phone.BuildConfig.VERSION_CODE
                _formatStatus.value=_formatStatus.value.copy(upgradeRequired=true)
                updateSyncState {it.copy(phase=CloudSyncPhase.ERROR,message="请升级到最新版本以继续同步",errorCode="cloud_format_upgrade_required")}
            }
            throw error
        } finally {
            bluetoothFence.finished(automaticJob)
            runCatching { TransferTemporaryFiles.clean(appContext) }
            cleanRetiredLegacyCache(session)
        }
    }

    internal suspend fun cleanRetiredLegacyCache(): Long =
        syncMutex.run(false, { 0L }) {
            accountRepository.session.value?.let(::cleanRetiredLegacyCache) ?: 0L
        }

    // Called under syncMutex. A feature flag alone does not prove the v2/v3 lane is live.
    private fun cleanRetiredLegacyCache(session: PhoneAccountSession): Long = runCatching {
        val v3Live = syncV3Activated(session)
        val v2Live = usesSyncV2 && syncV2Product.headOwner(session.userId) != null
        if ((!v3Live && !v2Live) ||
            !accountRepository.hasUsableSession || accountRepository.cloudSessionChanging ||
            cloudResetPaused(session) || formatWritePolicy.localMigration ||
            _restoreWarnings.value.any { !it.permanent }) return@runCatching 0L
        checkApprovalOwner(session)
        val scope = client.scopeId(session)
        val ctx = migrationContext()
        val receipt = keyManager.syncV2Read(session.userId, "sync-v3-adopted")?.let(::JSONObject)
        val adopted = receipt != null && receipt.optString("scope") == scope &&
            receipt.optString("epoch") == ctx.epoch && receipt.optString("generation") == ctx.generation &&
            receipt.opt("needsReview") == false && syncV2Database?.invoke()?.let { database ->
                com.lightningstudio.watchrss.phone.syncv3.hasAdoptedCleanLibrary(
                    database.openHelper.readableDatabase, scope, receipt.getString("libraryId"))
            } == true
        if ((v3Live && !adopted) || migrationPreferences.hasPending(ctx) || cache.hasPendingManifest(scope))
            return@runCatching 0L
        val cacheName = receipt?.optString("cacheName").orEmpty()
        if (v3Live && hasRetiredRecoveryFiles(appContext.filesDir, cacheName)) return@runCatching 0L
        recordStore.pruneRetired(scope, v3Live && adopted) {
            checkApprovalOwner(session)
            check(ctx == migrationContext() && !migrationPreferences.hasPending(ctx) && !cache.hasPendingManifest(scope))
            val freed = cache.pruneRetiredChunks(scope, System.currentTimeMillis() - TransferTemporaryFiles.GRACE_MILLIS) { true }
            freed + if (v3Live && adopted)
                pruneRetiredRepository(appContext.filesDir, cacheName) else 0L
        }
    }.getOrDefault(0L)

    private var migrationRetryScope: String? = null
    private var migrationRetryUntil = 0L

    private fun syncV3Activated(session: PhoneAccountSession) =
        keyManager.syncV2Read(session.userId, "sync-v3-active") == "1"

    private val cleanedOrphanedSyncV3Rounds = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun openSyncV3(
        session: PhoneAccountSession,
        bootstrap: CloudBootstrap,
        canContinue: () -> Boolean = { true }
    ): SyncV3PhoneRuntime {
        val epoch = bootstrap.libraryEpoch
        val generation = accountGeneration
        val check = {
            check(generation == accountGeneration)
            checkCloudEpoch(session, epoch)
            check(!cloudResetPaused(session) && !paused.value)
        }
        check()
        val keys = localKeys(session)
        verifyKeys(session, bootstrap, keys)
        val roundsDir = java.io.File(appContext.cacheDir, "sync-v3-rounds")
        if (cleanedOrphanedSyncV3Rounds.compareAndSet(false, true)) {
            runCatching { SyncV3PhoneRuntime.cleanOrphanedRounds(roundsDir) }
        }
        return SyncV3PhoneRuntime(client.syncV3(session), requireNotNull(syncV2Database).invoke(), client.scopeId(session),
            session.userId.lowercase(java.util.Locale.ROOT), deviceId, keys.mapValues { it.value.copyOf() },
            roundsDir, appContext.filesDir, repository.books, check, ::traceSync,
            canContinue = canContinue, uploadProgress = uploadProgressTracker,
            verifiedFirstKeyVersion = bootstrap.keyCommitments.minOfOrNull { it.keyVersion }?.takeIf(keys::containsKey))
    }

    private suspend fun syncCurrentTrack(
        session: PhoneAccountSession, product: SyncV2PhoneProduct, manual: Boolean, restoreCurrent: Boolean
    ) {
        // Authenticate the account and observe reset/upgrade signals before probing
        // the optional v3 endpoint. The v2 round keeps its original total budget.
        val budget = SyncV2RoundBudget(syncV2RoundTimeoutMillis)
        val bootstrap = try {
            budget.run { validatedBootstrap(session, requireV2Announcement = true) }
        } catch (error: SyncV2CloudError) {
            if (error.code != "sync_timeout") throw error
            update(CloudSyncPhase.ERROR, SyncV2View.errorText("sync_timeout"), errorCode = "sync_timeout")
            return
        }
        if (cloudResetPaused(session)) return
        if (!bootstrap.member.readable || bootstrap.devices.none { it.deviceId == deviceId && it.revokedAt == null }) {
            syncV2Pass(session, product, manual, restoreCurrent, bootstrap, budget)
            return
        }
        val http = client.syncV3(session)
        val scope = client.scopeId(session)
        if (migrationRetryScope != scope) {
            migrationRetryScope = scope
            migrationRetryUntil = 0
        }
        var migrationPending = android.os.SystemClock.elapsedRealtime() < migrationRetryUntil
        val track = SyncV3DualTrack(http,
            v2 = {
                syncV2Pass(session, product, manual, restoreCurrent, bootstrap, budget, migrationPending)
                if (_state.value.errorCode == "feature_disabled")
                    throw SyncV2CloudError("feature_disabled")
            },
            v3 = { status ->
                checkApprovalOwner(session)
                keyManager.syncV2Write(session.userId, "sync-v3-adopted", null)
                // A routing fence for older installations. Only the local adoption receipt permits cleanup.
                if (!syncV3Activated(session)) keyManager.syncV2Write(session.userId, "sync-v3-active", "1")
                val ready = prepareCloudSyncKeys(session,
                    if (bootstrap.syncV2 == null) validatedBootstrap(session) else bootstrap)
                if (!cloudResetPaused(session)) {
                    checkApprovalOwner(session)
                    val ctx = migrationContext()
                    val retirement = try {
                        product.settleRetiredRepository(session.userId, ready.syncV2)
                    } catch (error: java.io.IOException) {
                        if (error is SyncV2CloudError && !error.retryable &&
                            error.httpStatus !in setOf(408, 429, 500, 502, 503, 504)) throw error
                        // A retired v2 reader can be temporarily offline while v3 is fully available.
                        // Retain the original attempt and retry lookup on the next round.
                        traceSync("v3-follow:v2-receipt-deferred")
                        null
                    }
                    val (adopted, pendingReason) = priorityGate.withCatalogOrForeground {
                        try {
                            openSyncV3(session, ready, canContinue = { manual || !bluetoothFence.active }).use { runtime ->
                                val roundStatus = if (restoreCurrent) JSONObject(status.toString()).put("writable", false) else status
                                runtime.round(roundStatus).also { accepted ->
                                    if (accepted && roundStatus.getBoolean("writable") && runtime.hasRepack()) {
                                        SyncV3RepackWorker.schedule(appContext)
                                    }
                                } to runtime.pendingReason
                            }
                        } finally {
                            uploadProgressTracker.clearAll()
                        }
                    }
                    if (!adopted) {
                        update(CloudSyncPhase.IDLE, "本机备忘录有未同步修改，云端资料库暂未接入", ready.member, errorCode = SyncV3PendingReason.LOCAL_EDITS.code)
                        return@SyncV3DualTrack
                    }
                    checkApprovalOwner(session)
                    checkCloudEpoch(session, ready.libraryEpoch)
                    check(ctx == migrationContext())
                    val pending = pendingReason?.takeUnless { restoreCurrent && it == SyncV3PendingReason.READ_ONLY }
                        ?: when {
                            retirement == null -> SyncV3PendingReason.RECEIPT
                            retirement.needsReview -> SyncV3PendingReason.REVIEW
                            else -> null
                        }
                    if (pending != null) {
                        // The cursor can advance while older operations or local edits remain.
                        // Never release the old cache or stamp a successful reset in that state.
                        traceSync("sync_v3_pending:code=${pending.code}")
                        update(CloudSyncPhase.IDLE, pending.message, ready.member, errorCode = pending.code)
                        onSyncV3CatalogSynced()
                        return@SyncV3DualTrack
                    }
                    // A clean pull can finish in read-only mode, but cannot attest to publication.
                    val canRetire = !restoreCurrent && status.getBoolean("writable") && pendingReason == null
                    if (retirement != null && canRetire) keyManager.syncV2Write(session.userId, "sync-v3-adopted", JSONObject()
                        .put("scope", scope).put("epoch", ctx.epoch).put("generation", ctx.generation)
                        .put("libraryId", status.getString("libraryId")).put("cacheName", retirement.cacheName.orEmpty())
                        .put("needsReview", retirement.needsReview).toString())
                    if (ready.syncV2ResetScope != null && canRetire) synchronized(syncStateLock) {
                        checkCloudEpoch(session, ready.libraryEpoch)
                        settings.completeResetSync(scope, ready.libraryEpoch)
                    }
                    settings.formatUpgradeRequiredVersion = 0
                    _formatStatus.value = _formatStatus.value.copy(upgradeRequired = false)
                    update(CloudSyncPhase.COMPLETE, if (restoreCurrent) "当前云端资料库已恢复" else "云同步完成", ready.member,
                        completedAt = maxOf(System.currentTimeMillis(), _state.value.lastCompletedAt + 1))
                    onSyncV3CatalogSynced()
                }
            },
            migrate = migrate@{ status ->
                if (restoreCurrent || android.os.SystemClock.elapsedRealtime() < migrationRetryUntil ||
                    syncV3Track(status) == SyncV3Track.FENCED && status.isNull("libraryId")) return@migrate false
                val battery = appContext.getSystemService(android.os.BatteryManager::class.java)
                val admission = SyncV3Migration.Admission(enabled = syncV3MigrationEnabled(), hasKey = hasTrustedCloudKey(session),
                    v2Idle = !bluetoothFence.active, charging = battery?.isCharging == true,
                    batteryPercent = battery?.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: 0)
                if (!admission.canDrive) return@migrate false
                val announcement = bootstrap.syncV2 ?: return@migrate false
                if (cloudResetPaused(session)) return@migrate false
                val ready = prepareCloudSyncKeys(session, bootstrap)
                if (bluetoothFence.active) return@migrate false
                // Only reconcile a v2 publish while the server still accepts v2 writes.
                if (syncV3Track(status) == SyncV3Track.V2) {
                    product.settleBeforeV3Fence(announcement, session.userId, budget)?.let { blocker ->
                        traceSync("sync_v3_migration_deferred:code=$blocker")
                        return@migrate false
                    }
                }
                if (!budget.run { product.readyForV3Migration(announcement, session.userId) } || bluetoothFence.active)
                    return@migrate false
                val outcome = try {
                    openSyncV3(session, ready, canContinue = { manual || !bluetoothFence.active }).use { runtime ->
                        runtime.migration(status, admission) { fence -> product.followV3Fence(announcement, session.userId, fence) }
                    }
                } catch (error: SyncV3HttpError) {
                    if (error.status == 503 && error.reason == "disabled") return@migrate false
                    throw error
                }
                migrationPending = outcome.status != "active"
                outcome.retryMillis?.let { migrationRetryUntil = android.os.SystemClock.elapsedRealtime() + it.coerceIn(1000, 86_400_000) }
                outcome.status == "active"
            },
            alreadyV3 = { syncV3Activated(session) },
            allowProvision = { syncV3MigrationEnabled() && !restoreCurrent && hasTrustedCloudKey(session) },
            accountWritable = bootstrap.member.writable
        ).round()
        when (track) {
            SyncV3Track.FENCED -> update(CloudSyncPhase.IDLE, "云端正在迁移，稍后继续同步", errorCode = "migrating")
            SyncV3Track.NO_LIBRARY_READ_ONLY -> update(CloudSyncPhase.IDLE, "当前没有云端资料库", bootstrap.member)
            else -> Unit
        }
    }

    internal suspend fun repackSyncV3(): Boolean = withContext(Dispatchers.IO) {
        syncMutex.run(false, { false }) {
            val session = accountRepository.session.value ?: return@run true
            if (paused.value || cloudResetPaused(session) || !syncV3Activated(session)) return@run true
            if (bluetoothFence.active) return@run false
            val status = client.syncV3(session).status()
            if (syncV3Track(status) != SyncV3Track.V3) return@run true
            val bootstrap = prepareCloudSyncKeys(session, validatedBootstrap(session))
            if (cloudResetPaused(session)) return@run true
            try {
                openSyncV3(session, bootstrap, canContinue = { !bluetoothFence.active }).use { runtime ->
                    runtime.repack(status) { networkGate.allowsPrivateBodies(CloudNetworkPolicy.WIFI_BODIES_ANY_STATE, manual = false) && !bluetoothFence.active }
                }
            } finally {
                uploadProgressTracker.clearAll()
            }
        }
    }

    internal suspend fun <T> withSyncV3BookRelay(block: suspend (SyncV3PhoneRuntime) -> T): T? =
        withContext(Dispatchers.IO) {
            val session = accountRepository.session.value ?: return@withContext null
            val bootstrap = trustedBootstrap ?: return@withContext null
            if (!syncV3Activated(session) || !session.isUsableForAuthentication ||
                paused.value || cloudResetPaused(session) || libraryOwnerConflict(session.userId)) return@withContext null
            openSyncV3(session, bootstrap).use { block(it) }
        }

    internal fun activeSyncV3Scope(): String? {
        val session = accountRepository.session.value ?: return null
        if (!session.isUsableForAuthentication || cloudResetPaused(session) || libraryOwnerConflict(session.userId)) {
            return null
        }
        return client.scopeId(session)
    }

    internal fun allowBackgroundRss(scope: String): Boolean {
        val session = accountRepository.session.value ?: return false
        return usesSyncV2 && !accountRepository.cloudSessionChanging && !paused.value &&
            !bluetoothFence.active && activeSyncV3Scope() == scope && pendingCloudReset(session.userId) == null &&
            networkGate.allowsPrivateBodies(settings.networkPolicy, manual = false)
    }

    internal fun allowBackgroundOfflinePrefetch(): Boolean {
        val session = accountRepository.session.value ?: return false
        if (!session.isUsableForAuthentication || accountRepository.cloudSessionChanging ||
            paused.value || cloudResetPaused(session) || bluetoothFence.active ||
            libraryOwnerConflict(session.userId) || !syncV3Activated(session) ||
            !hasTrustedCloudKey(session)
        ) {
            return false
        }
        return networkGate.allowsPrivateBodies(CloudNetworkPolicy.WIFI_BODIES_ANY_STATE, manual = false)
    }

    internal suspend fun downloadSyncV3BookOffline(
        bookId: String,
        beforeChunk: suspend () -> Unit,
        onProgress: (Float) -> Unit
    ) = withContext(Dispatchers.IO + operationGeneration.asContextElement(accountGeneration)) {
        require(networkGate.isConnected()) { "当前没有可用网络" }
        val session = requireSession()
        if (paused.value || cloudResetPaused(session) || libraryOwnerConflict(session.userId)) {
            throw IllegalStateException("当前云同步暂不可用")
        }
        val bootstrap = trustedBootstrap ?: validatedBootstrap(session)
        val ready = prepareCloudSyncKeys(session, bootstrap)
        val downloaded = openSyncV3(session, ready).use { runtime ->
            runtime.downloadBookOffline(bookId, beforeChunk = beforeChunk, onProgress = onProgress)
        }
        if (!downloaded) {
            throw MissingCloudBodyException()
        }
    }

    internal suspend fun downloadSyncV3ArticleOffline(
        articleId: String,
        beforeChunk: suspend () -> Unit,
        onProgress: (Float) -> Unit
    ) = withContext(Dispatchers.IO + operationGeneration.asContextElement(accountGeneration)) {
        require(networkGate.isConnected()) { "当前没有可用网络" }
        val parentBookId = repository.bookIdForArticle(articleId)
        if (parentBookId != null) {
            downloadSyncV3BookOffline(parentBookId, beforeChunk = beforeChunk, onProgress = onProgress)
            return@withContext
        }
        val session = accountRepository.session.value
        val canUseSyncV3 = session != null && session.isUsableForAuthentication &&
            !paused.value && !cloudResetPaused(session) && !libraryOwnerConflict(session.userId) &&
            syncV3Activated(session)
        if (canUseSyncV3 && session != null) {
            val bootstrap = trustedBootstrap ?: validatedBootstrap(session)
            val ready = prepareCloudSyncKeys(session, bootstrap)
            val downloaded = openSyncV3(session, ready).use { runtime ->
                runtime.downloadArticleBodyOffline(articleId, beforeChunk = beforeChunk, onProgress = onProgress)
            }
            if (downloaded != null) {
                val saved = repository.saveOfflineArticleBody(
                    articleId = articleId,
                    contentText = downloaded.contentText,
                    contentHtml = downloaded.contentHtml,
                    excerpt = downloaded.excerpt
                )
                if (saved) return@withContext
            }
        }
        beforeChunk()
        onProgress(0.25f)
        val fetchedFromWeb = repository.downloadWebArticleBodyOffline(articleId)
        if (!fetchedFromWeb) {
            throw MissingCloudBodyException()
        }
        onProgress(1f)
    }

    private suspend fun syncV2Pass(
        session: PhoneAccountSession,
        product: SyncV2PhoneProduct,
        manual: Boolean,
        restoreCurrent: Boolean,
        bootstrap: CloudBootstrap,
        budget: SyncV2RoundBudget,
        migrationPending: Boolean = false
    ) {
        var memberRead = bootstrap.member
        val round = try {
            val ready = budget.run {
                if (!cloudResetPaused(session) && bootstrap.syncV2 != null) prepareCloudSyncKeys(session, bootstrap)
                else bootstrap
            }
            memberRead = ready.member
            if (cloudResetPaused(session)) return
            checkApprovalOwner(session)
            val result = product.sync(ready.syncV2, manual, restoreCurrent, expectedUserId = session.userId,
                roundBudget = budget)
            if (result.appliedHead && ready.syncV2ResetScope != null) synchronized(syncStateLock) {
                checkCloudEpoch(session, ready.libraryEpoch)
                settings.completeResetSync(client.scopeId(session), ready.libraryEpoch)
            }
            result to ready.member
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            checkApprovalOwner(session)
            val code = (error as? SyncV2CloudError)?.code ?: error.message
            when {
                error is SyncV2CloudError && code == "sync_timeout" -> null
                code == "budget_paused" -> {
                    update(CloudSyncPhase.IDLE, SyncV2View.errorText(code), memberRead, errorCode = code)
                    return
                }
                else -> throw error
            }
        }
        if (round == null) {
            if (cloudResetPaused(session)) return
            update(CloudSyncPhase.ERROR, SyncV2View.errorText("sync_timeout"), memberRead,
                errorCode = "sync_timeout")
            return
        }
        val (result, member) = round
        if (!result.enabled) {
            val code = result.reason ?: "feature_disabled"
            val message = if (code == "feature_disabled") "当前云端权限未开放，暂时无法同步。本机资料已保留。"
                else SyncV2View.errorText(code)
            update(CloudSyncPhase.BLOCKED, message, member, errorCode = code)
            return
        }
        settings.formatUpgradeRequiredVersion = 0
        _formatStatus.value = _formatStatus.value.copy(upgradeRequired = false)
        when {
            result.awaitingChoice -> update(CloudSyncPhase.IDLE, "请查看并选择保留哪一份", member, errorCode = "pending_choice")
            result.pendingAction -> update(CloudSyncPhase.IDLE, "等待云端确认已有操作", member, errorCode = "pending_action")
            result.quotaBlocked && trustedBootstrap?.syncV2ResetScope != null ->
                update(CloudSyncPhase.ERROR, CLOUD_RESET_QUOTA, member, errorCode = "quota_exceeded")
            result.quotaBlocked -> update(CloudSyncPhase.IDLE, SyncV3PendingReason.QUOTA.message, member,
                errorCode = SyncV3PendingReason.QUOTA.code)
            result.pendingBodies -> update(CloudSyncPhase.IDLE, "部分正文待同步", member, errorCode = "pending_bodies")
            migrationPending -> update(CloudSyncPhase.IDLE, SyncV3PendingReason.MIGRATION.message, member,
                errorCode = SyncV3PendingReason.MIGRATION.code)
            else -> update(CloudSyncPhase.COMPLETE,
                if (restoreCurrent) "当前云端资料库已恢复" else "云同步完成", member,
                completedAt = maxOf(System.currentTimeMillis(), _state.value.lastCompletedAt + 1))
        }
    }

    private suspend fun syncOnePass(manual: Boolean, retryingTransfer: Boolean = false, initialBootstrap:CloudBootstrap? = null, admission:PhoneCloudStateStore.CycleAdmission? = null): PhoneCloudSyncResult = run {
            traceSync("sync-lock")
            _restoreWarnings.value=emptyList(); _rssRefreshWarnings.value=emptyList()
            var uploadedBytes = 0L
            var downloadedBytes = 0L
            var applied = 0
            var pendingStates = 0
            var uploaded = false
            var snapshotDeferredUntil = 0L
            fun pausedResult(): PhoneCloudSyncResult? {
                if (!paused.value) return null
                update(CloudSyncPhase.PAUSED, "已暂停同步")
                return PhoneCloudSyncResult(uploadedBytes, downloadedBytes, applied, uploaded, pendingStates)
            }
            pausedResult()?.let { return@run it }
            try {
                update(CloudSyncPhase.CHECKING, "正在检查云端")
                require(networkGate.isConnected()) { "当前没有可用网络" }
                val session = requireSession()
                check(admission!=null) { "cloud_cycle_admission_missing" }
                var bootstrap = initialBootstrap ?: validatedBootstrap(session)
                val syncEpoch = bootstrap.libraryEpoch
                pausedResult()?.let { return@run it }
                bootstrap = prepareCloudSyncKeys(session, bootstrap)
                val fullTransfer = networkGate.allowsPrivateBodies(
                    settings.networkPolicy,
                    manual
                )
                if (
                    !manual &&
                    settings.networkPolicy == CloudNetworkPolicy.WIFI_AND_CHARGING &&
                    !fullTransfer
                ) {
                    update(
                        CloudSyncPhase.WAITING_FOR_WIFI,
                        "等待Wi‑Fi并充电后同步",
                        bootstrap.member
                    )
                    return@run PhoneCloudSyncResult(0, 0, 0, false, 0)
                }
                pausedResult()?.let { return@run it }
                checkCloudEpoch(session, bootstrap.libraryEpoch)
                settings.ensureRestoreFailureClassificationV2()
                settings.ensureFullBodyRestoreVersion(session.userId)
                settings.requireUploadOwner(session.userId)
                settings.ensureRssChannelOnlyVersion { recordStore.clear(client.scopeId(session)) }
                val schema=backupService.cloudChangeSchemaIdentity()
                val heads = client.snapshotHeads(session)
                val localAtStart=backupService.cloudChangeSequence()
                val previousCycle=admission.checkpoint
                val filesAtStart=CloudExportFileWitness.observe(appContext.filesDir)
                val cycleContext=cycleContext(session,bootstrap,schema)
                val eligible=fullTransfer && !retryingTransfer && cycleCanCheckpoint(session,bootstrap) &&
                    previousCycle?.compatible(cycleContext,recordStore.cursor(client.scopeId(session)),System.currentTimeMillis())==true
                val probe=if(eligible)recordSync.probeCommit(session,bootstrap.libraryEpoch) else CloudRecordProbe.FULL
                val recordsEmpty=probe==CloudRecordProbe.EMPTY
                var plan=if(eligible && probe!=CloudRecordProbe.FULL)requireNotNull(previousCycle).plan(heads,localAtStart,recordsEmpty,filesAtStart.revision) else CloudCyclePlan.FULL
                // A new own commit can be a migration or an ownership transition, never apply-only.
                if(eligible && (heads.none{it.sourceDeviceId==deviceId} ||
                    heads.any{it.sourceDeviceId==deviceId && previousCycle?.heads?.get(it.id)!=it.manifestSha256}))plan=CloudCyclePlan.FULL
                if(backupService.cloudChangeSequence()!=localAtStart) {
                    plan=if(plan in setOf(CloudCyclePlan.IDLE,CloudCyclePlan.PUBLISH))CloudCyclePlan.PUBLISH else CloudCyclePlan.FULL
                }
                traceSync("cycle-plan:${plan.name.lowercase()}")
                if(plan==CloudCyclePlan.IDLE) {
                    checkCloudEpoch(session,syncEpoch)
                    CloudExportFileWitness.complete(appContext.filesDir,filesAtStart,requireNotNull(previousCycle).filesRevision) {
                        settings.completeCycle(requireNotNull(previousCycle),admission)
                    }
                    update(CloudSyncPhase.COMPLETE,"云同步完成",bootstrap.member,0,0,completedAt=System.currentTimeMillis())
                    return@run PhoneCloudSyncResult(0,0,0,false,0)
                }
                cache.prune(client.scopeId(session))
                if(plan==CloudCyclePlan.FULL) {
                    val operationEpoch=bootstrap.libraryEpoch
                    registerCurrentDevice(session,operationEpoch)
                    bootstrap=client.bootstrap(session)
                    checkCloudEpoch(session,operationEpoch)
                }
                val applyRemote=plan!=CloudCyclePlan.PUBLISH
                val publishLocal=plan!=CloudCyclePlan.APPLY
                if(applyRemote && !recordsEmpty) {
                    traceSync("records-pull:start")
                    readRecordsForRestore(session, bootstrap.libraryEpoch)
                    traceSync("records-pull:done")
                }
                val mergeProgress = CloudSnapshotMergeProgress()
                var completedHeads=heads
                var publicationReady=plan==CloudCyclePlan.APPLY
                var fullyApplied=true
                for (head in if(applyRemote) heads.sortedBy(CloudSnapshotHead::deviceSequence) else emptyList()) {
                    pausedResult()?.let { return@run it }
                    if (head.sourceDeviceId.startsWith("reader-migration-")) continue
                    if (droppedOwnKeyHead(session,head))continue
                    val changedCommit=previousCycle!=null && previousCycle.heads[head.id]!=head.manifestSha256
                    if (!changedCommit && head.sourceDeviceId == deviceId &&
                        head.deviceSequence <= settings.appliedSequence(deviceId, fullTransfer)
                    ) {
                        continue
                    }
                    val alreadyApplied = settings.appliedSequence(
                        head.sourceDeviceId,
                        full = fullTransfer
                    )
                    if (!changedCommit && head.deviceSequence <= alreadyApplied) continue
                    update(CloudSyncPhase.DOWNLOADING, "正在下载 ${head.sourceDeviceId}", bootstrap.member)
                    val outcome = pullSnapshot(
                        session = session,
                        accountKey = keyManager.getAccountKey(session.userId, head.keyVersion)
                            ?: error("缺少第${head.keyVersion}版账号密钥，请使用恢复词重新授权"),
                        head = head,
                        fullTransfer = fullTransfer
                    )
                    if(!outcome.complete)fullyApplied=false
                    downloadedBytes += outcome.downloadedBytes
                    pendingStates += outcome.pendingStates
                    if (outcome.warningsOnly) mergeProgress.pendingWarnings(head)
                    if (outcome.complete) {
                        checkCloudEpoch(session, bootstrap.libraryEpoch); settings.markApplied(head.sourceDeviceId, head.deviceSequence, full = true)
                        checkCloudEpoch(session, bootstrap.libraryEpoch); settings.markApplied(head.sourceDeviceId, head.deviceSequence, full = false)
                        client.acknowledge(session, head.id, deviceId, expectedEpoch = bootstrap.libraryEpoch)
                    } else if (outcome.stateApplied) {
                        checkCloudEpoch(session, bootstrap.libraryEpoch); settings.markApplied(head.sourceDeviceId, head.deviceSequence, full = false)
                    }
                    if (outcome.changed) applied += 1
                }

                pausedResult()?.let { return@run it }
                if (plan==CloudCyclePlan.FULL && fullTransfer && bootstrap.member.readable) {
                    update(
                        CloudSyncPhase.DOWNLOADING,
                        "正在更新公共 RSS 库",
                        bootstrap.member,
                        uploadedBytes,
                        downloadedBytes
                    )
                    traceSync("rss-refresh:start")
                    refreshRssInventory(session)
                    traceSync("rss-refresh:done")
                }

                pausedResult()?.let { return@run it }
                if(applyRemote) {
                    backupService.applyRssInteractions(recordStore.rssStates(client.scopeId(session))) { checkCloudEpoch(session, bootstrap.libraryEpoch) }
                    val compacted = repository.compactCloudExcerpts { checkCloudEpoch(session, bootstrap.libraryEpoch) }
                    traceSync("metadata-compacted:$compacted")
                    if (fullTransfer) {
                        val missingBodies = repository.missingCloudBodyIds().filterNot { id -> _restoreWarnings.value.any { it.articleId==id } }
                        val bodyHeads = if (missingBodies.isEmpty()) emptyList() else try { readingHeads(session) }
                        catch (error: Exception) {
                            checkCloudEpoch(session, bootstrap.libraryEpoch)
                            if (!recoverablePrivateFailure(error)) throw error
                            // History is only a body lookup aid. Already authenticated current heads
                            // can still supply the body; otherwise each missing article gets its warning.
                            heads
                        }
                        for (articleId in missingBodies) {
                            pausedResult()?.let { return@run it }
                            yieldToReading()
                            val article = repository.getArticle(articleId) ?: continue
                            if (article.contentText.isNotBlank() || !article.contentHtml.isNullOrBlank()) continue
                            update(CloudSyncPhase.DOWNLOADING, "正在恢复文章正文", bootstrap.member)
                            restoreCloudBodyOrWarn(articleId, { checkCloudEpoch(session, bootstrap.libraryEpoch) }) {
                                restoreArticleBody(session, article, bodyHeads)
                            }?.let { _restoreWarnings.value += it }
                        }
                        val missingBooks=repository.books?.missingBookIds().orEmpty()
                        _restoreWarnings.value=_restoreWarnings.value.filterNot{it.reason=="missing_book_body"}+
                            missingBooks.map{CloudRestoreWarning(it,"missing_book_body")}
                        pendingStates=maxOf(pendingStates,_restoreWarnings.value.count { !it.permanent })
                    }
                    pausedResult()?.let { return@run it }
                }
                traceSync("books-register:start")
                repository.books?.ensureRegistered()
                traceSync("books-register:done")
                // Compare against the publication window, after this pass's own restore/RSS work.
                val filesAtPublish=if(publishLocal)CloudExportFileWitness.observe(appContext.filesDir) else null
                val publishedFiles=filesAtPublish?.revision ?: requireNotNull(previousCycle).filesRevision
                val localSequenceAtPublish = if(publishLocal) backupService.cloudChangeSequence() else requireNotNull(previousCycle).localMaxSeq
                if(publishLocal) {
                    traceSync("records-push:start")
                    try { recordSync.sync(session, true, bootstrap.libraryEpoch, requireAvailable = true, pullAlreadyCompleted = recordsEmpty); _formatStatus.value=recordStore.formatStatus(client.scopeId(session)); _recordError.value = null }
                    catch (e: Exception) { _recordError.value = "记录尚未同步，请稍后重试"; throw e }
                    traceSync("records-push:done")
                    run {
                        settings.requireUploadOwner(session.userId)
                        val currentKeyVersion = keyManager.currentKeyVersion(session.userId)
                        val accountKey = keyManager.getAccountKey(session.userId, currentKeyVersion)
                            ?: error("当前账号主密钥不存在")
                        val freshHeads = client.snapshotHeads(session)
                        checkCloudEpoch(session, bootstrap.libraryEpoch)
                        check(freshHeads.all { fresh -> heads.any{it.id==fresh.id && it.manifestSha256==fresh.manifestSha256} }) {
                            "云端资料仍有更新待合并，将继续同步"
                        }
                        val mergeHeads=freshHeads.filterNot{droppedOwnKeyHead(session,it)}
                        check(mergeProgress.readyToPublish(mergeHeads) { settings.appliedSequence(it, fullTransfer) }) { "云端资料仍有更新待合并，将继续同步" }
                        val uploadResult = uploadSnapshot(
                            session = session,
                            accountKey = accountKey,
                            bootstrap = bootstrap,
                            heads = freshHeads,
                            mergedHeads = mergeProgress.appliedHeads(mergeHeads) { settings.appliedSequence(it, fullTransfer) },
                            fullTransfer = fullTransfer,
                            keyVersion = currentKeyVersion,
                            manual = manual || retryingTransfer
                        )
                        publicationReady=uploadResult.ownershipReady
                        completedHeads=uploadResult.publishedHead?.let { newHead -> freshHeads.filter{it.sourceDeviceId!=deviceId}+newHead } ?: freshHeads
                        uploadedBytes += uploadResult.bytes
                        pendingStates += uploadResult.pendingStates
                        uploaded = uploadResult.uploaded
                        snapshotDeferredUntil = uploadResult.deferredUntil
                        if (uploadResult.confirmedArticleIds.isNotEmpty() || uploadResult.confirmedBookIds.isNotEmpty()) recordSync.retireSavedRssIndexes(session,bootstrap.libraryEpoch,uploadResult.confirmedArticleIds,uploadResult.confirmedBookIds)
                    }
                    bootstrap = try { client.bootstrap(session) } catch (error: java.io.IOException) {
                        if (error is CloudHttpException && error.status !in setOf(408,429,500,502,503,504)) throw error
                        bootstrap
                    }
                }
                checkCloudEpoch(session,syncEpoch)
                _rssRefreshWarnings.value=(_rssRefreshWarnings.value + backupService.unresolvedRssStateUrls).distinct()
                if (pendingStates>0) {
                    val message=if(_restoreWarnings.value.any{it.reason=="ownership_upgrade_pending"})
                        "云端旧备份仍有资料待恢复，本次保留原备份" else "已恢复可用资料；${pendingStates} 项正文待重试"
                    update(CloudSyncPhase.IDLE,message,bootstrap.member,uploadedBytes,downloadedBytes)
                } else if (!fullTransfer) {
                    update(
                        CloudSyncPhase.WAITING_FOR_WIFI,
                        "小状态已同步；正文等待Wi‑Fi",
                        bootstrap.member,
                        uploadedBytes,
                        downloadedBytes
                    )
                } else if (snapshotDeferredUntil > 0) {
                    update(CloudSyncPhase.IDLE, "阅读状态已同步；私有快照等待合并窗口", bootstrap.member, uploadedBytes, downloadedBytes)
                    updateSyncState { it.copy(pendingSnapshotUntil=snapshotDeferredUntil) }
                } else if (localSequenceAtPublish != backupService.cloudChangeSequence()) {
                    val completion = cloudPassCompletion(true)
                    update(completion.first, completion.second, bootstrap.member, uploadedBytes, downloadedBytes)
                    PhoneCloudSyncWorker.scheduleFollowUp(appContext)
                    traceSync("follow-up:scheduled")
                } else {
                    update(
                        cloudPassCompletion(false).first,
                        if (_restoreWarnings.value.any { it.permanent }) "云同步完成；${_restoreWarnings.value.count { it.permanent }} 项损坏资料已跳过" else if (_rssRefreshWarnings.value.isEmpty()) "云同步完成" else "资料已同步；${_rssRefreshWarnings.value.size} 个频道暂未入池或刷新失败",
                        bootstrap.member,
                        uploadedBytes,
                        downloadedBytes,
                        System.currentTimeMillis()
                    )
                    traceSync("sync-complete:pending=$pendingStates")
                }
                cache.prune(client.scopeId(session))
                pausedResult()?.let { return@run it }
                val allApplied=completedHeads.all { head -> head.sourceDeviceId.startsWith("reader-migration-") ||
                    (!droppedOwnKeyHead(session,head) && settings.appliedSequence(head.sourceDeviceId,true)>=head.deviceSequence) }
                if(fullTransfer && publicationReady && fullyApplied && allApplied && pendingStates==0 && snapshotDeferredUntil==0L &&
                    _restoreWarnings.value.isEmpty() && _rssRefreshWarnings.value.isEmpty() &&
                    (plan==CloudCyclePlan.APPLY || backupService.cloudChangeSequence()==localSequenceAtPublish) &&
                    cycleCanCheckpoint(session,bootstrap) && cycleContext==cycleContext(session,bootstrap,backupService.cloudChangeSchemaIdentity())) {
                    checkCloudEpoch(session,syncEpoch)
                    val filesNow=CloudExportFileWitness.observe(appContext.filesDir)
                    if(plan==CloudCyclePlan.APPLY || filesNow==filesAtPublish)CloudExportFileWitness.complete(appContext.filesDir,filesNow,publishedFiles) {
                        // FULL/PUBLISH observed an unchanged export window. Persist its exact own
                        // head closure in the same commit; APPLY must not certify newly arrived bytes.
                        val ownHead=if(publishLocal)completedHeads.singleOrNull{it.sourceDeviceId==deviceId} else null
                        val closed=ownHead?.let { head -> ClosedPrivateArchiveProof(
                            CloudSnapshotReuse.Owner(deviceId,session.userId,syncEpoch,client.scopeId(session),requireNotNull(client.knownContentGeneration(session))),
                            head.id,head.manifestSha256,publishedFiles.privateFiles) }
                        settings.completeCycle(CloudCycleCheckpoint(cycleContext,CloudCycleCheckpoint.identities(completedHeads),localSequenceAtPublish,
                            recordStore.cursor(client.scopeId(session)),if(plan==CloudCyclePlan.FULL)System.currentTimeMillis() else requireNotNull(previousCycle).fullCheckedAt,publishedFiles),admission,closed)
                    }
                }
                PhoneCloudSyncResult(
                    uploadedBytes = uploadedBytes,
                    downloadedBytes = downloadedBytes,
                    snapshotsApplied = applied,
                    snapshotUploaded = uploaded,
                    pendingArticleStates = pendingStates
                )
            } catch (error: CancellationException) {
                traceSync("cancelled")
                update(CloudSyncPhase.IDLE, "等待继续同步")
                throw error
            } catch (error: Throwable) {
                if(serverRequiresCloudClientUpgrade(error))_formatStatus.value=_formatStatus.value.copy(upgradeRequired=true)
                traceSync("failure:${error.javaClass.simpleName}:status=${(error as? CloudHttpException)?.status ?: (error as? CloudObjectUploadException)?.status}:${error.stackTrace.firstOrNull { it.className.startsWith("com.lightningstudio.watchrss.phone") }}")
                if (com.lightningstudio.watchrss.phone.BuildConfig.DEBUG) android.util.Log.w("WatchRssCloud", "sync failed phase=${_state.value.phase} type=${error.javaClass.simpleName} at=${error.stackTrace.firstOrNull { it.className.startsWith("com.lightningstudio.watchrss.phone") }}" + if (error is CloudHttpException) " status=${error.status}" else "")
                if (error is CloudHttpException && discardedCloudTransfer(error)) throw error
                if (error !is CloudDeviceAuthorizationException && _state.value.phase != CloudSyncPhase.NEEDS_RECOVERY) {
                    update(CloudSyncPhase.ERROR, if (error is CloudHttpException && error.status == 413) {
                        "云空间不足，同步尚未完成。请释放云空间后重试，本机内容已保留。"
                    } else error.message ?: "云同步失败")
                    if (error is CloudRecordConsentRequiredException) {
                        updateSyncState { it.copy(errorCode = "cloud_records_consent_required") }
                    }
                }
                throw error
            }
    }

    private fun cycleContext(session:PhoneAccountSession,bootstrap:CloudBootstrap,schema:String):String =
        listOf(client.scopeId(session),bootstrap.libraryEpoch,client.knownContentGeneration(session),deviceId,schema,
            com.lightningstudio.watchrss.phone.BuildConfig.VERSION_CODE,CloudSnapshotReuse.OWN_OBJECTS_VERSION,
            keyManager.currentKeyVersion(session.userId),bootstrap.keyVersionFloor,
            bootstrap.keyCommitments.sortedBy{it.keyVersion}.joinToString{ "${it.keyVersion}:${it.commitment}" },
            settings.networkPolicy,settings.retentionDays,rssInventoryPreferences.receiptContext(),bootstrap.member.readable,bootstrap.member.writable).joinToString("\n")

    private suspend fun cycleCanCheckpoint(session:PhoneAccountSession,bootstrap:CloudBootstrap):Boolean {
        val own=bootstrap.devices.singleOrNull{it.deviceId==deviceId} ?: return false
        return own.revokedAt==null && own.publicKeySpki==keyManager.devicePublicKeySpki(session.userId,deviceId) &&
            settings.ownershipUpgradeAttemptAt==0L && settings.formatUpgradeRequiredVersion==0 &&
            !cache.hasPendingManifest(client.scopeId(session)) &&
            !recordStore.hasCycleBlockers(client.scopeId(session)) &&
            !backupService.cloudHasPendingProvenance() &&
            !runCatching{migrationPreferences.hasPending(migrationContext())}.getOrDefault(true)
    }

    private suspend fun readRecordsForRestore(session: PhoneAccountSession, epoch: String) {
        val available = readCloudRecords({ checkCloudEpoch(session, epoch) }) {
            recordSync.sync(session, false, epoch, requireAvailable = true)
        }
        _formatStatus.value=recordStore.formatStatus(client.scopeId(session))
        _recordError.value = if (available) null else "记录通道暂不可用；可用快照仍会恢复，请稍后重试"
    }

    private suspend fun refreshRssInventory(session: PhoneAccountSession) {
        val failed=refreshCloudRssChannels(repository.getCloudEligibleRssSources(),{ paused.value },{ checkApprovalOwner(session) }) { source ->
            val inventory=client.rssInventory(session,source.url,rssInventoryPreferences.mode(source.url))
            checkApprovalOwner(session);repository.mergeCloudRssInventory(inventory)
        }
        _rssRefreshWarnings.value=(_rssRefreshWarnings.value+failed).distinct()
    }

    private fun recoverablePrivateFailure(error: Exception): Boolean =
        recoverableCloudRestoreFailure(error)

    private suspend fun restoreReaderObject(session: PhoneAccountSession, epoch: String, snapshotId: String, descriptor: CloudObjectDescriptor, bytes: ByteArray): CloudRestoreWarning? =
        try {
            decodeCloudObject(snapshotId,descriptor.name) {
                validatePrivateReaderArticle(descriptor)
                backupService.restorePrivateReaderArticle(requireNotNull(descriptor.privateArticle),bytes.toString(Charsets.UTF_8)) { checkCloudEpoch(session,epoch) }
            }
        } catch (error: Exception) {
            checkCloudEpoch(session,epoch)
            if (!recoverablePrivateFailure(error)) throw error
            cloudPrivateObjectWarning(snapshotId,descriptor.name,error)
        }

    private suspend fun pullSnapshot(
        session: PhoneAccountSession,
        accountKey: ByteArray,
        head: CloudSnapshotHead,
        fullTransfer: Boolean,
        recoverLegacyBodies:Boolean = false
    ): PullOutcome {
        val expectedEpoch = client.epoch(session)
        val download = client.snapshot(session, head.id)
        val cachedManifest = cache.loadManifest(client.scopeId(session), head.id)
        val encryptedManifest = cachedManifest
            ?: client.download(
                download.manifestSignedUrl,
                head.manifestSizeBytes,
                head.manifestSha256
            ).also {
                cache.storeManifest(client.scopeId(session),
                    head.id,
                    it,
                    markAsLocalHead = false
                )
            }
        var downloadedBytes = if (cachedManifest == null) {
            encryptedManifest.size.toLong()
        } else {
            0L
        }
        val memoKey=manifestMemoKey(session,head)
        val manifest = (synchronized(ownPublicationManifests){ownPublicationManifests[memoKey]} ?: decodeCloudObject(head.id,"manifest") {
            backupService.cloudWork.manifestDecrypts++
            CloudSnapshotReuse.authenticate(codec,accountKey,head,encryptedManifest)
        }.also { synchronized(ownPublicationManifests){ownPublicationManifests[memoKey]=it} }).also { observeFormat(session,it) }
        val legacyRecovery=recoverLegacyBodies || fullTransfer && head.sourceDeviceId==deviceId && CloudSnapshotReuse.legacy(manifest)
        cache.recordManifestReferences(client.scopeId(session),
            head.id,
            manifest.allChunks.map(CloudChunkDescriptor::ciphertextSha256)
        )
        return codec.RestoreSession(accountKey, manifest).use { restoreSession ->
            val durableOverlay=if(fullTransfer)recordStore.privateOverlayEntries(client.scopeId(session))else emptyList()
            val overlayArticles=durableOverlay.filter{it.kind=="article"}.mapTo(mutableSetOf()){it.id}
            val overlayBooks=durableOverlay.filter{it.kind=="book"}.mapTo(mutableSetOf()){it.id}
            val appliedOverlayEntries=mutableMapOf<String,CloudPrivateOverlayEntry>()
            val overlayBodies=linkedMapOf<String,ByteArray>()
            var overlayPending=0
            val overlayObjectNames=mutableSetOf<String>()
            if(fullTransfer && manifest.objects.any{it.name==CloudPrivateOverlay.NAME}) {
                require(manifest.rawDocument?.json()?.optJSONObject("features")?.optJSONArray("incompat")?.let{a->(0 until a.length()).any{a.getString(it)==CloudPrivateOverlay.FEATURE}}==true)
                val index=manifest.objects.single{it.name==CloudPrivateOverlay.NAME}
                val entries=CloudPrivateOverlay.decode(materializeObject(session,accountKey,manifest,index,listOf(head),restoreSession))
                overlayObjectNames+=entries.mapNotNull{it.objectName}
                for(entry in entries) {
                    val marker="private-overlay:"+entry.kind+":"+CloudSnapshotCodec.sha256(entry.id.toByteArray())
                    val old=recordStore.document(client.scopeId(session),marker)?.let{raw->CloudPrivateOverlay.decode(("{\"format\":\"watchrss-private-overlay\",\"version\":1,\"entries\":["+raw+"]}").toByteArray()).single()}
                    val winner=CloudPrivateOverlay.merge(listOfNotNull(old,entry)).single()
                    if(winner!=entry) {
                        if(entry.kind=="article")overlayArticles+=entry.id else overlayBooks+=entry.id
                        continue
                    }
                    if(entry.objectName==null) {
                        if(entry.kind=="article")overlayArticles+=entry.id else overlayBooks+=entry.id
                        recordStore.saveDocument(client.scopeId(session),marker,entry.changedAt.toString(),entry.json().toString(),CloudFormatAccess.WRITABLE)
                        continue
                    }
                    val descriptor=manifest.objects.singleOrNull{it.name==entry.objectName}
                    if(descriptor==null || descriptor.access in setOf(CloudFormatAccess.OPAQUE,CloudFormatAccess.ISOLATED)) {overlayPending++;continue}
                    try {
                        val bodyMarker="private-overlay-body:"+entry.kind+":"+CloudSnapshotCodec.sha256(entry.id.toByteArray())
                        val oldDescriptor=recordStore.document(client.scopeId(session),bodyMarker)
                        if(old==entry && oldDescriptor!=null && oldDescriptor!=descriptor.toRawString())throw CloudFormatUpgradeRequired("overlay_body_conflict")
                        val bytes=materializeObject(session,accountKey,manifest,descriptor,listOf(head),restoreSession)
                        if(entry.kind=="article") {
                            backupService.validatePrivateOverlayArticle(bytes,entry.id)
                            overlayBodies[entry.id]=bytes;overlayArticles+=entry.id;appliedOverlayEntries[entry.id]=entry
                        } else {
                            require(descriptor.privateBook?.getString("bookId")==entry.id)
                            overlayBooks+=entry.id;appliedOverlayEntries[entry.id]=entry
                        }
                    } catch(error:Exception) {
                        checkCloudEpoch(session,expectedEpoch)
                        if(error !is CloudFormatUpgradeRequired && !recoverableCloudRestoreFailure(error))throw error
                        overlayPending++
                    }
                }
            }
            val readableObjects=if(legacyRecovery)manifest.objects.filter(CloudSnapshotReuse::understoodObject)else manifest.objects
            val formatPending=readableObjects.count { it.access in setOf(CloudFormatAccess.OPAQUE,CloudFormatAccess.ISOLATED) &&
                (it.name in setOf(RSS_STATE_OBJECT,NOTES_STATE_OBJECT,NOTES_ARCHIVE_OBJECT) || fullTransfer && (it.name in setOf(PRIVATE_LIBRARY_OBJECT,RELAY_LIBRARY_OBJECT)||it.privateArticle!=null||it.privateBook!=null||legacyRecovery && it.name.startsWith("private/articles/"))) }
            val selectedObjects = readableObjects.filter { it.access !in setOf(CloudFormatAccess.OPAQUE,CloudFormatAccess.ISOLATED) }.filter { descriptor ->
                descriptor.name == RSS_STATE_OBJECT || descriptor.name == NOTES_STATE_OBJECT || descriptor.name == NOTES_ARCHIVE_OBJECT ||
                    (fullTransfer && (descriptor.name in setOf(PRIVATE_LIBRARY_OBJECT, RELAY_LIBRARY_OBJECT) || (descriptor.name.startsWith("reader/") && descriptor.privateArticle != null) || descriptor.privateBook!=null ||
                        legacyRecovery && descriptor.name.startsWith("private/articles/") && descriptor.name !in overlayObjectNames))
            }
            val suppressedBooks=recordStore.privateOverlayEntries(client.scopeId(session)).filter{it.kind=="book" && it.objectName==null}.map{it.id}.toSet()
            val chunkUrls = download.chunks.associateBy(CloudDownloadObject::sha256)
            yieldToReading()
            checkCloudEpoch(session, expectedEpoch)
            update(CloudSyncPhase.MERGING, "正在合并远端快照")
            var changed = false
            var rssPending = overlayPending
            val privateWarnings=mutableListOf<CloudRestoreWarning>()
            // Restore one logical object at a time: retaining the archive, relay and
            // RSS JSON together can exhaust the heap on a full phone library.
            val restoreOrder = listOf(PRIVATE_LIBRARY_OBJECT, RELAY_LIBRARY_OBJECT, RSS_STATE_OBJECT, NOTES_STATE_OBJECT, NOTES_ARCHIVE_OBJECT)
            for (descriptor in selectedObjects.sortedBy { restoreOrder.indexOf(it.name) }) {
                if(descriptor.privateBook?.optString("bookId") in suppressedBooks)continue
                yieldToReading()
                checkCloudEpoch(session, expectedEpoch)
                traceSync("object-start:${descriptor.name}")
                val isPrivate=descriptor.name==PRIVATE_LIBRARY_OBJECT || descriptor.privateArticle!=null || descriptor.privateBook!=null || legacyRecovery && descriptor.name.startsWith("private/articles/")
                if (isPrivate && !legacyRecovery && cloudObjectDiagnosticId(head.id,descriptor.name) in settings.abandonedRestoreIds(head.id)) continue
                try {
                if (restoreSession.needsChunks(descriptor)) for (chunk in manifest.chunksFor(descriptor).distinctBy { it.ciphertextSha256 }) {
                    checkCloudEpoch(session,expectedEpoch);yieldToReading()
                    if (cache.loadChunk(client.scopeId(session),chunk.ciphertextSha256)==null) {
                        val remote=chunkUrls[chunk.ciphertextSha256] ?: throw java.io.IOException("云对象块列表暂不完整，请稍后重试")
                        val bytes=client.download(remote.signedUrl,remote.sizeBytes,remote.sha256)
                        checkCloudEpoch(session,expectedEpoch);cache.storeChunk(client.scopeId(session),remote.sha256,bytes);downloadedBytes+=bytes.size
                    }
                }
                val bytes = decodeCloudObject(head.id,descriptor.name) {
                    restoreSession.read(descriptor) {
                        sha -> cache.loadChunk(client.scopeId(session), sha) ?: throw java.io.IOException("本地加密块暂不可用，请稍后重试")
                    }
                }
                if(descriptor.privateBook!=null) {
                    val value=requireNotNull(descriptor.privateBook)
                    require(descriptor.name==value.getString("packagePath"))
                    decodeCloudObject(head.id,descriptor.name) {backupService.restorePrivateBook(value,bytes){checkCloudEpoch(session,expectedEpoch)}}
                    changed=true
                    appliedOverlayEntries[value.getString("bookId")]?.let{entry->recordStore.saveDocument(client.scopeId(session),"private-overlay:book:"+CloudSnapshotCodec.sha256(entry.id.toByteArray()),entry.changedAt.toString(),entry.json().toString(),CloudFormatAccess.WRITABLE)}
                }
                if (descriptor.name.startsWith("reader/") && descriptor.privateArticle != null) {
                    restoreReaderObject(session,expectedEpoch,head.id,descriptor,bytes)?.let(privateWarnings::add)
                    changed = true
                }
                if(legacyRecovery && descriptor.name.startsWith("private/articles/") && descriptor.name !in overlayObjectNames) {
                    val result=backupService.restorePrivateLibrary(bytes,BackupImportMode.MERGE){checkCloudEpoch(session,expectedEpoch)}
                    privateWarnings+=result.warnings;changed=true
                }
                when (descriptor.name) {
                    PRIVATE_LIBRARY_OBJECT -> {
                        val result = decodeCloudObject(head.id,descriptor.name) {
                            backupService.restorePrivateLibrary(bytes, BackupImportMode.MERGE,
                                excludedCloudArticles=overlayArticles,excludedCloudBooks=overlayBooks) { checkCloudEpoch(session, expectedEpoch) }
                        }
                        privateWarnings += result.warnings
                        changed = changed || result.changedArticleCount > 0 || result.changedSourceCount > 0 || result.changedSavedItemCount > 0
                    }
                    RELAY_LIBRARY_OBJECT -> changed = backupService.restoreCloudRelayLibrary(bytes, { checkCloudEpoch(session, expectedEpoch) }, { yieldToReading() }) > 0 || changed
                    RSS_STATE_OBJECT -> {
                        val applied = backupService.applyCloudRssState(bytes, createMissing = true) { checkCloudEpoch(session, expectedEpoch) }
                        changed = changed || applied.first > 0
                        rssPending = applied.second
                    }
                    NOTES_STATE_OBJECT -> {
                        NoteCloudStateCodec.decode(bytes).forEach { checkCloudEpoch(session, expectedEpoch); noteRepository.applyRemote(it, it.modifiedBy) }
                        changed = true
                    }
                    NOTES_ARCHIVE_OBJECT -> noteTransfer.restoreAssetsZip(bytes)
                }
                traceSync("object-done:${descriptor.name}")
                } catch (error: Exception) {
                    checkCloudEpoch(session,expectedEpoch)
                    if (!isPrivate || !recoverablePrivateFailure(error)) throw error
                    privateWarnings += cloudPrivateObjectWarning(head.id,descriptor.name,error)
                }
            }
            for((id,bytes) in overlayBodies) {
                checkCloudEpoch(session,expectedEpoch)
                val applied=backupService.restorePrivateLibrary(bytes,BackupImportMode.MERGE){checkCloudEpoch(session,expectedEpoch)}
                privateWarnings+=applied.warnings
                changed=changed || applied.changedArticleCount>0
                if(applied.warnings.isEmpty()) {
                    val entry=appliedOverlayEntries.getValue(id)
                    recordStore.saveDocument(client.scopeId(session),"private-overlay:article:"+CloudSnapshotCodec.sha256(id.toByteArray()),entry.changedAt.toString(),entry.json().toString(),CloudFormatAccess.WRITABLE)
                    recordStore.saveDocument(client.scopeId(session),"private-overlay-body:article:"+CloudSnapshotCodec.sha256(id.toByteArray()),entry.changedAt.toString(),manifest.objects.single{it.name==entry.objectName}.toRawString(),CloudFormatAccess.WRITABLE)
                }
            }
            val settled=settleCloudRestoreWarnings(settings,head.id,privateWarnings) { checkCloudEpoch(session,expectedEpoch) }
            _restoreWarnings.value += settled.visible
            cache.storeManifest(client.scopeId(session),
                head.id,
                encryptedManifest,
                markAsLocalHead = false
            )
            PullOutcome(
                downloadedBytes = downloadedBytes,
                pendingStates = rssPending+settled.pending.size+formatPending+if(legacyRecovery)privateWarnings.size else 0,
                changed = changed,
                stateApplied = rssPending == 0 && settled.pending.isEmpty() && formatPending == 0 && (!legacyRecovery || privateWarnings.isEmpty()),
                complete = fullTransfer && rssPending == 0 && settled.pending.isEmpty() && formatPending == 0 && (!legacyRecovery || privateWarnings.isEmpty()),
                warningsOnly = legacyRecovery && (rssPending>0 || settled.pending.isNotEmpty() || formatPending>0 || privateWarnings.isNotEmpty()) ||
                    rssPending == 0 && (settled.pending.isNotEmpty() || formatPending > 0)
            )
        }
    }

    private suspend fun downloadSnapshotObjects(
        session: PhoneAccountSession,
        snapshotId: String
    ): DecodedSnapshotObjects {
        validatedBootstrap(session)
        val download = client.snapshot(session, snapshotId)
        val cachedManifest = cache.loadManifest(client.scopeId(session), snapshotId)
        val encryptedManifest = cachedManifest
            ?: client.download(
                download.manifestSignedUrl,
                download.head.manifestSizeBytes,
                download.head.manifestSha256
            ).also {
                cache.storeManifest(client.scopeId(session),
                    snapshotId,
                    it,
                    markAsLocalHead = false
                )
            }
        val accountKey = keyManager.getAccountKey(session.userId, download.head.keyVersion)
            ?: error("缺少第${download.head.keyVersion}版账号密钥")
        val manifest = decodeCloudObject(snapshotId,"manifest") { codec.decryptManifest(accountKey, snapshotId, encryptedManifest) }.also { validateCloudManifestHead(it, download.head);observeFormat(session,it) }
        cache.recordManifestReferences(client.scopeId(session),
            snapshotId,
            manifest.allChunks.map(CloudChunkDescriptor::ciphertextSha256)
        )
        val remoteChunks = download.chunks.associateBy(CloudDownloadObject::sha256)
        manifest.allChunks.forEach { descriptor ->
            if (cache.loadChunk(client.scopeId(session), descriptor.ciphertextSha256) == null) {
                val remote = remoteChunks[descriptor.ciphertextSha256]
                    ?: error("云快照缺少加密块 ${descriptor.ciphertextSha256}")
                client.download(remote.signedUrl, remote.sizeBytes, remote.sha256).also {
                    cache.storeChunk(client.scopeId(session), remote.sha256, it)
                }
            }
        }
        val objects = codec.RestoreSession(accountKey, manifest).use { restoreSession ->
            manifest.objects.filter { it.access !in setOf(CloudFormatAccess.OPAQUE, CloudFormatAccess.ISOLATED) }.associate { descriptor ->
                descriptor.name to decodeCloudObject(snapshotId, descriptor.name) {
                    restoreSession.read(descriptor) { sha ->
                        cache.loadChunk(client.scopeId(session), sha) ?: throw java.io.IOException("本地加密块暂不可用，请稍后重试")
                    }
                }
            }
        }
        return DecodedSnapshotObjects(download, objects, manifest)
    }

    private fun manifestMemoKey(session:PhoneAccountSession,head:CloudSnapshotHead):String =
        "${client.scopeId(session)}:${client.knownEpoch(session)}:${client.knownContentGeneration(session)}:${head.id}:${head.sourceDeviceId}:${head.deviceSequence}:${head.manifestSha256}:${head.manifestSizeBytes}:${head.keyVersion}:"+
            trustedBootstrap?.keyCommitments?.singleOrNull{it.keyVersion==head.keyVersion}?.commitment

    private suspend fun authenticatedObjectHashes(session:PhoneAccountSession,key:ByteArray,manifests:List<CloudSnapshotManifest>,heads:List<CloudSnapshotHead>,objects:List<CloudLogicalObject>):Map<String,String> {
        val scope=client.scopeId(session);val remotes=mutableMapOf<String,CloudSnapshotDownload>()
        val result=linkedMapOf<String,String>()
        for(logical in objects) {
            val manifest=manifests.firstOrNull{m->m.objects.any{it.name==logical.name}}?:continue
            val d=manifest.objects.single{it.name==logical.name}
            if(d.access in setOf(CloudFormatAccess.OPAQUE,CloudFormatAccess.ISOLATED))continue
            val plain=logical.sha256()
            if(d.accountRoot&&d.encoding=="identity"&&d.chunks.size==1&&d.chunks.single().plaintextSha256==plain) {result[d.name]=plain;continue}
            for(chunk in manifest.chunksFor(d))if(cache.loadChunk(scope,chunk.ciphertextSha256)==null) {
                val download=remotes[manifest.snapshotId]?:client.snapshot(session,manifest.snapshotId).also {r->
                    validateCloudManifestHeadIdentity(heads.single{it.id==manifest.snapshotId},r.head);remotes[manifest.snapshotId]=r}
                val remote=download.chunks.singleOrNull{it.sha256==chunk.ciphertextSha256}?:throw java.io.IOException("原对象块暂不可用")
                cache.storeChunk(scope,chunk.ciphertextSha256,client.download(remote.signedUrl,remote.sizeBytes,remote.sha256))
            }
            val bytes=codec.restoreObjects(key,manifest.objectSubset(listOf(d))){sha->cache.loadChunk(scope,sha)?:throw java.io.IOException("原对象块暂不可用")}.getValue(d.name)
            result[d.name]=CloudSnapshotCodec.sha256(bytes)
            if(logical.name==PRIVATE_LIBRARY_OBJECT&&result[d.name]!=plain&&logical.file!=null) {
                com.lightningstudio.watchrss.phone.data.backup.WatchRssBackupArchive.preserveUnknownEntries(bytes,logical.file)
            }
        }
        return result
    }

    private suspend fun materializeObject(session:PhoneAccountSession,key:ByteArray,manifest:CloudSnapshotManifest,descriptor:CloudObjectDescriptor,heads:List<CloudSnapshotHead>,
        restoreSession: CloudSnapshotCodec.RestoreSession? = null):ByteArray {
        val scope=client.scopeId(session)
        var remote:CloudSnapshotDownload?=null
        if (restoreSession?.needsChunks(descriptor) != false) for(chunk in manifest.chunksFor(descriptor))if(cache.loadChunk(scope,chunk.ciphertextSha256)==null) {
            checkCloudEpoch(session,manifest.settings.getString("libraryEpoch"))
            val download=remote ?: client.snapshot(session,manifest.snapshotId).also {
                validateCloudManifestHeadIdentity(heads.single{h->h.id==manifest.snapshotId},it.head);remote=it
            }
            val ref=download.chunks.singleOrNull{it.sha256==chunk.ciphertextSha256} ?: throw java.io.IOException("云对象块暂不可用")
            cache.storeChunk(scope,chunk.ciphertextSha256,client.download(ref.signedUrl,ref.sizeBytes,ref.sha256))
        }
        checkCloudEpoch(session,manifest.settings.getString("libraryEpoch"))
        fun chunk(sha: String) = cache.loadChunk(scope, sha) ?: throw java.io.IOException("云对象块暂不可用")
        return restoreSession?.read(descriptor, ::chunk)
            ?: codec.restoreObjects(key, manifest.objectSubset(listOf(descriptor)), ::chunk).getValue(descriptor.name)
    }

    private suspend fun uploadSnapshot(
        session: PhoneAccountSession,
        accountKey: ByteArray,
        bootstrap: CloudBootstrap,
        heads: List<CloudSnapshotHead>,
        mergedHeads: List<CloudSnapshotHead>,
        fullTransfer: Boolean,
        keyVersion: Int,
        manual: Boolean
    ): UploadOutcome {
        backupService.requireArticleProvenanceWritable()
        settings.requireUploadOwner(session.userId)
        verifyLocalKeys(session, requireNotNull(trustedBootstrap))
        val scope = client.scopeId(session)
        recordStore.markHeads(scope,heads.mapTo(hashSetOf()){it.id})
        val currentManifests = mutableListOf<CloudSnapshotManifest>()
        for (head in heads.filter { (it.keyVersion == keyVersion || it.sourceDeviceId == deviceId) && !it.sourceDeviceId.startsWith("reader-migration-") }) {
            checkCloudEpoch(session, bootstrap.libraryEpoch)
            val manifestKey = if(head.keyVersion==keyVersion) accountKey else
                keyManager.getAccountKey(session.userId,head.keyVersion) ?: if(droppedOwnKeyHead(session,head))continue else error("缺少第${head.keyVersion}版账号密钥")
            try {
                val memoKey=manifestMemoKey(session,head)
                val memo=synchronized(ownPublicationManifests){ownPublicationManifests[memoKey]}
                val manifest=memo ?: run {
                    val bytes=cache.loadManifest(scope,head.id) ?: run {
                        val remote=client.snapshot(session,head.id,manifestOnly=true)
                        validateCloudManifestHeadIdentity(head,remote.head)
                        client.download(remote.manifestSignedUrl,head.manifestSizeBytes,head.manifestSha256).also {
                            checkCloudEpoch(session,bootstrap.libraryEpoch);cache.storeManifest(scope,head.id,it,markAsLocalHead=false)
                        }
                    }
                    decodeCloudObject(head.id,"manifest") {backupService.cloudWork.manifestDecrypts++;CloudSnapshotReuse.authenticate(codec,manifestKey,head,bytes)}.also {
                        synchronized(ownPublicationManifests){ownPublicationManifests[memoKey]=it}
                    }
                }
                currentManifests+=manifest.also{observeFormat(session,it)}
            } finally {if(manifestKey!==accountKey)manifestKey.fill(0)}
        }
        val owner = CloudSnapshotReuse.Owner(deviceId,session.userId,bootstrap.libraryEpoch,scope,requireNotNull(client.knownContentGeneration(session)))
        val ownHeads = currentManifests.filter { it.sourceDeviceId == deviceId }
        val ownManifests = currentManifests.filter { it.keyVersion==keyVersion && owner.current(it) }
        val previous = ownManifests.firstOrNull()
        val ownershipUpgrade = previous == null
        if(!ownershipUpgrade && settings.ownershipUpgradeAttemptAt>0)settings.ownershipUpgradeAttemptAt=0
        val legacyHeads=ownHeads.filter(CloudSnapshotReuse::legacy)
        fun upgradePending():UploadOutcome {
            _restoreWarnings.value+=CloudRestoreWarning("legacy-own-head","ownership_upgrade_pending")
            return UploadOutcome(false,0,pendingStates=1)
        }
        if(fullTransfer && ownershipUpgrade) {
            val now=System.currentTimeMillis()
            val lastAttempt=settings.ownershipUpgradeAttemptAt
            val due=lastAttempt+CloudContentPolicy.MIN_SNAPSHOT_INTERVAL_MS
            if(!manual && lastAttempt>0 && now<due) {
                PhoneCloudSyncWorker.scheduleSnapshot(appContext,due-now)
                return if(legacyHeads.isEmpty())UploadOutcome(false,0,deferredUntil=due) else upgradePending().copy(deferredUntil=due)
            }
            settings.ownershipUpgradeAttemptAt=now
            for(manifest in legacyHeads) {
                val head=heads.single{it.id==manifest.snapshotId}
                val key=keyManager.getAccountKey(session.userId,head.keyVersion) ?: continue
                try {
                    val restored=pullSnapshot(session,key,head,true,recoverLegacyBodies=true)
                    if(!restored.complete)return upgradePending()
                } catch(error:Exception) {
                    checkCloudEpoch(session,bootstrap.libraryEpoch)
                    if(!recoverableCloudRestoreFailure(error) && error !is CloudFormatUpgradeRequired)throw error
                    return upgradePending()
                } finally {key.fill(0)}
            }
            val legacyBodies=legacyHeads.any{m->m.objects.any{d->CloudSnapshotReuse.understoodObject(d) &&
                (d.name==PRIVATE_LIBRARY_OBJECT || d.name==RELAY_LIBRARY_OBJECT || d.name.startsWith("private/articles/") || d.privateArticle!=null || d.privateBook!=null)}}
            if(legacyBodies && (repository.books?.missingBookIds().orEmpty().isNotEmpty() || repository.missingCloudBodyIds().isNotEmpty()))return upgradePending()
            if(legacyHeads.any{m->m.objects.any{it.name==NOTES_STATE_OBJECT || it.name==NOTES_ARCHIVE_OBJECT}} &&
                noteRepository.allNotes().filterNot{it.deleted}.any{note->
                    com.lightningstudio.watchrss.phone.connection.bluetooth.NoteAssetSyncPayload.referencedStorageKeys(note.markdown)
                        .any {
                            !com.lightningstudio.watchrss.phone.data.note.NoteAssetFiles.current(
                                syncV2Database?.invoke()?.openHelper?.writableDatabase, appContext.filesDir, it
                            ).isFile
                        }
                })return upgradePending()
        }
        val privateObservation=CloudExportFileWitness.observePrivate(appContext.filesDir)
        val closedPrivateArchive=settings.closedPrivateArchive()
        fun filesProven(manifest:CloudSnapshotManifest)=CloudSnapshotReuse.privateFilesProven(manifest,owner,privateObservation,
            closedPrivateArchive,heads.singleOrNull{it.id==manifest.snapshotId}?.manifestSha256)
        val provenOwnManifests=ownManifests.filter(::filesProven)
        val privateProofChanged=fullTransfer && (previous==null || !filesProven(previous))
        val privateFingerprint = if (fullTransfer) backupService.privateCloudFingerprint() else previous?.settings?.optString("privateBodyFingerprintV2")?.takeIf { it.isNotBlank() }
        val pendingManifest = cache.loadPendingManifest(scope)?.let { (id, bytes) ->
            runCatching { codec.decryptManifest(accountKey,id,bytes) }.getOrNull()?.takeIf {
                it.keyVersion == keyVersion && owner.current(it) &&
                    it.allChunks.all { chunk -> cache.loadChunk(scope,chunk.ciphertextSha256) != null }
            }
        }
        val writeOverlay = formatWritePolicy.localWrite && formatWritePolicy.canWrite(client.formatCapabilities(session))
        val privateFilesRevision=privateObservation.token
        val bodySource = (ownManifests + listOfNotNull(pendingManifest)).firstOrNull {
            filesProven(it) && (CloudSnapshotReuse.canCarry(it, owner, keyVersion, privateFingerprint) ||
                writeOverlay && owner.current(it) && it.objects.any{d->d.name==PRIVATE_LIBRARY_OBJECT && d.access==CloudFormatAccess.WRITABLE})
        }
        if(fullTransfer && !writeOverlay && ownManifests.any{it.objects.any{d->d.name==CloudPrivateOverlay.NAME}} &&
            ownManifests.none{it.settings.optString("privateBodyFingerprintV2")==privateFingerprint}) {
            pendingFormat(session,"manifest:private-overlay-write-disabled")
            throw CloudFormatUpgradeRequired("overlay_write_disabled")
        }
        val priorBodies = bodySource?.objects.orEmpty().filter { it.name == PRIVATE_LIBRARY_OBJECT }
        if (!fullTransfer && priorBodies.isEmpty()) return UploadOutcome(false,0)
        traceSync("private-archive:start")
        val createdArchive=if (priorBodies.isEmpty() && fullTransfer) backupService.createCloudPrivateArchiveExport() else null
        try {
        traceSync("private-archive:done:bytes=${createdArchive?.file?.length() ?: 0}:carried=${priorBodies.size}")
        val overlayRows=mutableListOf<Pair<CloudSnapshotManifest,CloudPrivateOverlayEntry>>()
        if(writeOverlay && fullTransfer)for(manifest in ownManifests) {
            val index=manifest.objects.singleOrNull{it.name==CloudPrivateOverlay.NAME} ?: continue
            val bytes=materializeObject(session,accountKey,manifest,index,heads)
            CloudPrivateOverlay.decode(bytes).forEach{overlayRows+=manifest to it}
        }
        val oldOverlay=CloudPrivateOverlay.merge(overlayRows.map{it.second})
        val winningObjects=oldOverlay.mapNotNull { entry ->
            val name=entry.objectName ?: return@mapNotNull null
            val ties=overlayRows.filter{it.second==entry}
            val descriptors=ties.map{(m,_)->m.objects.singleOrNull{it.name==name} ?: throw java.io.IOException("私有覆盖对象暂不可用")}
            if(descriptors.map{it.toRawString()}.distinct().size!=1)throw CloudFormatUpgradeRequired("overlay_body_conflict")
            val source=ties.first().first
            name to (source to (source.objects.singleOrNull{it.name==name} ?: throw java.io.IOException("私有覆盖对象暂不可用")))
        }.toMap()
        val overlayExport=if(writeOverlay && fullTransfer && createdArchive==null && bodySource!=null && privateFingerprint!=bodySource.settings.optString("privateBodyFingerprintV2")) {
            val backing=materializeObject(session,accountKey,bodySource,priorBodies.single(),heads)
            val oldBytes=winningObjects.filterKeys{it.startsWith("private/articles/")}.mapValues{(_,pair)->materializeObject(session,accountKey,pair.first,pair.second,heads)}
            try {backupService.createPrivateOverlayExport(backing,oldOverlay,oldBytes)}
            catch(error:CloudFormatUpgradeRequired) {pendingFormat(session,"manifest:private-overlay-pending");throw error}
        } else null
        val notes = noteRepository.allNotes()
        val logicalObjects = buildList {
            createdArchive?.let { add(CloudLogicalObject(PRIVATE_LIBRARY_OBJECT,it.file,false)) }
            overlayExport?.let { value ->
                addAll(value.objects)
                add(CloudLogicalObject(CloudPrivateOverlay.NAME,CloudPrivateOverlay.encode(value.entries)))
            }
            add(CloudLogicalObject(NOTES_STATE_OBJECT, NoteCloudStateCodec.encode(notes)))
            if (notes.any { !it.deleted }) add(CloudLogicalObject(NOTES_ARCHIVE_OBJECT, bytes = run { backupService.cloudWork.notesZips++; noteTransfer.exportZip() }))
        }
        val overlayCarried=if(overlayExport!=null) {
            val live=overlayExport.entries.mapNotNull{it.objectName}.toSet()
            winningObjects.values.map{it.second}.filter{it.name in live && it.name !in logicalObjects.map{l->l.name}}
        } else emptyList()
        val retiredNotesObjects = if (notes.none { !it.deleted }) {
            // The common own-format guard below protects retirement as well as replacement.
            setOf(NOTES_ARCHIVE_OBJECT)
        } else emptySet()
        val replaced=logicalObjects.map{it.name}.toSet()+retiredNotesObjects+if(overlayExport!=null || createdArchive!=null)ownManifests.flatMap{it.objects}.filter{it.name.startsWith("private/articles/")||it.name.startsWith("books/")||it.name==CloudPrivateOverlay.NAME}.map{it.name} else emptyList()
        val carried = CloudSnapshotReuse.preserveObjects(ownManifests,replaced,priorBodies+overlayCarried,owner)
        if(logicalObjects.size+carried.size>1024) {
            pendingFormat(session,"manifest:private-overlay-capacity")
            throw CloudFormatUpgradeRequired("manifest_object_limit")
        }
        val parentHeads = mergedHeads.associate { it.sourceDeviceId to it.id }
        val observedHeads = mergedHeads.associate { it.sourceDeviceId to it.deviceSequence }
        val contentHash = CloudSnapshotContent.hash(logicalObjects, carried, keyVersion, privateFingerprint)
        val contentChanged = privateProofChanged || ownershipUpgrade || previous?.settings?.optString("snapshotContentHashV3") != contentHash
        val lastPublished = maxOf(settings.lastSnapshotPublishedAt,
            heads.filter { it.sourceDeviceId == deviceId }.mapNotNull { head -> head.completedAt?.let { runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrNull() } }.maxOrNull() ?: 0)
        if (!CloudContentPolicy.shouldPublish(contentChanged, manual || ownershipUpgrade, lastPublished, System.currentTimeMillis())) {
            val due = if (contentChanged && !manual) lastPublished + CloudContentPolicy.MIN_SNAPSHOT_INTERVAL_MS else 0L
            createdArchive?.close()
            if (due > 0) PhoneCloudSyncWorker.scheduleSnapshot(appContext,due-System.currentTimeMillis())
            val stillProven=if(fullTransfer && privateObservation==CloudExportFileWitness.observePrivate(appContext.filesDir))provenOwnManifests else emptyList()
            return UploadOutcome(false,0,ownershipReady=!ownershipUpgrade,confirmedArticleIds=CloudSnapshotReuse.completedArticleIds(stillProven,owner,keyVersion,privateFingerprint),deferredUntil=due,confirmedBookIds=CloudSnapshotReuse.completedBookIds(stillProven,owner,keyVersion,privateFingerprint))
        }
        for(manifest in ownHeads) {
            try { CloudSnapshotReuse.requireOwnPublicationWritable(manifest) }
            catch(error:CloudFormatUpgradeRequired) {pendingFormat(session,"manifest:${manifest.snapshotId}");throw error}
        }
        val authenticatedHashes=authenticatedObjectHashes(session,accountKey,ownManifests,heads,logicalObjects)
        val serverSequence = bootstrap.devices
            .firstOrNull { it.deviceId == deviceId }
            ?.lastSequence
            ?: 0L
        val reusableManifests = ownManifests
        val bodyIds=overlayExport?.articleIds ?: createdArchive?.articleIds ?: bodySource?.settings?.optJSONArray("privateBodyArticleIds")?.let { ids ->
            (0 until ids.length()).map { ids.getString(it) }.toSet()
        }.orEmpty()
        val bookIds=overlayExport?.bookIds ?: createdArchive?.bookIds ?: bodySource?.settings?.optJSONArray("privateBodyBookIds")?.let { ids ->
            (0 until ids.length()).map {ids.getString(it)}.toSet()
        }.orEmpty()
        val snapshotSettings = org.json.JSONObject().put("backendScope",scope).put("contentGeneration",client.knownContentGeneration(session)).put("privateBodyBookIds",JSONArray(bookIds.sorted())).put("snapshotContentLayout",3).put("libraryEpoch",bootstrap.libraryEpoch)
            .put("privateFilesRevision",privateFilesRevision).put("ownerUserId",session.userId).put("snapshotContentHashV3",contentHash).put("privateBodyArticleIds",JSONArray(bodyIds.sorted()))
            .put(CloudSnapshotReuse.OWN_OBJECTS_SETTING,CloudSnapshotReuse.OWN_OBJECTS_VERSION)
        // Stamp only the observation actually used by this export/carry. A concurrent install
        // leaves this head unproven, even if a different scope later consumes the root window.
        if(fullTransfer && privateObservation==CloudExportFileWitness.observePrivate(appContext.filesDir)) {
            snapshotSettings.put(CloudSnapshotReuse.PRIVATE_FILES_OBSERVATION,privateObservation.json())
        }
        if (privateFingerprint != null && (!fullTransfer || privateFingerprint == backupService.privateCloudFingerprint())) {
            snapshotSettings.put("privateBodyFingerprintV2",privateFingerprint)
        }
        val encrypted = try { codec.create(
            accountKey = accountKey,
            keyVersion = keyVersion,
            sourceDeviceId = deviceId,
            deviceSequence = run { checkCloudEpoch(session, bootstrap.libraryEpoch); settings.nextSequence(serverSequence) },
            logicalObjects = logicalObjects.map { it.copy(incrementalChunks = true) },
            parentHeads = parentHeads,
            observedHeads = observedHeads,
            previousManifest = previous,
            carryForwardObjects = carried,
            reusableManifests = reusableManifests + listOfNotNull(pendingManifest),
            snapshotSettings = snapshotSettings,
            authenticatedObjectHashes = authenticatedHashes,
            privateOverlay = overlayExport!=null || carried.any{it.name==CloudPrivateOverlay.NAME},
            onReusedChunk = { descriptor, materialize ->
                if (cache.loadChunk(client.scopeId(session), descriptor.ciphertextSha256) == null) {
                    cache.storeChunk(client.scopeId(session), descriptor.ciphertextSha256, materialize())
                }
            }
        ) } finally { createdArchive?.close() }
        encrypted.newCiphertextChunks.forEach { (sha, bytes) ->
            cache.storeChunk(client.scopeId(session), sha, bytes)
        }
        checkCloudEpoch(session, bootstrap.libraryEpoch)
        cache.storePendingManifest(client.scopeId(session), encrypted.manifest.snapshotId, encrypted.encryptedManifest,
            encrypted.manifest.allChunks.map { it.ciphertextSha256 })
        traceSync("upload-chunks:new=${encrypted.newCiphertextChunks.size}:total=${encrypted.manifest.allChunks.size}:newBytes=${encrypted.newCiphertextChunks.values.sumOf { it.size.toLong() }}")
        update(CloudSyncPhase.UPLOADING, "正在预留云空间", bootstrap.member)
        if(overlayExport!=null && !formatWritePolicy.canWrite(client.formatCapabilities(session)))throw CloudFormatUpgradeRequired("overlay_write_disabled")
        val reservation = client.reserveSnapshot(session, encrypted, settings.retentionDays, bootstrap.libraryEpoch)
        traceSync("upload-plan:objects=${reservation.missingObjects.size}:bytes=${reservation.missingObjects.sumOf { it.sizeBytes }}")
        var uploadedBytes = 0L
        var uploadedObjects = 0
        val uploadSlots = kotlinx.coroutines.sync.Semaphore(3)
        val progressLock = Any()
        kotlinx.coroutines.coroutineScope {
        reservation.missingObjects.map { target -> async { uploadSlots.withPermit {
            checkCloudEpoch(session, bootstrap.libraryEpoch)
            val bytes = if (target.kind == "manifest") {
                encrypted.encryptedManifest
            } else {
                cache.loadChunk(client.scopeId(session), target.sha256)
                    ?: error("本地缺少待上传加密块 ${target.sha256}")
            }
            var attempt = 0
            var sent = false
            while (true) {
                checkCloudEpoch(session, bootstrap.libraryEpoch)
                try {
                    // Late blocks need a fresh URL on slow links.
                    val fresh = client.refreshUpload(session, target, bootstrap.libraryEpoch)
                    if (!fresh.alreadyUploaded) {
                        client.uploadCiphertext(session, fresh, bytes, bootstrap.libraryEpoch)
                        sent = true
                    }
                    break
                } catch (error: java.io.IOException) {
                    val status = when (error) {
                        is CloudHttpException -> error.status
                        is CloudObjectUploadException -> error.status
                        else -> null
                    }
                    if (status != null && status !in setOf(408, 429, 500, 502, 503, 504)) throw error
                    if (++attempt >= 3) throw error
                    traceSync("upload-retry:$attempt")
                    kotlinx.coroutines.delay(attempt * 1000L)
                }
            }
            synchronized(progressLock) {
                if (sent) uploadedBytes += bytes.size
                uploadedObjects++
                if (uploadedObjects % 20 == 0 || uploadedObjects == reservation.missingObjects.size) traceSync("upload-progress:$uploadedObjects/${reservation.missingObjects.size}:bytes=$uploadedBytes")
                update(CloudSyncPhase.UPLOADING, "已上传 ${formatBytes(uploadedBytes)}", bootstrap.member, uploadedBytes)
            }
        } } }.awaitAll()
        }
        traceSync("upload-verify:start")
        update(CloudSyncPhase.UPLOADING, "正在完成同步", bootstrap.member, uploadedBytes)
        if(overlayExport!=null && !formatWritePolicy.canWrite(client.formatCapabilities(session)))throw CloudFormatUpgradeRequired("overlay_write_disabled")
        client.completeSnapshot(session, encrypted, bootstrap.libraryEpoch)
        traceSync("upload-verify:done")
        checkCloudEpoch(session,bootstrap.libraryEpoch)
        recordStore.markHeads(scope,heads.filter{it.sourceDeviceId!=deviceId}.mapTo(mutableSetOf()){it.id}+encrypted.manifest.snapshotId)
        observeFormat(session,encrypted.manifest)
        recordStore.clearSnapshotPending(client.scopeId(session))
        _formatStatus.value=recordStore.formatStatus(client.scopeId(session))
        cache.storeManifest(client.scopeId(session),
            encrypted.manifest.snapshotId,
            encrypted.encryptedManifest,
            markAsLocalHead = true
        )
        cache.recordManifestReferences(client.scopeId(session),
            encrypted.manifest.snapshotId,
            encrypted.manifest.allChunks.map(CloudChunkDescriptor::ciphertextSha256)
        )
        cache.clearPendingManifest(client.scopeId(session), encrypted.manifest.snapshotId)
        cache.prune(client.scopeId(session))
        checkCloudEpoch(session, bootstrap.libraryEpoch); settings.markApplied(deviceId, encrypted.manifest.deviceSequence, full = fullTransfer)
        checkCloudEpoch(session, bootstrap.libraryEpoch); settings.markApplied(deviceId, encrypted.manifest.deviceSequence, full = false)
        checkCloudEpoch(session, bootstrap.libraryEpoch); settings.markUploaded(contentHash, parentHeads, full = fullTransfer)
        checkCloudEpoch(session, bootstrap.libraryEpoch)
        settings.markUploaded(contentHash,parentHeads,full = false)
        settings.lastSnapshotPublishedAt = System.currentTimeMillis()
        if(ownershipUpgrade)settings.ownershipUpgradeAttemptAt=0
        val privateStillProven=fullTransfer && privateObservation==CloudExportFileWitness.observePrivate(appContext.filesDir)
        return UploadOutcome(true, uploadedBytes, ownershipReady=true,
            publishedHead=CloudSnapshotHead(encrypted.manifest.snapshotId,deviceId,encrypted.manifest.deviceSequence,keyVersion,
                CloudSnapshotCodec.sha256(encrypted.encryptedManifest),encrypted.encryptedManifest.size.toLong(),parentHeads,observedHeads), confirmedArticleIds=if (privateStillProven && privateFingerprint == backupService.privateCloudFingerprint()) bodyIds else emptySet(),
            confirmedBookIds=if (privateStillProven && privateFingerprint == backupService.privateCloudFingerprint()) bookIds else emptySet())
        } finally {createdArchive?.close()}
    }

    private fun loadLatestManifest(
        userId: String,
        accountKey: ByteArray,
        keyVersion: Int
    ): CloudSnapshotManifest? =
        cache.loadLatestManifest(userId)?.let { (snapshotId, bytes) ->
            runCatching { codec.decryptManifest(accountKey, snapshotId, bytes) }
                .getOrNull()
                ?.takeIf { it.keyVersion == keyVersion }
        }

    private suspend fun ensureApprovalIdentity(session: PhoneAccountSession, bootstrap: CloudBootstrap) {
        if (!keyManager.hasAccountKey(session.userId)) return
        val device = bootstrap.devices.firstOrNull { it.deviceId == deviceId }
        if (device?.revokedAt != null) { invalidateEpoch(session,"cloud_device_revoked"); throw CloudTrustException() }
        registerCurrentDevice(session, bootstrap.libraryEpoch)
        storeEnvelopeForCurrentDevice(session, bootstrap.libraryEpoch)
    }
    private suspend fun registerCurrentDevice(session: PhoneAccountSession, expectedEpoch: String? = client.knownEpoch(session)) {
        val bootstrap = trustedBootstrap ?: client.bootstrap(session)
        val operationEpoch = expectedEpoch ?: bootstrap.libraryEpoch
        checkCloudEpoch(session, operationEpoch)
        val spki = keyManager.devicePublicKeySpki(session.userId, deviceId)
        val version = if (keyManager.hasAccountKey(session.userId)) keyManager.currentKeyVersion(session.userId)
            else bootstrap.keyCommitments.maxOfOrNull { it.keyVersion } ?: (bootstrap.keyVersionFloor + 1)
        val key = keyManager.getAccountKey(session.userId, version)
        try {
            if (key != null) verifyLocalKeys(session, bootstrap)
            val label = "手机 · ${Build.MODEL}"
            if (key != null && bootstrap.devices.any { it.deviceId == deviceId && it.revokedAt != null }) {
                client.registerDevice(session, deviceId, label, spki, version, expectedEpoch = operationEpoch)
                checkCloudEpoch(session, operationEpoch)
            }
            client.registerDevice(session, deviceId, label, spki, version,
                key?.let { CloudProtocolV2.attestation(it, session.userId, bootstrap.libraryEpoch, deviceId, spki.base64Bytes()) },
                if (key == null) null else version, operationEpoch)
        } finally { key?.fill(0) }
    }
    private suspend fun storeEnvelopeForCurrentDevice(session: PhoneAccountSession, expectedEpoch: String? = client.knownEpoch(session)) {
        val bootstrap = validatedBootstrap(session)
        checkCloudEpoch(session, expectedEpoch ?: bootstrap.libraryEpoch)
        val own = bootstrap.devices.firstOrNull { it.deviceId == deviceId } ?: return
        require(deviceAuthenticated(session, bootstrap, own)) { "设备需要重新批准" }
        distributeMissing(session, bootstrap, listOf(own))
    }

    private fun requireSession(expectedUserId: String? = null): PhoneAccountSession {
        val session = accountRepository.session.value
        check(expectedUserId == null || session?.userId == expectedUserId) { ACCOUNT_CHANGED }
        return (session ?: error("请先登录腕上RSS账号")).also {
            check(it.isUsableForAuthentication) { "请先完成账号重新认证" }
            synchronized(syncStateLock) {
                bindScope(it)
                settings.claimLegacyOwner(it.userId)
            }
        }
    }

    private fun update(
        phase: CloudSyncPhase,
        message: String,
        member: CloudMemberState? = _state.value.member,
        uploadedBytes: Long = _state.value.uploadedBytes,
        downloadedBytes: Long = _state.value.downloadedBytes,
        completedAt: Long = _state.value.lastCompletedAt,
        errorCode: String? = null
    ) {
        updateSyncState {
            PhoneCloudSyncState(
                phase = phase,
                message = message,
                member = member,
                uploadedBytes = uploadedBytes,
                downloadedBytes = downloadedBytes,
                lastCompletedAt = completedAt,
                errorCode = errorCode
            )
        }
    }

    private fun formatBytes(bytes: Long): String =
        if (bytes < 1024 * 1024) "${bytes / 1024} KiB" else "%.1f MiB".format(bytes / 1048576.0)

    private data class PullOutcome(
        val downloadedBytes: Long,
        val pendingStates: Int,
        val changed: Boolean,
        val stateApplied: Boolean,
        val complete: Boolean,
        val warningsOnly: Boolean
    )

    private data class UploadOutcome(val uploaded: Boolean, val bytes: Long, val confirmedArticleIds: Set<String> = emptySet(), val deferredUntil: Long = 0, val confirmedBookIds: Set<String> = emptySet(), val pendingStates:Int = 0, val ownershipReady:Boolean = false, val publishedHead:CloudSnapshotHead? = null)

    private data class DecodedSnapshotObjects(
        val download: CloudSnapshotDownload,
        val objects: Map<String, ByteArray>,
        val manifest: CloudSnapshotManifest
    )

    private companion object {
        const val RESET_UPGRADE = "upgrade"
        const val RESET_RECOVERY = "recovery"
        const val RESET_BLUETOOTH = "bluetooth_pending"
        const val RESET_ATTEMPT = "attempt"
        private const val ACCOUNT_CHANGED = "账号已切换，请重新操作"
        private const val SYNC_V2_ROUND_TIMEOUT_MS = 330_000L
        private const val PRIVATE_LIBRARY_OBJECT = "private-library.wrss"
        private const val RSS_STATE_OBJECT = "rss-state.json"
        private const val NOTES_STATE_OBJECT = "notes-state.json"
        private const val NOTES_ARCHIVE_OBJECT = "notes-assets.zip"
        private const val RELAY_LIBRARY_OBJECT = "library-sync.json"
    }
}

internal fun deviceApprovalKeyVersion(bootstrap: CloudBootstrap): Int =
    bootstrap.keyEnvelopes.maxOfOrNull { it.envelope.keyVersion }
        ?: bootstrap.devices.maxOfOrNull { it.keyVersion }
        ?: 1

internal fun deviceApprovalEnvelopes(
    bootstrap: CloudBootstrap,
    deviceId: String
): List<StoredCloudKeyEnvelope> = bootstrap.keyEnvelopes
    .filter { it.recipientType == "device" && it.recipientDeviceId == deviceId }
    .sortedBy { it.envelope.keyVersion }

internal fun isCloudKeySetupComplete(
    envelopes: List<StoredCloudKeyEnvelope>,
    devices: List<RegisteredCloudDevice>,
    deviceId: String,
    keyVersion: Int
): Boolean {
    val recoveryReady = envelopes.any {
        it.recipientType == "recovery" && it.envelope.keyVersion == keyVersion
    }
    val deviceEnvelopeReady = envelopes.any {
        it.recipientType == "device" &&
            it.recipientDeviceId == deviceId &&
            it.envelope.keyVersion == keyVersion
    }
    val deviceReady = devices.any {
        it.deviceId == deviceId && it.revokedAt == null && it.keyVersion == keyVersion
    }
    return recoveryReady && deviceEnvelopeReady && deviceReady
}

internal const val SYNC_V3_HEAD_POLL_INTERVAL_MS = 5_000L

internal fun syncV3HeadReply(status: JSONObject): CloudHeadReply {
    val migrationState = status.optString("migrationState")
    val libraryId = status.opt("libraryId")?.takeUnless { it === JSONObject.NULL }?.toString().orEmpty()
    val headSeq = status.opt("headSeq")?.takeUnless { it === JSONObject.NULL }?.toString().orEmpty()
    val activeKeyVersion = status.optLong("activeKeyVersion", 0L)
    val writable = status.optBoolean("writable", false)
    val tag = "v3:$migrationState:$libraryId:$headSeq:$activeKeyVersion:$writable"
    val pollAfterMs = status.optLong("pollAfterMs", 0L)
        .takeIf { it > 0L }
        ?: SYNC_V3_HEAD_POLL_INTERVAL_MS
    return CloudHeadReply.Head(etag = tag, pollAfterMs = pollAfterMs)
}

// Retained RFCOMM custody copies, incomplete transfers and quarantined bytes can be the last local copy.
private fun hasRetiredRecoveryFiles(files: java.io.File, cacheName: String): Boolean {
    if (!cacheName.matches(Regex("[0-9a-f]{64}"))) return false
    val parent = files.toPath().resolve("syncv2")
    val repo = parent.resolve(cacheName)
    if (!java.nio.file.Files.isDirectory(parent, java.nio.file.LinkOption.NOFOLLOW_LINKS) ||
        !java.nio.file.Files.isDirectory(repo, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return false
    return java.nio.file.Files.walk(repo).use { paths ->
        paths.anyMatch {
            val name = it.fileName.toString()
            name.endsWith(".bad") || name.endsWith(".part") || name.endsWith(".next") ||
                name.contains(".local-") || name.contains(".local2-")
        }
    }
}

/** The directory name comes from the authenticated v2 account and repository pin.
 * Never follow links, including a link replacing the shared parent. */
internal fun pruneRetiredRepository(files: java.io.File, cacheName: String): Long {
    if (!cacheName.matches(Regex("[0-9a-f]{64}"))) return 0L
    val parent = files.toPath().resolve("syncv2")
    val repo = parent.resolve(cacheName)
    val noLinks = java.nio.file.LinkOption.NOFOLLOW_LINKS
    if (!java.nio.file.Files.isDirectory(parent, noLinks) || !java.nio.file.Files.isDirectory(repo, noLinks)) return 0L
    var freed = 0L
    java.nio.file.Files.walkFileTree(repo, object : java.nio.file.SimpleFileVisitor<java.nio.file.Path>() {
        override fun visitFile(path: java.nio.file.Path, attrs: java.nio.file.attribute.BasicFileAttributes):
            java.nio.file.FileVisitResult {
            java.nio.file.Files.delete(path)
            if (attrs.isRegularFile) freed += attrs.size()
            return java.nio.file.FileVisitResult.CONTINUE
        }

        override fun postVisitDirectory(path: java.nio.file.Path, failure: java.io.IOException?): java.nio.file.FileVisitResult {
            if (failure != null) throw failure
            java.nio.file.Files.delete(path)
            return java.nio.file.FileVisitResult.CONTINUE
        }
    })
    return freed
}

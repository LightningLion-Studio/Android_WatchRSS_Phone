package com.lightningstudio.watchrss.phone

import android.content.Context
import androidx.room.Room
import com.lightningstudio.watchrss.phone.account.AccountEnvironment
import com.lightningstudio.watchrss.phone.account.EncryptedAccountSessionStore
import com.lightningstudio.watchrss.phone.account.PhoneAccountClient
import com.lightningstudio.watchrss.phone.account.PhoneAccountRepository
import com.lightningstudio.watchrss.phone.data.about.AboutSectionRepository
import com.lightningstudio.watchrss.phone.data.ai.AiDisclosureRepository
import com.lightningstudio.watchrss.phone.data.ai.PhoneAiSettingsStore
import com.lightningstudio.watchrss.phone.data.ai.PhoneAiSummaryService
import com.lightningstudio.watchrss.phone.account.PhoneInstallationIdentity
import com.lightningstudio.watchrss.phone.account.LicenseDeviceIdentity
import com.lightningstudio.watchrss.phone.account.AppAccessCoordinator
import com.lightningstudio.watchrss.phone.connection.bluetooth.PhoneBluetoothSyncManager
import com.lightningstudio.watchrss.phone.cloud.PhoneCloudChangeScheduler
import com.lightningstudio.watchrss.phone.cloud.PhoneCloudHeadPoller
import com.lightningstudio.watchrss.phone.cloud.PhoneCloudClient
import com.lightningstudio.watchrss.phone.cloud.PhoneCloudSyncService
import com.lightningstudio.watchrss.phone.data.backup.WatchRssBackupService
import com.lightningstudio.watchrss.phone.data.db.PhoneCompanionDatabase
import com.lightningstudio.watchrss.phone.data.db.PhoneLlmTokenUsageRepository
import com.lightningstudio.watchrss.phone.data.importer.AndroidWebArticleImporter
import com.lightningstudio.watchrss.phone.data.local.FileArticleContentStore
import com.lightningstudio.watchrss.phone.data.local.PhoneDeviceIdentity
import com.lightningstudio.watchrss.phone.data.log.BluetoothDebugLog
import com.lightningstudio.watchrss.phone.data.note.NoteEditorPreferenceMigration
import com.lightningstudio.watchrss.phone.data.note.NoteRepository
import com.lightningstudio.watchrss.phone.data.repo.PhoneCompanionRepository
import com.lightningstudio.watchrss.phone.data.reader.ReaderPresetRepository
import com.lightningstudio.watchrss.phone.data.reader.ReaderPresetTransferService
import com.lightningstudio.watchrss.phone.data.telemetry.BtSyncTelemetry
import com.lightningstudio.watchrss.phone.data.telemetry.PhoneUsageTelemetry
import com.lightningstudio.watchrss.phone.rollout.ClientConfigRepository
import com.lightningstudio.watchrss.phone.data.storage.AppStorageManager
import com.lightningstudio.watchrss.phone.onboarding.OnboardingDraftStore
import com.lightningstudio.watchrss.phone.onboarding.OnboardingProfileStore
import com.lightningstudio.watchrss.phone.push.OppoPushCoordinator
import com.lightningstudio.watchrss.phone.push.PhonePushRegistrationUploader
import com.lightningstudio.watchrss.phone.push.PushRegistrationStore
import com.lightningstudio.watchrss.phone.review.OppoReviewCoordinator
import com.lightningstudio.watchrss.phone.review.ReviewGateStore
import com.lightningstudio.watchrss.phone.tips.TipCatalog
import com.lightningstudio.watchrss.phone.tips.TipEventStore
import com.lightningstudio.watchrss.phone.tips.TipManager
import com.lightningstudio.watchrss.phone.tips.TipStateStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

class PhoneCompanionContainer(context: Context) {
    val syncDiagnostics by lazy {com.lightningstudio.watchrss.phone.diagnostics.SyncDiagnostics.open(context.applicationContext)}
    private fun <T> withDiagnosticLibrary(empty:()->T,read:(com.lightningstudio.watchrss.phone.diagnostics.LibraryDiagnostics)->T):T {
        val file=appContext.getDatabasePath("watchrss-phone.db")
        if(!file.isFile)return empty()
        // Never open Room here: opening it can create a database or run migrations.
        return android.database.sqlite.SQLiteDatabase.openDatabase(
            file.path,
            null,
            android.database.sqlite.SQLiteDatabase.OPEN_READONLY,
            com.lightningstudio.watchrss.phone.data.db.NonDestructiveDatabaseErrorHandler.readOnly("watchrss-phone.db")
        ).use { database ->
            val query=object:com.lightningstudio.watchrss.phone.diagnostics.DiagnosticQuery {override fun query(sql:String,args:Array<String>)=database.rawQuery(sql,args)}
            read(com.lightningstudio.watchrss.phone.diagnostics.LibraryDiagnostics(query,java.io.File(appContext.filesDir,"imported_books"),articleContentStore,syncDiagnostics.bookRejections()))
        }
    }
    fun diagnosticLibraryPage(offset:Int=0,limit:Int=8)=withDiagnosticLibrary({org.json.JSONObject().put("books",org.json.JSONArray()).put("offset",offset).put("nextOffset",org.json.JSONObject.NULL)}){it.page(offset,limit)}
    fun diagnosticLibraryBooks()=withDiagnosticLibrary({org.json.JSONArray()}){it.books()}
    fun diagnosticLibrarySummary()=withDiagnosticLibrary({com.lightningstudio.watchrss.phone.diagnostics.DiagnosticFields.summary()}){it.summary()}
    fun diagnosticLibrarySnapshot()=withDiagnosticLibrary({org.json.JSONArray() to com.lightningstudio.watchrss.phone.diagnostics.DiagnosticFields.summary()}){it.books() to it.summary()}
    private val appContext = context.applicationContext
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var platformReadingSave: kotlinx.coroutines.Job? = null

    @Synchronized
    internal fun savePlatformReadingProgress(save: suspend () -> Unit) {
        val previous = platformReadingSave
        platformReadingSave = appScope.launch {
            previous?.join()
            save()
        }
    }
    private val accountEnvironment: AccountEnvironment by lazy {
        AccountEnvironment.active(appContext)
    }

    internal fun noteAssetFile(key: String): java.io.File? =
        com.lightningstudio.watchrss.phone.data.note.NoteAssetFiles.readable(database.openHelper.readableDatabase, appContext.filesDir, key)

    internal fun noteAssetDatabase(): androidx.sqlite.db.SupportSQLiteDatabase =
        database.openHelper.writableDatabase

    private val database: PhoneCompanionDatabase by lazy {
        Room.databaseBuilder(
            appContext,
            PhoneCompanionDatabase::class.java,
            "watchrss-phone.db"
        ).openHelperFactory(
            com.lightningstudio.watchrss.phone.data.db.NonDestructiveSupportSQLiteOpenHelperFactory(
                label = "watchrss-phone.db"
            )
        ).addMigrations(
            PhoneCompanionDatabase.MIGRATION_1_2,
            PhoneCompanionDatabase.MIGRATION_2_3,
            PhoneCompanionDatabase.MIGRATION_3_4,
            PhoneCompanionDatabase.MIGRATION_4_5,
            PhoneCompanionDatabase.MIGRATION_5_6,
            PhoneCompanionDatabase.MIGRATION_6_7,
            PhoneCompanionDatabase.MIGRATION_7_8,
            PhoneCompanionDatabase.MIGRATION_8_9,
            PhoneCompanionDatabase.MIGRATION_9_10,
            PhoneCompanionDatabase.MIGRATION_10_11,
            PhoneCompanionDatabase.MIGRATION_11_12,
            PhoneCompanionDatabase.MIGRATION_12_13,
            PhoneCompanionDatabase.MIGRATION_13_14,
            PhoneCompanionDatabase.MIGRATION_14_15,
            PhoneCompanionDatabase.MIGRATION_15_16,
            PhoneCompanionDatabase.MIGRATION_16_17,
            PhoneCompanionDatabase.MIGRATION_17_18,
            PhoneCompanionDatabase.MIGRATION_18_19,
            PhoneCompanionDatabase.MIGRATION_19_20,
            PhoneCompanionDatabase.MIGRATION_20_21
        )
            .addCallback(NoteEditorPreferenceMigration)
            .addCallback(PhoneCompanionDatabase.ARTICLE_PROVENANCE_CALLBACK)
            .build()
    }

    internal val localSyncV2Projection by lazy {
        com.lightningstudio.watchrss.phone.syncv2.SyncV2ProjectionFactory(appContext, database)
    }

    private val deviceIdentity: PhoneDeviceIdentity by lazy {
        PhoneDeviceIdentity(appContext)
    }

    val pushRegistrationStore: PushRegistrationStore by lazy {
        PushRegistrationStore(appContext)
    }

    val pushRegistrationUploader: PhonePushRegistrationUploader by lazy {
        PhonePushRegistrationUploader(
            environment = accountEnvironment,
            accountRepository = accountRepository,
            deviceAccessTokenProvider = { appAccessCoordinator.deviceAccessToken },
            installId = installationIdentity.installId,
            deviceId = deviceIdentity.deviceId
        )
    }

    val oppoPushCoordinator: OppoPushCoordinator by lazy {
        OppoPushCoordinator(appContext, pushRegistrationStore, pushRegistrationUploader)
    }

    val reviewGateStore: ReviewGateStore by lazy {
        ReviewGateStore(appContext)
    }

    val oppoReviewCoordinator: OppoReviewCoordinator by lazy {
        OppoReviewCoordinator(appContext, reviewGateStore)
    }

    /** Stable peer id shared by RFCOMM and the RTOS BLE note transports. */
    val syncDeviceId: String
        get() = deviceIdentity.deviceId

    private val installationIdentity: PhoneInstallationIdentity by lazy {
        PhoneInstallationIdentity(appContext)
    }

    val licenseDeviceIdentity: LicenseDeviceIdentity by lazy {
        LicenseDeviceIdentity(appContext)
    }

    val firstInstalledAtMillis: Long
        get() = installationIdentity.firstInstalledAtMillis

    val accountRepository: PhoneAccountRepository by lazy {
        PhoneAccountRepository(
            environment = accountEnvironment,
            sessionStore = EncryptedAccountSessionStore(
                appContext,
                prefsName = "watchrss_account_session${accountEnvironment.storageSuffix}"
            ),
            installationIdentity = installationIdentity,
            accountClient = PhoneAccountClient(
                accountEnvironment,
                licenseDeviceIdentity,
                deviceAccessToken = {
                    com.lightningstudio.watchrss.phone.account.AppAccessStore(
                        appContext,
                        accountEnvironment.storageSuffix
                    ).load()?.deviceAccessToken
                }
            ),
            phoneDeviceId = deviceIdentity.deviceId
        ).also { account ->
            // Logging out must release cloud authorization even if the cloud panel was never opened.
            account.onReleaseCloudAuthorization = { session -> cloudSyncService.releaseCloudAuthorization(session) }
            account.onClearCloudState = { session -> cloudSyncService.discardSessionCloudState(session) }
        }
    }

    val appAccessCoordinator: AppAccessCoordinator by lazy {
        AppAccessCoordinator(
            appContext,
            accountRepository,
            licenseDeviceIdentity,
            appScope,
            onAuthorized = {
                appScope.launch { oppoPushCoordinator.retryPendingUpload() }
            }
        )
    }

    internal val clientConfig by lazy {
        ClientConfigRepository(appContext, accountEnvironment, installationIdentity.installId, appScope)
    }

    internal val btSyncTelemetry by lazy {
        BtSyncTelemetry(appContext, accountEnvironment, installationIdentity.installId)
    }

    val usageTelemetry: PhoneUsageTelemetry by lazy {
        PhoneUsageTelemetry(
            context = appContext,
            environment = accountEnvironment,
            installationIdentity = installationIdentity,
            deviceId = deviceIdentity.deviceId,
            accountRepository = accountRepository,
            appScope = appScope
        )
    }

    val tipManager: TipManager by lazy {
        TipManager(
            catalog = TipCatalog.all,
            stateBackend = TipStateStore(appContext),
            eventBackend = TipEventStore(appContext)
        ).also { manager ->
            manager.onTipShown = { usageTelemetry.recordTipShown() }
            manager.onTipDismissed = { usageTelemetry.recordTipDismissed() }
        }
    }

    val bluetoothDebugLog: BluetoothDebugLog by lazy {
        BluetoothDebugLog(appContext)
    }

    val diagnosticLogCollector: com.lightningstudio.watchrss.phone.support.DiagnosticLogCollector by lazy {
        com.lightningstudio.watchrss.phone.support.DiagnosticLogCollector(this)
    }

    val diagnosticLogReporter: com.lightningstudio.watchrss.phone.support.DiagnosticLogReporter by lazy {
        com.lightningstudio.watchrss.phone.support.DiagnosticLogReporter(
            appContext,
            accountEnvironment.backendBaseUrl
        )
    }

    val onboardingDraftStore: OnboardingDraftStore by lazy {
        OnboardingDraftStore(appContext)
    }

    val onboardingProfileStore: OnboardingProfileStore by lazy {
        OnboardingProfileStore(appContext)
    }

    val appStorageManager: AppStorageManager by lazy { AppStorageManager(appContext) }

    suspend fun compactStorageDatabase(): Long = appStorageManager.compactDatabase(
        database = database.openHelper.writableDatabase,
        cleanRetiredCloudCache = {
            if (accountRepository.hasUsableSession) cloudSyncService.cleanRetiredLegacyCache() else 0L
        },
        prepareBeforeCompact = {
            repository.pruneRssArticlesToByteLimit()
        }
    )

    val readerPresetRepository: ReaderPresetRepository by lazy {
        ReaderPresetRepository(
            context = appContext,
            database = database,
            dao = database.readerPresetDao(),
            deviceId = deviceIdentity.deviceId,
            scope = appScope
        ).also { repository ->
            appScope.launch { repository.ensureSeeded() }
        }
    }

    val readerPresetTransferService: ReaderPresetTransferService by lazy {
        ReaderPresetTransferService(appContext, readerPresetRepository)
    }

    internal val aboutSectionRepository by lazy { AboutSectionRepository.create(appContext) }
    internal val aiDisclosureRepository by lazy { AiDisclosureRepository.create(appContext) }

    val aiSettingsStore: PhoneAiSettingsStore by lazy {
        PhoneAiSettingsStore(appContext).also { it.clearLegacyApiKey() }
    }
    val aiSummaryService: PhoneAiSummaryService by lazy {
        PhoneAiSummaryService(
            environment = accountEnvironment,
            accountRepository = accountRepository,
            deviceAccessToken = { appAccessCoordinator.deviceAccessToken }
        )
    }

    private val webArticleImporter: AndroidWebArticleImporter by lazy {
        AndroidWebArticleImporter(appContext)
    }

    private val articleContentStore: FileArticleContentStore by lazy {
        FileArticleContentStore(appContext)
    }

    val llmTokenUsageRepository: PhoneLlmTokenUsageRepository by lazy {
        PhoneLlmTokenUsageRepository(
            dao = database.llmTokenUsageDao()
        )
    }

    private val publicRssClient by lazy { com.lightningstudio.watchrss.phone.cloud.PhoneCloudClient(
        environment = accountEnvironment,
        deviceAccessToken = { appAccessCoordinator.deviceAccessToken },
        refreshDeviceSession = { token, owner -> appAccessCoordinator.refreshRejectedDeviceSession(token, owner) },
        deviceSessionRequest = { appAccessCoordinator }) }

    private val rssChannelImporter by lazy {
        com.lightningstudio.watchrss.phone.data.importer.RssChannelImporter(publicImport = { url ->
            publicRssClient.rssInventory(accountRepository.session.value ?: error("请先登录后添加或刷新 RSS 频道"),
                url, com.lightningstudio.watchrss.phone.cloud.CloudRssInventoryMode.ALL)
        })
    }

    private val bookStore by lazy {com.lightningstudio.watchrss.phone.data.book.ImportedBookStore(database,
        java.io.File(appContext.filesDir,"imported_books"),articleContentStore,deviceIdentity.deviceId)}

    private val bleDomains by lazy {com.lightningstudio.watchrss.phone.data.ble.BleDomainStore(database,appContext.filesDir)}

    internal suspend fun refreshBackgroundRss(emptyOnly: Boolean, consent: () -> Boolean): Boolean {
        val auth = accountRepository.cloudAuthentication()
        val session = auth.session ?: return false
        val service = cloudSyncService
        val scope = service.activeSyncV3Scope() ?: return false
        return com.lightningstudio.watchrss.phone.cloud.BackgroundRssRefresh(
            database, repository, scope, service::rssInventoryMode,
            allowed = {
                consent() && appAccessCoordinator.isAuthorized && accountRepository.hasUsableSession &&
                    accountRepository.cloudAuthentication().generation == auth.generation &&
                    service.allowBackgroundRss(scope)
            },
            fetch = { url, mode -> publicRssClient.rssInventory(session, url, mode) }
        ).run(emptyOnly)
    }

    val repository: PhoneCompanionRepository by lazy {
        PhoneCompanionRepository(
            savedItemDao = database.phoneSavedItemDao(),
            articleDao = database.phoneArticleDao(),
            rssSourceDao = database.phoneRssSourceDao(),
            deviceId = deviceIdentity.deviceId,
            syncChangeLogDao = database.syncChangeLogDao(),
            syncPeerStateDao = database.syncPeerStateDao(),
            webArticleImporter = webArticleImporter::importUrl,
            rssSourceImporter = rssChannelImporter::importUrl,
            articleContentStore = articleContentStore,
            appMetaDao = database.appMetaDao(),
            cloudBackendBaseUrl = accountEnvironment.backendBaseUrl,
            books = bookStore,
            bleDomains = bleDomains,
            articleProvenance = com.lightningstudio.watchrss.phone.data.repo.ArticleProvenanceStore(database)
        ).also { repo ->
            appScope.launch(Dispatchers.IO) {
                runCatching { repo.pruneRssArticlesToByteLimit() }
            }
        }
    }

    val noteRepository: NoteRepository by lazy {
        NoteRepository(
            database.noteDao(),
            deviceIdentity.deviceId,
            editorPreferenceOwner = installationIdentity.installId
        )
    }

    val backupService: WatchRssBackupService by lazy {
        WatchRssBackupService(
            context = appContext,
            database = database,
            repository = repository,
            readerPresetRepository = readerPresetRepository,
            deviceId = deviceIdentity.deviceId
        )
    }

    /** Lead uses this factory with a ViewModelStoreOwner; the factory never starts the camera. */
    fun createWatchPairingViewModel(): com.lightningstudio.watchrss.phone.pairing.WatchPairingViewModel =
        com.lightningstudio.watchrss.phone.pairing.WatchPairingViewModel(
            com.lightningstudio.watchrss.phone.pairing.PhoneWatchPairingPorts(accountRepository, cloudSyncService, accountEnvironment,
                { appAccessCoordinator.deviceAccessToken }, { token, owner -> appAccessCoordinator.refreshRejectedDeviceSession(token, owner) },
                { bluetoothSyncManager.requestWatchPairingQr() }))

    val cloudSyncService: PhoneCloudSyncService by lazy {
        val storageSuffix = accountEnvironment.storageSuffix
        PhoneCloudSyncService(
            context = appContext,
            syncV2Database = { database },
            accountRepository = accountRepository,
            backupService = backupService,
            repository = repository,
            noteRepository = noteRepository,
            // Approval endpoints bind this ID to the possession-verified app license.
            deviceId = licenseDeviceIdentity.deviceId,
            legacyDeviceId = deviceIdentity.deviceId,
            cloudEntryEnabled = { clientConfig.cloudSyncEntryAllowed(alreadyEnabled = false) },
            cloudResetAllowed = { clientConfig.cloudStorageResetAllowed() },
            syncV3MigrationEnabled = {
                clientConfig.refreshIfStale()
                clientConfig.syncV3MigrationEnabled()
            },
            client = PhoneCloudClient(
                accountEnvironment,
                deviceAccessToken = { appAccessCoordinator.deviceAccessToken },
                refreshDeviceSession = { token, owner -> appAccessCoordinator.refreshRejectedDeviceSession(token, owner) },
                deviceSessionRequest = { appAccessCoordinator }
            ),
            keyManager = com.lightningstudio.watchrss.phone.cloud.CloudKeyManager(
                appContext,
                storageSuffix = storageSuffix
            ),
            settings = com.lightningstudio.watchrss.phone.cloud.PhoneCloudStateStore(
                appContext,
                prefsName = "watchrss_cloud_state$storageSuffix"
            ),
            cache = com.lightningstudio.watchrss.phone.cloud.CloudLocalCache(
                appContext,
                directoryName = "cloud-cache$storageSuffix"
            ),
            uploader = com.lightningstudio.watchrss.phone.cloud.SupabaseTusUploader(
                appContext,
                prefsName = "watchrss_tus_uploads$storageSuffix"
            ),
            rssInventoryPreferences =
                com.lightningstudio.watchrss.phone.cloud.CloudRssInventoryPreferences(
                    appContext,
                    prefsName = "watchrss_cloud_rss_inventory$storageSuffix"
                )
        ).also { service ->
            service.onSyncV3CatalogSynced = {
                runCatching { com.lightningstudio.watchrss.phone.cloud.PhoneRssRefreshWorker.fillEmpty(appContext, service.settings.networkPolicy) }
                offlineDownloadManager.refreshOfflineStates()
                offlineDownloadManager.scheduleBackgroundFullLibraryPrefetch()
            }
        }
    }

    @OptIn(FlowPreview::class)
    val offlineDownloadManager: com.lightningstudio.watchrss.phone.offline.OfflineDownloadManager by lazy {
        val detector = com.lightningstudio.watchrss.phone.offline.OfflineCompletenessDetector(
            database = database,
            booksDirectory = java.io.File(appContext.filesDir, "imported_books"),
            articleContentStore = articleContentStore,
            activeScope = cloudSyncService::activeSyncV3Scope
        )
        com.lightningstudio.watchrss.phone.offline.OfflineDownloadManager(
            priorityGate = cloudSyncService.priorityGate,
            detector = detector::scan,
            downloadBook = cloudSyncService::downloadSyncV3BookOffline,
            downloadArticle = cloudSyncService::downloadSyncV3ArticleOffline,
            canRunBackgroundPrefetch = cloudSyncService::allowBackgroundOfflinePrefetch,
            scope = appScope
        ).also { manager ->
            manager.bindUploadStates(cloudSyncService.uploadStates, appScope)
            appScope.launch(Dispatchers.IO) {
                kotlinx.coroutines.flow.merge(
                    repository.observeRssSources()
                        .map { list -> list.map { it.url to it.deleted } }
                        .distinctUntilChanged()
                        .map { Unit },
                    repository.observeIndependentArticles()
                        .map { list -> list.map { Triple(it.articleId, it.contentHash, it.contentText.isNotBlank() && !it.deleted) } }
                        .distinctUntilChanged()
                        .map { Unit },
                    repository.observeImportedContentArticles()
                        .map { list -> list.map { Triple(it.articleId, it.contentHash, it.contentText.isNotBlank() && !it.deleted) } }
                        .distinctUntilChanged()
                        .map { Unit },
                    accountRepository.session
                        .map { it?.userId }
                        .distinctUntilChanged()
                        .map { Unit }
                )
                    .debounce(300L)
                    .collect {
                        manager.refreshOfflineStates()
                    }
            }
            manager.refreshOfflineStates()
        }
    }

    internal val cloudHeadPoller = PhoneCloudHeadPoller(android.os.SystemClock::elapsedRealtime)
    internal val cloudHeadConfig by lazy { clientConfig.changes.map { cloudHeadPollingEnabled() } }

    internal fun cloudHeadPollingEnabled(): Boolean = clientConfig.decide(
        clientConfig.currentSnapshot(),
        com.lightningstudio.watchrss.phone.features.FeatureRegistry.syncHeadPoll,
        eligible = true
    ).enabled

    private fun fastCloudChangesEnabled(): Boolean =
        cloudHeadPollingEnabled() && cloudHeadPoller.available.value

    private val cloudChangeScheduler: PhoneCloudChangeScheduler by lazy {
        PhoneCloudChangeScheduler(
            database = database,
            cloudSyncService = cloudSyncService,
            scope = appScope,
            fastMode = cloudHeadConfig.combine(cloudHeadPoller.available) { enabled, available -> enabled && available },
            fastEnabled = ::fastCloudChangesEnabled
        )
    }

    fun setCloudSyncPaused(paused: Boolean, expectedUserId: String) {
        cloudSyncService.setSyncPaused(paused, expectedUserId = expectedUserId)
        if (paused) {
            offlineDownloadManager.cancelBackgroundPrefetch()
        } else if (accountRepository.hasUsableSession) {
            appScope.launch { runCatching { cloudSyncService.syncNow(expectedUserId = expectedUserId) } }
        }
    }

    private val localChangeCloudSyncTrigger: com.lightningstudio.watchrss.phone.cloud.LocalChangeCloudSyncTrigger by lazy {
        com.lightningstudio.watchrss.phone.cloud.LocalChangeCloudSyncTrigger(
            scope = appScope,
            canSync = { accountRepository.hasUsableSession },
            currentSequence = { cloudChangeScheduler.currentChangeSequence() },
            syncNow = { cloudSyncService.syncAfterLocalChange().completed },
            acknowledgeSequence = cloudChangeScheduler::acknowledgeSyncedSequence
        )
    }

    internal fun requestCloudSyncAfterLocalChange() {
        localChangeCloudSyncTrigger.request()
    }

    internal suspend fun syncAfterNoteSave() {
        if (fastCloudChangesEnabled() && cloudChangeScheduler.isRunning) return
        val sequence = try {
            cloudChangeScheduler.currentChangeSequence()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        val result = cloudSyncService.syncAfterLocalChange()
        if (result.completed && sequence != null) {
            cloudChangeScheduler.acknowledgeSyncedSequence(sequence)
        }
    }

    fun startCloudChangeScheduler() {
        cloudChangeScheduler.start()
    }

    fun stopCloudChangeScheduler() {
        cloudChangeScheduler.stop()
    }

    private var bluetoothCloudResumeJob:kotlinx.coroutines.Job?=null
    val bluetoothSyncManager: PhoneBluetoothSyncManager by lazy {
        PhoneBluetoothSyncManager(
            context = appContext,
            repository = repository,
            noteRepository = noteRepository,
            readerPresetRepository = readerPresetRepository,
            llmTokenUsageRepository = llmTokenUsageRepository,
            deviceId = deviceIdentity.deviceId,
            debugLog = bluetoothDebugLog,
            buildAccountSyncRequest = { watchDeviceId, watchInstallId, watchDisplayName ->
                appAccessCoordinator.buildWatchAccountSyncRequest(
                    watchDeviceId,
                    watchInstallId,
                    watchDisplayName
                )
            },
            canSyncAccount = { accountRepository.hasUsableSession },
            currentPhoneUserId = { accountRepository.session.value?.userId },
            b2Database = { database },
            sessionInitScope = appScope,
            b2AccountScope = { accountRepository.session.value?.userId?.let { com.lightningstudio.watchrss.phone.connection.bluetooth.b2.B2Digests.account(accountEnvironment.backendBaseUrl, it) }.orEmpty() },
            onSyncActiveChanged = {active->
                cloudChangeScheduler.setBluetoothSyncActive(active);cloudSyncService.setBluetoothSyncActive(active)
                if(active){bluetoothCloudResumeJob?.cancel();bluetoothCloudResumeJob=null}
                else if(cloudSyncService.hasDeferredBluetoothSync && bluetoothCloudResumeJob?.isActive!=true)bluetoothCloudResumeJob=appScope.launch {
                    kotlinx.coroutines.delay(250)
                    // An actual-change callback can consume the pending job first. Do not queue it twice.
                    if(cloudSyncService.hasDeferredBluetoothSync) {
                        bluetoothDebugLog.appendEvent("sync.cloud.resumed",BluetoothDebugLog.newSessionId("bleCloudResume"))
                        runCatching{cloudSyncService.syncNow()}
                    }
                }
            },
            domainScope = {bleDomains.scope(accountEnvironment.backendBaseUrl,accountRepository.session.value?.userId)},
            accountDomainWitness = {accountRepository.bluetoothAccountWitness(it)},
            prepareAccountDomain = {peer,root->accountRepository.prepareBluetoothAccount(peer,root)},
            acknowledgeAccountDomain = {peer,root->accountRepository.acknowledgeBluetoothAccount(peer,root)},
            onLibrarySyncCompleted = {
                cloudChangeScheduler.acknowledgeBluetoothChanges()
                val trace = BluetoothDebugLog.newSessionId("bleCloud")
                bluetoothDebugLog.appendEvent("sync.cloud.enqueued", trace)
                appScope.launch {
                    bluetoothDebugLog.appendEvent("sync.cloud.started", trace,
                        mapOf("hasUsableSession" to accountRepository.hasUsableSession))
                    if (accountRepository.hasUsableSession)runCatching { cloudSyncService.syncNow() }
                        .onSuccess { bluetoothDebugLog.appendEvent("sync.cloud.complete", trace) }
                        .onFailure { bluetoothDebugLog.appendEvent("sync.cloud.failed", trace,
                            mapOf("errorClass" to it.javaClass.simpleName)) }
                    oppoReviewCoordinator.onSyncSucceeded()
                }
            }
        ).also { manager ->
            manager.b2RolloutConfig = { clientConfig }
            manager.btSyncTelemetry = { btSyncTelemetry }
            manager.b2AccountFence = { accountRepository.b2AccountFence }
            manager.onDeferredBluetoothBody = cloudSyncService::deferBluetoothBodyRetry
            if (BuildConfig.SYNC_V2) {
                manager.bookRollbackWindow = cloudSyncService::syncV2BookRollbackWindow
                manager.binaryWindowKey = cloudSyncService::syncV2BinaryWindowKey
                manager.captureBinaryWindow = cloudSyncService::captureSyncV2BluetoothWindow
            }
            if(BuildConfig.SYNC_V2 || BuildConfig.SYNC_OBJECTS_V2_LOCAL_PROJECTION)manager.recordLegacyProjection={peer,version,cursor,payload ->
                if(BuildConfig.SYNC_V2)cloudSyncService.captureSyncV2Legacy(peer,version,cursor,payload)
                else localSyncV2Projection.captureLegacyMetadata(peer,version,cursor,payload)
            }
        }
    }
}

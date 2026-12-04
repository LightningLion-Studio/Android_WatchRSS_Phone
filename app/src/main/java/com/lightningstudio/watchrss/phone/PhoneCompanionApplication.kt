package com.lightningstudio.watchrss.phone

import android.app.Application
import android.app.Activity
import android.app.AlarmManager
import android.app.AlertDialog
import android.app.PendingIntent
import android.app.NotificationChannel
import android.app.NotificationManager
import android.Manifest
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.decode.ImageDecoderDecoder
import coil.decode.VideoFrameDecoder
import com.lightningstudio.watchrss.phone.cloud.PhoneCloudSyncWorker
import com.lightningstudio.watchrss.phone.cloud.RecoveryWordClipboard
import com.lightningstudio.watchrss.phone.connection.ble.WatchBleBandwidthServer
import com.lightningstudio.watchrss.phone.connection.bili.WatchBiliLoginSession
import com.lightningstudio.watchrss.phone.connection.bili.WatchRssAccountRequired
import com.lightningstudio.watchrss.phone.connection.ip.WatchIpSyncService
import com.lightningstudio.watchrss.phone.data.local.PhoneDeviceIdentity
import com.lightningstudio.watchrss.phone.privacy.PhonePrivacyConsentStore
import com.lightningstudio.watchrss.phone.privacy.shouldEnforceAppAccess
import com.lightningstudio.watchrss.phone.tips.TipEvents
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

class PhoneCompanionApplication : Application(), ImageLoaderFactory {
    val supportOverlay = com.lightningstudio.watchrss.phone.support.SupportOverlay()
    val supportViewModel by lazy { com.lightningstudio.watchrss.phone.support.SupportViewModel(this) }
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var lastForegroundSyncAt = 0L
    private var startedActivities = 0
    private val hasStartedActivity = MutableStateFlow(false)
    @Volatile private var resumedActivity: Activity? = null
    private var resumedAtMillis = 0L
    private var watchRssLoginDialog: AlertDialog? = null
    private val recoveryClipboard = lazy {
        RecoveryWordClipboard(getSystemService(ClipboardManager::class.java))
    }
    internal val recoveryWordClipboard by recoveryClipboard
    private val accountInitialization = CompletableDeferred<Unit>()
    private val consentServicesStarted = AtomicBoolean(false)
    private val ipSyncService: WatchIpSyncService by lazy {
        WatchIpSyncService(this, PhoneDeviceIdentity(this).deviceId)
    }

    val container: PhoneCompanionContainer by lazy {
        PhoneCompanionContainer(this)
    }

    private val cloudApprovalPrompts by lazy {
        com.lightningstudio.watchrss.phone.cloud.CloudApprovalPrompts(
            service={container.cloudSyncService},
            owner={container.accountRepository.session.value?.let { "${it.userId}:${it.accessToken}" }},
            allowed={container.appAccessCoordinator.isAuthorized && PhonePrivacyConsentStore(this).hasRequiredConsent()}
        )
    }

    override fun newImageLoader(): ImageLoader = ImageLoader.Builder(this)
        .components {
            add(ImageDecoderDecoder.Factory())
            add(VideoFrameDecoder.Factory())
        }
        .build()

    override fun onCreate() {
        super.onCreate()
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) {
                if (recoveryClipboard.isInitialized()) {
                    recoveryWordClipboard.observeWindow(activity.window.decorView)
                }
                runCatching { startService(android.content.Intent(this@PhoneCompanionApplication,com.lightningstudio.watchrss.phone.diagnostics.SyncDiagnosticService::class.java)) }
                resumedActivity = activity
                resumedAtMillis = SystemClock.elapsedRealtime()
                val privacyConsent = PhonePrivacyConsentStore(this@PhoneCompanionApplication)
                val hasRequiredConsent = privacyConsent.hasRequiredConsent()
                if (!hasRequiredConsent) {
                    PhoneCloudSyncWorker.cancel(this@PhoneCompanionApplication)
                    stopWatchBaseStation()
                    if (activity !is MainActivity && activity !is PhoneOobeActivity &&
                        activity !is LegalDocumentActivity && activity !is ContactDeveloperActivity
                    ) {
                        activity.startActivity(
                            Intent(activity, MainActivity::class.java)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                        )
                        activity.finish()
                    }
                    return
                }
                supportOverlay.onResumed(activity)
                cloudApprovalPrompts.resume(activity)
                startConsentDependentServices()
                container.oppoReviewCoordinator.onAppEntry()
                if (!shouldEnforceAppAccess(
                        hasRequiredConsent = hasRequiredConsent,
                        isOobeComplete = privacyConsent.isOobeComplete()
                    )
                ) {
                    PhoneCloudSyncWorker.cancel(this@PhoneCompanionApplication)
                    stopWatchBaseStation()
                    if (activity !is MainActivity && activity !is PhoneOobeActivity &&
                        activity !is LegalDocumentActivity && activity !is AccountActivity &&
                        activity !is ContactDeveloperActivity
                    ) {
                        activity.startActivity(
                            Intent(activity, MainActivity::class.java)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                        )
                        activity.finish()
                    }
                    return
                }
                if (hasLocalWatchSBinding()) startWatchBaseStationIfPermitted()
                appScope.launch {
                    container.appAccessCoordinator.reconcile()
                    if (container.appAccessCoordinator.isAuthorized) {
                        startWatchBaseStationIfPermitted()
                        if (container.accountRepository.hasUsableSession) {
                            PhoneCloudSyncWorker.schedule(this@PhoneCompanionApplication)
                            container.startCloudChangeScheduler()
                        } else {
                            PhoneCloudSyncWorker.cancel(this@PhoneCompanionApplication)
                            container.stopCloudChangeScheduler()
                        }
                    } else {
                        PhoneCloudSyncWorker.cancel(this@PhoneCompanionApplication)
                        container.stopCloudChangeScheduler()
                        runCatching { ipSyncService.close() }
                        if (!hasLocalWatchSBinding()) stopWatchBaseStation()
                        if (activity !is MainActivity && activity !is AccountActivity &&
                            activity !is DataManagementActivity && activity !is ContactDeveloperActivity &&
                            activity !is SupportActivity &&
                            activity !is com.lightningstudio.watchrss.phone.rollout.FeatureDebugActivity &&
                            !(activity is BiliWatchLoginActivity && hasLocalWatchSBinding() &&
                                container.accountRepository.hasUsableSession)
                        ) {
                            activity.startActivity(
                                Intent(activity, MainActivity::class.java)
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                            )
                            activity.finish()
                        }
                    }
                }
                if (container.cloudHeadPoller.available.value && container.cloudHeadPollingEnabled() &&
                    container.cloudSyncService.hasCloudHeadRuntime()
                ) return
                val now = SystemClock.elapsedRealtime()
                if (now - lastForegroundSyncAt < FOREGROUND_SYNC_THROTTLE_MS) return
                lastForegroundSyncAt = now
                appScope.launch {
                    if (container.accountRepository.hasUsableSession) {
                        runCatching { container.cloudSyncService.syncNow() }
                    }
                }
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) {
                if (startedActivities++ == 0) {
                    hasStartedActivity.value = true
                    refreshClientConfig()
                }
            }
            override fun onActivityPaused(activity: Activity) {
                if (resumedActivity === activity) cloudApprovalPrompts.pause()
                supportOverlay.onPaused(activity)
                if (resumedAtMillis > 0) {
                    val elapsed = SystemClock.elapsedRealtime() - resumedAtMillis
                    if (elapsed > 0) container.oppoReviewCoordinator.recordForeground(elapsed)
                    resumedAtMillis = 0L
                }
                if (resumedActivity === activity) resumedActivity = null
            }
            override fun onActivityStopped(activity: Activity) {
                startedActivities--
                if (startedActivities == 0) hasStartedActivity.value = false
            }
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
        refreshClientConfig()
        appScope.launch { runCatching { container.appStorageManager.cleanTransferTemporaryFiles() } }
        appScope.launch { container.btSyncTelemetry.onAppEntry() }
        appScope.launch {
            container.accountRepository.initialize()
            accountInitialization.complete(Unit)
            if (PhonePrivacyConsentStore(this@PhoneCompanionApplication).hasRequiredConsent()) {
                startConsentDependentServices()
            }
        }
    }

    fun onPrivacyConsentGranted() {
        refreshClientConfig()
        startConsentDependentServices()
    }

    private fun refreshClientConfig() {
        appScope.launch {
            if (PhonePrivacyConsentStore(this@PhoneCompanionApplication).hasRequiredConsent()) {
                container.clientConfig.refreshIfStale()
            }
        }
    }

    private fun startConsentDependentServices() {
        if (!PhonePrivacyConsentStore(this).hasRequiredConsent()) return
        if (!consentServicesStarted.compareAndSet(false, true)) return
        container.oppoPushCoordinator.init()
        startForegroundCloudPolling()
        appScope.launch {
            container.watchSBooks.bindings.ui.collect { binding ->
                if (binding.watch != null) {
                    startWatchBaseStationIfPermitted()
                } else if (!container.appAccessCoordinator.isAuthorized) {
                    stopWatchBaseStation()
                }
            }
        }
        appScope.launch {
            accountInitialization.await()
            val access = container.appAccessCoordinator
            val account = container.accountRepository
            combine(hasStartedActivity, access.state, account.session, account.reauthenticationOwner) { started, _, session, _ ->
                session?.userId?.takeIf { started && access.isAuthorized && account.hasUsableSession }
            }.distinctUntilChanged().collectLatest { owner ->
                if (owner == null || !PhonePrivacyConsentStore(this@PhoneCompanionApplication).hasRequiredConsent()) {
                    return@collectLatest
                }
                try {
                    container.cloudSyncService.refreshCloudEntryEligibility(owner)
                } catch (_: Exception) {
                    currentCoroutineContext().ensureActive()
                }
            }
        }
        val lifecycle = ProcessLifecycleOwner.get().lifecycle
        ProcessLifecycleOwner.get().lifecycleScope.launch {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                container.clientConfig.refreshWhileForeground(hasStartedActivity)
            }
        }
        appScope.launch {
            accountInitialization.await()
            container.oppoPushCoordinator.ensurePushState()
            container.appAccessCoordinator.initialize()
            container.usageTelemetry.recordAppLaunch()
            container.tipManager.recordEvent(TipEvents.APP_LAUNCH)
            container.repository.recordFirstUseIfAbsent(container.firstInstalledAtMillis)
            if (container.accountRepository.hasUsableSession &&
                container.appAccessCoordinator.isAuthorized
            ) {
                runCatching { container.cloudSyncService.syncNow() }
            }
        }
    }

    private fun startForegroundCloudPolling() {
        val processLifecycle = ProcessLifecycleOwner.get()
        processLifecycle.lifecycleScope.launch {
            accountInitialization.await()
            val access = container.appAccessCoordinator
            val account = container.accountRepository
            val consent = PhonePrivacyConsentStore(this@PhoneCompanionApplication)
            fun allowed() = hasStartedActivity.value && consent.hasRequiredConsent() && access.isAuthorized &&
                account.hasUsableSession && container.cloudHeadPollingEnabled()
            // ProcessLifecycleOwner delays ON_STOP across activity transitions.
            val enabled = combine(hasStartedActivity, container.cloudHeadConfig, access.state, account.session) { _, _, _, _ ->
                allowed()
            }
            container.clientConfig.awaitSessionConfig(waitForRefresh = false)
            container.cloudHeadPoller.run(processLifecycle.lifecycle, enabled) {
                if (!allowed()) return@run false
                container.cloudSyncService.pollCloudHead(container.cloudHeadPoller, ::allowed)
            }
        }
    }

    internal fun hasLocalWatchSBinding(): Boolean {
        val consent = PhonePrivacyConsentStore(this)
        return shouldEnforceAppAccess(consent.hasRequiredConsent(), consent.isOobeComplete()) &&
            container.watchSBooks.bindings.ui.value.watch != null
    }

    @Synchronized
    fun startWatchBaseStationIfPermitted(): Boolean {
        val consent = PhonePrivacyConsentStore(this)
        if (!shouldEnforceAppAccess(consent.hasRequiredConsent(), consent.isOobeComplete())) return false
        val authorized = container.appAccessCoordinator.isAuthorized
        if (!authorized && !hasLocalWatchSBinding()) return false
        val permissions = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            listOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE)
        } else {
            emptyList()
        }
        if (permissions.any {
                ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
            }
        ) return false
        val baseStation = WatchBleBandwidthServer.processInstance(this)
        if (authorized) {
            runCatching { ipSyncService.start() }.onFailure { error ->
                Log.e(TAG, "Failed to start watch IP sync", error)
            }
        }
        baseStation.setEndpointDescriptorProvider {
            if (container.appAccessCoordinator.isAuthorized) {
                ipSyncService.endpointProvider.issueDescriptor().toBleJson().toString()
                    .toByteArray(Charsets.UTF_8)
            } else null
        }
        return runCatching {
            baseStation.start()
            true
        }.onFailure { error ->
            Log.e(TAG, "Failed to start watch base station", error)
        }.getOrDefault(false)
    }

    fun currentIpEndpointDescriptorForSync(expectedWatchDeviceId: String? = null): JSONObject? =
        ipSyncService.currentEndpointDescriptorJson(expectedWatchDeviceId)

    @Synchronized
    private fun stopWatchBaseStation() {
        runCatching { ipSyncService.close() }
        runCatching { WatchBleBandwidthServer.processInstance(this).close() }
    }

    internal fun promptWatchRssLogin() {
        // A notification permission denial must not change the RPC error code.
        runCatching {
            val activity = currentActivity()
            if (activity != null) {
                if (watchRssLoginDialog?.isShowing == true) return
                watchRssLoginDialog = AlertDialog.Builder(activity)
                    .setMessage("请先登录腕上 RSS")
                    .setPositiveButton("去登录") { _, _ ->
                        activity.startActivity(AccountActivity.createIntent(activity, finishAfterLogin = true))
                    }
                    .setNegativeButton("取消", null)
                    .create().apply {
                        setOnDismissListener { if (watchRssLoginDialog === this) watchRssLoginDialog = null }
                        show()
                    }
            } else {
                postWatchBiliNotification(
                    AccountActivity.createIntent(this, finishAfterLogin = true),
                    title = "请先登录腕上 RSS 再登录 B 站",
                    message = "点按此通知，打开腕上 RSS 登录页"
                )
            }
        }.onFailure { Log.w(TAG, "Unable to show WatchRSS login prompt", it) }
    }

    internal fun requestWatchBiliLogin(isConnectionCurrent: () -> Boolean): String {
        check(isConnectionCurrent()) { "手表已断开，请重新连接" }
        if (!container.accountRepository.hasUsableSession) {
            WatchBiliLoginSession.clear()
            promptWatchRssLogin()
            throw WatchRssAccountRequired()
        }
        check(container.appAccessCoordinator.isAuthorized || hasLocalWatchSBinding()) {
            "手机登录服务不可用，请在手机打开腕上RSS"
        }
        val activity = currentActivity()
        val token = WatchBiliLoginSession.begin()
        try {
            check(isConnectionCurrent()) { "手表已断开，请重新连接" }
            if (activity != null) {
                activity.startActivity(BiliWatchLoginActivity.createIntent(activity, token))
                return "opened"
            }
            postWatchBiliNotification(
                BiliWatchLoginActivity.createIntent(this, token),
                title = "Watch S 请求登录 B 站",
                message = "点按此通知，打开手机登录页"
            )
            return "notification"
        } catch (error: Exception) {
            WatchBiliLoginSession.fail("无法打开手机登录页，请重试", token)
            throw error
        }
    }

    private fun currentActivity() = resumedActivity?.takeUnless { it.isFinishing || it.isDestroyed }

    private fun postWatchBiliNotification(activityIntent: Intent, title: String, message: String) {
        check(NotificationManagerCompat.from(this).areNotificationsEnabled()) {
            "请打开手机版腕上RSS，或允许其发送通知"
        }
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(
            BILI_LOGIN_CHANNEL, "手表 B 站登录", NotificationManager.IMPORTANCE_HIGH
        ))
        check(manager.getNotificationChannel(BILI_LOGIN_CHANNEL).importance != NotificationManager.IMPORTANCE_NONE) {
            "请打开手机版腕上RSS，或允许手表 B 站登录通知"
        }
        val intent = PendingIntent.getActivity(
            this, BILI_LOGIN_NOTIFICATION, activityIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        manager.notify(
            BILI_LOGIN_NOTIFICATION,
            NotificationCompat.Builder(this, BILI_LOGIN_CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentTitle(title)
                .setContentText(message)
                .setContentIntent(intent)
                .setAutoCancel(true)
                .setTimeoutAfter(300_000L)
                .build()
        )
    }

    fun restartAfterRemoteEnvironmentChange() {
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
            ?.addFlags(
                android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                    android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK
            )
            ?: error("无法获取应用启动入口")
        val restartIntent = PendingIntent.getActivity(
            this,
            REMOTE_ENVIRONMENT_RESTART_REQUEST_CODE,
            launchIntent,
            PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        getSystemService(AlarmManager::class.java).set(
            AlarmManager.ELAPSED_REALTIME,
            SystemClock.elapsedRealtime() + REMOTE_ENVIRONMENT_RESTART_DELAY_MS,
            restartIntent
        )
        Process.killProcess(Process.myPid())
    }

    private companion object {
        private const val BILI_LOGIN_CHANNEL = "watch_bili_login"
        private const val BILI_LOGIN_NOTIFICATION = 4822
        private const val TAG = "WatchRSS_BaseStation"
        private const val FOREGROUND_SYNC_THROTTLE_MS = 5 * 60 * 1000L
        private const val REMOTE_ENVIRONMENT_RESTART_REQUEST_CODE = 4821
        private const val REMOTE_ENVIRONMENT_RESTART_DELAY_MS = 300L
    }
}

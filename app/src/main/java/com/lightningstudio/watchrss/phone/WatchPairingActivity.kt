package com.lightningstudio.watchrss.phone

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.camera.core.Camera
import androidx.camera.core.FocusMeteringAction
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraState
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lightningstudio.watchrss.phone.connection.bluetooth.WatchQrNotOpenedReason
import com.lightningstudio.watchrss.phone.connection.bluetooth.WatchQrRequest
import com.lightningstudio.watchrss.phone.pairing.PairingCameraPermission
import com.lightningstudio.watchrss.phone.pairing.PairingQrAnalyzer
import com.lightningstudio.watchrss.phone.pairing.UniversalQrScanRoute
import com.lightningstudio.watchrss.phone.pairing.UniversalQrScanRouter
import com.lightningstudio.watchrss.phone.pairing.WatchPairingDeepLink
import com.lightningstudio.watchrss.phone.pairing.WatchPairingState
import com.lightningstudio.watchrss.phone.pairing.WatchPairingViewModel
import com.lightningstudio.watchrss.phone.ui.theme.WatchRssPhoneTheme
import java.util.concurrent.Executors

private const val PAIRING_TAG = "WatchPairingActivity"

/** Scan the watch's pairing code: signs the watch in and hands it the cloud key in one go. */
class WatchPairingActivity : ComponentActivity() {
    private val viewModel: WatchPairingViewModel by viewModels {
        object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                (application as PhoneCompanionApplication).container.createWatchPairingViewModel() as T
        }
    }

    internal val pairingViewModel: WatchPairingViewModel get() = viewModel
    private var consumedDeepLinkUri: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        consumedDeepLinkUri = savedInstanceState?.getString(KEY_CONSUMED_DEEP_LINK)
        val initialDeepLinkUri = WatchPairingDeepLink.extractRawUri(intent)
        if (initialDeepLinkUri != null && initialDeepLinkUri != consumedDeepLinkUri) {
            consumedDeepLinkUri = initialDeepLinkUri
            viewModel.startDeepLinkPairing(initialDeepLinkUri)
        }
        val universalScannerMode = intent?.getStringExtra(EXTRA_ENTRY_MODE) == ENTRY_MODE_UNIVERSAL_SCANNER
        val deepLinkMode = initialDeepLinkUri != null
        setContent {
            WatchRssPhoneTheme {
                // This page also serves account-only binding. Cloud eligibility is checked during preparation.
                WatchPairingScreen(
                    viewModel = viewModel,
                    universalScannerMode = universalScannerMode,
                    deepLinkMode = deepLinkMode,
                    onClose = { viewModel.cancel(); finish() },
                    onOpenLogin = { startActivity(AccountActivity.createIntent(this, finishAfterLogin = true)) },
                    onOpenCloudSync = { startActivity(AccountActivity.createIntent(this, section = AccountSection.CLOUD_SYNC, returnWhenCloudReady = true)) }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val rawUri = WatchPairingDeepLink.extractRawUri(intent) ?: return
        consumedDeepLinkUri = rawUri
        viewModel.startDeepLinkPairing(rawUri)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        consumedDeepLinkUri?.let { outState.putString(KEY_CONSUMED_DEEP_LINK, it) }
        super.onSaveInstanceState(outState)
    }

    override fun onStop() {
        viewModel.onPageBackgrounded(isChangingConfigurations)
        super.onStop()
    }

    override fun onDestroy() {
        if (isFinishing) viewModel.cancel()
        super.onDestroy()
    }

    companion object {
        private const val EXTRA_ENTRY_MODE = "entry_mode"
        private const val ENTRY_MODE_WATCH_PAIRING = "watch_pairing"
        private const val ENTRY_MODE_UNIVERSAL_SCANNER = "universal_scanner"
        private const val KEY_CONSUMED_DEEP_LINK = "consumed_deep_link_uri"

        fun createIntent(context: Context): Intent = Intent(context, WatchPairingActivity::class.java)
            .putExtra(EXTRA_ENTRY_MODE, ENTRY_MODE_WATCH_PAIRING)

        fun createUniversalScannerIntent(context: Context): Intent = Intent(context, WatchPairingActivity::class.java)
            .putExtra(EXTRA_ENTRY_MODE, ENTRY_MODE_UNIVERSAL_SCANNER)

        fun createDeepLinkIntent(context: Context, rawUri: String): Intent =
            Intent(Intent.ACTION_VIEW, Uri.parse(rawUri), context, WatchPairingActivity::class.java)

        internal fun launch(context: Context) {
            launchIntent(context, createIntent(context), "无法打开扫码绑定页面，请重试")
        }

        internal fun launchUniversalScanner(context: Context) {
            launchIntent(context, createUniversalScannerIntent(context), "无法打开扫一扫页面，请重试")
        }

        private fun launchIntent(context: Context, intent: Intent, failureMessage: String) {
            try {
                context.startActivity(intent)
            } catch (error: ActivityNotFoundException) {
                reportLaunchFailure(context, error, failureMessage)
            } catch (error: SecurityException) {
                reportLaunchFailure(context, error, failureMessage)
            }
        }

        private fun reportLaunchFailure(context: Context, error: Exception, failureMessage: String) {
            Log.w(PAIRING_TAG, "Cannot launch pairing: ${error.javaClass.simpleName}")
            Toast.makeText(context, failureMessage, Toast.LENGTH_LONG).show()
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun WatchPairingScreen(
    viewModel: WatchPairingViewModel,
    universalScannerMode: Boolean,
    deepLinkMode: Boolean,
    onClose: () -> Unit,
    onOpenLogin: () -> Unit,
    onOpenCloudSync: () -> Unit
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val watchQr by viewModel.watchQrRequest.collectAsStateWithLifecycle()
    val confirmation by viewModel.confirmation.collectAsStateWithLifecycle()
    var unsupportedQrMessage by remember { mutableStateOf<String?>(null) }
    var resumeScanAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    val context = LocalContext.current
    val granted = { ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED }
    val activity = context as? ComponentActivity
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        viewModel.onCameraPermissionResult(ok, activity?.shouldShowRequestPermissionRationale(Manifest.permission.CAMERA) ?: true)
    }
    val bluetoothLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) viewModel.onBluetoothPermissionGranted()
        else Toast.makeText(context, "请在系统设置中允许「附近的设备」，或在手表上手动打开配对二维码", Toast.LENGTH_LONG).show()
    }
    val retryWatchQr: () -> Unit = {
        if (watchQr == WatchQrRequest.NotOpened(WatchQrNotOpenedReason.PERMISSION_MISSING) &&
            android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED)
                viewModel.onBluetoothPermissionGranted()
            else bluetoothLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
        } else if (!viewModel.requestWatchQrAgain()) {
            Toast.makeText(context, "请在上次请求 10 秒后重试", Toast.LENGTH_SHORT).show()
        }
    }
    val requestCameraPermission = {
        try {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        } catch (error: ActivityNotFoundException) {
            viewModel.onScannerFailure("无法打开相机权限窗口，请重试")
        } catch (error: SecurityException) {
            viewModel.onScannerFailure("系统阻止了相机权限请求，请检查系统设置后重试")
        }
    }
    val permission = (state as? WatchPairingState.Scanning)?.permission
    LaunchedEffect(permission) {
        if (permission == PairingCameraPermission.REQUEST_REQUIRED) requestCameraPermission()
    }
    LaunchedEffect(state) {
        if (state !is WatchPairingState.Scanning) {
            unsupportedQrMessage = null
            resumeScanAction = null
        }
    }
    // Returning from system settings re-checks the permission instead of asking again.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        val permission = (state as? WatchPairingState.Scanning)?.permission
        if ((permission == PairingCameraPermission.BLOCKED || permission == PairingCameraPermission.DENIED) && granted())
            viewModel.onCameraPermissionResult(true)
        // Back from recovering the cloud key: carry on to the camera instead of making the user start over.
        if (state is WatchPairingState.NeedsKey) viewModel.retry()
        // Back from signing in: resume the pending DeepLink pairing automatically.
        if (state is WatchPairingState.NeedsLogin) viewModel.resumePendingDeepLinkIfLoggedIn()
    }
    BackHandler(onBack = onClose)
    // Direct pairing asks the watch to show its code in the background while entering the camera immediately;
    // universal scanner also enters the camera immediately without blocking on cloud-sync detection.
    // DeepLink mode skips camera permission and watch-QR broadcast until the user explicitly retries with camera.
    LaunchedEffect(Unit) {
        if (!deepLinkMode && !universalScannerMode) {
            viewModel.onPageEntered()
        }
        if (!deepLinkMode && state is WatchPairingState.Idle) {
            viewModel.startUniversalScan(granted())
        }
    }

    val topBarTitle = if (universalScannerMode && (
            state is WatchPairingState.Idle ||
            state is WatchPairingState.PreparingCloud ||
            state is WatchPairingState.NeedsKey ||
            state is WatchPairingState.Scanning
        )
    ) "扫一扫" else "扫码绑定手表"

    Scaffold(topBar = {
        TopAppBar(title = { Text(topBarTitle) }, navigationIcon = {
            IconButton(onClick = onClose) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回") }
        })
    }) { padding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            when (val current = state) {
                WatchPairingState.Idle -> {
                    if (universalScannerMode) {
                        Lead("扫描二维码")
                        Muted("当前支持扫描手表配对码")
                    } else {
                        Lead("扫描手表上的二维码")
                        WatchQrStatus(watchQr, onAgain = retryWatchQr)
                        Muted("绑定后，手表会登录当前账号。两台设备会显示同一组 8 位数字供你核对。")
                    }
                    Button(
                        onClick = { viewModel.startUniversalScan(granted()) },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("开始扫码") }
                }
                is WatchPairingState.NeedsLogin -> {
                    Lead("请先登录账号")
                    Muted("登录腕上RSS账号后，会自动继续绑定手表。")
                    Button(onClick = onOpenLogin, modifier = Modifier.fillMaxWidth()) { Text("前往登录") }
                    OutlinedButton(onClick = onClose, modifier = Modifier.fillMaxWidth()) { Text("关闭") }
                }
                WatchPairingState.PreparingCloud -> Progress("正在检查这台手机的云同步…")
                is WatchPairingState.NeedsKey -> {
                    Lead(if (current.existingCloud) "这台手机还没有云密钥" else "先开通云同步")
                    Muted(if (current.existingCloud) "用 24 个恢复词恢复，或请已登录的设备批准这台手机。完成后会自动继续扫码。"
                        else "开通时请妥善保存 24 个恢复词。完成后会自动继续扫码，手表绑定后即可云同步。")
                    Button(onClick = onOpenCloudSync, modifier = Modifier.fillMaxWidth()) { Text("前往云同步") }
                }
                is WatchPairingState.Scanning -> when (current.permission) {
                    PairingCameraPermission.GRANTED -> {
                        PairingCamera(
                            viewModel = viewModel,
                            onUnsupportedQr = { route, resumeScan ->
                                unsupportedQrMessage = route.message
                                resumeScanAction = resumeScan
                            }
                        )
                        if (universalScannerMode) {
                            Muted("当前支持扫描手表配对码")
                            Muted("双指缩放取景，点按画面对焦。")
                        } else {
                            WatchQrStatus(watchQr, onAgain = retryWatchQr)
                            Muted("双指缩放取景，点按画面对焦。二维码只在当前配对页面有效，请勿分享。")
                        }
                    }
                    PairingCameraPermission.DENIED -> {
                        Lead("需要相机权限才能扫码")
                        Button(onClick = requestCameraPermission, modifier = Modifier.fillMaxWidth()) { Text("允许使用相机") }
                    }
                    PairingCameraPermission.BLOCKED -> {
                        Lead("相机权限已关闭")
                        Muted("请在系统设置里允许腕上RSS使用相机，返回后即可扫码。")
                        Button(onClick = {
                            context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)))
                        }, modifier = Modifier.fillMaxWidth()) { Text("打开系统设置") }
                    }
                    else -> Progress("正在请求相机权限…")
                }
                WatchPairingState.Connecting -> Progress("正在连接手表…")
                is WatchPairingState.Confirming -> PairingConsent(current.sas, confirmation.phoneConfirmed, confirmation.watchConfirmed, viewModel::confirmSas)
                is WatchPairingState.WaitingForPrepareAfterPhone -> PairingConsent(current.sas, true, confirmation.watchConfirmed, viewModel::confirmSas)
                is WatchPairingState.WaitingWatchConfirmAfterPhone -> PairingConsent(current.sas, true, confirmation.watchConfirmed, viewModel::confirmSas)
                is WatchPairingState.AccountConflict -> {
                    Lead("手表登录着另一个账号")
                    AlertDialog(
                        onDismissRequest = { viewModel.cancel() },
                        title = { Text("退出原账号并绑定？") },
                        text = { Text(if (current.canReplace) current.message else current.message + "\n当前手表暂不支持自动退出，请更新手表后重新扫码。") },
                        confirmButton = { if (current.canReplace) TextButton(onClick = viewModel::replaceAccountAndContinue) { Text("退出并绑定") } },
                        dismissButton = { TextButton(onClick = { viewModel.cancel() }) { Text("取消") } }
                    )
                }
                is WatchPairingState.Configuring -> {
                    Progress(current.step)
                    Muted("请保持手机和手表的配对页面打开。")
                }
                is WatchPairingState.Done -> {
                    Lead(when {
                        current.cloudReady -> "手表已绑定，云同步已可用"
                        current.bound && current.cloudError == null -> "手表已绑定"
                        current.bound -> "手表已绑定，云同步授权未完成"
                        else -> "绑定未完成"
                    })
                    when {
                        current.cloudReady -> Muted("手表已登录当前账号，并已保存云密钥。")
                        current.bound && current.cloudError == null -> Muted("手表已登录当前账号，可以开始蓝牙同步。")
                    }
                    current.cloudError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    current.finishError?.let {
                        Muted(if (current.cloudReady) "$it 账号和云密钥已保存，无需重新绑定。" else "$it 账号已保存，无需重新绑定。")
                    }
                    if (current.canRetry) Button(onClick = { viewModel.retry() }, modifier = Modifier.fillMaxWidth()) { Text("重试云同步授权") }
                    (if (current.canRetry) OutlinedButton(onClick = onClose, modifier = Modifier.fillMaxWidth()) { Text("完成") }
                        else Button(onClick = onClose, modifier = Modifier.fillMaxWidth()) { Text("完成") })
                }
                is WatchPairingState.Failed -> {
                    Lead("绑定没有完成")
                    Text(current.message, color = MaterialTheme.colorScheme.error)
                    if (current.canRetry) Button(onClick = { viewModel.retry(granted()) }, modifier = Modifier.fillMaxWidth()) { Text("重试") }
                    OutlinedButton(onClick = onClose, modifier = Modifier.fillMaxWidth()) { Text("关闭") }
                }
            }
            unsupportedQrMessage?.let { message ->
                AlertDialog(
                    onDismissRequest = {
                        unsupportedQrMessage = null
                        resumeScanAction?.invoke()
                        resumeScanAction = null
                    },
                    title = { Text("暂不支持此二维码") },
                    text = { Text(message) },
                    confirmButton = {
                        TextButton(onClick = {
                            unsupportedQrMessage = null
                            resumeScanAction?.invoke()
                            resumeScanAction = null
                        }) { Text("继续扫码") }
                    },
                    dismissButton = {
                        TextButton(onClick = {
                            unsupportedQrMessage = null
                            resumeScanAction = null
                            onClose()
                        }) { Text("关闭") }
                    }
                )
            }
        }
    }
}

/** Preview plus analyzer, bound only while this composable is on screen. Pinch zooms, a tap focuses. */
@Composable
private fun PairingCamera(
    viewModel: WatchPairingViewModel,
    onUnsupportedQr: (UniversalQrScanRoute.Unsupported, resumeScan: () -> Unit) -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val previewView = remember { PreviewView(context).apply { scaleType = PreviewView.ScaleType.FILL_CENTER } }
    var camera by remember { mutableStateOf<Camera?>(null) }
    val latestOnUnsupportedQr by rememberUpdatedState(onUnsupportedQr)
    val qrRouter = remember { UniversalQrScanRouter() }
    DisposableEffect(lifecycleOwner) {
        val analysisExecutor = Executors.newSingleThreadExecutor()
        val mainExecutor = ContextCompat.getMainExecutor(context)
        var disposed = false
        var unbind = {}

        fun reportCameraFailure(error: Exception) {
            Log.w(PAIRING_TAG, "Cannot open camera: ${error.javaClass.simpleName}")
            viewModel.onScannerFailure("无法打开相机，请检查相机是否可用后重试")
        }

        try {
            val providerFuture = ProcessCameraProvider.getInstance(context)
            providerFuture.addListener({
                if (!disposed) {
                    try {
                        val provider = providerFuture.get()
                        val preview = Preview.Builder().build().also { it.surfaceProvider = previewView.surfaceProvider }
                        // Each binding owns its analyzer and ignores frames from earlier sessions.
                        lateinit var analyzer: PairingQrAnalyzer
                        val qrCallback = viewModel.universalQrCallback(qrRouter) { unsupported ->
                            if (!disposed) {
                                latestOnUnsupportedQr(unsupported) {
                                    if (!disposed) analyzer.reset()
                                }
                            }
                        }
                        analyzer = PairingQrAnalyzer(mainExecutor, qrCallback)
                        val analysis = PairingQrAnalyzer.imageAnalysis(analysisExecutor, analyzer)
                        unbind = { provider.unbind(preview, analysis) }
                        camera = provider.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
                    } catch (error: Exception) {
                        reportCameraFailure(error)
                    } catch (error: LinkageError) {
                        Log.w(PAIRING_TAG, "Cannot load QR decoder: ${error.javaClass.simpleName}")
                        viewModel.onScannerFailure("二维码识别组件无法加载，请更新腕上RSS后重试", canRetry = false)
                    }
                }
            }, mainExecutor)
        } catch (error: RuntimeException) {
            reportCameraFailure(error)
        }
        onDispose {
            disposed = true
            camera = null
            unbind()
            analysisExecutor.shutdown()
        }
    }
    DisposableEffect(camera, lifecycleOwner) {
        val cameraState = camera?.cameraInfo?.cameraState
        val observer = androidx.lifecycle.Observer<CameraState> { state ->
            val error = state.error
            if (error?.type == CameraState.ErrorType.CRITICAL) {
                Log.w(PAIRING_TAG, "Camera stopped: ${error.code}")
                viewModel.onScannerFailure("相机无法使用，请检查系统设置或关闭其他相机应用后重试")
            }
        }
        cameraState?.observe(lifecycleOwner, observer)
        onDispose { cameraState?.removeObserver(observer) }
    }
    var zoomRatio by remember { mutableFloatStateOf(1f) }
    DisposableEffect(camera, lifecycleOwner) {
        val state = camera?.cameraInfo?.zoomState
        val observer = androidx.lifecycle.Observer<androidx.camera.core.ZoomState> { zoomRatio = it.zoomRatio }
        state?.observe(lifecycleOwner, observer)
        onDispose { state?.removeObserver(observer) }
    }
    Box(modifier = Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(24.dp))) {
        AndroidView(factory = { previewView }, modifier = Modifier.fillMaxSize())
        Surface(color = Color.Transparent, shape = RoundedCornerShape(20.dp),
            border = BorderStroke(2.dp, MaterialTheme.colorScheme.primary),
            modifier = Modifier.align(Alignment.Center).fillMaxSize(0.7f)) {}
        Box(modifier = Modifier.fillMaxSize()
            .pointerInput(camera) {
                detectTransformGestures { _, _, scale, _ ->
                    val current = camera ?: return@detectTransformGestures
                    val state = current.cameraInfo.zoomState.value ?: return@detectTransformGestures
                    current.cameraControl.setZoomRatio((state.zoomRatio * scale).coerceIn(state.minZoomRatio, state.maxZoomRatio))
                }
            }
            .pointerInput(camera) {
                detectTapGestures { offset ->
                    val current = camera ?: return@detectTapGestures
                    val point = previewView.meteringPointFactory.createPoint(offset.x, offset.y)
                    current.cameraControl.startFocusAndMetering(FocusMeteringAction.Builder(point).build())
                }
            })
        if (zoomRatio > 1.05f) {
            Surface(color = Color.Black.copy(alpha = 0.55f), shape = RoundedCornerShape(12.dp),
                modifier = Modifier.align(Alignment.TopEnd).padding(12.dp)) {
                Text(String.format(java.util.Locale.US, "%.1f×", zoomRatio), color = Color.White,
                    style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp))
            }
        }
    }
}

/** Whether the phone could make the watch open its pairing code; the manual path is always spelled out. */
@Composable
private fun WatchQrStatus(request: WatchQrRequest?, onAgain: () -> Unit) {
    val manual = "请在手表上进入「我的 → 连接手机 → 扫码绑定」。"
    when (request) {
        WatchQrRequest.Sending -> Progress("正在让手表弹出二维码…")
        WatchQrRequest.Opened -> Text("手表已弹出二维码，对准扫描即可。", style = MaterialTheme.typography.bodyLarge)
        is WatchQrRequest.NotOpened -> Text(when (request.reason) {
            WatchQrNotOpenedReason.NOT_PAIRED -> "没找到已配对的手表。"
            WatchQrNotOpenedReason.BLUETOOTH_OFF -> "手机蓝牙未开启。"
            WatchQrNotOpenedReason.NO_RESPONSE -> "手表没有响应，可能腕上RSS未在前台。"
            WatchQrNotOpenedReason.UNSUPPORTED_WATCH -> "手表版本较旧，不能自动弹出二维码。"
            WatchQrNotOpenedReason.PERMISSION_MISSING -> "没有蓝牙权限，无法通知手表。"
        } + manual, style = MaterialTheme.typography.bodyLarge)
        null -> Muted("如果手表没有弹出二维码，$manual")
    }
    if (request is WatchQrRequest.NotOpened) TextButton(onClick = onAgain) { Text(if (request.reason == WatchQrNotOpenedReason.PERMISSION_MISSING) "授予蓝牙权限" else "重新让手表弹出二维码") }
}

@Composable private fun Lead(text: String) = Text(text, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
@Composable private fun Muted(text: String) = Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
@Composable private fun Progress(text: String) = Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
    CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 3.dp)
    Text(text, style = MaterialTheme.typography.bodyLarge)
}

@Composable
private fun PairingConsent(sas: String, phoneConfirmed: Boolean, watchConfirmed: Boolean, onDecision: (Boolean) -> Unit) {
    Lead("核对手表上的数字")
    Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceVariant, modifier = Modifier.fillMaxWidth()) {
        Text(sas.let { if (it.length == 8) "${it.take(4)} ${it.takeLast(4)}" else it },
            style = MaterialTheme.typography.displayMedium, fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp))
    }
    Muted(when {
        phoneConfirmed && watchConfirmed -> "两端已确认，正在保存账号。"
        watchConfirmed -> "手表已确认，等你点一致。"
        phoneConfirmed -> "手机已确认，请在手表上点「一致，绑定」。"
        else -> "两边数字一致，就在手机和手表上各点一次「一致」，先后不限。"
    })
    Button(onClick = { onDecision(true) }, enabled = !phoneConfirmed, modifier = Modifier.fillMaxWidth()) { Text(if (phoneConfirmed) "手机已确认" else "一致") }
    OutlinedButton(onClick = { onDecision(false) }, modifier = Modifier.fillMaxWidth()) { Text("不一致") }
}

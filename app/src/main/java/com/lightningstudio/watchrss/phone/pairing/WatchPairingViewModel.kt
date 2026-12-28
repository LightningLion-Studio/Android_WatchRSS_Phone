package com.lightningstudio.watchrss.phone.pairing

import com.lightningstudio.watchrss.phone.account.accountHttpErrorCode
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lightningstudio.watchrss.phone.account.WatchDeviceToken
import com.lightningstudio.watchrss.phone.connection.bluetooth.OpenPairingRequest
import com.lightningstudio.watchrss.phone.connection.bluetooth.WatchQrRequest
import com.lightningstudio.watchrss.phone.connection.bluetooth.WatchQrNotOpenedReason
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong

sealed interface PairingCloudPreparation {
    val epoch:String
    data class Ready(override val epoch:String):PairingCloudPreparation
    data class NeedsKey(override val epoch:String,val existingCloud:Boolean):PairingCloudPreparation
    data object AccountOnly:PairingCloudPreparation { override val epoch:String = "" }
}
data class PairingOwner(val userId:String,val backendBaseUrl:String,val epoch:String?,val phoneMasked:String="")
enum class PairingCameraPermission { NOT_REQUESTED, REQUEST_REQUIRED, GRANTED, DENIED, BLOCKED }
sealed interface WatchPairingState {
    data object Idle:WatchPairingState
    data class NeedsLogin(val message:String="请先登录腕上RSS账号"):WatchPairingState
    data object PreparingCloud:WatchPairingState
    data class NeedsKey(val existingCloud:Boolean):WatchPairingState
    data class Scanning(val permission:PairingCameraPermission):WatchPairingState
    data object Connecting:WatchPairingState
    /** SAS is independently available before claim/prepare completes. Phone may confirm now. */
    sealed class Confirming(open val sas:String):WatchPairingState {
        data class Phone(override val sas:String):Confirming(sas)
        companion object { operator fun invoke(sas:String):Confirming = Phone(sas) }
    }
    sealed class Configuring(open val step:String):WatchPairingState {
        data class Progress(override val step:String):Configuring(step)
        companion object { operator fun invoke(step:String):Configuring = Progress(step) }
    }
    data class WaitingForPrepareAfterPhone(val sas:String):Configuring("已确认配对码，正在等待手表响应")
    data class WaitingWatchConfirmAfterPhone(val sas:String):Configuring("请在手表上点一致，绑定") {
        val message:String get() = step
    }
    data class AccountConflict(val sas:String,val canReplace:Boolean,val message:String="这块手表登录着另一个账号。退出该账号并绑定到当前账号？手表上的本地资料会被清空。"):WatchPairingState
    data class Done(val bound:Boolean,val cloudReady:Boolean,val cloudError:String?=null,val finishError:String?=null,val canRetry:Boolean=false):WatchPairingState
    data class Failed(val message:String,val canRetry:Boolean=true):WatchPairingState
}
interface WatchPairingPorts {
    val changes:Flow<Unit>
    fun currentOwner():PairingOwner?
    suspend fun prepareCloud(owner:PairingOwner):PairingCloudPreparation
    fun openChannel(qr:WatchPairingQr,owner:PairingOwner):WatchPairingChannel
    suspend fun issueCredentials(qr:WatchPairingQr,owner:PairingOwner):WatchDeviceToken
    suspend fun grantCloud(qr:WatchPairingQr,preparedSpki:String,owner:PairingOwner):PairingCloudGrant
    suspend fun requestWatchQr():WatchQrRequest
}

/** Lead owns layout/launchers. No camera permission is requested by construction or page entry. */
class WatchPairingViewModel internal constructor(private val ports:WatchPairingPorts,
    scope:CoroutineScope?=null,private val now:()->Long=System::currentTimeMillis,
    private val monotonicNow:()->Long=android.os.SystemClock::elapsedRealtime):ViewModel() {
    private val workScope=scope?:viewModelScope
    private val mutable=MutableStateFlow<WatchPairingState>(WatchPairingState.Idle)
    val state:StateFlow<WatchPairingState> = mutable
    private val mutableWatchQrRequest=MutableStateFlow<WatchQrRequest?>(null)
    val watchQrRequest:StateFlow<WatchQrRequest?> = mutableWatchQrRequest.asStateFlow()
    private val mutableConfirmation=MutableStateFlow(PairingConfirmation())
    val confirmation:StateFlow<PairingConfirmation> = mutableConfirmation.asStateFlow()
    private val consentWake=Channel<Unit>(Channel.CONFLATED)
    private var consent:PairingConsentReceipt?=null
    private var confirmationSequenceMax=PairingUxCodec.SEQUENCE_MAX
    private var confirmationStatusCount=0
    private var pendingStatus:JSONObject?=null
    private var accountConflict=false
    private var replacing=false
    private var replacementApproved=false
    private val generation=AtomicLong()
    private var work:Job?=null
    private var watchQrJob:Job?=null
    private var pageEntered=false
    private var lastWatchQrRequestAt:Long?=null
    private val watchQrGeneration=AtomicLong()
    private var watchQrOwner:PairingOwner?=null
    private var owner:PairingOwner?=null
    private var qr:WatchPairingQr?=null
    private var channel:WatchPairingChannel?=null
    private var cameraGranted=false
    private var prepared:JSONObject?=null
    private var issued:WatchDeviceToken?=null
    private var configureMessage:JSONObject?=null
    private var grant:PairingCloudGrant?=null
    private var bound=false;private var cloudReady=false;private var finished=false;private var sasConfirmed=false;private var deliverCloudKey=true
    private var universalMode=false;private var deferredCloudPreparation=false
    private var lastDeepLinkUri:String?=null;private var pendingDeepLinkUri:String?=null;private var pendingDeepLinkRouter:UniversalQrScanRouter?=null
    private val observer=workScope.launch {
        ports.changes.collect {
            if(owner!=null && !sameOwner()) { invalidate("账号或云资料库已变化，请重新开始扫码绑定");return@collect }
            if (mutableWatchQrRequest.value != null && !sameWatchQrOwner()) restartWatchQrForOwner()
            if(state.value is WatchPairingState.NeedsKey && work?.isActive!=true) prepareScan()
            if(state.value is WatchPairingState.NeedsLogin && work?.isActive!=true && ports.currentOwner()!=null) resumePendingDeepLinkIfLoggedIn()
        }
    }
    private fun sameOwner():Boolean {
        val pinned=owner?:return false;val current=ports.currentOwner()?:return false
        return current.userId==pinned.userId && current.backendBaseUrl.trimEnd('/')==pinned.backendBaseUrl.trimEnd('/') &&
            (pinned.epoch==null || pinned.epoch==current.epoch)
    }
    private fun check(ticket:Long) { if(generation.get()!=ticket || !sameOwner()) throw PairingInvalidated() }
    private fun launchWork(block:suspend (Long)->Unit) {
        if(work?.isActive==true)return
        val ticket=generation.get()
        work=workScope.launch {
            try { check(ticket);block(ticket) }
            catch(error:CancellationException) { if(generation.get()==ticket && !sameOwner()) invalidate("账号或云资料库已变化，请重新开始扫码绑定") }
            catch(error:Exception) {
                if(generation.get()==ticket) {
                    val revoked=error.accountHttpErrorCode()=="device_revoked"
                    val ended=revoked || (error is PairingException && error.code in setOf("watch_rejected","pairing_expired","pairing_upgrade_required","pairing_confirmation_expired","pairing_renegotiation_rejected")) ||
                        (error is PairingPeerException && (!replacing || error.peerCode in setOf("pairing_rejected","watch_rejected","device_revoked","pairing_identity_changed","pairing_confirmation_expired","pairing_upgrade_required"))) ||
                        (error is PairingHttpException && error.status in setOf(404,410))
                    if(ended)this@WatchPairingViewModel.cancel()
                    mutable.value=WatchPairingState.Failed(if(revoked)"手表设备授权已撤销，请联系支持恢复" else error.message?:"配对失败，请重试",canRetry=!ended)
                }
            }
            finally { if(generation.get()==ticket)work=null }
        }
    }
    /** Called only by the user's “扫码绑定” action; pass the existing OS permission, never request on entry. */
    fun startScan(cameraPermissionGranted:Boolean=false) {
        resetPairing();cameraGranted=cameraPermissionGranted
        owner=ports.currentOwner()
        if(owner==null) {mutable.value=WatchPairingState.Failed("请先登录腕上RSS账号",false);return}
        requestWatchQrAgain()
        prepareScan()
    }
    /** Universal scanner opens the camera immediately without blocking on cloud-sync detection. */
    fun startUniversalScan(cameraPermissionGranted: Boolean = false) {
        resetPairing()
        universalMode = true
        deferredCloudPreparation = true
        cameraGranted = cameraPermissionGranted
        owner = ports.currentOwner()
        mutable.value = WatchPairingState.Scanning(
            if (cameraGranted) PairingCameraPermission.GRANTED else PairingCameraPermission.REQUEST_REQUIRED
        )
    }
    /** Direct entry from a `wrss-pair:` DeepLink without forcing camera permission first. */
    fun startDeepLinkPairing(
        rawUri: String,
        router: UniversalQrScanRouter = UniversalQrScanRouter(now = now)
    ): Boolean {
        val normalized = WatchPairingDeepLink.normalize(rawUri) ?: return false
        if (normalized == lastDeepLinkUri && state.value !is WatchPairingState.Idle) {
            return false
        }
        resetPairing()
        universalMode = true
        deferredCloudPreparation = true
        lastDeepLinkUri = normalized
        val currentOwner = ports.currentOwner()
        if (currentOwner == null) {
            pendingDeepLinkUri = normalized
            pendingDeepLinkRouter = router
            mutable.value = WatchPairingState.NeedsLogin()
            return true
        }
        owner = currentOwner
        return when (val route = router.route(normalized)) {
            is UniversalQrScanRoute.WatchPairing -> {
                val descriptor = route.qr
                launchWork { ticket ->
                    try {
                        qr = descriptor
                        channel = ports.openChannel(descriptor, requireNotNull(owner))
                        connectAndPrepare(ticket)
                    } catch (error: Throwable) {
                        if (qr == null) descriptor.destroy()
                        throw error
                    }
                }
                true
            }
            is UniversalQrScanRoute.Unsupported -> {
                mutable.value = WatchPairingState.Failed(route.message, canRetry = true)
                true
            }
        }
    }
    /** Resumes a DeepLink that arrived while logged out once the user finishes signing in. */
    fun resumePendingDeepLinkIfLoggedIn(): Boolean {
        if (state.value !is WatchPairingState.NeedsLogin) return false
        val uri = pendingDeepLinkUri ?: return false
        if (ports.currentOwner() == null) return false
        val router = pendingDeepLinkRouter ?: UniversalQrScanRouter(now = now)
        pendingDeepLinkUri = null
        pendingDeepLinkRouter = null
        lastDeepLinkUri = null
        return startDeepLinkPairing(uri, router)
    }
    /** Once per retained ViewModel. Lead calls on Activity entry; camera permission remains user initiated. */
    fun onPageEntered() {
        if(pageEntered)return
        pageEntered=true
        requestWatchQr()
    }
    /** Explicit retry only after a failed attempt and a monotonic cooldown strictly greater than 10s. */
    fun requestWatchQrAgain():Boolean {
        val last=lastWatchQrRequestAt?:return false
        if(mutableWatchQrRequest.value !is WatchQrRequest.NotOpened || monotonicNow()-last<=10_000)return false
        requestWatchQr();return true
    }
    private fun sameWatchQrOwner():Boolean {
        val pinned=watchQrOwner;val current=ports.currentOwner()
        if(pinned==null)return current==null
        return current!=null && pinned.userId==current.userId && pinned.backendBaseUrl.trimEnd('/')==current.backendBaseUrl.trimEnd('/') &&
            (pinned.epoch==null || pinned.epoch==current.epoch)
    }
    private fun requestWatchQr() {
        val ticket=watchQrGeneration.incrementAndGet()
        watchQrOwner=ports.currentOwner();lastWatchQrRequestAt=monotonicNow()
        mutableWatchQrRequest.value=WatchQrRequest.Sending
        watchQrJob=workScope.launch {
            val result=try { withTimeout(OpenPairingRequest.TIMEOUT_MS) { ports.requestWatchQr() } }
            catch(_:TimeoutCancellationException) { WatchQrRequest.NotOpened(WatchQrNotOpenedReason.NO_RESPONSE) }
            catch(cancelled:CancellationException) { throw cancelled }
            catch(_:Exception) { WatchQrRequest.NotOpened(WatchQrNotOpenedReason.NO_RESPONSE) }
            if (watchQrGeneration.get() == ticket) {
                if (sameWatchQrOwner()) mutableWatchQrRequest.value = result
                else restartWatchQrForOwner()
            }
        }
    }
    fun onBluetoothPermissionGranted() {
        if (mutableWatchQrRequest.value == WatchQrRequest.NotOpened(WatchQrNotOpenedReason.PERMISSION_MISSING))
            requestWatchQr()
    }

    private fun restartWatchQrForOwner() {
        clearWatchQrRequest()
        if (pageEntered) requestWatchQr()
    }

    private fun prepareScan()=launchWork { ticket ->
        mutable.value=WatchPairingState.PreparingCloud
        val cloud=ports.prepareCloud(requireNotNull(owner));check(ticket)
        deliverCloudKey=cloud !is PairingCloudPreparation.AccountOnly
        if(deliverCloudKey)owner=requireNotNull(owner).copy(epoch=cloud.epoch)
        check(ticket)
        mutable.value=when(cloud) {
            is PairingCloudPreparation.NeedsKey -> WatchPairingState.NeedsKey(cloud.existingCloud)
            is PairingCloudPreparation.Ready,
            PairingCloudPreparation.AccountOnly -> WatchPairingState.Scanning(if(cameraGranted)PairingCameraPermission.GRANTED else PairingCameraPermission.REQUEST_REQUIRED)
        }
    }
    fun onCameraPermissionResult(granted:Boolean,canAskAgain:Boolean=true) {
        if(state.value !is WatchPairingState.Scanning)return
        cameraGranted=granted
        mutable.value=WatchPairingState.Scanning(when {granted->PairingCameraPermission.GRANTED;canAskAgain->PairingCameraPermission.DENIED;else->PairingCameraPermission.BLOCKED})
    }
    fun onScannerFailure(message: String, canRetry: Boolean = true) {
        if (state.value !is WatchPairingState.Scanning) return
        mutable.value = WatchPairingState.Failed(message, canRetry)
    }

    /** Capture once per camera binding so queued frames from an abandoned scan cannot enter a new scan. */
    fun qrCallback():(String)->Unit {
        val ticket=generation.get()
        return { raw -> if(generation.get()==ticket)onQrDecoded(raw) }
    }
    /** Capture once per camera binding and route decoded QR text through [router]. */
    fun universalQrCallback(
        router: UniversalQrScanRouter = UniversalQrScanRouter(now = now),
        onUnsupported: (UniversalQrScanRoute.Unsupported) -> Unit
    ): (String) -> Unit {
        val ticket = generation.get()
        return { raw ->
            if (generation.get() == ticket &&
                (state.value as? WatchPairingState.Scanning)?.permission == PairingCameraPermission.GRANTED
            ) {
                when (val route = router.route(raw)) {
                    is UniversalQrScanRoute.WatchPairing -> onPairingQrDecoded(route.qr)
                    is UniversalQrScanRoute.Unsupported -> onUnsupported(route)
                }
            }
        }
    }
    fun onPairingQrDecoded(descriptor: WatchPairingQr) {
        if ((state.value as? WatchPairingState.Scanning)?.permission != PairingCameraPermission.GRANTED) {
            descriptor.destroy()
            return
        }
        if (owner == null) {
            owner = ports.currentOwner()
            if (owner == null) {
                descriptor.destroy()
                mutable.value = WatchPairingState.Failed("请先登录腕上RSS账号", false)
                return
            }
        }
        launchWork { ticket ->
            if (state.value !is WatchPairingState.Scanning) {
                descriptor.destroy()
                return@launchWork
            }
            qr = descriptor
            channel = ports.openChannel(descriptor, requireNotNull(owner))
            connectAndPrepare(ticket)
        }
    }
    fun onQrDecoded(raw:String) {
        if((state.value as? WatchPairingState.Scanning)?.permission!=PairingCameraPermission.GRANTED)return
        if (owner == null) {
            owner = ports.currentOwner()
            if (owner == null) {
                mutable.value = WatchPairingState.Failed("请先登录腕上RSS账号", false)
                return
            }
        }
        launchWork { ticket ->
            if(state.value !is WatchPairingState.Scanning)return@launchWork
            val descriptor=WatchPairingQr.parse(raw,now());qr=descriptor
            channel=ports.openChannel(descriptor,requireNotNull(owner))
            connectAndPrepare(ticket)
        }
    }
    private suspend fun connectAndPrepare(ticket:Long) {
        val descriptor=requireNotNull(qr);val link=requireNotNull(channel)
        val localSas=PairingWireCodec.sas(descriptor,requireNotNull(owner).userId)
        // R43: neither claim nor a delayed prepare receipt blocks the phone's user.
        mutable.value=if(sasConfirmed) WatchPairingState.WaitingForPrepareAfterPhone(localSas)
            else WatchPairingState.Confirming(localSas)
        try {
            withTimeout(CONNECT_PREPARE_TIMEOUT_MS) {
                link.connect();check(ticket)
                if(prepared==null) {
                    val receipt=link.request(JSONObject().put("action","prepare").put("pairingUxVersion",1).put("userId",requireNotNull(owner).userId).put("phoneMasked",requireNotNull(owner).phoneMasked.ifBlank { "当前账号" }))
                    check(ticket)
                    val status=PairingUxCodec.prepare(receipt,descriptor,requireNotNull(owner).userId)
                    link.negotiateUx(receipt)
                    confirmationSequenceMax=PairingUxCodec.requireSupport(receipt)
                    consent=status;accountConflict=status.accountConflict;prepared=receipt
                }
                check(ticket)
            }
        } catch(error:TimeoutCancellationException) {
            check(ticket)
            throw PairingException("pairing_timeout","等待手表响应超时，请重试；若配对码过期请重新扫描")
        }
        awaitConsent(ticket)
    }
    /** Only this worker sends status frames, including retries of an ambiguous pending decision. */
    private suspend fun awaitConsent(ticket:Long) {
        val descriptor=requireNotNull(qr);val link=requireNotNull(channel);val pinned=requireNotNull(owner)
        try {
            withTimeout(CONSENT_TIMEOUT_MS) {
                while(true) {
                    check(ticket)
                    val previous=consent
                    if(previous?.rejected==true)throw PairingException("watch_rejected","一端已取消配对，请重新扫描")
                    mutableConfirmation.value=PairingConfirmation(sasConfirmed,previous?.watch=="confirmed")
                    if(sasConfirmed && previous?.bothConfirmed==true)break
                    val sas=PairingWireCodec.sas(descriptor,pinned.userId)
                    mutable.value=if(sasConfirmed)WatchPairingState.WaitingWatchConfirmAfterPhone(sas)else WatchPairingState.Confirming(sas)
                    val composeBudget=confirmationSequenceMax==15
                    // Compose's authenticated prepare/status receipts preserve BOTH decisions.
                    // Wait locally for the phone, then allow at most 12 status frames; the last
                    // three slots remain exclusively for configure, key and finish (seq 13..15).
                    if(composeBudget && !sasConfirmed) {consentWake.receive();continue}
                    while(composeBudget && consentWake.tryReceive().isSuccess) { /* This phone decision is already in the next frame. */ }
                    if(composeBudget && confirmationStatusCount>=COMPOSE_STATUS_LIMIT)
                        throw PairingException("pairing_confirmation_expired","等待手表核对超时，请重新扫描配对码")
                    val request=pendingStatus?:JSONObject().put("action","pairingStatus").put("userId",pinned.userId)
                        .put("decision",if(sasConfirmed)"confirmed" else "pending").also {pendingStatus=it}
                    val reply=link.request(request);check(ticket)
                    require(!reply.has("messageSequenceMax") || reply.opt("messageSequenceMax")==confirmationSequenceMax) { "手表确认协议已变化，请重新扫码" }
                    require(!reply.has("capabilities") || PairingUxCodec.requireSupport(reply)==confirmationSequenceMax) { "手表确认协议已变化，请重新扫码" }
                    require(reply.opt("action")=="pairingStatus") { "手表核对响应无效，请重新扫码" }
                    val next=PairingUxCodec.status(reply,descriptor,pinned.userId)
                    require(next.phone!="confirmed" || (sasConfirmed && request.getString("decision")=="confirmed")) { "手表核对响应无效，请重新扫码" }
                    require(previous?.watch!="confirmed" || next.watch!="pending") { "手表确认已失效，请重新扫码" }
                    require(previous?.phone!="confirmed" || next.phone!="pending") { "手机确认已失效，请重新扫码" }
                    require(!reply.has("publicKeySpki") || reply.opt("publicKeySpki")==requireNotNull(prepared).getString("publicKeySpki")) { "手表身份已变化，请重新扫码核对" }
                    confirmationStatusCount++
                    pendingStatus=null;consent=next;accountConflict=accountConflict || next.accountConflict
                    mutableConfirmation.value=PairingConfirmation(sasConfirmed,next.watch=="confirmed")
                    if(next.rejected || (sasConfirmed && next.bothConfirmed))continue
                    // A click wakes polling immediately; an in-flight request still finishes in sequence.
                    withTimeoutOrNull(if(composeBudget)COMPOSE_CONSENT_POLL_MS else CONSENT_POLL_MS) {consentWake.receive()}
                }
            }
        } catch(error:TimeoutCancellationException) {
            check(ticket)
            if(confirmationSequenceMax==15)throw PairingException("pairing_confirmation_expired","等待手表核对超时，请重新扫描配对码")
            throw PairingException("pairing_timeout","等待双端核对超时，请重试；若配对码过期请重新扫描")
        }
        check(ticket)
        if(accountConflict)showAccountConflict()else configure(ticket)
    }
    fun confirmSas(matches:Boolean) {
        val current=state.value
        if(current !is WatchPairingState.Confirming && current !is WatchPairingState.WaitingForPrepareAfterPhone &&
            current !is WatchPairingState.WaitingWatchConfirmAfterPhone)return
        if(!matches) {cancel();mutable.value=WatchPairingState.Failed("两端配对码不一致，已取消；请重新扫描",false);return}
        if(sasConfirmed)return
        sasConfirmed=true
        mutableConfirmation.value=mutableConfirmation.value.copy(phoneConfirmed=true)
        if(prepared==null)mutable.value=WatchPairingState.WaitingForPrepareAfterPhone((current as WatchPairingState.Confirming).sas)
        consentWake.trySend(Unit)
    }
    private fun showAccountConflict() {
        val descriptor=requireNotNull(qr)
        mutable.value=WatchPairingState.AccountConflict(PairingWireCodec.sas(descriptor,requireNotNull(owner).userId),PairingUxCodec.canReplace(requireNotNull(prepared)))
    }
    /** Explicit destructive consent, distinct from SAS confirmation. Retries reuse the same action. */
    fun replaceAccountAndContinue() {
        val current=state.value as? WatchPairingState.AccountConflict?:return
        if(!current.canReplace)return
        replacementApproved=true
        launchWork {replaceAccount(it)}
    }
    private suspend fun replaceAccount(ticket:Long) {
        check(ticket);check(replacementApproved && sasConfirmed && consent?.bothConfirmed==true)
        val descriptor=requireNotNull(qr);val pinned=requireNotNull(owner);val link=requireNotNull(channel)
        check(PairingUxCodec.canReplace(requireNotNull(prepared)))
        replacing=true
        mutable.value=WatchPairingState.Configuring("正在退出手表原账号并清空本地资料")
        val receipt=try {withTimeout(CONNECT_PREPARE_TIMEOUT_MS) {
            link.request(JSONObject().put("action","replaceAccount").put("userId",pinned.userId).put("confirmClearLocal",true))
        }}catch(error:TimeoutCancellationException) {
            check(ticket);throw PairingException("pairing_timeout","等待手表退出或清理超时，请重试")
        }
        check(ticket)
        PairingUxCodec.replacement(receipt,descriptor,pinned.userId,requireNotNull(prepared).getString("publicKeySpki"))
        replacing=false;replacementApproved=false;accountConflict=false
        // No issued credential may survive a change of account ownership.
        issued=null;configureMessage=null
        configure(ticket)
    }
    private suspend fun configure(ticket:Long) {
        check(ticket);check(sasConfirmed && prepared!=null && consent?.bothConfirmed==true && !accountConflict && !replacing)
        val descriptor=requireNotNull(qr);val link=requireNotNull(channel);var pinned=requireNotNull(owner)
        try {
            if(!bound) {
                mutable.value=WatchPairingState.Configuring("正在签发手表凭据")
                if(issued==null) {val token=try {ports.issueCredentials(descriptor,pinned)}catch(error:Exception) {
                    check(ticket)
                    if(PairingUxCodec.ownershipConflict(error)) {accountConflict=true;showAccountConflict();return}
                    throw error
                };check(ticket);require(token.accessToken.isNotBlank()&&token.refreshToken.isNotBlank()&&token.accessTokenExpiresAtMillis>now()){ "手表凭据未确认" };issued=token}
                if(configureMessage==null)configureMessage=configureMessage(pinned,descriptor,requireNotNull(issued))
                mutable.value=WatchPairingState.WaitingWatchConfirmAfterPhone(PairingWireCodec.sas(descriptor,pinned.userId))
                val receipt=try {
                    withTimeout(WATCH_BOUND_TIMEOUT_MS) { link.request(requireNotNull(configureMessage)) }
                } catch(error:TimeoutCancellationException) {
                    check(ticket)
                    throw PairingException("pairing_timeout","等待手表绑定确认超时，请重试；若配对码过期请重新扫描")
                }
                check(ticket)
                require(receipt.opt("success")==true&&receipt.opt("bound")==true&&receipt.optString("deviceId")==descriptor.deviceId&&receipt.optString("userId")==pinned.userId) { "手表尚未确认保存账号，请重试" }
                bound=true;issued=null;configureMessage=null
            }
            if(deferredCloudPreparation) {
                deferredCloudPreparation=false
                val cloud=try { ports.prepareCloud(pinned) } catch(error:CancellationException) { throw error } catch(_:Exception) { check(ticket); PairingCloudPreparation.AccountOnly }
                check(ticket)
                when(cloud) {
                    is PairingCloudPreparation.Ready -> {
                        deliverCloudKey=true
                        pinned=pinned.copy(epoch=cloud.epoch)
                        owner=pinned
                    }
                    is PairingCloudPreparation.NeedsKey,
                    PairingCloudPreparation.AccountOnly -> {
                        deliverCloudKey=false
                    }
                }
            }
            if(deliverCloudKey && !cloudReady) {
                mutable.value=WatchPairingState.Configuring("正在核对手表自行登记并交付云密钥")
                if(grant==null) {val value=ports.grantCloud(descriptor,requireNotNull(prepared).getString("publicKeySpki"),pinned);check(ticket);grant=value}
                val keyGrant=requireNotNull(grant)
                val receipt=link.request(keyGrant.message(pinned.userId,requireNotNull(pinned.epoch)));check(ticket)
                require(receipt.opt("success")==true&&receipt.opt("cloudReady")==true&&receipt.optString("deviceId")==descriptor.deviceId&&receipt.optInt("keyVersion")==keyGrant.keyVersion) { "手表尚未确认云密钥保存，请重试授权" }
                cloudReady=true;grant=null
            }
            if(!finished) {
                mutable.value=WatchPairingState.Configuring("正在结束配对")
                val receipt=link.request(JSONObject().put("action","finish").put("cloudReady",deliverCloudKey));check(ticket)
                require(receipt.opt("success")==true) { "手表结束确认未送达，请重试" };finished=true
            }
            link.close();check(ticket);channel=null;qr=null;prepared=null
            mutable.value=WatchPairingState.Done(true,deliverCloudKey)
        } catch(error:CancellationException) {throw error}
        catch(error:Exception) {
            check(ticket)
            if(bound)mutable.value=WatchPairingState.Done(true,cloudReady,
                cloudError=if(deliverCloudKey && !cloudReady)error.message?:"云授权未完成，请重试"else null,
                finishError=if(!deliverCloudKey || cloudReady)error.message?:"结束确认未送达，账号已保存"else null,
                canRetry=now()<descriptor.expiresAt)
            else throw error
        }
    }
    fun retry(cameraPermissionGranted: Boolean = cameraGranted) {
        when(val current=state.value) {
            is WatchPairingState.NeedsLogin -> resumePendingDeepLinkIfLoggedIn()
            is WatchPairingState.NeedsKey -> prepareScan()
            is WatchPairingState.Scanning -> if(current.permission!=PairingCameraPermission.GRANTED)mutable.value=WatchPairingState.Scanning(PairingCameraPermission.REQUEST_REQUIRED)
            is WatchPairingState.Done -> if(current.canRetry)launchWork {configure(it)}
            is WatchPairingState.Failed -> if(qr!=null && current.canRetry)launchWork {
                when { replacing && replacementApproved -> replaceAccount(it);prepared==null -> connectAndPrepare(it)
                    consent?.bothConfirmed!=true -> awaitConsent(it);accountConflict -> showAccountConflict();else -> configure(it) }
            } else if(universalMode) startUniversalScan(cameraPermissionGranted) else startScan(cameraPermissionGranted)
            else -> Unit
        }
    }
    private fun release() {
        val old=channel;channel=null
        old?.invalidate();qr?.destroy();qr=null;prepared=null;issued=null;configureMessage=null;grant=null
        if(old!=null)workScope.launch(NonCancellable) {runCatching {old.close()} }
    }
    private fun resetPairing() {
        generation.incrementAndGet();work?.cancel();work=null;release();owner=null
        bound=false;cloudReady=false;finished=false;sasConfirmed=false;deliverCloudKey=true
        universalMode=false;deferredCloudPreparation=false
        lastDeepLinkUri=null;pendingDeepLinkUri=null;pendingDeepLinkRouter=null
        confirmationSequenceMax=PairingUxCodec.SEQUENCE_MAX;confirmationStatusCount=0
        consent=null;pendingStatus=null;accountConflict=false;replacing=false;replacementApproved=false
        mutableConfirmation.value=PairingConfirmation()
        while(consentWake.tryReceive().isSuccess) { /* Drop an abandoned session's click. */ }
        mutable.value=WatchPairingState.Idle
    }
    private fun clearWatchQrRequest() {
        watchQrGeneration.incrementAndGet();watchQrJob?.cancel();watchQrJob=null
        mutableWatchQrRequest.value=null;watchQrOwner=null
    }
    /** An actual background transition ends consent; Activity recreation retains it. */
    fun onPageBackgrounded(changingConfiguration:Boolean=false) {
        if(changingConfiguration)return
        when(state.value) {
            is WatchPairingState.Confirming,is WatchPairingState.Configuring,is WatchPairingState.AccountConflict,WatchPairingState.Connecting -> cancel()
            else -> Unit
        }
    }
    fun cancel() {resetPairing();clearWatchQrRequest()}
    private fun invalidate(message:String) {
        val restart = pageEntered && mutableWatchQrRequest.value != null && !sameWatchQrOwner()
        resetPairing()
        if (restart) restartWatchQrForOwner()
        mutable.value = WatchPairingState.Failed(message,false)
    }
    override fun onCleared() {cancel();observer.cancel();super.onCleared()}
    internal companion object {
        const val CONNECT_PREPARE_TIMEOUT_MS=120_000L
        const val WATCH_BOUND_TIMEOUT_MS=120_000L
        const val CONSENT_TIMEOUT_MS=90_000L
        const val CONSENT_POLL_MS=1_000L
        const val COMPOSE_CONSENT_POLL_MS=8_000L
        const val COMPOSE_STATUS_LIMIT=12
    }
}

/** Only watch credentials are transported; phone login/app-access tokens are never included. */
internal fun configureMessage(owner:PairingOwner,qr:WatchPairingQr,token:WatchDeviceToken):JSONObject = JSONObject()
    .put("action","configure").put("account",JSONObject().put("userId",owner.userId).put("phoneMasked",owner.phoneMasked).put("installId",qr.installId)
        .put("watchAccessToken",token.accessToken).put("accessTokenExpiresAt",token.accessTokenExpiresAtMillis)
        .put("watchRefreshToken",token.refreshToken).put("refreshTokenExpiresAt",token.refreshTokenExpiresAtMillis)
        .put("backendBaseUrl",owner.backendBaseUrl).put("posthogHost","").put("posthogProjectApiKey",""))
    .put("entitlement",JSONObject().put("plan",token.entitlement.plan).put("active",token.entitlement.active).put("expiresAt",token.entitlement.expiresAtMillis).put("features",JSONArray(token.entitlement.features)))
    .put("telemetry",JSONObject().put("anonymousEnabled",false).put("diagnosticsEnabled",false).put("sampleRate",1))

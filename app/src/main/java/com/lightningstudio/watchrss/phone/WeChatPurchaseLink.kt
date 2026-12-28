package com.lightningstudio.watchrss.phone

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.net.toUri
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.lightningstudio.watchrss.phone.account.WECHAT_HANDOFF_TIMEOUT_MILLIS
import com.lightningstudio.watchrss.phone.account.WeChatHandoff
import com.lightningstudio.watchrss.phone.rollout.WeChatMembershipLinks
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

private const val PURCHASE_COOLDOWN_MILLIS = 1_000L

internal enum class WeChatPurchaseResult { OPENED, NO_HANDLER, CANCELLED }

internal suspend fun Context.openPurchaseInWeChat(
    links: WeChatMembershipLinks,
    canDispatch: () -> Boolean = { true },
    withCurrentSession: (() -> WeChatPurchaseResult) -> WeChatPurchaseResult? = { it() },
    requestHandoff: (suspend () -> WeChatHandoff)? = null
): WeChatPurchaseResult {
    links.prepareMembershipLink()
    currentCoroutineContext().ensureActive()
    val link = links.activeMembershipLink()
    val handoff = requestHandoff?.takeIf { link != null && canDispatch() }?.let { request ->
        withTimeoutOrNull(WECHAT_HANDOFF_TIMEOUT_MILLIS) {
            try {
                request()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
        }
    }
    val coroutineContext = currentCoroutineContext()
    return withCurrentSession {
        coroutineContext.ensureActive()
        if ((this is Activity && (isFinishing || isDestroyed)) || !canDispatch()) {
            return@withCurrentSession WeChatPurchaseResult.CANCELLED
        }

        // A foreground refresh can revoke or rotate a link while issuance is in flight.
        val baseUri = links.activeMembershipLink()?.url?.toUri()
            ?: return@withCurrentSession WeChatPurchaseResult.NO_HANDLER
        val uri = if (link?.url == baseUri.toString() && handoff != null && handoff.expiresAtMillis > System.currentTimeMillis()) {
            baseUri.buildUpon().appendQueryParameter("cq", "t=${handoff.token}").build()
        } else {
            baseUri
        }
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri))
            WeChatPurchaseResult.OPENED
        } catch (_: SecurityException) {
            WeChatPurchaseResult.NO_HANDLER
        } catch (_: ActivityNotFoundException) {
            WeChatPurchaseResult.NO_HANDLER
        }
    } ?: WeChatPurchaseResult.CANCELLED
}

internal class WeChatPurchaseLauncher(
    private val activity: Activity,
    private val lifecycle: Lifecycle,
    private val scope: CoroutineScope,
    private val links: WeChatMembershipLinks
) : DefaultLifecycleObserver {
    var busy by mutableStateOf(false)
        private set
    var returnRevision by mutableIntStateOf(0)
        private set

    private var purchase: Job? = null
    private var coolingDown = false
    private var awaitingReturn = false

    fun launch(
        isPageActive: () -> Boolean,
        withCurrentSession: (() -> WeChatPurchaseResult) -> WeChatPurchaseResult?,
        requestHandoff: (suspend () -> WeChatHandoff)?,
        onNoHandler: () -> Unit
    ) {
        fun canDispatch() = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && isPageActive()
        if (busy || activity.isFinishing || activity.isDestroyed || !canDispatch()) return
        busy = true
        purchase = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                when (activity.openPurchaseInWeChat(links, ::canDispatch, withCurrentSession, requestHandoff)) {
                    WeChatPurchaseResult.OPENED -> {
                        awaitingReturn = true
                        coolingDown = true
                        delay(PURCHASE_COOLDOWN_MILLIS)
                    }
                    WeChatPurchaseResult.NO_HANDLER -> onNoHandler()
                    WeChatPurchaseResult.CANCELLED -> Unit
                }
            } finally {
                coolingDown = false
                busy = false
            }
        }
    }

    fun cancelPending() {
        if (!coolingDown) purchase?.cancel()
    }

    override fun onPause(owner: LifecycleOwner) = cancelPending()

    override fun onResume(owner: LifecycleOwner) {
        if (!awaitingReturn) return
        awaitingReturn = false
        returnRevision++
        if (coolingDown) purchase?.cancel()
    }

    fun dispose() {
        purchase?.cancel()
    }
}

@Composable
internal fun rememberWeChatPurchaseLauncher(override: WeChatMembershipLinks?): WeChatPurchaseLauncher? {
    val activity = LocalActivity.current ?: return null
    val owner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val links = override ?: (activity.application as? PhoneCompanionApplication)?.container?.clientConfig ?: return null
    val launcher = remember(activity, owner, links) { WeChatPurchaseLauncher(activity, owner.lifecycle, scope, links) }
    DisposableEffect(launcher, owner) {
        owner.lifecycle.addObserver(launcher)
        onDispose {
            owner.lifecycle.removeObserver(launcher)
            launcher.dispose()
        }
    }
    return launcher
}

@Composable
internal fun CloudMembershipPurchaseButton(enabled: Boolean, onClick: () -> Unit) {
    OutlinedButton(onClick = onClick, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
        Text("购买云同步会员")
    }
    Text(
        "链接失效时，请在微信搜索小程序「腕上RSS」，登录后依次选择「我的」→「会员与购买」→「云会员」。",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

@Composable
internal fun WeChatPurchaseFallbackDialog(onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        text = { Text("请打开微信，搜索小程序「腕上RSS」，登录后依次选择「我的」→「会员与购买」→「云会员」。") },
        confirmButton = { TextButton(onClick = onDismiss) { Text("知道了") } }
    )
}

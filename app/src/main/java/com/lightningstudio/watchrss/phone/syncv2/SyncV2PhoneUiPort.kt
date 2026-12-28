package com.lightningstudio.watchrss.phone.syncv2

import com.lightningstudio.watchrss.phone.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject

/** Snapshot/notification and asynchronous actions only. No Compose code or translated copy. */
internal class SyncV2PhoneUiPort(private val product:SyncV2PhoneProduct,private val runtime:SyncV2PhoneProduct.Runtime) {
    private val choiceJob = SupervisorJob()
    private val choiceScope = CoroutineScope(choiceJob + Dispatchers.IO)
    private val choiceLock = Any()
    private val _state=MutableStateFlow(SyncV2UiState())
    val state:StateFlow<SyncV2UiState> = _state
    private fun gates()=SyncV2UiState.Gates(BuildConfig.SYNC_OBJECTS_V2_HISTORY_RESTORE,true,runtime.client.noteSegmentsRead())
    private fun gate(which:String) {
        val g=gates()
        if(!(when(which){"history"->g.historyRestore;"choice"->g.choiceApply;else->g.historyRestore||g.choiceApply||g.noteSegments}))SyncV2Codec.fail("feature_disabled")
    }
    internal fun disabled() = synchronized(choiceLock) {
        _state.update { SyncV2UiState(applyingChoice = it.applyingChoice) }
    }
    internal fun close() = synchronized(choiceLock) {
        _state.value = SyncV2UiState()
        choiceJob.cancel()
    }
    internal fun failed(error:Throwable) {
        val code=syncV2ErrorCode(error)?:"temporarily_unavailable"
        _state.update { state ->
            state.copy(phase=if(code in setOf("storage_pressure","trusted_time_unavailable","signing_state_unavailable"))"blocked"else"error",errorCode=code)
        }
    }
    internal fun refreshUnchanged() {
        runtime.life.check()
        _state.update { it.copy(phase="idle",lastSyncedAtMillis=runtime.lastSyncedAt,errorCode=null) }
    }
    internal fun refresh() {
        runtime.life.check();val gates=gates();val own=runtime.signingDeviceId()
        val projection=runtime.projection;val body=projection.state().body
        val publication=publication(body)
        val pending=if (publication == null) runtime.actions.pendingChoice() else null
        val choice=pending?.let {
            val summary=try { runtime.actions.previewSummary(it.preview) } finally { runtime.actions.closePreview(it.preview) }
            SyncV2UiState.Choice(summary.getJSONObject("local").getInt("count"),summary.getJSONObject("cloud").getInt("count"),it.canMerge,it.reason,
                if(body.optJSONObject("editBase")?.optString("generation")?.let{g->SyncV2Codec.d64(g)<SyncV2Codec.d64(it.generation)}==true)"rollback"else"concurrent",
                it.preview.capture, it.preview.selectedLegacyKeys)
        }
        val isolation=projection.noteIsolation()
        val notes=isolation.keys().asSequence().mapNotNull{entity->
            val row=projection.cloudRows(setOf(entity)).firstOrNull()?:return@mapNotNull null
            val meta=row.getJSONObject("meta")
            if(row.getJSONObject("row").getBoolean("deleted"))null else SyncV2UiState.UnopenableNote(meta.getString("logicalId"),meta.getJSONObject("payload").optString("title").takeIf{it.isNotEmpty()})
        }.toList()
        val copies=if(runtime.time.now()==null)emptyList()else runtime.actions.recoveryCopies().let{a->(0 until a.length()).map{index->
            val c=a.getJSONObject(index);val h=c.optJSONObject("header")?:c
            SyncV2UiState.RecoveryCopy(c.getString("copyId"),h.getLong("createdAtMillis"),h.getLong("expiresAtMillis"))
        }}
        val snapshot=SyncV2UiState(true,if(choice!=null)"awaiting_choice"else if(runtime.bodyResult.errors.isNotEmpty())"error"else"idle",runtime.lastSyncedAt,runtime.bodyResult.errors.firstOrNull(),own,choice,notes,copies,
            runtime.actions.keepDiscardedLocalChanges7Days(),gates,publication)
        synchronized(choiceLock) {
            if (choiceJob.isActive) {
                _state.update { snapshot.copy(applyingChoice=it.applyingChoice) }
            }
        }
    }
    private fun publication(body: JSONObject) = body.optJSONObject("pendingAccountAction")?.let {
        SyncV2UiState.Publication("pending", it.optLong("createdAtMillis", 0))
    }

    data class ChoiceItem(val title:String,val kind:String)
    class ChoicePreview internal constructor(internal val handle:SyncV2AccountActions.Preview,val local:List<ChoiceItem>,val cloud:List<ChoiceItem>,
        val localMore:Int,val cloudMore:Int,val canMerge:Boolean,val reason:String?)
    private fun items(value:JSONObject)=value.getJSONArray("items").let{a->(0 until a.length()).map{a.getJSONObject(it).let{item->ChoiceItem(item.getString("title"),item.getString("kind"))}}}
    suspend fun bodyStatus(kind:String,logicalId:String):JSONObject=product.action(this) {
        (if(kind in setOf("book","asset"))it.bodies?.status(kind,logicalId)?:SyncV2ArticleBody.placeholder(kind)else null)?:if(kind=="note")it.actions.noteStatus(logicalId) else {
            val row=it.projection.cloudRows(setOf(it.identity.entity(kind,logicalId))).firstOrNull()?.optJSONObject("row")
            JSONObject().put("placeholder",row==null || row.isNull("recipeOid")).put("reason",if(row==null || row.isNull("recipeOid"))"body_not_synced"else JSONObject.NULL).put("keepLocalBody",true)
        }
    }
    suspend fun syncNow() = product.withRuntimeAction(this) {
        if (it.bodies == null || !it.contentEnabled) gate("any")
        _state.update { state -> state.copy(phase = "syncing") }
        try {
            it.round(manual = true)
        } catch (error: Exception) {
            if (error !is CancellationException) refreshAfterChoiceFailure()
            throw error
        }
        SyncV2CloudClient.runCancellable { refresh() }
    }
    suspend fun openChoice(): ChoicePreview = product.action(this, refresh = false, reportFailure = false) {
        gate("choice")
        val p = it.actions.preview(firstLegacyOnly = true)
        try {
            val s = it.actions.previewSummary(p)
            val local = s.getJSONObject("local")
            val cloud = s.getJSONObject("cloud")
            val opened = ChoicePreview(p, items(local), items(cloud), local.getInt("more"), cloud.getInt("more"), p.canMerge, p.reason)
            _state.update { state ->
                state.copy(choice = state.choice?.copy(
                    localChanges = opened.local.size + opened.localMore,
                    cloudChanges = opened.cloud.size + opened.cloudMore,
                    canMerge = opened.canMerge,
                    mergeUnavailableReason = opened.reason,
                    capture = p.capture,
                    legacyKeys = p.selectedLegacyKeys,
                ))
            }
            opened
        } catch (error: Throwable) {
            it.actions.closePreview(p)
            throw error
        }
    }

    private suspend fun choose(preview: ChoicePreview, kind: String) = product.action(this) {
        gate("choice")
        try {
            it.actions.choose(preview.handle, kind, it.keys.newestVersion)
        } catch (error: Exception) {
            if (error !is CancellationException) refreshAfterChoiceFailure()
            throw error
        } finally {
            it.actions.closePreview(preview.handle)
        }
    }
    private fun refreshAfterChoiceFailure() {
        val body = runCatching { runtime.projection.state().body }.getOrNull() ?: return
        val publication = publication(body)
        val pendingChoice = !body.isNull("pendingChoice")
        val needsSummary = publication == null && pendingChoice && _state.value.choice == null
        // A staged publication owns the selection until the normal retry resumes it.
        _state.update { state ->
            state.copy(publication = publication, choice = state.choice.takeIf { publication == null && pendingChoice })
        }
        if (needsSummary) runCatching { refresh() }
    }

    suspend fun chooseCloud(preview:ChoicePreview)=choose(preview,"cloud")
    private suspend fun closeChoice(preview: ChoicePreview) =
        product.action(this, refresh = false, reportFailure = false) { it.actions.closePreview(preview.handle) }

    fun beginChoice(): ChoiceSession? = synchronized(choiceLock) {
        val state = _state.value
        if (state.enabled && !state.applyingChoice && state.publication == null) ChoiceSession() else null
    }

    /** Closing a session releases its preview, unless confirmation already transferred ownership. */
    inner class ChoiceSession : AutoCloseable {
        private var ownedByDialog = true
        private val preview = choiceScope.async {
            try {
                Result.success(openChoice())
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                SyncV2ChoiceDiagnostics.warn("ChoiceDialog.open", error)
                Result.failure(error)
            }
        }

        suspend fun awaitPreview(): Result<ChoicePreview> = preview.await()

        fun submit(kind: String, shownSummary: SyncV2UiState.Choice? = null, onApplied: suspend () -> Unit): Boolean = synchronized(choiceLock) {
            val state = _state.value
            if (!ownedByDialog || !state.enabled || state.applyingChoice || state.publication != null) return false
            ownedByDialog = false
            _state.update { it.copy(applyingChoice = true, errorCode = null) }
            choiceScope.launch {
                try {
                    val opened = awaitPreview().getOrThrow()
                    val capture = opened.handle.capture
                    val shownCapture = shownSummary?.capture
                    // Background bookkeeping can change the state version without changing the
                    // data the user saw. Reject if the actual selection inputs have changed.
                    if (shownCapture != null &&
                        (shownCapture.copy(stateVersion = capture.stateVersion) != capture ||
                            shownSummary.legacyKeys != opened.handle.selectedLegacyKeys ||
                            shownSummary.localChanges != opened.local.size + opened.localMore ||
                            shownSummary.cloudChanges != opened.cloud.size + opened.cloudMore)) {
                        closeChoice(opened)
                        SyncV2Codec.fail("choice_stale")
                    }
                    choose(opened, kind)
                    onApplied()
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    SyncV2ChoiceDiagnostics.warn("ChoiceDialog.choose", error)
                    synchronized(choiceLock) {
                        if (_state.value.enabled) failed(error)
                    }
                } finally {
                    _state.update { it.copy(applyingChoice = false) }
                }
            }
            true
        }

        override fun close() {
            synchronized(choiceLock) {
                if (!ownedByDialog) return
                ownedByDialog = false
            }
            choiceScope.launch {
                val opened = awaitPreview().getOrNull() ?: return@launch
                try {
                    closeChoice(opened)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    // A closed or replaced account already released all of its plans.
                    SyncV2ChoiceDiagnostics.warn("ChoiceDialog.close", error)
                }
            }
        }
    }
    suspend fun history(pageToken:String?=null):JSONObject=product.action(this){gate("history");it.actions.history(pageToken)}
    suspend fun captureRollback():ChoiceCapture=product.action(this){gate("history");it.actions.captureRollback()}
    suspend fun rollback(commitOid:String,capture:ChoiceCapture)=product.action(this){gate("history");it.actions.rollback(capture,commitOid)}
    suspend fun restoreRecovery(copyId:String)=product.action(this){gate("choice");it.actions.restoreRecovery(copyId)}
    suspend fun setKeepDiscarded(value:Boolean)=product.action(this){gate("any");it.actions.setKeepDiscardedLocalChanges7Days(value)}
}

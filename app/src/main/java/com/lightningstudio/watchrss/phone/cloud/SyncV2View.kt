package com.lightningstudio.watchrss.phone.cloud

import com.lightningstudio.watchrss.phone.syncv2.SyncV2PhoneUiPort
import com.lightningstudio.watchrss.phone.syncv2.SyncV2UiState
import java.util.Calendar

/** T-SYNCV2-UI §2: copy and view rules shared with the watch and the mini program. */
internal object SyncV2View {
    private val protocolCode = Regex("^[a-z0-9_.-]{1,64}$")

    enum class Target { CHOICE, UNOPENABLE, RECOVERY, HISTORY }
    enum class Tone { ATTENTION, ERROR, MUTED }
    data class Notice(val key: String, val title: String, val detail: String, val tone: Tone,
                      val openLabel: String? = null, val target: Target? = null, val retry: String? = null)
    data class Option(val key: String, val label: String, val consequence: String, val enabled: Boolean,
                      val confirmTitle: String, val confirmText: String)

    /** Notices under 云同步, most urgent first. A closed feature shows nothing. */
    fun notices(state: SyncV2UiState?): List<Notice> {
        if (state == null || !state.enabled) return emptyList()
        val out = mutableListOf<Notice>()
        val choice = state.choice
        if (state.applyingChoice) {
            return listOf(Notice("applying_choice", "正在后台应用你的选择", "你可以继续使用应用。", Tone.ATTENTION))
        }
        if (state.publication == null && choice != null && state.phase in setOf("awaiting_choice", "error", "blocked")) {
            out += if (choice.kind == "rollback")
                Notice("choice", "云端已回到较早版本", "本机有 ${choice.localChanges} 项更晚的修改。选择前不会上传。", Tone.ATTENTION, "查看并选择", Target.CHOICE)
            else
                Notice("choice", "需要选择保留哪一份", "本机改了 ${choice.localChanges} 项，云端改了 ${choice.cloudChanges} 项。选择前不会上传。", Tone.ATTENTION, "查看并选择", Target.CHOICE)
        }
        val code = state.errorCode
        when {
            code == "storage_pressure" -> out += Notice("storage", "本机空间不足", "有笔记超出本机可打开的大小，已原样保留在云端。", Tone.ATTENTION)
            state.phase in setOf("error", "blocked") && code == "feature_disabled" -> out += Notice("disabled", "云端暂不支持此操作", "本机内容已保留，稍后会再试。", Tone.MUTED, retry = "重试")
            state.phase in setOf("error", "blocked") && code != null -> out += Notice("error", "同步没有完成", errorText(code), Tone.ERROR, retry = "重试")
        }
        if (state.unopenableNotes.isNotEmpty()) out += Notice("unopenable", "有 ${state.unopenableNotes.size} 条笔记本机无法打开", "这些笔记太大，请在手机或小程序查看。", Tone.MUTED, "查看列表", Target.UNOPENABLE)
        if (state.recoveryCopies.isNotEmpty()) out += Notice("recovery", "可找回的本机修改", "被替换的本机修改保留 7 天。", Tone.MUTED, "查看", Target.RECOVERY)
        if (state.gates.historyRestore) out += Notice("history", "历史快照", "可以把云端资料恢复到较早的快照。", Tone.MUTED, "恢复历史快照", Target.HISTORY)
        return out
    }

    /** Protocol codes only; service message text is never shown. */
    fun errorText(code: String): String = when (code) {
        "choice_stale" -> "资料刚有变化，请重新查看后再选。"
        "merge_unavailable" -> "这次修改无法自动合并。"
        "ref_conflict" -> "云端资料有新修改。本机内容已保留，请重新查看后再选。"
        "rollback_conflict" -> "云端恢复版本已变化。本机内容已保留，请重新查看后再选。"
        "client_key_unavailable" -> com.lightningstudio.watchrss.phone.syncv3.SyncV3PendingReason.KEY.message
        "natural_id_unavailable" -> com.lightningstudio.watchrss.phone.syncv3.SyncV3PendingReason.NATURAL_ID.message
        "action_pending", "choice_pending" -> "上一项同步操作还未完成。本机内容已保留，请稍后重试。"
        "closure_incomplete" -> "同步缺少所需资料。本机内容已保留，请稍后重试。"
        "object_too_large" -> "有资料超过同步大小限制。本机内容已保留。"
        "rate_limited" -> "同步请求过于频繁。本机内容已保留，请稍后重试。"
        "authentication_required" -> "同步需要重新验证身份。本机内容已保留，请重新登录后重试。"
        "reset_record_conflict" -> "新云存储中有同 ID 的本机资料。两份资料均已保留，迁移已暂停。"
        "window_expired", "temporarily_unavailable" -> "网络或云端暂时不可用，请稍后重试。"
        "quota_exceeded" -> "云空间已满。"
        "current_library_missing" -> "云端还没有可恢复的 Sync v2 资料库。"
        "not_announced" -> "云端尚未提供 Sync v2 服务，请稍后重试。本机资料已保留。"
        "sync_timeout" -> "同步本轮超时，请重试。本机资料已保留。"
        "budget_paused" -> "同步进度已保存，下次同步将继续。"
        "note_unopenable" -> "这条笔记太大，本机无法打开。"
        "feature_disabled" -> "云端暂不支持此操作。"
        "body_channel_write_disabled" -> "云端正文写入未开放。本机正文已保留，资料信息仍可同步。"
        "trusted_time_unavailable" -> "暂时无法确认云端时间，请联网后重试。"
        "signing_state_unavailable" -> "本机签名状态不可用，暂时只能接收云端修改。"
        "device_alias_recovery_required" -> "本机设备身份冲突。请保留应用数据并联系支持核对设备登记。"
        else -> if (protocolCode.matches(code)) "本机内容已保留，请稍后重试（$code）。"
            else "本机内容已保留，请稍后重试。"
    }

    fun options(state: SyncV2UiState, preview: SyncV2PhoneUiPort.ChoicePreview?): List<Option> {
        val choice = state.choice
        return if (preview == null) {
            options(choice?.localChanges, choice?.cloudChanges, choice?.canMerge == true,
                choice?.mergeUnavailableReason, state.keepDiscardedLocalChanges7Days, choice == null)
        } else {
            options(preview.local.size + preview.localMore, preview.cloud.size + preview.cloudMore,
                preview.canMerge, preview.reason, state.keepDiscardedLocalChanges7Days)
        }
    }

    fun options(local: Int?, cloud: Int?, canMerge: Boolean, reason: String?, keepDiscarded: Boolean,
        loadingMerge: Boolean = false): List<Option> {
        val recoverable = if (keepDiscarded) "7 天内可在「可找回的本机修改」中找回" else "替换后不可找回"
        val cloudConfirmation = when (local) {
            null -> "如果本机有修改，云端内容会替换这些修改，$recoverable。"
            0 -> "本机没有要替换的修改。"
            else -> "本机 $local 项修改会被替换，$recoverable。"
        }
        val localConfirmation = when (cloud) {
            null -> "如果云端有修改，本机内容会覆盖这些修改。"
            0 -> "云端没有要覆盖的修改。"
            else -> "云端 $cloud 项修改会被本机内容覆盖。"
        }
        val mergeConsequence = when {
            canMerge -> "两边都保留，冲突的笔记会存两份。"
            loadingMerge -> "正在确认这次修改能否合并。"
            else -> errorText(reason ?: "merge_unavailable")
        }
        return listOf(
            Option("cloud", "保留云端",
                if (local != null && local > 0) "本机 $local 项修改会被替换，${if (keepDiscarded) "7 天内可找回" else "不可找回"}。" else cloudConfirmation,
                true, "保留云端？", cloudConfirmation),
            Option("local", "保留本机",
                if (cloud != null && cloud > 0) "云端 $cloud 项修改会被覆盖。" else localConfirmation,
                true, "保留本机？", localConfirmation),
            Option("merge", "合并两边", mergeConsequence, canMerge, "合并两边？", mergeConsequence),
        )
    }

    fun kindLabel(kind: String) = when (kind) { "add" -> "新增"; "delete" -> "删除"; else -> "修改" }

    /** Same day → 今天 HH:mm; same year → M月D日 HH:mm; else YYYY年M月D日. */
    fun formatTime(at: Long, now: Long = System.currentTimeMillis()): String {
        val d = Calendar.getInstance().apply { timeInMillis = at }
        val n = Calendar.getInstance().apply { timeInMillis = now }
        val hm = "%02d:%02d".format(d.get(Calendar.HOUR_OF_DAY), d.get(Calendar.MINUTE))
        val sameYear = d.get(Calendar.YEAR) == n.get(Calendar.YEAR)
        return when {
            sameYear && d.get(Calendar.DAY_OF_YEAR) == n.get(Calendar.DAY_OF_YEAR) -> "今天 $hm"
            sameYear -> "${d.get(Calendar.MONTH) + 1}月${d.get(Calendar.DAY_OF_MONTH)}日 $hm"
            else -> "${d.get(Calendar.YEAR)}年${d.get(Calendar.MONTH) + 1}月${d.get(Calendar.DAY_OF_MONTH)}日"
        }
    }

    /** /history carries no device alias or change count (2026-11-09 ruling). */
    fun historySource(authorDeviceId: String?, ownDeviceId: String?) =
        if (authorDeviceId != null && ownDeviceId != null && authorDeviceId == ownDeviceId) "本机" else "其他设备"
}

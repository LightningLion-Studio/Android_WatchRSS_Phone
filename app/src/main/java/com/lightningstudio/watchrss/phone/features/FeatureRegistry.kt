package com.lightningstudio.watchrss.phone.features

internal enum class EvaluateAt { SESSION, LAUNCH }

internal data class RegisteredFeature(
    val key: String,
    val defaultPercent: Int,
    val defaultSalt: String,
    val evaluateAt: EvaluateAt
) {
    val defaults get() = FeatureRollout(defaultPercent, defaultSalt)
}

internal object FeatureRegistry {
    val b2 = RegisteredFeature("b2", 20, "b2-2026-11", EvaluateAt.SESSION)
    val syncHeadPoll = RegisteredFeature("sync_head_poll_v1", 100, "sync-head-poll-v1", EvaluateAt.LAUNCH)
    val cloudSyncEntry = RegisteredFeature("cloud_sync_entry_v1", 0, "cloud-sync-entry-v1", EvaluateAt.LAUNCH)
    val cloudStorageReset = RegisteredFeature("cloud_storage_reset_v1", 100, "cloud-storage-reset-v1", EvaluateAt.LAUNCH)
    val sync3 = RegisteredFeature("sync3_v1", 0, "sync3-v1", EvaluateAt.SESSION)
    val bleNoteParts = RegisteredFeature("ble_note_parts_v1", 0, "ble-note-parts-v1", EvaluateAt.SESSION)
    val bleLegacyChunkResume = RegisteredFeature("ble_legacy_chunk_resume_v1", 0, "ble-legacy-chunk-resume-v1", EvaluateAt.SESSION)
    val bleSyncOperation = RegisteredFeature("ble_sync_operation_v1", 0, "ble-sync-operation-v1", EvaluateAt.SESSION)
    val entries = listOf(b2, syncHeadPoll, cloudSyncEntry, cloudStorageReset, sync3, bleNoteParts, bleLegacyChunkResume, bleSyncOperation)
}

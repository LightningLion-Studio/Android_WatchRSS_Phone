package com.lightningstudio.watchrss.phone.syncv3

import com.lightningstudio.watchrss.phone.offline.OfflineDownloadState
import com.lightningstudio.watchrss.phone.offline.OfflineItemKey
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Thread-safe reactive tracker for Sync v3 per-item blob uploads.
 *
 * Maps each uploading Sync v3 entity (book / bookmark / article) to its canonical UI card keys
 * (`book:<id>`, `source:<url>`, `article:<id>`) and publishes clamped `0f..1f` upload progress
 * as referenced blobs finish uploading.
 */
internal class SyncV3UploadProgressTracker {
    private data class ItemUpload(
        val cardKeys: Set<String>,
        val referencedCids: Set<String>,
        val completedCids: MutableSet<String> = mutableSetOf(),
        var progress: Float = 0f
    )

    private val lock = Any()
    private val activeItems = linkedMapOf<String, ItemUpload>()
    private val _states = MutableStateFlow<Map<String, OfflineDownloadState.Uploading>>(emptyMap())
    val states: StateFlow<Map<String, OfflineDownloadState.Uploading>> = _states.asStateFlow()

    fun beginItem(itemId: String, cardKeys: Set<String>, referencedCids: Set<String>) {
        val cleanKeys = cardKeys.filterTo(linkedSetOf()) { it.isNotBlank() }
        if (cleanKeys.isEmpty()) return
        synchronized(lock) {
            val previous = activeItems[itemId]
            val carriedCompleted = if (previous != null && referencedCids.isNotEmpty()) {
                previous.completedCids.filterTo(mutableSetOf()) { it in referencedCids }
            } else {
                mutableSetOf()
            }
            val initialProgress = if (referencedCids.isEmpty()) {
                0f
            } else {
                (carriedCompleted.size.toFloat() / referencedCids.size.toFloat()).coerceIn(0f, 1f)
            }
            activeItems[itemId] = ItemUpload(
                cardKeys = cleanKeys,
                referencedCids = referencedCids,
                completedCids = carriedCompleted,
                progress = initialProgress
            )
            rebuildLocked()
        }
    }

    fun onCidCompleted(cid: String) {
        if (cid.isBlank()) return
        synchronized(lock) {
            var changed = false
            for (item in activeItems.values) {
                if (cid in item.referencedCids && item.completedCids.add(cid)) {
                    item.progress = (item.completedCids.size.toFloat() / item.referencedCids.size.toFloat())
                        .coerceIn(0f, 1f)
                    changed = true
                }
            }
            if (changed) {
                rebuildLocked()
            }
        }
    }

    fun clearItem(itemId: String) {
        synchronized(lock) {
            if (activeItems.remove(itemId) != null) {
                rebuildLocked()
            }
        }
    }

    fun clearItems(itemIds: Collection<String>) {
        if (itemIds.isEmpty()) return
        synchronized(lock) {
            var removed = false
            for (id in itemIds) {
                if (activeItems.remove(id) != null) {
                    removed = true
                }
            }
            if (removed) {
                rebuildLocked()
            }
        }
    }

    fun clearAll() {
        synchronized(lock) {
            if (activeItems.isNotEmpty()) {
                activeItems.clear()
                _states.value = emptyMap()
            }
        }
    }

    private fun rebuildLocked() {
        if (activeItems.isEmpty()) {
            _states.value = emptyMap()
            return
        }
        val next = linkedMapOf<String, OfflineDownloadState.Uploading>()
        for (item in activeItems.values) {
            val progress = item.progress.coerceIn(0f, 1f)
            for (key in item.cardKeys) {
                val existing = next[key]
                next[key] = if (existing != null) {
                    OfflineDownloadState.Uploading(minOf(existing.progress, progress))
                } else {
                    OfflineDownloadState.Uploading(progress)
                }
            }
        }
        _states.value = next
    }
}

internal fun syncV3UploadItemId(key: SyncV3EntityKey): String = "${key.type}:${key.id}"

internal fun defaultSyncV3UploadCardKeys(intent: SyncV3Intent): Set<String> {
    if (intent.entity.deleted) return emptySet()
    val payload = intent.entity.payload
    return when (intent.entity.key.type) {
        "book" -> buildSet {
            val bookId = payload.stringOrNull("bookId")?.takeIf(String::isNotBlank) ?: intent.entity.key.id
            if (bookId.isNotBlank()) {
                add(OfflineItemKey.book(bookId))
            }
            val sourceUrl = payload.stringOrNull("sourceUrl")?.takeIf(String::isNotBlank)
            if (sourceUrl != null) {
                add(OfflineItemKey.source(sourceUrl))
            } else if (bookId.isNotBlank()) {
                add(OfflineItemKey.source("watchrss://book/$bookId"))
            }
        }
        "bookmark" -> buildSet {
            val articleId = payload.stringOrNull("articleId")?.takeIf(String::isNotBlank)
                ?: payload.stringOrNull("itemId")?.takeIf(String::isNotBlank)
            if (articleId != null) {
                add(OfflineItemKey.article(articleId))
            }
        }
        "article" -> buildSet {
            val articleId = payload.stringOrNull("articleId")?.takeIf(String::isNotBlank)
                ?: intent.entity.key.id
            if (articleId.isNotBlank()) {
                add(OfflineItemKey.article(articleId))
            }
        }
        else -> emptySet()
    }
}

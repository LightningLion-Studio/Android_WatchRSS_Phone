package com.lightningstudio.watchrss.phone.syncv3

import org.json.JSONArray
import org.json.JSONObject

/** Top-level fields whose meaning the phone understands. An absent known field stays absent. */
internal object SyncV3Payload {
    private val common = setOf("deleted", "deletedAtMs")
    private val fields = mapOf(
        "book" to setOf("bookId", "title", "sourceUrl", "fingerprint", "chapterCount", "kind", "catalogPageSize",
            "addedAtMs", "updatedAtMs", "instanceId", "lifecycle", "bodyFormat", "sourceHash", "plainTotalBytes",
            "bodyManifestCid", "catalogCid", "coverCid", "legacyBody"),
        "book_progress" to setOf("bookId", "currentOffsetBytes", "currentOrdinal", "currentProgressMicros",
            "cursorHlc", "readMaxOrdinal", "readMaxHlc", "extraRead", "unreadExceptions", "starredOrdinals",
            "deletedOrdinals", "ordinalStamps", "readRanges"),
        "channel" to setOf("channelId", "url", "canonicalUrl", "title", "description", "siteUrl", "iconUrl",
            "pinned", "sortOrder", "addedAtMs", "updatedAtMs", "useOriginalContent", "continuePlaybackInBackground", "kind"),
        "channel_cursor" to setOf("channelId", "readCursorTimeMs", "readCursorHlc", "itemStamps", "extraReadItemIds",
            "unreadExceptionItemIds", "privateHistoryHeadCid"),
        "bookmark" to setOf("bookmarkId", "channelId", "itemId", "articleId", "title", "url", "publishedAtMs",
            "updatedHlc", "savedAtMs", "starred", "readLater", "independent", "read", "highlights",
            "deletedHighlightIds", "bodyManifestCid"),
        "folder" to setOf("folderId", "name", "sortOrder", "createdAtMs", "updatedAtMs"),
        "note" to setOf("noteId", "folderId", "title", "pinned", "createdAtMs", "updatedAtMs", "contentSha256",
            "contentCid", "contentBytes", "bodyManifestCid", "attachments", "excerpt", "conflictOfNoteId")
    )

    fun supports(type: String) = type in fields

    fun overlay(type: String, next: JSONObject, remote: JSONObject?, base: JSONObject?, hlc: String): JSONObject {
        if (next.optBoolean("deleted")) return compactTombstone(type, next, hlc)
        val known = fields.getValue(type)
        val result = JSONObject()
        for (key in next.keys()) {
            if (key in known || key in common) result.put(key, next.get(key))
        }
        for (source in listOfNotNull(remote, base)) {
            if (source.optBoolean("deleted")) continue
            for (key in source.keys()) {
                if (key in known || key in common || result.has(key)) continue
                val value = source.get(key)
                result.put(key, when (value) {
                    is JSONObject -> value.copyJson()
                    is JSONArray -> JSONArray(value.toString())
                    else -> value
                })
            }
        }
        return result
    }
}

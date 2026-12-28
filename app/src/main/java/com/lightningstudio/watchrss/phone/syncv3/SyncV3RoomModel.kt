package com.lightningstudio.watchrss.phone.syncv3

import com.lightningstudio.watchrss.phone.cloud.CloudRssSourceIdentity
import com.lightningstudio.watchrss.phone.data.book.BookReadingSchema
import com.lightningstudio.watchrss.phone.data.book.BookSync
import com.lightningstudio.watchrss.phone.data.book.SMALL_BOOK_JSON
import com.lightningstudio.watchrss.phone.data.book.readStoredBookJson
import com.lightningstudio.watchrss.phone.data.db.PhoneCompanionDatabase
import com.lightningstudio.watchrss.phone.data.model.ImportedContentIds
import com.lightningstudio.watchrss.phone.data.note.MarkdownNoteCodec
import com.lightningstudio.watchrss.phone.data.note.NoteAssetFiles
import com.lightningstudio.watchrss.phone.data.note.noteAncestorPrefix
import com.lightningstudio.watchrss.phone.data.note.recoverNoteMark
import com.lightningstudio.watchrss.phone.syncv2.SyncV2NoteAssetNames
import com.lightningstudio.watchrss.phone.syncv2.SyncV2PhoneApply
import com.lightningstudio.watchrss.phone.syncv2.SyncV2PhoneProduct
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

internal class SyncV3HlcClock(
    private val device: String,
    initialLastHlc: String = "",
    initialServerClockOffsetMs: Long = 0L,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val onPersist: (lastHlc: String, serverClockOffsetMs: Long) -> Unit = { _, _ -> }
) {
    private var lastMs: Long = 0L
    private var lastCounter: Int = 0
    private var hasLast: Boolean = false
    var serverClockOffsetMs: Long = initialServerClockOffsetMs
        private set

    init {
        parse(initialLastHlc)?.let { (ms, counter) ->
            lastMs = ms
            lastCounter = counter
            hasLast = true
        }
    }

    @Synchronized
    fun lastHlc(): String = if (!hasLast) "" else format(lastMs, lastCounter, device)

    @Synchronized
    fun setServerClockOffsetMs(offsetMs: Long) {
        serverClockOffsetMs = offsetMs
        onPersist(lastHlc(), serverClockOffsetMs)
    }

    @Synchronized
    fun observeServerTime(serverTimeMs: Long, nowMs: Long = nowMillis()) {
        if (serverTimeMs <= 0L) return
        setServerClockOffsetMs(serverTimeMs - nowMs)
    }

    @Synchronized
    fun next(nowMs: Long = nowMillis()): String {
        val adjusted = (nowMs + serverClockOffsetMs).coerceIn(0L, MAX_HLC_MS)
        if (!hasLast || adjusted > lastMs || lastMs > adjusted + MAX_FUTURE_DRIFT_MS) {
            lastMs = adjusted
            lastCounter = 0
            hasLast = true
        } else {
            if (lastCounter >= MAX_COUNTER) {
                lastMs = (lastMs + 1L).coerceAtMost(MAX_HLC_MS)
                lastCounter = 0
            } else {
                lastCounter += 1
            }
        }
        val generated = format(lastMs, lastCounter, device)
        onPersist(generated, serverClockOffsetMs)
        return generated
    }

    @Synchronized
    fun isExcessivelyFuture(hlc: String, nowMs: Long = nowMillis()): Boolean {
        val (ms, _) = parse(hlc) ?: return true
        val adjusted = (nowMs + serverClockOffsetMs).coerceIn(0L, MAX_HLC_MS)
        return ms > adjusted + MAX_FUTURE_DRIFT_MS
    }

    @Synchronized
    fun observeRemote(remoteHlc: String, nowMs: Long = nowMillis()): Boolean {
        val (remoteMs, remoteCounter) = parse(remoteHlc) ?: return false
        val adjustedNow = (nowMs + serverClockOffsetMs).coerceIn(0L, MAX_HLC_MS)
        if (remoteMs > adjustedNow + MAX_FUTURE_DRIFT_MS) return false
        val clampedCounter = remoteCounter.coerceIn(0, MAX_COUNTER)
        if (!hasLast || remoteMs > lastMs || (remoteMs == lastMs && clampedCounter > lastCounter)) {
            lastMs = remoteMs
            lastCounter = clampedCounter
            hasLast = true
            onPersist(format(lastMs, lastCounter, device), serverClockOffsetMs)
            return true
        }
        return false
    }

    companion object {
        internal const val MAX_HLC_MS = 9_999_999_999_999L
        internal const val MAX_COUNTER = 0xFFFF
        internal const val MAX_FUTURE_DRIFT_MS = 24L * 60L * 60L * 1000L

        fun format(ms: Long, counter: Int, device: String): String =
            String.format(Locale.ROOT, "%013d-%04x-%s", ms.coerceIn(0L, MAX_HLC_MS), counter.coerceIn(0, MAX_COUNTER), device)

        fun parse(hlc: String): Pair<Long, Int>? {
            if (hlc.length < 19 || hlc[13] != '-' || hlc[18] != '-') return null
            val msText = hlc.substring(0, 13)
            if (!msText.all { it in '0'..'9' }) return null
            val ms = msText.toLongOrNull() ?: return null
            val counterText = hlc.substring(14, 18)
            if (!counterText.all { it in '0'..'9' || it in 'a'..'f' }) return null
            val counter = counterText.toIntOrNull(16) ?: return null
            return ms to counter
        }
    }
}

internal class SyncV3RoomModel(
    private val room: PhoneCompanionDatabase, private val keys: SyncV3Keys, private val device: String
) {
    private val db get() = room.openHelper.writableDatabase
    private val projection = SyncV3PhoneProjection(room, device)
    var sparseBookmarkPending: Boolean = false
    var naturalIdPending: Boolean = false
        private set
    private fun hlc(at: Long) = String.format(Locale.ROOT, "%013d-0000-%s", at.coerceIn(0, 9_999_999_999_999), device)
    private fun at(value: JSONObject, vararg names: String) = names.maxOf { value.optLong(it) }

    fun capture(
        known: Map<SyncV3EntityKey, SyncV3Entity>, only: SyncV3EntityKey? = null,
        fence: SyncV2PhoneProduct.V3FenceHead? = null
    ): List<SyncV3Intent> = capture(known, only?.let(::setOf), fence)

    fun capture(
        known: Map<SyncV3EntityKey, SyncV3Entity>, onlyKeys: Set<SyncV3EntityKey>?,
        fence: SyncV2PhoneProduct.V3FenceHead? = null
    ): List<SyncV3Intent> = buildList {
        if (onlyKeys != null && onlyKeys.isEmpty()) return@buildList
        if (onlyKeys == null) naturalIdPending = false
        fun naturalId(type: String, value: String): String? {
            keys.naturalId(type, value)?.let { return it }
            if (fence != null) throw SyncV3Error("natural_id_unavailable")
            naturalIdPending = true
            return null
        }
        fun wants(vararg types: String) = onlyKeys == null || onlyKeys.any { it.type in types }
        fun selected(table: String, columns: String, idColumn: String, vararg types: String): List<JSONObject> =
            if (onlyKeys == null) db.v3Rows("SELECT $columns FROM $table")
            else {
                val ids = onlyKeys.asSequence().filter { it.type in types }.map { it.id }.distinct().toList()
                if (ids.isEmpty()) emptyList()
                else ids.chunked(500).flatMap { batch ->
                    val placeholders = batch.joinToString(",") { "?" }
                    db.v3Rows("SELECT $columns FROM $table WHERE $idColumn IN ($placeholders)", *batch.toTypedArray())
                }
            }
        val bookUrls = mutableSetOf<String>()
        val channels = mutableMapOf<String, SyncV3Intent>()
        val knownBookmarks = known.values.filter { it.key.type == "bookmark" }
        val aliases = buildMap<Pair<String?, String>, SyncV3Entity> {
            for (entry in knownBookmarks) {
                val channel = entry.payload.stringOrNull("channelId")
                entry.payload.stringOrNull("itemId")?.let { put(channel to it, entry) }
            }
            for (entry in knownBookmarks) {
                val channel = entry.payload.stringOrNull("channelId")
                entry.payload.stringOrNull("articleId")?.let { put(channel to it, entry) }
            }
        }
        val knownChannels = known.values.filter { it.key.type == "channel" }.associateBy {
            it.payload.stringOrNull("canonicalUrl") ?: url(it.payload)?.let { source ->
                runCatching { CloudRssSourceIdentity.canonicalUrl(source) }.getOrNull()
            }
        }
        val deferredSources = mutableSetOf<String>()
        fun add(type: String, id: String, clock: Long, payload: JSONObject, token: JSONObject = payload,
                noteBase: JSONObject? = null): SyncV3Intent {
            val key = SyncV3EntityKey(type, id)
            val deleted = payload.flag("deleted")
            val projected = SyncV3Payload.overlay(type, payload, known[key]?.payload, null, hlc(clock))
            val intent = SyncV3Intent(SyncV3Entity(key, known[key]?.version ?: "0", hlc(clock), projected, deleted),
                known[key]?.version ?: "0", localToken = v3Cid(jsonBytes(token)),
                noteBase = noteBase)
            if (onlyKeys == null || key in onlyKeys) add(intent)
            return intent
        }
        if (onlyKeys != null && wants("channel", "channel_cursor", "bookmark")) {
            bookUrls.addAll(db.v3Rows("SELECT sourceUrl FROM imported_books WHERE sourceUrl IS NOT NULL").map { it.getString("sourceUrl") })
        }
        if (wants("book", "book_progress")) for (header in selected("imported_books",
            "bookId,packageSha256,packageBytes,sourceUrl,$SMALL_BOOK_JSON", "bookId", "book", "book_progress")) {
            val id = header.getString("bookId")
            val row = JSONObject(readStoredBookJson({ sql, args -> db.query(sql, args) }, id, header.getString("stateJson")))
            val source = url(row) ?: "watchrss://book/$id"
            bookUrls.add(source)
            val prior = known[SyncV3EntityKey("book", id)]?.payload
            val hash = header.optString("packageSha256")
            val usePrior = hash.isEmpty() || hash == prior?.stringOrNull("sourceHash")
            val payload = (if (usePrior) prior?.copyJson() else null) ?: JSONObject()
            payload.put("bookId", id).put("title", row.optString("title")).put("sourceUrl", source)
                .put("fingerprint", row.optString("fingerprint")).put("chapterCount", row.getInt("chapterCount"))
                .put("kind", row.optString("kind", "txt")).put("catalogPageSize", 100)
                .put("addedAtMs", prior?.optLong("addedAtMs") ?: row.optLong("updatedAt"))
                .put("updatedAtMs", row.optLong("updatedAt")).put("deletedAtMs", row.optLong("deletedAt"))
                .put("deleted", row.flag("deleted")).put("bodyFormat", "watchrss-book-jsonl.v1")
            row.stringOrNull("instanceId")?.let { payload.put("instanceId", it) }
            row.optJSONObject("lifecycle")?.let { payload.put("lifecycle", it) }
            if (!usePrior) payload.put("sourceHash", hash).put("plainTotalBytes", header.getLong("packageBytes"))
            val token = payload.copyJson().apply {
                for (name in listOf("legacyBody", "sourceHash", "plainTotalBytes", "bodyManifestCid", "catalogCid", "coverCid")) remove(name)
            }.put("packageHash", hash)
            add("book", id, at(row, "updatedAt", "deletedAt"), payload, token)
            if (wants("book_progress") && !row.flag("deleted") && known[SyncV3EntityKey("book", id)]?.deleted != true) {
                val base = known[SyncV3EntityKey("book_progress", id)]?.payload
                val progress = projection.bookProgress(row, base)
                if (progress != null) add("book_progress", id, stampTime(progress.hlc), progress.payload)
            }
        }
        if (wants("channel", "channel_cursor", "bookmark")) for (row in db.v3Rows("SELECT * FROM phone_rss_sources")) {
            val source = row.getString("url")
            if (source in bookUrls || ImportedContentIds.isImportedContentUrl(source) || source.startsWith("watchrss://book/")) continue
            val canonical = runCatching { CloudRssSourceIdentity.canonicalUrl(source) }.getOrNull() ?: continue
            val id = knownChannels[canonical]?.key?.id ?: naturalId("channel", canonical)
            if (id == null) {
                deferredSources.add(source)
                continue
            }
            val prior = known[SyncV3EntityKey("channel", id)]?.payload
            val payload = (prior?.copyJson() ?: JSONObject()).put("channelId", id).put("url", source)
                .put("canonicalUrl", canonical).put("title", row.getString("title"))
                .put("description", row.getString("description")).put("siteUrl", row.opt("siteUrl"))
                .put("iconUrl", row.opt("imageUrl")).put("pinned", row.flag("isPinned"))
                .put("sortOrder", row.getLong("sortOrder")).put("addedAtMs", row.getLong("createdAt"))
                .put("updatedAtMs", row.getLong("updatedAt")).put("deletedAtMs", row.getLong("deletedAt"))
                .put("deleted", row.flag("deleted")).put("useOriginalContent", row.flag("useOriginalContent"))
                .put("continuePlaybackInBackground", row.flag("continuePlaybackInBackground"))
            if (!payload.has("kind")) payload.put("kind", "encrypted_private")
            channels[source] = add("channel", id, at(row, "updatedAt", "deletedAt"), payload)
        }
        val detached = if (fence == null) emptyMap() else {
            val bySource = buildMap {
                for ((url, channel) in channels) {
                    if (channel.entity.deleted) continue
                    val id = channel.entity.key.id
                    val canonical = channel.entity.payload.getString("canonicalUrl")
                    put(v3Cid(canonical.toByteArray(Charsets.UTF_8)), id)
                    fence.sourceIds[url]?.takeIf(String::isNotBlank)?.let { put(it, id) }
                }
            }
            fence.detachedRssState.filterNot { it.flag("deleted") }
                .mapNotNull { row -> bySource[row.getString("sourceId")]?.let { it to row } }
                .groupBy({ it.first }, { it.second })
        }
        val detachedSaves = linkedMapOf<Pair<String, String>, JSONObject>()
        if (wants("channel_cursor")) for (channel in channels.values.filter {
            !it.entity.deleted && known[it.entity.key]?.deleted != true &&
                (onlyKeys == null || SyncV3EntityKey("channel_cursor", it.entity.key.id) in onlyKeys)
        }) {
            val id = channel.entity.key.id
            val url = channel.entity.payload.getString("url")
            val prior = known[SyncV3EntityKey("channel_cursor", id)]
            val sparse = detached[id].orEmpty()
            val state = cursorProjection(id, url, prior, sparse)
            for (row in sparse) {
                val starred = row.flag("favoriteSaved")
                val later = row.flag("watchLaterSaved")
                val independent = row.flag("independentSaved")
                if (!(starred || later || independent)) continue
                val item = row.getString("articleIdHash")
                detachedSaves[id to item] = row
            }
            if (state != null) add("channel_cursor", id, state.first, state.second)
        }
        val candidates = linkedSetOf<String>()
        if (wants("bookmark")) {
            val requestedBookmarks = onlyKeys?.filter { it.type == "bookmark" }
            val knownIds = requestedBookmarks?.mapNotNull { known[it]?.payload?.stringOrNull("articleId") }
            if (requestedBookmarks != null && knownIds != null && knownIds.size == requestedBookmarks.size) {
                candidates.addAll(knownIds)
            } else {
                var after = ""
                do {
                    val batch = projection.bookmarkIds(after)
                    candidates.addAll(batch)
                    after = batch.lastOrNull() ?: break
                } while (true)
                if (onlyKeys == null) candidates.addAll(knownBookmarks.mapNotNull { it.payload.stringOrNull("articleId") })
            }
        }
        for (articleId in candidates) {
            val row = db.v3Rows("""SELECT articleId,url,title,rssSourceUrl,importedAt,updatedAt,isRead,
                favoriteSaved,favoriteChangedAt,watchLaterSaved,watchLaterChangedAt,
                independentSaved,independentChangedAt,deleted,deletedAt FROM phone_articles
                WHERE articleId=? AND NOT EXISTS(SELECT 1 FROM imported_book_chapters WHERE articleId=?)""",
                articleId, articleId).singleOrNull() ?: continue
            if (row.optString("url").isBlank() || ImportedContentIds.isImportedContentUrl(row.getString("url"))) continue
            val channel = channels[row.stringOrNull("rssSourceUrl")]?.entity
            if (channel?.deleted == true || channel?.let { known[it.key]?.deleted } == true) continue
            val channelId = channel?.key?.id
            val prior = aliases[channelId to articleId] ?: if (channelId != null && aliases.isNotEmpty())
                aliases[channelId to v3Cid(articleId.toByteArray(Charsets.UTF_8))] else null
            // V2 can hold an independently saved article and a separate hash-only
            // RSS state for the same page. Fold the latter into the full record.
            if (channel != null && detachedSaves.isNotEmpty()) {
                val sparse = detachedSaves.remove(channel.key.id to v3Cid(articleId.toByteArray(Charsets.UTF_8)))
                if (sparse != null) for (name in listOf("favorite", "watchLater", "independent")) {
                    val changed = name + "ChangedAt"
                    val saved = name + "Saved"
                    if (sparse.has(saved) && (sparse.optLong(changed) > row.optLong(changed) ||
                        (sparse.optLong(changed) == row.optLong(changed) && sparse.flag(saved)))) {
                        row.put(saved, sparse.flag(saved)).put(changed, sparse.optLong(changed))
                    }
                }
            }
            val itemId = prior?.payload?.stringOrNull("itemId") ?: articleId
            // Never derive a standalone ID for a subscription waiting on its root.
            if (prior == null && row.stringOrNull("rssSourceUrl") in deferredSources) continue
            val id = prior?.key?.id ?: naturalId("bookmark", (channel?.key?.id ?: "") + "\n" + itemId) ?: continue
            val clock = at(row, "favoriteChangedAt", "watchLaterChangedAt", "independentChangedAt", "deletedAt")
            val starred = row.flag("favoriteSaved")
            val later = row.flag("watchLaterSaved")
            val independent = row.flag("independentSaved")
            val deleted = row.flag("deleted") || !(starred || later || independent)
            if (fence != null && deleted) continue
            val payload = (prior?.payload?.copyJson() ?: JSONObject()).put("bookmarkId", id)
                .put("channelId", channel?.key?.id ?: prior?.payload?.stringOrNull("channelId") ?: JSONObject.NULL)
                .put("itemId", itemId).put("articleId", articleId).put("title", row.getString("title"))
                .put("url", row.getString("url")).put("publishedAtMs", published(row))
                .put("updatedHlc", hlc(clock)).put("savedAtMs", clock)
                .put("starred", starred).put("readLater", later).put("independent", independent)
                .put("read", row.flag("isRead")).put("deleted", deleted).put("deletedAtMs", if (deleted) clock else 0)
            if (!payload.has("highlights")) payload.put("highlights", JSONArray()).put("deletedHighlightIds", JSONArray())
            add("bookmark", id, clock, payload)
        }
        for ((identity, row) in detachedSaves) {
            val (id, item) = identity
            val starred = row.flag("favoriteSaved")
            val later = row.flag("watchLaterSaved")
            val independent = row.flag("independentSaved")
            val bookmark = naturalId("bookmark", "$id\n$item") ?: continue
            val clock = at(row, "favoriteChangedAt", "watchLaterChangedAt", "independentChangedAt")
            add("bookmark", bookmark, clock, JSONObject().put("bookmarkId", bookmark)
                .put("channelId", id).put("itemId", item).put("updatedHlc", hlc(clock)).put("savedAtMs", clock)
                .put("starred", starred).put("readLater", later).put("independent", independent)
                .put("read", row.flag("isRead")).put("highlights", JSONArray()).put("deletedHighlightIds", JSONArray()))
        }
        if (wants("folder")) for (row in selected("note_folders", "*", "folderId", "folder")) {
            val id = row.getString("folderId")
            val updatedAt = row.getLong("updatedAt")
            val prior = known[SyncV3EntityKey("folder", id)]?.payload
            // The local folder schema stores only its last update time.
            add("folder", id, at(row, "updatedAt", "deletedAt"), JSONObject().put("folderId", id)
                .put("name", row.getString("name")).put("sortOrder", row.getLong("sortOrder"))
                .put("createdAtMs", prior?.optLong("createdAtMs", updatedAt) ?: updatedAt)
                .put("updatedAtMs", updatedAt).put("deletedAtMs", row.getLong("deletedAt"))
                .put("deleted", row.flag("deleted")))
        }
        // Query note metadata only. Read large Markdown by id outside the Room write transaction.
        if (wants("note")) for (row in selected("notes",
            "noteId,folderId,title,pinned,createdAt,updatedAt,deleted,deletedAt,contentHash,baseContentHash", "noteId", "note")) {
            val id = row.getString("noteId")
            val prior = known[SyncV3EntityKey("note", id)]?.payload
            val payload = (prior?.copyJson() ?: JSONObject()).put("noteId", id)
                .put("folderId", row.opt("folderId")).put("title", row.getString("title")).put("pinned", row.flag("pinned"))
                .put("createdAtMs", row.getLong("createdAt")).put("updatedAtMs", row.getLong("updatedAt"))
                .put("deletedAtMs", row.getLong("deletedAt")).put("deleted", row.flag("deleted"))
            // Keep the existing local token stable. A first CAS can race a cloud insert
            // even when the bootstrap snapshot did not yet contain this note.
            val ancestor = row.remove("baseContentHash") as? String
            val base = prior ?: ancestor?.takeIf { it.isNotEmpty() && it != row.stringOrNull("contentHash") }
                ?.let { JSONObject().put("contentSha256", it) }
            add("note", id, at(row, "updatedAt", "deletedAt"), payload, row, base)
        }
    }

    private fun rssRows(url: String) = db.v3Rows("""SELECT articleId,importedAt,updatedAt,isRead,readingPositionChangedAt
        FROM phone_articles a WHERE rssSourceUrl=? AND (isRead=1 OR readingPositionChangedAt>0)
        AND NOT EXISTS(SELECT 1 FROM imported_book_chapters c WHERE c.articleId=a.articleId)""", url)

    fun newerNoteMetadata(id: String, remote: JSONObject): JSONObject? {
        if (!remote.has("updatedAtMs")) return null
        val row = db.v3Rows("""SELECT updatedAt,deletedAt,deleted,contentHash,title,folderId,pinned
            FROM notes WHERE noteId=?""", id).singleOrNull() ?: return null
        if (at(row, "updatedAt", "deletedAt") <= remote.optLong("updatedAtMs")) return null
        return row.takeIf {
            row.flag("deleted") || row.flag("pinned") != remote.flag("pinned") ||
                row.stringOrNull("folderId") != remote.stringOrNull("folderId") ||
                row.optString("title") != remote.optString("title")
        }
    }

    fun unsyncedNote(id: String): JSONObject? = db.v3Rows(
        "SELECT contentHash,baseContentHash FROM notes WHERE noteId=? AND deleted=0 AND contentHash IS NOT baseContentHash", id
    ).singleOrNull()

    fun noteMarkdown(id: String): String {
        val row = db.v3Rows("SELECT contentHash FROM notes WHERE noteId=?", id).singleOrNull()
            ?: throw NoSuchElementException("Note not found: $id")
        val text = NoteAssetFiles.readChunkedText(db, "notes", "noteId", id, "markdown")
        return recoverNoteMark(text, row.getString("contentHash"))
    }

    private fun cursorProjection(
        id: String, source: String, prior: SyncV3Entity?, detached: List<JSONObject>
    ): Pair<Long, JSONObject>? {
        val rows = rssRows(source)
        if (rows.isEmpty() && detached.none { it.flag("isRead") || it.optLong("readingPositionChangedAt") > 0 } && prior == null) {
            return null
        }
        val old = prior?.payload
        var floor = old?.optLong("readCursorTimeMs") ?: 0
        val floorHlc = old?.optString("readCursorHlc") ?: hlc(0)
        var latest = prior?.hlc?.let(::stampTime) ?: 0L
        val stamps = old?.optJSONObject("itemStamps")?.copyJson() ?: JSONObject()
        val unread = old?.optJSONArray("unreadExceptionItemIds")?.strings().orEmpty().toMutableSet()
        val extra = old?.optJSONArray("extraReadItemIds")?.strings().orEmpty().toMutableSet()
        for (row in rows + detached) {
            val item = row.stringOrNull("articleId")?.let { raw ->
                if (stamps.has(raw) || stamps.length() == 0) raw
                else v3Cid(raw.toByteArray(Charsets.UTF_8)).takeIf(stamps::has) ?: raw
            } ?: row.getString("articleIdHash")
            val time = published(row)
            val stamp = stamps.optJSONObject(item)?.optJSONObject("read")?.optString("hlc") ?: floorHlc
            val read = row.flag("isRead")
            val clock = row.optLong("readingPositionChangedAt").takeIf { it > 0 }
                ?: if (read) maxOf(1, row.optLong("updatedAt")) else 0
            if (clock <= stampTime(stamp)) continue
            latest = maxOf(latest, clock)
            unread.remove(item)
            val wasRead = extra.remove(item)
            // Preserve a correction to an older read through a CAS retry.
            if (!read && floor == 0L && wasRead) {
                stamps.put(item, JSONObject().put("read", JSONObject().put("hlc", hlc(clock)).put("v", 0)))
            } else if (read == (time > 0 && time <= floor)) stamps.remove(item)
            else {
                (if (read) extra else unread).add(item)
                stamps.put(item, JSONObject().put("read", JSONObject().put("hlc", hlc(clock)).put("v", if (read) 1 else 0)))
            }
        }
        if (extra.size > 256) {
            val times = rows.associate { it.getString("articleId") to published(it) }
            val ordered = extra.filter { (times[it] ?: 0) > floor }.sortedBy { times.getValue(it) }
            val advance = extra.size - 256
            if (ordered.size < advance) throw SyncV3Error("client_item_time_unavailable")
            val oldFloor = floor
            floor = times.getValue(ordered[advance - 1])
            // rssRows omits untouched unread entries. Moving the read cursor past
            // them is safe only when every newly covered gap can be represented.
            db.query("""SELECT articleId FROM phone_articles a WHERE rssSourceUrl=? AND isRead=0 AND deleted=0
                AND COALESCE(NULLIF(importedAt,0),updatedAt)>?
                AND COALESCE(NULLIF(importedAt,0),updatedAt)<=?
                AND NOT EXISTS(SELECT 1 FROM imported_book_chapters c WHERE c.articleId=a.articleId)""",
                arrayOf<Any>(source, oldFloor, floor)).use { gaps ->
                while (gaps.moveToNext()) {
                    val item = gaps.getString(0)
                    if (item in extra || !unread.add(item)) continue
                    if (unread.size > 256) throw SyncV3Error("client_state_limit")
                    stamps.put(item, JSONObject().put("read", JSONObject().put("hlc", hlc(latest)).put("v", 0)))
                }
            }
            for (item in ordered.takeWhile { times.getValue(it) <= floor }) {
                extra.remove(item)
                stamps.remove(item)
            }
        }
        if (unread.size > 256 || extra.size > 256) throw SyncV3Error("client_state_limit")
        val payload = JSONObject().put("channelId", id).put("readCursorTimeMs", floor)
            .put("readCursorHlc", if (floor != old?.optLong("readCursorTimeMs") && floor > 0) hlc(latest) else floorHlc)
            .put("itemStamps", stamps).put("extraReadItemIds", JSONArray(extra.sorted()))
            .put("unreadExceptionItemIds", JSONArray(unread.sorted()))
            .put("privateHistoryHeadCid", old?.opt("privateHistoryHeadCid") ?: JSONObject.NULL)
        // A nearly full legacy cursor can overflow on the next read. Only remove
        // known, non-exception votes exactly matching the default value and HLC.
        if (old != null && floor == 0L && stamps.length() > 0 &&
            jsonBytes(SyncV3Payload.overlay("channel_cursor", payload, old, null, hlc(latest))).size > 16384 - 16) {
            val redundant = stamps.keys().asSequence().filter { item ->
                val entry = stamps.optJSONObject(item) ?: return@filter false
                val vote = entry.optJSONObject("read") ?: return@filter false
                item !in extra && item !in unread && entry.length() == 1 && vote.length() == 2 &&
                    vote.opt("hlc") == floorHlc && vote.opt("v") == 0
            }.toList()
            for (batch in redundant.chunked(400)) {
                val placeholders = batch.joinToString(",") { "?" }
                db.query("""SELECT articleId FROM phone_articles a WHERE rssSourceUrl=? AND deleted=0
                    AND articleId IN ($placeholders) AND COALESCE(NULLIF(importedAt,0),updatedAt)>0
                    AND NOT EXISTS(SELECT 1 FROM imported_book_chapters c WHERE c.articleId=a.articleId)""",
                    (listOf(source) + batch).toTypedArray()).use { rows ->
                    while (rows.moveToNext()) stamps.remove(rows.getString(0))
                }
            }
        }
        return latest to payload
    }

    fun itemTimes(known: Collection<SyncV3Entity>, id: String): Map<String, Long> {
        val channel = known.firstOrNull { it.key == SyncV3EntityKey("channel", id) } ?: return emptyMap()
        // Merge may advance the cursor too. Include untouched unread articles.
        val items = url(channel.payload)?.let { source ->
            db.v3Rows("""SELECT articleId,importedAt,updatedAt FROM phone_articles a WHERE rssSourceUrl=? AND deleted=0
                AND NOT EXISTS(SELECT 1 FROM imported_book_chapters c WHERE c.articleId=a.articleId)""", source)
        }.orEmpty().associate { it.getString("articleId") to published(it) }
        return items + known.filter { it.key.type == "bookmark" && it.payload.stringOrNull("channelId") == id }
            .associate { it.payload.optString("itemId") to it.payload.optLong("publishedAtMs") }
    }

    fun ownerDeleted(row: SyncV3Entity, known: Map<SyncV3EntityKey, SyncV3Entity>): Boolean = when (row.key.type) {
        "book_progress" -> known[SyncV3EntityKey("book", row.key.id)]?.deleted == true
        "channel_cursor" -> known[SyncV3EntityKey("channel", row.key.id)]?.deleted == true
        else -> false
    }

    fun ownedBy(child: SyncV3Entity, owner: SyncV3Entity): Boolean = when (owner.key.type) {
        "book" -> child.key == SyncV3EntityKey("book_progress", owner.key.id)
        "channel" -> child.key == SyncV3EntityKey("channel_cursor", owner.key.id)
        "folder" -> child.key.type == "note" && child.payload.stringOrNull("folderId") == owner.key.id
        else -> false
    }

    fun remove(row: SyncV3Entity, known: Map<SyncV3EntityKey, SyncV3Entity>) =
        apply(row.copy(deleted = true), known, emptyMap())

    data class DownloadedAsset(val reference: NoteAssetFiles.Reference) {
        val revision get() = reference.revision
    }

    fun apply(
        entity: SyncV3Entity, known: Map<SyncV3EntityKey, SyncV3Entity>, markdown: Map<String, String>,
        assets: Map<String, DownloadedAsset> = emptyMap()
    ) {
        val p = entity.payload
        val id = entity.key.id
        val previous = known[entity.key]?.payload
        val mark = stampTime(entity.hlc)
        val by = hlcDevice(entity.hlc)
        val writer = SyncV2PhoneApply(db)
        fun upsert(table: String, key: String, fields: JSONObject) = writer.upsert(table, listOf(key), fields)
        when (entity.key.type) {
            "book" -> {
                val old = db.v3Rows("SELECT $SMALL_BOOK_JSON FROM imported_books WHERE bookId=?", id).singleOrNull()
                val state = old?.let { JSONObject(readStoredBookJson({ sql, args -> db.query(sql, args) }, id, it.getString("stateJson"))) }
                    ?: JSONObject()
                if (entity.deleted && state.length() == 0) return
                val source = url(p) ?: url(state) ?: "watchrss://book/$id"
                state.put("bookId", id).put("sourceUrl", source).put("deleted", entity.deleted)
                    .put("deletedAt", if (entity.deleted) mark else 0).put("updatedAt", p.optLong("updatedAtMs", p.optLong("updatedAt", mark)))
                    .put("sourceDeviceId", by)
                if (!entity.deleted) {
                    state.put("title", p.optString("title")).put("chapterCount", p.getInt("chapterCount"))
                        .put("kind", p.optString("kind", "txt")).put("fingerprint", p.optString("fingerprint"))
                    p.stringOrNull("instanceId")?.let { state.put("instanceId", it) }
                    p.optJSONObject("lifecycle")?.let { state.put("lifecycle", it) }
                }
                if (!state.has("deletionClock")) state.put("deletionClock", 0).put("deletedChapters", JSONArray())
                upsert("imported_books", "bookId", JSONObject().put("bookId", id).put("sourceUrl", source)
                    .put("stateJson", state.toString()))
                if (entity.deleted) {
                    BookReadingSchema.install(db)
                    db.execSQL("DELETE FROM imported_book_reading WHERE bookId=?", arrayOf(id))
                    db.execSQL("""UPDATE phone_articles SET deleted=1,deletedAt=? WHERE articleId IN
                        (SELECT articleId FROM imported_book_chapters WHERE bookId=?)""", arrayOf<Any?>(mark, id))
                    db.execSQL("UPDATE phone_rss_sources SET deleted=1,deletedAt=? WHERE url=?", arrayOf<Any?>(mark, source))
                } else {
                    val bookTitle = p.optString("title").ifBlank { state.optString("title", source) }
                    val chapterCount = p.optInt("chapterCount", state.optInt("chapterCount", 0))
                    val kindLabel = if (p.optString("kind", state.optString("kind", "txt")) == "epub") "EPUB 导入" else "TXT 导入"
                    val desc = if (chapterCount > 0) "$kindLabel · $chapterCount 章" else kindLabel
                    val createdAt = p.optLong("addedAtMs", p.optLong("updatedAtMs", mark))
                    val updatedAt = p.optLong("updatedAtMs", p.optLong("updatedAt", mark))
                    upsert("phone_rss_sources", "url", JSONObject().put("url", source)
                        .put("title", bookTitle)
                        .put("description", desc)
                        .put("sourceDeviceId", by)
                        .put("createdAt", createdAt)
                        .put("updatedAt", updatedAt)
                        .put("deleted", false)
                        .put("deletedAt", 0))
                    known[SyncV3EntityKey("book_progress", id)]?.let(::applyBookProgress)
                }
            }
            "book_progress" -> applyBookProgress(entity)
            "channel" -> {
                val source = url(p) ?: url(previous) ?: return
                if (ImportedContentIds.isImportedContentUrl(source)) return
                if (entity.deleted) {
                    db.execSQL("UPDATE phone_rss_sources SET deleted=1,deletedAt=? WHERE url=?", arrayOf<Any?>(mark, source))
                    db.execSQL("""UPDATE phone_articles SET isRead=0,readingProgress=0,readingPositionBytes=0,
                        readingPositionChangedAt=0 WHERE rssSourceUrl=? AND (isRead!=0 OR readingPositionChangedAt!=0)""", arrayOf(source))
                } else {
                    upsert("phone_rss_sources", "url", JSONObject().put("url", source).put("title", p.optString("title"))
                        .put("description", p.optString("description")).put("siteUrl", p.opt("siteUrl") ?: JSONObject.NULL)
                        .put("imageUrl", p.opt("iconUrl") ?: JSONObject.NULL).put("sourceDeviceId", by)
                        .put("createdAt", p.optLong("addedAtMs")).put("updatedAt", mark).put("deleted", false)
                        .put("deletedAt", 0).put("isPinned", p.flag("pinned")).put("sortOrder", p.optLong("sortOrder"))
                        .put("useOriginalContent", p.flag("useOriginalContent"))
                        .put("continuePlaybackInBackground", p.flag("continuePlaybackInBackground")))
                    known[SyncV3EntityKey("channel_cursor", id)]?.let { applyCursor(it, source) }
                }
            }
            "channel_cursor" -> url(known[SyncV3EntityKey("channel", id)]?.payload)?.let { applyCursor(entity, it) }
            "bookmark" -> {
                val article = p.stringOrNull("articleId") ?: previous?.stringOrNull("articleId") ?: p.stringOrNull("itemId") ?: return
                val source = p.stringOrNull("channelId")?.let { known[SyncV3EntityKey("channel", it)]?.payload }
                val fields = JSONObject().put("articleId", article)
                if (!entity.deleted) {
                    val link = p.stringOrNull("url")?.takeIf { it.isNotBlank() }?.takeUnless(ImportedContentIds::isImportedContentUrl) ?: return
                    fields.put("url", link).put("title", p.optString("title")).put("sourceDeviceId", by)
                        .put("rssSourceUrl", url(source) ?: JSONObject.NULL).put("importedAt", p.optLong("publishedAtMs"))
                        .put("isRead", p.flag("read"))
                } else if (db.v3Rows("SELECT articleId FROM phone_articles WHERE articleId=?", article).isEmpty()) return
                for ((local, remote) in listOf("favorite" to "starred", "watchLater" to "readLater", "independent" to "independent")) {
                    fields.put("${local}Saved", !entity.deleted && p.flag(remote)).put("${local}ChangedAt", mark)
                }
                upsert("phone_articles", "articleId", fields)
            }
            "folder" -> {
                upsert("note_folders", "folderId", JSONObject().put("folderId", id).put("name", p.optString("name"))
                    .put("sortOrder", p.optLong("sortOrder")).put("modifiedBy", by).put("updatedAt", mark)
                    .put("deleted", entity.deleted).put("deletedAt", if (entity.deleted) mark else 0))
                if (entity.deleted) db.execSQL("UPDATE notes SET folderId=NULL WHERE folderId=?", arrayOf(id))
            }
            "note" -> {
                val fields = JSONObject().put("noteId", id).put("modifiedBy", by).put("updatedAt", mark)
                    .put("deleted", entity.deleted).put("deletedAt", if (entity.deleted) mark else 0)
                if (!entity.deleted) {
                    val folder = p.stringOrNull("folderId")?.takeUnless { known[SyncV3EntityKey("folder", it)]?.deleted == true }
                    val hash = p.getString("contentSha256")
                    val text = markdown[hash]
                    rememberPreviousBase(id, hash)
                    fields.put("folderId", folder ?: JSONObject.NULL).put("title", p.optString("title"))
                        .put("pinned", p.flag("pinned")).put("createdAt", p.optLong("createdAtMs"))
                    if (text != null) {
                        fields.put("markdown", text).put("plainText", MarkdownNoteCodec.toPlainText(text))
                            .put("baseMarkdown", text).put("baseContentHash", hash).put("contentHash", hash)
                    } else {
                        val existing = db.v3Rows("SELECT contentHash FROM notes WHERE noteId=?", id)
                            .singleOrNull()
                        if (existing != null && existing.stringOrNull("contentHash") == hash) {
                            db.execSQL("UPDATE notes SET baseMarkdown=markdown,baseContentHash=contentHash WHERE noteId=?",
                                arrayOf(id))
                        } else {
                            val excerpt = p.optString("excerpt")
                            fields.put("markdown", "").put("plainText", excerpt).put("baseMarkdown", "")
                                .put("baseContentHash", hash).put("contentHash", hash)
                        }
                    }
                } else if (db.v3Rows("SELECT noteId FROM notes WHERE noteId=?", id).isEmpty()) return
                upsert("notes", "noteId", fields)
                if (!entity.deleted) {
                    applyNoteAttachments(id, p, mark, assets)
                }
            }
        }
    }

    // Called in the same Room transaction as the base change. Keep only the last eight
    // distinct ancestors per note, without reading large Markdown into a cursor window.
    private fun rememberPreviousBase(id: String, nextHash: String) {
        val previous = db.v3Rows("SELECT baseContentHash FROM notes WHERE noteId=? AND deleted=0", id)
            .singleOrNull()?.stringOrNull("baseContentHash") ?: return
        if (previous == nextHash || previous.isEmpty()) return
        val prefix = noteAncestorPrefix(id)
        db.execSQL("INSERT OR REPLACE INTO note_remote_receipts(snapshotHash,noteId) VALUES(?,?)",
            arrayOf(prefix + previous, id))
        db.execSQL("""DELETE FROM note_remote_receipts WHERE rowid IN (
            SELECT rowid FROM note_remote_receipts WHERE snapshotHash GLOB ?
            ORDER BY rowid DESC LIMIT -1 OFFSET 8)""", arrayOf(prefix + "*"))
    }

    fun applyHydratedBody(
        entity: SyncV3Entity,
        markdown: Map<String, String>,
        assets: Map<String, DownloadedAsset> = emptyMap()
    ) {
        if (entity.key.type != "note" || entity.deleted) return
        val id = entity.key.id
        val p = entity.payload
        val mark = stampTime(entity.hlc)
        val hash = p.stringOrNull("contentSha256")
        val text = hash?.let { markdown[it] }
        if (hash != null && text != null) {
            rememberPreviousBase(id, hash)
            val bytes = text.toByteArray()
            val existing = db.v3Rows("SELECT length(CAST(markdown AS BLOB)) AS markdownLength, contentHash FROM notes WHERE noteId=?", id).singleOrNull()
            if (existing != null) {
                if (existing.optLong("markdownLength", 0L) == 0L && existing.stringOrNull("contentHash") == hash) {
                    db.execSQL(
                        """UPDATE notes SET markdown=CAST(? AS TEXT),plainText=CAST(? AS TEXT),
                            baseMarkdown=CAST(? AS TEXT),baseContentHash=?,contentHash=? WHERE noteId=?""",
                        arrayOf(bytes, MarkdownNoteCodec.toPlainText(text).toByteArray(), bytes, hash, hash, id)
                    )
                } else {
                    db.execSQL(
                        "UPDATE notes SET baseMarkdown=CAST(? AS TEXT),baseContentHash=? WHERE noteId=?",
                        arrayOf(bytes, hash, id)
                    )
                }
            }
        }
        applyNoteAttachments(id, p, mark, assets)
    }

    private fun applyNoteAttachments(
        noteId: String,
        payload: JSONObject,
        mark: Long,
        assets: Map<String, DownloadedAsset>
    ) {
        val writer = SyncV2PhoneApply(db)
        for (attachment in payload.optJSONArray("attachments")?.objects().orEmpty()) {
            val key = attachment.getString("assetId")
            val cid = attachment.syncV3AttachmentLocator() ?: continue
            val asset = assets[cid] ?: continue
            require(NoteAssetFiles.isSafe(key))
            if (attachment.getLong("bytes") != asset.revision.bytes) throw SyncV3Error("client_chunk_corrupt")
            if (!db.syncV3MayPublishAsset(key, asset.revision) ||
                NoteAssetFiles.selection(db, key)?.revision?.let { it != asset.revision } == true)
                throw SyncV3Error("client_local_edit_changed")
            // Complete V2 placeholders in place, including aliases for an existing digest.
            val placeholder = db.v3Rows("SELECT assetId FROM note_assets WHERE storageKey=? AND sha256 LIKE 'syncv2:%'", key)
                .singleOrNull()
            if (placeholder != null && SyncV2NoteAssetNames.metadataSource(db) == SyncV2NoteAssetNames.source) {
                SyncV2NoteAssetNames.recordDownload(db, key, asset.revision.sha256, asset.revision.bytes.toInt())
            }
            val knownAsset = db.v3Rows("SELECT assetId,storageKey FROM note_assets WHERE sha256=?", asset.revision.sha256)
                .firstOrNull()
            // The existing unique hash register shares an original between notes.
            // Publish the authenticated content reference under each Markdown locator.
            if (knownAsset == null || knownAsset.getString("storageKey") == key) {
                val assetId = knownAsset?.getString("assetId") ?: placeholder?.getString("assetId")
                    ?: java.util.UUID.nameUUIDFromBytes(key.toByteArray()).toString()
                writer.upsert("note_assets", listOf("assetId"), JSONObject().put("assetId", assetId).put("noteId", noteId)
                    .put("storageKey", key).put("sha256", asset.revision.sha256).put("byteCount", asset.revision.bytes)
                    .put("displayName", attachment.optString("originalFilename")).put("mimeType", attachment.optString("mime"))
                    .put("createdAt", mark).put("isOriginal", true).put("deleted", false))
            }
            NoteAssetFiles.publish(db, key, asset.reference)
        }
    }

    /** V2 may have carried only SHA-256(articleId), before any feed content
     * reached this device. Apply once matching content appears, including after
     * adoption. A subsequent local unread action wins over the old stamp. */
    fun applyLateCursorAliases(known: Map<SyncV3EntityKey, SyncV3Entity>) {
        for (cursor in known.values) {
            if (cursor.key.type != "channel_cursor" || cursor.deleted) continue
            val channel = known[SyncV3EntityKey("channel", cursor.key.id)]?.takeUnless { it.deleted } ?: continue
            val source = url(channel.payload) ?: continue
            val stamps = cursor.payload.optJSONObject("itemStamps") ?: continue
            val hashes = stamps.keys().asSequence().filter { it.length == 64 }.toMutableSet()
            if (hashes.isEmpty()) continue
            // Public IDs can themselves be 64 hex characters. Exact IDs win.
            for (chunk in hashes.chunked(400)) {
                val names = chunk.joinToString(",") { "?" }
                db.query("SELECT articleId FROM phone_articles WHERE rssSourceUrl=? AND articleId IN ($names)",
                    (listOf(source) + chunk).toTypedArray()).use { found ->
                    while (found.moveToNext()) hashes.remove(found.getString(0))
                }
            }
            if (hashes.isEmpty()) continue
            val latest = hashes.maxOf { stampTime(stamps.optJSONObject(it)?.optJSONObject("read")?.optString("hlc").orEmpty()) }
            val matches = mutableListOf<Pair<String, JSONObject>>()
            db.query("""SELECT articleId FROM phone_articles a WHERE rssSourceUrl=? AND deleted=0
                AND readingPositionChangedAt<?
                AND NOT EXISTS(SELECT 1 FROM imported_book_chapters c WHERE c.articleId=a.articleId)""",
                arrayOf<Any>(source, latest)).use { rows ->
                while (rows.moveToNext()) {
                    val id = rows.getString(0)
                    if (stamps.has(id)) continue
                    val hash = v3Cid(id.toByteArray(Charsets.UTF_8))
                    if (hash !in hashes) continue
                    val stamp = stamps.optJSONObject(hash)?.optJSONObject("read") ?: continue
                    matches.add(id to stamp)
                }
            }
            for ((id, stamp) in matches) {
                val at = stampTime(stamp.getString("hlc"))
                db.execSQL("""UPDATE phone_articles SET isRead=?,readingPositionChangedAt=?
                    WHERE articleId=? AND rssSourceUrl=? AND readingPositionChangedAt<?""",
                    arrayOf<Any>(stamp.getInt("v"), at, id, source, at))
            }
        }
    }

    private fun applyCursor(entity: SyncV3Entity, source: String) {
        val value = entity.payload
        val floor = value.optLong("readCursorTimeMs")
        val floorClock = stampTime(value.optString("readCursorHlc"))
        if (!entity.deleted && floor > 0) {
            db.execSQL("""UPDATE phone_articles SET isRead=1,readingPositionChangedAt=?
                WHERE rssSourceUrl=? AND COALESCE(NULLIF(importedAt,0), updatedAt)>0
                AND COALESCE(NULLIF(importedAt,0), updatedAt)<=?
                AND readingPositionChangedAt<?""", arrayOf<Any?>(floorClock, source, floor, floorClock))
        }
        val stamps = value.optJSONObject("itemStamps") ?: return
        for (item in stamps.keys()) {
            val stamp = stamps.getJSONObject(item).optJSONObject("read") ?: continue
            val at = stampTime(stamp.getString("hlc"))
            db.execSQL("""UPDATE phone_articles SET isRead=?,readingPositionChangedAt=?
                WHERE rssSourceUrl=? AND readingPositionChangedAt<=? AND articleId=?""",
                arrayOf<Any?>(stamp.getInt("v"), at, source, maxOf(at, floorClock), item))
        }
    }

    private fun hlcDevice(hlc: String): String =
        if (hlc.length > 19 && hlc[13] == '-' && hlc[18] == '-') hlc.substring(19) else ""

    private fun applyBookProgress(entity: SyncV3Entity) {
        BookReadingSchema.install(db)
        val id = entity.key.id
        if (entity.deleted) {
            db.execSQL("DELETE FROM imported_book_reading WHERE bookId=?", arrayOf(id))
            return
        }
        val row = db.v3Rows("SELECT $SMALL_BOOK_JSON FROM imported_books WHERE bookId=?", id).singleOrNull() ?: return
        val book = JSONObject(readStoredBookJson({ sql, args -> db.query(sql, args) }, id, row.getString("stateJson")))
        val p = entity.payload
        val count = book.getInt("chapterCount")
        val hasRanges = p.has("readRanges") && !p.isNull("readRanges")
        val ranges = if (hasRanges) SyncV3Merge.parseReadRanges(p.getJSONArray("readRanges")) else null
        if (ranges != null) {
            require(ranges.all { it.first in 1..count && it.last in 1..count })
        }
        val floor = p.optInt("readMaxOrdinal", 0).also { require(it in 0..count) }
        val floorAt = stampTime(p.getString("readMaxHlc"))
        val cursor = p.getInt("currentOrdinal").also { require(it in 0..count) }
        val stamps = p.getJSONObject("ordinalStamps")
        val deletions = p.getJSONArray("deletedOrdinals").ints().also { require(it.all { n -> n in 1..count }) }
        val deletionAt = deletions.maxOfOrNull { stampTime(stamps.optJSONObject(it.toString())?.optJSONObject("deleted")?.optString("hlc").orEmpty()) } ?: 0
        book.put("deletedChapters", JSONArray(deletions)).put("deletionClock", deletionAt)
        db.execSQL("UPDATE imported_books SET stateJson=? WHERE bookId=? AND stateJson IS NOT ?",
            arrayOf(book.toString(), id, book.toString()))
        if (ranges != null) {
            for (range in ranges) {
                db.execSQL("""UPDATE phone_articles SET isRead=1,readingPositionChangedAt=?
                    WHERE readingPositionChangedAt<? AND articleId IN
                    (SELECT articleId FROM imported_book_chapters WHERE bookId=? AND chapterIndex BETWEEN ? AND ?)""",
                    arrayOf<Any?>(floorAt, floorAt, id, range.first, range.last))
            }
        } else if (floor > 0) {
            db.execSQL("""UPDATE phone_articles SET isRead=1,readingPositionChangedAt=?
                WHERE readingPositionChangedAt<? AND articleId IN
                (SELECT articleId FROM imported_book_chapters WHERE bookId=? AND chapterIndex<=?)""",
                arrayOf<Any?>(floorAt, floorAt, id, floor))
        }
        val explicit = stamps.keys().asSequence().map(String::toInt).toMutableSet()
        if (cursor > 0) explicit.add(cursor)
        val reading = db.v3Rows("SELECT chapterIndex,stateJson FROM imported_book_reading WHERE bookId=?", id)
            .associate { it.getInt("chapterIndex") to JSONObject(it.getString("stateJson")) }
        val unread = p.optJSONArray("unreadExceptions")?.ints().orEmpty().toSet()
        val extra = p.optJSONArray("extraRead")?.ints().orEmpty().toSet()
        val stars = p.getJSONArray("starredOrdinals").ints().toSet()
        val defaultDevice = hlcDevice(entity.hlc).ifBlank { device }
        for (ordinal in explicit + reading.keys) {
            require(ordinal in 1..count)
            val fields = stamps.optJSONObject(ordinal.toString())
            val readStamp = fields?.optJSONObject("read")
            val starStamp = fields?.optJSONObject("starred")
            val inReadRanges = ranges != null && SyncV3Merge.inRanges(ranges, ordinal)
            val read = if (ranges != null) inReadRanges else (ordinal in extra || ordinal <= floor && ordinal !in unread)
            val readAt = stampTime(readStamp?.optString("hlc").orEmpty()).takeIf { readStamp != null }
                ?: if (ranges != null && inReadRanges || ranges == null && ordinal <= floor) floorAt else 0
            val cursorAt = if (ordinal == cursor) stampTime(p.optString("cursorHlc")) else 0
            val positionAt = maxOf(readAt, cursorAt)
            val existing = reading[ordinal]
            val state = existing?.let { JSONObject(it.toString()) }
                ?: JSONObject().put("bookId", id).put("chapterIndex", ordinal)
                    .put("isRead", false).put("readingProgress", 0.0)
                    .put("readingPositionBytes", 0L).put("readingPositionContentHash", "")
                    .put("readingPositionChangedAt", 0L).put("sourceDeviceId", defaultDevice)
            val existingAt = state.optLong("readingPositionChangedAt")
            if (existing == null || positionAt > existingAt ||
                (positionAt == existingAt && (cursor == ordinal || state.optBoolean("isRead") != read))) {
                val readDevice = when {
                    cursor == ordinal && cursorAt >= readAt -> hlcDevice(p.optString("cursorHlc"))
                    readStamp != null -> hlcDevice(readStamp.optString("hlc"))
                    ordinal <= floor -> hlcDevice(p.optString("readMaxHlc"))
                    else -> ""
                }.ifBlank { state.optString("sourceDeviceId").ifBlank { defaultDevice } }
                val bytes = if (cursor == ordinal) p.getLong("currentOffsetBytes").coerceAtLeast(0L)
                    else if (existing != null && state.optBoolean("isRead") == read) state.optLong("readingPositionBytes").coerceAtLeast(0L)
                    else 0L
                val progress = if (cursor == ordinal) (p.getInt("currentProgressMicros") / 1_000_000.0).coerceIn(0.0, 1.0)
                    else if (read) 1.0 else 0.0
                state.put("isRead", read)
                    .put("readingPositionChangedAt", positionAt)
                    .put("readingPositionBytes", bytes)
                    .put("readingProgress", progress)
                    .put("sourceDeviceId", readDevice)
            }
            if (starStamp != null || ordinal in stars) {
                val starHlc = starStamp?.optString("hlc").orEmpty()
                val starAt = stampTime(starHlc)
                if (!state.has("favoriteSaved") || starAt >= state.optLong("favoriteChangedAt")) {
                    val starDevice = hlcDevice(starHlc).ifBlank { defaultDevice }
                    state.put("favoriteSaved", ordinal in stars)
                        .put("favoriteChangedAt", starAt)
                        .put("favoriteSortOrder", starAt)
                        .put("favoriteSourceDeviceId", starDevice)
                }
            }
            val normalized = BookSync.mergeReading(null, state)
            val article = db.v3Rows("SELECT articleId FROM imported_book_chapters WHERE bookId=? AND chapterIndex=?",
                id, ordinal).singleOrNull()?.getString("articleId")
            if (BookSync.bookInteracted(normalized)) {
                val canonical = BookSync.canonical(normalized)
                SyncV2PhoneApply(db).upsert("imported_book_reading", listOf("bookId", "chapterIndex"),
                    JSONObject().put("bookId", id).put("chapterIndex", ordinal).put("stateJson", canonical))
            } else if (existing != null) {
                db.execSQL("DELETE FROM imported_book_reading WHERE bookId=? AND chapterIndex=?", arrayOf<Any>(id, ordinal))
            }
            if (article != null) {
                db.execSQL("""UPDATE phone_articles SET isRead=?,readingProgress=?,readingPositionBytes=?,readingPositionChangedAt=?
                    WHERE articleId=? AND readingPositionChangedAt<=?""", arrayOf<Any?>(normalized.flag("isRead"),
                    normalized.optDouble("readingProgress", 0.0), normalized.optLong("readingPositionBytes"), normalized.optLong("readingPositionChangedAt"),
                    article, maxOf(floorAt, normalized.optLong("readingPositionChangedAt"))))
                if (normalized.has("favoriteSaved")) {
                    db.execSQL("UPDATE phone_articles SET favoriteSaved=?,favoriteChangedAt=?,favoriteSortOrder=? WHERE articleId=? AND favoriteChangedAt<=?",
                        arrayOf<Any?>(normalized.flag("favoriteSaved"), normalized.optLong("favoriteChangedAt"), normalized.optLong("favoriteSortOrder"), article, normalized.optLong("favoriteChangedAt")))
                }
            }
        }
        for (ordinal in deletions) db.execSQL("""UPDATE phone_articles SET deleted=1,deletedAt=? WHERE articleId IN
            (SELECT articleId FROM imported_book_chapters WHERE bookId=? AND chapterIndex=?)""", arrayOf<Any?>(deletionAt, id, ordinal))
    }

    private fun url(value: JSONObject?): String? =
        value?.stringOrNull("url") ?: value?.stringOrNull("sourceUrl") ?: value?.stringOrNull("canonicalUrl")

    private fun published(row: JSONObject) = row.optLong("importedAt").takeIf { it > 0 } ?: row.optLong("updatedAt")
}

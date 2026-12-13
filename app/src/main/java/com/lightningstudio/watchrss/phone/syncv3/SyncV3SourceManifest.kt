package com.lightningstudio.watchrss.phone.syncv3

import com.lightningstudio.watchrss.phone.cloud.CloudRssSourceIdentity
import com.lightningstudio.watchrss.phone.data.book.SMALL_BOOK_JSON
import com.lightningstudio.watchrss.phone.data.book.readStoredBookJson
import com.lightningstudio.watchrss.phone.data.db.PhoneCompanionDatabase
import com.lightningstudio.watchrss.phone.data.model.ImportedContentIds
import com.lightningstudio.watchrss.phone.data.note.NoteAssetFiles
import org.json.JSONObject
import kotlin.math.roundToInt

/**
 * Independent inventory of the authenticated, frozen control rows. Do not derive
 * this list from the outgoing intents: a dropped row would then verify itself.
 * The server gets only aggregate counts, the frozen revision and a target digest.
 */
internal class SyncV3SourceManifest private constructor(
    private val frozen: List<Row>,
    private val local: List<Row> = emptyList(),
    private val channels: Map<String, String> = emptyMap()
) {
    private data class Row(
        val kind: String, val id: String, val source: String? = null, val url: String? = null,
        val state: JSONObject = JSONObject(), val hash: String? = null, val ordinal: Int = 0,
        val attachments: Set<String> = emptySet()
    ) {
        val updated = maxOf(state.optLong("updatedAt"), state.optLong("deletedAt"))
        val deleted = state.flag("deleted")
        val read = state.flag("isRead") || state.optLong("readingPositionChangedAt") > 0 ||
            state.optLong("readingPositionBytes") > 0 || state.optDouble("readingProgress", 0.0) > 0 || state.optLong("readingProgressMicros") > 0
        val saved = registers.any { (name, _) -> state.flag(name + "Saved") }
    }

    companion object {
        private val registers = mapOf("favorite" to "starred", "watchLater" to "readLater", "independent" to "independent")
        fun empty() = SyncV3SourceManifest(emptyList())

        fun fromControl(control: List<JSONObject>, copies: Set<String>, branches: Map<String, SyncV3LegacyNotes.Copy> = emptyMap()): SyncV3SourceManifest {
            val rows = control.map { record ->
                val meta = record.getJSONObject("meta")
                val kind = meta.getString("kind")
                val info = meta.getJSONObject("payload")
                val state = record.getJSONObject("state").getJSONObject("payload")
                fun field(key: String) = info.stringOrNull(key) ?: state.stringOrNull(key)
                val id = when (kind) {
                    "book-reading" -> field("bookId")
                    "rss-state" -> field("articleIdHash")
                    "article" -> field("articleId")
                    "source" -> field("url")
                    else -> meta.getString("logicalId")
                } ?: incomplete()
                Row(kind, id, field("sourceId") ?: field("rssSourceUrl"), field("sourceUrl") ?: field("url"),
                    if (kind == "note") JSONObject().put("deleted", state.flag("deleted"))
                        .put("updatedAt", state.optLong("updatedAt")).put("deletedAt", state.optLong("deletedAt"))
                    else state, if (kind == "note") field("contentHash") else null, info.optInt("chapterIndex"),
                    if (kind == "note") syncV3AssetKeys(state.optString("markdown")) else emptySet())
            }
            return SyncV3SourceManifest(rows + copies.map { id ->
                branches[id]?.let(::branch) ?: Row("conflict", id)
            })
        }

        private fun branch(copy: SyncV3LegacyNotes.Copy) = Row("conflict", copy.copyId,
            hash = v3Cid(copy.markdown.toByteArray(Charsets.UTF_8)), attachments = syncV3AssetKeys(copy.markdown))

        private fun incomplete(): Nothing = throw SyncV3Error("client_migration_source_incomplete")
    }

    // Read the local inputs independently too. A phone can hold unsent data even
    // when the frozen server head is empty. No Markdown or article bodies here.
    fun withLocal(room: PhoneCompanionDatabase): SyncV3SourceManifest {
        val db = room.openHelper.readableDatabase
        val rows = buildList {
            for (row in db.v3Rows("SELECT bookId,sourceUrl,packageSha256,$SMALL_BOOK_JSON FROM imported_books")) {
                val id = row.getString("bookId")
                val state = JSONObject(readStoredBookJson({ sql, args -> db.query(sql, args) }, id, row.getString("stateJson")))
                add(Row("book", id, url = row.stringOrNull("sourceUrl") ?: "watchrss://book/$id",
                    state = state, hash = row.stringOrNull("packageSha256")?.takeIf { it.isNotBlank() }))
            }
            for (row in db.v3Rows("SELECT bookId,chapterIndex,stateJson FROM imported_book_reading"))
                add(Row("book-reading", row.getString("bookId"), state = JSONObject(row.getString("stateJson")),
                    ordinal = row.getInt("chapterIndex")))
            for (row in db.v3Rows("""SELECT c.bookId,c.chapterIndex,a.isRead,a.readingProgress,a.readingPositionBytes,
                CASE WHEN a.readingPositionChangedAt>0 THEN a.readingPositionChangedAt
                     WHEN a.isRead=1 OR a.readingProgress>0 THEN a.updatedAt ELSE 0 END AS readingPositionChangedAt,
                a.favoriteSaved,a.favoriteChangedAt,a.watchLaterSaved,a.watchLaterChangedAt,a.independentSaved FROM imported_book_chapters c JOIN phone_articles a
                ON a.articleId=c.articleId WHERE a.isRead=1 OR a.readingProgress>0 OR a.readingPositionChangedAt>0
                OR a.favoriteSaved=1 OR a.favoriteChangedAt>0 OR a.watchLaterSaved=1 OR a.independentSaved=1"""))
                add(Row("book-reading", row.getString("bookId"), state = row, ordinal = row.getInt("chapterIndex")))
            for ((kind, table, id) in listOf(Triple("note","notes","noteId"), Triple("folder","note_folders","folderId"),
                Triple("source","phone_rss_sources","url"))) {
                val extra = if (kind == "note") ",contentHash,instr(markdown,'assets/') AS hasRefs" else ""
                for (row in db.v3Rows("SELECT $id,deleted,updatedAt,deletedAt$extra FROM $table"))
                    add(Row(kind, row.getString(id), state = row, hash = row.stringOrNull("contentHash"),
                        attachments = if (row.optInt("hasRefs") > 0)
                            syncV3AssetKeys(NoteAssetFiles.readChunkedText(db, table, id, row.getString(id), "markdown"))
                        else emptySet()))
            }
            for (copy in SyncV3LegacyNotes.fromLocal(db).values)
                add(branch(copy))
            for (row in db.v3Rows("""SELECT articleId,url,rssSourceUrl,importedAt,updatedAt,isRead,readingPositionChangedAt,
                favoriteSaved,watchLaterSaved,independentSaved,
                favoriteChangedAt,watchLaterChangedAt,independentChangedAt FROM phone_articles a
                WHERE deleted=0 AND (favoriteSaved=1 OR watchLaterSaved=1 OR independentSaved=1 OR
                    (rssSourceUrl IS NOT NULL AND (isRead=1 OR readingPositionChangedAt>0)) OR
                    favoriteChangedAt>0 OR watchLaterChangedAt>0 OR independentChangedAt>0)
                AND NOT EXISTS(SELECT 1 FROM imported_book_chapters c WHERE c.articleId=a.articleId)""")) {
                add(Row("article", row.getString("articleId"), row.stringOrNull("rssSourceUrl"),
                    row.stringOrNull("url"), row))
            }
        }
        return SyncV3SourceManifest(frozen, rows)
    }

    // Retain the URL→ID map before tombstones are compacted. The lookup is
    // subsequently checked against the final set, not counted as coverage.
    fun withChannels(inputs: List<SyncV3Intent>) = SyncV3SourceManifest(frozen, local,
        inputs.map { it.entity }.filter { it.key.type == "channel" }.associate { it.payload.getString("url") to it.key.id })

    private class ChapterProjection(private val data: JSONObject) {
        private val ranges = data.optJSONArray("readRanges")?.let { SyncV3Merge.parseReadRanges(it) }
        private val stars = data.optJSONArray("starredOrdinals")?.ints().orEmpty().toSet()
        private val extra = data.optJSONArray("extraRead")?.ints().orEmpty().toSet()
        private val unread = data.optJSONArray("unreadExceptions")?.ints().orEmpty().toSet()

        fun verifyWinner(winner: Row?) {
            if (winner == null) return
            val state = winner.state
            val micros = if (state.has("readingProgressMicros")) state.getInt("readingProgressMicros")
                else (state.optDouble("readingProgress", 0.0).coerceIn(0.0, 1.0) * 1_000_000).roundToInt()
            if (data.optInt("currentOrdinal") != winner.ordinal ||
                data.optLong("currentOffsetBytes", -1) != state.optLong("readingPositionBytes") ||
                data.optInt("currentProgressMicros", -1) != micros ||
                stampTime(data.optString("cursorHlc")) != state.optLong("readingPositionChangedAt")) incomplete()
        }

        fun verify(i: Int, rows: List<Row>) {
            fun latest(field: String) = rows.asReversed().maxBy { it.state.optLong(field) }.state
            val position = latest("readingPositionChangedAt")
            val read = if (ranges != null) SyncV3Merge.inRanges(ranges, i)
                else i in extra || i <= data.optInt("readMaxOrdinal") && i !in unread
            if (i <= 0 || read != position.flag("isRead") ||
                (i in stars) != latest("favoriteChangedAt").flag("favoriteSaved")) incomplete()
            if (latest("watchLaterChangedAt").flag("watchLaterSaved") || rows.any { it.state.flag("independentSaved") })
                incomplete() // V3 chapter progress cannot represent this register.
            val at = position.optLong("readingPositionChangedAt")
            if (at > 0 && stampTime(data.optString("cursorHlc")) < at) incomplete()
        }
    }

    private class CursorProjection(private val data: JSONObject) {
        private val floor = data.optLong("readCursorTimeMs")
        private fun hashes(key: String) = buildSet<String> {
            for (id in data.optJSONArray(key)?.strings().orEmpty()) {
                add(id)
                add(v3Cid(id.toByteArray(Charsets.UTF_8)))
            }
        }
        private val read = hashes("extraReadItemIds")
        private val unread = hashes("unreadExceptionItemIds")

        fun verify(hash: String, rows: List<Row>) {
            val state = rows.asReversed().filter { it.state.has("isRead") }
                .maxByOrNull { it.state.optLong("readingPositionChangedAt") }?.state ?: return
            val local = rows.lastOrNull { it.kind == "article" }?.state
            val published = local?.optLong("importedAt")?.takeIf { it > 0 } ?: local?.optLong("updatedAt") ?: 0L
            val actual = hash in read || published in 1L..floor && hash !in unread
            if (actual != state.flag("isRead")) incomplete()
        }
    }

    fun verify(fence: JSONObject, intents: List<SyncV3Intent>): JSONObject {
        val entities = intents.associate { it.entity.key to it.entity }
        if (entities.size != intents.size) throw SyncV3Error("client_duplicate_entity")
        val books = (frozen + local).filter { it.kind == "book" && it.url != null }.associate { it.url to it.id }
        // Phone TXT imports use a one-chapter book whose source is the article URL.
        // A synthetic shelf has no RSS channel. Require that exact book and that chapter.
        fun resolve(row: Row): Row {
            if (row.kind != "article" || !ImportedContentIds.isImportedTextArticleUrl(row.url) || row.deleted) return row
            val book = books[row.url] ?: return row
            return row.copy(kind = "book-reading", id = book, ordinal = 1)
        }
        val oldRows = frozen.map(::resolve)
        val phoneRows = local.map(::resolve)
        val all = oldRows + phoneRows
        val sourceIds = buildMap<String, String> {
            for (row in all) if (row.kind == "source") {
                put(row.id, row.id)
                row.source?.let { put(it, row.id) }
                runCatching { CloudRssSourceIdentity.sourceKey(row.id) }.getOrNull()?.let { put(it, row.id) }
            }
        }
        val savedIds = mutableMapOf<Pair<String?, String>, JSONObject>()
        fun bookmarkKey(row: Row): Pair<String?, String> {
            val channel = sourceIds[row.source]?.let { channels[it] }
            val id = if (row.kind == "rss-state") row.id else v3Cid(row.id.toByteArray(Charsets.UTF_8))
            return channel to id
        }
        val saveInputs = all.filter { it.kind == "article" || it.kind == "rss-state" }.groupBy(::bookmarkKey)
        val localRows = local.associateBy { it.kind to it.id }
        val chapters = all.filter { it.kind == "book-reading" }.groupBy { it.id to it.ordinal }
        val cursors = mutableMapOf<String, CursorProjection>()
        val winners = all.filter { it.kind == "book-reading" && it.state.optLong("readingPositionChangedAt") > 0 }
            .groupBy { it.id }.mapValues { (_, list) ->
                list.asReversed().maxWith(compareBy<Row> { it.state.optLong("readingPositionChangedAt") }.thenBy { it.ordinal })
            }
        val projections = mutableMapOf<String, ChapterProjection>()
        val assets = mutableSetOf<String>()
        for (entity in entities.values) {
            if (entity.deleted) continue
            if (entity.key.type == "bookmark") {
                for (key in listOf("articleId", "itemId")) entity.payload.stringOrNull(key)?.let {
                    val channel = entity.payload.stringOrNull("channelId")
                    savedIds[channel to it] = entity.payload
                    savedIds[channel to v3Cid(it.toByteArray(Charsets.UTF_8))] = entity.payload
                }
            }
            if (entity.key.type == "note") {
                for (asset in entity.payload.optJSONArray("attachments")?.objects().orEmpty()) {
                    if (asset.isNull("manifestCid") && asset.isNull("legacyCarrierId")) incomplete()
                    assets.add(asset.getString("assetId"))
                }
            }
        }
        fun target(type: String, id: String) = entities[SyncV3EntityKey(type, id)] ?: incomplete()
        fun checkState(row: Row, entity: SyncV3Entity) {
            val localRow = localRows[row.kind to row.id]
            val expected = localRow?.takeIf { it.updated > row.updated } ?: row
            if (entity.deleted != expected.deleted) incomplete()
            if (entity.deleted) return
            val data = entity.payload
            if (row.kind == "book") {
                if (data.optJSONObject("legacyBody")?.stringOrNull("carrierId").isNullOrBlank() &&
                    (data.stringOrNull("bodyManifestCid").isNullOrBlank() || data.stringOrNull("catalogCid").isNullOrBlank())) incomplete()
                if (expected.hash != null && expected.hash != data.stringOrNull("sourceHash")) incomplete()
                val deleted = expected.state.optJSONArray("deletedChapters")?.ints().orEmpty().toSet()
                val progress = entities[SyncV3EntityKey("book_progress", row.id)]
                val actual = progress?.takeUnless { it.deleted }?.payload?.optJSONArray("deletedOrdinals")?.ints().orEmpty().toSet()
                if (expected.state.has("deletedChapters") && deleted != actual) incomplete()
            }
            if (expected.attachments.isNotEmpty()) {
                val references = data.optJSONArray("attachments")?.objects().orEmpty().map { it.getString("assetId") }.toSet()
                if (!references.containsAll(expected.attachments)) incomplete()
            }
            if (expected.kind in setOf("note", "conflict") && expected.hash != null &&
                (expected.hash != data.stringOrNull("contentSha256") || data.stringOrNull("contentCid").isNullOrBlank())) incomplete()
        }
        // Exclusions are limited to records with no V3 object of their own.
        // Unknown rows, missing dependencies and missing user edits fail closed.
        fun covered(row: Row): Boolean {
            when (row.kind) {
                "note", "folder", "book" -> checkState(row, target(row.kind, row.id))
                "conflict" -> checkState(row, target("note", row.id))
                "book-reading" -> {
                    if (target("book", row.id).deleted) return false // deleted parent
                    if (!row.read && !row.saved && row.state.optLong("favoriteChangedAt") == 0L) return false
                    val actual = projections.getOrPut(row.id) {
                        val progress = target("book_progress", row.id)
                        if (progress.deleted) incomplete()
                        ChapterProjection(progress.payload).also { it.verifyWinner(winners[row.id]) }
                    }
                    actual.verify(row.ordinal, chapters.getValue(row.id to row.ordinal))
                }
                "asset" -> {
                    if (row.deleted) return false // no stand-alone V3 asset tombstone
                    if (row.id !in assets) incomplete()
                }
                "source" -> {
                    val book = books[row.id]
                    if (book != null) target("book", book)
                    else if (ImportedContentIds.isImportedContentUrl(row.id)) return false // virtual import shelf
                    else checkState(row, target("channel", channels[row.id] ?: incomplete()))
                }
                "article", "rss-state" -> {
                    if (row.deleted || !row.saved && !row.read) return false // no saved/read state
                    val book = books[row.source]
                    if (book != null) {
                        if (target("book", book).deleted) return false
                        target("book_progress", book)
                        return true
                    }
                    val source = sourceIds[row.source]
                    val channel = source?.let { channels[it] }
                    if (channel != null && target("channel", channel).deleted) return false
                    if (row.saved) {
                        if (row.kind == "rss-state" && row.source != null && channel == null) incomplete()
                        val key = bookmarkKey(row)
                        val inputs = saveInputs.getValue(key)
                        if (channel == null) {
                            val latest = inputs.asReversed().filter { it.state.has("isRead") }
                                .maxByOrNull { it.state.optLong("readingPositionChangedAt") }
                            if (latest != null && latest.state.flag("isRead") != (savedIds[key]?.flag("read") == true))
                                incomplete()
                        }
                        for ((name, remote) in registers) {
                            val clock = name + "ChangedAt"
                            val field = name + "Saved"
                            val expected = inputs.asReversed().filter { it.state.has(field) }
                                .maxWithOrNull(compareBy<Row> { it.state.optLong(clock) }.thenBy { it.state.flag(field) }) ?: continue
                            if (expected.state.flag(field) != (savedIds[key]?.flag(remote) == true)) incomplete()
                        }
                    }
                    if (row.read && channel != null) {
                        val cursor = cursors.getOrPut(channel) {
                            val entity = target("channel_cursor", channel)
                            if (entity.deleted) incomplete()
                            CursorProjection(entity.payload)
                        }
                        val key = bookmarkKey(row)
                        cursor.verify(key.second, saveInputs.getValue(key))
                    }
                    if (row.read && !row.saved && channel == null) {
                        if (row.kind == "rss-state" || row.source != null &&
                            !ImportedContentIds.isImportedTextSourceUrl(row.source)) incomplete()
                        return false // unbookmarked stand-alone page has no channel cursor
                    }
                }
                else -> incomplete()
            }
            return true
        }
        val count = oldRows.count(::covered)
        phoneRows.forEach { covered(it) }
        if (!fence.isNull("commitOid") && (frozen.isEmpty() || (count == 0) != entities.isEmpty())) incomplete()
        val digest = entities.keys.map { it.type + ":" + it.id + "\n" }.sorted().joinToString("")
        return JSONObject().put("version", 1).put("commitOid", fence.opt("commitOid") ?: JSONObject.NULL)
            .put("serverRevision", fence.optString("serverRevision", "0"))
            .put("sourceCount", frozen.size).put("coveredCount", count)
            .put("excludedCount", frozen.size - count).put("pendingCount", 0)
            .put("entityDigest", v3Cid(digest.toByteArray(Charsets.UTF_8)))
    }
}

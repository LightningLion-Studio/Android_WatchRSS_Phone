package com.lightningstudio.watchrss.phone.syncv3

import org.json.JSONArray
import org.json.JSONObject

internal fun compactTombstone(entityType: String, payload: JSONObject, hlc: String): JSONObject {
    val deletedAt = SyncV3HlcClock.parse(hlc)?.first ?: stampTime(hlc)
    val tombstone = JSONObject()
        .put("deleted", true)
        .put("deletedAtMs", deletedAt)
    val fields = when (entityType) {
        "book" -> listOf("bookId")
        "book_progress" -> listOf("bookId")
        "channel" -> listOf("channelId")
        "channel_cursor" -> listOf("channelId")
        "bookmark" -> listOf("bookmarkId", "channelId", "itemId", "articleId", "updatedHlc")
        "folder" -> listOf("folderId")
        "note" -> listOf("noteId", "folderId")
        else -> emptyList()
    }
    for (field in fields) {
        if (payload.has(field) && !payload.isNull(field)) {
            tombstone.put(field, payload.get(field))
        }
    }
    if (entityType == "bookmark") {
        if (!tombstone.has("updatedHlc")) tombstone.put("updatedHlc", hlc)
        tombstone.put("highlights", JSONArray())
        tombstone.put("deletedHighlightIds", JSONArray())
        for (trimField in listOf("channelId", "itemId", "articleId")) {
            if (jsonBytes(tombstone).size <= 496) break
            tombstone.remove(trimField)
        }
    }
    return tombstone
}

internal object SyncV3Merge {
    private data class Vote(val hlc: String, val value: Int) : Comparable<Vote> {
        override fun compareTo(other: Vote) = compareValuesBy(this, other, Vote::hlc, Vote::value)
        fun json() = JSONObject().put("hlc", hlc).put("v", value)
    }

    private fun stamp(side: JSONObject, field: String, id: String, kind: String): Vote? =
        side.optJSONObject(field)?.optJSONObject(id)?.optJSONObject(kind)?.let {
            Vote(it.getString("hlc"), it.getInt("v").also { value -> require(value in 0..1) })
        }

    private fun latest(a: JSONObject, b: JSONObject, ah: String, bh: String): JSONObject =
        when {
            ah > bh -> a
            ah < bh -> b
            else -> if (a.copyOrder() >= b.copyOrder()) a else b
        }

    private fun JSONObject.copyOrder() = com.lightningstudio.watchrss.phone.syncv2.SyncV2Codec.canonical(this)
    private fun JSONObject.numbers(field: String) = optJSONArray(field)?.ints().orEmpty()

    internal fun parseReadRanges(array: JSONArray?): List<IntRange> {
        if (array == null || array.length() == 0) return emptyList()
        val raw = mutableListOf<IntRange>()
        for (i in 0 until array.length()) {
            val pair = array.getJSONArray(i)
            require(pair.length() == 2)
            val start = pair.getInt(0)
            val end = pair.getInt(1)
            require(start > 0 && end >= start)
            raw.add(start..end)
        }
        return mergeRanges(raw)
    }

    internal fun mergeRanges(ranges: List<IntRange>): List<IntRange> {
        if (ranges.isEmpty()) return emptyList()
        val sorted = ranges.sortedWith(compareBy<IntRange> { it.first }.thenBy { it.last })
        val merged = mutableListOf<IntRange>()
        var curStart = sorted[0].first
        var curEnd = sorted[0].last
        for (i in 1 until sorted.size) {
            val next = sorted[i]
            if (next.first <= curEnd + 1) {
                if (next.last > curEnd) curEnd = next.last
            } else {
                merged.add(curStart..curEnd)
                curStart = next.first
                curEnd = next.last
            }
        }
        merged.add(curStart..curEnd)
        return merged
    }

    internal fun toReadRanges(ordinals: Collection<Int>): List<IntRange> {
        if (ordinals.isEmpty()) return emptyList()
        val sorted = ordinals.toSortedSet()
        val result = mutableListOf<IntRange>()
        var start = -1
        var end = -1
        for (n in sorted) {
            require(n > 0)
            if (start == -1) {
                start = n
                end = n
            } else if (n == end + 1) {
                end = n
            } else {
                result.add(start..end)
                start = n
                end = n
            }
        }
        if (start != -1) result.add(start..end)
        return result
    }

    internal fun rangesToJson(ranges: List<IntRange>): JSONArray = JSONArray().apply {
        for (range in ranges) {
            put(JSONArray().put(range.first).put(range.last))
        }
    }

    internal fun inRanges(ranges: List<IntRange>, ordinal: Int): Boolean {
        var lo = 0
        var hi = ranges.lastIndex
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val r = ranges[mid]
            when {
                ordinal < r.first -> hi = mid - 1
                ordinal > r.last -> lo = mid + 1
                else -> return true
            }
        }
        return false
    }

    private fun subtractFromRanges(ranges: List<IntRange>, removals: Collection<Int>): List<IntRange> {
        if (ranges.isEmpty() || removals.isEmpty()) return ranges
        val sortedRemovals = removals.toSortedSet()
        val result = mutableListOf<IntRange>()
        var remIter = sortedRemovals.iterator()
        var rem = if (remIter.hasNext()) remIter.next() else null
        for (range in ranges) {
            var cur = range.first
            while (rem != null && rem < cur) {
                rem = if (remIter.hasNext()) remIter.next() else null
            }
            while (rem != null && rem <= range.last) {
                if (rem > cur) result.add(cur until rem)
                cur = rem + 1
                rem = if (remIter.hasNext()) remIter.next() else null
            }
            if (cur <= range.last) result.add(cur..range.last)
        }
        return result
    }

    private fun extractReadRanges(side: JSONObject): List<IntRange> {
        if (side.has("readRanges") && !side.isNull("readRanges")) {
            return parseReadRanges(side.getJSONArray("readRanges"))
        }
        val floor = side.optInt("readMaxOrdinal", 0)
        val unread = side.numbers("unreadExceptions").filter { it in 1..floor }
        val extra = side.numbers("extraRead")
        val base = if (floor > 0) subtractFromRanges(listOf(1..floor), unread) else emptyList()
        val extraRanges = toReadRanges(extra)
        return mergeRanges(base + extraRanges)
    }

    private fun bookProgressRanges(a: JSONObject, b: JSONObject): JSONObject {
        val sides = listOf(a, b)
        val merged = latest(a, b, a.getString("cursorHlc"), b.getString("cursorHlc")).copyJson()
        val maxHlc = maxOf(a.getString("readMaxHlc"), b.getString("readMaxHlc"))
        val sideRanges = sides.map(::extractReadRanges)
        val registers = mapOf("starred" to "starredOrdinals", "deleted" to "deletedOrdinals")
        val ordinals = sortedSetOf<Int>()
        for (side in sides) {
            for (field in listOf("extraRead", "unreadExceptions") + registers.values) {
                ordinals.addAll(side.numbers(field))
            }
            side.optJSONObject("ordinalStamps")?.keys()?.asSequence()?.map(String::toInt)?.let(ordinals::addAll)
        }
        val active = registers.keys.associateWith { sortedSetOf<Int>() }
        val stamps = JSONObject()
        val removals = registers.keys.associateWith { mutableListOf<Pair<Int, Vote>>() }
        val forceRead = mutableListOf<Int>()
        val forceUnread = mutableListOf<Int>()
        for (ordinal in ordinals) {
            require(ordinal > 0)
            val id = ordinal.toString()
            val fields = JSONObject()
            val hasExplicitStamp = sides.any { stamp(it, "ordinalStamps", id, "read") != null }
            val read = sides.mapIndexedNotNull { idx, side ->
                stamp(side, "ordinalStamps", id, "read")
                    ?: if (inRanges(sideRanges[idx], ordinal)) Vote(side.getString("readMaxHlc"), 1) else null
            }.maxOrNull()
            if (read != null) {
                if (read.value == 1) {
                    forceRead.add(ordinal)
                    if (hasExplicitStamp) {
                        fields.put("read", read.json())
                    }
                } else {
                    forceUnread.add(ordinal)
                    fields.put("read", read.json())
                }
            }
            for (kind in registers.keys) {
                val vote = sides.mapNotNull { stamp(it, "ordinalStamps", id, kind) }.maxOrNull() ?: continue
                if (vote.value == 1) active.getValue(kind).add(ordinal)
                else removals.getValue(kind).add(ordinal to vote)
                fields.put(kind, vote.json())
            }
            if (fields.length() != 0) stamps.put(id, fields)
        }
        for ((kind, removed) in removals) {
            for ((ordinal, _) in removed.sortedWith(compareBy({ it.second }, { it.first })).dropLast(256)) {
                val id = ordinal.toString()
                val fields = stamps.getJSONObject(id)
                fields.remove(kind)
                if (fields.length() == 0) stamps.remove(id)
            }
        }
        val combinedRanges = subtractFromRanges(mergeRanges(sideRanges[0] + sideRanges[1] + toReadRanges(forceRead)), forceUnread)
        if (combinedRanges.size > 2048 || active.values.any { it.size > 2048 }) {
            throw SyncV3Error("client_state_limit")
        }
        val prefixFloor = if (combinedRanges.firstOrNull()?.first == 1) combinedRanges.first().last else 0
        for ((kind, field) in registers) merged.put(field, JSONArray(active.getValue(kind)))
        return merged.put("readMaxOrdinal", prefixFloor).put("readMaxHlc", maxHlc)
            .put("unreadExceptions", JSONArray()).put("extraRead", JSONArray())
            .put("readRanges", rangesToJson(combinedRanges))
            .put("ordinalStamps", stamps)
    }

    fun bookProgress(a: JSONObject, b: JSONObject): JSONObject {
        require(a.getString("bookId") == b.getString("bookId"))
        if ((a.has("readRanges") && !a.isNull("readRanges")) || (b.has("readRanges") && !b.isNull("readRanges"))) {
            return bookProgressRanges(a, b)
        }
        val sides = listOf(a, b)
        val merged = latest(a, b, a.getString("cursorHlc"), b.getString("cursorHlc")).copyJson()
        val maxHlc = maxOf(a.getString("readMaxHlc"), b.getString("readMaxHlc"))
        var floor = maxOf(a.getInt("readMaxOrdinal"), b.getInt("readMaxOrdinal"))
        val ordinals = sortedSetOf<Int>()
        val registers = mapOf("starred" to "starredOrdinals", "deleted" to "deletedOrdinals")
        for (side in sides) {
            for (field in listOf("extraRead", "unreadExceptions") + registers.values) {
                ordinals.addAll(side.numbers(field))
            }
            ordinals.addAll(side.getJSONObject("ordinalStamps").keys().asSequence().map(String::toInt))
        }
        val unread = sortedSetOf<Int>()
        val extra = sortedSetOf<Int>()
        val active = registers.keys.associateWith { sortedSetOf<Int>() }
        val stamps = JSONObject()
        val removals = registers.keys.associateWith { mutableListOf<Pair<Int, Vote>>() }
        for (ordinal in ordinals) {
            require(ordinal > 0)
            val id = ordinal.toString()
            val fields = JSONObject()
            val read = sides.mapNotNull { side ->
                stamp(side, "ordinalStamps", id, "read")
                    ?: if (ordinal <= side.getInt("readMaxOrdinal")) Vote(side.getString("readMaxHlc"), 1) else null
            }.maxOrNull()
            if (read != null && (ordinal <= floor) != (read.value == 1)) {
                (if (ordinal <= floor) unread else extra).add(ordinal)
                fields.put("read", read.json())
            }
            for (kind in registers.keys) {
                val vote = sides.mapNotNull { stamp(it, "ordinalStamps", id, kind) }.maxOrNull() ?: continue
                if (vote.value == 1) active.getValue(kind).add(ordinal)
                else removals.getValue(kind).add(ordinal to vote)
                fields.put(kind, vote.json())
            }
            if (fields.length() != 0) stamps.put(id, fields)
        }
        fun removeRead(ordinal: Int) {
            val id = ordinal.toString()
            val fields = stamps.optJSONObject(id) ?: return
            fields.remove("read")
            if (fields.length() == 0) stamps.remove(id)
        }
        while (floor < Int.MAX_VALUE && extra.remove(floor + 1)) removeRead(++floor)
        if (extra.size > 2048) {
            val newFloor = extra.elementAt(extra.size - 2049)
            if (newFloor - floor > 4097) return bookProgressRanges(a, b)
            for (ordinal in floor + 1..newFloor) {
                if (extra.remove(ordinal)) removeRead(ordinal)
                else {
                    unread.add(ordinal)
                    val id = ordinal.toString()
                    val fields = stamps.optJSONObject(id) ?: JSONObject().also { stamps.put(id, it) }
                    fields.put("read", Vote(maxHlc, 0).json())
                }
            }
            floor = newFloor
        }
        for ((kind, removed) in removals) {
            for ((ordinal, _) in removed.sortedWith(compareBy({ it.second }, { it.first })).dropLast(256)) {
                val id = ordinal.toString()
                val fields = stamps.getJSONObject(id)
                fields.remove(kind)
                if (fields.length() == 0) stamps.remove(id)
            }
        }
        if (unread.size > 2048 || extra.size > 2048) return bookProgressRanges(a, b)
        if (active.values.any { it.size > 2048 }) throw SyncV3Error("client_state_limit")
        for ((kind, field) in registers) merged.put(field, JSONArray(active.getValue(kind)))
        return merged.put("readMaxOrdinal", floor).put("readMaxHlc", maxHlc)
            .put("unreadExceptions", JSONArray(unread)).put("extraRead", JSONArray(extra)).put("ordinalStamps", stamps)
    }

    data class SparseRead(
        val floor: Int,
        val extra: List<Int>,
        val unread: List<Int>,
        val starred: List<Int>,
        val ranges: List<IntRange>? = null
    )

    fun compressRead(chapters: Int, read: Collection<Int>, starred: Collection<Int>): SparseRead {
        require(chapters >= 0 && read.all { it in 1..chapters } && starred.all { it in 1..chapters })
        val set = read.toSortedSet()
        val stars = starred.distinct().sorted()
        if (stars.size > 2048) throw SyncV3Error("client_state_limit")
        var floor = 0
        while (floor < chapters && floor + 1 in set) floor++
        val extra = set.tailSet(floor + 1).toList()
        if (extra.size > 2048) floor = extra[extra.size - 2049]
        val unread = mutableListOf<Int>()
        var overflow = false
        for (ordinal in 1..floor) {
            if (ordinal !in set) unread.add(ordinal)
            if (unread.size > 2048) {
                overflow = true
                break
            }
        }
        val finalExtra = extra.filter { it > floor }
        if (overflow || finalExtra.size > 2048) {
            val ranges = toReadRanges(set)
            if (ranges.size > 2048) throw SyncV3Error("client_state_limit")
            val prefixFloor = if (ranges.firstOrNull()?.first == 1) ranges.first().last else 0
            return SparseRead(prefixFloor, emptyList(), emptyList(), stars, ranges)
        }
        return SparseRead(floor, finalExtra, unread, stars)
    }

    fun channelCursor(a: JSONObject, b: JSONObject, itemTimes: Map<String, Long>): JSONObject {
        val sides = listOf(a, b)
        val merged = latest(a, b, a.getString("readCursorHlc"), b.getString("readCursorHlc")).copyJson()
        val explicit = sides.flatMap { side ->
            side.optJSONObject("itemStamps")?.keys()?.asSequence()?.toList().orEmpty() +
                side.optJSONArray("unreadExceptionItemIds")?.strings().orEmpty() +
                side.optJSONArray("extraReadItemIds")?.strings().orEmpty()
        }.toSet()
        var floor = merged.getLong("readCursorTimeMs")
        val votes = itemTimes.mapValues { (id, time) ->
            sides.maxOf { side ->
                stamp(side, "itemStamps", id, "read") ?: Vote(side.getString("readCursorHlc"),
                    if (time <= side.getLong("readCursorTimeMs")) 1 else 0)
            }
        }
        val unknownVotes = mutableMapOf<String, Vote>()
        for (id in explicit) {
            if (id in itemTimes) continue
            val vote = sides.mapNotNull { side ->
                stamp(side, "itemStamps", id, "read") ?: when {
                    id in side.optJSONArray("extraReadItemIds")?.strings().orEmpty() -> Vote(side.getString("readCursorHlc"), 1)
                    id in side.optJSONArray("unreadExceptionItemIds")?.strings().orEmpty() -> Vote(side.getString("readCursorHlc"), 0)
                    else -> null
                }
            }.maxOrNull() ?: continue
            unknownVotes[id] = vote
        }
        val unknownExtraCount = unknownVotes.values.count { it.value == 1 }
        val beyond = itemTimes.filter { (id, time) -> time > floor && votes.getValue(id).value == 1 }
            .values.sorted()
        val maxKnownExtra = (256 - unknownExtraCount).coerceAtLeast(0)
        if (beyond.size > maxKnownExtra && beyond.isNotEmpty()) {
            floor = beyond[beyond.size - maxKnownExtra - 1]
        }
        val unread = sortedSetOf<String>()
        val extra = sortedSetOf<String>()
        val stamps = JSONObject()
        for ((id, time) in itemTimes) {
            val vote = votes.getValue(id)
            if ((time <= floor) == (vote.value == 1)) {
                if (floor == 0L && vote.value == 0 && vote.hlc > merged.getString("readCursorHlc")) {
                    stamps.put(id, JSONObject().put("read", vote.json()))
                }
                continue
            }
            (if (time <= floor) unread else extra).add(id)
            stamps.put(id, JSONObject().put("read", vote.json()))
        }
        for ((id, vote) in unknownVotes) {
            (if (vote.value == 1) extra else unread).add(id)
            stamps.put(id, JSONObject().put("read", vote.json()))
        }
        if (unread.size > 256 || extra.size > 256) throw SyncV3Error("client_state_limit")
        return merged.put("readCursorTimeMs", floor).put("unreadExceptionItemIds", JSONArray(unread))
            .put("extraReadItemIds", JSONArray(extra)).put("itemStamps", stamps)
    }

    private fun JSONObject.noteMetadata(field: String): Any = when (field) {
        "pinned" -> flag(field)
        "title" -> optString(field)
        else -> stringOrNull(field) ?: JSONObject.NULL
    }

    data class Resolution(val original: JSONObject, val copy: JSONObject? = null)

    fun resolve(type: String, local: JSONObject, remote: JSONObject, localHlc: String, remoteHlc: String,
                copyId: String, itemTimes: Map<String, Long> = emptyMap(), noteBase: JSONObject? = null): Resolution {
        val winner = latest(local, remote, localHlc, remoteHlc)
        val mergeHlc = maxOf(localHlc, remoteHlc)
        val merged = when (type) {
            "book_progress" -> bookProgress(local, remote)
            "channel_cursor" -> channelCursor(local, remote, itemTimes)
            "book" -> {
                val deleted = local.optBoolean("deleted") || remote.optBoolean("deleted")
                val result = winner.copyJson().apply {
                    val body = listOf(winner, if (winner === local) remote else local)
                        .firstOrNull { !it.isNull("bodyManifestCid") }
                    if (body != null) for (field in listOf("bodyManifestCid", "catalogCid", "legacyBody", "bodyFormat")) {
                        put(field, body.opt(field) ?: JSONObject.NULL)
                    }
                    put("deleted", deleted)
                }
                if (deleted) compactTombstone(type, result, mergeHlc) else result
            }
            "channel", "folder" -> {
                val deleted = local.optBoolean("deleted") || remote.optBoolean("deleted")
                val result = winner.copyJson().put("deleted", deleted)
                if (deleted) compactTombstone(type, result, mergeHlc) else result
            }
            "note" -> {
                val localDeleted = local.optBoolean("deleted")
                val remoteDeleted = remote.optBoolean("deleted")
                when {
                    localDeleted && remoteDeleted -> return Resolution(compactTombstone("note", winner, mergeHlc))
                    localDeleted && !remoteDeleted -> {
                        val tombstone = compactTombstone("note", local, mergeHlc)
                        val copy = remote.copyJson()
                            .put("noteId", copyId)
                            .put("conflictOfNoteId", remote.getString("noteId"))
                            .put("deleted", false)
                        return Resolution(tombstone, copy)
                    }
                    !localDeleted && remoteDeleted -> {
                        val tombstone = compactTombstone("note", remote, mergeHlc)
                        val copy = local.copyJson()
                            .put("noteId", copyId)
                            .put("conflictOfNoteId", remote.optString("noteId").ifEmpty { local.getString("noteId") })
                            .put("deleted", false)
                        return Resolution(tombstone, copy)
                    }
                    noteBase != null && !noteBase.optBoolean("deleted") &&
                        remote.getString("contentSha256") == noteBase.stringOrNull("contentSha256") &&
                        local.getString("contentSha256") != remote.getString("contentSha256") -> {
                        // Keep the edited body's locators and attachments together. Merge each
                        // metadata field separately, using HLC only for competing metadata edits.
                        local.copyJson().apply {
                            for (field in listOf("title", "folderId", "pinned")) {
                                val before = noteBase.noteMetadata(field)
                                val theirs = remote.noteMetadata(field)
                                val ours = local.noteMetadata(field)
                                if (theirs != before && (ours == before || winner === remote)) put(field, theirs)
                            }
                        }
                    }
                    local.getString("contentSha256") != remote.getString("contentSha256") -> {
                        return Resolution(
                            SyncV3Payload.overlay(type, remote, remote, local, mergeHlc),
                            SyncV3Payload.overlay(type, local, remote, local, mergeHlc)
                                .put("noteId", copyId)
                                .put("conflictOfNoteId", remote.getString("noteId"))
                        )
                    }
                    else -> winner
                }
            }
            "bookmark" -> {
                val localUpdatedHlc = local.optString("updatedHlc").ifEmpty { localHlc }
                val remoteUpdatedHlc = remote.optString("updatedHlc").ifEmpty { remoteHlc }
                val newest = latest(local, remote, localUpdatedHlc, remoteUpdatedHlc)
                if (newest.optBoolean("deleted")) {
                    compactTombstone("bookmark", newest, mergeHlc)
                } else {
                    val removed = listOf(local, remote).flatMap {
                        if (it.isNull("deletedHighlightIds")) emptyList()
                        else it.optJSONArray("deletedHighlightIds")?.strings().orEmpty()
                    }.toSet()
                    val highlights = listOf(newest, if (newest === local) remote else local)
                        .flatMap {
                            if (it.isNull("highlights")) emptyList()
                            else it.optJSONArray("highlights")?.objects().orEmpty()
                        }
                        .distinctBy { it.getString("id") }.filter { it.getString("id") !in removed }
                        .sortedBy { it.getString("id") }
                    newest.copyJson().put("highlights", JSONArray(highlights))
                        .put("deletedHighlightIds", JSONArray(removed.sorted().takeLast(256)))
                }
            }
            else -> throw SyncV3Error("invalid_request")
        }
        return Resolution(SyncV3Payload.overlay(type, merged, remote, local, mergeHlc))
    }
}

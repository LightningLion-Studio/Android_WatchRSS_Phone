package com.lightningstudio.watchrss.phone.syncv3

import org.json.JSONArray
import org.json.JSONObject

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

    fun bookProgress(a: JSONObject, b: JSONObject): JSONObject {
        require(a.getString("bookId") == b.getString("bookId"))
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
            if (newFloor - floor > 4097) throw SyncV3Error("client_state_limit")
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
        if ((listOf(unread, extra) + active.values).any { it.size > 2048 }) throw SyncV3Error("client_state_limit")
        for ((kind, field) in registers) merged.put(field, JSONArray(active.getValue(kind)))
        return merged.put("readMaxOrdinal", floor).put("readMaxHlc", maxHlc)
            .put("unreadExceptions", JSONArray(unread)).put("extraRead", JSONArray(extra)).put("ordinalStamps", stamps)
    }

    data class SparseRead(val floor: Int, val extra: List<Int>, val unread: List<Int>, val starred: List<Int>)

    fun compressRead(chapters: Int, read: Collection<Int>, starred: Collection<Int>): SparseRead {
        require(chapters >= 0 && read.all { it in 1..chapters } && starred.all { it in 1..chapters })
        val set = read.toSortedSet()
        val stars = starred.distinct().sorted()
        var floor = 0
        while (floor < chapters && floor + 1 in set) floor++
        val extra = set.tailSet(floor + 1).toList()
        if (extra.size > 2048) floor = extra[extra.size - 2049]
        val unread = mutableListOf<Int>()
        for (ordinal in 1..floor) {
            if (ordinal !in set) unread.add(ordinal)
            if (unread.size > 2048) throw SyncV3Error("client_state_limit")
        }
        if (stars.size > 2048) throw SyncV3Error("client_state_limit")
        return SparseRead(floor, extra.filter { it > floor }, unread, stars)
    }

    fun channelCursor(a: JSONObject, b: JSONObject, itemTimes: Map<String, Long>): JSONObject {
        val sides = listOf(a, b)
        val merged = latest(a, b, a.getString("readCursorHlc"), b.getString("readCursorHlc")).copyJson()
        val explicit = sides.flatMap { side ->
            side.getJSONObject("itemStamps").keys().asSequence().toList() +
                side.getJSONArray("unreadExceptionItemIds").strings() + side.getJSONArray("extraReadItemIds").strings()
        }.toSet()
        if (!itemTimes.keys.containsAll(explicit)) throw SyncV3Error("client_item_time_unavailable")
        var floor = merged.getLong("readCursorTimeMs")
        val votes = itemTimes.mapValues { (id, time) ->
            sides.maxOf { side ->
                stamp(side, "itemStamps", id, "read") ?: Vote(side.getString("readCursorHlc"),
                    if (time <= side.getLong("readCursorTimeMs")) 1 else 0)
            }
        }
        val beyond = itemTimes.filter { (id, time) -> time > floor && votes.getValue(id).value == 1 }
            .values.sorted()
        if (beyond.size > 256) floor = beyond[beyond.size - 257]
        val unread = sortedSetOf<String>()
        val extra = sortedSetOf<String>()
        val stamps = JSONObject()
        for ((id, time) in itemTimes) {
            val vote = votes.getValue(id)
            if ((time <= floor) == (vote.value == 1)) continue
            (if (time <= floor) unread else extra).add(id)
            stamps.put(id, JSONObject().put("read", vote.json()))
        }
        if (unread.size > 256 || extra.size > 256) throw SyncV3Error("client_state_limit")
        return merged.put("readCursorTimeMs", floor).put("unreadExceptionItemIds", JSONArray(unread))
            .put("extraReadItemIds", JSONArray(extra)).put("itemStamps", stamps)
    }

    data class Resolution(val original: JSONObject, val copy: JSONObject? = null)

    fun resolve(type: String, local: JSONObject, remote: JSONObject, localHlc: String, remoteHlc: String,
                copyId: String, itemTimes: Map<String, Long> = emptyMap()): Resolution {
        val winner = latest(local, remote, localHlc, remoteHlc)
        val merged = when (type) {
            "book_progress" -> bookProgress(local, remote)
            "channel_cursor" -> channelCursor(local, remote, itemTimes)
            "book" -> winner.copyJson().apply {
                val body = listOf(winner, if (winner === local) remote else local)
                    .firstOrNull { !it.isNull("bodyManifestCid") }
                if (body != null) for (field in listOf("bodyManifestCid", "catalogCid", "legacyBody", "bodyFormat")) {
                    put(field, body.opt(field) ?: JSONObject.NULL)
                }
                put("deleted", local.optBoolean("deleted") || remote.optBoolean("deleted"))
            }
            "channel", "folder" -> winner.copyJson()
                .put("deleted", local.optBoolean("deleted") || remote.optBoolean("deleted"))
            "note" -> {
                if (local.optBoolean("deleted")) return Resolution(winner)
                if (remote.optBoolean("deleted") || local.getString("contentSha256") != remote.getString("contentSha256")) {
                    return Resolution(remote, local.copyJson().put("noteId", copyId)
                        .put("conflictOfNoteId", remote.getString("noteId")))
                }
                winner
            }
            "bookmark" -> {
                val newest = latest(local, remote, local.getString("updatedHlc"), remote.getString("updatedHlc"))
                val removed = listOf(local, remote).flatMap { it.optJSONArray("deletedHighlightIds")?.strings().orEmpty() }.toSet()
                val highlights = listOf(newest, if (newest === local) remote else local)
                    .flatMap { it.optJSONArray("highlights")?.objects().orEmpty() }
                    .distinctBy { it.getString("id") }.filter { it.getString("id") !in removed }
                    .sortedBy { it.getString("id") }
                newest.copyJson().put("highlights", JSONArray(highlights))
                    .put("deletedHighlightIds", JSONArray(removed.sorted().takeLast(256)))
            }
            else -> throw SyncV3Error("invalid_request")
        }
        return Resolution(merged)
    }
}

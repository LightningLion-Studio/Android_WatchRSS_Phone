package com.lightningstudio.watchrss.phone.syncv3

import android.database.Cursor
import com.lightningstudio.watchrss.phone.data.book.BookSync
import com.lightningstudio.watchrss.phone.data.db.PhoneCompanionDatabase
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.roundToInt

/** Entity inputs selected from the phone model. The caller holds a consistent Room read window. */
internal class SyncV3PhoneProjection(private val database: PhoneCompanionDatabase, private val deviceId: String) {
    private val sql get() = database.openHelper.readableDatabase

    /** Start from the three indexed save registers and exclude all book-owned chapter rows. */
    fun bookmarkIds(after: String, limit: Int = 128): List<String> {
        require(limit in 1..256)
        return sql.query(
            """SELECT saved.articleId FROM (
                   SELECT articleId FROM phone_articles WHERE favoriteSaved=1 AND articleId>?
                   UNION SELECT articleId FROM phone_articles WHERE watchLaterSaved=1 AND articleId>?
                   UNION SELECT articleId FROM phone_articles WHERE independentSaved=1 AND articleId>?
               ) saved
               WHERE NOT EXISTS(SELECT 1 FROM imported_book_chapters chapter WHERE chapter.articleId=saved.articleId)
               ORDER BY saved.articleId LIMIT ?""",
            arrayOf<Any>(after, after, after, limit)
        ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getString(0)) } }
    }

    fun bookProgress(book: JSONObject, prior: JSONObject? = null): SyncV3Entity? {
        val id = book.getString("bookId")
        val count = book.getInt("chapterCount")
        require(count in 1..100_000)
        val read = sortedSetOf<Int>()
        val starred = sortedSetOf<Int>()
        val readTimes = LongArray(count + 1)
        val starTimes = LongArray(count + 1)
        var ordinal = 0
        var cursorTime = 0L
        var cursorOffset = 0L
        var micros = 0
        fun update(index: Int, isRead: Boolean, progress: Double, offset: Long, updated: Long,
                   isStarred: Boolean, starTime: Long) {
            require(index in 1..count && progress.isFinite())
            if (updated >= readTimes[index]) {
                readTimes[index] = updated
                if (isRead) read.add(index) else read.remove(index)
            }
            if (starTime >= starTimes[index]) {
                starTimes[index] = starTime
                if (isStarred) starred.add(index) else starred.remove(index)
            }
            if (updated > 0 && (updated > cursorTime || updated == cursorTime && index > ordinal)) {
                cursorTime = updated
                ordinal = index
                cursorOffset = offset
                micros = (progress.coerceIn(0.0, 1.0) * 1_000_000).roundToInt()
            }
        }
        fun rows(query: String, visit: (Cursor) -> Unit) {
            sql.query(query, arrayOf(id)).use { cursor -> while (cursor.moveToNext()) visit(cursor) }
        }
        rows("""SELECT chapterIndex,stateJson FROM imported_book_reading
            WHERE bookId=? ORDER BY chapterIndex""") { row ->
            val fields = JSONObject(row.getString(1))
            update(row.getInt(0), fields.getBoolean("isRead"), fields.getDouble("readingProgress"),
                fields.getLong("readingPositionBytes"), fields.getLong("readingPositionChangedAt"),
                fields.optBoolean("favoriteSaved"), fields.optLong("favoriteChangedAt"))
        }
        rows("""SELECT c.chapterIndex,a.isRead,a.readingProgress,a.readingPositionBytes,
                CASE WHEN a.readingPositionChangedAt>0 THEN a.readingPositionChangedAt
                     WHEN a.isRead=1 OR a.readingProgress>0 THEN a.updatedAt ELSE 0 END,
                a.favoriteSaved,a.favoriteChangedAt
            FROM imported_book_chapters c JOIN phone_articles a ON a.articleId=c.articleId
            WHERE c.bookId=? AND (a.isRead=1 OR a.readingProgress>0 OR a.readingPositionChangedAt>0
                OR a.favoriteSaved=1 OR a.favoriteChangedAt>0)
            ORDER BY c.chapterIndex""") { row ->
            update(row.getInt(0), row.getInt(1) != 0, row.getDouble(2), row.getLong(3), row.getLong(4),
                row.getInt(5) != 0, row.getLong(6))
        }
        val sparse = SyncV3Merge.compressRead(count, read, starred)
        val deleted = BookSync.deletions(book).sorted()
        if (deleted.size > 2048) throw SyncV3Error("client_state_limit")
        val floorTime = if (sparse.ranges != null) {
            read.maxOfOrNull { readTimes[it] } ?: 0
        } else {
            (1..sparse.floor).asSequence().filter { it in read }.maxOfOrNull { readTimes[it] } ?: 0
        }
        val stamps = JSONObject()
        fun stamp(index: Int, field: String, at: Long, value: Int) {
            val key = index.toString()
            val fields = stamps.optJSONObject(key) ?: JSONObject().also { stamps.put(key, it) }
            fields.put(field, JSONObject().put("hlc", hlc(at)).put("v", value))
        }
        for (index in sparse.extra) stamp(index, "read", readTimes[index], 1)
        for (index in sparse.unread) stamp(index, "read", readTimes[index], 0)
        for (index in sparse.starred) stamp(index, "starred", starTimes[index], 1)
        if (prior != null) for (index in 1..count) {
            if (index in read || readTimes[index] <= stampTime(prior.getString("readMaxHlc"))) continue
            stamp(index, "read", readTimes[index], 0)
        }
        val deletionsAt = book.optLong("deletionClock")
        for (index in deleted) stamp(index, "deleted", deletionsAt, 1)
        val unstarred = (1..count).asSequence().filter { starTimes[it] > 0 && it !in starred }
            .sortedWith(compareByDescending<Int> { starTimes[it] }.thenByDescending { it }).take(256)
        for (index in unstarred) stamp(index, "starred", starTimes[index], 0)
        val payload = JSONObject().put("bookId", id).put("currentOffsetBytes", cursorOffset)
            .put("currentOrdinal", ordinal).put("currentProgressMicros", micros).put("cursorHlc", hlc(cursorTime))
            .put("readMaxOrdinal", sparse.floor).put("readMaxHlc", hlc(floorTime))
            .put("extraRead", JSONArray(sparse.extra)).put("unreadExceptions", JSONArray(sparse.unread))
            .put("starredOrdinals", JSONArray(sparse.starred)).put("deletedOrdinals", JSONArray(deleted))
            .put("ordinalStamps", stamps)
        if (sparse.ranges != null) {
            payload.put("readRanges", SyncV3Merge.rangesToJson(sparse.ranges))
        }
        val latest = maxOf(cursorTime, deletionsAt, starTimes.max())
        if (prior == null && latest == 0L && read.isEmpty() && starred.isEmpty() && deleted.isEmpty()) return null
        return SyncV3Entity(SyncV3EntityKey("book_progress", id), "0",
            hlc(latest), if (prior == null) payload else SyncV3Merge.bookProgress(prior, payload))
    }

    private fun hlc(time: Long): String {
        require(time in 0..9_999_999_999_999L)
        return String.format(Locale.ROOT, "%013d-0000-%s", time, deviceId)
    }
}

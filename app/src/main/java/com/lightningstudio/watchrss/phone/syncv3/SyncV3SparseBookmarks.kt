package com.lightningstudio.watchrss.phone.syncv3

import androidx.sqlite.db.SupportSQLiteDatabase
import com.lightningstudio.watchrss.phone.data.model.ImportedContentIds

/** Detached V2 RSS states only retain the feed and SHA-256(articleId).
 * Keep the original entityId + itemId. Match at adoption and after feed refresh. */
internal class SyncV3SparseBookmarks(private val db: SupportSQLiteDatabase) {
    private fun sparse(entity: SyncV3Entity) = entity.key.type == "bookmark" && !entity.deleted &&
        entity.payload.stringOrNull("url").isNullOrBlank() && entity.payload.stringOrNull("channelId") != null

    fun unresolved(rows: Collection<SyncV3Entity>) = rows.any(::sparse)

    fun resolve(rows: Map<SyncV3EntityKey, SyncV3Entity>): List<SyncV3Entity> {
        val pending = rows.values.filter(::sparse)
        if (pending.isEmpty()) return emptyList()
        val resolved = mutableListOf<SyncV3Entity>()
        val existing = rows.values.filter { it.key.type == "bookmark" && !sparse(it) }
            .map { it.payload.stringOrNull("channelId") to it.payload.stringOrNull("articleId") }.toSet()
        for ((channel, entries) in pending.groupBy { it.payload.getString("channelId") }) {
            val source = rows[SyncV3EntityKey("channel", channel)]?.takeUnless { it.deleted }?.payload ?: continue
            val url = source.stringOrNull("url") ?: source.stringOrNull("canonicalUrl") ?: continue
            val byHash = buildMap {
                for (entry in entries) {
                    entry.payload.stringOrNull("articleId")?.let { put(it, entry) }
                    entry.payload.stringOrNull("itemId")?.let { put(it, entry) }
                }
            }
            val matches = mutableListOf<Triple<SyncV3Entity, String, String>>()
            db.query("""SELECT articleId,url FROM phone_articles a WHERE rssSourceUrl=? AND deleted=0
                AND NOT EXISTS(SELECT 1 FROM imported_book_chapters c WHERE c.articleId=a.articleId)""",
                arrayOf(url)).use { cursor ->
                while (cursor.moveToNext()) {
                    val articleId = cursor.getString(0)
                    val match = byHash[v3Cid(articleId.toByteArray(Charsets.UTF_8))] ?: continue
                    val link = cursor.getString(1)
                    if ((channel to articleId) in existing || link.isNullOrBlank() || ImportedContentIds.isImportedContentUrl(link)) continue
                    matches.add(Triple(match, articleId, link))
                }
            }
            for ((entity, article, link) in matches) {
                val p = entity.payload
                val at = p.optLong("savedAtMs").takeIf { it > 0 } ?: stampTime(entity.hlc)
                for ((local, remote) in listOf("favorite" to "starred", "watchLater" to "readLater", "independent" to "independent")) {
                    // V2 rss-state has no independent register. A default false in a
                    // migrated sparse bookmark is not a removal of a local save.
                    if (!p.has(remote) || (local == "independent" && !p.flag(remote))) continue
                    db.execSQL("""UPDATE phone_articles SET ${local}Saved=?, ${local}ChangedAt=?
                        WHERE articleId=? AND rssSourceUrl=? AND ${local}ChangedAt<=?""",
                        arrayOf<Any>(if (p.flag(remote)) 1 else 0, at, article, url, at))
                }
                resolved.add(entity.copy(payload = p.copyJson().put("articleId", article).put("url", link)))
            }
        }
        return resolved
    }
}

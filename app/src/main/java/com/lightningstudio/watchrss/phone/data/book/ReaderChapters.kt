package com.lightningstudio.watchrss.phone.data.book

import com.lightningstudio.watchrss.phone.data.db.PhoneArticleDao
import com.lightningstudio.watchrss.phone.data.db.PhoneArticleEntity
import com.lightningstudio.watchrss.phone.data.db.PhoneRssSourceDao
import com.lightningstudio.watchrss.phone.data.model.ImportedContentIds
import org.json.JSONObject

private val chapterNumber = Regex("""^(\d+)(?:-|/|$)""")

internal fun PhoneArticleEntity.isReaderChapter(): Boolean {
    val source = rssSourceUrl?.trimEnd('/') ?: return false
    if (deleted || articleId.isBlank() || ImportedContentIds.isImportedTextArticleUrl(url)) return false
    return source.startsWith(ImportedContentIds.TXT_NOVEL_SOURCE_ROOT_URL + "/") ||
        source.startsWith(ImportedContentIds.EPUB_SOURCE_ROOT_URL + "/") ||
        source.startsWith(ImportedContentIds.ROOT_SOURCE_URL + "/epub/") ||
        source.startsWith("watchrss://book/")
}

internal sealed interface ChapterLink {
    data object End : ChapterLink
    data object Missing : ChapterLink
    data class Target(
        val id: String, val source: String, val url: String, val title: String,
        val bookId: String?, val index: Int, val contentHash: String
    ) : ChapterLink {
        fun matches(row: PhoneArticleEntity) = row.isReaderChapter() && row.articleId == id &&
            row.rssSourceUrl == source && row.url == url
    }
}

internal data class ReaderChapters(val previous: ChapterLink, val next: ChapterLink) {
    companion object {
        val Unavailable = ReaderChapters(ChapterLink.Missing, ChapterLink.Missing)
    }
}

private fun PhoneArticleEntity.link(bookId: String?, index: Int) =
    ChapterLink.Target(articleId, requireNotNull(rssSourceUrl), url, title, bookId, index, contentHash)

private fun PhoneArticleEntity.urlIndex(source: String): Int? {
    if (!isReaderChapter() || rssSourceUrl != source) return null
    val prefix = source.trimEnd('/') + "/chapter/"
    if (!url.startsWith(prefix)) return null
    return chapterNumber.find(url.substring(prefix.length))?.groupValues?.get(1)?.toIntOrNull()
}

/** Legacy imports can have gaps (empty spine entries) and ordinals beyond four digits. */
internal fun localReaderChapters(current: PhoneArticleEntity, rows: List<PhoneArticleEntity>): ReaderChapters {
    val source = current.rssSourceUrl ?: return ReaderChapters.Unavailable
    val at = current.urlIndex(source) ?: return ReaderChapters.Unavailable
    var previous: ChapterLink.Target? = null
    var next: ChapterLink.Target? = null
    var found = false
    for (row in rows) {
        val index = row.urlIndex(source) ?: continue
        when {
            index == at -> {
                if (found || row.articleId != current.articleId || row.url != current.url) return ReaderChapters.Unavailable
                found = true
            }
            index < at && (previous == null || index > previous.index) -> previous = row.link(null, index)
            index > at && (next == null || index < next.index) -> next = row.link(null, index)
        }
    }
    if (!found) return ReaderChapters.Unavailable
    fun unique(target: ChapterLink.Target?): ChapterLink = when {
        target == null -> ChapterLink.End
        rows.any { it.articleId != target.id && it.urlIndex(source) == target.index } -> ChapterLink.Missing
        else -> target
    }
    return ReaderChapters(unique(previous), unique(next))
}

/** Use only metadata. A missing registered chapter is not permission to jump past it. */
internal suspend fun readerChapters(
    current: PhoneArticleEntity, articles: PhoneArticleDao, sources: PhoneRssSourceDao, books: BookDao?
): ReaderChapters {
    if (!current.isReaderChapter()) return ReaderChapters.Unavailable
    val source = requireNotNull(current.rssSourceUrl)
    if (sources.getByUrl(source)?.deleted == true) return ReaderChapters.Unavailable
    val row = articles.getBodyMetadataById(current.articleId) ?: return ReaderChapters.Unavailable
    if (row.deleted || row.url != current.url || row.rssSourceUrl != source || row.contentHash != current.contentHash)
        return ReaderChapters.Unavailable
    val mapping = books?.chapterByArticle(current.articleId)
    if (mapping == null) {
        val links = localReaderChapters(current, articles.getBodyMetadataBySource(source))
        suspend fun unregistered(link: ChapterLink) =
            if (link is ChapterLink.Target && books?.chapterByArticle(link.id) != null) ChapterLink.Missing else link
        return ReaderChapters(unregistered(links.previous), unregistered(links.next))
    }
    val book = books.get(mapping.bookId) ?: return ReaderChapters.Unavailable
    val state = JSONObject(book.stateJson)
    val count = state.getInt("chapterCount")
    val deleted = BookSync.deletions(state)
    if (state.getString("bookId") != mapping.bookId || state.getBoolean("deleted") ||
        mapping.chapterIndex !in 1..count || mapping.chapterIndex in deleted) return ReaderChapters.Unavailable
    suspend fun neighbor(step: Int): ChapterLink {
        var index = mapping.chapterIndex
        while (true) {
            index += step
            if (index !in 1..count) return ChapterLink.End
            if (index in deleted) continue
            val id = books.chapterAt(mapping.bookId, index)?.articleId ?: return ChapterLink.Missing
            val target = articles.getBodyMetadataById(id) ?: return ChapterLink.Missing
            if (target.deleted) continue
            if (!target.isReaderChapter() || target.rssSourceUrl != source) return ChapterLink.Missing
            return target.link(mapping.bookId, index)
        }
    }
    return ReaderChapters(neighbor(-1), neighbor(1))
}

package com.lightningstudio.watchrss.phone

import com.lightningstudio.watchrss.phone.account.PhoneAccountRepository
import com.lightningstudio.watchrss.phone.data.book.BodyAuthority
import com.lightningstudio.watchrss.phone.data.book.ChapterLink
import com.lightningstudio.watchrss.phone.data.db.PhoneArticleEntity
import com.lightningstudio.watchrss.phone.data.local.isArticleContentMarker
import com.lightningstudio.watchrss.phone.data.repo.PhoneCompanionRepository
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal class ReaderChapterNavigation(
    val load: suspend (String) -> PhoneArticleEntity?,
    val repository: PhoneCompanionRepository? = null,
    val replace: (ArticleReaderBody) -> Unit
)

/** The generation also changes on logout/relogin to the same account. Local reading needs no login. */
internal class ReaderChapterSession(private val account: PhoneAccountRepository) {
    private val generation = account.cloudAuthentication().generation
    fun current() = !account.cloudSessionChanging && generation == account.cloudAuthentication().generation
    var job: Job? = null
}

internal const val CHAPTER_CHANGED = "章节目录已变化，请重试"
internal const val CHAPTER_LOAD_FAILED = "章节加载失败，请重试"

/** Keep the current reader intact until the destination has usable, parsed content. */
internal suspend fun openReaderChapter(
    current: PhoneArticleEntity,
    direction: ChapterDirection,
    target: ChapterLink.Target,
    repository: PhoneCompanionRepository,
    navigation: ReaderChapterNavigation,
    currentReader: () -> Boolean,
    save: suspend () -> Boolean
): String? {
    suspend fun stillCurrent(): Boolean {
        currentCoroutineContext().ensureActive()
        return currentReader()
    }

    if (!stillCurrent()) return CHAPTER_CHANGED
    if (target.id == current.articleId || target.source != current.rssSourceUrl ||
        direction.destination(repository.readerChapters(current)) != target || !stillCurrent()) return CHAPTER_CHANGED
    val article = navigation.load(target.id) ?: return CHAPTER_LOAD_FAILED
    if (!stillCurrent() || !target.matches(article)) return CHAPTER_CHANGED
    // Display hydration falls back to an excerpt when the backing file is missing.
    if ((article.contentText.isBlank() && article.contentHtml.isNullOrBlank()) ||
        isArticleContentMarker(article.contentText) || isArticleContentMarker(article.contentHtml) ||
        !repository.hasReadableImportedArticleBody(target.id) ||
        !withContext(Dispatchers.Default) { BodyAuthority.accepts(article) }) return CHAPTER_LOAD_FAILED
    val prepared = article.prepareReaderContent()
    if (prepared.readingUnits.totalUnits <= 0) return CHAPTER_LOAD_FAILED
    if (!stillCurrent()) return CHAPTER_CHANGED
    // The new page may fit on a single screen. Its very first touch can already be a return pull.
    val chapters = repository.readerChapters(article)
    val reverse = if (direction == ChapterDirection.Next) chapters.previous else chapters.next
    if (reverse !is ChapterLink.Target || !reverse.matches(current) || !stillCurrent()) return CHAPTER_CHANGED
    if (!save()) return "阅读进度保存失败，请重试"
    // Body repair, cloud sync or a deletion may have changed the directory during the read.
    val loadedTarget = target.copy(contentHash = article.contentHash)
    if (!stillCurrent() || direction.destination(repository.readerChapters(current)) != loadedTarget ||
        !stillCurrent()) return CHAPTER_CHANGED
    navigation.replace(ArticleReaderBody(article, null, prepared, chapters))
    return null
}

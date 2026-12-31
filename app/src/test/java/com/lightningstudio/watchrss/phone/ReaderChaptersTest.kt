package com.lightningstudio.watchrss.phone

import androidx.room.Room
import com.lightningstudio.watchrss.phone.data.book.BookChapterEntity
import com.lightningstudio.watchrss.phone.data.book.BookEntity
import com.lightningstudio.watchrss.phone.data.book.BookSync
import com.lightningstudio.watchrss.phone.data.book.ChapterLink
import com.lightningstudio.watchrss.phone.data.book.ImportedBookStore
import com.lightningstudio.watchrss.phone.data.book.ReaderChapters
import com.lightningstudio.watchrss.phone.data.book.isReaderChapter
import com.lightningstudio.watchrss.phone.data.book.localReaderChapters
import com.lightningstudio.watchrss.phone.data.db.PhoneArticleEntity
import com.lightningstudio.watchrss.phone.data.db.PhoneCompanionDatabase
import com.lightningstudio.watchrss.phone.data.db.PhoneRssSourceEntity
import com.lightningstudio.watchrss.phone.data.local.ARTICLE_CONTENT_MARKER_PREFIX
import com.lightningstudio.watchrss.phone.data.local.FileArticleContentStore
import com.lightningstudio.watchrss.phone.data.model.ImportedContentIds
import com.lightningstudio.watchrss.phone.data.repo.PhoneCompanionRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.math.roundToLong

private val bookSource = ImportedContentIds.txtNovelSourceUrl("test-book")
private fun chapter(n: Int, source: String = bookSource) = PhoneArticleEntity(
    "chapter-$n", "phone", "$source/chapter/" + n.toString().padStart(4, '0') + "-key",
    "第 $n 章", "book", "excerpt", null, "第一段\n第二段 · $n", null, "hash-$n", 10000L - n, 1,
    false, 0, 0, source, "book", false, 0, 0, false, 0, 0, false, 0
)

class ReaderChaptersTest {
    @Test fun legacyLocalImportsUseOrdinalAcrossPaddingGapsAndUnsortedRows() {
        for (source in listOf(bookSource, ImportedContentIds.epubSourceUrl("book"),
            ImportedContentIds.ROOT_SOURCE_URL + "/epub/legacy")) {
            val at = chapter(9999, source)
            val rows = listOf(
                chapter(10001, source), chapter(9995, source), chapter(9998, source).copy(deleted = true),
                chapter(9997, source), chapter(10000, source), chapter(9998, "watchrss://book/other"), at
            )
            val links = localReaderChapters(at, rows)
            assertEquals("chapter-9997", (links.previous as ChapterLink.Target).id)
            assertEquals("chapter-10000", (links.next as ChapterLink.Target).id)
            assertEquals(ChapterLink.End, localReaderChapters(rows[1], rows).previous)
            assertEquals(ChapterLink.End, localReaderChapters(rows[0], rows).next)
        }
    }

    @Test fun ambiguousOrdinalsMissingCurrentAndNonBooksCannotNavigate() {
        val current = chapter(1)
        val next = chapter(2)
        val duplicate = next.copy(articleId = "another", url = "$bookSource/chapter/2/other")
        val rows = listOf(current, next, duplicate)
        assertEquals(ChapterLink.Missing, localReaderChapters(current, rows).next)
        assertEquals(ReaderChapters.Unavailable, localReaderChapters(next, rows))
        assertEquals(ReaderChapters.Unavailable, localReaderChapters(current, listOf(next)))
        assertEquals(ReaderChapters.Unavailable, localReaderChapters(current.copy(url = "https://example.org/entry"), rows))
        for (row in listOf(
            chapter(1, "https://example.org/rss"), chapter(1, ImportedContentIds.ROOT_SOURCE_URL),
            current.copy(url = ImportedContentIds.txtArticleUrl("notes")),
            current.copy(url = "watchrss://import/online-v1/" + "a".repeat(64)),
            current.copy(rssSourceUrl = null), current.copy(deleted = true)
        )) assertFalse(row.isReaderChapter())
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class ReaderChapterNavigationTest {
    @get:Rule val files = TemporaryFolder()
    private fun database() = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), PhoneCompanionDatabase::class.java)
        .allowMainThreadQueries().build()
    private fun repositoryFor(db: PhoneCompanionDatabase): PhoneCompanionRepository {
        val bodyStore = FileArticleContentStore(files.newFolder())
        return PhoneCompanionRepository(
            db.phoneSavedItemDao(), db.phoneArticleDao(), db.phoneRssSourceDao(), "phone",
            books = ImportedBookStore(db, files.newFolder(), bodyStore, "phone"),
            articleContentStore = bodyStore
        )
    }
    private val db = database()
    private val repository by lazy { repositoryFor(db) }
    private val current = chapter(1)
    private val next = chapter(2).copy(readingProgress = .4f)
    private var opened: ArticleReaderBody? = null
    private var saves = 0
    private var valid = true
    private val bookId = BookSync.id("a".repeat(64))

    @After fun close() = db.close()

    @Test fun chapterizedTxtAndReceivedBookPackageUseTheirOwnArticleIds() = runBlocking<Unit> {
        suspend fun readFirstChapter(db: PhoneCompanionDatabase, repo: PhoneCompanionRepository): String {
            val rows = db.bookDao().chapters()
            assertEquals(3, rows.size)
            val first = requireNotNull(repo.getArticleForReading(rows.first().articleId))
            val link = repo.readerChapters(first).next as ChapterLink.Target
            assertEquals(rows[1].articleId, link.id)
            var body: ArticleReaderBody? = null
            val navigation = ReaderChapterNavigation(repo::getArticleForReading, repo) { body = it }
            assertNull(openReaderChapter(first, ChapterDirection.Next, link, repo, navigation, { true }) {
                repo.updateArticleReadingProgress(first.articleId, 1f)
                true
            })
            assertTrue(requireNotNull(body?.article).contentText.contains("第二章"))
            assertEquals(1f, requireNotNull(repo.getArticleForReading(first.articleId)).readingProgress, 0f)
            return rows.first().bookId
        }

        val text = listOf("第一章", "第二章", "第三章").joinToString("\n") { heading ->
            heading + "\n" + "一二三四五六七八九十".repeat(40)
        }
        val file = repository.inspectLocalContentImport("合成.txt", "text/plain", text.toByteArray())
        repository.confirmLocalContentImport(repository.useTxtChapterImport(file), null)
        val id = readFirstChapter(db, repository)
        val original = requireNotNull(repository.books?.packageFile(id))
        val receivedDb = database()
        try {
            val received = repositoryFor(receivedDb)
            requireNotNull(received.books).receivePackage(id, original)
            assertEquals(id, readFirstChapter(receivedDb, received))
        } finally {
            receivedDb.close()
        }
    }

    private suspend fun directory(
        rows: List<PhoneArticleEntity>,
        removed: List<Int> = emptyList(),
        count: Int = rows.size,
        deleted: Boolean = false
    ) {
        val state = JSONObject().put("bookId", bookId).put("sourceUrl", rows.first().rssSourceUrl)
            .put("deleted", deleted).put("chapterCount", count).put("deletedChapters", JSONArray(removed))
        db.bookDao().put(BookEntity(bookId, state.toString()))
        db.bookDao().putChapters(rows.mapIndexed { i, row -> BookChapterEntity(bookId, i + 1, row.articleId) })
    }

    @Test fun cloudOrderBeatsUrlAndSkipsOnlyExplicitlyRemovedChapters() = runBlocking<Unit> {
        val source = "watchrss://book/$bookId"
        val rows = listOf(9, 7, 3, 5).map { chapter(it, source) }
        db.phoneArticleDao().upsertAll(rows.reversed())
        directory(rows, removed = listOf(2))
        val neighbors = repository.readerChapters(rows[2])
        val previous = neighbors.previous as ChapterLink.Target
        assertEquals(bookId, previous.bookId)
        assertEquals(rows[0].articleId, previous.id)
        assertEquals(rows[3].articleId, (neighbors.next as ChapterLink.Target).id)
        assertEquals(ReaderChapters.Unavailable, repository.readerChapters(rows[1]))
        assertEquals(ChapterLink.End, repository.readerChapters(rows.last()).next)
        directory(rows, deleted = true)
        assertEquals(ReaderChapters.Unavailable, repository.readerChapters(rows[0]))
    }

    @Test fun missingMappingsMissingRowsCrossChannelAndDeletedSourcesNeverJump() = runBlocking<Unit> {
        db.phoneArticleDao().upsertAll(listOf(current, chapter(3)))
        directory(listOf(current), count = 3)
        assertEquals(ChapterLink.Missing, repository.readerChapters(current).next)
        directory(listOf(current, next, chapter(3)))
        assertEquals(ChapterLink.Missing, repository.readerChapters(current).next)
        db.phoneArticleDao().upsertAll(listOf(chapter(2, ImportedContentIds.epubSourceUrl("other"))))
        assertEquals(ChapterLink.Missing, repository.readerChapters(current).next)
        db.phoneRssSourceDao().upsert(PhoneRssSourceEntity(
            bookSource, "phone", "book", "", null, null, 1, 1, 0, false, true, 1
        ))
        assertEquals(ReaderChapters.Unavailable, repository.readerChapters(current))
    }

    private suspend fun turn(
        row: PhoneArticleEntity = next,
        load: suspend (String) -> PhoneArticleEntity? = repository::getArticleForReading,
        save: suspend () -> Boolean = { saves++; true }
    ): String? {
        db.phoneArticleDao().upsertAll(listOf(current, row))
        val target = repository.readerChapters(current).next as ChapterLink.Target
        val navigation = ReaderChapterNavigation(load, repository) {
            assertNull(opened)
            opened = it
        }
        return openReaderChapter(current, ChapterDirection.Next, target, repository, navigation, { valid }, save)
    }

    @Test fun savesOldChapterAndHandsOffParsedBodyWithTargetProgressExactlyOnce() = runBlocking<Unit> {
        val calls = mutableListOf<String>()
        val failure = turn(load = {
            calls += it
            repository.getArticleForReading(it)
        }, save = {
            assertNull(opened)
            repository.updateArticleReadingProgress(current.articleId, 1f)
            calls += "saved"
            true
        })
        assertNull(failure)
        assertEquals(listOf(next.articleId, "saved"), calls)
        // Opening an old percentage-only row also fills in its byte offset.
        assertEquals(next.copy(
            readingPositionBytes = (next.contentText.toByteArray().size * next.readingProgress.toDouble()).roundToLong(),
            readingPositionContentHash = next.contentHash
        ), opened?.article)
        assertEquals(current.articleId, (opened?.chapters?.previous as ChapterLink.Target).id)
        assertTrue(requireNotNull(opened?.prepared).readingUnits.totalUnits > 0)
        val saved = requireNotNull(db.phoneArticleDao().getById(current.articleId))
        assertEquals(1f, saved.readingProgress, 0f)
        assertEquals(current.contentText.toByteArray().size.toLong(), saved.readingPositionBytes)
        assertEquals(.4f, requireNotNull(db.phoneArticleDao().getById(next.articleId)).readingProgress, 0f)
    }

    @Test fun missingOrExcerptOnlyBodiesNeverReplaceTheReader() = runBlocking<Unit> {
        assertEquals(CHAPTER_LOAD_FAILED, turn(load = { null }))
        assertEquals(CHAPTER_LOAD_FAILED, turn(load = { next.copy(contentText = " ") }))
        assertEquals(CHAPTER_LOAD_FAILED, turn(row = next.copy(contentText = next.excerpt)))
        val broken = next.copy(contentText = ARTICLE_CONTENT_MARKER_PREFIX + "missing.txt")
        assertEquals(CHAPTER_LOAD_FAILED, turn(row = broken, load = { broken.copy(contentText = broken.excerpt) }))
        assertNull(opened)
        assertEquals(0, saves)
    }

    @Test fun mismatchedOrExpiredSessionCannotSaveOrReplace() = runBlocking<Unit> {
        assertEquals(CHAPTER_CHANGED, turn(load = { current }))
        assertEquals(CHAPTER_CHANGED, turn(load = { next.copy(rssSourceUrl = "watchrss://book/other") }))
        assertEquals(CHAPTER_CHANGED, turn(load = { valid = false; next }))
        assertEquals(CHAPTER_CHANGED, turn(load = { error("stale reader must not start loading") }))
        assertEquals(0, saves)
        assertNull(opened)
    }

    @Test fun changesDuringSaveFailClosedAndCancellationPropagates() = runBlocking<Unit> {
        assertEquals("阅读进度保存失败，请重试", turn(save = { false }))
        assertEquals(CHAPTER_CHANGED, turn(save = { valid = false; true }))
        valid = true
        assertEquals(CHAPTER_CHANGED, turn(save = {
            db.phoneArticleDao().upsertAll(listOf(next.copy(contentHash = "replacement")))
            true
        }))
        assertEquals(CHAPTER_CHANGED, turn(save = {
            db.phoneArticleDao().upsertAll(listOf(next.copy(deleted = true)))
            true
        }))
        try {
            turn(load = { throw CancellationException("reader closed") })
            error("cancellation swallowed")
        } catch (_: CancellationException) {
            assertNull(opened)
        }
    }

    @Test fun legitimateCloudRepairCanChangeBodyDuringLoad() = runBlocking<Unit> {
        val repaired = next.copy(contentText = "repaired", contentHash = "new-body")
        assertNull(turn(row = next.copy(contentText = ""), load = {
            db.phoneArticleDao().upsertAll(listOf(repaired))
            repaired
        }))
        assertEquals(repaired, opened?.article)
        assertEquals(1, saves)
    }
}

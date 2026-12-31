package com.lightningstudio.watchrss.phone

import androidx.activity.compose.setContent
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.lightningstudio.watchrss.phone.data.book.BookChapterEntity
import com.lightningstudio.watchrss.phone.data.book.BookEntity
import com.lightningstudio.watchrss.phone.data.book.BookSync
import com.lightningstudio.watchrss.phone.data.book.ImportedBookStore
import com.lightningstudio.watchrss.phone.data.db.PhoneArticleEntity
import com.lightningstudio.watchrss.phone.data.db.PhoneCompanionDatabase
import com.lightningstudio.watchrss.phone.data.importer.WebArticleImporter
import com.lightningstudio.watchrss.phone.data.model.ImportedContentIds
import com.lightningstudio.watchrss.phone.data.repo.PhoneCompanionRepository
import com.lightningstudio.watchrss.phone.test.RealDataTestHelper
import com.lightningstudio.watchrss.phone.ui.InlineArticleReaderPane
import com.lightningstudio.watchrss.phone.ui.theme.WatchRssPhoneTheme
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.runner.RunWith

/**
 * Run on an unlocked phone emulator with the debug and androidTest APKs installed.
 * ./gradlew :app:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=com.lightningstudio.watchrss.phone.ReaderChapterOverscrollDeviceTest
 *
 * Like MembershipQrCheckoutTest, host production Compose content before onboarding.
 * Only the test repository owns these books. Never seed or clear the app's library.
 */
@RunWith(AndroidJUnit4::class)
class ReaderChapterOverscrollDeviceTest {
    private val compose = createAndroidComposeRule<ContactDeveloperActivity>()
    private lateinit var db: PhoneCompanionDatabase
    private lateinit var repository: PhoneCompanionRepository
    private var expectChapterGestures = true
    private val library = object : ExternalResource() {
        private lateinit var directory: File

        override fun before() {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            directory = Files.createTempDirectory(context.cacheDir.toPath(), "chapter-gestures-").toFile()
            db = Room.inMemoryDatabaseBuilder(context, PhoneCompanionDatabase::class.java).build()
            repository = PhoneCompanionRepository(
                db.phoneSavedItemDao(), db.phoneArticleDao(), db.phoneRssSourceDao(), DEVICE,
                syncChangeLogDao = db.syncChangeLogDao(),
                appMetaDao = db.appMetaDao(),
                books = ImportedBookStore(db, directory, null, DEVICE)
            )
        }

        override fun after() {
            db.close()
            directory.deleteRecursively()
        }
    }

    // Stop the reader and its observers before closing the in-memory database.
    @get:Rule val rules: RuleChain = RuleChain.outerRule(library).around(compose)

    @Test fun bottomThenTopSwitchOnlyOnReleaseAndRestoreReadingPosition() {
        val chapters = chapters()
        open(chapters, 2)
        bottom(2)
        drag(-34)
        hint("继续上滑，阅读下一章")
        move(-148)
        hint("松开阅读下一章")
        paragraphVisible(2, LINES)
        release()
        awaitParagraph(3, 1)
        assertAtTopOfLongChapter()

        val source = chapters[1]
        val saved = runBlocking { requireNotNull(db.phoneArticleDao().getById(source.articleId)) }
        assertEquals(1f, saved.readingProgress, 0f)
        assertEquals(source.contentText.toByteArray().size.toLong(), saved.readingPositionBytes)
        assertEquals(source.contentHash, saved.readingPositionContentHash)
        assertTrue(saved.isRead)

        drag(34)
        hint("继续下拉，返回上一章")
        move(148)
        hint("松开返回上一章")
        paragraphVisible(3, 1)
        release()
        awaitParagraph(2, LINES)
    }

    @Test fun firstAndLastChapterHintsDoNotWrapEvenWhenBothEdgesAreVisible() {
        open(chapters(lines = 1, count = 2), 1)
        drag(148)
        hint("已是第一章")
        release()
        awaitParagraph(1, 1)
        drag(-148)
        hint("松开阅读下一章")
        release()
        awaitParagraph(2, 1)
        drag(-148)
        hint("已是最后一章")
        release()
        awaitParagraph(2, 1)
        drag(148)
        hint("松开返回上一章")
        release()
        awaitParagraph(1, 1)
    }

    @Test fun inlineReaderReplacesThePaneOncePerReleaseAndKeepsTheBookOpen() {
        val rows = chapters()
        seed(rows)
        val opened = mutableListOf<String>()
        compose.activityRule.scenario.onActivity { activity ->
            activity.setContent {
                WatchRssPhoneTheme {
                    var body by remember { mutableStateOf(ArticleReaderBody(rows[1], null)) }
                    val article = requireNotNull(body.article)
                    val cache = remember { mutableMapOf<ArticleContentNodesKey, ArticleContentNodesSnapshot>() }
                    key(article.articleId) {
                        InlineArticleReaderPane(
                            article = article,
                            body = body,
                            chapterNavigation = ReaderChapterNavigation(repository::getArticleForReading, repository) {
                                opened += requireNotNull(it.article).articleId
                                body = it
                            },
                            onLoadImportedTextChunk = repository::loadImportedTextChunk,
                            onSaveReadingProgress = { repository.updateArticleReadingProgress(article.articleId, it) },
                            onBack = { error("Unexpected pane close") },
                            onOpenImportedArticle = { error("Unexpected link navigation") },
                            onOpenOriginal = { error("Unexpected external navigation") },
                            listState = rememberLazyListState(),
                            contentReady = true,
                            bodyFailed = false,
                            onRetryBody = { error("Unexpected body retry") },
                            contentNodesCache = cache,
                            positionAlreadyRestored = false,
                            onPositionRestored = {},
                            fullscreen = false,
                            continuePlaybackInBackground = false,
                            showFullscreenControl = true,
                            onToggleFullscreen = { error("Unexpected fullscreen toggle") }
                        )
                    }
                }
            }
        }
        awaitParagraph(2, 1)
        drag(148)
        hint("松开返回上一章")
        paragraphVisible(2, 1)
        compose.runOnIdle { assertTrue(opened.isEmpty()) }
        release()
        awaitParagraph(1, 1)
        bottom(1)
        drag(-148)
        hint("松开阅读下一章")
        release()
        awaitParagraph(2, 1)
        compose.runOnIdle { assertEquals(listOf(rows[0].articleId, rows[1].articleId), opened) }
    }

    @Test fun shortPullReversalAndTouchCancellationLeaveReaderUsable() {
        open(chapters(), 2)
        drag(34)
        hint("继续下拉，返回上一章")
        release()
        awaitParagraph(2, 1)
        bottom(2)
        drag(-148)
        hint("松开阅读下一章")
        move(-26)
        hint("继续上滑，阅读下一章")
        compose.onNodeWithText("松开阅读下一章", substring = true, useUnmergedTree = true).assertDoesNotExist()
        release()
        stillReading(2)

        bottom(2)
        drag(-148)
        hint("松开阅读下一章")
        chapterInput().performTouchInput { cancel() }
        stillReading(2)
        bottom(2)
        drag(-148)
        hint("松开阅读下一章")
        release()
        awaitParagraph(3, 1)
    }

    @Test fun normalScrollSidewaysSwipeAndSecondFingerCannotTriggerChapterChange() {
        open(chapters(), 2)
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(LINES / 2)
        swipe(-148)
        noHint()
        stillReading(2)
        bottom(2)
        reader().performTouchInput {
            down(center)
            moveTo(center + Offset(68.dp.toPx(), -12.dp.toPx()), 48L)
            moveTo(center + Offset(68.dp.toPx(), -148.dp.toPx()), 80L)
            advanceEventTime(150)
            up()
        }
        noHint()
        stillReading(2)
        bottom(2)
        drag(-148)
        hint("松开阅读下一章")
        chapterInput().performTouchInput {
            down(1, center + Offset(32.dp.toPx(), 0f))
            up(1)
            up(0)
        }
        stillReading(2)
    }

    @Test fun reachingTheBottomInOneDragRequiresANewTouchToChangeChapters() {
        open(chapters(), 1)
        bottom(1)
        // Begin just short of the boundary. Most of this stroke travels beyond it.
        reader().performSemanticsAction(SemanticsActions.ScrollBy) { scroll -> scroll(0f, -72f) }
        compose.waitForIdle()
        val range = reader().fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
        compose.runOnIdle { assertTrue(range.value() < range.maxValue()) }
        swipe(-148)
        noHint()
        awaitParagraph(1, LINES)
        drag(-148)
        hint("松开阅读下一章")
        release()
        awaitParagraph(2, 1)
    }

    @Test fun registeredEpubUsesChapterMappingsAndSkipsHiddenChapter() {
        val rows = chapters(kind = Kind.EPUB)
        // The physical row still exists. Only the book directory marks chapter 2 as removed.
        val fp = BookSync.fingerprint(rows.mapIndexed { index, row ->
            BookSync.chapterHash(index + 1, row.title, row.contentText)
        })
        val id = BookSync.id(fp)
        val state = JSONObject().put("bookId", id).put("title", TITLE).put("fingerprint", fp)
            .put("kind", "epub").put("sourceUrl", rows.first().rssSourceUrl)
            .put("chapterCount", rows.size).put("deleted", false).put("deletedAt", 0)
            .put("deletedChapters", JSONArray().put(2)).put("deletionClock", 10)
            .put("updatedAt", 10).put("sourceDeviceId", DEVICE)
        runBlocking {
            db.bookDao().put(BookEntity(id, state.toString()))
            db.bookDao().putChapters(rows.mapIndexed { index, row ->
                BookChapterEntity(id, index + 1, row.articleId)
            })
        }
        open(rows, 1)
        bottom(1)
        drag(-148)
        hint("松开阅读下一章")
        // Show the actual destination before the user commits the gesture.
        compose.onNodeWithText(rows[2].title, useUnmergedTree = true).assertIsDisplayed()
        release()
        awaitParagraph(3, 1)
        assertAtTopOfLongChapter()
        drag(148)
        hint("松开返回上一章")
        release()
        awaitParagraph(1, LINES)
    }

    @Test fun failedChapterLoadKeepsCurrentBodyAndRetrySucceeds() {
        val rows = chapters()
        val attempts = AtomicInteger()
        open(rows, 1) { id ->
            if (id == rows[1].articleId && attempts.incrementAndGet() == 1) {
                throw IOException("Synthetic offline chapter")
            }
            repository.getArticleForReading(id)
        }
        bottom(1)
        drag(-148)
        hint("松开阅读下一章")
        release()
        hint("章节加载失败，请重试")
        assertEquals(1, attempts.get())
        awaitParagraph(1, LINES)
        drag(-148)
        hint("松开阅读下一章")
        release()
        awaitParagraph(2, 1)
    }

    @Test fun removedChapterCannotOpenAfterItsBodyWasRead() {
        val rows = chapters()
        val target = rows[1]
        val loaded = CompletableDeferred<Unit>()
        val deliver = CompletableDeferred<Unit>()
        val requests = AtomicInteger()
        open(rows, 1) { id ->
            val snapshot = repository.getArticleForReading(id)
            if (id == target.articleId) {
                requests.incrementAndGet()
                loaded.complete(Unit)
                deliver.await()
            }
            snapshot
        }
        bottom(1)
        drag(-148)
        hint("松开阅读下一章")
        release()
        try {
            compose.waitUntil(TIMEOUT) { loaded.isCompleted }
            hint("正在加载下一章")
            swipe(-148)
            hint("正在加载下一章")
            paragraphVisible(1, LINES)
            runBlocking {
                db.phoneArticleDao().upsert(target.copy(deleted = true, deletedAt = 500L))
            }
        } finally {
            deliver.complete(Unit)
        }
        hint("章节目录已变化，请重试")
        awaitParagraph(1, LINES)
        assertEquals(1, requests.get())
    }

    @Test fun ordinaryRssWithAdjacentArticlesHasNoChapterControls() {
        assertNoChapterGestures(Kind.RSS)
    }

    @Test fun unrelatedSingleTextImportsAreNotChaptersOfTheSameBook() {
        assertNoChapterGestures(Kind.TEXT_FILE)
    }

    private fun assertNoChapterGestures(kind: Kind) {
        expectChapterGestures = false
        open(chapters(kind), 2)
        swipe(148)
        noHint()
        awaitParagraph(2, 1)
        bottom(2)
        swipe(-148)
        noHint()
        awaitParagraph(2, LINES)
    }

    private enum class Kind { TXT_NOVEL, EPUB, TEXT_FILE, RSS }

    private fun chapters(kind: Kind = Kind.TXT_NOVEL, lines: Int = LINES, count: Int = 3): List<PhoneArticleEntity> {
        val source = when (kind) {
            Kind.TXT_NOVEL -> ImportedContentIds.txtNovelSourceUrl(KEY)
            Kind.EPUB -> ImportedContentIds.epubSourceUrl(KEY)
            Kind.TEXT_FILE -> ImportedContentIds.ROOT_SOURCE_URL
            Kind.RSS -> "https://example.invalid/reader/feed"
        }
        return (1..count).map { number ->
            val url = when (kind) {
                Kind.TXT_NOVEL -> ImportedContentIds.txtNovelChapterUrl(KEY, number, "txt-$number")
                Kind.EPUB -> ImportedContentIds.epubChapterUrl(KEY, number, "epub-$number")
                Kind.TEXT_FILE -> ImportedContentIds.txtArticleUrl("$KEY-$number")
                Kind.RSS -> "https://example.invalid/reader/$number"
            }
            val text = (1..lines).joinToString("\n") { paragraph(number, it) }
            RealDataTestHelper.sampleRssArticle(
                articleId = WebArticleImporter.stableArticleId(url), sourceUrl = source,
                sourceTitle = TITLE, title = "第${number}章", url = url
            ).copy(
                contentText = text, contentHtml = null,
                contentHash = WebArticleImporter.sha256(text), updatedAt = 100L + number
            )
        }
    }

    private fun seed(rows: List<PhoneArticleEntity>) {
        runBlocking {
            db.phoneRssSourceDao().upsert(RealDataTestHelper.sampleRssSource(rows.first().rssSourceUrl!!, TITLE))
            db.phoneArticleDao().upsertAll(rows.reversed())
        }
    }

    private fun open(
        rows: List<PhoneArticleEntity>,
        number: Int,
        load: suspend (String) -> PhoneArticleEntity? = repository::getArticleForReading
    ) {
        seed(rows)
        compose.activityRule.scenario.onActivity { activity ->
            activity.setContent {
                WatchRssPhoneTheme {
                    StandaloneArticleReader(
                        initialArticleId = rows[number - 1].articleId,
                        repository = repository,
                        loadArticleForReading = load,
                        onBack = { error("Unexpected reader exit") },
                        onOpenImportedArticle = { error("Unexpected link navigation") },
                        onOpenOriginal = { error("Unexpected external navigation") }
                    )
                }
            }
        }
        awaitParagraph(number, 1)
    }

    private fun reader() = compose.onNodeWithTag("readerScroll", useUnmergedTree = true)

    // The page translates during a pull. Use its fixed parent for the whole pointer stream.
    private fun chapterInput() = compose.onNodeWithTag("readerChapterReady", useUnmergedTree = true)
    private var downAt = Offset.Zero

    private fun assertAtTopOfLongChapter() {
        // The first paragraph stays visible even if a small offset blocks the next pull-down.
        val range = reader().fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
        compose.runOnIdle {
            assertTrue("Expected a scrollable chapter", range.maxValue() > 0f)
            assertEquals("Unread chapter opened below the top edge", 0f, range.value(), 0f)
        }
    }

    private fun bottom(number: Int) {
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(LINES - 1)
        awaitParagraph(number, LINES)
    }

    // LazyColumn's native stretch animation may stay active while the finger is down.
    // Send unclaimed gestures in one batch. Split only a chapter pull to inspect the prompt.
    private fun swipe(distanceDp: Int) = drag(distanceDp, releaseInBatch = true)

    private fun drag(distanceDp: Int, releaseInBatch: Boolean = false) {
        val input = if (releaseInBatch) reader() else chapterInput()
        input.performTouchInput {
            downAt = center
            down(downAt)
            repeat(5) { step ->
                moveTo(downAt + Offset(0f, distanceDp.dp.toPx() * (step + 1) / 5), 32L)
            }
            if (releaseInBatch) {
                advanceEventTime(150)
                up()
            }
        }
    }

    private fun move(distanceDp: Int) {
        chapterInput().performTouchInput { moveTo(downAt + Offset(0f, distanceDp.dp.toPx()), 64L) }
    }

    private fun release() {
        chapterInput().performTouchInput {
            advanceEventTime(150)
            up()
        }
    }

    private fun hint(message: String) {
        compose.waitUntil(TIMEOUT) { contains(message) }
        compose.onNodeWithTag("readerChapterPull", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText(message, substring = true, useUnmergedTree = true).assertIsDisplayed()
    }

    private fun noHint() {
        compose.onNodeWithTag("readerChapterPull", useUnmergedTree = true).assertDoesNotExist()
    }

    private fun stillReading(number: Int) {
        compose.waitForIdle()
        awaitHintCleared()
        assertTrue("Reader left chapter $number", contains("正文$number ·"))
    }

    private fun awaitHintCleared() {
        compose.waitUntil(TIMEOUT) {
            compose.onAllNodesWithTag("readerChapterPull", useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
        }
    }

    private fun contains(text: String): Boolean =
        compose.onAllNodesWithText(text, substring = true, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun awaitParagraph(number: Int, line: Int) {
        compose.waitUntil(TIMEOUT) { contains(paragraph(number, line)) }
        compose.waitForIdle()
        awaitHintCleared()
        // A visible paragraph can precede the asynchronous directory lookup and position restore.
        if (expectChapterGestures) {
            compose.waitUntil(TIMEOUT) {
                compose.onAllNodesWithTag("readerChapterReady", useUnmergedTree = true)
                    .fetchSemanticsNodes().isNotEmpty()
            }
        } else {
            compose.onNodeWithTag("readerChapterReady", useUnmergedTree = true).assertDoesNotExist()
        }
        paragraphVisible(number, line)
    }

    private fun paragraphVisible(number: Int, line: Int) {
        compose.onNodeWithText(paragraph(number, line), useUnmergedTree = true).assertIsDisplayed()
    }

    private fun paragraph(number: Int, line: Int) = "正文$number · 第${line}段。"

    private companion object {
        const val TITLE = "仪器验收书"
        const val DEVICE = "chapter-test"
        const val KEY = "synthetic-book"
        const val LINES = 96
        const val TIMEOUT = 8_000L
    }
}

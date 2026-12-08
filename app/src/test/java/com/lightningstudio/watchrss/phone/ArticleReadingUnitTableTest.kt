package com.lightningstudio.watchrss.phone

import androidx.compose.ui.unit.dp
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.lightningstudio.watchrss.phone.data.db.PhoneArticleEntity
import com.lightningstudio.watchrss.phone.data.db.PhoneCompanionDatabase
import com.lightningstudio.watchrss.phone.data.local.ArticleContentStore
import com.lightningstudio.watchrss.phone.data.local.FileArticleContentStore
import com.lightningstudio.watchrss.phone.data.local.StoredTextChunkHandle
import com.lightningstudio.watchrss.phone.data.repo.PhoneCompanionRepository
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class ArticleReadingUnitTableTest {
    @get:Rule val scratch = TemporaryFolder()

    @Test
    fun prefixSumTableMatchesLinearUtf8ScanAtEveryOffset() {
        val nodes = listOf(
            ArticleNode.Spacer(12.dp),
            ArticleNode.Heading("Hello 世界", level = 1),
            ArticleNode.HorizontalRule,
            ArticleNode.Paragraph("ASCII + 中文 + 🚀 emoji"),
            ArticleNode.Image(url = "https://example.com/pic.png", alt = "pic", aspectRatio = 1.5f),
            ArticleNode.Spacer(8.dp),
            ArticleNode.BlockQuote("引用一段话"),
            ArticleNode.CodeBlock("val x = 42"),
            ArticleNode.ListItem("列表项")
        )

        val table = ArticleReadingUnitTable.from(nodes)

        // Expected UTF-8 byte lengths:
        // Spacer: 0
        // "Hello 世界": 6 + 6 = 12
        // HorizontalRule: 0
        // "ASCII + 中文 + 🚀 emoji": 8 + 6 + 3 + 4 + 6 = 27
        // Image: ARTICLE_IMAGE_READING_UNITS (let's verify via table.unitsAt(4) > 0)
        // Spacer: 0
        // "引用一段话": 15
        // "val x = 42": 10
        // "列表项": 9
        assertEquals(0, table.unitsAt(0))
        assertEquals(12, table.unitsAt(1))
        assertEquals(0, table.unitsAt(2))
        assertEquals(27, table.unitsAt(3))
        val imageUnits = table.unitsAt(4)
        assertEquals(0, table.unitsAt(5))
        assertEquals(15, table.unitsAt(6))
        assertEquals(10, table.unitsAt(7))
        assertEquals(9, table.unitsAt(8))

        val expectedTotal = 12 + 27 + imageUnits + 15 + 10 + 9
        assertEquals(expectedTotal, table.totalUnits)
        assertEquals(0, table.unitsBefore(0))
        assertEquals(0, table.unitsBefore(1))
        assertEquals(12, table.unitsBefore(2))
        assertEquals(12, table.unitsBefore(3))
        assertEquals(39, table.unitsBefore(4))
        assertEquals(39 + imageUnits, table.unitsBefore(5))
        assertEquals(39 + imageUnits, table.unitsBefore(6))
        assertEquals(54 + imageUnits, table.unitsBefore(7))
        assertEquals(64 + imageUnits, table.unitsBefore(8))
        assertEquals(expectedTotal, table.unitsBefore(9))

        // Exhaustively verify binary search findNodeForUnit matches linear scan at EVERY byte offset!
        var expectedNode = 0
        var expectedOffset = 0
        for (unit in 0 until expectedTotal) {
            while (table.unitsAt(expectedNode) == 0 || expectedOffset >= table.unitsAt(expectedNode)) {
                expectedNode++
                expectedOffset = 0
            }
            assertEquals(
                "Mismatch at unit $unit",
                expectedNode to expectedOffset,
                table.findNodeForUnit(unit)
            )
            expectedOffset++
        }

        // Empty table returns null
        assertNull(ArticleReadingUnitTable.EMPTY.findNodeForUnit(0))
    }

    @Test
    fun observeArticleDeduplicatesExternalBodyLoadsAcrossReadingProgressWrites() = runBlocking {
        val room = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            PhoneCompanionDatabase::class.java
        ).allowMainThreadQueries().build()
        try {
            val delegate = FileArticleContentStore(scratch.newFolder("bodies"))
            val loadCount = AtomicInteger(0)
            val countingStore = object : ArticleContentStore {
                override fun markerFor(articleId: String) = delegate.markerFor(articleId)
                override fun isMarker(value: String) = delegate.isMarker(value)
                override fun storeText(articleId: String, text: String) = delegate.storeText(articleId, text)
                override fun loadText(marker: String): String? {
                    loadCount.incrementAndGet()
                    return delegate.loadText(marker)
                }
                override fun textChunkHandle(marker: String, chunkBytes: Int): StoredTextChunkHandle? =
                    delegate.textChunkHandle(marker, chunkBytes)
                override fun loadTextChunk(marker: String, chunkIndex: Int, chunkBytes: Int): String? =
                    delegate.loadTextChunk(marker, chunkIndex, chunkBytes)
            }

            val repo = PhoneCompanionRepository(
                savedItemDao = room.phoneSavedItemDao(),
                articleDao = room.phoneArticleDao(),
                rssSourceDao = room.phoneRssSourceDao(),
                deviceId = "phone",
                articleContentStore = countingStore
            )

            val textMarker = countingStore.storeText("art-dedup-text", "第一版长正文内容")
            val htmlMarker = countingStore.storeText("art-dedup-html", "<p>第一版长正文内容</p>")
            val initial = PhoneArticleEntity(
                articleId = "art-dedup",
                sourceDeviceId = "phone",
                url = "https://example.com/art-dedup",
                title = "长文章",
                siteName = "Example",
                excerpt = "第一版",
                contentHtml = htmlMarker,
                contentText = textMarker,
                imageUrl = null,
                contentHash = "hash-v1",
                importedAt = 100L,
                updatedAt = 100L,
                independentSaved = false,
                independentChangedAt = 0L,
                independentSortOrder = 0L,
                rssSourceUrl = "https://example.com/feed",
                rssSourceTitle = "Feed",
                favoriteSaved = false,
                favoriteChangedAt = 0L,
                favoriteSortOrder = 0L,
                watchLaterSaved = false,
                watchLaterChangedAt = 0L,
                watchLaterSortOrder = 0L,
                deleted = false,
                deletedAt = 0L,
                readingProgress = 0.0f,
                readingPositionBytes = 1L
            )
            room.phoneArticleDao().upsert(initial)

            val observed = mutableListOf<PhoneArticleEntity?>()
            val collector = launch {
                repo.observeArticle("art-dedup").take(4).toList(observed)
            }
            // Wait for initial emission
            while (observed.size < 1) kotlinx.coroutines.delay(10)
            assertEquals("第一版长正文内容", observed[0]?.contentText)
            val loadsAfterInitial = loadCount.get()
            assertEquals(2, loadsAfterInitial) // 1 text + 1 html

            // Write reading progress updates twice -> contentHash & markers unchanged -> ZERO extra disk reads!
            room.phoneArticleDao().upsert(initial.copy(readingProgress = 0.25f, readingPositionBytes = 10L, updatedAt = 200L))
            while (observed.size < 2) kotlinx.coroutines.delay(10)
            room.phoneArticleDao().upsert(initial.copy(readingProgress = 0.50f, readingPositionBytes = 20L, updatedAt = 300L))
            while (observed.size < 3) kotlinx.coroutines.delay(10)

            assertEquals(loadsAfterInitial, loadCount.get())
            assertEquals(0.50f, observed[2]?.readingProgress ?: -1f, 0.001f)
            assertEquals("第一版长正文内容", observed[2]?.contentText)

            // Now update contentHash + body -> triggers fresh disk load!
            val textMarkerV2 = countingStore.storeText("art-dedup-text-v2", "第二版更新后的正文")
            room.phoneArticleDao().upsert(
                initial.copy(contentText = textMarkerV2, contentHash = "hash-v2", updatedAt = 400L)
            )
            collector.join()

            assertEquals("第二版更新后的正文", observed[3]?.contentText)
            assertEquals(loadsAfterInitial + 2, loadCount.get())
        } finally {
            room.close()
        }
    }
}

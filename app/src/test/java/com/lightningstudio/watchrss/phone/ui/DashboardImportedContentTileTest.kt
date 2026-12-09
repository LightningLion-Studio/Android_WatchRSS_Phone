package com.lightningstudio.watchrss.phone.ui

import android.app.Application
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import com.lightningstudio.watchrss.phone.data.db.PhoneArticleEntity
import com.lightningstudio.watchrss.phone.data.db.PhoneRssSourceEntity
import com.lightningstudio.watchrss.phone.data.model.ImportedContentIds
import com.lightningstudio.watchrss.phone.ui.theme.WatchRssPhoneTheme
import com.lightningstudio.watchrss.phone.viewmodel.MainUiState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class DashboardImportedContentTileTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun compactDashboardImportedTileCountsOnlyStandaloneTxtArticles() {
        val uiState = MainUiState(
            rssSources = listOf(
                sampleSource(ImportedContentIds.epubSourceUrl("book-1"), "EPUB Book"),
                sampleSource("watchrss://book/book-2", "Cloud Book")
            ),
            importedContentArticles = emptyList()
        )
        var openImportedClicks = 0

        compose.setContent {
            WatchRssPhoneTheme {
                DashboardPage(
                    uiState = uiState,
                    articlesBySource = emptyMap(),
                    contentPadding = PaddingValues(0.dp),
                    windowInfo = AdaptiveWindowInfo(
                        width = 400.dp,
                        height = 800.dp,
                        widthClass = AdaptiveWidthClass.Compact
                    ),
                    onSyncLibrary = {},
                    onForceFullSync = {},
                    onReplaceWatchWithPhone = {},
                    onReplacePhoneWithWatch = {},
                    onClearPhoneLibrary = {},
                    onClearWatchLibrary = {},
                    onOpenProfile = {},
                    onOpenNotes = {},
                    storageUsedBytes = 0L,
                    onOpenStorage = {},
                    onExportBluetoothLog = {},
                    onOpenImports = {},
                    onOpenRss = {},
                    onOpenFavorites = {},
                    onOpenWatchLater = {},
                    onOpenIndependent = {},
                    onOpenImportedContent = { openImportedClicks++ },
                    onDismissMessage = {}
                )
            }
        }

        val tile = compose.onNodeWithTag("tile_imported")
        tile.performScrollTo()
        tile.assertTextContains("0 篇")
        tile.assertTextContains("TXT")
        tile.performClick()
        compose.waitForIdle()
        assertEquals(1, openImportedClicks)
    }

    @Test
    fun expandedDashboardImportedTileCountsOnlyStandaloneTxtArticles() {
        val uiState = MainUiState(
            rssSources = listOf(
                sampleSource(ImportedContentIds.epubSourceUrl("book-1"), "EPUB Book"),
                sampleSource("watchrss://book/book-2", "Cloud Book")
            ),
            importedContentArticles = listOf(
                sampleTxtArticle("txt-1"),
                sampleTxtArticle("txt-2")
            )
        )
        var openImportedClicks = 0

        compose.setContent {
            WatchRssPhoneTheme {
                DashboardPage(
                    uiState = uiState,
                    articlesBySource = emptyMap(),
                    contentPadding = PaddingValues(0.dp),
                    windowInfo = AdaptiveWindowInfo(
                        width = 1100.dp,
                        height = 800.dp,
                        widthClass = AdaptiveWidthClass.Expanded
                    ),
                    onSyncLibrary = {},
                    onForceFullSync = {},
                    onReplaceWatchWithPhone = {},
                    onReplacePhoneWithWatch = {},
                    onClearPhoneLibrary = {},
                    onClearWatchLibrary = {},
                    onOpenProfile = {},
                    onOpenNotes = {},
                    storageUsedBytes = 0L,
                    onOpenStorage = {},
                    onExportBluetoothLog = {},
                    onOpenImports = {},
                    onOpenRss = {},
                    onOpenFavorites = {},
                    onOpenWatchLater = {},
                    onOpenIndependent = {},
                    onOpenImportedContent = { openImportedClicks++ },
                    onDismissMessage = {}
                )
            }
        }

        val tile = compose.onNodeWithTag("tile_imported")
        tile.performScrollTo()
        tile.assertTextContains("2 篇")
        tile.assertTextContains("TXT")
        tile.performClick()
        compose.waitForIdle()
        assertEquals(1, openImportedClicks)
    }

    private fun sampleSource(url: String, title: String) = PhoneRssSourceEntity(
        url = url,
        sourceDeviceId = "phone",
        title = title,
        description = "",
        siteUrl = null,
        imageUrl = null,
        createdAt = 1L,
        updatedAt = 1L,
        sortOrder = 0L,
        isPinned = false,
        deleted = false,
        deletedAt = 0L
    )

    private fun sampleTxtArticle(id: String) = PhoneArticleEntity(
        articleId = id,
        sourceDeviceId = "phone",
        url = ImportedContentIds.txtArticleUrl(id),
        title = "TXT $id",
        siteName = ImportedContentIds.ROOT_SOURCE_TITLE,
        excerpt = "",
        contentHtml = null,
        contentText = "body",
        imageUrl = null,
        contentHash = "hash-$id",
        importedAt = 1L,
        updatedAt = 1L,
        independentSaved = false,
        independentChangedAt = 0L,
        independentSortOrder = 0L,
        rssSourceUrl = ImportedContentIds.ROOT_SOURCE_URL,
        rssSourceTitle = ImportedContentIds.ROOT_SOURCE_TITLE,
        favoriteSaved = false,
        favoriteChangedAt = 0L,
        favoriteSortOrder = 0L,
        watchLaterSaved = false,
        watchLaterChangedAt = 0L,
        watchLaterSortOrder = 0L,
        deleted = false,
        deletedAt = 0L
    )
}

package com.lightningstudio.watchrss.phone.syncv3

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SyncV3SourceManifestTest {
    private val fence = JSONObject().put("serverRevision", "17").put("commitOid", "a".repeat(64))
    private fun row(type: String, id: String, meta: JSONObject = JSONObject(), state: JSONObject = JSONObject()) =
        JSONObject().put("meta", JSONObject().put("kind", type).put("logicalId", id).put("payload", meta))
            .put("state", JSONObject().put("payload", state))
    private fun intent(type: String, id: String, payload: JSONObject = JSONObject()) =
        SyncV3Intent(SyncV3Entity(SyncV3EntityKey(type, id), "0", "1700000000000-0000-test", payload), "0")

    @Test fun countsCannotHideMissingSourceOrConflictEvenWithEqualTargetCount() {
        val source = SyncV3SourceManifest.fromControl(listOf(row("note", "a"), row("folder", "b")), setOf("c"))
        val wanted = listOf(intent("note", "c"), intent("folder", "b"), intent("note", "a"))
        val manifest = source.verify(fence, wanted)
        assertEquals(3, manifest.getInt("sourceCount"))
        assertEquals(3, manifest.getInt("coveredCount"))
        assertEquals("17", manifest.getString("serverRevision"))
        assertEquals(fence.getString("commitOid"), manifest.getString("commitOid"))
        assertEquals(v3Cid("folder:b\nnote:a\nnote:c\n".toByteArray()), manifest.getString("entityDigest"))
        assertEquals(manifest.getString("entityDigest"), source.verify(fence, wanted.reversed()).getString("entityDigest"))
        for (missing in wanted.indices) {
            val replacement = wanted.toMutableList().also { it[missing] = intent("note", "unexpected") }
            assertThrows(SyncV3Error::class.java) { source.verify(fence, replacement) }
        }
        assertThrows(SyncV3Error::class.java) { SyncV3SourceManifest.empty().verify(fence, wanted) }
    }

    @Test fun aReferencedAssetAndMeaningfulProgressNeedActualTargets() {
        val source = SyncV3SourceManifest.fromControl(listOf(
            row("asset", "a"), row("book", "b"),
            row("book-reading", "b:1", JSONObject().put("bookId", "b").put("chapterIndex", 1), JSONObject().put("isRead", true)),
            row("article", "cached", JSONObject().put("articleId", "cached"))
        ), emptySet())
        val attachment = JSONObject().put("assetId", "a").put("legacyCarrierId", "legacy")
        val wanted = listOf(intent("book", "b", JSONObject().put("legacyBody", JSONObject().put("carrierId", "legacy"))), intent("book_progress", "b", JSONObject().put("readMaxOrdinal", 1)),
            intent("note", "n", JSONObject().put("attachments", JSONArray().put(attachment))))
        assertEquals(1, source.verify(fence, wanted).getInt("excludedCount"))
        for (missing in wanted.indices) {
            assertThrows(SyncV3Error::class.java) { source.verify(fence, wanted.filterIndexed { i, _ -> i != missing }) }
        }
        attachment.remove("legacyCarrierId")
        assertThrows(SyncV3Error::class.java) { source.verify(fence, wanted) }
    }

    @Test fun missingSavedRssStateBlocksActivationEvenWhenAnotherBookmarkIsPresent() {
        val source = SyncV3SourceManifest.fromControl(listOf(
            row("rss-state", "s", JSONObject().put("articleIdHash", v3Cid("article".toByteArray())),
                JSONObject().put("favoriteSaved", true))
        ), emptySet())
        fun bookmark(id: String) = listOf(intent("bookmark", "b", JSONObject().put("itemId", id).put("starred", true)))
        assertThrows(SyncV3Error::class.java) { source.verify(fence, bookmark("other")) }
        assertEquals(1, source.verify(fence, bookmark("article")).getInt("coveredCount"))
    }

    @Test fun aCachedOnlyHeadCanHaveAnEmptyProjection() {
        val source = SyncV3SourceManifest.fromControl(listOf(
            row("article", "id", JSONObject().put("articleId", "id"))
        ), emptySet())
        assertEquals(1, source.verify(fence, emptyList()).getInt("excludedCount"))
    }

    @Test fun sameIdCannotHideDeletionOrWrongNoteContent() {
        val source = SyncV3SourceManifest.fromControl(listOf(
            row("note", "n", state = JSONObject().put("contentHash", "original"))
        ), emptySet())
        fun verify(p: JSONObject) = source.verify(fence, listOf(intent("note", "n", p)))
        val payload = JSONObject().put("contentCid", "body").put("contentSha256", "original")
        assertEquals(1, verify(payload).getInt("coveredCount"))
        assertThrows(SyncV3Error::class.java) { verify(payload.put("deleted", true)) }
        assertThrows(SyncV3Error::class.java) { verify(payload.put("deleted", false).put("contentSha256", "wrong")) }
    }

    @Test fun bookmarksAreCheckedPerChannelAndPerRegister() {
        val urls = listOf("https://one.test/", "https://two.test/")
        val source = SyncV3SourceManifest.fromControl(urls.flatMap { url -> listOf(
            row("source", url, JSONObject().put("url", url).put("sourceId", url)),
            row("rss-state", url, JSONObject().put("sourceId", url).put("articleIdHash", "same"),
                JSONObject().put("favoriteSaved", true))
        ) }, emptySet())
        val items = urls.flatMap { url -> listOf(
            intent("channel", url, JSONObject().put("url", url)),
            intent("bookmark", url, JSONObject().put("channelId", url).put("itemId", "same").put("starred", true))
        ) }
        val plan = source.withChannels(items)
        assertEquals(4, plan.verify(fence, items).getInt("coveredCount"))
        assertThrows(SyncV3Error::class.java) { plan.verify(fence, items.dropLast(1)) }
        items.last().entity.payload.put("starred", false).put("readLater", true)
        assertThrows(SyncV3Error::class.java) { plan.verify(fence, items) }
    }

    @Test fun aDifferentChapterDoesNotCountAsCoverage() {
        val source = SyncV3SourceManifest.fromControl(listOf(
            row("book", "b"), row("book-reading", "b:2", JSONObject().put("bookId", "b").put("chapterIndex", 2),
                JSONObject().put("favoriteSaved", true))
        ), emptySet())
        val book = JSONObject().put("legacyBody", JSONObject().put("carrierId", "old"))
        val marks = JSONObject().put("starredOrdinals", JSONArray().put(2))
        fun verify() = source.verify(fence, listOf(intent("book", "b", book), intent("book_progress", "b", marks)))
        assertEquals(2, verify().getInt("coveredCount"))
        book.remove("legacyBody")
        assertThrows(SyncV3Error::class.java) { verify() }
        book.put("legacyBody", JSONObject().put("carrierId", "old"))
        marks.put("starredOrdinals", JSONArray().put(1))
        assertThrows(SyncV3Error::class.java) { verify() }
    }

    @Test fun anotherArticleInTheSameCursorIsNotCoverage() {
        val url = "https://feed.test/"
        val source = SyncV3SourceManifest.fromControl(listOf(
            row("source", url, JSONObject().put("url", url).put("sourceId", "s")),
            row("rss-state", "s:a", JSONObject().put("sourceId", "s").put("articleIdHash", "a"),
                JSONObject().put("isRead", true))
        ), emptySet())
        val data = JSONObject().put("extraReadItemIds", JSONArray().put("a"))
        val items = listOf(intent("channel", "c", JSONObject().put("url", url)), intent("channel_cursor", "c", data))
        val plan = source.withChannels(items)
        assertEquals(2, plan.verify(fence, items).getInt("coveredCount"))
        data.put("extraReadItemIds", JSONArray().put("b"))
        assertThrows(SyncV3Error::class.java) { plan.verify(fence, items) }
    }

    @Test fun preflightScansAllPagesAndDoesNotChangeSourceFlags() {
        val first = row("book-reading", "b:1", state = JSONObject().put("favoriteSaved", true))
        val next = row("book-reading", "b:2", state = JSONObject().put("watchLaterSaved", true))
        first.getJSONObject("meta").put("entityKey", "a")
        next.getJSONObject("meta").put("entityKey", "b")
        fun check() = SyncV3MigrationPreflight.cloudBlocker {
            when (it) { "" -> listOf(first); "a" -> listOf(next); else -> emptyList() }
        }
        val before = next.toString()
        assertEquals(SyncV3MigrationPreflight.UNSUPPORTED, check())
        assertEquals(before, next.toString())
        next.getJSONObject("state").getJSONObject("payload").put("watchLaterSaved", false)
        assertNull(check())
    }

    @Test fun sameClockCannotHideWrongPositionOrDroppedChapterDeletion() {
        val clock = 1700000000000L
        val source = SyncV3SourceManifest.fromControl(listOf(
            row("book", "b", state = JSONObject().put("deletedChapters", JSONArray().put(3))),
            row("book-reading", "b:2", JSONObject().put("bookId", "b").put("chapterIndex", 2),
                JSONObject().put("readingPositionChangedAt", clock).put("readingPositionBytes", 89)
                    .put("readingProgressMicros", 120000))
        ), emptySet())
        val book = JSONObject().put("legacyBody", JSONObject().put("carrierId", "old"))
        val progress = JSONObject().put("cursorHlc", "$clock-0000-phone").put("currentOrdinal", 2)
            .put("currentOffsetBytes", 89).put("currentProgressMicros", 120000)
            .put("deletedOrdinals", JSONArray().put(3))
        fun verify(p: JSONObject) = source.verify(fence, listOf(intent("book", "b", book), intent("book_progress", "b", p)))
        assertEquals(2, verify(progress).getInt("coveredCount"))
        for (field in listOf("currentOrdinal", "currentOffsetBytes", "currentProgressMicros"))
            assertThrows(SyncV3Error::class.java) { verify(progress.copyJson().put(field, 1)) }
        assertThrows(SyncV3Error::class.java) { verify(progress.copyJson().put("deletedOrdinals", JSONArray())) }
    }

    @Test fun standaloneBookmarkMustKeepTheReadFlag() {
        val source = SyncV3SourceManifest.fromControl(listOf(
            row("article", "a", JSONObject().put("articleId", "a"),
                JSONObject().put("isRead", true).put("independentSaved", true))
        ), emptySet())
        val p = JSONObject().put("itemId", "a").put("independent", true).put("read", true)
        val items = listOf(intent("bookmark", "a", p))
        assertEquals(1, source.verify(fence, items).getInt("coveredCount"))
        p.put("read", false)
        assertThrows(SyncV3Error::class.java) { source.verify(fence, items) }
    }

    @Test fun standaloneTxtUsesItsOwnBookAndFirstChapter() {
        val url = "https://watchrss.local/import-content/txt/a"
        val source = SyncV3SourceManifest.fromControl(listOf(
            row("book", "b", JSONObject().put("sourceUrl", url)),
            row("article", "a", JSONObject().put("articleId", "a").put("url", url)
                .put("rssSourceUrl", "https://watchrss.local/import-content"),
                JSONObject().put("isRead", true).put("favoriteSaved", true))
        ), emptySet())
        val p = JSONObject().put("readMaxOrdinal", 1).put("starredOrdinals", JSONArray().put(1))
        val items = listOf(intent("book", "b", JSONObject().put("legacyBody", JSONObject().put("carrierId", "old"))),
            intent("book_progress", "b", p))
        assertEquals(2, source.verify(fence, items).getInt("coveredCount"))
        p.put("starredOrdinals", JSONArray())
        assertThrows(SyncV3Error::class.java) { source.verify(fence, items) }
    }
}

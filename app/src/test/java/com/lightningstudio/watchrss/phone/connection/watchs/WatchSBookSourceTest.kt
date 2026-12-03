package com.lightningstudio.watchrss.phone.connection.watchs

import androidx.room.Room
import com.lightningstudio.watchrss.phone.data.book.ImportedBookStore
import com.lightningstudio.watchrss.phone.data.db.PhoneCompanionDatabase
import com.lightningstudio.watchrss.phone.data.local.FileArticleContentStore
import com.lightningstudio.watchrss.phone.data.repo.PhoneCompanionRepository
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class WatchSBookSourceTest {
    @Test fun catalogAndSnapshotsUseLocalImportedBookEntries() = runBlocking<Unit> {
        val context = RuntimeEnvironment.getApplication()
        val folder = File(context.cacheDir, "watch-s-books-test").apply { mkdirs() }
        val db = Room.inMemoryDatabaseBuilder(context, PhoneCompanionDatabase::class.java).build()
        try {
            val textFiles = FileArticleContentStore(File(folder, "text"))
            val store = ImportedBookStore(db, File(folder, "books"), textFiles, "phone")
            val repo = PhoneCompanionRepository(db.phoneSavedItemDao(), db.phoneArticleDao(), db.phoneRssSourceDao(),
                "phone", articleContentStore = textFiles, books = store)
            val first = "甲😀".repeat(5555)
            val second = "乙的原文"
            repo.importLocalContent("甲.txt", "text/plain", first.toByteArray())
            repo.importLocalContent("乙.txt", "text/plain", second.toByteArray())
            val split = "第一章 出发\n" + "出发。".repeat(200) + "\n第二章 到达\n" + "到达。".repeat(200)
            val inspected = repo.inspectLocalContentImport("分章 TXT.txt", "text/plain", split.toByteArray())
            repo.confirmLocalContentImport(repo.useTxtChapterImport(inspected), null)
            repo.importLocalContent("book.epub", "application/epub+zip", epub())
            val source = WatchSBookSource(store, File(folder, "transfer"))
            val list = source.choices().associateBy { it.title }
            assertEquals(setOf("甲", "乙", "分章 TXT", "EPUB 样本"), list.keys)
            assertEquals(4, list.values.map { it.id }.distinct().size)
            assertEquals(1, list.getValue("甲").chapters)
            assertEquals(1, list.getValue("乙").chapters)
            assertEquals(2, list.getValue("分章 TXT").chapters)
            assertEquals(2, list.getValue("EPUB 样本").chapters)
            val a = source.freeze(list.getValue("甲").id, "手机")
            val b = source.freeze(list.getValue("乙").id, "手机")
            val epub = source.freeze(list.getValue("EPUB 样本").id, "手机")
            assertEquals(first, a.body.readText())
            assertEquals(first.toByteArray().size.toLong(), list.getValue("甲").bytes)
            assertEquals(second, b.body.readText())
            assertEquals(WatchSBookWire.sha(a.body.readBytes()), a.offer.getString("version"))
            assertEquals(2, epub.offer.getInt("chapterCount"))
            assertEquals(2, org.json.JSONArray(epub.toc.readText()).length())
            assertEquals(WatchSBookWire.sha(epub.toc.readBytes()), epub.offer.getString("tocSha256"))
            assertTrue(!epub.offer.has("chapters"))
            val plain = epub.body.readText()
            assertTrue(plain.contains("第一章正文") && plain.contains("第二章正文") && !plain.contains("<p>"))
            val replacedArticle = db.bookDao().chapters(list.getValue("甲").id).single().articleId
            val revisedText = first + "续章"
            val revision = repo.inspectLocalContentImport("甲.txt", "text/plain", revisedText.toByteArray())
            repo.confirmLocalContentImport(revision, replacedArticle)
            val revised = source.choices().single { it.title == "甲" }
            val update = source.freeze(revised.id, "手机")
            assertEquals(a.offer.getString("bookId"), update.offer.getString("bookId"))
            assertTrue(a.offer.getString("version") != update.offer.getString("version"))
            assertEquals(revisedText, update.body.readText())
        } finally {
            db.close()
            folder.deleteRecursively()
        }
    }

    private fun epub(): ByteArray {
        val output = ByteArrayOutputStream()
        val entries = mapOf(
            "META-INF/container.xml" to """<container><rootfiles><rootfile full-path="OPS/book.opf"/></rootfiles></container>""",
            "OPS/book.opf" to """<package xmlns:dc="http://purl.org/dc/elements/1.1/">
                <metadata><dc:title>EPUB 样本</dc:title></metadata>
                <manifest><item id="a" href="a.xhtml" media-type="application/xhtml+xml"/>
                <item id="b" href="b.xhtml" media-type="application/xhtml+xml"/></manifest>
                <spine><itemref idref="a"/><itemref idref="b"/></spine>
                </package>""",
            "OPS/a.xhtml" to "<html><head><title>第一章</title></head><body><p>第一章正文</p></body></html>",
            "OPS/b.xhtml" to "<html><head><title>第二章</title></head><body><p>第二章正文</p></body></html>"
        )
        ZipOutputStream(output).use { zip ->
            for ((path, content) in entries) {
                zip.putNextEntry(ZipEntry(path))
                zip.write(content.toByteArray())
                zip.closeEntry()
            }
        }
        return output.toByteArray()
    }
}

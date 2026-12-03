package com.lightningstudio.watchrss.phone.connection.watchs

import com.lightningstudio.watchrss.phone.data.book.BinaryBookPackage
import com.lightningstudio.watchrss.phone.data.book.BookSync
import com.lightningstudio.watchrss.phone.data.book.ImportedBookStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.OutputStream
import java.io.Reader
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.UUID

internal data class WatchSBookChoice(val id: String, val title: String, val chapters: Int, val bytes: Long)
internal data class WatchSBookSnapshot(val title: String, val offer: JSONObject, val body: File, val toc: File) {
    fun close() {
        body.delete()
        toc.delete()
    }
}

internal class WatchSBookSource(private val books: ImportedBookStore, private val cache: File) {
    suspend fun choices(): List<WatchSBookChoice> = withContext(Dispatchers.IO) {
        val work = currentCoroutineContext()
        books.availableBooks().mapNotNull { (state, original) ->
            work.ensureActive()
            val deleted = BookSync.deletions(state)
            var count = 0
            var size = 0L
            scratch { directory ->
                BinaryBookPackage.read(original, directory, { work.ensureActive() }, {}) { _, index, chapter ->
                    if (index !in deleted) {
                        count++
                        size += chapter.text.length()
                    }
                }
            }
            if (count == 0) null else WatchSBookChoice(state.getString("bookId"), state.getString("title"), count, size)
        }
    }

    suspend fun freeze(id: String, phoneName: String): WatchSBookSnapshot = withContext(Dispatchers.IO) {
        val work = currentCoroutineContext()
        val (state, original) = books.availableBookForWatchS(id) ?: error("本机书籍暂不可用")
        val deleted = BookSync.deletions(state)
        val digest = MessageDigest.getInstance("SHA-256")
        val tocDigest = MessageDigest.getInstance("SHA-256")
        var chapterCount = 0
        val body = File.createTempFile("body-", ".txt", cache.also { it.mkdirs() })
        var tocFile: File? = null
        try {
            val toc = File.createTempFile("toc-", ".json", cache)
            tocFile = toc
            DigestOutputStream(toc.outputStream(), tocDigest).bufferedWriter(Charsets.UTF_8).use { indexOut ->
                indexOut.write("[")
                DigestOutputStream(body.outputStream(), digest).buffered().use { out ->
                    scratch { directory ->
                        BinaryBookPackage.read(original, directory, { work.ensureActive() }, {}) { _, index, chapter ->
                            if (index !in deleted) {
                                val segments = chapter.text.reader(Charsets.UTF_8).buffered().use { splitBookChapter(it, out) }
                                if (chapterCount > 0) indexOut.write(",")
                                indexOut.write(JSONObject().put("index", chapterCount++).put("title", chapter.title.bookTitle())
                                    .put("bytes", segments.sum()).put("segments", JSONArray(segments)).toString())
                            }
                        }
                    }
                }
                indexOut.write("]")
            }
            require(body.length() <= Int.MAX_VALUE && toc.length() <= Int.MAX_VALUE && chapterCount > 0)
            val title = state.getString("title")
            val offer = JSONObject().put("type", "offer").put("transferId", UUID.randomUUID().toString())
                .put("bookId", books.watchSBookId(id)).put("version", WatchSBookWire.hex(digest.digest())).put("title", title)
                .put("chapterCount", chapterCount).put("tocBytes", toc.length().toInt())
                .put("tocSha256", WatchSBookWire.hex(tocDigest.digest())).put("totalBytes", body.length().toInt())
                .put("chunkBytes", WatchSBookWire.CHUNK_BYTES).put("phoneName", phoneName)
            state.optString("author").takeIf(String::isNotBlank)?.let { offer.put("author", it) }
            WatchSBookWire.json(offer)
            WatchSBookSnapshot(title, offer, body, toc)
        } catch (error: Throwable) {
            body.delete()
            tocFile?.delete()
            throw error
        }
    }

    private fun String.bookTitle(): String = substring(0, offsetByCodePoints(0, minOf(1000, codePointCount(0, length))))

    private suspend fun <T> scratch(block: suspend (File) -> T): T {
        val directory = java.nio.file.Files.createTempDirectory(cache.also { it.mkdirs() }.toPath(), "read-").toFile()
        try { return block(directory) } finally { directory.deleteRecursively() }
    }
}

/** Keep line boundaries when possible. Split an oversized paragraph between UTF-8 code points. */
internal fun splitBookChapter(source: Reader, out: OutputStream): List<Int> {
    val capacity = 32 * 1024
    val paragraph = StringBuilder()
    var paragraphBytes = 0
    var segmentBytes = 0
    val sizes = mutableListOf<Int>()
    fun finishSegment() {
        if (segmentBytes == 0) return
        sizes += segmentBytes
        segmentBytes = 0
    }
    fun writeParagraph() {
        if (paragraphBytes == 0) return
        if (segmentBytes + paragraphBytes > capacity) finishSegment()
        out.write(paragraph.toString().toByteArray(Charsets.UTF_8))
        segmentBytes += paragraphBytes
        paragraph.setLength(0)
        paragraphBytes = 0
    }
    while (true) {
        val next = source.read()
        if (next < 0) break
        val first = next.toChar()
        val width = when {
            first.isHighSurrogate() -> 4
            next <= 0x7f -> 1
            next <= 0x7ff -> 2
            else -> 3
        }
        if (paragraphBytes + width > capacity) {
            writeParagraph()
            finishSegment()
        }
        paragraph.append(first)
        if (first.isHighSurrogate()) {
            val low = source.read()
            require(low >= 0 && low.toChar().isLowSurrogate())
            paragraph.append(low.toChar())
        }
        paragraphBytes += width
        if (first == '\n') writeParagraph()
    }
    writeParagraph()
    finishSegment()
    return sizes.ifEmpty { listOf(0) }
}

package com.lightningstudio.watchrss.phone.syncv3

import com.lightningstudio.watchrss.phone.cloud.CloudFormatAccess
import com.lightningstudio.watchrss.phone.cloud.CloudSnapshotCodec
import com.lightningstudio.watchrss.phone.connection.bluetooth.ArticleSyncBody.BodyJsonCursor
import com.lightningstudio.watchrss.phone.syncv2.SyncV2BodyCodec
import com.lightningstudio.watchrss.phone.syncv2.SyncV2Codec
import org.json.JSONObject
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStream
import java.security.MessageDigest
import java.util.zip.GZIPInputStream

internal object SyncV3Books {
    data class Result(val body: SyncV3BlobPacker.Packed, val catalog: SyncV3BlobPacker.Packed)

    /** Stage and authenticate a private snapshot before deriving convergent encryption parameters. */
    fun repack(
        source: File, scratch: File, expectedHash: String, expectedChapters: Int,
        codec: SyncV3BlobCodec, version: Long, write: (String, ByteArray) -> Unit
    ): Result {
        val snapshot = File.createTempFile("book-v3-", ".jsonl", scratch)
        val catalog = File.createTempFile("catalog-v3-", ".pages", scratch)
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            var size = 0L
            source.inputStream().use { input ->
                snapshot.outputStream().use { out ->
                    val buffer = ByteArray(V3_BLOCK)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        size += n
                        if (size > V3_MAX_PLAIN) corrupt()
                        digest.update(buffer, 0, n)
                        out.write(buffer, 0, n)
                    }
                }
            }
            val hash = digest.digest()
            if (SyncV2Codec.hex(hash) != expectedHash) corrupt()
            val catalogDigest = MessageDigest.getInstance("SHA-256")
            catalog.outputStream().buffered().use { out ->
                val page = ArrayList<JSONObject>(100)
                scan(snapshot, expectedChapters) { row, last ->
                    page.add(row)
                    if (page.size == 100 || last) {
                        val bytes = SyncV3Catalog.page(page, last)
                        catalogDigest.update(bytes)
                        out.write(bytes)
                        page.clear()
                    }
                }
            }
            val body = packFile(snapshot, codec, SyncV3BlobKind.BOOK_BODY, version, hash, write)
            val directory = packFile(catalog, codec, SyncV3BlobKind.CATALOG, version, catalogDigest.digest(), write)
            return Result(body, directory)
        } finally {
            snapshot.delete()
            catalog.delete()
        }
    }

    private fun packFile(file: File, codec: SyncV3BlobCodec, kind: SyncV3BlobKind, version: Long,
                         hash: ByteArray, write: (String, ByteArray) -> Unit) =
        file.inputStream().use { input ->
            SyncV3BlobPacker.pack(codec, kind, version, hash, file.length(), 8,
                { _, length -> input.readExact(length) }, write)
        }

    /** The byte cursor counts original LF-terminated lines while the JSON cursor skips large bodies. */
    fun scan(file: File, expectedChapters: Int, emit: (JSONObject, Boolean) -> Unit) {
        if (expectedChapters !in 1..100_000) corrupt()
        file.inputStream().buffered(V3_BLOCK).use { bytes ->
            val decoder = Charsets.UTF_8.newDecoder()
            InputStreamReader(file.inputStream(), decoder).buffered().use { reader ->
                val cursor = BodyJsonCursor(reader, bounded = true, jsonLine = true)
                fun line(fields: (String) -> Unit): Long {
                    cursor.expectObjectStart()
                    val names = mutableSetOf<String>()
                    do {
                        val name = cursor.boundedString(64)
                        if (!names.add(name) || names.size > 64) corrupt()
                        cursor.expect(':')
                        fields(name)
                        val marker = cursor.nextNonWhitespace()
                        if (marker == '}'.code) break
                        if (marker != ','.code) corrupt()
                    } while (true)
                    cursor.finishLine()
                    var length = 0L
                    do {
                        val c = bytes.read()
                        if (c < 0) corrupt()
                        length++
                    } while (c != 10)
                    return length
                }
                var count = 0
                var format = ""
                var version = 0
                var offset = line { field ->
                    when (field) {
                        "format" -> format = cursor.boundedString(32)
                        "chapterCount" -> count = cursor.positiveInteger()
                        "version" -> version = cursor.positiveInteger()
                        else -> cursor.skipValue()
                    }
                }
                if (format != "watchrss-book" || version != 1 || count != expectedChapters) corrupt()
                for (ordinal in 1..count) {
                    var index = 0
                    var title: String? = null
                    val length = line { field ->
                        when (field) {
                            "chapterIndex" -> index = cursor.positiveInteger()
                            "title" -> title = cursor.boundedString(16_384)
                            else -> cursor.skipValue()
                        }
                    }
                    if (index != ordinal) corrupt()
                    emit(JSONObject().put("ordinal", ordinal).put("title", SyncV3Catalog.truncateTitle((title ?: corrupt()).filterNot { it.isISOControl() }))
                        .put("byteOffset", offset).put("byteLength", length), ordinal == count)
                    offset += length
                }
                if (bytes.read() != -1 || cursor.nextNonWhitespace() != -1) corrupt()
            }
        }
    }

    private fun corrupt(): Nothing = throw SyncV3Error("client_chunk_corrupt")
}

internal object SyncV3LegacyBook {
    /**
     * Plaintext goes only to a caller-owned staging destination. The caller publishes it
     * only after this function returns, which authenticates both the carrier and full package.
     */
    fun copy(
        descriptor: JSONObject, root: ByteArray, hash: String, bookId: String, out: OutputStream,
        read: (sha: String, bytes: Int) -> ByteArray
    ): Long {
        val carrier = descriptor.getString("carrierId")
        val snapshot = if (descriptor.isNull("sourceSnapshotId")) null else descriptor.getString("sourceSnapshotId")
        fun checked(sha: String, size: Int, limit: Int): ByteArray {
            if (size !in 51..limit) corrupt()
            return read(sha, size).also { if (it.size != size || v3Cid(it) != sha) corrupt() }
        }
        val manifest = descriptor.getJSONObject("manifest")
        val wire = checked(manifest.getString("sha256"), manifest.getInt("sizeBytes"), 1_048_576)
        val codec = CloudSnapshotCodec()
        val (objectSpec, readerKey) = if (snapshot != null) {
            val old = codec.decryptManifest(root, snapshot, wire)
            old.requireReadable()
            if (old.keyVersion.toLong() != descriptor.getLong("keyVersion")) corrupt()
            val book = old.objects.singleOrNull { it.name == SyncV2BodyCodec.name("book", bookId) } ?: corrupt()
            if (book.access in setOf(CloudFormatAccess.OPAQUE, CloudFormatAccess.ISOLATED) || book.entryRef != null)
                corrupt()
            book.toJson() to codec.unwrapReaderKey(root, book)
        } else {
            val id = SyncV2BodyCodec.uuid(carrier)
            val clear = try {
                open(root, wire, "WRSSCM3", "watchrss/cloud/manifest/v2/$id", "watchrss-cloud-manifest-v2:$id")
            } catch (e: SyncV3Error) {
                if (e.code != "client_aead_invalid") throw e
                open(root, wire, "WRSSCM3", "watchrss/cloud/manifest/v2/$carrier", "watchrss-cloud-manifest-v2:$carrier")
            }
            val parsed = parseCanonicalObject(clear)
            if (parsed.optString("plaintextSha256", parsed.optString("objectsSha256", hash)) != hash ||
                (parsed.has("logicalId") && parsed.getString("logicalId") != bookId) ||
                (parsed.has("snapshotId") && parsed.getString("snapshotId") !in setOf(id, carrier))
            ) corrupt()
            parsed.getJSONArray("objects").objects().single() to root
        }
        try {
            if (objectSpec.has("contentSha256") && objectSpec.getString("contentSha256") != hash) corrupt()
            val original = objectSpec.getLong("originalBytes")
            if (original !in 1..V3_MAX_PLAIN) corrupt()
            val declared = descriptor.getJSONArray("chunks").objects().associate {
                it.getString("sha256") to it.getInt("sizeBytes")
            }
            val chunks = objectSpec.getJSONArray("chunks").objects()
            if (chunks.isEmpty() || chunks.size > 512) corrupt()
            val encoding = objectSpec.getString("encoding")
            val digest = MessageDigest.getInstance("SHA-256")
            var size = 0L
            var encodedSize = 0L
            fun append(content: java.io.InputStream) {
                val buffer = ByteArray(V3_BLOCK)
                while (true) {
                    val count = content.read(buffer)
                    if (count < 0) break
                    size += count
                    if (size > original) corrupt()
                    digest.update(buffer, 0, count)
                    out.write(buffer, 0, count)
                }
            }
            val parts = object : java.io.InputStream() {
                private var index = 0
                private var part = ByteArray(0).inputStream()
                fun next(): ByteArray? {
                    val chunk = chunks.getOrNull(index++) ?: return null
                    val sha = chunk.getString("ciphertextSha256")
                    val length = chunk.getInt("ciphertextBytes")
                    if (declared[sha] != length) corrupt()
                    val bytes = checked(sha, length, 16_777_216)
                    val plainHash = chunk.getString("plaintextSha256")
                    val plain = open(readerKey, bytes, "WRSSCC2", "watchrss/cloud/chunk/v1",
                        "watchrss-cloud-chunk-v1:$plainHash")
                    if (v3Cid(plain) != plainHash || plain.size != chunk.getInt("plaintextBytes")) corrupt()
                    encodedSize += plain.size
                    if (encodedSize > V3_MAX_PLAIN) corrupt()
                    return plain
                }

                override fun read(): Int {
                    val byte = ByteArray(1)
                    return if (read(byte, 0, 1) == -1) -1 else byte[0].toInt() and 255
                }

                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    if (length == 0) return 0
                    while (part.available() == 0) part = (next() ?: return -1).inputStream()
                    return part.read(buffer, offset, length)
                }
            }
            when (encoding) {
                "identity" -> append(parts)
                "gzip" -> GZIPInputStream(parts, V3_BLOCK).use(::append)
                "gzip-chunks-v1" -> while (true) {
                    val part = parts.next() ?: break
                    GZIPInputStream(part.inputStream(), V3_BLOCK).use(::append)
                }
                else -> corrupt()
            }
            if (size != original || encodedSize != objectSpec.getLong("encodedBytes") ||
                SyncV2Codec.hex(digest.digest()) != hash) corrupt()
            return size
        } finally {
            if (readerKey !== root) readerKey.fill(0)
        }
    }

    private fun open(root: ByteArray, wire: ByteArray, magic: String, info: String, aad: String): ByteArray =
        with(SyncV2Codec) {
            if (wire.size < 51 || !wire.copyOfRange(0, 7).contentEquals(utf8(magic))) corrupt()
            val key = hkdf(root, wire.copyOfRange(7, 23), utf8(info))
            try {
                v3Decrypt(key, wire.copyOfRange(23, 35), utf8(aad), wire.copyOfRange(35, wire.size))
            } finally {
                key.fill(0)
            }
        }

    private fun corrupt(): Nothing = throw SyncV3Error("client_chunk_corrupt")
}

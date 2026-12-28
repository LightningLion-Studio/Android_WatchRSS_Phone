package com.lightningstudio.watchrss.phone.syncv3

import com.lightningstudio.watchrss.phone.syncv2.SyncV2Codec
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.GZIPInputStream

internal const val V3_BLOCK = 65_536
internal const val V3_MAX_PLAIN = 268_435_456L
internal const val V3_RECORD_OVERHEAD = 80

internal enum class SyncV3BlobKind(val code: Int, val wireName: String) {
    BOOK_BODY(1, "book_body"), CATALOG(2, "catalog"), NOTE_BODY(3, "note_body"),
    ATTACHMENT(4, "attachment"), RSS_BODY(5, "rss_body");
}

internal class SyncV3BlobCodec(private val keys: SyncV3Keys) {
    data class Identity(val kind: SyncV3BlobKind, val version: Long, val id: ByteArray, val salt: ByteArray)
    data class Header(
        val kind: SyncV3BlobKind, val version: Long, val index: Long, val plainLength: Int,
        val encodedLength: Int, val id: ByteArray, val salt: ByteArray, val total: Long, val flags: Int
    ) {
        val manifest get() = index == 0xffffffffL
        val gzip get() = flags and 2 != 0
        val last get() = flags and 1 != 0
        val purpose get() = when {
            manifest -> "manifest"
            gzip -> "encoded-chunk"
            else -> "blob"
        }
    }

    fun identity(kind: SyncV3BlobKind, version: Long, hash: ByteArray): Identity = with(SyncV2Codec) {
        require(hash.size == 32)
        val kindBytes = utf8(kind.wireName)
        Identity(kind, version, keys.keyed(version, "blob-id", kindBytes, hash),
            keys.keyed(version, "blob-salt", kindBytes, hash))
    }

    private fun recordSalt(fields: Header, header: ByteArray, encoded: ByteArray) = with(SyncV2Codec) {
        keys.keyed(fields.version, "${fields.purpose}-salt", utf8(fields.kind.wireName), fields.id,
            header.copyOfRange(6, 24), header.copyOfRange(56, 64), sha(encoded))
    }

    fun secrets(header: ByteArray): Pair<ByteArray, ByteArray> = with(SyncV2Codec) {
        val fields = parseHeader(header)
        val plane = keys.domain(fields.version, if (fields.kind == SyncV3BlobKind.CATALOG) "catalog" else "chunk")
        fun derive(label: String) = hkdf(plane, fields.salt, lp(
            utf8("$V3_CONTEXT/${fields.purpose}-$label"), utf8(keys.accountId), u32(fields.version),
            utf8(fields.kind.wireName), utf8(hex(fields.id))
        ))
        derive("key") to (derive("nonce").copyOf(8) + u32(fields.index))
    }

    fun seal(identity: Identity, index: Long, total: Long, plainLength: Int, flags: Int, encoded: ByteArray): ByteArray {
        val header = ByteBuffer.allocate(64).put(MAGIC).put(3).put(identity.kind.code.toByte())
            .put(flags.toByte()).put(0).put(u32(identity.version)).put(u32(index))
            .putInt(plainLength).putInt(encoded.size).put(identity.id).put(identity.salt).putLong(total).array()
        val fields = parseHeader(header)
        if (fields.purpose != "blob") recordSalt(fields, header, encoded).copyInto(header, 40)
        val (key, nonce) = secrets(header)
        return header + SyncV2Codec.encrypt(key, nonce, SyncV2Codec.utf8(keys.accountId) + header, encoded)
    }

    fun open(wire: ByteArray): ByteArray {
        if (wire.size !in V3_RECORD_OVERHEAD..V3_RECORD_OVERHEAD + V3_BLOCK) corrupt()
        val header = wire.copyOfRange(0, 64)
        val fields = parseHeader(header)
        val (key, nonce) = secrets(header)
        val encoded = v3Decrypt(key, nonce, SyncV2Codec.utf8(keys.accountId) + header,
            wire.copyOfRange(64, wire.size))
        val start = fields.index * V3_BLOCK
        if (encoded.size != fields.encodedLength || fields.total !in 0..V3_MAX_PLAIN) corrupt()
        if (fields.manifest) {
            if (!fields.last || fields.gzip || fields.plainLength.toLong() != fields.total) corrupt()
        } else if (start > fields.total || fields.plainLength.toLong() != minOf(V3_BLOCK.toLong(), fields.total - start) ||
            fields.last != (start + fields.plainLength == fields.total) || (fields.plainLength == 0 && fields.index != 0L) ||
            (fields.kind == SyncV3BlobKind.CATALOG && !fields.gzip)
        ) corrupt()
        if (fields.purpose != "blob" && !MessageDigest.isEqual(fields.salt, recordSalt(fields, header, encoded))) corrupt()
        val plain = if (fields.gzip) try {
            GZIPInputStream(encoded.inputStream()).use { input ->
                input.readExact(fields.plainLength).also { if (input.read() != -1) corrupt() }
            }
        } catch (e: IOException) {
            throw SyncV3Error("client_chunk_corrupt", e)
        } else encoded
        if (plain.size != fields.plainLength) corrupt()
        return plain
    }

    companion object {
        private val MAGIC = byteArrayOf(87, 82, 67, 51)
        private fun corrupt(): Nothing = throw SyncV3Error("client_chunk_corrupt")

        fun parseHeader(bytes: ByteArray): Header {
            if (bytes.size < 64 || !bytes.copyOfRange(0, 4).contentEquals(MAGIC) || bytes[4] != 3.toByte()) corrupt()
            val kind = SyncV3BlobKind.entries.firstOrNull { it.code == bytes[5].toInt() } ?: corrupt()
            val flags = bytes[6].toInt()
            if (flags !in 0..3 || bytes[7] != 0.toByte()) corrupt()
            val fields = ByteBuffer.wrap(bytes, 8, 56)
            val version = fields.int.toLong() and 0xffffffffL
            val index = fields.int.toLong() and 0xffffffffL
            val plainLength = fields.int
            val encodedLength = fields.int
            if (plainLength !in 0..V3_BLOCK || encodedLength !in 0..V3_BLOCK) corrupt()
            val id = ByteArray(16).also(fields::get)
            val salt = ByteArray(16).also(fields::get)
            return Header(kind, version, index, plainLength, encodedLength, id, salt, fields.long, flags)
        }
    }
}

internal object SyncV3Gzip {
    private val bases = intArrayOf(3, 4, 5, 6, 7, 8, 9, 10, 11, 13, 15, 17, 19, 23, 27, 31, 35, 43, 51, 59, 67, 83, 99, 115, 131, 163, 195, 227, 258)
    private val bits = intArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 2, 2, 3, 3, 3, 3, 4, 4, 4, 4, 5, 5, 5, 5, 0)

    fun encode(plain: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x1f, 0x8b.toByte(), 8, 0, 0, 0, 0, 0, 0, 0xff.toByte()))
        var pending = 0
        var count = 0
        fun write(value: Int, width: Int) {
            pending = pending or (value shl count)
            count += width
            while (count >= 8) {
                out.write(pending and 255)
                pending = pending ushr 8
                count -= 8
            }
        }
        fun fixed(value: Int) {
            val (code, width) = when (value) {
                in 0..143 -> (0x30 + value) to 8
                in 144..255 -> (0x190 + value - 144) to 9
                in 256..279 -> (value - 256) to 7
                else -> (0xc0 + value - 280) to 8
            }
            write(Integer.reverse(code) ushr (32 - width), width)
        }
        write(3, 3)
        var index = 0
        while (index < plain.size) {
            val byte = plain[index]
            var end = index + 1
            while (end < plain.size && plain[end] == byte) end++
            fixed(byte.toInt() and 255)
            var left = end - index - 1
            while (left >= 3) {
                val length = minOf(left, 258)
                val code = bases.indexOfLast { it <= length }
                fixed(257 + code)
                write(length - bases[code], bits[code])
                write(0, 5)
                left -= length
            }
            repeat(left) { fixed(byte.toInt() and 255) }
            index = end
        }
        fixed(256)
        if (count > 0) out.write(pending)
        out.write(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(CRC32().apply { update(plain) }.value.toInt()).putInt(plain.size).array())
        return out.toByteArray()
    }
}

internal object SyncV3Catalog {
    fun truncateTitle(title: String): String {
        val bytes = SyncV2Codec.utf8(title)
        if (bytes.size <= 240) return title
        var boundary = 240
        while (bytes[boundary].toInt() and 0xc0 == 0x80) boundary--
        return String(bytes, 0, boundary, Charsets.UTF_8)
    }

    fun page(entries: List<JSONObject>, last: Boolean): ByteArray {
        require(entries.size <= 100)
        val plain = jsonBytes(JSONArray(entries.map { row ->
            row.copyJson().put("title", truncateTitle(row.getString("title").filterNot { it.isISOControl() }))
        }))
        require(plain.size <= V3_BLOCK)
        return if (last) plain else ByteArray(V3_BLOCK) { 0x20 }.also { plain.copyInto(it) }
    }
}

internal object SyncV3BlobPacker {
    data class Packed(val manifest: JSONObject, val cid: String, val record: ByteArray)
    data class Range(val cid: String, val start: Int, val end: Int) {
        override fun toString() = "bytes=$start-$end"
    }

    fun pack(
        codec: SyncV3BlobCodec, kind: SyncV3BlobKind, version: Long, hash: ByteArray, total: Long,
        group: Int, read: (index: Int, length: Int) -> ByteArray, write: (cid: String, bytes: ByteArray) -> Unit
    ): Packed {
        require(total in 0..V3_MAX_PLAIN && group in setOf(1, 2, 4, 8))
        val identity = codec.identity(kind, version, hash)
        val compressed = kind == SyncV3BlobKind.CATALOG
        val count = maxOf(1, ((total + V3_BLOCK - 1) / V3_BLOCK).toInt())
        val segments = JSONArray()
        val digest = MessageDigest.getInstance("SHA-256")
        for (start in 0 until count step group) {
            val segment = ByteArrayOutputStream()
            val lengths = JSONArray()
            val end = minOf(start + group, count)
            for (index in start until end) {
                val length = minOf(V3_BLOCK.toLong(), total - index.toLong() * V3_BLOCK).toInt()
                val plain = read(index, length)
                if (plain.size != length) throw SyncV3Error("client_chunk_corrupt")
                digest.update(plain)
                val encoded = if (compressed) SyncV3Gzip.encode(plain) else plain
                val flags = (if (index == count - 1) 1 else 0) or (if (compressed) 2 else 0)
                val record = codec.seal(identity, index.toLong(), total, length, flags, encoded)
                segment.write(record)
                lengths.put(record.size)
            }
            val bytes = segment.toByteArray()
            val cid = v3Cid(bytes)
            val entry = JSONObject().put("chunkStart", start).put("chunkCount", end - start)
                .put("cid", cid).put("wireBytes", bytes.size)
            if (compressed) entry.put("chunkWireLens", lengths)
            segments.put(entry)
            write(cid, bytes)
        }
        if (!MessageDigest.isEqual(hash, digest.digest())) throw SyncV3Error("client_chunk_corrupt")
        val manifest = JSONObject().put("version", 3).put("blobId", SyncV2Codec.hex(identity.id))
            .put("blobKind", kind.wireName).put("chunkCount", count).put("chunkPlainSize", V3_BLOCK)
            .put("chunksPerSegment", group).put("compressed", compressed)
            .put("plainSha256", SyncV2Codec.hex(hash)).put("plainTotalBytes", total).put("segments", segments)
        val clear = jsonBytes(manifest)
        val wire = codec.seal(identity, 0xffffffffL, clear.size.toLong(), clear.size, 1, clear)
        val cid = v3Cid(wire)
        write(cid, wire)
        return Packed(manifest, cid, wire)
    }

    fun range(manifest: JSONObject, index: Int): Range {
        require(index in 0 until manifest.getInt("chunkCount"))
        val group = manifest.getInt("chunksPerSegment")
        require(group in setOf(1, 2, 4, 8))
        val segment = manifest.getJSONArray("segments").getJSONObject(index / group)
        val local = index % group
        val wireBytes = segment.getInt("wireBytes")
        val lengths = segment.optJSONArray("chunkWireLens")
        val start = if (lengths == null) local * (V3_BLOCK + V3_RECORD_OVERHEAD)
            else (0 until local).sumOf(lengths::getInt)
        val end = when {
            lengths != null -> start + lengths.getInt(local) - 1
            local + 1 == segment.getInt("chunkCount") -> wireBytes - 1
            else -> start + V3_BLOCK + V3_RECORD_OVERHEAD - 1
        }
        require(end in start until wireBytes && end - start + 1 in V3_RECORD_OVERHEAD..V3_BLOCK + V3_RECORD_OVERHEAD)
        return Range(segment.getString("cid"), start, end)
    }

    fun references(vararg blobs: Packed, cover: String? = null) =
        (blobs.flatMap { blob -> listOf(blob.cid) + blob.manifest.getJSONArray("segments").objects()
            .map { it.getString("cid") } } + listOfNotNull(cover)).distinct().sorted()
}

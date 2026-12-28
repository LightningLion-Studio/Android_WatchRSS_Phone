package com.lightningstudio.watchrss.phone.syncv3

import com.lightningstudio.watchrss.phone.syncv2.SyncV2Codec
import org.json.JSONObject

internal class SyncV3BlobReader(
    private val http: SyncV3Http, private val codec: SyncV3BlobCodec,
    private val cached: (String) -> ByteArray? = { null }
) {
    data class Manifest(val value: JSONObject, val header: SyncV3BlobCodec.Header) {
        val count get() = value.getInt("chunkCount")
        val id get() = value.getString("blobId")
    }

    suspend fun prefetch(library: String, cids: List<String>) {
        val uncached = cids.distinct().filter { cid -> cached(cid)?.takeIf { v3Cid(it) == cid } == null }
        if (uncached.isNotEmpty()) http.prefetchDownloadUrls(library, uncached)
    }

    suspend fun manifest(library: String, cid: String): Manifest {
        val record = cached(cid)?.takeIf { v3Cid(it) == cid } ?: http.readBlob(library, cid)
        val header = SyncV3BlobCodec.parseHeader(record)
        if (!header.manifest) corrupt()
        val value = parseCanonicalObject(codec.open(record))
        val total = value.getLong("plainTotalBytes")
        if (total !in 0..V3_MAX_PLAIN ||
            value.getInt("version") != 3 || value.getInt("chunkPlainSize") != V3_BLOCK ||
            value.getString("blobId") != SyncV2Codec.hex(header.id) ||
            value.getString("blobKind") != header.kind.wireName
        ) corrupt()
        val count = maxOf(1, ((total + V3_BLOCK - 1) / V3_BLOCK).toInt())
        val group = value.getInt("chunksPerSegment")
        if (count != value.getInt("chunkCount") || group !in setOf(1, 2, 4, 8)) corrupt()
        val segments = value.getJSONArray("segments").objects()
        if (segments.size != (count + group - 1) / group) corrupt()
        val compressed = value.getBoolean("compressed")
        for ((index, segment) in segments.withIndex()) {
            val start = index * group
            val segmentCount = minOf(group, count - start)
            if (segment.getInt("chunkStart") != start || segment.getInt("chunkCount") != segmentCount) corrupt()
            SyncV2Codec.unhex(segment.getString("cid"), 32)
            val wireBytes = segment.getInt("wireBytes")
            val lengths = segment.optJSONArray("chunkWireLens")
            val expected = if (compressed) {
                if (lengths == null || lengths.length() != segmentCount) corrupt()
                lengths.ints().sumOf { length ->
                    if (length !in V3_RECORD_OVERHEAD..V3_RECORD_OVERHEAD + V3_BLOCK) corrupt()
                    length
                }
            } else {
                if (lengths != null) corrupt()
                minOf(segmentCount.toLong() * V3_BLOCK, total - start.toLong() * V3_BLOCK).toInt() +
                    segmentCount * V3_RECORD_OVERHEAD
            }
            if (wireBytes != expected) corrupt()
        }
        return Manifest(value, header)
    }

    suspend fun wireChunk(library: String, manifest: Manifest, index: Int): ByteArray {
        val range = SyncV3BlobPacker.range(manifest.value, index)
        val segment = cached(range.cid)
        val fromCache = segment != null && range.end < segment.size && v3Cid(segment) == range.cid
        val wire = if (fromCache) {
            segment!!.copyOfRange(range.start, range.end + 1)
        } else {
            try {
                http.chunk(library, range)
            } catch (error: SyncV3HttpError) {
                if (error.code == "integrity_mismatch") {
                    http.reportCorruptBestEffort(library, range.cid)
                    corrupt()
                }
                throw error
            }
        }
        val actual = SyncV3BlobCodec.parseHeader(wire)
        val total = manifest.value.getLong("plainTotalBytes")
        val expectedSize = minOf(V3_BLOCK.toLong(), total - index.toLong() * V3_BLOCK).toInt()
        if (actual.index != index.toLong() || actual.kind != manifest.header.kind ||
            actual.version != manifest.header.version || !actual.id.contentEquals(manifest.header.id) ||
            actual.total != total || actual.plainLength != expectedSize ||
            actual.gzip != manifest.value.getBoolean("compressed") || actual.last != (index == manifest.count - 1) ||
            actual.encodedLength + V3_RECORD_OVERHEAD != wire.size
        ) {
            if (!fromCache) {
                // Verify full segment bytes against its SHA-256 CID; report-corrupt triggers if corrupt.
                runCatching { http.readBlob(library, range.cid) }
            }
            corrupt()
        }
        return wire
    }

    suspend fun plainChunk(library: String, manifest: Manifest, index: Int): ByteArray =
        codec.open(wireChunk(library, manifest, index))

    private fun corrupt(): Nothing = throw SyncV3Error("client_chunk_corrupt")
}

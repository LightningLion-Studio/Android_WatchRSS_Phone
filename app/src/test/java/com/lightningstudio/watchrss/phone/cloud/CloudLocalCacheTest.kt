package com.lightningstudio.watchrss.phone.cloud

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CloudLocalCacheTest {
    @Test
    fun `unfinished upload survives restart and pruning without becoming a completed head`() = withCache { root, cache ->
        val bytes = "pending ciphertext".toByteArray()
        val sha = CloudSnapshotCodec.sha256(bytes)
        cache.storeChunk("owner", sha, bytes)
        cache.storePendingManifest("owner", "pending-1", "manifest".toByteArray(), listOf(sha))
        val reconstructed = CloudLocalCache(root)
        assertNull(reconstructed.loadLatestManifest("owner"))
        assertEquals("pending-1", reconstructed.loadPendingManifest("owner")?.first)
        assertNull(reconstructed.loadPendingManifest("other"))
        reconstructed.prune("owner", maxBytes = 0, keepManifestCount = 1)
        assertArrayEquals(bytes, reconstructed.loadChunk("owner", sha))
        reconstructed.clearPendingManifest("owner", "different")
        assertEquals("pending-1", reconstructed.loadPendingManifest("owner")?.first)
        reconstructed.clearPendingManifest("owner", "pending-1")
        assertNull(reconstructed.loadPendingManifest("owner"))
    }

    @Test
    fun `prune keeps local head and removes unreferenced snapshots and chunks`() = withCache { root, cache ->
        val userId = "user-1"
        val retainedChunk = "retained".toByteArray()
        val removedChunk = "removed".toByteArray()
        val retainedSha = CloudSnapshotCodec.sha256(retainedChunk)
        val removedSha = CloudSnapshotCodec.sha256(removedChunk)
        cache.storeChunk(userId, retainedSha, retainedChunk)
        cache.storeChunk(userId, removedSha, removedChunk)
        cache.storeManifest(userId, "snapshot-1", "one".toByteArray(), markAsLocalHead = true)
        cache.recordManifestReferences(userId, "snapshot-1", listOf(retainedSha))
        cache.storeManifest(userId, "snapshot-2", "two".toByteArray(), markAsLocalHead = false)
        cache.recordManifestReferences(userId, "snapshot-2", listOf(removedSha))
        val manifestDirectory = requireNotNull(
            root.walkTopDown().first { it.name == "snapshot-1.bin" }.parentFile
        )
        val abandonedTemporary = manifestDirectory.resolve("abandoned.bin.tmp")
            .apply { writeText("partial") }

        val result = cache.prune(userId, keepManifestCount = 1)

        assertArrayEquals("one".toByteArray(), cache.loadLatestManifest(userId)?.second)
        assertArrayEquals(retainedChunk, cache.loadChunk(userId, retainedSha))
        assertNull(cache.loadManifest(userId, "snapshot-2"))
        assertNull(cache.loadChunk(userId, removedSha))
        assertEquals(1, result.retainedManifestCount)
        assertTrue(root.walkTopDown().none { it.name == "snapshot-2.refs" })
        assertTrue(!abandonedTemporary.exists())
    }

    @Test
    fun `quota evicts cached chunks even when retained manifest references them`() = withCache { root, cache ->
        val userId = "user-2"
        val first = "first-chunk".toByteArray()
        val second = "second-chunk".toByteArray()
        val firstSha = CloudSnapshotCodec.sha256(first)
        val secondSha = CloudSnapshotCodec.sha256(second)
        cache.storeChunk(userId, firstSha, first)
        cache.storeChunk(userId, secondSha, second)
        cache.storeManifest(userId, "snapshot-1", "manifest".toByteArray(), markAsLocalHead = true)
        cache.recordManifestReferences(userId, "snapshot-1", listOf(firstSha, secondSha))
        root.walkTopDown().first { it.name == "$firstSha.bin" }.setLastModified(1L)
        root.walkTopDown().first { it.name == "$secondSha.bin" }.setLastModified(2L)
        val currentBytes = root.walkTopDown().filter(File::isFile).sumOf(File::length)

        cache.prune(userId, maxBytes = currentBytes - first.size)

        assertNull(cache.loadChunk(userId, firstSha))
        assertArrayEquals(second, cache.loadChunk(userId, secondSha))
    }

    @Test
    fun `deleting local head removes its cache and latest pointer`() = withCache { _, cache ->
        val userId = "user-3"
        val chunk = "body".toByteArray()
        val sha = CloudSnapshotCodec.sha256(chunk)
        cache.storeChunk(userId, sha, chunk)
        cache.storeManifest(userId, "snapshot-1", "manifest".toByteArray(), markAsLocalHead = true)
        cache.recordManifestReferences(userId, "snapshot-1", listOf(sha))

        cache.deleteSnapshot(userId, "snapshot-1")

        assertNull(cache.loadLatestManifest(userId))
        assertNull(cache.loadManifest(userId, "snapshot-1"))
        assertNull(cache.loadChunk(userId, sha))
    }

    @Test
    fun `retired cache removes only old unreferenced chunks in the selected scope`() = withCache { root, cache ->
        fun chunk(owner: String, value: String, modified: Long): String {
            val bytes = value.toByteArray()
            val hash = CloudSnapshotCodec.sha256(bytes)
            cache.storeChunk(owner, hash, bytes)
            assertTrue(root.walkTopDown().first { it.name == "$hash.bin" }.setLastModified(modified))
            return hash
        }
        val old = chunk("owner", "orphan", 1L)
        val fresh = chunk("owner", "recent", 3_000L)
        val referenced = chunk("owner", "restore", 1L)
        val other = chunk("other", "other-scope", 1L)
        cache.storeManifest("owner", "snapshot-1", byteArrayOf(1), markAsLocalHead = true)

        // A missing reference sidecar or any pending upload makes the closure uncertain.
        assertEquals(0L, cache.pruneRetiredChunks("owner", 2_000L) { true })
        cache.recordManifestReferences("owner", "snapshot-1", listOf(referenced))
        cache.storePendingManifest("owner", "snapshot-2", byteArrayOf(2), listOf(old))
        assertEquals(0L, cache.pruneRetiredChunks("owner", 2_000L) { true })
        assertArrayEquals("orphan".toByteArray(), cache.loadChunk("owner", old))
        cache.clearPendingManifest("owner", "snapshot-2")
        cache.recordManifestReferences("owner", "snapshot-2", emptyList())

        assertEquals(0L, cache.pruneRetiredChunks("owner", 2_000L) { false })
        assertArrayEquals("orphan".toByteArray(), cache.loadChunk("owner", old))
        assertEquals(6L, cache.pruneRetiredChunks("owner", 2_000L) { true })
        assertNull(cache.loadChunk("owner", old))
        assertArrayEquals("recent".toByteArray(), cache.loadChunk("owner", fresh))
        assertArrayEquals("restore".toByteArray(), cache.loadChunk("owner", referenced))
        assertArrayEquals("other-scope".toByteArray(), cache.loadChunk("other", other))
        assertEquals("snapshot-1", cache.loadLatestManifest("owner")?.first)
    }

    private fun withCache(block: (File, CloudLocalCache) -> Unit) {
        val root = Files.createTempDirectory("watchrss-cloud-cache-test").toFile()
        try {
            block(root, CloudLocalCache(root))
        } finally {
            root.deleteRecursively()
        }
    }
}

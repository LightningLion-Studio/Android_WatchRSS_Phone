package com.lightningstudio.watchrss.phone.cloud

import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, manifest = Config.NONE, sdk = [35])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class PhoneCloudRecordStoreTest {

    @Test
    fun concurrentSaveRssStatePreservesIndependentFields() {
        val context = RuntimeEnvironment.getApplication()
        val owner = "owner-${System.nanoTime()}"
        val sourceId = "https://example.com/feed.xml"
        val articleHash = "article-hash-1"

        val store = PhoneCloudRecordStore(context)
        val executor = Executors.newFixedThreadPool(3)
        try {
            store.clear(owner)
            store.saveRssState(
                owner,
                JSONObject()
                    .put("sourceId", sourceId)
                    .put("articleIdHash", articleHash)
                    .put("sourceDeviceId", "phone")
                    .put("isRead", false)
                    .put("readingProgress", 0.0)
                    .put("readingPositionBytes", 0L)
                    .put("readingPositionContentHash", "h0")
                    .put("readingPositionChangedAt", 1L)
                    .put("favoriteSaved", false)
                    .put("favoriteSortOrder", 0L)
                    .put("favoriteChangedAt", 1L)
                    .put("watchLaterSaved", false)
                    .put("watchLaterSortOrder", 0L)
                    .put("watchLaterChangedAt", 1L)
                    .put("deleted", false)
                    .put("deletedAt", 0L)
            )

            val iterations = 60
            val barrier = CyclicBarrier(2)
            val stopReader = AtomicBoolean(false)
            val failure = AtomicReference<Throwable?>(null)
            val writersDone = CountDownLatch(2)

            // Concurrent reader verifies WAL reads never fail with IllegalStateException.
            val readerFuture = executor.submit {
                try {
                    while (!stopReader.get()) {
                        store.rssStates(owner)
                    }
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                }
            }

            // Writer 1: updates reading progress fields only.
            executor.submit {
                try {
                    for (i in 1..iterations) {
                        barrier.await(10, TimeUnit.SECONDS)
                        val progress = i.toDouble() / iterations.toDouble()
                        store.saveRssState(
                            owner,
                            JSONObject()
                                .put("sourceId", sourceId)
                                .put("articleIdHash", articleHash)
                                .put("sourceDeviceId", "phone")
                                .put("isRead", true)
                                .put("readingProgress", progress)
                                .put("readingPositionBytes", i * 100L)
                                .put("readingPositionContentHash", "h$i")
                                .put("readingPositionChangedAt", 100L + i)
                                .put("favoriteSaved", false)
                                .put("favoriteSortOrder", 0L)
                                .put("favoriteChangedAt", 1L)
                                .put("watchLaterSaved", false)
                                .put("watchLaterSortOrder", 0L)
                                .put("watchLaterChangedAt", 1L)
                                .put("deleted", false)
                                .put("deletedAt", 0L)
                        )
                    }
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                } finally {
                    writersDone.countDown()
                }
            }

            // Writer 2: updates favorite and watch-later fields only.
            executor.submit {
                try {
                    for (i in 1..iterations) {
                        barrier.await(10, TimeUnit.SECONDS)
                        val saved = (i % 2 == 0)
                        store.saveRssState(
                            owner,
                            JSONObject()
                                .put("sourceId", sourceId)
                                .put("articleIdHash", articleHash)
                                .put("sourceDeviceId", "watch")
                                .put("isRead", false)
                                .put("readingProgress", 0.0)
                                .put("readingPositionBytes", 0L)
                                .put("readingPositionContentHash", "h0")
                                .put("readingPositionChangedAt", 1L)
                                .put("favoriteSaved", saved)
                                .put("favoriteSortOrder", 500L + i)
                                .put("favoriteChangedAt", 200L + i)
                                .put("watchLaterSaved", true)
                                .put("watchLaterSortOrder", 900L + i)
                                .put("watchLaterChangedAt", 300L + i)
                                .put("deleted", false)
                                .put("deletedAt", 0L)
                        )
                    }
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                } finally {
                    writersDone.countDown()
                }
            }

            assertTrue("Writers timed out", writersDone.await(30, TimeUnit.SECONDS))
            stopReader.set(true)
            readerFuture.get(10, TimeUnit.SECONDS)
            assertNull("Unexpected concurrent error: ${failure.get()}", failure.get())

            val states = store.rssStates(owner)
            assertEquals(1, states.size)
            val finalState = states.single()
            assertEquals(true, finalState.getBoolean("isRead"))
            assertEquals(1.0, finalState.getDouble("readingProgress"), 1e-6)
            assertEquals(iterations * 100L, finalState.getLong("readingPositionBytes"))
            assertEquals(100L + iterations, finalState.getLong("readingPositionChangedAt"))
            assertEquals(true, finalState.getBoolean("favoriteSaved"))
            assertEquals(500L + iterations, finalState.getLong("favoriteSortOrder"))
            assertEquals(200L + iterations, finalState.getLong("favoriteChangedAt"))
            assertEquals(true, finalState.getBoolean("watchLaterSaved"))
            assertEquals(900L + iterations, finalState.getLong("watchLaterSortOrder"))
            assertEquals(300L + iterations, finalState.getLong("watchLaterChangedAt"))
        } finally {
            executor.shutdownNow()
            store.clear(owner)
            store.close()
        }
    }

    @Test
    fun transactionErrorPathKeepsSharedHelperOpenForConcurrentReaders() {
        val context = RuntimeEnvironment.getApplication()
        val owner = "owner-err-${System.nanoTime()}"
        val store = PhoneCloudRecordStore(context)
        try {
            store.clear(owner)
            store.saveDocument(owner, "doc-1", "1", "{\"k\":\"v1\"}", CloudFormatAccess.WRITABLE)

            // Leave a native transaction open on the writable database to trigger
            // "cannot start a transaction within a transaction" on the next runSafeTransaction.
            val db = store.writableDatabase
            db.execSQL("BEGIN IMMEDIATE")

            // saveRssState should recover via ROLLBACK without closing the shared SQLiteOpenHelper.
            store.saveRssState(
                owner,
                JSONObject()
                    .put("sourceId", "https://example.com/rss")
                    .put("articleIdHash", "hash-recover")
                    .put("readingPositionChangedAt", 10L)
                    .put("favoriteSaved", true)
                    .put("favoriteChangedAt", 20L)
            )

            assertTrue("Shared SQLiteDatabase must remain open", db.isOpen)
            assertEquals("{\"k\":\"v1\"}", store.document(owner, "doc-1"))
            assertEquals(1, store.rssStates(owner).size)
        } finally {
            store.clear(owner)
            store.close()
        }
    }

    @Test fun restrictedDocumentsProtectRetiredRecordsAndFiles() {
        PhoneCloudRecordStore(RuntimeEnvironment.getApplication()).use { store ->
            for (access in listOf(CloudFormatAccess.READ_ONLY, CloudFormatAccess.OPAQUE, CloudFormatAccess.ISOLATED)) {
                store.saveDocument("owner", "row", "1", "keep", access)
                assertEquals(0L, store.pruneRetired("owner", true) { error("deleted file for $access") })
                assertEquals("keep", store.document("owner", "row"))
            }
        }
    }

    @Test fun scopedDirectoryCleanupRejectsTraversalAndDoesNotFollowLinks() {
        val files = java.nio.file.Files.createTempDirectory("retired-cache").toFile()
        try {
            val foreign = files.resolve("foreign").apply { mkdir(); resolve("keep").writeText("keep") }
            val name = "a".repeat(64)
            val repo = files.resolve("syncv2/$name").apply { mkdirs() }
            java.nio.file.Files.createSymbolicLink(repo.resolve("outside").toPath(), foreign.toPath())
            assertEquals(0L, pruneRetiredRepository(files, "../foreign"))
            assertEquals(0L, pruneRetiredRepository(files, ""))
            assertTrue(repo.isDirectory)
            pruneRetiredRepository(files, name)
            assertTrue(!repo.exists())
            assertEquals("keep", foreign.resolve("keep").readText())
        } finally { files.deleteRecursively() }
    }

}

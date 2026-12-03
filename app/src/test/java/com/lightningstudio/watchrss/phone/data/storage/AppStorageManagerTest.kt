package com.lightningstudio.watchrss.phone.data.storage

import android.app.Application
import android.content.Context
import com.lightningstudio.watchrss.phone.data.local.CloudExportFileWitness
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(manifest=Config.NONE,sdk=[35],application=Application::class)
class AppStorageManagerTest {
    @Test fun clearingRegenerableWatchCopiesDoesNotDeleteOriginalsOrSignalCloudContentDeletion()=runBlocking {
        val context:Context=RuntimeEnvironment.getApplication()
        val root=context.filesDir
        val original=File(root,"reader_assets/backgrounds/fix3-original.mp4")
        val font=File(root,"reader_assets/fonts/fix3-font.ttf")
        val variant=File(root,"reader_assets/variants/fix3-copy.mp4")
        CloudExportFileWitness.writeBytes(original,"original".toByteArray())
        CloudExportFileWitness.writeBytes(font,"font".toByteArray())
        CloudExportFileWitness.writeBytes(variant,"regenerable copy".toByteArray())
        val before=CloudExportFileWitness.observe(root)
        assertTrue(AppStorageManager(context).clearWatchBackgroundCopies()>0)
        assertEquals("original",original.readText());assertEquals("font",font.readText())
        assertFalse(variant.exists())
        assertEquals(before,CloudExportFileWitness.observe(root))
    }
    @Test fun cacheCleanupPreservesActiveAndRecentArchives() = runBlocking {
        val context: Context = RuntimeEnvironment.getApplication()
        val staging = File(context.cacheDir, TransferTemporaryFiles.CLOUD_STAGING).apply { mkdirs() }
        val old = File(staging, "private-library.wrss").apply {
            writeText("stale")
            assertTrue(setLastModified(1L))
        }
        val oldGenerated = File(staging, "private-library-1234.wrss").apply {
            writeText("stale")
            assertTrue(setLastModified(1L))
        }
        val fresh = File(staging, "private-library-42.wrss").apply { writeText("fresh") }
        val unrelated = File(staging, "recovery.wrss").apply { writeText("retain") }
        val generic = File(context.cacheDir, "thumbnail.bin").apply { writeText("thumbnail") }
        TransferTemporaryFiles.createArchive(context.cacheDir).use { lease ->
            lease.file.writeText("active")
            assertTrue(lease.file.setLastModified(1L))

            assertEquals(19L, AppStorageManager(context).clearCache())

            assertFalse(old.exists())
            assertFalse(oldGenerated.exists())
            assertFalse(generic.exists())
            assertEquals("fresh", fresh.readText())
            assertEquals("retain", unrelated.readText())
            assertEquals("active", lease.file.readText())
        }
        assertFalse(staging.listFiles().orEmpty().any { it.lastModified() == 1L })
    }

    @Test fun summaryTotalUsesTheRecentResultUntilTheIntervalEndsOrACleanupChangesIt()=runBlocking {
        val context:Context=RuntimeEnvironment.getApplication()
        var now=1_000L
        val manager=AppStorageManager(context){now}
        val file=File(context.filesDir,"a4-total.bin")
        file.writeBytes(ByteArray(1000))
        val first=manager.totalBytes()
        file.writeBytes(ByteArray(5000))
        now+=AppStorageManager.TOTAL_REFRESH_INTERVAL_MILLIS-1
        assertEquals(first,manager.totalBytes())
        now+=1
        assertEquals(first+4000,manager.totalBytes())
        file.writeBytes(ByteArray(1000))
        assertEquals(first+4000,manager.totalBytes())
        // A full calculation and a cleanup always replace the summary value.
        assertEquals(first,manager.calculate().totalBytes)
        assertEquals(first,manager.totalBytes())
        file.writeBytes(ByteArray(3000))
        manager.clearCache()
        assertEquals(first+2000,manager.totalBytes())
    }

    @Test fun breakdownSeparatesBooksArticleTextAndSyncCache() = runBlocking {
        val context: Context = RuntimeEnvironment.getApplication()
        val root = context.filesDir
        File(root, "imported_books/book1.bin").apply { parentFile!!.mkdirs(); writeBytes(ByteArray(1200)) }
        File(root, "imported_text/article1.txt").apply { parentFile!!.mkdirs(); writeBytes(ByteArray(2300)) }
        File(root, "syncv2/obj1.bin").apply { parentFile!!.mkdirs(); writeBytes(ByteArray(3400)) }
        File(root, "cloud-cache/chunk1.bin").apply { parentFile!!.mkdirs(); writeBytes(ByteArray(600)) }
        File(root, "notes/assets/pic.bin").apply { parentFile!!.mkdirs(); writeBytes(ByteArray(500)) }

        val stats = AppStorageManager(context).calculate()
        assertEquals(1200L, stats.importedBooksBytes)
        assertEquals(2300L, stats.articleTextBytes)
        assertEquals(4000L, stats.syncCacheBytes)
        assertTrue(stats.otherBytes >= 500L)
        assertEquals(
            stats.totalBytes,
            stats.originalBackgroundBytes + stats.watchBackgroundBytes + stats.fontBytes +
                stats.cacheBytes + stats.databaseBytes + stats.importedBooksBytes +
                stats.articleTextBytes + stats.syncCacheBytes + stats.otherBytes
        )
    }

    @Test fun cleanupReminderRequiresBothTotalAndCleanableThresholds() {
        val mb = 1024L * 1024L
        val largeDbSmallCache = AppStorageStats(
            totalBytes = 940L * mb,
            originalBackgroundBytes = 0L,
            watchBackgroundBytes = 0L,
            fontBytes = 55L * mb,
            cacheBytes = 66L * mb,
            databaseBytes = 466L * mb,
            otherBytes = 353L * mb
        )
        assertFalse(largeDbSmallCache.shouldRemindCleanup)

        val largeDbLargeCache = largeDbSmallCache.copy(cacheBytes = 120L * mb, totalBytes = 994L * mb)
        assertTrue(largeDbLargeCache.shouldRemindCleanup)

        val smallTotalLargeCache = largeDbSmallCache.copy(totalBytes = 850L * mb, cacheBytes = 200L * mb)
        assertFalse(smallTotalLargeCache.shouldRemindCleanup)
    }
}

package com.lightningstudio.watchrss.phone.data.storage

import android.content.Context
import android.os.SystemClock
import com.lightningstudio.watchrss.phone.data.reader.ReaderResourceStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

data class AppStorageStats(
    val totalBytes: Long,
    val originalBackgroundBytes: Long,
    val watchBackgroundBytes: Long,
    val fontBytes: Long,
    val cacheBytes: Long,
    val databaseBytes: Long,
    val otherBytes: Long,
    val importedBooksBytes: Long = 0L,
    val articleTextBytes: Long = 0L,
    val syncCacheBytes: Long = 0L
) {
    val cleanableBytes: Long
        get() = cacheBytes + watchBackgroundBytes

    val shouldRemindCleanup: Boolean
        get() = totalBytes >= AppStorageManager.CLEANUP_REMINDER_BYTES &&
            cleanableBytes >= AppStorageManager.CLEANUP_REMINDER_MIN_CLEANABLE_BYTES
}

class AppStorageManager(
    context: Context,
    private val elapsedMillis: () -> Long = SystemClock::elapsedRealtime
) {
    private val appContext = context.applicationContext
    @Volatile private var recent: Pair<Long, AppStorageStats>? = null

    /** The summary stats for a dashboard view. A recent result is used again; the directory tree is not read. */
    suspend fun summaryStats(minIntervalMillis: Long = TOTAL_REFRESH_INTERVAL_MILLIS): AppStorageStats {
        recent?.let { (at, stats) -> if (elapsedMillis() - at in 0 until minIntervalMillis) return stats }
        return calculate()
    }

    /** The total for a summary view. A recent result is used again; the directory tree is not read. */
    suspend fun totalBytes(minIntervalMillis: Long = TOTAL_REFRESH_INTERVAL_MILLIS): Long =
        summaryStats(minIntervalMillis).totalBytes

    suspend fun calculate(): AppStorageStats = withContext(Dispatchers.IO) {
        val readerRoot = File(appContext.filesDir, ReaderResourceStore.ROOT_DIRECTORY)
        val originalBackgroundBytes = File(
            readerRoot,
            ReaderResourceStore.BACKGROUND_DIRECTORY
        ).sizeRecursively()
        val watchBackgroundBytes = File(
            readerRoot,
            ReaderResourceStore.VARIANT_DIRECTORY
        ).sizeRecursively()
        val fontBytes = File(readerRoot, ReaderResourceStore.FONT_DIRECTORY).sizeRecursively()
        val importedBooksBytes = File(appContext.filesDir, "imported_books").sizeRecursively()
        val articleTextBytes = File(appContext.filesDir, "imported_text").sizeRecursively()
        val syncCacheBytes = appContext.filesDir.listFiles().orEmpty()
            .filter {
                it.name == "syncv2" ||
                    it.name == "library-binary-v2" ||
                    it.name == "cloud-safety" ||
                    it.name == "cloud-cache" ||
                    it.name.startsWith("cloud-cache-")
            }
            .sumOf { it.sizeRecursively() }
        val cacheBytes = appContext.cacheDir.sizeRecursively() +
            appContext.externalCacheDirs.filterNotNull().sumOf { it.sizeRecursively() }
        val databaseBytes = File(appContext.applicationInfo.dataDir, "databases").sizeRecursively()
        val filesBytes = appContext.filesDir.sizeRecursively()
        val sharedPreferencesBytes = File(
            appContext.applicationInfo.dataDir,
            "shared_prefs"
        ).sizeRecursively()
        val knownFiles = originalBackgroundBytes + watchBackgroundBytes + fontBytes +
            importedBooksBytes + articleTextBytes + syncCacheBytes
        val otherBytes = (filesBytes - knownFiles).coerceAtLeast(0L) + sharedPreferencesBytes
        AppStorageStats(
            totalBytes = filesBytes + cacheBytes + databaseBytes + sharedPreferencesBytes,
            originalBackgroundBytes = originalBackgroundBytes,
            watchBackgroundBytes = watchBackgroundBytes,
            fontBytes = fontBytes,
            cacheBytes = cacheBytes,
            databaseBytes = databaseBytes,
            otherBytes = otherBytes,
            importedBooksBytes = importedBooksBytes,
            articleTextBytes = articleTextBytes,
            syncCacheBytes = syncCacheBytes
        ).also { recent = elapsedMillis() to it }
    }

    // Cache eviction, not a reader-content deletion: retain presets, originals and cloud copies.
    // Deliberately do not advance the publication witness just to remove regenerable local variants.
    // The Settings action promises that these copies will be generated again when required.
    suspend fun clearWatchBackgroundCopies(): Long = withContext(Dispatchers.IO) {
        val directory = File(
            File(appContext.filesDir, ReaderResourceStore.ROOT_DIRECTORY),
            ReaderResourceStore.VARIANT_DIRECTORY
        )
        val before = directory.sizeRecursively()
        directory.deleteChildren()
        recent = null
        (before - directory.sizeRecursively()).coerceAtLeast(0L)
    }

    suspend fun clearCache(): Long = clearCache { 0L }

    internal suspend fun clearCache(cleanRetiredCloudCache: suspend () -> Long): Long = withContext(Dispatchers.IO) {
        val temporaryBytes = cleanTransferTemporaryFiles()
        val retiredCloudBytes = cleanRetiredCloudCache()
        val before = appContext.cacheDir.sizeRecursively() +
            appContext.externalCacheDirs.filterNotNull().sumOf { it.sizeRecursively() }
        appContext.cacheDir.deleteChildren(except = TransferTemporaryFiles.CLOUD_STAGING)
        appContext.externalCacheDirs.filterNotNull().forEach { it.deleteChildren() }
        recent = null
        val after = appContext.cacheDir.sizeRecursively() +
            appContext.externalCacheDirs.filterNotNull().sumOf { it.sizeRecursively() }
        temporaryBytes + retiredCloudBytes + (before - after).coerceAtLeast(0L)
    }

    internal suspend fun cleanTransferTemporaryFiles(): Long = withContext(Dispatchers.IO) {
        TransferTemporaryFiles.clean(appContext).also { if (it > 0L) recent = null }
    }

    internal suspend fun compactDatabase(
        database: androidx.sqlite.db.SupportSQLiteDatabase,
        cleanRetiredCloudCache: suspend () -> Long = { 0L },
        prepareBeforeCompact: suspend () -> Unit = {}
    ): Long = withContext(Dispatchers.IO) {
        val retiredBytes = runCatching { cleanRetiredCloudCache() }.getOrDefault(0L)
        val dbDir = File(appContext.applicationInfo.dataDir, "databases")
        val textDir = File(appContext.filesDir, "imported_text")
        val before = dbDir.sizeRecursively() + textDir.sizeRecursively()
        prepareBeforeCompact()
        val mainDb = appContext.getDatabasePath("watchrss-phone.db")
        val requiredFreeBytes = mainDb.length() * 2L + COMPACT_HEADROOM_BYTES
        check(dbDir.usableSpace >= requiredFreeBytes) {
            "可用存储空间不足，暂无法整理数据库"
        }
        database.query("PRAGMA wal_checkpoint(TRUNCATE)").use { it.moveToFirst() }
        database.execSQL("VACUUM")
        database.query("PRAGMA wal_checkpoint(TRUNCATE)").use { it.moveToFirst() }
        recent = null
        val after = dbDir.sizeRecursively() + textDir.sizeRecursively()
        (before - after).coerceAtLeast(0L) + retiredBytes
    }

    private fun File.sizeRecursively(): Long = when {
        !exists() -> 0L
        isFile -> length()
        else -> listFiles().orEmpty().sumOf { it.sizeRecursively() }
    }

    private fun File.deleteChildren(except: String? = null) {
        listFiles().orEmpty().filterNot { it.name == except }.forEach { child ->
            if (child.isDirectory) child.deleteRecursively() else child.delete()
        }
    }

    companion object {
        const val CLEANUP_REMINDER_BYTES = 900L * 1024L * 1024L
        const val CLEANUP_REMINDER_MIN_CLEANABLE_BYTES = 100L * 1024L * 1024L
        const val COMPACT_HEADROOM_BYTES = 100L * 1024L * 1024L
        const val TOTAL_REFRESH_INTERVAL_MILLIS = 5L * 60L * 1000L
    }
}

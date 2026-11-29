package com.lightningstudio.watchrss.phone.data.storage

import android.content.Context
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

/** The app uses one process for sync and maintenance. Claim files before exposing them to a writer. */
internal object TransferTemporaryFiles {
    const val CLOUD_STAGING = "cloud-staging"
    const val GRACE_MILLIS = 24 * 60 * 60 * 1000L
    private const val SPOOL_PREFIX = "syncv2-spool-"
    private val archiveName = Regex("private-library(?:-[0-9]+)?\\.wrss")
    private val spoolName = Regex("syncv2-spool-[0-9]+")
    private val spoolChildName = Regex("[0-9]+")
    private val active = mutableSetOf<File>()

    @Synchronized
    fun createArchive(cacheDir: File): Lease {
        val staging = File(cacheDir, CLOUD_STAGING).apply { mkdirs() }
        return claim(File.createTempFile("private-library-", ".wrss", staging))
    }

    @Synchronized
    fun createSpool(parent: File): Lease =
        claim(Files.createTempDirectory(parent.toPath(), SPOOL_PREFIX).toFile())

    private fun claim(file: File): Lease {
        val path = file.canonicalFile
        check(active.add(path))
        return Lease(path)
    }

    class Lease internal constructor(val file: File) : AutoCloseable {
        override fun close() {
            synchronized(TransferTemporaryFiles) {
                if (active.remove(file)) file.delete()
            }
        }
    }

    fun clean(context: Context): Long =
        clean(context.cacheDir, context.getDatabasePath("watchrss-phone.db").parentFile!!)

    @Synchronized
    fun clean(cacheDir: File, databaseDir: File, now: Long = System.currentTimeMillis()): Long {
        val cutoff = now - GRACE_MILLIS
        var deleted = 0L
        val staging = File(cacheDir, CLOUD_STAGING)
        if (Files.isDirectory(staging.toPath(), NOFOLLOW_LINKS)) {
            for (file in staging.listFiles().orEmpty()) {
                if (archiveName.matches(file.name) && file.canReap(cutoff) && file.isRegularFile()) {
                    deleted += file.deleteAndCount()
                }
            }
        }
        for (spool in databaseDir.listFiles().orEmpty()) {
            if (!spoolName.matches(spool.name) || !spool.canReap(cutoff)) continue
            if (spool.isRegularFile()) {
                deleted += spool.deleteAndCount()
            } else if (Files.isDirectory(spool.toPath(), NOFOLLOW_LINKS)) {
                val children = spool.listFiles() ?: continue
                if (children.any { !spoolChildName.matches(it.name) || !it.isRegularFile() || !it.canReap(cutoff) }) continue
                deleted += children.sumOf { it.deleteAndCount() }
                spool.delete() // Fails safely if any children remain.
            }
        }
        return deleted
    }

    private fun File.isRegularFile() = Files.isRegularFile(toPath(), NOFOLLOW_LINKS)
    private fun File.canReap(cutoff: Long) =
        lastModified() in 1 until cutoff && canonicalFile !in active

    private fun File.deleteAndCount(): Long {
        val bytes = length()
        return if (delete()) bytes else 0L
    }
}

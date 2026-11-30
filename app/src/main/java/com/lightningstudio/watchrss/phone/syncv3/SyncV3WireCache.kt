package com.lightningstudio.watchrss.phone.syncv3

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Bounded, disposable cache for immutable ciphertext, shared by cloud upload and WRB3. */
internal class SyncV3WireCache(private val directory: File) {
    fun read(cid: String): ByteArray? = try {
        val file = File(directory, cid)
        if (cid.matches(CID) && file.length() in 80..524928) file.readBytes().takeIf { v3Cid(it) == cid } else null
    } catch (_: IOException) {
        null
    }

    fun retain(source: File) = synchronized(lock) {
        if (!source.name.matches(CID) || source.length() !in 80..524928) return@synchronized
        if (!directory.isDirectory && !directory.mkdirs()) return@synchronized
        val target = File(directory, source.name)
        try {
            if (!target.exists()) {
                val temp = File.createTempFile("wire-", ".part", directory)
                try {
                    source.copyTo(temp, overwrite = true)
                    Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
                } finally { temp.delete() }
            }
            target.setLastModified(System.currentTimeMillis())
            val entries = directory.listFiles()?.filter { it.name.matches(CID) }.orEmpty()
            var bytes = entries.sumOf { it.length() }
            for (file in entries.sortedBy(File::lastModified)) {
                if (bytes <= BUDGET) break
                val size = file.length()
                if (file.delete()) bytes -= size
            }
        } catch (_: IOException) {
            // A cache miss can always be served by authenticated cloud Range GET.
        }
    }

    companion object {
        private val CID = Regex("[0-9a-f]{64}")
        private const val BUDGET = 64L * 1024 * 1024
        private val lock = Any()
    }
}

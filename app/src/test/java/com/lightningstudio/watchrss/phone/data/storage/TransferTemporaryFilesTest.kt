package com.lightningstudio.watchrss.phone.data.storage

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TransferTemporaryFilesTest {
    @Test fun oldSpoolIsReclaimedWhileActiveRecentAndUnknownSpoolsSurvive() {
        val root = Files.createTempDirectory("transfer-cleanup-test").toFile()
        try {
            val db = File(root, "databases").apply { mkdir() }
            val old = File(db, "syncv2-spool-1").apply { mkdir() }
            val oldChild = File(old, "0").apply { writeText("old") }
            assertTrue(oldChild.setLastModified(1L))
            assertTrue(old.setLastModified(1L))
            val oldFile = File(db, "syncv2-spool-2").apply { writeText("legacy") }
            assertTrue(oldFile.setLastModified(1L))
            val recent = File(db, "syncv2-spool-3").apply { mkdir() }
            val recentChild = File(recent, "0").apply { writeText("recent") }
            assertTrue(recent.setLastModified(1L))
            val unrelated = File(db, "cloud-records-v1.db").apply { writeText("retain") }
            val unknown = File(db, "syncv2-spool-4").apply { mkdir() }
            val unknownChild = File(unknown, "other").apply { writeText("retain") }
            assertTrue(unknownChild.setLastModified(1L))
            assertTrue(unknown.setLastModified(1L))
            val symlink = File(db, "syncv2-spool-5")
            Files.createSymbolicLink(symlink.toPath(), unrelated.toPath())
            val now = System.currentTimeMillis()

            TransferTemporaryFiles.createSpool(db).use { lease ->
                val activeChild = File(lease.file, "0").apply { writeText("active") }
                assertTrue(activeChild.setLastModified(1L))
                assertTrue(lease.file.setLastModified(1L))
                assertEquals(9L, TransferTemporaryFiles.clean(root, db, now))
                assertFalse(old.exists())
                assertFalse(oldFile.exists())
                assertEquals("active", activeChild.readText())
                assertEquals("recent", recentChild.readText())
                assertEquals("retain", unknownChild.readText())
                assertEquals("retain", unrelated.readText())
                assertTrue(Files.isSymbolicLink(symlink.toPath()))
                assertTrue(activeChild.delete())
            }
        } finally {
            root.deleteRecursively()
        }
    }
}

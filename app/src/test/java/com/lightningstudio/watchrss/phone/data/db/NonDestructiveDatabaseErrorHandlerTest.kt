package com.lightningstudio.watchrss.phone.data.db

import android.database.sqlite.SQLiteDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.test.core.app.ApplicationProvider
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35], application = android.app.Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class NonDestructiveDatabaseErrorHandlerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun readOnlyHandlerPreservesDatabaseAndSidecarsUntouched() {
        val dbFile = File(tempFolder.root, "watchrss-phone.db")
        val walFile = File("${dbFile.path}-wal")
        val shmFile = File("${dbFile.path}-shm")

        SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { db ->
            db.execSQL("CREATE TABLE sample(id INTEGER PRIMARY KEY)")
            db.execSQL("INSERT INTO sample VALUES(1)")
        }
        walFile.writeText("wal-bytes")
        shmFile.writeText("shm-bytes")
        val originalDbBytes = dbFile.readBytes()

        val handler = NonDestructiveDatabaseErrorHandler.readOnly("watchrss-phone.db")
        SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READONLY, handler).use { db ->
            handler.onCorruption(db)
        }

        assertTrue(dbFile.exists())
        assertTrue(walFile.exists())
        assertTrue(shmFile.exists())
        assertArrayEquals(originalDbBytes, dbFile.readBytes())
        assertTrue(tempFolder.root.listFiles().orEmpty().none { it.name.contains(".corrupt.") })
    }

    @Test
    fun quarantineHandlerRenamesDatabaseAndSidecarsWithoutDeleting() {
        val dbFile = File(tempFolder.root, "cloud-records-v1.db")
        SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { db ->
            db.execSQL("CREATE TABLE sample(id INTEGER PRIMARY KEY)")
            db.execSQL("INSERT INTO sample VALUES(42)")
        }
        val originalDbBytes = dbFile.readBytes()

        val handler = NonDestructiveDatabaseErrorHandler.quarantine(
            label = "cloud-records-v1.db",
            clock = { 1700000000000L }
        )
        val db = SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READWRITE, handler)
        handler.onCorruption(db)

        val quarantinedDb = File(tempFolder.root, "cloud-records-v1.db.corrupt.1700000000000")
        assertFalse(dbFile.exists())
        assertTrue(quarantinedDb.exists())
        assertArrayEquals(originalDbBytes, quarantinedDb.readBytes())

        // Also verify sidecars (-wal, -shm, -journal) are quarantined via rename, never deleted.
        val sidecarDb = File(tempFolder.root, "with-sidecars.db")
        val walFile = File("${sidecarDb.path}-wal")
        val shmFile = File("${sidecarDb.path}-shm")
        val journalFile = File("${sidecarDb.path}-journal")
        sidecarDb.writeBytes(originalDbBytes)
        walFile.writeText("wal-content")
        shmFile.writeText("shm-content")
        journalFile.writeText("journal-content")

        val moved = NonDestructiveDatabaseErrorHandler.quarantineDatabaseFiles(
            path = sidecarDb.absolutePath,
            label = "with-sidecars.db",
            clock = { 1700000000123L }
        )
        assertNotNull(moved)
        assertFalse(sidecarDb.exists())
        assertFalse(walFile.exists())
        assertFalse(shmFile.exists())
        assertFalse(journalFile.exists())
        assertTrue(File(tempFolder.root, "with-sidecars.db.corrupt.1700000000123").exists())
        assertTrue(File(tempFolder.root, "with-sidecars.db.corrupt.1700000000123-wal").exists())
        assertTrue(File(tempFolder.root, "with-sidecars.db.corrupt.1700000000123-shm").exists())
        assertTrue(File(tempFolder.root, "with-sidecars.db.corrupt.1700000000123-journal").exists())
    }

    @Test
    fun roomOpenHelperFactoryQuarantinesInsteadOfDeletingOnCorruption() {
        val dbFile = File(tempFolder.root, "room-test.db")
        val walFile = File("${dbFile.path}-wal")
        val shmFile = File("${dbFile.path}-shm")

        var capturedCallback: SupportSQLiteOpenHelper.Callback? = null
        val factory = NonDestructiveSupportSQLiteOpenHelperFactory(
            delegate = SupportSQLiteOpenHelper.Factory { config ->
                capturedCallback = config.callback
                androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory().create(config)
            },
            label = "room-test.db",
            clock = { 1700000000999L }
        )

        val config = SupportSQLiteOpenHelper.Configuration.builder(
            ApplicationProvider.getApplicationContext()
        )
            .name(dbFile.absolutePath)
            .callback(object : SupportSQLiteOpenHelper.Callback(1) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    db.execSQL("CREATE TABLE items(id INTEGER PRIMARY KEY)")
                }

                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
            })
            .build()

        val helper = factory.create(config)
        val supportDb = helper.writableDatabase
        supportDb.execSQL("INSERT INTO items VALUES(7)")
        walFile.writeText("room-wal")
        shmFile.writeText("room-shm")

        val callback = capturedCallback
        assertNotNull(callback)
        callback!!.onCorruption(supportDb)

        val quarantinedDb = File(tempFolder.root, "room-test.db.corrupt.1700000000999")
        val quarantinedWal = File(tempFolder.root, "room-test.db.corrupt.1700000000999-wal")
        val quarantinedShm = File(tempFolder.root, "room-test.db.corrupt.1700000000999-shm")

        assertFalse(dbFile.exists())
        assertTrue(quarantinedDb.exists())
        assertTrue(quarantinedDb.length() > 0L)
        assertTrue(quarantinedWal.exists())
        assertTrue(quarantinedShm.exists())
    }
}

package com.lightningstudio.watchrss.phone.data.db

import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.util.Log
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import java.io.File

/**
 * Non-destructive corruption handler for SQLite databases.
 *
 * Unlike Android's [android.database.DefaultDatabaseErrorHandler] (which deletes the database
 * file on corruption — even on `OPEN_READONLY` opens), this handler either leaves files untouched
 * (for read-only diagnostic opens) or quarantines the `.db` file and its `-wal`/`-shm`/`-journal`
 * sidecars via rename so data is preserved for diagnostics and recovery.
 */
class NonDestructiveDatabaseErrorHandler private constructor(
    private val label: String,
    private val quarantineOnCorruption: Boolean,
    private val clock: () -> Long = System::currentTimeMillis
) : DatabaseErrorHandler {

    override fun onCorruption(dbObj: SQLiteDatabase) {
        val attachedPaths = runCatching {
            dbObj.attachedDbs?.mapNotNull { it.second }
        }.getOrNull()
        val primaryPath = runCatching { dbObj.path }.getOrNull()

        if (!quarantineOnCorruption) {
            runCatching {
                Log.w(TAG, "Read-only SQLite corruption detected for $label at $primaryPath; leaving files untouched")
            }
            return
        }

        runCatching {
            if (dbObj.isOpen) {
                dbObj.close()
            }
        }
        val paths = (attachedPaths?.takeIf { it.isNotEmpty() } ?: listOfNotNull(primaryPath)).distinct()
        for (path in paths) {
            quarantineDatabaseFiles(path, label, clock)
        }
    }

    companion object {
        private const val TAG = "NonDestructiveDbError"
        private val SIDECAR_SUFFIXES = listOf("-wal", "-shm", "-journal")

        fun readOnly(label: String): NonDestructiveDatabaseErrorHandler =
            NonDestructiveDatabaseErrorHandler(label = label, quarantineOnCorruption = false)

        fun quarantine(
            label: String,
            clock: () -> Long = System::currentTimeMillis
        ): NonDestructiveDatabaseErrorHandler =
            NonDestructiveDatabaseErrorHandler(
                label = label,
                quarantineOnCorruption = true,
                clock = clock
            )

        /**
         * Renames the database file and any existing WAL/SHM/journal sidecars to
         * `<filename>.corrupt.<timestamp>` in the same directory. Never deletes files.
         *
         * Returns the quarantined main database [File] if the main file existed and was moved,
         * or null if no main file was moved.
         */
        fun quarantineDatabaseFiles(
            path: String?,
            label: String,
            clock: () -> Long = System::currentTimeMillis
        ): File? {
            if (path.isNullOrBlank() || path.equals(":memory:", ignoreCase = true)) {
                runCatching {
                    Log.w(TAG, "SQLite corruption detected for $label (in-memory or blank path); skipping quarantine")
                }
                return null
            }
            val dbFile = File(path)
            val parent = dbFile.parentFile ?: return null
            val stamp = uniqueStamp(parent, dbFile.name, clock())
            var quarantinedMain: File? = null

            if (dbFile.exists()) {
                val target = File(parent, "${dbFile.name}.corrupt.$stamp")
                if (dbFile.renameTo(target)) {
                    quarantinedMain = target
                } else {
                    runCatching {
                        Log.e(TAG, "Failed to quarantine corrupt database $label: ${dbFile.absolutePath} -> ${target.absolutePath}")
                    }
                }
            }

            for (suffix in SIDECAR_SUFFIXES) {
                val sidecar = File("${dbFile.path}$suffix")
                if (sidecar.exists()) {
                    val target = File(parent, "${dbFile.name}.corrupt.$stamp$suffix")
                    if (!sidecar.renameTo(target)) {
                        runCatching {
                            Log.w(TAG, "Failed to quarantine sidecar for $label: ${sidecar.absolutePath} -> ${target.absolutePath}")
                        }
                    }
                }
            }

            runCatching {
                Log.w(
                    TAG,
                    "Quarantined corrupt SQLite database $label from ${dbFile.absolutePath} " +
                        "to ${quarantinedMain?.absolutePath ?: "<not-moved>"}"
                )
            }
            return quarantinedMain
        }

        private fun uniqueStamp(parent: File, baseName: String, initialStamp: Long): String {
            var candidate = initialStamp.toString()
            var counter = 0
            while (
                File(parent, "$baseName.corrupt.$candidate").exists() ||
                SIDECAR_SUFFIXES.any { File(parent, "$baseName.corrupt.$candidate$it").exists() }
            ) {
                counter += 1
                candidate = "${initialStamp}_$counter"
            }
            return candidate
        }
    }
}

/**
 * [SupportSQLiteOpenHelper.Factory] wrapper for Room that intercepts
 * [SupportSQLiteOpenHelper.Callback.onCorruption] and quarantines database files instead of
 * letting the default callback delete them.
 */
class NonDestructiveSupportSQLiteOpenHelperFactory(
    private val delegate: SupportSQLiteOpenHelper.Factory = FrameworkSQLiteOpenHelperFactory(),
    private val label: String = "watchrss-phone.db",
    private val clock: () -> Long = System::currentTimeMillis
) : SupportSQLiteOpenHelper.Factory {

    override fun create(
        configuration: SupportSQLiteOpenHelper.Configuration
    ): SupportSQLiteOpenHelper {
        val originalCallback = configuration.callback
        val wrappedCallback = object : SupportSQLiteOpenHelper.Callback(originalCallback.version) {
            override fun onConfigure(db: SupportSQLiteDatabase) {
                originalCallback.onConfigure(db)
            }

            override fun onCreate(db: SupportSQLiteDatabase) {
                originalCallback.onCreate(db)
            }

            override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {
                originalCallback.onUpgrade(db, oldVersion, newVersion)
            }

            override fun onDowngrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {
                originalCallback.onDowngrade(db, oldVersion, newVersion)
            }

            override fun onOpen(db: SupportSQLiteDatabase) {
                originalCallback.onOpen(db)
            }

            override fun onCorruption(db: SupportSQLiteDatabase) {
                val attachedPaths = try {
                    db.attachedDbs?.mapNotNull { it.second }
                } catch (_: SQLiteException) {
                    null
                }
                val primaryPath = runCatching { db.path }.getOrNull()
                runCatching { db.close() }
                val paths = (attachedPaths?.takeIf { it.isNotEmpty() } ?: listOfNotNull(primaryPath)).distinct()
                for (path in paths) {
                    NonDestructiveDatabaseErrorHandler.quarantineDatabaseFiles(path, label, clock)
                }
            }
        }
        val wrappedConfig = SupportSQLiteOpenHelper.Configuration.builder(configuration.context)
            .name(configuration.name)
            .callback(wrappedCallback)
            .noBackupDirectory(configuration.useNoBackupDirectory)
            .allowDataLossOnRecovery(configuration.allowDataLossOnRecovery)
            .build()
        return delegate.create(wrappedConfig)
    }
}

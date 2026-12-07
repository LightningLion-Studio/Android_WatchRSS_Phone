package com.lightningstudio.watchrss.phone.syncv3

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File

/** Repacking is serialized per dispatcher and uses an immutable disk spool for uploaded segments. */
internal class SyncV3Repack(
    private val http: SyncV3Http,
    private val blobs: SyncV3BlobCodec,
    private val scratch: File,
    private val uploadProgress: SyncV3UploadProgressTracker? = null,
    private val resolveCardKeys: (SyncV3Entity) -> Set<String> = { entity ->
        defaultSyncV3UploadCardKeys(SyncV3Intent(entity, entity.version))
    },
    private val onWifi: () -> Boolean
) {
    private val slots = Semaphore(4)

    suspend fun run(library: String, version: Long, current: SyncV3Entity, source: File,
                    foreground: Boolean = false, hlc: String = current.hlc,
                    remember: (File) -> Unit = {},
                    submit: suspend (SyncV3Intent) -> Unit): Boolean = slots.withPermit {
        if (!foreground && !onWifi()) return@withPermit false
        if (current.key.type != "book" || current.deleted || current.payload.isNull("legacyBody") ||
            !current.payload.isNull("bodyManifestCid")
        ) return@withPermit false
        withContext(Dispatchers.IO) {
            check(scratch.isDirectory || scratch.mkdirs() || scratch.isDirectory)
            val spool = java.nio.file.Files.createTempDirectory(scratch.toPath(), "repack-").toFile()
            val itemId = syncV3UploadItemId(current.key)
            val cardKeys = if (uploadProgress != null) resolveCardKeys(current) else emptySet()
            try {
                if (cardKeys.isNotEmpty()) {
                    uploadProgress?.beginItem(itemId, cardKeys, emptySet())
                }
                val payload = current.payload
                val packed = SyncV3Books.repack(source, spool, payload.getString("sourceHash"),
                    payload.getInt("chapterCount"), blobs, version) { cid, bytes -> File(spool, cid).writeBytes(bytes) }
                val cids = SyncV3BlobPacker.references(packed.body, packed.catalog,
                    cover = payload.opt("coverCid") as? String)
                if (cardKeys.isNotEmpty()) {
                    uploadProgress?.beginItem(itemId, cardKeys, cids.toSet())
                }
                val uploaded = http.uploadBlobs(
                    library = library,
                    cids = cids,
                    readBlob = { cid -> File(spool, cid).takeIf(File::isFile)?.readBytes() },
                    canContinue = { foreground || onWifi() },
                    onBlobCompleted = { cid -> uploadProgress?.onCidCompleted(cid) }
                )
                if (!uploaded || (!foreground && !onWifi())) return@withContext false
                val updated = payload.copyJson().put("bodyManifestCid", packed.body.cid)
                    .put("catalogCid", packed.catalog.cid).put("legacyBody", org.json.JSONObject.NULL)
                    .put("bodyFormat", "watchrss-book-jsonl.v1")
                submit(SyncV3Intent(current.copy(payload = updated, hlc = hlc), current.version, cids))
                spool.listFiles()?.forEach(remember)
                true
            } finally {
                uploadProgress?.clearItem(itemId)
                spool.deleteRecursively()
            }
        }
    }
}

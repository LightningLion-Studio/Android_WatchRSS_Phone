package com.lightningstudio.watchrss.phone.data.note

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.UUID
import kotlin.math.roundToInt

data class StoredNoteAsset(
    val entity: NoteAssetEntity,
    val additionalAssets: List<NoteAssetEntity>,
    val pixelWidth: Int,
    val pixelHeight: Int
)

/** Stores a sync-safe app-private image; normal imports are bounded to 680 pixels. */
class NoteAssetStore(private val context: Context) {
    fun discardImportedAsset(storageKey: String) {
        require(storageKey == File(storageKey).name) { "图片文件名无效" }
        val target=File(context.filesDir, "notes/assets/$storageKey")
        val expected=com.lightningstudio.watchrss.phone.data.local.ConditionalBodyFile.digest(target)
        if(expected!=null)com.lightningstudio.watchrss.phone.data.local.CloudExportFileWitness.changing(target){com.lightningstudio.watchrss.phone.data.local.ConditionalBodyFile.delete(target,expected)}
    }

    suspend fun importImageResult(noteId: String, uri: Uri, keepOriginal: Boolean): Result<StoredNoteAsset> =
        try {
            Result.success(importImage(noteId, uri, keepOriginal))
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            Result.failure(error)
        }

    suspend fun importImage(noteId: String, uri: Uri, keepOriginal: Boolean): StoredNoteAsset =
        withContext(Dispatchers.IO) {
            if (keepOriginal) {
                val original = copyOriginal(noteId, uri)
                val (pixelWidth, pixelHeight) = imagePixelDimensions(
                    File(context.filesDir, "notes/assets/${original.storageKey}")
                ) ?: (1 to 1)
                return@withContext StoredNoteAsset(
                    original,
                    emptyList(),
                    pixelWidth,
                    pixelHeight
                )
            }
            val assetId = UUID.randomUUID().toString()
            val directory = File(context.filesDir, "notes/assets").also { it.mkdirs() }
            val target = File(directory, "$assetId.jpg")
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri).use { input ->
                requireNotNull(input) { "无法读取图片" }
                BitmapFactory.decodeStream(input, null, bounds)
            }
            require(bounds.outWidth > 0 && bounds.outHeight > 0) { "图片格式不受支持" }
            val decodeOptions = BitmapFactory.Options().apply {
                inSampleSize = calculateInSampleSize(bounds.outWidth, bounds.outHeight, maxEdge = 680)
            }
            val bitmap = context.contentResolver.openInputStream(uri).use { input ->
                requireNotNull(input) { "无法读取图片" }
                requireNotNull(BitmapFactory.decodeStream(input, null, decodeOptions)) { "图片格式不受支持" }
            }
            val scaled = scaleTo680Pixels(bitmap)
            val finalWidth = scaled.width
            val finalHeight = scaled.height
            val staged = File.createTempFile(".image-", ".part", directory)
            try {
                FileOutputStream(staged).use { output ->
                    check(scaled.compress(Bitmap.CompressFormat.JPEG, 85, output)) { "图片压缩失败" }
                    output.fd.sync()
                }
                com.lightningstudio.watchrss.phone.data.local.CloudExportFileWitness.changing(target) {
                    com.lightningstudio.watchrss.phone.data.local.ConditionalBodyFile.install(
                        target,
                        staged,
                        expectedSha = null
                    )
                }
            } finally {
                staged.delete()
                if (scaled !== bitmap) scaled.recycle()
                bitmap.recycle()
            }
            val sourceName = uri.lastPathSegment?.substringAfterLast('/')?.take(120).orEmpty().ifBlank { "图片" }
            val entity = NoteAssetEntity(
                assetId = assetId,
                noteId = noteId,
                sha256 = target.inputStream().use(::sha256),
                displayName = sourceName,
                mimeType = "image/jpeg",
                byteCount = target.length(),
                storageKey = target.name,
                isOriginal = false,
                createdAt = System.currentTimeMillis()
            )
            StoredNoteAsset(
                entity,
                emptyList(),
                finalWidth,
                finalHeight
            )
        }

    private fun scaleTo680Pixels(source: Bitmap): Bitmap {
        val (width, height) = scaledImageDimensions(source.width, source.height)
        if (width == source.width && height == source.height) return source
        return Bitmap.createScaledBitmap(source, width, height, true)
    }

    private fun copyOriginal(noteId: String, uri: Uri): NoteAssetEntity {
        val assetId = UUID.randomUUID().toString()
        val directory = File(context.filesDir, "notes/assets").also { it.mkdirs() }
        val mimeType = context.contentResolver.getType(uri) ?: "application/octet-stream"
        val extension = when (mimeType.lowercase()) {
            "image/jpeg" -> "jpg"
            "image/png" -> "png"
            "image/webp" -> "webp"
            "image/gif" -> "gif"
            "image/heic", "image/heif" -> "heic"
            "image/avif" -> "avif"
            else -> "original"
        }
        val target = File(directory, "$assetId.$extension")
        val staged=File.createTempFile(".original-",".part",directory)
        try {
            context.contentResolver.openInputStream(uri).use {input->requireNotNull(input){"无法读取原图"};FileOutputStream(staged).use{out->input.copyTo(out);out.fd.sync()}}
            com.lightningstudio.watchrss.phone.data.local.CloudExportFileWitness.changing(target) {
                com.lightningstudio.watchrss.phone.data.local.ConditionalBodyFile.install(target,staged,expectedSha=null)
            }
        }finally{staged.delete()}
        val displayName = uri.lastPathSegment?.substringAfterLast('/')?.take(120).orEmpty().ifBlank { "图片" }
        return NoteAssetEntity(
            assetId = assetId, noteId = noteId, sha256 = target.inputStream().use(::sha256),
            displayName = displayName, mimeType = mimeType,
            byteCount = target.length(), storageKey = target.name, isOriginal = true, createdAt = System.currentTimeMillis()
        )
    }

    private fun sha256(input: java.io.InputStream): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}

private fun imagePixelDimensions(file: File): Pair<Int, Int>? {
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.absolutePath, options)
    return if (options.outWidth > 0 && options.outHeight > 0) {
        options.outWidth to options.outHeight
    } else {
        null
    }
}

internal fun calculateInSampleSize(width: Int, height: Int, maxEdge: Int = 680): Int {
    if (width <= 0 || height <= 0 || maxEdge <= 0) return 1
    var sampleSize = 1
    var longest = maxOf(width, height)
    while (longest / 2 >= maxEdge) {
        sampleSize *= 2
        longest /= 2
    }
    return sampleSize
}

internal fun scaledImageDimensions(width: Int, height: Int, maxEdge: Int = 680): Pair<Int, Int> {
    require(width > 0 && height > 0 && maxEdge > 0)
    val longest = maxOf(width, height)
    if (longest <= maxEdge) return width to height
    val ratio = maxEdge.toFloat() / longest
    return maxOf(1, (width * ratio).roundToInt()) to maxOf(1, (height * ratio).roundToInt())
}

package com.lightningstudio.watchrss.phone.data.note

import android.app.Application
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NoteAssetStoreTest {
    @Test
    fun `landscape image longest edge is reduced to 680 pixels`() {
        assertEquals(680 to 383, scaledImageDimensions(1920, 1080))
    }

    @Test
    fun `portrait image keeps its aspect ratio`() {
        assertEquals(383 to 680, scaledImageDimensions(1080, 1920))
    }

    @Test
    fun `small image is not enlarged`() {
        assertEquals(320 to 240, scaledImageDimensions(320, 240))
    }

    @Test
    fun `calculateInSampleSize downsamples high resolution photos`() {
        assertEquals(4, calculateInSampleSize(4000, 3000, maxEdge = 680))
        assertEquals(2, calculateInSampleSize(1920, 1080, maxEdge = 680))
        assertEquals(1, calculateInSampleSize(680, 480, maxEdge = 680))
    }

    @Test
    fun `importImageResult returns failure cleanly for corrupt image input`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val corruptFile = File(context.cacheDir, "corrupt-note-image.jpg").apply {
            writeBytes("not-a-valid-jpeg".toByteArray())
        }
        try {
            val result = NoteAssetStore(context).importImageResult(
                noteId = "note-1",
                uri = Uri.fromFile(corruptFile),
                keepOriginal = false
            )
            assertTrue(result.isFailure)
            assertTrue(result.exceptionOrNull() is IllegalArgumentException)
        } finally {
            corruptFile.delete()
        }
    }

    @Test
    fun `importImageResult returns failure cleanly for unreadable missing uri`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val missingFile = File(context.cacheDir, "does-not-exist-note-image.jpg")
        missingFile.delete()
        val result = NoteAssetStore(context).importImageResult(
            noteId = "note-1",
            uri = Uri.fromFile(missingFile),
            keepOriginal = false
        )
        assertTrue(result.isFailure)
    }
}

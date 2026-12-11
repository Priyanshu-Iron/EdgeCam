package com.edgecam.processing

import android.content.ContentResolver
import android.content.ContentValues
import android.net.Uri
import android.provider.MediaStore
import java.io.File
import java.io.IOException
import java.io.OutputStream

interface MediaSaver {
    /** Returns the content URI. Throws on failure. */
    fun saveJpeg(displayName: String, bytes: ByteArray): String
    fun saveDng(displayName: String, file: File): String
}

/** Spec 6.7 steps 5 and 6: MediaStore Pictures/EdgeCam/, IS_PENDING until the bytes are written. */
class MediaStoreSaver(private val resolver: ContentResolver) : MediaSaver {
    override fun saveJpeg(displayName: String, bytes: ByteArray): String =
        save(displayName, "image/jpeg") { it.write(bytes) }

    override fun saveDng(displayName: String, file: File): String =
        save(displayName, "image/x-adobe-dng") { out -> file.inputStream().use { it.copyTo(out) } }

    private fun save(displayName: String, mimeType: String, write: (OutputStream) -> Unit): String {
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Images.Media.MIME_TYPE, mimeType)
            put(MediaStore.Images.Media.RELATIVE_PATH, RELATIVE_PATH)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri: Uri = resolver.insert(collection, values) ?: throw IOException("MediaStore insert failed for $displayName")
        try {
            val out = resolver.openOutputStream(uri) ?: throw IOException("MediaStore gave no output stream for $displayName")
            out.use(write)
            val updated = resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
            // Otherwise the file stays pending (invisible) while the job would read DONE with its URI.
            if (updated != 1) throw IOException("MediaStore did not publish $displayName (updated $updated rows)")
        } catch (e: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
        return uri.toString()
    }

    private companion object {
        const val RELATIVE_PATH = "Pictures/EdgeCam"
    }
}

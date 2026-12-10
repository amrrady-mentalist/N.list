package com.notesapp.offline.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Drawings used to live inside `notes.json` as base64 PNG strings. That made
 * every keystroke in any note re-serialise every drawing in the app (megabytes
 * of base64 per keystroke), and it made the whole note list carry every
 * drawing's bytes in memory.
 *
 * They now live as plain files under `filesDir/drawings/<noteId>.png` and the
 * note only stores the file name. [NotesRepository] migrates any legacy
 * `drawingPngBase64` it finds on load, once.
 */
class DrawingStore(context: Context) {

    val dir: File = File(context.filesDir, DRAWINGS_DIR).apply { mkdirs() }

    fun fileName(noteId: String): String = "$noteId.png"

    fun file(name: String): File = File(dir, name)

    fun write(noteId: String, pngBytes: ByteArray): Boolean =
        SafeFile.writeAtomically(file(fileName(noteId)), pngBytes)

    fun readBytes(name: String?): ByteArray? {
        if (name.isNullOrBlank()) return null
        val f = file(name)
        if (!f.exists()) return null
        return runCatching { f.readBytes() }.getOrNull()
    }

    fun exists(name: String?): Boolean = !name.isNullOrBlank() && file(name).exists()

    fun delete(name: String?) {
        if (name.isNullOrBlank()) return
        runCatching { file(name).delete() }
        DrawingImages.forget(name)
    }

    companion object {
        const val DRAWINGS_DIR = "drawings"

        /** Directory for a context, without constructing a whole store. */
        fun dirOf(context: Context): File = File(context.filesDir, DRAWINGS_DIR)
    }
}

/**
 * Decodes drawing PNGs off the main thread and keeps the most recent ones in
 * a small memory cache, so scrolling the note list does not re-decode (or
 * re-allocate) the same bitmap on every recomposition or scroll bounce.
 */
object DrawingImages {

    private val cache = object : LruCache<String, Bitmap>(24) {
        override fun sizeOf(key: String, value: Bitmap): Int = 1
    }

    private fun key(name: String, reqWidth: Int): String {
        val stamp = runCatching { File(name).lastModified() }.getOrDefault(0L)
        return "$name@$stamp@$reqWidth"
    }

    fun forget(name: String) {
        cache.snapshot().keys.filter { it.startsWith("$name@") }.forEach { cache.remove(it) }
    }

    /** Decodes [file] downsampled to roughly [reqWidth] px wide. Call from a
     *  coroutine on a background dispatcher — this does real decode work. */
    suspend fun load(file: File, reqWidth: Int): Bitmap? = withContext(Dispatchers.IO) {
        if (!file.exists()) return@withContext null
        val cacheKey = key(file.absolutePath, reqWidth)
        cache.get(cacheKey)?.let { return@withContext it }

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching { BitmapFactory.decodeFile(file.absolutePath, bounds) }
        var sample = 1
        if (reqWidth > 0 && bounds.outWidth > reqWidth) {
            while (bounds.outWidth / (sample * 2) >= reqWidth) sample *= 2
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val bitmap = runCatching { BitmapFactory.decodeFile(file.absolutePath, opts) }.getOrNull()
        if (bitmap != null) cache.put(cacheKey, bitmap)
        bitmap
    }

    /** Same decode, for callers that already hold base64 (legacy notes and the
     *  small out-sketch thumbnails stored in magic_store.json). */
    fun decodeBase64(base64: String?): Bitmap? {
        if (base64.isNullOrBlank()) return null
        return runCatching {
            val bytes = Base64.decode(base64, Base64.NO_WRAP)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        }.getOrNull()
    }
}

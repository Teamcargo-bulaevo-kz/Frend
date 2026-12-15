package com.example.assistant

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import java.io.File

/** Сохранение картинок в Галерею (Pictures/Assistant) на любой версии Android. */
object GalleryFiles {
    const val FOLDER = "Pictures/Assistant"

    /** Сохраняет и возвращает адрес картинки; null — не получилось (причина в [lastError]). */
    fun save(context: Context, bmp: Bitmap, name: String, jpeg: Boolean = false): Uri? {
        val format = if (jpeg) Bitmap.CompressFormat.JPEG else Bitmap.CompressFormat.PNG
        val mime = if (jpeg) "image/jpeg" else "image/png"
        val file = name + if (jpeg) ".jpg" else ".png"
        return try {
            if (Build.VERSION.SDK_INT >= 29) {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, file); put(MediaStore.Images.Media.MIME_TYPE, mime)
                    put(MediaStore.Images.Media.RELATIVE_PATH, FOLDER)
                }
                val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: error("нет доступа к Галерее")
                context.contentResolver.openOutputStream(uri)?.use { bmp.compress(format, 92, it) }
                uri
            } else {
                @Suppress("DEPRECATION")
                val dir = File(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_PICTURES), "Assistant").apply { mkdirs() }
                val f = File(dir, file); f.outputStream().use { bmp.compress(format, 92, it) }
                @Suppress("DEPRECATION")
                Uri.parse(MediaStore.Images.Media.insertImage(context.contentResolver, f.absolutePath, file, null) ?: Uri.fromFile(f).toString())
            }
        } catch (e: Exception) { lastError = FriendlyError.local(e, "сохранить в Галерею"); null }
    }

    @Volatile var lastError = ""
}

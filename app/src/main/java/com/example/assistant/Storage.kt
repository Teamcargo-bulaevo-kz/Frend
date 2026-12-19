package com.example.assistant

import android.content.Context
import android.os.StatFs
import java.io.File

/**
 * «Сколько занимает Frend»: приложение, кэш, обложки, книги, чаты, выученное, резервные копии, базы.
 * Очищается только то, что восстановится само: кэш и временные файлы (и по отдельной кнопке — обложки музыки).
 * Выученное, книги, заметки, чаты и копии не трогаются никогда.
 * Чистая часть (размеры словами, итог) проверяется тестами.
 */
object Storage {

    data class Item(val id: String, val icon: String, val title: String, val bytes: Long, val clearable: Boolean, val note: String)
    data class Report(val items: List<Item>, val freeBytes: Long, val totalBytes: Long) {
        val frend: Long get() = items.sumOf { it.bytes }
        val clearable: Long get() = items.filter { it.clearable }.sumOf { it.bytes }
    }

    // ---------------------------------------------------------------- чистая логика

    fun size(bytes: Long): String = when {
        bytes < 1024 -> "$bytes Б"
        bytes < 1024L * 1024 -> "${bytes / 1024} КБ"
        bytes < 1024L * 1024 * 1024 -> "%.1f МБ".format(bytes / 1024.0 / 1024.0).replace('.', ',')
        else -> "%.2f ГБ".format(bytes / 1024.0 / 1024.0 / 1024.0).replace('.', ',')
    }

    fun lowSpace(r: Report) = r.freeBytes in 0 until 1024L * 1024 * 1024

    fun summary(r: Report): String {
        val top = r.items.filter { it.bytes > 0 }.sortedByDescending { it.bytes }.take(4).joinToString(", ") { "${it.title.lowercase()} ${size(it.bytes)}" }
        return "Frend занимает ${size(r.frend)}" + (if (top.isNotBlank()) " ($top)" else "") + ". Свободно на телефоне: ${size(r.freeBytes)}" +
            (if (lowSpace(r)) " — мало" else "") + "." +
            (if (r.clearable >= 1024L * 1024) " Можно освободить ${size(r.clearable)} кэша: «очисти кэш френда»." else "")
    }

    // ---------------------------------------------------------------- телефон

    fun dirSize(f: File?): Long {
        if (f == null || !f.exists()) return 0L
        if (f.isFile) return f.length()
        return try { f.walkTopDown().filter { it.isFile }.sumOf { it.length() } } catch (_: Exception) { 0L }
    }

    private fun shareDir(c: Context) = File(c.getExternalFilesDir(null) ?: c.filesDir, "share")
    private fun coversDir(c: Context) = File(c.filesDir, "covers")

    fun scan(c: Context): Report {
        val app = c.applicationContext
        val apk = try { File(app.applicationInfo.sourceDir).length() } catch (_: Exception) { 0L }
        val cache = dirSize(app.cacheDir) + dirSize(app.externalCacheDir) + dirSize(shareDir(app))
        val covers = dirSize(coversDir(app))
        val books = dirSize(File(app.filesDir, "books"))
        val chats = dirSize(File(app.filesDir, "chats"))
        val learned = listOf(OfflineBrain.dataDir(app), OfflineBrain.skillsDir(app), try { AppCatalog.dir(app) } catch (_: Exception) { null })
            .distinctBy { it?.absolutePath }.sumOf { dirSize(it) }
        val backups = dirSize(try { Backup.outDir(app) } catch (_: Exception) { null })
        val db = dirSize(app.getDatabasePath("x").parentFile)
        val other = (dirSize(app.filesDir) - covers - books - chats - learnedInFiles(app)).coerceAtLeast(0L) +
            (dirSize(app.getExternalFilesDir(null)) - dirSize(shareDir(app)) - backupsInExternal(app)).coerceAtLeast(0L)
        val (free, total) = try { StatFs(app.filesDir.absolutePath).let { it.availableBytes to it.totalBytes } } catch (_: Exception) { -1L to -1L }
        return Report(listOf(
            Item("apk", "📦", "Приложение", apk, false, "Сам Frend"),
            Item("cache", "🧹", "Кэш и временные файлы", cache, true, "Восстановится сам. Очищается кнопкой"),
            Item("covers", "🖼", "Обложки музыки", covers, true, "Загрузятся заново, когда понадобятся"),
            Item("books", "📖", "Книги", books, false, "Твои книги в читалке. Не трогаю"),
            Item("chats", "💬", "Чаты", chats, false, "История разговоров. Не трогаю"),
            Item("learned", "🧠", "Выученное и навыки", learned, false, "Опыт, ассоциации, навыки, сценарии. Не трогаю"),
            Item("backups", "🗄", "Резервные копии", backups, false, "Не удаляю сам: старые копии можно убрать вручную"),
            Item("db", "🗂", "Базы (заметки, музыка)", db, false, "Заметки и разметка музыки. Не трогаю"),
            Item("other", "📁", "Прочее", other, false, "Настройки, журналы, служебное")
        ), free, total)
    }

    /** Выученное лежит в памяти приложения, если нет доступа к общей папке. */
    private fun learnedInFiles(app: Context): Long = listOf(OfflineBrain.dataDir(app), OfflineBrain.skillsDir(app))
        .filter { it.absolutePath.startsWith(app.filesDir.absolutePath) }.sumOf { dirSize(it) }

    private fun backupsInExternal(app: Context): Long = try {
        val b = Backup.outDir(app)
        val ext = app.getExternalFilesDir(null)
        if (ext != null && b.absolutePath.startsWith(ext.absolutePath)) dirSize(b) else 0L
    } catch (_: Exception) { 0L }

    private fun wipeContents(dir: File?): Long {
        if (dir == null || !dir.exists()) return 0L
        var freed = 0L
        dir.listFiles()?.forEach { f ->
            val s = dirSize(f)
            if (if (f.isDirectory) f.deleteRecursively() else f.delete()) freed += s
        }
        return freed
    }

    /** Очистить кэш и временные файлы. Возвращает, сколько освобождено. */
    fun clean(c: Context): Long {
        val app = c.applicationContext
        return wipeContents(app.cacheDir) + wipeContents(app.externalCacheDir) + wipeContents(shareDir(app))
    }

    /** Обложки музыки (скачаются или извлекутся заново). */
    fun cleanCovers(c: Context): Long = wipeContents(coversDir(c.applicationContext))
}

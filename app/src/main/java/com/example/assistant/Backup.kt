package com.example.assistant

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Резервная копия всего выученного одним файлом: база (опыт, ассоциации, уроки, цели, ситуации, понималка),
 * навыки, сценарии, знания о приложениях, настройки (без ключей и паролей) и заметки.
 * Восстановление ничего не теряет: файлы, которые заменяются, сначала откладываются в «Резерв/до восстановления …»,
 * заметки только добавляются (одинаковые не дублируются).
 */
object Backup {

    val folders = listOf("База", "Навыки", "Сценарии", "Приложения")
    private val prefFiles = listOf("assistant_prefs", "assistant_profile")
    private const val MAX_FILE = 30L * 1024 * 1024

    // ---------------------------------------------------------------- чистая логика

    /** Ключи, которые не выносим из телефона: токены, ключи, пароли, служебные отметки времени. */
    fun skipPref(key: String): Boolean {
        val k = key.lowercase()
        return listOf("token", "key", "secret", "password", "cookie").any { k.contains(it) } ||
            k in setOf("watch_last", "weekly_at", "night_last")
    }

    /** Безопасный путь внутри архива: только наши папки, без «..» и абсолютных путей (защита от zip-slip). */
    fun safeEntry(name: String): Pair<String, String>? {
        val n = name.replace('\\', '/').trimStart('/')
        if (n.isBlank() || n.split('/').any { it == ".." }) return null
        val top = n.substringBefore('/')
        val rest = n.substringAfter('/', "")
        if (top !in folders || rest.isBlank() || rest.endsWith("/")) return null
        return top to rest
    }

    fun prefsToJson(all: Map<String, *>): JSONObject {
        val o = JSONObject()
        for ((k, v) in all) {
            if (skipPref(k) || v == null) continue
            val t = when (v) { is Boolean -> "b"; is Int -> "i"; is Long -> "l"; is Float -> "f"; is String -> "s"; is Set<*> -> "set"; else -> continue }
            o.put(k, JSONObject().put("t", t).put("v", if (v is Set<*>) JSONArray(v.map { it.toString() }) else v))
        }
        return o
    }

    // ---------------------------------------------------------------- телефон

    fun folder(c: Context, name: String): File = when (name) {
        "База" -> OfflineBrain.dataDir(c)
        "Навыки" -> OfflineBrain.skillsDir(c)
        "Приложения" -> AppCatalog.dir(c)
        else -> File(if (SharedFolder.hasAccess()) SharedFolder.root() else c.applicationContext.filesDir, name).apply { mkdirs() }
    }

    fun outDir(c: Context): File {
        val base = if (SharedFolder.hasAccess()) SharedFolder.root() else (c.getExternalFilesDir(null) ?: c.filesDir)
        return File(base, "Резерв").apply { mkdirs() }
    }

    /** Сохранить всё в zip. Возвращает файл и сколько чего сохранено. */
    suspend fun export(c: Context, prefix: String = "frend-"): Pair<File, String> {
        val app = c.applicationContext
        val out = File(outDir(app), prefix + SimpleDateFormat("yyyy-MM-dd-HHmm", Locale.US).format(Date()) + ".zip")
        var files = 0
        val notes = try { NoteDatabase.getInstance(app).noteDao().getAll() } catch (_: Exception) { emptyList() }
        ZipOutputStream(out.outputStream().buffered()).use { zip ->
            for (name in folders) {
                val dir = folder(app, name)
                dir.walkTopDown().filter { it.isFile && it.length() <= MAX_FILE }.forEach { f ->
                    zip.putNextEntry(ZipEntry("$name/" + f.relativeTo(dir).path.replace('\\', '/')))
                    f.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry(); files++
                }
            }
            for (p in prefFiles) {
                zip.putNextEntry(ZipEntry("prefs/$p.json"))
                zip.write(prefsToJson(app.getSharedPreferences(p, Context.MODE_PRIVATE).all).toString(1).toByteArray())
                zip.closeEntry()
            }
            zip.putNextEntry(ZipEntry("notes.json"))
            zip.write(JSONArray().apply { notes.forEach { put(JSONObject().put("text", it.text).put("at", it.createdAt)) } }.toString(1).toByteArray())
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("о копии.txt"))
            zip.write("Резервная копия ассистента Frend ${BuildConfig.VERSION_NAME}. Восстановить: Настройки → Самообучение → «Восстановить из копии».".toByteArray())
            zip.closeEntry()
        }
        return out to "файлов: $files, заметок: ${notes.size}, настройки (без ключей и паролей)"
    }

    /** Восстановить из выбранного файла. Заменяемые файлы откладываются, заметки добавляются без дублей. */
    suspend fun restore(c: Context, uri: Uri): String {
        val app = c.applicationContext
        val stamp = SimpleDateFormat("yyyy-MM-dd-HHmm", Locale.US).format(Date())
        val keep = File(outDir(app), "до восстановления $stamp")
        var restored = 0; var kept = 0; var notesAdded = 0; var prefs = 0
        val input = app.contentResolver.openInputStream(uri) ?: return "Не получилось открыть файл."
        ZipInputStream(input.buffered()).use { zip ->
            while (true) {
                val e = zip.nextEntry ?: break
                if (e.isDirectory) continue
                val name = e.name.replace('\\', '/')
                when {
                    name.startsWith("prefs/") && name.endsWith(".json") -> {
                        val file = name.removePrefix("prefs/").removeSuffix(".json")
                        if (file !in prefFiles) continue
                        val o = JSONObject(zip.readBytes().toString(Charsets.UTF_8))
                        val ed = app.getSharedPreferences(file, Context.MODE_PRIVATE).edit()
                        for (k in o.keys()) {
                            if (skipPref(k)) continue
                            val item = o.optJSONObject(k) ?: continue
                            when (item.optString("t")) {
                                "b" -> ed.putBoolean(k, item.optBoolean("v")); "i" -> ed.putInt(k, item.optInt("v"))
                                "l" -> ed.putLong(k, item.optLong("v")); "f" -> ed.putFloat(k, item.optDouble("v").toFloat())
                                "s" -> ed.putString(k, item.optString("v"))
                                "set" -> ed.putStringSet(k, item.optJSONArray("v")?.let { a -> (0 until a.length()).map { a.optString(it) }.toSet() } ?: emptySet())
                                else -> continue
                            }
                            prefs++
                        }
                        ed.apply()
                    }
                    name == "notes.json" -> {
                        val a = JSONArray(zip.readBytes().toString(Charsets.UTF_8))
                        val dao = NoteDatabase.getInstance(app).noteDao()
                        val have = dao.getAll().map { it.text.trim() }.toMutableSet()
                        for (i in 0 until a.length()) {
                            val o = a.getJSONObject(i); val t = o.optString("text").trim()
                            if (t.isBlank() || t in have) continue
                            dao.insert(NoteEntity(text = t, createdAt = o.optLong("at", System.currentTimeMillis()))); have += t; notesAdded++
                        }
                    }
                    else -> {
                        val (top, rest) = safeEntry(name) ?: continue
                        val dir = folder(app, top)
                        val target = File(dir, rest)
                        if (!target.canonicalPath.startsWith(dir.canonicalPath + File.separator)) continue
                        val bytes = zip.readBytes()
                        if (target.exists()) {
                            if (target.readBytes().contentEquals(bytes)) continue
                            File(keep, "$top/$rest").apply { parentFile?.mkdirs() }.let { target.copyTo(it, overwrite = true) }; kept++
                        }
                        target.parentFile?.mkdirs()
                        target.writeBytes(bytes); restored++
                    }
                }
            }
        }
        Experience.reload(); Observations.reload()
        return "Восстановил: файлов $restored, настроек $prefs, новых заметок $notesAdded." +
            if (kept > 0) " Заменённые файлы ($kept) отложил в «${keep.name}» — ничего не потерялось." else ""
    }
}

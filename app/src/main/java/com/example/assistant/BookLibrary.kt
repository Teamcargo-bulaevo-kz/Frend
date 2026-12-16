package com.example.assistant

import android.content.Context
import android.net.Uri
import android.os.Environment
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.util.zip.ZipInputStream

/**
 * Библиотека книг: разобранные книги лежат в памяти приложения (files/books/<id>.json), исходные файлы не трогаются.
 * Хранит место чтения каждой книги. Ищет книги в Загрузках, Документах, папках Books/Книги и Assistant/Книги.
 */
object BookLibrary {

    data class Entry(val id: String, val title: String, val author: String, val format: String, val chapters: Int, val chars: Int,
                     val chapter: Int, val paragraph: Int, val openedAt: Long, val addedAt: Long, val source: String) {
        val label: String get() = if (author.isBlank()) title else "$title · $author"
    }

    private const val MAX_BYTES = 60L * 1024 * 1024
    private fun dir(c: Context) = File(c.filesDir, "books").apply { mkdirs() }
    private fun indexFile(c: Context) = File(dir(c), "index.json")

    @Volatile private var cacheId = ""
    @Volatile private var cache: Books.Book? = null

    @Synchronized fun list(c: Context): List<Entry> = try {
        val a = JSONArray(indexFile(c).takeIf { it.exists() }?.readText() ?: "[]")
        (0 until a.length()).map { i ->
            val o = a.getJSONObject(i)
            Entry(o.getString("id"), o.optString("title"), o.optString("author"), o.optString("format"), o.optInt("chapters"), o.optInt("chars"),
                o.optInt("ch"), o.optInt("p"), o.optLong("opened"), o.optLong("added"), o.optString("src"))
        }.sortedByDescending { maxOf(it.openedAt, it.addedAt) }
    } catch (_: Exception) { emptyList() }

    @Synchronized private fun save(c: Context, list: List<Entry>) {
        indexFile(c).writeText(JSONArray().apply {
            list.forEach { e -> put(JSONObject().put("id", e.id).put("title", e.title).put("author", e.author).put("format", e.format).put("chapters", e.chapters)
                .put("chars", e.chars).put("ch", e.chapter).put("p", e.paragraph).put("opened", e.openedAt).put("added", e.addedAt).put("src", e.source)) }
        }.toString())
    }

    private fun idOf(name: String, size: Long) = "b" + Integer.toHexString((name.lowercase() + size).hashCode())

    fun entry(c: Context, id: String) = list(c).firstOrNull { it.id == id }

    /** Последняя открытая книга. */
    fun last(c: Context): Entry? = list(c).filter { it.openedAt > 0 }.maxByOrNull { it.openedAt } ?: list(c).firstOrNull()

    fun load(c: Context, id: String): Books.Book? {
        if (cacheId == id) cache?.let { return it }
        val b = File(dir(c), "$id.json").takeIf { it.exists() }?.readText()?.let { Books.fromJson(it) } ?: return null
        cache = b; cacheId = id
        return b
    }

    fun setPos(c: Context, id: String, pos: Books.Pos) {
        val list = list(c)
        save(c, list.map { if (it.id == id) it.copy(chapter = pos.chapter, paragraph = pos.paragraph, openedAt = System.currentTimeMillis()) else it })
    }

    fun pos(e: Entry) = Books.Pos(e.chapter, e.paragraph)

    fun remove(c: Context, id: String) {
        File(dir(c), "$id.json").delete()
        save(c, list(c).filterNot { it.id == id })
        if (cacheId == id) { cache = null; cacheId = "" }
    }

    // ---------------------------------------------------------------- добавление

    /** Разобрать книгу по содержимому: epub и fb2.zip (zip), fb2 (xml), иначе текст. */
    fun parse(bytes: ByteArray, name: String): Pair<Books.Book, String> {
        val lower = name.lowercase()
        if (bytes.size > 4 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte()) {
            val entries = HashMap<String, ByteArray>()
            ZipInputStream(ByteArrayInputStream(bytes)).use { z ->
                var total = 0L
                while (true) {
                    val e = z.nextEntry ?: break
                    if (e.isDirectory) continue
                    val n = e.name
                    // Картинки не нужны: только текст и описания
                    if (Regex("\\.(jpe?g|png|gif|webp|svg|ttf|otf|woff2?|mp3|css)$", RegexOption.IGNORE_CASE).containsMatchIn(n)) continue
                    val data = z.readBytes(); total += data.size
                    if (total > MAX_BYTES) break
                    entries[n] = data
                }
            }
            entries.entries.firstOrNull { it.key.lowercase().endsWith(".fb2") }?.let { (_, d) ->
                return Books.parseFb2(Books.decode(d, Books.fb2Encoding(d))) to "fb2"
            }
            return Books.parseEpub(entries) to "epub"
        }
        val head = String(bytes, 0, minOf(bytes.size, 600), Charsets.ISO_8859_1)
        if (lower.endsWith(".fb2") || head.contains("<FictionBook")) return Books.parseFb2(Books.decode(bytes, Books.fb2Encoding(bytes))) to "fb2"
        if (lower.endsWith(".html") || lower.endsWith(".htm") || head.contains("<html", true)) {
            val (t, p) = Books.htmlChapter(Books.decode(bytes))
            return Books.Book(t.ifBlank { name.substringBeforeLast('.') }, "", p.chunked(40).mapIndexed { i, x -> Books.Chapter("Часть ${i + 1}", x) }) to "html"
        }
        return Books.parseTxt(Books.decode(bytes), name) to "txt"
    }

    /** Добавить книгу; та же книга второй раз не дублируется. Возвращает запись или текст ошибки. */
    fun add(c: Context, bytes: ByteArray, name: String, source: String): Result<Entry> = try {
        if (bytes.size > MAX_BYTES) throw IllegalArgumentException("файл больше 60 МБ")
        val id = idOf(name, bytes.size.toLong())
        list(c).firstOrNull { it.id == id }?.let { return Result.success(it) }
        val (book, format) = parse(bytes, name)
        if (book.chapters.isEmpty() || book.totalChars < 200) throw IllegalArgumentException("в файле не нашлось текста книги")
        File(dir(c), "$id.json").writeText(Books.toJson(book))
        val e = Entry(id, book.title.take(120), book.author.take(80), format, book.chapters.size, book.totalChars, 0, 0, 0, System.currentTimeMillis(), source)
        save(c, listOf(e) + list(c))
        Result.success(e)
    } catch (e: OutOfMemoryError) { Result.failure(IllegalArgumentException("книга слишком большая для памяти телефона")) }
    catch (e: Exception) { Result.failure(e) }

    fun addUri(c: Context, uri: Uri): Result<Entry> = try {
        val name = c.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cur ->
            if (cur.moveToFirst()) cur.getString(0) else null
        } ?: uri.lastPathSegment ?: "книга"
        val bytes = c.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: throw IllegalStateException("файл не открылся")
        add(c, bytes, name, "выбран вручную")
    } catch (e: Exception) { Result.failure(e) }

    fun addFile(c: Context, f: File): Result<Entry> = try {
        if (f.length() > MAX_BYTES) throw IllegalArgumentException("файл больше 60 МБ")
        add(c, f.readBytes(), f.name, f.parent ?: "")
    } catch (e: Exception) { Result.failure(e) }

    /** Книги на телефоне, которых ещё нет в библиотеке. txt берём только из папок с книгами. */
    fun scan(c: Context): List<File> {
        val root = Environment.getExternalStorageDirectory()
        val folders = listOf(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS),
            File(root, "Books"), File(root, "Книги"), File(root, "Download/Telegram"), File(root, "Telegram/Telegram Documents"),
            File(root, "Android/media/org.telegram.messenger/Telegram/Telegram Documents"),
            File(SharedFolder.root(), "Книги"), SharedFolder.inbox()
        )
        val bookDirs = setOf("books", "книги")
        val out = LinkedHashMap<String, File>()
        fun walk(d: File, depth: Int) {
            val files = d.listFiles() ?: return
            for (f in files) {
                if (f.name.startsWith(".")) continue
                if (f.isDirectory) { if (depth < 3) walk(f, depth + 1); continue }
                val n = f.name.lowercase()
                val ok = n.endsWith(".fb2") || n.endsWith(".epub") || n.endsWith(".fb2.zip") ||
                    (n.endsWith(".txt") && f.length() > 20_000 && generateSequence(f.parentFile) { it.parentFile }.take(4).any { it.name.lowercase() in bookDirs })
                if (ok && f.length() in 1..MAX_BYTES) out[f.absolutePath] = f
            }
        }
        folders.forEach { if (it.exists()) walk(it, 0) }
        val ids = list(c).map { it.id }.toSet()
        return out.values.filter { idOf(it.name, it.length()) !in ids }
            .sortedByDescending { it.lastModified() }
    }
}

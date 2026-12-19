package com.example.assistant

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * «Поделиться → Frend» и пункт «Frend» в меню выделенного текста.
 * Текст: спросить, перевести, пересказать, объяснить, прочитать вслух, в заметки.
 * Файлы: книги (fb2, epub, txt) в библиотеку, картинки в рисовалку, остальное в папку Assistant/Входящие (копией, исходник не трогается).
 */
class ShareActivity : AppCompatActivity() {

    private val ui = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun attachBaseContext(newBase: Context) { super.attachBaseContext(AppSettings.wrap(newBase)) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val i = intent
        val text = when (i.action) {
            Intent.ACTION_PROCESS_TEXT -> i.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()
            else -> listOfNotNull(i.getStringExtra(Intent.EXTRA_SUBJECT), i.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString())
                .filter { it.isNotBlank() }.distinct().joinToString("\n").ifBlank { null }
        }
        val uris = streams(i)
        when {
            uris.isNotEmpty() -> files(uris)
            !text.isNullOrBlank() -> textMenu(text.trim())
            else -> finish()
        }
    }

    override fun onDestroy() { ui.cancel(); super.onDestroy() }

    @Suppress("DEPRECATION")
    private fun streams(i: Intent): List<Uri> {
        val out = ArrayList<Uri>()
        if (i.action == Intent.ACTION_SEND_MULTIPLE) {
            val list: List<Uri>? = if (Build.VERSION.SDK_INT >= 33) i.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else i.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
            list?.let { out += it }
        } else if (i.action == Intent.ACTION_SEND) {
            val u: Uri? = if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java) else i.getParcelableExtra(Intent.EXTRA_STREAM)
            u?.let { out += it }
        }
        return out
    }

    // ---------------------------------------------------------------- текст

    private fun textMenu(text: String) {
        val short = text.length <= 60 && !text.contains('\n')
        val options = listOf(
            "Спросить Frend" to { prefill(if (short) "$text " else "«${text.take(3000)}»\n") },
            "Перевести на русский" to { run("Переведи на русский: ${text.take(4000)}") },
            "Кратко пересказать" to { run("Кратко перескажи: ${text.take(6000)}") },
            "Объяснить простыми словами" to { run("Объясни простыми словами: ${text.take(4000)}") },
            "Прочитать вслух" to { Speaker.speak(applicationContext, text.take(3800)); finish() },
            "Сохранить в заметки" to {
                ui.launch {
                    val r = withContext(Dispatchers.IO) { try { NoteActions.createNote(applicationContext, text.take(8000)) } catch (e: Exception) { "Не сохранилось: ${e.message}" } }
                    toast(r); finish()
                }
                Unit
            }
        )
        AlertDialog.Builder(this).setTitle("Frend: «${text.take(50).replace('\n', ' ')}${if (text.length > 50) "…" else ""}»")
            .setItems(options.map { it.first }.toTypedArray()) { _, w -> options[w].second() }
            .setOnCancelListener { finish() }
            .show()
    }

    private fun chat() = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    private fun prefill(t: String) { startActivity(chat().putExtra(MainActivity.EXTRA_PREFILL, t)); finish() }
    private fun run(t: String) { startActivity(chat().putExtra(MainActivity.EXTRA_RUN, t)); finish() }
    private fun toast(s: String) = android.widget.Toast.makeText(applicationContext, s, android.widget.Toast.LENGTH_LONG).show()

    // ---------------------------------------------------------------- файлы

    private fun nameOf(u: Uri): String = try {
        contentResolver.query(u, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
    } catch (_: Exception) { null } ?: u.lastPathSegment?.substringAfterLast('/') ?: "файл"

    private fun isBook(name: String, type: String?) = Regex("\\.(fb2|epub|fb2\\.zip)$", RegexOption.IGNORE_CASE).containsMatchIn(name) ||
        type == "application/epub+zip" || type == "application/x-fictionbook+xml"

    private fun files(uris: List<Uri>) {
        val items = uris.map { u -> Triple(u, nameOf(u), try { contentResolver.getType(u) } catch (_: Exception) { null }) }
        val books = items.filter { isBook(it.second, it.third) || (it.second.endsWith(".txt", true) && items.size == 1) }
        val images = items.filter { it.third?.startsWith("image/") == true }
        val options = ArrayList<Pair<String, () -> Unit>>()
        if (books.isNotEmpty()) options += "Добавить в книги (${books.size})" to { addBooks(books.map { it.first }) }
        if (images.size == 1) options += "Открыть в рисовалке" to { toDraw(images.first().first) }
        options += "Сохранить в папку Assistant/Входящие" to { saveAll(items) }
        if (options.size == 1) { options.first().second(); return }
        AlertDialog.Builder(this).setTitle(if (items.size == 1) items.first().second else "Файлов: ${items.size}")
            .setItems(options.map { it.first }.toTypedArray()) { _, w -> options[w].second() }
            .setOnCancelListener { finish() }.show()
    }

    private fun addBooks(list: List<Uri>) {
        toast("Добавляю в книги…")
        ui.launch {
            val results = withContext(Dispatchers.IO) { list.map { BookLibrary.addUri(applicationContext, it) } }
            val ok = results.mapNotNull { it.getOrNull() }
            val bad = results.count { it.isFailure }
            if (ok.size == 1 && bad == 0) startActivity(Intent(this@ShareActivity, ReaderActivity::class.java).putExtra(ReaderActivity.EXTRA_ID, ok.first().id).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            toast(if (bad == 0) "В книгах: ${ok.joinToString(", ") { "«${it.title}»" }}" else "Добавлено ${ok.size}, не получилось ${bad}: ${results.firstOrNull { it.isFailure }?.exceptionOrNull()?.message.orEmpty()}")
            finish()
        }
    }

    private fun toDraw(u: Uri) {
        ui.launch {
            val f = withContext(Dispatchers.IO) {
                try {
                    val out = File(cacheDir, "shared_${System.currentTimeMillis()}.jpg")
                    contentResolver.openInputStream(u)?.use { input -> out.outputStream().use { input.copyTo(it) } }
                    out.takeIf { it.length() > 0 }
                } catch (_: Exception) { null }
            }
            if (f == null) toast("Картинка не открылась") else startActivity(DrawActivity.photoIntent(this@ShareActivity, f.absolutePath).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            finish()
        }
    }

    private fun saveAll(items: List<Triple<Uri, String, String?>>) {
        ui.launch {
            val saved = withContext(Dispatchers.IO) {
                items.mapNotNull { (u, name, _) ->
                    try {
                        val dir = SharedFolder.inbox().apply { mkdirs() }
                        val clean = name.replace(Regex("[\\\\/:*?\"<>|]"), "_").ifBlank { "файл" }
                        var f = File(dir, clean)
                        var n = 2
                        while (f.exists()) { f = File(dir, clean.substringBeforeLast('.') + " ($n)" + (if (clean.contains('.')) "." + clean.substringAfterLast('.') else "")); n++ }
                        contentResolver.openInputStream(u)?.use { input -> f.outputStream().use { input.copyTo(it) } }
                        f.name
                    } catch (_: Exception) { null }
                }
            }
            toast(if (saved.isEmpty()) "Не сохранилось: нужен доступ «Все файлы» (Меню → Доступы и разрешения)" else "Сохранено в Assistant/Входящие: ${saved.joinToString(", ")}")
            finish()
        }
    }
}

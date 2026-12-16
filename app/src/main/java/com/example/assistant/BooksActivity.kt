package com.example.assistant

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Библиотека книг: продолжить последнюю, добавить файл (txt, fb2, fb2.zip, epub, html), найти книги на телефоне.
 * Убрать книгу из библиотеки можно долгим нажатием: удаляется только разобранная копия, сам файл остаётся.
 */
class BooksActivity : KitActivity() {

    override val screenTitle = "Книги"
    private var busy = false

    private val picker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNullOrEmpty()) return@registerForActivityResult
        importAll(uris.map { u -> { BookLibrary.addUri(applicationContext, u) } })
    }

    override fun onResume() {
        super.onResume()
        if (!busy) rebuild()
    }

    override fun build() {
        headerActions.removeAllViews()
        headerButton("＋", "Добавить книгу") { pick() }
        val books = BookLibrary.list(this)
        val reading = BookReadService.active
        if (reading) {
            val e = BookLibrary.entry(this, BookReadService.bookId)
            if (e != null) {
                val c = card()
                c.addView(label(if (BookReadService.reading) "Читаю вслух" else "Чтение на паузе", 13f, dim = true))
                c.addView(label(e.label, 16f, bold = true))
                val row = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.HORIZONTAL }
                c.addView(row)
                button(if (BookReadService.reading) "Пауза" else "Продолжить", row) {
                    if (BookReadService.reading) BookReadService.pause(this) else BookReadService.resume(this)
                    content.postDelayed({ rebuild() }, 400)
                }.layoutParams = android.widget.LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(6) }
                button("Стоп", row) { BookReadService.stop(this); content.postDelayed({ rebuild() }, 400) }
                    .layoutParams = android.widget.LinearLayout.LayoutParams(0, -2, 1f)
                button("Открыть текст", c) { open(e.id) }
            }
        }
        if (books.isEmpty()) {
            empty("Книг пока нет.\nДобавьте файл кнопкой «＋» или найдите книги на телефоне.\nПодходят txt, fb2, fb2.zip, epub.")
            button("Найти книги на телефоне", outlined = false) { scan() }
            button("Выбрать файл") { pick() }
            tips()
            return
        }
        val last = BookLibrary.last(this)
        if (last != null && !(reading && BookReadService.bookId == last.id) && last.openedAt > 0) {
            section("Продолжить")
            row("📖", last.label, progressLine(last), onLong = { bookMenu(last) }) { open(last.id) }
            button("Слушать с места остановки", outlined = false) { BookReadService.start(this, last.id); content.postDelayed({ rebuild() }, 500) }
        }
        section("Библиотека", "${books.size} ${plural(books.size)} · долгое нажатие: слушать, сведения, убрать")
        if (books.size > 6) searchField("Найти по названию или автору") { q -> filter(q) }
        listBox = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.VERTICAL }
        content.addView(listBox)
        filter("")
        button("Найти книги на телефоне") { scan() }
        tips()
    }

    private var listBox: android.widget.LinearLayout? = null

    private fun filter(q: String) {
        val box = listBox ?: return
        box.removeAllViews()
        val n = TextMatch.normalize(q)
        BookLibrary.list(this).filter { n.isEmpty() || TextMatch.normalize(it.label).contains(n) }.forEach { e ->
            row(icon(e), e.label, progressLine(e), box, onLong = { bookMenu(e) }) { open(e.id) }
        }
    }

    private fun icon(e: BookLibrary.Entry) = if (e.openedAt == 0L) "📕" else if (e.chapter >= e.chapters - 1 && e.chapters > 0) "✅" else "📖"

    private fun progressLine(e: BookLibrary.Entry): String {
        val parts = ArrayList<String>()
        parts += if (e.openedAt == 0L) "не начата" else "глава ${e.chapter + 1} из ${e.chapters}"
        parts += e.format
        parts += "≈${(e.chars / 1800).coerceAtLeast(1)} стр."
        return parts.joinToString(" · ")
    }

    private fun plural(n: Int) = when {
        n % 10 == 1 && n % 100 != 11 -> "книга"
        n % 10 in 2..4 && n % 100 !in 12..14 -> "книги"
        else -> "книг"
    }

    private fun tips() {
        section("Голосом")
        content.addView(label("«Почитай книгу» или «Продолжи читать», «Открой книгу Мастер и Маргарита», «Стоп чтение», «Где я остановился?», " +
            "«О чём эта глава?», «Следующая глава», «Читай 20 минут», «Найди в книге Воланд», «Кто такой Азазелло в этой книге?»", 13f, dim = true))
    }

    private fun open(id: String) = startActivity(Intent(this, ReaderActivity::class.java).putExtra(ReaderActivity.EXTRA_ID, id))

    private fun pick() {
        try { picker.launch(arrayOf("*/*")) } catch (_: Exception) { toast("Не удалось открыть выбор файла") }
    }

    private fun bookMenu(e: BookLibrary.Entry) {
        val items = arrayOf("Открыть", "Слушать с места остановки", "Слушать с начала", "Сведения", "Убрать из библиотеки")
        AlertDialog.Builder(this).setTitle(e.title).setItems(items) { _, w ->
            when (w) {
                0 -> open(e.id)
                1 -> { BookReadService.start(this, e.id); content.postDelayed({ rebuild() }, 500) }
                2 -> { BookReadService.start(this, e.id, Books.Pos(0, 0)); content.postDelayed({ rebuild() }, 500) }
                3 -> AlertDialog.Builder(this).setTitle(e.title).setMessage(
                    listOfNotNull(
                        e.author.takeIf { it.isNotBlank() }?.let { "Автор: $it" },
                        "Формат: ${e.format}", "Глав: ${e.chapters}", "Знаков: ${e.chars}",
                        "Место: глава ${e.chapter + 1}, абзац ${e.paragraph + 1}",
                        "Откуда: ${e.source}",
                        "Добавлена: ${android.text.format.DateFormat.format("dd.MM.yyyy", e.addedAt)}"
                    ).joinToString("\n")).setPositiveButton("ОК", null).show()
                4 -> confirm("Убрать «${e.title}» из библиотеки? Файл книги на телефоне останется, удалится только копия для чтения и место остановки.", "Убрать") {
                    if (BookReadService.bookId == e.id) BookReadService.stop(this)
                    BookLibrary.remove(this, e.id); rebuild()
                }
            }
        }.show()
    }

    // ---------------------------------------------------------------- добавление

    private fun scan() {
        val all = Build.VERSION.SDK_INT < 30 || Environment.isExternalStorageManager()
        if (!all) {
            AlertDialog.Builder(this).setMessage("Чтобы искать книги в папках телефона, нужен доступ ко всем файлам. Можно и без него: выбрать файл вручную.")
                .setPositiveButton("Дать доступ") { _, _ ->
                    try { startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName"))) }
                    catch (_: Exception) { try { startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) } catch (_: Exception) {} }
                }
                .setNeutralButton("Выбрать файл") { _, _ -> pick() }
                .setNegativeButton("Отмена", null).show()
            return
        }
        busy = true
        val wait = AlertDialog.Builder(this).setMessage("Ищу книги…").setCancelable(false).show()
        ui.launch {
            val found = withContext(Dispatchers.IO) { try { BookLibrary.scan(applicationContext) } catch (_: Exception) { emptyList() } }
            wait.dismiss(); busy = false
            if (found.isEmpty()) {
                AlertDialog.Builder(this@BooksActivity).setMessage("Новых книг не нашлось в Загрузках, Документах, Telegram и папках Books, Книги.")
                    .setPositiveButton("Выбрать файл") { _, _ -> pick() }.setNegativeButton("ОК", null).show()
                return@launch
            }
            val labels = found.map { f -> "${f.name}\n${f.parentFile?.name.orEmpty()} · ${f.length() / 1024} КБ" }.toTypedArray()
            val checked = BooleanArray(found.size) { true }
            AlertDialog.Builder(this@BooksActivity).setTitle("Найдено: ${found.size}")
                .setMultiChoiceItems(labels, checked) { _, i, on -> checked[i] = on }
                .setPositiveButton("Добавить") { _, _ ->
                    importAll(found.filterIndexed { i, _ -> checked[i] }.map { f: File -> { BookLibrary.addFile(applicationContext, f) } })
                }.setNegativeButton("Отмена", null).show()
        }
    }

    private fun importAll(jobs: List<() -> Result<BookLibrary.Entry>>) {
        if (jobs.isEmpty()) return
        busy = true
        val wait = AlertDialog.Builder(this).setMessage("Добавляю книги: 0 из ${jobs.size}").setCancelable(false).show()
        ui.launch {
            var ok = 0
            val errors = ArrayList<String>()
            jobs.forEachIndexed { i, job ->
                wait.setMessage("Добавляю книги: ${i + 1} из ${jobs.size}")
                val r = withContext(Dispatchers.IO) { job() }
                r.onSuccess { ok++ }.onFailure { errors += (it.message ?: "ошибка") }
            }
            wait.dismiss(); busy = false
            rebuild()
            val msg = buildString {
                append(if (ok > 0) "Добавлено: $ok" else "Не добавлено ни одной книги")
                if (errors.isNotEmpty()) append("\nНе получилось: ${errors.size} (${errors.distinct().take(3).joinToString("; ")})")
            }
            if (errors.isEmpty()) toast(msg) else AlertDialog.Builder(this@BooksActivity).setMessage(msg).setPositiveButton("ОК", null).show()
        }
    }
}

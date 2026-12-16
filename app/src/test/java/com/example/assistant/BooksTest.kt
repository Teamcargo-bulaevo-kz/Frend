package com.example.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 1.73: разбор книг, поиск, вопросы по тексту, пересказ, команды. */
class BooksTest {

    private val fb2 = """<?xml version="1.0" encoding="utf-8"?>
<FictionBook><description><title-info><author><first-name>Антон</first-name><last-name>Чехов</last-name></author><book-title>Рассказы</book-title></title-info></description>
<body><title><p>Рассказы</p></title>
<section><title><p>Каштанка</p></title><section><title><p>Глава первая</p></title>
<p>Молодая рыжая собака Каштанка бегала взад и вперёд по тротуару.</p><p id="x">Она потеряла хозяина, столяра Луку Александрыча.</p></section></section>
<section><title><p>Толстый и тонкий</p></title><p>На вокзале встретились два приятеля: один толстый, другой тонкий.</p></section>
</body><body name="notes"><section><p>Сноска</p></section></body><binary id="c">AAAA</binary></FictionBook>"""

    @Test fun fb2() {
        val b = Books.parseFb2(fb2)
        assertEquals("Рассказы", b.title)
        assertEquals("Антон Чехов", b.author)
        assertEquals(2, b.chapters.size)
        assertTrue(b.chapters[0].title, b.chapters[0].title.contains("Каштанка") && b.chapters[0].title.contains("Глава первая"))
        assertEquals(2, b.chapters[0].paragraphs.size)
        assertTrue(b.chapters.none { c -> c.paragraphs.any { it.contains("Сноска") } })
        assertEquals("utf-8", Books.fb2Encoding(fb2.toByteArray()))
    }

    @Test fun epub() {
        val entries = mapOf(
            "META-INF/container.xml" to """<container><rootfiles><rootfile full-path="OEBPS/content.opf"/></rootfiles></container>""".toByteArray(),
            "OEBPS/content.opf" to """<package><metadata><dc:title>Мастер и Маргарита</dc:title><dc:creator>Михаил Булгаков</dc:creator></metadata>
                <manifest><item id="cover" href="cover.xhtml"/><item id="c1" href="text/ch1.xhtml"/><item id="c2" href="text/ch%202.xhtml"/></manifest>
                <spine><itemref idref="cover"/><itemref idref="c1"/><itemref idref="c2"/></spine></package>""".toByteArray(),
            "OEBPS/cover.xhtml" to "<html><body><img src='c.jpg'/></body></html>".toByteArray(),
            "OEBPS/text/ch1.xhtml" to "<html><body><h1>Глава 1. Никогда не разговаривайте с неизвестными</h1><p>Однажды весною, в час небывало жаркого заката, в Москве, на Патриарших прудах, появились два гражданина.</p><p>Первый &mdash; Берлиоз.</p></body></html>".toByteArray(),
            "OEBPS/text/ch 2.xhtml" to "<html><body><h2>Глава 2</h2><p>В белом плаще с кровавым подбоем.</p></body></html>".toByteArray())
        val b = Books.parseEpub(entries)
        assertEquals("Мастер и Маргарита", b.title); assertEquals("Михаил Булгаков", b.author)
        assertEquals(2, b.chapters.size)
        assertTrue(b.chapters[0].title.startsWith("Глава 1"))
        assertEquals("Первый — Берлиоз.", b.chapters[0].paragraphs[1])
    }

    @Test fun txt() {
        val text = "Глава 1\n\nПервый абзац\nпродолжение строки.\n\nВторой абзац.\n\nГлава 2\n\nТретий абзац.\n"
        val b = Books.parseTxt(text, "Моя_книга.txt")
        assertEquals("Моя книга", b.title)
        assertEquals(2, b.chapters.size)
        assertEquals("Первый абзац продолжение строки.", b.chapters[0].paragraphs[0])
        // Без глав — режем на части
        val long = (1..90).joinToString("\n") { "Строка номер $it." }
        assertEquals(3, Books.parseTxt(long).chapters.size)
        // windows-1251
        val cp = "Привет, мир".toByteArray(charset("windows-1251"))
        assertEquals("Привет, мир", Books.decode(cp))
        assertEquals("Привет", Books.decode("Привет".toByteArray()))
    }

    @Test fun searchAskSummary() {
        val b = Books.parseFb2(fb2)
        val hits = Books.search(b, "столяра")
        assertEquals(1, hits.size); assertEquals(Books.Pos(0, 1), hits[0].pos)
        val rel = Books.relevant(b, "кто был хозяином Каштанки?")
        assertTrue(rel.isNotEmpty())
        assertTrue(Books.summary(b.chapters[0]).contains("Каштанка"))
        assertEquals(Books.Pos(0, 1), Books.next(b, Books.Pos(0, 0)))
        assertEquals(Books.Pos(1, 0), Books.next(b, Books.Pos(0, 1)))
        assertNull(Books.next(b, Books.Pos(1, 0)))
        assertTrue(Books.progress(b, Books.Pos(1, 0)) in 50..90)
        assertEquals("Мастер и Маргарита", Books.find(listOf("Война и мир", "Мастер и Маргарита"), "мастера и маргариту") { it })
        assertEquals("Война и мир", Books.find(listOf("Война и мир", "Мастер и Маргарита"), "войну") { it })
    }

    @Test fun commands() {
        assertEquals(Books.Cmd.Resume, Books.parse("читай дальше", false))
        assertEquals("войну и мир", (Books.parse("почитай книгу Войну и мир", false) as Books.Cmd.Open).query)
        assertEquals(Books.Cmd.Stop, Books.parse("стоп", true))
        assertNull(Books.parse("стоп", false))
        assertEquals(Books.Cmd.Where, Books.parse("где я остановился", false))
        assertEquals(Books.Cmd.Summary, Books.parse("о чём эта глава", false))
        assertEquals(20, (Books.parse("читай 20 минут", false) as Books.Cmd.Timer).minutes)
        assertEquals("каштанка", (Books.parse("найди в книге каштанка", false) as Books.Cmd.Find).query)
        assertNotNull(Books.parse("кто такой Лука в этой книге", false) as? Books.Cmd.Ask)
        assertNull(Books.parse("включи музыку", false))
        // Плитка меню и вопрос с экрана чтения
        assertEquals(Books.Cmd.Resume, Books.parse("продолжи читать книгу", false))
        assertNotNull(Books.parse("По книге «Рассказы», объясни отрывок: «Молодая рыжая собака» ", false) as? Books.Cmd.Ask)
        assertEquals(Books.Cmd.NextChapter, Books.parse("следующая глава", true))
        assertNull(Books.parse("купи книги", false))
        assertNull(Books.parse("пауза", false))
    }
}

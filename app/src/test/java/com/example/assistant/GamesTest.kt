package com.example.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** 1.71: игры голосом и характеры. */
class GamesTest {

    @Test fun start() {
        assertEquals(Games.Kind.MELODY, Games.parseStart("Угадай мелодию")?.kind)
        assertEquals(Games.Kind.CITIES, Games.parseStart("давай сыграем в города")?.kind)
        assertEquals(Games.Kind.RIDDLE, Games.parseStart("загадай загадку")?.kind)
        assertEquals("космос", Games.parseStart("викторина про космос")?.topic)
        assertEquals(Games.Kind.MENU, Games.parseStart("давай поиграем")?.kind)
        assertNull(Games.parseStart("включи вайфай"))
        assertNull(Games.parseStart("какие города в Казахстане"))
        assertEquals(Games.Kind.CITIES, Games.choice("в города")?.kind)
        assertTrue(Games.isExit("Хватит!"))
    }

    @Test fun cities() {
        val (s, r) = Games.start(Games.Kind.CITIES, rnd = Random(1))
        assertNotNull(s)
        val need = s!!.letter!!
        assertTrue(r.text.contains("«${need.uppercaseChar()}»"))
        // Город не на ту букву
        val wrong = Games.CITIES.first { TextMatch.normalize(it).first() != need }
        assertTrue(Games.answer(s, wrong).text.startsWith("Нужен город"))
        // Правильный
        val ok = Games.CITIES.first { TextMatch.normalize(it).first() == need && TextMatch.normalize(it) !in s.used }
        val reply = Games.answer(s, ok, Random(2))
        assertTrue(reply.text, reply.text.contains("принято") || reply.over)
        assertEquals('а', Games.lastLetter("Москва"))
        assertEquals('р', Games.lastLetter("Сыктывкарь"))
        assertEquals('л', Games.lastLetter("Ростов Великий".replace("Ростов Великий", "Ирбитсксил")))
        assertEquals('н', Games.lastLetter("Тюмень"))
    }

    @Test fun citiesUnknownAndAccept() {
        val (s, _) = Games.start(Games.Kind.CITIES, rnd = Random(3))
        val l = s!!.letter!!
        val fake = l + "уркабадск"
        assertTrue(Games.answer(s, fake).text.contains("засчитай"))
        val r = Games.answer(s, "засчитай")
        assertTrue(r.text, r.text.contains("принято") || r.over)
    }

    @Test fun riddles() {
        val (s, r) = Games.start(Games.Kind.RIDDLE, rnd = Random(5))
        val riddle = s!!.riddles[0]
        assertTrue(r.text.contains(riddle.text))
        assertTrue(Games.answer(s, "подсказка").text.startsWith("Подсказка"))
        val ans = Games.answer(s, "это ${riddle.answers.first()}")
        assertTrue(ans.text, ans.text.startsWith("Верно"))
        assertEquals(1, s.score)
        // «я» не засчитывается за любой ответ со словом, где есть буква я
        val me = Games.RIDDLES.first { "я" in it.answers }
        val st = Games.State(Games.Kind.RIDDLE).apply { riddles = listOf(me) }
        assertFalse(Games.answer(st, "наверное яблоко").text.startsWith("Верно"))
        assertTrue(Games.answer(st, "я").text.startsWith("Верно"))
    }

    @Test fun quiz() {
        val qs = listOf(Games.Q("2+2?", listOf("3", "4", "5", "6"), 1), Games.Q("Столица Франции?", listOf("Лион", "Париж", "Ницца", "Марсель"), 1),
            Games.Q("Цвет неба?", listOf("Синий", "Зелёный", "Красный", "Жёлтый"), 0))
        val (s, _) = Games.start(Games.Kind.QUIZ, quiz = qs)
        assertTrue(Games.answer(s!!, "второй").text.startsWith("Верно"))
        assertTrue(Games.answer(s, "Париж").text.startsWith("Верно"))
        assertTrue(Games.answer(s, "наугад какой-то").text.startsWith("Скажи номер"))
        val last = Games.answer(s, "3")
        assertTrue(last.over); assertEquals(2, s.score)
        assertEquals(2, Games.parseQuiz("Вот: [{\"q\":\"a?\",\"o\":[\"x\",\"y\",\"z\",\"w\"],\"a\":2},{\"q\":\"\",\"o\":[\"x\"],\"a\":0},{\"q\":\"b?\",\"o\":[\"x\",\"y\"],\"a\":1}]").size)
        assertEquals(40, Games.QUIZ.size)
        assertTrue(Games.QUIZ.all { it.answer in it.options.indices })
    }

    @Test fun melody() {
        val songs = listOf(
            Games.Song(1, "Группа крови", "Кино", 280_000), Games.Song(2, "Numb", "Linkin Park", 185_000),
            Games.Song(3, "Track 05", "<unknown>", 200_000), Games.Song(4, "Звезда по имени Солнце", "Кино", 220_000),
            Games.Song(5, "Believer", "Imagine Dragons", 204_000), Games.Song(6, "Короткая", "X", 20_000),
            Games.Song(7, "Shape of You (Remix)", "Ed Sheeran", 230_000))
        assertEquals(5, Games.playable(songs).size)
        assertTrue(Games.sounds("это линкин парк", "Linkin Park"))
        assertTrue(Games.sounds("намб", "Numb"))
        assertTrue(Games.sounds("группа крови кино", "Группа крови"))
        assertFalse(Games.sounds("кукушка", "Группа крови"))
        assertEquals("Shape of You", Games.cleanTitle("Shape of You (Remix)"))
        assertEquals("Song", Games.cleanTitle("03 - Song feat. Someone"))
        val (s, r) = Games.start(Games.Kind.MELODY, songs, rnd = Random(7))
        assertTrue(r.effect is Games.Effect.Snippet)
        val song = s!!.song!!
        val ok = Games.answer(s, song.title)
        assertTrue(ok.text, ok.text.startsWith("Верно"))
        assertTrue(ok.effect is Games.Effect.Snippet)
        // Слишком мало песен
        assertTrue(Games.start(Games.Kind.MELODY, songs.take(2)).second.over)
        assertTrue(Games.answer(s, "хватит").over)
    }

    @Test fun personas() {
        assertEquals("pirate", (Personas.parse("говори как пират") as Personas.Command.Switch).persona.id)
        assertEquals("cat", (Personas.parse("будь котом") as Personas.Command.Switch).persona.id)
        assertEquals("butler", (Personas.parse("стань дворецким") as Personas.Command.Switch).persona.id)
        assertEquals(Personas.Command.Reset, Personas.parse("говори нормально"))
        assertEquals(Personas.Command.List, Personas.parse("какие есть характеры"))
        assertNull(Personas.parse("будь добр включи свет"))
        assertNull(Personas.parse("будь другом включи фонарик"))
        assertNull(Personas.parse("говори громче"))
    }
}

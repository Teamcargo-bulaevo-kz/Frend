package com.example.assistant

import com.example.assistant.FollowUp.Call
import com.example.assistant.FollowUp.Kind
import com.example.assistant.FollowUp.Turn
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 1.66: продолжения разговора и защита понималки от ложных срабатываний. */
class FollowUpTest {
    private val now = 1_000_000_000L
    private fun t(text: String, vararg calls: Call, ago: Long = 30_000L, route: String = "rules") = Turn(text, now - ago, route, calls.toList())
    private val wifi = t("включи вайфай", Call("quick_setting", mapOf("setting" to "вайфай", "state" to "on")))
    private val music = t("включи музыку", Call("play_music", mapOf("query" to "")))
    private val tg = t("открой телеграм", Call("open_app", mapOf("name" to "телеграм")))
    private val vol = t("громче")
    private val mama = t("позвони маме", Call("call_contact", mapOf("name" to "маме")))
    private val msg = t("напиши максиму что я еду", Call("message_contact", mapOf("name" to "Максим", "text" to "я еду")), route = "model")
    private val weather = t("какая погода в москве", route = "model")

    private fun r(turn: Turn?, p: String) = FollowUp.resolve(p, listOfNotNull(turn), now)
    private fun rewrite(turn: Turn?, p: String): String? = r(turn, p)?.takeIf { it.kind == Kind.REWRITE }?.text

    @Test fun toggles() {
        assertEquals("выключи вайфай", rewrite(wifi, "выключи"))
        assertEquals("выключи вайфай", rewrite(wifi, "а теперь выключи"))
        assertEquals("выключи вайфай", rewrite(wifi, "верни как было"))
        assertEquals("выключи вайфай", rewrite(wifi, "отмени"))
        assertEquals("включи блютуз", rewrite(wifi, "и блютуз тоже"))
        assertEquals("включи блютуз", rewrite(wifi, "нет, блютуз"))
        assertEquals(Kind.CONFIRM, r(wifi, "а блютуз?")?.kind)
        assertEquals("выключи музыку", rewrite(music, "выключи"))
        assertEquals("закрой телеграм", rewrite(tg, "закрой его"))
        assertEquals("открой ватсап", rewrite(tg, "нет, ватсап"))
        assertNull(r(wifi, "выключи свет"))
        assertNull(r(weather, "включи вайфай"))
        // Давно — не продолжение
        assertNull(r(t("включи вайфай", ago = 30 * 60_000L), "и блютуз тоже"))
    }

    @Test fun adjustments() {
        assertEquals("громче", rewrite(vol, "ещё сильнее"))
        assertEquals("тише", rewrite(vol, "меньше"))
        assertEquals("тише", rewrite(vol, "верни как было"))
        assertEquals("сделай темнее", rewrite(t("сделай ярче"), "слишком"))
        assertEquals(Kind.MODEL, r(wifi, "больше")?.kind)
    }

    @Test fun people() {
        assertEquals("напиши маме что я опоздаю", rewrite(mama, "напиши ей что я опоздаю"))
        assertEquals("позвони папе", rewrite(mama, "и папе тоже"))
        assertEquals("позвони папе", rewrite(mama, "не маме, а папе"))
        assertEquals("позвони максиму", rewrite(msg, "позвони ему"))
        assertEquals("напиши маше что я еду", rewrite(msg, "нет, маше"))
        assertNull(r(msg, "нет спасибо"))
        assertNull(r(msg, "нет не надо"))
        assertEquals(Kind.MODEL, r(weather, "позвони ему")?.kind)
        assertTrue(FollowUp.isCorrection("нет, максиму"))
        assertFalse(FollowUp.isCorrection("нет"))
        assertFalse(FollowUp.isCorrection("нет спасибо"))
    }

    @Test fun questions() {
        assertEquals("какая погода в москве завтра", rewrite(weather, "а завтра?"))
        assertEquals("какая погода в питере", rewrite(weather, "а в питере?"))
        assertEquals("какая погода в москве на выходных", rewrite(weather, "и на выходных"))
        assertEquals(Kind.MODEL, r(weather, "а почему так холодно")?.kind)
        assertNull(r(weather, "привет"))
    }

    @Test fun withoutContext() {
        assertEquals(Kind.CLARIFY, r(null, "выключи")?.kind)
        assertEquals("Что отменить?", r(null, "отмени")?.text)
        assertEquals("выключи вайфай", rewrite(Turn("выключи", now - 20_000, FollowUp.CLARIFY_ROUTE), "вайфай"))
        assertNull(r(null, "включи вайфай"))
    }

    @Test fun guard() {
        assertTrue(FollowUp.blockIntent("выключи свет", "включи фонарик", "включи фонарик"))
        assertTrue(FollowUp.blockIntent("блютуз наушники не подключаются", "включи блютуз", "включи блютуз"))
        assertTrue(FollowUp.blockIntent("я еду домой", "на главный экран", "домой"))
        assertTrue(FollowUp.blockIntent("и звук", "громче", "громче"))
        assertTrue(FollowUp.blockIntent("больше", "громче", "больше"))
        assertTrue(FollowUp.blockIntent("отмени", "отмени все запланированное", "отмени все запланированное"))
        assertFalse(FollowUp.blockIntent("включи свет", "включи фонарик", "включи фонарик"))
        assertFalse(FollowUp.blockIntent("вырубай инет", "отключи мобильный интернет", "выруби инет"))
        assertFalse(FollowUp.blockIntent("отмени все", "отмени все запланированное", "отмени все запланированное"))
        assertFalse(FollowUp.blockIntent("я дома", "skill:я дома", "я дома"))
        assertTrue(FollowUp.isComplaint("вайфай постоянно отваливается"))
        assertFalse(FollowUp.isComplaint("вайфай тупит перезагрузи его"))
        assertFalse(FollowUp.isComplaint("включи вайфай"))
        assertNull(LocalCommands.parse("позвони ему"))
        assertNull(LocalCommands.parse("открой его"))
    }

    @Test fun modelNote() {
        val n = FollowUp.recentNote(listOf(wifi), now)!!
        assertTrue(n.contains("включи вайфай")); assertTrue(n.contains("quick_setting"))
        assertNull(FollowUp.recentNote(listOf(t("x", ago = 60 * 60_000L)), now))
    }
}

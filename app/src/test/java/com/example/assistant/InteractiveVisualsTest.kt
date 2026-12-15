package com.example.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

/** 1.65: живые графики формул с ползунками, значения по касанию, картинки, рисование. */
class InteractiveVisualsTest {

    @Test fun formulas() {
        assertEquals(5.0, Expr.eval("x^2+1", mapOf("x" to 2.0)), 1e-9)
        assertEquals(2 * sin(3.0), Expr.eval("a*sin(b*x)", mapOf("a" to 2.0, "b" to 3.0, "x" to 1.0)), 1e-9)
        assertEquals(7.0, Expr.eval("2x+3", mapOf("x" to 2.0)), 1e-9)             // неявное умножение
        assertEquals(-4.0, Expr.eval("-x^2", mapOf("x" to 2.0)), 1e-9)
        assertEquals(8.0, Expr.eval("2(x+2)", mapOf("x" to 2.0)), 1e-9)
        assertEquals(2 * sin(1.0), Expr.eval("2sin(x)", mapOf("x" to 1.0)), 1e-9)
        assertEquals(PI, Expr.eval("pi"), 1e-9)
        assertEquals(1.0, Expr.eval("e^0"), 1e-9)
        assertEquals(3.0, Expr.eval("y = sqrt(9)"), 1e-9)
        assertEquals(0.5, Expr.eval("0,5"), 1e-9)
        assertTrue(Expr.eval("1/x", mapOf("x" to 0.0)).isInfinite())
        assertTrue(Expr.eval("sqrt(x)", mapOf("x" to -1.0)).isNaN())
        assertTrue(Expr.eval("x+", mapOf("x" to 1.0)).isNaN())
        assertEquals(setOf("a", "b", "x"), Expr.variables("a*sin(b*x)"))
        assertTrue(Expr.valid("a*x^2+b", setOf("a", "b", "x")))
        assertFalse(Expr.valid("x+)", setOf("x")))
        val pts = Expr.sample("x", emptyMap(), -1.0, 1.0, 3)
        assertEquals(listOf(-1.0 to -1.0, 0.0 to 0.0, 1.0 to 1.0), pts)
        val (lo, hi) = Expr.yRange(Expr.sample("tan(x)", emptyMap(), -1.5, 1.5, 300).map { it.second })
        assertTrue("асимптота не должна раздувать шкалу: $lo..$hi", hi < 40 && lo > -40)
    }

    @Test fun plotSpec() {
        val v = VisualSpec.parse("""{"type":"plot","title":"Колебания","f":"a*sin(b*x)","x":[-5,5],"params":{"a":[2,0,5],"b":{"value":1,"min":0.1,"max":4}}}""") as Visual.Plot
        assertEquals(listOf("a*sin(b*x)"), v.exprs)
        assertEquals(-5.0, v.xMin, 0.0); assertEquals(5.0, v.xMax, 0.0)
        assertEquals(setOf("a", "b"), v.params.map { it.name }.toSet())
        assertEquals(2.0, v.params.first { it.name == "a" }.value, 0.0); assertEquals(4.0, v.params.first { it.name == "b" }.max, 0.0)
        // Параметры без значений — сами становятся ползунками; x — нет
        val w = VisualSpec.parse("""{"type":"plot","fs":["k*x+m","x^2"]}""") as Visual.Plot
        assertEquals(setOf("k", "m"), w.params.map { it.name }.toSet())
        assertEquals(-10.0, w.xMin, 0.0)
        // Значение вне диапазона — в диапазон
        val z = VisualSpec.parse("""{"type":"plot","f":"a*x","params":{"a":[9,0,5]}}""") as Visual.Plot
        assertEquals(5.0, z.params[0].value, 0.0)
        assertNull(VisualSpec.parse("""{"type":"plot"}"""))
        val pic = VisualSpec.parse("""{"type":"image","query":"Эйфелева башня"}""") as Visual.Picture
        assertEquals("Эйфелева башня", pic.query)
        assertTrue(VisualSpec.parse("""{"type":"picture","shapes":[]}""") !is Visual.Picture)  // «picture» — по-прежнему рисунок фигурами
    }

    @Test fun quickCommands() {
        assertEquals(listOf("x^2-4"), QuickVisuals.formulas("построй график y = x^2-4"))
        assertEquals(listOf("sin(x)", "cos(x)"), QuickVisuals.formulas("график sin(x) и cos(x)"))
        assertEquals(listOf("2x+1"), QuickVisuals.formulas("нарисуй график функции y = 2х+1"))
        assertNull(QuickVisuals.formulas("покажи график расхода батареи"))
        assertNull(QuickVisuals.formulas("график работы на неделю"))
        val a = QuickVisuals.answer("построй график a*x^2")!!
        assertTrue(a.contains("ползунки a")); assertTrue(a.contains("```visual"))
        assertTrue(VisualSpec.parse(a.substringAfter("```visual").substringBefore("```")) is Visual.Plot)
        assertEquals("жираф", QuickVisuals.pictureQuery("покажи как выглядит жираф"))
        assertEquals("Эйфелевой башни", QuickVisuals.pictureQuery("покажи фото Эйфелевой башни"))
        assertNull(QuickVisuals.pictureQuery("покажи мои фото"))
        assertNull(QuickVisuals.pictureQuery("покажи фото из галереи"))
        assertNull(QuickVisuals.answer("привет"))
    }

    @Test fun wikipediaSummary() {
        val json = """{"type":"standard","title":"Жираф","extract":"Жираф — млекопитающее.","thumbnail":{"source":"https://x/t.jpg"},
            "originalimage":{"source":"https://x/o.jpg"},"content_urls":{"mobile":{"page":"https://ru.m.wikipedia.org/wiki/Жираф"}}}"""
        val f = InteractiveVisual.parseSummary(json)!!
        assertEquals("https://x/o.jpg", f.imageUrl); assertEquals("Жираф", f.title)
        assertNull(InteractiveVisual.parseSummary("""{"type":"disambiguation","title":"Мир"}"""))
        assertNull(InteractiveVisual.parseSummary("не json"))
        assertNotNull(InteractiveVisual.parseSummary("""{"title":"A","extract":"текст"}"""))
    }

    @Test fun voice() {
        assertEquals("open_draw", FeatureCommands.parse("давай порисуем"))
    }
}

package com.example.assistant

import com.example.assistant.DrawModel.Item
import com.example.assistant.DrawModel.Pt
import com.example.assistant.DrawModel.Tool
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 1.68: модель рисовалки — правки, отмена/повтор, сохранение, масштаб, фигуры. */
class DrawModelTest {
    private fun line(x: Float) = Item(Tool.PEN, 0xFFFFFFFF.toInt(), 5f, 255, listOf(Pt(x, 0f), Pt(x + 10, 10f)))

    @Test fun undoRedo() {
        val d = DrawModel.Doc()
        assertFalse(d.canUndo)
        d.add(line(0f)); d.add(line(20f))
        assertEquals(2, d.items.size)
        assertTrue(d.undo()); assertEquals(1, d.items.size)
        assertTrue(d.redo()); assertEquals(2, d.items.size)
        d.clear(); assertTrue(d.isEmpty)
        assertTrue(d.undo()); assertEquals(2, d.items.size)   // очистку можно вернуть
        d.undo(); d.add(line(40f))
        assertFalse(d.canRedo)                                // новое действие стирает «повтор»
        d.replace(0, line(99f)); assertEquals(99f, d.items[0].points[0].x)
        d.remove(0); assertEquals(1, d.items.size)
        assertFalse(DrawModel.Doc().undo())
    }

    @Test fun json() {
        val d = DrawModel.Doc(listOf(line(1.25f), Item(Tool.TEXT, 0xFF112233.toInt(), 30f, 200, listOf(Pt(5f, 40f)), text = "Привет"),
            Item(Tool.RECT, 0xFF00FF00.toInt(), 4f, 255, listOf(Pt(0f, 0f), Pt(50f, 30f)), fill = true)), bg = "grid")
        val back = DrawModel.fromJson(DrawModel.toJson(d))!!
        assertEquals("grid", back.bg)
        assertEquals(3, back.items.size)
        assertEquals("Привет", back.items[1].text); assertEquals(200, back.items[1].alpha)
        assertTrue(back.items[2].fill); assertEquals(Tool.RECT, back.items[2].tool)
        assertEquals(1.3f, back.items[0].points[0].x, 0.01f)
        assertNull(DrawModel.fromJson("мусор"))
        // Неизвестный инструмент пропускается, остальное читается
        assertEquals(0, DrawModel.fromJson("{\"items\":[{\"t\":\"LASER\",\"p\":[1,2]}]}")!!.items.size)
    }

    @Test fun view() {
        val v = DrawModel.View(2f, 10f, 20f)
        val p = v.toDoc(30f, 40f); assertEquals(10f, p.x, 1e-4f); assertEquals(10f, p.y, 1e-4f)
        val s = v.toScreen(p); assertEquals(30f, s.x, 1e-4f)
        // Масштаб вокруг точки: она остаётся на месте
        val z = v.zoom(1.5f, 100f, 100f)
        val before = v.toDoc(100f, 100f); val after = z.toDoc(100f, 100f)
        assertEquals(before.x, after.x, 1e-3f); assertEquals(before.y, after.y, 1e-3f)
        assertEquals(8f, DrawModel.View(7f).zoom(10f, 0f, 0f).scale, 0f)
        // «По размеру экрана»
        val f = DrawModel.fit(listOf(Item(Tool.LINE, 0, 2f, 255, listOf(Pt(0f, 0f), Pt(100f, 50f)))), 300f, 300f, 0f)
        assertEquals(3f, f.scale, 1e-4f)
        assertNull(DrawModel.bounds(emptyList()))
    }

    @Test fun geometry() {
        assertEquals(Pt(100f, 0f), DrawModel.snap(Pt(0f, 0f), Pt(100f, 5f)))      // почти горизонталь
        assertEquals(Pt(0f, 100f), DrawModel.snap(Pt(0f, 0f), Pt(4f, 100f)))      // почти вертикаль
        assertEquals(Pt(100f, 60f), DrawModel.snap(Pt(0f, 0f), Pt(100f, 60f)))    // наклон — как есть
        val (a, b) = DrawModel.arrowHead(Pt(0f, 0f), Pt(100f, 0f), 10f)
        assertTrue(a.x < 100f && b.x < 100f && a.y * b.y < 0)
        assertEquals(listOf(0f, 0f, 10f, 5f), DrawModel.box(Pt(10f, 0f), Pt(0f, 5f)).toList())
        assertEquals(3, DrawModel.thin(listOf(Pt(0f, 0f), Pt(0.1f, 0f), Pt(5f, 0f), Pt(5.1f, 0f)), 1f).size)
        assertEquals(5, DrawModel.midpoints(listOf(Pt(0f, 0f), Pt(2f, 0f), Pt(4f, 0f), Pt(6f, 0f))).size)
        val items = listOf(line(0f), Item(Tool.TEXT, 0, 20f, 255, listOf(Pt(100f, 100f)), text = "abc"))
        assertEquals(1, DrawModel.textAt(items, Pt(105f, 95f), 10f))
        assertNull(DrawModel.textAt(items, Pt(300f, 300f), 10f))
    }

    @Test fun colors() {
        assertEquals(0xFFFF0000.toInt(), DrawModel.hsv(0f, 1f, 1f))
        assertEquals(0xFF00FF00.toInt(), DrawModel.hsv(120f, 1f, 1f))
        assertEquals(0xFFFFFFFF.toInt(), DrawModel.hsv(0f, 0f, 1f))
        assertEquals(16, DrawModel.palette.size)
        assertTrue(DrawModel.lightBackground("white")); assertTrue(DrawModel.lightBackground("#F0F0F0"))
        assertFalse(DrawModel.lightBackground("dark")); assertFalse(DrawModel.lightBackground("#101010"))
        assertNotNull(DrawModel.backgrounds.firstOrNull { it.first == "grid" })
    }
}

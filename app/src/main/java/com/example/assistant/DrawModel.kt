package com.example.assistant

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Рисунок как набор элементов (вектор): линии от руки, маркер, прямая, стрелка, прямоугольник, овал, текст, ластик.
 * Отмена и повтор без ограничений, сохранение в JSON, масштаб и сдвиг холста. Чистый Kotlin, проверяется тестами;
 * рисует его DrawActivity.
 */
object DrawModel {

    enum class Tool(val title: String, val icon: String) {
        PEN("Кисть", "✏️"), MARKER("Маркер", "🖍"), LINE("Линия", "╱"), ARROW("Стрелка", "➚"),
        RECT("Прямоуг.", "▭"), ELLIPSE("Овал", "◯"), TEXT("Текст", "Т"), ERASER("Ластик", "🧽");

        val isShape get() = this == LINE || this == ARROW || this == RECT || this == ELLIPSE
    }

    data class Pt(val x: Float, val y: Float)

    /** Элемент рисунка. width — толщина в единицах холста; alpha 0–255; fill — заливка фигуры. */
    data class Item(
        val tool: Tool,
        val color: Int,
        val width: Float,
        val alpha: Int = 255,
        val points: List<Pt>,
        val text: String = "",
        val fill: Boolean = false
    )

    /** Фоны: тёмный, белый, клетка, линейка, свой цвет «#RRGGBB», фото «photo:<путь>». */
    val backgrounds = listOf("dark" to "Тёмный", "white" to "Белый", "grid" to "Клетка", "lines" to "Линейка")

    /** 16 цветов палитры. */
    val palette = listOf(
        0xFFFFFFFF, 0xFF000000, 0xFF8E8E9A, 0xFF5B3A29,
        0xFFFF5A5F, 0xFFFF9F1C, 0xFFFFD166, 0xFFB5E550,
        0xFF2EC4B6, 0xFF3A86FF, 0xFF4361EE, 0xFF7C4DFF,
        0xFFE76F9A, 0xFFFF70A6, 0xFF06D6A0, 0xFF118AB2
    ).map { it.toInt() }

    /** Документ со своей историей правок. */
    class Doc(items: List<Item> = emptyList(), var bg: String = "dark") {
        var items: List<Item> = items
            private set
        private val undoStack = ArrayList<List<Item>>()
        private val redoStack = ArrayList<List<Item>>()

        val canUndo get() = undoStack.isNotEmpty()
        val canRedo get() = redoStack.isNotEmpty()
        val isEmpty get() = items.isEmpty()

        private fun change(newItems: List<Item>) {
            undoStack += items
            if (undoStack.size > 500) undoStack.removeAt(0)
            redoStack.clear()
            items = newItems
        }

        fun add(item: Item) = change(items + item)
        fun clear() { if (items.isNotEmpty()) change(emptyList()) }
        fun replace(index: Int, item: Item) { if (index in items.indices) change(items.toMutableList().also { it[index] = item }) }
        fun remove(index: Int) { if (index in items.indices) change(items.toMutableList().also { it.removeAt(index) }) }

        fun undo(): Boolean {
            val prev = undoStack.removeLastOrNull() ?: return false
            redoStack += items
            items = prev
            return true
        }

        fun redo(): Boolean {
            val next = redoStack.removeLastOrNull() ?: return false
            undoStack += items
            items = next
            return true
        }
    }

    // ---------------------------------------------------------------- геометрия

    /** Масштаб и сдвиг холста: экран = холст × scale + (tx, ty). */
    data class View(val scale: Float = 1f, val tx: Float = 0f, val ty: Float = 0f) {
        fun toDoc(x: Float, y: Float) = Pt((x - tx) / scale, (y - ty) / scale)
        fun toScreen(p: Pt) = Pt(p.x * scale + tx, p.y * scale + ty)

        /** Щипок: масштаб вокруг точки (fx, fy) экрана, в пределах 0,3–8. */
        fun zoom(factor: Float, fx: Float, fy: Float): View {
            val s = (scale * factor).coerceIn(0.3f, 8f)
            val k = s / scale
            return View(s, fx - (fx - tx) * k, fy - (fy - ty) * k)
        }

        fun pan(dx: Float, dy: Float) = copy(tx = tx + dx, ty = ty + dy)
    }

    /** Точки для гладкой линии: середины соседних отрезков (рисуются квадратичными кривыми). */
    fun midpoints(points: List<Pt>): List<Pt> =
        if (points.size < 3) points else listOf(points.first()) + points.zipWithNext { a, b -> Pt((a.x + b.x) / 2, (a.y + b.y) / 2) } + points.last()

    /** Прореживание: точки ближе minDist к предыдущей выбрасываем (палец дрожит, файл меньше). */
    fun thin(points: List<Pt>, minDist: Float): List<Pt> {
        if (points.size < 3) return points
        val out = ArrayList<Pt>(); out += points.first()
        for (p in points.drop(1).dropLast(1)) if (hypot(p.x - out.last().x, p.y - out.last().y) >= minDist) out += p
        out += points.last()
        return out
    }

    /** Два конца «усиков» стрелки на конце to. */
    fun arrowHead(from: Pt, to: Pt, size: Float): Pair<Pt, Pt> {
        val a = atan2((to.y - from.y).toDouble(), (to.x - from.x).toDouble())
        val spread = Math.toRadians(28.0)
        fun p(angle: Double) = Pt((to.x - size * cos(angle)).toFloat(), (to.y - size * sin(angle)).toFloat())
        return p(a - spread) to p(a + spread)
    }

    /** Прямоугольник фигуры по двум точкам: left, top, right, bottom. */
    fun box(a: Pt, b: Pt) = floatArrayOf(min(a.x, b.x), min(a.y, b.y), max(a.x, b.x), max(a.y, b.y))

    /** Удержание Shift на телефоне не нажмёшь: почти горизонтальная/вертикальная линия выпрямляется (в пределах 6°). */
    fun snap(from: Pt, to: Pt): Pt {
        val dx = to.x - from.x; val dy = to.y - from.y
        val ang = Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).let { (it + 360) % 180 }
        return when {
            ang < 6 || ang > 174 -> Pt(to.x, from.y)
            ang in 84.0..96.0 -> Pt(from.x, to.y)
            else -> to
        }
    }

    /** Расстояние от точки до элемента (для выбора текста пальцем). */
    fun distance(item: Item, p: Pt): Float {
        if (item.points.isEmpty()) return Float.MAX_VALUE
        if (item.tool == Tool.TEXT) {
            val o = item.points.first()
            val w = item.text.length * item.width * 0.55f; val h = item.width
            val inside = p.x in o.x..(o.x + w) && p.y in (o.y - h)..o.y
            return if (inside) 0f else hypot(p.x - o.x, p.y - o.y)
        }
        return item.points.minOf { hypot(p.x - it.x, p.y - it.y) }
    }

    /** Индекс ближайшего текста не дальше radius. */
    fun textAt(items: List<Item>, p: Pt, radius: Float): Int? =
        items.indices.filter { items[it].tool == Tool.TEXT }.minByOrNull { distance(items[it], p) }?.takeIf { distance(items[it], p) <= radius }

    /** Границы всех элементов (для «по размеру экрана» и экспорта): left, top, right, bottom; null — пусто. */
    fun bounds(items: List<Item>): FloatArray? {
        val pts = items.filter { it.tool != Tool.ERASER }.flatMap { i ->
            if (i.tool == Tool.TEXT) i.points.take(1).flatMap { o -> listOf(Pt(o.x, o.y - i.width), Pt(o.x + i.text.length * i.width * 0.55f, o.y)) } else i.points
        }
        if (pts.isEmpty()) return null
        return floatArrayOf(pts.minOf { it.x }, pts.minOf { it.y }, pts.maxOf { it.x }, pts.maxOf { it.y })
    }

    /** Вид, при котором весь рисунок помещается в w×h с полями. */
    fun fit(items: List<Item>, w: Float, h: Float, margin: Float = 24f): View {
        val b = bounds(items) ?: return View()
        val bw = max(1f, b[2] - b[0]); val bh = max(1f, b[3] - b[1])
        val s = min((w - 2 * margin) / bw, (h - 2 * margin) / bh).coerceIn(0.3f, 8f)
        return View(s, (w - bw * s) / 2 - b[0] * s, (h - bh * s) / 2 - b[1] * s)
    }

    // ---------------------------------------------------------------- сохранение

    fun toJson(doc: Doc): String {
        val arr = JSONArray()
        doc.items.forEach { i ->
            val pts = JSONArray(); i.points.forEach { pts.put(Math.round(it.x * 10) / 10.0).put(Math.round(it.y * 10) / 10.0) }
            arr.put(JSONObject().put("t", i.tool.name).put("c", i.color).put("w", i.width.toDouble()).put("a", i.alpha).put("p", pts)
                .apply { if (i.text.isNotEmpty()) put("s", i.text); if (i.fill) put("f", true) })
        }
        return JSONObject().put("v", 1).put("bg", doc.bg).put("items", arr).toString()
    }

    fun fromJson(json: String): Doc? = try {
        val o = JSONObject(json)
        val arr = o.optJSONArray("items") ?: JSONArray()
        val items = (0 until arr.length()).mapNotNull { k ->
            val i = arr.optJSONObject(k) ?: return@mapNotNull null
            val tool = try { Tool.valueOf(i.optString("t")) } catch (_: Exception) { return@mapNotNull null }
            val p = i.optJSONArray("p") ?: JSONArray()
            val pts = (0 until p.length() / 2).map { Pt(p.optDouble(it * 2).toFloat(), p.optDouble(it * 2 + 1).toFloat()) }
            Item(tool, i.optInt("c"), i.optDouble("w", 6.0).toFloat(), i.optInt("a", 255), pts, i.optString("s"), i.optBoolean("f"))
        }
        Doc(items, o.optString("bg", "dark"))
    } catch (_: Exception) { null }

    // ---------------------------------------------------------------- цвет

    /** Цвет из оттенка (0–360), насыщенности и яркости (0–1). */
    fun hsv(h: Float, s: Float, v: Float): Int {
        val c = v * s
        val x = c * (1 - kotlin.math.abs((h / 60f) % 2 - 1))
        val m = v - c
        val (r, g, b) = when ((h / 60f).toInt().coerceIn(0, 5)) {
            0 -> Triple(c, x, 0f); 1 -> Triple(x, c, 0f); 2 -> Triple(0f, c, x)
            3 -> Triple(0f, x, c); 4 -> Triple(x, 0f, c); else -> Triple(c, 0f, x)
        }
        fun ch(f: Float) = ((f + m) * 255).toInt().coerceIn(0, 255)
        return (0xFF shl 24) or (ch(r) shl 16) or (ch(g) shl 8) or ch(b)
    }

    /** Светлый фон — для подписи и «ластика» нужен тёмный цвет по умолчанию. */
    fun lightBackground(bg: String): Boolean = bg == "white" || bg == "grid" || bg == "lines" ||
        bg.startsWith("#") && bg.length == 7 && bg.substring(1).toIntOrNull(16)?.let { c -> ((c shr 16 and 255) * 299 + (c shr 8 and 255) * 587 + (c and 255) * 114) / 1000 > 150 } == true
}

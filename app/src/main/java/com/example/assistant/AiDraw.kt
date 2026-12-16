package com.example.assistant

import org.json.JSONArray
import org.json.JSONObject

/**
 * «Нарисуй кота»: рисунок появляется на холсте рисовалки готовыми штрихами, его можно дорисовать и раскрасить.
 * С интернетом рисует модель (штрихи в JSON), без интернета — встроенные картинки. Чистая логика, есть тесты.
 */
object AiDraw {

    /** Не про картинку, а про схему, график, доску: это делают другие части. */
    private val notPicture = Regex("^(схем|график|диаграмм|таблиц|блок|карт[уыа] мыслей|чертеж|чертёж|на доске|план|формул|граф|мне график|кривую|функци|путь|маршрут)")
    private val re = Regex("^(?:нарисуй|нарисуйте|изобрази|набросай)\\s+(?:мне\\s+|нам\\s+)?(?:пожалуйста\\s+)?(?:на холсте\\s+|в рисовалке\\s+)?(?:картинку\\s+|рисунок\\s+)?(.+)$", RegexOption.IGNORE_CASE)

    fun subject(text: String): String? {
        val t = text.trim().trimEnd('.', '!', '?')
        val m = re.find(t) ?: return null
        val s = m.groupValues[1].trim()
        if (s.isEmpty() || s.length > 80 || notPicture.containsMatchIn(s.lowercase())) return null
        if (s.contains(':')) return null  // «нарисуй схему: …» и подобные развёрнутые задания
        return s
    }

    const val PROMPT = "Ты рисуешь простую понятную картинку на холсте 1000×1000 (x вправо, y вниз) для детской рисовалки. " +
        "Ответь ТОЛЬКО JSON без пояснений: {\"bg\":\"white\",\"items\":[...]}. Элементы: " +
        "{\"t\":\"pen\",\"c\":\"#RRGGBB\",\"w\":8,\"p\":[x1,y1,x2,y2,...]} — линия через точки (контуры, усы, хвост; 3–40 точек); " +
        "{\"t\":\"ellipse\",\"c\":\"#RRGGBB\",\"w\":8,\"f\":true,\"p\":[x1,y1,x2,y2]} — овал в прямоугольнике (f — залить); " +
        "{\"t\":\"rect\",...} — прямоугольник так же; {\"t\":\"line\",\"c\":..,\"w\":..,\"p\":[x1,y1,x2,y2]}. " +
        "Рисуй крупно по центру, 8–40 элементов, сначала заливки фона и крупные части, потом контуры и детали. Узнаваемо, мило, яркими цветами."

    private fun color(s: String): Int? = try {
        val h = s.trim().removePrefix("#")
        if (h.length == 6) (0xFF000000 or h.toLong(16)).toInt() else null
    } catch (_: Exception) { null }

    /** Разобрать ответ модели (допускает текст вокруг JSON). */
    fun parse(answer: String): DrawModel.Doc? = try {
        val start = answer.indexOf('{'); val end = answer.lastIndexOf('}')
        if (start < 0 || end <= start) null else {
            val o = JSONObject(answer.substring(start, end + 1))
            val arr = o.optJSONArray("items") ?: JSONArray()
            val items = (0 until minOf(arr.length(), 200)).mapNotNull { k ->
                val i = arr.optJSONObject(k) ?: return@mapNotNull null
                val tool = when (i.optString("t").lowercase()) {
                    "pen", "path", "poly", "polyline" -> DrawModel.Tool.PEN
                    "ellipse", "circle", "oval" -> DrawModel.Tool.ELLIPSE
                    "rect", "box" -> DrawModel.Tool.RECT
                    "line" -> DrawModel.Tool.LINE
                    else -> return@mapNotNull null
                }
                val p = i.optJSONArray("p") ?: return@mapNotNull null
                val pts = (0 until p.length() / 2).map { DrawModel.Pt(p.optDouble(it * 2).toFloat().coerceIn(-200f, 1200f), p.optDouble(it * 2 + 1).toFloat().coerceIn(-200f, 1200f)) }
                if (pts.size < 2) return@mapNotNull null
                DrawModel.Item(tool, color(i.optString("c")) ?: 0xFF000000.toInt(), i.optDouble("w", 8.0).toFloat().coerceIn(1f, 60f), 255, pts, fill = i.optBoolean("f"))
            }
            if (items.isEmpty()) null else DrawModel.Doc(items, o.optString("bg", "white").takeIf { it in setOf("white", "dark", "grid", "lines") } ?: "white")
        }
    } catch (_: Exception) { null }

    // ---------------------------------------------------------------- без интернета

    private val black = 0xFF222222.toInt()
    private fun pt(x: Number, y: Number) = DrawModel.Pt(x.toFloat(), y.toFloat())
    private fun oval(c: Long, x1: Int, y1: Int, x2: Int, y2: Int, fill: Boolean = true, w: Float = 8f) =
        DrawModel.Item(DrawModel.Tool.ELLIPSE, c.toInt(), w, 255, listOf(pt(x1, y1), pt(x2, y2)), fill = fill)
    private fun box(c: Long, x1: Int, y1: Int, x2: Int, y2: Int, fill: Boolean = true) =
        DrawModel.Item(DrawModel.Tool.RECT, c.toInt(), 8f, 255, listOf(pt(x1, y1), pt(x2, y2)), fill = fill)
    private fun pen(c: Long, w: Float, vararg xy: Int) =
        DrawModel.Item(DrawModel.Tool.PEN, c.toInt(), w, 255, xy.toList().chunked(2).map { pt(it[0], it[1]) })
    private fun outline(i: DrawModel.Item) = i.copy(color = black, fill = false, width = 7f)

    private fun cat(): List<DrawModel.Item> {
        val fur = 0xFFFF9F1C
        val body = oval(fur, 330, 480, 690, 880); val head = oval(fur, 340, 220, 660, 520)
        return listOf(
            pen(fur, 28f, 680, 800, 790, 760, 830, 640, 800, 560),  // хвост
            body, outline(body),
            pen(fur, 8f, 370, 300, 380, 150, 470, 240), pen(fur, 8f, 530, 240, 620, 150, 630, 300),
            DrawModel.Item(DrawModel.Tool.PEN, fur.toInt(), 30f, 255, listOf(pt(390, 290), pt(395, 200), pt(450, 250))),
            DrawModel.Item(DrawModel.Tool.PEN, fur.toInt(), 30f, 255, listOf(pt(550, 250), pt(605, 200), pt(610, 290))),
            head, outline(head),
            pen(black.toLong(), 7f, 370, 300, 380, 150, 470, 240), pen(black.toLong(), 7f, 530, 240, 620, 150, 630, 300),
            oval(0xFF7BC67B, 410, 320, 470, 390), oval(0xFF7BC67B, 530, 320, 590, 390),
            oval(0xFF111111, 432, 330, 450, 385), oval(0xFF111111, 552, 330, 570, 385),
            oval(0xFFFF70A6, 482, 400, 518, 425),
            pen(black.toLong(), 6f, 500, 425, 500, 450, 470, 470), pen(black.toLong(), 6f, 500, 450, 530, 470),
            pen(black.toLong(), 4f, 440, 430, 330, 410), pen(black.toLong(), 4f, 440, 445, 330, 455),
            pen(black.toLong(), 4f, 560, 430, 670, 410), pen(black.toLong(), 4f, 560, 445, 670, 455),
            oval(fur, 390, 830, 470, 890), oval(fur, 550, 830, 630, 890)
        )
    }

    private fun house() = listOf(
        box(0xFF8ED081, 0, 820, 1000, 1000),
        box(0xFFFFD166, 250, 450, 750, 830), outline(box(0, 250, 450, 750, 830)),
        DrawModel.Item(DrawModel.Tool.PEN, 0xFFFF5A5F.toInt(), 14f, 255, listOf(pt(210, 470), pt(500, 220), pt(790, 470), pt(210, 470))),
        box(0xFF5B3A29, 450, 640, 560, 830), box(0xFF9ADCFF, 300, 520, 410, 620), box(0xFF9ADCFF, 590, 520, 700, 620),
        outline(box(0, 300, 520, 410, 620)), outline(box(0, 590, 520, 700, 620)),
        box(0xFF8E8E9A, 620, 260, 680, 380), oval(0xFFFFD166, 800, 80, 940, 220)
    )

    private fun sun(): List<DrawModel.Item> {
        val rays = (0 until 12).map { k ->
            val a = Math.toRadians(k * 30.0)
            pen(0xFFFF9F1C, 14f, (500 + 230 * Math.cos(a)).toInt(), (500 + 230 * Math.sin(a)).toInt(), (500 + 340 * Math.cos(a)).toInt(), (500 + 340 * Math.sin(a)).toInt())
        }
        return rays + listOf(oval(0xFFFFD166, 300, 300, 700, 700), oval(0xFF222222, 410, 430, 450, 480), oval(0xFF222222, 550, 430, 590, 480),
            pen(0xFF222222, 10f, 420, 570, 460, 610, 500, 625, 540, 610, 580, 570))
    }

    private fun tree() = listOf(box(0xFF8ED081, 0, 860, 1000, 1000), box(0xFF8B5A2B, 450, 560, 550, 880),
        oval(0xFF3FA34D, 250, 200, 750, 640), oval(0xFF52B95E, 330, 120, 670, 420), oval(0xFFFF5A5F, 380, 380, 430, 430), oval(0xFFFF5A5F, 570, 300, 620, 350), oval(0xFFFF5A5F, 520, 480, 570, 530))

    private fun flower(): List<DrawModel.Item> {
        val petals = (0 until 6).map { k ->
            val a = Math.toRadians(k * 60.0); val cx = (500 + 130 * Math.cos(a)).toInt(); val cy = (350 + 130 * Math.sin(a)).toInt()
            oval(0xFFFF70A6, cx - 90, cy - 90, cx + 90, cy + 90)
        }
        return listOf(pen(0xFF3FA34D, 18f, 500, 420, 500, 900), oval(0xFF52B95E, 500, 620, 680, 700), oval(0xFF52B95E, 320, 720, 500, 800)) + petals + oval(0xFFFFD166, 420, 270, 580, 430)
    }

    private fun heart() = listOf(DrawModel.Item(DrawModel.Tool.PEN, 0xFFFF5A5F.toInt(), 40f, 255,
        (0..60).map { k -> val t = k / 60.0 * 2 * Math.PI
            pt(500 + 22 * 16 * Math.pow(Math.sin(t), 3.0), 480 - 22 * (13 * Math.cos(t) - 5 * Math.cos(2 * t) - 2 * Math.cos(3 * t) - Math.cos(4 * t))) }))

    private fun smile() = listOf(oval(0xFFFFD166, 200, 200, 800, 800), outline(oval(0, 200, 200, 800, 800)),
        oval(0xFF222222, 370, 380, 430, 470), oval(0xFF222222, 570, 380, 630, 470), pen(0xFF222222, 14f, 340, 570, 420, 660, 500, 690, 580, 660, 660, 570))

    private val builtins: List<Pair<Regex, () -> List<DrawModel.Item>>> = listOf(
        Regex("^(кот|кош|котен|котик|кис)") to ::cat, Regex("^(дом|домик|избу|хату)") to ::house, Regex("^(солн)") to ::sun,
        Regex("^(дерев|елк|ёлк)") to ::tree, Regex("^(цвет|ромаш|розу|тюльпан)") to ::flower, Regex("^(сердц|сердеч|любов)") to ::heart,
        Regex("^(смайл|улыб|рожиц|лицо|колобк)") to ::smile
    )

    val builtinNames = "кота, дом, солнце, дерево, цветок, сердце, смайлик"

    fun builtin(subject: String): DrawModel.Doc? {
        val s = TextMatch.normalize(subject).removePrefix("мне ").removePrefix("красивого ").removePrefix("красивое ").removePrefix("красивый ").removePrefix("красивую ")
            .removePrefix("милого ").removePrefix("маленького ").removePrefix("большой ").removePrefix("большого ")
        val make = builtins.firstOrNull { it.first.containsMatchIn(s) }?.second ?: return null
        return DrawModel.Doc(make(), "white")
    }
}

package com.example.assistant

import org.json.JSONArray
import org.json.JSONObject

/**
 * Наглядные блоки в ответах: диаграммы, таблицы, деревья, списки, плитки статистики, шаги, план и рисунок фигурами.
 * Модель (или само приложение) пишет короткий JSON в блоке ```visual … ```, телефон рисует его сам (VisualView):
 * без интернета, без библиотек, мало токенов. Здесь только разбор JSON в модель — чистый Kotlin, покрыт тестами.
 */
sealed class Visual {
    abstract val title: String

    data class Series(val name: String, val values: List<Double>)

    /** Столбцы (kind = bar, hbar) или линии (line). */
    data class Chart(override val title: String, val kind: String, val labels: List<String>, val series: List<Series>, val unit: String) : Visual()
    /** Круговая (pie) или кольцо (donut). */
    data class Pie(override val title: String, val donut: Boolean, val slices: List<Pair<String, Double>>, val unit: String) : Visual()
    data class Table(override val title: String, val columns: List<String>, val rows: List<List<String>>) : Visual()
    data class Node(val text: String, val note: String = "", val children: List<Node> = emptyList())
    data class Tree(override val title: String, val root: List<Node>) : Visual()
    /** Карта мыслей: тема в центре, ветки лучами вокруг, у веток — свои веточки. */
    data class Mind(override val title: String, val root: Node) : Visual()
    /** Блок-схема: kind — start, end, step, decision (ромб), io (параллелограмм), note. */
    data class FlowNode(val id: String, val text: String, val kind: String = "step", val color: String = "")
    data class FlowEdge(val from: String, val to: String, val label: String = "")
    data class Flow(override val title: String, val nodes: List<FlowNode>, val edges: List<FlowEdge>) : Visual()
    data class Item(val text: String, val note: String = "", val icon: String = "", val color: String = "", val value: Double? = null, val done: Boolean? = null)
    /** list — список с метками; steps — пронумерованные шаги; check — план с галочками; timeline — время → событие; progress — полоски 0..100. */
    data class ItemList(override val title: String, val kind: String, val items: List<Item>) : Visual()
    data class Stat(val label: String, val value: String, val note: String = "", val color: String = "", val percent: Double? = null)
    data class Stats(override val title: String, val items: List<Stat>) : Visual()
    /** Параметр формулы с ползунком. */
    data class Param(val name: String, val value: Double, val min: Double, val max: Double, val step: Double)
    /** График формулы (до 4 функций) с ползунками параметров: «a*sin(b*x)», x от xMin до xMax. */
    data class Plot(override val title: String, val exprs: List<String>, val xMin: Double, val xMax: Double, val params: List<Param>) : Visual()
    /** Картинка по запросу (фото из Википедии) с подписью. */
    data class Picture(override val title: String, val query: String, val caption: String) : Visual()
    /** Рисунок фигурами в координатах w×h, как в Паскале: rect, circle, ellipse, line, arrow, text, poly. */
    /**
     * Фигура рисунка. n — координаты по типу фигуры, opt — необязательные числа (o, r, a1, a2, step, xmin…, from, to),
     * dash — «dash», «dot» или «center» (штрихпунктир осевой линии), step — на каком шаге объяснения фигура появляется
     * (0 — сразу), ax — координаты в системе последних осей (axes), expr — формула графика (plot).
     */
    data class Shape(
        val t: String, val n: List<Double>, val text: String = "", val fill: String = "", val stroke: String = "",
        val width: Double = 2.0, val size: Double = 14.0, val dash: String = "", val step: Int = 0,
        val opt: Map<String, Double> = emptyMap(), val ax: Boolean = false, val expr: String = "", val flag: Boolean = false
    )

    /**
     * Рисунок фигурами. style: «plain» — цветная карточка, «chalk» — мелом по школьной доске (белым по чёрному, от руки),
     * «blueprint» — технический чертёж (сетка, рамка, тонкие и основные линии). notes — пояснения к шагам: на шаге k
     * видны фигуры со step ≤ k, а в окне доски они дорисовываются по очереди.
     */
    data class Drawing(
        override val title: String, val w: Double, val h: Double, val shapes: List<Shape>, val background: String,
        val style: String = "plain", val notes: List<String> = emptyList()
    ) : Visual() {
        val steps: Int get() = maxOf(notes.size, shapes.maxOfOrNull { it.step } ?: 0)
    }
}

object VisualSpec {

    /** Языки блока кода, которые считаются наглядным блоком. */
    val langs = setOf("visual", "viz", "chart", "diagram", "graph", "table", "tree", "draw", "plan", "board", "blueprint")

    fun parse(json: String): Visual? = try {
        val o = JSONObject(json.trim().let { if (it.startsWith("{")) it else it.substring(it.indexOf('{')) })
        parse(o)
    } catch (e: Exception) { null }

    fun parse(o: JSONObject): Visual? {
        val type = o.optString("type", o.optString("kind", "")).lowercase().trim()
        val title = o.optString("title").take(120)
        return when (type) {
            "bar", "column", "columns", "hbar", "line", "area" -> chart(o, title, if (type == "column" || type == "columns") "bar" else if (type == "area") "line" else type)
            "pie", "donut", "ring" -> pie(o, title, type != "pie")
            "table" -> table(o, title)
            "tree", "hierarchy", "org" -> tree(o, title)
            "mind", "mindmap", "mind_map", "map", "карта" -> mind(o, title)
            "flow", "flowchart", "process", "algorithm", "блок-схема", "схема" -> flow(o, title)
            "list", "steps", "check", "checklist", "plan", "todo", "timeline", "progress" -> list(o, title, when (type) {
                "checklist", "plan", "todo" -> "check"; else -> type
            })
            "stats", "kpi", "cards", "tiles" -> stats(o, title)
            "plot", "function", "func", "fplot", "formula", "график" -> plot(o, title)
            "image", "photo", "img", "фото", "картинка" -> picture(o, title)
            "draw", "drawing", "canvas", "picture", "scheme" -> drawing(o, title)
            "board", "chalk", "доска" -> drawing(o, title, "chalk")
            "blueprint", "чертеж", "чертёж", "technical" -> drawing(o, title, "blueprint")
            else -> guess(o, title)
        }
    }

    private fun num(a: Any?, def: Double): Double = (a as? Number)?.toDouble() ?: (a as? String)?.replace(',', '.')?.toDoubleOrNull() ?: def

    /** График формулы: {"type":"plot","f":"a*sin(b*x)","x":[-10,10],"params":{"a":[1,0,5],"b":{"value":1,"min":0.1,"max":4}}}. */
    private fun plot(o: JSONObject, title: String): Visual? {
        val exprs = ArrayList<String>()
        listOf("f", "expr", "y", "formula").forEach { k -> o.optString(k).takeIf { it.isNotBlank() }?.let { exprs += it } }
        (o.optJSONArray("fs") ?: o.optJSONArray("functions") ?: o.optJSONArray("exprs"))?.let { a -> for (i in 0 until a.length()) a.optString(i).takeIf { it.isNotBlank() }?.let { exprs += it } }
        val fs = exprs.map { it.trim().removePrefix("y=").removePrefix("y =").trim() }.distinct().take(4)
        if (fs.isEmpty()) return null
        val xr = o.optJSONArray("x") ?: o.optJSONArray("range")
        var xMin = num(xr?.opt(0) ?: o.opt("xmin") ?: o.opt("xMin"), -10.0); var xMax = num(xr?.opt(1) ?: o.opt("xmax") ?: o.opt("xMax"), 10.0)
        if (xMax <= xMin) { xMin = -10.0; xMax = 10.0 }
        val params = ArrayList<Visual.Param>()
        val po = o.optJSONObject("params")
        po?.keys()?.forEach { name ->
            val v = po.opt(name)
            params += when (v) {
                is JSONArray -> Visual.Param(name, num(v.opt(0), 1.0), num(v.opt(1), -5.0), num(v.opt(2), 5.0), num(v.opt(3), 0.0))
                is JSONObject -> Visual.Param(name, num(v.opt("value"), 1.0), num(v.opt("min"), -5.0), num(v.opt("max"), 5.0), num(v.opt("step"), 0.0))
                else -> Visual.Param(name, num(v, 1.0), -5.0, 5.0, 0.0)
            }
        }
        o.optJSONArray("params")?.let { a -> for (i in 0 until a.length()) a.optJSONObject(i)?.let { p ->
            params += Visual.Param(p.optString("name"), p.optDouble("value", 1.0), p.optDouble("min", -5.0), p.optDouble("max", 5.0), p.optDouble("step", 0.0))
        } }
        // Буквы в формуле, которым не дали значение, — тоже ползунки (кроме x)
        val known = params.map { it.name }.toSet()
        fs.flatMap { Expr.variables(it) }.distinct().filter { it != "x" && it !in known && it.length == 1 }.forEach { params += Visual.Param(it, 1.0, -5.0, 5.0, 0.0) }
        val fixed = params.filter { it.name.isNotBlank() }.map { p ->
            val lo = minOf(p.min, p.max); val hi = maxOf(p.min, p.max).let { if (it == lo) lo + 1 else it }
            p.copy(min = lo, max = hi, value = p.value.coerceIn(lo, hi))
        }.distinctBy { it.name }.take(5)
        return Visual.Plot(title, fs, xMin, xMax, fixed)
    }

    /** Картинка: {"type":"image","query":"Эйфелева башня","caption":"…"}. */
    private fun picture(o: JSONObject, title: String): Visual? {
        val q = o.optString("query", o.optString("q", o.optString("search", title))).trim()
        if (q.isBlank()) return null
        return Visual.Picture(title.ifBlank { q }, q.take(100), o.optString("caption", o.optString("text")).take(300))
    }

    fun plotJson(title: String, f: String, xMin: Double = -10.0, xMax: Double = 10.0): JSONObject =
        JSONObject().put("type", "plot").put("title", title).put("f", f).put("x", JSONArray().put(xMin).put(xMax))

    fun pictureJson(query: String, caption: String = ""): JSONObject =
        JSONObject().put("type", "image").put("title", query).put("query", query).put("caption", caption)

    /** Модель забыла type: угадываем по полям. */
    private fun guess(o: JSONObject, title: String): Visual? = when {
        o.has("columns") && o.has("rows") -> table(o, title)
        o.has("shapes") || o.has("steps") && o.optJSONArray("steps")?.optJSONObject(0)?.has("shapes") == true -> drawing(o, title)
        o.has("nodes") && o.has("edges") -> flow(o, title)
        o.has("root") || o.has("children") -> tree(o, title)
        o.has("series") || o.has("labels") -> chart(o, title, "bar")
        o.has("data") -> pie(o, title, true)
        o.has("items") -> list(o, title, "list")
        else -> null
    }

    private fun num(v: Any?): Double? = when (v) {
        is Number -> v.toDouble()
        is String -> v.replace(" ", "").replace(',', '.').replace(Regex("[^0-9.\\-]"), "").toDoubleOrNull()
        else -> null
    }

    /** {"A":1,"B":2} или [{"label":"A","value":1}] или [["A",1]] → пары. */
    private fun pairs(v: Any?): List<Pair<String, Double>> = when (v) {
        is JSONObject -> v.keys().asSequence().mapNotNull { k -> num(v.opt(k))?.let { k to it } }.toList()
        is JSONArray -> (0 until v.length()).mapNotNull { i ->
            when (val e = v.opt(i)) {
                is JSONObject -> {
                    val label = e.optString("label", e.optString("name", e.optString("text", "")))
                    num(e.opt("value") ?: e.opt("v") ?: e.opt("count"))?.let { label to it }
                }
                is JSONArray -> num(e.opt(1))?.let { e.optString(0) to it }
                else -> null
            }
        }
        else -> emptyList()
    }

    private fun strings(a: JSONArray?): List<String> = if (a == null) emptyList() else (0 until a.length()).map { a.opt(it)?.toString().orEmpty() }

    private fun chart(o: JSONObject, title: String, kind: String): Visual? {
        val unit = o.optString("unit")
        val seriesArr = o.optJSONArray("series")
        if (seriesArr != null && seriesArr.length() > 0) {
            val labels = strings(o.optJSONArray("labels"))
            val series = (0 until seriesArr.length()).mapNotNull { i ->
                val s = seriesArr.optJSONObject(i) ?: return@mapNotNull null
                val values = s.optJSONArray("values") ?: s.optJSONArray("data") ?: return@mapNotNull null
                Visual.Series(s.optString("name", ""), (0 until values.length()).map { num(values.opt(it)) ?: 0.0 })
            }.take(6)
            if (series.isEmpty()) return null
            val n = maxOf(labels.size, series.maxOf { it.values.size })
            return Visual.Chart(title, kind, (0 until n).map { labels.getOrElse(it) { "${it + 1}" } }.take(40), series.map { it.copy(values = it.values.take(40)) }, unit)
        }
        val values = o.optJSONArray("values")
        if (values != null) {
            val labels = strings(o.optJSONArray("labels"))
            val vals = (0 until values.length()).map { num(values.opt(it)) ?: 0.0 }.take(40)
            return Visual.Chart(title, kind, vals.indices.map { labels.getOrElse(it) { "${it + 1}" } }, listOf(Visual.Series("", vals)), unit)
        }
        val p = pairs(o.opt("data") ?: o.opt("items")).take(40)
        if (p.isEmpty()) return null
        return Visual.Chart(title, kind, p.map { it.first }, listOf(Visual.Series("", p.map { it.second })), unit)
    }

    private fun pie(o: JSONObject, title: String, donut: Boolean): Visual? {
        val p = pairs(o.opt("data") ?: o.opt("items") ?: o.opt("slices")).filter { it.second > 0 }
        if (p.isEmpty()) return null
        // Больше 8 кусков не читается: мелкие объединяем в «Остальное»
        val sorted = p.sortedByDescending { it.second }
        val slices = if (sorted.size <= 8) sorted else sorted.take(7) + ("Остальное" to sorted.drop(7).sumOf { it.second })
        return Visual.Pie(title, donut, slices, o.optString("unit"))
    }

    private fun table(o: JSONObject, title: String): Visual? {
        val rowsArr = o.optJSONArray("rows") ?: return null
        var columns = strings(o.optJSONArray("columns") ?: o.optJSONArray("headers"))
        val rows = (0 until rowsArr.length()).mapNotNull { i ->
            when (val r = rowsArr.opt(i)) {
                is JSONArray -> strings(r)
                is JSONObject -> {
                    if (columns.isEmpty()) columns = r.keys().asSequence().toList()
                    columns.map { r.opt(it)?.toString().orEmpty() }
                }
                else -> null
            }
        }.take(60)
        if (rows.isEmpty()) return null
        val width = maxOf(columns.size, rows.maxOf { it.size }).coerceAtMost(8)
        return Visual.Table(title, (0 until width).map { columns.getOrElse(it) { "" } },
            rows.map { r -> (0 until width).map { r.getOrElse(it) { "" }.take(200) } })
    }

    private fun node(v: Any?, depth: Int): Visual.Node? {
        if (depth > 6) return null
        return when (v) {
            is String -> Visual.Node(v.take(120))
            is JSONObject -> {
                val text = v.optString("text", v.optString("name", v.optString("label", "")))
                val kids = v.optJSONArray("children") ?: v.optJSONArray("items")
                Visual.Node(text.take(120), v.optString("note").take(120),
                    if (kids == null) emptyList() else (0 until kids.length()).mapNotNull { node(kids.opt(it), depth + 1) }.take(20))
            }
            else -> null
        }
    }

    private fun tree(o: JSONObject, title: String): Visual? {
        val roots = when (val r = o.opt("root") ?: o.opt("items") ?: o.opt("children")) {
            is JSONArray -> (0 until r.length()).mapNotNull { node(r.opt(it), 0) }
            null -> listOfNotNull(node(o, 0))
            else -> listOfNotNull(node(r, 0))
        }
        if (roots.isEmpty()) return null
        return Visual.Tree(title, roots)
    }

    private fun mind(o: JSONObject, title: String): Visual? {
        val t = tree(o, title) as? Visual.Tree ?: return null
        val root = if (t.root.size == 1) t.root[0] else Visual.Node(title.ifBlank { "Тема" }, "", t.root)
        if (root.children.isEmpty()) return t
        return Visual.Mind(title, root.copy(children = root.children.take(10)))
    }

    private fun flow(o: JSONObject, title: String): Visual? {
        val nodes = ArrayList<Visual.FlowNode>()
        val edges = ArrayList<Visual.FlowEdge>()
        o.optJSONArray("nodes")?.let { a ->
            for (i in 0 until a.length()) {
                when (val n = a.opt(i)) {
                    is JSONObject -> {
                        val text = n.optString("text", n.optString("label", n.optString("name", ""))).take(100)
                        val id = n.optString("id", "n$i").ifBlank { "n$i" }
                        nodes += Visual.FlowNode(id, text.ifBlank { id }, flowKind(n.optString("kind", n.optString("type", n.optString("shape", "step")))), n.optString("color"))
                    }
                    is String -> nodes += Visual.FlowNode("n$i", n.take(100))
                }
            }
        }
        // Просто шаги по порядку: ["Старт", "Шаг", "Конец"]
        if (nodes.isEmpty()) o.optJSONArray("steps")?.let { a ->
            for (i in 0 until a.length()) {
                val v = a.opt(i)
                val text = if (v is JSONObject) v.optString("text", v.optString("label")) else v?.toString().orEmpty()
                if (text.isNotBlank()) nodes += Visual.FlowNode("n$i", text.take(100), if (v is JSONObject) flowKind(v.optString("kind", "step")) else "step")
            }
            for (i in 0 until nodes.size - 1) edges += Visual.FlowEdge(nodes[i].id, nodes[i + 1].id)
        }
        if (nodes.isEmpty()) return null
        val ids = nodes.map { it.id }.toSet()
        o.optJSONArray("edges")?.let { a ->
            for (i in 0 until a.length()) {
                when (val e = a.opt(i)) {
                    is JSONObject -> edges += Visual.FlowEdge(e.optString("from", e.optString("a")), e.optString("to", e.optString("b")), e.optString("label", e.optString("text")).take(30))
                    is JSONArray -> edges += Visual.FlowEdge(e.optString(0), e.optString(1), e.optString(2, "").take(30))
                    is String -> {
                        // «a>b», «a->b:да»
                        val m = Regex("^\\s*(.+?)\\s*-?>\\s*([^:]+?)\\s*(?::\\s*(.*))?$").find(e)
                        if (m != null) edges += Visual.FlowEdge(m.groupValues[1], m.groupValues[2], m.groupValues[3].take(30))
                    }
                }
            }
        }
        val good = edges.filter { it.from in ids && it.to in ids && it.from != it.to }.distinct().take(60)
        // Узлы без связей, но заданные списком: соединяем по порядку, чтобы схема не рассыпалась
        val linked = if (good.isEmpty() && nodes.size > 1) (0 until nodes.size - 1).map { Visual.FlowEdge(nodes[it].id, nodes[it + 1].id) } else good
        return Visual.Flow(title, nodes.take(30), linked)
    }

    private fun flowKind(k: String): String = when (k.lowercase()) {
        "start", "begin", "начало", "старт" -> "start"
        "end", "stop", "finish", "конец", "финиш" -> "end"
        "decision", "if", "condition", "question", "diamond", "условие", "ромб" -> "decision"
        "io", "input", "output", "data", "ввод", "вывод" -> "io"
        "note", "comment" -> "note"
        else -> "step"
    }

    /**
     * Уровни блок-схемы сверху вниз: уровень узла — длина самого длинного пути к нему от начала (обратные
     * связи — циклы — не учитываются). Узлы одного уровня стоят в одной строке. Чистая логика, есть тесты.
     */
    fun flowLevels(f: Visual.Flow): Map<String, Int> {
        val order = f.nodes.mapIndexed { i, n -> n.id to i }.toMap()
        // Ребро «назад» (к узлу раньше по списку) считаем циклом и для уровней не используем
        val forward = f.edges.filter { (order[it.to] ?: 0) > (order[it.from] ?: 0) }
        val level = HashMap<String, Int>()
        f.nodes.forEach { level[it.id] = 0 }
        repeat(f.nodes.size) {
            var changed = false
            for (e in forward) {
                val want = (level[e.from] ?: 0) + 1
                if ((level[e.to] ?: 0) < want) { level[e.to] = want; changed = true }
            }
            if (!changed) return level
        }
        return level
    }

    private fun list(o: JSONObject, title: String, kind: String): Visual? {
        val arr = o.optJSONArray("items") ?: o.optJSONArray("steps") ?: return null
        val items = (0 until arr.length()).mapNotNull { i ->
            when (val e = arr.opt(i)) {
                is String -> Visual.Item(e.take(200))
                is JSONObject -> {
                    val text = e.optString("text", e.optString("label", e.optString("title", "")))
                    val done = when {
                        e.has("done") -> e.optBoolean("done")
                        e.has("status") -> e.optString("status").lowercase() in setOf("done", "completed", "готово", "сделано")
                        else -> null
                    }
                    Visual.Item(text.take(200), e.optString("note", e.optString("time", "")).take(120), e.optString("icon").take(4),
                        e.optString("color"), num(e.opt("value") ?: e.opt("percent")), done)
                }
                else -> null
            }
        }.take(40)
        if (items.isEmpty()) return null
        return Visual.ItemList(title, kind, items)
    }

    private fun stats(o: JSONObject, title: String): Visual? {
        val arr = o.optJSONArray("items") ?: return null
        val items = (0 until arr.length()).mapNotNull { i ->
            val e = arr.optJSONObject(i) ?: return@mapNotNull null
            Visual.Stat(e.optString("label").take(40), e.opt("value")?.toString().orEmpty().take(24), e.optString("note").take(60),
                e.optString("color"), num(e.opt("percent")))
        }.take(12)
        if (items.isEmpty()) return null
        return Visual.Stats(title, items)
    }

    private val optKeys = listOf("o", "r", "a1", "a2", "step", "xmin", "xmax", "ymin", "ymax", "from", "to", "gap", "angle")

    private fun shape(s: JSONObject, stepDefault: Int): Visual.Shape? {
        val t = s.optString("t", s.optString("type", "")).lowercase().let { aliases[it] ?: it }
        fun d(k: String, alt: String? = null) = s.optDouble(k, if (alt != null) s.optDouble(alt, 0.0) else 0.0)
        fun pts(): List<Double>? = s.optJSONArray("pts")?.let { p ->
            (0 until p.length()).flatMap { i ->
                // и плоский список [x,y,x,y], и пары [[x,y],[x,y]]
                val e = p.opt(i)
                if (e is JSONArray) listOf(e.optDouble(0, 0.0), e.optDouble(1, 0.0)) else listOf(p.optDouble(i, 0.0))
            }
        }
        val n: List<Double> = when (t) {
            "rect", "ellipse", "grid", "axes" -> listOf(d("x"), d("y"), d("w"), d("h"))
            "circle" -> listOf(d("x", "cx"), d("y", "cy"), d("r"))
            "arc" -> listOf(d("x", "cx"), d("y", "cy"), d("r"), d("a1"), d("a2", "a"))
            "line", "arrow", "dim", "darrow" -> listOf(d("x1"), d("y1"), d("x2"), d("y2"))
            "text", "point" -> listOf(d("x"), d("y"))
            "angle" -> listOf(d("x"), d("y"), d("x1"), d("y1"), d("x2"), d("y2"))
            "poly", "path", "hatch", "curve" -> pts()?.takeIf { it.size >= 4 } ?: return null
            "plot" -> emptyList()
            else -> return null
        }
        val opt = optKeys.filter { s.has(it) && !s.isNull(it) }.associateWith { s.optDouble(it, 0.0) }.filterValues { !it.isNaN() }
        val dash = when (val v = s.opt("dash")) {
            is Boolean -> if (v) "dash" else ""
            is String -> v.lowercase()
            else -> if (s.optBoolean("dashed")) "dash" else ""
        }
        val label = s.optString("s", s.optString("text", s.optString("label", ""))).take(120)
        return Visual.Shape(
            t, n, label, s.optString("fill"), s.optString("stroke", s.optString("color")),
            s.optDouble("width", if (s.optBoolean("thin")) 1.0 else 2.0), s.optDouble("size", 14.0), dash,
            s.optInt("step", stepDefault).coerceIn(0, 50), opt, s.optBoolean("ax"), s.optString("f", s.optString("expr", "")).take(200),
            s.optBoolean("right") || s.optBoolean("grid", t == "axes") && t == "axes"
        )
    }

    private val aliases = mapOf("box" to "rect", "oval" to "ellipse", "label" to "text", "polygon" to "poly", "dot" to "point",
        "dimension" to "dim", "size" to "dim", "graph" to "plot", "function" to "plot", "spline" to "curve", "section" to "hatch",
        "polyline" to "path", "double_arrow" to "darrow", "vector" to "arrow")

    private fun drawing(o: JSONObject, title: String, styleDefault: String = "plain"): Visual? {
        val shapes = ArrayList<Visual.Shape>()
        o.optJSONArray("shapes")?.let { arr -> (0 until arr.length()).forEach { i -> arr.optJSONObject(i)?.let { shape(it, 0) }?.let(shapes::add) } }
        val notes = ArrayList<String>()
        o.optJSONArray("steps")?.let { steps ->
            for (i in 0 until steps.length()) {
                val st = steps.opt(i)
                if (st is JSONObject) {
                    notes += st.optString("note", st.optString("say", st.optString("text", ""))).take(400)
                    st.optJSONArray("shapes")?.let { arr -> (0 until arr.length()).forEach { j -> arr.optJSONObject(j)?.let { shape(it, i + 1) }?.let(shapes::add) } }
                } else if (st != null) notes += st.toString().take(400)
            }
        }
        if (notes.isEmpty()) o.optJSONArray("notes")?.let { notes += strings(it).map { n -> n.take(400) } }
        if (shapes.isEmpty()) return null
        val style = when (o.optString("style", styleDefault).lowercase()) {
            "chalk", "board", "доска", "мел" -> "chalk"
            "blueprint", "чертеж", "чертёж", "tech", "technical", "gost", "гост" -> "blueprint"
            else -> "plain"
        }
        return Visual.Drawing(title, o.optDouble("w", 300.0).coerceIn(50.0, 2000.0), o.optDouble("h", 200.0).coerceIn(50.0, 2000.0),
            shapes.take(400), o.optString("bg"), style, notes.take(30))
    }

    // ---------------------------------------------------------------- для истории чата и озвучки

    private val blockRe = Regex("```(visual|viz|chart|diagram|graph|table|tree|draw|plan|board|blueprint)[ \\t]*\\r?\\n.*?(```|$)", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
    private val htmlBlock = Regex("```html[ \\t]*\\r?\\n.*?(```|$)", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))

    /** Первая доска с пошаговым объяснением в ответе — её окно можно открыть сразу. */
    fun firstBoard(text: String): Visual.Drawing? = blockRe.findAll(text).mapNotNull { m ->
        val body = m.value.substringAfter('\n').removeSuffix("```").trim()
        parse(body) as? Visual.Drawing
    }.firstOrNull { it.steps > 1 }

    /** Текст без наглядных блоков (мини-приложения и код остаются). */
    fun withoutVisual(text: String): String = text.replace(blockRe, "")

    /** Для уведомлений и всплывающих подсказок: блоки убираются совсем. */
    fun plain(text: String): String =
        text.replace(blockRe, "").replace(htmlBlock, "[мини-приложение — в чате]").replace(Regex("\n{3,}"), "\n\n").trim()

    /** Для модели: наглядные блоки из прошлых ответов заменяются пометкой, чтобы не тратить токены. */
    fun stripForModel(text: String): String =
        text.replace(blockRe, "[показана наглядная схема]").replace(htmlBlock, "[показано мини-приложение]")

    // ---------------------------------------------------------------- построение из данных приложения

    fun block(json: JSONObject): String = "\n```visual\n$json\n```"

    fun pieJson(title: String, data: List<Pair<String, Double>>, unit: String = ""): JSONObject =
        JSONObject().put("type", "donut").put("title", title).put("unit", unit)
            .put("data", JSONObject().apply { data.forEach { (k, v) -> put(k, v) } })

    fun barJson(title: String, data: List<Pair<String, Double>>, unit: String = "", horizontal: Boolean = true): JSONObject =
        JSONObject().put("type", if (horizontal) "hbar" else "bar").put("title", title).put("unit", unit)
            .put("data", JSONArray().apply { data.forEach { (k, v) -> put(JSONObject().put("label", k).put("value", v)) } })

    fun statsJson(title: String, items: List<Visual.Stat>): JSONObject =
        JSONObject().put("type", "stats").put("title", title).put("items", JSONArray().apply {
            items.forEach { s -> put(JSONObject().put("label", s.label).put("value", s.value).put("note", s.note).put("color", s.color).apply { s.percent?.let { put("percent", it) } }) }
        })

    fun listJson(title: String, kind: String, items: List<Visual.Item>): JSONObject =
        JSONObject().put("type", kind).put("title", title).put("items", JSONArray().apply {
            items.forEach { i -> put(JSONObject().put("text", i.text).put("note", i.note).put("icon", i.icon).put("color", i.color).apply { i.done?.let { put("done", it) }; i.value?.let { put("value", it) } }) }
        })
}

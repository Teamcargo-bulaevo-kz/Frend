package com.example.assistant

/**
 * Схема алгоритма для визуального редактора: шаги — блоки, связанные стрелками; «если» — ромб с ветками
 * «да» и «нет», «повторить» — рамка со стрелкой-петлёй. Здесь изменяемая модель шага, операции (вставить,
 * перенести, обернуть в повтор/условие, распаковать) и раскладка блоков на плоскости. Рисует [FlowCanvasView].
 * Чистый Kotlin, есть тесты.
 */
class FlowStep(
    var action: String,
    var text: String = "",
    var alts: MutableList<String> = mutableListOf(),
    var sec: Double = 0.0,
    var times: Int = 1,
    var dir: String = "",
    val steps: MutableList<FlowStep> = mutableListOf(),
    val otherwise: MutableList<FlowStep> = mutableListOf()
) {
    val container get() = action == "repeat" || action == "if_text"

    fun toStep(): AgentScript.Step = AgentScript.Step(action, 0, text, dir, sec, times, steps.map { it.toStep() }, otherwise.map { it.toStep() }, alts.toList())

    fun deepCopy(): FlowStep = FlowStep(action, text, alts.toMutableList(), sec, times, dir,
        steps.map { it.deepCopy() }.toMutableList(), otherwise.map { it.deepCopy() }.toMutableList())

    companion object {
        fun from(s: AgentScript.Step): FlowStep = FlowStep(s.action, s.text, s.alts.toMutableList(), s.sec, s.times, s.dir,
            s.steps.map { from(it) }.toMutableList(), s.otherwise.map { from(it) }.toMutableList())

        fun copyList(list: List<FlowStep>): MutableList<FlowStep> = list.map { it.deepCopy() }.toMutableList()

        /** JSON без проверки действий (подходит и для шагов навыка/ассоциации) — чтобы пережить поворот экрана. */
        fun toJson(list: List<FlowStep>): org.json.JSONArray = org.json.JSONArray().apply {
            list.forEach { s ->
                put(org.json.JSONObject().put("a", s.action).put("t", s.text).put("alts", org.json.JSONArray(s.alts)).put("sec", s.sec)
                    .put("n", s.times).put("dir", s.dir).put("steps", toJson(s.steps)).put("else", toJson(s.otherwise)))
            }
        }

        fun fromJson(a: org.json.JSONArray?): MutableList<FlowStep> = if (a == null) mutableListOf() else (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map { o ->
            FlowStep(o.optString("a"), o.optString("t"), o.optJSONArray("alts")?.let { x -> (0 until x.length()).map { x.optString(it) } }.orEmpty().toMutableList(),
                o.optDouble("sec", 0.0), o.optInt("n", 1), o.optString("dir"), fromJson(o.optJSONArray("steps")), fromJson(o.optJSONArray("else")))
        }.toMutableList()
    }
}

object FlowOps {

    /** Максимальная вложенность повторов и условий (столько читает [AgentScript.parseSteps]). */
    const val MAX_DEPTH = 3

    /** Глубина списка внутри дерева: 0 — верхний уровень, -1 — не найден. */
    fun depthOf(root: List<FlowStep>, target: List<FlowStep>, depth: Int = 0): Int {
        if (root === target) return depth
        for (s in root) {
            val a = depthOf(s.steps, target, depth + 1); if (a >= 0) return a
            val b = depthOf(s.otherwise, target, depth + 1); if (b >= 0) return b
        }
        return -1
    }

    /** Список target лежит внутри шага s (или это его собственная ветка). */
    fun contains(s: FlowStep, target: List<FlowStep>): Boolean =
        s.steps === target || s.otherwise === target || (s.steps + s.otherwise).any { contains(it, target) }

    /** Самая глубокая вложенность внутри шага (0 — простой шаг). */
    fun height(s: FlowStep): Int = if (!s.container) 0 else 1 + ((s.steps + s.otherwise).maxOfOrNull { height(it) } ?: 0)

    /**
     * Перенести шаг fromList[fromIndex] на место toIndex в toList (индекс — как у «+» на стрелке, до переноса).
     * Нельзя положить шаг внутрь самого себя и глубже [MAX_DEPTH]. true — перенесён.
     */
    fun move(root: MutableList<FlowStep>, fromList: MutableList<FlowStep>, fromIndex: Int, toList: MutableList<FlowStep>, toIndex: Int): Boolean {
        val s = fromList.getOrNull(fromIndex) ?: return false
        if (contains(s, toList)) return false
        val d = depthOf(root, toList); if (d < 0 || d + height(s) > MAX_DEPTH) return false
        var at = toIndex.coerceIn(0, toList.size)
        if (fromList === toList) {
            if (at == fromIndex || at == fromIndex + 1) return false   // то же место
            if (at > fromIndex) at--
        }
        fromList.removeAt(fromIndex)
        toList.add(at.coerceIn(0, toList.size), s)
        return true
    }

    /** Обернуть шаг в «повторить N раз». */
    fun wrapRepeat(root: MutableList<FlowStep>, list: MutableList<FlowStep>, i: Int, times: Int): Boolean {
        val s = list.getOrNull(i) ?: return false
        if (depthOf(root, list) + 1 + height(s) > MAX_DEPTH) return false
        list[i] = FlowStep("repeat", times = times.coerceIn(1, 300), steps = mutableListOf(s)); return true
    }

    /** Обернуть шаг в «если на экране есть надпись»: шаг уходит в ветку «да». */
    fun wrapIf(root: MutableList<FlowStep>, list: MutableList<FlowStep>, i: Int, text: String): Boolean {
        val s = list.getOrNull(i) ?: return false
        if (text.isBlank() || depthOf(root, list) + 1 + height(s) > MAX_DEPTH) return false
        list[i] = FlowStep("if_text", text = text.trim(), steps = mutableListOf(s)); return true
    }

    /** Убрать повтор/условие, оставив шаги ветки «да»/тела на его месте. */
    fun unwrap(list: MutableList<FlowStep>, i: Int): Boolean {
        val s = list.getOrNull(i) ?: return false
        if (!s.container) return false
        list.removeAt(i); list.addAll(i, s.steps + s.otherwise); return true
    }

    /** Есть шаги, которые нельзя сохранить (пустая надпись, пустой повтор). Чистая проверка для подсказки. */
    fun problems(list: List<FlowStep>, path: String = ""): List<String> = list.flatMapIndexed { i, s ->
        val n = "$path${i + 1}"
        val own = when {
            s.action in setOf("tap", "long_press", "type", "open_app", "open_url", "wait_for", "if_text", "task", "command") && s.text.isBlank() ->
                listOf("Шаг $n «${FlowLayout.shortTitle(s.action)}»: не заполнено, что именно")
            s.action == "repeat" && s.steps.isEmpty() -> listOf("Шаг $n: в повторе нет шагов")
            else -> emptyList()
        }
        own + problems(s.steps, "$n.") + problems(s.otherwise, "$n.и")
    }
}

/** Раскладка схемы на плоскости. Единицы — dp. */
object FlowLayout {

    const val W = 236f
    const val H = 62f
    const val ALT_H = 18f
    const val DH = 80f
    const val GAP = 48f
    const val COL_GAP = 28f
    const val PAD = 18f
    const val MARGIN = 28f
    const val START_H = 58f

    enum class Shape { START, END, BLOCK, DIAMOND, LOOP }

    /** Блок. list/index — где он лежит (для правки); у «Старт»/«Готово» list = null. */
    class Box(val step: FlowStep?, val list: MutableList<FlowStep>?, val index: Int, val x: Float, val y: Float, val w: Float, val h: Float,
              val shape: Shape, val icon: String, val title: String, val detail: String, val depth: Int, val kind: String) {
        fun hit(px: Float, py: Float) = px in x..(x + w) && py in y..(y + h)
    }

    /** Ломаная со стрелкой на конце (head) и подписью у первого излома. */
    class Arrow(val pts: List<Float>, val head: Boolean = true, val label: String = "", val back: Boolean = false)

    /** «+» на стрелке: вставить шаг в list на место index. */
    class Plus(val list: MutableList<FlowStep>, val index: Int, val x: Float, val y: Float, val depth: Int)

    class Frame(val x: Float, val y: Float, val w: Float, val h: Float, val label: String)

    class Result(val boxes: List<Box>, val arrows: List<Arrow>, val pluses: List<Plus>, val frames: List<Frame>, val width: Float, val height: Float)

    private val icons = mapOf(
        "open_app" to "📱", "open_url" to "🌐", "tap" to "👆", "long_press" to "✋", "type" to "⌨", "enter" to "↵", "send" to "📤",
        "scroll" to "↕", "swipe" to "👉", "back" to "◀", "home" to "🏠", "recents" to "🗂", "wait" to "⏱", "wait_for" to "👀",
        "wait_video" to "🎬", "read" to "📖", "say" to "💬", "repeat" to "🔁", "if_text" to "❓", "task" to "🤖", "done" to "✅", "ask" to "🙋",
        "command" to "⚡", "scenario" to "📜", "answer" to "💬", "app" to "🧩"
    )

    private val titles = mapOf(
        "open_app" to "Открыть приложение", "open_url" to "Открыть сайт", "tap" to "Нажать", "long_press" to "Долго нажать", "type" to "Ввести текст",
        "enter" to "Нажать «Ввод»", "send" to "Отправить", "scroll" to "Листать", "swipe" to "Свайп", "back" to "Назад", "home" to "Домой",
        "recents" to "Недавние", "wait" to "Подождать", "wait_for" to "Дождаться надписи", "wait_video" to "Досмотреть ролик", "read" to "Прочитать экран",
        "say" to "Сказать", "repeat" to "Повторить", "if_text" to "Если на экране", "task" to "ИИ сделает сам", "done" to "Готово", "ask" to "Спросить меня",
        "command" to "Команда", "scenario" to "Сценарий", "answer" to "Ответить", "app" to "Команда приложения"
    )

    fun icon(action: String) = icons[action] ?: "•"
    fun shortTitle(action: String) = titles[action] ?: action

    private fun dirWord(d: String) = when (d) { "up" -> "вверх"; "down" -> "вниз"; "left" -> "влево"; "right" -> "вправо"; else -> "" }
    private fun num(v: Double) = if (v == Math.floor(v)) v.toLong().toString() else v.toString()

    /** Подпись блока: заголовок и подробность. */
    fun describe(s: FlowStep): Pair<String, String> = when (s.action) {
        "tap", "long_press" -> shortTitle(s.action) to "«${s.text}»"
        "type", "say", "answer" -> shortTitle(s.action) to "«${s.text}»"
        "scroll", "swipe" -> shortTitle(s.action) + " " + dirWord(s.dir) to ""
        "wait" -> "Подождать ${num(s.sec.coerceAtLeast(1.0))} с" to ""
        "wait_for" -> shortTitle(s.action) to "«${s.text}»" + if (s.sec > 0) " до ${num(s.sec)} с" else ""
        "wait_video" -> shortTitle(s.action) to if (s.sec > 0) "не дольше ${num(s.sec)} с" else "до конца"
        "repeat" -> "Повторить ×${s.times}" to "шаги в рамке"
        "if_text" -> "Есть «${s.text}»?" to "на экране"
        "done", "ask" -> shortTitle(s.action) to s.text.let { if (it.isBlank()) "" else "«$it»" }
        else -> shortTitle(s.action) to s.text
    }

    private fun blockH(s: FlowStep) = H + if (s.alts.isNotEmpty()) ALT_H else 0f

    /** Ширина, которую занимает шаг. */
    fun measure(s: FlowStep): Float = when (s.action) {
        "if_text" -> maxOf(W, measureSeq(s.steps) + COL_GAP + measureSeq(s.otherwise))
        "repeat" -> maxOf(W + 2 * PAD, measureSeq(s.steps) + 2 * PAD)
        else -> W
    }

    fun measureSeq(list: List<FlowStep>): Float = maxOf(W, list.maxOfOrNull { measure(it) } ?: W)

    /**
     * Разложить схему: «Старт» (фразы запуска) → шаги → «Готово». allowAdd = false — без «+» (например, у ассоциации
     * уже есть её единственное действие).
     */
    fun layout(steps: MutableList<FlowStep>, startTitle: String, startDetail: String, endTitle: String = "Готово",
               allowAdd: (MutableList<FlowStep>, Int) -> Boolean = { _, _ -> true }): Result {
        val b = Builder(allowAdd)
        val width = measureSeq(steps) + 2 * MARGIN
        val cx = width / 2
        val y0 = MARGIN
        b.boxes += Box(null, null, -1, cx - W / 2, y0, W, START_H, Shape.START, "▶", startTitle, startDetail, 0, "start")
        val end = b.seq(steps, cx, y0 + START_H, 0, true)
        b.boxes += Box(null, null, -2, cx - W / 2 + 40, end, W - 80, 40f, Shape.END, "🏁", endTitle, "", 0, "end")
        return Result(b.boxes, b.arrows, b.pluses, b.frames, width, end + 40f + MARGIN)
    }

    private class Builder(val allowAdd: (MutableList<FlowStep>, Int) -> Boolean) {
        val boxes = ArrayList<Box>(); val arrows = ArrayList<Arrow>(); val pluses = ArrayList<Plus>(); val frames = ArrayList<Frame>()

        /** Последовательность шагов сверху вниз; возвращает низ последней стрелки. */
        fun seq(list: MutableList<FlowStep>, cx: Float, top: Float, depth: Int, tailHead: Boolean): Float {
            var y = top
            for (i in 0..list.size) {
                val last = i == list.size
                arrows += Arrow(listOf(cx, y, cx, y + GAP), head = !last || tailHead)
                if (allowAdd(list, i)) pluses += Plus(list, i, cx, y + GAP / 2, depth)
                y += GAP
                if (last) break
                y = place(list, i, cx, y, depth)
            }
            return y
        }

        fun place(list: MutableList<FlowStep>, i: Int, cx: Float, y: Float, depth: Int): Float {
            val s = list[i]
            val (t, d) = describe(s)
            return when (s.action) {
                "if_text" -> {
                    boxes += Box(s, list, i, cx - W / 2, y, W, DH, Shape.DIAMOND, icon(s.action), t, d, depth, s.action)
                    val wy = measureSeq(s.steps); val wn = measureSeq(s.otherwise)
                    val tw = wy + COL_GAP + wn
                    val cy = cx - tw / 2 + wy / 2; val cn = cx + tw / 2 - wn / 2
                    val mid = y + DH / 2; val by = y + DH + 14
                    arrows += Arrow(listOf(cx - W / 2, mid, cy, mid, cy, by), head = false, label = "да")
                    arrows += Arrow(listOf(cx + W / 2, mid, cn, mid, cn, by), head = false, label = "нет")
                    val ey = seq(s.steps, cy, by, depth + 1, false)
                    val en = seq(s.otherwise, cn, by, depth + 1, false)
                    val merge = maxOf(ey, en) + 10
                    arrows += Arrow(listOf(cy, ey, cy, merge, cx, merge), head = false)
                    arrows += Arrow(listOf(cn, en, cn, merge, cx, merge), head = false)
                    merge
                }
                "repeat" -> {
                    val fw = measure(s)
                    boxes += Box(s, list, i, cx - W / 2, y, W, H, Shape.LOOP, icon(s.action), t, d, depth, s.action)
                    val inner = seq(s.steps, cx, y + H, depth + 1, false)
                    val loopY = inner + 12
                    val lx = cx - fw / 2 + 9
                    arrows += Arrow(listOf(cx, inner, cx, loopY, lx, loopY, lx, y + H / 2, cx - W / 2, y + H / 2), head = true, label = "×${s.times}", back = true)
                    frames += Frame(cx - fw / 2, y - 8, fw, loopY + 10 - (y - 8), "повтор ×${s.times}")
                    arrows += Arrow(listOf(cx, loopY, cx, loopY + 18), head = false)
                    loopY + 18
                }
                else -> {
                    val h = blockH(s)
                    val shape = if (s.action == "done") Shape.END else Shape.BLOCK
                    val detail = if (s.alts.isNotEmpty()) d + "\nили: " + s.alts.joinToString(", ") else d
                    boxes += Box(s, list, i, cx - W / 2, y, W, h, shape, icon(s.action), t, detail, depth, s.action)
                    y + h
                }
            }
        }
    }
}

/** Навыки и ассоциации — в ту же схему и обратно. Чистый Kotlin, есть тесты. */
object FlowAdapters {

    private const val RUN_SCENARIO = "запусти сценарий "

    /** Навык: ответ — блок «Сказать», каждая команда — блок «Команда» (запуск сценария — блок «Сценарий»). */
    fun fromSkill(s: Skill): MutableList<FlowStep> {
        val out = mutableListOf<FlowStep>()
        if (s.answer.isNotBlank()) out += FlowStep("say", s.answer)
        s.steps.forEach { c ->
            out += if (c.lowercase().startsWith(RUN_SCENARIO)) FlowStep("scenario", c.substring(RUN_SCENARIO.length).trim()) else FlowStep("command", c)
        }
        return out
    }

    fun toSkill(name: String, triggers: List<String>, enabled: Boolean, steps: List<FlowStep>): Skill {
        val answer = steps.filter { it.action == "say" || it.action == "answer" }.joinToString(" ") { it.text.trim() }.trim()
        val cmds = steps.filter { it.text.isNotBlank() }.mapNotNull {
            when (it.action) { "command" -> it.text.trim(); "scenario" -> RUN_SCENARIO + it.text.trim(); else -> null }
        }
        return Skill(name.trim(), triggers, cmds.take(10), answer.take(300), enabled)
    }

    /** Ассоциация: одно действие — команда, сценарий, ответ или команда приложения. */
    fun fromAssoc(a: Associations.Assoc): MutableList<FlowStep> = mutableListOf(FlowStep(when (a.kind) {
        "scenario" -> "scenario"; "answer" -> "answer"; "app" -> "app"; else -> "command"
    }, a.value))

    fun toAssoc(id: String, phrases: List<String>, note: String, steps: List<FlowStep>): Associations.Assoc? {
        val s = steps.firstOrNull { it.text.isNotBlank() } ?: return null
        if (phrases.isEmpty()) return null
        val kind = when (s.action) { "scenario" -> "scenario"; "answer", "say" -> "answer"; "app" -> "app"; else -> "command" }
        return Associations.Assoc(id, phrases.map { it.trim().lowercase() }, kind, s.text.trim(), note, auto = false)
    }
}

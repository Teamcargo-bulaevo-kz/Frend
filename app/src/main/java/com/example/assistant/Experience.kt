package com.example.assistant

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Calendar
import kotlin.math.abs
import kotlin.math.exp

/**
 * Опыт ассистента — самообучение по образцу того, как учится мозг (и современные агенты на языковых моделях).
 *
 *  • Эпизодическая память (гиппокамп): каждая просьба — эпизод: что сказал, как понял (путь решения), что сделал,
 *    чем кончилось. Хранится в Assistant/База/опыт.jsonl.
 *  • Сигнал награды (дофамин, ошибка предсказания награды — Schultz): успех +, неудача −, «не то» −1,
 *    «спасибо/молодец» +1. Ценность каждой связки «фраза → как понял» обновляется на величину ошибки
 *    предсказания: q ← q + α·(r − q). Большая ошибка = «удивление» — такой эпизод важнее для разбора во сне.
 *  • Избегание: связку, за которую дважды наказали (q ≤ −0,5), понималка больше не выполняет — спросит модель.
 *  • Вспоминание (как в Generative Agents: близость × свежесть × важность): похожие прошлые эпизоды с итогом
 *    подаются модели как опыт — «в прошлый раз так не вышло, а так вышло».
 *  • Хеббовское «вместе срабатывают — вместе связываются»: что ты обычно просишь после чего и в какое время —
 *    привычки и предсказание следующей просьбы (предложит сам, «да» усиливает связь, «нет» ослабляет).
 *  • Сон (консолидация, теория дополняющих систем обучения — McClelland, Kumaran): ночью приоритетное
 *    воспроизведение удивительных эпизодов (prioritized replay — Schaul; Mattar & Daw) → выводы и правила
 *    с голосами «за/против» (ExpeL), разучивание наказанных связок, синаптическое ослабление неиспользуемого
 *    (гипотеза синаптического гомеостаза — Tononi & Cirelli), кривая забывания, автоматическая программа
 *    обучения: что не выходит дважды — становится задачей на обучение (Voyager).
 * Твоё (ассоциации, навыки, сценарии, заметки) никогда не удаляется автоматически — только то, что ассистент
 * выучил сам и за что получил «не то». Чистая логика — здесь же, есть тесты.
 */
object Experience {

    data class Episode(
        val at: Long, val prompt: String, val route: String, val detail: String, val tools: List<String>,
        val ok: Boolean, val reward: Double, val surprise: Double, val prev: String, val answer: String,
        /** Обстановка: место, наушники, зарядка, открытое приложение (ContextSense.tag). */
        val ctx: String = ""
    )

    data class Value(val q: Double, val n: Int, val last: Long)

    data class Habit(val prompt: String, val minuteOfDay: Int, val weekdaysOnly: Boolean, val days: Int, val confidence: Double)

    data class Next(val prompt: String, val p: Double, val support: Int)

    data class Day(val label: String, val ok: Int, val total: Int)

    // ---------------------------------------------------------------- чистая логика

    private fun norm(t: String) = TextMatch.normalize(t).replace('ё', 'е')

    /** Пути, которые не являются действием (переспросил, объяснил) — по ним не учимся. */
    private val passiveRoutes = setOf("guess", "explain", "feedback", "observed")

    /** Ключ связки «фраза → как понял». Для понималки — канон без уверенности. */
    fun key(prompt: String, route: String, detail: String): String {
        val d = if (route == "understood") detail.substringBefore('|') else detail.take(80)
        return "${norm(prompt)}|$route|$d"
    }

    /** Ключ той же связки в конкретном месте: в машине «погромче» может значить другое, чем дома. */
    fun localKey(k: String, place: String): String? = if (place.isBlank()) null else "$k|@$place"

    fun isLocal(k: String) = k.contains("|@")

    /** Какой оценке верить: местной, если в этом месте уже было хотя бы 2 раза, иначе общей. */
    fun pick(general: Value?, local: Value?): Value? = if (local != null && local.n >= 2) local else general

    /** Начальная награда по исходу: выполнено +0,5 (подтвердится похвалой или молчанием), неудача −1. */
    fun rewardFor(ok: Boolean, route: String): Double = when {
        route in passiveRoutes -> 0.0
        ok -> 0.5
        else -> -1.0
    }

    /** Шаг обучения: скорость α падает с опытом (не ниже 0,15 — мир меняется), возвращает новое значение и ошибку предсказания. */
    fun learn(v: Value?, r: Double, now: Long): Pair<Value, Double> {
        val q = v?.q ?: 0.0; val n = v?.n ?: 0
        val rpe = r - q
        val alpha = maxOf(0.15, 1.0 / (n + 1))
        return Value((q + alpha * rpe).coerceIn(-1.0, 1.0), n + 1, now) to rpe
    }

    private val praise = setOf("спасибо", "спасибо большое", "благодарю", "пасиб", "спс", "молодец", "отлично", "супер", "класс", "круто",
        "умница", "то что надо", "то что нужно", "правильно", "хорошо сделал", "хорошо получилось", "так держать", "идеально", "красава", "ты лучший", "ты лучшая")

    /** «Спасибо», «молодец», «то что надо» — похвала прошлому действию. */
    fun isPraise(text: String): Boolean {
        val t = norm(text).trim()
        if (t.split(' ').size > 5) return false
        return t in praise || praise.any { it.length > 4 && t.startsWith("$it ") }
    }

    /** Насколько эпизод стоит вспомнить для этой просьбы: близость + свежесть + важность. */
    fun recallScore(e: Episode, prompt: String, now: Long, place: String = ""): Double {
        val rel = TextMatch.similarity(norm(e.prompt), norm(prompt))
        if (rel < 0.5) return 0.0
        val ageDays = (now - e.at).coerceAtLeast(0) / 86_400_000.0
        val here = if (place.isNotBlank() && ContextSense.placeOf(e.ctx) == place) 0.15 else 0.0
        return rel + 0.3 * exp(-ageDays / 14.0) + 0.3 * minOf(1.0, abs(e.reward)) + here
    }

    /** Текст для модели: похожие прошлые просьбы и чем кончилось. null — нечего вспомнить. */
    fun recallText(episodes: List<Episode>, prompt: String, now: Long, k: Int = 4, place: String = ""): String? {
        val p = norm(prompt)
        val top = episodes.asSequence().filter { it.route !in passiveRoutes && norm(it.prompt) != "" && (it.route != "model" || it.reward < 0 || it.reward >= 0.9) }
            .map { it to recallScore(it, prompt, now, place) }.filter { it.second > 0 }
            .sortedByDescending { it.second }.map { it.first }
            .distinctBy { norm(it.prompt) + it.ok }.take(k).toList()
        if (top.isEmpty() || top.all { norm(it.prompt) == p && it.ok && it.reward >= 0.5 && it.route != "model" }) return null
        return "ТВОЙ ОПЫТ с похожими просьбами (учитывай: повтори то, что сработало, не повторяй ошибок):\n" + top.joinToString("\n") { e ->
            (if (e.ok && e.reward >= 0) "✓" else "✗") + " «${e.prompt.take(80)}» → " + routeWord(e) +
                (if (e.tools.isNotEmpty()) " [${e.tools.distinct().joinToString(",")}]" else "") +
                (ContextSense.placeWords(ContextSense.placeOf(e.ctx)).takeIf { it.isNotBlank() }?.let { " ($it)" } ?: "") +
                ": " + e.answer.take(90).replace('\n', ' ') + if (e.reward <= -0.9) " (пользователь сказал «не то»/не вышло)" else if (e.reward >= 0.9) " (пользователь похвалил)" else ""
        }
    }

    private fun routeWord(e: Episode) = when (e.route) {
        "understood" -> "понял как «${e.detail.substringBefore('|')}»"
        "agent" -> "делал на экране"; "scenario" -> "сценарий"; "assoc" -> "ассоциация ${e.detail}"
        "rules" -> "правило ${e.detail}"; "model" -> "спросил модель"; "connect" -> "приложение ${e.detail}"
        else -> e.route
    }

    private fun cal(at: Long) = Calendar.getInstance().apply { timeInMillis = at }
    private fun dayIndex(at: Long): Long { val c = cal(at); return c.get(Calendar.YEAR) * 400L + c.get(Calendar.DAY_OF_YEAR) }

    /** Привычки: одна и та же просьба в одно и то же время в разные дни (за последние 3 недели). */
    fun habits(episodes: List<Episode>, now: Long): List<Habit> {
        val recent = episodes.filter { it.ok && it.reward > 0 && (it.route !in passiveRoutes || it.route == "observed") && it.route != "schedule" && now - it.at < 21 * 86_400_000L }
        if (recent.isEmpty()) return emptyList()
        val observedDays = recent.map { dayIndex(it.at) }.distinct().size.coerceAtLeast(7)
        val out = ArrayList<Habit>()
        for ((p, list) in recent.groupBy { norm(it.prompt) }) {
            if (p.isBlank() || p.split(' ').size > 8) continue
            val minutes = list.map { val c = cal(it.at); c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE) }
            // Окно ±45 минут вокруг самого «плотного» времени
            val center = minutes.maxByOrNull { m -> minutes.count { abs(it - m) <= 45 } } ?: continue
            val inWindow = list.filter { val c = cal(it.at); abs(c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE) - center) <= 45 }
            val days = inWindow.map { dayIndex(it.at) }.distinct().size
            if (days < 4) continue
            val conf = days.toDouble() / observedDays
            if (conf < 0.35) continue
            val wds = inWindow.map { cal(it.at).get(Calendar.DAY_OF_WEEK) }
            val weekdaysOnly = days >= 5 && wds.none { it == Calendar.SATURDAY || it == Calendar.SUNDAY }
            val sorted = inWindow.map { val c = cal(it.at); c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE) }.sorted()
            out += Habit(list.last().prompt, sorted[sorted.size / 2], weekdaysOnly, days, conf.coerceAtMost(1.0))
        }
        return out.sortedByDescending { it.confidence }
    }

    /** Что обычно просят после этой просьбы (в течение 10 минут). */
    fun predictNext(episodes: List<Episode>, prompt: String, minSupport: Int = 4, minP: Double = 0.6): Next? {
        val p = norm(prompt)
        val ok = episodes.filter { it.ok && it.reward > 0 && it.route !in passiveRoutes }
        val after = ArrayList<String>()
        for (i in 0 until ok.size - 1) {
            val a = ok[i]; val b = ok[i + 1]
            if (norm(a.prompt) == p && norm(b.prompt) != p && b.at - a.at in 1..600_000) after += b.prompt
        }
        val occurrences = ok.count { norm(it.prompt) == p }
        if (after.isEmpty() || occurrences < minSupport) return null
        val (best, list) = after.groupBy { norm(it) }.maxByOrNull { it.value.size } ?: return null
        val prob = list.size.toDouble() / occurrences
        if (list.size < minSupport || prob < minP || best.isBlank()) return null
        return Next(list.last(), prob, list.size)
    }

    /** Эпизоды для ночного разбора: сначала самые «удивительные» (большая ошибка предсказания), неудачи — вперёд. */
    fun prioritized(episodes: List<Episode>, since: Long, k: Int): List<Episode> =
        episodes.filter { it.at > since && it.route !in passiveRoutes }
            .sortedByDescending { abs(it.surprise) + (if (!it.ok || it.reward < 0) 0.5 else 0.0) }.take(k)

    /** Сон: ослабить всё понемногу (неиспользуемое уходит), убрать старое и слабое. */
    fun downscale(values: Map<String, Value>, now: Long, factor: Double = 0.93): Map<String, Value> =
        values.mapValues { (_, v) -> v.copy(q = v.q * factor) }
            .filter { (_, v) -> now - v.last < 120 * 86_400_000L || abs(v.q) >= 0.25 }

    /** Связка наказана: за неё дважды и больше сказали «не то» или она не срабатывала. */
    fun punished(v: Value?): Boolean = v != null && v.n >= 2 && v.q <= -0.5

    /** Кривая обучения: доля удачных просьб по дням. */
    fun curve(episodes: List<Episode>, now: Long, days: Int = 14): List<Day> {
        val names = arrayOf("", "вс", "пн", "вт", "ср", "чт", "пт", "сб")
        return (days - 1 downTo 0).map { back ->
            val c = cal(now - back * 86_400_000L)
            val idx = dayIndex(c.timeInMillis)
            val list = episodes.filter { dayIndex(it.at) == idx && it.route !in passiveRoutes }
            Day("${names[c.get(Calendar.DAY_OF_WEEK)]} ${c.get(Calendar.DAY_OF_MONTH)}", list.count { it.ok && it.reward >= 0 }, list.size)
        }
    }

    fun rate(list: List<Day>): Double? { val t = list.sumOf { it.total }; return if (t == 0) null else list.sumOf { it.ok }.toDouble() / t }

    // ---------------------------------------------------------------- JSON

    fun toJson(e: Episode): JSONObject = JSONObject().put("at", e.at).put("p", e.prompt).put("r", e.route).put("d", e.detail)
        .put("t", JSONArray(e.tools)).put("ok", e.ok).put("rw", e.reward).put("s", e.surprise).put("prev", e.prev).put("a", e.answer)
        .also { if (e.ctx.isNotBlank()) it.put("c", e.ctx) }

    fun parse(o: JSONObject): Episode = Episode(o.optLong("at"), o.optString("p"), o.optString("r"), o.optString("d"),
        o.optJSONArray("t")?.let { a -> (0 until a.length()).map { a.optString(it) } }.orEmpty(), o.optBoolean("ok"),
        o.optDouble("rw", 0.0), o.optDouble("s", 0.0), o.optString("prev"), o.optString("a"), o.optString("c"))

    fun parseLines(text: String): List<Episode> = text.lineSequence().mapNotNull { l ->
        if (l.isBlank()) null else try { parse(JSONObject(l)) } catch (_: Exception) { null }
    }.toList()

    // ---------------------------------------------------------------- хранение

    private const val MAX_EPISODES = 4000
    private fun episodesFile(c: Context) = File(OfflineBrain.dataDir(c), "опыт.jsonl")
    private fun valuesFile(c: Context) = File(OfflineBrain.dataDir(c), "ценности.json")
    private fun prefs(c: Context) = c.getSharedPreferences("assistant_prefs", Context.MODE_PRIVATE)

    fun enabled(c: Context) = prefs(c).getBoolean("experience_on", true)
    fun suggestOn(c: Context) = prefs(c).getBoolean("experience_suggest", true)

    @Volatile private var cache: MutableList<Episode>? = null

    @Synchronized
    fun episodes(c: Context): List<Episode> {
        cache?.let { return it }
        val list = try { val f = episodesFile(c); if (f.exists()) parseLines(f.readText()).toMutableList() else mutableListOf() } catch (_: Exception) { mutableListOf() }
        cache = list
        return list
    }

    @Volatile private var valuesCache: Map<String, Value>? = null

    /** Копия ценностей (кэш в памяти — файл читается один раз). */
    @Synchronized
    fun values(c: Context): MutableMap<String, Value> {
        valuesCache?.let { return it.toMutableMap() }
        val m = try {
            val o = JSONObject(valuesFile(c).readText())
            o.keys().asSequence().associateWith { k -> o.getJSONObject(k).let { Value(it.optDouble("q"), it.optInt("n"), it.optLong("t")) } }
        } catch (_: Exception) { emptyMap() }
        valuesCache = m
        return m.toMutableMap()
    }

    @Synchronized
    private fun saveValues(c: Context, m: Map<String, Value>) {
        valuesCache = m.toMap()
        val o = JSONObject(); m.forEach { (k, v) -> o.put(k, JSONObject().put("q", v.q).put("n", v.n).put("t", v.last)) }
        try { valuesFile(c).writeText(o.toString()) } catch (_: Exception) {}
    }

    @Synchronized
    private fun rewriteEpisodes(c: Context, list: List<Episode>) {
        episodesFile(c).writeText(list.joinToString("\n") { toJson(it).toString() } + "\n")
        cache = list.toMutableList()
    }

    fun value(c: Context, prompt: String, route: String, detail: String): Value? = values(c)[key(prompt, route, detail)]

    /** Записать эпизод (после каждой просьбы). Возвращает ошибку предсказания. */
    @Synchronized
    fun record(c: Context, prompt: String, route: String, detail: String, tools: List<String>, ok: Boolean, answer: String, prev: String, ctx: String = ""): Double {
        if (!enabled(c) || prompt.isBlank()) return 0.0
        val now = System.currentTimeMillis()
        val r = rewardFor(ok, route)
        var rpe = 0.0
        if (route !in passiveRoutes) {
            val vals = values(c)
            val k = key(prompt, route, detail)
            val (nv, d) = learn(vals[k], r, now); vals[k] = nv; rpe = d
            localKey(k, ContextSense.placeOf(ctx))?.let { lk -> vals[lk] = learn(vals[lk], r, now).first }
            saveValues(c, vals)
        }
        val e = Episode(now, prompt.take(200), route, detail.take(120), tools.distinct().take(8), ok, r, rpe, prev.take(200), VisualSpec.plain(answer).take(160), ctx.take(120))
        try {
            episodes(c) // сначала загрузить старое, иначе новый эпизод попал бы в память дважды
            episodesFile(c).appendText(toJson(e).toString() + "\n")
            cache?.add(e)
        } catch (_: Exception) {}
        return rpe
    }

    /** Отклик на прошлый эпизод: «не то» (−1), «спасибо» (+1). Меняет его награду и ценность связки. */
    @Synchronized
    fun feedback(c: Context, reward: Double, withinMs: Long = 5 * 60_000L, messageAt: Long? = null): Episode? {
        if (!enabled(c)) return null
        val list = episodes(c)
        val last = (if (messageAt != null) episodeFor(list, messageAt) else list.lastOrNull { it.route !in passiveRoutes }) ?: return null
        if (messageAt == null && System.currentTimeMillis() - last.at > withinMs) return null
        val vals = values(c); val k = key(last.prompt, last.route, last.detail)
        val v = vals[k]
        // Поправка: как будто сразу получили настоящую награду
        val corrected = v?.let { it.copy(q = (it.q + maxOf(0.15, 1.0 / it.n) * (reward - last.reward)).coerceIn(-1.0, 1.0), last = System.currentTimeMillis()) }
            ?: learn(null, reward, System.currentTimeMillis()).first
        vals[k] = corrected
        localKey(k, ContextSense.placeOf(last.ctx))?.let { lk ->
            val lv = vals[lk]
            vals[lk] = lv?.let { it.copy(q = (it.q + maxOf(0.15, 1.0 / it.n) * (reward - last.reward)).coerceIn(-1.0, 1.0), last = System.currentTimeMillis()) }
                ?: learn(null, reward, System.currentTimeMillis()).first
        }
        saveValues(c, vals)
        val updated = last.copy(reward = reward, ok = reward > 0 && last.ok, surprise = last.surprise + (reward - last.reward))
        val idx = list.lastIndexOf(last)
        rewriteEpisodes(c, list.toMutableList().also { it[idx] = updated })
        return updated
    }

    /** Эпизод, к которому относится ответ в чате (ответ появляется сразу после записи эпизода). Чистая логика. */
    fun episodeFor(list: List<Episode>, messageAt: Long): Episode? =
        list.filter { it.route !in passiveRoutes && it.at in (messageAt - 180_000)..(messageAt + 10_000) }.minByOrNull { abs(messageAt - it.at) }

    /** Ответ на «ты имеешь в виду …?»: «да» — связка верна (+1), «нет» — нет (−1). */
    @Synchronized
    fun confirmGuess(c: Context, phrase: String, canonical: String, yes: Boolean) {
        if (!enabled(c)) return
        val vals = values(c); val k = key(phrase, "understood", canonical)
        vals[k] = learn(vals[k], if (yes) 1.0 else -1.0, System.currentTimeMillis()).first
        saveValues(c, vals)
    }

    /** Метапознание: связка ненадёжна (были «не то», но ещё не наказана) — лучше переспросить, чем сделать. */
    fun doubtful(v: Value?): Boolean = v != null && v.q < -0.15 && !punished(v)

    /** Оценка связки с учётом места, где ты сейчас. */
    fun valueHere(c: Context, prompt: String, route: String, detail: String): Value? {
        val vals = values(c); val k = key(prompt, route, detail)
        val place = try { ContextSense.place(ContextSense.current(c)) } catch (_: Exception) { "" }
        return pick(vals[k], localKey(k, place)?.let { vals[it] })
    }

    fun doubt(c: Context, prompt: String, route: String, detail: String): Boolean = enabled(c) && doubtful(valueHere(c, prompt, route, detail))

    /** Связка «фраза → канон понималки» наказана — не выполнять её, пусть решит модель. */
    fun avoid(c: Context, prompt: String, route: String, detail: String): Boolean = enabled(c) && punished(valueHere(c, prompt, route, detail))

    /** Принятое/отклонённое предложение «обычно дальше ты просишь …» — усиливает или ослабляет связь. */
    fun nextFeedback(c: Context, from: String, to: String, accepted: Boolean) {
        val vals = values(c); val k = "next|${norm(from)}|${norm(to)}"
        vals[k] = learn(vals[k], if (accepted) 1.0 else -1.0, System.currentTimeMillis()).first; saveValues(c, vals)
    }

    /** Предложить следующее действие: сильная привычка и её не отклоняли. */
    fun suggestNext(c: Context, prompt: String): Next? {
        if (!enabled(c) || !suggestOn(c)) return null
        val n = predictNext(episodes(c).takeLast(1500), prompt) ?: return null
        val k = "next|${norm(prompt)}|${norm(n.prompt)}"
        val v = values(c)[k]
        if (v != null && v.q < -0.3) return null
        val now = System.currentTimeMillis()
        if (now - (suggestedAt[k] ?: 0L) < 6 * 3_600_000L) return null
        suggestedAt[k] = now
        return n
    }

    private val suggestedAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    fun recall(c: Context, prompt: String): String? = if (!enabled(c)) null else
        recallText(episodes(c).takeLast(2500), prompt, System.currentTimeMillis(), place = try { ContextSense.place(ContextSense.current(c)) } catch (_: Exception) { "" })

    // ---------------------------------------------------------------- сон

    /**
     * Ночная консолидация без экрана и без интернета: ослабление неиспользуемого, разучивание наказанных связок
     * понималки и своих (автоматических) ассоциаций, привычки, программа обучения из повторяющихся неудач.
     */
    fun sleep(c: Context): List<String> {
        val out = ArrayList<String>()
        val now = System.currentTimeMillis()
        val all = episodes(c)
        if (all.size > MAX_EPISODES) rewriteEpisodes(c, all.takeLast(MAX_EPISODES))
        val eps = episodes(c)
        val before = values(c)
        // 1. Разучивание: наказанные связки понималки — убираем фразу из выученных примеров (встроенные не трогаем)
        var unlearned = 0
        val userEx = OfflineBrain.userExamples(c)
        for ((k, v) in before) {
            if (!punished(v) || isLocal(k)) continue
            val parts = k.split('|'); if (parts.size < 3) continue
            val (phrase, route, detail) = Triple(parts[0], parts[1], parts[2])
            if (route == "understood") userEx[detail]?.let { list ->
                if (list.any { norm(it) == phrase }) { OfflineBrain.setUserExamples(c, detail, list.filter { norm(it) != phrase }); unlearned++ }
            }
        }
        // Свои автоматические ассоциации, которые срабатывают плохо
        Associations.all(c).filter { it.auto }.forEach { a ->
            val bad = a.phrases.any { p -> before.entries.any { (k, v) -> k.startsWith("${norm(p)}|assoc|") && !isLocal(k) && punished(v) } }
            if (bad) { Associations.remove(c, a.id); unlearned++ }
        }
        if (unlearned > 0) out += "Разучил неудачных связок: $unlearned (за них ты говорил «не то»)."
        // 2. Синаптическое ослабление: всё понемногу слабеет, давно неиспользуемое и слабое — забывается
        val after = downscale(before, now)
        saveValues(c, after)
        if (before.size - after.size > 0) out += "Забыл давно неиспользуемых оценок: ${before.size - after.size}."
        // 3. Привычки
        // и по твоим действиям без команд (какие приложения открываешь в одно и то же время)
        val observed = try { Observations.asEpisodes(Observations.all(c)) } catch (_: Exception) { emptyList() }
        val habits = habits((eps + observed).sortedBy { it.at }, now)
        saveHabits(c, habits)
        if (habits.isNotEmpty()) out += "Привычки: " + habits.take(3).joinToString("; ") { "«${it.prompt}» около ${hhmm(it.minuteOfDay)}" + if (it.weekdaysOnly) " по будням" else "" }
        // 4. Программа обучения: то, что не вышло на экране дважды за 2 недели, — задача на обучение (не больше 2 за ночь)
        val goals = LearningGoals.all(c).map { norm(it.text) }.toSet()
        val failing = eps.filter { now - it.at < 14 * 86_400_000L && it.route == "agent" && (!it.ok || it.reward < 0) }
            .groupBy { norm(it.prompt) }.filter { it.value.size >= 2 && it.key !in goals && it.key.split(' ').size in 2..12 }.keys.take(2)
        failing.forEach { LearningGoals.add(c, it) }
        if (failing.isNotEmpty()) out += "Поставил себе задачи на обучение (не выходило): " + failing.joinToString(", ") { "«$it»" }
        // 5. Кривая
        val curve = curve(eps, now, 14)
        val thisWeek = rate(curve.takeLast(7)); val lastWeek = rate(curve.take(7))
        if (thisWeek != null) out += "Удачных просьб за неделю: ${(thisWeek * 100).toInt()}%" + (lastWeek?.let { " (неделей раньше ${(it * 100).toInt()}%)" } ?: "")
        return out
    }

    fun hhmm(m: Int) = "%d:%02d".format(m / 60, m % 60)

    private fun habitsFile(c: Context) = File(OfflineBrain.dataDir(c), "привычки.json")

    private fun saveHabits(c: Context, list: List<Habit>) = try {
        habitsFile(c).writeText(JSONArray().apply { list.forEach { h -> put(JSONObject().put("p", h.prompt).put("m", h.minuteOfDay).put("wd", h.weekdaysOnly).put("d", h.days).put("c", h.confidence)) } }.toString())
    } catch (_: Exception) {}

    fun savedHabits(c: Context): List<Habit> = try {
        val a = JSONArray(habitsFile(c).readText())
        (0 until a.length()).map { a.getJSONObject(it) }.map { Habit(it.optString("p"), it.optInt("m"), it.optBoolean("wd"), it.optInt("d"), it.optDouble("c")) }
    } catch (_: Exception) { habits(episodes(c), System.currentTimeMillis()) }

    /** Связки с оценками для экрана «Опыт»: лучшие и наказанные. */
    fun ranked(c: Context): List<Pair<String, Value>> = values(c).entries.filter { !it.key.startsWith("next|") && !isLocal(it.key) }.map { it.key to it.value }

    /** Стереть опыт по твоей просьбе: эпизоды, оценки и привычки. Ассоциации, навыки, сценарии и заметки не трогаются. */
    @Synchronized
    fun eraseAll(c: Context) {
        listOf(episodesFile(c), valuesFile(c), habitsFile(c)).forEach { try { it.delete() } catch (_: Exception) {} }
        Observations.eraseAll(c)
        cache = null; valuesCache = null; suggestedAt.clear()
    }

    /** После восстановления из копии — перечитать файлы. */
    @Synchronized
    fun reload() { cache = null; valuesCache = null }

    fun forget(c: Context, key: String) { val v = values(c); v.remove(key); v.keys.removeAll { it.startsWith("$key|@") }; saveValues(c, v) }

    /** Человеческое название связки: «вырубай инет → понималка: отключи мобильный интернет». */
    fun describeKey(k: String): String {
        val p = k.split('|')
        if (p.size < 3) return k
        val how = when (p[1]) {
            "understood" -> "понял как «${p[2]}»"; "assoc" -> "ассоциация"; "agent" -> "делал на экране"; "scenario" -> "сценарий"
            "rules" -> "правило"; "model" -> "модель"; "connect" -> "приложение"; "skill" -> "навык"; "learned" -> "выученное"; else -> p[1]
        }
        return "«${p[0]}» → $how"
    }
}

package com.example.assistant

import android.content.Context
import org.json.JSONObject
import java.util.Calendar

/**
 * Лимит модели под контролем: сколько запросов и токенов осталось (по заголовкам ответа «x-ratelimit-…»),
 * сколько потрачено сегодня, когда лимит восстановится. Когда лимит почти кончился, ответы короче и проще;
 * когда кончился совсем — отвечаю без модели до восстановления, не тратя время на заведомо неудачные запросы.
 * Чистая часть проверяется тестами; хранение — в общих настройках.
 */
object ModelBudget {

    data class Limits(
        val remReq: Long? = null, val limReq: Long? = null,
        val remTok: Long? = null, val limTok: Long? = null,
        val resetReqAt: Long? = null, val resetTokAt: Long? = null,
        val at: Long = 0L
    )

    data class Day(val day: Long = 0L, val requests: Int = 0, val tokens: Long = 0L, val limited: Int = 0)

    data class State(val limits: Limits? = null, val day: Day = Day(), val blockedUntil: Long = 0L)

    const val OK = "ok"
    const val LOW = "low"
    const val OUT = "out"
    const val UNKNOWN = "unknown"

    // ---------------------------------------------------------------- чистая логика

    /** «2m59.56s», «7.66s», «120ms», «1h2m», «30» (секунды) → миллисекунды. */
    fun parseDuration(v: String?): Long? {
        val s = v?.trim()?.lowercase().orEmpty()
        if (s.isEmpty()) return null
        s.toDoubleOrNull()?.let { return (it * 1000).toLong().coerceAtLeast(0) }
        val parts = Regex("(\\d+(?:\\.\\d+)?)(ms|h|m|s)").findAll(s).toList()
        if (parts.isEmpty()) return null
        var ms = 0.0
        for (p in parts) {
            val n = p.groupValues[1].toDouble()
            ms += when (p.groupValues[2]) { "h" -> n * 3_600_000; "m" -> n * 60_000; "s" -> n * 1000; else -> n }
        }
        return ms.toLong()
    }

    /** Лимиты из заголовков ответа (имена в любом регистре). null — заголовков о лимитах нет. */
    fun fromHeaders(headers: Map<String, String>, now: Long): Limits? {
        var l = Limits(at = now)
        var any = false
        for ((rawName, value) in headers) {
            val n = rawName.lowercase()
            if (!n.contains("ratelimit")) continue
            val rest = n.replace("ratelimit", "")   // в «ratelimit» само есть «limit»
            val req = rest.contains("request")
            val tok = rest.contains("token")
            if (!req && !tok) continue
            any = true
            when {
                rest.contains("remaining") -> value.trim().toLongOrNull()?.let { l = if (req) l.copy(remReq = it) else l.copy(remTok = it) }
                rest.contains("limit") -> value.trim().toLongOrNull()?.let { l = if (req) l.copy(limReq = it) else l.copy(limTok = it) }
                rest.contains("reset") -> parseDuration(value)?.let { l = if (req) l.copy(resetReqAt = now + it) else l.copy(resetTokAt = now + it) }
            }
        }
        return if (any) l else null
    }

    fun dayKey(at: Long): Long { val c = Calendar.getInstance().apply { timeInMillis = at }; return c.get(Calendar.YEAR) * 400L + c.get(Calendar.DAY_OF_YEAR) }

    /** Учесть ответ модели: заголовки, токены, отказ по лимиту. */
    fun update(s: State, limits: Limits?, tokens: Long?, code: Int, retryMs: Long?, now: Long, day: Long = dayKey(now)): State {
        val d = if (s.day.day == day) s.day else Day(day)
        val nd = d.copy(
            requests = d.requests + 1,
            tokens = d.tokens + (tokens ?: 0L),
            limited = d.limited + if (code == 429) 1 else 0
        )
        // Отказ по лимиту: дальше минуты ждать нет смысла — до восстановления отвечаю без модели
        val blocked = when {
            code == 429 && retryMs != null && retryMs > 60_000L -> now + retryMs
            code == 429 && retryMs == null && limits?.remReq == 0L -> limits?.resetReqAt ?: (now + 10 * 60_000L)
            code in 200..299 -> 0L
            else -> s.blockedUntil
        }
        return State(limits ?: s.limits, nd, blocked)
    }

    fun level(s: State, now: Long): String {
        if (s.blockedUntil > now) return OUT
        val l = s.limits ?: return UNKNOWN
        if (now - l.at > 6 * 3_600_000L) return UNKNOWN   // давно не спрашивал: не знаю
        if (l.remReq == 0L && (l.resetReqAt ?: 0L) > now) return OUT
        val rem = l.remReq
        val lim = l.limReq
        val reqLow = rem != null && lim != null && lim > 0 && rem * 10 < lim
        return if (reqLow) LOW else OK
    }

    fun inMinutes(ms: Long): String {
        val m = ((ms + 59_999) / 60_000).coerceAtLeast(1)
        return if (m < 60) "$m мин" else "${m / 60} ч" + (if (m % 60 > 0) " ${m % 60} мин" else "")
    }

    /** Строка для панели режимов и проверки. */
    fun describe(s: State, now: Long): String {
        val l = s.limits
        val today = if (s.day.day == dayKey(now)) s.day else Day()
        val used = "Сегодня запросов к модели: ${today.requests}" + (if (today.tokens > 0) ", токенов: ${today.tokens}" else "") + "."
        return when (level(s, now)) {
            OUT -> "Лимит модели закончился, восстановится через ${inMinutes((maxOf(s.blockedUntil, l?.resetReqAt ?: 0L) - now).coerceAtLeast(60_000L))}. Пока отвечаю сам: команды работают. $used"
            LOW -> "Лимит модели почти кончился: осталось ${l?.remReq} из ${l?.limReq} запросов" +
                (l?.resetReqAt?.let { ", обновится через ${inMinutes(it - now)}" } ?: "") + ". Отвечаю короче, повторные вопросы из памяти. $used"
            OK -> {
                val rem = l?.remReq
                val lim = l?.limReq
                "Лимит модели в порядке" + (if (rem != null && lim != null) ": осталось $rem из $lim запросов" else "") + ". $used"
            }
            else -> used
        }
    }

    /** Коротко для значка: «940/1000», «⛔ 12 мин», пусто — неизвестно. */
    fun short(s: State, now: Long): String = when (level(s, now)) {
        OUT -> "⛔ " + inMinutes((s.blockedUntil.takeIf { it > now } ?: s.limits?.resetReqAt ?: now) - now)
        LOW, OK -> {
            val rem = s.limits?.remReq
            val lim = s.limits?.limReq
            if (rem != null && lim != null) "$rem/$lim" else ""
        }
        else -> ""
    }

    // ---------------------------------------------------------------- хранение

    fun toJson(s: State): JSONObject = JSONObject().apply {
        s.limits?.let { l ->
            put("l", JSONObject().apply {
                l.remReq?.let { put("rr", it) }; l.limReq?.let { put("lr", it) }
                l.remTok?.let { put("rt", it) }; l.limTok?.let { put("lt", it) }
                l.resetReqAt?.let { put("xr", it) }; l.resetTokAt?.let { put("xt", it) }
                put("at", l.at)
            })
        }
        put("d", JSONObject().put("day", s.day.day).put("r", s.day.requests).put("t", s.day.tokens).put("x", s.day.limited))
        put("b", s.blockedUntil)
    }

    fun fromJson(o: JSONObject): State {
        val l = o.optJSONObject("l")?.let { j ->
            fun lng(k: String) = if (j.has(k)) j.optLong(k) else null
            Limits(lng("rr"), lng("lr"), lng("rt"), lng("lt"), lng("xr"), lng("xt"), j.optLong("at"))
        }
        val d = o.optJSONObject("d")?.let { Day(it.optLong("day"), it.optInt("r"), it.optLong("t"), it.optInt("x")) } ?: Day()
        return State(l, d, o.optLong("b"))
    }

    private const val KEY = "model_budget"
    private fun prefs(c: Context) = c.getSharedPreferences("assistant_prefs", Context.MODE_PRIVATE)

    @Synchronized
    fun state(c: Context): State = try { fromJson(JSONObject(prefs(c).getString(KEY, "{}") ?: "{}")) } catch (_: Exception) { State() }

    @Synchronized
    fun record(c: Context, headers: Map<String, String>, tokens: Long?, code: Int, retryMs: Long?) {
        val now = System.currentTimeMillis()
        val next = update(state(c), fromHeaders(headers, now), tokens, code, retryMs, now)
        try { prefs(c).edit().putString(KEY, toJson(next).toString()).apply() } catch (_: Exception) {}
    }

    /** Лимит Groq кончается, но есть другие модели — экономить и молчать незачем. */
    fun level(c: Context): String = level(state(c), System.currentTimeMillis()).let { if ((it == LOW || it == OUT) && ModelRouter.spare()) OK else it }
    fun blocked(c: Context): Boolean = level(c) == OUT
    /** Экономить: короткие ответы и повторные вопросы из памяти. */
    fun tight(c: Context): Boolean = level(c).let { it == LOW || it == OUT }
    fun describe(c: Context): String = when {
        !ModelRouter.spare() -> describe(state(c), System.currentTimeMillis())
        else -> "Модели: ${ModelRouter.summary()}. " + describe(state(c), System.currentTimeMillis()).let { d -> d.substring(d.indexOf("Сегодня").coerceAtLeast(0)) }
            .replace("запросов к модели", "запросов к Groq")
    }
    fun short(c: Context): String = if (level(c) == OK && level(state(c), System.currentTimeMillis()) != OK) "" else short(state(c), System.currentTimeMillis())

    /** Пользователь сам сказал «попробуй модель»: снять блок. */
    @Synchronized
    fun unblock(c: Context) { ModelRouter.wake(); val s = state(c); prefs(c).edit().putString(KEY, toJson(s.copy(blockedUntil = 0L)).toString()).apply() }
}

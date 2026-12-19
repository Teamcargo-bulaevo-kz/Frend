package com.example.assistant

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.util.Calendar

/**
 * Наблюдения без команд: события телефона (подключилась машина по Bluetooth, вставил наушники, поставил на зарядку,
 * пришёл домой в свой Wi-Fi) и твои собственные действия (какое приложение открыл, на сколько поставил будильник).
 * Содержимое переписки и экрана сюда не попадает — только названия приложений и событий, и только на телефоне.
 * Из наблюдений выводятся ситуационные привычки: «после того как подключилась машина, ты обычно открываешь навигатор».
 */
object Observations {

    /** kind: event | app | alarm; value: «bt_on:Car Kit», «YouTube», «7:00». */
    data class Obs(val at: Long, val kind: String, val value: String)

    /** Привычка по ситуации: событие → что обычно делаешь потом (в течение 10 минут). */
    data class SitHabit(val event: String, val command: String, val days: Int, val eventDays: Int, val p: Double)

    // ---------------------------------------------------------------- чистая логика

    private fun norm(t: String) = TextMatch.normalize(t).replace('ё', 'е')

    /** Событие словами: «подключилась «Car Kit»», «вставлены наушники». */
    fun eventWords(e: String): String {
        val v = e.substringAfter(':', "")
        return when (e.substringBefore(':')) {
            "bt_on" -> "подключилось Bluetooth-устройство «$v»"
            "bt_off" -> "отключилось Bluetooth-устройство «$v»"
            "hp_on" -> "подключены наушники"
            "hp_off" -> "отключены наушники"
            "charge_on" -> "телефон поставлен на зарядку"
            "charge_off" -> "телефон снят с зарядки"
            "wifi_on" -> "подключился Wi-Fi «$v»"
            "wifi_off" -> "Wi-Fi «$v» отключился"
            "place_in" -> "ты на месте «$v»"
            "place_out" -> "ты уже не на месте «$v»"
            else -> e
        }
    }

    /** То же событие недавно уже было (Bluetooth и Wi-Fi «моргают») — не записывать повторно. */
    fun isRepeat(lastAt: Long?, now: Long, windowMs: Long = 2 * 60_000L): Boolean = lastAt != null && now - lastAt in 0 until windowMs

    private fun cal(at: Long) = Calendar.getInstance().apply { timeInMillis = at }
    private fun day(at: Long): Long { val c = cal(at); return c.get(Calendar.YEAR) * 400L + c.get(Calendar.DAY_OF_YEAR) }

    /**
     * Ситуационные привычки: для каждого события — что ты делал в следующие 10 минут (удачные просьбы и открытые приложения).
     * Привычка — если так было минимум в 3 разных днях и хотя бы в половине дней, когда было событие (за 30 дней).
     */
    fun situational(obs: List<Obs>, episodes: List<Experience.Episode>, now: Long, minDays: Int = 3, minP: Double = 0.5): List<SitHabit> {
        val since = now - 30 * 86_400_000L
        val events = obs.filter { it.kind == "event" && it.at > since }
        val actions = ArrayList<Pair<Long, String>>()
        episodes.filter { it.at > since && it.ok && it.reward >= 0 && it.route !in setOf("guess", "explain", "feedback", "schedule") }
            .forEach { actions += it.at to it.prompt }
        obs.filter { it.kind == "app" && it.at > since }.forEach { actions += it.at to "открой ${it.value}" }
        actions.sortBy { it.first }
        val out = ArrayList<SitHabit>()
        for ((ev, list) in events.groupBy { it.value }) {
            val eventDays = list.map { day(it.at) }.distinct().size
            if (eventDays < minDays) continue
            val followDays = HashMap<String, MutableSet<Long>>()
            val shown = HashMap<String, String>()
            for (e in list) {
                actions.asSequence().filter { it.first - e.at in 0..600_000 }.map { it.second }.distinctBy { norm(it) }.forEach { cmd ->
                    val k = norm(cmd); if (k.isBlank() || k.split(' ').size > 10) return@forEach
                    followDays.getOrPut(k) { HashSet() } += day(e.at); shown[k] = cmd
                }
            }
            for ((k, days) in followDays) {
                val p = days.size.toDouble() / eventDays
                if (days.size >= minDays && p >= minP) out += SitHabit(ev, shown.getValue(k), days.size, eventDays, p)
            }
        }
        return out.sortedWith(compareByDescending<SitHabit> { it.p }.thenByDescending { it.days })
    }

    /** Наблюдения «открыл приложение» как эпизоды — чтобы привычки по времени учитывали и действия без команд. */
    fun asEpisodes(obs: List<Obs>): List<Experience.Episode> = obs.filter { it.kind == "app" }.map {
        Experience.Episode(it.at, "открой ${it.value}", "observed", it.value, emptyList(), true, 0.5, 0.0, "", "")
    }

    /** Самые частые приложения за период — для отчёта. */
    fun topApps(obs: List<Obs>, since: Long, k: Int = 5): List<Pair<String, Int>> =
        obs.filter { it.kind == "app" && it.at > since }.groupingBy { it.value }.eachCount().entries
            .sortedByDescending { it.value }.take(k).map { it.key to it.value }

    fun toJson(o: Obs): JSONObject = JSONObject().put("at", o.at).put("k", o.kind).put("v", o.value)
    fun parseLines(text: String): List<Obs> = text.lineSequence().mapNotNull { l ->
        if (l.isBlank()) null else try { JSONObject(l).let { Obs(it.optLong("at"), it.optString("k"), it.optString("v")) } } catch (_: Exception) { null }
    }.toList()

    // ---------------------------------------------------------------- хранение

    private const val MAX = 3000
    private fun file(c: Context) = File(OfflineBrain.dataDir(c), "наблюдения.jsonl")
    fun enabled(c: Context) = c.getSharedPreferences("assistant_prefs", Context.MODE_PRIVATE).getBoolean("observe_on", true)

    @Volatile private var cache: MutableList<Obs>? = null
    private val lastByValue = HashMap<String, Long>()

    @Synchronized
    fun all(c: Context): List<Obs> {
        cache?.let { return it }
        val l = try { file(c).takeIf { it.exists() }?.readText()?.let { parseLines(it) }.orEmpty().toMutableList() } catch (_: Exception) { mutableListOf() }
        cache = l
        return l
    }

    /** Записать наблюдение. false — повтор в пределах 2 минут или наблюдения выключены. */
    @Synchronized
    fun add(c: Context, kind: String, value: String, at: Long = System.currentTimeMillis()): Boolean {
        if (!enabled(c) || value.isBlank()) return false
        val k = "$kind|$value"
        if (isRepeat(lastByValue[k], at)) return false
        lastByValue[k] = at
        val o = Obs(at, kind, value.take(80))
        try {
            val list = all(c).toMutableList()
            list += o
            if (list.size > MAX + 300) {
                val keep = list.takeLast(MAX)
                file(c).writeText(keep.joinToString("\n") { toJson(it).toString() } + "\n")
                cache = keep.toMutableList()
            } else {
                file(c).appendText(toJson(o).toString() + "\n")
                cache = list
            }
        } catch (_: Exception) {}
        return true
    }

    fun habits(c: Context): List<SitHabit> = situational(all(c), Experience.episodes(c).takeLast(2500), System.currentTimeMillis())

    @Synchronized
    fun reload() { cache = null }

    @Synchronized
    fun eraseAll(c: Context) { try { file(c).delete() } catch (_: Exception) {}; cache = null; lastByValue.clear() }
}

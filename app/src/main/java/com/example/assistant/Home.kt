package com.example.assistant

import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.min

/**
 * Домашний экран Frend, чистая логика (есть тесты):
 *  - учится, какие приложения ты открываешь в какое время и в какие дни, и подставляет их «сейчас пригодится»;
 *  - единый поиск: приложения (по-русски и латиницей, «телеграм» = Telegram), книги, настройки, команды.
 */
object Home {

    data class Launch(val key: String, val at: Long)
    data class App(val label: String, val key: String)
    data class Hit(val kind: Kind, val title: String, val key: String, val score: Double, val subtitle: String = "")
    enum class Kind { APP, BOOK, SETTING, CONTACT, ASK }

    const val MAX_LOG = 3000
    private const val DAY = 86_400_000L

    // ---------------------------------------------------------------- журнал запусков

    fun toJson(list: List<Launch>): String = JSONArray().apply { list.takeLast(MAX_LOG).forEach { put(JSONObject().put("k", it.key).put("t", it.at)) } }.toString()

    fun fromJson(s: String): List<Launch> = try {
        val a = JSONArray(s)
        (0 until a.length()).mapNotNull { i -> a.optJSONObject(i)?.let { o -> o.optString("k").takeIf { it.isNotEmpty() }?.let { Launch(it, o.optLong("t")) } } }
    } catch (_: Exception) { emptyList() }

    private fun minuteOfDay(t: Long): Int = Calendar.getInstance().apply { timeInMillis = t }.let { it.get(Calendar.HOUR_OF_DAY) * 60 + it.get(Calendar.MINUTE) }
    private fun weekend(t: Long): Boolean = Calendar.getInstance().apply { timeInMillis = t }.get(Calendar.DAY_OF_WEEK).let { it == Calendar.SATURDAY || it == Calendar.SUNDAY }

    /**
     * Насколько приложение пригодится сейчас: каждый прошлый запуск добавляет вес, тем больше,
     * чем ближе было время суток (окно около полутора часов), чем свежее (полураспад около двух недель)
     * и если день того же типа (будни или выходные).
     */
    fun rank(log: List<Launch>, now: Long, limit: Int = 8, exclude: Set<String> = emptySet()): List<Pair<String, Double>> {
        if (log.isEmpty()) return emptyList()
        val nowMin = minuteOfDay(now)
        val nowWeekend = weekend(now)
        val score = HashMap<String, Double>()
        for (l in log) {
            if (l.key in exclude || l.at > now) continue
            val age = (now - l.at).toDouble() / DAY
            val recency = exp(-age / 20.0)
            val d = abs(minuteOfDay(l.at) - nowMin).let { min(it, 1440 - it) }.toDouble()
            val time = 0.25 + exp(-(d * d) / (2 * 90.0 * 90.0))
            val day = if (weekend(l.at) == nowWeekend) 1.0 else 0.6
            score[l.key] = (score[l.key] ?: 0.0) + recency * time * day
        }
        return score.entries.sortedByDescending { it.value }.take(limit).map { it.key to it.value }
    }

    /** Чаще всего за всё время (для пустых мест, пока мало данных). */
    fun frequent(log: List<Launch>, limit: Int = 8): List<String> =
        log.groupingBy { it.key }.eachCount().entries.sortedByDescending { it.value }.take(limit).map { it.key }

    // ---------------------------------------------------------------- поиск

    /** Совпадение названия с запросом: 1 — точно, дальше начало, начало слова, «на слух», похожее. 0 — нет. */
    fun match(label: String, query: String, aliases: List<String> = emptyList()): Double {
        val q = TextMatch.normalize(query)
        if (q.isEmpty()) return 0.0
        var best = 0.0
        for (name in listOf(label) + aliases) {
            val n = TextMatch.normalize(name)
            if (n.isEmpty()) continue
            val s = when {
                n == q -> 1.0
                n.startsWith(q) -> 0.9
                n.split(' ').any { it.startsWith(q) } -> 0.8
                q.length >= 3 && n.contains(q) -> 0.6
                else -> {
                    val kq = TextMatch.key(q); val kn = TextMatch.key(n)
                    when {
                        kq.isEmpty() || kn.isEmpty() -> 0.0
                        kn == kq -> 0.85
                        kq.length >= 3 && kn.startsWith(kq) -> 0.75
                        kq.length >= 4 && TextMatch.similarity(kn.take(kq.length + 1), kq) >= 0.75 -> 0.5
                        else -> 0.0
                    }
                }
            }
            if (s > best) best = s
        }
        return best
    }

    /** Системные настройки, до которых удобно дойти поиском: название, слова, ключ действия. */
    val SETTINGS = listOf(
        Triple("Wi-Fi", "вайфай wifi интернет сеть", "android.settings.WIFI_SETTINGS"),
        Triple("Bluetooth", "блютуз bluetooth наушники колонка", "android.settings.BLUETOOTH_SETTINGS"),
        Triple("Экран и яркость", "яркость дисплей экран тема", "android.settings.DISPLAY_SETTINGS"),
        Triple("Звук", "громкость звук мелодия рингтон", "android.settings.SOUND_SETTINGS"),
        Triple("Батарея", "батарея заряд аккумулятор энергия", "android.intent.action.POWER_USAGE_SUMMARY"),
        Triple("Приложения", "приложения программы", "android.settings.APPLICATION_SETTINGS"),
        Triple("Память", "память хранилище место", "android.settings.INTERNAL_STORAGE_SETTINGS"),
        Triple("Местоположение", "геолокация gps местоположение", "android.settings.LOCATION_SOURCE_SETTINGS"),
        Triple("Мобильная сеть", "мобильный интернет сим данные", "android.settings.DATA_ROAMING_SETTINGS"),
        Triple("Уведомления", "уведомления оповещения", "android.settings.NOTIFICATION_SETTINGS"),
        Triple("Дата и время", "время дата часы будильник", "android.settings.DATE_SETTINGS"),
        Triple("Язык и ввод", "язык клавиатура ввод", "android.settings.LOCALE_SETTINGS"),
        Triple("Режим полёта", "самолет полет авиарежим", "android.settings.AIRPLANE_MODE_SETTINGS"),
        Triple("Точка доступа", "точка доступа раздать интернет модем", "android.settings.WIRELESS_SETTINGS"),
        Triple("Безопасность", "пароль отпечаток блокировка безопасность", "android.settings.SECURITY_SETTINGS"),
        Triple("Спец. возможности", "специальные возможности доступность", "android.settings.ACCESSIBILITY_SETTINGS"),
        Triple("Все настройки", "настройки параметры", "android.settings.SETTINGS")
    )

    /**
     * Единый поиск. Приложения выше, если ты их часто открываешь ([usage] — ключ → вес из [rank]).
     * Последняя строка всегда «Спросить Frend», если запрос похож на фразу или ничего не нашлось.
     */
    fun search(query: String, apps: List<App>, books: List<Pair<String, String>>, usage: Map<String, Double>,
               aliases: (String) -> List<String> = { emptyList() }, limit: Int = 12): List<Hit> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val out = ArrayList<Hit>()
        val maxUse = usage.values.maxOrNull()?.takeIf { it > 0 } ?: 1.0
        for (a in apps) {
            val m = match(a.label, q, aliases(a.label))
            if (m > 0) out += Hit(Kind.APP, a.label, a.key, m + 0.15 * ((usage[a.key] ?: 0.0) / maxUse))
        }
        for ((id, label) in books) {
            val m = match(label, q)
            if (m >= 0.6) out += Hit(Kind.BOOK, label, id, m - 0.1, "книга")
        }
        for ((title, words, action) in SETTINGS) {
            val m = maxOf(match(title, q), match(words, q).let { if (it >= 0.8) it - 0.05 else if (it >= 0.6) it - 0.1 else 0.0 })
            if (m > 0) out += Hit(Kind.SETTING, title, action, m - 0.15, "настройки")
        }
        val sorted = out.sortedByDescending { it.score }.take(limit).toMutableList()
        val words = TextMatch.normalize(q).split(' ').size
        if (words >= 2 || sorted.isEmpty() || sorted.first().score < 0.8) sorted += Hit(Kind.ASK, "Спросить Frend: «$q»", q, 0.0)
        return sorted
    }

    // ---------------------------------------------------------------- приветствие

    fun greeting(now: Long): String = when (minuteOfDay(now) / 60) {
        in 5..11 -> "Доброе утро"
        in 12..17 -> "Добрый день"
        in 18..23 -> "Добрый вечер"
        else -> "Доброй ночи"
    }
}

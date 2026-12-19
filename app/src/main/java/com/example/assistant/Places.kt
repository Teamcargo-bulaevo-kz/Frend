package com.example.assistant

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.Looper
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Места: «запомни это место как дом», «когда приду домой, напомни купить хлеб», «когда уйду с работы, напомни позвонить маме»,
 * «когда приду на работу, включи беззвучный». Приход и уход определяются по геопозиции (раз в 10 минут, без лишнего расхода:
 * сначала последняя известная точка) и по Wi-Fi места. Приход и уход — события для ситуаций («place_in:дом»).
 * Координаты хранятся только на телефоне. Чистая часть (расстояние, разбор фраз, приход/уход) проверяется тестами.
 */
object Places {

    data class Place(val id: String, val name: String, val lat: Double, val lon: Double, val radius: Int = 150, val wifi: List<String> = emptyList())

    /** Напоминание по месту: arrive — при приходе (иначе при уходе). */
    data class Reminder(val id: String, val place: String, val text: String, val arrive: Boolean, val created: Long)

    sealed class Cmd {
        data class Save(val name: String) : Cmd()
        data class Remind(val place: String, val text: String, val arrive: Boolean) : Cmd()
        data class Rule(val place: String, val command: String, val arrive: Boolean) : Cmd()
        object Open : Cmd()
        data class Forget(val name: String) : Cmd()
    }

    val radii = listOf(100, 150, 300, 500, 1000)

    // ---------------------------------------------------------------- чистая логика

    /** Расстояние между точками в метрах (гаверсинус). */
    fun distanceM(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6_371_000.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2) * sin(dLat / 2) + cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLon / 2) * sin(dLon / 2)
        return 2 * r * atan2(sqrt(a), sqrt(1 - a))
    }

    private val prepositions = setOf("в", "во", "на", "с", "со", "из", "у", "к", "ко", "до", "от", "около", "возле", "мой", "моя", "мое", "мою", "свой", "свою")
    private val forms = mapOf(
        "домой" to "дом", "дома" to "дом", "доме" to "дом", "домашний" to "дом",
        "работу" to "работа", "работе" to "работа", "работы" to "работа",
        "дачу" to "дача", "даче" to "дача", "дачи" to "дача",
        "школу" to "школа", "школе" to "школа", "школы" to "школа",
        "офисе" to "офис", "офиса" to "офис",
        "магазине" to "магазин", "магазина" to "магазин",
        "зал" to "спортзал", "зале" to "спортзал", "спортзале" to "спортзал", "спортзала" to "спортзал"
    )

    /** «домой», «на работу», «с работы», «у магазина» → «дом», «работа», «магазин». */
    fun canonName(raw: String): String {
        val words = TextMatch.normalize(raw).replace('ё', 'е').split(' ').filter { it.isNotBlank() }
        val rest = words.dropWhile { it in prepositions }
        if (rest.isEmpty()) return ""
        val joined = rest.joinToString(" ")
        forms[joined]?.let { return it }
        return rest.map { forms[it] ?: it }.joinToString(" ")
    }

    private fun stemEq(a: String, b: String): Boolean {
        if (a == b) return true
        val common = a.zip(b).takeWhile { it.first == it.second }.size
        val shorter = minOf(a.length, b.length)
        return shorter >= 3 && common >= maxOf(3, shorter - 2)
    }

    /** «дом» → «домой», «работа» → «на работу»: для примеров фраз. */
    fun whereTo(name: String): String = when (name) {
        "дом" -> "домой"; "работа" -> "на работу"; "дача" -> "на дачу"; "школа" -> "в школу"; "спортзал" -> "в спортзал"
        "магазин" -> "в магазин"; "офис" -> "в офис"; else -> "в «$name»"
    }

    /** Место по названию из фразы (с учётом падежей). */
    fun find(places: List<Place>, raw: String): Place? {
        val c = canonName(raw)
        if (c.isEmpty()) return null
        places.firstOrNull { canonName(it.name) == c }?.let { return it }
        return places.firstOrNull { p ->
            val a = canonName(p.name).split(' ')
            val b = c.split(' ')
            a.size == b.size && a.zip(b).all { (x, y) -> stemEq(x, y) }
        }
    }

    /**
     * Приход и уход по новой точке. Вход — внутри радиуса, выход — дальше радиуса плюс запас (не меньше 100 м
     * и не меньше точности точки): так граница не «дребезжит». Неточные точки (хуже 500 м) не меняют ничего.
     * @return новое множество мест «я здесь» и события (имя, true — пришёл)
     */
    fun transitions(places: List<Place>, inside: Set<String>, lat: Double, lon: Double, accuracy: Float): Pair<Set<String>, List<Pair<String, Boolean>>> {
        if (accuracy > 500f) return inside to emptyList()
        val now = inside.toMutableSet()
        val events = ArrayList<Pair<String, Boolean>>()
        for (p in places) {
            val d = distanceM(lat, lon, p.lat, p.lon)
            val isIn = p.id in inside
            if (!isIn && d <= p.radius) { now += p.id; events += p.name to true }
            else if (isIn && d > p.radius + maxOf(100.0, accuracy.toDouble())) { now -= p.id; events += p.name to false }
        }
        now.retainAll(places.map { it.id }.toSet())
        return now to events
    }

    /** Wi-Fi места подключился: пришёл. (Отключение Wi-Fi ещё не уход: уход проверяется по геопозиции.) */
    fun wifiArrivals(places: List<Place>, inside: Set<String>, ssid: String): List<Place> =
        if (ssid.isBlank()) emptyList() else places.filter { it.id !in inside && it.wifi.any { w -> w.equals(ssid, ignoreCase = true) } }

    /** Какие напоминания сработали на события. */
    fun due(reminders: List<Reminder>, places: List<Place>, events: List<Pair<String, Boolean>>): List<Reminder> =
        reminders.filter { r ->
            val p = find(places, r.place) ?: return@filter false
            events.any { (name, arrive) -> name == p.name && arrive == r.arrive }
        }

    fun event(name: String, arrive: Boolean) = (if (arrive) "place_in:" else "place_out:") + name

    private fun n(t: String) = TextMatch.normalize(t).replace('ё', 'е')
    private const val ARRIVE = "приду|приеду|доберусь|буду|окажусь|зайду|подъеду|вернусь|приду обратно"
    private const val LEAVE = "уйду|уеду|выйду|выеду|поеду|пойду"
    private const val VERBS = "включи|выключи|отключи|открой|запусти|поставь|сделай|переключи|убавь|прибавь|убери|пришли|напиши|позвони"
    private val saveRe = Regex("^(?:запомни|сохрани|отметь|запиши)(?: это| текущее| мое| мое текущее| где я| мое местоположение)? (?:место|местоположение|точку)(?: как| под названием| с названием)? (.+)$")
    private val remindA = Regex("^(?:когда|как|если) (?:я )?(?:$ARRIVE) (.+?) (?:напомни(?: мне)?|скажи мне|напиши мне)(?: что| чтобы| о том что)? (.+)$")
    private val remindL = Regex("^(?:когда|как|если) (?:я )?(?:$LEAVE) (.+?) (?:напомни(?: мне)?|скажи мне|напиши мне)(?: что| чтобы| о том что)? (.+)$")
    private val remindA2 = Regex("^напомни(?: мне)? (.+?) (?:когда|как) (?:я )?(?:$ARRIVE) (.+)$")
    private val remindL2 = Regex("^напомни(?: мне)? (.+?) (?:когда|как) (?:я )?(?:$LEAVE) (.+)$")
    private val ruleA = Regex("^(?:когда|как|если) (?:я )?(?:$ARRIVE) (.+?) ((?:$VERBS)(?: .+)?)$")
    private val ruleL = Regex("^(?:когда|как|если) (?:я )?(?:$LEAVE) (.+?) ((?:$VERBS)(?: .+)?)$")
    private val forgetRe = Regex("^(?:забудь|удали|сотри) (?:место|точку) (.+)$")

    /** Разбор фразы про места. null — не про места. */
    fun parse(text: String): Cmd? {
        val t = n(text)
        if (t in setOf("мои места", "покажи мои места", "открой места", "напоминания по месту", "мои напоминания по месту", "места")) return Cmd.Open
        saveRe.matchEntire(t)?.let { m -> canonName(m.groupValues[1]).takeIf { it.isNotBlank() && it.length <= 30 }?.let { return Cmd.Save(it) } }
        forgetRe.matchEntire(t)?.let { m -> canonName(m.groupValues[1]).takeIf { it.isNotBlank() }?.let { return Cmd.Forget(it) } }
        remindA.matchEntire(t)?.let { m -> return remind(m.groupValues[1], m.groupValues[2], true) }
        remindL.matchEntire(t)?.let { m -> return remind(m.groupValues[1], m.groupValues[2], false) }
        remindA2.matchEntire(t)?.let { m -> return remind(m.groupValues[2], m.groupValues[1], true) }
        remindL2.matchEntire(t)?.let { m -> return remind(m.groupValues[2], m.groupValues[1], false) }
        ruleA.matchEntire(t)?.let { m -> canonName(m.groupValues[1]).takeIf { it.isNotBlank() && it.split(' ').size <= 3 }?.let { return Cmd.Rule(it, m.groupValues[2], true) } }
        ruleL.matchEntire(t)?.let { m -> canonName(m.groupValues[1]).takeIf { it.isNotBlank() && it.split(' ').size <= 3 }?.let { return Cmd.Rule(it, m.groupValues[2], false) } }
        return null
    }

    private fun remind(place: String, what: String, arrive: Boolean): Cmd? {
        val p = canonName(place)
        if (p.isBlank() || p.split(' ').size > 3 || what.isBlank()) return null
        return Cmd.Remind(p, what.trim(), arrive)
    }

    fun placesJson(list: List<Place>) = JSONArray().apply {
        list.forEach { p -> put(JSONObject().put("id", p.id).put("n", p.name).put("lat", p.lat).put("lon", p.lon).put("r", p.radius).put("w", JSONArray(p.wifi))) }
    }
    fun parsePlaces(a: JSONArray) = (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map { o ->
        Place(o.optString("id"), o.optString("n"), o.optDouble("lat"), o.optDouble("lon"), o.optInt("r", 150),
            o.optJSONArray("w")?.let { w -> (0 until w.length()).map { w.optString(it) }.filter { it.isNotBlank() } } ?: emptyList())
    }
    fun remindersJson(list: List<Reminder>) = JSONArray().apply {
        list.forEach { r -> put(JSONObject().put("id", r.id).put("p", r.place).put("t", r.text).put("a", r.arrive).put("c", r.created)) }
    }
    fun parseReminders(a: JSONArray) = (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map { o ->
        Reminder(o.optString("id"), o.optString("p"), o.optString("t"), o.optBoolean("a", true), o.optLong("c"))
    }

    fun describe(r: Reminder) = (if (r.arrive) "когда придёшь" else "когда уйдёшь") + " (${r.place}): ${r.text}"

    // ---------------------------------------------------------------- хранение

    private fun file(c: Context) = File(OfflineBrain.dataDir(c), "места.json")

    @Synchronized
    private fun load(c: Context): JSONObject = try { JSONObject(file(c).readText()) } catch (_: Exception) { JSONObject() }

    @Synchronized
    private fun store(c: Context, o: JSONObject) { try { file(c).writeText(o.toString(1)) } catch (_: Exception) {} }

    fun places(c: Context): List<Place> = load(c).optJSONArray("places")?.let { parsePlaces(it) } ?: emptyList()
    fun reminders(c: Context): List<Reminder> = load(c).optJSONArray("reminders")?.let { parseReminders(it) } ?: emptyList()
    fun inside(c: Context): Set<String> = load(c).optJSONArray("inside")?.let { a -> (0 until a.length()).map { a.optString(it) }.toSet() } ?: emptySet()

    @Synchronized
    private fun update(c: Context, places: List<Place>? = null, reminders: List<Reminder>? = null, inside: Set<String>? = null) {
        val o = load(c)
        places?.let { o.put("places", placesJson(it)) }
        reminders?.let { o.put("reminders", remindersJson(it)) }
        inside?.let { o.put("inside", JSONArray(it.toList())) }
        store(c, o)
    }

    fun savePlace(c: Context, p: Place) = update(c, places = places(c).filterNot { it.id == p.id || canonName(it.name) == canonName(p.name) } + p)
    fun removePlace(c: Context, id: String) = update(c, places = places(c).filterNot { it.id == id }, inside = inside(c) - id)
    fun setRadius(c: Context, id: String, r: Int) = update(c, places = places(c).map { if (it.id == id) it.copy(radius = r) else it })
    fun addReminder(c: Context, r: Reminder) = update(c, reminders = reminders(c) + r)
    fun removeReminder(c: Context, id: String) = update(c, reminders = reminders(c).filterNot { it.id == id })

    // ---------------------------------------------------------------- геопозиция

    fun hasLocation(c: Context) = listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        .any { ContextCompat.checkSelfPermission(c, it) == PackageManager.PERMISSION_GRANTED }

    /** Без него Android не даёт геопозицию, пока Frend свёрнут. */
    fun hasBackground(c: Context) = Build.VERSION.SDK_INT < 29 ||
        ContextCompat.checkSelfPermission(c, Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    fun lastKnown(c: Context): Location? {
        if (!hasLocation(c)) return null
        val lm = c.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
        return listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)
            .mapNotNull { p -> try { lm.getLastKnownLocation(p) } catch (_: Exception) { null } }
            .maxByOrNull { it.time }
    }

    /** Свежая точка (ждёт до timeoutMs). Вызывать не из главного потока. */
    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    fun fresh(c: Context, timeoutMs: Long = 15_000L, precise: Boolean = false): Location? {
        if (!hasLocation(c)) return null
        val lm = c.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
        val providers = (if (precise) listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER) else listOf(LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER))
            .filter { try { lm.isProviderEnabled(it) } catch (_: Exception) { false } }
        val provider = providers.firstOrNull() ?: return lastKnown(c)
        val latch = CountDownLatch(1)
        var result: Location? = null
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                lm.getCurrentLocation(provider, null, ContextCompat.getMainExecutor(c)) { l -> result = l; latch.countDown() }
            } else {
                lm.requestSingleUpdate(provider, object : android.location.LocationListener {
                    override fun onLocationChanged(l: Location) { result = l; latch.countDown() }
                    @Deprecated("Deprecated in Java") override fun onStatusChanged(p: String?, s: Int, e: android.os.Bundle?) {}
                    override fun onProviderEnabled(p: String) {}
                    override fun onProviderDisabled(p: String) { latch.countDown() }
                }, Looper.getMainLooper())
            }
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {}
        return result ?: lastKnown(c)
    }

    // ---------------------------------------------------------------- команды

    /** Выполнить команду про места (из чата или голосом). Вызывать не из главного потока. */
    fun run(c: Context, cmd: Cmd): String {
        val app = c.applicationContext
        return when (cmd) {
            Cmd.Open -> {
                PhoneActions.launch(app, android.content.Intent(app, PlacesActivity::class.java).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                val p = places(app); val r = reminders(app)
                if (p.isEmpty()) "Мест пока нет. Когда будешь дома, скажи «запомни это место как дом». Открыл «Места»."
                else "Места: " + p.joinToString(", ") { it.name } + (if (r.isNotEmpty()) ". Напоминаний по месту: ${r.size}" else "") + ". Открыл «Места»."
            }
            is Cmd.Save -> {
                if (!hasLocation(app)) return "Чтобы запомнить место, нужен доступ к геопозиции. Скажи «покажи разрешения» → «Местоположение»."
                val loc = fresh(app, 20_000L, precise = true) ?: return "Не получилось узнать, где ты: включи геолокацию в шторке и повтори."
                if (System.currentTimeMillis() - loc.time > 30 * 60_000L) return "Геопозиция устарела (больше получаса). Включи геолокацию и повтори через минуту."
                val ssid = try { ContextSense.current(app).ssid } catch (_: Exception) { "" }
                val old = find(places(app), cmd.name)
                val p = Place(old?.id ?: System.currentTimeMillis().toString(36), cmd.name, loc.latitude, loc.longitude, old?.radius ?: 150,
                    ((old?.wifi ?: emptyList()) + listOfNotNull(ssid.takeIf { it.isNotBlank() })).distinct())
                savePlace(app, p)
                update(app, inside = inside(app) + p.id)
                "Запомнил место «${cmd.name}» (точность около ${loc.accuracy.toInt()} м, радиус ${p.radius} м" +
                    (if (ssid.isNotBlank()) ", Wi-Fi «$ssid»" else "") + "). Теперь можно: «когда приду ${whereTo(cmd.name)}, напомни …»." +
                    (if (!hasBackground(app)) " Чтобы срабатывало, когда Frend свёрнут, выдай «Геопозиция в фоне» в «Доступах»." else "")
            }
            is Cmd.Forget -> {
                val p = find(places(app), cmd.name) ?: return "Места «${cmd.name}» нет. Мои места: ${places(app).joinToString(", ") { it.name }.ifBlank { "пока ни одного" }}."
                removePlace(app, p.id)
                "Забыл место «${p.name}». Напоминания для него остались: сработают, если запомнишь его снова."
            }
            is Cmd.Remind -> {
                addReminder(app, Reminder(System.currentTimeMillis().toString(36), cmd.place, cmd.text, cmd.arrive, System.currentTimeMillis()))
                val known = find(places(app), cmd.place)
                "Напомню «${cmd.text}», ${if (cmd.arrive) "когда придёшь" else "когда уйдёшь"} (${cmd.place})." +
                    if (known == null) " Место «${cmd.place}» я ещё не знаю: когда будешь там, скажи «запомни это место как ${cmd.place}»." else ""
            }
            is Cmd.Rule -> {
                Situations.add(app, event(find(places(app), cmd.place)?.name ?: cmd.place, cmd.arrive), cmd.command, "auto")
                "Хорошо: ${if (cmd.arrive) "когда придёшь" else "когда уйдёшь"} (${cmd.place}) — «${cmd.command}». Поменять — «мои ситуации» или «Места»." +
                    if (find(places(app), cmd.place) == null) " Место «${cmd.place}» я ещё не знаю: скажи там «запомни это место как ${cmd.place}»." else ""
            }
        }
    }

    // ---------------------------------------------------------------- проверка прихода и ухода

    @Volatile private var lastCheck = 0L

    /** Раз в 10 минут (из фоновой службы). force — проверить сейчас. Вызывать не из главного потока. */
    fun tick(c: Context, force: Boolean = false) {
        val app = c.applicationContext
        val list = places(app)
        if (list.isEmpty() || !hasLocation(app)) return
        val now = System.currentTimeMillis()
        val every = if (PowerMode.current(app) == PowerMode.ECO) 30 * 60_000L else 9 * 60_000L
        if (!force && now - lastCheck < every) return
        lastCheck = now
        // Есть что делать при приходе или уходе — точка посвежее; иначе хватает последней известной
        val needFresh = reminders(app).isNotEmpty() || Situations.rules(app).any { it.event.startsWith("place_") && it.mode != "off" }
        val known = lastKnown(app)
        val loc = if (needFresh && (known == null || now - known.time > 5 * 60_000L)) fresh(app) else known
        loc ?: return
        if (now - loc.time > 60 * 60_000L) return
        apply(app, transitions(list, inside(app), loc.latitude, loc.longitude, if (loc.hasAccuracy()) loc.accuracy else 200f))
    }

    /** Подключился Wi-Fi места: пришёл сразу, не дожидаясь геопозиции. */
    fun onWifi(c: Context, ssid: String) {
        val app = c.applicationContext
        val list = places(app)
        val ins = inside(app)
        val arrived = wifiArrivals(list, ins, ssid)
        if (arrived.isEmpty()) return
        apply(app, (ins + arrived.map { it.id }) to arrived.map { it.name to true })
    }

    private fun apply(app: Context, result: Pair<Set<String>, List<Pair<String, Boolean>>>) {
        val (nowInside, events) = result
        update(app, inside = nowInside)
        if (events.isEmpty()) return
        val fired = due(reminders(app), places(app), events)
        if (fired.isNotEmpty()) {
            update(app, reminders = reminders(app).filterNot { r -> fired.any { it.id == r.id } })
            fired.forEach { r -> ReminderReceiver.notify(app, r.text, "📍 " + (if (r.arrive) "На месте" else "Уходишь") + ": ${r.place}") }
        }
        events.forEach { (name, arrive) -> try { Situations.onEvent(app, event(name, arrive)) } catch (_: Exception) {} }
    }
}

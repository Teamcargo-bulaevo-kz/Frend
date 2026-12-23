package com.example.assistant

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import androidx.core.app.NotificationManagerCompat
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * «Проверь, всё ли работает»: доступы, Shizuku, микрофон и распознавание, голос, сеть, модель и её лимит,
 * уведомления, фоновая служба, батарея, место, падения. Запускается сама после каждого обновления
 * (MainActivity) и по команде; у каждой проблемы — кнопка «Исправить» (HealthActivity).
 * Чистая часть (уровни, итог, хранение) проверяется тестами.
 */
object HealthCheck {

    const val OK = "ok"
    const val WARN = "warn"
    const val FAIL = "fail"

    /** fix — что делает кнопка «Исправить»: "access:<id>", "shizuku", "tts", "network", "service", "storage", "crash", "modes", "models". */
    data class Item(val id: String, val icon: String, val title: String, val level: String, val detail: String, val fix: String? = null) {
        val ok: Boolean get() = level == OK
    }

    // ---------------------------------------------------------------- чистая логика

    fun sorted(list: List<Item>) = list.sortedBy { when (it.level) { FAIL -> 0; WARN -> 1; else -> 2 } }

    fun headline(list: List<Item>): String {
        val fail = list.count { it.level == FAIL }
        val warn = list.count { it.level == WARN }
        return when {
            fail == 0 && warn == 0 -> "Всё работает: ${list.size} проверок пройдено."
            fail == 0 -> "Работает, есть $warn ${if (warn == 1) "замечание" else "замечания"}."
            else -> "Не работает: $fail" + (if (warn > 0) ", замечаний: $warn" else "") + "."
        }
    }

    fun mark(level: String) = when (level) { OK -> "✅"; WARN -> "⚠️"; else -> "❌" }

    fun text(list: List<Item>): String = headline(list) + "\n" +
        sorted(list).joinToString("\n") { "${mark(it.level)} ${it.title}: ${it.detail}" } +
        if (list.any { !it.ok }) "\nИсправить — кнопками в «Проверке» (меню → Настройки)." else ""

    fun toJson(list: List<Item>) = JSONArray().apply {
        list.forEach { put(JSONObject().put("id", it.id).put("i", it.icon).put("t", it.title).put("l", it.level).put("d", it.detail).put("f", it.fix ?: "")) }
    }
    fun parse(a: JSONArray) = (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map {
        Item(it.optString("id"), it.optString("i"), it.optString("t"), it.optString("l"), it.optString("d"), it.optString("f").ifBlank { null })
    }

    // ---------------------------------------------------------------- проверки (телефон)

    /** Все проверки. Вызывать не из главного потока (ждёт голос до 4 с и модель). */
    suspend fun run(c: Context, pingModel: Boolean): List<Item> {
        val app = c.applicationContext
        val out = ArrayList<Item>()
        fun add(i: Item) { out += i }

        // Доступы для основного
        val missing = Access.items.filter { it.main && !AccessCheck.granted(app, it.id) }
        add(if (missing.isEmpty()) Item("access", "🔐", "Доступы", OK, "всё основное выдано")
            else Item("access", "🔐", "Доступы", FAIL, "не хватает: " + missing.joinToString(", ") { it.title.lowercase() }, "access:${missing.first().id}"))

        // Shizuku (по желанию)
        val shizuku = try { AccessCheck.shizukuReady(app) } catch (_: Throwable) { false }
        add(if (shizuku) Item("shizuku", "⚡", "Shizuku", OK, "работает: переключения и доступы без экранов настроек")
            else Item("shizuku", "⚡", "Shizuku", WARN, try { ShizukuShell.state(app).text.lowercase() } catch (_: Throwable) { "не запущен" } + ". Без него всё основное работает, но часть переключений идёт через шторку", "shizuku"))

        // Микрофон и распознавание
        val micPerm = AccessCheck.granted(app, "mic")
        val recog = try { SpeechRecognizer.isRecognitionAvailable(app) } catch (_: Exception) { false }
        add(when {
            !micPerm -> Item("mic", "🎙", "Микрофон", FAIL, "нет разрешения", "access:mic")
            !recog -> Item("mic", "🎙", "Распознавание речи", FAIL, "на телефоне нет службы распознавания (обычно это приложение Google)", null)
            else -> Item("mic", "🎙", "Микрофон и распознавание", OK, "готовы")
        })

        // Голос
        add(ttsCheck(app))

        // Сеть
        val online = try {
            val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            cm.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        } catch (_: Exception) { false }
        add(if (online) Item("network", "🌐", "Интернет", OK, "есть")
            else Item("network", "🌐", "Интернет", WARN, "нет связи: работают только команды телефона, музыка, навыки и база знаний", "network"))

        // Модель и лимит
        add(modelCheck(app, online && pingModel))

        // Уведомления
        val notif = try { NotificationManagerCompat.from(app).areNotificationsEnabled() } catch (_: Exception) { true }
        add(if (notif) Item("notify", "🔔", "Уведомления", OK, "разрешены")
            else Item("notify", "🔔", "Уведомления", FAIL, "запрещены: напоминания и сводки не придут", "access:notify"))

        // Фоновая служба
        val bgWanted = app.getSharedPreferences("assistant_prefs", Context.MODE_PRIVATE).getBoolean("quick_access_enabled", true)
        add(when {
            AssistantService.isRunning -> Item("service", "🛰", "Фоновая служба", OK, "работает: ситуации, места, «что я пропустил»")
            bgWanted -> Item("service", "🛰", "Фоновая служба", WARN, "не запущена: места, ситуации и «что я пропустил» ждут её", "service")
            else -> Item("service", "🛰", "Фоновая служба", WARN, "выключена в настройках («Кнопка ассистента в шторке»): места и ситуации не работают", "service")
        })

        // Батарея
        val battery = AccessCheck.granted(app, "battery")
        add(if (battery) Item("battery", "🔋", "Батарея", OK, "Frend не усыпляется")
            else Item("battery", "🔋", "Батарея", WARN, "Android может усыплять Frend: слово активации и запланированное могут опаздывать", "access:battery"))

        // Место
        val free = try { android.os.StatFs(app.filesDir.absolutePath).availableBytes } catch (_: Exception) { -1L }
        add(when {
            free in 0 until 300L * 1024 * 1024 -> Item("storage", "💾", "Место", FAIL, "свободно ${Storage.size(free)}: может не хватить для записи", "storage")
            free in 0 until 1024L * 1024 * 1024 -> Item("storage", "💾", "Место", WARN, "свободно ${Storage.size(free)}", "storage")
            free < 0 -> Item("storage", "💾", "Место", WARN, "не удалось узнать", "storage")
            else -> Item("storage", "💾", "Место", OK, "свободно ${Storage.size(free)}")
        })

        // Падения
        val crash = try { CrashLog.pending(app) } catch (_: Exception) { null }
        if (crash != null) add(Item("crash", "💥", "Падение", WARN, "Frend недавно упал: " + (try { CrashLog.headline(crash) } catch (_: Exception) { "" }), "crash"))

        return out
    }

    private fun ttsCheck(app: Context): Item {
        val latch = CountDownLatch(1)
        var status = TextToSpeech.ERROR
        var engine: TextToSpeech? = null
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        // Синтезатор создаём в главном потоке, ждём здесь (до 4 с)
        main.post {
            try { engine = TextToSpeech(app) { s -> status = s; latch.countDown() } } catch (_: Exception) { latch.countDown() }
        }
        try {
            latch.await(4, TimeUnit.SECONDS)
            val e = engine
            if (status != TextToSpeech.SUCCESS || e == null) return Item("tts", "🗣", "Голос", FAIL, "синтез речи не запустился", "tts")
            val ru = try { e.isLanguageAvailable(Locale("ru", "RU")) } catch (_: Exception) { TextToSpeech.LANG_NOT_SUPPORTED }
            return if (ru >= TextToSpeech.LANG_AVAILABLE) Item("tts", "🗣", "Голос", OK, "русский голос есть")
            else Item("tts", "🗣", "Голос", WARN, "нет русского голоса: установи его в настройках синтеза речи", "tts")
        } catch (_: Exception) {
            return Item("tts", "🗣", "Голос", FAIL, "синтез речи недоступен", "tts")
        } finally {
            main.post { try { engine?.shutdown() } catch (_: Exception) {} }
        }
    }

    private suspend fun modelCheck(app: Context, ping: Boolean): Item {
        if (!ModelRouter.any()) return Item("model", "🤖", "Модель", FAIL, "нет ни одного ключа: работаю только без модели", "models")
        if (OfflineBrain.mode(app) == "offline") return Item("model", "🤖", "Модель", WARN, "выбран мозг «Без интернета»: модель не спрашиваю", "modes")
        val level = ModelBudget.level(app)
        if (level == ModelBudget.OUT) return Item("model", "🤖", "Модель", WARN, ModelBudget.describe(app).substringBefore(" Сегодня"), "modes")
        if (ping) {
            try {
                val r = GroqClient(ModelRouter.key(ModelRoutes.GROQ), app).sendConversation(
                    JSONArray().put(JSONObject().put("role", "user").put("content", "Ответь одним словом: готов")), null, effort = "low", maxTokens = 300)
                if (r is GroqResult.FinalText && r.text.isBlank()) return Item("model", "🤖", "Модель", WARN, "ответила пусто", "modes")
            } catch (e: Exception) {
                return Item("model", "🤖", "Модель", FAIL, FriendlyError.text(e).take(140), "models")
            }
        }
        return Item("model", "🤖", "Модель", if (level == ModelBudget.LOW) WARN else OK,
            (if (ping) "отвечает. " else "") + ModelBudget.describe(app).substringBefore(" Сегодня"), if (level == ModelBudget.LOW) "modes" else null)
    }

    // ---------------------------------------------------------------- последний результат

    private fun prefs(c: Context) = c.getSharedPreferences("assistant_prefs", Context.MODE_PRIVATE)

    fun save(c: Context, list: List<Item>) {
        prefs(c).edit().putString("health_last", toJson(list).toString()).putLong("health_at", System.currentTimeMillis()).apply()
    }

    fun last(c: Context): Pair<List<Item>, Long>? {
        return try {
            val raw = prefs(c).getString("health_last", null) ?: return null
            parse(JSONArray(raw)) to prefs(c).getLong("health_at", 0L)
        } catch (_: Exception) { null }
    }
}

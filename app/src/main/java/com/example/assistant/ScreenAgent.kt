package com.example.assistant

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.coroutines.coroutineContext

/**
 * «Управление экраном»: ассистент сам видит экран (элементы, текст, при необходимости снимок), решает, что нажать,
 * и делает: открывает приложения, нажимает кнопки, вводит текст, листает, ждёт, читает, отправляет.
 *
 * Как думает: по кругу «посмотреть → попросить модель → выполнить». Модель отвечает не одним нажатием, а маленьким
 * сценарием ([AgentScript]): для повторяющегося («листай ленту 30 раз каждые 6 секунд») — сразу цикл, который
 * выполняется на телефоне без новых запросов. Удачный сценарий можно сохранить («сохрани как сценарий утро»)
 * и запускать потом без модели («запусти сценарий утро»); файлы — в Assistant/Сценарии.
 *
 * Режим (вкл/выкл — плитка «Управление экраном», кнопка в чате, у края экрана «🤖»): просьбы-действия сразу идут
 * сюда, разговор голосом не закрывается — можно давать задания одно за другим. Без режима работает по команде
 * «на экране …» и через функцию screen_agent модели (например, по расписанию: «через 5 минут пролистай ленту»).
 * Не платит, не удаляет и не вводит пароли без прямой просьбы; «Стоп» — на полоске сверху или голосом.
 */
object ScreenAgent {

    private const val PREFS = "assistant_prefs"
    private const val KEY_MODE = "agent_mode"
    private const val MAX_ROUNDS = 25

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    @Volatile private var stopRequested = false
    /** Учебная попытка: дойти до цели, но последнее необратимое (отправить, позвонить) не делать. */
    @Volatile var practice = false

    /** «Дальше» во время просмотра — не ждать конца ролика. */
    @Volatile private var skipRequested = false

    fun skipWait() { skipRequested = true }

    /** Сколько смотреть ролик, если приложение не показывает прогресс (секунды, настройка). */
    fun feedSeconds(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt("feed_seconds", 25).coerceIn(5, 180)
    @Volatile var running = false
        private set

    /** Последний выполненный сценарий — для «сохрани как сценарий …». */
    @Volatile private var lastScript: List<AgentScript.Step> = emptyList()
    @Volatile private var lastGoal = ""

    fun mode(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_MODE, false)

    /** Включает режим: кнопка «🤖» у края экрана и разговор голосом. */
    fun setMode(context: Context, on: Boolean): String {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_MODE, on).apply()
        if (on) Privacy.setScreenAllowed(context, true)
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            ScreenOverlay.setBubble(context, on || ScreenAssist.live(context))
            ScreenOverlay.refreshBubble(context)
        }
        if (AssistantAccessibilityService.instance == null) return needService()
        if (on && WakeWordService.hasMicPermission(context)) WakeWordService.startDialog(context)
        return if (on) "Управление экраном включено: говори, что сделать — «открой ютуб и включи музыку», «листай ленту», «ответь Максиму „хорошо“». Остановить — «стоп» или кнопка на полоске сверху."
        else { stop(); "Управление экраном выключено" }
    }

    fun toggle(context: Context): Boolean { val on = !mode(context); setMode(context, on); return on }

    fun stop() {
        stopRequested = true
        android.os.Handler(android.os.Looper.getMainLooper()).post { ScreenOverlay.removeAgentBar() }
    }

    private fun needService() = "Нужна служба специальных возможностей «Assistant» (Настройки → Специальные возможности или «Выдать все разрешения через Shizuku»)."

    // ---------------------------------------------------------------- когда браться

    private val explicitPrefixes = listOf("на экране", "сделай на экране", "управляй экраном", "управление экраном", "агент", "сделай сам", "сделай за меня")

    /** «На экране открой…» — убираем приставку. null — приставки нет. */
    fun explicitGoal(prompt: String): String? {
        val t = TextMatch.normalize(prompt)
        val p = explicitPrefixes.firstOrNull { t.startsWith("$it ") } ?: return null
        return t.removePrefix(p).trim().takeIf { it.length > 2 }
    }

    /** Режим включён и это просьба-действие на экране, а не простая команда, которую быстрее выполнить правилами. */
    fun shouldHandle(context: Context, prompt: String, localMatched: Boolean): Boolean {
        if (!mode(context) || !AgentScript.looksLikeTask(prompt)) return false
        if (!localMatched) return true
        // Простые «включи вайфай», «громче» — правилами; составное или про приложения — агенту
        val t = TextMatch.normalize(prompt)
        return t.contains(" и ") || t.contains(" потом ") || listOf("листа", "пролист", "нажми", "прочитай", "ответь", "лайк", "напиши", "найди в", "зайди", "тикток", "ютуб", "ватсап", "телеграм", "инстаграм")
            .any { t.contains(it) }
    }

    // ---------------------------------------------------------------- сценарии

    private fun dir(context: Context): File {
        val root = if (SharedFolder.hasAccess()) SharedFolder.root() else context.applicationContext.filesDir
        return File(root, "Сценарии").apply { mkdirs() }
    }

    data class Saved(val name: String, val goal: String, val steps: List<AgentScript.Step>, val file: File, val triggers: List<String> = emptyList(),
                     val expanded: Boolean = false, val auto: Boolean = false)

    /** Встроенные сценарии досеваются при обновлении; удалённые не возвращаются. */
    private fun seed(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val seeded = prefs.getStringSet("scenarios_seeded_names", emptySet())!!.toMutableSet()
        val text = try { context.assets.open("brain/scenarios.json").bufferedReader().use { it.readText() } } catch (_: Exception) { return }
        val arr = try { JSONArray(text) } catch (_: Exception) { return }
        var changed = false
        // Новая версия встроенных сценариев (например, «досматривать ролики») — обновляем шаги, свои фразы оставляем
        val upgrade = prefs.getInt("scenarios_version", 1) < BUILTIN_VERSION
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val name = o.optString("name")
            if (upgrade && name in seeded) upgradeBuiltin(context, o)
            if (name.isBlank() || name in seeded) continue
            val f = File(dir(context), Skill.fileName(name))
            if (!f.exists()) f.writeText(o.toString(2))
            seeded += name; changed = true
        }
        if (changed) prefs.edit().putStringSet("scenarios_seeded_names", seeded).apply()
        if (upgrade) prefs.edit().putInt("scenarios_version", BUILTIN_VERSION).apply()
    }

    /** Версия встроенных сценариев: 2 — ролики досматриваются (wait_video). */
    const val BUILTIN_VERSION = 2

    /** Причина сохранения из редактора: такой сценарий помечается «edited» и не обновляется встроенным. */
    const val EDITOR_REASON = "правка в редакторе"

    /** Обновить шаги встроенного сценария, сохранив фразы (и придуманные варианты). Файл удалён — не возвращаем. */
    fun upgradeBuiltin(context: Context, fresh: JSONObject) {
        val f = File(dir(context), Skill.fileName(fresh.optString("name")))
        if (!f.exists()) return
        try {
            val old = JSONObject(f.readText())
            if (old.optBoolean("edited")) return   // ты правил шаги в редакторе — твоя версия главнее
            val triggers = LinkedHashSet<String>()
            listOf(old.optJSONArray("triggers"), fresh.optJSONArray("triggers")).forEach { a -> if (a != null) for (i in 0 until a.length()) triggers += a.optString(i) }
            old.put("steps", fresh.optJSONArray("steps")).put("triggers", JSONArray(triggers.toList()))
            f.writeText(old.toString(2))
            cache = null
        } catch (_: Exception) {}
    }

    @Volatile private var seededOnce = false

    @Volatile private var cache: List<Saved>? = null

    fun scripts(context: Context): List<Saved> {
        cache?.let { return it }
        if (!seededOnce) { seededOnce = true; try { seed(context) } catch (_: Exception) {}; try { AppCatalog.seedScenarios(context) } catch (_: Exception) {} }
        return dir(context).listFiles { f -> f.extension.equals("json", true) }.orEmpty().mapNotNull { f ->
            try {
                val o = JSONObject(f.readText())
                val triggers = o.optJSONArray("triggers")?.let { a -> (0 until a.length()).map { a.optString(it) }.filter { it.isNotBlank() } }.orEmpty()
                Saved(o.optString("name", f.nameWithoutExtension), o.optString("goal"), AgentScript.parseSteps(o.optJSONArray("steps"), 0), f, triggers,
                    o.optBoolean("expanded"), o.optBoolean("auto"))
            } catch (_: Exception) { null }
        }.sortedBy { it.name.lowercase() }.also { cache = it }
    }

    /**
     * Сохраняет сценарий. Если он уже был и шаги поменялись — прошлая версия уходит в историю (до 6) с причиной:
     * «самопочинка», «ночной разбор», «правка в редакторе». note — мысль ассистента о сценарии (видна в редакторе).
     */
    fun saveScript(context: Context, name: String, goal: String, steps: List<AgentScript.Step>, triggers: List<String> = listOf(name),
                   expanded: Boolean = false, auto: Boolean = false, reason: String? = null, note: String? = null): String {
        if (steps.isEmpty()) return "Пока нечего сохранять: сначала попроси что-нибудь сделать на экране."
        val clean = name.trim().ifBlank { goal.take(30) }
        val f = File(dir(context), Skill.fileName(clean))
        val trig = (triggers + clean).map { it.trim().lowercase() }.filter { it.isNotBlank() }.distinct()
        cache = null
        val old = try { if (f.exists()) JSONObject(f.readText()) else null } catch (_: Exception) { null }
        val o = old ?: JSONObject()
        val newSteps = AgentScript.toJson(steps)
        val oldSteps = old?.optJSONArray("steps")
        if (oldSteps != null && oldSteps.toString() != newSteps.toString()) {
            val h = old.optJSONArray("history") ?: JSONArray()
            h.put(JSONObject().put("at", System.currentTimeMillis()).put("reason", reason ?: "изменён").put("steps", oldSteps))
            val keep = JSONArray(); for (i in maxOf(0, h.length() - 6) until h.length()) keep.put(h.get(i))
            o.put("history", keep)
        }
        o.put("name", clean).put("goal", goal).put("triggers", JSONArray(trig)).put("steps", newSteps).put("expanded", expanded).put("auto", auto)
        if (!note.isNullOrBlank()) o.put("note", note.take(600))
        // Правленое руками обновление встроенных сценариев не перезаписывает
        if (reason == EDITOR_REASON) o.put("edited", true)
        f.writeText(o.toString(2))
        OfflineBrain.invalidate() // фразы сценариев — тоже примеры для понималки
        return "Сохранил сценарий «$clean» (${steps.size} шагов). Запуск: «$clean» или «запусти сценарий $clean». Файл — Assistant/Сценарии."
    }

    /** Сценарий, чья фраза запуска совпала с просьбой (с подстановкой слов на места {x}). */
    fun matchScript(context: Context, phrase: String): Pair<Saved, Map<String, String>>? {
        for (sc in scripts(context)) for (tr in sc.triggers + sc.name) {
            AgentScript.matchTrigger(tr, phrase)?.let { return sc to it }
        }
        return null
    }

    fun deleteScript(context: Context, name: String): Boolean =
        (scripts(context).firstOrNull { it.name.equals(name, true) }?.file?.delete() == true).also { cache = null }

    /** Команды про сценарии: сохранить, запустить, список, удалить. null — не про сценарии. */
    suspend fun manage(context: Context, prompt: String): String? {
        val t = TextMatch.normalize(prompt)
        Regex("^(включи|выключи|отключи|запусти|останови) (режим )?(управлени\\p{L}* экраном|агента?)$").find(t)?.let { m ->
            return setMode(context, m.groupValues[1] == "включи" || m.groupValues[1] == "запусти")
        }
        // Обучение показом: «запиши сценарий почта», «смотри и запоминай», … «готово»
        if (ScreenRecorder.recording) {
            Regex("^(готово|стоп запись|закончи запись|останови запись|сохрани запись|хватит записывать|запись готова)( назови (.+))?$").find(t)?.let { m ->
                return ScreenRecorder.finish(context, m.groupValues[3].ifBlank { null })
            }
            if (t == "отмени запись") { ScreenRecorder.cancel(); return "Запись отменена." }
        }
        // Обучение словами: «научись проверять почту: открой хром, открой сайт mail.ru, нажми „Войти“»
        teachByWords(prompt)?.let { (name, steps) ->
            if (steps.isEmpty()) return "Не понял шаги. Пример: «научись проверять почту: открой хром, открой сайт mail.ru, нажми войти»."
            val saved = saveScript(context, name, name, steps, listOf(name))
            ScenarioTrainer.expandInBackground(context, name)
            val unknown = steps.count { it.action == "task" }
            return saved + (if (unknown > 0) " $unknown шаг(а) сделаю по смыслу через управление экраном (нужен интернет)." else " Всё понятно — работает без интернета.") +
                VisualSpec.block(VisualSpec.listJson("Сценарий «$name»", "steps", steps.map { Visual.Item(ScreenRecorder.describe(it)) }))
        }
        // Обучение показом (после «научись X: …» — там шаги сказаны словами)
        Regex("^(запиши сценарий|начни запись сценария|начни запись|запиши мои действия|смотри и запоминай|научу тебя|покажу как|запомни мои действия)( (.+))?$").find(t)?.let { m ->
            return ScreenRecorder.start(context, m.groupValues[3])
        }
        Regex("^переименуй сценарий (.+?) в (.+)$").find(t)?.let { m ->
            val sc = scripts(context).firstOrNull { TextMatch.normalize(it.name) == m.groupValues[1].trim() } ?: return "Нет сценария «${m.groupValues[1]}»."
            sc.file.delete(); cache = null
            return saveScript(context, m.groupValues[2], sc.goal, sc.steps, sc.triggers.filter { it != sc.name.lowercase() } + m.groupValues[2])
        }
        Regex("^(сохрани|запомни) (это |как )?(как )?сценарий ?(.*)$").find(t)?.let { m ->
            val title = m.groupValues[4].trim().ifBlank { lastGoal.take(30) }
            return saveScript(context, title, lastGoal, lastScript, listOf(title, lastGoal)).also { if (lastScript.isNotEmpty()) ScenarioTrainer.expandInBackground(context, title) }
        }
        Regex("^(запусти|выполни|включи|сделай) сценарий (.+)$").find(t)?.let { m ->
            val name = m.groupValues[2].trim()
            val s = scripts(context).firstOrNull { TextMatch.normalize(it.name) == name }
                ?: scripts(context).firstOrNull { TextMatch.normalize(it.name).contains(name) || name.contains(TextMatch.normalize(it.name)) }
                ?: return "Нет сценария «$name». Скажи «мои сценарии» — покажу список."
            return replay(context, s)
        }
        if (t == "мои сценарии" || t == "какие есть сценарии" || t == "список сценариев" || t == "покажи сценарии") {
            val all = scripts(context)
            if (all.isEmpty()) return "Сценариев пока нет. Попроси что-нибудь сделать на экране и скажи «сохрани как сценарий …»."
            val items = all.map { Visual.Item(it.name, it.goal.take(80), "🤖") }
            return "Сценариев: ${all.size}. «Запусти сценарий …»." + VisualSpec.block(VisualSpec.listJson("Сценарии экрана", "list", items))
        }
        Regex("^(придумай варианты|научи себя вариантам|расширь|дообучи)( для| к)? (сценари\\p{L}* )?(.+)$").find(t)?.let { m ->
            val name = m.groupValues[4].trim()
            val sc = scripts(context).firstOrNull { TextMatch.normalize(it.name) == name } ?: scripts(context).firstOrNull { TextMatch.normalize(it.name).contains(name) }
                ?: return null
            return ScenarioTrainer.expand(context, sc)
        }
        Regex("^удали сценарий (.+)$").find(t)?.let { m ->
            return if (deleteScript(context, m.groupValues[1].trim())) "Удалил сценарий «${m.groupValues[1].trim()}»." else "Нет такого сценария."
        }
        // Своя фраза запуска сценария: «проверь почту», «найди в ютубе котиков»
        matchScript(context, prompt)?.let { (sc, values) -> return replay(context, sc, values) }
        return null
    }

    fun teachByWords(prompt: String) = AgentScript.teach(prompt)

    /** Запуск сохранённого сценария без модели. */
    private suspend fun replayInner(context: Context, s: Saved, values: Map<String, String>): String {
        val service = AssistantAccessibilityService.instance ?: return needService()
        stopRequested = false
        running = true
        try {
            leaveChat(service)
            bar("▶ Сценарий «${s.name}»")
            val r = Exec(context, service, s.goal, emptyList())
            r.run(AgentScript.fill(s.steps, values))
            AgentTrace.round(withContext(Dispatchers.Main) { service.currentAppLabel() }, "Сценарий «${s.name}»: иду по сохранённым шагам",
                "", AgentScript.toJson(s.steps).toString(), r.log, r.failure)
            if (r.failure == null) lastScript = r.recorded.toList()
            // Шаг не вышел (кнопку переименовали, экран другой) — доделываем сами и запоминаем новый путь
            if (r.failure != null && !stopRequested && BuildConfig.GROQ_API_KEY.isNotBlank()) {
                bar("🛠 Шаг изменился — доделываю сам")
                val goal2 = "${s.goal}. Уже сделано: ${r.log.takeLast(8).joinToString("; ").ifBlank { "ничего" }}. Не получилось: ${r.failure}. " +
                    "Продолжи с текущего экрана и доведи задачу до конца."
                lastScript = emptyList()
                val res = runInner(context, goal2, useSaved = false)
                val bad = listOf("Не ", "Остановил", "Экран не меняется", "Сделал ", "Здесь нужно", "Нужна").any { res.startsWith(it) }
                if (!bad && lastScript.isNotEmpty() && values.isEmpty()) {
                    saveScript(context, s.name, s.goal, r.recorded + lastScript, s.triggers, s.expanded, s.auto,
                        reason = "самопочинка: ${r.failure}", note = "Шаг «${r.failure}» перестал работать — доделал сам и запомнил новый путь.")
                    return "Сценарий «${s.name}»: «${r.failure}» — доделал сам и обновил сценарий, в следующий раз пойдёт по-новому. $res"
                }
                return if (!bad) res else "Сценарий «${s.name}» споткнулся (${r.failure}), доделать не вышло: $res"
            }
            return when {
                stopRequested -> "Остановил сценарий «${s.name}»."
                r.failure != null -> "Сценарий «${s.name}» споткнулся: ${r.failure}. Скажи «на экране ${s.goal}» — сделаю с нуля."
                else -> "Сценарий «${s.name}» выполнен." + r.readText.takeIf { it.isNotBlank() }?.let { "\n$it" }.orEmpty()
            }
        } finally {
            running = false
            withContext(Dispatchers.Main) { ScreenOverlay.removeAgentBar() }
        }
    }

    // ---------------------------------------------------------------- главный круг

    private const val SYSTEM =
        "Ты управляешь Android-телефоном пользователя через службу специальных возможностей и выполняешь его задачу сам. " +
            "Тебе дают задачу, открытое приложение, что уже сделано, прочитанное с экрана и пронумерованные элементы экрана. " +
            "Верни ТОЛЬКО JSON: {\"thought\":\"коротко план\",\"say\":\"что делаю сейчас, до 10 слов\",\"steps\":[шаги],\"done\":false}. " +
            "Шаги: {\"action\":\"tap\",\"target\":номер} или {\"action\":\"tap\",\"text\":\"надпись\"}; long_press (так же); " +
            "{\"action\":\"type\",\"text\":\"…\"} — ввести в поле (сначала tap по полю); {\"action\":\"send\"} — кнопка «Отправить» в мессенджере; " +
            "{\"action\":\"scroll\",\"dir\":\"down|up\"}; {\"action\":\"swipe\",\"dir\":\"up|down|left|right\"} (up — следующее видео в ленте); " +
            "back, home, recents; {\"action\":\"open_app\",\"text\":\"название\"}; {\"action\":\"wait\",\"sec\":2}; {\"action\":\"wait_for\",\"text\":\"…\",\"sec\":8}; " +
            "{\"action\":\"wait_video\"} — дождаться конца ролика; {\"action\":\"read\"} — прочитать экран (текст увидишь в следующем круге); {\"action\":\"say\",\"text\":\"…\"}; " +
            "{\"action\":\"repeat\",\"times\":N,\"steps\":[…]}; {\"action\":\"if_text\",\"text\":\"…\",\"then\":[…],\"else\":[…]}; " +
            "{\"action\":\"done\",\"text\":\"итог\"}; {\"action\":\"ask\",\"text\":\"вопрос пользователю\"}. " +
            "ПРАВИЛА. 1) Номера элементов — только из текущего списка и только до первого шага, который меняет экран; после него нажимай по text. " +
            "2) Повторяющееся (листать ленту, смотреть видео, лайкать, пролистать много раз) — один repeat с wait, например " +
            "{\"action\":\"repeat\",\"times\":20,\"steps\":[{\"action\":\"wait_video\"},{\"action\":\"swipe\",\"dir\":\"up\"}]} (wait_video — досмотреть ролик до конца), и done:true. " +
            "3) Сообщение: открой приложение, найди чат (поиск или список), tap по полю ввода, type, send; проверь, что ушло. " +
            "4) Нужно что-то прочитать или найти — read, потом решай. 5) Нужное приложение не открыто — open_app. " +
            "6) Цель достигнута — done:true, say — короткий итог (если просили прочитать — перескажи прочитанное). " +
            "7) Не плати, не покупай, не удаляй, не вводи пароли и коды, не меняй настройки безопасности; если без этого никак — ask. " +
            "8) Делай только то, что просили, без лишних нажатий. Если экран не меняется от твоих действий — попробуй другой способ или ask."

    /** Выполняет задачу. Возвращает итог для чата и голоса. */
    /**
     * Выполняет задачу. Работа идёт отдельно от того, кто попросил: свернули чат, микрофон ушёл на паузу,
     * пришла другая команда — управление экраном продолжается, итог попадёт в чат и прозвучит. Останавливает его
     * только «стоп» (голосом, на полоске сверху или кнопкой «🤖»).
     */
    suspend fun run(context: Context, goal: String, useSaved: Boolean = true): String =
        detached(context, goal) {
            runInner(context, goal, useSaved).also { r ->
                // Как прошло — материал для ночного разбора ошибок
                Lessons.add(context, if (Lessons.looksFailed(r) || r.startsWith("Остановил") || r.startsWith("Сделал")) "agent_fail" else "agent_ok",
                    goal, r, AgentScript.toJson(lastScript).toString())
            }
        }

    suspend fun replay(context: Context, s: Saved, values: Map<String, String> = emptyMap()): String =
        detached(context, s.name) { replayInner(context, s, values) }

    @Volatile private var depth = 0

    /** Долгая работа на экране (изучение приложения и т. п.) с полоской «■ Стоп» и защитой от обрывов. */
    suspend fun work(context: Context, title: String, block: suspend () -> String): String = detached(context, title) {
        stopRequested = false
        running = true
        try { bar("🤖 $title"); block() } finally {
            running = false
            withContext(Dispatchers.Main) { ScreenOverlay.removeAgentBar() }
        }
    }

    suspend fun status(text: String) = bar(text)

    fun stopped() = stopRequested

    fun clearStop() { stopRequested = false }

    private suspend fun detached(context: Context, title: String, block: suspend () -> String): String {
        val app = context.applicationContext
        // Вложенная подзадача уже внутри работающего задания — без новой обёртки
        if (depth > 0) return block()
        val job = scope.async {
            depth++
            AgentTrace.begin(title, if (practice) "practice" else "agent")
            val lock = try {
                (app.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager)
                    .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "assistant:agent").apply { acquire(40 * 60_000L) }
            } catch (_: Exception) { null }
            // Постоянное уведомление ассистента держит процесс живым, пока он работает в чужом приложении
            try { AssistantService.start(app) } catch (_: Exception) {}
            var result = ""
            try { block().also { result = it } } finally {
                depth--
                try { if (lock?.isHeld == true) lock.release() } catch (_: Exception) {}
                AgentTrace.finish(app, result.ifBlank { "Прервано" }, result.isNotBlank() && !Lessons.looksFailed(result) &&
                    !result.startsWith("Остановил") && !result.startsWith("Сделал "), AgentScript.toJson(lastScript).toString())
            }
        }
        return try {
            job.await()
        } catch (e: kotlinx.coroutines.CancellationException) {
            // Тот, кто ждал ответа, ушёл (чат закрыт, пришла другая команда) — доделываем и сообщаем сами
            if (job.isActive) scope.launch {
                val answer = try { job.await() } catch (_: Exception) { return@launch }
                ChatHistory.append(app, "assistant", "🤖 $title: $answer"); ChatHistory.onChanged?.invoke()
                ScreenOverlay.showCard("Готово", VisualSpec.plain(answer).take(300), 10_000L)
                Speaker.speak(app, answer)
            }
            throw e
        }
    }

    private suspend fun runInner(context: Context, goal: String, useSaved: Boolean): String {
        val service = AssistantAccessibilityService.instance ?: return needService()
        if (goal.isBlank()) return "Скажи, что сделать на экране."
        if (BuildConfig.GROQ_API_KEY.isBlank()) return "Для управления экраном нужен интернет-ассистент (ключ Groq)."
        val app = context.applicationContext
        Privacy.setScreenAllowed(app, true)
        // Сохранённый сценарий с таким же заданием — запускаем без модели
        if (useSaved) scripts(app).firstOrNull { TextMatch.normalize(it.goal) == TextMatch.normalize(goal) }?.let { return replayInner(app, it, emptyMap()) }
        stopRequested = false
        running = true
        val client = GroqClient(BuildConfig.GROQ_API_KEY, app)
        val history = ArrayList<String>()
        val recorded = ArrayList<AgentScript.Step>()
        val notes = ArrayList<String>()
        var lastSignature = ""
        var sameScreen = 0
        var lastChanged = false
        var misses = 0
        var summary = ""
        try {
            leaveChat(service)
            bar("🤖 $goal")
            for (round in 1..MAX_ROUNDS) {
                coroutineContext.ensureActive()
                if (stopRequested) return "Остановил."
                delay(if (round == 1) 700 else 500)
                val nodes = withContext(Dispatchers.Main) { service.interactiveNodes(60) }
                val appLabel = withContext(Dispatchers.Main) { service.currentAppLabel() }
                val pkgNow = withContext(Dispatchers.Main) { service.currentPackage() }
                // Банк, кошелёк, пароли, госуслуги — не трогаем
                if (AppCatalog.isSensitive(app, pkgNow, appLabel)) {
                    withContext(Dispatchers.Main) { service.globalAction("home") }
                    return "«$appLabel» — защищённое приложение (деньги, пароли, документы). Им я не управляю — это сделай сам."
                }
                val screenText = withContext(Dispatchers.Main) { service.readScreen(1400) }.orEmpty()
                val signature = appLabel + "|" + nodes.take(12).joinToString(",") { it.label }
                // «Застрял» — только если действия, меняющие экран, несколько раз подряд ничего не изменили
                if (signature == lastSignature && lastChanged) sameScreen++ else if (signature != lastSignature) sameScreen = 0
                lastSignature = signature
                if (sameScreen >= 4) return "Экран не меняется — остановился. ${summary.ifBlank { "Попробуй сказать по-другому." }}"
                val reply = ask(client, service, goal, appLabel, history, notes, nodes, screenText, sameScreen > 0)
                if (reply == null) {
                    // Модель не ответила (лимит, связь): ждём и пробуем снова, а не бросаем задание
                    misses++
                    if (misses >= 4) return "Не получилось понять экран — нет ответа модели. Сделано: ${history.takeLast(4).joinToString("; ").ifBlank { "ничего" }}."
                    bar("⏳ Жду модель… (${misses})")
                    delay(4_000L * misses)
                    continue
                }
                misses = 0
                if (reply.say.isNotBlank()) { bar("🤖 ${reply.say}"); summary = reply.say }
                val exec = Exec(app, service, goal, nodes)
                exec.run(reply.steps)
                AgentTrace.round(appLabel, reply.thought, reply.say, AgentScript.toJson(reply.steps).toString(), exec.log, exec.failure)
                lastChanged = reply.steps.any { it.action in AgentScript.changesScreen }
                recorded += exec.recorded
                history += exec.log
                if (exec.readText.isNotBlank()) notes += exec.readText.take(1500)
                exec.failure?.let { history += "не вышло: $it" }
                if (stopRequested) return "Остановил."
                exec.askText?.let { return it }
                if (exec.risky != null) return "Здесь нужно нажать «${exec.risky}» — это сделай сам (оплату, удаление и подобное я не нажимаю без прямой просьбы)."
                if (reply.done || exec.doneText != null) {
                    lastScript = recorded.toList(); lastGoal = goal
                    val final = exec.doneText ?: reply.say
                    val read = if (notes.isNotEmpty() && final.length < 40 && listOf("прочитай", "прочти", "что пишут", "что написано").any { TextMatch.normalize(goal).contains(it) })
                        "\n" + notes.last().take(600) else ""
                    return (final.ifBlank { "Готово." }) + read + if (recorded.size >= 2) "\n(Сохранить как сценарий: «сохрани как сценарий …»)" else ""
                }
            }
            lastScript = recorded.toList(); lastGoal = goal
            return "Сделал $MAX_ROUNDS кругов и остановился. ${summary}"
        } finally {
            running = false
            withContext(Dispatchers.Main) { ScreenOverlay.removeAgentBar() }
        }
    }

    private suspend fun bar(text: String) = withContext(Dispatchers.Main) { ScreenOverlay.showAgentBar(text.take(120)) }

    /** Насколько агенту переспрашивать (настройка «Переспрашивать, если не уверен»). */
    fun clarifyRule(level: String): String = when (level) {
        "often" -> "9) Если не уверен, какой элемент или чат нужен, или в задаче не хватает данных (кому, что написать) — ask с вариантами, ничего не нажимая."
        "never" -> "9) Не задавай вопросов без крайней нужды: выбирай самое вероятное и делай."
        else -> "9) Если два варианта одинаково подходят (два чата «Максим», две похожие кнопки) — ask коротко с вариантами."
    }

    /** Если открыт сам чат ассистента — уходим на рабочий стол: работать нужно с другими приложениями. */
    private suspend fun leaveChat(service: AssistantAccessibilityService) {
        if (AppState.foreground) {
            withContext(Dispatchers.Main) { service.globalAction("home") }
            delay(700)
        }
    }

    private suspend fun ask(client: GroqClient, s: AssistantAccessibilityService, goal: String, app: String, history: List<String>, notes: List<String>,
                            nodes: List<AssistantAccessibilityService.UiNode>, screenText: String, unchanged: Boolean): AgentScript.Reply? = withContext(Dispatchers.IO) {
        try {
            val user = buildString {
                append("Задача: ").append(goal).append('\n')
                append("Открыто: ").append(app).append('\n')
                // Что известно об открытом приложении (встроенные знания, изученная карта, команды Frend Connect)
                try { AppCatalog.describe(s, s.currentPackage(), app)?.let { append("Об этом приложении: ").append(it.take(700)).append('\n') } } catch (_: Exception) {}
                if (history.isNotEmpty()) append("Уже сделано: ").append(history.takeLast(12).joinToString("; ")).append('\n')
                if (unchanged) append("Внимание: экран не изменился после прошлых шагов.\n")
                if (notes.isNotEmpty()) append("Прочитано раньше:\n").append(notes.last().take(1200)).append('\n')
                append("Элементы экрана:\n")
                nodes.forEach { append(it.index).append(". «").append(it.label).append("» [").append(it.role).append("]\n") }
                if (screenText.isNotBlank()) append("Текст экрана (кратко):\n").append(screenText.take(900)).append('\n')
            }
            val text = if (nodes.isEmpty()) {
                // Окно не отдаёт элементы (игра, видео, картинка): смотрим на снимок
                val image = withContext(Dispatchers.Main) { s.screenshotJpeg(1024) }
                if (image != null) client.vision(image, "$SYSTEM\nЭлементов нет: нажимай только по text (надпись на снимке) или жестами.\n$user", maxTokens = 700)
                else ""
            } else {
                val messages = JSONArray()
                    .put(JSONObject().put("role", "system").put("content", SYSTEM + (if (practice) " УЧЕБНАЯ ПОПЫТКА: дойди до цели, но последнее необратимое действие (отправить, позвонить, купить) не делай — вместо него done." else "") + " " + clarifyRule(PromptStore.clarifyLevel(s)) + (PromptStore.selfRulesText(s)?.let { "\n$it" } ?: "")))
                    .put(JSONObject().put("role", "user").put("content", user))
                (client.sendConversation(messages, null, effort = "low", maxTokens = 900) as? GroqResult.FinalText)?.text.orEmpty()
            }
            AgentScript.parseReply(text)
        } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: GroqApiException) {
            // Лимит запросов в минуту: подождать, сколько просит сервер
            if (e.code == 429) delay(8_000L)
            null
        } catch (_: Exception) { null }
    }

    // ---------------------------------------------------------------- исполнитель

    private class Exec(val context: Context, val s: AssistantAccessibilityService, val goal: String, val nodes: List<AssistantAccessibilityService.UiNode>) {
        val log = ArrayList<String>()
        val recorded = ArrayList<AgentScript.Step>()
        var readText = ""
        var failure: String? = null
        var doneText: String? = null
        var askText: String? = null
        var risky: String? = null
        private var indexValid = true
        private val deadline = System.currentTimeMillis() + 30 * 60_000L

        suspend fun run(steps: List<AgentScript.Step>, record: Boolean = true) {
            for (st in steps) {
                if (stopRequested || doneText != null || askText != null || risky != null || System.currentTimeMillis() > deadline) return
                coroutineContext.ensureActive()
                val ok = one(st, record)
                if (!ok && failure != null) return
                if (st.action in AgentScript.changesScreen) { indexValid = false; delay(650) }
            }
        }

        private suspend fun main(block: () -> Boolean): Boolean = withContext(Dispatchers.Main) {
            // наши окна не должны перехватить жест
            val hidden = ScreenOverlay.hideTemporarily()
            try { block() } finally { if (hidden) android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ ScreenOverlay.restore() }, 250) }
        }

        private fun node(target: Int) = if (indexValid && target > 0) nodes.firstOrNull { it.index == target } else null

        private suspend fun one(st: AgentScript.Step, record: Boolean): Boolean {
            when (st.action) {
                "tap", "long_press" -> {
                    val n = node(st.target)
                    val label = n?.label ?: st.text
                    if (label.isBlank()) { failure = "нет элемента №${st.target}"; return false }
                    if (AgentScript.risky(label, goal)) { risky = label; return false }
                    var ok = false
                    var used = label
                    val candidates = (listOf(st.text) + st.alts).filter { it.isNotBlank() }
                    if (n != null) ok = main { if (st.action == "tap") s.press(n) else s.longPressNode(n) }
                    else {
                        // Кнопка может появиться не сразу (экран грузится) и называться по-другому — пробуем все надписи
                        loop@ for (attempt in 0 until 5) {
                            for (c in candidates) {
                                ok = withContext(Dispatchers.Main) {
                                    if (st.action == "tap") s.clickText(c).startsWith("Нажал")
                                    else s.interactiveNodes(80).firstOrNull { TextMatch.normalize(it.label).contains(TextMatch.normalize(c)) }?.let { s.longPressNode(it) } ?: false
                                }
                                if (ok) { used = c; break@loop }
                            }
                            if (stopRequested) break
                            delay(700)
                        }
                    }
                    if (!ok) { failure = "не нашёл «$label»"; return false }
                    log += (if (st.action == "tap") "нажал «" else "долго нажал «") + used.take(40) + "»"
                    if (record) recorded += st.copy(target = 0, text = used, alts = if (n == null) candidates.filter { it != used } else emptyList())
                }
                "type" -> {
                    val r = withContext(Dispatchers.Main) { s.typeText(st.text) }
                    if (!r.startsWith("Ввёл")) { failure = r; return false }
                    log += "ввёл «${st.text.take(40)}»"; if (record) recorded += st
                }
                "send" -> {
                    if (practice) { doneText = "Дошёл до отправки — в учебной попытке не отправляю."; log += "(учёба) не отправляю"; if (record) recorded += st; return true }
                    if (AgentScript.risky("отправить", goal)) { risky = "Отправить"; return false }
                    val ok = withContext(Dispatchers.Main) { s.pressSend() || s.clickText("Отправить").startsWith("Нажал") }
                    if (!ok) { failure = "не нашёл кнопку «Отправить»"; return false }
                    log += "отправил"; if (record) recorded += st
                }
                "scroll" -> { withContext(Dispatchers.Main) { s.scroll(st.dir) }; log += "пролистал ${st.dir}"; if (record) recorded += st }
                "swipe" -> { main { s.swipeDir(st.dir) }; log += "свайп ${st.dir}"; if (record) recorded += st }
                "back", "home", "recents" -> { withContext(Dispatchers.Main) { s.globalAction(st.action) }; log += st.action; if (record) recorded += st }
                "open_app" -> {
                    ScreenActions.findApp(context, st.text)?.let { (l, p) -> if (AppCatalog.isSensitive(context, p, l)) { failure = "«$l» — защищённое приложение, его не открываю"; return false } }
                    val r = withContext(Dispatchers.Main) { PhoneActions.openApp(context, st.text) }
                    delay(1600)
                    log += "открыл ${st.text}"; if (record) recorded += st
                    if (r.startsWith("Не ")) { failure = r; return false }
                }
                "open_url" -> {
                    val raw = st.text.trim()
                    // geo:, tg:, spotify:, mailto: — открываем в приложении; адрес без схемы — сайт
                    val r = withContext(Dispatchers.Main) {
                        if (Regex("^[a-z][a-z0-9+.\\-]*:").containsMatchIn(raw) && !raw.startsWith("http")) PhoneActions.openLink(context, raw)
                        else PhoneActions.openBrowser(context, if (raw.startsWith("http")) raw else "https://$raw", null)
                    }
                    if (r.startsWith("Не ")) { failure = r; return false }
                    delay(2500)
                    log += "открыл сайт ${st.text}"; if (record) recorded += st
                }
                "enter" -> {
                    val ok = withContext(Dispatchers.Main) { s.pressEnter() }
                    if (!ok) { failure = "не получилось нажать «Ввод»"; return false }
                    log += "ввод"; if (record) recorded += st
                }
                "task" -> {
                    // подзадача словами — доделывает управление экраном (модель)
                    val r = ScreenAgent.run(context, st.text, useSaved = false)
                    log += "подзадача «${st.text.take(40)}»: ${r.take(60)}"
                    if (record) recorded += st
                    if (r.startsWith("Не ") || r.startsWith("Остановил") || r.startsWith("Нужна")) { failure = r; return false }
                }
                "wait" -> { sleep(st.sec.coerceAtLeast(0.3)); if (record) recorded += st }
                "wait_video" -> {
                    // Досматриваем ролик: по полосе прогресса или «0:12 / 0:45»; нет прогресса — заданное время
                    skipRequested = false
                    val started = System.currentTimeMillis()
                    val until = started + ((if (st.sec > 0) st.sec else 180.0) * 1000).toLong()
                    val fallback = feedSeconds(context) * 1000L
                    var last: Pair<Double, Double>? = null
                    var seenProgress = false
                    delay(1200)
                    while (System.currentTimeMillis() < until && !stopRequested && !skipRequested) {
                        val p = withContext(Dispatchers.Main) { try { s.mediaProgress() } catch (_: Exception) { null } }
                        if (p != null) {
                            seenProgress = true
                            val (cur, all) = p
                            if (all > 0 && cur >= all * 0.97) break
                            // ролик начался заново (зациклился) — значит, досмотрен
                            if (last != null && cur + all * 0.2 < last!!.first) break
                            last = p
                        } else if (!seenProgress && System.currentTimeMillis() - started > fallback) break
                        delay(700)
                    }
                    skipRequested = false
                    if (record) recorded += st
                }
                "wait_for" -> {
                    val until = System.currentTimeMillis() + ((if (st.sec > 0) st.sec else 8.0) * 1000).toLong()
                    val want = TextMatch.normalize(st.text)
                    var seen = false
                    while (System.currentTimeMillis() < until && !stopRequested) {
                        val t = withContext(Dispatchers.Main) { s.readScreen(3000) }.orEmpty()
                        if (TextMatch.normalize(t).contains(want)) { seen = true; break }
                        delay(500)
                    }
                    if (!seen) { failure = "не дождался «${st.text}»"; return false }
                    if (record) recorded += st
                }
                "read" -> {
                    readText = withContext(Dispatchers.Main) { s.readScreen(2500) }.orEmpty()
                    log += "прочитал экран"; if (record) recorded += st
                }
                "say" -> { if (st.text.isNotBlank()) { bar("🤖 ${st.text}"); Speaker.speak(context, st.text) }; if (record) recorded += st }
                "repeat" -> {
                    indexValid = false
                    for (i in 1..st.times) {
                        if (stopRequested || System.currentTimeMillis() > deadline) break
                        bar("🔁 ${i} из ${st.times}")
                        run(st.steps, record = false)
                        if (failure != null) break
                    }
                    indexValid = false
                    log += "повторил ${st.times} раз"
                    if (record) recorded += st
                }
                "if_text" -> {
                    val t = withContext(Dispatchers.Main) { s.readScreen(3000) }.orEmpty()
                    val yes = TextMatch.normalize(t).contains(TextMatch.normalize(st.text))
                    run(if (yes) st.steps else st.otherwise, record)
                }
                "done" -> doneText = st.text.ifBlank { "Готово." }
                "ask" -> askText = st.text.ifBlank { "Что дальше?" }
            }
            return true
        }

        private suspend fun sleep(sec: Double) {
            var left = (sec * 1000).toLong()
            while (left > 0 && !stopRequested) { val d = minOf(left, 300L); delay(d); left -= d }
        }

        private suspend fun bar(text: String) = withContext(Dispatchers.Main) { ScreenOverlay.showAgentBar(text.take(120)) }
    }

    // ---------------------------------------------------------------- голосом с кнопки «🤖»

    /** Кнопка у края экрана: слушаем задачу и выполняем над открытым приложением. */
    fun askByVoice(context: Context) {
        val app = context.applicationContext
        if (running) { stop(); ScreenOverlay.showCard("Управление экраном", "Остановил.", 3_000L); return }
        Speaker.stop()
        if (!android.speech.SpeechRecognizer.isRecognitionAvailable(app)) { WakeWordService.startDialog(app); return }
        WakeWordService.pauseForSystemVoiceInput(app)
        ScreenOverlay.showCard("Что сделать?", "Слушаю… Например: «листай ленту», «нажми подписаться», «ответь Максиму: хорошо».", 12_000L)
        Cues.play(app, Cues.Kind.LISTEN, mute = false)
        val recognizer = android.speech.SpeechRecognizer.createSpeechRecognizer(app)
        fun finish() { try { recognizer.destroy() } catch (_: Exception) {}; WakeWordService.start(app) }
        recognizer.setRecognitionListener(object : android.speech.RecognitionListener {
            override fun onResults(results: android.os.Bundle?) {
                val text = results?.getStringArrayList(android.speech.SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                finish()
                if (text.isBlank()) { ScreenOverlay.showCard("Управление экраном", "Не расслышал. Нажми «🤖» и скажи ещё раз.", 5_000L); return }
                Cues.play(app, Cues.Kind.ACCEPT)
                ScreenOverlay.removeCard()
                scope.launch {
                    val answer = run(app, ScreenAssist.cleanQuestion(text))
                    ScreenOverlay.showCard("«$text»", VisualSpec.plain(answer), 12_000L)
                    Speaker.speak(app, answer)
                    ChatHistory.append(app, "user", text); ChatHistory.append(app, "assistant", answer)
                    ChatHistory.onChanged?.invoke()
                }
            }
            override fun onError(error: Int) {
                finish()
                Cues.play(app, Cues.Kind.ERROR)
                ScreenOverlay.showCard("Управление экраном", "Не расслышал. Нажми «🤖» и скажи ещё раз.", 5_000L)
            }
            override fun onReadyForSpeech(params: android.os.Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(partialResults: android.os.Bundle?) {}
            override fun onEvent(eventType: Int, params: android.os.Bundle?) {}
        })
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            try { recognizer.startListening(VoiceInput.intent(context = app)) } catch (e: Exception) { finish() }
        }, 350L)
    }
}

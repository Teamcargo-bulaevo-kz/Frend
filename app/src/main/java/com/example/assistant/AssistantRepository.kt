package com.example.assistant

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Связывает модель (GroqClient) с реальными действиями (PhoneActions, MusicActions, NoteActions...).
 * Сначала пробует обойтись без модели (правила и выученные фразы), потом идёт в Groq.
 */
class AssistantRepository(private val context: Context, apiKey: String) {

    companion object {
        // Общие для всех экземпляров: сводку одновременно собирает только один
        val summaryScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val summarizing = AtomicBoolean(false)

        /** Действие, которое ждёт ответа «да» или «нет»; живёт 5 минут. */
        @Volatile var pendingState: Pending? = null

        /** Обдуманный план: действия (сообщения, звонки…), которые ждут «да». */
        class PlanPending(val actions: List<String>, val topic: String, val at: Long)
        @Volatile var pendingPlan: PlanPending? = null

        /** «Ты имел в виду …?»: догадка понималки, ждёт «да» или «нет». */
        class Guess(val canonical: String, val phrase: String, val at: Long)
        @Volatile var pendingGuess: Guess? = null

        /** Ассоциация, которую ассистент запомнил сам на прошлой реплике: «не то» сразу после — убираем. */
        @Volatile var lastAutoAssoc: String? = null

        /** «Обычно после этого ты просишь …» — ждёт «да»/«нет». */
        class Suggest(val from: String, val to: String, val at: Long)
        @Volatile var pendingSuggest: Suggest? = null

        /** «Тоже включить блютуз?» — продолжение, которое меняет телефон: ждёт «да»/«нет». */
        class FollowPending(val text: String, val at: Long)
        @Volatile var pendingFollow: FollowPending? = null
        /** Ответ на сообщение ждёт «да» (сказано голосом: распознавание могло ошибиться). */
        @Volatile var pendingReply: Triple<Reply.Target, String, Long>? = null

        /** Идёт игра («Города», «Угадай мелодию»…): реплики уходят в неё. */
        @Volatile var game: Games.State? = null
        fun gameActive(): Boolean = game?.let { System.currentTimeMillis() - it.lastAt < Games.IDLE_MS } ?: false

        /** Последние шаги разговора (как понято и что сделано): для «выключи», «ему», «и блютуз тоже». */
        private val turns = ArrayList<FollowUp.Turn>()
        private var turnsChat = ""

        fun remember(chatId: String, t: FollowUp.Turn) = synchronized(turns) {
            if (turnsChat != chatId) { turns.clear(); turnsChat = chatId }
            turns += t
            while (turns.size > 6) turns.removeAt(0)
        }

        fun recentTurns(chatId: String): List<FollowUp.Turn> = synchronized(turns) { if (turnsChat == chatId) turns.toList() else emptyList() }

        /** Ждёт ли ассистент ответа «да/нет» (для голосового режима: слушать без слова активации). */
        fun hasPendingConfirmation(): Boolean =
            pendingState?.let { System.currentTimeMillis() - it.at < CONFIRM_TTL_MS } ?: false ||
                pendingPlan?.let { System.currentTimeMillis() - it.at < CONFIRM_TTL_MS } ?: false ||
                pendingGuess?.let { System.currentTimeMillis() - it.at < CONFIRM_TTL_MS } ?: false ||
                pendingFollow?.let { System.currentTimeMillis() - it.at < 3 * 60_000L } ?: false ||
                pendingReply?.let { System.currentTimeMillis() - it.third < CONFIRM_TTL_MS } ?: false ||
                gameActive()
        const val CONFIRM_TTL_MS = 5 * 60_000L
    }

    class PendingAction(val name: String, val args: JSONObject)
    class Pending(val actions: List<PendingAction>, val at: Long)

    /** Опасные действия, которые функции запросили подтвердить в ходе этого запроса. */
    private val asks = mutableListOf<PendingAction>()

    private val client = GroqClient(apiKey, context.applicationContext)
    private val summaryBatch = 12
    private val patternDao = NoteDatabase.getInstance(context).commandPatternDao()

    private fun normalize(text: String): String =
        text.trim().lowercase(Locale.getDefault())

    /**
     * В кэш выученных фраз попадают только действия, которые не зависят от контекста разговора
     * и от текущего состояния. Заметки, плейлисты и поиск файлов зависят от них, поэтому их
     * всегда обрабатывает модель, которая видит историю чата.
     */
    private val cacheableFunctions = setOf(
        "set_alarm", "play_music", "music_control", "set_volume", "flashlight", "open_camera",
        "take_screenshot", "open_app", "open_browser", "open_settings", "open_dialer"
    )

    /** Сколько последних сообщений уходит в модель: для команд хватает немногих, для беседы нужно больше. */
    private val commandHistory = 8
    private val chatHistory = 24

    /**
     * Три уровня, чтобы тратить меньше токенов:
     * 1. Правила (LocalCommands) и выученные фразы: модель не участвует, 0 токенов.
     * 2. Команда, которую правила не поняли: короткий запрос к модели (нужные функции, короткая
     *    история), ответ модели выполняется как есть, без второго вызова.
     * 3. Обычная беседа: длинная история и сжатый список функций.
     */
    /**
     * @param fromVoice запрос пришёл голосом: модель предупреждаем, что распознавание могло исказить слова.
     */
    /** Текущий запрос пользователя: нужен функциям, которые отвечают на него сами (вопрос про экран). */
    private var currentPrompt = ""

    /** Каким путём понята текущая просьба — для «почему ты так сделал» и учёбы по переформулировке. */
    private var route = ""
    private var routeDetail = ""
    private val toolsUsed = ArrayList<String>()
    /** Что сделано в этой просьбе, с аргументами: следующая реплика может сослаться («выключи», «ему»). */
    private val callsUsed = ArrayList<FollowUp.Call>()
    /** Какая модель ответила на эту просьбу (пусто — справился без модели). */
    private var answeredBy = ""
    // Для строки «как понял» под ответом
    private var metaValid = false
    private var lastEffective = ""
    private var lastFollowed = false
    private var lastFailed = false

    /** Как понята последняя просьба и что сделано (JSON для ChatMessage.meta); "" — нечего показать (ответ на «да/нет»). */
    fun lastMeta(answer: String, ms: Long): String = if (!metaValid) "" else try {
        AnswerMeta.build(route.ifBlank { "model" }, if (route in setOf("", "model", "plan") && answeredBy.isNotBlank()) routeDetail.take(80) + AnswerMeta.BY + answeredBy else routeDetail, callsUsed, ms, if (lastFollowed) lastEffective else "",
            AnswerMeta.chips(lastEffective, route.ifBlank { "model" }, callsUsed, answer, lastFailed))
    } catch (_: Exception) { "" }

    /** Как понята короткая реплика (продолжение разговора) — подсказка модели. */
    private var followNote: String? = null
    private fun followOn() = context.getSharedPreferences("assistant_prefs", android.content.Context.MODE_PRIVATE).getBoolean("follow_on", true)

    /** Прошлые шаги; после перезапуска приложения — прошлая реплика из истории чата. */
    private fun dialogTurns(prompt: String): List<FollowUp.Turn> {
        val chatId = ChatHistory.currentId(context)
        val mem = recentTurns(chatId)
        if (mem.isNotEmpty()) return mem
        return try {
            val h = ChatHistory.load(context, chatId)
            val msgs = if (h.lastOrNull()?.role == "user" && h.last().text.trim() == prompt.trim()) h.dropLast(1) else h
            msgs.lastOrNull { it.role == "user" }?.let { listOf(FollowUp.Turn(it.text.removePrefix("⏰ ").trim(), it.timestamp, "history")) } ?: emptyList()
        } catch (_: Exception) { emptyList() }
    }
    private fun because(r: String, detail: String = "") { route = r; routeDetail = detail }

    /** Идёт выполнение шагов обдуманного плана: шаги не обдумываются заново. */
    @Volatile private var planning = false
    /** Шаг плана, на который пользователь сказал «да»: повторно не спрашиваем, но только про это действие ([Deliberate.approves]). */
    @Volatile private var approvedStep: String? = null

    private var lastAssocId: String? = null

    /** Обстановка на момент просьбы (место, наушники, открытое приложение) — для опыта и понимания. */
    private var snapshot = ContextSense.Snapshot()
    private fun selfCheckOn() = context.getSharedPreferences("assistant_prefs", android.content.Context.MODE_PRIVATE).getBoolean("self_check", true)
    private fun contextOn() = context.getSharedPreferences("assistant_prefs", android.content.Context.MODE_PRIVATE).getBoolean("context_on", true)

    /** Быстрый голос: сюда приходит первая фраза ответа модели, пока остальное ещё пишется. */
    var onEarlySpeech: ((String) -> Unit)? = null
    /** Первая фраза, которая уже прозвучала заранее (для [Speaker.speakFollowing]). */
    @Volatile var spokenEarly: String? = null
        private set

    suspend fun handle(prompt: String, fromVoice: Boolean = false): String {
        currentPrompt = prompt
        metaValid = false
        spokenEarly = null
        // Игра: ответ уходит в неё («хватит» — выйти)
        try { playGame(prompt) } catch (_: Exception) { null }?.let { return it }
        // Книги: «почитай книгу», «стоп чтение», «о чём эта глава», вопросы по книге
        try { bookCommand(prompt) } catch (_: Exception) { null }?.let { return it }
        // «Ответь Максиму …»: ответ на сообщение из уведомления
        pendingReply?.let { (t, msg, at) ->
            pendingReply = null
            if (System.currentTimeMillis() - at < CONFIRM_TTL_MS) {
                if (Confirm.isYes(prompt)) { because("reply", t.app); return sendReply(t, msg) }
                if (Confirm.isNo(prompt)) return "Хорошо, не отправляю."
            }
        }
        Reply.parse(prompt)?.let { req -> try { replyCommand(req, fromVoice) } catch (_: Exception) { null }?.let { return it } }
        // Заговорили голосом во время чтения книги: ставим книгу на паузу, чтобы ответ был слышен
        if (fromVoice && BookReadService.reading) BookReadService.pause(context)
        val now0 = System.currentTimeMillis()
        // Продолжение разговора: «выключи» после «включи вайфай», «нет, папе» после «позвони маме»
        val follow = if (followOn()) try { FollowUp.resolve(prompt, dialogTurns(prompt), now0) } catch (_: Exception) { null } else null
        // «Нет, Максиму» — поправка, а не «нет» на вопрос
        val correction = follow?.kind == FollowUp.Kind.REWRITE && FollowUp.isCorrection(prompt)
        pendingFollow?.let { f ->
            pendingFollow = null
            if (now0 - f.at < 3 * 60_000L) {
                if (Confirm.isYes(prompt)) return handle(f.text, fromVoice)
                if (Confirm.isNo(prompt)) return "Хорошо, не трогаю."
            }
        }
        // Ответ на «Ты имел в виду …?»: да — делаем и запоминаем фразу, нет — просим сказать иначе
        pendingGuess?.let { g ->
            pendingGuess = null
            if (System.currentTimeMillis() - g.at < CONFIRM_TTL_MS) {
                if (Confirm.isYes(prompt)) {
                    Experience.confirmGuess(context, g.phrase, g.canonical, true)
                    if (!g.canonical.contains(':')) try { Synonyms.learnPair(context, g.phrase, g.canonical) } catch (_: Exception) {}
                    OfflineBrain.addExample(context, g.canonical, g.phrase)
                    val r = resolveCanonical(g.canonical, g.phrase) ?: "Не получилось выполнить."
                    return "$r\n(Запомнил: «${g.phrase}» — это «${guessTitle(g.canonical, g.phrase)}».)"
                }
                if (Confirm.isNo(prompt) && !correction) { Experience.confirmGuess(context, g.phrase, g.canonical, false); return "Понял, не то. Скажи по-другому — или научи: «когда я говорю …, делай …»." }
            }
        }
        // «Да» на действия обдуманного плана (сообщения, звонки): выполняем по очереди
        pendingPlan?.let { p ->
            pendingPlan = null
            if (System.currentTimeMillis() - p.at < CONFIRM_TTL_MS) {
                if (Confirm.isYes(prompt)) {
                    val out = runPlanSteps(p.actions, confirmed = true)
                    val left = p.actions.drop(out.size)
                    because("plan", "выполняю план «${p.topic}»")
                    currentPrompt = prompt; lastEffective = prompt; lastFailed = out.any { !it.ok }
                    return (if (out.all { it.ok }) "Сделал:\n" else "Выполнил не всё:\n") + out.joinToString("\n") { "• ${it.step} — ${it.short}" } +
                        (if (left.isNotEmpty()) "\nЕщё не делал: " + left.joinToString("; ") + ". Скажи о них отдельно." else "")
                }
                if (Confirm.isNo(prompt) && !correction) return "Хорошо, эти действия не выполняю."
            }
        }
        // Ответ на вопрос «Удалить? Скажи да или нет»
        val waiting = pendingState
        if (waiting != null) {
            pendingState = null
            if (System.currentTimeMillis() - waiting.at < CONFIRM_TTL_MS) {
                if (Confirm.isYes(prompt)) {
                    val done = ArrayList<String>()
                    for (action in waiting.actions) done.add(execute(action.name, action.args, confirmedArg = true))
                    return done.joinToString("\n")
                }
                if (Confirm.isNo(prompt) && !correction) return "Хорошо, отменил."
            }
        }
        // Предложение следующего действия по привычке: «да» — делаем и усиливаем связь, «нет» — ослабляем
        pendingSuggest?.let { sg ->
            pendingSuggest = null
            if (System.currentTimeMillis() - sg.at < 3 * 60_000L) {
                if (Confirm.isYes(prompt)) { Experience.nextFeedback(context, sg.from, sg.to, true); return handle(sg.to, fromVoice) }
                if (Confirm.isNo(prompt) && !correction) { Experience.nextFeedback(context, sg.from, sg.to, false); return "Хорошо. Буду предлагать это реже." }
            }
        }
        // «Спасибо», «молодец» — награда прошлому действию: так — правильно
        if (Experience.isPraise(prompt)) {
            Experience.feedback(context, 1.0)?.let { e ->
                return "Рад помочь! Запомнил: «${e.prompt.take(50)}» — сделал правильно."
            }
        }
        // «Ещё раз» — повторить прошлую просьбу (раньше путалось с «повтори песню» → «ничего не играет»)
        if (Lessons.isRetry(prompt)) {
            val history = ChatHistory.load(context)
            val prev = Lessons.previousRequest(history)
            if (prev != null) {
                val lastAnswer = history.lastOrNull { it.role == "assistant" }?.text.orEmpty()
                if (Lessons.looksFailed(lastAnswer)) Lessons.add(context, "retry", prev, lastAnswer)
                return handle(prev, fromVoice)
            }
        }
        // «Не то», «неправильно» — урок на ночь, сразу просим сказать иначе
        if (Lessons.isNegative(prompt)) {
            // Наказание прошлой связки: дважды «не то» — понималка её больше не выполняет
            Experience.feedback(context, -1.0)
            // Сам запомнил связку, а она сработала не так — убираем её сразу
            val auto = lastAutoAssoc ?: Decisions.last?.takeIf { it.route == "assoc" && it.detail.endsWith("(сам)") }?.tools?.firstOrNull()
            lastAutoAssoc = null
            if (auto != null) Associations.byId(context, auto)?.takeIf { it.auto }?.let { a ->
                Associations.remove(context, a.id)
                return "Понял, не то — убрал связку «${a.phrases.firstOrNull().orEmpty()}» → «${a.value.take(60)}». Скажи по-другому."
            }
            val history = ChatHistory.load(context)
            val prev = Lessons.previousRequest(history)
            if (prev != null) {
                Lessons.add(context, "negative", prev, history.lastOrNull { it.role == "assistant" }?.text.orEmpty())
                // Ошиблась догадка без модели (правило, понималка, выученное): сразу перепроверяем моделью с пометкой, что было не то
                val last = Decisions.last?.takeIf { System.currentTimeMillis() - it.at < 5 * 60_000L && it.route in ContextGate.guessRoutes }
                if (last != null && modelOnline()) {
                    val again = last.prompt.ifBlank { prev }
                    route = ""; routeDetail = ""; toolsUsed.clear(); callsUsed.clear(); asks.clear()
                    currentPrompt = again
                    followNote = "Пользователь сказал «не то»: на просьбу «$again» я ошибочно сделал «${last.detail.take(60)}» (${AnswerMeta.routeLabel(last.route)}). " +
                        "Пойми просьбу заново по смыслу и разговору, не повторяй ту же ошибку; если неясно, коротко переспроси."
                    val r = handleInner(again, fromVoice, forceModel = true)
                    if (asks.isNotEmpty()) {
                        pendingState = Pending(asks.toList(), System.currentTimeMillis())
                        return "Понял, не то. Перепроверил:\n$r\nСкажи «да» или «нет»."
                    }
                    return "Понял, не то. Перепроверил:\n$r"
                }
                return "Понял, ошибся с «${prev.take(60)}». Запомнил — разберусь при обучении. Скажи по-другому или научи: «когда я говорю …, делай …»."
            }
        }
        val chatId = ChatHistory.currentId(context)
        var effective = prompt
        var forceModel = false
        followNote = null
        if (follow != null) when (follow.kind) {
            FollowUp.Kind.REWRITE -> {
                effective = follow.text
                followNote = FollowUp.note(prompt, follow)
                ListenLog.add(context, "контекст", "«$prompt» → «${follow.text}» (${follow.why})")
            }
            FollowUp.Kind.CONFIRM -> {
                pendingFollow = FollowPending(follow.text, now0)
                return "Тоже «${follow.text}»? Скажи «да» или «нет»."
            }
            FollowUp.Kind.CLARIFY -> {
                remember(chatId, FollowUp.Turn(follow.why, now0, FollowUp.CLARIFY_ROUTE))
                return follow.text
            }
            FollowUp.Kind.MODEL -> { followNote = FollowUp.note(prompt, follow); forceModel = true }
        }
        currentPrompt = effective
        asks.clear()
        AutoSend.takeRequest()
        route = ""; routeDetail = ""; toolsUsed.clear(); callsUsed.clear(); answeredBy = ""
        snapshot = if (contextOn()) try { withContext(Dispatchers.IO) { ContextSense.current(context) } } catch (_: Exception) { ContextSense.Snapshot() } else ContextSense.Snapshot()
        var raw = handleInner(effective, fromVoice, forceModel)
        // «Сейчас ничего не играет» на фразу не про музыку: догадка была мимо, перепроверяем моделью
        if (ContextGate.reroute(effective, route, raw)) {
            ListenLog.add(context, "контекст", "«$effective» → «${raw.take(40)}» (${AnswerMeta.routeLabel(route)}) не к месту, перепроверяю")
            Lessons.add(context, "negative", effective, raw)
            val guessed = routeDetail
            raw = if (modelOnline()) {
                route = ""; routeDetail = ""; toolsUsed.clear(); callsUsed.clear()
                followNote = "Похожая команда «${guessed.take(60)}» не подошла: музыка не играет. Пойми реплику «${effective.trim()}» по смыслу и разговору."
                handleInner(effective, fromVoice, forceModel = true)
            } else ContextGate.offlineReply(effective)
        }
        val failed = Lessons.looksFailed(raw)
        if (failed) Lessons.add(context, "fail", effective, raw)
        remember(chatId, FollowUp.Turn(effective, now0, route.ifBlank { "model" }, callsUsed.toList(), !failed))
        metaValid = true; lastEffective = effective; lastFailed = failed
        lastFollowed = follow?.kind == FollowUp.Kind.REWRITE && TextMatch.normalize(effective) != TextMatch.normalize(prompt)
        // Короткую реплику дополнил прошлым — говорим, как понял (ошибку сразу видно)
        if (follow?.kind == FollowUp.Kind.REWRITE && TextMatch.normalize(effective) != TextMatch.normalize(prompt)) raw += "\n(понял как «$effective»)"
        var suggestion = ""
        if (!(route == "feature" && routeDetail == "explain_last")) {
            val assocId = if (route == "assoc") lastAssocId else null
            val prevPrompt = Decisions.last?.takeIf { System.currentTimeMillis() - it.at < 10 * 60_000L }?.prompt.orEmpty()
            Decisions.last = Decisions.Decision(effective, route.ifBlank { "model" }, routeDetail, listOfNotNull(assocId) + toolsUsed, raw, System.currentTimeMillis())
            // Продолжение — не переформулировка прошлого: связку не учим
            lastAutoAssoc = if (follow == null) learnFromRephrase(prompt, failed) else null
            // Эпизод в память опыта: как понял, что сделал, чем кончилось (награда и ошибка предсказания)
            try {
                Experience.record(context, effective, if (route == "feature") "feature" else route.ifBlank { "model" }, routeDetail, toolsUsed, !failed, raw, prevPrompt, ContextSense.tag(snapshot))
                if (!failed && asks.isEmpty() && pendingGuess == null && route in Decisions.concreteRoutes + "capability")
                    Experience.suggestNext(context, effective)?.let { n ->
                        pendingSuggest = Suggest(effective, n.prompt, System.currentTimeMillis())
                        suggestion = "\nОбычно после этого ты просишь «${n.prompt}». Сделать? (да/нет)"
                    }
            } catch (_: Exception) {}
        }
        // Чат мессенджера открыт с готовым текстом и автоотправка включена — нажимаем «Отправить» сами
        if (AutoSend.takeRequest()) {
            raw = if (AutoSend.press()) raw.replace(Regex("\\s*Нажми «Отправить»\\.?"), "").trimEnd('.', ' ') + ". Отправил ✓"
            else "$raw\nСам нажать «Отправить» не получилось — нажми сам (нужна служба специальных возможностей Assistant)."
        }
        // Список с цифрами без картинки — дорисовываем столбцы (процессы, приложения, файлы…)
        val answer = raw + AutoVisual.forText(raw) + suggestion
        if (asks.isNotEmpty()) {
            pendingState = Pending(asks.toList(), System.currentTimeMillis())
            return answer + "\nСкажи «да» или «нет»."
        }
        return answer
    }

    // ---------------------------------------------------------------- игры

    private suspend fun playGame(prompt: String): String? {
        if (game != null && !gameActive()) { game = null; GamePlayer.stop() }
        val active = game ?: return Games.parseStart(prompt)?.let { startGame(it) }
        because("game", active.kind.title)
        if (active.kind == Games.Kind.MENU) {
            game = null
            if (Games.isExit(prompt)) return Games.finish(active)
            return Games.choice(prompt)?.let { startGame(it) }
        }
        // Другая игра посреди этой — переключаемся
        Games.parseStart(prompt)?.takeIf { it.kind != Games.Kind.MENU && it.kind != active.kind }?.let { GamePlayer.stop(); return startGame(it) }
        val r = Games.answer(active, prompt)
        if (r.over) game = null
        r.effect?.let { GamePlayer.run(context, it) }
        return r.text
    }

    private suspend fun startGame(start: Games.Start): String {
        because("game", start.kind.title)
        val songs = if (start.kind == Games.Kind.MELODY) withContext(Dispatchers.IO) {
            try { MusicLibrary.index(context).tracks.map { Games.Song(it.id, it.title, it.artist, it.durationMs) } } catch (_: Exception) { emptyList() }
        } else emptyList()
        var quiz: List<Games.Q>? = null
        var note = ""
        if (start.kind == Games.Kind.QUIZ && start.topic.isNotBlank()) {
            quiz = if (OfflineBrain.mode(context) != "offline" && ModelRouter.any()) try {
                val messages = JSONArray()
                    .put(JSONObject().put("role", "system").put("content",
                        "Составь викторину из 5 вопросов по-русски на тему пользователя. Только проверенные факты, средняя сложность, у каждого вопроса 4 коротких варианта и один верный. " +
                            "Ответь ТОЛЬКО JSON-массивом: [{\"q\":\"вопрос\",\"o\":[\"вариант\",\"вариант\",\"вариант\",\"вариант\"],\"a\":номер_верного_с_нуля}]"))
                    .put(JSONObject().put("role", "user").put("content", start.topic))
                (client.sendConversation(messages, null, effort = "low", maxTokens = 1500) as? GroqResult.FinalText)?.let { Games.parseQuiz(it.text) }
            } catch (_: Exception) { null } else null
            if (quiz.isNullOrEmpty()) note = "Вопросы про «${start.topic}» сейчас не составить (нужен интернет), играем в общую викторину.\n"
        }
        val (state, reply) = Games.start(start.kind, songs, quiz)
        game = state?.takeIf { !reply.over }
        reply.effect?.let { GamePlayer.run(context, it) }
        return note + reply.text
    }

    // ---------------------------------------------------------------- рисунок на холсте

    /** null — не берёмся (без интернета и нет встроенной картинки): пусть ответит остальная цепочка. */
    private suspend fun drawPicture(subject: String): String? {
        val fromModel = askModel(AiDraw.PROMPT, "Нарисуй: $subject", 3000)?.let { AiDraw.parse(it) }
        val doc = fromModel ?: AiDraw.builtin(subject)
            ?: return if (modelOnline()) null else "Без интернета умею рисовать: ${AiDraw.builtinNames}. С интернетом нарисую что угодно."
        val f = java.io.File(context.cacheDir, "ai_draw_${System.currentTimeMillis()}.json")
        withContext(Dispatchers.IO) { f.writeText(DrawModel.toJson(doc)) }
        val i = android.content.Intent(context, DrawActivity::class.java).putExtra(DrawActivity.EXTRA_DOC, f.absolutePath)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        if (!PhoneActions.launch(context, i)) return "Не получилось открыть рисовалку."
        return "Нарисовал «$subject» в рисовалке" + (if (fromModel == null) " (встроенная картинка)" else "") + ". Можно дорисовать, раскрасить и сохранить."
    }

    // ---------------------------------------------------------------- ответы на сообщения

    private fun replyCommand(req: Reply.Req, fromVoice: Boolean): String? {
        if (!NotificationReader.enabled(context)) {
            PhoneActions.launch(context, android.content.Intent(android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            return "Чтобы отвечать на сообщения, нужен доступ к уведомлениям: открыл настройки."
        }
        val targets = NotificationReader.snapshot()
            .filter { NotificationReader.canReply(it.key) && !AppCatalog.isSensitive(context, it.pkg, it.app) }
            .map { Reply.Target(it.key, it.app, it.title, it.at) }
        // Нет сообщений с кнопкой «Ответить» — фраза, скорее всего, не про это: пусть разберут остальные
        if (targets.isEmpty()) return if (req.app != null || req.rest.split(' ').size <= 6) "Не вижу сообщений, на которые можно ответить из уведомлений." else null
        because("reply")
        val p = Reply.pick(req, targets) ?: return "Не вижу сообщений в этом приложении, на которые можно ответить."
        val who = "${p.target.title.take(40)} (${p.target.app})"
        if (p.message.isBlank()) return "Что ответить: $who? Скажи, например: «ответь ${p.target.title.substringAfterLast(": ").take(20)} буду через 10 минут»."
        if (fromVoice) {
            pendingReply = Triple(p.target, p.message, System.currentTimeMillis())
            return "Ответить $who: «${p.message}»? Да или нет."
        }
        return sendReply(p.target, p.message)
    }

    private fun sendReply(t: Reply.Target, msg: String): String =
        if (NotificationReader.reply(context, t.key, msg)) "Ответил ${t.title.take(40)} (${t.app}): «$msg»"
        else "Не получилось ответить: уведомление уже убрано. Открой переписку или скажи «напиши ${t.title.take(20)} …»."

    // ---------------------------------------------------------------- книги

    /** Что идёт сейчас: песня, книга, игра (для проверки команд по обстановке и подсказки модели). */
    private fun nowState(): ContextGate.Now = try {
        val t = if (MusicService.instance != null) PlayerState.track else null
        val am = context.getSystemService(android.content.Context.AUDIO_SERVICE) as android.media.AudioManager
        val book = if (BookReadService.active) BookLibrary.entry(context, BookReadService.bookId)?.title.orEmpty() else ""
        ContextGate.Now(
            track = t?.title.orEmpty(), playing = t != null && PlayerState.playing,
            otherAudio = t == null && !BookReadService.reading && am.isMusicActive,
            book = book, bookReading = BookReadService.reading,
            game = game?.takeIf { gameActive() }?.kind?.title.orEmpty()
        )
    } catch (_: Exception) { ContextGate.Now() }

    private fun modelOnline() = OfflineBrain.mode(context) != "offline" && ModelRouter.any() && !ModelBudget.blocked(context)

    private suspend fun askModel(system: String, user: String, maxTokens: Int): String? = if (!modelOnline()) null else try {
        val messages = JSONArray()
            .put(JSONObject().put("role", "system").put("content", system))
            .put(JSONObject().put("role", "user").put("content", user))
        (client.sendConversation(messages, null, effort = "low", maxTokens = maxTokens) as? GroqResult.FinalText)?.text?.trim()?.takeIf { it.isNotBlank() }
    } catch (_: Exception) { null }

    private fun deliberateOn() = context.getSharedPreferences("assistant_prefs", Context.MODE_PRIVATE).getBoolean("deliberate_on", true)
    private fun planConfirmAlways() = context.getSharedPreferences("assistant_prefs", Context.MODE_PRIVATE).getString("plan_confirm", "risky") == "always"

    /** «Пятница, составь…» → «составь…» (если просьба начинается со слова активации). */
    private fun stripName(p: String): String {
        val m = Regex("^\\s*([\\p{L}]+)[\\s,.!:—-]+(\\S.*)$", RegexOption.DOT_MATCHES_ALL).matchEntire(p) ?: return p
        // Знаки препинания в остатке сохраняем: по ним делится перечисление
        return if (WakeWord.isWakeWord(TextMatch.normalize(m.groupValues[1]))) m.groupValues[2] else p
    }

    /** Модель обдумывает задачу и возвращает план целиком. null — модель недоступна или ответ не план. */
    private suspend fun thinkPlan(request: String, topics: List<Topics.Topic>, remember: Boolean): Deliberate.Plan? {
        if (!modelOnline()) return null
        val related = Topics.related(topics, request)
        val now = java.text.SimpleDateFormat("dd.MM.yyyy HH:mm, EEEE", Locale("ru")).format(java.util.Date())
        val messages = JSONArray()
            .put(JSONObject().put("role", "system").put("content",
                Deliberate.systemPrompt(WakeWordService.phraseTitle(context), now, topics.map { it.name }, related?.let { Topics.outline(it, 1500) }, remember)))
        // Последние реплики: чтобы «это», «то, что обсуждали» были понятны
        try {
            val recent = ChatHistory.load(context).takeLast(5).dropLastWhile { it.role == "user" && it.text.trim() == request.trim() }.takeLast(4)
            if (recent.isNotEmpty()) messages.put(JSONObject().put("role", "system").put("content",
                "Недавний разговор:\n" + recent.joinToString("\n") { (if (it.role == "assistant") "Ассистент: " else "Пользователь: ") + VisualSpec.plain(it.text).take(300) }))
        } catch (_: Exception) {}
        messages.put(JSONObject().put("role", "user").put("content", request))
        val effort = if (ModelBudget.tight(context)) "low" else "high"
        val r = client.sendConversation(messages, null, effort = effort, maxTokens = 4000) as? GroqResult.FinalText ?: return null
        return Deliberate.parse(r.text, request).also { answeredBy = ModelRouter.last?.let { ModelRoutes.nice(it.model) }.orEmpty() }
    }

    /** Результат шага плана: asked — шаг сам спросил разрешения (не выполнен). */
    private class StepResult(val step: String, val result: String, val ok: Boolean, val asked: Boolean) {
        val short: String get() = result.lines().firstOrNull { it.isNotBlank() }.orEmpty().take(140)
    }

    /**
     * Выполнить шаги плана по очереди обычным путём (правила, понималка, модель). confirmed — на них уже сказали «да»;
     * если шаг всё же спрашивает своё (например, удалить), останавливаемся на нём: следующий «да» относится к нему.
     */
    private suspend fun runPlanSteps(steps: List<String>, confirmed: Boolean): List<StepResult> {
        val out = ArrayList<StepResult>()
        val early = onEarlySpeech
        onEarlySpeech = null   // результаты шагов не проговариваем по отдельности
        planning = true
        try {
            for (step in steps) {
                approvedStep = if (confirmed) step else null
                val r = try { handle(step, false) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { "Не получилось: ${e.message?.take(80)}" }
                val asked = pendingState != null || pendingGuess != null
                pendingSuggest = null
                out += StepResult(step, r, !asked && !Lessons.looksFailed(r), asked)
                if (asked && confirmed) break
                if (asked) { pendingState = null; pendingGuess = null }
            }
        } finally {
            planning = false
            approvedStep = null
            onEarlySpeech = early
            // Шаги меняли состояние запроса: возвращаем чистое
            asks.clear(); toolsUsed.clear(); callsUsed.clear(); followNote = null; spokenEarly = null
        }
        return out
    }

    /**
     * Обдумать важную задачу: модель (глубоко) собирает план, он сохраняется в тему, показывается деревом;
     * безобидные действия (напоминания, расписание, переключатели) выполняются сразу, остальное — после «да».
     * «Запомни …» — разложить и сохранить, без действий.
     */
    private suspend fun deliberate(prompt: String, why: String, fromVoice: Boolean): String {
        val request = stripName(prompt)
        val remember = why == Deliberate.REMEMBER
        // Голосом: сразу понятно, что просьба принята и идёт обдумывание
        if (fromVoice) try { onEarlySpeech?.invoke(if (remember) "Запоминаю, сейчас разложу по полочкам." else "Хорошо, обдумаю.") } catch (_: Exception) {}
        val topics = withContext(Dispatchers.IO) { Topics.all(context) }
        val thought = try { thinkPlan(request, topics, remember) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { null }
        val plan = if (remember) {
            val p = (thought?.takeIf { it.sections.isNotEmpty() } ?: Deliberate.offline(request)).copy(actions = emptyList())
            // Модель могла что-то пропустить: недостающее добавляем сами
            if (p.offline) p else Deliberate.keepAll(p, Deliberate.rememberContent(request) ?: request)
        } else thought ?: Deliberate.offline(request)
        val saved = if (plan.sections.isEmpty()) null else withContext(Dispatchers.IO) { try { Topics.save(context, plan, request, remember) } catch (_: Exception) { null } }
        val name = saved?.first?.name ?: plan.topic
        val ran = runPlanSteps(if (planConfirmAlways()) emptyList() else plan.actions.filter { Deliberate.auto(it) }, confirmed = false)
        val done = ran.filter { !it.asked }
        val later = plan.actions.filter { a -> done.none { it.step == a } }
        pendingPlan = if (later.isNotEmpty()) PlanPending(later, name, System.currentTimeMillis()) else null
        currentPrompt = prompt
        because("plan", "${Deliberate.reasonTitle(why)} · тема «$name»" + if (plan.offline) " · без модели" else "")
        return Deliberate.render(plan.copy(topic = name), saved?.second ?: 0, saved?.third ?: true, done.map { it.step to it.short }, later, remember,
            saved = saved != null || plan.sections.isEmpty(), failed = done.count { !it.ok })
    }

    private suspend fun bookCommand(prompt: String): String? {
        val cmd = Books.parse(prompt, BookReadService.reading) ?: return null
        because("feature", "books")
        val noBooks = "В библиотеке пока нет книг. Открой «Меню → Книги» и добавь файл (txt, fb2, epub) или найди книги на телефоне."
        val current = (if (BookReadService.active) BookLibrary.entry(context, BookReadService.bookId) else null) ?: BookLibrary.last(context)
        suspend fun loaded(e: BookLibrary.Entry) = withContext(Dispatchers.IO) { BookLibrary.load(context, e.id) }
        fun posOf(e: BookLibrary.Entry) = if (BookReadService.active && BookReadService.bookId == e.id) BookReadService.pos ?: BookLibrary.pos(e) else BookLibrary.pos(e)
        fun chapterName(b: Books.Book, c: Int) = b.chapters.getOrNull(c)?.title?.takeIf { it.isNotBlank() }?.let { "«${it.take(60)}»" } ?: "${c + 1}"
        fun openScreen(c: Class<*>, extra: (android.content.Intent) -> Unit = {}): Boolean {
            val i = android.content.Intent(context, c).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            extra(i)
            return PhoneActions.launch(context, i)
        }
        return when (cmd) {
            Books.Cmd.List -> {
                val list = BookLibrary.list(context)
                openScreen(BooksActivity::class.java)
                if (list.isEmpty()) noBooks else "Твои книги (${list.size}):\n" + list.take(10).joinToString("\n") { "• ${it.label}" } +
                    (if (list.size > 10) "\n…и ещё ${list.size - 10}" else "") + "\nСкажи «открой книгу …» или «почитай книгу …»."
            }
            Books.Cmd.Resume -> {
                val e = current ?: return noBooks
                val b = loaded(e) ?: return "Не получилось открыть «${e.title}»."
                if (BookReadService.active && BookReadService.bookId == e.id) BookReadService.resume(context) else BookReadService.start(context, e.id)
                val p = Books.clamp(b, posOf(e))
                "Читаю «${e.title}», глава ${chapterName(b, p.chapter)}. Остановить: «стоп чтение»."
            }
            Books.Cmd.Stop -> {
                if (!BookReadService.active) "Сейчас ничего не читаю."
                else { BookReadService.stop(context); "Остановил. Место запомнил, продолжить: «продолжи читать»." }
            }
            Books.Cmd.Where -> {
                val e = current ?: return noBooks
                val b = loaded(e) ?: return "Не получилось открыть «${e.title}»."
                if (e.openedAt == 0L && !(BookReadService.active && BookReadService.bookId == e.id)) return "«${e.title}» ещё не начата."
                val p = Books.clamp(b, posOf(e))
                val start = b.chapters.getOrNull(p.chapter)?.paragraphs?.getOrNull(p.paragraph)?.take(140).orEmpty()
                "«${e.title}»: глава ${chapterName(b, p.chapter)} из ${b.chapters.size}, прочитано ${Books.progress(b, p)}%." +
                    (if (start.isNotBlank()) "\nМесто: «$start…»" else "")
            }
            Books.Cmd.Summary -> {
                val e = current ?: return noBooks
                val b = loaded(e) ?: return "Не получилось открыть «${e.title}»."
                val p = Books.clamp(b, posOf(e))
                val ch = b.chapters.getOrNull(p.chapter) ?: return "Не нашёл главу."
                // Пересказываем прочитанное до текущего места (дальше не забегаем, чтобы не раскрыть сюжет)
                val upTo = if (p.paragraph >= 3) ch.copy(paragraphs = ch.paragraphs.take(p.paragraph + 1)) else ch
                val text = upTo.paragraphs.joinToString("\n").take(14_000)
                val model = askModel("Кратко перескажи по-русски отрывок книги в 4-7 предложениях: кто, что произошло, чем закончилось. Не выдумывай того, чего нет в тексте. Без вступлений.",
                    "Книга «${b.title}», глава ${ch.title}.\n\n$text", 700)
                "Глава ${chapterName(b, p.chapter)}" + (if (upTo !== ch) " (до места, где ты остановился)" else "") + ":\n" +
                    (model ?: (Books.summary(upTo, 5) + "\n(Пересказ без интернета: главные предложения главы.)"))
            }
            Books.Cmd.NextChapter, Books.Cmd.PrevChapter -> {
                val e = current ?: return noBooks
                val b = loaded(e) ?: return "Не получилось открыть «${e.title}»."
                val p = Books.clamp(b, posOf(e))
                val c = p.chapter + if (cmd == Books.Cmd.NextChapter) 1 else -1
                if (c !in b.chapters.indices) return if (c < 0) "Это первая глава." else "Это последняя глава."
                BookReadService.start(context, e.id, Books.Pos(c, 0))
                "Глава ${chapterName(b, c)}."
            }
            is Books.Cmd.Timer -> {
                val e = current ?: return noBooks
                val m = cmd.minutes.coerceIn(1, 240)
                BookReadService.setTimer(m)
                if (!(BookReadService.active && BookReadService.bookId == e.id)) BookReadService.start(context, e.id)
                else if (!BookReadService.reading) BookReadService.resume(context)
                "Почитаю «${e.title}» $m мин, потом остановлюсь на конце абзаца."
            }
            is Books.Cmd.Find -> {
                val e = current ?: return noBooks
                val b = loaded(e) ?: return "Не получилось открыть «${e.title}»."
                val hits = withContext(Dispatchers.Default) { Books.search(b, cmd.query, 30) }
                if (hits.isEmpty()) "В «${e.title}» не нашёл «${cmd.query}»."
                else "«${cmd.query}» в «${e.title}»: ${hits.size}${if (hits.size >= 30) "+" else ""} мест.\n" +
                    hits.take(5).joinToString("\n") { "• глава ${chapterName(b, it.pos.chapter)}: ${it.snippet}" } +
                    "\nВсе места: в книге кнопка 🔍."
            }
            is Books.Cmd.Ask -> {
                val e = current ?: return noBooks
                val b = loaded(e) ?: return "Не получилось открыть «${e.title}»."
                val hits = withContext(Dispatchers.Default) { Books.relevant(b, cmd.question, 6) }
                if (hits.isEmpty()) return "В «${e.title}» не нашёл ничего про это. Спроси другими словами."
                val passages = hits.joinToString("\n\n") { "[глава ${it.pos.chapter + 1}] ${it.snippet}" }
                val model = askModel("Ответь на вопрос по книге, опираясь ТОЛЬКО на отрывки ниже. Коротко, по-русски, 2-5 предложений. Укажи главу. Если в отрывках ответа нет, так и скажи.",
                    "Книга «${b.title}»${if (b.author.isNotBlank()) ", ${b.author}" else ""}.\nВопрос: ${cmd.question}\n\nОтрывки:\n$passages", 600)
                model ?: ("Нашёл в «${e.title}» подходящие места:\n" + hits.take(3).joinToString("\n") { "• глава ${chapterName(b, it.pos.chapter)}: ${it.snippet.take(300)}" } +
                    "\n(Без интернета отвечаю цитатами.)")
            }
            is Books.Cmd.Open -> {
                val list = BookLibrary.list(context)
                if (list.isEmpty()) return noBooks
                val e = Books.find(list, cmd.query) { it.label }
                    ?: return "Не нашёл книгу «${cmd.query}». Есть: " + list.take(6).joinToString(", ") { "«${it.title}»" } + "."
                if (TextMatch.normalize(prompt).startsWith("открой")) {
                    openScreen(ReaderActivity::class.java) { it.putExtra(ReaderActivity.EXTRA_ID, e.id) }
                    "Открываю «${e.title}». Читать вслух: кнопка ▶ или «продолжи читать»."
                } else {
                    BookReadService.start(context, e.id)
                    "Читаю «${e.title}»" + (if (e.openedAt > 0) " с места, где ты остановился." else " с начала.")
                }
            }
        }
    }

    /**
     * Прошлая просьба не удалась (или ты сказал «не то»), а эта, сказанная иначе, сработала — запоминаем связку
     * «старые слова → новые». Возвращает id новой ассоциации (чтобы «не то» сразу после её убрало).
     */
    private fun learnFromRephrase(prompt: String, failed: Boolean): String? {
        if (!context.getSharedPreferences("assistant_prefs", Context.MODE_PRIVATE).getBoolean("learn_rephrase", true)) return null
        return try {
            val history = ChatHistory.load(context)
            // История ещё без текущей реплики пользователя или уже с ней — берём реплики до неё
            val msgs = if (history.lastOrNull()?.role == "user" && history.last().text.trim() == prompt.trim()) history.dropLast(1) else history
            val users = msgs.filter { it.role == "user" }
            if (users.isEmpty()) return null
            var negativeBetween = false
            var prevIdx = users.lastIndex
            if (Lessons.isNegative(users[prevIdx].text)) { negativeBetween = true; prevIdx-- }
            if (prevIdx < 0) return null
            val prev = users[prevIdx]
            val prevText = prev.text.removePrefix("⏰ ").trim()
            val prevAnswer = msgs.dropWhile { it !== prev }.drop(1).firstOrNull { it.role == "assistant" }?.text.orEmpty()
            if (!Decisions.rephraseWorthy(prevText, Lessons.looksFailed(prevAnswer), negativeBetween, prompt, route, failed,
                    System.currentTimeMillis() - prev.timestamp)) return null
            // Отличается одним словом — выучить синоним: понималка поймёт это слово и в других командах
            try { Synonyms.learnPair(context, prevText, prompt)?.let { (x, y) -> ListenLog.add(context, "учёба", "слово «$x» = «$y»") } } catch (_: Exception) {}
            if (Associations.match(context, prevText) != null) return null
            val a = Associations.add(context, prevText, "command", prompt.trim(), "сам: после неудачи ты сказал иначе — и получилось", auto = true)
            ListenLog.add(context, "учёба", "«$prevText» → «${prompt.trim()}» (переформулировка)")
            a.id
        } catch (_: Exception) { null }
    }

    private suspend fun handleInner(prompt: String, fromVoice: Boolean, forceModel: Boolean = false): String {
        val normalized = normalize(prompt)
        // Короткое продолжение, которое восстановит только модель (она видит разговор): правила и понималку не спрашиваем —
        // иначе «больше» станет «громче», а «а сейчас?» — «который час»
        if (forceModel) {
            if (OfflineBrain.mode(context) != "offline" && ModelRouter.any()) {
                because("model", "продолжение разговора")
                return modelAnswer(prompt, normalized, fromVoice)
            }
            because("offline")
            return "Не понял, к чему это относится. Скажи полностью — например, «выключи вайфай» или «позвони маме»."
        }

        // Темы: «мои темы», «что у меня по работе», «добавь в работу …», «отметь … в работе»
        Topics.parse(prompt)?.let { cmd ->
            withContext(Dispatchers.IO) { try { Topics.run(context, cmd) } catch (_: Exception) { null } }?.let { because("feature", "темы"); return it }
        }
        // Вопрос по запомненному («что мне купить?», «какие дела по работе?»): отвечает модель, глядя в тему; без неё — сама запись словами
        if (!planning) try { Topics.forQuestion(withContext(Dispatchers.IO) { Topics.all(context) }, prompt) } catch (_: Exception) { null }?.let { topic ->
            if (modelOnline()) { because("model", "по теме «${topic.name}»"); return modelAnswer(prompt, normalized, fromVoice) }
            because("feature", "темы")
            return Topics.answer(topic, prompt)
        }
        // Важная задача («составь список…», «спланируй…», «запомни список…», несколько важных дел): сначала обдумать, потом делать
        if (!planning && deliberateOn() && !ScreenAgent.running) {
            val request = stripName(prompt)
            Deliberate.reason(request)?.let { why ->
                // «В 9 утра составь план дня» — отложенная команда, а не обдумывание сейчас
                val later = why != Deliberate.MULTI && why != Deliberate.REMEMBER && Deliberate.startsWithTime(request) &&
                    AppSettings.featureOn(context, "schedule_command") && ScheduledCommands.parse(prompt) != null
                if (!later) return deliberate(prompt, why, fromVoice)
            }
        }
        // «Через 5 минут напиши Максиму…», «в 23:00 выключи Wi-Fi»: откладываем команду, а не выполняем сейчас
        if (AppSettings.featureOn(context, "schedule_command")) {
            ScheduledCommands.manage(prompt)?.let { (action, query) ->
                because("schedule")
                return if (action == "cancel") ScheduledCommands.cancel(context, query) else ScheduledCommands.list(context)
            }
            ScheduledCommands.parse(prompt)?.let { because("schedule", "«${it.command}»"); return ScheduledCommands.add(context, it.command, it.at, it.daily) }
        }

        // Места: «запомни это место как дом», «когда приду домой, напомни …», «когда уйду с работы, включи …»
        Places.parse(prompt)?.let { cmd ->
            because("feature", "места")
            return withContext(Dispatchers.IO) { Places.run(context, cmd) }
        }
        // Идёт управление экраном (лента роликов): «дальше» — следующий ролик сразу, «стоп» — закончить
        if (ScreenAgent.running) {
            val t = TextMatch.normalize(prompt)
            if (t in setOf("дальше", "следующее", "следующий", "следующее видео", "следующий ролик", "скип", "пропусти", "листай", "листай дальше", "некст")) {
                ScreenAgent.skipWait(); return "Дальше"
            }
            if (t in setOf("стоп", "хватит", "остановись", "прекрати", "хватит листать", "стоп лента")) { ScreenAgent.stop(); return "Остановил." }
        }
        // Характер: «говори как пират», «будь котом», «говори нормально»
        Personas.parse(prompt)?.let { c ->
            because("feature", "persona")
            return when (c) {
                is Personas.Command.Switch -> { Personas.set(context, c.persona); c.persona.hello + "\n(Характер «${c.persona.title}». Вернуть обычный: «говори нормально».)" }
                Personas.Command.Reset -> { Personas.set(context, null); "Хорошо, говорю как обычно." }
                Personas.Command.List -> Personas.listText()
            }
        }
        // «Нарисуй кота»: рисунок штрихами на холсте рисовалки
        AiDraw.subject(prompt)?.let { subj -> drawPicture(subj)?.let { because("draw", subj); return it } }
        // Команды новых функций: режим управления, запись, экраны приложения, уточнения
        FeatureCommands.parse(prompt)?.let { because("feature", it); return runFeature(it) }
        // Живой график формулы и картинка по запросу — без модели
        QuickVisuals.answer(prompt)?.let { because("visual"); return it }
        // Команда своего приложения (Frend Connect) своей фразой — сразу, без модели и интернета
        try { FrendConnect.match(context, prompt) } catch (_: Exception) { null }?.let { (t, c, args) ->
            because("connect", "${t.label} → ${c.command}")
            return FrendConnect.call(context, t.pkg, c.command, args)
        }
        // Твои ассоциации: «мой джем» → сценарий, «я дома» → команда, «как там мама» → ответ
        try { Associations.match(context, prompt) } catch (_: Exception) { null }?.let { (a, values) ->
            runAssociation(a, values)?.let {
                because("assoc", "«${a.phrases.firstOrNull().orEmpty()}» → «${a.value.take(60)}»" + if (a.auto) " (сам)" else "")
                lastAssocId = a.id
                return it
            }
        }
        // «Свяжи „мой джем“ с „включи …“» — новая ассоциация голосом
        Associations.parseVoice(prompt)?.let { (phrase, meaning) ->
            Associations.add(context, phrase, "command", meaning, "голосом")
            because("assoc_new")
            return "Запомнил: «$phrase» — это «$meaning». Посмотреть и поправить — «Обучение → Ассоциации»."
        }
        // «Научись включать мой джем» — задача на обучение
        LearningGoals.parseLearn(prompt)?.let { goal ->
            LearningGoals.add(context, goal)
            because("goal")
            return "Поставил себе задачу: «$goal». Разберусь сам — ночью или сейчас, если скажешь «учись сейчас». Задачи — «Обучение → Задачи»."
        }
        AppCommands.parse(prompt)?.let { (action, arg) ->
            because("apps", action)
            return when (action) {
                "github_owner" -> { GitHubApps.setAccount(context, arg, GitHubApps.token(context)); GitHubApps.sync(context) }
                "protect" -> ScreenActions.findApp(context, arg)?.let { (l, p) -> AppCatalog.setProtected(context, p, true); "«$l» теперь защищено: не управляю и не записываю." } ?: "Не нашёл «$arg»."
                "unprotect" -> ScreenActions.findApp(context, arg)?.let { (l, p) -> AppCatalog.setProtected(context, p, false); "«$l» больше не защищено — могу управлять." } ?: "Не нашёл «$arg»."
                else -> appsAction(action, arg)
            }
        }
        // Управление экраном: сценарии, «на экране …», режим агента
        ScreenAgent.manage(context, prompt)?.let { because("scenario"); return it }
        ScreenAgent.explicitGoal(prompt)?.let { because("agent", "«$it»"); return ScreenAgent.run(context, it) }
        // Самоинтеграция: «включи … в Spotify» — через возможность самого приложения, без нажатий
        try { PhoneCapabilities.playIn(context, prompt) } catch (_: Exception) { null }?.let { because("capability", it); return it }
        val local = LocalCommands.parse(prompt)
        if (ScreenAgent.shouldHandle(context, prompt, local != null)) {
            because("agent", if (ScreenAgent.mode(context)) "включён режим «Управление экраном»" else "похоже на действие в приложении")
            return ScreenAgent.run(context, prompt)
        }

        // Уровень 1: правила
        local?.let { command ->
            // «Сначала», «повторяй», «надоела» без музыки — не про плеер: пусть поймут дальше (выученное, понималка, модель)
            val act = (command.args["action"] ?: command.args["kind"])?.toString()
            if (ContextGate.skipPlayerRule(command.name, act, prompt, nowState()))
                ListenLog.add(context, "контекст", "«$prompt» → плеер (${act}), но музыка не играет: пропускаю правило")
            else runLocal(command)?.let { because("rules", command.name); return it }
        }
        // Вопрос о состоянии («что с интернетом?», «работает ли вайфай») — отвечаем состоянием, ничего не переключая
        if (QuestionGuard.isQuestion(prompt)) QuestionGuard.statusTopic(prompt)?.let { topic ->
            because("question", topic)
            return withContext(Dispatchers.IO) { DeviceActions.report(context, topic) }
        }
        // «Живой экран»: вопрос о том, что видно, — сразу со снимком экрана модели со зрением
        if (ScreenAssist.live(context) && ScreenAssist.aboutScreen(prompt)) {
            because("screen")
            val answer = ScreenAssist.ask(context, prompt)
            withContext(Dispatchers.Main) { ScreenOverlay.showCard("Про экран", VisualSpec.plain(answer)) }
            return answer
        }
        // «Включи Imagine Dragons»: если такое есть в музыке телефона, модель не нужна
        LocalCommands.musicCandidate(prompt)?.let { query ->
            val known = withContext(Dispatchers.IO) { MusicLibrary.index(context).search(query, 1).isNotEmpty() }
            if (known) because("music", "«$query»")
            if (known) return execute("play_music", JSONObject().put("query", query).put("shuffle", false))
        }
        // Уровень 1: фразы, шаблоны и связки, которым ассистент уже научился (у модели или у пользователя)
        runLearned(normalized)?.let { because("learned"); return it }
        // Навыки: «я дома», «доброе утро» и свои
        withContext(Dispatchers.IO) { OfflineBrain.skillFor(context, prompt) }?.let { val r = runSkill(it); because("skill", it.name); return r }
        // Понималка: команда своими словами («вырубай инет» → «отключи мобильный интернет»), без модели
        understood(prompt, relaxed = false)?.let { return it }
        // Не уверен — переспросить (когда без модели, или когда просили уточнять чаще)
        askGuess(prompt, offline = OfflineBrain.mode(context) == "offline" || !ModelRouter.any())?.let { because("guess"); return it }

        if (OfflineBrain.mode(context) == "offline") { because("offline"); return offlineAnswer(prompt) }
        // Лимит модели закончился: не ждём заведомо неудачный запрос, отвечаем сами
        if (ModelBudget.blocked(context)) {
            because("offline", "лимит модели")
            AnswerCache.get(context, prompt)?.let { e -> because("cache", "ответ от ${AnswerCache.ago(e.at, System.currentTimeMillis())}"); return e.answer }
            return offlineAnswer(prompt, ModelBudget.describe(context).substringBefore(" Сегодня"))
        }
        because("model")
        return modelAnswer(prompt, normalized, fromVoice)
    }

    /** Ответ модели: с повтором при коротком лимите и запасным офлайн-ответом. */
    private suspend fun modelAnswer(prompt: String, normalized: String, fromVoice: Boolean): String {
        // Тот же вопрос недавно уже задавали: ответ из памяти, лимит не тратится (продолжения разговора — всегда модели)
        // Вопрос о записанном в темах из памяти ответов не берём и туда не кладём: запись могла измениться
        val aboutTopic = try { withContext(Dispatchers.IO) { Topics.hintFor(context, prompt) } != null } catch (_: Exception) { false }
        if (followNote == null && !aboutTopic) try { AnswerCache.get(context, prompt) } catch (_: Exception) { null }?.let { e ->
            because("cache", "ответ от ${AnswerCache.ago(e.at, System.currentTimeMillis())}")
            return e.answer
        }
        return try {
            val answer = try {
                askModel(prompt, normalized, fromVoice)
            } catch (e: GroqApiException) {
                // Короткий лимит «в минуту»: подождём и повторим один раз сами
                val wait = if (e.code == 429) MusicTagger.retryDelayMs(e.message.orEmpty()) else null
                val maxWait = context.getSharedPreferences("assistant_prefs", android.content.Context.MODE_PRIVATE)
                    .getInt("retry_wait_seconds", 20).coerceIn(0, 30) * 1000L
                if (wait == null || maxWait == 0L || wait > maxWait) throw e
                kotlinx.coroutines.delay(wait + 500)
                askModel(prompt, normalized, fromVoice)
            }
            if (followNote == null && !aboutTopic && toolsUsed.isEmpty() && route == "model") try { AnswerCache.remember(context, prompt, answer) } catch (_: Exception) {}
            answer.also { summarizeInBackground() }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // Нет связи или модель недоступна: пробуем справиться офлайн, а не просто «ошибка»
            if (OfflineBrain.mode(context) == "online") FriendlyError.text(e)
            else offlineAnswer(prompt, FriendlyError.text(e))
        }
    }

    // ---------------------------------------------------------------- офлайн-мозг

    private var learnedLoaded = false

    /** Понималка: находит каноническую команду и выполняет её. null — не уверена. */
    private suspend fun understood(prompt: String, relaxed: Boolean): String? {
        if (!learnedLoaded) {
            learnedLoaded = true
            // Выученные фразы тоже становятся примерами: похожие формулировки понимаются без модели
            OfflineBrain.learnedExamples = try {
                patternDao.top(300).filter { !it.phrase.startsWith(Learning.TEMPLATE_PREFIX) }.map { ("learned:" + it.phrase) to it.phrase }
            } catch (e: Exception) { emptyList() }
            OfflineBrain.invalidate()
        }
        val match = withContext(Dispatchers.Default) { OfflineBrain.understand(context, prompt, relaxed) } ?: return null
        // На вопрос понималка не переключает ничего: «что с интернетом» ≠ «включи интернет»
        if (QuestionGuard.isQuestion(prompt) && QuestionGuard.changingCanonical(match.canonical)) return null
        // Опыт: за эту связку дважды сказали «не то» — не повторяем ошибку, пусть решит модель
        if (Experience.avoid(context, prompt, "understood", match.canonical)) {
            ListenLog.add(context, "опыт", "«$prompt» → «${match.canonical}» — наказано, пропускаю")
            return null
        }
        // Метапознание: по этой связке уже было «не то» — не уверен, переспрашиваю (ответ «да» её подтвердит)
        if (Experience.doubt(context, prompt, "understood", match.canonical) && PromptStore.clarifyLevel(context) != "never") {
            pendingGuess = Guess(match.canonical, prompt, System.currentTimeMillis())
            because("guess")
            return "В прошлый раз я так понял не то. Ты имеешь в виду «${guessTitle(match.canonical, prompt)}»? Скажи «да» или «нет»."
        }
        ListenLog.add(context, "понималка", "«$prompt» → «${match.canonical}» (${"%.2f".format(match.score)})")
        because("understood", "${match.canonical}|${match.score}")
        return resolveCanonical(match.canonical, prompt)
    }

    @Volatile private var assocDepth = 0

    /** Выполнить ассоциацию. null — не вышло (например, сценарий удалён) — тогда разбираем фразу как обычно. */
    private suspend fun runAssociation(a: Associations.Assoc, values: Map<String, String>): String? {
        if (assocDepth > 2) return null // ассоциация ссылается на саму себя
        val value = Associations.fill(a.value, values)
        return when (a.kind) {
            "answer" -> value
            "scenario" -> ScreenAgent.scripts(context).firstOrNull { it.name.equals(value, true) }?.let { ScreenAgent.replay(context, it, values) }
            "app" -> value.split('|').let { FrendConnect.call(context, it[0], it.getOrElse(1) { "open" }, JSONObject().apply { values.forEach { (k, v) -> put(k, v) } }) }
            else -> try { assocDepth++; handleInner(value, false) } finally { assocDepth-- }
        }
    }

    /** Приложения: список, что умеет, изучить, GitHub. */
    private suspend fun appsAction(action: String, app: String): String = when (action) {
        "learn" -> if (app.isBlank()) "Какое приложение изучить?" else AppLearner.learn(context, app)
        "learn_all" -> AppLearner.learnAll(context)
        "github_sync" -> GitHubApps.sync(context)
        "info" -> {
            val found = ScreenActions.findApp(context, app)
            if (found == null) "Не нашёл приложение «$app»."
            else if (AppCatalog.isSensitive(context, found.second, found.first)) "«${found.first}» — защищённое приложение: им я не управляю."
            else AppCatalog.describe(context, found.second, found.first) ?: "Про «${found.first}» пока ничего не знаю. Скажи «изучи приложение ${found.first}» — посмотрю сам."
        }
        else -> withContext(Dispatchers.IO) {
            val all = AppCatalog.installed(context)
            val rows = all.map { a -> listOf(a.label, when { a.sensitive -> "🔒 защищено"; a.learned -> "изучено"; a.known != null -> "знаю"; else -> "—" } +
                (if (a.github != null) " · GitHub" else "") + (if (a.commands > 0) " · команд: ${a.commands}" else "")) }
            val table = JSONObject().put("type", "table").put("title", "Приложения: ${all.size}").put("columns", JSONArray(listOf("Приложение", "Что знаю")))
                .put("rows", JSONArray(rows.take(60).map { JSONArray(it) }))
            "Приложений: ${all.size}, знаю или изучил: ${all.count { it.known != null || it.learned }}, защищено: ${all.count { it.sensitive }}. " +
                "«Изучи приложение …» — пройду по экранам и сделаю сценарии." + VisualSpec.block(table)
        }
    }

    /** Действие новых функций по ключу [FeatureCommands]. */
    /** Команды функций — в [FeatureRunner] (вынесено из этого файла). */
    private val features by lazy { FeatureRunner(context) { action, app -> appsAction(action, app) } }
    private suspend fun runFeature(key: String): String = features.run(key)

    private suspend fun resolveCanonical(canonical: String, prompt: String): String? {
        FeatureCommands.parse(canonical)?.let { return runFeature(it) }
        if (canonical.startsWith("skill:")) {
            val name = canonical.removePrefix("skill:")
            return withContext(Dispatchers.IO) { OfflineBrain.skills(context).firstOrNull { it.name == name } }?.let { runSkill(it) }
        }
        if (canonical.startsWith("learned:")) return runLearned(canonical.removePrefix("learned:"))
        if (canonical.startsWith("assoc:")) {
            return Associations.byId(context, canonical.removePrefix("assoc:"))?.let { runAssociation(it, emptyMap()) }
        }
        if (canonical.startsWith("connect:")) {
            val (pkg, cmd) = canonical.removePrefix("connect:").split('|').let { it[0] to it.getOrElse(1) { "open" } }
            return FrendConnect.call(context, pkg, cmd, JSONObject())
        }
        if (canonical.startsWith("scenario:")) {
            val name = canonical.removePrefix("scenario:")
            return ScreenAgent.scripts(context).firstOrNull { it.name == name }?.let { ScreenAgent.replay(context, it) }
        }
        val filled = IntentModel.fill(canonical, prompt) ?: return null
        LocalCommands.parse(filled)?.let { return runLocal(it) }
        return runLearned(normalize(filled))
    }

    /** Навык: сначала ответ, потом его команды по порядку. */
    private suspend fun runSkill(skill: Skill): String {
        ListenLog.add(context, "навык", skill.name)
        val results = ArrayList<String>()
        if (skill.answer.isNotBlank()) results += skill.answer
        for (step in skill.steps) {
            val n = normalize(step)
            // Шаг навыка — как сказанная фраза: сценарии, ассоциации, приложения, правила (с защитой от зацикливания)
            if (assocDepth < 2) { results += try { assocDepth++; handleInner(step, false) } finally { assocDepth-- }; continue }
            val r = LocalCommands.parse(step)?.let { runLocal(it) } ?: runLearned(n)
                ?: understood(step, relaxed = false)
                ?: if (OfflineBrain.mode(context) != "offline") try { askModel(step, n, false) } catch (e: Exception) { "«$step» — сейчас недоступно" } else "«$step» — без интернета не умею"
            results += r
        }
        return results.filter { it.isNotBlank() }.joinToString("\n")
    }

    /** Без интернета: понималка «помягче», потом база знаний, иначе честно говорим, что умеем офлайн. */
    /** «Ты имеешь в виду «отключи интернет»?» — если понималка почти уверена. null — не спрашиваем. */
    private fun askGuess(prompt: String, offline: Boolean): String? {
        val level = PromptStore.clarifyLevel(context)
        if (level == "never" || (!offline && level != "often")) return null
        val g = try { OfflineBrain.guess(context, prompt, PromptStore.guessThreshold(level, PromptStore.intentConfidence(context))) } catch (_: Exception) { null } ?: return null
        if (g.canonical.contains("{n}") && IntentModel.fill(g.canonical, prompt) == null) return null
        pendingGuess = Guess(g.canonical, prompt, System.currentTimeMillis())
        return "Ты имеешь в виду «${guessTitle(g.canonical, prompt)}»? Скажи «да» или «нет»."
    }

    private fun guessTitle(canonical: String, phrase: String): String = when {
        canonical.startsWith("skill:") -> "навык " + canonical.removePrefix("skill:")
        canonical.startsWith("learned:") -> canonical.removePrefix("learned:")
        canonical.startsWith("scenario:") -> "сценарий " + canonical.removePrefix("scenario:")
        canonical.startsWith("connect:") -> canonical.substringAfter('|') + " в приложении"
        canonical.startsWith("assoc:") -> Associations.byId(context, canonical.removePrefix("assoc:"))?.value ?: canonical
        else -> IntentModel.fill(canonical, phrase) ?: canonical
    }

    private suspend fun offlineAnswer(prompt: String, reason: String? = null): String {
        // Чаще уточнять: без интернета сначала спрашиваем, а не выполняем менее уверенную догадку
        if (PromptStore.clarifyLevel(context) == "often") askGuess(prompt, offline = true)?.let { return it }
        understood(prompt, relaxed = true)?.let { return it }
        // Спросили о том, что просили запомнить, а сеть пропала: отвечаем самой записью
        try { Topics.forQuestion(withContext(Dispatchers.IO) { Topics.all(context) }, prompt) } catch (_: Exception) { null }?.let { return Topics.answer(it, prompt) }
        val hits = withContext(Dispatchers.IO) { OfflineBrain.search(context, prompt) }
        if (hits.isNotEmpty() && hits.first().score >= 1.5) return "Из базы знаний (без интернета):\n" + KnowledgeRank.answer(hits)
        return (reason?.let { "$it\n" } ?: "") + "Без интернета на это ответить не могу. Офлайн работают: команды телефона, музыка, будильники и таймеры, " +
            "заметки, навыки («мои навыки») и база знаний («что ты знаешь про …»)."
    }

    // ---------------------------------------------------------------- сводка старых сообщений

    /**
     * Когда за пределами окна истории накопилось достаточно старых сообщений, сжимает их в короткую сводку.
     * Модель дальше получает сводку и последние сообщения, а не весь чат: помнит давнее и тратит меньше токенов.
     */
    private fun summarizeInBackground() {
        val chatId = ChatHistory.currentId(context)
        val all = ChatHistory.load(context, chatId)
        val old = all.dropLast(chatHistory)
        val previous = ChatHistory.summary(context, chatId)
        val fresh = old.filter { it.timestamp > (previous?.upTo ?: 0L) }
        if (fresh.size < summaryBatch || !summarizing.compareAndSet(false, true)) return
        summaryScope.launch {
            try {
                val transcript = fresh.joinToString("\n") {
                    (if (it.role == "user") "Пользователь: " else "Ассистент: ") + it.text.take(400)
                }
                val messages = JSONArray()
                    .put(JSONObject().put("role", "system").put("content",
                        "Сожми переписку в краткую сводку до 150 слов по-русски: что известно о пользователе, о чём договорились, " +
                            "важные числа и имена, незаконченные дела. Без вступлений." +
                            (previous?.let { " Прежняя сводка (дополни её): ${it.text}" } ?: "")))
                    .put(JSONObject().put("role", "user").put("content", transcript))
                val result = client.sendConversation(messages, null, effort = "low", maxTokens = 500)
                if (result is GroqResult.FinalText && result.text.isNotBlank()) {
                    ChatHistory.setSummary(context, chatId, ChatHistory.Summary(result.text.trim(), fresh.last().timestamp))
                }
            } catch (e: Exception) {
                // не получилось — попробуем в следующий раз
            } finally {
                summarizing.set(false)
            }
        }
    }

    private suspend fun runLocal(command: LocalCommand): String? {
        if (command.name == "say") return command.args["text"] as? String
        val args = JSONObject()
        for ((key, value) in command.args) args.put(key, if (value is Collection<*>) JSONArray(value.toList()) else value)
        val result = execute(command.name, args)
        // Приложение не нашлось по названию: пусть разберётся модель (она знает, как оно называется на значке)
        if (command.name == "open_app" && result.startsWith("Не нашёл")) return null
        return result
    }

    /** «Мой город — Астана», «меня зовут Анна»: запоминаем на телефоне, чтобы ассистент знал пользователя. */
    private suspend fun setProfile(field: String, value: String): String {
        val v = value.trim().trimEnd('.', '!')
        if (v.isEmpty()) return "Не расслышал, что запомнить."
        return when (field.trim().lowercase()) {
            "name", "имя" -> { UserProfile.setName(context, v); "Хорошо, буду звать тебя $v." }
            "city", "город" -> {
                val city = withContext(Dispatchers.IO) { Weather.geocode(v) }
                if (city == null) "Не нашёл город «$v». Попробуй назвать по-другому."
                else { UserProfile.setCity(context, city); "Запомнил: твой город — ${city.name}. Погоду и местные данные буду брать для него." }
            }
            else -> "Могу запомнить имя или город."
        }
    }

    /**
     * Поиск в интернете. Погоду берём из прогноза без ИИ; ответ поиска проверяем на бессмыслицу
     * (температура вроде +65°) и один раз перепроверяем.
     */
    private suspend fun webSearchChecked(query: String): String {
        if (Weather.isWeatherQuery(query)) Weather.report(context, query)?.let { return it }
        var answer = client.webSearch(query)
        if (Sanity.implausibleTemperature(answer)) {
            answer = client.webSearch("$query (в градусах Цельсия; прошлый ответ был нереальным, проверь данные)")
            if (Sanity.implausibleTemperature(answer)) answer += Sanity.WARNING
        }
        return answer
    }

    /** Уровни 2 и 3: запрос к модели. */
    private suspend fun askModel(prompt: String, normalizedPhrase: String, fromVoice: Boolean = false): String {
        val history = ChatHistory.load(context)
        val recent = history.takeLast(4).map { it.text }
        // Свои приложения с Frend Connect, упомянутые в просьбе, — добавляем функции приложений
        val connectHit = try { FrendConnect.targets(context).any { t -> TextMatch.normalize(t.label).let { it.length >= 3 && TextMatch.normalize(prompt).contains(it) } } } catch (_: Exception) { false }
        val groups = Tools.groupsFor(listOf(prompt) + recent) + if (connectHit) setOf("apps") else emptySet()
        val commandMode = groups.isNotEmpty()

        val window = if (commandMode) commandHistory else chatHistory
        val messages = JSONArray().apply {
            put(JSONObject().apply {
                put("role", "system")
                put("content", client.systemPrompt())
            })
            val visualLevel = PromptStore.visualLevel(context)
            if (PromptStore.builtInEnabled(context, PromptStore.VISUAL) &&
                PromptStore.wantVisualNote(visualLevel, commandMode, AssistantPrompt.wantsVisual(prompt), groups)) {
                put(JSONObject().put("role", "system").put("content",
                    AssistantPrompt.VISUAL_NOTE + if (visualLevel == "often") " " + AssistantPrompt.VISUAL_OFTEN else ""))
            }
            put(JSONObject().put("role", "system").put("content", PromptStore.clarifyNote(PromptStore.clarifyLevel(context))))
            if (FollowUp.isComplaint(prompt) && !QuestionGuard.isQuestion(prompt)) put(JSONObject().put("role", "system").put("content",
                "Пользователь ОПИСАЛ ПРОБЛЕМУ, а не попросил действие: ничего не включай и не выключай сам. Узнай состояние (device_info), объясни причину и предложи, что сделать, — сделаешь после «да»."))
            if (QuestionGuard.isQuestion(prompt)) put(JSONObject().put("role", "system").put("content",
                "Это ВОПРОС, а не просьба что-то изменить: ничего не включай и не выключай. Узнай состояние (device_info) и ответь; если что-то не так — предложи, что сделать."))
            if (AssistantPrompt.wantsBoard(prompt) && PromptStore.builtInEnabled(context, PromptStore.BOARD)) put(JSONObject().put("role", "system").put("content", AssistantPrompt.BOARD_NOTE))
            // Свои указания пользователя и включённые навыки-инструкции из «Промпт и навыки»
            PromptStore.systemAddition(context, prompt)?.let { put(JSONObject().put("role", "system").put("content", it)) }
            // Опыт: похожие прошлые просьбы и чем кончилось; что умеет упомянутое приложение
            listOfNotNull(ContextSense.hintText(snapshot), ContextGate.hint(nowState()), try { FollowUp.recentNote(recentTurns(ChatHistory.currentId(context)), System.currentTimeMillis()) } catch (_: Exception) { null },
                try { Experience.recall(context, prompt) } catch (_: Exception) { null }, try { PhoneCapabilities.hintFor(context, prompt) } catch (_: Exception) { null },
                try { Topics.hintFor(context, prompt) } catch (_: Exception) { null })
                .joinToString("\n").ifBlank { null }?.let { put(JSONObject().put("role", "system").put("content", it)) }
            // Что известно о приложениях из просьбы и команды своих приложений (Frend Connect)
            try { AppCatalog.hintFor(context, prompt)?.let { put(JSONObject().put("role", "system").put("content", it)) } } catch (_: Exception) {}
            try { FrendConnect.hint(context)?.let { put(JSONObject().put("role", "system").put("content", it)) } } catch (_: Exception) {}
            // Личная база знаний: подходящие записи подсказываем модели (номера, коды, справки пользователя)
            try {
                val hits = OfflineBrain.search(context, prompt, 3).filter { it.score >= 2.0 }
                if (hits.isNotEmpty()) put(JSONObject().put("role", "system").put("content",
                    "Из базы знаний пользователя (используй, если относится к вопросу):\n" + hits.joinToString("\n") { "• ${it.fact.title}: ${it.fact.body.take(300)}" }))
            } catch (_: Exception) {}
            ChatHistory.summary(context)?.let { sum ->
                put(JSONObject().apply {
                    put("role", "system")
                    put("content", "Краткое содержание более ранней части разговора: ${sum.text}")
                })
            }
            val shown = history.takeLast(window)
            for ((i, m) in shown.withIndex()) {
                // Пометку «голосом» ставим прямо перед самим запросом: последним остаётся сообщение пользователя
                if (fromVoice && i == shown.lastIndex && m.role != "assistant" && PromptStore.builtInEnabled(context, PromptStore.VOICE)) {
                    put(JSONObject().apply {
                        put("role", "system")
                        put("content", AssistantPrompt.VOICE_NOTE)
                    })
                }
                put(JSONObject().apply {
                    put("role", if (m.role == "assistant") "assistant" else "user")
                    // Схемы и мини-приложения из прошлых ответов модели не нужны — экономим токены
                    put("content", VisualSpec.stripForModel(m.text))
                })
            }
        }
        // Как понята короткая реплика — прямо перед ней
        followNote?.let { note ->
            if (messages.length() > 1) {
                val last = messages.getJSONObject(messages.length() - 1)
                messages.put(messages.length() - 1, JSONObject().put("role", "system").put("content", note))
                messages.put(last)
            }
        }
        val multi = AgentPlan.multiStep(prompt)
        if (multi && messages.length() > 1 && PromptStore.builtInEnabled(context, PromptStore.PLAN)) {
            // Подсказка про план — системным сообщением перед последней репликой пользователя
            val last = messages.getJSONObject(messages.length() - 1)
            messages.put(messages.length() - 1, JSONObject().put("role", "system").put("content", AgentPlan.NOTE))
            messages.put(last)
        }
        val tools = AppSettings.filterTools(context, if (commandMode) Tools.subset(groups, plan = multi) else Tools.compact)

        // Лимит почти кончился: короче и проще, чтобы хватило на дольше
        val tight = ModelBudget.tight(context)
        val maxTok = Modes.maxTokens(ModePicker.depth(context), commandMode, AssistantPrompt.wantsVisual(prompt))
        // Быстрый голос: первая законченная фраза звучит, пока модель дописывает остальное
        val early = onEarlySpeech?.takeIf { Speaker.fast(context) }?.let { say ->
            val splitter = EarlySpeech()
            val cb: (String) -> Unit = { piece -> splitter.feed(piece)?.let { first -> spokenEarly = first; say(first) } }
            cb
        }
        return when (val result = client.sendConversation(
            messages, tools,
            // Глубина ответа из быстрого выбора режимов (Быстро / Обычно / Глубоко)
            effort = if (tight) "low" else Modes.effort(ModePicker.depth(context), commandMode),
            maxTokens = if (tight) minOf(maxTok, 700) else maxTok,
            onText = early,
            // «Не то» и дела из нескольких шагов — самой умной модели
            role = if (!tight && (multi || followNote?.startsWith("Пользователь сказал «не то»") == true)) ModelRoutes.SMART else null
        ).also { answeredBy = ModelRouter.last?.let { ModelRoutes.nice(it.model) }.orEmpty() }) {
            is GroqResult.FinalText ->
                if (Sanity.implausibleTemperature(result.text)) result.text + Sanity.WARNING else result.text
            is GroqResult.FunctionCalls -> runAgent(prompt, normalizedPhrase, messages, tools, result)
        }
    }

    // ---------------------------------------------------------------- несколько шагов подряд и план

    /** Функции, которые только узнают что-то: их результат может понадобиться следующему шагу. */
    private val infoTools = setOf(
        "find_contact", "device_info", "web_search", "list_notes", "search_notes", "calendar_list", "list_reminders",
        "find_files", "find_media", "music_library", "notifications", "read_screen", "shared_folder", "list_digests", "recognize_image"
    )

    /**
     * Выполняет функции, которые вызвала модель. Если задача из нескольких шагов (есть план или результат нужен дальше),
     * отдаёт результаты модели и продолжает — до 5 кругов, как агент. Простые команды — как раньше: один круг, без второго запроса.
     */
    private suspend fun runAgent(prompt: String, phrase: String, messages: JSONArray, tools: JSONArray, first: GroqResult.FunctionCalls): String {
        var current = first
        val convo = JSONArray().apply { for (i in 0 until messages.length()) put(messages.get(i)) }
        val shown = ArrayList<String>()
        var plan: List<String> = emptyList()
        var planDone = 0
        var final: String? = null
        val multi = AgentPlan.multiStep(prompt)
        for (round in 1..5) {
            val outputs = current.calls.map { call ->
                if (call.name == "update_plan") {
                    AgentPlan.steps(call.arguments).takeIf { it.isNotEmpty() }?.let { plan = it }
                    planDone = call.arguments.optInt("done", planDone).coerceIn(0, plan.size)
                    "План принят. Выполняй шаги по порядку и обновляй план."
                } else execute(call.name, call.arguments)
            }
            if (round == 1) learn(phrase, current.calls)
            current.calls.forEachIndexed { i, c -> if (c.name != "update_plan") shown += outputs[i] }
            // Ждём «да/нет» от пользователя — дальше не идём
            if (asks.isNotEmpty()) break
            val analysis = current.calls.any { it.name == "shared_folder" && it.arguments.optString("action") in setOf("read", "sql") }
            val needMore = analysis || (plan.isNotEmpty() && planDone < plan.size) ||
                (multi && current.calls.any { it.name in infoTools || it.name == "update_plan" })
            if (!needMore) break
            convo.put(current.assistantMessage)
            current.calls.forEachIndexed { i, call ->
                convo.put(JSONObject().put("role", "tool").put("tool_call_id", call.id).put("content", outputs[i].take(3000)))
            }
            val next = try { client.sendConversation(convo, tools, effort = "low", maxTokens = 1200) } catch (e: Exception) { break }
            if (next is GroqResult.FinalText) { final = next.text.takeIf { it.isNotBlank() }; if (plan.isNotEmpty()) planDone = plan.size; break }
            current = next as GroqResult.FunctionCalls
        }
        val text = final ?: shown.filter { it.isNotBlank() }.joinToString("\n")
        return if (plan.size >= 2) text + AgentPlan.visual(plan, planDone) else text
    }

    /** Запоминаем: одно действие — фразу и шаблон с числами; несколько безопасных — связку. */
    private suspend fun learn(phrase: String, calls: List<ToolCall>) {
        val real = calls.filter { it.name != "update_plan" }
        if (real.isEmpty() || !real.all { Learning.cacheable(it.name, it.arguments) }) return
        if (real.size == 1) {
            val c = real.first()
            patternDao.upsert(CommandPatternEntity(phrase = phrase, functionName = c.name, argumentsJson = c.arguments.toString()))
            val t = Learning.template(phrase)
            val g = Learning.generalize(phrase, c.arguments)
            if (t != null && g != null) patternDao.upsert(CommandPatternEntity(phrase = t, functionName = c.name, argumentsJson = g.toString()))
        } else if (real.size <= 5) {
            patternDao.upsert(CommandPatternEntity(phrase = phrase, functionName = Learning.MACRO, argumentsJson = Learning.macroJson(real.map { it.name to it.arguments })))
        }
    }

    /** Выученное: точная фраза, шаблон с числами, похожая фраза, связка или то, чему научил пользователь. */
    private suspend fun runLearned(phrase: String, depth: Int = 0): String? {
        val hit = patternDao.find(phrase)
            ?: Learning.template(phrase)?.let { patternDao.find(it) }
            ?: patternDao.top(300).firstOrNull { !it.phrase.startsWith(Learning.TEMPLATE_PREFIX) && Learning.close(it.phrase, phrase) }
            ?: return null
        val result = when (hit.functionName) {
            Learning.TAUGHT -> {
                if (depth > 0) return null
                val commands = try { JSONArray(hit.argumentsJson).let { a -> (0 until a.length()).map { a.optString(it) } } } catch (e: Exception) { return null }
                commands.map { cmd ->
                    val n = normalize(cmd)
                    LocalCommands.parse(cmd)?.let { runLocal(it) } ?: runLearned(n, depth + 1) ?: askModel(cmd, n, false)
                }.joinToString("\n")
            }
            Learning.MACRO -> Learning.macroCalls(hit.argumentsJson).filter { Learning.cacheable(it.first, it.second) }
                .map { (n, a) -> execute(n, a) }.joinToString("\n").ifBlank { return null }
            else -> {
                val raw = try { JSONObject(hit.argumentsJson) } catch (e: Exception) { JSONObject() }
                val args = if (hit.phrase.startsWith(Learning.TEMPLATE_PREFIX)) Learning.fill(raw, phrase) ?: return null else raw
                if (!Learning.cacheable(hit.functionName, args)) return null
                execute(hit.functionName, args)
            }
        }
        patternDao.upsert(hit.copy(useCount = hit.useCount + 1, lastUsed = System.currentTimeMillis()))
        return result
    }

    /** «Когда я говорю …, делай …»: запоминаем связку команд пользователя. */
    private suspend fun teach(phrase: String, commands: List<String>): String {
        patternDao.upsert(CommandPatternEntity(phrase = phrase, functionName = Learning.TAUGHT, argumentsJson = JSONArray(commands).toString()))
        return "Запомнил: на «$phrase» буду делать — " + commands.joinToString("; ") + ". Работает без интернета." +
            VisualSpec.block(VisualSpec.listJson("«$phrase»", "steps", commands.map { Visual.Item(it) }))
    }

    /** «Чему ты научился» — таблица выученного. */
    private suspend fun learnedList(): String {
        val all = patternDao.top(200)
        if (all.isEmpty()) return "Пока ничего не выучил. Я запоминаю команды, которые понял через модель, — в следующий раз выполняю их сам, без интернета."
        val taught = all.count { it.functionName == Learning.TAUGHT }
        val rows = all.take(25).map { p ->
            listOf(p.phrase.removePrefix(Learning.TEMPLATE_PREFIX).replace("#", "N"),
                when (p.functionName) { Learning.TAUGHT -> "твоя связка"; Learning.MACRO -> "связка действий"; else -> p.functionName }, p.useCount.toString())
        }
        val table = org.json.JSONObject().put("type", "table").put("title", "Чему я научился").put("columns", JSONArray(listOf("Фраза", "Что делаю", "Раз")))
            .put("rows", JSONArray(rows.map { JSONArray(it) }))
        return "Выучено фраз: ${all.size} (из них твоих связок: $taught). Они выполняются без модели и без интернета. «Забудь фразу …» — удалить." +
            VisualSpec.block(table)
    }

    // ---------------------------------------------------------------- выполнение функций

    private fun JSONObject.optStringOrNull(key: String): String? =
        if (has(key) && !isNull(key)) optString(key).takeIf { it.isNotBlank() } else null

    private fun JSONObject.optIntOrNull(key: String): Int? =
        if (has(key) && !isNull(key)) optInt(key, Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE } else null

    /** Список строк из аргумента: массив или одна строка. */
    private fun JSONObject.optStringList(key: String): List<String> {
        val array = optJSONArray(key)
        if (array != null) {
            return (0 until array.length()).map { array.optString(it) }.filter { it.isNotBlank() }
        }
        return optStringOrNull(key)?.let { listOf(it) } ?: emptyList()
    }

    private fun sharedFolder(a: JSONObject, confirmed: Boolean): String = when (a.optString("action", "list")) {
        "read" -> SharedFolder.read(context, a.optString("name", ""), a.optStringOrNull("query"))
        "sql" -> SharedFolder.sql(a.optString("name", ""), a.optString("sql", ""))
        "write" -> SharedFolder.write(a.optString("name", ""), a.optString("content", ""), a.optBoolean("append", false), confirmed)
        "merge" -> SharedFolder.merge(a.optStringList("names"), a.optStringOrNull("output"), a.optBoolean("dedupe", false), confirmed)
        "convert" -> SharedFolder.convert(a.optString("name", ""), a.optStringOrNull("output"), confirmed)
        else -> SharedFolder.list(context, a.optStringOrNull("folder"))
    }

    /** Переключатели из шторки: автоповорот меняем напрямую, остальные нажимаем через службу специальных возможностей. */
    private suspend fun quickSetting(setting: String, state: String): String {
        val want: Boolean? = when (state.lowercase()) { "on" -> true; "off" -> false; else -> null }
        if (TextMatch.normalize(setting).contains("фонар")) return PhoneActions.setFlashlight(context, want ?: true)
        if (QuickSettings.resolve(setting) == "rotation") return withContext(Dispatchers.IO) { SystemActions.rotation(context, want) }
        // Shizuku → сами → плитка в шторке → экран настроек, с проверкой результата и журналом (SystemToggle)
        return SystemToggle.set(context, setting, want)
    }

    /** Распознаёт текст на картинке из общей папки моделью с «зрением». */
    private suspend fun recognizeImage(name: String?, task: String?, saveAs: String?, confirmed: Boolean): String {
        if (!saveAs.isNullOrBlank() && !confirmed && withContext(Dispatchers.IO) { SharedFolder.outputExists(saveAs) }) {
            return Confirm.ask("Файл «$saveAs» уже есть в Исходящих. Перезаписать его результатом распознавания?")
        }
        val file = withContext(Dispatchers.IO) { SharedFolder.imageFile(name) }
            ?: return "Не нашёл картинку. Положи её во Входящие или прикрепи в чате кнопкой 📎."
        val encoded = withContext(Dispatchers.IO) { ImageUtil.jpegBase64(file) }
            ?: return "Не смог открыть «${file.name}»."
        val prompt = (task?.takeIf { it.isNotBlank() } ?: "Перепиши весь текст с изображения точно, как он написан.") +
            " Отвечай только результатом, без пояснений."
        val text = client.vision(encoded, prompt)
        if (saveAs.isNullOrBlank()) return text
        val saved = withContext(Dispatchers.IO) { SharedFolder.saveRecognized(saveAs, text, confirmed) }
        return "$saved\n\n" + text.take(600)
    }

    /** Выполняет одну функцию. Никогда не бросает исключений: ошибка возвращается текстом. */
    private suspend fun execute(name: String, a: JSONObject, confirmedArg: Boolean = false): String {
        val confirmed = confirmedArg || approvedStep?.let { Deliberate.approves(it, name) } == true
        // Модель решила переключить, а пользователь только спросил — не переключаем, показываем состояние
        val complaint = FollowUp.isComplaint(currentPrompt)
        if (name in QuestionGuard.changing && (QuestionGuard.isQuestion(currentPrompt) || complaint)) {
            val topic = QuestionGuard.statusTopic(currentPrompt) ?: "toggles"
            return (if (complaint && !QuestionGuard.isQuestion(currentPrompt)) "Ты описал проблему — сам ничего не переключаю. Скажи, что сделать (например, «перезапусти вайфай»). "
                else "Ты спросил — ничего не переключаю. ") + withContext(Dispatchers.IO) { DeviceActions.report(context, topic) }
        }
        // Самопроверка: модель сама решила сделать важное, а такого ещё не было и цель в просьбе не названа — сначала план
        if (!confirmed && route == "model" && selfCheckOn() &&
            SelfCheck.needsCheck(name, a, currentPrompt, try { Experience.episodes(context).takeLast(2000) } catch (_: Exception) { emptyList() })) {
            asks.add(PendingAction(name, a))
            return SelfCheck.question(name, a)
        }
        toolsUsed += name
        try { callsUsed += FollowUp.Call(name, a.keys().asSequence().associateWith { k -> a.opt(k)?.toString().orEmpty() }) } catch (_: Exception) {}
        val result = executeRaw(name, a, confirmed)
        if (Confirm.isAsk(result)) {
            asks.add(PendingAction(name, a))
            return Confirm.question(result)
        }
        return result
    }

    private suspend fun executeRaw(name: String, a: JSONObject, confirmed: Boolean): String {
        val enabled = context.getSharedPreferences("assistant_prefs", android.content.Context.MODE_PRIVATE)
            .getBoolean("feature_$name", true)
        if (!enabled) return "Функция «$name» отключена в настройках."
        return try {
        when (name) {
            "set_alarm" -> PhoneActions.setAlarm(
                context, a.optInt("hour", 0), a.optInt("minute", 0), a.optStringOrNull("label")
            )
            "flashlight" -> PhoneActions.setFlashlight(context, a.optBoolean("on", true))
            "open_camera" -> PhoneActions.openCamera(context, a.optStringOrNull("mode"))
            "take_screenshot" -> PhoneActions.takeScreenshot(context)
            "open_app" -> PhoneActions.openApp(context, a.optString("name", ""))
            "open_browser" -> PhoneActions.openBrowser(
                context, a.optStringOrNull("url"), a.optStringOrNull("search_query")
            )
            "open_settings" -> PhoneActions.openSettings(context, a.optStringOrNull("section"))
            "open_dialer" -> PhoneActions.openDialer(context, a.optStringOrNull("number"))
            "open_whatsapp" -> PhoneActions.openWhatsApp(
                context, a.optStringOrNull("phone"), a.optStringOrNull("message")
            )

            "play_music" -> withContext(Dispatchers.IO) {
                MusicActions.playMusic(
                    context, a.optString("query", ""), a.optBoolean("shuffle", false),
                    a.optStringOrNull("mood"), a.optStringOrNull("genre"), a.optBoolean("liked", false)
                )
            }
            "music_control" -> MusicActions.control(context, a.optString("action", ""), a.optIntOrNull("amount"))
            "calculate" -> a.optString("expression").let { e -> Calc.eval(e)?.let { "${e.replace("*", " × ").replace("/", " ÷ ")} = ${Calc.format(it)}" } ?: "Не смог посчитать «$e»" }
            "music_wave" -> withContext(Dispatchers.IO) {
                MusicActions.wave(context, a.optString("kind", "my_wave"), a.optStringOrNull("mood"), a.optStringOrNull("preset"), a.optStringOrNull("query"))
            }
            "set_volume" -> MusicActions.setVolume(
                context, a.optString("action", ""), a.optIntOrNull("percent"), a.optStringOrNull("stream")
            )
            "music_rate" -> withContext(Dispatchers.IO) {
                MusicActions.rate(
                    context, a.optString("action", ""), a.optStringOrNull("query"), a.optStringList("moods"),
                    a.optStringOrNull("genre"), a.optIntOrNull("energy"), a.optStringOrNull("tempo")
                )
            }
            "music_tags" -> withContext(Dispatchers.IO) { MusicActions.tags(context, a.optString("action", ""), a.optStringOrNull("file")) }
            "music_library" -> withContext(Dispatchers.IO) {
                MusicActions.library(context, a.optStringOrNull("query"))
            }
            "playlist" -> withContext(Dispatchers.IO) {
                MusicActions.playlist(
                    context, a.optString("action", ""), a.optStringOrNull("name"),
                    a.optStringList("queries"), a.optBoolean("shuffle", false), confirmed,
                    a.optBoolean("current", false), a.optStringOrNull("target")
                )
            }

            "find_media" -> withContext(Dispatchers.IO) {
                MediaActions.findMedia(
                    context, a.optString("kind", "photo"), a.optStringOrNull("query"),
                    a.optInt("limit", 5), a.optBoolean("open", false)
                )
            }
            "find_files" -> withContext(Dispatchers.IO) {
                MediaActions.findFiles(
                    context, a.optStringOrNull("query"), a.optStringOrNull("folder"),
                    a.optInt("limit", 10), a.optBoolean("open", false)
                )
            }

            "shared_folder" -> when (a.optString("action", "list")) {
                "ocr" -> recognizeImage(a.optStringOrNull("name"), a.optStringOrNull("task"), a.optStringOrNull("save_as"), confirmed)
                else -> withContext(Dispatchers.IO) { sharedFolder(a, confirmed) }
            }

            "call_contact" -> withContext(Dispatchers.IO) { ContactActions.call(context, a.optString("name", ""), confirmed) }
            "message_contact" -> withContext(Dispatchers.IO) {
                ContactActions.message(context, a.optString("name", ""), a.optStringOrNull("text"), a.optStringOrNull("app"))
            }
            "find_contact" -> withContext(Dispatchers.IO) { ContactActions.info(context, a.optString("name", "")) }

            "device_info" -> withContext(Dispatchers.IO) { DeviceActions.report(context, a.optString("section", "all")) }
            "read_screen" -> ScreenAssist.ask(context, currentPrompt)
            // «Сделай за меня» — теперь полноценное управление экраном; «покажи как» — подсказки по шагам
            "screen_guide" -> if (a.optBoolean("auto", false)) ScreenAgent.run(context, a.optString("goal", ""))
                else withContext(Dispatchers.Main) { ScreenGuide.start(context, a.optString("goal", ""), false) }
            "screen_agent" -> ScreenAgent.run(context, a.optString("goal", ""))
            "apps" -> appsAction(a.optString("action", "list"), a.optString("app"))
            "app_command" -> FrendConnect.call(context, a.optString("app"), a.optString("command"),
                try { JSONObject(a.optString("args").ifBlank { "{}" }) } catch (_: Exception) { JSONObject() })
            "update_plan" -> "План принят"
            "teach" -> teach(a.optString("phrase"), a.optJSONArray("commands")?.let { arr -> (0 until arr.length()).map { arr.optString(it) } }.orEmpty())
            "learned" -> learnedList()
            "forget" -> {
                val what = normalize(a.optString("phrase"))
                if (what.isEmpty() || what == "все" || what == "всё") {
                    if (!confirmed) Confirm.ask("Забыть всё выученное (${patternDao.count()} фраз)? Команды снова будут понимать через модель.")
                    else "Забыл всё: ${patternDao.deleteAll()} фраз."
                } else {
                    val n = patternDao.delete(what) + (Learning.template(what)?.let { patternDao.delete(it) } ?: 0)
                    if (n > 0) "Забыл «$what»." else "Такой выученной фразы нет. Скажи «чему ты научился» — покажу список."
                }
            }
            "mini_apps" -> withContext(Dispatchers.Main) { MiniApps.command(context, a.optStringOrNull("name")) }
            "kb" -> withContext(Dispatchers.IO) {
                when (a.optString("action", "search")) {
                    "add" -> OfflineBrain.remember(context, a.optString("text"))
                    "list" -> OfflineBrain.listText(context)
                    "build" -> OfflineBrain.buildReference(context, client, a.optString("text"))
                    "delete" -> {
                        val hits = OfflineBrain.search(context, a.optString("text"), 3)
                        if (hits.isEmpty()) "В базе нет записи про «${a.optString("text")}»."
                        else if (!confirmed) Confirm.ask("Удалить из базы знаний: ${hits.joinToString("; ") { "«${it.fact.title}»" }}?")
                        else "Удалил записей: ${OfflineBrain.deleteFacts(context, hits.map { it.fact.id })}."
                    }
                    else -> {
                        val hits = OfflineBrain.search(context, a.optString("text"))
                        if (hits.isEmpty()) "В базе знаний про это ничего нет. Добавить: «запомни факт: …» или «собери справочник по …»."
                        else KnowledgeRank.answer(hits)
                    }
                }
            }
            "skills" -> withContext(Dispatchers.IO) {
                when (a.optString("action", "list")) {
                    "create" -> OfflineBrain.createSkill(context, client, a.optString("text"))
                    "on" -> OfflineBrain.toggleSkill(context, a.optString("text"), true)
                    "off" -> OfflineBrain.toggleSkill(context, a.optString("text"), false)
                    else -> OfflineBrain.skillsText(context)
                }
            }
            "brain" -> withContext(Dispatchers.IO) {
                when (a.optString("action", "stats")) {
                    "train" -> OfflineBrain.train(context, client, patternDao.top(80).filter { !it.phrase.startsWith(Learning.TEMPLATE_PREFIX) && it.functionName != Learning.TAUGHT }.map { it.phrase })
                    "offline", "online", "auto" -> { OfflineBrain.setMode(context, a.optString("action")); "Режим мозга: ${OfflineBrain.modeTitle(a.optString("action"))}." }
                    else -> OfflineBrain.stats(context) + " Режим: ${OfflineBrain.modeTitle(OfflineBrain.mode(context))}."
                }
            }
            "dev_report" -> withContext(Dispatchers.IO) { DevReport.share(context) }
            "screen_control" -> ScreenActions.control(context, a.optString("action", ""), a.optStringOrNull("text"), a.optStringOrNull("direction"))
            "screen_translate" -> ScreenAssist.translate(context, TranslateBatch.targetFrom(a.optString("language", "русский")))
            "live_screen" -> ScreenAssist.setLive(context, a.optBoolean("on", true))
            "files" -> withContext(Dispatchers.IO) {
                when (a.optString("action", "storage")) {
                    "organize" -> FileOrganizer.organize(context, a.optStringOrNull("folder"), a.optStringOrNull("by"), confirmed)
                    "undo" -> FileOrganizer.undo(context, confirmed)
                    "big" -> FileOrganizer.biggestFiles()
                    "duplicates" -> FileOrganizer.duplicates(a.optStringOrNull("folder"))
                    else -> FileOrganizer.storageReport()
                }
            }
            "notifications" -> NotificationActions.read(context, a.optStringOrNull("app"))
            "close_app" -> withContext(Dispatchers.IO) { ScreenActions.closeApp(context, a.optString("name", ""), confirmed) }
            "grant_permissions" -> withContext(Dispatchers.IO) {
                if (!Shell.available(context)) "Shizuku: ${ShizukuShell.state(context).text}. Включи консоль в настройках и выдай Shizuku разрешение для Assistant."
                else ShizukuPower.report(ShizukuPower.grantAll(context))
            }
            "web_search" -> webSearchChecked(a.optString("query", ""))
            "set_profile" -> setProfile(a.optString("field", ""), a.optString("value", ""))
            "schedule_digest" -> DigestActions.add(context, a.optString("topic", ""), a.optStringOrNull("time"))
            "list_digests" -> DigestActions.list(context)
            "cancel_digest" -> DigestActions.cancel(context, a.optStringOrNull("query"), confirmed)
            "set_brightness" -> withContext(Dispatchers.IO) {
                SystemActions.brightness(context, a.optIntOrNull("percent"), a.optStringOrNull("change"))
            }
            "quick_setting" -> quickSetting(a.optString("setting", ""), a.optString("state", "toggle"))

            "set_timer" -> ReminderActions.setTimer(context, a.optInt("seconds", 0), a.optStringOrNull("label"))
            "set_reminder" -> ReminderActions.setReminder(
                context, a.optString("text", ""), a.optIntOrNull("in_minutes"), a.optStringOrNull("date"), a.optStringOrNull("time")
            )
            "list_reminders" -> ReminderActions.list(context)
            "schedule_command" -> ScheduledCommands.schedule(context, a.optString("command"),
                if (a.has("in_minutes")) a.optDouble("in_minutes") else null, a.optStringOrNull("time"), a.optStringOrNull("date"), a.optBoolean("daily"))
            "scheduled_commands" -> if (a.optString("action") == "cancel") ScheduledCommands.cancel(context, a.optStringOrNull("query")) else ScheduledCommands.list(context)
            "cancel_reminder" -> ReminderActions.cancel(context, a.optStringOrNull("query"), confirmed)
            "calendar_add" -> withContext(Dispatchers.IO) {
                CalendarActions.add(
                    context, a.optString("title", ""), a.optStringOrNull("date"), a.optStringOrNull("time"),
                    a.optIntOrNull("duration_minutes"), a.optStringOrNull("description")
                )
            }
            "calendar_list" -> withContext(Dispatchers.IO) {
                CalendarActions.list(context, a.optStringOrNull("date"), a.optIntOrNull("days"))
            }

            "create_note" -> NoteActions.createNote(context, a.optString("text", ""))
            "list_notes" -> NoteActions.listNotes(context)
            "search_notes" -> NoteActions.searchNotes(context, a.optString("query", ""))
            "delete_note" -> NoteActions.deleteNote(context, a.optString("query", ""), confirmed)
            else -> "Неизвестная функция: $name"
        }
    } catch (e: Exception) {
        FriendlyError.local(e, "выполнить «$name»")
        }
    }
}

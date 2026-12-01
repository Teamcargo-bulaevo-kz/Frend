package com.example.assistant

import android.content.Context
import android.view.accessibility.AccessibilityEvent

/**
 * Обучение показом: «запиши сценарий почта» — и ты сам делаешь: открыл Chrome, открыл сайт, нажал кнопку.
 * Ассистент через службу специальных возможностей видит твои действия и превращает их в шаги сценария
 * ([AgentScript]): открыть приложение, нажать «надпись», ввести текст, «Ввод», листать, паузы. «■ Готово»
 * на полоске сверху или «Пятница, готово» — сценарий сохранён; запускается фразой с его названием.
 * Пароли не записываются никогда (поля паролей пропускаются).
 */
object ScreenRecorder {

    @Volatile var recording = false
        private set
    private var demo = DemoRecorder()
    private var name = ""
    private var startedAt = 0L

    fun start(context: Context, title: String): String {
        if (AssistantAccessibilityService.instance == null)
            return "Для записи нужна служба специальных возможностей «Assistant» (или «Выдать все разрешения через Shizuku»)."
        demo = DemoRecorder()
        name = title.trim()
        startedAt = System.currentTimeMillis()
        recording = true
        Privacy.setScreenAllowed(context, true)
        // Запись начали, когда приложение уже открыто, — первым шагом откроем его же
        AssistantAccessibilityService.instance?.let { svc ->
            val pkg = svc.currentPackage()
            if (pkg.isNotEmpty() && pkg != context.packageName) demo.add(DemoRecorder.Event(DemoRecorder.Kind.WINDOW, pkg, "", "", svc.currentAppLabel(), at = System.currentTimeMillis()))
        }
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            ScreenOverlay.showAgentBar("⏺ Запись${if (name.isNotBlank()) " «$name»" else ""}: делай сам, я запоминаю", "■ Готово") { finishFromBar(context) }
        }
        return "Запись пошла${if (name.isNotBlank()) " («$name»)" else ""}. Делай всё сам: открой приложение, нажимай, вводи — я запоминаю. " +
            "Когда закончишь — «■ Готово» на полоске сверху или скажи «готово». Пароли не записываю."
    }

    private fun finishFromBar(context: Context) {
        val msg = finish(context, null)
        ScreenOverlay.showCard("Сценарий", msg, 12_000L)
        Speaker.speak(context, msg.substringBefore('.') + ".")
        ChatHistory.append(context, "assistant", msg); ChatHistory.onChanged?.invoke()
    }

    /** Остановить и сохранить. newName — название, если сказали при остановке («готово, назови почта»). */
    fun finish(context: Context, newName: String?): String {
        if (!recording) return "Запись не идёт. Скажи «запиши сценарий …», чтобы показать мне, что делать."
        recording = false
        android.os.Handler(android.os.Looper.getMainLooper()).post { ScreenOverlay.removeAgentBar() }
        val steps = demo.finish()
        if (steps.isEmpty()) return "Ничего не записал: я не увидел действий. Попробуй ещё раз — нажимай по кнопкам, а не жестами."
        val title = newName?.trim()?.takeIf { it.isNotBlank() } ?: name.ifBlank { demo.firstApp.ifBlank { "Сценарий" } + " " + java.text.SimpleDateFormat("HH:mm", java.util.Locale("ru")).format(startedAt) }
        val saved = ScreenAgent.saveScript(context, title, title, steps, listOf(title))
        // Сам себя учит: придумает другие фразы, надписи кнопок и похожие задачи (если есть интернет)
        ScenarioTrainer.expandInBackground(context, title)
        val list = steps.take(12).map { Visual.Item(describe(it)) }
        return saved + " Скажи «$title» — и я повторю. Сейчас придумаю другие способы это попросить." + VisualSpec.block(VisualSpec.listJson("Сценарий «$title»", "steps", list))
    }

    fun cancel() {
        recording = false
        android.os.Handler(android.os.Looper.getMainLooper()).post { ScreenOverlay.removeAgentBar() }
    }

    fun describe(s: AgentScript.Step): String = when (s.action) {
        "open_app" -> "Открыть «${s.text}»"
        "open_url" -> "Открыть сайт ${s.text}"
        "tap" -> "Нажать «${s.text}»"
        "long_press" -> "Долго нажать «${s.text}»"
        "type" -> "Ввести «${s.text}»"
        "enter" -> "Ввод"
        "send" -> "Отправить"
        "scroll" -> if (s.dir == "up") "Листать вверх" else "Листать вниз"
        "swipe" -> "Свайп ${s.dir}"
        "wait" -> "Подождать ${VisualView.fmt(s.sec)} с"
        "wait_video" -> "Досмотреть ролик"
        "back" -> "Назад"
        "home" -> "Домой"
        "repeat" -> "Повторить ${s.times} раз"
        "task" -> "Сделать: ${s.text}"
        else -> s.action
    }

    /** Событие службы → запись. */
    fun onEvent(service: AssistantAccessibilityService, e: AccessibilityEvent) {
        val pkg = e.packageName?.toString().orEmpty()
        if (pkg.isEmpty() || pkg == service.packageName) return
        // В банках, кошельках и менеджерах паролей ничего не записываем
        if (AppCatalog.isSensitive(service, pkg)) return
        val kind = when (e.eventType) {
            AccessibilityEvent.TYPE_VIEW_CLICKED -> DemoRecorder.Kind.CLICK
            AccessibilityEvent.TYPE_VIEW_LONG_CLICKED -> DemoRecorder.Kind.LONG_CLICK
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> DemoRecorder.Kind.TEXT
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> DemoRecorder.Kind.SCROLL
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> DemoRecorder.Kind.WINDOW
            else -> return
        }
        val source = try { e.source } catch (_: Exception) { null }
        var label = e.text?.joinToString(" ")?.trim().orEmpty()
        if (label.isBlank()) label = e.contentDescription?.toString()?.trim().orEmpty()
        if (label.isBlank() && source != null) {
            label = (source.text ?: source.contentDescription)?.toString()?.trim().orEmpty()
            if (label.isBlank()) for (i in 0 until source.childCount) {
                val ch = source.getChild(i) ?: continue
                val t = (ch.text ?: ch.contentDescription)?.toString()?.trim().orEmpty()
                if (t.isNotBlank()) { label = t; break }
            }
        }
        val viewId = source?.viewIdResourceName.orEmpty()
        val appLabel = if (kind == DemoRecorder.Kind.WINDOW) try {
            service.packageManager.getApplicationLabel(service.packageManager.getApplicationInfo(pkg, 0)).toString()
        } catch (_: Exception) { "" } else ""
        val dy = if (kind == DemoRecorder.Kind.SCROLL && android.os.Build.VERSION.SDK_INT >= 28) e.scrollDeltaY else 0
        demo.add(DemoRecorder.Event(kind, pkg, label.take(80), viewId, appLabel, e.isPassword || source?.isPassword == true, dy, System.currentTimeMillis()))
    }
}

/**
 * Превращает поток событий (нажатия, ввод, смена окна, прокрутка) в шаги сценария. Чистый Kotlin, есть тесты.
 * Правила: запуск приложения с рабочего стола → open_app; нажатие → tap по надписи; ввод — один шаг с итоговым
 * текстом (после поиска и адресной строки сам добавляет «Ввод»); прокрутка — не чаще раза в 1,5 с; пауза > 3 с → wait.
 */
class DemoRecorder {

    enum class Kind { CLICK, LONG_CLICK, TEXT, SCROLL, WINDOW }

    data class Event(val kind: Kind, val pkg: String, val label: String, val viewId: String = "", val appLabel: String = "",
                     val password: Boolean = false, val scrollDy: Int = 0, val at: Long = 0L)

    private val steps = ArrayList<AgentScript.Step>()
    private var pkg = ""
    private var lastAt = 0L
    private var typing: Event? = null
    private var lastScrollAt = 0L
    var firstApp = ""
        private set

    private fun launcher(p: String) = p.contains("launcher") || p.contains(".home") || p == "com.miui.home" || p.endsWith(".trebuchet")
    private fun system(p: String) = p == "com.android.systemui" || p.contains("inputmethod") || p.contains("keyboard") || p.endsWith(".ime") ||
        p == "com.google.android.inputmethod.latin" || p == "com.touchtype.swiftkey"
    private fun searchField(viewId: String) = Regex("url|search|query|omnibox|address|location_bar|find", RegexOption.IGNORE_CASE).containsMatchIn(viewId)
    private val submitWords = listOf("отправ", "найти", "поиск", "искать", "ok", "ок", "готово", "войти", "далее", "продолж", "send", "search", "go", "next", "done", "login", "sign in")

    fun add(e: Event) {
        if (system(e.pkg)) return
        // долгая пауза перед действием — тоже часть сценария (страница грузилась, видео играло); ставится после ввода
        val gap = if (steps.isNotEmpty() && lastAt > 0 && e.at - lastAt > 3000 && e.kind != Kind.TEXT && e.kind != Kind.SCROLL)
            AgentScript.Step("wait", sec = ((e.at - lastAt) / 1000.0).coerceAtMost(8.0).let { Math.round(it * 10) / 10.0 }) else null
        when (e.kind) {
            Kind.WINDOW -> {
                if (e.pkg != pkg) {
                    flushTyping(enter = typing?.let { searchField(it.viewId) } == true)
                    if (!launcher(e.pkg)) {
                        val fromHome = pkg.isEmpty() || launcher(pkg)
                        if (fromHome && e.appLabel.isNotBlank()) {
                            gap?.let { steps += it }
                            steps += AgentScript.Step("open_app", text = e.appLabel)
                            if (firstApp.isBlank()) firstApp = e.appLabel
                        }
                    }
                    pkg = e.pkg
                } else if (typing?.let { searchField(it.viewId) } == true) flushTyping(enter = true)
            }
            Kind.CLICK, Kind.LONG_CLICK -> {
                if (launcher(e.pkg)) { lastAt = e.at; return } // запуск с рабочего стола запишется по смене окна
                if (pkg.isEmpty()) pkg = e.pkg
                val t = typing
                if (t != null) {
                    // «Найти» сразу после ввода — сама кнопка отправки; долгая пауза — ввод отправили клавиатурой, страница грузилась
                    val submit = submitWords.any { e.label.lowercase().contains(it) }
                    flushTyping(enter = searchField(t.viewId) && (!submit || e.at - t.at > 2500))
                }
                gap?.let { steps += it }
                if (e.label.isNotBlank()) steps += AgentScript.Step(if (e.kind == Kind.CLICK) "tap" else "long_press", text = e.label)
            }
            Kind.TEXT -> {
                if (e.password) { typing = null; return }
                typing = e
            }
            Kind.SCROLL -> {
                if (e.at - lastScrollAt < 1500) return
                flushTyping(enter = false)
                lastScrollAt = e.at
                steps += AgentScript.Step("scroll", dir = if (e.scrollDy < 0) "up" else "down")
            }
        }
        lastAt = e.at
    }

    private fun flushTyping(enter: Boolean) {
        val t = typing ?: return
        typing = null
        if (t.label.isBlank()) return
        // поле поиска/адреса в браузере, где ввели адрес сайта — надёжнее открыть сайт напрямую
        val url = Regex("^(https?://)?[\\p{L}0-9-]+(\\.[\\p{L}0-9-]+)+(/\\S*)?$")
        if (enter && url.matches(t.label.trim()) && Regex("url|omnibox|address|location", RegexOption.IGNORE_CASE).containsMatchIn(t.viewId)) {
            steps += AgentScript.Step("open_url", text = t.label.trim()); return
        }
        steps += AgentScript.Step("type", text = t.label)
        if (enter) steps += AgentScript.Step("enter")
    }

    fun finish(): List<AgentScript.Step> {
        flushTyping(enter = typing?.let { searchField(it.viewId) } == true)
        // хвостовая пауза не нужна
        while (steps.isNotEmpty() && steps.last().action == "wait") steps.removeAt(steps.lastIndex)
        return steps.toList()
    }
}

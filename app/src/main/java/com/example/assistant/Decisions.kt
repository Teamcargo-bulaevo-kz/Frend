package com.example.assistant

/**
 * «Почему ты так сделал?» — ассистент помнит, каким путём понял последнюю просьбу: правило, твоя ассоциация,
 * сценарий, понималка (с уверенностью), модель (и какие действия она вызвала). Объяснение подсказывает, как
 * поправить: «не то», «свяжи „…“ с „…“», редактор сценария.
 *
 * Учёба по переформулировке: просьба не удалась, а сразу после ты сказал иначе и получилось —
 * значит, это одно и то же. Ассистент сам запоминает ассоциацию «старые слова → новые» (помечена «сам»).
 * Если она сработала не так — «не то» сразу её убирает. Чистая логика, есть тесты.
 */
object Decisions {

    data class Decision(val prompt: String, val route: String, val detail: String, val tools: List<String>, val answer: String, val at: Long)

    @Volatile var last: Decision? = null

    private val routeText = mapOf(
        "schedule" to "Увидел время в просьбе — не выполнил сразу, а поставил в расписание",
        "feature" to "Это команда самого ассистента",
        "connect" to "Это команда твоего приложения (Frend Connect)",
        "assoc" to "Сработала ассоциация",
        "assoc_new" to "Ты попросил связать фразы — запомнил ассоциацию",
        "goal" to "Ты поставил задачу на обучение",
        "apps" to "Это команда про приложения",
        "scenario" to "Это команда про сценарии",
        "agent" to "Это задача на экране — управлял телефоном сам",
        "rules" to "Сработало встроенное правило",
        "question" to "Это вопрос о состоянии — ответил, ничего не переключая",
        "screen" to "Включён «живой экран», и ты спросил про экран",
        "music" to "Нашёл это в музыке на телефоне",
        "learned" to "Эту фразу я уже выучил раньше",
        "skill" to "Сработал навык",
        "understood" to "Понималка нашла похожую команду",
        "guess" to "Не был уверен — переспросил",
        "offline" to "Без интернета ответил своими силами",
        "model" to "Спросил модель"
    )

    /** Текст объяснения. Чистая логика. */
    fun explain(d: Decision?): String {
        if (d == null) return "Пока нечего объяснять: я ещё ничего не делал в этом запуске."
        val sb = StringBuilder("Ты сказал: «${d.prompt.take(100)}».\n")
        sb.append(routeText[d.route] ?: "Решил так").append(detailText(d)).append('.')
        if (d.tools.isNotEmpty()) sb.append("\nДействия: ").append(d.tools.distinct().joinToString(", ") { toolTitle(it) }).append('.')
        sb.append("\nИтог: ").append(VisualSpec.plain(d.answer).lineSequence().firstOrNull().orEmpty().take(140))
        sb.append("\n\nЕсли не то — скажи «не то» и скажи по-другому").append(when (d.route) {
            "understood", "model", "learned", "guess" -> ", или свяжи сам: «свяжи „${d.prompt.take(40)}“ с „…“»."
            "assoc" -> ", или поправь ассоциацию в «Обучение → Ассоциации»."
            "agent", "scenario" -> ". Ход мыслей и шаги — «покажи свои мысли», поправить — в редакторе сценария."
            else -> "."
        })
        return sb.toString()
    }

    private fun detailText(d: Decision): String {
        if (d.detail.isBlank()) return ""
        return when (d.route) {
            "understood" -> {
                val (canon, score) = d.detail.split('|').let { it[0] to it.getOrNull(1) }
                ": «${canonTitle(canon)}»" + (score?.toDoubleOrNull()?.let { ", уверенность ${(it * 100).toInt()}%" } ?: "")
            }
            "assoc" -> ": ${d.detail}"
            else -> ": ${d.detail}"
        }
    }

    private fun canonTitle(c: String) = when {
        c.startsWith("scenario:") -> "сценарий " + c.removePrefix("scenario:")
        c.startsWith("skill:") -> "навык " + c.removePrefix("skill:")
        c.startsWith("assoc:") -> "ассоциация"
        c.startsWith("connect:") -> "команда приложения " + c.removePrefix("connect:").replace('|', ' ')
        c.startsWith("learned:") -> c.removePrefix("learned:")
        else -> c
    }

    private fun toolTitle(t: String) = when (t) {
        "quick_setting" -> "переключатель"; "play_music" -> "музыка"; "open_app" -> "открыть приложение"; "send_message" -> "сообщение"
        "call" -> "звонок"; "set_alarm" -> "будильник"; "set_volume" -> "громкость"; "set_brightness" -> "яркость"; "flashlight" -> "фонарик"
        else -> t
    }

    // ---------------------------------------------------------------- учёба по переформулировке

    /** Пути, после которых новая формулировка точно «сработала» (а не просто болтовня модели). */
    val concreteRoutes = setOf("rules", "understood", "connect", "scenario", "agent", "learned", "skill", "music", "feature")

    /**
     * Стоит ли запомнить «prev → current» ассоциацией. Осторожно: только короткие команды, не вопросы,
     * не позже 3 минут, прошлая не удалась (или ты сказал «не то»), а новая выполнена конкретным путём.
     * И всегда нужно общее значимое слово (не глагол): «включи ноггано» → «включи басту» — это другая просьба, а не синоним.
     */
    fun rephraseWorthy(prev: String, prevFailed: Boolean, negativeBetween: Boolean, current: String, currentRoute: String,
                       currentFailed: Boolean, ageMs: Long): Boolean {
        if (!prevFailed && !negativeBetween) return false
        if (currentFailed || currentRoute !in concreteRoutes || ageMs > 3 * 60_000) return false
        val p = TextMatch.normalize(prev); val c = TextMatch.normalize(current)
        if (p.isBlank() || c.isBlank() || p == c) return false
        val pw = p.split(' '); val cw = c.split(' ')
        if (pw.size > 6 || cw.size > 12) return false
        if (QuestionGuard.isQuestion(prev) || QuestionGuard.isQuestion(current)) return false
        if (Lessons.isRetry(prev) || Lessons.isNegative(prev) || Lessons.isNegative(current)) return false
        // Расписание и «научись/свяжи» не запоминаем — это не синонимы
        if (ScheduledCommands.parse(current) != null || Associations.parseVoice(current) != null || LearningGoals.parseLearn(current) != null) return false
        return sharesStem(pw, cw)
    }

    private val verbStems = setOf("вклю", "выкл", "откл", "откр", "закр", "запу", "пост", "сдел", "пока", "найд", "напи", "отпр", "позв", "дава",
        "пожа", "можн", "може", "хочу", "вруб", "выру", "сыгр", "игра", "проч", "скаж", "очен", "плиз", "сейч")

    /** Есть общее значимое слово (по первым 4 буквам, не глагол-команда): «вруби джем» и «включи мой джем». */
    fun sharesStem(a: List<String>, b: List<String>): Boolean {
        fun stems(w: List<String>) = w.filter { it.length >= 4 }.map { it.replace('ё', 'е').take(4) }.filter { it !in verbStems }.toSet()
        return stems(a).intersect(stems(b)).isNotEmpty()
    }
}

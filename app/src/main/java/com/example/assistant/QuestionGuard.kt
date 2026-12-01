package com.example.assistant

/**
 * Вопрос — не команда. «Что с интернетом?», «работает ли вайфай», «почему не ловит сеть», «включён ли блютуз» —
 * это просьба узнать состояние, а не переключить. Без этой проверки понималка находила похожий пример
 * («дай интернет») и включала Wi-Fi. Здесь — распознавание вопроса и список действий, которые меняют телефон.
 * Чистый Kotlin, есть тесты.
 */
object QuestionGuard {

    private val questionStarts = listOf(
        "что с", "что там с", "что у меня с", "как там", "как с", "как у меня", "почему", "зачем", "отчего", "есть ли", "работает ли",
        "включен ли", "включено ли", "выключен ли", "подключен ли", "ловит ли", "какой", "какая", "какое", "какие", "сколько", "ли ",
        "а что с", "а как", "что случилось с", "что не так с", "почему не", "что происходит с"
    )
    private val imperative = setOf(
        "включи", "выключи", "отключи", "вруби", "выруби", "вырубай", "подключи", "сделай", "поставь", "открой", "запусти", "дай", "убери",
        "включить", "выключить", "отключить", "переключи", "активируй"
    )

    /** Фраза — вопрос о состоянии (а не просьба что-то сделать). */
    fun isQuestion(raw: String): Boolean {
        val t = TextMatch.normalize(raw)
        if (t.isBlank()) return false
        if (isPoliteRequest(t)) return false
        val first = t.substringBefore(' ')
        if (first in imperative) return false
        if (raw.trim().endsWith("?")) return true
        if (questionStarts.any { t.startsWith(it) }) return true
        // «вайфай работает?», «интернет есть» без глагола-приказа
        val w = t.split(' ')
        return w.size <= 5 && w.any { it == "ли" } ||
            w.size <= 4 && w.last() in setOf("работает", "есть", "ловит", "включен", "включено", "выключен", "подключен", "тупит", "пропал", "пропало")
    }

    private val politeLead = setOf("можешь", "можете", "можно", "сможешь", "пожалуйста", "давай", "ты", "мне", "не", "мог", "могла", "могли", "бы", "ка",
        "а", "и", "ну", "слушай", "плиз", "по-братски", "быстро", "срочно", "ли")
    private val requestVerb = Regex("^(?:вкл|выкл|откл|подкл|переключ|вруб|выруб|сдела|постав|откр|запуст|убав|прибав|увелич|уменьш|верн|убер|настр|актив|деактив)")

    /** «Можешь включить вайфай?», «пожалуйста выключи блютуз», «ты не мог бы убавить звук» — это просьба, хоть и с вопросом. */
    fun isPoliteRequest(normalized: String): Boolean {
        val w = normalized.split(' ').filter { it.isNotBlank() }
        val i = w.indexOfFirst { it !in politeLead }
        if (i <= 0) return false            // нет вежливого начала — решает обычная логика
        if (w.take(i).none { it in setOf("можешь", "можете", "можно", "сможешь", "пожалуйста", "давай", "мог", "могла", "могли", "плиз") }) return false
        return requestVerb.containsMatchIn(w[i])
    }

    /** Действия, которые меняют телефон: на вопрос их не выполняем. */
    val changing = setOf("quick_setting", "flashlight", "set_brightness", "set_volume", "close_app", "grant_permissions", "set_alarm")

    /** Канонические команды понималки, которые что-то переключают. */
    fun changingCanonical(canonical: String): Boolean {
        val c = canonical.lowercase()
        return listOf("включи", "выключи", "отключи", "громкость", "яркость", "громче", "тише", "закрой", "поставь будильник").any { c.startsWith(it) }
    }

    /** О чём вопрос: сеть/интернет/вайфай → network; блютуз/режим полёта/… → toggles; иначе null. */
    fun statusTopic(raw: String): String? {
        val t = TextMatch.normalize(raw)
        return when {
            listOf("интернет", "инет", "сеть", "сети", "сетью", "вайфай", "wifi", "wi fi", "вай фай", "сигнал", "мобильн", "4g", "5g", "lte", "связь", "связи").any { t.contains(it) } -> "network"
            listOf("блютуз", "bluetooth", "режим полета", "авиарежим", "геолокац", "gps", "nfc", "нфс", "не беспокоить", "точка доступа", "модем").any { t.contains(it) } -> "toggles"
            listOf("заряд", "батаре", "аккумулятор").any { t.contains(it) } -> "battery"
            listOf("памят", "место", "хранилищ").any { t.contains(it) } -> "memory_all"
            else -> null
        }
    }
}

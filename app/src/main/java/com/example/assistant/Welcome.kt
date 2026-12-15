package com.example.assistant

/**
 * Пустой чат: приветствие по времени суток и подсказки, с чего начать. Сначала свои привычки на это время,
 * потом то, что владелец просит чаще всего, в конце примеры по времени суток. Чистый Kotlin, есть тесты.
 */
object Welcome {

    fun greeting(hour: Int): String = when (hour) {
        in 5..11 -> "Доброе утро!"
        in 12..17 -> "Добрый день!"
        in 18..22 -> "Добрый вечер!"
        else -> "Доброй ночи!"
    }

    fun subtitle(hour: Int, personal: Boolean): String =
        if (personal) "Напиши или скажи. Обычно в это время ты просишь:" else when (hour) {
            in 5..11 -> "Напиши или скажи. Например, с чего начать утро:"
            in 18..23, in 0..4 -> "Напиши или скажи. Например, перед сном:"
            else -> "Напиши или скажи. Можно начать с примера:"
        }

    fun defaults(hour: Int): List<String> = when (hour) {
        in 5..11 -> listOf("Какая погода сегодня?", "Включи мою волну", "Что запланировано на сегодня?", "Сводка телефона")
        in 12..17 -> listOf("Через час напомни сделать перерыв", "Включи спокойную музыку", "Что на экране?", "Что занимает место?")
        in 18..22 -> listOf("Поставь будильник на 7:30", "Какая погода завтра?", "Включи спокойную музыку", "Кто тратит заряд?")
        else -> listOf("Поставь будильник на 7:00", "Включи тихую музыку", "Включи фонарик", "Какая погода завтра?")
    }

    /**
     * [habits] — пары (просьба, минута суток) из привычек; [frequent] — успешные просьбы, по одной на раз.
     * Возвращает до [max] подсказок без повторов, короткие, с заглавной буквы.
     */
    fun suggestions(minuteOfDay: Int, habits: List<Pair<String, Int>>, frequent: List<String>, max: Int = 6): List<String> {
        val out = LinkedHashMap<String, String>()
        fun add(s: String) {
            val t = s.trim().trimEnd('.', '!')
            if (t.length < 3 || t.length > 42 || out.size >= max) return
            val key = t.lowercase().replace('ё', 'е').replace(Regex("[^\\p{L}\\p{N} ]"), "").trim()
            if (key.isNotEmpty() && key !in out) out[key] = t.replaceFirstChar { it.uppercaseChar() }
        }
        // Привычки рядом с текущим временем (±90 минут, через полночь тоже)
        habits.filter { (_, m) -> val d = Math.abs(m - minuteOfDay); minOf(d, 1440 - d) <= 90 }
            .sortedBy { (_, m) -> val d = Math.abs(m - minuteOfDay); minOf(d, 1440 - d) }
            .take(3).forEach { add(it.first) }
        // Частые: не реже трёх раз, по убыванию
        frequent.groupBy { it.trim().lowercase() }.filter { it.value.size >= 3 }
            .entries.sortedByDescending { it.value.size }.take(4).forEach { add(it.value.last()) }
        defaults(minuteOfDay / 60).forEach { add(it) }
        return out.values.toList()
    }
}

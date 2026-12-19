package com.example.assistant

/**
 * Порядок экрана настроек: разделы собраны в группы по смыслу (голос, режимы, умения, обучение, вид).
 * Чистая логика, тест проверяет, что у каждого раздела экрана есть группа.
 */
object SettingsGroups {

    /** Группа → разделы в нужном порядке. Пустое название группы — без подписи (самое верхнее). */
    val order: List<Pair<String, List<String>>> = listOf(
        "" to listOf("Главное", "Каждый день"),
        "Режимы" to listOf("Энергопотребление", "Глубина ответов", "Офлайн-мозг"),
        "Голос и разговор" to listOf("Голос и слово активации", "Микрофон", "Диалог", "Звуковые сигналы"),
        "Умения" to listOf("Основные функции", "Экран", "Планировщик и сообщения", "Приложения и интеграции",
            "Наглядность: диаграммы, схемы, доска", "Функции команд"),
        "Обучение и память" to listOf("Самообучение", "Память, промпт и навыки"),
        "Вид" to listOf("Внешний вид")
    )

    /** Разделы, о которых группа не знает, уходят в конец в исходном порядке (чтобы ничего не потерялось). */
    fun arrange(titles: List<String>): List<Pair<String, List<String>>> {
        val known = order.flatMap { it.second }.toSet()
        val out = order.map { (g, list) -> g to list.filter { it in titles } }.filter { it.second.isNotEmpty() }.toMutableList()
        val rest = titles.filter { it !in known }
        if (rest.isNotEmpty()) out += "Другое" to rest
        return out
    }
}

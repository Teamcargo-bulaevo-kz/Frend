package com.example.assistant

/**
 * Быстрый выбор режимов (как выбор модели и усилий): питание, мозг (онлайн/офлайн), глубина ответа.
 * Чистая часть: названия, подпись для кнопки, глубина → параметры модели. Есть тесты.
 */
object Modes {

    const val FAST = "fast"
    const val NORMAL = "normal"
    const val DEEP = "deep"
    val depths = listOf(FAST, NORMAL, DEEP)

    fun depthTitle(d: String) = when (d) { FAST -> "Быстро"; DEEP -> "Глубоко"; else -> "Обычно" }
    fun depthDescribe(d: String) = when (d) {
        FAST -> "короткие ответы, модель почти не размышляет, быстрее и экономнее"
        DEEP -> "модель думает дольше, подробные и точные ответы, сложные задачи; медленнее"
        else -> "баланс скорости и качества"
    }

    /** Глубина размышления модели. Команды («включи вайфай») всегда быстрые, на «Глубоко» чуть вдумчивее. */
    fun effort(depth: String, commandMode: Boolean): String = when {
        commandMode -> if (depth == DEEP) "medium" else "low"
        depth == FAST -> "low"
        depth == DEEP -> "high"
        else -> "medium"
    }

    /** Лимит длины ответа. */
    fun maxTokens(depth: String, commandMode: Boolean, visual: Boolean): Int = when {
        visual -> 5000
        commandMode -> 1024
        depth == FAST -> 1200
        depth == DEEP -> 4096
        else -> 2048
    }

    val brains = listOf("auto", "online", "offline")
    fun brainTitle(m: String) = when (m) { "online" -> "Только онлайн"; "offline" -> "Только офлайн"; else -> "Авто" }
    fun brainDescribe(m: String) = when (m) {
        "online" -> "всегда через ИИ в интернете (Groq), без сети не отвечаю на сложное"
        "offline" -> "без интернета: команды, навыки, база знаний; ничего не уходит в сеть"
        else -> "онлайн, а без сети сам перехожу на офлайн"
    }

    fun powerShort(level: String) = when (level) { "eco" -> "Эконом"; "max" -> "Максимум"; else -> "Обычный" }  // PowerMode.ECO / MAX

    /** Подпись кнопки у поля ввода: «⚡ Обычный · 🧠 Авто · 💭 Обычно ▾». Если заряд перевёл в эконом — видно стрелкой. */
    fun pill(power: String, effective: String, brain: String, depth: String): String {
        val p = if (effective != power) "${powerShort(power)}→${powerShort(effective).lowercase()}" else powerShort(power)
        val b = when (brain) { "online" -> "Онлайн"; "offline" -> "Офлайн"; else -> "Авто" }
        return "⚡ $p · 🧠 $b · 💭 ${depthTitle(depth)} ▾"
    }

    // ---------------------------------------------------------------- вид чата

    const val SIMPLE = "simple"
    const val FULL = "full"
    val looks = listOf(SIMPLE, FULL)

    fun lookTitle(look: String) = if (look == FULL) "Подробный" else "Простой"

    fun lookDescribe(look: String) = if (look == FULL)
        "Под каждым ответом: как понял, время, копировать, оценка; все быстрые кнопки"
    else "Чисто: подсказка «как понял» только когда я угадывал, оценка под последним ответом, три быстрые кнопки"
}

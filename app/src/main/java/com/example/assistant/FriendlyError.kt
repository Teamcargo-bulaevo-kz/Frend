package com.example.assistant

/** Понятные сообщения вместо «Groq API error 429: {...}». Чистый Kotlin, есть тесты. */
object FriendlyError {

    fun text(e: Throwable): String = fromMessage(e.message.orEmpty(), e)

    internal fun fromMessage(message: String, e: Throwable? = null): String {
        val m = message.lowercase()
        return when {
            "429" in m && ("per day" in m || "(tpd)" in m || "(rpd)" in m) ->
                "Дневной лимит ИИ закончился. Простые команды (музыка, фонарик, будильник, Wi-Fi) работают и без него, а вопросы к ИИ — позже."
            "429" in m || "rate limit" in m -> {
                val wait = MusicTagger.retryDelayMs(message)?.let { (it / 1000.0).toInt() + 1 }
                "ИИ сейчас занят: лимит запросов в минуту." + (wait?.let { " Повтори примерно через " + (if (it < 100) "$it с." else ModelBudget.inMinutes(it * 1000L) + ".") } ?: " Повтори через минуту.")
            }
            "401" in m || "403" in m -> "ИИ не принял ключ доступа. Проверь его: меню, «Модели ИИ»."
            "timeout" in m || e is java.net.SocketTimeoutException -> "ИИ долго не отвечает. Попробуй ещё раз."
            e is java.net.UnknownHostException || e is java.net.ConnectException || "unable to resolve" in m ->
                "Нет интернета. Команды без ИИ (музыка, фонарик, будильник) работают и так."
            else -> "Не получилось: ${message.take(120).ifBlank { "неизвестная ошибка" }}"
        }
    }

    /**
     * Ошибки самого телефона (файлы, разрешения, память) — человеческими словами.
     * [what] — что делали: «сохранить», «открыть файл»; попадает в начало фразы.
     */
    fun local(e: Throwable, what: String = ""): String {
        val m = (e.message ?: "").lowercase()
        val head = if (what.isBlank()) "Не получилось" else "Не получилось $what"
        val why = when {
            "enospc" in m || "no space" in m -> "в памяти телефона не хватает места. Освободи немного и повтори"
            e is SecurityException || "permission" in m || "eacces" in m || "denied" in m -> "нет разрешения. Выдай доступ в настройках (или через Shizuku) и повтори"
            e is java.io.FileNotFoundException || "enoent" in m -> "файл не найден: возможно, его переместили или удалили"
            e.javaClass.simpleName == "ActivityNotFoundException" -> "на телефоне нет приложения, которое это умеет"
            e is OutOfMemoryError -> "слишком большой файл для памяти телефона"
            e is java.net.UnknownHostException || e is java.net.ConnectException -> "нет интернета"
            e is java.net.SocketTimeoutException || "timeout" in m -> "долго нет ответа, попробуй ещё раз"
            else -> e.message?.take(100)?.takeIf { it.isNotBlank() }?.let { "($it)" } ?: "неизвестная ошибка"
        }
        return if (why.startsWith("(")) "$head $why" else "$head: $why."
    }
}

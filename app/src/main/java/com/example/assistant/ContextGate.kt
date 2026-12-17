package com.example.assistant

/**
 * Проверка по обстановке: команда плеера или книги имеет смысл, только когда музыка играет или книга читается.
 * «Сначала», «заново», «повторяй», «надоела» без музыки почти всегда про другое, поэтому такие фразы
 * не уходят в плеер, а ответ «Сейчас ничего не играет» на фразу не про музыку перепроверяется моделью.
 * Чистый Kotlin, проверяется тестами.
 */
object ContextGate {

    /** Что сейчас идёт в Frend: для проверки команд и подсказки модели. */
    data class Now(
        val track: String = "",        // название песни в плеере Frend ("" — плеер пуст)
        val playing: Boolean = false,  // играет (а не на паузе)
        val otherAudio: Boolean = false, // звук идёт из другого приложения
        val book: String = "",         // книга, которую читает Frend ("" — не читает)
        val bookReading: Boolean = false,
        val game: String = ""          // идёт игра голосом
    ) {
        val hasPlayer get() = track.isNotBlank()
    }

    private val musicRx = Regex(
        "(?<![\\p{L}])(песн|песен|трек|музык|музон|плеер|плейлист|альбом|мелоди|исполнител|певец|певиц|поет|спел|" +
            "играет|играют|звучит|волн[ауеы]|радио|громче|тише|bpm)"
    )
    private val bookRx = Regex("(?<![\\p{L}])(книг|книж|глав|чита|почитай|абзац|страниц)")

    private fun norm(t: String) = t.lowercase().replace('ё', 'е')

    /** В самой фразе есть слово про музыку: тогда «ничего не играет» — честный ответ. */
    fun aboutMusic(prompt: String): Boolean = musicRx.containsMatchIn(norm(prompt))

    fun aboutBook(prompt: String): Boolean = bookRx.containsMatchIn(norm(prompt))

    /** Действия плеера, которым нужна текущая песня (следующая и пауза работают и для чужих плееров). */
    private val needTrack = setOf("now_playing", "what", "shuffle", "repeat", "repeat_one", "seek", "restart", "sleep")

    /** Правило плеера сработало на фразу не про музыку, а плеер пуст: пропустить правило и понять иначе. */
    fun skipPlayerRule(name: String, action: String?, prompt: String, now: Now): Boolean {
        val needs = (name == "music_control" && action in needTrack) || (name == "music_wave" && action == "dislike_skip")
        return needs && !now.hasPlayer && !aboutMusic(prompt)
    }

    private val noPlayer = listOf("Сейчас ничего не играет")
    private val noBook = listOf("Сейчас ничего не читаю")

    /** Ответ означает «нечего делать: этого сейчас нет». */
    fun emptyContext(answer: String): Boolean {
        val a = answer.trimStart()
        return (noPlayer + noBook).any { a.startsWith(it) }
    }

    /** Пути без модели, которые могли понять фразу не так. */
    val guessRoutes = setOf("rules", "understood", "learned", "skill", "guess", "music", "feature", "assoc")

    /**
     * Перепроверить моделью: ответ «ничего не играет» (или «не читаю») на фразу не про музыку (не про книгу),
     * пришедший не от модели. Тогда фраза скорее всего была о другом.
     */
    fun reroute(prompt: String, route: String, answer: String): Boolean {
        if (route !in guessRoutes) return false
        val a = answer.trimStart()
        return when {
            noPlayer.any { a.startsWith(it) } -> !aboutMusic(prompt)
            noBook.any { a.startsWith(it) } -> !aboutBook(prompt)
            else -> false
        }
    }

    /** Без модели: честно сказать, что понял не до конца. */
    fun offlineReply(prompt: String): String =
        "Музыка сейчас не играет, а что ещё значит «${prompt.trim().take(60)}», я без интернета не понял. Скажи подробнее, например «начни игру заново» или «включи песню сначала»."

    /** Подсказка модели: что идёт сейчас, чтобы «сначала», «дальше», «повтори» понимать правильно. */
    fun hint(now: Now): String {
        val parts = ArrayList<String>()
        parts += when {
            now.hasPlayer && now.playing -> "в плеере Frend играет «${now.track}»"
            now.hasPlayer -> "плеер Frend на паузе («${now.track}»)"
            now.otherAudio -> "звук идёт из другого приложения"
            else -> "музыка не играет"
        }
        if (now.book.isNotBlank()) parts += if (now.bookReading) "Frend читает вслух книгу «${now.book}»" else "открыта книга «${now.book}» (на паузе)"
        if (now.game.isNotBlank()) parts += "идёт игра «${now.game}»"
        val tail = if (!now.hasPlayer && !now.otherAudio)
            " Слова «сначала», «заново», «повтори», «дальше», «надоело» сейчас НЕ про музыку: пойми их по разговору."
        else ""
        return "ЧТО ИДЁТ: " + parts.joinToString(", ") + "." + tail
    }
}

package com.example.assistant

import kotlin.random.Random

/**
 * Игры голосом и в чате: «Угадай мелодию» (на своей музыке), «Викторина», «Города», «Загадки».
 * Здесь только правила и тексты, без Android: проигрывание отрывка — эффект [Effect.Snippet], его выполняет GamePlayer.
 * Пока идёт игра, ответы владельца уходят сюда, а не в команды. Выйти: «хватит», «стоп игра», «конец игры».
 */
object Games {

    enum class Kind(val title: String) { MENU("Игры"), MELODY("Угадай мелодию"), QUIZ("Викторина"), CITIES("Города"), RIDDLE("Загадки") }

    sealed class Effect {
        data class Snippet(val trackId: Long, val fromMs: Long, val lengthMs: Long) : Effect()
        object Stop : Effect()
    }

    data class Song(val id: Long, val title: String, val artist: String, val durationMs: Long)
    data class Q(val question: String, val options: List<String>, val answer: Int)
    data class Riddle(val text: String, val answers: List<String>)
    data class Start(val kind: Kind, val topic: String = "")
    data class Reply(val text: String, val effect: Effect? = null, val over: Boolean = false)

    class State(val kind: Kind) {
        var round = 0
        var score = 0
        var tries = 0
        var lastAt = System.currentTimeMillis()
        // мелодия
        var songs: List<Song> = emptyList()
        var song: Song? = null
        var artistGuessed = false
        // викторина
        var questions: List<Q> = emptyList()
        // загадки
        var riddles: List<Riddle> = emptyList()
        // города
        val used = LinkedHashSet<String>()
        var letter: Char? = null
        var unknown: String? = null
    }

    const val ROUNDS = 5
    const val IDLE_MS = 10 * 60_000L

    // ---------------------------------------------------------------- начало и выход

    fun menuText(): String = "Во что сыграем?\n" +
        "- «Угадай мелодию» на твоей музыке\n" +
        "- «Викторина» (можно с темой: «викторина про космос»)\n" +
        "- «Города»\n" +
        "- «Загадки»\n" +
        "Выйти из игры: «хватит»."

    fun parseStart(text: String): Start? {
        val t = TextMatch.normalize(text)
        if (t.isEmpty()) return null
        if (Regex("^(давай |сыграем |поиграем |игра |играем |включи )?(в )?угада(й|ем|ть) (мелодию|песню|трек)$").matches(t)) return Start(Kind.MELODY)
        if (Regex("^(давай |давай сыграем |давай поиграем |сыграем |поиграем |игра |играем |играть )(в )?город(а|ами)?$").matches(t) || t == "игра в города") return Start(Kind.CITIES)
        if (Regex("^(давай |ну )?(загадай|загадывай)( мне)?( загадку| загадки| что нибудь)?$").matches(t) ||
            Regex("^(давай |хочу |поиграем в |сыграем в )?загадки$").matches(t)) return Start(Kind.RIDDLE)
        Regex("^(давай |устрой |сделай |начни |хочу |сыграем в |поиграем в )?викторин[аеуы]( (про|о|об|по|на тему|по теме) (.+))?$").find(t)?.let { m ->
            return Start(Kind.QUIZ, m.groupValues[4].trim())
        }
        if (Regex("^(давай |ну давай )?(сыграем|поиграем)( во что нибудь| в игру| с тобой)?$").matches(t) ||
            Regex("^(во что|во что нибудь) (поиграем|сыграем)$").matches(t) ||
            t in setOf("поиграй со мной", "хочу поиграть", "мне скучно", "давай играть", "какие есть игры", "какие игры ты знаешь")) return Start(Kind.MENU)
        return null
    }

    /** Ответ на меню: «города», «мелодию», «викторину про кино». */
    fun choice(text: String): Start? {
        parseStart(text)?.takeIf { it.kind != Kind.MENU }?.let { return it }
        val t = TextMatch.normalize(text)
        return when {
            t.contains("мелоди") || t.contains("песн") -> Start(Kind.MELODY)
            t.contains("город") -> Start(Kind.CITIES)
            t.contains("загад") -> Start(Kind.RIDDLE)
            t.contains("виктори") -> Start(Kind.QUIZ, Regex("(про|о|об|по|тема|теме) (.+)$").find(t)?.groupValues?.get(2).orEmpty())
            else -> null
        }
    }

    private val exits = setOf("хватит", "стоп", "стоп игра", "конец игры", "закончим", "заканчиваем", "выход", "выйти", "выйти из игры", "надоело",
        "не хочу играть", "больше не хочу", "хватит играть", "закончить игру", "закончи игру", "все хватит", "давай закончим")

    fun isExit(text: String): Boolean = TextMatch.normalize(text) in exits

    private val giveUps = setOf("сдаюсь", "не знаю", "я сдаюсь", "без понятия", "понятия не имею", "скажи ответ", "какой ответ", "покажи ответ", "дальше", "пропусти", "следующий", "следующая", "следующую")
    private fun isGiveUp(t: String) = t in giveUps
    private fun isHint(t: String) = t in setOf("подсказка", "подскажи", "дай подсказку", "намекни", "намек", "подсказку")
    private fun isScore(t: String) = t in setOf("счет", "какой счет", "сколько очков", "сколько у меня очков")
    private fun isRepeat(t: String) = t in setOf("еще раз", "повтори", "включи еще раз", "не расслышал", "еще", "давай еще раз")

    fun finish(s: State): String = when (s.kind) {
        Kind.MENU -> "Хорошо, поиграем в другой раз."
        Kind.CITIES -> "Закончили. Назвали городов: ${s.used.size}."
        else -> "Игра окончена. Счёт: ${s.score} из ${maxOf(s.round, 1).coerceAtMost(ROUNDS)}. ${praise(s.score, ROUNDS)}"
    }

    private fun praise(score: Int, of: Int): String = when {
        score >= of -> "Блестяще!"
        score * 5 >= of * 3 -> "Отлично!"
        score > 0 -> "Неплохо!"
        else -> "В следующий раз получится."
    }

    // ---------------------------------------------------------------- запуск

    fun start(kind: Kind, songs: List<Song> = emptyList(), quiz: List<Q>? = null, rnd: Random = Random.Default): Pair<State?, Reply> {
        val s = State(kind)
        return when (kind) {
            Kind.MENU -> s to Reply(menuText())
            Kind.MELODY -> {
                val pool = playable(songs)
                if (pool.size < 4) return null to Reply("Для «Угадай мелодию» нужно хотя бы 4 песни с названиями в памяти телефона. Найдено: ${pool.size}.", over = true)
                s.songs = pool.shuffled(rnd).take(ROUNDS)
                s to nextSong(s, "Угадай мелодию! $ROUNDS песен. Называй песню или исполнителя. «Ещё раз» — послушать снова, «подсказка», «сдаюсь».\n")
            }
            Kind.QUIZ -> {
                s.questions = (quiz?.takeIf { it.size >= 3 } ?: QUIZ.shuffled(rnd)).take(ROUNDS)
                s to Reply("Викторина! ${s.questions.size} вопросов, отвечай номером или словами.\n" + question(s))
            }
            Kind.RIDDLE -> {
                s.riddles = RIDDLES.shuffled(rnd).take(ROUNDS)
                s to Reply("Загадки! «Подсказка» — первая буква, «сдаюсь» — ответ.\n" + riddle(s))
            }
            Kind.CITIES -> {
                val first = CITIES.random(rnd)
                s.used += key(first); s.letter = lastLetter(first)
                s to Reply("Играем в города! Я начну: $first. Тебе на «${s.letter!!.uppercaseChar()}».")
            }
        }
    }

    // ---------------------------------------------------------------- ход владельца

    fun answer(s: State, text: String, rnd: Random = Random.Default): Reply {
        s.lastAt = System.currentTimeMillis()
        val t = TextMatch.normalize(text)
        if (isExit(text)) return Reply(finish(s), Effect.Stop, over = true)
        if (isScore(t) && s.kind != Kind.CITIES) return Reply("Счёт: ${s.score} из ${s.round}.")
        return when (s.kind) {
            Kind.MENU -> Reply(menuText())
            Kind.MELODY -> melody(s, t, rnd)
            Kind.QUIZ -> quiz(s, t)
            Kind.RIDDLE -> riddleAnswer(s, t)
            Kind.CITIES -> cities(s, t, rnd)
        }
    }

    // ---------------------------------------------------------------- угадай мелодию

    private val junkTitle = Regex("^(track|трек|audio|аудио|unknown|неизвестн|запись|record|voice|aud|vid|\\d+$)", RegexOption.IGNORE_CASE)

    fun playable(songs: List<Song>): List<Song> = songs.filter {
        it.durationMs >= 60_000 && it.title.isNotBlank() && !junkTitle.containsMatchIn(it.title.trim()) && TextMatch.key(cleanTitle(it.title)).length >= 2
    }.distinctBy { TextMatch.key(cleanTitle(it.title)) }

    /** Название без «(Remix)», «[Live]», «feat. …», номера в начале. */
    fun cleanTitle(title: String): String = title
        .replace(Regex("\\(.*?\\)|\\[.*?]"), " ")
        .replace(Regex("(?i)\\b(feat|ft)\\.?\\s.*$"), " ")
        .replace(Regex("^\\s*\\d{1,3}\\s*[-.)]\\s*"), "")
        .trim()

    /** Похож ли ответ на название или исполнителя: «на слух», с опечатками, внутри длинной фразы. */
    fun sounds(reply: String, target: String): Boolean {
        val r = TextMatch.key(reply); val k = TextMatch.key(target)
        if (k.length < 2 || r.isEmpty()) return false
        if (k.length >= 3 && r.contains(k)) return true
        if (TextMatch.similarity(r, k) >= 0.75) return true
        // Все значимые слова цели есть в ответе
        val words = TextMatch.normalize(target).split(' ').filter { it.length >= 3 }.map { TextMatch.key(it) }
        val replyWords = TextMatch.normalize(reply).split(' ').map { TextMatch.key(it) }
        return words.isNotEmpty() && words.all { w -> replyWords.any { it == w || (w.length >= 4 && TextMatch.similarity(it, w) >= 0.8) } }
    }

    private fun snippet(song: Song, part: Double, length: Long) =
        Effect.Snippet(song.id, (song.durationMs * part).toLong().coerceIn(0, maxOf(0, song.durationMs - length)), length)

    private fun nextSong(s: State, prefix: String = ""): Reply {
        val song = s.songs.getOrNull(s.round) ?: return Reply(prefix + finish(s), Effect.Stop, over = true)
        s.song = song; s.tries = 0; s.artistGuessed = false
        return Reply(prefix + "Песня ${s.round + 1} из ${s.songs.size}. Слушай!", snippet(song, 0.3, 10_000))
    }

    private fun reveal(song: Song) = "«${song.title}»" + if (song.artist.isNotBlank() && !song.artist.startsWith("<")) ", ${song.artist}" else ""

    private fun melody(s: State, t: String, rnd: Random): Reply {
        val song = s.song ?: return nextSong(s)
        if (isRepeat(t)) return Reply("Ещё раз, подольше.", snippet(song, if (s.tries % 2 == 0) 0.45 else 0.2, 15_000))
        if (isHint(t)) {
            s.tries++
            val hint = if (song.artist.isNotBlank() && !song.artist.startsWith("<") && !s.artistGuessed) "Исполнитель: ${song.artist}." else "Название начинается на «${cleanTitle(song.title).first().uppercaseChar()}»."
            return Reply(hint)
        }
        val title = cleanTitle(song.title)
        val okTitle = sounds(t, title)
        val okArtist = song.artist.isNotBlank() && !song.artist.startsWith("<") && sounds(t, song.artist)
        if (okTitle) {
            s.score++; s.round++
            return nextSong(s, "Верно! Это ${reveal(song)}. Счёт ${s.score}.\n\n")
        }
        if (isGiveUp(t)) { s.round++; return nextSong(s, "Это была ${reveal(song)}.\n\n") }
        if (okArtist && !s.artistGuessed) { s.artistGuessed = true; return Reply("Исполнитель верно! А как называется песня?") }
        s.tries++
        if (s.tries >= 3) { s.round++; return nextSong(s, "Не угадал. Это была ${reveal(song)}.\n\n") }
        return Reply(listOf("Нет, попробуй ещё.", "Не то. «Ещё раз» — послушать снова.", "Мимо. Можно попросить подсказку.").random(rnd))
    }

    // ---------------------------------------------------------------- викторина

    private fun question(s: State): String {
        val q = s.questions[s.round]
        return "Вопрос ${s.round + 1}. ${q.question}\n" + q.options.mapIndexed { i, o -> "${i + 1}) $o" }.joinToString("\n")
    }

    private val numberWords = mapOf("1" to 0, "один" to 0, "первый" to 0, "первое" to 0, "первая" to 0, "а" to 0,
        "2" to 1, "два" to 1, "второй" to 1, "второе" to 1, "вторая" to 1, "б" to 1,
        "3" to 2, "три" to 2, "третий" to 2, "третье" to 2, "третья" to 2, "в" to 2,
        "4" to 3, "четыре" to 3, "четвертый" to 3, "четвертое" to 3, "четвертая" to 3, "г" to 3)

    /** Какой вариант выбран: номером («второй», «3») или словами. null — не понял. */
    fun pick(t: String, options: List<String>): Int? {
        val words = t.split(' ').filter { it !in setOf("ответ", "вариант", "наверное", "думаю", "это", "номер", "под", "номером") }
        if (words.size <= 2) words.firstNotNullOfOrNull { numberWords[it] }?.let { if (it < options.size) return it }
        val byText = options.indices.filter { sounds(t, options[it]) }
        return byText.singleOrNull()
    }

    private fun quiz(s: State, t: String): Reply {
        val q = s.questions.getOrNull(s.round) ?: return Reply(finish(s), over = true)
        val chosen = if (isGiveUp(t)) -1 else pick(t, q.options) ?: return Reply("Скажи номер ответа: 1, 2, 3 или 4.")
        val right = q.options[q.answer]
        val head = if (chosen == q.answer) { s.score++; "Верно!" } else "Нет, правильно: ${q.answer + 1}) $right."
        s.round++
        if (s.round >= s.questions.size) return Reply("$head\n\n" + finish(s), over = true)
        return Reply("$head\n\n" + question(s))
    }

    // ---------------------------------------------------------------- загадки

    private fun riddle(s: State) = "Загадка ${s.round + 1}. ${s.riddles[s.round].text}"

    private fun riddleOk(t: String, r: Riddle): Boolean {
        val words = t.split(' ')
        return r.answers.any { a ->
            val an = TextMatch.normalize(a)
            // Короткие ответы («я», «3», «к») только целым словом: иначе «я» найдётся почти в любой фразе
            t == an || (an.length >= 3 && t.contains(an)) || words.any { w ->
                w == an || (w.length >= 3 && an.length >= 3 && (TextMatch.similarity(w, an) >= 0.8 || (an.length >= 4 && w.startsWith(an.dropLast(1)))))
            }
        }
    }

    private fun riddleAnswer(s: State, t: String): Reply {
        val r = s.riddles.getOrNull(s.round) ?: return Reply(finish(s), over = true)
        val main = r.answers.first()
        if (isHint(t)) return Reply("Подсказка: на «${main.first().uppercaseChar()}», букв ${main.length}.")
        val head = when {
            riddleOk(t, r) -> { s.score++; "Верно, это $main!" }
            isGiveUp(t) -> "Это $main."
            else -> {
                s.tries++
                if (s.tries < 3) return Reply(if (s.tries == 1) "Нет. Подумай ещё." else "Опять мимо. Попроси подсказку или скажи «сдаюсь».")
                "Не угадал: это $main."
            }
        }
        s.round++; s.tries = 0
        if (s.round >= s.riddles.size) return Reply("$head\n\n" + finish(s), over = true)
        return Reply("$head\n\n" + riddle(s))
    }

    // ---------------------------------------------------------------- города

    private fun key(city: String) = TextMatch.normalize(city).replace("-", " ")

    /** Последняя «играющая» буква: без ь, ъ, ы, й. */
    fun lastLetter(city: String): Char {
        val n = TextMatch.normalize(city).replace(" ", "")
        return n.reversed().firstOrNull { it !in "ьъый" && it.isLetter() } ?: n.last()
    }

    private val cityKeys by lazy { CITIES.associateBy { key(it) } }

    private fun cities(s: State, t: String, rnd: Random): Reply {
        if (isGiveUp(t)) return Reply("Тогда я победил! Назвали городов: ${s.used.size}.", over = true)
        if (isHint(t)) {
            val l = s.letter ?: return Reply("Называй любой город.")
            val c = CITIES.firstOrNull { key(it).first() == l && key(it) !in s.used } ?: return Reply("Даже я не знаю больше городов на «${l.uppercaseChar()}».")
            return Reply("Например, на «${c.take(2)}…».")
        }
        val accept = t in setOf("засчитай", "есть такой", "есть такой город", "такой есть", "засчитывай") && s.unknown != null
        val cityRaw = if (accept) s.unknown!! else t.removePrefix("город ").removePrefix("это ").trim()
        val k = key(cityRaw)
        if (k.isEmpty()) return Reply("Назови город на «${s.letter?.uppercaseChar()}».")
        val need = s.letter
        if (need != null && k.first() != need) return Reply("Нужен город на «${need.uppercaseChar()}». ${cityRaw.replaceFirstChar { it.uppercaseChar() }} начинается на «${k.first().uppercaseChar()}».")
        if (k in s.used) return Reply("${cityRaw.replaceFirstChar { it.uppercaseChar() }} уже был. Назови другой.")
        if (!accept && k !in cityKeys) { s.unknown = cityRaw; return Reply("Не знаю такого города. Назови другой или скажи «засчитай».") }
        s.unknown = null
        s.used += k
        val name = cityKeys[k] ?: cityRaw.replaceFirstChar { it.uppercaseChar() }
        val mine = lastLetter(name)
        val options = CITIES.filter { key(it).first() == mine && key(it) !in s.used }
        if (options.isEmpty()) return Reply("$name. Мне на «${mine.uppercaseChar()}»… не знаю больше! Ты победил. Назвали городов: ${s.used.size}.", over = true)
        val my = options.random(rnd)
        s.used += key(my); s.letter = lastLetter(my)
        return Reply("$name, принято. Мой: $my. Тебе на «${s.letter!!.uppercaseChar()}».")
    }

    // ---------------------------------------------------------------- базы

    val CITIES = listOf(
        "Москва", "Санкт-Петербург", "Новосибирск", "Екатеринбург", "Казань", "Нижний Новгород", "Челябинск", "Самара", "Омск", "Ростов-на-Дону",
        "Уфа", "Красноярск", "Воронеж", "Пермь", "Волгоград", "Краснодар", "Саратов", "Тюмень", "Тольятти", "Ижевск",
        "Барнаул", "Ульяновск", "Иркутск", "Хабаровск", "Ярославль", "Владивосток", "Махачкала", "Томск", "Оренбург", "Кемерово",
        "Новокузнецк", "Рязань", "Астрахань", "Набережные Челны", "Пенза", "Липецк", "Киров", "Чебоксары", "Тула", "Калининград",
        "Курск", "Улан-Удэ", "Ставрополь", "Сочи", "Тверь", "Магнитогорск", "Иваново", "Брянск", "Белгород", "Сургут",
        "Владимир", "Архангельск", "Чита", "Калуга", "Смоленск", "Волжский", "Курган", "Орёл", "Череповец", "Вологда",
        "Владикавказ", "Мурманск", "Саранск", "Якутск", "Тамбов", "Грозный", "Стерлитамак", "Кострома", "Петрозаводск", "Нижневартовск",
        "Йошкар-Ола", "Новороссийск", "Таганрог", "Сыктывкар", "Нальчик", "Шахты", "Дзержинск", "Орск", "Братск", "Ангарск",
        "Энгельс", "Благовещенск", "Псков", "Бийск", "Прокопьевск", "Норильск", "Абакан", "Армавир", "Балаково", "Великий Новгород",
        "Королёв", "Сызрань", "Южно-Сахалинск", "Петропавловск-Камчатский", "Златоуст", "Каменск-Уральский", "Миасс", "Евпатория", "Ейск", "Элиста",
        "Анапа", "Нефтеюганск", "Обнинск", "Октябрьский", "Ухта", "Уссурийск", "Электросталь", "Ессентуки", "Кисловодск", "Пятигорск",
        "Астана", "Алматы", "Шымкент", "Караганда", "Актобе", "Тараз", "Павлодар", "Усть-Каменогорск", "Семей", "Атырау",
        "Костанай", "Кызылорда", "Уральск", "Петропавловск", "Актау", "Темиртау", "Туркестан", "Кокшетау", "Талдыкорган", "Экибастуз",
        "Рудный", "Жезказган", "Балхаш", "Щучинск", "Булаево", "Аксу", "Байконур", "Степногорск", "Сатпаев", "Риддер",
        "Ташкент", "Самарканд", "Бухара", "Андижан", "Наманган", "Фергана", "Нукус", "Ургенч", "Бишкек", "Ош",
        "Душанбе", "Худжанд", "Ашхабад", "Баку", "Гянджа", "Ереван", "Гюмри", "Тбилиси", "Батуми", "Кутаиси",
        "Минск", "Гомель", "Могилёв", "Витебск", "Гродно", "Брест", "Бобруйск", "Киев", "Харьков", "Одесса",
        "Днепр", "Львов", "Запорожье", "Кишинёв", "Рига", "Вильнюс", "Каунас", "Таллин", "Тарту", "Улан-Батор",
        "Лондон", "Париж", "Берлин", "Рим", "Мадрид", "Барселона", "Лиссабон", "Амстердам", "Брюссель", "Вена",
        "Прага", "Варшава", "Будапешт", "Бухарест", "София", "Белград", "Афины", "Стамбул", "Анкара", "Анталья",
        "Осло", "Стокгольм", "Хельсинки", "Копенгаген", "Дублин", "Эдинбург", "Манчестер", "Ливерпуль", "Мюнхен", "Гамбург",
        "Франкфурт", "Кёльн", "Милан", "Неаполь", "Венеция", "Флоренция", "Турин", "Женева", "Цюрих", "Берн",
        "Нью-Йорк", "Вашингтон", "Чикаго", "Лос-Анджелес", "Сан-Франциско", "Бостон", "Майами", "Сиэтл", "Хьюстон", "Даллас",
        "Торонто", "Монреаль", "Ванкувер", "Оттава", "Мехико", "Гавана", "Рио-де-Жанейро", "Сан-Паулу", "Буэнос-Айрес", "Лима",
        "Богота", "Сантьяго", "Каракас", "Токио", "Осака", "Киото", "Пекин", "Шанхай", "Гонконг", "Сеул",
        "Пусан", "Бангкок", "Ханой", "Сингапур", "Джакарта", "Манила", "Дели", "Мумбаи", "Калькутта", "Карачи",
        "Тегеран", "Багдад", "Дубай", "Абу-Даби", "Доха", "Эр-Рияд", "Иерусалим", "Каир", "Александрия", "Касабланка",
        "Тунис", "Найроби", "Лагос", "Йоханнесбург", "Кейптаун", "Аддис-Абеба", "Сидней", "Мельбурн", "Окленд", "Веллингтон",
        "Ялта", "Евпатория", "Керчь", "Иркутск", "Игарка", "Ирбит", "Ишим", "Инта", "Иваново", "Истра",
        "Елец", "Ессентуки", "Ейск", "Енисейск", "Ереван", "Ельня", "Егорьевск", "Ершов", "Ессентуки", "Ефремов",
        "Энгельс", "Элиста", "Эдинбург", "Эр-Рияд", "Электросталь", "Экибастуз", "Эйлат", "Эссен", "Эрфурт", "Эспоо",
        "Юрга", "Юрмала", "Южноуральск", "Юхнов", "Ялуторовск", "Ярцево", "Якутск", "Ямбург", "Яранск", "Ясногорск",
        "Жуковский", "Железногорск", "Жигулёвск", "Жодино", "Житомир", "Женева", "Жанаозен", "Жаркент", "Зеленоград", "Златоуст",
        "Звенигород", "Зарайск", "Задонск", "Харбин", "Хьюстон", "Херсон", "Хива", "Ханты-Мансийск", "Химки", "Хасавюрт",
        "Цюрих", "Чикаго", "Чита", "Череповец", "Шанхай", "Шымкент", "Шахты", "Шуя", "Щёлково", "Щучинск",
        "Луганск", "Лима", "Липецк", "Люберцы", "Лиски", "Лесосибирск", "Лабинск", "Лобня", "Лысьва", "Ливны",
        "Оттава", "Омск", "Орёл", "Орск", "Одесса", "Осло", "Озёрск", "Обнинск", "Одинцово", "Октябрьский",
        "Апатиты", "Ачинск", "Арзамас", "Артём", "Альметьевск", "Азов", "Анжеро-Судженск", "Ангарск", "Алексин", "Асбест"
    ).distinct()

    val RIDDLES = listOf(
        Riddle("Зимой и летом одним цветом.", listOf("ёлка", "ель", "елка", "ёлочка")),
        Riddle("Сидит дед, во сто шуб одет. Кто его раздевает, тот слёзы проливает.", listOf("лук", "луковица")),
        Riddle("Висит груша, нельзя скушать.", listOf("лампочка", "лампа")),
        Riddle("Без окон, без дверей, полна горница людей.", listOf("огурец", "огурцы")),
        Riddle("Не лает, не кусает, а в дом не пускает.", listOf("замок", "замочек")),
        Riddle("Течёт, течёт, не вытечет; бежит, бежит, не выбежит.", listOf("река", "речка")),
        Riddle("Что можно увидеть с закрытыми глазами?", listOf("сон", "сны")),
        Riddle("Чем больше из неё берёшь, тем больше она становится.", listOf("яма", "ямка")),
        Riddle("Летом серый, зимой белый.", listOf("заяц", "зайчик", "зайка")),
        Riddle("Два кольца, два конца, а посередине гвоздик.", listOf("ножницы")),
        Riddle("Кто говорит на всех языках?", listOf("эхо")),
        Riddle("Сто одёжек и все без застёжек.", listOf("капуста", "кочан")),
        Riddle("Без рук, без ног, а ворота открывает.", listOf("ветер")),
        Riddle("Не огонь, а жжётся.", listOf("крапива")),
        Riddle("Маленький, удаленький, сквозь землю прошёл, красну шапочку нашёл.", listOf("гриб", "грибок")),
        Riddle("Что всегда идёт, но никогда не приходит?", listOf("время", "завтра")),
        Riddle("Ночью ходит, днём спит, глазищами блестит, мышь поймать норовит.", listOf("кошка", "кот")),
        Riddle("Без языка, а говорит; без ног, а ходит.", listOf("часы")),
        Riddle("Что у коровы впереди, а у быка позади?", listOf("буква к", "к", "буква ка")),
        Riddle("Какой рукой лучше размешивать чай?", listOf("ложкой", "ложка")),
        Riddle("Чего в комнате не видно, а без него не прожить?", listOf("воздух", "воздуха")),
        Riddle("Что можно сломать, даже не прикоснувшись?", listOf("обещание", "слово", "тишину", "тишина")),
        Riddle("Растёт вниз головой, не летом, а зимой. Солнце её припечёт, заплачет она и умрёт.", listOf("сосулька")),
        Riddle("Кругла, а не месяц; желта, а не масло; с хвостом, а не мышь.", listOf("репа", "репка")),
        Riddle("Без крыльев летят, без ног бегут, без паруса плывут.", listOf("облака", "облако", "тучи")),
        Riddle("Чем больше сохнет, тем мокрее становится.", listOf("полотенце")),
        Riddle("У отца есть сын, но этот сын не мой брат. Кто он?", listOf("я", "это я", "сам")),
        Riddle("Что принадлежит тебе, но другие пользуются этим чаще?", listOf("имя")),
        Riddle("Шёл муж с женой, брат с сестрой да шурин с зятем. Сколько всего человек?", listOf("три", "трое", "3")),
        Riddle("Синенькая шубенка покрывает весь мир.", listOf("небо"))
    )

    val QUIZ = listOf(
        Q("Какая планета ближе всего к Солнцу?", listOf("Венера", "Меркурий", "Марс", "Земля"), 1),
        Q("Самая длинная река в мире (по большинству справочников)?", listOf("Амазонка", "Нил", "Янцзы", "Волга"), 1),
        Q("Сколько континентов на Земле?", listOf("5", "6", "7", "8"), 2),
        Q("Столица Австралии?", listOf("Сидней", "Мельбурн", "Канберра", "Перт"), 2),
        Q("Кто написал «Войну и мир»?", listOf("Достоевский", "Толстой", "Чехов", "Тургенев"), 1),
        Q("Какой газ растения поглощают для фотосинтеза?", listOf("Кислород", "Азот", "Углекислый газ", "Водород"), 2),
        Q("Сколько костей у взрослого человека?", listOf("206", "186", "256", "306"), 0),
        Q("Самое большое озеро в мире по площади?", listOf("Байкал", "Каспийское море", "Верхнее", "Виктория"), 1),
        Q("Кто первым полетел в космос?", listOf("Нил Армстронг", "Юрий Гагарин", "Герман Титов", "Алексей Леонов"), 1),
        Q("В каком году человек впервые высадился на Луну?", listOf("1961", "1965", "1969", "1975"), 2),
        Q("Химический символ золота?", listOf("Ag", "Au", "Gd", "Go"), 1),
        Q("Самый большой океан?", listOf("Атлантический", "Индийский", "Тихий", "Северный Ледовитый"), 2),
        Q("Сколько минут в сутках?", listOf("1440", "1240", "3600", "2400"), 0),
        Q("Кто нарисовал «Мону Лизу»?", listOf("Микеланджело", "Рафаэль", "Леонардо да Винчи", "Ван Гог"), 2),
        Q("Какое животное самое большое на Земле?", listOf("Африканский слон", "Синий кит", "Кашалот", "Жираф"), 1),
        Q("Сколько игроков одной команды на поле в футболе?", listOf("9", "10", "11", "12"), 2),
        Q("Какая страна самая большая по площади?", listOf("Китай", "Канада", "США", "Россия"), 3),
        Q("Столица Казахстана?", listOf("Алматы", "Астана", "Шымкент", "Караганда"), 1),
        Q("Какой металл жидкий при комнатной температуре?", listOf("Ртуть", "Свинец", "Олово", "Алюминий"), 0),
        Q("Сколько сторон у шестиугольника?", listOf("5", "6", "7", "8"), 1),
        Q("Кто автор «Евгения Онегина»?", listOf("Лермонтов", "Пушкин", "Гоголь", "Некрасов"), 1),
        Q("Самая высокая гора мира?", listOf("К2", "Эльбрус", "Эверест", "Килиманджаро"), 2),
        Q("Сколько планет в Солнечной системе?", listOf("7", "8", "9", "10"), 1),
        Q("Какая самая маленькая страна в мире?", listOf("Монако", "Ватикан", "Сан-Марино", "Лихтенштейн"), 1),
        Q("Из чего в основном состоит Солнце?", listOf("Гелий", "Водород", "Кислород", "Углерод"), 1),
        Q("Какой орган качает кровь?", listOf("Печень", "Лёгкие", "Сердце", "Почки"), 2),
        Q("Сколько будет 7 × 8?", listOf("54", "56", "58", "64"), 1),
        Q("Какая птица не умеет летать?", listOf("Пингвин", "Ласточка", "Аист", "Сокол"), 0),
        Q("Кто изобрёл телефон (получил первый патент)?", listOf("Эдисон", "Белл", "Тесла", "Попов"), 1),
        Q("Сколько цветов в радуге?", listOf("5", "6", "7", "8"), 2),
        Q("Какая планета самая большая в Солнечной системе?", listOf("Сатурн", "Юпитер", "Нептун", "Уран"), 1),
        Q("На каком материке находится Египет?", listOf("Азия", "Африка", "Европа", "Австралия"), 1),
        Q("Какой язык самый распространённый как родной?", listOf("Английский", "Испанский", "Китайский", "Хинди"), 2),
        Q("Сколько часов длится полный оборот Земли вокруг оси (примерно)?", listOf("12", "24", "36", "48"), 1),
        Q("Какой витамин вырабатывается в коже на солнце?", listOf("A", "C", "D", "B12"), 2),
        Q("Кто написал «Преступление и наказание»?", listOf("Толстой", "Достоевский", "Булгаков", "Горький"), 1),
        Q("Самая быстрая наземная кошка?", listOf("Лев", "Леопард", "Гепард", "Тигр"), 2),
        Q("Сколько градусов в прямом угле?", listOf("45", "90", "180", "360"), 1),
        Q("Как называется столица Японии?", listOf("Осака", "Киото", "Токио", "Иокогама"), 2),
        Q("Какой океан омывает Казахстан?", listOf("Тихий", "Индийский", "Никакой", "Северный Ледовитый"), 2)
    )

    /** Разбор вопросов викторины от модели: JSON-массив [{"q": "...", "o": ["...", ...], "a": 0}]. */
    fun parseQuiz(text: String): List<Q> = try {
        val start = text.indexOf('['); val end = text.lastIndexOf(']')
        val arr = org.json.JSONArray(text.substring(start, end + 1))
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val opts = o.optJSONArray("o") ?: return@mapNotNull null
            val list = (0 until opts.length()).map { opts.optString(it) }.filter { it.isNotBlank() }
            val a = o.optInt("a", -1)
            val q = o.optString("q")
            if (q.isBlank() || list.size !in 2..4 || a !in list.indices) null else Q(q, list, a)
        }
    } catch (_: Exception) { emptyList() }
}

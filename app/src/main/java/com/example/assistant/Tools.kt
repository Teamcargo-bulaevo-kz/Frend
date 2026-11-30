package com.example.assistant

import org.json.JSONArray
import org.json.JSONObject

/** Описание функций, которые модель может вызывать. Исполняет их AssistantRepository. */
object Tools {

    private fun prop(type: String, description: String, values: List<String>? = null): JSONObject =
        JSONObject().apply {
            put("type", type)
            put("description", description)
            if (values != null) put("enum", JSONArray(values))
        }

    private fun text(description: String) = prop("string", description)
    private fun flag(description: String) = prop("boolean", description)
    private fun number(description: String) = prop("integer", description)
    private fun choice(description: String, values: List<String>) = prop("string", description, values)

    private fun list(description: String): JSONObject = JSONObject().apply {
        put("type", "array")
        put("description", description)
        put("items", JSONObject().put("type", "string"))
    }

    private fun tool(
        name: String,
        description: String,
        properties: List<Pair<String, JSONObject>> = emptyList(),
        required: List<String> = emptyList()
    ): JSONObject = JSONObject().apply {
        put("type", "function")
        put("function", JSONObject().apply {
            put("name", name)
            put("description", description)
            put("parameters", JSONObject().apply {
                put("type", "object")
                put("properties", JSONObject().apply { properties.forEach { (k, v) -> put(k, v) } })
                put("required", JSONArray(required))
            })
        })
    }

    val all: JSONArray by lazy {
        JSONArray().apply {
            // --- будильник и музыка
            put(tool(
                "set_alarm", "Ставит будильник на телефоне на указанное время. Будильник создаётся сразу, без подтверждения.",
                listOf(
                    "hour" to number("Час в 24-часовом формате, от 0 до 23"),
                    "minute" to number("Минуты, от 0 до 59"),
                    "label" to text("Необязательная подпись будильника, например 'тренировка'")
                ),
                listOf("hour", "minute")
            ))
            put(tool(
                "play_music",
                "Ищет музыку на телефоне по названию трека, исполнителю или альбому и включает её во встроенном плеере. " +
                    "Найденные треки встают в очередь.",
                listOf(
                    "query" to text("Название трека, исполнитель или альбом. Если пользователь просит просто включить музыку без уточнений, оставь пустым"),
                    "shuffle" to flag("true — играть вперемешку"),
                    "mood" to choice("Настроение музыки, если просят подобрать по настроению", MusicTags.moods.keys.toList()),
                    "genre" to choice("Жанр, если просят музыку определённого жанра", MusicTags.genres.keys.toList()),
                    "liked" to flag("true — только любимые песни (с лайком)")
                )
            ))
            put(tool(
                "music_wave",
                "Умная музыка под вкус пользователя (без интернета): my_wave — бесконечная «Моя волна» по лайкам и прослушиваниям; " +
                    "mood — бесконечная волна с настроением; similar — похожие на песню (или на ту, что играет); " +
                    "preset — готовая подборка под занятие; now — под текущее время суток; taste — рассказать о вкусе пользователя; " +
                    "dislike_skip — песня не нравится, пропустить и реже ставить похожие; discover — новые для пользователя песни под его вкус.",
                listOf(
                    "kind" to choice("Что сделать", listOf("my_wave", "mood", "similar", "preset", "now", "taste", "dislike_skip", "discover")),
                    "mood" to choice("Для mood: настроение", MusicTags.moods.keys.toList()),
                    "preset" to choice("Для preset: занятие", MusicRecommender.presets.map { it.key }),
                    "query" to text("Для similar: название песни-образца; пусто — та, что играет")
                ),
                listOf("kind")
            ))
            put(tool(
                "music_rate",
                "Лайк, дизлайк и ручная правка характеристик песни. like — понравилась, dislike — не нравится (в подборки не попадёт), " +
                    "clear — снять оценку, info — что известно о песне, tag — изменить настроение, жанр, энергичность или темп. " +
                    "Если песня не названа, речь о той, что играет сейчас.",
                listOf(
                    "action" to choice("Что сделать", listOf("like", "dislike", "clear", "info", "tag")),
                    "query" to text("Название песни или исполнитель. Пусто — текущая песня"),
                    "moods" to list("Для tag: настроения из " + MusicTags.moods.keys.joinToString(", ")),
                    "genre" to choice("Для tag: жанр", MusicTags.genres.keys.toList()),
                    "energy" to number("Для tag: энергичность от 1 до 5"),
                    "tempo" to choice("Для tag: темп", MusicTags.tempos.keys.toList())
                ),
                listOf("action")
            ))
            put(tool(
                "music_tags",
                "Разметка музыки на телефоне: жанр, настроение, энергичность каждой песни. " +
                    "analyze — разметить новые песни (в фоне; если новых нет, сам повторит неопознанные), retry — повторить неопознанные, reanalyze — разметить всё заново (ручные правки и оценки сохраняются), status — сколько размечено и ход разметки, " +
                    "export — обновить таблицу Музыка.xlsx со всеми песнями, жанрами и настроениями в папке Assistant, " +
                    "import — подхватить готовую таблицу с разметкой от другого ИИ (xlsx, csv, txt, md из Входящих, Загрузок или Документов; заголовки по-русски или по-английски), " +
                    "ai_pack — подготовить списки песен с инструкцией для другого ИИ (ChatGPT, Gemini), чтобы он разметил их вместо встроенного.",
                listOf(
                    "action" to choice("Что сделать", listOf("analyze", "retry", "reanalyze", "status", "export", "import", "ai_pack")),
                    "file" to text("Для import: имя xlsx-файла. Если не указано, берётся подходящий сам")
                ),
                listOf("action")
            ))
            put(tool(
                "music_control",
                "Управляет воспроизведением музыки: пауза, продолжить, следующий, предыдущий, стоп, now_playing — что играет, " +
                    "shuffle — перемешать, repeat_one — повторять песню, repeat — переключить повтор, seek — перемотка на amount секунд (минус — назад), " +
                    "restart — с начала, sleep — таймер сна на amount минут (0 — выключить).",
                listOf(
                    "action" to choice("Что сделать", listOf("pause", "play", "next", "previous", "stop", "now_playing", "shuffle", "repeat", "repeat_one", "seek", "restart", "sleep")),
                    "amount" to number("Для seek: секунды (минус — назад); для sleep: минуты")
                ),
                listOf("action")
            ))
            put(tool(
                "set_volume",
                "Меняет громкость. set — выставить уровень в процентах, up/down — сделать громче/тише, mute — выключить звук, max — на максимум.",
                listOf(
                    "action" to choice("Что сделать", listOf("set", "up", "down", "mute", "max")),
                    "percent" to number("Для set: уровень от 0 до 100. Для up/down: на сколько процентов изменить (по умолчанию 10)"),
                    "stream" to choice("Какая громкость, по умолчанию music", listOf("music", "ring", "alarm", "notification"))
                ),
                listOf("action")
            ))
            put(tool(
                "playlist",
                "Плейлисты и папки («для бега», «для прогулки» — это то же самое). create — создать (можно пустую), " +
                    "add — добавить песни (если папки нет, она создастся), remove — убрать песни из папки, move — переложить песни " +
                    "из одной папки в другую, rename — переименовать, play — включить, show — показать песни, list — все папки, delete — удалить. " +
                    "Просьбу «убери из бега и добавь в прогулку» делай двумя вызовами (remove и add) или одним move.",
                listOf(
                    "action" to choice("Что сделать", listOf("create", "add", "remove", "move", "rename", "play", "show", "list", "delete")),
                    "name" to text("Название папки или плейлиста (для move — откуда)"),
                    "target" to text("Для move: в какую папку переложить. Для rename: новое название"),
                    "queries" to list("Названия песен или исполнители, которые нужно найти на телефоне"),
                    "current" to flag("true — взять песню, которая играет сейчас («эту песню», «текущую»)"),
                    "shuffle" to flag("Для play: true — играть вперемешку")
                ),
                listOf("action")
            ))

            put(tool(
                "music_library",
                "Показывает, какая музыка есть на телефоне: общая сводка или поиск по исполнителю или названию. " +
                    "Используй, когда спрашивают, есть ли песня или исполнитель, или что есть из музыки.",
                listOf("query" to text("Исполнитель или название. Пусто — общая сводка"))
            ))

            // --- заметки
            put(tool(
                "create_note", "Сохраняет новую текстовую заметку.",
                listOf("text" to text("Текст заметки, который нужно сохранить")), listOf("text")
            ))
            put(tool("list_notes", "Показывает все сохранённые заметки."))
            put(tool(
                "search_notes", "Ищет заметки по тексту.",
                listOf("query" to text("Текст или ключевое слово для поиска среди заметок")), listOf("query")
            ))
            put(tool(
                "delete_note", "Удаляет заметку (или несколько), которая подходит под поисковый запрос.",
                listOf("query" to text("Текст или ключевое слово, по которому нужно найти и удалить заметку")), listOf("query")
            ))

            // --- телефон
            put(tool(
                "flashlight", "Включает или выключает фонарик.",
                listOf("on" to flag("true — включить, false — выключить")), listOf("on")
            ))
            put(tool(
                "open_camera",
                "Открывает камеру в режиме фото или видео. Снимок или запись пользователь запускает сам кнопкой на экране.",
                listOf("mode" to choice("photo — фото, video — видео", listOf("photo", "video")))
            ))
            put(tool(
                "take_screenshot",
                "Делает скриншот экрана телефона (ассистент сначала сворачивается на рабочий стол)."
            ))
            put(tool(
                "open_app",
                "Открывает приложение по названию: телефон, камера, браузер, настройки, файлы, галерея, контакты, WhatsApp, YouTube, Telegram и любое другое установленное.",
                listOf("name" to text("Название приложения, лучше как оно написано на значке (WhatsApp, YouTube, Telegram)")),
                listOf("name")
            ))
            put(tool(
                "open_browser",
                "Открывает сайт по адресу или ищет в интернете. Без параметров просто открывает браузер.",
                listOf(
                    "url" to text("Адрес сайта, например example.com"),
                    "search_query" to text("Что искать в интернете, если адреса нет")
                )
            ))
            put(tool(
                "open_settings",
                "Открывает нужный раздел настроек телефона. Переключать настройки сама функция не умеет, только открывает экран.",
                listOf(
                    "section" to choice(
                        "Раздел настроек, main — главный экран настроек",
                        listOf("main", "wifi", "bluetooth", "display", "sound", "battery", "apps", "location",
                            "airplane", "storage", "date", "accessibility", "nfc")
                    )
                )
            ))
            put(tool(
                "open_dialer",
                "Открывает набор номера телефона. Звонок пользователь начинает сам кнопкой вызова.",
                listOf("number" to text("Номер телефона, если нужно набрать конкретный"))
            ))
            put(tool(
                "open_whatsapp",
                "Открывает WhatsApp. С номером открывает чат с этим человеком, с текстом подставляет сообщение. Отправляет сообщение сам пользователь.",
                listOf(
                    "phone" to text("Номер телефона в любом формате, например +7 777 123 45 67"),
                    "message" to text("Текст сообщения, который нужно подставить")
                )
            ))

            // --- фото, видео, файлы
            put(tool(
                "find_media",
                "Ищет фото или видео в галерее телефона. Без запроса показывает самые свежие. Может сразу открыть первый найденный файл.",
                listOf(
                    "kind" to choice("photo — фото, video — видео", listOf("photo", "video")),
                    "query" to text("Часть названия файла, если нужно найти конкретный"),
                    "limit" to number("Сколько файлов показать, по умолчанию 5"),
                    "open" to flag("true — открыть первый найденный файл (например, 'покажи последнее фото')")
                ),
                listOf("kind")
            ))
            put(tool(
                "find_files",
                "Ищет файлы и папки в памяти телефона по названию. Без запроса показывает содержимое папки. Может сразу открыть первый найденный файл.",
                listOf(
                    "query" to text("Часть названия файла"),
                    "folder" to text("Папка: Download, Documents, DCIM, Pictures, Movies, Music или своё название. По умолчанию вся память"),
                    "limit" to number("Сколько результатов показать, по умолчанию 10"),
                    "open" to flag("true — открыть первый найденный файл")
                )
            ))
            put(tool(
                "shared_folder",
                "Общая папка Assistant: пользователь кладёт файлы и базы во Входящие, ассистент сохраняет результаты в Исходящие. " +
                    "list — что в папке; read — прочитать файл (txt, csv, json, xlsx, docx; с query только строки со словом; для базы sqlite покажет таблицы); " +
                    "sql — запрос SELECT к базе sqlite (только чтение); write — сохранить текст в Исходящие; " +
                    "merge — объединить таблицы csv/xlsx из names в один csv (dedupe — без повторов); " +
                    "convert — xlsx в csv или docx в txt; " +
                    "ocr — распознать текст или таблицу на картинке (task — что сделать, save_as — имя файла для результата, csv для таблицы).",
                listOf(
                    "action" to choice("Действие", listOf("list", "read", "sql", "write", "merge", "convert", "ocr")),
                    "name" to text("Имя файла (для read, sql, write, convert, ocr; для ocr без имени берётся последняя картинка)"),
                    "names" to list("merge: имена объединяемых файлов"),
                    "output" to text("merge, convert: имя результата"),
                    "dedupe" to flag("merge: true — убрать одинаковые строки"),
                    "query" to text("read: слово или фраза для поиска по строкам файла"),
                    "sql" to text("sql: один запрос SELECT"),
                    "content" to text("write: текст файла"),
                    "append" to flag("write: true — дописать в конец, а не заменить"),
                    "folder" to text("list: Входящие, Исходящие или вложенная папка"),
                    "task" to text("ocr: что сделать с картинкой, например «перепиши весь текст» или «выпиши таблицу в формате csv»"),
                    "save_as" to text("ocr: сохранить результат в Исходящие под этим именем")
                ),
                listOf("action")
            ))

            // --- контакты
            put(tool(
                "call_contact",
                "Звонит контакту из телефонной книги по имени (имя можно в любом падеже: «маме», «Ивану»).",
                listOf("name" to text("Имя контакта")),
                listOf("name")
            ))
            put(tool(
                "message_contact",
                "Готовит сообщение контакту по имени в WhatsApp (по умолчанию) или SMS. Отправляет сам пользователь.",
                listOf(
                    "name" to text("Имя контакта"),
                    "text" to text("Текст сообщения"),
                    "app" to choice("whatsapp или sms", listOf("whatsapp", "sms"))
                ),
                listOf("name")
            ))
            put(tool(
                "find_contact",
                "Показывает номера телефонов контакта по имени.",
                listOf("name" to text("Имя контакта")),
                listOf("name")
            ))

            // --- интернет и автообновление
            put(tool(
                "web_search",
                "Свежая информация из интернета: новости, погода (без ИИ, из прогноза), курсы валют, цены, матчи, всё, что могло измениться. Не вызывай для вечных фактов.",
                listOf("query" to text("Что найти, с уточнениями: город (без города — домашний город пользователя), дата, валюта. Для погоды: «погода в <город> сегодня/завтра/на неделю»")),
                listOf("query")
            ))
            put(tool(
                "set_profile",
                "Запоминает имя пользователя или его домашний город (для погоды и местных данных). Вызывай, когда пользователь сам называет своё имя или город.",
                listOf(
                    "field" to choice("Что запомнить", listOf("name", "city")),
                    "value" to text("Имя или название города, как сказал пользователь")
                ),
                listOf("field", "value")
            ))
            // --- состояние телефона (только чтение)
            put(tool(
                "device_info",
                "Состояние телефона: заряд батареи, сеть, оперативная память, место на телефоне, приложения по времени использования и по занятому месту, процессы. Цифры о телефоне бери только отсюда, не называй из памяти.",
                listOf(
                    "section" to choice(
                        "Что показать: battery — заряд; battery_apps — какие приложения тратят заряд; battery_health — износ батареи и циклы; network — сеть; memory — оперативная память; storage — место на телефоне; memory_all — оба вида памяти; files — какие файлы занимают место (по типам и папкам); big_files — самые большие файлы; duplicates — одинаковые файлы; apps_storage — какие приложения занимают место; apps_usage — какие приложения чаще используются; processes — процессы и память по приложениям; device — модель, Android, время работы; all — сводка; full — полный отчёт",
                        listOf("battery", "battery_apps", "battery_health", "network", "memory", "storage", "memory_all", "files", "big_files", "duplicates", "apps_storage", "apps_usage", "processes", "device", "all", "full")
                    )
                ),
                listOf("section")
            ))
            put(tool(
                "kb",
                "Личная база знаний пользователя (работает без интернета): add — сохранить факт/справку, search — найти, build — собрать справочник по теме (text — тема), list — показать, delete — удалить.",
                listOf("action" to choice("Что сделать", listOf("add", "search", "build", "list", "delete")), "text" to text("Факт, запрос или тема")),
                listOf("action")
            ))
            put(tool(
                "skills",
                "Навыки — сценарии из нескольких команд на одну фразу: create — создать по описанию (text), list — показать, on/off — включить/выключить навык (text — название).",
                listOf("action" to choice("Что сделать", listOf("create", "list", "on", "off")), "text" to text("Описание или название навыка")),
                listOf("action")
            ))
            put(tool(
                "update_plan",
                "План сложной просьбы из нескольких шагов: в начале — все шаги, потом обновляй done (сколько сделано). Для простых просьб не вызывай.",
                listOf(
                    "steps" to list("Шаги по порядку, коротко"),
                    "done" to number("Сколько шагов уже выполнено")
                ),
                listOf("steps")
            ))
            put(tool(
                "screen_guide",
                "Показывает пользователю на экране по шагам, как сделать что-то в телефоне (обводит нужную кнопку, говорит, что нажать). " +
                    "auto=true — «сделай сам»: нажимает за пользователя (опасное — удалить, оплатить, отправить — не нажимает).",
                listOf("goal" to text("Что нужно сделать, например «включить NFC»"), "auto" to flag("true — сделать самому")),
                listOf("goal")
            ))
            put(tool(
                "screen_control",
                "Управляет телефоном вместо пальцев: back — назад, home — домой, recents — недавние, notifications — уведомления, quick_settings — шторка, lock — заблокировать экран, power — меню питания, screenshot — скриншот, split — разделить экран, click — нажать кнопку/пункт по названию text, scroll — пролистать (direction up/down/left/right), type — ввести text в поле ввода.",
                listOf(
                    "action" to choice("Что сделать", listOf("back", "home", "recents", "notifications", "quick_settings", "lock", "power", "screenshot", "split", "click", "scroll", "type")),
                    "text" to text("Для click — надпись на кнопке; для type — что ввести"),
                    "direction" to choice("Для scroll", listOf("up", "down", "left", "right"))
                ),
                listOf("action")
            ))
            put(tool(
                "screen_translate",
                "Переводит всё, что на экране, прямо поверх (надписи на своих местах), а текст на картинках — карточкой. По просьбе «переведи экран», «что тут написано по-русски».",
                listOf("language" to text("На какой язык, по умолчанию русский")),
                emptyList()
            ))
            put(tool(
                "live_screen",
                "Живой экран: on — ассистент смотрит на экран, когда спрашивают о видимом (снимок экрана идёт модели), у края экрана кнопки «спросить» и «перевести»; off — выключить.",
                listOf("on" to flag("true — включить, false — выключить")),
                listOf("on")
            ))
            put(tool(
                "files",
                "Порядок в файлах (ничего не удаляет): organize — разложить папку по подпапкам (по типу, месяцу или расширению), undo — вернуть как было; storage — что занимает место; big — самые большие файлы; duplicates — одинаковые файлы.",
                listOf(
                    "action" to choice("Что сделать", listOf("organize", "undo", "storage", "big", "duplicates")),
                    "folder" to text("Папка: загрузки (по умолчанию), документы, скриншоты, входящие или путь от корня памяти"),
                    "by" to choice("Как раскладывать", listOf("type", "date", "extension"))
                ),
                listOf("action")
            ))
            put(tool(
                "notifications",
                "Читает последние уведомления («что пришло», «что написали в Телеграме»). app — фильтр по приложению.",
                listOf("app" to text("Название приложения, если просят только от него")),
                emptyList()
            ))
            put(tool(
                "close_app",
                "Закрывает (останавливает) приложение по названию. Ничего не удаляет. Нужен Shizuku.",
                listOf("name" to text("Название приложения")),
                listOf("name")
            ))
            put(tool(
                "grant_permissions",
                "Выдаёт ассистенту все нужные разрешения через Shizuku одной командой (файлы, микрофон, контакты, уведомления, специальные возможности, батарея).",
                emptyList(),
                emptyList()
            ))
            put(tool(
                "read_screen",
                "Отвечает на вопрос о том, что сейчас на экране (смотрит снимок экрана): «что на экране», «о чём эта статья», «что за ошибка», «помоги ответить».",
                emptyList(),
                emptyList()
            ))
            put(tool(
                "schedule_digest",
                "Регулярная сводка: каждый день в указанное время ассистент сам ищет свежую информацию по теме и присылает уведомлением.",
                listOf("topic" to text("Тема, например «курс доллара и погода в Астане»"), "time" to text("Время HH:mm")),
                listOf("topic", "time")
            ))
            put(tool("list_digests", "Показывает регулярные сводки."))
            put(tool(
                "cancel_digest",
                "Отменяет регулярную сводку по части темы; «все» отменяет все.",
                listOf("query" to text("Часть темы или «все»"))
            ))

            // --- переключатели шторки и яркость
            put(tool(
                "quick_setting",
                "Включает или выключает переключатель из шторки: Wi-Fi, Bluetooth, мобильный интернет, режим полёта, не беспокоить, " +
                    "геолокация, точка доступа, NFC, автоповорот, экономия заряда, тёмная тема, без звука и любой другой по названию плитки.",
                listOf(
                    "setting" to text("Название переключателя, например «Wi-Fi» или «режим полёта»"),
                    "state" to choice("on — включить, off — выключить, toggle — переключить", listOf("on", "off", "toggle"))
                ),
                listOf("setting", "state")
            ))
            put(tool(
                "set_brightness",
                "Меняет яркость экрана: percent — точное значение, change — ярче, темнее, максимум, минимум или автояркость.",
                listOf(
                    "percent" to number("Яркость в процентах от 1 до 100"),
                    "change" to choice("up — ярче, down — темнее, max, min, auto — автояркость", listOf("up", "down", "max", "min", "auto"))
                )
            ))

            // --- таймер, напоминания, календарь
            put(tool(
                "set_timer",
                "Запускает таймер обратного отсчёта.",
                listOf("seconds" to number("Длительность в секундах"), "label" to text("Название таймера")),
                listOf("seconds")
            ))
            put(tool(
                "set_reminder",
                "Ставит напоминание-уведомление ЧЕЛОВЕКУ («напомни …»). Если просят, чтобы ассистент САМ что-то сделал позже (написать, позвонить, включить, открыть) — это schedule_command, не напоминание. Укажи либо in_minutes, либо time (и date, если не сегодня).",
                listOf(
                    "text" to text("О чём напомнить"),
                    "in_minutes" to number("Через сколько минут"),
                    "date" to text("Дата yyyy-MM-dd, если не сегодня"),
                    "time" to text("Время HH:mm")
                ),
                listOf("text")
            ))
            put(tool("list_reminders", "Показывает запланированные напоминания."))
            put(tool(
                "apps",
                "Приложения телефона: list — какие есть и что о них знаю; info — что умеет приложение app; learn — изучить приложение app (сам пройдёт по экранам и сделает сценарии); " +
                    "learn_all — изучить самые нужные; github_sync — изучить мои приложения с GitHub. Банковские и платёжные не трогаю.",
                listOf("action" to choice("Что сделать", listOf("list", "info", "learn", "learn_all", "github_sync")), "app" to text("Название приложения")),
                listOf("action")
            ))
            put(tool(
                "app_command",
                "Выполняет команду в моём приложении через Frend Connect (список команд — в подсказке «Команды твоих приложений»).",
                listOf("app" to text("Название или пакет приложения"), "command" to text("Команда"), "args" to text("Аргументы JSON-объектом, например {\"text\":\"купить хлеб\"}")),
                listOf("app", "command")
            ))
            put(tool(
                "screen_agent",
                "Сам управляет телефоном на экране: открывает приложения, нажимает кнопки, вводит текст, листает, читает и отправляет. " +
                    "Для задач в приложениях: «листай ленту в тиктоке», «прочитай последнее сообщение в WhatsApp и ответь „хорошо“», «найди в ютубе …». goal — задача полностью своими словами.",
                listOf("goal" to text("Задача целиком, например «открой WhatsApp, чат Максим, напиши хорошо и отправь»")),
                listOf("goal")
            ))
            put(tool(
                "schedule_command",
                "Выполнит любую команду ассистента позже: «через 5 минут напиши Максиму в WhatsApp доброе утро», «в 23:00 выключи Wi-Fi», «каждый день в 7:30 включи музыку». " +
                    "Сообщение в мессенджер отправится само. Для простого напоминания используй set_reminder, для будильника — set_alarm.",
                listOf(
                    "command" to text("Команда своими словами, как её сказал бы пользователь, без времени: «напиши Максиму в WhatsApp доброе утро»"),
                    "in_minutes" to number("Через сколько минут"),
                    "time" to text("Время HH:mm"),
                    "date" to text("Дата yyyy-MM-dd, если не сегодня"),
                    "daily" to flag("Повторять каждый день")
                ),
                listOf("command")
            ))
            put(tool(
                "scheduled_commands",
                "Запланированные действия: list — показать, cancel — отменить (query — номер, часть текста или «все»).",
                listOf("action" to choice("Что сделать", listOf("list", "cancel")), "query" to text("Номер, часть текста или «все»")),
                listOf("action")
            ))
            put(tool(
                "cancel_reminder",
                "Отменяет напоминание, в тексте которого есть query; «все» отменяет все.",
                listOf("query" to text("Часть текста напоминания или «все»"))
            ))
            put(tool(
                "calendar_add",
                "Добавляет событие в календарь телефона. Без time событие на весь день.",
                listOf(
                    "title" to text("Название события"),
                    "date" to text("Дата yyyy-MM-dd (вычисли по текущей дате)"),
                    "time" to text("Время начала HH:mm"),
                    "duration_minutes" to number("Длительность в минутах, по умолчанию 60"),
                    "description" to text("Описание")
                ),
                listOf("title", "date")
            ))
            put(tool(
                "calendar_list",
                "Показывает события календаря за день или несколько дней.",
                listOf(
                    "date" to text("Дата yyyy-MM-dd, по умолчанию сегодня"),
                    "days" to number("Сколько дней показать, по умолчанию 1")
                )
            ))
        }
    }

    // ---------------------------------------------------------------- наборы функций для экономии токенов

    private val groups: Map<String, List<String>> = mapOf(
        "alarm" to listOf("set_alarm"),
        "music" to listOf("play_music", "music_wave", "music_control", "set_volume", "playlist", "music_library", "music_tags", "music_rate"),
        "notes" to listOf("create_note", "list_notes", "search_notes", "delete_note"),
        "phone" to listOf(
            "flashlight", "open_camera", "take_screenshot", "open_app", "open_browser",
            "open_settings", "open_dialer", "open_whatsapp"
        ),
        "files" to listOf("find_media", "find_files"),
        "shared" to listOf("shared_folder"),
        "contacts" to listOf("call_contact", "message_contact", "find_contact"),
        "time" to listOf("set_timer", "set_reminder", "list_reminders", "cancel_reminder", "schedule_command", "scheduled_commands"),
        "calendar" to listOf("calendar_add", "calendar_list"),
        "web" to listOf("web_search", "schedule_digest", "list_digests", "cancel_digest", "set_profile"),
        "profile" to listOf("set_profile"),
        "system" to listOf("quick_setting", "set_brightness"),
        "device" to listOf("device_info", "read_screen", "notifications", "grant_permissions"),
        "screen" to listOf("screen_control", "screen_translate", "live_screen", "read_screen", "close_app", "screen_guide", "screen_agent"),
        "filesort" to listOf("files"),
        "brain" to listOf("kb", "skills"),
        "apps" to listOf("apps", "app_command", "screen_agent")
    )

    /** Признаки (начала слов) в тексте, по которым понятно, какие функции могут понадобиться. */
    private val groupKeys: Map<String, List<String>> = mapOf(
        "screen" to listOf(
            "покажи как", "покажи где", "научи", "проведи", "сделай сам", "сделай за меня",
            "экран", "нажми", "кликни", "тапни", "прокрут", "пролист", "листай", "назад", "домой", "недавн", "заблокир",
            "введи", "напечатай", "переведи", "перевод", "живой", "закрой", "останови", "скриншот", "шторк",
            "листа", "пролист", "тикток", "ютуб", "инстаграм", "лайк", "подпиш", "ответь", "прочитай", "сценари"
        ),
        "brain" to listOf("базе", "база", "базу", "справочник", "навык", "факт", "шпаргалк"),
        "apps" to listOf("приложени", "изучи", "гитхаб", "github", "умеет", "функци", "интеграц", "трекер"),
        "filesort" to listOf("разлож", "отсортир", "сортир", "порядок", "дубликат", "одинаков", "больш", "занимает", "место", "загрузк", "файл", "верни"),
        "alarm" to listOf("будильник", "разбуд", "заведи"),
        "music" to listOf(
            "музык", "песн", "трек", "плейлист", "громк", "тише", "громче", "потише", "погромче", "пауз",
            "дальше", "следующ", "предыдущ", "играй", "альбом", "исполнител", "групп", "звук", "артист",
            "настроени", "жанр", "разметк", "размет", "импорт", "таблиц", "другого ии", "другой ии", "энергичн", "спокойн", "весел", "грустн",
            "лайк", "дизлайк", "нравит", "понравил", "любим", "папк", "коллекц", "эту песню", "эта песня",
            "волн", "похож", "вкус", "подборк", "для бега", "для сна", "в дорогу", "тренировк"
        ),
        "notes" to listOf("заметк", "запомн", "запиш", "сохран", "удал"),
        "phone" to listOf(
            "фонар", "камер", "скрин", "открой", "откр", "запусти", "запуск", "настройк", "wifi", "вайфай",
            "блютуз", "bluetooth", "браузер", "сайт", "интернет", "гугл", "ватсап", "whatsapp", "вацап",
            "позвони", "набери", "номер", "приложени", "сообщени", "напиши", "отправ", "фото", "видео"
        ),
        "files" to listOf(
            "файл", "папк", "загрузк", "документ", "фото", "видео", "галере", "снимок", "скачан", "картинк", "изображен"
        ),
        "shared" to listOf(
            "файл", "папк", "баз", "таблиц", "csv", "sqlite", "входящ", "исходящ", "прочита", "строк", "экспорт", "excel", "json",
            "xlsx", "docx", "объедин", "склей", "сведи", "распозна", "картинк", "изображен", "фото", "скан", "конвертир", "переведи в"
        ),
        "contacts" to listOf(
            "позвони", "звон", "контакт", "напиши", "сообщени", "смс", "sms", "ватсап", "whatsapp", "вацап", "номер", "телефон"
        ),
        "time" to listOf("таймер", "напомни", "напомин", "отмени", "отмен", "через", "запланир", "расписан", "отлож", "ежедневн"),
        "calendar" to listOf("календар", "встреч", "событи", "запланир", "расписан", "завтра", "послезавтра", "недел"),
        "web" to listOf(
            "интернет", "новост", "погод", "курс", "свеж", "актуальн", "поищи", "найди", "загугли", "сводк", "присылай",
            "каждое", "каждый", "цена", "стоит", "последн", "матч", "доллар", "евро", "тенге", "температур", "узнай"
        ),
        "profile" to listOf("город", "живу", "зовут", "называй", "зови"),
        "system" to listOf(
            "вайфай", "wifi", "wi", "блютуз", "bluetooth", "яркост", "ярче", "темнее", "авиарежим", "полет", "полёт",
            "геолокац", "данные", "точка", "модем", "нфс", "nfc", "поворот", "энергосбереж", "беспокоить", "шторк",
            "включи", "выключи", "отключи"
        ),
        "device" to listOf(
            "заряд", "батаре", "аккумулятор", "сеть", "сети", "интернет", "сигнал", "памят", "оператив", "озу", "хранилищ",
            "место", "места", "процесс", "тормоз", "нагрев", "горяч", "температур", "статистик", "состояни", "статус",
            "скорост", "приложени", "экран", "экранн", "занимает", "занимают", "сводк", "диагностик", "прочитай", "перевед", "переведи"
        )
    )

    private val byName: Map<String, JSONObject> by lazy {
        val map = LinkedHashMap<String, JSONObject>()
        for (i in 0 until all.length()) {
            val tool = all.getJSONObject(i)
            map[tool.getJSONObject("function").getString("name")] = tool
        }
        map
    }

    /** Какие группы функций упоминаются в текстах (текущая фраза и недавний контекст). */
    fun groupsFor(texts: List<String>): Set<String> {
        val words = texts.flatMap { TextMatch.normalize(it).split(' ') }.filter { it.isNotEmpty() }
        return groupKeys.filter { (_, keys) -> words.any { w -> keys.any { w.startsWith(it) } } }.keys
    }

    /** Только функции из указанных групп (с полными описаниями). plan — добавить update_plan для сложных просьб. */
    fun subset(groupNames: Set<String>, plan: Boolean = false): JSONArray {
        val names = groupNames.flatMap { groups[it].orEmpty() }.toSet() + if (plan) setOf("update_plan") else emptySet()
        return JSONArray().apply { byName.forEach { (name, tool) -> if (name in names) put(tool) } }
    }

    /** Все функции в сжатом виде: первое предложение описания и без описаний параметров. */
    val compact: JSONArray by lazy {
        JSONArray().apply {
            for (tool in byName.values) {
                val function = tool.getJSONObject("function")
                val params = function.getJSONObject("parameters")
                val props = JSONObject()
                val source = params.getJSONObject("properties")
                for (key in source.keys()) {
                    val original = source.getJSONObject(key)
                    props.put(key, JSONObject().apply {
                        put("type", original.getString("type"))
                        if (original.has("enum")) put("enum", original.getJSONArray("enum"))
                        if (original.has("items")) put("items", original.getJSONObject("items"))
                    })
                }
                put(JSONObject().apply {
                    put("type", "function")
                    put("function", JSONObject().apply {
                        put("name", function.getString("name"))
                        put("description", function.getString("description").substringBefore(". ").take(120))
                        put("parameters", JSONObject().apply {
                            put("type", "object")
                            put("properties", props)
                            put("required", params.getJSONArray("required"))
                        })
                    })
                })
            }
        }
    }
}

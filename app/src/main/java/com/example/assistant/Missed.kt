package com.example.assistant

/** Одно уведомление, как его видит пользователь. */
data class NoticeItem(val key: String, val app: String, val pkg: String, val title: String, val text: String, val at: Long)

/**
 * «Что я пропустил»: после перерыва (телефон лежал без дела) — одной фразой, кто писал и что пришло.
 * Мессенджеры первыми, по чатам с числом сообщений и последним текстом; служебное (загрузки, обновления, «работает в фоне») отброшено.
 * Чистый Kotlin, есть тесты. Отметка «с какого времени» хранится в настройках (ContextMonitor ставит её при выключении экрана).
 */
object Missed {

    data class Chat(val title: String, val count: Int, val last: String)
    data class Group(val app: String, val pkg: String, val count: Int, val chats: List<Chat>, val messenger: Boolean, val lastAt: Long)

    private val messengerPkgs = listOf("telegram", "whatsapp", "viber", "vkontakte", "com.vk", "ru.ok", "instagram", "facebook.orca", "discord",
        "skype", "messaging", "mms", "com.google.android.gm", "ru.mail", "yandex.messenger", "signal", "max", "icq", "teams", "slack", "dialer", "incallui")
    private val junkPkgs = listOf("com.android.vending", "com.google.android.gms", "com.android.providers.downloads", "com.miui.securitycenter",
        "com.miui.cleanmaster", "com.xiaomi.market", "com.android.systemui", "com.miui.powerkeeper", "com.lbe.security.miui", "com.android.updater")
    private val junkText = Regex("(загрузк|скачиван|обновлени[ея] (доступн|установлен)|выполняется|работает в фоне|синхрониз|резервн|очистк|оптимизац|заряжается|подключено к|usb|отладк|vpn)", RegexOption.IGNORE_CASE)

    fun isMessenger(pkg: String) = messengerPkgs.any { pkg.contains(it, ignoreCase = true) }

    fun useful(n: NoticeItem): Boolean {
        if (junkPkgs.any { n.pkg.startsWith(it) }) return false
        if (junkText.containsMatchIn(n.title) || junkText.containsMatchIn(n.text)) return isMessenger(n.pkg) && !junkText.containsMatchIn(n.title)
        return n.title.isNotBlank() || n.text.isNotBlank()
    }

    /** Группы по приложениям: мессенджеры первыми, потом по числу. */
    fun groups(items: List<NoticeItem>, since: Long): List<Group> =
        items.filter { it.at >= since && useful(it) }
            .groupBy { it.pkg }
            .map { (pkg, list) ->
                val sorted = list.sortedByDescending { it.at }
                // «Мама (3 сообщения)» в заголовке — без счётчика, чтобы чат был один
                val chats = sorted.groupBy { it.title.replace(Regex("\\s*\\(\\d+.*\\)$"), "").trim().ifBlank { "без темы" } }
                    .map { (title, ns) -> Chat(title, ns.size, ns.first().text.replace(Regex("\\s+"), " ").trim()) }
                    .sortedByDescending { it.count }
                Group(sorted.first().app, pkg, list.size, chats, isMessenger(pkg), sorted.first().at)
            }
            .sortedWith(compareByDescending<Group> { it.messenger }.thenByDescending { it.count }.thenByDescending { it.lastAt })

    fun worthNotifying(groups: List<Group>): Boolean = groups.any { it.messenger } || groups.sumOf { it.count } >= 3

    fun duration(ms: Long): String {
        val m = (ms / 60_000).toInt()
        return when { m < 60 -> "$m мин"; m % 60 == 0 -> "${m / 60} ч"; else -> "${m / 60} ч ${m % 60} мин" }
    }

    private fun plural(n: Int, one: String, few: String, many: String): String {
        val a = n % 100; val b = n % 10
        return if (a in 11..14) many else when (b) { 1 -> one; in 2..4 -> few; else -> many }
    }

    /** Коротко для уведомления: «Telegram 4 (Мама, Работа), WhatsApp 2, ещё 3». */
    fun short(groups: List<Group>): String {
        if (groups.isEmpty()) return ""
        val top = groups.take(3).joinToString(", ") { g ->
            g.app + " " + g.count + if (g.messenger) " (" + g.chats.take(2).joinToString(", ") { it.title.take(20) } + ")" else ""
        }
        val rest = groups.drop(3).sumOf { it.count }
        return top + if (rest > 0) ", ещё $rest" else ""
    }

    /** Подробно для ответа «что я пропустил». */
    fun summary(groups: List<Group>, idleMs: Long?): String {
        val total = groups.sumOf { it.count }
        val head = (if (idleMs != null && idleMs >= 5 * 60_000L) "Пока тебя не было (${duration(idleMs)})" else "За это время") +
            if (total == 0) " ничего важного не пришло." else ": $total ${plural(total, "уведомление", "уведомления", "уведомлений")}."
        if (total == 0) return head
        val lines = ArrayList<String>()
        groups.filter { it.messenger }.take(4).forEach { g ->
            lines += "• ${g.app}: " + g.chats.take(3).joinToString("; ") { c ->
                c.title + (if (c.count > 1) " (${c.count})" else "") + (c.last.takeIf { it.isNotBlank() }?.let { " — «${it.take(70)}${if (it.length > 70) "…" else ""}»" } ?: "")
            } + if (g.chats.size > 3) "; ещё чатов: ${g.chats.size - 3}" else ""
        }
        val other = groups.filter { !it.messenger }
        other.take(3).forEach { g -> lines += "• ${g.app}: " + (g.chats.firstOrNull()?.let { c -> listOf(c.title, c.last).filter { it.isNotBlank() && it != "без темы" }.joinToString(" — ").take(90) } ?: "") + if (g.count > 1) " (${g.count})" else "" }
        if (other.size > 3) lines += "• Ещё: " + other.drop(3).joinToString(", ") { "${it.app} ${it.count}" }
        return head + "\n" + lines.joinToString("\n")
    }

    /** С какого времени считать: после последнего перерыва, но не раньше суток назад; без отметки — последние 3 часа. */
    fun since(mark: Long, now: Long): Long = if (mark in (now - 24 * 3_600_000L) until now) mark else now - 3 * 3_600_000L
}

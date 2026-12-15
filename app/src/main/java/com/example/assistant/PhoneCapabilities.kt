package com.example.assistant

import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.AlarmClock
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Самоинтеграция: ассистент сам узнаёт, какие приложения на телефоне что умеют (по их объявленным
 * возможностям — интентам): включать музыку по запросу, делиться текстом, открывать карты, звонить, почта,
 * будильник, камера, поиск. Ночью пересканирует. Модель получает подсказку, когда ты упоминаешь приложение,
 * а «включи <что-то> в <приложении>» работает напрямую — через возможность приложения, без нажатий на экране.
 * Защищённые (банковские) приложения пропускаются. Хранится в Assistant/База/возможности.json.
 */
object PhoneCapabilities {

    data class App(val label: String, val pkg: String)
    data class Cap(val id: String, val title: String, val apps: List<App>)

    private fun probes(): List<Triple<String, String, Intent>> = listOf(
        Triple("music_search", "Включить музыку по запросу", Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH)),
        Triple("share_text", "Поделиться текстом", Intent(Intent.ACTION_SEND).setType("text/plain")),
        Triple("web", "Открыть сайт", Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com"))),
        Triple("maps", "Карты и маршруты", Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=кафе"))),
        Triple("dial", "Звонки", Intent(Intent.ACTION_DIAL, Uri.parse("tel:"))),
        Triple("mail", "Почта", Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:"))),
        Triple("alarm", "Будильник", Intent(AlarmClock.ACTION_SET_ALARM)),
        Triple("camera", "Камера", Intent(MediaStore.ACTION_IMAGE_CAPTURE)),
        Triple("web_search", "Поиск", Intent(Intent.ACTION_WEB_SEARCH)),
        Triple("share_image", "Поделиться картинкой", Intent(Intent.ACTION_SEND).setType("image/*"))
    )

    private fun file(c: Context) = File(OfflineBrain.dataDir(c), "возможности.json")

    /** Пересканировать телефон. Возвращает строку для отчёта. */
    fun scan(c: Context): String {
        val pm = c.packageManager
        val caps = probes().map { (id, title, intent) ->
            val apps = try {
                pm.queryIntentActivities(intent, 0).map { App(it.loadLabel(pm).toString(), it.activityInfo.packageName) }
                    .filter { it.pkg != c.packageName && !AppCatalog.isSensitive(c, it.pkg, it.label) }.distinctBy { it.pkg }
            } catch (_: Exception) { emptyList() }
            Cap(id, title, apps)
        }
        val before = saved(c).flatMap { cap -> cap.apps.map { cap.id + it.pkg } }.toSet()
        file(c).writeText(toJson(caps).toString())
        cache = caps
        val fresh = caps.sumOf { cap -> cap.apps.count { cap.id + it.pkg !in before } }
        return "Возможности телефона: ${caps.count { it.apps.isNotEmpty() }} видов в ${caps.flatMap { it.apps }.map { it.pkg }.distinct().size} приложениях" +
            if (before.isNotEmpty() && fresh > 0) ", новых связей: $fresh" else ""
    }

    fun toJson(caps: List<Cap>): JSONArray = JSONArray().apply {
        caps.forEach { cap -> put(JSONObject().put("id", cap.id).put("title", cap.title).put("apps", JSONArray().apply { cap.apps.forEach { put(JSONObject().put("l", it.label).put("p", it.pkg)) } })) }
    }

    fun parse(json: String): List<Cap> = try {
        val a = JSONArray(json)
        (0 until a.length()).map { a.getJSONObject(it) }.map { o ->
            Cap(o.optString("id"), o.optString("title"), o.optJSONArray("apps")?.let { x -> (0 until x.length()).map { x.getJSONObject(it) }.map { App(it.optString("l"), it.optString("p")) } }.orEmpty())
        }
    } catch (_: Exception) { emptyList() }

    @Volatile private var cache: List<Cap>? = null

    fun saved(c: Context): List<Cap> = cache ?: try { parse(file(c).readText()).also { cache = it } } catch (_: Exception) { emptyList() }

    /** Приложение, упомянутое во фразе (по названию). Чистая логика. */
    fun mentioned(apps: List<App>, prompt: String): App? {
        val p = TextMatch.normalize(prompt).replace('ё', 'е')
        return apps.filter { it.label.length >= 3 }.sortedByDescending { it.label.length }.firstOrNull { a ->
            val l = TextMatch.normalize(a.label).replace('ё', 'е')
            l.isNotBlank() && (p.contains(l) || p.split(' ').windowed(l.split(' ').size).any { TextMatch.similarity(it.joinToString(" "), l) >= 0.8 })
        }
    }

    /** Подсказка модели: что умеет упомянутое приложение. */
    fun hintFor(c: Context, prompt: String): String? {
        val caps = saved(c); if (caps.isEmpty()) return null
        val app = mentioned(caps.flatMap { it.apps }.distinctBy { it.pkg }, prompt) ?: return null
        val can = caps.filter { cap -> cap.apps.any { it.pkg == app.pkg } }.map { it.title }
        return "На телефоне «${app.label}» умеет: ${can.joinToString(", ")}."
    }

    private val playRe = Regex("^(?:включи|поставь|запусти|сыграй|найди и включи)\\s+(.{2,80}?)\\s+(?:в|во|на|через)\\s+(.{3,40})$")

    /** «Включи Нирвану в Spotify» → (запрос, текст приложения). Чистая логика. */
    fun parsePlay(prompt: String): Pair<String, String>? {
        val m = playRe.find(TextMatch.normalize(prompt)) ?: return null
        return m.groupValues[1].trim() to m.groupValues[2].trim()
    }

    /** Включить музыку через возможность приложения. null — не про это или приложение так не умеет. */
    fun playIn(c: Context, prompt: String): String? {
        val (query, appText) = parsePlay(prompt) ?: return null
        val apps = saved(c).firstOrNull { it.id == "music_search" }?.apps.orEmpty()
        val app = mentioned(apps, appText) ?: return null
        val i = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).setPackage(app.pkg)
            .putExtra(SearchManager.QUERY, query).putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return if (PhoneActions.launch(c, i)) "Включаю «$query» в ${app.label}." else null
    }
}

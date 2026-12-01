package com.example.assistant

import android.content.Context
import android.content.Intent
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Каталог приложений телефона: что установлено, что ассистент о нём знает (встроенные знания о популярных —
 * assets/brain/apps.json, изученное самим ассистентом — Assistant/Приложения, твои приложения с GitHub, команды
 * Frend Connect) и куда ему нельзя. Банковские, платёжные, кошельки, госуслуги, пароли и коды входа — защищены:
 * ими ассистент не управляет, не записывает и не изучает (список можно поправить в «Приложениях»).
 */
object AppCatalog {

    data class Known(val name: String, val packages: List<String>, val about: String, val functions: List<String>, val screens: List<String>, val scenarios: JSONArray?)
    data class App(val label: String, val pkg: String, val sensitive: Boolean, val known: Known?, val learned: Boolean, val github: String?, val commands: Int)

    private const val PREFS = "assistant_prefs"

    // ---------------------------------------------------------------- защита (чистая логика, тесты)

    private val sensitivePkg = listOf(
        "bank", "sber", "tinkoff", "tbank", "alfabank", "alfa.", "vtb", "raiffeisen", "gazprombank", "rshb", "openbank", "pochtabank", "sovcombank", "mkb",
        "kaspi", "halyk", "jusan", "forte", "bcc.", "homecredit", "freedom", "eubank", "berekebank", "otbasy",
        "qiwi", "yoomoney", "yandex.money", "paypal", "revolut", "transferwise", "wise", "western", "zolotaya", "contact.",
        "wallet", "walletnfcrel", ".pay", "pay.", "mirpay", "samsungpay", "binance", "bybit", "okx", "metamask", "trustwallet", "exodus", "coinbase", "kucoin",
        "authenticator", "authy", "bitwarden", "onepassword", "1password", "lastpass", "keepass", "nordpass", "dashlane",
        "gosuslugi", "egov", "nalog", "mygov", "kz.gov"
    )
    private val sensitiveLabel = listOf("банк", "bank", "кошел", "wallet", "pay", "оплат", "крипт", "authenticator", "аутентиф", "пароли", "госуслуг", "egov", "налог")

    /** Приложение денег, паролей и документов: им ассистент не управляет. allow/block — ручные правки владельца. */
    fun sensitive(pkg: String, label: String, allow: Set<String> = emptySet(), block: Set<String> = emptySet()): Boolean {
        if (pkg in allow) return false
        if (pkg in block) return true
        val p = pkg.lowercase(); val l = label.lowercase()
        return sensitivePkg.any { p.contains(it) } || sensitiveLabel.any { l.contains(it) }
    }

    private fun prefSet(context: Context, key: String) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getStringSet(key, emptySet())!!.toSet()

    fun isSensitive(context: Context, pkg: String, label: String = ""): Boolean =
        sensitive(pkg, label, prefSet(context, "apps_allow"), prefSet(context, "apps_block"))

    fun setProtected(context: Context, pkg: String, on: Boolean) {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val allow = prefSet(context, "apps_allow").toMutableSet(); val block = prefSet(context, "apps_block").toMutableSet()
        if (on) { block += pkg; allow -= pkg } else { allow += pkg; block -= pkg }
        p.edit().putStringSet("apps_allow", allow).putStringSet("apps_block", block).apply()
    }

    // ---------------------------------------------------------------- знания

    @Volatile private var knownCache: List<Known>? = null

    fun parseKnown(json: String): List<Known> = try {
        val a = JSONArray(json)
        (0 until a.length()).mapNotNull { i ->
            val o = a.optJSONObject(i) ?: return@mapNotNull null
            fun list(k: String) = o.optJSONArray(k)?.let { x -> (0 until x.length()).map { x.optString(it) } }.orEmpty()
            Known(o.optString("name"), list("packages"), o.optString("about"), list("functions"), list("screens"), o.optJSONArray("scenarios"))
        }
    } catch (_: Exception) { emptyList() }

    fun known(context: Context): List<Known> = knownCache ?: try {
        parseKnown(context.assets.open("brain/apps.json").bufferedReader().use { it.readText() })
    } catch (_: Exception) { emptyList() }.also { knownCache = it }

    fun knownFor(context: Context, pkg: String) = known(context).firstOrNull { pkg in it.packages }

    /** Папка с тем, что ассистент сам узнал о приложениях (карты экранов, функции). */
    fun dir(context: Context): File {
        val root = if (SharedFolder.hasAccess()) SharedFolder.root() else context.applicationContext.filesDir
        return File(root, "Приложения").apply { mkdirs() }
    }

    fun learnedFile(context: Context, pkg: String) = File(dir(context), "$pkg.json")

    fun learned(context: Context, pkg: String): JSONObject? = try {
        learnedFile(context, pkg).takeIf { it.exists() }?.readText()?.let { JSONObject(it) }
    } catch (_: Exception) { null }

    /** Всё, что известно о приложении, коротко — для подсказки агенту и модели. */
    fun describe(context: Context, pkg: String, label: String = ""): String? {
        val parts = ArrayList<String>()
        knownFor(context, pkg)?.let { k ->
            parts += "${k.name}: ${k.about}"
            if (k.functions.isNotEmpty()) parts += "умеет: " + k.functions.joinToString(", ")
            if (k.screens.isNotEmpty()) parts += "вкладки: " + k.screens.joinToString(", ")
        }
        learned(context, pkg)?.let { o ->
            o.optString("about").takeIf { it.isNotBlank() }?.let { parts += "изучено: $it" }
            o.optJSONArray("functions")?.let { a -> if (a.length() > 0) parts += "функции: " + (0 until a.length()).joinToString(", ") { a.optString(it) } }
            o.optString("map").takeIf { it.isNotBlank() }?.let { parts += "экраны: " + it.take(500) }
        }
        GitHubApps.infoFor(context, pkg)?.let { parts += "твоё приложение (GitHub): $it" }
        FrendConnect.aboutFor(context, pkg)?.let { parts += "о себе: $it" }
        FrendConnect.commandsFor(context, pkg).takeIf { it.isNotEmpty() }?.let { c ->
            parts += "команды Frend Connect (функция app_command): " + c.joinToString("; ") { "${it.command} — ${it.title}" + if (it.args.isNotEmpty()) " (${it.args.joinToString()})" else "" }
        }
        return parts.takeIf { it.isNotEmpty() }?.joinToString(". ")?.let { if (label.isNotBlank() && !it.startsWith(label)) "$label — $it" else it }
    }

    /** Установленные приложения с ярлыком на рабочем столе. */
    fun installed(context: Context): List<App> {
        val pm = context.packageManager
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return pm.queryIntentActivities(launcher, 0).mapNotNull { info ->
            val pkg = info.activityInfo.packageName
            if (pkg == context.packageName) return@mapNotNull null
            val label = info.loadLabel(pm).toString()
            App(label, pkg, isSensitive(context, pkg, label), knownFor(context, pkg), learnedFile(context, pkg).exists(),
                GitHubApps.infoFor(context, pkg), FrendConnect.commandsFor(context, pkg).size)
        }.distinctBy { it.pkg }.sortedBy { it.label.lowercase() }
    }

    /** Знания о приложениях, упомянутых в просьбе, — системной подсказкой модели. null — ничего не упомянуто. */
    fun hintFor(context: Context, prompt: String): String? {
        val t = TextMatch.normalize(prompt)
        if (t.isBlank()) return null
        val words = t.split(' ').filter { it.length >= 3 }
        val apps = try { installed(context) } catch (_: Exception) { return null }
        val hit = apps.filter { a ->
            val l = TextMatch.normalize(a.label)
            l.length >= 3 && (t.contains(l) || words.any { w -> l.startsWith(w.take(5)) && w.length >= 4 }) ||
                a.known?.let { k -> aliases(k.name).any { t.contains(it) } } == true
        }.take(3)
        if (hit.isEmpty()) return null
        return hit.joinToString("\n") { a ->
            if (a.sensitive) "${a.label}: защищённое приложение (деньги/пароли) — им не управляй, предложи открыть самому."
            else describe(context, a.pkg, a.label) ?: "${a.label} установлено."
        }.let { "О приложениях из просьбы:\n$it" }
    }

    /** Разговорные названия популярных приложений. */
    fun aliases(name: String): List<String> = when (name.lowercase()) {
        "whatsapp" -> listOf("ватсап", "вотсап", "вацап", "whatsapp")
        "telegram" -> listOf("телеграм", "телега", "телеге", "тг ", "telegram")
        "youtube" -> listOf("ютуб", "youtube", "шортс")
        "youtube music" -> listOf("ютуб музык", "youtube music")
        "tiktok" -> listOf("тикток", "тик ток", "tiktok")
        "instagram" -> listOf("инстаграм", "инста", "инсте", "instagram")
        "карты" -> listOf("карт", "маршрут", "навигатор")
        "spotify" -> listOf("спотифай", "spotify")
        "почта" -> listOf("почт", "письм", "gmail")
        "vk" -> listOf("вк ", "вконтакте", "vk ")
        else -> listOf(name.lowercase())
    }

    /** Встроенные сценарии популярных приложений — добавляются, если приложение установлено. */
    fun seedScenarios(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val seeded = prefs.getStringSet("app_scenarios_seeded", emptySet())!!.toMutableSet()
        val pm = context.packageManager
        var changed = false
        for (k in known(context)) {
            val installed = k.packages.any { p -> try { pm.getPackageInfo(p, 0); true } catch (_: Exception) { false } }
            if (!installed) continue
            val arr = k.scenarios ?: continue
            val upgrade = prefs.getInt("app_scenarios_version", 1) < ScreenAgent.BUILTIN_VERSION
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                if (upgrade && o.optString("name") in seeded) ScreenAgent.upgradeBuiltin(context, o)
                val name = o.optString("name"); if (name.isBlank() || name in seeded) continue
                val triggers = o.optJSONArray("triggers")?.let { a -> (0 until a.length()).map { a.optString(it) } }.orEmpty()
                ScreenAgent.saveScript(context, name, o.optString("goal", name), AgentScript.parseSteps(o.optJSONArray("steps"), 0), triggers, expanded = true, auto = false)
                seeded += name; changed = true
            }
        }
        if (changed) prefs.edit().putStringSet("app_scenarios_seeded", seeded).apply()
        prefs.edit().putInt("app_scenarios_version", ScreenAgent.BUILTIN_VERSION).apply()
    }
}

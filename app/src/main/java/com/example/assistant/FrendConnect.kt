package com.example.assistant

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/**
 * Frend Connect — модуль, который объединяет твои приложения с ассистентом.
 *
 * Любое твоё приложение добавляет в манифест приёмник (или экран) с действием `com.frend.action.COMMAND`
 * и описание команд в meta-data `com.frend.capabilities` (JSON). Ассистент сам находит такие приложения,
 * знает их команды и вызывает их по просьбе («добавь в мой трекер задачу купить хлеб»): отправляет intent
 * с extra `command` и аргументами, а ответ приложения (setResultData) читает вслух.
 * Пример для своего приложения — в README (раздел «Frend Connect»).
 */
object FrendConnect {

    const val ACTION = "com.frend.action.COMMAND"
    const val META = "com.frend.capabilities"

    const val META_ABOUT = "com.frend.about"

    /** ui — команда открывает экран приложения (её запускает сам ассистент), иначе — тихая, через приёмник. */
    data class Command(val command: String, val title: String, val args: List<String>, val phrases: List<String> = emptyList(), val ui: Boolean = false)
    data class Target(val pkg: String, val label: String, val receiver: ComponentName?, val activity: ComponentName?, val commands: List<Command>, val about: String = "")

    /** Разбор описания команд из meta-data. Чистый Kotlin, тесты. */
    fun parseCapabilities(json: String?): List<Command> = try {
        val a = JSONArray(json ?: "[]")
        (0 until a.length()).mapNotNull { i ->
            val o = a.optJSONObject(i) ?: return@mapNotNull null
            val cmd = o.optString("command", o.optString("name")).trim()
            if (cmd.isBlank()) null else Command(cmd, o.optString("title", cmd),
                o.optJSONArray("args")?.let { x -> (0 until x.length()).map { x.optString(it) } }.orEmpty(),
                o.optJSONArray("phrases")?.let { x -> (0 until x.length()).map { x.optString(it) } }.orEmpty(),
                o.optBoolean("ui", false))
        }
    } catch (_: Exception) { emptyList() }

    @Volatile private var cache: Pair<Long, List<Target>>? = null

    /** Приложения с Frend Connect: приёмник и/или экран-маршрутизатор, их команды и описание (кэш на минуту). */
    fun targets(context: Context): List<Target> {
        cache?.let { if (System.currentTimeMillis() - it.first < 60_000L) return it.second }
        val pm = context.packageManager
        val intent = Intent(ACTION)
        class Acc(val pkg: String, var label: String) { var receiver: ComponentName? = null; var activity: ComponentName? = null; val cmds = LinkedHashMap<String, Command>(); var about = "" }
        val byPkg = LinkedHashMap<String, Acc>()
        fun take(ai: android.content.pm.ActivityInfo, isReceiver: Boolean) {
            if (ai.packageName == context.packageName) return
            val acc = byPkg.getOrPut(ai.packageName) { Acc(ai.packageName, ai.applicationInfo.loadLabel(pm).toString()) }
            val comp = ComponentName(ai.packageName, ai.name)
            if (isReceiver) acc.receiver = comp else acc.activity = comp
            val meta = ai.metaData ?: ai.applicationInfo.metaData
            parseCapabilities(meta?.getString(META)).forEach { c -> acc.cmds.putIfAbsent(c.command, c) }
            meta?.getString(META_ABOUT)?.takeIf { it.isNotBlank() }?.let { acc.about = it }
        }
        try {
            pm.queryBroadcastReceivers(intent, PackageManager.GET_META_DATA).forEach { r -> r.activityInfo?.let { take(it, true) } }
            pm.queryIntentActivities(intent, PackageManager.GET_META_DATA).forEach { r -> r.activityInfo?.let { take(it, false) } }
        } catch (_: Exception) {}
        val list = byPkg.values.map { Target(it.pkg, it.label, it.receiver, it.activity, it.cmds.values.toList(), it.about) }
        cache = System.currentTimeMillis() to list
        return list
    }

    /** Фраза совпала с фразой команды приложения («включи канал {number}» ← «включи канал 5»): что вызвать и с какими аргументами. */
    fun match(context: Context, prompt: String): Triple<Target, Command, JSONObject>? {
        for (t in targets(context)) for (c in t.commands) for (ph in c.phrases) {
            val values = AgentScript.matchTrigger(ph, prompt) ?: continue
            return Triple(t, c, JSONObject().apply { values.forEach { (k, v) -> put(k, v) } })
        }
        return null
    }

    /** Фразы без мест — примеры для понималки (канон «connect:пакет|команда»). */
    fun examples(context: Context): List<Pair<String, String>> = targets(context).flatMap { t ->
        t.commands.flatMap { c -> c.phrases.filter { !it.contains('{') }.map { ("connect:${t.pkg}|${c.command}") to it } }
    }

    fun aboutFor(context: Context, pkg: String): String? = targets(context).firstOrNull { it.pkg == pkg }?.about?.takeIf { it.isNotBlank() }

    fun commandsFor(context: Context, pkg: String): List<Command> = targets(context).firstOrNull { it.pkg == pkg }?.commands.orEmpty()

    /** Подсказка модели: какие команды есть у приложений. null — приложений с Frend Connect нет. */
    fun hint(context: Context): String? {
        val t = targets(context).filter { it.commands.isNotEmpty() }
        if (t.isEmpty()) return null
        return "Команды твоих приложений (вызывай app_command с app и command, аргументы — args JSON):\n" + t.joinToString("\n") { x ->
            "• ${x.label}${if (x.about.isNotBlank()) " (${x.about.take(80)})" else ""}: " +
                x.commands.joinToString("; ") { c -> c.command + " — " + c.title + if (c.args.isNotEmpty()) " (${c.args.joinToString()})" else "" }
        }
    }

    /** Выполнить команду приложения. Ответ приложения — текст для пользователя. */
    suspend fun call(context: Context, app: String, command: String, args: JSONObject): String {
        val name = TextMatch.normalize(app)
        val target = targets(context).firstOrNull { it.pkg == app || TextMatch.normalize(it.label) == name }
            ?: targets(context).firstOrNull { TextMatch.normalize(it.label).contains(name) || name.contains(TextMatch.normalize(it.label)) }
            ?: return "Не нашёл приложение «$app» с поддержкой Frend Connect."
        val cmd = target.commands.firstOrNull { it.command.equals(command, true) }
        if (target.commands.isNotEmpty() && cmd == null) return "У «${target.label}» нет команды «$command». Есть: ${target.commands.joinToString { it.command }}."
        fun fill(i: Intent): Intent {
            i.putExtra("command", command).putExtra("args", args.toString()).putExtra("source", context.packageName)
            args.keys().forEach { k -> i.putExtra(k, args.optString(k)) }
            return i
        }
        // Экранная команда (или у приложения только экран-маршрутизатор) — открываем сами: нам из фона это разрешено
        if (target.activity != null && (cmd?.ui == true || target.receiver == null)) {
            val i = fill(Intent(ACTION).setComponent(target.activity)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            return if (PhoneActions.launch(context, i)) "Открываю «${target.label}»: ${cmd?.title ?: command}." else "Не получилось открыть «${target.label}»."
        }
        val receiver = target.receiver ?: return "У «${target.label}» нет приёмника команд."
        val result = CompletableDeferred<String?>()
        try {
            context.sendOrderedBroadcast(fill(Intent(ACTION).setComponent(receiver)), null, object : BroadcastReceiver() {
                override fun onReceive(c: Context, i: Intent) { result.complete(resultData) }
            }, null, Activity.RESULT_OK, null, null)
        } catch (e: Exception) { return "Приложение «${target.label}» не приняло команду: ${e.message}" }
        val answer = withTimeoutOrNull(8_000L) { result.await() }
        return answer?.takeIf { it.isNotBlank() } ?: "Передал «${target.label}»: ${cmd?.title ?: command}."
    }
}

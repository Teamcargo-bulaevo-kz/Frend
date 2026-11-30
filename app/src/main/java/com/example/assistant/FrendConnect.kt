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

    data class Command(val command: String, val title: String, val args: List<String>, val phrases: List<String> = emptyList())
    data class Target(val pkg: String, val label: String, val component: ComponentName, val receiver: Boolean, val commands: List<Command>)

    /** Разбор описания команд из meta-data. Чистый Kotlin, тесты. */
    fun parseCapabilities(json: String?): List<Command> = try {
        val a = JSONArray(json ?: "[]")
        (0 until a.length()).mapNotNull { i ->
            val o = a.optJSONObject(i) ?: return@mapNotNull null
            val cmd = o.optString("command", o.optString("name")).trim()
            if (cmd.isBlank()) null else Command(cmd, o.optString("title", cmd),
                o.optJSONArray("args")?.let { x -> (0 until x.length()).map { x.optString(it) } }.orEmpty(),
                o.optJSONArray("phrases")?.let { x -> (0 until x.length()).map { x.optString(it) } }.orEmpty())
        }
    } catch (_: Exception) { emptyList() }

    @Volatile private var cache: Pair<Long, List<Target>>? = null

    /** Приложения с командами Frend Connect (кэш на минуту). */
    fun targets(context: Context): List<Target> {
        cache?.let { if (System.currentTimeMillis() - it.first < 60_000L) return it.second }
        val pm = context.packageManager
        val out = ArrayList<Target>()
        val intent = Intent(ACTION)
        try {
            for (r in pm.queryBroadcastReceivers(intent, PackageManager.GET_META_DATA)) {
                val ai = r.activityInfo ?: continue
                val cmds = parseCapabilities(ai.metaData?.getString(META) ?: ai.applicationInfo.metaData?.getString(META))
                out += Target(ai.packageName, ai.applicationInfo.loadLabel(pm).toString(), ComponentName(ai.packageName, ai.name), true, cmds)
            }
            for (r in pm.queryIntentActivities(intent, PackageManager.GET_META_DATA)) {
                val ai = r.activityInfo ?: continue
                if (out.any { it.pkg == ai.packageName }) continue
                val cmds = parseCapabilities(ai.metaData?.getString(META) ?: ai.applicationInfo.metaData?.getString(META))
                out += Target(ai.packageName, ai.applicationInfo.loadLabel(pm).toString(), ComponentName(ai.packageName, ai.name), false, cmds)
            }
        } catch (_: Exception) {}
        val list = out.filter { it.pkg != context.packageName }
        cache = System.currentTimeMillis() to list
        return list
    }

    fun commandsFor(context: Context, pkg: String): List<Command> = targets(context).firstOrNull { it.pkg == pkg }?.commands.orEmpty()

    /** Подсказка модели: какие команды есть у приложений. null — приложений с Frend Connect нет. */
    fun hint(context: Context): String? {
        val t = targets(context).filter { it.commands.isNotEmpty() }
        if (t.isEmpty()) return null
        return "Команды твоих приложений (вызывай app_command с app и command, аргументы — args JSON):\n" + t.joinToString("\n") { x ->
            "• ${x.label}: " + x.commands.joinToString("; ") { c -> c.command + " — " + c.title + if (c.args.isNotEmpty()) " (${c.args.joinToString()})" else "" }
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
        val intent = Intent(ACTION).setComponent(target.component).putExtra("command", command).putExtra("args", args.toString())
            .putExtra("source", context.packageName)
        args.keys().forEach { k -> intent.putExtra(k, args.optString(k)) }
        if (!target.receiver) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            return if (PhoneActions.launch(context, intent)) "Открыл «${target.label}»: ${cmd?.title ?: command}." else "Не получилось открыть «${target.label}»."
        }
        val result = CompletableDeferred<String?>()
        try {
            context.sendOrderedBroadcast(intent, null, object : BroadcastReceiver() {
                override fun onReceive(c: Context, i: Intent) { result.complete(resultData) }
            }, null, Activity.RESULT_OK, null, null)
        } catch (e: Exception) { return "Приложение «${target.label}» не приняло команду: ${e.message}" }
        val answer = withTimeoutOrNull(8_000L) { result.await() }
        return answer?.takeIf { it.isNotBlank() } ?: "Передал «${target.label}»: ${cmd?.title ?: command}."
    }
}

package com.example.assistant

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlin.coroutines.coroutineContext

/**
 * Обработка запроса вне экрана чата (голос из шторки): записывает обмен в историю,
 * чтобы он появился в чате, и выполняет запрос так же, как MainActivity.
 */
object AssistantRunner {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    @Volatile private var activeJob: kotlinx.coroutines.Job? = null

    @Synchronized
    fun cancel() {
        // Управление экраном здесь не останавливаем: оно живёт само и останавливается только «стоп» / кнопкой
        activeJob?.cancel()
        activeJob = null
    }

    @Synchronized
    fun process(context: Context, text: String, onDone: (String) -> Unit) {
        activeJob?.cancel()
        val app = context.applicationContext
        val chatId = ChatHistory.currentId(app)
        ChatHistory.append(app, "user", text, chatId)
        ChatHistory.onChanged?.invoke()
        activeJob = scope.launch {
            try {
                val started = System.currentTimeMillis()
                val repo = AssistantRepository(app, ModelRouter.key(ModelRoutes.GROQ))
                // Быстрый голос: первая фраза звучит, пока модель дописывает ответ
                val main = android.os.Handler(android.os.Looper.getMainLooper())
                repo.onEarlySpeech = { first -> main.post { Speaker.speakEarly(app, first) } }
                val answer = try {
                    repo.handle(text, fromVoice = true)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    FriendlyError.text(e)
                }
                ChatHistory.append(app, "assistant", answer, chatId, repo.lastMeta(answer, System.currentTimeMillis() - started))
                ChatHistory.onChanged?.invoke()
                // Голосовая команда вне экрана чата: отвечаем голосом
                Speaker.speakFollowing(app, answer, repo.spokenEarly)
                onDone(answer)
            } finally {
                synchronized(this@AssistantRunner) {
                    if (activeJob === coroutineContext[kotlinx.coroutines.Job]) activeJob = null
                }
            }
        }
    }
}

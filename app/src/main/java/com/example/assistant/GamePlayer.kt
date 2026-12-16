package com.example.assistant

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper

/**
 * Проигрывает отрывки для «Угадай мелодию» отдельным плеером: очередь и рекомендации основного плеера
 * не трогаются (пропуски не считаются «не нравится»). Основную музыку на время игры ставит на паузу.
 * Отрывок начинается, когда ассистент договорит вопрос.
 */
object GamePlayer {
    private val main = Handler(Looper.getMainLooper())
    private var player: MediaPlayer? = null
    private var stopTask: Runnable? = null
    private var startTask: Runnable? = null

    fun run(context: Context, effect: Games.Effect) {
        when (effect) {
            is Games.Effect.Snippet -> play(context.applicationContext, effect)
            Games.Effect.Stop -> stop()
        }
    }

    private fun play(context: Context, e: Games.Effect.Snippet) = main.post {
        stop()
        if (PlayerState.playing) try { MusicService.instance?.togglePlay() } catch (_: Exception) {}
        val begin = object : Runnable {
            var waited = 0L
            override fun run() {
                // Ждём, пока ассистент договорит (не дольше 8 с)
                if (Speaker.isSpeaking() && waited < 8000) { waited += 250; main.postDelayed(this, 250); return }
                try {
                    val mp = MediaPlayer()
                    mp.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                    mp.setDataSource(context, android.content.ContentUris.withAppendedId(android.provider.MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, e.trackId))
                    mp.setOnPreparedListener { it.seekTo(e.fromMs.toInt()); it.start() }
                    mp.setOnErrorListener { _, _, _ -> stop(); true }
                    mp.prepareAsync()
                    player = mp
                    val t = Runnable { fadeAndStop() }
                    stopTask = t
                    main.postDelayed(t, e.lengthMs + 600)
                } catch (_: Exception) { stop() }
            }
        }
        startTask = begin
        main.postDelayed(begin, 400)
    }

    private fun fadeAndStop() {
        val mp = player ?: return
        var v = 1f
        val step = object : Runnable {
            override fun run() {
                v -= 0.2f
                if (v <= 0f || player !== mp) { if (player === mp) stop(); return }
                try { mp.setVolume(v, v) } catch (_: Exception) {}
                main.postDelayed(this, 120)
            }
        }
        main.post(step)
    }

    fun stop() {
        startTask?.let { main.removeCallbacks(it) }; startTask = null
        stopTask?.let { main.removeCallbacks(it) }; stopTask = null
        player?.let { p -> try { p.stop() } catch (_: Exception) {}; try { p.release() } catch (_: Exception) {} }
        player = null
    }
}

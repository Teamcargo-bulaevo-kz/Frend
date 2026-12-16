package com.example.assistant

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale

/**
 * Чтение книги вслух абзац за абзацем, в фоне и с выключенным экраном.
 * Своим синтезатором (голос, скорость и тон из настроек), чтобы не мешать ответам ассистента.
 * Место чтения сохраняется после каждого абзаца.
 */
class BookReadService : Service() {

    companion object {
        private const val CHANNEL_ID = "books"
        private const val NOTIFICATION_ID = 4711
        private const val ACTION_START = "book.start"
        private const val ACTION_PAUSE = "book.pause"
        private const val ACTION_RESUME = "book.resume"
        private const val ACTION_STOP = "book.stop"
        private const val EXTRA_ID = "id"
        private const val EXTRA_CH = "ch"
        private const val EXTRA_P = "p"
        private const val MAX_CHUNK = 3500

        /** Сейчас звучит книга. */
        @Volatile var reading = false
            private set
        /** Служба жива (читает или на паузе). */
        @Volatile var active = false
            private set
        @Volatile var bookId = ""
            private set
        @Volatile var pos: Books.Pos? = null
            private set
        /** Когда остановиться по таймеру (0 — без таймера). */
        @Volatile var sleepAt = 0L
        /** Экран чтения подписывается, чтобы подсвечивать абзац. Вызывается в главном потоке. */
        @Volatile var listener: (() -> Unit)? = null

        fun start(c: Context, id: String, from: Books.Pos? = null) {
            val i = Intent(c, BookReadService::class.java).setAction(ACTION_START).putExtra(EXTRA_ID, id)
            if (from != null) i.putExtra(EXTRA_CH, from.chapter).putExtra(EXTRA_P, from.paragraph)
            try { c.startForegroundService(i) } catch (_: Exception) {}
        }

        fun pause(c: Context) = send(c, ACTION_PAUSE)
        fun resume(c: Context) = send(c, ACTION_RESUME)
        fun stop(c: Context) = send(c, ACTION_STOP)

        private fun send(c: Context, action: String) {
            if (!active) return
            try { c.startService(Intent(c, BookReadService::class.java).setAction(action)) } catch (_: Exception) {}
        }

        fun setTimer(minutes: Int) { sleepAt = if (minutes <= 0) 0L else System.currentTimeMillis() + minutes * 60_000L }
    }

    private val handler = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var book: Books.Book? = null
    private var generation = 0
    private var pendingStart = false
    private var waited = 0
    private lateinit var audio: AudioManager
    private var focus: AudioFocusRequest? = null
    private var resumeOnFocus = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        active = true
        audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
            .createNotificationChannel(NotificationChannel(CHANNEL_ID, "Чтение книг", NotificationManager.IMPORTANCE_LOW))
        tts = TextToSpeech(applicationContext) { status ->
            handler.post {
                val engine = tts ?: return@post
                if (status != TextToSpeech.SUCCESS) { stopAll(); return@post }
                val r = engine.setLanguage(Locale("ru", "RU"))
                if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) engine.setLanguage(Locale.getDefault())
                Speaker.applyTo(this, engine)
                engine.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String?) {}
                    override fun onDone(id: String?) { if (id != null && id.startsWith("end:")) handler.post { onParagraphDone(id) } }
                    @Deprecated("Deprecated in Java") override fun onError(id: String?) { if (id != null && id.startsWith("end:")) handler.post { onParagraphDone(id) } }
                })
                ttsReady = true
                if (pendingStart) { pendingStart = false; beginWhenQuiet() }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        enterForeground()
        when (intent?.action) {
            ACTION_START -> {
                val id = intent.getStringExtra(EXTRA_ID).orEmpty()
                val b = BookLibrary.load(this, id)
                val e = BookLibrary.entry(this, id)
                if (b == null || e == null) { stopAll(); return START_NOT_STICKY }
                book = b; bookId = id
                val from = if (intent.hasExtra(EXTRA_CH)) Books.Pos(intent.getIntExtra(EXTRA_CH, 0), intent.getIntExtra(EXTRA_P, 0)) else BookLibrary.pos(e)
                pos = Books.clamp(b, from)
                generation++
                tts?.stop()
                waited = 0
                if (ttsReady) beginWhenQuiet() else pendingStart = true
            }
            ACTION_PAUSE -> pauseReading()
            ACTION_RESUME -> if (book != null && !reading) { waited = 0; beginWhenQuiet() }
            ACTION_STOP -> stopAll()
            else -> if (book == null) stopAll()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        generation++
        handler.removeCallbacksAndMessages(null)
        savePos()
        try { tts?.stop(); tts?.shutdown() } catch (_: Exception) {}
        tts = null
        abandonFocus()
        reading = false; active = false; bookId = ""; pos = null; sleepAt = 0
        notifyListener()
        FrendWidget.refresh(this)
        super.onDestroy()
    }

    // ---------------------------------------------------------------- чтение

    /** Дождаться, пока ассистент договорит, убрать музыку и начать. */
    private fun beginWhenQuiet() {
        if (Speaker.isSpeaking() && waited < 50) { waited++; handler.postDelayed({ beginWhenQuiet() }, 300); return }
        if (PlayerState.playing) try { MusicService.instance?.togglePlay() } catch (_: Exception) {}
        requestFocus()
        reading = true
        tts?.let { Speaker.applyTo(this, it) }
        speakCurrent()
        refresh()
    }

    private fun speakCurrent() {
        val b = book ?: return
        val p = pos ?: return
        val engine = tts ?: return
        val ch = b.chapters.getOrNull(p.chapter) ?: return finished()
        val text = ch.paragraphs.getOrNull(p.paragraph) ?: return finished()
        val g = generation
        var first = true
        fun say(s: String, id: String) {
            engine.speak(s, if (first) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD, null, id)
            first = false
        }
        if (p.paragraph == 0 && ch.title.isNotBlank()) {
            say(prepare(ch.title), "title:$g")
            engine.playSilentUtterance(700, TextToSpeech.QUEUE_ADD, "gap:$g")
        }
        val chunks = chunks(prepare(text))
        chunks.forEachIndexed { i, s -> say(s, if (i == chunks.lastIndex) "end:$g:${p.chapter}:${p.paragraph}" else "mid:$g:$i") }
        if (chunks.isEmpty()) handler.post { onParagraphDone("end:$g:${p.chapter}:${p.paragraph}") }
    }

    private fun prepare(s: String): String =
        if (Speaker.natural(this)) try { Prosody.prepare(s, Speaker.stressMarks(this)) } catch (_: Exception) { s } else s

    /** Длинный абзац делим по предложениям: синтезатор не берёт слишком длинный текст. */
    private fun chunks(s: String): List<String> {
        val t = s.trim()
        if (t.isEmpty()) return emptyList()
        if (t.length <= MAX_CHUNK) return listOf(t)
        val out = ArrayList<String>()
        val cur = StringBuilder()
        for (sentence in t.split(Regex("(?<=[.!?…;])\\s+"))) {
            if (cur.length + sentence.length + 1 > MAX_CHUNK && cur.isNotEmpty()) { out += cur.toString(); cur.clear() }
            if (sentence.length > MAX_CHUNK) sentence.chunked(MAX_CHUNK).forEach { out += it } else cur.append(sentence).append(' ')
        }
        if (cur.isNotBlank()) out += cur.toString().trim()
        return out
    }

    private fun onParagraphDone(id: String) {
        val parts = id.split(':')
        if (parts.getOrNull(1)?.toIntOrNull() != generation || !reading) return
        val b = book ?: return
        val cur = pos ?: return
        val nxt = Books.next(b, cur)
        if (nxt == null) { pos = cur; finished(); return }
        pos = nxt
        savePos()
        if (sleepAt > 0 && System.currentTimeMillis() >= sleepAt) {
            sleepAt = 0
            pauseReading()
            stopSelfSoon()
            return
        }
        speakCurrent()
        refresh()
    }

    private fun finished() {
        val engine = tts
        reading = false
        savePos()
        engine?.speak("Книга закончилась.", TextToSpeech.QUEUE_FLUSH, null, "fin")
        refresh()
        stopSelfSoon()
    }

    private fun stopSelfSoon() = handler.postDelayed({ if (!reading) stopAll() }, 3000)

    private fun pauseReading() {
        generation++
        reading = false
        try { tts?.stop() } catch (_: Exception) {}
        savePos()
        refresh()
    }

    private fun stopAll() {
        generation++
        reading = false
        try { tts?.stop() } catch (_: Exception) {}
        savePos()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun savePos() {
        val p = pos ?: return
        if (bookId.isNotEmpty()) try { BookLibrary.setPos(this, bookId, p) } catch (_: Exception) {}
    }

    // ---------------------------------------------------------------- звук

    private fun requestFocus() {
        val req = focus ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setOnAudioFocusChangeListener({ change ->
                when (change) {
                    AudioManager.AUDIOFOCUS_LOSS -> { resumeOnFocus = false; pauseReading() }
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> if (reading) { resumeOnFocus = true; pauseReading() }
                    AudioManager.AUDIOFOCUS_GAIN -> if (resumeOnFocus && book != null && !reading) { resumeOnFocus = false; waited = 0; beginWhenQuiet() }
                }
            }, handler)
            .build().also { focus = it }
        try { audio.requestAudioFocus(req) } catch (_: Exception) {}
    }

    private fun abandonFocus() { focus?.let { try { audio.abandonAudioFocusRequest(it) } catch (_: Exception) {} } }

    // ---------------------------------------------------------------- уведомление

    private fun refresh() {
        notifyListener()
        FrendWidget.refresh(this)
        try { (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIFICATION_ID, build()) } catch (_: Exception) {}
    }

    private fun notifyListener() { val l = listener ?: return; handler.post { try { l() } catch (_: Exception) {} } }

    private fun enterForeground() {
        val n = build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        else startForeground(NOTIFICATION_ID, n)
    }

    private fun action(icon: Int, title: String, act: String): Notification.Action {
        val pi = PendingIntent.getService(this, act.hashCode(), Intent(this, BookReadService::class.java).setAction(act),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(this, icon), title, pi).build()
    }

    private fun build(): Notification {
        val b = book
        val p = pos
        val open = PendingIntent.getActivity(this, 0, Intent(this, ReaderActivity::class.java).putExtra(ReaderActivity.EXTRA_ID, bookId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val chapter = if (b != null && p != null) b.chapters.getOrNull(p.chapter)?.title.orEmpty() else ""
        val percent = if (b != null && p != null) "${Books.progress(b, p)}%" else ""
        val timer = if (sleepAt > 0) " · таймер ${((sleepAt - System.currentTimeMillis()) / 60_000 + 1).coerceAtLeast(1)} мин" else ""
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(b?.title ?: "Книга")
            .setContentText(listOf(chapter.take(60), percent).filter { it.isNotBlank() }.joinToString(" · ") + timer)
            .setContentIntent(open)
            .setOngoing(reading)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .addAction(if (reading) action(android.R.drawable.ic_media_pause, "Пауза", ACTION_PAUSE) else action(android.R.drawable.ic_media_play, "Читать", ACTION_RESUME))
            .addAction(action(android.R.drawable.ic_menu_close_clear_cancel, "Стоп", ACTION_STOP))
            .setStyle(Notification.MediaStyle().setShowActionsInCompactView(0, 1))
            .build()
    }
}

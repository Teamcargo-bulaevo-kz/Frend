package com.example.assistant

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Bundle
import android.provider.Settings
import android.speech.RecognizerIntent
import android.view.View
import android.widget.ArrayAdapter
import android.provider.OpenableColumns
import android.widget.Button
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.drawerlayout.widget.DrawerLayout
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(AppSettings.wrap(newBase))
    }

    private lateinit var repository: AssistantRepository
    private val uiScope = CoroutineScope(Dispatchers.Main)

    private lateinit var input: EditText
    private lateinit var sendButton: ImageButton
    private lateinit var micButton: ImageButton
    private lateinit var emptyState: View
    private lateinit var drawer: DrawerLayout
    private lateinit var chatTitle: TextView
    private lateinit var messageList: RecyclerView
    private lateinit var chatsListView: ListView
    private val adapter = MessageAdapter()
    private var chats: List<ChatInfo> = emptyList()
    private var busy = false

    private val voiceLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) {
            val results = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
            val recognized = results?.firstOrNull()
            if (!recognized.isNullOrBlank()) {
                sendPrompt(recognized, fromVoice = true)
            }
        }
    }

    private val diagnosticVoiceLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val recognized = if (result.resultCode == RESULT_OK) {
            result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
        } else null
        AlertDialog.Builder(this)
            .setTitle(if (!recognized.isNullOrBlank()) "Тест микрофона: УСПЕХ" else "Тест микрофона: НЕТ РЕЗУЛЬТАТА")
            .setMessage(
                if (!recognized.isNullOrBlank()) "Система распознала:\n\n«$recognized»\n\nЭто проверяет микрофон и системное распознавание, но не фоновый движок слова активации."
                else "Система не вернула распознанный текст. Проверь интернет, системный сервис распознавания речи и разрешение микрофона."
            )
            .setPositiveButton("ОК", null)
            .show()
    }

    private val wakePermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        findViewById<CompoundButton>(R.id.wakeCheck).isChecked = granted
        if (granted) {
            WakeWordService.setEnabled(this, true)
        } else {
            Toast.makeText(this, "Без доступа к микрофону слово активации не работает", Toast.LENGTH_SHORT).show()
        }
    }

    private val attachLauncher = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) attachFile(uri)
    }

    private val recordAudioPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            launchVoiceRecognition()
        } else {
            Toast.makeText(this, "Нужен доступ к микрофону для голосового ввода", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val savedTheme = getSharedPreferences("assistant_prefs", MODE_PRIVATE).getString("app_theme", "system")
        AppCompatDelegate.setDefaultNightMode(when (savedTheme) {
            "light" -> AppCompatDelegate.MODE_NIGHT_NO
            "dark" -> AppCompatDelegate.MODE_NIGHT_YES
            else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
        })
        setContentView(R.layout.activity_main)

        repository = AssistantRepository(applicationContext, ModelRouter.key(ModelRoutes.GROQ))
        ScheduledCommands.rescheduleAll(applicationContext)

        // При первом запуске разрешения спрашивает «Первая настройка», не здесь
        if (SetupActivity.done(this)) requestMediaPermissionIfNeeded()
        if (getSharedPreferences("assistant_prefs", MODE_PRIVATE).getBoolean("quick_access_enabled", true)) {
            AssistantService.start(this)
        }

        input = findViewById(R.id.inputField)
        sendButton = findViewById(R.id.sendButton)
        emptyState = findViewById(R.id.emptyState)
        micButton = findViewById(R.id.micButton)
        drawer = findViewById(R.id.drawer)
        chatTitle = findViewById(R.id.chatTitle)
        messageList = findViewById(R.id.messageList)
        chatsListView = findViewById(R.id.chatsListView)

        messageList.layoutManager = LinearLayoutManager(this).apply { stackFromEnd = true }
        messageList.adapter = adapter
        adapter.onRate = { m, r ->
            kotlin.concurrent.thread {
                val e = try { Experience.feedback(applicationContext, r, messageAt = m.timestamp) } catch (_: Exception) { null }
                runOnUiThread {
                    android.widget.Toast.makeText(this, when {
                        e == null -> "Оценка учтена"
                        r > 0 -> "Запомнил: «${e.prompt.take(40)}» — правильно"
                        else -> "Запомнил: «${e.prompt.take(40)}» — не то. Дважды не повторю"
                    }, android.widget.Toast.LENGTH_SHORT).show()
                }
            }
        }

        adapter.onLongPress = { m -> showMessageMenu(m) }
        adapter.onMeta = { m -> showWhy(m) }
        adapter.onChip = { p ->
            if (p.startsWith(AnswerMeta.ACCESS_PREFIX)) startActivity(AccessActivity.intent(this, p.removePrefix(AnswerMeta.ACCESS_PREFIX)))
            else if (p.startsWith(AnswerMeta.TOPIC_PREFIX)) startActivity(TopicsActivity.intent(this, Topics.find(Topics.all(this), p.removePrefix(AnswerMeta.TOPIC_PREFIX))?.id))
            else if (p.startsWith(AnswerCache.FRESH_PREFIX)) { if (!busy) { AnswerCache.skipNext = true; sendPrompt(p.removePrefix(AnswerCache.FRESH_PREFIX)) } }
            else if (!busy) sendPrompt(p)
        }
        setupSearch()
        setupScrollDown()
        findViewById<TextView>(R.id.editCancel).setOnClickListener { cancelEdit() }

        val settingsPrefs = getSharedPreferences("assistant_prefs", MODE_PRIVATE)
        findViewById<ImageButton>(R.id.attachButton).apply {
            visibility = if (settingsPrefs.getBoolean("attachments_enabled", true)) View.VISIBLE else View.GONE
            setOnClickListener { attachLauncher.launch("*/*") }
        }
        micButton.visibility = if (settingsPrefs.getBoolean("voice_input_enabled", true)) View.VISIBLE else View.GONE
        findViewById<android.widget.LinearLayout>(R.id.suggestions).visibility =
            if (settingsPrefs.getBoolean("suggestions_enabled", true)) View.VISIBLE else View.GONE
        findViewById<TextView>(R.id.allSettings).setOnClickListener {
            drawer.closeDrawers()
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        val speakCheck = findViewById<CompoundButton>(R.id.speakCheck)
        speakCheck.isChecked = Speaker.enabled(this)
        speakCheck.setOnCheckedChangeListener { _, checked -> Speaker.setEnabled(this, checked) }

        val wakeCheck = findViewById<CompoundButton>(R.id.wakeCheck)
        wakeCheck.isChecked = WakeWordService.enabled(this) && WakeWordService.hasMicPermission(this)
        wakeCheck.setOnCheckedChangeListener { button, checked ->
            if (!button.isPressed) return@setOnCheckedChangeListener
            if (!checked) {
                WakeWordService.setEnabled(this, false)
            } else if (WakeWordService.hasMicPermission(this)) {
                WakeWordService.setEnabled(this, true)
            } else {
                wakePermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
        }

        findViewById<Button>(R.id.testWakeButton).setOnClickListener {
            Toast.makeText(this, "Кнопка нажата: запускаю тест фонового движка", Toast.LENGTH_LONG).show()
            AlertDialog.Builder(this)
                .setTitle("Проверка фонового движка")
                .setMessage("Сейчас запускается локальное распознавание Sherpa-ONNX. Первая загрузка модели может занять несколько минут. Если системное уведомление не появится, сервис не стартовал.")
                .setPositiveButton("Запустить") { _, _ ->
                    if (WakeWordService.hasMicPermission(this)) {
                        WakeWordService.test(this)
                    } else {
                        wakePermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    }
                }
                .setNegativeButton("Отмена", null)
                .show()
        }

        findViewById<Button>(R.id.testSystemSpeechButton).setOnClickListener {
            if (!WakeWordService.hasMicPermission(this)) {
                wakePermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            } else {
                val intent = VoiceInput.intent(context = this)
                // Освобождаем микрофон для системного (Google) распознавания.
                WakeWordService.pauseForSystemVoiceInput(this)
                try {
                    diagnosticVoiceLauncher.launch(intent)
                } catch (e: Exception) {
                    WakeWordService.start(this)
                    AlertDialog.Builder(this)
                        .setTitle("Не удалось запустить тест")
                        .setMessage("${e.javaClass.simpleName}: ${e.message ?: "без подробностей"}")
                        .setPositiveButton("ОК", null)
                        .show()
                }
            }
        }

        findViewById<TextView>(R.id.appVersion).apply {
            text = "V${BuildConfig.VERSION_NAME}"
            setOnLongClickListener { Toast.makeText(this@MainActivity, "Сборка: ${BuildConfig.BUILD_TAG}", Toast.LENGTH_LONG).show(); true }
        }

        WakeWordService.applyPhrase(this)
        findViewById<TextView>(R.id.privacySettings).setOnClickListener {
            drawer.closeDrawers()
            showPrivacySettings()
        }
        findViewById<TextView>(R.id.wakeSettings).setOnClickListener {
            drawer.closeDrawers()
            showWakeSettings()
        }
        findViewById<TextView>(R.id.voiceSettings).setOnClickListener {
            drawer.closeDrawers()
            showVoiceSettings()
        }

        findViewById<ImageButton>(R.id.menuButton).setOnClickListener {
            refreshChatList()
            drawer.openDrawer(androidx.core.view.GravityCompat.START)
        }
        findViewById<ImageButton>(R.id.newChatButton).setOnClickListener { startNewChat() }
        findViewById<ImageButton>(R.id.hubButton).setOnClickListener { startActivity(Intent(this, HubActivity::class.java)) }
        findViewById<TextView>(R.id.hubDrawer).setOnClickListener {
            drawer.closeDrawers()
            startActivity(Intent(this, HubActivity::class.java))
        }
        findViewById<TextView>(R.id.modesDrawer).setOnClickListener {
            drawer.closeDrawers()
            ModePicker.show(this) { refreshModePill(); applyLook() }
        }
        findViewById<TextView>(R.id.accessDrawer).setOnClickListener {
            drawer.closeDrawers()
            startActivity(AccessActivity.intent(this))
        }
        findViewById<Button>(R.id.newChatDrawerButton).setOnClickListener { startNewChat() }

        chatsListView.setOnItemClickListener { _, _, position, _ ->
            if (blockedWhileBusy()) return@setOnItemClickListener
            ChatHistory.select(applicationContext, chats[position].id)
            drawer.closeDrawers()
            showCurrentChat()
        }
        chatsListView.setOnItemLongClickListener { _, _, position, _ ->
            confirmDelete(chats[position])
            true
        }

        sendButton.setOnClickListener {
            val prompt = input.text.toString().trim()
            if (prompt.isEmpty()) return@setOnClickListener
            val edit = editingTs
            if (edit != null) { cancelEdit(keepText = true); sendPrompt(prompt, editTs = edit) } else sendPrompt(prompt)
        }

        // Долгое нажатие: разговор голосом без кнопок, ассистента можно перебивать
        micButton.setOnLongClickListener {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                Speaker.stop()
                WakeWordService.startDialog(this)
                Toast.makeText(this, "Разговор: говори, можно перебивать. «Хватит» — закончить", Toast.LENGTH_LONG).show()
            } else {
                recordAudioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
            true
        }
        micButton.setOnClickListener {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                launchVoiceRecognition()
            } else {
                recordAudioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
        }
    }

    companion object {
        /** Чат на экране: «что на экране» тогда честно подсказывает, как спросить про другое приложение. */
        @Volatile var visible = false
        /** Из уведомления «Пора: …» — выполнить запланированное, ждавшее разблокировки. */
        const val EXTRA_RUN_WAITING = "run_waiting"
        /** Из меню: вставить текст в поле ввода (например «Объясни на доске: »). */
        const val EXTRA_PREFILL = "prefill"
        /** Из меню, заметок и навыков: сразу выполнить команду. */
        const val EXTRA_RUN = "run_command"
        /** Открыть панель режимов (питание, мозг, глубина). */
        const val EXTRA_MODES = "open_modes"
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
    }

    /** Действия, пришедшие из уведомлений и меню. */
    private fun handleExtras(intent: Intent?) {
        intent ?: return
        if (intent.getBooleanExtra(EXTRA_RUN_WAITING, false)) {
            intent.removeExtra(EXTRA_RUN_WAITING)
            ScheduledCommands.runWaiting(applicationContext)
        }
        intent.getStringExtra(EXTRA_PREFILL)?.let { text ->
            intent.removeExtra(EXTRA_PREFILL)
            if (::input.isInitialized) { input.setText(text); input.setSelection(text.length); input.requestFocus()
                (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).showSoftInput(input, 0) }
        }
        if (intent.getBooleanExtra(EXTRA_MODES, false)) {
            intent.removeExtra(EXTRA_MODES)
            window.decorView.post { ModePicker.show(this) { refreshModePill() } }
        }
        intent.getStringExtra(EXTRA_RUN)?.let { cmd ->
            intent.removeExtra(EXTRA_RUN)
            if (::input.isInitialized && cmd.isNotBlank()) input.post { sendPrompt(cmd) }
        }
    }

    override fun onPause() {
        visible = false
        nowHandler.removeCallbacks(nowTick)
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        visible = true
        applyLook()
        refreshModePill()
        // Падение в прошлый раз, первая настройка, проверка после обновления
        ChatStartup.run(this, uiScope)
        nowHandler.removeCallbacks(nowTick)
        nowHandler.post(nowTick)
        handleExtras(intent)
        if (!::input.isInitialized) return
        val prefs = getSharedPreferences("assistant_prefs", MODE_PRIVATE)
        findViewById<ImageButton>(R.id.attachButton).visibility =
            if (prefs.getBoolean("attachments_enabled", true)) View.VISIBLE else View.GONE
        micButton.visibility = if (prefs.getBoolean("voice_input_enabled", true)) View.VISIBLE else View.GONE
        findViewById<android.widget.LinearLayout>(R.id.suggestions).visibility =
            if (prefs.getBoolean("suggestions_enabled", true)) View.VISIBLE else View.GONE
    }

    override fun onStop() {
        ChatHistory.onChanged = null
        super.onStop()
    }

    override fun onStart() {
        super.onStart()
        // Чат читаем заново: за время, пока приложение было свёрнуто, могли прийти голосовые команды из шторки
        showCurrentChat()
        // Реплики голосового диалога появляются в чате сразу
        ChatHistory.onChanged = { runOnUiThread { if (!isFinishing) showCurrentChat() } }
        WakeWordService.start(this)
        uiScope.launch(Dispatchers.IO) {
            // Музыка, которую система ещё не знает (скачанное, из мессенджеров), добавляется в медиатеку
            MusicIndexer.scanNewFiles(applicationContext)
            // Понималка тихо дообучается раз в 5 дней (нужен интернет)
            if (OfflineBrain.trainDue(applicationContext)) try {
                OfflineBrain.train(applicationContext, GroqClient(ModelRouter.key(ModelRoutes.GROQ), applicationContext))
            } catch (_: Exception) {}
            // Новые файлы в общей папке Assistant/Входящие: сообщаем в чате
            val fresh = SharedFolder.takeNewFiles(applicationContext)
            if (fresh.isNotEmpty()) {
                val names = fresh.take(8).joinToString("\n") { "• ${it.name}" }
                val more = if (fresh.size > 8) "\n… и ещё ${fresh.size - 8}" else ""
                ChatHistory.append(
                    applicationContext, "assistant",
                    "Новые файлы во Входящих:\n$names$more\nСкажи, что с ними сделать (прочитать, найти, посчитать)."
                )
                launch(Dispatchers.Main) { showCurrentChat() }
            }
        }
    }

    // ---------------------------------------------------------------- чаты

    private fun showCurrentChat() {
        val context = applicationContext
        chatTitle.text = ChatHistory.currentTitle(context)
        val history = ChatHistory.load(context)
        adapter.setAll(history)
        updateEmptyState()
        scrollToEnd()
    }

    private fun refreshChatList() {
        chats = ChatHistory.list(applicationContext)
        val current = ChatHistory.currentId(applicationContext)
        chatsListView.adapter = object : ArrayAdapter<ChatInfo>(this, R.layout.item_chat, R.id.chatTitleItem, chats) {
            override fun getView(position: Int, convertView: View?, parent: android.view.ViewGroup): View {
                val view = super.getView(position, convertView, parent)
                val item = chats[position]
                (view as TextView).apply {
                    text = item.title
                    setBackgroundColor(if (item.id == current) ContextCompat.getColor(context, R.color.chat_selected) else 0x00000000)
                }
                return view
            }
        }
    }

    private fun startNewChat() {
        if (blockedWhileBusy()) return
        ChatHistory.create(applicationContext)
        drawer.closeDrawers()
        showCurrentChat()
    }

    private fun confirmDelete(chat: ChatInfo) {
        AlertDialog.Builder(this)
            .setTitle("Удалить чат?")
            .setMessage("«${chat.title}» удалится вместе со всей перепиской.")
            .setPositiveButton("Удалить") { _, _ ->
                val wasCurrent = chat.id == ChatHistory.currentId(applicationContext)
                if (wasCurrent && blockedWhileBusy()) return@setPositiveButton
                ChatHistory.delete(applicationContext, chat.id)
                refreshChatList()
                if (wasCurrent) showCurrentChat()
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    /** Пока ассистент отвечает, чат не переключаем: ответ должен попасть в тот же чат. */
    private fun blockedWhileBusy(): Boolean {
        if (busy) Toast.makeText(this, "Подожди ответа ассистента", Toast.LENGTH_SHORT).show()
        return busy
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when {
            drawer.isDrawerOpen(androidx.core.view.GravityCompat.START) -> drawer.closeDrawers()
            editingTs != null -> cancelEdit()
            findViewById<View>(R.id.searchBar).visibility == View.VISIBLE -> closeSearch()
            else -> super.onBackPressed()
        }
    }

    // ---------------------------------------------------------------- действия с сообщениями

    /** Время сообщения, которое сейчас правим; null — обычный ввод. */
    private var editingTs: Long? = null

    private fun showMessageMenu(m: ChatMessage) {
        val mine = m.role == "user"
        val plain = VisualSpec.plain(m.text)
        val actions = ArrayList<Pair<String, () -> Unit>>()
        if (mine) {
            actions += "✏️  Изменить" to { startEdit(m) }
            actions += "🔁  Повторить запрос" to { if (!busy) sendPrompt(m.text) }
        } else {
            actions += "🔄  Ответить заново" to { regenerate(m) }
            actions += "🔊  Озвучить" to { Speaker.speak(applicationContext, plain) }
            if (m.meta.isNotBlank()) actions += "🧠  Почему так?" to { showWhy(m) }
        }
        actions += "📋  Копировать" to {
            (getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager).setPrimaryClip(android.content.ClipData.newPlainText("Assistant", m.text))
            Toast.makeText(this, "Скопировано", Toast.LENGTH_SHORT).show()
        }
        actions += "🔤  Выделить текст" to { showSelectable(plain) }
        actions += "📤  Поделиться" to {
            try { startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, plain), "Поделиться")) } catch (_: Exception) {}
        }
        actions += "🗑  Удалить" to { confirmDeleteMessage(m) }

        val sheet = com.google.android.material.bottomsheet.BottomSheetDialog(this)
        val dp = resources.displayMetrics.density
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(0, (8 * dp).toInt(), 0, (16 * dp).toInt())
            setBackgroundColor(ContextCompat.getColor(this@MainActivity, R.color.chat_surface))
        }
        box.addView(TextView(this).apply {
            text = plain.replace('\n', ' ').take(120)
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            textSize = 13f
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.chat_text_dim))
            setPadding((20 * dp).toInt(), (8 * dp).toInt(), (20 * dp).toInt(), (10 * dp).toInt())
        })
        actions.forEach { (label, act) ->
            box.addView(TextView(this).apply {
                text = label
                textSize = 16f
                setTextColor(ContextCompat.getColor(this@MainActivity, if (label.contains("Удалить")) android.R.color.holo_red_light else R.color.chat_text))
                setPadding((20 * dp).toInt(), (13 * dp).toInt(), (20 * dp).toInt(), (13 * dp).toInt())
                val tv = android.util.TypedValue(); theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true); setBackgroundResource(tv.resourceId)
                setOnClickListener { sheet.dismiss(); act() }
            })
        }
        sheet.setContentView(box)
        sheet.show()
    }

    private fun showSelectable(text: String) {
        val dp = resources.displayMetrics.density
        val tv = TextView(this).apply {
            this.text = text; setTextIsSelectable(true); textSize = 16f
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.chat_text))
            setPadding((20 * dp).toInt(), (12 * dp).toInt(), (20 * dp).toInt(), (12 * dp).toInt())
        }
        AlertDialog.Builder(this).setTitle("Выдели нужное").setView(android.widget.ScrollView(this).apply { addView(tv) })
            .setPositiveButton("Готово", null).show()
    }

    private fun showWhy(m: ChatMessage) {
        val meta = AnswerMeta.parse(m.meta) ?: return
        val last = adapter.messages().lastOrNull()?.timestamp == m.timestamp
        val b = AlertDialog.Builder(this).setTitle("Как я понял").setMessage(AnswerMeta.details(meta)).setPositiveButton("Понятно", null)
        if (last) b.setNeutralButton("Не то") { _, _ -> if (!busy) sendPrompt("не то") }
        b.show()
    }

    private fun confirmDeleteMessage(m: ChatMessage) {
        AlertDialog.Builder(this).setTitle("Удалить сообщение?")
            .setMessage(VisualSpec.plain(m.text).take(160))
            .setPositiveButton("Удалить") { _, _ ->
                if (busy) { Toast.makeText(this, "Подожди ответа ассистента", Toast.LENGTH_SHORT).show(); return@setPositiveButton }
                ChatHistory.deleteMessage(applicationContext, ChatHistory.currentId(applicationContext), m.timestamp)
                adapter.remove(m.timestamp)
                updateEmptyState()
            }
            .setNegativeButton("Отмена", null).show()
    }

    private fun startEdit(m: ChatMessage) {
        if (busy) { Toast.makeText(this, "Подожди ответа ассистента", Toast.LENGTH_SHORT).show(); return }
        editingTs = m.timestamp
        findViewById<TextView>(R.id.editBannerText).text = m.text
        findViewById<View>(R.id.editBanner).visibility = View.VISIBLE
        input.setText(m.text)
        input.setSelection(input.text.length)
        input.requestFocus()
        (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).showSoftInput(input, 0)
    }

    private fun cancelEdit(keepText: Boolean = false) {
        editingTs = null
        findViewById<View>(R.id.editBanner).visibility = View.GONE
        if (!keepText) input.setText("")
    }

    /** «Ответить заново»: убираем ответ (и то, что после) и задаём тот же вопрос. */
    private fun regenerate(m: ChatMessage) {
        if (busy) return
        val list = ChatHistory.load(applicationContext)
        val after = ChatHistory.countAfter(list, m.timestamp)
        val go = { sendPrompt("", regenerateTs = m.timestamp) }
        if (after > 0) AlertDialog.Builder(this).setTitle("Ответить заново?")
            .setMessage("Сообщения после этого ответа ($after) уберутся.")
            .setPositiveButton("Да") { _, _ -> go() }.setNegativeButton("Отмена", null).show()
        else go()
    }

    // ---------------------------------------------------------------- поиск и прокрутка

    private var searchHits: List<Long> = emptyList()
    private var searchPos = 0

    private fun setupSearch() {
        val bar = findViewById<View>(R.id.searchBar)
        val field = findViewById<EditText>(R.id.searchField)
        val count = findViewById<TextView>(R.id.searchCount)
        fun go(delta: Int) {
            if (searchHits.isEmpty()) { count.text = if (field.text.isBlank()) "" else "0"; return }
            searchPos = (searchPos + delta + searchHits.size) % searchHits.size
            count.text = "${searchPos + 1}/${searchHits.size}"
            val pos = adapter.positionOf(searchHits[searchPos])
            if (pos >= 0) (messageList.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(pos, (80 * resources.displayMetrics.density).toInt())
        }
        findViewById<ImageButton>(R.id.searchButton).setOnClickListener {
            if (bar.visibility == View.VISIBLE) { closeSearch(); return@setOnClickListener }
            bar.visibility = View.VISIBLE
            field.requestFocus()
            (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).showSoftInput(field, 0)
        }
        field.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                val q = s?.toString()?.trim().orEmpty()
                adapter.highlight = if (q.length >= 2) q else ""
                searchHits = if (q.length < 2) emptyList() else adapter.messages().filter { ChatRows.matches(VisualSpec.plain(it.text), q).isNotEmpty() }.map { it.timestamp }
                searchPos = searchHits.size  // первый шаг — к последнему совпадению
                go(-1)
            }
        })
        findViewById<TextView>(R.id.searchUp).setOnClickListener { go(-1) }
        findViewById<TextView>(R.id.searchDown).setOnClickListener { go(1) }
        findViewById<TextView>(R.id.searchClose).setOnClickListener { closeSearch() }
    }

    private fun closeSearch() {
        findViewById<EditText>(R.id.searchField).setText("")
        findViewById<View>(R.id.searchBar).visibility = View.GONE
        adapter.highlight = ""
        (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).hideSoftInputFromWindow(input.windowToken, 0)
    }

    private var unseen = 0

    private fun setupScrollDown() {
        val btn = findViewById<TextView>(R.id.scrollDownButton)
        btn.setOnClickListener { unseen = 0; scrollToEnd() }
        messageList.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                val atEnd = !rv.canScrollVertically(1)
                if (atEnd) unseen = 0
                btn.text = if (unseen > 0) "↓ $unseen" else "↓"
                btn.visibility = if (atEnd) View.GONE else View.VISIBLE
            }
        })
    }

    /** Новое сообщение: если лента прокручена вверх — не дёргаем, а считаем на кнопке «вниз». */
    private fun addAndFollow(m: ChatMessage, force: Boolean = false) {
        val atEnd = !messageList.canScrollVertically(1)
        adapter.add(m)
        if (atEnd || force) scrollToEnd() else {
            unseen++
            findViewById<TextView>(R.id.scrollDownButton).apply { text = "↓ $unseen"; visibility = View.VISIBLE }
        }
    }

    private fun scrollToEnd() {
        messageList.post { if (adapter.itemCount > 0) messageList.scrollToPosition(adapter.itemCount - 1) }
    }

    private fun updateEmptyState() {
        val empty = adapter.itemCount == 0
        val wasVisible = emptyState.visibility == View.VISIBLE
        emptyState.visibility = if (empty) View.VISIBLE else View.GONE
        // Пустой чат открыли заново (новый чат, очистка) — свежее приветствие под текущее время
        if (empty && !wasVisible) buildSuggestions()
    }

    private var liveChip: TextView? = null

    /** Быстрые кнопки над полем ввода: перевести экран, спросить про экран, живой экран. */
    private fun buildQuickBar() {
        val bar = findViewById<android.widget.LinearLayout>(R.id.quickBar) ?: return
        bar.removeAllViews()
        val scroll = findViewById<View>(R.id.quickBarScroll)
        val on = getSharedPreferences("assistant_prefs", MODE_PRIVATE).getBoolean("quick_bar_enabled", true)
        scroll.visibility = if (on) View.VISIBLE else View.GONE
        if (!on) return
        val dp = resources.displayMetrics.density
        fun chip(text: String, action: () -> Unit) = TextView(this).apply {
            this.text = text
            textSize = 13.5f
            setTextColor(ContextCompat.getColor(context, R.color.chat_text))
            setBackgroundResource(R.drawable.chip_bg)
            setPadding((14 * dp).toInt(), (7 * dp).toInt(), (14 * dp).toInt(), (7 * dp).toInt())
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = (8 * dp).toInt(); topMargin = (4 * dp).toInt() }
            setOnClickListener { action() }
        }
        // Чат сворачивается, и действие выполняется над приложением, которое было под ним
        bar.addView(chip("Aあ  Перевести экран") { moveTaskToBack(true); ScreenQuick.translate(this, 900L) })
        bar.addView(chip("?  Что на экране") { moveTaskToBack(true); ScreenQuick.ask(this, 900L) })
        // Простой вид: только самое частое (диалог, что на экране, перевод); остальное в Меню
        val simple = simpleUi()
        liveChip = chip(liveLabel()) { ScreenQuick.toggleLive(this); liveChip?.text = liveLabel() }
        if (!simple) bar.addView(liveChip)
        // Третья: управление экраном — вкл/выкл; включили — чат сворачивается, говори задание
        var agentChip: TextView? = null
        agentChip = chip(agentLabel()) {
            val on = ScreenAgent.toggle(this)
            agentChip?.text = agentLabel()
            Toast.makeText(this, if (on) "Говори, что сделать на экране" else "Управление экраном выключено", Toast.LENGTH_SHORT).show()
            if (on && AssistantAccessibilityService.instance != null) moveTaskToBack(true)
        }
        if (!simple || ScreenAgent.mode(this)) bar.addView(agentChip)
        var dialogChip: TextView? = null
        dialogChip = chip(dialogLabel()) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                recordAudioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO); return@chip
            }
            val on = WakeWordService.toggleSticky(this)
            Speaker.stop()
            dialogChip?.text = if (on) "🎙  Диалог: вкл" else "🎙  Диалог"
            Toast.makeText(this, if (on) "Слушаю постоянно — говори. «Хватит» или кнопка — закончить" else "Диалог закончен", Toast.LENGTH_SHORT).show()
        }
        bar.addView(dialogChip, 0)
        if (!simple) bar.addView(chip("⏰  Запланировано") { startActivity(Intent(this, HubActivity::class.java).putExtra(HubActivity.EXTRA_SCHEDULED, true)) })
    }

    /** Упали в прошлый раз: коротко сказать, что случилось, и дать скопировать отчёт для исправления. */
    private fun simpleUi() = getSharedPreferences("assistant_prefs", MODE_PRIVATE).getBoolean("simple_ui", true)

    /** Применить вид чата (простой или подробный) без перезапуска. */
    private fun applyLook() {
        adapter.simple = simpleUi()
        findViewById<TextView>(R.id.appVersion)?.visibility = if (simpleUi()) View.GONE else View.VISIBLE
        buildQuickBar()
    }

    // ---------------------------------------------------------------- что идёт сейчас: песня или книга

    private val nowHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val nowTick = object : Runnable {
        override fun run() { refreshNowBar(); if (visible) nowHandler.postDelayed(this, 1500L) }
    }
    private var nowBookId = ""
    private var nowBookTitle = ""

    /** Полоска над вводом: что играет или читается, пауза и «дальше»; нажатие открывает плеер или читалку. */
    private fun refreshNowBar() {
        val bar = findViewById<View>(R.id.nowBar) ?: return
        val text = findViewById<TextView>(R.id.nowText)
        val play = findViewById<TextView>(R.id.nowPlay)
        val next = findViewById<TextView>(R.id.nowNext)
        val track = if (MusicService.instance != null) PlayerState.track else null
        fun later() = nowHandler.postDelayed({ refreshNowBar() }, 350L)
        when {
            track != null -> {
                bar.visibility = View.VISIBLE
                val who = track.artist.takeIf { it.isNotBlank() && !it.equals("<unknown>", true) }
                text.text = "🎵  " + (if (who != null) "$who · ${track.title}" else track.title) + (PlayerState.wave?.let { " · ${it.title()}" } ?: "")
                play.text = if (PlayerState.playing) "⏸" else "▶"
                play.contentDescription = if (PlayerState.playing) "Пауза" else "Играть"
                play.setOnClickListener { MusicService.instance?.togglePlay(); later() }
                next.visibility = View.VISIBLE
                next.setOnClickListener { MusicService.instance?.skipNext(); later() }
                bar.setOnClickListener { startActivity(Intent(this, PlayerActivity::class.java)) }
            }
            BookReadService.active -> {
                bar.visibility = View.VISIBLE
                val id = BookReadService.bookId
                if (id != nowBookId) { nowBookId = id; nowBookTitle = try { BookLibrary.entry(this, id)?.title.orEmpty() } catch (_: Exception) { "" } }
                text.text = "📖  " + nowBookTitle.ifBlank { "Книга" } + if (BookReadService.reading) " · читаю" else " · пауза"
                play.text = if (BookReadService.reading) "⏸" else "▶"
                play.contentDescription = if (BookReadService.reading) "Пауза" else "Читать"
                play.setOnClickListener { if (BookReadService.reading) BookReadService.pause(this) else BookReadService.resume(this); later() }
                next.visibility = View.GONE
                bar.setOnClickListener { startActivity(Intent(this, ReaderActivity::class.java).putExtra(ReaderActivity.EXTRA_ID, id)) }
            }
            else -> bar.visibility = View.GONE
        }
    }

    /** Кнопка режимов под полем ввода: питание, мозг, глубина ответа. Нажатие — панель выбора снизу. */
    private fun refreshModePill() {
        val pill = findViewById<TextView>(R.id.modePill) ?: return
        pill.text = ModePicker.pill(this)
        pill.setOnClickListener { ModePicker.show(this) { pill.text = ModePicker.pill(this); applyLook() } }
    }

    private fun dialogLabel() = if (WakeWordService.stickyDialog(this)) "🎙  Диалог: вкл" else "🎙  Диалог"

    private fun agentLabel() = if (ScreenAgent.mode(this)) "🤖  Управление: вкл" else "🤖  Управление экраном"

    private fun liveLabel() = if (ScreenAssist.live(this)) "◉  Живой экран: вкл" else "○  Живой экран: выкл"

    /** Подсказки для пустого чата: нажал — отправилось. */
    /** Пустой чат: приветствие по времени суток и подсказки (свои привычки, частые просьбы, примеры). */
    private fun buildSuggestions() {
        val box = findViewById<android.widget.LinearLayout>(R.id.suggestions)
        val cal = java.util.Calendar.getInstance()
        val hour = cal.get(java.util.Calendar.HOUR_OF_DAY)
        val minute = hour * 60 + cal.get(java.util.Calendar.MINUTE)
        findViewById<TextView>(R.id.emptyTitle)?.text = Welcome.greeting(hour)
        uiScope.launch {
            val (habits, frequent) = withContext(Dispatchers.IO) {
                try {
                    val h = Experience.savedHabits(applicationContext).map { it.prompt to it.minuteOfDay }
                    val f = Experience.episodes(applicationContext).takeLast(1500)
                        .filter { it.ok && it.reward >= 0 && it.route !in setOf("guess", "explain", "feedback", "observed", "schedule") }.map { it.prompt }
                    h to f
                } catch (_: Exception) { emptyList<Pair<String, Int>>() to emptyList<String>() }
            }
            val list = Welcome.suggestions(minute, habits, frequent)
            val personal = list.isNotEmpty() && list.first() !in Welcome.defaults(hour)
            findViewById<TextView>(R.id.emptySubtitle)?.text = Welcome.subtitle(hour, personal)
            box.removeAllViews()
            val dp = resources.displayMetrics.density
            // Не хватает доступов для основного: первой кнопкой, чтобы не гадать, почему что-то не работает
            val missing = withContext(Dispatchers.Default) { try { Access.items.filter { it.main && !AccessCheck.granted(applicationContext, it.id) } } catch (_: Exception) { emptyList() } }
            if (missing.isNotEmpty()) box.addView(TextView(this@MainActivity).apply {
                text = "🔐  Выдать доступы: " + missing.take(3).joinToString(", ") { it.title.lowercase() } + if (missing.size > 3) " и ещё ${missing.size - 3}" else ""
                textSize = 14.5f
                setTextColor(ContextCompat.getColor(context, R.color.chat_accent))
                setBackgroundResource(R.drawable.chip_bg)
                setPadding((18 * dp).toInt(), (10 * dp).toInt(), (18 * dp).toInt(), (10 * dp).toInt())
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = (8 * dp).toInt(); gravity = android.view.Gravity.CENTER_HORIZONTAL }
                setOnClickListener { startActivity(AccessActivity.intent(this@MainActivity)) }
            })
            list.forEachIndexed { i, text ->
                box.addView(TextView(this@MainActivity).apply {
                    this.text = text
                    textSize = 15f
                    setTextColor(ContextCompat.getColor(context, R.color.chat_text))
                    setBackgroundResource(R.drawable.chip_bg)
                    setPadding((18 * dp).toInt(), (10 * dp).toInt(), (18 * dp).toInt(), (10 * dp).toInt())
                    layoutParams = android.widget.LinearLayout.LayoutParams(
                        android.view.ViewGroup.LayoutParams.WRAP_CONTENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = (8 * dp).toInt(); gravity = android.view.Gravity.CENTER_HORIZONTAL }
                    setOnClickListener { sendPrompt(text) }
                    // Мягкое появление по очереди
                    alpha = 0f; translationY = 12 * dp
                    animate().alpha(1f).translationY(0f).setStartDelay(40L * i).setDuration(220).start()
                })
            }
        }
    }

    /** Что ассистент может видеть: у каждого пункта своё разрешение, всё выключено по умолчанию. */
    private fun showPrivacySettings() {
        val screenOn = Privacy.screenAllowed(this)
        val usageOn = DeviceStatus.hasUsageAccess(this)
        val labels = arrayOf(
            "Чтение экрана: ${if (screenOn) "ВКЛЮЧЕНО" else "выключено"} (нажми, чтобы сменить)",
            "История использования приложений: ${if (usageOn) "разрешено" else "не разрешено"} (открыть настройки)",
            "Служба специальных возможностей (нужна для чтения экрана и плиток шторки)",
            "Shizuku (процессы и память по приложениям): скоро"
        )
        AlertDialog.Builder(this)
            .setTitle("Что ассистент может видеть")
            .setItems(labels) { dialog, which ->
                when (which) {
                    0 -> {
                        Privacy.setScreenAllowed(this, !screenOn)
                        Toast.makeText(
                            this,
                            if (!screenOn) "Чтение экрана включено: читаю только когда просишь, текст уходит в ИИ для ответа, пароли не читаются" else "Чтение экрана выключено",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    1 -> try { startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)) } catch (e: Exception) {
                        Toast.makeText(this, "Открой Настройки → Приложения → Специальный доступ → История использования", Toast.LENGTH_LONG).show()
                    }
                    2 -> try { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) } catch (e: Exception) {
                        Toast.makeText(this, "Открой Настройки → Специальные возможности", Toast.LENGTH_LONG).show()
                    }
                    else -> Toast.makeText(this, "Shizuku подключим позже, всё уже подготовлено", Toast.LENGTH_SHORT).show()
                }
                dialog.dismiss()
            }
            .setNegativeButton("Закрыть", null)
            .show()
    }

    /** Слово активации и быстрый переход к настройке батареи. */
    private fun showWakeSettings() {
        val field = EditText(this).apply {
            setText(WakeWordService.phraseTitle(this@MainActivity))
            setSingleLine()
            setPadding(48, 32, 48, 16)
        }
        AlertDialog.Builder(this)
            .setTitle("Слово активации")
            .setMessage(
                "Слово, на которое отзывается ассистент (не короче 4 букв). Лучше длинное и необычное: так меньше ложных срабатываний.\n\n" +
                    "Чтобы слушание не отключалось само, разреши приложению работать без ограничений батареи " +
                    "(на Xiaomi ещё включи «Автозапуск»)."
            )
            .setView(field)
            .setPositiveButton("Сохранить") { _, _ ->
                WakeWordService.setPhrase(this, field.text.toString())
                Toast.makeText(this, "Слово: ${WakeWordService.phraseTitle(this)}", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("Батарея") { _, _ ->
                try {
                    startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                } catch (e: Exception) {
                    startActivity(Intent(Settings.ACTION_SETTINGS))
                }
            }
            .setNegativeButton("Закрыть", null)
            .show()
    }

    /** Окно выбора голоса и скорости озвучки. */
    /** Голос: скорость и тон ползунками, естественная речь (ё, паузы, сокращения), ударения, пересказ, выбор голоса. */
    private fun showVoiceSettings() {
        Speaker.voices(applicationContext) { voices ->
            runOnUiThread {
                val d = resources.displayMetrics.density
                fun px(v: Int) = (v * d).toInt()
                val box = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.VERTICAL; setPadding(px(20), px(8), px(20), 0) }
                fun caption(t: String) = TextView(this).apply { text = t; textSize = 14f; setTextColor(ContextCompat.getColor(context, R.color.chat_text)); setPadding(0, px(10), 0, 0) }
                fun hint(t: String) = TextView(this).apply { text = t; textSize = 12.5f; setTextColor(ContextCompat.getColor(context, R.color.chat_text_dim)) }
                fun slider(min: Float, max: Float, value: Float, onStop: (Float) -> Unit) = android.widget.SeekBar(this).apply {
                    this.max = 100; progress = (((value - min) / (max - min)) * 100).toInt().coerceIn(0, 100)
                    setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                        override fun onProgressChanged(sb: android.widget.SeekBar?, p: Int, fromUser: Boolean) {}
                        override fun onStartTrackingTouch(sb: android.widget.SeekBar?) {}
                        override fun onStopTrackingTouch(sb: android.widget.SeekBar?) { onStop(min + (max - min) * progress / 100f) }
                    })
                }
                fun switch(t: String, on: Boolean, change: (Boolean) -> Unit) = com.google.android.material.switchmaterial.SwitchMaterial(this).apply {
                    text = t; isChecked = on; textSize = 14f; setTextColor(ContextCompat.getColor(context, R.color.chat_text))
                    setOnCheckedChangeListener { _, v -> change(v) }
                }
                box.addView(caption("Скорость"))
                box.addView(slider(0.6f, 1.5f, Speaker.rate(this)) { Speaker.setRate(applicationContext, it); Speaker.sample(applicationContext) })
                box.addView(caption("Тон: ниже ← → выше"))
                box.addView(slider(0.7f, 1.4f, Speaker.pitch(this)) { Speaker.setPitch(applicationContext, it); Speaker.sample(applicationContext) })
                box.addView(switch("Естественная речь", Speaker.natural(this)) { Speaker.setNatural(applicationContext, it) })
                box.addView(hint("Буква «ё» («ещё», «всё готово»), сокращения («т. е.», «руб.», «км/ч») и паузы по смыслу"))
                box.addView(switch("Ставить ударения", Speaker.stressMarks(this)) { Speaker.setStressMarks(applicationContext, it) })
                box.addView(hint("«звони́т», «включи́т», «догово́р». Если голос читает странно, выключи"))
                box.addView(switch("Длинные ответы пересказывать кратко", Speaker.brief(this)) { Speaker.setBrief(applicationContext, it) })
                if (voices.isNotEmpty()) {
                    box.addView(caption("Голос (лучшие сверху)"))
                    val group = android.widget.RadioGroup(this)
                    val current = getSharedPreferences("assistant_prefs", MODE_PRIVATE)
                    voices.forEachIndexed { i, v ->
                        group.addView(android.widget.RadioButton(this).apply {
                            id = 7000 + i; text = if (i == 0) "${v.label} · лучший" else v.label; textSize = 14f
                            setTextColor(ContextCompat.getColor(context, R.color.chat_text))
                        })
                    }
                    Speaker.currentVoice()?.let { name -> voices.indexOfFirst { it.name == name }.takeIf { it >= 0 }?.let { group.check(7000 + it) } }
                    group.setOnCheckedChangeListener { _, id -> voices.getOrNull(id - 7000)?.let { Speaker.setVoice(applicationContext, it.name); Speaker.sample(applicationContext) } }
                    box.addView(group)
                    box.addView(hint("Онлайн-голоса звучат живее, но нужен интернет. Ещё голоса: Настройки Android → Синтез речи → Google → Установить голосовые данные"))
                }
                AlertDialog.Builder(this).setTitle("Голос озвучки")
                    .setView(android.widget.ScrollView(this).apply { addView(box) })
                    .setPositiveButton("Готово", null)
                    .setNeutralButton("Проверить") { _, _ -> Speaker.sample(applicationContext) }
                    .show()
            }
        }
    }

    /**
     * Отправить просьбу. editTs — заменить своё прошлое сообщение (ответы после него уберутся);
     * regenerateTs — ответить заново на вопрос перед этим ответом.
     */
    private fun sendPrompt(prompt: String, fromVoice: Boolean = false, editTs: Long? = null, regenerateTs: Long? = null) {
        if (busy) return
        Speaker.stop()
        val chatId = ChatHistory.currentId(applicationContext)
        var text = prompt
        when {
            editTs != null -> {
                input.setText("")
                val list = ChatHistory.load(applicationContext, chatId)
                val edited = ChatHistory.editedList(list, editTs, prompt)
                if (edited == null) { sendPrompt(prompt, fromVoice); return }
                ChatHistory.replaceAll(applicationContext, chatId, edited)
                adapter.setAll(edited)
            }
            regenerateTs != null -> {
                val list = ChatHistory.load(applicationContext, chatId)
                val (kept, question) = ChatHistory.beforeAnswer(list, regenerateTs) ?: return
                ChatHistory.replaceAll(applicationContext, chatId, kept)
                adapter.setAll(kept)
                text = question.text
            }
            else -> {
                input.setText("")
                val updated = ChatHistory.append(applicationContext, "user", prompt, chatId)
                adapter.add(updated.last())
            }
        }
        chatTitle.text = ChatHistory.currentTitle(applicationContext)
        adapter.showTyping()
        updateEmptyState()
        scrollToEnd()

        busy = true
        setControlsEnabled(false)
        val started = System.currentTimeMillis()

        val voiced = fromVoice || Speaker.enabled(applicationContext)
        val earlySay: (String) -> Unit = { first -> runOnUiThread { Speaker.speakEarly(applicationContext, first) } }
        repository.onEarlySpeech = if (voiced) earlySay else null
        uiScope.launch {
            val answer = try {
                repository.handle(text, fromVoice)
            } catch (e: Exception) {
                FriendlyError.text(e)
            }
            val meta = repository.lastMeta(answer, System.currentTimeMillis() - started)
            val saved = ChatHistory.append(applicationContext, "assistant", answer, chatId, meta)
            // Спросили голосом — отвечаем голосом, даже если озвучка текстовых ответов выключена
            // Объяснение на доске по шагам сразу открываем окном: доска сама озвучивает шаги
            val board = VisualSpec.firstBoard(answer)
            if (board == null && voiced) Speaker.speakFollowing(applicationContext, answer, repository.spokenEarly)
            if (chatId == ChatHistory.currentId(applicationContext)) addAndFollow(saved.last(), force = true) else adapter.hideTyping()
            if (board != null && !isFinishing) {
                if (fromVoice && !Speaker.enabled(applicationContext)) getSharedPreferences("assistant_prefs", MODE_PRIVATE).edit().putBoolean("board_voice", true).apply()
                try { BoardDialog.show(this@MainActivity, board) } catch (_: Exception) {}
            }
            busy = false
            setControlsEnabled(true)
        }
    }

    private fun setControlsEnabled(enabled: Boolean) {
        sendButton.isEnabled = enabled
        micButton.isEnabled = enabled
        sendButton.alpha = if (enabled) 1f else 0.5f
        micButton.alpha = if (enabled) 1f else 0.5f
    }

    private fun launchVoiceRecognition() {
        // Останавливаем озвучку и освобождаем микрофон для Google Speech Recognizer.
        Speaker.stop()
        WakeWordService.pauseForSystemVoiceInput(this)
        val intent = VoiceInput.intent(context = this)
        try {
            micButton.postDelayed({
                if (!isFinishing) {
                    try {
                        voiceLauncher.launch(intent)
                    } catch (e: Exception) {
                        WakeWordService.start(this)
                        Toast.makeText(this, "Не удалось запустить системный голосовой ввод", Toast.LENGTH_SHORT).show()
                    }
                } else {
                    WakeWordService.start(this)
                }
            }, VoiceInput.afterSpeechDelayMs(this))
        } catch (e: Exception) {
            WakeWordService.start(this)
            Toast.makeText(this, "На телефоне нет приложения для распознавания речи", Toast.LENGTH_SHORT).show()
        }
    }

    /** Копирует выбранный файл во Входящие общей папки, чтобы с ним можно было работать. */
    private fun attachFile(uri: Uri) {
        uiScope.launch {
            val message = withContext(Dispatchers.IO) {
                if (!SharedFolder.ensure()) {
                    return@withContext "Нет доступа ко всем файлам, поэтому некуда сохранить. Разреши его для Assistant в настройках."
                }
                try {
                    var name = "файл"
                    contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                        if (c.moveToFirst()) c.getString(0)?.let { name = it }
                    }
                    name = name.replace(Regex("[\\\\/:*?\"<>|]"), "_")
                    var target = java.io.File(SharedFolder.inbox(), name)
                    var n = 1
                    while (target.exists()) {
                        target = java.io.File(SharedFolder.inbox(), "${target.nameWithoutExtension.replace(Regex(" \\(\\d+\\)$"), "")} ($n).${target.extension}".removeSuffix("."))
                        n++
                    }
                    contentResolver.openInputStream(uri)?.use { input -> target.outputStream().use { input.copyTo(it) } }
                        ?: return@withContext "Не получилось открыть файл."
                    SharedFolder.markSeen(applicationContext, target)
                    val hint = if (target.extension.lowercase() in SharedFolder.imageExtensions) {
                        "Напиши, что сделать: например «распознай текст на ${target.name}»."
                    } else {
                        "Скажи, что с ним сделать."
                    }
                    "Добавил «${target.name}» во Входящие. $hint"
                } catch (e: Exception) {
                    FriendlyError.local(e, "добавить файл")
                }
            }
            addAndFollow(ChatHistory.append(applicationContext, "assistant", message).last(), force = true)
            updateEmptyState()
            scrollToEnd()
        }
    }

    private fun requestMediaPermissionIfNeeded() {
        val wanted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            arrayOf(
                Manifest.permission.READ_MEDIA_AUDIO,
                Manifest.permission.READ_MEDIA_IMAGES,
                Manifest.permission.READ_MEDIA_VIDEO,
                Manifest.permission.POST_NOTIFICATIONS
            )
        } else {
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        val extra = arrayOf(
            Manifest.permission.READ_CONTACTS, Manifest.permission.CALL_PHONE,
            Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR
        )
        val missing = (wanted + extra).filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), 1001)
        } else {
            askAllFilesAccessOnce()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1001) askAllFilesAccessOnce()
    }

    /** Один раз открывает настройки «Все файлы», чтобы ассистент видел файлы и всю музыку. */
    private fun askAllFilesAccessOnce() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || Environment.isExternalStorageManager()) return
        val prefs = getSharedPreferences("assistant_prefs", MODE_PRIVATE)
        if (prefs.getBoolean("asked_all_files", false)) return
        prefs.edit().putBoolean("asked_all_files", true).apply()
        try {
            startActivity(
                Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName"))
            )
            Toast.makeText(this, "Включи доступ ко всем файлам для Assistant и вернись назад", Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            // нет такого экрана настроек — ассистент спросит позже, когда понадобится
        }
    }
}

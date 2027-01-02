package com.voicecommander.android

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.TextUtils
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.util.Locale
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

class MainActivity : AppCompatActivity() {

    companion object {
        const val PREFS_NAME = "vc_prefs"
        const val KEY_WAKE_NAME = "wake_word_name"
        const val KEY_WAKE_ENABLED = "wake_word_enabled"
        const val KEY_CONTINUOUS_MODE = "continuous_listen_mode"
        const val KEY_SCREEN_OFF_WAKE = "screen_off_wake_enabled"
        const val KEY_CONFIRM_SEND = "confirm_before_send"
        const val KEY_FOLLOWUP_TIMEOUT_SEC = "followup_timeout_sec"
        const val KEY_MEMORY_WINDOW_SEC = "memory_window_sec"
        const val KEY_LANGUAGE_TAG = "preferred_language_tag"
        const val KEY_HOME_ADDRESS = "saved_home_address"
        const val KEY_LLM_PROVIDER = "llm_provider"
        const val KEY_LLM_BASE_URL = "llm_base_url"
        const val KEY_LLM_MODEL = "llm_model_override"
        const val KEY_TTS_ENABLED = "tts_reply_enabled"
        const val KEY_TTS_VOICE_NAME = "tts_voice_name"
        const val KEY_TTS_PITCH = "tts_pitch"
        const val KEY_TTS_RATE = "tts_rate"
    }

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var rootScroll: ScrollView
    private lateinit var rootContainer: View
    private lateinit var statusBarScrim: View
    private lateinit var heroRing: View
    private lateinit var txtHeroBadge: TextView
    private lateinit var txtAppsChip: TextView
    private lateinit var txtBatteryChip: TextView
    private lateinit var txtOrbSummary: TextView

    private lateinit var txtA11yPill: TextView
    private lateinit var txtOverlayPill: TextView
    private lateinit var txtMicPill: TextView
    private lateinit var txtBatteryOptPill: TextView
    private lateinit var txtCallPill: TextView
    private lateinit var txtContactsPill: TextView
    private lateinit var txtNotifListenerPill: TextView
    private lateinit var txtKeyPill: TextView
    private lateinit var txtKeyStatus: TextView
    private lateinit var txtAudioStatus: TextView

    private lateinit var btnAccessibility: Button
    private lateinit var btnOverlay: Button
    private lateinit var btnMic: Button
    private lateinit var btnBatteryOpt: Button
    private lateinit var btnCallPerm: Button
    private lateinit var btnContactsPerm: Button
    private lateinit var btnNotifListener: Button
    private lateinit var spinnerLanguage: Spinner
    private lateinit var editMemoryWindow: EditText
    private lateinit var editHomeAddress: EditText
    private lateinit var btnSavePrefs: Button
    private lateinit var spinnerLlmProvider: Spinner
    private lateinit var editLlmBaseUrl: EditText
    private lateinit var editLlmModel: EditText
    private lateinit var editApiKey: EditText
    private lateinit var btnSaveKey: Button
    private lateinit var btnTestKey: Button
    private lateinit var btnClearKey: Button

    private lateinit var switchWakeWord: Switch
    private lateinit var switchContinuous: Switch
    private lateinit var switchScreenOffWake: Switch
    private lateinit var switchConfirmSend: Switch
    private lateinit var editWakeName: EditText
    private lateinit var editFollowUpTimeout: EditText
    private lateinit var btnSaveWake: Button
    private lateinit var txtWakeHint: TextView

    private lateinit var switchVoiceReply: Switch
    private lateinit var spinnerVoice: Spinner
    private lateinit var txtPitchLabel: TextView
    private lateinit var seekPitch: SeekBar
    private lateinit var txtRateLabel: TextView
    private lateinit var seekRate: SeekBar
    private lateinit var btnPreviewVoice: Button
    private lateinit var btnMoreVoices: Button
    private lateinit var txtVoiceReplyHint: TextView

    private lateinit var btnToggleOrb: Button
    private lateinit var editCommand: EditText
    private lateinit var btnRunCommand: Button
    private lateinit var txtLog: TextView

    private lateinit var appLauncher: AppLauncher
    private lateinit var deviceStatus: DeviceStatusProvider
    private lateinit var planner: GeminiPlanner
    private lateinit var executor: ActionExecutor
    private lateinit var voiceReply: VoiceReplyManager
    private lateinit var audioProcessor: AudioSignalProcessor
    private lateinit var callController: CallController
    private lateinit var contactFinder: ContactFinder

    private var voiceOptions: List<VoiceOption> = listOf(VoiceOption(VoiceReplyManager.VOICE_DEFAULT_ID, "Auto / System Default Voice"))
    private var languageOptions: List<Pair<String, String>> = emptyList()
    private val providerOptions = listOf("gemini" to "Gemini API (Auto-discover models)", "openai_compatible" to "OpenAI-Compatible Endpoint")
    private var heroAnimator: ObjectAnimator? = null
    private var isUpdatingUi = false
    private var stateReceiverRegistered = false

    private val stateChangedReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            refreshStatus()
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        notifyOrbReload()
        refreshStatus()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_main)

        rootScroll = findViewById(R.id.rootScroll)
        rootContainer = findViewById(R.id.rootContainer)
        statusBarScrim = findViewById(R.id.statusBarScrim)
        applyEdgeToEdgeInsets()

        heroRing = findViewById(R.id.heroRing)
        txtHeroBadge = findViewById(R.id.txtHeroBadge)
        txtAppsChip = findViewById(R.id.txtAppsChip)
        txtBatteryChip = findViewById(R.id.txtBatteryChip)
        txtOrbSummary = findViewById(R.id.txtOrbSummary)

        txtA11yPill = findViewById(R.id.txtA11yPill)
        txtOverlayPill = findViewById(R.id.txtOverlayPill)
        txtMicPill = findViewById(R.id.txtMicPill)
        txtBatteryOptPill = findViewById(R.id.txtBatteryOptPill)
        txtCallPill = findViewById(R.id.txtCallPill)
        txtContactsPill = findViewById(R.id.txtContactsPill)
        txtNotifListenerPill = findViewById(R.id.txtNotifListenerPill)
        txtKeyPill = findViewById(R.id.txtKeyPill)
        txtKeyStatus = findViewById(R.id.txtKeyStatus)
        txtAudioStatus = findViewById(R.id.txtAudioStatus)

        btnAccessibility = findViewById(R.id.btnAccessibility)
        btnOverlay = findViewById(R.id.btnOverlay)
        btnMic = findViewById(R.id.btnMic)
        btnBatteryOpt = findViewById(R.id.btnBatteryOpt)
        btnCallPerm = findViewById(R.id.btnCallPerm)
        btnContactsPerm = findViewById(R.id.btnContactsPerm)
        btnNotifListener = findViewById(R.id.btnNotifListener)
        spinnerLanguage = findViewById(R.id.spinnerLanguage)
        editMemoryWindow = findViewById(R.id.editMemoryWindow)
        editHomeAddress = findViewById(R.id.editHomeAddress)
        btnSavePrefs = findViewById(R.id.btnSavePrefs)
        spinnerLlmProvider = findViewById(R.id.spinnerLlmProvider)
        editLlmBaseUrl = findViewById(R.id.editLlmBaseUrl)
        editLlmModel = findViewById(R.id.editLlmModel)
        editApiKey = findViewById(R.id.editApiKey)
        btnSaveKey = findViewById(R.id.btnSaveKey)
        btnTestKey = findViewById(R.id.btnTestKey)
        btnClearKey = findViewById(R.id.btnClearKey)

        switchWakeWord = findViewById(R.id.switchWakeWord)
        switchContinuous = findViewById(R.id.switchContinuous)
        switchScreenOffWake = findViewById(R.id.switchScreenOffWake)
        switchConfirmSend = findViewById(R.id.switchConfirmSend)
        editWakeName = findViewById(R.id.editWakeName)
        editFollowUpTimeout = findViewById(R.id.editFollowUpTimeout)
        btnSaveWake = findViewById(R.id.btnSaveWake)
        txtWakeHint = findViewById(R.id.txtWakeHint)

        switchVoiceReply = findViewById(R.id.switchVoiceReply)
        spinnerVoice = findViewById(R.id.spinnerVoice)
        txtPitchLabel = findViewById(R.id.txtPitchLabel)
        seekPitch = findViewById(R.id.seekPitch)
        txtRateLabel = findViewById(R.id.txtRateLabel)
        seekRate = findViewById(R.id.seekRate)
        btnPreviewVoice = findViewById(R.id.btnPreviewVoice)
        btnMoreVoices = findViewById(R.id.btnMoreVoices)
        txtVoiceReplyHint = findViewById(R.id.txtVoiceReplyHint)

        btnToggleOrb = findViewById(R.id.btnToggleOrb)
        editCommand = findViewById(R.id.editCommand)
        btnRunCommand = findViewById(R.id.btnRunCommand)
        txtLog = findViewById(R.id.txtLog)

        appLauncher = AppLauncher(this)
        deviceStatus = DeviceStatusProvider(this)
        planner = GeminiPlanner()
        executor = ActionExecutor(this, appLauncher, deviceStatus)
        audioProcessor = AudioSignalProcessor(this)
        callController = CallController(this) { _, _ -> }
        contactFinder = ContactFinder(this)

        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        // Migrate any legacy plaintext key into Android Keystore immediately; NEVER display raw key in UI
        SecureKeyStore.loadApiKey(this)
        editApiKey.setText("")
        editWakeName.setText(prefs.getString(KEY_WAKE_NAME, ""))
        editFollowUpTimeout.setText(prefs.getInt(KEY_FOLLOWUP_TIMEOUT_SEC, 30).toString())
        editMemoryWindow.setText(prefs.getInt(KEY_MEMORY_WINDOW_SEC, ConversationMemory.DEFAULT_RETENTION_SEC).toString())
        editHomeAddress.setText(prefs.getString(KEY_HOME_ADDRESS, ""))
        editLlmBaseUrl.setText(prefs.getString(KEY_LLM_BASE_URL, ""))
        editLlmModel.setText(prefs.getString(KEY_LLM_MODEL, ""))

        setupLanguageAndProviderControls(prefs)

        voiceReply = VoiceReplyManager(this) {
            populateVoiceSpinner(prefs)
        }
        setupVoiceReplyControls(prefs)

        startHeroPulse()

        btnAccessibility.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        btnOverlay.setOnClickListener {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName"),
            )
            startActivity(intent)
        }

        btnMic.setOnClickListener {
            val permissions = ArrayList<String>().apply {
                add(Manifest.permission.RECORD_AUDIO)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    add(Manifest.permission.POST_NOTIFICATIONS)
                }
            }
            permissionLauncher.launch(permissions.toTypedArray())
        }

        btnBatteryOpt.setOnClickListener {
            try {
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
            } catch (_: Exception) {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        }

        btnCallPerm.setOnClickListener {
            permissionLauncher.launch(
                arrayOf(
                    Manifest.permission.READ_PHONE_STATE,
                    Manifest.permission.ANSWER_PHONE_CALLS,
                ),
            )
        }

        btnContactsPerm.setOnClickListener {
            permissionLauncher.launch(
                arrayOf(
                    Manifest.permission.READ_CONTACTS,
                    Manifest.permission.CALL_PHONE,
                ),
            )
        }

        btnNotifListener.setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            } catch (_: Exception) {
                Toast.makeText(this, "Open Settings → Apps → Special app access → Notification access.", Toast.LENGTH_LONG).show()
            }
        }

        btnSavePrefs.setOnClickListener {
            val memSec = editMemoryWindow.text.toString().trim().toIntOrNull()?.coerceIn(10, 600)
                ?: ConversationMemory.DEFAULT_RETENTION_SEC
            editMemoryWindow.setText(memSec.toString())
            val selectedLangPos = spinnerLanguage.selectedItemPosition.coerceAtLeast(0)
            val langTag = languageOptions.getOrNull(selectedLangPos)?.first ?: "auto"
            val home = editHomeAddress.text.toString().trim()
            prefs.edit()
                .putInt(KEY_MEMORY_WINDOW_SEC, memSec)
                .putString(KEY_LANGUAGE_TAG, langTag)
                .putString(KEY_HOME_ADDRESS, home)
                .apply()
            notifyOrbReload()
            Toast.makeText(this, "Saved: language=$langTag, memory=${memSec}s", Toast.LENGTH_SHORT).show()
            refreshStatus()
        }

        btnSaveKey.setOnClickListener {
            val providerIdx = spinnerLlmProvider.selectedItemPosition.coerceAtLeast(0)
            val providerKey = providerOptions.getOrNull(providerIdx)?.first ?: "gemini"
            val baseUrl = editLlmBaseUrl.text.toString().trim()
            val model = editLlmModel.text.toString().trim()
            prefs.edit()
                .putString(KEY_LLM_PROVIDER, providerKey)
                .putString(KEY_LLM_BASE_URL, baseUrl)
                .putString(KEY_LLM_MODEL, model)
                .apply()

            val newKey = editApiKey.text.toString().trim()
            if (newKey.isNotEmpty()) {
                SecureKeyStore.saveApiKey(this, newKey)
                editApiKey.setText("")
                txtKeyStatus.text = "Key encrypted and saved (${SecureKeyStore.getMaskedPreview(this)})."
                Toast.makeText(this, "API key encrypted with Android Keystore.", Toast.LENGTH_SHORT).show()
            } else {
                txtKeyStatus.text = "Provider settings updated."
                Toast.makeText(this, "Provider settings saved.", Toast.LENGTH_SHORT).show()
            }
            notifyOrbReload()
            refreshStatus()
        }

        btnTestKey.setOnClickListener {
            val key = SecureKeyStore.loadApiKey(this)
            if (key.isEmpty()) {
                txtKeyStatus.text = "No API key saved yet."
                return@setOnClickListener
            }
            val cfg = readLlmConfig(prefs)
            txtKeyStatus.text = "Testing connection..."
            btnTestKey.isEnabled = false
            uiScope.launch {
                try {
                    val (ok, msg) = planner.testConnection(key, cfg)
                    txtKeyStatus.text = "${if (ok) "OK" else "Failed"}: $msg"
                } finally {
                    btnTestKey.isEnabled = true
                }
            }
        }

        btnClearKey.setOnClickListener {
            SecureKeyStore.clearApiKey(this)
            editApiKey.setText("")
            txtKeyStatus.text = "API key removed from encrypted storage."
            notifyOrbReload()
            refreshStatus()
        }

        btnSaveWake.setOnClickListener {
            val name = editWakeName.text.toString().trim()
            val timeoutSec = editFollowUpTimeout.text.toString().trim().toIntOrNull()?.coerceIn(5, 300) ?: 30
            editFollowUpTimeout.setText(timeoutSec.toString())
            if (name.isEmpty()) {
                prefs.edit()
                    .putString(KEY_WAKE_NAME, "")
                    .putBoolean(KEY_WAKE_ENABLED, false)
                    .putInt(KEY_FOLLOWUP_TIMEOUT_SEC, timeoutSec)
                    .apply()
                Toast.makeText(this, "Wake name cleared (Hands-Free OFF). Timeout saved: ${timeoutSec}s.", Toast.LENGTH_SHORT).show()
            } else {
                prefs.edit()
                    .putString(KEY_WAKE_NAME, name)
                    .putInt(KEY_FOLLOWUP_TIMEOUT_SEC, timeoutSec)
                    .apply()
                val note = if (name.length <= 3) " (Short name — strict start matching enabled)" else ""
                Toast.makeText(this, "Saved \"$name\" · ${timeoutSec}s follow-up$note", Toast.LENGTH_LONG).show()
            }
            notifyOrbReload()
            refreshStatus()
        }

        switchWakeWord.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingUi) return@setOnCheckedChangeListener
            val currentName = editWakeName.text.toString().trim()
            if (isChecked && currentName.isEmpty()) {
                isUpdatingUi = true
                switchWakeWord.isChecked = false
                isUpdatingUi = false
                Toast.makeText(this, "Enter and save your wake name first.", Toast.LENGTH_SHORT).show()
                return@setOnCheckedChangeListener
            }
            if (isChecked && !hasMicPermission()) {
                isUpdatingUi = true
                switchWakeWord.isChecked = false
                isUpdatingUi = false
                Toast.makeText(this, "Grant Microphone access first.", Toast.LENGTH_SHORT).show()
                return@setOnCheckedChangeListener
            }
            prefs.edit()
                .putString(KEY_WAKE_NAME, currentName)
                .putBoolean(KEY_WAKE_ENABLED, isChecked)
                .apply()
            notifyOrbReload()
            refreshStatus()
        }

        switchContinuous.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingUi) return@setOnCheckedChangeListener
            prefs.edit().putBoolean(KEY_CONTINUOUS_MODE, isChecked).apply()
            notifyOrbReload()
            refreshStatus()
        }

        switchScreenOffWake.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingUi) return@setOnCheckedChangeListener
            if (isChecked && !isIgnoringBatteryOptimizations()) {
                Toast.makeText(this, "Allow Unrestricted Battery below for reliable screen-off wake.", Toast.LENGTH_LONG).show()
            }
            prefs.edit().putBoolean(KEY_SCREEN_OFF_WAKE, isChecked).apply()
            notifyOrbReload()
            refreshStatus()
        }

        switchConfirmSend.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingUi) return@setOnCheckedChangeListener
            prefs.edit().putBoolean(KEY_CONFIRM_SEND, isChecked).apply()
            notifyOrbReload()
        }

        btnToggleOrb.setOnClickListener {
            if (FloatingOrbService.isRunning) {
                stopService(Intent(this, FloatingOrbService::class.java))
                txtLog.text = "Floating orb stopped."
            } else {
                if (!hasMicPermission()) {
                    Toast.makeText(this, "Grant Microphone access first.", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                if (!Settings.canDrawOverlays(this)) {
                    Toast.makeText(this, "Enable Floating Orb Overlay first.", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val intent = Intent(this, FloatingOrbService::class.java)
                ContextCompat.startForegroundService(this, intent)
                val wakeName = prefs.getString(KEY_WAKE_NAME, "").orEmpty().trim()
                val wakeOn = prefs.getBoolean(KEY_WAKE_ENABLED, false) && wakeName.isNotEmpty()
                txtLog.text = if (wakeOn) {
                    "Orb active — say \"$wakeName\" anytime or tap the orb."
                } else {
                    "Orb active — tap it from any app to speak."
                }
            }
            txtHeroBadge.postDelayed({ refreshStatus() }, 300L)
        }

        editCommand.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                btnRunCommand.performClick()
                true
            } else {
                false
            }
        }

        btnRunCommand.setOnClickListener {
            val cmd = editCommand.text.toString().trim()
            if (cmd.isEmpty()) {
                Toast.makeText(this, "Enter a command first.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            runTestCommand(cmd)
        }

        ContextCompat.registerReceiver(
            this,
            stateChangedReceiver,
            IntentFilter(FloatingOrbService.ACTION_STATE_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        stateReceiverRegistered = true
        refreshStatus()
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    override fun onDestroy() {
        if (stateReceiverRegistered) {
            try {
                unregisterReceiver(stateChangedReceiver)
            } catch (_: Exception) {
            }
            stateReceiverRegistered = false
        }
        heroAnimator?.cancel()
        if (::voiceReply.isInitialized) {
            voiceReply.shutdown()
        }
        uiScope.cancel()
        super.onDestroy()
    }

    private fun setupLanguageAndProviderControls(prefs: android.content.SharedPreferences) {
        // Dynamically gather real available locales (no hardcoded single-language lock)
        val available = Locale.getAvailableLocales()
            .filter { it.language.isNotBlank() && it.country.isNotBlank() }
            .distinctBy { it.toLanguageTag() }
            .sortedBy { "${it.displayLanguage} (${it.displayCountry})" }
        val list = ArrayList<Pair<String, String>>()
        list.add("auto" to "Auto-detect (Device default)")
        for (loc in available) {
            val tag = loc.toLanguageTag()
            if (tag.isNotBlank() && tag != "und") {
                list.add(tag to "${loc.displayLanguage} (${loc.displayCountry}) [$tag]")
            }
        }
        languageOptions = list

        val langAdapter = ArrayAdapter(this, R.layout.item_voice_spinner, languageOptions.map { it.second }).apply {
            setDropDownViewResource(R.layout.item_voice_dropdown)
        }
        spinnerLanguage.adapter = langAdapter
        val savedLang = prefs.getString(KEY_LANGUAGE_TAG, "auto").orEmpty()
        val langIdx = languageOptions.indexOfFirst { it.first.equals(savedLang, ignoreCase = true) }.coerceAtLeast(0)
        spinnerLanguage.setSelection(langIdx, false)

        val provAdapter = ArrayAdapter(this, R.layout.item_voice_spinner, providerOptions.map { it.second }).apply {
            setDropDownViewResource(R.layout.item_voice_dropdown)
        }
        spinnerLlmProvider.adapter = provAdapter
        val savedProv = prefs.getString(KEY_LLM_PROVIDER, "gemini").orEmpty()
        val provIdx = providerOptions.indexOfFirst { it.first == savedProv }.coerceAtLeast(0)
        spinnerLlmProvider.setSelection(provIdx, false)
        editLlmBaseUrl.visibility = if (savedProv == "openai_compatible") View.VISIBLE else View.GONE

        spinnerLlmProvider.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val selected = providerOptions.getOrNull(position)?.first ?: "gemini"
                editLlmBaseUrl.visibility = if (selected == "openai_compatible") View.VISIBLE else View.GONE
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
    }

    private fun readLlmConfig(prefs: android.content.SharedPreferences): LlmConfig = LlmConfig(
        provider = prefs.getString(KEY_LLM_PROVIDER, "gemini").orEmpty().ifBlank { "gemini" },
        baseUrl = prefs.getString(KEY_LLM_BASE_URL, "").orEmpty(),
        modelOverride = prefs.getString(KEY_LLM_MODEL, "").orEmpty(),
    )

    private fun setupVoiceReplyControls(prefs: android.content.SharedPreferences) {
        val savedPitch = prefs.getFloat(KEY_TTS_PITCH, VoiceReplyManager.DEFAULT_PITCH).coerceIn(0.6f, 1.6f)
        val savedRate = prefs.getFloat(KEY_TTS_RATE, VoiceReplyManager.DEFAULT_RATE).coerceIn(0.6f, 1.6f)
        isUpdatingUi = true
        seekPitch.progress = ((savedPitch - 0.6f) * 100f).toInt().coerceIn(0, 100)
        seekRate.progress = ((savedRate - 0.6f) * 100f).toInt().coerceIn(0, 100)
        switchVoiceReply.isChecked = prefs.getBoolean(KEY_TTS_ENABLED, false)
        isUpdatingUi = false
        txtPitchLabel.text = String.format(Locale.ROOT, "Pitch: %.2fx", savedPitch)
        txtRateLabel.text = String.format(Locale.ROOT, "Speed: %.2fx", savedRate)

        populateVoiceSpinner(prefs)

        switchVoiceReply.setOnCheckedChangeListener { _, isChecked ->
            if (isUpdatingUi) return@setOnCheckedChangeListener
            prefs.edit().putBoolean(KEY_TTS_ENABLED, isChecked).apply()
            notifyOrbReload()
            txtVoiceReplyHint.text = if (isChecked) {
                "Friendly Voice Reply is ON. Mic pauses automatically while speaking so it won't hear itself."
            } else {
                "Action-only silent mode. Turn ON anytime for friendly spoken replies."
            }
        }

        spinnerVoice.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (isUpdatingUi) return
                val selected = voiceOptions.getOrNull(position) ?: return
                prefs.edit().putString(KEY_TTS_VOICE_NAME, selected.id).apply()
                notifyOrbReload()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        seekPitch.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val value = (0.6f + progress / 100f).coerceIn(0.6f, 1.6f)
                txtPitchLabel.text = String.format(Locale.ROOT, "Pitch: %.2fx", value)
                if (fromUser) {
                    prefs.edit().putFloat(KEY_TTS_PITCH, value).apply()
                    notifyOrbReload()
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        seekRate.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val value = (0.6f + progress / 100f).coerceIn(0.6f, 1.6f)
                txtRateLabel.text = String.format(Locale.ROOT, "Speed: %.2fx", value)
                if (fromUser) {
                    prefs.edit().putFloat(KEY_TTS_RATE, value).apply()
                    notifyOrbReload()
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        btnPreviewVoice.setOnClickListener {
            if (!voiceReply.isReady()) {
                Toast.makeText(this, "Voice engine is still starting — try again in a second.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val voiceId = prefs.getString(KEY_TTS_VOICE_NAME, "").orEmpty()
            val pitch = prefs.getFloat(KEY_TTS_PITCH, VoiceReplyManager.DEFAULT_PITCH)
            val rate = prefs.getFloat(KEY_TTS_RATE, VoiceReplyManager.DEFAULT_RATE)
            val wakeName = prefs.getString(KEY_WAKE_NAME, "").orEmpty().trim()
            val sample = if (wakeName.isNotEmpty()) {
                "Hey! I'm $wakeName. I'm all set and happy to help you with anything on your phone!"
            } else {
                "Hey there! I'm Voice Commander, ready whenever you need me!"
            }
            voiceReply.speak(sample, voiceId, pitch, rate)
        }

        btnMoreVoices.setOnClickListener {
            try {
                startActivity(Intent("com.android.settings.TTS_SETTINGS"))
            } catch (_: Exception) {
                Toast.makeText(this, "Open Settings → Accessibility → Text-to-speech output.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun populateVoiceSpinner(prefs: android.content.SharedPreferences) {
        voiceOptions = voiceReply.getAvailableVoices()
        val adapter = ArrayAdapter(this, R.layout.item_voice_spinner, voiceOptions.map { it.label }).apply {
            setDropDownViewResource(R.layout.item_voice_dropdown)
        }
        val savedVoice = prefs.getString(KEY_TTS_VOICE_NAME, "").orEmpty()
        val idx = voiceOptions.indexOfFirst { it.id == savedVoice }.coerceAtLeast(0)
        isUpdatingUi = true
        spinnerVoice.adapter = adapter
        spinnerVoice.setSelection(idx, false)
        isUpdatingUi = false
    }

    private fun applyEdgeToEdgeInsets() {
        val baseLeft = rootContainer.paddingLeft
        val baseTop = rootContainer.paddingTop
        val baseRight = rootContainer.paddingRight
        val baseBottom = rootContainer.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(rootScroll) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime(),
            )
            statusBarScrim.layoutParams = statusBarScrim.layoutParams.apply {
                height = bars.top
            }
            statusBarScrim.requestLayout()
            rootContainer.setPadding(
                baseLeft + bars.left,
                baseTop + bars.top,
                baseRight + bars.right,
                baseBottom + bars.bottom,
            )
            insets
        }
    }

    private fun startHeroPulse() {
        val sx = PropertyValuesHolder.ofFloat(View.SCALE_X, 0.94f, 1.12f)
        val sy = PropertyValuesHolder.ofFloat(View.SCALE_Y, 0.94f, 1.12f)
        val al = PropertyValuesHolder.ofFloat(View.ALPHA, 0.30f, 0.72f)
        heroAnimator = ObjectAnimator.ofPropertyValuesHolder(heroRing, sx, sy, al).apply {
            duration = 2000L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            start()
        }
    }

    private fun notifyOrbReload() {
        if (!FloatingOrbService.isRunning) return
        val intent = Intent(this, FloatingOrbService::class.java).apply {
            action = FloatingOrbService.ACTION_RELOAD_SETTINGS
        }
        startService(intent)
    }

    private fun runTestCommand(command: String) {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val apiKey = SecureKeyStore.loadApiKey(this)
        if (apiKey.isEmpty()) {
            txtLog.text = "Save your encrypted API key below first."
            return
        }

        ConversationMemory.record(this, role = "user", text = command)
        btnRunCommand.isEnabled = false
        txtLog.text = "[PENDING] Planning \"$command\"..."

        uiScope.launch {
            try {
                val a11y = CommanderAccessibilityService.instance
                val apps = appLauncher.listInstalledApps()
                val ttsOn = prefs.getBoolean(KEY_TTS_ENABLED, false)
                val audioEnv = audioProcessor.inspect()
                val km = getSystemService(Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager
                val settingsSummary =
                    "continuous=${prefs.getBoolean(KEY_CONTINUOUS_MODE, false)}, screen_off_wake=${prefs.getBoolean(KEY_SCREEN_OFF_WAKE, false)}, confirm_send=${prefs.getBoolean(KEY_CONFIRM_SEND, true)}, speak_back=$ttsOn, hands_free=${prefs.getBoolean(KEY_WAKE_ENABLED, false)}"
                val mnl = MediaNotificationListener.instance
                val plan = planner.plan(
                    apiKey = apiKey,
                    config = readLlmConfig(prefs),
                    command = command,
                    installedApps = apps,
                    activePackage = a11y?.getActivePackage().orEmpty(),
                    screenNodes = a11y?.readScreenNodes().orEmpty(),
                    deviceSummary = deviceStatus.getSummary(),
                    callStateSummary = callController.getDetailedStateSummary(),
                    mediaSessionSummary = mnl?.getActiveMediaSummary().orEmpty().ifBlank { "none" },
                    callNotifActions = mnl?.getActiveCallNotificationActions().orEmpty(),
                    audioSummary = audioEnv.toSummary(),
                    screenLocked = km?.isKeyguardLocked == true,
                    settingsSummary = settingsSummary,
                    memorySummary = ConversationMemory.formatForPrompt(this@MainActivity),
                    preferredLanguage = prefs.getString(KEY_LANGUAGE_TAG, "auto").orEmpty().ifBlank { "auto" },
                    homeConfigured = prefs.getString(KEY_HOME_ADDRESS, "").orEmpty().isNotBlank(),
                    friendlyVoiceReply = ttsOn,
                )

                if (!plan.ok) {
                    txtLog.text = "[FAILED] ${plan.message}"
                    ConversationMemory.record(this@MainActivity, "assistant", plan.message, "FAILED", plan.replyLang)
                    if (ttsOn) {
                        voiceReply.speak(
                            plan.message,
                            prefs.getString(KEY_TTS_VOICE_NAME, "").orEmpty(),
                            prefs.getFloat(KEY_TTS_PITCH, VoiceReplyManager.DEFAULT_PITCH),
                            prefs.getFloat(KEY_TTS_RATE, VoiceReplyManager.DEFAULT_RATE),
                            languageTag = plan.replyLang,
                        )
                    }
                    return@launch
                }

                val result = executor.execute(
                    steps = plan.steps,
                    confirmBeforeSend = prefs.getBoolean(KEY_CONFIRM_SEND, true),
                    callController = callController,
                    onSettingChange = { setting, enabled ->
                        val ok = when (setting) {
                            "continuous_listening", "continuous", "follow_up" -> {
                                prefs.edit().putBoolean(KEY_CONTINUOUS_MODE, enabled).apply(); true
                            }
                            "screen_off_wake", "wake_screen" -> {
                                prefs.edit().putBoolean(KEY_SCREEN_OFF_WAKE, enabled).apply(); true
                            }
                            "confirm_before_send", "confirm_send" -> {
                                prefs.edit().putBoolean(KEY_CONFIRM_SEND, enabled).apply(); true
                            }
                            "voice_reply", "speak_back" -> {
                                prefs.edit().putBoolean(KEY_TTS_ENABLED, enabled).apply(); true
                            }
                            "hands_free", "wake_word" -> {
                                prefs.edit().putBoolean(KEY_WAKE_ENABLED, enabled).apply(); true
                            }
                            else -> false
                        }
                        if (ok) {
                            notifyOrbReload()
                            runOnUiThread { refreshStatus() }
                            ExecutionStatus.SUCCESS to "Updated $setting to ${if (enabled) "ON" else "OFF"}."
                        } else {
                            ExecutionStatus.FAILED to "Unknown setting: $setting"
                        }
                    },
                ) { _, prompt ->
                    confirmInDialog(prompt)
                }

                val detail = result.logs.joinToString("\n").ifBlank { plan.message }
                val spoken = if (result.status == ExecutionStatus.SUCCESS && plan.message.isNotBlank() && plan.steps.all { it.action == "respond" }) {
                    plan.message
                } else {
                    result.summary
                }
                ConversationMemory.record(this@MainActivity, "assistant", spoken, result.status.name, plan.replyLang)
                txtLog.text = "[${result.status.name}]:\n$detail"
                if (ttsOn) {
                    voiceReply.speak(
                        spoken,
                        prefs.getString(KEY_TTS_VOICE_NAME, "").orEmpty(),
                        prefs.getFloat(KEY_TTS_PITCH, VoiceReplyManager.DEFAULT_PITCH),
                        prefs.getFloat(KEY_TTS_RATE, VoiceReplyManager.DEFAULT_RATE),
                        languageTag = plan.replyLang,
                    )
                }
            } catch (e: Exception) {
                txtLog.text = "[FAILED] ${e.localizedMessage ?: "unknown"}"
            } finally {
                btnRunCommand.isEnabled = true
            }
        }
    }

    private suspend fun confirmInDialog(prompt: String): Boolean =
        suspendCancellableCoroutine { cont ->
            AlertDialog.Builder(this)
                .setTitle("Confirm Action")
                .setMessage(prompt)
                .setCancelable(false)
                .setPositiveButton("Allow") { _, _ ->
                    if (cont.isActive) cont.resume(true)
                }
                .setNegativeButton("Cancel") { _, _ ->
                    if (cont.isActive) cont.resume(false)
                }
                .show()
        }

    private fun refreshStatus() {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val a11yOk = isAccessibilityEnabled()
        val overlayOk = Settings.canDrawOverlays(this)
        val micOk = hasMicPermission()
        val batteryOk = isIgnoringBatteryOptimizations()
        val callOk = callController.hasReadPhoneStatePermission() && callController.hasAnswerCallPermission()
        val contactsOk = contactFinder.hasReadContactsPermission() && contactFinder.hasCallPhonePermission()
        val notifListenerOk = MediaNotificationListener.isEnabled(this)
        val keyOk = SecureKeyStore.hasApiKey(this)
        val maskedKey = SecureKeyStore.getMaskedPreview(this)
        val wakeName = prefs.getString(KEY_WAKE_NAME, "").orEmpty().trim()
        val wakeOn = prefs.getBoolean(KEY_WAKE_ENABLED, false) && wakeName.isNotEmpty()
        val continuousOn = prefs.getBoolean(KEY_CONTINUOUS_MODE, false)
        val screenOffWakeOn = prefs.getBoolean(KEY_SCREEN_OFF_WAKE, false)
        val confirmSendOn = prefs.getBoolean(KEY_CONFIRM_SEND, true)
        val ttsOn = prefs.getBoolean(KEY_TTS_ENABLED, false)
        val appCount = appLauncher.listInstalledApps().size
        val orbRunning = FloatingOrbService.isRunning
        val audioEnv = audioProcessor.inspect()

        updatePill(txtA11yPill, a11yOk, "ON", "OFF")
        updatePill(txtOverlayPill, overlayOk, "ON", "OFF")
        updatePill(txtMicPill, micOk, "ON", "OFF")
        updatePill(txtBatteryOptPill, batteryOk, "UNRESTRICTED", "OPTIMIZED")
        updatePill(txtCallPill, callOk, "ON", "OFF")
        updatePill(txtContactsPill, contactsOk, "ON", "OFF")
        updatePill(txtNotifListenerPill, notifListenerOk, "ON", "OFF")
        updatePill(txtKeyPill, keyOk, maskedKey, "NOT SET")
        if (keyOk) {
            txtKeyStatus.text = "Encrypted in Android Keystore ($maskedKey)."
        }

        txtAudioStatus.text = "Audio: ${audioEnv.outputRoute} · Media: ${if (audioEnv.isMediaPlaying) "Playing (strict wake)" else "Idle"} · AEC: ${if (audioEnv.aecAvailable) "Yes" else "No"} · NS: ${if (audioEnv.noiseSuppressorAvailable) "Yes" else "No"}"

        txtAppsChip.text = "$appCount Installed Apps"
        txtBatteryChip.text = deviceStatus.getBatteryInfo().replace("Battery: ", "")

        isUpdatingUi = true
        switchWakeWord.isChecked = wakeOn
        switchContinuous.isChecked = continuousOn
        switchScreenOffWake.isChecked = screenOffWakeOn
        switchConfirmSend.isChecked = confirmSendOn
        switchVoiceReply.isChecked = ttsOn
        isUpdatingUi = false

        txtWakeHint.text = when {
            wakeOn && wakeName.length <= 3 ->
                "\"$wakeName\" is very short — strict start-of-speech matching is active to avoid false triggers from videos. Tap orb for quick menu, long-press to speak."
            wakeOn ->
                "Listening for \"$wakeName\". Tap orb for 3-option menu · Long-press to speak immediately."
            else ->
                "Tip: Save a wake name (4+ letters works best) and toggle Hands-Free ON. Tap orb anytime for the 3-option quick menu."
        }

        if (orbRunning) {
            btnToggleOrb.text = "Stop Floating Orb"
            btnToggleOrb.setBackgroundResource(R.drawable.btn_danger_soft)
            btnToggleOrb.setTextColor(ContextCompat.getColor(this, R.color.accent_crimson))
            if (wakeOn) {
                txtHeroBadge.text = "HANDS-FREE"
                txtHeroBadge.setBackgroundResource(R.drawable.bg_pill_ok)
                txtHeroBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_emerald))
                txtOrbSummary.text = "Say \"$wakeName\" anytime · ${FloatingOrbService.lastStatusText}"
            } else {
                txtHeroBadge.text = "ORB LIVE"
                txtHeroBadge.setBackgroundResource(R.drawable.bg_pill_ok)
                txtHeroBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_emerald))
                txtOrbSummary.text = "Orb is floating — tap it from any app to speak."
            }
        } else {
            btnToggleOrb.text = "Start Floating Orb"
            btnToggleOrb.setBackgroundResource(R.drawable.btn_primary_gradient)
            btnToggleOrb.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
            txtHeroBadge.text = if (a11yOk && overlayOk && micOk && keyOk) "READY" else "SETUP"
            txtHeroBadge.setBackgroundResource(R.drawable.bg_pill_accent)
            txtHeroBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_cyan))
            txtOrbSummary.text = "Start the floating orb to control any installed app by voice or tap."
        }
    }

    private fun updatePill(view: TextView, ok: Boolean, okText: String, offText: String) {
        view.text = if (ok) okText else offText
        if (ok) {
            view.setBackgroundResource(R.drawable.bg_pill_ok)
            view.setTextColor(ContextCompat.getColor(this, R.color.accent_emerald))
        } else {
            view.setBackgroundResource(R.drawable.bg_pill_off)
            view.setTextColor(ContextCompat.getColor(this, R.color.accent_crimson))
        }
    }

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun isIgnoringBatteryOptimizations(): Boolean {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    private fun isAccessibilityEnabled(): Boolean {
        val expected = ComponentName(this, CommanderAccessibilityService::class.java)
            .flattenToString()
        val enabled = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        ) ?: return false

        val splitter = TextUtils.SimpleStringSplitter(':')
        splitter.setString(enabled)
        while (splitter.hasNext()) {
            val component = splitter.next()
            if (component.equals(expected, ignoreCase = true)) return true
        }
        return false
    }
}

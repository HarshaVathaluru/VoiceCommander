package com.voicecommander.android

import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.math.abs

/**
 * Always-available draggable floating orb overlay (v2.0).
 * Supports:
 *  - Tap orb -> smoothly toggles 3-option quick menu (Continuous Listening, Wake Screen on Name, Confirm Before Send).
 *  - Long-press orb / notification "Listen" / custom Wake Name -> voice command recognition.
 *  - Follow-up conversation session with user-configurable timeout.
 *  - Screen-off wake standby (when opted in) with WakeActivity screen wake + official unlock prompt.
 *  - Incoming call detection & official TelecomManager answer/reject.
 *  - Media-aware wake filtering (tightens match when video/music plays on phone speaker).
 *  - Duplicate command suppression, execution timeout, exponential backoff, watchdog recovery, anti-echo TTS pause.
 */
class FloatingOrbService : Service() {

    companion object {
        private const val CHANNEL_ID = "voice_commander_orb"
        private const val NOTIF_ID = 4102
        private const val WAKE_LOCK_TIMEOUT_MS = 9L * 60L * 1000L
        private const val WATCHDOG_MS = 25_000L
        private const val COMMAND_TIMEOUT_MS = 28_000L
        private const val DUPLICATE_WINDOW_MS = 2_500L

        const val ACTION_RELOAD_SETTINGS = "com.voicecommander.android.RELOAD_SETTINGS"
        const val ACTION_STOP_SERVICE = "com.voicecommander.android.STOP_ORB"
        const val ACTION_LISTEN_NOW = "com.voicecommander.android.LISTEN_NOW"
        const val ACTION_STATE_CHANGED = "com.voicecommander.android.STATE_CHANGED"

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        var isWakeActive: Boolean = false
            private set

        @Volatile
        var lastStatusText: String = "Idle"
            private set
    }

    private enum class ListenMode {
        IDLE,
        WAKE_STANDBY,
        ACTIVE_COMMAND,
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var windowManager: WindowManager? = null
    private var orbView: View? = null
    private var orbParams: WindowManager.LayoutParams? = null
    private var orbRing: View? = null
    private var orbCore: FrameLayout? = null
    private var orbIcon: ImageView? = null
    private var orbGlyph: TextView? = null
    private var ringAnimator: ObjectAnimator? = null

    private var menuView: View? = null
    private var menuParams: WindowManager.LayoutParams? = null
    private var menuPillContinuous: TextView? = null
    private var menuPillScreenWake: TextView? = null
    private var menuPillConfirmSend: TextView? = null
    private var isMenuOpen = false

    private var speechRecognizer: SpeechRecognizer? = null
    private var activeSessionId: Long = 0L
    private var listenMode: ListenMode = ListenMode.IDLE
    private var isBusy = false
    private var isDestroyedFlag = false
    private var isScreenInteractive = true
    private var wakeMatchedInUtterance = false
    private var consecutiveErrors = 0
    private var onDeviceFailureCount = 0
    private var allowOnDeviceStandby = true
    private var currentSessionUsedOnDevice = false

    private var followUpDeadlineMs: Long = 0L
    private var lastCommandNorm: String = ""
    private var lastCommandAtMs: Long = 0L

    private var pendingWakeRestart: Runnable? = null
    private var watchdogRunnable: Runnable? = null
    private var longPressRunnable: Runnable? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var screenReceiverRegistered = false

    // User preferences (loaded dynamically from SharedPreferences — zero hardcoded wake word/timeout)
    private var wakeWordEnabled: Boolean = false
    private var wakeWord: String = ""
    private var continuousMode: Boolean = false
    private var screenOffWakeEnabled: Boolean = false
    private var confirmBeforeSend: Boolean = true
    private var followUpTimeoutSec: Int = 30
    private var preferredLanguage: String = "auto"
    private var llmConfig: LlmConfig = LlmConfig()
    private var homeConfigured: Boolean = false
    private var ttsEnabled: Boolean = false
    private var ttsVoiceId: String = ""
    private var ttsPitch: Float = VoiceReplyManager.DEFAULT_PITCH
    private var ttsRate: Float = VoiceReplyManager.DEFAULT_RATE

    private lateinit var appLauncher: AppLauncher
    private lateinit var deviceStatus: DeviceStatusProvider
    private lateinit var planner: GeminiPlanner
    private lateinit var executor: ActionExecutor
    private lateinit var voiceReply: VoiceReplyManager
    private lateinit var callController: CallController
    private lateinit var audioProcessor: AudioSignalProcessor

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    isScreenInteractive = false
                    dismissMenu()
                    if (screenOffWakeEnabled && wakeWordEnabled) {
                        acquireWakeLockIfNeeded()
                        lastStatusText = "Screen-off standby for \"$wakeWord\""
                        if (!isBusy && listenMode != ListenMode.WAKE_STANDBY) {
                            consecutiveErrors = 0
                            scheduleIdleOrWakeState(initialDelayMs = 150L)
                        }
                    } else {
                        cancelWatchdog()
                        cancelPendingWakeRestart()
                        destroySpeechRecognizer()
                        releaseWakeLock()
                        lastStatusText = "Paused (screen off)"
                    }
                }
                Intent.ACTION_SCREEN_ON,
                Intent.ACTION_USER_PRESENT -> {
                    val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                    isScreenInteractive = pm.isInteractive
                    val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
                    if (isScreenInteractive && (!km.isKeyguardLocked || (screenOffWakeEnabled && wakeWordEnabled))) {
                        consecutiveErrors = 0
                        if (wakeWordEnabled && !isBusy && listenMode != ListenMode.ACTIVE_COMMAND) {
                            acquireWakeLockIfNeeded()
                            if (listenMode != ListenMode.WAKE_STANDBY) {
                                scheduleIdleOrWakeState(initialDelayMs = 120L)
                            }
                        }
                    } else if (isScreenInteractive && wakeWordEnabled) {
                        lastStatusText = "Waiting for unlock"
                    }
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        isDestroyedFlag = false
        lastStatusText = "Starting..."

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        isScreenInteractive = pm.isInteractive

        appLauncher = AppLauncher(this)
        deviceStatus = DeviceStatusProvider(this)
        planner = GeminiPlanner()
        executor = ActionExecutor(this, appLauncher, deviceStatus)
        voiceReply = VoiceReplyManager(this)
        audioProcessor = AudioSignalProcessor(this)
        callController = CallController(this) { state, ringing ->
            mainHandler.post { onCallStateChanged(state, ringing) }
        }
        callController.startMonitoring()

        loadSettings()
        startForegroundSafely()
        registerScreenReceiver()

        if (!Settings.canDrawOverlays(this)) {
            showToast("Grant Overlay permission to show the floating orb.")
            stopSelf()
            return
        }

        attachOrbOverlay()
        acquireWakeLockIfNeeded()
        scheduleIdleOrWakeState(initialDelayMs = 350L)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_SERVICE -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_LISTEN_NOW -> {
                dismissMenu()
                if (::voiceReply.isInitialized) voiceReply.stop()
                if (!isBusy) {
                    consecutiveErrors = 0
                    activateFollowUpWindow()
                    startListening(ListenMode.ACTIVE_COMMAND)
                }
            }
            ACTION_RELOAD_SETTINGS -> {
                loadSettings()
                callController.startMonitoring()
                consecutiveErrors = 0
                refreshMenuPills()
                updateNotification()
                if (wakeWordEnabled) {
                    acquireWakeLockIfNeeded()
                } else if (!continuousMode) {
                    releaseWakeLock()
                }
                if (!isBusy && listenMode != ListenMode.ACTIVE_COMMAND) {
                    scheduleIdleOrWakeState(initialDelayMs = 250L)
                }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        isDestroyedFlag = true
        isRunning = false
        isWakeActive = false
        lastStatusText = "Stopped"
        cancelWatchdog()
        cancelPendingWakeRestart()
        cancelLongPress()
        unregisterScreenReceiver()
        releaseWakeLock()
        if (::callController.isInitialized) callController.stopMonitoring()
        if (::voiceReply.isInitialized) voiceReply.shutdown()
        serviceScope.cancel()
        mainHandler.post {
            stopRingPulse()
            destroySpeechRecognizer()
            dismissMenu()
            removeOrbOverlay()
        }
        broadcastStateChanged()
        super.onDestroy()
    }

    private fun onCallStateChanged(state: String, ringing: Boolean) {
        if (isDestroyedFlag) return
        if (ringing) {
            lastStatusText = "Incoming call — say answer or reject"
            if (!isBusy && (wakeWordEnabled || continuousMode)) {
                vibratePulse(60L)
                activateFollowUpWindow()
                // Brief settle delay so Android's ringtone audio policy finishes switching
                mainHandler.postDelayed({
                    if (!isDestroyedFlag && !isBusy && callController.currentCallState == "ringing") {
                        startListening(ListenMode.ACTIVE_COMMAND)
                    }
                }, 280L)
            }
        } else if (state == "idle" && !isBusy && listenMode != ListenMode.WAKE_STANDBY) {
            scheduleIdleOrWakeState(initialDelayMs = 450L)
        }
    }

    private fun registerScreenReceiver() {
        if (screenReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        ContextCompat.registerReceiver(this, screenReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        screenReceiverRegistered = true
    }

    private fun unregisterScreenReceiver() {
        if (!screenReceiverRegistered) return
        try {
            unregisterReceiver(screenReceiver)
        } catch (_: Exception) {
        }
        screenReceiverRegistered = false
    }

    @SuppressLint("WakelockTimeout")
    private fun acquireWakeLockIfNeeded() {
        if (!wakeWordEnabled || isDestroyedFlag) return
        if (!isScreenInteractive && !screenOffWakeEnabled) return
        try {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "VoiceCommander::WakeStandby")
                    .apply { setReferenceCounted(false) }
            }
            wakeLock?.let { wl ->
                if (!wl.isHeld) {
                    wl.acquire(WAKE_LOCK_TIMEOUT_MS)
                }
            }
        } catch (_: Exception) {
        }
    }

    @Suppress("DEPRECATION")
    private fun wakeScreen(requestUnlock: Boolean = false): Pair<ExecutionStatus, String> {
        return try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
            if (!pm.isInteractive) {
                val screenLock = pm.newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                        PowerManager.ACQUIRE_CAUSES_WAKEUP or
                        PowerManager.ON_AFTER_RELEASE,
                    "VoiceCommander::ScreenWake",
                )
                screenLock.acquire(4_000L)
                isScreenInteractive = true
            }
            val shouldOpenActivity = !pm.isInteractive || (requestUnlock && km.isKeyguardLocked)
            if (shouldOpenActivity || requestUnlock) {
                val wakeIntent = Intent(this, WakeActivity::class.java).apply {
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP or
                            Intent.FLAG_ACTIVITY_NO_ANIMATION,
                    )
                    putExtra(WakeActivity.EXTRA_REQUEST_UNLOCK, requestUnlock)
                }
                startActivity(wakeIntent)
            }
            when {
                requestUnlock && km.isKeyguardLocked ->
                    ExecutionStatus.PARTIAL_SUCCESS to "Screen awake — please unlock with your device authentication."
                requestUnlock ->
                    ExecutionStatus.SUCCESS to "Your phone is already unlocked."
                else ->
                    ExecutionStatus.SUCCESS to "Phone screen is awake."
            }
        } catch (e: Exception) {
            ExecutionStatus.FAILED to "Could not wake screen: ${e.localizedMessage ?: "unknown error"}"
        }
    }

    private fun releaseWakeLock() {
        try {
            wakeLock?.let { wl ->
                if (wl.isHeld) wl.release()
            }
        } catch (_: Exception) {
        }
    }

    private fun loadSettings() {
        val prefs = getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE)
        wakeWord = prefs.getString(MainActivity.KEY_WAKE_NAME, "").orEmpty().trim()
        wakeWordEnabled = prefs.getBoolean(MainActivity.KEY_WAKE_ENABLED, false) && wakeWord.isNotEmpty()
        isWakeActive = wakeWordEnabled
        continuousMode = prefs.getBoolean(MainActivity.KEY_CONTINUOUS_MODE, false)
        screenOffWakeEnabled = prefs.getBoolean(MainActivity.KEY_SCREEN_OFF_WAKE, false)
        confirmBeforeSend = prefs.getBoolean(MainActivity.KEY_CONFIRM_SEND, true)
        followUpTimeoutSec = prefs.getInt(MainActivity.KEY_FOLLOWUP_TIMEOUT_SEC, 30).coerceIn(5, 300)
        preferredLanguage = prefs.getString(MainActivity.KEY_LANGUAGE_TAG, "auto").orEmpty().ifBlank { "auto" }
        homeConfigured = prefs.getString(MainActivity.KEY_HOME_ADDRESS, "").orEmpty().isNotBlank()
        llmConfig = LlmConfig(
            provider = prefs.getString(MainActivity.KEY_LLM_PROVIDER, "gemini").orEmpty().ifBlank { "gemini" },
            baseUrl = prefs.getString(MainActivity.KEY_LLM_BASE_URL, "").orEmpty(),
            modelOverride = prefs.getString(MainActivity.KEY_LLM_MODEL, "").orEmpty(),
        )
        ttsEnabled = prefs.getBoolean(MainActivity.KEY_TTS_ENABLED, false)
        ttsVoiceId = prefs.getString(MainActivity.KEY_TTS_VOICE_NAME, "").orEmpty()
        ttsPitch = prefs.getFloat(MainActivity.KEY_TTS_PITCH, VoiceReplyManager.DEFAULT_PITCH)
            .coerceIn(0.6f, 1.6f)
        ttsRate = prefs.getFloat(MainActivity.KEY_TTS_RATE, VoiceReplyManager.DEFAULT_RATE)
            .coerceIn(0.6f, 1.6f)
    }

    private fun applySettingChange(setting: String, enabled: Boolean): Pair<ExecutionStatus, String> {
        val prefs = getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE)
        return when (setting) {
            "continuous_listening", "continuous", "follow_up" -> {
                continuousMode = enabled
                prefs.edit().putBoolean(MainActivity.KEY_CONTINUOUS_MODE, enabled).apply()
                if (enabled) {
                    activateFollowUpWindow()
                } else {
                    followUpDeadlineMs = 0L
                }
                refreshMenuPills()
                broadcastStateChanged()
                ExecutionStatus.SUCCESS to if (enabled) {
                    "Continuous listening turned on."
                } else {
                    "Continuous listening turned off. Wake word stays active."
                }
            }
            "screen_off_wake", "wake_screen" -> {
                screenOffWakeEnabled = enabled
                prefs.edit().putBoolean(MainActivity.KEY_SCREEN_OFF_WAKE, enabled).apply()
                if (enabled && wakeWordEnabled) acquireWakeLockIfNeeded()
                refreshMenuPills()
                broadcastStateChanged()
                ExecutionStatus.SUCCESS to "Wake screen on wake name turned ${if (enabled) "on" else "off"}."
            }
            "confirm_before_send", "confirm_send" -> {
                confirmBeforeSend = enabled
                prefs.edit().putBoolean(MainActivity.KEY_CONFIRM_SEND, enabled).apply()
                refreshMenuPills()
                broadcastStateChanged()
                ExecutionStatus.SUCCESS to "Confirm before send turned ${if (enabled) "on" else "off"}."
            }
            "voice_reply", "speak_back" -> {
                ttsEnabled = enabled
                prefs.edit().putBoolean(MainActivity.KEY_TTS_ENABLED, enabled).apply()
                broadcastStateChanged()
                ExecutionStatus.SUCCESS to "Friendly voice reply turned ${if (enabled) "on" else "off"}."
            }
            "hands_free", "wake_word" -> {
                if (enabled && wakeWord.isEmpty()) {
                    return ExecutionStatus.NEEDS_CLARIFICATION to "Set a custom wake name inside Voice Commander first."
                }
                wakeWordEnabled = enabled
                isWakeActive = enabled
                prefs.edit().putBoolean(MainActivity.KEY_WAKE_ENABLED, enabled).apply()
                if (enabled) acquireWakeLockIfNeeded() else releaseWakeLock()
                updateNotification()
                broadcastStateChanged()
                ExecutionStatus.SUCCESS to "Hands-free wake word turned ${if (enabled) "on" else "off"}."
            }
            else -> ExecutionStatus.FAILED to "Unknown setting: $setting"
        }
    }

    private fun broadcastStateChanged() {
        try {
            sendBroadcast(Intent(ACTION_STATE_CHANGED).setPackage(packageName))
        } catch (_: Exception) {
        }
    }

    private fun activateFollowUpWindow() {
        followUpDeadlineMs = System.currentTimeMillis() + (followUpTimeoutSec * 1000L)
    }

    private fun isFollowUpActive(): Boolean =
        continuousMode && System.currentTimeMillis() < followUpDeadlineMs

    private fun buildNotification(): Notification {
        createNotificationChannel()
        val openIntent = PendingIntent.getActivity(
            this,
            10,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            this,
            11,
            Intent(this, FloatingOrbService::class.java).apply { action = ACTION_STOP_SERVICE },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val listenIntent = PendingIntent.getService(
            this,
            12,
            Intent(this, FloatingOrbService::class.java).apply { action = ACTION_LISTEN_NOW },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val subtitle = when {
            isFollowUpActive() -> "Follow-up listening active (${followUpTimeoutSec}s timeout)"
            wakeWordEnabled -> "Hands-free listening for \"$wakeWord\""
            else -> "Tap orb for quick controls · Long-press to speak"
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Voice Commander Active")
            .setContentText(subtitle)
            .setSmallIcon(R.drawable.ic_stat_voice)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(0, "Listen", listenIntent)
            .addAction(0, "Stop", stopIntent)
            .build()
    }

    private fun startForegroundSafely() {
        val notification = buildNotification()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                startForeground(NOTIF_ID, notification)
            }
        } catch (_: Exception) {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun updateNotification() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIF_ID, buildNotification())
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Voice Commander Orb",
                NotificationManager.IMPORTANCE_LOW,
            )
            manager.createNotificationChannel(channel)
        }
    }

    @SuppressLint("InflateParams", "ClickableViewAccessibility")
    private fun attachOrbOverlay() {
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val view = LayoutInflater.from(this).inflate(R.layout.view_floating_orb, null)
        orbView = view
        orbRing = view.findViewById(R.id.orbRing)
        orbCore = view.findViewById(R.id.orbCore)
        orbIcon = view.findViewById(R.id.orbIcon)
        orbGlyph = view.findViewById(R.id.orbGlyph)

        val dm = resources.displayMetrics
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dm.widthPixels - 180
            y = (dm.heightPixels * 0.42f).toInt()
        }
        orbParams = params

        var startX = 0
        var startY = 0
        var touchX = 0f
        var touchY = 0f
        var moved = false
        var longPressed = false

        view.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x
                    startY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    moved = false
                    longPressed = false
                    cancelLongPress()
                    val lp = Runnable {
                        if (!moved && !isDestroyedFlag) {
                            longPressed = true
                            dismissMenu()
                            vibratePulse(38L)
                            if (::voiceReply.isInitialized) voiceReply.stop()
                            if (!isBusy) {
                                consecutiveErrors = 0
                                activateFollowUpWindow()
                                startListening(ListenMode.ACTIVE_COMMAND)
                            }
                        }
                    }
                    longPressRunnable = lp
                    mainHandler.postDelayed(lp, 480L)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchX).toInt()
                    val dy = (event.rawY - touchY).toInt()
                    if (abs(dx) > 12 || abs(dy) > 12) {
                        moved = true
                        cancelLongPress()
                        if (isMenuOpen) dismissMenu()
                    }
                    params.x = startX + dx
                    params.y = startY + dy
                    try {
                        windowManager?.updateViewLayout(view, params)
                    } catch (_: Exception) {
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    cancelLongPress()
                    if (!moved && !longPressed) {
                        toggleQuickMenu()
                    } else if (moved) {
                        val screenW = resources.displayMetrics.widthPixels
                        val edgeMargin = 16
                        val viewW = view.width.coerceAtLeast(150)
                        params.x = if (params.x + viewW / 2 < screenW / 2) {
                            edgeMargin
                        } else {
                            (screenW - viewW - edgeMargin).coerceAtLeast(edgeMargin)
                        }
                        try {
                            windowManager?.updateViewLayout(view, params)
                        } catch (_: Exception) {
                        }
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    cancelLongPress()
                    false
                }
                else -> false
            }
        }

        windowManager?.addView(view, params)
        updateOrbVisual(ListenMode.IDLE)
    }

    private fun cancelLongPress() {
        longPressRunnable?.let { mainHandler.removeCallbacks(it) }
        longPressRunnable = null
    }

    @SuppressLint("InflateParams")
    private fun toggleQuickMenu() {
        if (isMenuOpen) {
            dismissMenu()
            return
        }
        val wm = windowManager ?: return
        val op = orbParams ?: return
        val dm = resources.displayMetrics
        val density = dm.density
        val menuW = (256 * density).toInt()
        val menuH = (176 * density).toInt()

        val view = LayoutInflater.from(this).inflate(R.layout.view_orb_menu, null)
        menuView = view

        val rowContinuous = view.findViewById<View>(R.id.menuRowContinuous)
        val rowScreenWake = view.findViewById<View>(R.id.menuRowScreenWake)
        val rowConfirmSend = view.findViewById<View>(R.id.menuRowConfirmSend)
        menuPillContinuous = view.findViewById(R.id.menuPillContinuous)
        menuPillScreenWake = view.findViewById(R.id.menuPillScreenWake)
        menuPillConfirmSend = view.findViewById(R.id.menuPillConfirmSend)

        refreshMenuPills()

        rowContinuous.setOnClickListener {
            vibratePulse(18L)
            val (_, msg) = applySettingChange("continuous_listening", !continuousMode)
            showToast(msg)
            if (continuousMode && !isBusy) {
                dismissMenu()
                startListening(ListenMode.ACTIVE_COMMAND)
            }
        }

        rowScreenWake.setOnClickListener {
            vibratePulse(18L)
            val (_, msg) = applySettingChange("screen_off_wake", !screenOffWakeEnabled)
            showToast(msg)
        }

        rowConfirmSend.setOnClickListener {
            vibratePulse(18L)
            val (_, msg) = applySettingChange("confirm_before_send", !confirmBeforeSend)
            showToast(msg)
        }

        val orbW = orbView?.width?.takeIf { it > 0 } ?: (76 * density).toInt()
        val openOnLeft = op.x + orbW / 2 > dm.widthPixels / 2
        val targetX = if (openOnLeft) {
            (op.x - menuW - (8 * density).toInt()).coerceAtLeast((12 * density).toInt())
        } else {
            (op.x + orbW + (8 * density).toInt()).coerceAtMost(dm.widthPixels - menuW - (12 * density).toInt())
        }
        val targetY = op.y.coerceIn((64 * density).toInt(), (dm.heightPixels - menuH - (48 * density).toInt()).coerceAtLeast(64))

        val mp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = targetX
            y = targetY
        }
        menuParams = mp

        view.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_OUTSIDE) {
                dismissMenu()
                true
            } else {
                false
            }
        }

        view.alpha = 0f
        view.scaleX = 0.88f
        view.scaleY = 0.88f
        try {
            wm.addView(view, mp)
            isMenuOpen = true
            view.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(160L).start()
        } catch (_: Exception) {
            menuView = null
            isMenuOpen = false
        }
    }

    private fun refreshMenuPills() {
        mainHandler.post {
            menuPillContinuous?.let { stylePill(it, continuousMode) }
            menuPillScreenWake?.let { stylePill(it, screenOffWakeEnabled) }
            menuPillConfirmSend?.let { stylePill(it, confirmBeforeSend) }
        }
    }

    private fun stylePill(pill: TextView, on: Boolean) {
        pill.text = if (on) "ON" else "OFF"
        pill.setBackgroundResource(if (on) R.drawable.bg_pill_ok else R.drawable.bg_pill_off)
        pill.setTextColor(
            ContextCompat.getColor(this, if (on) R.color.accent_emerald else R.color.accent_crimson),
        )
    }

    private fun dismissMenu() {
        val view = menuView ?: return
        isMenuOpen = false
        menuView = null
        menuPillContinuous = null
        menuPillScreenWake = null
        menuPillConfirmSend = null
        try {
            view.animate().alpha(0f).scaleX(0.90f).scaleY(0.90f).setDuration(120L).withEndAction {
                try {
                    windowManager?.removeView(view)
                } catch (_: Exception) {
                }
            }.start()
        } catch (_: Exception) {
            try {
                windowManager?.removeView(view)
            } catch (_: Exception) {
            }
        }
    }

    private fun removeOrbOverlay() {
        val view = orbView ?: return
        try {
            windowManager?.removeView(view)
        } catch (_: Exception) {
        }
        orbView = null
        orbRing = null
        orbCore = null
        orbIcon = null
        orbGlyph = null
    }

    private fun isCanListenNow(): Boolean {
        if (isCallRinging()) return true
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        if (screenOffWakeEnabled && wakeWordEnabled) return true
        return pm.isInteractive && !km.isKeyguardLocked
    }

    private fun isCallRinging(): Boolean =
        ::callController.isInitialized && callController.currentCallState == "ringing"

    private fun scheduleNextAfterCommand() {
        if (isDestroyedFlag || isBusy) return
        if (isCallRinging()) {
            lastStatusText = "Incoming call — listening..."
            mainHandler.postDelayed({
                if (!isDestroyedFlag && !isBusy && isCallRinging()) {
                    startListening(ListenMode.ACTIVE_COMMAND)
                }
            }, 350L)
        } else if (isFollowUpActive()) {
            lastStatusText = "Follow-up listening..."
            updateNotification()
            mainHandler.postDelayed({
                if (!isDestroyedFlag && !isBusy && isFollowUpActive()) {
                    startListening(ListenMode.ACTIVE_COMMAND)
                } else {
                    scheduleIdleOrWakeState(initialDelayMs = 220L)
                }
            }, 260L)
        } else {
            followUpDeadlineMs = 0L
            scheduleIdleOrWakeState(initialDelayMs = 340L)
        }
    }

    private fun scheduleIdleOrWakeState(initialDelayMs: Long) {
        cancelPendingWakeRestart()
        if (isDestroyedFlag || isBusy) return

        if (wakeWordEnabled && wakeWord.isNotEmpty()) {
            if (!isCanListenNow()) {
                lastStatusText = "Paused until phone unlocks"
                updateOrbVisual(ListenMode.WAKE_STANDBY)
                return
            }
            acquireWakeLockIfNeeded()
            updateOrbVisual(ListenMode.WAKE_STANDBY)
            lastStatusText = "Listening for \"$wakeWord\""
            updateNotification()
            val task = Runnable {
                if (!isDestroyedFlag && !isBusy && wakeWordEnabled && isCanListenNow()) {
                    startListening(ListenMode.WAKE_STANDBY)
                }
            }
            pendingWakeRestart = task
            mainHandler.postDelayed(task, initialDelayMs)
        } else {
            destroySpeechRecognizer()
            listenMode = ListenMode.IDLE
            lastStatusText = "Ready (long-press orb to speak)"
            updateNotification()
            updateOrbVisual(ListenMode.IDLE)
        }
    }

    private fun cancelPendingWakeRestart() {
        pendingWakeRestart?.let { mainHandler.removeCallbacks(it) }
        pendingWakeRestart = null
    }

    private fun armWatchdog(sessionId: Long) {
        cancelWatchdog()
        val task = Runnable {
            if (isDestroyedFlag || isBusy || sessionId != activeSessionId) return@Runnable
            destroySpeechRecognizer()
            scheduleIdleOrWakeState(initialDelayMs = 800L)
        }
        watchdogRunnable = task
        mainHandler.postDelayed(task, WATCHDOG_MS)
    }

    private fun cancelWatchdog() {
        watchdogRunnable?.let { mainHandler.removeCallbacks(it) }
        watchdogRunnable = null
    }

    private fun createRecognizerForMode(mode: ListenMode): SpeechRecognizer {
        currentSessionUsedOnDevice = false
        if (mode == ListenMode.WAKE_STANDBY &&
            allowOnDeviceStandby &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
        ) {
            try {
                if (SpeechRecognizer.isOnDeviceRecognitionAvailable(this)) {
                    currentSessionUsedOnDevice = true
                    return SpeechRecognizer.createOnDeviceSpeechRecognizer(this)
                }
            } catch (_: Exception) {
                currentSessionUsedOnDevice = false
            }
        }
        return SpeechRecognizer.createSpeechRecognizer(this)
    }

    private fun startListening(mode: ListenMode) {
        if (isDestroyedFlag) return
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            lastStatusText = "Speech recognition unavailable"
            showToast("Speech recognition is not available on this device.")
            return
        }

        cancelWatchdog()
        cancelPendingWakeRestart()
        wakeMatchedInUtterance = false

        mainHandler.post {
            if (isDestroyedFlag) return@post
            destroySpeechRecognizer()

            val sessionId = ++activeSessionId
            listenMode = mode
            updateOrbVisual(mode)
            lastStatusText = if (mode == ListenMode.ACTIVE_COMMAND) {
                "Listening for command..."
            } else {
                "Listening for \"$wakeWord\""
            }

            val recognizer = try {
                createRecognizerForMode(mode)
            } catch (_: Exception) {
                lastStatusText = "Mic service unavailable — retrying"
                scheduleIdleOrWakeState(2500L)
                return@post
            }
            speechRecognizer = recognizer
            armWatchdog(sessionId)

            recognizer.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    if (sessionId != activeSessionId || isDestroyedFlag) return
                    consecutiveErrors = 0
                    updateOrbVisual(listenMode)
                }

                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}

                override fun onEndOfSpeech() {
                    if (sessionId != activeSessionId || isDestroyedFlag) return
                    if (listenMode == ListenMode.ACTIVE_COMMAND) {
                        setOrbActing()
                    }
                }

                override fun onError(error: Int) {
                    if (sessionId != activeSessionId || isDestroyedFlag) return
                    cancelWatchdog()
                    val currentMode = listenMode
                    val usedOnDevice = currentSessionUsedOnDevice
                    destroySpeechRecognizer()

                    if (isDestroyedFlag || isBusy) return

                    if (usedOnDevice && error in setOf(4, 5, 10, 11, 12, 13)) {
                        onDeviceFailureCount++
                        if (onDeviceFailureCount >= 2) {
                            allowOnDeviceStandby = false
                        }
                    }

                    if (currentMode == ListenMode.WAKE_STANDBY && wakeWordEnabled) {
                        if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                            lastStatusText = "Microphone permission needed"
                            showToast("Grant Microphone permission for hands-free listening.")
                            wakeWordEnabled = false
                            isWakeActive = false
                            releaseWakeLock()
                            updateOrbVisual(ListenMode.IDLE)
                            return
                        }

                        val isQuietNoMatch = error == SpeechRecognizer.ERROR_NO_MATCH ||
                            error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
                        val delayMs = if (isQuietNoMatch) {
                            consecutiveErrors = 0
                            260L
                        } else {
                            consecutiveErrors = (consecutiveErrors + 1).coerceAtMost(5)
                            lastStatusText = "${friendlyError(error)} — auto-recovering"
                            when (error) {
                                SpeechRecognizer.ERROR_RECOGNIZER_BUSY,
                                SpeechRecognizer.ERROR_AUDIO -> minOf(10_000L, 1400L * consecutiveErrors)
                                SpeechRecognizer.ERROR_NETWORK,
                                SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
                                SpeechRecognizer.ERROR_SERVER,
                                10, 11 -> minOf(10_000L, 1600L * consecutiveErrors)
                                else -> minOf(8_000L, 900L * consecutiveErrors)
                            }
                        }
                        scheduleIdleOrWakeState(delayMs)
                    } else {
                        val isQuietTimeout = error == SpeechRecognizer.ERROR_NO_MATCH ||
                            error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
                        if (isCallRinging()) {
                            val retryDelay = if (isQuietTimeout) 320L else 650L
                            mainHandler.postDelayed({
                                if (!isDestroyedFlag && !isBusy && isCallRinging()) {
                                    startListening(ListenMode.ACTIVE_COMMAND)
                                }
                            }, retryDelay)
                            return
                        }
                        if (isQuietTimeout && isFollowUpActive()) {
                            scheduleNextAfterCommand()
                            return
                        }
                        if (!isQuietTimeout && error != SpeechRecognizer.ERROR_CLIENT) {
                            val msg = friendlyError(error)
                            lastStatusText = msg
                            showToast(msg)
                        }
                        followUpDeadlineMs = 0L
                        scheduleIdleOrWakeState(380L)
                    }
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    if (sessionId != activeSessionId || isDestroyedFlag) return
                    if (listenMode != ListenMode.WAKE_STANDBY || wakeMatchedInUtterance) return
                    val partial = partialResults
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        ?.trim()
                        .orEmpty()
                    if (partial.isEmpty()) return

                    if (extractAfterWakeWord(partial, wakeWord) != null) {
                        wakeMatchedInUtterance = true
                        if (!isCallRinging()) {
                            wakeScreen(requestUnlock = false)
                        }
                        vibratePulse(42L)
                        updateOrbVisual(ListenMode.ACTIVE_COMMAND)
                    }
                }

                override fun onResults(results: Bundle?) {
                    if (sessionId != activeSessionId || isDestroyedFlag) return
                    cancelWatchdog()
                    consecutiveErrors = 0
                    val currentMode = listenMode
                    val spoken = results
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        ?.trim()
                        .orEmpty()

                    destroySpeechRecognizer()
                    if (isDestroyedFlag) return

                    if (currentMode == ListenMode.WAKE_STANDBY) {
                        val trailing = extractAfterWakeWord(spoken, wakeWord)
                        if (trailing != null) {
                            if (!wakeMatchedInUtterance) {
                                if (!isCallRinging()) {
                                    wakeScreen(requestUnlock = false)
                                }
                                vibratePulse(42L)
                            }
                            if (continuousMode) activateFollowUpWindow()
                            if (trailing.isNotBlank()) {
                                handleCommand(trailing)
                            } else {
                                mainHandler.postDelayed({
                                    if (!isDestroyedFlag && !isBusy) {
                                        startListening(ListenMode.ACTIVE_COMMAND)
                                    }
                                }, 180L)
                            }
                        } else {
                            scheduleIdleOrWakeState(260L)
                        }
                        return
                    }

                    if (spoken.isEmpty()) {
                        scheduleNextAfterCommand()
                        return
                    }
                    if (continuousMode) activateFollowUpWindow()
                    val cleaned = extractAfterWakeWord(spoken, wakeWord)?.takeIf { it.isNotBlank() } ?: spoken
                    handleCommand(cleaned)
                }

                override fun onEvent(eventType: Int, params: Bundle?) {}
            })

            val localeTag = when {
                preferredLanguage != "auto" && preferredLanguage.isNotBlank() -> preferredLanguage
                else -> Locale.getDefault().toLanguageTag().trim()
            }
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                if (localeTag.isNotEmpty() && !localeTag.equals("und", ignoreCase = true)) {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, localeTag)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, localeTag)
                }
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, mode == ListenMode.WAKE_STANDBY)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, if (mode == ListenMode.WAKE_STANDBY) 1300L else 1700L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, if (mode == ListenMode.WAKE_STANDBY) 1000L else 1400L)
            }
            try {
                recognizer.startListening(intent)
            } catch (_: Exception) {
                cancelWatchdog()
                destroySpeechRecognizer()
                scheduleIdleOrWakeState(1600L)
            }
        }
    }

    private fun destroySpeechRecognizer() {
        activeSessionId++
        val old = speechRecognizer
        speechRecognizer = null
        if (old != null) {
            try {
                old.destroy()
            } catch (_: Exception) {
            }
        }
        if (!isBusy && listenMode != ListenMode.IDLE) {
            listenMode = ListenMode.IDLE
        }
    }

    private fun handleCommand(command: String) {
        val normCmd = normalizeTokens(command).joinToString(" ")
        val now = System.currentTimeMillis()
        if (normCmd.isNotEmpty() && normCmd == lastCommandNorm && now - lastCommandAtMs < DUPLICATE_WINDOW_MS) {
            scheduleNextAfterCommand()
            return
        }
        lastCommandNorm = normCmd
        lastCommandAtMs = now

        val apiKey = SecureKeyStore.loadApiKey(this)
        if (apiKey.isEmpty()) {
            lastStatusText = "API key missing"
            showToast("Open Voice Commander and save your encrypted API key first.")
            scheduleIdleOrWakeState(800L)
            return
        }

        loadSettings()
        ConversationMemory.record(this, role = "user", text = command, languageTag = preferredLanguage.takeIf { it != "auto" }.orEmpty())

        cancelWatchdog()
        cancelPendingWakeRestart()
        isBusy = true
        lastStatusText = "Running: $command"
        setOrbActing()

        serviceScope.launch {
            var shouldWaitForSpeech = false
            try {
                val outcome = withTimeoutOrNull(COMMAND_TIMEOUT_MS) {
                    val a11y = CommanderAccessibilityService.instance
                    val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
                    val audioEnv = audioProcessor.inspect()
                    val settingsSummary =
                        "continuous=$continuousMode, screen_off_wake=$screenOffWakeEnabled, confirm_send=$confirmBeforeSend, speak_back=$ttsEnabled, hands_free=$wakeWordEnabled"

                    val mnl = MediaNotificationListener.instance
                    val plan = planner.plan(
                        apiKey = apiKey,
                        config = llmConfig,
                        command = command,
                        installedApps = appLauncher.listInstalledApps(),
                        activePackage = a11y?.getActivePackage().orEmpty(),
                        screenNodes = a11y?.readScreenNodes().orEmpty(),
                        deviceSummary = deviceStatus.getSummary(),
                        callStateSummary = callController.getDetailedStateSummary(),
                        mediaSessionSummary = mnl?.getActiveMediaSummary().orEmpty().ifBlank { "none" },
                        callNotifActions = mnl?.getActiveCallNotificationActions().orEmpty(),
                        audioSummary = audioEnv.toSummary(),
                        screenLocked = km?.isKeyguardLocked == true,
                        settingsSummary = settingsSummary,
                        memorySummary = ConversationMemory.formatForPrompt(this@FloatingOrbService),
                        preferredLanguage = preferredLanguage,
                        homeConfigured = homeConfigured,
                        friendlyVoiceReply = ttsEnabled,
                    )

                    if (!plan.ok) {
                        return@withTimeoutOrNull Triple(plan.message, ExecutionStatus.FAILED, plan.replyLang)
                    }

                    val result = executor.execute(
                        steps = plan.steps,
                        confirmBeforeSend = confirmBeforeSend,
                        callController = callController,
                        onSettingChange = { setting, enabled -> applySettingChange(setting, enabled) },
                        onWakeOrUnlock = { requestUnlock -> wakeScreen(requestUnlock) },
                    ) { _, prompt ->
                        confirmViaOverlayDialog(prompt)
                    }

                    val onlyConversational = plan.steps.all { it.action == "respond" || it.action == "ask_user" }
                    val summary = when {
                        result.status == ExecutionStatus.SUCCESS && onlyConversational && plan.message.isNotBlank() ->
                            plan.message
                        result.status == ExecutionStatus.SUCCESS && ttsEnabled && plan.message.isNotBlank() ->
                            plan.message
                        else ->
                            result.summary.ifBlank { plan.message }
                    }
                    Triple(summary, result.status, plan.replyLang)
                }

                val summary = outcome?.first ?: "Command timed out — please try again."
                val status = outcome?.second ?: ExecutionStatus.FAILED
                val replyLang = outcome?.third.orEmpty()

                ConversationMemory.record(
                    this@FloatingOrbService,
                    role = "assistant",
                    text = summary,
                    status = status.name,
                    languageTag = replyLang,
                )

                lastStatusText = "[${status.name}] $summary"
                showToast(summary)
                if (ttsEnabled && summary.isNotBlank()) {
                    shouldWaitForSpeech = true
                    voiceReply.speak(summary, ttsVoiceId, ttsPitch, ttsRate, languageTag = replyLang) {
                        isBusy = false
                        scheduleNextAfterCommand()
                    }
                }
            } catch (e: Exception) {
                val msg = "Error: ${e.localizedMessage ?: "unknown"}"
                lastStatusText = msg
                showToast(msg)
            } finally {
                if (!shouldWaitForSpeech) {
                    isBusy = false
                    scheduleNextAfterCommand()
                }
            }
        }
    }

    private fun friendlyError(code: Int): String = when (code) {
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Voice network timeout"
        SpeechRecognizer.ERROR_NETWORK -> "Voice network issue"
        SpeechRecognizer.ERROR_AUDIO -> "Microphone busy"
        SpeechRecognizer.ERROR_SERVER -> "Speech service busy"
        SpeechRecognizer.ERROR_CLIENT -> "Speech client reset"
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "No speech detected"
        SpeechRecognizer.ERROR_NO_MATCH -> "Didn't catch that"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Recognizer busy"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Mic permission denied"
        10 -> "Speech rate limit"
        11 -> "Speech service disconnected"
        12, 13 -> "Offline voice pack unavailable"
        else -> "Voice error ($code)"
    }

    private suspend fun confirmViaOverlayDialog(prompt: String): Boolean =
        suspendCancellableCoroutine { cont ->
            mainHandler.post {
                try {
                    val themed = ContextThemeWrapper(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                    val dialog = AlertDialog.Builder(themed)
                        .setTitle("Confirm Action")
                        .setMessage(prompt)
                        .setCancelable(false)
                        .setPositiveButton("Allow") { _, _ ->
                            if (cont.isActive) cont.resume(true)
                        }
                        .setNegativeButton("Cancel") { _, _ ->
                            if (cont.isActive) cont.resume(false)
                        }
                        .create()
                    dialog.window?.apply {
                        setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
                        addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    }
                    dialog.show()
                } catch (_: Exception) {
                    showToast("Blocked sensitive action: confirm inside Voice Commander app.")
                    if (cont.isActive) cont.resume(false)
                }
            }
        }

    private fun updateOrbVisual(mode: ListenMode) {
        mainHandler.post {
            when (mode) {
                ListenMode.IDLE -> {
                    orbCore?.setBackgroundResource(R.drawable.bg_orb)
                    orbIcon?.visibility = View.VISIBLE
                    orbGlyph?.visibility = View.GONE
                    stopRingPulse()
                }
                ListenMode.WAKE_STANDBY -> {
                    orbCore?.setBackgroundResource(R.drawable.bg_orb_wake)
                    orbIcon?.visibility = View.VISIBLE
                    orbGlyph?.visibility = View.GONE
                    startRingPulse(durationMs = 2200L, maxScale = 1.12f, maxAlpha = 0.55f)
                }
                ListenMode.ACTIVE_COMMAND -> {
                    orbCore?.setBackgroundResource(R.drawable.bg_orb_listening)
                    orbIcon?.visibility = View.GONE
                    orbGlyph?.visibility = View.VISIBLE
                    orbGlyph?.text = "..."
                    startRingPulse(durationMs = 700L, maxScale = 1.24f, maxAlpha = 0.90f)
                }
            }
        }
    }

    private fun setOrbActing() {
        mainHandler.post {
            orbCore?.setBackgroundResource(R.drawable.bg_orb_acting)
            orbIcon?.visibility = View.GONE
            orbGlyph?.visibility = View.VISIBLE
            orbGlyph?.text = "ACT"
            startRingPulse(durationMs = 950L, maxScale = 1.18f, maxAlpha = 0.80f)
        }
    }

    private fun startRingPulse(durationMs: Long, maxScale: Float, maxAlpha: Float) {
        val ring = orbRing ?: return
        ringAnimator?.cancel()
        ring.scaleX = 1f
        ring.scaleY = 1f
        ring.alpha = 0.25f

        val sx = PropertyValuesHolder.ofFloat(View.SCALE_X, 0.96f, maxScale)
        val sy = PropertyValuesHolder.ofFloat(View.SCALE_Y, 0.96f, maxScale)
        val al = PropertyValuesHolder.ofFloat(View.ALPHA, 0.22f, maxAlpha)

        ringAnimator = ObjectAnimator.ofPropertyValuesHolder(ring, sx, sy, al).apply {
            duration = durationMs
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            start()
        }
    }

    private fun stopRingPulse() {
        ringAnimator?.cancel()
        ringAnimator = null
        orbRing?.apply {
            scaleX = 1f
            scaleY = 1f
            alpha = 0.35f
        }
    }

    private fun vibratePulse(ms: Long) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                vm.defaultVibrator.vibrate(
                    VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE),
                )
            } else {
                @Suppress("DEPRECATION")
                val v = getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                v.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
            }
        } catch (_: Exception) {
        }
    }

    private fun showToast(text: String) {
        mainHandler.post {
            Toast.makeText(applicationContext, text.take(120), Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * Media-aware wake-word extraction:
     *  - When media is playing over phone speaker (not headphones), or when wake word is very short (<= 3 chars),
     *    requires EXACT match at the very beginning of the utterance so video dialogue won't falsely trigger.
     *  - Otherwise allows tolerant fuzzy matching across the first few tokens.
     */
    private fun extractAfterWakeWord(transcript: String, configuredWake: String): String? {
        val wakeTokens = normalizeTokens(configuredWake)
        if (wakeTokens.isEmpty()) return null
        val spokenTokens = normalizeTokens(transcript)
        if (spokenTokens.size < wakeTokens.size) return null

        val env = audioProcessor.inspect()
        val strictMode = (env.isMediaPlaying && !env.usingHeadsetOrBluetooth) ||
            (wakeTokens.size == 1 && wakeTokens[0].length <= 3)

        val maxStart = if (strictMode) 0 else (spokenTokens.size - wakeTokens.size).coerceAtMost(3)
        for (start in 0..maxStart) {
            var matched = true
            for (i in wakeTokens.indices) {
                val ok = if (strictMode) {
                    spokenTokens[start + i] == wakeTokens[i]
                } else {
                    fuzzyWordMatch(spokenTokens[start + i], wakeTokens[i])
                }
                if (!ok) {
                    matched = false
                    break
                }
            }
            if (matched) {
                return spokenTokens.drop(start + wakeTokens.size).joinToString(" ").trim()
            }
        }
        return null
    }

    private fun fuzzyWordMatch(actual: String, target: String): Boolean {
        if (actual == target) return true
        val maxDist = when {
            target.length <= 3 -> 0
            target.length <= 6 -> 1
            else -> 2
        }
        if (abs(actual.length - target.length) > maxDist) return false
        return levenshtein(actual, target) <= maxDist
    }

    private fun levenshtein(a: String, b: String): Int {
        val dp = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            var prev = dp[0]
            dp[0] = i
            for (j in 1..b.length) {
                val temp = dp[j]
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                dp[j] = minOf(dp[j] + 1, dp[j - 1] + 1, prev + cost)
                prev = temp
            }
        }
        return dp[b.length]
    }

    private fun normalizeTokens(input: String): List<String> =
        input.lowercase(Locale.ROOT)
            .replace(Regex("[^\\p{L}\\p{N}\\s]"), " ")
            .trim()
            .split(Regex("\\s+"))
            .filter { it.isNotEmpty() }
}

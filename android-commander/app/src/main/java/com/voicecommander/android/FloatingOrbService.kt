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
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.math.abs

/**
 * Always-available draggable floating orb overlay (v1.2).
 * Long-running stability features:
 *  - Session-ID guard prevents stale SpeechRecognizer callback races (fixes ERROR_CLIENT loops).
 *  - Exponential backoff & cooldown prevents Speech Service throttling (ERROR_RECOGNIZER_BUSY).
 *  - 25-second stuck-recognizer watchdog recovers silently if the system recognizer hangs.
 *  - Screen-state receiver pauses standby while screen is locked/off and resumes on wake/unlock.
 *  - Optional on-device recognizer for wake standby (API 31+) with automatic fallback.
 */
class FloatingOrbService : Service() {

    companion object {
        private const val CHANNEL_ID = "voice_commander_orb"
        private const val NOTIF_ID = 4102
        private const val WAKE_LOCK_TIMEOUT_MS = 9L * 60L * 1000L
        private const val WATCHDOG_MS = 25_000L

        const val ACTION_RELOAD_SETTINGS = "com.voicecommander.android.RELOAD_SETTINGS"
        const val ACTION_STOP_SERVICE = "com.voicecommander.android.STOP_ORB"
        const val ACTION_LISTEN_NOW = "com.voicecommander.android.LISTEN_NOW"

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
    private var orbRing: View? = null
    private var orbCore: FrameLayout? = null
    private var orbIcon: ImageView? = null
    private var orbGlyph: TextView? = null
    private var ringAnimator: ObjectAnimator? = null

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

    private var pendingWakeRestart: Runnable? = null
    private var watchdogRunnable: Runnable? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var screenReceiverRegistered = false

    private var wakeWordEnabled: Boolean = false
    private var wakeWord: String = ""
    private var continuousMode: Boolean = false
    private var screenOffWakeEnabled: Boolean = false
    private var confirmBeforeSend: Boolean = true
    private var continuousQuietCount: Int = 0
    private var ttsEnabled: Boolean = false
    private var ttsVoiceId: String = ""
    private var ttsPitch: Float = VoiceReplyManager.DEFAULT_PITCH
    private var ttsRate: Float = VoiceReplyManager.DEFAULT_RATE

    private lateinit var appLauncher: AppLauncher
    private lateinit var deviceStatus: DeviceStatusProvider
    private lateinit var planner: GeminiPlanner
    private lateinit var executor: ActionExecutor
    private lateinit var voiceReply: VoiceReplyManager

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    isScreenInteractive = false
                    if (screenOffWakeEnabled && wakeWordEnabled) {
                        // Keep standby alive so saying the user's custom wake name turns the screen ON
                        acquireWakeLockIfNeeded()
                        lastStatusText = "Screen-off wake active for \"$wakeWord\""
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

        loadWakeSettings()
        startForegroundSafely()
        registerScreenReceiver()

        if (!Settings.canDrawOverlays(this)) {
            showToast("Grant Overlay permission to show the floating orb.")
            stopSelf()
            return
        }

        attachOrbOverlay()
        acquireWakeLockIfNeeded()
        scheduleIdleOrWakeState(initialDelayMs = 500L)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_SERVICE -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_LISTEN_NOW -> {
                if (!isBusy) {
                    consecutiveErrors = 0
                    startListening(ListenMode.ACTIVE_COMMAND)
                }
            }
            ACTION_RELOAD_SETTINGS -> {
                loadWakeSettings()
                consecutiveErrors = 0
                updateNotification()
                if (wakeWordEnabled) {
                    acquireWakeLockIfNeeded()
                } else {
                    releaseWakeLock()
                }
                if (!isBusy && listenMode != ListenMode.ACTIVE_COMMAND) {
                    scheduleIdleOrWakeState(initialDelayMs = 350L)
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
        unregisterScreenReceiver()
        releaseWakeLock()
        if (::voiceReply.isInitialized) {
            voiceReply.shutdown()
        }
        serviceScope.cancel()
        mainHandler.post {
            stopRingPulse()
            destroySpeechRecognizer()
            removeOrbOverlay()
        }
        super.onDestroy()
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
    private fun wakeScreen() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (!pm.isInteractive) {
                val screenLock = pm.newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                        PowerManager.ACQUIRE_CAUSES_WAKEUP or
                        PowerManager.ON_AFTER_RELEASE,
                    "VoiceCommander::ScreenWake",
                )
                screenLock.acquire(4_000L)
                val wakeIntent = Intent(this, WakeActivity::class.java).apply {
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP or
                            Intent.FLAG_ACTIVITY_NO_ANIMATION,
                    )
                }
                startActivity(wakeIntent)
                isScreenInteractive = true
            }
        } catch (_: Exception) {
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

    private fun loadWakeSettings() {
        val prefs = getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE)
        wakeWord = prefs.getString(MainActivity.KEY_WAKE_NAME, "").orEmpty().trim()
        wakeWordEnabled = prefs.getBoolean(MainActivity.KEY_WAKE_ENABLED, false) && wakeWord.isNotEmpty()
        isWakeActive = wakeWordEnabled
        continuousMode = prefs.getBoolean(MainActivity.KEY_CONTINUOUS_MODE, false)
        screenOffWakeEnabled = prefs.getBoolean(MainActivity.KEY_SCREEN_OFF_WAKE, false)
        confirmBeforeSend = prefs.getBoolean(MainActivity.KEY_CONFIRM_SEND, true)
        ttsEnabled = prefs.getBoolean(MainActivity.KEY_TTS_ENABLED, false)
        ttsVoiceId = prefs.getString(MainActivity.KEY_TTS_VOICE_NAME, "").orEmpty()
        ttsPitch = prefs.getFloat(MainActivity.KEY_TTS_PITCH, VoiceReplyManager.DEFAULT_PITCH)
            .coerceIn(0.6f, 1.6f)
        ttsRate = prefs.getFloat(MainActivity.KEY_TTS_RATE, VoiceReplyManager.DEFAULT_RATE)
            .coerceIn(0.6f, 1.6f)
    }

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

        val subtitle = if (wakeWordEnabled) {
            "Hands-free listening for \"$wakeWord\""
        } else {
            "Tap the floating orb to speak a command"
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

        var startX = 0
        var startY = 0
        var touchX = 0f
        var touchY = 0f
        var moved = false

        view.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x
                    startY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchX).toInt()
                    val dy = (event.rawY - touchY).toInt()
                    if (abs(dx) > 12 || abs(dy) > 12) moved = true
                    params.x = startX + dx
                    params.y = startY + dy
                    try {
                        windowManager?.updateViewLayout(view, params)
                    } catch (_: Exception) {
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        onOrbTapped()
                    } else {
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
                else -> false
            }
        }

        windowManager?.addView(view, params)
        updateOrbVisual(ListenMode.IDLE)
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

    private fun onOrbTapped() {
        if (::voiceReply.isInitialized) {
            voiceReply.stop()
        }
        if (isBusy) {
            showToast("Still running the previous command.")
            return
        }
        consecutiveErrors = 0
        if (listenMode == ListenMode.ACTIVE_COMMAND) {
            cancelWatchdog()
            cancelPendingWakeRestart()
            destroySpeechRecognizer()
            scheduleIdleOrWakeState(initialDelayMs = 450L)
        } else {
            vibratePulse(28L)
            startListening(ListenMode.ACTIVE_COMMAND)
        }
    }

    private fun isCanListenNow(): Boolean {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        if (screenOffWakeEnabled && wakeWordEnabled) return true
        return pm.isInteractive && !km.isKeyguardLocked
    }

    private fun scheduleNextAfterCommand() {
        if (isDestroyedFlag || isBusy) return
        if (continuousMode) {
            lastStatusText = "Continuous listening..."
            mainHandler.postDelayed({
                if (!isDestroyedFlag && !isBusy && continuousMode) {
                    startListening(ListenMode.ACTIVE_COMMAND)
                }
            }, 260L)
        } else {
            scheduleIdleOrWakeState(initialDelayMs = 380L)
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
            lastStatusText = "Ready (tap orb)"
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
            // Recognizer hung silently — recycle cleanly without crashing
            destroySpeechRecognizer()
            scheduleIdleOrWakeState(initialDelayMs = 900L)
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

                    // Fall back cleanly if on-device model is missing or throttled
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
                            280L
                        } else {
                            consecutiveErrors = (consecutiveErrors + 1).coerceAtMost(5)
                            lastStatusText = "${friendlyError(error)} — auto-recovering"
                            when (error) {
                                SpeechRecognizer.ERROR_RECOGNIZER_BUSY,
                                SpeechRecognizer.ERROR_AUDIO -> minOf(10_000L, 1400L * consecutiveErrors)
                                SpeechRecognizer.ERROR_NETWORK,
                                SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
                                SpeechRecognizer.ERROR_SERVER,
                                10, // ERROR_TOO_MANY_REQUESTS
                                11 -> minOf(10_000L, 1600L * consecutiveErrors) // ERROR_SERVER_DISCONNECTED
                                else -> minOf(8_000L, 900L * consecutiveErrors)
                            }
                        }
                        scheduleIdleOrWakeState(delayMs)
                    } else {
                        val isQuietTimeout = error == SpeechRecognizer.ERROR_NO_MATCH ||
                            error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
                        if (isQuietTimeout && continuousMode) {
                            continuousQuietCount++
                            if (continuousQuietCount < 2) {
                                scheduleNextAfterCommand()
                                return
                            }
                            continuousQuietCount = 0
                            scheduleIdleOrWakeState(350L)
                            return
                        }
                        if (!isQuietTimeout && error != SpeechRecognizer.ERROR_CLIENT) {
                            val msg = friendlyError(error)
                            lastStatusText = msg
                            showToast(msg)
                        }
                        continuousQuietCount = 0
                        scheduleIdleOrWakeState(450L)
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
                        wakeScreen()
                        vibratePulse(45L)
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
                            continuousQuietCount = 0
                            if (!wakeMatchedInUtterance) {
                                wakeScreen()
                                vibratePulse(45L)
                            }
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
                            scheduleIdleOrWakeState(280L)
                        }
                        return
                    }

                    if (spoken.isEmpty()) {
                        scheduleNextAfterCommand()
                        return
                    }
                    continuousQuietCount = 0
                    val cleaned = extractAfterWakeWord(spoken, wakeWord)?.takeIf { it.isNotBlank() } ?: spoken
                    handleCommand(cleaned)
                }

                override fun onEvent(eventType: Int, params: Bundle?) {}
            })

            val localeTag = Locale.getDefault().toLanguageTag().trim()
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                if (localeTag.isNotEmpty() && !localeTag.equals("und", ignoreCase = true)) {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, localeTag)
                }
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, mode == ListenMode.WAKE_STANDBY)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                if (mode == ListenMode.WAKE_STANDBY) {
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1200L)
                }
            }
            try {
                recognizer.startListening(intent)
            } catch (_: Exception) {
                cancelWatchdog()
                destroySpeechRecognizer()
                scheduleIdleOrWakeState(1800L)
            }
        }
    }

    private fun destroySpeechRecognizer() {
        // Bump session ID first so any late binder callbacks from the old recognizer are ignored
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
        val prefs = getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE)
        val apiKey = prefs.getString(MainActivity.KEY_GEMINI_API, "").orEmpty().trim()
        if (apiKey.isEmpty()) {
            lastStatusText = "Gemini API key missing"
            showToast("Open Voice Commander and save your Gemini API key first.")
            scheduleIdleOrWakeState(900L)
            return
        }

        cancelWatchdog()
        cancelPendingWakeRestart()
        isBusy = true
        lastStatusText = "Running: $command"
        setOrbActing()

        serviceScope.launch {
            var shouldWaitForSpeech = false
            try {
                val a11y = CommanderAccessibilityService.instance
                val plan = planner.plan(
                    apiKey = apiKey,
                    command = command,
                    installedApps = appLauncher.listInstalledApps(),
                    activePackage = a11y?.getActivePackage().orEmpty(),
                    screenNodes = a11y?.readScreenNodes().orEmpty(),
                    deviceSummary = deviceStatus.getSummary(),
                    friendlyVoiceReply = ttsEnabled,
                )

                if (!plan.ok) {
                    lastStatusText = plan.message
                    showToast(plan.message)
                    if (ttsEnabled) {
                        shouldWaitForSpeech = true
                        voiceReply.speak(plan.message, ttsVoiceId, ttsPitch, ttsRate) {
                            isBusy = false
                            scheduleNextAfterCommand()
                        }
                    }
                    return@launch
                }

                val result = executor.execute(plan.steps, confirmBeforeSend = confirmBeforeSend) { _, prompt ->
                    confirmViaOverlayDialog(prompt)
                }
                val summary = if (ttsEnabled && plan.message.isNotBlank() && result.ok) {
                    plan.message
                } else {
                    result.summary.ifBlank { plan.message }
                }
                lastStatusText = summary
                showToast(summary)
                if (ttsEnabled && summary.isNotBlank()) {
                    shouldWaitForSpeech = true
                    voiceReply.speak(summary, ttsVoiceId, ttsPitch, ttsRate) {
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

    private fun extractAfterWakeWord(transcript: String, configuredWake: String): String? {
        val wakeTokens = normalizeTokens(configuredWake)
        if (wakeTokens.isEmpty()) return null
        val spokenTokens = normalizeTokens(transcript)
        if (spokenTokens.size < wakeTokens.size) return null

        val maxStart = (spokenTokens.size - wakeTokens.size).coerceAtMost(4)
        for (start in 0..maxStart) {
            var matched = true
            for (i in wakeTokens.indices) {
                if (!fuzzyWordMatch(spokenTokens[start + i], wakeTokens[i])) {
                    matched = false
                    break
                }
            }
            if (matched) {
                val after = spokenTokens.drop(start + wakeTokens.size)
                return after.joinToString(" ").trim()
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
            .replace(Regex("[^a-z0-9\\s]"), " ")
            .trim()
            .split(Regex("\\s+"))
            .filter { it.isNotEmpty() }
}

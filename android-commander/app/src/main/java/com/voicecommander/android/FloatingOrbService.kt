package com.voicecommander.android

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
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
 * Always-available draggable floating orb overlay.
 * Supports both:
 *  - Tap-to-talk (instant active command listening)
 *  - Optional Hands-Free Custom Wake Name (continuous standby listening for the user's chosen name)
 */
class FloatingOrbService : Service() {

    companion object {
        private const val CHANNEL_ID = "voice_commander_orb"
        private const val NOTIF_ID = 4102

        const val ACTION_RELOAD_SETTINGS = "com.voicecommander.android.RELOAD_SETTINGS"
        const val ACTION_STOP_SERVICE = "com.voicecommander.android.STOP_ORB"
        const val ACTION_LISTEN_NOW = "com.voicecommander.android.LISTEN_NOW"

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        var isWakeActive: Boolean = false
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
    private var listenMode: ListenMode = ListenMode.IDLE
    private var isBusy = false
    private var isDestroyedFlag = false
    private var wakeMatchedInUtterance = false
    private var pendingWakeRestart: Runnable? = null

    private var wakeWordEnabled: Boolean = false
    private var wakeWord: String = ""

    private lateinit var appLauncher: AppLauncher
    private lateinit var deviceStatus: DeviceStatusProvider
    private lateinit var planner: GeminiPlanner
    private lateinit var executor: ActionExecutor

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        isDestroyedFlag = false

        appLauncher = AppLauncher(this)
        deviceStatus = DeviceStatusProvider(this)
        planner = GeminiPlanner()
        executor = ActionExecutor(this, appLauncher, deviceStatus)

        loadWakeSettings()
        startForegroundSafely()

        if (!Settings.canDrawOverlays(this)) {
            showToast("Grant Overlay permission to show the floating orb.")
            stopSelf()
            return
        }

        attachOrbOverlay()
        scheduleIdleOrWakeState(initialDelayMs = 400L)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_SERVICE -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_LISTEN_NOW -> {
                if (!isBusy) startListening(ListenMode.ACTIVE_COMMAND)
            }
            ACTION_RELOAD_SETTINGS -> {
                loadWakeSettings()
                updateNotification()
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
        cancelPendingWakeRestart()
        serviceScope.cancel()
        mainHandler.post {
            stopRingPulse()
            destroySpeechRecognizer()
            removeOrbOverlay()
        }
        super.onDestroy()
    }

    private fun loadWakeSettings() {
        val prefs = getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE)
        wakeWord = prefs.getString(MainActivity.KEY_WAKE_NAME, "").orEmpty().trim()
        wakeWordEnabled = prefs.getBoolean(MainActivity.KEY_WAKE_ENABLED, false) && wakeWord.isNotEmpty()
        isWakeActive = wakeWordEnabled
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
                    windowManager?.updateViewLayout(view, params)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        onOrbTapped()
                    } else {
                        // Gently snap to nearest screen edge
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
        if (isBusy) {
            showToast("Still running the previous command.")
            return
        }
        if (listenMode == ListenMode.ACTIVE_COMMAND) {
            cancelPendingWakeRestart()
            destroySpeechRecognizer()
            scheduleIdleOrWakeState(initialDelayMs = 300L)
        } else {
            vibratePulse(28L)
            startListening(ListenMode.ACTIVE_COMMAND)
        }
    }

    private fun scheduleIdleOrWakeState(initialDelayMs: Long) {
        cancelPendingWakeRestart()
        if (isDestroyedFlag || isBusy) return

        if (wakeWordEnabled && wakeWord.isNotEmpty()) {
            updateOrbVisual(ListenMode.WAKE_STANDBY)
            val task = Runnable {
                if (!isDestroyedFlag && !isBusy && wakeWordEnabled) {
                    startListening(ListenMode.WAKE_STANDBY)
                }
            }
            pendingWakeRestart = task
            mainHandler.postDelayed(task, initialDelayMs)
        } else {
            destroySpeechRecognizer()
            listenMode = ListenMode.IDLE
            updateOrbVisual(ListenMode.IDLE)
        }
    }

    private fun cancelPendingWakeRestart() {
        pendingWakeRestart?.let { mainHandler.removeCallbacks(it) }
        pendingWakeRestart = null
    }

    private fun startListening(mode: ListenMode) {
        if (isDestroyedFlag) return
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            showToast("Speech recognition is not available on this device.")
            return
        }

        cancelPendingWakeRestart()
        wakeMatchedInUtterance = false

        mainHandler.post {
            if (isDestroyedFlag) return@post
            destroySpeechRecognizer()
            listenMode = mode
            updateOrbVisual(mode)

            val recognizer = SpeechRecognizer.createSpeechRecognizer(this)
            speechRecognizer = recognizer

            recognizer.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    updateOrbVisual(listenMode)
                }

                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}

                override fun onEndOfSpeech() {
                    if (listenMode == ListenMode.ACTIVE_COMMAND) {
                        setOrbActing()
                    }
                }

                override fun onError(error: Int) {
                    val currentMode = listenMode
                    destroySpeechRecognizer()

                    if (isDestroyedFlag || isBusy) return

                    if (currentMode == ListenMode.WAKE_STANDBY && wakeWordEnabled) {
                        val backoffMs = when (error) {
                            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                                showToast("Grant Microphone permission for hands-free listening.")
                                wakeWordEnabled = false
                                isWakeActive = false
                                updateOrbVisual(ListenMode.IDLE)
                                return
                            }
                            SpeechRecognizer.ERROR_RECOGNIZER_BUSY,
                            SpeechRecognizer.ERROR_AUDIO -> 1500L
                            SpeechRecognizer.ERROR_NETWORK,
                            SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
                            SpeechRecognizer.ERROR_SERVER -> 2000L
                            SpeechRecognizer.ERROR_NO_MATCH,
                            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> 450L
                            else -> 900L
                        }
                        scheduleIdleOrWakeState(backoffMs)
                    } else {
                        if (error != SpeechRecognizer.ERROR_NO_MATCH &&
                            error != SpeechRecognizer.ERROR_SPEECH_TIMEOUT &&
                            error != SpeechRecognizer.ERROR_CLIENT
                        ) {
                            showToast("Voice error ($error). Tap orb to retry.")
                        }
                        scheduleIdleOrWakeState(500L)
                    }
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    if (listenMode != ListenMode.WAKE_STANDBY || wakeMatchedInUtterance) return
                    val partial = partialResults
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        ?.trim()
                        .orEmpty()
                    if (partial.isEmpty()) return

                    if (extractAfterWakeWord(partial, wakeWord) != null) {
                        wakeMatchedInUtterance = true
                        vibratePulse(45L)
                        updateOrbVisual(ListenMode.ACTIVE_COMMAND)
                    }
                }

                override fun onResults(results: Bundle?) {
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
                            if (!wakeMatchedInUtterance) vibratePulse(45L)
                            if (trailing.isNotBlank()) {
                                handleCommand(trailing)
                            } else {
                                // User spoke the wake name alone -> listen for the command right away
                                mainHandler.postDelayed({
                                    if (!isDestroyedFlag && !isBusy) {
                                        startListening(ListenMode.ACTIVE_COMMAND)
                                    }
                                }, 180L)
                            }
                        } else {
                            scheduleIdleOrWakeState(400L)
                        }
                        return
                    }

                    // ACTIVE_COMMAND
                    if (spoken.isEmpty()) {
                        scheduleIdleOrWakeState(450L)
                        return
                    }
                    // Strip accidental wake name prefix if user repeated it
                    val cleaned = extractAfterWakeWord(spoken, wakeWord)?.takeIf { it.isNotBlank() } ?: spoken
                    handleCommand(cleaned)
                }

                override fun onEvent(eventType: Int, params: Bundle?) {}
            })

            val localeTag = Locale.getDefault().toLanguageTag().ifBlank { "en-IN" }
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, localeTag)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, mode == ListenMode.WAKE_STANDBY)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                if (mode == ListenMode.WAKE_STANDBY) {
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1300L)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1100L)
                }
            }
            try {
                recognizer.startListening(intent)
            } catch (_: Exception) {
                destroySpeechRecognizer()
                scheduleIdleOrWakeState(1200L)
            }
        }
    }

    private fun destroySpeechRecognizer() {
        try {
            speechRecognizer?.cancel()
            speechRecognizer?.destroy()
        } catch (_: Exception) {
        }
        speechRecognizer = null
        if (!isBusy && listenMode != ListenMode.IDLE) {
            listenMode = ListenMode.IDLE
        }
    }

    private fun handleCommand(command: String) {
        val prefs = getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE)
        val apiKey = prefs.getString(MainActivity.KEY_GEMINI_API, "").orEmpty().trim()
        if (apiKey.isEmpty()) {
            showToast("Open Voice Commander and save your Gemini API key first.")
            scheduleIdleOrWakeState(800L)
            return
        }

        cancelPendingWakeRestart()
        isBusy = true
        setOrbActing()

        serviceScope.launch {
            try {
                val a11y = CommanderAccessibilityService.instance
                val plan = planner.plan(
                    apiKey = apiKey,
                    command = command,
                    installedApps = appLauncher.listInstalledApps(),
                    activePackage = a11y?.getActivePackage().orEmpty(),
                    screenNodes = a11y?.readScreenNodes().orEmpty(),
                    deviceSummary = deviceStatus.getSummary(),
                )

                if (!plan.ok) {
                    showToast(plan.message)
                    return@launch
                }

                val result = executor.execute(plan.steps) { _, prompt ->
                    confirmViaOverlayDialog(prompt)
                }
                showToast(result.summary.ifBlank { plan.message })
            } catch (e: Exception) {
                showToast("Error: ${e.localizedMessage ?: "unknown"}")
            } finally {
                isBusy = false
                scheduleIdleOrWakeState(750L)
            }
        }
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
                    dialog.window?.setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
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
     * Returns the command text after the user's custom wake name (empty string if wake name was spoken alone),
     * or null if the wake name was not detected in the transcript.
     */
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

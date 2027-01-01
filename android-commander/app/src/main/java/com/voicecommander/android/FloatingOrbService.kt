package com.voicecommander.android

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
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
 * Tap once to speak, release/pause to execute inside the current open app or launch any installed app.
 */
class FloatingOrbService : Service() {

    companion object {
        private const val CHANNEL_ID = "voice_commander_orb"
        private const val NOTIF_ID = 4102

        @Volatile
        var isRunning: Boolean = false
            private set
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var windowManager: WindowManager? = null
    private var orbView: View? = null
    private var orbGlyph: TextView? = null
    private var speechRecognizer: SpeechRecognizer? = null
    private var isListening = false
    private var isBusy = false

    private lateinit var appLauncher: AppLauncher
    private lateinit var deviceStatus: DeviceStatusProvider
    private lateinit var planner: GeminiPlanner
    private lateinit var executor: ActionExecutor

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true

        appLauncher = AppLauncher(this)
        deviceStatus = DeviceStatusProvider(this)
        planner = GeminiPlanner()
        executor = ActionExecutor(this, appLauncher, deviceStatus)

        startForegroundSafely()

        if (!Settings.canDrawOverlays(this)) {
            showToast("Grant Overlay permission to show the floating orb.")
            stopSelf()
            return
        }

        attachOrbOverlay()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return START_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        serviceScope.cancel()
        mainHandler.post {
            destroySpeechRecognizer()
            removeOrbOverlay()
        }
        super.onDestroy()
    }

    private fun startForegroundSafely() {
        createNotificationChannel()
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Voice Commander Active")
            .setContentText("Tap the floating orb to speak a command.")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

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
        orbGlyph = view.findViewById(R.id.orbGlyph)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 40
            y = 320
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
                    if (!moved) onOrbTapped()
                    true
                }
                else -> false
            }
        }

        windowManager?.addView(view, params)
    }

    private fun removeOrbOverlay() {
        val view = orbView ?: return
        try {
            windowManager?.removeView(view)
        } catch (_: Exception) {
        }
        orbView = null
        orbGlyph = null
    }

    private fun onOrbTapped() {
        if (isBusy) {
            showToast("Still running the previous command.")
            return
        }
        if (isListening) {
            stopListening()
        } else {
            startListening()
        }
    }

    private fun startListening() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            showToast("Speech recognition is not available on this device.")
            return
        }

        mainHandler.post {
            destroySpeechRecognizer()
            val recognizer = SpeechRecognizer.createSpeechRecognizer(this)
            speechRecognizer = recognizer

            recognizer.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    isListening = true
                    setOrbState("...")
                }

                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}

                override fun onEndOfSpeech() {
                    isListening = false
                    setOrbState("ACT")
                }

                override fun onError(error: Int) {
                    isListening = false
                    setOrbState("VC")
                    if (error != SpeechRecognizer.ERROR_NO_MATCH && error != SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                        showToast("Voice error ($error). Tap orb to retry.")
                    }
                }

                override fun onResults(results: Bundle?) {
                    isListening = false
                    val spoken = results
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        ?.trim()
                        .orEmpty()
                    if (spoken.isEmpty()) {
                        setOrbState("VC")
                        return
                    }
                    handleCommand(spoken)
                }

                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })

            val localeTag = Locale.getDefault().toLanguageTag().ifBlank { "en-IN" }
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, localeTag)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            }
            recognizer.startListening(intent)
        }
    }

    private fun stopListening() {
        mainHandler.post {
            try {
                speechRecognizer?.stopListening()
            } catch (_: Exception) {
            }
            isListening = false
            setOrbState("VC")
        }
    }

    private fun destroySpeechRecognizer() {
        try {
            speechRecognizer?.destroy()
        } catch (_: Exception) {
        }
        speechRecognizer = null
        isListening = false
    }

    private fun handleCommand(command: String) {
        val prefs = getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE)
        val apiKey = prefs.getString(MainActivity.KEY_GEMINI_API, "").orEmpty().trim()
        if (apiKey.isEmpty()) {
            setOrbState("VC")
            showToast("Open Voice Commander and save your Gemini API key first.")
            return
        }

        isBusy = true
        setOrbState("ACT")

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
                setOrbState("VC")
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

    private fun setOrbState(label: String) {
        mainHandler.post {
            orbGlyph?.text = label
        }
    }

    private fun showToast(text: String) {
        mainHandler.post {
            Toast.makeText(applicationContext, text.take(120), Toast.LENGTH_SHORT).show()
        }
    }
}

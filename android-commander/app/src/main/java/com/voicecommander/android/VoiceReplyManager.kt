package com.voicecommander.android

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import java.util.Locale
import java.util.UUID

data class VoiceOption(
    val id: String,
    val label: String,
)

/**
 * Optional on-device friendly voice reply engine using Android TextToSpeech.
 * Dynamically lists ALL real voices installed on the phone (no hardcoded language filters
 * or fixed gender presets) with user-controlled pitch and speaking-rate sliders.
 * Fires an `onDone` callback so SpeechRecognizer stays paused while speaking (prevents self-echo).
 */
class VoiceReplyManager(
    context: Context,
    private val onReady: (() -> Unit)? = null,
) : TextToSpeech.OnInitListener {

    companion object {
        const val VOICE_DEFAULT_ID = ""
        const val DEFAULT_PITCH = 1.0f
        const val DEFAULT_RATE = 1.0f
    }

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var isInitialized = false
    private var isShutDown = false

    private var pendingCallback: (() -> Unit)? = null
    private var safetyTimeout: Runnable? = null

    init {
        try {
            tts = TextToSpeech(appContext, this)
        } catch (_: Exception) {
            isInitialized = false
        }
    }

    override fun onInit(status: Int) {
        if (isShutDown) return
        if (status == TextToSpeech.SUCCESS) {
            isInitialized = true
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}

                override fun onDone(utteranceId: String?) {
                    finishPendingCallback()
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    finishPendingCallback()
                }

                override fun onError(utteranceId: String?, errorCode: Int) {
                    finishPendingCallback()
                }
            })
            mainHandler.post { onReady?.invoke() }
        } else {
            isInitialized = false
        }
    }

    fun isReady(): Boolean = isInitialized && !isShutDown

    /**
     * Returns ALL real voices installed on this Android device, prioritizing the device's own
     * locale and offline voices first. Zero hardcoded language filters.
     */
    fun getAvailableVoices(): List<VoiceOption> {
        val list = ArrayList<VoiceOption>()
        list.add(VoiceOption(VOICE_DEFAULT_ID, "System Default Voice"))

        val engine = tts ?: return list
        if (!isInitialized) return list

        val voices = try {
            engine.voices?.toList().orEmpty()
        } catch (_: Exception) {
            emptyList()
        }

        val deviceLang = Locale.getDefault().language.lowercase(Locale.ROOT)
        val sorted = voices.sortedWith(
            compareByDescending<Voice> { v ->
                v.locale?.language?.lowercase(Locale.ROOT).orEmpty() == deviceLang
            }.thenByDescending { v ->
                !v.isNetworkConnectionRequired
            }.thenBy { v -> v.locale?.displayName.orEmpty() }
                .thenBy { v -> v.name },
        )

        val labelCounts = HashMap<String, Int>()
        for (voice in sorted) {
            val baseLabel = formatVoiceLabel(voice)
            val count = (labelCounts[baseLabel] ?: 0) + 1
            labelCounts[baseLabel] = count
            val finalLabel = if (count == 1) baseLabel else "$baseLabel #$count"
            list.add(VoiceOption(id = voice.name, label = finalLabel))
        }
        return list
    }

    fun speak(
        text: String,
        voiceId: String,
        pitch: Float = DEFAULT_PITCH,
        rate: Float = DEFAULT_RATE,
        onDone: (() -> Unit)? = null,
    ) {
        val clean = text.trim()
        val engine = tts
        if (clean.isEmpty() || engine == null || !isInitialized || isShutDown) {
            onDone?.let { mainHandler.post(it) }
            return
        }

        applyVoiceSettings(engine, voiceId, pitch, rate)

        cancelSafetyTimeout()
        pendingCallback = onDone

        if (onDone != null) {
            val timeout = Runnable { finishPendingCallback() }
            safetyTimeout = timeout
            mainHandler.postDelayed(timeout, 12_000L)
        }

        val utteranceId = UUID.randomUUID().toString()
        val result = try {
            engine.speak(clean.take(280), TextToSpeech.QUEUE_FLUSH, null, utteranceId)
        } catch (_: Exception) {
            TextToSpeech.ERROR
        }

        if (result == TextToSpeech.ERROR) {
            finishPendingCallback()
        }
    }

    fun stop() {
        cancelSafetyTimeout()
        pendingCallback = null
        try {
            tts?.stop()
        } catch (_: Exception) {
        }
    }

    fun shutdown() {
        isShutDown = true
        isInitialized = false
        stop()
        try {
            tts?.shutdown()
        } catch (_: Exception) {
        }
        tts = null
    }

    private fun applyVoiceSettings(
        engine: TextToSpeech,
        voiceId: String,
        pitch: Float,
        rate: Float,
    ) {
        try {
            engine.setPitch(pitch.coerceIn(0.6f, 1.6f))
            engine.setSpeechRate(rate.coerceIn(0.6f, 1.6f))
        } catch (_: Exception) {
        }

        if (voiceId.isNotBlank()) {
            try {
                val target = engine.voices?.firstOrNull { it.name == voiceId }
                if (target != null) {
                    engine.voice = target
                    return
                }
            } catch (_: Exception) {
            }
        }

        try {
            engine.setLanguage(Locale.getDefault())
        } catch (_: Exception) {
        }
    }

    private fun finishPendingCallback() {
        mainHandler.post {
            cancelSafetyTimeout()
            val cb = pendingCallback
            pendingCallback = null
            cb?.invoke()
        }
    }

    private fun cancelSafetyTimeout() {
        safetyTimeout?.let { mainHandler.removeCallbacks(it) }
        safetyTimeout = null
    }

    private fun formatVoiceLabel(voice: Voice): String {
        val localeTag = voice.locale?.let { loc ->
            val country = loc.country
            val lang = loc.displayLanguage.ifBlank { loc.language }
            if (country.isNotBlank()) "$lang ($country)" else lang
        } ?: "Voice"

        val modeTag = if (voice.isNetworkConnectionRequired) "Online" else "Offline"
        val shortName = voice.name
            .substringAfterLast('-')
            .replace("_", " ")
            .replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.ROOT) else it.toString() }
            .take(14)

        return "$localeTag · $shortName ($modeTag)"
    }
}

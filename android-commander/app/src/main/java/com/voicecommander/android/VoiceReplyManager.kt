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

data class VoiceTonePreset(
    val key: String,
    val label: String,
    val pitch: Float,
    val rate: Float,
)

/**
 * Optional on-device friendly voice reply engine using Android TextToSpeech.
 * Dynamically discovers real installed voices on the user's phone (no hardcoded fake voice lists).
 * Fires an `onDone` callback so SpeechRecognizer stays paused while speaking (prevents self-echo).
 */
class VoiceReplyManager(
    context: Context,
    private val onReady: (() -> Unit)? = null,
) : TextToSpeech.OnInitListener {

    companion object {
        const val VOICE_DEFAULT_ID = ""

        val TONE_PRESETS = listOf(
            VoiceTonePreset("warm_female", "Warm / Girl Tone", pitch = 1.18f, rate = 1.00f),
            VoiceTonePreset("bright", "Bright & Cheerful", pitch = 1.28f, rate = 1.05f),
            VoiceTonePreset("natural", "Natural", pitch = 1.00f, rate = 1.00f),
            VoiceTonePreset("calm_deep", "Calm & Deep", pitch = 0.88f, rate = 0.96f),
        )

        fun presetByKey(key: String?): VoiceTonePreset =
            TONE_PRESETS.firstOrNull { it.key == key } ?: TONE_PRESETS.first()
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
     * Returns real voices installed on this Android device, with English / device locale prioritized.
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
        val filtered = voices
            .filter { v ->
                val lang = v.locale?.language?.lowercase(Locale.ROOT).orEmpty()
                lang == "en" || lang == deviceLang
            }
            .sortedWith(
                compareByDescending<Voice> { v ->
                    val lang = v.locale?.language?.lowercase(Locale.ROOT).orEmpty()
                    lang == "en"
                }.thenByDescending { v ->
                    // Prefer local offline voices first for fast, reliable replies
                    !v.isNetworkConnectionRequired
                }.thenBy { v -> v.locale?.displayName.orEmpty() }
                    .thenBy { v -> v.name },
            )

        val labelCounts = HashMap<String, Int>()
        for (voice in filtered) {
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
        toneKey: String,
        onDone: (() -> Unit)? = null,
    ) {
        val clean = text.trim()
        val engine = tts
        if (clean.isEmpty() || engine == null || !isInitialized || isShutDown) {
            onDone?.let { mainHandler.post(it) }
            return
        }

        applyVoiceSettings(engine, voiceId, toneKey)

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

    private fun applyVoiceSettings(engine: TextToSpeech, voiceId: String, toneKey: String) {
        val preset = presetByKey(toneKey)
        try {
            engine.setPitch(preset.pitch)
            engine.setSpeechRate(preset.rate)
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
            val langResult = engine.setLanguage(Locale.getDefault())
            if (langResult == TextToSpeech.LANG_MISSING_DATA ||
                langResult == TextToSpeech.LANG_NOT_SUPPORTED
            ) {
                engine.setLanguage(Locale.US)
            }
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

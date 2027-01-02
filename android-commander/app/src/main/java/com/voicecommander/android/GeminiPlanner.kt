package com.voicecommander.android

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

data class ActionStep(
    val action: String,
    val target: String = "",
    val text: String = "",
    val url: String = "",
    val direction: String = "",
    val setting: String = "",
    val enabled: Boolean = false,
    val pressEnter: Boolean = false,
    val waitMs: Long = 1000L,
    val requiresConfirmation: Boolean = false,
    val reason: String = "",
)

data class PlanResult(
    val ok: Boolean,
    val message: String,
    val replyLang: String = "",
    val steps: List<ActionStep> = emptyList(),
    val error: String? = null,
)

data class LlmConfig(
    val provider: String = "gemini", // "gemini" | "openai_compatible"
    val baseUrl: String = "",
    val modelOverride: String = "",
)

/**
 * Provider-agnostic AI-first dynamic planner.
 * Supports:
 *  - "gemini": dynamically discovers models via `/v1beta/models` (zero hardcoded model IDs).
 *  - "openai_compatible": works with any configured OpenAI-compatible chat-completions endpoint.
 * Never logs API keys or puts them in URLs. Fully supports multilingual intent understanding
 * (including native Telugu script, Romanized Telugu transliteration, and mixed-language speech).
 */
class GeminiPlanner {

    companion object {
        private val ALLOWED_ACTIONS = setOf(
            "launch_app",
            "play_media",
            "media_control",
            "call_contact",
            "call_action",
            "call_notification_action",
            "volume_control",
            "copy_text",
            "get_memory",
            "navigate",
            "set_setting",
            "wake_or_unlock",
            "click",
            "type_text",
            "scroll",
            "global_action",
            "open_url",
            "device_info",
            "wait",
            "respond",
            "ask_user",
        )

        @Volatile
        private var cachedModels: List<String> = emptyList()

        @Volatile
        private var cachedModelsKeyHash: Int = 0

        @Volatile
        private var cachedModelsTimeMs: Long = 0L

        private const val SYSTEM_PROMPT = """
You are an intelligent multilingual AI Voice Assistant running natively on an Android phone with real PackageManager, Contacts, Clipboard, AccessibilityService, TelecomManager, AudioManager, and MediaSession control.

Given the user command, rolling 50-second conversation memory, genuinely installed apps, active foreground package, visible screen controls (Accessibility nodes), real device status, detailed call/audio state, screen-lock state, home address availability, and current settings, return ONLY valid JSON matching this schema (no markdown fences):
{
  "message": "natural 1-2 sentence response in the SAME language the user spoke (complete sentences, never robotic translation)",
  "reply_lang": "BCP-47 language tag matching the user's spoken language (e.g. te-IN, en-IN, en-US, hi-IN)",
  "steps": [
    {
      "action": "launch_app|play_media|media_control|call_contact|call_action|call_notification_action|volume_control|copy_text|get_memory|navigate|set_setting|wake_or_unlock|click|type_text|scroll|global_action|open_url|device_info|wait|respond|ask_user",
      "target": "exact installed app label, contact name, copy source (previous_response|previous_user|selected_text), navigation destination (or 'home'), call_action (answer|reject|end|speaker_on|speaker_off|mute|unmute|hold|resume|conference|add_caller), media_control (play|pause|play_pause|next|previous|stop), wake_or_unlock (wake|unlock), or visible UI label/viewId",
      "text": "text to type/copy, media search query (for play_media), or message (for respond/ask_user)",
      "url": "safe https://, http://, tel:, sms:, mailto:, geo:, or google.navigation: URL (only for open_url)",
      "direction": "up|down|left|right (scroll) or up|down|max (volume_control)",
      "setting": "continuous_listening|screen_off_wake|confirm_before_send|voice_reply|hands_free (only for set_setting)",
      "enabled": true,
      "press_enter": false,
      "wait_ms": 1000,
      "requires_confirmation": false,
      "reason": "brief reason if requires_confirmation is true"
    }
  ]
}

CRITICAL RULES:
1. MULTILINGUAL & TELUGU UNDERSTANDING:
   - Understand native scripts (such as Telugu script), Romanized transliteration (Telugu written in English letters), mixed-language speech, and regional conversational phrasing directly by INTENT — do NOT rely on literal keyword translation.
   - Automatically detect the user's language and reply in THAT same language in natural, complete sentences. Set "reply_lang" accurately.
   - If the user configures a specific preferred language, honor it when ambiguous.
2. CONVERSATION MEMORY & CONTEXT:
   - Resolve references like "that", "previous one", "do it again", "copy that", "play the same song", "put it on speaker", or "what did I say before?" using the recent conversation memory.
   - For questions asking what the user said earlier, use "get_memory" or quote the real turn from memory — never invent messages.
3. MULTI-STEP EXECUTION:
   - To play a song/music/artist/video, emit "play_media" with "text" set to the search query and optional "target" set to the installed app name if the user asked for a specific app. For pause/resume/next/previous/stop/change song, emit "media_control" with target "next", "previous", "pause", "play", "play_pause", or "stop".
- For incoming ringing calls (answer/pick up/reject/decline), emit "call_action" with target "answer" or "reject". If call_notification_actions are listed, you may follow up with "call_notification_action" targeting the real button label shown ONLY if the call popup requires it.
   - When asked to call a contact by name, emit "call_contact" with "target" = contact name. If no recipient is given, emit "ask_user".
   - When asked to navigate home or to a place, emit "navigate" with "target" = "home" or the place name.
4. CALL & AUDIO CONTROLS:
   - For active call commands (speaker on/off, mute/unmute, end/reject, hold/resume, conference/add caller), emit "call_action" with the exact op.
   - For incoming ringing calls (answer/pick up/reject/decline), emit "call_action" with "answer" or "reject".
   - For volume up/down/max (call or media), emit "volume_control" with "direction".
5. COPY / CLIPBOARD:
   - When asked to copy the previous message/reply, emit "copy_text" with "target" = "previous_response" (or "previous_user", or "selected_text"). Never invent text to copy.
6. SETTINGS & LOCK SCREEN:
   - For turning continuous listening / screen-off wake / confirm-before-send / voice replies / hands-free ON or OFF, emit "set_setting" (disabling "continuous_listening" must NEVER disable "hands_free").
   - For waking/unlocking the phone, emit "wake_or_unlock" (NEVER ask for, accept, store, or try to enter a PIN/password).
7. HONESTY & SAFETY:
   - NEVER claim an action already succeeded in "message" before execution — phrase "message" accurately for what is being requested (the executor provides verified status afterward).
   - Set "requires_confirmation": true for destructive, financial, or irreversible actions (send message/email, delete, pay, purchase, checkout, transfer, uninstall, lock, reset).
   - Return at most 6 steps.
"""
    }

    suspend fun testConnection(apiKey: String, config: LlmConfig): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) return@withContext false to "No API key saved."
        if (config.provider == "openai_compatible") {
            val base = config.baseUrl.trim().trimEnd('/')
            if (base.isEmpty()) return@withContext false to "Enter an OpenAI-compatible Base URL first."
            return@withContext try {
                val conn = (URL("$base/models").openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 8000
                    readTimeout = 8000
                    setRequestProperty("Authorization", "Bearer $cleanKey")
                }
                val code = conn.responseCode
                conn.disconnect()
                if (code in 200..299) true to "Connection verified (HTTP $code)." else false to "Endpoint returned HTTP $code."
            } catch (e: Exception) {
                false to "Connection failed: ${e.localizedMessage ?: "network error"}"
            }
        }

        val models = discoverModels(cleanKey, forceRefresh = true)
        if (models.isNotEmpty()) {
            true to "Gemini connected (${models.size} live model(s) discovered)."
        } else {
            false to "Could not validate Gemini API key or discover models."
        }
    }

    suspend fun plan(
        apiKey: String,
        config: LlmConfig = LlmConfig(),
        command: String,
        installedApps: List<InstalledApp>,
        activePackage: String,
        screenNodes: List<ScreenNode>,
        deviceSummary: String,
        callStateSummary: String = "call=idle",
        mediaSessionSummary: String = "none",
        callNotifActions: List<String> = emptyList(),
        audioSummary: String = "",
        screenLocked: Boolean = false,
        settingsSummary: String = "",
        memorySummary: String = "none",
        preferredLanguage: String = "auto",
        homeConfigured: Boolean = false,
        friendlyVoiceReply: Boolean = false,
    ): PlanResult = withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) {
            return@withContext PlanResult(
                ok = false,
                message = "API key is missing. Add your encrypted key in Voice Commander first.",
                error = "missing_key",
            )
        }

        val appLabels = installedApps.take(180).joinToString(", ") { it.label }
        val nodesJson = JSONArray()
        for (n in screenNodes.take(75)) {
            nodesJson.put(
                JSONObject().apply {
                    if (n.text.isNotEmpty()) put("text", n.text)
                    if (n.contentDescription.isNotEmpty()) put("desc", n.contentDescription)
                    if (n.viewId.isNotEmpty()) put("id", n.viewId)
                    if (n.className.isNotEmpty()) put("cls", n.className)
                    if (n.clickable) put("clickable", true)
                    if (n.editable) put("editable", true)
                    if (n.scrollable) put("scrollable", true)
                },
            )
        }

        val toneHint = if (friendlyVoiceReply) {
            "Friendly Voice Talkback is ON: write natural, warm, complete conversational sentences in the user's language."
        } else {
            "Concise mode: write brief, clear sentences in the user's language."
        }

        val userPrompt = buildString {
            appendLine(toneHint)
            appendLine("Preferred language setting: $preferredLanguage")
            appendLine("User command: $command")
            appendLine("Recent conversation memory:")
            appendLine(memorySummary)
            appendLine("Active package: ${activePackage.ifBlank { "unknown" }}")
            appendLine("Call & audio state: $callStateSummary")
            appendLine("Active media session: $mediaSessionSummary")
            if (callNotifActions.isNotEmpty()) {
                appendLine("Active call notification actions: ${callNotifActions.joinToString(", ")}")
            }
            appendLine("Screen locked: $screenLocked")
            appendLine("Home address saved: $homeConfigured")
            if (audioSummary.isNotBlank()) appendLine("Audio route: $audioSummary")
            if (settingsSummary.isNotBlank()) appendLine("Current settings: $settingsSummary")
            appendLine("Device status (real): $deviceSummary")
            appendLine("Installed apps (${installedApps.size} total, showing up to 180): $appLabels")
            appendLine("Visible screen_nodes (${nodesJson.length()}): $nodesJson")
        }

        if (config.provider == "openai_compatible") {
            return@withContext callOpenAiCompatible(cleanKey, config, userPrompt, friendlyVoiceReply)
        }

        val override = config.modelOverride.trim()
        val models = if (override.isNotEmpty()) listOf(override) else discoverModels(cleanKey)
        if (models.isEmpty()) {
            return@withContext PlanResult(
                ok = false,
                message = "Could not discover any available Gemini models for this API key.",
                error = "no_models",
            )
        }

        val payload = JSONObject().apply {
            put(
                "contents",
                JSONArray().put(
                    JSONObject().put(
                        "parts",
                        JSONArray()
                            .put(JSONObject().put("text", SYSTEM_PROMPT))
                            .put(JSONObject().put("text", userPrompt)),
                    ),
                ),
            )
            put(
                "generationConfig",
                JSONObject().apply {
                    put("temperature", if (friendlyVoiceReply) 0.45 else 0.15)
                    put("maxOutputTokens", 896)
                    put("response_mime_type", "application/json")
                },
            )
        }

        var lastError = "Failed to contact Gemini."
        for (model in models) {
            for (attempt in 0..1) {
                try {
                    val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent")
                    val conn = (url.openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        connectTimeout = 9000
                        readTimeout = 14000
                        doOutput = true
                        setRequestProperty("Content-Type", "application/json")
                        setRequestProperty("x-goog-api-key", cleanKey)
                    }

                    OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                        writer.write(payload.toString())
                        writer.flush()
                    }

                    val code = conn.responseCode
                    val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                    val raw = stream?.let {
                        BufferedReader(InputStreamReader(it, Charsets.UTF_8)).use { r -> r.readText() }
                    }.orEmpty()
                    conn.disconnect()

                    if (code !in 200..299) {
                        lastError = when (code) {
                            401, 403 -> "Invalid API key (HTTP $code)."
                            429 -> "Provider rate limit reached (HTTP 429). Try again shortly."
                            else -> "Provider HTTP $code"
                        }
                        if (code == 429 || code in 500..599) {
                            delay(800L)
                            continue
                        }
                        break
                    }

                    val parsed = parseGeminiResponse(raw)
                    if (parsed != null) return@withContext parsed
                    lastError = "Could not parse JSON action plan."
                    break
                } catch (e: Exception) {
                    lastError = e.localizedMessage ?: "Network error contacting LLM provider."
                    if (attempt == 0) delay(600L)
                }
            }
        }

        PlanResult(ok = false, message = lastError, error = lastError)
    }

    private suspend fun callOpenAiCompatible(
        apiKey: String,
        config: LlmConfig,
        userPrompt: String,
        friendlyVoiceReply: Boolean,
    ): PlanResult {
        val base = config.baseUrl.trim().trimEnd('/')
        val model = config.modelOverride.trim()
        if (base.isEmpty() || model.isEmpty()) {
            return PlanResult(
                ok = false,
                message = "Configure both Base URL and Model name for OpenAI-compatible provider.",
                error = "missing_config",
            )
        }

        val payload = JSONObject().apply {
            put("model", model)
            put("temperature", if (friendlyVoiceReply) 0.45 else 0.15)
            put("response_format", JSONObject().put("type", "json_object"))
            put(
                "messages",
                JSONArray()
                    .put(JSONObject().put("role", "system").put("content", SYSTEM_PROMPT))
                    .put(JSONObject().put("role", "user").put("content", userPrompt)),
            )
        }

        return try {
            val conn = (URL("$base/chat/completions").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 9000
                readTimeout = 15000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Authorization", "Bearer $apiKey")
            }
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                writer.write(payload.toString())
                writer.flush()
            }
            val code = conn.responseCode
            val raw = (if (code in 200..299) conn.inputStream else conn.errorStream)?.let {
                BufferedReader(InputStreamReader(it, Charsets.UTF_8)).use { r -> r.readText() }
            }.orEmpty()
            conn.disconnect()

            if (code !in 200..299) {
                return PlanResult(ok = false, message = "Provider HTTP $code", error = "http_$code")
            }

            val content = JSONObject(raw)
                .optJSONArray("choices")
                ?.optJSONObject(0)
                ?.optJSONObject("message")
                ?.optString("content")
                ?.trim()
                .orEmpty()
            parsePlanJsonText(content) ?: PlanResult(ok = false, message = "Could not parse JSON plan.", error = "parse_error")
        } catch (e: Exception) {
            PlanResult(ok = false, message = e.localizedMessage ?: "Network error contacting provider.", error = "network")
        }
    }

    private fun discoverModels(apiKey: String, forceRefresh: Boolean = false): List<String> {
        val now = System.currentTimeMillis()
        val keyHash = apiKey.hashCode()
        val snapshot = cachedModels
        if (!forceRefresh && snapshot.isNotEmpty() && keyHash == cachedModelsKeyHash && now - cachedModelsTimeMs < 600_000L) {
            return snapshot
        }

        return try {
            val url = URL("https://generativelanguage.googleapis.com/v1beta/models")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8000
                readTimeout = 10000
                setRequestProperty("x-goog-api-key", apiKey)
            }
            val code = conn.responseCode
            val raw = (if (code in 200..299) conn.inputStream else conn.errorStream)?.let {
                BufferedReader(InputStreamReader(it, Charsets.UTF_8)).use { r -> r.readText() }
            }.orEmpty()
            conn.disconnect()
            if (code !in 200..299 || raw.isEmpty()) return emptyList()

            val arr = JSONObject(raw).optJSONArray("models") ?: return emptyList()
            val usable = ArrayList<String>()
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val methods = item.optJSONArray("supportedGenerationMethods") ?: continue
                var supportsGenerate = false
                for (m in 0 until methods.length()) {
                    if (methods.optString(m) == "generateContent") {
                        supportsGenerate = true
                        break
                    }
                }
                if (!supportsGenerate) continue
                val name = item.optString("name").removePrefix("models/").trim()
                if (name.isEmpty()) continue
                if (name.contains("embedding", ignoreCase = true) ||
                    name.contains("imagen", ignoreCase = true) ||
                    name.contains("tts", ignoreCase = true) ||
                    name.contains("audio", ignoreCase = true) ||
                    name.contains("veo", ignoreCase = true)
                ) {
                    continue
                }
                usable.add(name)
            }

            val ranked = usable.sortedWith(
                compareByDescending<String> { it.contains("flash-lite", ignoreCase = true) }
                    .thenByDescending { it.contains("flash", ignoreCase = true) }
                    .thenByDescending { it },
            ).take(3)

            if (ranked.isNotEmpty()) {
                cachedModels = ranked
                cachedModelsKeyHash = keyHash
                cachedModelsTimeMs = now
            }
            ranked
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun parseGeminiResponse(rawBody: String): PlanResult? {
        return try {
            val root = JSONObject(rawBody)
            val text = root
                .optJSONArray("candidates")
                ?.optJSONObject(0)
                ?.optJSONObject("content")
                ?.optJSONArray("parts")
                ?.optJSONObject(0)
                ?.optString("text")
                ?.trim()
                .orEmpty()
            parsePlanJsonText(text)
        } catch (_: Exception) {
            null
        }
    }

    private fun parsePlanJsonText(rawText: String): PlanResult? {
        if (rawText.isBlank()) return null
        return try {
            val cleaned = rawText
                .removePrefix("```json")
                .removePrefix("```")
                .removeSuffix("```")
                .trim()

            val planJson = JSONObject(cleaned)
            val message = planJson.optString("message").trim()
            val replyLang = planJson.optString("reply_lang").trim()
            val arr = planJson.optJSONArray("steps") ?: JSONArray()
            val steps = ArrayList<ActionStep>()

            for (i in 0 until minOf(arr.length(), 6)) {
                val item = arr.optJSONObject(i) ?: continue
                val action = item.optString("action").trim().lowercase()
                if (action !in ALLOWED_ACTIONS) continue
                steps.add(
                    ActionStep(
                        action = action,
                        target = item.optString("target").trim(),
                        text = item.optString("text").trim(),
                        url = item.optString("url").trim(),
                        direction = item.optString("direction").trim().lowercase(),
                        setting = item.optString("setting").trim().lowercase(),
                        enabled = item.optBoolean("enabled", false),
                        pressEnter = item.optBoolean("press_enter", false),
                        waitMs = item.optLong("wait_ms", 1000L).coerceIn(200L, 5000L),
                        requiresConfirmation = item.optBoolean("requires_confirmation", false),
                        reason = item.optString("reason").trim(),
                    ),
                )
            }

            PlanResult(
                ok = true,
                message = message.ifBlank { "Planned ${steps.size} step(s)." },
                replyLang = replyLang,
                steps = steps,
            )
        } catch (_: Exception) {
            null
        }
    }
}

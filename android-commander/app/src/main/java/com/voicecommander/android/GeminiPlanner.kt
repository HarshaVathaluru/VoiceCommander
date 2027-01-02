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
    val steps: List<ActionStep> = emptyList(),
    val error: String? = null,
)

/**
 * AI-first dynamic planner powered by Gemini.
 * Dynamically discovers available models via `/v1beta/models` (zero hardcoded model IDs)
 * and receives real installed apps, live Accessibility nodes, call state, audio route,
 * screen-lock state, and current assistant settings.
 */
class GeminiPlanner {

    companion object {
        private val ALLOWED_ACTIONS = setOf(
            "launch_app",
            "play_media",
            "media_control",
            "set_setting",
            "call_action",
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
You are AI Voice Commander running natively on an Android phone with real PackageManager, AccessibilityService, TelecomManager, and MediaSession control.
Given the user command, genuinely installed apps, active foreground package, visible Accessibility screen nodes, real device status, call state, audio route, screen-lock state, and current listening settings, return ONLY valid JSON matching this schema (no markdown fences):
{
  "message": "concise 1-sentence action summary or direct answer",
  "steps": [
    {
      "action": "launch_app|play_media|media_control|set_setting|call_action|wake_or_unlock|click|type_text|scroll|global_action|open_url|device_info|wait|respond|ask_user",
      "target": "exact installed app name, visible UI label/viewId, media_control op (play|pause|play_pause|next|previous|stop), call_action (answer|reject), or wake_or_unlock (wake|unlock)",
      "text": "text to type (for type_text), media search query (for play_media), or message (for respond/ask_user)",
      "url": "safe https://, http://, tel:, sms:, mailto:, or geo: URL (only for open_url)",
      "direction": "up|down|left|right (only for scroll)",
      "setting": "continuous_listening|screen_off_wake|confirm_before_send|voice_reply|hands_free (only for set_setting)",
      "enabled": true,
      "press_enter": false,
      "wait_ms": 1000,
      "requires_confirmation": false,
      "reason": "brief reason if requires_confirmation is true"
    }
  ]
}

Rules:
- Fix STT spelling/phonetic errors naturally before planning.
- To open any installed app, emit "launch_app" with "target" matching the real label from installed_apps. NEVER fabricate an app that isn't installed.
- To play a song/music/artist/video, emit "play_media" with "text" set to the search query and optional "target" set to the installed app name if the user asked for a specific app. For pause/resume/next/previous/stop, emit "media_control".
- To turn ON/OFF continuous listening, wake-screen-on-wake-word, confirm-before-send, friendly voice replies, or hands-free wake word, emit "set_setting" with "setting" and boolean "enabled". Disabling "continuous_listening" must NOT disable "hands_free".
- When call_state is "ringing" and the user asks to answer/pick up or reject/decline, emit "call_action" with target "answer" or "reject".
- When the user asks to wake the phone, turn on the screen, or unlock the phone, emit "wake_or_unlock" with target "wake" or "unlock" (NEVER ask for, accept, store, or try to enter a PIN/password).
- To control the currently open app (tap buttons, search, type, scroll, skip), emit "click", "type_text", or "scroll" grounded in the provided screen_nodes.
- When sending a message or submitting a form, emit "type_text" followed by an explicit "click" step targeting the real visible submit/send button label or viewId from screen_nodes.
- For global navigation use "global_action" with target one of: back, home, recents, notifications, quick_settings, lock.
- For battery, RAM, or storage questions, emit "device_info" or quote ONLY the real values from device_status.
- Set "requires_confirmation": true for destructive, financial, or irreversible actions (send message/email, delete, pay, purchase, checkout, transfer, uninstall, lock, reset).
- Return at most 6 steps. Keep responses concise and action-focused.
"""
    }

    suspend fun plan(
        apiKey: String,
        command: String,
        installedApps: List<InstalledApp>,
        activePackage: String,
        screenNodes: List<ScreenNode>,
        deviceSummary: String,
        callState: String = "idle",
        audioSummary: String = "",
        screenLocked: Boolean = false,
        settingsSummary: String = "",
        friendlyVoiceReply: Boolean = false,
    ): PlanResult = withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) {
            return@withContext PlanResult(
                ok = false,
                message = "Gemini API key is missing. Paste your key in Voice Commander first.",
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
            "Friendly Voice Talkback is ON: Write \"message\" (and any \"respond\" text) in a warm, friendly, natural conversational 1-2 sentence style while staying honest and concise."
        } else {
            "Action-only mode: Keep \"message\" crisp and concise."
        }

        val userPrompt = buildString {
            appendLine(toneHint)
            appendLine("User command: $command")
            appendLine("Active package: ${activePackage.ifBlank { "unknown" }}")
            appendLine("Call state: $callState")
            appendLine("Screen locked: $screenLocked")
            if (audioSummary.isNotBlank()) appendLine("Audio environment: $audioSummary")
            if (settingsSummary.isNotBlank()) appendLine("Current settings: $settingsSummary")
            appendLine("Device status (real): $deviceSummary")
            appendLine("Installed apps (${installedApps.size} total, showing up to 180): $appLabels")
            appendLine("Visible screen_nodes (${nodesJson.length()}): $nodesJson")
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
                    put("maxOutputTokens", 768)
                    put("response_mime_type", "application/json")
                },
            )
        }

        val models = discoverModels(cleanKey)
        if (models.isEmpty()) {
            return@withContext PlanResult(
                ok = false,
                message = "Could not discover any available Gemini models for this API key.",
                error = "no_models",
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
                            401, 403 -> "Invalid Gemini API key (HTTP $code)."
                            429 -> "Gemini rate limit reached (HTTP 429). Try again shortly."
                            else -> "Gemini HTTP $code"
                        }
                        if (code == 429 || code in 500..599) {
                            delay(800L)
                            continue
                        }
                        break
                    }

                    val parsed = parseGeminiResponse(raw)
                    if (parsed != null) return@withContext parsed
                    lastError = "Could not parse Gemini JSON plan."
                    break
                } catch (e: Exception) {
                    lastError = e.localizedMessage ?: "Network error contacting Gemini."
                    if (attempt == 0) {
                        delay(600L)
                    }
                }
            }
        }

        PlanResult(ok = false, message = lastError, error = lastError)
    }

    private fun discoverModels(apiKey: String): List<String> {
        val now = System.currentTimeMillis()
        val keyHash = apiKey.hashCode()
        val snapshot = cachedModels
        if (snapshot.isNotEmpty() && keyHash == cachedModelsKeyHash && now - cachedModelsTimeMs < 600_000L) {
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

            if (text.isEmpty()) return null
            val cleaned = text
                .removePrefix("```json")
                .removePrefix("```")
                .removeSuffix("```")
                .trim()

            val planJson = JSONObject(cleaned)
            val message = planJson.optString("message").trim()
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
                steps = steps,
            )
        } catch (_: Exception) {
            null
        }
    }
}

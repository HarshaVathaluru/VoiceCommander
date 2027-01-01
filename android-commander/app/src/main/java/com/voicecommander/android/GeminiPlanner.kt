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
 * Receives real installed app labels, live Accessibility screen nodes, and real device stats
 * so it never hallucinates or relies on hardcoded app/site dictionaries.
 */
class GeminiPlanner {

    companion object {
        private val MODELS = listOf("gemini-3.1-flash-lite", "gemini-3-flash-preview")
        private val ALLOWED_ACTIONS = setOf(
            "launch_app",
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

        private const val SYSTEM_PROMPT = """
You are AI Voice Commander running natively on an Android phone with real PackageManager and AccessibilityService control.
Given the user command, the list of genuinely installed apps on this phone, the active foreground package, the visible screen controls (Accessibility nodes), and genuine device status, return ONLY valid JSON matching this schema (no markdown fences):
{
  "message": "concise 1-sentence action summary or direct answer",
  "steps": [
    {
      "action": "launch_app|click|type_text|scroll|global_action|open_url|device_info|wait|respond|ask_user",
      "target": "exact installed app name or visible UI label/viewId to click or type into",
      "text": "text to type (for type_text) or message (for respond/ask_user)",
      "url": "safe https://, http://, tel:, sms:, mailto:, or geo: URL (only for open_url)",
      "direction": "up|down|left|right (only for scroll)",
      "press_enter": false,
      "wait_ms": 1000,
      "requires_confirmation": false,
      "reason": "brief reason if requires_confirmation is true"
    }
  ]
}

Rules:
- Fix STT spelling/phonetic errors naturally before planning.
- To open any installed app, emit "launch_app" with "target" matching the real label from installed_apps. NEVER fabricate an app that isn't installed unless you clearly respond it's missing.
- To control the currently open app (tap buttons, search, type, scroll, skip, play), emit "click", "type_text", or "scroll" grounded in the provided screen_nodes.
- To open an app AND then act inside it, emit "launch_app" first (the executor waits for the app to appear), then "click"/"type_text".
- For global navigation use "global_action" with target one of: back, home, recents, notifications, quick_settings, lock.
- For battery, RAM, or storage questions, emit "device_info" or quote ONLY the real values from device_status. NEVER invent numbers.
- SECURITY RULE: NEVER ask for, accept, store, or try to enter a phone lock-screen PIN or password. If the user asks to unlock the phone by speaking a password, honestly respond that Android blocks apps from unlocking a secured lock screen for safety (suggest fingerprint, face unlock, or Android Extend Unlock).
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
        for (n in screenNodes.take(45)) {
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
            "Friendly Voice Talkback is ON: Write \"message\" (and any \"respond\" text) in a warm, friendly, natural conversational 1-2 sentence style like a kind companion talking aloud, while staying honest and concise."
        } else {
            "Action-only mode: Keep \"message\" crisp and concise."
        }

        val userPrompt = buildString {
            appendLine(toneHint)
            appendLine("User command: $command")
            appendLine("Active package: ${activePackage.ifBlank { "unknown" }}")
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

        var lastError = "Failed to contact Gemini."
        for (model in MODELS) {
            for (attempt in 0..1) {
                try {
                    val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent")
                    val conn = (url.openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        connectTimeout = 10000
                        readTimeout = 15000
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
                            delay(900L)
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
                        delay(700L)
                    }
                }
            }
        }

        PlanResult(ok = false, message = lastError, error = lastError)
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

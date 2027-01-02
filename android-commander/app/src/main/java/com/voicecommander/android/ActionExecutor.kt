package com.voicecommander.android

import android.app.KeyguardManager
import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.os.PowerManager
import android.os.SystemClock
import android.provider.MediaStore
import android.view.KeyEvent
import kotlinx.coroutines.delay
import java.util.Locale

data class ExecutionResult(
    val ok: Boolean,
    val summary: String,
    val logs: List<String>,
)

/**
 * Executes allowlisted Gemini action plans sequentially with safety confirmation gates,
 * foreground/media verification, call control, live setting toggles, and official unlock flow.
 * Zero hardcoded app package names.
 */
class ActionExecutor(
    private val context: Context,
    private val appLauncher: AppLauncher,
    private val deviceStatus: DeviceStatusProvider,
) {

    companion object {
        private val DESTRUCTIVE_PATTERN = Regex(
            "\\b(delete|remove|pay|purchase|buy|checkout|transfer|uninstall|lock|reset|factory|format)\\b",
            RegexOption.IGNORE_CASE,
        )
        private val SEND_PATTERN = Regex(
            "\\b(send|submit|post|reply)\\b",
            RegexOption.IGNORE_CASE,
        )
        private val SAFE_URL_PATTERN = Regex(
            "^(https?://|tel:|sms:|mailto:|geo:)",
            RegexOption.IGNORE_CASE,
        )
    }

    suspend fun execute(
        steps: List<ActionStep>,
        confirmBeforeSend: Boolean = true,
        onSettingChange: ((setting: String, enabled: Boolean) -> Pair<Boolean, String>)? = null,
        onCallAction: ((action: String) -> Pair<Boolean, String>)? = null,
        onWakeOrUnlock: ((requestUnlock: Boolean) -> Pair<Boolean, String>)? = null,
        onConfirm: suspend (ActionStep, String) -> Boolean,
    ): ExecutionResult {
        if (steps.isEmpty()) {
            return ExecutionResult(ok = true, summary = "No actions required.", logs = emptyList())
        }

        val logs = ArrayList<String>()
        var allOk = true

        for ((index, step) in steps.withIndex()) {
            val isSendAction = isSendStep(step)
            val isDestructive = isDestructiveStep(step)
            val sensitive = isDestructive ||
                (isSendAction && confirmBeforeSend) ||
                (step.requiresConfirmation && (!isSendAction || confirmBeforeSend))
            if (sensitive) {
                val desc = step.reason.ifBlank { describeStep(step) }
                val approved = onConfirm(step, desc)
                if (!approved) {
                    logs.add("Cancelled: $desc")
                    return ExecutionResult(
                        ok = false,
                        summary = "Cancelled before \"$desc\".",
                        logs = logs,
                    )
                }
            }

            val a11y = CommanderAccessibilityService.instance
            val (ok, msg) = when (step.action) {
                "launch_app" -> executeAndVerifyLaunch(step.target.ifBlank { step.text }, a11y)
                "play_media" -> executeAndVerifyPlayMedia(
                    query = step.text.ifBlank { step.target },
                    preferredApp = if (step.text.isNotBlank()) step.target else "",
                )
                "media_control" -> executeMediaControl(step.target.ifBlank { step.text })
                "set_setting" -> {
                    val key = step.setting.ifBlank { step.target }.lowercase(Locale.ROOT).trim()
                    if (onSettingChange != null) {
                        onSettingChange(key, step.enabled)
                    } else {
                        false to "Setting changes are unavailable right now."
                    }
                }
                "call_action" -> {
                    val op = step.target.ifBlank { step.text }.lowercase(Locale.ROOT).trim()
                    if (onCallAction != null) {
                        onCallAction(op)
                    } else {
                        false to "Phone call control is unavailable right now."
                    }
                }
                "wake_or_unlock" -> {
                    val requestUnlock = step.target.contains("unlock", ignoreCase = true) || step.enabled
                    if (onWakeOrUnlock != null) {
                        onWakeOrUnlock(requestUnlock)
                    } else {
                        wakeOrUnlockFallback(requestUnlock)
                    }
                }
                "click" -> {
                    if (a11y == null) {
                        false to "Enable Accessibility Control to tap inside open apps."
                    } else {
                        a11y.clickNode(step.target.ifBlank { step.text })
                    }
                }
                "type_text" -> {
                    if (a11y == null) {
                        false to "Enable Accessibility Control to type inside open apps."
                    } else {
                        a11y.typeIntoNode(step.target, step.text, step.pressEnter)
                    }
                }
                "scroll" -> {
                    if (a11y == null) {
                        false to "Enable Accessibility Control to scroll inside open apps."
                    } else {
                        a11y.scroll(step.direction.ifBlank { "down" })
                    }
                }
                "global_action" -> {
                    if (a11y == null) {
                        false to "Enable Accessibility Control for system navigation actions."
                    } else {
                        a11y.runGlobalAction(step.target.ifBlank { step.text })
                    }
                }
                "open_url" -> openSafeUrl(step.url.ifBlank { step.target })
                "device_info" -> true to deviceStatus.getSummary()
                "wait" -> {
                    delay(step.waitMs.coerceIn(200L, 5000L))
                    true to "Waited ${step.waitMs}ms."
                }
                "respond", "ask_user" -> true to step.text.ifBlank { step.target.ifBlank { "Done." } }
                else -> false to "Skipped unsupported action: ${step.action}"
            }

            logs.add(msg)
            if (!ok) {
                allOk = false
                break
            }

            if (step.action == "click" && index < steps.lastIndex) {
                delay(280L)
            }
        }

        return ExecutionResult(
            ok = allOk,
            summary = logs.lastOrNull().orEmpty().ifBlank { "Done." },
            logs = logs,
        )
    }

    /**
     * Launches an installed app AND genuinely verifies whether it became the active foreground window.
     */
    private suspend fun executeAndVerifyLaunch(
        query: String,
        a11y: CommanderAccessibilityService?,
    ): Pair<Boolean, String> {
        val result = appLauncher.launchApp(query)
        if (!result.success) {
            return false to result.message
        }
        val pkg = result.packageName ?: return true to result.message

        val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (pm?.isInteractive == false || km?.isKeyguardLocked == true) {
            return false to "Launch requested for $query, but your phone is locked. Unlock it to open the app."
        }

        if (a11y == null) {
            return true to "${result.message} (Enable Accessibility for foreground verification.)"
        }

        val verified = verifyPackageInForeground(pkg, timeoutMs = 4500L)
        return if (verified) {
            true to result.message
        } else {
            false to "Triggered launch for $query, but it did not come to the foreground."
        }
    }

    private suspend fun verifyPackageInForeground(pkg: String, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val active = CommanderAccessibilityService.instance?.getActivePackage().orEmpty()
            if (active.equals(pkg, ignoreCase = true)) {
                delay(260L)
                return true
            }
            delay(140L)
        }
        return false
    }

    /**
     * Uses Android's official MEDIA_PLAY_FROM_SEARCH intent (no hardcoded app packages)
     * and verifies real audio playback using AudioManager.isMusicActive.
     */
    private suspend fun executeAndVerifyPlayMedia(
        query: String,
        preferredApp: String,
    ): Pair<Boolean, String> {
        val cleanQuery = query.trim()
        val matchedApp = if (preferredApp.isNotBlank()) appLauncher.findBestMatch(preferredApp) else null
        if (preferredApp.isNotBlank() && matchedApp == null) {
            return false to "No installed media app matched \"$preferredApp\"."
        }

        val intent = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*")
            putExtra(SearchManager.QUERY, cleanQuery)
            if (matchedApp != null) {
                setPackage(matchedApp.packageName)
            }
        }

        val resolved = intent.resolveActivity(context.packageManager)
        val launched = try {
            if (resolved != null) {
                context.startActivity(intent)
                true
            } else if (matchedApp != null) {
                // Fallback: open the matched app directly if it doesn't register MEDIA_PLAY_FROM_SEARCH
                appLauncher.launchApp(matchedApp.label).success
            } else {
                false
            }
        } catch (_: Exception) {
            false
        }

        if (!launched) {
            return false to if (preferredApp.isNotBlank()) {
                "$preferredApp could not start playback for \"$cleanQuery\"."
            } else {
                "No installed media player handled \"$cleanQuery\"."
            }
        }

        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        if (waitForMusicActive(am, timeoutMs = 3500L)) {
            return true to "Now playing${if (cleanQuery.isNotEmpty()) " \"$cleanQuery\"" else ""}${if (matchedApp != null) " in ${matchedApp.label}" else ""}."
        }

        // Send a single official MEDIA_PLAY key event in case the player opened paused
        dispatchMediaKey(am, KeyEvent.KEYCODE_MEDIA_PLAY)
        if (waitForMusicActive(am, timeoutMs = 2000L)) {
            return true to "Started playback${if (cleanQuery.isNotEmpty()) " for \"$cleanQuery\"" else ""}."
        }

        return false to "Opened ${matchedApp?.label ?: "media player"}, but playback has not started yet."
    }

    private suspend fun waitForMusicActive(am: AudioManager?, timeoutMs: Long): Boolean {
        if (am == null) return false
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (am.isMusicActive) return true
            delay(250L)
        }
        return false
    }

    private fun executeMediaControl(command: String): Pair<Boolean, String> {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return false to "Audio manager unavailable."
        val keyCode = when (command.lowercase(Locale.ROOT).trim()) {
            "play", "resume" -> KeyEvent.KEYCODE_MEDIA_PLAY
            "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
            "play_pause", "toggle" -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            "next", "skip" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "previous", "prev", "back" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            "stop" -> KeyEvent.KEYCODE_MEDIA_STOP
            else -> return false to "Unsupported media control: $command"
        }
        val ok = dispatchMediaKey(am, keyCode)
        return if (ok) {
            true to "Sent media command: $command."
        } else {
            false to "Failed to send media command: $command."
        }
    }

    private fun dispatchMediaKey(am: AudioManager?, keyCode: Int): Boolean {
        if (am == null) return false
        return try {
            val now = SystemClock.uptimeMillis()
            am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
            am.dispatchMediaKeyEvent(KeyEvent(now, now + 20, KeyEvent.ACTION_UP, keyCode, 0))
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun wakeOrUnlockFallback(requestUnlock: Boolean): Pair<Boolean, String> {
        val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        val intent = Intent(context, WakeActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(WakeActivity.EXTRA_REQUEST_UNLOCK, requestUnlock)
        }
        return try {
            context.startActivity(intent)
            if (km?.isKeyguardLocked == true && requestUnlock) {
                true to "Screen awake — please complete Android unlock."
            } else {
                true to "Phone screen is awake."
            }
        } catch (e: Exception) {
            false to "Could not wake screen: ${e.localizedMessage ?: "unknown error"}"
        }
    }

    private fun openSafeUrl(rawUrl: String): Pair<Boolean, String> {
        val url = rawUrl.trim()
        if (!SAFE_URL_PATTERN.containsMatchIn(url)) {
            return false to "Blocked unsafe URL scheme."
        }
        return try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val resolved = intent.resolveActivity(context.packageManager)
            if (resolved == null) {
                return false to "No app available to open $url"
            }
            context.startActivity(intent)
            true to "Opened $url"
        } catch (e: Exception) {
            false to "Could not open URL: ${e.localizedMessage ?: "unknown error"}"
        }
    }

    private fun isDestructiveStep(step: ActionStep): Boolean {
        return when (step.action) {
            "global_action" -> {
                val t = step.target.lowercase(Locale.ROOT)
                t == "lock" || t == "lock_screen"
            }
            "click" -> DESTRUCTIVE_PATTERN.containsMatchIn(step.target)
            "type_text" -> step.pressEnter && DESTRUCTIVE_PATTERN.containsMatchIn(step.target)
            else -> false
        }
    }

    private fun isSendStep(step: ActionStep): Boolean {
        return when (step.action) {
            "click" -> SEND_PATTERN.containsMatchIn(step.target)
            "type_text" -> step.pressEnter &&
                (SEND_PATTERN.containsMatchIn(step.target) || step.reason.contains("send", ignoreCase = true))
            else -> false
        }
    }

    private fun describeStep(step: ActionStep): String = when (step.action) {
        "click" -> "Tap \"${step.target}\""
        "type_text" -> "Type \"${step.text}\" into \"${step.target.ifBlank { "active field" }}\""
        "global_action" -> "Run system action \"${step.target}\""
        "launch_app" -> "Open \"${step.target}\""
        "play_media" -> "Play \"${step.text.ifBlank { step.target }}\""
        "media_control" -> "Media \"${step.target}\""
        "set_setting" -> "Set ${step.setting} to ${if (step.enabled) "ON" else "OFF"}"
        "call_action" -> "${step.target} incoming call"
        "open_url" -> "Open \"${step.url}\""
        else -> "${step.action} ${step.target}".trim()
    }
}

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

enum class ExecutionStatus {
    PENDING,
    IN_PROGRESS,
    SUCCESS,
    PARTIAL_SUCCESS,
    FAILED,
    PERMISSION_REQUIRED,
    NEEDS_CLARIFICATION,
}

data class ExecutionResult(
    val status: ExecutionStatus,
    val summary: String,
    val logs: List<String>,
) {
    val ok: Boolean
        get() = status == ExecutionStatus.SUCCESS
}

/**
 * Executes allowlisted multi-step action plans with strict 7-state verification tracking,
 * safety confirmation gates, real contact calling, verified in-call controls, verified
 * clipboard writes, media verification, and zero hardcoded app package names.
 */
class ActionExecutor(
    private val context: Context,
    private val appLauncher: AppLauncher,
    private val deviceStatus: DeviceStatusProvider,
) {

    private val contactFinder = ContactFinder(context)
    private val clipboardHelper = ClipboardHelper(context)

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
            "^(https?://|tel:|sms:|mailto:|geo:|google\\.navigation:)",
            RegexOption.IGNORE_CASE,
        )
    }

    suspend fun execute(
        steps: List<ActionStep>,
        confirmBeforeSend: Boolean = true,
        callController: CallController? = null,
        onSettingChange: ((setting: String, enabled: Boolean) -> Pair<ExecutionStatus, String>)? = null,
        onWakeOrUnlock: ((requestUnlock: Boolean) -> Pair<ExecutionStatus, String>)? = null,
        onConfirm: suspend (ActionStep, String) -> Boolean,
    ): ExecutionResult {
        if (steps.isEmpty()) {
            return ExecutionResult(
                status = ExecutionStatus.SUCCESS,
                summary = "No actions required.",
                logs = emptyList(),
            )
        }

        val logs = ArrayList<String>()
        var succeededCount = 0
        var lastStatus = ExecutionStatus.PENDING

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
                    val finalStatus = if (succeededCount > 0) {
                        ExecutionStatus.PARTIAL_SUCCESS
                    } else {
                        ExecutionStatus.FAILED
                    }
                    return ExecutionResult(
                        status = finalStatus,
                        summary = "Cancelled before \"$desc\".",
                        logs = logs,
                    )
                }
            }

            val a11y = CommanderAccessibilityService.instance
            val (stepStatus, msg) = when (step.action) {
                "launch_app" -> executeAndVerifyLaunch(step.target.ifBlank { step.text }, a11y)
                "play_media" -> executeAndVerifyPlayMedia(
                    query = step.text.ifBlank { step.target },
                    preferredApp = if (step.text.isNotBlank()) step.target else "",
                    a11y = a11y,
                )
                "media_control" -> executeMediaControl(step.target.ifBlank { step.text })
                "call_notification_action" -> {
                    val mnl = MediaNotificationListener.instance
                        ?: return ExecutionResult(
                            status = ExecutionStatus.PERMISSION_REQUIRED,
                            summary = "Enable Media & Call Bridge inside Voice Commander to control call notifications.",
                            logs = logs,
                        )
                    val (st, m) = mnl.triggerCallNotificationAction(step.target.ifBlank { step.text })
                    st to m
                }
                "call_contact" -> executeCallContact(step.target.ifBlank { step.text }, callController)
                "call_action" -> executeCallAction(step.target.ifBlank { step.text }, callController)
                "volume_control" -> executeVolumeControl(step.direction.ifBlank { step.target }, callController)
                "copy_text" -> executeCopyText(step, a11y)
                "get_memory" -> executeGetMemory(step.target)
                "navigate" -> executeNavigation(step.target.ifBlank { step.text })
                "set_setting" -> {
                    val key = step.setting.ifBlank { step.target }.lowercase(Locale.ROOT).trim()
                    if (onSettingChange != null) {
                        onSettingChange(key, step.enabled)
                    } else {
                        ExecutionStatus.FAILED to "Setting changes are unavailable right now."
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
                        ExecutionStatus.PERMISSION_REQUIRED to "Enable Accessibility Control to tap inside open apps."
                    } else {
                        val (ok, m) = a11y.clickNode(step.target.ifBlank { step.text })
                        (if (ok) ExecutionStatus.SUCCESS else ExecutionStatus.FAILED) to m
                    }
                }
                "type_text" -> {
                    if (a11y == null) {
                        ExecutionStatus.PERMISSION_REQUIRED to "Enable Accessibility Control to type inside open apps."
                    } else {
                        val (ok, m) = a11y.typeIntoNode(step.target, step.text, step.pressEnter)
                        (if (ok) ExecutionStatus.SUCCESS else ExecutionStatus.FAILED) to m
                    }
                }
                "scroll" -> {
                    if (a11y == null) {
                        ExecutionStatus.PERMISSION_REQUIRED to "Enable Accessibility Control to scroll inside open apps."
                    } else {
                        val (ok, m) = a11y.scroll(step.direction.ifBlank { "down" })
                        (if (ok) ExecutionStatus.SUCCESS else ExecutionStatus.FAILED) to m
                    }
                }
                "global_action" -> {
                    if (a11y == null) {
                        ExecutionStatus.PERMISSION_REQUIRED to "Enable Accessibility Control for system navigation actions."
                    } else {
                        val (ok, m) = a11y.runGlobalAction(step.target.ifBlank { step.text })
                        (if (ok) ExecutionStatus.SUCCESS else ExecutionStatus.FAILED) to m
                    }
                }
                "open_url" -> openSafeUrl(step.url.ifBlank { step.target })
                "device_info" -> ExecutionStatus.SUCCESS to deviceStatus.getSummary()
                "wait" -> {
                    delay(step.waitMs.coerceIn(200L, 5000L))
                    ExecutionStatus.SUCCESS to "Waited ${step.waitMs}ms."
                }
                "respond" -> ExecutionStatus.SUCCESS to step.text.ifBlank { step.target.ifBlank { "Done." } }
                "ask_user" -> ExecutionStatus.NEEDS_CLARIFICATION to step.text.ifBlank { step.target.ifBlank { "Could you clarify?" } }
                else -> ExecutionStatus.FAILED to "Unsupported action: ${step.action}"
            }

            logs.add(msg)
            lastStatus = stepStatus

            if (stepStatus == ExecutionStatus.SUCCESS) {
                succeededCount++
            } else {
                val finalStatus = if (succeededCount > 0 && stepStatus == ExecutionStatus.FAILED) {
                    ExecutionStatus.PARTIAL_SUCCESS
                } else {
                    stepStatus
                }
                return ExecutionResult(
                    status = finalStatus,
                    summary = msg,
                    logs = logs,
                )
            }

            if ((step.action == "click" || step.action == "type_text") && index < steps.lastIndex) {
                delay(280L)
            }
        }

        return ExecutionResult(
            status = if (succeededCount == steps.size) ExecutionStatus.SUCCESS else lastStatus,
            summary = logs.lastOrNull().orEmpty().ifBlank { "Done." },
            logs = logs,
        )
    }

    private suspend fun executeAndVerifyLaunch(
        query: String,
        a11y: CommanderAccessibilityService?,
    ): Pair<ExecutionStatus, String> {
        val result = appLauncher.launchApp(query)
        if (!result.success) {
            return ExecutionStatus.FAILED to result.message
        }
        val pkg = result.packageName ?: return ExecutionStatus.SUCCESS to result.message

        val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (pm?.isInteractive == false || km?.isKeyguardLocked == true) {
            return ExecutionStatus.PARTIAL_SUCCESS to "Launch requested for $query, but your phone is locked. Unlock it to see the app."
        }

        if (a11y == null) {
            return ExecutionStatus.PARTIAL_SUCCESS to "${result.message} Enable Accessibility Control to verify foreground state."
        }

        val verified = verifyPackageInForeground(pkg, timeoutMs = 4500L)
        return if (verified) {
            ExecutionStatus.SUCCESS to result.message
        } else {
            ExecutionStatus.FAILED to "Triggered launch for $query, but it did not come to the foreground."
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

    private suspend fun executeAndVerifyPlayMedia(
        query: String,
        preferredApp: String,
        a11y: CommanderAccessibilityService?,
    ): Pair<ExecutionStatus, String> {
        val cleanQuery = query.trim()
        val matchedApp = if (preferredApp.isNotBlank()) appLauncher.findBestMatch(preferredApp) else null
        if (preferredApp.isNotBlank() && matchedApp == null) {
            return ExecutionStatus.FAILED to "No installed media app matched \"$preferredApp\"."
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
                appLauncher.launchApp(matchedApp.label).success
            } else {
                false
            }
        } catch (_: Exception) {
            false
        }

        if (!launched) {
            return ExecutionStatus.FAILED to if (preferredApp.isNotBlank()) {
                "$preferredApp could not start playback for \"$cleanQuery\"."
            } else {
                "No installed media player handled \"$cleanQuery\"."
            }
        }

        if (matchedApp != null && a11y != null) {
            verifyPackageInForeground(matchedApp.packageName, timeoutMs = 2800L)
        }

        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        if (waitForMusicActive(am, timeoutMs = 3500L)) {
            return ExecutionStatus.SUCCESS to
                "Now playing${if (cleanQuery.isNotEmpty()) " \"$cleanQuery\"" else ""}${if (matchedApp != null) " in ${matchedApp.label}" else ""}."
        }

        dispatchMediaKey(am, KeyEvent.KEYCODE_MEDIA_PLAY)
        if (waitForMusicActive(am, timeoutMs = 2200L)) {
            return ExecutionStatus.SUCCESS to
                "Started playback${if (cleanQuery.isNotEmpty()) " for \"$cleanQuery\"" else ""}${if (matchedApp != null) " in ${matchedApp.label}" else ""}."
        }

        return ExecutionStatus.PARTIAL_SUCCESS to
            "Opened ${matchedApp?.label ?: "media player"} for \"$cleanQuery\", but audio playback has not started yet."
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

    private suspend fun executeMediaControl(command: String): Pair<ExecutionStatus, String> {
        val normalized = command.lowercase(Locale.ROOT).trim()
        val listener = MediaNotificationListener.instance
        if (listener != null) {
            val result = listener.controlMedia(normalized)
            if (result != null) return result
        }

        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return ExecutionStatus.FAILED to "Audio manager unavailable."
        val keyCode = when (normalized) {
            "play", "resume" -> KeyEvent.KEYCODE_MEDIA_PLAY
            "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
            "play_pause", "toggle" -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            "next", "skip", "change", "next_song" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "previous", "prev", "back" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            "stop" -> KeyEvent.KEYCODE_MEDIA_STOP
            else -> return ExecutionStatus.NEEDS_CLARIFICATION to "Unsupported media control: $command"
        }
        val ok = dispatchMediaKey(am, keyCode)
        return if (ok) {
            val hint = if (listener == null) " (Enable Media & Call Bridge for verified song switching.)" else ""
            ExecutionStatus.PARTIAL_SUCCESS to "Sent media command: $command$hint"
        } else {
            ExecutionStatus.FAILED to "Failed to send media command: $command."
        }
    }

    private suspend fun executeCallContact(
        query: String,
        callController: CallController?,
    ): Pair<ExecutionStatus, String> {
        return when (val lookup = contactFinder.findContact(query)) {
            is ContactLookupResult.PermissionNeeded -> ExecutionStatus.PERMISSION_REQUIRED to lookup.message
            is ContactLookupResult.Missing -> ExecutionStatus.NEEDS_CLARIFICATION to lookup.message
            is ContactLookupResult.Multiple -> {
                val names = lookup.matches.joinToString(", ") { "${it.name} (${it.number})" }
                ExecutionStatus.NEEDS_CLARIFICATION to "Multiple contacts matched \"$query\": $names. Which one should I call?"
            }
            is ContactLookupResult.Single -> {
                val (status, msg) = contactFinder.placeCall(lookup.match)
                if (status != ExecutionStatus.IN_PROGRESS) {
                    return status to msg
                }
                if (callController == null || !callController.hasReadPhoneStatePermission()) {
                    return ExecutionStatus.PARTIAL_SUCCESS to "Call initiated for ${lookup.match.name} (grant Phone State permission to verify)."
                }
                val started = verifyCallState(callController, expected = setOf("in_call"), timeoutMs = 3500L)
                if (started) {
                    ExecutionStatus.SUCCESS to "Calling ${lookup.match.name}."
                } else {
                    ExecutionStatus.PARTIAL_SUCCESS to "Call requested for ${lookup.match.name}, waiting for carrier connection."
                }
            }
        }
    }

    private suspend fun executeCallAction(
        opRaw: String,
        callController: CallController?,
    ): Pair<ExecutionStatus, String> {
        val cc = callController ?: return ExecutionStatus.FAILED to "Phone call controller is unavailable."
        return when (opRaw.lowercase(Locale.ROOT).trim()) {
            "answer", "accept", "pick_up", "pickup" -> {
                val (status, msg) = cc.answerRingingCall()
                if (status != ExecutionStatus.IN_PROGRESS) return status to msg
                if (verifyCallState(cc, setOf("in_call"), timeoutMs = 3000L)) {
                    ExecutionStatus.SUCCESS to "Call answered."
                } else {
                    ExecutionStatus.PARTIAL_SUCCESS to msg
                }
            }
            "reject", "decline", "end", "hang_up", "hangup" -> {
                val (status, msg) = cc.endOrRejectCall()
                if (status != ExecutionStatus.IN_PROGRESS) return status to msg
                if (verifyCallState(cc, setOf("idle"), timeoutMs = 3000L)) {
                    ExecutionStatus.SUCCESS to "Call ended."
                } else {
                    ExecutionStatus.PARTIAL_SUCCESS to msg
                }
            }
            "speaker_on" -> cc.setSpeaker(true)
            "speaker_off" -> cc.setSpeaker(false)
            "mute" -> cc.setMicMute(true)
            "unmute" -> cc.setMicMute(false)
            "hold" -> cc.unsupportedDialerAction("Holding a call")
            "resume" -> cc.unsupportedDialerAction("Resuming a held call")
            "conference", "merge", "add_caller" -> cc.unsupportedDialerAction("Adding callers / creating a conference call")
            else -> ExecutionStatus.NEEDS_CLARIFICATION to "Unsupported call action: $opRaw"
        }
    }

    private suspend fun verifyCallState(
        cc: CallController,
        expected: Set<String>,
        timeoutMs: Long,
    ): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (cc.currentCallState in expected) return true
            delay(180L)
        }
        return false
    }

    private fun executeVolumeControl(
        direction: String,
        callController: CallController?,
    ): Pair<ExecutionStatus, String> {
        val cc = callController ?: CallController(context) { _, _ -> }
        return cc.adjustVolume(direction, targetCallStream = cc.isInActiveCall())
    }

    private fun executeCopyText(
        step: ActionStep,
        a11y: CommanderAccessibilityService?,
    ): Pair<ExecutionStatus, String> {
        val source = step.target.lowercase(Locale.ROOT).trim()
        val textToCopy = when {
            step.text.isNotBlank() && source != "previous_response" && source != "previous_user" && source != "selected_text" ->
                step.text
            source == "previous_response" || source == "last_response" || source == "assistant" ->
                ConversationMemory.getLastByRole(context, "assistant")?.text.orEmpty()
            source == "previous_user" || source == "last_user" || source == "user" ->
                ConversationMemory.getLastByRole(context, "user")?.text.orEmpty()
            source == "selected_text" || source == "selection" || source == "screen" ->
                a11y?.getSelectedOrFocusedText().orEmpty()
            else -> {
                // Try explicit text, then selected text, then last assistant reply
                step.text.ifBlank {
                    a11y?.getSelectedOrFocusedText().orEmpty()
                        .ifBlank { ConversationMemory.getLastByRole(context, "assistant")?.text.orEmpty() }
                }
            }
        }
        return clipboardHelper.copyAndVerify(textToCopy)
    }

    private fun executeGetMemory(roleFilter: String): Pair<ExecutionStatus, String> {
        val recent = ConversationMemory.getRecentTurns(context)
        if (recent.isEmpty()) {
            return ExecutionStatus.SUCCESS to "I don't have any messages in my recent ${ConversationMemory.getRetentionSec(context)}-second memory."
        }
        val target = when (roleFilter.lowercase(Locale.ROOT).trim()) {
            "user", "previous_user" -> recent.lastOrNull { it.role == "user" }
            "assistant", "previous_response" -> recent.lastOrNull { it.role == "assistant" }
            else -> recent.lastOrNull { it.role == "user" } ?: recent.lastOrNull()
        }
        return if (target != null) {
            ExecutionStatus.SUCCESS to "Previously (${target.role}): \"${target.text}\""
        } else {
            ExecutionStatus.SUCCESS to "No matching message found in recent memory."
        }
    }

    private fun executeNavigation(destinationRaw: String): Pair<ExecutionStatus, String> {
        val prefs = context.getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE)
        val homeAddress = prefs.getString(MainActivity.KEY_HOME_ADDRESS, "").orEmpty().trim()
        val dest = when (destinationRaw.lowercase(Locale.ROOT).trim()) {
            "home", "my home" -> {
                if (homeAddress.isEmpty()) {
                    return ExecutionStatus.NEEDS_CLARIFICATION to
                        "Your home address is not saved yet. Save it in Voice Commander Settings so I can navigate there."
                }
                homeAddress
            }
            else -> destinationRaw.trim()
        }
        if (dest.isEmpty()) {
            return ExecutionStatus.NEEDS_CLARIFICATION to "Where would you like to navigate?"
        }
        return openSafeUrl("google.navigation:q=${Uri.encode(dest)}")
            .let { (status, msg) ->
                if (status == ExecutionStatus.SUCCESS) {
                    status to "Started navigation to $dest."
                } else {
                    openSafeUrl("https://www.google.com/maps/dir/?api=1&destination=${Uri.encode(dest)}")
                }
            }
    }

    private fun dispatchMediaKey(am: AudioManager?, keyCode: Int): Boolean {
        if (am == null) return false
        return try {
            val downTime = SystemClock.uptimeMillis()
            am.dispatchMediaKeyEvent(KeyEvent(downTime, downTime, KeyEvent.ACTION_DOWN, keyCode, 0))
            val upTime = SystemClock.uptimeMillis()
            am.dispatchMediaKeyEvent(KeyEvent(downTime, upTime, KeyEvent.ACTION_UP, keyCode, 0))
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun wakeOrUnlockFallback(requestUnlock: Boolean): Pair<ExecutionStatus, String> {
        val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        val intent = Intent(context, WakeActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(WakeActivity.EXTRA_REQUEST_UNLOCK, requestUnlock)
        }
        return try {
            context.startActivity(intent)
            if (km?.isKeyguardLocked == true && requestUnlock) {
                ExecutionStatus.PARTIAL_SUCCESS to "Screen awake — please complete Android unlock."
            } else {
                ExecutionStatus.SUCCESS to "Phone screen is awake."
            }
        } catch (e: Exception) {
            ExecutionStatus.FAILED to "Could not wake screen: ${e.localizedMessage ?: "unknown error"}"
        }
    }

    private fun openSafeUrl(rawUrl: String): Pair<ExecutionStatus, String> {
        val url = rawUrl.trim()
        if (!SAFE_URL_PATTERN.containsMatchIn(url)) {
            return ExecutionStatus.FAILED to "Blocked unsafe URL scheme."
        }
        return try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val resolved = intent.resolveActivity(context.packageManager)
            if (resolved == null) {
                return ExecutionStatus.FAILED to "No app available to open $url"
            }
            context.startActivity(intent)
            ExecutionStatus.SUCCESS to "Opened $url"
        } catch (e: Exception) {
            ExecutionStatus.FAILED to "Could not open URL: ${e.localizedMessage ?: "unknown error"}"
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
        "call_contact" -> "Call \"${step.target}\""
        "call_action" -> "Call action \"${step.target}\""
        "volume_control" -> "Volume ${step.direction}"
        "copy_text" -> "Copy ${step.target.ifBlank { "text" }}"
        "set_setting" -> "Set ${step.setting} to ${if (step.enabled) "ON" else "OFF"}"
        "open_url" -> "Open \"${step.url}\""
        else -> "${step.action} ${step.target}".trim()
    }
}

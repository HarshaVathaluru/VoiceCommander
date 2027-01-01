package com.voicecommander.android

import android.content.Context
import android.content.Intent
import android.net.Uri
import kotlinx.coroutines.delay
import java.util.Locale

data class ExecutionResult(
    val ok: Boolean,
    val summary: String,
    val logs: List<String>,
)

/**
 * Executes allowlisted Gemini action plans sequentially with safety confirmation gates.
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
                "launch_app" -> {
                    val result = appLauncher.launchApp(step.target.ifBlank { step.text })
                    if (result.success && index < steps.lastIndex && result.packageName != null) {
                        waitForPackage(result.packageName, timeoutMs = 4500L)
                    }
                    result.success to result.message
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
                delay(260L)
            }
        }

        return ExecutionResult(
            ok = allOk,
            summary = logs.lastOrNull().orEmpty().ifBlank { "Done." },
            logs = logs,
        )
    }

    private suspend fun waitForPackage(pkg: String, timeoutMs: Long) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val active = CommanderAccessibilityService.instance?.getActivePackage().orEmpty()
            if (active.equals(pkg, ignoreCase = true)) {
                delay(320L)
                return
            }
            delay(120L)
        }
        delay(220L)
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
            "type_text" -> step.pressEnter && (SEND_PATTERN.containsMatchIn(step.target) || step.reason.contains("send", ignoreCase = true))
            else -> false
        }
    }

    private fun describeStep(step: ActionStep): String = when (step.action) {
        "click" -> "Tap \"${step.target}\""
        "type_text" -> "Type \"${step.text}\" into \"${step.target.ifBlank { "active field" }}\""
        "global_action" -> "Run system action \"${step.target}\""
        "launch_app" -> "Open \"${step.target}\""
        "open_url" -> "Open \"${step.url}\""
        else -> "${step.action} ${step.target}".trim()
    }
}

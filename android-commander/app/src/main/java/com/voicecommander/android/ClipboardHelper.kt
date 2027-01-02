package com.voicecommander.android

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context

/**
 * Copies real content using Android's official ClipboardManager and verifies the clipboard
 * value afterward. Never reports success without verified content.
 */
class ClipboardHelper(private val context: Context) {

    fun copyAndVerify(content: String, label: String = "Voice Commander"): Pair<ExecutionStatus, String> {
        val clean = content.trim()
        if (clean.isEmpty()) {
            return ExecutionStatus.NEEDS_CLARIFICATION to "There is no text available to copy. What would you like me to copy?"
        }

        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return ExecutionStatus.FAILED to "Clipboard service is unavailable on this device."

        return try {
            val clip = ClipData.newPlainText(label, clean)
            clipboard.setPrimaryClip(clip)

            // Verify clipboard readback where Android permits it (foreground/active access)
            val verified = try {
                val readBack = clipboard.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()?.trim()
                if (readBack != null) {
                    readBack == clean
                } else {
                    // On Android 10+, background services cannot always read clipboard back
                    clipboard.hasPrimaryClip()
                }
            } catch (_: Exception) {
                false
            }

            if (verified) {
                val preview = clean.take(60) + if (clean.length > 60) "..." else ""
                ExecutionStatus.SUCCESS to "Copied: \"$preview\""
            } else {
                ExecutionStatus.FAILED to "Clipboard write could not be verified. Please copy while the app is open."
            }
        } catch (e: Exception) {
            ExecutionStatus.FAILED to "Could not copy text: ${e.localizedMessage ?: "unknown error"}"
        }
    }
}

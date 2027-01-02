package com.voicecommander.android

import android.content.Context

data class MemoryTurn(
    val role: String, // "user" | "assistant" | "action"
    val text: String,
    val timestampMs: Long,
    val status: String = "",
    val languageTag: String = "",
)

/**
 * Thread-safe rolling short-term conversation memory (default 50 seconds, user-configurable).
 * Shared across voice (FloatingOrbService) and text (MainActivity) without writing sensitive
 * transcripts to persistent disk. Automatically expires old entries based on timestamps.
 */
object ConversationMemory {

    const val DEFAULT_RETENTION_SEC = 50
    private const val MAX_ENTRIES = 30

    private val lock = Any()
    private val turns = ArrayDeque<MemoryTurn>()

    @Volatile
    var lastLanguageTag: String = ""
        private set

    fun getRetentionSec(context: Context): Int {
        val prefs = context.getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getInt(MainActivity.KEY_MEMORY_WINDOW_SEC, DEFAULT_RETENTION_SEC).coerceIn(10, 600)
    }

    fun record(
        context: Context,
        role: String,
        text: String,
        status: String = "",
        languageTag: String = "",
    ) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        val now = System.currentTimeMillis()
        val windowMs = getRetentionSec(context) * 1000L

        synchronized(lock) {
            pruneLocked(now, windowMs)
            if (turns.size >= MAX_ENTRIES) {
                turns.removeFirst()
            }
            turns.addLast(
                MemoryTurn(
                    role = role,
                    text = clean.take(400),
                    timestampMs = now,
                    status = status,
                    languageTag = languageTag,
                ),
            )
            if (languageTag.isNotBlank()) {
                lastLanguageTag = languageTag
            }
        }
    }

    fun getRecentTurns(context: Context): List<MemoryTurn> {
        val now = System.currentTimeMillis()
        val windowMs = getRetentionSec(context) * 1000L
        synchronized(lock) {
            pruneLocked(now, windowMs)
            return turns.toList()
        }
    }

    fun getLastByRole(context: Context, role: String): MemoryTurn? {
        val now = System.currentTimeMillis()
        val windowMs = getRetentionSec(context) * 1000L
        synchronized(lock) {
            pruneLocked(now, windowMs)
            return turns.lastOrNull { it.role.equals(role, ignoreCase = true) }
        }
    }

    fun formatForPrompt(context: Context): String {
        val recent = getRecentTurns(context)
        if (recent.isEmpty()) return "none"
        val now = System.currentTimeMillis()
        return recent.takeLast(10).joinToString("\n") { t ->
            val ageSec = ((now - t.timestampMs) / 1000L).coerceAtLeast(0L)
            val statusPart = if (t.status.isNotBlank()) " [${t.status}]" else ""
            "- (${ageSec}s ago) ${t.role}$statusPart: ${t.text}"
        }
    }

    fun clear() {
        synchronized(lock) {
            turns.clear()
            lastLanguageTag = ""
        }
    }

    private fun pruneLocked(nowMs: Long, windowMs: Long) {
        while (turns.isNotEmpty() && nowMs - turns.first().timestampMs > windowMs) {
            turns.removeFirst()
        }
    }
}

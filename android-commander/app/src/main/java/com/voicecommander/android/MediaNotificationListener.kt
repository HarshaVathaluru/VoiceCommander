package com.voicecommander.android

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.text.TextUtils
import kotlinx.coroutines.delay

/**
 * Official Android NotificationListenerService providing:
 *  1) Direct, verified MediaSession control (next, previous, play, pause, stop) + real now-playing metadata
 *     across ALL media apps without hardcoded package names.
 *  2) Live access to incoming call notification action PendingIntents as an official fallback when
 *     an OEM dialer ignores TelecomManager during screen-off / locked heads-up call popups.
 */
class MediaNotificationListener : NotificationListenerService() {

    companion object {
        @Volatile
        var instance: MediaNotificationListener? = null
            private set

        fun isEnabled(context: Context): Boolean {
            val expected = ComponentName(context, MediaNotificationListener::class.java).flattenToString()
            val flat = Settings.Secure.getString(
                context.contentResolver,
                "enabled_notification_listeners",
            ) ?: return false
            val splitter = TextUtils.SimpleStringSplitter(':')
            splitter.setString(flat)
            while (splitter.hasNext()) {
                if (splitter.next().equals(expected, ignoreCase = true)) return true
            }
            return false
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
    }

    override fun onListenerDisconnected() {
        if (instance === this) instance = null
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    private fun getActiveControllers(): List<MediaController> {
        return try {
            val msm = getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager
                ?: return emptyList()
            val component = ComponentName(this, MediaNotificationListener::class.java)
            msm.getActiveSessions(component)
        } catch (_: SecurityException) {
            emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun pickBestController(): MediaController? {
        val controllers = getActiveControllers()
        if (controllers.isEmpty()) return null
        return controllers.firstOrNull {
            it.playbackState?.state == PlaybackState.STATE_PLAYING
        } ?: controllers.firstOrNull {
            val state = it.playbackState?.state
            state == PlaybackState.STATE_PAUSED || state == PlaybackState.STATE_BUFFERING
        } ?: controllers.firstOrNull()
    }

    fun getActiveMediaSummary(): String {
        val ctrl = pickBestController() ?: return "none"
        val title = ctrl.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty().trim()
        val artist = ctrl.metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST).orEmpty().trim()
        val state = when (ctrl.playbackState?.state) {
            PlaybackState.STATE_PLAYING -> "playing"
            PlaybackState.STATE_PAUSED -> "paused"
            PlaybackState.STATE_BUFFERING -> "buffering"
            PlaybackState.STATE_STOPPED -> "stopped"
            else -> "unknown"
        }
        val parts = ArrayList<String>()
        parts.add("state=$state")
        parts.add("app=${ctrl.packageName}")
        if (title.isNotEmpty()) parts.add("title=$title")
        if (artist.isNotEmpty()) parts.add("artist=$artist")
        return parts.joinToString(", ")
    }

    suspend fun controlMedia(command: String): Pair<ExecutionStatus, String>? {
        val ctrl = pickBestController() ?: return null
        val tc = ctrl.transportControls
        val beforeTitle = ctrl.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty().trim()
        val beforeState = ctrl.playbackState?.state

        val op = command.lowercase().trim()
        when (op) {
            "play", "resume" -> tc.play()
            "pause" -> tc.pause()
            "play_pause", "toggle" -> {
                if (beforeState == PlaybackState.STATE_PLAYING) tc.pause() else tc.play()
            }
            "next", "skip", "change", "next_song" -> tc.skipToNext()
            "previous", "prev", "back" -> tc.skipToPrevious()
            "stop" -> tc.stop()
            else -> return null
        }

        // Verify real playback change
        val deadline = System.currentTimeMillis() + 2600L
        while (System.currentTimeMillis() < deadline) {
            delay(220L)
            val afterCtrl = pickBestController() ?: ctrl
            val afterTitle = afterCtrl.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty().trim()
            val afterState = afterCtrl.playbackState?.state

            when (op) {
                "next", "skip", "change", "next_song", "previous", "prev", "back" -> {
                    if (afterTitle.isNotEmpty() && afterTitle != beforeTitle) {
                        return ExecutionStatus.SUCCESS to "Now playing: $afterTitle"
                    }
                }
                "pause", "stop" -> {
                    if (afterState != PlaybackState.STATE_PLAYING) {
                        return ExecutionStatus.SUCCESS to "Playback paused."
                    }
                }
                "play", "resume" -> {
                    if (afterState == PlaybackState.STATE_PLAYING) {
                        val suffix = if (afterTitle.isNotEmpty()) ": $afterTitle" else ""
                        return ExecutionStatus.SUCCESS to "Playing$suffix"
                    }
                }
                "play_pause", "toggle" -> {
                    if (afterState != beforeState) {
                        val label = if (afterState == PlaybackState.STATE_PLAYING) "Playing" else "Paused"
                        return ExecutionStatus.SUCCESS to "$label."
                    }
                }
            }
        }

        val currentTitle = pickBestController()?.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty().trim()
        return if (op in setOf("next", "skip", "change", "next_song", "previous", "prev", "back")) {
            val detail = if (currentTitle.isNotEmpty()) " (current track: $currentTitle)" else ""
            ExecutionStatus.PARTIAL_SUCCESS to "Sent $op command to media session$detail."
        } else {
            ExecutionStatus.PARTIAL_SUCCESS to "Sent $op command to active media session."
        }
    }

    /**
     * Returns real action button titles from any active incoming-call notification (zero hardcoding).
     */
    fun getActiveCallNotificationActions(): List<String> {
        return try {
            val callNotifs = activeNotifications?.filter { sbn ->
                sbn.notification.category == Notification.CATEGORY_CALL
            }.orEmpty()
            val labels = ArrayList<String>()
            for (sbn in callNotifs) {
                sbn.notification.actions?.forEach { act ->
                    val title = act.title?.toString()?.trim().orEmpty()
                    if (title.isNotEmpty() && title !in labels) {
                        labels.add(title)
                    }
                }
            }
            labels
        } catch (_: Exception) {
            emptyList()
        }
    }

    /**
     * Triggers an active call notification's official PendingIntent matching `labelQuery`.
     */
    fun triggerCallNotificationAction(labelQuery: String): Pair<ExecutionStatus, String> {
        val q = labelQuery.trim()
        if (q.isEmpty()) return ExecutionStatus.FAILED to "Empty call notification action."
        return try {
            val callNotifs = activeNotifications?.filter { sbn ->
                sbn.notification.category == Notification.CATEGORY_CALL
            }.orEmpty()
            for (sbn in callNotifs) {
                val action = sbn.notification.actions?.firstOrNull { act ->
                    val t = act.title?.toString()?.trim().orEmpty()
                    t.equals(q, ignoreCase = true) ||
                        (t.isNotEmpty() && (t.contains(q, ignoreCase = true) || q.contains(t, ignoreCase = true)))
                }
                if (action?.actionIntent != null) {
                    action.actionIntent.send()
                    return ExecutionStatus.IN_PROGRESS to "Triggered call notification action \"${action.title}\"."
                }
            }
            ExecutionStatus.FAILED to "No matching incoming-call notification action found for \"$q\"."
        } catch (e: Exception) {
            ExecutionStatus.FAILED to "Could not trigger call notification action: ${e.localizedMessage ?: "unknown"}"
        }
    }
}

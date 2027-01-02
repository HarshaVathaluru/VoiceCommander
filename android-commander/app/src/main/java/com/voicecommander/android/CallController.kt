package com.voicecommander.android

import android.Manifest
import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.telecom.TelecomManager
import android.telephony.PhoneStateListener
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat

/**
 * Official Android telephony state monitor & verified in-call audio/call controller.
 * Uses only public Android APIs (TelephonyCallback / PhoneStateListener, TelecomManager, AudioManager).
 * Never uses hidden APIs or falsely claims unsupported carrier/dialer operations succeeded.
 */
class CallController(
    private val context: Context,
    private val onCallStateChanged: (stateLabel: String, isRinging: Boolean) -> Unit,
) {
    private val telephonyManager = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
    private val telecomManager = context.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    private var telephonyCallback: Any? = null
    @Suppress("DEPRECATION")
    private var legacyListener: PhoneStateListener? = null
    private var isRegistered = false

    @Volatile
    var currentCallState: String = "idle"
        private set

    fun hasReadPhoneStatePermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) ==
            PackageManager.PERMISSION_GRANTED

    fun hasAnswerCallPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ANSWER_PHONE_CALLS) ==
            PackageManager.PERMISSION_GRANTED

    fun isInActiveCall(): Boolean {
        if (currentCallState == "in_call") return true
        val mode = audioManager?.mode ?: AudioManager.MODE_NORMAL
        return mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION
    }

    fun isDefaultDialer(): Boolean {
        return try {
            telecomManager?.defaultDialerPackage == context.packageName
        } catch (_: Exception) {
            false
        }
    }

    fun getDetailedStateSummary(): String {
        val speaker = isSpeakerEnabled()
        val muted = audioManager?.isMicrophoneMute == true
        val stream = if (isInActiveCall()) AudioManager.STREAM_VOICE_CALL else AudioManager.STREAM_MUSIC
        val vol = audioManager?.getStreamVolume(stream) ?: -1
        val maxVol = audioManager?.getStreamMaxVolume(stream) ?: -1
        return "call=$currentCallState, active=${isInActiveCall()}, speaker=$speaker, mic_muted=$muted, volume=$vol/$maxVol, default_dialer=${isDefaultDialer()}"
    }

    fun startMonitoring() {
        if (isRegistered || telephonyManager == null || !hasReadPhoneStatePermission()) return

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val callback = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                    override fun onCallStateChanged(state: Int) {
                        handleState(state)
                    }
                }
                telephonyManager.registerTelephonyCallback(context.mainExecutor, callback)
                telephonyCallback = callback
                isRegistered = true
            } else {
                @Suppress("DEPRECATION")
                val listener = object : PhoneStateListener() {
                    @Deprecated("Deprecated in Java")
                    override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                        handleState(state)
                    }
                }
                @Suppress("DEPRECATION")
                telephonyManager.listen(listener, PhoneStateListener.LISTEN_CALL_STATE)
                legacyListener = listener
                isRegistered = true
            }
        } catch (_: SecurityException) {
            isRegistered = false
        } catch (_: Exception) {
            isRegistered = false
        }
    }

    fun stopMonitoring() {
        if (!isRegistered || telephonyManager == null) return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (telephonyCallback as? TelephonyCallback)?.let {
                    telephonyManager.unregisterTelephonyCallback(it)
                }
                telephonyCallback = null
            } else {
                @Suppress("DEPRECATION")
                legacyListener?.let {
                    telephonyManager.listen(it, PhoneStateListener.LISTEN_NONE)
                }
                legacyListener = null
            }
        } catch (_: Exception) {
        }
        isRegistered = false
    }

    private fun handleState(state: Int) {
        val (label, ringing) = when (state) {
            TelephonyManager.CALL_STATE_RINGING -> "ringing" to true
            TelephonyManager.CALL_STATE_OFFHOOK -> "in_call" to false
            else -> "idle" to false
        }
        currentCallState = label
        onCallStateChanged(label, ringing)
    }

    @SuppressLint("MissingPermission")
    fun answerRingingCall(): Pair<ExecutionStatus, String> {
        if (!hasAnswerCallPermission()) {
            return ExecutionStatus.PERMISSION_REQUIRED to
                "Grant Phone Call permission inside Voice Commander to answer calls."
        }
        if (telecomManager == null) {
            return ExecutionStatus.FAILED to "Phone call manager is unavailable on this device."
        }
        return try {
            val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
            @Suppress("DEPRECATION")
            telecomManager.acceptRingingCall()
            val note = if (km?.isKeyguardLocked == true) {
                "Answer requested (unlock phone if your device prompts)."
            } else {
                "Incoming call answer requested."
            }
            ExecutionStatus.IN_PROGRESS to note
        } catch (_: SecurityException) {
            ExecutionStatus.PERMISSION_REQUIRED to "Android denied answering the call: grant Phone permission."
        } catch (e: Exception) {
            ExecutionStatus.FAILED to "Could not answer the call: ${e.localizedMessage ?: "no ringing call"}"
        }
    }

    @SuppressLint("MissingPermission")
    fun endOrRejectCall(): Pair<ExecutionStatus, String> {
        if (!hasAnswerCallPermission()) {
            return ExecutionStatus.PERMISSION_REQUIRED to
                "Grant Phone Call permission inside Voice Commander to end or reject calls."
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            return ExecutionStatus.FAILED to "Ending or rejecting calls via voice requires Android 9 or newer."
        }
        if (telecomManager == null) {
            return ExecutionStatus.FAILED to "Phone call manager is unavailable on this device."
        }
        return try {
            @Suppress("DEPRECATION")
            val ended = telecomManager.endCall()
            if (ended) {
                ExecutionStatus.IN_PROGRESS to "Call end/reject requested."
            } else {
                ExecutionStatus.FAILED to "No active or ringing call could be ended."
            }
        } catch (_: SecurityException) {
            ExecutionStatus.PERMISSION_REQUIRED to "Android denied ending the call: grant Phone permission."
        } catch (e: Exception) {
            ExecutionStatus.FAILED to "Could not end the call: ${e.localizedMessage ?: "unknown error"}"
        }
    }

    fun isSpeakerEnabled(): Boolean {
        val am = audioManager ?: return false
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                am.communicationDevice?.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
            } else {
                @Suppress("DEPRECATION")
                am.isSpeakerphoneOn
            }
        } catch (_: Exception) {
            false
        }
    }

    fun setSpeaker(enabled: Boolean): Pair<ExecutionStatus, String> {
        val am = audioManager ?: return ExecutionStatus.FAILED to "Audio manager unavailable."
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (enabled) {
                    val speaker = am.availableCommunicationDevices
                        .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                        ?: return ExecutionStatus.FAILED to "Built-in speaker device is unavailable."
                    val accepted = am.setCommunicationDevice(speaker)
                    val verified = isSpeakerEnabled()
                    if (accepted && verified) {
                        ExecutionStatus.SUCCESS to "Speaker turned ON."
                    } else if (accepted) {
                        ExecutionStatus.PARTIAL_SUCCESS to "Requested speaker ON, awaiting active call audio routing."
                    } else {
                        ExecutionStatus.FAILED to "Android rejected enabling speakerphone (active dialer may hold audio control)."
                    }
                } else {
                    am.clearCommunicationDevice()
                    val verified = !isSpeakerEnabled()
                    if (verified) {
                        ExecutionStatus.SUCCESS to "Speaker turned OFF."
                    } else {
                        ExecutionStatus.FAILED to "Could not verify speakerphone turned OFF."
                    }
                }
            } else {
                @Suppress("DEPRECATION")
                am.isSpeakerphoneOn = enabled
                val verified = isSpeakerEnabled() == enabled
                if (verified) {
                    ExecutionStatus.SUCCESS to "Speaker turned ${if (enabled) "ON" else "OFF"}."
                } else {
                    ExecutionStatus.FAILED to "Android did not change speakerphone state."
                }
            }
        } catch (e: SecurityException) {
            ExecutionStatus.PERMISSION_REQUIRED to "Audio routing permission denied."
        } catch (e: Exception) {
            ExecutionStatus.FAILED to "Speaker control failed: ${e.localizedMessage ?: "unknown error"}"
        }
    }

    fun setMicMute(muted: Boolean): Pair<ExecutionStatus, String> {
        val am = audioManager ?: return ExecutionStatus.FAILED to "Audio manager unavailable."
        return try {
            am.isMicrophoneMute = muted
            val actual = am.isMicrophoneMute
            if (actual == muted) {
                ExecutionStatus.SUCCESS to if (muted) "Call microphone muted." else "Call microphone unmuted."
            } else {
                ExecutionStatus.FAILED to "Android did not apply microphone mute state (active dialer may restrict it)."
            }
        } catch (e: Exception) {
            ExecutionStatus.FAILED to "Mute control failed: ${e.localizedMessage ?: "unknown error"}"
        }
    }

    fun adjustVolume(direction: String, targetCallStream: Boolean = isInActiveCall()): Pair<ExecutionStatus, String> {
        val am = audioManager ?: return ExecutionStatus.FAILED to "Audio manager unavailable."
        val stream = if (targetCallStream) AudioManager.STREAM_VOICE_CALL else AudioManager.STREAM_MUSIC
        val streamLabel = if (targetCallStream) "Call volume" else "Volume"
        val dir = direction.lowercase().trim()

        return try {
            val before = am.getStreamVolume(stream)
            val max = am.getStreamMaxVolume(stream)
            val adjust = when (dir) {
                "up", "increase", "raise", "louder" -> AudioManager.ADJUST_RAISE
                "down", "decrease", "lower", "quieter" -> AudioManager.ADJUST_LOWER
                "max", "full" -> {
                    am.setStreamVolume(stream, max, 0)
                    val afterMax = am.getStreamVolume(stream)
                    return if (afterMax == max || afterMax > before) {
                        ExecutionStatus.SUCCESS to "$streamLabel set to $afterMax/$max."
                    } else {
                        ExecutionStatus.FAILED to "Could not increase $streamLabel."
                    }
                }
                else -> return ExecutionStatus.NEEDS_CLARIFICATION to "Specify whether to increase or decrease volume."
            }

            am.adjustStreamVolume(stream, adjust, 0)
            val after = am.getStreamVolume(stream)
            when {
                after != before -> ExecutionStatus.SUCCESS to "$streamLabel adjusted to $after/$max."
                adjust == AudioManager.ADJUST_RAISE && before == max -> ExecutionStatus.SUCCESS to "$streamLabel is already at maximum ($max/$max)."
                adjust == AudioManager.ADJUST_LOWER && before == 0 -> ExecutionStatus.SUCCESS to "$streamLabel is already at minimum (0/$max)."
                else -> ExecutionStatus.FAILED to "$streamLabel did not change (remained $after/$max)."
            }
        } catch (e: SecurityException) {
            ExecutionStatus.PERMISSION_REQUIRED to "Do Not Disturb or Android policy blocked changing volume."
        } catch (e: Exception) {
            ExecutionStatus.FAILED to "Volume adjustment failed: ${e.localizedMessage ?: "unknown error"}"
        }
    }

    fun unsupportedDialerAction(label: String): Pair<ExecutionStatus, String> {
        return ExecutionStatus.PERMISSION_REQUIRED to
            "$label requires Voice Commander to be the default Phone app (InCallService role) and carrier support. Please use your Phone dialer's in-call controls."
    }
}

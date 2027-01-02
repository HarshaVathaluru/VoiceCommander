package com.voicecommander.android

import android.Manifest
import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.telecom.TelecomManager
import android.telephony.PhoneStateListener
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat

/**
 * Official Android telephony state monitor & call controller.
 * Uses only public Android APIs (TelephonyCallback / PhoneStateListener + TelecomManager).
 * Never uses hidden APIs or bypasses permission requirements.
 */
class CallController(
    private val context: Context,
    private val onCallStateChanged: (stateLabel: String, isRinging: Boolean) -> Unit,
) {
    private val telephonyManager = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
    private val telecomManager = context.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager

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
    fun answerRingingCall(): Pair<Boolean, String> {
        if (!hasAnswerCallPermission()) {
            return false to "Grant Phone Call permission inside Voice Commander to answer calls."
        }
        if (telecomManager == null) {
            return false to "Phone call manager is unavailable on this device."
        }
        return try {
            val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
            @Suppress("DEPRECATION")
            telecomManager.acceptRingingCall()
            val note = if (km?.isKeyguardLocked == true) {
                "Call accepted (unlock phone if your device asks)."
            } else {
                "Call accepted."
            }
            true to note
        } catch (e: SecurityException) {
            false to "Android denied answering the call: grant Phone permission in App Info."
        } catch (e: Exception) {
            false to "Could not answer the call: ${e.localizedMessage ?: "no ringing call"}"
        }
    }

    @SuppressLint("MissingPermission")
    fun rejectRingingCall(): Pair<Boolean, String> {
        if (!hasAnswerCallPermission()) {
            return false to "Grant Phone Call permission inside Voice Commander to decline calls."
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            return false to "Rejecting calls via voice requires Android 9 or newer."
        }
        if (telecomManager == null) {
            return false to "Phone call manager is unavailable on this device."
        }
        return try {
            @Suppress("DEPRECATION")
            val ended = telecomManager.endCall()
            if (ended) {
                true to "Call declined."
            } else {
                false to "No active or ringing call could be declined."
            }
        } catch (_: SecurityException) {
            false to "Android denied declining the call: grant Phone permission in App Info."
        } catch (e: Exception) {
            false to "Could not decline the call: ${e.localizedMessage ?: "unknown error"}"
        }
    }
}

package com.voicecommander.android

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Build

data class AudioEnvironment(
    val isMediaPlaying: Boolean,
    val outputRoute: String,
    val usingHeadsetOrBluetooth: Boolean,
    val aecAvailable: Boolean,
    val noiseSuppressorAvailable: Boolean,
) {
    fun toSummary(): String = buildString {
        append("route=").append(outputRoute)
        append(", media_playing=").append(isMediaPlaying)
        append(", aec=").append(aecAvailable)
        append(", ns=").append(noiseSuppressorAvailable)
    }
}

/**
 * Dynamically inspects Android's live audio output route (speaker, wired headset, Bluetooth, USB),
 * active media playback state, and hardware AcousticEchoCanceler / NoiseSuppressor availability.
 *
 * Platform honesty: Android's SpeechRecognizer runs its own private mic session inside the
 * system speech service, so third-party apps cannot attach AudioEffect directly onto
 * SpeechRecognizer's internal AudioRecord. We use this state to:
 *  - Enable stricter wake-word filtering when media plays over phone speakers (prevents video dialogue false triggers).
 *  - Relax filtering when using wired/Bluetooth headphones (where speaker bleed is minimal).
 *  - Report real hardware AEC/NS capabilities honestly in the UI.
 */
class AudioSignalProcessor(private val context: Context) {

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    fun inspect(): AudioEnvironment {
        val mediaPlaying = try {
            audioManager?.isMusicActive == true
        } catch (_: Exception) {
            false
        }

        val (routeLabel, headset) = detectOutputRoute()
        val aec = try {
            AcousticEchoCanceler.isAvailable()
        } catch (_: Exception) {
            false
        }
        val ns = try {
            NoiseSuppressor.isAvailable()
        } catch (_: Exception) {
            false
        }

        return AudioEnvironment(
            isMediaPlaying = mediaPlaying,
            outputRoute = routeLabel,
            usingHeadsetOrBluetooth = headset,
            aecAvailable = aec,
            noiseSuppressorAvailable = ns,
        )
    }

    private fun detectOutputRoute(): Pair<String, Boolean> {
        val am = audioManager ?: return "unknown" to false
        return try {
            val devices = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            val hasBt = devices.any {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                        it.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
            }
            val hasWired = devices.any {
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                    it.type == AudioDeviceInfo.TYPE_USB_HEADSET
            }
            when {
                hasBt -> "Bluetooth Headset" to true
                hasWired -> "Wired/USB Headset" to true
                else -> "Phone Speaker" to false
            }
        } catch (_: Exception) {
            "Phone Speaker" to false
        }
    }
}

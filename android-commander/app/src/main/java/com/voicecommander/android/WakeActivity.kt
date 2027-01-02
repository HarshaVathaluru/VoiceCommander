package com.voicecommander.android

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.WindowManager

/**
 * Brief transparent activity used to:
 *  1) Turn the screen ON when the user speaks their custom wake name or "wake my phone".
 *  2) Trigger Android's official system lock-screen authentication dialog (`requestDismissKeyguard`)
 *     when `EXTRA_REQUEST_UNLOCK` is true.
 * Never bypasses, stores, or asks for the user's PIN, password, pattern, or biometrics.
 */
class WakeActivity : Activity() {

    companion object {
        const val EXTRA_REQUEST_UNLOCK = "extra_request_unlock"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON,
            )
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val requestUnlock = intent?.getBooleanExtra(EXTRA_REQUEST_UNLOCK, false) == true
        val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager

        if (requestUnlock && km != null && km.isKeyguardLocked) {
            km.requestDismissKeyguard(
                this,
                object : KeyguardManager.KeyguardDismissCallback() {
                    override fun onDismissSucceeded() {
                        finishSafely()
                    }

                    override fun onDismissCancelled() {
                        finishSafely()
                    }

                    override fun onDismissError() {
                        finishSafely()
                    }
                },
            )
            // Safety auto-close if system dialog is dismissed without callback
            Handler(Looper.getMainLooper()).postDelayed({ finishSafely() }, 20_000L)
        } else {
            Handler(Looper.getMainLooper()).postDelayed({ finishSafely() }, 350L)
        }
    }

    private fun finishSafely() {
        if (!isFinishing && !isDestroyed) {
            finish()
        }
    }
}

package com.voicecommander.android

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Environment
import android.os.StatFs
import java.util.Locale

/**
 * Reads genuine real-time device status directly from Android system APIs.
 * Never fabricates or guesses values.
 */
class DeviceStatusProvider(private val context: Context) {

    fun getBatteryInfo(): String {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?: return "Battery: unavailable"
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        if (level < 0 || scale <= 0) return "Battery: unavailable"

        val pct = (level * 100f / scale.toFloat()).toInt()
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
        val stateLabel = when {
            status == BatteryManager.BATTERY_STATUS_FULL -> "full"
            charging -> "charging"
            else -> "discharging"
        }
        return "Battery: $pct% ($stateLabel)"
    }

    fun getMemoryInfo(): String {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            ?: return "RAM: unavailable"
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        val totalGb = bytesToGb(info.totalMem)
        val availGb = bytesToGb(info.availMem)
        val usedGb = bytesToGb((info.totalMem - info.availMem).coerceAtLeast(0L))
        return String.format(
            Locale.ROOT,
            "RAM: %.2f GB used / %.2f GB total (%.2f GB free)",
            usedGb,
            totalGb,
            availGb,
        )
    }

    fun getStorageInfo(): String {
        return try {
            val stat = StatFs(Environment.getDataDirectory().path)
            val freeGb = bytesToGb(stat.availableBytes)
            val totalGb = bytesToGb(stat.totalBytes)
            String.format(
                Locale.ROOT,
                "Storage: %.1f GB free / %.1f GB total",
                freeGb,
                totalGb,
            )
        } catch (_: Exception) {
            "Storage: unavailable"
        }
    }

    fun getSummary(): String = listOf(
        getBatteryInfo(),
        getMemoryInfo(),
        getStorageInfo(),
    ).joinToString(" | ")

    private fun bytesToGb(bytes: Long): Double = bytes.toDouble() / (1024.0 * 1024.0 * 1024.0)
}

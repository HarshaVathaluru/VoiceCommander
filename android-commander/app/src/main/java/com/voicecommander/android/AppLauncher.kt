package com.voicecommander.android

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import java.util.Locale

data class InstalledApp(
    val label: String,
    val packageName: String,
)

data class LaunchResult(
    val success: Boolean,
    val message: String,
    val packageName: String? = null,
)

/**
 * Dynamically discovers every launchable app installed on the device via PackageManager.
 * Zero hardcoded app names or package dictionaries.
 */
class AppLauncher(private val context: Context) {

    @Volatile
    private var cachedApps: List<InstalledApp> = emptyList()

    @Volatile
    private var lastCacheMs: Long = 0L

    fun listInstalledApps(forceRefresh: Boolean = false): List<InstalledApp> {
        val now = System.currentTimeMillis()
        val snapshot = cachedApps
        if (!forceRefresh && snapshot.isNotEmpty() && now - lastCacheMs < 90_000L) {
            return snapshot
        }

        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(intent, 0)
        }

        val selfPkg = context.packageName
        val seen = LinkedHashMap<String, InstalledApp>()
        for (info in resolved) {
            val pkg = info.activityInfo?.packageName ?: continue
            if (pkg == selfPkg) continue
            val label = info.loadLabel(pm)?.toString()?.trim().orEmpty()
            if (label.isEmpty()) continue
            if (!seen.containsKey(pkg)) {
                seen[pkg] = InstalledApp(label = label, packageName = pkg)
            }
        }
        val sorted = seen.values.sortedBy { it.label.lowercase(Locale.ROOT) }
        cachedApps = sorted
        lastCacheMs = now
        return sorted
    }

    fun findBestMatch(query: String): InstalledApp? {
        val clean = normalize(query)
        if (clean.isEmpty()) return null
        val apps = listInstalledApps()

        // 1. Exact package name or exact normalized label
        apps.firstOrNull {
            it.packageName.equals(query.trim(), ignoreCase = true) ||
                normalize(it.label) == clean
        }?.let { return it }

        val queryTokens = tokenize(clean)

        // 2. Scored fuzzy/substring match
        var bestApp: InstalledApp? = null
        var bestScore = 0.0

        for (app in apps) {
            val normLabel = normalize(app.label)
            val labelTokens = tokenize(normLabel)
            var score = 0.0

            if (normLabel.startsWith(clean) || clean.startsWith(normLabel)) {
                val ratio = minOf(normLabel.length, clean.length).toDouble() /
                    maxOf(normLabel.length, clean.length).toDouble()
                score = maxOf(score, 0.72 + ratio * 0.25)
            } else if (normLabel.contains(clean) && clean.length >= 3) {
                val ratio = clean.length.toDouble() / normLabel.length.toDouble()
                score = maxOf(score, 0.60 + ratio * 0.25)
            } else if (clean.contains(normLabel) && normLabel.length >= 3) {
                val ratio = normLabel.length.toDouble() / clean.length.toDouble()
                score = maxOf(score, 0.55 + ratio * 0.25)
            }

            if (queryTokens.isNotEmpty() && labelTokens.isNotEmpty()) {
                val overlap = queryTokens.count { qt ->
                    labelTokens.any { lt -> lt == qt || (qt.length >= 4 && lt.startsWith(qt)) }
                }
                if (overlap > 0) {
                    val coverage = overlap.toDouble() / maxOf(queryTokens.size, labelTokens.size).toDouble()
                    val qCoverage = overlap.toDouble() / queryTokens.size.toDouble()
                    score = maxOf(score, coverage * 0.55 + qCoverage * 0.35)
                }
            }

            if (score > bestScore) {
                bestScore = score
                bestApp = app
            }
        }

        return if (bestScore >= 0.62) bestApp else null
    }

    fun launchApp(query: String): LaunchResult {
        val target = findBestMatch(query)
            ?: return LaunchResult(
                success = false,
                message = "No installed app matched \"$query\".",
            )

        val launchIntent = context.packageManager.getLaunchIntentForPackage(target.packageName)
            ?: return LaunchResult(
                success = false,
                message = "${target.label} (${target.packageName}) cannot be launched directly.",
                packageName = target.packageName,
            )

        return try {
            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            context.startActivity(launchIntent)
            LaunchResult(
                success = true,
                message = "Opened ${target.label}.",
                packageName = target.packageName,
            )
        } catch (e: Exception) {
            LaunchResult(
                success = false,
                message = "Failed to open ${target.label}: ${e.localizedMessage ?: "unknown error"}",
                packageName = target.packageName,
            )
        }
    }

    private fun normalize(value: String): String =
        value.lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

    private fun tokenize(value: String): List<String> =
        value.split(" ")
            .map { it.trim() }
            .filter { it.length >= 2 }
}

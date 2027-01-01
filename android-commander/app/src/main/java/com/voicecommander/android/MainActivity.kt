package com.voicecommander.android

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.TextUtils
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

class MainActivity : AppCompatActivity() {

    companion object {
        const val PREFS_NAME = "vc_prefs"
        const val KEY_GEMINI_API = "gemini_api_key"
    }

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var txtStatus: TextView
    private lateinit var btnAccessibility: Button
    private lateinit var btnOverlay: Button
    private lateinit var btnMic: Button
    private lateinit var editApiKey: EditText
    private lateinit var btnSaveKey: Button
    private lateinit var btnToggleOrb: Button
    private lateinit var editCommand: EditText
    private lateinit var btnRunCommand: Button
    private lateinit var txtLog: TextView

    private lateinit var appLauncher: AppLauncher
    private lateinit var deviceStatus: DeviceStatusProvider
    private lateinit var planner: GeminiPlanner
    private lateinit var executor: ActionExecutor

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        refreshStatus()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        txtStatus = findViewById(R.id.txtStatus)
        btnAccessibility = findViewById(R.id.btnAccessibility)
        btnOverlay = findViewById(R.id.btnOverlay)
        btnMic = findViewById(R.id.btnMic)
        editApiKey = findViewById(R.id.editApiKey)
        btnSaveKey = findViewById(R.id.btnSaveKey)
        btnToggleOrb = findViewById(R.id.btnToggleOrb)
        editCommand = findViewById(R.id.editCommand)
        btnRunCommand = findViewById(R.id.btnRunCommand)
        txtLog = findViewById(R.id.txtLog)

        appLauncher = AppLauncher(this)
        deviceStatus = DeviceStatusProvider(this)
        planner = GeminiPlanner()
        executor = ActionExecutor(this, appLauncher, deviceStatus)

        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        editApiKey.setText(prefs.getString(KEY_GEMINI_API, ""))

        btnAccessibility.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        btnOverlay.setOnClickListener {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName"),
            )
            startActivity(intent)
        }

        btnMic.setOnClickListener {
            val permissions = ArrayList<String>().apply {
                add(Manifest.permission.RECORD_AUDIO)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    add(Manifest.permission.POST_NOTIFICATIONS)
                }
            }
            permissionLauncher.launch(permissions.toTypedArray())
        }

        btnSaveKey.setOnClickListener {
            val key = editApiKey.text.toString().trim()
            prefs.edit().putString(KEY_GEMINI_API, key).apply()
            Toast.makeText(
                this,
                if (key.isNotEmpty()) "Gemini key saved locally on this device." else "Gemini key cleared.",
                Toast.LENGTH_SHORT,
            ).show()
            refreshStatus()
        }

        btnToggleOrb.setOnClickListener {
            if (FloatingOrbService.isRunning) {
                stopService(Intent(this, FloatingOrbService::class.java))
                txtLog.text = "Floating orb stopped."
            } else {
                if (!hasMicPermission()) {
                    Toast.makeText(this, "Grant Microphone permission first.", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                if (!Settings.canDrawOverlays(this)) {
                    Toast.makeText(this, "Enable Floating Orb Overlay permission first.", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val intent = Intent(this, FloatingOrbService::class.java)
                ContextCompat.startForegroundService(this, intent)
                txtLog.text = "Floating orb started. Tap the orb from any app to speak."
            }
            txtStatus.postDelayed({ refreshStatus() }, 250L)
        }

        btnRunCommand.setOnClickListener {
            val cmd = editCommand.text.toString().trim()
            if (cmd.isEmpty()) {
                Toast.makeText(this, "Enter a command first.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            runTestCommand(cmd)
        }

        refreshStatus()
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    override fun onDestroy() {
        uiScope.cancel()
        super.onDestroy()
    }

    private fun runTestCommand(command: String) {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val apiKey = prefs.getString(KEY_GEMINI_API, "").orEmpty().trim()
        if (apiKey.isEmpty()) {
            txtLog.text = "Save your Gemini API key above first."
            return
        }

        btnRunCommand.isEnabled = false
        txtLog.text = "Planning \"$command\"..."

        uiScope.launch {
            try {
                val a11y = CommanderAccessibilityService.instance
                val apps = appLauncher.listInstalledApps()
                val plan = planner.plan(
                    apiKey = apiKey,
                    command = command,
                    installedApps = apps,
                    activePackage = a11y?.getActivePackage().orEmpty(),
                    screenNodes = a11y?.readScreenNodes().orEmpty(),
                    deviceSummary = deviceStatus.getSummary(),
                )

                if (!plan.ok) {
                    txtLog.text = "Failed: ${plan.message}"
                    return@launch
                }

                val result = executor.execute(plan.steps) { _, prompt ->
                    confirmInDialog(prompt)
                }

                val detail = result.logs.joinToString("\n").ifBlank { plan.message }
                txtLog.text = "${if (result.ok) "Done" else "Stopped"}:\n$detail"
            } catch (e: Exception) {
                txtLog.text = "Error: ${e.localizedMessage ?: "unknown"}"
            } finally {
                btnRunCommand.isEnabled = true
            }
        }
    }

    private suspend fun confirmInDialog(prompt: String): Boolean =
        suspendCancellableCoroutine { cont ->
            AlertDialog.Builder(this)
                .setTitle("Confirm Action")
                .setMessage(prompt)
                .setCancelable(false)
                .setPositiveButton("Allow") { _, _ ->
                    if (cont.isActive) cont.resume(true)
                }
                .setNegativeButton("Cancel") { _, _ ->
                    if (cont.isActive) cont.resume(false)
                }
                .show()
        }

    private fun refreshStatus() {
        val a11yOk = isAccessibilityEnabled()
        val overlayOk = Settings.canDrawOverlays(this)
        val micOk = hasMicPermission()
        val keyOk = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_GEMINI_API, "")
            .orEmpty()
            .isNotBlank()
        val appCount = appLauncher.listInstalledApps().size

        txtStatus.text = buildString {
            appendLine("Accessibility Control: ${if (a11yOk) "ON" else "OFF"}")
            appendLine("Floating Orb Overlay: ${if (overlayOk) "ON" else "OFF"}")
            appendLine("Microphone Permission: ${if (micOk) "ON" else "OFF"}")
            appendLine("Gemini API Key: ${if (keyOk) "SAVED LOCALLY" else "NOT SET"}")
            appendLine("Discovered Installed Apps: $appCount")
            append(deviceStatus.getBatteryInfo())
        }

        btnToggleOrb.text = if (FloatingOrbService.isRunning) {
            "Stop Floating Orb"
        } else {
            "Start Floating Orb"
        }
    }

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun isAccessibilityEnabled(): Boolean {
        val expected = ComponentName(this, CommanderAccessibilityService::class.java)
            .flattenToString()
        val enabled = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        ) ?: return false

        val splitter = TextUtils.SimpleStringSplitter(':')
        splitter.setString(enabled)
        while (splitter.hasNext()) {
            val component = splitter.next()
            if (component.equals(expected, ignoreCase = true)) return true
        }
        return false
    }
}

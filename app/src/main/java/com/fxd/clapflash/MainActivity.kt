package com.fxd.clapflash

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.slider.Slider
import kotlin.math.roundToInt
import kotlin.math.sqrt

class MainActivity : AppCompatActivity() {

    private lateinit var prefs: SharedPreferences
    private var torch: TorchController? = null
    private var startAfterPermission = false

    private val micRequest =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted && startAfterPermission) startListening()
            if (!granted) explainIfBlocked(Manifest.permission.RECORD_AUDIO)
            startAfterPermission = false
            refresh()
        }

    private val cameraRequest =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (!granted) explainIfBlocked(Manifest.permission.CAMERA)
            refresh()
        }

    private val notificationRequest =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (!granted && Build.VERSION.SDK_INT >= 33) {
                explainIfBlocked(Manifest.permission.POST_NOTIFICATIONS)
            }
            // Notifications are optional for the service, so a pending start still proceeds.
            if (startAfterPermission) {
                startAfterPermission = false
                startService()
            }
            refresh()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = getSharedPreferences(FlashService.PREFS, Context.MODE_PRIVATE)
        startAfterPermission = savedInstanceState?.getBoolean(KEY_PENDING) ?: false
        torch = TorchController(this)

        // targetSdk 35 draws edge to edge, so pad for the system bars.
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root)) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        findViewById<Chip>(R.id.chipMic).setOnClickListener {
            requestOrInfo(Manifest.permission.RECORD_AUDIO) { micRequest.launch(it) }
        }
        findViewById<Chip>(R.id.chipCamera).setOnClickListener {
            requestOrInfo(Manifest.permission.CAMERA) { cameraRequest.launch(it) }
        }
        findViewById<Chip>(R.id.chipNotifications).setOnClickListener {
            if (Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS)) {
                requestOrInfo(Manifest.permission.POST_NOTIFICATIONS) { notificationRequest.launch(it) }
            } else {
                open(
                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, packageName),
                )
            }
        }

        findViewById<MaterialButton>(R.id.buttonStart).setOnClickListener { startListening() }
        findViewById<MaterialButton>(R.id.buttonStop).setOnClickListener {
            stopService(Intent(this, FlashService::class.java))
        }
        findViewById<MaterialButton>(R.id.buttonTorch).setOnClickListener {
            if (torch?.toggle() != true) toast(R.string.torch_unavailable)
        }
        findViewById<MaterialButton>(R.id.buttonBattery).setOnClickListener { requestBatteryExemption() }
        findViewById<MaterialButton>(R.id.buttonGuide).setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.section_battery)
                .setMessage(R.string.battery_guide)
                .setPositiveButton(R.string.open_app_info) { _, _ -> openAppInfo() }
                .setNegativeButton(R.string.ok, null)
                .show()
        }
        setUpSlider()
    }

    override fun onStart() {
        super.onStart()
        FlashService.Monitor.listener = ::renderService
        refresh()
    }

    override fun onStop() {
        FlashService.Monitor.listener = null
        super.onStop()
    }

    override fun onDestroy() {
        torch?.close()
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(KEY_PENDING, startAfterPermission)
        super.onSaveInstanceState(outState)
    }

    private fun setUpSlider() {
        val labels = listOf(R.string.sensitivity_low, R.string.sensitivity_medium, R.string.sensitivity_high)
        val label = findViewById<TextView>(R.id.textSensitivity)
        val slider = findViewById<Slider>(R.id.sliderSensitivity)
        val saved = prefs.getInt(FlashService.KEY_SENSITIVITY, 1).coerceIn(0, 2)
        slider.value = saved.toFloat()
        label.setText(labels[saved])
        slider.setLabelFormatter { getString(labels[it.roundToInt().coerceIn(0, 2)]) }
        slider.addOnChangeListener { _, value, _ ->
            val index = value.roundToInt().coerceIn(0, 2)
            label.setText(labels[index])
            prefs.edit().putInt(FlashService.KEY_SENSITIVITY, index).apply()
        }
    }

    private fun startListening() {
        if (!granted(Manifest.permission.RECORD_AUDIO)) {
            startAfterPermission = true
            requestOrInfo(Manifest.permission.RECORD_AUDIO) { micRequest.launch(it) }
            return
        }
        // Ask once for notifications; the result handler then starts the service.
        if (Build.VERSION.SDK_INT >= 33 &&
            !granted(Manifest.permission.POST_NOTIFICATIONS) &&
            !wasAsked(Manifest.permission.POST_NOTIFICATIONS)
        ) {
            startAfterPermission = true
            markAsked(Manifest.permission.POST_NOTIFICATIONS)
            notificationRequest.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        startService()
    }

    private fun startService() {
        if (!granted(Manifest.permission.RECORD_AUDIO)) return
        // Plain startService is allowed from a visible activity and carries no
        // "must call startForeground in time" crash deadline.
        runCatching { startService(Intent(this, FlashService::class.java)) }
            .onFailure {
                Log.e(TAG, "Could not start service", it)
                toast(R.string.status_start_failed)
            }
    }

    private fun refresh() {
        setChip(R.id.chipMic, granted(Manifest.permission.RECORD_AUDIO), R.string.chip_mic_ok, R.string.chip_mic_fix)
        setChip(R.id.chipCamera, granted(Manifest.permission.CAMERA), R.string.chip_camera_ok, R.string.chip_camera_fix)
        setChip(
            R.id.chipNotifications,
            NotificationManagerCompat.from(this).areNotificationsEnabled(),
            R.string.chip_notif_ok, R.string.chip_notif_fix,
        )
        findViewById<MaterialButton>(R.id.buttonBattery)
            .setText(if (isBatteryExempt()) R.string.battery_done else R.string.battery_button)
        renderService()
    }

    private fun renderService() {
        val monitor = FlashService.Monitor
        findViewById<TextView>(R.id.textStatus).text =
            getString(R.string.status_format, monitor.status ?: getString(R.string.status_stopped))
        findViewById<MaterialButton>(R.id.buttonStart).isEnabled = !monitor.running
        findViewById<MaterialButton>(R.id.buttonStop).isEnabled = monitor.running

        val meter = findViewById<LinearProgressIndicator>(R.id.meter)
        val text = findViewById<TextView>(R.id.textMeter)
        if (monitor.running) {
            // Square root makes quiet sounds visible on the bar.
            meter.progress = (sqrt(monitor.level) * 100).roundToInt().coerceIn(0, 100)
            text.text = getString(
                R.string.meter_format,
                (monitor.level * 100).roundToInt(), (monitor.noiseFloor * 100).roundToInt(),
                monitor.claps, monitor.doubles,
            )
        } else {
            meter.progress = 0
            text.setText(R.string.meter_idle)
        }
    }

    private fun setChip(id: Int, ok: Boolean, okText: Int, fixText: Int) {
        findViewById<Chip>(id).setText(if (ok) okText else fixText)
    }

    private fun granted(permission: String) =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun wasAsked(permission: String) = prefs.getBoolean("asked_$permission", false)

    private fun markAsked(permission: String) = prefs.edit().putBoolean("asked_$permission", true).apply()

    /** A blocked permission returns "denied" at once, and explainIfBlocked then offers App Info. */
    private fun requestOrInfo(permission: String, launch: (String) -> Unit) {
        if (granted(permission)) {
            openAppInfo()
        } else {
            markAsked(permission)
            launch(permission)
        }
    }

    private fun explainIfBlocked(permission: String) {
        if (shouldShowRequestPermissionRationale(permission)) return
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.permission_blocked_title)
            .setMessage(R.string.permission_blocked_body)
            .setPositiveButton(R.string.open_app_info) { _, _ -> openAppInfo() }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun isBatteryExempt() =
        (getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(packageName)

    @SuppressLint("BatteryLife") // Sideload use. Google Play restricts this request.
    private fun requestBatteryExemption() {
        val list = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        val ask = Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:$packageName"),
        )
        if (isBatteryExempt()) {
            open(list)
        } else if (runCatching { startActivity(ask) }.isFailure) {
            open(list)
        }
    }

    private fun openAppInfo() = open(
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")),
    )

    private fun open(intent: Intent) {
        runCatching { startActivity(intent) }.onFailure {
            Log.w(TAG, "No activity for $intent", it)
            runCatching { startActivity(Intent(Settings.ACTION_SETTINGS)) }
        }
    }

    private fun toast(message: Int) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()

    private companion object {
        const val KEY_PENDING = "pending_start"
        const val TAG = "FxdMain"
    }
}

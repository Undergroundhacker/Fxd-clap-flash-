package com.fxd.clapflash

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

class FlashService : Service() {

    /** In-process state observed by the activity. Touched on the main thread only. */
    object Monitor {
        var running = false
        var status: String? = null
        var level = 0f
        var noiseFloor = 0f
        var claps = 0
        var doubles = 0
        var listener: (() -> Unit)? = null
        fun changed() {
            listener?.invoke()
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private var engine: AudioEngine? = null
    private var torch: TorchController? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var prefs: SharedPreferences? = null
    private var turnedTorchOn = false
    @Volatile private var sensitivity = Sensitivity.MEDIUM
    private var lastMeterMs = 0L // audio thread only

    // A field, because SharedPreferences holds listeners weakly.
    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { p, key ->
        if (key == KEY_SENSITIVITY) sensitivity = Sensitivity.fromIndex(p.getInt(key, 1))
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE -> {
                if (engine == null) stopSelf() else toggleTorch()
                return restartMode()
            }
        }
        if (engine != null) return restartMode()

        createChannel()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            publish(getString(R.string.status_need_mic))
            stopSelf()
            return START_NOT_STICKY
        }

        try {
            val type = if (Build.VERSION.SDK_INT >= 30) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                0
            }
            ServiceCompat.startForeground(
                this, NOTIFICATION_ID, buildNotification(getString(R.string.status_starting)), type,
            )
        } catch (e: Exception) {
            // SecurityException or ForegroundServiceStartNotAllowedException (background restart).
            Log.e(TAG, "startForeground refused", e)
            publish(getString(R.string.status_start_failed))
            notifySafely(RESTART_ID, buildRestartNotification())
            stopSelf()
            return START_NOT_STICKY
        }

        startListening()
        return restartMode()
    }

    // Android 11+ will not give a background-restarted service the microphone.
    private fun restartMode() = if (Build.VERSION.SDK_INT < 30) START_STICKY else START_NOT_STICKY

    private fun startListening() {
        prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE).also {
            sensitivity = Sensitivity.fromIndex(it.getInt(KEY_SENSITIVITY, 1))
            it.registerOnSharedPreferenceChangeListener(prefsListener)
        }
        torch = TorchController(this)
        wakeLock = runCatching {
            (getSystemService(Context.POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "FxdClapFlash:listen")
                .apply {
                    setReferenceCounted(false)
                    acquire()
                }
        }.getOrNull()

        Monitor.running = true
        Monitor.claps = 0
        Monitor.doubles = 0
        publish(getString(R.string.status_starting))

        engine = AudioEngine(
            createDetector = { rate ->
                ClapDetector(
                    sampleRate = rate,
                    sensitivity = { sensitivity },
                    onClap = { main.post { Monitor.claps++; Monitor.changed() } },
                    onLevel = ::publishLevel,
                    onDoubleClap = { main.post { Monitor.doubles++; toggleTorch() } },
                )
            },
            onState = { state -> main.post { onAudioState(state) } },
        ).also { it.start() }
    }

    private fun onAudioState(state: AudioEngine.State) {
        if (engine == null) return // late message after shutdown
        publish(
            when (state) {
                AudioEngine.State.Listening -> getString(
                    if (torch?.hasFlash == true) R.string.status_listening else R.string.status_no_flash,
                )
                AudioEngine.State.Silenced -> getString(R.string.status_silenced)
                AudioEngine.State.NoPermission -> getString(R.string.status_need_mic)
                is AudioEngine.State.Retrying -> getString(R.string.status_mic_retry, state.seconds)
            },
        )
        if (state == AudioEngine.State.NoPermission) stopSelf()
    }

    private fun publishLevel(level: Float, floor: Float) {
        val now = System.currentTimeMillis()
        // About 10 UI updates per second, plus every loud frame.
        if (now - lastMeterMs < 100 && level < 0.1f) return
        lastMeterMs = now
        main.post {
            Monitor.level = level
            Monitor.noiseFloor = floor
            Monitor.changed()
        }
    }

    private fun toggleTorch() {
        val controller = torch ?: return
        if (controller.toggle()) turnedTorchOn = controller.isOn
        Monitor.changed()
    }

    private fun publish(status: String) {
        Monitor.status = status
        Monitor.changed()
        if (Monitor.running) notifySafely(NOTIFICATION_ID, buildNotification(status))
    }

    override fun onDestroy() {
        val wasListening = engine != null
        engine?.stop()
        engine = null
        main.removeCallbacksAndMessages(null)
        prefs?.unregisterOnSharedPreferenceChangeListener(prefsListener)
        if (turnedTorchOn) torch?.setTorch(false)
        torch?.close()
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        Monitor.running = false
        if (wasListening) Monitor.status = null
        Monitor.level = 0f
        Monitor.changed()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    private fun createChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID, getString(R.string.channel_name), NotificationManager.IMPORTANCE_LOW,
        ).apply { description = getString(R.string.channel_description) }
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
    }

    private fun openAppIntent(): PendingIntent = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
    )

    private fun serviceIntent(action: String, code: Int): PendingIntent = PendingIntent.getService(
        this, code, Intent(this, FlashService::class.java).setAction(action),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun baseNotification(text: String) = NotificationCompat.Builder(this, CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_stat_flash)
        .setContentTitle(getString(R.string.app_name))
        .setContentText(text)
        .setContentIntent(openAppIntent())
        .setOnlyAlertOnce(true)

    private fun buildNotification(text: String): Notification = baseNotification(text)
        .setOngoing(true)
        .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        .addAction(0, getString(R.string.notif_toggle), serviceIntent(ACTION_TOGGLE, 1))
        .addAction(0, getString(R.string.notif_stop), serviceIntent(ACTION_STOP, 2))
        .build()

    private fun buildRestartNotification(): Notification =
        baseNotification(getString(R.string.notif_restart)).setAutoCancel(true).build()

    @SuppressLint("MissingPermission") // Denial only hides the notification.
    private fun notifySafely(id: Int, notification: Notification) {
        runCatching {
            getSystemService(NotificationManager::class.java)?.notify(id, notification)
        }
    }

    companion object {
        const val ACTION_STOP = "com.fxd.clapflash.STOP"
        const val ACTION_TOGGLE = "com.fxd.clapflash.TOGGLE"
        const val PREFS = "fxd_prefs"
        const val KEY_SENSITIVITY = "sensitivity"
        private const val CHANNEL_ID = "clap_listening"
        private const val NOTIFICATION_ID = 1
        private const val RESTART_ID = 2
        private const val TAG = "FxdService"
    }
}

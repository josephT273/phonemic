package com.t273.mic.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.PhoneMicApplication
import com.example.R
import com.t273.mic.core.model.ConnectionState
import com.t273.mic.core.model.MicStreamState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

class PhoneMicForegroundService : Service() {

  // Default, not Main: start/stop do blocking native work and onDestroy may wait for them.
  private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
  private var observerJob: Job? = null
  private var wakeLock: PowerManager.WakeLock? = null
  private var wifiLock: WifiManager.WifiLock? = null

  /** True once this service instance accepted a START command. */
  @Volatile private var startRequested = false

  /** True after capture actually left IDLE. Protects against the initial StateFlow value. */
  @Volatile private var observedActiveState = false

  /** True while the service is tearing down; blocks duplicate shutdown work. */
  @Volatile private var shuttingDown = false

  /** Incremented on every accepted START so a late teardown cannot stop a newer start. */
  @Volatile private var serviceGeneration = 0L

  override fun onCreate() {
    super.onCreate()
    createNotificationChannel()
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    val container = (application as PhoneMicApplication).container
    when (intent?.action) {
      ACTION_STOP -> {
        shutdownService(stopCapturedMicrophone = true)
        return START_NOT_STICKY
      }
      ACTION_TOGGLE_MUTE -> {
        serviceScope.launch { container.toggleMuted() }
        return START_STICKY
      }
      ACTION_START, null -> {
        if (startRequested && !shuttingDown) {
          // Repeated START commands must not create duplicated startup work.
          return START_STICKY
        }

        val hasMicPerm =
          ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (!hasMicPerm) {
          container.diagnostics.error(
            "Service",
            "Cannot start microphone foreground service without RECORD_AUDIO permission",
          )
          stopSelf()
          return START_NOT_STICKY
        }

        shuttingDown = false
        serviceGeneration += 1
        startRequested = true
        observedActiveState = false
        acquireStreamingLocks()
        startForegroundWithType()
        observeStateForNotification()
        serviceScope.launch {
          val started = container.startMicrophoneCapture()
          if (!started) {
            shutdownService(stopCapturedMicrophone = false)
          }
        }
        return START_STICKY
      }
    }
    return START_NOT_STICKY
  }

  private fun startForegroundWithType() {
    val notification =
      buildNotification(
        isMuted = false,
        subtitle = "Preparing microphone…",
        title = "Phonemic microphone",
      )
    val fgsType =
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
      } else {
        0
      }
    ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgsType)
  }

  private fun observeStateForNotification() {
    if (observerJob != null) return
    val container = (application as PhoneMicApplication).container
    val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    observerJob =
      serviceScope.launch {
        combine(
            container.micStreamState,
            container.connectionManager.connectionState,
            container.settingsRepository.settings,
          ) { micState, connState, settings ->
            Triple(micState, connState, settings.audioConfig.muted)
          }
          .collect { (micState, connState, muted) ->
            if (micState != MicStreamState.IDLE) {
              observedActiveState = true
            }

            when (micState) {
              MicStreamState.ERROR -> {
                diagnostics(container, "Microphone error state reached")
                shutdownService(stopCapturedMicrophone = true)
                return@collect
              }
              MicStreamState.IDLE -> {
                // Only a transition back to IDLE after real activity ends the service. The
                // initial StateFlow value is ignored so startup is never cancelled.
                if (startRequested && observedActiveState && !shuttingDown) {
                  shutdownService(stopCapturedMicrophone = false)
                }
                return@collect
              }
              else -> Unit
            }

            val subtitle =
              when (connState) {
                is ConnectionState.Connected ->
                  if (muted) {
                    "Muted • Connected to ${connState.receiver.name} (${connState.transport.shortLabel})"
                  } else {
                    "Live • ${connState.receiver.name} (${connState.transport.shortLabel}, ${connState.negotiatedCodec.displayName})"
                  }
                is ConnectionState.Reconnecting ->
                  "Reconnecting to ${connState.receiver.name} (attempt ${connState.attempt})…"
                is ConnectionState.PairingRequired ->
                  "Pairing confirmation needed (${connState.verificationCode})"
                is ConnectionState.Connecting,
                is ConnectionState.Handshaking ->
                  "Connecting to receiver…"
                else ->
                  if (muted) "Mic active (muted) • Waiting for receiver"
                  else "Mic live • Waiting for receiver"
              }
            val title =
              when (micState) {
                MicStreamState.STARTING -> "Phonemic microphone — Starting"
                MicStreamState.STOPPING -> "Phonemic microphone — Stopping"
                MicStreamState.PAUSED_AUDIO_FOCUS -> "Phonemic microphone — Paused"
                else -> if (muted) "Phonemic microphone — Muted" else "Phonemic microphone — Live"
              }
            runCatching { nm.notify(NOTIFICATION_ID, buildNotification(muted, subtitle, title)) }
          }
      }
  }

  private fun diagnostics(container: com.t273.mic.di.PhoneMicContainer, message: String) {
    container.diagnostics.error("Service", message)
  }

  private fun buildNotification(
    isMuted: Boolean,
    subtitle: String,
    title: String,
  ): Notification {
    val openAppIntent =
      PendingIntent.getActivity(
        this,
        10,
        Intent(this, MainActivity::class.java),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
      )

    val muteIntent =
      PendingIntent.getService(
        this,
        11,
        Intent(this, PhoneMicForegroundService::class.java).setAction(ACTION_TOGGLE_MUTE),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
      )

    val stopIntent =
      PendingIntent.getService(
        this,
        12,
        Intent(this, PhoneMicForegroundService::class.java).setAction(ACTION_STOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
      )

    val muteLabel =
      if (isMuted) getString(R.string.action_unmute) else getString(R.string.action_mute)

    return NotificationCompat.Builder(this, CHANNEL_ID)
      .setSmallIcon(R.mipmap.ic_launcher)
      .setContentTitle(title)
      .setContentText(subtitle)
      .setOngoing(true)
      .setOnlyAlertOnce(true)
      .setCategory(NotificationCompat.CATEGORY_SERVICE)
      .setPriority(NotificationCompat.PRIORITY_LOW)
      .setContentIntent(openAppIntent)
      .addAction(0, muteLabel, muteIntent)
      .addAction(0, getString(R.string.action_stop), stopIntent)
      .build()
  }

  private fun createNotificationChannel() {
    val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    val channel =
      NotificationChannel(
          CHANNEL_ID,
          getString(R.string.notification_channel_name),
          NotificationManager.IMPORTANCE_LOW,
        )
        .apply {
          description = getString(R.string.notification_channel_description)
          setShowBadge(false)
        }
    manager.createNotificationChannel(channel)
  }

  private fun acquireStreamingLocks() {
    runCatching {
      val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
      if (wakeLock == null) {
        wakeLock =
          pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PhoneMic::AudioStreamWakeLock")?.apply {
            setReferenceCounted(false)
          }
      }
      if (wakeLock?.isHeld == false) {
        wakeLock?.acquire(60 * 60 * 1000L)
      }
    }
    runCatching {
      val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
      if (wifiLock == null) {
        @Suppress("DEPRECATION")
        val mode =
          if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
          } else {
            WifiManager.WIFI_MODE_FULL_HIGH_PERF
          }
        wifiLock =
          wm?.createWifiLock(mode, "PhoneMic::AudioStreamWifiLock")?.apply {
            setReferenceCounted(false)
          }
      }
      if (wifiLock?.isHeld == false) {
        wifiLock?.acquire()
      }
    }
  }

  private fun releaseStreamingLocks() {
    runCatching {
      if (wakeLock?.isHeld == true) wakeLock?.release()
    }
    runCatching {
      if (wifiLock?.isHeld == true) wifiLock?.release()
    }
  }

  /**
   * Central teardown. Runs at most once per service lifetime.
   *
   * @param stopCapturedMicrophone true for explicit stop/error paths; false when capture already
   * reported IDLE itself.
   */
  private fun shutdownService(stopCapturedMicrophone: Boolean) {
    if (shuttingDown) return
    shuttingDown = true
    startRequested = false
    val teardownGeneration = serviceGeneration
    observerJob?.cancel()
    observerJob = null

    val container = (application as PhoneMicApplication).container
    serviceScope.launch {
      if (stopCapturedMicrophone) {
        container.stopMicrophoneCapture()
      }
      if (teardownGeneration != serviceGeneration) {
        // A newer START arrived while teardown was running; keep the service alive.
        return@launch
      }
      releaseStreamingLocks()
      ServiceCompat.stopForeground(this@PhoneMicForegroundService, ServiceCompat.STOP_FOREGROUND_REMOVE)
      stopSelf()
    }
  }

  override fun onTaskRemoved(rootIntent: Intent?) {
    val container = (application as PhoneMicApplication).container
    if (container.micStreamState.value == MicStreamState.IDLE) {
      stopSelf()
    }
    super.onTaskRemoved(rootIntent)
  }

  override fun onDestroy() {
    val container = (application as PhoneMicApplication).container
    if (container.micStreamState.value != MicStreamState.IDLE) {
      // The service is genuinely terminating, so capture must not outlive it. A stop that was
      // already in flight may have been cancelled with serviceScope, so block until it finishes.
      container.stopMicrophoneCaptureBlocking()
    }
    releaseStreamingLocks()
    observerJob?.cancel()
    observerJob = null
    serviceScope.cancel()
    super.onDestroy()
  }

  override fun onBind(intent: Intent?): IBinder? = null

  companion object {
    const val CHANNEL_ID = "phonemic_live_mic"
    const val NOTIFICATION_ID = 27301
    const val ACTION_START = "com.t273.mic.action.START_STREAMING"
    const val ACTION_STOP = "com.t273.mic.action.STOP_STREAMING"
    const val ACTION_TOGGLE_MUTE = "com.t273.mic.action.TOGGLE_MUTE"

    fun start(context: Context) {
      val intent = Intent(context, PhoneMicForegroundService::class.java).setAction(ACTION_START)
      context.startForegroundService(intent)
    }

    fun stop(context: Context) {
      val intent = Intent(context, PhoneMicForegroundService::class.java).setAction(ACTION_STOP)
      context.startService(intent)
    }
  }
}

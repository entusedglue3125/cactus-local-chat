package com.cactus.localchat.service

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.cactus.localchat.CactusApplication
import com.cactus.localchat.MainActivity
import com.cactus.localchat.model.AppUpdateState
import com.cactus.localchat.model.AppUpdateStatus
import com.cactus.localchat.model.ModelDownloadProgress
import com.cactus.localchat.model.ModelDownloadStatus
import com.cactus.localchat.model.ModelVariant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Foreground Service (`dataSync`) that keeps large model weight downloads and in-app APK updates
 * running reliably in the background with screen off or while switching apps.
 *
 * Holds a temporary [PowerManager.PARTIAL_WAKE_LOCK] and low-latency [WifiManager.WifiLock]
 * only while downloads are active, exposes Pause/Cancel notification actions, and stops itself
 * as soon as all active transfers finish, pause, or cancel.
 */
class ModelDownloadService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var observerJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var lastNotificationUpdateMs: Long = 0L
    private var sawCompletedThisSession: Boolean = false
    private var lastCompletedLabel: String? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = application as? CactusApplication
        if (app == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        val container = app.container

        when (intent?.action) {
            ACTION_PAUSE_ALL -> {
                container.modelDownloader.pauseAllDownloads()
                stopForegroundAndLocks()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_CANCEL_ALL -> {
                container.modelDownloader.cancelAllDownloads()
                container.appSelfUpdater.cancelDownload()
                stopForegroundAndLocks()
                stopSelf()
                return START_NOT_STICKY
            }
        }

        val modelMap = container.modelDownloader.progress.value
        val appUpdate = container.appSelfUpdater.state.value
        val activeModels = modelMap.values.filter { it.status == ModelDownloadStatus.DOWNLOADING }
        val appDownloading = appUpdate.status == AppUpdateStatus.DOWNLOADING

        if (activeModels.isEmpty() && !appDownloading) {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                buildProgressNotification(emptyList(), appUpdate),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
            stopForegroundAndLocks()
            stopSelf()
            return START_NOT_STICKY
        }

        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildProgressNotification(activeModels, appUpdate),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        )
        acquireLocksIfNeeded()
        startObserving(app)
        return START_REDELIVER_INTENT
    }

    override fun onDestroy() {
        observerJob?.cancel()
        observerJob = null
        releaseLocks()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun startObserving(app: CactusApplication) {
        if (observerJob?.isActive == true) return
        val container = app.container
        observerJob = serviceScope.launch {
            combine(
                container.modelDownloader.progress,
                container.appSelfUpdater.state
            ) { modelMap, appUpdate ->
                modelMap to appUpdate
            }.collect { (modelMap, appUpdate) ->
                val activeModels = modelMap.values.filter { it.status == ModelDownloadStatus.DOWNLOADING }
                val completedModel = modelMap.values.firstOrNull { it.status == ModelDownloadStatus.COMPLETED }
                if (completedModel != null) {
                    sawCompletedThisSession = true
                    lastCompletedLabel = completedModel.fileName ?: completedModel.variant.displayName
                }
                if (appUpdate.status == AppUpdateStatus.READY_TO_INSTALL ||
                    appUpdate.status == AppUpdateStatus.PERMISSION_REQUIRED
                ) {
                    sawCompletedThisSession = true
                    lastCompletedLabel = appUpdate.latestVersion?.let { "App update v$it" } ?: "App update"
                }

                val appDownloading = appUpdate.status == AppUpdateStatus.DOWNLOADING
                if (activeModels.isEmpty() && !appDownloading) {
                    val pausedModels = modelMap.values.filter { it.status == ModelDownloadStatus.PAUSED }
                    if (pausedModels.isNotEmpty()) {
                        postCompletionNotification(
                            title = "Model Download Paused",
                            text = "${pausedModels.first().variant.displayName} paused. Open Cactus Local Chat to resume."
                        )
                    } else if (sawCompletedThisSession && lastCompletedLabel != null) {
                        postCompletionNotification(
                            title = "Download Complete",
                            text = "$lastCompletedLabel is ready on-device."
                        )
                    }
                    stopForegroundAndLocks()
                    stopSelf()
                    return@collect
                }

                val now = System.currentTimeMillis()
                if ((now - lastNotificationUpdateMs) >= NOTIFICATION_THROTTLE_MS) {
                    lastNotificationUpdateMs = now
                    val manager = getSystemService(NotificationManager::class.java)
                    manager?.notify(NOTIFICATION_ID, buildProgressNotification(activeModels, appUpdate))
                }
            }
        }
    }

    private fun buildProgressNotification(
        activeModels: List<ModelDownloadProgress>,
        appUpdate: AppUpdateState
    ): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val cancelIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, ModelDownloadService::class.java).setAction(ACTION_CANCEL_ALL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title: String
        val contentText: String
        val max: Int
        val progress: Int
        val indeterminate: Boolean

        if (activeModels.isNotEmpty()) {
            val primary = activeModels.first()
            title = if (activeModels.size == 1) {
                "Downloading ${primary.variant.displayName}"
            } else {
                "Downloading ${activeModels.size} local models"
            }
            val total = primary.totalBytes
            val downloaded = primary.bytesDownloaded
            contentText = if (total > 0L) {
                val pct = ((downloaded * 100L) / total).coerceIn(0L, 100L)
                "${formatBytesCompact(downloaded)} / ${formatBytesCompact(total)} ($pct%)"
            } else {
                "${formatBytesCompact(downloaded)} downloaded"
            }
            if (total > 0L) {
                max = 1000
                progress = ((downloaded * 1000L) / total).toInt().coerceIn(0, 1000)
                indeterminate = false
            } else {
                max = 0
                progress = 0
                indeterminate = true
            }
        } else if (appUpdate.status == AppUpdateStatus.DOWNLOADING) {
            val version = appUpdate.latestVersion?.let { "v$it" } ?: "update"
            title = "Downloading App Update ($version)"
            val total = appUpdate.apkSizeBytes
            val downloaded = appUpdate.bytesDownloaded
            contentText = if (total > 0L) {
                val pct = ((downloaded * 100L) / total).coerceIn(0L, 100L)
                "${formatBytesCompact(downloaded)} / ${formatBytesCompact(total)} ($pct%)"
            } else {
                "${formatBytesCompact(downloaded)} downloaded"
            }
            if (total > 0L) {
                max = 1000
                progress = ((downloaded * 1000L) / total).toInt().coerceIn(0, 1000)
                indeterminate = false
            } else {
                max = 0
                progress = 0
                indeterminate = true
            }
        } else {
            title = "Preparing background download"
            contentText = "Initializing secure transfer..."
            max = 0
            progress = 0
            indeterminate = true
        }

        val builder = NotificationCompat.Builder(this, CHANNEL_PROGRESS_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setContentIntent(openAppIntent)
            .setProgress(max, progress, indeterminate)

        if (activeModels.isNotEmpty()) {
            val pauseIntent = PendingIntent.getService(
                this,
                2,
                Intent(this, ModelDownloadService::class.java).setAction(ACTION_PAUSE_ALL),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(android.R.drawable.ic_media_pause, "Pause", pauseIntent)
        }
        builder.addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cancel", cancelIntent)
        return builder.build()
    }

    private fun postCompletionNotification(title: String, text: String) {
        val openAppIntent = PendingIntent.getActivity(
            this,
            3,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ALERTS_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(title)
            .setContentText(text)
            .setAutoCancel(true)
            .setContentIntent(openAppIntent)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
        getSystemService(NotificationManager::class.java)?.notify(COMPLETION_NOTIFICATION_ID, notification)
    }

    private fun ensureNotificationChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val progressChannel = NotificationChannel(
            CHANNEL_PROGRESS_ID,
            "Background Model Downloads",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Shows progress for local GGUF / Mirage weight downloads and app updates."
            setShowBadge(false)
        }
        val alertChannel = NotificationChannel(
            CHANNEL_ALERTS_ID,
            "Download Alerts",
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = "Notifies when background downloads finish or pause."
        }
        manager.createNotificationChannel(progressChannel)
        manager.createNotificationChannel(alertChannel)
    }

    @SuppressLint("WakelockTimeout")
    private fun acquireLocksIfNeeded() {
        runCatching {
            if (wakeLock == null) {
                val powerManager = getSystemService(PowerManager::class.java)
                wakeLock = powerManager?.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "CactusLocalChat:BackgroundDownload"
                )?.apply {
                    setReferenceCounted(false)
                    acquire(MAX_WAKELOCK_MS)
                }
            }
            if (wifiLock == null) {
                val wifiManager = applicationContext.getSystemService(WifiManager::class.java)
                wifiLock = wifiManager?.createWifiLock(
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY,
                    "CactusLocalChat:BackgroundDownloadWifi"
                )?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        }
    }

    private fun releaseLocks() {
        runCatching {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
            wakeLock = null
        }
        runCatching {
            if (wifiLock?.isHeld == true) {
                wifiLock?.release()
            }
            wifiLock = null
        }
    }

    private fun stopForegroundAndLocks() {
        releaseLocks()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
    }

    companion object {
        private const val CHANNEL_PROGRESS_ID = "cactus_bg_downloads_progress"
        private const val CHANNEL_ALERTS_ID = "cactus_bg_downloads_alerts"
        private const val NOTIFICATION_ID = 4101
        private const val COMPLETION_NOTIFICATION_ID = 4102
        private const val NOTIFICATION_THROTTLE_MS = 350L
        private const val MAX_WAKELOCK_MS = 6L * 60L * 60L * 1000L

        const val ACTION_SYNC_DOWNLOADS = "com.cactus.localchat.action.SYNC_DOWNLOADS"
        const val ACTION_PAUSE_ALL = "com.cactus.localchat.action.PAUSE_ALL_DOWNLOADS"
        const val ACTION_CANCEL_ALL = "com.cactus.localchat.action.CANCEL_ALL_DOWNLOADS"

        fun start(context: Context) {
            runCatching {
                val intent = Intent(context.applicationContext, ModelDownloadService::class.java).apply {
                    action = ACTION_SYNC_DOWNLOADS
                }
                ContextCompat.startForegroundService(context.applicationContext, intent)
            }
        }

        private fun formatBytesCompact(bytes: Long): String {
            if (bytes <= 0L) return "0 MB"
            val gb = bytes / (1024.0 * 1024.0 * 1024.0)
            if (gb >= 1.0) {
                return String.format(Locale.US, "%.2f GB", gb)
            }
            val mb = bytes / (1024.0 * 1024.0)
            if (mb >= 1.0) {
                return String.format(Locale.US, "%.1f MB", mb)
            }
            val kb = bytes / 1024.0
            return String.format(Locale.US, "%.0f KB", kb)
        }
    }
}

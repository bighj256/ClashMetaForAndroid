package com.github.kr328.clash

import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.widget.Toast
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import com.github.kr328.clash.common.compat.getColorCompat
import com.github.kr328.clash.common.compat.pendingIntentFlags
import com.github.kr328.clash.common.compat.startForegroundCompat
import com.github.kr328.clash.common.util.intent
import com.github.kr328.clash.core.util.formatTrafficBytes
import com.github.kr328.clash.design.model.AppUpdateInfo
import com.github.kr328.clash.util.AppUpdater
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import com.github.kr328.clash.design.R as DesignR
import com.github.kr328.clash.service.R as ServiceR

class UpdateDownloadService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var downloadJob: Job? = null
    private var cancelledByUser = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                cancelledByUser = true
                downloadJob?.cancel()
                running = false
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                runCatching { NotificationManagerCompat.from(this).cancel(NOTIF_ID_PROGRESS) }
                Toast.makeText(this, DesignR.string.update_download_cancelled, Toast.LENGTH_SHORT).show()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val version = intent.getStringExtra(EXTRA_VERSION).orEmpty()
                val downloadUrl = intent.getStringExtra(EXTRA_DOWNLOAD_URL).orEmpty()
                val assetName = intent.getStringExtra(EXTRA_ASSET_NAME).orEmpty()
                val sizeBytes = intent.getLongExtra(EXTRA_SIZE_BYTES, 0L)
                val releasePageUrl = intent.getStringExtra(EXTRA_RELEASE_URL).orEmpty()

                if (downloadUrl.isBlank()) {
                    stopSelf()
                    return START_NOT_STICKY
                }

                if (running && downloadJob?.isActive == true) {
                    Toast.makeText(this, DesignR.string.update_already_downloading, Toast.LENGTH_SHORT).show()
                    return START_NOT_STICKY
                }

                running = true
                cancelledByUser = false
                val info = AppUpdateInfo(
                    currentVersion = "",
                    latestVersion = version,
                    title = version,
                    releaseNotes = "",
                    releasePageUrl = releasePageUrl,
                    assetName = assetName,
                    downloadUrl = downloadUrl,
                    sizeBytes = sizeBytes,
                    matchedAbi = "",
                    publishedAt = "",
                )

                val initialNotif = buildProgressNotification(
                    version = version,
                    percent = -1,
                    contentText = getString(DesignR.string.update_downloading_connecting),
                )
                startForegroundCompat(NOTIF_ID_PROGRESS, initialNotif)

                startDownload(info)
                return START_NOT_STICKY
            }
            else -> {
                stopSelf()
                return START_NOT_STICKY
            }
        }
    }

    private fun startDownload(info: AppUpdateInfo) {
        downloadJob?.cancel()
        downloadJob = serviceScope.launch {
            val nm = NotificationManagerCompat.from(this@UpdateDownloadService)
            val startElapsed = SystemClock.elapsedRealtime()
            var lastNotifMs = 0L
            var lastSampleMs = startElapsed
            var lastSampleBytes = 0L
            var emaSpeed = 0.0

            try {
                val apkFile = AppUpdater.downloadApk(this@UpdateDownloadService, info) { downloaded, total ->
                    val now = SystemClock.elapsedRealtime()
                    val dtNotif = now - lastNotifMs
                    if (lastNotifMs != 0L && dtNotif < 550L && (total <= 0L || downloaded < total)) {
                        return@downloadApk
                    }
                    lastNotifMs = now

                    val dtSampleSec = (now - lastSampleMs) / 1000.0
                    if (dtSampleSec >= 0.4 && downloaded > lastSampleBytes) {
                        val instantSpeed = (downloaded - lastSampleBytes) / dtSampleSec
                        emaSpeed = if (emaSpeed <= 0.0) instantSpeed else (emaSpeed * 0.65 + instantSpeed * 0.35)
                        lastSampleMs = now
                        lastSampleBytes = downloaded
                    } else if (emaSpeed <= 0.0 && downloaded > 0L) {
                        val totalSec = ((now - startElapsed) / 1000.0).coerceAtLeast(0.5)
                        emaSpeed = downloaded / totalSec
                    }

                    val percent = if (total > 0L) {
                        ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                    } else {
                        -1
                    }

                    val text = when {
                        total > 0L && emaSpeed >= 1024.0 -> {
                            val remainingBytes = (total - downloaded).coerceAtLeast(0L)
                            val etaSec = (remainingBytes / emaSpeed).toLong().coerceAtLeast(1L)
                            getString(
                                DesignR.string.update_notif_progress_eta,
                                downloaded.formatTrafficBytes(),
                                total.formatTrafficBytes(),
                                percent,
                                emaSpeed.toLong().formatTrafficBytes(),
                                formatEta(etaSec),
                            )
                        }
                        total > 0L -> {
                            getString(
                                DesignR.string.update_notif_progress_no_eta,
                                downloaded.formatTrafficBytes(),
                                total.formatTrafficBytes(),
                                percent,
                            )
                        }
                        else -> {
                            getString(
                                DesignR.string.update_downloading_unknown_total,
                                downloaded.formatTrafficBytes(),
                            )
                        }
                    }

                    val notif = buildProgressNotification(info.latestVersion, percent, text)
                    runCatching { nm.notify(NOTIF_ID_PROGRESS, notif) }
                }

                running = false
                withContext(Dispatchers.Main) {
                    ServiceCompat.stopForeground(
                        this@UpdateDownloadService,
                        ServiceCompat.STOP_FOREGROUND_REMOVE
                    )
                    showCompletedNotification(info.latestVersion, apkFile)
                    onDownloadReadyListener?.invoke(apkFile)
                    stopSelf()
                }
            } catch (e: CancellationException) {
                running = false
                withContext(Dispatchers.Main) {
                    ServiceCompat.stopForeground(
                        this@UpdateDownloadService,
                        ServiceCompat.STOP_FOREGROUND_REMOVE
                    )
                    if (!cancelledByUser) {
                        runCatching { nm.cancel(NOTIF_ID_PROGRESS) }
                    }
                    stopSelf()
                }
            } catch (e: Exception) {
                running = false
                val errMsg = e.localizedMessage ?: e.javaClass.simpleName
                withContext(Dispatchers.Main) {
                    ServiceCompat.stopForeground(
                        this@UpdateDownloadService,
                        ServiceCompat.STOP_FOREGROUND_REMOVE
                    )
                    showFailedNotification(errMsg)
                    stopSelf()
                }
            }
        }
    }

    private fun formatEta(seconds: Long): String {
        return if (seconds < 60L) {
            getString(DesignR.string.update_notif_eta_sec, seconds)
        } else {
            val mins = seconds / 60L
            val secs = seconds % 60L
            getString(DesignR.string.update_notif_eta_min_sec, mins, secs)
        }
    }

    private fun ensureNotificationChannels() {
        val nm = NotificationManagerCompat.from(this)
        nm.createNotificationChannel(
            NotificationChannelCompat.Builder(
                CHANNEL_PROGRESS,
                NotificationManagerCompat.IMPORTANCE_LOW
            )
                .setName(getString(DesignR.string.update_notif_channel_progress))
                .setVibrationEnabled(false)
                .setLightsEnabled(false)
                .build()
        )
        nm.createNotificationChannel(
            NotificationChannelCompat.Builder(
                CHANNEL_READY,
                NotificationManagerCompat.IMPORTANCE_DEFAULT
            )
                .setName(getString(DesignR.string.update_notif_channel_ready))
                .build()
        )
    }

    private fun buildProgressNotification(
        version: String,
        percent: Int,
        contentText: String,
    ) = NotificationCompat.Builder(this, CHANNEL_PROGRESS)
        .setSmallIcon(ServiceR.drawable.ic_logo_service)
        .setColor(getColorCompat(DesignR.color.color_clash_light))
        .setContentTitle(getString(DesignR.string.update_notif_downloading_title, version))
        .setContentText(contentText)
        .setStyle(NotificationCompat.BigTextStyle().bigText(contentText))
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .setSilent(true)
        .setProgress(100, percent.coerceIn(0, 100), percent < 0)
        .addAction(
            0,
            getString(DesignR.string.update_notif_cancel),
            PendingIntent.getService(
                this,
                NOTIF_ID_PROGRESS + 1,
                Intent(this, UpdateDownloadService::class.java).setAction(ACTION_CANCEL),
                pendingIntentFlags(PendingIntent.FLAG_UPDATE_CURRENT)
            )
        )
        .build()

    private fun showCompletedNotification(version: String, apkFile: File) {
        val installIntent = MainActivity::class.intent.apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_INSTALL_APK_PATH, apkFile.absolutePath)
        }
        val contentIntent = PendingIntent.getActivity(
            this,
            NOTIF_ID_READY,
            installIntent,
            pendingIntentFlags(PendingIntent.FLAG_UPDATE_CURRENT)
        )
        val readyText = getString(DesignR.string.update_notif_ready_text)
        val notif = NotificationCompat.Builder(this, CHANNEL_READY)
            .setSmallIcon(ServiceR.drawable.ic_logo_service)
            .setColor(getColorCompat(DesignR.color.color_clash_light))
            .setContentTitle(getString(DesignR.string.update_notif_ready_title, version))
            .setContentText(readyText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(readyText))
            .setAutoCancel(true)
            .setContentIntent(contentIntent)
            .build()
        runCatching { NotificationManagerCompat.from(this).notify(NOTIF_ID_READY, notif) }
    }

    private fun showFailedNotification(errorMessage: String) {
        val text = getString(DesignR.string.update_download_failed, errorMessage)
        val notif = NotificationCompat.Builder(this, CHANNEL_READY)
            .setSmallIcon(ServiceR.drawable.ic_logo_service)
            .setColor(getColorCompat(DesignR.color.color_clash_light))
            .setContentTitle(getString(DesignR.string.update_notif_failed_title))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .build()
        runCatching { NotificationManagerCompat.from(this).notify(NOTIF_ID_READY, notif) }
    }

    override fun onDestroy() {
        downloadJob?.cancel()
        serviceScope.cancel()
        running = false
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_PROGRESS = "update_download_progress"
        private const val CHANNEL_READY = "update_download_ready"
        private const val NOTIF_ID_PROGRESS = 21139
        private const val NOTIF_ID_READY = 21140

        private const val ACTION_START = "com.mymetaclash.action.START_UPDATE_DOWNLOAD"
        private const val ACTION_CANCEL = "com.mymetaclash.action.CANCEL_UPDATE_DOWNLOAD"

        private const val EXTRA_VERSION = "extra_version"
        private const val EXTRA_DOWNLOAD_URL = "extra_download_url"
        private const val EXTRA_ASSET_NAME = "extra_asset_name"
        private const val EXTRA_SIZE_BYTES = "extra_size_bytes"
        private const val EXTRA_RELEASE_URL = "extra_release_url"

        const val EXTRA_INSTALL_APK_PATH = "extra_install_apk_path"

        @Volatile
        var running: Boolean = false

        @Volatile
        var onDownloadReadyListener: ((File) -> Unit)? = null

        fun start(context: Context, info: AppUpdateInfo): Boolean {
            if (running) return false
            val intent = Intent(context, UpdateDownloadService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_VERSION, info.latestVersion)
                putExtra(EXTRA_DOWNLOAD_URL, info.downloadUrl)
                putExtra(EXTRA_ASSET_NAME, info.assetName)
                putExtra(EXTRA_SIZE_BYTES, info.sizeBytes)
                putExtra(EXTRA_RELEASE_URL, info.releasePageUrl)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
            return true
        }
    }
}

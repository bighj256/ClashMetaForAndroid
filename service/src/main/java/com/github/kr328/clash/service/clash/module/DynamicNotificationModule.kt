package com.github.kr328.clash.service.clash.module

import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.getSystemService
import com.github.kr328.clash.common.compat.getColorCompat
import com.github.kr328.clash.common.compat.pendingIntentFlags
import com.github.kr328.clash.common.constants.Components
import com.github.kr328.clash.common.constants.Intents
import com.github.kr328.clash.common.log.Log
import com.github.kr328.clash.core.Clash
import com.github.kr328.clash.core.util.trafficDownload
import com.github.kr328.clash.core.util.trafficUpload
import com.github.kr328.clash.service.R
import com.github.kr328.clash.service.StatusProvider
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

class DynamicNotificationModule(service: Service) : Module<Unit>(service) {
    private val builder = NotificationCompat.Builder(service, StaticNotificationModule.CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_logo_service)
        .setOngoing(true)
        .setColor(service.getColorCompat(R.color.color_clash))
        .setOnlyAlertOnce(true)
        .setSilent(true)
        .setShowWhen(false)
        .setContentTitle(StatusProvider.currentProfile ?: "Not Selected")
        .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        .setContentIntent(
            PendingIntent.getActivity(
                service,
                R.id.nf_clash_status,
                Intent().setComponent(Components.MAIN_ACTIVITY)
                    .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                pendingIntentFlags(PendingIntent.FLAG_UPDATE_CURRENT)
            )
        )

    private val notificationManager = NotificationManagerCompat.from(service)
    private val powerManager = service.getSystemService<PowerManager>()

    private var lastTitle: String? = null
    private var lastContentText: String? = null
    private var lastSubText: String? = null
    private var lastNotifyElapsedMs: Long = 0L
    private var cachedNodeTitle: String? = null
    private var lastNodeResolveElapsedMs: Long = 0L

    private fun resolveTitle(forceResolveNode: Boolean): String {
        val nowElapsed = SystemClock.elapsedRealtime()
        if (forceResolveNode || cachedNodeTitle.isNullOrBlank() || nowElapsed - lastNodeResolveElapsedMs >= NODE_RESOLVE_INTERVAL_MS) {
            cachedNodeTitle = ActiveNodeResolver.resolveCurrentNodeTitle()
            lastNodeResolveElapsedMs = nowElapsed
        }
        return cachedNodeTitle ?: StatusProvider.currentProfile ?: "MyMetaClash"
    }

    private fun update(force: Boolean = false) {
        runCatching {
            val title = resolveTitle(forceResolveNode = force)
            val now = Clash.queryTrafficNow()
            val total = Clash.queryTrafficTotal()

            val uploading = now.trafficUpload()
            val downloading = now.trafficDownload()
            val uploaded = total.trafficUpload()
            val downloaded = total.trafficDownload()

            val contentText = service.getString(
                R.string.clash_notification_content,
                "$uploading/s", "$downloading/s"
            )
            val subText = service.getString(
                R.string.clash_notification_content,
                uploaded, downloaded
            )

            val changed = title != lastTitle || contentText != lastContentText || subText != lastSubText
            val nowElapsed = SystemClock.elapsedRealtime()

            // Avoid spamming NotificationManagerService when idle (prevents Android/ColorOS rate-limiting)
            if (!force && !changed) {
                return
            }
            if (!force && nowElapsed - lastNotifyElapsedMs < MIN_UPDATE_INTERVAL_MS) {
                return
            }

            val notification = builder
                .setContentTitle(title)
                .setContentText(contentText)
                .setSubText(subText)
                .build()

            notificationManager.notify(R.id.nf_clash_status, notification)

            lastTitle = title
            lastContentText = contentText
            lastSubText = subText
            lastNotifyElapsedMs = nowElapsed
        }.onFailure { e ->
            Log.w("Update traffic notification failed: ${e.message}")
        }
    }

    override suspend fun run() = coroutineScope {
        val wakeSignal = Channel<Boolean>(Channel.CONFLATED)

        val screenToggle = receiveBroadcast(false, Channel.CONFLATED) {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }

        val profileLoaded = receiveBroadcast(capacity = Channel.CONFLATED) {
            addAction(Intents.ACTION_PROFILE_LOADED)
            addAction(Intents.ACTION_OVERRIDE_CHANGED)
        }

        ActiveNodeResolver.onSelectionChanged = {
            wakeSignal.trySend(true)
        }

        launch {
            for (intent in screenToggle) {
                if (intent.action == Intent.ACTION_SCREEN_ON || intent.action == Intent.ACTION_USER_PRESENT) {
                    wakeSignal.trySend(true)
                }
            }
        }

        launch {
            for (ignored in profileLoaded) {
                wakeSignal.trySend(true)
            }
        }

        try {
            // Initial immediate update
            update(force = true)

            while (isActive) {
                // Query PowerManager directly on every tick so missed/deferred SCREEN_ON broadcasts
                // can never permanently stall notification updates.
                val interactive = runCatching { powerManager?.isInteractive ?: true }.getOrDefault(true)
                val pollInterval = if (interactive) ACTIVE_POLL_MS else IDLE_POLL_MS

                val forcedWake = withTimeoutOrNull(pollInterval) {
                    wakeSignal.receive()
                } ?: false

                val nowInteractive = runCatching { powerManager?.isInteractive ?: true }.getOrDefault(true)
                if (nowInteractive || forcedWake) {
                    update(force = forcedWake)
                } else {
                    // Keep loop lightweight when screen is off
                    delay(200)
                }
            }
        } finally {
            ActiveNodeResolver.onSelectionChanged = null
        }
    }

    companion object {
        private const val ACTIVE_POLL_MS = 1000L
        private const val IDLE_POLL_MS = 2500L
        private const val MIN_UPDATE_INTERVAL_MS = 900L
        private const val NODE_RESOLVE_INTERVAL_MS = 3000L
    }
}
package com.example.util

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.example.model.DownloadItem
import com.example.model.DownloadStatus

class NotificationHelper(private val context: Context) {

    companion object {
        const val CHANNEL_ID = "penguin_plus_downloads"
        const val CHANNEL_NAME = "Penguin Plus Downloads"
        const val CHANNEL_DESC = "Notifications for active downloads and completions"
    }

    private val notificationManager = NotificationManagerCompat.from(context)

    init {
        createNotificationChannel()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val importance = NotificationManager.IMPORTANCE_LOW
            val channel = NotificationChannel(CHANNEL_ID, CHANNEL_NAME, importance).apply {
                description = CHANNEL_DESC
                enableVibration(false)
            }
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            manager?.createNotificationChannel(channel)
        }
    }

    private fun hasNotificationPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                android.Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    fun showDownloadProgress(item: DownloadItem, sourceTag: String? = null) {
        if (!hasNotificationPermission()) return

        val notificationId = item.id.hashCode()
        val source = sourceTag ?: if (item.subCategory in setOf("IG", "TiK", "YT")) item.subCategory else null
        val titleText = if (source != null) {
            "Penguin Plus+ • $source: ${item.localFileName.ifBlank { item.title }}"
        } else {
            "Penguin Plus+: ${item.title}"
        }
        val isPreparing = item.status == DownloadStatus.PREPARING && item.progress <= 0f
        val contentText = when {
            isPreparing -> item.statusMessage ?: "Preparing stream..."
            item.status == DownloadStatus.PREPARING ->
                "${item.statusMessage ?: "Retrying stream..."} (${item.progressPercentage}%)"
            else -> "${item.progressPercentage}% • ${item.speedFormatted} • ${item.etaFormatted}"
        }
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(titleText)
            .setContentText(contentText)
            .setProgress(if (isPreparing) 0 else 100, if (isPreparing) 0 else item.progressPercentage, isPreparing)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)

        try {
            notificationManager.notify(notificationId, builder.build())
        } catch (_: SecurityException) {
        }
    }

    fun showDownloadCompleted(item: DownloadItem, sourceTag: String? = null) {
        if (!hasNotificationPermission()) return

        val notificationId = item.id.hashCode()
        val source = sourceTag ?: if (item.subCategory in setOf("IG", "TiK", "YT")) item.subCategory else null
        val titleText = if (source != null) {
            "Penguin Plus+ • $source: Download Complete"
        } else {
            "Done: ${item.title}"
        }
        val fileLabel = item.localFileName.takeIf { it.isNotBlank() } ?: item.title
        val detailText = if (source != null) {
            "$fileLabel (${item.totalFormatted})"
        } else {
            "Downloaded in ${item.resolution.label} (${item.totalFormatted})"
        }
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(titleText)
            .setContentText(detailText)
            .setProgress(0, 0, false)
            .setOngoing(false)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)

        try {
            notificationManager.notify(notificationId, builder.build())
        } catch (_: SecurityException) {
        }
    }

    fun showDownloadFailed(item: DownloadItem, reason: String, sourceTag: String? = null) {
        if (!hasNotificationPermission()) return

        val notificationId = item.id.hashCode()
        val source = sourceTag ?: if (item.subCategory in setOf("IG", "TiK", "YT")) item.subCategory else null
        val titleText = if (source != null) {
            "Penguin Plus+ • $source: Download Failed"
        } else {
            "Sorry bro: ${item.title}"
        }
        val fileLabel = item.localFileName.takeIf { it.isNotBlank() } ?: item.title
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle(titleText)
            .setContentText("$fileLabel • Failed: $reason")
            .setProgress(0, 0, false)
            .setOngoing(false)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)

        try {
            notificationManager.notify(notificationId, builder.build())
        } catch (_: SecurityException) {
        }
    }

    fun cancelNotification(item: DownloadItem) {
        val notificationId = item.id.hashCode()
        try {
            notificationManager.cancel(notificationId)
        } catch (_: Exception) {
        }
    }
}

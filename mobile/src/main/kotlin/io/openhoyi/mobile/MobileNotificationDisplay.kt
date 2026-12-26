package io.openhoyi.mobile

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent

/** Pure Android display construction using the owner's live resources. No posting or control calls. */
internal class MobileNotificationDisplay(private val context: Context) {
    fun connection(warning: String?, channel: String): Notification {
        val open = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stop = PendingIntent.getService(context, 1, Intent(context, MobileService::class.java).setAction(MobileService.STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(context, channel)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle(if (warning == null) context.getString(R.string.app_name) else context.getString(R.string.notification_attention))
            .setContentText(warning ?: context.getString(R.string.notification_running))
            .setStyle(warning?.let { Notification.BigTextStyle().bigText(it) })
            .setContentIntent(open).setOngoing(true)
            .addAction(Notification.Action.Builder(null, context.getString(R.string.notification_disconnect), stop).build()).build()
    }
    fun createChannels(manager: NotificationManager, connection: String, safety: String) {
        manager.createNotificationChannel(NotificationChannel(connection, context.getString(R.string.home_device_connection), NotificationManager.IMPORTANCE_LOW))
        manager.createNotificationChannel(NotificationChannel(safety, context.getString(R.string.notification_safety_channel), NotificationManager.IMPORTANCE_HIGH))
    }
    fun createPreheatChannel(manager: NotificationManager, preheatChannel: String) {
        val ch = NotificationChannel(
            preheatChannel,
            context.getString(R.string.preheat_notification_channel),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            setSound(null, null)
            enableVibration(false)
            setShowBadge(false)
        }
        manager.createNotificationChannel(ch)
    }
    fun preheatProgress(
        title: String,
        body: String,
        preheatChannel: String,
        ongoing: Boolean,
        showCancelAction: Boolean,
    ): Notification {
        val openRoute = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(MainActivity.EXTRA_OPEN_EXTRACTION, true)
        val open = PendingIntent.getActivity(
            context,
            4,
            openRoute,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val builder = Notification.Builder(context, preheatChannel)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(Notification.BigTextStyle().bigText(body))
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setOngoing(ongoing)
            .setAutoCancel(!ongoing)
        if (showCancelAction) {
            val cancelIntent = Intent(context, MobileService::class.java).setAction(MobileService.CANCEL_PREHEAT)
            val cancelPi = PendingIntent.getService(
                context,
                5,
                cancelIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            builder.addAction(
                Notification.Action.Builder(null, context.getString(R.string.preheat_nav_cancel), cancelPi).build(),
            )
        }
        return builder.build()
    }
    fun createSyncChannel(manager: NotificationManager, syncChannel: String) {
        val ch = NotificationChannel(
            syncChannel,
            context.getString(R.string.beanshelf_sync_notification_channel),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            setSound(null, null)
            enableVibration(false)
            setShowBadge(false)
        }
        manager.createNotificationChannel(ch)
    }
    fun syncKeepalive(port: Int, syncChannel: String): Notification {
        val open = PendingIntent.getActivity(
            context,
            3,
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(context, syncChannel)
            .setSmallIcon(android.R.drawable.stat_notify_sync_noanim)
            .setContentTitle(context.getString(R.string.app_name))
            .setContentText(context.getString(R.string.beanshelf_sync_notification_running, port))
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .build()
    }
    fun safety(warning: String, destination: Class<out Activity>, channel: String, displayOnly: Boolean,
        openExtraction: Boolean = false): Notification {
        val route = Intent(context, destination).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        if (openExtraction) route.putExtra(MainActivity.EXTRA_OPEN_EXTRACTION, true)
        val open = PendingIntent.getActivity(context, 2, route,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(context, channel)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle(context.getString(R.string.notification_check_machine))
            .setContentText(warning)
            .setOnlyAlertOnce(displayOnly)
            .setStyle(Notification.BigTextStyle().bigText(warning))
            .setContentIntent(open).setCategory(Notification.CATEGORY_ALARM)
            .setOngoing(true).build()
    }
}

package inc.`fun`.joyride

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import inc.`fun`.joyride.skydive.SkydiveForeground

/**
 * Fires when a user-scheduled custom alarm/task time arrives.
 * Posts a high-priority notification and, if nano is already active, executes the task right away.
 */
class TaskAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val task = intent.getStringExtra(EXTRA_TASK).orEmpty().trim()
        val label = intent.getStringExtra(EXTRA_LABEL).orEmpty().trim()
            .ifEmpty { if (task.isNotEmpty()) task else "Scheduled nano task" }

        val nm = context.getSystemService(NotificationManager::class.java)
        if (nm != null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "nano Alarms & Tasks", NotificationManager.IMPORTANCE_HIGH)
            )
            val openIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                if (task.isNotEmpty()) putExtra(EXTRA_TASK, task)
            }
            val pending = PendingIntent.getActivity(
                context,
                (System.currentTimeMillis() and 0x7fff).toInt(),
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val note = Notification.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.notification_cursor)
                .setContentTitle("nano Alarm")
                .setContentText(label)
                .setContentIntent(pending)
                .setAutoCancel(true)
                .build()
            nm.notify((System.currentTimeMillis() and 0x7fff).toInt(), note)
        }

        // If a live session is active, run the scheduled task immediately.
        if (task.isNotEmpty()) {
            SkydiveForeground.active?.runCommand(task)
        }
    }

    companion object {
        const val CHANNEL_ID = "nano_alarms"
        const val EXTRA_TASK = "alarm_task"
        const val EXTRA_LABEL = "alarm_label"
    }
}

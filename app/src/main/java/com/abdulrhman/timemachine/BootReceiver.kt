package com.abdulrhman.timemachine

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Runs when the phone finishes booting, when the user unlocks it, and
 * when the app is updated.
 *
 * IMPORTANT (Android 15 / API 35, documented): a mediaProjection
 * foreground service CANNOT be started from BOOT_COMPLETED — the system
 * throws ForegroundServiceStartNotAllowedException. So this receiver does
 * NOT start recording directly. Instead it does the closest thing the
 * platform allows:
 *  1. Tries to open MainActivity with auto-start (best effort; background
 *     activity launch is restricted, so this may be ignored).
 *  2. Always posts a high-priority notification with a full-screen intent
 *     and a "Start recording now" action. One tap opens MainActivity,
 *     which immediately requests capture. If the PROJECT_MEDIA app-op was
 *     pre-granted via ADB, the system dialog never appears and recording
 *     starts with that single tap; otherwise the dialog appears and
 *     Abdulrhman confirms it himself.
 *
 * So "recording runs when the phone is on" means in practice:
 * boot/unlock -> notification -> one tap -> recording resumes.
 * Fully silent auto-start is impossible for a normal app on Android 15
 * without root or a system/privileged app — see README "القيود الصعبة".
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != "android.intent.action.QUICKBOOT_POWERON" &&
            action != Intent.ACTION_USER_PRESENT &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) return
        if (!Prefs.autoResume(context)) return
        postResumeNotification(context)
    }

    companion object {
        const val RESUME_CHANNEL_ID = "auto_start"
        const val RESUME_NOTIFICATION_ID = 3

        fun postResumeNotification(context: Context) {
            if (RecordingService.isRecording) return
            val manager =
                context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                RESUME_CHANNEL_ID,
                context.getString(R.string.resume_channel),
                NotificationManager.IMPORTANCE_HIGH,
            )
            manager.createNotificationChannel(channel)

            val openIntent = Intent(context, MainActivity::class.java).apply {
                putExtra(MainActivity.EXTRA_AUTO_START, true)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pending = PendingIntent.getActivity(
                context, 0, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            // Best effort: opening the app directly from a boot/unlock
            // broadcast is restricted on modern Android and may be ignored.
            // The notification below is the reliable path.
            runCatching { context.startActivity(openIntent) }

            val notification = Notification.Builder(context, RESUME_CHANNEL_ID)
                .setContentTitle(context.getString(R.string.resume_needed_title))
                .setContentText(context.getString(R.string.resume_needed_text))
                .setSmallIcon(android.R.drawable.ic_dialog_alert)
                .setContentIntent(pending)
                .setFullScreenIntent(pending, true)
                .addAction(
                    android.R.drawable.ic_media_play,
                    context.getString(R.string.resume_action),
                    pending,
                )
                // 0.1.2: instant replay from the resume notification too —
                // jump back 30 seconds / 5 minutes without opening the
                // app first. The tap opens MainActivity, which jumps
                // straight to playback.
                .addAction(
                    android.R.drawable.ic_media_rew,
                    context.getString(R.string.replay_30),
                    replayPending(context, 30),
                )
                .addAction(
                    android.R.drawable.ic_media_rew,
                    context.getString(R.string.replay_5),
                    replayPending(context, 5 * 60),
                )
                .setAutoCancel(true)
                .build()
            manager.notify(RESUME_NOTIFICATION_ID, notification)
        }

        private fun replayPending(context: Context, seconds: Int): PendingIntent {
            val intent = Intent(context, MainActivity::class.java).apply {
                putExtra(MainActivity.EXTRA_REPLAY_SECONDS, seconds)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            return PendingIntent.getActivity(
                context, 2000 + seconds, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
    }
}

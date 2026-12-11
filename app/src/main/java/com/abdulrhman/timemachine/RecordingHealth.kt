package com.abdulrhman.timemachine

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import org.json.JSONArray
import org.json.JSONObject

/**
 * 1.1.0 reliability state.
 *
 * The old app kept "is recording" only in a static variable. When the
 * process died, that knowledge died with it: the restarted service could
 * show a recording notification while recording nothing, and nobody was
 * told. This object persists three things across process death/reboot:
 *  - whether the user wants recording on ("desired"),
 *  - when the current session started and its last heartbeat,
 *  - a log of recording gaps (when recording stopped and why), shown
 *    in the app so a missing moment is visible instead of silent.
 */
object RecordingHealth {
    private const val NAME = "timemachine"
    private const val KEY_DESIRED = "desired_recording"
    private const val KEY_SESSION_START = "session_started_at"
    private const val KEY_HEARTBEAT = "last_heartbeat_at"
    private const val KEY_LAST_STOP_REASON = "last_stop_reason"
    private const val KEY_LAST_STOP_AT = "last_stop_at"
    private const val KEY_GAPS = "recording_gaps"
    private const val KEY_LAST_ALERT_AT = "last_stop_alert_at"
    private const val KEY_RECOVERY_COUNT = "recovery_count"
    private const val KEY_RECOVERY_LAST_AT = "recovery_last_at"
    private const val KEY_RECOVERY_LAST_RESULT = "recovery_last_result"
    private const val KEY_ENCODER_CONFIG = "encoder_config"
    private const val KEY_ERROR_DETAIL = "last_error_detail"

    const val REASON_USER_STOP = "user_stop"
    const val REASON_PROJECTION_STOPPED = "projection_stopped"
    const val REASON_ENCODER_ERROR = "encoder_error"
    const val REASON_START_FAILED = "start_failed"
    const val REASON_PROCESS_RESTARTED = "process_restarted"
    const val REASON_SERVICE_DESTROYED = "service_destroyed"
    const val REASON_STORAGE_FULL = "storage_full"
    const val REASON_BOOT = "boot"
    const val REASON_UNLOCK = "unlock"
    const val REASON_PACKAGE_REPLACED = "package_replaced"
    const val REASON_CONSENT_DENIED = "consent_denied"
    const val REASON_UNKNOWN = "unknown"
    const val REASON_ENCODER_RECOVERED = "encoder_recovered"
    const val REASON_ENCODER_STALL = "encoder_stall"

    private fun prefs(context: Context) =
        context.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    /**
     * True when recording should be on. Before 1.1.0 there was no such
     * flag, so for an upgraded install fall back to the auto-resume
     * setting (default ON) until the user explicitly stops recording.
     */
    fun desired(context: Context): Boolean {
        val p = prefs(context)
        return if (p.contains(KEY_DESIRED)) p.getBoolean(KEY_DESIRED, false)
        else Prefs.autoResume(context)
    }

    fun setDesired(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_DESIRED, value).apply()
    }

    fun markSessionStarted(context: Context) {
        val now = System.currentTimeMillis()
        prefs(context).edit()
            .putBoolean(KEY_DESIRED, true)
            .putLong(KEY_SESSION_START, now)
            .putLong(KEY_HEARTBEAT, now)
            .apply()
    }

    fun sessionStartedAt(context: Context): Long =
        prefs(context).getLong(KEY_SESSION_START, 0L)

    fun heartbeat(context: Context) {
        prefs(context).edit()
            .putLong(KEY_HEARTBEAT, System.currentTimeMillis())
            .apply()
    }

    fun lastHeartbeatAt(context: Context): Long =
        prefs(context).getLong(KEY_HEARTBEAT, 0L)

    /** Record a gap: recording stopped at [at] for [reason]. */
    fun recordGap(context: Context, reason: String, at: Long = System.currentTimeMillis()) {
        val p = prefs(context)
        val gaps = try {
            JSONArray(p.getString(KEY_GAPS, "[]"))
        } catch (_: Exception) {
            JSONArray()
        }
        // Avoid duplicate entries for the same stop (projection callback
        // + service destroy + watchdog can all fire for one event).
        val last = if (gaps.length() > 0) gaps.optJSONObject(gaps.length() - 1) else null
        if (last != null && last.optString("reason") == reason &&
            at - last.optLong("at") < 60_000
        ) {
            return
        }
        gaps.put(JSONObject().put("at", at).put("reason", reason))
        val trimmed = JSONArray()
        val from = maxOf(0, gaps.length() - 100)
        for (i in from until gaps.length()) trimmed.put(gaps.get(i))
        p.edit()
            .putString(KEY_GAPS, trimmed.toString())
            .putString(KEY_LAST_STOP_REASON, reason)
            .putLong(KEY_LAST_STOP_AT, at)
            .apply()
    }

    /** Gaps, newest first: (timeMillis, reason). */
    fun gaps(context: Context): List<Pair<Long, String>> {
        val raw = prefs(context).getString(KEY_GAPS, "[]") ?: "[]"
        val arr = try {
            JSONArray(raw)
        } catch (_: Exception) {
            JSONArray()
        }
        val out = ArrayList<Pair<Long, String>>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(o.optLong("at") to o.optString("reason", REASON_UNKNOWN))
        }
        return out.sortedByDescending { it.first }
    }

    fun lastStopAt(context: Context): Long = prefs(context).getLong(KEY_LAST_STOP_AT, 0L)

    /** 1.1.1: record an in-session encoder recovery attempt for diagnostics. */
    fun recordRecovery(context: Context, success: Boolean, config: String) {
        val p = prefs(context)
        p.edit()
            .putInt(KEY_RECOVERY_COUNT, p.getInt(KEY_RECOVERY_COUNT, 0) + 1)
            .putLong(KEY_RECOVERY_LAST_AT, System.currentTimeMillis())
            .putString(KEY_RECOVERY_LAST_RESULT, if (success) "ok" else "failed")
            .putString(KEY_ENCODER_CONFIG, config)
            .apply()
    }

    fun setEncoderConfig(context: Context, config: String) {
        prefs(context).edit().putString(KEY_ENCODER_CONFIG, config).apply()
    }

    fun recoveryCount(context: Context): Int = prefs(context).getInt(KEY_RECOVERY_COUNT, 0)
    fun recoveryLastAt(context: Context): Long = prefs(context).getLong(KEY_RECOVERY_LAST_AT, 0L)
    fun recoveryLastResult(context: Context): String? =
        prefs(context).getString(KEY_RECOVERY_LAST_RESULT, null)
    fun encoderConfig(context: Context): String? =
        prefs(context).getString(KEY_ENCODER_CONFIG, null)

    /** Precise sub-reason (onError codes, rotation exception, stall). */
    fun recordErrorDetail(context: Context, detail: String) {
        prefs(context).edit()
            .putString(KEY_ERROR_DETAIL, detail + " @ " + System.currentTimeMillis())
            .apply()
    }

    fun lastErrorDetail(context: Context): String? =
        prefs(context).getString(KEY_ERROR_DETAIL, null)

    fun lastStopReason(context: Context): String? =
        prefs(context).getString(KEY_LAST_STOP_REASON, null)

    fun shouldAlertNow(context: Context, minIntervalMs: Long = 30_000): Boolean {
        val now = System.currentTimeMillis()
        val last = prefs(context).getLong(KEY_LAST_ALERT_AT, 0L)
        if (now - last < minIntervalMs) return false
        prefs(context).edit().putLong(KEY_LAST_ALERT_AT, now).apply()
        return true
    }

    fun reasonText(context: Context, reason: String?): String =
        context.getString(
            when (reason) {
                REASON_USER_STOP -> R.string.gap_reason_user_stop
                REASON_PROJECTION_STOPPED -> R.string.gap_reason_projection
                REASON_ENCODER_ERROR -> R.string.gap_reason_encoder
                REASON_START_FAILED -> R.string.gap_reason_start_failed
                REASON_PROCESS_RESTARTED -> R.string.gap_reason_process
                REASON_SERVICE_DESTROYED -> R.string.gap_reason_service
                REASON_STORAGE_FULL -> R.string.gap_reason_storage
                REASON_BOOT -> R.string.gap_reason_boot
                REASON_UNLOCK -> R.string.gap_reason_unlock
                REASON_PACKAGE_REPLACED -> R.string.gap_reason_updated
                REASON_CONSENT_DENIED -> R.string.gap_reason_consent
                REASON_ENCODER_RECOVERED -> R.string.gap_reason_recovered
                REASON_ENCODER_STALL -> R.string.gap_reason_stall
                else -> R.string.gap_reason_unknown
            },
        )
}

/**
 * The loud "recording stopped" alert. High importance channel, full-screen
 * intent (where Android/HyperOS allows it), one-tap resume that opens
 * MainActivity straight into the system consent request — the user still
 * confirms consent himself; nothing here clicks it for him.
 */
object RecordingAlerts {
    const val ALERT_CHANNEL_ID = "recording_alerts"
    const val ALERT_NOTIFICATION_ID = 4
    const val ACTION_DISMISS = "com.abdulrhman.timemachine.DISMISS_STOP_ALERT"

    fun postStopped(context: Context, reason: String, force: Boolean = false) {
        if (RecordingService.isRecording) return
        if (!force && !RecordingHealth.shouldAlertNow(context)) return
        val manager =
            context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            ALERT_CHANNEL_ID,
            context.getString(R.string.alert_channel),
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = context.getString(R.string.alert_channel_desc)
            setBypassDnd(false)
        }
        manager.createNotificationChannel(channel)

        val resumeIntent = Intent(context, MainActivity::class.java).apply {
            putExtra(MainActivity.EXTRA_AUTO_START, true)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val resumePending = PendingIntent.getActivity(
            context, 4001, resumeIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val dismissIntent = Intent(ACTION_DISMISS).setPackage(context.packageName)
        val dismissPending = PendingIntent.getBroadcast(
            context, 4002, dismissIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val replayIntent = Intent(context, MainActivity::class.java).apply {
            putExtra(MainActivity.EXTRA_REPLAY_SECONDS, 30)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val replayPending = PendingIntent.getActivity(
            context, 4003, replayIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val reasonText = RecordingHealth.reasonText(context, reason)
        val notification = Notification.Builder(context, ALERT_CHANNEL_ID)
            .setContentTitle(context.getString(R.string.alert_stopped_title))
            .setContentText(context.getString(R.string.alert_stopped_text, reasonText))
            .setStyle(
                Notification.BigTextStyle()
                    .bigText(context.getString(R.string.alert_stopped_text, reasonText)),
            )
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setCategory(Notification.CATEGORY_ALARM)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setContentIntent(resumePending)
            .setFullScreenIntent(resumePending, true)
            .setOngoing(true)
            .setAutoCancel(false)
            .setWhen(System.currentTimeMillis())
            .setShowWhen(true)
            .addAction(
                android.R.drawable.ic_media_play,
                context.getString(R.string.resume_action),
                resumePending,
            )
            .addAction(
                android.R.drawable.ic_media_rew,
                context.getString(R.string.replay_30),
                replayPending,
            )
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                context.getString(R.string.alert_dismiss),
                dismissPending,
            )
            .build()
        runCatching { manager.notify(ALERT_NOTIFICATION_ID, notification) }
    }

    fun cancel(context: Context) {
        val manager =
            context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        runCatching { manager.cancel(ALERT_NOTIFICATION_ID) }
        runCatching { manager.cancel(BootReceiver.RESUME_NOTIFICATION_ID) }
    }
}

package com.persistor

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

internal enum class ProcessingTimerPhase { NONE, SCHEDULED, COUNTDOWN }

internal data class ProcessingTimerSnapshot(
    val phase: ProcessingTimerPhase = ProcessingTimerPhase.NONE,
    val scheduledAtMillis: Long? = null,
    val countdownEndsAtMillis: Long? = null,
)

/** A persisted, one-shot processing alarm with an interruptible lock-screen countdown. */
internal object ScheduledProcessingAlarm {
    const val COUNTDOWN_MILLIS = 10_000L

    private const val PREFS = "scheduled_processing_timer"
    private const val KEY_PHASE = "phase"
    private const val KEY_SCHEDULED_AT = "scheduled_at"
    private const val KEY_COUNTDOWN_END = "countdown_end"
    private const val KEY_HOUR = "hour"
    private const val KEY_MINUTE = "minute"
    private const val CHANNEL_ID = "scheduled_processing"
    private const val NOTIFICATION_ID = 42
    private const val REQUEST_ALARM = 4201
    private const val REQUEST_COUNTDOWN = 4202
    private const val REQUEST_CANCEL = 4203
    private const val REQUEST_SHOW = 4204
    private const val REQUEST_COUNTDOWN_SCREEN = 4205
    private const val PHASE_NONE = "NONE"
    private const val PHASE_SCHEDULED = "SCHEDULED"
    private const val PHASE_COUNTDOWN = "COUNTDOWN"

    fun snapshot(context: Context): ProcessingTimerSnapshot {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val phase = when (prefs.getString(KEY_PHASE, PHASE_NONE)) {
            PHASE_SCHEDULED -> ProcessingTimerPhase.SCHEDULED
            PHASE_COUNTDOWN -> ProcessingTimerPhase.COUNTDOWN
            else -> ProcessingTimerPhase.NONE
        }
        return ProcessingTimerSnapshot(
            phase = phase,
            scheduledAtMillis = prefs.getLong(KEY_SCHEDULED_AT, 0L).takeIf { it > 0L },
            countdownEndsAtMillis = prefs.getLong(KEY_COUNTDOWN_END, 0L).takeIf { it > 0L },
        )
    }

    fun notificationsAvailable(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(
                context, Manifest.permission.POST_NOTIFICATIONS,
            ) != PackageManager.PERMISSION_GRANTED
        ) return false
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = context.getSystemService(NotificationManager::class.java)
                ?.getNotificationChannel(CHANNEL_ID)
            if (channel?.importance == NotificationManager.IMPORTANCE_NONE) return false
        }
        return true
    }

    fun canUseFullScreenIntent(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 34) return true
        return context.getSystemService(NotificationManager::class.java)?.canUseFullScreenIntent() == true
    }

    fun canScheduleExactAlarms(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 31) return true
        return context.getSystemService(AlarmManager::class.java)?.canScheduleExactAlarms() == true
    }

    /** Replaces any existing timer and schedules the next occurrence of the chosen local time. */
    fun schedule(context: Context, hour: Int, minute: Int, nowMillis: Long = System.currentTimeMillis()): Long {
        log(context, "schedule requested: ${hour}:${minute} api=${Build.VERSION.SDK_INT} notifications=${notificationsAvailable(context)} exact=${canScheduleExactAlarms(context)} fullscreen=${canUseFullScreenIntent(context)}")
        check(notificationsAvailable(context)) { tr(R.string.timer_error_notifications) }
        check(canScheduleExactAlarms(context)) { tr(R.string.timer_error_exact_alarm) }
        val triggerAt = nextProcessingTimerMillis(hour, minute, nowMillis)
        cancel(context)
        val stored = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_PHASE, PHASE_SCHEDULED)
            .putLong(KEY_SCHEDULED_AT, triggerAt)
            .putLong(KEY_COUNTDOWN_END, 0L)
            .putInt(KEY_HOUR, hour)
            .putInt(KEY_MINUTE, minute)
            .commit()
        check(stored) { tr(R.string.timer_error_save_schedule) }
        try {
            setClockAlarm(context, triggerAt)
            log(context, "AlarmClock scheduled at=${triggerAt}; PendingIntent created")
        } catch (failure: Throwable) {
            log(context, "setClockAlarm failed", failure)
            cancel(context)
            throw failure
        }
        return triggerAt
    }

    fun cancel(context: Context) {
        cancelPendingAlarms(context)
        clearState(context)
        NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID)
    }

    /** Re-arm a pending timer after the user restores exact-alarm access or returns to the app. */
    fun restoreIfPending(context: Context) {
        if (!canScheduleExactAlarms(context)) return
        val state = snapshot(context)
        when (state.phase) {
            ProcessingTimerPhase.NONE -> Unit
            ProcessingTimerPhase.SCHEDULED -> {
                val at = state.scheduledAtMillis ?: return cancel(context)
                if (at <= System.currentTimeMillis()) beginCountdown(context, at)
                else runCatching { setClockAlarm(context, at) }
                    .onFailure { log(context, "restore clock alarm failed", it); cancel(context) }
            }
            ProcessingTimerPhase.COUNTDOWN -> {
                val end = state.countdownEndsAtMillis ?: return cancel(context)
                val safeEnd = if (end <= System.currentTimeMillis()) System.currentTimeMillis() + COUNTDOWN_MILLIS else end
                persistCountdownEnd(context, safeEnd)
                runCatching { setCountdownAlarm(context, safeEnd) }
                    .onFailure { log(context, "restore countdown alarm failed", it); cancel(context) }
                if (notificationsAvailable(context)) {
                    runCatching { showCountdown(context, safeEnd) }
                        .onFailure { log(context, "restore countdown notification failed; timer remains armed", it) }
                } else log(context, "restore countdown without visible notification: permission/channel unavailable")
            }
        }
    }

    internal val actionAlarm: String get() = ACTION_ALARM
    internal val actionCountdownFinished: String get() = ACTION_COUNTDOWN_FINISHED
    internal val actionCancel: String get() = ACTION_CANCEL

    internal fun onAlarm(context: Context, intent: Intent?) {
        log(context, "receiver alarm fired action=${intent?.action} extras=${intent?.extras?.keySet()?.joinToString()}")
        val expectedAt = intent?.getLongExtra(EXTRA_SCHEDULED_AT, -1L)?.takeIf { it > 0L }
        beginCountdown(context, expectedAt)
    }

    internal fun onCountdownFinished(context: Context, intent: Intent?) {
        log(context, "receiver countdown-finished action=${intent?.action}")
        val expectedEnd = intent?.getLongExtra(EXTRA_COUNTDOWN_END, -1L)?.takeIf { it > 0L }
        finishCountdown(context, expectedEnd)
    }

    internal fun restoreAfterSystemEvent(context: Context, action: String?) {
        if (action == Intent.ACTION_TIME_CHANGED || action == Intent.ACTION_TIMEZONE_CHANGED) {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            if (prefs.getString(KEY_PHASE, PHASE_NONE) == PHASE_SCHEDULED) {
                val hour = prefs.getInt(KEY_HOUR, -1)
                val minute = prefs.getInt(KEY_MINUTE, -1)
                if (hour in 0..23 && minute in 0..59) {
                    val next = nextProcessingTimerMillis(hour, minute, System.currentTimeMillis())
                    prefs.edit().putLong(KEY_SCHEDULED_AT, next).commit()
                }
            }
        }
        restoreIfPending(context)
    }

    private fun beginCountdown(context: Context, expectedAt: Long? = null) {
        log(context, "beginCountdown entered expectedAt=${expectedAt}")
        val state = snapshot(context)
        if (state.phase != ProcessingTimerPhase.SCHEDULED) return
        val scheduledAt = state.scheduledAtMillis ?: return cancel(context)
        if (expectedAt != null && expectedAt != scheduledAt) return
        if (scheduledAt > System.currentTimeMillis()) {
            runCatching { setClockAlarm(context, scheduledAt) }.onFailure { cancel(context) }
            return
        }
        if (!canScheduleExactAlarms(context)) {
            log(context, "beginCountdown blocked: exact alarm permission unavailable")
            cancel(context)
            return
        }
        val end = System.currentTimeMillis() + COUNTDOWN_MILLIS
        if (!persistCountdownEnd(context, end)) {
            cancel(context)
            return
        }
        try {
            log(context, "setting exact countdown alarm end=${end}")
            setCountdownAlarm(context, end)
            log(context, "countdown PendingIntent scheduled")
        } catch (failure: Throwable) {
            log(context, "setCountdownAlarm failed", failure)
            cancel(context)
            showFailure(context, tr(R.string.timer_error_countdown_start))
            return
        }
        if (notificationsAvailable(context)) {
            runCatching { showCountdown(context, end) }
                .onFailure { log(context, "countdown notification failed; exact timer remains armed", it) }
        } else log(context, "countdown runs without visible notification: POST_NOTIFICATIONS/channel unavailable")
    }

    private fun finishCountdown(context: Context, expectedEnd: Long? = null) {
        log(context, "finishCountdown entered expectedEnd=${expectedEnd}")
        val state = snapshot(context)
        if (state.phase != ProcessingTimerPhase.COUNTDOWN) return
        val end = state.countdownEndsAtMillis ?: return cancel(context)
        if (expectedEnd != null && expectedEnd != end) return
        if (System.currentTimeMillis() < end) {
            runCatching { setCountdownAlarm(context, end) }.onFailure { cancel(context) }
            return
        }
        if (!notificationsAvailable(context)) {
            log(context, "notification permission/channel unavailable at countdown end; continue scheduled processing without drawer notification")
        }
        cancelPendingAlarms(context)
        clearState(context)
        NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID)
        if (ProcessingState.progress.value.running) {
            showFailure(context, tr(R.string.timer_error_already_running))
            return
        }
        try {
            log(context, "starting ProcessingService via startForegroundService")
            ContextCompat.startForegroundService(
                context,
                Intent(context, ProcessingService::class.java).setAction(ProcessingService.ACTION_RUN_SCHEDULED),
            )
            log(context, "startForegroundService call accepted")
        } catch (failure: Throwable) {
            log(context, "startForegroundService rejected", failure)
            showFailure(context, tr(R.string.x_service_fail, failure.message ?: failure.javaClass.simpleName))
        }
    }

    private fun setClockAlarm(context: Context, triggerAt: Long) {
        val alarmManager = context.getSystemService(AlarmManager::class.java)
            ?: error(tr(R.string.timer_error_alarm_manager))
        val showIntent = PendingIntent.getActivity(
            context,
            REQUEST_SHOW,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        alarmManager.setAlarmClock(AlarmManager.AlarmClockInfo(triggerAt, showIntent), alarmPendingIntent(context, triggerAt))
    }

    private fun setCountdownAlarm(context: Context, endAt: Long) {
        val alarmManager = context.getSystemService(AlarmManager::class.java)
            ?: error(tr(R.string.timer_error_alarm_manager))
        alarmManager.setExactAndAllowWhileIdle(
            AlarmManager.RTC_WAKEUP,
            endAt,
            countdownPendingIntent(context, endAt),
        )
    }

    private fun alarmPendingIntent(context: Context, triggerAt: Long) = PendingIntent.getBroadcast(
        context,
        REQUEST_ALARM,
        Intent(context, ScheduledProcessingReceiver::class.java)
            .setAction(ACTION_ALARM)
            .putExtra(EXTRA_SCHEDULED_AT, triggerAt),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun countdownPendingIntent(context: Context, endAt: Long) = PendingIntent.getBroadcast(
        context,
        REQUEST_COUNTDOWN,
        Intent(context, ScheduledProcessingReceiver::class.java)
            .setAction(ACTION_COUNTDOWN_FINISHED)
            .putExtra(EXTRA_COUNTDOWN_END, endAt),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun cancelPendingAlarms(context: Context) {
        val alarmManager = context.getSystemService(AlarmManager::class.java) ?: return
        alarmManager.cancel(alarmPendingIntent(context, 0L))
        alarmManager.cancel(countdownPendingIntent(context, 0L))
    }

    private fun cancelAction(context: Context) = PendingIntent.getBroadcast(
        context,
        REQUEST_CANCEL,
        Intent(context, ScheduledProcessingReceiver::class.java).setAction(ACTION_CANCEL),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun showIntent(context: Context) = PendingIntent.getActivity(
        context,
        REQUEST_SHOW,
        Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun countdownActivityPendingIntent(context: Context, endAt: Long) = PendingIntent.getActivity(
        context,
        REQUEST_COUNTDOWN_SCREEN,
        Intent(context, ProcessingCountdownActivity::class.java)
            .putExtra(EXTRA_COUNTDOWN_END, endAt)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= 26) {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            run { // повторное создание обновляет название при смене языка
                manager.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID,
                        tr(R.string.timer_channel_title),
                        NotificationManager.IMPORTANCE_HIGH,
                    ).apply {
                        description = tr(R.string.timer_channel_description)
                        lockscreenVisibility = NotificationCompat.VISIBILITY_PUBLIC
                    },
                )
            }
        }
    }

    private fun showCountdown(context: Context, endAt: Long) {
        ensureChannel(context)
        val fullScreenAllowed = canUseFullScreenIntent(context)
        log(context, "showCountdown: notifications=${notificationsAvailable(context)} fullScreenAllowed=${fullScreenAllowed} channel=${context.getSystemService(NotificationManager::class.java)?.getNotificationChannel(CHANNEL_ID)?.importance}")
        val countdownIntent = countdownActivityPendingIntent(context, endAt)
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setContentTitle(tr(R.string.notification_alarm_processing))
            .setContentText(tr(R.string.notification_alarm_text))
            .setStyle(NotificationCompat.BigTextStyle().bigText(tr(R.string.x_alarm_hint)))
            .setWhen(endAt)
            .setShowWhen(true)
            .setUsesChronometer(true)
            .setChronometerCountDown(true)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setAutoCancel(false)
            .setContentIntent(countdownIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, tr(R.string.cancel), cancelAction(context))
        if (fullScreenAllowed) {
            builder.setFullScreenIntent(countdownIntent, true)
        }
        try {
            NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, builder.build())
            log(context, "countdown notify() succeeded id=${NOTIFICATION_ID}")
        } catch (failure: Throwable) {
            log(context, "countdown notify() failed", failure)
            throw failure
        }
    }

    private fun showFailure(context: Context, text: String) {
        if (!notificationsAvailable(context)) return
        ensureChannel(context)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setCategory(NotificationCompat.CATEGORY_ERROR)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentTitle(tr(R.string.timer_stopped_title))
            .setContentText(text)
            .setAutoCancel(true)
            .setContentIntent(showIntent(context))
            .build()
        NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification)
    }

    private fun log(context: Context, message: String, failure: Throwable? = null) {
        if (failure == null) Log.i("PersistorAlarm", message)
        else Log.e("PersistorAlarm", message, failure)
        val level = if (failure == null) "INFO" else "ERROR"
        val line = "TIMER: ${message}${failure?.let { " — ${it.javaClass.simpleName}: ${it.message}" }.orEmpty()}"
        runCatching { AppLogStore.appendLatest(context, AppLogType.PROCESSING, level, line) }
            .onFailure {
                runCatching {
                    val file = AppLogStore.create(context, AppLogType.PROCESSING, tr(R.string.x_timer_log))
                    AppLogStore.append(file, level, line)
                }
            }
    }

    private fun persistCountdownEnd(context: Context, endAt: Long): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_PHASE, PHASE_COUNTDOWN)
            .putLong(KEY_COUNTDOWN_END, endAt)
            .commit()

    private fun clearState(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().commit()
    }

    private const val EXTRA_SCHEDULED_AT = "scheduled_at_millis"
    internal const val EXTRA_COUNTDOWN_END = "countdown_end_millis"
    private const val ACTION_ALARM = "com.persistor.action.PROCESSING_ALARM"
    private const val ACTION_COUNTDOWN_FINISHED = "com.persistor.action.PROCESSING_COUNTDOWN_FINISHED"
    private const val ACTION_CANCEL = "com.persistor.action.CANCEL_PROCESSING_TIMER"
}

class ScheduledProcessingReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action
        Log.i("PersistorAlarm", "ScheduledProcessingReceiver.onReceive action=${action}")
        runCatching {
            when (action) {
                ScheduledProcessingAlarm.actionAlarm -> ScheduledProcessingAlarm.onAlarm(context, intent)
                ScheduledProcessingAlarm.actionCountdownFinished -> ScheduledProcessingAlarm.onCountdownFinished(context, intent)
                ScheduledProcessingAlarm.actionCancel -> ScheduledProcessingAlarm.cancel(context)
                Intent.ACTION_BOOT_COMPLETED,
                Intent.ACTION_MY_PACKAGE_REPLACED,
                Intent.ACTION_TIME_CHANGED,
                Intent.ACTION_TIMEZONE_CHANGED,
                AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED,
                -> ScheduledProcessingAlarm.restoreAfterSystemEvent(context, action)
            }
        }.onFailure { failure ->
            Log.e("PersistorAlarm", "Receiver failed for action=${action}", failure)
            runCatching {
                AppLogStore.appendLatest(context, AppLogType.PROCESSING, "ERROR", "RECEIVER: action=${action} ${failure.javaClass.simpleName}: ${failure.message}")
            }
        }
    }
}

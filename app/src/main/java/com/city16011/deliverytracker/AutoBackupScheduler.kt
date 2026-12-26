package com.city16011.deliverytracker

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log

object AutoBackupScheduler {
    private const val PREFS = "auto_backup_settings"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_INTERVAL_DAYS = "interval_days"
    private const val KEY_DUE_AT = "due_at_ms"
    private const val ACTION_AUTO_BACKUP = "com.city16011.deliverytracker.action.AUTO_BACKUP"
    private const val REQUEST_CODE = 73021
    private const val DAY_MS = 24L * 60L * 60L * 1000L

    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, false)

    fun getIntervalDays(context: Context): Int =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_INTERVAL_DAYS, 7)

    fun enable(context: Context, intervalDays: Int) {
        require(intervalDays in 1..3650)
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val dueAt = System.currentTimeMillis() + intervalDays * DAY_MS
        prefs.edit()
            .putBoolean(KEY_ENABLED, true)
            .putInt(KEY_INTERVAL_DAYS, intervalDays)
            .putLong(KEY_DUE_AT, dueAt)
            .apply()
        schedule(context, dueAt)
    }

    fun disable(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_ENABLED, false)
            .remove(KEY_DUE_AT)
            .apply()
        alarmPendingIntent(context)?.let {
            (context.getSystemService(Context.ALARM_SERVICE) as AlarmManager).cancel(it)
            it.cancel()
        }
    }

    fun restoreAfterBoot(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_ENABLED, false)) return
        val dueAt = prefs.getLong(KEY_DUE_AT, 0L).takeIf { it > 0L }
            ?: (System.currentTimeMillis() + getIntervalDays(context) * DAY_MS)
        prefs.edit().putLong(KEY_DUE_AT, dueAt).apply()
        schedule(context, dueAt)
    }

    fun runScheduledBackup(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_ENABLED, false)) return

        val now = System.currentTimeMillis()
        val dueAt = prefs.getLong(KEY_DUE_AT, 0L)
        if (dueAt > now) {
            schedule(context, dueAt)
            return
        }

        val intervalDays = prefs.getInt(KEY_INTERVAL_DAYS, 7).coerceIn(1, 3650)
        val nextDueAt = now + intervalDays * DAY_MS
        prefs.edit().putLong(KEY_DUE_AT, nextDueAt).apply()
        schedule(context, nextDueAt)

        runCatching {
            BackupManager(context.applicationContext).exportAllBackup(
                OrderStore(context.applicationContext)
            ).getOrThrow()
        }.onFailure {
            Log.e("AutoBackup", "Scheduled backup failed", it)
        }
    }

    private fun schedule(context: Context, triggerAtMs: Long) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pendingIntent = alarmPendingIntent(context) ?: return
        alarmManager.setAndAllowWhileIdle(
            AlarmManager.RTC_WAKEUP,
            triggerAtMs.coerceAtLeast(System.currentTimeMillis() + 1000L),
            pendingIntent
        )
    }

    private fun alarmPendingIntent(context: Context): PendingIntent? {
        val intent = Intent(context, AutoBackupAlarmReceiver::class.java).apply {
            action = ACTION_AUTO_BACKUP
        }
        return PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
}

class AutoBackupAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        AutoBackupScheduler.runScheduledBackup(context.applicationContext)
    }
}

class AutoBackupBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action == Intent.ACTION_BOOT_COMPLETED) {
            AutoBackupScheduler.restoreAfterBoot(context.applicationContext)
        }
    }
}

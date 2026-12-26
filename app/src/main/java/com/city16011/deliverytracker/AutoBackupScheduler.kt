package com.city16011.deliverytracker

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit

object AutoBackupScheduler {
    private const val PREFS = "auto_backup_settings"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_INTERVAL_DAYS = "interval_days"
    private const val KEY_DUE_AT = "due_at_ms"
    private const val ACTION_AUTO_BACKUP = "com.city16011.deliverytracker.action.AUTO_BACKUP"
    private const val REQUEST_CODE = 73021
    private const val DAY_MS = 24L * 60L * 60L * 1000L
    private val BIWEEKLY_ANCHOR = LocalDate.of(2026, 11, 9)

    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, false)

    fun getIntervalDays(context: Context): Int =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getInt(KEY_INTERVAL_DAYS, 7).takeIf { it in listOf(1, 7, 14) } ?: 7

    fun enable(context: Context, intervalDays: Int) {
        require(intervalDays in listOf(1, 7, 14))
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val dueAt = if (intervalDays == 14) {
            nextBiweeklyBoundary(now, includeCurrentCycleStart = true)
        } else {
            now + intervalDays * DAY_MS
        }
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
            ?: nextDueAt(System.currentTimeMillis(), getIntervalDays(context))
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

        val intervalDays = getIntervalDays(context)
        val nextDueAt = nextDueAt(now, intervalDays)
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

    private fun nextDueAt(now: Long, intervalDays: Int): Long =
        if (intervalDays == 14) {
            nextBiweeklyBoundary(now, includeCurrentCycleStart = false)
        } else {
            now + intervalDays * DAY_MS
        }

    // 與設定頁雙週結算相同：以 2026/11/09 為起點，每 14 天切換一期。
    private fun nextBiweeklyBoundary(now: Long, includeCurrentCycleStart: Boolean): Long {
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val daysFromAnchor = ChronoUnit.DAYS.between(BIWEEKLY_ANCHOR, today)
        val cycleStartDate = BIWEEKLY_ANCHOR.plusDays(Math.floorDiv(daysFromAnchor, 14L) * 14L)
        val nextDate = if (includeCurrentCycleStart && today == cycleStartDate) {
            cycleStartDate
        } else {
            cycleStartDate.plusDays(14)
        }
        return nextDate.atStartOfDay(zone).toInstant().toEpochMilli()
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

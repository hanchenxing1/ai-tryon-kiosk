package com.xingxing.tryon

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log

/**
 * 进程级心跳看门狗：每 30 秒由系统闹钟唤起一次。
 * 即使主进程因原生崩溃（相机 HAL）被杀，闹钟仍会把进程拉起并恢复试衣台界面。
 */
class WatchdogReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        schedule(context)
        if (MainActivity.alive) return
        // v3.8.7：用户确认退出后不再自动拉起；手动打开 APP 或重启设备会清除该标记
        val exited = try {
            context.getSharedPreferences("adkiosk", Context.MODE_PRIVATE).getBoolean("userExited", false)
        } catch (_: Exception) { false }
        if (exited) return
        // v3.8.12 重启风暴保护：若 120 秒内已被看门狗拉起 >=3 次，说明存在持续性崩溃，
        // 继续拉起只会陷入"一直重启"循环；本轮跳过并上报，等待人工/断电介入。
        val now = SystemClock.elapsedRealtime()
        val prefs = try {
            context.getSharedPreferences("adkiosk", Context.MODE_PRIVATE)
        } catch (_: Exception) { null }
        val recent = try {
            val raw = prefs?.getString("wdLaunches", "") ?: ""
            raw.split(",").filter { it.isNotBlank() }.mapNotNull { it.toLongOrNull() }
                .filter { now - it < THROTTLE_WINDOW_MS }
        } catch (_: Exception) { emptyList() }
        if (recent.size >= MAX_RESTARTS_IN_WINDOW) {
            Log.w("AdKiosk", "watchdog throttled: ${recent.size} restarts within ${THROTTLE_WINDOW_MS}ms")
            UpdateManager.reportEvent(context, "watchdog_throttle", "recent=${recent.size} window=${THROTTLE_WINDOW_MS}")
            return
        }
        // v3.8.20：连续被杀时退避拉起（30s → 60s → 120s），给 HAL/系统留出冷却时间，
        // 避免"杀死→立刻重开摄像头→再杀死"的高频重启循环。
        val streak = try { prefs?.getInt("wdStreak", 0) ?: 0 } catch (_: Exception) { 0 }
        val backoff = when {
            streak >= 5 -> 120000L
            streak >= 3 -> 60000L
            else -> 0L
        }
        val lastAttempt = try { prefs?.getLong("wdLastAttempt", 0L) ?: 0L } catch (_: Exception) { 0L }
        if (backoff > 0L && now - lastAttempt < backoff) return
        try {
            prefs?.edit()
                ?.putString("wdLaunches", (recent + now).takeLast(MAX_RESTARTS_IN_WINDOW).joinToString(","))
                ?.putInt("wdStreak", streak + 1)
                ?.putLong("wdLastAttempt", now)
                ?.apply()
        } catch (_: Exception) {}
        try {
            Log.i("AdKiosk", "watchdog restart kiosk")
            val i = Intent(context, MainActivity::class.java)
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            i.putExtra("watchdog", true)
            UpdateManager.reportEvent(context, "watchdog_launch", "alive=${MainActivity.alive} recent=${recent.size}")
            context.startActivity(i)
        } catch (e: Exception) {
            Log.w("AdKiosk", "watchdog launch failed: " + e.message)
        }
    }

    companion object {
        private const val REQ = 4201
        private const val INTERVAL_MS = 30000L
        private const val THROTTLE_WINDOW_MS = 120000L
        private const val MAX_RESTARTS_IN_WINDOW = 3

        fun schedule(ctx: Context) {
            try {
                val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
                val flags = if (android.os.Build.VERSION.SDK_INT >= 23)
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                else PendingIntent.FLAG_UPDATE_CURRENT
                val pi = PendingIntent.getBroadcast(
                    ctx, REQ,
                    Intent(ctx, WatchdogReceiver::class.java),
                    flags
                )
                // RTC_WAKEUP 需要 wall-clock 时间；这里用 ELAPSED_REALTIME_WAKEUP 与 elapsedRealtime 配对，
                // 否则闹钟时间落在 1970 年、会立即反复触发，造成高频无谓唤醒与重启竞争。
                am.setRepeating(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + INTERVAL_MS, INTERVAL_MS, pi)
            } catch (_: Exception) {}
        }
    }
}

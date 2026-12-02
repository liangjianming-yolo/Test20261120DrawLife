package com.drawlife.backgroundtoolkit.background.alarm

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import com.drawlife.backgroundtoolkit.BackgroundToolkit
import com.drawlife.backgroundtoolkit.background.work.BackgroundTaskScheduler
import java.util.concurrent.TimeUnit

/** 下次时间是根据当前设备时钟换算的预计到期点，实际投递可以比它晚。 */
data class IntervalAlarmState(
    val intervalMinutes: Int,
    val nextTriggerAtMillis: Long?,
    val lastTriggeredAtMillis: Long?,
    val enabled: Boolean
)

/** 接收发给本组件的单次非精确闹钟，确认到期、续排后再交给宿主处理。 */
class IntervalAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != IntervalAlarmScheduler.ACTION) return
        val callback = BackgroundToolkit.configuration?.onIntervalAlarm ?: return
        val expected = intent.getLongExtra(IntervalAlarmScheduler.EXTRA_TRIGGER_ELAPSED, 0L)
        if (!IntervalAlarmScheduler.consume(context, expected)) return
        try {
            callback(context.applicationContext)
        } catch (error: RuntimeException) {
            Log.e(BackgroundTaskScheduler.LOG_TAG, "Interval alarm callback failed", error)
        }
    }
}

internal object IntervalAlarmScheduler {
    const val DEFAULT_INTERVAL_MINUTES = 480
    const val ACTION = "com.drawlife.backgroundtoolkit.action.INTERVAL_ALARM"
    const val EXTRA_TRIGGER_ELAPSED = "trigger_elapsed"

    private const val PREFS = "draw_life_interval_alarm"
    private const val ENABLED = "enabled"
    private const val MINUTES = "interval_minutes"
    private const val BOOT = "boot_count"
    private const val NEXT = "next_elapsed"
    private const val LAST = "last_received_at"
    private const val TAG = BackgroundTaskScheduler.LOG_TAG

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun boot(context: Context) =
        Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)

    @Synchronized
    fun read(context: Context): IntervalAlarmState {
        val prefs = prefs(context)
        val enabled = BackgroundToolkit.configuration?.onIntervalAlarm != null && prefs.getBoolean(ENABLED, true)
        val next = prefs.getLong(NEXT, 0L)
        val sameBoot = prefs.getInt(BOOT, -1) == boot(context)
        return IntervalAlarmState(
            intervalMinutes = prefs.getInt(MINUTES, DEFAULT_INTERVAL_MINUTES),
            nextTriggerAtMillis = if (enabled && sameBoot && next > 0L) wallTime(next) else null,
            lastTriggeredAtMillis = prefs.getLong(LAST, 0L).takeIf { it > 0L },
            enabled = enabled
        )
    }

    /** 修改间隔或重新启用时从现在计时。 */
    @Synchronized
    fun configure(context: Context, minutes: Int): Boolean {
        require(minutes > 0) { "Interval must be at least one minute" }
        if (BackgroundToolkit.configuration?.onIntervalAlarm == null) return false
        val target = saveNext(context, minutes) ?: return false
        return register(context, target)
    }

    /** 同一次开机中的冷启动保留原到期点。重启后 elapsedRealtime 已归零，从恢复时重新计时。 */
    @Synchronized
    fun restore(context: Context, afterBoot: Boolean = false) {
        if (BackgroundToolkit.configuration?.onIntervalAlarm == null) return
        val prefs = prefs(context)
        if (!prefs.getBoolean(ENABLED, true)) return
        val boot = boot(context)
        val target = prefs.getLong(NEXT, 0L)
        if (target > 0L && prefs.getInt(BOOT, -1) == boot && !(afterBoot && boot == -1)) {
            register(context, target)
        } else {
            configure(context, prefs.getInt(MINUTES, DEFAULT_INTERVAL_MINUTES))
        }
    }

    @Synchronized
    fun cancel(context: Context): Boolean {
        if (!prefs(context).edit().putBoolean(ENABLED, false).remove(NEXT).commit()) return false
        return try {
            val operation = pendingIntent(context, 0L, PendingIntent.FLAG_NO_CREATE)
            if (operation != null) {
                requireNotNull(context.getSystemService(AlarmManager::class.java)).cancel(operation)
                operation.cancel()
            }
            Log.i(TAG, "Interval alarm cancelled")
            true
        } catch (error: RuntimeException) {
            Log.e(TAG, "Unable to cancel interval alarm", error)
            false
        }
    }

    @Synchronized
    fun consume(context: Context, expected: Long): Boolean {
        val prefs = prefs(context)
        // 忽略改时、取消或系统重复投递后到达的旧广播。
        if (expected <= 0L || !prefs.getBoolean(ENABLED, true) || prefs.getLong(NEXT, 0L) != expected ||
            prefs.getInt(BOOT, -1) != boot(context) || SystemClock.elapsedRealtime() < expected
        ) return false

        val now = System.currentTimeMillis()
        val target = saveNext(context, prefs.getInt(MINUTES, DEFAULT_INTERVAL_MINUTES), now) ?: return false
        val scheduled = register(context, target)
        Log.i(TAG, "Interval alarm received: actual=$now, nextScheduled=$scheduled")
        return true
    }

    /** 持久化本轮状态，使进程重建后仍可校验已投递的广播和恢复下次计划。 */
    private fun saveNext(context: Context, minutes: Int, receivedAt: Long? = null): Long? {
        val target = SystemClock.elapsedRealtime() + TimeUnit.MINUTES.toMillis(minutes.toLong())
        val editor = prefs(context).edit().putBoolean(ENABLED, true).putInt(MINUTES, minutes)
            .putInt(BOOT, boot(context)).putLong(NEXT, target)
        if (receivedAt != null) editor.putLong(LAST, receivedAt)
        if (editor.commit()) return target
        Log.e(TAG, "Unable to save interval alarm plan")
        return null
    }

    private fun register(context: Context, target: Long): Boolean {
        return try {
            val manager = requireNotNull(context.getSystemService(AlarmManager::class.java))
            val operation = requireNotNull(pendingIntent(context, target, PendingIntent.FLAG_UPDATE_CURRENT))
            // 同一 PendingIntent 替换上一轮。此重载无需精确闹钟权限。
            manager.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, target, operation)
            val minutes = prefs(context).getInt(MINUTES, DEFAULT_INTERVAL_MINUTES)
            Log.i(TAG, "Interval alarm scheduled: minutes=$minutes, next=${wallTime(target)}")
            true
        } catch (error: RuntimeException) {
            // 保留间隔及启停设置，下次恢复或用户重新保存时可以再登记。
            prefs(context).edit().remove(NEXT).apply()
            Log.e(TAG, "Unable to schedule interval alarm", error)
            false
        }
    }

    private fun pendingIntent(context: Context, target: Long, flag: Int): PendingIntent? {
        val intent = Intent(context, IntervalAlarmReceiver::class.java).setAction(ACTION)
            .putExtra(EXTRA_TRIGGER_ELAPSED, target)
        return PendingIntent.getBroadcast(context, 0, intent, flag or PendingIntent.FLAG_IMMUTABLE)
    }

    private fun wallTime(target: Long) = System.currentTimeMillis() + (target - SystemClock.elapsedRealtime())

    fun listen(context: Context, onChange: () -> Unit): AutoCloseable {
        val prefs = prefs(context.applicationContext)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> onChange() }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        return AutoCloseable { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
}

package com.openai.alarmcompanion.platform

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import com.openai.alarmcompanion.core.AlarmOperationIdentity
import com.openai.alarmcompanion.core.AlarmMutationLocks
import com.openai.alarmcompanion.core.AlarmStore
import com.openai.alarmcompanion.core.DailyAlarmCheckpoint
import java.util.concurrent.ConcurrentHashMap

/** A separate exact operation lets the existing cutoff stay armed until the native fire wins. */
internal object DailyArrivalWake {
    const val ACTION = "com.openai.alarmcompanion.action.DAILY_ARRIVAL"
    private val registered = ConcurrentHashMap<String, PendingIntent>()

    private fun operation(context: Context, id: String, flags: Int, revision: Long = 0, expectedAt: Long = 0): PendingIntent? =
        PendingIntent.getBroadcast(context, AlarmOperationIdentity.requestCode(id) xor 0xDA11,
            Intent(context, AlarmReceiver::class.java).setAction(ACTION).setData(Uri.parse("alarm-companion://daily-arrival/${Uri.encode(id)}"))
                .putExtra(AlarmIntentFactory.EXTRA_ALARM_ID,id)
                .putExtra(AlarmIntentFactory.EXTRA_REVISION,revision)
                .putExtra(AlarmIntentFactory.EXTRA_EXPECTED_FIRE_AT,expectedAt),
            flags or PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT)

    fun schedule(context: Context, checkpoint: DailyAlarmCheckpoint, now: Long): Boolean {
        val target = checkpoint.earlyFireAtEpochMs ?: return false
        val qualified = checkpoint.qualifiedAtEpochMs ?: return false
        val deadline = minOf(checkpoint.cycle.cutoffAtEpochMs,qualified + DailyAlarmCheckpoint.MAX_EARLY_DELIVERY_AGE_MS)
        val fireAt = maxOf(target,now + 1_000L)
        if (checkpoint.suppressed || checkpoint.firstFiredAtEpochMs != null || fireAt >= deadline) return false
        return runCatching {
            val manager = context.getSystemService(AlarmManager::class.java) ?: return false
            if (Build.VERSION.SDK_INT >= 31 && !manager.canScheduleExactAlarms()) return false
            val existing = operation(context,checkpoint.alarmId,PendingIntent.FLAG_NO_CREATE)
            if (existing != null && registered[checkpoint.alarmId] == existing) return true
            val early = operation(context,checkpoint.alarmId,PendingIntent.FLAG_UPDATE_CURRENT,checkpoint.revision,target) ?: return false
            try {
                manager.setAlarmClock(AlarmManager.AlarmClockInfo(fireAt,
                    AlarmIntentFactory.showPendingIntent(context,checkpoint.alarmId,checkpoint.revision)),early)
                registered[checkpoint.alarmId] = early
            } catch (failure: RuntimeException) {
                early.cancel()
                throw failure
            }
            true
        }.getOrDefault(false)
    }

    fun cancel(context: Context, alarmId: String) {
        registered.remove(alarmId)
        operation(context,alarmId,PendingIntent.FLAG_NO_CREATE)?.let { pending ->
            context.getSystemService(AlarmManager::class.java)?.cancel(pending)
            pending.cancel()
        }
    }

    fun invalidateAfterClockSet(context: Context, store: AlarmStore) {
        for (alarmId in store.pendingDailyArrivalIds()) AlarmMutationLocks.withAlarmLock(alarmId) {
            if (store.invalidatePendingDailyArrival(alarmId)) runCatching { cancel(context,alarmId) }
        }
    }
}

package com.openai.alarmcompanion.platform

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock

/**
 * Process-independent recovery pulse. This is deliberately separate from the one-shot user alarm:
 * if the process dies after FIRED, Android launches AlarmReceiver again and SQLite decides whether
 * output is still required. WorkManager remains a slower secondary watchdog.
 */
object AlarmOutputRecoveryAlarm {
    private const val REQUEST_CODE = 0x4A11
    private const val FIRST_DELAY_MS = 20_000L
    private const val CONTINUATION_DELAY_MS = 60_000L

    fun arm(context: Context, continuation: Boolean = false) {
        val manager = context.getSystemService(AlarmManager::class.java)
        val pending = PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            Intent(context, AlarmReceiver::class.java).setAction(AlarmReceiver.ACTION_RECOVER_OUTPUT),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val delay = if (continuation) CONTINUATION_DELAY_MS else FIRST_DELAY_MS
        manager.setExactAndAllowWhileIdle(
            AlarmManager.ELAPSED_REALTIME_WAKEUP,
            SystemClock.elapsedRealtime() + delay,
            pending
        )
    }
}


package com.openai.alarmcompanion.platform.context

import android.content.Context
import android.os.SystemClock
import com.openai.alarmcompanion.reconcile.ReconcileWorkScheduler
import com.openai.alarmcompanion.reconcile.ReconcileTrigger

/** Coalesce sensor diagnostics, while retaining the durable receipts until upload. */
object ContextReceiptWake {
    @Synchronized fun enqueue(context:Context,force:Boolean=true) {
        val p=context.getSharedPreferences("context_receipt_wake",Context.MODE_PRIVATE)
        val now=SystemClock.elapsedRealtime()
        val previous=p.getLong("last",Long.MIN_VALUE)
        if(!force&&previous!=Long.MIN_VALUE && now>=previous && now-previous<30_000L)return
        p.edit().putLong("last",now).apply()
        runCatching { ReconcileWorkScheduler.enqueueImmediate(context,ReconcileTrigger.MANUAL) }
            .onFailure { ContextDiagnostics.event(context,"receipt_wake_failed") }
    }
}

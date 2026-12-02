package com.openai.alarmcompanion.platform

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.provider.Settings

/** Produces a stable key for one lifecycle generation so duplicate broadcasts are durably idempotent. */
object RecoveryGenerationProvider {
    fun key(context: Context, action: String): String = when (action) {
        Intent.ACTION_LOCKED_BOOT_COMPLETED,
        Intent.ACTION_BOOT_COMPLETED -> bootKey(context)
        Intent.ACTION_MY_PACKAGE_REPLACED -> packageKey(context)
        else -> "lifecycle:$action"
    }

    private fun bootKey(context: Context): String {
        val bootCount = runCatching {
            Settings.Global.getInt(context.contentResolver, "boot_count", -1)
        }.getOrDefault(-1)
        if (bootCount >= 0) return "boot:$bootCount"

        // Fallback only for devices where BOOT_COUNT is unavailable. Approximate boot wall time is
        // stable across the two boot broadcasts unless the wall clock is corrected between them.
        val approximateBootStart = System.currentTimeMillis() - SystemClock.elapsedRealtime()
        return "boot-fallback:${approximateBootStart / FALLBACK_BUCKET_MS}"
    }

    @Suppress("DEPRECATION")
    private fun packageKey(context: Context): String {
        val lastUpdate = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
        }.getOrDefault(0L)
        if (lastUpdate > 0L) return "package:$lastUpdate"
        // Own-package metadata should normally be readable. If it is not, prefer a bounded-time
        // fallback that may repeat harmlessly over permanently suppressing future update recovery.
        return "package-fallback:${System.currentTimeMillis() / FALLBACK_BUCKET_MS}"
    }

    private const val FALLBACK_BUCKET_MS = 5 * 60 * 1000L
}

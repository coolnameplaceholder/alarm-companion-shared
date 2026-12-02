package com.openai.alarmcompanion.ui

import com.openai.alarmcompanion.BuildConfig

/** Product security boundary for every Google-owned Calendar/Sheets operation. */
object GoogleAccountPolicy {
    const val AUTHORIZED_EMAIL = BuildConfig.INSTANCE_GOOGLE_EMAIL

    fun accepts(accountName: String?): Boolean =
        AUTHORIZED_EMAIL.isNotBlank() && accountName?.trim()?.equals(AUTHORIZED_EMAIL, ignoreCase = true) == true
}

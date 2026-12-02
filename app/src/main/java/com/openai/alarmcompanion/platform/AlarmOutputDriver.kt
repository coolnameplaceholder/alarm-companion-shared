package com.openai.alarmcompanion.platform

import com.openai.alarmcompanion.core.AlarmEventType
import com.openai.alarmcompanion.core.AlarmRecord

data class OutputStartResult(
    val success: Boolean,
    val primaryEvent: AlarmEventType,
    val detail: String? = null,
    val errorCode: String? = null,
    val errorDetail: String? = null
)

interface AlarmOutputDriver {
    fun start(record: AlarmRecord): OutputStartResult
    fun stop()
}

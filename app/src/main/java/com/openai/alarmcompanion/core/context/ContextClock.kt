package com.openai.alarmcompanion.core.context

/** Wall time seam: event ordering still uses Android's monotonic elapsed time. */
object ContextClock {
    @Volatile internal var wallSource:()->Long=System::currentTimeMillis
    fun wall():Long=wallSource()
}

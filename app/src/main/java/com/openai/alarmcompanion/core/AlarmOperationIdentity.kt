package com.openai.alarmcompanion.core

/** Stable PendingIntent identity. Revision is deliberately not part of identity; newer revisions
 * replace extras on the same alarm operation. Distinct alarm IDs remain distinct via the data URI
 * even if their Java hash codes collide. */
object AlarmOperationIdentity {
    fun requestCode(alarmId: String): Int = alarmId.hashCode() and 0x7fffffff
    fun fireDataUri(alarmId: String): String = "alarmcompanion://fire/$alarmId"
    fun showDataUri(alarmId: String): String = "alarmcompanion://show/$alarmId"
    fun dismissDataUri(alarmId: String): String = "alarmcompanion://dismiss/$alarmId"
}

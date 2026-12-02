package com.openai.alarmcompanion.core

object ExecutionHorizon{
    const val DAYS=30L
    fun shouldArmNow(fireAtEpochMs:Long,nowEpochMs:Long=System.currentTimeMillis()):Boolean=
        fireAtEpochMs<=nowEpochMs+DAYS*86_400_000L
}

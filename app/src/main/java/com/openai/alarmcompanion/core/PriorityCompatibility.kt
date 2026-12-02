package com.openai.alarmcompanion.core

/** Rolling-upgrade boundary between the former 0..3 scale and Normal/High. */
object PriorityCompatibility {
    const val MODEL = "normal_high_v1"

    fun fromRemote(value: Int?, model: String?): Int = when {
        model == MODEL -> if (value == 2) 2 else 1
        (value ?: 0) >= 2 -> 2
        else -> 1
    }

    /** Legacy production interprets 3 as its highest explicit level; 1.8 accepts it as High. */
    fun toWire(value: Int): Int = if (value >= 2) 3 else 1
}

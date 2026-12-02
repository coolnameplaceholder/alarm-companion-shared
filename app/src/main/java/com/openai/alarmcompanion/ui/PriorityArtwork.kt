package com.openai.alarmcompanion.ui

import com.openai.alarmcompanion.R
import com.openai.alarmcompanion.core.AlarmMode

/** Maps canonical priority to the supplied deterministic classic fire artwork. */
object PriorityArtwork {
    const val NO_URGENCY = 0
    const val NORMAL = 1
    const val HIGH = 2
    const val MAX = HIGH
    /** Artwork is selected from actual delivery, never from legacy importance. */
    fun urgency(mode:AlarmMode?):Int=when(mode){
        AlarmMode.LOUD,AlarmMode.URGENT->HIGH
        AlarmMode.GENTLE->NORMAL
        else->NO_URGENCY
    }
    fun normalize(level: Int): Int = when {level>=HIGH->HIGH;level==NORMAL->NORMAL;else->NO_URGENCY}
    // The supplied dark-preview derivatives include a dark square backdrop.
    // Use the original transparent artwork on every app/widget surface instead.
    @Suppress("UNUSED_PARAMETER")
    fun drawable(level: Int, dark: Boolean = false): Int = when (normalize(level)) {
        NO_URGENCY -> 0
        NORMAL -> R.drawable.ic_priority_classic_1
        // The supplied Level 3 master is deliberately used for High so the two
        // states remain distinguishable at calendar and widget sizes.
        else -> R.drawable.ic_priority_classic_3
    }
    fun description(level: Int): String = when(normalize(level)){HIGH->"High urgency";NORMAL->"Low urgency";else->"No urgency"}
}

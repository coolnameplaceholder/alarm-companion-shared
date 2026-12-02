package com.openai.alarmcompanion.ui

import android.graphics.Color

/** Shared normal-user surface metrics. Alarm execution never depends on these values. */
object ProductDesign {
    const val SPACE_XS = 4
    const val SPACE_SM = 8
    const val SPACE_MD = 12
    const val SPACE_LG = 16
    const val SPACE_XL = 24
    const val RADIUS_CONTROL = 14
    const val RADIUS_CARD = 20
    const val RADIUS_SHEET = 30
    const val TOUCH_TARGET = 48
    const val WIDE_BREAKPOINT_DP = 600f
    const val MONTH_MIN_HEIGHT_DP = 480
    const val MONTH_ITEM_HEIGHT_DP = 22
    val destructive = Color.rgb(190, 24, 93)
    val priorityColors = intArrayOf(Color.TRANSPARENT,0xff78716c.toInt(),0xfff59e0b.toInt(),0xffef4444.toInt(),0xffbe123c.toInt())
}

/** Pure sizing policy so Month uses its canvas instead of leaving a dead zone. */
object MonthLayoutPolicy {
    fun visibleItems(cellHeightPx:Float,density:Float):Int {
        // Reserve the date header and overflow label before allocating rows.
        val usable=(cellHeightPx-62f*density).coerceAtLeast(0f)
        return (usable/(ProductDesign.MONTH_ITEM_HEIGHT_DP*density)).toInt().coerceIn(0,6)
    }
}

/** Pure modal invariant: selection is valid only while its stable identity is query-visible. */
data class ItemSelection(val stableId:String?=null) {
    fun select(id:String)=ItemSelection(id)
    fun clear()=ItemSelection()
    fun reconcile(visibleIds:Set<String>)=if(stableId!=null&&stableId !in visibleIds)clear() else this
}

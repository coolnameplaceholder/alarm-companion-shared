package com.openai.alarmcompanion.ui

import com.openai.alarmcompanion.core.AlarmMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ControlCenterLogicTest {
    private val at=1_800_000_000_000L

    @Test fun stableCalendarIdentityMergesLinkedRows() {
        val alarm=ControlCenterItem("alarm:a","Fixture appointment alert",at-3_600_000,at-3_540_000,ControlItemSource.ALARM_COMPANION,
            alarmId="a",revision=2,mode=AlarmMode.URGENT,calendarEventId=42,calendarInstanceStartMs=at,calendarLeadMinutes=60)
        val calendar=ControlCenterItem("calendar:42:$at","Fixture appointment",at,at+3_600_000,ControlItemSource.CALENDAR,
            calendarEventId=42,calendarInstanceStartMs=at)
        val merged=ControlCenterLogic.merge(listOf(calendar),listOf(alarm))
        assertEquals(1,merged.size)
        assertEquals(ControlItemSource.LINKED,merged.single().source)
        assertEquals("Fixture appointment",merged.single().title)
        assertEquals(60,merged.single().calendarLeadMinutes)
    }

    @Test fun similarTitlesAndTimesNeverCreateFalseLink() {
        val alarm=ControlCenterItem("alarm:a","Synthetic title",at,at+60_000,ControlItemSource.ALARM_COMPANION,alarmId="a",mode=AlarmMode.GENTLE)
        val calendar=ControlCenterItem("calendar:7:$at","Synthetic title",at,at+60_000,ControlItemSource.CALENDAR,calendarEventId=7,calendarInstanceStartMs=at)
        val merged=ControlCenterLogic.merge(listOf(calendar),listOf(alarm))
        assertEquals(2,merged.size)
        assertFalse(merged.any{it.source==ControlItemSource.LINKED})
    }

    @Test fun noneIsVisiblePolicyButNotArmable() {
        assertEquals("Calendar only",ControlCenterLogic.policyLabel(AlarmMode.NONE))
        assertFalse(ControlCenterLogic.shouldArm(AlarmMode.NONE))
        assertTrue(ControlCenterLogic.shouldArm(AlarmMode.GENTLE))
        assertTrue(ControlCenterLogic.shouldArm(AlarmMode.URGENT))
    }

    @Test fun ordinaryViewsRequestOnlyExplicitlyLinkedCalendarIds() {
        val native=ControlCenterItem("native","Native",at,at+60_000,ControlItemSource.ALARM_COMPANION,alarmId="a")
        val linked=ControlCenterItem("linked","Linked",at,at+60_000,ControlItemSource.ALARM_COMPANION,alarmId="b",calendarEventId=42)
        assertEquals(setOf(42L),ControlCenterLogic.explicitCalendarIds(listOf(native,linked)))
        assertTrue(ControlCenterLogic.explicitCalendarIds(listOf(native)).isEmpty())
    }

    @Test fun flamesFollowActualDeliveryRatherThanLegacyPriorityMetadata(){
        assertEquals(0,PriorityArtwork.urgency(AlarmMode.VIBRATE))
        assertEquals(0,PriorityArtwork.urgency(AlarmMode.NONE))
        assertEquals(0,PriorityArtwork.urgency(AlarmMode.SILENT))
        assertEquals(1,PriorityArtwork.urgency(AlarmMode.GENTLE))
        assertEquals(2,PriorityArtwork.urgency(AlarmMode.URGENT))
        assertEquals(2,PriorityArtwork.urgency(AlarmMode.LOUD))
        val vibration=ControlCenterItem("vibration","Fixture",at,at,ControlItemSource.ALARM_COMPANION,alarmId="v",mode=AlarmMode.VIBRATE,priorityLevel=2)
        val gentle=vibration.copy(mode=AlarmMode.GENTLE,priorityLevel=1)
        assertTrue(ControlCenterLogic.visible(vibration,VisibilityFilters(priorityHigh=false,priorityNormal=false)))
        assertFalse(ControlCenterLogic.visible(gentle,VisibilityFilters(priorityNormal=false)))
    }
}

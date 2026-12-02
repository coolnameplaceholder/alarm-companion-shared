package com.openai.alarmcompanion.ui

import com.openai.alarmcompanion.core.AlarmState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ControlCenterLifecycleMergeTest {
    private fun local(revision:Long,state:AlarmState)=ControlCenterItem("alarm:a","A",1,1,ControlItemSource.ALARM_COMPANION,alarmId="a",revision=revision,alarmState=state)

    @Test fun dismissalRetainsCalendarHistoryWhileCancellationRemovesTheItem(){
        assertFalse(ControlCenterLifecyclePolicy.suppressCanonical(7,local(7,AlarmState.DISMISSED)))
        assertTrue(ControlCenterLifecyclePolicy.suppressCanonical(7,local(7,AlarmState.CANCELED)))
    }

    @Test fun newerCanonicalRevisionIsNeverSuppressedByOlderTerminalState(){
        assertFalse(ControlCenterLifecyclePolicy.suppressCanonical(8,local(7,AlarmState.DISMISSED)))
    }

    @Test fun pastCanonicalRowsCanNeverClaimSyncPending(){
        assertFalse(ControlCenterLifecyclePolicy.pending(999,8,null,false,now=1000))
        assertTrue(ControlCenterLifecyclePolicy.pending(1001,8,null,false,now=1000))
        assertFalse(ControlCenterLifecyclePolicy.pending(1001,8,local(8,AlarmState.ARMED),false,now=1000))
    }
}

package com.openai.alarmcompanion.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LifecyclePresentationTest {
    private fun event(sequence:Long,type:AlarmEventType)=AlarmEvent(sequence,"alarm",4,type,1000+sequence,null)

    @Test fun persistedWithoutAcknowledgementIsPending(){
        val value=LifecyclePresentationReducer.reduce(AlarmState.PERSISTED,4,listOf(event(1,AlarmEventType.PERSISTED)))
        assertTrue(value.pendingFor(AlarmMode.LOUD));assertFalse(value.pendingFor(AlarmMode.NONE))
    }

    @Test fun laterArmedAcknowledgementWinsOverStalePersistedRow(){
        assertFalse(LifecyclePresentationReducer.reduce(AlarmState.PERSISTED,4,listOf(event(2,AlarmEventType.ARMED),event(1,AlarmEventType.PERSISTED))).pending)
    }

    @Test fun laterDismissalClearsBothPendingAndOldSnooze(){
        val value=LifecyclePresentationReducer.reduce(AlarmState.PERSISTED,4,listOf(event(3,AlarmEventType.DISMISSED),event(2,AlarmEventType.SNOOZED),event(1,AlarmEventType.PERSISTED)))
        assertFalse(value.pending);assertFalse(value.snoozed)
    }
}

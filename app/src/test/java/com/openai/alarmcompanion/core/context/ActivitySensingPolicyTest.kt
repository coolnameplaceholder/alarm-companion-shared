package com.openai.alarmcompanion.core.context

import org.junit.Assert.*
import org.junit.Test

class ActivitySensingPolicyTest {
    @Test fun explicitExtensionChargesOnlyNewCoverageAndCannotExceedHourlyBudget() {
        val first=ActivitySensingPolicy.request(ActivitySensingState("boot"),"boot",0)
        val extended=ActivitySensingPolicy.requestManual(first,"boot",170_000)
        assertEquals(350_000L,extended.until)
        assertEquals(350_000L,extended.usedMs)
        assertEquals(extended,ActivitySensingPolicy.requestManual(extended,"boot",170_000))
        val limited=extended.copy(usedMs=600_000)
        assertEquals(limited.until,ActivitySensingPolicy.requestManual(limited,"boot",180_000).until)
        assertEquals(600_000L,ActivitySensingPolicy.requestManual(limited,"boot",180_000).usedMs)
        assertEquals(180_000L,ActivitySensingPolicy.requestManual(limited,"new_boot",0).usedMs)
    }
    @Test fun requestsAreBoundedAndRepeatedCallbacksDoNotExtendBurst(){
        val first=ActivitySensingPolicy.request(ActivitySensingState("boot"),"boot",0)
        assertEquals(180_000L,first.until)
        assertEquals(15_000L,ActivitySensingPolicy.interval(first,"boot",20_000,true))
        assertEquals(0L,ActivitySensingPolicy.interval(first,"boot",20_000,false))
        assertEquals(first,ActivitySensingPolicy.request(first,"boot",60_000))
        assertEquals(180_000L,first.until)
        assertEquals(120_000L,ActivitySensingPolicy.interval(first,"boot",180_000,true))
        val cooling=ActivitySensingPolicy.request(first,"boot",180_000)
        assertEquals(0L,cooling.until)
        assertEquals(240_000L,ActivitySensingPolicy.retryAt(cooling,180_000))
        val second=ActivitySensingPolicy.request(cooling,"boot",240_000)
        val third=ActivitySensingPolicy.request(second,"boot",480_000)
        assertEquals(540_000L,third.usedMs)
        val exhausted=ActivitySensingPolicy.request(third,"boot",720_000)
        assertEquals("gap",exhausted.reason)
        assertEquals(3_600_000L,ActivitySensingPolicy.retryAt(exhausted,720_000))
        assertEquals(120_000L,ActivitySensingPolicy.interval(exhausted,"boot",720_000,true))
        assertEquals(180_000L,ActivitySensingPolicy.request(exhausted,"new_boot",0).until)
        assertEquals(180_000L,ActivitySensingPolicy.request(exhausted,"boot",3_600_000).usedMs)
    }
}

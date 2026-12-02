package com.openai.alarmcompanion.ui

import android.app.Activity
import android.app.Application
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import com.openai.alarmcompanion.core.AlarmMode
import com.openai.alarmcompanion.core.ScheduleEntityKind
import com.openai.alarmcompanion.reconcile.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.shadows.ShadowDialog
import java.time.LocalDate
import java.time.LocalTime

/** Shared form used by the CREATE menu and prefilled calendar-grid creation. No network/device IO. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34], application=Application::class)
class CreationSubmissionTest {
    private val date=LocalDate.now().plusDays(7)
    private val time=LocalTime.of(14,30)

    @Test fun defaultOneTimeAndRecurringEventAndReminderSubmitTheDisplayedPolicy(){
        for(kind in listOf(CreationKind.EVENT,CreationKind.REMINDER)){
            for(recurring in listOf(false,true)){
                verifySubmission(kind,recurring,null,if(kind==CreationKind.EVENT)AlarmMode.NONE else AlarmMode.VIBRATE)
            }
        }
    }

    @Test fun explicitLowHighAndCalendarOnlyOverrideDefaultsForOneTimeAndRecurringItems(){
        for(kind in listOf(CreationKind.EVENT,CreationKind.REMINDER)){
            for(recurring in listOf(false,true)){
                verifySubmission(kind,recurring,1,AlarmMode.GENTLE)
                verifySubmission(kind,recurring,2,AlarmMode.URGENT)
                verifySubmission(kind,recurring,3,AlarmMode.NONE)
            }
        }
    }

    @Test fun explicitGoogleCalendarLinkRetainsIndependentVibrationReminderDefault(){
        val controller=Robolectric.buildActivity(Activity::class.java).setup()
        try{
            var submitted:CreationDraft?=null
            ScheduleCreationDialog.show(controller.get(),CreationKind.EVENT_AND_REMINDER,date,time,
                listOf(WritableCalendar(7,"Fixture calendar",GoogleAccountPolicy.AUTHORIZED_EMAIL))){submitted=it}
            val dialog=ShadowDialog.getLatestDialog()
            val views=allViews(dialog.window!!.decorView)
            assertEquals("Urgency · No urgency",views.filterIsInstance<Button>().single{it.text.startsWith("Urgency")}.text.toString())
            views.filterIsInstance<EditText>().first().setText("Fixture linked event")
            views.filterIsInstance<Button>().single{it.text=="Create ${CreationKind.EVENT_AND_REMINDER.label}"}.performClick()
            assertEquals(AlarmMode.VIBRATE,submitted!!.policy)
            assertEquals(7L,submitted!!.calendarId)
            assertEquals(0,submitted!!.leadMinutes)
            assertEquals(60,submitted!!.durationMinutes)
        }finally{controller.pause().stop().destroy()}
    }

    private fun verifySubmission(kind:CreationKind,recurring:Boolean,policyIndex:Int?,expected:AlarmMode){
        val controller=Robolectric.buildActivity(Activity::class.java).setup()
        try{
            val bridge=CapturingBridge()
            var draft:CreationDraft?=null
            ScheduleCreationDialog.show(controller.get(),kind,date,time,emptyList()){
                draft=it
                // Capture the real mutation request, then stop before canonical/local alarm state changes.
                assertTrue(ControlCenterMutations(controller.get(),bridge).createReminder(it,"fixture-request") is ControlMutationResult.Failed)
            }
            val dialog=ShadowDialog.getLatestDialog()
            val views=allViews(dialog.window!!.decorView)
            val policyButton=views.filterIsInstance<Button>().single{it.text.startsWith("Urgency")}
            assertEquals("Urgency · "+ControlCenterLogic.policyLabel(CreationFieldPolicy.defaultMode(kind)),policyButton.text.toString())
            if(policyIndex!=null){
                policyButton.performClick()
                ShadowAlertDialog.getLatestAlertDialog().listView.performItemClick(null,policyIndex,policyIndex.toLong())
            }
            assertEquals("Urgency · "+ControlCenterLogic.policyLabel(expected),policyButton.text.toString())
            if(recurring){
                views.filterIsInstance<Button>().single{it.text.startsWith("Repeats")}.performClick()
                ShadowAlertDialog.getLatestAlertDialog().listView.performItemClick(null,RecurrenceChoice.WEEKLY.ordinal,RecurrenceChoice.WEEKLY.ordinal.toLong())
            }
            views.filterIsInstance<EditText>().first().setText("Fixture ${kind.label}")
            views.filterIsInstance<Button>().single{it.text=="Create ${kind.label}"}.performClick()
            val submitted=requireNotNull(draft)
            assertEquals(date,submitted.date);assertEquals(time,submitted.time);assertEquals(expected,submitted.policy)
            assertEquals(if(kind==CreationKind.EVENT)60 else 0,submitted.durationMinutes)
            assertEquals(if(expected==AlarmMode.URGENT)2 else 1,submitted.priorityLevel)
            assertFalse(submitted.allDay)
            val entity=if(kind==CreationKind.EVENT)ScheduleEntityKind.EVENT else ScheduleEntityKind.REMINDER
            if(recurring){
                assertNull(bridge.single)
                val request=requireNotNull(bridge.series)
                assertEquals(expected,request.policy);assertEquals(entity,request.entityKind)
                assertEquals(submitted.durationMinutes,request.durationMinutes)
                assertEquals(date.toString(),request.startDate);assertEquals("14:30",request.timeLocal)
                assertEquals("weekly",request.recurrenceKind);assertEquals(listOf(date.dayOfWeek.value),request.weekdays)
                assertEquals(submitted.priorityLevel,request.priorityLevel)
            }else{
                assertNull(bridge.series)
                val request=requireNotNull(bridge.single)
                assertEquals(expected,request.policy);assertEquals(entity,request.entityKind)
                assertEquals(submitted.durationMinutes,request.durationMinutes)
                assertEquals(submitted.startEpochMs,request.fireAtEpochMs)
                assertEquals(submitted.priorityLevel,request.priorityLevel)
            }
        }finally{controller.pause().stop().destroy()}
    }

    private class CapturingBridge:BridgeTransport{
        var single:ReminderCreateRequest?=null
        var series:ReminderSeriesCreateRequest?=null
        override fun fetchDesired():List<DesiredAlarmSnapshot> = error("No fetch expected")
        override fun uploadReport(report:DeviceReportEnvelope){error("No report expected")}
        override fun createReminder(request:ReminderCreateRequest):DesiredAlarmSnapshot{single=request;error("Fixture stops before canonical commit")}
        override fun createReminderSeries(request:ReminderSeriesCreateRequest):SeriesMutationResult{series=request;error("Fixture stops before canonical commit")}
    }
    private fun allViews(view:View):List<View> = listOf(view)+(if(view is ViewGroup)(0 until view.childCount).flatMap{allViews(view.getChildAt(it))}else emptyList())
}

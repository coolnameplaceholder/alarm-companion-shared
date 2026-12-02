package com.openai.alarmcompanion.ui

import android.app.Application
import android.content.*
import android.database.Cursor
import android.database.MatrixCursor
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.provider.CalendarContract
import com.openai.alarmcompanion.reconcile.MutationScope
import org.junit.Assert.*
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34],application=Application::class)
class CalendarCreationNotificationTest {
    private lateinit var provider:DefaultReminderProvider
    private lateinit var editor:CalendarEditor
    private val request=CalendarCreationRequest(7,"Fixture event",1_900_000_000_000,1_900_003_600_000,"America/New_York")

    @Before fun setup(){
        val context=RuntimeEnvironment.getApplication()
        provider=DefaultReminderProvider()
        provider.attachInfo(context,android.content.pm.ProviderInfo().apply{authority=CalendarContract.AUTHORITY})
        ShadowContentResolver.registerProviderInternal(CalendarContract.AUTHORITY,provider)
        editor=CalendarEditor(context)
    }

    @After fun closeProvider(){provider.close()}

    @Test fun newOneTimeAndRecurringEventsRemoveOnlyTheirOwnProviderDefaults(){
        val existing=provider.seedExisting()
        for(rule in listOf(null,"FREQ=WEEKLY;BYDAY=MO")){
            val result=editor.create(request.copy(rrule=rule))
            assertTrue(result.error,result.success)
            val id=requireNotNull(result.newEventId)
            assertEquals(0,provider.reminderCount(id))
            assertEquals(0,provider.eventValue(id,CalendarContract.Events.HAS_ALARM).toInt())
            assertEquals(1,provider.reminderCount(existing))
            assertEquals(1,provider.eventValue(existing,CalendarContract.Events.HAS_ALARM).toInt())
        }
        assertEquals(2,provider.batchCalls)
        assertEquals(listOf(0,0),provider.explicitHasAlarm)
    }

    @Test fun failedReminderSuppressionRollsBackNewEventAndPreservesExistingSettings(){
        val existing=provider.seedExisting()
        provider.failReminderDelete=true
        val result=editor.create(request)
        assertFalse(result.success);assertNull(result.newEventId)
        assertEquals(1,provider.eventCount())
        assertEquals(1,provider.reminderCount(existing))
        assertEquals(1,provider.eventValue(existing,CalendarContract.Events.HAS_ALARM).toInt())
    }

    @Test fun reschedulingExistingEventDoesNotClearItsReminder(){
        val existing=provider.seedExisting()
        val item=ControlCenterItem("fixture",request.title,request.startEpochMs,request.endEpochMs,ControlItemSource.CALENDAR,calendarEventId=existing)
        val result=editor.reschedule(item,request.startEpochMs+60_000,MutationScope.THIS_OCCURRENCE)
        assertTrue(result.error,result.success)
        assertEquals(0,provider.batchCalls)
        assertEquals(0,provider.reminderDeleteCalls)
        assertEquals(1,provider.reminderCount(existing))
        assertEquals(1,provider.eventValue(existing,CalendarContract.Events.HAS_ALARM).toInt())
    }

    /** Models a transactional calendar provider that injects a reminder during event insertion. */
    private class DefaultReminderProvider:ContentProvider(){
        private lateinit var db:SQLiteDatabase
        var batchCalls=0;var reminderDeleteCalls=0;var failReminderDelete=false
        val explicitHasAlarm=mutableListOf<Int>()
        fun close(){db.close()}
        override fun onCreate():Boolean{
            db=SQLiteDatabase.create(null)
            db.execSQL("CREATE TABLE events (_id INTEGER PRIMARY KEY AUTOINCREMENT, _sync_id TEXT, calendar_id INTEGER, title TEXT, dtstart INTEGER, dtend INTEGER, eventTimezone TEXT, rrule TEXT, duration TEXT, allDay INTEGER, description TEXT, eventLocation TEXT, hasAlarm INTEGER)")
            db.execSQL("CREATE TABLE reminders (_id INTEGER PRIMARY KEY AUTOINCREMENT, event_id INTEGER, minutes INTEGER, method INTEGER)")
            return true
        }
        fun seedExisting():Long=ContentUris.parseId(insert(CalendarContract.Events.CONTENT_URI,ContentValues().apply{
            put(CalendarContract.Events.CALENDAR_ID,7);put(CalendarContract.Events.TITLE,"Existing fixture");put(CalendarContract.Events.DTSTART,1_900_000_000_000)
            put(CalendarContract.Events.DTEND,1_900_003_600_000);put(CalendarContract.Events.EVENT_TIMEZONE,"America/New_York");put(CalendarContract.Events.ALL_DAY,0);put(CalendarContract.Events.HAS_ALARM,1)
        }))
        fun reminderCount(id:Long)=db.rawQuery("SELECT COUNT(*) FROM reminders WHERE event_id=?",arrayOf(id.toString())).use{it.moveToFirst();it.getInt(0)}
        fun eventCount()=db.rawQuery("SELECT COUNT(*) FROM events",null).use{it.moveToFirst();it.getInt(0)}
        fun eventValue(id:Long,column:String)=db.rawQuery("SELECT $column FROM events WHERE _id=?",arrayOf(id.toString())).use{it.moveToFirst();it.getString(0)}
        override fun applyBatch(operations:ArrayList<ContentProviderOperation>):Array<ContentProviderResult>{
            batchCalls++;db.beginTransaction()
            return try{super.applyBatch(operations).also{db.setTransactionSuccessful()}}finally{db.endTransaction()}
        }
        override fun insert(uri:Uri,values:ContentValues?):Uri{
            require(uri==CalendarContract.Events.CONTENT_URI)
            val input=requireNotNull(values)
            if(db.inTransaction())explicitHasAlarm.add(input.getAsInteger(CalendarContract.Events.HAS_ALARM))
            val id=db.insertOrThrow("events",null,input)
            db.insertOrThrow("reminders",null,ContentValues().apply{put(CalendarContract.Reminders.EVENT_ID,id);put(CalendarContract.Reminders.MINUTES,10);put(CalendarContract.Reminders.METHOD,CalendarContract.Reminders.METHOD_ALERT)})
            return ContentUris.withAppendedId(uri,id)
        }
        override fun delete(uri:Uri,selection:String?,selectionArgs:Array<out String>?):Int{
            require(uri==CalendarContract.Reminders.CONTENT_URI)
            reminderDeleteCalls++
            if(failReminderDelete)throw OperationApplicationException("fixture_reminder_delete_failed")
            require(selection=="${CalendarContract.Reminders.EVENT_ID}=?")
            return db.delete("reminders",selection,selectionArgs)
        }
        override fun query(uri:Uri,projection:Array<out String>?,selection:String?,selectionArgs:Array<out String>?,sortOrder:String?):Cursor{
            if(uri.pathSegments.first()=="calendars")return MatrixCursor(arrayOf(CalendarContract.Calendars.ACCOUNT_NAME)).apply{addRow(arrayOf(GoogleAccountPolicy.AUTHORIZED_EMAIL))}
            return db.query("events",projection,"_id=?",arrayOf(ContentUris.parseId(uri).toString()),null,null,sortOrder)
        }
        override fun update(uri:Uri,values:ContentValues?,selection:String?,selectionArgs:Array<out String>?):Int =
            db.update("events",values,"_id=?",arrayOf(ContentUris.parseId(uri).toString()))
        override fun getType(uri:Uri):String?=null
    }
}

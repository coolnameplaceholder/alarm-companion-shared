package com.openai.alarmcompanion.ui

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.pm.PackageManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import com.openai.alarmcompanion.platform.ActiveAlarmControls
import com.openai.alarmcompanion.core.AlarmAssistanceHistory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.DatePicker
import android.widget.LinearLayout
import android.widget.NumberPicker
import android.widget.ScrollView
import android.widget.TextView
import android.widget.TimePicker
import android.widget.Toast
import com.openai.alarmcompanion.ServiceLocator
import com.openai.alarmcompanion.core.AlarmRecord
import com.openai.alarmcompanion.platform.AlarmIntentFactory
import com.openai.alarmcompanion.platform.AlarmService
import com.openai.alarmcompanion.reconcile.RescheduleRequest
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class AlarmActivity : Activity() {
    private val io=Executors.newFixedThreadPool(2)
    private val handler=Handler(Looper.getMainLooper())
    private lateinit var preferences:AlarmActionPreferences
    private lateinit var record:AlarmRecord
    private lateinit var alarmId:String
    private var revision:Long=-1
    private lateinit var clock:TextView
    private lateinit var scheduleSummary:TextView
    private lateinit var snoozeOne:Button
    private lateinit var snoozeTwo:Button
    private lateinit var moveOne:Button
    private lateinit var moveTwo:Button
    private lateinit var chooseTime:Button
    private var settings=AlarmActionSettings()
    private var scheduleContext:ScheduleContextResult?=null
    private lateinit var actionStatus:TextView
    private var controlsReceiverRegistered=false
    private val controlsReceiver=object:BroadcastReceiver(){
        override fun onReceive(context:Context?,intent:Intent?){
            refreshActiveSession()
            if(intent?.getStringExtra(AlarmIntentFactory.EXTRA_ALARM_ID)==alarmId &&
                intent.getLongExtra(AlarmIntentFactory.EXTRA_REVISION,-1)==revision){
                intent.getStringExtra(AlarmService.EXTRA_CONTROL_ERROR)?.let{actionStatus.text=it}
            }
        }
    }
    private val rescheduling=AtomicBoolean(false)
    private var pendingRequestId:String?=null
    private var pendingCandidateKey:String?=null
    private val clockTick=object:Runnable{override fun run(){clock.text=DateTimeFormatter.ofPattern("h:mm:ss a",Locale.US).format(java.time.ZonedDateTime.now());handler.postDelayed(this,1000)}}

    override fun onCreate(savedInstanceState:Bundle?){
        super.onCreate(savedInstanceState)
        if(Build.VERSION.SDK_INT>=27){setShowWhenLocked(true);setTurnScreenOn(true)}else{@Suppress("DEPRECATION") window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)}
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        alarmId=intent.getStringExtra(AlarmIntentFactory.EXTRA_ALARM_ID)?:run{finish();return}
        revision=intent.getLongExtra(AlarmIntentFactory.EXTRA_REVISION,-1)
        record=ActiveAlarmControls.find(this,alarmId,revision)?:run{finish();return}
        preferences=AlarmActionPreferences(this);settings=preferences.load()
        setContentView(buildScreen());handler.post(clockTick);loadScheduleContext()
    }

    private fun buildScreen():View{
        val content=column().apply{setPadding(dp(24),dp(26),dp(24),dp(30));setBackgroundColor(Color.rgb(8,13,24))}
        content.addView(text("FIRING",13,Color.rgb(251,113,133),true).apply{gravity=Gravity.CENTER;background=rounded(Color.rgb(74,24,38),99);setPadding(dp(16),dp(8),dp(16),dp(8))},centerParams())
        content.addView(text(record.label,34,Color.WHITE,true).apply{gravity=Gravity.CENTER;maxLines=3;setPadding(0,dp(18),0,0)})
        clock=text("",28,Color.rgb(226,232,240),true).apply{gravity=Gravity.CENTER;setPadding(0,dp(10),0,0)};content.addView(clock)
        val zone=alarmZone();val scheduled=Instant.ofEpochMilli(record.fireAtEpochMs).atZone(zone).format(DateTimeFormatter.ofPattern("EEE, MMM d · h:mm a z",Locale.US))
        content.addView(text("Scheduled $scheduled",14,Color.rgb(148,163,184),false).apply{gravity=Gravity.CENTER;setPadding(0,dp(2),0,dp(24))})

        // These controls remain above optional schedule/context work and scrollable on small screens.
        val deferrals=runCatching{AlarmAssistanceHistory.deferralCount(ServiceLocator.store(this).listEvents(alarmId,1000))}.getOrDefault(0)
        content.addView(ChatGptAssistance.createButton(this,deferrals,record),LinearLayout.LayoutParams(-1,-2).apply{bottomMargin=dp(10)})
        content.addView(actionButton("Copy reminder context",Color.rgb(30,41,59)).apply{
            minHeight=dp(48);textSize=13f
            setOnClickListener{ChatGptAssistance.copyReminderContext(this@AlarmActivity,record)}
        })
        content.addView(actionButton("Dismiss",Color.rgb(127,29,29)).apply{
            contentDescription="Dismiss ringing reminder"
            setOnClickListener{sendControl("Stopping…"){AlarmService.dismiss(this@AlarmActivity,alarmId,revision)}}
        })
        actionStatus=text("",13,Color.rgb(251,191,36),false);content.addView(actionStatus)
        content.addView(section("SNOOZE"))
        val snoozeRow=LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER}
        snoozeOne=actionButton("",Color.rgb(30,64,175));snoozeTwo=actionButton("",Color.rgb(30,64,175));configureSnooze(snoozeOne,1);configureSnooze(snoozeTwo,2)
        snoozeRow.addView(snoozeOne,weighted());snoozeRow.addView(space(dp(12)));snoozeRow.addView(snoozeTwo,weighted());content.addView(snoozeRow)
        content.addView(actionButton("Other snooze…",Color.rgb(30,41,59)).apply{setOnClickListener{editSnooze(null)}})

        content.addView(section("MOVE TO").apply{setPadding(0,dp(24),0,dp(8))})
        scheduleSummary=text("Loading live Calendar + Alarm Companion schedule…",13,Color.rgb(148,163,184),false).apply{setPadding(dp(4),0,dp(4),dp(8))};content.addView(scheduleSummary)
        moveOne=actionButton("",Color.rgb(6,95,70));moveTwo=actionButton("",Color.rgb(6,95,70));chooseTime=actionButton("Choose date/time…",Color.rgb(30,41,59))
        configureMove(moveOne,1);configureMove(moveTwo,2);chooseTime.setOnClickListener{showAgendaPicker()}
        content.addView(moveOne);content.addView(moveTwo);content.addView(chooseTime)
        content.addView(text("Snooze works offline on this phone. Move to needs sync and confirms when the new time is armed.",12,Color.rgb(148,163,184),false).apply{setPadding(dp(4),dp(4),dp(4),dp(22))})
        return ScrollView(this).apply{isFillViewport=true;addView(content)}
    }

    private fun configureSnooze(button:Button,index:Int){
        val minutes=settings.snoozeMinutes(index)
        button.text="SNOOZE\n$minutes MIN"
        button.setOnClickListener{it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);sendControl("Snoozing…"){AlarmService.snooze(this,alarmId,revision,minutes)}}
        button.setOnLongClickListener{editSnooze(index);true}
    }

    private fun editSnooze(index:Int?){
        val picker=NumberPicker(this).apply{minValue=1;maxValue=1440;value=index?.let(settings::snoozeMinutes)?:10;wrapSelectorWheel=false}
        AlertDialog.Builder(this).setTitle(if(index==null)"Other snooze" else "Snooze preset $index").setView(picker)
            .setNegativeButton("Cancel",null).setPositiveButton(if(index==null)"Snooze" else "Save"){_,_->
                if(index==null){sendControl("Snoozing…"){AlarmService.snooze(this,alarmId,revision,picker.value)}}
                else{preferences.saveSnooze(index,picker.value);settings=preferences.load();configureSnooze(if(index==1)snoozeOne else snoozeTwo,index)}
            }.show()
    }

    private fun configureMove(button:Button,index:Int){
        val preset=if(index==1)settings.moveOne else settings.moveTwo;val candidate=RescheduleTime.fromPreset(preset,alarmZone())
        button.text="${RescheduleTime.presetLabel(preset)}\n${scheduleContext?.let{ScheduleContextLogic.warning(it,candidate.instant.toEpochMilli())}?:"Checking schedule…"}"
        button.setOnClickListener{startReschedule(candidate)};button.setOnLongClickListener{editMove(index);true}
    }

    private fun editMove(index:Int){
        val preset=if(index==1)settings.moveOne else settings.moveTwo
        val days=NumberPicker(this).apply{minValue=1;maxValue=365;value=preset.dayOffset;wrapSelectorWheel=false}
        val time=TimePicker(this).apply{setIs24HourView(false);hour=preset.hour24;minute=preset.minute}
        val body=column().apply{setPadding(dp(24),0,dp(24),0);addView(TextView(this@AlarmActivity).apply{text="Days forward";textSize=14f});addView(days);addView(time)}
        AlertDialog.Builder(this).setTitle("Move preset $index").setView(body).setNegativeButton("Cancel",null).setPositiveButton("Save"){_,_->
            preferences.saveMove(index,ReschedulePreset(days.value,time.hour,time.minute));settings=preferences.load();configureMove(if(index==1)moveOne else moveTwo,index);updateScheduleSummary()
        }.show()
    }

    private fun loadScheduleContext(){
        val now=System.currentTimeMillis();io.execute{
            val result=ScheduleContextLoader(this).load(now-2*60*60_000,now+60L*86_400_000)
            runOnUiThread{if(!isFinishing){scheduleContext=result;configureMove(moveOne,1);configureMove(moveTwo,2);updateScheduleSummary()}}
        }
    }

    private fun updateScheduleSummary(){
        val result=scheduleContext?:return
        val candidates=listOf(RescheduleTime.fromPreset(settings.moveOne,alarmZone()),RescheduleTime.fromPreset(settings.moveTwo,alarmZone()))
        val relevant=candidates.flatMap{ScheduleContextLogic.nearby(result.items,it.instant.toEpochMilli())}.distinctBy{it.id}.take(5)
        val availability=buildList {
            if(!result.calendarAvailable)add(if(checkSelfPermission(Manifest.permission.READ_CALENDAR)!=PackageManager.PERMISSION_GRANTED)"Calendar access unavailable · tap to grant" else "Calendar unavailable · tap to retry")
            if(!result.alarmCompanionAvailable)add("Alarm Companion schedule unavailable · tap to retry")
        }
        scheduleSummary.text=(availability+if(relevant.isEmpty())listOf("Available schedule loaded in ${result.latencyMs} ms · no nearby items") else relevant.map{"${sourceMark(it)} ${formatItem(it)}"}).joinToString("\n")
        scheduleSummary.setOnClickListener(if(availability.isEmpty())null else View.OnClickListener{
            if(checkSelfPermission(Manifest.permission.READ_CALENDAR)!=PackageManager.PERMISSION_GRANTED)requestPermissions(arrayOf(Manifest.permission.READ_CALENDAR),REQUEST_CALENDAR)
            else{scheduleSummary.text="Retrying schedule…";loadScheduleContext()}
        })
    }

    private fun showAgendaPicker(){
        val zone=alarmZone();val initial=RescheduleTime.fromPreset(settings.moveOne,zone);val datePicker=DatePicker(this);val timePicker=TimePicker(this).apply{setIs24HourView(false)}
        val agenda=TextView(this).apply{textSize=13f;setTextColor(Color.rgb(30,41,59));setPadding(dp(8),dp(12),dp(8),dp(12))}
        datePicker.minDate=System.currentTimeMillis();datePicker.maxDate=System.currentTimeMillis()+60L*86_400_000
        datePicker.updateDate(initial.localDate.year,initial.localDate.monthValue-1,initial.localDate.dayOfMonth);timePicker.hour=initial.localTime.hour;timePicker.minute=initial.localTime.minute
        fun candidate()=RescheduleTime.fromLocal(LocalDate.of(datePicker.year,datePicker.month+1,datePicker.dayOfMonth),LocalTime.of(timePicker.hour,timePicker.minute),zone)
        fun refresh(){val c=candidate();val dayItems=scheduleContext?.items?.filter{Instant.ofEpochMilli(it.startEpochMs).atZone(zone).toLocalDate()==c.localDate}.orEmpty();agenda.text=buildString{
            append("PROPOSED  ");append(c.localTime.format(DateTimeFormatter.ofPattern("h:mm a",Locale.US)));append("\n\n")
            if(scheduleContext==null)append("Loading schedule…") else {
                if(scheduleContext?.calendarAvailable!=true||scheduleContext?.alarmCompanionAvailable!=true)append("Some schedule sources are unavailable — selection still allowed\n\n")
                if(dayItems.isEmpty())append("No available schedule items on this day") else dayItems.take(12).forEach{append(sourceMark(it));append(' ');append(formatItem(it));append('\n')}
            }
        }}
        datePicker.setOnDateChangedListener{_,_,_,_->refresh()};timePicker.setOnTimeChangedListener{_,_,_->refresh()};refresh()
        val body=column().apply{setPadding(dp(12),0,dp(12),0);addView(datePicker);addView(timePicker);addView(agenda)}
        val dialog=AlertDialog.Builder(this).setTitle("Choose a new date and time").setView(ScrollView(this).apply{addView(body)}).setNegativeButton("Cancel",null).setPositiveButton("Reschedule",null).create()
        dialog.setOnShowListener{dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener{startReschedule(candidate(),dialog)}};dialog.show()
    }

    private fun startReschedule(candidate:RescheduleCandidate,dialog:AlertDialog?=null){
        if(!candidate.instant.isAfter(Instant.now().plusSeconds(5))){Toast.makeText(this,"Choose a future time",Toast.LENGTH_LONG).show();return}
        if(!rescheduling.compareAndSet(false,true))return
        val key="${candidate.localDateText}|${candidate.localTimeText}|${candidate.timezone.id}"
        if(pendingCandidateKey!=key){pendingCandidateKey=key;pendingRequestId=UUID.randomUUID().toString()}
        setRescheduleEnabled(false);scheduleSummary.text="Rescheduling… committing canonical state and exact-arming this phone"
        io.execute{
            val engine=SafeRescheduler.from(this)
            val outcome=engine?.reschedule(RescheduleRequest(pendingRequestId!!,alarmId,candidate.localDateText,candidate.localTimeText,candidate.timezone.id),revision)
                ?:SafeRescheduleResult.Failed("Phone is not paired",false)
            runOnUiThread{
                rescheduling.set(false)
                when(outcome){
                    is SafeRescheduleResult.Armed->{dialog?.dismiss();AlarmService.finishRescheduled(this,alarmId,revision,outcome.desired.revision);Toast.makeText(this,"Rescheduled and armed",Toast.LENGTH_SHORT).show()}
                    is SafeRescheduleResult.Deferred->{dialog?.dismiss();AlarmService.finishRescheduled(this,alarmId,revision,outcome.desired.revision);Toast.makeText(this,"Rescheduled · exact alarm will arm inside 30 days",Toast.LENGTH_LONG).show()}
                    is SafeRescheduleResult.CalendarOnly->{setRescheduleEnabled(true);scheduleSummary.text="The saved item has no alarm. Current alarm controls remain available."}
                    is SafeRescheduleResult.Failed->{setRescheduleEnabled(true);scheduleSummary.text=if(outcome.serverCommitted)"The server accepted the change. This phone has yet to confirm the new time. Check the schedule before making another change." else "New time unconfirmed. Check the schedule when sync returns. Snooze is available while this alarm is ringing."}
                }
            }
        }
    }

    private fun setRescheduleEnabled(enabled:Boolean){moveOne.isEnabled=enabled;moveTwo.isEnabled=enabled;chooseTime.isEnabled=enabled}
    private fun alarmZone()=runCatching{ZoneId.of(record.displayTimezone)}.getOrDefault(ZoneId.systemDefault())
    private fun formatItem(item:ScheduleItem):String{val start=Instant.ofEpochMilli(item.startEpochMs).atZone(alarmZone());return "${start.format(DateTimeFormatter.ofPattern("EEE h:mm a",Locale.US))} — ${item.title}"}
    private fun sourceMark(item:ScheduleItem)=if(item.source==ScheduleSource.CALENDAR)"CAL" else "ALARM"
    private fun column()=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL}
    private fun text(value:String,size:Int,color:Int,bold:Boolean)=TextView(this).apply{text=value;textSize=size.toFloat();setTextColor(color);if(bold)setTypeface(typeface,Typeface.BOLD)}
    private fun section(value:String)=text(value,12,Color.rgb(148,163,184),true).apply{setPadding(dp(4),0,0,dp(8))}
    private fun actionButton(value:String,color:Int)=Button(this).apply{text=value;textSize=16f;setTextColor(Color.WHITE);isAllCaps=false;minHeight=dp(64);background=rounded(color,18);setPadding(dp(12),dp(10),dp(12),dp(10));layoutParams=LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,LinearLayout.LayoutParams.WRAP_CONTENT).apply{setMargins(0,0,0,dp(10))}}
    private fun rounded(color:Int,radius:Int)=GradientDrawable().apply{shape=GradientDrawable.RECTANGLE;setColor(color);cornerRadius=dp(radius).toFloat()}
    private fun weighted()=LinearLayout.LayoutParams(0,LinearLayout.LayoutParams.WRAP_CONTENT,1f)
    private fun centerParams()=LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT,LinearLayout.LayoutParams.WRAP_CONTENT).apply{gravity=Gravity.CENTER_HORIZONTAL}
    private fun space(width:Int)=View(this).apply{layoutParams=LinearLayout.LayoutParams(width,1)}
    private fun dp(value:Int)=(value*resources.displayMetrics.density).toInt()

    private fun sendControl(message:String,action:()->Unit){
        actionStatus.text=message
        runCatching(action).onFailure{actionStatus.text="Couldn’t stop this reminder. Open Alarm Companion and tap Stop ringing."}
    }

    private fun refreshActiveSession(){
        if(!::record.isInitialized||isFinishing)return
        if(ActiveAlarmControls.find(this,alarmId,revision)==null)finish()
        else if(ActiveAlarmControls.dismissalPending)actionStatus.text="A dismissal could not be saved. Open Alarm Companion and tap Stop ringing to retry."
    }

    override fun onResume(){
        super.onResume()
        if(!::record.isInitialized)return
        val filter=IntentFilter(ActiveAlarmControls.ACTION_CHANGED)
        androidx.core.content.ContextCompat.registerReceiver(this,controlsReceiver,filter,
            androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
        controlsReceiverRegistered=true
        refreshActiveSession()
    }

    override fun onPause(){
        if(controlsReceiverRegistered){unregisterReceiver(controlsReceiver);controlsReceiverRegistered=false}
        super.onPause()
    }

    override fun onDestroy(){handler.removeCallbacks(clockTick);io.shutdownNow();super.onDestroy()}
    override fun onRequestPermissionsResult(requestCode:Int,permissions:Array<out String>,grantResults:IntArray){
        super.onRequestPermissionsResult(requestCode,permissions,grantResults)
        if(requestCode==REQUEST_CALENDAR){scheduleSummary.text="Refreshing schedule…";loadScheduleContext()}
    }
    companion object{
        const val ACTION_SHOW="com.openai.alarmcompanion.action.SHOW_ALARM"
        private const val REQUEST_CALENDAR=41
    }
}

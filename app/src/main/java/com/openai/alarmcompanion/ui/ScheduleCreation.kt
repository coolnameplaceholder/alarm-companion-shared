package com.openai.alarmcompanion.ui

import android.app.Activity
import android.app.Dialog
import android.app.AlertDialog
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.NumberPicker
import android.widget.ScrollView
import android.widget.TextView
import com.openai.alarmcompanion.core.AlarmMode
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

enum class CreationKind(val label:String){EVENT("Event"),REMINDER("Reminder"),EVENT_AND_REMINDER("Google Calendar + Reminder")}
object CreationFieldPolicy{
    fun defaultMode(kind:CreationKind)=if(kind==CreationKind.EVENT)AlarmMode.NONE else AlarmMode.VIBRATE
    fun showsDuration(kind:CreationKind)=kind!=CreationKind.REMINDER
    fun showsAlertDelivery(kind:CreationKind)=true
    fun normalizedDuration(kind:CreationKind,minutes:Int)=if(kind==CreationKind.REMINDER)0 else minutes
}
enum class RecurrenceChoice(val label:String,val wire:String){
    NONE("Does not repeat","none"),DAILY("Daily","daily"),WEEKDAYS("Weekdays","weekdays"),WEEKLY("Weekly on selected days","weekly"),
    EVERY_N_WEEKS("Every N weeks","every_n_weeks"),MONTHLY("Monthly","monthly"),EVERY_N_MONTHS("Every N months","every_n_months"),YEARLY("Yearly","yearly")
}

data class CreationDraft(
    val kind:CreationKind,val title:String,val date:LocalDate,val time:LocalTime,val durationMinutes:Int,val allDay:Boolean,
    val recurrence:RecurrenceChoice,val interval:Int,val weekdays:List<Int>,val endDate:LocalDate?,val policy:AlarmMode,
    val leadMinutes:Int,val timezone:String,val calendarId:Long?,val notes:String?,val location:String?,val priorityLevel:Int=1
){
    // CalendarProvider represents all-day boundaries as UTC midnight regardless
    // of the device timezone.
    val startEpochMs:Long get()=if(allDay)date.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli() else date.atTime(time).atZone(ZoneId.of(timezone)).toInstant().toEpochMilli()
    val endEpochMs:Long get()=if(allDay)date.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli() else startEpochMs+durationMinutes*60_000L
    fun rrule():String?{
        if(recurrence==RecurrenceChoice.NONE)return null
        val days=arrayOf("MO","TU","WE","TH","FR","SA","SU")
        val base=when(recurrence){
            RecurrenceChoice.DAILY->"FREQ=DAILY"
            RecurrenceChoice.WEEKDAYS->"FREQ=WEEKLY;BYDAY=MO,TU,WE,TH,FR"
            RecurrenceChoice.WEEKLY->"FREQ=WEEKLY;BYDAY="+weekdays.joinToString(","){days[it-1]}
            RecurrenceChoice.EVERY_N_WEEKS->"FREQ=WEEKLY;INTERVAL=$interval;BYDAY="+weekdays.joinToString(","){days[it-1]}
            RecurrenceChoice.MONTHLY->"FREQ=MONTHLY;BYMONTHDAY=${date.dayOfMonth}"
            RecurrenceChoice.EVERY_N_MONTHS->"FREQ=MONTHLY;INTERVAL=$interval;BYMONTHDAY=${date.dayOfMonth}"
            RecurrenceChoice.YEARLY->"FREQ=YEARLY;BYMONTH=${date.monthValue};BYMONTHDAY=${date.dayOfMonth}"
            RecurrenceChoice.NONE->return null
        }
        return endDate?.let{"$base;UNTIL=${it.format(DateTimeFormatter.BASIC_ISO_DATE)}T235959Z"}?:base
    }
}

object ScheduleCreationDialog{
    private val recurrenceValues=RecurrenceChoice.entries.toTypedArray();private val policies=arrayOf(AlarmMode.VIBRATE,AlarmMode.GENTLE,AlarmMode.URGENT,AlarmMode.NONE)
    fun show(activity:Activity,kind:CreationKind,prefillDate:LocalDate,prefillTime:LocalTime,calendars:List<WritableCalendar>,onSubmit:(CreationDraft)->Unit){
        val zone=ZoneId.systemDefault();val body=LinearLayout(activity).apply{orientation=LinearLayout.VERTICAL;setPadding(dp(activity,18),0,dp(activity,18),dp(activity,18))}
        val title=EditText(activity).apply{hint=if(kind==CreationKind.EVENT)"Event title" else "Reminder title";maxLines=2};body.addView(title)
        var chosenDate=prefillDate.coerceIn(LocalDate.now(),CalendarWindows.maximumDate());var chosenTime=prefillTime
        val dateButton=Button(activity).apply{text="Date · ${chosenDate.format(DateTimeFormatter.ofPattern("EEE, MMM d, yyyy"))}";isAllCaps=false};body.addView(dateButton)
        dateButton.setOnClickListener{DatePickerDialog(activity,{_,year,month,day->chosenDate=LocalDate.of(year,month+1,day);dateButton.text="Date · ${chosenDate.format(DateTimeFormatter.ofPattern("EEE, MMM d, yyyy"))}"},chosenDate.year,chosenDate.monthValue-1,chosenDate.dayOfMonth).apply{
            datePicker.firstDayOfWeek=java.util.Calendar.SUNDAY;datePicker.minDate=LocalDate.now().atStartOfDay(zone).toInstant().toEpochMilli();datePicker.maxDate=CalendarWindows.maximumDate().plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        }.show()}
        val timeButton=Button(activity).apply{text="Time · ${chosenTime.format(DateTimeFormatter.ofPattern("h:mm a"))}";isAllCaps=false};body.addView(timeButton)
        timeButton.setOnClickListener{TimePickerDialog(activity,{_,hour,minute->chosenTime=LocalTime.of(hour,minute);timeButton.text="Time · ${chosenTime.format(DateTimeFormatter.ofPattern("h:mm a"))}"},chosenTime.hour,chosenTime.minute,false).show()}
        val durations=intArrayOf(15,30,45,60,90,120,180,240);var durationIndex=3
        val duration=Button(activity).apply{text="Duration · 1 hour";isAllCaps=false}
        // A Reminder is a point in time: it has no duration control or picker state.
        if(CreationFieldPolicy.showsDuration(kind)){
            body.addView(duration)
            duration.setOnClickListener{AlertDialog.Builder(activity).setTitle("Event duration").setSingleChoiceItems(durations.map{"$it minutes"}.toTypedArray(),durationIndex){dialog,which->durationIndex=which;duration.text="Duration · ${durations[which]} minutes";dialog.dismiss()}.setNegativeButton("Cancel",null).show()}
        }
        val allDay=CheckBox(activity).apply{text="All day";visibility=if(kind==CreationKind.REMINDER)View.GONE else View.VISIBLE};body.addView(allDay)
        allDay.setOnCheckedChangeListener{_,checked->timeButton.visibility=if(checked)View.GONE else View.VISIBLE;duration.visibility=if(checked||kind==CreationKind.REMINDER)View.GONE else View.VISIBLE}
        var recurrence=RecurrenceChoice.NONE;val recurrenceButton=Button(activity).apply{text="Repeats · ${recurrence.label}";isAllCaps=false};body.addView(recurrenceButton)
        val interval=NumberPicker(activity).apply{minValue=1;maxValue=52;value=2;visibility=View.GONE};body.addView(interval)
        val selectedDays=booleanArrayOf(false,false,false,false,false,false,false).apply{this[prefillDate.dayOfWeek.value-1]=true}
        val daysButton=Button(activity).apply{text="Repeat days · ${prefillDate.dayOfWeek.name.lowercase().replaceFirstChar(Char::uppercase)}";isAllCaps=false;visibility=View.GONE};body.addView(daysButton)
        val hasEnd=CheckBox(activity).apply{text="End recurrence on…";visibility=View.GONE};body.addView(hasEnd)
        var chosenEnd=prefillDate.plusYears(1);val endDateButton=Button(activity).apply{text="Ends · ${chosenEnd.format(DateTimeFormatter.ofPattern("MMM d, yyyy"))}";isAllCaps=false;visibility=View.GONE};body.addView(endDateButton)
        endDateButton.setOnClickListener{DatePickerDialog(activity,{_,year,month,day->chosenEnd=LocalDate.of(year,month+1,day);endDateButton.text="Ends · ${chosenEnd.format(DateTimeFormatter.ofPattern("MMM d, yyyy"))}"},chosenEnd.year,chosenEnd.monthValue-1,chosenEnd.dayOfMonth).apply{
            datePicker.firstDayOfWeek=java.util.Calendar.SUNDAY;datePicker.minDate=chosenDate.atStartOfDay(zone).toInstant().toEpochMilli();datePicker.maxDate=CalendarWindows.maximumDate().plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        }.show()}
        fun refreshRecurrence(){recurrenceButton.text="Repeats · ${recurrence.label}";interval.visibility=if(recurrence in setOf(RecurrenceChoice.EVERY_N_WEEKS,RecurrenceChoice.EVERY_N_MONTHS))View.VISIBLE else View.GONE;daysButton.visibility=if(recurrence in setOf(RecurrenceChoice.WEEKLY,RecurrenceChoice.EVERY_N_WEEKS))View.VISIBLE else View.GONE;hasEnd.visibility=if(recurrence==RecurrenceChoice.NONE)View.GONE else View.VISIBLE;endDateButton.visibility=if(hasEnd.visibility==View.VISIBLE&&hasEnd.isChecked)View.VISIBLE else View.GONE}
        recurrenceButton.setOnClickListener{AlertDialog.Builder(activity).setTitle("Recurrence").setItems(recurrenceValues.map{it.label}.toTypedArray()){_,which->recurrence=recurrenceValues[which];refreshRecurrence()}.show()}
        daysButton.setOnClickListener{AlertDialog.Builder(activity).setTitle("Repeat on").setMultiChoiceItems(arrayOf("Monday","Tuesday","Wednesday","Thursday","Friday","Saturday","Sunday"),selectedDays){_,which,checked->selectedDays[which]=checked}.setPositiveButton("Done"){_,_->daysButton.text="Repeat days · "+selectedDays.indices.filter{selectedDays[it]}.joinToString(", "){arrayOf("Mon","Tue","Wed","Thu","Fri","Sat","Sun")[it]}}.show()}
        hasEnd.setOnCheckedChangeListener{_,_->refreshRecurrence()}
        var policy=CreationFieldPolicy.defaultMode(kind);val policyButton=Button(activity).apply{text="Urgency · "+ControlCenterLogic.policyLabel(policy);isAllCaps=false};body.addView(policyButton)
        policyButton.setOnClickListener{AlertDialog.Builder(activity).setTitle("Urgency").setItems(arrayOf("No urgency","Low","High","Calendar only")){_,which->policy=policies[which];policyButton.text="Urgency · "+ControlCenterLogic.policyLabel(policy)}.show()}
        val leads=intArrayOf(0,10,30,60);var lead=0;val leadButton=Button(activity).apply{text="Reminder · At event time";isAllCaps=false;visibility=if(kind==CreationKind.EVENT_AND_REMINDER)View.VISIBLE else View.GONE};body.addView(leadButton)
        fun updateLead(){leadButton.text="Reminder · "+if(lead==0)"At event time" else "$lead minutes before"}
        leadButton.setOnClickListener{AlertDialog.Builder(activity).setTitle("Reminder time").setItems(arrayOf("At event time","10 minutes before","30 minutes before","1 hour before","Custom…")){_,which->
            if(which<leads.size){lead=leads[which];updateLead()}else{
                val picker=NumberPicker(activity).apply{minValue=0;maxValue=24*60;value=lead;wrapSelectorWheel=false}
                AlertDialog.Builder(activity).setTitle("Minutes before event").setView(picker).setNegativeButton("Cancel",null).setPositiveButton("Use"){_,_->lead=picker.value;updateLead()}.show()
            }
        }.show()}
        var calendar=calendars.firstOrNull();val calendarButton=Button(activity).apply{text="Calendar · ${calendar?.name?:"Google synchronization unavailable because the authorized account could not be verified."}";isAllCaps=false;visibility=if(kind==CreationKind.EVENT_AND_REMINDER)View.VISIBLE else View.GONE;isEnabled=calendars.isNotEmpty()};body.addView(calendarButton)
        calendarButton.setOnClickListener{AlertDialog.Builder(activity).setTitle("Calendar").setItems(calendars.map{"${it.name} · ${it.accountName}"}.toTypedArray()){_,which->calendar=calendars[which];calendarButton.text="Calendar · ${calendar?.name}"}.show()}
        val notes=EditText(activity).apply{hint="Notes (optional)"};val location=EditText(activity).apply{hint="Location (optional)";visibility=if(kind==CreationKind.REMINDER)View.GONE else View.VISIBLE};body.addView(notes);body.addView(location)
        val night=activity.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK==android.content.res.Configuration.UI_MODE_NIGHT_YES
        val foreground=if(night)Color.rgb(241,245,249) else Color.rgb(15,23,42)
        val surface=if(night)Color.rgb(30,41,59) else Color.rgb(241,245,249)
        body.children().forEach{view->
            if(view is Button){view.textSize=15f;view.isAllCaps=false;view.minHeight=dp(activity,52);view.gravity=android.view.Gravity.CENTER_VERTICAL;view.setPadding(dp(activity,14),dp(activity,8),dp(activity,14),dp(activity,8));view.setTextColor(foreground);view.background=GradientDrawable().apply{setColor(surface);cornerRadius=dp(activity,ProductDesign.RADIUS_CONTROL).toFloat()};view.layoutParams=LinearLayout.LayoutParams(-1,-2).apply{topMargin=dp(activity,6);bottomMargin=dp(activity,2)}}
            if(view is EditText){view.setTextColor(foreground);view.textSize=16f;view.setPadding(dp(activity,12),dp(activity,14),dp(activity,12),dp(activity,14));view.minHeight=dp(activity,52)}
        }
        title.textSize=22f
        val scroller=ScrollView(activity).apply{isVerticalScrollBarEnabled=false;addView(body)}
        body.setPadding(dp(activity,24),dp(activity,24),dp(activity,24),dp(activity,20))
        body.background=GradientDrawable().apply{setColor(if(night)Color.rgb(15,23,42) else Color.WHITE);cornerRadius=dp(activity,ProductDesign.RADIUS_SHEET).toFloat()}
        body.addView(TextView(activity).apply{text="Create ${kind.label}";textSize=24f;setTextColor(foreground);setTypeface(typeface,android.graphics.Typeface.BOLD);setPadding(0,0,0,dp(activity,16))},0)
        val dialog=Dialog(activity).apply{setContentView(scroller);window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))}
        val create=Button(activity).apply{text="Create ${kind.label}";isAllCaps=false;textSize=16f;setTextColor(Color.WHITE);background=GradientDrawable().apply{setColor(Color.rgb(15,118,110));cornerRadius=dp(activity,14).toFloat()}}
        body.addView(create,LinearLayout.LayoutParams(-1,dp(activity,52)).apply{topMargin=dp(activity,18)})
        body.addView(Button(activity).apply{text="Cancel";isAllCaps=false;setTextColor(foreground);background=ColorDrawable(Color.TRANSPARENT);setOnClickListener{dialog.dismiss()}},LinearLayout.LayoutParams(-1,dp(activity,48)))
        create.setOnClickListener{
            val valueTitle=title.text.toString().trim();if(valueTitle.isBlank()){title.error="Title is required";return@setOnClickListener}
            if(kind==CreationKind.EVENT_AND_REMINDER&&calendar==null){calendarButton.error="A writable calendar is required";return@setOnClickListener}
            val recurrenceEnd=if(hasEnd.isChecked)chosenEnd else null;if(recurrenceEnd!=null&&recurrenceEnd<chosenDate){endDateButton.error="End date must not precede start";return@setOnClickListener}
            val weekdays=selectedDays.indices.filter{selectedDays[it]}.map{it+1};if(recurrence in setOf(RecurrenceChoice.WEEKLY,RecurrenceChoice.EVERY_N_WEEKS)&&weekdays.isEmpty()){daysButton.error="Choose at least one day";return@setOnClickListener}
                val isReminder=kind==CreationKind.REMINDER;onSubmit(CreationDraft(kind,valueTitle,chosenDate,chosenTime,CreationFieldPolicy.normalizedDuration(kind,durations[durationIndex]),if(isReminder)false else allDay.isChecked,recurrence,interval.value,weekdays,recurrenceEnd,policy,lead,zone.id,calendar?.id,notes.text.toString(),location.text.toString(),if(policy==AlarmMode.URGENT)2 else 1));dialog.dismiss()
        }
        dialog.show()
        val wide=activity.resources.configuration.screenWidthDp>=ProductDesign.WIDE_BREAKPOINT_DP
        dialog.window?.apply{setGravity(if(wide)android.view.Gravity.END or android.view.Gravity.CENTER_VERTICAL else android.view.Gravity.BOTTOM);setLayout(if(wide)dp(activity,520) else -1,-2);setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)}
    }
    private fun caption(activity:Activity,value:String)=TextView(activity).apply{text=value;textSize=13f;setTextColor(Color.DKGRAY)}
    private fun LinearLayout.children(): List<View> = (0 until childCount).map { getChildAt(it) }
    private fun dp(activity:Activity,value:Int)=(value*activity.resources.displayMetrics.density).toInt()
}

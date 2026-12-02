package com.openai.alarmcompanion.ui

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.DatePickerDialog
import android.app.Dialog
import android.app.TimePickerDialog
import android.content.Intent
import android.content.IntentFilter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.SystemClock
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.DatePicker
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.openai.alarmcompanion.R
import com.openai.alarmcompanion.ServiceLocator
import com.openai.alarmcompanion.core.AlarmMode
import com.openai.alarmcompanion.core.ScheduleEntityKind
import com.openai.alarmcompanion.reconcile.MutationScope
import com.openai.alarmcompanion.reconcile.ReconcileTrigger
import com.openai.alarmcompanion.reconcile.ReconciliationRuntime
import com.openai.alarmcompanion.reconcile.RescheduleRequest
import com.openai.alarmcompanion.widget.AlarmWidgetUpdater
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import org.json.JSONObject

/** Normal user destination. Developer/setup controls live in [DiagnosticsActivity]. */
class MainActivity:Activity(){
    private val io=Executors.newFixedThreadPool(2)
    private lateinit var agenda:LinearLayout
    private lateinit var content:LinearLayout
    private lateinit var freshness:TextView
    private lateinit var ringingControls:RingingAlarmPanel
    private lateinit var period:TextView
    private lateinit var calendarContext:LinearLayout
    private var calendarContextKey:String?=null
    private lateinit var todayButton:Button
    private lateinit var filterButton:ImageButton
    private lateinit var loader:ControlCenterLoader
    private lateinit var mutations:ControlCenterMutations
    private var snapshot=ControlCenterSnapshot(emptyList(),false,false,true)
    private var requestedItem:String?=null
    private var viewMode=ControlViewMode.DAILY
    private var selectedDate=LocalDate.now()
    private var focusedDay=false
    private lateinit var filterPreferences:VisibilityFilterPreferences
    private lateinit var appearancePreferences:CalendarAppearancePreferences
    private var filters=VisibilityFilters()
    private var selection=ItemSelection()
    private var itemDialog:Dialog?=null
    private var scopeDialog:Dialog?=null
    private var confirmationDialog:Dialog?=null
    private var actionFeedback:TextView?=null
    private var pendingAction:Button?=null
    private var lastWideLayout:Boolean?=null
    private var focusWeekTodayOnNextRender=false
    private var centerWeekOnCurrentTime=false
    private var centerDailyOnNextRender=false
    private var agendaScroll:ScrollView?=null
    private var renderedWindow:CalendarWindow?=null
    private var linkedWeekLayout:LinkedWeekLayout?=null
    private var dailyCalendarView:DailyCalendarView?=null
    private var monthCalendarView:MonthCalendarView?=null
    private var pendingDragCompletion:((Boolean)->Unit)?=null
    private var calendarRefreshDeferred=false
    private var pendingWideLayout:Boolean?=null
    private val calendarDragBusy:Boolean get()=pendingDragCompletion!=null||linkedWeekLayout?.dragBusy==true||dailyCalendarView?.gestureOwner==CalendarGestureOwner.EVENT_DRAG
    private var visibleAgendaDate:LocalDate?=null
    private data class AgendaPosition(val key:Any?,val date:LocalDate,val offset:Int=0)
    private var pendingAgendaPosition:AgendaPosition?=null
    private var detailItemId:String?=null
    private var detailMinute:Int?=null
    private var refreshGeneration=0
    private var timeReceiverRegistered=false
    private val timeReceiver=object:BroadcastReceiver(){override fun onReceive(context:Context?,intent:Intent?){
        if(intent?.action==com.openai.alarmcompanion.platform.ActiveAlarmControls.ACTION_CHANGED){
            if(::ringingControls.isInitialized)ringingControls.refresh()
        }else if(::agenda.isInitialized&&!isFinishing&&!isDestroyed&&!calendarDragBusy){renderCurrentLocal();refreshAsync()}
    }}
    @Volatile private var destroyedForRefresh=false

    override fun onCreate(savedInstanceState:Bundle?){
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null && intent.action == Intent.ACTION_MAIN) {
            val setup = PhoneSetupProgress(this)
            if (setup.shouldOpenOnLaunch { PhoneSetupChecks.hasSavedPairing(this) }) {
                setup.begin()
                startActivity(PhoneSetupActivity.launchIntent(this))
                finish()
                return
            }
        }
        loader=ControlCenterLoader(this);mutations=ControlCenterMutations(this);filterPreferences=VisibilityFilterPreferences(this);appearancePreferences=CalendarAppearancePreferences(this);filters=filterPreferences.load()
        savedInstanceState?.let{viewMode=runCatching{ControlViewMode.valueOf(it.getString("view_mode")?:"")}.getOrDefault(ControlViewMode.DAILY);selectedDate=runCatching{LocalDate.parse(it.getString("selected_date"))}.getOrDefault(LocalDate.now());focusedDay=it.getBoolean("focused_day");detailItemId=it.getString("detail_item");detailMinute=it.getInt("detail_minute",-1).takeIf{v->v>=0};lastWideLayout=it.getBoolean("wide_layout")}
        requestedItem=savedInstanceState?.getString("open_item")?:intent.getStringExtra(EXTRA_ITEM_ID)
        setContentView(buildScreen());renderCurrentLocal();openRequested(snapshot);refreshAsync()
    }

    override fun onNewIntent(intent:Intent){
        super.onNewIntent(intent);setIntent(intent);requestedItem=intent.getStringExtra(EXTRA_ITEM_ID)
        openRequested(snapshot);if(requestedItem!=null)refreshAsync()
    }

    override fun onResume(){
        super.onResume()
        if(isFinishing)return
        if(::ringingControls.isInitialized)ringingControls.refresh()
        runCatching {
            com.openai.alarmcompanion.platform.context.ContextSensorRegistry.reconcile(this)
            com.openai.alarmcompanion.platform.context.ContextConfirmationService.startForUser(this)
        }
        if(!timeReceiverRegistered){
            val filter=IntentFilter().apply{addAction(Intent.ACTION_DATE_CHANGED);addAction(Intent.ACTION_TIME_CHANGED);addAction(Intent.ACTION_TIMEZONE_CHANGED);addAction(com.openai.alarmcompanion.platform.ActiveAlarmControls.ACTION_CHANGED)}
            androidx.core.content.ContextCompat.registerReceiver(this,timeReceiver,filter,
                androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
            timeReceiverRegistered=true
        }
        if(::agenda.isInitialized){
            if(calendarDragBusy)calendarRefreshDeferred=true else renderCurrentLocal()
            refreshAsync()
            retryCalendarRepairs()
            ReconciliationRuntime.requestAsync(this,ReconcileTrigger.APP_RESUME){result->
                CalendarDiagnostics.record(this,CalendarDiagnosticEvent.RECONCILIATION,if(result.isSuccess)CalendarDiagnosticResult.OK else CalendarDiagnosticResult.FAILED)
                runOnUiThread{
                if(UiLifecycleGuards.canScheduleRefresh(destroyedForRefresh,isFinishing,isDestroyed,io.isShutdown))refreshAsync()
            }}
        }
    }

    override fun onPause(){
        if(timeReceiverRegistered){unregisterReceiver(timeReceiver);timeReceiverRegistered=false}
        super.onPause()
    }

    private fun buildScreen():View=buildScreen(currentWideLayout())

    private fun buildScreen(wide:Boolean):View{
        retireCalendarViews()
        // Default only on first wide launch or an actual narrow→wide transition.
        // Rebuilding an already-wide screen must respect intentional navigation.
        if(wide&&lastWideLayout!=true){
            if(viewMode==ControlViewMode.AGENDA)visibleAgendaDate?.let{selectedDate=it}
            viewMode=ControlViewMode.WEEK;pendingAgendaPosition=null
        }
        lastWideLayout=wide
        window.statusBarColor=backgroundColor;window.navigationBarColor=backgroundColor
        window.decorView.systemUiVisibility=if(darkMode)0 else View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        val edge=if(wide)dp(8) else dp(4)
        val main=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;setBackgroundColor(backgroundColor);setPadding(edge,edge,edge,edge)}
        val top=LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL}
        period=label("",if(wide)17 else 15,primaryColor,true).apply{gravity=Gravity.CENTER_VERTICAL;maxLines=2;ellipsize=android.text.TextUtils.TruncateAt.END;isClickable=true;isFocusable=true;contentDescription="Choose date";setPadding(dp(4),0,dp(4),0)
            setOnClickListener{if(isFoldedCalendar())toggleCalendarLayer() else showJump()}
            setOnLongClickListener{if(isFoldedCalendar())linkedWeekLayout?.showAppearance() else showJump();true}}
        top.addView(period,LinearLayout.LayoutParams(0,dp(48),1f).apply{marginEnd=dp(4)})
        todayButton=smallButton("Today"){goToday()}.apply{contentDescription="Go to today";setOnLongClickListener{showJump();true}}
        top.addView(todayButton)
        filterButton=iconButton(R.drawable.ic_ui_filter,"Filters"){showFilters()};top.addView(filterButton)
        if(wide)top.addView(viewNavigation(compact=true),LinearLayout.LayoutParams(-2,dp(44)).apply{marginStart=dp(4);marginEnd=dp(4)})
        top.addView(iconButton(R.drawable.ic_ui_search,"Search schedule"){showSearch()})
        top.addView(iconButton(R.drawable.ic_ui_more,"More options"){anchor->showCalendarOverflow(anchor)})
        main.addView(top)
        calendarContext=LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;visibility=if(wide)View.GONE else View.VISIBLE;tag="calendar-date-context"}
        main.addView(calendarContext,LinearLayout.LayoutParams(-1,dp(40)))
        // Refresh is background work, not a row in the calendar layout. Only
        // actionable errors get an overlay; its appearance cannot move the grid.
        freshness=label("",13,mutedColor,false).apply{visibility=View.GONE;setPadding(dp(16),dp(12),dp(16),dp(12));background=round(surfaceColor,ProductDesign.RADIUS_CARD);accessibilityLiveRegion=View.ACCESSIBILITY_LIVE_REGION_POLITE;setOnClickListener{refreshAsync()}}
        agenda=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL};content=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL};main.addView(content,LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,0,1f))
        ringingControls=RingingAlarmPanel(this).apply{refresh()}
        val root=FrameLayout(this).apply{
            addView(main,FrameLayout.LayoutParams(-1,-1))
            addView(freshness,FrameLayout.LayoutParams(-1,-2,Gravity.BOTTOM).apply{setMargins(dp(16),0,dp(16),dp(12))})
            addView(ringingControls,FrameLayout.LayoutParams(-1,-2,Gravity.BOTTOM).apply{setMargins(dp(12),0,dp(12),dp(12))})
        }
        // Samsung fold/unfold and freeform resize can change bounds without a full
        // Activity recreation. Rebuild only when the adaptive breakpoint changes;
        // selected date, view, filters, and persisted Week viewport remain owned above.
        root.addOnLayoutChangeListener{view,left,_,right,_,oldLeft,_,oldRight,_ ->
            if(right-left==oldRight-oldLeft||right<=left)return@addOnLayoutChangeListener
            val actualWide=(right-left)/resources.displayMetrics.density>=ProductDesign.WIDE_BREAKPOINT_DP
            if(lastWideLayout!=actualWide)view.post{if(!isDestroyed&&lastWideLayout!=actualWide){
                CalendarDiagnostics.record(this,CalendarDiagnosticEvent.WINDOW_RESIZED,CalendarDiagnosticResult.OK)
                if(calendarDragBusy)pendingWideLayout=actualWide
                else {setContentView(buildScreen(actualWide));renderCurrentLocal();refreshAsync()}
            }}
        }
        return root
    }

    private fun viewNavigation(compact:Boolean)=LinearLayout(this).apply{
        orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER;background=round(buttonColor,ProductDesign.RADIUS_CONTROL);setPadding(dp(2),dp(2),dp(2),dp(2))
        val icons=mapOf(ControlViewMode.AGENDA to R.drawable.ic_ui_agenda,ControlViewMode.DAILY to android.R.drawable.ic_menu_today,ControlViewMode.WEEK to R.drawable.ic_ui_week,ControlViewMode.MONTH to R.drawable.ic_ui_month)
        ControlViewMode.entries.forEach{mode->
            val selected=mode==viewMode;val button=navigationDestination(mode,icons.getValue(mode),selected,compact)
            addView(button,LinearLayout.LayoutParams(if(compact)dp(42) else 0,LinearLayout.LayoutParams.MATCH_PARENT,if(compact)0f else 1f))
        }
    }

    private fun refreshAsync(){
        if(!UiLifecycleGuards.canScheduleRefresh(destroyedForRefresh,isFinishing,isDestroyed,io.isShutdown))return
        val window=currentWindow();val generation=++refreshGeneration
        try{
            io.execute{
                val next=loader.refreshed(System.currentTimeMillis(),window.fetchFrom,window.fetchTo)
                runOnUiThread{if(!destroyedForRefresh&&!isDestroyed&&generation==refreshGeneration&&window==currentWindow()){renderRefresh(next);openRequested(next)}
                    else CalendarDiagnostics.record(this,CalendarDiagnosticEvent.REFRESH_SUPERSEDED,CalendarDiagnosticResult.OK)}
            }
        }catch(_:RejectedExecutionException){
            // A reconciliation callback can race Activity destruction during a
            // fold/display handoff. The replacement Activity owns the refresh.
        }
    }

    private fun showCalendarOverflow(anchor:View){
        if(calendarDragBusy)return
        android.widget.PopupMenu(this,anchor).apply{
            menu.add("Add Event / Reminder").setIcon(R.drawable.ic_ui_add)
            menu.add("Calendar").setIcon(R.drawable.ic_ui_week)
            menu.add("Agenda").setIcon(R.drawable.ic_ui_agenda)
            menu.add("Month").setIcon(R.drawable.ic_ui_month)
            menu.add("Jump to date")
            menu.add("Activity & Stats")
            menu.add("Waiting for context")
            menu.add("Open phone Clock")
            menu.add("Media pause timers")
            menu.add("Settings").setIcon(R.drawable.ic_ui_settings)
            setOnMenuItemClickListener{item->
                when(item.title.toString()){
                    "Add Event / Reminder"->showCreateMenu()
                    "Calendar"->selectView(ControlViewMode.WEEK)
                    "Agenda"->selectView(ControlViewMode.AGENDA)
                    "Month"->selectView(ControlViewMode.MONTH)
                    "Jump to date"->showJump()
                    "Activity & Stats"->startActivity(Intent(this@MainActivity,ActivityStatsActivity::class.java))
                    "Waiting for context"->startActivity(Intent(this@MainActivity,ContextPlansActivity::class.java))
                    "Open phone Clock" -> try {
                        startActivity(Intent(android.provider.AlarmClock.ACTION_SHOW_ALARMS))
                    } catch (_: android.content.ActivityNotFoundException) {
                        Toast.makeText(this@MainActivity, "Open your Clock app to set a phone-only alarm.", Toast.LENGTH_LONG).show()
                    } catch (_: SecurityException) {
                        Toast.makeText(this@MainActivity, "Open your Clock app to set a phone-only alarm.", Toast.LENGTH_LONG).show()
                    }
                    "Media pause timers"->startActivity(Intent(this@MainActivity,ScheduledActionsActivity::class.java))
                    "Settings"->startActivity(Intent(this@MainActivity,SettingsActivity::class.java))
                }
                true
            }
            show()
        }
    }

    private fun refreshFeedback(next:ControlCenterSnapshot){
        filterButton.isSelected=filters.active;filterButton.contentDescription=if(filters.active)"Filters active" else "Filters"
        filterButton.imageTintList=ColorStateList.valueOf(if(filters.active)accentColor else primaryColor)
        filterButton.background=round(if(filters.active)accentColor.withAlpha(35) else buttonColor,ProductDesign.RADIUS_CONTROL)
        freshness.text=if(next.error!=null)"Couldn't refresh. Showing saved schedule · Retry" else ""
        freshness.visibility=if(next.error!=null)View.VISIBLE else View.GONE
    }

    private fun renderRefresh(next:ControlCenterSnapshot){
        // A refresh must not replace the view or its immutable drag origin
        // while a finger or the canonical move handshake owns the proposal.
        if(calendarDragBusy){calendarRefreshDeferred=true;CalendarDiagnostics.record(this,CalendarDiagnosticEvent.REFRESH_DEFERRED,CalendarDiagnosticResult.OK);return}
        // Preserve the actual view/gesture/scroll instance on unchanged refreshes.
        if(renderedWindow==currentWindow()&&content.childCount>0){
            if(snapshot.items==next.items){snapshot=next;refreshFeedback(next);return}
            if(viewMode==ControlViewMode.WEEK||viewMode==ControlViewMode.DAILY||viewMode==ControlViewMode.MONTH){
                val window=currentWindow();val visible=next.items.filter{it.startEpochMs>=window.visibleFrom&&it.startEpochMs<window.visibleTo&&ControlCenterLogic.visible(it,filters)}
                when(viewMode){ControlViewMode.WEEK->linkedWeekLayout?.items=visible;ControlViewMode.DAILY->{linkedWeekLayout?.items=visible;dailyCalendarView?.items=visible};ControlViewMode.MONTH->monthCalendarView?.items=visible;else->Unit}
                snapshot=next;refreshFeedback(next)
                if(selection.reconcile(visible.map{it.stableId}.toSet())!=selection)dismissMutationSurfaces()
                return
            }
        }
        render(next)
    }

    private fun render(next:ControlCenterSnapshot){
        val window=currentWindow()
        val agendaPosition=if(viewMode==ControlViewMode.AGENDA)pendingAgendaPosition
            ?:if(renderedWindow==window)captureAgendaPosition()?:AgendaPosition(null,selectedDate)
            else AgendaPosition(null,selectedDate) else null
        // Detaching saves the old viewport and emits its focus callback. Revoke
        // ownership first so that obsolete view cannot undo explicit navigation.
        retireCalendarViews()
        snapshot=next;content.removeAllViews();agendaScroll=null;renderedWindow=window;val visible=next.items.filter{it.startEpochMs>=window.visibleFrom&&it.startEpochMs<window.visibleTo}.filter{ControlCenterLogic.visible(it,filters)}
        if(detailItemId!=null&&visible.none{it.stableId==detailItemId})detailItemId=null
        val reconciled=selection.reconcile(visible.map{it.stableId}.toSet());if(reconciled!=selection){selection=reconciled;dismissMutationSurfaces()}
        // Agenda scrolling and Week's persisted day offset can move the viewport
        // away from today without changing selectedDate. Keep this shared action
        // available in every view instead of guessing from stale selection.
        updatePeriodContext();todayButton.visibility=View.VISIBLE
        refreshFeedback(next)
        when(viewMode){ControlViewMode.AGENDA->renderAgenda(visible,next.items.isNotEmpty());ControlViewMode.DAILY->renderDaily(visible);ControlViewMode.WEEK->renderWeek(visible);ControlViewMode.MONTH->renderMonth(visible)}
        if(agendaPosition!=null)restoreAgendaPosition(agendaPosition,next.updating)
    }

    private fun retireCalendarViews(){linkedWeekLayout=null;dailyCalendarView=null;monthCalendarView=null}

    private fun captureAgendaPosition():AgendaPosition?{
        val scroll=agendaScroll?:return null
        val row=(0 until agenda.childCount).map{agenda.getChildAt(it)}.firstOrNull{it.bottom>scroll.scrollY&&it.tag!=null}?:return null
        return AgendaPosition(row.tag,visibleAgendaDate?:selectedDate,row.top-scroll.scrollY)
    }

    private fun restoreAgendaPosition(position:AgendaPosition,updating:Boolean){
        val scroll=agendaScroll?:return;val rows=agenda
        pendingAgendaPosition=position
        // Row heights change when remote data, filters or text wrapping change.
        // Restore an item/day + pixel offset, never the old absolute scrollY.
        rows.addOnLayoutChangeListener(object:View.OnLayoutChangeListener{
            override fun onLayoutChange(v:View,l:Int,t:Int,r:Int,b:Int,ol:Int,ot:Int,or:Int,ob:Int){
                rows.removeOnLayoutChangeListener(this)
                if(agendaScroll!==scroll)return
                val children=(0 until rows.childCount).map(rows::getChildAt)
                val exact=position.key?.let{key->children.firstOrNull{it.tag==key}}
                val destination=exact?:children.firstOrNull{(it.tag as? LocalDate)?.let{date->!date.isBefore(position.date)}==true}
                scroll.scrollTo(0,if(destination!=null)destination.top-(if(exact!=null)position.offset else 0) else rows.height)
                updateVisibleAgendaDate()
                if(position.key!=null||!updating)pendingAgendaPosition=null
            }
        })
    }

    private fun updateVisibleAgendaDate(){
        val y=agendaScroll?.scrollY?:return
        val date=(0 until agenda.childCount).map{agenda.getChildAt(it)}.lastOrNull{it.top<=y+dp(48)&&it.tag is LocalDate}?.tag as? LocalDate
        if(visibleAgendaDate!=date){visibleAgendaDate=date;updatePeriodContext()}
    }

    private fun pageAgenda(direction:Int){
        if(viewMode!=ControlViewMode.AGENDA||focusedDay||calendarDragBusy||direction==0)return
        val next=selectedDate.plusDays(direction*CalendarWindows.AGENDA_PAGE_DAYS)
            .coerceIn(LocalDate.now().minusYears(1),CalendarWindows.maximumDate())
        if(next==selectedDate)return
        pendingAgendaPosition=captureAgendaPosition()?:AgendaPosition(null,visibleAgendaDate?:selectedDate)
        selectedDate=next
        // Keep the overlapping rows on screen while the adjacent bounded range
        // loads. No alarm state changes and no whole-history download.
        render(snapshot.copy(updating=true));refreshAsync()
    }

    private fun renderAgenda(items:List<ControlCenterItem>,unfilteredExists:Boolean){
        agenda=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL}
        val scroller=object:ScrollView(this){
            private var downX=0f
            private var downY=0f
            private var horizontalSwipe=false
            private var pageDirection=0
            private var pointerDown=false

            private fun pageAtEdge(){
                if(pointerDown||pageDirection==0||agendaScroll!==this)return
                val direction=pageDirection
                if((direction<0&&scrollY<=dp(24))||(direction>0&&!canScrollVertically(1))){
                    pageDirection=0
                    post{if(agendaScroll===this)pageAgenda(direction)}
                }
            }
            override fun onScrollChanged(l:Int,t:Int,oldl:Int,oldt:Int){super.onScrollChanged(l,t,oldl,oldt);pageAtEdge()}

            override fun dispatchTouchEvent(event:MotionEvent):Boolean{
                val dx=event.rawX-downX;val dy=event.rawY-downY
                when(event.actionMasked){
                    MotionEvent.ACTION_DOWN->{downX=event.rawX;downY=event.rawY;horizontalSwipe=false;pointerDown=true;pageDirection=0;pendingAgendaPosition=null}
                    MotionEvent.ACTION_MOVE->{
                        if(dx < -dp(12) && kotlin.math.abs(dx)>kotlin.math.abs(dy)*1.25f)horizontalSwipe=true
                        if(horizontalSwipe)translationX=dx.coerceIn(-width*.18f,0f)
                    }
                    MotionEvent.ACTION_UP->{
                        pointerDown=false
                        val accepted=horizontalSwipe && dx < -dp(96) && kotlin.math.abs(dx)>kotlin.math.abs(dy)*1.25f
                        horizontalSwipe=false
                        if(accepted){
                            val cancel=MotionEvent.obtain(event).apply{action=MotionEvent.ACTION_CANCEL}
                            super.dispatchTouchEvent(cancel);cancel.recycle()
                            animate().translationX(-width*.22f).alpha(.82f).setDuration(110).withEndAction{
                                translationX=0f;alpha=1f;selectView(ControlViewMode.WEEK)
                            }.start()
                            return true
                        }
                        animate().translationX(0f).alpha(1f).setDuration(120).start()
                        if(kotlin.math.abs(dy)>dp(24)&&kotlin.math.abs(dy)>kotlin.math.abs(dx)*1.25f){
                            pageDirection=if(dy>0)-1 else 1;post{pageAtEdge()}
                        }
                    }
                    MotionEvent.ACTION_CANCEL->{pointerDown=false;pageDirection=0;horizontalSwipe=false;animate().translationX(0f).alpha(1f).setDuration(120).start()}
                }
                return super.dispatchTouchEvent(event)
            }
        }.apply{isFillViewport=true;isVerticalScrollBarEnabled=false;addView(agenda)}
        agendaScroll=scroller
        scroller.setOnScrollChangeListener{_,_,_,_,_->
            if(agendaScroll!==scroller)return@setOnScrollChangeListener
            updateVisibleAgendaDate()
        }
        content.addView(scroller,LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,0,1f))
        if(items.isEmpty()){
            agenda.addView(label(if(filters.active&&unfilteredExists)"Some items are hidden by filters" else "Nothing scheduled",18,mutedColor,false).apply{setPadding(dp(8),dp(40),dp(8),dp(12));gravity=Gravity.CENTER})
            if(filters.active&&unfilteredExists)agenda.addView(actionButton("Show all"){filters=VisibilityFilters();filterPreferences.showAll();render(snapshot)}.apply{layoutParams=LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,dp(52)).apply{setMargins(dp(24),0,dp(24),dp(24))}})
            return
        }
        var day=""
        items.forEach { item ->
            val itemDay=ControlCenterLogic.dayLabel(item.startEpochMs)
            if(itemDay!=day){day=itemDay;agenda.addView(label(day,14,accentColor,true).apply{tag=Instant.ofEpochMilli(item.startEpochMs).atZone(ZoneId.systemDefault()).toLocalDate();setPadding(dp(4),dp(24),0,dp(12))})}
            agenda.addView(card(item).apply{tag=item.stableId})
        }
    }

    private fun selectView(mode:ControlViewMode){
        if(calendarDragBusy)return
        if(viewMode==mode)return
        if(isFoldedCalendar()&&mode in setOf(ControlViewMode.DAILY,ControlViewMode.WEEK)){
            linkedWeekLayout?.let{layout->if(layout.selectedDate!=selectedDate){
                layout.weekStart=selectedDate.with(java.time.temporal.TemporalAdjusters.previousOrSame(java.time.DayOfWeek.SUNDAY))
                layout.selectedDate=selectedDate
            }}
            linkedWeekLayout?.setDailyInteraction(mode==ControlViewMode.DAILY)
            viewMode=mode;updatePeriodContext();return
        }
        if(viewMode==ControlViewMode.AGENDA)visibleAgendaDate?.let{selectedDate=it}
        pendingAgendaPosition=null;visibleAgendaDate=null
        dismissMutationSurfaces();detailItemId=null
        CalendarDiagnostics.record(this,CalendarDiagnosticEvent.UI_STATE,CalendarDiagnosticResult.OK)
        if(mode==ControlViewMode.WEEK)focusWeekTodayOnNextRender=true
        viewMode=mode
        if(mode!=ControlViewMode.AGENDA)focusedDay=false
        setContentView(buildScreen());renderCurrentLocal();refreshAsync()
    }

    private fun swipeView(direction:Int){
        val target=when(viewMode){
            ControlViewMode.AGENDA->if(direction>0)ControlViewMode.WEEK else null
            ControlViewMode.DAILY->null
            ControlViewMode.WEEK->if(direction>0)ControlViewMode.MONTH else ControlViewMode.AGENDA
            ControlViewMode.MONTH->if(direction<0)ControlViewMode.WEEK else null
        }
        target?.let(::selectView)
    }

    private fun renderWeek(items:List<ControlCenterItem>){
        val layout=LinkedWeekLayout(this).apply{
            wideLayoutOverride=currentWideLayout()
            onAppearanceChanged={
                this@MainActivity.linkedWeekLayout?.refreshAppearance()
                this@MainActivity.dailyCalendarView?.let{applyDailyAppearance(it)}
            }
            weekStart=this@MainActivity.selectedDate.with(java.time.temporal.TemporalAdjusters.previousOrSame(java.time.DayOfWeek.SUNDAY))
            this.selectedDate=this@MainActivity.selectedDate;this.items=items;palette=appearancePreferences.palette()
            setDailyInteraction(viewMode==ControlViewMode.DAILY)
            onInteractionChanged={active->
                if(this@MainActivity.linkedWeekLayout===this&&isFoldedCalendar()){viewMode=if(active)ControlViewMode.DAILY else ControlViewMode.WEEK;updatePeriodContext();CalendarDiagnostics.record(this@MainActivity,if(active)CalendarDiagnosticEvent.DAILY_CONTROL else CalendarDiagnosticEvent.WEEK_CONTROL,CalendarDiagnosticResult.OK)}
            }
            onItem={showItem(it)};onEmpty={date,time->showCreateMenu(date,time)}
            onMove={item,date,time->pendingDragCompletion={accepted->finishMove(accepted)};moveCalendarItem(item,date,time)}
            onFocusDate={date->
                if(this@MainActivity.linkedWeekLayout===this){
                    this@MainActivity.selectedDate=date;detailItemId=null;detailMinute=null
                    updatePeriodContext()
                }
            }
            onWeekChange={date->handleWeekChange(date)}
            onDayNavigate={finishLinkedDayNavigation()}
            onDragCancelled={refreshAfterCancelledDrag()}
        }
        linkedWeekLayout=layout
        focusWeekTodayOnNextRender=false
        val centerNow=centerWeekOnCurrentTime||centerDailyOnNextRender;centerWeekOnCurrentTime=false;centerDailyOnNextRender=false
        layout.focusDate(selectedDate,centerNow,detailMinute?.toFloat())
        content.addView(layout,LinearLayout.LayoutParams(-1,0,1f))
        updatePeriodContext()
    }

    private fun renderDaily(items:List<ControlCenterItem>){
        if(!currentWideLayout()){renderWeek(items);return}
        val sunday=selectedDate.with(java.time.temporal.TemporalAdjusters.previousOrSame(java.time.DayOfWeek.SUNDAY))
        var dragOrigin:Pair<LocalDate,WeekVisibleWindow>?=null
        var preview:CalendarDragPreview?=null
        val daily=DailyCalendarView(this).apply{
            weekStart=sunday;this.items=items;palette=appearancePreferences.palette();selectedDate=this@MainActivity.selectedDate
            onItem={showItem(it)};onEmpty={date,time->showCreateMenu(date,time)}
            onDragPreview={proposal->
                if(proposal!=null){if(dragOrigin==null)dragOrigin=weekStart to visibleWindow();preview=proposal}
            }
            onDragWeekEdge={direction->weekStart=weekStart.plusWeeks(direction.toLong())}
            onDragFinished={committed->
                if(committed){
                    externalDragPreview=preview
                    pendingDragCompletion={accepted->
                        externalDragPreview=null
                        if(!accepted)dragOrigin?.let{(week,window)->weekStart=week;moveWindow(window.day,window.startMinute)}
                        this@MainActivity.selectedDate=weekStart.plusDays(visibleWindow().day.toLong())
                        updatePeriodContext();dragOrigin=null;preview=null
                    }
                }else{
                    dragOrigin?.let{(week,window)->weekStart=week;moveWindow(window.day,window.startMinute)}
                    dragOrigin=null;preview=null
                    refreshAfterCancelledDrag()
                }
            }
            onMove={item,date,time->this@MainActivity.selectedDate=date;updatePeriodContext();moveCalendarItem(item,date,time)}
            onViewSwipe={direction->navigateDaily(direction)}
            onNavigate={direction->navigateDaily(direction)}
            onDayNavigate={direction->navigateDaily(direction)}
        }
        dailyCalendarView=daily
        applyDailyAppearance(daily)
        daily.onVisibleWindowChanged={visible->
            if(dailyCalendarView===daily){
                selectedDate=daily.weekStart.plusDays(visible.day.toLong())
                updatePeriodContext()
            }
        }
        val centerNow=centerDailyOnNextRender;centerDailyOnNextRender=false
        daily.focusDate(selectedDate,centerNow,detailMinute?.toFloat())
        content.addView(daily,LinearLayout.LayoutParams(-1,0,1f))
    }

    private fun moveCalendarItem(item:ControlCenterItem,date:LocalDate,time:LocalTime){
        val zone=ZoneId.of(ServiceLocator.store(this).getAlarm(item.alarmId?:"")?.displayTimezone?:ZoneId.systemDefault().id)
        refreshGeneration++ // Fence any refresh from before this proposal.
        renderedWindow=currentWindow() // Keep the existing panes alive on acceptance.
        val candidate=CalendarInteractionPolicy.moveCandidate(date,time,ZoneId.systemDefault(),zone)
        chooseScope(item,onCancelled={resolveDrag(false)}){scope->performReschedule(item,candidate,scope)}
    }

    private fun resolveDrag(accepted:Boolean){
        val completion=pendingDragCompletion;pendingDragCompletion=null;completion?.invoke(accepted)
        if(completion!=null)renderedWindow=currentWindow()
        if(!accepted)refreshAfterCancelledDrag() else calendarRefreshDeferred=false
        finishDeferredLayout()
    }

    private fun refreshAfterCancelledDrag(){
        if(calendarRefreshDeferred){calendarRefreshDeferred=false;refreshAsync()}
        finishDeferredLayout()
    }

    private fun finishDeferredLayout(){
        if(pendingWideLayout==null)return
        window.decorView.post{
            if(!isDestroyed&&!calendarDragBusy){
                pendingWideLayout=null
                val wide=currentWideLayout()
                if(lastWideLayout!=wide){setContentView(buildScreen(wide));renderCurrentLocal();refreshAsync()}
            }
        }
    }

    private fun applyDailyAppearance(view:DailyCalendarView){
        val style=CalendarModeAppearancePreferences(this).load(CalendarAppearanceMode.DAILY)
        view.alpha=style.opacity
        if(android.os.Build.VERSION.SDK_INT>=31){val blur=style.blurDp*resources.displayMetrics.density;view.setRenderEffect(if(blur>0f)android.graphics.RenderEffect.createBlurEffect(blur,blur,android.graphics.Shader.TileMode.CLAMP) else null)}
    }

    private fun handleWeekChange(date:LocalDate){
        selectedDate=date;detailItemId=null;detailMinute=null;updatePeriodContext()
        val window=currentWindow();renderedWindow=window
        val visible=snapshot.items.filter{it.startEpochMs>=window.visibleFrom&&it.startEpochMs<window.visibleTo&&ControlCenterLogic.visible(it,filters)}
        linkedWeekLayout?.items=visible
        refreshAsync()
    }

    private fun navigateDaily(direction:Int){
        if(calendarDragBusy)return
        selectedDate=(selectedDate.plusDays(direction.toLong())).coerceIn(LocalDate.now().minusYears(1),CalendarWindows.maximumDate())
        detailItemId=null;detailMinute=null;renderCurrentLocal();refreshAsync()
    }

    private fun finishLinkedDayNavigation(){
        if(calendarDragBusy)return
        detailItemId=null;detailMinute=null;visibleAgendaDate=null
        val window=currentWindow();renderedWindow=window
        val local=loader.cached(window.fetchFrom,window.fetchTo)?.copy(updating=true)
            ?:loader.localSnapshot(System.currentTimeMillis(),window.fetchFrom,window.fetchTo)
        val visible=local.items.filter{it.startEpochMs>=window.visibleFrom&&it.startEpochMs<window.visibleTo&&ControlCenterLogic.visible(it,filters)}
        linkedWeekLayout?.items=visible
        snapshot=local;updatePeriodContext();refreshAsync()
    }

    private fun renderMonth(items:List<ControlCenterItem>){
        val monthView=MonthCalendarView(this).apply{
            selectedDate=this@MainActivity.selectedDate;month=YearMonth.from(this@MainActivity.selectedDate);this.items=items;palette=appearancePreferences.palette()
            onItem={showItem(it)}
            onDay={date->
                this@MainActivity.selectedDate=date;detailItemId=null;detailMinute=null;visibleAgendaDate=null;focusedDay=false
                selectView(if(currentWideLayout())ControlViewMode.WEEK else ControlViewMode.DAILY)
            }
            onCreate={showCreateMenu(it,LocalTime.of(9,0))};onNavigate={navigate(it)};onViewSwipe={navigate(it)}
        }
        monthCalendarView=monthView
        content.addView(monthView,LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,0,1f))
    }

    private fun isFoldedCalendar()=!currentWideLayout()&&viewMode in setOf(ControlViewMode.DAILY,ControlViewMode.WEEK)
    private fun toggleCalendarLayer(){
        if(calendarDragBusy)return
        linkedWeekLayout?.setDailyInteraction(viewMode!=ControlViewMode.DAILY)
    }
    private fun currentWindow()=CalendarWindows.forMode(if(isFoldedCalendar())ControlViewMode.WEEK else viewMode,selectedDate,focusedDay=focusedDay)
    private fun currentWideLayout():Boolean{
        val widthPx=window.decorView.width
        return if(widthPx>0)widthPx/resources.displayMetrics.density>=ProductDesign.WIDE_BREAKPOINT_DP
        else resources.configuration.screenWidthDp>=ProductDesign.WIDE_BREAKPOINT_DP
    }
    private fun updatePeriodContext(){
        val full=periodLabel()
        period.text=if(currentWideLayout())full else when(viewMode){
            ControlViewMode.AGENDA->(visibleAgendaDate?:selectedDate).format(DateTimeFormatter.ofPattern("MMM d",Locale.US))
            ControlViewMode.DAILY->selectedDate.format(DateTimeFormatter.ofPattern("MMM d",Locale.US))
            ControlViewMode.WEEK->full
            ControlViewMode.MONTH->selectedDate.format(DateTimeFormatter.ofPattern("MMM yyyy",Locale.US))
        }
        period.contentDescription=if(isFoldedCalendar())"$full · ${if(viewMode==ControlViewMode.DAILY)"Daily" else "Week"} controls. Tap to switch. Hold for layer appearance" else "$full · Choose date"
        updateCalendarContext()
    }
    private fun updateCalendarContext(){
        if(!::calendarContext.isInitialized)return
        val folded=isFoldedCalendar();calendarContext.visibility=if(folded)View.VISIBLE else View.GONE
        if(!folded){if(calendarContextKey!=null){calendarContext.removeAllViews();calendarContextKey=null};return}
        val sunday=selectedDate.with(java.time.temporal.TemporalAdjusters.previousOrSame(java.time.DayOfWeek.SUNDAY))
        val key=if(viewMode==ControlViewMode.DAILY)"daily:$selectedDate" else "week:$sunday:$selectedDate"
        calendarContext.contentDescription=if(viewMode==ControlViewMode.DAILY)
            "Selected date, ${selectedDate.format(DateTimeFormatter.ofPattern("EEEE, MMMM d, yyyy",Locale.US))}"
        else "Week of ${sunday.format(DateTimeFormatter.ofPattern("MMMM d",Locale.US))} through ${sunday.plusDays(6).format(DateTimeFormatter.ofPattern("MMMM d, yyyy",Locale.US))}"
        if(calendarContextKey==key)return
        calendarContextKey=key;calendarContext.removeAllViews()
        if(viewMode==ControlViewMode.DAILY){
            val date=selectedDate
            calendarContext.setPadding(dp(8),0,dp(8),0)
            calendarContext.addView(label(date.format(DateTimeFormatter.ofPattern("EEEE · MMMM d, yyyy",Locale.US)),15,primaryColor,true),LinearLayout.LayoutParams(-1,-1))
        }else{
            calendarContext.setPadding(dp(32),0,0,0)
            for(offset in 0..6){
                val date=sunday.plusDays(offset.toLong())
                val cell=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;gravity=Gravity.CENTER}
                cell.addView(label(date.dayOfWeek.name.take(3),10,mutedColor,true).apply{gravity=Gravity.CENTER})
                cell.addView(label(date.dayOfMonth.toString(),14,if(date==selectedDate)accentColor else primaryColor,true).apply{gravity=Gravity.CENTER})
                calendarContext.addView(cell,LinearLayout.LayoutParams(0,-1,1f))
            }
        }
    }
    private fun renderCurrentLocal(){val window=currentWindow();render(loader.cached(window.fetchFrom,window.fetchTo)?.copy(updating=true)?:loader.localSnapshot(System.currentTimeMillis(),window.fetchFrom,window.fetchTo))}
    private fun periodLabel()=when(viewMode){
        ControlViewMode.AGENDA->if(focusedDay)selectedDate.format(DateTimeFormatter.ofPattern("MMM d, yyyy",Locale.US)) else {
            val date=visibleAgendaDate?:selectedDate
            val pattern=if(date.year==LocalDate.now().year)"MMM d" else "MMM d, yyyy"
            "Agenda · ${date.format(DateTimeFormatter.ofPattern(pattern,Locale.US))}"
        }
        ControlViewMode.DAILY->selectedDate.format(DateTimeFormatter.ofPattern("EEE, MMM d, yyyy",Locale.US))
        ControlViewMode.WEEK->{val sunday=selectedDate.with(java.time.temporal.TemporalAdjusters.previousOrSame(java.time.DayOfWeek.SUNDAY));val pattern=if(sunday.year==LocalDate.now().year)"MMM d" else "MMM d, yyyy";"${sunday.format(DateTimeFormatter.ofPattern("MMM d",Locale.US))} – ${sunday.plusDays(6).format(DateTimeFormatter.ofPattern(pattern,Locale.US))}"}
        ControlViewMode.MONTH->selectedDate.format(DateTimeFormatter.ofPattern("MMMM yyyy",Locale.US))
    }
    private fun navigate(direction:Int){if(calendarDragBusy)return;visibleAgendaDate=null;pendingAgendaPosition=null;detailItemId=null;detailMinute=null;selectedDate=when(viewMode){ControlViewMode.AGENDA->selectedDate.plusDays(if(focusedDay)direction.toLong() else direction*30L);ControlViewMode.DAILY->selectedDate.plusDays(direction.toLong());ControlViewMode.WEEK->selectedDate.plusWeeks(direction.toLong());ControlViewMode.MONTH->selectedDate.plusMonths(direction.toLong())};selectedDate=selectedDate.coerceIn(LocalDate.now().minusYears(1),CalendarWindows.maximumDate());renderCurrentLocal();refreshAsync()}
    internal fun goToday(now:java.time.ZonedDateTime=java.time.ZonedDateTime.now()){
        if(calendarDragBusy)return
        // One clock sample avoids a date/time split at midnight or a zone change.
        refreshGeneration++
        selectedDate=now.toLocalDate();visibleAgendaDate=null;pendingAgendaPosition=null;detailItemId=null;detailMinute=now.hour*60+now.minute
        focusedDay=false;renderedWindow=null
        focusWeekTodayOnNextRender=viewMode==ControlViewMode.WEEK
        centerWeekOnCurrentTime=viewMode==ControlViewMode.WEEK;centerDailyOnNextRender=viewMode==ControlViewMode.DAILY
        renderCurrentLocal();refreshAsync()
    }
    private fun showJump(){
        if(calendarDragBusy)return
        val picker=DatePicker(this).apply{firstDayOfWeek=java.util.Calendar.SUNDAY;minDate=LocalDate.now().minusYears(1).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli();maxDate=CalendarWindows.maximumDate().plusDays(1).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli();updateDate(selectedDate.year,selectedDate.monthValue-1,selectedDate.dayOfMonth)}
        val body=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;addView(picker)}
        AlertDialog.Builder(this).setTitle("Jump directly to date").setView(body).setNegativeButton("Cancel",null).setPositiveButton("Jump"){_,_->selectedDate=LocalDate.of(picker.year,picker.month+1,picker.dayOfMonth);focusedDay=false;visibleAgendaDate=null;pendingAgendaPosition=null;renderedWindow=null;detailItemId=null;detailMinute=null;renderCurrentLocal();refreshAsync()}.show()
    }
    private fun showFilters(){
        if(calendarDragBusy)return
        val checked=booleanArrayOf(filters.events,filters.reminders,filters.oneTime,filters.recurring,filters.priorityNormal&&filters.gentle,filters.priorityHigh&&filters.urgent,filters.urgencyNone&&filters.vibrate,filters.none)
        val dialog=Dialog(this)
        val body=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;background=round(if(darkMode)Color.rgb(20,30,48) else Color.WHITE,ProductDesign.RADIUS_SHEET);setPadding(dp(24),dp(22),dp(24),dp(16))}
        body.addView(label("Filters",24,primaryColor,true))
        val options=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL}
        fun section(value:String){options.addView(label(value,11,accentColor,true).apply{setPadding(0,dp(13),0,dp(4))})}
        fun option(index:Int,value:String,priority:Int=0):View{
            val check=CheckBox(this).apply{isChecked=checked[index];buttonTintList=ColorStateList.valueOf(accentColor);contentDescription="$value filter";setOnCheckedChangeListener{_,selected->checked[index]=selected}}
            val row=LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;minimumHeight=dp(52);background=round(if(darkMode)Color.rgb(30,41,59) else Color.rgb(248,250,252),ProductDesign.RADIUS_CONTROL);setPadding(dp(8),0,dp(12),0);isClickable=true;isFocusable=true;setOnClickListener{check.isChecked=!check.isChecked}}
            row.addView(check,LinearLayout.LayoutParams(dp(48),dp(48)))
            if(priority in 1..2)row.addView(ImageView(this).apply{setImageResource(PriorityArtwork.drawable(priority,darkMode));scaleType=ImageView.ScaleType.CENTER_INSIDE;contentDescription=PriorityArtwork.description(priority)},LinearLayout.LayoutParams(dp(if(priority==2)34 else 24),dp(if(priority==2)34 else 24)).apply{marginEnd=dp(8)})
            row.addView(label(value,15,primaryColor,false),LinearLayout.LayoutParams(0,LinearLayout.LayoutParams.WRAP_CONTENT,1f))
            return row
        }
        fun pair(first:View,second:View){options.addView(LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL;addView(first,LinearLayout.LayoutParams(0,-2,1f).apply{marginEnd=dp(6)});addView(second,LinearLayout.LayoutParams(0,-2,1f))},LinearLayout.LayoutParams(-1,-2).apply{bottomMargin=dp(6)})}
        section("TYPE");pair(option(0,"Events"),option(1,"Reminders"))
        section("REPEAT");pair(option(2,"One-time"),option(3,"Recurring"))
        section("URGENCY");pair(option(4,"Low",1),option(5,"High",2));pair(option(6,"No urgency"),option(7,"Calendar only"))
        body.addView(ScrollView(this).apply{isVerticalScrollBarEnabled=false;addView(options)},LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,LinearLayout.LayoutParams.WRAP_CONTENT))
        val actions=LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL;gravity=Gravity.END or Gravity.CENTER_VERTICAL;setPadding(0,dp(12),0,0)}
        actions.addView(smallButton("Show all"){filters=VisibilityFilters();filterPreferences.showAll();dialog.dismiss();render(snapshot)},LinearLayout.LayoutParams(0,dp(48),1f))
        actions.addView(smallButton("Cancel"){dialog.dismiss()})
        actions.addView(smallButton("Apply"){
            filters=VisibilityFilters(events=checked[0],reminders=checked[1],oneTime=checked[2],recurring=checked[3],priorityNormal=checked[4],gentle=checked[4],priorityHigh=checked[5],urgent=checked[5],urgencyNone=checked[6],vibrate=checked[6],none=checked[7]);filterPreferences.save(filters);dialog.dismiss();render(snapshot)
        })
        body.addView(actions)
        dialog.setContentView(body);dialog.window?.apply{setBackgroundDrawableResource(android.R.color.transparent);addFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND);setDimAmount(.42f);setLayout(if(resources.configuration.screenWidthDp>=ProductDesign.WIDE_BREAKPOINT_DP)dp(520) else android.view.WindowManager.LayoutParams.MATCH_PARENT,android.view.WindowManager.LayoutParams.WRAP_CONTENT);setGravity(if(resources.configuration.screenWidthDp>=ProductDesign.WIDE_BREAKPOINT_DP)Gravity.CENTER else Gravity.BOTTOM)};dialog.show()
        dialog.window?.setLayout(if(resources.configuration.screenWidthDp>=ProductDesign.WIDE_BREAKPOINT_DP)dp(520) else android.view.WindowManager.LayoutParams.MATCH_PARENT,android.view.WindowManager.LayoutParams.WRAP_CONTENT)
    }

    private fun showSearch(){
        val dialog=Dialog(this);val body=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;background=round(if(darkMode)Color.rgb(20,30,48) else Color.WHITE,ProductDesign.RADIUS_SHEET);setPadding(dp(22),dp(20),dp(22),dp(18))}
        body.addView(label("Search schedule",24,primaryColor,true))
        val query=EditText(this).apply{hint="Title, date, type, alert, or urgency";setSingleLine(true);setTextColor(primaryColor);setHintTextColor(mutedColor);contentDescription="Search schedule"}
        body.addView(query,LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,dp(56)))
        val results=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL}
        var searchGeneration=0
        fun display(matches:List<ControlCenterItem>,emptyMessage:String){
            results.removeAllViews()
            if(matches.isEmpty())results.addView(label(emptyMessage,15,mutedColor,false).apply{setPadding(0,dp(18),0,dp(18))})
            matches.sortedBy{it.startEpochMs}.take(100).forEach{item->results.addView(actionButton("${formatDate(item.startEpochMs)}\n${item.title}"){dialog.dismiss();selectedDate=Instant.ofEpochMilli(item.startEpochMs).atZone(ZoneId.systemDefault()).toLocalDate();showItem(item)},LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,dp(68)).apply{setMargins(0,dp(3),0,dp(3))})}
        }
        fun runSearch(){
            val generation=++searchGeneration
            val raw=query.text.toString().trim();val needle=raw.lowercase(Locale.US)
            val matches=snapshot.items.filter{item->
                val searchable=listOf(item.title,item.notes.orEmpty(),item.noteTitle.orEmpty(),item.location.orEmpty(),item.entityKind.name,item.mode?.userPolicyName.orEmpty(),if(item.recurring)"recurring repeat" else "one time",PriorityArtwork.description(PriorityArtwork.urgency(item.mode)),formatDate(item.startEpochMs)).joinToString(" ").lowercase(Locale.US)
                needle.isNotBlank()&&searchable.contains(needle)
            }
            if(raw.length<2){display(matches,if(raw.isBlank())"Enter a search term." else "Enter at least two characters.");return}
            display(matches,if(matches.isEmpty())"Searching canonical schedule…" else "")
            io.execute{val remote=runCatching{loader.search(raw)};runOnUiThread{if(dialog.isShowing&&generation==searchGeneration&&query.text.toString().trim()==raw){val combined=(matches+remote.getOrDefault(emptyList())).distinctBy{it.stableId};display(combined,if(remote.isFailure)"Search unavailable. Device schedule is still available." else "No matching schedule items.")}}}
        }
        display(emptyList(),"Find an item by title, date, alert, or urgency.")
        body.addView(smallButton("Search"){runSearch()});body.addView(ScrollView(this).apply{addView(results)},LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,dp(if(resources.configuration.screenWidthDp>=ProductDesign.WIDE_BREAKPOINT_DP)470 else 360)))
        body.addView(smallButton("Close"){dialog.dismiss()})
        dialog.setContentView(body);dialog.window?.setBackgroundDrawableResource(android.R.color.transparent);dialog.show();dialog.window?.setLayout(if(resources.configuration.screenWidthDp>=ProductDesign.WIDE_BREAKPOINT_DP)dp(620) else android.view.WindowManager.LayoutParams.MATCH_PARENT,android.view.WindowManager.LayoutParams.WRAP_CONTENT)
    }

    private fun showCreateMenu(date:LocalDate=selectedDate,time:LocalTime=LocalTime.now().plusMinutes(30).withSecond(0).withNano(0)){
        AlertDialog.Builder(this).setTitle("CREATE").setItems((CreationKind.entries.map{it.label}+"Context reminder").toTypedArray()){_,which->
            if(which==CreationKind.entries.size){startActivity(Intent(this,ContextPlanEditorActivity::class.java));return@setItems}
            val kind=CreationKind.entries[which]
            if(kind==CreationKind.EVENT_AND_REMINDER&&checkSelfPermission(Manifest.permission.WRITE_CALENDAR)!=PackageManager.PERMISSION_GRANTED){requestPermissions(arrayOf(Manifest.permission.READ_CALENDAR,Manifest.permission.WRITE_CALENDAR),REQUEST_CALENDAR);Toast.makeText(this,"Calendar access is needed only for this explicit link",Toast.LENGTH_LONG).show();return@setItems}
            io.execute{val calendars=if(kind==CreationKind.EVENT_AND_REMINDER)runCatching{CalendarEditor(this).writableCalendars()}.getOrDefault(emptyList()) else emptyList();runOnUiThread{ScheduleCreationDialog.show(this,kind,date,time,calendars){performCreate(it)}}}
        }.show()
    }

    private fun performCreate(draft:CreationDraft){
        freshness.text="Creating ${draft.kind.label.lowercase()}…";io.execute{
            when(draft.kind){
                CreationKind.REMINDER,CreationKind.EVENT->{val result=mutations.createReminder(draft);if(result is ControlMutationResult.Applied)CalendarActivityHistory.recordCreated(this,draft);runOnUiThread{loader.invalidate();showMutation(result,if(result is ControlMutationResult.Applied&&result.localStatus==com.openai.alarmcompanion.core.DeviceMutationStatus.DEFERRED)"${draft.kind.label} saved · exact execution arms inside 30 days" else "${draft.kind.label} created")}}
                CreationKind.EVENT_AND_REMINDER->{
                    val calendar=CalendarEditor(this);val created=calendar.create(CalendarCreationRequest(draft.calendarId?:-1,draft.title,draft.startEpochMs,draft.endEpochMs,draft.timezone,draft.allDay,draft.rrule(),draft.notes,draft.location))
                    if(!created.success){runOnUiThread{freshness.text="Calendar creation failed: ${created.error}"};return@execute}
                    val eventId=created.newEventId?:run{runOnUiThread{freshness.text="Calendar creation returned no identity"};return@execute}
                    CalendarActivityHistory.recordCreated(this,draft,calendarOnly=true)
                    runCatching{AlarmWidgetUpdater.requestUpdate(this)}
                    if(draft.policy==AlarmMode.NONE){runOnUiThread{loader.invalidate();freshness.text="Calendar-only event created · no Alarm Companion alarm";refreshAsync()};return@execute}
                    val item=ControlCenterItem("calendar:$eventId:${draft.startEpochMs}",draft.title,draft.startEpochMs,draft.endEpochMs,ControlItemSource.CALENDAR,calendarEventId=eventId,calendarInstanceStartMs=draft.startEpochMs,calendarRecurring=draft.recurrence!=RecurrenceChoice.NONE,allDay=draft.allDay)
                    val requestId=UUID.randomUUID().toString();val linked=mutations.createLinkedReminder(item,draft.policy,draft.leadMinutes,draft.recurrence!=RecurrenceChoice.NONE,requestId)
                    if(linked is ControlMutationResult.Failed)enqueueCreationRepair(requestId,item,draft)
                    if(linked is ControlMutationResult.Applied)CalendarActivityHistory.record(this,CalendarHistoryAction.LINKED_ALERT,item,item.copy(mode=draft.policy))
                    runOnUiThread{loader.invalidate();showMutation(linked,if(linked is ControlMutationResult.Failed)"Event created; reminder repair queued" else "Event + Reminder created")}
                }
            }
        }
    }

    private fun enqueueCreationRepair(requestId:String,item:ControlCenterItem,draft:CreationDraft){
        CalendarLinkRepairStore(this).enqueue(JSONObject().put("op","create_link").put("request_id",requestId).put("event_id",item.calendarEventId).put("event_start",item.startEpochMs).put("event_end",item.endEpochMs).put("title",item.title).put("policy",draft.policy.name).put("lead",draft.leadMinutes).put("recurring",draft.recurrence!=RecurrenceChoice.NONE).toString())
    }

    private fun card(item:ControlCenterItem):View{
        val palette=appearancePreferences.palette();val entityColor=palette.color(item)
        val urgency=PriorityArtwork.urgency(item.mode)
        val body=LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL;gravity=Gravity.TOP;background=round(surfaceColor,16);setPadding(dp(12),dp(18),dp(14),dp(18));isClickable=true;isFocusable=true}
        val time=Instant.ofEpochMilli(item.startEpochMs).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("h:mm a",Locale.US))
        val entity=if(item.entityKind==ScheduleEntityKind.EVENT)"EVENT" else "REMINDER"
        body.addView(LinearLayout(this).apply{orientation=LinearLayout.VERTICAL
            addView(label(if(item.allDay)"All day" else time.substringBeforeLast(" "),17,primaryColor,true))
            if(!item.allDay)addView(label(time.substringAfterLast(" "),11,mutedColor,false))
        },LinearLayout.LayoutParams(dp(70),-2))
        val copy=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL}
        body.addView(copy,LinearLayout.LayoutParams(0,-2,1f))
        copy.addView(LinearLayout(this).apply{
            orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL
            addView(label(item.title,18,primaryColor,true).apply{maxLines=3;ellipsize=android.text.TextUtils.TruncateAt.END;setPadding(0,0,0,dp(7));setLineSpacing(dp(2).toFloat(),1f)},LinearLayout.LayoutParams(0,LinearLayout.LayoutParams.WRAP_CONTENT,1f))
            if(urgency>0){val size=if(urgency>=PriorityArtwork.HIGH)32 else 20
                addView(ImageView(this@MainActivity).apply{setImageResource(PriorityArtwork.drawable(urgency,darkMode));contentDescription=PriorityArtwork.description(urgency)},LinearLayout.LayoutParams(dp(size),dp(size)).apply{marginStart=dp(10)})}
        })
        val preview=if(item.notesPreview=="title") item.noteTitle?.takeIf{it.isNotEmpty()}?:"Notes".takeIf{!item.notes.isNullOrEmpty()} else item.notes?.takeIf{it.isNotEmpty()}
        preview?.let{copy.addView(label(it,12,mutedColor,false).apply{maxLines=if(item.notesPreview=="title")1 else 2;ellipsize=android.text.TextUtils.TruncateAt.END;setPadding(0,0,0,dp(5))})}
        val state=buildList{
            add(if(item.entityKind==ScheduleEntityKind.EVENT)"Event" else "Reminder")
            if(item.source==ControlItemSource.CALENDAR)add("Explicit Calendar item")
            if(item.source==ControlItemSource.LINKED)add("Linked Calendar + Reminder")
            if(item.alarmId!=null){
                val alertAt=if(item.source==ControlItemSource.LINKED&&item.calendarLeadMinutes!=null)
                    Instant.ofEpochMilli(item.startEpochMs-item.calendarLeadMinutes*60_000L).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("h:mm a",Locale.US))+" · " else ""
                add("$alertAt${ControlCenterLogic.policyLabel(item.mode)}")
            }
            if(item.snoozed)add("Snoozed")
            if(item.error!=null)add("⚠ Scheduling problem")
            else if(item.pending)add("⚠ Sync pending")
            if(item.recurring)add("Recurring")
        }.joinToString(" · ")
        copy.addView(label(state,12,if(item.error==null&&!item.pending)mutedColor else if(darkMode)Color.rgb(253,230,138) else Color.rgb(146,64,14),false))
        copy.addView(View(this).apply{background=round(entityColor,2)},LinearLayout.LayoutParams(dp(22),dp(3)).apply{topMargin=dp(10)})
        body.contentDescription="$entity, ${item.title}, $time, ${ControlCenterLogic.policyLabel(item.mode)}"
        body.setOnClickListener{it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);showItem(item)}
        return body.apply{layoutParams=LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,LinearLayout.LayoutParams.WRAP_CONTENT).apply{setMargins(0,0,0,dp(10))}}
    }

    private fun showItem(item:ControlCenterItem){
        dismissMutationSurfaces();selection=selection.select(item.stableId)
        val dailyRoutine = item.alarmId?.let { id -> item.revision?.let { ServiceLocator.store(this).dailyAlarm(id, it) } }
        val details=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;setPadding(dp(24),dp(20),dp(24),dp(24));background=round(if(darkMode)Color.rgb(15,23,42) else Color.WHITE,ProductDesign.RADIUS_SHEET)}
        val entity=if(item.entityKind==ScheduleEntityKind.EVENT)"Event" else "Reminder"
        val heading=LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL;gravity=Gravity.TOP}
        heading.addView(label(item.title,24,primaryColor,true).apply{maxLines=3},LinearLayout.LayoutParams(0,LinearLayout.LayoutParams.WRAP_CONTENT,1f));heading.addView(smallButton("×"){dismissMutationSurfaces()})
        details.addView(heading)
        val duration=if(item.entityKind==ScheduleEntityKind.EVENT&&item.endEpochMs>item.startEpochMs)" · ${(item.endEpochMs-item.startEpochMs)/60_000} min" else ""
        details.addView(label("$entity · ${formatDate(item.startEpochMs)}$duration",14,mutedColor,false).apply{setPadding(0,dp(6),0,dp(18))})
        if(item.alarmState==com.openai.alarmcompanion.core.AlarmState.DISMISSED)
            details.addView(label("Alarm dismissed · kept in your calendar",14,mutedColor,false).apply{setPadding(0,0,0,dp(12))})
        // Keep assistance reachable between rings after the first firing, including after a move.
        item.alarmId?.let { id ->
            val history=runCatching{ServiceLocator.store(this).listEvents(id,1000)}.getOrDefault(emptyList())
            if(history.any{it.type==com.openai.alarmcompanion.core.AlarmEventType.FIRED||it.type==com.openai.alarmcompanion.core.AlarmEventType.SNOOZED}){
                details.addView(ChatGptAssistance.createButton(this,
                    com.openai.alarmcompanion.core.AlarmAssistanceHistory.deferralCount(history)),
                    LinearLayout.LayoutParams(-1,-2).apply{bottomMargin=dp(12)})
            }
        }
        if(dailyRoutine!=null){
            details.addView(label("Daily arrival reminder · vibration only\nThis is the cutoff if an earlier arrival has not fired. Manage the whole daily reminder under Waiting reminders.",14,mutedColor,false))
        }else if(item.alarmId!=null||item.calendarEventId!=null){
            details.addView(sectionLabel("URGENCY"));details.addView(urgencyControl(item))
        }
        details.addView(sectionLabel("DETAILS").apply{setPadding(0,dp(14),0,dp(6))})
        item.noteTitle?.let{details.addView(label(it,16,primaryColor,true))}
        val fullBody=item.notes
        details.addView(label(if(fullBody==null)"No notes" else fullBody,14,if(fullBody==null)mutedColor else primaryColor,false).apply{setPadding(0,dp(5),0,dp(7))})
        if(item.calendarEventId!=null&&checkSelfPermission(Manifest.permission.WRITE_CALENDAR)!=PackageManager.PERMISSION_GRANTED)
            details.addView(label("Calendar write permission is required to edit this event’s notes.",13,mutedColor,false))
        if(item.recurring)details.addView(label("↻ Repeats · changes can apply once or from this occurrence forward",13,mutedColor,false).apply{setPadding(0,dp(16),0,dp(8))})
        details.addView(sectionLabel("ACTIONS").apply{setPadding(0,dp(16),0,dp(7))})
        if(dailyRoutine!=null){
            details.addView(actionButton("Manage daily reminder") { dismissMutationSurfaces(); startActivity(Intent(this,ContextPlansActivity::class.java)) })
        }else{
        if(item.source==ControlItemSource.ALARM_COMPANION&&item.revision!=null&&!item.snoozed&&item.startEpochMs>System.currentTimeMillis())
            details.addView(actionButton("Edit title"){showTitleEditor(item)})
        details.addView(actionButton("Edit details"){showDetailsEditor(item)})
        details.addView(actionButton("Reschedule"){showReschedule(item)})
        details.addView(actionButton(if(item.recurring)"Cancel repeating item…" else "Cancel item",destructive=true){confirmCancel(item)}.apply{layoutParams=LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,dp(52)).apply{setMargins(0,dp(12),0,0)}})
        }
        itemDialog=productDialog(ScrollView(this).apply{addView(details)}).also{dialog->dialog.setOnDismissListener{if(itemDialog===dialog){itemDialog=null;selection=selection.clear()}};dialog.show()}
    }

    private fun showDetailsEditor(item:ControlCenterItem){
        val body=sheetBody("Edit details","The full note remains separate from the event title.")
        if(item.alarmId==null&&item.calendarEventId!=null)body.addView(label("Calendar shows the full notes. The small note title and preview choice stay on this phone.",13,mutedColor,false))
        val noteTitle=EditText(this).apply{setText(item.noteTitle.orEmpty());hint="Note title (optional)";filters=arrayOf(android.text.InputFilter.LengthFilter(200));setTextColor(primaryColor)}
        val noteBody=EditText(this).apply{setText(item.notes.orEmpty());hint="Full notes";minLines=5;maxLines=12;gravity=Gravity.TOP;filters=arrayOf(android.text.InputFilter.LengthFilter(2000));setTextColor(primaryColor)}
        val compact=CheckBox(this).apply{text="Show small note title on calendar";isChecked=item.notesPreview=="title";setTextColor(primaryColor)}
        body.addView(noteTitle);body.addView(noteBody);body.addView(compact)
        val feedback=label("",14,mutedColor,false);body.addView(feedback)
        val dialog=productDialog(ScrollView(this).apply{addView(body)});confirmationDialog=dialog
        var requestKey="";var requestId="";var calendarSaved=false;var savedEventId:Long?=null;var repairValue:String?=null
        val save=actionButton("Save details"){}
        save.setOnClickListener{
            val title=noteTitle.text.toString().let{if(it==item.noteTitle) item.noteTitle else it.takeIf{value->value.isNotEmpty()}}
            val notes=noteBody.text.toString().let{if(it==item.notes) item.notes else it.takeIf{value->value.isNotEmpty()}}
            val preview=if(compact.isChecked)"title" else "body"
            if(title==item.noteTitle&&notes==item.notes&&preview==item.notesPreview){dialog.dismiss();return@setOnClickListener}
            chooseScope(item,action={scope->
                val key=listOf(title,notes,preview,scope.name).joinToString("\u0000")
                if(requestKey!=key){requestKey=key;requestId=UUID.randomUUID().toString();calendarSaved=false;savedEventId=null}
                save.isEnabled=false;feedback.text="Saving…"
                io.execute{
                    var result:ControlMutationResult?=null
                    var message:String?=null
                    val calendarId=item.calendarEventId
                    var effectiveId=savedEventId?:calendarId
                    if(calendarId!=null&&!calendarSaved){
                        val saved=CalendarEditor(this).editDescription(item,notes,scope)
                        if(!saved.success)message=saved.error?:"Calendar notes could not be saved"
                        else{calendarSaved=true;effectiveId=saved.newEventId?:calendarId;savedEventId=effectiveId}
                    }
                    if(message==null&&item.alarmId!=null){
                        result=mutations.patchDetails(item,notes,title,preview,scope,requestId)
                        if(result is ControlMutationResult.Failed&&calendarSaved&&calendarId!=null){
                            val repair=org.json.JSONObject().put("op","details").put("request_id",requestId).put("alarm_id",item.alarmId).put("revision",item.revision).put("start",item.startEpochMs).put("end",item.endEpochMs)
                                .put("calendar_event_id",effectiveId).put("instance_start",item.calendarInstanceStartMs?:item.startEpochMs)
                                .put("scope",scope.name).put("prior_notes",item.notes).put("notes",notes)
                                .put("prior_note_title",item.noteTitle).put("note_title",title).put("prior_preview",item.notesPreview).put("preview",preview)
                            repairValue=repair.toString();CalendarLinkRepairStore(this).enqueue(repairValue!!)
                            message="Calendar saved; companion details pending. Retry this draft."
                        }
                        if(result is ControlMutationResult.Applied&&calendarId!=null&&effectiveId!=null&&effectiveId!=calendarId){
                            val linked=mutations.linkCalendar(item,(result as ControlMutationResult.Applied).desired!!,effectiveId!!,item.calendarInstanceStartMs?:item.startEpochMs,scope)
                            if(linked is ControlMutationResult.Failed){enqueueLinkRepair(item,item.alarmId!!,effectiveId!!,item.calendarInstanceStartMs?:item.startEpochMs,scope);message="Calendar saved; companion link pending."}
                        }
                        if(result is ControlMutationResult.Applied&&message==null)repairValue?.let{CalendarLinkRepairStore(this).remove(it);repairValue=null}
                    }else if(message==null&&calendarId!=null){
                        try{val annotations=CalendarNoteAnnotations(this)
                            val current=annotations.get(effectiveId?:calendarId,item.calendarInstanceStartMs?:item.startEpochMs,scope)
                            annotations.save(effectiveId?:calendarId,item.calendarInstanceStartMs?:item.startEpochMs,scope,current?.revision?:0,requestId,title,preview)
                        }catch(error:Exception){message=error.message?:"Calendar note title could not be saved"}
                    }
                    runOnUiThread{
                        if(isFinishing||isDestroyed)return@runOnUiThread
                        if(message==null&&(result==null||result is ControlMutationResult.Applied)){
                            if(result is ControlMutationResult.Applied)CalendarActivityHistory.record(this,CalendarHistoryAction.EDITED,item,item.copy(notes=notes,noteTitle=title,notesPreview=preview),scope)
                            if(confirmationDialog===dialog)dismissMutationSurfaces()
                            loader.invalidate();freshness.text="Details saved";refreshAsync()
                        }else{save.isEnabled=true;feedback.text=message?:(result as? ControlMutationResult.Failed)?.message?:"Details could not be saved"}
                    }
                }
            })
        }
        body.addView(save);body.addView(smallButton("Cancel"){dialog.dismiss()});dialog.show()
    }

    private fun showTitleEditor(item:ControlCenterItem){
        val body=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;setPadding(dp(24),dp(20),dp(24),dp(24));background=round(if(darkMode)Color.rgb(15,23,42) else Color.WHITE,ProductDesign.RADIUS_SHEET)}
        body.addView(label("Edit title",22,primaryColor,true))
        if(item.recurring)body.addView(label("This occurrence only. Other occurrences keep their titles.",14,mutedColor,false))
        val input=EditText(this).apply{setText(item.title);hint="Title";contentDescription="Item title";filters=arrayOf(android.text.InputFilter.LengthFilter(200));maxLines=4;setTextColor(primaryColor)}
        body.addView(input,LinearLayout.LayoutParams(-1,LinearLayout.LayoutParams.WRAP_CONTENT))
        val feedback=label("",14,mutedColor,false);body.addView(feedback)
        val dialog=productDialog(body);confirmationDialog=dialog
        var requestTitle="";var requestId=""
        val save=actionButton("Save title"){}
        save.setOnClickListener{
            val title=input.text.toString().trim()
            if(title.isEmpty()){input.error="Enter a title";return@setOnClickListener}
            if(title==item.title){dialog.dismiss();return@setOnClickListener}
            if(title!=requestTitle){requestTitle=title;requestId=UUID.randomUUID().toString()}
            val commandId=requestId
            save.isEnabled=false;input.isEnabled=false;feedback.text="Saving…"
            io.execute{val result=mutations.rename(item,title,commandId)
                if(result is ControlMutationResult.Applied)CalendarActivityHistory.record(this,CalendarHistoryAction.EDITED,item,item.copy(title=title),MutationScope.THIS_OCCURRENCE)
                runOnUiThread{
                if(isFinishing||isDestroyed)return@runOnUiThread
                when(result){
                    is ControlMutationResult.Applied->{if(confirmationDialog===dialog) dismissMutationSurfaces();loader.invalidate();freshness.text="Title saved";refreshAsync()}
                    is ControlMutationResult.Failed->{save.isEnabled=true;input.isEnabled=true;feedback.text=if(result.serverCommitted)"Title saved remotely; phone update needs retry." else result.message}
                }
            }}
        }
        body.addView(save);body.addView(smallButton("Cancel"){dialog.dismiss()});dialog.show()
    }

    private fun chooseScope(item:ControlCenterItem,onCancelled:()->Unit={},action:(MutationScope)->Unit){
        if(!item.recurring){action(MutationScope.THIS_OCCURRENCE);return}
        val body=sheetBody("Change repeating item","Earlier occurrences will stay unchanged.")
        val dialog=productDialog(body);scopeDialog=dialog
        var chosen=false
        dialog.setOnDismissListener{if(scopeDialog===dialog)scopeDialog=null;if(!chosen)onCancelled()}
        body.addView(actionButton("This occurrence"){chosen=true;dialog.dismiss();scopeDialog=null;action(MutationScope.THIS_OCCURRENCE)})
        body.addView(actionButton("This and following"){chosen=true;dialog.dismiss();scopeDialog=null;action(MutationScope.THIS_AND_FOLLOWING)})
        body.addView(smallButton("Back"){dialog.dismiss()});dialog.show()
    }

    private fun applyPolicy(item:ControlCenterItem,mode:AlarmMode,scope:MutationScope){
        if(item.alarmId==null&&mode!=AlarmMode.NONE){
            AlertDialog.Builder(this).setTitle("Alert at…")
                .setSingleChoiceItems(arrayOf("Event start","10 minutes before","30 minutes before","1 hour before"),0){dialog,which->
                    dialog.dismiss();applyPolicyWithLead(item,mode,scope,listOf(0,10,30,60)[which])
                }.setNegativeButton("Cancel",null).show();return
        }
        applyPolicyWithLead(item,mode,scope,item.calendarLeadMinutes?:0)
    }

    private fun applyPolicyWithLead(item:ControlCenterItem,mode:AlarmMode,scope:MutationScope,leadMinutes:Int){
        freshness.text="Updating urgency…";io.execute{val result=mutations.setPolicy(item,mode,scope,leadMinutes)
            if(result is ControlMutationResult.Applied)CalendarActivityHistory.record(this,CalendarHistoryAction.URGENCY_CHANGED,item,item.copy(mode=mode),scope)
            runOnUiThread{if(result is ControlMutationResult.Applied)dismissMutationSurfaces();showMutation(result,"Alarm set to ${if(mode==AlarmMode.NONE)"Calendar only" else mode.userPolicyName}")}}
    }

    private fun confirmCancel(item:ControlCenterItem){
        fun confirm(scope:MutationScope){
            val body=sheetBody(if(scope==MutationScope.THIS_AND_FOLLOWING)"Cancel this and following?" else "Cancel this ${if(item.entityKind==ScheduleEntityKind.EVENT)"event" else "reminder"}?",
                if(scope==MutationScope.THIS_AND_FOLLOWING)"This occurrence and the rest of the series will be removed. Earlier history stays unchanged." else "It will be removed from your schedule. Other items will stay unchanged.")
            val dialog=productDialog(body);confirmationDialog=dialog
            body.addView(label(item.title,17,primaryColor,true).apply{setPadding(0,dp(6),0,dp(16))})
            val feedback=label("",14,ProductDesign.destructive,false);body.addView(feedback);actionFeedback=feedback
            val cancel=actionButton("Cancel item",destructive=true){}
            cancel.setOnClickListener{cancel.isEnabled=false;pendingAction=cancel;feedback.text="Canceling…";performCancel(item,scope)}
            body.addView(cancel)
            body.addView(smallButton("Keep item"){dialog.dismiss()});dialog.show()
        }
        if(item.recurring)chooseScope(item,action=::confirm) else confirm(MutationScope.THIS_OCCURRENCE)
    }

    private fun performCancel(item:ControlCenterItem,scope:MutationScope){
        if(item.calendarEventId!=null&&checkSelfPermission(Manifest.permission.WRITE_CALENDAR)!=PackageManager.PERMISSION_GRANTED){
            requestPermissions(arrayOf(Manifest.permission.READ_CALENDAR,Manifest.permission.WRITE_CALENDAR),REQUEST_CALENDAR);return
        }
        freshness.text="Canceling…";io.execute{
            if(item.calendarEventId!=null){
                val calendar=CalendarEditor(this).cancel(item,scope)
                if(!calendar.success){runOnUiThread{showMutation(ControlMutationResult.Failed("Calendar cancellation failed: ${calendar.error}"),"")};return@execute}
                runCatching{AlarmWidgetUpdater.requestUpdate(this)}
            }
            if(item.alarmId==null){CalendarActivityHistory.record(this,CalendarHistoryAction.CANCELED,item,null,scope);runCatching{AlarmWidgetUpdater.requestUpdate(this)};runOnUiThread{completeRemoval(item,"Canceled")};return@execute}
            val requestId=UUID.randomUUID().toString();val result=mutations.cancel(item,scope,requestId)
            if(result is ControlMutationResult.Failed&&item.calendarEventId!=null){
                CalendarActivityHistory.record(this,CalendarHistoryAction.CANCELED,item.copy(alarmId=null,mode=AlarmMode.NONE),null,scope)
                enqueueRepair("cancel",requestId,item,scope)
            }
            if(result is ControlMutationResult.Applied)CalendarActivityHistory.record(this,CalendarHistoryAction.CANCELED,item,null,scope)
            runOnUiThread{if(result is ControlMutationResult.Applied)completeRemoval(item,"Canceled") else showMutation(result,if(item.calendarEventId!=null)"Calendar canceled; alert cleanup queued" else "")}
        }
    }

    private fun showReschedule(item:ControlCenterItem){
        if(item.calendarEventId!=null&&checkSelfPermission(Manifest.permission.WRITE_CALENDAR)!=PackageManager.PERMISSION_GRANTED){requestPermissions(arrayOf(Manifest.permission.READ_CALENDAR,Manifest.permission.WRITE_CALENDAR),REQUEST_CALENDAR);return}
        val zone=runCatching{ZoneId.of(item.alarmId?.let{ServiceLocator.store(this).getAlarm(it)?.displayTimezone}?:ZoneId.systemDefault().id)}.getOrDefault(ZoneId.systemDefault())
        val initial=Instant.ofEpochMilli(item.startEpochMs).atZone(zone).plusDays(1)
        var chosenDate=initial.toLocalDate();var chosenTime=initial.toLocalTime().withSecond(0).withNano(0)
        val body=sheetBody(if(item.entityKind==ScheduleEntityKind.EVENT)"Move event" else "Move reminder",item.title)
        val dialog=productDialog(body);confirmationDialog=dialog
        val date=actionButton(chosenDate.format(DateTimeFormatter.ofPattern("EEEE, MMM d, yyyy",Locale.US))){}
        val time=actionButton(chosenTime.format(DateTimeFormatter.ofPattern("h:mm a",Locale.US))){}.apply{textSize=28f;contentDescription="Destination time"}
        body.addView(sectionLabel("MOVE TO").apply{setPadding(0,dp(8),0,dp(8))});body.addView(date);body.addView(time)
        body.addView(label(zone.id.replace('_',' '),12,mutedColor,false).apply{setPadding(dp(16),dp(4),0,dp(16))})
        val context=label("Checking nearby schedule…",14,mutedColor,false).apply{setPadding(dp(16),dp(14),dp(16),dp(14));setLineSpacing(dp(4).toFloat(),1f);background=round(buttonColor,ProductDesign.RADIUS_CONTROL)}
        val retry=smallButton("Retry conflict check"){}.apply{visibility=View.GONE}
        body.addView(context);body.addView(retry)
        val feedback=label("",14,ProductDesign.destructive,false).apply{setPadding(0,dp(12),0,dp(4))};body.addView(feedback);actionFeedback=feedback
        var generation=0
        fun updateNearby(){
            val request=++generation;val candidate=chosenDate.atTime(chosenTime).atZone(zone).toInstant().toEpochMilli()
            context.text="Checking nearby schedule…";retry.visibility=View.GONE
            io.execute{
                val around=ScheduleContextLoader(this).load(candidate-12L*60*60_000,candidate+36L*60*60_000)
                val nearby=ScheduleContextLogic.nearby(around.items,candidate).filterNot{item.alarmId!=null&&it.id=="alarm:${item.alarmId}:${item.revision}"}.take(4)
                val summary=if(around.error!=null)"Couldn't check for conflicts. You can still move this item." else if(nearby.isEmpty())"No nearby conflicts" else "Nearby\n"+nearby.joinToString("\n"){entry->
                    "${Instant.ofEpochMilli(entry.startEpochMs).atZone(zone).format(DateTimeFormatter.ofPattern("EEE h:mm a",Locale.US))} · ${entry.title}"
                }
                runOnUiThread{if(request==generation&&!isDestroyed){context.text=summary;retry.visibility=if(around.error!=null)View.VISIBLE else View.GONE}}
            }
        }
        date.setOnClickListener{DatePickerDialog(this,{_,year,month,day->chosenDate=LocalDate.of(year,month+1,day);date.text=chosenDate.format(DateTimeFormatter.ofPattern("EEEE, MMM d, yyyy",Locale.US));updateNearby()},chosenDate.year,chosenDate.monthValue-1,chosenDate.dayOfMonth).apply{datePicker.firstDayOfWeek=java.util.Calendar.SUNDAY;datePicker.minDate=LocalDate.now().atStartOfDay(zone).toInstant().toEpochMilli();datePicker.maxDate=CalendarWindows.maximumDate().plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()}.show()}
        time.setOnClickListener{TimePickerDialog(this,{_,hour,minute->chosenTime=LocalTime.of(hour,minute);time.text=chosenTime.format(DateTimeFormatter.ofPattern("h:mm a",Locale.US));updateNearby()},chosenTime.hour,chosenTime.minute,false).show()}
        retry.setOnClickListener{updateNearby()}
        val move=actionButton("Reschedule"){}.apply{setTextColor(Color.WHITE);background=round(Color.rgb(15,118,110),ProductDesign.RADIUS_CONTROL)}
        move.setOnClickListener{
            val candidate=RescheduleTime.fromLocal(chosenDate,chosenTime,zone)
            if(candidate.instant.toEpochMilli()<=System.currentTimeMillis()){feedback.text="Choose a time in the future.";return@setOnClickListener}
            chooseScope(item){scope->move.isEnabled=false;pendingAction=move;feedback.text="Moving…";performReschedule(item,candidate,scope)}
        }
        body.addView(move);body.addView(smallButton("Cancel"){dialog.dismiss()})
        dialog.setOnDismissListener{generation++;if(confirmationDialog===dialog){confirmationDialog=null;actionFeedback=null}}
        dialog.show();updateNearby()
    }

    private fun performReschedule(item:ControlCenterItem,candidate:RescheduleCandidate,scope:MutationScope){
        freshness.text="Rescheduling and exact-arming…";io.execute{
            val candidateEpoch=candidate.instant.toEpochMilli()
            val calendarEdit=if(item.calendarEventId!=null)CalendarEditor(this).reschedule(item,candidateEpoch,scope) else CalendarEditResult(true)
            if(!calendarEdit.success){runOnUiThread{mutationFailure("Couldn’t move the linked Calendar event. Check access and retry.")};return@execute}
            if(item.calendarEventId!=null)runCatching{AlarmWidgetUpdater.requestUpdate(this)}
            if(item.alarmId==null){
                val eventId=calendarEdit.newEventId?:item.calendarEventId
                val updated=item.copy(startEpochMs=candidateEpoch,endEpochMs=candidateEpoch+(item.endEpochMs-item.startEpochMs),calendarEventId=eventId,calendarInstanceStartMs=candidateEpoch)
                runCatching{AlarmWidgetUpdater.requestUpdate(this)};runOnUiThread{showCommittedMove(item,updated,scope)};return@execute
            }
            val lead=item.calendarLeadMinutes?:0
            val alarmEpoch=if(item.calendarEventId!=null)candidateEpoch-lead*60_000L else candidateEpoch
            val alarmLocal=Instant.ofEpochMilli(alarmEpoch).atZone(candidate.timezone)
            val requestId=UUID.randomUUID().toString()
            val request=RescheduleRequest(requestId,item.alarmId,alarmLocal.toLocalDate().toString(),alarmLocal.toLocalTime().withSecond(0).withNano(0).toString(),candidate.timezone.id,scope,item.seriesId,item.occurrenceLocalDate)
            val result=SafeRescheduler.from(this)?.reschedule(request,item.revision?:0)?:SafeRescheduleResult.Failed("Phone is not paired",false)
            if(result is SafeRescheduleResult.Failed&&item.calendarEventId!=null){
                val calendarOnly=item.copy(alarmId=null,mode=AlarmMode.NONE)
                CalendarActivityHistory.record(this,CalendarHistoryAction.MOVED,calendarOnly,calendarOnly.copy(startEpochMs=candidateEpoch,endEpochMs=candidateEpoch+(item.endEpochMs-item.startEpochMs)),scope)
                enqueueRepair("reschedule",requestId,item,scope,request,candidateEpoch,calendarEdit.newEventId?:item.calendarEventId)
            }
            if(result !is SafeRescheduleResult.Failed&&item.calendarEventId!=null){
                val desired=when(result){is SafeRescheduleResult.Armed->result.desired;is SafeRescheduleResult.Deferred->result.desired;is SafeRescheduleResult.CalendarOnly->result.desired;is SafeRescheduleResult.Failed->error("unreachable")}
                val linked=mutations.linkCalendar(item,desired,calendarEdit.newEventId?:item.calendarEventId,candidateEpoch,scope)
                if(linked is ControlMutationResult.Failed)enqueueLinkRepair(item,desired.alarmId,calendarEdit.newEventId?:item.calendarEventId,candidateEpoch,scope)
            }
            if(result !is SafeRescheduleResult.Failed)runCatching{AlarmWidgetUpdater.requestUpdate(this)}
            val accepted=when(result){is SafeRescheduleResult.Armed->result.desired;is SafeRescheduleResult.Deferred->result.desired;is SafeRescheduleResult.CalendarOnly->result.desired;is SafeRescheduleResult.Failed->null}
            val updated=accepted?.let{desired->
                val canonical=loader.committedItem(desired)
                if(item.calendarEventId==null)canonical else {
                    val eventId=calendarEdit.newEventId?:item.calendarEventId
                    canonical.copy(stableId="linked:$eventId:$candidateEpoch:${desired.alarmId}",title=item.title,source=ControlItemSource.LINKED,entityKind=ScheduleEntityKind.EVENT,
                        startEpochMs=candidateEpoch,endEpochMs=candidateEpoch+(item.endEpochMs-item.startEpochMs),calendarEventId=eventId,calendarInstanceStartMs=candidateEpoch,calendarRecurring=item.calendarRecurring)
                }
            }
            runOnUiThread{when(result){
                is SafeRescheduleResult.Armed,is SafeRescheduleResult.Deferred,is SafeRescheduleResult.CalendarOnly->showCommittedMove(item,updated!!,scope)
                is SafeRescheduleResult.Failed->{
                    mutationFailure(if(item.calendarEventId!=null)"Calendar moved; linked reminder needs repair." else if(result.serverCommitted)"The server accepted the time. Check this phone for confirmation." else "New time unconfirmed. Check the schedule when sync returns before changing it again.")
                    if(item.calendarEventId!=null||result.serverCommitted){loader.invalidate();refreshAsync()}
                }
            }}
        }
    }

    private fun showCommittedMove(previous:ControlCenterItem,updated:ControlCenterItem,scope:MutationScope){
        CalendarActivityHistory.record(this,CalendarHistoryAction.MOVED,previous,updated,scope)
        if(isDestroyed||isFinishing)return
        resolveDrag(true)
        refreshGeneration++ // Fence reads started before the accepted mutation.
        dismissMutationSurfaces();loader.invalidate()
        renderRefresh(snapshot.copy(items=CommittedCalendarMove.apply(snapshot.items,previous,updated,scope==MutationScope.THIS_AND_FOLLOWING)))
        refreshAsync() // Expand a split series and refresh advisory context in the background.
    }

    private fun enqueueRepair(operation:String,requestId:String,item:ControlCenterItem,scope:MutationScope,request:RescheduleRequest?=null,eventStart:Long?=null,eventId:Long?=null){
        val value=JSONObject().put("op",operation).put("request_id",requestId).put("alarm_id",item.alarmId).put("revision",item.revision?:0).put("scope",scope.name).put("series_id",item.seriesId).put("occurrence_local_date",item.occurrenceLocalDate)
        request?.let{value.put("date",it.targetLocalDate).put("time",it.targetTimeLocal).put("zone",it.timezone)}
        eventStart?.let{value.put("event_start",it)};eventId?.let{value.put("event_id",it)};value.put("lead",item.calendarLeadMinutes?:0)
        CalendarLinkRepairStore(this).enqueue(value.toString())
    }

    private fun enqueueLinkRepair(item:ControlCenterItem,alarmId:String,eventId:Long,eventStart:Long,scope:MutationScope){
        CalendarLinkRepairStore(this).enqueue(JSONObject().put("op","link").put("request_id",UUID.randomUUID().toString()).put("alarm_id",alarmId)
            .put("event_id",eventId).put("event_start",eventStart).put("lead",item.calendarLeadMinutes?:0).put("scope",scope.name).toString())
    }

    private fun retryCalendarRepairs(){
        io.execute{
            val store=CalendarLinkRepairStore(this);store.pending().forEach{raw->runCatching{
                val p=JSONObject(raw);when(p.getString("op")){
                    "cancel"->{
                        val item=ControlCenterItem("repair", "Calendar alert",System.currentTimeMillis()+60_000,System.currentTimeMillis()+120_000,ControlItemSource.ALARM_COMPANION,alarmId=p.getString("alarm_id"),revision=p.getLong("revision"),seriesId=p.optString("series_id").takeIf{it.isNotBlank()&&it!="null"},occurrenceLocalDate=p.optString("occurrence_local_date").takeIf{it.isNotBlank()&&it!="null"})
                        if(mutations.cancel(item,MutationScope.valueOf(p.getString("scope")),p.getString("request_id")) is ControlMutationResult.Applied)store.remove(raw)
                    }
                    "reschedule"->{
                        val request=RescheduleRequest(p.getString("request_id"),p.getString("alarm_id"),p.getString("date"),p.getString("time"),p.getString("zone"),MutationScope.valueOf(p.getString("scope")),p.optString("series_id").takeIf{it.isNotBlank()&&it!="null"},p.optString("occurrence_local_date").takeIf{it.isNotBlank()&&it!="null"})
                        val result=SafeRescheduler.from(this)?.reschedule(request,p.getLong("revision"))
                        if(result is SafeRescheduleResult.Armed||result is SafeRescheduleResult.Deferred||result is SafeRescheduleResult.CalendarOnly){
                            val desired=when(result){is SafeRescheduleResult.Armed->result.desired;is SafeRescheduleResult.CalendarOnly->result.desired;else->(result as SafeRescheduleResult.Deferred).desired}
                            val bridge=ServiceLocator.bridgeTransport(this)?:return@runCatching
                            bridge.linkCalendar(com.openai.alarmcompanion.reconcile.CalendarLinkRequest(UUID.randomUUID().toString(),desired.alarmId,p.getLong("event_id").toString(),p.getLong("event_start"),p.optInt("lead",0),true,MutationScope.valueOf(p.getString("scope"))));store.remove(raw)
                        }
                    }
                    "link"->{
                        val bridge=ServiceLocator.bridgeTransport(this)?:return@runCatching
                        bridge.linkCalendar(com.openai.alarmcompanion.reconcile.CalendarLinkRequest(p.getString("request_id"),p.getString("alarm_id"),p.getLong("event_id").toString(),p.getLong("event_start"),p.optInt("lead",0),true,MutationScope.valueOf(p.optString("scope",MutationScope.THIS_OCCURRENCE.name))));store.remove(raw)
                    }
                    "details"->{
                        val item=ControlCenterItem("repair", "Calendar details",p.getLong("start"),p.getLong("end"),ControlItemSource.LINKED,
                            alarmId=p.getString("alarm_id"),revision=p.getLong("revision"),calendarEventId=p.getLong("calendar_event_id"),
                            calendarInstanceStartMs=p.getLong("instance_start"))
                        val result=mutations.patchDetails(item,if(p.isNull("notes"))null else p.getString("notes"),if(p.isNull("note_title"))null else p.getString("note_title"),p.getString("preview"),MutationScope.valueOf(p.getString("scope")),p.getString("request_id"))
                        if(result is ControlMutationResult.Applied){
                            val linked=if(result.desired!=null)mutations.linkCalendar(item,result.desired,p.getLong("calendar_event_id"),p.getLong("instance_start"),MutationScope.valueOf(p.getString("scope"))) else null
                            if(linked is ControlMutationResult.Applied)store.remove(raw)
                        }
                    }
                    "create_link"->{
                        val item=ControlCenterItem("repair","${p.getString("title")}",p.getLong("event_start"),p.getLong("event_end"),ControlItemSource.CALENDAR,calendarEventId=p.getLong("event_id"),calendarInstanceStartMs=p.getLong("event_start"),calendarRecurring=p.optBoolean("recurring",false))
                        if(mutations.createLinkedReminder(item,AlarmMode.valueOf(p.getString("policy")),p.optInt("lead",0),p.optBoolean("recurring",false),p.getString("request_id")) is ControlMutationResult.Applied)store.remove(raw)
                    }
                }
            }}
        }
    }

    private fun showMutation(result:ControlMutationResult,success:String){
        CalendarDiagnostics.record(this,CalendarDiagnosticEvent.UI_MUTATION,when(result){is ControlMutationResult.Applied->CalendarDiagnosticResult.OK;is ControlMutationResult.Failed->if(result.serverCommitted)CalendarDiagnosticResult.SERVER_COMMITTED_LOCAL_PENDING else CalendarDiagnosticResult.FAILED})
        when(result){is ControlMutationResult.Applied->{loader.invalidate();Toast.makeText(this,success,Toast.LENGTH_SHORT).show();refreshAsync()};is ControlMutationResult.Failed->{mutationFailure(if(result.serverCommitted)"Change saved, but the phone update needs attention." else result.message)}}
    }

    private fun completeRemoval(item:ControlCenterItem,message:String){
        snapshot=snapshot.copy(items=snapshot.items.filterNot{it.stableId==item.stableId||item.alarmId!=null&&it.alarmId==item.alarmId});dismissMutationSurfaces();freshness.text=message;render(snapshot);loader.invalidate();refreshAsync()
    }

    private fun dismissMutationSurfaces(){confirmationDialog?.dismiss();scopeDialog?.dismiss();itemDialog?.dismiss();confirmationDialog=null;scopeDialog=null;itemDialog=null;selection=selection.clear();actionFeedback=null;pendingAction=null}

    private fun sheetBody(title:String,subtitle:String)=LinearLayout(this).apply{
        orientation=LinearLayout.VERTICAL;setPadding(dp(24),dp(24),dp(24),dp(24));background=round(surfaceColor,ProductDesign.RADIUS_SHEET)
        addView(label(title,24,primaryColor,true))
        addView(label(subtitle,14,mutedColor,false).apply{setPadding(0,dp(8),0,dp(18));setLineSpacing(dp(3).toFloat(),1f)})
    }

    private fun mutationFailure(message:String){CalendarDiagnostics.record(this,CalendarDiagnosticEvent.UI_MUTATION,CalendarDiagnosticResult.FAILED);resolveDrag(false);freshness.text=message;if(actionFeedback==null)freshness.visibility=View.VISIBLE;actionFeedback?.text=message;pendingAction?.isEnabled=true;pendingAction=null}

    private fun sectionLabel(value:String)=label(value,12,mutedColor,true)
    private fun navigationDestination(mode:ControlViewMode,icon:Int,selected:Boolean,compact:Boolean)=LinearLayout(this).apply{
        orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER;isClickable=true;isFocusable=true
        val title=mode.name.lowercase().replaceFirstChar(Char::uppercase)
        background=round(if(selected)surfaceColor else Color.TRANSPARENT,11)
        elevation=if(selected)dp(1).toFloat() else 0f
        addView(ImageView(this@MainActivity).apply{setImageResource(icon);imageTintList=ColorStateList.valueOf(if(selected)accentColor else mutedColor);contentDescription=null},LinearLayout.LayoutParams(dp(18),dp(18)))
        if(!compact)addView(label(title,14,if(selected)primaryColor else mutedColor,selected).apply{gravity=Gravity.CENTER;setPadding(dp(7),0,0,0)})
        isSelected=selected;contentDescription="$title view${if(selected)", selected" else ""}";setOnClickListener{selectView(mode)}
        if(selected&&(mode==ControlViewMode.WEEK||mode==ControlViewMode.DAILY))setOnLongClickListener{
            if(!calendarDragBusy){
                if(mode==ControlViewMode.WEEK)linkedWeekLayout?.showAppearance()
                else CalendarModeAppearanceEditor.show(this@MainActivity,CalendarAppearanceMode.DAILY){dailyCalendarView?.let(::applyDailyAppearance)}
            };true
        }
    }
    private fun daySummaryRow(item:ControlCenterItem)=LinearLayout(this).apply{
        orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;isClickable=true;isFocusable=true
        val entityColor=appearancePreferences.palette().color(item);background=round(if(item.stableId==detailItemId)accentColor.withAlpha(if(darkMode)45 else 22) else Color.TRANSPARENT,ProductDesign.RADIUS_CONTROL)
        val accent=View(this@MainActivity).apply{background=round(entityColor,3)}
        val urgency=PriorityArtwork.urgency(item.mode)
        addView(accent,LinearLayout.LayoutParams(dp(if(urgency>=PriorityArtwork.HIGH)5 else 3),LinearLayout.LayoutParams.MATCH_PARENT))
        val copy=LinearLayout(this@MainActivity).apply{
            orientation=LinearLayout.VERTICAL;setPadding(dp(12),dp(11),dp(8),dp(11))
            addView(label(Instant.ofEpochMilli(item.startEpochMs).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("h:mm a",Locale.US)),13,entityColor,true))
            addView(label(item.title,17,primaryColor,true).apply{maxLines=4;ellipsize=android.text.TextUtils.TruncateAt.END;setPadding(0,dp(5),0,dp(6));setLineSpacing(dp(2).toFloat(),1f)})
            addView(label((if(item.entityKind==ScheduleEntityKind.EVENT)"Event" else "Reminder")+" · "+ControlCenterLogic.policyLabel(item.mode)+(if(item.recurring)" · Repeats" else ""),12,mutedColor,false))
        }
        addView(copy,LinearLayout.LayoutParams(0,LinearLayout.LayoutParams.WRAP_CONTENT,1f))
        if(urgency>0)addView(ImageView(this@MainActivity).apply{setImageResource(PriorityArtwork.drawable(urgency,darkMode));contentDescription=PriorityArtwork.description(urgency);setPadding(dp(4),dp(4),dp(8),dp(4))},LinearLayout.LayoutParams(dp(if(urgency>=PriorityArtwork.HIGH)42 else 34),dp(if(urgency>=PriorityArtwork.HIGH)42 else 34)))
        contentDescription="${item.title}, ${formatDate(item.startEpochMs)}, ${PriorityArtwork.description(urgency)}";setOnClickListener{detailItemId=item.stableId;showItem(item)}
        layoutParams=LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,LinearLayout.LayoutParams.WRAP_CONTENT).apply{setMargins(0,dp(5),0,dp(5))}
    }
    private fun segmentButton(value:String,selected:Boolean,click:()->Unit)=Button(this).apply{text=value;isAllCaps=false;textSize=11f;minWidth=0;minimumWidth=0;setTextColor(if(selected)accentColor else primaryColor);background=round(if(selected)accentColor.withAlpha(if(darkMode)65 else 35) else buttonColor,ProductDesign.RADIUS_CONTROL);setOnClickListener{click()}}
    private fun actionButton(value:String,destructive:Boolean=false,click:()->Unit)=Button(this).apply{text=value;isAllCaps=false;minHeight=dp(52);layoutParams=LinearLayout.LayoutParams(-1,-2).apply{bottomMargin=dp(8)};textSize=15f;gravity=Gravity.CENTER_VERTICAL;setPadding(dp(16),0,dp(16),0);setTextColor(if(destructive)ProductDesign.destructive else primaryColor);background=round(if(darkMode)Color.rgb(30,41,59) else Color.rgb(241,245,249),ProductDesign.RADIUS_CONTROL);setOnClickListener{click()}}
    private fun urgencyControl(item:ControlCenterItem)=LinearLayout(this).apply{
        orientation=LinearLayout.HORIZONTAL
        (0..3).forEach{level->
            val mode=when(level){0->AlarmMode.VIBRATE;1->AlarmMode.GENTLE;2->AlarmMode.URGENT;else->AlarmMode.NONE}
            val selected=when(level){0->item.mode==AlarmMode.VIBRATE;1,2->PriorityArtwork.urgency(item.mode)==level;else->item.mode==AlarmMode.NONE||item.mode==null}
            val control=LinearLayout(this@MainActivity).apply{
                orientation=LinearLayout.VERTICAL;gravity=Gravity.CENTER;isClickable=true;isFocusable=true;isSelected=selected
                contentDescription="${if(level==3)"Calendar only, no alarm" else PriorityArtwork.description(level)}${if(selected)", selected" else ""}"
                background=round(if(selected)(if(level in 1..2)appearancePreferences.palette().priorityAccent(level) else accentColor).withAlpha(if(darkMode)90 else 55) else buttonColor,ProductDesign.RADIUS_CONTROL)
                if(level in 1..2)addView(ImageView(this@MainActivity).apply{
                    setImageResource(PriorityArtwork.drawable(level,darkMode));scaleType=ImageView.ScaleType.CENTER_INSIDE
                    setPadding(dp(if(level==2)4 else 12),dp(if(level==2)2 else 9),dp(if(level==2)4 else 12),0)
                },LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,0,1f))
                else addView(label(if(level==3)"○" else "〰",22,primaryColor,true).apply{gravity=Gravity.CENTER},LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,0,1f))
                addView(label(when(level){0->"No urgency";1->"Low";2->"High";else->"Calendar only"},11,primaryColor,true).apply{gravity=Gravity.CENTER;maxLines=2},LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,dp(32)))
                setOnClickListener{performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);chooseScope(item){scope->applyPolicy(item,mode,scope)}}
            }
            addView(control,LinearLayout.LayoutParams(0,dp(80),1f).apply{setMargins(if(level==0)0 else dp(6),0,0,0)})
        }
    }
    private fun productDialog(view:View)=Dialog(this).apply{
        setContentView(ScrollView(this@MainActivity).apply{isFillViewport=true;addView(view)});window?.setBackgroundDrawableResource(android.R.color.transparent);window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        setOnShowListener{window?.apply{val wide=resources.configuration.screenWidthDp>=ProductDesign.WIDE_BREAKPOINT_DP;setGravity(if(wide)Gravity.END or Gravity.CENTER_VERTICAL else Gravity.BOTTOM);setLayout(if(wide)dp(520) else android.view.WindowManager.LayoutParams.MATCH_PARENT,android.view.WindowManager.LayoutParams.WRAP_CONTENT);attributes=attributes.apply{dimAmount=.42f}}}
    }

    private fun openRequested(next:ControlCenterSnapshot){val id=requestedItem?:return;next.items.firstOrNull{it.stableId==id||it.alarmId==id}?.let{requestedItem=null;showItem(it)}}
    private fun formatDate(epoch:Long)=Instant.ofEpochMilli(epoch).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("EEEE, MMM d · h:mm a",Locale.US))
    private fun banner(message:String,action:String,onClick:()->Unit)=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;background=round(Color.rgb(67,56,20),16);setPadding(dp(14),dp(12),dp(14),dp(12));addView(label(message,14,Color.WHITE,true));addView(smallButton(action){onClick()})}
    private fun iconButton(icon:Int,description:String,prominent:Boolean=false,click:(View)->Unit)=ImageButton(this).apply{
        setImageResource(icon);imageTintList=ColorStateList.valueOf(if(prominent)Color.WHITE else primaryColor);contentDescription=description
        background=round(if(prominent)accentColor else buttonColor,ProductDesign.RADIUS_CONTROL);setPadding(dp(12),dp(12),dp(12),dp(12));setOnClickListener{click(it)}
        layoutParams=LinearLayout.LayoutParams(dp(ProductDesign.TOUCH_TARGET),dp(ProductDesign.TOUCH_TARGET)).apply{marginStart=dp(6)}
    }
    private fun compactButton(value:String,icon:Int,click:()->Unit)=Button(this).apply{
        text=value;isAllCaps=false;textSize=13f;minWidth=0;minimumWidth=0;minHeight=dp(ProductDesign.TOUCH_TARGET);setTextColor(primaryColor);background=round(buttonColor,ProductDesign.RADIUS_CONTROL)
        setCompoundDrawablesRelativeWithIntrinsicBounds(icon,0,0,0);compoundDrawableTintList=ColorStateList.valueOf(mutedColor);compoundDrawablePadding=dp(6);setPadding(dp(12),0,dp(12),0);setOnClickListener{click()}
    }
    private fun smallButton(value:String,click:()->Unit)=Button(this).apply{text=value;isAllCaps=false;textSize=13f;minWidth=0;minimumWidth=0;minHeight=dp(ProductDesign.TOUCH_TARGET);background=round(buttonColor,ProductDesign.RADIUS_CONTROL);setTextColor(primaryColor);setPadding(dp(10),0,dp(10),0);setOnClickListener{click()}}
    private fun label(value:String,size:Int,color:Int,bold:Boolean)=TextView(this).apply{text=value;textSize=size.toFloat();setTextColor(color);if(bold)setTypeface(typeface,Typeface.BOLD)}
    private fun round(color:Int,radius:Int)=GradientDrawable().apply{setColor(color);cornerRadius=dp(radius).toFloat()}
    private fun dp(value:Int)=(value*resources.displayMetrics.density).toInt()
    private fun Int.withAlpha(alpha:Int)=Color.argb(alpha,Color.red(this),Color.green(this),Color.blue(this))
override fun onSaveInstanceState(outState:Bundle){outState.putBoolean("wide_layout",lastWideLayout==true);outState.putString("open_item",selection.stableId);outState.putString("view_mode",viewMode.name);outState.putString("selected_date",(if(viewMode==ControlViewMode.AGENDA)visibleAgendaDate?:selectedDate else selectedDate).toString());outState.putBoolean("focused_day",focusedDay);outState.putString("detail_item",detailItemId);outState.putInt("detail_minute",detailMinute?:-1);super.onSaveInstanceState(outState)}
    override fun onRequestPermissionsResult(code:Int,permissions:Array<out String>,results:IntArray){super.onRequestPermissionsResult(code,permissions,results);if(code==REQUEST_CALENDAR)refreshAsync()}
    override fun onDestroy(){destroyedForRefresh=true;io.shutdownNow();super.onDestroy()}
    private val darkMode:Boolean get()=(resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK)==Configuration.UI_MODE_NIGHT_YES
    private val backgroundColor:Int get()=if(darkMode)Color.rgb(8,13,24) else Color.rgb(248,250,252)
    private val surfaceColor:Int get()=if(darkMode)Color.rgb(20,29,44) else Color.WHITE
    private val primaryColor:Int get()=if(darkMode)Color.WHITE else Color.rgb(15,23,42)
    private val mutedColor:Int get()=if(darkMode)Color.rgb(148,163,184) else Color.rgb(71,85,105)
    private val accentColor:Int get()=if(darkMode)Color.rgb(94,234,212) else Color.rgb(15,118,110)
    private val buttonColor:Int get()=if(darkMode)Color.rgb(30,41,59) else Color.rgb(226,232,240)
    companion object{
        const val EXTRA_ITEM_ID="control_item_id";private const val REQUEST_CALENDAR=90
    }
}

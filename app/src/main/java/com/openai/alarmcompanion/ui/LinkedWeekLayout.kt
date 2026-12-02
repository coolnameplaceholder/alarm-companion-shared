package com.openai.alarmcompanion.ui

import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.time.temporal.TemporalAdjusters

/** One shared committed item projection and Daily viewport, in two presentations.
 * No fetching or canonical mutation takes place inside this layout. */
class LinkedWeekLayout(context:Context):FrameLayout(context) {
    val overview=WeekCalendarView(context).apply{overviewMode=true}
    val daily=DailyCalendarView(context)
    private val modeAppearance=CalendarModeAppearancePreferences(context)
    private val foldedAppearance=FoldedLayerAppearancePreferences(context)
    private val detail=FrameLayout(context)
    private val zoom=LinearLayout(context).apply{orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER}
    private var synchronizing=false
    private var wide=false
    /** The owning screen can use its full window bounds despite content padding. */
    var wideLayoutOverride:Boolean?=null
        set(value){if(field!=value){field=value;requestLayout()}}
    private var pendingInitialFocus=true
    // Explicit navigation wins over a saved viewport, after real bounds exist.
    private var pendingFocus:Pair<LocalDate,Float?>?=null
    private var savedWindow:WeekVisibleWindow?=null
    private var dragOrigin:Pair<LocalDate,WeekVisibleWindow>?=null
    private var dragPreview:CalendarDragPreview?=null
    private var dropPending=false
    val dragBusy:Boolean get()=daily.gestureOwner==CalendarGestureOwner.EVENT_DRAG||dropPending
    // The Activity owns the selected mode across view/activity recreation.
    var dailyInteractionActive=false;private set
    var weekStart:LocalDate=LocalDate.now().with(TemporalAdjusters.previousOrSame(DayOfWeek.SUNDAY))
        set(value){field=value;synchronizing=true;overview.weekStart=value;daily.weekStart=value;synchronizing=false}
    var selectedDate:LocalDate=LocalDate.now()
        set(value){field=value;overview.selectedDate=value;daily.selectedDate=value;focusDate(value)}
    var items:List<ControlCenterItem> = emptyList()
        set(value){field=value;synchronizing=true;overview.items=value;daily.items=value;synchronizing=false;syncWindow(daily.visibleWindow())}
    var palette:SemanticPalette=overview.palette
        set(value){field=value;overview.palette=value;daily.palette=value}
    var onItem:(ControlCenterItem)->Unit={}
    var onEmpty:(LocalDate,LocalTime)->Unit={_,_->}
    var onMove:(ControlCenterItem,LocalDate,LocalTime)->Unit={_,_,_->}
    var onFocusDate:(LocalDate)->Unit={}
    var onWeekChange:(LocalDate)->Unit={}
    var onDayNavigate:(Int)->Unit={}
    var onDragCancelled:()->Unit={}
    var onInteractionChanged:(Boolean)->Unit={}
    /** Route live edits through the current screen when this layout may retire. */
    var onAppearanceChanged:(()->Unit)?=null

    init {
        isMotionEventSplittingEnabled=false
        addView(overview)
        addView(detail)
        detail.addView(daily,LayoutParams(-1,-1))
        for((label,factor) in listOf("−" to .8f,"+" to 1.25f))zoom.addView(TextView(context).apply{
            text=label;textSize=18f;gravity=Gravity.CENTER;isClickable=true;isFocusable=true;setPadding(0,0,0,0)
            contentDescription=if(factor<1)"Zoom out" else "Zoom in"
            setOnClickListener{if(daily.gestureOwner!=CalendarGestureOwner.EVENT_DRAG)daily.changeZoom(factor)}
        },LinearLayout.LayoutParams(dp(44),dp(44)))
        detail.addView(zoom,LayoutParams(-2,dp(44),Gravity.BOTTOM or Gravity.END).apply{bottomMargin=dp(7);marginEnd=dp(7)})
        overview.weekStart=weekStart;daily.weekStart=weekStart
        daily.onVisibleWindowChanged={if(!synchronizing)syncWindow(it)}
        daily.onItem={onItem(it)};daily.onEmpty={d,t->onEmpty(d,t)};daily.onMove={i,d,t->onMove(i,d,t)}
        daily.onDragPreview={preview->
            if(preview!=null){
                if(dragOrigin==null)dragOrigin=weekStart to daily.visibleWindow()
                dragPreview=preview
            }
            if(preview!=null||!dropPending)overview.externalDragPreview=preview
            updatePresentation()
        }
        daily.onDragWeekEdge={direction->
            // The drag owns navigation. Only its deliberate edge dwell changes
            // the visible week; no query or canonical write occurs here.
            weekStart=weekStart.plusWeeks(direction.toLong())
        }
        daily.onDragFinished={committed->
            dropPending=committed
            if(committed){daily.externalDragPreview=dragPreview;overview.externalDragPreview=dragPreview}
            else {finishMove(false);onDragCancelled()}
        }
        daily.onDayNavigate={delta->navigateSelectedDay(delta)}
        overview.onLensMove={d,m->if(daily.gestureOwner!=CalendarGestureOwner.EVENT_DRAG)daily.moveWindow(d,m)}
        overview.onDay={date->if(!dragBusy){focusDate(date);saveViewport()}}
        overview.onViewportChanged={_,_->saveViewport()}
        overview.onWeekEdge={direction->
            if(daily.gestureOwner!=CalendarGestureOwner.EVENT_DRAG){
                val minute=daily.visibleWindow().startMinute
                weekStart=weekStart.plusWeeks(direction.toLong())
                val target=weekStart.plusDays(if(direction>0)6 else 0)
                selectedDate=target;daily.moveWindow(if(direction>0)6 else 0,minute);saveViewport();onWeekChange(target)
            }
        }
        focusDate(selectedDate)
    }

    private fun syncWindow(window:WeekVisibleWindow){
        if(synchronizing)return
        synchronizing=true
        overview.lensWindow=window;overview.revealWindow(window)
        val date=weekStart.plusDays(window.day.toLong())
        // Assign the backing selection through its setter only when necessary.
        if(selectedDate!=date)selectedDate=date
        overview.selectedDate=date;daily.selectedDate=date
        synchronizing=false
        onFocusDate(date)
    }

    fun focusDate(date:LocalDate,moveToNow:Boolean=false,minute:Float?=null){
        if(synchronizing)return
        val targetMinute=if(moveToNow)minute?:LocalTime.now().let{(it.hour*60+it.minute).toFloat()} else null
        if(!isLaidOut){pendingFocus=date to targetMinute}
        val day=(date.toEpochDay()-weekStart.toEpochDay()).toInt().coerceIn(0,6)
        if(moveToNow&&isLaidOut)daily.centerWindow(day,targetMinute!!)
        else daily.moveWindow(day,daily.visibleWindow().startMinute)
    }

    fun saveViewport()=daily.saveViewport()

    private fun navigateSelectedDay(delta:Int){
        if(!dailyInteractionActive||dragBusy||delta==0)return
        val target=selectedDate.plusDays(delta.toLong()).coerceIn(LocalDate.now().minusYears(1),CalendarWindows.maximumDate())
        if(target==selectedDate)return
        val minute=daily.visibleWindow().startMinute
        weekStart=target.with(TemporalAdjusters.previousOrSame(DayOfWeek.SUNDAY))
        selectedDate=target
        daily.moveWindow((target.toEpochDay()-weekStart.toEpochDay()).toInt(),minute)
        saveViewport()
        onDayNavigate(delta)
    }

    /** Resolve a visual proposal only after the existing canonical handshake. */
    fun finishMove(accepted:Boolean){
        val origin=dragOrigin
        dropPending=false;dragOrigin=null;dragPreview=null
        daily.externalDragPreview=null;overview.externalDragPreview=null
        if(!accepted&&origin!=null){
            weekStart=origin.first;daily.moveWindow(origin.second.day,origin.second.startMinute)
        }
        saveViewport()
        updatePresentation()
    }

    private val appearanceMode get()=if(dailyInteractionActive)CalendarAppearanceMode.DAILY else CalendarAppearanceMode.WEEK

    fun showAppearance(){
        if(dragBusy)return
        if(!wide)FoldedLayerAppearanceEditor.show(context,appearanceMode){notifyAppearanceChanged()}
        else CalendarModeAppearanceEditor.show(context,if(dailyInteractionActive)CalendarAppearanceMode.DAILY else CalendarAppearanceMode.WEEK){notifyAppearanceChanged()}
    }

    fun refreshAppearance()=updatePresentation()
    private fun notifyAppearanceChanged(){onAppearanceChanged?.invoke()?:refreshAppearance()}

    fun setDailyInteraction(active:Boolean){
        if(dragBusy)return
        if(dailyInteractionActive==active)return
        daily.cancelGesture();overview.cancelGesture()
        dailyInteractionActive=active
        updatePresentation();onInteractionChanged(active)
    }

    override fun onMeasure(widthMeasureSpec:Int,heightMeasureSpec:Int){
        val w=MeasureSpec.getSize(widthMeasureSpec);val h=MeasureSpec.getSize(heightMeasureSpec)
        val nextWide=wideLayoutOverride?: (w/resources.displayMetrics.density>=ProductDesign.WIDE_BREAKPOINT_DP)
        if(wide!=nextWide){daily.cancelGesture();overview.cancelGesture();savedWindow=daily.visibleWindow()}
        wide=nextWide
        setMeasuredDimension(w,h)
        val overWidth=if(wide)w/2 else w
        overview.measure(MeasureSpec.makeMeasureSpec(overWidth,MeasureSpec.EXACTLY),MeasureSpec.makeMeasureSpec(h,MeasureSpec.EXACTLY))
        val detailWidth=if(wide)w-overWidth else w
        val detailHeight=h
        synchronizing=true
        detail.measure(MeasureSpec.makeMeasureSpec(detailWidth,MeasureSpec.EXACTLY),MeasureSpec.makeMeasureSpec(detailHeight,MeasureSpec.EXACTLY))
        synchronizing=false
    }

    override fun onLayout(changed:Boolean,l:Int,t:Int,r:Int,b:Int){
        val overWidth=if(wide)width/2 else width
        synchronizing=true
        overview.layout(0,0,overWidth,height)
        val x=if(wide)overWidth else 0;val y=0
        detail.layout(x,y,x+detail.measuredWidth,y+detail.measuredHeight)
        val old=savedWindow;savedWindow=null
        val focus=pendingFocus;pendingFocus=null
        if(focus!=null){
            pendingInitialFocus=false
            val day=(focus.first.toEpochDay()-weekStart.toEpochDay()).toInt().coerceIn(0,6)
            if(focus.second!=null)daily.centerWindow(day,focus.second!!) else daily.moveWindow(day,daily.visibleWindow().startMinute)
            daily.saveViewport()
        }
        else if(old!=null)daily.moveWindow(old.day,old.startMinute)
        else if(pendingInitialFocus){pendingInitialFocus=false;daily.moveWindow((selectedDate.toEpochDay()-weekStart.toEpochDay()).toInt(),daily.visibleWindow().startMinute)}
        synchronizing=false
        updatePresentation();syncWindow(daily.visibleWindow())
    }

    private fun updatePresentation(){
        val dark=(resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK)==Configuration.UI_MODE_NIGHT_YES
        zoom.visibility=if(wide)View.VISIBLE else View.GONE
        // Both canvases keep identical bounds below shared chrome. Folded date
        // labels live in the Activity row, while all-day items stay in-canvas.
        overview.foldedHeaderHeightDp=if(wide)null else 0f
        daily.foldedHeaderHeightDp=if(wide)null else 0f
        daily.surfaceOpacity=1f
        detail.background=null;detail.clipToOutline=false;detail.elevation=0f
        zoom.background=GradientDrawable().apply{setColor(if(dark)0xee1e293b.toInt() else 0xeef1f5f9.toInt());cornerRadius=dp(13).toFloat()}
        for(index in 0 until zoom.childCount)(zoom.getChildAt(index) as? TextView)?.apply{setTextColor(if(dark)Color.WHITE else 0xff0f172a.toInt());setBackgroundColor(Color.TRANSPARENT)}
        val weekStyle=modeAppearance.load(CalendarAppearanceMode.WEEK)
        val dailyStyle=modeAppearance.load(CalendarAppearanceMode.DAILY)
        val folded=foldedAppearance.load(appearanceMode)
        overview.alpha=if(wide)weekStyle.opacity else folded.weekOpacity
        daily.alpha=if(wide)dailyStyle.opacity else folded.dailyOpacity
        overview.softwareBlurDp=if(wide)0f else folded.weekBlurDp
        daily.softwareBlurDp=if(wide)0f else folded.dailyBlurDp
        // An inactive layer is visual only, including for accessibility focus.
        overview.importantForAccessibility=if(wide||!dailyInteractionActive)View.IMPORTANT_FOR_ACCESSIBILITY_YES else View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        detail.importantForAccessibility=if(wide||dailyInteractionActive)View.IMPORTANT_FOR_ACCESSIBILITY_YES else View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        if(Build.VERSION.SDK_INT>=31){
            fun effect(blurDp:Float):RenderEffect?{val blur=blurDp*resources.displayMetrics.density;return if(blur>0f)RenderEffect.createBlurEffect(blur,blur,Shader.TileMode.CLAMP) else null}
            overview.setRenderEffect(effect(if(wide)weekStyle.blurDp else folded.weekBlurDp))
            daily.setRenderEffect(effect(if(wide)dailyStyle.blurDp else folded.dailyBlurDp))
        }
    }

    override fun dispatchTouchEvent(event:MotionEvent):Boolean{
        if(dropPending)return true
        if(wide){
            if(event.actionMasked==MotionEvent.ACTION_DOWN&&!dragBusy){dailyInteractionActive=event.x>=detail.left;updatePresentation()}
            return super.dispatchTouchEvent(event)
        }
        // Route by ownership, not opacity or z-order: Week remains controllable
        // through the still-rendered Daily canvas, even at 100% foreground alpha.
        return if(dailyInteractionActive)daily.dispatchTouchEvent(event) else overview.dispatchTouchEvent(event)
    }
    override fun onDetachedFromWindow(){saveViewport();super.onDetachedFromWindow()}
    private fun dp(value:Int)=(value*resources.displayMetrics.density).toInt()
}

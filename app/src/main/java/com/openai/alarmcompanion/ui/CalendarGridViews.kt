package com.openai.alarmcompanion.ui

import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.GestureDetector
import android.view.ScaleGestureDetector
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.util.TypedValue
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt

private data class ItemHit(val rect:RectF,val item:ControlCenterItem)

/** Shared coordinates for the overview lens and enlarged timeline. */
data class WeekVisibleWindow(val day:Int,val startMinute:Float,val endMinute:Float)

open class WeekCalendarView(context:Context,preferenceName:String="week_view_v15"):View(context){
    var overviewMode=false;set(value){field=value;updateAccessibilitySummary();invalidate()}
    var magnifiedMode=false;set(value){field=value;updateAccessibilitySummary();invalidate()}
    var lensWindow:WeekVisibleWindow?=null;set(value){field=value;invalidate()}
    var onVisibleWindowChanged:(WeekVisibleWindow)->Unit={}
    var onLensMove:(Int,Float)->Unit={_,_->}
    var onWeekEdge:(Int)->Unit={}
    var surfaceOpacity=1f;set(value){field=value.coerceIn(0f,1f);invalidate()}
    /** Zero hides only the in-canvas date row; all-day rows and timed geometry remain. */
    var foldedHeaderHeightDp:Float?=null;set(value){field=value?.coerceAtLeast(0f);invalidate()}
    /** Used on API 26–30. The small cached bitmap remains a visual-only projection. */
    var softwareBlurDp:Float=0f;set(value){field=value.coerceIn(0f,12f);blurredBitmap=null;invalidate()}
    var onDragPreview:(CalendarDragPreview?)->Unit={}
    /** Called once when a deliberate drag crosses the displayed week's edge. */
    var onDragWeekEdge:(Int)->Unit={direction->weekStart=weekStart.plusWeeks(direction.toLong())}
    /** Called after ownership ends, before onMove on a committed drop. */
    var onDragFinished:(Boolean)->Unit={}
    var externalDragPreview:CalendarDragPreview?=null;set(value){field=value;invalidate()}
    internal var gestureOwner=CalendarGestureOwner.IDLE;private set
    private var overviewStart=600f
    private var overviewEnd=1200f
    internal fun overviewRange()=overviewStart to overviewEnd
    private fun updateOverviewRange(){val range=CalendarInteractionPolicy.overviewRange(items,weekStart,zone);overviewStart=minOf(overviewStart,range.first);overviewEnd=maxOf(overviewEnd,range.second)}
    fun revealWindow(window:WeekVisibleWindow){overviewStart=minOf(overviewStart,window.startMinute).coerceAtLeast(0f);overviewEnd=maxOf(overviewEnd,window.endMinute).coerceAtMost(1440f);invalidate()}
    var selectedDate:LocalDate?=null;set(value){field=value;updateAccessibilitySummary();invalidate()}
    var selectedMinute:Int?=null
    var selectedItemId:String?=null
    private var pendingFocus:Pair<LocalDate,Float>?=null
    var onDay:(LocalDate)->Unit={}
    companion object {
        const val MIN_HOUR_DP=WeekLayoutPolicy.MIN_HOUR_DP
        const val DEFAULT_HOUR_DP=WeekLayoutPolicy.DEFAULT_HOUR_DP
        const val MAX_HOUR_DP=WeekLayoutPolicy.MAX_HOUR_DP
        private const val GESTURE_LOG_TAG="AlarmCalendarGesture"
        internal const val WEEK_EDGE_DWELL_MS=280L
    }
    var weekStart:LocalDate=LocalDate.now();set(value){if(field!=value){overviewStart=600f;overviewEnd=1200f};field=value;dayOffset=dayOffset.coerceIn(0,(7-visibleDayCount()).coerceAtLeast(0));updateOverviewRange();updateAccessibilitySummary();invalidate()}
    /** Explicit Today navigation must reveal the selected day even if a prior
     * narrow-screen horizontal swipe persisted an offset within this week. */
    fun focusDate(date:LocalDate,moveToNow:Boolean=false,minute:Float?=null){
        pendingFocus=null
        val index=(date.toEpochDay()-weekStart.toEpochDay()).toInt()
        selectedDate=date
        dayOffset=index.coerceIn(0,(7-visibleDayCount()).coerceAtLeast(0))
        if(moveToNow&&!overviewMode){
            val target=minute?:LocalTime.now().let{(it.hour*60+it.minute).toFloat()}
            if(height<=timedTop())pendingFocus=date to target else centerWindow(dayOffset,target)
        }
        persistViewport();invalidate()
    }
    fun changeZoom(factor:Float){
        if(overviewMode)return
        val anchor=verticalScrollPx/hourHeightPx()
        hourDp=WeekLayoutPolicy.clampZoom(hourDp*factor)
        verticalScrollPx=(anchor*hourHeightPx()).coerceIn(0f,maxScroll());persistViewport();invalidate()
    }
    fun visibleWindow():WeekVisibleWindow {
        val start=scrollOffset()/hourHeightPx()*60f
        return WeekVisibleWindow(dayOffset,start,(start+(height-timedTop()).coerceAtLeast(0f)/hourHeightPx()*60f).coerceAtMost(1440f))
    }
    /** Pure local navigation; never a schedule mutation. */
    fun moveWindow(day:Int,startMinute:Float){
        dayOffset=day.coerceIn(0,(7-visibleDayCount()).coerceAtLeast(0))
        verticalScrollPx=(startMinute/60f*hourHeightPx()).coerceIn(0f,maxScroll())
        selectedDate=weekStart.plusDays(dayOffset.toLong());notifyVisibleWindow();invalidate()
    }
    fun centerWindow(day:Int,minute:Float){val span=visibleWindow().let{it.endMinute-it.startMinute};moveWindow(day,minute-span/2f);saveViewport()}
    fun saveViewport()=persistViewport()
    var items:List<ControlCenterItem> = emptyList();set(value){field=value;updateOverviewRange();updateAccessibilitySummary();notifyVisibleWindow();invalidate()}
    var palette=SemanticPalette(CalendarAppearancePreferences.DEFAULT_EVENT,CalendarAppearancePreferences.DEFAULT_REMINDER,CalendarAppearancePreferences.DEFAULT_URGENT_EVENT,CalendarAppearancePreferences.DEFAULT_URGENT_REMINDER);set(value){field=value;invalidate()}
    var onItem:(ControlCenterItem)->Unit={};var onEmpty:(LocalDate,LocalTime)->Unit={_,_->};var onNavigate:(Int)->Unit={};var onDayNavigate:(Int)->Unit={}
    var onViewSwipe:(Int)->Unit={}
    var onMove:(ControlCenterItem,LocalDate,LocalTime)->Unit={_,_,_->}
    var onViewportChanged:(Float,Int)->Unit={_,_->}
    private val prefs=context.getSharedPreferences(preferenceName,Context.MODE_PRIVATE)
    private val paint=Paint(Paint.ANTI_ALIAS_FLAG);private val hits=mutableListOf<ItemHit>();private val zone=ZoneId.systemDefault()
    private var blurredBitmap:android.graphics.Bitmap?=null
    private val priorityIcons by lazy{(1..2).associateWith{BitmapFactory.decodeResource(resources,PriorityArtwork.drawable(it,isDark()))}}
    private val initialViewport=loadInitialViewport(preferenceName)
    private var hourDp=initialViewport.first
    private var verticalScrollPx=initialViewport.second
    private var dayOffset=prefs.getInt("day_offset",0)
    private val slop=ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private var downX=0f;private var downY=0f;private var lastX=0f;private var lastY=0f;private var axis=0
    private var dragged:ControlCenterItem?=null;private var dragX=0f;private var dragY=0f;private var candidateDay=0;private var candidateMinute=0
    private var candidateDate=LocalDate.now()
    private var dragOriginWeek=LocalDate.now()
    private var dragOriginDayOffset=0
    private var dragOriginSelectedDate:LocalDate?=null
    private var dragOriginalMinute=0
    private var dragEdgeDirection=0
    private var dragEdgeEnteredAt=0L
    private var dragEdgeArmed=true
    private var dragGrabMinute=0
    private var dragMoved=false
    private var dragInitialY=0f
    private var dragPointerId=0
    private var swallowPointerTail=false
    private var movingLens=false
    private var lensGrabMinute=0f
    private var lensX=0f;private var lensY=0f;private var lastWeekEdgeAt=0L

    /**
     * The first linked-pane build reused an older Week zoom preference. On the
     * cover display that could restore at 40 dp/hour, making the supposed Daily
     * magnifier less detailed than its Week overview. Migrate that stale value
     * once while preserving the same wall-clock scroll anchor. Subsequent user
     * zoom choices, including a deliberate zoom-out, remain untouched.
     */
    private fun loadInitialViewport(preferenceName:String):Pair<Float,Float>{
        val isLinkedLens=preferenceName=="week_lens_v1"
        val defaultHour=if(isLinkedLens)144f else DEFAULT_HOUR_DP
        val savedHour=prefs.getFloat("hour_dp",defaultHour).coerceIn(MIN_HOUR_DP,MAX_HOUR_DP)
        val savedScroll=prefs.getFloat("scroll_px",dp(if(isLinkedLens)9 else 6)*savedHour).coerceAtLeast(0f)
        if(!isLinkedLens||prefs.getBoolean("magnifier_zoom_v2",false))return savedHour to savedScroll
        val migratedHour=if(savedHour<96f)144f else savedHour
        val migratedScroll=if(savedHour>0f)savedScroll/savedHour*migratedHour else savedScroll
        prefs.edit().putFloat("hour_dp",migratedHour).putFloat("scroll_px",migratedScroll).putBoolean("magnifier_zoom_v2",true).apply()
        return migratedHour to migratedScroll
    }
    private fun dragMinuteAt(y:Float):Int {
        if(dragged?.allDay==true)return 0
        val raw=minuteAt(y)-dragGrabMinute
        val step=if(hourDp>=200f)5 else 15
        return (dragOriginalMinute+((raw-dragOriginalMinute).toFloat()/step).roundToInt()*step).coerceIn(0,1439)
    }
    /** One day per edge entry; remaining at the edge cannot run through a week. */
    private fun maybeAdvanceDragDay(now:Long):Boolean {
        if(!magnifiedMode||dragged==null||!dragMoved)return false
        val edge=when{dragX<gutter()+dp(28)->-1;dragX>width-dp(28)->1;else->0}
        if(edge==0){
            if(dragX>gutter()+dp(58)&&dragX<width-dp(58))dragEdgeArmed=true
            dragEdgeDirection=0
            return false
        }
        if(!dragEdgeArmed)return false
        if(edge!=dragEdgeDirection){dragEdgeDirection=edge;dragEdgeEnteredAt=now;return false}
        if(now-dragEdgeEnteredAt<550)return false
        dragEdgeArmed=false;dragEdgeDirection=0
        candidateDate=candidateDate.plusDays(edge.toLong())
        if(candidateDate<weekStart||candidateDate>weekStart.plusDays(6))onDragWeekEdge(edge)
        candidateDay=(candidateDate.toEpochDay()-weekStart.toEpochDay()).toInt()
        dayOffset=candidateDay.coerceIn(0,6)
        selectedDate=candidateDate
        notifyVisibleWindow()
        return true
    }
    private val lensScroll=object:Runnable{override fun run(){
        if(!movingLens)return
        val span=overviewEnd-overviewStart
        val shift=when{lensY<timedTop()+dp(18)->-10f;lensY>height-dp(18)->10f;else->0f}
        if(shift!=0f){overviewStart=(overviewStart+shift).coerceIn(0f,1440f-span);overviewEnd=overviewStart+span;onLensMove(dayAt(lensX),minuteAt(lensY)-lensGrabMinute);invalidate()}
        val edge=when{lensX>width-dp(6)->1;lensX<gutter()+dp(6)->-1;else->0}
        val now=android.os.SystemClock.uptimeMillis()
        if(edge!=0&&now-lastWeekEdgeAt>=WEEK_EDGE_DWELL_MS){lastWeekEdgeAt=now;onWeekEdge(edge)}
        postDelayed(this,48)
    }}
    private val dragScroll=object:Runnable{override fun run(){
        if(dragged==null)return
        val before=verticalScrollPx;autoScroll(dragX,dragY)
        if(before!=verticalScrollPx){dragMoved=true;notifyVisibleWindow()}
        val advanced=maybeAdvanceDragDay(android.os.SystemClock.uptimeMillis())
        if(dragMoved){val minute=dragMinuteAt(dragY);if(minute!=candidateMinute||advanced||before!=verticalScrollPx){candidateMinute=minute;emitDragPreview();invalidate()}}
        postDelayed(this,32)
    }}
    private val scale=ScaleGestureDetector(context,object:ScaleGestureDetector.SimpleOnScaleGestureListener(){
        private var anchorMinute=0f
        override fun onScaleBegin(d:ScaleGestureDetector):Boolean{if(overviewMode||gestureOwner==CalendarGestureOwner.EVENT_DRAG)return false;anchorMinute=((d.focusY-timedTop()+verticalScrollPx)/hourHeightPx()*60f).coerceIn(0f,1440f);axis=3;gestureOwner=CalendarGestureOwner.DAILY_ZOOM;return true}
        override fun onScale(d:ScaleGestureDetector):Boolean{val next=WeekLayoutPolicy.clampZoom(hourDp*d.scaleFactor);if(next!=hourDp){hourDp=next;verticalScrollPx=(anchorMinute/60f*hourHeightPx()-(d.focusY-timedTop())).coerceIn(0f,maxScroll());notifyVisibleWindow();invalidate()};return true}
        override fun onScaleEnd(d:ScaleGestureDetector){persistViewport()}
    })
    private val detector=GestureDetector(context,object:GestureDetector.SimpleOnGestureListener(){
        override fun onDown(e:MotionEvent)=true
        override fun onSingleTapUp(e:MotionEvent):Boolean{if(dragged!=null)return true;performClick();val hit=hits.filter{it.rect.contains(e.x,e.y)}.minByOrNull{abs(it.rect.centerY()-e.y)};if(android.util.Log.isLoggable(GESTURE_LOG_TAG,android.util.Log.DEBUG)){val bounds=hits.joinToString(";"){"${it.rect.left.roundToInt()},${it.rect.top.roundToInt()},${it.rect.right.roundToInt()},${it.rect.bottom.roundToInt()}"};android.util.Log.d(GESTURE_LOG_TAG,"tap x=${e.x.roundToInt()} y=${e.y.roundToInt()} hits=${hits.size} matched=${hit!=null} bounds=$bounds")};hit?.let{onItem(it.item);return true};if(headerHeightPx()>0&&e.x>=gutter()&&e.y<headerHeightPx()){onDay(weekStart.plusDays(dayAt(e.x).toLong()));return true};if(e.x<gutter()||e.y<timedTop())return true;val day=dayAt(e.x);val minute=snapMinute(minuteAt(e.y));onEmpty(weekStart.plusDays(day.toLong()),LocalTime.of(minute/60,minute%60));return true}
        override fun onDoubleTap(e:MotionEvent):Boolean{if(overviewMode)return true;changeZoom((if(magnifiedMode)144f else DEFAULT_HOUR_DP)/hourDp);return true}
        override fun onLongPress(e:MotionEvent){if(!magnifiedMode||scale.isInProgress||axis!=0)return;hits.filter{it.rect.contains(e.x,e.y)}.minByOrNull{abs(it.rect.centerY()-e.y)}?.let{dragged=it.item;gestureOwner=CalendarGestureOwner.EVENT_DRAG;dragX=e.x;dragY=e.y;dragInitialY=e.y;dragMoved=false;dragOriginWeek=weekStart;dragOriginDayOffset=dayOffset;dragOriginSelectedDate=selectedDate;candidateDay=dateIndex(it.item);val original=Instant.ofEpochMilli(it.item.startEpochMs).atZone(zone);candidateDate=original.toLocalDate();candidateMinute=original.hour*60+original.minute;dragOriginalMinute=candidateMinute;dragGrabMinute=minuteAt(e.y)-candidateMinute;dragEdgeDirection=0;dragEdgeArmed=true;emitDragPreview();performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);parent?.requestDisallowInterceptTouchEvent(true);removeCallbacks(dragScroll);postDelayed(dragScroll,32);invalidate()}}
    })
    init{isClickable=true;isLongClickable=true;updateAccessibilitySummary()}
    override fun onMeasure(widthMeasureSpec:Int,heightMeasureSpec:Int){setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec),MeasureSpec.getSize(heightMeasureSpec))}
    override fun invalidate(){blurredBitmap=null;super.invalidate()}
    override fun invalidate(left:Int,top:Int,right:Int,bottom:Int){blurredBitmap=null;super.invalidate(left,top,right,bottom)}
    override fun draw(canvas:Canvas){
        val radiusDp=softwareBlurDp
        if(android.os.Build.VERSION.SDK_INT>=31||radiusDp<=0f||width<=0||height<=0){super.draw(canvas);return}
        val scale=.25f
        val bitmap=blurredBitmap?.takeIf{!it.isRecycled&&it.width==(width*scale).toInt().coerceAtLeast(1)&&it.height==(height*scale).toInt().coerceAtLeast(1)}
            ?:run{
                val w=(width*scale).toInt().coerceAtLeast(1);val h=(height*scale).toInt().coerceAtLeast(1)
                val raw=android.graphics.Bitmap.createBitmap(w,h,android.graphics.Bitmap.Config.ARGB_8888)
                val off=Canvas(raw);off.scale(scale,scale);super.draw(off)
                val radius=(radiusDp*resources.displayMetrics.density*scale).roundToInt().coerceAtLeast(1)
                blurredBitmap=boxBlur(raw,radius);raw.recycle();blurredBitmap!!
            }
        val save=canvas.save();canvas.drawBitmap(bitmap,null,RectF(0f,0f,width.toFloat(),height.toFloat()),null);canvas.restoreToCount(save)
    }
    private fun boxBlur(source:android.graphics.Bitmap,radius:Int):android.graphics.Bitmap{
        val w=source.width;val h=source.height;val input=IntArray(w*h);source.getPixels(input,0,w,0,0,w,h)
        val horizontal=IntArray(input.size);val output=IntArray(input.size);val diameter=radius*2+1
        for(y in 0 until h)for(x in 0 until w){var a=0;var r=0;var g=0;var b=0;for(k in -radius..radius){val c=input[y*w+(x+k).coerceIn(0,w-1)];a+=c ushr 24;r+=(c shr 16)and 255;g+=(c shr 8)and 255;b+=c and 255};horizontal[y*w+x]=((a/diameter)shl 24)or((r/diameter)shl 16)or((g/diameter)shl 8)or(b/diameter)}
        for(y in 0 until h)for(x in 0 until w){var a=0;var r=0;var g=0;var b=0;for(k in -radius..radius){val c=horizontal[(y+k).coerceIn(0,h-1)*w+x];a+=c ushr 24;r+=(c shr 16)and 255;g+=(c shr 8)and 255;b+=c and 255};output[y*w+x]=((a/diameter)shl 24)or((r/diameter)shl 16)or((g/diameter)shl 8)or(b/diameter)}
        return android.graphics.Bitmap.createBitmap(output,w,h,android.graphics.Bitmap.Config.ARGB_8888)
    }
    override fun onSizeChanged(w:Int,h:Int,oldw:Int,oldh:Int){
        dayOffset=dayOffset.coerceIn(0,(7-visibleDayCount()).coerceAtLeast(0));verticalScrollPx=verticalScrollPx.coerceIn(0f,maxScroll())
        pendingFocus?.takeIf{h>timedTop()}?.let{pendingFocus=null;focusDate(it.first,true,it.second)}
        notifyVisibleWindow();invalidate()
    }
    override fun onTouchEvent(event:MotionEvent):Boolean{
        if(swallowPointerTail){
            if(event.actionMasked==MotionEvent.ACTION_DOWN)swallowPointerTail=false
            else {if(event.actionMasked==MotionEvent.ACTION_UP||event.actionMasked==MotionEvent.ACTION_CANCEL)swallowPointerTail=false;return true}
        }
        if(externalDragPreview!=null&&dragged==null)return true
        if(overviewMode&&lensWindow!=null&&handleLensTouch(event))return true
        // An active move receives the complete stream before pinch/tap/navigation.
        // A second pointer cannot steal ownership, change date, or cancel into zoom.
        if(gestureOwner==CalendarGestureOwner.EVENT_DRAG){
            when(event.actionMasked){
                MotionEvent.ACTION_MOVE->{val pointer=event.findPointerIndex(dragPointerId);if(pointer<0){cancelGesture();swallowPointerTail=true;return true};val x=event.getX(pointer);val y=event.getY(pointer);if(abs(x-downX)>slop||abs(y-dragInitialY)>slop)dragMoved=true;dragX=x;dragY=y;if(dragMoved)candidateMinute=dragMinuteAt(y);maybeAdvanceDragDay(android.os.SystemClock.uptimeMillis());emitDragPreview();invalidate()}
                MotionEvent.ACTION_POINTER_UP->{if(event.getPointerId(event.actionIndex)==dragPointerId){cancelGesture();swallowPointerTail=true}}
                MotionEvent.ACTION_UP->finishDrag(true)
                MotionEvent.ACTION_CANCEL->cancelGesture()
            };return true
        }
        if(gestureOwner==CalendarGestureOwner.DAILY_DAY_SWIPE){
            when(event.actionMasked){
                MotionEvent.ACTION_POINTER_DOWN->{cancelDailySwipe();scale.onTouchEvent(event);detector.onTouchEvent(event);return true}
                MotionEvent.ACTION_MOVE->{if(abs(event.y-downY)>dp(32)){cancelDailySwipe();return true};return true}
                MotionEvent.ACTION_UP->{val dx=event.x-downX;val dy=abs(event.y-downY);gestureOwner=CalendarGestureOwner.IDLE;axis=0;parent?.requestDisallowInterceptTouchEvent(false);if(abs(dx)>=dp(48)&&dy<dp(32))onDayNavigate(if(dx>0)-1 else 1);return true}
                MotionEvent.ACTION_CANCEL->{cancelDailySwipe();return true}
            }
        }
        // Lock the one-pointer Daily swipe before GestureDetector can deliver a
        // tap or long press from this stream. EVENT_DRAG is checked above.
        if(magnifiedMode&&event.actionMasked==MotionEvent.ACTION_MOVE&&event.pointerCount==1&&gestureOwner==CalendarGestureOwner.LONG_PRESS_PENDING){
            val dx=event.x-downX;val dy=event.y-downY
            if(abs(dx)>slop&&abs(dx)>1.5f*abs(dy)){
                val cancel=MotionEvent.obtain(event);cancel.action=MotionEvent.ACTION_CANCEL;detector.onTouchEvent(cancel);cancel.recycle()
                axis=2;gestureOwner=CalendarGestureOwner.DAILY_DAY_SWIPE;lastX=event.x;lastY=event.y;return true
            }
        }
        if(event.actionMasked==MotionEvent.ACTION_POINTER_DOWN&&gestureOwner==CalendarGestureOwner.LONG_PRESS_PENDING){detector.onTouchEvent(event);scale.onTouchEvent(event);return true}
        scale.onTouchEvent(event);detector.onTouchEvent(event)
        when(event.actionMasked){
            MotionEvent.ACTION_DOWN->{dragPointerId=event.getPointerId(0);downX=event.x;downY=event.y;lastX=event.x;lastY=event.y;axis=0;gestureOwner=CalendarGestureOwner.LONG_PRESS_PENDING;parent?.requestDisallowInterceptTouchEvent(true)}
            MotionEvent.ACTION_MOVE->{
                if(scale.isInProgress)return true
                val dx=event.x-lastX;val dy=event.y-lastY;if(axis==0&&(abs(event.x-downX)>slop||abs(event.y-downY)>slop))axis=if(abs(event.x-downX)>abs(event.y-downY)*1.2f)2 else 1
                if(axis==1&&!overviewMode){gestureOwner=CalendarGestureOwner.DAILY_SCROLL;verticalScrollPx=(verticalScrollPx-dy).coerceIn(0f,maxScroll());notifyVisibleWindow();invalidate()}
                lastX=event.x;lastY=event.y
            }
            MotionEvent.ACTION_UP->{
                removeCallbacks(dragScroll)
                if(axis==2&&!magnifiedMode){val delta=event.x-downX;if(abs(delta)>dp(48)){if(downY<timedTop())onViewSwipe(if(delta<0)1 else -1) else {val max=(7-visibleDayCount()).coerceAtLeast(0);if(delta<0&&dayOffset<max)dayOffset++ else if(delta>0&&dayOffset>0)dayOffset-- else onNavigate(if(delta<0)1 else -1);persistViewport();invalidate()}}}
                persistViewport();axis=0;gestureOwner=CalendarGestureOwner.IDLE;parent?.requestDisallowInterceptTouchEvent(false)
            }
            MotionEvent.ACTION_CANCEL->cancelGesture()
        };return true
    }
    override fun performClick():Boolean{super.performClick();return true}
    private fun cancelDailySwipe(){gestureOwner=CalendarGestureOwner.IDLE;axis=0;parent?.requestDisallowInterceptTouchEvent(false)}
    private fun finishDrag(drop:Boolean){
        val item=dragged?:return
        val commit=drop&&dragMoved
        val date=candidateDate;val minute=candidateMinute
        removeCallbacks(dragScroll);removeCallbacks(lensScroll)
        dragged=null;dragMoved=false;axis=0;gestureOwner=CalendarGestureOwner.IDLE
        parent?.requestDisallowInterceptTouchEvent(false)
        if(!commit){weekStart=dragOriginWeek;dayOffset=dragOriginDayOffset;selectedDate=dragOriginSelectedDate;notifyVisibleWindow();onDragPreview(null)}
        invalidate()
        onDragFinished(commit)
        if(commit){performHapticFeedback(HapticFeedbackConstants.CONFIRM);onMove(item,date,LocalTime.of(minute/60,minute%60))}
    }
    fun cancelGesture(){
        if(dragged!=null){finishDrag(false);return}
        removeCallbacks(dragScroll);removeCallbacks(lensScroll);movingLens=false;axis=0;gestureOwner=CalendarGestureOwner.IDLE
        onDragPreview(null);parent?.requestDisallowInterceptTouchEvent(false);invalidate()
    }
    override fun onDetachedFromWindow(){saveViewport();cancelGesture();super.onDetachedFromWindow()}
    override fun onDraw(canvas:Canvas){
        super.onDraw(canvas);hits.clear();canvas.drawColor((backgroundColor() and 0x00ffffff) or ((surfaceOpacity*255).toInt() shl 24));val count=visibleDayCount();val dayWidth=(width-gutter())/count
        val preview=dragPreviewForDraw()
        val projected=preview?.let(::projectedItem)
        val renderItems=if(projected==null)items else items.filterNot{it.stableId==projected.stableId}+projected
        fun originalFor(item:ControlCenterItem)=if(projected!=null&&item.stableId==projected.stableId)preview!!.item else item
        paint.style=Paint.Style.FILL;paint.color=headerColor();canvas.drawRect(gutter(),0f,width.toFloat(),timedTop(),paint)
        paint.strokeWidth=dp(1);paint.color=gridColor()
        for(hour in 0..24){val y=timedTop()+hour*hourHeightPx()-scrollOffset();if(y in timedTop()-1..height.toFloat()+1){paint.color=gridColor();canvas.drawLine(gutter(),y,width.toFloat(),y,paint);if(hour<24)paintText(canvas,String.format(Locale.US,"%d%s",if(hour%12==0)12 else hour%12,if(hour<12)"a" else "p"),sp(10),mutedColor(),dp(4),y+dp(4))}}
        paint.color=gridColor()
        for(column in 0..count){val x=gutter()+column*dayWidth;canvas.drawLine(x,0f,x,height.toFloat(),paint)}
        val headerHeight=headerHeightPx()
        if(headerHeight>0){
            selectedDate?.let{date->val column=(date.toEpochDay()-weekStart.toEpochDay()).toInt()-dayOffset;if(column in 0 until count){paint.color=accentColor();canvas.drawRect(gutter()+column*dayWidth,headerHeight-dp(15),gutter()+(column+1)*dayWidth,headerHeight-dp(12),paint)}}
            for(column in 0 until count){val day=dayOffset+column;val date=weekStart.plusDays(day.toLong());val x=gutter()+column*dayWidth+dp(6);paintText(canvas,date.dayOfWeek.name.take(3),sp(11),mutedColor(),x,headerHeight-dp(42),true);if(date==LocalDate.now()){paint.color=accentColor();canvas.drawCircle(x+dp(9),headerHeight-dp(25),dp(14),paint)};paintText(canvas,date.dayOfMonth.toString(),sp(18),if(date==LocalDate.now())backgroundColor() else primaryColor(),x,headerHeight-dp(8),true)}
        }
        val allDay=renderItems.filter{it.allDay&&dateIndex(it) in dayOffset until dayOffset+count}.groupBy(::dateIndex)
        val allDayTop=allDayTopPx()
        allDay.forEach{(day,rows)->val column=day-dayOffset;rows.take(2).forEachIndexed{index,item->val left=gutter()+column*dayWidth+dp(3);drawChip(canvas,RectF(left,allDayTop+index*dp(27),left+dayWidth-dp(6),allDayTop+dp(23)+index*dp(27)),item,true,originalFor(item))}}
        val visible=renderItems.filter{!it.allDay&&dateIndex(it) in dayOffset until dayOffset+count}
        for(day in dayOffset until dayOffset+count){
            val dayItems=visible.filter{dateIndex(it)==day}
            // Measure populated content, not a made-up reminder duration. Two
            // layout passes also reserve enough space when overlap narrows text.
            var lanes=CalendarLayoutLogic.overlapping(dayItems,pointMinutes={ceil(reminderHeight(it,dayWidth-dp(9))/hourHeightPx()*60f).toInt()})
            val laneCounts=lanes.associate{it.item.stableId to it.laneCount}
            lanes=CalendarLayoutLogic.overlapping(dayItems,pointMinutes={ceil(reminderHeight(it,(dayWidth-dp(6))/(laneCounts[it.stableId]?:1)-dp(3))/hourHeightPx()*60f).toInt()})
            lanes.forEach{entry->
            val start=Instant.ofEpochMilli(entry.item.startEpochMs).atZone(zone);val duration=CalendarInteractionPolicy.durationMinutes(entry.item)
            // A point-in-time reminder keeps precise top alignment but receives a
            // readable visual body; its independent 48dp hit rect remains larger.
            val top=timedTop()+(start.hour*60+start.minute)/60f*hourHeightPx()-scrollOffset()
            val visualHeight=if(entry.item.entityKind==com.openai.alarmcompanion.core.ScheduleEntityKind.REMINDER)reminderHeight(entry.item,(dayWidth-dp(6))/entry.laneCount-dp(3)) else (duration/60f*hourHeightPx()).coerceAtLeast(dp(2))
            val bottom=top+visualHeight
            if(bottom>=timedTop()&&top<=height){val laneWidth=(dayWidth-dp(6))/entry.laneCount;val left=gutter()+(day-dayOffset)*dayWidth+dp(3)+entry.lane*laneWidth;drawChip(canvas,RectF(left,maxOf(top,timedTop()),left+laneWidth-dp(3),bottom),entry.item,false,originalFor(entry.item))}
        }}
        val now=java.time.ZonedDateTime.now(zone);val today=(now.toLocalDate().toEpochDay()-weekStart.toEpochDay()).toInt()
        if(today in dayOffset until dayOffset+count){paint.color=Color.rgb(244,63,94);paint.strokeWidth=dp(2);val y=timedTop()+(now.hour*60+now.minute)/60f*hourHeightPx()-scrollOffset();if(y>=timedTop()&&y<=height){val col=today-dayOffset;canvas.drawCircle(gutter()+col*dayWidth,y,dp(3),paint);canvas.drawLine(gutter()+col*dayWidth,y,gutter()+(col+1)*dayWidth,y,paint)}}
        if(overviewMode)lensWindow?.let{window->
            val lens=RectF(gutter()+window.day*dayWidth+dp(1),timedTop()+window.startMinute/60f*hourHeightPx()-scrollOffset(),gutter()+(window.day+1)*dayWidth-dp(1),timedTop()+window.endMinute/60f*hourHeightPx()-scrollOffset())
            canvas.save();canvas.clipRect(gutter(),timedTop(),width.toFloat(),height.toFloat())
            paint.color=accentColor();paint.alpha=28;canvas.drawRoundRect(lens,dp(6),dp(6),paint);paint.alpha=255
            paint.style=Paint.Style.STROKE;paint.strokeWidth=dp(2);canvas.drawRoundRect(lens,dp(6),dp(6),paint);paint.style=Paint.Style.FILL
            canvas.drawCircle(lens.right,lens.centerY(),dp(3),paint)
            canvas.restore()
        }
        dragged?.let{drawDragPreview(canvas,it,count,dayWidth)}
        if(overviewMode)externalDragPreview?.let{drawGuides(canvas,it,count,dayWidth)}
        // Keep narrow-window context in the time gutter so it never collides
        // with a day header. Horizontal navigation is also announced to TalkBack.
        if(count<7&&!magnifiedMode){paintText(canvas,"${dayOffset+1}–${dayOffset+count}",sp(10),mutedColor(),dp(4),dp(35),true,gutter()-dp(6))}
    }
    private fun notePreview(item:ControlCenterItem):String? =
        if(item.notesPreview=="title") {
            item.noteTitle?.takeIf{it.isNotEmpty()} ?: "Notes".takeIf{!item.notes.isNullOrEmpty()}
        } else item.notes?.takeIf{it.isNotEmpty()}

    private fun drawChip(canvas:Canvas,rect:RectF,item:ControlCenterItem,allDay:Boolean,hitItem:ControlCenterItem=item){
        val fill=palette.calendarSurface(item,isDark())
        paint.style=Paint.Style.FILL;paint.color=fill;canvas.drawRoundRect(rect,dp(9),dp(9),paint)
        paint.color=palette.color(item);canvas.drawRoundRect(RectF(rect.left+dp(2),rect.top+dp(5),rect.left+dp(5),rect.bottom-dp(5)),dp(2),dp(2),paint)
        val urgency=PriorityArtwork.urgency(item.mode);val priorityStroke=palette.priorityStrokeDp(urgency);if(priorityStroke>0){paint.style=Paint.Style.STROKE;paint.strokeWidth=dp(priorityStroke);paint.color=palette.priorityAccent(urgency);canvas.drawRoundRect(rect,dp(9),dp(9),paint);paint.style=Paint.Style.FILL}
        val hit=RectF(rect);val target=dp(if(overviewMode)20 else 44);if(hit.height()<target){val grow=(target-hit.height())/2;hit.top-=grow;hit.bottom+=grow};hits+=ItemHit(hit,hitItem)
        val available=rect.height()
        if(item.entityKind==com.openai.alarmcompanion.core.ScheduleEntityKind.REMINDER){paint.color=palette.priorityAccent(urgency).takeUnless{it==Color.TRANSPARENT}?:palette.readableText(palette.color(item));canvas.drawCircle(rect.left+dp(7),rect.top,dp(4),paint)}
        val showPriorityIcon=rect.width()>=dp(60)&&available>=dp(28)&&urgency>0;val iconSpace=if(showPriorityIcon)dp(if(urgency>=2)26 else 20) else 0f
        val horizontalInset=dp(if(overviewMode)6 else 10)
        val textWidth=(rect.width()-horizontalInset-iconSpace).toInt().coerceAtLeast(1)
        val hasMetadata=!allDay&&available>=dp(54)
        val titlePaint=android.text.TextPaint(Paint.ANTI_ALIAS_FLAG).apply{color=palette.readableText(fill);textSize=sp(if(overviewMode)9 else if(magnifiedMode)15 else 12);typeface=android.graphics.Typeface.DEFAULT_BOLD}
        val titleHeight=(available-dp(if(hasMetadata)20 else 8)).coerceAtLeast(0f)
        val lineHeight=titlePaint.fontSpacing
        val lines=(titleHeight/lineHeight).toInt().coerceIn(1,if(magnifiedMode)8 else 4)
        val preview=notePreview(item)
        val title=item.title+(if(!overviewMode&&preview!=null)"\n$preview" else "")
        val layout=android.text.StaticLayout.Builder.obtain(title,0,title.length,titlePaint,textWidth)
            .setMaxLines(lines).setEllipsize(android.text.TextUtils.TruncateAt.END).setIncludePad(false).build()
        if(available>=dp(15)){
            canvas.save();canvas.clipRect(rect);canvas.translate(rect.left+dp(if(overviewMode)4 else 5),rect.top+dp(4));layout.draw(canvas);canvas.restore()
        }
        if(hasMetadata){val time=Instant.ofEpochMilli(item.startEpochMs).atZone(zone).format(DateTimeFormatter.ofPattern("h:mm a",Locale.US));paintText(canvas,time,sp(10),palette.readableText(fill),rect.left+dp(5),rect.top+dp(8)+layout.height+sp(10),false,rect.width()-dp(10))}
        if(showPriorityIcon)priorityIcons[urgency]?.let{bitmap->val size=dp(if(urgency>=2)22 else 16);canvas.drawBitmap(bitmap,null,RectF(rect.right-size-dp(3),rect.top+dp(3),rect.right-dp(3),rect.top+dp(3)+size),null)}
    }
    private fun drawDragPreview(canvas:Canvas,item:ControlCenterItem,count:Int,dayWidth:Float){
        if(!item.allDay)drawGuides(canvas,CalendarDragPreview(item,candidateDay,candidateMinute.toFloat(),candidateMinute+CalendarInteractionPolicy.durationMinutes(item),candidateDate),count,dayWidth)
        val column=(candidateDay-dayOffset).coerceIn(0,count-1);val y=timedTop()+candidateMinute/60f*hourHeightPx()-scrollOffset();val left=gutter()+column*dayWidth+dp(3)
        paint.color=accentColor();paint.strokeWidth=dp(3);canvas.drawLine(left,y,left+dayWidth-dp(6),y,paint)
        // A full-width floating label stays readable even in a 7-day overview.
        val boxWidth=minOf(dp(260),width-dp(16));val boxLeft=(left-boxWidth/3).coerceIn(dp(8),width-boxWidth-dp(8));val boxTop=(y-dp(62)).coerceIn(timedTop(),(height-dp(60)).coerceAtLeast(timedTop()))
        paint.color=Color.rgb(30,41,59);canvas.drawRoundRect(RectF(boxLeft,boxTop,boxLeft+boxWidth,boxTop+dp(54)),dp(12),dp(12),paint)
        val label="${candidateDate.format(DateTimeFormatter.ofPattern("EEE, MMM d",Locale.US))}"+(if(item.allDay)" · All day" else " · ${LocalTime.of(candidateMinute/60,candidateMinute%60).format(DateTimeFormatter.ofPattern("h:mm a",Locale.US))}")
        paintText(canvas,label,sp(14),Color.rgb(94,234,212),boxLeft+dp(12),boxTop+dp(21),true,boxWidth-dp(24))
        paintText(canvas,item.title,sp(12),Color.WHITE,boxLeft+dp(12),boxTop+dp(41),false,boxWidth-dp(24))
    }
    private fun reminderHeight(item:ControlCenterItem,width:Float):Float {
        if(overviewMode)return dp(32)
        val p=android.text.TextPaint(Paint.ANTI_ALIAS_FLAG).apply{textSize=sp(if(magnifiedMode)15 else 12);typeface=android.graphics.Typeface.DEFAULT_BOLD}
        val preview=notePreview(item)
        val text=item.title+(if(preview!=null)"\n$preview" else "")
        val maxLines=if(preview==null)2 else 4
        val layout=android.text.StaticLayout.Builder.obtain(text,0,text.length,p,(width-dp(38)).toInt().coerceAtLeast(1)).setMaxLines(maxLines).setEllipsize(android.text.TextUtils.TruncateAt.END).setIncludePad(false).build()
        return (minOf(layout.height.toFloat(),ceil(p.fontSpacing*maxLines))+dp(24)).coerceAtLeast(dp(40))
    }
    private fun dragPreviewForDraw():CalendarDragPreview?=dragged?.let{CalendarDragPreview(it,candidateDay,candidateMinute.toFloat(),candidateMinute+CalendarInteractionPolicy.durationMinutes(it),candidateDate)}?:externalDragPreview
    private fun projectedItem(preview:CalendarDragPreview):ControlCenterItem {
        val item=preview.item
        val date=preview.date?:weekStart.plusDays(preview.day.toLong())
        if(item.allDay){
            val originalStart=Instant.ofEpochMilli(item.startEpochMs).atZone(zone).toLocalDate()
            val originalEnd=Instant.ofEpochMilli(item.endEpochMs.coerceAtLeast(item.startEpochMs)).atZone(zone).toLocalDate()
            val days=java.time.temporal.ChronoUnit.DAYS.between(originalStart,originalEnd).coerceAtLeast(1)
            return item.copy(startEpochMs=date.atStartOfDay(zone).toInstant().toEpochMilli(),
                endEpochMs=date.plusDays(days).atStartOfDay(zone).toInstant().toEpochMilli())
        }
        val minute=preview.startMinute.toInt().coerceIn(0,1439)
        val start=date.atTime(minute/60,minute%60).atZone(zone).toInstant()
        val end=if(item.entityKind==com.openai.alarmcompanion.core.ScheduleEntityKind.REMINDER)start
            else start.plusMillis((item.endEpochMs-item.startEpochMs).coerceAtLeast(0))
        return item.copy(startEpochMs=start.toEpochMilli(),endEpochMs=end.toEpochMilli())
    }
    private fun emitDragPreview(){dragged?.let{onDragPreview(CalendarDragPreview(it,candidateDay,candidateMinute.toFloat(),candidateMinute+CalendarInteractionPolicy.durationMinutes(it),candidateDate))}}
    private fun drawGuides(canvas:Canvas,preview:CalendarDragPreview,count:Int,dayWidth:Float){
        val date=preview.date?:weekStart.plusDays(preview.day.toLong())
        val day=(date.toEpochDay()-weekStart.toEpochDay()).toInt()
        if(day !in dayOffset until dayOffset+count)return
        val column=day-dayOffset;val left=gutter()+column*dayWidth+dp(2);val right=left+dayWidth-dp(4)
        val start=timedTop()+preview.startMinute/60f*hourHeightPx()-scrollOffset();val end=timedTop()+preview.endMinute/60f*hourHeightPx()-scrollOffset()
        canvas.save();canvas.clipRect(gutter(),timedTop(),width.toFloat(),height.toFloat())
        paint.color=accentColor();paint.alpha=40;canvas.drawRect(left,start,right,end,paint);paint.alpha=255;paint.strokeWidth=dp(2)
        canvas.drawLine(left,start,right,start,paint);canvas.drawLine(left,end,right,end,paint)
        val minute=preview.endMinute.toInt();val endLabel=LocalTime.of((minute/60)%24,minute%60).format(DateTimeFormatter.ofPattern("h:mm a",Locale.US))+(if(minute>=1440)" +1d" else "")
        if(!overviewMode&&end>=timedTop()&&end<=height){paintText(canvas,"Ends $endLabel",sp(12),accentColor(),left+dp(6),(end+dp(16)).coerceAtMost(height-dp(4)),true,dayWidth-dp(12))}
        canvas.restore()
    }
    private fun notifyVisibleWindow(){if(!overviewMode&&height>timedTop())onVisibleWindowChanged(visibleWindow())}

    private fun handleLensTouch(event:MotionEvent):Boolean {
        val window=lensWindow?:return false
        when(event.actionMasked){
            MotionEvent.ACTION_DOWN->{
                if(event.x<gutter()||event.y<timedTop())return false
                movingLens=true;gestureOwner=CalendarGestureOwner.WEEK_LENS;lensX=event.x;lensY=event.y;lastWeekEdgeAt=android.os.SystemClock.uptimeMillis();parent?.requestDisallowInterceptTouchEvent(true);removeCallbacks(lensScroll);postDelayed(lensScroll,48)
                val minute=minuteAt(event.y).toFloat();val inside=dayAt(event.x)==window.day&&minute in window.startMinute..window.endMinute
                lensGrabMinute=if(inside)minute-window.startMinute else (window.endMinute-window.startMinute)/2f
                onLensMove(dayAt(event.x),minute-lensGrabMinute)
            }
            MotionEvent.ACTION_MOVE->{if(!movingLens)return false;lensX=event.x;lensY=event.y;onLensMove(dayAt(event.x),minuteAt(event.y)-lensGrabMinute)}
            MotionEvent.ACTION_UP->{if(!movingLens)return false;cancelGesture();performClick();onViewportChanged(0f,window.day)}
            MotionEvent.ACTION_CANCEL->{if(!movingLens)return false;cancelGesture()}
            else->return movingLens
        }
        return true
    }
    private fun autoScroll(x:Float,y:Float){if(overviewMode)return;val edge=dp(44);if(y<timedTop()+edge)verticalScrollPx=(verticalScrollPx-dp(8)).coerceAtLeast(0f) else if(y>height-edge)verticalScrollPx=(verticalScrollPx+dp(8)).coerceAtMost(maxScroll())}
    private fun visibleDayCount():Int=if(overviewMode)7 else if(magnifiedMode)1 else WeekLayoutPolicy.visibleDays(width/resources.displayMetrics.density)
    private fun dayWidth()=(width-gutter())/visibleDayCount();private fun dayAt(x:Float)=(dayOffset+((x-gutter())/dayWidth()).toInt()).coerceIn(0,6)
    private fun dateIndex(item:ControlCenterItem)=(Instant.ofEpochMilli(item.startEpochMs).atZone(zone).toLocalDate().toEpochDay()-weekStart.toEpochDay()).toInt()
    private fun minuteAt(y:Float)=(((y-timedTop()+scrollOffset())/hourHeightPx())*60).roundToInt().coerceIn(0,1439)
    private fun snapMinute(minute:Int):Int=WeekLayoutPolicy.snapMinutes(minute,hourDp)
    private fun maxScroll()=(24*hourHeightPx()-(height-timedTop())).coerceAtLeast(0f);private fun gutter()=dp(if(overviewMode)32 else 42)
    private fun headerHeightPx()=dp(foldedHeaderHeightDp?:60f)
    private fun allDayTopPx()=(headerHeightPx()-dp(12)).coerceAtLeast(0f)
    private fun timedTop():Float{
        val hasAllDay=items.any{it.allDay}||dragPreviewForDraw()?.item?.allDay==true
        if(foldedHeaderHeightDp==null)return dp(if(hasAllDay)104 else 60)
        val header=headerHeightPx()
        return header+(if(hasAllDay)dp(if(header==0f)50 else 44) else 0f)
    }
    private fun hourHeightPx()=if(overviewMode)((height-timedTop())/((overviewEnd-overviewStart)/60f)).coerceAtLeast(1f) else dp(hourDp)
    private fun scrollOffset()=if(overviewMode)overviewStart/60f*hourHeightPx() else verticalScrollPx
    private fun persistViewport(){if(!overviewMode)prefs.edit().putFloat("hour_dp",hourDp).putFloat("scroll_px",verticalScrollPx).putInt("day_offset",dayOffset).apply();notifyVisibleWindow();onViewportChanged(hourDp,dayOffset)}
    private fun isDark()=(resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK)==Configuration.UI_MODE_NIGHT_YES
    private fun backgroundColor()=if(isDark())Color.rgb(10,17,30) else Color.rgb(248,250,252)
    private fun headerColor()=if(isDark())Color.rgb(15,23,42) else Color.rgb(241,245,249)
    private fun gridColor()=if(isDark())Color.rgb(37,49,65) else Color.rgb(226,232,238)
    private fun mutedColor()=if(isDark())Color.rgb(148,163,184) else Color.rgb(71,85,105)
    private fun primaryColor()=if(isDark())Color.WHITE else Color.rgb(15,23,42)
    private fun accentColor()=if(isDark())Color.rgb(94,234,212) else Color.rgb(13,148,136)
    private fun updateAccessibilitySummary(){val end=weekStart.plusDays(6);val format=DateTimeFormatter.ofPattern("MMMM d, yyyy",Locale.US);contentDescription=
        if(overviewMode)"Week overview, ${weekStart.format(format)} through ${end.format(format)}, ${items.size} items. Move the focus rectangle to select the Daily date and time."
        else if(magnifiedMode)"Daily calendar, ${(selectedDate?:weekStart.plusDays(dayOffset.toLong())).format(format)}. Pinch vertically to zoom. Tap an item for details or long press to move its time."
        else "Week calendar, ${weekStart.format(format)} through ${end.format(format)}, ${items.size} items. Pinch vertically to zoom. Swipe across days. Long press an item to move it."
    }
    private fun paintText(canvas:Canvas,text:String,size:Float,color:Int,x:Float,y:Float,bold:Boolean=false,maxWidth:Float=Float.MAX_VALUE){paint.textSize=size;paint.color=color;paint.typeface=if(bold)android.graphics.Typeface.DEFAULT_BOLD else android.graphics.Typeface.DEFAULT;val shown=if(paint.measureText(text)<=maxWidth)text else android.text.TextUtils.ellipsize(text,android.text.TextPaint(paint),maxWidth,android.text.TextUtils.TruncateAt.END).toString();canvas.drawText(shown,x,y,paint)}
    private fun dp(value:Int)=value*resources.displayMetrics.density;private fun dp(value:Float)=value*resources.displayMetrics.density
    private fun sp(value:Int)=TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP,value.toFloat(),resources.displayMetrics)
}

class MonthCalendarView(context:Context):View(context){
    var selectedDate:LocalDate?=null
    var month:YearMonth=YearMonth.now();set(value){field=value;updateAccessibilitySummary();invalidate()};var items:List<ControlCenterItem> = emptyList();set(value){field=value;updateAccessibilitySummary();invalidate()}
    var palette=SemanticPalette(CalendarAppearancePreferences.DEFAULT_EVENT,CalendarAppearancePreferences.DEFAULT_REMINDER,CalendarAppearancePreferences.DEFAULT_URGENT_EVENT,CalendarAppearancePreferences.DEFAULT_URGENT_REMINDER);set(value){field=value;invalidate()}
    var onItem:(ControlCenterItem)->Unit={};var onDay:(LocalDate)->Unit={};var onCreate:(LocalDate)->Unit={};var onNavigate:(Int)->Unit={};var onViewSwipe:(Int)->Unit={}
    private val paint=Paint(Paint.ANTI_ALIAS_FLAG);private val itemHits=mutableListOf<ItemHit>();private val dayRects=mutableMapOf<LocalDate,RectF>();private val zone=ZoneId.systemDefault()
    private val priorityIcons by lazy{(1..2).associateWith{BitmapFactory.decodeResource(resources,PriorityArtwork.drawable(it,isDark()))}}
    private val detector=GestureDetector(context,object:GestureDetector.SimpleOnGestureListener(){
        override fun onDown(e:MotionEvent)=true
        override fun onSingleTapUp(e:MotionEvent):Boolean{performClick();itemHits.lastOrNull{it.rect.contains(e.x,e.y)}?.let{onDay(Instant.ofEpochMilli(it.item.startEpochMs).atZone(zone).toLocalDate());return true};dayRects.entries.firstOrNull{it.value.contains(e.x,e.y)}?.let{onDay(it.key);return true};return false}
        override fun onLongPress(e:MotionEvent){dayRects.entries.firstOrNull{it.value.contains(e.x,e.y)}?.let{onCreate(it.key)}}
        override fun onFling(e1:MotionEvent?,e2:MotionEvent,velocityX:Float,velocityY:Float):Boolean{if(e1!=null&&abs(e2.x-e1.x)>dp(72)&&abs(velocityX)>abs(velocityY)){onNavigate(if(e2.x<e1.x)1 else -1);return true};return false}
    })
    init{minimumHeight=dp(570).toInt();isClickable=true;isLongClickable=true;updateAccessibilitySummary()}
    override fun onMeasure(widthMeasureSpec:Int,heightMeasureSpec:Int){
        setMeasuredDimension(
            MeasureSpec.getSize(widthMeasureSpec),
            resolveSize(dp(ProductDesign.MONTH_MIN_HEIGHT_DP).toInt(),heightMeasureSpec)
        )
    }
    override fun onTouchEvent(event:MotionEvent)=detector.onTouchEvent(event)||super.onTouchEvent(event)
    override fun performClick():Boolean{super.performClick();return true}
    override fun onDraw(canvas:Canvas){
        super.onDraw(canvas);canvas.drawColor(backgroundColor());itemHits.clear();dayRects.clear();val header=dp(36);val cellWidth=width/7f;val cellHeight=(height-header)/6f
        val days=arrayOf("S","M","T","W","T","F","S");days.forEachIndexed{i,value->text(canvas,value,sp(12),mutedColor(),i*cellWidth+cellWidth/2-dp(4),dp(23),true)}
        val dates=CalendarWindows.monthGrid(month)
        dates.forEachIndexed{index,date->val col=index%7;val row=index/7;val rect=RectF(col*cellWidth,header+row*cellHeight,(col+1)*cellWidth,header+(row+1)*cellHeight);dayRects[date]=rect;paint.style=Paint.Style.FILL
            if(date==selectedDate){paint.color=if(isDark())0xff143c3b.toInt() else 0xffe4f2ee.toInt();canvas.drawRoundRect(RectF(rect.left+dp(2),rect.top+dp(3),rect.right-dp(2),rect.bottom-dp(3)),dp(12),dp(12),paint)}
            paint.strokeWidth=dp(1);paint.color=gridColor();canvas.drawLine(rect.left,rect.top,rect.right,rect.top,paint)
            if(date==LocalDate.now()){paint.color=accentColor();canvas.drawCircle(rect.centerX(),rect.top+dp(22),dp(16),paint)}
            val number=date.dayOfMonth.toString();paint.textSize=sp(16)
            text(canvas,number,sp(16),if(date==LocalDate.now())backgroundColor() else if(date.month==month.month)primaryColor() else mutedColor(),rect.centerX()-paint.measureText(number)/2,rect.top+dp(28),date==LocalDate.now()||date==selectedDate)
            // Phone Month is an overview: unreadable fragments add no information.
            // Shapes preserve entity identity, and tapping the day opens its agenda.
            if(cellWidth<dp(80)&&cellHeight>=dp(62)){
                val rows=items.filter{Instant.ofEpochMilli(it.startEpochMs).atZone(zone).toLocalDate()==date}
                val markerCount=((cellHeight-dp(48))/dp(9)).toInt().coerceIn(0,3)
                rows.take(markerCount).forEachIndexed{marker,item->
                    paint.color=palette.color(item);val x=rect.left+dp(9);val y=rect.top+dp(48)+marker*dp(9)
                    if(item.entityKind==com.openai.alarmcompanion.core.ScheduleEntityKind.EVENT)canvas.drawRoundRect(RectF(x,y,rect.right-dp(9),y+dp(4)),dp(2),dp(2),paint)
                    else {canvas.drawCircle(x+dp(2),y+dp(2),dp(2),paint);canvas.drawRoundRect(RectF(x+dp(7),y,rect.right-dp(9),y+dp(4)),dp(2),dp(2),paint)}
                }
                if(rows.size>3&&cellHeight>=dp(90))text(canvas,"+${rows.size-3}",sp(11),mutedColor(),rect.left+dp(9),rect.top+dp(85),true,cellWidth-dp(6))
                if(rows.any{PriorityArtwork.urgency(it.mode)>=PriorityArtwork.HIGH}&&cellHeight>=dp(112))priorityIcons[PriorityArtwork.HIGH]?.let{bitmap->canvas.drawBitmap(bitmap,null,RectF(rect.centerX()-dp(10),rect.top+dp(89),rect.centerX()+dp(10),rect.top+dp(109)),null)}
                return@forEachIndexed
            }
            val dateHeader=maxOf(dp(34),sp(16)+dp(10))
            val chipHeight=maxOf(dp(ProductDesign.MONTH_ITEM_HEIGHT_DP),sp(12)+dp(8))
            val overflowReserve=sp(11)+dp(6)
            val itemLimit=if(cellWidth<dp(80))0 else ((cellHeight-dateHeader-overflowReserve)/chipHeight).toInt().coerceAtLeast(0)
            val (shown,overflow)=CalendarLayoutLogic.monthVisible(items,date,zone,itemLimit)
            shown.forEachIndexed{chip,item->
                val top=rect.top+dateHeader+chip*chipHeight
                val chipRect=RectF(rect.left+dp(3),top,rect.right-dp(3),top+chipHeight-dp(2))
                paint.style=Paint.Style.FILL;paint.color=palette.calendarSurface(item,isDark());canvas.drawRoundRect(chipRect,dp(6),dp(6),paint)
                val urgency=PriorityArtwork.urgency(item.mode);val stroke=palette.priorityStrokeDp(urgency)
                if(stroke>0){paint.style=Paint.Style.STROKE;paint.strokeWidth=dp(stroke.toInt().coerceAtLeast(1));paint.color=palette.priorityAccent(urgency);canvas.drawRoundRect(chipRect,dp(6),dp(6),paint);paint.style=Paint.Style.FILL}
                itemHits+=ItemHit(chipRect,item)
                val icon=if(item.entityKind==com.openai.alarmcompanion.core.ScheduleEntityKind.EVENT)"▣" else "●"
                val urgencySize=dp(if(urgency>=2)18 else 14)
                val urgencyIcon=priorityIcons[urgency]
                val iconSpace=if(urgencyIcon!=null)urgencySize+dp(4) else 0f
                val typeSize=minOf(sp(12),chipRect.height()-dp(6)).coerceAtLeast(dp(8))
                text(canvas,"$icon ${item.title}",typeSize,palette.readableText(palette.calendarSurface(item,isDark())),chipRect.left+dp(5),chipRect.top+(chipRect.height()+typeSize*.72f)/2f,true,chipRect.width()-dp(10)-iconSpace)
                if(urgencyIcon!=null){val size=minOf(urgencySize,chipRect.height()-dp(4));val iconTop=chipRect.centerY()-size/2;canvas.drawBitmap(urgencyIcon,null,RectF(chipRect.right-size-dp(3),iconTop,chipRect.right-dp(3),iconTop+size),paint)}
            }
            if(overflow>0)text(canvas,"+$overflow more",minOf(sp(11),overflowReserve-dp(2)),mutedColor(),rect.left+dp(4),rect.bottom-dp(3),true,cellWidth-dp(8))
        }
    }
    private fun text(canvas:Canvas,value:String,size:Float,color:Int,x:Float,y:Float,bold:Boolean=false,maxWidth:Float=Float.MAX_VALUE){paint.textSize=size;paint.color=color;paint.typeface=if(bold)android.graphics.Typeface.DEFAULT_BOLD else android.graphics.Typeface.DEFAULT;val shown=if(paint.measureText(value)<=maxWidth)value else android.text.TextUtils.ellipsize(value,android.text.TextPaint(paint),maxWidth,android.text.TextUtils.TruncateAt.END).toString();canvas.drawText(shown,x,y,paint)}
    private fun updateAccessibilitySummary(){
        contentDescription="Month calendar, ${month.format(DateTimeFormatter.ofPattern("MMMM yyyy",Locale.US))}, ${items.size} items. Swipe horizontally to change months. Tap a day to open its agenda or long press a day to create an item."
    }
    private fun isDark()=(resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK)==Configuration.UI_MODE_NIGHT_YES
    private fun backgroundColor()=if(isDark())Color.rgb(10,17,30) else Color.rgb(248,250,252)
    private fun gridColor()=if(isDark())Color.rgb(37,49,65) else Color.rgb(226,232,238)
    private fun mutedColor()=if(isDark())Color.rgb(148,163,184) else Color.rgb(71,85,105)
    private fun primaryColor()=if(isDark())Color.WHITE else Color.rgb(15,23,42)
    private fun accentColor()=if(isDark())Color.rgb(94,234,212) else Color.rgb(13,148,136)
    private fun dp(value:Int)=value*resources.displayMetrics.density
    private fun sp(value:Int)=TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP,value.toFloat(),resources.displayMetrics)
}

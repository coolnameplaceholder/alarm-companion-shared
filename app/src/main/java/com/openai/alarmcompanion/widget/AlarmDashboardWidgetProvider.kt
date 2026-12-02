package com.openai.alarmcompanion.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.util.Log
import android.widget.RemoteViews
import com.openai.alarmcompanion.R
import com.openai.alarmcompanion.ui.MainActivity
import com.openai.alarmcompanion.ui.PriorityArtwork
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.Executors

class AlarmDashboardWidgetProvider : AppWidgetProvider() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == ACTION_REFRESH) {
            renderAsync(context, null)
            return
        }
        super.onReceive(context, intent)
    }

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        renderAsync(context, appWidgetIds)
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle
    ) {
        renderAsync(context, intArrayOf(appWidgetId))
    }

    private fun renderAsync(context: Context, requestedIds: IntArray?) {
        val pending = goAsync()
        EXECUTOR.execute {
            try {
                val app = context.applicationContext
                val manager = AppWidgetManager.getInstance(app)
                val ids = requestedIds ?: manager.getAppWidgetIds(ComponentName(app, AlarmDashboardWidgetProvider::class.java))
                if (ids.isNotEmpty()) {
                    val snapshot = WidgetDataLoader.load(app)
                    ids.forEach { id -> runCatching { manager.updateAppWidget(id, render(app, manager, id, snapshot)) } }
                    Log.i(TAG,"render_complete widgets=${ids.size} at_epoch_ms=${System.currentTimeMillis()}")
                }
            } finally {
                pending.finish()
            }
        }
    }

    private fun render(context: Context, manager: AppWidgetManager, id: Int, snapshot: WidgetSnapshot): RemoteViews {
        val options = manager.getAppWidgetOptions(id)
        val minHeight = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 110)
        // Samsung One UI reports a 4x2 widget as roughly 290dp high, which is above the
        // normal Android compact/expanded threshold. Prefer its explicit row span when
        // present, while retaining the portable height fallback for other launchers.
        val rowSpan = options.getInt(SAMSUNG_ROW_SPAN_OPTION, 0)
        return when(WidgetPresentation.size(minHeight,rowSpan)){
            WidgetSize.SMALL->renderSmall(context,snapshot)
            WidgetSize.MEDIUM->renderSchedule(context,snapshot,R.layout.widget_dashboard_medium,2)
            WidgetSize.LARGE->renderSchedule(context,snapshot,R.layout.widget_dashboard_expanded,4)
        }
    }

    private fun renderSmall(context: Context, snapshot: WidgetSnapshot): RemoteViews =
        RemoteViews(context.packageName, R.layout.widget_dashboard_compact).apply {
            setOnClickPendingIntent(R.id.widget_root, openApp(context))
            setTextViewText(R.id.widget_date,dateHeader())
            val item=snapshot.next
            setTextViewText(R.id.widget_time,item?.let{WidgetPresentation.time(it)}?:"Nothing scheduled")
            setTextViewText(R.id.widget_title,item?.title?:"Tap to open Agenda")
            bindPriority(context,this,R.id.widget_priority,item)
            setOnClickPendingIntent(R.id.widget_primary,openItem(context,item))
            bindWarning(this,snapshot)
        }

    private fun renderSchedule(context:Context,snapshot:WidgetSnapshot,layout:Int,limit:Int):RemoteViews=
        RemoteViews(context.packageName,layout).apply {
            setOnClickPendingIntent(R.id.widget_root, openApp(context))
            setTextViewText(R.id.widget_date,dateHeader())
            val primary=snapshot.next
            setTextViewText(R.id.widget_primary_time,primary?.let{WidgetPresentation.time(it)}?:"Nothing scheduled")
            setTextViewText(R.id.widget_primary_title,primary?.title?:"Your upcoming schedule will appear here")
            setTextViewText(R.id.widget_primary_detail,primary?.detail?:"Tap to open Agenda")
            bindPriority(context,this,R.id.widget_primary_priority,primary)
            setOnClickPendingIntent(R.id.widget_primary,openItem(context,primary))
            val rows = intArrayOf(R.id.widget_item_1, R.id.widget_item_2, R.id.widget_item_3, R.id.widget_item_4)
            val icons=intArrayOf(R.id.widget_priority_1,R.id.widget_priority_2,R.id.widget_priority_3,R.id.widget_priority_4)
            rows.forEachIndexed { index, viewId ->
                val item = snapshot.timeline.drop(1).take(limit).getOrNull(index)
                setViewVisibility(viewId, if (item == null) View.GONE else View.VISIBLE)
                bindPriority(context,this,icons[index],item)
                if (item != null) {
                    setTextViewText(viewId,"${WidgetPresentation.time(item)}   ${item.title}")
                    setOnClickPendingIntent(viewId, openItem(context, item))
                }
            }
            setViewVisibility(R.id.widget_empty_timeline, if (snapshot.timeline.drop(1).isEmpty()) View.VISIBLE else View.GONE)
            bindWarning(this,snapshot)
        }

    private fun bindPriority(context:Context,views:RemoteViews,viewId:Int,item:WidgetItem?){
        views.setViewVisibility(viewId,if(item==null||item.urgencyLevel==0)View.GONE else View.VISIBLE)
        if(item==null||item.urgencyLevel==0)return
        views.setImageViewResource(viewId,PriorityArtwork.drawable(item.urgencyLevel,true))
        val pad=if(item.urgencyLevel==PriorityArtwork.HIGH)0 else (4*context.resources.displayMetrics.density).toInt()
        views.setViewPadding(viewId,pad,pad,pad,pad)
        views.setContentDescription(viewId,PriorityArtwork.description(item.urgencyLevel))
    }

    private fun bindWarning(views:RemoteViews,snapshot:WidgetSnapshot){
        val text=when{snapshot.alarmReadFailed->"⚠ Schedule unavailable";snapshot.actionableProblemCount>0->"⚠ ${snapshot.actionableProblemCount} item${if(snapshot.actionableProblemCount==1)"" else "s"} need attention";else->""}
        views.setTextViewText(R.id.widget_warning,text);views.setViewVisibility(R.id.widget_warning,if(text.isEmpty())View.GONE else View.VISIBLE)
    }

    private fun dateHeader():String="TODAY · "+LocalDate.now().format(DateTimeFormatter.ofPattern("MMM d",Locale.US)).uppercase(Locale.US)

    private fun openItem(context: Context, item: WidgetItem?): PendingIntent {
        if(item==null)return openApp(context)
        val deepId=if(item.kind==WidgetItemKind.ALARM)item.id.removePrefix("alarm:").substringBefore(':') else item.id
        val intent=Intent(context,MainActivity::class.java).apply{
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra(MainActivity.EXTRA_ITEM_ID,deepId)
        }
        return PendingIntent.getActivity(context,deepId.hashCode(),intent,FLAGS)
    }

    private fun openApp(context: Context): PendingIntent = PendingIntent.getActivity(
        context, 0xCA11,
        Intent(context, MainActivity::class.java).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP) },
        FLAGS
    )

    private fun refresh(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context, 0xF5E5,
        Intent(context, AlarmDashboardWidgetProvider::class.java).apply { action = ACTION_REFRESH },
        FLAGS
    )

    companion object {
        const val ACTION_REFRESH = "com.openai.alarmcompanion.widget.REFRESH"
        private const val SAMSUNG_ROW_SPAN_OPTION = "semAppWidgetRowSpan"
        private const val FLAGS = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        private const val TAG = "AlarmCompanionWidget"
        private val EXECUTOR = Executors.newSingleThreadExecutor { task ->
            Thread(task, "alarm-widget-render").apply { isDaemon = true }
        }
    }
}

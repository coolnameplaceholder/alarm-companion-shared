package com.openai.alarmcompanion.ui

import android.Manifest
import android.app.Activity
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.openai.alarmcompanion.ServiceLocator
import com.openai.alarmcompanion.reconcile.PairingEndpoint
import com.openai.alarmcompanion.reconcile.ReconcileTrigger
import com.openai.alarmcompanion.reconcile.ReconciliationRuntime
import com.openai.alarmcompanion.platform.AlarmIntentFactory
import com.openai.alarmcompanion.widget.AlarmDashboardWidgetProvider
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

class DiagnosticsActivity:Activity(){
    private lateinit var status:TextView
    override fun onCreate(savedInstanceState:Bundle?){super.onCreate(savedInstanceState);setContentView(screen())}
    override fun onResume(){super.onResume();refresh()}
    private fun screen()=ScrollView(this).apply{addView(LinearLayout(this@DiagnosticsActivity).apply{
        orientation=LinearLayout.VERTICAL;gravity=Gravity.CENTER_HORIZONTAL;setPadding(40,60,40,40)
        addView(TextView(this@DiagnosticsActivity).apply{text="DIAGNOSTICS / SETUP";textSize=24f})
        status=TextView(this@DiagnosticsActivity).apply{textSize=15f;setPadding(0,24,0,20)};addView(status)
        addView(Button(this@DiagnosticsActivity).apply{text="Refresh readiness";setOnClickListener{refresh()}})
        addView(Button(this@DiagnosticsActivity).apply{text="Local calendar diagnostics";setOnClickListener{CalendarDiagnostics.show(this@DiagnosticsActivity)}})
        addView(Button(this@DiagnosticsActivity).apply{text="Grant Calendar access";setOnClickListener{requestPermissions(arrayOf(Manifest.permission.READ_CALENDAR,Manifest.permission.WRITE_CALENDAR),42)}})
        addView(Button(this@DiagnosticsActivity).apply{text="Add Calendar Control Center widget";setOnClickListener{pinWidget()}})
        addView(Button(this@DiagnosticsActivity).apply{text="Reconcile bridge now";setOnClickListener{reconcile()}})
        addView(TextView(this@DiagnosticsActivity).apply { text = PairingEndpoint.configured()?.toString() ?: "No configured bridge URL" })
        addView(Button(this@DiagnosticsActivity).apply{text="Phone setup";setOnClickListener{
            startActivity(PhoneSetupActivity.pairingIntent(this@DiagnosticsActivity))
        }})
    })}
    private fun refresh(){
        val r=ServiceLocator.readiness(this).snapshot();val future=ServiceLocator.store(this).listVisibleFuture(System.currentTimeMillis())
        val formatter=DateTimeFormatter.ofPattern("MMM d h:mm a",Locale.US);val stateCounts=future.groupingBy{it.state.name}.eachCount().entries.sortedBy{it.key}.joinToString{(state,count)->"$state=$count"}.ifBlank{"none"}
        val next=future.take(8).joinToString("\n"){record->
            val time=Instant.ofEpochMilli(record.fireAtEpochMs).atZone(ZoneId.systemDefault()).format(formatter)
            val platform=AlarmIntentFactory.existingFirePendingIntent(this,record.alarmId)!=null
            "$time · ${record.state} · ${record.mode} · platform=$platform · ${record.label.take(44)}"
        }.ifBlank{"none"}
        status.text="Exact alarm: ${r.exactAlarmCapable}\nNotifications: ${r.notificationsEnabled}\nFull-screen intent: ${r.fullScreenIntentAllowed}\nBattery optimization ignored: ${r.ignoringBatteryOptimizations}\nPower saver: ${r.powerSaveMode}\nBridge provisioned: ${ServiceLocator.reconciler(this)!=null}\nCalendar read: ${checkSelfPermission(Manifest.permission.READ_CALENDAR)==PackageManager.PERMISSION_GRANTED}\nCalendar write: ${checkSelfPermission(Manifest.permission.WRITE_CALENDAR)==PackageManager.PERMISSION_GRANTED}\nDetail: ${r.detail?:"none"}\nLocal future: ${future.size} ($stateCounts)\nNext local alarms:\n$next"
    }
    private fun reconcile(){ReconciliationRuntime.requestAsync(this,ReconcileTrigger.MANUAL){result->runOnUiThread{Toast.makeText(this,result.fold({"Reconcile fetched=${it.summary.fetchedDesiredCount}, applied=${it.summary.appliedCount}, pending=${it.summary.reportsPending}"},{"Reconcile failed: ${it.message}"}),Toast.LENGTH_LONG).show();refresh()}}}
    private fun pinWidget(){val manager=AppWidgetManager.getInstance(this);val provider=ComponentName(this,AlarmDashboardWidgetProvider::class.java);if(manager.isRequestPinAppWidgetSupported)manager.requestPinAppWidget(provider,null,null)else Toast.makeText(this,"Long-press the home screen → Widgets → Alarm Companion",Toast.LENGTH_LONG).show()}
}

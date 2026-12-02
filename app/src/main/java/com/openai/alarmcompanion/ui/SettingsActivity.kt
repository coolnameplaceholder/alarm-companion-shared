package com.openai.alarmcompanion.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.openai.alarmcompanion.core.AlarmMode
import com.openai.alarmcompanion.core.AlarmRecord
import com.openai.alarmcompanion.core.AlarmState
import com.openai.alarmcompanion.platform.AlarmSoundId
import com.openai.alarmcompanion.platform.AlarmSoundPreferences
import com.openai.alarmcompanion.platform.AndroidAlarmOutputDriver

class SettingsActivity:Activity(){
    private lateinit var preferences:AlarmSoundPreferences
    private lateinit var gentle:Button
    private lateinit var urgent:Button
    private var preview:AndroidAlarmOutputDriver?=null
    private val handler=Handler(Looper.getMainLooper())
    private lateinit var appearance:CalendarAppearancePreferences
    private lateinit var history:SettingsHistoryStore
    private lateinit var appearanceContext:TextView
    private val appearanceButtons=mutableMapOf<CalendarAppearanceMode,Button>()
    private val settingActions=linkedMapOf<String,()->Unit>()

    override fun onCreate(savedInstanceState:Bundle?){super.onCreate(savedInstanceState);preferences=AlarmSoundPreferences(this);appearance=CalendarAppearancePreferences(this);history=SettingsHistoryStore(this);setContentView(screen())}
    private fun screen()=ScrollView(this).apply{setBackgroundColor(backgroundColor);isFillViewport=true
        addOnLayoutChangeListener{_,_,_,_,_,_,_,_,_->
            val label=appearanceContextLabel()
            if(appearanceContext.text.toString()!=label)appearanceContext.text=label
            appearanceButtons.forEach{(mode,button)->val name=appearanceButtonLabel(mode);if(button.text.toString()!=name)button.text=name}
        }
        addView(LinearLayout(this@SettingsActivity).apply{
        val side=maxOf(22,(resources.configuration.screenWidthDp-680)/2);orientation=LinearLayout.VERTICAL;setPadding(dp(side),dp(34),dp(side),dp(30));gravity=Gravity.CENTER_HORIZONTAL
        settingActions.clear()
        addView(text("Settings",28,true))
        val search=EditText(this@SettingsActivity).apply{hint="Search settings or change history";setSingleLine(true);contentDescription="Search settings and history"}
        addView(search,LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,dp(56)))
        addView(styledButton("Search settings",secondary=true){showSettingsSearch(search.text.toString())})
        search.setOnEditorActionListener{_,_,_->showSettingsSearch(search.text.toString());true}
        addView(text("Alarm sounds",20,true).apply{setPadding(0,dp(24),0,dp(8))})
        gentle=styledButton();addView(soundRow(gentle,AlarmMode.GENTLE))
        addView(text("Starts quietly · gradual 60-second rise",14,false).apply{setPadding(0,dp(2),0,dp(16))})
        urgent=styledButton();addView(soundRow(urgent,AlarmMode.URGENT))
        addView(text("Starts louder · fast 15-second rise",14,false))
        gentle.setOnClickListener{choose(AlarmMode.GENTLE)};urgent.setOnClickListener{choose(AlarmMode.URGENT)};refresh()
        settingActions["Low sound"]={choose(AlarmMode.GENTLE)}
        settingActions["High sound"]={choose(AlarmMode.URGENT)}
        addView(text("Calendar colors",20,true).apply{setPadding(0,dp(28),0,dp(8))})
        addView(colorButton("Event default",CalendarAppearancePreferences.ColorKind.EVENT){appearance.palette().event})
        addView(colorButton("Reminder default",CalendarAppearancePreferences.ColorKind.REMINDER){appearance.palette().reminder})
        addView(colorButton("High-urgency accent",CalendarAppearancePreferences.ColorKind.URGENT_REMINDER){appearance.palette().urgentReminder})
        addView(text("Event and Reminder colors stay distinct. High urgency adds the large flame and a warm accent.",13,false))
        addView(text("Calendar appearance",20,true).apply{setPadding(0,dp(28),0,dp(8))})
        appearanceContext=text(appearanceContextLabel(),14,false)
        addView(appearanceContext)
        for(mode in CalendarAppearanceMode.entries){
            val name=if(mode==CalendarAppearanceMode.WEEK)"Week appearance" else "Daily appearance"
            settingActions[name]={
                if(currentWideLayout())CalendarModeAppearanceEditor.show(this@SettingsActivity,mode){}
                else FoldedLayerAppearanceEditor.show(this@SettingsActivity,mode){}
            }
            addView(styledButton(appearanceButtonLabel(mode),secondary=true){settingActions.getValue(name).invoke()}.also{appearanceButtons[mode]=it})
        }
        addView(text("Tools & history",20,true).apply{setPadding(0,dp(28),0,dp(8))})
        settingActions["Phone setup"]={startActivity(Intent(this@SettingsActivity,PhoneSetupActivity::class.java))}
        settingActions["Ask ChatGPT setup"]={ChatGptAssistance.showSetup(this@SettingsActivity)}
        settingActions["Places"]={startActivity(Intent(this@SettingsActivity,ContextPlacesActivity::class.java))}
        settingActions["Media pause timers"]={startActivity(Intent(this@SettingsActivity,ScheduledActionsActivity::class.java))}
        settingActions["Diagnostics / Setup"]={startActivity(Intent(this@SettingsActivity,DiagnosticsActivity::class.java))}
        settingActions["Settings change history"]={showHistory("")}
        for(name in listOf("Phone setup","Ask ChatGPT setup","Places","Media pause timers","Settings change history","Diagnostics / Setup"))addView(styledButton(name,secondary=true){settingActions.getValue(name).invoke()})
        addView(styledButton("Back to Control Center",secondary=true){finish()})
    })}
    private fun currentWideLayout():Boolean{
        val width=window.decorView.width
        return if(width>0)width/resources.displayMetrics.density>=ProductDesign.WIDE_BREAKPOINT_DP
        else resources.configuration.screenWidthDp>=ProductDesign.WIDE_BREAKPOINT_DP
    }
    private fun appearanceContextLabel()=if(currentWideLayout())"Side-by-side panes" else "Folded mode profiles"
    private fun appearanceButtonLabel(mode:CalendarAppearanceMode):String{
        val name=if(mode==CalendarAppearanceMode.WEEK)"Week" else "Daily"
        return if(currentWideLayout())"$name appearance" else "$name-mode appearance"
    }
    private fun soundRow(selector:Button,mode:AlarmMode)=LinearLayout(this).apply{
        orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL
        addView(selector,LinearLayout.LayoutParams(0,dp(64),1f))
        addView(styledButton("Preview",secondary=true){preview(mode)}.apply{contentDescription="Preview ${ControlCenterLogic.policyLabel(mode)} sound"},LinearLayout.LayoutParams(dp(96),dp(56)).apply{marginStart=dp(8)})
    }
    private fun refresh(){gentle.text="Low sound\n${preferences.selected(AlarmMode.GENTLE).displayName}";urgent.text="High sound\n${preferences.selected(AlarmMode.URGENT).displayName}"}
    private fun choose(mode:AlarmMode){val choices=AlarmSoundId.entries.toTypedArray();AlertDialog.Builder(this).setTitle("${ControlCenterLogic.policyLabel(mode)} sound").setItems(choices.map{it.displayName}.toTypedArray()){_,which->val old=preferences.selected(mode);preferences.setSelected(mode,choices[which]);history.record("${ControlCenterLogic.policyLabel(mode)} sound",old.displayName,choices[which].displayName);refresh()}.show()}
    private fun colorButton(label:String,kind:CalendarAppearancePreferences.ColorKind,color:()->Int)=LinearLayout(this).apply{
        orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;minimumHeight=dp(56)
        setPadding(dp(16),dp(12),dp(16),dp(12));background=rounded(surfaceColor,ProductDesign.RADIUS_CONTROL)
        layoutParams=LinearLayout.LayoutParams(-1,LinearLayout.LayoutParams.WRAP_CONTENT).apply{setMargins(0,dp(5),0,dp(5))}
        val swatch=android.view.View(this@SettingsActivity)
        addView(swatch,LinearLayout.LayoutParams(dp(24),dp(24)).apply{marginEnd=dp(14)})
        addView(text(label,15,false),LinearLayout.LayoutParams(0,-2,1f))
        isClickable=true;isFocusable=true
        fun refreshColor(){val value=color();swatch.background=GradientDrawable().apply{shape=GradientDrawable.OVAL;setColor(value);setStroke(dp(1),primaryColor)};contentDescription="$label color, #%06X".format(value and 0xffffff)}
        refreshColor();setOnClickListener{val names=arrayOf("Blue","Purple","Teal","Green","Orange","Rose","Slate");AlertDialog.Builder(this@SettingsActivity).setTitle(label).setItems(names){_,which->val old=color();appearance.set(kind,CalendarAppearancePreferences.CHOICES[which]);history.record(label,"#%08X".format(old),"#%08X".format(CalendarAppearancePreferences.CHOICES[which]));refreshColor()}.show()}
        settingActions["$label color"]={performClick();Unit}
    }
    private fun showSettingsSearch(query:String){
        val matches=settingActions.filterKeys{it!="Settings change history"&&it.contains(query.trim(),ignoreCase=true)}
        val body=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;setPadding(dp(20),dp(12),dp(20),dp(16))}
        val dialog=settingsSheet("Find a setting",body)
        if(matches.isEmpty())body.addView(text("No matching settings. Try sound, color, timers, or setup.",16,false))
        matches.forEach{(name,action)->body.addView(styledButton(name,secondary=true){dialog.dismiss();action()})}
        body.addView(styledButton("Search change history",secondary=true){dialog.dismiss();showHistory(query)})
        dialog.show()
    }
    private fun showHistory(query:String){
        val body=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;setPadding(dp(20),dp(12),dp(20),dp(16))}
        val input=EditText(this).apply{hint="Search changes";setSingleLine(true);setText(query);contentDescription="Search settings change history"}
        val results=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL}
        fun render(){
            results.removeAllViews()
            val rows=history.search(input.text.toString())
            if(rows.isEmpty())results.addView(text("No matching settings changes.",16,false))
            rows.forEach{entry->results.addView(LinearLayout(this).apply{
                orientation=LinearLayout.VERTICAL;setPadding(0,dp(12),0,dp(12))
                addView(text(entry.setting,17,true))
                addView(text("${entry.oldValue} → ${entry.newValue}",15,false))
                addView(text("${java.time.Instant.ofEpochMilli(entry.changedAt).atZone(java.time.ZoneId.systemDefault()).format(java.time.format.DateTimeFormatter.ofPattern("MMM d, yyyy · h:mm a"))} · ${entry.source}",12,false))
            })}
        }
        body.addView(input);body.addView(styledButton("Search history",secondary=true){render()})
        body.addView(results)
        input.setOnEditorActionListener{_,_,_->render();true};render()
        settingsSheet("Settings change history",body).show()
    }
    private fun settingsSheet(title:String,body:LinearLayout):android.app.Dialog{
        val dialog=android.app.Dialog(this)
        body.background=rounded(surfaceColor,ProductDesign.RADIUS_SHEET)
        body.addView(LinearLayout(this).apply{
            orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(0,dp(8),0,dp(12))
            addView(text(title,22,true),LinearLayout.LayoutParams(0,-2,1f))
            addView(Button(this@SettingsActivity).apply{text="×";textSize=24f;contentDescription="Close $title";setTextColor(primaryColor);setBackgroundColor(Color.TRANSPARENT);setOnClickListener{dialog.dismiss()}},LinearLayout.LayoutParams(dp(48),dp(48)))
        },0)
        dialog.setContentView(ScrollView(this).apply{addView(body)})
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.setOnShowListener{dialog.window?.apply{
            val wide=resources.configuration.screenWidthDp>=ProductDesign.WIDE_BREAKPOINT_DP
            setGravity(if(wide)Gravity.END or Gravity.CENTER_VERTICAL else Gravity.BOTTOM)
            setLayout(if(wide)dp(520) else -1,-2)
        }}
        return dialog
    }
    private fun preview(mode:AlarmMode){preview?.stop();val driver=AndroidAlarmOutputDriver(this);preview=driver;val now=System.currentTimeMillis();driver.start(AlarmRecord("preview",1,now+60_000,"UTC","Sound preview",mode,AlarmState.FIRED,now,now,null,null,null,null,now,null));handler.postDelayed({driver.stop();if(preview===driver)preview=null},5_000)}
    private fun styledButton(value:String="",secondary:Boolean=false,click:(()->Unit)?=null)=Button(this).apply{text=value;isAllCaps=false;minHeight=dp(56);layoutParams=LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,LinearLayout.LayoutParams.WRAP_CONTENT).apply{setMargins(0,dp(5),0,dp(5))};setTextColor(primaryColor);background=rounded(if(secondary)secondarySurface else surfaceColor,ProductDesign.RADIUS_CONTROL);click?.let{action->setOnClickListener{action()}}}
    private fun text(value:String,size:Int,bold:Boolean)=TextView(this).apply{text=value;textSize=size.toFloat();setTextColor(primaryColor);if(bold)setTypeface(typeface,android.graphics.Typeface.BOLD)}
    private fun rounded(color:Int,radius:Int)=GradientDrawable().apply{setColor(color);cornerRadius=dp(radius).toFloat()}
    private fun dp(v:Int)=(v*resources.displayMetrics.density).toInt()
    private val darkMode get()=(resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK)==Configuration.UI_MODE_NIGHT_YES
    private val backgroundColor get()=if(darkMode)Color.rgb(8,13,24) else Color.rgb(248,250,252)
    private val primaryColor get()=if(darkMode)Color.WHITE else Color.rgb(15,23,42)
    private val surfaceColor get()=if(darkMode)Color.rgb(30,41,59) else Color.WHITE
    private val secondarySurface get()=if(darkMode)Color.rgb(51,65,85) else Color.rgb(226,232,240)
    override fun onDestroy(){handler.removeCallbacksAndMessages(null);preview?.stop();super.onDestroy()}
}

package com.openai.alarmcompanion.platform

import android.content.Context
import com.openai.alarmcompanion.core.AlarmMode

enum class AlarmSoundId(val id:String,val displayName:String,val resourceName:String,val playbackSpeed:Float){
    SOFT_RISE("soft_rise","Soft Rise","gentle_tone",0.88f),
    BRIGHT_PULSE("bright_pulse","Bright Pulse","alarm_tone",1.08f),
    CLASSIC("classic","Classic Alarm","alarm_tone",1f);

    companion object { fun fromId(value:String?):AlarmSoundId?=entries.firstOrNull{it.id==value} }
}

data class AlarmPresentationProfile(
    val mode:AlarmMode,val sound:AlarmSoundId,val initialGain:Float,val rampDurationMs:Long,val gentleVibration:Boolean
)

object AlarmSoundProfiles {
    fun resolve(mode:AlarmMode,preferred:String?):AlarmPresentationProfile {
        val urgent=mode in setOf(AlarmMode.LOUD,AlarmMode.URGENT)
        val default=if(urgent)AlarmSoundId.BRIGHT_PULSE else AlarmSoundId.SOFT_RISE
        val sound=AlarmSoundId.fromId(preferred)?:default
        return AlarmPresentationProfile(mode,sound,if(urgent)0.55f else 0.04f,if(urgent)15_000L else 60_000L,!urgent)
    }
}

class AlarmSoundPreferences(context:Context){
    private val prefs=context.applicationContext.createDeviceProtectedStorageContext()
        .getSharedPreferences("alarm_sound_profiles_v1",Context.MODE_PRIVATE)

    fun selected(mode:AlarmMode):AlarmSoundId {
        val key=if(mode==AlarmMode.GENTLE)KEY_GENTLE else KEY_URGENT
        return AlarmSoundProfiles.resolve(mode,prefs.getString(key,null)).sound
    }

    fun setSelected(mode:AlarmMode,sound:AlarmSoundId){
        require(mode==AlarmMode.GENTLE||mode==AlarmMode.URGENT||mode==AlarmMode.LOUD)
        prefs.edit().putString(if(mode==AlarmMode.GENTLE)KEY_GENTLE else KEY_URGENT,sound.id).apply()
    }

    companion object { private const val KEY_GENTLE="gentle_sound";private const val KEY_URGENT="urgent_sound" }
}

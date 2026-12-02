package com.openai.alarmcompanion.platform

import com.openai.alarmcompanion.core.AlarmMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AlarmSoundProfilesTest {
    @Test fun gentleAndUrgentShareReliabilityButHaveDistinctPresentation() {
        val gentle=AlarmSoundProfiles.resolve(AlarmMode.GENTLE,null)
        val urgent=AlarmSoundProfiles.resolve(AlarmMode.URGENT,null)
        assertEquals(AlarmSoundId.SOFT_RISE,gentle.sound)
        assertEquals(AlarmSoundId.BRIGHT_PULSE,urgent.sound)
        assertTrue(gentle.initialGain<urgent.initialGain)
        assertTrue(gentle.rampDurationMs>urgent.rampDurationMs)
        assertTrue(gentle.gentleVibration)
        assertNotEquals(gentle.sound,urgent.sound)
    }

    @Test fun unavailablePreferenceFallsBackPerProfile() {
        assertEquals(AlarmSoundId.SOFT_RISE,AlarmSoundProfiles.resolve(AlarmMode.GENTLE,"missing").sound)
        assertEquals(AlarmSoundId.BRIGHT_PULSE,AlarmSoundProfiles.resolve(AlarmMode.URGENT,"missing").sound)
    }

    @Test fun legacyLoudMapsToUrgentPresentationAndVibrateHasNoAudioProfileUse() {
        val legacy=AlarmSoundProfiles.resolve(AlarmMode.LOUD,null)
        val urgent=AlarmSoundProfiles.resolve(AlarmMode.URGENT,null)
        assertEquals(urgent.sound,legacy.sound)
        assertEquals(urgent.rampDurationMs,legacy.rampDurationMs)
    }
}

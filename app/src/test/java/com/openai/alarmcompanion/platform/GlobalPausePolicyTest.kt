package com.openai.alarmcompanion.platform

import com.openai.alarmcompanion.core.MediaPauseResult
import org.junit.Assert.*
import org.junit.Test

class GlobalPausePolicyTest {
    @Test fun pausesEveryPlayingExternalSessionAndSkipsPausedAndOwnAlarmOutput() {
        val chrome=FakeSession("com.android.chrome",true);val spotify=FakeSession("com.spotify.music",true)
        val paused=FakeSession("podcast",false);val own=FakeSession("com.openai.alarmcompanion",true);val alarm=FakeSession("other.clock",true,false)
        val result=GlobalPausePolicy.pausePlaying(listOf(chrome,spotify,paused,own,alarm),"com.openai.alarmcompanion")
        assertEquals(MediaPauseResult.Paused(2),result);assertEquals(1,chrome.pauseCalls);assertEquals(1,spotify.pauseCalls);assertEquals(0,paused.pauseCalls);assertEquals(0,own.pauseCalls);assertEquals(0,alarm.pauseCalls)
    }
    @Test fun noPlayingTargetNeverStartsAnything(){val session=FakeSession("browser",false);assertEquals(MediaPauseResult.NoPlayingSessions,GlobalPausePolicy.pausePlaying(listOf(session),"own"));assertEquals(0,session.pauseCalls)}
    private class FakeSession(override val packageName:String,override val isPlaying:Boolean,override val isOrdinaryMedia:Boolean=true):PausableMediaSession{var pauseCalls=0;override fun pause(){pauseCalls++}}
}

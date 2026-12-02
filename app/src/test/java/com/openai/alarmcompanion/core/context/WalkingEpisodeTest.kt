package com.openai.alarmcompanion.core.context

import org.junit.Assert.*
import org.junit.Test

class WalkingEpisodeTest {
    private fun raw(at:Long,activity:ContextActivity=ContextActivity.WALKING,confidence:Int=90)=
        ContextEvidence(EvidenceKind.ACTIVITY,"raw",1,"boot",at,at,at,"hash","stage",activity=activity,confidence=confidence)
    private fun transition(at:Long,detail:String)=
        ContextEvidence(EvidenceKind.TRANSITION,"gms_transition",1,"boot",at,at,at,"hash","stage",activity=ContextActivity.WALKING,detail=detail)

    @Test fun specificClassificationWinsOverParentAndChairBlocksWalking(){
        assertEquals(ContextActivity.WALKING,ActivityClassification.select(mapOf(ContextActivity.ON_FOOT to 96,ContextActivity.WALKING to 80)).first)
        assertEquals(ContextActivity.STILL,ActivityClassification.select(mapOf(ContextActivity.ON_FOOT to 96,ContextActivity.WALKING to 80,ContextActivity.STILL to 85)).first)
        assertEquals(ContextActivity.RUNNING,ActivityClassification.select(mapOf(ContextActivity.WALKING to 60,ContextActivity.RUNNING to 80)).first)
        assertEquals(ContextActivity.ON_FOOT,ActivityClassification.select(mapOf(ContextActivity.ON_FOOT to 90)).first)
    }

    @Test fun normalAndShuffledBatchAreOneEpisode(){
        val samples=listOf(raw(0),raw(30_000),raw(60_000))
        val expected=WalkingEpisode.assess(samples,60_000)
        assertTrue(expected.qualified)
        assertEquals(60,expected.seconds)
        assertEquals(3,expected.goodSamples)
        assertEquals(expected,WalkingEpisode.assess(samples.reversed(),60_000))
        assertEquals(expected,WalkingEpisode.assess(samples+samples[1],60_000))
        assertEquals(expected,WalkingEpisode.assess(samples+samples[1].copy(source="other_raw"),60_000))
    }

    @Test fun shortSparseStaleAndChairEvidenceCannotQualify(){
        assertFalse(WalkingEpisode.assess(listOf(raw(0),raw(30_000)),30_000).qualified)
        assertFalse(WalkingEpisode.assess(listOf(raw(0),raw(91_000),raw(120_000)),120_000).qualified)
        val walking=listOf(raw(0),raw(30_000),raw(60_000))
        assertEquals("no_recent_data",WalkingEpisode.assess(walking,151_000).reason)
        assertFalse(WalkingEpisode.assess(walking+raw(65_000,ContextActivity.STILL,90),65_000).qualified)
        assertFalse(WalkingEpisode.assess(walking+raw(65_000,ContextActivity.STILL,90)+raw(80_000,ContextActivity.STILL,90),80_000).qualified)
    }

    @Test fun onFootNeedsFreshWalkingEnterAfterLatestExit(){
        val foot=listOf(raw(0,ContextActivity.ON_FOOT),raw(30_000,ContextActivity.ON_FOOT),raw(60_000,ContextActivity.ON_FOOT))
        assertFalse(WalkingEpisode.assess(foot,60_000).qualified)
        assertTrue(WalkingEpisode.assess(listOf(transition(0,"enter"))+foot,60_000).qualified)
        assertFalse(WalkingEpisode.assess(listOf(transition(0,"enter"),transition(1,"exit"))+foot,60_000).qualified)
        assertTrue(WalkingEpisode.assess(listOf(transition(0,"enter"),transition(1,"exit"),transition(2,"enter"))+
            listOf(raw(2,ContextActivity.ON_FOOT),raw(30_002,ContextActivity.ON_FOOT),raw(60_002,ContextActivity.ON_FOOT)),60_002).qualified)
        assertFalse(WalkingEpisode.assess(listOf(transition(0,"enter"),transition(60_000,"exit"))+foot,60_000).qualified)
    }

    @Test fun briefUnknownCanBeOutweighedButConflictNeverAddsPositiveCredit(){
        val noisy=listOf(raw(0),raw(30_000),raw(45_000,ContextActivity.UNKNOWN,0),raw(60_000),raw(90_000))
        assertTrue(WalkingEpisode.assess(noisy,90_000).qualified)
        val conflict=listOf(raw(0),raw(30_000),raw(30_000,ContextActivity.STILL,90),raw(60_000))
        assertEquals(ContextActivity.UNKNOWN,WalkingEpisode.normalize(conflict).first{it.elapsedMs==30_000L}.activity)
        assertEquals(ContextActivity.UNKNOWN,WalkingEpisode.normalize(listOf(raw(30_000),raw(30_000,ContextActivity.STILL).copy(source="other_raw"))).single().activity)
        assertFalse(WalkingEpisode.assess(conflict,60_000).qualified)
        assertFalse(WalkingEpisode.assess(conflict.reversed(),60_000).qualified)
        assertTrue(WalkingEpisode.assess(conflict+raw(90_000)+raw(120_000),120_000).qualified)
    }
}

package com.openai.alarmcompanion.core.context

import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.time.LocalTime

class ConditionalReducerTest {
    private val hash="a".repeat(64)
    private val reducer=ConditionalReducer()
    private fun plan(kind:ContextKind,window:ContextWindows=ContextWindows.Always(),place:String?=null,allow:Boolean=false)=ContextPlan("plan",1,hash,"grant","device","Reminder",null,"UTC","no_urgency",listOf(ContextStage("s1",0,window,ContextCondition(kind,place,if(place!=null)1 else null,allow))))
    private fun cursor()=ContextCursor(activationEpochMs=0,activationElapsedMs=0,generation=1,bootId="boot")
    private fun activity(t:Long,type:ContextActivity=ContextActivity.WALKING,confidence:Int=90)=ContextEvidence(EvidenceKind.ACTIVITY,"ar",1,"boot",t,t,t,hash,"s1",activity=type,confidence=confidence)
    private fun place(t:Long,side:PlaceSide)=ContextEvidence(EvidenceKind.PLACE,"fused",1,"boot",t,t,t,hash,"s1",placeId="house",placeRevision=1,placeSide=side,accuracyMeters=10f)
    private fun reduce(plan:ContextPlan,evidence:List<ContextEvidence>,now:Long)=reducer.reduce(plan,cursor(),evidence,now,now)

    @Test fun walkingNeedsFreshContinuousClassifications(){
        val p=plan(ContextKind.SUSTAINED_ACTIVITY)
        assertNotNull(reduce(p,listOf(activity(0),activity(30_000),activity(60_000)),60_000).qualification)
        assertNull(reduce(p,listOf(activity(0),activity(30_000),activity(60_000),activity(65_000,ContextActivity.STILL)),65_000).qualification)
        assertNull(reduce(p,listOf(activity(0),activity(30_000),activity(60_000),ContextEvidence(EvidenceKind.GAP,"provider",1,"boot",45_000,45_000,45_000,hash,"s1")),60_000).qualification)
        assertNull(reduce(p,listOf(activity(0),activity(91_000),activity(120_000)),120_000).qualification)
        assertNull(reduce(p,listOf(activity(0),activity(30_000),activity(60_000,confidence=49)),60_000).qualification)
    }

    @Test fun windowIsHalfOpenAndDoesNotCreditPreWindow(){
        val p=plan(ContextKind.SUSTAINED_ACTIVITY,ContextWindows.Once(LocalDate.parse("1970-01-01"),LocalTime.of(0,1),LocalTime.of(0,3)))
        val old=listOf(activity(0),activity(30_000),activity(60_000))
        assertNull(reduce(p,old,60_000).qualification)
        val fresh=listOf(activity(60_000),activity(90_000),activity(120_000))
        assertNotNull(reduce(p,fresh,120_000).qualification)
        assertNull(reduce(p,fresh,180_000).qualification)
    }

    @Test fun enterRequiresOutsideAfterActivationAndUnknownBreaksInside(){
        val p=plan(ContextKind.PLACE_ENTER,place="house")
        assertNull(reduce(p,listOf(place(0,PlaceSide.INSIDE),place(30_000,PlaceSide.INSIDE)),30_000).qualification)
        val crossing=listOf(place(0,PlaceSide.OUTSIDE),place(30_000,PlaceSide.OUTSIDE),place(60_000,PlaceSide.INSIDE),place(70_000,PlaceSide.INSIDE),place(90_000,PlaceSide.INSIDE))
        assertNotNull(reduce(p,crossing,90_000).qualification)
        assertNotNull(reduce(p,crossing+place(45_000,PlaceSide.UNKNOWN),90_000).qualification)
        assertNotNull(reduce(p,crossing+listOf(place(45_000,PlaceSide.UNKNOWN),place(50_000,PlaceSide.OUTSIDE)),90_000).qualification)
        assertNull(reduce(p,crossing+place(75_000,PlaceSide.UNKNOWN),90_000).qualification)
        val already=plan(ContextKind.PLACE_ENTER,place="house",allow=true)
        assertNotNull(reduce(already,listOf(place(0,PlaceSide.INSIDE),place(30_000,PlaceSide.INSIDE)),30_000).qualification)
        assertNull(reduce(already,listOf(place(0,PlaceSide.INSIDE),place(15_000,PlaceSide.UNKNOWN),place(30_000,PlaceSide.INSIDE)),30_000).qualification)
    }

    @Test fun walkingPlaceAllowsAsynchronousFreshFixes(){
        val p=plan(ContextKind.PLACE_AND_WALKING,place="house")
        val walking=listOf(activity(0),activity(30_000),activity(60_000))
        assertNotNull(reduce(p,walking+listOf(place(25_000,PlaceSide.INSIDE),place(45_000,PlaceSide.INSIDE),place(65_000,PlaceSide.INSIDE)),65_000).qualification)
        assertNull(reduce(p,walking+listOf(place(25_000,PlaceSide.INSIDE),place(45_000,PlaceSide.OUTSIDE),place(65_000,PlaceSide.INSIDE)),65_000).qualification)
    }

    @Test fun recurringDoesNotCloseFutureSkippedOccurrence(){
        val windows=ContextWindows.Recurring(LocalDate.parse("2026-03-08"),LocalTime.of(2,30),LocalTime.of(3,30),ContextRecurrence("daily"),maxOccurrences=1)
        val p=plan(ContextKind.SUSTAINED_ACTIVITY,windows)
        val before=java.time.Instant.parse("2026-03-07T12:00:00Z").toEpochMilli()
        assertNotEquals(ContextState.EXHAUSTED,reducer.reduce(p,cursor(),emptyList(),before,before).cursor.state)
        val after=java.time.Instant.parse("2026-03-08T08:00:00Z").toEpochMilli()
        assertEquals(ContextState.EXHAUSTED,reducer.reduce(p,cursor(),emptyList(),after,after).cursor.state)
    }

    @Test fun geometryUsesAccuracyDisc(){
        val shape=PlaceShape(GeoPoint(40.0,-74.0),100.0,30.0,true)
        assertEquals(PlaceSide.INSIDE,PlaceGeometry.assess(shape,GeoPoint(40.0,-74.0),10.0).side)
        assertEquals(PlaceSide.UNKNOWN,PlaceGeometry.assess(shape,GeoPoint(40.0,-74.0),30.0).side)
    }
    @Test fun orderedFallbackOnlyUsesEvidenceAfterItsActivation(){
        val thursday=ContextStage("thursday",0,ContextWindows.Once(LocalDate.parse("2026-10-08"),LocalTime.of(10,0),LocalTime.of(13,0)),ContextCondition(ContextKind.SUSTAINED_ACTIVITY))
        val friday=ContextStage("friday",1,ContextWindows.Once(LocalDate.parse("2026-10-09"),LocalTime.of(14,0),LocalTime.of(17,0)),ContextCondition(ContextKind.SUSTAINED_ACTIVITY))
        val p=ContextPlan("plan",1,hash,"grant","device","Fallback",null,"UTC","no_urgency",listOf(thursday,friday))
        val closed=java.time.Instant.parse("2026-10-08T13:00:00Z").toEpochMilli()
        val first=reducer.reduce(p,cursor(),emptyList(),closed,closed)
        assertEquals(1,first.cursor.stageOrdinal)
        val fridayStart=java.time.Instant.parse("2026-10-09T14:00:00Z").toEpochMilli()
        fun sample(t:Long)=ContextEvidence(EvidenceKind.ACTIVITY,"ar",1,"boot",t,t,t,hash,"friday",activity=ContextActivity.WALKING,confidence=90)
        val fresh=listOf(sample(fridayStart),sample(fridayStart+30_000),sample(fridayStart+60_000))
        val success=reducer.reduce(p,first.cursor,fresh,fridayStart+60_000,fridayStart+60_000)
        assertEquals("friday",success.qualification?.stageId)
        assertNull(reducer.reduce(p,first.cursor.copy(consumed=true),fresh,fridayStart+60_000,fridayStart+60_000).qualification)
    }

    @Test fun vehicleDepartureRequiresExitTravelAndMaterialDistance(){
        val p=plan(ContextKind.PROPERTY_DEPARTURE_VEHICLE,place="house")
        fun fix(t:Long,side:PlaceSide,beyond:Float=0f,displacement:Float=0f)=place(t,side).copy(distanceBeyondOuterMeters=beyond,displacementFromInsideMeters=displacement)
        val path=listOf(fix(0,PlaceSide.INSIDE),fix(30_000,PlaceSide.INSIDE),fix(60_000,PlaceSide.OUTSIDE),fix(90_000,PlaceSide.OUTSIDE,550f,550f),fix(120_000,PlaceSide.OUTSIDE,560f,560f))
        val vehicle=listOf(activity(60_000,ContextActivity.IN_VEHICLE),activity(90_000,ContextActivity.IN_VEHICLE),activity(120_000,ContextActivity.IN_VEHICLE))
        assertNotNull(reduce(p,path+vehicle,120_000).qualification)
        assertNull(reduce(p,path.map{it.copy(distanceBeyondOuterMeters=if(it.distanceBeyondOuterMeters==null) null else 400f)}+vehicle,120_000).qualification)
        assertNull(reduce(p,path+vehicle+activity(95_000,ContextActivity.WALKING),120_000).qualification)
        assertNull(reduce(p,path+listOf(activity(60_000,ContextActivity.WALKING),activity(90_000,ContextActivity.WALKING),activity(120_000,ContextActivity.WALKING)),120_000).qualification)
    }

    @Test fun oldGenerationAndOutOfOrderDuplicateCannotCreateNewCandidate(){
        val p=plan(ContextKind.SUSTAINED_ACTIVITY)
        val samples=listOf(activity(60_000),activity(0),activity(30_000),activity(30_000))
        assertNotNull(reduce(p,samples,60_000).qualification)
        assertNull(reduce(p,samples.map{it.copy(generation=0)},60_000).qualification)
        assertNull(reduce(p,samples+activity(30_000,ContextActivity.STILL),60_000).qualification)
    }
    @Test fun gapBreaksEntryBaselineAndDepartureEpisode(){
        val gap=ContextEvidence(EvidenceKind.GAP,"provider",1,"boot",45_000,45_000,45_000,hash,"s1")
        val entering=listOf(place(0,PlaceSide.OUTSIDE),place(30_000,PlaceSide.OUTSIDE),place(60_000,PlaceSide.INSIDE),place(75_000,PlaceSide.INSIDE),place(90_000,PlaceSide.INSIDE))
        assertNull(reduce(plan(ContextKind.PLACE_ENTER,place="house"),entering+gap,90_000).qualification)
        val vehicle=listOf(activity(60_000,ContextActivity.IN_VEHICLE),activity(90_000,ContextActivity.IN_VEHICLE),activity(120_000,ContextActivity.IN_VEHICLE))
        val path=listOf(place(0,PlaceSide.INSIDE),place(30_000,PlaceSide.INSIDE),place(60_000,PlaceSide.OUTSIDE),place(90_000,PlaceSide.OUTSIDE).copy(distanceBeyondOuterMeters=550f,displacementFromInsideMeters=550f),place(120_000,PlaceSide.OUTSIDE).copy(distanceBeyondOuterMeters=560f,displacementFromInsideMeters=560f))
        assertNull(reduce(plan(ContextKind.PROPERTY_DEPARTURE_VEHICLE,place="house"),path+vehicle+gap,120_000).qualification)
    }

    @Test fun optionalRoadCorridorAddsFreshCorroboration(){
        val base=plan(ContextKind.PROPERTY_DEPARTURE_VEHICLE,place="house")
        val condition=base.stages.single().condition.copy(roadExitId="road",roadExitRevision=1)
        val p=base.copy(stages=listOf(base.stages.single().copy(condition=condition)))
        val property=listOf(place(0,PlaceSide.INSIDE),place(30_000,PlaceSide.INSIDE),place(60_000,PlaceSide.OUTSIDE),place(90_000,PlaceSide.OUTSIDE).copy(distanceBeyondOuterMeters=550f,displacementFromInsideMeters=550f),place(120_000,PlaceSide.OUTSIDE).copy(distanceBeyondOuterMeters=560f,displacementFromInsideMeters=560f))
        val vehicle=listOf(activity(60_000,ContextActivity.IN_VEHICLE),activity(90_000,ContextActivity.IN_VEHICLE),activity(120_000,ContextActivity.IN_VEHICLE))
        assertNull(reduce(p,property+vehicle,120_000).qualification)
        val corridor=listOf(place(75_000,PlaceSide.INSIDE).copy(placeId="road"),place(105_000,PlaceSide.INSIDE).copy(placeId="road"))
        assertNotNull(reduce(p,property+vehicle+corridor,120_000).qualification)
    }
    @Test fun anyModeExitNeedsStableInsideThenOutsideAndNeverStartingOutside() {
        val p=plan(ContextKind.PLACE_EXIT,place="house")
        val path=listOf(place(0,PlaceSide.INSIDE),place(30_000,PlaceSide.INSIDE),place(60_000,PlaceSide.OUTSIDE),place(90_000,PlaceSide.OUTSIDE))
        assertNotNull(reduce(p,path,90_000).qualification)
        assertNotNull(reduce(p,path+place(45_000,PlaceSide.UNKNOWN),90_000).qualification)
        assertNotNull(reduce(p,path+listOf(activity(60_000),activity(90_000)),90_000).qualification)
        assertNull(reduce(p,path.drop(2),90_000).qualification)
        assertNull(reduce(p,path+place(75_000,PlaceSide.UNKNOWN),90_000).qualification)
        assertNull(reduce(p,path+place(75_000,PlaceSide.INSIDE),90_000).qualification)
        assertNull(reduce(p,path,120_000).qualification)
        assertNull(reduce(p,path.map{it.copy(placeRevision=2)},90_000).qualification)
        assertNull(reduce(p,path.map{it.copy(placeId="cabin")},90_000).qualification)
        assertNull(reduce(p,path+ContextEvidence(EvidenceKind.GAP,"provider",1,"boot",45_000,45_000,45_000,hash,"s1"),90_000).qualification)
    }

    @Test fun departureQualifiesAtFifteenSecondsButNotOneMillisecondEarlier() {
        val p=plan(ContextKind.PLACE_EXIT,place="house")
        val baseline=listOf(place(0,PlaceSide.INSIDE),place(30_000,PlaceSide.INSIDE),place(60_000,PlaceSide.OUTSIDE))
        assertNull(reduce(p,baseline+place(74_999,PlaceSide.OUTSIDE),74_999).qualification)
        assertNotNull(reduce(p,baseline+place(75_000,PlaceSide.OUTSIDE),75_000).qualification)
        assertNull(reduce(p,baseline.drop(2)+place(75_000,PlaceSide.OUTSIDE),75_000).qualification)
        assertNull(reduce(p,baseline.map{if(it.elapsedMs==30_000L)it.copy(elapsedMs=15_000,receivedElapsedMs=15_000,atEpochMs=15_000)else it}+place(75_000,PlaceSide.OUTSIDE),75_000).qualification)
    }

    @Test fun shorterDepartureStillRejectsInterruptedInaccurateAndStaleEvidence() {
        val p=plan(ContextKind.PLACE_EXIT,place="house")
        val path=listOf(place(0,PlaceSide.INSIDE),place(30_000,PlaceSide.INSIDE),place(60_000,PlaceSide.OUTSIDE),place(75_000,PlaceSide.OUTSIDE))
        for(side in listOf(PlaceSide.UNKNOWN,PlaceSide.INSIDE)) {
            assertNull(reduce(p,path+place(67_500,side),75_000).qualification)
        }
        assertNull(reduce(p,path,95_001).qualification)
        assertNull(reduce(p,path+ContextEvidence(EvidenceKind.GAP,"provider",1,"boot",67_500,67_500,67_500,hash,"s1"),75_000).qualification)
    }

    @Test fun arrivalRequiresThreeSeparatedFixesAndFifteenSecondsOnTheNewSide() {
        val p=plan(ContextKind.PLACE_ENTER,place="house")
        val baseline=listOf(place(0,PlaceSide.OUTSIDE),place(30_000,PlaceSide.OUTSIDE),place(60_000,PlaceSide.INSIDE))
        assertNull(reduce(p,baseline+place(75_000,PlaceSide.INSIDE),75_000).qualification)
        assertNull(reduce(p,baseline+listOf(place(61_000,PlaceSide.INSIDE),place(75_000,PlaceSide.INSIDE)),75_000).qualification)
        val middle = place(65_000,PlaceSide.INSIDE)
        assertNull(reduce(p,baseline+listOf(middle,middle,place(74_999,PlaceSide.INSIDE)),74_999).qualification)
        assertNotNull(reduce(p,baseline+listOf(middle,place(75_000,PlaceSide.INSIDE)),75_000).qualification)
        assertNull(reduce(p,baseline+listOf(middle,middle.copy(placeSide=PlaceSide.UNKNOWN),place(75_000,PlaceSide.INSIDE)),75_000).qualification)
    }

    @Test fun confirmedOriginSurvivesEvictionButExpiresAndRejectsGapsOrContradictions() {
        val p = plan(ContextKind.PLACE_ENTER, place = "house")
        val outside = listOf(place(0, PlaceSide.OUTSIDE), place(30_000, PlaceSide.OUTSIDE))
        val before = reduce(p, outside, 30_000).cursor
        assertTrue(before.hasFreshPlaceOrigin(30_000))
        val inside = listOf(place(60_000,PlaceSide.INSIDE),place(65_000,PlaceSide.INSIDE),place(75_000,PlaceSide.INSIDE))
        assertNotNull(reducer.reduce(p,before,inside,75_000,75_000).qualification)
        val gap = activity(55_000).copy(kind=EvidenceKind.GAP)
        val afterGap = reducer.reduce(p,before,inside+gap,75_000,75_000)
        assertNull(afterGap.qualification)
        assertNull(afterGap.cursor.placeOrigin)
        val contradiction = place(20_000,PlaceSide.UNKNOWN)
        assertNull(reducer.reduce(p,before,inside+contradiction,75_000,75_000).qualification)
        assertNull(reducer.reduce(p.copy(desiredRevision=2),before,inside,75_000,75_000).qualification)
        val late = inside.map { it.copy(atEpochMs=it.atEpochMs+PLACE_ORIGIN_MAX_AGE_MS,
            elapsedMs=it.elapsedMs+PLACE_ORIGIN_MAX_AGE_MS, receivedElapsedMs=it.receivedElapsedMs+PLACE_ORIGIN_MAX_AGE_MS) }
        val at = late.last().elapsedMs
        assertFalse(before.hasFreshPlaceOrigin(at))
        assertNull(reducer.reduce(p,before,late,at,at).qualification)
    }

    @Test fun overlappingEligibilityStatusDoesNotReusePriorDailyOccurrence() {
        val windows = ContextWindows.Recurring(LocalDate.parse("1970-01-01"), LocalTime.of(0,0), LocalTime.of(0,5),ContextRecurrence("daily"))
        val p = plan(ContextKind.PLACE_ENTER, windows, place = "house")
        val previous = reduce(p,listOf(place(0,PlaceSide.OUTSIDE),place(30_000,PlaceSide.OUTSIDE)),30_000).cursor
        val inside = listOf(60_000L,65_000L,75_000L).map { place(86_400_000L+it,PlaceSide.INSIDE) }
        val next = reducer.reduce(p,previous,inside,inside.last().elapsedMs,inside.last().elapsedMs)
        assertEquals("1970-01-01", previous.activeOccurrenceId)
        assertEquals("1970-01-02", next.cursor.activeOccurrenceId)
        assertEquals(86_700_000L,next.cursor.activeOccurrenceEndsAtMs)
        assertEquals(ContextState.ELIGIBLE, next.cursor.state)
        assertNull(next.qualification)
        assertNull(next.cursor.placeOrigin)
    }

    @Test fun backlogDeliveryKeepsLocationEventTimeAndRejectsStaleDestination() {
        val p = plan(ContextKind.PLACE_ENTER, place = "house")
        val input = listOf(place(0,PlaceSide.OUTSIDE),place(30_000,PlaceSide.OUTSIDE),
            place(60_000,PlaceSide.INSIDE),place(65_000,PlaceSide.INSIDE),place(75_000,PlaceSide.INSIDE))
        assertNotNull(reduce(p,input.map { it.copy(receivedElapsedMs=90_000L) },90_000L).qualification)
        val stale = input.map { it.copy(receivedElapsedMs=96_000L) }
        assertNull(reduce(p,stale,96_000L).qualification)
        val newFix = place(114_000,PlaceSide.INSIDE)
        assertNull(reduce(p,stale+newFix,114_000L).qualification)
    }

    @Test fun nearbyBuildingConfirmationDiscsRemainDistinctDespiteCoarseFenceOverlap() {
        val house=PlaceShape(GeoPoint(40.0,-74.0),20.0,30.0,false)
        val cabin=house.copy(center=GeoPoint(40.0,-73.997))
        assertEquals(PlaceSide.INSIDE,PlaceGeometry.assess(house,house.center,8.0).side)
        assertEquals(PlaceSide.OUTSIDE,PlaceGeometry.assess(cabin,house.center,8.0).side)
        assertEquals(PlaceSide.UNKNOWN,PlaceGeometry.assess(house,house.center,30.0).side)
        assertEquals(PlaceSide.UNKNOWN,PlaceGeometry.assess(house,house.center,150.0).side)
    }

    @Test fun crossingCannotCommitWithoutTimeForNormalAlarmHandoff(){
        val p=plan(ContextKind.PLACE_EXIT,ContextWindows.Once(LocalDate.parse("1970-01-01"),LocalTime.of(0,0),LocalTime.of(0,2)),"house")
        val evidence=listOf(place(0,PlaceSide.INSIDE),place(30_000,PlaceSide.INSIDE),place(99_000,PlaceSide.OUTSIDE),place(114_000,PlaceSide.OUTSIDE))
        assertNotNull(reduce(p,evidence,114_000).qualification)
        assertNull(reduce(p,evidence,115_000).qualification)
        assertNull(reduce(p,evidence,120_000).qualification)
    }

}

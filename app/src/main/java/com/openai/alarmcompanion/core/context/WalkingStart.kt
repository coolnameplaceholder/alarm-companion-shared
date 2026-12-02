package com.openai.alarmcompanion.core.context

/** Brief walking: a recognized WALKING signal, or three actual detector events.
 * No interpolation, duration, fabricated confidence or historical step totals. */
object WalkingStart {
    const val STEP_WINDOW_MS=10_000L
    const val STEP_SPACING_MS=250L
    fun assess(input:List<ContextEvidence>,now:Long):WalkingProgress {
        val events=WalkingEpisode.normalize(input).filter{now-it.elapsedMs in 0..WalkingEpisode.FRESH_MS}
        val detected=events.firstOrNull{(it.kind==EvidenceKind.ACTIVITY&&it.activity==ContextActivity.WALKING&&it.confidence>=50)||
            (it.kind==EvidenceKind.TRANSITION&&it.activity==ContextActivity.WALKING&&it.detail=="enter")}
        if(detected!=null)return WalkingProgress(goodSamples=1,qualified=true,reason="ready",firstElapsed=detected.elapsedMs,lastElapsed=detected.elapsedMs)
        val allSteps=events.filter{it.kind==EvidenceKind.STEP&&it.source=="android_step_detector"}
            .distinctBy{it.elapsedMs}.sortedBy{it.elapsedMs}
        // Window is event-time, not arrival-time: a fresh delayed batch can still prove three steps.
        val latest=allSteps.lastOrNull()?.elapsedMs?:return WalkingProgress()
        val steps=allSteps.filter{latest-it.elapsedMs<=STEP_WINDOW_MS}
        val accepted=mutableListOf<ContextEvidence>()
        for(step in steps)if(accepted.isEmpty()||step.elapsedMs-accepted.last().elapsedMs>=STEP_SPACING_MS)accepted.add(step)
        // Native steps can include running. Fresh confident RUNNING/vehicle evidence vetoes this path.
        if(events.any{it.kind==EvidenceKind.ACTIVITY&&it.activity in setOf(ContextActivity.RUNNING,ContextActivity.IN_VEHICLE)&&
                it.confidence>=80&&it.elapsedMs>=steps.first().elapsedMs-20_000L&&it.elapsedMs<=latest+20_000L})return WalkingProgress(reason="negative_evidence")
        val count=accepted.size.coerceAtMost(3)
        return WalkingProgress(goodSamples=count,qualified=count>=3,reason=if(count>=3)"ready"else if(count>0)"steps_more"else "no_recent_data",
            firstElapsed=accepted.firstOrNull()?.elapsedMs,lastElapsed=accepted.lastOrNull()?.elapsedMs,steps=count)
    }
}

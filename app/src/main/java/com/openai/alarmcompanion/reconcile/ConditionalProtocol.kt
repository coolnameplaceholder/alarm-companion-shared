package com.openai.alarmcompanion.reconcile

import com.openai.alarmcompanion.core.context.*
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/** Strict v1 boundary; raw definition bytes remain in the store for hash identity. */
object ConditionalProtocol {
    data class Desired(val plan: ContextPlan, val definitionJson: String, val mode: String, val consumed:Boolean=false)
    data class Snapshot(val plans: List<Desired>, val places: List<JSONObject>, val nextCursor:String?)

    fun desired(json: String): Snapshot {
        val root = JSONObject(json)
        require(root.getString("version") == "1") { "unsupported_conditional_protocol" }
        val placeArray = root.optJSONArray("places") ?: JSONArray()
        require(placeArray.length() <= 100)
        val places = (0 until placeArray.length()).map { placeArray.getJSONObject(it) }
        val revisions = places.associate { it.getString("place_id") to it.getLong("revision") }
        val plansArray = root.getJSONArray("plans")
        require(plansArray.length() <= 100) { "conditional_capacity_exceeded" }
        val plans = (0 until plansArray.length()).map { index ->
            val row = plansArray.getJSONObject(index)
            val raw = row.getString("definition_json")
            require(raw.length <= 64_000)
            val definition = JSONObject(raw)
            require(definition.getString("schema") == "conditional_plan.v1")
            val mode = definition.optString("mode", "dry_run")
            require(mode == "dry_run" || mode == "live")
            val timezone = definition.getString("timezone")
            ZoneId.of(timezone)
            val stagesArray = definition.getJSONArray("stages")
            require(stagesArray.length() in 1..8)
            val stages = (0 until stagesArray.length()).map { ordinal ->
                val s = stagesArray.getJSONObject(ordinal)
                val w = s.getJSONObject("windows")
                val windows = when (w.getString("kind")) {
                    "always" -> ContextWindows.Always(s.optString("expires_at").takeIf { it.isNotEmpty() }?.let { java.time.Instant.parse(it).toEpochMilli() })
                    "once" -> ContextWindows.Once(LocalDate.parse(w.getString("date")),LocalTime.parse(w.getString("start")),LocalTime.parse(w.getString("end")),offsetSeconds(w.optString("start_offset").takeIf{it.isNotEmpty()}),offsetSeconds(w.optString("end_offset").takeIf{it.isNotEmpty()}))
                    "recurring" -> {
                        val r=w.getJSONObject("recurrence")
                        val weekdays=r.optJSONArray("weekdays")?.let{a->(0 until a.length()).map{a.getInt(it)}.toSet()}?:emptySet()
                        val recurrence=ContextRecurrence(r.getString("kind"),weekdays,r.optInt("interval",1),r.optInt("day_of_month").takeIf{r.has("day_of_month")},r.optInt("month").takeIf{r.has("month")})
                        require(recurrence.kind in setOf("daily","weekdays","weekly","every_n_weeks","monthly","every_n_months","yearly"))
                        require(recurrence.interval in 1..52 && weekdays.all{it in 1..7})
                        val dst=w.getJSONObject("dst")
                        require(dst.getString("gap")=="skip_occurrence" && dst.getString("overlap")=="earlier_offset")
                        ContextWindows.Recurring(LocalDate.parse(w.getString("start_date")),LocalTime.parse(w.getString("start")),LocalTime.parse(w.getString("end")),recurrence,w.optInt("max_occurrences").takeIf{w.has("max_occurrences")},w.optString("end_date").takeIf{it.isNotEmpty()}?.let(LocalDate::parse))
                    }
                    else -> error("unsupported_window")
                }
                val c=s.getJSONObject("condition")
                val kind=when(c.getString("kind")){
                    "walking_start" -> ContextKind.WALKING_START
                    "sustained_activity" -> ContextKind.SUSTAINED_ACTIVITY
                    "place_enter" -> ContextKind.PLACE_ENTER
                    "place_exit" -> ContextKind.PLACE_EXIT
                    "place_and_walking" -> ContextKind.PLACE_AND_WALKING
                    "property_departure_vehicle" -> ContextKind.PROPERTY_DEPARTURE_VEHICLE
                    else -> error("unsupported_condition")
                }
                if(kind in setOf(ContextKind.WALKING_START,ContextKind.SUSTAINED_ACTIVITY,ContextKind.PLACE_AND_WALKING)) require(c.getString("activity")=="WALKING")
                if(kind==ContextKind.PROPERTY_DEPARTURE_VEHICLE) require(c.optString("travel_role","driver_or_passenger")=="driver_or_passenger")
                val place = when(kind){ContextKind.PROPERTY_DEPARTURE_VEHICLE->c.getString("property");ContextKind.PLACE_ENTER,ContextKind.PLACE_EXIT,ContextKind.PLACE_AND_WALKING->c.getString("place");else->null}
                val revision = place?.let { c.optLong(if(kind==ContextKind.PROPERTY_DEPARTURE_VEHICLE) "property_revision" else "place_revision",revisions[it]?:0L) }
                if(place!=null)require(revision!=null && revision>0L){"place_configuration_required"}
                ContextStage(s.getString("stage_id"),ordinal,windows,ContextCondition(kind,place,revision,c.optBoolean("allow_already_inside",false),c.optString("road_exit").takeIf{it.isNotEmpty()},c.optLong("road_exit_revision").takeIf{it>0}))
            }
            val deliveryObject=definition.optJSONObject("delivery")
            val delivery=when { deliveryObject?.optBoolean("calendar_only")==true -> "calendar_only"; deliveryObject?.optString("alert_policy")=="urgent" -> "high"; deliveryObject?.optString("alert_policy")=="gentle" -> "low"; deliveryObject?.optString("alert_policy")=="none" -> "calendar_only"; else -> deliveryObject?.optString("urgency","no_urgency")?:"no_urgency" }
            val plan=ContextPlan(row.getString("plan_id"),row.getLong("desired_revision"),row.getString("definition_hash"),row.getString("grant_id"),row.getString("device_id"),definition.getString("label"),if(definition.has("notes")&&!definition.isNull("notes")) definition.getString("notes") else null,timezone,delivery,stages,row.optBoolean("canceled",false),if(definition.has("note_title")&&!definition.isNull("note_title"))definition.getString("note_title")else null,definition.optString("notes_preview","body"))
            // Resolve once-boundary errors before accepting a definition.
            plan.stages.forEach { if(it.windows is ContextWindows.Once) it.windows.occurrences(ZoneId.of(timezone),0) }
            Desired(plan,raw,mode,row.optBoolean("consumed",false))
        }
        return Snapshot(plans,places,root.optString("next_cursor").takeIf{it.isNotEmpty()&&it!="null"})
    }

    private fun offsetSeconds(raw:String?):Int? {
        if(raw==null)return null
        require(raw.matches(Regex("[+-]\\d\\d:\\d\\d")))
        val sign=if(raw[0]=='-')-1 else 1
        return sign*(raw.substring(1,3).toInt()*3600+raw.substring(4,6).toInt()*60)
    }

    fun reportBody(reports:List<com.openai.alarmcompanion.data.SqliteConditionalStore.Report>):String = JSONObject().put("version","1").put("events",JSONArray().also{a->reports.forEach{r->a.put(JSONObject().put("plan_id",r.planId).put("grant_id",r.grantId).put("device_sequence",r.sequence).put("kind",r.kind).put("revision",r.revision).put("definition_hash",r.hash).put("payload",r.payload).put("observed_at",r.observedAt))}}).toString()
}

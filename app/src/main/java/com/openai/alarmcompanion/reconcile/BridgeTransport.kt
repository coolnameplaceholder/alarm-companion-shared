package com.openai.alarmcompanion.reconcile

import com.openai.alarmcompanion.core.AlarmMode
import com.openai.alarmcompanion.core.ScheduleEntityKind
import com.openai.alarmcompanion.time.AlarmTimeException
import com.openai.alarmcompanion.time.OneTimeAlarmTime
import java.net.HttpURLConnection
import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Instant
import java.util.Base64
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class BridgeTransportException(val code: String, message: String, cause: Throwable? = null) : Exception(message, cause)

interface BridgeTransport {
    fun fetchActivity(query: Map<String, String>): String = throw BridgeTransportException("unsupported_activity", "Activity requires a compatible bridge")
    fun fetchActivityStats(query: Map<String, String>): String = throw BridgeTransportException("unsupported_activity_stats", "Stats require a compatible bridge")
    fun fetchConditionalDesired(cursor: String? = null): String = throw BridgeTransportException("unsupported_conditional", "Context rules require a compatible bridge")
    fun fetchConditional(planId: String): String = throw BridgeTransportException("unsupported_conditional", "Context rules require a compatible bridge")
    fun uploadConditionalReports(body: String): String = throw BridgeTransportException("unsupported_conditional", "Context reports require a compatible bridge")
    fun mutateConditional(operation: String, body: String): String = throw BridgeTransportException("unsupported_conditional", "Context editing requires a compatible bridge")
    fun fetchPlaces(): String = throw BridgeTransportException("unsupported_places", "Places require a compatible bridge")
    fun configurePlace(body: String): String = throw BridgeTransportException("unsupported_places", "Places require a compatible bridge")

    @Throws(BridgeTransportException::class)
    fun fetchDesired(): List<DesiredAlarmSnapshot>

    fun fetchScheduledActions(): List<com.openai.alarmcompanion.core.DesiredScheduledAction> = emptyList()

    fun uploadScheduledActionReport(report: ScheduledActionReport) {
        throw BridgeTransportException("scheduled_action_report_unsupported", "Transport does not implement scheduled action reports")
    }

    fun cancelScheduledAction(requestId: String, actionId: String): com.openai.alarmcompanion.core.DesiredScheduledAction {
        throw BridgeTransportException("scheduled_action_cancel_unsupported", "Transport does not implement scheduled action cancellation")
    }

    fun createMediaPause(requestId: String, executeAtEpochMs: Long): com.openai.alarmcompanion.core.DesiredScheduledAction {
        throw BridgeTransportException("scheduled_action_create_unsupported", "Transport does not implement media pause creation")
    }

    /** Read-only canonical schedule context. It never changes or arms local alarms. */
    fun fetchSchedule(fromEpochMs: Long, toEpochMs: Long): List<DesiredAlarmSnapshot> = fetchDesired()

    /** Bounded canonical text search; never mutates or arms alarms. */
    fun searchSchedule(query:String):List<DesiredAlarmSnapshot> = fetchDesired().filter{it.label.contains(query,true)}

    @Throws(BridgeTransportException::class)
    fun uploadReport(report: DeviceReportEnvelope)

    @Throws(BridgeTransportException::class)
    fun uploadHealth(report: DeviceHealthEnvelope) {
        throw BridgeTransportException("health_upload_unsupported", "Transport does not implement device health upload")
    }

    fun uploadPushToken(token: String) {
        throw BridgeTransportException("push_registration_unsupported", "Transport does not implement push token registration")
    }

    /** Online-only canonical mutation. The caller must exact-arm the returned revision before stopping output. */
    fun reschedule(request: RescheduleRequest): DesiredAlarmSnapshot {
        throw BridgeTransportException("reschedule_unsupported", "Transport does not implement canonical reschedule")
    }

    fun setAlertPolicy(request: AlertPolicyRequest): DesiredAlarmSnapshot {
        throw BridgeTransportException("policy_unsupported", "Transport does not implement alert policy mutation")
    }

    fun setPriority(request: PriorityRequest): DesiredAlarmSnapshot {
        throw BridgeTransportException("priority_unsupported", "Transport does not implement priority mutation")
    }

    fun patchDetails(request:DetailsPatchRequest):DesiredAlarmSnapshot {
        throw BridgeTransportException("details_unsupported","Details editing requires an updated server")
    }

    fun renameItem(request:TitleRequest):DesiredAlarmSnapshot {
        throw BridgeTransportException("title_unsupported","Title editing is not available on this server")
    }

    fun cancelFromControl(request: ControlCancelRequest): CanonicalCancelResult {
        throw BridgeTransportException("cancel_unsupported", "Transport does not implement Control Center cancellation")
    }

    fun linkCalendar(request: CalendarLinkRequest): DesiredAlarmSnapshot {
        throw BridgeTransportException("calendar_link_unsupported", "Transport does not implement Calendar linkage")
    }

    fun createCalendarAlert(request:CalendarAlertRequest):DesiredAlarmSnapshot {
        throw BridgeTransportException("calendar_alert_unsupported","Transport does not implement Calendar alert creation")
    }

    fun createCalendarSeriesAlert(request:CalendarSeriesAlertRequest):DesiredAlarmSnapshot {
        throw BridgeTransportException("calendar_series_alert_unsupported","Transport does not implement recurring Calendar alert creation")
    }

    fun createReminder(request:ReminderCreateRequest):DesiredAlarmSnapshot {
        throw BridgeTransportException("reminder_create_unsupported","Transport does not implement reminder creation")
    }

    fun createReminderSeries(request:ReminderSeriesCreateRequest):SeriesMutationResult {
        throw BridgeTransportException("reminder_series_create_unsupported","Transport does not implement recurring reminder creation")
    }
}

data class RescheduleRequest(
    val requestId: String,
    val alarmId: String,
    val targetLocalDate: String,
    val targetTimeLocal: String,
    val timezone: String,
    val scope:MutationScope=MutationScope.THIS_OCCURRENCE,
    val seriesId:String?=null,
    val occurrenceLocalDate:String?=null
)

enum class MutationScope { THIS_OCCURRENCE, THIS_AND_FOLLOWING }
data class TitleRequest(val requestId:String,val alarmId:String,val label:String,val expectedRevision:Long,val seriesId:String?=null,val occurrenceLocalDate:String?=null)
data class AlertPolicyRequest(val requestId:String,val alarmId:String,val policy:AlarmMode,val scope:MutationScope=MutationScope.THIS_OCCURRENCE,val seriesId:String?=null,val occurrenceLocalDate:String?=null)
data class PriorityRequest(val requestId:String,val alarmId:String,val priorityLevel:Int,val scope:MutationScope=MutationScope.THIS_OCCURRENCE,val seriesId:String?=null,val occurrenceLocalDate:String?=null)
data class ControlCancelRequest(val requestId:String,val alarmId:String,val scope:MutationScope=MutationScope.THIS_OCCURRENCE,val seriesId:String?=null,val occurrenceLocalDate:String?=null)
data class CanonicalCancelResult(val alarmId:String,val revision:Long,val duplicate:Boolean)
data class CalendarLinkRequest(
    val requestId:String,val alarmId:String,val calendarEventId:String,val calendarInstanceStartMs:Long,
    val calendarLeadMinutes:Int,val followEvent:Boolean=true,val scope:MutationScope=MutationScope.THIS_OCCURRENCE
)
data class CalendarAlertRequest(
    val requestId:String,val calendarEventId:String,val calendarInstanceStartMs:Long,val leadMinutes:Int,
    val fireAtEpochMs:Long,val displayTimezone:String,val label:String,val policy:AlarmMode
)
data class CalendarSeriesAlertRequest(
    val requestId:String,val calendarEventId:String,val calendarInstanceStartMs:Long,val leadMinutes:Int,
    val label:String,val policy:AlarmMode,val timeLocal:String,val timezone:String,val startDate:String,
    val endDate:String?,val recurrenceKind:String,val interval:Int=1,val weekdays:List<Int> = emptyList(),val dayOfMonth:Int?=null,val month:Int?=null
)
data class ReminderCreateRequest(
    val requestId:String,val fireAtEpochMs:Long,val displayTimezone:String,val label:String,val policy:AlarmMode,
    val entityKind:ScheduleEntityKind=ScheduleEntityKind.REMINDER,val durationMinutes:Int=0,val allDay:Boolean=false,
    val notes:String?=null,val location:String?=null,val priorityLevel:Int=1,
    val noteTitle:String?=null,val notesPreview:String="body"
)
data class ReminderSeriesCreateRequest(
    val requestId:String,val label:String,val policy:AlarmMode,val timeLocal:String,val timezone:String,val startDate:String,
    val endDate:String?,val recurrenceKind:String,val interval:Int=1,val weekdays:List<Int> = emptyList(),
    val dayOfMonth:Int?=null,val month:Int?=null,val entityKind:ScheduleEntityKind=ScheduleEntityKind.REMINDER,
    val durationMinutes:Int=0,val allDay:Boolean=false,val notes:String?=null,val location:String?=null,val priorityLevel:Int=1,
    val noteTitle:String?=null,val notesPreview:String="body"
)
data class DetailsPatchRequest(
    val requestId:String,val alarmId:String,val expectedRevision:Long,val scope:MutationScope,
    val notes:String?,val noteTitle:String?,val notesPreview:String
)
data class SeriesMutationResult(val seriesId:String,val revision:Long,val duplicate:Boolean,val materialized:Int,val desired:DesiredAlarmSnapshot?=null)

interface NonceSource { fun newNonce(): String }
object UuidNonceSource : NonceSource { override fun newNonce(): String = UUID.randomUUID().toString() }

interface EpochSecondsSource { fun nowEpochSeconds(): Long }
object SystemEpochSecondsSource : EpochSecondsSource { override fun nowEpochSeconds(): Long = System.currentTimeMillis() / 1000L }

data class SignedDeviceRequest(
    val method: String,
    val pathAndQuery: String,
    val body: String,
    val headers: Map<String, String>
)

class DeviceRequestSigner(
    private val config: DeviceBridgeConfig,
    private val nonceSource: NonceSource = UuidNonceSource,
    private val epochSecondsSource: EpochSecondsSource = SystemEpochSecondsSource
) {
    fun sign(method: String, pathAndQuery: String, body: String): SignedDeviceRequest {
        val timestamp = epochSecondsSource.nowEpochSeconds().toString()
        val nonce = nonceSource.newNonce()
        require(nonce.matches(Regex("[A-Za-z0-9._-]{16,128}"))) { "invalid nonce" }
        val canonical = canonicalDeviceRequest(method, pathAndQuery, config.keyId, timestamp, nonce, body)
        val signature = deviceHmacSha256Hex(config.secret, canonical)
        return SignedDeviceRequest(
            method = method.uppercase(),
            pathAndQuery = pathAndQuery,
            body = body,
            headers = linkedMapOf(
                "X-Alarm-Auth-Version" to "1",
                "X-Alarm-Key-Id" to config.keyId,
                "X-Alarm-Timestamp" to timestamp,
                "X-Alarm-Nonce" to nonce,
                "X-Alarm-Signature" to signature
            )
        )
    }
}

fun canonicalDeviceRequest(method: String, pathAndQuery: String, keyId: String, timestamp: String, nonce: String, body: String): String =
    listOf(
        "alarm-auth-v1",
        method.uppercase(),
        pathAndQuery,
        keyId,
        timestamp,
        nonce,
        deviceSha256Hex(body)
    ).joinToString("\n")

fun deviceHmacSha256Hex(secret: ByteArray, text: String): String {
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(secret, "HmacSHA256"))
    return mac.doFinal(text.toByteArray(StandardCharsets.UTF_8)).joinToString("") { "%02x".format(it) }
}

fun deviceSha256Hex(text: String): String = MessageDigest.getInstance("SHA-256")
    .digest(text.toByteArray(StandardCharsets.UTF_8))
    .joinToString("") { "%02x".format(it) }

class HttpUrlConnectionBridgeTransport(
    private val config: DeviceBridgeConfig,
    private val signer: DeviceRequestSigner = DeviceRequestSigner(config),
    private val connectTimeoutMs: Int = 10_000,
    private val readTimeoutMs: Int = 15_000,
    private val capacityObservation: ((String) -> Unit)? = null
) : BridgeTransport {

    private val baseUri: URI = validateBaseUrl(config.baseUrl)
    private fun queryPath(path: String, query: Map<String, String>): String = path + if (query.isEmpty()) "" else "?" + query.entries.sortedBy { it.key }.joinToString("&") {
        java.net.URLEncoder.encode(it.key, "UTF-8") + "=" + java.net.URLEncoder.encode(it.value, "UTF-8")
    }
    override fun fetchActivity(query: Map<String, String>): String = execute("GET", queryPath("/v1/device/activity", query), "")
    override fun fetchActivityStats(query: Map<String, String>): String = execute("GET", queryPath("/v1/device/stats", query), "")
    override fun fetchConditionalDesired(cursor: String?): String {
        val query = cursor?.let { mapOf("cursor" to it) }.orEmpty()
        return try {
            execute("GET", queryPath("/v1/device/conditional-desired", query + ("daily_arrival_fallback_v1" to "1")), "")
        } catch (e: BridgeTransportException) {
            if (e.code != "http_400" || e.message?.contains("invalid_conditional_cursor") != true) throw e
            execute("GET", queryPath("/v1/device/conditional-desired", query), "")
        }
    }
    override fun fetchConditional(planId: String): String =
        execute("GET", queryPath("/v1/device/conditional", mapOf("plan_id" to planId)), "")
    override fun uploadConditionalReports(body: String): String = execute("POST", "/v1/device/conditional-reports", body)
    override fun mutateConditional(operation: String, body: String): String {
        require(operation in setOf("create", "update", "cancel")) { "invalid_conditional_operation" }
        return execute("POST", "/v1/device/conditional-$operation", body)
    }
    override fun fetchPlaces(): String = execute("GET", "/v1/device/places", "")
    override fun configurePlace(body: String): String = execute("POST", "/v1/device/place-configure", body)


    override fun fetchDesired(): List<DesiredAlarmSnapshot> {
        val response = execute("GET", "/v1/device/desired?daily_arrival_fallback_v1=1", "")
        return parseDesiredResponse(response)
    }

    override fun fetchScheduledActions(): List<com.openai.alarmcompanion.core.DesiredScheduledAction> =
        parseScheduledActions(execute("GET", "/v1/device/scheduled-actions", ""))

    override fun uploadScheduledActionReport(report: ScheduledActionReport) {
        val body = StrictProtocolJson.stringify(ProtocolJsonObject(linkedMapOf(
            "version" to ProtocolJsonString("1"),
            "acknowledgement_id" to ProtocolJsonString(report.acknowledgementId),
            "action_id" to ProtocolJsonString(report.actionId),
            "revision" to ProtocolJsonNumber(report.revision.toString()),
            "state" to ProtocolJsonString(report.state.name.lowercase()),
            "observed_at" to ProtocolJsonString(Instant.ofEpochMilli(report.observedAtEpochMs).toString()),
            "result_code" to (report.resultCode?.let(::ProtocolJsonString) ?: ProtocolJsonNull),
            "result_detail" to (report.resultDetail?.let(::ProtocolJsonString) ?: ProtocolJsonNull)
        )))
        validateScheduledActionReportResponse(execute("POST", "/v1/device/scheduled-action-reports", body), report.acknowledgementId)
    }

    override fun cancelScheduledAction(requestId: String, actionId: String): com.openai.alarmcompanion.core.DesiredScheduledAction {
        val body = StrictProtocolJson.stringify(ProtocolJsonObject(linkedMapOf(
            "version" to ProtocolJsonString("1"), "request_id" to ProtocolJsonString(requestId),
            "action_id" to ProtocolJsonString(actionId)
        )))
        return parseScheduledActions(execute("POST", "/v1/device/scheduled-action-cancel", body)).single()
    }

    override fun createMediaPause(requestId: String, executeAtEpochMs: Long): com.openai.alarmcompanion.core.DesiredScheduledAction {
        require(UUID.fromString(requestId).toString() == requestId.lowercase()) { "invalid request ID" }
        val body = StrictProtocolJson.stringify(ProtocolJsonObject(linkedMapOf(
            "version" to ProtocolJsonString("1"),
            "request_id" to ProtocolJsonString(requestId),
            "execute_at" to ProtocolJsonString(Instant.ofEpochMilli(executeAtEpochMs).toString())
        )))
        return parseScheduledActions(execute("POST", "/v1/device/scheduled-action-create", body)).single()
    }

    override fun fetchSchedule(fromEpochMs: Long, toEpochMs: Long): List<DesiredAlarmSnapshot> {
        require(toEpochMs >= fromEpochMs && toEpochMs - fromEpochMs <= 93L * 86_400_000L) { "invalid schedule range" }
        @Suppress("DEPRECATION")
        val from = java.net.URLEncoder.encode(Instant.ofEpochMilli(fromEpochMs).toString(), StandardCharsets.UTF_8.name())
        @Suppress("DEPRECATION")
        val to = java.net.URLEncoder.encode(Instant.ofEpochMilli(toEpochMs).toString(), StandardCharsets.UTF_8.name())
        return parseDesiredResponse(execute("GET", "/v1/device/schedule?from=$from&to=$to", ""))
    }

    override fun searchSchedule(query:String):List<DesiredAlarmSnapshot>{
        require(query.trim().length in 2..100){"invalid search query"}
        @Suppress("DEPRECATION")
        val encoded=java.net.URLEncoder.encode(query.trim(),StandardCharsets.UTF_8.name())
        return parseDesiredResponse(execute("GET","/v1/device/search?q=$encoded",""))
    }

    override fun uploadReport(report: DeviceReportEnvelope) {
        val body = encodeReport(report)
        val response = execute("POST", "/v1/device/reports", body)
        validateReportResponse(response, report)
    }

    override fun uploadHealth(report: DeviceHealthEnvelope) {
        val body = encodeHealth(report)
        val response = execute("POST", "/v1/device/health", body)
        validateHealthResponse(response)
    }

    override fun uploadPushToken(token: String) {
        require(token.isNotBlank() && token.length <= 4096) { "invalid push token" }
        val body = StrictProtocolJson.stringify(ProtocolJsonObject(linkedMapOf(
            "version" to ProtocolJsonString("1"),
            "token" to ProtocolJsonString(token)
        )))
        val response = execute("POST", "/v1/device/push-token", body)
        val root = try { StrictProtocolJson.parse(response) as? ProtocolJsonObject }
        catch (e: ProtocolJsonException) { throw BridgeTransportException("malformed_response", e.message ?: "Malformed push response", e) }
            ?: throw BridgeTransportException("malformed_response", "Push response must be an object")
        try {
            root.requireOnly(setOf("version", "accepted"))
            if (root.requireString("version") != "1" || !root.requireBoolean("accepted")) {
                throw ProtocolJsonException("Push token was not accepted")
            }
        } catch (e: ProtocolJsonException) {
            throw BridgeTransportException("malformed_response", e.message ?: "Malformed push response", e)
        }
    }

    override fun reschedule(request: RescheduleRequest): DesiredAlarmSnapshot {
        val fields=linkedMapOf<String,ProtocolJsonValue>(
            "version" to ProtocolJsonString("1"),
            "request_id" to ProtocolJsonString(request.requestId),
            "alarm_id" to ProtocolJsonString(request.alarmId),
            "target_local_date" to ProtocolJsonString(request.targetLocalDate),
            "target_time_local" to ProtocolJsonString(request.targetTimeLocal),
            "timezone" to ProtocolJsonString(request.timezone),
            "scope" to ProtocolJsonString(request.scope.name.lowercase())
        );request.seriesId?.let{fields["series_id"]=ProtocolJsonString(it)};request.occurrenceLocalDate?.let{fields["occurrence_local_date"]=ProtocolJsonString(it)}
        val body = StrictProtocolJson.stringify(ProtocolJsonObject(fields))
        return parseRescheduleResponse(execute("POST", "/v1/device/reschedule", body))
    }

    override fun setAlertPolicy(request: AlertPolicyRequest): DesiredAlarmSnapshot {
        require(request.policy in setOf(AlarmMode.NONE, AlarmMode.VIBRATE, AlarmMode.GENTLE, AlarmMode.URGENT))
        val fields=linkedMapOf<String,ProtocolJsonValue>(
            "version" to ProtocolJsonString("1"), "request_id" to ProtocolJsonString(request.requestId),
            "alarm_id" to ProtocolJsonString(request.alarmId),
            "alert_policy" to ProtocolJsonString(request.policy.name.lowercase()),
            "scope" to ProtocolJsonString(request.scope.name.lowercase())
        );request.seriesId?.let{fields["series_id"]=ProtocolJsonString(it)};request.occurrenceLocalDate?.let{fields["occurrence_local_date"]=ProtocolJsonString(it)}
        val body = StrictProtocolJson.stringify(ProtocolJsonObject(fields))
        return parseRescheduleResponse(execute("POST", "/v1/device/policy", body))
    }

    override fun patchDetails(request:DetailsPatchRequest):DesiredAlarmSnapshot {
        require(request.expectedRevision>0&&(request.notes?.length?:0)<=2000)
        require((request.noteTitle?.length?:0)<=200&&request.notesPreview in setOf("body","title"))
        val fields=linkedMapOf<String,ProtocolJsonValue>(
            "version" to ProtocolJsonString("1"),"request_id" to ProtocolJsonString(request.requestId),
            "alarm_id" to ProtocolJsonString(request.alarmId),"expected_revision" to ProtocolJsonNumber(request.expectedRevision.toString()),
            "scope" to ProtocolJsonString(request.scope.name.lowercase()),
            "notes" to (request.notes?.let(::ProtocolJsonString)?:ProtocolJsonNull),
            "note_title" to (request.noteTitle?.let(::ProtocolJsonString)?:ProtocolJsonNull),
            "notes_preview" to ProtocolJsonString(request.notesPreview)
        )
        return parseRescheduleResponse(execute("POST","/v1/device/details",StrictProtocolJson.stringify(ProtocolJsonObject(fields))))
    }

    override fun renameItem(request:TitleRequest):DesiredAlarmSnapshot {
        require(request.label.trim().isNotEmpty()&&request.label.length<=200&&request.expectedRevision>0)
        val fields=linkedMapOf<String,ProtocolJsonValue>(
            "version" to ProtocolJsonString("1"),"request_id" to ProtocolJsonString(request.requestId),
            "alarm_id" to ProtocolJsonString(request.alarmId),"label" to ProtocolJsonString(request.label.trim()),
            "expected_revision" to ProtocolJsonNumber(request.expectedRevision.toString())
        )
        request.seriesId?.let{fields["series_id"]=ProtocolJsonString(it)}
        request.occurrenceLocalDate?.let{fields["occurrence_local_date"]=ProtocolJsonString(it)}
        return parseRescheduleResponse(execute("POST","/v1/device/title",StrictProtocolJson.stringify(ProtocolJsonObject(fields))))
    }

    override fun setPriority(request:PriorityRequest):DesiredAlarmSnapshot {
        require(request.priorityLevel in 1..2)
        val fields=linkedMapOf<String,ProtocolJsonValue>(
            "version" to ProtocolJsonString("1"),"request_id" to ProtocolJsonString(request.requestId),
            "alarm_id" to ProtocolJsonString(request.alarmId),"priority_level" to ProtocolJsonNumber(com.openai.alarmcompanion.core.PriorityCompatibility.toWire(request.priorityLevel).toString()),
            "scope" to ProtocolJsonString(request.scope.name.lowercase())
        );request.seriesId?.let{fields["series_id"]=ProtocolJsonString(it)};request.occurrenceLocalDate?.let{fields["occurrence_local_date"]=ProtocolJsonString(it)}
        return parseRescheduleResponse(execute("POST","/v1/device/priority",StrictProtocolJson.stringify(ProtocolJsonObject(fields))))
    }

    override fun cancelFromControl(request: ControlCancelRequest): CanonicalCancelResult {
        val fields=linkedMapOf<String,ProtocolJsonValue>(
            "version" to ProtocolJsonString("1"),"request_id" to ProtocolJsonString(request.requestId),
            "alarm_id" to ProtocolJsonString(request.alarmId),"scope" to ProtocolJsonString(request.scope.name.lowercase())
        );request.seriesId?.let{fields["series_id"]=ProtocolJsonString(it)};request.occurrenceLocalDate?.let{fields["occurrence_local_date"]=ProtocolJsonString(it)}
        val body=StrictProtocolJson.stringify(ProtocolJsonObject(fields))
        val root=try{StrictProtocolJson.parse(execute("POST","/v1/device/cancel",body)) as? ProtocolJsonObject}
            catch(e:ProtocolJsonException){throw BridgeTransportException("malformed_response",e.message?:"Malformed cancel response",e)}
            ?:throw BridgeTransportException("malformed_response","Cancel response must be an object")
        try {
            if(root.requireString("version")!="1")throw ProtocolJsonException("Unsupported protocol version")
            return CanonicalCancelResult(root.requireString("alarm_id"),root.requireLong("revision"),root.requireBoolean("duplicate"))
        } catch(e:ProtocolJsonException){throw BridgeTransportException("malformed_response",e.message?:"Malformed cancel response",e)}
    }

    override fun linkCalendar(request: CalendarLinkRequest): DesiredAlarmSnapshot {
        val body=StrictProtocolJson.stringify(ProtocolJsonObject(linkedMapOf(
            "version" to ProtocolJsonString("1"),"request_id" to ProtocolJsonString(request.requestId),
            "alarm_id" to ProtocolJsonString(request.alarmId),"calendar_event_id" to ProtocolJsonString(request.calendarEventId),
            "calendar_instance_start_ms" to ProtocolJsonNumber(request.calendarInstanceStartMs.toString()),
            "calendar_lead_minutes" to ProtocolJsonNumber(request.calendarLeadMinutes.toString()),
            "calendar_link_mode" to ProtocolJsonString(if(request.followEvent)"follow_event" else "fixed"),
            "scope" to ProtocolJsonString(request.scope.name.lowercase())
        )))
        return parseRescheduleResponse(execute("POST","/v1/device/calendar-link",body))
    }

    override fun createCalendarAlert(request:CalendarAlertRequest):DesiredAlarmSnapshot{
        require(request.policy in setOf(AlarmMode.NONE,AlarmMode.VIBRATE,AlarmMode.GENTLE,AlarmMode.URGENT))
        val body=StrictProtocolJson.stringify(ProtocolJsonObject(linkedMapOf(
            "version" to ProtocolJsonString("1"),"request_id" to ProtocolJsonString(request.requestId),
            "calendar_event_id" to ProtocolJsonString(request.calendarEventId),"calendar_instance_start_ms" to ProtocolJsonNumber(request.calendarInstanceStartMs.toString()),
            "calendar_lead_minutes" to ProtocolJsonNumber(request.leadMinutes.toString()),"fire_at" to ProtocolJsonString(Instant.ofEpochMilli(request.fireAtEpochMs).toString()),
            "display_timezone" to ProtocolJsonString(request.displayTimezone),"label" to ProtocolJsonString(request.label),
            "alert_policy" to ProtocolJsonString(request.policy.name.lowercase())
        )))
        return parseRescheduleResponse(execute("POST","/v1/device/calendar-alert",body))
    }

    override fun createCalendarSeriesAlert(request:CalendarSeriesAlertRequest):DesiredAlarmSnapshot{
        require(request.policy in setOf(AlarmMode.NONE,AlarmMode.VIBRATE,AlarmMode.GENTLE,AlarmMode.URGENT))
        val recurrenceFields=linkedMapOf<String,ProtocolJsonValue>("kind" to ProtocolJsonString(request.recurrenceKind))
        if(request.recurrenceKind in setOf("every_n_weeks","every_n_months"))recurrenceFields["interval"]=ProtocolJsonNumber(request.interval.toString())
        if(request.weekdays.isNotEmpty())recurrenceFields["weekdays"]=ProtocolJsonArray(request.weekdays.map{ProtocolJsonNumber(it.toString())})
        request.dayOfMonth?.let{recurrenceFields["day_of_month"]=ProtocolJsonNumber(it.toString())}
        request.month?.let{recurrenceFields["month"]=ProtocolJsonNumber(it.toString())}
        val spec=linkedMapOf<String,ProtocolJsonValue>(
            "label" to ProtocolJsonString(request.label),"mode" to ProtocolJsonString(if(request.policy==AlarmMode.VIBRATE)"vibrate" else if(request.policy==AlarmMode.NONE)"silent" else "loud"),
            "alert_policy" to ProtocolJsonString(request.policy.name.lowercase()),"time_local" to ProtocolJsonString(request.timeLocal),
            "timezone" to ProtocolJsonString(request.timezone),"start_date" to ProtocolJsonString(request.startDate),
            "recurrence" to ProtocolJsonObject(recurrenceFields)
        )
        request.endDate?.let{spec["end_date"]=ProtocolJsonString(it)}
        val body=StrictProtocolJson.stringify(ProtocolJsonObject(linkedMapOf(
            "version" to ProtocolJsonString("1"),"request_id" to ProtocolJsonString(request.requestId),
            "calendar_event_id" to ProtocolJsonString(request.calendarEventId),"calendar_instance_start_ms" to ProtocolJsonNumber(request.calendarInstanceStartMs.toString()),
            "calendar_lead_minutes" to ProtocolJsonNumber(request.leadMinutes.toString()),"spec" to ProtocolJsonObject(spec)
        )))
        return parseRescheduleResponse(execute("POST","/v1/device/calendar-series-alert",body))
    }

    override fun createReminder(request:ReminderCreateRequest):DesiredAlarmSnapshot{
        require(request.policy in setOf(AlarmMode.NONE,AlarmMode.VIBRATE,AlarmMode.GENTLE,AlarmMode.URGENT))
        val body=StrictProtocolJson.stringify(ProtocolJsonObject(linkedMapOf(
            "version" to ProtocolJsonString("1"),"request_id" to ProtocolJsonString(request.requestId),
            "fire_at" to ProtocolJsonString(Instant.ofEpochMilli(request.fireAtEpochMs).toString()),
            "display_timezone" to ProtocolJsonString(request.displayTimezone),"label" to ProtocolJsonString(request.label),
            "alert_policy" to ProtocolJsonString(request.policy.name.lowercase()),
            "entity_kind" to ProtocolJsonString(request.entityKind.name.lowercase()),
            "duration_minutes" to ProtocolJsonNumber(request.durationMinutes.toString()),
            "all_day" to ProtocolJsonBoolean(request.allDay),
            "notes" to (request.notes?.let(::ProtocolJsonString)?:ProtocolJsonNull),
            "note_title" to (request.noteTitle?.let(::ProtocolJsonString)?:ProtocolJsonNull),
            "notes_preview" to ProtocolJsonString(request.notesPreview),
            "location" to (request.location?.let(::ProtocolJsonString)?:ProtocolJsonNull)
            ,"priority_level" to ProtocolJsonNumber(com.openai.alarmcompanion.core.PriorityCompatibility.toWire(request.priorityLevel).toString())
        )))
        return parseRescheduleResponse(execute("POST","/v1/device/reminder",body))
    }

    override fun createReminderSeries(request:ReminderSeriesCreateRequest):SeriesMutationResult{
        require(request.policy in setOf(AlarmMode.NONE,AlarmMode.VIBRATE,AlarmMode.GENTLE,AlarmMode.URGENT))
        val recurrence=linkedMapOf<String,ProtocolJsonValue>("kind" to ProtocolJsonString(request.recurrenceKind))
        if(request.recurrenceKind in setOf("every_n_weeks","every_n_months"))recurrence["interval"]=ProtocolJsonNumber(request.interval.toString())
        if(request.weekdays.isNotEmpty())recurrence["weekdays"]=ProtocolJsonArray(request.weekdays.map{ProtocolJsonNumber(it.toString())})
        request.dayOfMonth?.let{recurrence["day_of_month"]=ProtocolJsonNumber(it.toString())};request.month?.let{recurrence["month"]=ProtocolJsonNumber(it.toString())}
        val spec=linkedMapOf<String,ProtocolJsonValue>(
            "label" to ProtocolJsonString(request.label),"mode" to ProtocolJsonString(if(request.policy==AlarmMode.VIBRATE)"vibrate" else if(request.policy==AlarmMode.NONE)"silent" else "loud"),
            "alert_policy" to ProtocolJsonString(request.policy.name.lowercase()),"time_local" to ProtocolJsonString(request.timeLocal),
            "timezone" to ProtocolJsonString(request.timezone),"start_date" to ProtocolJsonString(request.startDate),"recurrence" to ProtocolJsonObject(recurrence),
            "entity_kind" to ProtocolJsonString(request.entityKind.name.lowercase()),"duration_minutes" to ProtocolJsonNumber(request.durationMinutes.toString()),
            "all_day" to ProtocolJsonBoolean(request.allDay),"notes" to (request.notes?.let(::ProtocolJsonString)?:ProtocolJsonNull),
            "note_title" to (request.noteTitle?.let(::ProtocolJsonString)?:ProtocolJsonNull),"notes_preview" to ProtocolJsonString(request.notesPreview),
            "location" to (request.location?.let(::ProtocolJsonString)?:ProtocolJsonNull),
            "priority_level" to ProtocolJsonNumber(com.openai.alarmcompanion.core.PriorityCompatibility.toWire(request.priorityLevel).toString())
        );request.endDate?.let{spec["end_date"]=ProtocolJsonString(it)}
        val body=StrictProtocolJson.stringify(ProtocolJsonObject(linkedMapOf("version" to ProtocolJsonString("1"),"request_id" to ProtocolJsonString(request.requestId),"spec" to ProtocolJsonObject(spec))))
        val root=try{StrictProtocolJson.parse(execute("POST","/v1/device/reminder-series",body)) as? ProtocolJsonObject}catch(e:ProtocolJsonException){throw BridgeTransportException("malformed_response",e.message?:"Malformed series response",e)}?:throw BridgeTransportException("malformed_response","Series response must be an object")
        try{
            root.requireOnly(setOf("version","series_id","revision","duplicate","materialized","desired"));if(root.requireString("version")!="1")throw ProtocolJsonException("Unsupported protocol version")
            val desiredArray=root.requireArray("desired");if(desiredArray.values.size>1)throw ProtocolJsonException("Series creation returned too many occurrences")
            val desired=if(desiredArray.values.isEmpty())null else parseDesiredResponse(StrictProtocolJson.stringify(ProtocolJsonObject(linkedMapOf("version" to ProtocolJsonString("1"),"desired" to desiredArray)))).single()
            return SeriesMutationResult(root.requireString("series_id"),root.requireLong("revision"),root.requireBoolean("duplicate"),root.requireLong("materialized").toInt(),desired)
        }
        catch(e:ProtocolJsonException){throw BridgeTransportException("malformed_response",e.message?:"Malformed series response",e)}
    }

    private fun execute(method: String, pathAndQuery: String, body: String): String {
        val signed = signer.sign(method, pathAndQuery, body)
        val url = URI(baseUri.toString().trimEnd('/') + pathAndQuery).toURL()
        val connection = try {
            url.openConnection() as HttpURLConnection
        } catch (e: Exception) {
            throw BridgeTransportException("connection_open_failed", e.message ?: "Unable to open bridge connection", e)
        }
        try {
            connection.requestMethod = signed.method
            val desired = pathAndQuery.substringBefore('?') == "/v1/device/desired"
            if (desired && capacityObservation != null) {
                connection.setRequestProperty("X-Alarm-Capacity-Client","1")
                connection.setRequestProperty("X-Alarm-Capacity-Tiers","3")
            }
            connection.connectTimeout = connectTimeoutMs
            connection.readTimeout = readTimeoutMs
            connection.useCaches = false
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("Accept", "application/json")
            signed.headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
            if (body.isNotEmpty()) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                val bytes = body.toByteArray(StandardCharsets.UTF_8)
                connection.setFixedLengthStreamingMode(bytes.size)
                connection.outputStream.use { it.write(bytes) }
            }
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val responseBody = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() } ?: ""
            val capacity = connection.getHeaderField("X-Alarm-Capacity")
            if (capacity != null && ((desired && status == 200) || (status == 503 && capacity in setOf("blocked","blocked-known"))))
                runCatching { capacityObservation?.invoke(capacity) }
            if (status !in 200..299) {
                throw BridgeTransportException("http_$status", responseBody.take(1000).ifBlank { "Bridge returned HTTP $status" })
            }
            return responseBody
        } catch (e: BridgeTransportException) {
            throw e
        } catch (e: Exception) {
            throw BridgeTransportException("network_failure", e.message ?: "Bridge network request failed", e)
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        internal fun parseScheduledActions(raw: String): List<com.openai.alarmcompanion.core.DesiredScheduledAction> {
            val root = try { StrictProtocolJson.parse(raw) as? ProtocolJsonObject }
            catch (e: ProtocolJsonException) { throw BridgeTransportException("malformed_response", e.message ?: "Malformed scheduled actions", e) }
                ?: throw BridgeTransportException("malformed_response", "Scheduled action response must be an object")
            try {
                root.requireOnly(setOf("version", "duplicate", "scheduled_actions"))
                if (root.requireString("version") != "1") throw ProtocolJsonException("Unsupported protocol version")
                return root.requireArray("scheduled_actions").values.map { value ->
                    val item = value as? ProtocolJsonObject ?: throw ProtocolJsonException("Scheduled action must be an object")
                    item.requireOnly(setOf("action_id", "revision", "action_type", "execute_at", "expires_at", "cancelled"))
                    com.openai.alarmcompanion.core.DesiredScheduledAction(
                        item.requireString("action_id"), item.requireLong("revision"),
                        com.openai.alarmcompanion.core.ScheduledActionType.valueOf(item.requireString("action_type").uppercase()),
                        Instant.parse(item.requireString("execute_at")).toEpochMilli(),
                        Instant.parse(item.requireString("expires_at")).toEpochMilli(),
                        item.requireBoolean("cancelled")
                    )
                }
            } catch (e: Exception) {
                throw BridgeTransportException("malformed_response", e.message ?: "Malformed scheduled actions", e)
            }
        }

        internal fun validateScheduledActionReportResponse(raw: String, acknowledgementId: String) {
            val root = try { StrictProtocolJson.parse(raw) as? ProtocolJsonObject }
            catch (e: ProtocolJsonException) { throw BridgeTransportException("malformed_response", e.message ?: "Malformed scheduled action receipt", e) }
                ?: throw BridgeTransportException("malformed_response", "Scheduled action receipt must be an object")
            try {
                root.requireOnly(setOf("version", "acknowledgement_id", "duplicate", "accepted_as_latest"))
                if (root.requireString("version") != "1" || root.requireString("acknowledgement_id") != acknowledgementId) {
                    throw ProtocolJsonException("Scheduled action acknowledgement mismatch")
                }
                root.requireBoolean("duplicate")
                root.requireBoolean("accepted_as_latest")
            } catch (e: ProtocolJsonException) {
                throw BridgeTransportException("malformed_response", e.message ?: "Malformed scheduled action receipt", e)
            }
        }

        internal fun validateBaseUrl(raw: String): URI {
            val uri = try { URI(raw) } catch (e: Exception) {
                throw IllegalArgumentException("invalid bridge base URL", e)
            }
            require(uri.scheme.equals("https", ignoreCase = true)) { "bridge base URL must use HTTPS" }
            require(!uri.host.isNullOrBlank()) { "bridge base URL must include a host" }
            require(uri.userInfo == null && uri.query == null && uri.fragment == null) { "bridge base URL may not contain credentials/query/fragment" }
            require(uri.path.isNullOrEmpty() || uri.path == "/") { "bridge base URL may not contain a path" }
            return URI("https", null, uri.host, uri.port, null, null, null)
        }

        internal fun parseDesiredResponse(raw: String): List<DesiredAlarmSnapshot> {
            val root = try { StrictProtocolJson.parse(raw) as? ProtocolJsonObject }
            catch (e: ProtocolJsonException) { throw BridgeTransportException("malformed_response", e.message ?: "Malformed desired-state response", e) }
                ?: throw BridgeTransportException("malformed_response", "Desired-state response must be a JSON object")
            try {
                root.requireOnly(setOf("version", "desired"))
                if (root.requireString("version") != "1") throw ProtocolJsonException("Unsupported protocol version")
                return root.requireArray("desired").values.map { value ->
                    val obj = value as? ProtocolJsonObject ?: throw ProtocolJsonException("Desired entry must be an object")
                    obj.requireOnly(setOf(
                        "alarm_id", "revision", "fire_at", "fire_at_epoch_ms", "display_timezone", "label", "mode",
                        "alert_policy", "created_at", "updated_at", "canceled", "canceled_at", "metadata"
                    ))
                    val policy=(obj.fields["alert_policy"] as? ProtocolJsonString)?.value
                    val mode = try { when(policy){
                        "none"->AlarmMode.NONE;"vibrate"->AlarmMode.VIBRATE;"gentle"->AlarmMode.GENTLE;"urgent"->AlarmMode.URGENT;
                        "legacy_silent",null->AlarmMode.valueOf(obj.requireString("mode").uppercase());else->throw IllegalArgumentException()
                    } }
                    catch (_: IllegalArgumentException) { throw ProtocolJsonException("Unknown alarm mode") }
                    val metadataObj = obj.requireObject("metadata")
                    val metadata = metadataObj.fields.mapValues { (_, v) ->
                        (v as? ProtocolJsonString)?.value ?: throw ProtocolJsonException("Metadata values must be strings")
                    }
                    val fireAtText = obj.requireString("fire_at")
                    val fireAtEpochMs = obj.requireLong("fire_at_epoch_ms")
                    val parsedFireAt = try {
                        OneTimeAlarmTime.parseRfc3339Instant(fireAtText)
                    } catch (e: AlarmTimeException) {
                        throw ProtocolJsonException("Invalid fire_at timestamp: ${e.code}")
                    }
                    if (parsedFireAt != fireAtEpochMs) {
                        throw ProtocolJsonException("fire_at and fire_at_epoch_ms identify different instants")
                    }
                    val displayTimezone = obj.requireString("display_timezone")
                    try {
                        OneTimeAlarmTime.requireDisplayTimezone(displayTimezone)
                    } catch (e: AlarmTimeException) {
                        throw ProtocolJsonException("Invalid display_timezone: ${e.code}")
                    }
                    DesiredAlarmSnapshot(
                        alarmId = obj.requireString("alarm_id"),
                        revision = obj.requireLong("revision"),
                        fireAtEpochMs = fireAtEpochMs,
                        displayTimezone = displayTimezone,
                        label = obj.requireString("label"),
                        mode = mode,
                        canceled = obj.requireBoolean("canceled"),
                        metadata = metadata
                    )
                }
            } catch (e: ProtocolJsonException) {
                throw BridgeTransportException("malformed_response", e.message ?: "Malformed desired-state response", e)
            }
        }

        internal fun parseRescheduleResponse(raw: String): DesiredAlarmSnapshot {
            val root = try { StrictProtocolJson.parse(raw) as? ProtocolJsonObject }
            catch (e: ProtocolJsonException) { throw BridgeTransportException("malformed_response", e.message ?: "Malformed reschedule response", e) }
                ?: throw BridgeTransportException("malformed_response", "Reschedule response must be an object")
            try {
                root.requireOnly(setOf("version", "duplicate", "desired"))
                if (root.requireString("version") != "1") throw ProtocolJsonException("Unsupported protocol version")
                root.requireBoolean("duplicate")
                val desired = root.requireArray("desired")
                if (desired.values.size != 1) throw ProtocolJsonException("Reschedule must return one canonical alarm")
                return parseDesiredResponse(StrictProtocolJson.stringify(ProtocolJsonObject(linkedMapOf(
                    "version" to ProtocolJsonString("1"), "desired" to desired
                )))).single()
            } catch (e: ProtocolJsonException) {
                throw BridgeTransportException("malformed_response", e.message ?: "Malformed reschedule response", e)
            }
        }

        internal fun encodeReport(report: DeviceReportEnvelope): String = StrictProtocolJson.stringify(
            ProtocolJsonObject(linkedMapOf(
                "version" to ProtocolJsonString("1"),
                "acknowledgement_id" to ProtocolJsonString(report.acknowledgementId),
                "alarm_id" to ProtocolJsonString(report.alarmId),
                "revision" to ProtocolJsonNumber(report.revision.toString()),
                "state" to ProtocolJsonString(report.state.name.lowercase()),
                "observed_at" to ProtocolJsonString(Instant.ofEpochMilli(report.observedAtEpochMs).toString()),
                "error_code" to (report.errorCode?.let(::ProtocolJsonString) ?: ProtocolJsonNull),
                "error_detail" to (report.errorDetail?.let(::ProtocolJsonString) ?: ProtocolJsonNull)
            ).apply {
                if (report.state == DeviceReportState.SNOOZED) {
                    require(report.snoozedUntilEpochMs != null && report.snoozeCount != null && report.snoozeCount in 1..1000)
                    put("snoozed_until", ProtocolJsonString(Instant.ofEpochMilli(report.snoozedUntilEpochMs).toString()))
                    put("snooze_count", ProtocolJsonNumber(report.snoozeCount.toString()))
                } else if (report.state == DeviceReportState.DISMISSED && report.snoozeCount != null) {
                    require(report.snoozeCount in 0..1000)
                    put("snooze_count", ProtocolJsonNumber(report.snoozeCount.toString()))
                }
            })
        )

        internal fun encodeHealth(report: DeviceHealthEnvelope): String = StrictProtocolJson.stringify(
            ProtocolJsonObject(linkedMapOf(
                "version" to ProtocolJsonString("1"),
                "health_report_id" to ProtocolJsonString(report.healthReportId),
                "observed_at" to ProtocolJsonString(Instant.ofEpochMilli(report.observedAtEpochMs).toString()),
                "exact_alarm_capable" to ProtocolJsonBoolean(report.exactAlarmCapable),
                "notifications_enabled" to ProtocolJsonBoolean(report.notificationsEnabled),
                "full_screen_intent_allowed" to ProtocolJsonBoolean(report.fullScreenIntentAllowed),
                "ignoring_battery_optimizations" to ProtocolJsonBoolean(report.ignoringBatteryOptimizations),
                "power_save_mode" to ProtocolJsonBoolean(report.powerSaveMode),
                "device_idle_mode" to ProtocolJsonBoolean(report.deviceIdleMode),
                "battery_percent" to (report.batteryPercent?.let { ProtocolJsonNumber(it.toString()) } ?: ProtocolJsonNull),
                "charging" to (report.charging?.let(::ProtocolJsonBoolean) ?: ProtocolJsonNull),
                "bridge_configured" to ProtocolJsonBoolean(report.bridgeConfigured),
                "push_token_present" to ProtocolJsonBoolean(report.pushTokenPresent),
                "push_token_registration_pending" to ProtocolJsonBoolean(report.pushTokenRegistrationPending),
                "pending_report_count" to ProtocolJsonNumber(report.pendingReportCount.toString()),
                "permanent_report_failure_count" to ProtocolJsonNumber(report.permanentReportFailureCount.toString()),
                "oldest_pending_report_at" to (report.oldestPendingReportAtEpochMs?.let { ProtocolJsonString(Instant.ofEpochMilli(it).toString()) } ?: ProtocolJsonNull),
                "schedule_context_last_latency_ms" to (report.scheduleContextLastLatencyMs?.let { ProtocolJsonNumber(it.toString()) } ?: ProtocolJsonNull),
                "schedule_context_failure_count" to ProtocolJsonNumber(report.scheduleContextFailureCount.toString()),
                "schedule_context_last_success_at" to (report.scheduleContextLastSuccessAtEpochMs?.let { ProtocolJsonString(Instant.ofEpochMilli(it).toString()) } ?: ProtocolJsonNull),
                "app_version_name" to (report.appVersionName?.let(::ProtocolJsonString) ?: ProtocolJsonNull),
                "app_version_code" to (report.appVersionCode?.let { ProtocolJsonNumber(it.toString()) } ?: ProtocolJsonNull),
                "app_source_commit" to (report.appSourceCommit?.let(::ProtocolJsonString) ?: ProtocolJsonNull),
                "context_output_enabled" to (report.contextOutputEnabled?.let(::ProtocolJsonBoolean) ?: ProtocolJsonNull),
                "context_walking_output_enabled" to (report.contextWalkingOutputEnabled?.let(::ProtocolJsonBoolean) ?: ProtocolJsonNull),
                "context_first_walking_supported" to (report.contextFirstWalkingSupported?.let(::ProtocolJsonBoolean) ?: ProtocolJsonNull),
                "context_place_crossing_supported" to (report.contextPlaceCrossingSupported?.let(::ProtocolJsonBoolean) ?: ProtocolJsonNull),
                "context_place_windows_supported" to (report.contextPlaceWindowsSupported?.let(::ProtocolJsonBoolean) ?: ProtocolJsonNull),
                "context_daily_arrival_fallback_v1" to (report.contextDailyArrivalFallbackSupported?.let(::ProtocolJsonBoolean) ?: ProtocolJsonNull),
                "context_place_output_enabled" to (report.contextPlaceOutputEnabled?.let(::ProtocolJsonBoolean) ?: ProtocolJsonNull),
                "context_step_sensing" to (report.contextStepSensing?.let{raw->
                    val value=StrictProtocolJson.parse(raw) as? ProtocolJsonObject ?: throw ProtocolJsonException("Invalid step sensing")
                    value.requireOnly(setOf("available","wake_up","registration","service","events_received","rejected_events","last_observed_at","last_rejection"));value
                }?:ProtocolJsonNull),
                "context_diagnostics" to ProtocolJsonArray(report.contextDiagnostics.take(20).map { raw ->
                    val value=StrictProtocolJson.parse(raw) as? ProtocolJsonObject ?: throw ProtocolJsonException("Invalid context diagnostics")
                    value.requireOnly(setOf("plan_id","state","sensing_enabled","activity_permission","location_permission","registration_generation","transition_registration","raw_registration","raw_interval_ms","last_activity","confidence","last_observed_at","last_transition","transitions_received","raw_received","evidence_admitted","evidence_rejected","last_rejection","progress_seconds","decision","verification_until","retry_at","condition_test","watchdog_restarts","next_sensing_check_at","recent_motion","walking_detection","progress_steps","geofence_registration"))
                    if(value.fields.containsKey("recent_motion")){
                        val observations=value.fields["recent_motion"] as? ProtocolJsonArray ?: throw ProtocolJsonException("Invalid motion observations")
                        if(observations.values.size>8)throw ProtocolJsonException("Too many motion observations")
                        observations.values.forEach{sample->
                            (sample as? ProtocolJsonObject ?: throw ProtocolJsonException("Invalid motion observation")).requireOnly(setOf("activity","confidence","observed_at","delay_ms","transition","walking","on_foot","still"))
                        }
                    }
                    if(value.fields.containsKey("condition_test")){
                        val test=value.requireObject("condition_test")
                        test.requireOnly(setOf("state","started_at","ended_at","raw_received","transitions_received","evidence_admitted","evidence_rejected","last_rejection","progress_seconds","decision","raw_registration","transition_registration","registration_generation","verification_until","service","activity_permission","observations","walking_detection","progress_steps","geofence_registration"))
                        val observations=test.fields["observations"] as? ProtocolJsonArray ?: throw ProtocolJsonException("Invalid test observations")
                        if(observations.values.size>8)throw ProtocolJsonException("Too many test observations")
                        observations.values.forEach{sample->
                            (sample as? ProtocolJsonObject ?: throw ProtocolJsonException("Invalid test observation")).requireOnly(setOf("activity","confidence","observed_at","delay_ms","transition","walking","on_foot","still"))
                        }
                    }
                    value
                }),
                "context_diagnostics_total" to ProtocolJsonNumber(maxOf(report.contextDiagnosticsTotal?:0,report.contextDiagnostics.size).toString()),
                "context_diagnostics_truncated" to ProtocolJsonBoolean(maxOf(report.contextDiagnosticsTotal?:0,report.contextDiagnostics.size)>minOf(20,report.contextDiagnostics.size)),
                "calendar_diagnostics" to ProtocolJsonArray(report.calendarDiagnostics.take(50).map { sample ->
                    ProtocolJsonObject(linkedMapOf(
                        "event" to ProtocolJsonString(sample.event.take(64)),
                        "result" to ProtocolJsonString(sample.result.take(64)),
                        "count" to ProtocolJsonNumber(sample.count.coerceIn(0, 10_000).toString()),
                        "elapsed_ms" to ProtocolJsonNumber(sample.elapsedMs.coerceIn(0, 600_000).toString()),
                        "observed_at" to ProtocolJsonString(Instant.ofEpochMilli(sample.observedAtEpochMs.coerceAtLeast(0)).toString())
                    ))
                })
            ).apply {
                if(report.contextDiagnosticsTotal==null)listOf("context_diagnostics","context_diagnostics_total","context_diagnostics_truncated").forEach{remove(it)}
                if(report.contextOutputEnabled==null)remove("context_output_enabled")
                if(report.contextWalkingOutputEnabled==null)remove("context_walking_output_enabled")
                if(report.contextFirstWalkingSupported==null)remove("context_first_walking_supported")
                if(report.contextPlaceCrossingSupported==null)remove("context_place_crossing_supported")
                if(report.contextPlaceWindowsSupported==null)remove("context_place_windows_supported")
                if(report.contextDailyArrivalFallbackSupported==null)remove("context_daily_arrival_fallback_v1")
                if(report.contextPlaceOutputEnabled==null)remove("context_place_output_enabled")
                if(report.contextStepSensing==null)remove("context_step_sensing")
            })
        )

        internal fun validateHealthResponse(raw: String) {
            val root = try { StrictProtocolJson.parse(raw) as? ProtocolJsonObject }
            catch (e: ProtocolJsonException) { throw BridgeTransportException("malformed_response", e.message ?: "Malformed health response", e) }
                ?: throw BridgeTransportException("malformed_response", "Health response must be a JSON object")
            try {
                root.requireOnly(setOf("version", "accepted_as_latest", "duplicate", "error_code", "error_detail"))
                if (root.requireString("version") != "1") throw ProtocolJsonException("Unsupported protocol version")
                root.requireBoolean("accepted_as_latest")
                root.requireBoolean("duplicate")
            } catch (e: ProtocolJsonException) {
                throw BridgeTransportException("malformed_response", e.message ?: "Malformed health response", e)
            }
        }

        internal fun validateReportResponse(raw: String, report: DeviceReportEnvelope) {
            val root = try { StrictProtocolJson.parse(raw) as? ProtocolJsonObject }
            catch (e: ProtocolJsonException) { throw BridgeTransportException("malformed_response", e.message ?: "Malformed report response", e) }
                ?: throw BridgeTransportException("malformed_response", "Report response must be a JSON object")
            try {
                if (root.requireString("version") != "1") throw ProtocolJsonException("Unsupported protocol version")
                if ("acknowledgement_id" in root.fields) {
                    // The deployed Worker identifies accepted reports by their idempotency key.
                    root.requireOnly(setOf(
                        "version", "acknowledgement_id", "accepted_as_latest", "duplicate", "error_code", "error_detail"
                    ))
                    if (root.requireString("acknowledgement_id") != report.acknowledgementId) {
                        throw ProtocolJsonException("Report acknowledgement mismatch")
                    }
                    root.requireBoolean("accepted_as_latest")
                } else {
                    // Keep compatibility with the reference bridge response.
                    root.requireOnly(setOf(
                        "version", "accepted_for_current_state", "duplicate", "alarm_id", "revision",
                        "error_code", "error_detail", "alarm"
                    ))
                    if (root.requireString("alarm_id") != report.alarmId || root.requireLong("revision") != report.revision) {
                        throw ProtocolJsonException("Report response identity mismatch")
                    }
                    root.requireBoolean("accepted_for_current_state")
                }
                // Stale/superseded reports are still durably received by either bridge.
                root.requireBoolean("duplicate")
            } catch (e: ProtocolJsonException) {
                throw BridgeTransportException("malformed_response", e.message ?: "Malformed report response", e)
            }
        }

        fun decodeProvisionedSecret(base64: String): ByteArray = try {
            Base64.getDecoder().decode(base64)
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("device credential is not valid base64", e)
        }
    }
}

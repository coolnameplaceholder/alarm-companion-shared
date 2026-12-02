package com.openai.alarmcompanion.reconcile

import android.content.Context
import com.openai.alarmcompanion.ServiceLocator
import com.openai.alarmcompanion.core.context.ConditionalCoordinator
import com.openai.alarmcompanion.data.SqliteConditionalStore
import org.json.JSONObject

/** Causal journal goes first; a later desired revision never rewrites an older receipt. */
class ConditionalReconciler(
    private val transport: BridgeTransport,
    private val store: SqliteConditionalStore,
    private val coordinator: ConditionalCoordinator
) {
    fun reconcileOnce() {
        val reports=store.pendingReports()
        if(reports.isNotEmpty()) {
            val reply=JSONObject(transport.uploadConditionalReports(ConditionalProtocol.reportBody(reports)))
            require(reply.getString("version")=="1")
            val cursors=reply.getJSONObject("cursors")
            for(planId in cursors.keys())store.acknowledge(planId,cursors.getLong(planId))
        }
        var cursor=store.desiredCursor()
        repeat(10){
            val snapshot=ConditionalProtocol.desired(transport.fetchConditionalDesired(cursor))
            store.putPlaces(snapshot.places)
            for(desired in snapshot.plans)coordinator.apply(desired)
            store.setDesiredCursor(snapshot.nextCursor)
            cursor=snapshot.nextCursor
            if(cursor==null){coordinator.tick();return}
        }
        coordinator.tick()
    }
}

object ConditionalRuntime {
    @Volatile private var storeInstance:SqliteConditionalStore?=null
    @Volatile internal var alarmSinkFactory:((Context)->com.openai.alarmcompanion.core.context.ContextAlarmSink)?=null
    fun store(context:Context):SqliteConditionalStore=storeInstance?:synchronized(this){storeInstance?:SqliteConditionalStore(context.applicationContext).also{storeInstance=it}}
    fun coordinator(context:Context)=ConditionalCoordinator(context.applicationContext,store(context),
        alarmSink=alarmSinkFactory?.invoke(context.applicationContext)?:com.openai.alarmcompanion.core.context.AndroidContextAlarmSink(context.applicationContext))
    fun reconcile(context:Context){val transport=ServiceLocator.bridgeTransport(context)?:return;ConditionalReconciler(transport,store(context),coordinator(context)).reconcileOnce();com.openai.alarmcompanion.platform.context.ContextSensorRegistry.reconcile(context)}
    fun recover(context:Context){coordinator(context).recoverGeneration();com.openai.alarmcompanion.platform.context.ContextSensorRegistry.reconcile(context)}
    fun tick(context:Context){coordinator(context).tick();com.openai.alarmcompanion.platform.context.ContextSensorRegistry.reconcile(context)}
    fun evidence(context:Context,planId:String,evidence:com.openai.alarmcompanion.core.context.ContextEvidence){coordinator(context).accept(planId,evidence)}
}

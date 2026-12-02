package com.openai.alarmcompanion.reconcile

import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

class AlarmFirebaseMessagingService : FirebaseMessagingService() {
    private val hintHandler by lazy {
        WakeHintHandler(ReconcileRequestSink { trigger ->
            ReconcileWorkScheduler.enqueueImmediate(applicationContext, trigger)
        })
    }

    override fun onMessageReceived(message: RemoteMessage) {
        // The data map is intentionally never parsed as alarm state.
        hintHandler.onPush(message.data)
    }

    override fun onDeletedMessages() {
        // FCM explicitly says messages were dropped; fetch authoritative durable state.
        ReconcileWorkScheduler.enqueueImmediate(applicationContext, ReconcileTrigger.PUSH_HINT)
    }

    override fun onNewToken(token: String) {
        DeviceProtectedPushTokenStore(applicationContext).save(token)
        ReconcileWorkScheduler.enqueueImmediate(applicationContext, ReconcileTrigger.PUSH_HINT)
    }
}

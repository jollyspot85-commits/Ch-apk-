package com.chagro.hspabridge

import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.provider.Telephony

class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val isDeliver = action == Telephony.Sms.Intents.SMS_DELIVER_ACTION
        val isReceived = action == Telephony.Sms.Intents.SMS_RECEIVED_ACTION
        if (!isDeliver && !isReceived) return

        val isDefaultSmsApp = Telephony.Sms.getDefaultSmsPackage(context) == context.packageName
        // When set as the Default SMS App, Android delivers both SMS_DELIVER and SMS_RECEIVED.
        // Only process SMS_DELIVER when default, or SMS_RECEIVED when not default, to prevent duplicates.
        if (isReceived && isDefaultSmsApp) return

        val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent)
        if (messages.isNullOrEmpty()) return

        val grouped = linkedMapOf<String, StringBuilder>()
        var timestampMs = System.currentTimeMillis()
        for (part in messages) {
            val sender = part.displayOriginatingAddress ?: part.originatingAddress ?: "Unknown"
            val body = part.messageBody ?: ""
            timestampMs = part.timestampMillis
            grouped.getOrPut(sender) { StringBuilder() }.append(body)
        }

        for ((sender, fullBody) in grouped) {
            val text = fullBody.toString()

            // When we are the Default SMS App, other SMS apps get NO broadcast & post NO notification.
            // Store silently with read=1 & seen=1 so POS Inbox Sync can also read history quietly.
            if (isDeliver) {
                try {
                    val values = ContentValues().apply {
                        put(Telephony.Sms.ADDRESS, sender)
                        put(Telephony.Sms.BODY, text)
                        put(Telephony.Sms.DATE, timestampMs)
                        put(Telephony.Sms.READ, 1)
                        put(Telephony.Sms.SEEN, 1)
                    }
                    context.contentResolver.insert(Telephony.Sms.Inbox.CONTENT_URI, values)
                } catch (_: Exception) {
                }
            }

            HspaBridgeService.notifyIncomingSms(
                context = context.applicationContext,
                phone = sender,
                text = text,
                timestampMs = timestampMs
            )
        }
    }
}

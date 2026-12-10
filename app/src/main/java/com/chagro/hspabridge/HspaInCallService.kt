package com.chagro.hspabridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.telecom.Call
import android.telecom.InCallService
import android.telecom.VideoProfile
import androidx.core.app.NotificationCompat

/**
 * Headless Telecom InCallService (when AgroPOS Bridge is set as Default Phone App via ROLE_DIALER).
 * When POS-Only Silent Mode is active and POS is connected:
 * - Completely prevents Android's stock Phone UI / incoming call popup from appearing on screen
 * - Keeps the phone silent while letting POS answer, decline, hang up, and send DTMF tones directly!
 */
class HspaInCallService : InCallService() {

    companion object {
        @Volatile
        private var currentCall: Call? = null

        fun isBoundToCall(): Boolean = currentCall != null

        fun answerActiveRingingCall(): Boolean {
            val call = currentCall ?: return false
            return try {
                call.answer(VideoProfile.STATE_AUDIO_ONLY)
                true
            } catch (_: Exception) {
                false
            }
        }

        fun hangupActiveCall(): Boolean {
            val call = currentCall ?: return false
            return try {
                if (call.state == Call.STATE_RINGING) {
                    call.reject(false, null)
                } else {
                    call.disconnect()
                }
                true
            } catch (_: Exception) {
                false
            }
        }

        fun sendDtmf(digit: Char): Boolean {
            val call = currentCall ?: return false
            return try {
                call.playDtmfTone(digit)
                call.stopDtmfTone()
                true
            } catch (_: Exception) {
                false
            }
        }
    }

    private val callCallback = object : Call.Callback() {
        override fun onStateChanged(call: Call, state: Int) {
            val number = call.details?.handle?.schemeSpecificPart ?: ""
            when (state) {
                Call.STATE_ACTIVE -> {
                    dismissFallbackNotification()
                    HspaBridgeService.notifyInCallState(applicationContext, "active", number)
                }
                Call.STATE_DISCONNECTED -> {
                    dismissFallbackNotification()
                    if (currentCall == call) currentCall = null
                    HspaBridgeService.notifyInCallState(applicationContext, "ended", number)
                }
            }
        }
    }

    override fun onCallAdded(call: Call) {
        super.onCallAdded(call)
        currentCall = call
        call.registerCallback(callCallback)

        val number = call.details?.handle?.schemeSpecificPart ?: ""
        val isRinging = call.state == Call.STATE_RINGING

        if (isRinging) {
            HspaBridgeService.notifyInCallState(applicationContext, "ringing_incoming", number)
            // Only show a local Android notification if POS-Only Silent Mode is NOT suppressing phone UI
            if (!HspaBridgeService.shouldSuppressAndroidAlerts()) {
                showFallbackIncomingCallNotification(number)
            }
        }
    }

    override fun onCallRemoved(call: Call) {
        super.onCallRemoved(call)
        call.unregisterCallback(callCallback)
        if (currentCall == call) {
            currentCall = null
        }
        dismissFallbackNotification()
        val number = call.details?.handle?.schemeSpecificPart ?: ""
        HspaBridgeService.notifyInCallState(applicationContext, "ended", number)
    }

    private fun showFallbackIncomingCallNotification(number: String) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                "agro_fallback_call",
                "Normal Phone Calls (When POS Offline)",
                NotificationManager.IMPORTANCE_HIGH
            )
            nm.createNotificationChannel(ch)
        }
        val openIntent = PendingIntent.getActivity(
            this,
            12,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val n: Notification = NotificationCompat.Builder(this, "agro_fallback_call")
            .setContentTitle("Incoming Call")
            .setContentText(number.ifBlank { "Unknown Caller" })
            .setSmallIcon(android.R.drawable.sym_call_incoming)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(openIntent)
            .setAutoCancel(true)
            .build()
        nm.notify(2002, n)
    }

    private fun dismissFallbackNotification() {
        getSystemService(NotificationManager::class.java)?.cancel(2002)
    }
}

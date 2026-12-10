package com.chagro.hspabridge

import android.os.Build
import android.telecom.Call
import android.telecom.CallScreeningService
import androidx.annotation.RequiresApi

/**
 * Screens incoming calls on Android 10+ (API 29+).
 * When AgroPOS Bridge is actively connected to the POS and POS-Only Silent Mode is enabled:
 * - Forwards the incoming caller number immediately to POS
 * - Sets silenceCall=true and skipNotification=true so the Android phone does NOT ring, vibrate, or alert!
 */
@RequiresApi(Build.VERSION_CODES.Q)
class HspaCallScreeningService : CallScreeningService() {

    override fun onScreenCall(callDetails: Call.Details) {
        val phone = callDetails.handle?.schemeSpecificPart ?: ""
        val isIncoming = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            callDetails.callDirection == Call.Details.DIRECTION_INCOMING
        } else {
            true
        }

        if (!isIncoming) {
            respondToCall(callDetails, CallResponse.Builder().build())
            return
        }

        val silenceOnPhone = HspaBridgeService.shouldSuppressAndroidAlerts()

        if (silenceOnPhone) {
            HspaBridgeService.notifyIncomingCallFromScreening(
                context = applicationContext,
                incomingPhone = phone
            )

            val response = CallResponse.Builder()
                .setDisallowCall(false)
                .setRejectCall(false)
                .setSilenceCall(true)
                .setSkipNotification(true)
                .setSkipCallLog(false)
                .build()

            respondToCall(callDetails, response)
        } else {
            respondToCall(callDetails, CallResponse.Builder().build())
        }
    }
}

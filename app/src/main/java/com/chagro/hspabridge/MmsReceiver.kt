package com.chagro.hspabridge

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Required receiver for Android ROLE_SMS eligibility (handles WAP_PUSH_DELIVER when set as Default SMS App).
 */
class MmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        // Silently absorb MMS push alerts while acting as headless POS SMS modem.
    }
}

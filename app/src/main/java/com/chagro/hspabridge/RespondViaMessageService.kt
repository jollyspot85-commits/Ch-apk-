package com.chagro.hspabridge

import android.app.Service
import android.content.Intent
import android.os.IBinder

/**
 * Required service for Android ROLE_SMS eligibility (quick-response intent handler).
 */
class RespondViaMessageService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        stopSelf(startId)
        return START_NOT_STICKY
    }
}

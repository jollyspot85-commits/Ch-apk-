package com.chagro.hspabridge

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/**
 * Notification Shield Service (optional Notification Access permission).
 * When POS-Only Silent Mode is ON and the phone is actively connected to AgroPOS,
 * automatically dismisses any incoming SMS or Call notifications posted by stock/OEM
 * messaging or phone apps so notifications appear ONLY in the POS.
 */
class AgroNotificationBlockerService : NotificationListenerService() {

    companion object {
        @Volatile
        var isConnected = false
            private set

        private val MESSAGE_PACKAGES = setOf(
            "com.google.android.apps.messaging",
            "com.android.mms",
            "com.samsung.android.messaging",
            "com.miui.mms",
            "com.oneplus.mms",
            "com.oppo.mms",
            "com.coloros.mms",
            "com.vivo.message"
        )

        private val DIALER_PACKAGES = setOf(
            "com.google.android.dialer",
            "com.android.dialer",
            "com.samsung.android.dialer",
            "com.samsung.android.incallui",
            "com.android.incallui",
            "com.android.server.telecom",
            "com.miui.incallui",
            "com.oneplus.dialer",
            "com.coloros.incallui"
        )
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        isConnected = true
    }

    override fun onListenerDisconnected() {
        isConnected = false
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        if (sbn.packageName == packageName) return
        if (!HspaBridgeService.shouldSuppressAndroidAlerts()) return

        val category = sbn.notification?.category
        val pkg = sbn.packageName ?: ""
        val isSmsOrCall =
            category == Notification.CATEGORY_MESSAGE ||
            category == Notification.CATEGORY_CALL ||
            category == Notification.CATEGORY_MISSED_CALL ||
            MESSAGE_PACKAGES.contains(pkg) ||
            DIALER_PACKAGES.contains(pkg)

        if (isSmsOrCall) {
            try {
                cancelNotification(sbn.key)
            } catch (_: Exception) {
            }
        }
    }
}

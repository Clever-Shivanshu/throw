package com.throwapp.systemgesture

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class ThrowBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            // Reset persisted gesture mode safely on reboot or package upgrade
            GestureSharePrefs.setGestureModeEnabled(context, false)
            ThrowQuickTileService.requestTileSync(context)
        }
    }
}

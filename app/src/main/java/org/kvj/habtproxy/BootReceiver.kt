package org.kvj.habtproxy

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Restarts the proxy after a reboot or an app update, without opening the app. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        ProxyService.start(context)
    }
}

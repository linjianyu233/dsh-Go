package io.github.ccch1mneyyy.dsh_app.wake

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 语音唤醒 survives a restart when the person switched it on. Android 15
 * refuses a microphone foreground service from BOOT_COMPLETED for apps
 * targeting 35+; this app targets 28, and a ROM that still refuses simply
 * leaves the service for the next app launch.
 */
class WakeBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        if (!WakeWordState.enabled(context)) return
        runCatching { WakeWordService.start(context) }
    }
}

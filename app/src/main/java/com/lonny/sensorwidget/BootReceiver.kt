package com.lonny.sensorwidget

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper

/**
 * Starts long-running services after boot / update / unlock.
 *
 * ColorOS may delay [Intent.ACTION_BOOT_COMPLETED]; we also handle
 * [Intent.ACTION_USER_UNLOCKED] and retry once so [ChargeService] re-applies bypass.
 * Early sysfs writes before the app process starts are handled by [ChargeBootPersist]
 * (KernelSU / Magisk `service.d` script).
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent?) {
        val action = intent?.action ?: return
        when (action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_USER_UNLOCKED -> startAll(ctx, retry = action == Intent.ACTION_BOOT_COMPLETED)
        }
    }

    private fun startAll(ctx: Context, retry: Boolean) {
        val app = ctx.applicationContext
        MonitorService.start(app)
        if (ChargePrefs.enabled(app)) {
            ChargeService.send(app, ChargeService.ACTION_START)
        }
        if (GesturePrefs.load(app).enabled) {
            GestureTriggerService.start(app)
        }
        if (retry) {
            // ColorOS sometimes delivers BOOT_COMPLETED before app ops / su are ready.
            Handler(Looper.getMainLooper()).postDelayed({
                MonitorService.start(app)
                if (ChargePrefs.enabled(app)) ChargeService.send(app, ChargeService.ACTION_START)
                if (GesturePrefs.load(app).enabled) GestureTriggerService.start(app)
            }, 15_000L)
        }
    }
}

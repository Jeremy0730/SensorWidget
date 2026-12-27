package com.lonny.sensorwidget

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        MonitorService.start(ctx)
        if (GesturePrefs.load(ctx).enabled) GestureTriggerService.start(ctx)
    }
}

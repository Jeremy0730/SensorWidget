package com.lonny.sensorwidget

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.car.app.connection.CarConnection
import androidx.lifecycle.Observer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Tracks whether Android Auto is projecting, and auto-starts the speed monitor if enabled. */
object CarState {
    private val _connected = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = _connected
    private var observing = false

    fun observe(ctx: Context) {
        if (observing) return
        observing = true
        val app = ctx.applicationContext
        Handler(Looper.getMainLooper()).post {
            CarConnection(app).type.observeForever(Observer { type ->
                val now = type == CarConnection.CONNECTION_TYPE_PROJECTION || type == CarConnection.CONNECTION_TYPE_NATIVE
                val was = _connected.value
                _connected.value = now
                if (now && !was && DrivePrefs.autoStart(app)) DriveService.start(app)
                if (!now && was && DrivePrefs.autoStart(app) && DriveService.autoStarted) DriveService.stop(app)
            })
        }
    }
}

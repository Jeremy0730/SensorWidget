package com.lonny.sensorwidget

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import kotlin.math.PI
import kotlin.math.sin

/**
 * The speed alert as the driver hears it: spoken (via [Speaker]) when voice is allowed, otherwise beeps.
 * Beeps play on the navigation-guidance audio path like the spoken alerts (media volume), so silent mode and
 * Do Not Disturb don't mute them.
 */
object AlertSound {
    private val main = Handler(Looper.getMainLooper())
    private val attrs = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .build()

    fun voiceAllowed(ctx: Context) = when (DrivePrefs.voiceMode(ctx)) {
        0 -> true
        1 -> CarState.connected.value
        else -> false
    }

    /** [above]: over the limit ("slow down") vs. reached a negative-tolerance threshold ("approaching"). */
    fun play(ctx: Context, limit: Int, speed: Int, above: Boolean) {
        val app = ctx.applicationContext
        val beepCount = if (above) 3 else 2
        if (voiceAllowed(app)) {
            // No working speech engine: beep instead of staying silent.
            Speaker.speak(app, onFail = { beeps(app, beepCount) }) { c ->
                c.getString(if (above) R.string.voice_over else R.string.voice_near, limit, speed)
            }
        } else if (!beeps(app, beepCount)) {
            // Could not play beeps: say it instead, so an alert is never silent.
            Speaker.speak(app) { c -> c.getString(if (above) R.string.voice_over else R.string.voice_near, limit, speed) }
        }
        vibrate(app)
    }

    /**
     * Beeps synthesised as PCM and played with AudioTrack on the navigation-guidance usage (the same path as the
     * spoken alerts). ToneGenerator was not used: some ROMs (ColorOS) silently drop it. Returns false on failure.
     */
    private fun beeps(ctx: Context, count: Int): Boolean = runCatching {
        val rate = 44_100
        val pcm = beepPattern(rate, count)
        val track = AudioTrack.Builder()
            .setAudioAttributes(attrs)
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(pcm.size * 2)
            .build()
        if (track.write(pcm, 0, pcm.size) != pcm.size) { track.release(); return false }
        val am = ctx.getSystemService(AudioManager::class.java)
        val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK).setAudioAttributes(attrs).build()
        am.requestAudioFocus(focus)
        track.play()
        val ms = pcm.size * 1000L / rate
        main.postDelayed({ runCatching { track.stop() }; track.release(); am.abandonAudioFocusRequest(focus) }, ms + 300)
        true
    }.getOrDefault(false)

    /** [count] double-beeps (1 kHz, 140 ms each) with short fades so they don't click. */
    private fun beepPattern(rate: Int, count: Int): ShortArray {
        val beep = rate * 140 / 1000; val gap = rate * 80 / 1000; val pause = rate * 300 / 1000
        val out = ShortArray(count * (beep * 2 + gap + pause))
        var pos = 0
        fun tone(freq: Double) {
            val fade = rate * 8 / 1000
            for (i in 0 until beep) {
                val env = minOf(1.0, i / fade.toDouble(), (beep - i) / fade.toDouble())
                out[pos + i] = (sin(2 * PI * freq * i / rate) * env * 0.9 * Short.MAX_VALUE).toInt().toShort()
            }
            pos += beep
        }
        repeat(count) { tone(988.0); pos += gap; tone(1319.0); pos += pause }
        return out
    }

    private fun vibrate(ctx: Context) {
        val vib = if (Build.VERSION.SDK_INT >= 31) ctx.getSystemService(android.os.VibratorManager::class.java).defaultVibrator
        else @Suppress("DEPRECATION") ctx.getSystemService(Vibrator::class.java)
        vib?.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 200, 120, 200), -1))
    }

    /** Media volume at 0 means neither beeps nor voice can be heard. */
    fun mediaMuted(ctx: Context) = ctx.getSystemService(AudioManager::class.java).getStreamVolume(AudioManager.STREAM_MUSIC) == 0
}

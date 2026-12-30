package com.lonny.sensorwidget

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale

/**
 * Text-to-speech in the app's language, played as navigation guidance so that Android Auto routes it
 * to the car speakers and ducks music. Falls back to English if no Chinese voice is installed.
 *
 * If the system default engine can't start (e.g. the setting points to an engine that was removed), the
 * other installed engines are tried, Google TTS first. If none works, [speak]'s onFail runs instead, so the
 * caller can beep rather than stay silent.
 */
object Speaker {
    private const val GOOGLE = "com.google.android.tts"

    private var tts: TextToSpeech? = null
    private var ready = false
    /** No engine could be started; later calls fail immediately. */
    private var unavailable = false
    private val tried = mutableSetOf<String?>()
    private var pending: Triple<Context, (Context) -> String, (() -> Unit)?>? = null
    private var focus: AudioFocusRequest? = null
    private val main = Handler(Looper.getMainLooper())

    private val attrs = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    /** [text] is built from a context localized to the language actually used for speech. */
    fun speak(ctx: Context, onFail: (() -> Unit)? = null, text: (Context) -> String) {
        val app = ctx.applicationContext
        if (unavailable) { onFail?.invoke(); return }
        if (!ready) {
            pending = Triple(app, text, onFail)
            if (tts == null) start(app, null)
            return
        }

        val lctx = LocaleHelper.wrap(app)
        val wanted = lctx.resources.configuration.locales[0]
        val t = tts ?: return
        val useCtx = if (wanted.language == "zh" && t.isLanguageAvailable(Locale.SIMPLIFIED_CHINESE) >= TextToSpeech.LANG_AVAILABLE) {
            t.language = Locale.SIMPLIFIED_CHINESE; lctx
        } else {
            t.language = if (t.isLanguageAvailable(Locale.forLanguageTag("en-AU")) >= TextToSpeech.LANG_AVAILABLE) Locale.forLanguageTag("en-AU") else Locale.US
            if (wanted.language == "en") lctx else english(app)
        }
        val am = app.getSystemService(AudioManager::class.java)
        focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK).setAudioAttributes(attrs).build()
            .also { am.requestAudioFocus(it) }
        if (t.speak(text(useCtx), TextToSpeech.QUEUE_FLUSH, null, "u${System.nanoTime()}") != TextToSpeech.SUCCESS) {
            release(app); onFail?.invoke()
        }
    }

    /** Start [engine] (null = system default); on failure move on to the next installed engine. */
    private fun start(app: Context, engine: String?) {
        tried += engine
        var created: TextToSpeech? = null
        // The init callback can run inside the constructor (e.g. when the engine can't be bound), before `created`
        // is assigned, so handle it on the next main-loop turn.
        created = TextToSpeech(app, { st -> main.post { onInit(app, created, st) } }, engine)
        if (tts == null) tts = created
    }

    private fun onInit(app: Context, created: TextToSpeech?, st: Int) {
            if (st == TextToSpeech.SUCCESS) {
                tts = created; ready = true
                created?.setAudioAttributes(attrs)
                created?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String?) {}
                    override fun onDone(id: String?) = release(app)
                    @Deprecated("Deprecated in Java") override fun onError(id: String?) = release(app)
                })
                pending?.let { (c, t, f) -> pending = null; speak(c, f, t) }
            } else {
                val engines = installedEngines(app)
                runCatching { created?.shutdown() }
                tts = null
                val next = (listOf(GOOGLE) + engines).firstOrNull { it in engines && it !in tried }
                if (next != null) start(app, next)
                else { unavailable = true; pending?.let { (_, _, f) -> pending = null; f?.invoke() } }
            }
    }

    /** Needs the TTS_SERVICE <queries> entry in the manifest (package visibility, Android 11+). */
    private fun installedEngines(app: Context): List<String> = runCatching {
        app.packageManager.queryIntentServices(Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE), 0)
            .map { it.serviceInfo.packageName }.distinct()
    }.getOrDefault(emptyList())

    private fun release(ctx: Context) {
        focus?.let { ctx.getSystemService(AudioManager::class.java).abandonAudioFocusRequest(it) }
        focus = null
    }

    private fun english(ctx: Context): Context {
        val c = Configuration(ctx.resources.configuration); c.setLocale(Locale.ENGLISH)
        return ctx.createConfigurationContext(c)
    }
}

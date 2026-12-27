package com.lonny.sensorwidget

import android.content.Context

enum class GestureType(val key: String) {
    CHOP_CHOP("chop_chop"),
    BACK_DOUBLE_TAP("back_double_tap"),
    BACK_TRIPLE_TAP("back_triple_tap"),
    ;

    companion object {
        fun fromKey(key: String?): GestureType? = entries.firstOrNull { it.key == key }
    }
}

enum class GestureActionType(val key: String) {
    NONE("none"),
    TOGGLE_TORCH("toggle_torch"),
    TOGGLE_RECORDING("toggle_recording"),
    HTTP_WEBHOOK("http_webhook"),
    ;

    companion object {
        fun fromKey(key: String?): GestureActionType = entries.firstOrNull { it.key == key } ?: NONE
    }
}

data class WebhookConfig(
    val url: String = "",
    val method: String = "POST",
    val headers: String = "",
    val body: String = "",
)

data class GestureSettings(
    val enabled: Boolean = false,
    val pocketGuard: Boolean = true,
    val screenOffOnly: Boolean = true,
    val cooldownMs: Long = 1800L,
    val chopSensitivity: Float = 0.60f,
    val tapSensitivity: Float = 0.60f,
    val bindings: Map<GestureType, GestureActionType> = mapOf(
        GestureType.CHOP_CHOP to GestureActionType.TOGGLE_TORCH,
        GestureType.BACK_DOUBLE_TAP to GestureActionType.TOGGLE_RECORDING,
        GestureType.BACK_TRIPLE_TAP to GestureActionType.NONE,
    ),
    val webhook: WebhookConfig = WebhookConfig(),
) {
    fun actionFor(gesture: GestureType): GestureActionType = bindings[gesture] ?: GestureActionType.NONE

    fun hasAnyBinding(): Boolean = bindings.values.any { it != GestureActionType.NONE }

    fun needsTripleTapDisambiguation(): Boolean = actionFor(GestureType.BACK_TRIPLE_TAP) != GestureActionType.NONE
}

object GesturePrefs {
    private const val NAME = "gesture_trigger_prefs"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_POCKET_GUARD = "pocket_guard"
    private const val KEY_SCREEN_OFF_ONLY = "screen_off_only"
    private const val KEY_COOLDOWN_MS = "cooldown_ms"
    private const val KEY_CHOP_SENS = "chop_sens"
    private const val KEY_TAP_SENS = "tap_sens"
    private const val KEY_BIND_PREFIX = "bind_"
    private const val KEY_WEBHOOK_URL = "webhook_url"
    private const val KEY_WEBHOOK_METHOD = "webhook_method"
    private const val KEY_WEBHOOK_HEADERS = "webhook_headers"
    private const val KEY_WEBHOOK_BODY = "webhook_body"

    private fun sp(ctx: Context) = ctx.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    fun load(ctx: Context): GestureSettings {
        val p = sp(ctx)
        val defaults = GestureSettings()
        val bindings = GestureType.entries.associateWith { g ->
            val saved = p.getString(KEY_BIND_PREFIX + g.key, null)
            if (saved != null) GestureActionType.fromKey(saved) else defaults.actionFor(g)
        }
        return GestureSettings(
            enabled = p.getBoolean(KEY_ENABLED, defaults.enabled),
            pocketGuard = p.getBoolean(KEY_POCKET_GUARD, defaults.pocketGuard),
            screenOffOnly = p.getBoolean(KEY_SCREEN_OFF_ONLY, defaults.screenOffOnly),
            cooldownMs = p.getLong(KEY_COOLDOWN_MS, defaults.cooldownMs).coerceIn(800L, 5000L),
            chopSensitivity = p.getFloat(KEY_CHOP_SENS, defaults.chopSensitivity).coerceIn(0.1f, 1.0f),
            tapSensitivity = p.getFloat(KEY_TAP_SENS, defaults.tapSensitivity).coerceIn(0.1f, 1.0f),
            bindings = bindings,
            webhook = WebhookConfig(
                url = p.getString(KEY_WEBHOOK_URL, "") ?: "",
                method = p.getString(KEY_WEBHOOK_METHOD, "POST") ?: "POST",
                headers = p.getString(KEY_WEBHOOK_HEADERS, "") ?: "",
                body = p.getString(KEY_WEBHOOK_BODY, "") ?: "",
            ),
        )
    }

    fun save(ctx: Context, s: GestureSettings) {
        val ed = sp(ctx).edit()
            .putBoolean(KEY_ENABLED, s.enabled)
            .putBoolean(KEY_POCKET_GUARD, s.pocketGuard)
            .putBoolean(KEY_SCREEN_OFF_ONLY, s.screenOffOnly)
            .putLong(KEY_COOLDOWN_MS, s.cooldownMs.coerceIn(800L, 5000L))
            .putFloat(KEY_CHOP_SENS, s.chopSensitivity.coerceIn(0.1f, 1.0f))
            .putFloat(KEY_TAP_SENS, s.tapSensitivity.coerceIn(0.1f, 1.0f))
            .putString(KEY_WEBHOOK_URL, s.webhook.url.trim())
            .putString(KEY_WEBHOOK_METHOD, if (s.webhook.method.equals("GET", ignoreCase = true)) "GET" else "POST")
            .putString(KEY_WEBHOOK_HEADERS, s.webhook.headers)
            .putString(KEY_WEBHOOK_BODY, s.webhook.body)
        for (g in GestureType.entries) {
            ed.putString(KEY_BIND_PREFIX + g.key, s.actionFor(g).key)
        }
        ed.apply()
    }
}

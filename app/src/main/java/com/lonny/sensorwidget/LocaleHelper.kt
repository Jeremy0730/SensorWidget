package com.lonny.sensorwidget

import android.app.LocaleManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import java.util.Locale

/**
 * In-app language switching. Android 13+ uses the system per-app language (also visible in
 * system settings); older versions wrap the context with an overridden configuration.
 */
object LocaleHelper {
    fun set(ctx: Context, tag: String) {
        Prefs.setLanguage(ctx, tag)
        if (Build.VERSION.SDK_INT >= 33) {
            ctx.getSystemService(LocaleManager::class.java).applicationLocales =
                if (tag == "system") LocaleList.getEmptyLocaleList() else LocaleList.forLanguageTags(tag)
        }
    }

    fun current(ctx: Context): String {
        if (Build.VERSION.SDK_INT >= 33) {
            val l = ctx.getSystemService(LocaleManager::class.java).applicationLocales
            if (l.isEmpty) return "system"
            return if (l[0].language == "zh") "zh-CN" else "en"
        }
        return Prefs.language(ctx)
    }

    fun wrap(ctx: Context): Context {
        if (Build.VERSION.SDK_INT >= 33) return ctx
        val tag = Prefs.language(ctx)
        if (tag == "system") return ctx
        val conf = Configuration(ctx.resources.configuration)
        conf.setLocale(Locale.forLanguageTag(tag))
        return ctx.createConfigurationContext(conf)
    }
}

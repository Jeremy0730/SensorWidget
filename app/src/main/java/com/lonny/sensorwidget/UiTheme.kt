package com.lonny.sensorwidget

import android.content.Context
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

/** Applies the in-app language on Android < 13 (13+ uses the system per-app language). */
open class LocalizedActivity : ComponentActivity() {
    override fun attachBaseContext(base: Context) = super.attachBaseContext(LocaleHelper.wrap(base))
}

@Composable
fun AppTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val ctx = LocalContext.current
    val scheme = when {
        Build.VERSION.SDK_INT >= 31 -> if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
        dark -> darkColorScheme(primary = Color(0xFF8AB4F8), secondary = Color(0xFF81C995), tertiary = Color(0xFFFDD663))
        else -> lightColorScheme(primary = Color(0xFF1A73E8), secondary = Color(0xFF188038), tertiary = Color(0xFFE37400))
    }
    MaterialTheme(colorScheme = scheme, content = content)
}

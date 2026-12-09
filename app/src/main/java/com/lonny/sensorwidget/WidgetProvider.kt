package com.lonny.sensorwidget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.RemoteViews

class WidgetProvider : AppWidgetProvider() {
    override fun onUpdate(ctx: Context, mgr: AppWidgetManager, ids: IntArray) {
        MonitorService.start(ctx, reload = true)
        ids.forEach { update(ctx, mgr, it) }
    }

    override fun onAppWidgetOptionsChanged(ctx: Context, mgr: AppWidgetManager, id: Int, options: Bundle) {
        update(ctx, mgr, id) // resized: re-lay out the grid
    }

    override fun onDeleted(ctx: Context, ids: IntArray) {
        ids.forEach { Prefs.removeWidget(ctx, it) }
    }

    companion object {
        private val flip = HashMap<Int, Boolean>()

        /**
         * RemoteViews.removeAllViews needs API 31. On older versions the launcher re-applies a same-layout update
         * onto the existing views, so addView would pile up rows; alternating two identical layouts forces a fresh inflate.
         */
        private fun rootLayout(id: Int): Int {
            if (Build.VERSION.SDK_INT >= 31) return R.layout.widget_root
            val alt = !(flip[id] ?: false); flip[id] = alt
            return if (alt) R.layout.widget_root_alt else R.layout.widget_root
        }

        fun ids(ctx: Context): IntArray =
            AppWidgetManager.getInstance(ctx).getAppWidgetIds(ComponentName(ctx, WidgetProvider::class.java))

        fun updateAll(ctx: Context) {
            val mgr = AppWidgetManager.getInstance(ctx)
            ids(ctx).forEach { update(ctx, mgr, it) }
        }

        fun update(ctx: Context, mgr: AppWidgetManager, id: Int) {
            mgr.updateAppWidget(id, build(ctx, mgr, id))
        }

        private fun build(ctx: Context, mgr: AppWidgetManager, id: Int): RemoteViews {
            val l = LocaleHelper.wrap(ctx)
            val f = Fmt(l)
            val cfg = Prefs.widget(ctx, id)
            val live = Store.live(ctx)
            val pkg = ctx.packageName

            val dark = when (cfg.theme) {
                1 -> true
                2 -> false
                else -> (ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
            }
            val fg = if (dark) 0xFFFFFFFF.toInt() else 0xFF1B1B1F.toInt()
            val sub = if (dark) 0x99FFFFFF.toInt() else 0x99000000.toInt()

            // Size in dp. In portrait the launcher reports min width × max height.
            val o = mgr.getAppWidgetOptions(id)
            val w = o.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 250).takeIf { it > 0 } ?: 250
            val h = o.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 110).takeIf { it > 0 } ?: 110

            val rv = RemoteViews(pkg, rootLayout(id))
            rv.setImageViewResource(R.id.bg, if (dark) R.drawable.widget_bg_dark else R.drawable.widget_bg_light)
            rv.setInt(R.id.bg, "setImageAlpha", cfg.opacity * 255 / 100)

            val hero = cfg.hero.render(l, f, live)
            rv.setTextViewText(R.id.hero_value, hero.value)
            rv.setTextColor(R.id.hero_value, hero.color ?: fg)
            rv.setTextViewText(R.id.hero_label, hero.label)
            rv.setTextColor(R.id.hero_label, sub)

            val showHeader = cfg.showHeader && w >= 160
            rv.setViewVisibility(R.id.header, if (showHeader) View.VISIBLE else View.GONE)
            if (showHeader) {
                val b = live.battery
                rv.setTextViewText(R.id.header_level, "${b.level}%")
                rv.setTextColor(R.id.header_level, fg)
                rv.setTextViewText(R.id.header_state, f.state(b))
                rv.setTextColor(R.id.header_state, if (b.charging) Fmt.CHARGE_BLUE else sub)
            }

            if (Build.VERSION.SDK_INT >= 31) rv.removeAllViews(R.id.grid)
            val cols = (w / 70).coerceIn(2, 6)
            val rows = ((h - 72) / 40).coerceAtLeast(0)
            val items = cfg.metrics.take(cols * rows)
            rv.setViewVisibility(R.id.grid, if (items.isEmpty()) View.GONE else View.VISIBLE)
            for (chunk in items.chunked(cols)) {
                val row = RemoteViews(pkg, R.layout.widget_row)
                for (m in chunk) {
                    val shown = m.render(l, f, live)
                    val cell = RemoteViews(pkg, R.layout.widget_cell)
                    cell.setTextViewText(R.id.cell_label, shown.label)
                    cell.setTextColor(R.id.cell_label, sub)
                    cell.setTextViewText(R.id.cell_value, shown.value)
                    cell.setTextColor(R.id.cell_value, shown.color ?: fg)
                    row.addView(R.id.row, cell)
                }
                repeat(cols - chunk.size) { row.addView(R.id.row, RemoteViews(pkg, R.layout.widget_cell_empty)) }
                rv.addView(R.id.grid, row)
            }

            val pi = PendingIntent.getActivity(ctx, 0, Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
            rv.setOnClickPendingIntent(R.id.root, pi)
            return rv
        }
    }
}

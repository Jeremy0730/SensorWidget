package com.lonny.sensorwidget

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Generic area chart over an x-axis of [xs] (e.g. time or distance). */
@Composable
fun SeriesChart(xs: List<Double>, ys: List<Double>, color: Color, yLabel: (Double) -> String, modifier: Modifier = Modifier) {
    val measurer = rememberTextMeasurer()
    val style = TextStyle(fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    val grid = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
    Canvas(modifier.fillMaxWidth().height(140.dp)) {
        if (xs.size < 2) return@Canvas
        val left = 44.dp.toPx(); val top = 6.dp.toPx(); val bottom = size.height - 4.dp.toPx(); val right = size.width
        var lo = ys.min(); var hi = ys.max()
        if (hi - lo < 1e-6) { lo -= 1; hi += 1 }
        val x0 = xs.first(); val x1 = xs.last().coerceAtLeast(x0 + 1e-9)
        fun x(v: Double) = (left + (right - left) * (v - x0) / (x1 - x0)).toFloat()
        fun y(v: Double) = (bottom - (bottom - top) * (v - lo) / (hi - lo)).toFloat()
        for (k in 0..2) {
            val v = lo + (hi - lo) * k / 2
            drawLine(grid, Offset(left, y(v)), Offset(right, y(v)), 1.dp.toPx())
            drawText(measurer, yLabel(v), Offset(0f, y(v) - 7.dp.toPx()), style)
        }
        val path = Path()
        xs.indices.forEach { i -> if (i == 0) path.moveTo(x(xs[i]), y(ys[i])) else path.lineTo(x(xs[i]), y(ys[i])) }
        val area = Path().apply { addPath(path); lineTo(x(xs.last()), bottom); lineTo(x(xs.first()), bottom); close() }
        drawPath(area, Brush.verticalGradient(listOf(color.copy(alpha = 0.3f), color.copy(alpha = 0f)), top, bottom))
        drawPath(path, color, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round))
    }
}

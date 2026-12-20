package com.zaafir.rfradar

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Military-style radar scope. Each dot is one radio source (link).
 * Distance from the centre = signal strength (strong = close). Bearing is symbolic:
 * RSSI cannot tell where a source is, so each source keeps a fixed bearing from its id.
 */
class RadarView(context: Context) : View(context) {

    private var snap: SensorEngine.Snapshot? = null
    private val startedAt = System.currentTimeMillis()

    private val green = Color.rgb(0, 230, 90)
    private val dimGreen = Color.argb(110, 0, 200, 80)
    private val red = Color.rgb(255, 60, 60)
    private val yellow = Color.rgb(255, 200, 40)
    private val grey = Color.argb(120, 150, 150, 150)

    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2f; color = dimGreen }
    private val sweep = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = dimGreen; textSize = 26f }

    /** Show each source's name next to its dot. */
    var showNames = false

    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 24f }

    fun update(s: SensorEngine.Snapshot) { snap = s }

    override fun onDraw(c: Canvas) {
        c.drawColor(Color.BLACK)
        val cx = width / 2f
        val cy = height / 2f
        val r = min(width, height) / 2f * 0.9f
        val t = (System.currentTimeMillis() - startedAt) / 1000.0
        val s = snap
        val motion = s?.state == SensorEngine.State.MOTION

        // rings + crosshair
        ring.color = if (motion && (t * 4).toInt() % 2 == 0) red else dimGreen
        for (f in listOf(1f, 0.66f, 0.33f)) c.drawCircle(cx, cy, r * f, ring)
        ring.color = dimGreen
        c.drawLine(cx - r, cy, cx + r, cy, ring)
        c.drawLine(cx, cy - r, cx, cy + r, ring)
        c.drawText("000", cx - 22f, cy - r - 8f, text)
        c.drawText("180", cx - 22f, cy + r + 30f, text)

        // sweep beam with a fading tail
        val sweepDeg = ((t * 90.0) % 360.0).toFloat()
        val oval = RectF(cx - r, cy - r, cx + r, cy + r)
        for (i in 0 until 12) {
            sweep.color = Color.argb(70 - i * 5, 0, 255, 100)
            c.drawArc(oval, sweepDeg - 90f - i * 3f, 3f, true, sweep)
        }

        // sources
        s?.links?.forEach { l ->
            val bearing = Math.toRadians((abs(l.key.hashCode()) % 360).toDouble() - 90.0)
            val strength = ((l.rssi + 100).coerceIn(0, 70)) / 70.0          // 0 weak .. 1 strong
            val dist = if (l.kind == SensorEngine.Kind.CONNECTED) 0.25 else 0.95 - 0.75 * strength
            val x = cx + (cos(bearing) * dist * r).toFloat()
            val y = cy + (sin(bearing) * dist * r).toFloat()
            dot.color = when {
                l.motion -> red
                l.active && l.drop > SensorEngine.PRESENCE_DROP_DB -> yellow
                l.active -> green
                else -> grey
            }
            val size = when (l.kind) {
                SensorEngine.Kind.CONNECTED -> 16f
                SensorEngine.Kind.SCAN -> 10f
                SensorEngine.Kind.BLE -> 8f
            }
            if (l.kind == SensorEngine.Kind.CONNECTED) c.drawRect(x - size, y - size, x + size, y + size, dot)
            else c.drawCircle(x, y, size, dot)
            if (showNames) {
                label.color = dot.color
                val tag = if (l.kind == SensorEngine.Kind.CONNECTED) "MY WI-FI" else l.label
                val tx = if (x > cx) x - size - 8f - label.measureText(tag) else x + size + 8f
                c.drawText(tag, tx, y + 8f, label)
            }
            if (l.motion) {                                                  // pulsing halo
                val p = ((t * 3) % 1.0).toFloat()
                ring.color = red
                c.drawCircle(x, y, size + 30f * p, ring)
                ring.color = dimGreen
            }
        }
        dot.color = Color.WHITE
        c.drawCircle(cx, cy, 6f, dot)

        postInvalidateOnAnimation()
    }
}

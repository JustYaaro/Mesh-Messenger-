package com.justyaaro.meshmessenger

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.view.MotionEvent
import android.view.View
import kotlin.math.min

/**
 * Nearby-tab mesh radar (Phase 4): you in the center, nearby mesh
 * phones as glass orbs on signal-strength rings.
 *
 * Honesty note, also shown in the UI: Bluetooth gives signal strength
 * but no direction, so a node's angle is a stable hash of its Mesh ID
 * (same phone, same spot every time), while its distance from the
 * center is real — stronger signal, closer orb. Stale nodes fade.
 *
 * Animation is battery-aware: the sweep and pulses only run while the
 * view is shown, and reduced-motion users get a static radar (pulses
 * still flash once as a ring, without the traveling dot).
 */
class MeshRadarView(context: Context) : View(context) {

    private data class Pulse(val id: String, val relayed: Boolean, val startMs: Long)

    private var nodes: List<RadarNode> = emptyList()
    private val pulses = mutableListOf<Pulse>()
    private val nodeCenters = HashMap<String, Pair<Float, Float>>()

    /** Label under the center orb ("You"). */
    var youLabel: String = "You"

    /** Tapped a node orb; the list below the radar stays the a11y path. */
    var onNodeTap: ((String) -> Unit)? = null

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val dark = Glass.isDark(context)
    private val density = resources.displayMetrics.density

    fun setNodes(newNodes: List<RadarNode>) {
        nodes = newNodes
        invalidate()
    }

    /** A packet was heard from / relayed for [id]: ring + traveling dot. */
    fun pulse(id: String, relayed: Boolean) {
        if (!isShown) return
        pulses.add(Pulse(id, relayed, System.currentTimeMillis()))
        if (pulses.size > 12) pulses.removeAt(0)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val cx = w / 2f
        val cy = h / 2f
        val radius = min(w, h) / 2f - 14f * density
        val now = System.currentTimeMillis()
        val animate = isShown && !Glass.reducedMotion(context)

        drawDisc(canvas, cx, cy, radius)
        if (animate) drawSweep(canvas, cx, cy, radius, now)
        drawNodes(canvas, cx, cy, radius, now)
        drawPulses(canvas, cx, cy, radius, now, animate)
        drawCenter(canvas, cx, cy)

        // Keep frames coming only while there is something to animate.
        if (animate && (pulses.isNotEmpty() || nodes.isNotEmpty())) {
            postInvalidateDelayed(33L) // ~30fps is plenty
        }
    }

    private fun drawDisc(canvas: Canvas, cx: Float, cy: Float, radius: Float) {
        // Glass disc.
        paint.style = Paint.Style.FILL
        paint.shader = RadialGradient(
            cx, cy - radius * 0.4f, radius * 1.2f,
            if (dark) 0x332E7CF6 else 0x40FFFFFF,
            if (dark) 0x1428282E else 0x1A5AC8FA,
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, radius, paint)
        paint.shader = null

        // Rings + rim.
        paint.style = Paint.Style.STROKE
        for (fraction in floatArrayOf(0.33f, 0.66f, 1f)) {
            paint.strokeWidth = if (fraction == 1f) 1.4f * density else 1f * density
            paint.color = if (dark) 0x47FFFFFF else 0x59FFFFFF
            if (fraction == 1f) {
                paint.color = if (dark) 0x66FFFFFF else 0xB3FFFFFF.toInt()
            }
            canvas.drawCircle(cx, cy, radius * fraction, paint)
        }
        // Cross hairs.
        paint.strokeWidth = 1f * density
        paint.color = if (dark) 0x26FFFFFF else 0x33FFFFFF
        canvas.drawLine(cx - radius, cy, cx + radius, cy, paint)
        canvas.drawLine(cx, cy - radius, cx, cy + radius, paint)
        paint.style = Paint.Style.FILL
    }

    private fun drawSweep(
        canvas: Canvas, cx: Float, cy: Float, radius: Float, now: Long
    ) {
        // One revolution per 6 seconds; a soft trailing wedge.
        val angle = (now % 6000L) / 6000f * 360f
        val wedge = Path()
        wedge.moveTo(cx, cy)
        wedge.arcTo(
            RectF(cx - radius, cy - radius, cx + radius, cy + radius),
            angle - 42f, 42f
        )
        wedge.close()
        paint.color = if (dark) 0x1F2E7CF6 else 0x265AC8FA
        canvas.drawPath(wedge, paint)
    }

    private fun nodePosition(
        node: RadarNode, cx: Float, cy: Float, radius: Float, now: Long
    ): Pair<Float, Float> {
        val age = now - node.lastSeenMs
        val (nx, ny) = RadarMath.position(node.id, node.rssi, age)
        return Pair(cx + nx * radius, cy + ny * radius)
    }

    private fun drawNodes(
        canvas: Canvas, cx: Float, cy: Float, radius: Float, now: Long
    ) {
        nodeCenters.clear()
        val showLabels = nodes.size <= 10
        for (node in nodes) {
            val (x, y) = nodePosition(node, cx, cy, radius, now)
            nodeCenters[node.id] = Pair(x, y)
            val alpha = RadarMath.alphaForAge(now - node.lastSeenMs)
            val orbRadius = 17f * density
            val start = if (node.isContact) 0xFF5AC8FA.toInt() else 0xFFC39BFF.toInt()
            val end = if (node.isContact) 0xFF007AFF.toInt() else 0xFFAF52DE.toInt()
            paint.shader = RadialGradient(
                x - orbRadius * 0.35f, y - orbRadius * 0.4f,
                orbRadius * 1.5f,
                withAlpha(start, alpha), withAlpha(end, alpha),
                Shader.TileMode.CLAMP
            )
            canvas.drawCircle(x, y, orbRadius, paint)
            paint.shader = null
            // Glass specular highlight, top-left of the orb.
            paint.color = withAlpha(0x59FFFFFF, alpha)
            canvas.drawCircle(
                x - orbRadius * 0.38f, y - orbRadius * 0.45f,
                orbRadius * 0.32f, paint
            )
            // Specular rim.
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1.2f * density
            paint.color = withAlpha(0x8CFFFFFF.toInt(), alpha)
            canvas.drawCircle(x, y, orbRadius, paint)
            paint.style = Paint.Style.FILL
            // Initial.
            paint.color = withAlpha(Color.WHITE, alpha)
            paint.textSize = 14f * density
            paint.textAlign = Paint.Align.CENTER
            paint.isFakeBoldText = true
            val initial = node.label.trim().firstOrNull()
                ?.uppercaseChar()?.toString() ?: "?"
            canvas.drawText(initial, x, y + 5f * density, paint)
            paint.isFakeBoldText = false
            if (showLabels) {
                paint.textSize = 11f * density
                paint.color = withAlpha(
                    if (dark) Color.WHITE else 0xFF101014.toInt(),
                    alpha * 0.85f
                )
                val label = if (node.label.length > 12) {
                    node.label.take(11) + "…"
                } else node.label
                canvas.drawText(label, x, y + orbRadius + 13f * density, paint)
            }
        }
    }

    private fun drawPulses(
        canvas: Canvas, cx: Float, cy: Float, radius: Float,
        now: Long, animate: Boolean
    ) {
        val iterator = pulses.iterator()
        while (iterator.hasNext()) {
            val pulse = iterator.next()
            val age = now - pulse.startMs
            if (age > 1100L) {
                iterator.remove()
                continue
            }
            val node = nodes.firstOrNull { it.id == pulse.id } ?: continue
            val (x, y) = nodePosition(node, cx, cy, radius, now)
            val t = age / 1100f
            // Expanding ring at the node.
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 2f * density
            paint.color = withAlpha(
                if (pulse.relayed) 0xFF30D158.toInt() else 0xFF0A84FF.toInt(),
                1f - t
            )
            canvas.drawCircle(x, y, (17f + 26f * t) * density, paint)
            paint.style = Paint.Style.FILL
            if (!animate) continue
            // Hop dot: heard travels node -> you; relayed travels
            // you -> node (the packet leaving through the mesh).
            val dotT = (age / 700f).coerceIn(0f, 1f)
            val fromX = if (pulse.relayed) cx else x
            val fromY = if (pulse.relayed) cy else y
            val toX = if (pulse.relayed) x else cx
            val toY = if (pulse.relayed) y else cy
            val dotX = fromX + (toX - fromX) * dotT
            val dotY = fromY + (toY - fromY) * dotT
            paint.color = if (pulse.relayed) {
                0xFF30D158.toInt()
            } else {
                0xFF0A84FF.toInt()
            }
            canvas.drawCircle(dotX, dotY, 4.5f * density, paint)
            paint.color = 0x66FFFFFF
            canvas.drawCircle(dotX, dotY, 8f * density, paint)
        }
    }

    private fun drawCenter(canvas: Canvas, cx: Float, cy: Float) {
        val orbRadius = 20f * density
        paint.shader = RadialGradient(
            cx - orbRadius * 0.35f, cy - orbRadius * 0.4f,
            orbRadius * 1.5f,
            0xFF64D2FF.toInt(), 0xFF0060DF.toInt(),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, orbRadius, paint)
        paint.shader = null
        // Glass specular highlight, top-left of the orb.
        paint.color = 0x59FFFFFF
        canvas.drawCircle(
            cx - orbRadius * 0.38f, cy - orbRadius * 0.45f,
            orbRadius * 0.32f, paint
        )
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1.4f * density
        paint.color = 0xB3FFFFFF.toInt()
        canvas.drawCircle(cx, cy, orbRadius, paint)
        paint.style = Paint.Style.FILL
        paint.color = Color.WHITE
        paint.textSize = 10f * density
        paint.textAlign = Paint.Align.CENTER
        paint.isFakeBoldText = true
        canvas.drawText(youLabel, cx, cy + 3.5f * density, paint)
        paint.isFakeBoldText = false
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_UP) {
            val tapRadius = 28f * density // generous touch target
            val hit = nodeCenters.entries.firstOrNull { (_, center) ->
                val dx = event.x - center.first
                val dy = event.y - center.second
                dx * dx + dy * dy <= tapRadius * tapRadius
            }
            if (hit != null) {
                onNodeTap?.invoke(hit.key)
                performClick()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun withAlpha(color: Int, alphaFraction: Float): Int {
        val alpha = (Color.alpha(color) * alphaFraction.coerceIn(0f, 1f))
            .toInt().coerceIn(0, 255)
        return Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color))
    }
}

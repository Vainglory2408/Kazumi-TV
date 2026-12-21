package tv.kazumi

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.view.View
import kotlin.math.abs

data class Comment(val time: Long, val mode: Int, val color: Int, val text: String)

class DanmakuView(context: Context, private val clock: () -> Long, private val playing: () -> Boolean) : View(context) {
    var duration = 8000L
    var area = 50
    var shift = 0L
    var opacity = 85
    var size = 18
    private var messages = emptyList<Comment>()
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.DEFAULT_BOLD }
    private class Drawn {
        lateinit var msg: Comment
        var lane = 0
        var width = 0f
        var lifetime = 0L
    }
    private val active = Array(32) { Drawn() }
    private var activeCount = 0
    private var cursor = 0
    private var last = Long.MIN_VALUE

    fun setComments(data: List<Comment>) {
        messages = data
        reset()
    }

    fun reset() {
        activeCount = 0
        last = Long.MIN_VALUE
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) { reset() }

    // A scrolling follower must clear the right edge and cannot overtake its leader before exit.
    private fun free(lane: Int, msg: Comment, length: Float): Boolean {
        for (i in 0 until activeCount) {
            val old = active[i]
            val elapsed = msg.time - old.msg.time
            if (old.lane != lane || elapsed >= old.lifetime) continue
            if (msg.mode != 1 || old.msg.mode != 1) return false
            val gap = context.dp(12)
            val travelled = elapsed * (width + old.width) / old.lifetime
            if (travelled < old.width + gap) return false
            if ((old.lifetime - elapsed) * (width + length) / duration > width - gap) return false
        }
        return true
    }

    override fun onDraw(canvas: Canvas) {
        if (messages.isEmpty() || width <= 0 || height <= 0) return
        val now = clock() - shift
        ink.textSize = context.dp(size).toFloat()
        val step = context.dp(size + 7)
        val lanes = (height * area / 100 / step).coerceIn(1, 12)
        if (last == Long.MIN_VALUE || now < last || abs(now - last) > 1000) {
            activeCount = 0
            var lo = 0
            var hi = messages.size
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                if (messages[mid].time < now - duration) lo = mid + 1 else hi = mid
            }
            cursor = lo
        }
        last = now
        for (i in activeCount - 1 downTo 0) {
            val old = active[i]
            if (now >= old.msg.time + old.lifetime) {
                active[i] = active[--activeCount]
                active[activeCount] = old
            }
        }
        var examined = 0
        while (cursor < messages.size && messages[cursor].time <= now) {
            val msg = messages[cursor++]
            val life = if (msg.mode == 1) duration else 4000L
            if (now - msg.time >= life || activeCount >= active.size || ++examined > 120) continue
            val length = ink.measureText(msg.text)
            for (n in 0 until lanes) {
                val lane = if (msg.mode == 4) lanes - n - 1 else n
                if (free(lane, msg, length)) {
                    val slot = active[activeCount++]
                    slot.msg = msg
                    slot.lane = lane
                    slot.width = length
                    slot.lifetime = life
                    break
                }
            }
        }
        for (i in 0 until activeCount) {
            val item = active[i]
            val msg = item.msg
            val x = if (msg.mode == 1)
                width - (now - msg.time) * (width + item.width) / item.lifetime else (width - item.width) / 2
            val y = item.lane * step + ink.textSize + context.dp(2)
            ink.style = Paint.Style.STROKE
            ink.strokeWidth = context.dp(2).toFloat()
            ink.color = Color.BLACK
            ink.alpha = opacity * 2
            canvas.drawText(msg.text, x, y, ink)
            ink.style = Paint.Style.FILL
            ink.color = msg.color
            ink.alpha = opacity * 255 / 100
            canvas.drawText(msg.text, x, y, ink)
        }
        if (playing() && (activeCount > 0 || cursor < messages.size)) {
            val wait = if (activeCount > 0) 33L else (messages[cursor].time - now).coerceIn(33, 300)
            postInvalidateDelayed(wait)
        }
    }
}

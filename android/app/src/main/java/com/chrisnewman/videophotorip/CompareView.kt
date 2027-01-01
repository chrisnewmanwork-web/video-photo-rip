package com.chrisnewman.videophotorip

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * The original left of a draggable divider, the enhanced photo right of it.
 * Pinch to zoom, drag to move, double-tap for a close-up.
 */
class CompareView(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private var before: List<Bitmap> = emptyList()
    private var after: List<Bitmap> = emptyList()
    private var ratio = 1f               // width / height of the picture
    private var split = 0.5f
    private var zoom = 1f                // 1 fits the view
    private var cx = 0.5f                // picture point in the middle of the view
    private var cy = 0.5f
    private var draggingSplit = false
    private var shownBefore: Bitmap? = null
    private var shownAfter: Bitmap? = null
    private var stale = true
    private val smooth = Paint(Paint.FILTER_BITMAP_FLAG)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 13 * density }

    /** Both take the results of [levels], which is slow, so make it off the main thread. */
    fun setBefore(levels: List<Bitmap>) {
        before = levels
        after = emptyList()
        if (levels.isNotEmpty()) ratio = levels[0].width.toFloat() / levels[0].height
        zoom = 1f
        cx = 0.5f
        cy = 0.5f
        split = 0.5f
        changed()
    }

    fun setAfter(levels: List<Bitmap>) {
        after = levels
        changed()
    }

    private fun changed() {
        stale = true
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        shownBefore = null
        shownAfter = null
        changed()
    }

    private fun pictureRect(): RectF {
        val w = min(width.toFloat(), height * ratio) * zoom
        val h = w / ratio
        fun place(extent: Float, view: Int, c: Float) =
            if (extent <= view) (view - extent) / 2 else (view / 2f - c * extent).coerceIn(view - extent, 0f)
        val x = place(w, width, cx)
        val y = place(h, height, cy)
        cx = (width / 2f - x) / w
        cy = (height / 2f - y) / h
        return RectF(x, y, x + w, y + h)
    }

    /**
     * Draw the visible part into a screen-sized bitmap. The photo itself can be
     * larger than Android's limit for drawing directly.
     */
    private fun render(levels: List<Bitmap>, rect: RectF, reuse: Bitmap?): Bitmap? {
        if (levels.isEmpty()) return null
        val out = reuse ?: Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        out.eraseColor(BACKGROUND)
        val level = levels.last { it.width >= rect.width() || it === levels[0] }
        Canvas(out).drawBitmap(level, null, rect, smooth)
        return out
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(BACKGROUND)
        if (before.isEmpty() || width == 0 || height == 0) return
        if (stale) {
            val rect = pictureRect()
            shownBefore = render(before, rect, shownBefore)
            shownAfter = render(after, rect, shownAfter)
            stale = false
        }
        canvas.drawBitmap(shownBefore!!, 0f, 0f, null)
        val enhanced = shownAfter ?: return
        val x = split * width
        canvas.save()
        canvas.clipRect(x, 0f, width.toFloat(), height.toFloat())
        canvas.drawBitmap(enhanced, 0f, 0f, null)
        canvas.restore()
        paint.color = Color.WHITE
        canvas.drawRect(x - density * 0.75f, 0f, x + density * 0.75f, height.toFloat(), paint)
        canvas.drawCircle(x, height / 2f, 16 * density, paint)
        paint.color = Color.rgb(0x22, 0x25, 0x2C)
        for (side in intArrayOf(-1, 1)) {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 2 * density
            paint.strokeCap = Paint.Cap.ROUND
            val tip = x + side * 9 * density
            val base = x + side * 4.5f * density
            canvas.drawLine(base, height / 2f - 4.5f * density, tip, height / 2f, paint)
            canvas.drawLine(base, height / 2f + 4.5f * density, tip, height / 2f, paint)
        }
        paint.style = Paint.Style.FILL
        paint.textAlign = Paint.Align.CENTER
        label(canvas, "Original", 12 * density)
        label(canvas, "Enhanced", width - 92 * density)
    }

    private fun label(canvas: Canvas, text: String, x: Float) {
        paint.color = Color.argb(160, 0, 0, 0)
        canvas.drawRoundRect(x, 12 * density, x + 80 * density, 40 * density, 14 * density, 14 * density, paint)
        paint.color = Color.WHITE
        canvas.drawText(text, x + 40 * density, 30.5f * density, paint)
    }

    private fun zoomTo(value: Float, x: Float, y: Float) {
        val rect = pictureRect()
        val u = (x - rect.left) / rect.width()
        val v = (y - rect.top) / rect.height()
        val grow = value.coerceIn(1f, 16f) / zoom
        zoom *= grow
        cx = u + (width / 2f - x) / (rect.width() * grow)
        cy = v + (height / 2f - y) / (rect.height() * grow)
        changed()
    }

    private val pinch = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            zoomTo(zoom * d.scaleFactor, d.focusX, d.focusY)
            return true
        }
    })

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true

        override fun onDoubleTap(e: MotionEvent): Boolean {
            zoomTo(if (zoom > 1f) 1f else 4f, e.x, e.y)
            return true
        }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            val rect = pictureRect()
            cx += dx / rect.width()
            cy += dy / rect.height()
            changed()
            return true
        }
    })

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (before.isEmpty()) return false
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            draggingSplit = after.isNotEmpty() && abs(event.x - split * width) < 28 * density
        }
        if (draggingSplit) {
            split = (event.x / max(1, width)).coerceIn(0f, 1f)
            invalidate()
        } else {
            pinch.onTouchEvent(event)
            if (!pinch.isInProgress) gestures.onTouchEvent(event)
        }
        return true
    }

    companion object {
        private val BACKGROUND = Palette.canvas

        /** The picture at full, half, quarter... size, so that it stays smooth when small. */
        fun levels(full: Bitmap): List<Bitmap> {
            val list = mutableListOf(full)
            while (max(list.last().width, list.last().height) > 1000 && min(list.last().width, list.last().height) > 1) {
                val last = list.last()
                list += Bitmap.createScaledBitmap(last, last.width / 2, last.height / 2, true)
            }
            return list
        }
    }
}

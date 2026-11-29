package dev.cem.menu

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable

/**
 * A small extension-puzzle icon drawn locally. Chrome 158 for Android does not ship the desktop
 * extension drawable, so the adapter supplies a 24dp vector-like shape instead of depending on an
 * unaudited resource id. It honors the menu's tint so it matches the surrounding item icons.
 */
internal class PuzzleIconDrawable(context: Context) : Drawable() {
    private val density = context.resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = DEFAULT_COLOR
        style = Paint.Style.FILL
    }
    private val path = Path()
    private var tintList: ColorStateList? = null
    private var explicitTint: Int? = null
    private var alphaValue = 255

    init {
        // 24x24 extension piece: two outer knobs and two inner notches.
        path.moveTo(4f, 4f)
        path.lineTo(9f, 4f)
        path.cubicTo(9f, 2.2f, 13f, 2.2f, 13f, 4f)
        path.lineTo(20f, 4f)
        path.lineTo(20f, 9f)
        path.cubicTo(21.8f, 9f, 21.8f, 13f, 20f, 13f)
        path.lineTo(20f, 20f)
        path.lineTo(15f, 20f)
        path.cubicTo(15f, 18.2f, 11f, 18.2f, 11f, 20f)
        path.lineTo(4f, 20f)
        path.lineTo(4f, 15f)
        path.cubicTo(5.8f, 15f, 5.8f, 11f, 4f, 11f)
        path.close()
    }

    override fun draw(canvas: Canvas) {
        val bounds = bounds
        if (bounds.isEmpty) return
        canvas.save()
        canvas.translate(bounds.left.toFloat(), bounds.top.toFloat())
        canvas.scale(bounds.width() / 24f, bounds.height() / 24f)
        val states = state
        val list = tintList
        paint.color = explicitTint
            ?: list?.getColorForState(states, list.defaultColor)
            ?: DEFAULT_COLOR
        paint.alpha = alphaValue
        canvas.drawPath(path, paint)
        canvas.restore()
    }

    override fun setAlpha(alpha: Int) {
        alphaValue = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
        invalidateSelf()
    }

    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    override fun setTintList(tint: ColorStateList?) {
        tintList = tint
        explicitTint = null
        invalidateSelf()
    }

    override fun setTint(color: Int) {
        explicitTint = color
        tintList = null
        invalidateSelf()
    }

    override fun isStateful(): Boolean = tintList?.isStateful == true

    override fun onStateChange(state: IntArray): Boolean {
        invalidateSelf()
        return isStateful()
    }

    override fun getIntrinsicWidth(): Int = (24 * density).toInt()

    override fun getIntrinsicHeight(): Int = (24 * density).toInt()

    private companion object {
        val DEFAULT_COLOR: Int = Color.rgb(95, 99, 104)
    }
}

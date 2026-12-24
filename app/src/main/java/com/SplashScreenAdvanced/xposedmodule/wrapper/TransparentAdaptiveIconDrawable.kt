package com.SplashScreenAdvanced.xposedmodule.wrapper

import android.content.res.Resources
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Rect
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.Drawable

/**
 * 透明底 AdaptiveIconDrawable：用于在 `BaseIconFactory.wrapToAdaptiveIcon` 路径中避免系统强套白底与缩小。
 * 透明度/滤镜仅作用于遮罩合成层，前景边界在 `onBoundsChange` 中贴合外框（不在 `draw()` 中修改）。
 */
class TransparentAdaptiveIconDrawable(
    foregroundDrawable: Drawable?,
) : AdaptiveIconDrawable(null, foregroundDrawable) {

    private val renderer = AdaptiveMaskRenderer(fillBackground = Color.TRANSPARENT)

    override fun draw(canvas: Canvas) {
        if (!renderer.draw(this, canvas)) super.draw(canvas)
    }

    override fun onBoundsChange(bounds: Rect) {
        super.onBoundsChange(bounds)
        foreground?.setBounds(bounds.left, bounds.top, bounds.right, bounds.bottom)
        renderer.invalidate()
    }

    override fun invalidateSelf() {
        renderer.invalidate()
        super.invalidateSelf()
    }

    override fun setAlpha(alpha: Int) {
        renderer.setAlpha(alpha)
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        renderer.setColorFilter(colorFilter)
        invalidateSelf()
    }

    override fun getConstantState(): ConstantState? {
        val fgState = foreground?.constantState ?: return null
        val changing = fgState.changingConfigurations
        return object : ConstantState() {
            override fun newDrawable(): Drawable = TransparentAdaptiveIconDrawable(fgState.newDrawable())
            override fun newDrawable(res: Resources?): Drawable = TransparentAdaptiveIconDrawable(fgState.newDrawable(res))
            override fun newDrawable(res: Resources?, theme: Resources.Theme?): Drawable =
                TransparentAdaptiveIconDrawable(fgState.newDrawable(res, theme))
            override fun getChangingConfigurations(): Int = changing
        }
    }
}

@file:JvmName("GraphicUtils")

package com.SplashScreenAdvanced.xposedmodule.utils

import android.content.Context
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.os.Build
import androidx.core.graphics.createBitmap
import androidx.core.graphics.scale
import androidx.core.graphics.toColorInt
import androidx.palette.graphics.Palette

private const val PALETTE_MAX_SIZE = 48
private val FALLBACK_LIGHT_COLOR = "#F5F5F5".toColorInt()
private val FALLBACK_DARK_COLOR = "#1C2833".toColorInt()
private val hsvScratch = ThreadLocal.withInitial { FloatArray(3) }

/** Drawable 转独立 [size] x [size] Bitmap（不复用宿主 BitmapDrawable 内部位图，且必还原 bounds）。 */
fun Drawable.drawable2Bitmap(size: Int): Bitmap {
    val bitmap = createBitmap(size, size)
    val canvas = Canvas(bitmap)
    val original = Rect(bounds)
    try {
        setBounds(0, 0, size, size)
        draw(canvas)
    } finally {
        bounds = original
        canvas.setBitmap(null)
    }
    return bitmap
}

/** 按原比例居中栅格化到透明方形画布（绕过 BaseIconFactory 白色底板与缩小）。 */
fun Drawable.renderUnwrappedSplashBitmap(size: Int): Bitmap {
    val targetSize = size.coerceAtLeast(1)
    val original = Rect(bounds)
    return try { convertToSquareDrawable().drawable2Bitmap(targetSize) } finally { bounds = original }
}

fun Bitmap.getBgColor(isLight: Boolean): Int {
    val hsv = hsvScratch.get()!!
    val needScale = width > PALETTE_MAX_SIZE || height > PALETTE_MAX_SIZE
    val sample = if (needScale) scale(PALETTE_MAX_SIZE, PALETTE_MAX_SIZE) else this
    try {
        val color = Palette.from(sample).maximumColorCount(8).generate()
            .getDominantColor(if (isLight) FALLBACK_LIGHT_COLOR else FALLBACK_DARK_COLOR)
        Color.colorToHSV(color, hsv)
        hsv[1] = (hsv[1] - if (isLight) 0.4f else 0.2f).coerceIn(0f, 1f)
        hsv[2] = (hsv[2] + if (isLight) 0.2f else -0.7f).coerceIn(0f, 1f)
        return Color.HSVToColor(hsv)
    } finally {
        if (sample !== this) sample.recycle()
    }
}

fun Drawable.drawableDominantColor(isLight: Boolean, sampleSize: Int = PALETTE_MAX_SIZE): Int {
    val bitmap = drawable2Bitmap(sampleSize)
    return try { bitmap.getBgColor(isLight) } finally { bitmap.recycle() }
}

/** 零拷贝包装为居中方形 Drawable（不预先栅格化）。 */
fun Drawable.convertToSquareDrawable(): Drawable {
    val src = this
    val w = src.intrinsicWidth; val h = src.intrinsicHeight
    if (w <= 0 || h <= 0 || w == h) return src
    val side = maxOf(w, h)
    return object : Drawable() {
        override fun draw(canvas: Canvas) = src.draw(canvas)
        override fun onBoundsChange(b: Rect) {
            super.onBoundsChange(b)
            val cw = (w.toLong() * b.width() / side).toInt()
            val ch = (h.toLong() * b.height() / side).toInt()
            val l = b.left + (b.width() - cw) / 2
            val t = b.top + (b.height() - ch) / 2
            src.setBounds(l, t, l + cw, t + ch)
        }
        override fun getIntrinsicWidth() = side
        override fun getIntrinsicHeight() = side
        override fun setAlpha(alpha: Int) { src.alpha = alpha }
        override fun setColorFilter(colorFilter: ColorFilter?) { src.colorFilter = colorFilter }
        override fun mutate(): Drawable = apply { src.mutate() }
        override fun getConstantState(): ConstantState? {
            val childState = src.constantState ?: return null
            return object : ConstantState() {
                override fun newDrawable(): Drawable = childState.newDrawable().convertToSquareDrawable()
                override fun newDrawable(res: Resources?): Drawable = childState.newDrawable(res).convertToSquareDrawable()
                override fun newDrawable(res: Resources?, theme: Resources.Theme?): Drawable =
                    childState.newDrawable(res, theme).convertToSquareDrawable()
                override fun getChangingConfigurations(): Int = childState.changingConfigurations
            }
        }
        @Deprecated("Deprecated in Java")
        override fun getOpacity() = PixelFormat.TRANSLUCENT
    }
}

fun Context.monetLightPrimaryContainer(): Int = resources.getColor(
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) android.R.color.system_primary_container_light
    else android.R.color.system_accent1_100, theme,
)

fun Context.monetDarkSurface(): Int = resources.getColor(
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) android.R.color.system_surface_dark
    else android.R.color.system_neutral1_900, theme,
)

package com.SplashScreenAdvanced.xposedmodule.wrapper

import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.Shader
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.DrawableWrapper
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.core.graphics.createBitmap
import com.SplashScreenAdvanced.xposedmodule.hook.utils.findField
import com.SplashScreenAdvanced.xposedmodule.hook.utils.findMethod
import com.SplashScreenAdvanced.xposedmodule.hook.utils.makeAccessible
import com.SplashScreenAdvanced.xposedmodule.hook.utils.toClassOrNull
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import kotlin.math.max
import kotlin.math.min

/**
 * 零反射公共 API 自适应图标遮罩渲染器（Android 12–18+ 通用）。
 *
 * - 直接使用公开 `background` / `foreground` / `iconMask` / `bounds` 离屏合成，完全绕过 MIUI/HyperOS
 *   在 `AdaptiveIconDrawable.draw()` 中强制叠加的边缘描边与内部字段改动风险；
 * - 透明度与颜色滤镜仅在最终 `maskPaint` 施加一次（避免子图层与遮罩二次衰减）；
 * - 不主动 `recycle()` 旧缓存位图，交由 GC / NativeAllocationRegistry 在 HWUI DisplayList 释放后回收。
 */
internal class AdaptiveMaskRenderer(
    private val fillBackground: Int = Color.BLACK,
) {
    private val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val layerCanvas = Canvas()
    private val shaderMatrix = Matrix()
    private val translatedMask = Path()
    private var layersBitmap: Bitmap? = null
    private var shaderDirty = true

    fun invalidate() { shaderDirty = true }

    fun setAlpha(alpha: Int) { maskPaint.alpha = alpha.coerceIn(0, 255) }

    fun setColorFilter(filter: ColorFilter?) { maskPaint.colorFilter = filter }

    fun draw(owner: AdaptiveIconDrawable, canvas: Canvas): Boolean {
        val b = owner.bounds
        val w = b.width()
        val h = b.height()
        if (w <= 0 || h <= 0) return true

        val mask = owner.iconMask
        if (mask.isEmpty) return false

        var bmp = layersBitmap
        val resized = bmp == null || bmp.isRecycled || bmp.width != w || bmp.height != h
        val activeBmp = if (resized) {
            shaderDirty = true
            createBitmap(w, h)
        } else {
            bmp
        }
        if (shaderDirty) {
            if (fillBackground == Color.TRANSPARENT) activeBmp.eraseColor(Color.TRANSPARENT)
            else activeBmp.eraseColor(fillBackground)
            layerCanvas.setBitmap(activeBmp)
            try {
                layerCanvas.save()
                layerCanvas.translate(-b.left.toFloat(), -b.top.toFloat())
                owner.background?.draw(layerCanvas)
                owner.foreground?.draw(layerCanvas)
                layerCanvas.restore()
            } finally {
                layerCanvas.setBitmap(null)
            }
            maskPaint.shader = BitmapShader(activeBmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            layersBitmap = activeBmp
            shaderDirty = false
        }

        val shader = maskPaint.shader ?: return false
        shaderMatrix.setTranslate(b.left.toFloat(), b.top.toFloat())
        shader.setLocalMatrix(shaderMatrix)
        translatedMask.set(mask)
        if (b.left != 0 || b.top != 0) translatedMask.offset(b.left.toFloat(), b.top.toFloat())
        canvas.drawPath(translatedMask, maskPaint)
        return true
    }
}

/** 移除 HyperOS/MIUI 强制描边的 AdaptiveIconDrawable（覆写 getConstantState，复制后不丢失）。 */
open class NoStrokeAdaptiveIconDrawable internal constructor(
    backgroundDrawable: Drawable?,
    foregroundDrawable: Drawable?,
) : AdaptiveIconDrawable(backgroundDrawable, foregroundDrawable) {

    private val renderer = AdaptiveMaskRenderer(fillBackground = Color.BLACK)

    override fun draw(canvas: Canvas) {
        if (!renderer.draw(this, canvas)) super.draw(canvas)
    }

    override fun onBoundsChange(bounds: Rect) {
        super.onBoundsChange(bounds)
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

    override fun getConstantState(): ConstantState? = buildConstantState(background, foreground, null)

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private class Api33(
        backgroundDrawable: Drawable?,
        foregroundDrawable: Drawable?,
        monochromeDrawable: Drawable?,
    ) : AdaptiveIconDrawable(backgroundDrawable, foregroundDrawable, monochromeDrawable) {

        private val renderer = AdaptiveMaskRenderer(fillBackground = Color.BLACK)

        override fun draw(canvas: Canvas) {
            if (!renderer.draw(this, canvas)) super.draw(canvas)
        }

        override fun onBoundsChange(bounds: Rect) {
            super.onBoundsChange(bounds)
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

        override fun getConstantState(): ConstantState? = buildConstantState(background, foreground, monochrome)
    }

    companion object {
        private val strokeToggleLock = Any()
        private val KNOWN_STROKE_FIELDS = setOf("sIsIconStroke", "mIsIconStroke", "sIconStroke")

        private class StrokeHook(val getter: Method?, val setter: Method?, val field: Field?)

        @Volatile
        private var cachedHook: StrokeHook? = null

        private fun resolveStrokeHook(classLoader: ClassLoader?): StrokeHook {
            cachedHook?.let { return it }
            val cls = "miui.content.res.IconCustomizer".toClassOrNull(classLoader)
                ?: "miui.content.res.IconCustomizer".toClassOrNull(null)
            val getter = cls?.findMethod(superclasses = true) { name = "getIsIconStroke"; emptyParameters() }?.makeAccessible()
            val setter = cls?.findMethod(superclasses = true) { name = "setIsIconStroke"; parameters(Boolean::class) }?.makeAccessible()
            val field = if (setter == null && cls != null) {
                KNOWN_STROKE_FIELDS.firstNotNullOfOrNull { fn ->
                    cls.findField(superclasses = true) { name = fn }
                        ?.takeIf { Modifier.isStatic(it.modifiers) && (it.type == Boolean::class.javaPrimitiveType || it.type == Boolean::class.javaObjectType) }
                        ?.makeAccessible()
                }
            } else null
            return StrokeHook(getter, setter, field).also { if (cls != null) cachedHook = it }
        }

        /**
         * 仅在单次 MIUI `IconCustomizer` 图标生成调用外围临时关闭描边，严禁在 `draw()` 或慢速 IPC 外围持有该锁。
         * 仅当确认原值为 `true` 且成功写为 `false` 时才在 finally 恢复 `true`，防止在默认关描边 ROM 上误开启。
         */
        fun <T> withStrokeDisabled(classLoader: ClassLoader? = null, block: () -> T): T = synchronized(strokeToggleLock) {
            val hook = resolveStrokeHook(classLoader)
            var disabledViaSetter = false
            var disabledViaField = false
            if (hook.setter != null && hook.getter != null) {
                val prev = try { hook.getter.invoke(null) as? Boolean } catch (_: Throwable) { null }
                if (prev == true) {
                    disabledViaSetter = try { hook.setter.invoke(null, false); true } catch (_: Throwable) { false }
                }
            } else if (hook.field != null) {
                val prev = try { hook.field.get(null) as? Boolean } catch (_: Throwable) { null }
                if (prev == true) {
                    disabledViaField = try { hook.field.set(null, false); true } catch (_: Throwable) { false }
                }
            }
            try {
                block()
            } finally {
                if (disabledViaSetter) try { hook.setter?.invoke(null, true) } catch (_: Throwable) {}
                if (disabledViaField) try { hook.field?.set(null, true) } catch (_: Throwable) {}
            }
        }

        private fun cloneLayer(layer: Drawable?): Drawable? =
            layer?.constantState?.newDrawable()?.mutate() ?: layer

        private fun copyCommonState(src: Drawable, dst: Drawable) {
            if (!src.bounds.isEmpty) dst.bounds = Rect(src.bounds)
            dst.alpha = src.alpha
            dst.colorFilter = src.colorFilter
            dst.level = src.level
            dst.state = src.state
            dst.isAutoMirrored = src.isAutoMirrored
            dst.layoutDirection = src.layoutDirection
        }

        private fun buildConstantState(bg: Drawable?, fg: Drawable?, mono: Drawable?): ConstantState? {
            val bgState = bg?.constantState
            val fgState = fg?.constantState
            val monoState = mono?.constantState
            if ((bg != null && bgState == null) || (fg != null && fgState == null) || (mono != null && monoState == null)) {
                return null
            }
            val changing = (bgState?.changingConfigurations ?: 0) or
                (fgState?.changingConfigurations ?: 0) or
                (monoState?.changingConfigurations ?: 0)
            return object : ConstantState() {
                override fun newDrawable(): Drawable =
                    create(bgState?.newDrawable(), fgState?.newDrawable(), monoState?.newDrawable())
                override fun newDrawable(res: Resources?): Drawable =
                    create(bgState?.newDrawable(res), fgState?.newDrawable(res), monoState?.newDrawable(res))
                override fun newDrawable(res: Resources?, theme: Resources.Theme?): Drawable =
                    create(bgState?.newDrawable(res, theme), fgState?.newDrawable(res, theme), monoState?.newDrawable(res, theme))
                override fun getChangingConfigurations(): Int = changing
            }
        }

        private fun create(bg: Drawable?, fg: Drawable?, mono: Drawable?): AdaptiveIconDrawable =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) Api33(bg, fg, mono)
            else NoStrokeAdaptiveIconDrawable(bg, fg)

        fun from(src: AdaptiveIconDrawable): AdaptiveIconDrawable {
            if (src is NoStrokeAdaptiveIconDrawable || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && src is Api33)) {
                return src
            }
            return runCatching {
                val mono = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) cloneLayer(src.monochrome) else null
                create(cloneLayer(src.background), cloneLayer(src.foreground), mono).also { copyCommonState(src, it) }
            }.getOrDefault(src)
        }

        fun stripStroke(src: Drawable, resources: Resources? = null): Drawable = when (src) {
            is AdaptiveIconDrawable -> from(src)
            is AdaptiveForegroundLayerDrawable -> {
                val inner = src.foregroundDrawable
                val stripped = stripStroke(inner, resources)
                if (stripped !== inner) AdaptiveForegroundLayerDrawable(stripped) else src
            }
            is DrawableWrapper -> {
                val inner = src.drawable
                if (inner != null) {
                    val stripped = stripStroke(inner, resources)
                    if (stripped !== inner) {
                        val copy = runCatching { src.constantState?.newDrawable()?.mutate() as? DrawableWrapper }.getOrNull()
                        if (copy != null) copy.also { it.drawable = stripped } else src
                    } else src
                } else src
            }
            is BitmapDrawable -> stripBakedMiuiStroke(src, resources) ?: src
            else -> src
        }

        private fun stripBakedMiuiStroke(src: BitmapDrawable, resources: Resources?): BitmapDrawable? {
            val bmp = src.bitmap ?: return null
            if (bmp.isRecycled || bmp.width < 32 || bmp.height < 32 || bmp.width > 1280 || bmp.height > 1280) return null
            val sw = if (bmp.config == Bitmap.Config.ARGB_8888) bmp else runCatching {
                bmp.copy(Bitmap.Config.ARGB_8888, false)
            }.getOrNull() ?: return null
            return try {
                val w = sw.width; val h = sw.height
                // 快速预检 4 条中线，95%+ 彩色/深色图标免分配整图 IntArray
                if (!quickProbeMidlines(sw, w, h)) return null
                val pixels = IntArray(w * h)
                sw.getPixels(pixels, 0, w, 0, 0, w, h)
                if (!stripBakedMiuiStrokePixels(pixels, w, h)) return null
                val out = createBitmap(w, h)
                out.density = bmp.density
                out.setPixels(pixels, 0, w, 0, 0, w, h)
                BitmapDrawable(resources ?: Resources.getSystem(), out).apply {
                    copyCommonState(src, this)
                    gravity = src.gravity
                    setTileModeXY(src.tileModeX, src.tileModeY)
                    isFilterBitmap = true
                    setAntiAlias(true)
                }
            } catch (_: Throwable) {
                null
            } finally {
                if (sw !== bmp && !sw.isRecycled) sw.recycle()
            }
        }

        private fun luma(argb: Int): Int {
            val r = (argb ushr 16) and 0xFF
            val g = (argb ushr 8) and 0xFF
            val b = argb and 0xFF
            return (r * 77 + g * 150 + b * 29) ushr 8
        }

        private fun chroma(argb: Int): Int {
            val r = (argb ushr 16) and 0xFF
            val g = (argb ushr 8) and 0xFF
            val b = argb and 0xFF
            return max(r, max(g, b)) - min(r, min(g, b))
        }

        private fun probeLine(
            maxStrokeWidth: Int,
            interiorOffset: Int,
            steps: Int,
            pixelAt: (Int) -> Int,
        ): Int {
            var firstOpaque = -1
            for (s in 0 until steps) {
                if ((pixelAt(s) ushr 24) >= 200) { firstOpaque = s; break }
            }
            // 必须存在外部透明留白（firstOpaque >= 1），避免误伤满铺方形白底图标的原生边框
            if (firstOpaque < 1 || firstOpaque + interiorOffset + 2 >= steps) return 0
            val inner = pixelAt(firstOpaque + interiorOffset)
            if ((inner ushr 24) < 245) return 0
            val innerLuma = luma(inner)
            if (innerLuma < 224 || chroma(inner) > 16) return 0

            var minBorderLuma = 255
            var strokeHits = 0
            for (k in 0 until maxStrokeWidth) {
                val p = pixelAt(firstOpaque + k)
                if ((p ushr 24) < 200) continue
                if (chroma(p) > 20) return 0
                val lv = luma(p)
                if (lv < minBorderLuma) minBorderLuma = lv
                if ((innerLuma - lv) in 12..96) strokeHits++
            }
            return if (strokeHits >= 1 && (innerLuma - minBorderLuma) in 14..96) inner else 0
        }

        private fun quickProbeMidlines(bmp: Bitmap, w: Int, h: Int): Boolean {
            val maxStroke = (min(w, h) / 48).coerceIn(2, 8)
            val offset = maxStroke + 3
            val midX = w / 2; val midY = h / 2
            val s0 = probeLine(maxStroke, offset, w / 2) { bmp.getPixel(it, midY) }
            if (s0 == 0) return false
            val s1 = probeLine(maxStroke, offset, w / 2) { bmp.getPixel(w - 1 - it, midY) }
            if (s1 == 0) return false
            val s2 = probeLine(maxStroke, offset, h / 2) { bmp.getPixel(midX, it) }
            if (s2 == 0) return false
            val s3 = probeLine(maxStroke, offset, h / 2) { bmp.getPixel(midX, h - 1 - it) }
            return s3 != 0
        }

        /**
         * 检测并消除 MIUI `IconCustomizer` 预烘焙在浅色/白色图标**外轮廓**的细灰描边（如 `#CECECE`）。
         * - 仅从图像外围泛洪标记外部透明区，绝不污染图标内部镂空孔洞；
         * - 校验四边内侧底色一致性（拒绝渐变白底误涂），仅修复外缘细灰带及 8 邻域半透明 AA 边。
         */
        internal fun stripBakedMiuiStrokePixels(pixels: IntArray, w: Int, h: Int): Boolean {
            if (w < 32 || h < 32 || pixels.size < w * h) return false
            val maxStrokeWidth = (min(w, h) / 48).coerceIn(2, 8)
            val interiorOffset = maxStrokeWidth + 3
            val midX = w / 2; val midY = h / 2

            val samples = intArrayOf(
                probeLine(maxStrokeWidth, interiorOffset, w / 2) { pixels[midY * w + it] },
                probeLine(maxStrokeWidth, interiorOffset, w / 2) { pixels[midY * w + (w - 1 - it)] },
                probeLine(maxStrokeWidth, interiorOffset, h / 2) { pixels[it * w + midX] },
                probeLine(maxStrokeWidth, interiorOffset, h / 2) { pixels[(h - 1 - it) * w + midX] },
            )
            if (samples.any { it == 0 }) return false

            var minSampleLuma = 255; var maxSampleLuma = 0
            var avgR = 0; var avgG = 0; var avgB = 0
            for (c in samples) {
                val lv = luma(c)
                if (lv < minSampleLuma) minSampleLuma = lv
                if (lv > maxSampleLuma) maxSampleLuma = lv
                avgR += (c ushr 16) and 0xFF
                avgG += (c ushr 8) and 0xFF
                avgB += c and 0xFF
            }
            // 拒绝强渐变背景误伤
            if (maxSampleLuma - minSampleLuma > 14) return false

            val fillR = avgR / 4; val fillG = avgG / 4; val fillB = avgB / 4
            val fillLuma = (fillR * 77 + fillG * 150 + fillB * 29) ushr 8

            // 1. 仅从四边边界 BFS 标记外部透明区域（a < 180），屏蔽图标内部镂空孔洞
            val total = w * h
            val inf = (maxStrokeWidth + 2).toByte()
            val dist = ByteArray(total) { inf }
            val queue = IntArray(total)
            var head = 0; var tail = 0
            fun seedExterior(idx: Int) {
                if ((pixels[idx] ushr 24) < 180 && dist[idx] != 0.toByte()) {
                    dist[idx] = 0
                    queue[tail++] = idx
                }
            }
            for (x in 0 until w) { seedExterior(x); seedExterior((h - 1) * w + x) }
            for (y in 1 until h - 1) { seedExterior(y * w); seedExterior(y * w + w - 1) }
            while (head < tail) {
                val idx = queue[head++]
                val x = idx % w; val y = idx / w
                if (x > 0) seedExterior(idx - 1)
                if (x + 1 < w) seedExterior(idx + 1)
                if (y > 0) seedExterior(idx - w)
                if (y + 1 < h) seedExterior(idx + w)
            }

            // 2. 两趟曼哈顿距离变换（仅从外部透明区向内传播，上限 maxStrokeWidth + 1）
            for (y in 0 until h) {
                val row = y * w
                for (x in 0 until w) {
                    val i = row + x
                    var d = dist[i].toInt()
                    if (d == 0) continue
                    if (y > 0) d = min(d, dist[i - w].toInt() + 1)
                    if (x > 0) d = min(d, dist[i - 1].toInt() + 1)
                    dist[i] = min(d, inf.toInt()).toByte()
                }
            }
            for (y in h - 1 downTo 0) {
                val row = y * w
                for (x in w - 1 downTo 0) {
                    val i = row + x
                    var d = dist[i].toInt()
                    if (d == 0) continue
                    if (y + 1 < h) d = min(d, dist[i + w].toInt() + 1)
                    if (x + 1 < w) d = min(d, dist[i + 1].toInt() + 1)
                    dist[i] = min(d, inf.toInt()).toByte()
                }
            }

            // 3. 消除外缘中性灰描边及 8 邻域半透明抗锯齿灰晕
            var modified = false
            val maxDist = maxStrokeWidth + 1
            for (y in 0 until h) {
                val row = y * w
                for (x in 0 until w) {
                    val i = row + x
                    val p = pixels[i]
                    val a = p ushr 24
                    if (a == 0) continue
                    val d = dist[i].toInt()
                    val nearOuter = d in 1..maxDist || (d == 0 && hasDist1Neighbor8(dist, w, h, x, y))
                    if (!nearOuter) continue
                    val lv = luma(p)
                    if (chroma(p) <= 22 && (fillLuma - lv) in 6..110) {
                        pixels[i] = (a shl 24) or (fillR shl 16) or (fillG shl 8) or fillB
                        modified = true
                    }
                }
            }
            return modified
        }

        private fun hasDist1Neighbor8(dist: ByteArray, w: Int, h: Int, x: Int, y: Int): Boolean {
            val y0 = max(0, y - 1); val y1 = min(h - 1, y + 1)
            val x0 = max(0, x - 1); val x1 = min(w - 1, x + 1)
            for (ny in y0..y1) {
                val row = ny * w
                for (nx in x0..x1) {
                    if ((nx != x || ny != y) && dist[row + nx].toInt() == 1) return true
                }
            }
            return false
        }
    }
}

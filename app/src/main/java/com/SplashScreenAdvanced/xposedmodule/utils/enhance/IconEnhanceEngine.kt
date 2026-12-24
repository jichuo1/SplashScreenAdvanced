package com.SplashScreenAdvanced.xposedmodule.utils.enhance

import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.AnimatedVectorDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.DrawableWrapper
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.VectorDrawable
import android.os.SystemClock
import com.SplashScreenAdvanced.xposedmodule.data.preference.Preferences
import com.SplashScreenAdvanced.xposedmodule.hook.utils.ReflectCache
import com.SplashScreenAdvanced.xposedmodule.hook.utils.RemotePreferences.get
import com.SplashScreenAdvanced.xposedmodule.utils.XMLog
import com.SplashScreenAdvanced.xposedmodule.utils.sr.NcnnSr
import kotlin.math.min

/**
 * 启动遮罩图标超分与抗锯齿引擎（实时 + 离线统一内核）。
 *
 * 档位差异化设计（每一档均有明确算法跃升，拒绝仅微调锐化系数）：
 * - **1 · 标准**：真实位图像素提取 + 抗振铃 Catmull-Rom 上采样 + 轻度 FXAA + CAS(0.35)；矢量走地基修复零开销。
 * - **2 · 高质量**：位图走 EEDI 边缘定向超分 + 定向 FXAA(0.70) + CAS(0.55)；矢量/自适应开启 **2× SSAA** 超采样抗锯齿。
 * - **3 · 极致**：低分位图走两阶边缘导向重建（2× EEDI 轮廓重构 → 抗振铃收敛）+ 完整 FXAA(0.92) + 强 CAS(0.80)；
 *   矢量/自适应开启 **2× SSAA**（上限 896px）+ 精细 CAS 收口；已达标位图同样执行 FXAA 消除原生锯齿。
 * - **离线工厂**：ncnn/Vulkan Waifu2x 多趟 2× NN 超分（带透明缘 RGB 外扩与边缘定向 Alpha 重建）+ 区域 SSAA 收敛。
 */
internal object IconEnhanceEngine {

    internal data class TierSpec(
        val budgetMs: Long,
        val directionalWeight: Float,
        val antiRinging: Float,
        val aaUpscale: Float,
        val aaNative: Float,
        val casUpscale: Float,
        val casNative: Float,
        val vectorSsaaMaxPx: Int,
        val vectorCas: Float,
        val twoStageSr: Boolean,
    )

    internal fun tierSpec(level: Int): TierSpec = when (level) {
        1 -> TierSpec(
            budgetMs = 16L,
            directionalWeight = 0f,
            antiRinging = 0.85f,
            aaUpscale = 0.35f,
            aaNative = 0.35f,
            casUpscale = 0.35f,
            casNative = 0.16f,
            vectorSsaaMaxPx = 0,
            vectorCas = 0f,
            twoStageSr = false,
        )
        2 -> TierSpec(
            budgetMs = 32L,
            directionalWeight = 0.65f,
            antiRinging = 0.92f,
            aaUpscale = 0.72f,
            aaNative = 0.72f,
            casUpscale = 0.56f,
            casNative = 0.30f,
            vectorSsaaMaxPx = 960,
            vectorCas = 0.10f,
            twoStageSr = false,
        )
        else -> TierSpec(
            budgetMs = 55L,
            directionalWeight = 0.90f,
            antiRinging = 0.96f,
            aaUpscale = 0.92f,
            aaNative = 0.92f,
            casUpscale = 0.80f,
            casNative = 0.45f,
            vectorSsaaMaxPx = 1152,
            vectorCas = 0.22f,
            twoStageSr = true,
        )
    }

    private const val CACHE_MAX_ENTRIES = 24
    private const val OFFLINE_LEVEL = 3
    private const val ADAPTIVE_VIEW_PORT_SCALE = 2f / 3f

    private val cacheLock = Any()
    private val cache = object : LinkedHashMap<String, Bitmap>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Bitmap>): Boolean = size > CACHE_MAX_ENTRIES
    }

    private val level: Int get() = Preferences.Icon.ENHANCE_LEVEL.get()

    fun enhance(
        src: Drawable,
        targetSize: Int,
        cacheKey: String,
        resources: Resources? = null,
    ): Drawable? {
        if (targetSize <= 0) return null
        val lv = level
        if (lv <= 0) return null

        val spec = tierSpec(lv)
        val vectorSource = isPureVector(src)
        // 标准档(lv=1) 矢量交给地基修复零开销；高质量/极致档(lv>=2) 对矢量/自适应启用 2× SSAA 抗锯齿
        if (vectorSource && spec.vectorSsaaMaxPx <= 0) return null

        val res = resources ?: Resources.getSystem()
        val key = "$cacheKey|$targetSize|$lv"
        synchronized(cacheLock) { cache[key] }?.takeUnless { it.isRecycled }?.let {
            return makeFilteredDrawable(res, it)
        }

        val input = src.copyForRendering() ?: return null
        val bitmap = runCatching { render(input, targetSize, lv, budgeted = true) }
            .onFailure { XMLog.e(t = it) { "IconEnhanceEngine: render failed" } }
            .getOrNull() ?: return null

        synchronized(cacheLock) { cache[key] = bitmap }
        return makeFilteredDrawable(res, bitmap)
    }

    fun clearCache() = synchronized(cacheLock) { cache.clear() }

    fun enhanceOffline(
        drawable: Drawable,
        targetSize: Int,
        scratch: Resampler.Scratch? = null,
        useGpu: Boolean = true,
    ): Bitmap? = runCatching {
        if (targetSize <= 0) return@runCatching null
        render(drawable, targetSize, OFFLINE_LEVEL, budgeted = false, scratch = scratch, useGpu = useGpu)
    }.getOrNull()

    /**
     * 读取 Drawable 的**真实像素尺寸**，避免 `BitmapDrawable.getIntrinsicWidth()` 受屏幕密度缩放夸大，
     * 导致低分辨率 PNG（如 xhdpi 144px）在 560dpi 屏幕上被误判为高分辨率而先遭双线性预模糊。
     */
    internal fun resolveNativePixelSize(drawable: Drawable): Int = when (val d = unwrapLayer(drawable)) {
        is BitmapDrawable -> {
            val bmp = d.bitmap
            if (bmp != null && !bmp.isRecycled) maxOf(bmp.width, bmp.height)
            else maxOf(d.intrinsicWidth, d.intrinsicHeight)
        }
        is AdaptiveIconDrawable -> {
            val fgUnwrapped = d.foreground?.let { unwrapLayer(it) }
            // 前景为矢量/颜色/渐变时不应退化到低分位图背景的像素尺寸，避免矢量前景被降采模糊
            if (fgUnwrapped != null && isScalableLayer(fgUnwrapped)) {
                -1
            } else {
                val fg = fgUnwrapped?.let { resolveLayerPixels(it) } ?: -1
                val bg = d.background?.let { resolveLayerPixels(it) } ?: -1
                val layerPx = when {
                    fg > 0 -> fg
                    bg > 0 -> bg
                    else -> -1
                }
                if (layerPx > 0) (layerPx * ADAPTIVE_VIEW_PORT_SCALE).toInt().coerceAtLeast(1)
                else maxOf(d.intrinsicWidth, d.intrinsicHeight).takeIf { it > 0 } ?: -1
            }
        }
        else -> maxOf(d.intrinsicWidth, d.intrinsicHeight)
    }

    private fun isScalableLayer(layer: Drawable): Boolean =
        layer is VectorDrawable || layer is AnimatedVectorDrawable || layer is ColorDrawable || layer is GradientDrawable

    private fun resolveLayerPixels(layer: Drawable): Int = when (val d = unwrapLayer(layer)) {
        is BitmapDrawable -> d.bitmap?.takeUnless { it.isRecycled }?.let { maxOf(it.width, it.height) } ?: -1
        is VectorDrawable, is AnimatedVectorDrawable, is ColorDrawable, is GradientDrawable -> -1
        else -> maxOf(d.intrinsicWidth, d.intrinsicHeight)
    }

    private fun render(
        src: Drawable,
        targetSize: Int,
        lv: Int,
        budgeted: Boolean,
        scratch: Resampler.Scratch? = null,
        useGpu: Boolean = Preferences.Icon.ENHANCE_GPU.get(),
    ): Bitmap? {
        val spec = tierSpec(lv)
        val deadline = if (budgeted) SystemClock.uptimeMillis() + spec.budgetMs else Long.MAX_VALUE
        val vectorSource = isPureVector(src)
        val nativePixels = if (vectorSource) -1 else resolveNativePixelSize(src)
        val needsUpscale = !vectorSource && nativePixels in 1 until targetSize

        val rasterSize = when {
            vectorSource -> if (spec.vectorSsaaMaxPx > targetSize) min(targetSize * 2, spec.vectorSsaaMaxPx) else targetSize
            nativePixels <= 0 -> targetSize
            else -> min(nativePixels, targetSize)
        }.coerceAtLeast(1)

        // 1. 离线 NN 学习型超分（ncnn/Vulkan Waifu2x，支持极小图两趟 2× 迭代 + 区域 SSAA 收敛）
        if (!budgeted && needsUpscale && useGpu) {
            enhanceLearned(src, rasterSize, targetSize, scratch)?.let { return it }
        }

        val aa = when {
            vectorSource -> 0f
            needsUpscale -> spec.aaUpscale
            else -> spec.aaNative
        }
        val cas = when {
            vectorSource -> spec.vectorCas
            needsUpscale -> spec.casUpscale
            else -> spec.casNative
        }

        // 2. GPU AGSL 离屏管线（API 33+，含极致档 2-stage EEDI 级联）
        if (useGpu) {
            GpuResampler.enhance(
                src = src,
                rasterSize = rasterSize,
                dstSize = targetSize,
                directionalWeight = spec.directionalWeight,
                antiRinging = spec.antiRinging,
                aaStrength = aa,
                casStrength = cas,
                deadline = deadline,
                twoStage = spec.twoStageSr,
            )?.let { return it }
        }

        // 3. CPU 完整同构管线（API 31–32 或 GPU 回退）
        if (SystemClock.uptimeMillis() >= deadline) return null
        var pixels = Resampler.rasterize(src, rasterSize) ?: return null
        if (SystemClock.uptimeMillis() >= deadline) return null

        pixels = Resampler.premultiply(pixels)
        if (SystemClock.uptimeMillis() >= deadline) return null

        var curSize = rasterSize
        if (needsUpscale) {
            // 极致档极低分位图两阶重建：先 2× 边缘定向锐化重构，再收敛/上采样至目标尺寸
            if (spec.twoStageSr && curSize <= 320 && curSize * 3 <= targetSize * 2 && curSize * 2 != targetSize) {
                val mid = curSize * 2
                pixels = Resampler.upscaleDirectional(pixels, curSize, curSize, mid, mid, spec.directionalWeight, spec.antiRinging, scratch)
                if (SystemClock.uptimeMillis() >= deadline) return null
                pixels = Resampler.fxaaAndCas(pixels, mid, mid, aaStrength = 0.5f, casStrength = 0.4f, scratch = scratch)
                curSize = mid
            }
            if (SystemClock.uptimeMillis() >= deadline) return null
            pixels = if (curSize < targetSize) {
                Resampler.upscaleDirectional(pixels, curSize, curSize, targetSize, targetSize, spec.directionalWeight, spec.antiRinging, scratch)
            } else {
                Resampler.downsampleArea(pixels, curSize, curSize, targetSize, targetSize)
            }
        } else if (curSize > targetSize) {
            // 矢量/自适应 2× SSAA 区域降采样收敛
            pixels = Resampler.downsampleArea(pixels, curSize, curSize, targetSize, targetSize)
        }

        if (SystemClock.uptimeMillis() >= deadline) return null
        if ((aa > 0f || cas > 0f) && SystemClock.uptimeMillis() < deadline) {
            pixels = Resampler.fxaaAndCas(pixels, targetSize, targetSize, aa, cas, scratch)
        }
        if (SystemClock.uptimeMillis() >= deadline) return null
        pixels = Resampler.unpremultiply(pixels)
        return Resampler.toBitmap(pixels, targetSize)
    }

    /**
     * 离线 NN 超分：支持最多两趟 Waifu2x 2× 推理（极小图标 96/128px → 192/256px → 384/512px），
     * 保持真实输入分辨率不先降采；输出高于目标尺寸时走 [Resampler.downsampleArea] 获得额外 SSAA 抗锯齿，最后轻度 CAS 收口。
     */
    private fun enhanceLearned(
        src: Drawable,
        rasterSize: Int,
        targetSize: Int,
        scratch: Resampler.Scratch?,
    ): Bitmap? {
        if (!NcnnSr.isReady || rasterSize > 320) return null
        val inSize = rasterSize.coerceAtLeast(16)
        val pixels = Resampler.rasterize(src, inSize) ?: return null
        var current = Resampler.toBitmap(pixels, inSize)
        var passes = 0
        while (current.width < targetSize && passes < 2 && current.width <= 320) {
            val next = NcnnSr.enhance(current)
            current.recycle()
            if (next == null) return null
            current = next
            passes++
        }
        if (passes == 0) {
            current.recycle()
            return null
        }
        val outSize = current.width
        val opx = IntArray(outSize * outSize).also { current.getPixels(it, 0, outSize, 0, 0, outSize, outSize) }
        current.recycle()
        var work = Resampler.premultiply(opx)
        work = when {
            outSize > targetSize -> Resampler.downsampleArea(work, outSize, outSize, targetSize, targetSize)
            outSize < targetSize -> Resampler.upscaleDirectional(work, outSize, outSize, targetSize, targetSize, 0.75f, 0.95f, scratch)
            else -> work
        }
        work = Resampler.fxaaAndCas(work, targetSize, targetSize, aaStrength = 0.25f, casStrength = 0.22f, scratch = scratch)
        work = Resampler.unpremultiply(work)
        return Resampler.toBitmap(work, targetSize)
    }

    private fun makeFilteredDrawable(res: Resources, bitmap: Bitmap): BitmapDrawable =
        BitmapDrawable(res, bitmap).apply {
            isFilterBitmap = true
            setAntiAlias(true)
        }

    internal fun isPureVector(drawable: Drawable): Boolean = when (val d = unwrapLayer(drawable)) {
        is AdaptiveIconDrawable -> {
            val fg = d.foreground?.let { unwrapLayer(it) }
            val bg = d.background?.let { unwrapLayer(it) }
            val fgVec = fg != null && fg.isVectorDrawable()
            val bgOk = bg == null || bg.isVectorDrawable() || bg is ColorDrawable || bg is GradientDrawable
            fgVec && bgOk
        }
        else -> d.isVectorDrawable()
    }

    private fun Drawable.isVectorDrawable(): Boolean = this is VectorDrawable || this is AnimatedVectorDrawable

    private fun unwrapLayer(drawable: Drawable): Drawable = when {
        drawable is AdaptiveIconDrawable || drawable is VectorDrawable || drawable is BitmapDrawable -> drawable
        drawable is com.SplashScreenAdvanced.xposedmodule.wrapper.AdaptiveForegroundLayerDrawable -> unwrapLayer(drawable.foregroundDrawable)
        drawable is DrawableWrapper && drawable.drawable != null -> unwrapLayer(drawable.drawable!!)
        else -> ReflectCache.getField<Drawable>(drawable, "mForegroundDrawable")?.let(::unwrapLayer) ?: drawable
    }
}

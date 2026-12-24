package com.SplashScreenAdvanced.xposedmodule.utils.enhance

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import androidx.core.graphics.createBitmap
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * 启动遮罩图标的超分与抗锯齿 CPU 内核（与 [GpuResampler] 算法同构，零额外依赖）。
 *
 * - **透明缘外扩 (`bleedTransparentEdges`)**：将不透明邻居色扩散至透明像素，彻底杜绝边缘黑边；
 * - **边缘定向抗振铃超分 (`upscaleDirectional`)**：Catmull-Rom + 局部 2×2 极值防振铃 + 梯度切线定向插值，
 *   消除斜线与曲线的阶梯锯齿；
 * - **高质量区域降采样 (`downsampleArea`)**：支持任意非整数比例（含 2× SSAA 收敛与多阶超分收敛）；
 * - **融合抗锯齿与对比度自适应锐化 (`fxaaAndCas`)**：定向 FXAA 平滑锯齿 + AMD CAS 局部极值防过冲锐化。
 */
internal object Resampler {

    internal class Scratch {
        private var buf1 = IntArray(0)
        private var buf2 = IntArray(0)
        fun ensureScratch1(size: Int): IntArray = if (buf1.size >= size) buf1 else IntArray(size).also { buf1 = it }
        fun ensureScratch2(size: Int): IntArray = if (buf2.size >= size) buf2 else IntArray(size).also { buf2 = it }
    }

    private const val PHASES = 32
    private val MITCHELL_LUT by lazy { buildCubicLut(1f / 3f, 1f / 3f) }
    private val CATMULL_LUT by lazy { buildCubicLut(0f, 0.5f) }

    private fun buildCubicLut(b: Float, c: Float): Array<FloatArray> = Array(PHASES) { phase ->
        val frac = phase / PHASES.toFloat()
        val w = FloatArray(4) { k -> cubicWeight((k - 1) - frac, b, c) }
        var sum = 0f
        for (v in w) sum += v
        if (sum != 0f) for (i in w.indices) w[i] /= sum
        w
    }

    private fun cubicWeight(x: Float, b: Float, c: Float): Float {
        val ax = abs(x)
        return when {
            ax < 1f -> ((12f - 9f * b - 6f * c) * ax * ax * ax + (-18f + 12f * b + 6f * c) * ax * ax + (6f - 2f * b)) / 6f
            ax < 2f -> ((-b - 6f * c) * ax * ax * ax + (6f * b + 30f * c) * ax * ax + (-12f * b - 48f * c) * ax + (8f * b + 24f * c)) / 6f
            else -> 0f
        }
    }

    fun premultiply(src: IntArray): IntArray {
        for (i in src.indices) {
            val p = src[i]
            val a = p ushr 24
            src[i] = when (a) {
                255 -> p
                0 -> 0
                else -> (a shl 24) or
                    ((((p shr 16) and 0xFF) * a / 255) shl 16) or
                    ((((p shr 8) and 0xFF) * a / 255) shl 8) or
                    ((p and 0xFF) * a / 255)
            }
        }
        return src
    }

    fun unpremultiply(src: IntArray): IntArray {
        for (i in src.indices) {
            val p = src[i]
            val a = p ushr 24
            if (a != 255 && a != 0) {
                val r = (((p shr 16) and 0xFF) * 255 / a).coerceAtMost(255)
                val g = (((p shr 8) and 0xFF) * 255 / a).coerceAtMost(255)
                val b = ((p and 0xFF) * 255 / a).coerceAtMost(255)
                src[i] = (a shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return src
    }

    /**
     * 透明边缘颜色外扩（在直通域上运行）：
     * 对邻近不透明像素的透明像素填充邻居平均 RGB（保持 alpha=0），防止后续滤波产生黑边。
     */
    fun bleedTransparentEdges(src: IntArray, w: Int, h: Int, passes: Int = 2, scratch: Scratch? = null): IntArray {
        if (w <= 1 || h <= 1 || passes <= 0) return src
        val total = w * h
        var cur = src
        var tmp = scratch?.ensureScratch1(total) ?: IntArray(total)
        val dx = intArrayOf(-1, 0, 1, -1, 1, -1, 0, 1)
        val dy = intArrayOf(-1, -1, -1, 0, 0, 1, 1, 1)
        repeat(passes) {
            var changed = false
            for (y in 0 until h) {
                val row = y * w
                for (x in 0 until w) {
                    val idx = row + x
                    val p = cur[idx]
                    if ((p ushr 24) != 0 || (p and 0x00FFFFFF) != 0) {
                        tmp[idx] = p
                        continue
                    }
                    var sr = 0; var sg = 0; var sb = 0; var cnt = 0
                    for (k in 0 until 8) {
                        val nx = x + dx[k]; val ny = y + dy[k]
                        if (nx !in 0 until w || ny !in 0 until h) continue
                        val np = cur[ny * w + nx]
                        if ((np ushr 24) > 0 || (np and 0x00FFFFFF) != 0) {
                            sr += (np shr 16) and 0xFF
                            sg += (np shr 8) and 0xFF
                            sb += np and 0xFF
                            cnt++
                        }
                    }
                    if (cnt > 0) {
                        tmp[idx] = ((sr / cnt) shl 16) or ((sg / cnt) shl 8) or (sb / cnt)
                        changed = true
                    } else {
                        tmp[idx] = 0
                    }
                }
            }
            if (!changed) return cur
            System.arraycopy(tmp, 0, src, 0, total)
            cur = src
        }
        return src
    }

    /** 经典 4-tap Mitchell 分离上采样（保留兼容契约与单测）。 */
    fun upscaleMitchell(
        src: IntArray,
        srcW: Int,
        srcH: Int,
        dstW: Int,
        dstH: Int,
        scratch: Scratch? = null,
    ): IntArray = upscaleSeparableCubic(src, srcW, srcH, dstW, dstH, MITCHELL_LUT, antiRinging = false, scratch = scratch)

    /**
     * 边缘定向 + 局部抗振铃超分上采样（支持预乘域输入）。
     *
     * - [directionalWeight] == 0f：退化为高速抗振铃 Catmull-Rom（标准档）；
     * - [directionalWeight] > 0f：对每个目标像素计算源 2×2/3×3 梯度切线方向，沿边缘切线加权定向插值，
     *   并用源 2×2 邻域极值钳位彻底消除振铃（高质量/极致档）。
     */
    fun upscaleDirectional(
        src: IntArray,
        srcW: Int,
        srcH: Int,
        dstW: Int,
        dstH: Int,
        directionalWeight: Float = 0.7f,
        antiRinging: Float = 0.9f,
        scratch: Scratch? = null,
    ): IntArray {
        if (srcW == dstW && srcH == dstH) return src.copyOf()
        if (directionalWeight <= 0f) {
            return upscaleSeparableCubic(src, srcW, srcH, dstW, dstH, CATMULL_LUT, antiRinging = antiRinging > 0f, scratch = scratch)
        }
        // 有定向插值时由下方 2D 局部 2×2 clampToQuad 连续控制 antiRinging，避免 1D 强钳位破坏档位梯度
        val bicubic = upscaleSeparableCubic(src, srcW, srcH, dstW, dstH, CATMULL_LUT, antiRinging = false, scratch = scratch)

        val scaleX = srcW.toFloat() / dstW
        val scaleY = srcH.toFloat() / dstH
        val lastX = srcW - 1
        val lastY = srcH - 1
        val dw = directionalWeight.coerceIn(0f, 1f)
        val ar = antiRinging.coerceIn(0f, 1f)

        for (y in 0 until dstH) {
            val cy = (y + 0.5f) * scaleY - 0.5f
            val by = floor(cy).toInt()
            val fy = (cy - by).coerceIn(0f, 1f)
            val y0 = by.coerceIn(0, lastY)
            val y1 = (by + 1).coerceIn(0, lastY)
            val row0 = y0 * srcW
            val row1 = y1 * srcW
            val outRow = y * dstW

            for (x in 0 until dstW) {
                val cx = (x + 0.5f) * scaleX - 0.5f
                val bx = floor(cx).toInt()
                val fx = (cx - bx).coerceIn(0f, 1f)
                val x0 = bx.coerceIn(0, lastX)
                val x1 = (bx + 1).coerceIn(0, lastX)

                val p00 = src[row0 + x0]
                val p10 = src[row0 + x1]
                val p01 = src[row1 + x0]
                val p11 = src[row1 + x1]

                var base = bicubic[outRow + x]
                // 2D 局部 2x2 极值防振铃钳位
                if (ar > 0f) {
                    base = clampToQuad(base, p00, p10, p01, p11, ar)
                }

                // 对角一致性检测（DCCI / EEDI 风格）：优先沿低方差对角切线插值，消除斜线锯齿
                val dMain = pixelDiff(p00, p11)
                val dAnti = pixelDiff(p10, p01)
                val edgeContrast = abs(dMain - dAnti)
                if (edgeContrast > 20) {
                    val strength = min(dw, (edgeContrast - 20f) / 140f * dw)
                    val diag = if (dMain < dAnti) {
                        val t = (fx + fy) * 0.5f
                        lerpPixel(p00, p11, t)
                    } else {
                        val t = (fx + (1f - fy)) * 0.5f
                        lerpPixel(p01, p10, t)
                    }
                    base = lerpPixel(base, diag, strength)
                }
                bicubic[outRow + x] = base
            }
        }
        return bicubic
    }

    /** 任意比例区域平均降采样（2× SSAA 及多阶超分收敛的通用无锯齿实现，输入须为预乘域）。 */
    fun downsampleArea(src: IntArray, srcW: Int, srcH: Int, dstW: Int, dstH: Int): IntArray {
        if (srcW <= 0 || srcH <= 0 || dstW <= 0 || dstH <= 0) return IntArray(0)
        if (srcW == dstW && srcH == dstH) return src.copyOf()
        // 仅正方形整数倍走 boxDownsample 快速路径，非正方形走下方通用区域平均
        if (srcW == srcH && dstW == dstH && srcW % dstW == 0) {
            return boxDownsample(src, srcW / dstW, dstW)
        }
        val out = IntArray(dstW * dstH)
        val scaleX = srcW.toFloat() / dstW
        val scaleY = srcH.toFloat() / dstH
        for (y in 0 until dstH) {
            val yStart = y * scaleY
            val yEnd = (y + 1) * scaleY
            val iy0 = floor(yStart).toInt().coerceIn(0, srcH - 1)
            val iy1 = floor(yEnd - 1e-4f).toInt().coerceIn(iy0, srcH - 1)
            val outOff = y * dstW
            for (x in 0 until dstW) {
                val xStart = x * scaleX
                val xEnd = (x + 1) * scaleX
                val ix0 = floor(xStart).toInt().coerceIn(0, srcW - 1)
                val ix1 = floor(xEnd - 1e-4f).toInt().coerceIn(ix0, srcW - 1)
                var sa = 0f; var sr = 0f; var sg = 0f; var sb = 0f; var sw = 0f
                for (sy in iy0..iy1) {
                    val wy = min(yEnd, (sy + 1).toFloat()) - max(yStart, sy.toFloat())
                    val row = sy * srcW
                    for (sx in ix0..ix1) {
                        val wx = min(xEnd, (sx + 1).toFloat()) - max(xStart, sx.toFloat())
                        val wt = wx * wy
                        val p = src[row + sx]
                        sa += (p ushr 24) * wt
                        sr += ((p shr 16) and 0xFF) * wt
                        sg += ((p shr 8) and 0xFF) * wt
                        sb += (p and 0xFF) * wt
                        sw += wt
                    }
                }
                val inv = if (sw > 0f) 1f / sw else 0f
                out[outOff + x] = packPremul(sa * inv, sr * inv, sg * inv, sb * inv)
            }
        }
        return out
    }

    fun boxDownsample(src: IntArray, factor: Int, dstSize: Int): IntArray {
        val srcW = dstSize * factor
        val n = factor * factor
        val half = n / 2
        val out = IntArray(dstSize * dstSize)
        for (y in 0 until dstSize) {
            val rowBase = y * factor * srcW
            val outOff = y * dstSize
            for (x in 0 until dstSize) {
                val colBase = rowBase + x * factor
                var a = 0; var r = 0; var g = 0; var b = 0
                for (dy in 0 until factor) {
                    val off = colBase + dy * srcW
                    for (dx in 0 until factor) {
                        val p = src[off + dx]
                        a += p ushr 24
                        r += (p shr 16) and 0xFF
                        g += (p shr 8) and 0xFF
                        b += p and 0xFF
                    }
                }
                out[outOff + x] = (((a + half) / n) shl 24) or (((r + half) / n) shl 16) or
                    (((g + half) / n) shl 8) or ((b + half) / n)
            }
        }
        return out
    }

    /**
     * 融合定向 FXAA 抗锯齿 + AMD FidelityFX CAS 对比度自适应锐化（预乘域）。
     *
     * 1. FXAA 沿高对比边缘切线方向做亚像素平滑，专门压制残余斜线锯齿；
     * 2. CAS 根据 5-tap 十字邻域局部动态范围自适应分配负权重，高对比边缘自动收轻防光晕，
     *    中低对比纹理显著提锐，并严格钳位在合法预乘域 `[0, alpha]`。
     */
    fun fxaaAndCas(
        src: IntArray,
        w: Int,
        h: Int,
        aaStrength: Float,
        casStrength: Float,
        scratch: Scratch? = null,
    ): IntArray {
        val total = w * h
        if (total <= 0 || w < 3 || h < 3 || (aaStrength <= 0f && casStrength <= 0f)) return src
        var cur = src

        if (aaStrength > 0f) {
            val out = scratch?.ensureScratch1(total) ?: IntArray(total)
            val aa = aaStrength.coerceIn(0f, 1f)
            System.arraycopy(cur, 0, out, 0, total)
            for (y in 1 until h - 1) {
                val row = y * w
                for (x in 1 until w - 1) {
                    val idx = row + x
                    val c = cur[idx]
                    val n = cur[idx - w]; val s = cur[idx + w]
                    val l = cur[idx - 1]; val r = cur[idx + 1]
                    val nw = cur[idx - w - 1]; val ne = cur[idx - w + 1]
                    val sw = cur[idx + w - 1]; val se = cur[idx + w + 1]

                    val lC = luma(c); val lN = luma(n); val lS = luma(s); val lL = luma(l); val lR = luma(r)
                    val lMin = min(lC, min(min(lN, lS), min(lL, lR)))
                    val lMax = max(lC, max(max(lN, lS), max(lL, lR)))
                    val range = lMax - lMin
                    if (range < max(12f, lMax * 0.08f)) continue

                    val lNW = luma(nw); val lNE = luma(ne); val lSW = luma(sw); val lSE = luma(se)
                    val dirX = -((lNW + lNE) - (lSW + lSE))
                    val dirY = (lNW + lSW) - (lNE + lSE)
                    val len = sqrt(dirX * dirX + dirY * dirY)
                    if (len < 6f) continue

                    // 沿切线方向采样两点均值，同时用跨边缘亚像素偏移抑制孤立阶梯
                    val nx = dirX / len
                    val ny = dirY / len
                    val sx1 = (x + nx * 0.75f).coerceIn(0f, (w - 1).toFloat())
                    val sy1 = (y + ny * 0.75f).coerceIn(0f, (h - 1).toFloat())
                    val sx2 = (x - nx * 0.75f).coerceIn(0f, (w - 1).toFloat())
                    val sy2 = (y - ny * 0.75f).coerceIn(0f, (h - 1).toFloat())
                    val pA = bilinearSample(cur, w, h, sx1, sy1)
                    val pB = bilinearSample(cur, w, h, sx2, sy2)
                    val tangentAvg = lerpPixel(pA, pB, 0.5f)
                    val crossAvg = lerpPixel(lerpPixel(n, s, 0.5f), lerpPixel(l, r, 0.5f), 0.5f)
                    val subpix = (abs(luma(crossAvg) - lC) / range).coerceIn(0f, 1f)
                    val blend = (subpix * subpix * 0.75f * aa).coerceIn(0f, 0.75f)
                    out[idx] = lerpPixel(c, tangentAvg, blend)
                }
            }
            System.arraycopy(out, 0, src, 0, total)
            cur = src
        }

        if (casStrength > 0f) {
            val out = scratch?.ensureScratch2(total) ?: IntArray(total)
            val peak = -1f / (8f - 3f * casStrength.coerceIn(0f, 1f)) // -0.125 .. -0.20
            System.arraycopy(cur, 0, out, 0, total)
            for (y in 1 until h - 1) {
                val row = y * w
                for (x in 1 until w - 1) {
                    val idx = row + x
                    val c = cur[idx]
                    val a = c ushr 24
                    if (a == 0) {
                        out[idx] = 0
                        continue
                    }
                    val n = cur[idx - w]; val s = cur[idx + w]
                    val l = cur[idx - 1]; val r = cur[idx + 1]
                    val cr = (c shr 16) and 0xFF; val cg = (c shr 8) and 0xFF; val cb = c and 0xFF
                    val nr = (n shr 16) and 0xFF; val ng = (n shr 8) and 0xFF; val nb = n and 0xFF
                    val sr = (s shr 16) and 0xFF; val sg = (s shr 8) and 0xFF; val sb = s and 0xFF
                    val lr = (l shr 16) and 0xFF; val lg = (l shr 8) and 0xFF; val lb = l and 0xFF
                    val rr = (r shr 16) and 0xFF; val rg = (r shr 8) and 0xFF; val rb = r and 0xFF

                    val lCur = (cr * 0.299f + cg * 0.587f + cb * 0.114f) / 255f
                    val lN = (nr * 0.299f + ng * 0.587f + nb * 0.114f) / 255f
                    val lS = (sr * 0.299f + sg * 0.587f + sb * 0.114f) / 255f
                    val lL = (lr * 0.299f + lg * 0.587f + lb * 0.114f) / 255f
                    val lR = (rr * 0.299f + rg * 0.587f + rb * 0.114f) / 255f
                    val minL = min(lCur, min(min(lN, lS), min(lL, lR)))
                    val maxL = max(lCur, max(max(lN, lS), max(lL, lR)))
                    val amp = sqrt((min(minL, 1f - maxL) / max(maxL, 1e-4f)).coerceIn(0f, 1f))
                    val wgt = amp * peak
                    val inv = 1f / (1f + 4f * wgt)

                    val outR = ((cr + wgt * (nr + sr + lr + rr)) * inv).coerceIn(0f, a.toFloat())
                    val outG = ((cg + wgt * (ng + sg + lg + rg)) * inv).coerceIn(0f, a.toFloat())
                    val outB = ((cb + wgt * (nb + sb + lb + rb)) * inv).coerceIn(0f, a.toFloat())
                    out[idx] = (a shl 24) or (clamp255(outR) shl 16) or (clamp255(outG) shl 8) or clamp255(outB)
                }
            }
            System.arraycopy(out, 0, src, 0, total)
        }
        return src
    }

    /** 保留旧版边缘感知 Unsharp Mask（兼容既有单测契约）。 */
    fun unsharpMask(
        src: IntArray,
        w: Int,
        h: Int,
        amount: Float,
        tau: Int,
        scratch: Scratch? = null,
    ): IntArray {
        val total = w * h
        if (amount <= 0f || tau <= 0 || total <= 0) return src
        val tmp = scratch?.ensureScratch1(total) ?: IntArray(total)
        val blur = scratch?.ensureScratch2(total) ?: IntArray(total)
        for (y in 0 until h) {
            val row = y * w
            val first = src[row]; val last = src[row + w - 1]
            for (x in 0 until w) {
                tmp[row + x] = avg3(if (x > 0) src[row + x - 1] else first, src[row + x], if (x < w - 1) src[row + x + 1] else last)
            }
        }
        for (y in 0 until h) {
            val up = (if (y > 0) y - 1 else 0) * w
            val row = y * w
            val dn = (if (y < h - 1) y + 1 else h - 1) * w
            for (x in 0 until w) blur[row + x] = avg3(tmp[up + x], tmp[row + x], tmp[dn + x])
        }
        for (i in 0 until total) {
            val p = src[i]
            val a = p ushr 24
            if (a == 0) { src[i] = 0; continue }
            val q = blur[i]
            val hr = ((p shr 16) and 0xFF) - ((q shr 16) and 0xFF)
            val hg = ((p shr 8) and 0xFF) - ((q shr 8) and 0xFF)
            val hb = (p and 0xFF) - (q and 0xFF)
            val k = amount * min(1f, ((abs(hr) + abs(hg) + abs(hb)) / 3).toFloat() / tau)
            src[i] = (a shl 24) or
                (clamp255(((p shr 16) and 0xFF) + k * hr) shl 16) or
                (clamp255(((p shr 8) and 0xFF) + k * hg) shl 8) or
                clamp255((p and 0xFF) + k * hb)
        }
        return src
    }

    private fun upscaleSeparableCubic(
        src: IntArray,
        srcW: Int,
        srcH: Int,
        dstW: Int,
        dstH: Int,
        lut: Array<FloatArray>,
        antiRinging: Boolean,
        scratch: Scratch?,
    ): IntArray {
        val lastX = srcW - 1
        val lastY = srcH - 1
        val tmp = scratch?.ensureScratch1(dstW * srcH) ?: IntArray(dstW * srcH)
        val scaleX = srcW.toFloat() / dstW
        for (y in 0 until srcH) {
            val rowOff = y * srcW
            val outOff = y * dstW
            for (x in 0 until dstW) {
                val center = (x + 0.5f) * scaleX - 0.5f
                val base = floor(center).toInt()
                val w = lut[((center - base) * PHASES).toInt().coerceIn(0, PHASES - 1)]
                var a = 0f; var r = 0f; var g = 0f; var b = 0f
                val p1 = src[rowOff + base.coerceIn(0, lastX)]
                val p2 = src[rowOff + (base + 1).coerceIn(0, lastX)]
                for (k in 0 until 4) {
                    val p = src[rowOff + (base - 1 + k).coerceIn(0, lastX)]
                    val wt = w[k]
                    a += (p ushr 24) * wt
                    r += ((p shr 16) and 0xFF) * wt
                    g += ((p shr 8) and 0xFF) * wt
                    b += (p and 0xFF) * wt
                }
                val packed = pack(a, r, g, b)
                tmp[outOff + x] = if (antiRinging) clampToPair(packed, p1, p2) else packed
            }
        }
        val out = IntArray(dstW * dstH)
        val scaleY = srcH.toFloat() / dstH
        for (y in 0 until dstH) {
            val center = (y + 0.5f) * scaleY - 0.5f
            val base = floor(center).toInt()
            val w = lut[((center - base) * PHASES).toInt().coerceIn(0, PHASES - 1)]
            val y1 = base.coerceIn(0, lastY) * dstW
            val y2 = (base + 1).coerceIn(0, lastY) * dstW
            val outOff = y * dstW
            for (x in 0 until dstW) {
                var a = 0f; var r = 0f; var g = 0f; var b = 0f
                for (k in 0 until 4) {
                    val p = tmp[(base - 1 + k).coerceIn(0, lastY) * dstW + x]
                    val wt = w[k]
                    a += (p ushr 24) * wt
                    r += ((p shr 16) and 0xFF) * wt
                    g += ((p shr 8) and 0xFF) * wt
                    b += (p and 0xFF) * wt
                }
                val packed = pack(a, r, g, b)
                out[outOff + x] = if (antiRinging) clampToPair(packed, tmp[y1 + x], tmp[y2 + x]) else packed
            }
        }
        return out
    }

    private fun clampToPair(p: Int, a: Int, b: Int): Int {
        val ca = (p ushr 24).coerceIn(min(a ushr 24, b ushr 24), max(a ushr 24, b ushr 24))
        val cr = ((p shr 16) and 0xFF).coerceIn(min((a shr 16) and 0xFF, (b shr 16) and 0xFF), max((a shr 16) and 0xFF, (b shr 16) and 0xFF))
        val cg = ((p shr 8) and 0xFF).coerceIn(min((a shr 8) and 0xFF, (b shr 8) and 0xFF), max((a shr 8) and 0xFF, (b shr 8) and 0xFF))
        val cb = (p and 0xFF).coerceIn(min(a and 0xFF, b and 0xFF), max(a and 0xFF, b and 0xFF))
        return (ca shl 24) or (min(cr, ca) shl 16) or (min(cg, ca) shl 8) or min(cb, ca)
    }

    private fun clampToQuad(p: Int, q0: Int, q1: Int, q2: Int, q3: Int, strength: Float): Int {
        fun ch(shift: Int): Int {
            val v = (p ushr shift) and 0xFF
            val v0 = (q0 ushr shift) and 0xFF; val v1 = (q1 ushr shift) and 0xFF
            val v2 = (q2 ushr shift) and 0xFF; val v3 = (q3 ushr shift) and 0xFF
            val clamped = v.coerceIn(min(min(v0, v1), min(v2, v3)), max(max(v0, v1), max(v2, v3)))
            return (v + (clamped - v) * strength + 0.5f).toInt().coerceIn(0, 255)
        }
        val a = ch(24)
        return (a shl 24) or (min(ch(16), a) shl 16) or (min(ch(8), a) shl 8) or min(ch(0), a)
    }

    private fun pixelDiff(a: Int, b: Int): Int =
        abs((a ushr 24) - (b ushr 24)) +
            abs(((a shr 16) and 0xFF) - ((b shr 16) and 0xFF)) +
            abs(((a shr 8) and 0xFF) - ((b shr 8) and 0xFF)) +
            abs((a and 0xFF) - (b and 0xFF))

    private fun luma(p: Int): Float =
        ((p shr 16) and 0xFF) * 0.299f + ((p shr 8) and 0xFF) * 0.587f + (p and 0xFF) * 0.114f + (p ushr 24) * 0.25f

    private fun lerpPixel(a: Int, b: Int, t: Float): Int {
        val it = 1f - t
        val ca = clamp255((a ushr 24) * it + (b ushr 24) * t)
        val cr = clamp255(((a shr 16) and 0xFF) * it + ((b shr 16) and 0xFF) * t).coerceAtMost(ca)
        val cg = clamp255(((a shr 8) and 0xFF) * it + ((b shr 8) and 0xFF) * t).coerceAtMost(ca)
        val cb = clamp255((a and 0xFF) * it + (b and 0xFF) * t).coerceAtMost(ca)
        return (ca shl 24) or (cr shl 16) or (cg shl 8) or cb
    }

    private fun bilinearSample(src: IntArray, w: Int, h: Int, fx: Float, fy: Float): Int {
        val x0 = floor(fx).toInt().coerceIn(0, w - 1)
        val y0 = floor(fy).toInt().coerceIn(0, h - 1)
        val x1 = (x0 + 1).coerceAtMost(w - 1)
        val y1 = (y0 + 1).coerceAtMost(h - 1)
        val tx = fx - x0; val ty = fy - y0
        val top = lerpPixel(src[y0 * w + x0], src[y0 * w + x1], tx)
        val bot = lerpPixel(src[y1 * w + x0], src[y1 * w + x1], tx)
        return lerpPixel(top, bot, ty)
    }

    private fun avg3(p0: Int, p1: Int, p2: Int): Int =
        ((((p0 ushr 24) + (p1 ushr 24) + (p2 ushr 24) + 1) / 3) shl 24) or
            (((((p0 shr 16) and 0xFF) + ((p1 shr 16) and 0xFF) + ((p2 shr 16) and 0xFF) + 1) / 3) shl 16) or
            (((((p0 shr 8) and 0xFF) + ((p1 shr 8) and 0xFF) + ((p2 shr 8) and 0xFF) + 1) / 3) shl 8) or
            ((((p0 and 0xFF) + (p1 and 0xFF) + (p2 and 0xFF) + 1) / 3))

    private fun clamp255(v: Float): Int = when {
        v <= 0f -> 0
        v >= 255f -> 255
        else -> (v + 0.5f).toInt()
    }

    private fun pack(a: Float, r: Float, g: Float, b: Float): Int =
        (clamp255(a) shl 24) or (clamp255(r) shl 16) or (clamp255(g) shl 8) or clamp255(b)

    private fun packPremul(a: Float, r: Float, g: Float, b: Float): Int {
        val ia = clamp255(a)
        return (ia shl 24) or (clamp255(r).coerceAtMost(ia) shl 16) or
            (clamp255(g).coerceAtMost(ia) shl 8) or clamp255(b).coerceAtMost(ia)
    }

    /**
     * 以给定边长将 [Drawable] 栅格化为直通 ARGB 像素数组（还原 bounds）。
     * 对正方形 [BitmapDrawable] 且尺寸一致时直接直读原像素，避免 Android Canvas 双线性预模糊。
     */
    fun rasterize(drawable: Drawable, size: Int): IntArray? = try {
        val bd = drawable as? BitmapDrawable
        val directBmp = bd?.bitmap
        if (bd != null && directBmp != null && !directBmp.isRecycled &&
            directBmp.width == size && directBmp.height == size &&
            bd.alpha == 255 && bd.colorFilter == null &&
            bd.tileModeX == null && bd.tileModeY == null
        ) {
            val sw = if (directBmp.config == Bitmap.Config.ARGB_8888) directBmp
            else directBmp.copy(Bitmap.Config.ARGB_8888, false)
            if (sw != null) {
                try {
                    return IntArray(size * size).also { sw.getPixels(it, 0, size, 0, 0, size, size) }
                } finally {
                    if (sw !== directBmp && !sw.isRecycled) sw.recycle()
                }
            }
        }
        val bitmap = createBitmap(size, size)
        val canvas = Canvas(bitmap)
        val originalBounds = Rect(drawable.bounds)
        try {
            drawable.setBounds(0, 0, size, size)
            drawable.draw(canvas)
            IntArray(size * size).also { bitmap.getPixels(it, 0, size, 0, 0, size, size) }
        } finally {
            drawable.bounds = originalBounds
            canvas.setBitmap(null)
            bitmap.recycle()
        }
    } catch (_: Throwable) {
        null
    }

    fun toBitmap(pixels: IntArray, size: Int): Bitmap =
        createBitmap(size, size).apply { setPixels(pixels, 0, size, 0, 0, size, size) }
}

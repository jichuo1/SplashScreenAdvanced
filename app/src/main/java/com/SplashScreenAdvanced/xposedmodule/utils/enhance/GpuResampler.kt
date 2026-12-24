package com.SplashScreenAdvanced.xposedmodule.utils.enhance

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.HardwareRenderer
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RenderNode
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.hardware.HardwareBuffer
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import androidx.annotation.RequiresApi
import com.SplashScreenAdvanced.xposedmodule.utils.XMLog
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * GPU 超分与抗锯齿内核（AGSL RuntimeShader + 离屏 HardwareRenderer，API 33+）。
 *
 * 相比旧版 4-pass 分离 Mitchell：
 * - 单趟 2D 边缘定向 Catmull-Rom + 局部 2×2 抗振铃（减少 1 趟 ImageReader/fence 同步开销，消除斜线锯齿）；
 * - 融合定向 FXAA + AMD CAS 自适应锐化单趟收口，并严格钳位预乘域 `rgb <= a` 杜绝亮边光晕；
 * - 原生支持矢量/自适应图标 2× SSAA 离屏高精降采样。
 */
internal object GpuResampler {

    fun prewarmAsync() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Api33GpuResampler.prewarmAsync()
        }
    }

    fun enhance(
        src: Drawable,
        rasterSize: Int,
        dstSize: Int,
        directionalWeight: Float,
        antiRinging: Float,
        aaStrength: Float,
        casStrength: Float,
        deadline: Long = Long.MAX_VALUE,
        twoStage: Boolean = false,
    ): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null
        return Api33GpuResampler.enhance(
            src, rasterSize, dstSize, directionalWeight, antiRinging, aaStrength, casStrength, deadline, twoStage,
        )
    }
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private object Api33GpuResampler {
    private const val TASK_TIMEOUT_MS = 3000L
    private const val MAX_CONSECUTIVE_FAILS = 3

    private val worker = HandlerThread("SSA-GpuResample").apply { isDaemon = true; start() }
    private val handler = Handler(worker.looper)
    private val workQueue = DeadlineWorkQueue<Bitmap>(
        SystemClock::uptimeMillis, handler::post, handler::removeCallbacks, Bitmap::recycle,
    )

    private enum class State { UNKNOWN, OK, FAILED }

    @Volatile private var state = State.UNKNOWN
    private val consecutiveFails = AtomicInteger(0)
    private val prewarmScheduled = AtomicBoolean(false)

    fun prewarmAsync() {
        if (state != State.UNKNOWN || !prewarmScheduled.compareAndSet(false, true)) return
        handler.post {
            if (state != State.UNKNOWN) return@post
            val deadline = SystemClock.uptimeMillis() + TASK_TIMEOUT_MS
            if (probe(deadline)) state = State.OK
            else if (SystemClock.uptimeMillis() < deadline) state = State.FAILED
        }
    }

    /** 单趟 2D 边缘定向 Catmull-Rom + 局部 2×2 抗振铃上采样（预乘域）。 */
    private const val EEDI_AR_SHADER = """
        uniform shader src;
        uniform float srcLen;
        uniform float dstLen;
        uniform float dirWeight;
        uniform float arStrength;

        float cr(float x) {
            float ax = abs(x);
            if (ax < 1.0) return (1.5 * ax - 2.5) * ax * ax + 1.0;
            if (ax < 2.0) return ((-0.5 * ax + 2.5) * ax - 4.0) * ax + 2.0;
            return 0.0;
        }

        half4 sampleAt(float x, float y, float last) {
            return src.eval(float2(clamp(x, 0.0, last) + 0.5, clamp(y, 0.0, last) + 0.5));
        }

        half4 main(float2 coord) {
            float scale = srcLen / dstLen;
            float2 sc = coord * scale - 0.5;
            float2 base = floor(sc);
            float2 f = clamp(sc - base, 0.0, 1.0);
            float last = srcLen - 1.0;

            float wx0 = cr(-1.0 - f.x), wx1 = cr(-f.x), wx2 = cr(1.0 - f.x), wx3 = cr(2.0 - f.x);
            float wy0 = cr(-1.0 - f.y), wy1 = cr(-f.y), wy2 = cr(1.0 - f.y), wy3 = cr(2.0 - f.y);

            half4 r0 = sampleAt(base.x - 1.0, base.y - 1.0, last) * half(wx0)
                     + sampleAt(base.x,       base.y - 1.0, last) * half(wx1)
                     + sampleAt(base.x + 1.0, base.y - 1.0, last) * half(wx2)
                     + sampleAt(base.x + 2.0, base.y - 1.0, last) * half(wx3);
            half4 r1 = sampleAt(base.x - 1.0, base.y,       last) * half(wx0)
                     + sampleAt(base.x,       base.y,       last) * half(wx1)
                     + sampleAt(base.x + 1.0, base.y,       last) * half(wx2)
                     + sampleAt(base.x + 2.0, base.y,       last) * half(wx3);
            half4 r2 = sampleAt(base.x - 1.0, base.y + 1.0, last) * half(wx0)
                     + sampleAt(base.x,       base.y + 1.0, last) * half(wx1)
                     + sampleAt(base.x + 1.0, base.y + 1.0, last) * half(wx2)
                     + sampleAt(base.x + 2.0, base.y + 1.0, last) * half(wx3);
            half4 r3 = sampleAt(base.x - 1.0, base.y + 2.0, last) * half(wx0)
                     + sampleAt(base.x,       base.y + 2.0, last) * half(wx1)
                     + sampleAt(base.x + 1.0, base.y + 2.0, last) * half(wx2)
                     + sampleAt(base.x + 2.0, base.y + 2.0, last) * half(wx3);

            float wsum = (wx0 + wx1 + wx2 + wx3) * (wy0 + wy1 + wy2 + wy3);
            half4 res = (r0 * half(wy0) + r1 * half(wy1) + r2 * half(wy2) + r3 * half(wy3)) / half(max(wsum, 1e-4));

            half4 p00 = sampleAt(base.x,       base.y,       last);
            half4 p10 = sampleAt(base.x + 1.0, base.y,       last);
            half4 p01 = sampleAt(base.x,       base.y + 1.0, last);
            half4 p11 = sampleAt(base.x + 1.0, base.y + 1.0, last);

            half4 lo = min(min(p00, p10), min(p01, p11));
            half4 hi = max(max(p00, p10), max(p01, p11));
            res = mix(res, clamp(res, lo, hi), half(arStrength));

            if (dirWeight > 0.0) {
                half4 dM = abs(p00 - p11);
                half4 dA = abs(p10 - p01);
                float diffMain = float(dM.r + dM.g + dM.b + dM.a);
                float diffAnti = float(dA.r + dA.g + dA.b + dA.a);
                float contrast = abs(diffMain - diffAnti);
                if (contrast > 0.08) {
                    float blend = min(dirWeight, (contrast - 0.08) / 0.55 * dirWeight);
                    half4 diag = (diffMain < diffAnti)
                        ? mix(p00, p11, half((f.x + f.y) * 0.5))
                        : mix(p01, p10, half((f.x + (1.0 - f.y)) * 0.5));
                    res = mix(res, diag, half(blend));
                }
            }
            half a = clamp(res.a, half(0.0), half(1.0));
            return half4(clamp(res.rgb, half3(0.0), half3(a)), a);
        }
    """

    /** 2× SSAA 4-tap 双线性等价 16 采样高精降采样（利用硬件双线性 4 点覆盖 2×2 子像素块）。 */
    private const val SSAA_DOWN_SHADER = """
        uniform shader src;
        uniform float srcLen;
        uniform float dstLen;

        half4 main(float2 coord) {
            float scale = srcLen / dstLen;
            float2 c = coord * scale;
            float r = scale * 0.25;
            half4 acc =
                src.eval(c + float2(-r, -r)) +
                src.eval(c + float2( r, -r)) +
                src.eval(c + float2(-r,  r)) +
                src.eval(c + float2( r,  r));
            acc *= half(0.25);
            half a = clamp(acc.a, half(0.0), half(1.0));
            return half4(clamp(acc.rgb, half3(0.0), half3(a)), a);
        }
    """

    /** 融合定向 FXAA + AMD CAS 对比度自适应锐化（严格保持预乘域 rgb <= a）。 */
    private const val FXAA_CAS_SHADER = """
        uniform shader src;
        uniform float aaStrength;
        uniform float casStrength;

        float luma(half4 p) {
            return dot(float3(p.rgb), float3(0.299, 0.587, 0.114)) + float(p.a) * 0.25;
        }

        half4 main(float2 coord) {
            half4 c = src.eval(coord);
            half4 n = src.eval(coord + float2( 0.0, -1.0));
            half4 s = src.eval(coord + float2( 0.0,  1.0));
            half4 l = src.eval(coord + float2(-1.0,  0.0));
            half4 r = src.eval(coord + float2( 1.0,  0.0));

            half4 cur = c;
            if (aaStrength > 0.0) {
                float lC = luma(c), lN = luma(n), lS = luma(s), lL = luma(l), lR = luma(r);
                float lMin = min(lC, min(min(lN, lS), min(lL, lR)));
                float lMax = max(lC, max(max(lN, lS), max(lL, lR)));
                float range = lMax - lMin;
                if (range >= max(0.045, lMax * 0.08)) {
                    float lNW = luma(src.eval(coord + float2(-1.0, -1.0)));
                    float lNE = luma(src.eval(coord + float2( 1.0, -1.0)));
                    float lSW = luma(src.eval(coord + float2(-1.0,  1.0)));
                    float lSE = luma(src.eval(coord + float2( 1.0,  1.0)));
                    float2 dir = float2(-((lNW + lNE) - (lSW + lSE)), (lNW + lSW) - (lNE + lSE));
                    float len = length(dir);
                    if (len > 0.02) {
                        float2 step = (dir / len) * 0.75;
                        half4 tAvg = (src.eval(coord + step) + src.eval(coord - step)) * half(0.5);
                        half4 crossAvg = (n + s + l + r) * half(0.25);
                        float subpix = clamp(abs(luma(crossAvg) - lC) / range, 0.0, 1.0);
                        float blend = clamp(subpix * subpix * 0.75 * aaStrength, 0.0, 0.75);
                        cur = mix(c, tAvg, half(blend));
                    }
                }
            }

            if (casStrength > 0.0 && cur.a > half(0.0)) {
                float lCur = dot(float3(cur.rgb), float3(0.299, 0.587, 0.114));
                float lN = dot(float3(n.rgb), float3(0.299, 0.587, 0.114));
                float lS = dot(float3(s.rgb), float3(0.299, 0.587, 0.114));
                float lL = dot(float3(l.rgb), float3(0.299, 0.587, 0.114));
                float lR = dot(float3(r.rgb), float3(0.299, 0.587, 0.114));
                float minL = min(lCur, min(min(lN, lS), min(lL, lR)));
                float maxL = max(lCur, max(max(lN, lS), max(lL, lR)));
                float amp = sqrt(clamp(min(minL, 1.0 - maxL) / max(maxL, 1e-4), 0.0, 1.0));
                float peak = -1.0 / (8.0 - 3.0 * clamp(casStrength, 0.0, 1.0));
                float wgt = amp * peak;
                half3 sharp = (cur.rgb + half(wgt) * (n.rgb + s.rgb + l.rgb + r.rgb)) / half(1.0 + 4.0 * wgt);
                cur = half4(clamp(sharp, half3(0.0), half3(cur.a)), cur.a);
            }
            half a = clamp(cur.a, half(0.0), half(1.0));
            return half4(clamp(cur.rgb, half3(0.0), half3(a)), a);
        }
    """

    private val eediShader by lazy { RuntimeShader(EEDI_AR_SHADER) }
    private val ssaaDownShader by lazy { RuntimeShader(SSAA_DOWN_SHADER) }
    private val fxaaCasShader by lazy { RuntimeShader(FXAA_CAS_SHADER) }
    private val emptyPlaceholderShader by lazy {
        BitmapShader(
            Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888),
            Shader.TileMode.CLAMP,
            Shader.TileMode.CLAMP,
        )
    }

    private fun bitmapShader(bmp: Bitmap, linear: Boolean): BitmapShader =
        BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
            filterMode = if (linear) BitmapShader.FILTER_MODE_LINEAR else BitmapShader.FILTER_MODE_NEAREST
        }

    fun enhance(
        src: Drawable,
        rasterSize: Int,
        dstSize: Int,
        directionalWeight: Float,
        antiRinging: Float,
        aaStrength: Float,
        casStrength: Float,
        deadline: Long,
        twoStage: Boolean = false,
    ): Bitmap? {
        if (state == State.FAILED) return null
        val taskDeadline = minOf(deadline, SystemClock.uptimeMillis() + TASK_TIMEOUT_MS)
        if (SystemClock.uptimeMillis() >= taskDeadline) return null
        val input = src.copyForRendering() ?: return null
        return try {
            workQueue.run(taskDeadline) {
                try {
                    doEnhance(input, rasterSize, dstSize, directionalWeight, antiRinging, aaStrength, casStrength, taskDeadline, twoStage)
                } catch (t: Throwable) {
                    noteFailure()
                    XMLog.e(t = t) { "GpuResampler: render failed" }
                    null
                }
            }
        } catch (t: Throwable) {
            noteFailure()
            XMLog.e(t = t) { "GpuResampler: task failed" }
            null
        }
    }

    private fun doEnhance(
        src: Drawable,
        rasterSize: Int,
        dstSize: Int,
        dirWeight: Float,
        arStrength: Float,
        aaStrength: Float,
        casStrength: Float,
        deadline: Long,
        twoStage: Boolean,
    ): Bitmap? {
        if (state == State.FAILED || SystemClock.uptimeMillis() >= deadline) return null
        if (state == State.UNKNOWN) {
            if (!probe(deadline)) {
                if (SystemClock.uptimeMillis() < deadline) state = State.FAILED
                return null
            }
            state = State.OK
        }
        if (SystemClock.uptimeMillis() >= deadline) return null

        val renderer = HardwareRenderer()
        var cur: Bitmap? = null
        try {
            // pass0: 离屏栅格化（低分位图以真实源尺寸栅格化；矢量/自适应在 SSAA 档以 2× 栅格化）
            cur = renderPass(renderer, rasterSize, rasterSize, deadline) { canvas ->
                val original = Rect(src.bounds)
                try {
                    src.setBounds(0, 0, rasterSize, rasterSize)
                    src.draw(canvas)
                } finally {
                    src.bounds = original
                }
            } ?: return fail()

            // pass1: 上采样（支持极致档 2-stage EEDI+FXAA/CAS 级联）或降采样（2× SSAA 收敛）
            var curSize = rasterSize
            if (curSize < dstSize) {
                if (twoStage && curSize <= 320 && curSize * 3 <= dstSize * 2 && curSize * 2 != dstSize) {
                    val mid = curSize * 2
                    val prev1 = cur; cur = null
                    cur = runEediPass(renderer, prev1, curSize, mid, dirWeight, arStrength, deadline) ?: return fail()
                    val prev2 = cur; cur = null
                    cur = runFxaaCasPass(renderer, prev2, mid, aa = 0.5f, cas = 0.4f, deadline) ?: return fail()
                    curSize = mid
                }
                if (curSize < dstSize) {
                    val prev = cur; cur = null
                    cur = runEediPass(renderer, prev, curSize, dstSize, dirWeight, arStrength, deadline) ?: return fail()
                } else if (curSize > dstSize) {
                    val prev = cur; cur = null
                    cur = runSsaaDownPass(renderer, prev, curSize, dstSize, deadline) ?: return fail()
                }
            } else if (curSize > dstSize) {
                val prev = cur; cur = null
                cur = runSsaaDownPass(renderer, prev, curSize, dstSize, deadline) ?: return fail()
            }

            // pass2: 定向 FXAA + CAS 对比度自适应锐化
            if (aaStrength > 0f || casStrength > 0f) {
                val prev = cur; cur = null
                cur = runFxaaCasPass(renderer, prev, dstSize, aaStrength, casStrength, deadline) ?: return fail()
            }

            if (SystemClock.uptimeMillis() >= deadline) return null
            val result = cur.copy(Bitmap.Config.ARGB_8888, false)
            return if (result != null) { noteSuccess(); result } else fail()
        } finally {
            try {
                eediShader.setInputShader("src", emptyPlaceholderShader)
                ssaaDownShader.setInputShader("src", emptyPlaceholderShader)
                fxaaCasShader.setInputShader("src", emptyPlaceholderShader)
            } catch (_: Throwable) {
            }
            cur?.takeUnless { it.isRecycled }?.recycle()
            renderer.destroy()
        }
    }

    private fun runEediPass(
        renderer: HardwareRenderer,
        srcBitmap: Bitmap,
        srcSize: Int,
        dstSize: Int,
        dirWeight: Float,
        arStrength: Float,
        deadline: Long,
    ): Bitmap? = runShaderPass(renderer, srcBitmap, dstSize, deadline) { bmp ->
        eediShader.apply {
            setInputShader("src", bitmapShader(bmp, linear = false))
            setFloatUniform("srcLen", srcSize.toFloat())
            setFloatUniform("dstLen", dstSize.toFloat())
            setFloatUniform("dirWeight", dirWeight)
            setFloatUniform("arStrength", arStrength)
        }
    }

    private fun runSsaaDownPass(
        renderer: HardwareRenderer,
        srcBitmap: Bitmap,
        srcSize: Int,
        dstSize: Int,
        deadline: Long,
    ): Bitmap? = runShaderPass(renderer, srcBitmap, dstSize, deadline) { bmp ->
        ssaaDownShader.apply {
            setInputShader("src", bitmapShader(bmp, linear = true))
            setFloatUniform("srcLen", srcSize.toFloat())
            setFloatUniform("dstLen", dstSize.toFloat())
        }
    }

    private fun runFxaaCasPass(
        renderer: HardwareRenderer,
        srcBitmap: Bitmap,
        dstSize: Int,
        aa: Float,
        cas: Float,
        deadline: Long,
    ): Bitmap? = runShaderPass(renderer, srcBitmap, dstSize, deadline) { bmp ->
        fxaaCasShader.apply {
            setInputShader("src", bitmapShader(bmp, linear = true))
            setFloatUniform("aaStrength", aa)
            setFloatUniform("casStrength", cas)
        }
    }

    private fun runShaderPass(
        renderer: HardwareRenderer,
        srcBitmap: Bitmap,
        dstSize: Int,
        deadline: Long,
        configure: (Bitmap) -> RuntimeShader,
    ): Bitmap? {
        if (SystemClock.uptimeMillis() >= deadline) {
            if (!srcBitmap.isRecycled) srcBitmap.recycle()
            return null
        }
        val shader = configure(srcBitmap)
        val out = renderPass(renderer, dstSize, dstSize, deadline) { canvas ->
            canvas.drawRect(0f, 0f, dstSize.toFloat(), dstSize.toFloat(), Paint().apply { this.shader = shader })
        }
        // 仅在 fence 明确完成后立即回收源硬件位图；超时失败时交由 GC 回收避免 GPU 在途采样 UAF
        if (out != null && !srcBitmap.isRecycled) srcBitmap.recycle()
        return out
    }

    private fun renderPass(
        renderer: HardwareRenderer,
        w: Int,
        h: Int,
        deadline: Long,
        record: (Canvas) -> Unit,
    ): Bitmap? {
        if (SystemClock.uptimeMillis() >= deadline) return null
        val reader = ImageReader.newInstance(
            w, h, PixelFormat.RGBA_8888, 1,
            HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or HardwareBuffer.USAGE_GPU_COLOR_OUTPUT,
        )
        try {
            val node = RenderNode("SSA-Resample").apply { setPosition(0, 0, w, h) }
            try {
                record(node.beginRecording(w, h))
            } finally {
                node.endRecording()
            }
            renderer.setContentRoot(node)
            renderer.setSurface(reader.surface)
            renderer.createRenderRequest().setWaitForPresent(true).syncAndDraw()

            val image = reader.acquireLatestImage() ?: return null
            try {
                val remaining = (deadline - SystemClock.uptimeMillis()).coerceIn(0L, 500L)
                if (remaining <= 0L) return null
                val ready = runCatching { image.fence.await(Duration.ofMillis(remaining)) }.getOrDefault(false)
                if (!ready || SystemClock.uptimeMillis() >= deadline) return null
                val hw = image.hardwareBuffer ?: return null
                return try { Bitmap.wrapHardwareBuffer(hw, null) } finally { hw.close() }
            } finally {
                image.close()
            }
        } finally {
            try { renderer.setSurface(null) } catch (_: Throwable) {}
            reader.close()
        }
    }

    private fun probe(deadline: Long): Boolean = runCatching {
        eediShader; ssaaDownShader; fxaaCasShader
        val renderer = HardwareRenderer()
        try {
            val bitmap = renderPass(renderer, 2, 2, deadline) { it.drawColor(Color.TRANSPARENT) }
            bitmap?.recycle()
            bitmap != null
        } finally {
            renderer.destroy()
        }
    }.getOrDefault(false)

    private fun fail(): Bitmap? { noteFailure(); return null }

    private fun noteFailure() {
        if (consecutiveFails.incrementAndGet() >= MAX_CONSECUTIVE_FAILS) {
            state = State.FAILED
            XMLog.e { "GpuResampler: $MAX_CONSECUTIVE_FAILS consecutive failures, falling back to CPU permanently" }
        }
    }

    private fun noteSuccess() = consecutiveFails.set(0)
}

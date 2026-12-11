package com.SplashScreenAdvanced.xposedmodule.ui.nativeview

import android.content.Context
import android.graphics.Canvas
import android.widget.FrameLayout
import androidx.core.graphics.withClip

// Elastic interactions can temporarily disable the standard ViewGroup clipping flags.
internal class NativeContentViewport(context: Context) : FrameLayout(context) {
    override fun dispatchDraw(canvas: Canvas) {
        canvas.withClip(paddingLeft, paddingTop, width - paddingRight, height - paddingBottom) {
            super.dispatchDraw(this)
        }
    }
}

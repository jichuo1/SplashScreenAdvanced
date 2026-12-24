package com.SplashScreenAdvanced.xposedmodule.ui.component

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Magnifier
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.toColorInt
import androidx.palette.graphics.Palette
import com.SplashScreenAdvanced.xposedmodule.R
import com.SplashScreenAdvanced.xposedmodule.data.preference.Preferences
import com.SplashScreenAdvanced.xposedmodule.ui.nativeview.INPUT_HEIGHT_DP
import com.SplashScreenAdvanced.xposedmodule.ui.nativeview.NativeChoice
import com.SplashScreenAdvanced.xposedmodule.ui.nativeview.NativePageUi
import com.SplashScreenAdvanced.xposedmodule.ui.nativeview.ROW_GAP_DP
import com.SplashScreenAdvanced.xposedmodule.ui.nativeview.engineEditText
import com.SplashScreenAdvanced.xposedmodule.ui.nativeview.engineSlider
import com.SplashScreenAdvanced.xposedmodule.utils.toMap
import com.SplashScreenAdvanced.xposedmodule.utils.toSet
import com.SplashScreenAdvanced.xposedmodule.utils.toast
import com.lumen.coacervation.engine.interaction.ElasticInteractionController
import com.lumen.coacervation.engine.motion.pager.LumenPageScrollView
import com.lumen.coacervation.engine.widget.LumenSegmentScrubBar
import com.lumen.coacervation.engine.widget.NavigationBarColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

fun NativePageUi.buildColorPickerPage(packageName: String): View {
    val container = column()
    val loading = text(string(R.string.loading))
    container.addView(loading)
    activity.uiScope.launch {
        val config = withContext(Dispatchers.IO) { runCatching { AppColorConfig(packageName, activity, repo) } }.getOrNull()
        if (config == null) { loading.text = string(R.string.color_input_invalid); return@launch }
        activity.updatePageTitle(config.appName)
        container.removeAllViews()
        container.addView(colorEditor(config), LinearLayout.LayoutParams(-1, -1))
    }
    return container
}

private fun NativePageUi.colorEditor(config: AppColorConfig): View {
    var dark = restored?.getBoolean("colorDark") ?: activity.isDark()
    var color = restored?.getInt("color", config.getDefaultBGColor(dark)) ?: config.getDefaultBGColor(dark)
    val hsv = restored?.getFloatArray("colorHsv")?.takeIf { it.size == 3 }?.clone() ?: FloatArray(3).also { Color.colorToHSV(color, it) }
    val root = column()
    val content = column().apply { setPadding(dp(16), dp(12), dp(16), dp(12)) }
    val scroll = LumenPageScrollView(activity, onUserScroll = { activity.cancelReveal() }, onContentTouch = {}).apply {
        addView(content); clipToPadding = false
        onScrollPositionChanged = { view -> if (!isReleased) lumen.notifyScrollPositionChanged(view) }
    }
    activity.registerDetailScroll(scroll, managePadding = false)
    root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
    stageChanges({ color != config.getDefaultBGColor(dark) }, { color = config.getDefaultBGColor(dark); Color.colorToHSV(color, hsv); refresh() })
    addStateWriter { it.putBoolean("colorDark", dark); it.putInt("color", color); it.putFloatArray("colorHsv", hsv.clone()); it.putInt("scrollY", scroll.scrollY) }
    scroll.post { scroll.scrollTo(0, restored?.getInt("scrollY") ?: 0) }

    val previewFill = GradientDrawable().apply {
        cornerRadius = dp(20).toFloat(); setColor(color); setStroke(dp(1), ColorUtils.setAlphaComponent(palette.textPrimary, 0x1F))
    }
    val preview = FrameLayout(activity).apply {
        background = previewFill; clipToOutline = true
        addView(MagnifierImageView(activity).apply {
            setImageBitmap(config.appIcon); tag = ElasticInteractionController.EXCLUDED_TAG
            val magnifier = Magnifier.Builder(this).setSize(dp(100), dp(100)).setInitialZoom(5f).build()
            var detached = false
            setOnTouchListener { v, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> if (!detached) {
                        v.parent.requestDisallowInterceptTouchEvent(true); magnifier.show(e.x, e.y, e.x, e.y - dp(80))
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        magnifier.dismiss(); v.parent.requestDisallowInterceptTouchEvent(false)
                        if (e.actionMasked == MotionEvent.ACTION_UP) v.performClick()
                    }
                }
                true
            }
            addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) { detached = false }
                override fun onViewDetachedFromWindow(v: View) { detached = true; magnifier.dismiss() }
            })
        }, FrameLayout.LayoutParams(dp(72), dp(72), Gravity.CENTER))
    }
    content.addView(preview, LinearLayout.LayoutParams(-1, dp(168)))
    bind { previewFill.setColor(color) }
    fun applyColor(value: Int, syncHsv: Boolean = true) { color = value; if (syncHsv) Color.colorToHSV(color, hsv); refresh() }

    val swatches = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL; setPaddingRelative(dp(4), 0, dp(4), 0) }
    content.addView(swatches, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12); bottomMargin = dp(12) })
    activity.uiScope.launch {
        val colors = withContext(Dispatchers.Default) {
            val p = Palette.from(config.appIcon).resizeBitmapArea(48 * 48).maximumColorCount(8).generate()
            listOf(p.getDominantColor(0), p.getLightVibrantColor(0), p.getVibrantColor(0), p.getDarkVibrantColor(0),
                p.getLightMutedColor(0), p.getMutedColor(0), p.getDarkMutedColor(0)).distinct().filter { it != 0 }
        }
        colors.forEach { sample ->
            swatches.addView(View(activity).apply {
                contentDescription = String.format(Locale.ROOT, "#%06X", sample and 0xFFFFFF)
                background = activity.meguviz.oval(sample, ColorUtils.setAlphaComponent(palette.textPrimary, 0x1F), 1f)
                setOnClickListener { applyColor(sample) }
            }, LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginEnd = dp(12) })
        }
    }

    with(content) {
        addSetting(choice(R.string.target_color_mode, {
            listOf(NativeChoice(false, string(R.string.light_color)), NativeChoice(true, string(R.string.dark_color)))
        }, { dark }, R.string.target_color_mode_tips, moduleRequired = false) { target ->
            fun switchMode() { dark = target; applyColor(config.getDefaultBGColor(dark)) }
            if (!confirmDiscard { switchMode() }) switchMode()
        })
        val manual = action(string(R.string.manual_input), moduleRequired = false) { anchor ->
            dialog(string(R.string.manual_input), string(R.string.manual_input_hint), anchor) { dialog, body ->
                val input = engineEditText(EditText(activity).apply {
                    inputType = InputType.TYPE_CLASS_TEXT; isSingleLine = true
                    setText(String.format(Locale.ROOT, "%06X", color and 0xFFFFFF)); setSelectAllOnFocus(true)
                    setTextColor(palette.textPrimary); setPadding(dp(16), 0, dp(16), 0)
                })
                body.addView(input, LinearLayout.LayoutParams(-1, dp(INPUT_HEIGHT_DP)).apply { topMargin = dp(16) })
                dialogActions(body,
                    button(string(R.string.button_cancel)) { activity.modals.dismiss(dialog, body) },
                    button(string(android.R.string.ok), filled = true) {
                        val value = runCatching { ("#" + input.text.toString().trim().removePrefix("#")).toColorInt() }.getOrNull()
                        if (value == null) input.error = string(R.string.color_input_invalid)
                        else activity.modals.dismiss(dialog, body) { applyColor(value) }
                    })
            }
        }
        bind { manual.valueView.text = String.format(Locale.ROOT, "#%06X", color and 0xFFFFFF) }
        addSetting(manual)
        addSetting(action(string(R.string.reset), moduleRequired = false) {
            if (config.isConfiguringOverallBGColor) {
                val key = if (dark) Preferences.Background.OVERALL_BG_COLOR_NIGHT else Preferences.Background.OVERALL_BG_COLOR
                write(key, key.default)
            } else {
                val key = if (dark) Preferences.AppList.INDIVIDUAL_BG_COLOR_APP_MAP_DARK else Preferences.AppList.INDIVIDUAL_BG_COLOR_APP_MAP
                write(key, repo.get(key).toMap().apply { remove(config.packageName) }.toSet())
            }
            config.reloadDefaults(); applyColor(config.getDefaultBGColor(dark))
        })

        val rgb = column(); val hsvControls = column()
        // LCE 1.6.6 cooperative elasticity & surface transform sync.
        var hsvShown = restored?.getBoolean("colorHsvShown") ?: false
        addStateWriter { it.putBoolean("colorHsvShown", hsvShown) }
        fun syncColorSpace() { rgb.visibility = if (hsvShown) View.GONE else View.VISIBLE; hsvControls.visibility = if (hsvShown) View.VISIBLE else View.GONE }
        val tabs = LumenSegmentScrubBar(activity, null).apply {
            tag = ElasticInteractionController.COOPERATIVE_TAG
            onVisualMovement = { changed -> lumen.notifySurfaceTransformChanged(changed) }
            configure(
                labels = listOf(string(R.string.rgb_color_space), string(R.string.hsv_color_space)),
                colors = NavigationBarColors(palette.textSecondary, palette.primary, palette.primary),
                thumbBackground = lumen.chromeOverlayBackground(palette.surface, 12f, selected = true),
                trackBackground = lumen.cardBackground(palette.surfaceVariant, 14f),
                selectedIndex = if (hsvShown) 1 else 0,
                onSelect = { hsvShown = it == 1; syncColorSpace() },
            )
        }
        syncColorSpace()
        addView(tabs, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8); bottomMargin = dp(12) })

        listOf(R.string.rgb_r, R.string.rgb_g, R.string.rgb_b).forEachIndexed { idx, title ->
            val shift = (2 - idx) * 8
            rgb.addSetting(channel(title, 255, { (color shr shift) and 255 }) { v -> applyColor((color and (255 shl shift).inv()) or (v shl shift)) })
        }
        val plane = SaturationValueView(this@colorEditor) { s, v ->
            hsv[1] = s; hsv[2] = v; applyColor(Color.HSVToColor(hsv), syncHsv = false)
        }.apply {
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(v: View, o: Outline) = o.setRoundRect(0, 0, v.width, v.height, dp(16).toFloat())
            }
            clipToOutline = true
        }
        hsvControls.addView(plane, LinearLayout.LayoutParams(-1, dp(200)).apply { bottomMargin = dp(ROW_GAP_DP) })
        bind { plane.setColor(hsv[0], hsv[1], hsv[2]) }
        listOf(R.string.hue, R.string.saturation, R.string.value).forEachIndexed { idx, title ->
            val max = if (idx == 0) 360 else 100
            val scale = if (idx == 0) 1f else 100f
            hsvControls.addSetting(channel(title, max, { (hsv[idx] * scale).toInt() }) { v ->
                hsv[idx] = v / scale; applyColor(Color.HSVToColor(hsv), syncHsv = false)
            })
        }
        addSetting(rgb); addSetting(hsvControls)
    }

    val revert = button(string(R.string.reset)) { applyColor(config.getDefaultBGColor(dark)) }
    val save = button(string(R.string.save), filled = true) {
        val hex = "#%06X".format(Locale.ROOT, color and 0xFFFFFF)
        val ok = if (config.isConfiguringOverallBGColor) {
            write(if (dark) Preferences.Background.OVERALL_BG_COLOR_NIGHT else Preferences.Background.OVERALL_BG_COLOR, hex)
        } else {
            val key = if (dark) Preferences.AppList.INDIVIDUAL_BG_COLOR_APP_MAP_DARK else Preferences.AppList.INDIVIDUAL_BG_COLOR_APP_MAP
            write(key, repo.get(key).toMap().apply { put(config.packageName, hex) }.toSet())
        }
        if (ok) { config.reloadDefaults(); applyColor(config.getDefaultBGColor(dark)); activity.toast(R.string.save_successful) }
    }.apply { id = R.id.native_save }
    root.addView(buttonRow(revert, save).apply { setPadding(dp(16), dp(8), dp(16), dp(12)) }, LinearLayout.LayoutParams(-1, -2))
    return root
}

private fun NativePageUi.channel(title: Int, maximum: Int, current: () -> Int, changed: (Int) -> Unit): View = column().apply {
    setPadding(dp(18), dp(14), dp(18), dp(10))
    background = lumen.cardBackground(palette.surfaceVariant, 16f)
    val heading = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }
    heading.addView(text(string(title), 15f, bold = true), LinearLayout.LayoutParams(0, -2, 1f))
    val reading = text("", 13f, secondary = true).apply { fontFeatureSettings = "tnum" }
    heading.addView(reading, LinearLayout.LayoutParams(-2, -2))
    addView(heading, LinearLayout.LayoutParams(-1, -2))
    val seek = engineSlider(0f, maximum.toFloat(), 1f, 0f, string(title)).apply {
        setOnValueChangeListener { _, v, fromUser -> if (fromUser) changed(v.toInt()) }
    }
    addView(seek, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
    bind {
        val v = current().coerceIn(0, maximum)
        seek.setValue(v.toFloat(), animate = false)
        reading.text = String.format(Locale.getDefault(), "%d / %d", v, maximum)
    }
}

@SuppressLint("ViewConstructor")
private class MagnifierImageView(context: Context) : ImageView(context) {
    override fun performClick(): Boolean { super.performClick(); return true }
}

@SuppressLint("ViewConstructor")
private class SaturationValueView(ui: NativePageUi, private val changed: (Float, Float) -> Unit) : View(ui.activity) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val marker = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = ui.dp(2).toFloat(); color = Color.WHITE }
    private val hueScratch = floatArrayOf(0f, 1f, 1f)
    private var hue = -1f; private var saturation = 1f; private var value = 1f
    private var horizontal: Shader? = null; private var vertical: Shader? = null
    init { tag = ElasticInteractionController.EXCLUDED_TAG; contentDescription = ui.string(R.string.hsv_color_space) }
    fun setColor(h: Float, s: Float, v: Float) { if (hue != h) { hue = h; updateShaders() }; saturation = s; value = v; invalidate() }
    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) = updateShaders()
    private fun updateShaders() {
        if (width <= 0 || height <= 0) return
        hueScratch[0] = hue.coerceAtLeast(0f)
        horizontal = LinearGradient(0f, 0f, width.toFloat(), 0f, Color.WHITE, Color.HSVToColor(hueScratch), Shader.TileMode.CLAMP)
        vertical = LinearGradient(0f, 0f, 0f, height.toFloat(), Color.TRANSPARENT, Color.BLACK, Shader.TileMode.CLAMP)
    }
    override fun onDraw(canvas: Canvas) {
        paint.shader = horizontal; canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
        paint.shader = vertical; canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
        canvas.drawCircle(saturation * width, (1f - value) * height, 12f * resources.displayMetrics.density, marker)
    }
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                parent.requestDisallowInterceptTouchEvent(true)
                changed((event.x / width.coerceAtLeast(1)).coerceIn(0f, 1f), (1f - event.y / height.coerceAtLeast(1)).coerceIn(0f, 1f))
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent.requestDisallowInterceptTouchEvent(false)
                if (event.actionMasked == MotionEvent.ACTION_UP) performClick()
            }
        }
        return true
    }
    override fun performClick(): Boolean { super.performClick(); return true }
}

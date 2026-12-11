package com.SplashScreenAdvanced.xposedmodule.ui.page

import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import com.SplashScreenAdvanced.xposedmodule.R
import com.SplashScreenAdvanced.xposedmodule.data.preference.Preferences
import com.SplashScreenAdvanced.xposedmodule.ui.nativeview.NativePageUi
import com.SplashScreenAdvanced.xposedmodule.ui.nativeview.engineSlider
import com.lumen.coacervation.engine.widget.LumenSlider
import com.lumen.coacervation.engine.widget.LumenSliderSlideListener
import java.util.Locale

fun NativePageUi.buildDevPage(): View = scrollContent {
    addSetting(switch(R.string.dev_settings, Preferences.Dev.ENABLE_DEV_SETTINGS) {
        activity.uiState.syncDevMode(); activity.requestBack()
    })
    val card = column().apply {
        setPadding(dp(18), dp(14), dp(18), dp(10))
        background = lumen.cardBackground(palette.surfaceVariant, 16f)
        // The slider's press growth and end stretch draw outside its bounds (standard §12.3).
        clipChildren = false
        clipToPadding = false
    }
    fun formatRate(rate: Int): String = String.format(Locale.getDefault(), "%d%% / 50%%", rate)
    val heading = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }
    heading.addView(text(string(R.string.dev_icon_round_corner_rate), 15f, bold = true), LinearLayout.LayoutParams(0, -2, 1f))
    val value = text("", 13f, secondary = true).apply { fontFeatureSettings = "tnum" }
    heading.addView(value, LinearLayout.LayoutParams(-2, -2))
    card.addView(heading, LinearLayout.LayoutParams(-1, -2))
    // The engine's slider; the preference is committed on tap or when the finger lifts.
    val slider = engineSlider(
        0f,
        50f,
        1f,
        repo.get(Preferences.Dev.DEV_ICON_ROUND_CORNER_RATE).coerceIn(0, 50).toFloat(),
        string(R.string.dev_icon_round_corner_rate),
    ).apply {
        setOnValueChangeListener { bar, progress, fromUser ->
            val intValue = progress.toInt().coerceIn(0, 50)
            value.text = formatRate(intValue)
            if (fromUser && !bar.isDragging) {
                write(Preferences.Dev.DEV_ICON_ROUND_CORNER_RATE, intValue)
            }
        }
        setOnSlideListener(object : LumenSliderSlideListener {
            override fun onSlideFinished(slider: LumenSlider, value: Float) {
                write(Preferences.Dev.DEV_ICON_ROUND_CORNER_RATE, value.toInt().coerceIn(0, 50))
            }
        })
    }
    card.addView(slider, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
    value.setOnClickListener {
        numberDialog(string(R.string.dev_icon_round_corner_rate), null, slider.value.toInt(), max = 50, anchor = null) {
            if (it != null && write(Preferences.Dev.DEV_ICON_ROUND_CORNER_RATE, it)) {
                slider.setValue(it.toFloat(), animate = false)
                refresh()
            }
        }
    }
    bind {
        val current = repo.get(Preferences.Dev.DEV_ICON_ROUND_CORNER_RATE).coerceIn(0, 50)
        slider.setValue(current.toFloat(), animate = false)
        value.text = formatRate(current)
    }
    addSetting(card)
}

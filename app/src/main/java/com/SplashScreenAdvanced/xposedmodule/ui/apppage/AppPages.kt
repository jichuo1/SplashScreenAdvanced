package com.SplashScreenAdvanced.xposedmodule.ui.apppage

import android.view.View
import com.SplashScreenAdvanced.xposedmodule.R
import com.SplashScreenAdvanced.xposedmodule.data.preference.PreferenceKey
import com.SplashScreenAdvanced.xposedmodule.data.preference.Preferences
import com.SplashScreenAdvanced.xposedmodule.ui.component.appList
import com.SplashScreenAdvanced.xposedmodule.ui.nativeview.NativePageUi
import com.SplashScreenAdvanced.xposedmodule.ui.nativeview.NativeRow

private fun NativePageUi.exceptionSwitch(
    key: PreferenceKey<Boolean>,
    messageRes: Int = R.string.exception_mode_message,
    onRes: Int = R.string.not_chosen,
    offRes: Int = R.string.chosen,
): View = switch(R.string.exception_mode, key).also { view ->
    val row = view as NativeRow
    bind {
        row.summaryView.visibility = View.VISIBLE
        row.summaryView.text = string(messageRes, string(if (repo.get(key)) onRes else offRes))
    }
}

fun NativePageUi.buildBackgroundExceptPage(): View = appList(Preferences.AppList.BG_EXCEPT_LIST)
fun NativePageUi.buildBgIndividualPage(): View = appList(colorBrowsing = true)
fun NativePageUi.buildForceSplashPage(): View = appList(Preferences.AppList.FORCE_SHOW_SPLASH_SCREEN_LIST)
fun NativePageUi.buildMinDurationPage(): View = appList(Preferences.AppList.MIN_DURATION_LIST, durationEditing = true)

fun NativePageUi.buildCustomScopePage(): View = appList(Preferences.AppList.CUSTOM_SCOPE_LIST, extra = {
    exceptionSwitch(Preferences.Scope.IS_CUSTOM_SCOPE_EXCEPTION_MODE, R.string.custom_scope_exception_mode_message, R.string.will_not, R.string.will_only)
})

fun NativePageUi.buildHideIconPage(): View = appList(Preferences.AppList.HIDE_SPLASH_SCREEN_ICON_LIST, extra = {
    exceptionSwitch(Preferences.Scope.IS_HIDE_SPLASH_SCREEN_ICON_EXCEPTION_MODE)
})

fun NativePageUi.buildIgnoreAppIconPage(): View = appList(Preferences.AppList.DEFAULT_STYLE_LIST, extra = {
    exceptionSwitch(Preferences.Scope.IS_DEFAULT_STYLE_LIST_EXCEPTION_MODE)
})

fun NativePageUi.buildRemoveBrandingPage(): View = appList(Preferences.AppList.REMOVE_BRANDING_IMAGE_LIST, extra = {
    exceptionSwitch(Preferences.Scope.IS_REMOVE_BRANDING_IMAGE_EXCEPTION_MODE)
})

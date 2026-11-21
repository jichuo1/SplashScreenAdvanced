package com.SplashScreenAdvanced.xposedmodule.fairmemory

import com.SplashScreenAdvanced.xposedmodule.data.Route

private const val COLOR_PICKER_PREFIX = "ColorPicker:"

/**
 * 把导航键压成可落盘的短 token, 查杀后再打开时恢复到被杀前的页面。
 *
 * 只记栈顶: 设置页没有必须成对出现的中间页, `Main + 栈顶` 足够回得去。
 */
fun Route.toFairMemoryToken(): String = when (this) {
    Route.Main -> "Main"
    Route.Empty -> "Empty"
    Route.About -> "About"
    Route.Basic -> "Basic"
    Route.Scope -> "Scope"
    Route.Icon -> "Icon"
    Route.Bottom -> "Bottom"
    Route.Background -> "Background"
    Route.Display -> "Display"
    Route.Developer -> "Developer"
    Route.CustomScope -> "CustomScope"
    Route.IgnoreAppIcon -> "IgnoreAppIcon"
    Route.HideIcon -> "HideIcon"
    Route.RemoveBranding -> "RemoveBranding"
    Route.BackgroundExcept -> "BackgroundExcept"
    Route.BgIndividual -> "BgIndividual"
    Route.MinDuration -> "MinDuration"
    Route.ForceSplash -> "ForceSplash"
    is Route.ColorPicker -> COLOR_PICKER_PREFIX + pkgName
}

fun parseFairMemoryToken(token: String): Route? = when (token) {
    "Main" -> Route.Main
    "Empty" -> Route.Empty
    "About" -> Route.About
    "Basic" -> Route.Basic
    "Scope" -> Route.Scope
    "Icon" -> Route.Icon
    "Bottom" -> Route.Bottom
    "Background" -> Route.Background
    "Display" -> Route.Display
    "Developer" -> Route.Developer
    "CustomScope" -> Route.CustomScope
    "IgnoreAppIcon" -> Route.IgnoreAppIcon
    "HideIcon" -> Route.HideIcon
    "RemoveBranding" -> Route.RemoveBranding
    "BackgroundExcept" -> Route.BackgroundExcept
    "BgIndividual" -> Route.BgIndividual
    "MinDuration" -> Route.MinDuration
    "ForceSplash" -> Route.ForceSplash
    else -> if (token.startsWith(COLOR_PICKER_PREFIX)) {
        Route.ColorPicker(token.removePrefix(COLOR_PICKER_PREFIX))
    } else {
        null
    }
}

fun restoreBackStackFromToken(token: String?): List<Route> {
    val key = token?.let { parseFairMemoryToken(it) } ?: return listOf(Route.Main)
    if (key is Route.Main) return listOf(Route.Main)
    return listOf(Route.Main, key)
}

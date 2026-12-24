package com.SplashScreenAdvanced.xposedmodule.data

/**
 * UI-independent page identity. Existing FairMemory tokens remain unchanged.
 */
sealed interface Route {
    data object Main : Route
    data object Empty : Route
    data object About : Route
    data object Basic : Route
    data object Scope : Route
    data object Icon : Route
    data object Bottom : Route
    data object Background : Route
    data object Display : Route
    data object Developer : Route

    data object CustomScope : Route
    data object IgnoreAppIcon : Route
    data object HideIcon : Route
    data object RemoveBranding : Route
    data object BackgroundExcept : Route
    data object BgIndividual : Route
    data object MinDuration : Route
    data object ForceSplash : Route

    data class ColorPicker(val pkgName: String = "") : Route
}

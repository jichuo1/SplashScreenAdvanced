package com.SplashScreenAdvanced.xposedmodule.hook.systemui

import android.content.pm.ActivityInfo
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.view.View
import androidx.core.graphics.toColorInt
import com.SplashScreenAdvanced.xposedmodule.data.preference.Preferences
import com.SplashScreenAdvanced.xposedmodule.hook.SystemUIHooker
import com.SplashScreenAdvanced.xposedmodule.hook.base.BaseHookHandler
import com.SplashScreenAdvanced.xposedmodule.hook.systemui.GenerateHookHandler.currentPackageName
import com.SplashScreenAdvanced.xposedmodule.hook.utils.HookExt.getMapPrefs
import com.SplashScreenAdvanced.xposedmodule.hook.utils.HookExt.printLog
import com.SplashScreenAdvanced.xposedmodule.hook.utils.ReflectCache
import com.SplashScreenAdvanced.xposedmodule.hook.utils.SplashBackgroundRegistry
import com.SplashScreenAdvanced.xposedmodule.ui.page.data.BGColorModes
import com.SplashScreenAdvanced.xposedmodule.ui.page.data.ChangeBGColorTypes
import com.SplashScreenAdvanced.xposedmodule.utils.DeviceUtils.isColorOS
import com.SplashScreenAdvanced.xposedmodule.utils.DeviceUtils.isHyperOS
import com.SplashScreenAdvanced.xposedmodule.utils.XMLog
import com.SplashScreenAdvanced.xposedmodule.utils.drawableDominantColor
import com.SplashScreenAdvanced.xposedmodule.utils.isDarkMode
import com.SplashScreenAdvanced.xposedmodule.utils.monetDarkSurface
import com.SplashScreenAdvanced.xposedmodule.utils.monetLightPrimaryContainer
import com.SplashScreenAdvanced.xposedmodule.wrapper.splashBackgroundWithPreview

/** 处理启动遮罩背景色覆写、ColorOS 不透明保护与预加载复用拦截。 */
object BgHookHandler : BaseHookHandler() {
    private val backgrounds = SplashBackgroundRegistry()
    internal fun backgroundFor(view: Any?) = backgrounds.get(view)
    private var mTmpAttrsInstance: Any?
        get() = GenerateHookHandler.currentSession?.tmpAttrs
        set(value) { GenerateHookHandler.currentSession?.tmpAttrs = value }

    override fun onHook() {
        if (isColorOS) XMLog.i { "[SystemUI] ColorOS splash background ownership and opacity policy installed" }
        SystemUIHooker.Members.getBGColorFromCache.addAfterHook {
            mTmpAttrsInstance = instance?.let { ReflectCache.getField<Any>(it, "mTmpAttrs") }
        }
        SystemUIHooker.Members.build_SplashScreenViewBuilder.addBeforeHook {
            val builder = instance ?: return@addBeforeHook
            val color = getColor()
            GenerateHookHandler.currentSession?.backgroundColorOverride = color
            if (color != null) {
                ReflectCache.invokeMethod<Any>(builder, "setBackgroundColor", color)
                ReflectCache.invokeMethod<Any>(builder, "setOverlayDrawable", null)
            } else if (isColorOS) {
                val hostColor = ReflectCache.getField<Int>(builder, "mBackgroundColor") ?: return@addBeforeHook
                val opaqueColor = SplashBackgroundRegistry.opaque(hostColor)
                if (hostColor != opaqueColor) ReflectCache.invokeMethod<Any>(builder, "setBackgroundColor", opaqueColor)
                ReflectCache.getField<Drawable>(builder, "mOverlayDrawable")?.let { overlay ->
                    ReflectCache.invokeMethod<Any>(builder, "setOverlayDrawable", splashBackgroundWithPreview(opaqueColor, overlay))
                }
            }
        }

        SystemUIHooker.Members.build_SplashScreenViewBuilder.addAfterHook {
            if (!isColorOS) return@addAfterHook
            val view = result as? View ?: return@addAfterHook
            val background = view.background as? ColorDrawable
            val color = ReflectCache.getField<Int>(instance ?: return@addAfterHook, "mBackgroundColor")
                ?: background?.color ?: return@addAfterHook
            val custom = GenerateHookHandler.currentSession?.backgroundColorOverride
            backgrounds.record(view, color, custom != null && background != null && background.color == custom && background.alpha == 255)
            view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) = Unit
                override fun onViewDetachedFromWindow(v: View) { backgrounds.remove(v); v.removeOnAttachStateChangeListener(this) }
            })
        }

        SystemUIHooker.Members.drawThemeBGColor.addBeforeHook {
            getColor()?.let { color ->
                (argCount - 1 downTo 0).firstOrNull { argOrNull(it) is Int }?.let { args(it).set(color) }
            }
        }

        listOf(
            SystemUIHooker.Members.estimateTaskBackgroundColor,
            SystemUIHooker.Members.getBackgroundColor_StartingSurface,
        ).forEach { member ->
            member.addAfterHook({ true }) {
                taskPackageName(argOrNull(0))?.takeUnless { GenerateHookHandler.isExcept(it) }
                    ?.let(::getColor)
                    ?.let { result = it }
            }
        }

        SystemUIHooker.Members.canUseContext_PreloadData.addAfterHook({ true }) {
            if (result as? Boolean != true) return@addAfterHook
            val pkg = taskPackageName(argOrNull(0)) ?: return@addAfterHook
            if (needsFreshSplash(pkg)) {
                result = false
                printLog { "canUseContext(): disable preload reuse for $pkg" }
            }
        }
    }

    private fun taskPackageName(info: Any?): String? {
        info ?: return null
        val ai = (info as? ActivityInfo)
            ?: ReflectCache.getField<ActivityInfo>(info, "topActivityInfo")
            ?: ReflectCache.getField<ActivityInfo>(info, "targetActivityInfo")
        return ai?.packageName
    }

    private fun needsFreshSplash(packageName: String): Boolean {
        if (packageName.isEmpty() || GenerateHookHandler.isExcept(packageName)) return false
        if (packageName in prefs.get(Preferences.AppList.BG_EXCEPT_LIST)) return false
        if (packageName in getMapPrefs(Preferences.AppList.INDIVIDUAL_BG_COLOR_APP_MAP) ||
            packageName in getMapPrefs(Preferences.AppList.INDIVIDUAL_BG_COLOR_APP_MAP_DARK)
        ) return true
        if (prefs.get(Preferences.Background.CHANG_BG_COLOR_TYPE) != 0) return true
        return iconCustomized()
    }

    private fun iconCustomized(): Boolean = listOf(
        Preferences.Icon.REPLACE_TO_EMPTY_SPLASH_SCREEN,
        Preferences.Icon.ENABLE_DEFAULT_STYLE,
        Preferences.Icon.ENABLE_HIDE_SPLASH_SCREEN_ICON,
        Preferences.Icon.ENABLE_REPLACE_ICON,
        Preferences.Icon.ENABLE_USE_MIUI_LARGE_ICON,
        Preferences.Icon.ENABLE_REMOVE_ICON_STROKE,
        Preferences.Icon.ENABLE_ADD_ICON_BLUR_BG,
        Preferences.Icon.ICON_FOREGROUND_ONLY,
        Preferences.Display.ENABLE_DRAW_ROUND_CORNER,
    ).any { prefs.get(it) } ||
        prefs.get(Preferences.Icon.ICON_PACK_PACKAGE_NAME) != "None" ||
        prefs.get(Preferences.Icon.SHRINK_ICON) != 0

    private fun getColor(packageName: String = currentPackageName): Int? {
        val context = appContext ?: return null
        val isDarkMode = context.isDarkMode
        val bgColorMode = prefs.get(Preferences.Background.BG_COLOR_MODE)
        val bgColorType = prefs.get(Preferences.Background.CHANG_BG_COLOR_TYPE)
        val individualColor = getMapPrefs(
            if (!isDarkMode) Preferences.AppList.INDIVIDUAL_BG_COLOR_APP_MAP else Preferences.AppList.INDIVIDUAL_BG_COLOR_APP_MAP_DARK
        )[packageName]

        val tmpAttrs = mTmpAttrsInstance
        if (bgColorType != 0 && individualColor == null && prefs.get(Preferences.Background.SKIP_APP_WITH_BG_COLOR) &&
            tmpAttrs != null && (ReflectCache.getField<Int>(tmpAttrs, "mWindowBgColor") ?: 0) != 0
        ) return null

        val ignoreDarkMode = prefs.get(Preferences.Background.IGNORE_DARK_MODE) || !isHyperOS
        val color = when {
            individualColor != null -> individualColor.toColorInt()
            packageName in prefs.get(Preferences.AppList.BG_EXCEPT_LIST) || (isDarkMode && !ignoreDarkMode) -> null
            bgColorType == ChangeBGColorTypes.FromIcon.ordinal -> if (packageName != currentPackageName) null else {
                IconHookHandler.currentIconDominantColor
                    ?: tmpAttrs?.let { ReflectCache.getField<Drawable>(it, "mSplashScreenIcon") }
                        ?.drawableDominantColor(when (bgColorMode) {
                            BGColorModes.DarkColor.ordinal -> false
                            BGColorModes.FollowSystem.ordinal -> !isDarkMode
                            else -> true
                        })
            }
            bgColorType == ChangeBGColorTypes.FromMonet.ordinal -> when (bgColorMode) {
                BGColorModes.LightColor.ordinal -> context.monetLightPrimaryContainer()
                BGColorModes.DarkColor.ordinal -> context.monetDarkSurface()
                else -> if (!isDarkMode) context.monetLightPrimaryContainer() else context.monetDarkSurface()
            }
            bgColorType == ChangeBGColorTypes.FromCustom.ordinal ->
                prefs.get(if (isDarkMode) Preferences.Background.OVERALL_BG_COLOR_NIGHT else Preferences.Background.OVERALL_BG_COLOR).toColorInt()
            else -> null
        }
        return color?.let(SplashBackgroundRegistry::opaque)
    }
}

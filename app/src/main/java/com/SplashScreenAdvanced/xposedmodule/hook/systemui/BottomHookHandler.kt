package com.SplashScreenAdvanced.xposedmodule.hook.systemui

import com.SplashScreenAdvanced.xposedmodule.data.preference.Preferences
import com.SplashScreenAdvanced.xposedmodule.hook.SystemUIHooker
import com.SplashScreenAdvanced.xposedmodule.hook.base.BaseHookHandler
import com.SplashScreenAdvanced.xposedmodule.hook.utils.ReflectCache

/** 移除启动遮罩底部品牌图。 */
object BottomHookHandler : BaseHookHandler() {
    override fun onHook() {
        SystemUIHooker.Members.build_SplashScreenViewBuilder.addBeforeHook {
            val enabled = prefs.get(Preferences.Display.REMOVE_BRANDING_IMAGE)
            if (!enabled) return@addBeforeHook
            val inList = GenerateHookHandler.currentPackageName in prefs.get(Preferences.AppList.REMOVE_BRANDING_IMAGE_LIST)
            val remove = if (prefs.get(Preferences.Scope.IS_REMOVE_BRANDING_IMAGE_EXCEPTION_MODE)) !inList else inList
            if (remove) instance?.let { ReflectCache.invokeMethod<Any>(it, "setBrandingDrawable", null, 0, 0) }
        }
    }
}

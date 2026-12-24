package com.SplashScreenAdvanced.xposedmodule.hook.systemui

import android.content.Context
import com.SplashScreenAdvanced.xposedmodule.data.StartingWindowInfo
import com.SplashScreenAdvanced.xposedmodule.data.preference.Preferences
import com.SplashScreenAdvanced.xposedmodule.hook.SystemUIHooker
import com.SplashScreenAdvanced.xposedmodule.hook.base.BaseHookHandler
import com.SplashScreenAdvanced.xposedmodule.hook.base.HookManager
import com.SplashScreenAdvanced.xposedmodule.hook.systemui.GenerateHookHandler.exceptCurrentApp
import com.SplashScreenAdvanced.xposedmodule.hook.systemui.GenerateHookHandler.isHooking
import com.SplashScreenAdvanced.xposedmodule.hook.utils.HookExt.printLog
import com.SplashScreenAdvanced.xposedmodule.hook.utils.ReflectCache
import com.SplashScreenAdvanced.xposedmodule.utils.DeviceUtils.isHyperOS

/** 处理作用域门控与 HyperOS 自定义作用域下的 mTmpAttrs 隔离。 */
object ScopeHookHandler : BaseHookHandler() {
    override fun onHook() {
        HookManager.defaultExecCondition = { isHooking && !exceptCurrentApp }

        SystemUIHooker.Members.makeSplashScreenContentView.addBeforeHook({ true }) {
            if (GenerateHookHandler.currentSession?.entered == true &&
                prefs.get(Preferences.Icon.REPLACE_TO_EMPTY_SPLASH_SCREEN) && exceptCurrentApp
            ) {
                (0 until argCount).firstOrNull { argOrNull(it) is Int }
                    ?.let { args(it).set(StartingWindowInfo.STARTING_WINDOW_TYPE_LEGACY_SPLASH_SCREEN) }
            }
        }

        if (isHyperOS && SystemUIHooker.Members.startingWindowViewBuilderConstructor.member != null) {
            SystemUIHooker.Members.getBGColorFromCache.addAfterHook {
                val mTmpAttrs = instance?.let { ReflectCache.getField<Any>(it, "mTmpAttrs") } ?: return@addAfterHook
                ReflectCache.setField(mTmpAttrs, "mIconBgColor", 1)
            }
            SystemUIHooker.Members.startingWindowViewBuilderConstructor.addAfterHook {
                val drawer = instance?.let { ReflectCache.getField<Any>(it, "this$0") }
                    ?: (0 until argCount).firstNotNullOfOrNull { idx ->
                        argOrNull(idx)?.takeIf { it !is Context && it.javaClass.name.contains("ContentDrawer") }
                    }
                val mTmpAttrs = drawer?.let { ReflectCache.getField<Any>(it, "mTmpAttrs") }
                val context = (0 until argCount).firstNotNullOfOrNull { argOrNull(it) as? Context }
                if (drawer == null || mTmpAttrs == null || context == null) {
                    printLog { "StartingWindowViewBuilder(): missing drawer/mTmpAttrs/Context, skip reset" }
                    return@addAfterHook
                }
                ReflectCache.invokeMethod<Any>(drawer, "getWindowAttrs", context, mTmpAttrs)
            }
        }
    }
}

package com.SplashScreenAdvanced.xposedmodule.hook.systemui

import com.SplashScreenAdvanced.xposedmodule.data.preference.Preferences
import com.SplashScreenAdvanced.xposedmodule.hook.SystemUIHooker
import com.SplashScreenAdvanced.xposedmodule.hook.base.BaseHookHandler

/**
 * 此对象用于处理针对小米的 Hook
 */
object XiaomiHookHandler : BaseHookHandler() {

    /** 开始 Hook */
    override fun onHook() {
        /**
         * 背景 - 移除截图背景：开关关闭时不装 trampoline，开启时走零拷贝常量通道返回 false
         */
        SystemUIHooker.Members.isMiuiHome_TaskSnapshotHelperImpl
            .replaceConstant(false)
            .bindInstallToggle(module, Preferences.Background.REMOVE_BG_DRAWABLE) {
                prefs.get(Preferences.Background.REMOVE_BG_DRAWABLE)
            }

        /**
         * 背景 - 忽略深色模式：开关关闭时不装 trampoline，开启时走零拷贝常量通道返回 false
         */
        SystemUIHooker.Members.updateForceDarkSplashScreen_ForceDarkHelperStubImpl
            .replaceConstant(false)
            .bindInstallToggle(module, Preferences.Background.IGNORE_DARK_MODE) {
                prefs.get(Preferences.Background.IGNORE_DARK_MODE)
            }
    }
}

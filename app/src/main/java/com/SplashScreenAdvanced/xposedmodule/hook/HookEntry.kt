package com.SplashScreenAdvanced.xposedmodule.hook

import android.content.Context
import com.SplashScreenAdvanced.xposedmodule.data.Scope
import com.SplashScreenAdvanced.xposedmodule.data.preference.Preferences
import com.SplashScreenAdvanced.xposedmodule.hook.modern.MeguvizHookRuntime
import com.SplashScreenAdvanced.xposedmodule.hook.systemui.GenerateHookHandler
import com.SplashScreenAdvanced.xposedmodule.hook.utils.HostDexLookup
import com.SplashScreenAdvanced.xposedmodule.hook.utils.RemotePreferences
import com.SplashScreenAdvanced.xposedmodule.hook.utils.RemotePreferences.get
import com.SplashScreenAdvanced.xposedmodule.hook.utils.RemotePreferences.observe
import com.SplashScreenAdvanced.xposedmodule.utils.XMLog
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface

/**
 * libxposed 模块入口：兼容 API 101 与 API 102（含热重载）
 */
class HookEntry : XposedModule() {
    @Volatile
    private var processName: String = ""
    @Volatile
    private var isSystemServer: Boolean = false

    override fun onModuleLoaded(param: XposedModuleInterface.ModuleLoadedParam) {
        val proc: String? = param.processName
        initModule(proc.orEmpty(), param.isSystemServer)
    }

    /**
     * 初始化模块级单例（进程内全局状态）
     *
     * [onModuleLoaded] 与热重载后的 [onHotReloaded] 都需要执行
     */
    private fun initModule(processName: String, isSystemServer: Boolean) {
        this.processName = processName
        this.isSystemServer = isSystemServer
        XMLog.init(this)
        runCatching { RemotePreferences.init(this) }
            .onFailure { XMLog.e(it) }
        Preferences.Log.ENABLE_LOG.observe { XMLog.isDebugEnabled = it }
        Preferences.Log.ENABLE_LOG_TIMESTAMP.observe { XMLog.debugEnabledAtMillis = it }
        val prefSummary = runCatching {
            "force_enable=${Preferences.Display.FORCE_ENABLE_SPLASH_SCREEN.get()}, " +
                "force_show=${Preferences.Display.FORCE_SHOW_SPLASH_SCREEN.get()}, " +
                "force_show_list=${Preferences.AppList.FORCE_SHOW_SPLASH_SCREEN_LIST.get().size}, " +
                "custom_scope=${Preferences.Scope.ENABLE_CUSTOM_SCOPE.get()}"
        }.getOrElse { "unreadable: ${it.javaClass.simpleName}" }
        XMLog.i { "[Init] loaded in $processName (systemServer=$isSystemServer); $prefSummary" }
    }

    override fun onSystemServerStarting(param: XposedModuleInterface.SystemServerStartingParam) {
        val loader: ClassLoader? = param.classLoader
        if (loader == null) {
            XMLog.w { "[Android] onSystemServerStarting: classLoader is null, skip init" }
            return
        }
        AndroidHooker.init(this, loader)
    }

    override fun onPackageLoaded(param: XposedModuleInterface.PackageLoadedParam) {
        if (param.packageName != Scope.SYSTEM_UI) return
        val defaultLoader: ClassLoader? = param.defaultClassLoader
        SystemUIHooker.init(
            module = this,
            classLoader = defaultLoader,
            isFirstPackage = param.isFirstPackage,
            isPackageReady = false,
        )
    }

    override fun onPackageReady(param: XposedModuleInterface.PackageReadyParam) {
        if (param.packageName != Scope.SYSTEM_UI) return
        val readyLoader: ClassLoader? = param.classLoader
        val defaultLoader: ClassLoader? = param.defaultClassLoader
        SystemUIHooker.init(
            module = this,
            classLoader = readyLoader ?: defaultLoader,
            isFirstPackage = param.isFirstPackage,
            isPackageReady = true,
        )
    }

    /**
     * 热重载即将开始（运行在旧代码中），仅 API 102+ 触发。
     */
    override fun onHotReloading(param: XposedModuleInterface.HotReloadingParam): Boolean {
        if (apiVersion < XposedInterface.API_102) return false
        val state = runCatching {
            when {
                isSystemServer -> AndroidHooker.classLoader?.let { arrayOf<Any?>(it) }
                processName == Scope.SYSTEM_UI -> SystemUIHooker.classLoaderOrNull?.let {
                    arrayOf<Any?>(it, SystemUIHooker.appContext)
                }
                else -> null
            }
        }.getOrNull() ?: return false
        param.setSavedInstanceState(state)
        if (processName == Scope.SYSTEM_UI && !GenerateHookHandler.prepareHotReload()) {
            XMLog.i { "[SystemUI] hot reload deferred: splash call/removal still pending; retry after completion" }
            return false
        }
        HostDexLookup.closeBridge()
        return true
    }

    /**
     * 热重载完成（运行在新代码中），通过 [LibXposed102ReloadSession] 接管并清理上一代句柄，
     * 刷新 generation epoch 与反射缓存，并用上一代交接的 classLoader/Context 重装 Hook。
     */
    override fun onHotReloaded(param: XposedModuleInterface.HotReloadedParam) {
        if (apiVersion < XposedInterface.API_102) return
        val proc: String = (param.processName as String?).orEmpty()
        val state = param.savedInstanceState as? Array<*>
        val savedClassLoader = (state?.getOrNull(0) as? ClassLoader)
            ?: javaClass.classLoader
            ?: ClassLoader.getSystemClassLoader()
        MeguvizHookRuntime.cleanupReloadedHandles(this, proc, savedClassLoader, param)

        initModule(proc, param.isSystemServer)

        if (state == null) return
        when {
            param.isSystemServer ->
                (state.getOrNull(0) as? ClassLoader)?.let { AndroidHooker.init(this, it) }

            proc == Scope.SYSTEM_UI -> {
                val appContext = state.getOrNull(1) as? Context
                val classLoader = (state.getOrNull(0) as? ClassLoader) ?: appContext?.classLoader ?: return
                SystemUIHooker.reHook(this, classLoader, appContext)
            }
        }
    }
}

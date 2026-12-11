package com.SplashScreenAdvanced.xposedmodule.hook

import com.SplashScreenAdvanced.xposedmodule.data.preference.Preferences
import com.SplashScreenAdvanced.xposedmodule.hook.base.HookManager
import com.SplashScreenAdvanced.xposedmodule.hook.modern.MeguvizHookRuntime
import com.SplashScreenAdvanced.xposedmodule.hook.utils.DexHostQueries
import com.SplashScreenAdvanced.xposedmodule.hook.utils.HookExt.getField
import com.SplashScreenAdvanced.xposedmodule.hook.utils.HookExt.printLog
import com.SplashScreenAdvanced.xposedmodule.hook.utils.HostDexLookup
import com.SplashScreenAdvanced.xposedmodule.hook.utils.RemotePreferences.get
import com.SplashScreenAdvanced.xposedmodule.hook.utils.findMethod
import com.SplashScreenAdvanced.xposedmodule.hook.utils.toTyped
import com.SplashScreenAdvanced.xposedmodule.hook.utils.withMemberLookupBatch
import com.SplashScreenAdvanced.xposedmodule.utils.XMLog
import io.github.libxposed.api.XposedModule
import java.io.File

/**
 * Android 系统相关 Hook (`system_server`)
 */
object AndroidHooker {
    @Volatile
    var classLoader: ClassLoader? = null
        private set

    fun init(module: XposedModule, classLoader: ClassLoader) {
        this.classLoader = classLoader
        val runtime = MeguvizHookRuntime.getOrCreate(module, "system_server", classLoader)
        val servicesJar = sequenceOf(
            "/system/framework/services.jar",
            "/system_ext/framework/services.jar",
        ).firstOrNull { File(it).isFile }
        HostDexLookup.attach(classLoader, cacheDir = null, apkPath = servicesJar)
        try {
            withMemberLookupBatch(classLoader) {
                installHooks(runtime, module)
            }
        } finally {
            HostDexLookup.closeBridge()
        }
    }

    private fun installHooks(runtime: MeguvizHookRuntime, module: XposedModule) {
        val activityRecordClass = HostDexLookup.findClass(
            "com.android.server.wm.ActivityRecord",
            query = DexHostQueries.activityRecord,
        )
        if (activityRecordClass == null) {
            XMLog.e { "[Android] ActivityRecord not found, skip system_server hooks" }
            return
        }

        val launchedFromSystemSurface = activityRecordClass.findMethod {
            name = "launchedFromSystemSurface"
            parameterCount = 0
        }?.toTyped<Boolean>()

        var resolvedCount = 0
        val unresolvedNames = mutableListOf<String>()
        fun HookManager.counted(name: String): HookManager = also {
            if (it.member == null) unresolvedNames += name else resolvedCount++
        }

        HookManager(name = "validateStartingWindowTheme") {
            activityRecordClass.findMethod {
                name = "validateStartingWindowTheme"
                parameterCount = 3
            }
        }.counted("validateStartingWindowTheme").addBeforeHook({ true }) {
            val pkgName = args(1).string()
            val isForceShowSS = Preferences.Display.FORCE_ENABLE_SPLASH_SCREEN.get()
                || (Preferences.Display.FORCE_SHOW_SPLASH_SCREEN.get()
                && pkgName in Preferences.AppList.FORCE_SHOW_SPLASH_SCREEN_LIST.get()
                && (!Preferences.Display.REDUCE_SPLASH_SCREEN.get()
                || launchedFromSystemSurface?.invoke(instance) == true))

            if (isForceShowSS) resultTrue()
            printLog { "[Android] validateStartingWindowTheme():${if (isForceShowSS) "" else " not"} force show $pkgName splash screen" }
        }.startHook(runtime)

        val getStartingWindowTypeHook = HookManager(name = "getStartingWindowType") {
            activityRecordClass.findMethod {
                name = "getStartingWindowType"
                parameterCount = 7
            } ?: activityRecordClass.findMethod {
                name = "getStartingWindowType"
                parameters { types ->
                    types.size >= 2 &&
                        types[0] == Boolean::class.javaPrimitiveType &&
                        types[1] == Boolean::class.javaPrimitiveType
                }
            }
        }.counted("getStartingWindowType")

        HookManager(name = "showStartingWindow") {
            activityRecordClass.findMethod {
                name = "showStartingWindow"
                parameterCount = 7
            }
        }.counted("showStartingWindow").addBeforeHook({ true }) {
            val currentPkgName = instance!!.getField<String>("packageName")

            val isDisableSS = Preferences.Display.DISABLE_SPLASH_SCREEN.get()
            printLog { "[Android] showStartingWindow():${if (isDisableSS) "" else " not"} disable $currentPkgName splash screen" }
            if (isDisableSS) {
                resultNull()
                return@addBeforeHook
            }

            val isForceShow = Preferences.Display.FORCE_ENABLE_SPLASH_SCREEN.get()
                || (Preferences.Display.FORCE_SHOW_SPLASH_SCREEN.get()
                && currentPkgName in Preferences.AppList.FORCE_SHOW_SPLASH_SCREEN_LIST.get()
                && (!Preferences.Display.REDUCE_SPLASH_SCREEN.get()
                || launchedFromSystemSurface?.invoke(instance) == true))
            if (getStartingWindowTypeHook.member == null && isForceShow) {
                args(3).set(false)
                printLog { "[Android] showStartingWindow(): force processRunning=false for $currentPkgName (inlined type decision)" }
            }
        }.startHook(runtime)

        getStartingWindowTypeHook.addBeforeHook({ true }) {
            val taskSwitch = argOrNull(1) as? Boolean == true
            val isHotStartCompatible = Preferences.Display.ENABLE_HOT_START_COMPATIBLE.get()
                && Preferences.Display.FORCE_ENABLE_SPLASH_SCREEN.get()
                && taskSwitch
            if (isHotStartCompatible) result = 2
            printLog { "[Android] getStartingWindowType():${if (isHotStartCompatible) "" else " not"} set result to 2" }
        }.addAfterHook({ true }) {
            if (Preferences.Display.FORCE_ENABLE_SPLASH_SCREEN.get() && (result as? Int) == 0) {
                result = 2
                printLog { "[Android] getStartingWindowType(): force NONE -> SPLASH_SCREEN(2)" }
            }
        }.startHook(runtime)

        // isSplashScreenStyleEmpty 在 ROM 上的常量覆写（若存在）按开关动态挂载至 FusedConstantDispatchChannel
        HookManager(name = "isSplashScreenStyleEmpty") {
            activityRecordClass.findMethod {
                name = "isSplashScreenStyleEmpty"
                parameterCount = 0
            }
        }.replaceConstant(false).bindInstallToggle(module, Preferences.Display.FORCE_ENABLE_SPLASH_SCREEN) {
            Preferences.Display.FORCE_ENABLE_SPLASH_SCREEN.get()
        }

        val diag = runtime.diagnosticsSummary()
        XMLog.i {
            "[Android] installHooks finished: backend=${runtime.backendId}, resolved=$resolvedCount" +
                (if (unresolvedNames.isEmpty()) "" else ", unresolved=${unresolvedNames.joinToString()}") +
                if (diag.isEmpty()) "" else ", $diag"
        }

        if ("getStartingWindowType" in unresolvedNames) {
            val candidates = activityRecordClass.declaredMethods
                .filter { it.name.contains("startingWindow", ignoreCase = true) }
                .joinToString { m ->
                    "${m.name}(${m.parameterTypes.joinToString(",") { it.simpleName }})"
                }
            XMLog.w { "[Android] getStartingWindowType unresolved; ActivityRecord candidates: $candidates" }
        }
    }
}

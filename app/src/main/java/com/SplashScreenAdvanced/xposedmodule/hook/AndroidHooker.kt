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
import com.SplashScreenAdvanced.xposedmodule.hook.utils.makeAccessible
import com.SplashScreenAdvanced.xposedmodule.hook.utils.withMemberLookupBatch
import com.SplashScreenAdvanced.xposedmodule.utils.DeviceUtils
import com.SplashScreenAdvanced.xposedmodule.utils.XMLog
import io.github.libxposed.api.XposedModule
import java.io.File

/**
 * Android 系统框架 Hook (`system_server`)，兼容 Android 12–18+（含 API 38 签名演进兜底）。
 */
object AndroidHooker {
    @Volatile
    var classLoader: ClassLoader? = null
        private set

    fun init(module: XposedModule, classLoader: ClassLoader) {
        this.classLoader = classLoader
        val runtime = MeguvizHookRuntime.getOrCreate(module, "system_server", classLoader)
        val servicesJar = sequenceOf("/system/framework/services.jar", "/system_ext/framework/services.jar")
            .firstOrNull { File(it).isFile }
        HostDexLookup.attach(classLoader, cacheDir = null, apkPath = servicesJar)
        try {
            withMemberLookupBatch(classLoader) { installHooks(runtime, module) }
        } finally {
            HostDexLookup.closeBridge()
        }
    }

    private fun installHooks(runtime: MeguvizHookRuntime, module: XposedModule) {
        val activityRecordClass = HostDexLookup.findClass(
            "com.android.server.wm.ActivityRecord",
            query = DexHostQueries.activityRecord,
        ) ?: run {
            XMLog.e { "[Android] ActivityRecord not found, skip system_server hooks" }
            return
        }

        val launchedFromSystemSurface = activityRecordClass.findMethod {
            name = "launchedFromSystemSurface"
            parameterCount = 0
        }?.makeAccessible()

        fun shouldForceShow(instance: Any?, pkgName: String?): Boolean {
            if (Preferences.Display.FORCE_ENABLE_SPLASH_SCREEN.get()) return true
            if (pkgName.isNullOrEmpty() || !Preferences.Display.FORCE_SHOW_SPLASH_SCREEN.get()) return false
            if (pkgName !in Preferences.AppList.FORCE_SHOW_SPLASH_SCREEN_LIST.get()) return false
            return !Preferences.Display.REDUCE_SPLASH_SCREEN.get() ||
                runCatching { launchedFromSystemSurface?.invoke(instance) as? Boolean }.getOrNull() == true
        }

        var resolvedCount = 0
        val unresolvedNames = mutableListOf<String>()
        fun HookManager.counted(name: String): HookManager = also {
            if (it.member == null) unresolvedNames += name else resolvedCount++
        }

        HookManager(name = "validateStartingWindowTheme") {
            activityRecordClass.findMethod { name = "validateStartingWindowTheme"; parameterCount = 3 }
                ?: activityRecordClass.findMethod {
                    name = "validateStartingWindowTheme"
                    parameters { types -> types.size >= 2 && String::class.java in types }
                }
        }.counted("validateStartingWindowTheme").addBeforeHook({ true }) {
            val pkgName = (if (argCount == 3) argOrNull(1) as? String else null)
                ?: (0 until argCount).firstNotNullOfOrNull { argOrNull(it) as? String }
            val forceShow = shouldForceShow(instance, pkgName)
            if (forceShow) resultTrue()
            printLog { "[Android] validateStartingWindowTheme():${if (forceShow) "" else " not"} force show $pkgName splash screen" }
        }.startHook(runtime)

        val getStartingWindowTypeHook = HookManager(name = "getStartingWindowType") {
            activityRecordClass.findMethod {
                name = "getStartingWindowType"
                parameterCount = 7
                returnType = Int::class.javaPrimitiveType
            } ?: activityRecordClass.findMethod {
                name = "getStartingWindowType"
                returnType = Int::class.javaPrimitiveType
                parameters { types ->
                    types.size >= 2 &&
                        types[0] == Boolean::class.javaPrimitiveType &&
                        types[1] == Boolean::class.javaPrimitiveType
                }
            }
        }.counted("getStartingWindowType")

        val showStartingWindowHook = HookManager(name = "showStartingWindow") {
            activityRecordClass.findMethod { name = "showStartingWindow"; parameterCount = 7 }
                ?: activityRecordClass.findMethod {
                    name = "showStartingWindow"
                    parameters { types -> types.size >= 5 && types.count { it == Boolean::class.javaPrimitiveType } >= 3 }
                }
        }.counted("showStartingWindow")
        val processRunningIdx = (showStartingWindowHook.member as? java.lang.reflect.Method)?.parameterTypes?.let { types ->
            if (types.getOrNull(3) == Boolean::class.javaPrimitiveType) 3
            else types.indices.filter { types[it] == Boolean::class.javaPrimitiveType }.getOrNull(2)
        }
        showStartingWindowHook.addBeforeHook({ true }) {
            val pkgName = instance?.getField<String>("packageName")
            val disable = Preferences.Display.DISABLE_SPLASH_SCREEN.get()
            printLog { "[Android] showStartingWindow():${if (disable) "" else " not"} disable $pkgName splash screen" }
            if (disable) {
                resultNull()
                return@addBeforeHook
            }
            if (getStartingWindowTypeHook.member == null && shouldForceShow(instance, pkgName)) {
                val boolIdx = processRunningIdx
                    ?: if (argOrNull(3) is Boolean) 3 else (0 until argCount).filter { argOrNull(it) is Boolean }.getOrNull(2)
                if (boolIdx != null) {
                    args(boolIdx).set(false)
                    printLog { "[Android] showStartingWindow(): force processRunning=false for $pkgName (inlined type decision)" }
                }
            }
        }.startHook(runtime)

        getStartingWindowTypeHook.addBeforeHook({ true }) {
            val taskSwitch = argOrNull(1) as? Boolean == true
            val hotStart = Preferences.Display.ENABLE_HOT_START_COMPATIBLE.get() &&
                Preferences.Display.FORCE_ENABLE_SPLASH_SCREEN.get() && taskSwitch
            if (hotStart) result = 2
            printLog { "[Android] getStartingWindowType():${if (hotStart) "" else " not"} set result to 2" }
        }.addAfterHook({ true }) {
            if (Preferences.Display.FORCE_ENABLE_SPLASH_SCREEN.get() && (result as? Int) == 0) {
                result = 2
                printLog { "[Android] getStartingWindowType(): force NONE -> SPLASH_SCREEN(2)" }
            }
        }.startHook(runtime)

        HookManager(name = "isSplashScreenStyleEmpty") {
            activityRecordClass.findMethod { name = "isSplashScreenStyleEmpty"; parameterCount = 0 }
        }.replaceConstant(false).bindInstallToggle(module, Preferences.Display.FORCE_ENABLE_SPLASH_SCREEN) {
            Preferences.Display.FORCE_ENABLE_SPLASH_SCREEN.get()
        }

        val diag = runtime.diagnosticsSummary()
        XMLog.i {
            "[Android] installHooks finished: backend=${runtime.backendId}, api=${DeviceUtils.apiTag()}, resolved=$resolvedCount" +
                (if (unresolvedNames.isEmpty()) "" else ", unresolved=${unresolvedNames.joinToString()}") +
                if (diag.isEmpty()) "" else ", $diag"
        }
        if ("getStartingWindowType" in unresolvedNames) {
            val candidates = activityRecordClass.declaredMethods
                .filter { it.name.contains("startingWindow", ignoreCase = true) }
                .joinToString { m -> "${m.name}(${m.parameterTypes.joinToString(",") { it.simpleName }})" }
            XMLog.w { "[Android] getStartingWindowType unresolved; ActivityRecord candidates: $candidates" }
        }
    }
}

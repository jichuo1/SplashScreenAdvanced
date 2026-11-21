package com.SplashScreenAdvanced.xposedmodule.hook

import android.app.Application
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.pm.ComponentInfo
import android.graphics.drawable.Drawable
import com.SplashScreenAdvanced.xposedmodule.data.Scope
import com.SplashScreenAdvanced.xposedmodule.hook.SystemUIHooker.init
import com.SplashScreenAdvanced.xposedmodule.hook.base.HookManager
import com.SplashScreenAdvanced.xposedmodule.hook.modern.MeguvizHookRuntime
import com.SplashScreenAdvanced.xposedmodule.hook.systemui.BgHookHandler
import com.SplashScreenAdvanced.xposedmodule.hook.systemui.BottomHookHandler
import com.SplashScreenAdvanced.xposedmodule.hook.systemui.GenerateHookHandler
import com.SplashScreenAdvanced.xposedmodule.hook.systemui.IconHookHandler
import com.SplashScreenAdvanced.xposedmodule.hook.systemui.OplusHookHandler
import com.SplashScreenAdvanced.xposedmodule.hook.systemui.ScopeHookHandler
import com.SplashScreenAdvanced.xposedmodule.hook.systemui.XiaomiHookHandler
import com.SplashScreenAdvanced.xposedmodule.hook.utils.DexHostQueries
import com.SplashScreenAdvanced.xposedmodule.hook.utils.HookExt.loadHookHandler
import com.SplashScreenAdvanced.xposedmodule.hook.utils.HostDexLookup
import com.SplashScreenAdvanced.xposedmodule.hook.utils.classOf
import com.SplashScreenAdvanced.xposedmodule.hook.utils.findConstructor
import com.SplashScreenAdvanced.xposedmodule.hook.utils.findMethod
import com.SplashScreenAdvanced.xposedmodule.hook.utils.toClass
import com.SplashScreenAdvanced.xposedmodule.hook.utils.toClassOrNull
import com.SplashScreenAdvanced.xposedmodule.hook.utils.withMemberLookupBatch
import com.SplashScreenAdvanced.xposedmodule.utils.DeviceUtils
import com.SplashScreenAdvanced.xposedmodule.utils.DeviceUtils.isColorOS
import com.SplashScreenAdvanced.xposedmodule.utils.DeviceUtils.isHyperOS
import com.SplashScreenAdvanced.xposedmodule.utils.XMLog
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Executable
import java.util.concurrent.atomic.AtomicBoolean

/**
 * SystemUI 进程内的 Hook 入口
 */
object SystemUIHooker {

    lateinit var module: XposedModule
        private set

    lateinit var classLoader: ClassLoader
        private set

    lateinit var runtime: MeguvizHookRuntime
        private set

    /** 宿主（SystemUI）Application 的 Context */
    @Volatile
    var appContext: Context? = null
        private set

    /** 当前用户 ID */
    val appUserId: Int = android.os.Process.myUid() / 100000

    object Members {
        private val registry = mutableListOf<HookManager>()

        internal val allHooks: List<HookManager> get() = registry

        private fun registered(
            name: String,
            createCondition: Boolean = true,
            block: () -> Executable?,
        ): HookManager = HookManager(createCondition, name, block).also { registry += it }

        private val splashscreenContentDrawerClass by lazy {
            HostDexLookup.findClass(
                "com.android.wm.shell.startingsurface.SplashscreenContentDrawer",
                query = DexHostQueries.splashscreenContentDrawer,
            )
        }

        /** A15+ 为 StartingWindowViewBuilder, A14 为 SplashViewBuilder */
        private val startingWindowViewBuilderClass by lazy {
            val outerName = splashscreenContentDrawerClass?.name
            HostDexLookup.findClass(
                $$"com.android.wm.shell.startingsurface.SplashscreenContentDrawer$StartingWindowViewBuilder",
                $$"com.android.wm.shell.startingsurface.SplashscreenContentDrawer$SplashViewBuilder",
                *(outerName?.let {
                    arrayOf(
                        "$it\$StartingWindowViewBuilder",
                        "$it\$SplashViewBuilder",
                    )
                } ?: emptyArray()),
                query = DexHostQueries.startingWindowViewBuilder(outerName),
            )
        }

        private val baseIconFactoryClass by lazy {
            HostDexLookup.findClass(
                "com.android.launcher3.icons.BaseIconFactory",
                query = DexHostQueries.baseIconFactory,
            )
        }

        private val oplusStartingWindowManagerClass by lazy {
            HostDexLookup.findClass(
                "com.android.wm.shell.startingsurface.OplusShellStartingWindowManager",
                query = DexHostQueries.oplusStartingWindowManager,
            )
        }

        val makeSplashScreenContentView = registered("makeSplashScreenContentView") {
            splashscreenContentDrawerClass?.let { owner ->
                owner.findMethod {
                    name = "makeSplashScreenContentView"
                    parameters { types ->
                        types.any {
                            it == classOf<ActivityInfo>() || it.name.endsWith("StartingWindowInfo")
                        }
                    }
                } ?: owner.findMethod { name = "makeSplashScreenContentView" }
            }
        }
        val getWindowAttrs = registered("getWindowAttrs") {
            splashscreenContentDrawerClass?.findMethod {
                name = "getWindowAttrs"
                parameterCount = 2
            }
        }
        val getBGColorFromCache = registered("getBGColorFromCache") {
            splashscreenContentDrawerClass?.findMethod {
                name = "getBGColorFromCache"
                parameterCount = 2
            }
        }
        val startingWindowViewBuilderConstructor = registered("startingWindowViewBuilderConstructor") {
            startingWindowViewBuilderClass?.findConstructor { parameterCount { it >= 2 } }
        }
        val createIconDrawable = registered("createIconDrawable") {
            startingWindowViewBuilderClass?.findMethod { name = "createIconDrawable" }
        }
        val chooseStyle_SplashViewBuilder = registered("chooseStyle_SplashViewBuilder") {
            startingWindowViewBuilderClass?.findMethod { name = "chooseStyle" }
        }
        val build_StartingWindowViewBuilder = registered("build_StartingWindowViewBuilder") {
            startingWindowViewBuilderClass?.findMethod { name = "build" }
        }
        val canUseIcon_SplashscreenContentDrawer = registered("canUseIcon_SplashscreenContentDrawer") {
            splashscreenContentDrawerClass?.findMethod {
                name = "canUseIcon"
                parameterCount = 1
            }
        }
        val immobileIconDrawableConstructor = registered("immobileIconDrawableConstructor") {
            HostDexLookup.findClass(
                $$"com.android.wm.shell.startingsurface.SplashscreenIconDrawableFactory$ImmobileIconDrawable",
                query = DexHostQueries.immobileIconDrawable,
            )?.findConstructor()
        }
        val preDrawIcon_ImmobileIconDrawable = registered("preDrawIcon_ImmobileIconDrawable") {
            HostDexLookup.findClass(
                $$"com.android.wm.shell.startingsurface.SplashscreenIconDrawableFactory$ImmobileIconDrawable",
                query = DexHostQueries.immobileIconDrawable,
            )?.findMethod {
                name = "preDrawIcon"
                parameterCount { it >= 2 }
            }
        }
        val iconColor_constructor = registered("iconColor_constructor") {
            val outerName = splashscreenContentDrawerClass?.name
            HostDexLookup.findClass(
                $$"com.android.wm.shell.startingsurface.SplashscreenContentDrawer$ColorCache$IconColor",
                *(outerName?.let { arrayOf("$it\$ColorCache\$IconColor") } ?: emptyArray()),
                query = DexHostQueries.iconColor(outerName),
            )?.findConstructor()
        }
        val getIcon_IconProvider = registered("getIcon_IconProvider", !isColorOS) {
            HostDexLookup.findClass(
                "com.android.launcher3.icons.IconProvider",
                query = DexHostQueries.iconProvider,
            )?.let { owner ->
                owner.findMethod {
                    name = "getIcon"
                    parameterCount = 2
                    parameters { types ->
                        Integer.TYPE in types &&
                            (classOf<ActivityInfo>() in types || classOf<ComponentInfo>() in types)
                    }
                } ?: owner.findMethod {
                    name = "getIcon"
                    parameterCount = 2
                    parameters { types -> Integer.TYPE in types }
                }
            }
        }
        val normalizeAndWrapToAdaptiveIcon = registered("normalizeAndWrapToAdaptiveIcon") {
            baseIconFactoryClass?.findMethod { name = "normalizeAndWrapToAdaptiveIcon" }
        }
        val createIconBitmap_BaseIconFactory = registered("createIconBitmap_BaseIconFactory") {
            baseIconFactoryClass?.findMethod {
                name = "createIconBitmap"
                parameters(Drawable::class, Float::class, Int::class)
            }
        }
        val build_SplashScreenViewBuilder = registered("build_SplashScreenViewBuilder") {
            $$"android.window.SplashScreenView$Builder".toClassOrNull(loader = classLoader)?.findMethod {
                name = "build"
            }
        }
        val removeStartingWindow = registered("removeStartingWindow") {
            HostDexLookup.findClass(
                "com.android.wm.shell.ShellTaskOrganizer",
                query = DexHostQueries.shellTaskOrganizer,
            )?.findMethod {
                name = "removeStartingWindow"
            }
        }
        val drawThemeBGColor = registered("drawThemeBGColor") {
            splashscreenContentDrawerClass?.findMethod {
                name = "drawThemeBGColor"
                parameterCount = 2
            }
        }
        val estimateTaskBackgroundColor = registered("estimateTaskBackgroundColor") {
            sequenceOf(
                "com.android.wm.shell.startingsurface.SplashscreenWindowCreator",
                "com.android.wm.shell.startingsurface.AbsSplashWindowCreator",
            ).firstNotNullOfOrNull { className ->
                className.toClassOrNull(loader = classLoader)?.findMethod {
                    name = "estimateTaskBackgroundColor"
                    parameterCount = 1
                }
            } ?: HostDexLookup.findClass(
                "estimateTaskBackgroundColor",
                query = DexHostQueries.estimateTaskBackgroundColor,
            )?.findMethod {
                name = "estimateTaskBackgroundColor"
                parameterCount = 1
            }
        }
        val getBackgroundColor_StartingSurface = registered("getBackgroundColor_StartingSurface") {
            $$"com.android.wm.shell.startingsurface.StartingWindowController$StartingSurfaceImpl"
                .toClassOrNull(loader = classLoader)?.findMethod {
                    name = "getBackgroundColor"
                    parameterCount = 1
                } ?: HostDexLookup.findClass(
                "startingSurfaceBgColor",
                query = DexHostQueries.startingSurfaceBgColor,
            )?.findMethod {
                name = "getBackgroundColor"
                parameterCount = 1
            }
        }
        val canUseContext_PreloadData = registered("canUseContext_PreloadData") {
            val outerName = splashscreenContentDrawerClass?.name
            HostDexLookup.findClass(
                $$"com.android.wm.shell.startingsurface.SplashscreenContentDrawer$PreloadData",
                *(outerName?.let { arrayOf("$it\$PreloadData") } ?: emptyArray()),
                query = DexHostQueries.preloadData(outerName),
            )?.findMethod {
                name = "canUseContext"
                parameterCount = 2
            }
        }

        // Xiaomi
        val isMiuiHome_TaskSnapshotHelperImpl = registered(
            "isMiuiHome_TaskSnapshotHelperImpl",
            isHyperOS && HostDexLookup.findClass("android.app.TaskSnapshotHelperImpl") != null,
        ) {
            HostDexLookup.findClass("android.app.TaskSnapshotHelperImpl")?.findMethod {
                name = "isMiuiHome"
                parameters(String::class)
            }
        }
        val updateForceDarkSplashScreen_ForceDarkHelperStubImpl = registered(
            "updateForceDarkSplashScreen_ForceDarkHelperStubImpl",
            isHyperOS,
        ) {
            $$"android.window.SplashScreenView$Builder".toClassOrNull(loader = classLoader)?.findMethod {
                name = "isStaringWindowUnderNightMode"
                emptyParameters()
            } ?: "android.view.ForceDarkHelperStubImpl".toClassOrNull(loader = classLoader)?.findMethod {
                name = "updateForceDarkSplashScreen"
            }
        }

        // Oplus
        val setContentViewBackground_OplusShellStartingWindowManager = registered(
            "setContentViewBackground_OplusShellStartingWindowManager",
            isColorOS,
        ) {
            oplusStartingWindowManagerClass?.findMethod { name = "setContentViewBackground" }
        }
        val getIconExt_OplusShellStartingWindowManager = registered(
            "getIconExt_OplusShellStartingWindowManager",
            isColorOS,
        ) {
            oplusStartingWindowManagerClass?.findMethod {
                name = "getIconExt"
                parameterCount { it >= 4 }
            }
        }
        val getWindowAttrsIfPresent_OplusShellStartingWindowManager = registered(
            "getWindowAttrsIfPresent_OplusShellStartingWindowManager",
            isColorOS,
        ) {
            oplusStartingWindowManagerClass?.findMethod { name = "getWindowAttrsIfPresent" }
        }
    }

    private val isHooked = AtomicBoolean(false)

    fun init(module: XposedModule, classLoader: ClassLoader) {
        this.module = module
        this.classLoader = classLoader
        this.runtime = MeguvizHookRuntime.getOrCreate(module, Scope.SYSTEM_UI, classLoader)

        val attachHook = HookManager(name = "Application.attach") {
            "android.app.Application".toClass(loader = classLoader).findMethod {
                name = "attach"
                parameters(Context::class)
            }
        }
        attachHook.addAfterHook({ true }) {
            if (!hasResult) return@addAfterHook
            val application = instance as? Application ?: return@addAfterHook
            if (application.baseContext == null || application.packageName != Scope.SYSTEM_UI) return@addAfterHook
            if (!isHooked.compareAndSet(false, true)) return@addAfterHook
            appContext = application
            XMLog.i { "[SystemUI] captured Application: ${application.javaClass.name}" }
            onHook()
            attachHook.unhook()
        }.startHook(runtime)
        XMLog.i { "[SystemUI] init: Application.attach ${if (attachHook.member != null) "resolved" else "UNRESOLVED"}" }
    }

    fun reHook(module: XposedModule, classLoader: ClassLoader, appContext: Context?) {
        this.module = module
        this.classLoader = classLoader
        this.runtime = MeguvizHookRuntime.getOrCreate(module, Scope.SYSTEM_UI, classLoader)
        val application = (appContext as? Application) ?: (appContext?.applicationContext as? Application)
        if (application?.packageName != Scope.SYSTEM_UI) {
            XMLog.w { "[SystemUI] reHook: no verified SystemUI Application" }
            return
        }
        this.appContext = application
        isHooked.set(true)
        onHook()
    }

    private fun onHook() {
        HostDexLookup.attach(
            classLoader = classLoader,
            cacheDir = appContext?.cacheDir,
            apkPath = appContext?.applicationInfo?.sourceDir,
            context = appContext,
        )
        try {
            withMemberLookupBatch(classLoader) {
                installHooks()
            }
        } finally {
            HostDexLookup.closeBridge()
        }
    }

    private fun installHooks() {
        loadHookHandler(
            GenerateHookHandler,
            ScopeHookHandler,
            IconHookHandler,
            BottomHookHandler,
            BgHookHandler,
            XiaomiHookHandler,
            OplusHookHandler,
        )

        var resolvedCount = 0
        val unresolvedNames = mutableListOf<String>()
        Members.allHooks.forEach { hookManager ->
            if (!hookManager.isToggleBound) {
                if (hookManager.member == null) unresolvedNames += hookManager.name else resolvedCount++
                runCatching { hookManager.startHook(runtime) }
                    .onFailure { XMLog.e(it) }
            }
        }
        XMLog.i {
            "[SystemUI] installHooks finished: backend=${runtime.backendId}, rom=${DeviceUtils.describeRom()}, resolved=$resolvedCount" +
                if (unresolvedNames.isEmpty()) "" else ", unresolved=${unresolvedNames.joinToString()}"
        }
    }
}

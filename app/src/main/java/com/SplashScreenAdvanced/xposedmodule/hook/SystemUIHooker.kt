package com.SplashScreenAdvanced.xposedmodule.hook

import android.app.Application
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.ComponentInfo
import android.content.pm.PackageItemInfo
import android.graphics.drawable.Drawable
import com.SplashScreenAdvanced.xposedmodule.data.Scope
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
import com.SplashScreenAdvanced.xposedmodule.hook.utils.SplashIconFactoryResolver
import com.SplashScreenAdvanced.xposedmodule.hook.utils.SystemUIBootstrapState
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

/** SystemUI 进程内 Hook 入口（支持 Android 12–18 弹性方法签名回退与 API 102 热重载）。 */
object SystemUIHooker {

    lateinit var module: XposedModule
        private set

    private val initLock = Any()
    private val bootstrap = SystemUIBootstrapState()
    private var attachHook: HookManager? = null
    @Volatile private var handlersLoaded = false

    val classLoaderOrNull: ClassLoader?
        get() = bootstrap.classLoader ?: appContext?.classLoader ?: appContext?.javaClass?.classLoader

    val classLoader: ClassLoader
        get() = classLoaderOrNull ?: throw IllegalStateException("SystemUIHooker.classLoader has not been initialized")

    lateinit var runtime: MeguvizHookRuntime
        private set

    @Volatile
    var appContext: Context? = null
        private set

    val appUserId: Int = android.os.Process.myUid() / 100000

    object Members {
        private val registry = mutableListOf<HookManager>()
        internal val allHooks: List<HookManager> get() = registry

        private fun registered(name: String, createCondition: Boolean = true, block: () -> Executable?): HookManager =
            HookManager(createCondition, name, block).also { registry += it }

        private fun Class<*>?.findMethodExactOrMinArgs(methodName: String, exactCount: Int) =
            this?.findMethod { name = methodName; parameterCount = exactCount }
                ?: this?.findMethod { name = methodName; parameterCount { it >= exactCount } }

        private fun innerCandidates(defaultFqn: String, outerName: String?, vararg suffixes: String): Array<String> =
            buildList {
                add(defaultFqn)
                if (outerName != null) suffixes.forEach { add("$outerName$$it") }
            }.toTypedArray()

        private val splashscreenContentDrawerClass by lazy {
            HostDexLookup.findClass(
                "com.android.wm.shell.startingsurface.SplashscreenContentDrawer",
                query = DexHostQueries.splashscreenContentDrawer,
            )
        }

        private val startingWindowViewBuilderClass by lazy {
            val outer = splashscreenContentDrawerClass?.name
            HostDexLookup.findClass(
                $$"com.android.wm.shell.startingsurface.SplashscreenContentDrawer$StartingWindowViewBuilder",
                $$"com.android.wm.shell.startingsurface.SplashscreenContentDrawer$SplashViewBuilder",
                *(outer?.let { arrayOf("$it\$StartingWindowViewBuilder", "$it\$SplashViewBuilder") } ?: emptyArray()),
                query = DexHostQueries.startingWindowViewBuilder(outer),
            )
        }

        private val immobileIconDrawableClass by lazy {
            HostDexLookup.findClass(
                $$"com.android.wm.shell.startingsurface.SplashscreenIconDrawableFactory$ImmobileIconDrawable",
                query = DexHostQueries.immobileIconDrawable,
            )
        }

        internal val highResIconProviderClass by lazy {
            SplashIconFactoryResolver.resolveHighResIconProvider(splashscreenContentDrawerClass, classLoader)
        }

        internal val iconProviderClass by lazy {
            SplashIconFactoryResolver.resolveIconProvider(
                drawerClass = splashscreenContentDrawerClass,
                highResIconProviderClass = highResIconProviderClass,
                classLoader = classLoader,
                isHyperOS = isHyperOS,
                dexFallback = { HostDexLookup.findClass(query = DexHostQueries.iconProvider) },
            )
        }

        internal val baseIconFactoryClass by lazy {
            SplashIconFactoryResolver.resolveBaseIconFactory(
                builderClass = startingWindowViewBuilderClass,
                drawerClass = splashscreenContentDrawerClass,
                iconProviderClass = iconProviderClass,
                classLoader = classLoader,
                isHyperOS = isHyperOS,
                dexFallback = { HostDexLookup.findClass(query = DexHostQueries.baseIconFactory) },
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
                    parameters { types -> types.any { it == classOf<ActivityInfo>() || it.name.endsWith("StartingWindowInfo") } }
                } ?: owner.findMethod { name = "makeSplashScreenContentView" }
            }
        }
        val getWindowAttrs = registered("getWindowAttrs") { splashscreenContentDrawerClass.findMethodExactOrMinArgs("getWindowAttrs", 2) }
        val getBGColorFromCache = registered("getBGColorFromCache") { splashscreenContentDrawerClass.findMethodExactOrMinArgs("getBGColorFromCache", 2) }
        val startingWindowViewBuilderConstructor = registered("startingWindowViewBuilderConstructor") {
            startingWindowViewBuilderClass?.findConstructor { parameterCount { it >= 2 } }
        }
        val createIconDrawable = registered("createIconDrawable") { startingWindowViewBuilderClass?.findMethod { name = "createIconDrawable" } }
        val processAdaptiveIcon_StartingWindowViewBuilder = registered("processAdaptiveIcon_StartingWindowViewBuilder") {
            startingWindowViewBuilderClass?.let { owner ->
                owner.findMethod {
                    name = "processAdaptiveIcon"; parameterCount = 1
                    parameters { Drawable::class.java.isAssignableFrom(it[0]) }
                } ?: owner.findMethod {
                    name = "processAdaptiveIcon"; parameterCount { it >= 1 }
                    parameters { types -> types.any { Drawable::class.java.isAssignableFrom(it) } }
                }
            }
        }
        val chooseStyle_SplashViewBuilder = registered("chooseStyle_SplashViewBuilder") { startingWindowViewBuilderClass?.findMethod { name = "chooseStyle" } }
        val build_StartingWindowViewBuilder = registered("build_StartingWindowViewBuilder") { startingWindowViewBuilderClass?.findMethod { name = "build" } }
        val canUseIcon_SplashscreenContentDrawer = registered("canUseIcon_SplashscreenContentDrawer") {
            splashscreenContentDrawerClass.findMethodExactOrMinArgs("canUseIcon", 1)
        }
        val immobileIconDrawableConstructor = registered("immobileIconDrawableConstructor") { immobileIconDrawableClass?.findConstructor() }
        val preDrawIcon_ImmobileIconDrawable = registered("preDrawIcon_ImmobileIconDrawable") {
            immobileIconDrawableClass?.findMethod { name = "preDrawIcon"; parameterCount { it >= 2 } }
        }
        val iconColor_constructor = registered("iconColor_constructor") {
            val outer = splashscreenContentDrawerClass?.name
            HostDexLookup.findClass(
                *innerCandidates($$"com.android.wm.shell.startingsurface.SplashscreenContentDrawer$ColorCache$IconColor", outer, "ColorCache\$IconColor"),
                query = DexHostQueries.iconColor(outer),
            )?.findConstructor()
        }
        val getIcon_HighResIconProvider = registered("getIcon_HighResIconProvider", !isColorOS) {
            highResIconProviderClass?.let { owner ->
                owner.findMethod {
                    name = "getIcon"; parameterCount = 3
                    parameters { (classOf<ActivityInfo>() in it || classOf<ComponentInfo>() in it) && Integer.TYPE in it }
                } ?: owner.findMethod {
                    name = "getIcon"; parameterCount { it in 1..3 }
                    parameters { classOf<ActivityInfo>() in it || classOf<ComponentInfo>() in it }
                }
            }
        }
        val getIcon_IconProvider = registered("getIcon_IconProvider", !isColorOS) {
            iconProviderClass?.let { owner ->
                owner.findMethod {
                    name = "getIcon"; parameterCount = 2
                    parameters { Integer.TYPE in it && (classOf<ActivityInfo>() in it || classOf<ComponentInfo>() in it) }
                } ?: owner.findMethod {
                    name = "getIcon"; parameterCount = 2; parameters { Integer.TYPE in it }
                } ?: owner.findMethod {
                    name = "getIcon"; parameterCount = 1
                    parameters { classOf<ActivityInfo>() in it || classOf<ComponentInfo>() in it }
                } ?: owner.findMethod {
                    name = "getIcon"; parameterCount = 3
                    parameters { Integer.TYPE in it && (classOf<PackageItemInfo>() in it || classOf<ApplicationInfo>() in it) }
                }
            }
        }
        val createScaledBitmap_BaseIconFactory = registered("createScaledBitmap_BaseIconFactory") {
            baseIconFactoryClass?.let { owner ->
                owner.findMethod {
                    name = "createScaledBitmap"; parameterCount = 2
                    parameters { Drawable::class.java.isAssignableFrom(it[0]) && it[1] == Integer.TYPE }
                } ?: owner.findMethod {
                    name = "createScaledBitmap"; parameterCount { it >= 1 }
                    parameters { Drawable::class.java.isAssignableFrom(it[0]) }
                }
            }
        }
        val createBadgedIconBitmap_BaseIconFactory = registered("createBadgedIconBitmap_BaseIconFactory") {
            baseIconFactoryClass?.let { owner ->
                owner.findMethod { name = "createBadgedIconBitmap"; parameterCount = 2; parameters { Drawable::class.java.isAssignableFrom(it[0]) } }
                    ?: owner.findMethod { name = "createBadgedIconBitmap"; parameterCount = 1; parameters { Drawable::class.java.isAssignableFrom(it[0]) } }
            }
        }
        val wrapToAdaptiveIcon_BaseIconFactory = registered("wrapToAdaptiveIcon_BaseIconFactory") {
            baseIconFactoryClass?.let { owner ->
                owner.findMethod { name = "wrapToAdaptiveIcon"; parameterCount = 2; parameters { Drawable::class.java.isAssignableFrom(it[0]) } }
                    ?: owner.findMethod { name = "wrapToAdaptiveIcon"; parameterCount = 1; parameters { Drawable::class.java.isAssignableFrom(it[0]) } }
            }
        }
        val normalizeAndWrapToAdaptiveIcon = registered("normalizeAndWrapToAdaptiveIcon") {
            baseIconFactoryClass?.findMethod { name = "normalizeAndWrapToAdaptiveIcon" }
        }
        val createIconBitmap_BaseIconFactory = registered("createIconBitmap_BaseIconFactory") {
            baseIconFactoryClass?.findMethod { name = "createIconBitmap"; parameters(Drawable::class, Float::class, Int::class) }
        }
        val build_SplashScreenViewBuilder = registered("build_SplashScreenViewBuilder") {
            $$"android.window.SplashScreenView$Builder".toClassOrNull(classLoader)?.findMethod { name = "build" }
        }
        val removeStartingWindow = registered("removeStartingWindow") {
            HostDexLookup.findClass("com.android.wm.shell.ShellTaskOrganizer", query = DexHostQueries.shellTaskOrganizer)
                ?.findMethod { name = "removeStartingWindow" }
        }
        val drawThemeBGColor = registered("drawThemeBGColor") { splashscreenContentDrawerClass.findMethodExactOrMinArgs("drawThemeBGColor", 2) }
        val estimateTaskBackgroundColor = registered("estimateTaskBackgroundColor") {
            sequenceOf(
                "com.android.wm.shell.startingsurface.SplashscreenWindowCreator",
                "com.android.wm.shell.startingsurface.AbsSplashWindowCreator",
            ).firstNotNullOfOrNull { it.toClassOrNull(classLoader).findMethodExactOrMinArgs("estimateTaskBackgroundColor", 1) }
                ?: HostDexLookup.findClass("estimateTaskBackgroundColor", query = DexHostQueries.estimateTaskBackgroundColor)
                    .findMethodExactOrMinArgs("estimateTaskBackgroundColor", 1)
        }
        val getBackgroundColor_StartingSurface = registered("getBackgroundColor_StartingSurface") {
            ($$"com.android.wm.shell.startingsurface.StartingWindowController$StartingSurfaceImpl".toClassOrNull(classLoader)
                ?: HostDexLookup.findClass("startingSurfaceBgColor", query = DexHostQueries.startingSurfaceBgColor))
                .findMethodExactOrMinArgs("getBackgroundColor", 1)
        }
        val canUseContext_PreloadData = registered("canUseContext_PreloadData") {
            val outer = splashscreenContentDrawerClass?.name
            HostDexLookup.findClass(
                *innerCandidates($$"com.android.wm.shell.startingsurface.SplashscreenContentDrawer$PreloadData", outer, "PreloadData"),
                query = DexHostQueries.preloadData(outer),
            ).findMethodExactOrMinArgs("canUseContext", 2)
        }

        // Xiaomi
        val isMiuiHome_TaskSnapshotHelperImpl = registered("isMiuiHome_TaskSnapshotHelperImpl", isHyperOS) {
            HostDexLookup.findClass("android.app.TaskSnapshotHelperImpl")?.findMethod { name = "isMiuiHome"; parameters(String::class) }
        }
        val updateForceDarkSplashScreen_ForceDarkHelperStubImpl = registered("updateForceDarkSplashScreen_ForceDarkHelperStubImpl", isHyperOS) {
            $$"android.window.SplashScreenView$Builder".toClassOrNull(classLoader)?.findMethod { name = "isStaringWindowUnderNightMode"; emptyParameters() }
                ?: "android.view.ForceDarkHelperStubImpl".toClassOrNull(classLoader)?.findMethod { name = "updateForceDarkSplashScreen" }
        }

        // Oplus
        val setContentViewBackground_OplusShellStartingWindowManager = registered("setContentViewBackground_OplusShellStartingWindowManager", isColorOS) {
            oplusStartingWindowManagerClass?.findMethod { name = "setContentViewBackground" }
        }
        val getIconExt_OplusShellStartingWindowManager = registered("getIconExt_OplusShellStartingWindowManager", isColorOS) {
            oplusStartingWindowManagerClass?.findMethod { name = "getIconExt"; parameterCount { it >= 4 } }
        }
        val getWindowAttrsIfPresent_OplusShellStartingWindowManager = registered("getWindowAttrsIfPresent_OplusShellStartingWindowManager", isColorOS) {
            oplusStartingWindowManagerClass?.findMethod { name = "getWindowAttrsIfPresent" }
        }
    }

    fun init(module: XposedModule, classLoader: ClassLoader?, isFirstPackage: Boolean = true, isPackageReady: Boolean = false) {
        val stage = if (isPackageReady) "onPackageReady" else "onPackageLoaded"
        synchronized(initLock) {
            val decision = bootstrap.onPackageEvent(classLoader, isFirstPackage, isPackageReady)
            if (decision.ignoredNullLoader && !decision.shouldArmAttach) {
                XMLog.w { "[SystemUI] $stage: ignored null classLoader (isFirstPackage=$isFirstPackage, attachArmed=${bootstrap.isAttachArmed}, hasLoader=${bootstrap.classLoader != null})" }
                return
            }
            this.module = module
            if (!decision.shouldArmAttach) {
                if (decision.classLoaderUpdated) XMLog.i { "[SystemUI] $stage: updated classLoader (isFirstPackage=$isFirstPackage), Application.attach already armed" }
                return
            }

            val runtimeLoader = decision.effectiveLoader ?: javaClass.classLoader ?: ClassLoader.getSystemClassLoader()
            if (!::runtime.isInitialized) this.runtime = MeguvizHookRuntime.getOrCreate(module, Scope.SYSTEM_UI, runtimeLoader)

            val hook = HookManager(name = "Application.attach") {
                "android.app.Application".toClass(runtimeLoader).findMethod { name = "attach"; parameters(Context::class) }
            }
            hook.addAfterHook({ true }) {
                if (!hasResult) return@addAfterHook
                val application = instance as? Application ?: return@addAfterHook
                if (application.baseContext == null || application.packageName != Scope.SYSTEM_UI) return@addAfterHook
                val appLoader = runCatching { application.classLoader }.getOrNull() ?: application.javaClass.classLoader
                val capture = bootstrap.onApplicationCaptured(appLoader)
                if (!capture.proceed) {
                    if (capture.missingClassLoader) {
                        XMLog.e { "[SystemUI] captured Application ${application.javaClass.name}, but classLoader is unavailable; aborting hook install" }
                        releaseAttachHook(hook)
                    }
                    return@addAfterHook
                }
                appContext = application
                XMLog.i { "[SystemUI] captured Application: ${application.javaClass.name}" }
                try {
                    onHook(capture.effectiveLoader!!)
                } finally {
                    releaseAttachHook(hook)
                }
            }.startHook(runtime)

            if (hook.isInstalled) {
                attachHook = hook
                bootstrap.markAttachArmed()
            }
            val status = when {
                hook.isInstalled -> "resolved"
                hook.member != null -> "FAILED"
                else -> "UNRESOLVED"
            }
            XMLog.i { "[SystemUI] init($stage, isFirstPackage=$isFirstPackage): Application.attach $status" }
        }
    }

    private fun releaseAttachHook(hook: HookManager) {
        synchronized(initLock) { if (attachHook === hook) attachHook = null }
        hook.unhook()
    }

    fun reHook(module: XposedModule, classLoader: ClassLoader?, appContext: Context?) {
        val application = (appContext as? Application) ?: (appContext?.applicationContext as? Application)
        if (application?.packageName != Scope.SYSTEM_UI) {
            XMLog.w { "[SystemUI] reHook: no verified SystemUI Application" }
            return
        }
        val effectiveLoader = synchronized(initLock) {
            val appLoader = runCatching { application.classLoader }.getOrNull() ?: application.javaClass.classLoader
            val resolved = bootstrap.onReHook(classLoader, appLoader) ?: run {
                XMLog.w { "[SystemUI] reHook: no usable classLoader" }
                return
            }
            this.module = module
            this.runtime = MeguvizHookRuntime.getOrCreate(module, Scope.SYSTEM_UI, resolved)
            this.appContext = application
            resolved
        }
        onHook(effectiveLoader)
    }

    private fun onHook(effectiveLoader: ClassLoader) {
        HostDexLookup.attach(effectiveLoader, appContext?.cacheDir, appContext?.applicationInfo?.sourceDir, appContext)
        try {
            withMemberLookupBatch(effectiveLoader) { installHooks() }
        } finally {
            HostDexLookup.closeBridge()
        }
    }

    private fun installHooks() {
        val shouldLoadHandlers = synchronized(initLock) {
            if (handlersLoaded) false else { handlersLoaded = true; true }
        }
        if (shouldLoadHandlers) {
            loadHookHandler(
                GenerateHookHandler, ScopeHookHandler, IconHookHandler,
                BottomHookHandler, BgHookHandler, XiaomiHookHandler, OplusHookHandler,
            )
        } else {
            Members.allHooks.forEach { if (!it.isToggleBound) it.unhook() }
        }
        var resolvedCount = 0
        val unresolvedNames = mutableListOf<String>()
        Members.allHooks.forEach { hm ->
            if (!hm.isToggleBound) {
                if (hm.member == null) unresolvedNames += hm.name else resolvedCount++
                runCatching { hm.startHook(runtime) }.onFailure { XMLog.e(it) }
            }
        }
        val diag = runtime.diagnosticsSummary()
        XMLog.i {
            "[SystemUI] installHooks finished: backend=${runtime.backendId}, rom=${DeviceUtils.describeRom()}, resolved=$resolvedCount" +
                (if (unresolvedNames.isEmpty()) "" else ", unresolved=${unresolvedNames.joinToString()}") +
                ", iconFactory=${Members.baseIconFactoryClass?.name ?: "none"}" +
                ", iconProvider=${Members.iconProviderClass?.name ?: "none"}" +
                if (diag.isEmpty()) "" else ", $diag"
        }
    }
}

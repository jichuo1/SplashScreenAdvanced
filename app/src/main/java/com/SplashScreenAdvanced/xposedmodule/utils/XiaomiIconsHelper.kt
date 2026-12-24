package com.SplashScreenAdvanced.xposedmodule.utils

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.LauncherApps
import android.content.pm.PackageItemInfo
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.graphics.drawable.DrawableWrapper
import android.os.Process
import android.os.SystemClock
import android.os.UserHandle
import android.provider.Settings
import com.SplashScreenAdvanced.xposedmodule.hook.SystemUIHooker
import com.SplashScreenAdvanced.xposedmodule.hook.base.HookManager
import com.SplashScreenAdvanced.xposedmodule.hook.systemui.IconHookHandler.getActivityIconOrApp
import com.SplashScreenAdvanced.xposedmodule.hook.utils.ReflectCache
import com.SplashScreenAdvanced.xposedmodule.hook.utils.classOf
import com.SplashScreenAdvanced.xposedmodule.hook.utils.findField
import com.SplashScreenAdvanced.xposedmodule.hook.utils.findMethod
import com.SplashScreenAdvanced.xposedmodule.hook.utils.getValueFrom
import com.SplashScreenAdvanced.xposedmodule.hook.utils.makeAccessible
import com.SplashScreenAdvanced.xposedmodule.hook.utils.requireField
import com.SplashScreenAdvanced.xposedmodule.hook.utils.setValueTo
import com.SplashScreenAdvanced.xposedmodule.hook.utils.toClassOrNull
import com.SplashScreenAdvanced.xposedmodule.wrapper.NoStrokeAdaptiveIconDrawable
import java.util.concurrent.ConcurrentHashMap

/**
 * HyperOS / MIUI 主题图标与大图标辅助类。
 *
 * 关键修复（HyperOS 4 实测 `AppIconsManager.loadAppIcon` 源码）：
 * `AppIconsManager.loadAppIcon` 会将普通 `AdaptiveIconDrawable` 按通知图标小尺寸栅格化为
 * `BitmapDrawable`，并在 `IconCustomizer.getIsIconStroke() == true` 时把灰边直接烘焙进像素。
 * 因此优先直连 `com.miui.maml.util.AppIconsHelper.getIconDrawable` 保留原分辨率 `AdaptiveIconDrawable`
 * 与 MAML 完美图标，并在开启「移除小米图标描边」时将整条取图标链包裹在 [NoStrokeAdaptiveIconDrawable.withStrokeDisabled] 内。
 */
class XiaomiIconsHelper(private val context: Context, private val classLoader: ClassLoader) {
    private val miuiHomeContext by lazy { createPkgContext("com.miui.home") }
    private val miuiPluginContext by lazy { createPkgContext("miui.systemui.plugin") }

    private fun createPkgContext(pkg: String): Context? = runCatching {
        context.createPackageContext(pkg, Context.CONTEXT_INCLUDE_CODE or Context.CONTEXT_IGNORE_SECURITY)
    }.getOrNull()

    private val largeIconsHelperClazz by lazy {
        listOfNotNull(miuiHomeContext?.classLoader, miuiPluginContext?.classLoader, classLoader)
            .firstNotNullOfOrNull { "com.miui.maml.util.LargeIconsHelper".toClassOrNull(loader = it) }
            .also {
                if (it == null) {
                    XMLog.w { "[XiaomiIconsHelper] LargeIconsHelper unavailable in miui.home / miui.systemui.plugin / SystemUI; MIUI large icon disabled" }
                }
            }
    }

    private val appIconsHelperClazz by lazy {
        "com.miui.maml.util.AppIconsHelper".toClassOrNull(loader = classLoader)
    }

    private val appIconsHelperGetIconDrawable5 by lazy {
        appIconsHelperClazz?.findMethod {
            name = "getIconDrawable"
            parameters(Context::class, PackageItemInfo::class, PackageManager::class, Long::class, UserHandle::class)
        }?.makeAccessible()
    }

    private val appIconsHelperGetIconDrawable by lazy {
        appIconsHelperClazz?.findMethod {
            name = "getIconDrawable"
            parameters(Context::class, PackageItemInfo::class, PackageManager::class)
        }?.makeAccessible()
    }

    private val appIconsManagerClazz by lazy {
        "com.miui.systemui.graphics.AppIconsManager".toClassOrNull(loader = classLoader)
    }

    private val loadAppIcon by lazy {
        appIconsManagerClazz?.findMethod {
            name = "loadAppIcon"
            parameters(String::class, Int::class, ApplicationInfo::class, PackageManager::class)
        }?.makeAccessible()
    }

    private val appIconsManager by lazy {
        val target = appIconsManagerClazz ?: return@lazy null
        val miuiDep = "com.miui.systemui.MiuiDependency".toClassOrNull(loader = classLoader)
            ?: "com.android.systemui.Dependency".toClassOrNull(loader = classLoader)
        miuiDep?.findMethod { name = "get"; parameters(Class::class) }?.makeAccessible()
            ?.let { runCatching { it.invoke(null, target) }.getOrNull() }
            ?: "com.miui.systemui.interfacesmanager.InterfacesImplManager".toClassOrNull(loader = classLoader)
                ?.findMethod { name = "getImpl"; parameters(Class::class) }?.makeAccessible()
                ?.let { runCatching { it.invoke(null, target) }.getOrNull() }
            ?: runCatching {
                val dep = "com.android.systemui.Dependency".toClassOrNull(loader = classLoader) ?: return@runCatching null
                val sDep = dep.findField { name = "sDependency" }?.getValueFrom<Any, Any>(null) ?: return@runCatching null
                sDep.javaClass.findMethod { name = "getDependencyInner"; parameters(Class::class) }
                    ?.makeAccessible()?.invoke(sDep, target)
            }.getOrNull()
    }

    private val iconCustomizerClazz by lazy {
        "miui.content.res.IconCustomizer".toClassOrNull(loader = classLoader)
    }

    private val getCustomizedIconMethod by lazy {
        iconCustomizerClazz?.findMethod {
            name = "getCustomizedIcon"
            parameters(Context::class, String::class, String::class, Drawable::class)
        }?.makeAccessible()
    }

    private val launcherApps by lazy { runCatching { context.getSystemService(LauncherApps::class.java) }.getOrNull() }
    private val userHandleOf by lazy { UserHandle::class.java.findMethod { name = "of"; parameters(Int::class) }?.makeAccessible() }
    private val userHandleCurrent by lazy {
        runCatching {
            classOf<UserHandle>().requireField { name = "CURRENT" }.getValueFrom<UserHandle, Any>(null)
        }.getOrElse { Process.myUserHandle() }
    }
    private val getFancyChildOrSelf by lazy {
        "com.miui.utils.DrawableUtils".toClassOrNull(loader = classLoader)
            ?.findMethod { name = "getFancyChildOrSelf"; parameters(Drawable::class, Boolean::class) }
    }

    val isSupportMIUIModeIcon by lazy {
        Settings.System.getInt(context.contentResolver, "key_miui_mod_icon_enable", 0) == 1 ||
            getFancyChildOrSelf != null || iconCustomizerClazz != null
    }

    private val hasLargeIconMethod by lazy {
        largeIconsHelperClazz?.findMethod {
            name = "hasLargeIcon"
            parameters(String::class, String::class, String::class, UserHandle::class)
        }?.makeAccessible()
    }
    private val getLargeIconConfigFileMethod by lazy {
        largeIconsHelperClazz?.findMethod {
            name = "getLargeIconConfigFile"
            parameters(String::class, Boolean::class)
        }?.makeAccessible()
    }
    private val getLargeIconDrawableMethod by lazy {
        largeIconsHelperClazz?.findMethod {
            name = "getLargeIconDrawable"
            parameters(Context::class, String::class, String::class, String::class, String::class, Long::class, UserHandle::class)
        }?.makeAccessible()
    }
    private val sManagerListField by lazy { largeIconsHelperClazz?.findField { name = "sManagerList" } }

    private val loggedIconOutcomes = ConcurrentHashMap.newKeySet<String>()
    private val hasLargeIconCache = ConcurrentHashMap<String, Boolean>()
    private val largeIconSizeCache = ConcurrentHashMap<String, String>()
    private val largeIconSizeMisses = ConcurrentHashMap.newKeySet<String>()
    private val largeIconDrawableMisses = ConcurrentHashMap.newKeySet<String>()

    @Volatile private var largeIconConfigLoadedAt = 0L
    @Volatile private var hooksInstalled = false
    private val installLock = Any()

    private fun logOutcomeOnce(packageName: String, layer: String) {
        if (loggedIconOutcomes.add("$packageName|$layer")) {
            XMLog.i { "getFancyIconDrawable: $layer hit for $packageName" }
        }
    }

    @SuppressLint("DiscouragedApi")
    private fun ensureHooksInstalled() {
        synchronized(installLock) {
            if (hooksInstalled) return
            try {
                val homeCtx = miuiHomeContext ?: return
                val homeLoader = homeCtx.classLoader
                HookManager(true) {
                    "miuix.pickerwidget.date.CalendarFormatSymbols".toClassOrNull(loader = homeLoader)
                        ?.findMethod { name = "getWeekDays" }
                }.addReplaceHook({ true }) {
                    val res = homeCtx.resources
                    val id = res.getIdentifier("week_days", "array", "com.miui.home")
                    if (id != 0) res.getStringArray(id) else callOriginal()
                }.startHook(SystemUIHooker.module)

                HookManager(true) {
                    "com.miui.maml.util.AppIconsHelper".toClassOrNull(loader = homeLoader)
                        ?.findMethod { name = "getFancyIconDrawable" }
                }.addBeforeHook({ true }) {
                    val pkgIdx = args.indexOfFirst { it is String }
                    val timeIdx = args.indexOfFirst { it is Long }
                    val pkg = if (pkgIdx >= 0) args.getOrNull(pkgIdx) as? String else null
                    if (pkg != null && timeIdx >= 0) {
                        args(timeIdx).set(getCacheTime(pkg))
                    }
                }.startHook(SystemUIHooker.module)

                HookManager(true) {
                    "com.miui.maml.data.ContentProviderBinder".toClassOrNull(loader = homeLoader)
                        ?.findMethod { name = "getUriText" }
                }.addAfterHook({ true }) {
                    if (result == "content://weather/actualWeatherData/1") result = "content://weather/actualWeatherData/2"
                }.startHook(SystemUIHooker.module)

                hooksInstalled = true
            } catch (t: Throwable) {
                XMLog.e(t, "MIUIIconsHelper")
            }
        }
    }

    fun hasLargeIcon(packageName: String): Boolean {
        if (largeIconsHelperClazz == null) return false
        refreshLargeIconConfigIfStale()
        return hasLargeIconCache.getOrPut(packageName) {
            runCatching {
                ensureHooksInstalled()
                hasLargeIconMethod?.invoke(null, packageName, null, "desktop", userHandleCurrent) as? Boolean ?: false
            }.getOrElse {
                XMLog.e(t = it) { "Failed to get hasLargeIcon for package $packageName" }
                false
            }
        }
    }

    fun getLargeIconSize(packageName: String): String? {
        if (largeIconsHelperClazz == null) return null
        refreshLargeIconConfigIfStale()
        if (packageName in largeIconSizeMisses) return null
        return largeIconSizeCache[packageName] ?: try {
            ensureHooksInstalled()
            val configs = getLargeIconConfigFileMethod?.invoke(null, "desktop", false)
                ?.let { ReflectCache.invokeMethod<HashMap<String, Any>>(it, "getIconsConfigs") }
            configs?.get(packageName)?.let { ReflectCache.getField<String>(it, "size") }
                ?.also { largeIconSizeCache[packageName] = it }
        } catch (e: Throwable) {
            largeIconSizeMisses += packageName
            XMLog.e(t = e) { "Failed to get large icon size for package $packageName" }
            null
        }
    }

    private fun refreshLargeIconConfigIfStale() {
        val now = SystemClock.elapsedRealtime()
        if (now - largeIconConfigLoadedAt < LARGE_ICON_CONFIG_TTL_MS) return
        synchronized(installLock) {
            val innerNow = SystemClock.elapsedRealtime()
            if (innerNow - largeIconConfigLoadedAt < LARGE_ICON_CONFIG_TTL_MS) return
            try {
                sManagerListField?.setValueTo(null, null)
            } catch (_: Throwable) {
            }
            hasLargeIconCache.clear()
            largeIconSizeCache.clear()
            largeIconSizeMisses.clear()
            largeIconDrawableMisses.clear()
            largeIconConfigLoadedAt = innerNow
        }
    }

    fun getLargeIconDrawable(packageName: String): Drawable? {
        if (largeIconsHelperClazz == null || packageName in largeIconDrawableMisses) return null
        return try {
            ensureHooksInstalled()
            val hostCtx = miuiHomeContext ?: miuiPluginContext ?: context
            getLargeIconDrawableMethod?.invoke(
                null, hostCtx, packageName, null, "desktop", null, 0L, userHandleCurrent,
            )?.let { largeIcon ->
                ReflectCache.invokeMethod<Drawable>(largeIcon, "getDrawable") ?: (largeIcon as? Drawable)
            }
        } catch (e: Throwable) {
            largeIconDrawableMisses += packageName
            XMLog.e(t = e) { "Failed to get large icon drawable for package $packageName" }
            null
        }
    }

    /**
     * 获取 MIUI / HyperOS 主题或完美图标：
     * 1. `AppIconsHelper.getIconDrawable`（直出原分辨率 AdaptiveIcon / MAML 完美图标，不经 `AppIconsManager` 低分烘焙）；
     * 2. `AppIconsManager.loadAppIcon`（兼容旧版或自定义 SystemUI）；
     * 3. `IconCustomizer.getCustomizedIcon`（框架级主题图标）；
     * 4. `LauncherActivityInfo.getIcon(0)` -> 原始图标。
     */
    private fun <T> maybeWithoutStroke(removeStroke: Boolean, block: () -> T): T =
        if (removeStroke) NoStrokeAdaptiveIconDrawable.withStrokeDisabled(classLoader, block) else block()

    fun getFancyIconDrawable(
        packageName: String,
        userId: Int,
        applicationInfo: ApplicationInfo?,
        className: String? = null,
        removeStroke: Boolean = false,
        activityInfo: ActivityInfo? = null,
    ): Drawable? {
        val pm = SystemUIHooker.appContext?.packageManager ?: return null
        val original by lazy(LazyThreadSafetyMode.NONE) { runCatching { getActivityIconOrApp(pm) }.getOrNull() }

        // 1. 直接调 AppIconsHelper.getIconDrawable，优先传 ActivityInfo 以区分多入口组件，并避免 AppIconsManager 低分烘焙描边
        val itemInfo: PackageItemInfo? = activityInfo ?: applicationInfo
        itemInfo?.let { info ->
            val myUserId = Process.myUid() / 100000
            val handle = userHandleOf?.invoke(null, userId) as? UserHandle ?: Process.myUserHandle()
            val raw = maybeWithoutStroke(removeStroke) {
                runCatching {
                    appIconsHelperGetIconDrawable5?.invoke(null, context, info, pm, 0L, handle) as? Drawable
                        ?: if (userId == myUserId) {
                            appIconsHelperGetIconDrawable?.invoke(null, context, info, pm) as? Drawable
                        } else null
                }.getOrNull()
            }
            if (raw != null) {
                logOutcomeOnce(packageName, "AppIconsHelper")
                return unwrapMiuiFancyStatic(raw)
            }
        }

        // 2. 回退 AppIconsManager.loadAppIcon
        appIconsManager?.let { mgr ->
            maybeWithoutStroke(removeStroke) {
                runCatching {
                    loadAppIcon?.invoke(mgr, packageName, userId, applicationInfo, pm) as? Drawable
                }.getOrNull()
            }?.let {
                logOutcomeOnce(packageName, "loadAppIcon")
                return it
            }
        }

        // 3. 框架级主题图标 IconCustomizer.getCustomizedIcon
        val baseDrawable = original
        maybeWithoutStroke(removeStroke) {
            runCatching {
                getCustomizedIconMethod?.invoke(null, context, packageName, className, baseDrawable) as? Drawable
            }.getOrNull()
        }?.let {
            logOutcomeOnce(packageName, "IconCustomizer")
            return it
        }

        // 4. LauncherActivityInfo.getIcon(0)
        getThemedIconViaLauncherApps(packageName, userId)?.let {
            logOutcomeOnce(packageName, "LauncherActivityInfo.getIcon(0)")
            return it
        }

        if (loggedIconOutcomes.add("$packageName|miss")) {
            XMLog.w { "getFancyIconDrawable: all themed-icon layers missed for $packageName, fallback to original" }
        }
        return baseDrawable
    }

    /** MAML `FancyDrawable`（含子类与单层包装）在静态启动页上取其 `quietDrawable`，避免首帧空白。 */
    private fun unwrapMiuiFancyStatic(drawable: Drawable): Drawable {
        var cur = drawable
        repeat(4) {
            if (isMiuiFancyDrawable(cur.javaClass)) {
                val quiet = ReflectCache.invokeMethod<Drawable>(cur, "getQuietDrawable")
                if (quiet != null && quiet !== cur) {
                    cur = quiet
                    return@repeat
                }
                return cur
            }
            if (cur is DrawableWrapper) {
                val inner = cur.drawable
                if (inner != null && isMiuiFancyDrawable(inner.javaClass)) {
                    val quiet = ReflectCache.invokeMethod<Drawable>(inner, "getQuietDrawable")
                    if (quiet != null && quiet !== inner) {
                        cur = quiet
                        return@repeat
                    }
                }
            }
            return cur
        }
        return cur
    }

    private fun isMiuiFancyDrawable(clazz: Class<*>): Boolean {
        var cur: Class<*>? = clazz
        while (cur != null && cur != Any::class.java) {
            if (cur.name == "com.miui.maml.FancyDrawable") return true
            cur = cur.superclass
        }
        return false
    }

    fun getThemedIconViaLauncherApps(packageName: String, userId: Int): Drawable? = runCatching {
        val handle = userHandleOf?.invoke(null, userId) as? UserHandle
        launcherApps?.getActivityList(packageName, handle ?: Process.myUserHandle())?.firstOrNull()?.getIcon(0)
    }.getOrNull()

    private fun getCacheTime(packageName: String) = when (packageName) {
        "com.miui.weather2" -> 3600000L
        "com.android.deskclock" -> 0L
        else -> 86400000L
    }

    companion object {
        private const val LARGE_ICON_CONFIG_TTL_MS = 60_000L
    }
}

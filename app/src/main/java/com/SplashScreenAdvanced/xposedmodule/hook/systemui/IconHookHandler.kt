package com.SplashScreenAdvanced.xposedmodule.hook.systemui

import android.content.ComponentName
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Outline
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.Animatable
import android.graphics.drawable.Drawable
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.core.graphics.drawable.toDrawable
import com.SplashScreenAdvanced.xposedmodule.data.preference.Preferences
import com.SplashScreenAdvanced.xposedmodule.hook.SystemUIHooker
import com.SplashScreenAdvanced.xposedmodule.hook.base.BaseHookHandler
import com.SplashScreenAdvanced.xposedmodule.hook.base.HookParam
import com.SplashScreenAdvanced.xposedmodule.hook.systemui.GenerateHookHandler.currentActivityInfo
import com.SplashScreenAdvanced.xposedmodule.hook.systemui.GenerateHookHandler.currentApplicationInfo
import com.SplashScreenAdvanced.xposedmodule.hook.systemui.GenerateHookHandler.currentComponentName
import com.SplashScreenAdvanced.xposedmodule.hook.systemui.GenerateHookHandler.currentPackageName
import com.SplashScreenAdvanced.xposedmodule.hook.utils.HookExt.getDevPrefs
import com.SplashScreenAdvanced.xposedmodule.hook.utils.HookExt.printLog
import com.SplashScreenAdvanced.xposedmodule.hook.utils.RemotePreferences.observe
import com.SplashScreenAdvanced.xposedmodule.hook.utils.ReflectCache
import com.SplashScreenAdvanced.xposedmodule.hook.utils.SplashBitmapInfoFactory
import com.SplashScreenAdvanced.xposedmodule.hook.utils.SplashIconFactoryResolver
import com.SplashScreenAdvanced.xposedmodule.hook.utils.SplashLegacyIconPolicy
import com.SplashScreenAdvanced.xposedmodule.hook.utils.SplashOutcomeLog
import com.SplashScreenAdvanced.xposedmodule.hook.utils.classOf
import com.SplashScreenAdvanced.xposedmodule.hook.utils.getValueFrom
import com.SplashScreenAdvanced.xposedmodule.hook.utils.requireField
import com.SplashScreenAdvanced.xposedmodule.hook.utils.toClass
import com.SplashScreenAdvanced.xposedmodule.ui.page.data.BGColorModes
import com.SplashScreenAdvanced.xposedmodule.ui.page.data.ChangeBGColorTypes
import com.SplashScreenAdvanced.xposedmodule.ui.page.data.ShrinkIconType
import com.SplashScreenAdvanced.xposedmodule.utils.DeviceUtils.isHyperOS
import com.SplashScreenAdvanced.xposedmodule.utils.IconPackManager
import com.SplashScreenAdvanced.xposedmodule.utils.convertToSquareDrawable
import com.SplashScreenAdvanced.xposedmodule.utils.drawableDominantColor
import com.SplashScreenAdvanced.xposedmodule.utils.renderUnwrappedSplashBitmap
import com.SplashScreenAdvanced.xposedmodule.utils.enhance.IconCacheClient
import com.SplashScreenAdvanced.xposedmodule.utils.enhance.IconEnhanceEngine
import com.SplashScreenAdvanced.xposedmodule.utils.enhance.copyForRendering
import com.SplashScreenAdvanced.xposedmodule.utils.isDarkMode
import com.SplashScreenAdvanced.xposedmodule.utils.XiaomiIconsHelper
import com.SplashScreenAdvanced.xposedmodule.wrapper.AdaptiveForegroundLayerDrawable
import com.SplashScreenAdvanced.xposedmodule.wrapper.NoStrokeAdaptiveIconDrawable
import com.SplashScreenAdvanced.xposedmodule.wrapper.TransparentAdaptiveIconDrawable
import java.util.Collections
import java.util.WeakHashMap

/**
 * 此对象用于处理图标 Hook
 */
object IconHookHandler : BaseHookHandler() {
    internal class RenderState {
        var dominantColor: Int? = null
        var shrink = false
        var largeIcon: Boolean? = null
        var drawable: Drawable? = null
        var sourceTag = "host"
        var hidden = false
        var iconProcessed = false
        var hostCustomSplashIcon = false
        var rawAppIconGuaranteed = false
        var steeredTmpAttrs: Any? = null
    }

    private inline fun <reified T> HookParam.firstArgOfType(): T? {
        val count = argCount
        for (i in 0 until count) {
            val value = argOrNull(i)
            if (value is T) return value
        }
        return null
    }

    private inline fun HookParam.firstArgIndex(predicate: (Any?) -> Boolean): Int {
        val count = argCount
        for (i in 0 until count) {
            if (predicate(argOrNull(i))) return i
        }
        return -1
    }

    private val state get() = GenerateHookHandler.currentSession?.icon
    var currentIconDominantColor: Int?
        get() = state?.dominantColor
        private set(value) { state?.dominantColor = value }
    private var currentIsNeedShrinkIcon: Boolean
        get() = state?.shrink == true
        set(value) { state?.shrink = value }
    private var currentUseBigHyperOSLagerIcon: Boolean?
        get() = state?.largeIcon
        set(value) { state?.largeIcon = value }
    private var currentIconDrawable: Drawable?
        get() = state?.drawable
        set(value) { state?.drawable = value }
    private var currentIconSourceTag: String
        get() = state?.sourceTag ?: "host"
        set(value) { state?.sourceTag = value }

    /**
     * 待增强图标的归属信息（Drawable 实例 -> [EnhanceTarget]）
     *
     * 增强实际发生在 `preDrawIcon`，它被宿主 post 到后台线程执行，那时
     * 构建会话已经结束。这里在构造器阶段按 drawable 实例记录不可变归属，
     * 后台线程只使用该记录，不读取另一个应用的会话。
     *
     * 用 `WeakHashMap`：key 是宿主持有的 Drawable，图标被回收时条目自动消失，无需手工清理。
     */
    private val pendingEnhanceTargets =
        Collections.synchronizedMap(WeakHashMap<Drawable, EnhanceTarget>())

    /**
     * 增强归属: [cacheKey] 为 `包名|组件|sourceDir|图标来源标识`;
     * 宿主/主题/别名/自带 splash 图标均不能证明等价于离线的 ApplicationInfo.icon。
     */
    private data class EnhanceTarget(
        val cacheKey: String,
        val pkg: String,
        val sourceDir: String?,
        val allowOfflineCache: Boolean = false,
    )

    /**
     * com.android.internal.R.dimen.starting_surface_icon_size 资源 id (进程内恒定, 解析一次)
     *
     * 解析失败返回 null 而不是抛出: lazy 不缓存异常, 若直接 !! 则每次取尺寸都重抛 NPE;
     * 返回 null 后由 [startingSurfaceIconSizePx] 回退到 AOSP 缺省 160dp
     */
    private val startingSurfaceIconSizeResId by lazy {
        runCatching {
            $$"com.android.internal.R$dimen".toClass(loader = appClassLoader)
                .requireField { name = "starting_surface_icon_size" }.getValueFrom<Any, Int>(null)
        }.getOrNull()
    }

    private val startingSurfaceIconSizePx: Int get() {
        val res = appResources
        val resId = startingSurfaceIconSizeResId
        return if (res != null && resId != null) res.getDimensionPixelSize(resId)
        else ((160f * (res?.displayMetrics?.density ?: 3f)) + 0.5f).toInt()
    }

    /**
     * 图标包管理器
     *
     * 图标包包名在 [IconPackManager] 构造时就固定了, 所以**不能**用 `by lazy` 一次性固化:
     * 那样用户在设置里换了图标包也要等 SystemUI 重启才生效。这里改为可失效的缓存,
     * 由 [onHook] 中对 `ICON_PACK_PACKAGE_NAME` 的 observe 负责置空重建
     */
    @Volatile
    private var iconPackManagerCache: IconPackManager? = null

    /**
     * 图标包管理器（惰性构造）
     *
     * @Synchronized: 后台预热线程与启动遮罩路径可能并发进入, 构造本身虽廉价, 但允许重复
     * 实例会让先构造的一方白跑一次 appfilter 解析然后被丢弃
     */
    private val iconPackManager: IconPackManager?
        @Synchronized get() = iconPackManagerCache ?: appContext?.let { ctx ->
            IconPackManager(ctx, prefs.get(Preferences.Icon.ICON_PACK_PACKAGE_NAME))
                .also { iconPackManagerCache = it }
        }

    private val miuiIcons by lazy { XiaomiIconsHelper(appContext!!, appClassLoader) }

    private val iconAnimateListenerClass by lazy {
        $$"android.window.SplashScreenView$IconAnimateListener".toClass(loader = appClassLoader)
    }

    /**
     * 图标主色 LRU 缓存: 主色计算需渲染位图 + Palette 取色, 是启动链路上最贵的纯计算。
     *
     * key 含 sourceDir(应用更新后自然失效); 图标来源相关开关变更时在 [onHook] 注册的 observe 中整体清空
     */
    private val dominantColorCache = object : LinkedHashMap<String, Int>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Int>): Boolean = size > 128
    }

    private fun clearDominantColorCache() = synchronized(dominantColorCache) { dominantColorCache.clear() }

    /** 开始 Hook */
    override fun onHook() {
        // 图标来源相关配置变更时清空主色缓存
        Preferences.Icon.ICON_PACK_PACKAGE_NAME.observe(fireImmediately = false) {
            clearDominantColorCache()
            iconPackManagerCache = null  // 图标包换了, 下次取图标时按新包名重建
            IconEnhanceEngine.clearCache()
        }
        Preferences.Icon.ICON_FOREGROUND_ONLY.observe(fireImmediately = false) {
            clearDominantColorCache()
            IconEnhanceEngine.clearCache()
        }
        Preferences.Icon.ENABLE_USE_MIUI_LARGE_ICON.observe(fireImmediately = false) { clearDominantColorCache() }
        Preferences.Icon.ENABLE_REPLACE_ICON.observe(fireImmediately = false) { clearDominantColorCache() }
        // 档位变更时清增强缓存: key 虽含 lv 不会错配, 但旧档位条目会白占 LRU
        Preferences.Icon.ENHANCE_LEVEL.observe(fireImmediately = false) { IconEnhanceEngine.clearCache() }

        SystemUIHooker.Members.getWindowAttrs.addAfterHook {

            //忽略应用主动设置的图标
            val isDefaultStyle = prefs.get(Preferences.Icon.ENABLE_DEFAULT_STYLE) &&
                    if (prefs.get(Preferences.Scope.IS_DEFAULT_STYLE_LIST_EXCEPTION_MODE))
                        currentPackageName !in prefs.get(Preferences.AppList.DEFAULT_STYLE_LIST)
                    else
                        currentPackageName in prefs.get(Preferences.AppList.DEFAULT_STYLE_LIST)
            val attrs = argOrNull(1)
            if (isDefaultStyle && attrs != null) {
                ReflectCache.setField(attrs, "mSplashScreenIcon", null)
            }
            state?.hostCustomSplashIcon = !isDefaultStyle && attrs != null &&
                ReflectCache.getField<Any>(attrs, "mSplashScreenIcon") != null
            printLog { "getWindowAttrs():${if (isDefaultStyle) "" else " not"} ignore set icon" }
        }

        // 处理 Drawable 图标（优先截获 Splash 专属 HighResIconProvider，避免误伤 Recents/QS/分屏）
        SystemUIHooker.Members.getIcon_HighResIconProvider.addAfterHook {
            if (!GenerateHookHandler.isHooking) return@addAfterHook
            val icon = result as? Drawable ?: return@addAfterHook
            if (state?.iconProcessed == true && icon === currentIconDrawable) return@addAfterHook
            printLog { "getIcon_HighResIconProvider(): process splash icon" }
            result = processIconDrawable(icon)
        }

        // 处理 Drawable 图标（覆盖实际供 WMShell 使用的 IconProvider，含 HyperOS 4 launcher3x 重打包）
        SystemUIHooker.Members.getIcon_IconProvider.addAfterHook {
            if (!GenerateHookHandler.isHooking) return@addAfterHook
            val icon = result as? Drawable ?: return@addAfterHook
            if (state?.iconProcessed == true && icon === currentIconDrawable) return@addAfterHook
            printLog { "getIcon_IconProvider(): current method is getIcon" }
            result = processIconDrawable(icon)
        }

        // 在 processAdaptiveIcon 之前统一拦截（ROM 无关）：
        // 无论上游由 IconProvider / HighResIconProvider / ColorOS getIconExt 还是自定义加载器提供图标，
        // 若此前未处理，必须赶在 !processAdaptiveIcon -> ShapeIconFactory 包装白边缩小之前完成捕获。
        SystemUIHooker.Members.processAdaptiveIcon_StartingWindowViewBuilder.addBeforeHook {
            val iconIndex = firstArgIndex { it is Drawable }
            val passedIcon = if (iconIndex >= 0) argOrNull(iconIndex) as? Drawable else null
            if (passedIcon == null) return@addBeforeHook
            if (state?.iconProcessed == true) {
                val current = currentIconDrawable
                if (current != null && passedIcon !== current) {
                    args(iconIndex).set(current)
                }
                return@addBeforeHook
            }
            printLog { "processAdaptiveIcon(): icon not processed upstream, processing before ShapeIconFactory" }
            args(iconIndex).set(processIconDrawable(passedIcon))
        }

        // 执行缩小图标 + 恢复非自适应图标纯净源
        SystemUIHooker.Members.createIconDrawable.addBeforeHook {
            state?.steeredTmpAttrs?.let {
                ReflectCache.setField(it, "mIconBgColor", 0)
                state?.steeredTmpAttrs = null
            }

            val iconIndex = firstArgIndex { it is Drawable }
            val passedIcon = if (iconIndex >= 0) argOrNull(iconIndex) as? Drawable else null
            val legacyIndex = firstArgIndex { it is Boolean }
            val isLegacy = if (legacyIndex >= 0) argOrNull(legacyIndex) as? Boolean == true else false
            val fullIcon = currentIconDrawable as? AdaptiveIconDrawable
            val renderState = state

            if (iconIndex >= 0 && passedIcon != null) {
                when (
                    SplashLegacyIconPolicy.decideCreateIconAction(
                        isLegacy = isLegacy,
                        iconProcessed = renderState?.iconProcessed == true,
                        hasPassedIcon = true,
                        hasCurrentIcon = currentIconDrawable != null,
                        foregroundOnlyPref = prefs.get(Preferences.Icon.ICON_FOREGROUND_ONLY),
                        passedIsCurrentAdaptiveForeground = fullIcon != null && passedIcon === fullIcon.foreground,
                    )
                ) {
                    SplashLegacyIconPolicy.CreateIconAction.SWAP_BACK_FULL_ADAPTIVE -> {
                        // 宿主误判背景为简单色而只传入前景层, 换回完整图标并还原图标尺寸
                        args(iconIndex).set(fullIcon)
                        restoreFinalIconSizeToDefault(instance)
                        printLog { "createIconDrawable(): foreground-only icon swapped back to full adaptive icon" }
                    }

                    SplashLegacyIconPolicy.CreateIconAction.RESTORE_UPSTREAM_LEGACY -> {
                        // 宿主走 !processAdaptiveIcon -> ShapeIconFactory(legacy=true) 传入的是二次栅格化的 BitmapDrawable；
                        // 直接换回上游纯净图标，既可在 OEM 绕过 BaseIconFactory 时彻底兜底消除白边/缩小，
                        // 也避免重复调用 processIconDrawable 及破坏矢量源/低分位图原分辨率。
                        args(iconIndex).set(currentIconDrawable!!.convertToSquareDrawable())
                        printLog { "createIconDrawable(): restored clean upstream icon on legacy path" }
                    }

                    SplashLegacyIconPolicy.CreateIconAction.FALLBACK_PROCESS -> {
                        printLog { "createIconDrawable(): icon not processed upstream, fallback processing" }
                        val processed = processIconDrawable(passedIcon)
                        if (legacyIndex >= 0 && SplashLegacyIconPolicy.shouldForceLegacyAfterCustomSplashReplace(
                                wasLegacy = isLegacy,
                                iconReplaced = processed !== passedIcon,
                                isHidden = renderState?.hidden == true,
                                resultIsAdaptive = processed is AdaptiveIconDrawable,
                                resultIsAnimatable = processed is Animatable,
                            )
                        ) {
                            args(iconIndex).set(processed.convertToSquareDrawable())
                            args(legacyIndex).set(true)
                            restoreFinalIconSizeToDefault(instance)
                            printLog { "createIconDrawable(): switched replaced custom splash icon to legacy mode" }
                        } else {
                            args(iconIndex).set(processed)
                            if (!isLegacy && processed !== passedIcon) {
                                restoreFinalIconSizeToDefault(instance)
                            }
                        }
                    }

                    SplashLegacyIconPolicy.CreateIconAction.KEEP_AS_IS -> Unit
                }
            }
            if (currentUseBigHyperOSLagerIcon == true) {
                val size = ReflectCache.getField<Int>(instance!!, "mFinalIconSize") ?: 0
                ReflectCache.setField(instance!!, "mFinalIconSize", (size * 1.35).toInt())
                printLog { "createIconDrawable(): execute enlarge icon" }
            } else if (currentIsNeedShrinkIcon) {
                val size = ReflectCache.getField<Int>(instance!!, "mFinalIconSize") ?: 0
                ReflectCache.setField(instance!!, "mFinalIconSize", (size / 1.5).toInt())
                printLog { "createIconDrawable(): execute shrink icon" }
            }
        }

        // 模糊背景 + 圆角
        SystemUIHooker.Members.build_SplashScreenViewBuilder.addAfterHook {
            // 先判开关: 两项功能都不生效时, 不做 mIconView 反射读
            val needBlurBg = prefs.get(Preferences.Icon.SHRINK_ICON) != ShrinkIconType.NotShrinkIcon.ordinal &&
                    prefs.get(Preferences.Icon.ENABLE_ADD_ICON_BLUR_BG) &&
                    currentIsNeedShrinkIcon &&
                    currentUseBigHyperOSLagerIcon != true
            // 不为小米大图标绘制圆角
            val roundCornerEnabled = prefs.get(Preferences.Display.ENABLE_DRAW_ROUND_CORNER)
            val needRoundCorner = roundCornerEnabled && currentUseBigHyperOSLagerIcon != true
            if (roundCornerEnabled && !needRoundCorner) {
                SplashOutcomeLog.note(currentPackageName, "round corner skipped: HyperOS large icon")
            }
            if (!needBlurBg && !needRoundCorner) return@addAfterHook

            val splashScreenView = result as? FrameLayout ?: run {
                if (roundCornerEnabled) SplashOutcomeLog.note(
                    currentPackageName, "round corner skipped: splash view is ${result?.javaClass?.simpleName}, not FrameLayout"
                )
                return@addAfterHook
            }
            val iconViewRaw = ReflectCache.getField<View>(splashScreenView, "mIconView") ?: run {
                if (roundCornerEnabled) SplashOutcomeLog.note(currentPackageName, "round corner skipped: mIconView not found")
                return@addAfterHook
            }
            // 动画图标走 SurfaceView 路径 (mIconView 不是 ImageView); 直接按 ImageView 取会在此抛
            // ClassCastException 并被 invokeIsolated 吞掉, 行为同样是整体跳过, 这里改为显式跳过并记录原因
            val iconView = iconViewRaw as? ImageView ?: run {
                if (roundCornerEnabled) SplashOutcomeLog.note(
                    currentPackageName, "round corner skipped: mIconView is ${iconViewRaw.javaClass.simpleName} (animated icon surface)"
                )
                return@addAfterHook
            }

            // 创建模糊背景 View —— 纯 View 层实现, 全部走 GPU:
            // 放大图标经圆角轮廓裁剪后由 RenderEffect 模糊向外溢出, 不再预烘软件位图
            // (原 createShadowedIcon 每次启动付一次 ~3MB 位图分配 + saveLayerAlpha/clipPath 软件绘制)
            if (needBlurBg) {
                val blurIconSize = (startingSurfaceIconSizePx / 1.5).toInt()
                // 视图尺寸与原方案一致; 图标经 padding 限定绘制在中央 blurIconSize*2 区域,
                // 四周留白供模糊溢出 (与原 shadowBitmap 中 scaledSize+shadowSize 布局等价)
                val bgIconSize = blurIconSize * 4
                val iconInset = blurIconSize
                val cornerRadius = blurIconSize *
                        getDevPrefs(Preferences.Dev.DEV_ICON_ROUND_CORNER_RATE) / 100f

                // 同一 Drawable 实例不能挂到两个 View (bounds 会互相覆盖),
                // 经 constantState 复制一份; 复制失败(罕见)时跳过模糊背景, 不影响遮罩本身
                val blurDrawable = currentIconDrawable?.constantState?.newDrawable()?.mutate()
                if (blurDrawable != null) {
                    val iconBlurBGView = ImageView(splashScreenView.context).apply {
                        setImageDrawable(blurDrawable)
                        // padding 限定内容区 = 中央 blurIconSize*2 —— FIT_XY 下图标完整
                        // 显示在该区域内 (若直接铺满视图再 clip, 看到的会是图标的中央裁切而非整体)
                        setPadding(iconInset, iconInset, iconInset, iconInset)
                        scaleType = ImageView.ScaleType.FIT_XY
                        alpha = 90f / 255f   // ≈ 原 saveLayerAlpha(90)
                        outlineProvider = object : ViewOutlineProvider() {
                            override fun getOutline(view: View, outline: Outline) {
                                outline.setRoundRect(
                                    iconInset, iconInset,
                                    view.width - iconInset, view.height - iconInset,
                                    cornerRadius
                                )
                            }
                        }
                        clipToOutline = true
                        setRenderEffect(
                            RenderEffect.createBlurEffect(
                                bgIconSize.toFloat() / 10,
                                bgIconSize.toFloat() / 10,
                                Shader.TileMode.DECAL
                            )
                        )
                        z = -1f
                    }
                    splashScreenView.addView(
                        iconBlurBGView,
                        FrameLayout.LayoutParams(bgIconSize, bgIconSize).apply { gravity = Gravity.CENTER }
                    )
                    iconView.alpha = 0.9f
                    printLog { "build_SplashScreenViewBuilder(): add icon blur bg" }
                }
            }

            // 绘制图标圆角
            if (needRoundCorner) {
                val iconDrawable = ReflectCache.getField<Drawable>(instance!!, "mIconDrawable")
                when {
                    // 没有图标时不绘制圆角
                    iconDrawable == null -> {
                        SplashOutcomeLog.note(currentPackageName, "round corner skipped: no icon drawable")
                        printLog { "build_SplashScreenViewBuilder(): skip round corner, no icon drawable" }
                    }
                    // 不为动态图标绘制圆角
                    iconAnimateListenerClass in iconDrawable.javaClass.interfaces -> {
                        SplashOutcomeLog.note(
                            currentPackageName,
                            "round corner skipped: animated icon (${iconDrawable.javaClass.simpleName})"
                        )
                        printLog { "build_SplashScreenViewBuilder(): skip round corner for animated icon" }
                    }

                    else -> {
                        // 通过 View 轮廓剪裁绘制圆角
                        val cornerRate = getDevPrefs(Preferences.Dev.DEV_ICON_ROUND_CORNER_RATE)
                        iconView.outlineProvider = object : ViewOutlineProvider() {
                            override fun getOutline(view: View, outline: Outline) {
                                val size = minOf(view.width, view.height)
                                if (size <= 0) return
                                outline.setRoundRect(0, 0, view.width, view.height, size * cornerRate / 100f)
                            }
                        }
                        iconView.clipToOutline = true
                        // 仅前景层时不绘制背景与遮罩形状, 圆角只裁剪视图边界, 前景未铺满时看不出圆角
                        SplashOutcomeLog.note(
                            currentPackageName,
                            "round corner applied (source=$currentIconSourceTag, icon=${iconDrawable.javaClass.simpleName}" +
                                    if (currentIconSourceTag.endsWith("|fg")) ", foreground-only: corners visible only if the layer is full-bleed)" else ")"
                        )
                        printLog { "build_SplashScreenViewBuilder(): draw icon round corner" }
                    }
                }
            }
        }

        // Android 12–17 启动画面非自适应图标主入口：ShapeIconFactory.createScaledBitmap(Drawable, int)
        // 直接按 iconBitmapSize 在透明画布居中绘制，绕过系统白色 AdaptiveIconDrawable 包装与 0.5648/0.92 缩小。
        SystemUIHooker.Members.createScaledBitmap_BaseIconFactory.addBeforeHook {
            if (!GenerateHookHandler.isHooking) return@addBeforeHook
            val argDrawable = argOrNull(0) as? Drawable ?: return@addBeforeHook
            val source = (if (state?.iconProcessed == true) currentIconDrawable else null) ?: argDrawable
            val targetSize = SplashIconFactoryResolver.resolveIconBitmapSize(instance, startingSurfaceIconSizePx)
            printLog { "createScaledBitmap_BaseIconFactory(): bypass system white-border wrap & shrink (size=$targetSize)" }
            result = source.renderUnwrappedSplashBitmap(targetSize)
        }

        // Android 16 QPR2 / Android 17 Kotlin BaseIconFactory 核心实现（R8 常将 createScaledBitmap 内联至此）
        SystemUIHooker.Members.createBadgedIconBitmap_BaseIconFactory.addBeforeHook {
            if (!GenerateHookHandler.isHooking) return@addBeforeHook
            val argDrawable = argOrNull(0) as? Drawable ?: return@addBeforeHook
            val source = (if (state?.iconProcessed == true) currentIconDrawable else null) ?: argDrawable
            val targetSize = SplashIconFactoryResolver.resolveIconBitmapSize(instance, startingSurfaceIconSizePx)
            val returnType = SystemUIHooker.Members.createBadgedIconBitmap_BaseIconFactory.returnType
            if (returnType != null) {
                val bitmap = source.renderUnwrappedSplashBitmap(targetSize)
                val bitmapInfo = SplashBitmapInfoFactory.create(returnType, bitmap)
                if (bitmapInfo != null) {
                    printLog { "createBadgedIconBitmap_BaseIconFactory(): bypass system white-border wrap & shrink (size=$targetSize)" }
                    result = bitmapInfo
                    return@addBeforeHook
                }
                bitmap.recycle()
            }
            if (SplashBitmapInfoFactory.disableLegacyWrappingOnIconOptions(argOrNull(1))) {
                if (source !== argDrawable) args(0).set(source)
                printLog { "createBadgedIconBitmap_BaseIconFactory(): disabled wrapNonAdaptiveIcon via IconOptions fallback" }
            }
        }

        // Android 15–17 直接调用 BaseIconFactory.wrapToAdaptiveIcon 的兼容防线（透明底 + 原比例，不缩 0.5648）
        SystemUIHooker.Members.wrapToAdaptiveIcon_BaseIconFactory.addBeforeHook {
            if (!GenerateHookHandler.isHooking) return@addBeforeHook
            val argDrawable = argOrNull(0) as? Drawable ?: return@addBeforeHook
            val source = (if (state?.iconProcessed == true) currentIconDrawable else null) ?: argDrawable
            printLog { "wrapToAdaptiveIcon_BaseIconFactory(): avoid white-border adaptive wrap" }
            result = source as? AdaptiveIconDrawable ?: TransparentAdaptiveIconDrawable(source)
        }

        // Android 12–16 QPR1 兼容：不使用自带的图标缩放, 防止出现图标白边及图标错位
        SystemUIHooker.Members.normalizeAndWrapToAdaptiveIcon.addBeforeHook {
            if (GenerateHookHandler.isHooking) {
                printLog { "normalizeAndWrapToAdaptiveIcon(): avoid shrink icon by system ui" }
                val boolShrinkNonAdaptiveIconsIndex = firstArgIndex { it is Boolean }
                if (boolShrinkNonAdaptiveIconsIndex != -1) {
                    args(boolShrinkNonAdaptiveIconsIndex).set(false)
                } else {
                    // 经 ReflectCache 解析 (按运行时类缓存, 含父类查找), 避免每次启动重复扫描。
                    // ROM 签名差异可能让 Drawable/FloatArray 入参缺失 —— 安全查找, 缺则放弃替换
                    val oriDrawable = firstArgOfType<Drawable>()
                    val outScale = firstArgOfType<FloatArray>()
                    val normalizer = ReflectCache.invokeMethod<Any>(instance!!, "getNormalizer")
                    val scale = normalizer?.let {
                        ReflectCache.invokeMethod<Float>(
                            it,
                            "getScale",
                            oriDrawable,
                            firstArgOfType<RectF>(),
                            null,
                            null
                        )
                    } ?: 0.92f
                    if (outScale == null || oriDrawable == null) return@addBeforeHook
                    outScale[0] = scale
                    val returnType = SystemUIHooker.Members.normalizeAndWrapToAdaptiveIcon.returnType
                    result = if (returnType == classOf<AdaptiveIconDrawable>())
                        TransparentAdaptiveIconDrawable(oriDrawable)
                    else
                        oriDrawable
                }
            }
        }

        SystemUIHooker.Members.createIconBitmap_BaseIconFactory.addBeforeHook {
            // 必须和 normalizeAndWrapToAdaptiveIcon 一样用 ThreadLocal 精确圈定作用域。
            // 通知图标 / Recents / QS 同样使用此入口，只允许当前同步 splash 会话替换尺寸。
            if (!GenerateHookHandler.isHooking) return@addBeforeHook

            (argOrNull(0) as? Drawable)?.let { drawable ->
                val targetSize = SplashIconFactoryResolver.resolveIconBitmapSize(instance, startingSurfaceIconSizePx)
                printLog { "createIconBitmap_BaseIconFactory(): avoid shrink icon by system ui (size=$targetSize)" }
                result = drawable.renderUnwrappedSplashBitmap(targetSize)
            }
        }

        // 强制使图标背景被判断为复杂, 以防止安卓抹去简单的图标背景
        SystemUIHooker.Members.iconColor_constructor.addAfterHook {
            ReflectCache.setField(instance!!, "mIsBgComplex", true)
        }

        /**
         * 上面的构造器 Hook 在 AOT 编译的 SystemUI 上会失效 (IconColor 构造器被内联进 build()),
         * 导致宿主对纯色背景的分层图标只取前景层。这里在 build() 前把 mTmpAttrs.mIconBgColor
         * 临时设为 mThemeColor: 宿主因 mIconBgColor != 0 走完整图标分支, 且与主题色相同,
         * createIconDrawable 不会额外叠加遮罩背景; build() 后恢复为 0
         */
        SystemUIHooker.Members.build_StartingWindowViewBuilder.addBeforeHook {
            if (prefs.get(Preferences.Icon.ICON_FOREGROUND_ONLY)) return@addBeforeHook
            val builder = instance ?: return@addBeforeHook
            val tmpAttrs = ReflectCache.getField<Any>(builder, "this$0")
                ?.let { ReflectCache.getField<Any>(it, "mTmpAttrs") }
            if (tmpAttrs == null) {
                printLog { "build_StartingWindowViewBuilder(): mTmpAttrs not found, skip steering" }
                return@addBeforeHook
            }
            val themeColor = ReflectCache.getField<Int>(builder, "mThemeColor")
            if (themeColor == null || themeColor == 0) {
                printLog { "build_StartingWindowViewBuilder(): mThemeColor unavailable, skip steering" }
                return@addBeforeHook
            }
            if (ReflectCache.getField<Any>(tmpAttrs, "mSplashScreenIcon") != null ||
                ReflectCache.getField<Int>(tmpAttrs, "mIconBgColor") != 0
            ) return@addBeforeHook
            ReflectCache.setField(tmpAttrs, "mIconBgColor", themeColor)
            state?.steeredTmpAttrs = tmpAttrs
            printLog { "build_StartingWindowViewBuilder(): steer mIconBgColor to theme color" }
        }
        SystemUIHooker.Members.build_StartingWindowViewBuilder.addAfterHook({ true }) {
            state?.steeredTmpAttrs?.let {
                ReflectCache.setField(it, "mIconBgColor", 0)
                state?.steeredTmpAttrs = null
            }
        }

        // 图标画质增强之一: 地基修复
        //
        // 宿主默认把图标栅格化成 starting_surface_default_icon_size(108dp)、再放大到
        // starting_surface_icon_size(160dp) 绘制(1.48x 位图放大), 而高密度设备上 loadInDetail
        // 恒为 false。强制走"按目标尺寸栅格化"分支即可消除这次放大: 矢量图标是无损重渲染,
        // 位图图标也少一次重采样。
        //
        // 这里只改一个布尔入参, 开销为零, 可以安全地留在主线程。
        SystemUIHooker.Members.immobileIconDrawableConstructor.addBeforeHook {
            // 图标处理的末位兜底 (构造签名: (Drawable, int, int, boolean, Handler)):
            // getIcon/createIconDrawable 均失效时(如 IconProvider 链路在 ROM 上整体变更),
            // 此处拿到的仍是未处理的原始图标。实例身份判定, 上游已处理则跳过
            val icon = argOrNull(0) as? Drawable ?: return@addBeforeHook
            var effectiveIcon = icon
            if (state?.iconProcessed != true && icon !== currentIconDrawable) {
                printLog { "ImmobileIconDrawable(): icon not processed upstream, fallback processing" }
                effectiveIcon = processIconDrawable(icon)
                args(0).set(effectiveIcon)
            }

            if (prefs.get(Preferences.Icon.ENHANCE_LEVEL) > 0 && state?.hidden != true) {
                if (argCount >= 4 && argOrNull(3) == false) args(3).set(true)

                // 宿主可能复用同一个源实例；独占副本避免并发的 A/B 启动覆盖彼此归属。
                // 无法复制时只保留地基修复，禁止把不确定来源交给后台增强。
                effectiveIcon.copyForRendering()?.let {
                    args(0).set(it)
                    pendingEnhanceTargets[it] = currentEnhanceTarget()
                }
            }
        }

        // 图标画质增强之二: 位图重采样
        //
        // 挂在 preDrawIcon 而不是构造器: 宿主把栅格化 post 到了 preDrawHandler(非主线程), 构造器
        // 却运行在 makeSplashScreenContentView 的同步区间里 —— 在那里做 12~40ms 的重采样会直接
        // 推迟启动遮罩的出现。preDrawIcon 既不在主线程, 拿到的 size 也正是最终绘制尺寸。
        //
        // 缓存未命中且引擎返回 null 时保留原 Drawable, 即只享受地基修复; 开关关闭时两者都不挂。
        SystemUIHooker.Members.preDrawIcon_ImmobileIconDrawable.addBeforeHook({
            prefs.get(Preferences.Icon.ENHANCE_LEVEL) > 0
        }) {
            // 签名: preDrawIcon(Drawable, int size)
            if (argCount < 2) return@addBeforeHook
            val src = argOrNull(0) as? Drawable ?: return@addBeforeHook
            val targetSize = argOrNull(1) as? Int ?: return@addBeforeHook
            if (targetSize <= 0) return@addBeforeHook

            // 取不到归属说明这次栅格化不是本次启动遮罩产生的, 直接放行
            val target = pendingEnhanceTargets.remove(src) ?: return@addBeforeHook
            val pkg = target.pkg
            // cacheKey 含 sourceDir 与图标来源标识, 应用更新或切换图标来源后不会再命中旧位图;
            // 不读 currentApplicationInfo 是因为此刻它可能已被下一次启动覆盖(见 pendingEnhanceTargets 注释)
            val sourceDir = target.sourceDir?.takeIf { it.isNotEmpty() }

            // 离线缓存由应用原始图标渲染, 仅原始图标可用; 命中时比实时路径更快, 未命中再走实时引擎
            val enhanced = (if (target.allowOfflineCache) {
                appContext?.let { ctx -> IconCacheClient.fetch(ctx, pkg, targetSize, sourceDir) }
            } else null)
                ?: IconEnhanceEngine.enhance(
                    src = src,
                    targetSize = targetSize,
                    cacheKey = target.cacheKey,
                    resources = appContext?.resources,
                )

            enhanced?.let {
                args(0).set(it)
                printLog { "IconEnhanceEngine(): enhanced $pkg @ ${targetSize}px" }
            }
        }

        // 后台预热: 图标包 appfilter.xml 解析 (典型 10~50ms) + 离线缓存 Provider 探活。
        // 前者避免首次启动遮罩在热路径上付解析成本(传空串必然 miss, 只触发 load());
        // 后者避免 openFileDescriptor 在首启遮罩上同步冷启动模块进程(可达 ~0.5-1s)
        val needIconPackWarmup = prefs.get(Preferences.Icon.ICON_PACK_PACKAGE_NAME) != "None"
        val needProviderPrewarm = prefs.get(Preferences.Icon.ENHANCE_LEVEL) > 0
        if (needIconPackWarmup || needProviderPrewarm) {
            Thread({
                runCatching {
                    if (needIconPackWarmup) iconPackManager?.getIconByComponentName("")
                    if (needProviderPrewarm) appContext?.let { IconCacheClient.prewarm(it) }
                }
            }, "SSA-IconWarmup").apply { isDaemon = true }.start()
        }
    }

    /** 本次启动遮罩的增强归属, 缓存键含图标来源标识 */
    private fun currentEnhanceTarget() = EnhanceTarget(
        cacheKey = "$currentPackageName|$currentComponentName|${currentApplicationInfo?.sourceDir}|$currentIconSourceTag",
        pkg = currentPackageName,
        sourceDir = currentApplicationInfo?.sourceDir,
        allowOfflineCache = state?.rawAppIconGuaranteed == true,
    )

    /**
     * 处理图标 Drawable 的方法
     *
     * 实现功能:
     * - 替换获取图标方式
     * - 不显示 Splash Screen 图标
     * - 使用图标包
     * - 绘制图标圆角
     *
     * @param oriDrawable 原始 Drawable 对象
     * @return 处理后的 Drawable 对象
     */
    fun processIconDrawable(oriDrawable: Drawable): Drawable {
        val renderState = state ?: return oriDrawable
        if (renderState.iconProcessed && oriDrawable === currentIconDrawable) return oriDrawable
        val shrinkIconType = prefs.get(Preferences.Icon.SHRINK_ICON)

        val isHideSplashScreenIcon = prefs.get(Preferences.Icon.ENABLE_HIDE_SPLASH_SCREEN_ICON) &&
                if (prefs.get(Preferences.Scope.IS_HIDE_SPLASH_SCREEN_ICON_EXCEPTION_MODE))
                    currentPackageName !in prefs.get(Preferences.AppList.HIDE_SPLASH_SCREEN_ICON_LIST)
                else
                    currentPackageName in prefs.get(Preferences.AppList.HIDE_SPLASH_SCREEN_ICON_LIST)

        val iconSize = getIconSize(oriDrawable)

        // 不显示 Splash Screen 图标
        if (isHideSplashScreenIcon) {
            printLog { "getIcon(): draw TRANSPARENT icon" }
            renderState.hidden = true
            renderState.iconProcessed = true
            renderState.rawAppIconGuaranteed = false
            renderState.sourceTag = "hidden"
            renderState.shrink = false
            renderState.largeIcon = null
            renderState.dominantColor = null
            return Color.TRANSPARENT.toDrawable().also { renderState.drawable = it }
        }

        // 检索图标优先级: 使用小米大图标 -> 使用图标包 -> 替换获取图标方式 -> 原始图标
        var sourceTag = "large"
        var usedRawAppIcon = false
        val sourceDrawable = getHyperOSLargeIcon()
            ?: getIconFromIconPack()?.also { sourceTag = "pack:${prefs.get(Preferences.Icon.ICON_PACK_PACKAGE_NAME)}" }
            ?: replaceWayOfGetIcons { usedRawAppIcon = it }?.also { sourceTag = "replace" }
            ?: oriDrawable.also {
                sourceTag = "host"
                usedRawAppIcon = !renderState.hostCustomSplashIcon &&
                    (!isHyperOS || !miuiIcons.isSupportMIUIModeIcon) &&
                    isStandardActivityOrAppIcon()
            }

        // 判断是否需要缩小图标
        when (shrinkIconType) {
            ShrinkIconType.NotShrinkIcon.ordinal -> currentIsNeedShrinkIcon = false
            ShrinkIconType.ShrinkLowResolutionIcon.ordinal -> currentIsNeedShrinkIcon =
                if (sourceDrawable !is AdaptiveIconDrawable) {
                    val intrinsicW = sourceDrawable.intrinsicWidth
                    intrinsicW > 0 && intrinsicW < iconSize / 1.5
                } else false

            ShrinkIconType.ShrinkAllIcon.ordinal -> currentIsNeedShrinkIcon = true
        }
        printLog { "getIcon(): currentIsNeedShrinkIcon: $currentIsNeedShrinkIcon" }

        // 分层图标仅显示前景层
        val foregroundOnly = prefs.get(Preferences.Icon.ICON_FOREGROUND_ONLY) && sourceDrawable is AdaptiveIconDrawable
        var foregroundOnlyApplied = false
        val iconDrawable =
            if (foregroundOnly) {
                sourceDrawable.foreground?.let {
                    foregroundOnlyApplied = true
                    sourceTag += "|fg"
                    AdaptiveForegroundLayerDrawable(it)
                } ?: sourceDrawable
            } else {
                sourceDrawable
            }
        currentIconSourceTag = sourceTag
        renderState.hidden = false
        renderState.rawAppIconGuaranteed = usedRawAppIcon && !foregroundOnlyApplied

        // 获取图标颜色: 仅当背景颜色取自图标时进行
        if (prefs.get(Preferences.Background.CHANG_BG_COLOR_TYPE) == ChangeBGColorTypes.FromIcon.ordinal) {
            val isLight = when (prefs.get(Preferences.Background.BG_COLOR_MODE)) {
                BGColorModes.DarkColor.ordinal -> false
                BGColorModes.FollowSystem.ordinal -> !appContext!!.isDarkMode
                else -> true
            }
            val cacheKey = "$currentPackageName|$currentComponentName|${currentApplicationInfo?.sourceDir}|$sourceTag|$isLight"
            currentIconDominantColor = synchronized(dominantColorCache) { dominantColorCache[cacheKey] }
                ?: iconDrawable.drawableDominantColor(isLight)
                    .also { synchronized(dominantColorCache) { dominantColorCache[cacheKey] = it } }
        }

        // 移除 HyperOS 为自适应图标强制添加的边缘描边
        val finalIconDrawable =
            if (isHyperOS && iconDrawable is AdaptiveIconDrawable && prefs.get(Preferences.Icon.ENABLE_REMOVE_ICON_STROKE)) {
                printLog { "getIcon(): remove icon stroke" }
                NoStrokeAdaptiveIconDrawable.from(iconDrawable)
            } else {
                iconDrawable
            }
        currentIconDrawable = finalIconDrawable
        renderState.iconProcessed = true
        return finalIconDrawable
    }

    private fun restoreFinalIconSizeToDefault(builder: Any?) {
        builder ?: return
        ReflectCache.getField<Any>(builder, "this$0")
            ?.let { ReflectCache.getField<Int>(it, "mIconSize") }
            ?.takeIf { it > 0 }
            ?.let { ReflectCache.setField(builder, "mFinalIconSize", it) }
    }

    /**
     * 获取 SplashScreen 图标的大小
     *
     * @param drawable 要获取大小的 Drawable 对象
     * @return 图标的大小
     */
    private fun getIconSize(drawable: Drawable): Int {
        val mIconSize = startingSurfaceIconSizePx

        return if (drawable is AdaptiveIconDrawable) (mIconSize * 1.2 + 0.5).toInt()
        else mIconSize
    }

    /** 使用小米大图标 */
    private fun getHyperOSLargeIcon(): Drawable? {
        if (isHyperOS && prefs.get(Preferences.Icon.ENABLE_USE_MIUI_LARGE_ICON) && miuiIcons.hasLargeIcon(currentPackageName)) {
            printLog { "getIcon(): use MIUI Large Icon" }
            return miuiIcons.getLargeIconDrawable(currentPackageName)?.let {
                val largeIconSize = miuiIcons.getLargeIconSize(currentPackageName)
                printLog { "getIcon(): large icon size: $largeIconSize" }
                currentUseBigHyperOSLagerIcon = when (largeIconSize) {
                    "1x2", "2x1", "2x2" -> true
                    "1x1" -> false
                    else -> null
                }

                // 转换成正方形图标
                if (largeIconSize == "1x2" || largeIconSize == "2x1") {
                    it.convertToSquareDrawable()
                } else {
                    it
                }
            }
        }
        return null
    }

    /** 使用图标包 */
    private fun getIconFromIconPack(): Drawable? {
        if (prefs.get(Preferences.Icon.ICON_PACK_PACKAGE_NAME) == "None") return null
        val manager = iconPackManager ?: return null

        printLog { "getIcon(): use Icon Pack" }
        val componentKey =
            if (currentComponentName.isNotEmpty()) "ComponentInfo{$currentPackageName/$currentComponentName}"
            else null
        // activity-alias 场景: currentComponentName 可能是目标 Activity, 而 appfilter 键的是
        // 启动器组件(或反过来) —— targetActivity 变体与包级回退各自补一侧
        val targetKey = currentActivityInfo?.targetActivity
            ?.takeIf { it.isNotEmpty() && it != currentComponentName }
            ?.let { "ComponentInfo{$currentPackageName/$it}" }
        val hit = when {
            currentPackageName == "com.android.contacts" && componentKey != null ->
                manager.getIconByComponentName(componentKey)

            componentKey != null ->
                manager.getIconByComponentName(componentKey)
                    ?: targetKey?.let { manager.getIconByComponentName(it) }
                    ?: manager.getIconByPackageName(currentPackageName)

            else -> manager.getIconByPackageName(currentPackageName)
        }
        printLog {
            "getIcon(): icon pack lookup ${if (hit != null) "hit" else "miss"} " +
                    "(pkg=$currentPackageName, component=${componentKey ?: "-"})"
        }
        return hit
    }

    /**
     * 替换获取图标方式
     *
     * 使用 Context.packageManager.getApplicationIcon() 的方式获取图标
     */
    private inline fun replaceWayOfGetIcons(onRawAppIcon: (Boolean) -> Unit): Drawable? {
        if (!prefs.get(Preferences.Icon.ENABLE_REPLACE_ICON)) return null

        printLog { "getIcon(): replace way of getting icon" }
        val pm = appContext!!.packageManager

        // 应用内通过 activity-alias + setComponentEnabledSetting 主动更换图标
        val launchedInfo = currentActivityInfo
        val isSwitchedAliasIcon = launchedInfo != null &&
                launchedInfo.targetActivity != null &&                   // 是 activity-alias
                launchedInfo.icon != 0 &&                                // alias 自带图标
                launchedInfo.icon != (currentApplicationInfo?.icon ?: 0) // 不同于默认应用图标

        return when {
            // 0、应用内主动更换的图标
            isSwitchedAliasIcon -> {
                val aliasIcon = runCatching { launchedInfo.loadIcon(pm) }.getOrNull()
                if (aliasIcon != null) {
                    onRawAppIcon(false)
                    aliasIcon
                } else {
                    onRawAppIcon(isStandardActivityOrAppIcon())
                    getActivityIconOrApp(pm)
                }
            }

            // 1、处理电话拨号界面（正常情况下已被阶段 0 覆盖）
            currentPackageName == "com.android.contacts" && currentComponentName.isNotEmpty() -> {
                onRawAppIcon(isStandardActivityOrAppIcon())
                getActivityIconOrApp(pm)
            }

            // 2、在 HyperOS 上尝试获取完美图标
            isHyperOS && miuiIcons.isSupportMIUIModeIcon -> {
                onRawAppIcon(false)
                miuiIcons.getFancyIconDrawable(
                    currentPackageName,
                    currentApplicationInfo?.uid?.let { it / 100000 } ?: appUserId,
                    currentApplicationInfo,
                    currentComponentName
                )
            }

            // 3、LauncherActivityInfo.getIcon(0) 取主题图标 (Flyme 等主题在 PM 层生效的 ROM 有效,
            //    无主题机制的 ROM 返回等价原图标), 失败时回退到 ComponentName/Application 图标
            else -> {
                val themed = miuiIcons.getThemedIconViaLauncherApps(
                    currentPackageName,
                    currentApplicationInfo?.uid?.let { it / 100000 } ?: appUserId
                )
                if (themed != null) {
                    val isFlyme = android.os.Build.BRAND.contains("flyme", ignoreCase = true) ||
                        android.os.Build.DISPLAY.contains("flyme", ignoreCase = true)
                    onRawAppIcon(!isHyperOS && !isFlyme && isStandardActivityOrAppIcon())
                    themed
                } else {
                    onRawAppIcon(isStandardActivityOrAppIcon())
                    getActivityIconOrApp(pm)
                }
            }
        }
    }

    private fun isStandardActivityOrAppIcon(): Boolean {
        val actIcon = currentActivityInfo?.icon ?: 0
        val appIcon = currentApplicationInfo?.icon ?: 0
        return actIcon == 0 || actIcon == appIcon
    }

    /**
     * 使用 ComponentName 获取 Activity 图标
     *
     * 失败时回退到 Application 图标
     * */
    fun getActivityIconOrApp(pm: PackageManager): Drawable {
        if (currentComponentName.isNotEmpty()) {
            try {
                return pm.getActivityIcon(ComponentName(currentPackageName, currentComponentName))
            } catch (_: Exception) {
                // 回退到 Application 图标
            }
        }
        return pm.getApplicationIcon(currentPackageName)
    }
}

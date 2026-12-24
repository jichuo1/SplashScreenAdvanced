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
import android.window.SplashScreenView
import androidx.core.graphics.drawable.toDrawable
import com.SplashScreenAdvanced.xposedmodule.data.preference.PreferenceKey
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
import com.SplashScreenAdvanced.xposedmodule.hook.utils.ReflectCache
import com.SplashScreenAdvanced.xposedmodule.hook.utils.RemotePreferences.observe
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
import com.SplashScreenAdvanced.xposedmodule.utils.XiaomiIconsHelper
import com.SplashScreenAdvanced.xposedmodule.utils.convertToSquareDrawable
import com.SplashScreenAdvanced.xposedmodule.utils.drawableDominantColor
import com.SplashScreenAdvanced.xposedmodule.utils.enhance.IconCacheClient
import com.SplashScreenAdvanced.xposedmodule.utils.enhance.IconEnhanceEngine
import com.SplashScreenAdvanced.xposedmodule.utils.enhance.copyForRendering
import com.SplashScreenAdvanced.xposedmodule.utils.isDarkMode
import com.SplashScreenAdvanced.xposedmodule.utils.renderUnwrappedSplashBitmap
import com.SplashScreenAdvanced.xposedmodule.wrapper.AdaptiveForegroundLayerDrawable
import com.SplashScreenAdvanced.xposedmodule.wrapper.NoStrokeAdaptiveIconDrawable
import com.SplashScreenAdvanced.xposedmodule.wrapper.TransparentAdaptiveIconDrawable
import java.util.Collections
import java.util.WeakHashMap

/** 处理启动遮罩图标替换、小米去描边、缩放/模糊背景/圆角、去白边缩小与画质增强。 */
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

    private data class EnhanceTarget(
        val cacheKey: String,
        val pkg: String,
        val sourceDir: String?,
        val allowOfflineCache: Boolean = false,
    )

    private inline fun <reified T> HookParam.firstArgOfType(): T? =
        (0 until argCount).firstNotNullOfOrNull { argOrNull(it) as? T }

    private inline fun HookParam.firstArgIndex(predicate: (Any?) -> Boolean): Int =
        (0 until argCount).firstOrNull { predicate(argOrNull(it)) } ?: -1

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

    private val pendingEnhanceTargets = Collections.synchronizedMap(WeakHashMap<Drawable, EnhanceTarget>())

    private val startingSurfaceIconSizeResId by lazy {
        runCatching {
            $$"com.android.internal.R$dimen".toClass(loader = appClassLoader)
                .requireField { name = "starting_surface_icon_size" }.getValueFrom<Any, Int>(null)
        }.getOrNull()
    }

    private val startingSurfaceIconSizePx: Int
        get() {
            val res = appResources
            val resId = startingSurfaceIconSizeResId
            return if (res != null && resId != null) res.getDimensionPixelSize(resId)
            else ((160f * (res?.displayMetrics?.density ?: 3f)) + 0.5f).toInt()
        }

    @Volatile
    private var iconPackManagerCache: IconPackManager? = null

    private val iconPackManager: IconPackManager?
        @Synchronized get() = iconPackManagerCache ?: appContext?.let { ctx ->
            IconPackManager(ctx, prefs.get(Preferences.Icon.ICON_PACK_PACKAGE_NAME)).also { iconPackManagerCache = it }
        }

    private val miuiIcons by lazy { appContext?.let { XiaomiIconsHelper(it, appClassLoader) } }

    private val iconAnimateListenerClass by lazy {
        $$"android.window.SplashScreenView$IconAnimateListener".toClass(loader = appClassLoader)
    }

    private val dominantColorCache = object : LinkedHashMap<String, Int>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Int>): Boolean = size > 128
    }

    private fun clearDominantColorCache() = synchronized(dominantColorCache) { dominantColorCache.clear() }

    private val shouldRemoveMiuiStroke: Boolean
        get() = isHyperOS && prefs.get(Preferences.Icon.ENABLE_REMOVE_ICON_STROKE)

    private fun matchesListRule(
        enabledKey: PreferenceKey<Boolean>,
        exceptionKey: PreferenceKey<Boolean>,
        listKey: PreferenceKey<Set<String>>,
    ): Boolean {
        if (!prefs.get(enabledKey)) return false
        val inList = currentPackageName in prefs.get(listKey)
        return if (prefs.get(exceptionKey)) !inList else inList
    }

    override fun onHook() {
        Preferences.Icon.ICON_PACK_PACKAGE_NAME.observe(fireImmediately = false) {
            clearDominantColorCache(); iconPackManagerCache = null; IconEnhanceEngine.clearCache()
        }
        listOf(
            Preferences.Icon.ICON_FOREGROUND_ONLY,
            Preferences.Icon.ENABLE_REMOVE_ICON_STROKE,
            Preferences.Icon.ENABLE_USE_MIUI_LARGE_ICON,
            Preferences.Icon.ENABLE_REPLACE_ICON,
        ).forEach { key ->
            key.observe(fireImmediately = false) { clearDominantColorCache(); IconEnhanceEngine.clearCache() }
        }
        Preferences.Icon.ENHANCE_LEVEL.observe(fireImmediately = false) { IconEnhanceEngine.clearCache() }

        SystemUIHooker.Members.getWindowAttrs.addAfterHook {
            val isDefaultStyle = matchesListRule(
                Preferences.Icon.ENABLE_DEFAULT_STYLE,
                Preferences.Scope.IS_DEFAULT_STYLE_LIST_EXCEPTION_MODE,
                Preferences.AppList.DEFAULT_STYLE_LIST,
            )
            val attrs = (if (argCount > 2) {
                (0 until argCount).firstNotNullOfOrNull { idx ->
                    argOrNull(idx)?.takeIf { it.javaClass.simpleName.contains("WindowAttrs") || ReflectCache.getField<Any>(it, "mSplashScreenIcon") != null }
                }
            } else null) ?: argOrNull(1)
            if (isDefaultStyle && attrs != null) ReflectCache.setField(attrs, "mSplashScreenIcon", null)
            state?.hostCustomSplashIcon = !isDefaultStyle && attrs != null &&
                ReflectCache.getField<Any>(attrs, "mSplashScreenIcon") != null
            printLog { "getWindowAttrs():${if (isDefaultStyle) "" else " not"} ignore set icon" }
        }

        val interceptGetIcon: HookParam.(String) -> Unit = { tag ->
            if (GenerateHookHandler.isHooking) {
                val icon = result as? Drawable
                if (icon != null && !(state?.iconProcessed == true && icon === currentIconDrawable)) {
                    printLog { "$tag: process splash icon" }
                    result = processIconDrawable(icon)
                }
            }
        }
        SystemUIHooker.Members.getIcon_HighResIconProvider.addAfterHook { interceptGetIcon("getIcon_HighResIconProvider()") }
        SystemUIHooker.Members.getIcon_IconProvider.addAfterHook { interceptGetIcon("getIcon_IconProvider()") }

        SystemUIHooker.Members.processAdaptiveIcon_StartingWindowViewBuilder.addBeforeHook {
            val iconIndex = firstArgIndex { it is Drawable }
            val passedIcon = if (iconIndex >= 0) argOrNull(iconIndex) as? Drawable else null
            if (passedIcon == null) return@addBeforeHook
            if (state?.iconProcessed == true) {
                val current = currentIconDrawable
                if (current != null && passedIcon !== current) args(iconIndex).set(current)
                return@addBeforeHook
            }
            printLog { "processAdaptiveIcon(): processing before ShapeIconFactory" }
            args(iconIndex).set(processIconDrawable(passedIcon))
        }

        SystemUIHooker.Members.createIconDrawable.addBeforeHook {
            clearSteeredAttrs()
            val iconIndex = firstArgIndex { it is Drawable }
            val passedIcon = if (iconIndex >= 0) argOrNull(iconIndex) as? Drawable else null
            val legacyIndex = firstArgIndex { it is Boolean }
            val isLegacy = if (legacyIndex >= 0) argOrNull(legacyIndex) as? Boolean == true else false
            val fullIcon = currentIconDrawable as? AdaptiveIconDrawable
            val renderState = state

            if (iconIndex >= 0 && passedIcon != null) {
                when (SplashLegacyIconPolicy.decideCreateIconAction(
                    isLegacy = isLegacy,
                    iconProcessed = renderState?.iconProcessed == true,
                    hasPassedIcon = true,
                    hasCurrentIcon = currentIconDrawable != null,
                    foregroundOnlyPref = prefs.get(Preferences.Icon.ICON_FOREGROUND_ONLY),
                    passedIsCurrentAdaptiveForeground = fullIcon != null && passedIcon === fullIcon.foreground,
                )) {
                    SplashLegacyIconPolicy.CreateIconAction.SWAP_BACK_FULL_ADAPTIVE -> {
                        args(iconIndex).set(fullIcon)
                        restoreFinalIconSizeToDefault(instance)
                        printLog { "createIconDrawable(): foreground-only swapped back to full adaptive" }
                    }
                    SplashLegacyIconPolicy.CreateIconAction.RESTORE_UPSTREAM_LEGACY -> {
                        args(iconIndex).set(currentIconDrawable!!.convertToSquareDrawable())
                        printLog { "createIconDrawable(): restored clean upstream icon on legacy path" }
                    }
                    SplashLegacyIconPolicy.CreateIconAction.FALLBACK_PROCESS -> {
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
                            printLog { "createIconDrawable(): switched replaced custom splash icon to legacy" }
                        } else {
                            args(iconIndex).set(processed)
                            if (!isLegacy && processed !== passedIcon) restoreFinalIconSizeToDefault(instance)
                        }
                    }
                    SplashLegacyIconPolicy.CreateIconAction.KEEP_AS_IS -> Unit
                }
            }
            val inst = instance
            val size = inst?.let { ReflectCache.getField<Int>(it, "mFinalIconSize") } ?: 0
            when {
                inst != null && currentUseBigHyperOSLagerIcon == true -> {
                    ReflectCache.setField(inst, "mFinalIconSize", (size * 1.35).toInt())
                    printLog { "createIconDrawable(): enlarge icon" }
                }
                inst != null && currentIsNeedShrinkIcon -> {
                    ReflectCache.setField(inst, "mFinalIconSize", (size / 1.5).toInt())
                    printLog { "createIconDrawable(): shrink icon" }
                }
            }
        }

        // 模糊背景 + 圆角（优先使用公共 API SplashScreenView.iconView，零反射兼容 Android 12–18+）
        SystemUIHooker.Members.build_SplashScreenViewBuilder.addAfterHook {
            val needBlurBg = prefs.get(Preferences.Icon.SHRINK_ICON) != ShrinkIconType.NotShrinkIcon.ordinal &&
                prefs.get(Preferences.Icon.ENABLE_ADD_ICON_BLUR_BG) &&
                currentIsNeedShrinkIcon &&
                currentUseBigHyperOSLagerIcon != true
            val roundCornerEnabled = prefs.get(Preferences.Display.ENABLE_DRAW_ROUND_CORNER)
            val needRoundCorner = roundCornerEnabled && currentUseBigHyperOSLagerIcon != true
            if (roundCornerEnabled && !needRoundCorner) {
                SplashOutcomeLog.note(currentPackageName, "round corner skipped: HyperOS large icon")
            }
            if (!needBlurBg && !needRoundCorner) return@addAfterHook

            val splashScreenView = result as? FrameLayout ?: run {
                if (roundCornerEnabled) SplashOutcomeLog.note(currentPackageName, "round corner skipped: splash view is ${result?.javaClass?.simpleName}")
                return@addAfterHook
            }
            val iconViewRaw = (splashScreenView as? SplashScreenView)?.iconView
                ?: ReflectCache.getField<View>(splashScreenView, "mIconView")
                ?: run {
                    if (roundCornerEnabled) SplashOutcomeLog.note(currentPackageName, "round corner skipped: iconView not found")
                    return@addAfterHook
                }
            val iconView = iconViewRaw as? ImageView ?: run {
                if (roundCornerEnabled) SplashOutcomeLog.note(currentPackageName, "round corner skipped: iconView is ${iconViewRaw.javaClass.simpleName}")
                return@addAfterHook
            }

            if (needBlurBg) attachBlurBackground(splashScreenView, iconView)
            if (needRoundCorner) applyRoundCorner(instance, iconView)
        }

        // Android 12–18 启动画面非自适应图标防白边缩小链路
        SystemUIHooker.Members.createScaledBitmap_BaseIconFactory.addBeforeHook {
            if (!GenerateHookHandler.isHooking) return@addBeforeHook
            val source = resolveUnwrappedSource(argOrNull(0) as? Drawable ?: return@addBeforeHook)
            val targetSize = SplashIconFactoryResolver.resolveIconBitmapSize(instance, startingSurfaceIconSizePx)
            printLog { "createScaledBitmap_BaseIconFactory(): bypass wrap & shrink (size=$targetSize)" }
            result = source.renderUnwrappedSplashBitmap(targetSize)
        }

        SystemUIHooker.Members.createBadgedIconBitmap_BaseIconFactory.addBeforeHook {
            if (!GenerateHookHandler.isHooking) return@addBeforeHook
            val argDrawable = argOrNull(0) as? Drawable ?: return@addBeforeHook
            val source = resolveUnwrappedSource(argDrawable)
            val targetSize = SplashIconFactoryResolver.resolveIconBitmapSize(instance, startingSurfaceIconSizePx)
            val returnType = SystemUIHooker.Members.createBadgedIconBitmap_BaseIconFactory.returnType
            if (returnType != null) {
                val bitmap = source.renderUnwrappedSplashBitmap(targetSize)
                val bitmapInfo = SplashBitmapInfoFactory.create(returnType, bitmap)
                if (bitmapInfo != null) {
                    printLog { "createBadgedIconBitmap_BaseIconFactory(): bypass wrap & shrink (size=$targetSize)" }
                    result = bitmapInfo
                    return@addBeforeHook
                }
                bitmap.recycle()
            }
            if (SplashBitmapInfoFactory.disableLegacyWrappingOnIconOptions(argOrNull(1)) && source !== argDrawable) {
                args(0).set(source)
            }
        }

        SystemUIHooker.Members.wrapToAdaptiveIcon_BaseIconFactory.addBeforeHook {
            if (!GenerateHookHandler.isHooking) return@addBeforeHook
            val source = resolveUnwrappedSource(argOrNull(0) as? Drawable ?: return@addBeforeHook)
            result = source as? AdaptiveIconDrawable ?: TransparentAdaptiveIconDrawable(source)
        }

        SystemUIHooker.Members.normalizeAndWrapToAdaptiveIcon.addBeforeHook {
            if (!GenerateHookHandler.isHooking) return@addBeforeHook
            val boolIdx = firstArgIndex { it is Boolean }
            if (boolIdx != -1) {
                args(boolIdx).set(false)
            } else {
                val oriDrawable = firstArgOfType<Drawable>() ?: return@addBeforeHook
                val source = resolveUnwrappedSource(oriDrawable)
                val outScale = firstArgOfType<FloatArray>() ?: return@addBeforeHook
                val scale = instance?.let { ReflectCache.invokeMethod<Any>(it, "getNormalizer") }?.let {
                    ReflectCache.invokeMethod<Float>(it, "getScale", source, firstArgOfType<RectF>(), null, null)
                } ?: 0.92f
                outScale[0] = scale
                result = if (SystemUIHooker.Members.normalizeAndWrapToAdaptiveIcon.returnType == classOf<AdaptiveIconDrawable>()) {
                    source as? AdaptiveIconDrawable ?: TransparentAdaptiveIconDrawable(source)
                } else source
            }
        }

        SystemUIHooker.Members.createIconBitmap_BaseIconFactory.addBeforeHook {
            if (!GenerateHookHandler.isHooking) return@addBeforeHook
            val drawable = argOrNull(0) as? Drawable ?: return@addBeforeHook
            val targetSize = SplashIconFactoryResolver.resolveIconBitmapSize(instance, startingSurfaceIconSizePx)
            result = drawable.renderUnwrappedSplashBitmap(targetSize)
        }

        SystemUIHooker.Members.iconColor_constructor.addAfterHook {
            instance?.let { ReflectCache.setField(it, "mIsBgComplex", true) }
        }

        SystemUIHooker.Members.build_StartingWindowViewBuilder.addBeforeHook {
            if (prefs.get(Preferences.Icon.ICON_FOREGROUND_ONLY)) return@addBeforeHook
            val builder = instance ?: return@addBeforeHook
            val tmpAttrs = ReflectCache.getField<Any>(builder, "this$0")
                ?.let { ReflectCache.getField<Any>(it, "mTmpAttrs") } ?: return@addBeforeHook
            val themeColor = ReflectCache.getField<Int>(builder, "mThemeColor")?.takeIf { it != 0 } ?: return@addBeforeHook
            if (ReflectCache.getField<Any>(tmpAttrs, "mSplashScreenIcon") != null ||
                ReflectCache.getField<Int>(tmpAttrs, "mIconBgColor") != 0
            ) return@addBeforeHook
            ReflectCache.setField(tmpAttrs, "mIconBgColor", themeColor)
            state?.steeredTmpAttrs = tmpAttrs
        }
        SystemUIHooker.Members.build_StartingWindowViewBuilder.addAfterHook({ true }) { clearSteeredAttrs() }

        // 图标画质增强：地基修复 + 归属绑定
        SystemUIHooker.Members.immobileIconDrawableConstructor.addBeforeHook {
            val icon = argOrNull(0) as? Drawable ?: return@addBeforeHook
            var effectiveIcon = icon
            if (state?.iconProcessed != true && icon !== currentIconDrawable) {
                effectiveIcon = processIconDrawable(icon)
                args(0).set(effectiveIcon)
            }
            if (prefs.get(Preferences.Icon.ENHANCE_LEVEL) > 0 && state?.hidden != true) {
                if (argCount >= 4 && argOrNull(3) == false) args(3).set(true)
                effectiveIcon.copyForRendering()?.let {
                    args(0).set(it)
                    pendingEnhanceTargets[it] = currentEnhanceTarget()
                }
            }
        }

        // 图标画质增强：后台 preDrawIcon 执行离线缓存复用或实时 EEDI+SSAA+FXAA+CAS 管线
        SystemUIHooker.Members.preDrawIcon_ImmobileIconDrawable.addBeforeHook({ prefs.get(Preferences.Icon.ENHANCE_LEVEL) > 0 }) {
            if (argCount < 2) return@addBeforeHook
            val src = argOrNull(0) as? Drawable ?: return@addBeforeHook
            val targetSize = argOrNull(1) as? Int ?: return@addBeforeHook
            if (targetSize <= 0) return@addBeforeHook
            val target = pendingEnhanceTargets.remove(src) ?: return@addBeforeHook
            val sourceDir = target.sourceDir?.takeIf { it.isNotEmpty() }

            val enhanced = (if (target.allowOfflineCache) {
                appContext?.let { IconCacheClient.fetch(it, target.pkg, targetSize, sourceDir) }
            } else null) ?: IconEnhanceEngine.enhance(src, targetSize, target.cacheKey, appContext?.resources)

            enhanced?.let {
                args(0).set(it)
                printLog { "IconEnhanceEngine(): enhanced ${target.pkg} @ ${targetSize}px" }
            }
        }

        val needIconPackWarmup = prefs.get(Preferences.Icon.ICON_PACK_PACKAGE_NAME) != "None"
        val needProviderPrewarm = prefs.get(Preferences.Icon.ENHANCE_LEVEL) > 0
        if (needIconPackWarmup || needProviderPrewarm) {
            Thread({
                try {
                    if (needIconPackWarmup) iconPackManager?.getIconByComponentName("")
                    if (needProviderPrewarm) {
                        appContext?.let { IconCacheClient.prewarm(it) }
                        if (prefs.get(Preferences.Icon.ENHANCE_GPU)) {
                            com.SplashScreenAdvanced.xposedmodule.utils.enhance.GpuResampler.prewarmAsync()
                        }
                    }
                } catch (_: Throwable) {}
            }, "SSA-IconWarmup").apply { isDaemon = true }.start()
        }
    }

    private fun resolveUnwrappedSource(argDrawable: Drawable): Drawable =
        (if (state?.iconProcessed == true) currentIconDrawable else null) ?: argDrawable

    private fun clearSteeredAttrs() {
        state?.steeredTmpAttrs?.let {
            ReflectCache.setField(it, "mIconBgColor", 0)
            state?.steeredTmpAttrs = null
        }
    }

    private fun attachBlurBackground(splashScreenView: FrameLayout, iconView: ImageView) {
        val blurDrawable = currentIconDrawable?.copyForRendering() ?: return
        val blurIconSize = (startingSurfaceIconSizePx / 1.5).toInt()
        val bgIconSize = blurIconSize * 4
        val cornerRadius = blurIconSize * getDevPrefs(Preferences.Dev.DEV_ICON_ROUND_CORNER_RATE) / 100f
        val blurView = ImageView(splashScreenView.context).apply {
            setImageDrawable(blurDrawable)
            setPadding(blurIconSize, blurIconSize, blurIconSize, blurIconSize)
            scaleType = ImageView.ScaleType.FIT_XY
            alpha = 90f / 255f
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(blurIconSize, blurIconSize, view.width - blurIconSize, view.height - blurIconSize, cornerRadius)
                }
            }
            clipToOutline = true
            setRenderEffect(RenderEffect.createBlurEffect(bgIconSize / 10f, bgIconSize / 10f, Shader.TileMode.DECAL))
            z = -1f
        }
        splashScreenView.addView(blurView, FrameLayout.LayoutParams(bgIconSize, bgIconSize).apply { gravity = Gravity.CENTER })
        iconView.alpha = 0.9f
    }

    private fun applyRoundCorner(builderInstance: Any?, iconView: ImageView) {
        val iconDrawable = builderInstance?.let { ReflectCache.getField<Drawable>(it, "mIconDrawable") } ?: iconView.drawable
        when {
            iconDrawable == null -> SplashOutcomeLog.note(currentPackageName, "round corner skipped: no icon drawable")
            iconAnimateListenerClass in iconDrawable.javaClass.interfaces ->
                SplashOutcomeLog.note(currentPackageName, "round corner skipped: animated icon (${iconDrawable.javaClass.simpleName})")
            else -> {
                val cornerRate = getDevPrefs(Preferences.Dev.DEV_ICON_ROUND_CORNER_RATE)
                iconView.outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: Outline) {
                        val size = minOf(view.width, view.height)
                        if (size > 0) outline.setRoundRect(0, 0, view.width, view.height, size * cornerRate / 100f)
                    }
                }
                iconView.clipToOutline = true
                SplashOutcomeLog.note(
                    currentPackageName,
                    "round corner applied (source=$currentIconSourceTag, icon=${iconDrawable.javaClass.simpleName}" +
                        if (currentIconSourceTag.endsWith("|fg")) ", foreground-only)" else ")",
                )
            }
        }
    }

    private fun currentEnhanceTarget(): EnhanceTarget {
        val strokeTag = if (shouldRemoveMiuiStroke) "|ns" else ""
        return EnhanceTarget(
            cacheKey = "$currentPackageName|$currentComponentName|${currentApplicationInfo?.sourceDir}|$currentIconSourceTag$strokeTag",
            pkg = currentPackageName,
            sourceDir = currentApplicationInfo?.sourceDir,
            allowOfflineCache = state?.rawAppIconGuaranteed == true,
        )
    }

    fun processIconDrawable(oriDrawable: Drawable): Drawable {
        val renderState = state ?: return oriDrawable
        if (renderState.iconProcessed && oriDrawable === currentIconDrawable) return oriDrawable

        if (matchesListRule(
                Preferences.Icon.ENABLE_HIDE_SPLASH_SCREEN_ICON,
                Preferences.Scope.IS_HIDE_SPLASH_SCREEN_ICON_EXCEPTION_MODE,
                Preferences.AppList.HIDE_SPLASH_SCREEN_ICON_LIST,
            )
        ) {
            renderState.hidden = true
            renderState.iconProcessed = true
            renderState.rawAppIconGuaranteed = false
            renderState.sourceTag = "hidden"
            renderState.shrink = false
            renderState.largeIcon = null
            renderState.dominantColor = null
            return Color.TRANSPARENT.toDrawable().also { renderState.drawable = it }
        }

        val iconSize = getIconSize(oriDrawable)
        var sourceTag = "large"
        var usedRawAppIcon = false
        val sourceDrawable = getHyperOSLargeIcon()
            ?: getIconFromIconPack()?.also { sourceTag = "pack:${prefs.get(Preferences.Icon.ICON_PACK_PACKAGE_NAME)}" }
            ?: replaceWayOfGetIcons { usedRawAppIcon = it }?.also { sourceTag = "replace" }
            ?: oriDrawable.also {
                sourceTag = "host"
                usedRawAppIcon = !renderState.hostCustomSplashIcon &&
                    (!isHyperOS || miuiIcons?.isSupportMIUIModeIcon != true) &&
                    isStandardActivityOrAppIcon()
            }

        currentIsNeedShrinkIcon = when (prefs.get(Preferences.Icon.SHRINK_ICON)) {
            ShrinkIconType.ShrinkLowResolutionIcon.ordinal ->
                sourceDrawable !is AdaptiveIconDrawable && sourceDrawable.intrinsicWidth.let { it > 0 && it < iconSize / 1.5 }
            ShrinkIconType.ShrinkAllIcon.ordinal -> true
            else -> false
        }

        val foregroundOnly = prefs.get(Preferences.Icon.ICON_FOREGROUND_ONLY) && sourceDrawable is AdaptiveIconDrawable
        var foregroundOnlyApplied = false
        val iconDrawable = if (foregroundOnly) {
            sourceDrawable.foreground?.let {
                foregroundOnlyApplied = true
                sourceTag += "|fg"
                AdaptiveForegroundLayerDrawable(it)
            } ?: sourceDrawable
        } else sourceDrawable

        currentIconSourceTag = sourceTag
        renderState.hidden = false
        renderState.rawAppIconGuaranteed = usedRawAppIcon && !foregroundOnlyApplied

        if (prefs.get(Preferences.Background.CHANG_BG_COLOR_TYPE) == ChangeBGColorTypes.FromIcon.ordinal) {
            val isLight = when (prefs.get(Preferences.Background.BG_COLOR_MODE)) {
                BGColorModes.DarkColor.ordinal -> false
                BGColorModes.FollowSystem.ordinal -> appContext?.isDarkMode != true
                else -> true
            }
            val cacheKey = "$currentPackageName|$currentComponentName|${currentApplicationInfo?.sourceDir}|$sourceTag|$isLight"
            currentIconDominantColor = synchronized(dominantColorCache) { dominantColorCache[cacheKey] }
                ?: iconDrawable.drawableDominantColor(isLight).also {
                    synchronized(dominantColorCache) { dominantColorCache[cacheKey] = it }
                }
        }

        // 移除 HyperOS 图标描边（同时覆盖 AdaptiveIconDrawable 实时绘制与已烘焙描边的 BitmapDrawable）
        val finalIconDrawable = if (shouldRemoveMiuiStroke) {
            printLog { "getIcon(): strip MIUI icon stroke (${iconDrawable.javaClass.simpleName})" }
            NoStrokeAdaptiveIconDrawable.stripStroke(iconDrawable, appResources)
        } else iconDrawable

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

    private fun getIconSize(drawable: Drawable): Int {
        val mIconSize = startingSurfaceIconSizePx
        return if (drawable is AdaptiveIconDrawable) (mIconSize * 1.2 + 0.5).toInt() else mIconSize
    }

    private fun getHyperOSLargeIcon(): Drawable? {
        val icons = miuiIcons ?: return null
        if (!isHyperOS || !prefs.get(Preferences.Icon.ENABLE_USE_MIUI_LARGE_ICON) || !icons.hasLargeIcon(currentPackageName)) return null
        return icons.getLargeIconDrawable(currentPackageName)?.let {
            val largeIconSize = icons.getLargeIconSize(currentPackageName)
            currentUseBigHyperOSLagerIcon = when (largeIconSize) {
                "1x2", "2x1", "2x2" -> true
                "1x1" -> false
                else -> null
            }
            if (largeIconSize == "1x2" || largeIconSize == "2x1") it.convertToSquareDrawable() else it
        }
    }

    private fun getIconFromIconPack(): Drawable? {
        if (prefs.get(Preferences.Icon.ICON_PACK_PACKAGE_NAME) == "None") return null
        val manager = iconPackManager ?: return null
        val componentKey = currentComponentName.takeIf { it.isNotEmpty() }?.let { "ComponentInfo{$currentPackageName/$it}" }
        val targetKey = currentActivityInfo?.targetActivity
            ?.takeIf { it.isNotEmpty() && it != currentComponentName }
            ?.let { "ComponentInfo{$currentPackageName/$it}" }
        return when {
            currentPackageName == "com.android.contacts" && componentKey != null -> manager.getIconByComponentName(componentKey)
            componentKey != null -> manager.getIconByComponentName(componentKey)
                ?: targetKey?.let { manager.getIconByComponentName(it) }
                ?: manager.getIconByPackageName(currentPackageName)
            else -> manager.getIconByPackageName(currentPackageName)
        }
    }

    private fun replaceWayOfGetIcons(onRawAppIcon: (Boolean) -> Unit): Drawable? {
        if (!prefs.get(Preferences.Icon.ENABLE_REPLACE_ICON)) return null
        val pm = appContext?.packageManager ?: return null
        val removeStroke = shouldRemoveMiuiStroke
        val launchedInfo = currentActivityInfo
        val isSwitchedAliasIcon = launchedInfo != null &&
            launchedInfo.targetActivity != null &&
            launchedInfo.icon != 0 &&
            launchedInfo.icon != (currentApplicationInfo?.icon ?: 0)
        val userId = currentApplicationInfo?.uid?.let { it / 100000 } ?: appUserId
        val icons = miuiIcons

        return when {
            isSwitchedAliasIcon -> runCatching { launchedInfo.loadIcon(pm) }.getOrNull()?.also { onRawAppIcon(false) }
                ?: getActivityIconOrApp(pm).also { onRawAppIcon(isStandardActivityOrAppIcon()) }
            currentPackageName == "com.android.contacts" && currentComponentName.isNotEmpty() ->
                getActivityIconOrApp(pm).also { onRawAppIcon(isStandardActivityOrAppIcon()) }
            isHyperOS && icons != null && icons.isSupportMIUIModeIcon -> {
                onRawAppIcon(false)
                icons.getFancyIconDrawable(
                    packageName = currentPackageName,
                    userId = userId,
                    applicationInfo = currentApplicationInfo,
                    className = currentComponentName,
                    removeStroke = removeStroke,
                    activityInfo = currentActivityInfo,
                )
            }
            else -> {
                val themed = icons?.getThemedIconViaLauncherApps(currentPackageName, userId)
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

    fun getActivityIconOrApp(pm: PackageManager): Drawable {
        if (currentComponentName.isNotEmpty()) {
            try {
                return pm.getActivityIcon(ComponentName(currentPackageName, currentComponentName))
            } catch (_: Throwable) {}
        }
        return pm.getApplicationIcon(currentPackageName)
    }
}

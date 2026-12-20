package com.SplashScreenAdvanced.xposedmodule.hook.utils

import android.graphics.Bitmap
import android.graphics.drawable.Drawable
import java.lang.reflect.Constructor
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap

/**
 * 面向 Android 12–17 与各 OEM（HyperOS 4 / ColorOS 17 / OneUI / AOSP）的
 * `SplashscreenContentDrawer` 图标链路类解析与尺寸读取。
 *
 * 背景：
 * 1. Android 16 QPR2 / Android 17 将 `BaseIconFactory` 重写为 Kotlin，删除了
 *    `normalizeAndWrapToAdaptiveIcon`，`createScaledBitmap` 改为直接走
 *    `createBadgedIconBitmap` → `wrapToAdaptiveIcon(Color.WHITE, LEGACY_ICON_SCALE)`，
 *    R8 构建下还会进一步将 `createScaledBitmap` / `wrapToAdaptiveIcon` 内联进 `createBadgedIconBitmap`。
 * 2. HyperOS 4 将 WMShell 侧的 `iconloaderlib` 重打包至 `com.android.miui.launcher3x.icons.*`，
 *    而 SystemUI 自身仍保留被 R8 裁空/不服务于启动画面的 `com.android.launcher3.icons.*`，
 *    直接 `Class.forName("com.android.launcher3.icons.*")` 会被错误类遮蔽。
 *
 * 因此优先沿 `SplashscreenContentDrawer` / `SplashViewBuilder` 的真实类型图解析：
 * - `ShapeIconFactory.superclass` → 宿主启动画面实际实例化的 `BaseIconFactory`
 * - `SplashscreenContentDrawer` 构造参数 / `HighResIconProvider` 字段 → 实际的 `IconProvider`
 */
internal object SplashIconFactoryResolver {

    const val AOSP_BASE_ICON_FACTORY = "com.android.launcher3.icons.BaseIconFactory"
    const val MIUI_BASE_ICON_FACTORY = "com.android.miui.launcher3x.icons.BaseIconFactory"
    const val AOSP_ICON_PROVIDER = "com.android.launcher3.icons.IconProvider"
    const val MIUI_ICON_PROVIDER = "com.android.miui.launcher3x.icons.IconProvider"

    private val BASE_ICON_FACTORY_METHODS = setOf(
        "createScaledBitmap",
        "createBadgedIconBitmap",
        "wrapToAdaptiveIcon",
        "normalizeAndWrapToAdaptiveIcon",
        "createIconBitmap",
    )

    /** 检查类自身声明的方法中是否包含任意 `BaseIconFactory` 关键图标方法 */
    internal fun declaresBaseIconFactoryMethod(
        clazz: Class<*>,
        drawableType: Class<*> = Drawable::class.java,
    ): Boolean {
        val methods = runCatching { clazz.declaredMethods }.getOrNull() ?: return false
        return methods.any { m ->
            !Modifier.isStatic(m.modifiers) &&
                m.name in BASE_ICON_FACTORY_METHODS &&
                m.parameterTypes.any { p -> p == drawableType || drawableType.isAssignableFrom(p) }
        }
    }

    /** 检查类或其父类（不含 Object）是否存在 `BaseIconFactory` 关键图标方法 */
    fun hasBaseIconFactoryMethod(
        clazz: Class<*>?,
        drawableType: Class<*> = Drawable::class.java,
    ): Boolean {
        var cur = clazz
        while (cur != null && cur != Any::class.java) {
            if (declaresBaseIconFactoryMethod(cur, drawableType)) return true
            cur = cur.superclass
        }
        return false
    }

    /** 检查类或其父类（不含 Object）是否存在返回 Drawable 的 `getIcon(...)` 方法 */
    fun hasGetIconMethod(
        clazz: Class<*>?,
        drawableType: Class<*> = Drawable::class.java,
    ): Boolean {
        var cur = clazz
        while (cur != null && cur != Any::class.java) {
            val methods = runCatching { cur.declaredMethods }.getOrNull()
            if (methods != null && methods.any { m ->
                    !Modifier.isStatic(m.modifiers) &&
                        m.name == "getIcon" &&
                        m.parameterCount in 1..3 &&
                        (m.returnType == drawableType || drawableType.isAssignableFrom(m.returnType))
                }
            ) {
                return true
            }
            cur = cur.superclass
        }
        return false
    }

    /** 从 `SplashscreenContentDrawer` 字段/内部类解析 `HighResIconProvider` */
    fun resolveHighResIconProvider(
        drawerClass: Class<*>?,
        classLoader: ClassLoader,
        drawableType: Class<*> = Drawable::class.java,
    ): Class<*>? {
        if (drawerClass != null) {
            val fields = runCatching { drawerClass.declaredFields }.getOrNull().orEmpty()
            fields.firstOrNull { field ->
                val type = field.type
                !type.isPrimitive &&
                    type != drawerClass &&
                    hasGetIconMethod(type, drawableType) &&
                    (type.simpleName.contains("HighResIconProvider") || type.enclosingClass == drawerClass)
            }?.let { return it.type }

            val nested = runCatching { drawerClass.declaredClasses }.getOrNull().orEmpty()
            nested.firstOrNull { cls ->
                cls.simpleName.contains("HighResIconProvider") && hasGetIconMethod(cls, drawableType)
            }?.let { return it }
            nested.firstOrNull { cls -> hasGetIconMethod(cls, drawableType) }?.let { return it }

            "${drawerClass.name}\$HighResIconProvider"
                .toClassOrNull(loader = classLoader)
                ?.takeIf { hasGetIconMethod(it, drawableType) }
                ?.let { return it }
        }

        return $$"com.android.wm.shell.startingsurface.SplashscreenContentDrawer$HighResIconProvider"
            .toClassOrNull(loader = classLoader)
            ?.takeIf { hasGetIconMethod(it, drawableType) }
    }

    /**
     * 解析 `SplashscreenContentDrawer` 实际使用的 `IconProvider` 类。
     *
     * 优先从构造器参数与 `HighResIconProvider` 字段沿引用图获取，彻底规避
     * HyperOS 4 上 SystemUI 空壳 `com.android.launcher3.icons.IconProvider` 对
     * WMShell `com.android.miui.launcher3x.icons.IconProvider` 的遮蔽。
     */
    fun resolveIconProvider(
        drawerClass: Class<*>?,
        highResIconProviderClass: Class<*>?,
        classLoader: ClassLoader,
        isHyperOS: Boolean,
        dexFallback: () -> Class<*>? = { null },
        drawableType: Class<*> = Drawable::class.java,
    ): Class<*>? {
        if (drawerClass != null) {
            val ctorParamTypes = runCatching { drawerClass.declaredConstructors }
                .getOrNull()
                .orEmpty()
                .flatMap { it.parameterTypes.asList() }
                .filter { !it.isPrimitive && it != drawerClass && hasGetIconMethod(it, drawableType) }
            ctorParamTypes.firstOrNull { it.simpleName.contains("IconProvider") }?.let { return it }
            ctorParamTypes.firstOrNull()?.let { return it }
        }

        if (highResIconProviderClass != null) {
            val fieldTypes = runCatching { highResIconProviderClass.declaredFields }
                .getOrNull()
                .orEmpty()
                .map { it.type }
                .filter { !it.isPrimitive && it != highResIconProviderClass && hasGetIconMethod(it, drawableType) }
            fieldTypes.firstOrNull { it.simpleName.contains("IconProvider") }?.let { return it }
            fieldTypes.firstOrNull()?.let { return it }
        }

        val candidates = if (isHyperOS) {
            listOf(MIUI_ICON_PROVIDER, AOSP_ICON_PROVIDER)
        } else {
            listOf(AOSP_ICON_PROVIDER, MIUI_ICON_PROVIDER)
        }
        for (name in candidates) {
            name.toClassOrNull(loader = classLoader)
                ?.takeIf { hasGetIconMethod(it, drawableType) }
                ?.let { return it }
        }

        return dexFallback()?.takeIf { hasGetIconMethod(it, drawableType) }
    }

    /**
     * 解析启动画面实际使用的 `BaseIconFactory` 类。
     *
     * 顺序：
     * 1. `StartingWindowViewBuilder` / `SplashViewBuilder` / `SplashscreenContentDrawer` 内部类
     *    (`ShapeIconFactory`) 的继承链中最高一层声明 `BaseIconFactory` 方法的父类；
     * 2. 与已解析 `IconProvider` 同包的 `BaseIconFactory`（如 `com.android.miui.launcher3x.icons.BaseIconFactory`）；
     * 3. 候选包名直查（带方法校验，拒绝空壳/无关类）；
     * 4. `DexMeguviz` 静态扫描回退。
     */
    fun resolveBaseIconFactory(
        builderClass: Class<*>?,
        drawerClass: Class<*>?,
        iconProviderClass: Class<*>?,
        classLoader: ClassLoader,
        isHyperOS: Boolean,
        dexFallback: () -> Class<*>? = { null },
        drawableType: Class<*> = Drawable::class.java,
    ): Class<*>? {
        for (container in listOfNotNull(builderClass, drawerClass)) {
            val nestedClasses = runCatching { container.declaredClasses }.getOrNull().orEmpty()
            val prioritized = nestedClasses.sortedByDescending { it.simpleName.contains("IconFactory") }
            for (nested in prioritized) {
                val base = highestDeclaringFactorySuperclass(nested, drawableType)
                if (base != null) return base
            }
        }

        val providerPkg = iconProviderClass?.name?.substringBeforeLast('.', "")
        if (!providerPkg.isNullOrEmpty()) {
            "$providerPkg.BaseIconFactory"
                .toClassOrNull(loader = classLoader)
                ?.takeIf { hasBaseIconFactoryMethod(it, drawableType) }
                ?.let { return it }
        }

        val candidates = if (isHyperOS) {
            listOf(MIUI_BASE_ICON_FACTORY, AOSP_BASE_ICON_FACTORY)
        } else {
            listOf(AOSP_BASE_ICON_FACTORY, MIUI_BASE_ICON_FACTORY)
        }
        for (name in candidates) {
            name.toClassOrNull(loader = classLoader)
                ?.takeIf { hasBaseIconFactoryMethod(it, drawableType) }
                ?.let { return it }
        }

        return dexFallback()?.takeIf { hasBaseIconFactoryMethod(it, drawableType) }
    }

    private fun highestDeclaringFactorySuperclass(
        nested: Class<*>,
        drawableType: Class<*>,
    ): Class<*>? {
        var cur: Class<*>? = runCatching { nested.superclass }.getOrNull()
        var highest: Class<*>? = null
        while (cur != null && cur != Any::class.java) {
            if (declaresBaseIconFactoryMethod(cur, drawableType)) {
                highest = cur
            }
            cur = cur.superclass
        }
        return highest
    }

    /**
     * 读取 `BaseIconFactory` 实例上的目标位图尺寸：
     * - Android 16 QPR2 / Android 17 Kotlin 版：`iconBitmapSize`
     * - Android 12–16 QPR1 Java 版：`mIconBitmapSize`
     * - 缺失或非正数时回退到 [fallbackSize]
     */
    fun resolveIconBitmapSize(factory: Any?, fallbackSize: Int): Int {
        if (factory != null) {
            ReflectCache.getField<Int>(factory, "iconBitmapSize")?.takeIf { it > 0 }?.let { return it }
            ReflectCache.getField<Int>(factory, "mIconBitmapSize")?.takeIf { it > 0 }?.let { return it }
        }
        return fallbackSize.coerceAtLeast(1)
    }
}

/**
 * 兼容 Android 12–17（含 Kotlin `data class BitmapInfo` 与 R8 裁减构造器）的 `BitmapInfo` 构造器，
 * 以及构造失败时用于关闭 `IconOptions.wrapNonAdaptiveIcon` / 缩放 / 阴影的降级助手。
 */
internal object SplashBitmapInfoFactory {

    private class CachedCreator(val creator: ((Any) -> Any?)?)

    private val creatorCache = ConcurrentHashMap<Class<*>, CachedCreator>()

    fun clear() {
        creatorCache.clear()
    }

    fun create(bitmapInfoClass: Class<*>, bitmap: Bitmap): Any? =
        createWithIcon(bitmapInfoClass, bitmap, Bitmap::class.java)

    internal fun createWithIcon(
        bitmapInfoClass: Class<*>,
        icon: Any,
        iconClass: Class<*>,
    ): Any? {
        creatorCache[bitmapInfoClass]?.let { cached ->
            return cached.creator?.let { fn -> runCatching { fn(icon) }.getOrNull() }
        }

        val resolved = resolveCreator(bitmapInfoClass, icon, iconClass)
        if (resolved != null) {
            creatorCache.putIfAbsent(bitmapInfoClass, CachedCreator(resolved.first))
            return resolved.second
        }
        creatorCache.putIfAbsent(bitmapInfoClass, CachedCreator(null))
        return null
    }

    private fun resolveCreator(
        bitmapInfoClass: Class<*>,
        sampleIcon: Any,
        iconClass: Class<*>,
    ): Pair<(Any) -> Any?, Any>? {
        val methods = runCatching { bitmapInfoClass.declaredMethods }.getOrNull().orEmpty()

        // 1. AOSP 16 QPR2 / 17: BitmapInfo.fromBitmap(Bitmap)
        methods.firstOrNull { m ->
            Modifier.isStatic(m.modifiers) &&
                m.name == "fromBitmap" &&
                m.parameterCount == 1 &&
                m.parameterTypes[0] == iconClass &&
                bitmapInfoClass.isAssignableFrom(m.returnType)
        }?.let { m ->
            m.makeAccessible()
            val fn: (Any) -> Any? = { bmp -> m.invoke(null, bmp) }
            tryCreate(fn, sampleIcon, bitmapInfoClass)?.let { return fn to it }
        }

        // 2. AOSP 12–15: BitmapInfo.of(Bitmap, int)
        methods.firstOrNull { m ->
            Modifier.isStatic(m.modifiers) &&
                m.name == "of" &&
                m.parameterCount == 2 &&
                m.parameterTypes[0] == iconClass &&
                m.parameterTypes[1] == Int::class.javaPrimitiveType &&
                bitmapInfoClass.isAssignableFrom(m.returnType)
        }?.let { m ->
            m.makeAccessible()
            val fn: (Any) -> Any? = { bmp -> m.invoke(null, bmp, 0) }
            tryCreate(fn, sampleIcon, bitmapInfoClass)?.let { return fn to it }
        }

        // 3. AOSP 12–15 构造器: BitmapInfo(Bitmap, int)
        val ctors = runCatching { bitmapInfoClass.declaredConstructors }.getOrNull().orEmpty()
        ctors.firstOrNull { c ->
            c.parameterCount == 2 &&
                c.parameterTypes[0] == iconClass &&
                c.parameterTypes[1] == Int::class.javaPrimitiveType
        }?.let { c ->
            c.makeAccessible()
            val fn: (Any) -> Any? = { bmp -> c.newInstance(bmp, 0) }
            tryCreate(fn, sampleIcon, bitmapInfoClass)?.let { return fn to it }
        }

        // 4. Kotlin data class BitmapInfo（含 R8 删减默认工厂方法与字段后的主构造器）
        val template = readTemplateInstance(bitmapInfoClass)
        val templateFields = collectTemplateFieldValues(bitmapInfoClass, template)

        val candidates = ctors
            .filter { c ->
                c.parameterCount >= 1 &&
                    c.parameterTypes[0] == iconClass &&
                    c.parameterTypes.last().name != "kotlin.jvm.internal.DefaultConstructorMarker"
            }
            .sortedWith(compareBy<Constructor<*>>({ it.isSynthetic }, { it.parameterCount }))

        for (ctor in candidates) {
            ctor.makeAccessible()
            val paramTypes = ctor.parameterTypes
            val defaults = Array<Any?>(paramTypes.size) { idx ->
                if (idx == 0) null
                else resolveDefaultArg(paramTypes[idx], bitmapInfoClass, templateFields)
            }
            val fn: (Any) -> Any? = { bmp ->
                val callArgs = defaults.copyOf()
                callArgs[0] = bmp
                ctor.newInstance(*callArgs)
            }
            tryCreate(fn, sampleIcon, bitmapInfoClass)?.let { return fn to it }
        }

        return null
    }

    private fun tryCreate(
        creator: (Any) -> Any?,
        sampleIcon: Any,
        bitmapInfoClass: Class<*>,
    ): Any? {
        val created = runCatching { creator(sampleIcon) }.getOrNull() ?: return null
        if (!bitmapInfoClass.isInstance(created)) return null
        val iconField = ReflectCache.getField<Any>(created, "icon")
        if (iconField != null && iconField !== sampleIcon) return null
        return created
    }

    private fun readTemplateInstance(bitmapInfoClass: Class<*>): Any? {
        val fields = runCatching { bitmapInfoClass.declaredFields }.getOrNull().orEmpty()
        val lowRes = fields.firstOrNull { Modifier.isStatic(it.modifiers) && it.name == "LOW_RES_INFO" }
            ?: fields.firstOrNull { Modifier.isStatic(it.modifiers) && bitmapInfoClass.isAssignableFrom(it.type) }
            ?: return null
        return runCatching { lowRes.makeAccessible().get(null) }.getOrNull()
    }

    private fun collectTemplateFieldValues(
        bitmapInfoClass: Class<*>,
        template: Any?,
    ): List<Pair<Class<*>, Any>> {
        if (template == null) return emptyList()
        val fields = runCatching { bitmapInfoClass.declaredFields }.getOrNull().orEmpty()
        return buildList {
            for (field in fields) {
                if (Modifier.isStatic(field.modifiers)) continue
                val value = runCatching { field.makeAccessible().get(template) }.getOrNull() ?: continue
                add(field.type to value)
            }
        }
    }

    private fun resolveDefaultArg(
        paramType: Class<*>,
        bitmapInfoClass: Class<*>,
        templateFields: List<Pair<Class<*>, Any>>,
    ): Any? = when (paramType) {
        Int::class.javaPrimitiveType, Int::class.javaObjectType -> 0
        Boolean::class.javaPrimitiveType, Boolean::class.javaObjectType -> false
        Float::class.javaPrimitiveType, Float::class.javaObjectType -> 0f
        Long::class.javaPrimitiveType, Long::class.javaObjectType -> 0L
        Double::class.javaPrimitiveType, Double::class.javaObjectType -> 0.0
        Short::class.javaPrimitiveType, Short::class.javaObjectType -> 0.toShort()
        Byte::class.javaPrimitiveType, Byte::class.javaObjectType -> 0.toByte()
        bitmapInfoClass -> null
        else -> {
            templateFields.firstOrNull { (fieldType, _) ->
                paramType.isAssignableFrom(fieldType)
            }?.second ?: readSingletonField(paramType)
        }
    }

    private fun readSingletonField(type: Class<*>): Any? {
        val fields = runCatching { type.declaredFields }.getOrNull().orEmpty()
        for (name in listOf("EMPTY", "INSTANCE")) {
            val field = fields.firstOrNull { Modifier.isStatic(it.modifiers) && it.name == name }
            if (field != null) {
                val value = runCatching { field.makeAccessible().get(null) }.getOrNull()
                if (value != null && type.isInstance(value)) return value
            }
        }
        return null
    }

    /**
     * 兜底策略：若某 OEM 的 `BitmapInfo` 无法直接实例化，则尝试直接覆写 `IconOptions`
     * 上的包装/缩放/阴影开关，让宿主原路径按无白边、1:1 原尺寸绘制。
     */
    fun disableLegacyWrappingOnIconOptions(options: Any?): Boolean {
        if (options == null) return false
        ReflectCache.setField(options, "wrapNonAdaptiveIcon", false)
        ReflectCache.setField(options, "iconScale", 1f)
        ReflectCache.setField(options, "addShadows", false)
        return ReflectCache.getField<Boolean>(options, "wrapNonAdaptiveIcon") == false
    }
}

/**
 * `SplashViewBuilder.createIconDrawable(Drawable, boolean legacy, boolean loadInDetail)`
 * 入口的参数调度策略（纯逻辑，供单元测试全分支覆盖）。
 */
internal object SplashLegacyIconPolicy {

    enum class CreateIconAction {
        /** 宿主误判背景为简单色而仅传 AdaptiveIconDrawable 前景层：换回完整图标并恢复 mFinalIconSize */
        SWAP_BACK_FULL_ADAPTIVE,

        /** 宿主走了 !processAdaptiveIcon -> ShapeIconFactory(legacy=true)：还原上游干净图标，避免白边/缩小与二次栅格化 */
        RESTORE_UPSTREAM_LEGACY,

        /** 上游尚未处理（自定义 splash 图标或上游 hook 未触发）：走 processIconDrawable 兜底 */
        FALLBACK_PROCESS,

        /** 无需额外改写 */
        KEEP_AS_IS,
    }

    fun decideCreateIconAction(
        isLegacy: Boolean,
        iconProcessed: Boolean,
        hasPassedIcon: Boolean,
        hasCurrentIcon: Boolean,
        foregroundOnlyPref: Boolean,
        passedIsCurrentAdaptiveForeground: Boolean,
    ): CreateIconAction = when {
        !isLegacy && !foregroundOnlyPref && passedIsCurrentAdaptiveForeground ->
            CreateIconAction.SWAP_BACK_FULL_ADAPTIVE

        isLegacy && iconProcessed && hasCurrentIcon ->
            CreateIconAction.RESTORE_UPSTREAM_LEGACY

        !iconProcessed && hasPassedIcon ->
            CreateIconAction.FALLBACK_PROCESS

        else ->
            CreateIconAction.KEEP_AS_IS
    }

    /**
     * 当应用自带 `mSplashScreenIcon`（`legacy == false`）被模块替换为隐藏/非自适应非动画图标时，
     * 需切为 `legacy = true`：
     * - 防止 `SplashscreenIconDrawableFactory.makeIconDrawable` 套 `AdaptiveForegroundDrawable`
     *   将整张图标额外放大 1.5x 裁切边缘；
     * - 防止宿主为隐藏图标或已替换图标继续绘制 `MaskBackgroundDrawable(mIconBgColor)` 圆形/方圆底板。
     */
    fun shouldForceLegacyAfterCustomSplashReplace(
        wasLegacy: Boolean,
        iconReplaced: Boolean,
        isHidden: Boolean,
        resultIsAdaptive: Boolean,
        resultIsAnimatable: Boolean,
    ): Boolean {
        if (wasLegacy) return false
        if (isHidden) return true
        return iconReplaced && !resultIsAdaptive && !resultIsAnimatable
    }
}

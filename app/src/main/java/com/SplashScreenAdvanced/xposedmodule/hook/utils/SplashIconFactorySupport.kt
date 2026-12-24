package com.SplashScreenAdvanced.xposedmodule.hook.utils

import android.graphics.Bitmap
import android.graphics.drawable.Drawable
import java.lang.reflect.Constructor
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap

/** 面向 Android 12–18 与各 OEM 的 `SplashscreenContentDrawer` 图标链路类解析与尺寸读取。 */
internal object SplashIconFactoryResolver {

    const val AOSP_BASE_ICON_FACTORY = "com.android.launcher3.icons.BaseIconFactory"
    const val MIUI_BASE_ICON_FACTORY = "com.android.miui.launcher3x.icons.BaseIconFactory"
    const val AOSP_ICON_PROVIDER = "com.android.launcher3.icons.IconProvider"
    const val MIUI_ICON_PROVIDER = "com.android.miui.launcher3x.icons.IconProvider"

    private val BASE_ICON_FACTORY_METHODS = setOf(
        "createScaledBitmap", "createBadgedIconBitmap", "wrapToAdaptiveIcon",
        "normalizeAndWrapToAdaptiveIcon", "createIconBitmap",
    )

    internal fun declaresBaseIconFactoryMethod(clazz: Class<*>, drawableType: Class<*> = Drawable::class.java): Boolean =
        runCatching { clazz.declaredMethods }.getOrNull().orEmpty().any { m ->
            !Modifier.isStatic(m.modifiers) && m.name in BASE_ICON_FACTORY_METHODS &&
                m.parameterTypes.any { it == drawableType || drawableType.isAssignableFrom(it) }
        }

    private fun walkHierarchy(clazz: Class<*>?, predicate: (Class<*>) -> Boolean): Boolean {
        var cur = clazz
        while (cur != null && cur != Any::class.java) {
            if (predicate(cur)) return true
            cur = cur.superclass
        }
        return false
    }

    fun hasBaseIconFactoryMethod(clazz: Class<*>?, drawableType: Class<*> = Drawable::class.java): Boolean =
        walkHierarchy(clazz) { declaresBaseIconFactoryMethod(it, drawableType) }

    fun hasGetIconMethod(clazz: Class<*>?, drawableType: Class<*> = Drawable::class.java): Boolean =
        walkHierarchy(clazz) { cur ->
            runCatching { cur.declaredMethods }.getOrNull().orEmpty().any { m ->
                !Modifier.isStatic(m.modifiers) && m.name == "getIcon" && m.parameterCount in 1..3 &&
                    (m.returnType == drawableType || drawableType.isAssignableFrom(m.returnType))
            }
        }

    fun resolveHighResIconProvider(
        drawerClass: Class<*>?,
        classLoader: ClassLoader,
        drawableType: Class<*> = Drawable::class.java,
    ): Class<*>? {
        if (drawerClass != null) {
            runCatching { drawerClass.declaredFields }.getOrNull().orEmpty().firstOrNull { f ->
                val t = f.type
                !t.isPrimitive && t != drawerClass && hasGetIconMethod(t, drawableType) &&
                    (t.simpleName.contains("HighResIconProvider") || t.enclosingClass == drawerClass)
            }?.let { return it.type }

            val nested = runCatching { drawerClass.declaredClasses }.getOrNull().orEmpty()
            nested.firstOrNull { it.simpleName.contains("HighResIconProvider") && hasGetIconMethod(it, drawableType) }?.let { return it }
            nested.firstOrNull { hasGetIconMethod(it, drawableType) }?.let { return it }
            "${drawerClass.name}\$HighResIconProvider".toClassOrNull(classLoader)?.takeIf { hasGetIconMethod(it, drawableType) }?.let { return it }
        }
        return $$"com.android.wm.shell.startingsurface.SplashscreenContentDrawer$HighResIconProvider"
            .toClassOrNull(classLoader)?.takeIf { hasGetIconMethod(it, drawableType) }
    }

    fun resolveIconProvider(
        drawerClass: Class<*>?,
        highResIconProviderClass: Class<*>?,
        classLoader: ClassLoader,
        isHyperOS: Boolean,
        dexFallback: () -> Class<*>? = { null },
        drawableType: Class<*> = Drawable::class.java,
    ): Class<*>? {
        fun pickProvider(types: List<Class<*>>, excluded: Class<*>): Class<*>? {
            val matched = types.filter { !it.isPrimitive && it != excluded && hasGetIconMethod(it, drawableType) }
            return matched.firstOrNull { it.simpleName.contains("IconProvider") } ?: matched.firstOrNull()
        }
        drawerClass?.let { d ->
            pickProvider(runCatching { d.declaredConstructors }.getOrNull().orEmpty().flatMap { it.parameterTypes.asList() }, d)?.let { return it }
        }
        highResIconProviderClass?.let { h ->
            pickProvider(runCatching { h.declaredFields }.getOrNull().orEmpty().map { it.type }, h)?.let { return it }
        }
        val names = if (isHyperOS) listOf(MIUI_ICON_PROVIDER, AOSP_ICON_PROVIDER) else listOf(AOSP_ICON_PROVIDER, MIUI_ICON_PROVIDER)
        names.firstNotNullOfOrNull { it.toClassOrNull(classLoader)?.takeIf { c -> hasGetIconMethod(c, drawableType) } }?.let { return it }
        return dexFallback()?.takeIf { hasGetIconMethod(it, drawableType) }
    }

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
            val nested = runCatching { container.declaredClasses }.getOrNull().orEmpty()
                .sortedByDescending { it.simpleName.contains("IconFactory") }
            nested.firstNotNullOfOrNull { highestDeclaringFactorySuperclass(it, drawableType) }?.let { return it }
        }
        iconProviderClass?.name?.substringBeforeLast('.', "")?.takeIf { it.isNotEmpty() }?.let { pkg ->
            "$pkg.BaseIconFactory".toClassOrNull(classLoader)?.takeIf { hasBaseIconFactoryMethod(it, drawableType) }?.let { return it }
        }
        val names = if (isHyperOS) listOf(MIUI_BASE_ICON_FACTORY, AOSP_BASE_ICON_FACTORY) else listOf(AOSP_BASE_ICON_FACTORY, MIUI_BASE_ICON_FACTORY)
        names.firstNotNullOfOrNull { it.toClassOrNull(classLoader)?.takeIf { c -> hasBaseIconFactoryMethod(c, drawableType) } }?.let { return it }
        return dexFallback()?.takeIf { hasBaseIconFactoryMethod(it, drawableType) }
    }

    private fun highestDeclaringFactorySuperclass(nested: Class<*>, drawableType: Class<*>): Class<*>? {
        var cur: Class<*>? = runCatching { nested.superclass }.getOrNull()
        var highest: Class<*>? = null
        while (cur != null && cur != Any::class.java) {
            if (declaresBaseIconFactoryMethod(cur, drawableType)) highest = cur
            cur = cur.superclass
        }
        return highest
    }

    fun resolveIconBitmapSize(factory: Any?, fallbackSize: Int): Int {
        if (factory != null) {
            ReflectCache.getField<Int>(factory, "iconBitmapSize")?.takeIf { it > 0 }?.let { return it }
            ReflectCache.getField<Int>(factory, "mIconBitmapSize")?.takeIf { it > 0 }?.let { return it }
        }
        return fallbackSize.coerceAtLeast(1)
    }
}

/** 兼容 Android 12–18 的 `BitmapInfo` 构造器与 `IconOptions` 降级助手。 */
internal object SplashBitmapInfoFactory {

    private class CachedCreator(val creator: ((Any) -> Any?)?)
    private val creatorCache = ConcurrentHashMap<Class<*>, CachedCreator>()

    fun clear() = creatorCache.clear()

    fun create(bitmapInfoClass: Class<*>, bitmap: Bitmap): Any? =
        createWithIcon(bitmapInfoClass, bitmap, Bitmap::class.java)

    internal fun createWithIcon(bitmapInfoClass: Class<*>, icon: Any, iconClass: Class<*>): Any? {
        creatorCache[bitmapInfoClass]?.let { c -> return c.creator?.let { fn -> runCatching { fn(icon) }.getOrNull() } }
        val resolved = resolveCreator(bitmapInfoClass, icon, iconClass)
        creatorCache.putIfAbsent(bitmapInfoClass, CachedCreator(resolved?.first))
        return resolved?.second
    }

    private fun resolveCreator(cls: Class<*>, sampleIcon: Any, iconClass: Class<*>): Pair<(Any) -> Any?, Any>? {
        val methods = runCatching { cls.declaredMethods }.getOrNull().orEmpty()
        fun tryFn(fn: (Any) -> Any?): Pair<(Any) -> Any?, Any>? {
            val created = runCatching { fn(sampleIcon) }.getOrNull() ?: return null
            if (!cls.isInstance(created)) return null
            val iconField = ReflectCache.getField<Any>(created, "icon")
            val iconBound = iconField === sampleIcon || (iconField == null && hasFieldWithIdentity(created, sampleIcon))
            return if (iconBound) fn to created else null
        }

        // 1. AOSP 16 QPR2 / 17+: BitmapInfo.fromBitmap(Bitmap)
        methods.firstOrNull {
            Modifier.isStatic(it.modifiers) && it.name == "fromBitmap" && it.parameterCount == 1 &&
                it.parameterTypes[0] == iconClass && cls.isAssignableFrom(it.returnType)
        }?.let { m -> m.makeAccessible(); tryFn { m.invoke(null, it) }?.let { return it } }

        // 2. AOSP 12–15: BitmapInfo.of(Bitmap, int)
        methods.firstOrNull {
            Modifier.isStatic(it.modifiers) && it.name == "of" && it.parameterCount == 2 &&
                it.parameterTypes[0] == iconClass && it.parameterTypes[1] == Int::class.javaPrimitiveType &&
                cls.isAssignableFrom(it.returnType)
        }?.let { m -> m.makeAccessible(); tryFn { m.invoke(null, it, 0) }?.let { return it } }

        // 3. AOSP 12–15 构造器: BitmapInfo(Bitmap, int)
        val ctors = runCatching { cls.declaredConstructors }.getOrNull().orEmpty()
        ctors.firstOrNull {
            it.parameterCount == 2 && it.parameterTypes[0] == iconClass && it.parameterTypes[1] == Int::class.javaPrimitiveType
        }?.let { c -> c.makeAccessible(); tryFn { c.newInstance(it, 0) }?.let { return it } }

        // 4. Kotlin data class BitmapInfo（含 R8 裁减构造器）
        val templateFields = readTemplateFieldValues(cls)
        val candidates = ctors.filter {
            it.parameterCount >= 1 && it.parameterTypes[0] == iconClass &&
                it.parameterTypes.last().name != "kotlin.jvm.internal.DefaultConstructorMarker"
        }.sortedWith(compareBy<Constructor<*>>({ it.isSynthetic }, { it.parameterCount }))

        for (ctor in candidates) {
            ctor.makeAccessible()
            val types = ctor.parameterTypes
            val defaults = Array<Any?>(types.size) { idx -> if (idx == 0) null else defaultArg(types[idx], cls, templateFields) }
            tryFn { bmp -> ctor.newInstance(*defaults.copyOf().also { it[0] = bmp }) }?.let { return it }
        }
        return null
    }

    private fun readTemplateFieldValues(cls: Class<*>): List<Pair<Class<*>, Any>> {
        val fields = runCatching { cls.declaredFields }.getOrNull().orEmpty()
        val templateField = fields.firstOrNull { Modifier.isStatic(it.modifiers) && it.name == "LOW_RES_INFO" }
            ?: fields.firstOrNull { Modifier.isStatic(it.modifiers) && cls.isAssignableFrom(it.type) } ?: return emptyList()
        val template = runCatching { templateField.makeAccessible().get(null) }.getOrNull() ?: return emptyList()
        return fields.filterNot { Modifier.isStatic(it.modifiers) }.mapNotNull { f ->
            runCatching { f.makeAccessible().get(template) }.getOrNull()?.let { f.type to it }
        }
    }

    private fun defaultArg(type: Class<*>, cls: Class<*>, templateFields: List<Pair<Class<*>, Any>>): Any? = when (type) {
        Int::class.javaPrimitiveType, Int::class.javaObjectType -> 0
        Boolean::class.javaPrimitiveType, Boolean::class.javaObjectType -> false
        Float::class.javaPrimitiveType, Float::class.javaObjectType -> 0f
        Long::class.javaPrimitiveType, Long::class.javaObjectType -> 0L
        Double::class.javaPrimitiveType, Double::class.javaObjectType -> 0.0
        Short::class.javaPrimitiveType, Short::class.javaObjectType -> 0.toShort()
        Byte::class.javaPrimitiveType, Byte::class.javaObjectType -> 0.toByte()
        cls -> null
        else -> templateFields.firstOrNull { type.isAssignableFrom(it.first) }?.second ?: readSingletonField(type)
    }

    private fun readSingletonField(type: Class<*>): Any? {
        val fields = runCatching { type.declaredFields }.getOrNull().orEmpty()
        return listOf("EMPTY", "INSTANCE").firstNotNullOfOrNull { name ->
            fields.firstOrNull { Modifier.isStatic(it.modifiers) && it.name == name }
                ?.let { runCatching { it.makeAccessible().get(null) }.getOrNull() }
                ?.takeIf { type.isInstance(it) }
        }
    }

    private fun hasFieldWithIdentity(obj: Any, target: Any): Boolean {
        var cur: Class<*>? = obj.javaClass
        while (cur != null && cur != Any::class.java) {
            val fields = runCatching { cur.declaredFields }.getOrNull().orEmpty()
            for (f in fields) {
                if (Modifier.isStatic(f.modifiers)) continue
                val value = runCatching { f.makeAccessible().get(obj) }.getOrNull()
                if (value === target) return true
            }
            cur = cur.superclass
        }
        return false
    }

    fun disableLegacyWrappingOnIconOptions(options: Any?): Boolean {
        if (options == null) return false
        ReflectCache.setField(options, "wrapNonAdaptiveIcon", false)
        ReflectCache.setField(options, "iconScale", 1f)
        ReflectCache.setField(options, "addShadows", false)
        return ReflectCache.getField<Boolean>(options, "wrapNonAdaptiveIcon") == false
    }
}

/** `SplashViewBuilder.createIconDrawable` 参数调度策略。 */
internal object SplashLegacyIconPolicy {

    enum class CreateIconAction { SWAP_BACK_FULL_ADAPTIVE, RESTORE_UPSTREAM_LEGACY, FALLBACK_PROCESS, KEEP_AS_IS }

    fun decideCreateIconAction(
        isLegacy: Boolean,
        iconProcessed: Boolean,
        hasPassedIcon: Boolean,
        hasCurrentIcon: Boolean,
        foregroundOnlyPref: Boolean,
        passedIsCurrentAdaptiveForeground: Boolean,
    ): CreateIconAction = when {
        !isLegacy && !foregroundOnlyPref && passedIsCurrentAdaptiveForeground -> CreateIconAction.SWAP_BACK_FULL_ADAPTIVE
        isLegacy && iconProcessed && hasCurrentIcon -> CreateIconAction.RESTORE_UPSTREAM_LEGACY
        !iconProcessed && hasPassedIcon -> CreateIconAction.FALLBACK_PROCESS
        else -> CreateIconAction.KEEP_AS_IS
    }

    fun shouldForceLegacyAfterCustomSplashReplace(
        wasLegacy: Boolean,
        iconReplaced: Boolean,
        isHidden: Boolean,
        resultIsAdaptive: Boolean,
        resultIsAnimatable: Boolean,
    ): Boolean = !wasLegacy && (isHidden || (iconReplaced && !resultIsAdaptive && !resultIsAnimatable))
}

package com.SplashScreenAdvanced.xposedmodule.hook

import com.SplashScreenAdvanced.xposedmodule.hook.base.HookManager
import com.SplashScreenAdvanced.xposedmodule.hook.modern.MeguvizHookRuntime
import com.SplashScreenAdvanced.xposedmodule.hook.utils.SplashBitmapInfoFactory
import com.SplashScreenAdvanced.xposedmodule.hook.utils.SplashIconFactoryResolver
import com.SplashScreenAdvanced.xposedmodule.hook.utils.SplashLegacyIconPolicy
import com.SplashScreenAdvanced.xposedmodule.hook.utils.SplashLegacyIconPolicy.CreateIconAction
import io.github.jichuo1.meguviz.hook.testing.FakeBackend
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** 模拟非 Android 桩的图标类型，保证纯 JVM 单元测试可直接实例化并验证引用相等 */
open class FakeDrawable(val tag: String)
class FakeBitmap(val label: String)

class FakeIconShape private constructor(val name: String) {
    companion object {
        @JvmField
        val EMPTY = FakeIconShape("EMPTY")
    }
}

interface FakeDelegateFactory
object FakeSimpleDelegateFactory : FakeDelegateFactory

interface FakeBadgeProvider
object FakeDefaultBadgeProvider : FakeBadgeProvider

interface FakeThemedBitmap

/** 模拟 HyperOS 4 实机 APK 中被 R8 裁空 0 方法的 SystemUI 侧 `com.android.launcher3.icons.IconProvider` */
@Suppress("unused")
class FakeStrippedEmptyIconProvider {
    @JvmField
    var mContext: Any? = null
}

/** 模拟 HyperOS 4 WMShell 重打包后的 `com.android.miui.launcher3x.icons.IconProvider` */
@Suppress("unused", "UNUSED_PARAMETER")
class FakeMiuiIconProvider {
    fun getIcon(info: Any, iconDpi: Int): FakeDrawable = FakeDrawable("miui")
}

/** 模拟 Android 17 R8 内联后的 `BaseIconFactory`（无 normalizeAndWrapToAdaptiveIcon / createScaledBitmap，仅保留 createBadgedIconBitmap） */
@Suppress("unused", "UNUSED_PARAMETER")
open class FakeAndroid17R8BaseIconFactory(
    @JvmField val iconBitmapSize: Int,
) {
    fun createBadgedIconBitmap(icon: FakeDrawable?, options: FakeAndroid17IconOptions): FakeR8BitmapInfo {
        throw AssertionError("Original white-border wrap path must not execute when bypassed")
    }
}

/** 模拟 Android 12–16 QPR1 Java `BaseIconFactory` */
@Suppress("unused", "UNUSED_PARAMETER")
open class FakeLegacyJavaBaseIconFactory(
    @JvmField val mIconBitmapSize: Int,
) {
    fun createScaledBitmap(icon: FakeDrawable, mode: Int): FakeBitmap {
        throw AssertionError("Original createScaledBitmap must not execute when bypassed")
    }

    protected fun normalizeAndWrapToAdaptiveIcon(icon: FakeDrawable, bounds: Any?, outScale: FloatArray): FakeDrawable = icon
    protected fun createIconBitmap(icon: FakeDrawable, scale: Float, mode: Int): FakeBitmap = FakeBitmap("legacy")
}

open class FakeIntermediateIconFactory(size: Int) : FakeAndroid17R8BaseIconFactory(size)

/** 模拟 `SplashscreenContentDrawer` 与其嵌套类图（HighResIconProvider / SplashViewBuilder / ShapeIconFactory） */
@Suppress("unused", "UNUSED_PARAMETER")
class FakeSplashscreenContentDrawer(
    val context: Any,
    val provider: FakeMiuiIconProvider,
) {
    val mHighResIconProvider: HighResIconProvider = HighResIconProvider(provider)

    class HighResIconProvider(val mSharedIconProvider: FakeMiuiIconProvider) {
        fun getIcon(info: Any, currentDpi: Int, iconDpi: Int): FakeDrawable = FakeDrawable("highres")
    }

    class SplashViewBuilder {
        inner class ShapeIconFactory(size: Int) : FakeIntermediateIconFactory(size)
    }
}

class FakeLegacySplashDrawer {
    class SplashViewBuilder {
        inner class ShapeIconFactory(size: Int) : FakeLegacyJavaBaseIconFactory(size)
    }
}

/** 模拟 AOSP 16 QPR2 / 17 `BaseIconFactory$IconOptions`（含 R8 标记为 final 的字段） */
class FakeAndroid17IconOptions {
    @JvmField
    val iconScale: Float = 0.92f

    @JvmField
    val wrapNonAdaptiveIcon: Boolean = true

    @JvmField
    var addShadows: Boolean = true
}

/** 模拟 AOSP 16 QPR2 / 17 带 `fromBitmap` 工厂方法的 `BitmapInfo` */
class FakeAosp17BitmapInfo private constructor(
    @JvmField val icon: FakeBitmap,
    @JvmField val color: Int,
) {
    companion object {
        @JvmStatic
        fun fromBitmap(bitmap: FakeBitmap): FakeAosp17BitmapInfo = FakeAosp17BitmapInfo(bitmap, 0)
    }
}

/** 模拟 AOSP 12–15 带 `of(Bitmap, int)` 工厂方法的 `BitmapInfo` */
class FakeAosp15BitmapInfo(
    @JvmField val icon: FakeBitmap,
    @JvmField val color: Int,
) {
    companion object {
        @JvmStatic
        fun of(bitmap: FakeBitmap, color: Int): FakeAosp15BitmapInfo = FakeAosp15BitmapInfo(bitmap, color)
    }
}

/**
 * 精确复刻 HyperOS 4 实机 APK（`系統_UI_(17.03.260226.r).apk`）中经 R8 裁减后的 `BitmapInfo`：
 * - 无 `fromBitmap` / `of` / 2 参构造器；
 * - 仅有 7 参主构造器且对非空字段做显式非空校验；
 * - 带有静态模板字段 `LOW_RES_INFO`。
 */
class FakeR8BitmapInfo(
    @JvmField val icon: FakeBitmap,
    @JvmField val color: Int,
    @JvmField val flags: Int,
    @JvmField val defaultIconShape: FakeIconShape,
    @JvmField val themedBitmap: FakeThemedBitmap?,
    @JvmField val delegateFactory: FakeDelegateFactory,
    @JvmField val badgeProvider: FakeBadgeProvider,
) {
    init {
        requireNotNull(icon)
        requireNotNull(defaultIconShape)
        requireNotNull(delegateFactory)
        requireNotNull(badgeProvider)
    }

    companion object {
        @JvmField
        val LOW_RES_INFO = FakeR8BitmapInfo(
            icon = FakeBitmap("LOW_RES"),
            color = 0,
            flags = 0,
            defaultIconShape = FakeIconShape.EMPTY,
            themedBitmap = null,
            delegateFactory = FakeSimpleDelegateFactory,
            badgeProvider = FakeDefaultBadgeProvider,
        )
    }
}

/** 模拟连 `LOW_RES_INFO` 都被裁掉、仅剩单例字段（EMPTY/INSTANCE）的极端 R8 `BitmapInfo` */
class FakeNoTemplateR8BitmapInfo(
    @JvmField val icon: FakeBitmap,
    @JvmField val color: Int,
    @JvmField val shape: FakeIconShape,
    @JvmField val delegate: FakeSimpleDelegateFactory,
    @JvmField val badge: FakeDefaultBadgeProvider,
) {
    init {
        requireNotNull(icon)
        requireNotNull(shape)
        requireNotNull(delegate)
        requireNotNull(badge)
    }
}

class SplashIconFactoryGateTest {

    @Before
    fun setUp() {
        SplashBitmapInfoFactory.clear()
    }

    @Test
    fun resolverFindsActualBaseIconFactoryFromShapeIconFactorySuperclassChain() {
        val resolvedA17 = SplashIconFactoryResolver.resolveBaseIconFactory(
            builderClass = FakeSplashscreenContentDrawer.SplashViewBuilder::class.java,
            drawerClass = FakeSplashscreenContentDrawer::class.java,
            iconProviderClass = null,
            classLoader = javaClass.classLoader!!,
            isHyperOS = true,
            drawableType = FakeDrawable::class.java,
        )
        assertEquals(FakeAndroid17R8BaseIconFactory::class.java, resolvedA17)

        val resolvedLegacy = SplashIconFactoryResolver.resolveBaseIconFactory(
            builderClass = FakeLegacySplashDrawer.SplashViewBuilder::class.java,
            drawerClass = FakeLegacySplashDrawer::class.java,
            iconProviderClass = null,
            classLoader = javaClass.classLoader!!,
            isHyperOS = false,
            drawableType = FakeDrawable::class.java,
        )
        assertEquals(FakeLegacyJavaBaseIconFactory::class.java, resolvedLegacy)
    }

    @Test
    fun resolverFindsHighResAndActualIconProviderAndRejectsStrippedEmptyShell() {
        assertFalse(
            SplashIconFactoryResolver.hasGetIconMethod(
                FakeStrippedEmptyIconProvider::class.java,
                drawableType = FakeDrawable::class.java,
            )
        )
        assertTrue(
            SplashIconFactoryResolver.hasGetIconMethod(
                FakeMiuiIconProvider::class.java,
                drawableType = FakeDrawable::class.java,
            )
        )

        val highRes = SplashIconFactoryResolver.resolveHighResIconProvider(
            drawerClass = FakeSplashscreenContentDrawer::class.java,
            classLoader = javaClass.classLoader!!,
            drawableType = FakeDrawable::class.java,
        )
        assertEquals(FakeSplashscreenContentDrawer.HighResIconProvider::class.java, highRes)

        val provider = SplashIconFactoryResolver.resolveIconProvider(
            drawerClass = FakeSplashscreenContentDrawer::class.java,
            highResIconProviderClass = highRes,
            classLoader = javaClass.classLoader!!,
            isHyperOS = true,
            drawableType = FakeDrawable::class.java,
        )
        assertEquals(FakeMiuiIconProvider::class.java, provider)

        val rejectedFallback = SplashIconFactoryResolver.resolveIconProvider(
            drawerClass = null,
            highResIconProviderClass = null,
            classLoader = javaClass.classLoader!!,
            isHyperOS = true,
            dexFallback = { FakeStrippedEmptyIconProvider::class.java },
            drawableType = FakeDrawable::class.java,
        )
        assertNull(rejectedFallback)
    }

    @Test
    fun resolveIconBitmapSizeSupportsKotlinA17AndLegacyJavaFields() {
        val a17Factory = FakeAndroid17R8BaseIconFactory(iconBitmapSize = 480)
        assertEquals(480, SplashIconFactoryResolver.resolveIconBitmapSize(a17Factory, fallbackSize = 320))

        val legacyFactory = FakeLegacyJavaBaseIconFactory(mIconBitmapSize = 432)
        assertEquals(432, SplashIconFactoryResolver.resolveIconBitmapSize(legacyFactory, fallbackSize = 320))

        val invalidFactory = FakeAndroid17R8BaseIconFactory(iconBitmapSize = 0)
        assertEquals(320, SplashIconFactoryResolver.resolveIconBitmapSize(invalidFactory, fallbackSize = 320))
        assertEquals(320, SplashIconFactoryResolver.resolveIconBitmapSize(null, fallbackSize = 320))
    }

    @Test
    fun bitmapInfoFactoryConstructsAcrossAosp15Aosp17AndHyperOs4R8Layouts() {
        val bmp1 = FakeBitmap("app-1")
        val bmp2 = FakeBitmap("app-2")

        val info17 = SplashBitmapInfoFactory.createWithIcon(FakeAosp17BitmapInfo::class.java, bmp1, FakeBitmap::class.java) as? FakeAosp17BitmapInfo
        assertNotNull(info17)
        assertSame(bmp1, info17!!.icon)

        val info15 = SplashBitmapInfoFactory.createWithIcon(FakeAosp15BitmapInfo::class.java, bmp1, FakeBitmap::class.java) as? FakeAosp15BitmapInfo
        assertNotNull(info15)
        assertSame(bmp1, info15!!.icon)

        // R8 裁减的 7 参 Kotlin BitmapInfo（首次解析 + 二次命中缓存）
        val infoR8First = SplashBitmapInfoFactory.createWithIcon(FakeR8BitmapInfo::class.java, bmp1, FakeBitmap::class.java) as? FakeR8BitmapInfo
        assertNotNull(infoR8First)
        assertSame(bmp1, infoR8First!!.icon)
        assertSame(FakeIconShape.EMPTY, infoR8First.defaultIconShape)
        assertSame(FakeSimpleDelegateFactory, infoR8First.delegateFactory)
        assertSame(FakeDefaultBadgeProvider, infoR8First.badgeProvider)

        val infoR8Cached = SplashBitmapInfoFactory.createWithIcon(FakeR8BitmapInfo::class.java, bmp2, FakeBitmap::class.java) as? FakeR8BitmapInfo
        assertNotNull(infoR8Cached)
        assertSame(bmp2, infoR8Cached!!.icon)

        // 无 LOW_RES_INFO 模板时退化至 EMPTY/INSTANCE 单例探测
        val infoNoTemplate = SplashBitmapInfoFactory.createWithIcon(FakeNoTemplateR8BitmapInfo::class.java, bmp1, FakeBitmap::class.java) as? FakeNoTemplateR8BitmapInfo
        assertNotNull(infoNoTemplate)
        assertSame(bmp1, infoNoTemplate!!.icon)
        assertSame(FakeIconShape.EMPTY, infoNoTemplate.shape)

        SplashBitmapInfoFactory.clear()
        val infoAfterClear = SplashBitmapInfoFactory.createWithIcon(FakeR8BitmapInfo::class.java, bmp2, FakeBitmap::class.java) as? FakeR8BitmapInfo
        assertNotNull(infoAfterClear)
        assertSame(bmp2, infoAfterClear!!.icon)
    }

    @Test
    fun disableLegacyWrappingOnIconOptionsOverridesFinalKotlinFields() {
        val options = FakeAndroid17IconOptions()
        assertTrue(options.wrapNonAdaptiveIcon)
        assertEquals(0.92f, options.iconScale, 0.0001f)
        assertTrue(options.addShadows)

        val disabled = SplashBitmapInfoFactory.disableLegacyWrappingOnIconOptions(options)
        assertTrue(disabled)
        assertFalse(options.wrapNonAdaptiveIcon)
        assertEquals(1f, options.iconScale, 0.0001f)
        assertFalse(options.addShadows)
    }

    @Test
    fun createIconPolicyRestoresUpstreamLegacyAndProtectsCustomSplashIcons() {
        // 非自适应图标经 !processAdaptiveIcon -> ShapeIconFactory(legacy=true)：还原上游干净图标，避免白边与二次处理
        assertEquals(
            CreateIconAction.RESTORE_UPSTREAM_LEGACY,
            SplashLegacyIconPolicy.decideCreateIconAction(
                isLegacy = true,
                iconProcessed = true,
                hasPassedIcon = true,
                hasCurrentIcon = true,
                foregroundOnlyPref = false,
                passedIsCurrentAdaptiveForeground = false,
            ),
        )

        // AdaptiveIconDrawable 被宿主误判简单背景而仅传前景层：换回完整图标
        assertEquals(
            CreateIconAction.SWAP_BACK_FULL_ADAPTIVE,
            SplashLegacyIconPolicy.decideCreateIconAction(
                isLegacy = false,
                iconProcessed = true,
                hasPassedIcon = true,
                hasCurrentIcon = true,
                foregroundOnlyPref = false,
                passedIsCurrentAdaptiveForeground = true,
            ),
        )

        // 用户主动开启「仅显示前景层」时绝不换回完整图标
        assertEquals(
            CreateIconAction.KEEP_AS_IS,
            SplashLegacyIconPolicy.decideCreateIconAction(
                isLegacy = false,
                iconProcessed = true,
                hasPassedIcon = true,
                hasCurrentIcon = true,
                foregroundOnlyPref = true,
                passedIsCurrentAdaptiveForeground = true,
            ),
        )

        // 应用自带 mSplashScreenIcon（上游未走 getIcon）：走兜底处理
        assertEquals(
            CreateIconAction.FALLBACK_PROCESS,
            SplashLegacyIconPolicy.decideCreateIconAction(
                isLegacy = false,
                iconProcessed = false,
                hasPassedIcon = true,
                hasCurrentIcon = false,
                foregroundOnlyPref = false,
                passedIsCurrentAdaptiveForeground = false,
            ),
        )

        // 自定义 splash 图标被隐藏或替换为非自适应位图时切 legacy=true，保留原生自定义 splash 则不动
        assertTrue(
            SplashLegacyIconPolicy.shouldForceLegacyAfterCustomSplashReplace(
                wasLegacy = false,
                iconReplaced = true,
                isHidden = true,
                resultIsAdaptive = false,
                resultIsAnimatable = false,
            )
        )
        assertTrue(
            SplashLegacyIconPolicy.shouldForceLegacyAfterCustomSplashReplace(
                wasLegacy = false,
                iconReplaced = true,
                isHidden = false,
                resultIsAdaptive = false,
                resultIsAnimatable = false,
            )
        )
        assertFalse(
            SplashLegacyIconPolicy.shouldForceLegacyAfterCustomSplashReplace(
                wasLegacy = false,
                iconReplaced = false,
                isHidden = false,
                resultIsAdaptive = false,
                resultIsAnimatable = false,
            )
        )
        assertFalse(
            SplashLegacyIconPolicy.shouldForceLegacyAfterCustomSplashReplace(
                wasLegacy = false,
                iconReplaced = true,
                isHidden = false,
                resultIsAdaptive = true,
                resultIsAnimatable = false,
            )
        )
    }

    @Test
    fun hookManagerBypassesAndroid17CreateBadgedIconBitmapWithoutInvokingOriginal() {
        val backend = FakeBackend.create()
        val method = FakeAndroid17R8BaseIconFactory::class.java.getDeclaredMethod(
            "createBadgedIconBitmap",
            FakeDrawable::class.java,
            FakeAndroid17IconOptions::class.java,
        )
        backend.onTarget(method) { _, _ ->
            throw AssertionError("Original white-border method must be bypassed")
        }

        val runtime = MeguvizHookRuntime(backend)
        val cleanBitmap = FakeBitmap("unwrapped-full-size")
        val manager = HookManager(name = "gate.createBadgedIconBitmap") { method }
            .addBeforeHook({ true }) {
                result = SplashBitmapInfoFactory.createWithIcon(
                    FakeR8BitmapInfo::class.java,
                    cleanBitmap,
                    FakeBitmap::class.java,
                )
            }
        manager.startHook(runtime)

        val factory = FakeAndroid17R8BaseIconFactory(iconBitmapSize = 480)
        val returned = backend.call(method, factory, FakeDrawable("settings"), FakeAndroid17IconOptions()) as FakeR8BitmapInfo
        assertSame(cleanBitmap, returned.icon)
        assertEquals(0, backend.originalCallCount(method))

        manager.unhook()
        runtime.close()
    }
}

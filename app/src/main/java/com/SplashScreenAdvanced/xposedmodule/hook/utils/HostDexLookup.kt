package com.SplashScreenAdvanced.xposedmodule.hook.utils

import android.content.Context
import com.SplashScreenAdvanced.xposedmodule.utils.XMLog
import io.github.jichuo1.dexmeguviz.AndroidApkSources
import io.github.jichuo1.dexmeguviz.ApkFdLimits
import io.github.jichuo1.dexmeguviz.ApkMetadataPlan
import io.github.jichuo1.dexmeguviz.MethodPredicate
import io.github.jichuo1.dexmeguviz.MethodQuery
import io.github.jichuo1.dexmeguviz.MethodTextField
import io.github.jichuo1.dexmeguviz.NativeEngine
import io.github.jichuo1.dexmeguviz.QueryIntent
import io.github.jichuo1.dexmeguviz.TextOperation
import io.github.jichuo1.meguviz.hook.dex.DexRefHookBridge
import io.github.jichuo1.meguviz.ref.android.AndroidEnvironment
import java.io.File
import java.util.Properties

/**
 * 宿主类查找：先走零 JNI 的 AOSP/OEM 类名直查与持久 Stamp 缓存，仅在类名失效时通过
 * `DexMeguviz 1.2.0` (`AndroidApkSources` + `DexRefHookBridge.queryAndBindBatch`) +
 * `MeguvizRef AndroidEnvironment` 静态扫描 DEX 并写回真实类名。
 */
object HostDexLookup {
    private const val MIB = 1024L * 1024L
    private val fdLimits = ApkFdLimits(
        1024 * MIB, 512 * MIB, 512 * MIB, 512 * MIB,
        64 * MIB, 512 * MIB, 100_000, 16 * MIB, 8 * MIB,
    )

    private val lock = Any()

    @Volatile
    private var loader: ClassLoader? = null

    @Volatile
    private var codePaths: List<String> = emptyList()

    @Volatile
    private var cache: StampCache? = null

    private val openedSources = mutableListOf<AndroidApkSources.Opened>()

    @Volatile
    private var nativeUnavailable = false

    fun attach(
        classLoader: ClassLoader,
        cacheDir: File?,
        apkPath: String?,
        context: Context? = null,
    ) {
        synchronized(lock) {
            closeBridgeLocked()
            this.loader = classLoader
            val discovered = buildList {
                if (context != null) {
                    runCatching { AndroidEnvironment.capture(context).codePaths() }
                        .getOrNull()
                        ?.let(::addAll)
                }
                if (!apkPath.isNullOrEmpty()) add(apkPath)
            }.distinct().filter { File(it).isFile }
            this.codePaths = discovered
            val stamp = buildStamp(discovered)
            this.cache = cacheDir?.let { StampCache(File(it, "ssa_dexmeguviz.properties"), stamp) }
        }
    }

    fun closeBridge() {
        synchronized(lock) { closeBridgeLocked() }
    }

    /**
     * 按 [names] 依次 [Class.forName]，失败则查持久 Stamp 缓存，再失败才触发 `DexMeguviz` 静态扫描。
     */
    fun findClass(vararg names: String, query: DexClassRule? = null): Class<*>? {
        val cl = loader
        if (cl == null) {
            XMLog.w { "HostDexLookup.findClass before attach: ${names.joinToString()}" }
            return null
        }
        names.forEach { name ->
            name.toClassOrNull(loader = cl)?.let { return it }
        }
        val cacheKey = query?.id ?: names.firstOrNull() ?: return null
        cache?.get(cacheKey)?.toClassOrNull(loader = cl)?.let { return it }
        if (query == null || nativeUnavailable) return null

        return synchronized(lock) {
            names.forEach { name ->
                name.toClassOrNull(loader = cl)?.let { return@synchronized it }
            }
            cache?.get(cacheKey)?.toClassOrNull(loader = cl)?.let { return@synchronized it }
            val resolved = scanRuleLocked(cl, query) ?: return@synchronized null
            cache?.put(cacheKey, resolved.name)
            resolved
        }
    }

    private fun scanRuleLocked(cl: ClassLoader, rule: DexClassRule): Class<*>? {
        val paths = codePaths
        if (paths.isEmpty()) return null
        for (branch in rule.branches) {
            val queryBytes = branch.toQueryIrBytes()
            for (path in paths) {
                val snapshot = openSnapshotLocked(path) ?: continue
                val queryBatch = try {
                    DexRefHookBridge.queryAndBindBatch(snapshot, arrayOf(queryBytes), cl, 32, MIB, 1_000_000L)
                } catch (e: UnsatisfiedLinkError) {
                    nativeUnavailable = true
                    XMLog.w { "DexMeguviz native unavailable: ${e.message}" }
                    return null
                } catch (e: LinkageError) {
                    nativeUnavailable = true
                    XMLog.w { "DexMeguviz linkage unavailable: ${e.message}" }
                    return null
                } catch (t: Throwable) {
                    XMLog.e(t = t) { "DexMeguviz query failed for ${rule.id}" }
                    null
                } ?: continue

                val candidates = queryBatch.bindings().queries().firstOrNull()?.candidates().orEmpty()
                if (candidates.isEmpty()) continue

                val hint = branch.classNameContains
                val verifier = branch.verify
                val fallbackOwners = ArrayList<String>()

                for (binding in candidates) {
                    if (binding.status() == DexRefHookBridge.Status.BOUND) {
                        val boundClass = binding.method()?.declaringClass
                        if (boundClass != null) {
                            val className = boundClass.name
                            val simpleName = className.substringAfterLast('.')
                            if (hint == null || simpleName.contains(hint) || className.contains(hint)) {
                                if (verifier == null || runCatching { verifier(boundClass) }.getOrDefault(false)) {
                                    return boundClass
                                }
                            }
                            continue
                        }
                    }
                    binding.candidate()?.owner?.let(fallbackOwners::add)
                }

                for (ownerDesc in fallbackOwners) {
                    val className = dexOwnerToClassName(ownerDesc)
                    val simpleName = className.substringAfterLast('.')
                    if (hint != null && !simpleName.contains(hint) && !className.contains(hint)) continue
                    val candidateClass = className.toClassOrNull(loader = cl) ?: continue
                    if (verifier == null || runCatching { verifier(candidateClass) }.getOrDefault(false)) {
                        return candidateClass
                    }
                }
            }
        }
        return null
    }

    private fun openSnapshotLocked(path: String): NativeEngine.SourceSetSnapshot? {
        if (nativeUnavailable) return null
        openedSources.firstOrNull { it.plan.entries().firstOrNull()?.path == path }?.let { return it.snapshot }
        return try {
            val plan = ApkMetadataPlan.from(path, null, null, false, null)
            AndroidApkSources.open(plan, null, fdLimits).also { openedSources += it }.snapshot
        } catch (e: UnsatisfiedLinkError) {
            nativeUnavailable = true
            XMLog.w { "DexMeguviz native unavailable: ${e.message}" }
            null
        } catch (e: LinkageError) {
            nativeUnavailable = true
            XMLog.w { "DexMeguviz linkage unavailable: ${e.message}" }
            null
        } catch (t: Throwable) {
            XMLog.w { "DexMeguviz open($path) failed: ${t.message}" }
            null
        }
    }

    private fun buildStamp(paths: List<String>): String {
        if (paths.isEmpty()) return "unknown"
        return paths.joinToString("|") { p ->
            val f = File(p)
            "${f.name}:${f.length()}:${f.lastModified()}"
        }
    }

    private fun closeBridgeLocked() {
        openedSources.forEach { runCatching { it.close() } }
        openedSources.clear()
    }

    internal fun dexOwnerToClassName(descriptor: String): String =
        if (descriptor.startsWith("L") && descriptor.endsWith(";")) {
            descriptor.substring(1, descriptor.length - 1).replace('/', '.')
        } else {
            descriptor.replace('/', '.')
        }
}

/**
 * 基于 `DexMeguviz` QueryIR v1 的多分支规则：先限定包名前缀，落空时再按混淆/挪包特征全局扫描并经宿主反射特征校验。
 */
data class DexClassRule(
    val id: String,
    val branches: List<Branch>,
) {
    data class Branch(
        val packagePrefix: String? = null,
        val classNameContains: String? = null,
        val predicates: List<MethodPredicate>,
        val verify: ((Class<*>) -> Boolean)? = null,
    ) {
        fun buildPredicate(): MethodPredicate {
            val items = mutableListOf<MethodPredicate>()
            packagePrefix?.let { pkg ->
                val prefix = if (pkg.startsWith("L")) pkg else "L${pkg.replace('.', '/')}/"
                items += MethodPredicate.text(MethodTextField.OWNER, TextOperation.PREFIX, prefix)
            }
            classNameContains?.let { token ->
                items += MethodPredicate.text(MethodTextField.OWNER, TextOperation.CONTAINS, token.replace('$', '$'))
            }
            items += predicates
            return when (items.size) {
                0 -> MethodPredicate.constant(true)
                1 -> items[0]
                else -> MethodPredicate.all(*items.toTypedArray())
            }
        }

        fun toQueryIrJson(): String =
            MethodQuery(
                where = buildPredicate(),
                intent = QueryIntent.ENUMERATE,
                maxResults = 64,
            ).toQueryIrJson()

        fun toQueryIrBytes(): ByteArray = toQueryIrJson().toByteArray(Charsets.UTF_8)
    }
}

internal object DexHostQueries {
    private const val SHELL_STARTINGSURFACE = "com.android.wm.shell.startingsurface"
    private const val SHELL_PKG = "com.android.wm.shell"
    private const val LAUNCHER_ICONS = "com.android.launcher3.icons"
    private const val MIUI_LAUNCHER_ICONS = "com.android.miui.launcher3x.icons"

    val splashscreenContentDrawer = DexClassRule(
        id = "splashscreenContentDrawer",
        branches = listOf(
            DexClassRule.Branch(
                packagePrefix = SHELL_STARTINGSURFACE,
                predicates = listOf(
                    MethodPredicate.normalMethod(),
                    MethodPredicate.text(MethodTextField.NAME, TextOperation.EXACT, "makeSplashScreenContentView"),
                ),
                verify = { it.findMethod { name = "getWindowAttrs"; parameterCount = 2 } != null },
            ),
            DexClassRule.Branch(
                predicates = listOf(
                    MethodPredicate.normalMethod(),
                    MethodPredicate.text(MethodTextField.NAME, TextOperation.EXACT, "makeSplashScreenContentView"),
                ),
                verify = { it.findMethod { name = "getWindowAttrs"; parameterCount = 2 } != null },
            ),
        ),
    )

    val immobileIconDrawable = DexClassRule(
        id = "immobileIconDrawable",
        branches = listOf(
            DexClassRule.Branch(
                packagePrefix = SHELL_STARTINGSURFACE,
                predicates = listOf(
                    MethodPredicate.normalMethod(),
                    MethodPredicate.text(MethodTextField.NAME, TextOperation.EXACT, "preDrawIcon"),
                ),
            ),
            DexClassRule.Branch(
                classNameContains = "IconDrawable",
                predicates = listOf(
                    MethodPredicate.normalMethod(),
                    MethodPredicate.text(MethodTextField.NAME, TextOperation.EXACT, "preDrawIcon"),
                ),
            ),
        ),
    )

    fun startingWindowViewBuilder(outerName: String?): DexClassRule {
        val ownerToken = outerName?.let { "${it.replace('.', '/')}$" }
        return DexClassRule(
            id = "startingWindowViewBuilder",
            branches = listOf(
                DexClassRule.Branch(
                    packagePrefix = SHELL_STARTINGSURFACE,
                    classNameContains = ownerToken,
                    predicates = listOf(
                        MethodPredicate.normalMethod(),
                        MethodPredicate.text(MethodTextField.NAME, TextOperation.EXACT, "createIconDrawable"),
                    ),
                ),
                DexClassRule.Branch(
                    classNameContains = "ViewBuilder",
                    predicates = listOf(
                        MethodPredicate.normalMethod(),
                        MethodPredicate.text(MethodTextField.NAME, TextOperation.EXACT, "createIconDrawable"),
                    ),
                ),
            ),
        )
    }

    fun iconColor(outerName: String?): DexClassRule {
        val ownerToken = outerName?.let { "${it.replace('.', '/')}$" }
        return DexClassRule(
            id = "iconColor",
            branches = listOf(
                DexClassRule.Branch(
                    packagePrefix = SHELL_STARTINGSURFACE,
                    classNameContains = ownerToken ?: "IconColor",
                    predicates = listOf(MethodPredicate.constructor()),
                    verify = { it.simpleName.contains("IconColor") },
                ),
                DexClassRule.Branch(
                    classNameContains = "IconColor",
                    predicates = listOf(MethodPredicate.constructor()),
                ),
            ),
        )
    }

    val baseIconFactory = DexClassRule(
        id = "baseIconFactory",
        branches = listOf(
            // Android 16 QPR2 / Android 17 Kotlin BaseIconFactory（含 R8 内联 createScaledBitmap 后仅保留 createBadgedIconBitmap 的构建）
            DexClassRule.Branch(
                packagePrefix = MIUI_LAUNCHER_ICONS,
                predicates = listOf(
                    MethodPredicate.normalMethod(),
                    MethodPredicate.text(MethodTextField.NAME, TextOperation.EXACT, "createBadgedIconBitmap"),
                ),
                verify = { SplashIconFactoryResolver.hasBaseIconFactoryMethod(it) },
            ),
            DexClassRule.Branch(
                packagePrefix = LAUNCHER_ICONS,
                predicates = listOf(
                    MethodPredicate.normalMethod(),
                    MethodPredicate.text(MethodTextField.NAME, TextOperation.EXACT, "createBadgedIconBitmap"),
                ),
                verify = { SplashIconFactoryResolver.hasBaseIconFactoryMethod(it) },
            ),
            DexClassRule.Branch(
                classNameContains = "IconFactory",
                predicates = listOf(
                    MethodPredicate.normalMethod(),
                    MethodPredicate.text(MethodTextField.NAME, TextOperation.EXACT, "createScaledBitmap"),
                ),
                verify = { SplashIconFactoryResolver.hasBaseIconFactoryMethod(it) },
            ),
            DexClassRule.Branch(
                classNameContains = "IconFactory",
                predicates = listOf(
                    MethodPredicate.normalMethod(),
                    MethodPredicate.text(MethodTextField.NAME, TextOperation.EXACT, "createBadgedIconBitmap"),
                ),
                verify = { SplashIconFactoryResolver.hasBaseIconFactoryMethod(it) },
            ),
            // Android 12–16 QPR1 Java BaseIconFactory
            DexClassRule.Branch(
                packagePrefix = LAUNCHER_ICONS,
                predicates = listOf(
                    MethodPredicate.normalMethod(),
                    MethodPredicate.text(MethodTextField.NAME, TextOperation.EXACT, "normalizeAndWrapToAdaptiveIcon"),
                ),
                verify = { it.findMethod { name = "createIconBitmap" } != null },
            ),
            DexClassRule.Branch(
                classNameContains = "IconFactory",
                predicates = listOf(
                    MethodPredicate.normalMethod(),
                    MethodPredicate.text(MethodTextField.NAME, TextOperation.EXACT, "createIconBitmap"),
                ),
                verify = { SplashIconFactoryResolver.hasBaseIconFactoryMethod(it) },
            ),
        ),
    )

    val iconProvider = DexClassRule(
        id = "iconProvider",
        branches = listOf(
            DexClassRule.Branch(
                packagePrefix = MIUI_LAUNCHER_ICONS,
                predicates = listOf(
                    MethodPredicate.normalMethod(),
                    MethodPredicate.text(MethodTextField.NAME, TextOperation.EXACT, "getIcon"),
                    MethodPredicate.parameterCount(2),
                ),
                verify = { SplashIconFactoryResolver.hasGetIconMethod(it) },
            ),
            DexClassRule.Branch(
                packagePrefix = LAUNCHER_ICONS,
                predicates = listOf(
                    MethodPredicate.normalMethod(),
                    MethodPredicate.text(MethodTextField.NAME, TextOperation.EXACT, "getIcon"),
                    MethodPredicate.parameterCount(2),
                ),
                verify = { SplashIconFactoryResolver.hasGetIconMethod(it) },
            ),
            DexClassRule.Branch(
                classNameContains = "IconProvider",
                predicates = listOf(
                    MethodPredicate.normalMethod(),
                    MethodPredicate.text(MethodTextField.NAME, TextOperation.EXACT, "getIcon"),
                    MethodPredicate.parameterCount(2),
                ),
                verify = { SplashIconFactoryResolver.hasGetIconMethod(it) },
            ),
        ),
    )

    val shellTaskOrganizer = DexClassRule(
        id = "shellTaskOrganizer",
        branches = listOf(
            DexClassRule.Branch(
                packagePrefix = SHELL_PKG,
                predicates = listOf(
                    MethodPredicate.normalMethod(),
                    MethodPredicate.text(MethodTextField.NAME, TextOperation.EXACT, "removeStartingWindow"),
                ),
            ),
            DexClassRule.Branch(
                classNameContains = "TaskOrganizer",
                predicates = listOf(
                    MethodPredicate.normalMethod(),
                    MethodPredicate.text(MethodTextField.NAME, TextOperation.EXACT, "removeStartingWindow"),
                ),
            ),
        ),
    )

    val oplusStartingWindowManager = DexClassRule(
        id = "oplusStartingWindowManager",
        branches = listOf(
            DexClassRule.Branch(
                packagePrefix = SHELL_STARTINGSURFACE,
                predicates = listOf(
                    MethodPredicate.normalMethod(),
                    MethodPredicate.text(MethodTextField.NAME, TextOperation.EXACT, "setContentViewBackground"),
                ),
                verify = { it.findMethod { name = "getWindowAttrsIfPresent" } != null },
            ),
            DexClassRule.Branch(
                predicates = listOf(
                    MethodPredicate.normalMethod(),
                    MethodPredicate.text(MethodTextField.NAME, TextOperation.EXACT, "setContentViewBackground"),
                ),
                verify = { it.findMethod { name = "getWindowAttrsIfPresent" } != null },
            ),
        ),
    )

    val activityRecord = DexClassRule(
        id = "activityRecord",
        branches = listOf(
            DexClassRule.Branch(
                packagePrefix = "com.android.server.wm",
                predicates = listOf(
                    MethodPredicate.normalMethod(),
                    MethodPredicate.text(MethodTextField.NAME, TextOperation.EXACT, "validateStartingWindowTheme"),
                    MethodPredicate.parameterCount(3),
                ),
                verify = { it.findMethod { name = "showStartingWindow"; parameterCount = 7 } != null },
            ),
        ),
    )

    val estimateTaskBackgroundColor = DexClassRule(
        id = "estimateTaskBackgroundColor",
        branches = listOf(
            DexClassRule.Branch(
                packagePrefix = SHELL_STARTINGSURFACE,
                predicates = listOf(
                    MethodPredicate.normalMethod(),
                    MethodPredicate.text(MethodTextField.NAME, TextOperation.EXACT, "estimateTaskBackgroundColor"),
                    MethodPredicate.parameterCount(1),
                ),
            ),
            DexClassRule.Branch(
                predicates = listOf(
                    MethodPredicate.normalMethod(),
                    MethodPredicate.text(MethodTextField.NAME, TextOperation.EXACT, "estimateTaskBackgroundColor"),
                    MethodPredicate.parameterCount(1),
                ),
            ),
        ),
    )

    val startingSurfaceBgColor = DexClassRule(
        id = "startingSurfaceBgColor",
        branches = listOf(
            DexClassRule.Branch(
                packagePrefix = SHELL_STARTINGSURFACE,
                predicates = listOf(
                    MethodPredicate.normalMethod(),
                    MethodPredicate.text(MethodTextField.NAME, TextOperation.EXACT, "getBackgroundColor"),
                    MethodPredicate.parameterCount(1),
                ),
            ),
            DexClassRule.Branch(
                classNameContains = "Starting",
                predicates = listOf(
                    MethodPredicate.normalMethod(),
                    MethodPredicate.text(MethodTextField.NAME, TextOperation.EXACT, "getBackgroundColor"),
                    MethodPredicate.parameterCount(1),
                ),
            ),
        ),
    )

    fun preloadData(outerName: String?): DexClassRule {
        val ownerToken = outerName?.let { "${it.replace('.', '/')}$" }
        return DexClassRule(
            id = "preloadData",
            branches = listOf(
                DexClassRule.Branch(
                    packagePrefix = SHELL_STARTINGSURFACE,
                    classNameContains = ownerToken,
                    predicates = listOf(
                        MethodPredicate.normalMethod(),
                        MethodPredicate.text(MethodTextField.NAME, TextOperation.EXACT, "canUseContext"),
                        MethodPredicate.parameterCount(2),
                    ),
                ),
                DexClassRule.Branch(
                    classNameContains = "Preload",
                    predicates = listOf(
                        MethodPredicate.normalMethod(),
                        MethodPredicate.text(MethodTextField.NAME, TextOperation.EXACT, "canUseContext"),
                        MethodPredicate.parameterCount(2),
                    ),
                ),
            ),
        )
    }

    /** 供单测校验全部静态 QueryIR v1 规则可正常编译 */
    internal fun allStaticRules(): List<DexClassRule> = listOf(
        splashscreenContentDrawer,
        immobileIconDrawable,
        startingWindowViewBuilder("com.android.wm.shell.startingsurface.SplashscreenContentDrawer"),
        iconColor("com.android.wm.shell.startingsurface.SplashscreenContentDrawer"),
        baseIconFactory,
        iconProvider,
        shellTaskOrganizer,
        oplusStartingWindowManager,
        activityRecord,
        estimateTaskBackgroundColor,
        startingSurfaceBgColor,
        preloadData("com.android.wm.shell.startingsurface.SplashscreenContentDrawer"),
    )
}

private class StampCache(private val file: File, stamp: String) {
    private val props = Properties()
    private val lock = Any()

    init {
        if (file.exists()) {
            runCatching { file.reader().use { props.load(it) } }
                .onFailure { XMLog.w { "DexMeguviz cache load failed: ${it.message}" } }
        }
        if (props.getProperty(STAMP_KEY) != stamp) {
            props.clear()
            props.setProperty(STAMP_KEY, stamp)
        }
    }

    fun get(key: String): String? = synchronized(lock) { props.getProperty(key) }

    fun put(key: String, value: String) {
        synchronized(lock) {
            props.setProperty(key, value)
            runCatching {
                file.parentFile?.mkdirs()
                val tmp = File(file.parentFile, "${file.name}.tmp")
                tmp.writer().use { props.store(it, "SplashScreenAdvanced DexMeguviz class cache") }
                if (!tmp.renameTo(file)) {
                    tmp.copyTo(file, overwrite = true)
                    tmp.delete()
                }
            }.onFailure { XMLog.w { "DexMeguviz cache save failed: ${it.message}" } }
        }
    }

    private companion object {
        const val STAMP_KEY = "__stamp"
    }
}

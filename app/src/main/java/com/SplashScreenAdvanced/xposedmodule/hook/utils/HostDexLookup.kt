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
 * 宿主类查找：先走零 JNI 类名直查与持久 Stamp 缓存，仅失效时通过
 * `DexMeguviz` (`AndroidApkSources` + `DexRefHookBridge.queryAndBindBatch`) 静态扫描 DEX。
 */
object HostDexLookup {
    private const val MIB = 1024L * 1024L
    private val fdLimits = ApkFdLimits(
        1024 * MIB, 512 * MIB, 512 * MIB, 512 * MIB,
        64 * MIB, 512 * MIB, 100_000, 16 * MIB, 8 * MIB,
    )

    private val lock = Any()
    @Volatile private var loader: ClassLoader? = null
    @Volatile private var codePaths: List<String> = emptyList()
    @Volatile private var cache: StampCache? = null
    private val openedSources = mutableListOf<AndroidApkSources.Opened>()
    @Volatile private var nativeUnavailable = false

    fun attach(classLoader: ClassLoader, cacheDir: File?, apkPath: String?, context: Context? = null) {
        synchronized(lock) {
            closeBridgeLocked()
            loader = classLoader
            val discovered = buildList {
                if (context != null) runCatching { AndroidEnvironment.capture(context).codePaths() }.getOrNull()?.let(::addAll)
                if (!apkPath.isNullOrEmpty()) add(apkPath)
            }.distinct().filter { File(it).isFile }
            codePaths = discovered
            cache = cacheDir?.let { StampCache(File(it, "ssa_dexmeguviz.properties"), buildStamp(discovered)) }
        }
    }

    fun closeBridge() = synchronized(lock) { closeBridgeLocked() }

    fun findClass(vararg names: String, query: DexClassRule? = null): Class<*>? {
        val cl = loader ?: run {
            XMLog.w { "HostDexLookup.findClass before attach: ${names.joinToString()}" }
            return null
        }
        names.firstNotNullOfOrNull { it.toClassOrNull(loader = cl) }?.let { return it }
        val cacheKey = query?.id ?: names.firstOrNull() ?: return null
        cache?.get(cacheKey)?.toClassOrNull(loader = cl)?.let { return it }
        if (query == null || nativeUnavailable) return null

        return synchronized(lock) {
            names.firstNotNullOfOrNull { it.toClassOrNull(loader = cl) }?.let { return@synchronized it }
            cache?.get(cacheKey)?.toClassOrNull(loader = cl)?.let { return@synchronized it }
            scanRuleLocked(cl, query)?.also { cache?.put(cacheKey, it.name) }
        }
    }

    private fun scanRuleLocked(cl: ClassLoader, rule: DexClassRule): Class<*>? {
        val paths = codePaths
        if (paths.isEmpty()) return null
        for (branch in rule.branches) {
            val queryBytes = branch.toQueryIrBytes()
            val hint = branch.classNameContains
            val verifier = branch.verify
            for (path in paths) {
                val snapshot = openSnapshotLocked(path) ?: continue
                val queryBatch = try {
                    DexRefHookBridge.queryAndBindBatch(snapshot, arrayOf(queryBytes), cl, 32, MIB, 1_000_000L)
                } catch (e: LinkageError) {
                    nativeUnavailable = true
                    XMLog.w { "DexMeguviz native/linkage unavailable: ${e.message}" }
                    return null
                } catch (t: Throwable) {
                    XMLog.e(t = t) { "DexMeguviz query failed for ${rule.id}" }
                    null
                } ?: continue

                val candidates = queryBatch.bindings().queries().firstOrNull()?.candidates().orEmpty()
                if (candidates.isEmpty()) continue
                val fallbackOwners = ArrayList<String>()

                for (binding in candidates) {
                    if (binding.status() == DexRefHookBridge.Status.BOUND) {
                        val boundClass = binding.method()?.declaringClass
                        if (boundClass != null) {
                            if (matchesClass(boundClass, hint, verifier)) return boundClass
                            continue
                        }
                    }
                    binding.candidate()?.owner?.let(fallbackOwners::add)
                }
                val dotHint = hint?.replace('/', '.')
                for (ownerDesc in fallbackOwners) {
                    val className = dexOwnerToClassName(ownerDesc)
                    if (dotHint != null && !className.substringAfterLast('.').contains(dotHint) && !className.contains(dotHint)) continue
                    val candidateClass = className.toClassOrNull(loader = cl) ?: continue
                    if (verifier == null || runCatching { verifier(candidateClass) }.getOrDefault(false)) return candidateClass
                }
            }
        }
        return null
    }

    internal fun matchesClass(clazz: Class<*>, hint: String?, verifier: ((Class<*>) -> Boolean)?): Boolean {
        if (hint != null) {
            val dotHint = hint.replace('/', '.')
            if (!clazz.name.substringAfterLast('.').contains(dotHint) && !clazz.name.contains(dotHint)) return false
        }
        return verifier == null || runCatching { verifier(clazz) }.getOrDefault(false)
    }

    private fun openSnapshotLocked(path: String): NativeEngine.SourceSetSnapshot? {
        if (nativeUnavailable) return null
        openedSources.firstOrNull { it.plan.entries().firstOrNull()?.path == path }?.let { return it.snapshot }
        return try {
            val plan = ApkMetadataPlan.from(path, null, null, false, null)
            AndroidApkSources.open(plan, null, fdLimits).also { openedSources += it }.snapshot
        } catch (e: LinkageError) {
            nativeUnavailable = true
            XMLog.w { "DexMeguviz native/linkage unavailable: ${e.message}" }
            null
        } catch (t: Throwable) {
            XMLog.w { "DexMeguviz open($path) failed: ${t.message}" }
            null
        }
    }

    private fun buildStamp(paths: List<String>): String =
        if (paths.isEmpty()) "unknown" else paths.joinToString("|") { File(it).let { f -> "${f.name}:${f.length()}:${f.lastModified()}" } }

    private fun closeBridgeLocked() {
        openedSources.forEach { try { it.close() } catch (_: Throwable) {} }
        openedSources.clear()
    }

    internal fun dexOwnerToClassName(descriptor: String): String =
        if (descriptor.startsWith("L") && descriptor.endsWith(";")) descriptor.substring(1, descriptor.length - 1).replace('/', '.')
        else descriptor.replace('/', '.')
}

data class DexClassRule(val id: String, val branches: List<Branch>) {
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
            classNameContains?.let { items += MethodPredicate.text(MethodTextField.OWNER, TextOperation.CONTAINS, it) }
            items += predicates
            return when (items.size) {
                0 -> MethodPredicate.constant(true)
                1 -> items[0]
                else -> MethodPredicate.all(*items.toTypedArray())
            }
        }

        fun toQueryIrJson(): String =
            MethodQuery(where = buildPredicate(), intent = QueryIntent.ENUMERATE, maxResults = 64).toQueryIrJson()

        fun toQueryIrBytes(): ByteArray = toQueryIrJson().toByteArray(Charsets.UTF_8)
    }
}

internal object DexHostQueries {
    private const val SHELL_STARTINGSURFACE = "com.android.wm.shell.startingsurface"
    private const val SHELL_PKG = "com.android.wm.shell"
    private const val LAUNCHER_ICONS = "com.android.launcher3.icons"
    private const val MIUI_LAUNCHER_ICONS = "com.android.miui.launcher3x.icons"

    private fun methodBranch(
        methodName: String,
        packagePrefix: String? = null,
        classNameContains: String? = null,
        paramCount: Int? = null,
        verify: ((Class<*>) -> Boolean)? = null,
    ) = DexClassRule.Branch(
        packagePrefix = packagePrefix,
        classNameContains = classNameContains,
        predicates = buildList {
            add(MethodPredicate.normalMethod())
            add(MethodPredicate.text(MethodTextField.NAME, TextOperation.EXACT, methodName))
            if (paramCount != null) add(MethodPredicate.parameterCount(paramCount.toLong()))
        },
        verify = verify,
    )

    private fun innerToken(outerName: String?) = outerName?.let { "${it.replace('.', '/')}$" }

    val splashscreenContentDrawer = DexClassRule("splashscreenContentDrawer", listOf(
        methodBranch("makeSplashScreenContentView", SHELL_STARTINGSURFACE) { it.findMethod { name = "getWindowAttrs"; parameterCount { c -> c >= 2 } } != null },
        methodBranch("makeSplashScreenContentView") { it.findMethod { name = "getWindowAttrs"; parameterCount { c -> c >= 2 } } != null },
    ))

    val immobileIconDrawable = DexClassRule("immobileIconDrawable", listOf(
        methodBranch("preDrawIcon", SHELL_STARTINGSURFACE),
        methodBranch("preDrawIcon", classNameContains = "IconDrawable"),
    ))

    fun startingWindowViewBuilder(outerName: String?) = DexClassRule("startingWindowViewBuilder", listOf(
        methodBranch("createIconDrawable", SHELL_STARTINGSURFACE, innerToken(outerName)),
        methodBranch("createIconDrawable", classNameContains = "ViewBuilder"),
    ))

    fun iconColor(outerName: String?) = DexClassRule("iconColor", listOf(
        DexClassRule.Branch(SHELL_STARTINGSURFACE, innerToken(outerName) ?: "IconColor", listOf(MethodPredicate.constructor())) { it.simpleName.contains("IconColor") },
        DexClassRule.Branch(classNameContains = "IconColor", predicates = listOf(MethodPredicate.constructor())),
    ))

    val baseIconFactory = DexClassRule("baseIconFactory", listOf(
        methodBranch("createBadgedIconBitmap", MIUI_LAUNCHER_ICONS, verify = SplashIconFactoryResolver::hasBaseIconFactoryMethod),
        methodBranch("createBadgedIconBitmap", LAUNCHER_ICONS, verify = SplashIconFactoryResolver::hasBaseIconFactoryMethod),
        methodBranch("createScaledBitmap", classNameContains = "IconFactory", verify = SplashIconFactoryResolver::hasBaseIconFactoryMethod),
        methodBranch("createBadgedIconBitmap", classNameContains = "IconFactory", verify = SplashIconFactoryResolver::hasBaseIconFactoryMethod),
        methodBranch("normalizeAndWrapToAdaptiveIcon", LAUNCHER_ICONS) { it.findMethod { name = "createIconBitmap" } != null },
        methodBranch("createIconBitmap", classNameContains = "IconFactory", verify = SplashIconFactoryResolver::hasBaseIconFactoryMethod),
    ))

    val iconProvider = DexClassRule("iconProvider", listOf(
        methodBranch("getIcon", MIUI_LAUNCHER_ICONS, paramCount = 2, verify = SplashIconFactoryResolver::hasGetIconMethod),
        methodBranch("getIcon", LAUNCHER_ICONS, paramCount = 2, verify = SplashIconFactoryResolver::hasGetIconMethod),
        methodBranch("getIcon", classNameContains = "IconProvider", paramCount = 2, verify = SplashIconFactoryResolver::hasGetIconMethod),
    ))

    val shellTaskOrganizer = DexClassRule("shellTaskOrganizer", listOf(
        methodBranch("removeStartingWindow", SHELL_PKG),
        methodBranch("removeStartingWindow", classNameContains = "TaskOrganizer"),
    ))

    val oplusStartingWindowManager = DexClassRule("oplusStartingWindowManager", listOf(
        methodBranch("setContentViewBackground", SHELL_STARTINGSURFACE) { it.findMethod { name = "getWindowAttrsIfPresent" } != null },
        methodBranch("setContentViewBackground") { it.findMethod { name = "getWindowAttrsIfPresent" } != null },
    ))

    val activityRecord = DexClassRule("activityRecord", listOf(
        methodBranch("validateStartingWindowTheme", "com.android.server.wm", paramCount = 3) {
            it.findMethod { name = "showStartingWindow"; parameterCount { c -> c >= 5 } } != null
        },
        methodBranch("validateStartingWindowTheme", "com.android.server.wm") {
            it.findMethod { name = "showStartingWindow"; parameterCount { c -> c >= 5 } } != null
        },
    ))

    val estimateTaskBackgroundColor = DexClassRule("estimateTaskBackgroundColor", listOf(
        methodBranch("estimateTaskBackgroundColor", SHELL_STARTINGSURFACE, paramCount = 1),
        methodBranch("estimateTaskBackgroundColor", paramCount = 1),
    ))

    val startingSurfaceBgColor = DexClassRule("startingSurfaceBgColor", listOf(
        methodBranch("getBackgroundColor", SHELL_STARTINGSURFACE, paramCount = 1),
        methodBranch("getBackgroundColor", classNameContains = "Starting", paramCount = 1),
    ))

    fun preloadData(outerName: String?) = DexClassRule("preloadData", listOf(
        methodBranch("canUseContext", SHELL_STARTINGSURFACE, innerToken(outerName), paramCount = 2),
        methodBranch("canUseContext", classNameContains = "Preload", paramCount = 2),
    ))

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

    private companion object { const val STAMP_KEY = "__stamp" }
}

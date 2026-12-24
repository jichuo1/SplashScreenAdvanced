package com.SplashScreenAdvanced.xposedmodule.hook.modern

import com.SplashScreenAdvanced.xposedmodule.hook.utils.ReflectCache
import com.SplashScreenAdvanced.xposedmodule.hook.utils.SplashBitmapInfoFactory
import com.SplashScreenAdvanced.xposedmodule.hook.utils.clearMemberLookupCache
import com.SplashScreenAdvanced.xposedmodule.utils.XMLog
import io.github.jichuo1.meguviz.hook.api.AfterCallback
import io.github.jichuo1.meguviz.hook.api.AroundCallback
import io.github.jichuo1.meguviz.hook.api.BeforeCallback
import io.github.jichuo1.meguviz.hook.api.ErrorPolicy
import io.github.jichuo1.meguviz.hook.api.HookId
import io.github.jichuo1.meguviz.hook.api.HookOwner
import io.github.jichuo1.meguviz.hook.api.HookRegistration
import io.github.jichuo1.meguviz.hook.api.HookSpec
import io.github.jichuo1.meguviz.hook.api.ParameterAccess
import io.github.jichuo1.meguviz.hook.api.TargetSpec
import io.github.jichuo1.meguviz.hook.backend.libxposed101.LibXposed101Backend
import io.github.jichuo1.meguviz.hook.backend.libxposed101.LibXposed101Context
import io.github.jichuo1.meguviz.hook.backend.libxposed102.LibXposed102Backend
import io.github.jichuo1.meguviz.hook.backend.libxposed102.LibXposed102Context
import io.github.jichuo1.meguviz.hook.backend.libxposed102.LibXposed102ReloadSession
import io.github.jichuo1.meguviz.hook.core.BoundedDiagnosticsSink
import io.github.jichuo1.meguviz.hook.core.HookEnvironment
import io.github.jichuo1.meguviz.hook.core.spi.HookBackend
import io.github.jichuo1.meguviz.hook.dsl.HookSpecDsl
import io.github.jichuo1.meguviz.hook.dsl.hook
import io.github.jichuo1.meguviz.hook.dsl.member
import io.github.jichuo1.meguviz.hook.ref.MeguvizRefMemberResolver
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import java.lang.reflect.Constructor
import java.lang.reflect.Executable
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** 统一封装 MeguvizHook (`hook-dsl` + API 101/102 双后端 + `BoundedDiagnosticsSink` + API 102 热重载清理)。 */
class MeguvizHookRuntime private constructor(
    private val module: XposedModule?,
    private val backend: HookBackend,
    private val directInstaller: ((Constructor<*>, XposedInterface.Hooker) -> AutoCloseable)?,
) {
    private val diagnosticsSink = BoundedDiagnosticsSink(64)
    private val environment = HookEnvironment.create(backend, MeguvizRefMemberResolver(), diagnosticsSink)
    private val lock = Any()
    private val registrations = HashMap<HookId, HookRegistration>()
    private val directHandles = LinkedHashMap<HookId, AutoCloseable>()
    private var idSeq = 0L

    constructor(module: XposedModule, processName: String, classLoader: ClassLoader) : this(
        module = module,
        backend = if (module.apiVersion >= XposedInterface.API_102) {
            LibXposed102Backend(module, LibXposed102Context(processName, classLoader, codeEpoch.get()))
        } else {
            LibXposed101Backend(module, LibXposed101Context(processName, classLoader, codeEpoch.get()))
        },
        directInstaller = null,
    )

    internal constructor(
        backend: HookBackend,
        directInstaller: ((Constructor<*>, XposedInterface.Hooker) -> AutoCloseable)? = null,
    ) : this(null, backend, directInstaller)

    val backendId: String get() = backend.id()

    private val defaultErrorPolicy: ErrorPolicy
        get() = if (module != null) ErrorPolicy.FRAMEWORK_PROTECTIVE else ErrorPolicy.PROPAGATE

    fun diagnosticsSummary(): String {
        val events = diagnosticsSink.events()
        val dropped = diagnosticsSink.droppedCount()
        if (events.isEmpty() && dropped <= 0L) return ""
        return buildString {
            append("diagEvents=").append(events.size)
            if (dropped > 0L) append(", diagDropped=").append(dropped)
            events.lastOrNull()?.let { last ->
                append(", last=").append(last.kind()).append(':').append(last.id().value())
                last.message()?.takeIf { it.isNotBlank() }?.let { append(" (").append(it).append(')') }
            }
        }
    }

    fun installConstant(id: String, method: Method, constantValue: Any?): AutoCloseable {
        val hookId = nextHookId(id, method)
        val spec = HookSpec.Builder(hookId, HookOwner.of(OWNER), TargetSpec.ofMember(method))
            .errorPolicy(defaultErrorPolicy)
            .replaceConstant(constantValue)
            .build()
        return installSpec(hookId, spec)
    }

    private fun installDsl(id: String, method: Method, configure: HookSpecDsl.() -> Unit): AutoCloseable {
        val hookId = nextHookId(id, method)
        val spec = hook(hookId.value(), OWNER, member(method)) {
            errorPolicy(defaultErrorPolicy)
            configure()
        }
        return installSpec(hookId, spec)
    }

    fun installBefore(
        id: String,
        method: Method,
        access: ParameterAccess = ParameterAccess.MUTABLE_ARGS,
        callback: BeforeCallback,
    ): AutoCloseable = installDsl(id, method) {
        access(access)
        before(callback)
    }

    fun installAfter(
        id: String,
        method: Method,
        access: ParameterAccess = ParameterAccess.READ_ARGS_VIEW,
        callback: AfterCallback,
    ): AutoCloseable = installDsl(id, method) {
        access(access)
        after(callback)
    }

    fun installMethod(
        id: String,
        method: Method,
        access: ParameterAccess = ParameterAccess.AROUND,
        callback: AroundCallback,
    ): AutoCloseable = installDsl(id, method) {
        access(access)
        around(callback)
    }

    private fun installSpec(hookId: HookId, spec: HookSpec): AutoCloseable {
        val registration = synchronized(lock) {
            val receipt = environment.install(spec)
            check(receipt.isInstalled) {
                "MeguvizHook install failed for ${hookId.value()}: ${receipt.status()} (${receipt.message()})"
            }
            checkNotNull(receipt.registration() ?: registrations[hookId]).also { registrations[hookId] = it }
        }
        return AutoCloseable {
            synchronized(lock) {
                registrations.remove(hookId)
                try { registration.close() } catch (_: Throwable) {}
            }
        }
    }

    fun installConstructor(id: String, constructor: Constructor<*>, hooker: XposedInterface.Hooker): AutoCloseable {
        val hookId = nextHookId(id, constructor)
        val closeable = synchronized(lock) {
            directHandles.remove(hookId)?.let { try { it.close() } catch (_: Throwable) {} }
            val created = when {
                module != null -> {
                    val handle = module.hook(constructor)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(hooker)
                    AutoCloseable { try { handle.unhook() } catch (_: Throwable) {} }
                }
                directInstaller != null -> directInstaller.invoke(constructor, hooker)
                else -> throw IllegalStateException("No constructor hook installer available")
            }
            directHandles[hookId] = created
            created
        }
        return AutoCloseable {
            synchronized(lock) {
                if (directHandles[hookId] === closeable) directHandles.remove(hookId)
                try { closeable.close() } catch (_: Throwable) {}
            }
        }
    }

    fun close() {
        synchronized(lock) {
            directHandles.values.forEach { try { it.close() } catch (_: Throwable) {} }
            directHandles.clear()
            registrations.clear()
            try { environment.close() } catch (_: Throwable) {}
        }
    }

    private fun nextHookId(base: String, target: Executable): HookId {
        val seq = synchronized(lock) { ++idSeq }
        val suffix = ":$seq"
        val rawPrefix = "$base:${target.declaringClass.name}.${target.name}"
        val limit = minOf(rawPrefix.length, (MAX_HOOK_ID_LENGTH - suffix.length).coerceAtLeast(1))
        val normalized = buildString(limit + suffix.length) {
            for (i in 0 until limit) {
                val ch = rawPrefix[i]
                append(if (ch.isLetterOrDigit() || ch in "._-:/") ch else '_')
            }
            append(suffix)
        }
        return HookId.of(normalized)
    }

    companion object {
        private data class RuntimeKey(val module: XposedModule, val processName: String, val classLoader: ClassLoader)

        private const val OWNER = "ssa"
        private const val MAX_HOOK_ID_LENGTH = 128
        private val codeEpoch = AtomicLong(1L)
        private val runtimes = ConcurrentHashMap<RuntimeKey, MeguvizHookRuntime>()

        fun getOrCreate(module: XposedModule, processName: String, classLoader: ClassLoader): MeguvizHookRuntime =
            runtimes.computeIfAbsent(RuntimeKey(module, processName, classLoader)) {
                MeguvizHookRuntime(module, processName, classLoader)
            }

        fun prepareGenerationReset() {
            codeEpoch.incrementAndGet()
            val snapshot = runtimes.values.toList()
            runtimes.clear()
            snapshot.forEach { try { it.close() } catch (_: Throwable) {} }
            ReflectCache.clear()
            SplashBitmapInfoFactory.clear()
            clearMemberLookupCache()
        }

        fun cleanupReloadedHandles(
            module: XposedModule,
            processName: String,
            classLoader: ClassLoader,
            param: XposedModuleInterface.HotReloadedParam,
        ) {
            prepareGenerationReset()
            if (module.apiVersion < XposedInterface.API_102) return
            val tempBackend = LibXposed102Backend(module, LibXposed102Context(processName, classLoader, codeEpoch.get()))
            runCatching {
                LibXposed102ReloadSession(tempBackend, param).use { session ->
                    XMLog.i { "[Reload] releasing ${session.oldHandles().size} old hook handles via LibXposed102ReloadSession" }
                }
            }.onFailure { e ->
                XMLog.w { "[Reload] LibXposed102ReloadSession fallback unhook: ${e.message}" }
                param.oldHookHandles.forEach { try { it.unhook() } catch (_: Throwable) {} }
            }
        }
    }
}

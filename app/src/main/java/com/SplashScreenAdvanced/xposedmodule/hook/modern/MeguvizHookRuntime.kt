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
import io.github.jichuo1.meguviz.hook.ref.MeguvizRefMemberResolver
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import java.lang.reflect.Constructor
import java.lang.reflect.Executable
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * 统一封装 MeguvizHook 1.2.0 (`HookEnvironment` + `MeguvizRefMemberResolver` +
 * `BoundedDiagnosticsSink` + API 101/102 双后端 + API 102 `LibXposed102ReloadSession`)。
 *
 * - Method 常量覆写走 `HookSpec.replaceConstant(...)`，在 SDK 中自动落入 `FusedConstantDispatchChannel` / `ConstantDispatchChannel`；
 * - Method 常规拦截走 `HookEnvironment` (`ErrorPolicy.FRAMEWORK_PROTECTIVE`)；
 * - Constructor 拦截直接走 `module.hook(ctor)` (`ExceptionMode.PROTECTIVE`) 并由本运行时统一托管句柄，
 *   因为 MeguvizHook 的 `InvocationFrame.thisObject()` 对构造器返回 `null`，而业务需读取 `chain.thisObject`。
 */
class MeguvizHookRuntime {
    private val module: XposedModule?
    private val backend: HookBackend
    private val diagnosticsSink = BoundedDiagnosticsSink(64)
    private val environment: HookEnvironment
    private val directInstaller: ((Constructor<*>, XposedInterface.Hooker) -> AutoCloseable)?
    private val lock = Any()
    private val registrations = HashMap<HookId, HookRegistration>()
    private val directHandles = LinkedHashMap<HookId, AutoCloseable>()
    private var idSeq = 0L

    constructor(module: XposedModule, processName: String, classLoader: ClassLoader) {
        this.module = module
        val epoch = codeEpoch.get()
        this.backend = if (module.apiVersion >= XposedInterface.API_102) {
            LibXposed102Backend(module, LibXposed102Context(processName, classLoader, epoch))
        } else {
            LibXposed101Backend(module, LibXposed101Context(processName, classLoader, epoch))
        }
        this.environment = HookEnvironment.create(
            backend,
            MeguvizRefMemberResolver(),
            diagnosticsSink,
        )
        this.directInstaller = null
    }

    /** 供 JVM 单测使用 `FakeBackend` 测试调度、常量通道与替换行为 */
    internal constructor(
        backend: HookBackend,
        directInstaller: ((Constructor<*>, XposedInterface.Hooker) -> AutoCloseable)? = null,
    ) {
        this.module = null
        this.backend = backend
        this.environment = HookEnvironment.create(
            backend,
            MeguvizRefMemberResolver(),
            diagnosticsSink,
        )
        this.directInstaller = directInstaller
    }

    val backendId: String get() = backend.id()

    /** 返回来自 `BoundedDiagnosticsSink` 的诊断摘要；无事件时返回空串。 */
    fun diagnosticsSummary(): String {
        val events = diagnosticsSink.events()
        val dropped = diagnosticsSink.droppedCount()
        if (events.isEmpty() && dropped <= 0L) return ""
        return buildString {
            append("diagEvents=").append(events.size)
            if (dropped > 0L) append(", diagDropped=").append(dropped)
            val last = events.lastOrNull()
            if (last != null) {
                append(", last=").append(last.kind()).append(':').append(last.id().value())
                last.message()?.takeIf { it.isNotBlank() }?.let { append(" (").append(it).append(')') }
            }
        }
    }

    /** 安装零拷贝常量返回 Hook，走 MeguvizHook FusedConstantDispatchChannel / ConstantDispatchChannel */
    fun installConstant(id: String, method: Method, constantValue: Any?): AutoCloseable {
        val hookId = nextHookId(id, method)
        val spec = HookSpec.Builder(hookId, HookOwner.of(OWNER), TargetSpec.ofMember(method))
            .errorPolicy(if (module != null) ErrorPolicy.FRAMEWORK_PROTECTIVE else ErrorPolicy.PROPAGATE)
            .replaceConstant(constantValue)
            .build()
        return installSpec(hookId, spec)
    }

    /** 安装单阶段 Before Hook（支持可变入参与提前短路返回值），避免 AROUND 帧分配。 */
    fun installBefore(
        id: String,
        method: Method,
        access: ParameterAccess = ParameterAccess.MUTABLE_ARGS,
        callback: BeforeCallback,
    ): AutoCloseable {
        val hookId = nextHookId(id, method)
        val spec = HookSpec.Builder(hookId, HookOwner.of(OWNER), TargetSpec.ofMember(method))
            .access(access)
            .errorPolicy(if (module != null) ErrorPolicy.FRAMEWORK_PROTECTIVE else ErrorPolicy.PROPAGATE)
            .before(callback)
            .build()
        return installSpec(hookId, spec)
    }

    /** 安装单阶段 After Hook（默认使用零拷贝 `READ_ARGS_VIEW`），避免 AROUND 帧分配。 */
    fun installAfter(
        id: String,
        method: Method,
        access: ParameterAccess = ParameterAccess.READ_ARGS_VIEW,
        callback: AfterCallback,
    ): AutoCloseable {
        val hookId = nextHookId(id, method)
        val spec = HookSpec.Builder(hookId, HookOwner.of(OWNER), TargetSpec.ofMember(method))
            .access(access)
            .errorPolicy(if (module != null) ErrorPolicy.FRAMEWORK_PROTECTIVE else ErrorPolicy.PROPAGATE)
            .after(callback)
            .build()
        return installSpec(hookId, spec)
    }

    fun installMethod(
        id: String,
        method: Method,
        access: ParameterAccess = ParameterAccess.AROUND,
        callback: AroundCallback,
    ): AutoCloseable {
        val hookId = nextHookId(id, method)
        val spec = HookSpec.Builder(hookId, HookOwner.of(OWNER), TargetSpec.ofMember(method))
            .access(access)
            .errorPolicy(if (module != null) ErrorPolicy.FRAMEWORK_PROTECTIVE else ErrorPolicy.PROPAGATE)
            .around(callback)
            .build()
        return installSpec(hookId, spec)
    }

    private fun installSpec(hookId: HookId, spec: HookSpec): AutoCloseable {
        val registration = synchronized(lock) {
            val receipt = if (hookId in registrations) environment.replace(spec) else environment.install(spec)
            check(receipt.isInstalled) {
                "MeguvizHook install failed for ${hookId.value()}: ${receipt.status()} (${receipt.message()})"
            }
            val reg = checkNotNull(receipt.registration() ?: registrations[hookId])
            registrations[hookId] = reg
            reg
        }
        return AutoCloseable {
            synchronized(lock) {
                registrations.remove(hookId)
                runCatching { registration.close() }
            }
        }
    }

    fun installConstructor(id: String, constructor: Constructor<*>, hooker: XposedInterface.Hooker): AutoCloseable {
        val hookId = nextHookId(id, constructor)
        val closeable = synchronized(lock) {
            directHandles.remove(hookId)?.let { runCatching { it.close() } }
            val created = when {
                module != null -> {
                    val handle = module.hook(constructor)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(hooker)
                    AutoCloseable { runCatching { handle.unhook() } }
                }
                directInstaller != null -> directInstaller.invoke(constructor, hooker)
                else -> throw IllegalStateException("No constructor hook installer available")
            }
            directHandles[hookId] = created
            created
        }
        return AutoCloseable {
            synchronized(lock) {
                if (directHandles[hookId] === closeable) {
                    directHandles.remove(hookId)
                }
                runCatching { closeable.close() }
            }
        }
    }

    fun close() {
        synchronized(lock) {
            directHandles.values.forEach { runCatching { it.close() } }
            directHandles.clear()
            registrations.clear()
            runCatching { environment.close() }
        }
    }

    private fun nextHookId(base: String, target: Executable): HookId {
        val seq = synchronized(lock) { ++idSeq }
        val suffix = ":$seq"
        val rawPrefix = "$base:${target.declaringClass.name}.${target.name}"
        val maxPrefix = (MAX_HOOK_ID_LENGTH - suffix.length).coerceAtLeast(1)
        val normalized = buildString(minOf(rawPrefix.length, maxPrefix) + suffix.length) {
            for (i in 0 until minOf(rawPrefix.length, maxPrefix)) {
                val ch = rawPrefix[i]
                val allowed = ch in 'a'..'z' ||
                    ch in 'A'..'Z' ||
                    ch in '0'..'9' ||
                    ch == '.' ||
                    ch == '_' ||
                    ch == '-' ||
                    ch == ':' ||
                    ch == '/'
                append(if (allowed) ch else '_')
            }
            append(suffix)
        }
        return HookId.of(normalized)
    }

    companion object {
        private const val OWNER = "ssa"
        private const val MAX_HOOK_ID_LENGTH = 128
        private val codeEpoch = AtomicLong(1L)
        private val runtimes = ConcurrentHashMap<XposedModule, MeguvizHookRuntime>()

        fun getOrCreate(module: XposedModule, processName: String, classLoader: ClassLoader): MeguvizHookRuntime =
            runtimes.computeIfAbsent(module) { MeguvizHookRuntime(module, processName, classLoader) }

        fun prepareGenerationReset() {
            codeEpoch.incrementAndGet()
            ReflectCache.clear()
            SplashBitmapInfoFactory.clear()
            clearMemberLookupCache()
        }

        /**
         * API 102 热重载后清理旧代句柄：通过 [LibXposed102ReloadSession] 接管并释放未采用句柄，
         * 相比直接遍历 unhook 能保留 102 重载会话状态与异常隔离。
         */
        fun cleanupReloadedHandles(
            module: XposedModule,
            processName: String,
            classLoader: ClassLoader,
            param: XposedModuleInterface.HotReloadedParam,
        ) {
            prepareGenerationReset()
            if (module.apiVersion < XposedInterface.API_102) return
            val tempContext = LibXposed102Context(processName, classLoader, codeEpoch.get())
            val tempBackend = LibXposed102Backend(module, tempContext)
            runCatching {
                LibXposed102ReloadSession(tempBackend, param).use { session ->
                    XMLog.i { "[Reload] releasing ${session.oldHandles().size} old hook handles via LibXposed102ReloadSession" }
                }
            }.onFailure { e ->
                XMLog.w { "[Reload] LibXposed102ReloadSession fallback unhook: ${e.message}" }
                param.oldHookHandles.forEach { runCatching { it.unhook() } }
            }
        }
    }
}

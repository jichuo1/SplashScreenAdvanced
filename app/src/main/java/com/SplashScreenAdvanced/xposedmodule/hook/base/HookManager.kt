package com.SplashScreenAdvanced.xposedmodule.hook.base

import com.SplashScreenAdvanced.xposedmodule.data.preference.PreferenceKey
import com.SplashScreenAdvanced.xposedmodule.hook.modern.MeguvizHookRuntime
import com.SplashScreenAdvanced.xposedmodule.hook.utils.RemotePreferences.observe
import com.SplashScreenAdvanced.xposedmodule.utils.XMLog
import io.github.jichuo1.meguviz.hook.api.ParameterAccess
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Constructor
import java.lang.reflect.Executable
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap

/**
 * 统一的成员 Hook 管理器：
 * - [replaceConstant] 走 `MeguvizHook 1.2.0` 的 `FusedConstantDispatchChannel` / `ConstantDispatchChannel`；
 * - Method Hook 经 `HookEnvironment` 安装；Constructor Hook 经受保护直链安装（保留 `thisObject`）；
 * - [bindInstallToggle] 允许单开关成员在关闭态零 trampoline 常驻开销。
 */
class HookManager(
    private val createCondition: Boolean = true,
    val name: String = "",
    block: () -> Executable?,
) {
    companion object {
        var defaultExecCondition: (() -> Boolean) = { false }
        private const val HOOK_ERROR_LOG_LIMIT = 3
        private val NO_CONSTANT = Any()
    }

    var member: Executable? = null
        private set

    private var hookCloseable: AutoCloseable? = null

    var isToggleBound = false
        private set

    internal val isInstalled: Boolean
        get() = synchronized(installLock) { hookCloseable != null }

    private val installLock = Any()

    private val beforeHooks = mutableListOf<HookParam.() -> Unit>()
    private val afterHooks = mutableListOf<HookParam.() -> Unit>()
    private var replaceHook: (HookParam.() -> Any?)? = null
    private var constantReplacement: Any? = NO_CONSTANT

    private val hasConstantReplacement get() = constantReplacement !== NO_CONSTANT
    private val hasReplaceHook get() = replaceHook != null
    private val hasBeforeHooks get() = beforeHooks.isNotEmpty()
    private val hasAfterHooks get() = afterHooks.isNotEmpty()

    init {
        if (createCondition) try {
            member = block()
        } catch (e: Throwable) {
            XMLog.e(e)
        }
    }

    val returnType get() = (member as? Method)?.returnType

    fun addBeforeHook(execCondition: (() -> Boolean) = { defaultExecCondition() }, block: HookParam.() -> Unit): HookManager {
        beforeHooks += { if (execCondition()) block() }
        return this
    }

    fun addAfterHook(execCondition: (() -> Boolean) = { defaultExecCondition() }, block: HookParam.() -> Unit): HookManager {
        afterHooks += { if (execCondition()) block() }
        return this
    }

    fun addReplaceHook(
        execCondition: (() -> Boolean) = { defaultExecCondition() },
        block: HookParam.() -> Any?,
    ): HookManager {
        replaceHook = { if (execCondition()) block() else callOriginal() }
        return this
    }

    /** 安装零分配常量返回通道（无调试日志副作用、且始终生效时使用） */
    fun replaceConstant(value: Any?): HookManager {
        constantReplacement = value
        return this
    }

    private val hookErrorCounts = ConcurrentHashMap<Any, Int>()

    private fun canLogHookError(key: Any): Boolean {
        val count = (hookErrorCounts[key] ?: 0) + 1
        hookErrorCounts[key] = count
        return count <= HOOK_ERROR_LOG_LIMIT
    }

    private fun invokeIsolated(hook: HookParam.() -> Unit, param: HookParam) {
        try {
            hook(param)
        } catch (e: Throwable) {
            if (canLogHookError(hook)) XMLog.e(e)
        }
    }

    private fun dispatchParam(param: HookParam): Any? {
        if (hasReplaceHook) {
            param.phase = HookParam.Phase.REPLACE
            return try {
                replaceHook!!.invoke(param)
            } catch (e: Throwable) {
                if (canLogHookError(replaceHook!!)) XMLog.e(e)
                if (param.originalCalled) param.result else param.callOriginal()
            }
        }

        param.phase = HookParam.Phase.BEFORE
        for (hook in beforeHooks) {
            invokeIsolated(hook, param)
            if (param.intercepted) break
        }
        val skipOriginal = param.intercepted

        param.phase = HookParam.Phase.AFTER
        var capturedThrowable: Throwable? = null
        try {
            if (!skipOriginal) {
                val res = param.proceedOriginal()
                param.result = res
                param.resultModifiedInAfter = false
            }
        } catch (t: Throwable) {
            capturedThrowable = t
        } finally {
            for (hook in afterHooks) invokeIsolated(hook, param)
        }

        if (capturedThrowable != null && !param.resultModifiedInAfter) {
            throw capturedThrowable
        }
        return param.result
    }

    fun startHook(module: XposedModule) {
        val m = member ?: return
        val runtime = MeguvizHookRuntime.getOrCreate(
            module = module,
            processName = m.declaringClass.classLoader?.let { "host" } ?: "system",
            classLoader = m.declaringClass.classLoader ?: ClassLoader.getSystemClassLoader(),
        )
        startHook(runtime)
    }

    fun startHook(runtime: MeguvizHookRuntime) {
        synchronized(installLock) {
            if (hookCloseable != null) return
            val m = member ?: return
            if (hasConstantReplacement && (hasBeforeHooks || hasAfterHooks || hasReplaceHook)) {
                XMLog.w { "Conflict: replaceConstant 与回调并存，忽略其它回调。成员: ${m.declaringClass.name}#${m.name}" }
            } else if (hasReplaceHook && (hasBeforeHooks || hasAfterHooks)) {
                XMLog.w { "Conflict: ReplaceHook 与 Before/After 不应共存，before/after 将被忽略。成员: ${m.declaringClass.name}#${m.name}" }
            }
            val hookName = name.ifEmpty { "${m.declaringClass.simpleName}.${m.name}" }
            try {
                hookCloseable = when {
                    m is Method && hasConstantReplacement && !hasBeforeHooks && !hasAfterHooks && !hasReplaceHook -> {
                        runtime.installConstant(hookName, m, constantReplacement)
                    }
                    m is Method && !hasReplaceHook && !hasBeforeHooks && hasAfterHooks -> {
                        runtime.installAfter(hookName, m, ParameterAccess.READ_ARGS_VIEW) { inv, res ->
                            val param = HookParam(inv)
                            param.phase = HookParam.Phase.AFTER
                            if (res.hasThrown()) {
                                param.originalThrowable = res.getThrowable()
                            } else {
                                param.result = res.getResult()
                                param.resultModifiedInAfter = false
                            }
                            for (hook in afterHooks) invokeIsolated(hook, param)
                            if (param.resultModifiedInAfter) {
                                res.setResult(param.result)
                            }
                        }
                    }
                    m is Method && !hasReplaceHook && hasBeforeHooks && !hasAfterHooks -> {
                        runtime.installBefore(hookName, m, ParameterAccess.MUTABLE_ARGS) { inv ->
                            val param = HookParam(inv)
                            param.phase = HookParam.Phase.BEFORE
                            for (hook in beforeHooks) {
                                invokeIsolated(hook, param)
                                if (param.intercepted) break
                            }
                            if (param.intercepted) {
                                inv.setEarlyResult(param.result)
                            }
                        }
                    }
                    m is Method -> {
                        runtime.installMethod(hookName, m) { inv ->
                            val param = HookParam(inv)
                            if (hasReplaceHook) {
                                val value = dispatchParam(param)
                                inv.setEarlyResult(value)
                                return@installMethod
                            }
                            param.phase = HookParam.Phase.BEFORE
                            for (hook in beforeHooks) {
                                invokeIsolated(hook, param)
                                if (param.intercepted) break
                            }
                            if (param.intercepted) {
                                param.phase = HookParam.Phase.AFTER
                                for (hook in afterHooks) invokeIsolated(hook, param)
                                inv.setEarlyResult(param.result)
                                return@installMethod
                            }
                            param.phase = HookParam.Phase.AFTER
                            var originalFailed: Throwable? = null
                            try {
                                val res = param.proceedOriginal()
                                param.result = res
                                param.resultModifiedInAfter = false
                            } catch (t: Throwable) {
                                originalFailed = t
                            } finally {
                                for (hook in afterHooks) invokeIsolated(hook, param)
                            }
                            if (param.resultModifiedInAfter) {
                                inv.setEarlyResult(param.result)
                            }
                            // else: frame.proceedOutcome() 已保存精确的返回值或原始异常
                        }
                    }
                    m is Constructor<*> -> {
                        runtime.installConstructor(hookName, m, object : XposedInterface.Hooker {
                            override fun intercept(chain: XposedInterface.Chain): Any? {
                                if (hasConstantReplacement && !hasBeforeHooks && !hasAfterHooks && !hasReplaceHook) {
                                    return constantReplacement
                                }
                                return dispatchParam(HookParam(chain))
                            }
                        })
                    }
                    else -> null
                }
            } catch (e: Throwable) {
                XMLog.e(e)
            }
        }
    }

    /** 移除已安装的 hook（未安装时无操作） */
    fun unhook() {
        synchronized(installLock) {
            runCatching { hookCloseable?.close() }
            hookCloseable = null
        }
    }

    fun bindInstallToggle(
        module: XposedModule,
        vararg keys: PreferenceKey<Boolean>,
        condition: () -> Boolean,
    ): HookManager {
        isToggleBound = true
        if (member == null) return this
        val apply = { if (condition()) startHook(module) else unhook() }
        keys.forEach { key -> key.observe(fireImmediately = false) { apply() } }
        apply()
        return this
    }
}

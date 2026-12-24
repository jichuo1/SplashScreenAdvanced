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

/** 统一成员 Hook 管理器（常量通道 / 单阶段 Before / 单阶段 After / Around / Constructor / 按开关热挂卸）。 */
class HookManager(
    createCondition: Boolean = true,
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
    private val hookErrorCounts = ConcurrentHashMap<Any, Int>()

    private val hasConstantReplacement get() = constantReplacement !== NO_CONSTANT
    private val hasReplaceHook get() = replaceHook != null
    private val hasBeforeHooks get() = beforeHooks.isNotEmpty()
    private val hasAfterHooks get() = afterHooks.isNotEmpty()

    init {
        if (createCondition) runCatching { member = block() }.onFailure { XMLog.e(it) }
    }

    val returnType get() = (member as? Method)?.returnType

    fun addBeforeHook(execCondition: () -> Boolean = { defaultExecCondition() }, block: HookParam.() -> Unit): HookManager = apply {
        beforeHooks += { if (execCondition()) block() }
    }

    fun addAfterHook(execCondition: () -> Boolean = { defaultExecCondition() }, block: HookParam.() -> Unit): HookManager = apply {
        afterHooks += { if (execCondition()) block() }
    }

    fun addReplaceHook(execCondition: () -> Boolean = { defaultExecCondition() }, block: HookParam.() -> Any?): HookManager = apply {
        replaceHook = { if (execCondition()) block() else callOriginal() }
    }

    fun replaceConstant(value: Any?): HookManager = apply { constantReplacement = value }

    private fun canLogHookError(key: Any): Boolean =
        ((hookErrorCounts[key] ?: 0) + 1).also { hookErrorCounts[key] = it } <= HOOK_ERROR_LOG_LIMIT

    private fun invokeIsolated(hook: HookParam.() -> Unit, param: HookParam) {
        try {
            hook(param)
        } catch (e: Throwable) {
            if (canLogHookError(hook)) XMLog.e(e)
        }
    }

    private fun runBefore(param: HookParam) {
        param.phase = HookParam.Phase.BEFORE
        for (hook in beforeHooks) {
            invokeIsolated(hook, param)
            if (param.intercepted) break
        }
    }

    private fun runAfter(param: HookParam) {
        param.phase = HookParam.Phase.AFTER
        for (hook in afterHooks) invokeIsolated(hook, param)
    }

    private fun dispatchReplace(param: HookParam): Any? {
        param.phase = HookParam.Phase.REPLACE
        val hook = replaceHook!!
        return try {
            hook(param)
        } catch (e: Throwable) {
            if (canLogHookError(hook)) XMLog.e(e)
            when {
                !param.originalCalled -> param.callOriginal()
                param.hasResult -> param.result
                else -> param.originalResult
            }
        }
    }

    private fun dispatchFull(param: HookParam, rethrowOriginal: Boolean): Any? {
        if (hasReplaceHook) return dispatchReplace(param)
        runBefore(param)
        if (param.intercepted) {
            runAfter(param)
            return param.result
        }
        var captured: Throwable? = null
        try {
            param.result = param.proceedOriginal()
            param.resultModifiedInAfter = false
        } catch (t: Throwable) {
            captured = t
        } finally {
            runAfter(param)
        }
        if (rethrowOriginal && captured != null && !param.resultModifiedInAfter) throw captured
        return param.result
    }

    fun startHook(module: XposedModule) {
        val m = member ?: return
        val cl = m.declaringClass.classLoader
        startHook(MeguvizHookRuntime.getOrCreate(module, if (cl != null) "host" else "system", cl ?: ClassLoader.getSystemClassLoader()))
    }

    fun startHook(runtime: MeguvizHookRuntime) {
        synchronized(installLock) {
            if (hookCloseable != null) return
            val m = member ?: return
            if (hasConstantReplacement && (hasBeforeHooks || hasAfterHooks || hasReplaceHook)) {
                XMLog.w { "Conflict: replaceConstant 与回调并存，优先执行回调并忽略 replaceConstant。成员: ${m.declaringClass.name}#${m.name}" }
            } else if (hasReplaceHook && (hasBeforeHooks || hasAfterHooks)) {
                XMLog.w { "Conflict: ReplaceHook 与 Before/After 不应共存，before/after 将被忽略。成员: ${m.declaringClass.name}#${m.name}" }
            }
            val hookName = name.ifEmpty { "${m.declaringClass.simpleName}.${m.name}" }
            runCatching {
                hookCloseable = when {
                    m is Method && hasConstantReplacement && !hasBeforeHooks && !hasAfterHooks && !hasReplaceHook ->
                        runtime.installConstant(hookName, m, constantReplacement)
                    m is Method && !hasReplaceHook && !hasBeforeHooks && hasAfterHooks ->
                        runtime.installAfter(hookName, m, ParameterAccess.READ_ARGS_VIEW) { inv, res ->
                            val param = HookParam(inv)
                            if (res.hasThrown()) param.originalThrowable = res.getThrowable()
                            else {
                                param.result = res.getResult()
                                param.resultModifiedInAfter = false
                            }
                            runAfter(param)
                            if (param.resultModifiedInAfter) res.setResult(param.result)
                        }
                    m is Method && !hasReplaceHook && hasBeforeHooks && !hasAfterHooks ->
                        runtime.installBefore(hookName, m, ParameterAccess.MUTABLE_ARGS) { inv ->
                            val param = HookParam(inv)
                            runBefore(param)
                            if (param.intercepted) inv.setEarlyResult(param.result)
                        }
                    m is Method ->
                        runtime.installMethod(hookName, m) { inv ->
                            val param = HookParam(inv)
                            val value = dispatchFull(param, rethrowOriginal = false)
                            if (hasReplaceHook || param.intercepted || param.resultModifiedInAfter) {
                                inv.setEarlyResult(value)
                            }
                        }
                    m is Constructor<*> ->
                        runtime.installConstructor(hookName, m, object : XposedInterface.Hooker {
                            override fun intercept(chain: XposedInterface.Chain): Any? =
                                if (hasConstantReplacement && !hasBeforeHooks && !hasAfterHooks && !hasReplaceHook) {
                                    constantReplacement
                                } else {
                                    dispatchFull(HookParam(chain), rethrowOriginal = true)
                                }
                        })
                    else -> null
                }
            }.onFailure { XMLog.e(it) }
        }
    }

    fun unhook() {
        synchronized(installLock) {
            try { hookCloseable?.close() } catch (_: Throwable) {}
            hookCloseable = null
        }
    }

    fun bindInstallToggle(
        module: XposedModule,
        vararg keys: PreferenceKey<Boolean>,
        condition: () -> Boolean,
    ): HookManager = apply {
        isToggleBound = true
        if (member == null) return this
        val apply = { if (condition()) startHook(module) else unhook() }
        keys.forEach { it.observe(fireImmediately = false) { apply() } }
        apply()
    }
}

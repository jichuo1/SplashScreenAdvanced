package com.SplashScreenAdvanced.xposedmodule.hook.base

import io.github.jichuo1.meguviz.hook.api.AroundInvocation
import io.github.jichuo1.meguviz.hook.api.CallOutcome
import io.github.jichuo1.meguviz.hook.api.HookInvocation
import io.github.jichuo1.meguviz.hook.api.MutableArgsInvocation
import io.github.jichuo1.meguviz.hook.api.ReadArgsInvocation
import io.github.libxposed.api.XposedInterface

/**
 * Hook 回调作用域，兼容 `MeguvizHook` (`HookInvocation` / `ReadArgsInvocation` /
 * `MutableArgsInvocation` / `AroundInvocation`) 与构造器直链 (`XposedInterface.Chain`)。
 *
 * 读取单个参数尽量使用 [argOrNull] / [args]`(index)`，避免在只读路径触发整组实参拷贝；
 * 仅在修改参数或显式访问 [args] 数组时才会按需物化副本。
 */
class HookParam private constructor(
    private val invocation: HookInvocation?,
    private val chain: XposedInterface.Chain?,
) {
    private val readArgs: ReadArgsInvocation? = invocation as? ReadArgsInvocation
    private val mutableInvocation: MutableArgsInvocation? = invocation as? MutableArgsInvocation
    private val around: AroundInvocation? = invocation as? AroundInvocation

    internal constructor(invocation: HookInvocation) : this(invocation, null)
    internal constructor(chain: XposedInterface.Chain) : this(null, chain)

    internal enum class Phase { BEFORE, AFTER, REPLACE }

    internal var phase: Phase = Phase.BEFORE
    internal var intercepted: Boolean = false

    /** 被 Hook 方法/构造器的 this 对象（静态方法为 null） */
    val instance: Any?
        get() = if (invocation != null) invocation.thisObject() else chain!!.thisObject

    val argCount: Int
        get() = readArgs?.argumentCount() ?: chain?.args?.size ?: 0

    fun argOrNull(index: Int): Any? {
        val a = mutableArgs
        if (a != null) return if (index in a.indices) a[index] else null
        readArgs?.let { ra ->
            return if (index in 0 until ra.argumentCount()) ra.getArgument(index) else null
        }
        return chain?.args?.getOrNull(index)
    }

    internal fun setArg(index: Int, value: Any?) {
        val mut = mutableInvocation
        if (mut != null) {
            mut.setArgument(index, value)
            mutableArgs?.let { if (index in it.indices) it[index] = value }
        } else if (invocation != null) {
            throw UnsupportedOperationException("Cannot mutate args on read-only hook invocation")
        } else {
            args[index] = value
        }
    }

    // 可变入参副本：仅在显式访问 `args` 属性或构造器链写参数时按需物化
    private var mutableArgs: Array<Any?>? = null
    val args: Array<Any?>
        get() = mutableArgs ?: run {
            val copy = readArgs?.let { ra ->
                Array(ra.argumentCount()) { idx -> ra.getArgument(idx) }
            } ?: chain?.args?.toTypedArray() ?: emptyArray()
            mutableArgs = copy
            copy
        }

    fun args(index: Int): ArgAccessor = ArgAccessor(this, index)

    var result: Any? = null
        set(value) {
            field = value
            hasResult = true
            resultModifiedInAfter = (phase == Phase.AFTER)
            if (phase == Phase.BEFORE) intercepted = true
        }
    internal var hasResult: Boolean = false
    internal var resultModifiedInAfter: Boolean = false
    internal var originalThrowable: Throwable? = null

    /** 拦截原方法并将返回值设为 true/false/null（仅 before 阶段有"拦截"含义） */
    fun resultTrue() { result = true }
    fun resultFalse() { result = false }
    fun resultNull() { result = null }

    /**
     * 原方法是否已被调用过，供 replace 回调抛异常时避免副作用执行两次。
     */
    internal var originalCalled: Boolean = false
        private set

    /** 调用原方法（replace 场景使用）。会带上可能被修改过的实参 */
    fun callOriginal(): Any? {
        originalCalled = true
        if (around != null) {
            val outcome = around.proceed()
            return when (outcome.state()) {
                CallOutcome.State.RETURNED -> outcome.value()
                CallOutcome.State.THREW -> throw outcome.throwable()
                else -> null
            }
        }
        val c = chain ?: throw UnsupportedOperationException("Original invocation unavailable in single-phase hook")
        val a = mutableArgs
        return if (a != null) c.proceed(a) else c.proceed()
    }

    internal fun proceedOriginal(): Any? {
        originalCalled = true
        if (around != null) {
            val outcome = around.proceed()
            return when (outcome.state()) {
                CallOutcome.State.RETURNED -> outcome.value()
                CallOutcome.State.THREW -> {
                    originalThrowable = outcome.throwable()
                    throw outcome.throwable()
                }
                else -> null
            }
        }
        val c = chain ?: throw UnsupportedOperationException("Original invocation unavailable in single-phase hook")
        val a = mutableArgs
        return try {
            if (a != null) c.proceed(a) else c.proceed()
        } catch (t: Throwable) {
            originalThrowable = t
            throw t
        }
    }

    class ArgAccessor internal constructor(private val param: HookParam, private val index: Int) {
        fun any(): Any? = param.argOrNull(index)
        fun string(): String = param.argOrNull(index) as String
        fun stringOrNull(): String? = param.argOrNull(index) as? String
        fun boolean(): Boolean = param.argOrNull(index) as Boolean
        fun int(): Int = param.argOrNull(index) as Int
        fun long(): Long = param.argOrNull(index) as Long
        fun set(value: Any?) = param.setArg(index, value)
    }
}

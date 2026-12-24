package com.SplashScreenAdvanced.xposedmodule.hook.base

import io.github.jichuo1.meguviz.hook.api.AroundInvocation
import io.github.jichuo1.meguviz.hook.api.CallOutcome
import io.github.jichuo1.meguviz.hook.api.HookInvocation
import io.github.jichuo1.meguviz.hook.api.MutableArgsInvocation
import io.github.jichuo1.meguviz.hook.api.ReadArgsInvocation
import io.github.libxposed.api.XposedInterface

/** Hook 回调作用域，兼容 `MeguvizHook` 与构造器直链 (`XposedInterface.Chain`)，按需物化实参副本。 */
class HookParam private constructor(
    private val invocation: HookInvocation?,
    private val chain: XposedInterface.Chain?,
) {
    private val readArgs = invocation as? ReadArgsInvocation
    private val mutableInvocation = invocation as? MutableArgsInvocation
    private val around = invocation as? AroundInvocation

    internal constructor(invocation: HookInvocation) : this(invocation, null)
    internal constructor(chain: XposedInterface.Chain) : this(null, chain)

    internal enum class Phase { BEFORE, AFTER, REPLACE }

    internal var phase: Phase = Phase.BEFORE
    internal var intercepted: Boolean = false
    internal var hasResult: Boolean = false
    internal var resultModifiedInAfter: Boolean = false
    internal var originalThrowable: Throwable? = null
    internal var originalResult: Any? = null
    internal var originalCalled: Boolean = false
        private set

    val instance: Any? get() = if (invocation != null) invocation.thisObject() else chain!!.thisObject
    val argCount: Int get() = readArgs?.argumentCount() ?: chain?.args?.size ?: 0

    private var mutableArgs: Array<Any?>? = null
    val args: Array<Any?>
        get() = mutableArgs ?: (readArgs?.let { ra -> Array(ra.argumentCount()) { ra.getArgument(it) } }
            ?: chain?.args?.toTypedArray() ?: emptyArray()).also { mutableArgs = it }

    fun argOrNull(index: Int): Any? {
        mutableArgs?.let { return it.getOrNull(index) }
        readArgs?.let { return if (index in 0 until it.argumentCount()) it.getArgument(index) else null }
        return chain?.args?.getOrNull(index)
    }

    internal fun setArg(index: Int, value: Any?) {
        val mut = mutableInvocation
        when {
            mut != null -> {
                mut.setArgument(index, value)
                mutableArgs?.let { if (index in it.indices) it[index] = value }
            }
            invocation != null -> throw UnsupportedOperationException("Cannot mutate args on read-only hook invocation")
            else -> args[index] = value
        }
    }

    fun args(index: Int): ArgAccessor = ArgAccessor(this, index)

    var result: Any? = null
        set(value) {
            field = value
            hasResult = true
            resultModifiedInAfter = (phase == Phase.AFTER)
            if (phase == Phase.BEFORE) intercepted = true
        }

    fun resultTrue() { result = true }
    fun resultFalse() { result = false }
    fun resultNull() { result = null }

    fun callOriginal(): Any? = invokeOriginal(recordThrowable = false)
    internal fun proceedOriginal(): Any? = invokeOriginal(recordThrowable = true)

    private fun invokeOriginal(recordThrowable: Boolean): Any? {
        originalCalled = true
        around?.let { a ->
            val outcome = a.proceed()
            return when (outcome.state()) {
                CallOutcome.State.RETURNED -> outcome.value().also { originalResult = it }
                CallOutcome.State.THREW -> {
                    val t = outcome.throwable()
                    if (recordThrowable) originalThrowable = t
                    throw t
                }
                else -> null
            }
        }
        val c = chain ?: throw UnsupportedOperationException("Original invocation unavailable in single-phase hook")
        val a = mutableArgs
        return try {
            (if (a != null) c.proceed(a) else c.proceed()).also { originalResult = it }
        } catch (t: Throwable) {
            if (recordThrowable) originalThrowable = t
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

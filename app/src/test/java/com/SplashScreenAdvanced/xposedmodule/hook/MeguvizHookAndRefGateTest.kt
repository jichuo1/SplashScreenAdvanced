package com.SplashScreenAdvanced.xposedmodule.hook

import com.SplashScreenAdvanced.xposedmodule.hook.base.HookManager
import com.SplashScreenAdvanced.xposedmodule.hook.modern.MeguvizHookRuntime
import com.SplashScreenAdvanced.xposedmodule.hook.utils.DexHostQueries
import com.SplashScreenAdvanced.xposedmodule.hook.utils.classOf
import io.github.jichuo1.meguviz.hook.api.BackendCapabilities
import io.github.jichuo1.meguviz.hook.api.ParameterAccess
import io.github.jichuo1.meguviz.hook.core.BoundPlan
import io.github.jichuo1.meguviz.hook.core.DispatchChannel
import io.github.jichuo1.meguviz.hook.core.spi.BackendContext
import io.github.jichuo1.meguviz.hook.core.spi.BackendHandle
import io.github.jichuo1.meguviz.hook.core.spi.HookBackend
import io.github.jichuo1.meguviz.hook.testing.ContractOracle
import io.github.jichuo1.meguviz.hook.testing.FakeBackend
import io.github.jichuo1.meguviz.hook.testing.Fixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import com.SplashScreenAdvanced.xposedmodule.hook.utils.clearMemberLookupCache
import com.SplashScreenAdvanced.xposedmodule.hook.utils.findConstructor
import com.SplashScreenAdvanced.xposedmodule.hook.utils.findField
import com.SplashScreenAdvanced.xposedmodule.hook.utils.findMethod
import com.SplashScreenAdvanced.xposedmodule.hook.utils.getValueFrom
import com.SplashScreenAdvanced.xposedmodule.hook.utils.makeAccessible
import com.SplashScreenAdvanced.xposedmodule.hook.utils.requireField
import com.SplashScreenAdvanced.xposedmodule.hook.utils.toClass
import com.SplashScreenAdvanced.xposedmodule.hook.utils.toClassOrNull
import com.SplashScreenAdvanced.xposedmodule.hook.utils.withMemberLookupBatch

open class LookupBase {
    @Suppress("unused")
    private val baseField = 7

    @Suppress("unused")
    fun inherited(): Int = 0
}

@Suppress("unused", "UNUSED_PARAMETER")
class LookupTarget() : LookupBase() {
    private val secret = "hidden"

    constructor(a: Int, b: String) : this()

    fun alpha(): Int = 1
    fun alpha(x: Int): Int = x
    fun alpha(a: String, b: String): String = a + b
    private fun beta(a: String, b: Boolean, c: Float): String = a
    fun gamma(a: Int, b: Int, c: Int): Int = a
}

class NestedHookHost {
    class VeryLongNestedSplashScreenViewBuilderClassNameForOemRomCompatibilityCheck {
        @Suppress("unused")
        fun ping(value: Int): Int = value + 1
    }
}

class MeguvizHookAndRefGateTest {
    private val target = LookupTarget::class.java

    // ---------- MeguvizHook Runtime & FakeBackend Contracts ----------

    @Test
    fun hookIdSanitizesNestedClassNamesAndLongRomSymbols() {
        val backend = FakeBackend.create()
        val method = NestedHookHost.VeryLongNestedSplashScreenViewBuilderClassNameForOemRomCompatibilityCheck::class.java
            .getDeclaredMethod("ping", Int::class.javaPrimitiveType)
        val instance = NestedHookHost.VeryLongNestedSplashScreenViewBuilderClassNameForOemRomCompatibilityCheck()
        backend.onTarget(method) { _, args -> (args[0] as Int) + 1 }

        val runtime = MeguvizHookRuntime(backend)
        val manager = HookManager(name = "very.long.${"x".repeat(120)}#nested") { method }
            .replaceConstant(77)
        assertFalse(manager.isInstalled)
        manager.startHook(runtime)

        assertTrue(manager.isInstalled)
        assertTrue(backend.isHooked(method))
        assertEquals(77, backend.call(method, instance, 5))
        manager.unhook()
        assertFalse(manager.isInstalled)
        runtime.close()
    }

    @Test
    fun hookManagerAroundZeroCopyArgsAndAfterResultModificationFollowContract() {
        val backend = FakeBackend.create()
        val addMethod = Fixtures::class.java.getDeclaredMethod(
            "add",
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
        )
        backend.onTarget(addMethod) { _, args -> (args[0] as Int) + (args[1] as Int) }

        val runtime = MeguvizHookRuntime(backend)
        var observedArg0 = -1
        var afterRan = false
        val manager = HookManager(name = "gate.add") { addMethod }
            .addBeforeHook({ true }) {
                observedArg0 = argOrNull(0) as Int
            }
            .addAfterHook({ true }) {
                afterRan = true
                result = (result as Int) * 10
            }
        manager.startHook(runtime)

        val actual = backend.call(addMethod, null, 2, 3)
        val expected = ContractOracle.aroundProceeds()
        assertEquals(50, actual)
        assertEquals(2, observedArg0)
        assertEquals(expected.originalCalls(), backend.originalCallCount(addMethod))
        assertTrue(afterRan)
        // FakeBackend materializes Object[] once to invoke OriginalBehavior on proceed(); before-hook argOrNull(0) adds 0 extra copies.
        assertEquals(1, backend.argumentMaterializationCount())

        manager.unhook()
        assertFalse(backend.isHooked(addMethod))
        assertEquals(7, backend.call(addMethod, null, 3, 4))
        runtime.close()
    }

    @Test
    fun hookManagerEarlyReturnSkipsOriginalAndRunsAfterHooks() {
        val backend = FakeBackend.create()
        val concatMethod = Fixtures::class.java.getDeclaredMethod(
            "concat",
            String::class.java,
            String::class.java,
        )
        backend.onTarget(concatMethod) { _, args -> "${args[0]}${args[1]}" }

        val runtime = MeguvizHookRuntime(backend)
        var afterSawResult: Any? = null
        val manager = HookManager(name = "gate.concat") { concatMethod }
            .addBeforeHook({ true }) {
                result = "intercepted"
            }
            .addAfterHook({ true }) {
                afterSawResult = result
            }
        manager.startHook(runtime)

        val actual = backend.call(concatMethod, null, "a", "b")
        val expected = ContractOracle.earlyReturn()
        assertEquals("intercepted", actual)
        assertEquals("intercepted", afterSawResult)
        assertEquals(expected.originalCalls(), backend.originalCallCount(concatMethod))
        assertEquals(expected.afterCallbacksRan(), afterSawResult != null)
        assertEquals(0, backend.argumentMaterializationCount())

        runtime.close()
    }

    @Test
    fun replaceConstantInstallsFusedConstantChannelWithoutCallingOriginal() {
        val backend = FakeBackend.create()
        val noArgsMethod = Fixtures::class.java.getDeclaredMethod("noArguments")
        backend.onTarget(noArgsMethod) { _, _ -> 100L }

        val runtime = MeguvizHookRuntime(backend)
        val manager = HookManager(name = "gate.constant") { noArgsMethod }
            .replaceConstant(42L)
        manager.startHook(runtime)

        assertTrue(backend.isHooked(noArgsMethod))
        assertEquals(42L, backend.call(noArgsMethod, null))
        assertEquals(0, backend.originalCallCount(noArgsMethod))
        assertEquals(0, backend.argumentMaterializationCount())

        manager.unhook()
        assertEquals(100L, backend.call(noArgsMethod, null))
        runtime.close()
    }

    // ---------- DexMeguviz QueryIR v1 Rule Compilation ----------

    @Test
    fun allDexHostQueryRulesCompileToValidQueryIrJson() {
        val rules = DexHostQueries.allStaticRules()
        assertEquals(12, rules.size)
        assertEquals(rules.size, rules.map { it.id }.toSet().size)
        rules.forEach { rule ->
            assertTrue("Rule ${rule.id} must have at least one branch", rule.branches.isNotEmpty())
            rule.branches.forEach { branch ->
                val json = branch.toQueryIrJson()
                assertTrue("Empty QueryIR JSON for ${rule.id}", json.isNotBlank())
                assertTrue("Expected QueryIR v1 schema in $json", json.contains("\"schema_version\":1"))
                assertTrue("Expected QueryIR v1 enumerate intent in $json", json.contains("\"intent\":\"enumerate\""))
            }
        }
    }

    // ---------- MeguvizRef MemberLookup & Batch Scope ----------

    @Test
    fun methodByNameOnly() {
        assertEquals("alpha", target.findMethod { name = "alpha" }?.name)
    }

    @Test
    fun exactParameterCountSelectsTheOverload() {
        assertEquals(1, target.findMethod { name = "alpha"; parameterCount = 1 }?.parameterCount)
        assertEquals(2, target.findMethod { name = "alpha"; parameterCount = 2 }?.parameterCount)
    }

    @Test
    fun exactParametersMapKotlinPrimitives() {
        val single = target.findMethod { name = "alpha"; parameters(Int::class) }
        assertEquals(listOf(Int::class.javaPrimitiveType), single?.parameterTypes?.toList())

        val privateOne = target.findMethod { name = "beta"; parameters(String::class, Boolean::class, Float::class) }
        assertNotNull(privateOne)
        assertEquals(String::class.java, privateOne?.returnType)
    }

    @Test
    fun emptyParametersPicksTheNoArgOverload() {
        assertEquals(0, target.findMethod { name = "alpha"; emptyParameters() }?.parameterCount)
    }

    @Test
    fun countPredicateFiltersAfterTheNameQuery() {
        val method = target.findMethod { name = "alpha"; parameterCount { it >= 2 } }
        assertEquals(2, method?.parameterCount)
        assertNull(target.findMethod { name = "alpha"; parameterCount { it > 5 } })
    }

    @Test
    fun parameterPredicateSeesTheDeclaredTypes() {
        val method = target.findMethod {
            name = "alpha"
            parameters { types -> types.size == 2 && types.all { it == String::class.java } }
        }
        assertEquals(2, method?.parameterCount)
        assertNull(target.findMethod { name = "alpha"; parameters { types -> java.lang.Long.TYPE in types } })
    }

    @Test
    fun missingMemberIsNull() {
        assertNull(target.findMethod { name = "doesNotExist" })
        assertNull(target.findField { name = "doesNotExist" })
    }

    @Test
    fun declaredOnlyByDefaultAndSuperclassesOnRequest() {
        assertNull(target.findMethod { name = "inherited" })
        assertEquals(LookupBase::class.java, target.findMethod(superclasses = true) { name = "inherited" }?.declaringClass)
        assertNull(target.findField { name = "baseField" })
        assertEquals(LookupBase::class.java, target.findField(superclasses = true) { name = "baseField" }?.declaringClass)
    }

    @Test
    fun constructorsWithAndWithoutFilters() {
        assertNotNull(target.findConstructor())
        assertEquals(2, target.findConstructor { parameterCount = 2 }?.parameterCount)
        assertEquals(2, target.findConstructor { parameterCount { it >= 2 } }?.parameterCount)
        assertNull(target.findConstructor { parameterCount = 5 })
    }

    @Test
    fun requireFieldThrowsWhenMissing() {
        assertEquals("secret", target.requireField { name = "secret" }.name)
        assertThrows(NoSuchFieldException::class.java) { target.requireField { name = "nope" } }
    }

    @Test
    fun privateFieldIsReadableAfterMakeAccessible() {
        val field = target.requireField { name = "secret" }
        assertSame(field, field.makeAccessible())
        assertEquals("hidden", field.getValueFrom<Any, String>(LookupTarget()))
    }

    @Test
    fun batchScopeAndProcessCacheShareAndResetCleanly() {
        clearMemberLookupCache()
        withMemberLookupBatch(target.classLoader) {
            val first = target.findMethod { name = "gamma"; parameters(Int::class, Int::class, Int::class) }
            val second = target.findMethod { name = "gamma"; parameters(Int::class, Int::class, Int::class) }
            val miss1 = target.findMethod { name = "neverExists" }
            val miss2 = target.findMethod { name = "neverExists" }
            assertNotNull(first)
            assertSame(first, second)
            assertNull(miss1)
            assertNull(miss2)
        }
        clearMemberLookupCache()
        assertNotNull(target.findMethod { name = "gamma"; parameters(Int::class, Int::class, Int::class) })
    }

    @Test
    fun classLoadingHelpers() {
        assertEquals(String::class.java, "java.lang.String".toClass())
        assertNull("no.such.Clazz".toClassOrNull())
        assertEquals(String::class.java, classOf<String>())
    }

    // 与 KavaRef 的 classOf 一致：基本类型默认取原始类型，对象类型不受影响
    @Test
    fun classOfDefaultsToPrimitiveTypes() {
        assertEquals(Int::class.javaPrimitiveType, classOf<Int>())
        assertEquals(Boolean::class.javaPrimitiveType, classOf<Boolean>())
        assertEquals(Long::class.javaPrimitiveType, classOf<Long>())
        assertEquals(Float::class.javaPrimitiveType, classOf<Float>())
        assertEquals(String::class.java, classOf<String>())
        assertEquals(LookupTarget::class.java, classOf<LookupTarget>())
    }

    @Test
    fun classOfCanAskForTheWrapperExplicitly() {
        assertEquals(Int::class.javaObjectType, classOf<Int>(primitive = false))
        assertEquals(Boolean::class.javaObjectType, classOf<Boolean>(primitive = false))
    }

    /**
     * 回归：1.0.8 的 classOf 返回包装类，`getDeclaredMethod` 找不到 `(boolean)` / `(int)` 参数的方法，
     * 去小米图标描边（IconCustomizer.setIsIconStroke）与 AppIconsManager.loadAppIcon 随之静默失效。
     */
    @Test
    fun classOfFindsPrimitiveSignaturesThroughGetDeclaredMethod() {
        assertNotNull(StrokeLike::class.java.getDeclaredMethod("setIsIconStroke", classOf<Boolean>()))
        assertNotNull(
            StrokeLike::class.java.getDeclaredMethod(
                "loadAppIcon",
                classOf<String>(),
                classOf<Int>(),
                classOf<Any>(),
                classOf<Any>(),
            )
        )
        assertThrows(NoSuchMethodException::class.java) {
            StrokeLike::class.java.getDeclaredMethod("setIsIconStroke", classOf<Boolean>(primitive = false))
        }
    }

    @Test
    fun hookManagerAfterOnlyUsesReadArgsViewFastPath() {
        val backend = FakeBackend.create()
        val addMethod = Fixtures::class.java.getDeclaredMethod(
            "add",
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
        )
        backend.onTarget(addMethod) { _, args -> (args[0] as Int) + (args[1] as Int) }

        var installedPlan: BoundPlan? = null
        val spyBackend = object : HookBackend {
            override fun id(): String = backend.id()
            override fun capabilities(): BackendCapabilities = backend.capabilities()
            override fun context(): BackendContext = backend.context()
            override fun install(plan: BoundPlan, channel: DispatchChannel): BackendHandle {
                installedPlan = plan
                return backend.install(plan, channel)
            }
        }

        val runtime = MeguvizHookRuntime(spyBackend)
        var observedArg0 = -1
        var observedThrowable: Throwable? = null
        val manager = HookManager(name = "gate.after.only") { addMethod }
            .addAfterHook({ true }) {
                observedArg0 = argOrNull(0) as Int
                observedThrowable = originalThrowable
                if (originalThrowable == null) {
                    result = (result as Int) * 10
                }
            }
        manager.startHook(runtime)

        val plan = installedPlan!!
        assertEquals(ParameterAccess.READ_ARGS_VIEW, plan.access())
        assertEquals(1, plan.afterCallbacks().size)
        assertTrue(plan.beforeCallbacks().isEmpty())
        assertNull(plan.spec().aroundCallback())

        val actual = backend.call(addMethod, null, 2, 3)
        assertEquals(50, actual)
        assertEquals(2, observedArg0)
        assertEquals(1, backend.originalCallCount(addMethod))

        backend.onTarget(addMethod) { _, _ -> throw IllegalStateException("boom") }
        assertThrows(IllegalStateException::class.java) {
            backend.call(addMethod, null, 2, 3)
        }
        assertTrue(observedThrowable is IllegalStateException)

        manager.unhook()
        runtime.close()
    }

    @Test
    fun hookManagerBeforeOnlyUsesSingleBeforeFastPath() {
        val backend = FakeBackend.create()
        val addMethod = Fixtures::class.java.getDeclaredMethod(
            "add",
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
        )
        backend.onTarget(addMethod) { _, args -> (args[0] as Int) + (args[1] as Int) }

        var installedPlan: BoundPlan? = null
        val spyBackend = object : HookBackend {
            override fun id(): String = backend.id()
            override fun capabilities(): BackendCapabilities = backend.capabilities()
            override fun context(): BackendContext = backend.context()
            override fun install(plan: BoundPlan, channel: DispatchChannel): BackendHandle {
                installedPlan = plan
                return backend.install(plan, channel)
            }
        }

        val runtime = MeguvizHookRuntime(spyBackend)
        val mutateManager = HookManager(name = "gate.before.only") { addMethod }
            .addBeforeHook({ true }) {
                args(0).set(10)
            }
        mutateManager.startHook(runtime)

        val plan = installedPlan!!
        assertEquals(ParameterAccess.MUTABLE_ARGS, plan.access())
        assertEquals(1, plan.beforeCallbacks().size)
        assertTrue(plan.afterCallbacks().isEmpty())
        assertNull(plan.spec().aroundCallback())

        assertEquals(13, backend.call(addMethod, null, 2, 3))
        assertEquals(1, backend.originalCallCount(addMethod))
        mutateManager.unhook()

        val earlyManager = HookManager(name = "gate.before.early") { addMethod }
            .addBeforeHook({ true }) {
                result = 99
            }
        earlyManager.startHook(runtime)
        assertEquals(99, backend.call(addMethod, null, 2, 3))
        assertEquals(1, backend.originalCallCount(addMethod))

        earlyManager.unhook()
        runtime.close()
    }

    @Test
    fun runtimeExposesBoundedDiagnosticsSummary() {
        val backend = FakeBackend.create()
        val addMethod = Fixtures::class.java.getDeclaredMethod(
            "add",
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
        )
        backend.onTarget(addMethod) { _, _ -> throw IllegalStateException("orig-boom") }

        val runtime = MeguvizHookRuntime(backend)
        assertEquals("", runtime.diagnosticsSummary())

        val handle = runtime.installAfter("diag.after", addMethod) { _, _ ->
            throw IllegalArgumentException("after-boom")
        }
        assertThrows(IllegalStateException::class.java) {
            backend.call(addMethod, null, 2, 3)
        }
        val summary = runtime.diagnosticsSummary()
        assertTrue("Expected diagEvents=1 in: $summary", summary.contains("diagEvents=1"))
        assertTrue(
            "Expected AFTER_CALLBACK_FAILED_WHILE_ORIGINAL_FAILED in: $summary",
            summary.contains("AFTER_CALLBACK_FAILED_WHILE_ORIGINAL_FAILED"),
        )
        handle.close()
        runtime.close()
    }
}

/** 与 miui IconCustomizer / AppIconsManager 的原始类型签名同形的桩 */
@Suppress("unused", "UNUSED_PARAMETER")
class StrokeLike {
    fun setIsIconStroke(stroke: Boolean) = Unit
    fun loadAppIcon(pkg: String, userId: Int, info: Any, pm: Any): Any = pkg
}

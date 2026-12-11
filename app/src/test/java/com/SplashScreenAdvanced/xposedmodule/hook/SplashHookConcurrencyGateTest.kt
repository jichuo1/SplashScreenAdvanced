package com.SplashScreenAdvanced.xposedmodule.hook

import com.SplashScreenAdvanced.xposedmodule.hook.utils.DeferredRemovalQueue
import com.SplashScreenAdvanced.xposedmodule.hook.utils.HookCallScope
import com.SplashScreenAdvanced.xposedmodule.hook.utils.OnceKeys
import com.SplashScreenAdvanced.xposedmodule.hook.utils.ScopeRule
import com.SplashScreenAdvanced.xposedmodule.hook.utils.SplashBackgroundRegistry
import com.SplashScreenAdvanced.xposedmodule.hook.utils.StartingTaskRegistry
import com.SplashScreenAdvanced.xposedmodule.hook.utils.SystemUIBootstrapState
import com.SplashScreenAdvanced.xposedmodule.utils.enhance.DeadlineWorkQueue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class SplashHookConcurrencyGateTest {

    // ---------- DeferredRemovalQueue ----------

    @Test
    fun reloadWaitsForRemovalWithoutCancellingOrDuplicatingIt() {
        val queue = DeferredRemovalQueue()
        val posted = mutableListOf<Runnable>()
        var calls = 0
        assertTrue(queue.schedule({ posted += it; true }) { calls++ })
        assertFalse(queue.prepareReload())
        posted.single().run()
        posted.single().run()
        assertEquals(1, calls)
        assertTrue(queue.prepareReload())
        assertFalse(queue.schedule({ fail("post after reload"); true }) { calls++ })
        assertFalse(queue.enterCall())
    }

    @Test
    fun synchronousCallBlocksReloadUntilItExits() {
        val queue = DeferredRemovalQueue()
        assertTrue(queue.enterCall())
        assertFalse(queue.prepareReload())
        assertTrue(queue.enterCall())
        queue.exitCall()
        assertFalse(queue.prepareReload())
        queue.exitCall()
        assertTrue(queue.prepareReload())
    }

    @Test
    fun rejectedOrThrowingPostLeavesOriginalCallToCallerAndDisarmsLateRunnable() {
        val queue1 = DeferredRemovalQueue()
        var late1: Runnable? = null
        var calls1 = 0
        assertFalse(queue1.schedule({ late1 = it; false }) { calls1++ })
        calls1++
        late1!!.run()
        assertEquals(1, calls1)
        assertTrue(queue1.prepareReload())

        val queue2 = DeferredRemovalQueue()
        var late2: Runnable? = null
        var calls2 = 0
        assertFalse(queue2.schedule({ late2 = it; throw IllegalStateException("post failed") }) { calls2++ })
        calls2++
        late2!!.run()
        assertEquals(1, calls2)
        assertTrue(queue2.prepareReload())
    }

    @Test
    fun postFailureAfterExecutionDoesNotRequestDuplicateOriginalCall() {
        val queue = DeferredRemovalQueue()
        var calls = 0
        assertTrue(queue.schedule({ it.run(); false }) { calls++ })
        assertEquals(1, calls)
        assertTrue(queue.prepareReload())
    }

    @Test
    fun runningRemovalStillBlocksReloadAndReleasesAfterFailure() {
        val queue = DeferredRemovalQueue()
        var work: Runnable? = null
        assertTrue(queue.schedule({ work = it; true }) {
            assertFalse(queue.prepareReload())
            throw IllegalStateException("original failed")
        })
        try {
            work!!.run()
            fail("expected original failure")
        } catch (_: IllegalStateException) {
            assertTrue(queue.prepareReload())
        }
    }

    @Test
    fun saturatedQueueAndSimultaneousClaimsPreserveSingleExecution() {
        val saturated = DeferredRemovalQueue(capacity = 1)
        var first: Runnable? = null
        assertTrue(saturated.schedule({ first = it; true }) {})
        assertFalse(saturated.schedule({ fail("over capacity"); true }) {})
        first!!.run()
        assertTrue(saturated.prepareReload())

        val queue = DeferredRemovalQueue()
        var work: Runnable? = null
        val calls = AtomicInteger()
        val gate = CountDownLatch(1)
        assertTrue(queue.schedule({ work = it; true }) { calls.incrementAndGet() })
        val threads = List(8) { Thread { gate.await(); work!!.run() }.apply { start() } }
        gate.countDown()
        threads.forEach { it.join(TimeUnit.SECONDS.toMillis(2)); assertFalse(it.isAlive) }
        assertEquals(1, calls.get())
        assertTrue(queue.prepareReload())
    }

    // ---------- DeadlineWorkQueue ----------

    @Test
    fun deadlineQueueEnforcesExpiryDisposalAndCapacity() {
        val expiredQueue = DeadlineWorkQueue<String>({ 10L }, { fail("expired post"); true }, {}, {})
        assertNull(expiredQueue.run(10L) { fail("expired compute"); "value" })

        var disposed = 0
        val acceptedQueue = DeadlineWorkQueue<String>({ 0L }, { it.run(); true }, {}, { disposed++ })
        assertEquals("value", acceptedQueue.run(100L) { "value" })
        assertEquals(0, disposed)

        var queued: Runnable? = null
        var removed: Runnable? = null
        var calls = 0
        val now = AtomicLong(0L)
        val timeoutQueue = DeadlineWorkQueue<String>(now::get, {
            queued = it
            now.set(100L)
            true
        }, { removed = it }, {})
        assertNull(timeoutQueue.run(100L) { calls++; "value" })
        assertSame(queued, removed)
        queued!!.run()
        assertEquals(0, calls)

        var accept = false
        val retryQueue = DeadlineWorkQueue<String>({ 0L }, { if (accept) it.run(); accept }, {}, {})
        assertNull(retryQueue.run(100L) { "rejected" })
        accept = true
        assertEquals("accepted", retryQueue.run(100L) { "accepted" })
    }

    @Test
    fun runningTimeoutDisposesLateResultAndPreventsQueueGrowth() {
        val worker = Executors.newSingleThreadExecutor()
        val callers = Executors.newSingleThreadExecutor()
        val started = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val disposed = CountDownLatch(1)
        val clock = AtomicLong(0L)
        val posts = AtomicInteger()
        val queue = DeadlineWorkQueue<String>(clock::get, {
            posts.incrementAndGet()
            worker.execute(it)
            true
        }, {}, { disposed.countDown() })
        try {
            val result = callers.submit<String?> {
                queue.run(20L) {
                    started.countDown()
                    assertTrue(finish.await(2, TimeUnit.SECONDS))
                    "late bitmap"
                }
            }
            assertTrue(started.await(2, TimeUnit.SECONDS))
            assertNull(result.get(2, TimeUnit.SECONDS))
            assertNull(queue.run(100L) { fail("busy worker"); "other" })
            assertEquals(1, posts.get())
            finish.countDown()
            assertTrue(disposed.await(2, TimeUnit.SECONDS))
            assertEquals("next", queue.run(100L) { "next" })
        } finally {
            finish.countDown()
            worker.shutdownNow()
            callers.shutdownNow()
        }
    }

    // ---------- HookCallScope ----------

    @Test
    fun hookCallScopeIsolatesNestedFailuresWorkersAndEmptySessions() {
        val scope = HookCallScope<String>()
        scope.enter("app A")
        try {
            scope.enter("app B")
            try {
                assertEquals("app B", scope.current)
                throw IllegalStateException("host failure")
            } catch (_: IllegalStateException) {
            } finally {
                scope.exit()
            }
            assertEquals("app A", scope.current)
        } finally {
            scope.exit()
        }
        assertNull(scope.current)

        val worker = Executors.newSingleThreadExecutor()
        try {
            scope.enter("caller")
            worker.submit {
                assertNull(scope.current)
                scope.enter("worker")
                assertEquals("worker", scope.current)
                scope.exit()
            }.get()
            worker.submit { assertNull(scope.current) }.get()
            assertEquals("caller", scope.current)
        } finally {
            scope.exit()
            worker.shutdownNow()
        }

        val listScope = HookCallScope<List<String>>()
        listScope.enter(listOf("app A"))
        listScope.enter(emptyList())
        assertEquals(emptyList<String>(), listScope.current)
        listScope.exit()
        assertEquals(listOf("app A"), listScope.current)
        listScope.exit()
    }

    // ---------- OnceKeys & ScopeRule ----------

    @Test
    fun onceKeysAndScopeRulesEnforceBoundsAndPrecedence() {
        val keys = OnceKeys(capacity = 2)
        assertTrue(keys.firstTime("1"))
        assertFalse(keys.firstTime("1"))
        assertTrue(keys.firstTime("2"))
        assertTrue(keys.firstTime("3"))
        assertTrue(keys.firstTime("1"))
        assertFalse(keys.firstTime("3"))

        fun isExcept(
            pkg: String,
            enabled: Boolean = true,
            exceptionMode: Boolean = false,
            scope: Set<String> = setOf("tv.danmaku.bilix"),
            forceShow: Set<String> = emptySet(),
        ) = ScopeRule.isExcept(pkg, enabled, exceptionMode, scope, forceShow)

        assertTrue(isExcept("", enabled = false))
        assertTrue(isExcept("  "))
        assertFalse(isExcept("com.github.android", enabled = false))
        assertTrue(isExcept("com.github.android"))
        assertFalse(isExcept("tv.danmaku.bilix"))
        assertFalse(isExcept("com.github.android", forceShow = setOf("com.github.android")))
        assertTrue(isExcept("com.other", forceShow = setOf("com.github.android")))
        val conflict = setOf("com.github.android")
        assertTrue(isExcept("com.github.android", exceptionMode = true, scope = conflict, forceShow = conflict))
        assertFalse(isExcept("com.other", exceptionMode = true, scope = conflict, forceShow = conflict))
    }

    // ---------- SplashBackgroundRegistry ----------

    @Test
    fun splashBackgroundRegistryIsolatesOwnersAlphaAndRemoval() {
        val registry = SplashBackgroundRegistry()
        val calls = HookCallScope<String>()
        val view = Any()
        calls.enter("com.android.mms")
        registry.record(view, 0xfffafafa.toInt(), customApplied = false)
        calls.exit()
        val worker = Executors.newSingleThreadExecutor()
        try {
            val background = worker.submit<SplashBackgroundRegistry.Background?> { registry.get(view) }.get(2, TimeUnit.SECONDS)
            assertEquals(0xfffafafa.toInt(), background?.color)
            assertEquals(false, background?.customApplied)
        } finally {
            worker.shutdownNow()
        }

        val first = Any(); val second = Any()
        registry.record(first, 0xff112233.toInt(), customApplied = true)
        registry.record(second, 0xffeeeeee.toInt(), customApplied = false)
        assertEquals(0xff112233.toInt(), registry.get(first)?.color)
        assertNull(registry.get(Any()))
        assertNull(registry.get(null))
        registry.remove(first)
        assertNull(registry.get(first))
        assertEquals(0xffeeeeee.toInt(), registry.get(second)?.color)

        for (alpha in listOf(0, 1, 127, 254, 255)) {
            val alphaView = Any()
            registry.record(alphaView, (alpha shl 24) or 0x123456, false)
            assertEquals(0xff123456.toInt(), registry.get(alphaView)?.color)
        }
        assertEquals(0xff000000.toInt(), SplashBackgroundRegistry.opaque(0))
    }

    // ---------- StartingTaskRegistry ----------

    @Test
    fun startingTaskRegistryPreservesOverlapExpiryAndLatestLaunch() {
        val registry = StartingTaskRegistry<Pair<String, Long>>({ 100L })
        registry.put(1, "app A" to 1000L)
        registry.put(2, "app B" to 2000L)
        assertEquals("app A" to 1000L, registry.take(1))
        assertEquals("app B" to 2000L, registry.take(2))
        assertNull(registry.take(1))

        val timed = StartingTaskRegistry<String>({ 0L })
        timed.put(1, "app A")
        timed.put(null, "unknown")
        timed.put(-1, "invalid")
        assertNull(timed.take(null))
        assertNull(timed.take(2))
        assertEquals("app A", timed.take(1))

        var now = 0L
        val bounded = StartingTaskRegistry<String>({ now }, timeoutMs = 100L, capacity = 2)
        bounded.put(1, "old")
        now = 100L
        assertNull(bounded.take(1))
        bounded.put(2, "second")
        bounded.put(3, "third")
        bounded.put(4, "fourth")
        assertNull(bounded.take(2))
        assertEquals("third", bounded.take(3))
        assertEquals("fourth", bounded.take(4))

        val reused = StartingTaskRegistry<String>({ 0L })
        reused.put(1, "old launch")
        reused.put(1, "new launch")
        assertEquals("new launch", reused.take(1))
    }

    // ---------- SystemUIBootstrapState ----------

    @Test
    fun systemUiBootstrapIgnoresNullOverwriteAndHonorsPriorityAndOneShotCapture() {
        val loaderA = object : ClassLoader() {}
        val loaderB = object : ClassLoader() {}
        val readySecondaryLoader = object : ClassLoader() {}
        val readyFirstLoader = object : ClassLoader() {}
        val appLoader = object : ClassLoader() {}

        // 1. Reproduce LSPosed 2.2.2 sequence: loaded(valid) -> loaded(null) -> ready(valid) -> capture
        val repro = SystemUIBootstrapState()
        val firstLoaded = repro.onPackageEvent(loaderA, isFirstPackage = true, isPackageReady = false)
        assertTrue(firstLoaded.shouldArmAttach)
        assertTrue(firstLoaded.classLoaderUpdated)
        assertFalse(firstLoaded.ignoredNullLoader)
        assertSame(loaderA, firstLoaded.effectiveLoader)
        repro.markAttachArmed()

        val secondNullLoaded = repro.onPackageEvent(null, isFirstPackage = false, isPackageReady = false)
        assertFalse(secondNullLoaded.shouldArmAttach)
        assertFalse(secondNullLoaded.classLoaderUpdated)
        assertTrue(secondNullLoaded.ignoredNullLoader)
        assertSame(loaderA, repro.classLoader)

        val ready = repro.onPackageEvent(readyFirstLoader, isFirstPackage = true, isPackageReady = true)
        assertFalse(ready.shouldArmAttach)
        assertTrue(ready.classLoaderUpdated)
        assertFalse(ready.ignoredNullLoader)
        assertSame(readyFirstLoader, repro.classLoader)

        val capture = repro.onApplicationCaptured(appLoader)
        assertTrue(capture.proceed)
        assertFalse(capture.missingClassLoader)
        // Already at PRIORITY_READY_FIRST, preserves readyFirstLoader
        assertSame(readyFirstLoader, capture.effectiveLoader)
        assertSame(readyFirstLoader, repro.classLoader)

        // 2. Non-first package priority: ready_first > ready_secondary > loaded_first > loaded_secondary
        val priority = SystemUIBootstrapState()
        assertTrue(priority.onPackageEvent(loaderB, isFirstPackage = false, isPackageReady = false).classLoaderUpdated)
        assertSame(loaderB, priority.classLoader)
        assertTrue(priority.onPackageEvent(loaderA, isFirstPackage = true, isPackageReady = false).classLoaderUpdated)
        assertSame(loaderA, priority.classLoader)
        assertFalse(priority.onPackageEvent(loaderB, isFirstPackage = false, isPackageReady = false).classLoaderUpdated)
        assertSame(loaderA, priority.classLoader)
        assertTrue(priority.onPackageEvent(readySecondaryLoader, isFirstPackage = false, isPackageReady = true).classLoaderUpdated)
        assertSame(readySecondaryLoader, priority.classLoader)
        assertTrue(priority.onPackageEvent(readyFirstLoader, isFirstPackage = true, isPackageReady = true).classLoaderUpdated)
        assertSame(readyFirstLoader, priority.classLoader)
        assertFalse(priority.onPackageEvent(readySecondaryLoader, isFirstPackage = false, isPackageReady = true).classLoaderUpdated)
        assertSame(readyFirstLoader, priority.classLoader)

        // 3. Repeated non-null onPackageLoaded keeps single attach arm
        val idempotent = SystemUIBootstrapState()
        assertTrue(idempotent.onPackageEvent(loaderA, isFirstPackage = true, isPackageReady = false).shouldArmAttach)
        idempotent.markAttachArmed()
        val repeat = idempotent.onPackageEvent(loaderB, isFirstPackage = true, isPackageReady = false)
        assertFalse(repeat.shouldArmAttach)
        assertFalse(repeat.classLoaderUpdated)
        assertSame(loaderA, idempotent.classLoader)

        // 4. All-null loaded + null ready arms attach once via ready fallback, then upgrades to Application.classLoader
        val allNullFallback = SystemUIBootstrapState()
        val nullLoaded = allNullFallback.onPackageEvent(null, isFirstPackage = true, isPackageReady = false)
        assertFalse(nullLoaded.shouldArmAttach)
        assertTrue(nullLoaded.ignoredNullLoader)
        val nullReady = allNullFallback.onPackageEvent(null, isFirstPackage = true, isPackageReady = true)
        assertTrue(nullReady.shouldArmAttach)
        assertTrue(nullReady.ignoredNullLoader)
        allNullFallback.markAttachArmed()
        val fallbackCapture = allNullFallback.onApplicationCaptured(appLoader)
        assertTrue(fallbackCapture.proceed)
        assertSame(appLoader, fallbackCapture.effectiveLoader)
        assertSame(appLoader, allNullFallback.classLoader)

        // 5. All-null including Application.classLoader reports missingClassLoader cleanly
        val noLoaderAtAll = SystemUIBootstrapState()
        val failedCapture = noLoaderAtAll.onApplicationCaptured(null)
        assertFalse(failedCapture.proceed)
        assertTrue(failedCapture.missingClassLoader)
        assertNull(failedCapture.effectiveLoader)

        // 6. onPackageLoaded without onPackageReady upgrades to Application.classLoader upon capture
        val loadedOnly = SystemUIBootstrapState()
        loadedOnly.onPackageEvent(loaderA, isFirstPackage = true, isPackageReady = false)
        val upgraded = loadedOnly.onApplicationCaptured(appLoader)
        assertTrue(upgraded.proceed)
        assertSame(appLoader, upgraded.effectiveLoader)
        assertSame(appLoader, loadedOnly.classLoader)

        // 7. Late events after hooked=true are ignored without overwriting classLoader
        val late = loadedOnly.onPackageEvent(loaderB, isFirstPackage = true, isPackageReady = true)
        assertFalse(late.shouldArmAttach)
        assertFalse(late.classLoaderUpdated)
        assertSame(appLoader, loadedOnly.classLoader)

        // 8. onReHook restores state (with savedLoader fallback to appLoader)
        val rehooked = SystemUIBootstrapState()
        assertNull(rehooked.onReHook(null, null))
        assertSame(appLoader, rehooked.onReHook(null, appLoader))
        assertTrue(rehooked.isAttachArmed)
        assertTrue(rehooked.isHooked)
        assertSame(loaderA, rehooked.onReHook(loaderA, appLoader))
        assertSame(loaderA, rehooked.classLoader)

        // 9. Concurrent onApplicationCaptured guarantees exactly one winner
        val concurrentState = SystemUIBootstrapState()
        concurrentState.onPackageEvent(loaderA, isFirstPackage = true, isPackageReady = false)
        val gate = CountDownLatch(1)
        val winners = AtomicInteger()
        val pool = List(8) {
            Thread {
                gate.await()
                if (concurrentState.onApplicationCaptured(appLoader).proceed) {
                    winners.incrementAndGet()
                }
            }.apply { start() }
        }
        gate.countDown()
        pool.forEach { it.join(TimeUnit.SECONDS.toMillis(2)); assertFalse(it.isAlive) }
        assertEquals(1, winners.get())
    }
}

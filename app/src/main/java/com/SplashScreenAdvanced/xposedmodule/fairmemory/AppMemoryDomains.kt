package com.SplashScreenAdvanced.xposedmodule.fairmemory

import android.content.Context
import android.os.Looper
import com.SplashScreenAdvanced.xposedmodule.utils.XMLog
import io.github.jichuo1.meguviz.android.runtime.platform.MemoryBudgetObserver
import io.github.jichuo1.meguviz.memory.android.ManagedMemoryDomain
import io.github.jichuo1.meguviz.memory.android.ManagedPressureBackend
import io.github.jichuo1.meguviz.memory.android.MemoryPressureAdapter
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** 模块 App 进程独占内存域适配器（`mgmem-android` Arena + Android 17+/18 `MemoryBudgetObserver`）。 */
class AppMemoryDomains(context: Context) {
    private val appContext: Context = context.applicationContext ?: context
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "SSA-MemoryDomain").apply { isDaemon = true } }
    private val lock = Any()
    private var domain: ManagedMemoryDomain? = null
    private var pressure: ManagedMemoryDomain.Pressure? = null
    private var backend: ManagedPressureBackend? = null
    private var adapter: MemoryPressureAdapter? = null
    private var budgetObserver: MemoryBudgetObserver? = null

    @Volatile
    var isUnderCriticalPressure: Boolean = false
        private set

    fun attachBudgetObserver() {
        try {
            if (Looper.myLooper() != Looper.getMainLooper()) return
            synchronized(lock) {
                if (budgetObserver != null) return
                budgetObserver = MemoryBudgetObserver.observeProcess(appContext, Looper.getMainLooper()) { _ ->
                    FairMemoryController.trimLocalCaches(appContext, "api37-budget", critical = false)
                }
            }
        } catch (t: Throwable) {
            XMLog.w(TAG) { "MemoryBudgetObserver attach skipped: ${t.javaClass.simpleName}" }
        }
    }

    private fun ensureArenaLocked(): ManagedMemoryDomain? {
        domain?.let { existing ->
            if (runCatching { existing.state() }.getOrDefault(ManagedMemoryDomain.QUARANTINED) == ManagedMemoryDomain.OPEN) return existing
            closeLocked()
        }
        return runCatching {
            val created = ManagedMemoryDomain.arena(ARENA_BUDGET_BYTES, ARENA_CHUNK_BYTES)
            val attached = created.attachPressure(MODERATE_BUDGET_BYTES, 0L)
            val pb = ManagedPressureBackend(attached)
            val pa = MemoryPressureAdapter(appContext, pb)
            domain = created; pressure = attached; backend = pb; adapter = pa
            created
        }.onFailure {
            XMLog.w(TAG) { "ManagedMemoryDomain unavailable: ${it.javaClass.simpleName}: ${it.message}" }
            closeLocked()
        }.getOrNull()
    }

    fun restoreNormalBudget() {
        isUnderCriticalPressure = false
        try {
            worker.submit {
                synchronized(lock) {
                    val arena = ensureArenaLocked() ?: return@submit
                    try { arena.setBudget(ARENA_BUDGET_BYTES) } catch (_: Throwable) {}
                    adapter?.restoreBudget()
                }
            }.get(800, TimeUnit.MILLISECONDS)
        } catch (_: Throwable) {
        }
    }

    fun close() {
        synchronized(lock) {
            try { budgetObserver?.close() } catch (_: Throwable) {}
            budgetObserver = null
            closeLocked()
        }
        try { worker.shutdownNow() } catch (_: Throwable) {}
    }

    fun submitPressure(critical: Boolean) {
        if (critical) isUnderCriticalPressure = true
        try {
            worker.execute {
                synchronized(lock) {
                    val level = if (critical) ManagedMemoryDomain.Pressure.CRITICAL else ManagedMemoryDomain.Pressure.MODERATE
                    pressure?.let { p -> try { p.submit(level) } catch (_: Throwable) {} }
                    if (critical) domain?.let { d -> try { d.setBudget(0L) } catch (_: Throwable) {} }
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun closeLocked() {
        try { adapter?.close() } catch (_: Throwable) {}
        adapter = null
        try { backend?.close() } catch (_: Throwable) {}
        backend = null
        pressure = null
        try { domain?.close() } catch (_: Throwable) {}
        domain = null
    }

    companion object {
        private const val TAG = "AppMemoryDomains"
        private const val ARENA_BUDGET_BYTES = 4L * 1024L * 1024L
        private const val ARENA_CHUNK_BYTES = 256L * 1024L
        private const val MODERATE_BUDGET_BYTES = 1L * 1024L * 1024L
    }
}

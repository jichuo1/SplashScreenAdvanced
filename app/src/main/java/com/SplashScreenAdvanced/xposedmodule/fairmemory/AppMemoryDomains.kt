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

/**
 * 模块 App 进程独占的原生/平台内存域适配器：
 * - 通过 `mgmem-android` (`ManagedMemoryDomain.arena` + `MemoryPressureAdapter`) 管理离线扫描等大块 CPU 临时工作区，
 *   并在 TRIM/CRITICAL 压力下主动收敛预算；
 * - 通过 `meguviz-android-runtime` (`MemoryBudgetObserver`) 在 Android 17+ (`API >= 37.2`) 监听进程预算变化。
 *
 * 严格隔离在模块 App 进程内，禁止在 `SystemUI` 或 `system_server` 加载 `libmgmem_pressure_jni.so`。
 */
class AppMemoryDomains(context: Context) {
    private val appContext: Context = context.applicationContext ?: context

    private val worker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "SSA-MemoryDomain").apply { isDaemon = true }
    }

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
        runCatching {
            if (Looper.myLooper() != Looper.getMainLooper()) return
            synchronized(lock) {
                if (budgetObserver != null) return
                budgetObserver = MemoryBudgetObserver.observeProcess(appContext, Looper.getMainLooper()) { _ ->
                    FairMemoryController.trimLocalCaches(appContext, "api37-budget", critical = false)
                }
            }
        }.onFailure { t ->
            XMLog.w(TAG) { "MemoryBudgetObserver attach skipped: ${t.javaClass.simpleName}" }
        }
    }

    private fun ensureArenaLocked(): ManagedMemoryDomain? {
        domain?.let { existing ->
            val state = runCatching { existing.state() }.getOrDefault(ManagedMemoryDomain.QUARANTINED)
            if (state == ManagedMemoryDomain.OPEN) return existing
            closeLocked()
        }
        return runCatching {
            val created = ManagedMemoryDomain.arena(ARENA_BUDGET_BYTES, ARENA_CHUNK_BYTES)
            val attachedPressure = created.attachPressure(MODERATE_BUDGET_BYTES, 0L)
            val pressureBackend = ManagedPressureBackend(attachedPressure)
            val pressureAdapter = MemoryPressureAdapter(appContext, pressureBackend)
            domain = created
            pressure = attachedPressure
            backend = pressureBackend
            adapter = pressureAdapter
            created
        }.onFailure { t ->
            XMLog.w(TAG) { "ManagedMemoryDomain unavailable: ${t.javaClass.simpleName}: ${t.message}" }
            closeLocked()
        }.getOrNull()
    }

    /** 在离线扫描开始前恢复正常预算配额 */
    fun restoreNormalBudget() {
        isUnderCriticalPressure = false
        runCatching {
            worker.submit {
                synchronized(lock) {
                    val arena = ensureArenaLocked() ?: return@submit
                    runCatching { arena.setBudget(ARENA_BUDGET_BYTES) }
                    adapter?.restoreBudget()
                }
            }.get(800, TimeUnit.MILLISECONDS)
        }
    }

    /**
     * 在托管原生 Arena 中以零堆膨胀方式校验/暂存一帧字节负载；若底层域处于高压或不可用则安全降级。
     */
    fun stageBytes(bytes: ByteArray): Boolean {
        if (bytes.isEmpty() || bytes.size > ARENA_BUDGET_BYTES) return true
        return runCatching {
            worker.submit<Boolean> {
                synchronized(lock) {
                    val arena = ensureArenaLocked() ?: return@submit false
                    val alloc = arena.allocate(bytes.size.toLong(), ALIGNMENT)
                    try {
                        alloc.borrowWrite(0L, bytes.size.toLong()).use { lease ->
                            lease.write(0L, bytes, 0, bytes.size)
                        }
                        true
                    } finally {
                        alloc.close()
                    }
                }
            }.get(800, TimeUnit.MILLISECONDS)
        }.getOrDefault(false)
    }

    /** 响应公平内存或系统 TRIM/LOW_MEMORY 信号，收敛托管工作区预算 */
    fun submitPressure(critical: Boolean) {
        if (critical) isUnderCriticalPressure = true
        runCatching {
            worker.execute {
                synchronized(lock) {
                    val level = if (critical) {
                        ManagedMemoryDomain.Pressure.CRITICAL
                    } else {
                        ManagedMemoryDomain.Pressure.MODERATE
                    }
                    pressure?.let { runCatching { it.submit(level) } }
                    if (critical) {
                        domain?.let { runCatching { it.setBudget(0L) } }
                    }
                }
            }
        }
    }

    private fun closeLocked() {
        runCatching { adapter?.close() }
        adapter = null
        runCatching { backend?.close() }
        backend = null
        pressure = null
        runCatching { domain?.beginClose() }
        domain = null
    }

    companion object {
        private const val TAG = "AppMemoryDomains"
        private const val ARENA_BUDGET_BYTES = 4L * 1024L * 1024L
        private const val ARENA_CHUNK_BYTES = 256L * 1024L
        private const val MODERATE_BUDGET_BYTES = 1L * 1024L * 1024L
        private const val ALIGNMENT = 64L
    }
}

package com.SplashScreenAdvanced.xposedmodule.fairmemory

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import com.SplashScreenAdvanced.xposedmodule.BuildConfig
import com.SplashScreenAdvanced.xposedmodule.SplashScreenAdvancedApp
import com.SplashScreenAdvanced.xposedmodule.fairmemory.FairMemoryProtocol.Kind
import com.SplashScreenAdvanced.xposedmodule.ui.component.clearAppIconCache
import com.SplashScreenAdvanced.xposedmodule.ui.component.clearInstalledAppsCache
import com.SplashScreenAdvanced.xposedmodule.utils.XMLog
import com.lumen.coacervation.engine.LumenEngine
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 金标联盟「公平运行内存」协调器：
 * 监听 `itgsa.intent.action.TRIM` / `KILL`，在系统 3 秒截止期内使用 1,500ms 工作预算完成
 * 进程级缓存清理、Native 内存域压低与主线程 GPU/Lumen 图形资源释放，再通过 `FLAG_ONEWAY`
 * Binder 回执结果。
 *
 * 只装在模块 App 进程。SystemUI 与 `system_server` 中的 Hook 绝不注册这些广播，也不加载原生内存域 `.so`。
 */
object FairMemoryController {
    private const val TAG = "FairMemory"

    @Volatile
    private var installed = false

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    fun install(context: Context) {
        synchronized(this) {
            if (installed) return
            val app = context.applicationContext ?: context
            val thread = HandlerThread(TAG).apply {
                isDaemon = true
                start()
            }
            val handler = Handler(thread.looper)
            val filter = IntentFilter().apply {
                addAction(FairMemoryProtocol.ACTION_TRIM)
                addAction(FairMemoryProtocol.ACTION_KILL)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                app.registerReceiver(receiver, filter, null, handler, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                app.registerReceiver(receiver, filter, null, handler)
            }
            installed = true
            XMLog.i(TAG) { "fair-memory receiver installed" }
        }
    }

    fun onAndroidTrimMemory(context: Context, level: Int) {
        // 20(UI_HIDDEN) 只释放可重建缓存与 Prewarmer, 不丢弃高级材质后端;
        // 15(RUNNING_CRITICAL) 与 >=80(COMPLETE) 为真正内存告急, 同步释放显卡缓冲与压低 Native Arena 预算
        val critical = level == 15 || level >= 80
        val shouldTrim = critical || level >= 20 || level == 10
        if (shouldTrim) {
            trimLocalCaches(context, "android:$level", critical = critical)
        }
    }

    /**
     * 执行分层缓存与图形资源回收；返回 true 表示在 [budgetMs] 内完成了主线程/工作线程回收。
     */
    fun trimLocalCaches(
        context: Context,
        reason: String,
        critical: Boolean = false,
        budgetMs: Long = FairMemoryProtocol.WORK_BUDGET_MS,
    ): Boolean {
        val app = context.applicationContext ?: context
        clearAppIconCache()
        clearInstalledAppsCache()
        runCatching { SplashScreenAdvancedApp.container(app).memoryDomains.submitPressure(critical) }

        val uiTrimCompleted = trimMainThreadResources(critical, budgetMs)
        XMLog.i(TAG) {
            "trimmed caches ($reason, critical=$critical, uiCompleted=$uiTrimCompleted)"
        }
        return uiTrimCompleted
    }

    private fun trimMainThreadResources(critical: Boolean, budgetMs: Long): Boolean {
        val action = Runnable {
            FairMemorySessionStore.trimLiveActivities(critical)
            if (critical) {
                runCatching { LumenEngine.releaseGraphics() }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action.run()
            return true
        }
        val latch = CountDownLatch(1)
        val posted = runCatching {
            mainHandler.post {
                try {
                    action.run()
                } finally {
                    latch.countDown()
                }
            }
        }.getOrDefault(false)
        if (!posted) return false
        return runCatching { latch.await(budgetMs, TimeUnit.MILLISECONDS) }.getOrDefault(false)
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val extras = intent.extras ?: run {
                XMLog.w(TAG) { "fair-memory intent has no extras, action=${intent.action}" }
                return
            }
            val common = extras.getBundle(FairMemoryProtocol.BUNDLE_COMMON) ?: run {
                XMLog.w(TAG) { "fair-memory missing common bundle" }
                return
            }
            val notifyType = common.getInt(FairMemoryProtocol.KEY_NOTIFY_TYPE)
            val notifyId = common.getInt(FairMemoryProtocol.KEY_NOTIFY_ID)
            val reason = common.getString(FairMemoryProtocol.KEY_REASON)
            val requestedAction = common.getString(FairMemoryProtocol.KEY_ACTION)
            val callback = common.getBinder(FairMemoryProtocol.KEY_CALLBACK)
            val extra = extras.getBundle(FairMemoryProtocol.BUNDLE_EXTRA)
            val kind = FairMemoryProtocol.kindOf(intent.action, requestedAction)
            val isDebugProbe = BuildConfig.DEBUG &&
                intent.getBooleanExtra(FairMemoryProtocol.DEBUG_PROBE_EXTRA, false)

            XMLog.i(TAG) {
                buildString {
                    append("received kind=$kind notifyType=$notifyType notifyId=$notifyId")
                    append(" reason=$reason action=$requestedAction probe=$isDebugProbe")
                    extra?.let {
                        val heap = it.getInt(FairMemoryProtocol.KEY_HEAP_ALLOC, it.getInt(FairMemoryProtocol.KEY_HEAP_SIZE))
                        append(" heapAlloc=$heap")
                        append(" heapCapacity=${it.getInt(FairMemoryProtocol.KEY_HEAP_CAPACITY)}")
                        append(" pss=${it.getInt(FairMemoryProtocol.KEY_PSS)}")
                        append(" pssLimit=${it.getInt(FairMemoryProtocol.KEY_PSS_LIMIT)}")
                    }
                }
            }

            val result = runCatching {
                when (kind) {
                    Kind.Trim -> {
                        val completed = trimLocalCaches(
                            context = context,
                            reason = reason ?: "trim",
                            critical = true,
                            budgetMs = FairMemoryProtocol.WORK_BUDGET_MS,
                        )
                        if (completed) FairMemoryProtocol.RESULT_OK else FairMemoryProtocol.RESULT_FAILED
                    }

                    Kind.Kill -> {
                        // KILL 优先级最高: 先同步落盘导航状态, 再尽力在 1.5s 预算内回收内存并稳定回执 OK
                        FairMemorySessionStore.persistForKill(context)
                        trimLocalCaches(
                            context = context,
                            reason = reason ?: "kill",
                            critical = true,
                            budgetMs = FairMemoryProtocol.WORK_BUDGET_MS,
                        )
                        FairMemoryProtocol.RESULT_OK
                    }

                    Kind.Unknown -> FairMemoryProtocol.RESULT_FAILED
                }
            }.getOrElse { t ->
                XMLog.e(TAG, t) { "fair-memory handle failed" }
                FairMemoryProtocol.RESULT_FAILED
            }

            if (callback == null) {
                XMLog.w(TAG) { "fair-memory callback binder missing, skipped reply" }
                return
            }
            reply(
                callback = callback,
                notifyType = notifyType,
                notifyId = notifyId,
                result = result,
                extra = Bundle().apply {
                    putString(
                        FairMemoryProtocol.KEY_REPLY,
                        if (result == FairMemoryProtocol.RESULT_OK) kind.name.lowercase() else "failed",
                    )
                    if (isDebugProbe) {
                        putBoolean(FairMemoryProtocol.DEBUG_PROBE_EXTRA, true)
                    }
                },
            )
        }
    }

    private fun reply(
        callback: IBinder,
        notifyType: Int,
        notifyId: Int,
        result: Int,
        extra: Bundle,
    ): Boolean {
        val data = Parcel.obtain()
        return try {
            data.writeInt(notifyType)
            data.writeInt(notifyId)
            data.writeInt(result)
            data.writeBundle(extra)
            callback.transact(
                FairMemoryProtocol.TRANSACTION_EXCEPTION_REPLY,
                data,
                null,
                IBinder.FLAG_ONEWAY,
            )
        } catch (t: Throwable) {
            XMLog.e(TAG, t) { "fair-memory reply failed notifyId=$notifyId" }
            false
        } finally {
            data.recycle()
        }
    }
}

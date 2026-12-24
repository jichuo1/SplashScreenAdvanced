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
import android.os.SystemClock
import com.SplashScreenAdvanced.xposedmodule.BuildConfig
import com.SplashScreenAdvanced.xposedmodule.SplashScreenAdvancedApp
import com.SplashScreenAdvanced.xposedmodule.fairmemory.FairMemoryProtocol.Kind
import com.SplashScreenAdvanced.xposedmodule.ui.component.clearAppIconCache
import com.SplashScreenAdvanced.xposedmodule.ui.component.clearInstalledAppsCache
import com.SplashScreenAdvanced.xposedmodule.utils.XMLog
import com.lumen.coacervation.engine.LumenEngine
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** 金标联盟「公平运行内存」协调器（仅模块 App 进程，1.5s 预算内完成分层回收并回执 ONEWAY Binder）。 */
object FairMemoryController {
    private const val TAG = "FairMemory"
    private const val MIN_BROADCAST_TRIM_INTERVAL_MS = 2_000L
    private val installLock = Any()
    @Volatile private var installed = false
    private val lastBroadcastTrimAt = AtomicLong(0L)
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    fun install(context: Context) {
        synchronized(installLock) {
            if (installed) return
            val app = context.applicationContext ?: context
            val handler = Handler(HandlerThread(TAG).apply { isDaemon = true; start() }.looper)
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
        val critical = level == 15 || level >= 80
        if (critical || level >= 20 || level == 10) trimLocalCaches(context, "android:$level", critical)
    }

    fun trimLocalCaches(context: Context, reason: String, critical: Boolean = false, budgetMs: Long = FairMemoryProtocol.WORK_BUDGET_MS): Boolean {
        val app = context.applicationContext ?: context
        clearAppIconCache()
        clearInstalledAppsCache()
        try { SplashScreenAdvancedApp.container(app).memoryDomains.submitPressure(critical) } catch (_: Throwable) {}
        val completed = trimMainThreadResources(critical, budgetMs)
        XMLog.i(TAG) { "trimmed caches ($reason, critical=$critical, uiCompleted=$completed)" }
        return completed
    }

    private fun trimMainThreadResources(critical: Boolean, budgetMs: Long): Boolean {
        val action = Runnable {
            FairMemorySessionStore.trimLiveActivities(critical)
            if (critical) {
                try { LumenEngine.releaseGraphics() } catch (_: Throwable) {}
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) { action.run(); return true }
        val latch = CountDownLatch(1)
        val posted = runCatching { mainHandler.post { try { action.run() } finally { latch.countDown() } } }.getOrDefault(false)
        return posted && runCatching { latch.await(budgetMs, TimeUnit.MILLISECONDS) }.getOrDefault(false)
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (context == null || intent == null) return
            val extras = intent.extras ?: return
            val common = extras.getBundle(FairMemoryProtocol.BUNDLE_COMMON) ?: return
            val notifyType = common.getInt(FairMemoryProtocol.KEY_NOTIFY_TYPE)
            val notifyId = common.getInt(FairMemoryProtocol.KEY_NOTIFY_ID)
            val reason = common.getString(FairMemoryProtocol.KEY_REASON)
            val kind = FairMemoryProtocol.kindOf(intent.action, common.getString(FairMemoryProtocol.KEY_ACTION))
            val callback = common.getBinder(FairMemoryProtocol.KEY_CALLBACK)
            val isDebugProbe = BuildConfig.DEBUG && intent.getBooleanExtra(FairMemoryProtocol.DEBUG_PROBE_EXTRA, false)

            val result = runCatching {
                when (kind) {
                    Kind.Trim -> {
                        val now = SystemClock.elapsedRealtime()
                        val prev = lastBroadcastTrimAt.get()
                        if (!isDebugProbe && prev != 0L && now - prev < MIN_BROADCAST_TRIM_INTERVAL_MS) {
                            FairMemoryProtocol.RESULT_OK
                        } else {
                            lastBroadcastTrimAt.set(now)
                            if (trimLocalCaches(context, reason ?: "trim", true)) FairMemoryProtocol.RESULT_OK else FairMemoryProtocol.RESULT_FAILED
                        }
                    }
                    Kind.Kill -> {
                        FairMemorySessionStore.persistForKill(context)
                        trimLocalCaches(context, reason ?: "kill", true)
                        FairMemoryProtocol.RESULT_OK
                    }
                    Kind.Unknown -> FairMemoryProtocol.RESULT_FAILED
                }
            }.getOrElse { XMLog.e(TAG, it) { "fair-memory handle failed" }; FairMemoryProtocol.RESULT_FAILED }

            if (callback == null) return
            val replyExtra = Bundle().apply {
                putString(FairMemoryProtocol.KEY_REPLY, if (result == FairMemoryProtocol.RESULT_OK) kind.name.lowercase() else "failed")
                if (isDebugProbe) putBoolean(FairMemoryProtocol.DEBUG_PROBE_EXTRA, true)
            }
            reply(callback, notifyType, notifyId, result, replyExtra)
        }
    }

    private fun reply(callback: IBinder, notifyType: Int, notifyId: Int, result: Int, extra: Bundle): Boolean {
        val data = Parcel.obtain()
        return try {
            data.writeInt(notifyType); data.writeInt(notifyId); data.writeInt(result); data.writeBundle(extra)
            callback.transact(FairMemoryProtocol.TRANSACTION_EXCEPTION_REPLY, data, null, IBinder.FLAG_ONEWAY)
        } catch (t: Throwable) {
            XMLog.e(TAG, t) { "fair-memory reply failed notifyId=$notifyId" }
            false
        } finally { data.recycle() }
    }
}

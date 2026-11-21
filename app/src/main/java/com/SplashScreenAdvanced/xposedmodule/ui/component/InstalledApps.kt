package com.SplashScreenAdvanced.xposedmodule.ui.component

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.SystemClock
import androidx.recyclerview.widget.RecyclerView
import com.SplashScreenAdvanced.xposedmodule.utils.HanziToPinyin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 应用列表页共用的应用基础信息
 *
 * 不含图标 —— 图标由 [bindAppIcon] 在原生列表行显示时按需加载；
 * 预计算 [pinyin] 与唯一 [stableId]，避免搜索按键和 RecyclerView 差分重复扫描。
 */
data class InstalledApp(
    val packageName: String,
    val appName: String,
    val isSystemApp: Boolean,
    val pinyin: String = HanziToPinyin.toPinyin(appName),
    val stableId: Long = computeAppStableId(packageName),
)

internal fun computeAppStableId(packageName: String): Long {
    var hash = -3750763034362895579L // FNV-1a 64-bit offset basis
    for (i in 0 until packageName.length) {
        hash = hash xor packageName[i].code.toLong()
        hash *= 1099511628211L
    }
    return if (hash == RecyclerView.NO_ID) 1L else hash
}

/**
 * 缓存有效期
 *
 * 取一分钟是个折中: 用户在几个列表页之间来回切换通常就在这个量级内, 而装/卸应用之后最多
 * 一分钟内看到的还是旧列表, 退出重进即可刷新。不做包变化广播监听是为了不引入常驻接收器
 */
private const val CACHE_TTL_MS = 60_000L

private val loadMutex = Mutex()

@Volatile
private var cache: List<InstalledApp>? = null

@Volatile
private var cachedAt = 0L

private fun validCache(): List<InstalledApp>? =
    cache?.takeIf { SystemClock.elapsedRealtime() - cachedAt < CACHE_TTL_MS }

/**
 * 读取已安装应用的基础信息, 带进程级短期缓存
 *
 * CustomScope / BgIndividual / MinDuration 等页面原先各自跑一遍
 * `getInstalledApplications()` + 对每个应用 `loadLabel()` —— 几百次 binder 调用,
 * 每进一个列表页重来一次。这里统一收口并共享结果。
 *
 * 调用方可以直接在协程里调用, 内部已切到 IO。
 */
suspend fun loadInstalledApps(context: Context): List<InstalledApp> {
    validCache()?.let { return it }

    return loadMutex.withLock {
        // 双检: 等锁期间可能已经有别的调用把缓存填好了
        validCache() ?: withContext(Dispatchers.IO) {
            val pm = context.applicationContext.packageManager
            val apps = pm.getInstalledApplications(0)
            val raw = coroutineScope {
                apps.map { appInfo ->
                    async {
                        val label = appInfo.loadLabel(pm).toString()
                        InstalledApp(
                            packageName = appInfo.packageName,
                            appName = label,
                            isSystemApp = appInfo.flags and ApplicationInfo.FLAG_SYSTEM != 0,
                            pinyin = HanziToPinyin.toPinyin(label),
                            stableId = computeAppStableId(appInfo.packageName),
                        )
                    }
                }.awaitAll()
            }
            val usedIds = HashSet<Long>(raw.size * 2)
            raw.map { entry ->
                var id = entry.stableId
                while (id == RecyclerView.NO_ID || !usedIds.add(id)) {
                    id += 1L
                    if (id == RecyclerView.NO_ID) id = 1L
                }
                if (id == entry.stableId) entry else entry.copy(stableId = id)
            }
        }.also {
            cache = it
            cachedAt = SystemClock.elapsedRealtime()
        }
    }
}

internal fun clearInstalledAppsCache() {
    cache = null
    cachedAt = 0L
}

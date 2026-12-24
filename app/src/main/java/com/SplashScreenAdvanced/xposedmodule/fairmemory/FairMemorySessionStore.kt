package com.SplashScreenAdvanced.xposedmodule.fairmemory

import android.annotation.SuppressLint
import android.content.Context
import androidx.annotation.MainThread
import androidx.core.content.edit
import com.SplashScreenAdvanced.xposedmodule.data.Route
import com.SplashScreenAdvanced.xposedmodule.ui.nativeview.NativeSettingsActivity
import java.util.Collections
import java.util.WeakHashMap

/**
 * 查杀广播到达时把当前页 token 与首页底栏索引同步写进进程私有 SP，并弱追踪存活设置页以便 TRIM 时联动释放 UI/Prewarmer。
 * 下次冷启动 [consumeRestoreBackStack] / [consumeRestoreHomeTab] 读一次后清掉, 避免每次启动都跳回旧页。
 */
object FairMemorySessionStore {
    private const val PREFS = "fair_memory_session"
    private const val KEY_PENDING = "pending_restore"
    private const val KEY_PENDING_HOME_TAB = "pending_home_tab_restore"
    private const val KEY_TOKEN = "token"
    private const val KEY_HOME_TAB = "home_tab"

    @Volatile
    private var currentToken: String = "Main"

    @Volatile
    private var currentHomeTab: Int = 0

    private val activityLock = Any()
    private val liveActivities: MutableSet<NativeSettingsActivity> =
        Collections.newSetFromMap(WeakHashMap())

    fun remember(key: Route?) {
        currentToken = key?.toFairMemoryToken() ?: "Main"
    }

    fun rememberHomeTab(tabIndex: Int) {
        currentHomeTab = tabIndex.coerceAtLeast(0)
    }

    internal fun registerActivity(activity: NativeSettingsActivity) {
        synchronized(activityLock) {
            liveActivities += activity
        }
    }

    internal fun unregisterActivity(activity: NativeSettingsActivity) {
        synchronized(activityLock) {
            liveActivities -= activity
        }
    }

    @MainThread
    internal fun trimLiveActivities(critical: Boolean) {
        val snapshot = synchronized(activityLock) { liveActivities.toList() }
        snapshot.forEach { activity ->
            if (!activity.isDestroyed) {
                try { activity.trimUiMemory(critical) } catch (_: Throwable) {}
            }
        }
    }

    @SuppressLint("ApplySharedPref")
    fun persistForKill(context: Context) {
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit(commit = true) {
                putBoolean(KEY_PENDING, true)
                putBoolean(KEY_PENDING_HOME_TAB, true)
                putString(KEY_TOKEN, currentToken)
                putInt(KEY_HOME_TAB, currentHomeTab)
            }
    }

    fun consumeRestoreBackStack(context: Context): List<Route> {
        val prefs = context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_PENDING, false)) return listOf(Route.Main)
        prefs.edit { putBoolean(KEY_PENDING, false) }
        return restoreBackStackFromToken(prefs.getString(KEY_TOKEN, null))
    }

    fun consumeRestoreHomeTab(context: Context): Int {
        val prefs = context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_PENDING_HOME_TAB, false)) return 0
        prefs.edit { putBoolean(KEY_PENDING_HOME_TAB, false) }
        return prefs.getInt(KEY_HOME_TAB, 0).coerceAtLeast(0)
    }
}

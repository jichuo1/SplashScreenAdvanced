package com.SplashScreenAdvanced.xposedmodule.utils

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import com.SplashScreenAdvanced.xposedmodule.data.preference.PreferenceKey
import com.SplashScreenAdvanced.xposedmodule.data.preference.Preferences
import com.SplashScreenAdvanced.xposedmodule.manager.XposedServiceManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

class RemotePreferenceStore(
    context: Context,
    private val xposedManager: XposedServiceManager,
) {
    private val remotePrefs: SharedPreferences?
        get() = xposedManager.currentService?.getRemotePreferences(Preferences.NAME)

    private val localMirror: SharedPreferences =
        context.applicationContext.getSharedPreferences(MIRROR_NAME, Context.MODE_PRIVATE)
    private val writeLock = Any()
    private val snapshot = ConcurrentHashMap<String, Any>()
    private val pendingWrites = ConcurrentHashMap<String, Any>()
    private val _globalReloadEvent = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val globalReloadEvent = _globalReloadEvent.asSharedFlow()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    init {
        scope.launch {
            xposedManager.serviceFlow.collect { service ->
                synchronized(writeLock) {
                    if (service != null) flushPendingWritesLocked()
                    snapshot.clear()
                    // 保留尚未落盘的挂起写入，避免服务重连瞬间回读旧值覆盖用户最新操作
                    pendingWrites.forEach { (k, v) ->
                        snapshot[k] = if (v is Set<*>) HashSet(v) else v
                    }
                    if (service != null) syncMirror()
                }
                if (service != null) _globalReloadEvent.emit(Unit)
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    fun <T : Any> get(key: PreferenceKey<T>): T {
        snapshot[key.name]?.let { return it as T }
        val prefs = remotePrefs ?: return if (key.name in MIRRORED_KEYS) readFrom(localMirror, key) else key.default
        val fresh = readFrom(prefs, key)
        val stored: Any = if (fresh is Set<*>) HashSet(fresh) else fresh
        snapshot[key.name] = stored
        return stored as T
    }

    private fun syncMirror() {
        val remote = runCatching { remotePrefs?.all }.getOrNull() ?: return
        localMirror.edit {
            MIRRORED_KEYS.forEach { name -> remote[name]?.let { putAny(name, it) } ?: remove(name) }
        }
    }

    private fun SharedPreferences.Editor.putAny(name: String, value: Any) {
        when (value) {
            is Boolean -> putBoolean(name, value)
            is Int -> putInt(name, value)
            is Long -> putLong(name, value)
            is Float -> putFloat(name, value)
            is String -> putString(name, value)
            is Set<*> -> putStringSet(name, value.filterIsInstance<String>().toSet())
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T : Any> readFrom(prefs: SharedPreferences, key: PreferenceKey<T>): T = when (key.default) {
        is Boolean -> prefs.getBoolean(key.name, key.default as Boolean) as T
        is Int -> prefs.getInt(key.name, key.default as Int) as T
        is Long -> prefs.getLong(key.name, key.default as Long) as T
        is Float -> prefs.getFloat(key.name, key.default as Float) as T
        is String -> (prefs.getString(key.name, key.default as String) ?: key.default) as T
        is Set<*> -> {
            val def = (key.default as? Set<String>) ?: emptySet()
            (prefs.getStringSet(key.name, def) ?: def) as T
        }
        else -> key.default
    }

    fun <T : Any> put(key: PreferenceKey<T>, value: T) = synchronized(writeLock) {
        val stored: Any = if (value is Set<*>) HashSet(value as Set<*>) else value
        snapshot[key.name] = stored
        if (key.name in MIRRORED_KEYS) localMirror.edit { putAny(key.name, stored) }
        val prefs = remotePrefs
        if (prefs != null && writeTo(prefs, key.name, stored)) {
            pendingWrites.remove(key.name)
        } else {
            pendingWrites[key.name] = stored
        }
    }

    private fun writeTo(prefs: SharedPreferences, name: String, value: Any): Boolean =
        runCatching { prefs.edit { putAny(name, value) }; true }.getOrDefault(false)

    private fun flushPendingWritesLocked() {
        if (pendingWrites.isEmpty()) return
        val prefs = remotePrefs ?: return
        for ((k, v) in pendingWrites.entries.toList()) {
            if (writeTo(prefs, k, v)) pendingWrites.remove(k, v)
        }
    }

    fun setAll(map: Map<String, Any>) = synchronized(writeLock) {
        val prefs = remotePrefs ?: throw IllegalStateException("Xposed remote preferences unavailable")
        val committed = prefs.edit().apply {
            map.forEach { (k, v) -> putAny(k, v) }
            putInt(Preferences.Module.SP_VERSION.name, Preferences.VERSION)
        }.commit()
        if (!committed) throw IllegalStateException("Failed to persist restored preferences")
        snapshot.clear()
        pendingWrites.clear()
        localMirror.edit { MIRRORED_KEYS.forEach { name -> map[name]?.let { putAny(name, it) } ?: remove(name) } }
    }

    fun ensureVersionStamped() {
        synchronized(writeLock) {
            val prefs = remotePrefs ?: return
            if (prefs.getInt(Preferences.Module.SP_VERSION.name, -1) == Preferences.VERSION) return
            prefs.edit(commit = true) { putInt(Preferences.Module.SP_VERSION.name, Preferences.VERSION) }
            snapshot[Preferences.Module.SP_VERSION.name] = Preferences.VERSION
        }
    }

    fun getAll(): Map<String, *>? = remotePrefs?.all

    fun clearAll() = synchronized(writeLock) {
        val prefs = remotePrefs ?: throw IllegalStateException("Xposed remote preferences unavailable")
        if (!prefs.edit().clear().commit()) throw IllegalStateException("Failed to clear preferences")
        snapshot.clear()
        pendingWrites.clear()
        localMirror.edit { clear() }
    }

    private companion object {
        const val MIRROR_NAME = "ssa_app_preferences_mirror"
        val MIRRORED_KEYS = setOf(
            Preferences.Module.UI_STYLE.name,
            Preferences.Module.SPLIT_VIEW.name,
            Preferences.Module.MODULE_APP_BLUR.name,
            Preferences.Module.AUTO_UPDATE_CHECK.name,
            Preferences.Module.UPDATE_CHANNEL.name,
            Preferences.Icon.ENHANCE_GPU.name,
            Preferences.Icon.ENABLE_REMOVE_ICON_STROKE.name,
        )
    }
}

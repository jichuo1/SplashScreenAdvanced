package com.SplashScreenAdvanced.xposedmodule.repository

import android.content.Context
import android.net.Uri
import com.SplashScreenAdvanced.xposedmodule.data.preference.PreferenceKey
import com.SplashScreenAdvanced.xposedmodule.data.preference.Preferences
import com.SplashScreenAdvanced.xposedmodule.state.NativeUiConfig
import com.SplashScreenAdvanced.xposedmodule.utils.RemotePreferenceStore
import com.SplashScreenAdvanced.xposedmodule.utils.XMLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException

class GlobalPreferencesRepository(
    private val context: Context,
    private val prefStore: RemotePreferenceStore,
) {
    private val _uiConfigFlow = MutableStateFlow(readUiConfig())
    val uiConfigFlow = _uiConfigFlow.asStateFlow()

    private val _globalReloadEvent = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val globalReloadEvent = _globalReloadEvent.asSharedFlow()

    private val _preferenceUpdates = MutableSharedFlow<PreferenceKey<*>>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val preferenceUpdates = _preferenceUpdates.asSharedFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    init {
        initAndCheck()
        scope.launch {
            prefStore.globalReloadEvent.collect { initAndCheck(); _globalReloadEvent.emit(Unit) }
        }
    }

    private fun initAndCheck() {
        prefStore.ensureVersionStamped()
        XMLog.isDebugEnabled = prefStore.get(Preferences.Log.ENABLE_LOG)
        _uiConfigFlow.value = readUiConfig()
    }

    private fun readUiConfig() = NativeUiConfig(
        isSplitScreenEnabled = prefStore.get(Preferences.Module.SPLIT_VIEW),
        isBlurEnabled = prefStore.get(Preferences.Module.MODULE_APP_BLUR),
        paletteStyle = prefStore.get(Preferences.Module.UI_STYLE),
    )

    fun <T : Any> get(key: PreferenceKey<T>): T = prefStore.get(key)

    fun <T : Any> update(key: PreferenceKey<T>, value: T) {
        prefStore.put(key, value)
        _preferenceUpdates.tryEmit(key)
        when (key) {
            Preferences.Module.SPLIT_VIEW -> _uiConfigFlow.update { it.copy(isSplitScreenEnabled = value as Boolean) }
            Preferences.Module.MODULE_APP_BLUR -> _uiConfigFlow.update { it.copy(isBlurEnabled = value as Boolean) }
            Preferences.Module.UI_STYLE -> _uiConfigFlow.update { it.copy(paletteStyle = value as Int) }
            Preferences.Log.ENABLE_LOG -> XMLog.isDebugEnabled = value as Boolean
        }
    }

    suspend fun exportBackup(uri: Uri): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val kvs = prefStore.getAll() ?: throw IllegalStateException("SharedPreferences not initialized")
            val out = context.contentResolver.openOutputStream(uri) ?: throw IOException("Can't open output stream")
            val json = JSONObject()
            for ((k, v) in kvs) {
                if (k in Preferences.BACKUP_BLACKLIST) continue
                json.put(k, when (v) {
                    is Int -> "#i#$v"
                    is Float -> "#f#$v"
                    is Long -> "#l#$v"
                    is Set<*> -> v.joinToString(",", "[", "]")
                    else -> v
                })
            }
            out.bufferedWriter().use { it.write(json.toString()) }
        }
    }

    suspend fun importBackup(uri: Uri): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val stream = context.contentResolver.openInputStream(uri) ?: throw IOException("Can't open input stream")
            val json = JSONObject(stream.bufferedReader().use { it.readText() })
            if (!checkBackupFileValid(json)) throw IllegalArgumentException("Unsupported backup version or invalid file format")
            val kvs = mutableMapOf<String, Any>()
            for (k in json.keys()) {
                if (k in Preferences.BACKUP_BLACKLIST) continue
                when (val v = json.get(k)) {
                    is Boolean, is Int, is Long, is Float -> kvs[k] = v
                    is Double -> kvs[k] = v.toFloat()
                    is String -> kvs[k] = when {
                        v.startsWith("[") && v.endsWith("]") ->
                            v.removeSurrounding("[", "]").replace(" ", "").split(",").filter(String::isNotEmpty).toHashSet()
                        v.startsWith("#i#") -> v.removePrefix("#i#").toIntOrNull() ?: v
                        v.startsWith("#l#") -> v.removePrefix("#l#").toLongOrNull() ?: v
                        v.startsWith("#f#") -> v.removePrefix("#f#").toFloatOrNull() ?: v
                        else -> v
                    }
                }
            }
            prefStore.setAll(kvs)
            initAndCheck()
            _globalReloadEvent.emit(Unit)
        }
    }

    suspend fun resetSettings(): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching { prefStore.clearAll(); initAndCheck(); _globalReloadEvent.emit(Unit) }
    }

    private fun checkBackupFileValid(json: JSONObject): Boolean {
        val key = Preferences.Module.SP_VERSION.name
        if (!json.has(key)) return true
        return runCatching {
            when (val v = json.get(key)) {
                is Int -> v <= Preferences.VERSION
                is String -> v.removePrefix("#i#").toInt() <= Preferences.VERSION
                else -> false
            }
        }.getOrDefault(false)
    }
}

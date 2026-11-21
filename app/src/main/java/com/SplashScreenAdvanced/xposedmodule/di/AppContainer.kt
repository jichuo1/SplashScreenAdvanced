package com.SplashScreenAdvanced.xposedmodule.di

import android.content.Context
import com.SplashScreenAdvanced.xposedmodule.fairmemory.AppMemoryDomains
import com.SplashScreenAdvanced.xposedmodule.manager.XposedServiceManager
import com.SplashScreenAdvanced.xposedmodule.repository.GlobalPreferencesRepository
import com.SplashScreenAdvanced.xposedmodule.state.GlobalUIViewModel
import com.SplashScreenAdvanced.xposedmodule.utils.RemotePreferenceStore

/**
 * 零反射进程级依赖容器，替代 Koin 运行期解析与 Dex/启动开销。
 */
class AppContainer(context: Context) {
    private val appContext: Context = context.applicationContext ?: context

    val serviceManager: XposedServiceManager by lazy { XposedServiceManager() }

    val preferenceStore: RemotePreferenceStore by lazy { RemotePreferenceStore(appContext, serviceManager) }

    val preferencesRepository: GlobalPreferencesRepository by lazy {
        GlobalPreferencesRepository(appContext, preferenceStore)
    }

    val uiState: GlobalUIViewModel by lazy {
        GlobalUIViewModel(preferencesRepository, serviceManager)
    }

    val memoryDomains: AppMemoryDomains by lazy { AppMemoryDomains(appContext) }

    /** 预热与启动同步依赖（对齐原 createdAtStart() 行为） */
    fun start() {
        serviceManager
        preferencesRepository
    }
}

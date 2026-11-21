package com.SplashScreenAdvanced.xposedmodule

import android.app.Application
import android.content.Context
import com.SplashScreenAdvanced.xposedmodule.di.AppContainer
import com.SplashScreenAdvanced.xposedmodule.fairmemory.FairMemoryController
import com.SplashScreenAdvanced.xposedmodule.utils.PerfTrace
import com.lumen.coacervation.engine.LumenEngine
import com.lumen.coacervation.engine.LumenEngineConfig
import com.lumen.coacervation.engine.LumenStorageNames

class SplashScreenAdvancedApp : Application() {
    lateinit var appContainer: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        PerfTrace.section("app.onCreate") { init() }
    }

    private fun init() {
        PerfTrace.section("app.lumen.configure") {
            LumenEngine.configure(LumenEngineConfig(LumenStorageNames(
                skinPreferences = "ssa_lumen_skin",
                realtimeCapturePreferences = "ssa_lumen_capture",
                backgroundPreferences = "ssa_lumen_background",
                backgroundAssetDirectory = "ssa_lumen_background_assets",
            )))
        }
        PerfTrace.section("app.container") {
            appContainer = AppContainer(this).also { it.start() }
        }
        PerfTrace.section("app.fairmemory") {
            FairMemoryController.install(this)
            appContainer.memoryDomains.attachBudgetObserver()
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        FairMemoryController.onAndroidTrimMemory(this, level)
    }

    override fun onLowMemory() {
        super.onLowMemory()
        FairMemoryController.trimLocalCaches(this, "onLowMemory", critical = true)
    }

    companion object {
        @Volatile
        private var fallbackContainer: AppContainer? = null

        fun container(context: Context): AppContainer {
            val app = context.applicationContext ?: context
            if (app is SplashScreenAdvancedApp && app::appContainer.isInitialized) {
                return app.appContainer
            }
            return fallbackContainer ?: synchronized(this) {
                fallbackContainer ?: AppContainer(app).also {
                    it.start()
                    fallbackContainer = it
                }
            }
        }
    }
}

package com.SplashScreenAdvanced.xposedmodule.hook.utils

/**
 * Pure-JVM state machine guarding `SystemUIHooker` classLoader selection and `Application.attach`
 * one-shot registration against repeated `onPackageLoaded` / `onPackageReady` callbacks and
 * framework-null `ClassLoader` values (especially under `-Xno-param-assertions`).
 */
internal class SystemUIBootstrapState {

    companion object {
        const val PRIORITY_NONE = 0
        const val PRIORITY_LOADED_SECONDARY = 1
        const val PRIORITY_LOADED_FIRST = 2
        const val PRIORITY_READY_SECONDARY = 3
        const val PRIORITY_READY_FIRST = 4
        const val PRIORITY_APPLICATION = 5
    }

    data class PackageEventDecision(
        val shouldArmAttach: Boolean,
        val classLoaderUpdated: Boolean,
        val ignoredNullLoader: Boolean,
        val effectiveLoader: ClassLoader?,
    )

    data class CaptureDecision(
        val proceed: Boolean,
        val missingClassLoader: Boolean,
        val effectiveLoader: ClassLoader?,
    )

    private val lock = Any()
    private var priority = PRIORITY_NONE
    private var attachArmed = false
    private var hooked = false

    @Volatile
    var classLoader: ClassLoader? = null
        private set

    val isAttachArmed: Boolean
        get() = synchronized(lock) { attachArmed }

    val isHooked: Boolean
        get() = synchronized(lock) { hooked }

    /**
     * Records a package lifecycle callback (`onPackageLoaded` or `onPackageReady`).
     *
     * Never overwrites a previously captured non-null `ClassLoader` with `null` or a lower-priority
     * event, and only requests arming `Application.attach` once.
     */
    fun onPackageEvent(
        loader: ClassLoader?,
        isFirstPackage: Boolean,
        isPackageReady: Boolean,
    ): PackageEventDecision = synchronized(lock) {
        if (hooked) {
            return PackageEventDecision(
                shouldArmAttach = false,
                classLoaderUpdated = false,
                ignoredNullLoader = loader == null,
                effectiveLoader = classLoader,
            )
        }

        if (loader == null) {
            return PackageEventDecision(
                shouldArmAttach = isPackageReady && !attachArmed,
                classLoaderUpdated = false,
                ignoredNullLoader = true,
                effectiveLoader = classLoader,
            )
        }

        val incomingPriority = when {
            isPackageReady && isFirstPackage -> PRIORITY_READY_FIRST
            isPackageReady -> PRIORITY_READY_SECONDARY
            isFirstPackage -> PRIORITY_LOADED_FIRST
            else -> PRIORITY_LOADED_SECONDARY
        }

        val updated = classLoader == null || incomingPriority > priority
        if (updated) {
            classLoader = loader
            priority = incomingPriority
        }

        PackageEventDecision(
            shouldArmAttach = !attachArmed,
            classLoaderUpdated = updated,
            ignoredNullLoader = false,
            effectiveLoader = classLoader,
        )
    }

    /** Marks the `Application.attach` hook as successfully armed. */
    fun markAttachArmed() {
        synchronized(lock) {
            attachArmed = true
        }
    }

    /**
     * Claims the one-shot SystemUI Application capture and upgrades `classLoader` when the
     * previous loader came from `onPackageLoaded` or was missing.
     */
    fun onApplicationCaptured(appClassLoader: ClassLoader?): CaptureDecision = synchronized(lock) {
        if (hooked) {
            return CaptureDecision(
                proceed = false,
                missingClassLoader = false,
                effectiveLoader = null,
            )
        }
        hooked = true
        if (appClassLoader != null && (classLoader == null || priority < PRIORITY_READY_FIRST)) {
            classLoader = appClassLoader
            priority = PRIORITY_APPLICATION
        }
        val resolved = classLoader
        if (resolved == null) {
            CaptureDecision(
                proceed = false,
                missingClassLoader = true,
                effectiveLoader = null,
            )
        } else {
            CaptureDecision(
                proceed = true,
                missingClassLoader = false,
                effectiveLoader = resolved,
            )
        }
    }

    /** Restores bootstrap state during API 102 hot reload. */
    fun onReHook(savedLoader: ClassLoader?, appClassLoader: ClassLoader?): ClassLoader? {
        val resolved = savedLoader ?: appClassLoader ?: return null
        synchronized(lock) {
            classLoader = resolved
            priority = PRIORITY_APPLICATION
            attachArmed = true
            hooked = true
        }
        return resolved
    }
}

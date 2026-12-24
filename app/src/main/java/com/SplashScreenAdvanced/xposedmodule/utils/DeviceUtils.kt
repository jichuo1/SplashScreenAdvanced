package com.SplashScreenAdvanced.xposedmodule.utils

import android.os.Build
import com.SplashScreenAdvanced.xposedmodule.hook.utils.toClass
import com.SplashScreenAdvanced.xposedmodule.hook.utils.toClassOrNull

/** 进程内设备与 ROM 判定（保留 `isHyperOS` = MIUI 系、`isColorOS` = Oplus/realme 系语义）。 */
object DeviceUtils {
    /** Android 18 (API 38) 前瞻判断，同时覆盖未定稿 Preview/Canary 镜像。 */
    const val API_ANDROID_18 = 38

    val isAndroid18OrAbove: Boolean
        get() = Build.VERSION.SDK_INT >= API_ANDROID_18 ||
            (Build.VERSION.SDK_INT == 37 && Build.VERSION.PREVIEW_SDK_INT > 0)

    val isHyperOS: Boolean by lazy { "android.miui.R".toClassOrNull() != null }

    val isColorOS: Boolean by lazy {
        "oppo.R".toClassOrNull() != null ||
            "com.color.os.ColorBuild".toClassOrNull() != null ||
            "oplus.R".toClassOrNull() != null
    }

    val isAfterlifeOS: Boolean by lazy { getSysProp("ro.afterlife.version").isNotEmpty() }

    private val sysPropGet by lazy {
        runCatching { "android.os.SystemProperties".toClass().getMethod("get", String::class.java) }.getOrNull()
    }

    private fun getSysProp(key: String): String = runCatching {
        sysPropGet?.invoke(null, key) as? String
    }.getOrNull().orEmpty()

    private val romPropKeys = linkedMapOf(
        "ro.mi.os.version.name" to "HyperOS",
        "ro.miui.ui.version.name" to "MIUI",
        "ro.build.version.oplusrom" to "ColorOS",
        "ro.rom.version" to "OnePlus",
        "ro.vivo.os.name" to "OriginOS",
        "ro.vivo.os.version" to "OriginOS",
        "ro.vivo.rom.version" to "FuntouchOS",
        "ro.build.version.emui" to "EMUI",
        "hw_sc.build.platform.version" to "HarmonyOS",
        "ro.honor.build.display.id" to "MagicOS",
        "ro.smartisan.version" to "SmartisanOS",
        "ro.tranos.version" to "HiOS",
        "ro.xos.version" to "XOS",
        "ro.build.rom.id" to "Nubia",
        "ro.build.MiFavor_version" to "MiFavor",
        "ro.lineage.version" to "LineageOS",
        "ro.crdroid.version" to "crDroid",
        "ro.evolution.version" to "EvolutionX",
        "ro.pe.version" to "PixelExperience",
        "ro.rising.version" to "RisingOS",
        "ro.afterlife.version" to "AfterlifeOS",
        "ro.superior.version" to "SuperiorOS",
        "ro.projectelixir.version" to "ProjectElixir",
    )

    fun apiTag(): String = if (Build.VERSION.PREVIEW_SDK_INT > 0) {
        "${Build.VERSION.SDK_INT}+preview${Build.VERSION.PREVIEW_SDK_INT}(${Build.VERSION.CODENAME})"
    } else {
        "${Build.VERSION.SDK_INT}"
    }

    fun describeRom(): String {
        val seen = HashSet<String>()
        val tags = romPropKeys.mapNotNull { (key, label) ->
            if (label in seen) return@mapNotNull null
            getSysProp(key)
                .takeIf { it.isNotEmpty() && !it.equals("unknown", ignoreCase = true) }
                ?.let { seen += label; "$label=$it" }
        }.toMutableList()
        if (Build.DISPLAY.contains("flyme", ignoreCase = true)) tags += "Flyme=${Build.DISPLAY}"
        val rom = if (tags.isEmpty()) Build.MANUFACTURER else tags.joinToString("+")
        return "$rom/API${apiTag()}"
    }
}

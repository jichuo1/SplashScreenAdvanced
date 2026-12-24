package com.SplashScreenAdvanced.xposedmodule.utils

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Resources
import android.content.res.XmlResourceParser
import android.graphics.drawable.Drawable
import androidx.core.content.res.ResourcesCompat
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserException
import org.xmlpull.v1.XmlPullParserFactory
import java.io.IOException
import java.io.InputStream
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/** 图标包解析器（appfilter.xml 惰性解析 + ConstantState LRU 缓存 + 启动组件名缓存）。 */
class IconPackManager(context: Context, private val packageName: String? = null) {
    private val mContext: Context = context.applicationContext ?: context
    private val loadLock = Any()
    @Volatile private var mLoaded = false
    private val mPackagesDrawables = HashMap<String?, String?>()
    private var iconPackRes: Resources? = null
    private val packageComponentCache = ConcurrentHashMap<String, String>()
    private val drawableCache = object : LinkedHashMap<String, Drawable.ConstantState>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Drawable.ConstantState>) = size > 64
    }

    @SuppressLint("DiscouragedApi")
    private fun load() {
        synchronized(loadLock) {
            if (mLoaded) return
            val pkg = packageName
            if (pkg.isNullOrBlank()) {
                mLoaded = true
                return
            }
            var parser: XmlResourceParser? = null
            var appFilterStream: InputStream? = null
            try {
                val res = mContext.packageManager.getResourcesForApplication(pkg)
                iconPackRes = res
                val appFilterId = res.getIdentifier("appfilter", "xml", pkg)
                val xpp: XmlPullParser? = if (appFilterId > 0) {
                    res.getXml(appFilterId).also { parser = it }
                } else {
                    runCatching {
                        appFilterStream = res.assets.open("appfilter.xml")
                        XmlPullParserFactory.newInstance().apply { isNamespaceAware = true }.newPullParser().apply {
                            setInput(appFilterStream, "utf-8")
                        }
                    }.getOrNull()
                }
                if (xpp != null) {
                    var event = xpp.eventType
                    while (event != XmlPullParser.END_DOCUMENT) {
                        if (event == XmlPullParser.START_TAG && xpp.name == "item") {
                            var comp: String? = null; var drawable: String? = null
                            for (i in 0 until xpp.attributeCount) {
                                when (xpp.getAttributeName(i)) {
                                    "component" -> comp = xpp.getAttributeValue(i)
                                    "drawable" -> drawable = xpp.getAttributeValue(i)
                                }
                            }
                            if (!mPackagesDrawables.containsKey(comp)) mPackagesDrawables[comp] = drawable
                        }
                        event = xpp.next()
                    }
                }
            } catch (e: PackageManager.NameNotFoundException) {
                XMLog.w { "IconPackManager: icon pack $pkg not installed: ${e.message}" }
            } catch (e: Resources.NotFoundException) {
                XMLog.w { "IconPackManager: appfilter resource missing: ${e.message}" }
            } catch (e: XmlPullParserException) {
                XMLog.w { "IconPackManager: appfilter XML parse failed: ${e.message}" }
            } catch (e: IOException) {
                XMLog.w { "IconPackManager: appfilter IO failed: ${e.message}" }
            } finally {
                try { parser?.close() } catch (_: Throwable) {}
                try { appFilterStream?.close() } catch (_: Throwable) {}
                mLoaded = true
            }
        }
    }

    @SuppressLint("DiscouragedApi")
    private fun loadDrawable(drawableName: String): Drawable? {
        val res = iconPackRes ?: return null
        synchronized(drawableCache) { drawableCache[drawableName] }?.let { return it.newDrawable(res) }
        val id = res.getIdentifier(drawableName, "drawable", packageName)
        if (id <= 0) return null
        val drawable = ResourcesCompat.getDrawable(res, id, null) ?: return null
        drawable.constantState?.let { cs -> synchronized(drawableCache) { drawableCache[drawableName] = cs } }
        return drawable
    }

    @SuppressLint("DiscouragedApi")
    fun getIconByPackageName(appPackageName: String?): Drawable? {
        if (!mLoaded) load()
        val res = iconPackRes ?: return null
        if (appPackageName == null) return null
        val component = packageComponentCache.getOrPut(appPackageName) {
            mContext.packageManager.getLaunchIntentForPackage(appPackageName)?.component?.toString() ?: ""
        }.takeIf { it.isNotEmpty() }
        mPackagesDrawables[component]?.let { return loadDrawable(it) }
        if (component != null) {
            val start = component.indexOf('{') + 1
            val end = component.indexOf('}', start)
            if (end > start) {
                val guessed = component.substring(start, end).lowercase(Locale.getDefault()).replace('.', '_').replace('/', '_')
                if (res.getIdentifier(guessed, "drawable", packageName) > 0) return loadDrawable(guessed)
            }
        }
        return null
    }

    fun getIconByComponentName(componentName: String?): Drawable? {
        if (!mLoaded) load()
        return mPackagesDrawables[componentName]?.let(::loadDrawable)
    }

    fun getAvailableIconPacks(): Map<String, String> {
        val iconPacks = linkedMapOf("None" to "None")
        val pm = mContext.packageManager
        ICON_PACK_ACTIONS.flatMap { pm.queryIntentActivities(Intent(it), PackageManager.GET_META_DATA) }.forEach { ri ->
            val pkg = ri.activityInfo.packageName
            if (pkg !in iconPacks) {
                runCatching { pm.getApplicationLabel(pm.getApplicationInfo(pkg, PackageManager.GET_META_DATA)).toString() }
                    .onSuccess { iconPacks[pkg] = it }
                    .onFailure { XMLog.w { "IconPackManager: icon pack $pkg not found" } }
            }
        }
        return iconPacks
    }

    companion object {
        private val ICON_PACK_ACTIONS = listOf(
            "org.adw.launcher.THEMES", "org.adw.launcher.icons.ACTION_PICK_ICON", "com.anddoes.launcher.THEME",
            "com.dlto.atom.launcher.THEME", "com.gau.go.launcherex.theme", "com.zeroteam.zerolauncher.theme",
            "com.fede.launcher.THEME_ICONPACK", "com.gtp.nextlauncher.theme", "com.gridappsinc.launcher.theme.apk_action",
            "com.teslacoilsw.launcher.THEME", "com.novalauncher.THEME", "ch.deletescape.lawnchair.ICONPACK",
            "com.lge.launcher2.THEME", "net.oneplus.launcher.icons.ACTION_PICK_ICON", "com.spocky.projengmenu.icons.ACTION_PICK_ICON",
            "ginlemon.smartlauncher.THEMES", "home.solo.launcher.free.THEMES", "home.solo.launcher.free.ACTION_ICON",
            "com.sonymobile.home.ICON_PACK", "com.tsf.shell.themes", "com.phonemetra.turbo.launcher.THEMES",
            "com.phonemetra.turbo.launcher.icons.ACTION_PICK_ICON", "mobi.bbase.ahome.THEME", "com.rogro.GDE.THEME.1",
            "com.android.dxtop.launcher.THEME", "cdproductions.crazyicons.TWO",
        )
    }
}

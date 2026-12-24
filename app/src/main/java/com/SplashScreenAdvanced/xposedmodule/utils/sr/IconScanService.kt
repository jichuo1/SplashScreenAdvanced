package com.SplashScreenAdvanced.xposedmodule.utils.sr

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.SplashScreenAdvanced.xposedmodule.R
import com.SplashScreenAdvanced.xposedmodule.SplashScreenAdvancedApp
import com.SplashScreenAdvanced.xposedmodule.data.preference.Preferences
import com.SplashScreenAdvanced.xposedmodule.utils.DeviceUtils
import com.SplashScreenAdvanced.xposedmodule.utils.enhance.IconEnhanceEngine
import com.SplashScreenAdvanced.xposedmodule.utils.enhance.Resampler
import com.SplashScreenAdvanced.xposedmodule.wrapper.NoStrokeAdaptiveIconDrawable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean

/** 离线超分工厂扫描前台服务（支持去描边、无损 WebP 多尺寸变体与 Android 18+ cgroup 内存及时释放）。 */
class IconScanService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureChannel()
        startForeground(
            NOTIFICATION_ID,
            buildNotification(0, 0, null),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
        if (intent?.action == ACTION_CANCEL) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        if (!running.compareAndSet(false, true)) return START_NOT_STICKY

        scope.launch {
            try {
                runScan()
            } finally {
                running.set(false)
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private suspend fun runScan() {
        val pm = packageManager
        val container = SplashScreenAdvancedApp.container(this)
        val useGpu = container.preferenceStore.get(Preferences.Icon.ENHANCE_GPU)
        val removeStroke = DeviceUtils.isHyperOS &&
            container.preferenceStore.get(Preferences.Icon.ENABLE_REMOVE_ICON_STROKE)
        if (useGpu) {
            try { NcnnSr.init(this) } catch (_: Throwable) {}
        }

        val target = targetIconSizePx()
        val sizes = listOf(target, (target * NO_BACKGROUND_SCALE).toInt()).distinct()
        val wantedSizes = sizes.toSet()
        val requestDensity = ((sizes.maxOrNull() ?: target) * 2).coerceIn(320, 960)

        val packages: List<PackageInfo> = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getInstalledPackages(PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getInstalledPackages(0)
            }
        }.getOrDefault(emptyList())
        val total = packages.size

        val domains = container.memoryDomains
        domains.restoreNormalBudget()
        val scratch = Resampler.Scratch()
        val webpBuffer = ByteArrayOutputStream(32 * 1024)

        val index = IconCacheStore.readIndex(this)
        var scanned = 0
        var lastNotifyAt = 0L

        try {
            for (packageInfo in packages) {
                if (!currentCoroutineContext().isActive) break
                var pressureWaits = 0
                while (domains.isUnderCriticalPressure && currentCoroutineContext().isActive && pressureWaits++ < 20) {
                    delay(150L)
                }
                if (!currentCoroutineContext().isActive) break
                scanned++
                val app = packageInfo.applicationInfo ?: continue
                val pkg = packageInfo.packageName
                if (pkg == packageName) continue

                val cached = index.entries[pkg]
                val upToDate = cached != null &&
                    cached.versionCode == packageInfo.longVersionCode &&
                    cached.lastUpdateTime == packageInfo.lastUpdateTime &&
                    cached.strokeStripped == removeStroke &&
                    cached.variants.map { it.size }.toSet() == wantedSizes &&
                    cached.allFiles().all { IconCacheStore.fileFor(this, it).isFile }
                if (!upToDate) {
                    val drawable = loadIcon(pm, app, requestDensity, removeStroke)
                    val variants = drawable?.let { icon ->
                        sizes.mapNotNull { size -> renderVariant(icon, pkg, size, useGpu, scratch, webpBuffer) }
                    }.orEmpty()
                    if (variants.size == sizes.size) {
                        val entry = IconCacheStore.Entry(
                            file = variants.first().file,
                            versionCode = packageInfo.longVersionCode,
                            lastUpdateTime = packageInfo.lastUpdateTime,
                            targetSize = variants.first().size,
                            createdAt = System.currentTimeMillis(),
                            variants = variants,
                            strokeStripped = removeStroke,
                        )
                        if (IconCacheStore.putEntry(this, pkg, entry)) {
                            cached?.allFiles()?.forEach { IconCacheStore.fileFor(this, it).delete() }
                        }
                    }
                }

                val now = System.currentTimeMillis()
                if (now - lastNotifyAt > NOTIFY_INTERVAL_MS) {
                    lastNotifyAt = now
                    notify(buildNotification(scanned, total, pkg))
                }
            }
            notify(buildNotification(scanned, total, null))
            sweepOrphans()
        } finally {
            NcnnSr.release()
            domains.restoreNormalBudget()
        }
    }

    private fun sweepOrphans() {
        try {
            val keep = IconCacheStore.readIndex(this).entries.values
                .flatMapTo(HashSet()) { it.allFiles() }
            IconCacheStore.cacheFiles(this).forEach { file ->
                if (file.name !in keep) file.delete()
            }
        } catch (_: Throwable) {
        }
    }

    private fun loadIcon(
        pm: PackageManager,
        app: ApplicationInfo,
        densityDpi: Int,
        removeStroke: Boolean,
    ): Drawable? {
        var appRes: Resources? = null
        val loaded = if (app.icon != 0) {
            runCatching {
                val res = pm.getResourcesForApplication(app)
                appRes = res
                res.getDrawableForDensity(app.icon, densityDpi, null)
            }.getOrNull()
        } else {
            null
        } ?: runCatching { app.loadIcon(pm) }.getOrNull() ?: return null
        return if (removeStroke) NoStrokeAdaptiveIconDrawable.stripStroke(loaded, appRes) else loaded
    }

    @android.annotation.SuppressLint("DiscouragedApi")
    private fun targetIconSizePx(): Int {
        val res = Resources.getSystem()
        val id = res.getIdentifier("starting_surface_icon_size", "dimen", "android")
        val px = if (id != 0) res.getDimensionPixelSize(id) else (DEFAULT_ICON_DP * res.displayMetrics.density).toInt()
        return px.coerceIn(64, 1024)
    }

    private fun renderVariant(
        drawable: Drawable,
        pkg: String,
        size: Int,
        useGpu: Boolean,
        scratch: Resampler.Scratch,
        webpBuffer: ByteArrayOutputStream,
    ): IconCacheStore.Variant? {
        var bitmap: Bitmap? = null
        val bytes = runCatching {
            bitmap = IconEnhanceEngine.enhanceOffline(drawable, size, scratch, useGpu)
            bitmap?.let {
                webpBuffer.reset()
                it.compress(Bitmap.CompressFormat.WEBP_LOSSLESS, 100, webpBuffer)
                webpBuffer.toByteArray()
            }
        }.getOrNull()
        bitmap?.recycle()
        if (bytes == null) return null
        val name = IconCacheStore.fileNameFor(pkg, size, System.currentTimeMillis())
        return if (IconCacheStore.putFile(this, name, bytes)) IconCacheStore.Variant(size, name) else null
    }

    private fun ensureChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.sr_scan_channel), NotificationManager.IMPORTANCE_LOW)
        )
    }

    private fun buildNotification(done: Int, total: Int, pkg: String?): Notification {
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(getString(R.string.sr_scan_title))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
        if (total > 0) {
            builder.setContentText(getString(R.string.sr_scan_progress, done, total) + (pkg?.let { " · $it" } ?: ""))
            builder.setProgress(total, done, false)
        } else {
            builder.setContentText(getString(R.string.sr_scan_preparing))
            builder.setProgress(0, 0, true)
        }
        runCatching {
            PendingIntent.getService(
                this,
                0,
                Intent(this, IconScanService::class.java).setAction(ACTION_CANCEL),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        }.getOrNull()?.let {
            builder.addAction(android.R.drawable.ic_menu_close_clear_cancel, getString(R.string.sr_cancel), it)
        }
        return builder.build()
    }

    private fun notify(notification: Notification) {
        try { getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notification) } catch (_: Throwable) {}
    }

    companion object {
        private val running = AtomicBoolean(false)
        private const val CHANNEL_ID = "sr_scan"
        private const val NOTIFICATION_ID = 0x5301
        private const val NOTIFY_INTERVAL_MS = 200L
        private const val DEFAULT_ICON_DP = 160
        private const val NO_BACKGROUND_SCALE = 1.2f
        private const val ACTION_CANCEL = "com.SplashScreenAdvanced.xposedmodule.action.CANCEL_ICON_SCAN"

        fun start(context: Context) {
            try { context.startForegroundService(Intent(context, IconScanService::class.java)) } catch (_: Throwable) {}
        }
    }
}

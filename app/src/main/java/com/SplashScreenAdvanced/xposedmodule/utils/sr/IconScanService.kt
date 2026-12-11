package com.SplashScreenAdvanced.xposedmodule.utils.sr

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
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
import com.SplashScreenAdvanced.xposedmodule.utils.enhance.IconEnhanceEngine
import com.SplashScreenAdvanced.xposedmodule.utils.enhance.Resampler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 离线超分工厂的扫描服务
 *
 * 在**用户主动发起**的前提下, 遍历已安装应用 → 提取高分辨率图标 → 离线增强 → 写入缓存。
 * 这样启动路径上只剩"查索引 + 解码", 把 AI/重算这类耗时操作的代价从关键路径彻底移走。
 *
 * 关键实现取舍:
 * - **前台服务**: 批量处理可能持续数十秒, 普通后台任务会被系统冻结; 用 `dataSync` 类型前台服务
 *   保证可完成, 同时用通知展示进度, 用户随时可见、可取消;
 * - **跳过已缓存**: 通过 `versionCode + targetSize` 判定, 应用未更新且目标尺寸未变时不重复处理,
 *   因此"再次扫描"是增量的;
 * - **高密度加载**: 用 `getDrawableForDensity` 按更高密度取图标, 拿到资源包里最大的那一份,
 *   避免一开始就丢分辨率; 失败回退到 `loadIcon`;
 * - **单个应用失败即跳过**: 任何一个应用处理失败都不应中断整轮扫描。
 */
class IconScanService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 是否已有扫描在跑（防重入） */
    private val running = AtomicBoolean(false)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureChannel()
        startForeground(
            NOTIFICATION_ID,
            buildNotification(0, 0, null),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )

        // 取消请求: 收摊即可, onDestroy 会取消扫描协程
        if (intent?.action == ACTION_CANCEL) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        // 防重入: 用户连点入口会多次触发 startForegroundService, 若每个 onStartCommand 都起一轮
        // 扫描, 多个实例会并发读写同一份索引 —— 索引互相覆盖、缓存文件成倍堆积(实测可达 5 倍以上,
        // 见 sweepOrphans 的说明)。这里只允许一轮真正执行。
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

    // ---------------------------------------------------------------- 扫描主体

    private suspend fun runScan() {
        val pm = packageManager
        // NN 后端在扫描线程上初始化一次; 失败不阻断 —— 引擎会落到 AGSL/CPU 重采样管线
        runCatching { NcnnSr.init(this) }
        val target = targetIconSizePx()
        // 宿主可能按基准尺寸、也可能按"基准 x 1.2"绘制同一个图标(取决于前景的非透明比例,
        // 该判定只在运行期做, 离线无法预知), 因此两支都产出才能保证命中
        val sizes = listOf(target, (target * NO_BACKGROUND_SCALE).toInt()).distinct()
        val wantedSizes = sizes.toSet()
        // 以最大目标尺寸的两倍去请求资源: 资源包里通常有更高密度的一份, 取到后再由引擎收敛
        val requestDensity = ((sizes.maxOrNull() ?: target) * 2).coerceIn(320, 960)

        // 用 getInstalledPackages 而非 getInstalledApplications: 版本号(longVersionCode)在
        // PackageInfo 上, 后者需要为每个应用再单独查询一次, 百来个应用就是百来次额外 IPC
        val packages: List<PackageInfo> = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getInstalledPackages(PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getInstalledPackages(0)
            }
        }.getOrDefault(emptyList())
        val total = packages.size

        val domains = SplashScreenAdvancedApp.container(this).memoryDomains
        domains.restoreNormalBudget()
        val scratch = Resampler.Scratch()
        val webpBuffer = ByteArrayOutputStream(32 * 1024)

        val index = IconCacheStore.readIndex(this)
        var scanned = 0
        var processed = 0
        var lastNotifyAt = 0L

        try {
            for (packageInfo in packages) {
                if (!currentCoroutineContext().isActive) break
                if (domains.isUnderCriticalPressure) yield()
                scanned++
                val app = packageInfo.applicationInfo ?: continue
                val pkg = packageInfo.packageName
                if (pkg == packageName) continue   // 跳过模块自身

                val cached = index.entries[pkg]
                // 除版本与尺寸外还要确认文件确实存在: 缓存文件可能被系统清理或外部删除, 此时应当
                // 重建, 而不是让索引指向空文件(只做元数据比对的话这种缺失永远不会自愈)
                val upToDate = cached != null &&
                        cached.versionCode == packageInfo.longVersionCode &&
                        cached.variants.map { it.size }.toSet() == wantedSizes &&
                        cached.allFiles().all { IconCacheStore.fileFor(this, it).isFile }
                if (upToDate) {
                    processed++
                } else {
                    val drawable = loadIcon(pm, app, requestDensity)
                    val variants = if (drawable == null) {
                        emptyList()
                    } else {
                        sizes.mapNotNull { size -> renderVariant(drawable, pkg, size, scratch, webpBuffer) }
                    }
                    // 只有全部尺寸都产出成功才更新索引, 否则下次扫描会重做(而不是留下半套变体)
                    if (variants.size == sizes.size) {
                        val entry = IconCacheStore.Entry(
                            file = variants.first().file,
                            versionCode = packageInfo.longVersionCode,
                            targetSize = variants.first().size,
                            createdAt = System.currentTimeMillis(),
                            variants = variants,
                        )
                        // 先落文件再更新索引: 反过来的话写文件失败就把已有缓存也弄丢了
                        if (IconCacheStore.putEntry(this, pkg, entry)) {
                            processed++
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
            domains.restoreNormalBudget()
        }
    }

    /**
     * 清理孤儿文件
     *
     * 索引里没有记录的缓存文件属于历史残留(旧版本遗留, 或曾经并发写入产生的副本)。放在扫描
     * **末尾**执行: 此时索引是最新的, 不会误删本轮刚写入的文件; 被中断的扫描不会走到这里,
     * 因此取消操作也不会误删。
     */
    private fun sweepOrphans() {
        runCatching {
            // 必须收集**全部**变体文件: 只收主文件会把其它尺寸的缓存当成孤儿删掉, 使每轮扫描
            // 都要重建, 永远收敛不了
            val keep = IconCacheStore.readIndex(this).entries.values
                .flatMapTo(HashSet()) { it.allFiles() }
            IconCacheStore.cacheFiles(this).forEach { file ->
                if (file.name !in keep) file.delete()
            }
        }
    }

    // ---------------------------------------------------------------- 图标加载

    /**
     * 取该应用最高分辨率的图标
     *
     * `getDrawableForDensity` 只影响本次解码, **不会**像 `updateConfiguration` 那样改动共享的
     * `Resources` 状态, 因此没有并发副作用。
     */
    private fun loadIcon(pm: PackageManager, app: ApplicationInfo, densityDpi: Int): Drawable? {
        if (app.icon != 0) {
            runCatching {
                val res = pm.getResourcesForApplication(app)
                res.getDrawableForDensity(app.icon, densityDpi, null)
            }.getOrNull()?.let { return it }
        }
        return runCatching { app.loadIcon(pm) }.getOrNull()
    }

    /**
     * 目标图标边长
     *
     * 宿主用 `starting_surface_icon_size`(AOSP 为 160dp) 作为最终绘制尺寸; 这里从 framework-res
     * 读取同一资源, 保证离线产物的尺寸与运行期一致（不一致会被 Provider 的尺寸校验拦下, 只是
     * 退回实时路径而不会出错）。
     */
    @android.annotation.SuppressLint("DiscouragedApi")
    private fun targetIconSizePx(): Int {
        val res = Resources.getSystem()
        val id = res.getIdentifier("starting_surface_icon_size", "dimen", "android")
        val px = if (id != 0) {
            res.getDimensionPixelSize(id)
        } else {
            (DEFAULT_ICON_DP * res.displayMetrics.density).toInt()
        }
        return px.coerceIn(64, 1024)
    }

    /** 渲染并落盘一个尺寸的变体; 任一步失败返回 null, 由调用方决定是否整体放弃该应用 */
    private fun renderVariant(
        drawable: Drawable,
        pkg: String,
        size: Int,
        scratch: Resampler.Scratch,
        webpBuffer: ByteArrayOutputStream,
    ): IconCacheStore.Variant? {
        var bitmap: Bitmap? = null
        val bytes = runCatching {
            bitmap = IconEnhanceEngine.enhanceOffline(drawable, size, scratch)
            bitmap?.let { encodeLosslessWebp(it, webpBuffer) }
        }.getOrNull()
        bitmap?.recycle()
        if (bytes == null) return null
        val name = IconCacheStore.fileNameFor(pkg, size, System.currentTimeMillis())
        return if (IconCacheStore.putFile(this, name, bytes)) {
            IconCacheStore.Variant(size, name)
        } else {
            null
        }
    }

    /** WebP **无损**编码: 有损会引入新伪影, 与提升画质的目标相悖 */
    private fun encodeLosslessWebp(bitmap: Bitmap, buffer: ByteArrayOutputStream): ByteArray? = runCatching {
        buffer.reset()
        bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSLESS, 100, buffer)
        buffer.toByteArray()
    }.getOrNull()

    // ---------------------------------------------------------------- 通知

    private fun ensureChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.sr_scan_channel),
                NotificationManager.IMPORTANCE_LOW,
            )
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
            builder.setContentText(
                getString(R.string.sr_scan_progress, done, total) + (pkg?.let { " · $it" } ?: "")
            )
            builder.setProgress(total, done, false)
        } else {
            builder.setContentText(getString(R.string.sr_scan_preparing))
            builder.setProgress(0, 0, true)
        }
        cancelAction()?.let {
            builder.addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                getString(R.string.sr_cancel),
                it,
            )
        }
        return builder.build()
    }

    /** 通知上的"取消"按钮: 拉起 [ACTION_CANCEL], 由 [onStartCommand] 负责收摊 */
    private fun cancelAction(): PendingIntent? = runCatching {
        PendingIntent.getService(
            this,
            0,
            Intent(this, IconScanService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }.getOrNull()

    private fun notify(notification: Notification) {
        runCatching {
            getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        private const val CHANNEL_ID = "sr_scan"
        private const val NOTIFICATION_ID = 0x5301
        private const val NOTIFY_INTERVAL_MS = 200L
        private const val DEFAULT_ICON_DP = 160

        /**
         * 宿主在"只画自适应前景"时对图标的放大系数
         *
         * 取自 AOSP `splash_icon_no_background_scale_factor`, 源码注释写明了它的来历
         * ("outer is 108 and inner is 72, so we scale by 192/160"), 即 1.2。
         * 该资源属于 WMShell, 模块进程读不到, 只能按常量固化; 若将来某 ROM 改了它, 后果只是
         * 那一支走不到缓存(回退实时路径), 不会出错。
         */
        private const val NO_BACKGROUND_SCALE = 1.2f
        private const val ACTION_CANCEL = "com.SplashScreenAdvanced.xposedmodule.action.CANCEL_ICON_SCAN"

        fun start(context: android.content.Context) {
            runCatching {
                context.startForegroundService(Intent(context, IconScanService::class.java))
            }
        }
    }
}

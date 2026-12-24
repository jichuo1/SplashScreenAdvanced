package com.SplashScreenAdvanced.xposedmodule.ui.component

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.widget.ImageView
import androidx.core.graphics.drawable.toBitmap
import com.SplashScreenAdvanced.xposedmodule.R
import com.SplashScreenAdvanced.xposedmodule.ui.nativeview.NativeSettingsActivity
import io.github.jichuo1.meguviz.drawable.android.BitmapWeigher
import io.github.jichuo1.meguviz.drawable.android.MainThreadPoster
import io.github.jichuo1.meguviz.drawable.cache.FlightCache
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors

private const val MAX_ICON_CACHE_ENTRIES = 256
private const val MAX_ICON_CACHE_BYTES = 4L * 1024L * 1024L
private const val MAX_ICON_FLIGHTS = 12
private const val RETRY_CAPACITY_DELAY_MS = 120L

private val cacheLock = Any()
private val mainHandler = Handler(Looper.getMainLooper())
private val ownerPoster = MainThreadPoster()
private val iconExecutor = Executors.newFixedThreadPool(2) { runnable ->
    Thread(runnable, "ssa-app-icon").apply { isDaemon = true }
}

private fun newIconCache(): FlightCache<String, Bitmap> =
    FlightCache.builder<String, Bitmap>(iconExecutor, ownerPoster)
        .maxEntries(MAX_ICON_CACHE_ENTRIES)
        .maxWeight(MAX_ICON_CACHE_BYTES)
        .maxFlights(MAX_ICON_FLIGHTS)
        .weigher(BitmapWeigher.INSTANCE)
        .abandonRunning(true)
        .build()

@Volatile
private var iconCache: FlightCache<String, Bitmap> = newIconCache()

/** Only visible RecyclerView rows load icons; stale recycled rows never receive a previous result. */
fun NativeSettingsActivity.bindAppIcon(
    view: ImageView,
    packageName: String,
    isCurrentBinding: () -> Boolean = { true },
    allowCapacityRetry: Boolean = true,
) {
    cancelPendingIconTicket(view)
    val size = dp(42).coerceIn(1, 192)
    val key = "$packageName:$size"
    view.tag = key
    val currentCache = iconCache
    currentCache.peek(key)?.let { cached ->
        view.setImageBitmap(cached)
        return
    }
    view.setImageDrawable(null)
    val pm = applicationContext.packageManager
    val ticket = currentCache.request(
        key,
        { _, cancellation ->
            if (cancellation.isCancelled) throw CancellationException("icon load cancelled")
            pm.getApplicationIcon(packageName).toBitmap(size, size)
        },
        object : FlightCache.Subscriber<Bitmap> {
            override fun isCurrent(): Boolean =
                !isDestroyed && !isFinishing && view.tag == key && isCurrentBinding()

            override fun onReady(value: Bitmap) {
                view.setTag(R.id.native_icon_job, null)
                if (!isDestroyed && !isFinishing && view.tag == key && isCurrentBinding()) {
                    view.setImageBitmap(value)
                }
            }

            override fun onFailed(failure: Throwable) {
                view.setTag(R.id.native_icon_job, null)
            }
        },
    )
    when (ticket.status()) {
        FlightCache.Status.READY -> ticket.value()?.let(view::setImageBitmap)
        FlightCache.Status.JOINED, FlightCache.Status.STARTED ->
            view.setTag(R.id.native_icon_job, ticket)
        FlightCache.Status.REJECTED_CAPACITY -> if (allowCapacityRetry) {
            mainHandler.postDelayed({
                if (!isDestroyed && !isFinishing && view.tag == key && isCurrentBinding()) {
                    bindAppIcon(view, packageName, isCurrentBinding, allowCapacityRetry = false)
                }
            }, RETRY_CAPACITY_DELAY_MS)
        }
        FlightCache.Status.REJECTED_CLOSED, null -> Unit
    }
}

internal fun cancelPendingIconTicket(view: ImageView) {
    (view.getTag(R.id.native_icon_job) as? FlightCache.Ticket<*>)?.cancel()
    view.setTag(R.id.native_icon_job, null)
}

internal fun clearAppIconCache() {
    val fresh = newIconCache()
    val previous: FlightCache<String, Bitmap>
    synchronized(cacheLock) {
        previous = iconCache
        iconCache = fresh
    }
    previous.close()
}

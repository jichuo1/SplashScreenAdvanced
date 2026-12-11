package com.SplashScreenAdvanced.xposedmodule.ui.meguviz

import android.app.Activity
import android.graphics.drawable.Drawable
import android.text.Spanned
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import io.github.jichuo1.meguviz.android.window.InsetsSlot
import io.github.jichuo1.meguviz.android.window.InsetsValue
import io.github.jichuo1.meguviz.android.window.ViewScope
import io.github.jichuo1.meguviz.android.window.WindowSession
import io.github.jichuo1.meguviz.drawable.android.OwnedDrawableWrapper
import io.github.jichuo1.meguviz.drawable.android.RecipeDrawable
import io.github.jichuo1.meguviz.drawable.meguviz.android.MeguvizBinding
import io.github.jichuo1.meguviz.drawable.model.DrawingRecipe
import io.github.jichuo1.meguviz.drawable.model.FillSpec
import io.github.jichuo1.meguviz.drawable.model.LayoutMetrics
import io.github.jichuo1.meguviz.drawable.model.Length
import io.github.jichuo1.meguviz.drawable.model.ShapeSpec
import io.github.jichuo1.meguviz.drawable.model.StrokeSpec
import io.github.jichuo1.meguviz.drawable.ui.RecipeBackground
import io.github.jichuo1.meguviz.drawable.ui.bindRecipeBackground
import io.github.jichuo1.meguviz.ui.ComponentType
import io.github.jichuo1.meguviz.ui.SessionState
import io.github.jichuo1.meguviz.ui.UiSession
import io.github.jichuo1.meguviz.ui.ViewKey
import io.github.jichuo1.meguviz.ui.ViewRef
import io.github.jichuo1.meguviz.ui.android.AndroidUiBinding
import io.github.jichuo1.meguviz.ui.prewarm.PrewarmStop
import io.github.jichuo1.meguviz.ui.prewarm.PrewarmSubmission
import io.github.jichuo1.meguviz.ui.prewarm.PrewarmWork
import io.github.jichuo1.meguviz.ui.prewarm.UiPrewarmer
import io.github.jichuo1.meguviz.ui.scheduler.SchedulerState
import io.github.jichuo1.meguviz.ui.text.PrecomputedTextBinding
import java.util.IdentityHashMap
import java.util.concurrent.Executor

/** One owner for native view identity, window resources, insets, frame prewarming and drawable callbacks. */
class MeguvizFamilyBridge(private val activity: Activity) : AutoCloseable {
    private var window: WindowSession? = null
    private var uiBinding: AndroidUiBinding? = null
    private var prewarmer: UiPrewarmer? = null
    private var drawableBinding: MeguvizBinding? = null
    private var installed = false
    private val ownedDrawables = mutableListOf<OwnedDrawableWrapper>()
    private val borrowedRefs = IdentityHashMap<View, ViewRef<*>>()
    private val viewScopes = IdentityHashMap<View, ViewScope>()
    private val textBindings = IdentityHashMap<TextView, PrecomputedTextBinding<TextView>>()
    private val pendingInsets = mutableListOf<InsetsClaim>()
    private val idleRetryRunnables = mutableListOf<Runnable>()
    private var transientSeq = 0L
    private var closed = false

    val uiOrNull: UiSession? get() = if (closed) null else uiBinding?.ui
    val isActive: Boolean get() = !closed && uiBinding?.ui?.state == SessionState.ACTIVE

    fun install(root: View) {
        check(!closed && !installed && window == null) { "Meguviz content is already installed" }
        activity.setContentView(root)
        var openedWindow: WindowSession? = null
        var openedUiBinding: AndroidUiBinding? = null
        var openedPrewarmer: UiPrewarmer? = null
        var openedDrawableBinding: MeguvizBinding? = null
        try {
            openedWindow = WindowSession.open(
                activity.window,
                activity,
                activity.packageName,
                WindowSession.Permission.OWN_WINDOW,
            )
            // Scope the Activity content container for AndroidUiBinding so callers can still claimInsets(root)
            // without colliding in WindowSession.scope(view).
            val bindingAnchor = activity.findViewById<View>(android.R.id.content) ?: activity.window.decorView
            openedUiBinding = AndroidUiBinding.open(openedWindow, bindingAnchor)
            openedPrewarmer = UiPrewarmer.attach(
                openedUiBinding.ui,
                capacity = PREWARM_CAPACITY,
                maxUnitsPerWork = PREWARM_MAX_UNITS,
                maxUnitNanos = PREWARM_MAX_UNIT_NANOS,
            )
            openedDrawableBinding = MeguvizBinding.create(
                openedWindow.lifecycle(),
                openedWindow.resources().state(),
            )
            window = openedWindow
            uiBinding = openedUiBinding
            prewarmer = openedPrewarmer
            drawableBinding = openedDrawableBinding
            installed = true
            registerTree(openedUiBinding.ui, root, "root")
            pendingInsets.forEach { it.bind(openedWindow, viewScopes) }
            pendingInsets.clear()
        } catch (failure: Throwable) {
            installed = false
            window = null
            uiBinding = null
            prewarmer = null
            drawableBinding = null
            borrowedRefs.clear()
            viewScopes.clear()
            pendingInsets.clear()
            closeSafely(openedPrewarmer, failure)
            closeSafely(openedDrawableBinding, failure)
            closeSafely(openedUiBinding, failure)
            closeSafely(openedWindow, failure)
            throw failure
        }
    }

    /**
     * Observes window insets on [view] through an exclusive slot owned by this window session, so the listener
     * is released with the session instead of leaking a raw listener. A claim made before [install] waits for it.
     * [onInsets] only reads the snapshot; a throwing callback closes the view scope.
     */
    fun claimInsets(view: View, typeMask: Int, onInsets: (InsetsValue) -> Unit) {
        if (closed) return
        val claim = InsetsClaim(view, typeMask, onInsets)
        val session = window
        if (session != null) claim.bind(session, viewScopes) else pendingInsets.add(claim)
    }

    private class InsetsClaim(val view: View, val typeMask: Int, val onInsets: (InsetsValue) -> Unit) {
        fun bind(session: WindowSession, viewScopes: MutableMap<View, ViewScope>) {
            val scope = viewScopes.getOrPut(view) { session.scope(view) }
            scope.own(InsetsSlot.claimExclusive(scope).observe { onInsets(it.combined(typeMask)) })
        }
    }

    /**
     * Queues [task] for a later idle frame via [UiPrewarmer], spreading work across frames while the window is started
     * and scheduler-active. While [ready] is false (a finger is down, a page is moving) the work yields and retries.
     */
    fun runWhenIdle(ready: () -> Boolean, task: () -> Unit) {
        if (closed || !installed) return
        val target = prewarmer ?: return
        var completed = false
        val work = PrewarmWork(
            isCurrent = { !closed && installed && isActive },
            step = {
                if (ready()) {
                    task()
                    completed = true
                }
                true
            },
            ready = {
                if (!completed && !closed && installed) {
                    scheduleIdleRetry(ready, task)
                }
            },
            discard = { stop ->
                if (!completed && !closed && installed &&
                    (stop == PrewarmStop.OVER_BUDGET || stop == PrewarmStop.UNIT_LIMIT)
                ) {
                    scheduleIdleRetry(ready, task)
                }
            },
        )
        when (target.submit(work)) {
            PrewarmSubmission.Accepted -> Unit
            PrewarmSubmission.AtCapacity,
            PrewarmSubmission.SchedulerUnavailable -> scheduleIdleRetry(ready, task)
            PrewarmSubmission.Closed -> Unit
        }
    }

    private fun scheduleIdleRetry(ready: () -> Boolean, task: () -> Unit) {
        if (closed || !installed) return
        val decor = activity.window?.decorView ?: return
        lateinit var retry: Runnable
        retry = Runnable {
            idleRetryRunnables.remove(retry)
            if (!closed && installed) {
                runWhenIdle(ready, task)
            }
        }
        idleRetryRunnables.add(retry)
        decor.postDelayed(retry, IDLE_RETRY_MS)
    }

    private fun cancelPendingIdleRetries() {
        if (idleRetryRunnables.isEmpty()) return
        val decor = activity.window?.decorView
        if (decor != null) {
            idleRetryRunnables.forEach(decor::removeCallbacks)
        }
        idleRetryRunnables.clear()
    }

    fun adopt(view: View, key: String) {
        val ui = uiOrNull ?: return
        if (installed && !closed && ui.state == SessionState.ACTIVE) {
            registerTree(ui, view, key)
        }
    }

    fun <V : View> bindRecipeBackground(view: V, key: String): RecipeBackground? {
        val ui = uiOrNull ?: return null
        if (!installed || closed || ui.state != SessionState.ACTIVE) return null
        val ref = borrowOrGetRef(ui, view, key, detachOnWindowDetach = false) ?: return null
        return ui.bindRecipeBackground(ref)
    }

    fun bindPrecomputedOrDirectText(
        view: TextView,
        key: String,
        text: CharSequence,
        background: Executor,
    ) {
        val ui = uiOrNull
        val isPlainLongText = text.length >= PRECOMPUTED_TEXT_MIN_LENGTH &&
            (text !is Spanned || text.getSpans(0, text.length, Any::class.java).isEmpty())
        if (closed || !installed || ui == null || ui.state != SessionState.ACTIVE || !isPlainLongText) {
            view.text = text
            return
        }
        val plain = text.toString()
        val existing = textBindings[view]
        if (existing != null) {
            if (!existing.submit(plain)) {
                view.text = plain
            }
            return
        }
        val uniqueKey = if (view.parent == null) "$key#${++transientSeq}" else key
        val ref = runCatching {
            borrowOrGetRef(ui, view, uniqueKey, detachOnWindowDetach = true)
        }.getOrNull()
        if (ref == null) {
            view.text = text
            return
        }
        val binding = PrecomputedTextBinding(
            session = ui,
            ref = ref,
            background = background,
            onFailure = { view.text = plain },
            enabled = true,
            minimumLength = PRECOMPUTED_TEXT_MIN_LENGTH,
        )
        textBindings[view] = binding
        ui.onRelease(ref) { textBindings.remove(view) }
        binding.submit(plain)
    }

    fun submitPrewarm(work: PrewarmWork): PrewarmSubmission {
        val target = prewarmer
        if (closed || !installed || target == null || !isActive) {
            return PrewarmSubmission.SchedulerUnavailable
        }
        return target.submit(work)
    }

    fun trimMemory(critical: Boolean) {
        if (closed || !installed) return
        val target = prewarmer
        if (target != null && uiBinding?.ui?.scheduler != null) {
            runCatching { target.onLowMemory() }
        }
        if (critical) {
            cancelPendingIdleRetries()
            textBindings.clear()
        }
    }

    private fun registerTree(ui: UiSession, view: View, key: String) {
        borrowOrGetRef(ui, view, key, detachOnWindowDetach = false)
        if (view is ViewGroup) {
            repeat(view.childCount) { index ->
                val child = view.getChildAt(index)
                registerTree(ui, child, "$key/${child.javaClass.simpleName}:$index")
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun <V : View> borrowOrGetRef(
        ui: UiSession,
        view: V,
        key: String,
        detachOnWindowDetach: Boolean,
    ): ViewRef<V>? {
        (borrowedRefs[view] as? ViewRef<V>)?.let { return it }
        if (ui.state != SessionState.ACTIVE) return null
        val ref = ui.borrow(view, ViewKey(key), ComponentType(view.javaClass.name, view.javaClass))
        borrowedRefs[view] = ref
        ui.onRelease(ref) { borrowedRefs.remove(view) }
        if (detachOnWindowDetach) {
            view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) = Unit
                override fun onViewDetachedFromWindow(v: View) {
                    v.removeOnAttachStateChangeListener(this)
                    if (!closed && uiBinding?.ui === ui && ui.state == SessionState.ACTIVE) {
                        runCatching { ui.release(ref) }
                    }
                }
            })
        }
        return ref
    }

    /**
     * Wraps a plain drawable (ripples, shapes) so its scheduled callbacks are released with the session.
     *
     * Never pass an engine surface (card, floating, chrome overlay, modal, motion, control outline): Lumen's surface
     * drawables find their host with `callback as? View` to register for sampling and to place the backdrop. The wrapper
     * becomes their callback instead, so the glass draws at screen origin and never follows the content scrolling under it.
     */
    fun own(drawable: Drawable): Drawable = OwnedDrawableWrapper(drawable).also(ownedDrawables::add)

    fun rounded(color: Int, radiusDp: Float): Drawable = RecipeDrawable(
        DrawingRecipe(
            ShapeSpec.roundRect(Length.dp(radiusDp)),
            FillSpec.solid(color),
            null,
            LayoutMetrics.unspecified(),
        ),
        activity.resources.displayMetrics.density,
    )

    fun oval(color: Int, strokeColor: Int, strokeWidthDp: Float = 1f): Drawable = RecipeDrawable(
        DrawingRecipe(
            ShapeSpec.ellipse(),
            FillSpec.solid(color),
            StrokeSpec(Length.dp(strokeWidthDp), strokeColor),
            LayoutMetrics.unspecified(),
        ),
        activity.resources.displayMetrics.density,
    )

    fun onStart() {
        if (closed) return
        window?.setStarted(true)
        drawableBinding?.sync()
        val ui = uiBinding?.ui ?: return
        if (ui.state == SessionState.DETACHED && ui.scheduler.state == SchedulerState.PAUSED) {
            ui.reattach()
        }
    }

    fun onResume() {
        if (closed) return
        window?.setVisible(true)
    }

    fun onPause() {
        if (closed) return
        cancelPendingIdleRetries()
        window?.setVisible(false)
    }

    fun onStop() {
        if (closed) return
        cancelPendingIdleRetries()
        prewarmer?.onDetached()
        window?.setStarted(false)
        val ui = uiBinding?.ui
        if (ui != null && ui.state == SessionState.ACTIVE) {
            ui.detach()
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        installed = false
        cancelPendingIdleRetries()
        val ownedPrewarmer = prewarmer; prewarmer = null
        val ownedDrawableBinding = drawableBinding; drawableBinding = null
        val ownedUiBinding = uiBinding; uiBinding = null
        val ownedWindow = window; window = null
        pendingInsets.clear()
        viewScopes.clear()
        textBindings.clear()
        borrowedRefs.clear()
        var primaryFailure: Throwable? = null
        val closeOrder = listOf<AutoCloseable?>(
            ownedPrewarmer,
            ownedDrawableBinding,
            ownedUiBinding,
            ownedWindow,
        )
        for (resource in closeOrder) {
            if (resource != null) {
                try {
                    resource.close()
                } catch (failure: Throwable) {
                    if (primaryFailure == null) primaryFailure = failure else primaryFailure.addSuppressed(failure)
                }
            }
        }
        try {
            ownedDrawables.asReversed().forEach { wrapper ->
                try {
                    wrapper.close()
                } catch (failure: Throwable) {
                    if (primaryFailure == null) primaryFailure = failure else primaryFailure.addSuppressed(failure)
                }
            }
        } finally {
            ownedDrawables.clear()
        }
        if (primaryFailure != null) throw primaryFailure
    }

    private fun closeSafely(resource: AutoCloseable?, rootFailure: Throwable) {
        if (resource == null) return
        try {
            resource.close()
        } catch (cleanup: Throwable) {
            if (cleanup !== rootFailure) rootFailure.addSuppressed(cleanup)
        }
    }

    private companion object {
        const val PREWARM_CAPACITY = 8
        const val PREWARM_MAX_UNITS = 32
        const val PREWARM_MAX_UNIT_NANOS = 16_000_000L
        const val PRECOMPUTED_TEXT_MIN_LENGTH = 256
        const val IDLE_RETRY_MS = 120L
    }
}

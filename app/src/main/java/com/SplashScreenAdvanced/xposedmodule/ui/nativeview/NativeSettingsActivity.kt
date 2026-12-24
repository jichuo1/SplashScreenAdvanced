package com.SplashScreenAdvanced.xposedmodule.ui.nativeview

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Bundle
import android.text.TextPaint
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsetsController
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.window.BackEvent
import android.window.OnBackAnimationCallback
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.annotation.RequiresApi
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isEmpty
import androidx.core.view.isGone
import androidx.core.view.isNotEmpty
import androidx.core.view.isVisible
import androidx.core.widget.NestedScrollView
import androidx.core.widget.doAfterTextChanged
import com.SplashScreenAdvanced.xposedmodule.R
import com.SplashScreenAdvanced.xposedmodule.SplashScreenAdvancedApp
import com.SplashScreenAdvanced.xposedmodule.data.Route
import com.SplashScreenAdvanced.xposedmodule.data.preference.Preferences
import com.SplashScreenAdvanced.xposedmodule.fairmemory.FairMemorySessionStore
import com.SplashScreenAdvanced.xposedmodule.repository.GlobalPreferencesRepository
import com.SplashScreenAdvanced.xposedmodule.state.GlobalUIViewModel
import com.SplashScreenAdvanced.xposedmodule.state.NativeUiConfig
import com.SplashScreenAdvanced.xposedmodule.ui.MainActivity
import com.SplashScreenAdvanced.xposedmodule.ui.apppage.*
import com.SplashScreenAdvanced.xposedmodule.ui.component.buildColorPickerPage
import com.SplashScreenAdvanced.xposedmodule.ui.meguviz.MeguvizFamilyBridge
import com.SplashScreenAdvanced.xposedmodule.ui.page.*
import com.SplashScreenAdvanced.xposedmodule.ui.settings.SettingsSearch
import com.SplashScreenAdvanced.xposedmodule.ui.settings.SettingsSearchItem
import com.SplashScreenAdvanced.xposedmodule.ui.settings.SettingsTab
import com.SplashScreenAdvanced.xposedmodule.utils.BackupUtils
import com.SplashScreenAdvanced.xposedmodule.utils.PerfTrace
import com.SplashScreenAdvanced.xposedmodule.utils.sr.IconScanService
import com.SplashScreenAdvanced.xposedmodule.utils.toast
import com.lumen.coacervation.engine.LumenEngine
import com.lumen.coacervation.engine.background.LiquidBackgroundConfig
import com.lumen.coacervation.engine.background.LiquidBackgroundImportResult
import com.lumen.coacervation.engine.background.LiquidBackgroundStore
import com.lumen.coacervation.engine.glow.GlowBackdropTarget
import com.lumen.coacervation.engine.glow.GlowFloatingChrome
import com.lumen.coacervation.engine.glow.GlowLegibilityPolicy
import com.lumen.coacervation.engine.glow.GlowScrollEdge
import com.lumen.coacervation.engine.glow.GlowScrollEdgePolicy
import com.lumen.coacervation.engine.host.LumenActivityDelegate
import com.lumen.coacervation.engine.host.LumenControlShadow
import com.lumen.coacervation.engine.host.LumenControlShadowOptions
import com.lumen.coacervation.engine.interaction.ElasticInteractionController
import com.lumen.coacervation.engine.interaction.ElasticTravelPolicy
import com.lumen.coacervation.engine.interaction.LumenElasticInteraction
import com.lumen.coacervation.engine.model.LumenPalette
import com.lumen.coacervation.engine.model.SkinId
import com.lumen.coacervation.engine.motion.modal.LumenModalPresenter
import com.lumen.coacervation.engine.motion.modal.ModalAnchorStyle
import com.lumen.coacervation.engine.motion.morph.ContainerMorphController
import com.lumen.coacervation.engine.motion.morph.ContainerMorphHost
import com.lumen.coacervation.engine.motion.morph.ContainerMorphLauncher
import com.lumen.coacervation.engine.motion.morph.ContainerMorphOrigin
import com.lumen.coacervation.engine.motion.pager.LumenPagePager
import com.lumen.coacervation.engine.motion.pager.PageTextChain
import com.lumen.coacervation.engine.motion.reveal.LumenReveal
import com.lumen.coacervation.engine.widget.LumenMaxHeightScrollView
import com.lumen.coacervation.engine.widget.LumenNavigationBar
import com.lumen.coacervation.engine.widget.NavigationBarColors
import com.lumen.coacervation.engine.widget.NavigationBarSurface
import io.github.jichuo1.meguviz.android.extensions.isUiInNightMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val SYSTEM_INSETS = WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
private const val CAPSULE_HEIGHT_DP = 58
private const val CAPSULE_RADIUS_DP = 29f
private const val CAPSULE_SIDE_MARGIN_DP = 10
private const val CAPSULE_TOP_MARGIN_DP = 4
private const val CONTENT_CLEARANCE_DP = CAPSULE_TOP_MARGIN_DP + CAPSULE_HEIGHT_DP + 8
private const val DOCK_SIDE_MARGIN_DP = 32
private const val DOCK_BOTTOM_MARGIN_DP = 16
private const val DOCK_MAX_WIDTH_DP = 480
private const val DOCK_SLOT_MIN_DP = 60
private const val DOCK_LABEL_ROOM_DP = 16
private const val DOCK_LABEL_SP = 12f
private const val DOCK_INSET_DP = 4
private const val TRANSLUCENT_BACKEND = "TRANSLUCENT"
private const val PREWARM_DELAY_MS = 400L
private const val DOCK_FALLBACK_HEIGHT_DP = 68

/** 原生设置 Activity 基类（LCE 1.6.6 凝光浮层 + 容器变体转场 + MeguvizFamilyBridge + Android 12–18 边到边与预测性返回）。 */
abstract class NativeSettingsActivity : Activity() {
    abstract val pageRoute: Route
    private val appContainer by lazy(LazyThreadSafetyMode.NONE) { SplashScreenAdvancedApp.container(this) }
    val repository: GlobalPreferencesRepository get() = appContainer.preferencesRepository
    val uiState: GlobalUIViewModel get() = appContainer.uiState
    val meguviz = MeguvizFamilyBridge(this)
    val lumen = LumenActivityDelegate(this, ::resolvePalette)
    val elastic by lazy {
        LumenElasticInteraction(this, lumen).apply { travelPolicy = ElasticTravelPolicy.PARENT_BOUNDS }
    }
    val modals by lazy { LumenModalPresenter(this, lumen, elastic = elastic) }
    val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var startedJob: Job? = null
    private var morph: ContainerMorphController? = null
    private var morphHost: ContainerMorphHost? = null
    private var toolbarTitle: TextView? = null
    private lateinit var renderingConfig: NativeUiConfig
    private lateinit var renderingSkin: SkinId
    private lateinit var renderingBackground: LiquidBackgroundConfig
    private var homePager: LumenPagePager? = null
    private val headings = ArrayList<View>(SettingsTab.entries.size)
    private var textChain: PageTextChain? = null
    private var homeDock: LumenNavigationBar? = null
    private var contentTarget: GlowBackdropTarget? = null
    private var topCapsule: LinearLayout? = null
    private val stretches = arrayOfNulls<View>(SettingsTab.entries.size)
    private val detailStretches = linkedSetOf<View>()
    private val managedPaddingScrolls = mutableSetOf<NestedScrollView>()
    private var previousPage = 0
    private var chromeReady = false
    private var chrome: GlowFloatingChrome? = null
    private var detailScroll: NestedScrollView? = null
    private val contentScrolls = mutableListOf<NestedScrollView>()
    private var insetLeft = 0
    private var insetRight = 0
    private var insetTop = 0
    private var insetBottom = 0
    private var topInsetPx = 0f
    private var bottomInsetPx = 0f
    private var dockHeightPx = 0
    private var topButtons: List<View> = emptyList()
    private val homePageHosts = mutableListOf<FrameLayout>()
    private var touching = false
    private var prewarmQueued = false
    private val prewarmRunnable = Runnable { prewarmHomePages() }
    private var initialHomeTab = 0
    private var liquidBackendSeen: String? = null
    private val barShadow = LumenControlShadowOptions(enabled = true)
    private val reveal by lazy(LazyThreadSafetyMode.NONE) { LumenReveal(lumen.palette.primary) }

    lateinit var pageUi: NativePageUi
        private set
    protected var restoredPageState: Bundle? = null
        private set
    private var backBridge: BackBridge? = null

    private fun needsCustomBack(): Boolean =
        pageRoute != Route.Main || (homePager?.selectedPage ?: 0) != 0 || pageUi.hasUnsavedChanges

    private fun syncBackCallback() {
        if (isDestroyed || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val needed = needsCustomBack()
        if (!needed && backBridge == null) return
        (backBridge ?: createBackBridge().also { backBridge = it }).setRegistered(needed)
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun createBackBridge(): BackBridge {
        val callback = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            Api34BackCallbackFactory.create(
                onStarted = { morph?.beginPredictiveBack() },
                onProgressed = { morph?.progressPredictiveBack(it) },
                onCancelled = { morph?.cancelPredictiveBack() },
                onInvoked = ::requestBack,
            )
        } else OnBackInvokedCallback { requestBack() }
        return Api33BackBridge(this, callback)
    }

    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION")
    @SuppressLint("GestureBackNavigation")
    override fun onBackPressed() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU && needsCustomBack()) requestBack()
        else super.onBackPressed()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        FairMemorySessionStore.registerActivity(this)
        restoredPageState = savedInstanceState?.getBundle("native.page")
        initialHomeTab = (restoredPageState?.takeIf { it.containsKey("native.home.tab") }?.getInt("native.home.tab")
            ?: if (savedInstanceState == null && pageRoute == Route.Main) FairMemorySessionStore.consumeRestoreHomeTab(this) else 0)
            .coerceIn(0, SettingsTab.entries.lastIndex)
        renderingConfig = repository.uiConfigFlow.value
        renderingSkin = LumenEngine.requestedMaterial(this)
        renderingBackground = LiquidBackgroundStore.read(this).config

        window.setDecorFitsSystemWindows(false)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            @Suppress("DEPRECATION")
            window.statusBarColor = Color.TRANSPARENT
            @Suppress("DEPRECATION")
            window.navigationBarColor = Color.TRANSPARENT
        }
        window.isNavigationBarContrastEnforced = false
        ContainerMorphController.suppressSystemTransitions(this)
        PerfTrace.section("act.lumen.prepare") { lumen.prepare() }
        pageUi = NativePageUi(this, restoredPageState)
        val page = PerfTrace.section("act.buildPage") { buildPage() }

        if (pageRoute == Route.Main) {
            PerfTrace.section("act.meguviz.install") { meguviz.install(page) }
            page.requestApplyInsets()
            lumen.bindRoot(page) { if (!isFinishing && !isDestroyed) recreate() }
            PerfTrace.section("act.setupChrome") { setupChrome() }
        } else {
            window.decorView.setBackgroundColor(Color.TRANSPARENT)
            val host = ContainerMorphHost(
                this, lumen.palette.surface, lumen.palette.background,
                lumen.palette.textPrimary, toolbarTitle?.text?.toString().orEmpty(),
            ).apply {
                followScreenCorners = true
                setMotionSurfaceBackground(lumen.motionSurfaceBackground(lumen.palette.surface, 16f))
                replacePage(page, checkNotNull(toolbarTitle))
                requestApplyInsets()
                pageUi.backButton?.let(::registerNavigationBack)
            }
            morphHost = host
            meguviz.install(host)
            lumen.bindRoot(host.liquidBackdropRoot()) { if (!isFinishing && !isDestroyed) recreate() }
            setupChrome()
            morph = ContainerMorphController(
                this, host, lumen, javaClass, ContainerMorphOrigin.from(intent), savedInstanceState == null,
                { toolbarTitle }, collapsedCornerRadiusDp = 16f, isBusinessBlocked = { pageUi.hasUnsavedChanges },
                onMotionStarted = { finishDetailStretches(clear = false) },
            ).also { it.start(isFreshLaunch = savedInstanceState == null) }
        }
        syncBackCallback()
        val mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        window.insetsController?.setSystemBarsAppearance(if (isDark()) 0 else mask, mask)
    }

    private fun buildPage(): View {
        val page = FrameLayout(this).apply { clipChildren = false; clipToPadding = false }
        val target = GlowBackdropTarget(this).also { contentTarget = it }
        val body = when (val route = pageRoute) {
            Route.Main -> buildHomeBody()
            Route.Basic -> pageUi.buildBasicPage()
            Route.Scope -> pageUi.buildScopePage()
            Route.Icon -> pageUi.buildIconPage()
            Route.Bottom -> pageUi.buildBottomPage()
            Route.Background -> pageUi.buildBackgroundPage()
            Route.Display -> pageUi.buildDisplayPage()
            Route.Developer -> pageUi.buildDevPage()
            Route.About -> pageUi.buildAboutPage()
            Route.CustomScope -> pageUi.buildCustomScopePage()
            Route.IgnoreAppIcon -> pageUi.buildIgnoreAppIconPage()
            Route.HideIcon -> pageUi.buildHideIconPage()
            Route.RemoveBranding -> pageUi.buildRemoveBrandingPage()
            Route.BackgroundExcept -> pageUi.buildBackgroundExceptPage()
            Route.ForceSplash -> pageUi.buildForceSplashPage()
            Route.MinDuration -> pageUi.buildMinDurationPage()
            Route.BgIndividual -> pageUi.buildBgIndividualPage()
            is Route.ColorPicker -> pageUi.buildColorPickerPage(route.pkgName)
            Route.Empty -> pageUi.scrollContent { addView(pageUi.text(getString(R.string.app_name))) }
        }
        if (pageRoute == Route.Main) {
            detailScroll = null
        } else if (body is NestedScrollView) {
            detailScroll = body; managedPaddingScrolls += body; contentScrolls += body
        }
        val viewport = NativeContentViewport(this).apply {
            id = R.id.native_content_viewport
            addView(body, FrameLayout.LayoutParams(-1, -1))
        }
        target.addView(viewport, FrameLayout.LayoutParams(-1, -1))
        page.addView(target, FrameLayout.LayoutParams(-1, -1))

        val capsule = buildTopCapsule().also { topCapsule = it }
        page.addView(capsule, FrameLayout.LayoutParams(-1, dp(CAPSULE_HEIGHT_DP), Gravity.TOP).apply {
            setMargins(dp(CAPSULE_SIDE_MARGIN_DP), dp(CAPSULE_TOP_MARGIN_DP), dp(CAPSULE_SIDE_MARGIN_DP), 0)
        })
        homeDock?.let { dock ->
            page.addView(dock, FrameLayout.LayoutParams(minOf(dp(DOCK_MAX_WIDTH_DP), dockNaturalWidth), -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                setMargins(0, 0, 0, dp(DOCK_BOTTOM_MARGIN_DP))
            })
            dock.addOnLayoutChangeListener { d, _, top, _, bottom, _, oldTop, _, oldBottom ->
                if (bottom - top != oldBottom - oldTop) { dockHeightPx = d.height; onDockResized() }
            }
        }
        val split = splitLayout
        page.addOnLayoutChangeListener { view, _, _, _, _, _, _, _, _ -> updateDockWidth(view.width) }
        meguviz.claimInsets(page, SYSTEM_INSETS) { safe ->
            val left = if (!split || pageRoute == Route.Main) safe.left else 0
            val right = if (!split || pageRoute != Route.Main) safe.right else 0
            insetLeft = left; insetRight = right; insetTop = safe.top; insetBottom = safe.bottom
            (capsule.layoutParams as FrameLayout.LayoutParams).let { lp ->
                val l = dp(CAPSULE_SIDE_MARGIN_DP) + left
                val t = safe.top + dp(CAPSULE_TOP_MARGIN_DP)
                val r = dp(CAPSULE_SIDE_MARGIN_DP) + right
                if (lp.leftMargin != l || lp.rightMargin != r || lp.topMargin != t) {
                    lp.setMargins(l, t, r, 0); capsule.layoutParams = lp
                }
            }
            homeDock?.let { dock ->
                (dock.layoutParams as FrameLayout.LayoutParams).let { lp ->
                    val b = safe.bottom + dp(DOCK_BOTTOM_MARGIN_DP)
                    if (lp.bottomMargin != b) { lp.bottomMargin = b; dock.layoutParams = lp }
                }
            }
            val underBars = pageRoute == Route.Main || (detailScroll != null && detailScroll in managedPaddingScrolls)
            viewport.setPadding(left, if (underBars) 0 else safe.top + dp(CONTENT_CLEARANCE_DP), right, if (underBars) 0 else safe.bottom)
            topInsetPx = (safe.top + dp(CONTENT_CLEARANCE_DP)).toFloat()
            onDockResized()
            updateDockWidth(page.width)
            chrome?.onContentMoved()
        }
        if (!split) return page
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; clipChildren = false; clipToPadding = false
            if (pageRoute == Route.Main) {
                addView(page, LinearLayout.LayoutParams(0, -1, 1f))
                addView(ImageView(this@NativeSettingsActivity).apply {
                    setImageResource(R.drawable.ic_launcher_foreground)
                    scaleType = ImageView.ScaleType.CENTER_INSIDE
                    setPadding(dp(48), dp(48), dp(48), dp(48))
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }, LinearLayout.LayoutParams(0, -1, 2f))
            } else {
                addView(NativeContentViewport(this@NativeSettingsActivity).apply {
                    addView(pageUi.buildMainPage("masterScroll"), FrameLayout.LayoutParams(-1, -1))
                    meguviz.claimInsets(this, SYSTEM_INSETS) { safe -> setPadding(safe.left, safe.top, 0, safe.bottom) }
                }, LinearLayout.LayoutParams(0, -1, 1f))
                addView(page, LinearLayout.LayoutParams(0, -1, 2f))
            }
        }
    }

    private val splitLayout: Boolean
        get() {
            val c = resources.configuration
            return renderingConfig.isSplitScreenEnabled &&
                (c.screenWidthDp > c.screenHeightDp || (c.screenWidthDp >= 840 && c.screenHeightDp >= 480))
        }

    private fun buildHomeBody(): View {
        val pager = LumenPagePager(this)
        val palette = lumen.palette
        lateinit var dock: LumenNavigationBar
        dock = LumenNavigationBar(
            context = this,
            titles = SettingsTab.entries.map { getString(it.labelRes) },
            icons = SettingsTab.entries.map { it.iconRes }.toIntArray(),
            colors = NavigationBarColors(palette.textPrimary, palette.primary, palette.primary),
            backgroundFactory = { surface, radius ->
                when (surface) {
                    NavigationBarSurface.BAR -> withBarShadow(lumen.floatingBackground(palette.surface, radius), radius)
                    NavigationBarSurface.SELECTION -> lumen.chromeOverlayBackground(palette.surface, radius, selected = true)
                }
            },
            onSelect = { pager.selectPage(it) },
            onUserInteraction = {},
            onVisualMovement = { lumen.notifySurfaceTransformChanged(dock) },
        ).apply {
            id = R.id.native_bottom_navigation
            tag = ElasticInteractionController.EXCLUDED_TAG
        }
        homePager = pager; homeDock = dock
        textChain = PageTextChain(pager, headings)
        SettingsTab.entries.forEach {
            homePageHosts += FrameLayout(this).also { pager.addView(it, FrameLayout.LayoutParams(-1, -1)) }
        }
        pager.onPositionChanged = {
            ensureHomePage(pager.pagePosition.toInt().coerceIn(0, SettingsTab.entries.lastIndex))
            ensureHomePage(kotlin.math.ceil(pager.pagePosition.toDouble()).toInt().coerceIn(0, SettingsTab.entries.lastIndex))
            dock.setPageProgress(pager.pagePosition, notifyPositionChanged = false)
            lumen.notifyPositionChanged()
            chrome?.onContentMoved()
            textChain?.onPositionChanged()
        }
        pager.onPageSelected = { index ->
            ensureHomePage(index)
            FairMemorySessionStore.rememberHomeTab(index)
            pageUi.shownTab.value = SettingsTab.entries[index]
            stretches.getOrNull(previousPage)?.let(lumen::finishStretch)
            previousPage = index
            dock.setSelectedPage(index)
            syncBackCallback()
            updatePageTitle(getString(SettingsTab.entries[index].titleRes))
        }
        pager.onMotionStarted = { stretches.forEach(lumen::finishStretch) }
        val restored = initialHomeTab
        FairMemorySessionStore.rememberHomeTab(restored)
        ensureHomePage(restored)
        pageUi.shownTab.value = SettingsTab.entries[restored]
        pager.selectPage(restored, false)
        previousPage = restored
        dock.setSelectedPage(restored)
        dock.setPageProgress(pager.pagePosition, notifyPositionChanged = false)
        return pager
    }

    private fun withBarShadow(content: Drawable, radiusDp: Float): Drawable =
        LumenControlShadow.wrap(content, radiusDp, resources.displayMetrics.density, barShadow, isDark())

    private fun buildTopCapsule(): LinearLayout {
        val isMain = pageRoute == Route.Main
        val buttons = mutableListOf<View>()
        val capsule = LinearLayout(this).apply {
            id = R.id.native_chrome
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = withBarShadow(lumen.floatingBackground(lumen.palette.surface, CAPSULE_RADIUS_DP), CAPSULE_RADIUS_DP)
            isClickable = true; clipChildren = false; clipToPadding = false
            fun addBtn(view: ImageView, start: Int = 0, end: Int = 0) {
                buttons += view
                addView(view, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginStart = dp(start); marginEnd = dp(end) })
            }
            if (!isMain) {
                val back = pageUi.iconButton(R.drawable.ic_back, getString(R.string.native_back)) { requestBack() }
                pageUi.backButton = back; addBtn(back, start = 5)
            }
            val initialTitle = intent.getStringExtra("native.title")
                ?: getString(if (isMain) SettingsTab.entries[initialHomeTab].titleRes else pageTitleResource(pageRoute))
            val title = pageUi.text(initialTitle, 20f, bold = true).apply {
                id = R.id.native_title
                setPadding(dp(if (isMain) 20 else 12), 0, dp(8), 0)
                maxLines = 1; ellipsize = TextUtils.TruncateAt.END
            }
            toolbarTitle = title
            addView(title, LinearLayout.LayoutParams(0, -2, 1f))
            if (isMain) {
                lateinit var search: ImageView
                search = pageUi.iconButton(R.drawable.ic_search, getString(R.string.settings_search)) { showSettingsSearch(search) }
                addBtn(search)
                lateinit var restart: ImageView
                restart = pageUi.iconButton(R.drawable.ic_restart, getString(R.string.restart_title)) { pageUi.showRestartDialog(restart) }
                addBtn(restart, start = 4, end = 5)
            }
        }
        topButtons = buttons
        return capsule
    }

    private fun dockClearancePx(): Int =
        (if (dockHeightPx > 0) dockHeightPx else dp(DOCK_FALLBACK_HEIGHT_DP)) + dp(DOCK_BOTTOM_MARGIN_DP * 2)

    private fun applyScrollPadding(scroll: NestedScrollView) {
        if (scroll !in managedPaddingScrolls) return
        scroll.setPadding(0, insetTop + dp(CONTENT_CLEARANCE_DP), 0, insetBottom + if (homeDock != null) dockClearancePx() else 0)
    }

    internal fun registerDetailScroll(scroll: NestedScrollView, managePadding: Boolean = false) {
        if (detailScroll == null) detailScroll = scroll
        if (scroll !in contentScrolls) contentScrolls += scroll
        if (managePadding && managedPaddingScrolls.add(scroll)) applyScrollPadding(scroll)
        if (chromeReady) lumen.installStretch(scroll) { morph?.isSettledExpanded == true }?.let(detailStretches::add)
        chrome?.onContentMoved()
    }

    private fun finishDetailStretches(clear: Boolean = false) {
        detailStretches.forEach(lumen::finishStretch)
        if (clear) detailStretches.clear()
    }

    private fun onDockResized() {
        bottomInsetPx = (insetBottom + dockClearancePx()).toFloat()
        contentScrolls.forEach(::applyScrollPadding)
        chrome?.onContentMoved()
    }

    private fun updateDockWidth(rootWidth: Int) {
        val dock = homeDock ?: return
        val params = dock.layoutParams as? FrameLayout.LayoutParams ?: return
        val available = (rootWidth - dp(DOCK_SIDE_MARGIN_DP * 2) - insetLeft - insetRight).coerceAtLeast(0)
        val width = minOf(dp(DOCK_MAX_WIDTH_DP), available, dockNaturalWidth)
        if (rootWidth > 0 && params.width != width) { params.width = width; dock.layoutParams = params }
    }

    private val dockNaturalWidth: Int by lazy(LazyThreadSafetyMode.NONE) {
        val paint = TextPaint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, DOCK_LABEL_SP, resources.displayMetrics)
        }
        val widest = SettingsTab.entries.maxOf { paint.measureText(getString(it.labelRes)) }
        maxOf(dp(DOCK_SLOT_MIN_DP), kotlin.math.ceil(widest).toInt() + dp(DOCK_LABEL_ROOM_DP)) * SettingsTab.entries.size + dp(DOCK_INSET_DP * 2)
    }

    private fun installPageStretch(index: Int) {
        if (!chromeReady || stretches[index] != null) return
        val scroll = homePageHosts[index].getChildAt(0) as? NestedScrollView ?: return
        stretches[index] = lumen.installStretch(scroll) { homePager?.let { it.selectedPage == index && it.isSettled } == true }
    }

    private fun setupChrome() {
        val target = contentTarget ?: return
        val capsule = topCapsule ?: return
        val palette = lumen.palette
        chromeReady = true
        homePageHosts.indices.forEach(::installPageStretch)
        if (pageRoute != Route.Main) {
            contentScrolls.forEach { s -> lumen.installStretch(s) { morph?.isSettledExpanded == true }?.let(detailStretches::add) }
        }
        lumen.bindContentSource(homePager ?: target)
        chrome = GlowFloatingChrome(target, { lumen.engine }, ::edgeCoverage).apply {
            attach(capsule, GlowScrollEdge.TOP, palette.textPrimary, companions = topButtons, thickenHost = false, onForeground = foregroundFor(capsule, palette))
            homeDock?.let { dock -> attach(dock, GlowScrollEdge.BOTTOM, palette.textPrimary) { dock.setLegibility(it, palette.surface) } }
        }
    }

    private fun edgeCoverage(edge: GlowScrollEdge): Float = homePager?.let { pager ->
        GlowScrollEdgePolicy.pagerCoverage(pager.pagePosition, SettingsTab.entries.size) { i ->
            scrollCoverage(homePageHosts[i].getChildAt(0) as? NestedScrollView, edge)
        }
    } ?: scrollCoverage(detailScroll, edge)

    private fun scrollCoverage(scroll: NestedScrollView?, edge: GlowScrollEdge): Float {
        scroll ?: return 0f
        return when (edge) {
            GlowScrollEdge.TOP -> GlowScrollEdgePolicy.topCoverage(scroll.scrollY, topInsetPx)
            GlowScrollEdge.BOTTOM -> {
                val range = scroll.getChildAt(0)?.let { (it.height - (scroll.height - scroll.paddingTop - scroll.paddingBottom)).coerceAtLeast(0) } ?: 0
                GlowScrollEdgePolicy.bottomCoverage(scroll.scrollY, range, bottomInsetPx)
            }
        }
    }

    private fun foregroundFor(bar: ViewGroup, palette: LumenPalette): (Float) -> Unit = { boost ->
        val fg = GlowLegibilityPolicy.foreground(palette.textPrimary, boost)
        val tint = ColorStateList.valueOf(fg)
        for (i in 0 until bar.childCount) when (val child = bar.getChildAt(i)) {
            is TextView -> child.setTextColor(fg)
            is ImageView -> child.imageTintList = tint
        }
    }

    private fun ensureHomePage(index: Int) {
        val host = homePageHosts[index]
        if (host.isNotEmpty()) return
        val tab = SettingsTab.entries[index]
        pageUi.stateNamespace = "home.${tab.name}."
        val content = PerfTrace.section("page.build.${tab.name}") {
            when (tab) {
                SettingsTab.Home -> pageUi.buildHomePage(withRoutes = splitLayout)
                SettingsTab.Icon -> pageUi.buildIconPage()
                SettingsTab.Background -> pageUi.buildBackgroundPage()
                SettingsTab.Display -> pageUi.buildDisplayPage(withBranding = true)
                SettingsTab.Module -> pageUi.buildModulePage()
            }
        }
        (content as? NestedScrollView)?.let { managedPaddingScrolls += it; contentScrolls += it; applyScrollPadding(it) }
        host.addView(content, FrameLayout.LayoutParams(-1, -1))
        PerfTrace.section("page.adopt.${tab.name}") { meguviz.adopt(content, "home/${tab.name}") }
        PerfTrace.section("page.stretch.${tab.name}") { installPageStretch(index) }
        (content as? NestedScrollView)?.let(::pageHeading)?.let { headings += it }
    }

    private fun prewarmHomePages() {
        if (isFinishing || isDestroyed) return
        val current = homePager?.selectedPage ?: return
        SettingsTab.entries.indices.filter { homePageHosts[it].isEmpty() }
            .sortedBy { kotlin.math.abs(it - current) }
            .forEach { idx -> meguviz.runWhenIdle(ready = ::isIdleForPrewarm) { ensureHomePage(idx) } }
    }

    private fun isIdleForPrewarm() = !touching && !isFinishing && homePager?.isSettled == true

    private fun pageHeading(scroll: NestedScrollView): TextView? {
        fun firstText(view: View?): TextView? = when (view) {
            is TextView -> view
            is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { firstText(view.getChildAt(it)) }
            else -> null
        }
        return firstText((scroll.getChildAt(0) as? ViewGroup)?.getChildAt(0))
    }

    private fun showSettingsSearch(source: ImageView? = null) {
        PerfTrace.section("search.buildAllPages") { SettingsTab.entries.indices.forEach(::ensureHomePage) }
        val targets = pageUi.searchTargets.associateBy { it.titleRes }
        val items = targets.values.map {
            SettingsSearchItem(it.titleRes, getString(it.titleRes), getString(it.section.titleRes), getString(it.section.tab.labelRes), SettingsSearch.order(it.section, it.sequence))
        }
        pageUi.dialog(getString(R.string.settings_search), anchor = source, anchorStyle = ModalAnchorStyle.BUBBLE) { dialog, container ->
            val results = pageUi.groupCard(DividedColumn(this)).apply { id = R.id.native_settings_search_results }
            val empty = pageUi.text(getString(R.string.settings_search_empty), 14f, secondary = true).apply {
                gravity = Gravity.CENTER; setPadding(0, dp(20), 0, dp(12))
            }
            val input = pageUi.engineEditText(EditText(this).apply {
                id = R.id.native_settings_search
                hint = getString(R.string.settings_search_hint)
                textSize = 15f; setTextColor(lumen.palette.textPrimary); setHintTextColor(lumen.palette.textSecondary)
                isSingleLine = true; imeOptions = EditorInfo.IME_ACTION_SEARCH; setPadding(dp(16), 0, dp(16), 0)
            })
            val resultScroll = LumenMaxHeightScrollView(this, minOf(dp(320), resources.displayMetrics.heightPixels / 2))
            fun render(query: String) {
                results.removeAllViews()
                val matches = if (query.isBlank()) emptyList() else SettingsSearch.rank(query, items)
                resultScroll.isGone = matches.isEmpty()
                empty.isVisible = query.isNotBlank() && matches.isEmpty()
                matches.forEach { match ->
                    results.addView(pageUi.action(match.title, getString(R.string.settings_search_location, match.tab, match.section), moduleRequired = false) {
                        modals.dismiss(dialog, container) { targets[match.key]?.let(::revealSetting) }
                    }.apply {
                        titleView.textSize = 15f; summaryView.textSize = 12f; minimumHeight = dp(56)
                        setPaddingRelative(dp(16), dp(10), dp(14), dp(10))
                    }, LinearLayout.LayoutParams(-1, -2))
                }
                pageUi.groupCard(results)
            }
            input.doAfterTextChanged { render(it?.toString().orEmpty()) }
            container.addView(input, LinearLayout.LayoutParams(-1, dp(INPUT_HEIGHT_DP)).apply { topMargin = dp(12) })
            container.addView(empty, LinearLayout.LayoutParams(-1, -2))
            container.addView(resultScroll.apply { addView(results) }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
            render("")
            input.requestFocus()
        }
    }

    fun cancelReveal() = reveal.cancel()

    private fun revealSetting(target: NativePageUi.SettingsTarget) {
        val index = target.section.tab.ordinal
        val pager = homePager ?: return
        ensureHomePage(index)
        pager.selectPage(index)
        val scroll = homePageHosts[index].getChildAt(0) as? NestedScrollView ?: return
        reveal.reveal(scroll, revealAnchor(target.view), topOffsetPx = insetTop + dp(CONTENT_CLEARANCE_DP))
    }

    private fun revealAnchor(view: View): View {
        var collapsed: View? = null
        var node: View? = view
        while (node != null) { if (node.isGone) collapsed = node; node = node.parent as? View }
        var cur: View = collapsed ?: return view
        while (true) {
            val parent = cur.parent as? ViewGroup ?: return view
            for (i in parent.indexOfChild(cur) - 1 downTo 0) {
                parent.getChildAt(i).takeIf { it.isVisible && it.height > 0 }?.let { return it }
            }
            cur = parent
        }
    }

    fun navigate(route: Route, source: View, title: TextView) {
        if (morph?.isExpanded == false) return
        ContainerMorphLauncher.launch(this, activityForRoute(route), source, title, configure = {
            it.putExtra("native.title", title.text.toString())
            if (route is Route.ColorPicker) it.putExtra("native.package", route.pkgName)
        })
    }

    fun requestBack() {
        if (pageUi.confirmDiscard { closePage() }) return
        val pager = homePager
        if (pageRoute == Route.Main && pager != null && pager.selectedPage != 0) { pager.selectPage(0); return }
        closePage()
    }

    fun updatePageTitle(title: String) { toolbarTitle?.text = title }
    private fun closePage() { morph?.commitBack() ?: finish() }
    fun dp(value: Int): Int = (value * resources.displayMetrics.density + .5f).toInt()
    fun isDark(): Boolean = resources.configuration.isUiInNightMode

    @Suppress("DEPRECATION")
    fun launchBackup() {
        val stamp = java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"))
        startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE); type = "application/json"
            putExtra(Intent.EXTRA_TITLE, "SplashScreenAdvanced_$stamp.json")
        }, 401)
    }

    @Suppress("DEPRECATION")
    fun launchRestore() {
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE); type = "application/json"
        }, 402)
    }

    @Suppress("DEPRECATION")
    fun launchBackgroundPicker() {
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE); type = "image/*"
        }, 404)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        when (requestCode) {
            401 -> BackupUtils.handleCreateDocument(this, data?.data)
            402 -> BackupUtils.handleReadDocument(this, data?.data)
            404 -> data?.data?.let { uri ->
                uiScope.launch {
                    when (withContext(Dispatchers.IO) { LiquidBackgroundStore.importFromUri(applicationContext, uri) }) {
                        is LiquidBackgroundImportResult.Success -> if (!isFinishing && !isDestroyed) recreate()
                        is LiquidBackgroundImportResult.Failure -> toast(R.string.background_import_failed)
                    }
                }
            }
        }
    }

    fun requestScanPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        ) IconScanService.start(this)
        else requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 403)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 403) {
            if (grantResults.firstOrNull() != PackageManager.PERMISSION_GRANTED) toast(R.string.sr_scan_notification_denied)
            IconScanService.start(this)
        }
    }

    private fun resolvePalette(): LumenPalette {
        val dark = isDark()
        val dynamic = repository.get(Preferences.Module.UI_STYLE) == 1
        fun accent(light: Int, darkTone: Int) = getColor(if (dark) darkTone else light)
        val primary = if (dynamic) accent(android.R.color.system_accent1_600, android.R.color.system_accent1_200)
        else if (dark) Color.rgb(156, 199, 255) else Color.rgb(36, 105, 206)
        val onPrimary = if (dynamic) accent(android.R.color.system_accent1_0, android.R.color.system_accent1_800)
        else if (dark) Color.rgb(0, 49, 94) else Color.WHITE
        val secondary = if (dynamic) accent(android.R.color.system_accent2_600, android.R.color.system_accent2_200) else primary
        val tertiary = if (dynamic) accent(android.R.color.system_accent3_600, android.R.color.system_accent3_200) else primary
        return LumenPalette.modern(primary, onPrimary, secondary, tertiary, dark)
    }

    private fun recoverDegradedGlass(): Boolean {
        val backend = lumen.diagnostics()?.takeIf { it.effectiveSkin == SkinId.LIQUID }?.liquidBackendName
        if (liquidBackendSeen != null && backend == TRANSLUCENT_BACKEND && !isFinishing) { recreate(); return true }
        if (backend != null && backend != TRANSLUCENT_BACKEND) liquidBackendSeen = backend
        return false
    }

    override fun onStart() { super.onStart(); meguviz.onStart(); lumen.onStart() }

    override fun onResume() {
        super.onResume()
        meguviz.onResume()
        if (renderingConfig != repository.uiConfigFlow.value || renderingSkin != LumenEngine.requestedMaterial(this) ||
            renderingBackground != LiquidBackgroundStore.read(this).config
        ) { recreate(); return }
        if (recoverDegradedGlass()) return
        FairMemorySessionStore.remember(pageRoute)
        homePager?.let { FairMemorySessionStore.rememberHomeTab(it.selectedPage) }
        uiState.refreshRestartState()
        pageUi.refresh()
        if (pageRoute == Route.Main && (!prewarmQueued || homePageHosts.any { it.isEmpty() })) {
            prewarmQueued = true
            window.decorView.removeCallbacks(prewarmRunnable)
            window.decorView.postDelayed(prewarmRunnable, PREWARM_DELAY_MS)
        }
        startedJob?.cancel()
        startedJob = uiScope.launch {
            launch { uiState.state.collect { pageUi.refresh() } }
            launch { repository.preferenceUpdates.collect { pageUi.refresh() } }
            launch {
                repository.globalReloadEvent.collect {
                    if (renderingConfig != repository.uiConfigFlow.value && !pageUi.hasUnsavedChanges) recreate()
                    else pageUi.onPreferencesReloaded()
                }
            }
            launch { pageUi.observeUpdates() }
        }
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> touching = true
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> touching = false
        }
        lumen.onDispatchTouchEvent(event)
        return elastic.dispatch(event) { super.dispatchTouchEvent(it) }
    }

    override fun onPause() { startedJob?.cancel(); startedJob = null; reveal.cancel(); elastic.clear(); meguviz.onPause(); super.onPause() }
    override fun onStop() { startedJob?.cancel(); startedJob = null; elastic.clear(); meguviz.onStop(); lumen.onStop(); super.onStop() }

    internal fun trimUiMemory(critical: Boolean) {
        meguviz.trimMemory(critical)
        lumen.onTrimMemory(if (critical) TRIM_MEMORY_RUNNING_CRITICAL else TRIM_MEMORY_UI_HIDDEN)
        if (critical) { reveal.cancel(); elastic.clear() }
    }

    override fun onTrimMemory(level: Int) { lumen.onTrimMemory(level); super.onTrimMemory(level) }
    @Deprecated("Deprecated in Java")
    override fun onLowMemory() { lumen.onLowMemory(); super.onLowMemory() }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBundle("native.page", pageUi.saveState().apply { homePager?.let { putInt("native.home.tab", it.selectedPage) } })
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        fun safe(block: () -> Unit) {
            try { block() } catch (_: Throwable) {}
        }
        try {
            safe { FairMemorySessionStore.unregisterActivity(this) }
            safe { window.decorView.removeCallbacks(prewarmRunnable) }
            safe { backBridge?.setRegistered(false); backBridge = null }
            safe { uiScope.cancel() }
            safe { pageUi.dispose() }
            safe { morph?.onDestroy() }
            safe { modals.onDestroy() }
            safe { elastic.dispose() }
            safe { textChain?.dispose() }
            safe { stretches.forEach(lumen::finishStretch); finishDetailStretches(clear = true) }
            safe { chrome?.dispose(); chrome = null }
            safe { homeDock?.dispose() }
            safe { lumen.onDestroy() }
            safe { meguviz.close() }
        } finally {
            super.onDestroy()
        }
    }
}

class BasicActivity : NativeSettingsActivity() { override val pageRoute = Route.Basic }
class ScopeActivity : NativeSettingsActivity() { override val pageRoute = Route.Scope }
class IconActivity : NativeSettingsActivity() { override val pageRoute = Route.Icon }
class BottomActivity : NativeSettingsActivity() { override val pageRoute = Route.Bottom }
class BackgroundActivity : NativeSettingsActivity() { override val pageRoute = Route.Background }
class DisplayActivity : NativeSettingsActivity() { override val pageRoute = Route.Display }
class DeveloperActivity : NativeSettingsActivity() { override val pageRoute = Route.Developer }
class AboutActivity : NativeSettingsActivity() { override val pageRoute = Route.About }
class CustomScopeActivity : NativeSettingsActivity() { override val pageRoute = Route.CustomScope }
class IgnoreAppIconActivity : NativeSettingsActivity() { override val pageRoute = Route.IgnoreAppIcon }
class HideIconActivity : NativeSettingsActivity() { override val pageRoute = Route.HideIcon }
class RemoveBrandingActivity : NativeSettingsActivity() { override val pageRoute = Route.RemoveBranding }
class BackgroundExceptActivity : NativeSettingsActivity() { override val pageRoute = Route.BackgroundExcept }
@SuppressLint("CustomSplashScreen")
class ForceSplashActivity : NativeSettingsActivity() { override val pageRoute = Route.ForceSplash }
class MinDurationActivity : NativeSettingsActivity() { override val pageRoute = Route.MinDuration }
class BgIndividualActivity : NativeSettingsActivity() { override val pageRoute = Route.BgIndividual }
class ColorPickerActivity : NativeSettingsActivity() {
    override val pageRoute: Route get() = Route.ColorPicker(intent.getStringExtra("native.package").orEmpty())
}

private val ROUTE_META: Map<Route, Pair<Class<out Activity>, Int>> = mapOf(
    Route.Basic to (BasicActivity::class.java to R.string.basic_settings),
    Route.Scope to (ScopeActivity::class.java to R.string.custom_scope_settings),
    Route.Icon to (IconActivity::class.java to R.string.icon_settings),
    Route.Bottom to (BottomActivity::class.java to R.string.bottom_settings),
    Route.Background to (BackgroundActivity::class.java to R.string.background_settings),
    Route.Display to (DisplayActivity::class.java to R.string.display_settings),
    Route.Developer to (DeveloperActivity::class.java to R.string.dev_settings),
    Route.About to (AboutActivity::class.java to R.string.about),
    Route.CustomScope to (CustomScopeActivity::class.java to R.string.custom_scope_title),
    Route.IgnoreAppIcon to (IgnoreAppIconActivity::class.java to R.string.default_style_title),
    Route.HideIcon to (HideIconActivity::class.java to R.string.hide_splash_screen_icon_title),
    Route.RemoveBranding to (RemoveBrandingActivity::class.java to R.string.background_image_title),
    Route.BackgroundExcept to (BackgroundExceptActivity::class.java to R.string.background_except_title),
    Route.ForceSplash to (ForceSplashActivity::class.java to R.string.force_show_splash_screen_title),
    Route.MinDuration to (MinDurationActivity::class.java to R.string.min_duration),
    Route.BgIndividual to (BgIndividualActivity::class.java to R.string.configure_bg_colors_individually),
)

fun activityForRoute(route: Route): Class<out Activity> = when (route) {
    is Route.ColorPicker -> ColorPickerActivity::class.java
    else -> ROUTE_META[route]?.first ?: MainActivity::class.java
}

fun pageTitleResource(route: Route): Int = when (route) {
    is Route.ColorPicker -> R.string.set_custom_bg_color
    else -> ROUTE_META[route]?.second ?: R.string.app_name
}

private interface BackBridge { fun setRegistered(registered: Boolean) }

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private class Api33BackBridge(private val activity: Activity, private val callback: OnBackInvokedCallback) : BackBridge {
    private var registered = false
    override fun setRegistered(registered: Boolean) {
        if (this.registered == registered) return
        if (registered) activity.onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback)
        else activity.onBackInvokedDispatcher.unregisterOnBackInvokedCallback(callback)
        this.registered = registered
    }
}

@RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
private object Api34BackCallbackFactory {
    fun create(onStarted: () -> Unit, onProgressed: (Float) -> Unit, onCancelled: () -> Unit, onInvoked: () -> Unit): OnBackInvokedCallback =
        object : OnBackAnimationCallback {
            override fun onBackStarted(backEvent: BackEvent) = onStarted()
            override fun onBackProgressed(backEvent: BackEvent) = onProgressed(backEvent.progress)
            override fun onBackCancelled() = onCancelled()
            override fun onBackInvoked() = onInvoked()
        }
}

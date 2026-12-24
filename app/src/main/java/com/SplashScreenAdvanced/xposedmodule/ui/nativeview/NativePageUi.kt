package com.SplashScreenAdvanced.xposedmodule.ui.nativeview

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Bundle
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.TextUtils
import android.text.style.AbsoluteSizeSpan
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.view.ViewTreeObserver
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.core.graphics.ColorUtils
import androidx.core.net.toUri
import androidx.core.view.isEmpty
import androidx.core.widget.NestedScrollView
import com.SplashScreenAdvanced.xposedmodule.R
import com.SplashScreenAdvanced.xposedmodule.data.Route
import com.SplashScreenAdvanced.xposedmodule.data.preference.PreferenceKey
import com.SplashScreenAdvanced.xposedmodule.ui.component.observeNativeUpdates
import com.SplashScreenAdvanced.xposedmodule.ui.settings.SettingsSection
import com.SplashScreenAdvanced.xposedmodule.ui.settings.SettingsTab
import com.SplashScreenAdvanced.xposedmodule.utils.execShell
import com.SplashScreenAdvanced.xposedmodule.utils.toast
import com.lumen.coacervation.engine.interaction.ElasticInteractionController
import com.lumen.coacervation.engine.motion.expansion.SectionExpansionController
import com.lumen.coacervation.engine.motion.modal.ModalAnchorStyle
import com.lumen.coacervation.engine.motion.pager.LumenPageScrollView
import com.lumen.coacervation.engine.widget.CoverableRippleDrawable
import com.lumen.coacervation.engine.widget.LumenMaxHeightScrollView
import io.github.jichuo1.meguviz.android.extensions.textColor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

data class NativeChoice<T>(val value: T, val title: String, val summary: String? = null)

/** 统一设置页原生控件工厂、双向绑定、手风琴展开与引擎弹窗封装。 */
class NativePageUi(val activity: NativeSettingsActivity, val restored: Bundle?) {
    val repo get() = activity.repository
    val lumen get() = activity.lumen
    val palette get() = lumen.palette
    var stateNamespace = ""
    var backButton: View? = null

    private val bindings = mutableListOf<() -> Unit>()
    private val stateWriters = mutableListOf<(Bundle) -> Unit>()
    private val disposables = mutableListOf<() -> Unit>()
    private val pageScrolls = mutableListOf<LumenPageScrollView>()
    private val gatedWork = TabGatedWork()
    val shownTab get() = gatedWork.shownTab

    private var dirty: () -> Boolean = { false }
    private var discard: () -> Unit = {}
    private var reloadDraft: () -> Unit = {}
    private var released = false
    internal val isReleased: Boolean get() = released
    val hasUnsavedChanges get() = dirty()

    class SettingsTarget(val titleRes: Int, val section: SettingsSection, val view: View, val sequence: Int)
    private val targets = LinkedHashMap<Int, SettingsTarget>()
    private var activeSection: SettingsSection? = null
    val searchTargets: Collection<SettingsTarget> get() = targets.values
    fun target(titleResource: Int): SettingsTarget? = targets[titleResource]

    fun dp(value: Int) = activity.dp(value)
    fun string(resource: Int, vararg args: Any): String = activity.getString(resource, *args)

    fun text(value: String, size: Float = 16f, secondary: Boolean = false, bold: Boolean = false) = TextView(activity).apply {
        text = value; textSize = size
        setTextColor(if (secondary) palette.textSecondary else palette.textPrimary)
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    fun column(): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL; clipChildren = false; clipToPadding = false
    }

    fun conditional(condition: () -> Boolean, build: LinearLayout.() -> Unit): View {
        val content = DividedColumn(activity).apply { build(); visibility = View.GONE }
        val chevron = View(activity)
        val card = AccordionCard(activity).apply {
            addView(content, LinearLayout.LayoutParams(-1, -2))
            addView(chevron, LinearLayout.LayoutParams(0, 0))
        }
        val controller = SectionExpansionController(card, content, chevron, activity.resources.displayMetrics.density,
            notifyPositionChanged = { lumen.notifyPositionChanged() }, recoil = true)
        var expanded = false; var settled = false
        bind {
            val wanted = condition()
            if (!settled || wanted != expanded) { controller.setExpanded(wanted, animate = settled); expanded = wanted; settled = true }
        }
        return card
    }

    fun scrollContent(stateKey: String = "scrollY", build: LinearLayout.() -> Unit = {}): NestedScrollView =
        LumenPageScrollView(activity, onUserScroll = { activity.cancelReveal() }, onContentTouch = {}).apply {
            id = if (stateKey == "masterScroll") R.id.native_master_scroll else R.id.native_scroll
            val namespacedKey = stateNamespace + stateKey
            isFillViewport = true; clipToPadding = false; clipChildren = false
            addView(column().apply { setPadding(dp(16), dp(12), dp(16), dp(24)); build() }, FrameLayout.LayoutParams(-1, -2))
            onScrollPositionChanged = { view -> if (!released) lumen.notifyScrollPositionChanged(view) }
            pageScrolls += this
            addStateWriter { it.putInt(namespacedKey, scrollY) }
            post { scrollTo(0, restored?.getInt(namespacedKey) ?: 0) }
        }

    fun LinearLayout.addSetting(view: View) {
        addView(view, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = if (view is AccordionCard) 0 else dp(ROW_GAP_DP) })
    }

    fun expandable(title: String, summary: String? = null, value: String? = null, stateKey: String, build: LinearLayout.() -> Unit): View {
        val key = stateNamespace + "expanded." + stateKey
        val header = row(title, summary).apply { valueView.text = value }
        val chevron = ImageView(activity).apply {
            setImageResource(R.drawable.ic_expand)
            imageTintList = ColorStateList.valueOf(palette.textSecondary)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        header.addView(chevron, LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginStart = dp(12) })
        val content = DividedColumn(activity).apply { build(); visibility = View.GONE }
        val card = AccordionCard(activity).apply {
            addView(header, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(ROW_GAP_DP) })
            addView(content, LinearLayout.LayoutParams(-1, -2))
        }
        val controller = SectionExpansionController(card, content, chevron, activity.resources.displayMetrics.density,
            notifyPositionChanged = { lumen.notifyPositionChanged() }, recoil = true)
        var expanded = restored?.getBoolean(key) ?: false
        controller.setExpanded(expanded, animate = false)
        header.isClickable = true
        header.setOnClickListener { expanded = !expanded; controller.setExpanded(expanded) }
        addStateWriter { it.putBoolean(key, expanded) }
        return card
    }

    fun <V : View> V.tracked(titleResource: Int): V = also { view ->
        val section = activeSection ?: return@also
        if (titleResource !in targets) targets[titleResource] = SettingsTarget(titleResource, section, view, targets.size)
    }

    fun LinearLayout.section(section: SettingsSection, build: LinearLayout.() -> Unit) {
        val body = DividedColumn(activity)
        val outer = activeSection
        activeSection = section
        try { body.build() } finally { activeSection = outer }
        if (body.isEmpty()) return
        groupCard(body)
        addView(sectionTitle(string(section.titleRes)), LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = dp(if (isEmpty()) 4 else 18); bottomMargin = dp(8)
        })
        addView(body, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(4) })
    }

    internal fun groupCard(body: DividedColumn): DividedColumn = body.apply {
        adoptIntoGroup(this)
        background = lumen.cardBackground(palette.surfaceVariant, GROUP_RADIUS_DP)
        val radius = dp(GROUP_RADIUS_DP.toInt()).toFloat()
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) = outline.setRoundRect(0, 0, view.width, view.height, radius)
        }
        clipToOutline = true
    }

    private fun adoptIntoGroup(column: DividedColumn) {
        column.drawsDividers = true
        column.dividerColor = ColorUtils.setAlphaComponent(palette.textSecondary, DIVIDER_ALPHA)
        column.dividerInsetStart = dp(18); column.dividerInsetEnd = dp(16)
        for (i in 0 until column.childCount) {
            val child = column.getChildAt(i)
            (child.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                if (lp.topMargin != 0 || lp.bottomMargin != 0) { lp.topMargin = 0; lp.bottomMargin = 0; child.layoutParams = lp }
            }
            if (child is DividedColumn) { adoptIntoGroup(child); continue }
            child.background = null
            if (child is NativeRow || child.isClickable) {
                child.foreground = activity.meguviz.own(CoverableRippleDrawable.rounded(palette, dp(GROUPED_ROW_CORNER_DP).toFloat()))
            }
        }
    }

    private fun sectionTitle(value: String): TextView = text(value, 13f, bold = true).apply {
        textColor = palette.primary; alpha = .9f; letterSpacing = .02f
        setPaddingRelative(dp(8), 0, dp(8), 0); isAccessibilityHeading = true
    }

    fun bind(update: () -> Unit) { bindings += update; update() }
    fun refresh() { if (!released) bindings.forEach { it() } }
    fun addStateWriter(write: (Bundle) -> Unit) { stateWriters += write }
    fun onDispose(action: () -> Unit) { if (released) { try { action() } catch (_: Throwable) {} } else disposables += action }
    fun saveState(): Bundle = Bundle().also { b -> stateWriters.forEach { it(b) } }
    fun stageChanges(hasChanges: () -> Boolean, discardChanges: () -> Unit, onReload: () -> Unit = discardChanges) {
        dirty = hasChanges; discard = discardChanges; reloadDraft = onReload
    }
    fun onPreferencesReloaded() { if (!hasUnsavedChanges) reloadDraft(); refresh() }

    fun dispose() {
        released = true
        disposables.asReversed().forEach { try { it() } catch (_: Throwable) {} }
        disposables.clear()
        pageScrolls.forEach { it.onScrollPositionChanged = null }
        pageScrolls.clear(); bindings.clear(); stateWriters.clear(); gatedWork.clear()
    }

    fun whileVisible(tab: SettingsTab, work: suspend () -> Unit) = gatedWork.add(tab, work)
    suspend fun observeUpdates() = coroutineScope { launch { observeNativeUpdates() }; launch { gatedWork.run() } }

    fun confirmDiscard(onDiscarded: () -> Unit): Boolean {
        if (!hasUnsavedChanges) return false
        dialog(string(R.string.not_saved_title), string(R.string.not_saved_hint)) { dialog, container ->
            dialogActions(container,
                button(string(R.string.button_abandonment)) { activity.modals.dismiss(dialog, container) { discard(); onDiscarded() } },
                button(string(R.string.button_reedit), filled = true) { activity.modals.dismiss(dialog, container) })
        }
        return true
    }

    fun row(title: String, summary: String? = null): NativeRow = NativeRow(activity, title, summary).apply {
        background = lumen.cardBackground(palette.surfaceVariant, 16f)
        foreground = activity.meguviz.own(CoverableRippleDrawable.rounded(palette, dp(16).toFloat()))
        clipChildren = false; clipToPadding = false
    }

    fun action(title: String, summary: String? = null, moduleRequired: Boolean = true, onClick: (NativeRow) -> Unit): NativeRow =
        row(title, summary).apply { isClickable = true; setOnClickListener { if (requireModule(moduleRequired)) onClick(this) } }

    fun navigation(titleResource: Int, route: Route, summaryResource: Int? = null, moduleRequired: Boolean = true, searchable: Boolean = true): View =
        action(string(titleResource), summaryResource?.let(::string), moduleRequired) {
            activity.navigate(route, it, it.titleView)
        }.also { if (searchable) it.tracked(titleResource) }

    fun switch(
        titleResource: Int, key: PreferenceKey<Boolean>, summaryResource: Int? = null,
        moduleRequired: Boolean = true, enabled: () -> Boolean = { true }, after: (Boolean) -> Unit = {},
    ): View {
        val row = row(string(titleResource), summaryResource?.let(::string)).apply { tag = ElasticInteractionController.EXCLUDED_TAG }
        val toggle = engineSwitch(Switch(activity).apply { contentDescription = string(titleResource); isSaveEnabled = false })
        row.addView(toggle, LinearLayout.LayoutParams(-2, -2))
        var rebinding = false
        toggle.setOnCheckedChangeListener { _, checked ->
            if (!rebinding) {
                if (enabled() && requireModule(moduleRequired) && write(key, checked)) after(checked)
                rebinding = true; toggle.isChecked = repo.get(key); rebinding = false
                refresh()
            }
        }
        row.setOnClickListener { if (enabled()) toggle.toggle() }
        bind {
            val en = enabled()
            rebinding = true; toggle.isChecked = repo.get(key); rebinding = false
            row.isEnabled = en; toggle.isEnabled = en; row.alpha = if (en) 1f else .45f
        }
        return row.tracked(titleResource)
    }

    fun <T : Any> choice(
        titleResource: Int, entries: () -> List<NativeChoice<T>>, current: () -> T,
        summaryResource: Int? = null, moduleRequired: Boolean = true, selected: (T) -> Unit,
    ): View {
        val row = action(string(titleResource), summaryResource?.let(::string), moduleRequired) { source ->
            dialog(string(titleResource), summaryResource?.let(::string), source) { dialog, container ->
                val options = column().apply { setPadding(0, dp(3), 0, dp(3)) }
                entries().forEach { entry ->
                    val option = TextView(activity).apply {
                        text = SpannableStringBuilder(entry.title).apply {
                            entry.summary?.let { s ->
                                append('\n'); val start = length; append(s)
                                setSpan(AbsoluteSizeSpan(13, true), start, length, 0)
                                setSpan(ForegroundColorSpan(palette.textSecondary), start, length, 0)
                            }
                        }
                        textSize = 16f; setTextColor(palette.textPrimary); setLineSpacing(dp(2).toFloat(), 1f)
                        minHeight = dp(52); gravity = Gravity.CENTER_VERTICAL; setPadding(dp(16), dp(12), dp(16), dp(12))
                        isClickable = true
                        setOnClickListener { activity.modals.dismiss(dialog, container) { selected(entry.value); refresh() } }
                        lumen.styleSelectionControl(this, 14f, entry.value == current())
                    }
                    options.addView(option, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
                }
                container.addView(LumenMaxHeightScrollView(activity, dp(420)).apply { addView(options) },
                    LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
            }
        }
        bind { row.valueView.text = entries().firstOrNull { it.value == current() }?.title.orEmpty() }
        return row.tracked(titleResource)
    }

    fun intChoice(
        titleResource: Int, key: PreferenceKey<Int>, titles: List<Int>, summaryResource: Int? = null,
        moduleRequired: Boolean = true, after: (Int) -> Unit = {},
    ): View = choice(titleResource, { titles.mapIndexed { i, t -> NativeChoice(i, string(t)) } }, { repo.get(key) },
        summaryResource, moduleRequired) { if (write(key, it)) after(it) }

    fun <T : Any> write(key: PreferenceKey<T>, value: T): Boolean =
        runCatching { repo.update(key, value); true }.getOrElse { activity.toast(R.string.save_failed); false }

    fun requireModule(required: Boolean = true): Boolean =
        if (!required || activity.uiState.moduleActive) true else { activity.toast(R.string.make_sure_active); false }

    fun iconButton(@DrawableRes icon: Int, description: String, clicked: () -> Unit): ImageView = ImageView(activity).apply {
        setImageResource(icon); imageTintList = ColorStateList.valueOf(palette.textPrimary)
        setPadding(dp(10), dp(10), dp(10), dp(10))
        background = lumen.chromeOverlayBackground(palette.surface, 24f)
        foreground = activity.meguviz.own(CoverableRippleDrawable.rounded(palette, dp(24).toFloat()))
        contentDescription = description; isClickable = true; setOnClickListener { clicked() }
    }

    fun button(label: String, filled: Boolean = false, clicked: () -> Unit): Button = Button(activity).apply {
        text = label; isAllCaps = false; textSize = 15f; stateListAnimator = null
        minHeight = dp(BUTTON_HEIGHT_DP); minimumHeight = dp(BUTTON_HEIGHT_DP); minWidth = 0; minimumWidth = 0
        setPadding(dp(16), 0, dp(16), 0); maxLines = 1; ellipsize = TextUtils.TruncateAt.END
        setOnClickListener { clicked() }
        lumen.styleActionButton(this, filled = filled)
        if (filled) setTextColor(palette.primary)
    }

    fun buttonRow(vararg buttons: Button, stacked: Boolean = buttons.size > 2): LinearLayout = LinearLayout(activity).apply {
        orientation = if (stacked) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        clipChildren = false; clipToPadding = false
        buttons.forEachIndexed { idx, btn ->
            addView(btn, if (stacked) LinearLayout.LayoutParams(-1, dp(BUTTON_HEIGHT_DP)).apply { if (idx > 0) topMargin = dp(8) }
            else LinearLayout.LayoutParams(0, dp(BUTTON_HEIGHT_DP), 1f).apply { if (idx > 0) marginStart = dp(8) })
        }
    }

    fun dialogActions(container: LinearLayout, vararg buttons: Button, stacked: Boolean = buttons.size > 2) {
        container.addView(buttonRow(*buttons, stacked = stacked), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(16) })
    }

    fun numberDialog(
        title: String, message: String?, current: Int?, min: Int = 0, max: Int = Int.MAX_VALUE,
        anchor: NativeRow? = null, chosen: (Int?) -> Unit,
    ) = dialog(title, message, anchor) { dialog, container ->
        val input = engineEditText(EditText(activity).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(current?.let { String.format(Locale.ROOT, "%d", it) }.orEmpty())
            setTextColor(palette.textPrimary); setSelectAllOnFocus(true); setPadding(dp(14), dp(12), dp(14), dp(12))
        })
        container.addView(input, LinearLayout.LayoutParams(-1, dp(INPUT_HEIGHT_DP)).apply { topMargin = dp(16) })
        dialogActions(container,
            button(string(R.string.button_cancel)) { activity.modals.dismiss(dialog, container) },
            button(string(android.R.string.ok), filled = true) {
                val raw = input.text.toString(); val value = raw.toIntOrNull()
                if (raw.isNotBlank() && (value == null || value !in min..max)) input.error = "$min..$max"
                else activity.modals.dismiss(dialog, container) { chosen(value) }
            })
    }

    fun dialog(
        title: String, message: String? = null, anchor: View? = null,
        anchorStyle: ModalAnchorStyle = ModalAnchorStyle.CONTAINER, onDismissed: () -> Unit = {},
        build: (Dialog, LinearLayout) -> Unit,
    ) {
        val dialog = Dialog(activity)
        val container = activity.modals.createContainer()
        val sourceTitle = (anchor as? NativeRow)?.titleView?.text?.toString()
        container.addView(text(sourceTitle ?: title, 20f, bold = true))
        if (sourceTitle != null && sourceTitle != title) container.addView(text(title, 14f, secondary = true).apply { setPadding(0, dp(4), 0, 0) })
        if (!message.isNullOrBlank()) container.addView(text(message, 14f, secondary = true).apply { setPadding(0, dp(8), 0, 0); setLineSpacing(dp(2).toFloat(), 1f) })
        build(dialog, container)
        activity.modals.present(dialog, container, anchor = anchor, anchorStyle = anchorStyle, onBackDismiss = onDismissed)
    }

    fun openUrl(url: String) {
        try { activity.startActivity(Intent(Intent.ACTION_VIEW, url.toUri())) } catch (_: Throwable) { activity.toast(R.string.no_browser) }
    }

    fun showRestartDialog(source: ImageView? = null) = dialog(string(R.string.restart_title), string(R.string.restart_message),
        anchor = source, anchorStyle = ModalAnchorStyle.BUBBLE) { dialog, container ->
        fun execute(cmd: String) = activity.modals.dismiss(dialog, container) {
            activity.uiScope.launch { withContext(Dispatchers.IO) { execShell(cmd) }; delay(300); activity.toast(R.string.no_root) }
        }
        dialogActions(container,
            button(string(R.string.restart_system_ui), filled = true) { execute("pkill -f com.android.systemui && pkill -f com.SplashScreenAdvanced.xposedmodule") },
            button(string(R.string.reboot)) { execute("reboot") },
            button(string(R.string.button_cancel)) { activity.modals.dismiss(dialog, container) })
    }
}

internal open class DividedColumn(context: Context) : LinearLayout(context) {
    var drawsDividers = false
        set(value) { if (field != value) { field = value; invalidate() } }
    var dividerInsetStart = 0; var dividerInsetEnd = 0; var dividerColor = 0
    private val paint = Paint()
    private val thickness = maxOf(1f, kotlin.math.round(resources.displayMetrics.density * .6f))
    private var drawnLayout = 0

    private val redrawOnRowMove = ViewTreeObserver.OnPreDrawListener {
        if (drawsDividers && rowLayout() != drawnLayout) invalidate()
        true
    }

    private fun rowLayout(): Int {
        var h = childCount
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            h = 31 * (31 * (31 * (31 * h + c.top) + c.translationY.toBits()) + c.alpha.toBits()) + c.visibility
        }
        return h
    }

    init { orientation = VERTICAL; clipChildren = false; clipToPadding = false }
    override fun onAttachedToWindow() { super.onAttachedToWindow(); viewTreeObserver.addOnPreDrawListener(redrawOnRowMove) }
    override fun onDetachedFromWindow() { viewTreeObserver.removeOnPreDrawListener(redrawOnRowMove); super.onDetachedFromWindow() }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        if (!drawsDividers) return
        drawnLayout = rowLayout()
        val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
        val left = (if (rtl) dividerInsetEnd else dividerInsetStart).toFloat()
        val right = width - (if (rtl) dividerInsetStart else dividerInsetEnd).toFloat()
        paint.color = dividerColor
        var first = true
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            if (c.visibility != VISIBLE || c.height == 0) continue
            if (first) { first = false; continue }
            val y = c.top + c.translationY
            paint.alpha = (Color.alpha(dividerColor) * c.alpha.coerceIn(0f, 1f)).toInt()
            canvas.drawRect(left, y - thickness / 2f, right, y + thickness / 2f, paint)
        }
    }
}

internal class AccordionCard(context: Context) : DividedColumn(context)

internal const val ROW_GAP_DP = 8
private const val GROUPED_ROW_CORNER_DP = 10
private const val GROUP_RADIUS_DP = 20f
private const val DIVIDER_ALPHA = 0x29
internal const val BUTTON_HEIGHT_DP = 48
internal const val INPUT_HEIGHT_DP = 52
private const val ROW_MIN_HEIGHT_DP = 64

@SuppressLint("ViewConstructor")
open class NativeRow(activity: NativeSettingsActivity, title: String, summary: String?) : LinearLayout(activity) {
    val titleView = TextView(activity).apply {
        text = title; textSize = 16f; setTextColor(activity.lumen.palette.textPrimary)
        typeface = Typeface.create(Typeface.DEFAULT, 600, false)
    }
    val summaryView = TextView(activity).apply {
        text = summary; textSize = 13f; setTextColor(activity.lumen.palette.textSecondary)
        visibility = if (summary.isNullOrBlank()) View.GONE else View.VISIBLE
        setPadding(0, activity.dp(3), 0, 0); setLineSpacing(activity.dp(2).toFloat(), 1f)
    }
    val valueView = TextView(activity).apply {
        textSize = 13f; setTextColor(activity.lumen.palette.textSecondary)
        maxWidth = activity.dp(128); gravity = Gravity.END
        maxLines = 2; ellipsize = TextUtils.TruncateAt.END
        setPadding(activity.dp(12), 0, 0, 0)
    }
    init {
        orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; minimumHeight = activity.dp(ROW_MIN_HEIGHT_DP)
        setPaddingRelative(activity.dp(18), activity.dp(14), activity.dp(16), activity.dp(14))
        addView(LinearLayout(activity).apply { orientation = VERTICAL; addView(titleView); addView(summaryView) }, LayoutParams(0, -2, 1f))
        addView(valueView, LayoutParams(-2, -2))
    }
}

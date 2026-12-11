package com.SplashScreenAdvanced.xposedmodule.ui.component

import android.annotation.SuppressLint
import android.graphics.Rect
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.core.view.isNotEmpty
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.SplashScreenAdvanced.xposedmodule.R
import com.SplashScreenAdvanced.xposedmodule.data.Route
import com.SplashScreenAdvanced.xposedmodule.data.preference.PreferenceKey
import com.SplashScreenAdvanced.xposedmodule.data.preference.Preferences
import com.SplashScreenAdvanced.xposedmodule.ui.nativeview.BUTTON_HEIGHT_DP
import com.SplashScreenAdvanced.xposedmodule.ui.nativeview.INPUT_HEIGHT_DP
import com.SplashScreenAdvanced.xposedmodule.ui.nativeview.NativeAppDraft
import com.SplashScreenAdvanced.xposedmodule.ui.nativeview.NativeAppDraftSnapshot
import com.SplashScreenAdvanced.xposedmodule.ui.nativeview.NativeContentViewport
import com.SplashScreenAdvanced.xposedmodule.ui.nativeview.NativePageUi
import com.SplashScreenAdvanced.xposedmodule.ui.nativeview.NativeRow
import com.SplashScreenAdvanced.xposedmodule.ui.nativeview.ROW_GAP_DP
import com.SplashScreenAdvanced.xposedmodule.ui.nativeview.engineCheckBox
import com.SplashScreenAdvanced.xposedmodule.ui.nativeview.engineEditText
import com.SplashScreenAdvanced.xposedmodule.utils.toMap
import com.SplashScreenAdvanced.xposedmodule.utils.toSet
import com.SplashScreenAdvanced.xposedmodule.utils.toast
import com.lumen.coacervation.engine.interaction.ElasticInteractionController
import com.lumen.coacervation.engine.widget.CoverableRippleDrawable
import io.github.jichuo1.meguviz.ui.recycler.UiListAdapter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.Collator
import java.util.Locale

private data class AppRowItem(
    val app: InstalledApp,
    val checked: Boolean,
    val valueText: String,
)

private class AppRowHolder(
    val row: NativeAppRow,
) : RecyclerView.ViewHolder(row) {
    var boundItem: AppRowItem? = null
    var rebinding: Boolean = false
}

private const val PAYLOAD_ROW_STATE = "row_state"

private val APP_ROW_DIFF = object : DiffUtil.ItemCallback<AppRowItem>() {
    override fun areItemsTheSame(oldItem: AppRowItem, newItem: AppRowItem): Boolean =
        oldItem.app.stableId == newItem.app.stableId

    override fun areContentsTheSame(oldItem: AppRowItem, newItem: AppRowItem): Boolean =
        oldItem == newItem

    override fun getChangePayload(oldItem: AppRowItem, newItem: AppRowItem): Any? =
        if (oldItem.app.packageName == newItem.app.packageName && oldItem.app.appName == newItem.app.appName) {
            PAYLOAD_ROW_STATE
        } else {
            null
        }
}

fun NativePageUi.appList(
    checkedKey: PreferenceKey<Set<String>>? = null,
    durationEditing: Boolean = false,
    colorBrowsing: Boolean = false,
    extra: (() -> View)? = null,
): View {
    val configKey = when {
        durationEditing -> Preferences.AppList.MIN_DURATION_CONFIG_MAP
        colorBrowsing && activity.isDark() -> Preferences.AppList.INDIVIDUAL_BG_COLOR_APP_MAP_DARK
        colorBrowsing -> Preferences.AppList.INDIVIDUAL_BG_COLOR_APP_MAP
        else -> null
    }
    fun currentConfig() = configKey?.let { repo.get(it).toMap().toMap() } ?: emptyMap()
    fun currentChecked() = checkedKey?.let { repo.get(it) } ?: currentConfig().keys
    val draft = NativeAppDraft(currentChecked(), currentConfig())
    restored?.getBundle("draft")?.let { saved ->
        fun entries(key: String) = saved.getStringArrayList(key)?.toSet().orEmpty()
        draft.restore(
            NativeAppDraftSnapshot(
                entries("savedChecked"),
                entries("savedConfig").toMap(),
                entries("checked"),
                entries("config").toMap(),
            )
        )
    }
    var apps = emptyList<InstalledApp>()
    var query = restored?.getString("query").orEmpty()
    var filterJob: Job? = null
    val notSetLabel = if (durationEditing) string(R.string.not_set_min_duration) else ""

    // Fixed header (search, tools, options, hint) on an 8dp rhythm above the list; the list scrolls in its own viewport.
    val root = column().apply { setPadding(dp(16), dp(8), dp(16), 0) }
    fun LinearLayout.addBlock(view: View, height: Int = -2) =
        addView(view, LinearLayout.LayoutParams(-1, height).apply { if (isNotEmpty()) topMargin = dp(8) })

    val search = engineEditText(EditText(activity).apply {
        id = R.id.native_search
        hint = string(R.string.search_hint)
        isSingleLine = true
        textSize = 15f
        setTextColor(palette.textPrimary)
        setHintTextColor(palette.textSecondary)
        setText(query)
        setPadding(dp(16), 0, dp(16), 0)
    })

    lateinit var adapter: UiListAdapter<AppRowItem, AppRowHolder>
    fun filter() {
        filterJob?.cancel()
        val selection = draft.checked.toSet()
        val configSnapshot = draft.config.toMap()
        val configured = configSnapshot.keys
        val all = apps
        val text = query
        filterJob = activity.uiScope.launch {
            delay(if (text.isBlank()) 40 else 250)
            val rows = withContext(Dispatchers.Default) {
                val collator = Collator.getInstance(Locale.getDefault())
                all.filter {
                    text.isBlank() ||
                        it.appName.contains(text, true) ||
                        it.packageName.contains(text, true) ||
                        it.pinyin.contains(text, true)
                }.sortedWith(
                    if (colorBrowsing) {
                        compareBy(collator) { it.appName }
                    } else {
                        compareByDescending<InstalledApp> { it.packageName in selection }
                            .thenByDescending { durationEditing && it.packageName in configured }
                            .thenBy(collator) { it.appName }
                    }
                ).map { entry ->
                    val valueText = when {
                        durationEditing -> configSnapshot[entry.packageName] ?: notSetLabel
                        colorBrowsing -> configSnapshot[entry.packageName].orEmpty()
                        else -> ""
                    }
                    AppRowItem(
                        app = entry,
                        checked = entry.packageName in selection,
                        valueText = valueText,
                    )
                }
            }
            adapter.submitList(rows)
        }
    }

    if (!colorBrowsing) {
        // Search and the selection menu share one line; Save gets a full-width row of its own below.
        val top = LinearLayout(activity).apply {
            gravity = android.view.Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        top.addView(search, LinearLayout.LayoutParams(0, dp(INPUT_HEIGHT_DP), 1f))
        lateinit var menuButton: Button
        menuButton = button("⋯") {
            dialog(string(R.string.select_system_apps), anchor = menuButton) { dialog, container ->
                dialogActions(
                    container,
                    button(string(R.string.select_system_apps)) {
                        activity.modals.dismiss(dialog, container) {
                            if (requireModule()) {
                                draft.checked.addAll(apps.filter { it.isSystemApp }.map { it.packageName })
                                filter()
                            }
                        }
                    },
                    button(string(R.string.clear_selected_apps)) {
                        activity.modals.dismiss(dialog, container) {
                            if (requireModule()) {
                                draft.checked.clear()
                                filter()
                            }
                        }
                    },
                    stacked = true,
                )
            }
        }.apply {
            contentDescription = string(R.string.select_system_apps)
            setPadding(0, 0, 0, 0)
        }
        top.addView(
            menuButton,
            LinearLayout.LayoutParams(dp(INPUT_HEIGHT_DP), dp(INPUT_HEIGHT_DP)).apply { marginStart = dp(8) },
        )
        root.addBlock(top)
        root.addBlock(
            button(string(R.string.save), filled = true) {
                val saved = checkedKey == null || write(checkedKey, draft.checked.toSet())
                val configSaved = configKey == null || write(configKey, draft.config.toMutableMap().toSet())
                if (saved && configSaved) {
                    draft.markSaved()
                    activity.toast(R.string.save_successful)
                }
            }.apply { id = R.id.native_save },
            dp(BUTTON_HEIGHT_DP),
        )
    } else {
        root.addBlock(search, dp(INPUT_HEIGHT_DP))
    }

    if (extra != null) root.addBlock(extra())
    if (durationEditing) root.addBlock(action(string(R.string.set_default_min_duration), moduleRequired = false) { row ->
        numberDialog(
            row.titleView.text.toString(),
            string(R.string.set_min_duration_unit),
            repo.get(Preferences.Display.MIN_DURATION),
            anchor = row,
        ) { value ->
            if (value != null) {
                write(Preferences.Display.MIN_DURATION, value)
                refresh()
            }
        }
    })
    root.addBlock(
        text(
            string(
                if (durationEditing) R.string.min_duration_sub_setting_hint
                else if (colorBrowsing) R.string.custom_bg_color_sub_setting_hint
                else R.string.save_hint
            ),
            13f,
            secondary = true,
        ).apply {
            setPaddingRelative(dp(8), 0, dp(8), 0)
            setLineSpacing(dp(2).toFloat(), 1f)
        },
    )
    val loading = text(string(R.string.loading), 14f, secondary = true).apply {
        setPaddingRelative(dp(8), dp(8), dp(8), 0)
    }
    root.addView(loading)

    val layoutManager = LinearLayoutManager(activity)
    val itemSpacing = dp(ROW_GAP_DP)
    val list = RecyclerView(activity).apply {
        id = R.id.native_list
        this.layoutManager = layoutManager
        itemAnimator = null
        clipToPadding = false
        setPadding(0, dp(12), 0, dp(24))
        addItemDecoration(object : RecyclerView.ItemDecoration() {
            override fun getItemOffsets(
                outRect: Rect,
                view: View,
                parent: RecyclerView,
                state: RecyclerView.State,
            ) {
                val position = parent.getChildAdapterPosition(view)
                val count = parent.adapter?.itemCount ?: 0
                outRect.bottom = if (position != RecyclerView.NO_POSITION && position < count - 1) {
                    itemSpacing
                } else {
                    0
                }
            }
        })
        // The engine re-places glass rows while they scroll, as it does for page scrollers.
        addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (!isReleased) lumen.notifyScrollPositionChanged(recyclerView)
            }
        })
    }

    adapter = object : UiListAdapter<AppRowItem, AppRowHolder>(
        background = Dispatchers.Default.asExecutor(),
        stableId = { it.app.stableId },
        itemCallback = APP_ROW_DIFF,
        onDiffFailure = { error -> Log.w("AppListPage", "Failed to diff app list", error) },
    ) {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): AppRowHolder {
            val row = NativeAppRow(this@appList, colorBrowsing).apply {
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
            }
            val holder = AppRowHolder(row)
            row.toggle.setOnCheckedChangeListener { _, checked ->
                if (holder.rebinding) return@setOnCheckedChangeListener
                val bound = holder.boundItem ?: return@setOnCheckedChangeListener
                if (requireModule()) {
                    draft.setChecked(bound.app.packageName, checked)
                    filter()
                } else {
                    holder.rebinding = true
                    row.toggle.isChecked = bound.app.packageName in draft.checked
                    holder.rebinding = false
                }
            }
            row.setOnClickListener {
                val bound = holder.boundItem ?: return@setOnClickListener
                if (requireModule()) when {
                    colorBrowsing -> activity.navigate(
                        Route.ColorPicker(bound.app.packageName),
                        row,
                        row.titleView,
                    )
                    durationEditing -> numberDialog(
                        bound.app.appName,
                        string(R.string.set_min_duration_unit),
                        draft.config[bound.app.packageName]?.toIntOrNull(),
                        anchor = row,
                    ) { value ->
                        draft.setConfig(bound.app.packageName, value?.toString())
                        filter()
                    }
                    else -> row.toggle.toggle()
                }
            }
            return holder
        }

        override fun onRebind(holder: AppRowHolder) {
            cancelPendingIconTicket(holder.row.icon)
        }

        override fun bindFull(holder: AppRowHolder, item: AppRowItem) {
            holder.boundItem = item
            val row = holder.row
            row.titleView.text = item.app.appName
            row.summaryView.text = item.app.packageName
            row.summaryView.visibility = View.VISIBLE
            bindState(holder, item)
            activity.bindAppIcon(row.icon, item.app.packageName, bindingToken(holder))
        }

        override fun bindPartial(holder: AppRowHolder, item: AppRowItem, payloads: List<Any>) {
            holder.boundItem = item
            bindState(holder, item)
        }

        private fun bindState(holder: AppRowHolder, item: AppRowItem) {
            val row = holder.row
            row.valueView.text = item.valueText
            holder.rebinding = true
            row.toggle.isChecked = item.checked
            holder.rebinding = false
        }
    }

    val restorePos = restored?.getInt("listPosition") ?: 0
    val restoreOffset = restored?.getInt("listOffset") ?: 0
    var scrollRestored = restorePos == 0 && restoreOffset == 0
    val observer = object : RecyclerView.AdapterDataObserver() {
        override fun onItemRangeInserted(positionStart: Int, itemCount: Int) {
            if (!scrollRestored && adapter.itemCount > 0) {
                scrollRestored = true
                layoutManager.scrollToPositionWithOffset(restorePos, restoreOffset)
            }
        }
    }
    adapter.registerAdapterDataObserver(observer)
    list.adapter = adapter

    onDispose {
        filterJob?.cancel()
        runCatching { adapter.unregisterAdapterDataObserver(observer) }
        list.adapter = null
        adapter.close()
    }

    root.addView(
        NativeContentViewport(activity).apply {
            addView(list, FrameLayout.LayoutParams(-1, -1))
        },
        LinearLayout.LayoutParams(-1, 0, 1f),
    )
    search.addTextChangedListener(object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
            query = s?.toString().orEmpty()
            filter()
        }
        override fun afterTextChanged(s: Editable?) = Unit
    })
    if (!colorBrowsing) {
        stageChanges(
            { draft.isDirty },
            { draft.discard(); filter() },
            { draft.reload(currentChecked(), currentConfig()); filter() },
        )
    }
    bind {
        if (colorBrowsing) {
            draft.reload(currentChecked(), currentConfig())
            filter()
        } else if (apps.isNotEmpty()) {
            filter()
        }
    }
    addStateWriter { result ->
        val snapshot = draft.snapshot()
        result.putString("query", query)
        result.putBundle("draft", Bundle().apply {
            putStringArrayList("savedChecked", ArrayList(snapshot.savedChecked))
            putStringArrayList("savedConfig", ArrayList(snapshot.savedConfig.toMutableMap().toSet()))
            putStringArrayList("checked", ArrayList(snapshot.checked))
            putStringArrayList("config", ArrayList(snapshot.config.toMutableMap().toSet()))
        })
        val firstPos = layoutManager.findFirstVisibleItemPosition()
        val firstView = if (firstPos != RecyclerView.NO_POSITION) layoutManager.findViewByPosition(firstPos) else null
        val firstOffset = if (firstView != null) layoutManager.getDecoratedTop(firstView) - list.paddingTop else 0
        result.putInt("listPosition", if (firstPos == RecyclerView.NO_POSITION) 0 else firstPos)
        result.putInt("listOffset", firstOffset)
    }
    activity.uiScope.launch {
        apps = loadInstalledApps(activity)
        loading.visibility = View.GONE
        filter()
    }
    return root
}

@SuppressLint("ViewConstructor")
private class NativeAppRow(ui: NativePageUi, colorBrowsing: Boolean) : NativeRow(ui.activity, "", "") {
    val icon = ImageView(ui.activity)
    val toggle = ui.engineCheckBox(CheckBox(ui.activity))

    init {
        background = ui.lumen.cardBackground(ui.palette.surfaceVariant, 16f)
        foreground = ui.activity.meguviz.own(CoverableRippleDrawable.rounded(ui.palette, ui.dp(16).toFloat()))
        clipChildren = false
        clipToPadding = false
        // Denser than a settings row: the icon carries the row, so 12dp vertical padding is enough.
        setPaddingRelative(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(12))
        minimumHeight = ui.dp(68)
        titleView.textSize = 15f
        titleView.maxLines = 1
        titleView.ellipsize = android.text.TextUtils.TruncateAt.END
        summaryView.textSize = 12f
        summaryView.maxLines = 1
        summaryView.ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
        addView(icon, 0, LayoutParams(ui.dp(42), ui.dp(42)).apply { marginEnd = ui.dp(14) })
        if (colorBrowsing) {
            toggle.visibility = View.GONE
        } else {
            tag = ElasticInteractionController.EXCLUDED_TAG
        }
        addView(toggle, LayoutParams(-2, -2).apply { marginStart = ui.dp(4) })
    }
}

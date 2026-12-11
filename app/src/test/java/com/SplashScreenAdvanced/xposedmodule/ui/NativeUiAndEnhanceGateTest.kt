package com.SplashScreenAdvanced.xposedmodule.ui

import androidx.recyclerview.widget.RecyclerView
import com.SplashScreenAdvanced.xposedmodule.ui.component.InstalledApp
import com.SplashScreenAdvanced.xposedmodule.ui.component.computeAppStableId
import com.SplashScreenAdvanced.xposedmodule.ui.nativeview.NativeAppDraft
import com.SplashScreenAdvanced.xposedmodule.ui.nativeview.TabGatedWork
import com.SplashScreenAdvanced.xposedmodule.ui.settings.SettingsSearch
import com.SplashScreenAdvanced.xposedmodule.ui.settings.SettingsSearchItem
import com.SplashScreenAdvanced.xposedmodule.ui.settings.SettingsSection
import com.SplashScreenAdvanced.xposedmodule.ui.settings.SettingsTab
import com.SplashScreenAdvanced.xposedmodule.utils.enhance.Resampler
import com.lumen.coacervation.engine.interaction.ElasticGroupNode
import com.lumen.coacervation.engine.interaction.ElasticMotionGroupPolicy
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeUiAndEnhanceGateTest {

    // ---------- NativeAppDraft ----------

    @Test
    fun selectionAndDurationRemainStagedUntilSave() {
        val draft = NativeAppDraft(setOf("com.a"), mapOf("com.a" to "250"))
        draft.setChecked("com.b", true)
        draft.setConfig("com.b", "600")
        assertTrue(draft.isDirty)
        assertEquals(setOf("com.a"), draft.snapshot().savedChecked)
        assertEquals(mapOf("com.a" to "250"), draft.snapshot().savedConfig)
        draft.markSaved()
        assertFalse(draft.isDirty)
        draft.setConfig("com.b", null)
        assertTrue(draft.isDirty)
    }

    @Test
    fun recreationSnapshotsAndReloadMaintainDraftConsistency() {
        val draft = NativeAppDraft(setOf("com.app_with_underscore"), mapOf("com.app_with_underscore" to "20"))
        draft.setChecked("com.new", true)
        draft.setConfig("com.app_with_underscore", "0")
        val recreated = NativeAppDraft(emptySet())
        recreated.restore(draft.snapshot())
        assertTrue(recreated.isDirty)
        assertEquals(draft.checked, recreated.checked)
        assertEquals(draft.config, recreated.config)
        recreated.discard()
        assertEquals(setOf("com.app_with_underscore"), recreated.checked)
        assertEquals(mapOf("com.app_with_underscore" to "20"), recreated.config)
        assertFalse(recreated.isDirty)

        val immutableCheck = NativeAppDraft(setOf("com.a", "com.b"), mapOf("com.a" to "1", "com.b" to "2"))
        val snapshot = immutableCheck.snapshot()
        immutableCheck.checked.clear()
        immutableCheck.config.clear()
        assertEquals(setOf("com.a", "com.b"), snapshot.checked)
        immutableCheck.restore(snapshot)
        immutableCheck.setConfig("com.a", "9")
        assertEquals("1", snapshot.config["com.a"])

        immutableCheck.reload(setOf("com.remote"), mapOf("com.remote" to "0"))
        assertFalse(immutableCheck.isDirty)
        assertEquals(setOf("com.remote"), immutableCheck.checked)
        assertEquals(mapOf("com.remote" to "0"), immutableCheck.config)
    }

    // ---------- InstalledApp Stable IDs ----------

    @Test
    fun stableIdsAreDeterministicUniqueAndNeverNoId() {
        val packages = (1..200).map { "com.example.pkg$it.sub${it * 7}" }
        val apps = packages.map { pkg ->
            InstalledApp(
                packageName = pkg,
                appName = "App $pkg",
                isSystemApp = false,
                pinyin = "app$pkg",
                stableId = computeAppStableId(pkg),
            )
        }
        val ids = apps.map { it.stableId }.toSet()
        assertEquals(packages.size, ids.size)
        apps.forEach { app ->
            assertNotEquals(RecyclerView.NO_ID, app.stableId)
            assertEquals(app.stableId, computeAppStableId(app.packageName))
        }
    }

    // ---------- Resampler In-Place & Scratch Reuse Equivalence ----------

    @Test
    fun inPlacePremultiplyUnpremultiplyAndReusedScratchMatchUnbufferedOutput() {
        val srcW = 16
        val srcH = 16
        val dstW = 32
        val dstH = 32
        val raw = IntArray(srcW * srcH) { idx ->
            val x = idx % srcW
            val y = idx / srcW
            when {
                x == 0 || y == 0 -> 0x00abcdef
                x < 8 -> (0x80 shl 24) or ((x * 20) shl 16) or ((y * 12) shl 8) or 0x40
                else -> (0xff shl 24) or ((x * 14) shl 16) or ((y * 15) shl 8) or 0xc8
            }
        }

        val unbuffered = Resampler.unpremultiply(
            Resampler.unsharpMask(
                Resampler.upscaleMitchell(
                    Resampler.premultiply(raw.copyOf()),
                    srcW,
                    srcH,
                    dstW,
                    dstH,
                    scratch = null,
                ),
                dstW,
                dstH,
                amount = 0.32f,
                tau = 8,
                scratch = null,
            ),
        )

        val scratch = Resampler.Scratch()
        // Warm up scratch with a larger size first to prove shrinking reuse does not read stale tail elements.
        val large = IntArray(24 * 24) { -0x7f112233 }
        Resampler.unsharpMask(
            Resampler.upscaleMitchell(Resampler.premultiply(large), 24, 24, 48, 48, scratch),
            48,
            48,
            amount = 0.22f,
            tau = 8,
            scratch = scratch,
        )

        val buffered = Resampler.unpremultiply(
            Resampler.unsharpMask(
                Resampler.upscaleMitchell(
                    Resampler.premultiply(raw.copyOf()),
                    srcW,
                    srcH,
                    dstW,
                    dstH,
                    scratch = scratch,
                ),
                dstW,
                dstH,
                amount = 0.32f,
                tau = 8,
                scratch = scratch,
            ),
        )

        assertArrayEquals(unbuffered, buffered)
        assertEquals(0, buffered[0]) // fully transparent corners stay clean black 0 after premultiply
    }

    // ---------- Group Elasticity (1.1.0 Section Card Promotion) ----------

    @Test
    fun groupedRowsPromoteLongPressElasticityToGroupCard() {
        val row = ElasticGroupNode(hasSurface = false, fillsWindow = false, containerOnly = false, childCount = 2)
        val group = ElasticGroupNode(hasSurface = true, fillsWindow = false, containerOnly = false, childCount = 4)
        val page = ElasticGroupNode(hasSurface = false, fillsWindow = true, containerOnly = false, childCount = 8)
        assertEquals(1, ElasticMotionGroupPolicy.promotionDepth(listOf(row, group, page)))

        val content = ElasticGroupNode(hasSurface = false, fillsWindow = false, containerOnly = false, childCount = 2)
        val accordion = ElasticGroupNode(hasSurface = false, fillsWindow = false, containerOnly = false, childCount = 2)
        assertEquals(3, ElasticMotionGroupPolicy.promotionDepth(listOf(row, content, accordion, group, page)))

        val card = ElasticGroupNode(hasSurface = true, fillsWindow = false, containerOnly = false, childCount = 2)
        val column = ElasticGroupNode(hasSurface = false, fillsWindow = false, containerOnly = false, childCount = 6)
        assertEquals(0, ElasticMotionGroupPolicy.promotionDepth(listOf(card, column, page)))
    }

    // ---------- TabGatedWork (1.1.0 Dock Background Work Gating) ----------

    private class WorkProbe {
        val running = AtomicInteger()
        val starts = AtomicInteger()
        val cancels = AtomicInteger()

        suspend fun body() {
            starts.incrementAndGet()
            running.incrementAndGet()
            try {
                while (true) delay(5)
            } catch (cancelled: CancellationException) {
                cancels.incrementAndGet()
                throw cancelled
            } finally {
                running.decrementAndGet()
            }
        }
    }

    private suspend fun awaitGateCondition(what: String, condition: () -> Boolean) = withTimeout(2_000) {
        while (!condition()) delay(2)
    }.also { assertTrue(what, condition()) }

    private fun runGate(gate: TabGatedWork, block: suspend () -> Unit) = runBlocking(Dispatchers.Default) {
        val job = launch(start = CoroutineStart.UNDISPATCHED) { gate.run() }
        try {
            block()
        } finally {
            job.cancel()
        }
    }

    @Test
    fun tabGatedWorkRunsOnlyForShownTabOrStandaloneAndPicksUpLateRegistrations() {
        val hiddenGate = TabGatedWork()
        val hiddenProbe = WorkProbe()
        hiddenGate.add(SettingsTab.Icon, hiddenProbe::body)
        hiddenGate.shownTab.value = SettingsTab.Home
        runGate(hiddenGate) {
            delay(60)
            assertEquals(0, hiddenProbe.starts.get())
            hiddenGate.shownTab.value = SettingsTab.Icon
            awaitGateCondition("started on its tab") { hiddenProbe.running.get() == 1 }
            hiddenGate.shownTab.value = SettingsTab.Display
            awaitGateCondition("cancelled when paged away") { hiddenProbe.running.get() == 0 }
            assertEquals(1, hiddenProbe.cancels.get())
            hiddenGate.shownTab.value = SettingsTab.Icon
            awaitGateCondition("resumed on return") { hiddenProbe.running.get() == 1 }
            assertEquals(2, hiddenProbe.starts.get())
            // Registering another tab's work ahead of visit must not restart the running tab.
            hiddenGate.add(SettingsTab.Module, WorkProbe()::body)
            delay(60)
            assertEquals(2, hiddenProbe.starts.get())
            assertEquals(1, hiddenProbe.cancels.get())
            hiddenGate.clear()
            awaitGateCondition("stopped after clear") { hiddenProbe.running.get() == 0 }
        }

        val standalone = TabGatedWork()
        val icon = WorkProbe()
        val module = WorkProbe()
        standalone.add(SettingsTab.Icon, icon::body)
        standalone.add(SettingsTab.Module, module::body)
        runGate(standalone) {
            awaitGateCondition("both running with no shown tab") { icon.running.get() == 1 && module.running.get() == 1 }
        }

        val lateGate = TabGatedWork()
        val late = WorkProbe()
        lateGate.shownTab.value = SettingsTab.Icon
        runGate(lateGate) {
            delay(30)
            lateGate.add(SettingsTab.Icon, late::body)
            awaitGateCondition("late registration starts on shown tab") { late.running.get() == 1 }
        }
    }

    // ---------- SettingsCatalog & SettingsSearch (1.1.0 Dock Structure) ----------

    @Test
    fun settingsCatalogFitsDockSlotsAndKeepsSectionOrderDistinct() {
        assertTrue(SettingsTab.entries.size in 2..SettingsTab.MAX_TABS)
        assertEquals(SettingsTab.Home, SettingsTab.entries.first())
        val labels = SettingsTab.entries.map { it.labelRes }
        assertEquals(labels.distinct(), labels)

        SettingsTab.entries.forEach { tab ->
            val sections = SettingsSection.of(tab)
            assertTrue("$tab has no section", sections.isNotEmpty())
            val titles = sections.map { it.titleRes }
            assertEquals("$tab repeats a section title", titles.distinct(), titles)
        }
        val pages = SettingsSection.entries.map { it.tab.ordinal }
        assertEquals("sections must follow dock order", pages.sorted(), pages)
    }

    @Test
    fun settingsSearchRanksPrefixSubstringPlaceRespectsOrderAndCaps() {
        fun item(key: Int, title: String, section: String = "Section", tab: String = "Tab", order: Int = key) =
            SettingsSearchItem(key, title, section, tab, order)

        assertTrue(SettingsSearch.rank("", listOf(item(1, "Shrink icon"))).isEmpty())
        assertTrue(SettingsSearch.rank("   ", listOf(item(1, "Shrink icon"))).isEmpty())

        val ranked = SettingsSearch.rank(
            "icon",
            listOf(
                item(1, "Draw icon round corners"),
                item(2, "Icon pack"),
                item(3, "Quality", section = "Icon quality"),
                item(4, "Shrink icon"),
            ),
        )
        assertEquals(listOf(2, 1, 4, 3), ranked.map { it.key })

        assertEquals(
            listOf(1, 2),
            SettingsSearch.rank(
                "icon",
                listOf(
                    item(1, "Draw round corners", tab = "Icon"),
                    item(2, "Replace source", tab = "Icon"),
                    item(3, "Minimum duration", tab = "Display"),
                ),
            ).map { it.key },
        )

        assertEquals(listOf(1), SettingsSearch.rank("  LAUNCHER ", listOf(item(1, "Hide launcher icon"))).map { it.key })
        assertEquals(
            listOf(6, 7, 5),
            SettingsSearch.rank("log", listOf(item(5, "b log", order = 30), item(6, "a log", order = 10), item(7, "c log", order = 20)))
                .map { it.key },
        )
        assertEquals(SettingsSearch.LIMIT, SettingsSearch.rank("row", (1..SettingsSearch.LIMIT + 10).map { item(it, "Row $it") }).size)

        val home = SettingsSearch.order(SettingsSection.Scope, 999)
        val icon = SettingsSearch.order(SettingsSection.IconShape, 40)
        val iconLater = SettingsSearch.order(SettingsSection.IconSource, 0)
        val background = SettingsSearch.order(SettingsSection.BackgroundColor, 0)
        assertTrue(home < icon && icon < iconLater && iconLater < background)
    }

    @Test
    fun lumen165AndFamilyStandardsRemainWired() {
        val appDir = listOf(File("app"), File(".")).first {
            File(it, "src/main/AndroidManifest.xml").isFile
        }
        val tomlFile = listOf(
            File(appDir, "gradle/libs.versions.toml"),
            File(appDir.canonicalFile.parentFile, "gradle/libs.versions.toml"),
        ).first { it.isFile }
        val pkgDir = File(appDir, "src/main/java/com/SplashScreenAdvanced/xposedmodule")

        val toml = tomlFile.readText()
        assertTrue(toml.contains("""lumen = "1.6.5""""))

        val engineControls = File(pkgDir, "ui/nativeview/EngineControls.kt").readText()
        assertTrue(engineControls.contains("LumenSliderShape.CAPSULE"))

        val activity = File(pkgDir, "ui/nativeview/NativeSettingsActivity.kt").readText()
        assertTrue(activity.contains("ElasticTravelPolicy.PARENT_BOUNDS"))
        assertTrue(activity.contains("notifySurfaceTransformChanged"))

        val nativePageUi = File(pkgDir, "ui/nativeview/NativePageUi.kt").readText()
        assertTrue(nativePageUi.contains("recoil = true"))
        assertTrue(nativePageUi.contains("CoverableRippleDrawable.rounded"))

        val colorPicker = File(pkgDir, "ui/component/ColorPickerPage.kt").readText()
        assertTrue(colorPicker.contains("LumenSegmentScrubBar"))
        assertTrue(colorPicker.contains("COOPERATIVE_TAG"))
        assertTrue(colorPicker.contains("registerDetailScroll(scroll, managePadding = false)"))

        val bridge = File(pkgDir, "ui/meguviz/MeguvizFamilyBridge.kt").readText()
        assertTrue(bridge.contains("UiPrewarmer"))
        assertTrue(bridge.contains("ShapeSpec.ellipse"))

        val appIcon = File(pkgDir, "ui/component/AppIcon.kt").readText()
        assertTrue(appIcon.contains("MainThreadPoster"))
        assertTrue(appIcon.contains("BitmapWeigher.INSTANCE"))

        val commonUtils = File(pkgDir, "utils/CommonUtils.kt").readText()
        assertTrue(commonUtils.contains("isUiInNightMode"))

        val hostDexLookup = File(pkgDir, "hook/utils/HostDexLookup.kt").readText()
        assertTrue(hostDexLookup.contains("DexRefHookBridge.queryAndBindBatch"))

        val hookManager = File(pkgDir, "hook/base/HookManager.kt").readText()
        assertTrue(hookManager.contains("ParameterAccess.READ_ARGS_VIEW"))
        assertTrue(hookManager.contains("ParameterAccess.MUTABLE_ARGS"))
    }
}

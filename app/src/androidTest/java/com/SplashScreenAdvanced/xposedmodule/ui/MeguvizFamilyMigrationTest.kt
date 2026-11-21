package com.SplashScreenAdvanced.xposedmodule.ui

import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiSelector
import com.SplashScreenAdvanced.xposedmodule.R
import com.SplashScreenAdvanced.xposedmodule.SplashScreenAdvancedApp
import com.SplashScreenAdvanced.xposedmodule.data.Route
import com.SplashScreenAdvanced.xposedmodule.data.preference.Preferences
import com.SplashScreenAdvanced.xposedmodule.fairmemory.FairMemorySessionStore
import com.SplashScreenAdvanced.xposedmodule.ui.nativeview.BasicActivity
import com.SplashScreenAdvanced.xposedmodule.ui.nativeview.CustomScopeActivity
import com.SplashScreenAdvanced.xposedmodule.ui.nativeview.DisplayActivity
import com.SplashScreenAdvanced.xposedmodule.ui.nativeview.NativeRow
import com.SplashScreenAdvanced.xposedmodule.ui.nativeview.NativeSettingsActivity
import com.SplashScreenAdvanced.xposedmodule.ui.nativeview.activityForRoute
import com.lumen.coacervation.engine.background.LiquidBackgroundImportResult
import com.lumen.coacervation.engine.background.LiquidBackgroundMode
import com.lumen.coacervation.engine.background.LiquidBackgroundStore
import io.github.jichuo1.meguviz.ui.recycler.UiListAdapter
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MeguvizFamilyMigrationTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val device = UiDevice.getInstance(instrumentation)

    @Before fun prepare() { NativeTestSupport.prepare() }

    @Test fun dockSelectionBackAndRecreationShareHomeState() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity {
                assertTrue(it.meguviz.isActive)
                assertNotNull(it.findViewById(R.id.native_bottom_navigation))
            }
            val iconTitle = instrumentation.targetContext.getString(R.string.icon_settings)
            device.waitForIdle()
            SystemClock.sleep(1200)
            val item = device.findObject(UiSelector().description(iconTitle))
            assertTrue("Dock item missing", item.waitForExists(5000))
            item.click()
            awaitTitle(scenario, iconTitle)
            scenario.recreate()
            scenario.onActivity { assertTrue(it.meguviz.isActive) }
            awaitTitle(scenario, iconTitle)
            device.pressBack()
            awaitTitle(scenario, instrumentation.targetContext.getString(R.string.app_name))
        }
    }

    private fun awaitTitle(scenario: ActivityScenario<MainActivity>, expected: String) {
        val deadline = SystemClock.uptimeMillis() + 5000
        var actual = ""
        while (actual != expected && SystemClock.uptimeMillis() < deadline) {
            scenario.onActivity { actual = it.findViewById<TextView>(R.id.native_title).text.toString() }
            if (actual != expected) SystemClock.sleep(50)
        }
        assertEquals(expected, actual)
    }

    @Test fun customBackgroundImportsPrivatelyAndRestores() {
        val context = instrumentation.targetContext
        val source = File(context.cacheDir, "meguviz-background-test.png")
        val bitmap = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.CYAN) }
        source.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        try {
            val imported = LiquidBackgroundStore.importFromUri(context, Uri.fromFile(source))
            assertTrue(imported is LiquidBackgroundImportResult.Success)
            val state = LiquidBackgroundStore.read(context)
            assertEquals(LiquidBackgroundMode.CUSTOM, state.config.mode)
            assertTrue(state.assetPresent)
            assertTrue(LiquidBackgroundStore.restoreAutomatic(context))
            assertEquals(LiquidBackgroundMode.AUTOMATIC, LiquidBackgroundStore.read(context).config.mode)
        } finally {
            source.delete()
            LiquidBackgroundStore.restoreAutomatic(context)
        }
    }

    @Test fun toolbarSearchRevealsARealSettingOnItsDockPage() {
        val context = instrumentation.targetContext
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val search = device.findObject(UiSelector().description(context.getString(R.string.settings_search)))
            assertTrue(search.waitForExists(3000))
            search.click()
            val input = device.findObject(UiSelector().resourceId("${context.packageName}:id/native_settings_search"))
            assertTrue(input.waitForExists(3000))
            input.setText(context.getString(R.string.min_duration))
            val result = device.findObject(
                UiSelector().resourceId("${context.packageName}:id/native_settings_search_results")
                    .childSelector(UiSelector().text(context.getString(R.string.min_duration)))
            )
            assertTrue(result.waitForExists(3000))
            result.click()
            val expected = context.getString(R.string.display_settings)
            val deadline = SystemClock.uptimeMillis() + 5000
            var actual = ""
            while (actual != expected && SystemClock.uptimeMillis() < deadline) {
                scenario.onActivity { actual = it.findViewById<TextView>(R.id.native_title).text.toString() }
                if (actual != expected) SystemClock.sleep(50)
            }
            assertEquals(expected, actual)
            assertTrue(device.findObject(UiSelector().text(context.getString(R.string.min_duration))).waitForExists(3000))
        }
    }

    @Test fun primaryRoutePagesRenderAndRecreateOnTheirOwn() {
        val routes = listOf(Route.Basic, Route.Scope, Route.Icon, Route.Bottom, Route.Background, Route.Display, Route.About)
        routes.forEach { route ->
            val intent = Intent(instrumentation.targetContext, activityForRoute(route))
            ActivityScenario.launch<NativeSettingsActivity>(intent).use { scenario ->
                SystemClock.sleep(600)
                scenario.onActivity {
                    assertEquals(route, it.pageRoute)
                    assertTrue(it.lumen.isPrepared)
                    assertTrue(it.meguviz.isActive)
                }
                scenario.recreate()
                SystemClock.sleep(450)
                scenario.onActivity {
                    assertEquals(route, it.pageRoute)
                    assertTrue(it.lumen.isPrepared)
                    assertTrue(it.meguviz.isActive)
                }
            }
        }
    }

    @Test fun dockRowOpensDetailPageAndReturnsToMain() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val context = instrumentation.targetContext
            val dockItem = device.findObject(UiSelector().description(context.getString(R.string.display_settings)))
            assertTrue(dockItem.waitForExists(5000))
            dockItem.click()
            SystemClock.sleep(1200)
            scenario.onActivity { activity ->
                val row = descendants(activity.window.decorView).filterIsInstance<NativeRow>()
                    .first { it.titleView.text.toString() == context.getString(R.string.min_duration) }
                activity.navigate(Route.MinDuration, row, row.titleView)
            }
            NativeTestSupport.awaitRoute(Route.MinDuration)
            assertTrue(NativeTestSupport.resumedActivity().lumen.isPrepared)
            device.pressBack()
            NativeTestSupport.awaitRoute(Route.Main)
        }
    }

    @Test fun dependentRowsExpandAndCollapseWithTheEngineAccordion() {
        val context = instrumentation.targetContext
        val repo = SplashScreenAdvancedApp.container(context).preferencesRepository
        fun setForceShow(on: Boolean) = instrumentation.runOnMainSync {
            repo.update(Preferences.Display.FORCE_SHOW_SPLASH_SCREEN, on)
        }
        setForceShow(false)
        ActivityScenario.launch(DisplayActivity::class.java).use { scenario ->
            SystemClock.sleep(900)
            fun listRowShown(): Boolean {
                var shown = false
                scenario.onActivity { activity ->
                    shown = descendants(activity.window.decorView).filterIsInstance<NativeRow>().any {
                        it.titleView.text.toString() == context.getString(R.string.force_show_splash_screen_list) &&
                            it.isShown &&
                            it.height > 0
                    }
                }
                return shown
            }
            assertFalse("Dependent row visible while its switch is off", listRowShown())
            setForceShow(true)
            val deadline = SystemClock.uptimeMillis() + 4000
            while (!listRowShown() && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(50)
            assertTrue("Dependent row did not expand", listRowShown())
            setForceShow(false)
            val collapseDeadline = SystemClock.uptimeMillis() + 4000
            while (listRowShown() && SystemClock.uptimeMillis() < collapseDeadline) SystemClock.sleep(50)
            assertFalse("Dependent row did not collapse", listRowShown())
        }
    }

    @Test fun materialDialogRecreatesTheSameNativePage() {
        ActivityScenario.launch(BasicActivity::class.java).use {
            val picker = device.findObject(UiSelector().text("Lumen material"))
            if (!picker.waitForExists(1500)) device.swipe(540, 1500, 540, 600, 14)
            assertTrue(picker.waitForExists(5000))
            picker.click()
            val advanced = device.findObject(UiSelector().text("Advanced glass"))
            assertTrue(advanced.waitForExists(5000))
            advanced.click()
            SystemClock.sleep(1500)
            NativeTestSupport.awaitRoute(Route.Basic)
            val resumed = NativeTestSupport.resumedActivity()
            assertTrue(resumed.lumen.isPrepared)
            assertTrue(resumed.meguviz.isActive)
            assertTrue(device.takeScreenshot(File(instrumentation.targetContext.getExternalFilesDir(null), "native-basic-liquid.png")))
        }
    }

    @Test fun allSecondaryRoutesRenderAndRecreateWithoutCompose() {
        val routes = listOf(
            Route.CustomScope, Route.IgnoreAppIcon, Route.HideIcon, Route.RemoveBranding,
            Route.BackgroundExcept, Route.BgIndividual, Route.MinDuration, Route.ForceSplash,
            Route.ColorPicker(), Route.Developer,
        )
        routes.forEach { route ->
            val intent = Intent(instrumentation.targetContext, activityForRoute(route))
            ActivityScenario.launch<NativeSettingsActivity>(intent).use { scenario ->
                SystemClock.sleep(600)
                scenario.onActivity {
                    assertEquals(route, it.pageRoute)
                    assertTrue(it.lumen.isPrepared)
                    assertTrue(it.meguviz.isActive)
                }
                scenario.recreate()
                SystemClock.sleep(450)
                scenario.onActivity {
                    assertEquals(route, it.pageRoute)
                    assertTrue(it.lumen.isPrepared)
                    assertTrue(it.meguviz.isActive)
                }
            }
        }
    }

    @Test fun applicationSearchQuerySurvivesRecreationUsingUiListAdapter() {
        ActivityScenario.launch(CustomScopeActivity::class.java).use { scenario ->
            SystemClock.sleep(800)
            scenario.onActivity { it.findViewById<EditText>(R.id.native_search).setText("android") }
            awaitList(scenario)
            scenario.recreate()
            awaitList(scenario)
            scenario.onActivity {
                assertEquals("android", it.findViewById<EditText>(R.id.native_search).text.toString())
                val list = it.findViewById<RecyclerView>(R.id.native_list)
                assertTrue(list.adapter is UiListAdapter<*, *>)
                assertTrue((list.adapter?.itemCount ?: 0) > 0)
            }
        }
    }

    private fun awaitList(scenario: ActivityScenario<CustomScopeActivity>) {
        val deadline = SystemClock.uptimeMillis() + 6000
        var count = 0
        while (count == 0 && SystemClock.uptimeMillis() < deadline) {
            scenario.onActivity { count = it.findViewById<RecyclerView>(R.id.native_list).adapter?.itemCount ?: 0 }
            if (count == 0) SystemClock.sleep(30)
        }
        assertTrue("Search result did not finish loading", count > 0)
    }

    @Test fun rotationKeepsTheNativePageAndSession() {
        ActivityScenario.launch(BasicActivity::class.java).use { scenario ->
            SystemClock.sleep(600)
            scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
            SystemClock.sleep(1200)
            scenario.onActivity {
                assertEquals(Route.Basic, it.pageRoute)
                assertTrue(it.lumen.isPrepared)
                assertTrue(it.meguviz.isActive)
            }
            scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }
            SystemClock.sleep(1200)
            scenario.onActivity {
                assertEquals(Route.Basic, it.pageRoute)
                assertTrue(it.lumen.isPrepared)
                assertTrue(it.meguviz.isActive)
            }
        }
    }

    @Test fun fairMemoryTokenRestoresASecondaryNativeActivity() {
        instrumentation.runOnMainSync {
            FairMemorySessionStore.remember(Route.MinDuration)
            FairMemorySessionStore.persistForKill(instrumentation.targetContext)
        }
        ActivityScenario.launch(MainActivity::class.java).use {
            NativeTestSupport.awaitRoute(Route.MinDuration)
            device.pressBack()
            NativeTestSupport.awaitRoute(Route.Main)
        }
    }

    private fun descendants(view: View): List<View> = buildList {
        add(view)
        if (view is ViewGroup) repeat(view.childCount) { addAll(descendants(view.getChildAt(it))) }
    }
}

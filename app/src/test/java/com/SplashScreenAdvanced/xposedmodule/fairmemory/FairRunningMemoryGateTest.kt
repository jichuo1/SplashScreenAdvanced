package com.SplashScreenAdvanced.xposedmodule.fairmemory

import com.SplashScreenAdvanced.xposedmodule.data.Route
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class FairRunningMemoryGateTest {
    @Test
    fun kindPrefersKillOverTrimWhenBothPresent() {
        assertEquals(
            FairMemoryProtocol.Kind.Kill,
            FairMemoryProtocol.kindOf(FairMemoryProtocol.ACTION_KILL, "trim"),
        )
    }

    @Test
    fun kindReadsCommonActionWhenIntentActionMissing() {
        assertEquals(FairMemoryProtocol.Kind.Trim, FairMemoryProtocol.kindOf(null, "TRIM"))
        assertEquals(FairMemoryProtocol.Kind.Kill, FairMemoryProtocol.kindOf("", "Kill"))
        assertEquals(FairMemoryProtocol.Kind.Unknown, FairMemoryProtocol.kindOf(null, null))
    }

    @Test
    fun sessionTokensRoundTripKnownRoutes() {
        val keys = listOf(
            Route.Main,
            Route.Basic,
            Route.Background,
            Route.ColorPicker("com.example.app"),
            Route.ColorPicker(""),
            Route.MinDuration,
        )
        for (key in keys) {
            val restored = parseFairMemoryToken(key.toFairMemoryToken())
            assertEquals(key, restored)
        }
    }

    @Test
    fun restoreBackStackInsertsMainUnderDetailPage() {
        val stack = restoreBackStackFromToken(Route.Icon.toFairMemoryToken())
        assertEquals(listOf(Route.Main, Route.Icon), stack)
        assertEquals(listOf(Route.Main), restoreBackStackFromToken("Main"))
        assertEquals(listOf(Route.Main), restoreBackStackFromToken(null))
        assertEquals(listOf(Route.Main), restoreBackStackFromToken("not-a-route"))
    }

    @Test
    fun resultCodesMatchDocument() {
        assertEquals(0, FairMemoryProtocol.RESULT_OK)
        assertEquals(1, FairMemoryProtocol.RESULT_FAILED)
        assertEquals(1000, FairMemoryProtocol.NOTIFY_PHYSICAL)
        assertEquals(2000, FairMemoryProtocol.NOTIFY_JAVA_HEAP)
        assertTrue(FairMemoryProtocol.ACTION_TRIM.endsWith(".TRIM"))
        assertTrue(FairMemoryProtocol.ACTION_KILL.endsWith(".KILL"))
    }

    @Test
    fun fairMemoryAndNativeMemoryStayStrictlyIsolatedFromHostProcessesAndLegacyDeps() {
        val appDir = resolveAppDir()
        val manifest = File(appDir, "src/main/AndroidManifest.xml").readText()
        assertFalse(
            "AndroidManifest must never register ITGSA broadcasts statically",
            manifest.contains("itgsa.intent.action"),
        )

        val controllerSource = File(
            appDir,
            "src/main/java/com/SplashScreenAdvanced/xposedmodule/fairmemory/FairMemoryController.kt",
        ).readText()
        assertFalse(
            "FLAG_ONEWAY binder calls must never call readException()",
            controllerSource.contains("readException("),
        )

        val hookDir = File(appDir, "src/main/java/com/SplashScreenAdvanced/xposedmodule/hook")
        hookDir.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
            val src = file.readText()
            assertFalse("${file.name} leaked ITGSA broadcast token", src.contains("itgsa.intent.action"))
            assertFalse("${file.name} leaked mgmem JNI into host hook", src.contains("io.github.jichuo1.meguviz.memory"))
        }

        val forbiddenImport = Regex("""^\s*import\s+(org\.koin|com\.highcapable\.betterandroid|org\.luckypray\.dexkit)\b""", RegexOption.MULTILINE)
        listOf(File(appDir, "src/main"), File(appDir, "src/androidTest")).forEach { root ->
            root.walkTopDown().filter { it.isFile && (it.extension == "kt" || it.extension == "java") }.forEach { file ->
                assertFalse(
                    "Legacy import remained in ${file.relativeTo(appDir)}",
                    forbiddenImport.containsMatchIn(file.readText()),
                )
            }
        }
    }

    private fun resolveAppDir(): File = listOf(File("app"), File(".")).first {
        File(it, "src/main/AndroidManifest.xml").isFile
    }
}

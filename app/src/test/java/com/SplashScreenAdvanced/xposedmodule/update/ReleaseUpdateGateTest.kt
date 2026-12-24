package com.SplashScreenAdvanced.xposedmodule.update

import com.SplashScreenAdvanced.xposedmodule.utils.update.GitHubReleaseChecker
import com.SplashScreenAdvanced.xposedmodule.utils.update.GitHubReleaseChecker.ReleaseVersion
import com.SplashScreenAdvanced.xposedmodule.utils.update.GitHubReleaseChecker.UpdateChannel
import com.SplashScreenAdvanced.xposedmodule.utils.update.ReleaseNotesMarkdown
import com.SplashScreenAdvanced.xposedmodule.utils.update.ReleaseNotesMarkdown.Kind
import com.SplashScreenAdvanced.xposedmodule.utils.update.ReleaseNotesMarkdown.Style
import com.SplashScreenAdvanced.xposedmodule.utils.update.ReleaseNotesSourcePolicy
import com.SplashScreenAdvanced.xposedmodule.utils.update.UpdateCheckCoordinator
import com.SplashScreenAdvanced.xposedmodule.utils.update.UpdateCheckManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

class ReleaseUpdateGateTest {

    // ---------- ReleaseNotesMarkdown ----------

    @Test
    fun actualReleaseStructureKeepsDetailsAndDownloadTableWithoutHtmlWrappers() {
        val source = """
            <div align="center">

            ## 🧬 SplashScreenAdvanced v1.0.5

            _✨ 更新说明_

            </div>
            <details>
            <summary>📜 完整提交记录（4）</summary>

            - fix(icon): 修复图标 ([`abc123`](https://github.com/jichuo1/SplashScreenAdvanced/commit/abc123))
            </details>

            | 文件 | 说明 |
            | --- | --- |
            | `module.apk` | SHA-256 `12345` |
        """.trimIndent()
        val blocks = ReleaseNotesMarkdown.parse(source)
        assertEquals(listOf(Kind.HEADING, Kind.PARAGRAPH, Kind.HEADING, Kind.LIST, Kind.TABLE), blocks.map { it.kind })
        assertTrue(blocks[0].centered)
        assertTrue(blocks[1].centered)
        assertFalse(blocks[3].centered)
        assertEquals("📜 完整提交记录（4）", blocks[2].content.text)
        assertEquals("module.apk", blocks.last().rows[1][0].text)
        assertEquals("SHA-256 12345", blocks.last().rows[1][1].text)
        val link = blocks[3].content.ranges.single { it.style == Style.LINK }
        assertEquals("abc123", blocks[3].content.text.substring(link.start, link.end))
        assertTrue(blocks[3].content.ranges.any { it.style == Style.CODE && it.start == link.start && it.end == link.end })
    }

    @Test
    fun nestedEmphasisLinksCodeAndTablesRenderSafely() {
        val value = ReleaseNotesMarkdown.inline("**修复 *图标*** 与 [**下载**](https://example.com/a_(b))")
        assertEquals("修复 图标 与 下载", value.text)
        val link = value.ranges.single { it.style == Style.LINK }
        assertEquals("下载", value.text.substring(link.start, link.end))
        assertEquals("https://example.com/a_(b)", link.destination)
        assertTrue(value.ranges.any { it.style == Style.ITALIC && value.text.substring(it.start, it.end) == "图标" })

        val codeBlocks = ReleaseNotesMarkdown.parse("```kotlin\n**literal**\n\nval x = 1\n```\n\n# 标题")
        assertEquals(Kind.CODE, codeBlocks[0].kind)
        assertEquals("**literal**\n\nval x = 1", codeBlocks[0].content.text)
        assertTrue(codeBlocks[0].content.ranges.isEmpty())
        assertEquals(Kind.HEADING, codeBlocks[1].kind)

        val escaped = ReleaseNotesMarkdown.inline("\\*literal\\* `**code**` package_name_test")
        assertEquals("*literal* **code** package_name_test", escaped.text)
        assertEquals(listOf(Style.CODE), escaped.ranges.map { it.style })

        val safeLinks = ReleaseNotesMarkdown.inline("[bad](javascript:alert(1)) ![图片](https://example.com/a.png) [app](intent://open) [safe](https://example.com/page)")
        assertEquals("bad 图片 app safe", safeLinks.text)
        assertEquals(listOf("https://example.com/page"), safeLinks.ranges.filter { it.style == Style.LINK }.map { it.destination })
        assertNull(ReleaseNotesMarkdown.safeLink("https://user:pass@example.com/"))
        assertNull(ReleaseNotesMarkdown.safeLink("file:///sdcard/a"))

        val table = ReleaseNotesMarkdown.parse("| 文件 | 说明 |\n| :--- | ---: |\n| `a|b` | a\\|b |").single()
        assertEquals(2, table.rows[1].size)
        assertEquals("a|b", table.rows[1][0].text)
        assertEquals("a|b", table.rows[1][1].text)
    }

    @Test
    fun listsQuotesAlertsAndMalformedSyntaxRemainReadable() {
        val blocks = ReleaseNotesMarkdown.parse("- 一级\n  - 二级\n1. 编号\n- [x] 完成\n- [ ] 待办\n\n> 引用\n> 第二行\n\n---")
        assertEquals(listOf(0, 1, 0, 0, 0), blocks.take(5).map { it.level })
        assertEquals(listOf("• 一级", "• 二级", "1. 编号", "☑ 完成", "☐ 待办"), blocks.take(5).map { it.content.text })
        assertEquals("引用\n第二行", blocks[5].content.text)
        assertEquals(Kind.RULE, blocks.last().kind)

        assertTrue(ReleaseNotesMarkdown.parse("\n \n").isEmpty())
        assertEquals("**未闭合 [链接]", ReleaseNotesMarkdown.inline("**未闭合 [链接]").text)
        assertEquals("<script>alert(1)</script>", ReleaseNotesMarkdown.inline("<script>alert(1)</script>").text)
        assertEquals("未闭合代码", ReleaseNotesMarkdown.parse("~~~\n未闭合代码").single().content.text)

        val tip = ReleaseNotesMarkdown.parse("> [!TIP]\n> 覆盖安装后需重启系统界面生效。").single()
        assertEquals(Kind.QUOTE, tip.kind)
        assertEquals("💡 TIP\n覆盖安装后需重启系统界面生效。", tip.content.text)
        assertTrue(tip.content.ranges.any { it.style == Style.BOLD })
    }

    @Test(timeout = 2000)
    fun sourceLimitSizedMarkersAndCodeCannotOverflowOrStallParsing() {
        assertEquals(Kind.RULE, ReleaseNotesMarkdown.parse("-".repeat(32768)).single().kind)
        val code = "`".repeat(32768)
        assertEquals(code, ReleaseNotesMarkdown.inline(code).text)
    }

    // ---------- GitHubReleaseChecker & UpdateCheckCoordinator ----------

    @Test
    fun releaseVersionParsingOrderingAndUrlValidationFailClosed() {
        assertEquals(ReleaseVersion(1, 0, 3, null), ReleaseVersion.parse("1.0.3"))
        assertEquals(ReleaseVersion(1, 0, 3, null), ReleaseVersion.parse("v1.0.3"))
        assertEquals(ReleaseVersion(12, 34, 567, null), ReleaseVersion.parse("v12.34.567"))
        assertEquals(ReleaseVersion(1, 0, 4, 1), ReleaseVersion.parse("v1.0.4-alpha.1"))
        assertEquals(ReleaseVersion(1, 0, 4, 12), ReleaseVersion.parse("1.0.4-alpha.12"))
        listOf(
            "", "v1.0", "1.0.3.4", "v1.0.3-beta.1", "v1.0.3-rc1", "v1.0.3-alpha",
            "alpha", "v.x.y.z", "v1.0.3-alpha.x", "  ", "v1.0.3 alpha.1",
        ).forEach { tag -> assertNull("expected null for <$tag>", ReleaseVersion.parse(tag)) }

        assertTrue(ReleaseVersion.parse("v1.0.3")!! > ReleaseVersion.parse("v1.0.3-alpha.2")!!)
        assertTrue(ReleaseVersion.parse("v1.0.3-alpha.2")!! > ReleaseVersion.parse("v1.0.3-alpha.1")!!)
        assertTrue(ReleaseVersion.parse("v1.0.4-alpha.1")!! > ReleaseVersion.parse("v1.0.3")!!)

        assertEquals(GitHubReleaseChecker.VersionRelation.REMOTE_NEWER, GitHubReleaseChecker.compareVersions("v1.0.4", "1.0.3"))
        assertEquals(GitHubReleaseChecker.VersionRelation.EQUAL, GitHubReleaseChecker.compareVersions("v1.0.3", "1.0.3"))
        assertEquals(GitHubReleaseChecker.VersionRelation.LOCAL_NEWER, GitHubReleaseChecker.compareVersions("v1.0.3-alpha.1", "1.0.3"))
        assertNull(GitHubReleaseChecker.compareVersions("not-a-version", "1.0.3"))
        assertTrue(GitHubReleaseChecker.isNewerVersion("v1.0.4", "1.0.3"))
        assertFalse(GitHubReleaseChecker.isNewerVersion("v1.0.3", "1.0.3"))
        assertFalse(GitHubReleaseChecker.isNewerVersion("v1.0.2", "1.0.3"))
        assertFalse(GitHubReleaseChecker.isNewerVersion("garbage", "1.0.3"))

        assertEquals(UpdateChannel.STABLE, UpdateChannel.fromStorageValue(null))
        assertEquals(UpdateChannel.STABLE, UpdateChannel.fromStorageValue("nightly"))
        assertEquals(UpdateChannel.PREVIEW, UpdateChannel.fromStorageValue("preview"))

        assertEquals(
            "https://github.com/jichuo1/SplashScreenAdvanced/releases/tag/v1.0.3",
            GitHubReleaseChecker.validateGitHubUrl("https://github.com/jichuo1/SplashScreenAdvanced/releases/tag/v1.0.3", "release page"),
        )
        listOf(
            "http://github.com/jichuo1/SplashScreenAdvanced/releases/tag/v1.0.3",
            "https://github.com/other/repo/releases/tag/v1.0.3",
            "https://evil.com/jichuo1/SplashScreenAdvanced/releases/tag/v1.0.3",
            "https://github.com/jichuo1/SplashScreenAdvanced",
            "https://user:pw@github.com/jichuo1/SplashScreenAdvanced/releases/tag/v1.0.3",
            "https://github.com/jichuo1/SplashScreenAdvanced/releases/../../../other/repo/releases/tag/v1.0.3",
            "https://github.com/jichuo1/SplashScreenAdvanced/releases/%2e%2e/evil",
            "https://github.com/jichuo1/SplashScreenAdvanced/releases/tag\\v1.0.3",
            "not a url",
        ).forEach { url ->
            try {
                GitHubReleaseChecker.validateGitHubUrl(url, "test")
                fail("expected IOException for <$url>")
            } catch (_: IOException) {
            }
        }
    }

    @Test
    fun updateCoordinatorAndSourcePolicyEnforceChannelAndControlBounds() {
        val coordinator = UpdateCheckCoordinator()
        val first = coordinator.submit(UpdateCheckManager.Request(UpdateChannel.STABLE, manual = false))
        assertEquals(UpdateChannel.STABLE, first?.channel)
        assertNull(coordinator.submit(UpdateCheckManager.Request(UpdateChannel.STABLE, true)))
        val dropped = coordinator.complete(UpdateChannel.STABLE, UpdateChannel.PREVIEW)
        assertFalse(dropped.shouldDeliverResult)
        assertNull(dropped.nextRequest)

        coordinator.submit(UpdateCheckManager.Request(UpdateChannel.STABLE, manual = false))
        assertNull(coordinator.submit(UpdateCheckManager.Request(UpdateChannel.PREVIEW, true)))
        assertTrue(coordinator.isBusy())
        val queued = coordinator.complete(UpdateChannel.STABLE, UpdateChannel.PREVIEW)
        assertFalse(queued.shouldDeliverResult)
        assertEquals(UpdateChannel.PREVIEW, queued.nextRequest?.channel)
        val done = coordinator.complete(UpdateChannel.PREVIEW, UpdateChannel.PREVIEW)
        assertTrue(done.shouldDeliverResult)
        assertFalse(coordinator.isBusy())

        val shortResult = ReleaseNotesSourcePolicy.prepare("## What's new\n\n- fix bugs")
        assertFalse(shortResult.truncated)
        assertTrue(shortResult.markdown.contains("fix bugs"))

        val stripped = ReleaseNotesSourcePolicy.prepare("a\u0007b\rc\n")
        assertEquals("ab\nc", stripped.markdown)

        val bounded = ReleaseNotesSourcePolicy.prepare("x\n\n".repeat(50_000))
        assertTrue(bounded.truncated)
        assertTrue(bounded.markdown.length <= ReleaseNotesSourcePolicy.MAX_MARKDOWN_LENGTH + 8)
    }
}

from __future__ import annotations

import json
import os
import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest import mock

import generate_alpha_changelog
import generate_release_notes as notes_module
import generate_stable_changelog
from generate_stable_changelog import (
    category_for_subject,
    parse_stable_tag,
    render_categorized_entries,
)
import llm_providers
from release_context import (
    CommitInfo,
    OrphanedReleaseTagsError,
    ReleaseContext,
    build_context,
    changed_lines_only,
    strip_release_template,
)
from release_note_common import escape_markdown_text
from render_release_template import render_release


REPO_URL = "https://github.com/example/repository"
SHA_A = "a" * 40
SHA_B = "b" * 40
SHA_C = "c" * 40
CONFIG = {
    "product_name": "Demo",
    "product_context": "演示模块",
    "forbidden_terms": ["Gradle", "CI", "工作流"],
    "max_items": 5,
}


def make_context(channel: str = "stable", count: int = 3) -> ReleaseContext:
    commits = [
        CommitInfo(sha, "2026-09-01", subject, "", 1, 1, 0, ())
        for sha, subject in [(SHA_A, "新增夜间模式"), (SHA_B, "修复闪退"), (SHA_C, "修复工作流")][:count]
    ]
    return ReleaseContext(channel, "v1.2.0" if channel == "stable" else "v1.2.0-alpha.1", "v1.1.0", SHA_C, commits)


def valid_payload() -> dict:
    return {
        "summary": ["本版本新增夜间模式。同时修复了进入设置页时的闪退。"],
        "items": [
            {"category": "new", "group": "外观", "text": "新增夜间模式，夜里浏览不再刺眼。", "commits": ["aaaaaaa"]},
            {"category": "fixed", "group": "", "text": "修复进入设置页时偶发闪退的问题。", "commits": ["bbbbbbb"]},
        ],
        "maintenance": ["ccccccc"],
    }


class ValidateNotesTest(unittest.TestCase):
    def test_config_no_longer_references_removed_hyperx_compose_paths(self) -> None:
        config_path = Path(__file__).resolve().parent / "release_notes_config.json"
        raw = config_path.read_text(encoding="utf-8")
        self.assertNotIn("hyperx-compose", raw)
        parsed = json.loads(raw)
        self.assertIn("app/src/main/", parsed["source_prefixes"])

    def test_accepts_valid_payload(self) -> None:
        notes, errors, warnings = notes_module.validate_notes(valid_payload(), make_context(), CONFIG)
        self.assertEqual([], errors)
        self.assertEqual([], warnings)
        self.assertEqual([SHA_A], notes.items[0].commits)

    def test_rejects_hallucinated_commit_and_missing_coverage(self) -> None:
        payload = valid_payload()
        payload["items"][0]["commits"] = ["1234567"]
        payload["maintenance"] = []
        _, errors, _ = notes_module.validate_notes(payload, make_context(), CONFIG)
        joined = "\n".join(errors)
        self.assertIn("范围外", joined)
        self.assertIn("aaaaaaa", joined)
        self.assertIn("ccccccc", joined)

    def test_stable_summary_sentence_count(self) -> None:
        payload = valid_payload()
        payload["summary"] = ["只有一句。"]
        _, errors, _ = notes_module.validate_notes(payload, make_context(), CONFIG)
        self.assertTrue(any("2～4 句" in error for error in errors))
        payload["summary"] = []
        _, errors, _ = notes_module.validate_notes(payload, make_context("alpha"), CONFIG)
        self.assertEqual([], errors)

    def test_rejects_internal_terms_markdown_and_duplicates(self) -> None:
        payload = valid_payload()
        payload["items"].append(
            {"category": "improved", "group": "", "text": "优化 Gradle 与 CI 配置", "commits": ["ccccccc"]}
        )
        payload["items"].append(
            {"category": "improved", "group": "", "text": "见 `MainActivity` https://x.y", "commits": ["ccccccc"]}
        )
        payload["items"].append(dict(payload["items"][0]))
        _, errors, _ = notes_module.validate_notes(payload, make_context(), CONFIG)
        joined = "\n".join(errors)
        self.assertIn("Gradle", joined)
        self.assertIn("CI", joined)
        self.assertIn("反引号", joined)
        self.assertIn("重复", joined)

    def test_ascii_terms_match_whole_words_only(self) -> None:
        payload = valid_payload()
        payload["items"][0]["text"] = "新增 CIRCLE 风格的夜间模式。"
        _, errors, _ = notes_module.validate_notes(payload, make_context(), CONFIG)
        self.assertEqual([], errors)

    def test_rejects_bad_category_and_too_many_items(self) -> None:
        payload = valid_payload()
        payload["items"][0]["category"] = "feature"
        payload["items"].extend(
            {"category": "improved", "group": "", "text": f"改进第 {n} 处", "commits": ["ccccccc"]} for n in range(5)
        )
        _, errors, _ = notes_module.validate_notes(payload, make_context(), CONFIG)
        joined = "\n".join(errors)
        self.assertIn("category 非法", joined)
        self.assertIn("条目过多", joined)

    def test_normalizes_cjk_latin_spacing(self) -> None:
        payload = valid_payload()
        payload["summary"] = ["所有UI均已全面焕新。适配B站9.13.0版本。"]
        payload["items"][0]["text"] = "新增「优先视频编码」，可选优先H.264编码。"
        payload["items"][0]["group"] = "UI外观"
        notes, errors, _ = notes_module.validate_notes(payload, make_context(), CONFIG)
        self.assertEqual([], errors)
        self.assertEqual("所有 UI 均已全面焕新。适配 B 站 9.13.0 版本。", "".join(notes.summary))
        self.assertEqual("新增「优先视频编码」，可选优先 H.264 编码。", notes.items[0].text)
        self.assertEqual("UI 外观", notes.items[0].group)

    def test_rejects_exclamation_and_direct_address(self) -> None:
        payload = valid_payload()
        payload["summary"] = ["本版本全面焕新！", "你可以在设置页找到新选项。"]
        payload["items"][1]["text"] = "修复闪退问题，您无需再重启！"
        _, errors, _ = notes_module.validate_notes(payload, make_context(), CONFIG)
        joined = "\n".join(errors)
        self.assertIn("summary 不符合文风", joined)
        self.assertIn("items[2] 不符合文风", joined)
        self.assertIn("感叹号", joined)
        self.assertIn("称呼", joined)

    def test_rejects_overlong_summary_sentence(self) -> None:
        payload = valid_payload()
        payload["summary"] = ["本版本" + "优化" * 45 + "。", "第二句。"]
        _, errors, _ = notes_module.validate_notes(payload, make_context(), CONFIG)
        self.assertTrue(any(f"超过 {notes_module.MAX_SENTENCE_CHARS} 字" in error for error in errors))

    def test_rejects_at_mentions_in_output(self) -> None:
        payload = valid_payload()
        payload["items"][0]["text"] = "合并 @someone 提交的更改。"
        payload["items"][1]["group"] = "合并 @another 分支"
        _, errors, _ = notes_module.validate_notes(payload, make_context(), CONFIG)
        joined = "\n".join(errors)
        self.assertIn("@ 提及或署名", joined)

    def test_system_prompt_carries_style_guide_and_example(self) -> None:
        config = {**CONFIG, "summary_style_example": "得益于全新引擎，所有 UI 均已全面焕新。"}
        prompt = notes_module.build_system_prompt(config, "stable")
        self.assertIn("文风：", prompt)
        self.assertIn("得益于全新引擎，所有 UI 均已全面焕新。", prompt)
        self.assertIn("只学习语气与句式", prompt)
        self.assertIn("不要写固定的结尾套话", prompt)
        self.assertIn("不得出现人名", prompt)
        self.assertIn("范围纪律", prompt)
        self.assertNotIn("维护者亲笔写的概述样例", notes_module.build_system_prompt(CONFIG, "stable"))

    def test_extract_json_tolerates_code_fences(self) -> None:
        raw = "好的：\n```json\n" + json.dumps(valid_payload(), ensure_ascii=False) + "\n```"
        self.assertEqual(valid_payload(), notes_module.extract_json(raw))
        with self.assertRaises(ValueError):
            notes_module.extract_json("没有 JSON")


class RenderTest(unittest.TestCase):
    def render(self, channel: str) -> str:
        context = make_context(channel)
        notes, errors, _ = notes_module.validate_notes(valid_payload(), context, CONFIG)
        self.assertEqual([], errors)
        return notes_module.render_changelog(notes, context, REPO_URL)

    def test_stable_layout_omits_empty_sections_and_item_links(self) -> None:
        changelog = self.render("stable")
        self.assertIn("### ✨ 新增\n\n**外观**\n\n- 新增夜间模式，夜里浏览不再刺眼。\n", changelog)
        self.assertIn("### 🛠️ 修复\n\n- 修复进入设置页时偶发闪退的问题。\n", changelog)
        self.assertNotIn("### ⚡ 优化", changelog)
        self.assertNotIn("夜间模式。同时", changelog)
        self.assertIn("<summary>📜 完整提交记录（3）</summary>", changelog)
        self.assertIn(f"{REPO_URL}/compare/v1.1.0...{SHA_C}", changelog)
        self.assertNotIn("{{", changelog)

    def test_alpha_layout_links_each_item_to_commits(self) -> None:
        changelog = self.render("alpha")
        self.assertTrue(changelog.startswith("本版本新增夜间模式。"))
        self.assertIn(f"([`aaaaaaa`]({REPO_URL}/commit/{SHA_A}))", changelog)

    def test_sanitize_neutralizes_html_and_mentions(self) -> None:
        self.assertEqual("&lt;b&gt; @​user", notes_module.sanitize("<b> @user"))

    def test_commit_dump_neutralizes_at_mentions(self) -> None:
        context = ReleaseContext(
            "stable", "v1.2.0", "v1.1.0", SHA_C,
            [CommitInfo(SHA_A, "2026-09-01", "合并 @someone 更改", "", 1, 1, 0, ())],
        )
        changelog = notes_module.render_changelog(
            notes_module.ReleaseNotes([], [], []), context, REPO_URL
        )
        self.assertIn("@​someone", changelog)
        self.assertNotIn("@someone", changelog)


class FakeResponse:
    def __init__(self, payload: dict) -> None:
        self.payload = json.dumps(payload, ensure_ascii=False).encode("utf-8")

    def __enter__(self) -> "FakeResponse":
        return self

    def __exit__(self, *_: object) -> None:
        return None

    def read(self) -> bytes:
        return self.payload


def anthropic_reply(payload: dict | str) -> FakeResponse:
    text = payload if isinstance(payload, str) else json.dumps(payload, ensure_ascii=False)
    return FakeResponse({"stop_reason": "end_turn", "content": [{"type": "text", "text": text}]})


def openai_reply(payload: dict) -> FakeResponse:
    return FakeResponse(
        {"choices": [{"finish_reason": "stop", "message": {"content": json.dumps(payload, ensure_ascii=False)}}]}
    )


class ProviderChainTest(unittest.TestCase):
    def test_load_slots_defaults_and_skips_misconfigured(self) -> None:
        slots, problems = llm_providers.load_slots(
            {
                "RELEASE_NOTES_LLM_1_API_KEY": "k1",
                "RELEASE_NOTES_LLM_2_API_KEY": "k2",
                "RELEASE_NOTES_LLM_2_PROTOCOL": "openai",
                "RELEASE_NOTES_LLM_3_API_KEY": "k3",
                "RELEASE_NOTES_LLM_3_PROTOCOL": "OpenAI",
                "RELEASE_NOTES_LLM_3_BASE_URL": "https://api.deepseek.com/",
                "RELEASE_NOTES_LLM_3_MODEL": "deepseek-chat",
            }
        )
        self.assertEqual([1, 3], [slot.index for slot in slots])
        self.assertEqual(("anthropic", "https://api.anthropic.com", "claude-opus-5"),
                         (slots[0].protocol, slots[0].base_url, slots[0].model))
        self.assertEqual("https://api.deepseek.com", slots[1].base_url)
        self.assertTrue(any("槽位 2" in problem for problem in problems))

    def test_retries_with_errors_then_falls_through_to_next_slot(self) -> None:
        context = make_context()
        slots = [
            llm_providers.ProviderSlot(1, "anthropic", "https://proxy.example", "m1", "k1"),
            llm_providers.ProviderSlot(2, "openai", "https://api.example/v1", "m2", "k2"),
        ]
        bad = valid_payload()
        bad["maintenance"] = []
        requests: list[dict] = []

        def fake_urlopen(request, timeout):  # noqa: ANN001
            body = json.loads(request.data.decode("utf-8"))
            requests.append({"url": request.full_url, "body": body})
            if "proxy.example" in request.full_url:
                return anthropic_reply(bad)
            return openai_reply(valid_payload())

        log: list[str] = []
        with mock.patch("urllib.request.urlopen", side_effect=fake_urlopen):
            outcome = notes_module.generate_with_llm(context, CONFIG, slots, log, [])
        self.assertIsNotNone(outcome)
        self.assertIn("槽位 2", outcome[1])
        self.assertEqual(3, len(requests))
        retry_messages = requests[1]["body"]["messages"]
        self.assertEqual("assistant", retry_messages[1]["role"])
        self.assertIn("ccccccc", retry_messages[2]["content"])
        self.assertNotIn("fallbacks", requests[0]["body"])
        self.assertEqual("json_schema", requests[2]["body"]["response_format"]["type"])

    def test_structured_output_rejection_degrades_format(self) -> None:
        import urllib.error
        from io import BytesIO

        calls: list[dict] = []

        def fake_urlopen(request, timeout):  # noqa: ANN001
            body = json.loads(request.data.decode("utf-8"))
            calls.append(body)
            if "response_format" in body and body["response_format"]["type"] == "json_schema":
                raise urllib.error.HTTPError(request.full_url, 400, "bad", {}, BytesIO(b'{"error":"response_format unsupported"}'))
            return openai_reply(valid_payload())

        slot = llm_providers.ProviderSlot(1, "openai", "https://api.example/v1", "m", "k")
        with mock.patch("urllib.request.urlopen", side_effect=fake_urlopen):
            raw = llm_providers.complete(slot, "sys", [{"role": "user", "content": "hi"}], notes_module.OUTPUT_SCHEMA)
        self.assertEqual(valid_payload(), json.loads(raw))
        self.assertEqual("json_object", calls[1]["response_format"]["type"])

    def test_official_anthropic_endpoint_enables_server_fallback(self) -> None:
        captured: dict = {}

        def fake_urlopen(request, timeout):  # noqa: ANN001
            captured["headers"] = {key.lower(): value for key, value in request.header_items()}
            captured["body"] = json.loads(request.data.decode("utf-8"))
            return anthropic_reply(valid_payload())

        slot = llm_providers.ProviderSlot(1, "anthropic", "https://api.anthropic.com", "claude-opus-5", "secret")
        with mock.patch("urllib.request.urlopen", side_effect=fake_urlopen):
            llm_providers.complete(slot, "sys", [{"role": "user", "content": "hi"}], notes_module.OUTPUT_SCHEMA)
        self.assertEqual("default", captured["body"]["fallbacks"])
        self.assertEqual("json_schema", captured["body"]["output_config"]["format"]["type"])
        self.assertEqual("secret", captured["headers"]["x-api-key"])

    def test_provider_errors_are_redacted_before_logging(self) -> None:
        import urllib.error
        from io import BytesIO

        key = "sk-live-0123456789abcdefSECRET"
        body = (
            '{"error": "Incorrect API key provided: sk-proj-****wxyz; '
            f'key={key}; Authorization: Bearer {key}; upstream https://my-proxy.example.net:8317/v1 failed"}}'
        ).encode("utf-8")

        def fake_urlopen(request, timeout):  # noqa: ANN001
            raise urllib.error.HTTPError(request.full_url, 401, "unauthorized", {}, BytesIO(body))

        slot = llm_providers.ProviderSlot(1, "openai", "https://my-proxy.example.net:8317/v1", "m", key)
        with mock.patch("urllib.request.urlopen", side_effect=fake_urlopen):
            with self.assertRaises(llm_providers.ProviderError) as raised:
                llm_providers.complete(slot, "sys", [{"role": "user", "content": "hi"}], notes_module.OUTPUT_SCHEMA)
        message = str(raised.exception)
        self.assertIn("HTTP 401", message)
        for leaked in (key, "SECRET", "sk-proj-", "wxyz", "my-proxy.example.net"):
            self.assertNotIn(leaked, message)
        self.assertIn("<私有端点>", message)

    def test_redact_keeps_official_endpoint_readable(self) -> None:
        slot = llm_providers.ProviderSlot(1, "anthropic", "https://api.anthropic.com", "m", "k" * 20)
        self.assertEqual("https://api.anthropic.com 返回 ***",
                         llm_providers.redact("https://api.anthropic.com 返回 " + "k" * 20, slot))

    def test_refusal_is_provider_error(self) -> None:
        refusal = FakeResponse({"stop_reason": "refusal", "stop_details": {"category": None}, "content": []})
        slot = llm_providers.ProviderSlot(1, "anthropic", "https://proxy.example", "m", "k")
        with mock.patch("urllib.request.urlopen", return_value=refusal):
            with self.assertRaises(llm_providers.ProviderError):
                llm_providers.complete(slot, "sys", [{"role": "user", "content": "hi"}], notes_module.OUTPUT_SCHEMA)


class GitFixtureTest(unittest.TestCase):
    def setUp(self) -> None:
        self.temp = tempfile.TemporaryDirectory()
        self.root = Path(self.temp.name)
        self.git("init", "-q", "-b", "main")
        self.git("config", "user.email", "t@example.com")
        self.git("config", "user.name", "t")
        self.write("res/strings.xml", '<string name="a">旧文案</string>\n')
        self.write("src/App.kt", "fun a() = 1\n")
        self.commit("初始版本")
        self.git("tag", "v1.0.0")
        self.write("res/strings.xml", '<string name="a">旧文案</string>\n<string name="b">夜间模式</string>\n')
        self.commit("新增夜间模式（第一阶段）")
        self.write("src/App.kt", "fun a() = 2\n")
        self.commit("收尾夜间模式")
        self.head = self.git("rev-parse", "HEAD").strip()

    def tearDown(self) -> None:
        self.temp.cleanup()

    def git(self, *args: str) -> str:
        return subprocess.run(["git", *args], cwd=self.root, check=True, capture_output=True, text=True).stdout

    def write(self, path: str, content: str) -> None:
        target = self.root / path
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(content, encoding="utf-8")

    def commit(self, message: str) -> None:
        self.git("add", "-A")
        self.git("commit", "-q", "-m", message)

    def test_context_collects_net_text_changes_and_process_commits(self) -> None:
        config = {"user_text_paths": ["res/strings.xml"], "source_prefixes": ["src/"], "max_context_chars": 20000}
        context = build_context(self.root, config, channel="stable", release_tag="v1.1.0", commit=self.head,
                                fetch_published=False)
        self.assertEqual("v1.0.0", context.previous_tag)
        self.assertEqual(["新增夜间模式（第一阶段）", "收尾夜间模式"], [c.subject for c in context.commits])
        rendered = context.render()
        self.assertIn("+ b = 夜间模式", rendered)
        self.assertIn("+fun a() = 2", rendered)
        self.assertNotIn("旧文案", rendered.split("用户可见文案净变化")[1].split("##")[0])

    def test_string_diff_follows_moved_resource_file(self) -> None:
        self.write("res-zh/strings.xml", '<string name="a">新文案</string>\n<string name="b">夜间模式</string>\n')
        self.write("res/strings.xml", '<string name="a">Old</string>\n<string name="b">Night</string>\n')
        self.commit("引入多语言")
        head = self.git("rev-parse", "HEAD").strip()
        config = {
            "user_text_paths": ["res-zh/strings.xml"],
            "user_text_fallbacks": {"res-zh/strings.xml": ["res/strings.xml"]},
        }
        section = dict(build_context(self.root, config, channel="stable", release_tag="v1.1.0", commit=head,
                                     fetch_published=False).sections)
        text = next(body for title, body in section.items() if title.startswith("用户可见文案"))
        self.assertIn("改用基线的 res/strings.xml", text)
        self.assertIn("~ a：旧文案 → 新文案", text)
        self.assertIn("+ b = 夜间模式", text)
        self.assertNotIn("+ a", text)

    def test_rule_fallback_without_keys_and_override_file(self) -> None:
        llm_keys = {key: "" for key in os.environ if key.startswith("RELEASE_NOTES_LLM_")}
        with mock.patch.dict("os.environ", llm_keys):
            result = notes_module.generate(
                channel="stable", repo_root=self.root, repository_url=REPO_URL, repository="",
                release_tag="v1.1.0", commit=self.head, config={"user_text_paths": []},
            )
        self.assertEqual("规则版", result.source)
        self.assertIn("新增", result.changelog)
        self.assertTrue(result.summary.startswith("本版本包含"))
        self.assertTrue(any("RELEASE_NOTES_LLM" in warning for warning in result.warnings))

        self.write(".github/release-notes/v1.1.0.md", "- 手写内容\n")
        with self.assertRaises(SystemExit):
            notes_module.generate(channel="stable", repo_root=self.root, repository_url=REPO_URL, repository="",
                                  release_tag="v1.1.0", commit=self.head, config={})
        result = notes_module.generate(channel="stable", repo_root=self.root, repository_url=REPO_URL,
                                       repository="", release_tag="v1.1.0", commit=self.head, config={},
                                       manual_summary="手写概述第一句。第二句。")
        self.assertEqual("- 手写内容\n", result.changelog)

    def test_orphaned_stable_tag_fails_instead_of_dumping_full_history(self) -> None:
        self.git("tag", "-d", "v1.0.0")
        self.git("checkout", "-q", "--orphan", "orphan-history")
        self.commit("另一段历史的提交")
        self.git("tag", "v1.0.5")
        self.git("checkout", "-q", "main")
        head = self.git("rev-parse", "HEAD").strip()
        with self.assertRaises(OrphanedReleaseTagsError) as raised:
            build_context(
                self.root, {"user_text_paths": []}, channel="stable",
                release_tag="v1.1.0", commit=head, fetch_published=False,
            )
        self.assertIn("v1.0.5", str(raised.exception))
        with self.assertRaises(ValueError):
            generate_stable_changelog.build_changelog(self.root, REPO_URL, "v1.1.0", head)

    def test_alpha_uses_reachable_stable_baseline_over_orphaned_or_older_alpha(self) -> None:
        # 构造孤儿分支上的旧 Alpha 标签，并在主分支标记更近的可达 Stable v1.1.0，随后再追加一次提交
        self.git("checkout", "-q", "--orphan", "orphan-alpha")
        self.commit("重写前的旧历史")
        self.git("tag", "v1.0.2-alpha.1")
        self.git("checkout", "-q", "main")
        self.git("tag", "v1.1.0")
        self.write("src/App.kt", "fun a() = 3\n")
        self.commit("fix(ui): 修复发布后首屏闪烁")
        post_stable_head = self.git("rev-parse", "HEAD").strip()

        dry_run = build_context(
            self.root, {"user_text_paths": []}, channel="alpha",
            release_tag="v0.0.0-alpha.0", commit=post_stable_head, fetch_published=False,
        )
        self.assertIsNone(dry_run.previous_tag)

        ctx = build_context(
            self.root, {"user_text_paths": []}, channel="alpha",
            release_tag="v1.1.1-alpha.1", commit=post_stable_head, fetch_published=False,
        )
        self.assertEqual("v1.1.0", ctx.previous_tag)
        self.assertEqual(["fix(ui): 修复发布后首屏闪烁"], [c.subject for c in ctx.commits])
        alpha_md = generate_alpha_changelog.build_changelog(
            self.root, REPO_URL, "v1.1.1-alpha.1", post_stable_head,
        )
        self.assertIn("v1.1.0", alpha_md)
        self.assertIn("修复发布后首屏闪烁", alpha_md)
        self.assertNotIn("收尾夜间模式", alpha_md)

        # 即便主线早期存在更旧的可达 Alpha，也不得越过更新的可达 v1.1.0
        self.git("tag", "v1.0.2-alpha.1", "-f", "HEAD~2")
        ctx_with_old_alpha = build_context(
            self.root, {"user_text_paths": []}, channel="alpha",
            release_tag="v1.1.1-alpha.1", commit=post_stable_head, fetch_published=False,
        )
        self.assertEqual("v1.1.0", ctx_with_old_alpha.previous_tag)

        # 同周期后续 Alpha 优先对比上一个可达 Alpha
        self.git("tag", "v1.1.1-alpha.1", post_stable_head)
        self.write("src/App.kt", "fun a() = 4\n")
        self.commit("feat(ui): 第二轮预览调整")
        second_alpha_head = self.git("rev-parse", "HEAD").strip()
        ctx_second = build_context(
            self.root, {"user_text_paths": []}, channel="alpha",
            release_tag="v1.1.1-alpha.2", commit=second_alpha_head, fetch_published=False,
        )
        self.assertEqual("v1.1.1-alpha.1", ctx_second.previous_tag)
        self.assertEqual(["feat(ui): 第二轮预览调整"], [c.subject for c in ctx_second.commits])
        alpha_second_md = generate_alpha_changelog.build_changelog(
            self.root, REPO_URL, "v1.1.1-alpha.2", second_alpha_head,
        )
        self.assertIn("v1.1.1-alpha.1", alpha_second_md)
        self.assertNotIn("修复发布后首屏闪烁", alpha_second_md)

    def test_orphaned_alpha_tag_still_fails_when_no_reachable_baseline_exists(self) -> None:
        self.git("tag", "-d", "v1.0.0")
        self.git("checkout", "-q", "--orphan", "orphan-history")
        self.commit("另一段历史的提交")
        self.git("tag", "v1.0.2-alpha.1")
        self.git("checkout", "-q", "main")
        head = self.git("rev-parse", "HEAD").strip()
        with self.assertRaises(OrphanedReleaseTagsError) as raised:
            build_context(
                self.root, {"user_text_paths": []}, channel="alpha",
                release_tag="v1.1.1-alpha.1", commit=head, fetch_published=False,
            )
        self.assertIn("v1.0.2-alpha.1", str(raised.exception))
        with self.assertRaises(OrphanedReleaseTagsError) as changelog_raised:
            generate_alpha_changelog.build_changelog(self.root, REPO_URL, "v1.1.1-alpha.1", head)
        self.assertIn("v1.0.2-alpha.1", str(changelog_raised.exception))


class WorkflowSecretContractTest(unittest.TestCase):
    def test_llm_credentials_come_from_secrets(self) -> None:
        workflows = Path(__file__).resolve().parents[1] / "workflows"
        checked = 0
        for name in ("alpha-release.yml", "stable-release.yml"):
            text = (workflows / name).read_text(encoding="utf-8")
            for slot in (1, 2, 3):
                prefix = f"RELEASE_NOTES_LLM_{slot}_"
                with self.subTest(workflow=name, slot=slot):
                    self.assertIn(f"{prefix}API_KEY: ${{{{ secrets.{prefix}API_KEY }}}}", text)
                    self.assertIn(
                        f"{prefix}BASE_URL: ${{{{ secrets.{prefix}BASE_URL || vars.{prefix}BASE_URL }}}}", text
                    )
                    self.assertNotIn(f"vars.{prefix}API_KEY", text)
                    checked += 1
        self.assertEqual(6, checked)


class HelpersTest(unittest.TestCase):
    def test_changed_lines_only_drops_headers_and_context(self) -> None:
        diff = "diff --git a/x b/x\nindex 1..2\n--- a/x\n+++ b/x\n@@ -1 +1 @@\n ctx\n-old\n+new\n"
        self.assertEqual("# x\n-old\n+new", changed_lines_only(diff))

    def test_strip_release_template_keeps_changelog_only(self) -> None:
        body = (
            '<div align="center">\n\n## 🧪 X v1\n\n</div>\n\n> [!WARNING]\n> 风险提示\n\n'
            "- 条目一\n\n---\n\n### 📦 下载\n"
        )
        self.assertEqual("- 条目一", strip_release_template(body))

    def test_escape_markdown_text_breaks_mentions(self) -> None:
        self.assertEqual("合并 @​user 更改", escape_markdown_text("合并 @user 更改"))


class GenerateStableChangelogTest(unittest.TestCase):
    def test_parses_only_canonical_stable_tags(self) -> None:
        self.assertEqual((1, 2, 3), parse_stable_tag("v1.2.3"))
        for tag in ("1.2.3", "v1.2.3-alpha.1", "v01.2.3", "v1.2"):
            with self.subTest(tag=tag):
                self.assertIsNone(parse_stable_tag(tag))

    def test_classifies_conventional_commit_subjects(self) -> None:
        expectations = {
            "feat(ui): add entry": "新增",
            "fix(hook): avoid duplicate callback": "修复",
            "perf(runtime): reduce reflection": "优化",
            "refactor(adapter)!: split lookup": "优化",
            "test: cover version parser": "构建与维护",
            "新增切换检查更新渠道": "新增",
            "修复本机临时路径问题": "修复",
            "优化设置页动画": "优化",
            "Update README": "构建与维护",
        }
        for subject, expected in expectations.items():
            with self.subTest(subject=subject):
                self.assertEqual(expected, category_for_subject(subject))

    def test_renders_fixed_sections_links_and_deduplicates_subjects(self) -> None:
        changelog = render_categorized_entries(
            [
                ("a" * 40, "feat(ui): add entry"),
                ("b" * 40, "fix(hook): avoid duplicate callback"),
                ("c" * 40, "feat(ui): add entry"),
            ],
            "https://github.com/example/repository",
        )
        self.assertEqual(1, changelog.count("新增界面：add entry"))
        self.assertNotIn("feat(ui): add entry", changelog)
        self.assertIn("### ✨ 新增", changelog)
        self.assertIn("### 🛠️ 修复", changelog)
        self.assertIn("### ⚡ 优化\n\n- 无", changelog)
        self.assertNotIn("### 🧱 构建与维护", changelog)
        self.assertIn("https://github.com/example/repository/commit/", changelog)

    def test_translates_terminology_and_filters_build_maintenance(self) -> None:
        changelog = render_categorized_entries(
            [
                ("1" * 40, "重构 (hook)：为安装器与 Hook 点引入集中式注册表"),
                ("2" * 40, "新功能 (净化)：为已适配的首页顶栏 UI 元素提供可配置控制项"),
                ("3" * 40, "Update README"),
                ("4" * 40, "chore(release): bump version"),
            ],
            "https://github.com/example/repository",
        )
        self.assertIn("优化 Hook 机制：为安装器与 Hook 点引入集中式注册表", changelog)
        self.assertIn("新增净化功能：为已适配的首页顶栏 UI 元素提供可配置控制项", changelog)
        self.assertNotIn("Update README", changelog.split("<details>")[0])
        self.assertIn("<summary>🧱 构建与维护</summary>", changelog)
        self.assertIn("chore(release): bump version", changelog)


class RenderReleaseTemplateTest(unittest.TestCase):
    def test_renders_stable_summary_changelog_and_asset_identity(self) -> None:
        content = (
            "# {{VERSION}}\n\n{{RELEASE_SUMMARY}}\n\n{{CHANGELOG}}\n\n"
            "{{APK_FILENAME}} {{APK_SHA256}} {{COMMIT_SHA}} {{RELEASE_DATE}}\n"
        )
        rendered = render_release(
            content,
            version="v1.0.8",
            commit="a" * 40,
            release_date="2026-08-27",
            sha256="B" * 64,
            apk_filename="module.apk",
            release_summary="  稳定版概述。  ",
            changelog="- 更新内容",
        )
        self.assertIn("稳定版概述。", rendered)
        self.assertIn("- 更新内容", rendered)
        self.assertIn("b" * 64, rendered)
        self.assertNotIn("{{", rendered)

    def test_rejects_missing_stable_summary(self) -> None:
        with self.assertRaisesRegex(ValueError, "release summary"):
            render_release(
                "{{RELEASE_SUMMARY}}",
                version="v1.0.8",
                commit="a" * 40,
                release_date="2026-08-27",
                sha256="b" * 64,
                apk_filename="module.apk",
                release_summary="   ",
            )

    def test_rejects_unresolved_tokens(self) -> None:
        with self.assertRaisesRegex(ValueError, "Unresolved"):
            render_release(
                "{{UNKNOWN_TOKEN}}",
                version="v1.0.8",
                commit="a" * 40,
                release_date="2026-08-27",
                sha256="b" * 64,
                apk_filename="module.apk",
            )


if __name__ == "__main__":
    unittest.main()

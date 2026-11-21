from __future__ import annotations

import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from validate_alpha_build import resolve_build_identity as resolve_alpha_identity
from validate_stable_build import (
    resolve_build_identity as resolve_stable_identity,
    validate_release_progression,
)
from verify_release_apk import (
    ApkIdentity,
    ReleaseApkValidationError,
    normalize_sha256,
    parse_aapt_badging,
    parse_single_signer_sha256,
    validate_release_identity,
    write_github_output,
)


REPOSITORY_ROOT = Path(__file__).resolve().parents[2]
MODULE_PROP = REPOSITORY_ROOT / "app" / "src" / "main" / "resources" / "META-INF" / "xposed" / "module.prop"
WORKFLOW_DIRECTORY = REPOSITORY_ROOT / ".github" / "workflows"
CERTIFICATE_SHA256 = "0123456789abcdef" * 4


def read_module_prop(path: Path) -> dict[str, str]:
    properties: dict[str, str] = {}
    for raw_line in path.read_text(encoding="utf-8").splitlines():
        line = raw_line.strip()
        if not line or line.startswith("#"):
            continue
        key, separator, value = line.partition("=")
        if not separator:
            raise ValueError(f"Malformed module.prop line: {raw_line}")
        properties[key.strip()] = value.strip()
    return properties


class ModulePropTest(unittest.TestCase):
    def test_min_api_101_targets_102(self) -> None:
        properties = read_module_prop(MODULE_PROP)
        min_api = int(properties["minApiVersion"])
        target_api = int(properties["targetApiVersion"])
        self.assertGreaterEqual(target_api, min_api)
        self.assertGreaterEqual(min_api, 101)
        self.assertGreaterEqual(target_api, 102)
        if properties.get("autoHotReload", "").lower() == "true":
            self.assertGreaterEqual(
                target_api,
                102,
                "autoHotReload is an API 102 feature; targetApiVersion must be >= 102",
            )


class ReleaseWorkflowSigningTest(unittest.TestCase):
    def test_release_workflows_publish_only_fixed_signed_release_apks(self) -> None:
        for workflow_name in ("alpha-release.yml", "stable-release.yml"):
            with self.subTest(workflow=workflow_name):
                content = (WORKFLOW_DIRECTORY / workflow_name).read_text(encoding="utf-8")
                verify_block, publish_job = content.split("\n  publish:", 1)
                self.assertIn("python3 -B -m unittest discover", verify_block)
                self.assertIn("verify-throwaway.p12", verify_block)
                self.assertIn("-storetype PKCS12", verify_block)
                self.assertNotIn("secrets.ANDROID_SIGNING_", verify_block)
                self.assertIn(":app:assembleDebug :app:compileDebugAndroidTestKotlin :app:testDebugUnitTest :app:minifyReleaseWithR8", verify_block)
                self.assertNotIn(":app:lintDebug", verify_block)

                self.assertIn("assembleRelease", publish_job)
                self.assertIn("app/build/outputs/apk/release/app-release.apk", publish_job)
                self.assertIn("verify_release_apk.py", publish_job)
                self.assertIn("apk_build_type=release", publish_job)
                self.assertIn("apk_debuggable=false", publish_job)
                self.assertIn("apk_signer_certificate_sha256", publish_job)
                self.assertIn("minifyReleaseWithR8", content)
                self.assertIn("app/build/outputs/mapping/release/mapping.txt", content)
                self.assertIn("r8_mapping_id=", content)
                self.assertIn("r8_mapping_sha256=", content)
                self.assertIn("release-symbols", content)
                self.assertIn("actions/upload-artifact@v7", content)
                self.assertNotIn("app-debug.apk", content)
                publish_block = content.split("- name: Create GitHub", 1)[1].split(
                    "- name: Read back", 1
                )[0]
                self.assertNotIn("release-symbols", publish_block)
                self.assertNotIn("mapping-", publish_block)
                for secret_name in (
                    "ANDROID_SIGNING_KEY_BASE64",
                    "ANDROID_SIGNING_STORE_PASSWORD",
                    "ANDROID_SIGNING_KEY_ALIAS",
                    "ANDROID_SIGNING_KEY_PASSWORD",
                    "ANDROID_SIGNING_CERT_SHA256",
                ):
                    self.assertIn(f"secrets.{secret_name}", publish_job)

    def test_workflows_use_current_action_generations(self) -> None:
        for workflow_name in ("alpha-release.yml", "stable-release.yml"):
            with self.subTest(workflow=workflow_name):
                content = (WORKFLOW_DIRECTORY / workflow_name).read_text(encoding="utf-8")
                self.assertIn("actions/checkout@v7", content)
                self.assertIn("android-actions/setup-android@v4", content)
                self.assertIn("actions/setup-java@v6", content)
                self.assertIn("actions/upload-artifact@v7", content)
                self.assertNotIn("actions/checkout@v4", content)
                self.assertNotIn("actions/checkout@v5", content)
                self.assertNotIn("actions/setup-java@v4", content)
                self.assertNotIn("actions/setup-java@v5", content)
                self.assertNotIn("android-actions/setup-android@v3", content)
                self.assertNotIn("actions/upload-artifact@v4", content)
                self.assertNotIn("actions/upload-artifact@v6", content)

    def test_gradle_keeps_default_release_apk_filename(self) -> None:
        gradle_script = (
            REPOSITORY_ROOT / "app" / "build.gradle.kts"
        ).read_text(encoding="utf-8")
        self.assertNotIn("outputFileName", gradle_script)

    def test_alpha_does_not_cancel_in_progress_manual_publish(self) -> None:
        content = (WORKFLOW_DIRECTORY / "alpha-release.yml").read_text(encoding="utf-8")
        self.assertIn(
            "cancel-in-progress: ${{ github.event_name != 'workflow_dispatch' }}",
            content,
        )
        self.assertIn("github.event_name }}-${{ github.ref }}", content)
        self.assertIn("--continue", content)

    def test_stable_verify_keeps_continue_and_timeout(self) -> None:
        content = (WORKFLOW_DIRECTORY / "stable-release.yml").read_text(encoding="utf-8")
        self.assertIn("--continue", content)
        self.assertIn("timeout-minutes: 45", content)

    def test_lint_runs_in_parallel_and_gates_publishing(self) -> None:
        lint = (WORKFLOW_DIRECTORY / "android-lint.yml").read_text(encoding="utf-8")
        self.assertIn("workflow_call:", lint)
        self.assertIn(":app:lintDebug", lint)
        self.assertIn("lint-reports-", lint)
        self.assertIn("cache-read-only: true", lint)
        for constant in ("CI_COMPILE_SDK_PACKAGE: 'platforms;android-37.2'", "CI_BUILD_TOOLS: '37.0.0'"):
            self.assertIn(constant, lint)
        for workflow_name in ("alpha-release.yml", "stable-release.yml"):
            with self.subTest(workflow=workflow_name):
                content = (WORKFLOW_DIRECTORY / workflow_name).read_text(encoding="utf-8")
                self.assertIn("uses: ./.github/workflows/android-lint.yml", content)
                self.assertIn("needs: [verify, lint]", content)
                self.assertIn("needs.lint.result == 'success'", content)
                self.assertNotIn(":app:lintDebug", content)
                verify_block = content.split("\n  lint:\n", 1)[0]
                self.assertIn(":app:compileDebugAndroidTestKotlin", verify_block)
                self.assertIn(":app:testDebugUnitTest", verify_block)
                self.assertIn(":app:minifyReleaseWithR8", verify_block)
                self.assertIn("verify-throwaway.p12", verify_block)
                self.assertNotIn("secrets.ANDROID_SIGNING", verify_block)
                for constant in ("CI_COMPILE_SDK_PACKAGE: 'platforms;android-37.2'", "CI_BUILD_TOOLS: '37.0.0'"):
                    self.assertIn(constant, content)

    def test_gradle_release_packaging_fails_without_complete_signing_identity(self) -> None:
        gradle_script = (
            REPOSITORY_ROOT / "app" / "build.gradle.kts"
        ).read_text(encoding="utf-8")
        self.assertIn('signingConfigs.create("fixedRelease")', gradle_script)
        self.assertIn("isDebuggable = false", gradle_script)
        self.assertIn("Release packaging requires the fixed signing identity", gradle_script)
        self.assertIn("SPLASH_SIGNING_STORE_FILE", gradle_script)
        self.assertIn('task.name.equals("packageRelease", ignoreCase = true)', gradle_script)
        self.assertNotIn("(assemble|bundle|package|sign)", gradle_script)


class ValidateAlphaBuildTest(unittest.TestCase):
    def write_properties(self, version_name: str = '"1.0.6"', version_code: str = "7") -> Path:
        temp_dir = tempfile.TemporaryDirectory()
        self.addCleanup(temp_dir.cleanup)
        path = Path(temp_dir.name) / "gradle.properties"
        path.write_text(
            f"project.app.versionName={version_name}\n"
            f"project.app.versionCode={version_code}\n"
            "project.app.packageName=com.example.module\n",
            encoding="utf-8",
        )
        return path

    def test_next_patch_alpha_tag_controls_apk_version_name(self) -> None:
        identity = resolve_alpha_identity(self.write_properties(), "v1.0.7-alpha.2")
        self.assertEqual("1.0.6", identity.base_version)
        self.assertEqual("1.0.7-alpha.2", identity.build_version_name)
        self.assertEqual(7, identity.version_code)
        self.assertEqual("com.example.module", identity.package_name)

    def test_push_build_keeps_source_controlled_base_version(self) -> None:
        identity = resolve_alpha_identity(self.write_properties(), "")
        self.assertEqual("1.0.6", identity.build_version_name)
        self.assertEqual("", identity.release_tag)

    def test_rejects_alpha_tag_that_is_not_the_next_patch(self) -> None:
        for release_tag in (
            "v1.0.5-alpha.9",
            "v1.0.6-alpha.2",
            "v1.0.8-alpha.1",
            "v1.1.0-alpha.1",
        ):
            with self.subTest(release_tag=release_tag):
                with self.assertRaisesRegex(ValueError, "expected '1.0.7'"):
                    resolve_alpha_identity(self.write_properties(), release_tag)

    def test_next_patch_does_not_roll_over_minor_version(self) -> None:
        identity = resolve_alpha_identity(
            self.write_properties(version_name='"2.4.99"'),
            "v2.4.100-alpha.0",
        )
        self.assertEqual("2.4.100-alpha.0", identity.build_version_name)

    def test_rejects_noncanonical_tag_and_version_code(self) -> None:
        with self.assertRaisesRegex(ValueError, "Invalid Alpha tag"):
            resolve_alpha_identity(self.write_properties(), "v1.0.7-alpha.02")
        with self.assertRaisesRegex(ValueError, "positive integer"):
            resolve_alpha_identity(self.write_properties(version_code="0"), "v1.0.7-alpha.2")

    def test_checked_in_properties_resolve(self) -> None:
        properties_path = REPOSITORY_ROOT / "app" / "gradle.properties"
        identity = resolve_alpha_identity(properties_path, "")
        self.assertEqual("com.SplashScreenAdvanced.xposedmodule", identity.package_name)
        self.assertEqual(identity.base_version, identity.build_version_name)
        self.assertGreater(identity.version_code, 0)


class ValidateStableBuildTest(unittest.TestCase):
    def write_properties(
        self,
        version_name: str = '"1.0.8"',
        version_code: str = "9",
        package_name: str = "com.SplashScreenAdvanced.xposedmodule",
    ) -> Path:
        temp_dir = tempfile.TemporaryDirectory()
        self.addCleanup(temp_dir.cleanup)
        path = Path(temp_dir.name) / "gradle.properties"
        path.write_text(
            f"project.app.versionName={version_name}\n"
            f"project.app.versionCode={version_code}\n"
            f"project.app.packageName={package_name}\n",
            encoding="utf-8",
        )
        return path

    def test_accepts_exact_source_controlled_stable_identity(self) -> None:
        identity = resolve_stable_identity(self.write_properties(), "v1.0.8")
        self.assertEqual("v1.0.8", identity.release_tag)
        self.assertEqual("1.0.8", identity.version_name)
        self.assertEqual(9, identity.version_code)
        self.assertEqual(
            "com.SplashScreenAdvanced.xposedmodule",
            identity.package_name,
        )

    def test_rejects_tag_that_differs_from_source_version(self) -> None:
        with self.assertRaisesRegex(ValueError, "must exactly match"):
            resolve_stable_identity(self.write_properties(), "v1.0.9")

    def test_rejects_prerelease_and_noncanonical_tags(self) -> None:
        for release_tag in ("v1.0.8-alpha.1", "1.0.8", "v01.0.8", ""):
            with self.subTest(release_tag=release_tag):
                with self.assertRaisesRegex(ValueError, "Invalid Stable tag"):
                    resolve_stable_identity(self.write_properties(), release_tag)

    def test_rejects_invalid_source_identity(self) -> None:
        with self.assertRaisesRegex(ValueError, "canonical Stable version"):
            resolve_stable_identity(
                self.write_properties(version_name='"1.0.8-alpha.1"'),
                "v1.0.8",
            )
        with self.assertRaisesRegex(ValueError, "positive integer"):
            resolve_stable_identity(self.write_properties(version_code="0"), "v1.0.8")
        with self.assertRaisesRegex(ValueError, "packageName is invalid"):
            resolve_stable_identity(
                self.write_properties(package_name="invalid-package"),
                "v1.0.8",
            )

    def test_requires_newer_version_and_incremented_version_code(self) -> None:
        properties = self.write_properties()
        identity = resolve_stable_identity(properties, "v1.0.8")
        repo_root = properties.parent
        with patch(
            "validate_stable_build.run_git",
            side_effect=[
                "v1.0.6\nv1.0.7\n",
                "project.app.versionCode=8\n",
            ],
        ):
            previous = validate_release_progression(
                repo_root,
                properties,
                identity,
                "a" * 40,
            )
        self.assertEqual("v1.0.7", previous)

        same_code_identity = resolve_stable_identity(
            self.write_properties(version_code="8"),
            "v1.0.8",
        )
        with patch(
            "validate_stable_build.run_git",
            side_effect=[
                "v1.0.7\n",
                "project.app.versionCode=8\n",
            ],
        ):
            with self.assertRaisesRegex(ValueError, "must be greater"):
                validate_release_progression(
                    repo_root,
                    properties,
                    same_code_identity,
                    "a" * 40,
                )

    def test_rejects_version_older_than_latest_reachable_stable(self) -> None:
        properties = self.write_properties(version_name='"1.0.8"', version_code="9")
        identity = resolve_stable_identity(properties, "v1.0.8")
        with patch(
            "validate_stable_build.run_git",
            return_value="v1.0.7\nv1.0.9\n",
        ):
            with self.assertRaisesRegex(ValueError, "must be newer"):
                validate_release_progression(
                    properties.parent,
                    properties,
                    identity,
                    "a" * 40,
                )

    def test_rejects_orphaned_stable_tags_instead_of_silent_none(self) -> None:
        properties = self.write_properties(version_name='"1.1.0"', version_code="10")
        identity = resolve_stable_identity(properties, "v1.1.0")
        with patch("validate_stable_build.run_git", return_value=""), patch(
            "release_context.run_git",
            side_effect=["", "v1.0.8\nv1.0.9\n"],
        ):
            with self.assertRaisesRegex(ValueError, "祖先"):
                validate_release_progression(
                    properties.parent,
                    properties,
                    identity,
                    "a" * 40,
                )


class VerifyReleaseApkTest(unittest.TestCase):
    def test_normalizes_colon_separated_uppercase_fingerprint(self) -> None:
        colon_separated = ":".join(
            CERTIFICATE_SHA256.upper()[index : index + 2]
            for index in range(0, len(CERTIFICATE_SHA256), 2)
        )
        self.assertEqual(CERTIFICATE_SHA256, normalize_sha256(colon_separated))

    def test_rejects_invalid_fingerprint_text(self) -> None:
        with self.assertRaisesRegex(ReleaseApkValidationError, "invalid characters"):
            normalize_sha256(f"sha256={CERTIFICATE_SHA256}")

    def test_parses_release_badging(self) -> None:
        identity = parse_aapt_badging(
            "package: name='com.example.module' versionCode='12' "
            "versionName='1.2.3-alpha.4' platformBuildVersionName=''\n"
            "sdkVersion:'27'\n"
        )
        self.assertEqual("com.example.module", identity.package_name)
        self.assertEqual("1.2.3-alpha.4", identity.version_name)
        self.assertEqual("12", identity.version_code)
        self.assertFalse(identity.debuggable)

    def test_detects_debuggable_badging(self) -> None:
        identity = parse_aapt_badging(
            "package: name='com.example.module' versionCode='12' versionName='1.2.3'\n"
            "application-debuggable\n"
        )
        self.assertTrue(identity.debuggable)

    def test_parses_signers(self) -> None:
        output = (
            "Signer #1 certificate DN: CN=Release\n"
            f"Signer #1 certificate SHA-256 digest: {CERTIFICATE_SHA256}\n"
        )
        self.assertEqual(CERTIFICATE_SHA256, parse_single_signer_sha256(output))
        scheme_output = (
            f"V2 Signer: certificate SHA-256 digest: {CERTIFICATE_SHA256}\n"
            f"V3.0 Signer: certificate SHA-256 digest: {CERTIFICATE_SHA256}\n"
            f"V2 Signer: public key SHA-256 digest: {'a' * 64}\n"
        )
        self.assertEqual(CERTIFICATE_SHA256, parse_single_signer_sha256(scheme_output))

        multi = (
            f"Signer #1 certificate SHA-256 digest: {CERTIFICATE_SHA256}\n"
            f"Signer #2 certificate SHA-256 digest: {'f' * 64}\n"
        )
        with self.assertRaisesRegex(
            ReleaseApkValidationError, "exactly one APK signer certificate"
        ):
            parse_single_signer_sha256(multi)

    def test_validates_release_identity_and_writes_provenance(self) -> None:
        identity = ApkIdentity("com.example.module", "1.2.3", "12", False)
        actual = validate_release_identity(
            identity,
            CERTIFICATE_SHA256,
            expected_package="com.example.module",
            expected_version_name="1.2.3",
            expected_version_code="12",
            expected_cert_sha256=CERTIFICATE_SHA256.upper(),
        )
        self.assertEqual(CERTIFICATE_SHA256, actual)

        debug_identity = ApkIdentity("com.example.module", "1.2.3", "12", True)
        with self.assertRaisesRegex(ReleaseApkValidationError, "debuggable"):
            validate_release_identity(
                debug_identity,
                CERTIFICATE_SHA256,
                expected_package="com.example.module",
                expected_version_name="1.2.3",
                expected_version_code="12",
                expected_cert_sha256=CERTIFICATE_SHA256,
            )

        with tempfile.TemporaryDirectory() as directory:
            output_path = Path(directory) / "github-output.txt"
            write_github_output(output_path, identity, CERTIFICATE_SHA256)
            content = output_path.read_text(encoding="utf-8")
        self.assertIn("apk_package_name=com.example.module\n", content)
        self.assertIn("apk_debuggable=false\n", content)
        self.assertIn(f"apk_signer_certificate_sha256={CERTIFICATE_SHA256}\n", content)


if __name__ == "__main__":
    unittest.main()

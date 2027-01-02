#!/usr/bin/env python3
"""Guard the public release contract without Android builds or credentials."""
from pathlib import Path
import re
import unittest
import xml.etree.ElementTree as ET
from neutral_palette import self_test as neutral_self_test
from system_palette import self_test as system_palette_self_test
from release_notes import validate as validate_release_notes, self_test as release_notes_self_test
import tempfile
import textwrap
import subprocess

ROOT = Path(__file__).resolve().parents[2]

class PublicReleaseContract(unittest.TestCase):
    def test_curated_release_notes_all_channels(self):
        release_notes_self_test()
        text = (ROOT / "RELEASE_NOTES.md").read_text()
        experimental = validate_release_notes(text, "experimental")
        stable = validate_release_notes(text, "stable")
        self.assertGreaterEqual(len(experimental.splitlines()), 3)
        self.assertGreaterEqual(len(stable.splitlines()), 3)
        self.assertNotEqual(experimental, stable)
        workflow = (ROOT / ".github/workflows/build.yml").read_text()
        self.assertIn("python3 .github/scripts/release_notes.py RELEASE_NOTES.md", workflow)
        self.assertIn("### What's new", workflow)
        self.assertNotIn("changes=$(git log", workflow)
        self.assertIn("release-notes.md", workflow)

    def test_neutral_frame_rejects_navy_and_light(self):
        neutral_self_test()

    def test_system_palette_frame_requires_real_control_color(self):
        system_palette_self_test()

    def test_framework_window_respects_night_mode(self):
        res = ROOT / "app/src/main/res"
        day = ET.parse(res / "values/themes.xml").getroot().find("style")
        night = ET.parse(res / "values-night/themes.xml").getroot().find("style")
        self.assertEqual(day.get("name"), "Theme.PixelCast")
        self.assertEqual(night.get("name"), day.get("name"))
        self.assertIn("Light.NoActionBar", day.get("parent"))
        self.assertNotIn("Light.", night.get("parent"))
        roles = {item.get("name"): item.text for item in night.findall("item")}
        self.assertEqual(roles["android:windowBackground"], "@color/n2k02_window_background")
        light_roles = {item.get("name"): item.text for item in day.findall("item")}
        self.assertEqual(light_roles["android:windowBackground"], "@color/n2k02_window_background")
        self.assertEqual(light_roles["android:colorAccent"], "@color/n2k02_control_accent")
        self.assertEqual(roles["android:statusBarColor"], "@color/n2k02_surface")
        self.assertEqual(roles["android:navigationBarColor"], "@color/n2k02_surface_container")
        self.assertEqual(roles["android:colorAccent"], "@color/n2k02_control_accent")
        self.assertEqual(roles["android:windowLightStatusBar"], "false")
        # The dark parent defaults to light navigation icons. API 26 must not
        # reference the API 27-only windowLightNavigationBar attribute.
        self.assertNotIn("android:windowLightNavigationBar", roles)

    def test_token_free_source(self):
        for p in (ROOT / '.github/workflows').glob('*.yml'):
            source = p.read_text()
            self.assertNotIn('secrets.ANDROID_DISTRIBUTION_TOKEN', source, str(p))
            self.assertNotIn('publish-distribution.sh', source, str(p))
        self.assertFalse((ROOT / '.github/scripts/publish-distribution.sh').exists())

    def test_system_theme_pin_is_immutable(self):
        build = (ROOT / "app/build.gradle.kts").read_text()
        self.assertIn('val themeVersion = "0.1.0-exp-bbf520932885"', build)
        self.assertIn('val themeAarSha256 = "dcb9757972cdc9c35683446157456371b9269a3ceb307e1c4f830e2b3878b812"', build)
        self.assertIn('strictly(themeVersion)', build)
        self.assertIn('themeAarSha256', build)

    def test_actual_update_admission_and_signed_probe(self):
        app = ROOT / "app/src/main/java/com/pixelcast/app"
        gate = (app / "SessionAdmission.kt").read_text()
        updater = (app / "LiveUpdater.kt").read_text()
        self.assertNotIn('configureAutoInstall(', updater)
        self.assertIn('class UpdateApplication : Application()', gate)
        self.assertIn('fun reserveIdle()', gate)
        self.assertIn('fun dispatch(context: Context', gate)
        self.assertIn('stopSelf()', (app / "CastService.kt").read_text())
        self.assertIn('android:name=".UpdateApplication"', (ROOT / "app/src/main/AndroidManifest.xml").read_text())
        manifest = ET.parse(ROOT / "app/src/main/AndroidManifest.xml").getroot()
        ns = "{http://schemas.android.com/apk/res/android}"
        providers = [p for p in manifest.findall("application/provider") if p.get(ns+"name")=="rikka.shizuku.ShizukuProvider"]
        self.assertEqual(providers, [])
        build = (ROOT / "app/build.gradle.kts").read_text()
        self.assertNotIn('dev.rikka.shizuku:provider', build)
        self.assertIn('SessionAdmission.manualIdle()', updater)
        for path in app.rglob("*.kt"):
            source = path.read_text()
            for retired in ("configureAutoInstall(", "UpdateAutoInstallGuard", "UpdateAutoInstallLease", "autoInstallRunning"):
                self.assertNotIn(retired, source, str(path))
        self.assertIn("verify-shizuku-provider.py", (ROOT / ".github/workflows/build.yml").read_text())
        subprocess.run(["python3", str(ROOT / ".github/scripts/verify-shizuku-provider.py"), "--self-test"], check=True)
        self.assertIn('auto-update-admission-smoke.sh', (ROOT / ".github/workflows/emulator-check.yml").read_text())
        probe = (ROOT / ".github/scripts/UpdateProbe.java").read_text()
        self.assertIn("Actual service/room admission did not block install", probe)
        self.assertIn("Pending service start had an idle race", probe)
        self.assertIn("Installer could not reserve after real teardown", probe)

    def test_runtime_uses_public_release_adapter(self):
        build = (ROOT / 'app/build.gradle.kts').read_text()
        versions = re.findall(r'\bimplementation\(\x22dev\.n2k02:updater:([^\x22]+)\x22\)', build)
        self.assertTrue(versions)
        self.assertEqual(set(versions), {'0.1.0-exp-3de2e7f2c331'})
        self.assertIn('"updater" to "0.1.0-exp-3de2e7f2c331"', build)
        self.assertIn('listOf("debugCompileClasspath", "debugRuntimeClasspath", "releaseCompileClasspath", "releaseRuntimeClasspath")', build)
        self.assertIn('dependsOn(verifyComposeMaterial3RuntimeAbi)', build)
        for p in (ROOT / 'app/src').rglob('*.kt'):
            if '/test/' not in str(p):
                self.assertNotIn('publishedSource = PublishedUpdateSource(', p.read_text(), str(p))

    def test_optional_arne_lan_package_is_pinned_and_host_fixture_test_only(self):
        build = (ROOT / 'app/build.gradle.kts').read_text()
        settings = (ROOT / 'settings.gradle.kts').read_text()
        self.assertRegex(build, r'val arneLanVersion = "0\.1\.0-exp-[0-9a-f]{12}"')
        self.assertRegex(build, r'val arneLanAarSha256 = "[0-9a-f]{64}"')
        self.assertRegex(build, r'val arneLanHostSha256 = "[0-9a-f]{64}"')
        self.assertIn('implementation("dev.n2k02:networkcore-lan:$arneLanVersion")', build)
        self.assertNotRegex(build, r'implementation\("dev\.n2k02:networkcore:')
        self.assertNotRegex(build, r'implementation\("dev\.n2k02:networkcore-lan-host-')
        self.assertIn('detachedConfiguration(dependency)', build)
        self.assertIn('sha256ArneLan(artifact) == arneLanAarSha256', build)
        self.assertIn('dependsOn(verifyArneLanArtifact)', build)
        self.assertIn('sha256ArneLan(fixture) == arneLanHostSha256', build)
        self.assertIn('dependsOn(unpackArneLanHost)', build)
        self.assertIn('jvmArgs("-Xcheck:jni")', build)
        self.assertIn('"networkcore-lan" to arneLanVersion', build)
        self.assertIn('"n2k02NetworkCore" to "networkcore-lan"', settings)
        self.assertIn('"n2k02NetworkCore" to "networkcore-lan-host-linux-x86_64"', settings)
        self.assertFalse((ROOT / 'rust/http-range').exists(), "removed duplicate native parser")
        for p in (ROOT / '.github/workflows').glob('*.yml'):
            self.assertNotIn('./.github/actions/setup-rust', p.read_text(), str(p))

    def test_exact_experimental_updater_guard_and_immutable_aar(self):
        build = (ROOT / 'app/build.gradle.kts').read_text()
        self.assertIn('if (version == "0.1.0-exp-3de2e7f2c331") return@forEach', build)
        self.assertIn('"updater:0.1.0-exp-3de2e7f2c331" to "e43e422e92539bf870eb2dd0bd4e2c20a121e082e5e4bb79f49e06c5e6b4451f"', build)
        self.assertIn('if (name.endsWith("RuntimeClasspath"))', build)
        self.assertIn('resolution.allDependencies.filterIsInstance<org.gradle.api.artifacts.result.ResolvedDependencyResult>()', build)
        self.assertIn('parent.name == "updater"', build)
        self.assertIn('selected.version == networkCoreVersion', build)
        self.assertIn('298842d3409e41eabb88a9b21e39bf59fed641d81588f48f4f8a75f93d39d8ed', build)
        self.assertIn('dependsOn(verifyExperimentalUpdaterArtifact)', build)
        self.assertIn('"n2k02NetworkCore" to "networkcore-updater"', (ROOT / 'settings.gradle.kts').read_text())
        self.assertIn('substitute(module("dev.n2k02:networkcore:$networkCoreVersion"))', build)
        self.assertIn('.using(module("dev.n2k02:networkcore-updater:$networkCoreVersion"))', build)
        self.assertIn('requested.version == networkCoreVersion', build)
        self.assertIn('selected.name == "networkcore-updater"', build)
        self.assertIn('check(resolved.none { it.group == "dev.n2k02" && it.name == "networkcore" })', build)
        self.assertNotIn('e2e1f938e16e81935f5ccb5c806e668531d63beed0df3abc8ba0ce0b1539f66a', build)
        self.assertIn('verify-networkcore-apk.py', (ROOT / '.github/workflows/build.yml').read_text())
        self.assertIn('verify-networkcore-apk.py', (ROOT / '.github/workflows/emulator-check.yml').read_text())
        guard = (ROOT / '.github/workflows/updater-version-guard.yml').read_text()
        code = textwrap.dedent(guard.split("python3 - <<'PY'\n", 1)[1].rsplit("\n          PY", 1)[0])
        for version, allowed in (("0.1.0-exp-3de2e7f2c331", True), ("0.1.54", True),
                                 ("0.1.0-exp-11a68d0c2f74", False), ("0.1.18", False), ("0.1.+", False),
                                 ("0.1.0-exp-a75ac468a5bf", False), ("0.1.0-exp-15094e780544", False), ("0.1.0-exp-000000000000", False), ("0.1.54-rc1", False)):
            with self.subTest(version=version), tempfile.TemporaryDirectory() as tmp:
                project = Path(tmp) / "app"
                project.mkdir()
                (project / "build.gradle.kts").write_text(build.replace("0.1.0-exp-3de2e7f2c331", version, 1))
                result = subprocess.run(["python3", "-c", code], cwd=tmp, capture_output=True, text=True)
                self.assertEqual(result.returncode == 0, allowed, result.stdout + result.stderr)

    def test_speech_rust_native_build_and_real_recognition_gate(self):
        build = (ROOT / 'app/build.gradle.kts').read_text()
        self.assertIn('dependsOn(buildRustSpeech)', build)
        self.assertIn('dependsOn(unpackArneLanHost)', build)
        self.assertIn('dependsOn(buildRustSpeechHost)', build)
        self.assertIn('speechHostOutput.get().asFile.resolve("release").absolutePath', build)
        self.assertIn('libn2k02_speech_pcm.so', (ROOT / '.github/scripts/verify-networkcore-apk.py').read_text())
        self.assertIn('actual Rust integer PCM resampler used', (ROOT / '.github/scripts/emulator_check.py').read_text())
        self.assertIn('1.101.0', (ROOT / 'rust/speech-pcm/rust-toolchain.toml').read_text())
        self.assertTrue((ROOT / 'rust/speech-pcm/Cargo.lock').is_file())
        self.assertIn('./.github/actions/setup-speech-rust', (ROOT / '.github/workflows/build.yml').read_text())
        self.assertIn('./.github/actions/setup-speech-rust', (ROOT / '.github/workflows/emulator-check.yml').read_text())

    def test_real_updater_screen_and_settings_return_gate(self):
        smoke = (ROOT / '.github/scripts/emulator_check.py').read_text()
        for required in ('see("Installed", 30)', 'see("1.0 (build 10)", 30)',
                         'see("Experimental updates", 30)', 'see("Continue where you left off")'):
            self.assertIn(required, smoke)

    def test_stable_has_one_automatic_trigger(self):
        build = (ROOT / '.github/workflows/build.yml').read_text()
        events = re.search(r'(?m)^on:\n((?:[ \t].*\n)+)', build).group(1)
        self.assertEqual(
            set(re.findall(r'(?m)^  (\w+):', events)),
            {'push', 'pull_request', 'workflow_dispatch'},
        )
        self.assertRegex(events, r'(?m)^  push:\n    branches: \[\s*main\s*\]$')
        self.assertRegex(
            events, r'(?m)^    types: \[opened, synchronize, reopened\]$'
        )
        self.assertNotIn('pull_request_target', build)
        self.assertIn(
            "github.event_name != 'pull_request' || "
            "github.event.pull_request.head.repo.full_name == github.repository",
            build,
        )

    def test_dependabot_cannot_enter_signing_lane(self):
        build = (ROOT / '.github/workflows/build.yml').read_text()
        self.assertRegex(build, r"(?m)^permissions:\n  contents: read$")
        self.assertRegex(build, r"(?m)^    permissions:\n      contents: write$")
        condition = re.search(r"(?m)^    if: >-\n((?:^      .*\n)+)", build)
        self.assertIsNotNone(condition)
        self.assertEqual(
            ' '.join(condition.group(1).split()),
            "github.event_name != 'pull_request' || "
            "github.event.pull_request.head.repo.full_name == github.repository && "
            "github.actor != 'dependabot[bot]' && "
            "github.event.pull_request.user.login != 'dependabot[bot]' && "
            "!startsWith(github.event.pull_request.head.ref, 'dependabot/')",
        )
        self.assertIn(
            "- name: Publish signed experimental APK to source PR release\n"
            "        if: github.event_name == 'pull_request' && github.head_ref != 'experimental-dependabot-validation'",
            build,
        )
        validation = (ROOT / '.github/workflows/validate-pr.yml').read_text()
        self.assertIn('pull_request:', validation)
        self.assertIn('contents: read', validation)
        self.assertNotIn('contents: write', validation)
        self.assertNotIn('SIGNING_PASSPHRASE', validation)
        self.assertNotIn('apksigner', validation)
        for task in ('testDebugUnitTest', 'lintDebug', 'assembleDebug'):
            self.assertIn(task, validation)

    def test_both_channels_keep_real_version_metadata(self):
        workflows = [p.read_text() for p in (ROOT / '.github/workflows').glob('*.yml')]
        publishers = [t for t in workflows if '--notes-file release-notes.md' in t or 'body_path: release-notes.md' in t]
        self.assertTrue(publishers)
        for t in publishers:
            self.assertIn('Version code:', t)
            self.assertIn('--prerelease', t)
            self.assertIn('--latest=false', t)
            self.assertRegex(t, r'(make_latest: true|--latest[)\s])')

if __name__ == '__main__':
    unittest.main()

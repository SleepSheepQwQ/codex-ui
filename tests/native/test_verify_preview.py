"""Exercise the preview gate without requiring a local Android SDK."""

import subprocess
import unittest
from unittest.mock import call, patch

from verify_preview import BEGIN, END, verify

APP = """<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    package="dev.codexui.preview.instant">
    <application android:label="Codex UI Instant">
        <activity android:name="dev.codexui.MainActivity" android:exported="true">
            <intent-filter>
                <action android:name="android.intent.action.MAIN"/>
                <category android:name="android.intent.category.LAUNCHER"/>
            </intent-filter>
        </activity>
    </application>
</manifest>"""
TEST = """<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    package="dev.codexui.preview.instant.test">
    <instrumentation android:targetPackage="dev.codexui.preview.instant"/>
</manifest>"""
CERT = f"{BEGIN}\nYWJj\n{END}\n"
OTHER = f"{BEGIN}\nZGVm\n{END}\n"


class PreviewTest(unittest.TestCase):
    def check_pair(self, *responses):
        with patch("subprocess.check_output", side_effect=responses) as run:
            verify("analyzer", "apksigner", "app.apk", "test.apk")
            return run.call_args_list

    def test_same_cert_with_different_labels_wrapping_and_sdk_ranges(self):
        calls = self.check_pair(APP, TEST, "Signer #1\n" + CERT,
                                "Signer (SDK 26-32)\n" + CERT + CERT.replace("YWJj", "YW\r\nJj"))
        self.assertEqual(calls, [
            call(["analyzer", "manifest", "print", "app.apk"]),
            call(["analyzer", "manifest", "print", "test.apk"]),
            call(["apksigner", "verify", "--print-certs-pem", "app.apk"], text=True),
            call(["apksigner", "verify", "--print-certs-pem", "test.apk"], text=True),
        ])

    def test_ambiguous_or_missing_certificates(self):
        for report in ("", CERT + OTHER, CERT + BEGIN, CERT + END,
                       CERT.replace("YWJj", ""), CERT.replace("YWJj", "YW!Jj")):
            with self.subTest(report=report), self.assertRaisesRegex(SystemExit, "app.apk"):
                self.check_pair(APP, TEST, report, CERT)

    def test_mismatched_certificates(self):
        with self.assertRaisesRegex(SystemExit, "different signing certificates"):
            self.check_pair(APP, TEST, CERT, OTHER)

    def test_failed_signature_verification(self):
        with self.assertRaises(subprocess.CalledProcessError):
            self.check_pair(APP, TEST, CERT, subprocess.CalledProcessError(1, "apksigner", CERT))

    def test_wrong_app_or_split_launcher_filter(self):
        for app in (APP.replace(".preview.instant", ""), APP.replace(".instant", ""),
                    APP.replace(".instant", ".markdown"), APP.replace(" UI Instant", " UI Markdown"),
                    APP.replace("true", "false"), APP.replace("MainActivity", "OtherActivity"),
                    APP.replace("<category", "</intent-filter><intent-filter><category")):
            with self.subTest(app=app), self.assertRaises(SystemExit):
                self.check_pair(app, TEST)

    def test_wrong_or_ambiguous_instrumentation(self):
        for tests in (TEST.replace(".test", ".other"), TEST.replace('.instant"', '"'),
                      TEST.replace("<instrumentation", "<instrumentation/><instrumentation")):
            with self.subTest(tests=tests), self.assertRaises(SystemExit):
                self.check_pair(APP, tests)

    def test_agentfix_profile_checks_its_own_pair(self):
        app = APP.replace(".preview.instant", ".preview.agentfix").replace("UI Instant", "UI Agent Fix")
        tests = TEST.replace(".preview.instant", ".preview.agentfix")
        with patch("subprocess.check_output", side_effect=[app, tests, CERT, CERT]):
            verify("analyzer", "apksigner", "app.apk", "test.apk", "agentfix")

    def test_agentfix_rejects_instant_artifacts(self):
        with patch("subprocess.check_output", return_value=APP), self.assertRaises(SystemExit):
            verify("analyzer", "apksigner", "app.apk", "test.apk", "agentfix")

    def test_agentfix_rejects_wrong_label_or_target(self):
        app = APP.replace(".preview.instant", ".preview.agentfix").replace("UI Instant", "UI Agent Fix")
        tests = TEST.replace(".preview.instant", ".preview.agentfix")
        for application, instrumentation in (
            (app.replace("UI Agent Fix", "UI Instant"), tests),
            (app, tests.replace('targetPackage="dev.codexui.preview.agentfix"',
                                'targetPackage="dev.codexui.preview.instant"')),
        ):
            with self.subTest(application=application, instrumentation=instrumentation):
                with patch("subprocess.check_output", side_effect=[application, instrumentation]):
                    with self.assertRaises(SystemExit):
                        verify("analyzer", "apksigner", "app.apk", "test.apk", "agentfix")

    def test_unknown_profile_is_rejected_before_tools_run(self):
        with patch("subprocess.check_output") as run, self.assertRaises(SystemExit):
            verify("analyzer", "apksigner", "app.apk", "test.apk", "production")
        run.assert_not_called()


if __name__ == "__main__":
    unittest.main(buffer=True)

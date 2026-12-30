"""Exercise the preview gate without requiring a local Android SDK."""

import subprocess
import unittest
from unittest.mock import call, patch

from verify_preview import BEGIN, END, verify

APP = """<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    package="dev.codexui.preview.perf">
    <application android:label="Codex UI Perf">
        <activity android:name="dev.codexui.MainActivity" android:exported="true">
            <intent-filter>
                <action android:name="android.intent.action.MAIN"/>
                <category android:name="android.intent.category.LAUNCHER"/>
            </intent-filter>
        </activity>
    </application>
</manifest>"""
TEST = """<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    package="dev.codexui.preview.perf.test">
    <instrumentation android:targetPackage="dev.codexui.preview.perf"/>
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
        for app in (APP.replace(".preview.perf", ""), APP.replace(".perf", ""),
                    APP.replace(".perf", ".chat"), APP.replace(".perf", ".settings"),
                    APP.replace(" UI Perf", " UI Chat"),
                    APP.replace("true", "false"), APP.replace("MainActivity", "OtherActivity"),
                    APP.replace("<category", "</intent-filter><intent-filter><category")):
            with self.subTest(app=app), self.assertRaises(SystemExit):
                self.check_pair(app, TEST)

    def test_debuggable_preview_is_rejected(self):
        with self.assertRaisesRegex(SystemExit, "debuggable"):
            self.check_pair(APP.replace("<application ", '<application android:debuggable="true" '), TEST)

    def test_wrong_or_ambiguous_instrumentation(self):
        for tests in (TEST.replace(".test", ".other"), TEST.replace('.perf"', '"'),
                      TEST.replace('.perf"', '.chat"'), TEST.replace('.perf"', '.settings"'),
                      TEST.replace("<instrumentation", "<instrumentation/><instrumentation")):
            with self.subTest(tests=tests), self.assertRaises(SystemExit):
                self.check_pair(APP, tests)


if __name__ == "__main__":
    unittest.main(buffer=True)

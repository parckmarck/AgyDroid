"""Offline regression tests for the Git and APK version release gates."""

import json
from pathlib import Path
import runpy
import tempfile
import unittest

GATES = runpy.run_path(str(Path(__file__).with_name("verify-apk-release-gates.py")))


class ReleaseGatesTest(unittest.TestCase):
    def test_tracked_files(self):
        check = GATES["verify_tracked_files"]
        allowed = (b"app/src/main/assets/shims/agy\0config/upstream-assets.lock.env\0"
                   b"app/src/main/jniLibs/arm64-v8a/.gitkeep\0.env.example\0")
        check(allowed)
        for path in ("implementation_plan.md", "local.properties", "sub/release.JKS", "sub/a.keystore",
                     "signing/b.p12", "a\nb.pfx", "app/src/main/assets/agy", "app/src/main/assets/bin/agy",
                     "test.SHA256", "test.key", "test.pkcs12", "test.p8", ".env", "sub/.env.local",
                     "keystore.properties", "signing.properties", "dist/output.apk", "release-artifacts/out",
                     "app/src/main/assets/bootstrap-aarch64.zip", "app/src/main/assets/cacert.pem",
                     "app/src/main/jniLibs/arm64-v8a/libproot.so"):
            with self.subTest(path=path), self.assertRaises(ValueError):
                check(allowed + path.encode() + b"\0")
        for invalid in (b"", b"partial output"):
            with self.assertRaises(ValueError):
                check(invalid)

    def test_version_must_match_the_specific_apk(self):
        with tempfile.TemporaryDirectory() as directory:
            apk = Path(directory) / "app-release.apk"
            metadata = apk.with_name("output-metadata.json")
            entry = {"outputFile": apk.name, "versionCode": 2, "versionName": "1.0.0"}
            other = dict(entry, outputFile="app-debug.apk")

            def verify(elements, expected="1.0.0"):
                metadata.write_text(json.dumps({"elements": elements}), encoding="utf-8")
                GATES["verify_version"](apk, expected)

            verify([other, entry])
            verify([dict(entry, versionCode=3)], None)
            for elements in ([other], [entry, entry], [other, dict(entry, versionName="1.0.1")]):
                with self.subTest(elements=elements), self.assertRaises(ValueError):
                    verify(elements)
            for code in (None, -1, 0, 1, True, 2.0, "2"):
                with self.subTest(code=code), self.assertRaisesRegex(ValueError, "versionCode"):
                    verify([dict(entry, versionCode=code)])
            with self.assertRaisesRegex(ValueError, "versionName"):
                verify([entry], "v1.0.0")
            with self.assertRaisesRegex(ValueError, "versionName"):
                verify([dict(entry, versionName="")], None)

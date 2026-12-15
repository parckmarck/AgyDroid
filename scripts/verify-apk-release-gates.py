"""Check packaged runtime inputs and exact R8 class mappings before distributing APKs."""

import argparse
import hashlib
import json
from pathlib import Path
import shlex
import sys
import zipfile

ROOT = Path(__file__).resolve().parents[1]
APP = ROOT / "app/src/main"
SHIMS = {"agy", "proot-launch", "termux-open", "termux-open-url", "xdg-open"}
ASSETS = {"assets/bootstrap-aarch64.zip", "assets/cacert.pem"} | {"assets/shims/" + s for s in SHIMS}
LIBS = {"lib/arm64-v8a/" + s for s in (
    "libandroid-shmem.so", "libproot-loader.so", "libproot.so", "libtalloc.so",
    "libtermux.so", "libandroidx.graphics.path.so",
)}
PROFILES = {"assets/dexopt/baseline.prof", "assets/dexopt/baseline.profm"}
STAGED_LIBS = {"libproot.so", "libproot-loader.so", "libandroid-shmem.so", "libtalloc.so"}


def verify_tracked_files(raw):
    """Read NUL-separated paths from git ls-files -z, including paths with newlines."""
    if not raw or not raw.endswith(b"\0"):
        raise ValueError("Expected nonempty output from git ls-files -z")
    for entry in raw[:-1].split(b"\0"):
        path = entry.decode("utf-8", errors="surrogateescape").lower()
        name = path.rsplit("/", 1)[-1]
        if (name in {"implementation_plan.md", "local.properties", "keystore.properties", "signing.properties"}
                or name.endswith((".jks", ".keystore", ".p12", ".pfx", ".key", ".pkcs12", ".p8", ".sha256"))
                or name == ".env" or (name.startswith(".env.") and name != ".env.example")
                or path.startswith(("dist/", "release-artifacts/"))
                or path in {"app/src/main/assets/agy", "app/src/main/assets/bin/agy",
                            "app/src/main/assets/bootstrap-aarch64.zip", "app/src/main/assets/cacert.pem"}
                or (path.startswith("app/src/main/jnilibs/") and name.endswith(".so"))):
            raise ValueError(f"Forbidden tracked file: {path!r}")


def verify_version(path, expected_version_name=None):
    path = Path(path)
    metadata = json.loads(path.with_name("output-metadata.json").read_text(encoding="utf-8"))
    matches = [item for item in metadata["elements"] if item.get("outputFile") == path.name]
    if len(matches) != 1:
        raise ValueError(f"{path}: expected exactly one matching APK metadata entry")
    name, code = matches[0].get("versionName"), matches[0].get("versionCode")
    if not isinstance(name, str) or not name.strip() or (expected_version_name is not None and name != expected_version_name):
        raise ValueError(f"{path}: versionName {name!r} does not match expected {expected_version_name!r}")
    if type(code) is not int or code < 2:
        raise ValueError(f"{path}: versionCode must be an integer >= 2, got {code!r}")
    print(f"{path}: versionName={name}, versionCode={code}")


def verify_apk(path, expected_version_name=None):
    verify_version(path, expected_version_name)
    lock = dict(token.split("=", 1) for token in shlex.split(
        (ROOT / "config/upstream-assets.lock.env").read_text(encoding="utf-8"), comments=True))
    with zipfile.ZipFile(path) as apk:
        names = [n for n in apk.namelist() if not n.endswith("/")]
        runtime = {n for n in names if n.startswith(("assets/", "lib/"))}
        if len(names) != len(set(names)) or runtime - PROFILES != ASSETS | LIBS:
            raise ValueError(f"{path}: duplicate entries or unexpected runtime inventory: "
                             f"{(runtime - PROFILES) ^ (ASSETS | LIBS)}")
        if not apk.read("assets/shims/agy").startswith(b"#!/system/bin/sh\n"):
            raise ValueError(f"{path}: agy must be the terminal shell wrapper")
        for name in ASSETS:
            if apk.read(name) != (APP / name).read_bytes():
                raise ValueError(f"{path}: {name} differs from the staged input")
        for name, key in (("bootstrap-aarch64.zip", "TERMUX_BOOTSTRAP_SHA256"), ("cacert.pem", "CURL_CACERT_SHA256")):
            if hashlib.sha256(apk.read("assets/" + name)).hexdigest() != lock[key]:
                raise ValueError(f"{path}: {name} differs from the pinned SHA-256")
        for name in STAGED_LIBS:
            if apk.read("lib/arm64-v8a/" + name) != (APP / "jniLibs/arm64-v8a" / name).read_bytes():
                raise ValueError(f"{path}: {name} differs from the staged library")
        if any(Path(n).name.lower() in {"agy", "antigravity"} and n != "assets/shims/agy" for n in names):
            raise ValueError(f"{path}: unexpected CLI binary")


def verify_mapping(path):
    required = {"com.termux.terminal.JNI", "moe.shizuku.server.IShizukuService$Stub",
                "rikka.shizuku.Shizuku", "io.evanescia.agydroid.core.device.service.AgyAccessibilityService"}
    required.update("io.evanescia.agydroid.core.device.driver." + name for name in
                    ("ShizukuShellUserService", "PrivilegedClipboardHelper", "PrivilegedUiTreeDumper"))
    # Serializable enums don't generate a dedicated $$serializer class.
    required.update({"io.evanescia.agydroid.core.runtime.ThirdPartyProtocol",
                     "io.evanescia.agydroid.core.runtime.AgyBinaryManager$SourceTrustLevel"})
    for module in ("acp", "mcp-host", "runtime"):
        # Use the release compiler output, not mapping.txt itself, as the model inventory.
        classes = ROOT / "core" / module / "build/tmp/kotlin-classes/release"
        models = {p.relative_to(classes).as_posix()[:-6].replace("/", ".")
                  for p in classes.rglob("*$$serializer.class")}
        if not models:
            raise ValueError(f"No compiled serializers under {classes}")
        required.update(models)
        required.update(s.removesuffix("$$serializer") for s in models)
    with open(path, encoding="utf-8") as mapping:
        for line in mapping:
            if line.startswith((" ", "#")):
                continue
            name, _, target = line.rstrip().partition(" -> ")
            if target == name + ":":
                required.discard(name)
    if required:
        raise ValueError(f"Missing or renamed R8 entry points: {sorted(required)}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check-tracked-files", action="store_true", help="Check git ls-files -z from stdin only")
    parser.add_argument("--expected-version-name", help="Required APK versionName, without the tag prefix")
    parser.add_argument("paths", nargs="*", metavar="PATH", help="mapping.txt followed by one or more APKs")
    args = parser.parse_args()
    if args.check_tracked_files:
        if args.paths or args.expected_version_name is not None:
            parser.error("--check-tracked-files cannot be combined with APK checks")
        verify_tracked_files(sys.stdin.buffer.read())
        return
    if len(args.paths) < 2:
        parser.error("expected mapping.txt and one or more APKs")
    verify_mapping(args.paths[0])
    for apk_path in args.paths[1:]:
        verify_apk(apk_path, args.expected_version_name)
    print("Verified APK versions, R8 entry points, serializers and packaged runtime inventory.")


if __name__ == "__main__":
    main()

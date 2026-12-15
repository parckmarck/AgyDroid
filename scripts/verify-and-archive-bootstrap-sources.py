#!/usr/bin/env python3
"""
Verifies 100% package/version coverage between app/src/main/assets/bootstrap-aarch64.zip
(var/lib/dpkg/status), the pinned termux-packages snapshot tarball, and
config/bootstrap-packages-sources.lock.tsv, then downloads (or reuses SHA-256-verified
cached copies) and verifies all upstream source tarballs and patches.
"""

import concurrent.futures
import hashlib
import os
import re
import shutil
import subprocess
import sys
import tarfile
import tempfile
import zipfile
from urllib.parse import parse_qs, urlparse

HEX64_RE = re.compile(r"^[0-9a-f]{64}$")
FLOATING_PATTERNS = ("/heads/", "/master.tar", "/main.tar")


def sha256_file(path: str) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def parse_dpkg_status_from_zip(zip_path: str) -> dict[str, str]:
    pkgs: dict[str, str] = {}
    with zipfile.ZipFile(zip_path, "r") as zf:
        status_names = [n for n in zf.namelist() if n.endswith("var/lib/dpkg/status")]
        if not status_names:
            raise RuntimeError(f"Missing var/lib/dpkg/status inside {zip_path}")
        raw = zf.read(status_names[0]).decode("utf-8")
    for stanza in raw.strip().split("\n\n"):
        if not stanza.strip():
            continue
        pkg = None
        ver = None
        installed = False
        for line in stanza.splitlines():
            if line.startswith("Package: "):
                pkg = line.split(": ", 1)[1].strip()
            elif line.startswith("Version: "):
                ver = line.split(": ", 1)[1].strip()
            elif line.startswith("Status: "):
                installed = line.split()[-1] == "installed"
        if pkg and ver and installed:
            pkgs[pkg] = ver
    return pkgs


def parse_lock_tsv(tsv_path: str) -> list[dict[str, str]]:
    rows: list[dict[str, str]] = []
    filenames = {"BOOTSTRAP_UPSTREAM_SHA256SUMS.txt"}
    with open(tsv_path, "r", encoding="utf-8") as f:
        for line_no, raw in enumerate(f, start=1):
            line = raw.rstrip("\r\n")
            if not line or line.startswith("#"):
                continue
            parts = line.split("\t")
            if len(parts) != 8:
                raise RuntimeError(f"Malformed TSV row at {tsv_path}:{line_no} (expected 8 columns, got {len(parts)})")
            recipe, binary_packages, dpkg_version, license_str, kind, filename, url, sha256 = parts
            for bad in FLOATING_PATTERNS:
                if bad in url:
                    raise RuntimeError(f"Floating branch URL forbidden in {tsv_path}:{line_no}: {url}")
            if kind in ("archive", "patch", "git-tag"):
                if not HEX64_RE.match(sha256):
                    raise RuntimeError(f"Missing/invalid 64-hex SHA-256 for {recipe} ({filename}) at {tsv_path}:{line_no}: {sha256}")
                if not filename or filename == "-" or not url or url == "-":
                    raise RuntimeError(f"Missing filename or URL for {recipe} at {tsv_path}:{line_no}")
                if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._+~-]*", filename) or filename.endswith(".part") or filename in filenames:
                    raise RuntimeError(f"Unsafe or duplicate archive filename at {tsv_path}:{line_no}: {filename}")
                filenames.add(filename)
            elif kind not in ("termux-inline", "ndk-prebuilt-permissive"):
                raise RuntimeError(f"Unknown source kind '{kind}' at {tsv_path}:{line_no}")
            rows.append(
                {
                    "recipe": recipe,
                    "binary_packages": binary_packages,
                    "dpkg_version": dpkg_version,
                    "license": license_str,
                    "kind": kind,
                    "filename": filename,
                    "url": url,
                    "sha256": sha256,
                }
            )
    if not rows:
        raise RuntimeError(f"Empty bootstrap source lockfile: {tsv_path}")
    return rows


def verify_dpkg_coverage(dpkg_pkgs: dict[str, str], rows: list[dict[str, str]]) -> None:
    locked_pkg_versions: dict[str, str] = {}
    for r in rows:
        for bpkg in [p.strip() for p in r["binary_packages"].split(",") if p.strip()]:
            prev = locked_pkg_versions.get(bpkg)
            if prev is not None and prev != r["dpkg_version"]:
                raise RuntimeError(f"Conflicting dpkg_version for {bpkg} in lockfile: {prev} vs {r['dpkg_version']}")
            locked_pkg_versions[bpkg] = r["dpkg_version"]

    missing = sorted(set(dpkg_pkgs.keys()) - set(locked_pkg_versions.keys()))
    if missing:
        raise RuntimeError(f"Bootstrap packages missing from source lockfile: {missing}")

    extra = sorted(set(locked_pkg_versions.keys()) - set(dpkg_pkgs.keys()))
    if extra:
        raise RuntimeError(f"Lockfile declares binary packages not present in bootstrap zip: {extra}")

    mismatched = []
    for pkg, actual_ver in sorted(dpkg_pkgs.items()):
        locked_ver = locked_pkg_versions[pkg]
        if actual_ver != locked_ver:
            mismatched.append(f"{pkg} (bootstrap={actual_ver}, lock={locked_ver})")
    if mismatched:
        raise RuntimeError(f"Bootstrap package version mismatch: {', '.join(mismatched)}")


def verify_termux_packages_tarball(tp_tar_path: str, rows: list[dict[str, str]]) -> None:
    with tarfile.open(tp_tar_path, "r:gz") as tf:
        names = [entry.name for entry in tf if entry.isfile()]

    rel_paths = set()
    for n in names:
        if "/" in n:
            rel_paths.add(n.split("/", 1)[1])
    if not any(p.startswith("packages/") for p in rel_paths):
        raise RuntimeError(f"termux-packages archive {tp_tar_path} does not contain packages/ directory")

    needed_recipes = sorted({r["recipe"] for r in rows})
    missing_recipes = [rcp for rcp in needed_recipes if f"packages/{rcp}/build.sh" not in rel_paths]
    if missing_recipes:
        raise RuntimeError(f"Recipes missing build.sh inside {tp_tar_path}: {missing_recipes}")


def fetch_git_tag_deterministic(url: str, dest_file: str, prefix_hint: str) -> None:
    # Format: git+https://host/repo#tag=<tag>&commit=<sha>&tree=<treesha>
    raw_url = url[4:] if url.startswith("git+") else url
    parsed = urlparse(raw_url)
    repo_url = f"{parsed.scheme}://{parsed.netloc}{parsed.path}"
    frag = parse_qs(parsed.fragment)
    tag = frag.get("tag", [None])[0]
    expected_commit = frag.get("commit", [None])[0]
    expected_tree = frag.get("tree", [None])[0]
    if not tag or not expected_commit or not expected_tree:
        raise RuntimeError(f"git-tag URL must pin tag, commit, and tree in fragment: {url}")

    work_dir = tempfile.mkdtemp(prefix="agydroid-git-src-")
    try:
        subprocess.run(["git", "init", "-q", work_dir], check=True)
        subprocess.run(["git", "-C", work_dir, "remote", "add", "origin", repo_url], check=True)
        subprocess.run(
            ["git", "-C", work_dir, "fetch", "--quiet", "--depth", "1", "origin", f"refs/tags/{tag}"],
            check=True,
        )
        actual_commit = subprocess.check_output(
            ["git", "-C", work_dir, "rev-parse", "FETCH_HEAD^{commit}"], text=True
        ).strip()
        actual_tree = subprocess.check_output(
            ["git", "-C", work_dir, "rev-parse", "FETCH_HEAD^{tree}"], text=True
        ).strip()
        if actual_commit != expected_commit:
            raise RuntimeError(f"Git commit mismatch for {repo_url}@{tag}: expected {expected_commit}, got {actual_commit}")
        if actual_tree != expected_tree:
            raise RuntimeError(f"Git tree mismatch for {repo_url}@{tag}: expected {expected_tree}, got {actual_tree}")

        raw_tar = dest_file + ".raw.tar"
        subprocess.run(
            [
                "git",
                "-C",
                work_dir,
                "-c",
                "tar.umask=0022",
                "archive",
                "--format=tar",
                f"--prefix={prefix_hint}/",
                actual_commit,
                "-o",
                raw_tar,
            ],
            check=True,
        )
        part_file = dest_file + ".part"
        with open(raw_tar, "rb") as fin, open(part_file, "wb") as fout:
            subprocess.run(["gzip", "-n", "-9"], stdin=fin, stdout=fout, check=True)
        os.remove(raw_tar)
        os.replace(part_file, dest_file)
    finally:
        shutil.rmtree(work_dir, ignore_errors=True)


def candidate_urls(primary_url: str) -> list[str]:
    """Returns ordered SHA-256-verified mirror candidates for a pinned archive/patch URL."""
    urls = [primary_url]
    prefix_fallbacks = (
        ("https://mirrors.kernel.org/gnu/", ("https://ftpmirror.gnu.org/", "https://ftp.gnu.org/gnu/")),
        ("https://deb.debian.org/debian/", ("https://mirrors.kernel.org/debian/",)),
        (
            "https://mirrors.dotsrc.org/gcrypt/",
            ("https://www.mirrorservice.org/sites/ftp.gnupg.org/gcrypt/", "https://www.gnupg.org/ftp/gcrypt/"),
        ),
        (
            "https://mirror.csclub.uwaterloo.ca/nongnu/",
            ("https://download-mirror.savannah.gnu.org/releases/", "https://nongnu.askapache.com/"),
        ),
        (
            "https://downloads.sourceforge.net/project/",
            ("https://master.dl.sourceforge.net/project/", "https://cfhcable.dl.sourceforge.net/project/"),
        ),
        (
            "https://ftp.osuosl.org/pub/blfs/conglomeration/libtirpc/",
            ("https://master.dl.sourceforge.net/project/libtirpc/libtirpc/1.3.8/",),
        ),
    )
    exact_fallbacks = {
        "https://deb.debian.org/debian/pool/main/d/dialog/dialog_1.3-20260721.orig.tar.gz": (
            "https://fossies.org/linux/misc/dialog-1.3-20260721.tgz",
        ),
        "https://fossies.org/linux/misc/file-5.48.tar.gz": (
            "https://astron.com/pub/file/file-5.48.tar.gz",
        ),
        "https://libbsd.freedesktop.org/releases/libmd-1.3.0.tar.xz": (
            "https://archive.hadrons.org/software/libmd/libmd-1.3.0.tar.xz",
        ),
    }
    for prefix, mirrors in prefix_fallbacks:
        if primary_url.startswith(prefix):
            suffix = primary_url[len(prefix):]
            for mirror in mirrors:
                urls.append(mirror + suffix)
    for mirror in exact_fallbacks.get(primary_url, ()):
        if mirror not in urls:
            urls.append(mirror)
    return urls


def fetch_and_verify_one(row: dict[str, str], dest_dir: str, cache_dir: str | None) -> tuple[str, str]:
    kind = row["kind"]
    if kind not in ("archive", "patch", "git-tag"):
        return row["recipe"], "SKIPPED_INLINE_OR_PERMISSIVE"

    filename = row["filename"]
    expected_sha = row["sha256"]
    url = row["url"]
    dest_path = os.path.join(dest_dir, filename)

    if os.path.isfile(dest_path) and sha256_file(dest_path) == expected_sha:
        return filename, expected_sha

    if cache_dir:
        cached_candidate = os.path.join(cache_dir, filename)
        if os.path.isfile(cached_candidate) and sha256_file(cached_candidate) == expected_sha:
            shutil.copy2(cached_candidate, dest_path)
            return filename, expected_sha

    part_path = f"{dest_path}.part.{os.getpid()}"
    if kind == "git-tag":
        prefix_map = {
            "libandroid-selinux": "libandroid-selinux-14.0.0_r11",
        }
        prefix_hint = prefix_map.get(row["recipe"], filename[:-7] if filename.endswith(".tar.gz") else row["recipe"])
        fetch_git_tag_deterministic(url, part_path, prefix_hint)
        actual_sha = sha256_file(part_path)
        if actual_sha != expected_sha:
            if os.path.exists(part_path):
                os.remove(part_path)
            raise RuntimeError(
                f"SHA-256 mismatch for {row['recipe']} ({filename}) from {url}: expected {expected_sha}, got {actual_sha}"
            )
    elif url.startswith("file://"):
        src_local = url[7:]
        if not os.path.isfile(src_local):
            raise RuntimeError(f"Missing local file source: {url}")
        shutil.copy2(src_local, part_path)
        actual_sha = sha256_file(part_path)
        if actual_sha != expected_sha:
            if os.path.exists(part_path):
                os.remove(part_path)
            raise RuntimeError(
                f"SHA-256 mismatch for {row['recipe']} ({filename}) from {url}: expected {expected_sha}, got {actual_sha}"
            )
    else:
        candidates = candidate_urls(url)
        errors: list[str] = []
        actual_sha = ""
        for idx, candidate in enumerate(candidates):
            if os.path.exists(part_path):
                os.remove(part_path)
            proc = subprocess.run(
                [
                    "curl",
                    "-fsSL",
                    "--retry",
                    "3",
                    "--retry-delay",
                    "2",
                    "--retry-connrefused",
                    "--connect-timeout",
                    "20",
                    "--max-time",
                    "180",
                    "-o",
                    part_path,
                    candidate,
                ],
                stdout=subprocess.DEVNULL,
                stderr=subprocess.PIPE,
                text=True,
            )
            if proc.returncode != 0:
                stderr_lines = [line.strip() for line in (proc.stderr or "").splitlines() if line.strip()]
                reason = stderr_lines[-1] if stderr_lines else f"curl exit {proc.returncode}"
                errors.append(f"{candidate}: {reason}")
                if idx + 1 < len(candidates):
                    print(
                        f"[WARN] {row['recipe']} ({filename}) download failed from {candidate} ({reason}); trying mirror...",
                        file=sys.stderr,
                        flush=True,
                    )
                continue

            actual_sha = sha256_file(part_path)
            if actual_sha == expected_sha:
                break

            os.remove(part_path)
            reason = f"SHA-256 mismatch (expected {expected_sha}, got {actual_sha})"
            errors.append(f"{candidate}: {reason}")
            if idx + 1 < len(candidates):
                print(
                    f"[WARN] {row['recipe']} ({filename}) {reason} from {candidate}; trying mirror...",
                    file=sys.stderr,
                    flush=True,
                )
            actual_sha = ""

        if actual_sha != expected_sha:
            if os.path.exists(part_path):
                os.remove(part_path)
            raise RuntimeError(
                f"Failed to download verified {row['recipe']} ({filename}): " + " | ".join(errors)
            )

    os.replace(part_path, dest_path)
    if cache_dir and os.path.isdir(cache_dir):
        cached_target = os.path.join(cache_dir, filename)
        if not os.path.exists(cached_target):
            shutil.copy2(dest_path, cached_target)
    return filename, actual_sha


def write_inventory_markdown(
    inventory_path: str,
    rows: list[dict[str, str]],
    dpkg_count: int,
) -> None:
    lines = [
        "# Termux Bootstrap (`bootstrap-aarch64.zip`) Complete Package & Source Inventory",
        "",
        f"- Verified installed binary packages in `var/lib/dpkg/status`: **{dpkg_count}**",
        f"- Verified `termux-packages` build recipes: **{len({r['recipe'] for r in rows})}**",
        f"- Verified upstream tarballs & official patches archived in `bootstrap-upstream-sources/`: **{sum(1 for r in rows if r['kind'] in ('archive', 'patch', 'git-tag'))}**",
        "- Note on `libc++` (`libc++_shared.so`, version `30`): Permissive LLVM `NCSA` license prebuilt from Android NDK r30 (`https://dl.google.com/android/repository/android-ndk-r30-linux.zip`, SHA-256 `753611f410d002cfcd3f3dc2ef49aad532089d3180b436c060a90bf0fcb64df2`).",
        "- Note on `termux-inline` packages (`libandroid-glob`, `libandroid-posix-semaphore`, `resolv-conf`, `termux-keyring`, `termux-licenses`): Complete C/shell sources reside directly inside the archived `termux-packages` tarball under `packages/<recipe>/`.",
        "",
        "| Recipe | Binary Package(s) | Version | License | Kind | Archived File / Path | SHA-256 |",
        "| :--- | :--- | :--- | :--- | :--- | :--- | :--- |",
    ]
    for r in rows:
        f_col = f"`bootstrap-upstream-sources/{r['filename']}`" if r["kind"] in ("archive", "patch", "git-tag") else f"`{r['filename']}`"
        sha_col = f"`{r['sha256']}`" if r["sha256"] != "-" else "*(in termux-packages / NCSA)*"
        lines.append(
            f"| `{r['recipe']}` | `{r['binary_packages']}` | `{r['dpkg_version']}` | {r['license']} | `{r['kind']}` | {f_col} | {sha_col} |"
        )
    lines.append("")
    with open(inventory_path, "w", encoding="utf-8") as f:
        f.write("\n".join(lines))


def main() -> int:
    if len(sys.argv) != 5:
        print(
            "Usage: verify-and-archive-bootstrap-sources.py <bootstrap_zip> <lock_tsv> <termux_packages_tar> <out_dir>",
            file=sys.stderr,
        )
        return 2

    bootstrap_zip, lock_tsv, tp_tar, out_dir = sys.argv[1:5]
    cache_dir = os.environ.get("AGYDROID_BOOTSTRAP_CACHE_DIR")

    rows = parse_lock_tsv(lock_tsv)

    dpkg_pkgs = parse_dpkg_status_from_zip(bootstrap_zip)
    dpkg_count = len(dpkg_pkgs)
    verify_dpkg_coverage(dpkg_pkgs, rows)
    print(
        f"[OK] Verified 100% bootstrap dpkg coverage ({dpkg_count} binary packages across {len({r['recipe'] for r in rows})} recipes)",
        flush=True,
    )

    verify_termux_packages_tarball(tp_tar, rows)

    upstream_dir = os.path.join(out_dir, "bootstrap-upstream-sources")
    os.makedirs(upstream_dir, exist_ok=True)

    downloadable = [r for r in rows if r["kind"] in ("archive", "patch", "git-tag")]
    verified_pairs: list[tuple[str, str]] = []
    workers = min(8, max(1, len(downloadable)))
    pool = concurrent.futures.ThreadPoolExecutor(max_workers=workers)
    try:
        futs = {pool.submit(fetch_and_verify_one, r, upstream_dir, cache_dir): r for r in downloadable}
        for fut in concurrent.futures.as_completed(futs):
            fname, digest = fut.result()
            verified_pairs.append((fname, digest))
    except Exception:
        pool.shutdown(wait=False, cancel_futures=True)
        raise
    else:
        pool.shutdown(wait=True)

    verified_pairs.sort(key=lambda x: x[0])
    sums_path = os.path.join(upstream_dir, "BOOTSTRAP_UPSTREAM_SHA256SUMS.txt")
    with open(sums_path, "w", encoding="utf-8") as f:
        for fname, digest in verified_pairs:
            f.write(f"{digest}  {fname}\n")

    inventory_md = os.path.join(out_dir, "BOOTSTRAP_PACKAGES_INVENTORY.md")
    write_inventory_markdown(inventory_md, rows, dpkg_count)
    print(f"[OK] Archived and SHA-256 verified {len(verified_pairs)} bootstrap upstream source tarballs & patches", flush=True)
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except Exception as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        sys.exit(1)

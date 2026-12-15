#!/usr/bin/env sh
# Archives upstream GPL-2.0 / GPL-3.0 / LGPL-3.0 / BSD / Apache-2.0 source tarballs
# strictly pinned by immutable commit SHA & expected SHA-256 digest in:
#   1) config/upstream-assets.lock.env (top-level Termux & native libraries)
#   2) config/bootstrap-packages-sources.lock.tsv (all 83 packages distributed in bootstrap-aarch64.zip)
# Aborts release immediately if any package is uncovered or any source archive fails SHA-256 verification.
set -eu

REPO_ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
LOCK_FILE="${AGYDROID_LOCK_FILE_OVERRIDE:-$REPO_ROOT/config/upstream-assets.lock.env}"
BOOTSTRAP_LOCK_FILE="${AGYDROID_BOOTSTRAP_LOCK_OVERRIDE:-$REPO_ROOT/config/bootstrap-packages-sources.lock.tsv}"
BOOTSTRAP_ZIP="${AGYDROID_BOOTSTRAP_ZIP_OVERRIDE:-$REPO_ROOT/app/src/main/assets/bootstrap-aarch64.zip}"
OUT_DIR="${1:-$REPO_ROOT/release-artifacts/gpl-sources}"

if [ ! -f "$LOCK_FILE" ]; then
    echo "ERROR: Missing lockfile: $LOCK_FILE" >&2
    exit 1
fi
if [ ! -f "$BOOTSTRAP_LOCK_FILE" ]; then
    echo "ERROR: Missing bootstrap package source lockfile: $BOOTSTRAP_LOCK_FILE" >&2
    exit 1
fi

# shellcheck disable=SC1090
. "$LOCK_FILE"

mkdir -p "$OUT_DIR"

verify_sha256() {
    file_path="$1"
    expected_hash="$2"
    label="$3"
    if [ -z "$expected_hash" ]; then
        echo "ERROR: Missing expected SHA-256 digest for $label in lockfile" >&2
        rm -f "$file_path"
        exit 1
    fi
    actual_hash=$(sha256sum "$file_path" | awk '{print $1}')
    if [ "$actual_hash" != "$expected_hash" ]; then
        echo "ERROR: Corresponding source SHA-256 mismatch for $label" >&2
        echo "  Expected: $expected_hash" >&2
        echo "  Actual:   $actual_hash" >&2
        rm -f "$file_path"
        exit 1
    fi
    echo "[OK] Verified source archive $label ($actual_hash)"
}

fetch_pinned_source() {
    url="$1"
    expected_sha="$2"
    dest_file="$3"
    label="$4"

    if [ -z "$url" ] || [ -z "$expected_sha" ]; then
        echo "ERROR: Unpinned source URL or empty SHA-256 for $label" >&2
        exit 1
    fi

    case "$url" in
        *"/heads/"*|*"/master.tar.gz"*|*"/main.tar.gz"*)
            echo "ERROR: Floating branch URL is forbidden for $label: $url" >&2
            exit 1
            ;;
    esac

    if [ -f "$dest_file" ]; then
        existing_sha=$(sha256sum "$dest_file" | awk '{print $1}')
        if [ "$existing_sha" = "$expected_sha" ]; then
            echo "[CACHED] $label ($existing_sha)"
            return 0
        fi
        rm -f "$dest_file"
    fi

    echo "==> Downloading pinned source $label..."
    curl -fsSL --proto '=https,file' --proto-redir '=https' --retry 3 -o "$dest_file.part" "$url"
    verify_sha256 "$dest_file.part" "$expected_sha" "$label"
    mv -f "$dest_file.part" "$dest_file"
}

echo "==> Archiving and SHA-256 verifying pinned upstream open-source source packages..."

TERMUX_PACKAGES_TAR="$OUT_DIR/termux-packages-${TERMUX_BOOTSTRAP_TAG}-${TERMUX_PACKAGES_COMMIT}.tar.gz"

fetch_pinned_source \
    "$TERMUX_PACKAGES_SRC_URL" \
    "$TERMUX_PACKAGES_SRC_SHA256" \
    "$TERMUX_PACKAGES_TAR" \
    "termux-packages (${TERMUX_BOOTSTRAP_TAG})"

fetch_pinned_source \
    "$TERMUX_PROOT_SRC_URL" \
    "$TERMUX_PROOT_SRC_SHA256" \
    "$OUT_DIR/termux-proot-${TERMUX_PROOT_TAG}-${TERMUX_PROOT_COMMIT}.tar.gz" \
    "termux-proot (${TERMUX_PROOT_TAG})"

fetch_pinned_source \
    "$LIBTALLOC_UPSTREAM_URL" \
    "$LIBTALLOC_SRC_SHA256" \
    "$OUT_DIR/talloc-${LIBTALLOC_VERSION}.tar.gz" \
    "talloc (${LIBTALLOC_VERSION})"

fetch_pinned_source \
    "$TERMUX_SHMEM_SRC_URL" \
    "$TERMUX_SHMEM_SRC_SHA256" \
    "$OUT_DIR/libandroid-shmem-${TERMUX_SHMEM_TAG}-${TERMUX_SHMEM_COMMIT}.tar.gz" \
    "libandroid-shmem (${TERMUX_SHMEM_TAG})"

fetch_pinned_source \
    "$TERMUX_APP_SRC_URL" \
    "$TERMUX_APP_SRC_SHA256" \
    "$OUT_DIR/termux-app-${TERMUX_APP_TAG}-${TERMUX_APP_COMMIT}.tar.gz" \
    "termux-app (${TERMUX_APP_TAG})"

echo "==> Verifying 100% bootstrap package manifest coverage and archiving upstream tarballs & patches..."
python3 "$REPO_ROOT/scripts/verify-and-archive-bootstrap-sources.py" \
    "$BOOTSTRAP_ZIP" \
    "$BOOTSTRAP_LOCK_FILE" \
    "$TERMUX_PACKAGES_TAR" \
    "$OUT_DIR"

cp -f "$REPO_ROOT/LICENSE" "$OUT_DIR/LICENSE"
cp -f "$REPO_ROOT/docs/THIRD_PARTY_NOTICES.md" "$OUT_DIR/THIRD_PARTY_NOTICES.md"
cp -f "$LOCK_FILE" "$OUT_DIR/upstream-assets.lock.env"
cp -f "$BOOTSTRAP_LOCK_FILE" "$OUT_DIR/bootstrap-packages-sources.lock.tsv"

(
    cd "$OUT_DIR"
    set -- "${TERMUX_PACKAGES_TAR##*/}" \
        "termux-proot-${TERMUX_PROOT_TAG}-${TERMUX_PROOT_COMMIT}.tar.gz" \
        "talloc-${LIBTALLOC_VERSION}.tar.gz" \
        "libandroid-shmem-${TERMUX_SHMEM_TAG}-${TERMUX_SHMEM_COMMIT}.tar.gz" \
        "termux-app-${TERMUX_APP_TAG}-${TERMUX_APP_COMMIT}.tar.gz" \
        bootstrap-upstream-sources/BOOTSTRAP_UPSTREAM_SHA256SUMS.txt
    while read -r digest filename; do
        set -- "$@" "bootstrap-upstream-sources/$filename"
    done < bootstrap-upstream-sources/BOOTSTRAP_UPSTREAM_SHA256SUMS.txt
    LC_ALL=C sha256sum "$@" > SOURCE_SHA256SUMS.txt
)

MANIFEST="$OUT_DIR/GPL_SOURCE_MANIFEST.md"
cat > "$MANIFEST" <<EOF
# AgyDroid Release GPL / Open-Source Corresponding Source Manifest

This release of **AgyDroid (\`io.evanescia.agydroid\`)** is licensed under **GPL-3.0-or-later**.
Closed-source \`agy\` CLI binaries are **never** bundled in the APK or release archives.

## Locked Binary & Corresponding Source Mapping

- **Termux Bootstrap (\`bootstrap-aarch64.zip\`)**:
  - Tag / Commit: \`${TERMUX_BOOTSTRAP_TAG}\` (\`${TERMUX_PACKAGES_COMMIT}\`)
  - Binary SHA-256: \`${TERMUX_BOOTSTRAP_SHA256}\`
  - Build Recipes & Termux Patches: \`termux-packages-${TERMUX_BOOTSTRAP_TAG}-${TERMUX_PACKAGES_COMMIT}.tar.gz\` (\`${TERMUX_PACKAGES_SRC_SHA256}\`)
  - Upstream Program Tarballs & GNU Official Patchsets (e.g. \`bash 5.3.20\` = \`bash-5.3.tar.gz\` + \`bash53-001..020\`, \`readline 8.3.6\` = \`readline-8.3.tar.gz\` + \`readline83-001..006\`, \`coreutils 9.12\`, \`apt 2.8.4\`, \`dpkg 1.22.6\`, etc.): archived and SHA-256 verified under \`bootstrap-upstream-sources/\` per \`bootstrap-packages-sources.lock.tsv\` and detailed in \`BOOTSTRAP_PACKAGES_INVENTORY.md\`.
- **Termux PRoot (\`libproot.so\` / \`libproot-loader.so\`, GPL-2.0-or-later)**:
  - Tag / Commit: \`${TERMUX_PROOT_TAG}\` (\`${TERMUX_PROOT_COMMIT}\`)
  - Binary \`.deb\` SHA-256: \`${TERMUX_PROOT_DEB_SHA256}\`
  - Verified Source Archive: \`termux-proot-${TERMUX_PROOT_TAG}-${TERMUX_PROOT_COMMIT}.tar.gz\` (\`${TERMUX_PROOT_SRC_SHA256}\`)
- **Samba talloc (\`libtalloc.so\`, LGPL-3.0-or-later)**:
  - Version: \`${LIBTALLOC_VERSION}\`
  - Binary \`.deb\` SHA-256: \`${TERMUX_LIBTALLOC_DEB_SHA256}\`
  - Verified Source Archive: \`talloc-${LIBTALLOC_VERSION}.tar.gz\` (\`${LIBTALLOC_SRC_SHA256}\`)
- **Termux libandroid-shmem (\`libandroid-shmem.so\`, BSD-2-Clause)**:
  - Tag / Commit: \`${TERMUX_SHMEM_TAG}\` (\`${TERMUX_SHMEM_COMMIT}\`)
  - Binary \`.deb\` SHA-256: \`${TERMUX_SHMEM_DEB_SHA256}\`
  - Verified Source Archive: \`libandroid-shmem-${TERMUX_SHMEM_TAG}-${TERMUX_SHMEM_COMMIT}.tar.gz\` (\`${TERMUX_SHMEM_SRC_SHA256}\`)
- **Termux Terminal View & Emulator (\`libtermux.so\`, Apache-2.0 / GPL-3.0)**:
  - Tag / Commit: \`${TERMUX_APP_TAG}\` (\`${TERMUX_APP_COMMIT}\`)
  - Verified Source Archive: \`termux-app-${TERMUX_APP_TAG}-${TERMUX_APP_COMMIT}.tar.gz\` (\`${TERMUX_APP_SRC_SHA256}\`)

## Verified Source Archive SHA-256 Checksums

\`\`\`text
$(cat "$OUT_DIR/SOURCE_SHA256SUMS.txt")
\`\`\`
EOF

(
    cd "$OUT_DIR"
    set -- LICENSE THIRD_PARTY_NOTICES.md upstream-assets.lock.env bootstrap-packages-sources.lock.tsv \
        GPL_SOURCE_MANIFEST.md BOOTSTRAP_PACKAGES_INVENTORY.md SOURCE_SHA256SUMS.txt
    while read -r digest filename; do
        set -- "$@" "$filename"
    done < SOURCE_SHA256SUMS.txt
    tar -czf ../agydroid-corresponding-gpl-sources.tar.gz "$@"
)
echo "==> Created $OUT_DIR/../agydroid-corresponding-gpl-sources.tar.gz"

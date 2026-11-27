#!/usr/bin/env sh
# Downloads and SHA-256-verifies open-source runtime bootstrap assets locked in
# config/upstream-assets.lock.env before packaging Debug/Release APKs.
# Closed-source `agy` CLI is NEVER downloaded or bundled by this script.
set -eu

REPO_ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
LOCK_FILE="$REPO_ROOT/config/upstream-assets.lock.env"

if [ ! -f "$LOCK_FILE" ]; then
    echo "ERROR: Missing lockfile: $LOCK_FILE" >&2
    exit 1
fi

# shellcheck disable=SC1090
. "$LOCK_FILE"

ASSETS_DIR="$REPO_ROOT/app/src/main/assets"
JNILIBS_DIR="$REPO_ROOT/app/src/main/jniLibs/arm64-v8a"
TMP_DIR="$REPO_ROOT/build/upstream-staging"
CURL_UA="Debian APT-HTTP/1.3 (AgyDroid Asset Stager)"
mkdir -p "$ASSETS_DIR" "$JNILIBS_DIR" "$TMP_DIR"

verify_sha256() {
    file_path="$1"
    expected_hash="$2"
    label="$3"
    actual_hash=$(sha256sum "$file_path" | awk '{print $1}')
    if [ "$actual_hash" != "$expected_hash" ]; then
        echo "ERROR: SHA-256 mismatch for $label" >&2
        echo "  Expected: $expected_hash" >&2
        echo "  Actual:   $actual_hash" >&2
        rm -f "$file_path"
        exit 1
    fi
    echo "[OK] Verified $label ($actual_hash)"
}

fetch_verified() {
    url="$1"
    expected_sha="$2"
    out_file="$3"
    label="$4"
    if [ -f "$out_file" ]; then
        existing_sha=$(sha256sum "$out_file" | awk '{print $1}')
        if [ "$existing_sha" = "$expected_sha" ]; then
            echo "[CACHED] $label ($existing_sha)"
            return 0
        fi
    fi
    echo "==> Downloading $label..."
    curl -fsSL -A "$CURL_UA" --retry 3 -o "$out_file.part" "$url"
    verify_sha256 "$out_file.part" "$expected_sha" "$label"
    mv -f "$out_file.part" "$out_file"
}

fetch_verified "$TERMUX_BOOTSTRAP_URL" "$TERMUX_BOOTSTRAP_SHA256" "$TMP_DIR/bootstrap-aarch64.zip" "bootstrap-aarch64.zip"
cp -f "$TMP_DIR/bootstrap-aarch64.zip" "$ASSETS_DIR/bootstrap-aarch64.zip"

echo "==> Fetching Mozilla CA bundle (cacert.pem)..."
curl -fsSL --retry 3 -o "$TMP_DIR/cacert.pem" "$CURL_CACERT_URL"
curl -fsSL --retry 3 -o "$TMP_DIR/cacert.pem.sha256" "$CURL_CACERT_SHA256_URL"
EXPECTED_CA_SHA=$(awk '{print $1; exit}' "$TMP_DIR/cacert.pem.sha256")
if [ -z "$EXPECTED_CA_SHA" ]; then
    echo "ERROR: Empty SHA-256 digest from $CURL_CACERT_SHA256_URL" >&2
    exit 1
fi
verify_sha256 "$TMP_DIR/cacert.pem" "$EXPECTED_CA_SHA" "cacert.pem"
cp -f "$TMP_DIR/cacert.pem" "$ASSETS_DIR/cacert.pem"

stage_deb_so() {
    deb_url="$1"
    deb_sha="$2"
    deb_name="$3"
    member_glob="$4"
    dest_so="$5"

    if [ -z "$deb_url" ] || [ -z "$deb_sha" ]; then
        return 0
    fi
    fetch_verified "$deb_url" "$deb_sha" "$TMP_DIR/$deb_name" "$deb_name"
    EXTRACT_DIR="$TMP_DIR/extract-$deb_name"
    rm -rf "$EXTRACT_DIR"
    mkdir -p "$EXTRACT_DIR"
    (cd "$EXTRACT_DIR" && ar x "$TMP_DIR/$deb_name" && tar -xf data.tar.*)
    FOUND_SO=$(find "$EXTRACT_DIR" -type f -name "$member_glob" | head -n 1)
    if [ -z "$FOUND_SO" ]; then
        echo "ERROR: Could not locate $member_glob inside $deb_name" >&2
        exit 1
    fi
    cp -f "$FOUND_SO" "$JNILIBS_DIR/$dest_so"
}

stage_deb_so "${TERMUX_PROOT_DEB_URL:-}" "${TERMUX_PROOT_DEB_SHA256:-}" "proot-aarch64.deb" "proot" "libproot.so"
if [ -f "$TMP_DIR/extract-proot-aarch64.deb/data/data/com.termux/files/usr/libexec/proot/loader" ]; then
    cp -f "$TMP_DIR/extract-proot-aarch64.deb/data/data/com.termux/files/usr/libexec/proot/loader" "$JNILIBS_DIR/libproot-loader.so"
fi
stage_deb_so "${TERMUX_LIBTALLOC_DEB_URL:-}" "${TERMUX_LIBTALLOC_DEB_SHA256:-}" "libtalloc-aarch64.deb" "libtalloc.so*" "libtalloc.so"
stage_deb_so "${TERMUX_SHMEM_DEB_URL:-}" "${TERMUX_SHMEM_DEB_SHA256:-}" "libandroid-shmem-aarch64.deb" "libandroid-shmem.so*" "libandroid-shmem.so"

if [ "${REQUIRE_NATIVE_SO:-false}" = "true" ]; then
    for required_so in libproot.so libproot-loader.so libtalloc.so libandroid-shmem.so; do
        if [ ! -f "$JNILIBS_DIR/$required_so" ]; then
            echo "ERROR: REQUIRE_NATIVE_SO=true but $JNILIBS_DIR/$required_so is missing." >&2
            exit 1
        fi
    done
fi

echo "==> Runtime asset staging completed successfully."

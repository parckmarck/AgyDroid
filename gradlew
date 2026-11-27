#!/usr/bin/env sh
# AgyDroid Gradle Launcher (GPL-3.0-or-later)
# Invokes Gradle 8.11.1 via wrapper jar, CI-provisioned Gradle, or SHA-256 verified official distribution.
set -eu

APP_HOME=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
WRAPPER_JAR="$APP_HOME/gradle/wrapper/gradle-wrapper.jar"
GRADLE_VERSION="8.11.1"
GRADLE_SHA256="f397b287023acdba1e9f6fc5ea72d22dd63669d59ed4a289a29b1a76eee151c6"
GRADLE_URL="https://services.gradle.org/distributions/gradle-${GRADLE_VERSION}-bin.zip"

if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/java" ]; then
    JAVA_BIN="$JAVA_HOME/bin/java"
else
    JAVA_BIN="java"
fi

if [ -f "$WRAPPER_JAR" ]; then
    exec "$JAVA_BIN" -Xmx64m -Xms64m -classpath "$WRAPPER_JAR" org.gradle.wrapper.GradleWrapperMain "$@"
fi

if command -v gradle >/dev/null 2>&1; then
    INSTALLED_VER=$(gradle --version 2>/dev/null | awk '/^Gradle / {print $2; exit}' || true)
    case "$INSTALLED_VER" in
        8.9*|8.1[0-9]*|9.*)
            exec gradle -p "$APP_HOME" "$@"
            ;;
    esac
fi

CACHE_ROOT="${GRADLE_USER_HOME:-$HOME/.gradle}/wrapper/dists/agydroid-gradle-${GRADLE_VERSION}"
GRADLE_BIN="$CACHE_ROOT/gradle-${GRADLE_VERSION}/bin/gradle"

if [ ! -x "$GRADLE_BIN" ]; then
    mkdir -p "$CACHE_ROOT"
    ARCHIVE="$CACHE_ROOT/gradle-${GRADLE_VERSION}-bin.zip"
    echo "Downloading Gradle ${GRADLE_VERSION} from ${GRADLE_URL}..." >&2
    curl -fsSL --retry 3 -o "$ARCHIVE.tmp" "$GRADLE_URL"
    ACTUAL_SHA=$(sha256sum "$ARCHIVE.tmp" | awk '{print $1}')
    if [ "$ACTUAL_SHA" != "$GRADLE_SHA256" ]; then
        rm -f "$ARCHIVE.tmp"
        echo "ERROR: Gradle SHA-256 mismatch (expected $GRADLE_SHA256, got $ACTUAL_SHA)" >&2
        exit 1
    fi
    mv "$ARCHIVE.tmp" "$ARCHIVE"
    unzip -q -o "$ARCHIVE" -d "$CACHE_ROOT"
fi

exec "$GRADLE_BIN" -p "$APP_HOME" "$@"

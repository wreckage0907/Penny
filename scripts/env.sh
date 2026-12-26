# Sourced by the scripts and the pre-commit hook, from the repo root.
# Picks JDK 17 and the Android SDK, locates adb, and defaults to the
# emulator so a connected phone is never touched by accident.

# JVM filename encoding falls back to ASCII without LANG (non-ASCII test names).
if [ -z "${LANG:-}" ]; then
    LANG=C.UTF-8
    export LANG
fi

# JDK 17: Gradle 8.13 cannot run on newer JDKs (the Studio JBR is 25).
# Keep an inherited JAVA_HOME only if it is a JDK 17; Homebrew on macOS used to
# override a stale/JBR JAVA_HOME, so fall back to discovery when it is not 17.
if [ -n "${JAVA_HOME:-}" ]; then
    java_major="$(sed -n 's/^JAVA_VERSION="\([^".]*\).*/\1/p' "${JAVA_HOME}/release" 2>/dev/null || true)"
    if [ "$java_major" != "17" ] || [ ! -x "${JAVA_HOME}/bin/java" ]; then
        JAVA_HOME=""
    fi
fi
if [ -z "${JAVA_HOME:-}" ]; then
    for p in \
        /opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home \
        /usr/local/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home \
        "$HOME/.local/share/penny/jdk-17" \
        /usr/lib/jvm/java-17-openjdk-amd64 \
        /usr/lib/jvm/java-17-openjdk; do
        if [ -x "$p/bin/java" ]; then
            JAVA_HOME="$p"
            break
        fi
    done
fi
if [ -z "${JAVA_HOME:-}" ] && [ -x /usr/libexec/java_home ]; then
    JH="$(/usr/libexec/java_home -v 17 2>/dev/null || true)"
    if [ -n "$JH" ]; then
        JAVA_HOME="$JH"
    fi
fi
if [ -z "${JAVA_HOME:-}" ]; then
    echo "env.sh: no JDK 17 found — set JAVA_HOME or install JDK 17" >&2
    exit 1
fi
export JAVA_HOME

# local.properties is gitignored and absent in fresh worktrees; guard it so
# `set -e` in callers/hooks does not abort on sed's exit status.
SDK=""
if [ -f android/local.properties ]; then
    SDK="$(sed -n 's/^sdk.dir=//p' android/local.properties 2>/dev/null || true)"
fi
if [ -z "$SDK" ]; then
    SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
fi
if [ -z "$SDK" ]; then
    if [ -d "$HOME/Library/Android/sdk" ]; then
        SDK="$HOME/Library/Android/sdk"
    else
        SDK="$HOME/Android/Sdk"
    fi
fi
export ANDROID_HOME="$SDK"
ADB="$SDK/platform-tools/adb"

export ANDROID_SERIAL="${ANDROID_SERIAL:-emulator-5554}"

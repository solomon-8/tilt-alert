#!/usr/bin/env bash
set -euo pipefail

if [ -z "${JAVA_HOME:-}" ] && [ -d "/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home" ]; then
  export JAVA_HOME="/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home"
fi

if [ -z "${ANDROID_HOME:-}" ] && [ -d "/opt/homebrew/share/android-commandlinetools" ]; then
  export ANDROID_HOME="/opt/homebrew/share/android-commandlinetools"
fi

export PATH="${JAVA_HOME:+$JAVA_HOME/bin:}${ANDROID_HOME:+$ANDROID_HOME/platform-tools:}$PATH"

if [ -x "$HOME/.local/share/gradle-8.7/gradle-8.7/bin/gradle" ]; then
  GRADLE_CMD="$HOME/.local/share/gradle-8.7/gradle-8.7/bin/gradle"
else
  GRADLE_CMD="./gradlew"
fi

"$GRADLE_CMD" testReleaseUnitTest assembleRelease --console=plain
echo "R8 优化版 APK 已生成: $(pwd)/app/build/outputs/apk/release/app-release.apk"

#!/usr/bin/env bash
# Builds the Windows app (x64) as a portable zip: desktop/build/compose/binaries/main/SimulSub-<version>-windows-x64.zip
#   tools/win-app/build.sh
# Runs on Windows in Git Bash with a JDK 17 in JAVA_HOME and MSVC's cl.exe on PATH (a Developer prompt, or
# .github/workflows/windows.yml). The zip holds a folder SimulSub/ with SimulSub.exe, a JRE, the native libraries, the
# audio helper and the speech models (./models, see ./setup.sh); unzip it anywhere and run SimulSub.exe.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"; ROOT="$HERE/../.."
: "${JAVA_HOME:?set JAVA_HOME to a JDK 17}"
W="$HERE/build"; R="$W/resources/windows-x64"
rm -rf "$R"; mkdir -p "$R"

# 1. sherpa-onnx JVM jar + its Windows libraries
SHERPA=1.13.8
GH=https://github.com/k2-fsa/sherpa-onnx/releases/download/v$SHERPA
# JDK's jar instead of unzip: the CI image dropped unzip, and jar is already required.
JAR="$(command -v jar || true)"
[ -n "$JAR" ] || JAR="$JAVA_HOME/bin/jar"
fetch() {
  "$JAR" tf "$2" >/dev/null 2>&1 && return 0
  curl -fL --retry 3 -o "$2.part" "$1" && "$JAR" tf "$2.part" >/dev/null && mv -f "$2.part" "$2"
}
fetch "$GH/sherpa-onnx-jvm-$SHERPA.jar" "$W/sherpa-jvm.jar"
fetch "$GH/sherpa-onnx-native-lib-win-x64-$SHERPA.jar" "$W/sherpa-win.jar"
rm -rf "$W/sherpa-native"; mkdir -p "$W/sherpa-native"
(cd "$W/sherpa-native" && "$JAR" xf "$W/sherpa-win.jar")
cp "$W/sherpa-native"/sherpa-onnx/native/win-x64/* "$R/"

# 2. the speech models, checked by ./setup.sh (it fetches what is missing)
"$ROOT/setup.sh" >/dev/null
mkdir -p "$R/models"
cp -R "$ROOT/models/asr_sv" "$ROOT/models/vad" "$ROOT/models/punct" "$R/models/"
# Qwen3-ASR is optional (tools/fetch-qwen3.sh, ~940 MiB); it makes the zip that much bigger
if [ -d "$ROOT/models/asr_qwen3" ]; then cp -R "$ROOT/models/asr_qwen3" "$R/models/"; fi

# 3. the audio helper (static C runtime: nothing else to install). MSVC's own folder first on PATH: Git Bash has a
# link.exe of its own that cl would otherwise run; MSYS_NO_PATHCONV keeps /O2 and the like as they are
CL="$(command -v cl)" || { echo "cl.exe not on PATH: run from a Developer prompt (or msvc-dev-cmd)"; exit 1; }
(cd "$W" && PATH="$(dirname "$CL"):$PATH" MSYS_NO_PATHCONV=1 cl /nologo /O2 /EHsc /MT /W3 \
  "$(cygpath -w "$ROOT/tools/win-capture/sysaudio.cpp")" ole32.lib mmdevapi.lib runtimeobject.lib /Fe:"$(cygpath -w "$R/sysaudio.exe")")

# 4. the app folder, zipped under the name the user sees
cd "$ROOT"
VER="${CI_VERSION_CODE:+Plus$CI_VERSION_CODE}"
[ -n "$VER" ] || VER="$(sed -nE 's/.*versionName = "([^"]+)".*/\1/p' app/build.gradle.kts)"
./gradlew -q :desktop:createDistributable -Psimulsub.dist="$(cygpath -w "$W")"
APP=desktop/build/compose/binaries/main/app/SimulSub
[ -f "$APP/SimulSub.exe" ] && [ -f "$APP/app/resources/sysaudio.exe" ] && [ -f "$APP/app/resources/sherpa-onnx-jni.dll" ] \
  || { echo "the app folder is missing a file"; exit 1; }
STAGE="$W/zip"; rm -rf "$STAGE"; mkdir -p "$STAGE"
cp -R "$APP" "$STAGE/"
ZIP="desktop/build/compose/binaries/main/SimulSub-$VER-windows-x64.zip"
rm -f "$ZIP"
# Windows' own bsdtar: entries with "/" (Windows PowerShell's Compress-Archive writes "\", which other unzippers keep
# in the file name)
(cd "$STAGE" && /c/Windows/System32/tar.exe -a -c -f "$(cygpath -w "$ROOT/$ZIP")" SimulSub)
sha256sum "$ZIP"
ls -la "$ZIP"

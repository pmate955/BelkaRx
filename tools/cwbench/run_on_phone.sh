#!/bin/sh
# Builds the CW decoder bench with the NDK and runs it on the phone connected over adb.
# Usage: tools/cwbench/run_on_phone.sh [bench arguments]   (run from the repository root)
# Environment: NDK (default: the newest NDK of the Android SDK), ADB (default: SDK platform-tools).
set -e
SDK="${ANDROID_SDK_ROOT:-$HOME/AppData/Local/Android/Sdk}"
NDK="${NDK:-$(ls -d "$SDK"/ndk/* | sort -V | tail -n 1)}"
ADB="${ADB:-$SDK/platform-tools/adb}"
CXX="$(ls "$NDK"/toolchains/llvm/prebuilt/*/bin/clang++* | head -n 1)"
OUT="${TMPDIR:-/tmp}/cw_bench"

"$CXX" --target=aarch64-linux-android28 -std=c++17 -O2 -static-libstdc++ \
    -I app/src/main/cpp tools/cwbench/cw_bench.cpp app/src/main/cpp/CwDecoder.cpp \
    app/src/main/cpp/MorseViterbi.cpp -o "$OUT"
export MSYS_NO_PATHCONV=1
"$ADB" push "$OUT" /data/local/tmp/cw_bench >/dev/null
"$ADB" shell chmod 755 /data/local/tmp/cw_bench
"$ADB" shell ${CW_HARD:+CW_HARD=1} /data/local/tmp/cw_bench "$@"
"$ADB" shell rm /data/local/tmp/cw_bench

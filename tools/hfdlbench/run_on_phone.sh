#!/bin/sh
# Builds the HFDL decoder bench with the NDK and runs it on the phone connected over adb.
# Usage: tools/hfdlbench/run_on_phone.sh <recording.f32> [center Hz]   (run from the repository root)
# The recording: raw float32 mono at 48 kHz, e.g. ffmpeg -i rec.mp3 -ac 1 -ar 48000 -f f32le rec.f32
# Environment: NDK (default: the newest NDK of the Android SDK), ADB (default: SDK platform-tools).
set -e
REC="$1"
command -v cygpath >/dev/null && REC="$(cygpath -m "$REC")"
SDK="${ANDROID_SDK_ROOT:-$HOME/AppData/Local/Android/Sdk}"
NDK="${NDK:-$(ls -d "$SDK"/ndk/* | sort -V | tail -n 1)}"
ADB="${ADB:-$SDK/platform-tools/adb}"
CXX="$(ls "$NDK"/toolchains/llvm/prebuilt/*/bin/clang++* | head -n 1)"
OUT="${TMPDIR:-/tmp}/hfdl_bench"
command -v cygpath >/dev/null && OUT="$(cygpath -m "$OUT")"  # Windows: the NDK clang wants a Windows path

"$CXX" --target=aarch64-linux-android28 -std=c++17 -O2 -static-libstdc++ \
    -I app/src/main/cpp tools/hfdlbench/hfdl_bench.cpp app/src/main/cpp/HfdlDecoder.cpp \
    app/src/main/cpp/HfdlProtocol.cpp app/src/main/cpp/DspBlocks.cpp -o "$OUT"
export MSYS_NO_PATHCONV=1
"$ADB" push "$OUT" /data/local/tmp/hfdl_bench >/dev/null
"$ADB" push "$REC" /data/local/tmp/hfdl_rec.f32 >/dev/null
"$ADB" shell chmod 755 /data/local/tmp/hfdl_bench
"$ADB" shell /data/local/tmp/hfdl_bench /data/local/tmp/hfdl_rec.f32 "${2:-1500}"
"$ADB" shell rm /data/local/tmp/hfdl_bench /data/local/tmp/hfdl_rec.f32

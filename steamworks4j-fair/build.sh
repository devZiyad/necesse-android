#!/usr/bin/env bash
# Builds the FAIR-compatible steamworks4j bridge for ARM64 Android and ARM64 Linux.
# Usage: build.sh <steamworks4j clone, with sdk/ and generated C++> <python with ziglang>
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
repo=$(cd "$1" && pwd)
zigpython=$2
ndk=${ANDROID_HOME:?}/ndk/29.0.14206865/toolchains/llvm/prebuilt/linux-x86_64/bin
sdk=$repo/sdk
work=$here/build
rm -rf "$work"
mkdir -p "$work/src" "$here/out/android-arm64" "$here/out/linux-arm64"
cp -r "$repo/java-wrapper/src/main/native/." "$work/src/"
cp "$here/SteamFairAdditions.cpp" "$work/src/"
python3 -I "$here/patch.py" "$work/src"

"$ndk/aarch64-linux-android30-clang++" -std=c++11 -O2 -fPIC -shared -static-libstdc++ -DNDEBUG -DLINUX \
    -Wl,-z,max-page-size=16384 -Wl,--no-undefined \
    -I "$work/src" -I "$sdk/public/steam" "$work"/src/*.cpp \
    -L "$sdk/redistributable_bin/androidarm64" -lsteam_api \
    -o "$here/out/android-arm64/libsteamworks4j.so"
"$ndk/llvm-strip" "$here/out/android-arm64/libsteamworks4j.so"

"$zigpython" -m ziglang c++ -target aarch64-linux-gnu -std=c++11 -O2 -fPIC -shared -s -DNDEBUG -DLINUX \
    -I "$work/src" -I "$work/src/include/jni" -I "$work/src/include/jni/linux" -I "$sdk/public/steam" \
    "$work"/src/*.cpp -L "$sdk/redistributable_bin/linuxarm64" -lsteam_api \
    -o "$here/out/linux-arm64/libsteamworks4j-arm64.so"

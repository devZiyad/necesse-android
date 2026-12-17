#!/usr/bin/env bash
# Fills app/src/main/{jniLibs,assets} and third_party/ from their upstream packages.
set -euo pipefail
root=$(cd "$(dirname "$0")/.." && pwd)
dl=$root/downloads
libs=$root/app/src/main/jniLibs/arm64-v8a
assets=$root/app/src/main/assets
third=$root/app/src/main/cpp/third_party
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
mkdir -p "$libs" "$assets" "$dl"/{jre,amethyst,jna} "$third/glfw/GLFW"

fetch() { [ -s "$2" ] || curl -fL --retry 3 -o "$2" "$1"; }
amethyst=https://raw.githubusercontent.com/AngelAuraMC/Amethyst-Android/v3_openjdk/app_pojavlauncher/libs
for name in lwjgl-3.4.1-natives-release kopper-zink-release openal-soft-release; do
    fetch "$amethyst/$name.aar" "$dl/amethyst/$name.aar"
done
fetch https://github.com/AngelAuraMC/angelauramc-openjdk-build/releases/download/download_jre17/jre17-android-arm64.tar.xz \
    "$dl/jre/jre17-android-arm64.tar.xz"
fetch https://repo1.maven.org/maven2/net/java/dev/jna/jna/5.10.0/jna-5.10.0.aar "$dl/jna/jna-5.10.0.aar"
fetch https://raw.githubusercontent.com/glfw/glfw/3.4/include/GLFW/glfw3.h "$third/glfw/GLFW/glfw3.h"
[ -d "$third/adrenotools" ] || git clone --recursive --depth 1 https://github.com/bylaws/libadrenotools.git "$third/adrenotools"

unzip -oqj "$dl/amethyst/kopper-zink-release.aar" 'jni/arm64-v8a/*' -d "$libs"
unzip -oqj "$dl/amethyst/openal-soft-release.aar" 'jni/arm64-v8a/*' -d "$libs"
unzip -oqj "$dl/amethyst/lwjgl-3.4.1-natives-release.aar" \
    'assets/components/lwjgl-3.4.1-natives/arm64-v8a/liblwjgl.so' \
    'assets/components/lwjgl-3.4.1-natives/arm64-v8a/liblwjgl_opengl.so' \
    'assets/components/lwjgl-3.4.1-natives/arm64-v8a/liblwjgl_stb.so' -d "$libs"
unzip -oqj "$dl/jna/jna-5.10.0.aar" 'jni/arm64-v8a/libjnidispatch.so' -d "$libs"

mkdir "$work/jre"
tar -xJf "$dl/jre/jre17-android-arm64.tar.xz" -C "$work/jre"
python3 -I "$root/tools/patch-jre.py" "$work/jre/lib/libinstrument.so"
bash "$root/tools/build-patches.sh" "$work/jre/lib"
rm -f "$assets/jre.zip"
(cd "$work/jre" && zip -qr9 "$assets/jre.zip" .)
# The app unpacks the runtime again when this changes, so a changed patch has to change it too.
cat "$dl/jre/jre17-android-arm64.tar.xz" "$root/tools/patch-jre.py" "$root/tools/build-patches.sh" "$root"/tools/patches/* | sha256sum | cut -c1-16 > "$assets/jre.version"

# Steam: Valve's own libsteam_api.so from the SDK you downloaded, plus our bridge (steamworks4j-fair/build.sh).
steam=$root/downloads/steamsdk165/sdk/redistributable_bin/androidarm64/libsteam_api.so
bridge=$root/steamworks4j-fair/out/android-arm64/libsteamworks4j.so
if [ -f "$steam" ] && [ -f "$bridge" ]; then cp "$steam" "$bridge" "$root/app/src/main/jniLibs/arm64-v8a/"; fi

# Valve's Android Steam client, from Valve's own update server. Pinned: app/src/main/cpp/steamhost.cpp
# depends on this build's method positions. Do not publish an APK that contains these files.
client=bins_androidarm64_linuxarm64.zip.b83d740e75ef35b3a332102d697871c9a2c7cb50
mkdir -p "$dl/steamandroid"
fetch "https://client-update.steamstatic.com/$client" "$dl/steamandroid/$client"
echo "${client##*.}  $dl/steamandroid/$client" | sha1sum -c --quiet
unzip -oqj "$dl/steamandroid/$client" 'androidarm64/lib*.so' -d "$libs"

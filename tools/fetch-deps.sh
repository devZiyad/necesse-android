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

# Checked first, because everything else takes a while.
steam=$dl/steamsdk165/sdk/redistributable_bin/androidarm64/libsteam_api.so
if [ ! -f "$steam" ]; then
    echo "Missing $steam" >&2
    echo "Sign in at https://partner.steamgames.com/downloads/list, download steamworks_sdk_165.zip and unzip it into" >&2
    echo "downloads/steamsdk165/ (so downloads/steamsdk165/sdk/ exists). See README.md." >&2
    exit 1
fi

fetch() { # url file sha256
    if [ ! -s "$2" ]; then
        curl -fL --retry 3 -o "$2.part" "$1"
        mv "$2.part" "$2"
    fi
    echo "$3  $2" | sha256sum -c --quiet || { echo "Unexpected content in $2: delete it and retry." >&2; exit 1; }
}
amethyst=https://raw.githubusercontent.com/AngelAuraMC/Amethyst-Android/9423d6054115767b56de7ed0b83ed18fc1eba3c2/app_pojavlauncher/libs
fetch "$amethyst/lwjgl-3.4.1-natives-release.aar" "$dl/amethyst/lwjgl-3.4.1-natives-release.aar" \
    ccb9c7abe942cd40a0490637ca70756a259a40ec1257a515d3343c2f536503c0
fetch "$amethyst/kopper-zink-release.aar" "$dl/amethyst/kopper-zink-release.aar" \
    274963d49c63592667244f55ec0ccb3d97f3d26f87fe7205729db8acc84dc5ea
fetch "$amethyst/openal-soft-release.aar" "$dl/amethyst/openal-soft-release.aar" \
    45e630695b6b4c6506704330bf4da80a605b445ea5d187d7b71a370aab5494ea
fetch https://github.com/AngelAuraMC/angelauramc-openjdk-build/releases/download/download_jre17/jre17-android-arm64.tar.xz \
    "$dl/jre/jre17-android-arm64.tar.xz" e162c860fe05ee4a4e4af7606437419879f6c748386a7b09fa77d10db6a64091
fetch https://repo1.maven.org/maven2/net/java/dev/jna/jna/5.10.0/jna-5.10.0.aar "$dl/jna/jna-5.10.0.aar" \
    cf0b23a8c705e91ac43b1570c70c93068d0270844b48261428607a6352a82b25
fetch https://raw.githubusercontent.com/glfw/glfw/3.4/include/GLFW/glfw3.h "$third/glfw/GLFW/glfw3.h" \
    aa370985f6b493bbe0358a36ab49f5780a6397c0209c6d98a62143dea595b73c
[ -d "$third/adrenotools" ] || git clone -q https://github.com/bylaws/libadrenotools.git "$third/adrenotools"
git -C "$third/adrenotools" checkout -q 8fae8ce254dfc1344527e05301e43f37dea2df80
git -C "$third/adrenotools" submodule update -q --init --recursive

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

bash "$root/tools/build-gltest.sh"

# Steam: Valve's own libsteam_api.so from the SDK you downloaded, plus our bridge (steamworks4j-fair/build.sh).
bridge=$root/steamworks4j-fair/out/android-arm64/libsteamworks4j.so
[ -f "$bridge" ] || bash "$root/steamworks4j-fair/build.sh"
cp "$steam" "$bridge" "$libs/"

# Valve's Android Steam client, from Valve's own update server. Pinned: app/src/main/cpp/steamhost.cpp
# depends on this build's method positions. Do not publish an APK that contains these files.
client=bins_androidarm64_linuxarm64.zip.b83d740e75ef35b3a332102d697871c9a2c7cb50
mkdir -p "$dl/steamandroid"
[ -s "$dl/steamandroid/$client" ] || curl -fL --retry 3 -o "$dl/steamandroid/$client" "https://client-update.steamstatic.com/$client"
echo "${client##*.}  $dl/steamandroid/$client" | sha1sum -c --quiet
unzip -oqj "$dl/steamandroid/$client" 'androidarm64/lib*.so' -d "$libs"

#!/usr/bin/env bash
# Builds the FAIR-compatible steamworks4j bridge for ARM64 Android: out/android-arm64/libsteamworks4j.so
#
# Needs Valve's Steamworks SDK 1.65 unzipped so that downloads/steamsdk165/sdk/ exists, JDK 17 and the
# Android NDK. Everything else is fetched: upstream steamworks4j (pinned) and the gdx-jnigen code
# generator that writes its C++ from the Java sources.
#
# Optional: ZIG_PYTHON=<python with ziglang installed> also builds out/linux-arm64/ (not used by the app).
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
root=$(cd "$here/.." && pwd)
dl=$root/downloads
sdk=$dl/steamsdk165/sdk
s4j=${S4J_DIR:-$dl/steamworks4j}
s4j_commit=0161e4abcc39acc03205c35df19f712568faa3d1
work=$here/build

[ -f "$sdk/redistributable_bin/androidarm64/libsteam_api.so" ] || {
    echo "Steamworks SDK 1.65 not found. Download steamworks_sdk_165.zip from Valve and unzip it into" >&2
    echo "$dl/steamsdk165/ so that $sdk exists." >&2
    exit 1
}

sdkroot=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}
if [ -z "$sdkroot" ] && [ -f "$root/local.properties" ]; then
    sdkroot=$(sed -n 's/^sdk\.dir=//p' "$root/local.properties")
fi
ndk=$sdkroot/ndk/29.0.14206865/toolchains/llvm/prebuilt/linux-x86_64/bin
[ -x "$ndk/aarch64-linux-android30-clang++" ] || {
    echo "NDK 29.0.14206865 not found under '$sdkroot' (set ANDROID_HOME or sdk.dir in local.properties)." >&2
    exit 1
}
javahome=${JAVA_HOME:-$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")}
java=$javahome/bin

# 1. Upstream sources at a fixed commit.
if [ ! -d "$s4j/.git" ]; then
    git clone -q https://github.com/code-disaster/steamworks4j.git "$s4j"
fi
git -C "$s4j" checkout -q "$s4j_commit"

# 2. Upstream does not store its JNI C++; gdx-jnigen writes it from the "native" comments in the Java files.
jars=$dl/jnigen
mkdir -p "$jars"
fetch() { # url file sha256
    [ -s "$jars/$2" ] || curl -fsSL --retry 3 -o "$jars/$2" "$1"
    echo "$3  $jars/$2" | sha256sum -c --quiet
}
m2=https://repo1.maven.org/maven2
fetch "$m2/com/badlogicgames/gdx/gdx-jnigen/2.3.1/gdx-jnigen-2.3.1.jar" gdx-jnigen-2.3.1.jar \
    0a2195395c2d855a09f4c23a67418b1317f62dea26beeef06b5971c2b5f78642
fetch "$m2/com/github/javaparser/javaparser-core/3.14.14/javaparser-core-3.14.14.jar" javaparser-core-3.14.14.jar \
    6781985e2b17142bd07e1a7be59b793485cb026b37667377d16610ae98148b6e
gen=$jars/gen
rm -rf "$gen"
mkdir -p "$gen/wrapper" "$gen/server" "$gen/tool"
(
    cd "$s4j"
    mkdir -p java-wrapper/target server/target
    rm -rf java-wrapper/target/classes server/target/classes
    "$java/javac" -nowarn -encoding UTF-8 -d "$gen/wrapper" $(find java-wrapper/src/main/java -name '*.java')
    "$java/javac" -nowarn -encoding UTF-8 -cp "$gen/wrapper" -d "$gen/server" $(find server/src/main/java -name '*.java')
    # JNICodeGenerator expects the compiled classes at these paths.
    cp -r "$gen/wrapper" java-wrapper/target/classes
    cp -r "$gen/server" server/target/classes
    cp="$jars/gdx-jnigen-2.3.1.jar:$jars/javaparser-core-3.14.14.jar"
    "$java/javac" -nowarn -cp "$cp" -d "$gen/tool" jnigen/src/main/java/com/codedisaster/steamworks/jnigen/JNICodeGenerator.java
    "$java/java" -cp "$gen/tool:$cp" com.codedisaster.steamworks.jnigen.JNICodeGenerator > "$gen/log.txt"
)
ls "$s4j"/java-wrapper/src/main/native/com_codedisaster_steamworks_SteamAPI.cpp > /dev/null

# 3. Adapt a copy to the game's FAIR jar and to SDK 1.65, then compile.
rm -rf "$work"
mkdir -p "$work/src" "$here/out/android-arm64"
cp -r "$s4j/java-wrapper/src/main/native/." "$work/src/"
cp "$here/SteamFairAdditions.cpp" "$work/src/"
python3 -I "$here/patch.py" "$work/src"

"$ndk/aarch64-linux-android30-clang++" -std=c++11 -O2 -fPIC -shared -static-libstdc++ -DNDEBUG -DLINUX \
    -Wl,-z,max-page-size=16384 -Wl,--no-undefined \
    -I "$work/src" -I "$sdk/public/steam" "$work"/src/*.cpp \
    -L "$sdk/redistributable_bin/androidarm64" -lsteam_api \
    -o "$here/out/android-arm64/libsteamworks4j.so"
"$ndk/llvm-strip" "$here/out/android-arm64/libsteamworks4j.so"
echo "Built $here/out/android-arm64/libsteamworks4j.so"

if [ -n "${ZIG_PYTHON:-}" ]; then
    mkdir -p "$here/out/linux-arm64"
    "$ZIG_PYTHON" -m ziglang c++ -target aarch64-linux-gnu -std=c++11 -O2 -fPIC -shared -s -DNDEBUG -DLINUX \
        -I "$work/src" -I "$work/src/include/jni" -I "$work/src/include/jni/linux" -I "$sdk/public/steam" \
        "$work"/src/*.cpp -L "$sdk/redistributable_bin/linuxarm64" -lsteam_api \
        -o "$here/out/linux-arm64/libsteamworks4j-arm64.so"
fi

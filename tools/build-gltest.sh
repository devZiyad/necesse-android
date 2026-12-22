#!/usr/bin/env bash
# Compiles the graphics and input self-test into app/src/main/assets/gltest.jar.
# Only LWJGL's public API is needed at compile time, so it comes from Maven Central; at run time the app
# uses the LWJGL jars of your game install.
set -euo pipefail
root=$(cd "$(dirname "$0")/.." && pwd)
dl=$root/downloads/lwjgl
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
mkdir -p "$dl" "$root/app/src/main/assets"
cp=
for name in lwjgl lwjgl-glfw lwjgl-opengl lwjgl-openal; do
    jar=$dl/$name-3.4.1.jar
    [ -s "$jar" ] || curl -fsSL --retry 3 -o "$jar" "https://repo1.maven.org/maven2/org/lwjgl/$name/3.4.1/$name-3.4.1.jar"
    cp=$cp:$jar
done
javac --release 17 -d "$work" -cp "${cp#:}" "$root/gltest/GlTest.java"
jar --create --file "$root/app/src/main/assets/gltest.jar" -C "$work" .

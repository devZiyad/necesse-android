#!/usr/bin/env bash
# Compiles the self-test against the LWJGL jars of your own game install.
# Usage: tools/build-gltest.sh /path/to/Necesse
set -euo pipefail
root=$(cd "$(dirname "$0")/.." && pwd)
game=$1
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
javac --release 17 -d "$work" -cp "$game/lib/lwjgl-3.4.1.jar:$game/lib/lwjgl-glfw-3.4.1.jar:$game/lib/lwjgl-opengl-3.4.1.jar:$game/lib/lwjgl-openal-3.4.1.jar" "$root/gltest/GlTest.java"
jar --create --file "$root/app/src/main/assets/gltest.jar" -C "$work" .

#!/usr/bin/env bash
# Builds the two class patches the app loads with --patch-module, into the directory given:
#   necesse-desktop.jar  java.awt.Desktop that hands links to the app
#   necesse-base.jar     java.lang.Runtime whose exec turns the game's restart into a request to the app
# The Android runtime cannot start programs from app storage, and the game restarts itself by
# running a second Java. Needs a JDK 17 with src.zip, matching the Android runtime's patch level.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
out=$1
javahome=${JAVA_HOME:-$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")}
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

mkdir -p "$work/desktop/java/awt" "$work/base/java/lang" "$out"
cp "$here/patches/Desktop.java" "$work/desktop/java/awt/"
"$javahome/bin/javac" -nowarn --patch-module java.desktop="$work/desktop" -d "$work/desktop-classes" \
    "$work/desktop/java/awt/Desktop.java"
"$javahome/bin/jar" --create --file "$out/necesse-desktop.jar" -C "$work/desktop-classes" .

unzip -p "$javahome/lib/src.zip" java.base/java/lang/Runtime.java > "$work/base/java/lang/Runtime.java"
python3 -I - "$work/base/java/lang/Runtime.java" <<'PY'
import sys
path = sys.argv[1]
s = open(path).read()
old = '''    public Process exec(String[] cmdarray, String[] envp, File dir)
        throws IOException {
        return new ProcessBuilder(cmdarray)'''
new = '''    public Process exec(String[] cmdarray, String[] envp, File dir)
        throws IOException {
        String marker = System.getProperty("necesse.restart");
        if (marker != null && cmdarray != null) {
            for (String argument : cmdarray) {
                if ("RestartGameMain".equals(argument)) {
                    // The game restarts itself with a second Java, which cannot start here. Ask the app.
                    java.nio.file.Files.write(java.nio.file.Path.of(marker), new byte[0]);
                    return new RestartRequest();
                }
            }
        }
        return new ProcessBuilder(cmdarray)'''
assert s.count(old) == 1
s = s.replace(old, new)
cls = '''
    /** Stands for the restart program, which finished at once. */
    private static final class RestartRequest extends Process {
        public java.io.OutputStream getOutputStream() { return java.io.OutputStream.nullOutputStream(); }
        public java.io.InputStream getInputStream() { return java.io.InputStream.nullInputStream(); }
        public java.io.InputStream getErrorStream() { return java.io.InputStream.nullInputStream(); }
        public int waitFor() { return 0; }
        public int exitValue() { return 0; }
        public void destroy() { }
    }
'''
i = s.rindex('}')
s = s[:i] + cls + s[i:]
open(path, 'w').write(s)
PY
"$javahome/bin/javac" -nowarn -XDstringConcat=inline --patch-module java.base="$work/base" -d "$work/base-classes" "$work/base/java/lang/Runtime.java" 2>&1 | grep -v '^Note:' || true
# Only the changed class and its helper: the rest of java.lang.Runtime's nested classes stay the runtime's own.
"$javahome/bin/jar" --create --file "$out/necesse-base.jar" \
    -C "$work/base-classes" java/lang/Runtime.class \
    -C "$work/base-classes" 'java/lang/Runtime$RestartRequest.class'

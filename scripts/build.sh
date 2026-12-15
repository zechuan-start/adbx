#!/usr/bin/env bash
# Builds the phone-side dex, then the Go binary with the dex embedded, and installs it.
set -euo pipefail

root="$(cd "$(dirname "$0")/.." && pwd)"
: "${ANDROID_HOME:?ANDROID_HOME is not set}"
android_jar="$ANDROID_HOME/platforms/android-35/android.jar"
d8="$ANDROID_HOME/build-tools/36.1.0/d8"
install_dir="$HOME/.local/bin"

[[ -f "$android_jar" ]] || { echo "missing $android_jar" >&2; exit 1; }
[[ -x "$d8" ]] || { echo "missing $d8" >&2; exit 1; }
javac_version="$(javac -version 2>&1)"
[[ "$javac_version" == "javac 17"* ]] || { echo "need JDK 17 javac, got: $javac_version" >&2; exit 1; }

classes="$root/build/classes"
rm -rf "$classes" "$root/build/dex"
mkdir -p "$classes" "$root/build/dex"

find "$root/server/src" -name '*.java' > "$root/build/sources.txt"
# --release 8 with android.jar on the classpath (not bootclasspath): android.jar's
# java.lang.invoke lacks LambdaMetafactory.metafactory, which javac needs for lambdas.
javac --release 8 -encoding UTF-8 \
    -cp "$android_jar" -d "$classes" @"$root/build/sources.txt"

find "$classes" -name '*.class' > "$root/build/classes.txt"
"$d8" --release --min-api 34 --lib "$android_jar" --output "$root/build/dex" @"$root/build/classes.txt"
mv "$root/build/dex/classes.dex" "$root/build/adbx-server.dex"

mkdir -p "$install_dir"
(cd "$root" && go vet . && go test . && go build -o "$install_dir/adbx" .)
command -v adbx

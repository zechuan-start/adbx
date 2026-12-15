#!/usr/bin/env bash
# Builds the phone-side dex, then build/adbx for this machine with the dex embedded.
#
#   scripts/build.sh                  build build/adbx
#   scripts/build.sh --install DIR    also install it as DIR/adbx
#   scripts/build.sh --release        also build the release archives into build/release
#
# The version is $ADBX_VERSION, else `git describe --tags --always --dirty`.
set -euo pipefail

usage="usage: scripts/build.sh [--install DIR] [--release]"
install_dir=""
release=false
while (($#)); do
    case "$1" in
    --install)
        [[ $# -ge 2 && -n "$2" ]] || { echo "--install needs a directory; $usage" >&2; exit 2; }
        install_dir="$2"
        shift 2
        ;;
    --release)
        release=true
        shift
        ;;
    *)
        echo "$usage" >&2
        exit 2
        ;;
    esac
done

root="$(cd "$(dirname "$0")/.." && pwd)"
: "${ANDROID_HOME:?ANDROID_HOME is not set}"
android_jar="$ANDROID_HOME/platforms/android-35/android.jar"
d8="$ANDROID_HOME/build-tools/36.1.0/d8"

[[ -f "$android_jar" ]] || { echo "missing $android_jar" >&2; exit 1; }
[[ -x "$d8" ]] || { echo "missing $d8" >&2; exit 1; }
javac_version="$(javac -version 2>&1)"
[[ "$javac_version" == "javac 17"* ]] || { echo "need JDK 17 javac, got: $javac_version" >&2; exit 1; }
version="${ADBX_VERSION:-$(git -C "$root" describe --tags --always --dirty)}"
ldflags="-s -w -X main.version=$version"

classes="$root/build/classes"
rm -rf "$classes" "$root/build/dex"
mkdir -p "$classes" "$root/build/dex"

find "$root/server/src" -name '*.java' > "$root/build/sources.txt"
# --release 8 with android.jar on the classpath (not bootclasspath): android.jar's
# java.lang.invoke lacks LambdaMetafactory.metafactory, which javac needs for lambdas.
javac --release 8 -encoding UTF-8 \
    -cp "$android_jar" -d "$classes" @"$root/build/sources.txt"

# Server logic without Android classes, tested with plain java.
test_classes="$root/build/test-classes"
rm -rf "$test_classes"
javac --release 8 -encoding UTF-8 -d "$test_classes" \
    "$root/server/src/adbx/Settle.java" "$root/server/src/adbx/Motion.java" "$root/server/src/adbx/AdbxError.java" \
    "$root/server/test/adbx/"*.java
java -cp "$test_classes" adbx.SettleTest
java -cp "$test_classes" adbx.MotionTest

find "$classes" -name '*.class' > "$root/build/classes.txt"
"$d8" --release --min-api 34 --lib "$android_jar" --output "$root/build/dex" @"$root/build/classes.txt"
mv "$root/build/dex/classes.dex" "$root/build/adbx-server.dex"

cd "$root"
go vet .
go test .
go build -trimpath -ldflags "$ldflags" -o build/adbx .
echo "built build/adbx $version"

if [[ -n "$install_dir" ]]; then
    mkdir -p "$install_dir"
    # Copy then rename: overwriting a running or code-signed binary in place can break it.
    cp build/adbx "$install_dir/adbx.tmp"
    mv -f "$install_dir/adbx.tmp" "$install_dir/adbx"
    "$install_dir/adbx" version
fi

if $release; then
    out="build/release"
    stage="build/stage"
    rm -rf "$out" "$stage"
    mkdir -p "$out"
    for target in darwin/arm64 darwin/amd64 linux/amd64 linux/arm64 windows/amd64; do
        goos="${target%/*}"
        goarch="${target#*/}"
        dir="$stage/$goos-$goarch"
        mkdir -p "$dir"
        if [[ "$goos" == windows ]]; then
            GOOS="$goos" GOARCH="$goarch" CGO_ENABLED=0 go build -trimpath -ldflags "$ldflags" -o "$dir/adbx.exe" .
            zip -q -j "$out/adbx-$goos-$goarch.zip" "$dir/adbx.exe"
        else
            GOOS="$goos" GOARCH="$goarch" CGO_ENABLED=0 go build -trimpath -ldflags "$ldflags" -o "$dir/adbx" .
            # COPYFILE_DISABLE keeps macOS tar from adding ._ metadata files.
            COPYFILE_DISABLE=1 tar -C "$dir" -czf "$out/adbx-$goos-$goarch.tar.gz" adbx
        fi
    done
    (cd "$out" && shasum -a 256 adbx-* > checksums.txt)
    rm -rf "$stage"
    echo "release $version:"
    ls -l "$out"
fi

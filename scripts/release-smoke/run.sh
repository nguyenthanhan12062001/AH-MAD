#!/usr/bin/env bash
set -euo pipefail

if [[ $# -lt 3 || $# -gt 4 ]]; then
    echo "Usage: $0 ADB_SERIAL RELEASE_APK GGUF_FIXTURE [GPU_PACKAGE.gz]" >&2
    exit 2
fi
release_serial=$1
release_apk=$(realpath "$2")
release_model=$(realpath "$3")
release_sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/.local/share/android-toolchain/android-sdk}}
release_java=${JAVA_HOME:-$HOME/.local/share/android-toolchain/jdk17}
release_tools=$(printf '%s\n' "$release_sdk"/build-tools/* | sort -V | tail -1)
release_platform=$(printf '%s\n' "$release_sdk"/platforms/* | sort -V | tail -1)
release_here=$(cd "$(dirname "$0")" && pwd)
release_work=$(mktemp -d -t androidharness-release-probe.XXXXXXXX)
release_stage="/data/local/tmp/androidharness-release-probe-$$"
release_abi=$(adb -s "$release_serial" shell getprop ro.product.cpu.abi | tr -d '\r')

cleanup() {
    rm -rf "$release_work"
    adb -s "$release_serial" shell rm -rf "$release_stage" >/dev/null 2>&1 || true
}
trap cleanup EXIT

mkdir -p "$release_work/classes"
"$release_java/bin/javac" -source 17 -target 17 -d "$release_work/classes" "$release_here/ReleaseProbe.java"
"$release_java/bin/jar" --create --file "$release_work/probe.jar" -C "$release_work/classes" .
JAVA_HOME="$release_java" "$release_tools/d8" --release --min-api 26 \
    --lib "$release_platform/android.jar" --output "$release_work/probe-dex.jar" "$release_work/probe.jar"

adb -s "$release_serial" shell mkdir -p "$release_stage/lib"
adb -s "$release_serial" push "$release_work/probe-dex.jar" "$release_stage/probe.jar" >/dev/null
adb -s "$release_serial" push "$release_apk" "$release_stage/app.apk" >/dev/null
adb -s "$release_serial" push "$release_model" "$release_stage/model.gguf" >/dev/null
# app_process cannot load native libraries from inside an APK path; extract them
# into a real directory and point java.library.path there.
mkdir -p "$release_work/apklib"
unzip -q -o "$release_apk" "lib/$release_abi/*.so" -d "$release_work/apklib" || true
for native_lib in "$release_work/apklib/lib/$release_abi"/*.so; do
    [ -f "$native_lib" ] || continue
    adb -s "$release_serial" push "$native_lib" "$release_stage/lib/$(basename "$native_lib")" >/dev/null
done
release_gpu_path=""
if [[ $# -eq 4 ]]; then
    gzip -dc "$4" > "$release_work/libggml-vulkan.so"
    release_gpu_path="$release_stage/libggml-vulkan.so"
    adb -s "$release_serial" push "$release_work/libggml-vulkan.so" "$release_gpu_path" >/dev/null
    adb -s "$release_serial" shell chmod 444 "$release_gpu_path"
fi
set +e
printf -v release_cmd 'CLASSPATH=%q app_process -Djava.library.path=%q /system/bin ReleaseProbe %q %q' \
    "$release_stage/probe.jar:$release_stage/app.apk" "$release_stage/lib" \
    "$release_stage/model.gguf" "$release_gpu_path"
adb -s "$release_serial" shell "$release_cmd" >"$release_work/result.log" 2>&1
release_status=$?
set -e
cat "$release_work/result.log"
# The probe deliberately uses the same SIGKILL termination as Android. An
# assertion, JNI abort, or any failure before the success marker still fails.
if [[ $release_status -ne 137 ]] || ! grep -qx RELEASE_PROBE_OK "$release_work/result.log"; then
    echo "Release probe failed (exit $release_status). Files retained at $release_stage" >&2
    exit 1
fi

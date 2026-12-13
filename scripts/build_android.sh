
#!/usr/bin/env bash
#
# Build the native payload that ships inside the Android app.
#
# Produces:
#   libollama.so
#   libllama-server.so
#   libc++_shared.so
#
# All three are packaged as Android native libraries. libollama.so is
# executable; libc++_shared.so is its required Android C++ runtime.
#
# Requirements: Go, CMake >= 3.24, Ninja (recommended), Android NDK r26+.
#
# Usage:
#   scripts/build_android.sh
#   scripts/build_android.sh -a x86_64
#   OLLAMA_ANDROID_SKIP_LLAMA_SERVER=1 scripts/build_android.sh
#
set -eu

cd "$(dirname "$0")/.."
REPO_ROOT="$(pwd)"

ABI="${OLLAMA_ANDROID_ABI:-arm64-v8a}"
API_LEVEL="${OLLAMA_ANDROID_API_LEVEL:-26}"
OUT_DIR="${OLLAMA_ANDROID_OUT_DIR:-dist/android}"
SKIP_LLAMA_SERVER="${OLLAMA_ANDROID_SKIP_LLAMA_SERVER:-0}"
JNI_LIBS_DIR="${OLLAMA_ANDROID_JNI_LIBS_DIR:-android/app/src/main/jniLibs}"
ASSETS_LICENSE_DIR="android/app/src/main/assets/licenses"

status() { echo >&2 ">>> $*"; }
fail() {
    echo >&2 "!!! $*"
    exit 1
}

usage() {
    cat >&2 <<'EOF'
usage: scripts/build_android.sh [-a <abi>] [-h]

  -a <abi>  Android ABI: arm64-v8a (default), x86_64, or armeabi-v7a
  -h        show this help

Environment:
  OLLAMA_ANDROID_ABI
  OLLAMA_ANDROID_API_LEVEL
  OLLAMA_ANDROID_OUT_DIR
  OLLAMA_ANDROID_JNI_LIBS_DIR
  OLLAMA_ANDROID_SKIP_LLAMA_SERVER=1
  ANDROID_NDK_HOME / ANDROID_NDK_ROOT / ANDROID_NDK / ANDROID_HOME
EOF
    exit 1
}

while getopts "a:h" OPTION; do
    case "$OPTION" in
        a) ABI="$OPTARG" ;;
        h) usage ;;
        *) usage ;;
    esac
done

case "$ABI" in
    arm64-v8a)
        GOARCH_VAL=arm64
        NDK_TRIPLE=aarch64-linux-android
        ;;
    x86_64)
        GOARCH_VAL=amd64
        NDK_TRIPLE=x86_64-linux-android
        ;;
    armv7a | armeabi-v7a)
        GOARCH_VAL=arm
        NDK_TRIPLE=armv7a-linux-androideabi
        ;;
    *)
        fail "unsupported ABI: $ABI"
        ;;
esac

find_ndk() {
    for candidate in \
        "${ANDROID_NDK_HOME:-}" \
        "${ANDROID_NDK_ROOT:-}" \
        "${ANDROID_NDK:-}" \
        "${ANDROID_NDK_LATEST_HOME:-}"; do
        if [ -n "$candidate" ] && [ -d "$candidate" ]; then
            echo "$candidate"
            return 0
        fi
    done

    for sdk in "${ANDROID_HOME:-}" "${ANDROID_SDK_ROOT:-}" \
        "$HOME/Android/Sdk" "$HOME/Library/Android/sdk"; do
        if [ -n "$sdk" ] && [ -d "$sdk/ndk" ]; then
            latest="$(ls -1 "$sdk/ndk" | sort -V | tail -1)"
            if [ -n "$latest" ] && [ -d "$sdk/ndk/$latest" ]; then
                echo "$sdk/ndk/$latest"
                return 0
            fi
        fi
    done

    return 1
}

NDK="$(find_ndk || true)"
[ -n "$NDK" ] || fail "Android NDK not found. Set ANDROID_NDK_HOME."

case "$(uname -s)" in
    Darwin) HOST_TAG=darwin-x86_64 ;;
    Linux) HOST_TAG=linux-x86_64 ;;
    *) fail "unsupported build host: $(uname -s)" ;;
esac

TOOLCHAIN="$NDK/toolchains/llvm/prebuilt/$HOST_TAG"
[ -d "$TOOLCHAIN" ] || fail "NDK toolchain not found: $TOOLCHAIN"

CLANG="$TOOLCHAIN/bin/${NDK_TRIPLE}${API_LEVEL}-clang"
CLANGXX="$TOOLCHAIN/bin/${NDK_TRIPLE}${API_LEVEL}-clang++"

if [ ! -x "$CLANG" ]; then
    CLANG="$TOOLCHAIN/bin/${NDK_TRIPLE}-clang"
    CLANGXX="$TOOLCHAIN/bin/${NDK_TRIPLE}-clang++"
fi

[ -x "$CLANG" ] || fail "NDK clang not found: $CLANG"

case "$OUT_DIR" in
    /*) OUT_BASE="$OUT_DIR" ;;
    *) OUT_BASE="$REPO_ROOT/$OUT_DIR" ;;
esac

case "$JNI_LIBS_DIR" in
    /*) JNI_LIBS_BASE="$JNI_LIBS_DIR" ;;
    *) JNI_LIBS_BASE="$REPO_ROOT/$JNI_LIBS_DIR" ;;
esac

case "$ASSETS_LICENSE_DIR" in
    /*) ASSETS_LICENSE_BASE="$ASSETS_LICENSE_DIR" ;;
    *) ASSETS_LICENSE_BASE="$REPO_ROOT/$ASSETS_LICENSE_DIR" ;;
esac

mkdir -p \
    "$OUT_BASE/$ABI" \
    "$JNI_LIBS_BASE/$ABI" \
    "$ASSETS_LICENSE_BASE"

VERSION="${VERSION:-$(git describe --tags --first-parent --abbrev=7 --long --dirty --always 2>/dev/null | sed -e 's/^v//g' || echo "0.0.0")}"

# ---------------------------------------------------------------------------
# 1. Locate the Android NDK C++ shared runtime.
# ---------------------------------------------------------------------------

find_cxx_runtime() {
    local candidate

    for candidate in \
        "$TOOLCHAIN/sysroot/usr/lib/$NDK_TRIPLE/$API_LEVEL/libc++_shared.so" \
        "$TOOLCHAIN/sysroot/usr/lib/$NDK_TRIPLE/libc++_shared.so" \
        "$TOOLCHAIN/sysroot/usr/lib/$NDK_TRIPLE/../libc++_shared.so"; do
        if [ -f "$candidate" ]; then
            echo "$candidate"
            return 0
        fi
    done

    # NDK layouts vary. Search the sysroot for the matching ABI runtime.
    find "$TOOLCHAIN/sysroot/usr/lib" \
        -name libc++_shared.so -type f 2>/dev/null |
        while IFS= read -r candidate; do
            case "$ABI:$candidate" in
                arm64-v8a:*aarch64* | x86_64:*x86_64* | armeabi-v7a:*arm*)
                    echo "$candidate"
                    exit 0
                    ;;
            esac
        done
}

CXX_RUNTIME="$(find_cxx_runtime || true)"
[ -n "$CXX_RUNTIME" ] && [ -f "$CXX_RUNTIME" ] ||
    fail "Android libc++_shared.so not found in NDK sysroot"

status "Using C++ runtime: $CXX_RUNTIME"

# ---------------------------------------------------------------------------
# 2. llama.cpp inference server.
# ---------------------------------------------------------------------------

LLAMA_STAGE="$OUT_BASE/$ABI/payload"
LLAMA_BUILD="$REPO_ROOT/build/android-$ABI"

if [ "$SKIP_LLAMA_SERVER" != "1" ]; then
    status "Building llama-server for $ABI (API $API_LEVEL)"

    GENERATOR_ARGS=""
    if command -v ninja >/dev/null 2>&1; then
        GENERATOR_ARGS="-G Ninja"
    fi

    # shellcheck disable=SC2086
    cmake -S llama/server -B "$LLAMA_BUILD" $GENERATOR_ARGS \
        -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
        -DANDROID_ABI="$ABI" \
        -DANDROID_PLATFORM="android-$API_LEVEL" \
        -DCMAKE_BUILD_TYPE=Release \
        -DCMAKE_INSTALL_PREFIX="$LLAMA_STAGE" \
        -DCMAKE_EXE_LINKER_FLAGS="-Wl,-z,max-page-size=16384" \
        -DBUILD_SHARED_LIBS=OFF \
        -DGGML_BACKEND_DL=OFF \
        -DGGML_NATIVE=OFF \
        -DGGML_OPENMP=OFF \
        -DGGML_LLAMAFILE=OFF \
        -DGGML_CPU_ALL_VARIANTS=OFF \
        -DLLAMA_CURL=OFF \
        -DLLAMA_OPENSSL=OFF \
        -DOLLAMA_RUNNER_DIR=

    cmake --build "$LLAMA_BUILD" --target llama-server \
        -j "${OLLAMA_BUILD_PARALLEL:-$(getconf _NPROCESSORS_ONLN 2>/dev/null || echo 4)}"

    cmake --install "$LLAMA_BUILD" --component llama-server --prefix "$LLAMA_STAGE"
else
    status "Reusing existing llama-server build in $LLAMA_STAGE"
fi

LLAMA_SERVER_BIN="$LLAMA_STAGE/lib/ollama/llama-server"
[ -f "$LLAMA_SERVER_BIN" ] || fail "llama-server missing: $LLAMA_SERVER_BIN"

STRIP_BIN="$TOOLCHAIN/bin/llvm-strip"
if [ -x "$STRIP_BIN" ]; then
    before="$(wc -c < "$LLAMA_SERVER_BIN" | tr -d ' ')"
    "$STRIP_BIN" --strip-debug "$LLAMA_SERVER_BIN" 2>/dev/null || true
    after="$(wc -c < "$LLAMA_SERVER_BIN" | tr -d ' ')"
    status "llama-server: $before -> $after bytes"
fi

cp -f "$LLAMA_SERVER_BIN" "$JNI_LIBS_BASE/$ABI/libllama-server.so"
cp -f "$LLAMA_SERVER_BIN" "$OUT_BASE/$ABI/libllama-server.so"

for license in "$LLAMA_STAGE"/lib/ollama/*LICENSE*; do
    [ -f "$license" ] && cp -f "$license" "$ASSETS_LICENSE_BASE/" || true
done

# ---------------------------------------------------------------------------
# 3. Build Ollama.
# ---------------------------------------------------------------------------

build_ollama_android() {
    extra_ldflags="${1:-}"

    status "Building Ollama for android/$GOARCH_VAL (API $API_LEVEL)"

    GOOS=android GOARCH="$GOARCH_VAL" CGO_ENABLED=1 \
        CC="$CLANG" CXX="$CLANGXX" \
        AR="$TOOLCHAIN/bin/llvm-ar" \
        NM="$TOOLCHAIN/bin/llvm-nm" \
        STRIP="$TOOLCHAIN/bin/llvm-strip" \
        CGO_CFLAGS="-O3 -fPIC" \
        CGO_CXXFLAGS="-O3 -fPIC" \
        CGO_LDFLAGS="$extra_ldflags" \
        go build -trimpath \
        -ldflags="-w -s -X=github.com/ollama/ollama/version.Version=$VERSION" \
        -o "$JNI_LIBS_BASE/$ABI/libollama.so" .
}

command -v go >/dev/null 2>&1 || fail "Go toolchain not found"

if ! build_ollama_android "-Wl,-z,max-page-size=16384"; then
    status "Retrying Ollama without 16 KB page-size linker flag"
    build_ollama_android "" ||
        fail "Ollama Android build failed"
fi

[ -f "$JNI_LIBS_BASE/$ABI/libollama.so" ] ||
    fail "libollama.so was not produced"

# ---------------------------------------------------------------------------
# 4. Package all three native payload files.
# ---------------------------------------------------------------------------

status "Copying Ollama executable and C++ runtime"

cp -f "$CXX_RUNTIME" "$JNI_LIBS_BASE/$ABI/libc++_shared.so"
cp -f "$CXX_RUNTIME" "$OUT_BASE/$ABI/libc++_shared.so"

cp -f "$JNI_LIBS_BASE/$ABI/libollama.so" "$OUT_BASE/$ABI/libollama.so"

chmod 0755 \
    "$JNI_LIBS_BASE/$ABI/libollama.so" \
    "$JNI_LIBS_BASE/$ABI/libllama-server.so" \
    "$JNI_LIBS_BASE/$ABI/libc++_shared.so"

# ---------------------------------------------------------------------------
# 5. Validate final payload.
# ---------------------------------------------------------------------------

for file in \
    libollama.so \
    libllama-server.so \
    libc++_shared.so; do

    [ -s "$JNI_LIBS_BASE/$ABI/$file" ] ||
        fail "Missing or empty native payload: $file"

    [ -s "$OUT_BASE/$ABI/$file" ] ||
        fail "Missing or empty output payload: $file"
done

status "Native payload successfully built for $ABI:"
ls -lh "$JNI_LIBS_BASE/$ABI"
status "Output payload:"
ls -lh "$OUT_BASE/$ABI"
status "BUILD COMPLETE"
status "Next: cd android && ./gradlew assembleDebug"

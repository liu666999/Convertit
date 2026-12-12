#!/usr/bin/env bash
# Experimental local build; supply licensed QNN-enabled ORT and matching headers.
set -euo pipefail
if [[ $# != 5 ]]; then
  echo "Usage: $0 SHERPA_SOURCE ORT_INCLUDE RUNTIME_LIB_DIR NDK OUTPUT_PREFIX" >&2
  exit 2
fi
source_dir="$(realpath "$1")"
export SHERPA_ONNXRUNTIME_INCLUDE_DIR="$(realpath "$2")"
export SHERPA_ONNXRUNTIME_LIB_DIR="$(realpath "$3")"
ndk="$(realpath "$4")"
prefix="$(realpath -m "$5")"
script_dir="$(cd "$(dirname "$0")" && pwd)"
test -f "$SHERPA_ONNXRUNTIME_INCLUDE_DIR/onnxruntime_cxx_api.h"
test -f "$SHERPA_ONNXRUNTIME_INCLUDE_DIR/onnxruntime_c_api.h"
test -f "$ndk/build/cmake/android.toolchain.cmake"
for backend in ${QNN_BACKENDS:-htp gpu}; do
  python3 "$script_dir/check-qnn-runtime.py" "$SHERPA_ONNXRUNTIME_LIB_DIR" "$backend"
done
python3 "$script_dir/prepare-qnn-sherpa.py" "$source_dir"
build="$(mktemp -d)"
trap 'rm -rf "$build"' EXIT
cmake -S "$source_dir" -B "$build" \
  -DCMAKE_TOOLCHAIN_FILE="$ndk/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-24 \
  -DANDROID_STL=c++_shared -DCMAKE_BUILD_TYPE=Release \
  -DCMAKE_INSTALL_PREFIX="$prefix" -DBUILD_SHARED_LIBS=ON \
  -DCMAKE_SHARED_LINKER_FLAGS="-Wl,-z,max-page-size=16384" \
  -DSHERPA_ONNX_USE_PRE_INSTALLED_ONNXRUNTIME_IF_AVAILABLE=ON \
  -DSHERPA_ONNX_ENABLE_C_API=ON -DSHERPA_ONNX_ENABLE_TESTS=OFF \
  -DSHERPA_ONNX_ENABLE_TTS=OFF -DSHERPA_ONNX_ENABLE_BINARY=OFF \
  -DSHERPA_ONNX_ENABLE_WEBSOCKET=OFF -DSHERPA_ONNX_ENABLE_PORTAUDIO=OFF -DSHERPA_ONNX_ENABLE_PYTHON=OFF
cmake --build "$build" --parallel "${JOBS:-2}"
cmake --install "$build"
test -f "$prefix/lib/libsherpa-onnx-c-api.so"
mkdir -p "$prefix/include/onnxruntime"
cp -a "$SHERPA_ONNXRUNTIME_INCLUDE_DIR"/. "$prefix/include/onnxruntime/"
for lib in "$SHERPA_ONNXRUNTIME_LIB_DIR"/*.so; do cp -L "$lib" "$prefix/lib/"; done
readelf -d "$prefix/lib/libsherpa-onnx-c-api.so"
echo "Experimental build complete; device inference and packaged dependencies still require verification."

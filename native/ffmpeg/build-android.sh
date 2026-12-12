#!/usr/bin/env bash
set -euo pipefail
# Usage: build-android.sh ABI FFMPEG_SOURCE LAME_SOURCE OUTPUT
abi="$1"
ffmpeg="$(realpath "$2")"
lame="$(realpath "$3")"
mkdir -p "$4"
prefix="$(realpath "$4")"
ndk="${ANDROID_NDK_HOME:?Set ANDROID_NDK_HOME}"
toolchain="$ndk/toolchains/llvm/prebuilt/linux-x86_64"
case "$abi" in
  arm64-v8a) arch=aarch64; triple=aarch64-linux-android; host=$triple ;;
  armeabi-v7a) arch=arm; triple=armv7a-linux-androideabi; host=arm-linux-androideabi ;;
  x86_64) arch=x86_64; triple=x86_64-linux-android; host=$triple ;;
  *) echo "Unsupported ABI: $abi" >&2; exit 1 ;;
esac
export CC="$toolchain/bin/${triple}21-clang"
export CXX="$toolchain/bin/${triple}21-clang++"
export AR="$toolchain/bin/llvm-ar"
export RANLIB="$toolchain/bin/llvm-ranlib"
export STRIP="$toolchain/bin/llvm-strip"
export CFLAGS="-O2 -fPIC"
export LDFLAGS="-Wl,-z,max-page-size=16384"
ogg="$(realpath "${5:?libogg source required}")"
vorbis="$(realpath "${6:?libvorbis source required}")"
opus="$(realpath "${7:?libopus source required}")"
amr="$(realpath "${8:?opencore-amr source required}")"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
mkdir "$work/lame" "$work/ffmpeg"
cd "$work/lame"
"$lame/configure" --host="$host" --prefix="$prefix" --disable-shared --enable-static --disable-frontend
make -j"$(nproc)"
make install
export PKG_CONFIG_PATH=""
export PKG_CONFIG_LIBDIR="$prefix/lib/pkgconfig"
export CPPFLAGS="-I$prefix/include"
export LDFLAGS="-L$prefix/lib -Wl,-z,max-page-size=16384"
for component in ogg vorbis opus amr; do
  mkdir "$work/$component"
  cd "$work/$component"
  source_dir="${!component}"
  args=()
  if [[ "$component" == vorbis ]]; then args+=(--with-ogg="$prefix"); fi
  "$source_dir/configure" --host="$host" --prefix="$prefix" --disable-shared --enable-static "${args[@]}"
  make -j"$(nproc)"
  make install
done
cd "$work/ffmpeg"
export PKG_CONFIG_PATH=""
export PKG_CONFIG_LIBDIR="$prefix/lib/pkgconfig"
"$ffmpeg/configure" --prefix="$prefix" --target-os=android --arch="$arch" \
  --enable-cross-compile --cc="$CC" --cxx="$CXX" --ar="$AR" --ranlib="$RANLIB" --strip="$STRIP" \
  --sysroot="$toolchain/sysroot" --enable-pic --enable-static --disable-shared \
  --disable-programs --disable-doc --disable-debug --disable-autodetect --disable-network \
  --disable-asm --enable-libmp3lame --enable-libvorbis --enable-libopus --enable-version3 --enable-libopencore-amrnb --enable-libopencore-amrwb --disable-decoder=amrnb --disable-decoder=amrwb --pkg-config-flags=--static --extra-cflags="-I$prefix/include -fPIC" \
  --extra-ldflags="-L$prefix/lib -Wl,-z,max-page-size=16384"
make -j"$(nproc)"
make install

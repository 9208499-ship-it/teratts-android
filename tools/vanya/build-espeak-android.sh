#!/usr/bin/env bash
# eSpeak NG 1.52.0 for Android arm64-v8a: libespeak-ng.so, loaded at run time by Малёк Ванёк's front end
# (rust/src/vanya.rs). The same version the voice's pronunciation table was made with (vanya.json: espeak_version);
# its Russian data ships with the voice download, not in the APK. GPL-3.0, as TeraTTS.
# Usage: build-espeak-android.sh <ndk dir> <output dir>
set -euo pipefail
NDK="$1"
OUT="$2"
VER=1.52.0
work="$(mktemp -d)"
curl -fsSL "https://github.com/espeak-ng/espeak-ng/archive/refs/tags/$VER.tar.gz" | tar xz -C "$work"
src="$work/espeak-ng-$VER"
cmake -S "$src" -B "$work/build" \
  -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-24 \
  -DCMAKE_BUILD_TYPE=Release -DBUILD_SHARED_LIBS=ON -DCMAKE_PLATFORM_NO_VERSIONED_SONAME=ON \
  -DUSE_ASYNC=OFF -DUSE_MBROLA=OFF -DUSE_LIBSONIC=OFF -DUSE_LIBPCAUDIO=OFF \
  -DUSE_KLATT=OFF -DUSE_SPEECHPLAYER=OFF -DCOMPILE_INTONATIONS=OFF \
  -DCMAKE_SHARED_LINKER_FLAGS="-Wl,-z,max-page-size=16384"
cmake --build "$work/build" --target espeak-ng -j "$(nproc)"
lib="$(find "$work/build" -name 'libespeak-ng.so*' -type f | head -1)"
[ -n "$lib" ] || { echo "libespeak-ng.so not built"; exit 1; }
mkdir -p "$OUT"
cp -L "$lib" "$OUT/libespeak-ng.so"
"$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip" --strip-unneeded "$OUT/libespeak-ng.so"
ls -la "$OUT/libespeak-ng.so"

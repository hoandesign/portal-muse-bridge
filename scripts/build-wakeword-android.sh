#!/usr/bin/env bash
# Builds libmuse_wakeword_jni.so for Android (arm64-v8a + armeabi-v7a, API 28)
# using Meta's official Hey Muse runner (app/src/main/cpp/muse_wakeword) and
# the three SHA-256-pinned Espressif component archives (ExecuTorch, ESP-NN,
# TFLite Micro microfrontend).
#
# Output: app/build/wakeword-jniLibs/<abi>/libmuse_wakeword_jni.so
set -euo pipefail

ROOT=$(CDPATH='' cd -- "$(dirname -- "$0")/.." && pwd)
WW="$ROOT/app/src/main/cpp/muse_wakeword"
JNI_SRC="$ROOT/app/src/main/cpp/wakeword_jni.c"
OUT="$ROOT/app/build/wakeword-jniLibs"
CACHE="$ROOT/.gradle/wakeword-archives"
REGISTRY="https://components-file.espressif.com/components"

ARCHIVES=(
  "pytorch/executorch|1.6.0-dev.20261112|pytorch__executorch-v1.6.0-dev.20261112.zip|7885747a7a47fe81b72f52b52884c122439a3304b117d0774dc05af3e03ba312"
  "espressif/esp-nn|1.5.0|espressif__esp-nn-v1.5.0.zip|50bdc2b89b54c1fae5d308a5961bb7a261453bbcc4e384ff1c696dea7514e1ce"
  "esphome/esp-micro-speech-features|1.2.3|esphome__esp-micro-speech-features-v1.2.3.zip|052a8f32e7a82f49593bfdc067638a8cee6542443726d1a7e5b01b3bd9d67eac"
)

die() { printf 'wakeword-android build failed: %s\n' "$*" >&2; exit 1; }

find_ndk() {
  for cand in "${ANDROID_NDK_HOME:-}" "${ANDROID_NDK_LATEST_HOME:-}" "${ANDROID_NDK_ROOT:-}"; do
    if [[ -n "$cand" && -d "$cand/toolchains/llvm/prebuilt" ]]; then
      printf '%s\n' "$cand"
      return 0
    fi
  done
  local sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/opt/android-sdk}}"
  if [[ -d "$sdk/ndk" ]]; then
    local latest
    latest=$(ls -1 "$sdk/ndk" | sort -V | tail -n 1)
    if [[ -n "$latest" && -d "$sdk/ndk/$latest/toolchains/llvm/prebuilt" ]]; then
      printf '%s\n' "$sdk/ndk/$latest"
      return 0
    fi
  fi
  return 1
}

NDK=$(find_ndk) || die "Android NDK not found (set ANDROID_NDK_HOME or install via sdkmanager)"
HOST_TAG=$(ls -1 "$NDK/toolchains/llvm/prebuilt" | head -n 1)
TOOLCHAIN="$NDK/toolchains/llvm/prebuilt/$HOST_TAG/bin"
[[ -d "$TOOLCHAIN" ]] || die "NDK LLVM toolchain not found at $TOOLCHAIN"

for tool in unzip sha256sum curl; do
  command -v "$tool" >/dev/null || die "$tool is required"
done

mkdir -p "$CACHE" "$OUT"
WORK=$(mktemp -d "$ROOT/app/build/.ww-android.XXXXXX")
trap 'rm -rf -- "$WORK"' EXIT
SRC="$WORK/src"
mkdir -p "$SRC"

for entry in "${ARCHIVES[@]}"; do
  IFS='|' read -r name version file sha <<<"$entry"
  archive="$CACHE/$file"
  if [[ ! -f "$archive" ]]; then
    printf 'Downloading %s %s...\n' "$name" "$version"
    curl -fsSL --retry 3 -o "$archive.part" "$REGISTRY/$name/$version/$file" ||
      die "failed to download $name $version"
    mv -- "$archive.part" "$archive"
  fi
  actual=$(sha256sum -- "$archive" | awk '{print $1}')
  if [[ "$actual" != "$sha" ]]; then
    rm -f -- "$archive"
    die "$file SHA-256 mismatch (got $actual)"
  fi
  dir="$SRC/${name#*/}"
  mkdir -p "$dir"
  unzip -q -o "$archive" -d "$dir"
done

ET="$SRC/executorch"
NN="$SRC/esp-nn"
MF="$SRC/esp-micro-speech-features"

mapfile -t et_core < <(sed -n '/^set(ET_CORE_SRCS/,/^)/p' "$ET/et_generated.cmake" | grep -o '"src/[^"]*"' | tr -d '"')
mapfile -t et_espnn < <(sed -n '/^set(ET_ESPNN_SRCS/,/^)/p' "$ET/et_generated.cmake" | grep -o '"src/[^"]*"' | tr -d '"')
(( ${#et_core[@]} > 10 && ${#et_espnn[@]} == 3 )) || die "unexpected ExecuTorch source lists"

COMMON=(-O2 -fPIC -ffunction-sections -fdata-sections -DNDEBUG -w)
ETDEF=(-DC10_USING_CUSTOM_GENERATED_MACROS -DET_USE_BUILTIN_FUNCTION_NAME=0
       -DFLATBUFFERS_MAX_ALIGNMENT=1024 -DET_ENABLE_PROGRAM_VERIFICATION=1
       -DET_LOG_ENABLED=0 -DET_MIN_LOG_LEVEL=Error)
CXXONLY=(-std=c++17 -fno-exceptions -fno-rtti -fno-threadsafe-statics)
INC_ET=(-I"$ET/include" -I"$ET/priv_include")
INC_NN=(-I"$NN/include" -I"$NN/src/common")
INC_MF=(-I"$MF/include")
MAXJ=$(nproc 2>/dev/null || echo 2)

build_abi() {
  local abi=$1 target=$2
  local cc="$TOOLCHAIN/${target}-clang"
  local cxx="$TOOLCHAIN/${target}-clang++"
  local strip_bin="$TOOLCHAIN/llvm-strip"
  [[ -x "$cc" && -x "$cxx" ]] || die "compiler missing for $abi ($cc)"

  local obj="$WORK/obj-$abi"
  mkdir -p "$obj" "$OUT/$abi"

  local pids=() failed=0 n=0
  compile_one() {
    local lang=$1 src=$2; shift 2
    local out_o="$obj/$(printf '%s' "$src" | sha256sum | cut -c1-12)-$(basename "$src").o"
    if [[ "$lang" == c++ ]]; then
      "$cxx" "${COMMON[@]}" "${CXXONLY[@]}" "$@" -c "$src" -o "$out_o"
    else
      "$cc" "${COMMON[@]}" -std=c11 "$@" -c "$src" -o "$out_o"
    fi
  }
  add() {
    compile_one "$@" &
    pids+=("$!")
    n=$((n + 1))
    if (( ${#pids[@]} >= MAXJ )); then
      wait "${pids[0]}" || failed=1
      pids=("${pids[@]:1}")
    fi
  }

  for f in "${et_core[@]}" "${et_espnn[@]}"; do
    add c++ "$ET/$f" -I"$WW/host" "${INC_ET[@]}" "${INC_NN[@]}" "${ETDEF[@]}"
  done
  add c++ "$WW/host/et_pal.cpp" "${INC_ET[@]}" "${ETDEF[@]}"
  for f in "$NN"/src/*/*_ansi.c "$NN"/src/convolution/esp_nn_conv_opt.c \
           "$NN"/src/convolution/esp_nn_depthwise_conv_opt.c "$NN"/src/softmax/esp_nn_softmax_opt.c \
           "$NN"/src/common/esp_nn_multicore.c; do
    add cc "$f" -I"$WW/host" "${INC_NN[@]}" -DCONFIG_NN_OPTIMIZED=1
  done
  for f in "$MF"/src/*.c; do
    add cc "$f" "${INC_MF[@]}" -I"$MF/src"
  done
  add cc "$WW/ww_frontend.c" -I"$WW" -I"$WW/include" "${INC_MF[@]}" -ffp-contract=off
  add cc "$WW/ww_detector.c" -I"$WW" -I"$WW/include"
  add c++ "$WW/ww_runner_espnn.cpp" -I"$WW" -I"$WW/include" "${INC_ET[@]}" "${ETDEF[@]}"
  add cc "$JNI_SRC" -I"$WW/include"

  local pte="$WW/models/hey_muse.pte"
  sed -e "s|@HEY_MUSE_PTE_PATH@|$pte|" -e "s|@HEY_MUSE_PTE_LEN@|$(stat -c %s "$pte")|" \
      "$WW/hey_muse_pte.S.in" > "$obj/hey_muse_pte.S"
  add cc "$obj/hey_muse_pte.S"

  for pid in "${pids[@]}"; do
    wait "$pid" || failed=1
  done
  (( ! failed )) || die "compilation failed for $abi"

  local so_part="$OUT/$abi/libmuse_wakeword_jni.so.part"
  "$cxx" -shared -static-libstdc++ -o "$so_part" "$obj"/*.o \
      -Wl,--gc-sections -Wl,-O1 -Wl,-z,noexecstack -Wl,-z,relro,-z,now -lm -llog
  [[ -x "$strip_bin" ]] && "$strip_bin" --strip-unneeded "$so_part" 2>/dev/null || true
  mv -- "$so_part" "$OUT/$abi/libmuse_wakeword_jni.so"
  printf 'Built %s/libmuse_wakeword_jni.so (%s bytes, %d objects)\n' \
    "$abi" "$(stat -c %s "$OUT/$abi/libmuse_wakeword_jni.so")" "$n"
}

build_abi "arm64-v8a" "aarch64-linux-android28"
build_abi "armeabi-v7a" "armv7a-linux-androideabi28"

#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
root="${PHUB_LLAMA_CACHE:-$PWD/.gradle/phub-llm}"
rev=d0a75b311e636c2aee571ba7ef0b555a60370523
src="$root/llama.cpp"
if [[ ! -d "$src/.git" ]]; then
  git init "$src"
fi
if [[ "$(git -C "$src" rev-parse HEAD 2>/dev/null || true)" != "$rev" ]]; then
  git -C "$src" fetch --depth 1 https://github.com/ggml-org/llama.cpp.git "$rev"
  git -C "$src" checkout --detach "$rev"
fi
# Strip local checkout names from __FILE__ and diagnostics, including static dependencies.
root="$(cd "$root" && pwd -P)"
src="$root/llama.cpp"
map="-ffile-prefix-map=$root=phub-llm"
ndk="$ANDROID_HOME/ndk/27.0.12077973"
export PATH="$ANDROID_HOME/cmake/3.22.1/bin:$PATH"
cmake -S "$src" -B "$root/build" -G Ninja \
  "-DCMAKE_C_FLAGS=\"$map\"" "-DCMAKE_CXX_FLAGS=\"$map\"" \
  -DCMAKE_TOOLCHAIN_FILE="$ndk/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-26 -DANDROID_STL=c++_static \
  -DGGML_OPENMP=OFF -DGGML_NATIVE=OFF -DGGML_CPU_ARM_ARCH=armv8.2-a+dotprod \
  -DLLAMA_BUILD_COMMON=OFF -DLLAMA_BUILD_MTMD=ON -DLLAMA_BUILD_TOOLS=OFF \
  -DLLAMA_BUILD_TESTS=OFF -DLLAMA_BUILD_EXAMPLES=OFF -DBUILD_SHARED_LIBS=OFF -DCMAKE_BUILD_TYPE=Release
cmake --build "$root/build" --target mtmd -j "${LLAMA_JOBS:-6}"
out=app/src/main/jniLibs/arm64-v8a
mkdir -p "$out" app/src/main/assets/licenses
cp "$src/LICENSE" app/src/main/assets/licenses/llama.cpp.txt
"$ndk"/toolchains/llvm/prebuilt/*/bin/aarch64-linux-android26-clang++ \
  "$map" "-ffile-prefix-map=$PWD=android" -std=c++17 -fPIC -shared -static-libstdc++ -O3 -Wl,-z,max-page-size=16384,-z,defs,--exclude-libs,ALL \
  -I"$src/include" -I"$src/ggml/include" -I"$src/tools/mtmd" app/src/main/cpp/llm.cpp \
  -Wl,--start-group "$root/build"/{tools/mtmd/libmtmd,src/libllama,ggml/src/libggml*,vendor/*/libvendor-*}.a \
  -Wl,--end-group -llog -ldl -o "$out/libphub_llm.so"

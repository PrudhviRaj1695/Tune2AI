#!/usr/bin/env bash
# Builds the Qualcomm NPU (Hexagon) backend of llama.cpp inside Qualcomm's public toolchain image and copies
# the results to sdk-llama/src/main/jniLibs/arm64-v8a, where Gradle packages them into the APK.
# Needs Docker (macOS: `brew install colima docker && colima start --vm-type vz --vz-rosetta --cpu 6 --memory 12`).
# Output: libggml-hexagon.so + libggml-htp-vNN.so (DSP code, one per Hexagon generation). First run takes ~20 min.
# Colima shares only $HOME with its VM, so the build dir lives there.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
LLAMA="$ROOT/sdk-llama/src/main/cpp/llama.cpp"
WORK="${TUNE2AI_HEXBUILD:-$HOME/.tune2ai-hexbuild}"
DEST="$ROOT/sdk-llama/src/main/jniLibs/arm64-v8a"
IMAGE=ghcr.io/snapdragon-toolchain/arm64-android:v0.8
mkdir -p "$WORK/out" "$DEST"

cat > "$WORK/build.sh" <<'INNER'
set -e
cmake -S /workspace -B /out/build -G Ninja \
  -DCMAKE_TOOLCHAIN_FILE=$ANDROID_NDK_ROOT/build/cmake/android.toolchain.cmake \
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-28 -DANDROID_STL=c++_shared \
  -DCMAKE_BUILD_TYPE=Release -DBUILD_SHARED_LIBS=ON -DGGML_BACKEND_DL=ON -DGGML_NATIVE=OFF \
  -DGGML_OPENMP=OFF -DGGML_LLAMAFILE=OFF -DPREBUILT_LIB_DIR=android_aarch64 -DGGML_HEXAGON=ON -DGGML_OPENCL=OFF \
  -DHEXAGON_SDK_ROOT=$HEXAGON_SDK_ROOT -DHEXAGON_TOOLS_ROOT=$HEXAGON_TOOLS_ROOT \
  -DLLAMA_BUILD_COMMON=OFF -DLLAMA_BUILD_TESTS=OFF -DLLAMA_BUILD_TOOLS=OFF -DLLAMA_BUILD_EXAMPLES=OFF \
  -DLLAMA_BUILD_SERVER=OFF -DLLAMA_OPENSSL=OFF
cmake --build /out/build --target ggml-hexagon -j6
# Skels one at a time: building them in parallel runs out of memory in the emulated container.
for v in v73 v75 v79 v81 v85; do cmake --build /out/build --target htp-$v -j6; done
INNER

docker run --rm --platform linux/amd64 -v "$LLAMA":/workspace:ro -v "$WORK":/scratch -v "$WORK/out":/out \
  "$IMAGE" bash /scratch/build.sh

cp "$WORK/out/build/bin/libggml-hexagon.so" "$DEST/"
cp "$WORK"/out/build/ggml/src/ggml-hexagon/libggml-htp-v*.so "$DEST/"
ls -la "$DEST"

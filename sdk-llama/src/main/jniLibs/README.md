Prebuilt Qualcomm NPU (Hexagon) libraries land here (`arm64-v8a/`): `libggml-hexagon.so` and the DSP code
`libggml-htp-vNN.so`. Generate them with `scripts/build-hexagon.sh` (Docker). Without them the app builds and runs
on CPU/GPU; with them, phones with a Snapdragon 8 Gen 2 or newer can use the NPU.

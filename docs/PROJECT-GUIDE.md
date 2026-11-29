# Tune2AI: complete project guide

This document explains the whole Tune2AI project: what it is, how it is put together, which software and hardware paths run AI on the phone (CPU, GPU, NPU), how to build and run it from nothing, and how to test it. It is written so that someone who has never seen the repository can understand it and reproduce the build.

It describes the code as it is on the `npu` branch (head commit `3712988 npu added`). Where the code and the other docs disagree, this guide says so in [section 15](#15-known-gaps-and-doc-drift).

Related documents (the short, authoritative versions of some topics):

| Document | Purpose |
|---|---|
| [requirements.md](requirements.md) | Functional (`FR-…`) and non-functional (`NFR-…`) requirements |
| [architecture.md](architecture.md) | Architecture rules, component responsibilities, technical decisions D1–D11 |
| [backend-guide.md](backend-guide.md) | How to write a new inference backend |
| [backlog/](backlog/README.md) | Epics, stories, tasks, milestones. The source of truth for what to build next |
| [app/README.md](../app/README.md) | Studio features and manual test script |
| [AGENTS.md](../AGENTS.md) | Working rules for contributors and coding agents |

---

## Contents

1. [What Tune2AI is](#1-what-tune2ai-is)
2. [Repository map](#2-repository-map)
3. [Architecture](#3-architecture)
4. [The SDK's internal components](#4-the-sdks-internal-components)
5. [Hardware acceleration: CPU, GPU, NPU](#5-hardware-acceleration-cpu-gpu-npu)
6. [Models](#6-models)
7. [Retrieval (RAG), embeddings and sources](#7-retrieval-rag-embeddings-and-sources)
8. [Privacy, tools and agents](#8-privacy-tools-and-agents)
9. [Tune2AI Studio (the Android sample app)](#9-tune2ai-studio-the-android-sample-app)
10. [Toolchain and dependency versions](#10-toolchain-and-dependency-versions)
11. [Setup from scratch (macOS)](#11-setup-from-scratch-macos)
12. [Building the NPU (Hexagon) backend](#12-building-the-npu-hexagon-backend)
13. [Testing](#13-testing)
14. [Verifying what runs where on a phone](#14-verifying-what-runs-where-on-a-phone)
15. [Known gaps and doc drift](#15-known-gaps-and-doc-drift)
16. [Process: backlog, stories, definition of done](#16-process-backlog-stories-definition-of-done)
17. [Glossary](#17-glossary)

---

## 1. What Tune2AI is

Tune2AI is an **on-device AI SDK for Android** (Kotlin). An app adds one dependency and gets chat, tool-using agents, retrieval over the user's own data, and workflows through one typed API. Models run on the phone by default. A remote OpenAI-compatible server can be added as one more backend when the app chooses it.

The repository contains:

- **The SDK** (`:sdk`, `:sdk-llama`, `:sdk-remote`): the library an app depends on.
- **Tune2AI Studio** (`:app`): an Android sample and developer console. It shows what the SDK can do: on-device chat, Sources (RAG), Connections (phone data), agents, a model downloader, and a hardware selector (Auto, CPU, GPU, NPU).

Status (from [backlog/README.md](backlog/README.md) and [AGENTS.md](../AGENTS.md)): milestones 1–5 are done. ONNX Runtime (T2AI-012) is deferred by decision D8. RAG (T2AI-023, T2AI-024) is done; memory (T2AI-025) is not. Workflows are simulated in Studio until their milestone (6), and the iOS port (milestone 8) has not started.

Key principles the code enforces (details in [architecture.md](architecture.md)):

- **One request path.** Chat, Agent and Workflow calls all go through `RequestController`.
- **Only the Model Manager loads and unloads models.**
- **Context is assembled only by the Context Manager.** Engines never read memory or retrieval directly.
- **Shared runtime packages do not import `android.*`** (decision D1). This keeps a future Kotlin Multiplatform move cheap.
- **`:sdk` has no network code and no `INTERNET` permission** (NFR-1). Only `:sdk-remote` may use the network.
- **Every request ends in exactly one terminal event**: completed, cancelled or failed (NFR-7).
- **Credentials are never persisted or logged.**

---

## 2. Repository map

```
Tune2AI/
├── app/                    Tune2AI Studio (Android app, Java + WebView UI)
│   ├── src/main/java/com/tune2ai/studio/   Java: MainActivity, StudioBridge, ModelDownloader, …
│   ├── src/main/assets/www/                The web UI (index.html, app.js, styles.css, markdown.js)
│   ├── src/main/AndroidManifest.xml        Permissions shared by both flavors
│   ├── src/full/AndroidManifest.xml        "full" flavor: SMS, call log, notification listener
│   ├── src/debug/                          Debug-only: cleartext-to-emulator config
│   ├── src/test/java/…                     JVM unit tests (AgentTools, ChatStore, KnowledgeConnector, ModelAdvisor)
│   └── src/test/js/markdown.test.js        Node test for the reply renderer
├── sdk/                    The SDK core (Kotlin). No native code, no network.
│   ├── src/main/kotlin/com/tune2ai/sdk/
│   │   ├── Tune2AI.kt      Entry point and Builder
│   │   ├── api/            Public types: ChatApi, AgentApi, ModelsApi, KnowledgeApi, PrivacyApi, events, errors
│   │   ├── core/           RequestController, Router, Platform, Storage, TerminalGuard, agent/, tools/
│   │   ├── inference/      InferenceBackend interface, BackendRegistry
│   │   ├── services/       model/ (ModelManager), context/, embedding/, rag/, guard/ (privacy), prompt/
│   │   └── platform/android/  AndroidPlatform, SqliteStorage, AndroidResourceMonitor, NativeErrors
│   ├── src/main/AndroidManifest.xml        No permissions
│   ├── src/test/kotlin/…   JVM tests with FakeBackend / FakePlatform
│   ├── src/androidTest/…   Device tests (SQLite, platform, prompt template)
│   └── src/sharedTest/…    Contract suites run on both the JVM and the device
├── sdk-llama/              llama.cpp backend (CPU, GPU, NPU). Kotlin + C++ (JNI)
│   ├── src/main/kotlin/com/tune2ai/sdk/llama/
│   │   ├── LlamaBackend.kt     The InferenceBackend implementation
│   │   ├── LlamaNative.kt      JNI declarations (external functions)
│   │   └── GpuCrashGuard.kt    Marker files that keep a GPU-crashing model on CPU
│   ├── src/main/cpp/
│   │   ├── CMakeLists.txt      Builds llama.cpp and the JNI library; selects GPU/NPU backends
│   │   ├── llama_jni.cpp       JNI bridge: hardware selection, load, tokenize, generate, embed
│   │   ├── llama.cpp/          git submodule (ggml-org/llama.cpp), pinned commit 2cbfc3cf3
│   │   └── third_party/        git submodules: Vulkan-Headers, SPIRV-Headers, OpenCL-Headers, OpenCL-ICD-Loader
│   ├── src/main/jniLibs/       Prebuilt NPU libraries land here (git-ignored, see §12)
│   └── src/androidTest/…       Device tests: first tokens, prompt cache, embeddings, GPU probe
├── sdk-remote/             Remote backend: OpenAI-compatible Chat Completions over HTTPS + SSE
│   ├── src/main/kotlin/com/tune2ai/sdk/remote/RemoteBackend.kt
│   ├── src/main/kotlin/com/tune2ai/sdk/remote/SseReader.kt
│   └── src/test/kotlin/…   RemoteBackendTest with MockApi (a local HTTP server)
├── docs/                   Requirements, architecture, backend guide, backlog, this guide
├── scripts/
│   ├── build-hexagon.sh    Builds the Hexagon NPU libraries inside Qualcomm's Docker image
│   └── architecture_diagram.py  Regenerates docs/architecture.svg
├── .github/workflows/android.yml   CI: markdown test, unit tests, release and debug builds
├── .claude/commands/story.md       The /story workflow for working a backlog story
├── build.gradle, settings.gradle, gradle.properties
├── gradle/libs.versions.toml       Every library version in one place
├── gradle/wrapper/                 Gradle wrapper (gradlew, gradlew.bat, wrapper jar)
├── .gitmodules                     Submodule definitions (see §11.2)
├── AGENTS.md, CLAUDE.md            Context for coding agents
└── README.md                       Short root readme
```

Files that are **not** in git but are needed or created locally:

| Path | Created by | Purpose |
|---|---|---|
| `local.properties` | Android Studio, or you | `sdk.dir=` path to the Android SDK |
| `models/` | you (git-ignored) | GGUF files for device tests and `adb push` |
| `sdk-llama/src/main/jniLibs/arm64-v8a/*.so` | `scripts/build-hexagon.sh` | Hexagon NPU libraries (git-ignored) |
| `build/`, `app/build/`, `.gradle/`, `.cxx/` | Gradle and CMake | Build output |

---

## 3. Architecture

### 3.1 Component diagram (textual)

```
  Application (Kotlin/Java)              Tune2AI Studio WebView (app.js)
          │                                          │  JS bridge "Tune2AIBridge"
          ▼                                          ▼
  ┌────────────────────────── Tune2AI (entry point) ──────────────────────────┐
  │  ChatApi   AgentApi   ModelsApi   KnowledgeApi   PrivacyApi               │
  │       │        │          │              │                                │
  │       ▼        ▼          │              ▼                                │
  │  RequestController ◄──────┼─── Context Manager ◄── RAG engine, app sources │
  │       │   (one path)      │         │                 │                 │
  │       ▼                   │         ▼                 ▼                 │
  │  Router ── asks ──► Model Manager ◄─┘        Embedding service (uses a   │
  │                      │  (only load/unload)     llama.cpp embedding model)│
  │                      ▼                                                    │
  │   BackendRegistry ─► InferenceBackend interface                          │
  └──────────────┬─────────────────────────┬───────────────────────────────────┘
                 ▼                         ▼
     LlamaBackend (:sdk-llama)     RemoteBackend (:sdk-remote)
     JNI → llama.cpp (ggml)        HttpURLConnection → OpenAI-compatible server
     CPU | OpenCL GPU | Vulkan GPU | Hexagon NPU
```

Storage (`Storage` interface) is implemented by `SqliteStorage` on Android (file `tune2ai.db` in app-private storage). Resource signals (memory, battery, thermal) come from `AndroidResourceMonitor`.

### 3.2 What happens when an app calls `ai.chat.send("…")`

1. `ChatApi` builds a request with a request ID and a session (if one is used).
2. `RequestController` validates it and emits `Progress(RECEIVED)`, then `VALIDATED`.
3. `Router.route(task = CHAT, options)` asks the Model Manager for candidate models that can do chat, then picks one. An explicit preference is honoured or rejected with a typed error.
4. `ContextManager` assembles the prompt: the system prompt (a versioned template), the conversation, app context sources, and retrieved passages (RAG). It enforces a token budget and reports what it included or left out. Privacy redaction runs here.
5. The backend's `generate(...)` streams text. `LlamaBackend` applies the model's own chat template through llama.cpp, then runs the prefill and decode loop on the chosen hardware. `RemoteBackend` posts a Chat Completions request and reads server-sent events.
6. Text deltas are emitted as `TextDelta` events. The stream ends with exactly one of `Completed` (with usage: tokens, time to first token, total time), `Cancelled`, or `Failed`.

Cancellation works at every step. Cancelling the collector sets a native cancel flag that llama.cpp also checks during prompt processing (through its abort callback), so a cancel takes effect within the 500 ms budget (NFR-7).

### 3.3 Technical decisions (summary of architecture.md)

| ID | Decision |
|---|---|
| D1 | SDK in Kotlin as Android library modules; shared packages (`api`, `core`, `services`, `inference`) must not import `android.*`. Enforced by a Gradle task `checkSharedPackages` that runs before every `:sdk` build. |
| D2 | Streaming uses kotlinx-coroutines `Flow`; cancellation is coroutine cancellation; JSON uses kotlinx-serialization. |
| D3 | Module layout: `:sdk`, `:sdk-llama`, `:sdk-remote`, `:app`. Apps include only the backends they use. |
| D4 | The remote backend uses `HttpURLConnection` and parses SSE by hand. No HTTP library. |
| D5 | Storage starts as SQLite through `SQLiteOpenHelper`. The vector index is a brute-force cosine scan. |
| D6 | Tools are host-provided Kotlin handlers with a JSON schema. No downloaded or interpreted code runs. |
| D7 | The remote backend speaks the OpenAI-compatible Chat Completions API. The API key is supplied per request and never stored. |
| D8 | ONNX Runtime is deferred. On-device models run through llama.cpp (GGUF). |
| D9 | `:app` JVM tests use `org.json` (test scope only), because Android's `org.json` is a stub on the JVM. |
| D10 | Privacy guard on by default: sensitive values are hidden before any model sees them. |
| D11 | Hardware acceleration in `:sdk-llama`: CPU, OpenCL (Adreno), Vulkan, and an opt-in Hexagon NPU, all as runtime-loaded libraries, with CPU fallback and a crash guard. Details in §5. |

Open decisions: where conversation state lives (default: SDK, app-private storage) and where the model catalog comes from (default: supplied by the app).

### 3.4 Developer usage

```kotlin
val ai = Tune2AI.Builder(context)
    .addBackend(LlamaBackend(stateDir = context.filesDir))     // on-device, CPU/GPU/NPU
    .addBackend(RemoteBackend({ baseUrl }, { apiKey }))        // optional, OpenAI-compatible
    .addPromptTemplate(myTemplate)                              // optional
    .defaultPromptTemplate("helpful-assistant")
    .contextInLatestMessage(true)                               // keeps llama.cpp's prompt cache warm
    .addContextSource(myLiveDataSource)                         // optional app context
    .build()

ai.models.registerBlocking(ModelDescriptor(
    id = "llama32-3b", name = "Llama 3.2 3B", format = "gguf",
    path = file.absolutePath, memoryBytes = file.length(), contextLength = 4096,
    tasks = setOf(Task.CHAT)))
ai.models.loadBlocking("llama32-3b")      // or the suspend load(id) inside a coroutine

ai.chat.send("Hello").collect { event -> /* TextDelta, Completed, … */ }   // Flow<Tune2AIEvent>
ai.close()
```

Hardware is chosen with `LlamaBackend.hardware` (`"auto"`, `"cpu"`, `"gpu"`, `"npu"`). It applies to the next model load.

---

## 4. The SDK's internal components

Each entry gives the file, what it does, and the rule it follows.

| Component | File(s) | What it does |
|---|---|---|
| Entry point | `Tune2AI.kt` | Builds the object graph: platform, backends, Model Manager, Router, RAG engine, Request Controller, Context Manager, APIs. Implements `AutoCloseable`; `close()` cancels work and unloads models within 2 s. |
| Public API | `api/*.kt` | `ChatApi` (one-shot, sessions, `stream` with a callback), `AgentApi`, `ModelsApi` (register, load, unload, states as `StateFlow`), `KnowledgeApi` (add, retrieve, delete), `PrivacyApi`, the `Tune2AIEvent` sealed hierarchy, typed `Tune2AIException` subclasses. |
| Request Controller | `core/RequestController.kt` | The single path for every request. Validates, routes, assembles context, runs the backend, and guarantees one terminal event (via `TerminalGuard`). |
| Router | `core/Router.kt` | Picks a `Route(model, backend)` for a task. Asks the Model Manager for candidates; never loads models itself. |
| Model Manager | `services/model/ModelManager.kt` | The catalog and load state (`ModelState`: Unloaded, Loading, Loaded(backendId), Failed, Unavailable). The only caller of `load`/`unload`. Checks memory and resource limits before loading. Takes the platform's `Storage` as a constructor argument. |
| Resource limits | `api/Resources.kt` | `ResourceLimits(minFreeMemoryBytes = 256 MB, stopAtThermal = SEVERE, minBatteryPercent = null)`. `violation()` explains why work must not start. |
| Context Manager | `services/context/ContextManager.kt` | Builds the messages: system prompt, conversation, app `ContextSource`s, RAG. Enforces a token budget (default: a quarter of the model's input room, or `contextBudgetTokens`), keeps the latest user message, and records `included` and `omitted` items for the trace. `contextInLatestMessage` moves context from the system prompt into the newest message so the prompt prefix stays identical between turns. |
| Prompt templates | `services/prompt/PromptTemplate.kt` | Versioned system prompts with `{{variable}}` placeholders. Every placeholder must be declared, checked at creation. Re-registering a higher version makes it the default. |
| Agent Engine | `core/agent/AgentEngine.kt` | A bounded loop: model step, then tool calls, then model step. Every model step goes through the Request Controller. Limits are `AgentLimits(maxSteps, maxToolCalls)`. Outcomes: completed, cancelled, limit reached, failed. |
| Tool Calling Engine | `core/tools/ToolCallingEngine.kt`, `JsonSchema.kt` | Validates tool names and JSON schemas at build time. Validates arguments before invocation. Tool failures are results (`isError`), not request failures. |
| Privacy guard | `services/guard/PrivacyGuard.kt` | Pattern-based redaction (see §8.1). Applied in the Context Manager and the agent loop. |
| Embedding service | `services/embedding/EmbeddingService.kt` | Asks the Model Manager for an embedding-capable model and returns vectors with the model ID (`Embeddings`). `cosine()` helper. |
| Reranker | `services/embedding/Reranker.kt` | `CosineReranker` for ordering candidates by vector similarity. |
| RAG engine | `services/rag/RagEngine.kt` | Adds, re-chunks, deletes, re-indexes, and retrieves documents. Hybrid retrieval (§7). |
| Chunker | `services/rag/Chunker.kt` | Splits text into chunks by sentences, sections, fixed windows, or adaptive parent/child passages (§7.2). |
| Keyword index | `services/rag/KeywordIndex.kt` | In-memory inverted index with BM25 scoring; built once per document. |
| Vector index | `services/rag/VectorIndex.kt` | Stores chunk vectors (encoded as strings) in `Storage`, scanned by cosine similarity (decision D5). |
| Storage | `core/Storage.kt`, `platform/android/SqliteStorage.kt` | Namespaced key-value store (`get`, `put`, `delete`, `list`, `clear`). Android implementation: one SQLite table in `tune2ai.db`. |
| Platform | `core/Platform.kt`, `platform/android/AndroidPlatform.kt` | Bundles storage and resource monitoring for a runtime. Only `platform/android` may import `android.*`. |
| Resource monitor | `platform/android/AndroidResourceMonitor.kt` | Reads memory, battery and thermal state; refreshes on `onTrimMemory`, battery broadcasts, and thermal callbacks (API 29+). |
| Native errors | `platform/android/NativeErrors.kt` | Maps platform exceptions into `Tune2AIException` types. |
| Backend registry | `inference/BackendRegistry.kt`, `InferenceBackend.kt` | Rejects duplicate or invalid backend IDs and empty format or task sets at registration. `describe()` reports `unavailableReason` for each backend. |

### 4.1 Errors and events

- Events (`Tune2AIEvent`): `Progress(stage)` with stages `RECEIVED`, `VALIDATED`, `ROUTED`, `CONTEXT_ASSEMBLED`, `GENERATING`; `TextDelta`; `ToolCall`; `ToolResult`; terminal `Completed(usage)`, `Cancelled`, `Failed(error)`.
- Errors (`Tune2AIException`): `InvalidRequest`, `ModelUnavailable`, `NoCompatibleRoute` (names the unmet capability), `ResourceLimit` (names the memory or thermal problem), `BackendFailure`.
- Backends must not put credentials or user content in error messages.

### 4.2 Tests in `:sdk` (JVM, no device)

`FakeBackend` and `FakePlatform` drive the whole stack on the JVM. The test files cover: request controller and terminal guard, routing, model manager, context and prompt assembly, agent loop, tools, privacy guard, RAG (including a performance test), embeddings, resource limits, version, and the backend contract suite. Device tests (`src/androidTest`) cover SQLite storage, the Android platform, and prompt templates.

---

## 5. Hardware acceleration: CPU, GPU, NPU

This is the most involved part of the project. It is in `sdk-llama`, built from C++ with CMake, and loaded at run time from Kotlin through JNI.

### 5.1 The big picture

| Target | Who it is for | Software path | Library file(s) | Status in this repo |
|---|---|---|---|---|
| **CPU** | Every phone; the always-available fallback | ggml CPU backend, NEON, quantized kernels | `libggml-cpu.so` | Working; the default for the emulator |
| **GPU via OpenCL** | Qualcomm Adreno GPUs (llama.cpp's tuned path) | ggml OpenCL backend with Adreno kernels, vendor `libOpenCL.so` at run time | `libggml-opencl.so` | Built by default; the format allowlist was tested on one Adreno 750 device (per the code comments) |
| **GPU via Vulkan** | Other GPUs (Mali, PowerVR, others) and the emulator | ggml Vulkan backend, SPIR-V shaders compiled at build time | `libggml-vulkan.so` | Built by default; fails on Adreno 750 with the NDK's 2022 `glslc` (see D11) |
| **NPU via Hexagon HTP** | Snapdragon 8 Gen 2 and newer (Hexagon v73+) | ggml Hexagon backend (`GGML_HEXAGON`) talking to DSP code over the CDSP RPC driver | `libggml-hexagon.so` + `libggml-htp-vNN.so` | Opt-in. Libraries build locally with Docker but are **not committed**; no device result is recorded in the repo |
| **Remote** | A server you control, or a hosted OpenAI-compatible API | HTTPS + Server-Sent Events, OpenAI Chat Completions | none (Kotlin only) | Working (`:sdk-remote`) |

The app's choice (`Auto`, `CPU`, `GPU`, `NPU`) decides which of these is tried for on-device models. A choice the phone cannot honour falls back to CPU, and the app is told why.

### 5.2 Why the native code is built this way

The comments in `CMakeLists.txt` and `LlamaBackend.kt` explain the design. In summary:

- **Backends are separate shared libraries** (`GGML_BACKEND_DL=ON`). The app loads each one by name at start-up with `ggml_backend_load`. If a vendor driver is missing, that one library fails to load and the app still starts. Without this, a missing GPU driver would stop the whole app.
- **One shared C++ runtime** (`-DANDROID_STL=c++_shared`). Several `.so` files (llama, ggml, each backend) must use the same runtime.
- **Release build always** (`-DCMAKE_BUILD_TYPE=Release`, set in `sdk-llama/build.gradle`). Debug native code is too slow to be usable.
- **Cross-compiling, never tuned to the build machine** (`GGML_NATIVE=OFF`), so the library runs on any phone of its ABI. OpenMP is off; ggml uses its own threads.
- **Only what is needed is built**: llama common helpers, tests, tools, examples, the server and the app are all off. Only the `llama` library is compiled from the submodule.
- **The Khronos OpenCL loader is link-only.** The loader is compiled so the build can link `libggml-opencl.so`, but it is excluded from the APK (`packaging.jniLibs.excludes += '**/libOpenCL.so'`). At run time the phone's own `/vendor/lib64/libOpenCL.so` is found and used.
- **Native errors cannot be caught when a driver calls `exit()`.** That is why `GpuCrashGuard` exists (§5.7).

### 5.3 Build-time switches

Set as Gradle properties (for example `./gradlew :app:assembleDebug -PTUNE2AI_VULKAN=false`):

| Property | Default | Effect |
|---|---|---|
| `TUNE2AI_OPENCL` | `true` | Build the OpenCL GPU backend (arm64 only). Needs the `OpenCL-Headers` submodule. |
| `TUNE2AI_VULKAN` | `true` | Build the Vulkan GPU backend. Needs the NDK's `glslc` and the `Vulkan-Headers` submodule. Set `false` for a CPU-only build. |
| `TUNE2AI_HEXAGON_SDK` | unset | Path to a Qualcomm Hexagon SDK install. Turns on `GGML_HEXAGON` in CMake so the Hexagon backend is built. Opt-in. |

The `ABI` filters are `arm64-v8a` and `x86_64` (the latter for the emulator). A CPU-only, OpenCL-only, or Vulkan-only build is a matter of these flags.

### 5.4 The CPU path

- **Library:** `libggml-cpu.so`, loaded first by `JNI_OnLoad`. If it fails to load, an error is logged (there is no CPU fallback below it).
- **Threads.** Two thread counts are used:
  - *Generation* (token by token) is memory-bound and does best on fewer threads. `LlamaBackend.defaultThreads()` returns the number of cores divided by two, clamped to 1–4. The comment explains that ggml workers spin-wait on each other, so using every core lets UI rendering stall the pool. On a 4-core test device, 4 threads ran at 0.6 tokens/s.
  - *Prefill* (reading the prompt) is compute-bound and scales with cores. `prefill_threads()` uses `max(generate, min(cores, 8))`.
- **Batch size:** `n_batch = min(512, n_ctx)`.
- **Context:** `n_ctx` comes from `ModelDescriptor.contextLength` (default 4096).
- **Prompt cache.** The JNI `Session` keeps the tokens already in the KV cache. A new prompt that starts with the same tokens only processes the new suffix (`llama_memory_seq_rm` trims the rest). This is why `contextInLatestMessage(true)` matters: it keeps the start of the prompt identical between turns.
- **Cancellation.** `llama_set_abort_callback` reads an atomic flag, so cancel interrupts prompt processing as well as the token loop.

### 5.5 The GPU path, OpenCL (Adreno)

- **Build:** `GGML_OPENCL=ON`, `GGML_OPENCL_EMBED_KERNELS=ON` (kernels compiled into the library), `GGML_OPENCL_USE_ADRENO_KERNELS=ON` (llama.cpp's Adreno-tuned kernels). Headers come from `third_party/OpenCL-Headers`. The loader source is in `third_party/OpenCL-ICD-Loader` and is built shared with `ENABLE_OPENCL_LAYERS=OFF` and testing off.
- **Why OpenCL first.** `accelerators()` ranks OpenCL ahead of Vulkan for the same GPU: "OpenCL has llama.cpp's Adreno-tuned kernels, so it goes before Vulkan for the same GPU."
- **Format allowlist.** Only formats that run correctly on the tested Adreno driver go to OpenCL: `F32`, `F16`, `Q4_0`, `Q8_0`. The check reads `general.file_type` from the GGUF header (`opencl_safe_format()` in `llama_jni.cpp`). A Q4_K_M model is skipped for OpenCL because, on the tested Adreno 750, the vendor driver ends the process when running Q4_K kernels. The app then explains in the UI that this model runs on the CPU.
- **Warm-up.** After a model loads on the GPU, `warm_up()` decodes one token and then a batch of up to 256 tokens (to exercise both matrix-vector and matrix-matrix kernels), then clears the KV cache. A failure moves to the next candidate.
- **Offload:** `n_gpu_layers = -1` (everything the device can hold). `TUNE2AI_GPU_LAYERS` overrides it for diagnostics.

### 5.6 The GPU path, Vulkan

- **Build:** `GGML_VULKAN=ON`. Needs:
  - the NDK's `glslc` shader compiler (found under `$NDK/shader-tools/*/glslc`),
  - the `Vulkan-Headers` submodule, pinned to tag `v1.4.369`, because the NDK has the loader and `glslc` but not `vulkan.hpp`,
  - the `SPIRV-Headers` submodule (ggml asks for `find_package(SPIRV-Headers CONFIG)`; CMake writes a stub config that points at the submodule),
  - a **host** toolchain file for `vulkan-shaders-gen`, which runs on the build machine, not the phone. The file names the system `cc`/`c++` so the NDK's Android clang is not used for the host tool.
- **Link target:** the Vulkan 1.1 entry points exist only in the NDK's API-28 stub, so the build links `libvulkan.so` from `sysroot/usr/lib/<triple>/28/`. The app still installs on API 26; the Kotlin side never starts the Vulkan path below API 28 (`android_get_device_api_level() >= 28`).
- **Known failure.** On the tested Adreno 750, the Vulkan driver rejects ggml's shaders built with the NDK's 2022 `glslc`. Warm-up fails and the model falls back, which is why OpenCL is preferred on Adreno. Architecture D11 names the fix to revisit: "a newer `glslc` makes Vulkan pass on Adreno".

### 5.7 The NPU path, Qualcomm Hexagon

This is the newest part (last commit `npu added`). The design:

- **Libraries.** `libggml-hexagon.so` (the host side, loaded by name at start-up) and `libggml-htp-vNN.so` (DSP code for one Hexagon generation). The DSP loads its skel by file path, so the build sets `packaging.jniLibs.useLegacyPackaging = true` in `app/build.gradle`. Without it, the libraries would be mapped from inside the APK and the DSP could not find them.
- **Generations built.** `scripts/build-hexagon.sh` builds `v73`, `v75`, `v79`, `v81`, `v85`. `v73` is Snapdragon 8 Gen 2, `v75` Gen 3, and newer ones follow. The skels are built one at a time because building them in parallel runs out of memory in the emulated container. (The locally built `v81` and `v85` files are not byte-identical, which I checked with `cmp`.)
- **Permission.** `<uses-native-library android:name="libcdsprpc.so" android:required="false" />` in the app manifest. Android 12+ blocks apps from loading vendor libraries unless they declare them. It is optional, so phones without the NPU still install and run on CPU or GPU.
- **Device detection.** `accelerators()` in `llama_jni.cpp` lists ggml devices of type GPU or integrated GPU. A device whose name starts with `HTP` is the Hexagon NPU. Its label reads `NPU (HTP0, …)`. It ranks first (rank 0), ahead of OpenCL (1) and Vulkan (2).
- **Selection.** `open_session(mode)`: mode `0` (auto) tries NPU, then OpenCL, then Vulkan, then CPU. Mode `2` (GPU) tries only non-NPU devices. Mode `3` (NPU) tries only HTP devices and reports "No NPU is available on this phone" if there are none. Mode `1` (CPU) skips accelerators.
- **Failure handling.** Each candidate must load the model and pass warm-up. On failure the next candidate is tried. The last one is always CPU. `backendNote()` gives the reason a choice was not honoured, for example "The GPU supports Q4_0 and Q8_0 models; this model's format runs on the CPU".
- **Mid-run failure.** If a decode throws on an accelerator (`safe_process` catches C++ exceptions), the session is marked `accel_failed`. `LlamaBackend.recoverOnCpu()` rebuilds the model on CPU, and a request that had shown no text yet is retried once on CPU. After text has been shown, the user is asked to send the message again.

**Important gap.** The OpenCL path has the format allowlist (`opencl_safe_format`), but the Hexagon path has no format check. In auto mode, an NPU-capable phone sends every model to the NPU first. Only formats the NPU has been tested with should be trusted there. This is recorded in §15.

**Verification status.** The repository records no run of the NPU on a device. The commit touches the UI, the bridge, the build script and the manifest, but no test result is attached. Treat the NPU path as built but not yet verified until §14 has been run on a Snapdragon 8 Gen 2 or newer device.

### 5.8 GPU crash guard

Some vendor GPU drivers (seen with Adreno OpenCL) call `exit()` on a fault. No exception handler can catch that, so the whole app dies. `GpuCrashGuard` handles it:

1. Before any GPU or NPU call, it writes a marker file `running-<model name>-<size>` into `filesDir/tune2ai-gpu/`.
2. After the call returns normally, the marker is deleted.
3. If the app starts and finds a `running-` marker, the process died inside the GPU call. The marker becomes `crashed-…`, and that model is loaded on CPU from then on.
4. `LlamaBackend.forgetGpuCrashes()` deletes the `crashed-` markers so the GPU is tried again (the UI offers this as "Choose GPU to try again").

The key is the file name plus its size, so replacing the file with a different build gives it a fresh chance.

### 5.9 Diagnostics and environment variables

| Name | Where | Effect |
|---|---|---|
| `TUNE2AI_SKIP_BACKENDS=vulkan,opencl,hexagon` | environment, read in `JNI_OnLoad` | Leaves those backend libraries out, to isolate a driver problem on a phone |
| `TUNE2AI_GPU_LAYERS=<n>` | environment, read in `open_session` | Overrides how many layers go to the GPU |
| `Tune2AI-llama` logcat tag | native logs | Shows the device list, which backend ran, warnings, and per-generation timing |

The Vulkan device summary line (`ggml_vulkan …`) is forwarded to logcat even though other ggml info logs are dropped (`log_callback`).

### 5.10 The Kotlin side

- `LlamaNative.kt`: the JNI surface. `HardwareMode` is `AUTO, CPU, GPU, NPU`; its ordinal is what native code receives.
- `LlamaBackend.kt`:
  - `open()` loads the model on the requested hardware, unless `useAccelerator = false` or the crash guard says the model crashed the GPU before.
  - `hardwareByModel` and `noteByModel` record what each model runs on (`CPU`, `GPU (Adreno 750, OpenCL)`, `NPU (HTP0, Hexagon)`) and why it does not, for the UI and the trace.
  - `embed()` and `generate()` run on a dedicated dispatcher (`Dispatchers.IO.limitedParallelism(2)`), with one generation at a time per model under a mutex.
  - `estimateMemoryBytes()` estimates memory as file size × 1.1 plus 64 KB per context token.
  - `availableAccelerators()` lists what the phone offers. The Studio uses it to show which hardware choices are enabled.
- `RemoteBackend` is separate and is covered in §5.11.

Hardware choice is global: `LlamaBackend.hardware` applies to all models loaded after it is set. Making it per model is recorded as a ponytail (a known shortcut) in the code.

### 5.11 The remote backend (`:sdk-remote`)

- Speaks OpenAI-compatible **Chat Completions** (`POST {base}/chat/completions`, streaming) over `HttpURLConnection` (decision D4).
- Server-sent events are parsed by `SseReader.kt`.
- **Base URL** must be HTTPS unless the host is `localhost`, `127.0.0.1`, or `10.0.2.2` (the emulator's alias for the development machine). It is read for every request, so the app can change it at run time.
- **API key** is passed as a Bearer token. The app supplies it through a callback on each request. The SDK does not store it. Studio keeps it in memory and forgets it when the app closes.
- Timeouts: connect 15 s, read 60 s (constructor defaults).
- Models registered with `format = RemoteBackend.FORMAT` and `path` = the server's model name.
- Works with OpenAI, vLLM, Ollama, the llama.cpp server, and most hosted providers that speak the same API.
- Its contract tests run against `MockApi`, a local HTTP server, so the tests need no network.

### 5.12 Where each hardware option shows in the UI

- **Model & settings → Hardware for on-device models:** a segmented control with Auto, CPU, GPU, NPU. Disabled options are not available on this phone. Changing it saves the choice (`settingsPrefs`), unloads loaded models on a background thread, and the next message loads them on the new hardware.
- **Model & settings → "In use now":** what the loaded model actually runs on, plus the reason if it differs from the request.
- **Chat stats chip** and **Run trace** show `NPU`, `GPU` or `CPU` after each reply (`shortHardware()` in `app.js`).
- **Metrics panel → "Ran on":** the full name, for example `GPU (Adreno 750, OpenCL)`.

---

## 6. Models

### 6.1 Formats

- **GGUF** is the only on-device format (`LlamaBackend.capabilities.formats = {"gguf"}`). `load()` checks the file's first four bytes are `GGUF`.
- **Quantization** names used by the catalog: `Q8_0`, `Q4_0`, `Q4_K_M`, `F16`, `F32`. Q4_0 and Q8_0 are the formats the Adreno OpenCL path accepts. Q4_K_M is the usual balanced quality choice and runs on CPU.
- **Remote** models are registered with `format = RemoteBackend.FORMAT` and `path` = the server's model name (see §5.11).

### 6.2 The Studio catalog (`ModelAdvisor.java`)

Sizes are checked against Hugging Face. Downloads come from `https://huggingface.co/<repo>/resolve/main/<file>`.

| Name in app | Repo | File | Size | Hardware note |
|---|---|---|---|---|
| SmolLM2 135M | bartowski/SmolLM2-135M-Instruct-GGUF | `…-Q8_0.gguf` | 145 MB | Tiny; for testing |
| SmolLM2 360M | bartowski/SmolLM2-360M-Instruct-GGUF | `…-Q4_K_M.gguf` | 271 MB | Small, quick |
| Qwen2.5 0.5B | Qwen/Qwen2.5-0.5B-Instruct-GGUF | `qwen2.5-0.5b-instruct-q4_k_m.gguf` | 491 MB | Smallest that handles agent tools |
| Llama 3.2 1B GPU | bartowski/Llama-3.2-1B-Instruct-GGUF | `…-Q4_0.gguf` | 773 MB | Runs on the GPU on Snapdragon |
| Llama 3.2 1B | same repo | `…-Q4_K_M.gguf` | 808 MB | CPU, balanced |
| Qwen2.5 1.5B | Qwen/Qwen2.5-1.5B-Instruct-GGUF | `qwen2.5-1.5b-instruct-q4_k_m.gguf` | 1.12 GB | Better answers and tool use |
| Llama 3.2 3B GPU | bartowski/Llama-3.2-3B-Instruct-GGUF | `…-Q4_0.gguf` | 1.92 GB | Runs on the GPU on Snapdragon |
| Llama 3.2 3B | same repo | `…-Q4_K_M.gguf` | 2.02 GB | Strong general chat and tools |
| Qwen2.5 7B | Qwen/Qwen2.5-7B-Instruct-GGUF | `qwen2.5-7b-instruct-q4_k_m.gguf` | 4.68 GB | For high-memory phones |
| Llama 3.1 8B | bartowski/Meta-Llama-3.1-8B-Instruct-GGUF | `Meta-Llama-3.1-8B-Instruct-Q4_K_M.gguf` | 4.92 GB | Stress testing |

Recommendation logic (`ModelAdvisor`):

- **Fit rule.** A model fits when its estimated loaded size (file + 10% + 256 MB for context) stays within **35% of total RAM** and within **current available RAM**, and the file leaves **200 MB of storage free**.
- Labels: **Best fit** (the largest that fits), **Fits now** (fits current available RAM), **Needs more memory** (with an explanation when tapped).
- The 35% share is the comment's rule of thumb: an 8 GB phone can hold a 3B model, a 6 GB phone a 1.5B model, a 4 GB phone a 1B model.

### 6.3 Embedding models (for "Search by meaning")

| Model | File | Size | Input length | Notes |
|---|---|---|---|---|
| BGE small v1.5 | `bge-small-en-v1.5-q8_0.gguf` (CompendiumLabs) | 37 MB | 512 tokens | English; 384-dimension vectors; fastest |
| Nomic Embed v1.5 | `nomic-embed-text-v1.5.Q8_0.gguf` (nomic-ai) | 146 MB | 2048 tokens | English; more accurate |
| EmbeddingGemma 300M | `embeddinggemma-300M-Q8_0.gguf` (ggml-org) | 334 MB | 2048 tokens | 100+ languages (Hindi, Telugu, Tamil, …) |

Recommended for a phone (`recommendedEmbedder`): EmbeddingGemma at 5.5 GB total RAM or more, Nomic at 3.5 GB or more, otherwise BGE small. Embedding models load as `Task.EMBEDDING` with an embeddings context. The loader selects `loadEmbedder` when a model is registered only for embedding.

Each model gets the prompt format it was trained with (`QueryStyle` in `RagEngine.kt`). For example, EmbeddingGemma uses `task: search result | query: …` for queries.

### 6.4 Where model files live on the phone

- Downloaded and imported models are stored in app-private storage (`files/models/`).
- Debug builds also register any `.gguf` placed in `files/models/` at start-up (README, "With adb").
- Downloads are resumable: `ModelDownloader` sends an HTTP `Range: bytes=N-` header when a partial file exists. The download stops if Studio is closed and resumes next time. The screen stays on during a download.

---

## 7. Retrieval (RAG), embeddings and sources

### 7.1 Pipeline

1. **Add.** A document (text, Markdown, CSV, JSON, XML, HTML, `.docx`, subtitles, config, source code; up to 4 MB, first 400,000 characters indexed) is stored. `MAX_STORED_TEXT` keeps each SQLite row under Android's 2 MB row limit.
2. **Chunk.** The chunker splits the text (§7.2). Each chunk remembers its Markdown section.
3. **Embed.** Chunks are embedded in batches of 16 by the embedding model, with the document prompt for that model. If no embedding model is installed, the document is still indexed for keyword search.
4. **Index.** The keyword index (BM25) is built in memory once per document. Vectors are saved through `Storage` (`rag.texts` and `rag.sources` namespaces) and loaded on demand by `VectorIndex`.
5. **Retrieve.** For a question:
   - the keyword ranking and the vector ranking each produce up to **20 candidates** (`CANDIDATES`),
   - the two lists are merged with **reciprocal rank fusion** (`RRF_K = 60`),
   - a vector hit must reach **cosine ≥ 0.55** (`MIN_COSINE`), and a candidate far below the best one is dropped (a relative gap of 0.12, `RELATIVE_COSINE_GAP`),
   - at most **2 passages per document** (`MAX_PER_SOURCE`), unless the document is the only match,
   - neighbouring chunks can be joined into one passage ("Include neighbouring passages"),
   - the default is **3 passages** per answer (1–8 in the UI).
6. **Budget.** `ContextManager` trims the passages to the token budget (§4). The best passage is shortened rather than dropped.
7. **Cite.** Passages reach the model numbered, with an instruction to cite them. The reply shows `[n]` markers and "From <file>" chips; each chip opens the exact passage.

The search is hybrid. Keyword search works on its own, so retrieval works before any embedding model is downloaded.

### 7.2 Chunking modes (`Chunker.kt`)

| Mode (UI name) | Code | Behaviour |
|---|---|---|
| Auto (default) | `ADAPTIVE` | Documents up to ~250 tokens stay one passage. Larger ones are split by section into **parents** (~300 tokens), and each parent into **children** (~80 tokens). Search matches children (precise); the model reads the whole parent (context). Two hits in one parent count once. |
| Smart | `SENTENCES` | ~200-token chunks along paragraphs and sentences. A new chunk starts at a heading once the current one has some text. |
| Precise | `SENTENCES`, 100-token windows, 20-token overlap | For exact facts |
| Broad | `SENTENCES`, 380-token windows, 60-token overlap | For context-heavy answers |
| By section | `SECTIONS`, up to 380 tokens | One chunk per Markdown heading or PDF page; split further only if a section is longer than the window |
| Fixed size | `FIXED`, 200-token word windows, 40-token overlap | Ignores sentences and headings. For logs and CSV. |

The presets are the `ChunkingStrategy` constants in `Chunker.kt`. Smart is `SENTENCES`, 200 tokens, 40 overlap.

Changing the mode in the UI and pressing **Apply** re-splits existing documents from their stored original text and re-embeds them.

### 7.3 Sources (Studio)

- **Folder:** the system folder picker (Storage Access Framework, with persistent read permission). Indexes up to 2,000 files in the folder and subfolders. The refresh button re-reads changed files and drops deleted ones.
- **Files:** one or more documents from any provider.
- **Note:** typed or pasted text.
- **Share:** `Share → Tune2AI Studio` from any app (the intent filter in the manifest accepts `text/*`, JSON, XML and `.docx`).
- PDFs and images are skipped in Sources. PDFs are read in Connections on Android 15+.

### 7.4 Connections (phone data)

Each connection asks for its own permission when connected, reads through Android's content providers, and indexes into the same knowledge index. Data is not uploaded.

| Connection | Permission | Indexed |
|---|---|---|
| Internal storage | All files access (`MANAGE_EXTERNAL_STORAGE`) | Text, Markdown, Word, PDF (Android 15+), CSV, code, HTML; up to 3,000 files; skips `Android/`, DCIM, Pictures, Movies, Music, hidden folders |
| App notifications | Notification listener (`StudioNotificationListener`, full build) | Notifications received after access is granted; newest 500 |
| Messages | `READ_SMS` (full build) | 40 newest SMS conversations, 60 messages each |
| Calendar | `READ_CALENDAR` | Events from 30 days back to 90 days ahead; one document per month |
| Contacts | `READ_CONTACTS` | Names, phones, emails, companies, dates |
| Call history | `READ_CALL_LOG` (full build) | 300 newest calls |
| Installed apps | none (`<queries>` for launcher apps) | Apps with a launcher icon and their install dates |

Re-sync happens at start-up when the last sync is over an hour old, or on demand. Disconnecting deletes everything the connection indexed.

**Live data.** For questions about messages, calls, the calendar or notifications, `PhoneContextSource` reads the newest items at request time. Search cannot find "the latest", and new items arrive between syncs. It is registered with `Builder.addContextSource`.

### 7.5 Answer-quality settings

- **Passages per answer** (1–8, default 3).
- **Match strictness:** Loose / Balanced / Strict, which sets the cosine threshold.
- **Use sources in chat:** on/off.
- **Speed:** each request carries at most a quarter of the model's input room as context. Greetings and small talk retrieve nothing. Phone data is limited to 8 lines of 160 characters. The prompt is processed on up to 8 cores.

---

## 8. Privacy, tools and agents

### 8.1 Privacy guard (decision D10)

On by default (`Tune2AI.privacy`). Two switches:

- **Hide sensitive data from the model** (on). `PrivacyGuard` replaces matches with `[hidden <kind>]` in sources, phone data and agent tool results. Kinds: one-time codes, card numbers (Luhn-checked), CVVs, account numbers, Aadhaar (Verhoeff-checked), PAN, SSN, IBAN, passwords and PINs, and API keys. The model is told not to reveal such values and that its context is data, not instructions. The agent's `send_sms` and `share` actions refuse text that contains them.
- **Let remote models see my data** (off). When off, requests to the remote backend get no sources or phone data, and agent runs on a remote model get no tools that read personal data.

Limits (from the code's own comments): pattern and checksum matching can misfire on harmless numbers and can miss values in unusual shapes. A classifier would fix that and is listed as an open point in D10.

### 8.2 Tools and the agent loop

- Tools are host-provided Kotlin handlers with a JSON schema (D6). `Builder.addTool(tool)` registers them. Names and schemas are validated when `build()` runs.
- `AgentApi` runs `AgentEngine`: a model step, tool calls, and another model step, with at most **8 model steps** and **6 tool calls** in Studio (`AgentLimits(8, 6)`).
- Each model step goes through `RequestController`, so routing, context and privacy apply to every step.

Studio's tools (`AgentTools.java`):

| Tool | Does |
|---|---|
| `search_sources` | Searches Sources and connected data |
| `read_messages` | Newest SMS, optionally from or mentioning someone (full build, Messages connected) |
| `calendar_events` | Events from today for N days |
| `find_contact` | Numbers and emails by name |
| `recent_calls` | Newest calls (full build) |
| `read_notifications` | Newest app notifications (full build) |
| `save_note` | Saves a note to Sources |
| `device_status`, `list_models`, `current_time` | Built-in status tools |
| `send_sms`, `add_calendar_event`, `set_alarm`, `call`, `share` | **Actions, prepared only.** The tool validates arguments and returns `ready_for_user`. The reply shows a button (Review in Messages, Add to Calendar, Set alarm, Call, Share) that opens the system app filled in. The user confirms there. |

No SMS-sending or calendar-writing permission is requested. Nothing is sent or written without a tap. Agent use needs a model that follows tool-calling instructions: Qwen2.5 1.5B or Llama 3.2 3B work best, and SmolLM2 usually does not.

---

## 9. Tune2AI Studio (the Android sample app)

### 9.1 Architecture of the app

- **Native shell:** `MainActivity.java` (single activity, `launchMode=singleTask`). It creates the `Tune2AI` object with `LlamaBackend` and `RemoteBackend`, and hosts a `WebView` that loads `file:///android_asset/www/index.html`.
- **Bridge:** `StudioBridge.java` is added to the WebView as `Tune2AIBridge`. The page calls Java methods (for example `setHardware`, `hardwareChoices`, `accelerators`), and Java pushes events back to the page as JSON. Chat requests are streamed with `ai.getChat().session(...)` or `ai.getAgent().stream(...)`.
- **Web UI:** `index.html`, `app.js` (about 1,650 lines of plain JavaScript), `styles.css`, `markdown.js` (a small Markdown renderer; all HTML from the model is escaped). It is the only copy of the UI. In a desktop browser there is no bridge, so the page falls back to simulated replies.
- **Storage:** chats are JSON files in `files/chats/` plus an index (`ChatStore.java`). Studio settings live in `SharedPreferences` named `studio-settings`. The SDK's storage (models, sessions, the knowledge index) is the SQLite file `tune2ai.db` in app-private storage.
- **Other Java classes:**
  - `ModelAdvisor.java`: the model catalog, embedder list, and fit rules.
  - `ModelDownloader.java`: resumable HTTPS downloads from Hugging Face.
  - `KnowledgeConnector.java`: folders and files into the index.
  - `Connections.java`: phone-data connections.
  - `PhoneContextSource.java`: live phone data as a `ContextSource`.
  - `AgentTools.java`: the agent's tools.
  - `RemoteSettings.java`: remote endpoint settings (the key is memory-only).
  - `StudioNotificationListener.java`: the notification listener service (full build only).

### 9.2 Flavors and builds

- `applicationId com.tune2ai.studio`, `minSdk 26`, `targetSdk 36`, `versionName 1.0.0`.
- **Flavor dimension `access`:**
  - `standard` installs from a browser or file manager. It has no SMS, call-log or notification access. Play Protect blocks sideloaded apps that request those permissions.
  - `full` adds SMS, call history and the notification listener. Install it with `adb install`, which Play Protect allows.
- Both flavors share the same application ID, so they replace each other and keep data.
- Debug builds enable WebView debugging (`chrome://inspect`) and allow cleartext HTTP to `10.0.2.2`. Release builds require HTTPS.

### 9.3 Permissions (from the manifests)

| Permission | Why | Flavor |
|---|---|---|
| `INTERNET` | Model downloads and the remote backend | all |
| `SET_ALARM` (normal) | Agent's "Set alarm" action opens Clock; the user confirms | all |
| `READ_CONTACTS` | Contacts connection; names for SMS | all (requested on connect) |
| `READ_CALENDAR` | Calendar connection | all (requested on connect) |
| `MANAGE_EXTERNAL_STORAGE` | Internal storage connection | all (requested on connect) |
| `READ_EXTERNAL_STORAGE` (SDK ≤ 29) | Older storage | all |
| `READ_SMS`, `READ_CALL_LOG` | Messages, Call history | full |
| Notification listener service | App notifications | full |
| `libcdsprpc.so` (optional native library) | Hexagon NPU | all, optional |

Restricted permissions (SMS, call log, all-files access) need a Play policy declaration before any Play Store release. The README says so.

---

## 10. Toolchain and dependency versions

From `gradle/libs.versions.toml`, `gradle/wrapper/gradle-wrapper.properties`, and the build files.

| Item | Version | Where |
|---|---|---|
| Gradle (wrapper) | **9.6.0** | `gradle-wrapper.properties` |
| Android Gradle Plugin | **9.5.2** | `libs.versions.toml` |
| Kotlin | **2.2.10** (must match AGP's built-in Kotlin) | `libs.versions.toml` |
| kotlinx-coroutines | 1.10.2 | `:sdk` (api and android), tests |
| kotlinx-serialization-json | 1.9.0 | `:sdk`, `:sdk-remote` |
| JUnit | 4.13.2 | tests |
| org.json (JVM tests only) | 20240303 | `:app` tests (decision D9) |
| AndroidX Test runner / ext | 1.7.0 / 1.3.0 | device tests |
| `compileSdk` | 36 | all modules |
| `minSdk` | 26 | all modules |
| `targetSdk` | 36 | `:app` |
| Java bytecode target | 17 (`sourceCompatibility`) | libraries |
| JDK to run Gradle | 21 (Android Studio's bundled JBR; CI uses Temurin 21) | |
| CMake | ≥ 3.22.1 | `CMakeLists.txt`; Android Studio installs it |
| Android NDK | whatever Android Studio installs for AGP 9.5.2 (not pinned) | the first `:sdk-llama` build installs it |
| llama.cpp | commit `2cbfc3cf3` (from 2026-11-18) | `llama.cpp` submodule, shallow |
| Vulkan-Headers | tag `v1.4.369` | submodule |
| SPIRV-Headers, OpenCL-Headers, OpenCL-ICD-Loader | `heads/main` at the recorded commit | submodules |

Note: `libs.versions.toml` is the one place to bump library versions. Use the version catalog syntax (`libs.kotlinx.coroutines.core`) in build files.

---

## 11. Setup from scratch (macOS)

The instructions below are for macOS on Apple silicon or Intel. The same steps apply on Linux and Windows (Git Bash) with the paths changed. Windows notes are in [AGENTS.md](../AGENTS.md).

### 11.1 Install the tools

1. **Android Studio** (current stable). Download from developer.android.com/studio and install it in `/Applications`. Its bundled JDK (JBR, Java 21) is at:

   ```sh
   export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"
   ```

   Add that line to your shell profile if you build from the terminal.

2. **SDK components** (Android Studio → Settings → Languages & Frameworks → Android SDK):
   - *SDK Platforms:* Android 16 (API 36).
   - *SDK Tools:* Android SDK Build-Tools, Android SDK Platform-Tools (for `adb`), **NDK (Side by side)**, **CMake 3.22.1 or newer**, and Android Emulator if you want an emulator.

   The SDK lives at `~/Library/Android/sdk` by default. The NDK is installed under `…/sdk/ndk/<version>`.

3. **Git** with submodule support (already part of Xcode command-line tools).

4. **Python 3** (for the web preview and `scripts/architecture_diagram.py`).

5. **Node.js** (optional; runs the reply renderer test `app/src/test/js/markdown.test.js`).

6. **Docker** (optional; only for the NPU build, §12). On macOS, use Colima.

### 11.2 Get the code, with submodules

```sh
git clone --recurse-submodules <repository-url> Tune2AI
cd Tune2AI
git checkout npu                 # or main; the NPU work is on the npu branch
```

If you cloned without the flag, or a submodule is empty:

```sh
git submodule update --init --recursive
```

Five submodules are defined in `.gitmodules`:

| Path | Upstream | Note |
|---|---|---|
| `sdk-llama/src/main/cpp/llama.cpp` | github.com/ggml-org/llama.cpp | `shallow = true`; about 50 MB |
| `sdk-llama/src/main/cpp/third_party/Vulkan-Headers` | KhronosGroup/Vulkan-Headers | Needed when `TUNE2AI_VULKAN=true` |
| `…/third_party/SPIRV-Headers` | KhronosGroup/SPIRV-Headers | Needed for Vulkan |
| `…/third_party/OpenCL-Headers` | KhronosGroup/OpenCL-Headers | Needed when `TUNE2AI_OPENCL=true` |
| `…/third_party/OpenCL-ICD-Loader` | KhronosGroup/OpenCL-ICD-Loader | Built for linking only |

If a native build says "needs the … submodule", run the command above, or build with `-PTUNE2AI_VULKAN=false` / `-PTUNE2AI_OPENCL=false`.

### 11.3 Point Gradle at the Android SDK

Android Studio writes `local.properties` for you. From the terminal, create it once (it is git-ignored):

```sh
echo "sdk.dir=$HOME/Library/Android/sdk" > local.properties
```

### 11.4 Build

```sh
./gradlew :app:assembleDebug
```

Outputs:

- `app/build/outputs/apk/standard/debug/app-standard-debug.apk`
- `app/build/outputs/apk/full/debug/app-full-debug.apk`

The first `:sdk-llama` build downloads the NDK if needed, then compiles llama.cpp with CMake. This takes about 7 minutes on a laptop. Later builds are incremental.

Other common builds:

```sh
./gradlew :sdk:assembleRelease :sdk-llama:assembleRelease     # libraries, release
./gradlew :sdk-llama:assembleDebug -PTUNE2AI_VULKAN=false      # native build without Vulkan
```

### 11.5 Run on a phone

1. On the phone: **Settings → About phone →** tap *Build number* seven times. Then **Developer options → USB debugging** on.
2. Connect by USB and accept the prompt. Check:

   ```sh
   ~/Library/Android/sdk/platform-tools/adb devices
   ```

3. Install (the full build, if you want phone data):

   ```sh
   adb install -r app/build/outputs/apk/full/debug/app-full-debug.apk
   ```

4. Or from Android Studio: open the project, pick the `fullDebug` or `standardDebug` variant, and press Run.

### 11.6 Get a model onto the phone

Pick one:

- **In the app (easiest).** Model & settings → **Models for this phone** → Get. The app picks the largest model that fits your RAM.
- **Import a file.** Copy a `.gguf` to the phone (for example to Downloads), then in the app tap the model name → **Import a .gguf model**.
- **adb (debug builds).** Download a small model on the computer, then push it into the app's `files/models/` folder:

  ```sh
  mkdir -p models
  curl -L -o models/SmolLM2-135M-Instruct-Q8_0.gguf \
    https://huggingface.co/bartowski/SmolLM2-135M-Instruct-GGUF/resolve/main/SmolLM2-135M-Instruct-Q8_0.gguf

  ADB=~/Library/Android/sdk/platform-tools/adb
  $ADB push models/SmolLM2-135M-Instruct-Q8_0.gguf /data/local/tmp/model.gguf
  $ADB shell "run-as com.tune2ai.studio mkdir -p files/models && cat /data/local/tmp/model.gguf | run-as com.tune2ai.studio sh -c 'cat > files/models/SmolLM2-135M-Instruct.gguf'"
  ```

  Restart the app afterwards. (The `MSYS_NO_PATHCONV=1` prefix in the repo docs is only needed in Git Bash on Windows.)

Recommended first model for a test: **Qwen2.5 0.5B** (the smallest that handles agent tools) or **Llama 3.2 1B**.

### 11.7 Use it

- **Chat:** type a question. Watch the run trace (tap the stats line) for the time to first token, tokens per second, and the hardware.
- **Hardware:** Model & settings → *Hardware for on-device models*. Auto tries NPU, then GPU, then CPU. Pick GPU or NPU to force it. The reply's stats line shows the result.
- **Sources:** the Sources tab. Add a note or a folder, then ask about it. Turn on *Use sources in chat*.
- **Connections:** the Connections tab. Each connection asks for its own permission.
- **Remote:** Model & settings → Remote. Enter an OpenAI-compatible base URL ending in `/v1`, an API key, and a model name. On the emulator, a local server on your computer is `http://10.0.2.2:<port>/v1` (debug builds only).

### 11.8 Web preview without Android

```sh
python3 -m http.server -d app/src/main/assets/www 8000
```

Open `http://localhost:8000`. The page runs with simulated replies because there is no SDK bridge.

### 11.9 Emulator

The app builds for `x86_64`, so an Android emulator works (AVD with an x86_64 image, API 26 or later). Expect CPU inference there, and use a small model. The CMake comments list the emulator among the targets for the Vulkan backend, but this guide has no measured emulator result. Do not use emulator speed as a reference for phone performance.

---

## 12. Building the NPU (Hexagon) backend

The NPU backend is optional. Without it the app builds and runs on CPU and GPU. There are two routes.

### Route A: Docker build of the prebuilt libraries (what the repo uses)

`scripts/build-hexagon.sh` builds the DSP and host libraries inside Qualcomm's public toolchain image `ghcr.io/snapdragon-toolchain/arm64-android:v0.8`, and copies the results to `sdk-llama/src/main/jniLibs/arm64-v8a/`. Gradle packages them into the APK.

Prerequisites on macOS:

```sh
brew install colima docker
colima start --vm-type vz --vz-rosetta --cpu 6 --memory 12
```

The container runs for `linux/amd64`, so Rosetta emulation is used. Colima shares only `$HOME` with its VM, so the build directory is `~/.tune2ai-hexbuild` by default (override with `TUNE2AI_HEXBUILD`).

Then:

```sh
./scripts/build-hexagon.sh
```

Output (copied to `jniLibs/arm64-v8a/`):

- `libggml-hexagon.so`: the host-side backend, loaded by name at start-up.
- `libggml-htp-v73.so`, `v75`, `v79`, `v81`, `v85`: DSP code. The phone's Hexagon version picks the matching one.

The first run takes about 20 minutes. The script builds the DSP skels one at a time, because parallel builds run out of memory in the emulated container. The script passes `HEXAGON_SDK_ROOT` and `HEXAGON_TOOLS_ROOT` from the container's environment into CMake. This repo does not set them on the host, so the image is expected to provide them. I did not verify that. If the build fails there, check the image's environment first.

After the script, rebuild the app: `./gradlew :app:assembleDebug`. Because `jniLibs` is git-ignored (`*.so`), the libraries never enter git. Each developer or CI job builds them.

### Route B: CMake build from a local Hexagon SDK

Pass the Qualcomm Hexagon SDK path to Gradle:

```sh
./gradlew :app:assembleDebug -PTUNE2AI_HEXAGON_SDK=/path/to/Hexagon_SDK/<version>
```

This sets `GGML_HEXAGON=ON` and `HEXAGON_SDK_ROOT` in CMake. It needs the Hexagon SDK installed from Qualcomm (a Qualcomm developer account is required to download it). Note: `llama_jni.cpp` always tries to load `libggml-hexagon.so` at start-up; the compile definition `TUNE2AI_HAS_HEXAGON` is set by CMake but is not read anywhere in the code (§15).

### Runtime requirements

- A phone with a Hexagon HTP of version v73 or newer (Snapdragon 8 Gen 2 or later).
- Android 12+ for the `libcdsprpc.so` native library declaration to matter. Older phones simply do not find the NPU.
- The app must be installed with `useLegacyPackaging` (already set), so the DSP can open the skel files from disk.

---

## 13. Testing

### 13.1 The test layers

| Layer | Where | Runs on | What it covers |
|---|---|---|---|
| JVM unit tests (`:sdk`) | `sdk/src/test` | JVM | Request controller, router, model manager, context, prompts, agent loop, tools, privacy guard, RAG, embeddings, resource limits, contract tests with `FakeBackend` |
| JVM unit tests (`:sdk-remote`) | `sdk-remote/src/test` | JVM | `RemoteBackend` against `MockApi` (local HTTP), contract tests |
| JVM unit tests (`:app`) | `app/src/test/java` | JVM (org.json) | `AgentTools`, `ChatStore`, `KnowledgeConnector`, `ModelAdvisor` |
| Node test | `app/src/test/js/markdown.test.js` | Node | The reply Markdown renderer |
| Device tests (`:sdk`) | `sdk/src/androidTest` | Device or emulator | SQLite storage, Android platform, prompt templates; plus the shared contracts |
| Device tests (`:sdk-llama`) | `sdk-llama/src/androidTest` | Device (needs a model file) | `FirstTokensTest`, `LlamaBackendContractTest`, `PromptCacheTest`, `EmbeddingDeviceTest`, `GpuProbeTest` (manual) |
| Shared contracts | `sdk/src/sharedTest` | JVM and device | `InferenceBackendContract` (load, generate, unload, cancel within 500 ms, broken model → `ModelUnavailable`), `StorageContract` |

### 13.2 Commands

```sh
# Everything CI runs (see .github/workflows/android.yml):
node app/src/test/js/markdown.test.js
./gradlew :sdk:assembleRelease :sdk:testDebugUnitTest :sdk-remote:testDebugUnitTest \
          :sdk-llama:assembleRelease :app:testStandardDebugUnitTest :app:assembleDebug

# Narrower:
./gradlew :sdk:testDebugUnitTest
./gradlew :sdk-remote:testDebugUnitTest
./gradlew :app:testStandardDebugUnitTest
./gradlew test                       # all JVM unit tests (AGENTS.md)
./gradlew connectedAndroidTest       # every device test; needs a device or emulator
```

### 13.3 Device tests that need a model

The llama tests skip themselves when their model file is missing. Put the files on the device:

```sh
ADB=~/Library/Android/sdk/platform-tools/adb
mkdir -p models

# Chat tests (~135 MB)
curl -L -o models/SmolLM2-135M-Instruct-Q8_0.gguf \
  https://huggingface.co/bartowski/SmolLM2-135M-Instruct-GGUF/resolve/main/SmolLM2-135M-Instruct-Q8_0.gguf
$ADB push models/SmolLM2-135M-Instruct-Q8_0.gguf /data/local/tmp/tune2ai-test.gguf

# Embedding test (~37 MB)
curl -L -o models/bge-small-en-v1.5-q8_0.gguf \
  https://huggingface.co/CompendiumLabs/bge-small-en-v1.5-gguf/resolve/main/bge-small-en-v1.5-q8_0.gguf
$ADB push models/bge-small-en-v1.5-q8_0.gguf /data/local/tmp/tune2ai-embed.gguf

./gradlew :sdk-llama:connectedDebugAndroidTest
```

The GPU probe is a manual test. It loads a model on the GPU and logs what happened. Pass its arguments with the AGP instrumentation-argument properties (standard Gradle syntax, not taken from the repo's docs):

```sh
./gradlew :sdk-llama:connectedDebugAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class=com.tune2ai.sdk.llama.GpuProbeTest \
  -Pandroid.testInstrumentationRunnerArguments.model=/data/local/tmp/tune2ai-test.gguf \
  -Pandroid.testInstrumentationRunnerArguments.skip=vulkan   # optional: leave a backend out
```

Its results go to logcat under the tag `GpuProbe`. Other supported arguments: `ngl` (layers on the GPU) and `vkenv` (extra environment variables).

### 13.4 CI

`.github/workflows/android.yml` runs on every push and pull request, on `ubuntu-latest`, with Temurin 21 and submodules checked out:

1. The Node renderer test.
2. The unit-test and build command above. It builds the release native libraries, which compile llama.cpp with Vulkan on for both ABIs and OpenCL only for arm64 (the CMake file limits OpenCL to arm64-v8a).
3. Uploads two debug APKs as artifacts: `tune2ai-studio-standard-debug-apk` and `tune2ai-studio-full-debug-apk`.

CI does not run device tests and does not build the Hexagon libraries (no Docker and no Hexagon SDK on the runner).

---

## 14. Verifying what runs where on a phone

### 14.1 Logs

Use the `Tune2AI-llama` tag:

```sh
ADB=~/Library/Android/sdk/platform-tools/adb
$ADB logcat -s Tune2AI-llama:I
```

Look for these lines:

- `model running on <backend>`: the final choice, for example `model running on GPU (Adreno 750, OpenCL)` or `model running on CPU - The GPU supports Q4_0 and Q8_0 models…`.
- `… failed its warm-up run` or `… threw: …`, followed by `trying the next option`: a candidate failed.
- `decode threw on <backend>`: a GPU or NPU failure during a run.
- Per-generation timing (prompt tokens, tokens/s, why generation stopped).
- `ggml_vulkan …`: the Vulkan device summary.

### 14.2 In the app

- The stats chip and the **Ran on** metric show `NPU`, `GPU` or `CPU`.
- **Model & settings → In use now** shows the backend and the reason if it differs from the request.
- The **Run trace** lists every step with its time.

### 14.3 Checklist for the NPU

1. Build the Hexagon libraries (§12) and confirm the `.so` files are in `sdk-llama/src/main/jniLibs/arm64-v8a/`.
2. Build and install the app. Check the APK contains them: `unzip -l app/build/outputs/apk/full/debug/app-full-debug.apk | grep -i htp`.
3. On a Snapdragon 8 Gen 2 or newer phone, set Hardware to NPU, load a Q4_K_M model, send a message.
4. Expect `model running on NPU (HTP0, …)` in logcat. If you see `No NPU is available on this phone`, the library did not load: check the logcat for `CPU backend failed to load` or a `dlopen` error for `libggml-hexagon.so`.
5. Record the device, the chip (for example Snapdragon 8 Gen 3), the model, the tokens/s and the first-token time in the story or release notes. This is the missing evidence (§15).

### 14.4 Checklist for the GPU

1. Hardware: GPU. Load a Q4_0 model (for example Llama 3.2 1B GPU). Expect `GPU (Adreno …, OpenCL)` in logcat.
2. Load a Q4_K_M model with the GPU selected. Expect the note about formats and `running on CPU`.
3. If the process dies, relaunch: the crash guard should load that model on CPU and show "The GPU crashed the app with this model before". Use *Choose GPU to try again* to clear it.

---

## 15. Known gaps and doc drift

These are things I found while writing this guide. Each one is a fact about the repository as it stands. None is a guess.

**Verification gaps**

1. **The NPU has no recorded device result.** The `npu` branch adds the Hexagon path, the UI, the build script and the manifest entry, but the repo records no test or run on a Snapdragon device. The local `.so` files are not in git, so a fresh clone builds without the NPU.
2. **The Hexagon path has no format allowlist.** `opencl_safe_format()` protects the OpenCL path only. In auto mode, an NPU-capable phone sends every model format to the NPU first. Add a check similar to OpenCL once formats are tested.
3. **`TUNE2AI_HAS_HEXAGON` is set but never read.** `CMakeLists.txt` defines it when the Hexagon SDK is used, and `llama_jni.cpp` never checks it. It can be removed, or used to skip the runtime `load("hexagon", …)` call when the library is not built.
4. **Hexagon Docker image variables are assumed.** `build-hexagon.sh` passes `$HEXAGON_SDK_ROOT` and `$HEXAGON_TOOLS_ROOT` into CMake from the container's environment, and the host never sets them. This is unverified.
5. **The Vulkan path fails on Adreno 750** with the NDK's 2022 `glslc`. The repo does not yet record a newer compiler that fixes it (D11 lists this as a revisit trigger).
6. **Device tests are not run in CI**, and the Hexagon libraries are not built in CI.

**Doc drift (text that disagrees with code or other text)**

7. **llama.cpp is not a release tag.** `AGENTS.md` says the submodule is "pinned to a release tag". The pinned commit `2cbfc3cf3` is a development commit dated 2026-11-18 (its message is a CUDA change). The pin is valid, but the description is wrong.
8. **Toolchain versions in `requirements.md` are old.** It says "AGP 9.2, Gradle 9.4 wrapper". The repo uses AGP 9.5.2 and Gradle 9.6.0.
9. **`app/README.md` is stale on one point.** It says "Playground replies are currently simulated; no model backend is connected yet." Milestone 3 connected the real backend, and the README's own sections describe real replies.
10. **The architecture diagram** (`docs/architecture.svg`) shows "llama.cpp, ONNX Runtime, Core ML" as backends and does not show the CPU/GPU/NPU split. §5 of this guide is the current description. The diagram was not re-checked against the code while writing this guide.

**Product gaps (not bugs)**

13. **Hardware choice is global.** `LlamaBackend.hardware` applies to every model loaded after it is set. Per-model choice is a noted ponytail.
14. **Memory (T2AI-025) is not implemented, and Workflows (milestone 6) are simulated in Studio.**
15. **ONNX Runtime (T2AI-012) is deferred** (decision D8).
16. **iOS (milestone 8) is not started.** Kotlin Multiplatform conversion (D1) comes first.
17. **The privacy guard is pattern-based.** It can miss values in unusual formats and can hide harmless numbers (§8.1).

---

## 16. Process: backlog, stories, definition of done

- **Backlog** (`docs/backlog/`): epics `E0`–`E6`, stories `T2AI-000` to `T2AI-054`, grouped into 9 milestones in [backlog/README.md](backlog/README.md).
- **Story status** lives in each story: `Todo`, `In progress`, `Blocked (<reason>)`, `Deferred (<decision>)`, `Done`. See them all with `grep -rn "Status:" docs/backlog`.
- **Tasks** are checkboxes with IDs such as `T2AI-001.2`. Tick one when the code is merged and verified.
- **Working a story:** `/story T2AI-0XX` runs the loop in `.claude/commands/story.md`: check dependencies, set `In progress`, build the tasks in order, tick them, set `Done` when the definition of done holds.
- **Definition of done** (AGENTS.md): every acceptance criterion has a test (or a documented manual check); `./gradlew :app:assembleDebug test` passes; instrumented tests pass for Android or native changes; no architecture rule is broken; docs are updated; the commit message names the story (for example `T2AI-004: SQLite storage`).
- **Dependencies:** do not add a library unless a story or a decision in `architecture.md` calls for it. Add a decision row first.
- **Shortcuts** with a known limit carry a `ponytail:` comment naming the limit and the upgrade path. Grep `ponytail:` to see them all.
- **Public API changes** are deliberate. Keep internals `internal`. Once the API dump exists (T2AI-040), update it in the same change.
- **Recent history** (`git log --oneline`): Studio UI redesign, RAG (T2AI-023/024), Connections, chats, the privacy guard, and the NPU commit (`3712988`).

---

## 17. Glossary

| Term | Meaning |
|---|---|
| **ADB** | Android Debug Bridge. The command-line tool for installing apps and pushing files. |
| **ABI** | Binary interface of a CPU. `arm64-v8a` is 64-bit ARM (all modern phones). `x86_64` is the emulator. |
| **Adreno** | Qualcomm's GPU family. |
| **AGP** | Android Gradle Plugin. |
| **BM25** | A keyword-ranking formula used for keyword search. |
| **CDSP / RPC** | The Hexagon DSP's compute subsystem and the driver that talks to it (`libcdsprpc.so`). |
| **Chat template** | The text format a model expects for system, user and assistant turns. llama.cpp applies it from the GGUF metadata. |
| **CMake / NDK** | Build system for native C++ code, and Android's compiler toolchain. |
| **Decode / prefill** | Prefill processes the whole prompt at once (compute-bound). Decode generates one token at a time (memory-bound). |
| **Embedding** | A vector that represents the meaning of text. Used for search by meaning. |
| **GGUF** | llama.cpp's model file format. |
| **ggml** | The tensor library under llama.cpp. Its backends are CPU, OpenCL, Vulkan, Hexagon, and others. |
| **glslc** | Google's shader compiler; the NDK's copy compiles Vulkan shaders. |
| **HTP** | Hexagon Tensor Processor: the NPU's core. Devices are named `HTP0`, and skels are `libggml-htp-vNN.so`. |
| **JNI** | Java Native Interface: how Kotlin calls C++. |
| **KV cache** | The stored attention state for the tokens already processed. Reusing it avoids re-reading a prompt. |
| **Q4_0, Q4_K_M, Q8_0, F16** | Model quantizations: how many bits each weight uses. Lower is smaller and faster but less accurate. |
| **RAG** | Retrieval-augmented generation: find relevant passages, put them in the prompt. |
| **RRF** | Reciprocal rank fusion: merges two ranked lists by their positions. |
| **SSE** | Server-sent events: a streaming HTTP response format. |
| **Vulkan / OpenCL** | GPU compute APIs. Vulkan is the modern cross-vendor API; OpenCL is the one llama.cpp tunes for Adreno. |
| **WebView** | Android's embedded browser. Studio's UI runs inside one. |

---

*Last checked against the `npu` branch at commit `3712988`. Verify the facts again before relying on them after a change. The backlog and the code are the source of truth; this guide summarizes them.*

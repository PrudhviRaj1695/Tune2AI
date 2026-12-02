package com.tune2ai.studio;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * The downloadable models Studio offers, and which of them fit a given phone. Plain Java with no
 * Android types, so the fit rules run in JVM tests.
 *
 * <p>A model fits when its estimated loaded size stays within both {@link #RAM_BUDGET} of the
 * phone's total memory and the memory currently available to apps. The file must also fit in free
 * storage. Android starts killing apps well before memory is full, so the budget leaves room for
 * the OS, the WebView, and other apps.
 * ponytail: the available-memory snapshot is a conservative heuristic; replace it with measured
 * per-device limits if real devices still get killed.
 */
final class ModelAdvisor {
    /** Share of total RAM one loaded model may use. 8 GB phone: 3B fits; 6 GB: 1.5B; 4 GB: 1B. */
    static final double RAM_BUDGET = 0.35;
    /** Context length Studio loads models with; matches StudioBridge.CONTEXT_LENGTH. */
    static final int CONTEXT_LENGTH = 4096;
    /** Storage kept free after a download so the phone stays usable. */
    static final long STORAGE_RESERVE = 200L * 1024 * 1024;

    enum Fit { BEST, FITS, TOO_LARGE, NO_STORAGE, UNSUPPORTED }

    static final class Entry {
        final String id;          // lowercased file name without .gguf: the id StudioBridge registers
        final String name;
        final String fileName;
        final String url;
        final long sizeBytes;     // exact size of the file on Hugging Face
        final String blurb;
        final boolean openSource; // true for OSI open-source licenses (Apache 2.0), false for proprietary/custom licenses (Llama)

        Entry(String name, String repo, String fileName, long sizeBytes, String blurb, boolean openSource) {
            this.id = fileName.substring(0, fileName.length() - ".gguf".length()).toLowerCase(java.util.Locale.ROOT);
            this.name = name;
            this.fileName = fileName;
            this.url = "https://huggingface.co/" + repo + "/resolve/main/" + fileName;
            this.sizeBytes = sizeBytes;
            this.blurb = blurb;
            this.openSource = openSource;
        }

        Entry(String name, String repo, String fileName, long sizeBytes, String blurb) {
            this(name, repo, fileName, sizeBytes, blurb, true);
        }

        /** Same formula as LlamaBackend.estimateMemoryBytes, from the known file size. */
        long memoryBytes() {
            return sizeBytes + sizeBytes / 10 + CONTEXT_LENGTH * 64L * 1024;
        }
    }

    /** Smallest first. Sizes and file names checked against the Hugging Face repos. */
    static final List<Entry> CATALOG = Collections.unmodifiableList(Arrays.asList(
            new Entry("SmolLM2 135M", "bartowski/SmolLM2-135M-Instruct-GGUF",
                    "SmolLM2-135M-Instruct-Q8_0.gguf", 144_811_360L, "Tiny and fast. Good for testing, weak answers.", true),
            new Entry("SmolLM2 360M", "bartowski/SmolLM2-360M-Instruct-GGUF",
                    "SmolLM2-360M-Instruct-Q4_K_M.gguf", 270_590_880L, "Small and quick on older phones.", true),
            new Entry("Qwen2.5 0.5B", "Qwen/Qwen2.5-0.5B-Instruct-GGUF",
                    "qwen2.5-0.5b-instruct-q4_k_m.gguf", 491_400_032L, "Smallest model that handles Agent tools.", true),
            // Q4_0 builds run on the GPU (OpenCL) on Adreno phones; Q4_K_M runs on the CPU there (D11).
            new Entry("Llama 3.2 1B GPU", "bartowski/Llama-3.2-1B-Instruct-GGUF",
                    "Llama-3.2-1B-Instruct-Q4_0.gguf", 773_025_920L, "Runs on the GPU on Snapdragon phones. Fast.", false),
            new Entry("Llama 3.2 1B", "bartowski/Llama-3.2-1B-Instruct-GGUF",
                    "Llama-3.2-1B-Instruct-Q4_K_M.gguf", 807_694_464L, "Balanced quality and speed.", false),
            new Entry("Qwen2.5 1.5B", "Qwen/Qwen2.5-1.5B-Instruct-GGUF",
                    "qwen2.5-1.5b-instruct-q4_k_m.gguf", 1_117_320_736L, "Better answers and tool use.", true),
            new Entry("Llama 3.2 3B GPU", "bartowski/Llama-3.2-3B-Instruct-GGUF",
                    "Llama-3.2-3B-Instruct-Q4_0.gguf", 1_921_909_280L, "Runs on the GPU on Snapdragon phones. Strong quality.", false),
            new Entry("Llama 3.2 3B", "bartowski/Llama-3.2-3B-Instruct-GGUF",
                    "Llama-3.2-3B-Instruct-Q4_K_M.gguf", 2_019_377_696L, "Strong quality for general chat and tool use.", false),
            new Entry("Qwen2.5 7B", "Qwen/Qwen2.5-7B-Instruct-GGUF",
                    "qwen2.5-7b-instruct-q4_k_m.gguf", 4_680_750_080L, "Larger model for testing quality and memory limits.", true),
            new Entry("Llama 3.1 8B", "bartowski/Meta-Llama-3.1-8B-Instruct-GGUF",
                    "Meta-Llama-3.1-8B-Instruct-Q4_K_M.gguf", 4_920_000_000L, "Large model for high-memory phones and stress testing.", false)));

    /**
     * Offline embedding models for the Sources tab's search by meaning, smallest first. All run on
     * llama.cpp (bert, nomic-bert, gemma-embedding). Sizes and file names checked against Hugging Face.
     */
    static final Entry EMBEDDER = new Entry("BGE small", "CompendiumLabs/bge-small-en-v1.5-gguf",
            "bge-small-en-v1.5-q8_0.gguf", 36_806_944L, "Fastest. English. 384-dimension vectors.");
    static final Entry NOMIC = new Entry("Nomic Embed v1.5", "nomic-ai/nomic-embed-text-v1.5-GGUF",
            "nomic-embed-text-v1.5.Q8_0.gguf", 146_146_432L, "More accurate English search; reads longer passages.");
    static final Entry GEMMA = new Entry("EmbeddingGemma 300M", "ggml-org/embeddinggemma-300M-GGUF",
            "embeddinggemma-300M-Q8_0.gguf", 333_590_944L, "Best quality. 100+ languages, including Hindi, Telugu, and Tamil.", false); // Gemma terms of use: not OSI open source
    static final List<Entry> EMBEDDERS = Collections.unmodifiableList(Arrays.asList(EMBEDDER, NOMIC, GEMMA));

    /**
     * Offline rerankers (cross-encoders) for the Sources tab. After search finds candidates, a reranker reads the
     * question together with each passage and re-orders them by how well they answer it. Run on llama.cpp (rank
     * pooling). Sizes and file names checked against Hugging Face.
     */
    static final Entry JINA_RERANKER = new Entry("Jina Reranker v1 Turbo", "gpustack/jina-reranker-v1-turbo-en-GGUF",
            "jina-reranker-v1-turbo-en-Q8_0.gguf", 41_719_968L, "Fastest. English. Re-orders results in well under a second.");
    static final Entry BGE_RERANKER = new Entry("BGE Reranker v2 M3", "gpustack/bge-reranker-v2-m3-GGUF",
            "bge-reranker-v2-m3-Q4_K_M.gguf", 438_376_864L, "Most accurate. 100+ languages, including Hindi, Telugu, and Tamil. Slower on phones.");
    static final List<Entry> RERANKERS = Collections.unmodifiableList(Arrays.asList(JINA_RERANKER, BGE_RERANKER));

    static boolean isReranker(Entry e) {
        return RERANKERS.contains(e);
    }

    /** Input length rerankers are loaded with: the question plus a passage of a few hundred tokens. */
    static int rerankerContext(Entry e) {
        return 1024;
    }

    /** The reranker to suggest: the small one. Reranking happens on every question, so speed matters more than the last bit of accuracy. */
    static Entry recommendedReranker(long totalRamBytes) {
        return JINA_RERANKER;
    }

    static boolean isEmbedder(Entry e) {
        return EMBEDDERS.contains(e);
    }

    /** Input length the embedder is loaded with: bge-small takes 512 tokens; the others up to 2048. */
    static int embedderContext(Entry e) {
        return e == EMBEDDER ? 512 : 2048;
    }

    /** The embedder to suggest for a phone: the best one whose memory fits comfortably beside a chat model. */
    static Entry recommendedEmbedder(long totalRamBytes) {
        if (totalRamBytes >= 5_500_000_000L) return GEMMA;
        if (totalRamBytes >= 3_500_000_000L) return NOMIC;
        return EMBEDDER;
    }

    static final class Assessment {
        final Entry entry;
        final Fit fit;
        final String reason;

        Assessment(Entry entry, Fit fit, String reason) {
            this.entry = entry;
            this.fit = fit;
            this.reason = reason;
        }
    }

    private ModelAdvisor() {}

    /**
     * Rates every catalog entry. {@link Fit#BEST} is the model with the best speed and quality trade-off, not the
     * largest: on a phone CPU a 3B model reads a prompt at a third of a 1B model's speed, and 7B/8B models write
     * only a few words a second. So the CPU pick is at most {@link #CPU_FAST_BYTES}; with a GPU that runs Q4_0
     * models (Adreno, OpenCL) the GPU builds are preferred and may go up to 3B. Models above
     * {@link #LARGE_BYTES} are offered but never recommended. Private mode excludes local models without
     * a verified open-source license.
     *
     * @param totalRamBytes total memory the OS reports (ActivityManager.MemoryInfo.totalMem)
     * @param availableRamBytes memory currently available to apps (ActivityManager.MemoryInfo.availMem)
     * @param freeStorageBytes free space where models are stored
     * @param supportedAbi whether the phone runs an ABI supported by llama.cpp
     * @param gpuQ4_0 whether this phone has a GPU that runs Q4_0 models
     * @param privateMode whether to exclude models without a verified open-source license
     */
    static List<Assessment> assess(long totalRamBytes, long availableRamBytes, long freeStorageBytes,
            boolean supportedAbi, boolean gpuQ4_0, boolean privateMode) {
        long budget = Math.min((long) (totalRamBytes * RAM_BUDGET), availableRamBytes);
        List<Assessment> out = new ArrayList<>();
        int best = -1;
        for (Entry e : CATALOG) {
            Fit fit;
            String reason;
            if (privateMode && !e.openSource) {
                fit = Fit.UNSUPPORTED;
                reason = "Disabled in Private mode (non-open source license).";
            } else if (!supportedAbi) {
                fit = Fit.UNSUPPORTED;
                reason = "This phone's processor type is not supported (needs 64-bit ARM or x86).";
            } else if (e.memoryBytes() > budget) {
                fit = Fit.TOO_LARGE;
                reason = "Needs about " + gb(e.memoryBytes()) + " RAM; " + gb(availableRamBytes)
                        + " RAM available.";
            } else if (e.sizeBytes + STORAGE_RESERVE > freeStorageBytes) {
                fit = Fit.NO_STORAGE;
                reason = "Needs " + gb(e.sizeBytes + STORAGE_RESERVE) + " of free storage; " + gb(freeStorageBytes) + " is free.";
            } else {
                fit = Fit.FITS;
                reason = "Uses about " + gb(e.memoryBytes()) + " of RAM.";
                if (recommendable(e, gpuQ4_0) && (best < 0 || better(e, out.get(best).entry, gpuQ4_0))) best = out.size();
            }
            out.add(new Assessment(e, fit, reason));
        }
        if (best >= 0) {
            Assessment a = out.get(best);
            String why = gpuQ4_0 && isGpuBuild(a.entry) ? "Runs on this phone's GPU: the fastest good answers here. "
                    : "Best balance of speed and answer quality on this phone. ";
            out.set(best, new Assessment(a.entry, Fit.BEST, why + a.reason));
        }
        return out;
    }

    static List<Assessment> assess(long totalRamBytes, long availableRamBytes, long freeStorageBytes,
            boolean supportedAbi, boolean gpuQ4_0) {
        return assess(totalRamBytes, availableRamBytes, freeStorageBytes, supportedAbi, gpuQ4_0, false);
    }

    static List<Assessment> assess(long totalRamBytes, long availableRamBytes, long freeStorageBytes,
            boolean supportedAbi) {
        return assess(totalRamBytes, availableRamBytes, freeStorageBytes, supportedAbi, false, false);
    }

    /**
     * Whether a helper model (embedder or reranker) can be downloaded here. {@link #assess} only rates chat models,
     * so these have their own check: the same limits (processor, memory, free storage, Private mode), but no
     * "best for this phone" pick.
     */
    static Assessment assessHelper(Entry e, long totalRamBytes, long availableRamBytes, long freeStorageBytes,
            boolean supportedAbi, boolean privateMode) {
        long budget = Math.min((long) (totalRamBytes * RAM_BUDGET), availableRamBytes);
        if (privateMode && !e.openSource) {
            return new Assessment(e, Fit.UNSUPPORTED, "Disabled in Private mode (non-open source license).");
        }
        if (!supportedAbi) {
            return new Assessment(e, Fit.UNSUPPORTED, "This phone's processor type is not supported (needs 64-bit ARM or x86).");
        }
        if (e.memoryBytes() > budget) {
            return new Assessment(e, Fit.TOO_LARGE, "Needs about " + gb(e.memoryBytes()) + " RAM; " + gb(availableRamBytes) + " RAM available.");
        }
        if (e.sizeBytes + STORAGE_RESERVE > freeStorageBytes) {
            return new Assessment(e, Fit.NO_STORAGE, "Needs " + gb(e.sizeBytes + STORAGE_RESERVE) + " of free storage; " + gb(freeStorageBytes) + " is free.");
        }
        return new Assessment(e, Fit.FITS, "Uses about " + gb(e.memoryBytes()) + " of RAM.");
    }

    /** Files above this are never recommended (7B/8B: a few words a second on a phone). */
    static final long LARGE_BYTES = 2_500_000_000L;
    /** Largest file recommended when the model runs on the CPU (Qwen2.5 1.5B). */
    static final long CPU_FAST_BYTES = 1_200_000_000L;

    static boolean isGpuBuild(Entry e) {
        return e.fileName.contains("Q4_0") || e.fileName.contains("q4_0");
    }

    private static boolean recommendable(Entry e, boolean gpu) {
        if (e.sizeBytes > LARGE_BYTES) return false;
        return gpu ? true : e.sizeBytes <= CPU_FAST_BYTES;
    }

    /** With a GPU, a GPU build beats any CPU build; otherwise (and between equals) the larger model wins. */
    private static boolean better(Entry candidate, Entry current, boolean gpu) {
        if (gpu && isGpuBuild(candidate) != isGpuBuild(current)) return isGpuBuild(candidate);
        return candidate.sizeBytes >= current.sizeBytes;
    }

    /** Compatibility helper for JVM callers that only have the total-memory estimate. */
    static List<Assessment> assess(long totalRamBytes, long freeStorageBytes, boolean supportedAbi) {
        return assess(totalRamBytes, (long) (totalRamBytes * RAM_BUDGET), freeStorageBytes, supportedAbi, false);
    }

    static Entry find(String id) {
        for (Entry e : CATALOG) if (e.id.equals(id)) return e;
        for (Entry e : EMBEDDERS) if (e.id.equals(id)) return e;
        for (Entry e : RERANKERS) if (e.id.equals(id)) return e;
        return null;
    }

    static String gb(long bytes) {
        return bytes >= 1_000_000_000L
                ? String.format(java.util.Locale.ROOT, "%.1f GB", bytes / 1e9)
                : (bytes / 1_000_000L) + " MB";
    }
}

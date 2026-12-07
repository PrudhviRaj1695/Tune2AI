package com.tune2ai.studio;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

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
    /** Context sizes Studio offers, smallest first. 32768 is offered by hand only: reading that much takes minutes on a phone. */
    static final int[] CONTEXT_STEPS = {4096, 8192, 16384, 32768};
    /** Largest window chosen automatically: past it, the time to read the prompt hurts more than the extra room helps. */
    static final int AUTO_CONTEXT_MAX = 16384;
    /** Share of total RAM a loaded model and its context cache may use together when choosing the window. */
    static final double CONTEXT_RAM_SHARE = 0.55;

    /**
     * Context window for a chat model of [modelBytes] on a phone with [totalRamBytes]: the largest step up to
     * {@link #AUTO_CONTEXT_MAX} whose model plus attention cache fits in {@link #CONTEXT_RAM_SHARE} of the RAM, never
     * below 4096. At 16-bit the cache costs about 32 to 160 KB per token, growing with model size (a 1.5B model is
     * near 30 KB, a 4B near 140 KB); Studio loads it at 8-bit (8.5 bits per value), about 17/32 of that.
     * ponytail: the per-token figure is a size-based estimate; read layers and KV heads from the GGUF header for exact numbers.
     * A device that cannot run the 8-bit cache falls back to 16-bit, so the window can use up to twice the estimate there.
     */
    static int contextFor(long modelBytes, long totalRamBytes) {
        long perToken = Math.max(32L * 1024, Math.min(160L * 1024, modelBytes / 16_000)) * 17 / 32;
        long budget = (long) (totalRamBytes * CONTEXT_RAM_SHARE);
        int chosen = CONTEXT_STEPS[0];
        for (int step : CONTEXT_STEPS) {
            if (step <= AUTO_CONTEXT_MAX && modelBytes + modelBytes / 10 + step * perToken <= budget) chosen = step;
        }
        return chosen;
    }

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
        final String quant;       // quantization of the file: Q4_0, Q4_K_M, Q8_0; empty for embedding models

        Entry(String name, String repo, String fileName, long sizeBytes, String blurb, String quant) {
            this.id = fileName.substring(0, fileName.length() - ".gguf".length()).toLowerCase(java.util.Locale.ROOT);
            this.name = name;
            this.fileName = fileName;
            this.url = "https://huggingface.co/" + repo + "/resolve/main/" + fileName;
            this.sizeBytes = sizeBytes;
            this.blurb = blurb;
            this.quant = quant;
        }

        Entry(String name, String repo, String fileName, long sizeBytes, String blurb) {
            this(name, repo, fileName, sizeBytes, blurb, "");
        }

        /** Same formula as LlamaBackend.estimateMemoryBytes, from the known file size. */
        long memoryBytes() {
            return sizeBytes + sizeBytes / 10 + CONTEXT_LENGTH * 64L * 1024;
        }
    }

    /**
     * Smallest first. Sizes and file names checked against the Hugging Face repos (a download is verified against the
     * exact size). Models with the same name are the same model in different quantizations: Q4_0 and Q8_0 run on a
     * GPU or NPU as well as the CPU (the formats verified on Adreno, D11); Q4_K_M gives better quality but runs on the
     * CPU only. {@link #preferredIds} picks which build Studio offers first.
     */
    static final List<Entry> CATALOG = Collections.unmodifiableList(Arrays.asList(
            new Entry("SmolLM2 135M", "bartowski/SmolLM2-135M-Instruct-GGUF",
                    "SmolLM2-135M-Instruct-Q8_0.gguf", 144_811_360L, "Tiny and fast. Good for testing, weak answers.", "Q8_0"),
            new Entry("SmolLM2 360M", "bartowski/SmolLM2-360M-Instruct-GGUF",
                    "SmolLM2-360M-Instruct-Q4_0.gguf", 229_733_280L, "Small and quick on older phones.", "Q4_0"),
            new Entry("SmolLM2 360M", "bartowski/SmolLM2-360M-Instruct-GGUF",
                    "SmolLM2-360M-Instruct-Q4_K_M.gguf", 270_590_880L, "Small and quick on older phones.", "Q4_K_M"),
            new Entry("Qwen2.5 0.5B", "Qwen/Qwen2.5-0.5B-Instruct-GGUF",
                    "qwen2.5-0.5b-instruct-q4_0.gguf", 428_730_208L, "Smallest and fastest model here.", "Q4_0"),
            new Entry("Qwen2.5 0.5B", "Qwen/Qwen2.5-0.5B-Instruct-GGUF",
                    "qwen2.5-0.5b-instruct-q4_k_m.gguf", 491_400_032L, "Smallest and fastest model here.", "Q4_K_M"),
            new Entry("Llama 3.2 1B", "bartowski/Llama-3.2-1B-Instruct-GGUF",
                    "Llama-3.2-1B-Instruct-Q4_0.gguf", 773_025_920L, "Balanced quality and speed.", "Q4_0"),
            new Entry("Llama 3.2 1B", "bartowski/Llama-3.2-1B-Instruct-GGUF",
                    "Llama-3.2-1B-Instruct-Q4_K_M.gguf", 807_694_464L, "Balanced quality and speed.", "Q4_K_M"),
            new Entry("Qwen2.5 1.5B", "Qwen/Qwen2.5-1.5B-Instruct-GGUF",
                    "qwen2.5-1.5b-instruct-q4_0.gguf", 1_066_227_232L, "Better answers.", "Q4_0"),
            new Entry("Qwen2.5 1.5B", "Qwen/Qwen2.5-1.5B-Instruct-GGUF",
                    "qwen2.5-1.5b-instruct-q4_k_m.gguf", 1_117_320_736L, "Better answers.", "Q4_K_M"),
            new Entry("Llama 3.2 3B", "bartowski/Llama-3.2-3B-Instruct-GGUF",
                    "Llama-3.2-3B-Instruct-Q4_0.gguf", 1_921_909_280L, "Strong quality for general chat and tool use.", "Q4_0"),
            new Entry("Llama 3.2 3B", "bartowski/Llama-3.2-3B-Instruct-GGUF",
                    "Llama-3.2-3B-Instruct-Q4_K_M.gguf", 2_019_377_696L, "Strong quality for general chat and tool use.", "Q4_K_M"),
            new Entry("Qwen2.5 7B", "bartowski/Qwen2.5-7B-Instruct-GGUF",
                    "Qwen2.5-7B-Instruct-Q4_0.gguf", 4_444_121_792L, "Larger model for testing quality and memory limits.", "Q4_0"),
            new Entry("Qwen2.5 7B", "bartowski/Qwen2.5-7B-Instruct-GGUF",
                    "Qwen2.5-7B-Instruct-Q4_K_M.gguf", 4_683_074_240L, "Larger model for testing quality and memory limits.", "Q4_K_M"),
            new Entry("Llama 3.1 8B", "QuantFactory/Meta-Llama-3.1-8B-Instruct-GGUF",
                    "Meta-Llama-3.1-8B-Instruct.Q4_0.gguf", 4_661_211_680L, "Large model for high-memory phones and stress testing.", "Q4_0"),
            new Entry("Llama 3.1 8B", "bartowski/Meta-Llama-3.1-8B-Instruct-GGUF",
                    "Meta-Llama-3.1-8B-Instruct-Q4_K_M.gguf", 4_920_739_232L, "Large model for high-memory phones and stress testing.", "Q4_K_M")));

    /** Whether a quantization runs on a GPU or NPU (as well as the CPU). Q4_K_M runs on the CPU only (D11). */
    static boolean runsOnAccelerator(Entry e) {
        return "Q4_0".equals(e.quant) || "Q8_0".equals(e.quant);
    }

    /**
     * The build of each model to offer first: the GPU/NPU-friendly one when the phone has a GPU or NPU, otherwise the
     * CPU-best one. A model with no build for the hardware keeps what it has, so every model stays available.
     */
    static Set<String> preferredIds(boolean accelerated) {
        Map<String, List<Entry>> families = new LinkedHashMap<>();
        for (Entry e : CATALOG) families.computeIfAbsent(e.name, k -> new ArrayList<>()).add(e);
        Set<String> ids = new HashSet<>();
        for (List<Entry> variants : families.values()) {
            List<Entry> match = new ArrayList<>();
            for (Entry e : variants) if (runsOnAccelerator(e) == accelerated) match.add(e);
            for (Entry e : match.isEmpty() ? variants : match) ids.add(e.id);
        }
        return ids;
    }

    /**
     * Offline embedding models for the Sources tab's search by meaning, smallest first. All run on
     * llama.cpp (bert, nomic-bert, gemma-embedding). Sizes and file names checked against Hugging Face.
     */
    static final Entry EMBEDDER = new Entry("BGE small", "CompendiumLabs/bge-small-en-v1.5-gguf",
            "bge-small-en-v1.5-q8_0.gguf", 36_806_944L, "Fastest. English. 384-dimension vectors.");
    static final Entry NOMIC = new Entry("Nomic Embed v1.5", "nomic-ai/nomic-embed-text-v1.5-GGUF",
            "nomic-embed-text-v1.5.Q8_0.gguf", 146_146_432L, "More accurate English search; reads longer passages.");
    static final Entry GEMMA = new Entry("EmbeddingGemma 300M", "ggml-org/embeddinggemma-300M-GGUF",
            "embeddinggemma-300M-Q8_0.gguf", 333_590_944L, "Best quality. 100+ languages, including Hindi, Telugu, and Tamil.");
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
     * Rates every catalog entry for a phone. The largest entry that fits is {@link Fit#BEST}.
     *
     * @param totalRamBytes total memory the OS reports (ActivityManager.MemoryInfo.totalMem)
     * @param availableRamBytes memory currently available to apps (ActivityManager.MemoryInfo.availMem)
     * @param freeStorageBytes free space where models are stored
     * @param supportedAbi whether the phone runs one of the ABIs llama.cpp is built for
     * @param accelerated whether the phone has a GPU or NPU; the best fit is chosen among the builds that suit it
     */
    static List<Assessment> assess(long totalRamBytes, long availableRamBytes, long freeStorageBytes,
            boolean supportedAbi, boolean accelerated) {
        Set<String> preferred = preferredIds(accelerated);
        long budget = Math.min((long) (totalRamBytes * RAM_BUDGET), availableRamBytes);
        List<Assessment> out = new ArrayList<>();
        int best = -1;
        for (Entry e : CATALOG) {
            Fit fit;
            String reason;
            if (!supportedAbi) {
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
                if (preferred.contains(e.id)) best = out.size();
            }
            out.add(new Assessment(e, fit, reason));
        }
        if (best >= 0) {
            Assessment a = out.get(best);
            out.set(best, new Assessment(a.entry, Fit.BEST, "Largest model that runs safely on this phone. " + a.reason));
        }
        return out;
    }

    static List<Assessment> assess(long totalRamBytes, long availableRamBytes, long freeStorageBytes, boolean supportedAbi) {
        return assess(totalRamBytes, availableRamBytes, freeStorageBytes, supportedAbi, false);
    }

    /**
     * Whether a helper model (embedder or reranker) can be downloaded here. {@link #assess} only rates chat models,
     * so these have their own check: the same limits (processor, memory, free storage), but no "best for this
     * phone" pick. Helper models run on the phone, so Private mode never blocks them.
     */
    static Assessment assessHelper(Entry e, long totalRamBytes, long availableRamBytes, long freeStorageBytes, boolean supportedAbi) {
        long budget = Math.min((long) (totalRamBytes * RAM_BUDGET), availableRamBytes);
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

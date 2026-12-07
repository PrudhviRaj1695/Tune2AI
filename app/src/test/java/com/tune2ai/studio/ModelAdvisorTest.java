package com.tune2ai.studio;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.List;

import org.junit.Test;

public class ModelAdvisorTest {
    private static final long GB = 1_000_000_000L;
    private static final long PLENTY = 64 * GB;

    /** Phones report less than the marketed RAM: an "8 GB" phone typically reports about 7.4 GB. */
    @Test
    public void recommendsLargestModelThatFits() {
        assertEquals("Llama 3.2 3B", best(7_400_000_000L));
        assertEquals("Qwen2.5 1.5B", best(5_600_000_000L));
        assertEquals("Llama 3.2 1B", best(3_700_000_000L));
        assertEquals("Qwen2.5 0.5B", best(2_800_000_000L));
        assertEquals("SmolLM2 360M", best(1_800_000_000L));
    }

    @Test
    public void modelsAboveTheBudgetAreTooLarge() {
        List<ModelAdvisor.Assessment> all = ModelAdvisor.assess(5_600_000_000L, PLENTY, true);
        ModelAdvisor.Assessment big = all.get(all.size() - 1);
        assertEquals(ModelAdvisor.Fit.TOO_LARGE, big.fit);
        for (ModelAdvisor.Assessment a : all) {
            if (a.fit == ModelAdvisor.Fit.FITS || a.fit == ModelAdvisor.Fit.BEST) {
                assertTrue(a.entry.memoryBytes() <= 5_600_000_000L * ModelAdvisor.RAM_BUDGET);
            }
        }
    }

    @Test
    public void currentAvailableMemoryCanBlockAModelThatFitsTheDeviceBudget() {
        List<ModelAdvisor.Assessment> all = ModelAdvisor.assess(12 * GB, GB, PLENTY, true);
        assertEquals("Qwen2.5 0.5B", bestOf(all));
        assertEquals(ModelAdvisor.Fit.TOO_LARGE, byId(all, "llama-3.2-1b-instruct-q4_0").fit);
    }

    @Test
    public void lowStorageBlocksDownloadsThatWouldFillThePhone() {
        List<ModelAdvisor.Assessment> all = ModelAdvisor.assess(12 * GB, 12 * GB, GB, true, true);
        // The 773 MB Q4_0 build still leaves the 200 MB reserve; the 808 MB Q4_K_M build does not.
        assertEquals("Llama 3.2 1B", bestOf(all));
        assertEquals(ModelAdvisor.Fit.NO_STORAGE, byId(all, "llama-3.2-1b-instruct-q4_k_m").fit);
    }

    @Test
    public void unsupportedAbiHasNoRecommendation() {
        List<ModelAdvisor.Assessment> all = ModelAdvisor.assess(12 * GB, PLENTY, false);
        assertNull(bestOf(all));
        for (ModelAdvisor.Assessment a : all) assertEquals(ModelAdvisor.Fit.UNSUPPORTED, a.fit);
    }

    @Test
    public void tinyPhoneGetsNothing() {
        assertNull(best(500_000_000L));
    }

    @Test
    public void catalogIdsMatchTheIdsStudioRegistersDownloadsUnder() {
        ModelAdvisor.Entry e = ModelAdvisor.find("llama-3.2-1b-instruct-q4_k_m");
        assertNotNull(e);
        assertEquals("https://huggingface.co/bartowski/Llama-3.2-1B-Instruct-GGUF/resolve/main/Llama-3.2-1B-Instruct-Q4_K_M.gguf", e.url);
        for (ModelAdvisor.Entry c : ModelAdvisor.CATALOG) assertTrue(c.url.startsWith("https://huggingface.co/"));
    }

    @Test
    public void embeddingModelIsDownloadableButNeverRecommendedForChat() {
        assertEquals(ModelAdvisor.EMBEDDER, ModelAdvisor.find("bge-small-en-v1.5-q8_0"));
        assertEquals(ModelAdvisor.NOMIC, ModelAdvisor.find("nomic-embed-text-v1.5.q8_0"));
        assertEquals(ModelAdvisor.GEMMA, ModelAdvisor.find("embeddinggemma-300m-q8_0"));
        for (ModelAdvisor.Assessment a : ModelAdvisor.assess(12 * GB, PLENTY, true)) {
            assertTrue(!ModelAdvisor.isEmbedder(a.entry));
        }
        assertEquals(ModelAdvisor.GEMMA, ModelAdvisor.recommendedEmbedder(7_400_000_000L));
        assertEquals(ModelAdvisor.NOMIC, ModelAdvisor.recommendedEmbedder(3_700_000_000L));
        assertEquals(ModelAdvisor.EMBEDDER, ModelAdvisor.recommendedEmbedder(2_800_000_000L));
        assertEquals(512, ModelAdvisor.embedderContext(ModelAdvisor.EMBEDDER));
        assertEquals(2048, ModelAdvisor.embedderContext(ModelAdvisor.GEMMA));
    }

    @Test
    public void aGpuOrNpuGetsTheQ4_0BuildsAndACpuOnlyPhoneGetsQ4_K_M() {
        for (String id : ModelAdvisor.preferredIds(true)) {
            assertTrue(id, ModelAdvisor.runsOnAccelerator(ModelAdvisor.find(id)));
        }
        assertTrue(ModelAdvisor.preferredIds(true).contains("llama-3.2-3b-instruct-q4_0"));
        assertTrue(!ModelAdvisor.preferredIds(true).contains("llama-3.2-3b-instruct-q4_k_m"));
        assertTrue(ModelAdvisor.preferredIds(false).contains("llama-3.2-3b-instruct-q4_k_m"));
        assertTrue(!ModelAdvisor.preferredIds(false).contains("llama-3.2-3b-instruct-q4_0"));
    }

    @Test
    public void everyModelStaysAvailableWhateverTheHardware() {
        // SmolLM2 135M has only a Q8_0 build, so a CPU-only phone still gets it.
        assertTrue(ModelAdvisor.preferredIds(false).contains("smollm2-135m-instruct-q8_0"));
        for (boolean accelerated : new boolean[] {true, false}) {
            java.util.Set<String> names = new java.util.HashSet<>();
            for (String id : ModelAdvisor.preferredIds(accelerated)) names.add(ModelAdvisor.find(id).name);
            java.util.Set<String> all = new java.util.HashSet<>();
            for (ModelAdvisor.Entry e : ModelAdvisor.CATALOG) all.add(e.name);
            assertEquals(all, names);
        }
    }

    @Test
    public void theBestFitFollowsTheHardware() {
        ModelAdvisor.Assessment onGpu = bestEntry(ModelAdvisor.assess(12 * GB, PLENTY, PLENTY, true, true));
        ModelAdvisor.Assessment onCpu = bestEntry(ModelAdvisor.assess(12 * GB, PLENTY, PLENTY, true, false));
        assertTrue(ModelAdvisor.runsOnAccelerator(onGpu.entry));
        assertEquals("Q4_K_M", onCpu.entry.quant);
    }

    @Test
    public void catalogIdsAreUnique() {
        java.util.Set<String> ids = new java.util.HashSet<>();
        for (ModelAdvisor.Entry e : ModelAdvisor.CATALOG) assertTrue(e.id, ids.add(e.id));
    }

    private static ModelAdvisor.Assessment byId(List<ModelAdvisor.Assessment> all, String id) {
        for (ModelAdvisor.Assessment a : all) if (a.entry.id.equals(id)) return a;
        throw new AssertionError("no catalog entry " + id);
    }

    private static ModelAdvisor.Assessment bestEntry(List<ModelAdvisor.Assessment> all) {
        for (ModelAdvisor.Assessment a : all) if (a.fit == ModelAdvisor.Fit.BEST) return a;
        throw new AssertionError("no best fit");
    }

    private static String best(long totalRam) {
        return bestOf(ModelAdvisor.assess(totalRam, PLENTY, true));
    }

    private static String bestOf(List<ModelAdvisor.Assessment> all) {
        String best = null;
        for (ModelAdvisor.Assessment a : all) {
            if (a.fit == ModelAdvisor.Fit.BEST) {
                assertNull("only one best", best);
                best = a.entry.name;
            }
        }
        return best;
    }

    private static ModelAdvisor.Assessment named(List<ModelAdvisor.Assessment> all, String name) {
        for (ModelAdvisor.Assessment a : all) if (a.entry.name.equals(name)) return a;
        throw new AssertionError("no catalog entry " + name);
    }

    @Test
    public void rerankersAreCatalogedButNeverChatModelsOrEmbedders() {
        assertEquals(ModelAdvisor.JINA_RERANKER, ModelAdvisor.find("jina-reranker-v1-turbo-en-q8_0"));
        assertEquals(ModelAdvisor.BGE_RERANKER, ModelAdvisor.find("bge-reranker-v2-m3-q4_k_m"));
        for (ModelAdvisor.Entry r : ModelAdvisor.RERANKERS) {
            assertTrue(ModelAdvisor.isReranker(r));
            assertTrue(!ModelAdvisor.isEmbedder(r));
            assertTrue(r.url.startsWith("https://huggingface.co/gpustack/"));
            assertTrue(!ModelAdvisor.CATALOG.contains(r));
        }
        assertEquals(41_719_968L, ModelAdvisor.JINA_RERANKER.sizeBytes);
        assertEquals(ModelAdvisor.JINA_RERANKER, ModelAdvisor.recommendedReranker(16_000_000_000L));
        assertEquals(1024, ModelAdvisor.rerankerContext(ModelAdvisor.BGE_RERANKER));
    }

    /** Regression: helper models are not in the chat catalog, so assess() never rated them and downloads were refused. */
    @Test
    public void helperModelsCanBeDownloadedOnAnOrdinaryPhone() {
        long total = 6_000_000_000L, avail = 3_000_000_000L, storage = 20_000_000_000L;
        java.util.List<ModelAdvisor.Entry> helpers = new java.util.ArrayList<>(ModelAdvisor.EMBEDDERS);
        helpers.addAll(ModelAdvisor.RERANKERS);
        for (ModelAdvisor.Entry e : helpers) {
            assertEquals(e.name, ModelAdvisor.Fit.FITS, ModelAdvisor.assessHelper(e, total, avail, storage, true).fit);
        }
    }

    @Test
    public void helperModelsAreRefusedWithAReasonWhenTheyCannotFit() {
        ModelAdvisor.Entry e = ModelAdvisor.EMBEDDER;
        assertEquals(ModelAdvisor.Fit.NO_STORAGE, ModelAdvisor.assessHelper(e, 6_000_000_000L, 3_000_000_000L, 100_000_000L, true).fit);
        assertEquals(ModelAdvisor.Fit.UNSUPPORTED, ModelAdvisor.assessHelper(e, 6_000_000_000L, 3_000_000_000L, 20_000_000_000L, false).fit);
        assertEquals(ModelAdvisor.Fit.TOO_LARGE, ModelAdvisor.assessHelper(ModelAdvisor.BGE_RERANKER, 6_000_000_000L, 100_000_000L, 20_000_000_000L, true).fit);
    }

    @Test
    public void contextWindowGrowsWithRamAndShrinksWithModelSize() {
        // Phones report less than the marketed RAM: "8 GB" reports about 7.4, "12 GB" about 11.5, "4 GB" about 3.7.
        // A 2 GB model (a 3B at Q4), with the 8-bit attention cache: a 6 GB phone gets 8192, an 8 GB phone 16384,
        // a 12 GB phone also 16384 (the automatic limit), a 4 GB phone stays at the floor.
        assertEquals(8192, ModelAdvisor.contextFor(2 * GB, (long) (5.5 * GB)));
        assertEquals(16384, ModelAdvisor.contextFor(2 * GB, (long) (7.4 * GB)));
        assertEquals(16384, ModelAdvisor.contextFor(2 * GB, (long) (11.5 * GB)));
        assertEquals(4096, ModelAdvisor.contextFor(2 * GB, (long) (3.7 * GB)));
        // 32768 is never picked automatically: reading that much before answering takes minutes on a phone.
        assertEquals(16384, ModelAdvisor.contextFor(GB / 2, 16 * GB));
        // A small model leaves room for more context on the same phone.
        assertEquals(16384, ModelAdvisor.contextFor(GB, (long) (7.4 * GB)));
        // Never below the floor, even when nothing fits.
        assertEquals(4096, ModelAdvisor.contextFor(5 * GB, (long) (3.7 * GB)));
    }
}

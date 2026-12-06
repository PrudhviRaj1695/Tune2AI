package com.tune2ai.sdk.api

import com.tune2ai.sdk.services.rag.Targets

/**
 * A question with the facts a good answer needs, for [com.tune2ai.sdk.Tune2AI.evaluateContext]. Every fact must
 * appear (case, punctuation and spacing ignored) for the case to count as found: "4,400", "Terminal 2", "60 days".
 */
data class ContextCase(val question: String, val facts: List<String>) {
    internal fun foundIn(text: String): Boolean {
        val haystack = " " + Targets.normalize(text) + " "
        return facts.map(Targets::normalize).filter { it.isNotEmpty() }.let { f -> f.isNotEmpty() && f.all { haystack.contains(" $it ") } }
    }
}

/** Exactly what a chat request would give the model for one question (nothing is generated). */
class ContextPreview(
    val modelId: String,
    /** The model's window in tokens, and how many the assembled input is estimated to use. */
    val contextLength: Int,
    val tokens: Int,
    val summary: String,
    /** What went in ("rag:notes.md#2", "conversation:…") and what was left out to fit. */
    val included: List<String>,
    val omitted: List<String>,
    /** The assembled input as the model reads it. */
    val text: String,
)

/**
 * Per case: [retrieved] means search found every fact in the passages it picked; [delivered] means they were still
 * in the input after fitting it to the model's window. Found but not delivered is a budget loss (the window is too
 * small), not found at all is a search miss.
 */
class ContextCaseResult(
    val case: ContextCase,
    val retrieved: Boolean,
    val delivered: Boolean,
    val tokens: Int,
    val omitted: Int,
)

class ContextReport(val modelId: String, val contextLength: Int, val results: List<ContextCaseResult>) {
    private fun rate(count: Int) = if (results.isEmpty()) 0f else count.toFloat() / results.size
    val retrievedRate: Float get() = rate(results.count { it.retrieved })
    val deliveredRate: Float get() = rate(results.count { it.delivered })
    val lostToBudget: List<ContextCase> get() = results.filter { it.retrieved && !it.delivered }.map { it.case }
    val missedBySearch: List<ContextCase> get() = results.filter { !it.retrieved }.map { it.case }

    override fun toString() = "found ${"%.0f".format(retrievedRate * 100)}% · given to the model ${"%.0f".format(deliveredRate * 100)}% · " +
        "${lostToBudget.size} lost to the window, ${missedBySearch.size} missed by search · window $contextLength"
}

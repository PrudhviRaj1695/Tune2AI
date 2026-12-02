package com.tune2ai.sdk.api

/**
 * A question with a known answer location, for [KnowledgeApi.evaluate]: search is right when it returns a passage
 * from [source] (a document's id or name) that contains [contains] (when given; case-insensitive).
 */
data class RetrievalCase(val question: String, val source: String, val contains: String? = null) {
    internal fun matches(passage: RetrievedChunk): Boolean =
        (passage.sourceId == source || passage.sourceName == source) &&
            (contains == null || passage.text.contains(contains, ignoreCase = true))
}

/** [rank] is the 1-based position of the first right passage, or null when search missed it. */
class RetrievalCaseResult(val case: RetrievalCase, val rank: Int?, val topRef: String?)

/** Results of [KnowledgeApi.evaluate] with [k] passages per question. */
class RetrievalReport(val k: Int, val results: List<RetrievalCaseResult>) {
    /** Share of questions whose right passage was among the [k] returned. */
    val hitRate: Float get() = if (results.isEmpty()) 0f else results.count { it.rank != null }.toFloat() / results.size

    /** Mean reciprocal rank: 1.0 when the right passage is always first, lower the further down it is. */
    val mrr: Float get() = if (results.isEmpty()) 0f else results.sumOf { 1.0 / (it.rank ?: Int.MAX_VALUE) }.toFloat() / results.size

    val misses: List<RetrievalCase> get() = results.filter { it.rank == null }.map { it.case }

    override fun toString() = "hit@$k ${"%.0f".format(hitRate * 100)}% · MRR ${"%.2f".format(mrr)} · ${misses.size} missed of ${results.size}"
}

package com.tune2ai.sdk.services.rag

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.ln

/** BM25 score of a chunk for a query, and the share of distinct query terms it contains. */
internal class Bm25(val score: Float, val coverage: Float)

/**
 * Inverted index for BM25 keyword search. Each source's chunks are tokenized once (text plus title
 * and section) and kept until that source changes, so a query only touches the chunks that contain
 * one of its terms instead of re-tokenizing the whole corpus on every question.
 *
 * Changes are detected by list identity (see [VectorIndex.bySource]); postings are rebuilt from the
 * cached term counts after any change, which is cheap next to tokenizing.
 */
internal class KeywordIndex {
    private class Doc(val chunk: IndexedChunk, val counts: Map<String, Int>, val length: Int)

    private val lock = Mutex()
    private val docs = HashMap<String, Pair<List<IndexedChunk>, List<Doc>>>()
    private var postings: Map<String, List<Doc>> = emptyMap()
    private var docCount = 0
    private var avgLength = 1.0

    suspend fun rank(
        query: String,
        bySource: Map<String, List<IndexedChunk>>,
        extra: (IndexedChunk) -> String,
    ): List<Pair<IndexedChunk, Bm25>> = lock.withLock {
        sync(bySource, extra)
        val terms = RagEngine.terms(query).distinct()
        if (terms.isEmpty() || docCount == 0) return@withLock emptyList()
        // A word nobody wrote is probably a typo: search the closest words that exist, at a lower weight.
        val weights = LinkedHashMap<String, Double>()
        for (t in terms) {
            if (postings.containsKey(t)) weights[t] = 1.0
            else for (near in closest(t)) weights.merge(near, FUZZY_WEIGHT) { a, b -> maxOf(a, b) }
        }
        val scores = HashMap<Doc, DoubleArray>() // [score, matched terms]
        for ((t, weight) in weights) {
            val list = postings[t] ?: continue
            val idf = ln(1 + (docCount - list.size + 0.5) / (list.size + 0.5))
            for (d in list) {
                val tf = d.counts.getValue(t)
                val acc = scores.getOrPut(d) { DoubleArray(2) }
                acc[0] += weight * idf * tf * (K1 + 1) / (tf + K1 * (1 - B + B * d.length / avgLength))
                // A corrected word counts almost fully towards covering the question: it is the user's word, misspelt.
                acc[1] += if (weight < 1.0) FUZZY_COVERAGE else weight
            }
        }
        scores.entries
            .map { (d, acc) -> d.chunk to Bm25(acc[0].toFloat(), (acc[1] / terms.size).toFloat()) }
            .sortedByDescending { it.second.score }
    }

    /**
     * Chunks whose indexed text contains every one of [terms] (an exact lookup through the postings, not a scan of
     * the corpus). A superset of the chunks that contain a phrase or identifier: callers confirm on the real text.
     * Call after [rank], which brings the index up to date.
     */
    suspend fun containing(terms: List<String>): List<IndexedChunk> = lock.withLock {
        val distinct = terms.distinct()
        if (distinct.isEmpty()) return@withLock emptyList()
        val lists = distinct.map { postings[it] ?: return@withLock emptyList() }.sortedBy { it.size }
        val rest = lists.drop(1).map { l -> l.map { it.chunk }.toHashSet() }
        lists.first().map { it.chunk }.filter { c -> rest.all { c in it } }
    }

    /**
     * Words in the index within one typo (two for long words) of [term], best first, at most two. Short words and
     * anything with a digit are never corrected (a wrong guess for "4400" or "VPN" is worse than no match), and a
     * correction must start with the same letter, which is where people rarely slip.
     * ponytail: scans the vocabulary per unmatched word; fine to ~100k distinct words, then add a BK-tree or n-gram index.
     */
    private fun closest(term: String): List<String> {
        if (term.length < MIN_FUZZY_LENGTH || term.any { it.isDigit() }) return emptyList()
        val limit = if (term.length >= 9) 2 else 1
        return postings.entries.asSequence()
            // The first letter is where people rarely slip, except on long words ("yummalagunta" for "tummalagunta").
            .filter { (word, _) -> (word[0] == term[0] || term.length >= LONG_WORD) && kotlin.math.abs(word.length - term.length) <= limit && word.none { it.isDigit() } }
            .mapNotNull { (word, docs) -> editDistance(term, word, limit).takeIf { it <= limit }?.let { Triple(word, it, docs.size) } }
            .sortedWith(compareBy({ it.second }, { -it.third }))
            .take(2).map { it.first }.toList()
    }

    private fun editDistance(a: String, b: String, limit: Int): Int {
        var prev = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val cur = IntArray(b.length + 1)
            cur[0] = i
            var rowMin = cur[0]
            for (j in 1..b.length) {
                cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
                rowMin = minOf(rowMin, cur[j])
            }
            if (rowMin > limit) return limit + 1
            prev = cur
        }
        return prev[b.length]
    }

    private fun sync(bySource: Map<String, List<IndexedChunk>>, extra: (IndexedChunk) -> String) {
        var changed = docs.keys.retainAll(bySource.keys)
        for ((sourceId, chunks) in bySource) {
            if (docs[sourceId]?.first === chunks) continue
            docs[sourceId] = chunks to chunks.map { c ->
                val words = RagEngine.terms(c.text + " " + extra(c))
                Doc(c, words.groupingBy { it }.eachCount(), words.size)
            }
            changed = true
        }
        if (!changed) return
        val all = docs.values.flatMap { it.second }
        val map = HashMap<String, MutableList<Doc>>()
        for (d in all) for (t in d.counts.keys) map.getOrPut(t) { ArrayList() } += d
        postings = map
        docCount = all.size
        avgLength = if (all.isEmpty()) 1.0 else all.sumOf { it.length }.toDouble() / all.size
    }

    private companion object {
        const val FUZZY_WEIGHT = 0.6
        const val FUZZY_COVERAGE = 0.9
        const val LONG_WORD = 8
        const val MIN_FUZZY_LENGTH = 5
        const val K1 = 1.2
        const val B = 0.75
    }
}

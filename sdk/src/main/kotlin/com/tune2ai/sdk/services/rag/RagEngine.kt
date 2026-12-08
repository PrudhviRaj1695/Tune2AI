package com.tune2ai.sdk.services.rag

import com.tune2ai.sdk.api.AnswerDetail
import com.tune2ai.sdk.api.KnowledgeSource
import com.tune2ai.sdk.api.ModelDescriptor
import com.tune2ai.sdk.api.RetrievedChunk
import com.tune2ai.sdk.api.Tune2AIException
import com.tune2ai.sdk.core.Storage
import com.tune2ai.sdk.services.context.ContextItem
import com.tune2ai.sdk.services.context.ContextSource
import com.tune2ai.sdk.services.embedding.EmbeddingService
import com.tune2ai.sdk.services.embedding.cosine
import com.tune2ai.sdk.services.rerank.RerankService
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json

/**
 * Add, update, delete, and retrieve app knowledge (FR-SVC-5, T2AI-024.3).
 *
 * Indexing: text is split into section-aware chunks ([Chunker]); each chunk is embedded together
 * with its document title and section heading, so "the deadline" in a section called "Tax" is
 * found by a question about tax deadlines. Without an embedding model, chunks are stored without
 * vectors and [reindex] embeds them later.
 *
 * Retrieval is hybrid:
 * 1. Semantic: cosine similarity between the query (with the model's query instruction, see
 *    [QueryStyle]) and each chunk, keeping those above the similarity floor.
 * 2. Keyword: BM25 over chunk text, title, and section, keeping chunks that contain enough of the
 *    query's words (exact names and numbers that embeddings miss).
 * 3. The two rankings are merged with reciprocal rank fusion, at most [MAX_PER_SOURCE] passages
 *    come from one document unless it is the only match, and neighbouring chunks of the same
 *    document are merged into one passage so the model sees the whole thought once.
 *
 * Adding an existing id replaces all of its chunks; deleted content never appears in retrieval.
 */
class RagEngine(
    private val storage: Storage,
    private val embeddings: EmbeddingService?,
    chunker: Chunker = Chunker(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val reranker: RerankService? = null,
) {
    private val index = VectorIndex(storage)

    /** Use the reranking model, when one is installed, to put the best passages first. */
    @Volatile var rerank: Boolean = true

    /** Reranking model to prefer when several are installed; null lets the router choose. */
    @Volatile var preferredRerankModel: String? = null

    /** Id of the reranking model searches will use, or null when none is installed or [rerank] is off. */
    fun rerankModel(): String? = if (rerank) reranker?.modelId(preferredRerankModel) else null

    /** How new documents are split. [rechunk] applies a change to existing ones. */
    @Volatile var chunking: ChunkingStrategy = chunker.strategy
    private val json = Json { ignoreUnknownKeys = true }

    /** Embedding model to use when several are installed; null lets the router choose. */
    @Volatile var preferredEmbeddingModel: String? = null

    /** Embedding model new content is indexed with, or null when retrieval uses keywords. */
    fun embeddingModel(): String? = embeddings?.modelId(preferredEmbeddingModel)

    suspend fun add(id: String, name: String, text: String, metadata: Map<String, String> = emptyMap()): KnowledgeSource {
        if (id.isBlank()) throw Tune2AIException.InvalidRequest("A knowledge source needs an id")
        val strategy = chunking
        val pieces = Chunker(strategy).pieces(text)
        val chunks = pieces.mapIndexed { i, p -> IndexedChunk(id, i, p.text, null, null, p.section, p.parent) }
        val (vectors, modelId) = embed(name, chunks)
        index.replace(id, chunks.mapIndexed { i, c -> c.withVector(vectors?.get(i), modelId) })
        // The original text is kept so a different chunking strategy can re-split it later.
        storage.put(TEXTS, VectorIndex.keyOf(id), text.take(MAX_STORED_TEXT))
        val source = KnowledgeSource(id, name, metadata + (CHUNKING_KEY to strategy.id), pieces.size, text.length, clock(), modelId)
        putSource(source)
        return source
    }

    /**
     * Re-splits every document whose chunks were made with another strategy than [chunking] (and
     * re-embeds them). Documents indexed before original text was kept are rebuilt from their chunks.
     * Returns how many were re-split. [onProgress] gets (done, total).
     */
    suspend fun rechunk(onProgress: (Int, Int) -> Unit = { _, _ -> }): Int {
        val target = chunking.id
        val stale = sources().filter { (it.metadata[CHUNKING_KEY] ?: ChunkingStrategy.SMART.id) != target }
        stale.forEachIndexed { n, source ->
            val text = storage.get(TEXTS, VectorIndex.keyOf(source.id))
                ?: index.chunksOf(source.id).takeIf { it.isNotEmpty() }?.let { chunks -> mergeTexts(chunks.map { it.text }) }
            if (text != null) {
                val kept = add(source.id, source.name, text, source.metadata - CHUNKING_KEY)
                // Keep the original "added" time so the Sources list order does not change.
                putSource(kept.copy(addedAtMillis = source.addedAtMillis))
            }
            onProgress(n + 1, stale.size)
        }
        return stale.size
    }

    /** Replaces a source's metadata without re-chunking or re-embedding it (e.g. a file whose content did not change). */
    suspend fun updateMetadata(id: String, metadata: Map<String, String>): Boolean {
        val source = sources().firstOrNull { it.id == id } ?: return false
        putSource(source.copy(metadata = metadata))
        return true
    }

    suspend fun delete(id: String): Boolean {
        val removed = index.remove(id)
        storage.delete(TEXTS, VectorIndex.keyOf(id))
        val deleted = storage.delete(SOURCES, VectorIndex.keyOf(id))
        sourcesCache = null
        return deleted || removed
    }

    /** Cached after the first read; every write to [SOURCES] goes through this class and clears it. */
    @Volatile private var sourcesCache: List<KnowledgeSource>? = null

    suspend fun sources(): List<KnowledgeSource> = sourcesCache ?: storage.list(SOURCES).values
        .mapNotNull { runCatching { json.decodeFromString(KnowledgeSource.serializer(), it) }.getOrNull() }
        .sortedByDescending { it.addedAtMillis }
        .also { sourcesCache = it }

    private suspend fun putSource(source: KnowledgeSource) {
        storage.put(SOURCES, VectorIndex.keyOf(source.id), json.encodeToString(KnowledgeSource.serializer(), source))
        sourcesCache = null
    }

    suspend fun clear() {
        index.clear()
        storage.clear(SOURCES)
        storage.clear(TEXTS)
        sourcesCache = null
    }

    /**
     * Re-embeds every source whose chunks lack vectors from the current embedding model.
     * Returns how many sources were updated. [onProgress] gets (done, total).
     */
    suspend fun reindex(onProgress: (Int, Int) -> Unit = { _, _ -> }): Int {
        val model = embeddingModel() ?: return 0
        val stale = sources().filter { it.embeddingModel != model }
        stale.forEachIndexed { n, source ->
            val chunks = index.chunksOf(source.id)
            val (vectors, modelId) = embed(source.name, chunks)
            index.replace(source.id, chunks.mapIndexed { i, c -> c.withVector(vectors?.get(i), modelId) })
            putSource(source.copy(embeddingModel = modelId))
            onProgress(n + 1, stale.size)
        }
        return stale.size
    }

    /** The passage behind a trace reference such as "notes.md#2" or "notes.md#2-3". */
    suspend fun passage(ref: String): RetrievedChunk? {
        val match = REF.matchEntire(ref) ?: return null
        val (name, first, last) = match.destructured
        val source = sources().firstOrNull { it.name == name } ?: return null
        val chunks = index.chunksOf(source.id)
        val from = first.toInt() - 1
        val to = (last.ifEmpty { first }).toInt() - 1
        val picked = chunks.filter { it.index in from..to }.ifEmpty { return null }
        return RetrievedChunk(source.id, source.name, from, mergeTexts(picked.map { it.text }), 0f, false, source.metadata, to, picked.first().section)
    }

    /**
     * Up to [limit] passages relevant to [query], best first; fewer (or none) when nothing is
     * relevant enough. [minSimilarity] is the cosine floor for semantic matches: raise it for
     * stricter retrieval, lower it to retrieve more loosely related passages.
     */
    suspend fun retrieve(query: String, limit: Int = 3, minSimilarity: Float = MIN_COSINE, neighbors: Boolean = false): List<RetrievedChunk> {
        if (query.isBlank() || limit <= 0) return emptyList()
        // Small talk ("hi", "thanks", "ok") has nothing to look up; retrieving for it only adds
        // unrelated passages (and the model then talks about them).
        if (terms(query).isEmpty()) return emptyList()
        val chunks = index.all()
        if (chunks.isEmpty()) return emptyList()
        val sources = sources().associateBy { it.id }
        fun key(c: IndexedChunk) = "${c.sourceId}\u0000${c.index}"
        val byKey = chunks.associateBy(::key)

        // 1. Semantic ranking.
        val model = embeddingModel()
        val embedded = if (model == null) emptyList() else chunks.filter { it.modelId == model && it.vector != null }
        val cosines = HashMap<String, Float>()
        var semanticRan = false
        if (embedded.isNotEmpty()) {
            val queryVector = runCatching { embeddings!!.embed(listOf(QueryStyle.of(model!!).query(query)), model).vectors.single() }
                .onFailure { if (it is CancellationException) throw it }
                .getOrNull()
            if (queryVector != null && queryVector.size == embedded.first().vector!!.size) {
                semanticRan = true
                embedded.forEach { cosines[key(it)] = cosine(queryVector, it.vector!!) }
            }
        }
        // Relative cut as well as the floor: passages far weaker than the best match are noise.
        val bestCosine = cosines.values.maxOrNull() ?: 0f
        // Each embedding model scores on its own scale (EmbeddingGemma and Nomic score relevant passages lower than
        // BGE), so the floor is the model's own, moved by how far the app's setting is from the default.
        val modelFloor = (model?.let { QueryStyle.of(it).minCosine } ?: MIN_COSINE) + (minSimilarity - MIN_COSINE)
        val floor = maxOf(modelFloor, bestCosine - RELATIVE_COSINE_GAP)
        val semantic = cosines.entries.filter { it.value >= floor }.sortedByDescending { it.value }.take(CANDIDATES).map { it.key }

        // 2. Keyword ranking. Keyword-only hits must cover enough of the question to count.
        val keywordScores = keywords.rank(query, index.bySource()) { c -> listOfNotNull(sources[c.sourceId]?.name, c.section).joinToString(" ") }
        val keywordByChunk = keywordScores.associate { (c, s) -> c to s }
        val keyword = keywordScores.filter { (_, s) -> s.coverage >= (if (semanticRan) 0.5f else 0.34f) }
            .take(CANDIDATES).map { key(it.first) }
        val topBm25 = keywordScores.firstOrNull()?.second?.score ?: 1f

        // 3. Reciprocal rank fusion.
        val fused = HashMap<String, Float>()
        semantic.forEachIndexed { rank, k -> fused[k] = (fused[k] ?: 0f) + 1f / (RRF_K + rank + 1) }
        keyword.forEachIndexed { rank, k -> fused[k] = (fused[k] ?: 0f) + 1f / (RRF_K + rank + 1) }
        val fusedOrder = fused.entries.sortedByDescending { it.value }.map { it.key }
        // 4. Re-score the top candidates. Rank fusion only sees positions, so a passage that is a near-tie on
        // meaning but answers every word of the question can sit 4th and be cut. Blend what each signal says:
        // meaning (cosine), how much of the question the passage covers, and whether the question's words appear
        // next to each other in it ("safe code" in "the safe code is..."), which separates the passage that
        // answers from one that merely mentions the same words.
        // A question that names a document ("termination notice in Contract B") favours that document's passages.
        val nameBonus = Targets.nameBonus(query, sources.values)
        val head = fusedOrder.take(RERANK_DEPTH)
        val reranked = if (head.size < 2) head else {
            val queryTerms = terms(query)
            val pairs = queryTerms.zipWithNext().toSet()
            fun phrase(c: IndexedChunk): Float {
                if (pairs.isEmpty()) return 0f
                val seen = terms(c.text).zipWithNext().toHashSet()
                return pairs.count { it in seen }.toFloat() / pairs.size
            }
            val span = (bestCosine - floor).coerceAtLeast(0.01f)
            fun blended(k: String): Float {
                val c = byKey.getValue(k)
                val words = keywordByChunk[c]?.coverage ?: 0f
                val named = nameBonus[c.sourceId] ?: 0f
                return named + if (semanticRan) {
                    val meaning = (((cosines[k] ?: floor) - floor) / span).coerceIn(0f, 1f)
                    0.55f * meaning + 0.25f * words + 0.20f * phrase(c)
                } else {
                    val bm25 = (keywordByChunk[c]?.score ?: 0f) / topBm25
                    0.50f * bm25 + 0.25f * words + 0.25f * phrase(c)
                }
            }
            head.sortedByDescending(::blended)
        }
        var ranked = (reranked + fusedOrder.drop(RERANK_DEPTH)).map { byKey.getValue(it) }

        // 5. Exact matches. Ranking is approximate; these are literal. A quoted phrase, an identifier or figure
        // ("INV-2043", "4400") and a document named with its file name are looked up across every passage, so a
        // passage cannot be missed because it fell outside the top candidates.
        val phrases = Targets.quotedPhrases(query)
        val literals = Targets.identifiers(query)
        if (phrases.isNotEmpty() || literals.isNotEmpty()) {
            val spaced = HashMap<IndexedChunk, String>()
            fun text(c: IndexedChunk) = spaced.getOrPut(c) { " " + Targets.normalize(c.text) + " " }
            // Candidates come from the keyword postings; only those are checked on their real text.
            suspend fun candidates(wanted: List<String>) =
                keywords.containing(wanted.flatMap { terms(it) }).filter { c -> wanted.all { text(c).contains(" $it ") } }
            if (phrases.isNotEmpty()) {
                val exact = candidates(phrases)
                // Only when something matches: a phrase the documents do not contain must not hide everything else.
                if (exact.isNotEmpty()) ranked = (ranked.filter { it in exact } + exact).distinct()
            }
            if (literals.isNotEmpty()) {
                val exact = candidates(literals)
                if (exact.isNotEmpty()) ranked = (exact.sortedBy { c -> ranked.indexOf(c).let { if (it < 0) Int.MAX_VALUE else it } } + ranked).distinct()
            }
        }
        val onlyIn = Targets.explicitDocuments(query, sources.values)
        if (onlyIn.isNotEmpty()) {
            val inside = ranked.filter { it.sourceId in onlyIn }
            val extra = if (inside.size >= limit) emptyList() else {
                // Best keyword matches inside the named document that ranking left out, else its opening passages.
                val matched = keywordScores.map { it.first }.filter { it.sourceId in onlyIn && it !in inside }
                (matched.ifEmpty { chunks.filter { it.sourceId in onlyIn && it !in inside }.sortedBy { it.index } }).take(limit - inside.size)
            }
            // The user asked about this document: nothing else is searched.
            if (inside.isNotEmpty() || extra.isNotEmpty()) ranked = inside + extra
        }

        // Diversity: at most MAX_PER_SOURCE chunks per document, unless only one document matched.
        val manySources = ranked.map { it.sourceId }.distinct().size > 1
        val perSource = HashMap<String, Int>()
        val seenParents = HashSet<String>()
        val seenText = HashSet<String>()
        val picked = ranked.filter { c ->
            // Copies of one text (a document saved twice, an export next to its original) count once.
            if (!seenText.add(c.text.lowercase().replace(Regex("\\s+"), " ").trim())) return@filter false
            // Children of one parent share a passage: a second hit adds nothing new.
            if (c.parent != null && !seenParents.add("${c.sourceId}\u0000${c.parent}")) return@filter false
            val n = perSource.getOrDefault(c.sourceId, 0)
            (!manySources || n < MAX_PER_SOURCE).also { if (it) perSource[c.sourceId] = n + 1 }
        }.take(limit + if (rerankModel() != null) RERANK_EXTRA else 0).let { top ->
            if (!neighbors) top
            // Neighbour expansion: add the chunk before and after each hit, so the model sees the
            // sentences around a match (a table's header, the start of a list, the end of a story).
            // With parents, the neighbours are the chunks just outside the parent: the adjacent sections.
            else top + top.flatMap { c ->
                val family = if (c.parent == null) listOf(c) else chunks.filter { it.sourceId == c.sourceId && it.parent == c.parent }
                listOf(family.minOf { it.index } - 1, family.maxOf { it.index } + 1).mapNotNull { byKey["${c.sourceId}\u0000$it"] }
            }.filter { n -> top.none { it === n } }.distinct()
        }.let { hits ->
            // Parent-child: a matching child brings its whole parent (all its sibling chunks), so
            // the model reads the full section while matching stayed precise.
            val withParents = hits.flatMap { c ->
                if (c.parent == null) listOf(c)
                else chunks.filter { it.sourceId == c.sourceId && it.parent == c.parent }
            }
            withParents.distinct()
        }

        // Merge neighbouring chunks of one document into a single passage, keeping rank order.
        val scoreOf = { c: IndexedChunk ->
            cosines[key(c)]?.takeIf { key(c) in semantic } ?: (keywordByChunk[c]?.score?.div(topBm25) ?: 0f)
        }
        val groups = mutableListOf<MutableList<IndexedChunk>>()
        for (c in picked) {
            val group = groups.firstOrNull { g -> g.first().sourceId == c.sourceId && g.any { kotlin.math.abs(it.index - c.index) == 1 } }
            if (group != null) group += c else groups += mutableListOf(c)
        }
        val passages = groups.map { g ->
            val ordered = g.sortedBy { it.index }
            val first = ordered.first()
            val source = sources[first.sourceId]
            RetrievedChunk(
                sourceId = first.sourceId,
                sourceName = source?.name ?: first.sourceId,
                index = first.index,
                text = mergeTexts(ordered.map { it.text }),
                score = g.maxOf(scoreOf),
                byEmbedding = g.any { key(it) in semantic },
                metadata = source?.metadata.orEmpty(),
                lastIndex = ordered.last().index,
                section = first.section,
            )
        }
        return rerankPassages(query, passages, limit)
    }

    /**
     * [retrieve] for a question that asks about several things at once ("what is the leave policy and the notice
     * period", "compare the Pro and Basic plans"). One search for the whole question favours whichever part has the
     * most words, so the other part's passage is often missed. This also searches each part on its own and merges the
     * results, whole-question hits first, taking turns between the lists, with up to [EXTRA_FOR_PARTS] more passages.
     * A question with one part is exactly [retrieve].
     */
    suspend fun retrieveAll(query: String, limit: Int = 3, minSimilarity: Float = MIN_COSINE, neighbors: Boolean = false): List<RetrievedChunk> {
        val whole = retrieve(query, limit, minSimilarity, neighbors)
        val parts = subQuestions(query)
        if (parts.size < 2) return whole
        val lists = listOf(whole) + parts.map { retrieve(it, limit, minSimilarity, neighbors) }
        val seen = HashSet<String>()
        val merged = ArrayList<RetrievedChunk>()
        val cap = limit + EXTRA_FOR_PARTS
        var round = 0
        while (merged.size < cap && lists.any { round < it.size }) {
            for (list in lists) {
                val c = list.getOrNull(round) ?: continue
                // A passage already chosen (the same text, or an overlapping span of the same document) counts once.
                val overlaps = merged.any { it.sourceId == c.sourceId && c.index <= it.lastIndex && it.index <= c.lastIndex }
                if (!overlaps && seen.add("${c.sourceId}\u0000${c.index}") && merged.size < cap) merged += c
            }
            round++
        }
        return merged
    }

    /**
     * The parts of a compound question, or an empty list when it has one part. Only long questions are split
     * (short ones are one idea), at most three parts, and a part must keep two content words to stand alone.
     */
    internal fun subQuestions(query: String): List<String> {
        if (terms(query).size < 5) return emptyList()
        val parts = query.split(SPLIT_PARTS).map { it.trim() }.filter { terms(it).size >= 2 }
        return if (parts.size in 2..3) parts else emptyList()
    }

    /**
     * Cross-encoder pass. Search found the candidates cheaply; the reranking model now reads the question together
     * with each passage and scores whether the passage answers it. The passages are re-ordered by that score, the
     * ones it judges clearly irrelevant are dropped (so a question the documents cannot answer returns nothing
     * instead of the least-bad passages), and [limit] are kept. If reranking is off, unavailable, or fails, the
     * order search chose stays: reranking improves answers but must never break them.
     */
    private suspend fun rerankPassages(query: String, passages: List<RetrievedChunk>, limit: Int): List<RetrievedChunk> {
        val service = reranker
        val model = rerankModel()
        if (service == null || model == null || passages.isEmpty()) return passages.take(limit)
        val scores = try {
            service.rerank(query, passages.map { it.text }, model)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return passages.take(limit)
        }
        return passages.indices.sortedByDescending { scores[it] }
            .filter { probability(scores[it]) >= RERANK_FLOOR }
            .take(limit)
            .map { passages[it].copy(score = probability(scores[it]), byReranker = true) }
    }

    private fun probability(logit: Float): Float = (1.0 / (1.0 + kotlin.math.exp(-logit.toDouble()))).toFloat()

    private suspend fun embed(sourceName: String, chunks: List<IndexedChunk>): Pair<List<FloatArray>?, String?> {
        val service = embeddings ?: return null to null
        val model = embeddingModel() ?: return null to null
        if (chunks.isEmpty()) return null to model
        val style = QueryStyle.of(model)
        val inputs = chunks.map { style.document(listOfNotNull(sourceName, it.section).joinToString(" › "), it.text) }
        return try {
            inputs.chunked(EMBED_BATCH).flatMap { service.embed(it, model).vectors } to model
        } catch (e: CancellationException) {
            throw e
        } catch (e: Tune2AIException) {
            null to null // stored without vectors; keyword search still finds it, reindex() can embed later
        }
    }

    private val keywords = KeywordIndex()

    private fun IndexedChunk.withVector(vector: FloatArray?, modelId: String?) = IndexedChunk(sourceId, index, text, vector, modelId, section, parent)

    companion object {
        const val SOURCES = "rag.sources"
        const val TEXTS = "rag.texts"
        const val CHUNKING_KEY = "chunking"
        private const val MAX_STORED_TEXT = 400_000 // under Android's 2 MB SQLite row limit even at 3 bytes a character
        private const val EMBED_BATCH = 16
        private const val CANDIDATES = 20
        private const val RRF_K = 60f
        private const val MAX_PER_SOURCE = 2
        private val REF = Regex("^(.*)#(\\d+)(?:-(\\d+))?$")

        /**
         * ponytail: one default floor, tuned for bge-small (unrelated text scores about 0.3–0.5).
         * Apps can change it per request through `KnowledgeApi.minSimilarity`.
         */
        const val MIN_COSINE = 0.55f

        /** Semantic hits more than this below the best match are left out. */
        private const val RELATIVE_COSINE_GAP = 0.12f
        private const val RERANK_DEPTH = 10

        /** Extra candidates handed to the reranker beyond what is returned, so it can promote a passage search ranked low. */
        private const val RERANK_EXTRA = 4
        private const val EXTRA_FOR_PARTS = 2
        private val SPLIT_PARTS = Regex("\\s+(?:and also|as well as|and|plus|versus|vs\\.?|compared (?:to|with))\\s+|[;?]\\s*|,\\s+", RegexOption.IGNORE_CASE)

        /** Passages the reranking model puts below this probability are left out (about -4.6 as a raw score). */
        private const val RERANK_FLOOR = 0.01f

        private val STOP_WORDS = setOf(
            "a", "about", "an", "and", "any", "are", "as", "at", "be", "by", "can", "could", "did", "do", "does", "for",
            "from", "had", "has", "have", "how", "i", "if", "in", "is", "it", "its", "me", "my", "of", "on", "or", "our",
            "please", "should", "so", "tell", "than", "that", "the", "their", "them", "then", "there", "these", "this",
            "to", "was", "we", "were", "what", "when", "where", "which", "who", "why", "will", "with", "would", "you", "your",
            // pronouns and request verbs: they say how to ask, not what to look for ("what is his role", "what do you know about X")
            "he", "she", "him", "his", "her", "hers", "they", "us", "know", "knows", "give", "show", "list", "find", "get", "say",
            "says", "explain", "describe", "much", "many", "some",
            // small talk: nothing to look up
            "hi", "hello", "hey", "hii", "thanks", "thank", "ok", "okay", "bye", "yes", "no", "yeah", "sure", "cool", "great",
            "nice", "good", "morning", "evening", "night", "afternoon", "welcome", "lol", "hmm", "ya", "yep", "nope",
        )

        internal fun terms(text: String): List<String> =
            Regex("[\\p{L}\\p{N}]+").findAll(text.lowercase()).map { it.value }.filter { (it.length > 1 || it[0].isDigit()) && it !in STOP_WORDS }.map(::stem).toList()

        /**
         * Light English suffix folding so "messages" finds "message" and "called" finds "call".
         * ponytail: a few rules, not a full stemmer (Porter/Snowball); swap one in if recall needs it.
         */
        internal fun stem(word: String): String {
            if (word.length <= 3 || word.any { it.isDigit() }) return word
            val w = when {
                word.endsWith("ies") && word.length > 4 -> word.dropLast(3) + "y"
                word.endsWith("sses") || word.endsWith("ches") || word.endsWith("shes") || word.endsWith("xes") -> word.dropLast(2)
                word.endsWith("ing") && word.length > 5 -> word.dropLast(3)
                word.endsWith("ed") && word.length > 4 -> word.dropLast(2)
                word.endsWith("s") && !word.endsWith("ss") && !word.endsWith("us") -> word.dropLast(1)
                else -> word
            }
            // Fold a final "e" so message / messages / messaged meet at "messag".
            return if (w.length > 4 && w.endsWith("e")) w.dropLast(1) else w
        }

        /** Joins consecutive chunks, dropping the overlap the [Chunker] repeated between them. */
        internal fun mergeTexts(texts: List<String>): String = texts.reduce { acc, next ->
            val max = minOf(acc.length, next.length, 600)
            val overlap = (max downTo 20).firstOrNull { n -> acc.endsWith(next.substring(0, n)) } ?: 0
            if (overlap > 0) acc + next.substring(overlap) else "$acc\n\n$next"
        }
    }
}

/**
 * What a question asks for literally, as opposed to by meaning: a quoted phrase, an identifier or figure, a document
 * named in the question. Ranking is approximate; these are looked up exactly.
 */
internal object Targets {
    private val QUOTED = Regex("\"([^\"]{3,})\"|\u201c([^\u201d]{3,})\u201d")
    private val BEFORE = setOf("in", "from", "within", "inside", "of", "per", "on", "under", "at")
    private val AFTER = setOf("say", "says", "state", "states", "mention", "mentions", "contain", "contains", "cover", "covers", "list", "lists", "show", "shows", "define", "defines", "specify", "specifies")
    private const val NAMED_BONUS = 0.6f

    /** Lower-case words and numbers separated by single spaces: "INV-2043, 4,400" -> "inv 2043 4 400". */
    fun normalize(text: String): String =
        buildString {
            var gap = true
            for (ch in text.lowercase()) {
                if (ch.isLetterOrDigit()) { append(ch); gap = false } else if (!gap) { append(' '); gap = true }
            }
        }.trim()

    fun quotedPhrases(query: String): List<String> =
        QUOTED.findAll(query).map { normalize(it.groupValues[1].ifEmpty { it.groupValues[2] }) }.filter { it.isNotEmpty() }.toList()

    /** Words of the question that contain a digit (invoice numbers, amounts, years): they must appear literally. */
    fun identifiers(query: String): List<String> =
        normalize(query).split(' ').filter { it.length >= 3 && it.any(Char::isDigit) }.distinct()

    private class Named(val id: String, val restricted: Boolean)

    private fun named(query: String, sources: Collection<KnowledgeSource>): List<Named> {
        val q = " " + normalize(query.replace(Regex("\\.(?=\\w)"), ".")) + " "
        return sources.mapNotNull { src ->
            val base = normalize(src.name.substringBeforeLast('.', src.name))
            if (base.length < 3) return@mapNotNull null
            val at = q.indexOf(" $base ")
            if (at < 0) return@mapNotNull null
            val before = q.substring(0, at).trim().split(' ').filter { it.isNotEmpty() }.lastOrNull()
            val after = q.substring(at + base.length + 1).trim().split(' ').firstOrNull()
            val extension = src.name.substringAfterLast('.', "").lowercase()
            val withExtension = extension.length in 2..5 && q.contains(" $base $extension ")
            Named(src.id, withExtension || before in BEFORE || after in AFTER)
        }
    }

    /** Documents named in the question: their passages get a bonus. */
    fun nameBonus(query: String, sources: Collection<KnowledgeSource>): Map<String, Float> =
        named(query, sources).associate { it.id to NAMED_BONUS }

    /** Documents the question is clearly restricted to ("... in Contract B", "what does Contract A say ..."). */
    fun explicitDocuments(query: String, sources: Collection<KnowledgeSource>): Set<String> =
        named(query, sources).filter { it.restricted }.map { it.id }.toSet()
}

/**
 * How an embedding model expects queries and documents to be phrased. Retrieval models are
 * trained with these prefixes, and leaving them out costs accuracy.
 * ponytail: matched on the model id; move into ModelDescriptor metadata if apps bring other models.
 */
internal class QueryStyle(
    private val queryFormat: (String) -> String,
    private val documentFormat: (String, String) -> String,
    /** Lowest cosine this model gives a relevant passage at the default setting. */
    val minCosine: Float = RagEngine.MIN_COSINE,
) {
    fun query(text: String) = queryFormat(text)
    fun document(title: String, text: String) = documentFormat(title, text)

    companion object {
        fun of(modelId: String): QueryStyle {
            val id = modelId.lowercase()
            return when {
                // EmbeddingGemma: prompts from its model card (retrieval task).
                "embeddinggemma" in id || "gemma-embed" in id -> QueryStyle(
                    { "task: search result | query: $it" },
                    { title, text -> "title: ${title.ifBlank { "none" }} | text: $text" },
                    minCosine = 0.40f,
                )
                "bge" in id && "-zh" !in id && "m3" !in id -> QueryStyle({ "Represent this sentence for searching relevant passages: $it" }, { t, x -> "$t\n$x" })
                "nomic" in id -> QueryStyle({ "search_query: $it" }, { t, x -> "search_document: $t\n$x" }, minCosine = 0.45f)
                "e5" in id -> QueryStyle({ "query: $it" }, { t, x -> "passage: $t\n$x" }, minCosine = 0.75f)
                else -> QueryStyle({ it }, { t, x -> "$t\n$x" })
            }
        }
    }
}

/**
 * Feeds retrieved passages to the Context Manager (T2AI-024.4), the only path from RAG to a model.
 * Passages are numbered so the model can cite them ([1], [2]); [limit], [minSimilarity], and
 * [enabled] are read on every request, so the app can change them at any time.
 */
class RagContextSource(
    private val engine: RagEngine,
    private val limit: () -> Int = { 3 },
    private val minSimilarity: () -> Float = { RagEngine.MIN_COSINE },
    private val neighbors: () -> Boolean = { false },
    private val documentsOnly: () -> Boolean = { false },
    private val detail: () -> AnswerDetail = { AnswerDetail.BALANCED },
    private val fillWindow: () -> Boolean = { false },
    private val enabled: () -> Boolean = { true }, // last, so a trailing lambda still means "enabled"
) : ContextSource {
    override val name = "rag"

    override suspend fun fetch(query: String, model: ModelDescriptor): List<ContextItem> {
        if (!enabled()) return emptyList()
        if (isOverview(query)) return listOf(ContextItem(OVERVIEW, "The user asked what is in their documents.", overviewReply()))
        // Knowledge is an enhancement: if retrieval fails, the request goes ahead without it.
        val hits = try {
            engine.retrieveAll(withPeriod(query), passageCount(model), minSimilarity(), neighbors())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            emptyList()
        }
        // Documents-only: when nothing matches a real question, say so to the model. Staying silent lets it answer
        // from general knowledge, which for a question about the user's own documents is a confident invention.
        if (hits.isEmpty() && documentsOnly() && RagEngine.terms(query).isNotEmpty()) {
            return listOf(ContextItem(NO_MATCH, "No passage in the user's documents matches this question.", NOT_FOUND_REPLY))
        }
        return hits.mapIndexed { i, c ->
            val where = listOfNotNull(c.sourceName, c.section).joinToString(" › ")
            ContextItem(c.ref, "[${i + 1}] $where\n${c.text}")
        }
    }

    /** What is indexed, as a finished answer: file names and counts, no model involved. */
    private suspend fun overviewReply(): String {
        val sources = try { engine.sources() } catch (e: CancellationException) { throw e } catch (e: Exception) { emptyList() }
        if (sources.isEmpty()) {
            return "**Answer:** Nothing is indexed yet. Open Local intelligence and add a folder or a file, or connect Messages."
        }
        val phone = sources.filter { it.id.startsWith("conn:") }
        val files = sources.filterNot { it.id.startsWith("conn:") }.sortedByDescending { it.addedAtMillis }
        return buildString {
            append("**Answer:** ${sources.size} items are indexed.\n")
            if (files.isNotEmpty()) {
                append("\n**Documents (${files.size}):**\n")
                files.take(OVERVIEW_FILES).forEach { append("- ${it.name}\n") }
                if (files.size > OVERVIEW_FILES) append("- and ${files.size - OVERVIEW_FILES} more\n")
            }
            if (phone.isNotEmpty()) append("\n**From your phone:** ${phone.size} items (messages, calendar, contacts and similar).\n")
            append("\nAsk about one directly, for example \"summarise ${files.firstOrNull()?.name ?: "a document"}\".")
        }
    }

    /**
     * "How much did I spend last month" names no month, so nothing in it matches the monthly bank summaries
     * ("Total spent in November 2026"). Add the month names the question's period covers, and the summary's own
     * wording for spending or income, so those documents rank above unrelated ones that merely mention money.
     */
    private fun withPeriod(query: String): String {
        val q = query.lowercase()
        val zone = java.time.ZoneId.systemDefault()
        val window = com.tune2ai.sdk.services.ingest.TimeWindows.parse(q, System.currentTimeMillis(), zone)
        val extra = ArrayList<String>()
        if (window != null) {
            var month = java.time.Instant.ofEpochMilli(window.fromMillis).atZone(zone).toLocalDate().withDayOfMonth(1)
            val end = java.time.Instant.ofEpochMilli(window.toMillis - 1).atZone(zone).toLocalDate()
            while (!month.isAfter(end) && extra.size < 3) {
                extra += "${month.month.getDisplayName(java.time.format.TextStyle.FULL, java.util.Locale.ENGLISH)} ${month.year}"
                month = month.plusMonths(1)
            }
        }
        if (SPEND_WORDS.containsMatchIn(q)) extra += "Total spent"
        if (INCOME_WORDS.containsMatchIn(q)) extra += "Total received"
        return if (extra.isEmpty()) query else query + " " + extra.joinToString(" ")
    }

    /**
     * How many passages to look for. The setting is a floor; with [fillWindow] the count grows with the model's window
     * (one passage per [WINDOW_TOKENS_PER_PASSAGE] tokens, at most [MAX_PASSAGES]), because a passage is about 300
     * tokens and five of them leave most of a 16K window empty. Only passages that pass the relevance gates are
     * returned, so a narrow question still gets a few; the Context Manager then keeps as many as fit the window.
     */
    private fun passageCount(model: ModelDescriptor): Int {
        val base = limit() + if (detail() == AnswerDetail.DETAILED) 2 else 0
        if (!fillWindow()) return base
        return (model.contextLength / WINDOW_TOKENS_PER_PASSAGE).coerceIn(base, maxOf(base, MAX_PASSAGES))
    }

    override fun render(items: List<ContextItem>): String {
        if (items.singleOrNull()?.ref == NO_MATCH) {
            return items.single().text + " Reply with one line: \"**Answer:** I could not find this in your documents.\" and, in one short sentence, what would help " +
                "(a document, a name, a date). Write nothing else: no Details, no bullets, no table, no guess, no general knowledge."
        }
        val source = if (documentsOnly()) {
            "Answer only from these passages: quote the exact figure, name, or date they give and cite the passage like [1]. " +
                "If they do not contain the answer, say you could not find it in the user's documents; do not use outside knowledge. " +
                "Copy figures, names and dates exactly as written; never add up, estimate, convert or round them yourself, " +
                "and never write a name, number or date that is not in the passages (a total is shown only if a passage states it)."
        } else {
            "Use them when they answer the question and cite each one you use like [1]. If they do not contain the answer, " +
                "say so instead of guessing."
        }
        val depth = when (detail()) {
            AnswerDetail.BRIEF -> "Write only the Answer line, in a sentence or two."
            AnswerDetail.BALANCED -> "Give the answer first, then the key supporting details."
            AnswerDetail.DETAILED -> "Give a complete answer: the answer first, then every relevant point the passages contain " +
                "(exact figures, names, dates, steps, conditions and exceptions), and say which document each comes from. " +
                "Combine passages that cover different parts of the question. Never add a fact that is not in the passages."
        }
        val rule = "$source $depth $LAYOUT"
        return "Passages from the user's own documents, most relevant first. $rule\n\n" + items.joinToString("\n\n") { it.text }
    }

    private companion object {
        const val NO_MATCH = "none"
        const val OVERVIEW = "overview"
        private const val OVERVIEW_FILES = 15
        const val NOT_FOUND_REPLY = "**Answer:** I could not find this in your documents. Try naming the document, a person, a date, or an exact word from it."
        // ponytail: wording match. A question like "what do you know about my docs" has no content words to search for;
        // anything that asks for a specific fact is excluded. Upgrade: a small classifier.
        private val OVERVIEW_Q = Regex("^(what|which|list|show|tell|give)\\b[^?]*\\b(my|your|the)\\s+(docs?|documents?|files?|notes|knowledge|data)\\b[^?]*\\??$")
        private val SPECIFIC = Regex("\\d|\\b(total|amount|balance|spen[dt]|cost|price|date|when|who|how|salary|number|phone|name|summari[sz]e)\\b")
        fun isOverview(query: String): Boolean {
            val q = query.trim().lowercase()
            return q.split(Regex("\\s+")).size <= 10 && OVERVIEW_Q.matches(q) && !SPECIFIC.containsMatchIn(q)
        }
        private val SPEND_WORDS = Regex("\\b(spen[dt]\\w*|expens\\w*|debited|paid|payments?)\\b")
        private val INCOME_WORDS = Regex("\\b(earn\\w*|received|credited|income|salary)\\b")
        const val WINDOW_TOKENS_PER_PASSAGE = 600 // a passage plus its label is ~330 tokens; half the window goes to passages
        const val MAX_PASSAGES = 16

        /** The reply layout the Studio shows: one bold answer line, bullet details, and a Sources list the app adds. */
        const val LAYOUT = "Format the reply in Markdown: first one line starting with \"**Answer:**\" that states the answer directly; " +
            "then, if there is more to say, a \"**Details**\" line followed by short bullet points, one fact per bullet, exact figures " +
            "and names in bold, each ending with the number of the passage it came from, like [1]. Cite only passage numbers that exist above; " +
            "never invent a citation. Use a table only when the user asks to compare or tabulate. " +
            "These are formatting instructions for you: never mention or repeat them in the reply, and do not write a Sources section."
    }
}

package com.tune2ai.sdk.services.rerank

import com.tune2ai.sdk.api.RequestOptions
import com.tune2ai.sdk.api.Task
import com.tune2ai.sdk.api.Tune2AIException
import com.tune2ai.sdk.core.Router
import com.tune2ai.sdk.services.model.ModelManager

/**
 * Scores how well passages answer a question with a registered [Task.RERANK] model (a cross-encoder).
 *
 * An embedding model compares a question and a passage as two separate vectors, which is fast but approximate.
 * A reranker reads the question and the passage together, so it sees whether the passage actually answers it
 * ("the notice period is 60 days" vs "notice must be given in writing"). It is too slow to run over every
 * passage, so it re-orders the few best candidates that search already found. The model is chosen by the
 * [Router] and held through the [ModelManager], like any other request.
 */
class RerankService(private val models: ModelManager, private val router: Router) {

    /** True if a model that can rerank is registered and available. */
    fun isAvailable(): Boolean = models.candidates(Task.RERANK).isNotEmpty()

    /** Id of the model [rerank] would use: [preferred] when it is registered and available, else the router's choice. */
    @JvmOverloads
    fun modelId(preferred: String? = null): String? =
        preferred?.let { p -> runCatching { router.route(Task.RERANK, RequestOptions(model = p)).model.id }.getOrNull() }
            ?: runCatching { router.route(Task.RERANK, RequestOptions()).model.id }.getOrNull()

    /**
     * One relevance score per passage, in the order given; higher means a better answer. Scores are raw model
     * outputs (logits for most rerankers), comparable between passages for the same question, not between questions.
     *
     * @throws Tune2AIException.NoCompatibleRoute if no reranking model is available.
     * @throws Tune2AIException.BackendFailure if the backend returns the wrong number of scores.
     */
    suspend fun rerank(query: String, passages: List<String>, modelId: String? = null): List<Float> {
        if (passages.isEmpty()) return emptyList()
        val route = router.route(Task.RERANK, RequestOptions(model = modelId))
        val scores = models.acquire(route.model, route.backend).use { lease -> route.backend.rerank(lease.model, query, passages) }
        if (scores.size != passages.size) {
            throw Tune2AIException.BackendFailure("Reranking returned ${scores.size} scores for ${passages.size} passages")
        }
        return scores
    }
}

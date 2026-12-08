package com.tune2ai.sdk

import android.content.Context
import com.tune2ai.sdk.api.AgentApi
import com.tune2ai.sdk.api.AnswerDetail
import com.tune2ai.sdk.api.ChatMessage
import com.tune2ai.sdk.api.ContextCase
import com.tune2ai.sdk.api.ContextCaseResult
import com.tune2ai.sdk.api.ContextPreview
import com.tune2ai.sdk.api.ContextReport
import com.tune2ai.sdk.api.ModelDescriptor
import com.tune2ai.sdk.api.RequestOptions
import com.tune2ai.sdk.api.Task
import com.tune2ai.sdk.api.BackendInfo
import com.tune2ai.sdk.api.ChatApi
import com.tune2ai.sdk.api.KnowledgeApi
import com.tune2ai.sdk.api.PrivacyApi
import com.tune2ai.sdk.api.ModelsApi
import com.tune2ai.sdk.api.ResourceLimits
import com.tune2ai.sdk.api.ResourceSnapshot
import com.tune2ai.sdk.api.Tool
import com.tune2ai.sdk.api.Tune2AIException
import com.tune2ai.sdk.core.Platform
import com.tune2ai.sdk.core.RequestController
import com.tune2ai.sdk.core.Router
import com.tune2ai.sdk.core.agent.AgentEngine
import com.tune2ai.sdk.core.tools.ToolCallingEngine
import com.tune2ai.sdk.inference.BackendRegistry
import com.tune2ai.sdk.inference.InferenceBackend
import com.tune2ai.sdk.platform.android.AndroidPlatform
import com.tune2ai.sdk.services.context.ContextManager
import com.tune2ai.sdk.services.context.ContextSource
import com.tune2ai.sdk.services.context.estimateTokens
import com.tune2ai.sdk.services.embedding.EmbeddingService
import com.tune2ai.sdk.services.rerank.RerankService
import com.tune2ai.sdk.services.guard.PrivacyGuard
import com.tune2ai.sdk.services.model.ModelManager
import com.tune2ai.sdk.services.prompt.PromptManager
import com.tune2ai.sdk.services.prompt.PromptTemplate
import com.tune2ai.sdk.services.rag.RagContextSource
import com.tune2ai.sdk.services.rag.RagEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The SDK entry point (FR-SDK-1). Build one per process and [close] it when done.
 *
 * ```
 * val ai = Tune2AI.Builder(context).addBackend(LlamaBackend()).build()
 * ai.chat.send("Hello").collect { event -> … }
 * ```
 */
class Tune2AI private constructor(
    private val platform: Platform,
    private val backends: BackendRegistry,
    limits: ResourceLimits,
    private val prompts: PromptManager,
    defaultTemplate: String?,
    tools: List<Tool>,
    contextSources: List<ContextSource>,
    contextInLatestMessage: Boolean,
    contextBudgetTokens: Int?,
) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val manager = ModelManager(backends.all, platform.storage, platform.resources, limits, scope)
    private val ready = scope.async { manager.restore() }
    private val router = Router(manager)
    private val rag = RagEngine(platform.storage, EmbeddingService(manager, router), reranker = RerankService(manager, router))

    /** Guardrails for personal data: redaction and keeping personal context off remote models. */
    val privacy = PrivacyApi(PrivacyGuard())

    /** On-device knowledge (RAG): add documents; requests then include the relevant parts. */
    val knowledge = KnowledgeApi(rag, ready)

    private val contextManager = ContextManager(
        prompts,
        defaultTemplate,
        sources = contextSources + RagContextSource(rag, { knowledge.passagesPerAnswer }, { knowledge.minSimilarity }, { knowledge.includeNeighbors }, { knowledge.documentsOnly }, { knowledge.answerDetail }, { knowledge.fillContext }, { knowledge.enabled }),
        privacy = privacy,
        contextInLatestMessage = contextInLatestMessage,
        contextBudgetTokens = contextBudgetTokens,
        // The more detail the answer asks for, the more of the window passages may use (a bigger prompt is slower to read).
        contextShare = { when (knowledge.answerDetail) { AnswerDetail.BRIEF -> 0.25f; AnswerDetail.BALANCED -> 0.40f; AnswerDetail.DETAILED -> 0.55f } },
    )
    private val evidence = com.tune2ai.sdk.core.EvidenceLog()
    private val controller = RequestController(manager, router, contextManager, evidence = evidence)

    /**
     * Checks [answer], the reply to chat request [requestId], against what the model was given: every figure, date and
     * bold name that appears nowhere in the passages or the user's messages is listed as unsupported. Null when the
     * request is unknown or too old (the last 16 requests are kept, in memory only).
     */
    fun checkAnswer(requestId: String, answer: String): com.tune2ai.sdk.services.verify.AnswerCheckResult? =
        evidence.get(requestId)?.let { com.tune2ai.sdk.services.verify.AnswerCheck.check(answer, it) }

    val chat = ChatApi(controller, platform.storage, scope, ready)
    val agent = AgentApi(AgentEngine(controller, ToolCallingEngine(tools), redact = { privacy.apply(it).text }), scope, ready)
    val models = ModelsApi(manager, scope, ready)

    /**
     * What a chat request for [question] would give the model, without running the model: the same search, the same
     * fitting to the window. Use it to see why an answer was wrong (was the fact there? was it cut?).
     * [modelId] defaults to the first chat model; [variables] fill the system prompt's placeholders (e.g. "today").
     */
    suspend fun previewContext(question: String, modelId: String? = null, maxTokens: Int = 512, variables: Map<String, String> = emptyMap()): ContextPreview {
        ready.await()
        val model = chatModel(modelId)
        val assembled = contextManager.assemble(
            listOf(ChatMessage.user(question)), model,
            RequestOptions(model = model.id, maxTokens = maxTokens, promptVariables = variables),
        )
        val text = assembled.messages.joinToString("\n\n") { "${it.role.name.lowercase()}: ${it.content}" }
        return ContextPreview(model.id, model.contextLength, estimateTokens(text), assembled.summary, assembled.included, assembled.omitted, text)
    }

    /**
     * Measures, on questions whose answer you know, whether the facts reach the model: found by search, and still
     * there after fitting the window. Run it before and after a change and compare [ContextReport.deliveredRate].
     */
    suspend fun evaluateContext(cases: List<ContextCase>, modelId: String? = null, maxTokens: Int = 512, variables: Map<String, String> = emptyMap()): ContextReport {
        ready.await()
        val model = chatModel(modelId)
        val limit = knowledge.passagesPerAnswer + if (knowledge.answerDetail == AnswerDetail.DETAILED) 2 else 0
        val results = cases.map { case ->
            val found = rag.retrieveAll(case.question, limit, knowledge.minSimilarity, knowledge.includeNeighbors)
            val preview = previewContext(case.question, model.id, maxTokens, variables)
            ContextCaseResult(
                case,
                retrieved = case.foundIn(found.joinToString("\n") { it.text }),
                delivered = case.foundIn(preview.text.substringAfter("\nuser: ", preview.text)),
                tokens = preview.tokens,
                omitted = preview.omitted.count { !it.startsWith("conversation") },
            )
        }
        return ContextReport(model.id, model.contextLength, results)
    }

    /** Blocking [previewContext] for Java callers. Call from a background thread. */
    fun previewContextBlocking(question: String, modelId: String?, maxTokens: Int, variables: Map<String, String>): ContextPreview =
        runBlocking { previewContext(question, modelId, maxTokens, variables) }

    /** Blocking [evaluateContext] for Java callers. Call from a background thread. */
    fun evaluateContextBlocking(cases: List<ContextCase>, modelId: String?, maxTokens: Int, variables: Map<String, String>): ContextReport =
        runBlocking { evaluateContext(cases, modelId, maxTokens, variables) }

    private fun chatModel(id: String?): ModelDescriptor =
        manager.models().firstOrNull { it.id == id && Task.CHAT in it.tasks }
            ?: manager.models().firstOrNull { Task.CHAT in it.tasks }
            ?: throw Tune2AIException.InvalidRequest("No chat model is registered")

    /** Registered backends and whether each can run right now. */
    fun backends(): List<BackendInfo> = backends.describe()

    /**
     * Registers a prompt template while the app runs, for example a user-edited system prompt. A
     * higher version of an existing id becomes that id's default for later requests.
     */
    fun addPromptTemplate(template: PromptTemplate) = prompts.register(template)

    /** Latest device memory, battery, and thermal reading. */
    fun resources(): ResourceSnapshot = platform.resources.snapshot.value

    /** Cancels running requests, unloads models, and releases platform resources. */
    override fun close() {
        scope.cancel()
        runBlocking(Dispatchers.Default) {
            withTimeoutOrNull(CLOSE_TIMEOUT_MILLIS) { manager.models().forEach { manager.unload(it.id) } }
        }
        platform.close()
    }

    class Builder private constructor(private val platform: () -> Platform) {
        constructor(context: Context) : this({ AndroidPlatform(context) })

        private val backends = BackendRegistry()
        private val prompts = PromptManager()
        private var limits = ResourceLimits()
        private var defaultTemplate: String? = null
        private val tools = mutableListOf<Tool>()
        private val contextSources = mutableListOf<ContextSource>()
        private var contextInLatestMessage = false
        private var contextBudgetTokens: Int? = null

        /** Registers a backend; fails fast on a duplicate id or missing capabilities. */
        fun addBackend(backend: InferenceBackend) = apply { backends.register(backend) }

        fun resourceLimits(limits: ResourceLimits) = apply { this.limits = limits }

        /** Offers a host-provided tool to agents (decision D6). Validated when [build] runs. */
        fun addTool(tool: Tool) = apply { tools += tool }

        /**
         * Puts retrieved and app context in the latest user message instead of the system prompt, so
         * the start of the input is identical between turns and llama.cpp reuses its prompt cache:
         * only the new message is processed. Recommended for on-device chat with long conversations.
         */
        fun contextInLatestMessage(enabled: Boolean) = apply { contextInLatestMessage = enabled }

        /**
         * Most tokens of retrieved and app context one request may carry (default: a quarter of the
         * model's input room). Lower means a faster first token on a phone; higher, more context.
         */
        fun contextBudgetTokens(tokens: Int) = apply {
            if (tokens < 64) throw Tune2AIException.InvalidRequest("A context budget below 64 tokens leaves no room for context")
            contextBudgetTokens = tokens
        }

        /**
         * Adds app-provided context (for example live data the app reads at request time). Its items
         * reach the model through the Context Manager, before retrieved knowledge. Names must be unique.
         */
        fun addContextSource(source: ContextSource) = apply {
            if (source.name == "rag" || contextSources.any { it.name == source.name }) {
                throw Tune2AIException.InvalidRequest("A context source named '${source.name}' is already registered")
            }
            contextSources += source
        }

        fun addPromptTemplate(template: PromptTemplate) = apply { prompts.register(template) }

        /** Template used as the system prompt when a request does not name one. */
        fun defaultPromptTemplate(id: String) = apply { defaultTemplate = id }

        fun build(): Tune2AI {
            if (backends.all.isEmpty()) throw Tune2AIException.InvalidRequest("Add at least one inference backend with addBackend(...)")
            defaultTemplate?.let { prompts.get(it) } // fails now if the default template was never registered
            ToolCallingEngine(tools) // fails now on invalid names or schemas
            return Tune2AI(platform(), backends, limits, prompts, defaultTemplate, tools.toList(), contextSources.toList(), contextInLatestMessage, contextBudgetTokens)
        }

        internal companion object {
            fun forTests(platform: Platform) = Builder { platform }
        }
    }

    private companion object {
        const val CLOSE_TIMEOUT_MILLIS = 2_000L
    }
}

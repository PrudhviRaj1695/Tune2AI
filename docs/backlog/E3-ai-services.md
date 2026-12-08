# E3 — AI services

Goal: the Model Manager that owns model state, and the Context Manager with the prompt, memory, and retrieval services it draws on.

### T2AI-020 — Manage model metadata and lifecycle

- **Status:** Done
- **Milestone:** 2 · **Requirements:** FR-SVC-1, FR-PLT-3, NFR-8 · **Depends on:** T2AI-005, T2AI-010

**Story:** As an application developer, I want a Model Manager to register, inspect, load, unload, and select models so that model use is consistent across backends.

**Acceptance criteria**

- Model descriptors (supplied by the app — open decision 2 default) include id, version, format, file location, capabilities, compatible backends, and memory requirement.
- The Model Manager exposes availability and load state as a `StateFlow` and is the only component that calls `load`/`unload` on a backend.
- Availability accounts for resource signals from T2AI-005; a model that does not fit is unavailable with a reason.
- A model cannot be selected when its backend or required capabilities are unavailable.

**Tasks**

- [x] T2AI-020.1 `api/Models.kt`: `ModelDescriptor`, `ModelState` (`Unloaded`, `Loading`, `Loaded`, `Failed(reason)`, `Unavailable(reason)`).
- [x] T2AI-020.2 `services/model/ModelManager.kt`: registry, `candidates(task)`, `acquire(model, backend)` returning a `Lease`, `unload(id)`, `trim()`; load serialized per model with a `Mutex`.
- [x] T2AI-020.3 Subscribe to `ResourceMonitor`; unload idle models on low-memory (`onTrimMemory`) and mark oversized models unavailable.
- [x] T2AI-020.4 Persist descriptors through `Storage` (namespace `models`).
- [x] T2AI-020.5 Tests (JVM, `FakeBackend` + fake monitor): concurrent `ensureLoaded` loads once; low memory unloads; incompatible model never returned as a candidate.

### T2AI-021 — Manage prompt templates

- **Status:** Done
- **Milestone:** 3 · **Requirements:** FR-SVC-2 · **Depends on:** T2AI-001

**Story:** As an application developer, I want reusable prompt templates so that requests apply consistent instructions and formatting.

**Acceptance criteria**

- Templates have stable ids, versions, and declared variables.
- Missing or undeclared variables fail before model invocation with `invalid request`.
- The template id and version used are included in result metadata.

**Tasks**

- [x] T2AI-021.1 `services/prompt/PromptTemplate.kt` with `{{variable}}` substitution (no template engine dependency).
- [x] T2AI-021.2 `services/prompt/PromptManager.kt`: register, get by id + version, render.
- [x] T2AI-021.3 Tests: render, missing variable, undeclared variable, escaping of literal braces; plus a device test, because Android's ICU regex engine rejected a pattern the JVM accepted (it crashed Studio on launch).

### T2AI-022 — Assemble request context

- **Status:** Done
- **Milestone:** 3 · **Requirements:** FR-SVC-3 · **Depends on:** T2AI-020, T2AI-021

**Story:** As an application developer, I want a Context Manager to combine input, templates, conversation, memory, and retrieved content so that the model receives bounded, relevant context.

**Acceptance criteria**

- Sources and their order are configurable: system template → memory → retrieved chunks → conversation history → user input.
- The assembled context never exceeds the selected model's context length minus the reserved output tokens.
- The result reports included source references and what was omitted due to limits.
- The Context Manager is the only path from memory and RAG to a model request.

**Tasks**

- [x] T2AI-022.1 `services/context/ContextSource.kt` interface; memory and RAG plug in later (T2AI-024, T2AI-025).
- [x] T2AI-022.2 `services/context/TokenCounter.kt`: chars/4 estimate with a `ponytail:` note (`estimateTokens` in `ContextManager.kt`); switch to the backend tokenizer if trimming misjudges.
- [x] T2AI-022.3 `services/context/ContextManager.kt`: assemble, trim oldest conversation turns first, report `included`/`omitted` sources (sent as `Progress.sources`).
- [x] T2AI-022.4 Tests: ordering, trimming at the limit, omitted-content report, empty sources.
- [x] T2AI-022.6 `Builder.contextInLatestMessage`: retrieved and app context go into the latest user message (system prompt → history → context + message) so the input prefix is identical between turns and llama.cpp's prompt cache only processes the new message. Default off, so the order in the acceptance criteria above still holds unless an app opts in (`ContextPlacementTest`).
- [x] T2AI-022.5 `Tune2AI.Builder.addContextSource` and `BlockingContextSource` (Java-friendly) for app-provided context, added for Studio's live phone data (latest SMS, calls, calendar, notifications); a failing source leaves the request without its items (`ContextSourceTest`).

### T2AI-023 — Provide embedding and reranking services

- **Status:** Done
- **Milestone:** 7 · **Requirements:** FR-SVC-4 · **Depends on:** T2AI-010, T2AI-020

**Story:** As an application developer, I want text embedding and optional reranking so that stored content can be searched for relevant context.

**Acceptance criteria**

- Embedding requests report model id, dimensions, and input limits.
- Reranking takes candidates and returns a stable ranked result.
- Dimension mismatches or unavailable services return typed errors.

**Tasks**

- [x] T2AI-023.1 Add `embed` to the inference capabilities (optional operation) and implement it in `:sdk-llama`. A model registered only for `Task.EMBEDDING` gets an embeddings context (pooling from the model, L2-normalised, truncated to the context length).
- [x] T2AI-023.2 `services/embedding/EmbeddingService.kt` and `Reranker.kt` (interface; default implementation = cosine re-score).
- [x] T2AI-023.3 Tests: dimension mismatch error, stable ordering for equal scores (`EmbeddingTest`), plus `EmbeddingDeviceTest` for llama.cpp (needs bge-small-en-v1.5 on the device; skipped otherwise).

### T2AI-024 — Implement the RAG engine

- **Status:** Done
- **Milestone:** 7 · **Requirements:** FR-SVC-5 · **Depends on:** T2AI-004, T2AI-022, T2AI-023

**Story:** As an application developer, I want to add, update, delete, and retrieve content so that model requests can use application knowledge.

**Acceptance criteria**

- Content is chunked and indexed with the embedding service (keyword-only until an embedding model is registered).
- Retrieval returns ranked chunks with source ids and metadata.
- Updated or deleted content never appears in later retrieval.
- The Context Manager includes retrieved chunks as a context source.

**Tasks**

- [x] T2AI-024.1 `services/rag/Chunker.kt` (fixed token windows with overlap).
- [x] T2AI-024.2 `services/rag/VectorIndex.kt` brute-force cosine over vectors in `Storage` (D5), with a `ponytail:` note on the corpus-size ceiling. One record per chunk: Android cannot read SQLite rows over 2 MB.
- [x] T2AI-024.3 `services/rag/RagEngine.kt`: add/update (replace all chunks of a source)/delete/retrieve. Without an embedding model, chunks are stored without vectors and retrieval uses BM25 keyword scoring; `reindex()` embeds them once a model is registered. Public surface: `Tune2AI.knowledge` (`KnowledgeApi`).
- [x] T2AI-024.4 `RagContextSource` registered with the Context Manager; `knowledge.enabled` switches it per request.
- [x] T2AI-024.5 Tests (`RagTest`): update replaces, delete removes (also after restart), top-k ordering, keyword fallback, reindex, disabled source, chat request includes retrieved chunks.
- [x] T2AI-024.8 Adaptive parent-child chunking (`ChunkingStrategy.AUTO`, the default): small documents stay whole; large ones get section-aware parents (~300 tokens) split into children (~80); children are matched, their parent is returned, one passage per parent, neighbours are the adjacent parents. `KnowledgeApi.preferredEmbeddingModel` picks among installed embedders; `QueryStyle` covers bge, nomic, e5, and EmbeddingGemma prompts. Tests in `RagTest`.
- [x] T2AI-024.9 Context budget and latency: `ContextManager` caps retrieved and app context (`Builder.contextBudgetTokens`, default a quarter of the input room), fits items best first and shortens the best one rather than dropping it, and counts tokens conservatively (chars/3) so the native context never overflows; retrieval skips small talk and drops semantic hits more than 0.12 below the best; the trace reports `≈N tokens`. llama.cpp prefill uses all cores up to 8. Tests in `PromptAndContextTest` and `RagTest`.
- [x] T2AI-024.10 Retrieval fine-tuning: misspelt words still match (`KeywordIndex` falls back to the closest indexed word, one edit, at a reduced weight); a quoted phrase must appear exactly; words with digits (invoice numbers, amounts) must appear literally; a document named in the question ("termination notice in Contract B", "what does Contract A say…", "Contract B.pdf …") is preferred and, when the wording restricts it, searched alone (`Targets` in `RagEngine.kt`). Tests in `RetrievalTuningTest`.
- [x] T2AI-024.11 Answer layout: `RagContextSource` asks for one bold **Answer:** line, bullet **Details** with a citation each, a table for comparisons, and no model-written Sources; Studio lists the Sources under the reply with the document and the exact place (page, sheet and rows, slide or heading). Test in `RagAccuracyTest`.
- [x] T2AI-024.12 Background sync (Studio): `StudioApp` owns the single `Tune2AI` instance; `SyncWorker` (WorkManager, every 6 h, battery not low) re-reads connected folders and due connections into the shared index, yields to on-screen indexing, and stops between files if Android stops it (a re-run skips unchanged files). Switch in Local intelligence. Verified: compiles and unit tests pass; behaviour on a phone is a manual check (turn it on, add a folder, close Studio, add a file, wait or force the job with `adb shell cmd jobscheduler run -f com.tune2ai.studio <id>`).
- [x] T2AI-024.13 OCR (Studio, decision D14): scanned PDF pages and images (jpg, png, webp, bmp) are read on the phone with Tesseract; `Ocr` reuses one engine, installs the language data from assets on first use, and reports Tesseract's confidence. PDFs on Android 14 and older are read as pictures when OCR is on. Images are read only when picked, shared or in a connected folder, not in the internal-storage sweep. Switch in Local intelligence. Verified: builds, `OcrTest` (page scaling and photo decode size). **Manual check needed**: add a scanned PDF and a photo of a printed page, then ask about a figure in each and compare with the page.
- [x] T2AI-024.14 Accuracy check (step 1 of the answer-accuracy plan): `Tune2AI.previewContext` returns exactly what a chat request would give the model (same search, same fitting to the window, no reply written); `Tune2AI.evaluateContext` runs questions with expected facts and reports, per question, whether search *found* the fact and whether it was still *given to the model* after fitting (found but cut = window too small; not found = search miss). Studio: **Accuracy check** card in Local intelligence (saved questions, run history with change since the last run, "show what the model is given"). Tests: `ContextEvalTest`. **Measured** (10 policy documents, Detailed, 768-token reply): the passages that reached the model were 1 of 7 at a 2,048-token window, 2 of 7 at 4,096 (Studio's fixed window; only ~1,250 of 4,096 tokens used), 5 of 7 at 8,192 and 7 of 7 at 16,384. Next: size the window per model and device, and raise the share of it passages may use (steps 2 and 3).
- [x] T2AI-024.15 Bigger context for documents (step 2 of the answer-accuracy plan): (a) Studio sizes each chat model's window to the model and the phone (`ModelAdvisor.contextFor`: the largest of 4096/8192/16384 whose model plus attention cache fits in 55% of RAM; the **Context window** setting overrides it), and applies it to already-registered models when they are not loaded; (b) `ContextManager` gives context sources a share of the window that grows with answer detail (Brief 25%, Balanced 40%, Detailed 55%; it was a fixed 25%); (c) fixed a bug found on the way: a source's own instructions ("Passages from your documents... cite like [1]...") were not counted in the budget, so a small window could overflow. **Measured** (same 10 documents, Detailed): passages reaching the model at a 4,096 window went from 2 to 4 of 7, at 8,192 from 5 to 7 of 7. Tests: `ContextEvalTest`, `ModelAdvisorTest.contextWindowGrowsWithRamAndShrinksWithModelSize`. **Not done**: counting tokens with the model's own tokenizer (the 3 chars/token estimate stays: it over-counts, which is safe, and with a bigger window the waste matters less). A larger prompt takes longer to read before the first word, so Detailed is slower: check on the phone.
- [x] T2AI-024.10 Accuracy and latency pass: follow-up questions are searched with the previous question; per-embedding-model relevance floors (`QueryStyle.minCosine`); top-10 re-scoring by similarity and question coverage; the reply reserve is capped at a quarter of the window; history is trimmed in blocks of six so the KV prefix cache stays valid; llama.cpp sampling adds a repetition penalty and min-p, and flash attention is on where supported; the trace reports context time. Studio: SMS search by sender and keywords, speed- and GPU-aware model recommendation, shorter default prompt. Tests in `PromptAndContextTest`, `RagTest`, `ModelAdvisorTest`, `PhoneContextSourceTest`.
- [x] T2AI-024.11 Accuracy for internal documents: candidates re-ranked on meaning, question coverage, and adjacent-word (phrase) match, for keyword-only search too; identical passages from different documents count once; single-digit terms are searchable; a passage that does not fit the context budget keeps the sentences matching the question (`ContextManager.focus`) instead of its first lines; `KnowledgeApi.documentsOnly` tells the model when nothing matches and requires exact, cited answers; `KnowledgeApi.evaluate` returns hit rate and MRR on questions with known answers. Studio: *Answer only from my documents* switch. Tests in `RagAccuracyTest`.
- [x] T2AI-024.12 Reranker: `Task.RERANK`, `InferenceBackend.rerank`, `RerankService`; `LlamaBackend` runs GGUF cross-encoders (rank pooling) through `LlamaNative.loadReranker`/`rerank`; `RagEngine` hands the best candidates plus four extra to the reranker, re-orders by its score, drops passages below 1% probability, and keeps search's order if it fails; `KnowledgeApi.rerank`/`preferredRerankModel`/`rerankModel()`. Studio: catalog (Jina Reranker v1 Turbo, BGE Reranker v2 M3), Re-rank results card and switch. Tests in `RerankTest`, `ModelAdvisorTest`; the native scoring path has not yet run on a device: check a reranker loads and orders correctly on a phone before relying on it.
- [x] T2AI-024.13 Detailed, multi-part answers: `KnowledgeApi.answerDetail` (`AnswerDetail` BRIEF/BALANCED/DETAILED, default DETAILED) changes the instruction sent with the passages (answer first, then every relevant point with figures, names, dates and the document each came from) and retrieves two more passages when detailed; `RagEngine.retrieveAll` also searches each part of a compound question ("leave allowance and receipt deadline") on its own and merges the results so one part cannot crowd out the other. Studio: *Answer detail* setting; the reply limit is at least 768 tokens when detailed; prompt v7 asks for short chat answers but thorough answers from files, messages and phone data. Tests in `RagAccuracyTest`.
- [x] T2AI-024.14 Document parsers keep structure (`sdk/.../services/ingest`, pure Kotlin, no Android types): `DocumentParser` interface and `DocumentParsers` registry; Excel (`## Sheet: Name (rows 2–41)`, `Row 7: Region=North; Revenue=120000`, dates converted from serial numbers, shared strings, rich text), Word (heading levels from style names, lists, tables written with column names), PowerPoint (`## Slide 3: Title`, tables, speaker notes, numeric slide order), CSV/TSV (quotes, line breaks in fields, delimiter detection, row numbers), HTML/XML (headings, table rows, entities, no scripts). XML is read with a SAX parser with DTDs and external entities off; zip members are size-capped. A file cut at the character limit says so (`ParsedDocument.warnings`) instead of being silently truncated. Studio records per document: SHA-256 checksum (a touched or copied file is not re-indexed: `KnowledgeApi.updateMetadata`), version (goes up when the content changes), format, number of pages/sheets/slides, and status `indexed`/`partial` with the warning; the Sources list shows format, version and a *Only partly read* line, and the indexing summary lists skipped and partly read files with the reason. Office files may be up to 25 MB (text 4 MB). Tests in `IngestTest`. Not yet: binary `.doc/.xls/.ppt`, OCR for scanned PDFs and images, FTS5 storage, WorkManager indexing (T2AI-024.15).
- [x] T2AI-024.16 Fixes from a real on-device chat (Llama 3.2 3B): request and pronoun words (his, know, give, list) no longer count as things to find; a name spelt another way ("yuvraj" for "Yuvraj") and a long word with a wrong first letter still match (`KeywordIndex` fuzzy coverage 0.9); a follow-up with a pronoun keeps the name from the earlier question; `BankSms` reads transactions out of bank, card, UPI and FASTag SMS (OTPs, declined payments, dues and balance alerts are skipped) and `Connections.readSms` writes one `Bank SMS transactions: <Month Year>` document per month with the total spent and received computed in code, top merchants and every line, so "total spent in November" is read, not summed by the model; every received SMS of the last 13 months (up to 30,000) is scanned, not only the 40 newest threads. Prompt: a no-match reply is one line with no Details or table, citations only to numbered passages, the live phone block is not citable, formatting rules are never repeated in the reply; the phone-SMS intent tolerates typos ("messqges"). Tests in `RealQuestionsTest`, `BankSmsTest` (invented numbers in real layouts). Not yet verified on a phone: transaction totals against the user's own statements; layouts from other banks may need more rules (listed under `ponytail:` in `BankSms`).
- [x] T2AI-024.17 Continue a cut-off reply (plan step 3): the bridge reports the reply limit with each completed request; when a reply used every token it was allowed, Studio shows *Reply stopped at the length limit* with a **Continue** button, which sends "Continue" in the same chat. A message starting with "continue" is searched together with the previous question (`ContextManager.searchQuery`), so the same passages are in context. Test in `PromptAndContextTest`. Not yet verified on a phone: whether small models resume cleanly without repeating.
- [x] T2AI-024.18 All SMS, by period (plan step 4): SMS are indexed as one document per conversation per month for the last 13 months (up to 30,000 messages, 120 per document) instead of the 60 newest messages of 40 conversations; connection sync skips any document whose content hash is unchanged, so a refresh embeds only new or changed messages (`Connections.sync`, all connectors); `TimeWindows.parse` (SDK, pure Kotlin) reads "yesterday", "last week", "this month", "last 10 days", "in October", "month of nov", "march 2025" (a bare "may" or "mar" is not a date); the live phone source then reads every SMS of that period (not the newest 1,500) and the period words are not required to appear in the messages. Live and indexed SMS are separate context sources sharing the one context budget; they are not de-duplicated against each other. Tests in `TimeWindowTest`, `PhoneContextSourceTest`. Not yet verified on a phone: sync time and memory on an inbox of tens of thousands of messages.
- [x] T2AI-024.19 Bigger context and answer checking (plan step 5). Context: chat models load with an 8-bit attention (KV) cache (`type_k`/`type_v` Q8_0, about 53% of the 16-bit memory), falling back to 16-bit on the same device when it cannot run (it needs flash attention); the window is never larger than the model was trained for (`LlamaNative.trainedContext` reads it from the GGUF header; also clamped at load); automatic sizing counts the 8-bit cache, so a 3B model gets 8192 on a 6 GB phone and 16384 on 8 GB and up (was 8192 on 8 GB); 32768 can be chosen by hand. Accuracy: `AnswerCheck` (SDK, pure Kotlin) lists every number, digit date and bold item in a reply that appears nowhere in what the model was given (system prompt with passages, and the user's messages; earlier assistant replies do not count); `RequestController` keeps that text for the last 16 requests in memory (`EvidenceLog`) and `Tune2AI.checkAnswer(requestId, answer)` runs the check. Studio shows *Not found in your data: …* or *All n figures and names in this answer appear in your data* under each reply, saved with the chat. Tests in `AnswerCheckTest`, `ModelAdvisorTest`. Not yet verified on a phone: 8-bit cache speed and fallback on Adreno/Mali GPUs, and how often the check flags correct paraphrases.
- [x] T2AI-024.20 Ready for real users (part 1). Release: shrunk (R8) release build with keep rules for the JNI callback and the page bridge, signing from environment secrets (unsigned without them), `versionCode`/`versionName` from `-P` properties, CI builds the standard release and bundle and keeps the R8 mapping (`docs/release.md`). Home screen: suggestions follow what is connected (spending questions with Messages, calendar questions, document questions) and, with nothing connected, point to adding data, instead of sample text about a Lisbon flight. Settings: *Your data* with **Erase everything** (two taps; chats, index, folders, connections, models), *About Tune2AI* (version, a note that answers can be wrong, open-source and model licences), and a **Report this answer** action on each reply that opens the share sheet with the question and answer. Not yet: first-run walkthrough screens beyond model download and the data nudge; a support address for reports; a Play flavor without call history and all-files access (needs the distribution decision).
- [x] T2AI-024.21 Fewer invented answers: *Answer only from my documents* is on by default (with Local intelligence on and nothing found, the model says so instead of using general knowledge); while Local intelligence is on, sampling temperature is capped at 0.2 (`StudioBridge.groundedTemperature`); the repeat penalty is 1.05 instead of 1.1, because it also penalised the digits and names an answer must copy; the passage instruction and system prompt (v8) forbid adding up, estimating, converting or inventing figures, names and dates. Test in `RagAccuracyTest`. Not yet verified on a phone: whether the lower penalty brings back list loops in small models, and how much invention remains with a 3B model. Next if it persists: a second pass that regenerates when `AnswerCheck` finds unsupported figures, and steering 8 GB phones to a 7-8B model.
- [x] T2AI-024.22 Use the bigger window: the passage count was fixed (about 5 passages, ~1,500 tokens) whatever the context window, so a 8K-16K window was mostly empty and answers over many facts (every transaction in a month) saw only a few. `KnowledgeApi.fillContext` (default on; Studio switch *Use the whole context window*) scales the count with the window: one passage per 600 tokens, at least `passagesPerAnswer`, at most 16 (4/10/16 passages at 4K/8K/16K, measured). The context manager still trims to the share reserved for passages. Test in `FillWindowTest`. Cost: more tokens to read before the first word; the switch turns it off. Not yet verified on a phone.
- [x] T2AI-024.23 Spending questions find the bank summaries: "how much did I spend last month" names no month, so nothing matched the monthly summaries ("Total spent in November 2026") and an interview-playbook example ("$100 of RAGAS runs") was reported as the user's spending. `RagContextSource.withPeriod` adds the month names the question's period covers, and "Total spent" / "Total received" for spend / income words, to the retrieval query; the live SMS source now also triggers on spend, spending and expenses. Test in `SpendQuestionTest` (fails without the change). Not done: restricting money questions to bank data only, a check that flags a figure taken from a non-bank document, and removing unrequested tables from replies.
- [x] T2AI-024.24 The app answers when it already knows: a `ContextItem` can carry a finished `reply`; when every item that survives is one, `ContextManager` sets `AssembledContext.directReply` and `RequestController` streams it and completes without loading or running a model (still one terminal event). Used for (a) *nothing matches* under Answer-only-from-my-documents: a 1B model told to "reply in one line" wrote the line and then invented an email; (b) overview questions ("what do you know about my docs"): lists indexed file names and a count of phone items. Overview detection is wording-based (`RagContextSource.isOverview`, ponytail comment). Tests in `DirectReplyTest`. Not verified on a phone.
- [x] T2AI-024.7 Retrieval speed on large indexes (internal storage): `KeywordIndex` tokenizes each source once and answers BM25 from postings; the source list is cached. 3,000 documents: ~500 ms → ~30 ms per question on a desktop JVM (`RagPerformanceTest`).
- [x] T2AI-024.6 Retrieval tuning (added after first use): paragraph/sentence-aware chunks that keep their Markdown section; title and section embedded with each chunk; per-model query instructions (`QueryStyle`, e.g. bge); hybrid ranking (cosine + BM25 with a query-coverage rule) merged by reciprocal rank fusion; neighbouring chunks merged into one passage; at most two passages per document; numbered passages with citation guidance; `passagesPerAnswer` and `minSimilarity` on `KnowledgeApi`; `passage(ref)` to show a cited passage. Tests cover each.

### T2AI-025 — Implement the memory engine

- **Status:** Todo
- **Milestone:** 7 · **Requirements:** FR-SVC-6 · **Depends on:** T2AI-004, T2AI-022

**Story:** As an application developer, I want memory operations to persist and retrieve selected information so that relevant state carries across requests.

**Acceptance criteria**

- Explicit write, search, update, delete, and clear operations.
- Memory is scoped per application session and isolated between sessions.
- The app can disable, inspect, and clear memory.
- Memory reaches requests only through the Context Manager.

**Tasks**

- [ ] T2AI-025.1 `services/memory/MemoryEngine.kt` on `Storage` (namespace per session).
- [ ] T2AI-025.2 Search by embedding when available, else keyword match.
- [ ] T2AI-025.3 `MemoryContextSource` registered with the Context Manager; respects the disabled flag.
- [ ] T2AI-025.4 Tests: session isolation, clear, disabled memory contributes nothing.

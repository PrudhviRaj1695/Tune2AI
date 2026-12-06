# Tune2AI Studio

The Android sample and developer console for the Tune2AI SDK. The UI is a web page (`src/main/assets/www/`) hosted in a WebView; `StudioBridge.java` connects it to the SDK. In a desktop browser there is no bridge, so the page falls back to simulated replies.

## The screens

- **Home screen:** "Ask anything." with three suggested questions, and the message bar below. The bar has a **Private** chip, a **Local intelligence** chip, an **i** button that explains both, and the send button. Tapping a suggestion puts it in the message box; you press send.
- **Private** (chip): only models on this phone answer; cloud models are off. **Local intelligence** (chip): answer from the documents, notes, and phone data you added; turn it off for general questions. Both are described in their own sections below.
- **Header:** the model name (tap it for the **Model** sheet) with a status pill underneath (for example *On-device · GPU*, or *Remote · HTTPS*). On the right: **Home**, **Chats**, **New chat**, and **Settings** (the gear, last). A **back arrow** appears at the top left whenever you are not on the home screen.
- **Tabs:** **Chat** and **Local intelligence**, two equal halves below the header.
- **Sheets:** **Model** (where it runs, which model, models for this phone), **Settings** (appearance, answer style, max tokens, system prompt, about your phone), **Chats**, and **Run trace** (opened by tapping the stats strip under a reply).
- **Look:** warm ivory (warm charcoal in dark mode) with a deep-green accent (`#1F5446`; a lighter green in dark mode) for the send button and selections, and the **Inter Variable** font. The font is bundled in `src/main/assets/www/fonts/` (SIL Open Font License, `Inter-LICENSE.txt`), so the app needs no network for it. **Settings → Appearance** picks System, Light, or Dark; the choice is remembered on the phone.
- **Keyboard:** when the keyboard opens, the suggestions and the accuracy notice hide so nothing is squeezed, and the heading and caption stay. Tapping Private or Local intelligence does not close the keyboard.
- **Downloads:** progress updates in place, so the screen does not flicker while a model downloads.

## Get a model onto the device

Studio runs GGUF models with llama.cpp.

- **Download in the app (easiest):** Model → **Models for this phone** shows the phone's RAM, chip, free RAM, and free storage, and rates models from SmolLM2 135M (145 MB) to Llama 3.1 8B (4.9 GB). The largest model that fits is marked **Best fit**; other models that fit current available RAM are marked **Fits now**. Models beyond the current RAM estimate are marked **Needs more memory** and explain why when tapped.

  To free space, tap the bin beside an **Installed** model, then **Delete** (it resets after a few seconds if you do nothing). Studio stops any run using the model, unloads it, deletes the file, and shows how much storage was freed. The embedding model Local intelligence is using is kept until you switch to another.

  **Delete all models** (last row of the section; tap it, then **Confirm**) removes every downloaded and imported model and any leftover partial downloads in one go, and the notice says how much storage was freed. It refuses while a download is running, and keeps the embedding model Local intelligence is using (the notice names it).

  **Which build you see.** Each model comes in more than one quantization. When the phone has a GPU or NPU, Studio shows the **Q4_0** builds: they run on the GPU or NPU and on the CPU too, so you can always switch the hardware to CPU with the same file. On a CPU-only phone it shows **Q4_K_M**, which has better quality but runs on the CPU only. Each model is one row. Tap its small **i** to see what the format means and to download the other format from a link inside. A model with no build for your hardware still appears with the one it has. The format is in each row's detail line; the rules live in `ModelAdvisor.preferredIds` and are covered by `ModelAdvisorTest`.

  A model fits when its estimated loaded size (file + 10% + 256 MB of context) stays within both 35% of total RAM and current available RAM, and the file leaves 200 MB of storage free. The rules live in `ModelAdvisor.java` and are covered by `ModelAdvisorTest`. Downloads come from Hugging Face over HTTPS, resume after a dropped connection, and keep the screen on while they run; they stop if Studio is closed and resume next time.
- **Default model:** tap the star beside an installed model to make it your default. It moves to the top, is selected right away, and Studio opens on it every time (if it is not available, Studio falls back to the first model that is). Only one model is the default; starring another moves the star.
- **In the app:** tap the model name at the top → **Import a model** (a `.gguf` file), then pick the file (for example from Downloads).
- **With adb (debug builds):** files in the app's `files/models/` folder are registered at startup.

  ```sh
  MSYS_NO_PATHCONV=1 adb push models/SmolLM2-135M-Instruct-Q8_0.gguf /data/local/tmp/model.gguf
  MSYS_NO_PATHCONV=1 adb shell "run-as com.tune2ai.studio mkdir -p files/models && cat /data/local/tmp/model.gguf | run-as com.tune2ai.studio sh -c 'cat > files/models/SmolLM2-135M-Instruct.gguf'"
  ```

  Restart the app afterwards (`MSYS_NO_PATHCONV=1` is only needed in Git Bash on Windows).

## Local intelligence (RAG)

The **Local intelligence** tab (next to Chat) has no chat window. It connects things on the phone to the SDK's knowledge index (`Tune2AI.knowledge`). While **Local intelligence** is on, every Chat request includes the up to three passages most relevant to the message; the reply is laid out as a bold **Answer:** line, bullet **Details**, and a **Sources** list naming each document and the exact place (page, sheet and rows, slide or heading); tap a source to read the passage. Run trace lists each passage. **Context window** (Automatic by default) sets how much text the model reads at once: Automatic picks 4096, 8192 or 16384 for each model from the phone's memory; a bigger window fits more of your documents but is slower to start answering. **Accuracy check** (below the settings) lets you save questions with the fact each answer must contain, then shows for each whether search found the fact and whether it was still in what the model was given after fitting its context window; run it again after a change to see the difference. **Show what the model is given** prints the exact input for a question. **Read text in scans and photos** (on by default) reads scanned PDF pages and pictures of documents with Tesseract on the phone (English only; nothing is uploaded; up to 25 pages per file). Pages read this way are cited as "Page N (scanned)", and hard-to-read ones are flagged. **Keep sources up to date in the background** (on by default) re-reads connected folders and phone data every few hours while the battery is not low, even when Studio is closed. Retrieval tolerates typos, matches quoted phrases and numbers exactly, and searches only the document you name ("… in Contract B").

- **Folder:** pick a folder in the system picker. Studio keeps read access and indexes every supported file in it (and in subfolders, up to 2,000 files). The refresh button re-reads changed files and drops deleted ones.
- **Files:** pick one or more documents from the phone, Drive, or any file app.
- **Note:** type or paste text.
- **Any app:** Share → Tune2AI Studio from Chrome, Gmail, Keep, Files, and others adds the shared text or files.

Supported: plain text, Markdown, CSV/TSV, JSON, XML, HTML (tags stripped), Word (.docx), subtitles, config files, and source code; up to 4 MB per file, first 400,000 characters indexed. PDFs and images are skipped for now. Studio uses the system file picker (Storage Access Framework), so it needs no storage permission and only sees what you pick.

**Answer quality** (under the switch): *Passages per answer* (1–8, default 3) trades speed for context; *Match strictness* (Loose / Balanced / Strict) sets how close a meaning-based match must be. Loosen it when answers miss things you know are in your files, tighten it when unrelated passages show up.

How retrieval works: documents are split into ~200-token chunks along paragraphs and sentences, and each chunk remembers its Markdown section. Each question is answered from a hybrid of meaning-based search (when the search model is installed) and keyword search, merged with reciprocal rank fusion; neighbouring chunks are joined into one passage, and one document supplies at most two passages unless it is the only match. Passages reach the model numbered, with an instruction to cite them.

Search works right away by keyword (BM25). **Search by meaning** offers three offline embedding models (all run by llama.cpp on the phone):

| Model | Size | Languages | Notes |
|---|---|---|---|
| BGE small v1.5 | 37 MB | English | Fastest; 512-token input |
| Nomic Embed v1.5 | 146 MB | English | More accurate; 2,048-token input |
| EmbeddingGemma 300M | 334 MB | 100+ (Hindi, Telugu, Tamil, …) | Best quality for its size; 2,048-token input |

The one marked *Best for this phone* depends on RAM (EmbeddingGemma from about 6 GB, Nomic from about 4 GB, else BGE small). Get downloads it and switches to it; **Use** switches between installed ones. Switching re-embeds existing documents in the background; until that finishes they are still found by keyword. Each model gets the query and document prompts it was trained with (for example `task: search result | query: …` for EmbeddingGemma). **Try a search** shows exactly which passages a question would retrieve.

## Connections

The **Connections** section of Local intelligence lets the model use data already on the phone. Each connection asks for its own permission when you tap Connect, reads its data through Android's content providers, and indexes it into the same knowledge index as Sources (it does not appear in the Sources document list). Connected data re-syncs when Studio starts if the last sync is over an hour old, or on demand with the refresh button. Disconnect deletes everything it indexed.

| Connection | Permission | What gets indexed |
|---|---|---|
| Internal storage | All files access (system settings) | Text, Markdown, Word, PDF (Android 15+), CSV, code, HTML anywhere in shared storage including Download; skips Android/, DCIM, Pictures, Movies, Music, hidden folders; up to 3,000 files |
| App notifications | Notification access (system settings) | Notifications from other apps (WhatsApp, Gmail, Slack, …) received after access is granted; newest 500 |
| Messages | READ_SMS (+ contacts for names) | 40 most recent SMS conversations, 60 messages each |
| Calendar | READ_CALENDAR | Events 30 days back to 90 days ahead, one document per month with a heading per day; includes Google Calendar |
| Contacts | READ_CONTACTS | Names, phones, emails, companies, dates; includes Google Contacts |
| Call history | READ_CALL_LOG | 300 most recent calls |
| Installed apps | none | Apps with a launcher icon and their install dates |

Google Drive is reachable through Local intelligence → Files or Folder (choose Drive in the picker); Gmail through App notifications or Share. Gmail and Drive APIs themselves would need a Google Cloud OAuth client, which Studio does not have.

**Live data.** Questions about messages, calls, the calendar, or notifications ("what was my last SMS?", "who called me?", "what's on today?") also get the newest items read from the phone at that moment (`PhoneContextSource`, registered with `Tune2AI.Builder.addContextSource`), because search cannot find "the latest" and new items arrive between syncs. Only connections that are on are read. Run trace shows them as `Phone · latest SMS` and so on.

The system prompt (v5) includes today's date and time, so "what's on Friday?" or "what did Mom text yesterday?" resolve against the indexed dates.

**Two builds.** Play Protect blocks apps installed outside the Play Store (from a browser or file manager) when they request SMS or notification access ("App blocked to protect your device"), so Studio has two flavors:

- **standard** (`app-standard-debug.apk`): installs normally. Messages, Call history, and App notifications show as "only in the full build".
- **full** (`app-full-debug.apk`): all connections. Install it from a computer with `adb install -r app-full-debug.apk`; Play Protect does not block adb installs.

Both use the same application id, so they replace each other and keep your models and sources. `./gradlew :app:assembleDebug` builds both; unit tests run with `:app:testStandardDebugUnitTest`.

Notes: on Android 13+, a sideloaded app may need **App info → ⋮ → Allow restricted settings** before notification access can be turned on. SMS and call-log permissions are restricted on Google Play; they are fine for this debug build but need a policy declaration (or removal) before a Play release.

Why a folder may fail to add: Android's folder picker does not allow the storage root, **Download**, or Android/ ("Can't use this folder"). Pick a subfolder, or use Connections → Internal storage. While a large folder is listed, the progress card shows "Scanning… N files found"; the final message says how many files were added, unchanged, skipped (not text or over 4 MB), or PDFs skipped (before Android 15).

## Chats

The history button (clock) in the header opens **Chats**: every conversation, grouped Today / Yesterday / Previous 7 days / Previous 30 days / Older, with search, rename (pencil), and delete (bin, tap Delete to confirm). Tap one to reopen it exactly as it looked (formatting, citations, timings) and keep chatting: each chat has its own SDK chat session, so the model remembers that conversation and only that one. **New chat** (pencil-on-paper icon) starts a fresh conversation and keeps the previous one in the list.

**Getting back to the home screen.** The **house** icon (first in the header) goes to the home screen. The **back arrow** at the top left appears whenever you are not on the home screen: from a conversation it returns to the home screen, and from the Local intelligence tab it returns to the chat. Your conversation stays saved in Chats; going home while a reply is streaming stops that reply.

Chats are saved after every reply in app-private storage (`files/chats/`, one JSON file per chat plus an index; `ChatStore.java`). Deleting a chat also deletes its model-facing history. **Erase all chats** in the Chats sheet deletes every saved chat and its history in one tap.

## Accuracy, prompt, and privacy settings

**Settings (gear icon):** Appearance (System, Light, or Dark), then:
- **Max output tokens** (tap the **i** beside it for what it does): the longest reply the model may write; a reply that reaches it stops, even mid-sentence.
- **Answer style:** Precise (temperature 0.3, the default), Balanced (0.6), or Creative (1.0). Precise sticks closest to sources and facts.
- **System prompt:** edit it directly or start from a preset: *Balanced* (built-in), *Grounded* (answer only from passages, cite, say when not found; best for accuracy with Local intelligence), *Concise*, *Detailed*. `{{today}}` is the only placeholder; if it is missing, the date line is added. Saved prompts register as a new version of `helpful-assistant` (v100 and up; `Tune2AI.addPromptTemplate`) and apply from the next message. Reset restores the built-in prompt.
- **Privacy:** Studio does not redact sensitive values, and Local intelligence data (documents, notes, connected phone data) is never sent to a remote model.
- **Private mode** (the Private chip in the chat; the **i** button explains it): only models on this phone answer. Cloud models are off: the Remote option in Model is disabled, a cloud request is refused, and a cloud reply in progress is cancelled.
- **About your phone** (last section of Settings, collapsed until you tap it): device, processor, architecture, GPU, and NPU (or "Not available"), read from the phone.

**Local intelligence → Retrieval:**
- **Accuracy and speed tuning:** follow-ups ("and when did he send it?") are searched together with the previous question; SMS questions read the messages that mention the names and words asked about (scanning the newest 1,500), not just the latest few; each embedding model has its own relevance floor (BGE 0.55, Nomic 0.45, EmbeddingGemma 0.40); the top 10 candidates are re-scored by similarity and question coverage. Answers use a repetition penalty and min-p, so small models stop looping; the default prompt asks for the answer first and short replies. Long chats drop old turns six at a time so the model's cache stays valid. The recommended model is the fastest good one: up to Qwen2.5 1.5B on the CPU, the Q4_0 GPU builds (up to 3B) on Snapdragon phones; 7B/8B are never recommended. The trace shows how long fetching context took.
- **Re-rank results** (Local intelligence tab): download a reranking model and search gets a second, much more accurate look. Search first finds the best dozen or so candidate passages cheaply (by meaning and by words); the reranker then reads your question together with each one, scores how well it answers, and puts the best first. Passages it judges clearly irrelevant are dropped, so a question your documents cannot answer returns nothing and **Answer only from my documents** can say so. *Jina Reranker v1 Turbo* (42 MB, English, well under a second) is recommended; *BGE Reranker v2 M3* (438 MB, 100+ languages including Hindi, Telugu and Tamil) is the most accurate but slower on a phone. With the switch off, or no reranker installed, search behaves as before. If the reranker fails for any reason, the order search chose is kept.
- **Answer only from my documents** (Local intelligence tab): when no passage matches a question, the model is told so and must say it could not find it, instead of answering from general knowledge. With a match, it must quote the exact figure, name or date and cite the passage. Turn it on for policies, contracts and runbooks.
- **File formats:** text, Markdown, JSON and code; Word (`.docx`), Excel (`.xlsx`), PowerPoint (`.pptx`), CSV/TSV, HTML/XML; PDF with a text layer (Android 15+). Structure is kept so answers cite it: `Sheet: Sales (rows 2–41)`, `Slide 3: Roadmap`, a Word heading, a PDF page; table rows carry their column names, so a passage with one row still says what each number is. A file read only in part (cut at 400,000 characters, a PDF with scanned pages) is marked *Only partly read* in the Sources list. Old binary formats (`.doc`, `.xls`, `.ppt`) and scanned pages are not supported yet. Re-indexing is by checksum: a file that was only touched or copied is not re-read.
- **Answer detail** (Local intelligence tab): *Detailed* (default) asks the model to give the answer first, then every relevant point the passages contain (figures, names, dates, steps, exceptions) and the document each came from; it retrieves two more passages and allows a longer reply (at least 768 tokens), so it takes longer to write. *Balanced* gives the answer and key details; *Brief* gives just the answer. A question about several things ("what is the leave allowance and when are receipts due") is also searched part by part, so every part finds its passage.
- **Search accuracy checks:** after changing documents, chunking, or the embedding model, measure search with `KnowledgeApi.evaluate(listOf(RetrievalCase(question, document, "expected text")))`: it reports the share of questions where the right passage was returned (hit rate) and where it ranked (MRR), and lists the misses. Candidates are re-ranked on meaning, question coverage, and whether the question's words appear next to each other; copies of the same text count once; a passage that is too long for the budget keeps the sentences that match the question instead of its first lines.
- **Speed and context size:** every token the model reads costs time before its first word (a phone reads about 40–80 tokens a second). Each request therefore carries at most a quarter of the model's input room as context (about 900 tokens on a 4K model), best passages first; the best passage is shortened rather than dropped. Greetings and small talk ("hi", "thanks") retrieve nothing, passages far weaker than the best match are left out, phone data is limited to the 8 newest lines of 160 characters, and the prompt is read on all cores (up to 8). The trace shows the input size (`≈N tokens`) and what was trimmed.
- **How documents are split:** **Auto** (default): documents up to ~250 tokens stay one passage; larger ones are split by section into parents (~300 tokens) and each parent into small children (~80 tokens). Search matches children (precise), the model reads the whole parent (context), and two hits in one parent count once. Or Smart (~200-token paragraph/sentence chunks), Precise (~100 tokens, for exact facts), Broad (~380 tokens, for context-heavy answers), By section (one per heading or PDF page), Fixed size (word windows, for logs and CSV). New documents use the choice; **Apply** re-splits existing ones from their stored original text and re-embeds them.
- **Include neighbouring passages:** adds the chunk before and after each match.

**Speed with large sources (internal storage).** Keyword search uses an in-memory inverted index built once per document, so a question over thousands of files takes milliseconds rather than seconds. Retrieved passages and live phone data go into the latest message (`contextInLatestMessage`) and the system prompt carries only the date, so llama.cpp reuses its prompt cache and only processes the new message, not the whole conversation. Indexing runs at background priority and pauses between files while a reply is being written. If answers are still slow: fewer *Passages per answer*, *Include neighbouring passages* off, a smaller model (Qwen2.5 1.5B instead of Llama 3.2 3B), and a New chat for unrelated questions (shorter history). The Run trace shows where the time goes: a long *Context Manager* step is retrieval, a long first-token time is the model reading its input.

Tips for the most accurate answers: install Search by meaning, use the Grounded prompt with Precise style, pick Precise chunking for fact-heavy documents (or By section for structured ones), and use Qwen2.5 1.5B or Llama 3.2 3B.

## Replies

Replies render Markdown as they stream: headings, lists (nested and checklists), tables, code blocks with a Copy button, quotes, and bold or italic text. All HTML from the model is escaped. The system prompt (v4) asks for this structure. When an answer used your sources, citation markers like [1] are tappable and open the exact passage the model was given; numbered source chips sit under the reply. Each reply has Copy (plain text) and Ask again.

Renderer checks: `node app/src/test/js/markdown.test.js` (also run in CI).

## Remote endpoints

Model (tap the model name) → **Remote** takes any OpenAI-compatible API (base URL ending in `/v1`, API key, model name). The key stays in memory and is forgotten when the app closes. Release builds require HTTPS; debug builds also allow `http://10.0.2.2` (your development machine, as seen from the emulator) for local servers.

## Manual test script

| # | Do | Expect |
|---|---|---|
| 1 | Launch with no models | "Add a model to start." names this phone and the best model for it, with a Download button; no "Preview" badge |
| 1a | Tap the Download button | Progress bar with MB and %; at 100% the toast says "… is ready" and the header shows the model |
| 1b | Model → Models for this phone | Phone name, chip, RAM, free RAM and storage; Best fit, Fits now, and Needs more memory labels |
| 1c | Start a download, turn on airplane mode, then off, tap Get again | Fails with a message, then resumes from where it stopped |
| 2 | Import a model (.gguf file) | Toast "Imported …"; the model appears in Model as Ready and is selected |
| 3 | Import a non-GGUF file | Toast saying it is not a valid GGUF model; nothing registered |
| 4 | Ask "What is the capital of France?" | Reply streams; under it a stats strip shows first token, total time, tok/s, tokens, and the hardware it ran on; tapping the strip opens Run trace |
| 5 | Open Run trace | Real step times, router detail with the model name, context sources (prompt v3, conversation), memory from the device |
| 6 | Ask a follow-up | Context Manager lists the conversation messages; the reply uses them |
| 7 | Ask for a long story, tap Stop | Status "Cancelled" within about half a second; partial text stays; logcat `stop=cancelled` |
| 8 | Kill and relaunch the app, ask again | The model is still registered; the conversation history is still used |
| 9 | Tap New chat (pencil icon) | Chat, trace, and stored history are cleared |
| 11 | Turn on airplane mode and repeat step 4 | Works the same: inference is on-device |
| 12 | Toggle system dark mode | The app follows it |
| 15 | Local intelligence → Note: "Parking: level 3, spot 42". Chat: "Where did I park?" | Reply mentions level 3, spot 42; under it "From Parking"; Run trace lists `Source · Parking, passage 1` |
| 16 | Local intelligence → Folder: pick a folder with a few .md/.txt files | Progress card counts files; Documents lists them; the folder shows "N files indexed" |
| 17 | Edit one file in that folder, tap refresh | Only that file is re-indexed; delete a file and refresh: it disappears |
| 18 | Chrome → any article → Share → Tune2AI Studio | Studio opens on Local intelligence and adds the page text |
| 19 | Local intelligence → Embedding models → Get | Downloads 37 MB, then "Upgrading search" re-indexes; documents show "Meaning" |
| 19a | Local intelligence → tap the i beside Embedding models | A short plain-language dialog explains what an embedding model is and why it helps; Got it closes it |
| 20 | Tap the Local intelligence chip in the chat to turn it off, ask the question from 15 again | No "From …" line; Run trace has no Source entries |
| 21 | Try a search: a word that is in no document | "No passage matches" |
| 22 | Ask "Compare tea and coffee in a table" | A bordered table, not pipe characters; code questions show a code block with Copy |
| 23 | With test 15's note, tap the [1] in the answer | The passage card opens under the reply with "Parking"; tap again to close |
| 25 | Local intelligence → Folder → pick Download | Android itself refuses ("Can't use this folder"); Connections → Internal storage → Allow → grant All files access → back | Progress "Scanning… N files found", then Download's documents are indexed |
| 26 | Connections → Calendar → Connect → allow. Ask "What's on my calendar this week?" | Answer lists this week's events with [n] citations to "Calendar — <month>" |
| 27 | Connections → Messages → Connect. Ask "What did <name> text me last?" | Answer quotes the latest SMS from that contact, cited |
| 28 | Connections → App notifications → Allow → enable in settings → back. Receive a WhatsApp message, tap refresh, ask about it | The message is found |
| 27a | Full build, Messages connected: "What was my last SMS?" (no sync since it arrived) | Answer quotes the newest SMS; Run trace lists `Phone · latest SMS` |
| 30 | Ask two questions, tap New chat, ask one more | History lists two chats, newest first, titled by their first question |
| 31 | Open the first chat, ask "what did I ask first?" | The reply refers to that chat's first question, not the other chat |
| 32 | Kill and relaunch Studio, open Chats | Both chats are still there and reopen with formatting and citations |
| 33 | Rename a chat, then delete another (tap bin, then Delete) | Title updates; the deleted chat disappears |
| 33a | Chats → Erase all chats | Every chat disappears; Chats shows "No saved chats yet" |
| 37 | Tap the Private chip, then open Model | Remote is greyed out and This device is selected; sending still works on the local model |
| 38 | Settings → About your phone | Device, processor, GPU, and NPU (or Not available) match the phone |
| 39 | Model → Models for this phone → tap the bin beside an Installed model, then Delete | A notice says "Deleted <model>. Freed N GB of storage."; the row shows Get again and Free storage goes up; if it was selected, another installed model is selected |
| 40 | Model → Models for this phone → Delete all, then Confirm | A notice says "Deleted N models. Freed X of storage."; every row shows Get; the Delete all row disappears; Free storage goes up |
| 41 | Model → Models for this phone on a phone with a GPU or NPU, then on a CPU-only phone | one row per model; a GPU/NPU phone lists Q4_0 builds and a CPU-only phone lists Q4_K_M; tap i on a model to see its format and download the other one; Best fit is one of the listed builds |
| 42 | Model → tap the star beside an installed model, then close and relaunch Studio | The model moves to the top of the list, is selected, and a notice says it is your default; after relaunch Studio opens on it; tap the star again to clear |
| 43 | Send a message, then tap the back arrow (top left); then send another and tap the house icon | Both return to the home screen with "Ask anything."; the arrow disappears and the house dims on the home screen; the conversations are in Chats; from the Local intelligence tab the arrow returns to the chat |
| 29 | Disconnect any connection | Its items disappear; questions about it no longer cite it |
| 24 | Local intelligence → Strict, ask something only loosely related to a document | Fewer or no "Sources" chips than with Loose |
| 13 | Model → Remote: enter base URL, API key, model; Save | Hint shows the endpoint; a wrong key fails with "rejected the API key"; a right key streams with route `remote · <model>` |

Per-generation timing is logged: `adb logcat -s Tune2AI-llama:I` prints prompt tokens, tok/s, and why generation stopped.

## Debugging the page

Debug builds enable WebView debugging: open `chrome://inspect` (or `edge://inspect`) on your computer to get DevTools for the running page.

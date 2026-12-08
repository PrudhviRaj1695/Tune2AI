package com.tune2ai.studio;

import android.app.Activity;
import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.provider.OpenableColumns;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import com.tune2ai.sdk.Tune2AI;
import com.tune2ai.sdk.api.BackendInfo;
import com.tune2ai.sdk.api.Cancellable;
import com.tune2ai.sdk.api.ModelDescriptor;
import com.tune2ai.sdk.api.ModelInfo;
import com.tune2ai.sdk.api.ModelState;
import com.tune2ai.sdk.api.RequestOptions;
import com.tune2ai.sdk.api.ResourceSnapshot;
import com.tune2ai.sdk.api.Task;
import com.tune2ai.sdk.api.Tune2AIEvent;
import com.tune2ai.sdk.llama.LlamaBackend;
import com.tune2ai.sdk.remote.RemoteBackend;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.Collections;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The page's only door into the SDK, exposed to JavaScript as {@code window.Tune2AIBridge}.
 * Events go back through {@code window.tune2ai.onEvent(...)}. MainActivity keeps the WebView on
 * the bundled page, so no other page can reach these methods.
 */
final class StudioBridge {
    static final int IMPORT_REQUEST = 41;
    static final int FOLDER_REQUEST = 42;
    static final int FILES_REQUEST = 43;
    static final int CONNECT_REQUEST = 44;
    private static final String SESSION = "studio";
    private static final int CONTEXT_LENGTH = ModelAdvisor.CONTEXT_LENGTH;
    private static final String REMOTE_MODEL_ID = "remote-model";

    private final Activity activity;
    private final WebView webView;
    private final Tune2AI ai;
    private final RemoteSettings remote;
    private final File modelsDir;
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final ExecutorService downloads = Executors.newSingleThreadExecutor();
    private final AtomicBoolean downloadCancelled = new AtomicBoolean();
    private volatile String downloadingId;
    private final Map<String, Cancellable> running = new ConcurrentHashMap<>();
    private final KnowledgeConnector connector;
    private final ExecutorService indexer = Executors.newSingleThreadExecutor();
    private volatile JSONObject indexing; // current indexing progress, or null
    private final Connections connections;
    private final ChatStore chats;
    private volatile String pendingConnect; // connection waiting for a permission answer or a settings visit

    StudioBridge(Activity activity, WebView webView, Tune2AI ai, RemoteSettings remote, PhoneContextSource phone) {
        this.activity = activity;
        this.webView = webView;
        this.ai = ai;
        this.remote = remote;
        this.modelsDir = new File(activity.getFilesDir(), "models");
        this.connector = new KnowledgeConnector(activity, ai.getKnowledge());
        this.chats = new ChatStore(new File(activity.getFilesDir(), "chats"));
        this.connections = new Connections(activity, ai.getKnowledge(), connector);
        phone.attach(connections);
        restoreSettings();
        indexer.execute(this::syncDueConnections);
        android.content.SharedPreferences prefs = activity.getSharedPreferences("knowledge", Activity.MODE_PRIVATE);
        ai.getKnowledge().setEnabled(prefs.getBoolean("enabled", true));
        ai.getKnowledge().setPassagesPerAnswer(prefs.getInt("passages", 3));
        ai.getKnowledge().setMinSimilarity(prefs.getFloat("minSimilarity", ai.getKnowledge().getMinSimilarity()));
        io.execute(this::registerModelsInStorage);
    }

    /** Starts a chat request. Events are tagged with the page's own {@code id}. */
    @JavascriptInterface
    public void send(String requestJson) {
        try {
            JSONObject req = new JSONObject(requestJson);
            String id = req.getString("id");
            if (settingsPrefs().getBoolean("privateMode", false) && "remote".equals(req.optString("backend"))) {
                notice("Private mode is on, so cloud models are off. Turn it off in the chat to use one.");
                return;
            }
            RequestOptions options = new RequestOptions(
                    req.isNull("model") ? null : req.getString("model"),
                    req.isNull("backend") ? null : req.getString("backend"),
                    120_000L,
                    replyTokens(req.optInt("maxTokens", 512)),
                    groundedTemperature((float) req.optDouble("temperature", 0.7)),
                    null,
                    Collections.singletonMap("today", MainActivity.today()));
            String prompt = req.getString("prompt");
            replyLimits.put(id, options.getMaxTokens());
            runModels.put(id, "remote".equals(req.optString("backend")) ? "remote" : req.isNull("model") ? "" : req.getString("model"));
            Cancellable handle = ai.getChat().session(sessionOf(req)).stream(prompt, options, event -> deliver(id, event));
            running.put(id, handle);
        } catch (JSONException e) {
            notice("Could not read the request: " + e.getMessage());
        }
    }

    /**
     * Checks a finished reply against what its request gave the model: figures, dates and bold names found nowhere
     * in the passages or the user's messages. {"checked": n, "unsupported": [...]}, or "" when the request is unknown.
     */
    @JavascriptInterface
    public String checkAnswer(String requestId, String answer) {
        com.tune2ai.sdk.services.verify.AnswerCheckResult r = ai.checkAnswer(requestId, answer == null ? "" : answer);
        if (r == null) return "";
        try {
            return new JSONObject().put("checked", r.getChecked()).put("unsupported", new JSONArray(r.getUnsupported())).toString();
        } catch (JSONException e) {
            return "";
        }
    }

    /**
     * While Local intelligence is on, answers are meant to repeat what the documents say, so sampling is kept
     * near-deterministic: a higher temperature makes a small model swap a digit or a name for a likelier one.
     */
    private float groundedTemperature(float requested) {
        return ai.getKnowledge().getEnabled() ? Math.min(requested, GROUNDED_MAX_TEMPERATURE) : requested;
    }

    private static final float GROUNDED_MAX_TEMPERATURE = 0.2f;

    /**
     * A detailed answer from documents needs room to be written: with detail on and knowledge in use, the reply
     * limit is at least this many tokens, whatever smaller value the page sent. Brief and balanced keep the page's value.
     */
    private int replyTokens(int requested) {
        boolean detailed = ai.getKnowledge().getEnabled()
                && ai.getKnowledge().getAnswerDetail() == com.tune2ai.sdk.api.AnswerDetail.DETAILED;
        return detailed ? Math.max(requested, 768) : requested;
    }

    // ---------- Settings: system prompt, chunking ----------

    private static final String PROMPT_ID = "helpful-assistant";
    private static final int FIRST_CUSTOM_VERSION = 100; // above the built-in versions

    private android.content.SharedPreferences settingsPrefs() {
        return activity.getSharedPreferences("studio-settings", Activity.MODE_PRIVATE);
    }

    /** Applies saved settings to the SDK at startup. */
    private void restoreSettings() {
        android.content.SharedPreferences p = settingsPrefs();
        // Privacy guard removed from Studio: no redaction, and Local intelligence data never goes to a remote model.
        ai.getPrivacy().setRedactSensitive(false);
        ai.getPrivacy().setPersonalContextWithRemote(false);
        ai.getKnowledge().setChunking(com.tune2ai.sdk.services.rag.ChunkingStrategy.of(p.getString("chunking", "auto")));
        ai.getKnowledge().setPreferredEmbeddingModel(p.getString("embedder", null));
        ai.getKnowledge().setIncludeNeighbors(p.getBoolean("neighbors", false));
        ai.getKnowledge().setFillContext(p.getBoolean("fillContext", true));
        ai.getKnowledge().setDocumentsOnly(p.getBoolean("documentsOnly", true)); // grounded by default: with nothing found, say so rather than guess
        ai.getKnowledge().setAnswerDetail(com.tune2ai.sdk.api.AnswerDetail.Companion.of(p.getString("answerDetail", "detailed")));
        ai.getKnowledge().setRerank(p.getBoolean("rerank", true));
        ai.getKnowledge().setPreferredRerankModel(p.getString("reranker", null));
        LlamaBackend.setHardware(p.getString("hardware", "auto"));
        String prompt = p.getString("prompt", null);
        if (prompt != null) registerPrompt(prompt, p.getInt("promptVersion", FIRST_CUSTOM_VERSION));
    }

    /** Everything the settings controls show. */
    @JavascriptInterface
    public String settings() {
        android.content.SharedPreferences p = settingsPrefs();
        try {
            JSONArray strategies = new JSONArray();
            for (com.tune2ai.sdk.services.rag.ChunkingStrategy s : com.tune2ai.sdk.services.rag.ChunkingStrategy.ALL) {
                strategies.put(new JSONObject().put("id", s.getId()).put("window", s.getWindowTokens()).put("overlap", s.getOverlapTokens())
                        .put("mode", s.getMode().name()));
            }
            return new JSONObject()
                    .put("prompt", p.getString("prompt", MainActivity.SYSTEM_PROMPT))
                    .put("defaultPrompt", MainActivity.SYSTEM_PROMPT)
                    .put("customPrompt", p.contains("prompt"))
                    .put("promptVersion", p.contains("prompt") ? p.getInt("promptVersion", FIRST_CUSTOM_VERSION) : 5)
                    .put("redact", ai.getPrivacy().getRedactSensitive())
                    .put("remoteContext", ai.getPrivacy().getPersonalContextWithRemote())
                    .put("privateMode", p.getBoolean("privateMode", false))
                    .put("favoriteModel", p.getString("favoriteModel", ""))
                    .put("version", appVersion())
                    .put("chunking", ai.getKnowledge().getChunking().getId())
                    .put("neighbors", ai.getKnowledge().getIncludeNeighbors())
                    .put("strategies", strategies)
                    .toString();
        } catch (JSONException e) {
            return "{}";
        }
    }

    private String appVersion() {
        try {
            return activity.getPackageManager().getPackageInfo(activity.getPackageName(), 0).versionName;
        } catch (android.content.pm.PackageManager.NameNotFoundException | RuntimeException e) {
            return "";
        }
    }

    /**
     * Saves a new system prompt and uses it from the next message. Returns "" on success or an error.
     * The only placeholder allowed is {{today}}; if it is missing, the date line is added so answers
     * about "today" keep working. An empty text restores the built-in prompt.
     */
    @JavascriptInterface
    public String setSystemPrompt(String text) {
        String t = text == null ? "" : text.trim();
        android.content.SharedPreferences p = settingsPrefs();
        int version = p.getInt("promptVersion", FIRST_CUSTOM_VERSION - 1) + 1;
        if (t.isEmpty()) {
            registerPrompt(MainActivity.SYSTEM_PROMPT, version);
            p.edit().remove("prompt").putInt("promptVersion", version).apply();
            return "";
        }
        if (t.length() > 4_000) return "Keep the prompt under 4,000 characters; long prompts leave less room for your sources.";
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\{\\{\\s*([A-Za-z_][A-Za-z0-9_]*)\\s*\\}\\}").matcher(t);
        while (m.find()) {
            if (!"today".equals(m.group(1))) return "Only {{today}} can be used as a placeholder; remove {{" + m.group(1) + "}}.";
        }
        if (!t.contains("{{today}}") && !t.contains("{{ today }}")) t = t + "\n\nIt is now {{today}}.";
        try {
            registerPrompt(t, version);
        } catch (RuntimeException e) {
            return "That prompt could not be used: " + e.getMessage();
        }
        p.edit().putString("prompt", t).putInt("promptVersion", version).apply();
        return "";
    }

    private void registerPrompt(String text, int version) {
        ai.addPromptTemplate(new com.tune2ai.sdk.services.prompt.PromptTemplate(PROMPT_ID, version, text, Collections.singleton("today")));
    }

    @JavascriptInterface
    public void setPrivacy(boolean redact, boolean remoteContext) {
        ai.getPrivacy().setRedactSensitive(redact);
        ai.getPrivacy().setPersonalContextWithRemote(remoteContext);
        settingsPrefs().edit().putBoolean("redact", redact).putBoolean("remoteContext", remoteContext).apply();
    }

    /** Makes [id] the reranking model and turns reranking on. Takes effect on the next question; nothing is re-indexed. */
    @JavascriptInterface
    public void useReranker(String id) {
        ModelAdvisor.Entry entry = ModelAdvisor.find(id);
        if (entry == null || !ModelAdvisor.isReranker(entry)) return;
        ai.getKnowledge().setPreferredRerankModel(id);
        ai.getKnowledge().setRerank(true);
        settingsPrefs().edit().putString("reranker", id).putBoolean("rerank", true).apply();
        knowledgeChanged();
    }

    /** Turns reranking on or off. With it off, installed rerankers stay on the phone but are not used. */
    @JavascriptInterface
    public void setRerank(boolean on) {
        ai.getKnowledge().setRerank(on);
        settingsPrefs().edit().putBoolean("rerank", on).apply();
        knowledgeChanged();
    }

    // ---------- Accuracy check: what reaches the model ----------

    private static final int MAX_EVAL_CASES = 50;

    /** Saved check questions as JSON: [{"q": "...", "facts": ["..."]}]. */
    @JavascriptInterface
    public String evalCases() {
        return settingsPrefs().getString("evalCases", "[]");
    }

    @JavascriptInterface
    public void saveEvalCases(String json) {
        try {
            JSONArray in = new JSONArray(json);
            JSONArray out = new JSONArray();
            for (int i = 0; i < in.length() && out.length() < MAX_EVAL_CASES; i++) {
                JSONObject c = in.getJSONObject(i);
                out.put(new JSONObject().put("q", c.optString("q")).put("facts", c.optJSONArray("facts") == null ? new JSONArray() : c.getJSONArray("facts")));
            }
            settingsPrefs().edit().putString("evalCases", out.toString()).apply();
        } catch (JSONException e) {
            notice("Could not save the questions: " + e.getMessage());
        }
    }

    /**
     * Runs the saved questions through search and the context fitting a chat request uses (no reply is written) and
     * reports, per question, whether the facts were found and whether they were still there after fitting the model's
     * window. The result goes to {@code window.tune2ai.onEval}; the last runs are kept to compare changes.
     */
    @JavascriptInterface
    public void runEval(String modelId) {
        io.execute(() -> {
            JSONObject result = new JSONObject();
            try {
                JSONArray saved = new JSONArray(evalCases());
                java.util.List<com.tune2ai.sdk.api.ContextCase> cases = new java.util.ArrayList<>();
                JSONArray names = new JSONArray();
                for (int i = 0; i < saved.length(); i++) {
                    JSONObject c = saved.getJSONObject(i);
                    java.util.List<String> facts = new java.util.ArrayList<>();
                    JSONArray f = c.optJSONArray("facts");
                    for (int j = 0; f != null && j < f.length(); j++) if (!f.getString(j).trim().isEmpty()) facts.add(f.getString(j).trim());
                    if (c.optString("q").trim().isEmpty() || facts.isEmpty()) continue;
                    cases.add(new com.tune2ai.sdk.api.ContextCase(c.getString("q").trim(), facts));
                    names.put(c.getString("q").trim());
                }
                if (cases.isEmpty()) {
                    result.put("error", "Add at least one question with the fact its answer must contain.");
                } else {
                    com.tune2ai.sdk.api.ContextReport report = ai.evaluateContextBlocking(
                            cases, modelId == null || modelId.isEmpty() || "null".equals(modelId) ? null : modelId,
                            replyTokens(512), Collections.singletonMap("today", MainActivity.today()));
                    JSONArray rows = new JSONArray();
                    for (int i = 0; i < report.getResults().size(); i++) {
                        com.tune2ai.sdk.api.ContextCaseResult r = report.getResults().get(i);
                        rows.put(new JSONObject().put("q", names.getString(i)).put("retrieved", r.getRetrieved())
                                .put("delivered", r.getDelivered()).put("tokens", r.getTokens()).put("omitted", r.getOmitted()));
                    }
                    result.put("model", report.getModelId()).put("contextLength", report.getContextLength())
                            .put("foundRate", Math.round(report.getRetrievedRate() * 100))
                            .put("deliveredRate", Math.round(report.getDeliveredRate() * 100))
                            .put("lostToBudget", report.getLostToBudget().size())
                            .put("missedBySearch", report.getMissedBySearch().size())
                            .put("at", System.currentTimeMillis()).put("results", rows);
                    JSONArray history = new JSONArray(settingsPrefs().getString("evalHistory", "[]"));
                    JSONArray kept = new JSONArray();
                    JSONObject summary = new JSONObject().put("at", result.get("at")).put("model", report.getModelId())
                            .put("contextLength", report.getContextLength()).put("foundRate", result.get("foundRate"))
                            .put("deliveredRate", result.get("deliveredRate")).put("cases", rows.length());
                    kept.put(summary);
                    for (int i = 0; i < history.length() && kept.length() < 10; i++) kept.put(history.get(i));
                    settingsPrefs().edit().putString("evalHistory", kept.toString()).apply();
                    result.put("history", kept);
                }
            } catch (Exception e) {
                try {
                    result.put("error", "The check failed: " + e.getMessage());
                } catch (JSONException ignored) {
                    // key and value are plain strings
                }
            }
            callJs("window.tune2ai && window.tune2ai.onEval && window.tune2ai.onEval(" + JSONObject.quote(result.toString()) + ")");
        });
    }

    /** What a chat request for [question] would give the model; the result goes to {@code window.tune2ai.onPreview}. */
    @JavascriptInterface
    public void runPreview(String question, String modelId) {
        io.execute(() -> {
            JSONObject result = new JSONObject();
            try {
                com.tune2ai.sdk.api.ContextPreview p = ai.previewContextBlocking(question,
                        modelId == null || modelId.isEmpty() || "null".equals(modelId) ? null : modelId,
                        replyTokens(512), Collections.singletonMap("today", MainActivity.today()));
                JSONArray included = new JSONArray();
                for (String s : p.getIncluded()) included.put(s);
                JSONArray omitted = new JSONArray();
                for (String s : p.getOmitted()) omitted.put(s);
                result.put("model", p.getModelId()).put("contextLength", p.getContextLength()).put("tokens", p.getTokens())
                        .put("summary", p.getSummary()).put("included", included).put("omitted", omitted).put("text", p.getText());
            } catch (Exception e) {
                try {
                    result.put("error", e.getMessage() == null ? "Could not build the context." : e.getMessage());
                } catch (JSONException ignored) {
                    // plain string
                }
            }
            callJs("window.tune2ai && window.tune2ai.onPreview && window.tune2ai.onPreview(" + JSONObject.quote(result.toString()) + ")");
        });
    }

    /** Whether scanned pages and photos of documents are read with text recognition (on the phone). */
    @JavascriptInterface
    public void setOcr(boolean on) {
        connector.setOcrEnabled(on);
    }

    /** Whether the knowledge index is refreshed in the background while Studio is closed. */
    @JavascriptInterface
    public void setBackgroundSync(boolean on) {
        BackgroundSync.setEnabled(activity, on);
    }

    /** Answer only from the documents: with no match, say so instead of using general knowledge. */
    @JavascriptInterface
    public void setFillContext(boolean on) {
        ai.getKnowledge().setFillContext(on);
        settingsPrefs().edit().putBoolean("fillContext", on).apply();
    }

    @JavascriptInterface
    public void setDocumentsOnly(boolean on) {
        ai.getKnowledge().setDocumentsOnly(on);
        settingsPrefs().edit().putBoolean("documentsOnly", on).apply();
    }

    /** How thorough answers from documents are: "brief", "balanced" or "detailed". */
    @JavascriptInterface
    public void setAnswerDetail(String id) {
        com.tune2ai.sdk.api.AnswerDetail detail = com.tune2ai.sdk.api.AnswerDetail.Companion.of(id);
        ai.getKnowledge().setAnswerDetail(detail);
        settingsPrefs().edit().putString("answerDetail", detail.getId()).apply();
    }

    /** Chunking strategy for new documents, and neighbour expansion. "Apply" re-splits existing ones. */
    @JavascriptInterface
    public void setChunking(String id, boolean neighbors) {
        ai.getKnowledge().setChunking(com.tune2ai.sdk.services.rag.ChunkingStrategy.of(id));
        ai.getKnowledge().setIncludeNeighbors(neighbors);
        settingsPrefs().edit().putString("chunking", id).putBoolean("neighbors", neighbors).apply();
        knowledgeChanged();
    }

    /** Makes [id] the embedding model for search and re-embeds documents made with another one. */
    @JavascriptInterface
    public void useEmbedder(String id) {
        if (ModelAdvisor.find(id) == null || !ModelAdvisor.isEmbedder(ModelAdvisor.find(id))) return;
        ai.getKnowledge().setPreferredEmbeddingModel(id);
        settingsPrefs().edit().putString("embedder", id).apply();
        knowledgeChanged();
        reindexKnowledge();
    }

    @JavascriptInterface
    public void rechunkKnowledge() {
        runIndexing("Re-splitting documents", p -> {
            KnowledgeConnector.Summary s = new KnowledgeConnector.Summary();
            s.added = ai.getKnowledge().rechunkBlocking((done, total) -> p.update(done, total, ""));
            return s;
        });
    }

    /** Each saved chat has its own SDK session (model-facing history) with the same id. */
    private static String sessionOf(JSONObject req) {
        String id = req.optString("session");
        return ChatStore.validId(id) ? "chat-" + id : SESSION;
    }

    // ---------- Chats list (saved conversations) ----------

    @JavascriptInterface
    public String listChats() {
        return chats.list();
    }

    @JavascriptInterface
    public String loadChat(String id) {
        return chats.load(id);
    }

    @JavascriptInterface
    public void saveChat(String json) {
        try {
            chats.save(json);
        } catch (JSONException | IOException e) {
            notice("Could not save this chat: " + e.getMessage());
        }
    }

    @JavascriptInterface
    public void renameChat(String id, String title) {
        try {
            chats.rename(id, title);
        } catch (JSONException | IOException e) {
            notice("Could not rename this chat: " + e.getMessage());
        }
    }

    /** Deletes the saved chat and the model-facing history behind it. */
    @JavascriptInterface
    public void deleteChat(String id) {
        if (!ChatStore.validId(id)) return;
        try {
            chats.delete(id);
        } catch (IOException e) {
            notice("Could not delete this chat: " + e.getMessage());
        }
        ai.getChat().session("chat-" + id).clearAsync();
    }

    /** Erases every saved chat and its model-facing history (the one-click "Erase all chats" in Chats). */
    @JavascriptInterface
    public void eraseAllChats() {
        try {
            JSONArray all = new JSONArray(chats.list());
            for (int i = 0; i < all.length(); i++) {
                String id = all.getJSONObject(i).optString("id");
                if (ChatStore.validId(id)) ai.getChat().session("chat-" + id).clearAsync();
            }
            chats.deleteAll();
        } catch (IOException | JSONException e) {
            notice("Could not erase the chats: " + e.getMessage());
        }
    }

    /**
     * Deletes everything Studio holds about the user: chats, the search index and its documents, picked folders,
     * connections (and the notifications they stored), and the downloaded models. Settings stay. Runs in the background
     * and says when it is done.
     */
    @JavascriptInterface
    public void eraseEverything() {
        eraseAllChats();
        indexer.execute(() -> {
            try {
                for (Connections.Spec spec : Connections.ALL) connections.disconnect(spec);
                for (String folder : connector.folders()) connector.removeFolder(folder);
                for (com.tune2ai.sdk.api.KnowledgeSource src : ai.getKnowledge().sourcesBlocking()) ai.getKnowledge().removeBlocking(src.getId());
            } catch (RuntimeException e) {
                notice("Could not erase everything: " + e.getMessage());
                return;
            }
            knowledgeChanged();
            connectionsChanged();
            deleteAllModels();
            notice("Everything was erased from this phone.");
        });
    }

    /** Opens the share sheet with a report of a bad answer, so the user picks where it goes (mail, notes) and sees what is sent. */
    @JavascriptInterface
    public void reportAnswer(String text) {
        Intent send = new Intent(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_SUBJECT, "Tune2AI: problem with an answer")
                .putExtra(Intent.EXTRA_TEXT, text == null ? "" : text);
        activity.startActivity(Intent.createChooser(send, "Report this answer").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }

    @JavascriptInterface
    public void cancel(String id) {
        Cancellable handle = running.remove(id);
        if (handle != null) handle.cancel();
    }

    @JavascriptInterface
    public void newSession() {
        // A new chat only stops what is running; earlier chats keep their history (Chats list).
        for (Cancellable handle : running.values()) handle.cancel();
        running.clear();
    }

    /** The starred model: Studio opens on it. An empty id clears it. */
    @JavascriptInterface
    public void setFavoriteModel(String id) {
        settingsPrefs().edit().putString("favoriteModel", id == null ? "" : id).apply();
    }

    /** Private mode: only models on this phone answer. A cloud (remote) run in progress is cancelled. */
    @JavascriptInterface
    public void setPrivateMode(boolean enabled) {
        settingsPrefs().edit().putBoolean("privateMode", enabled).apply();
        if (!enabled) return;
        for (Map.Entry<String, String> run : runModels.entrySet()) {
            if ("remote".equals(run.getValue())) {
                Cancellable handle = running.remove(run.getKey());
                if (handle != null) handle.cancel();
            }
        }
    }

    /**
     * Sets the remote endpoint. Returns an error message, or "" on success. The key stays in memory;
     * an empty key keeps the current one.
     */
    @JavascriptInterface
    public String setRemote(String json) {
        try {
            JSONObject o = new JSONObject(json);
            String provider = o.optString("provider", "openai").trim();
            if (!Arrays.asList("openai", "anthropic", "gemini").contains(provider)) return "Choose GPT, Claude, or Gemini.";
            String url = o.optString("baseUrl").trim();
            String model = o.optString("model").trim();
            String key = o.optString("apiKey").trim();
            if (url.isEmpty() || model.isEmpty()) return "Enter the API base URL and a model name.";
            String invalid = RemoteBackend.validateBaseUrl(url);
            if (invalid != null) return invalid;
            remote.provider = provider;
            remote.baseUrl = url;
            remote.model = model;
            if (!key.isEmpty()) remote.apiKey = key;
            io.execute(() -> {
                ai.getModels().registerBlocking(new ModelDescriptor(REMOTE_MODEL_ID, model, RemoteBackend.FORMAT, model,
                        0, 8192, Collections.singleton(Task.CHAT), Collections.emptySet(), "1"));
                modelsChanged();
            });
            return "";
        } catch (JSONException e) {
            return "Could not read the remote settings.";
        }
    }

    /** Remote endpoint status. Never includes the API key itself. */
    @JavascriptInterface
    public String remoteStatus() {
        JSONObject o = new JSONObject();
        try {
            o.put("provider", remote.provider == null ? "openai" : remote.provider);
            o.put("baseUrl", remote.baseUrl == null ? "" : remote.baseUrl);
            o.put("model", remote.model == null ? "" : remote.model);
            o.put("hasKey", remote.apiKey != null && !remote.apiKey.isEmpty());
            for (BackendInfo b : ai.backends()) {
                if (b.getId().equals("remote") && b.getUnavailableReason() != null) o.put("unavailable", b.getUnavailableReason());
            }
        } catch (JSONException ignored) {
            // values above are always valid
        }
        return o.toString();
    }

    /** Registered models and their state, as a JSON array. */
    @JavascriptInterface
    public String listModels() {
        JSONArray out = new JSONArray();
        for (ModelInfo info : ai.getModels().listBlocking()) {
            ModelDescriptor m = info.getDescriptor();
            ModelState state = info.getState();
            JSONObject o = new JSONObject();
            try {
                o.put("id", m.getId());
                o.put("name", m.getName());
                o.put("format", m.getFormat());
                ModelAdvisor.Entry known = ModelAdvisor.find(m.getId());
                if (known != null && !known.quant.isEmpty()) o.put("quant", known.quant);
                o.put("sizeBytes", new File(m.getPath()).length());
                o.put("memoryBytes", m.getMemoryBytes());
                o.put("tasks", new JSONArray(m.getTasks().stream().map(Enum::name).collect(java.util.stream.Collectors.toList())));
                o.put("state", state == null ? "Unloaded" : state.getClass().getSimpleName());
                String hardware = LlamaBackend.hardwareOf(m.getId());
                if (hardware != null) o.put("hardware", hardware);
                String hardwareNote = LlamaBackend.hardwareNoteOf(m.getId());
                if (hardwareNote != null) o.put("hardwareNote", hardwareNote);
                if (state instanceof ModelState.Unavailable) o.put("reason", ((ModelState.Unavailable) state).getReason());
                if (state instanceof ModelState.Failed) o.put("reason", ((ModelState.Failed) state).getReason());
                out.put(o);
            } catch (JSONException ignored) {
                // keys and values above are always valid
            }
        }
        return out.toString();
    }

    /** NPUs/GPUs this phone offers to llama.cpp, best first, as a JSON array. Empty means CPU only. */
    @JavascriptInterface
    public String accelerators() {
        return new JSONArray(LlamaBackend.availableAccelerators()).toString();
    }

    /** The hardware choices for this phone and the one selected, as JSON for the Studio settings. */
    @JavascriptInterface
    public String hardwareChoices() {
        String gpu = null;
        String npu = null;
        for (String name : LlamaBackend.availableAccelerators()) {
            if (name.startsWith("NPU") && npu == null) npu = name;
            else if (name.startsWith("GPU") && gpu == null) gpu = name;
        }
        String best = npu != null ? npu : gpu != null ? gpu : "CPU";
        try {
            JSONArray options = new JSONArray();
            options.put(new JSONObject().put("id", "auto").put("label", "Auto").put("available", true)
                    .put("detail", "Uses the fastest hardware that works: " + best + ". Falls back to CPU if it fails."));
            options.put(new JSONObject().put("id", "cpu").put("label", "CPU").put("available", true)
                    .put("detail", "Works on every phone. Slowest, but the most compatible."));
            options.put(new JSONObject().put("id", "gpu").put("label", "GPU").put("available", gpu != null)
                    .put("detail", gpu != null ? gpu : "Not available on this phone."));
            options.put(new JSONObject().put("id", "npu").put("label", "NPU").put("available", npu != null)
                    .put("detail", npu != null ? npu : "Not available in this build or on this phone."));
            return new JSONObject().put("selected", LlamaBackend.getHardware()).put("options", options).toString();
        } catch (JSONException e) {
            return "{}";
        }
    }

    /**
     * Chooses the hardware for on-device models: auto, cpu, gpu, or npu. Loaded models are unloaded so the next
     * message loads them on the new hardware. Returns "" on success or an error.
     */
    @JavascriptInterface
    public String setHardware(String id) {
        if (!java.util.Arrays.asList("auto", "cpu", "gpu", "npu").contains(id)) return "Unknown hardware choice.";
        settingsPrefs().edit().putString("hardware", id).apply();
        LlamaBackend.setHardware(id);
        if (!"cpu".equals(id)) LlamaBackend.forgetGpuCrashes(); // an explicit choice means "try it again"
        new Thread(() -> {
            for (ModelInfo info : ai.getModels().listBlocking()) {
                if (info.getState() instanceof ModelState.Loaded && !RemoteBackend.FORMAT.equals(info.getDescriptor().getFormat())) {
                    ai.getModels().unloadBlocking(info.getDescriptor().getId());
                }
            }
            modelsChanged();
        }, "hardware-switch").start();
        return "";
    }

    @JavascriptInterface
    public String resources() {
        ResourceSnapshot s = ai.resources();
        JSONObject o = new JSONObject();
        try {
            o.put("availableBytes", s.getAvailableMemoryBytes());
            o.put("totalBytes", s.getTotalMemoryBytes());
            o.put("lowMemory", s.getLowMemory());
            o.put("thermal", s.getThermal().name());
            o.put("batteryPercent", s.getBatteryPercent() == null ? JSONObject.NULL : s.getBatteryPercent());
        } catch (JSONException ignored) {
            // values above are always valid
        }
        return o.toString();
    }

    /**
     * This phone's specs and every catalog model rated for it: which is best, which fit, and why
     * the rest do not. Read on each call, so free RAM and storage are current.
     */
    @JavascriptInterface
    public String deviceInfo() {
        ActivityManager am = (ActivityManager) activity.getSystemService(Context.ACTIVITY_SERVICE);
        ActivityManager.MemoryInfo mem = new ActivityManager.MemoryInfo();
        am.getMemoryInfo(mem);
        long freeStorage = activity.getFilesDir().getUsableSpace();
        boolean supported = Arrays.asList(Build.SUPPORTED_ABIS).contains("arm64-v8a")
                || Arrays.asList(Build.SUPPORTED_ABIS).contains("x86_64");
        java.util.Set<String> installed = new java.util.HashSet<>();
        for (ModelInfo info : ai.getModels().listBlocking()) installed.add(info.getDescriptor().getId());

        JSONObject o = new JSONObject();
        try {
            JSONObject d = new JSONObject();
            d.put("name", deviceName());
            d.put("chip", chipName());
            d.put("cores", Runtime.getRuntime().availableProcessors());
            d.put("android", Build.VERSION.RELEASE);
            d.put("abi", Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "");
            d.put("totalRamBytes", mem.totalMem);
            d.put("availableRamBytes", mem.availMem);
            d.put("freeStorageBytes", freeStorage);
            d.put("supported", supported);
            boolean accelerated = !LlamaBackend.availableAccelerators().isEmpty();
            d.put("accelerated", accelerated);
            o.put("device", d);
            JSONArray models = new JSONArray();
            java.util.Set<String> preferred = ModelAdvisor.preferredIds(accelerated);
            for (ModelAdvisor.Assessment a : ModelAdvisor.assess(mem.totalMem, mem.availMem, freeStorage, supported, accelerated)) {
                JSONObject m = new JSONObject();
                m.put("id", a.entry.id);
                m.put("name", a.entry.name);
                m.put("sizeBytes", a.entry.sizeBytes);
                m.put("memoryBytes", a.entry.memoryBytes());
                m.put("blurb", a.entry.blurb);
                m.put("quant", a.entry.quant);
                m.put("preferred", preferred.contains(a.entry.id));
                m.put("fit", a.fit.name().toLowerCase(Locale.ROOT).replace('_', '-'));
                m.put("reason", a.reason);
                m.put("installed", installed.contains(a.entry.id));
                m.put("downloading", a.entry.id.equals(downloadingId));
                models.put(m);
            }
            o.put("models", models);
        } catch (JSONException ignored) {
            // values above are always valid
        }
        return o.toString();
    }

    /**
     * Downloads a catalog model, then registers it. One download at a time. Progress and the
     * result arrive through {@code window.tune2ai.onDownload}.
     */
    @JavascriptInterface
    public void downloadModel(String id) {
        ModelAdvisor.Entry entry = ModelAdvisor.find(id);
        if (entry == null) {
            notice("Unknown model.");
            return;
        }
        ActivityManager am = (ActivityManager) activity.getSystemService(Context.ACTIVITY_SERVICE);
        ActivityManager.MemoryInfo mem = new ActivityManager.MemoryInfo();
        am.getMemoryInfo(mem);
        long freeStorage = activity.getFilesDir().getUsableSpace();
        boolean supported = Arrays.asList(Build.SUPPORTED_ABIS).contains("arm64-v8a")
                || Arrays.asList(Build.SUPPORTED_ABIS).contains("x86_64");
        ModelAdvisor.Assessment assessment = null;
        if (ModelAdvisor.isEmbedder(entry) || ModelAdvisor.isReranker(entry)) {
            // Helper models are not in the chat catalog that assess() rates.
            assessment = ModelAdvisor.assessHelper(entry, mem.totalMem, mem.availMem, freeStorage, supported);
        } else {
            for (ModelAdvisor.Assessment candidate : ModelAdvisor.assess(
                    mem.totalMem, mem.availMem, freeStorage, supported)) {
                if (candidate.entry.id.equals(entry.id)) {
                    assessment = candidate;
                    break;
                }
            }
        }
        if (assessment == null || (assessment.fit != ModelAdvisor.Fit.BEST
                && assessment.fit != ModelAdvisor.Fit.FITS)) {
            notice(assessment == null ? "This model cannot be downloaded." : assessment.reason);
            return;
        }
        if (downloadingId != null) {
            notice("Another model is downloading. Wait for it to finish or cancel it.");
            return;
        }
        downloadingId = id;
        downloadCancelled.set(false);
        keepScreenOn(true);
        downloads.execute(() -> runDownload(entry));
    }

    @JavascriptInterface
    public void cancelDownload() {
        downloadCancelled.set(true);
    }

    /**
     * Deletes one model: stops any run using it, unloads it, deletes its file, and unregisters it. Returns the bytes
     * freed. Only files in Studio's own models folder are deleted.
     */
    private long removeModelFiles(ModelInfo target) throws IOException {
        String id = target.getDescriptor().getId();
        File file = new File(target.getDescriptor().getPath());
        if (!file.getCanonicalPath().startsWith(modelsDir.getCanonicalPath() + File.separator)) {
            throw new IOException("Studio only deletes models it stores itself.");
        }
        for (Map.Entry<String, String> run : runModels.entrySet()) {
            if (id.equals(run.getValue())) {
                Cancellable handle = running.remove(run.getKey());
                if (handle != null) handle.cancel();
            }
        }
        ai.getModels().unloadBlocking(id);
        long freed = file.length();
        if (file.exists() && !file.delete()) throw new IOException("Could not delete " + file.getName() + ".");
        new File(file.getPath() + ".partial").delete();
        ai.getModels().removeBlocking(id);
        return freed;
    }

    /**
     * Deletes one downloaded or imported model. The notice says how much storage that freed. The embedding model
     * Local intelligence is using is kept: switch to another one first.
     */
    @JavascriptInterface
    public void deleteModel(String id) {
        io.execute(() -> {
            try {
                ModelInfo target = null;
                for (ModelInfo info : ai.getModels().listBlocking()) {
                    if (info.getDescriptor().getId().equals(id)) target = info;
                }
                if (target == null || !"gguf".equals(target.getDescriptor().getFormat())) {
                    notice("That model is not stored on this phone.");
                    return;
                }
                if (id.equals(ai.getKnowledge().embeddingModel())) {
                    notice("Local intelligence is using this embedding model. Switch to another one first.");
                    return;
                }
                long freed = removeModelFiles(target);
                modelsChanged();
                notice("Deleted " + target.getDescriptor().getName() + ". Freed " + ModelAdvisor.gb(freed) + " of storage.");
            } catch (IOException | RuntimeException e) {
                notice("Could not delete the model: " + e.getMessage());
            }
        });
    }

    /**
     * Deletes every model Studio stores (downloaded and imported) plus leftover partial downloads, and says how much
     * storage that freed. Refuses while a download is running. The embedding model Local intelligence is using is
     * kept; the notice says so.
     */
    @JavascriptInterface
    public void deleteAllModels() {
        if (downloadingId != null) {
            notice("A download is in progress. Cancel it first, then delete.");
            return;
        }
        io.execute(() -> {
            String inUse = ai.getKnowledge().embeddingModel();
            long freed = 0;
            int count = 0;
            String kept = null;
            String failure = null;
            for (ModelInfo info : ai.getModels().listBlocking()) {
                ModelDescriptor d = info.getDescriptor();
                if (!"gguf".equals(d.getFormat())) continue;
                if (d.getId().equals(inUse)) {
                    kept = d.getName();
                    continue;
                }
                try {
                    freed += removeModelFiles(info);
                    count++;
                } catch (IOException | RuntimeException e) {
                    failure = e.getMessage();
                }
            }
            File[] partials = modelsDir.listFiles((dir, n) -> n.endsWith(".partial"));
            if (partials != null) {
                for (File f : partials) {
                    long size = f.length();
                    if (f.delete()) freed += size;
                }
            }
            modelsChanged();
            if (count == 0 && freed == 0 && failure == null) {
                notice(kept == null ? "There are no models to delete." : "Nothing to delete. " + kept + " is in use by Local intelligence.");
                return;
            }
            StringBuilder text = new StringBuilder();
            text.append("Deleted ").append(count).append(count == 1 ? " model" : " models")
                    .append(". Freed ").append(ModelAdvisor.gb(freed)).append(" of storage.");
            if (kept != null) text.append(" Kept ").append(kept).append(", which Local intelligence is using.");
            if (failure != null) text.append(" Some files could not be deleted: ").append(failure);
            notice(text.toString());
        });
    }

    private void runDownload(ModelAdvisor.Entry entry) {
        try {
            File file = ModelDownloader.download(entry, modelsDir, downloadCancelled,
                    (received, total) -> downloadEvent(entry.id, "running", received, total, null));
            if (!isGguf(file)) {
                file.delete();
                throw new IOException("The downloaded file is not a valid GGUF model");
            }
            ai.getModels().registerBlocking(descriptorFor(file));
            downloadingId = null;
            modelsChanged();
            downloadEvent(entry.id, "done", entry.sizeBytes, entry.sizeBytes, null);
            notice(entry.name + " is ready.");
            if (ModelAdvisor.isEmbedder(entry)) useEmbedder(entry.id); // switch to it and embed existing documents
            if (ModelAdvisor.isReranker(entry)) useReranker(entry.id); // nothing to re-index: used from the next question
        } catch (ModelDownloader.CancelledException e) {
            downloadingId = null;
            downloadEvent(entry.id, "cancelled", 0, entry.sizeBytes, null);
        } catch (IOException | RuntimeException e) {
            downloadingId = null;
            String message = e.getMessage() == null ? "Check the connection and try again." : e.getMessage();
            downloadEvent(entry.id, "failed", 0, entry.sizeBytes, message);
            notice("Download failed: " + message);
        } finally {
            keepScreenOn(false);
        }
    }

    private void downloadEvent(String id, String state, long received, long total, String message) {
        JSONObject o = new JSONObject();
        try {
            o.put("id", id);
            o.put("state", state);
            o.put("received", received);
            o.put("total", total);
            if (message != null) o.put("message", message);
        } catch (JSONException ignored) {
            // values above are always valid
        }
        callJs("window.tune2ai && window.tune2ai.onDownload && window.tune2ai.onDownload(" + o + ")");
    }

    /** A multi-hundred-MB download stalls if the phone sleeps; keep the screen on while it runs. */
    private void keepScreenOn(boolean on) {
        activity.runOnUiThread(() -> {
            if (on) activity.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            else activity.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        });
    }

    private static String deviceName() {
        String maker = Build.MANUFACTURER == null ? "" : Build.MANUFACTURER;
        String model = Build.MODEL == null ? "" : Build.MODEL;
        if (model.toLowerCase(Locale.ROOT).startsWith(maker.toLowerCase(Locale.ROOT))) return model;
        return maker.isEmpty() ? model : Character.toUpperCase(maker.charAt(0)) + maker.substring(1) + " " + model;
    }

    private static String chipName() {
        if (Build.VERSION.SDK_INT >= 31 && Build.SOC_MODEL != null && !Build.SOC_MODEL.equals(Build.UNKNOWN)) {
            String maker = Build.SOC_MANUFACTURER == null || Build.SOC_MANUFACTURER.equals(Build.UNKNOWN) ? "" : Build.SOC_MANUFACTURER + " ";
            return maker + Build.SOC_MODEL;
        }
        return Build.HARDWARE == null ? "" : Build.HARDWARE;
    }

    // ---------- Sources tab: the knowledge index (RAG) ----------

    /** Everything the Sources tab shows: switch state, search mode, folders, documents, progress. */
    @JavascriptInterface
    public String knowledgeStatus() {
        JSONObject o = new JSONObject();
        try {
            o.put("enabled", ai.getKnowledge().getEnabled());
            o.put("passagesPerAnswer", ai.getKnowledge().getPassagesPerAnswer());
            o.put("minSimilarity", ai.getKnowledge().getMinSimilarity());
            String chunking = ai.getKnowledge().getChunking().getId();
            o.put("chunking", chunking);
            o.put("neighbors", ai.getKnowledge().getIncludeNeighbors());
            o.put("documentsOnly", ai.getKnowledge().getDocumentsOnly());
            o.put("fillContext", ai.getKnowledge().getFillContext());
            o.put("backgroundSync", BackgroundSync.enabled(activity));
            o.put("contextWindow", settingsPrefs().getInt("contextWindow", 0));
            o.put("ocr", connector.ocrEnabled());
            o.put("answerDetail", ai.getKnowledge().getAnswerDetail().getId());
            int stale = 0;
            for (com.tune2ai.sdk.api.KnowledgeSource src : ai.getKnowledge().sourcesBlocking()) {
                String used = src.getMetadata().get("chunking");
                if (!chunking.equals(used == null ? "smart" : used)) stale++;
            }
            o.put("staleChunks", stale);
            String model = ai.getKnowledge().embeddingModel();
            o.put("embeddingModel", model == null ? JSONObject.NULL : model);
            // Every offline embedding model: installed or not, which one is active, which one suits this phone.
            java.util.Set<String> installed = new java.util.HashSet<>();
            for (ModelInfo info : ai.getModels().listBlocking()) installed.add(info.getDescriptor().getId());
            ActivityManager.MemoryInfo mem = new ActivityManager.MemoryInfo();
            ((ActivityManager) activity.getSystemService(Context.ACTIVITY_SERVICE)).getMemoryInfo(mem);
            ModelAdvisor.Entry recommended = ModelAdvisor.recommendedEmbedder(mem.totalMem);
            JSONArray embedders = new JSONArray();
            for (ModelAdvisor.Entry e : ModelAdvisor.EMBEDDERS) {
                embedders.put(new JSONObject().put("id", e.id).put("name", e.name).put("blurb", e.blurb).put("sizeBytes", e.sizeBytes)
                        .put("installed", installed.contains(e.id)).put("active", e.id.equals(model))
                        .put("downloading", e.id.equals(downloadingId)).put("recommended", e == recommended));
            }
            o.put("embedders", embedders);
            // Offline rerankers: installed or not, which one answers questions now.
            String rerankModel = ai.getKnowledge().rerankModel();
            ModelAdvisor.Entry recommendedReranker = ModelAdvisor.recommendedReranker(mem.totalMem);
            JSONArray rerankers = new JSONArray();
            for (ModelAdvisor.Entry e : ModelAdvisor.RERANKERS) {
                rerankers.put(new JSONObject().put("id", e.id).put("name", e.name).put("blurb", e.blurb).put("sizeBytes", e.sizeBytes)
                        .put("installed", installed.contains(e.id)).put("active", e.id.equals(rerankModel))
                        .put("downloading", e.id.equals(downloadingId)).put("recommended", e == recommendedReranker));
            }
            o.put("rerankers", rerankers);
            o.put("rerank", ai.getKnowledge().getRerank());
            // Kept for older pages: the first embedder.
            o.put("embedder", new JSONObject().put("id", ModelAdvisor.EMBEDDER.id).put("name", ModelAdvisor.EMBEDDER.name)
                    .put("sizeBytes", ModelAdvisor.EMBEDDER.sizeBytes).put("installed", model != null)
                    .put("downloading", ModelAdvisor.EMBEDDER.id.equals(downloadingId)));
            o.put("indexing", indexing == null ? JSONObject.NULL : indexing);

            java.util.List<com.tune2ai.sdk.api.KnowledgeSource> sources = ai.getKnowledge().sourcesBlocking();
            JSONArray folders = new JSONArray();
            for (String uri : connector.folders()) {
                int files = 0;
                for (com.tune2ai.sdk.api.KnowledgeSource src : sources) if (uri.equals(src.getMetadata().get("folder"))) files++;
                folders.put(new JSONObject().put("uri", uri).put("name", KnowledgeConnector.folderName(Uri.parse(uri))).put("files", files));
            }
            o.put("folders", folders);
            JSONArray list = new JSONArray();
            for (com.tune2ai.sdk.api.KnowledgeSource src : sources) {
                Map<String, String> meta = src.getMetadata();
                if (meta.containsKey("connector")) continue;
                list.put(new JSONObject()
                        .put("id", src.getId())
                        .put("name", src.getName())
                        .put("kind", meta.containsKey("kind") ? meta.get("kind") : "file")
                        .put("path", meta.containsKey("path") ? meta.get("path") : "")
                        .put("inFolder", meta.containsKey("folder"))
                        .put("chunks", src.getChunks())
                        .put("characters", src.getCharacters())
                        .put("addedAt", src.getAddedAtMillis())
                        .put("format", meta.containsKey("format") ? meta.get("format") : "")
                        .put("units", meta.containsKey("units") ? meta.get("units") : "")
                        .put("ocr", meta.containsKey("ocr") ? meta.get("ocr") : "")
                        .put("version", meta.containsKey("version") ? meta.get("version") : "1")
                        .put("status", meta.containsKey("status") ? meta.get("status") : "indexed")
                        .put("warnings", meta.containsKey("warnings") ? meta.get("warnings") : "")
                        .put("smart", src.getEmbeddingModel() != null));
            }
            o.put("sources", list);
            o.put("total", sources.size());
            o.put("pdf", KnowledgeConnector.pdfSupported());
        } catch (JSONException ignored) {
            // values above are always valid
        }
        return o.toString();
    }

    @JavascriptInterface
    public void setKnowledgeEnabled(boolean enabled) {
        ai.getKnowledge().setEnabled(enabled);
        activity.getSharedPreferences("knowledge", Activity.MODE_PRIVATE).edit().putBoolean("enabled", enabled).apply();
    }

    /**
     * Retrieval tuning from the Sources tab: how many passages a request includes, and the
     * similarity floor for meaning-based matches. Kept across restarts.
     */
    @JavascriptInterface
    public void setKnowledgeTuning(int passages, double minSimilarity) {
        ai.getKnowledge().setPassagesPerAnswer(passages);
        ai.getKnowledge().setMinSimilarity((float) minSimilarity);
        activity.getSharedPreferences("knowledge", Activity.MODE_PRIVATE).edit()
                .putInt("passages", ai.getKnowledge().getPassagesPerAnswer())
                .putFloat("minSimilarity", ai.getKnowledge().getMinSimilarity())
                .apply();
    }

    /** The passage behind a citation, e.g. "Lisbon trip.md#2-3", as {source, section, text}; "null" if gone. */
    @JavascriptInterface
    public String knowledgePassage(String ref) {
        com.tune2ai.sdk.api.RetrievedChunk c = ai.getKnowledge().passageBlocking(ref);
        if (c == null) return "null";
        try {
            return new JSONObject().put("source", c.getSourceName())
                    .put("section", c.getSection() == null ? "" : c.getSection())
                    .put("text", c.getText()).toString();
        } catch (JSONException e) {
            return "null";
        }
    }

    // ---------- Connections tab ----------

    /** Every connection with its access, on/off state, last sync, and how many documents it indexed. */
    @JavascriptInterface
    public String connectionsStatus() {
        JSONObject o = new JSONObject();
        try {
            Map<String, Integer> counts = connections.counts();
            int storageFiles = 0;
            for (com.tune2ai.sdk.api.KnowledgeSource src : ai.getKnowledge().sourcesBlocking()) {
                if (KnowledgeConnector.STORAGE_SCOPE.equals(src.getMetadata().get("folder"))) storageFiles++;
            }
            JSONArray list = new JSONArray();
            for (Connections.Spec spec : Connections.ALL) {
                int items = spec.id.equals("storage") ? storageFiles : counts.getOrDefault(spec.id, 0);
                list.put(new JSONObject()
                        .put("id", spec.id).put("name", spec.name).put("description", spec.description)
                        .put("icon", spec.icon).put("group", spec.group)
                        .put("available", connections.available(spec))
                        .put("granted", connections.granted(spec))
                        .put("enabled", connections.enabled(spec.id))
                        .put("settings", connections.runtimePermissions(spec) == null)
                        .put("lastSync", connections.lastSync(spec.id))
                        .put("items", items));
            }
            o.put("connections", list);
            o.put("indexing", indexing == null ? JSONObject.NULL : indexing);
            o.put("sdk", Build.VERSION.SDK_INT);
        } catch (JSONException ignored) {
            // values above are always valid
        }
        return o.toString();
    }

    /** Turns a connection on: asks for access if needed, then indexes its data. */
    @JavascriptInterface
    public void connect(String id) {
        Connections.Spec spec = Connections.spec(id);
        if (spec == null) return;
        if (!connections.available(spec)) {
            notice(spec.name + " is only in the full build of Studio (install it with adb). Play Protect blocks it in sideloaded apps.");
            return;
        }
        if (connections.granted(spec)) {
            connections.setEnabled(id, true);
            syncConnection(id);
            return;
        }
        pendingConnect = id;
        String[] perms = connections.runtimePermissions(spec);
        activity.runOnUiThread(() -> {
            if (perms != null) {
                activity.requestPermissions(perms, CONNECT_REQUEST);
            } else {
                try {
                    activity.startActivity(connections.settingsIntent(spec));
                } catch (android.content.ActivityNotFoundException e) {
                    activity.startActivity(new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:" + activity.getPackageName())));
                }
                notice(id.equals("storage") ? "Turn on \"Allow access to manage all files\" for Tune2AI Studio, then come back."
                        : "Turn on notification access for Tune2AI Studio, then come back. If it is greyed out: App info → ⋮ → Allow restricted settings.");
            }
        });
    }

    /** Turns a connection off and deletes what it indexed. */
    @JavascriptInterface
    public void disconnect(String id) {
        Connections.Spec spec = Connections.spec(id);
        if (spec == null) return;
        indexer.execute(() -> {
            connections.disconnect(spec);
            notice(spec.name + " disconnected. Its data was removed from the index.");
            connectionsChanged();
        });
    }

    @JavascriptInterface
    public void syncConnection(String id) {
        Connections.Spec spec = Connections.spec(id);
        if (spec == null) return;
        runIndexing("Syncing " + spec.name.toLowerCase(Locale.ROOT), p -> connections.sync(spec, p));
    }

    /** Opens this app's system settings, to grant or revoke a permission by hand. */
    @JavascriptInterface
    public void openAppSettings() {
        activity.runOnUiThread(() -> activity.startActivity(new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:" + activity.getPackageName()))));
    }

    void onPermissionsResult(int requestCode, String[] permissions, int[] results) {
        if (requestCode != CONNECT_REQUEST || pendingConnect == null) return;
        String id = pendingConnect;
        pendingConnect = null;
        Connections.Spec spec = Connections.spec(id);
        if (spec != null && connections.granted(spec)) {
            connections.setEnabled(id, true);
            syncConnection(id);
        } else if (spec != null) {
            notice("Permission not granted, so " + spec.name.toLowerCase(Locale.ROOT) + " stays disconnected.");
        }
        connectionsChanged();
    }

    /** Back from system settings: finish a connection that was waiting for special access. */
    void onResume() {
        String id = pendingConnect;
        Connections.Spec spec = id == null ? null : Connections.spec(id);
        if (spec != null && connections.runtimePermissions(spec) == null) {
            pendingConnect = null;
            if (connections.granted(spec)) {
                connections.setEnabled(id, true);
                syncConnection(id);
            }
        }
        connectionsChanged();
    }

    private void syncDueConnections() {
        for (Connections.Spec spec : connections.dueForSync()) syncConnection(spec.id);
    }

    private void connectionsChanged() {
        callJs("window.tune2ai && window.tune2ai.onConnectionsChanged && window.tune2ai.onConnectionsChanged()");
    }

    /** Opens the system folder picker; every readable file in the folder gets indexed. */
    @JavascriptInterface
    public void addKnowledgeFolder() {
        activity.runOnUiThread(() -> activity.startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION), FOLDER_REQUEST));
    }

    @JavascriptInterface
    public void addKnowledgeFiles() {
        activity.runOnUiThread(() -> activity.startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*")
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION), FILES_REQUEST));
    }

    void onKnowledgeResult(int requestCode, int resultCode, Intent data) {
        if (resultCode != Activity.RESULT_OK || data == null) return;
        if (requestCode == FOLDER_REQUEST && data.getData() != null) {
            Uri tree = data.getData();
            runIndexing("Indexing " + KnowledgeConnector.folderName(tree), p -> connector.addFolder(tree, p));
        } else if (requestCode == FILES_REQUEST) {
            java.util.List<Uri> uris = urisOf(data);
            if (!uris.isEmpty()) runIndexing("Indexing files", p -> connector.addFiles(uris, true, "file", p));
        }
    }

    private volatile boolean openSourcesOnLoad;

    /** True once after a share arrived before the page was ready: the page then opens the Sources tab. */
    @JavascriptInterface
    public boolean takeOpenSources() {
        boolean open = openSourcesOnLoad;
        openSourcesOnLoad = false;
        return open;
    }

    /** Text or files shared to Studio from another app (Share → Tune2AI Studio). */
    @SuppressWarnings("deprecation") // typed getParcelable* overloads need API 33
    void onShare(Intent intent) {
        String action = intent.getAction();
        if (!Intent.ACTION_SEND.equals(action) && !Intent.ACTION_SEND_MULTIPLE.equals(action)) return;
        java.util.List<Uri> uris = new java.util.ArrayList<>();
        if (Intent.ACTION_SEND_MULTIPLE.equals(action)) {
            java.util.ArrayList<Uri> many = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (many != null) uris.addAll(many);
        } else {
            Uri one = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (one != null) uris.add(one);
        }
        CharSequence text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT);
        String subject = intent.getStringExtra(Intent.EXTRA_SUBJECT);
        openSourcesOnLoad = true;
        callJs("window.tune2ai && window.tune2ai.onOpenSources && window.tune2ai.onOpenSources()");
        if (!uris.isEmpty()) {
            runIndexing("Adding shared files", p -> connector.addFiles(uris, false, "shared", p));
        } else if (text != null && text.toString().trim().length() > 0) {
            runIndexing("Adding shared text", p -> {
                KnowledgeConnector.Summary s = new KnowledgeConnector.Summary();
                connector.addNote(subject, text.toString(), "shared");
                s.added = 1;
                return s;
            });
        }
    }

    @JavascriptInterface
    public void addKnowledgeNote(String title, String text) {
        if (text == null || text.trim().isEmpty()) {
            notice("Write something first.");
            return;
        }
        runIndexing("Adding note", p -> {
            KnowledgeConnector.Summary s = new KnowledgeConnector.Summary();
            connector.addNote(title, text, "note");
            s.added = 1;
            return s;
        });
    }

    @JavascriptInterface
    public void removeKnowledgeSource(String id) {
        indexer.execute(() -> {
            ai.getKnowledge().removeBlocking(id);
            knowledgeChanged();
        });
    }

    @JavascriptInterface
    public void removeKnowledgeFolder(String uri) {
        indexer.execute(() -> {
            connector.removeFolder(uri);
            knowledgeChanged();
        });
    }

    @JavascriptInterface
    public void refreshKnowledge() {
        runIndexing("Checking folders for changes", connector::refreshFolders);
    }

    /** Best matches for a test query, as the model would receive them. */
    @JavascriptInterface
    public String searchKnowledge(String query) {
        JSONArray out = new JSONArray();
        try {
            for (com.tune2ai.sdk.api.RetrievedChunk c : ai.getKnowledge().searchBlocking(query, ai.getKnowledge().getPassagesPerAnswer())) {
                out.put(new JSONObject().put("source", c.getSourceName()).put("index", c.getIndex() + 1)
                        .put("ref", c.getRef()).put("section", c.getSection() == null ? "" : c.getSection())
                        .put("text", c.getText()).put("score", c.getScore()).put("smart", c.getByEmbedding()));
            }
        } catch (JSONException | RuntimeException e) {
            notice("Search failed: " + e.getMessage());
        }
        return out.toString();
    }

    private void reindexKnowledge() {
        runIndexing("Upgrading search", p -> {
            KnowledgeConnector.Summary s = new KnowledgeConnector.Summary();
            s.added = ai.getKnowledge().reindexBlocking((done, total) -> p.update(done, total, ""));
            return s;
        });
    }

    private interface IndexJob {
        KnowledgeConnector.Summary run(KnowledgeConnector.Progress progress) throws Exception;
    }

    /** Runs one indexing job at a time, reporting progress to the Sources tab. */
    private void runIndexing(String label, IndexJob job) {
        indexer.execute(() -> {
            // Indexing (and embedding) must not slow down chat: low priority, and it pauses between
            // files while a reply is being generated.
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
            keepScreenOn(true);
            BackgroundSync.LOCK.lock(); // the background worker waits its turn
            try {
                KnowledgeConnector.Summary s = job.run((done, total, current) -> {
                    waitWhileChatting();
                    try {
                        indexing = new JSONObject().put("label", label).put("done", done).put("total", total).put("current", current);
                    } catch (JSONException ignored) {
                        // values above are always valid
                    }
                    knowledgeChanged();
                    connectionsChanged();
                });
                StringBuilder msg = new StringBuilder();
                if (s.added == 0 && s.unchanged == 0 && s.skipped == 0 && s.failed == 0 && s.pdfSkipped == 0) {
                    msg.append("No files found there");
                } else {
                    msg.append(s.added == 1 ? "Added 1 document" : "Added " + s.added + " documents");
                }
                if (s.unchanged > 0) msg.append(", ").append(s.unchanged).append(" unchanged");
                if (s.skipped > 0) msg.append(", skipped ").append(s.skipped).append(" (not a supported document, empty, or too large)");
                if (s.warnings > 0) msg.append(", ").append(s.warnings).append(" partly read");
                if (s.pdfSkipped > 0) msg.append(", skipped ").append(s.pdfSkipped).append(" PDFs (reading PDFs needs Android 15)");
                if (s.failed > 0) msg.append(", ").append(s.failed).append(" could not be read");
                notice(msg + ".");
                for (String note : s.notes) notice(note);
                if (s.lastError != null) notice(s.lastError);
            } catch (Exception e) {
                notice("Indexing failed: " + e.getMessage());
            } finally {
                BackgroundSync.LOCK.unlock();
                indexing = null;
                keepScreenOn(false);
                knowledgeChanged();
                connectionsChanged();
            }
        });
    }

    private void waitWhileChatting() {
        try {
            while (!running.isEmpty()) Thread.sleep(250);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static java.util.List<Uri> urisOf(Intent data) {
        java.util.List<Uri> uris = new java.util.ArrayList<>();
        if (data.getClipData() != null) {
            for (int i = 0; i < data.getClipData().getItemCount(); i++) uris.add(data.getClipData().getItemAt(i).getUri());
        } else if (data.getData() != null) {
            uris.add(data.getData());
        }
        return uris;
    }

    private void knowledgeChanged() {
        callJs("window.tune2ai && window.tune2ai.onKnowledgeChanged && window.tune2ai.onKnowledgeChanged()");
    }

    /** Opens the system file picker for a .gguf model. */
    @JavascriptInterface
    public void importModel() {
        activity.runOnUiThread(() -> {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("*/*");
            activity.startActivityForResult(intent, IMPORT_REQUEST);
        });
    }

    void onImportResult(int resultCode, Intent data) {
        if (resultCode != Activity.RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        notice("Importing model…");
        io.execute(() -> importFrom(uri));
    }

    private void importFrom(Uri uri) {
        String name = displayName(uri);
        if (!name.toLowerCase(Locale.ROOT).endsWith(".gguf")) {
            notice("Pick a .gguf model file. \"" + name + "\" is not one.");
            return;
        }
        File target = new File(modelsDir, name);
        File partial = new File(modelsDir, name + ".partial");
        modelsDir.mkdirs();
        try (InputStream in = activity.getContentResolver().openInputStream(uri);
             OutputStream out = new FileOutputStream(partial)) {
            if (in == null) throw new IOException("The file could not be opened");
            byte[] buffer = new byte[1 << 16];
            for (int n; (n = in.read(buffer)) > 0; ) out.write(buffer, 0, n);
        } catch (IOException e) {
            partial.delete();
            notice("Import failed: " + e.getMessage());
            return;
        }
        if (!isGguf(partial) || !partial.renameTo(target)) {
            partial.delete();
            notice("\"" + name + "\" is not a valid GGUF model.");
            return;
        }
        ai.getModels().registerBlocking(descriptorFor(target));
        notice("Imported " + name + ".");
        modelsChanged();
    }

    /** Registers .gguf files already in app storage (imported earlier, or copied in with adb run-as). */
    private void registerModelsInStorage() {
        File[] files = modelsDir.listFiles((dir, n) -> n.toLowerCase(Locale.ROOT).endsWith(".gguf"));
        if (files == null) return;
        java.util.Set<String> known = new java.util.HashSet<>();
        for (ModelInfo info : ai.getModels().listBlocking()) known.add(info.getDescriptor().getId());
        boolean added = false;
        for (File f : files) {
            ModelDescriptor d = descriptorFor(f);
            if (!known.contains(d.getId()) && isGguf(f)) {
                ai.getModels().registerBlocking(d);
                added = true;
            }
        }
        if (added) modelsChanged();
        refreshContextWindows();
    }

    /** Context window for a chat model file: the setting if the user chose one, else sized to the model and this phone's RAM. */
    private int chatContext(File file) {
        int chosen = settingsPrefs().getInt("contextWindow", 0);
        int window = chosen > 0 ? chosen : ModelAdvisor.contextFor(file.length(), ai.resources().getTotalMemoryBytes());
        // Never more than the model was trained for (SmolLM2: 8192): the budget must match what llama.cpp will load.
        int trained = LlamaBackend.trainedContext(file.getPath());
        return trained > 0 ? Math.min(window, trained) : window;
    }

    /**
     * Brings registered chat models to the window {@link #chatContext} gives them. A model that is loaded keeps the
     * window it was loaded with until it is unloaded, so it is left for the next time this runs.
     */
    private void refreshContextWindows() {
        boolean changed = false;
        for (ModelInfo info : ai.getModels().listBlocking()) {
            ModelDescriptor d = info.getDescriptor();
            if (!d.getTasks().contains(Task.CHAT) || !"gguf".equals(d.getFormat())) continue;
            if (info.getState() instanceof com.tune2ai.sdk.api.ModelState.Loaded || info.getState() instanceof com.tune2ai.sdk.api.ModelState.Loading) continue;
            File file = new File(d.getPath());
            if (!file.isFile()) continue;
            ModelDescriptor fresh = descriptorFor(file);
            if (fresh.getContextLength() != d.getContextLength()) {
                ai.getModels().registerBlocking(fresh);
                changed = true;
            }
        }
        if (changed) modelsChanged();
    }

    /** Context window in tokens: 0 = automatic (sized to each model and this phone), else 4096, 8192, 16384 or 32768. */
    @JavascriptInterface
    public void setContextWindow(int tokens) {
        boolean valid = tokens == 0;
        for (int step : ModelAdvisor.CONTEXT_STEPS) valid |= tokens == step;
        if (!valid) return;
        settingsPrefs().edit().putInt("contextWindow", tokens).apply();
        io.execute(() -> {
            refreshContextWindows();
            notice("Context window set. A model that is loaded now uses it after it is unloaded or Studio restarts.");
        });
    }

    private ModelDescriptor descriptorFor(File file) {
        String base = file.getName().substring(0, file.getName().length() - ".gguf".length());
        String id = base.toLowerCase(Locale.ROOT);
        ModelAdvisor.Entry known = ModelAdvisor.find(id); // downloaded from the catalog: use its tidy name
        boolean embedder = known != null && ModelAdvisor.isEmbedder(known);
        boolean reranker = known != null && ModelAdvisor.isReranker(known);
        int context = embedder ? ModelAdvisor.embedderContext(known) : reranker ? ModelAdvisor.rerankerContext(known) : chatContext(file);
        return new ModelDescriptor(
                id,
                known != null ? known.name : base.replace('-', ' ').replace('_', ' '),
                "gguf",
                file.getPath(),
                LlamaBackend.estimateMemoryBytes(file, context),
                context,
                Collections.singleton(embedder ? Task.EMBEDDING : reranker ? Task.RERANK : Task.CHAT),
                Collections.emptySet(),
                "1");
    }

    /** Request id -> model id the page asked for ("" = default, "remote" = remote backend), to report the hardware used. */
    private final java.util.Map<String, Integer> replyLimits = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Map<String, String> runModels = new java.util.concurrent.ConcurrentHashMap<>();

    /** "NPU (Hexagon, HTP)", "GPU (…)", "CPU" or "Remote" for a finished request; null when unknown. */
    private String hardwareUsed(String requestId) {
        String model = runModels.remove(requestId);
        if (model == null) return null;
        if ("remote".equals(model)) return "Remote";
        if (!model.isEmpty()) return LlamaBackend.hardwareOf(model);
        for (ModelInfo info : ai.getModels().listBlocking()) { // default model: the loaded chat model
            if (info.getState() instanceof ModelState.Loaded && info.getDescriptor().getTasks().contains(Task.CHAT)) {
                String h = LlamaBackend.hardwareOf(info.getDescriptor().getId());
                if (h != null) return h;
            }
        }
        return null;
    }

    private void deliver(String id, Tune2AIEvent event) {
        JSONObject o = new JSONObject();
        try {
            o.put("id", id);
            o.put("requestId", event.getRequestId().getValue());
            if (event instanceof Tune2AIEvent.Progress) {
                Tune2AIEvent.Progress p = (Tune2AIEvent.Progress) event;
                o.put("type", "progress");
                o.put("stage", p.getStage().name());
                o.put("detail", p.getDetail());
                o.put("sources", new JSONArray(p.getSources()));
            } else if (event instanceof Tune2AIEvent.TextDelta) {
                o.put("type", "delta");
                o.put("text", ((Tune2AIEvent.TextDelta) event).getText());
            } else if (event instanceof Tune2AIEvent.Completed) {
                Tune2AIEvent.Completed c = (Tune2AIEvent.Completed) event;
                o.put("type", "completed");
                o.put("tokens", c.getUsage().getOutputTokens());
                o.put("firstTokenMillis", c.getUsage().getFirstTokenMillis() == null ? JSONObject.NULL : c.getUsage().getFirstTokenMillis());
                o.put("totalMillis", c.getUsage().getTotalMillis());
                Integer limit = replyLimits.get(id);
                if (limit != null) o.put("limit", limit); // lets the page tell a reply cut at the limit from one that ended
                String hw = hardwareUsed(id);
                if (hw != null) o.put("hardware", hw);
            } else if (event instanceof Tune2AIEvent.Cancelled) {
                o.put("type", "cancelled");
            } else if (event instanceof Tune2AIEvent.Failed) {
                Tune2AIEvent.Failed f = (Tune2AIEvent.Failed) event;
                o.put("type", "failed");
                o.put("category", f.getError().getCategory().name());
                o.put("message", f.getError().getMessage());
            } else {
                return;
            }
        } catch (JSONException e) {
            return;
        }
        if (event instanceof Tune2AIEvent.Terminal) {
            replyLimits.remove(id);
            running.remove(id);
            modelsChanged(); // load state may have changed
        }
        callJs("window.tune2ai && window.tune2ai.onEvent(" + o + ")");
    }

    private void notice(String text) {
        callJs("window.tune2ai && window.tune2ai.onNotice(" + JSONObject.quote(text) + ")");
    }

    private void modelsChanged() {
        callJs("window.tune2ai && window.tune2ai.onModelsChanged()");
    }

    private void callJs(String script) {
        webView.post(() -> webView.evaluateJavascript(script, null));
    }

    private String displayName(Uri uri) {
        try (Cursor c = activity.getContentResolver().query(uri, new String[] {OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) return c.getString(0);
        } catch (RuntimeException ignored) {
            // fall back to the URI's last segment
        }
        String last = uri.getLastPathSegment();
        return last == null ? "model.gguf" : new File(last).getName();
    }

    private static boolean isGguf(File file) {
        byte[] magic = new byte[4];
        try (InputStream in = new FileInputStream(file)) {
            return in.read(magic) == 4 && magic[0] == 'G' && magic[1] == 'G' && magic[2] == 'U' && magic[3] == 'F';
        } catch (IOException e) {
            return false;
        }
    }

    void close() {
        for (Cancellable handle : running.values()) handle.cancel();
        downloadCancelled.set(true); // the .partial file stays and resumes next time
        indexer.shutdownNow();
        downloads.shutdownNow();
        io.shutdownNow();
    }
}

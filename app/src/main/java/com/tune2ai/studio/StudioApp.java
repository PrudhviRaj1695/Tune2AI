package com.tune2ai.studio;

import android.app.Application;

import com.tune2ai.sdk.Tune2AI;
import com.tune2ai.sdk.llama.LlamaBackend;
import com.tune2ai.sdk.remote.RemoteBackend;
import com.tune2ai.sdk.services.prompt.PromptTemplate;

import java.util.Collections;

/**
 * Owns the one {@link Tune2AI} instance for the whole process. The Activity and the background sync worker both
 * use it, so they share one knowledge index: a file the worker indexes is found by the next question without a
 * restart. The instance lives as long as the process; Android ends the process when it needs the memory.
 */
public final class StudioApp extends Application {
    final PhoneContextSource phone = new PhoneContextSource();
    final RemoteSettings remote = new RemoteSettings();
    private Tune2AI ai;

    @Override
    public void onCreate() {
        super.onCreate();
        BackgroundSync.schedule(this);
    }

    /** The shared SDK instance, created on first use. */
    synchronized Tune2AI ai() {
        if (ai == null) {
            ai = new Tune2AI.Builder(this)
                    .addBackend(new LlamaBackend(LlamaBackend.defaultThreads(), true, getFilesDir()))
                    .addBackend(new RemoteBackend(() -> remote.baseUrl, () -> remote.apiKey, "remote", true,
                            15_000, 60_000, () -> remote.provider))
                    // v7: asks for Markdown structure (Studio renders it) and knows the date, so questions about
                    // "today" or "next Friday" over calendar and message sources make sense.
                    .addPromptTemplate(new PromptTemplate("helpful-assistant", 8, MainActivity.SYSTEM_PROMPT, Collections.singleton("today")))
                    .defaultPromptTemplate("helpful-assistant")
                    // Live messages, calls, calendar, and notifications for questions about them.
                    .addContextSource(phone)
                    // Context in the latest message: the conversation prefix stays cached between turns.
                    .contextInLatestMessage(true)
                    .build();
        }
        return ai;
    }

    static StudioApp of(android.content.Context context) {
        return (StudioApp) context.getApplicationContext();
    }
}

package com.tune2ai.studio;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

/**
 * The periodic job behind {@link BackgroundSync}: re-reads every connected folder and every connection that is on,
 * permitted and due, into the same knowledge index the app uses. Does nothing while the user is indexing on the
 * screen. If Android stops the job, it stops between files and asks to run again.
 */
public final class SyncWorker extends Worker {
    private static final class Stopped extends RuntimeException { }

    public SyncWorker(@NonNull Context context, @NonNull WorkerParameters params) {
        super(context, params);
    }

    @NonNull
    @Override
    public Result doWork() {
        if (!BackgroundSync.enabled(getApplicationContext())) return Result.success();
        if (!BackgroundSync.LOCK.tryLock()) return Result.success(); // the app is indexing right now
        try {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
            StudioApp app = StudioApp.of(getApplicationContext());
            KnowledgeConnector files = new KnowledgeConnector(app, app.ai().getKnowledge());
            Connections connections = new Connections(app, app.ai().getKnowledge(), files);
            KnowledgeConnector.Progress progress = (done, total, current) -> {
                if (isStopped()) throw new Stopped();
            };
            files.refreshFolders(progress);
            for (Connections.Spec spec : connections.dueForSync()) connections.sync(spec, progress);
            return Result.success();
        } catch (Stopped e) {
            return Result.retry();
        } catch (RuntimeException e) {
            return Result.retry();
        } finally {
            BackgroundSync.LOCK.unlock();
        }
    }
}

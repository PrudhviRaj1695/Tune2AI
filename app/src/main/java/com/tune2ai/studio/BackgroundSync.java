package com.tune2ai.studio;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.work.Constraints;
import androidx.work.ExistingPeriodicWorkPolicy;
import androidx.work.PeriodicWorkRequest;
import androidx.work.WorkManager;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Keeps the knowledge index up to date while Studio is closed: a periodic job re-reads connected folders and
 * due connections (see {@link SyncWorker}). Runs only on a charger-friendly schedule: battery not low. A run that
 * Android stops part-way is safe, because unchanged files are skipped by checksum on the next run.
 */
final class BackgroundSync {
    private static final String WORK = "knowledge-sync";
    private static final String PREFS = "knowledge";
    private static final String KEY = "backgroundSync";
    static final long EVERY_HOURS = 6;

    /** One indexing job at a time, whether it comes from the screen or from the worker. */
    static final ReentrantLock LOCK = new ReentrantLock();

    private BackgroundSync() { }

    static boolean enabled(Context context) {
        return prefs(context).getBoolean(KEY, true);
    }

    static void setEnabled(Context context, boolean on) {
        prefs(context).edit().putBoolean(KEY, on).apply();
        schedule(context);
    }

    /** Enqueues the periodic job (kept if already queued), or cancels it when the setting is off. */
    static void schedule(Context context) {
        try {
            WorkManager work = WorkManager.getInstance(context.getApplicationContext());
            if (!enabled(context)) {
                work.cancelUniqueWork(WORK);
                return;
            }
            PeriodicWorkRequest request = new PeriodicWorkRequest.Builder(SyncWorker.class, EVERY_HOURS, TimeUnit.HOURS)
                    .setConstraints(new Constraints.Builder().setRequiresBatteryNotLow(true).build())
                    .build();
            work.enqueueUniquePeriodicWork(WORK, ExistingPeriodicWorkPolicy.KEEP, request);
        } catch (RuntimeException e) {
            // Background sync is a convenience: a scheduling failure must never stop the app starting.
        }
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}

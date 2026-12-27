package ru.tverbus.arrivals;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.database.sqlite.SQLiteException;
import android.os.PersistableBundle;

import org.json.JSONException;

import java.io.IOException;
import java.time.LocalDate;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/** One resumable, user-initiated download. Each platform/date is committed independently. */
public final class ScheduleDownload extends JobService {
    private static final int CITY_JOB = 412;
    private static final String FROM = "start";
    private static final String DAYS = "days";
    private static final String REGIONAL = "includeRegional";
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private Future<?> download;

    static JobInfo pending(Context context) {
        return context.getSystemService(JobScheduler.class).getPendingJob(CITY_JOB);
    }

    static boolean includesSuburbs(JobInfo job) {
        return job.getExtras().getBoolean(REGIONAL, false);
    }

    static boolean start(Context context, int days, boolean wifiOnly, boolean regional) {
        PersistableBundle extras = new PersistableBundle();
        extras.putLong(FROM, ScheduleStore.today().toEpochDay());
        extras.putInt(DAYS, days);
        extras.putBoolean(REGIONAL, regional);
        JobInfo job = new JobInfo.Builder(CITY_JOB, new ComponentName(context, ScheduleDownload.class))
                .setRequiredNetworkType(wifiOnly ? JobInfo.NETWORK_TYPE_UNMETERED : JobInfo.NETWORK_TYPE_ANY)
                .setExtras(extras)
                .setBackoffCriteria(60_000L, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                .build();
        return context.getSystemService(JobScheduler.class).schedule(job) == JobScheduler.RESULT_SUCCESS;
    }

    static void cancel(Context context) {
        context.getSystemService(JobScheduler.class).cancel(CITY_JOB);
    }

    @Override public boolean onStartJob(JobParameters params) {
        boolean regional = params.getExtras().getBoolean(REGIONAL, false);
        LocalDate first = LocalDate.ofEpochDay(params.getExtras().getLong(FROM));
        LocalDate end = first.plusDays(params.getExtras().getInt(DAYS));
        download = worker.submit(() -> {
            boolean retry = false;
            try {
                ScheduleStore store = ScheduleStore.open(this);
                TransitNetwork city = TransitNetwork.read(getAssets().open("tver-network.json"));
                Set<Long> platforms = city.downloadStops(regional);
                for (LocalDate day = first; day.isBefore(end); day = day.plusDays(1)) {
                    if (day.isBefore(ScheduleStore.today())) continue;
                    Set<Long> saved = store.savedStops(day);
                    for (long id : platforms) {
                        if (Thread.currentThread().isInterrupted()) return;
                        if (saved.contains(id)) continue;
                        store.save(id, day);
                        Thread.sleep(500);
                    }
                }
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                return;
            } catch (Arrivals.HttpStatusException failed) {
                retry = failed.status == 429 || failed.status >= 500;
            } catch (IOException unavailable) {
                retry = true;
            } catch (JSONException | SQLiteException invalidData) {
                // Leave the last valid data in place until the next manual download.
            }
            if (!Thread.currentThread().isInterrupted()) jobFinished(params, retry);
        });
        return true;
    }

    @Override public boolean onStopJob(JobParameters params) {
        if (download != null) download.cancel(true);
        return true;
    }

    @Override public void onDestroy() {
        worker.shutdownNow();
        super.onDestroy();
    }
}

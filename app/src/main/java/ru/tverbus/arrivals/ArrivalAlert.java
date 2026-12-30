package ru.tverbus.arrivals;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import org.json.JSONException;

import java.io.IOException;
import java.time.Instant;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import ru.tverbus.arrivals.Arrivals.Kind;
import ru.tverbus.arrivals.Arrivals.Result;
import ru.tverbus.arrivals.Arrivals.Stop;
import ru.tverbus.arrivals.Arrivals.Time;

public final class ArrivalAlert extends Service {
    private static final String TRACKING_CHANNEL = "arrival_tracking";
    private static final String ALERT_CHANNEL = "arrival_reminders";
    private static final String CANCEL = "ru.tverbus.arrivals.CANCEL_ARRIVAL_ALERT";
    private static final int TRACKING_ID = 17;
    private static final int ALERT_ID = 18;
    private static final long TRACK_DURATION_MS = 45 * 60_000L;
    private static final long POLL_INTERVAL_MS = 60_000L;

    private static volatile Watch active;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Bustime bustime = new Bustime();
    private PowerManager.WakeLock wakeLock;
    private NotificationManager notifications;

    record Target(Stop stop, String route) {}
    private record Watch(Target target, int minutes, Instant ends) {}

    static boolean isRunning() {
        Watch watch = active;
        return watch != null && Instant.now().isBefore(watch.ends());
    }

    static boolean isTracking(Stop stop, String route) {
        Watch watch = active;
        return watch != null && stop.id() == watch.target().stop().id() && route.equals(watch.target().route())
                && Instant.now().isBefore(watch.ends());
    }

    static Intent startIntent(Context context, Target target, int minutes) {
        return putTarget(new Intent(context, ArrivalAlert.class), target).putExtra("minutes", minutes);
    }

    static Target readTarget(Intent intent) {
        if (intent == null || !intent.hasExtra("tver.stopId")) return null;
        String name = intent.getStringExtra("tver.stopName");
        String route = intent.getStringExtra("tver.route");
        long id = intent.getLongExtra("tver.stopId", 0);
        String address = intent.getStringExtra("tver.address");
        double lat = intent.getDoubleExtra("tver.lat", 0);
        double lng = intent.getDoubleExtra("tver.lng", 0);
        if (name == null || route == null || id <= 0 || !Double.isFinite(lat) || !Double.isFinite(lng)
                || Math.abs(lat) > 90 || Math.abs(lng) > 180) return null;
        return new Target(new Stop(id, name, address == null ? "" : address, lat, lng, intent.getStringExtra("tver.yandexId")), Arrivals.routeNumber(route));
    }

    private static Intent putTarget(Intent intent, Target target) {
        Stop stop = target.stop();
        return intent.putExtra("tver.stopId", stop.id()).putExtra("tver.stopName", stop.name())
                .putExtra("tver.yandexId", stop.yandexId()).putExtra("tver.address", stop.address()).putExtra("tver.lat", stop.lat())
                .putExtra("tver.lng", stop.lng()).putExtra("tver.route", target.route());
    }

    @Override public void onCreate() {
        super.onCreate();
        notifications = getSystemService(NotificationManager.class);
        notifications.createNotificationChannel(new NotificationChannel(
                TRACKING_CHANNEL, "Ожидание автобуса", NotificationManager.IMPORTANCE_LOW));
        notifications.createNotificationChannel(new NotificationChannel(
                ALERT_CHANNEL, "Автобус приближается", NotificationManager.IMPORTANCE_HIGH));
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && CANCEL.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        Target target = readTarget(intent);
        if (target == null) {
            stopSelf();
            return START_NOT_STICKY;
        }

        main.removeCallbacksAndMessages(null);
        int minutes = intent.getIntExtra("minutes", 5);
        Watch watch = new Watch(target, minutes, Instant.now().plusMillis(TRACK_DURATION_MS));
        active = watch;
        PendingIntent cancel = PendingIntent.getService(this, 0,
                new Intent(this, ArrivalAlert.class).setAction(CANCEL), PendingIntent.FLAG_IMMUTABLE);
        Notification ongoing = new Notification.Builder(this, TRACKING_CHANNEL)
                .setSmallIcon(R.drawable.ic_arrival_bell)
                .setContentTitle("Ждём автобус № " + target.route())
                .setContentText(target.stop().name() + " · уведомление за " + minutes + " мин")
                .setContentIntent(openBoard(target, TRACKING_ID))
                .addAction(new Notification.Action.Builder(null, "Остановить", cancel).build())
                .setOngoing(true).build();
        startForeground(TRACKING_ID, ongoing);
        if (wakeLock == null) {
            wakeLock = getSystemService(PowerManager.class)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TverBus:arrival");
            wakeLock.setReferenceCounted(false);
        }
        wakeLock.acquire(TRACK_DURATION_MS + POLL_INTERVAL_MS);
        main.postDelayed(() -> {
            if (active == watch) stopSelf();
        }, TRACK_DURATION_MS);
        poll(watch, null);
        return START_NOT_STICKY;
    }

    private void poll(Watch watch, String yandexId) {
        if (active != watch) return;
        worker.execute(() -> {
            Target target = watch.target();
            String match = yandexId;
            try {
                Result result = Arrivals.volga(Arrivals.volgaRoutes(target.stop()), target.route(), Instant.now());
                if (notifyIfDue(watch, result, "Волга")) return;
            } catch (IOException | JSONException unreachable) {
                // Continue with the other sources in the same polling round.
            }
            if (active != watch) return;
            try {
                if (match == null) match = Arrivals.findYandexStop(target.stop());
                Result result = Arrivals.yandex(match, target.route(), Instant.now());
                if (notifyIfDue(watch, result, "Яндекс Карты")) return;
            } catch (IOException | JSONException unreachable) {
                // Bustime can still have a fresh prediction.
            }
            if (active != watch) return;
            try {
                if (notifyIfDue(watch, bustime.fetch(target.stop(), target.route()), "Bustime")) return;
            } catch (IOException | JSONException unreachable) {
                // Retry when the next polling round starts.
            }
            String resolved = match;
            main.post(() -> {
                if (active == watch) main.postDelayed(() -> poll(watch, resolved), POLL_INTERVAL_MS);
            });
        });
    }

    private boolean notifyIfDue(Watch watch, Result result, String source) {
        Instant now = Instant.now();
        for (Time arrival : result.times()) {
            if (!isDue(arrival, now, watch.minutes())) continue;
            long minutes = Math.max(1, (arrival.at().getEpochSecond() - now.getEpochSecond() + 59) / 60);
            main.post(() -> {
                if (active != watch || Instant.now().isAfter(watch.ends())) return;
                Notification alert = new Notification.Builder(this, ALERT_CHANNEL)
                        .setSmallIcon(R.drawable.ic_arrival_bell)
                        .setContentTitle("Автобус № " + watch.target().route() + " через " + minutes + " мин")
                        .setContentText(watch.target().stop().name() + " · прогноз " + source)
                        .setContentIntent(openBoard(watch.target(), ALERT_ID)).setAutoCancel(true).build();
                notifications.notify(ALERT_ID, alert);
                stopSelf();
            });
            return true;
        }
        return false;
    }

    static boolean isDue(Time time, Instant now, int thresholdMinutes) {
        return time.kind() == Kind.PREDICTION && time.at().isAfter(now)
                && !time.at().isAfter(now.plusSeconds(thresholdMinutes * 60L));
    }

    private PendingIntent openBoard(Target target, int requestCode) {
        Intent intent = putTarget(new Intent(this, MainActivity.class).addFlags(
                Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP), target);
        return PendingIntent.getActivity(this, requestCode, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public void onDestroy() {
        active = null;
        main.removeCallbacksAndMessages(null);
        worker.shutdownNow();
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }
}

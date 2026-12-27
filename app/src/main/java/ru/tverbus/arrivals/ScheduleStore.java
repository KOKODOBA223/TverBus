package ru.tverbus.arrivals;

import android.content.Context;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteException;
import android.database.sqlite.SQLiteOpenHelper;

import ru.tverbus.arrivals.Arrivals.Result;
import ru.tverbus.arrivals.Arrivals.Source;
import ru.tverbus.arrivals.Arrivals.YandexStop;

import org.json.JSONArray;
import org.json.JSONException;

import java.io.IOException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class ScheduleStore extends SQLiteOpenHelper {
    private static final long REFRESH_SECONDS = 6 * 3600;
    private static ScheduleStore instance;

    static synchronized ScheduleStore open(Context context) {
        if (instance == null) instance = new ScheduleStore(context.getApplicationContext());
        return instance;
    }

    private ScheduleStore(Context context) {
        super(context, "tver_timetable.db", null, 2);
    }

    @Override public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE schedule (platform INTEGER NOT NULL, day INTEGER NOT NULL, "
                + "saved INTEGER NOT NULL, body TEXT NOT NULL, PRIMARY KEY(platform, day))");
        db.execSQL("CREATE INDEX service_date ON schedule(day)");
        createSources(db);
    }

    @Override public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        if (oldVersion < 2) createSources(db);
    }

    private static void createSources(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE plans (platform INTEGER NOT NULL, number TEXT NOT NULL, provider TEXT NOT NULL,"
                + " expires INTEGER NOT NULL, body TEXT NOT NULL, PRIMARY KEY(platform,number,provider))");
    }

    @Override public void onOpen(SQLiteDatabase db) {
        if (!db.isReadOnly()) {
            db.delete("plans", "expires<=?", new String[]{Long.toString(Instant.now().getEpochSecond())});
            db.execSQL("DELETE FROM schedule WHERE day < ? AND EXISTS (SELECT 1 FROM schedule newer "
                    + "WHERE newer.platform=schedule.platform AND newer.day%7=schedule.day%7 "
                    + "AND newer.day>schedule.day)", new Object[]{today().toEpochDay() - 1});
        }
    }

    static LocalDate today() {
        return LocalDate.now(Timetable.TVER);
    }

    Set<Long> savedStops(long since) {
        Set<Long> ids = new HashSet<>();
        try (Cursor rows = getReadableDatabase().rawQuery(
                "SELECT platform FROM schedule WHERE saved>=? GROUP BY platform HAVING COUNT(DISTINCT day%7)=7",
                new String[]{Long.toString(since)})) {
            while (rows.moveToNext()) ids.add(rows.getLong(0));
        }
        return ids;
    }

    Timetable read(TransitNetwork network, long id, Instant now) {
        LocalDate day = now.atZone(Timetable.TVER).toLocalDate();
        Timetable table = new Timetable(now);
        SQLiteDatabase db;
        try {
            db = getReadableDatabase();
            for (int offset = -1; offset <= 1; offset++) {
                LocalDate target = day.plusDays(offset);
                String date = Long.toString(target.toEpochDay());
                try (Cursor row = db.rawQuery("SELECT body FROM schedule WHERE platform=? AND day%7=?%7 "
                        + "ORDER BY day=? DESC, saved DESC, day DESC LIMIT 1",
                        new String[]{Long.toString(id), date, date})) {
                    if (row.moveToFirst()) {
                        table.include(target, Timetable.parse(new JSONArray(row.getString(0))), network);
                    }
                } catch (JSONException invalid) {
                    // Other weekdays can still be used.
                }
            }
        } catch (SQLiteException unavailable) {
            // The bundled route index is still usable even without writable storage.
        }
        return table;
    }

    LayerSchedule layers(TransitNetwork city, long id, Timetable table, Instant now) {
        LayerSchedule layers = new LayerSchedule(city, id, table, now);
        try (Cursor rows = getReadableDatabase().rawQuery(
                "SELECT number,provider,body FROM plans WHERE platform=? AND expires>?",
                new String[]{Long.toString(id), Long.toString(now.getEpochSecond())})) {
            while (rows.moveToNext()) {
                try {
                    layers.put(rows.getString(0), Source.valueOf(rows.getString(1)),
                            LayerSchedule.decode(rows.getString(2), now));
                } catch (IllegalArgumentException | JSONException invalid) {
                    // Ignore only the broken source and keep the operator timetable.
                }
            }
        } catch (SQLiteException ignored) {
            // The city timetable remains available.
        }
        return layers;
    }

    void rememberYandex(long id, String number, YandexStop page, Instant now) {
        try {
            savePlan(id, number, Source.YANDEX, page.scheduled(number, now), now);
        } catch (JSONException | SQLiteException ignored) {
            // Saving planned times must never prevent an online forecast from displaying.
        }
    }

    void savePlan(long id, String number, Source source, Result plan, Instant now) throws JSONException {
        JSONArray rows = LayerSchedule.encode(plan, now);
        if (rows.length() == 0) return;
        ContentValues values = new ContentValues();
        values.put("platform", id);
        values.put("number", number);
        values.put("provider", source.name());
        values.put("expires", rows.getJSONArray(rows.length() - 1).getLong(0));
        values.put("body", rows.toString());
        SQLiteDatabase db = getWritableDatabase();
        db.insertWithOnConflict("plans", null, values, SQLiteDatabase.CONFLICT_REPLACE);
    }

    boolean hasPlan(long id, String number, Source source, Instant now) {
        try (Cursor rows = getReadableDatabase().rawQuery(
                "SELECT 1 FROM plans WHERE platform=? AND number=? AND provider=? AND expires>?",
                new String[]{Long.toString(id), number, source.name(), Long.toString(now.getEpochSecond())})) {
            return rows.moveToFirst();
        }
    }

    boolean save(long id, LocalDate day) throws IOException, JSONException {
        return save(id, day, 0);
    }

    boolean save(long id, LocalDate day, long since) throws IOException, JSONException {
        long started = Instant.now().getEpochSecond();
        String[] key = {Long.toString(id), Long.toString(day.toEpochDay())};
        SQLiteDatabase db = getWritableDatabase();
        try (Cursor row = db.rawQuery("SELECT saved FROM schedule WHERE platform=? AND day%7=?%7 ORDER BY saved DESC LIMIT 1", key)) {
            if (row.moveToFirst()) {
                long age = started - row.getLong(0);
                if (since > 0 ? row.getLong(0) >= since : age >= 0 && age < REFRESH_SECONDS) return false;
            }
        }
        String body = Arrivals.plannedSchedule(id, day);
        Map<Long, List<Integer>> checked = Timetable.parse(new JSONArray(body));
        if (Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException();
        db.beginTransaction();
        try {
            // Retain a complete schedule if the server transiently returns an empty array.
            if (checked.isEmpty()) {
                try (Cursor row = db.rawQuery("SELECT body FROM schedule WHERE platform=? AND day=?", key)) {
                    if (row.moveToFirst() && new JSONArray(row.getString(0)).length() > 0) return false;
                }
            }
            db.delete("schedule", "platform=? AND day%7=?%7 AND day<? AND saved<=?",
                    new String[]{key[0], key[1], Long.toString(today().toEpochDay() - 1), Long.toString(started)});
            db.execSQL("INSERT OR REPLACE INTO schedule (platform,day,saved,body) "
                    + "SELECT ?,?,?,? WHERE NOT EXISTS "
                    + "(SELECT 1 FROM schedule WHERE platform=? AND day=? AND saved>?)",
                    new Object[]{id, day.toEpochDay(), started, body, id, day.toEpochDay(), started});
            db.setTransactionSuccessful();
            return true;
        } finally {
            db.endTransaction();
        }
    }
}

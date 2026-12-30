package ru.tverbus.arrivals;

import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

import ru.tverbus.arrivals.Arrivals.Stop;

final class Favorites {
    private static final String KEY = "favorite_trips";
    private final SharedPreferences preferences;

    Favorites(SharedPreferences preferences) {
        this.preferences = preferences;
    }

    record Entry(String label, Stop stop, String route) {
        Entry { route = Arrivals.routeNumber(route); }
        boolean matches(Stop other, String number) {
            return stop.id() == other.id() && route.equals(number);
        }
    }

    List<Entry> entries() {
        List<Entry> entries = new ArrayList<>();
        try {
            JSONArray data = new JSONArray(preferences.getString(KEY, "[]"));
            for (int i = 0; i < data.length(); i++) {
                JSONObject item = data.optJSONObject(i);
                if (item == null) continue;
                try {
                    Stop stop = new Stop(item.getLong("id"), item.getString("stop"), item.optString("address"),
                            item.getDouble("lat"), item.getDouble("lng"), item.optString("yandexId", null));
                    entries.add(new Entry(item.getString("label"), stop, item.getString("route")));
                } catch (JSONException invalidEntry) {
                    // Keep the other saved trips available.
                }
            }
        } catch (JSONException invalidData) {
            // Treat unreadable preferences as empty.
        }
        return entries;
    }

    void save(Entry entry) {
        List<Entry> updated = entries();
        for (int i = 0; i < updated.size(); i++) {
            if (updated.get(i).matches(entry.stop(), entry.route())) {
                updated.set(i, entry);
                write(updated);
                return;
            }
        }
        updated.add(entry);
        write(updated);
    }

    void remove(Entry entry) {
        List<Entry> updated = entries();
        updated.removeIf(item -> item.matches(entry.stop(), entry.route()));
        write(updated);
    }

    private void write(List<Entry> entries) {
        JSONArray data = new JSONArray();
        try {
            for (Entry entry : entries) {
                Stop stop = entry.stop();
                data.put(new JSONObject().put("label", entry.label()).put("route", entry.route())
                        .put("id", stop.id()).put("stop", stop.name()).put("address", stop.address())
                        .put("yandexId", stop.yandexId()).put("lat", stop.lat()).put("lng", stop.lng()));
            }
        } catch (JSONException invalidEntry) {
            throw new IllegalStateException("Invalid saved trip", invalidEntry);
        }
        preferences.edit().putString(KEY, data.toString()).apply();
    }
}

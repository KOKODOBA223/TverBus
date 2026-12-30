package ru.tverbus.arrivals;

import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import ru.tverbus.arrivals.Arrivals.Result;
import ru.tverbus.arrivals.Arrivals.Source;

/** UI thread only. Live previews never replace the persistent timetable. */
final class ForecastCache {
    private static final int LIMIT = 256;
    private static final long TTL_MS = 90_000;
    private record Key(long platform, String route, Source source) {}
    private record Entry(Result result, long received) {}
    private final Map<Key, Entry> entries = new LinkedHashMap<>();

    void prune(long now) {
        Instant at = Instant.ofEpochMilli(now);
        entries.values().removeIf(item -> now < item.received || now - item.received >= TTL_MS
                || item.result.times().stream().noneMatch(time -> time.at().isAfter(at)));
    }

    void put(long platform, String route, Source source, Result result, long now) {
        Key key = new Key(platform, route, source);
        entries.remove(key);
        if (result == null || result.times().isEmpty()) return;
        entries.put(key, new Entry(result, now));
        if (entries.size() > LIMIT) entries.remove(entries.keySet().iterator().next());
    }

    long restore(long platform, String route, Map<Source, Map<String, Result>> target, long now) {
        prune(now);
        long oldest = Long.MAX_VALUE;
        for (Map.Entry<Key, Entry> pair : entries.entrySet()) {
            Key key = pair.getKey();
            if (key.platform != platform || route != null && !route.equals(key.route)) continue;
            Entry entry = pair.getValue();
            target.computeIfAbsent(key.source, ignored -> new HashMap<>()).put(key.route, entry.result);
            oldest = Math.min(oldest, entry.received);
        }
        return oldest == Long.MAX_VALUE ? 0 : oldest;
    }

    int size() { return entries.size(); }
}

package ru.tverbus.arrivals;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import ru.tverbus.arrivals.Arrivals.Kind;
import ru.tverbus.arrivals.Arrivals.Result;
import ru.tverbus.arrivals.Arrivals.Route;
import ru.tverbus.arrivals.Arrivals.Source;
import ru.tverbus.arrivals.Arrivals.Stop;
import ru.tverbus.arrivals.Arrivals.Time;

/** Secondary sources may publish only part of the day. Preserve the origin of each fallback. */
final class LayerSchedule {
    private static final Pattern CONFIG = Pattern.compile(
            "<script\\b[^>]*\\bid=\"schedule-bus-init-config\"[^>]*>(.*?)</script>", Pattern.DOTALL);
    private static final Pattern DEPARTURE = Pattern.compile(
            "<div class=\"ui label[^\"]*\">\\s*((?:[01]\\d|2[0-3]):[0-5]\\d)\\s*</div>");
    private final Map<String, Map<Source, Result>> plans = new HashMap<>();

    LayerSchedule(TransitNetwork city, long platform, Timetable table, Instant now) {
        for (Route route : city.routes(platform)) {
            if (route.id() < 0) continue;
            plans.computeIfAbsent(route.number(), key -> new EnumMap<>(Source.class))
                    .computeIfAbsent(Source.VOLGA, key -> table.arrivals(city, platform, route.number(), now));
        }
    }

    void put(String number, Source source, Result saved) {
        if (source == Source.VOLGA || saved.times().isEmpty()) return;
        plans.computeIfAbsent(Arrivals.routeNumber(number), key -> new EnumMap<>(Source.class)).put(source, saved);
    }

    Map<Source, Result> forRoute(String number) {
        for (Map.Entry<String, Map<Source, Result>> entry : plans.entrySet()) {
            if (Arrivals.sameName(number, entry.getKey())) return entry.getValue();
        }
        return Collections.emptyMap();
    }

    Map<Source, Map<String, Result>> forecasts(Instant now) {
        Map<Source, Map<String, Result>> data = new EnumMap<>(Source.class);
        for (Source source : Source.values()) {
            Map<String, Result> byRoute = new HashMap<>();
            for (Map.Entry<String, Map<Source, Result>> entry : plans.entrySet()) {
                Result value = effective(entry.getValue(), source, now);
                if (value != null) byRoute.put(entry.getKey(), value);
            }
            data.put(source, byRoute);
        }
        return data;
    }

    static Result effective(Map<Source, Result> saved, Source source, Instant now) {
        Result own = saved.get(source);
        if (own != null && own.times().stream().anyMatch(t -> t.at().isAfter(now))) return own;
        return saved.getOrDefault(Source.VOLGA, own);
    }

    static JSONArray encode(Result schedule, Instant now) throws JSONException {
        JSONArray rows = new JSONArray();
        for (Time departure : schedule.times()) {
            if (departure.kind() != Kind.SCHEDULE || !departure.at().isAfter(now)
                    || !departure.at().isBefore(now.plusSeconds(86400))) continue;
            rows.put(new JSONArray().put(departure.at().getEpochSecond()).put(departure.direction()));
        }
        return rows;
    }

    static Result decode(String body, Instant now) throws JSONException {
        List<Time> times = new ArrayList<>();
        JSONArray data = new JSONArray(body);
        for (int i = 0; i < data.length(); i++) {
            JSONArray row = data.getJSONArray(i);
            times.add(new Time(Instant.ofEpochSecond(row.getLong(0)), row.getString(1), Kind.SCHEDULE));
        }
        return Arrivals.upcoming(times, now, "Ближайших отправлений нет");
    }

    // The operator repeats IDs on loop routes. Read only the requested endpoint records.
    private static JSONObject endpoint(String config, long id) throws JSONException {
        Matcher row = Pattern.compile("\"" + id + "\"\\s*:\\s*(\\{[^}]+})").matcher(config);
        if (!row.find()) throw new JSONException("Unknown terminal");
        return new JSONObject(row.group(1));
    }

    // Bustime's route page publishes departure clocks at the origin only.
    static Result terminal(String html, Stop platform, Instant published, Instant now) throws JSONException {
        List<Time> times = new ArrayList<>();
        LocalDate today = now.atZone(Timetable.TVER).toLocalDate();
        if (published == null || !today.equals(published.atZone(Timetable.TVER).toLocalDate())) {
            return Arrivals.unavailable("Дата отправления не подтверждена");
        }
        Matcher config = CONFIG.matcher(html);
        if (!config.find()) return Arrivals.unavailable("Нет данных о конечной");
        String page = config.group(1);
        for (int side = 0; side < 2; side++) {
            Matcher sequence = Pattern.compile("\"route" + side + "\"\\s*:\\s*(\\[[0-9,\\s]+])").matcher(page);
            if (!sequence.find()) continue;
            JSONArray route = new JSONArray(sequence.group(1));
            if (route.length() < 2) continue;
            JSONObject origin = endpoint(page, route.getLong(0));
            double east = (origin.getDouble("x") - platform.lng()) * 111200 * Math.cos(Math.toRadians(platform.lat()));
            double north = (origin.getDouble("y") - platform.lat()) * 111200;
            if (Math.hypot(north, east) > 55) continue;
            String direction = endpoint(page, route.getLong(route.length() - 1)).optString("name");
            int start = html.indexOf("<div class=\"column\" data-dir=\"" + side + "\">");
            if (start < 0) continue;
            int end = html.indexOf("</tr>", start);
            if (end < 0) continue;
            Matcher clocks = DEPARTURE.matcher(html.substring(start, end));
            while (clocks.find()) {
                Instant at = today.atTime(LocalTime.parse(clocks.group(1))).atZone(Timetable.TVER).toInstant();
                times.add(new Time(at, direction, Kind.SCHEDULE));
            }
        }
        return Arrivals.upcoming(times, now, "Нет плановых отправлений с конечной");
    }
}

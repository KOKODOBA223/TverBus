package ru.tverbus.arrivals;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import ru.tverbus.arrivals.Arrivals.Result;
import ru.tverbus.arrivals.Arrivals.Route;
import ru.tverbus.arrivals.Arrivals.Time;

/** The operator gives minutes since the start of the service date, including 24:xx trips. */
final class Timetable {
    static final ZoneId TVER = ZoneId.of("Europe/Moscow");
    private final Map<Long, List<Time>> trips = new HashMap<>();
    private final LocalDate today;
    private boolean todayStored;
    private boolean tomorrowStored;

    Timetable(Instant now) {
        today = now.atZone(TVER).toLocalDate();
    }

    static Map<Long, List<Integer>> parse(JSONArray rows) throws JSONException {
        Map<Long, List<Integer>> minutes = new LinkedHashMap<>();
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.getJSONObject(i);
            long id = row.getLong("route_id");
            if (id <= 0) throw new JSONException("Invalid schedule route");
            JSONArray departures = row.getJSONArray("time_table");
            List<Integer> times = minutes.computeIfAbsent(id, key -> new ArrayList<>());
            for (int j = 0; j < departures.length(); j++) {
                Object value = departures.get(j);
                if (!(value instanceof Number n) || n.doubleValue() != n.intValue()
                        || n.intValue() < 0 || n.intValue() >= 48 * 60) {
                    throw new JSONException("Invalid scheduled minute");
                }
                times.add(n.intValue());
            }
        }
        return minutes;
    }

    void include(LocalDate serviceDate, Map<Long, List<Integer>> departures, TransitNetwork network) {
        if (serviceDate.equals(today)) todayStored = true;
        if (serviceDate.equals(today.plusDays(1))) tomorrowStored = true;
        Instant midnight = serviceDate.atStartOfDay(TVER).toInstant();
        for (Map.Entry<Long, List<Integer>> entry : departures.entrySet()) {
            Route variant = network.route(entry.getKey());
            if (variant == null) continue;
            List<Time> times = trips.computeIfAbsent(variant.id(), key -> new ArrayList<>());
            for (int minute : entry.getValue()) {
                times.add(new Time(midnight.plusSeconds(minute * 60L), variant.destination(), Arrivals.Kind.SCHEDULE));
            }
        }
    }

    List<Route> routes(TransitNetwork network, long stopId) {
        List<Route> result = new ArrayList<>();
        for (Route route : network.routes(stopId)) {
            List<Time> times = trips.getOrDefault(route.id(), Collections.emptyList());
            result.add(new Route(route.id(), route.number(), route.destination(), times, route.stops()));
        }
        return result;
    }

    Result arrivals(TransitNetwork network, long stopId, String number, Instant now) {
        List<Time> times = new ArrayList<>();
        for (Route route : network.routes(stopId)) {
            if (!Arrivals.sameName(route.number(), number)) continue;
            for (Time time : trips.getOrDefault(route.id(), Collections.emptyList())) {
                if (time.at().isAfter(now) && time.at().isBefore(now.plusSeconds(86400)) && !times.contains(time)) {
                    times.add(time);
                }
            }
        }
        times.sort(Comparator.comparing(Time::at));
        return new Result(status(), times);
    }

    String status() {
        if (!todayStored) return "Расписание на сегодня не сохранено";
        return tomorrowStored ? "Ближайших рейсов по расписанию нет" : "На сегодня рейсов больше нет. Завтра не загружено";
    }

    boolean hasToday() { return todayStored; }
}

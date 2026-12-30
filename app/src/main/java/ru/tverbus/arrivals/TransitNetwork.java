package ru.tverbus.arrivals;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import ru.tverbus.arrivals.Arrivals.Coordinate;
import ru.tverbus.arrivals.Arrivals.Route;
import ru.tverbus.arrivals.Arrivals.Stop;

/** Operator stop IDs identify individual platforms, including opposite sides of the street. */
final class TransitNetwork {
    private final String linesJson;

    private final Set<Long> operatorPlatforms = new LinkedHashSet<>();
    private final Map<Long, String> alternateNames = new HashMap<>();
    private final Map<Long, Coordinate> yandexPoints = new HashMap<>();
    private final Set<Long> cityPlatforms = new LinkedHashSet<>();
    private final Map<Long, Stop> stops = new LinkedHashMap<>();
    private final Map<Long, List<Route>> byStop = new LinkedHashMap<>();
    private final Map<String, Set<Long>> byNumber = new LinkedHashMap<>();
    private final Map<Long, Route> byId = new HashMap<>();

    static TransitNetwork read(InputStream input) throws IOException, JSONException {
        try (input; ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) != -1) bytes.write(buffer, 0, count);
            return new TransitNetwork(new JSONObject(bytes.toString(StandardCharsets.UTF_8.name())));
        }
    }

    TransitNetwork(JSONObject network) throws JSONException {
        JSONArray platforms = network.getJSONArray("stops");
        for (int i = 0; i < platforms.length(); i++) {
            JSONArray row = platforms.getJSONArray(i);
            Stop stop = new Stop(row.getLong(0), row.getString(1), row.getString(2),
                    row.getDouble(3), row.getDouble(4), row.optString(5, null));
            if (stop.hasVolga()) operatorPlatforms.add(stop.id());
            if (!row.optString(6).isEmpty()) alternateNames.put(stop.id(), row.getString(6));
            if (row.length() >= 9) yandexPoints.put(stop.id(), new Coordinate(row.getDouble(7), row.getDouble(8)));
            stops.put(stop.id(), stop);
        }
        JSONArray lines = new JSONArray();
        // Volga route IDs are positive. Negative IDs are local Yandex variants only.
        indexRoutes(network.getJSONArray("routes"), lines);
        operatorPlatforms.retainAll(byStop.keySet());
        JSONArray yandexRoutes = network.optJSONArray("yandexRoutes");
        if (yandexRoutes != null) indexRoutes(yandexRoutes, lines);
        JSONArray city = network.getJSONArray("city");
        for (int i = 0; i < city.length(); i++) {
            long id = city.getLong(i);
            if (byStop.containsKey(id)) cityPlatforms.add(id);
        }
        if (cityPlatforms.isEmpty()) throw new JSONException("Missing city platforms");
        linesJson = lines.toString();
        if (stops.isEmpty() || byStop.isEmpty()) throw new JSONException("Empty transit network");
    }

    private void indexRoutes(JSONArray variants, JSONArray lines) throws JSONException {
        for (int i = 0; i < variants.length(); i++) {
            JSONArray row = variants.getJSONArray(i);
            JSONArray ids = row.getJSONArray(3);
            if (ids.length() > 1) lines.put(ids);
            List<Coordinate> points = new ArrayList<>();
            Set<Long> platformsOnRoute = new LinkedHashSet<>();
            for (int j = 0; j < ids.length(); j++) {
                Stop stop = stops.get(ids.getLong(j));
                if (stop == null) throw new JSONException("Unknown station in route");
                platformsOnRoute.add(stop.id());
                points.add(new Coordinate(stop.lat(), stop.lng()));
            }
            Route route = new Route(row.getLong(0), row.getString(1), row.getString(2),
                    Collections.emptyList(), points);
            byId.put(route.id(), route);
            byNumber.computeIfAbsent(route.number(), key -> new LinkedHashSet<>()).addAll(platformsOnRoute);
            for (long id : platformsOnRoute) {
                byStop.computeIfAbsent(id, key -> new ArrayList<>()).add(route);
            }
        }
    }

    String alternateName(long id) { return alternateNames.getOrDefault(id, ""); }
    Coordinate yandexPoint(long id) { return yandexPoints.get(id); }

    List<Route> mergeRoutes(long id, List<Route> live) {
        List<Route> result = new ArrayList<>(live);
        Set<Long> known = new LinkedHashSet<>();
        for (Route route : live) known.add(route.id());
        for (Route route : routes(id)) {
            if (known.add(route.id())) result.add(route);
        }
        return result;
    }

    String linesJson() { return linesJson; }
    List<Stop> stops() { return new ArrayList<>(stops.values()); }
    Set<Long> downloadStops(boolean regional) {
        if (regional) return Collections.unmodifiableSet(operatorPlatforms);
        Set<Long> local = new LinkedHashSet<>(cityPlatforms);
        local.retainAll(operatorPlatforms);
        return local;
    }
    boolean inCity(long id) { return cityPlatforms.contains(id); }
    int routeCount() { return byNumber.size(); }
    Route route(long id) { return byId.get(id); }

    List<Route> routes(long id) {
        return byStop.getOrDefault(id, Collections.emptyList());
    }

    Set<Long> find(String number) {
        Set<Long> ids = new LinkedHashSet<>();
        for (Map.Entry<String, Set<Long>> entry : byNumber.entrySet()) {
            if (Arrivals.sameName(number, entry.getKey())) ids.addAll(entry.getValue());
        }
        return ids;
    }

    RouteGeometry.Plan diagram(List<Stop> platforms, String number) {
        Map<Long, List<Coordinate>> lines = new LinkedHashMap<>();
        List<Coordinate> points = new ArrayList<>();
        for (Stop platform : platforms) {
            for (Route route : routes(platform.id())) {
                if (Arrivals.sameName(number, route.number()) && !lines.containsKey(route.id())) {
                    lines.put(route.id(), route.stops());
                    points.addAll(route.stops());
                }
            }
        }
        return new RouteGeometry.Plan(new ArrayList<>(lines.values()), true, Collections.emptyList(),
                Collections.emptyList(), points);
    }
}

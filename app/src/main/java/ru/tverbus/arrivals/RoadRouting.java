package ru.tverbus.arrivals;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import ru.tverbus.arrivals.Arrivals.Coordinate;

final class RoadRouting {
    private static final String CAR = "https://routing.openstreetmap.de/routed-car/route/v1/driving/";
    private static final int MAX_STOPS = 70;
    private static final double METERS_PER_DEGREE = 111_195;
    private static final long REQUEST_INTERVAL = TimeUnit.SECONDS.toNanos(1);
    private static final Map<List<Coordinate>, List<Coordinate>> completedPaths =
            new LinkedHashMap<List<Coordinate>, List<Coordinate>>(32, 0.75f, true) {
                @Override protected boolean removeEldestEntry(Map.Entry<List<Coordinate>, List<Coordinate>> eldest) {
                    return size() > 32;
                }
            };
    private static long lastRequest;

    private RoadRouting() {}

    static List<List<Coordinate>> throughStops(List<List<Coordinate>> directions) {
        List<List<Coordinate>> paths = new ArrayList<>();
        for (List<Coordinate> stops : directions) {
            for (int start = 0; start < stops.size() - 1; start += MAX_STOPS - 1) {
                if (Thread.currentThread().isInterrupted()) return paths;
                List<Coordinate> section = stops.subList(start, Math.min(start + MAX_STOPS, stops.size()));
                try {
                    List<Coordinate> path = driving(section);
                    if (path.size() >= 2) paths.add(path);
                } catch (IOException | JSONException unavailable) {
                    // A missing stretch stays empty so the map cannot join it across buildings.
                }
            }
        }
        return paths;
    }

    private static synchronized List<Coordinate> driving(List<Coordinate> section) throws IOException, JSONException {
        List<Coordinate> stops = new ArrayList<>();
        for (Coordinate point : section) {
            if (stops.isEmpty() || !point.equals(stops.get(stops.size() - 1))) stops.add(point);
        }
        if (stops.size() < 2) return Collections.emptyList();
        List<Coordinate> cached = completedPaths.get(stops);
        if (cached != null) return cached;

        List<String> coordinates = new ArrayList<>();
        for (Coordinate point : stops) coordinates.add(String.format(Locale.ROOT, "%.6f,%.6f", point.lng(), point.lat()));
        String radii = String.join(";", Collections.nCopies(stops.size(), "80"));
        String url = CAR + String.join(";", coordinates)
                + "?overview=full&geometries=geojson&steps=true&generate_hints=false&radiuses=" + radii;
        JSONObject baseline = new JSONObject(read(url));
        List<Coordinate> path = parsePath(baseline);
        if (path.size() >= 2) {
            try {
                List<String> bearings = throughStopBearings(stops, baseline);
                if (bearings.stream().anyMatch(value -> !value.isEmpty())) {
                    JSONObject adjusted = new JSONObject(read(url + "&bearings=" + String.join(";", bearings)));
                    List<Coordinate> repaired = repairDetours(baseline, adjusted, bearings);
                    if (repaired.size() >= 2) path = repaired;
                }
            } catch (IOException | JSONException unavailable) {
                // Keep the original road geometry if the narrower waypoint match fails.
            }
        }
        if (path.size() >= 2) completedPaths.put(stops, path);
        return path;
    }

    static List<String> throughStopBearings(List<Coordinate> stops, JSONObject response) throws JSONException {
        List<String> bearings = new ArrayList<>(Collections.nCopies(stops.size(), ""));
        JSONArray legs = response.getJSONArray("routes").getJSONObject(0).getJSONArray("legs");
        if (legs.length() != stops.size() - 1) return bearings;

        for (int i = 1; i < stops.size() - 1; i++) {
            Coordinate prior = stops.get(i - 1);
            Coordinate point = stops.get(i);
            Coordinate next = stops.get(i + 1);
            double before = distance(prior, point);
            double after = distance(point, next);
            double straight = before + after;
            double detour = legs.getJSONObject(i - 1).getDouble("distance")
                    + legs.getJSONObject(i).getDouble("distance") - straight;
            double turn = Math.abs(((bearing(point, next) - bearing(prior, point) + 540) % 360) - 180);
            if (before >= 55 && after >= 55 && turn <= 28 && detour >= Math.max(100, straight * 0.24)) {
                bearings.set(i, Math.round(bearing(prior, next)) % 360 + ",50");
            }
        }
        return bearings;
    }

    static List<Coordinate> repairDetours(JSONObject original, JSONObject adjusted, List<String> bearings)
            throws JSONException {
        if (!"Ok".equals(adjusted.optString("code"))) return Collections.emptyList();
        JSONArray before = original.getJSONArray("routes").getJSONObject(0).getJSONArray("legs");
        JSONArray after = adjusted.getJSONArray("routes").getJSONObject(0).getJSONArray("legs");
        JSONArray oldStops = original.getJSONArray("waypoints");
        JSONArray newStops = adjusted.getJSONArray("waypoints");
        int count = bearings.size();
        if (before.length() != count - 1 || after.length() != count - 1
                || oldStops.length() != count || newStops.length() != count) return Collections.emptyList();

        boolean[] replace = new boolean[count - 1];
        boolean changed = false;
        for (int i = 1; i < count - 1; i++) {
            if (bearings.get(i).isEmpty() || replace[i - 1]) continue;
            double saving = before.getJSONObject(i - 1).getDouble("distance") + before.getJSONObject(i).getDouble("distance")
                    - after.getJSONObject(i - 1).getDouble("distance") - after.getJSONObject(i).getDouble("distance");
            if (saving < 70 || newStops.getJSONObject(i).getDouble("distance") > 30
                    || !sameWaypoint(oldStops, newStops, i - 1) || !sameWaypoint(oldStops, newStops, i + 1)) continue;
            replace[i - 1] = true;
            replace[i] = true;
            changed = true;
        }
        if (!changed) return Collections.emptyList();

        List<Coordinate> path = new ArrayList<>();
        for (int i = 0; i < replace.length; i++) {
            JSONArray steps = (replace[i] ? after : before).getJSONObject(i).getJSONArray("steps");
            for (int j = 0; j < steps.length(); j++) {
                JSONArray points = steps.getJSONObject(j).getJSONObject("geometry").getJSONArray("coordinates");
                List<Coordinate> segment = parseCoordinates(points);
                if (segment.isEmpty() || (!path.isEmpty() && distance(path.get(path.size() - 1), segment.get(0)) > 2)) {
                    return Collections.emptyList();
                }
                for (Coordinate point : segment) {
                    if (path.isEmpty() || !path.get(path.size() - 1).equals(point)) path.add(point);
                }
            }
        }
        return path;
    }

    private static boolean sameWaypoint(JSONArray original, JSONArray adjusted, int index) throws JSONException {
        Coordinate a = parseCoordinate(original.getJSONObject(index).getJSONArray("location"));
        Coordinate b = parseCoordinate(adjusted.getJSONObject(index).getJSONArray("location"));
        return a != null && b != null && distance(a, b) <= 2;
    }

    private static double distance(Coordinate a, Coordinate b) {
        return METERS_PER_DEGREE * Math.hypot(b.lat() - a.lat(), east(a, b));
    }

    private static double bearing(Coordinate a, Coordinate b) {
        return (Math.toDegrees(Math.atan2(east(a, b), b.lat() - a.lat())) + 360) % 360;
    }

    private static double east(Coordinate a, Coordinate b) {
        return (b.lng() - a.lng()) * Math.cos(Math.toRadians((a.lat() + b.lat()) / 2));
    }

    static synchronized String read(String url) throws IOException {
        try {
            long elapsed = System.nanoTime() - lastRequest;
            if (lastRequest != 0 && elapsed < REQUEST_INTERVAL) {
                TimeUnit.NANOSECONDS.sleep(REQUEST_INTERVAL - elapsed);
            }
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            lastRequest = System.nanoTime();
            return Arrivals.readPage(url).body();
        } catch (InterruptedException cancelled) {
            Thread.currentThread().interrupt();
            throw new IOException("Routing request cancelled", cancelled);
        }
    }

    static List<Coordinate> parsePath(JSONObject response) throws JSONException {
        if (!"Ok".equals(response.optString("code"))) return Collections.emptyList();
        JSONObject geometry = response.getJSONArray("routes").getJSONObject(0).getJSONObject("geometry");
        if (!"LineString".equals(geometry.optString("type"))) return Collections.emptyList();
        return parseCoordinates(geometry.getJSONArray("coordinates"));
    }

    private static List<Coordinate> parseCoordinates(JSONArray pairs) throws JSONException {
        List<Coordinate> result = new ArrayList<>();
        for (int i = 0; i < pairs.length(); i++) {
            Coordinate coordinate = parseCoordinate(pairs.getJSONArray(i));
            if (coordinate == null) return Collections.emptyList();
            result.add(coordinate);
        }
        return result;
    }

    private static Coordinate parseCoordinate(JSONArray point) throws JSONException {
        return Arrivals.coordinate(point.getDouble(1), point.getDouble(0));
    }
}

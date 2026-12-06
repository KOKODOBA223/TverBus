package ru.tverbus.arrivals;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import ru.tverbus.arrivals.Arrivals.Stop;

final class LiveVehicles {
    private static final long MAX_AGE_SECONDS = 120;
    private static final double METERS_PER_DEGREE = 111_195;
    private static final double MIN_MOVEMENT_METERS = 12;
    private static final double MATCH_MARGIN_METERS = 30;
    private static final String VOLGA = "https://api.merlin.tvercard.ru/api/client/v1/vehicles"
            + "?left_lng=35.63&right_lng=36.23&top_lat=57.02&bottom_lat=56.71&period=120";

    record Position(double lat, double lng, Double bearing, int routeDirection, String id, String variant, long fixTime) {
        Position(double lat, double lng, Double bearing, int routeDirection) {
            this(lat, lng, bearing, routeDirection, "", "", 0);
        }

        boolean isValid() {
            return Double.isFinite(lat) && Double.isFinite(lng)
                    && lat >= -90 && lat <= 90 && lng >= -180 && lng <= 180;
        }
    }

    private LiveVehicles() {}

    static List<Position> volga(String route) throws IOException, JSONException {
        return volga(Collections.singleton(route)).get(route);
    }

    static Map<String, List<Position>> volga(Set<String> routes) throws IOException, JSONException {
        Arrivals.HttpPage page = Arrivals.readPage(VOLGA);
        return parseVolga(new JSONArray(page.body()), routes, displayTime(page.at(), Instant.now()));
    }

    static List<Position> parseVolga(JSONArray vehicles, String route, Instant now) {
        return parseVolga(vehicles, Collections.singleton(route), now).get(route);
    }

    static Map<String, List<Position>> parseVolga(JSONArray vehicles, Set<String> routes, Instant now) {
        Map<String, List<Position>> result = emptyRoutes(routes);
        for (int i = 0; i < vehicles.length(); i++) {
            JSONObject vehicle = vehicles.optJSONObject(i);
            if (vehicle == null || vehicle.optInt("vehicle_type_id") != 2) continue;
            List<Position> positions = matchingRoute(result, vehicle.optString("route_name"));
            if (positions == null) continue;
            try {
                Instant fix = Instant.parse(vehicle.optString("time_location"));
                if (isFresh(fix, now)) {
                    double course = vehicle.optDouble("course");
                    Double bearing = course >= 0 && course <= 360 ? course % 360 : null;
                    long routeId = vehicle.optLong("route_id", 0);
                    Position point = new Position(vehicle.optDouble("lat"), vehicle.optDouble("lng"), bearing, -1,
                            vehicle.optString("vehicle_id"), routeId > 0 ? "v:" + routeId : "", fix.toEpochMilli());
                    if (point.isValid()) positions.add(point);
                }
            } catch (DateTimeException invalid) {
                // A point without a timestamp cannot be displayed as live.
            }
        }
        return result;
    }

    static List<Position> yandex(Stop stop, String route) throws IOException, JSONException {
        return yandex(stop.lat(), stop.lng(), 13, Collections.singleton(route)).get(route);
    }

    static Map<String, List<Position>> yandex(double lat, double lng, int zoom, Set<String> routes)
            throws IOException, JSONException {
        String url = String.format(Locale.ROOT, "https://yandex.ru/maps/14/tver/transport/?ll=%.6f%%2C%.6f&z=%d",
                lng, lat, zoom);
        Arrivals.HttpPage page = Arrivals.readPage(url);
        Instant now = Instant.now();
        if (!isFresh(page.at(), now)) return emptyRoutes(routes);
        return parseYandex(Arrivals.state(page.body()), routes, displayTime(page.at(), now));
    }

    static List<Position> parseYandex(JSONObject state, String route, Instant now) throws JSONException {
        return parseYandex(state, Collections.singleton(route), now).get(route);
    }

    static Map<String, List<Position>> parseYandex(JSONObject state, Set<String> routes, Instant now)
            throws JSONException {
        JSONArray vehicles = state.getJSONObject("masstransit").getJSONArray("vehicles");
        Map<String, List<Position>> result = emptyRoutes(routes);
        for (int i = 0; i < vehicles.length(); i++) {
            JSONObject vehicle = vehicles.optJSONObject(i);
            if (vehicle == null) continue;
            JSONObject properties = vehicle.optJSONObject("properties");
            JSONObject meta = properties == null ? null : properties.optJSONObject("VehicleMetaData");
            JSONObject transport = meta == null ? null : meta.optJSONObject("Transport");
            if (transport == null || !"bus".equals(transport.optString("type"))) continue;
            List<Position> positions = matchingRoute(result, transport.optString("name"));
            if (positions == null) continue;
            Position position = positionAlongTrajectory(vehicle.optJSONArray("features"), now.getEpochSecond());
            String thread = transport.optString("threadId");
            if (position != null) positions.add(new Position(position.lat(), position.lng(), position.bearing(), -1,
                    meta.optString("id"), thread.isEmpty() ? "" : "y:" + thread, position.fixTime()));
        }
        return result;
    }

    static Map<String, List<Position>> emptyRoutes(Set<String> routes) {
        Map<String, List<Position>> result = new LinkedHashMap<>();
        for (String route : routes) result.put(route, new ArrayList<>());
        return result;
    }

    static List<Position> matchingRoute(Map<String, List<Position>> routes, String number) {
        for (Map.Entry<String, List<Position>> entry : routes.entrySet()) {
            if (Arrivals.sameName(number, entry.getKey())) return entry.getValue();
        }
        return null;
    }

    static void mergeBustime(List<Position> result, List<Position> positions) {
        List<Position> previousPages = new ArrayList<>(result);
        for (Position point : positions) {
            boolean repeated = false;
            for (Position previous : previousPages) {
                if (previous.routeDirection() == point.routeDirection()
                        && segmentLength(previous, point) * METERS_PER_DEGREE < MIN_MOVEMENT_METERS) {
                    repeated = true;
                    break;
                }
            }
            if (!repeated) result.add(point);
        }
    }

    private static Position positionAlongTrajectory(JSONArray features, long now) {
        if (features == null) return null;
        JSONArray selected = null;
        long newest = 0;
        long duration = 0;
        for (int i = 0; i < features.length(); i++) {
            JSONObject feature = features.optJSONObject(i);
            if (feature == null) continue;
            JSONObject props = feature.optJSONObject("properties");
            JSONObject segment = props == null ? null : props.optJSONObject("TrajectorySegmentMetaData");
            JSONObject geometry = feature.optJSONObject("geometry");
            JSONArray coords = geometry == null ? null : geometry.optJSONArray("coordinates");
            long starts = segment == null ? 0 : segment.optLong("time");
            if (starts < now - MAX_AGE_SECONDS || starts > now + 2 || starts < newest
                    || coords == null || coords.length() == 0) continue;
            selected = coords;
            newest = starts;
            duration = segment.optLong("duration");
        }
        if (selected == null) return null;
        List<Position> points = new ArrayList<>();
        for (int i = 0; i < selected.length(); i++) {
            JSONArray point = selected.optJSONArray(i);
            if (point != null) addValid(points, point.optDouble(1), point.optDouble(0), null, -1);
        }
        if (points.isEmpty()) return null;
        if (points.size() == 1 || duration <= 0) {
            Position point = points.get(points.size() - 1);
            return new Position(point.lat(), point.lng(), null, -1, "", "", newest * 1_000);
        }

        double fraction = Math.max(0, Math.min(1, (now - newest) / (double) duration));
        double distance = 0;
        for (int i = 1; i < points.size(); i++) distance += segmentLength(points.get(i - 1), points.get(i));
        double remaining = distance * fraction;
        for (int i = 1; i < points.size(); i++) {
            Position from = points.get(i - 1);
            Position to = points.get(i);
            double length = segmentLength(from, to);
            if (length > 0 && remaining <= length + Math.ulp(distance) * points.size()) {
                double part = Math.min(1, remaining / length);
                return new Position(from.lat() + (to.lat() - from.lat()) * part,
                        from.lng() + (to.lng() - from.lng()) * part, bearingBetween(from, to), -1,
                        "", "", Math.min(now, newest + duration) * 1_000);
            }
            remaining -= length;
        }
        return points.get(points.size() - 1);
    }

    private static double segmentLength(Position from, Position to) {
        return Math.hypot(to.lat() - from.lat(), eastwardDegrees(from, to));
    }

    private static double eastwardDegrees(Position from, Position to) {
        double latitude = Math.toRadians((from.lat() + to.lat()) / 2);
        return (to.lng() - from.lng()) * Math.cos(latitude);
    }

    private static double bearingBetween(Position from, Position to) {
        double angle = Math.atan2(eastwardDegrees(from, to), to.lat() - from.lat());
        return (Math.toDegrees(angle) + 360) % 360;
    }

    static List<Position> bustimeBearings(List<Position> previous, List<Position> current, long elapsedMs) {
        if (previous == null || previous.isEmpty() || elapsedMs <= 0 || elapsedMs > 90_000) return current;
        double maxDistance = elapsedMs * 0.025;
        List<Position> result = new ArrayList<>(current.size());
        for (Position point : current) {
            Position before = uniqueNearest(point, previous, maxDistance);
            // Bustime provides a route direction, but no stable identifier for each bus.
            // Require an unambiguous match in both snapshots before using its displacement.
            if (before != null && uniqueNearest(before, current, maxDistance) == point
                    && segmentLength(before, point) * METERS_PER_DEGREE >= MIN_MOVEMENT_METERS) {
                result.add(new Position(point.lat(), point.lng(), bearingBetween(before, point), point.routeDirection(),
                        point.id(), point.variant(), point.fixTime()));
            } else {
                result.add(point);
            }
        }
        return result;
    }

    private static Position uniqueNearest(Position point, List<Position> candidates, double maxDistance) {
        if (point.routeDirection() < 0) return null;
        Position nearest = null;
        double best = Double.POSITIVE_INFINITY;
        double runnerUp = Double.POSITIVE_INFINITY;
        for (Position candidate : candidates) {
            if (candidate.routeDirection() != point.routeDirection()) continue;
            double distance = segmentLength(point, candidate) * METERS_PER_DEGREE;
            if (distance < best) {
                runnerUp = best;
                best = distance;
                nearest = candidate;
            } else {
                runnerUp = Math.min(runnerUp, distance);
            }
        }
        return best <= maxDistance && runnerUp - best >= MATCH_MARGIN_METERS ? nearest : null;
    }

    static boolean isFresh(Instant time, Instant now) {
        return time != null && !time.isBefore(now.minusSeconds(MAX_AGE_SECONDS)) && !time.isAfter(now.plusSeconds(60));
    }

    private static Instant displayTime(Instant serverTime, Instant now) {
        // A slightly slow device clock should not discard the provider's current snapshot.
        return isFresh(serverTime, now) && serverTime.isAfter(now) ? serverTime : now;
    }

    static void addValid(List<Position> result, double lat, double lng, Double bearing, int routeDirection) {
        Position position = new Position(lat, lng, bearing, routeDirection);
        if (position.isValid()) result.add(position);
    }
}

package ru.tverbus.arrivals;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.net.ssl.HttpsURLConnection;

final class Arrivals {
    private static final String VOLGA = "https://api.merlin.tvercard.ru/api/client/v1";
    private static final String YANDEX = "https://yandex.ru/maps/14/tver/";
    private static final Pattern STATE = Pattern.compile(
            "<script\\b[^>]*\\bclass=\"state-view\"[^>]*>(.*?)</script>", Pattern.DOTALL);
    private static final Pattern STOP_ID = Pattern.compile("[A-Za-z0-9_-]{1,45}");

    enum Source {
        YANDEX("Яндекс Карты"), VOLGA("Волга"), BUSTIME("Bustime");
        final String label;
        Source(String label) { this.label = label; }
    }

    enum Kind {
        PREDICTION("Онлайн-прогноз"), SCHEDULE("По расписанию");
        final String label;
        Kind(String label) { this.label = label; }
    }

    record Stop(long id, String name, String address, double lat, double lng, String yandexId) {
        // The former Yandex-only record for the turn to Zubtsov is now linked to Volga.
        static long canonicalId(long id) { return id == 1003560328595L ? 28420L : id; }

        Stop {
            if (id != canonicalId(id)) {
                id = canonicalId(id);
                yandexId = "3560328595";
                lat = 56.3755302;
                lng = 34.6800033;
            }
        }

        Stop(long id, String name, String address, double lat, double lng) {
            this(id, name, address, lat, lng, null);
        }

        // Local IDs for platforms without a Volga station are outside the operator's namespace.
        boolean hasVolga() { return id < 1_000_000_000_000L; }
    }
    record Coordinate(double lat, double lng) {}
    record Route(long id, String number, String destination, List<Time> times, List<Coordinate> stops) {
        Route { number = routeNumber(number); }
    }
    record Time(Instant at, String direction, Kind kind) {}
    record Result(String status, List<Time> times) {}
    record YandexBranch(String id, String destination, List<Coordinate> stops, List<List<Coordinate>> paths) {}
    record YandexLine(List<YandexBranch> branches, Set<String> boardingIds) {}
    record YandexStop(String id, JSONObject data) {
        Result scheduled(String route, Instant now) throws JSONException {
            return data == null ? unavailable("Нет сохранённого плана") : yandexTimes(data, route, now, false);
        }

        Result forecast(String route, Instant now) throws JSONException {
            return data == null ? unavailable("Площадка не найдена в Яндекс Картах") : yandexTimes(data, route, now, true);
        }
    }

    static List<Stop> stops() throws IOException, JSONException {
        return parseStops(new JSONArray(read(VOLGA
                + "/stations?left_lng=35.72&right_lng=36.13&top_lat=56.99&bottom_lat=56.74")));
    }

    static List<Stop> parseStops(JSONArray data) throws JSONException {
        List<Stop> result = new ArrayList<>();
        for (int i = 0; i < data.length(); i++) {
            JSONObject row = data.getJSONObject(i);
            if (row.optInt("location_id") == 1) {
                result.add(new Stop(row.getLong("station_id"), row.getString("name"),
                        row.optString("address"), row.getDouble("lat"), row.getDouble("lng")));
            }
        }
        return result;
    }

    static String plannedSchedule(long platform, java.time.LocalDate date) throws IOException {
        return read(VOLGA + "/stations/" + platform + "/schedules?date=" + date);
    }

    static List<Route> volgaRoutes(Stop stop) throws IOException, JSONException {
        if (!stop.hasVolga()) return Collections.emptyList();
        return parseVolgaRoutes(new JSONArray(read(VOLGA + "/stations/" + stop.id() + "/routes")));
    }

    static Set<Long> routeStopsInTver(String number) throws IOException, JSONException {
        Set<Long> result = new LinkedHashSet<>();
        JSONArray catalog = new JSONArray(read(VOLGA + "/routes?location_id=1"));
        for (int i = 0; i < catalog.length(); i++) {
            JSONObject route = catalog.optJSONObject(i);
            if (route == null || route.optInt("location_id") != 1 || route.optInt("vehicle_type_id") != 2
                    || !sameName(number, route.optString("name"))) continue;
            long id = route.optLong("route_id", -1);
            if (id <= 0) continue;
            JSONArray stations = new JSONObject(read(VOLGA + "/routes/" + id)).optJSONArray("stations");
            for (int j = 0; stations != null && j < stations.length(); j++) {
                JSONObject station = stations.optJSONObject(j);
                if (station != null && station.optLong("station_id", -1) > 0) {
                    result.add(station.optLong("station_id"));
                }
            }
        }
        return result;
    }

    static Route volgaRoute(long routeId) throws IOException, JSONException {
        List<Route> routes = parseVolgaRoutes(new JSONArray()
                .put(new JSONObject(read(VOLGA + "/routes/" + routeId))));
        return routes.isEmpty() ? null : routes.get(0);
    }

    static List<Route> parseVolgaRoutes(JSONArray data) throws JSONException {
        List<Route> routes = new ArrayList<>();
        for (int i = 0; i < data.length(); i++) {
            JSONObject row = data.getJSONObject(i);
            if (row.optInt("vehicle_type_id") != 2 || row.optString("name").isEmpty()) {
                continue;
            }
            JSONArray stations = row.optJSONArray("stations");
            String destination = row.optString("end_station");
            if (destination.isEmpty() && stations != null && stations.length() > 0) {
                destination = stations.getJSONObject(stations.length() - 1).optString("name");
            }
            List<Time> times = new ArrayList<>();
            JSONArray estimates = row.optJSONArray("estimated_arrival");
            for (int j = 0; estimates != null && j < estimates.length(); j++) {
                addIsoTime(times, estimates.optString(j), destination);
            }
            List<Coordinate> points = new ArrayList<>();
            for (int j = 0; stations != null && j < stations.length(); j++) {
                JSONObject station = stations.optJSONObject(j);
                if (station == null) continue;
                Coordinate point = coordinate(station.optDouble("lat"), station.optDouble("lng"));
                if (point != null) points.add(point);
            }
            routes.add(new Route(row.optLong("route_id", 0), row.getString("name"), destination, times, points));
        }
        return routes;
    }

    static Result volga(List<Route> routes, String number, Instant now) {
        List<Time> times = new ArrayList<>();
        for (Route route : routes) {
            if (sameName(route.number(), number)) {
                times.addAll(route.times());
            }
        }
        return upcoming(times, now, "Ближайших онлайн-прогнозов нет");
    }

    static String findYandexStop(Stop stop) throws IOException, JSONException {
        // Empty means checked but ambiguous. Only legacy stops need text search.
        if (stop.yandexId() != null) return stop.yandexId();
        String query = encode("остановка " + stop.name() + " Тверь");
        String url = String.format(Locale.ROOT, "%s?mode=search&text=%s&ll=%.6f%%2C%.6f&z=16",
                YANDEX, query, stop.lng(), stop.lat());
        return matchYandexStop(state(read(url)), stop);
    }

    static String matchYandexStop(JSONObject state, Stop stop) throws JSONException {
        JSONArray stack = state.getJSONArray("stack");
        String best = "";
        double nearest = 85;
        for (int i = 0; i < stack.length(); i++) {
            JSONObject results = stack.getJSONObject(i).optJSONObject("results");
            JSONArray items = results == null ? null : results.optJSONArray("items");
            for (int j = 0; items != null && j < items.length(); j++) {
                JSONObject item = items.getJSONObject(j);
                String uri = item.optString("uri");
                String prefix = "ymapsbm1://transit/stop?id=";
                JSONArray coords = item.optJSONArray("coordinates");
                if (!uri.startsWith(prefix) || coords == null || coords.length() < 2
                        || !sameName(stop.name(), item.optString("title"))) {
                    continue;
                }
                String id = uri.substring(prefix.length()).split("&", 2)[0];
                double north = (coords.getDouble(1) - stop.lat()) * 111_200;
                double east = (coords.getDouble(0) - stop.lng()) * 111_200
                        * Math.cos(Math.toRadians(stop.lat()));
                double distance = Math.hypot(north, east);
                if (STOP_ID.matcher(id).matches() && distance < nearest) {
                    best = id;
                    nearest = distance;
                }
            }
        }
        return best;
    }

    static Result yandex(String id, String route, Instant now) throws IOException, JSONException {
        return yandexStop(id).forecast(route, now);
    }

    static YandexStop yandexStop(String id) throws IOException, JSONException {
        return !STOP_ID.matcher(id).matches() ? new YandexStop("", null)
                : new YandexStop(id, yandexStopData(state(read(YANDEX + "stops/" + id + "/")), id));
    }

    static JSONObject state(String page) throws JSONException {
        Matcher matcher = STATE.matcher(page);
        if (!matcher.find()) {
            throw new JSONException("No public map data in response");
        }
        return new JSONObject(matcher.group(1));
    }

    static Result parseYandex(JSONObject state, String id, String route, Instant now) throws JSONException {
        return yandexTimes(yandexStopData(state, id), route, now, true);
    }

    private static JSONObject yandexStopData(JSONObject state, String id) throws JSONException {
        JSONArray stack = state.getJSONArray("stack");
        for (int i = 0; i < stack.length(); i++) {
            JSONObject stops = stack.getJSONObject(i).optJSONObject("stops");
            JSONObject data = stops == null ? null : stops.optJSONObject("data");
            if (data != null && id.equals(data.optString("id"))) {
                return data;
            }
        }
        throw new JSONException("Requested stop not present");
    }

    static Coordinate coordinate(double lat, double lng) {
        return Double.isFinite(lat) && Double.isFinite(lng) && Math.abs(lat) <= 90 && Math.abs(lng) <= 180
                ? new Coordinate(lat, lng) : null;
    }

    static List<List<Coordinate>> yandexRoutePaths(YandexStop stop, String route)
            throws IOException, JSONException {
        YandexLine line = yandexRouteLine(stop, route);
        List<List<Coordinate>> paths = new ArrayList<>();
        for (YandexBranch branch : line.branches()) {
            if (line.boardingIds().contains(branch.id())) paths.addAll(branch.paths());
        }
        return paths;
    }

    static YandexLine yandexRouteLine(YandexStop stop, String route) throws IOException, JSONException {
        List<YandexBranch> branches = new ArrayList<>();
        Set<String> boarding = new LinkedHashSet<>();
        if (stop.data() == null) return new YandexLine(branches, boarding);
        JSONArray lines = stop.data().optJSONArray("transports");
        IOException unavailable = null;
        for (int i = 0; lines != null && i < lines.length(); i++) {
            JSONObject line = lines.optJSONObject(i);
            if (line == null || !"bus".equals(line.optString("type")) || !sameName(route, line.optString("name"))) continue;
            String uri = line.optString("uri");
            if (!uri.startsWith("ymapsbm1://transit/line?") || uri.length() > 1024) continue;
            StringBuilder encoded = new StringBuilder();
            for (byte value : uri.getBytes(StandardCharsets.UTF_8)) {
                encoded.append(Character.forDigit((value >> 4) & 15, 16));
                encoded.append(Character.forDigit(value & 15, 16));
            }
            try {
                branches.addAll(parseYandexBranches(state(read(YANDEX + "routes/bus_" + encode(line.optString("name"))
                        + "/" + encoded + "/")), route, line.optString("lineId")));
                JSONArray threads = line.optJSONArray("threads");
                for (int j = 0; threads != null && j < threads.length(); j++) {
                    JSONObject thread = threads.optJSONObject(j);
                    if (thread != null && !thread.optBoolean("noBoarding")) boarding.add(thread.optString("threadId"));
                }
            } catch (IOException error) {
                unavailable = error;
            }
        }
        if (branches.isEmpty() && unavailable != null) throw unavailable;
        return new YandexLine(branches, boarding);
    }

    static List<List<Coordinate>> parseYandexPaths(JSONObject state, String route, String lineId) {
        List<List<Coordinate>> paths = new ArrayList<>();
        for (YandexBranch branch : parseYandexBranches(state, route, lineId)) paths.addAll(branch.paths());
        return paths;
    }

    static List<YandexBranch> parseYandexBranches(JSONObject state, String route, String lineId) {
        List<YandexBranch> branches = new ArrayList<>();
        JSONArray stack = state.optJSONArray("stack");
        for (int i = 0; stack != null && i < stack.length(); i++) {
            JSONObject entry = stack.optJSONObject(i);
            JSONObject line = entry == null ? null : entry.optJSONObject("line");
            JSONObject data = line == null ? null : line.optJSONObject("data");
            JSONArray threads = data == null ? null : data.optJSONArray("threads");
            for (int j = 0; threads != null && j < threads.length(); j++) {
                JSONObject thread = threads.optJSONObject(j);
                JSONObject properties = thread == null ? null : thread.optJSONObject("properties");
                JSONObject meta = properties == null ? null : properties.optJSONObject("ThreadMetaData");
                if (meta == null || !"bus".equals(meta.optString("type")) || !sameName(route, meta.optString("name"))
                        || !lineId.equals(meta.optString("lineId"))) continue;
                List<Coordinate> stops = new ArrayList<>();
                List<List<Coordinate>> paths = new ArrayList<>();
                String destination = "";
                JSONArray features = thread.optJSONArray("features");
                for (int k = 0; features != null && k < features.length(); k++) {
                    JSONObject feature = features.optJSONObject(k);
                    if (feature == null) continue;
                    JSONArray stop = feature.optJSONArray("coordinates");
                    Coordinate platform = parseCoordinate(stop);
                    if (platform != null) {
                        stops.add(platform);
                        destination = feature.optString("name");
                    }
                    JSONArray points = feature.optJSONArray("points");
                    List<Coordinate> segment = new ArrayList<>();
                    for (int p = 0; points != null && p < points.length(); p++) {
                        Coordinate point = parseCoordinate(points.optJSONArray(p));
                        if (point == null) {
                            appendRouteSegment(paths, segment);
                            segment = new ArrayList<>();
                        } else segment.add(point);
                    }
                    appendRouteSegment(paths, segment);
                }
                if (!paths.isEmpty()) branches.add(new YandexBranch(meta.optString("id"), destination, stops, paths));
            }
        }
        return branches;
    }

    private static Coordinate parseCoordinate(JSONArray pair) {
        return pair == null ? null : coordinate(pair.optDouble(1), pair.optDouble(0));
    }

    private static void appendRouteSegment(List<List<Coordinate>> paths, List<Coordinate> segment) {
        if (segment.size() < 2) return;
        List<Coordinate> tail = paths.isEmpty() ? null : paths.get(paths.size() - 1);
        if (tail != null && tail.get(tail.size() - 1).equals(segment.get(0))) {
            tail.addAll(segment.subList(1, segment.size()));
        } else {
            paths.add(segment);
        }
    }

    private static Result yandexTimes(JSONObject data, String route, Instant now, boolean live) throws JSONException {
        List<Time> times = new ArrayList<>();
        long pageAge = now.getEpochSecond() - data.getLong("currentTime") / 1000;
        boolean fresh = live && pageAge >= -120 && pageAge <= 180;
        JSONArray lines = data.optJSONArray("transports");
        for (int i = 0; lines != null && i < lines.length(); i++) {
            JSONObject line = lines.getJSONObject(i);
            if (!"bus".equals(line.optString("type")) || !sameName(route, line.optString("name"))) {
                continue;
            }
            JSONArray threads = line.getJSONArray("threads");
            for (int j = 0; j < threads.length(); j++) {
                JSONObject thread = threads.getJSONObject(j);
                if (!thread.optBoolean("noBoarding")) {
                    addYandexThread(times, thread, fresh);
                }
            }
        }
        return upcoming(times, now, "Ближайших прибытий в карточке нет");
    }

    private static void addYandexThread(List<Time> times, JSONObject thread, boolean fresh) throws JSONException {
        JSONArray stops = thread.optJSONArray("EssentialStops");
        String direction = stops != null && stops.length() > 0
                ? stops.getJSONObject(stops.length() - 1).optString("name") : "";
        JSONObject brief = thread.optJSONObject("BriefSchedule");
        JSONArray events = brief == null ? null : brief.optJSONArray("Events");
        for (int i = 0; events != null && i < events.length(); i++) {
            JSONObject event = events.getJSONObject(i);
            JSONObject estimated = event.optJSONObject("Estimated");
            JSONObject scheduled = event.optJSONObject("Scheduled");
            long eta = fresh && estimated != null ? estimated.optLong("value", 0) : 0;
            long time = eta > 0 ? eta : scheduled == null ? 0 : scheduled.optLong("value", 0);
            if (time > 0 && time < 10_000_000_000L) {
                times.add(new Time(Instant.ofEpochSecond(time), direction,
                        eta > 0 ? Kind.PREDICTION : Kind.SCHEDULE));
            }
        }
    }

    static Result unavailable(String reason) {
        return new Result(reason, new ArrayList<>());
    }

    static Result upcoming(List<Time> times, Instant now, String empty) {
        List<Time> remaining = new ArrayList<>();
        Instant last = now.plusSeconds(24 * 3600);
        for (Time time : times) {
            if (time.at().isAfter(now) && time.at().isBefore(last) && !remaining.contains(time)) {
                remaining.add(time);
            }
        }
        remaining.sort(Comparator.comparing(Time::at));
        return new Result(empty, remaining);
    }

    private static void addIsoTime(List<Time> times, String text, String direction) {
        try {
            times.add(new Time(Instant.parse(text), direction, Kind.PREDICTION));
        } catch (java.time.DateTimeException ignored) {
            // Some routes have no current estimate.
        }
    }

    static String routeNumber(String raw) {
        String value = raw.trim();
        if (value.equals("177.")) return "177";
        if (value.equalsIgnoreCase("125p") || value.equalsIgnoreCase("125р")) return "125р";
        if (value.equalsIgnoreCase("33k") || value.equalsIgnoreCase("33к")) return "33к";
        if (value.equalsIgnoreCase("513t") || value.equalsIgnoreCase("513т")) return "513т";
        if (value.equals("8173 (Тверь – Весьегонск)")) return "8173";
        return value;
    }

    static boolean sameName(String a, String b) {
        return normalized(routeNumber(a)).equals(normalized(routeNumber(b)));
    }

    private static String normalized(String value) {
        return value.toLowerCase(Locale.ROOT).replace('ё', 'е').replace('–', '-')
                .replace('—', '-').replaceAll("[«»\"\\s]+", "");
    }

    static String encode(String value) throws IOException {
        return URLEncoder.encode(value, StandardCharsets.UTF_8.name());
    }

    // Share simultaneous route and forecast reads, never retain a completed live response.
    private static final ConcurrentHashMap<String, FutureTask<HttpPage>> pendingPages = new ConcurrentHashMap<>();

    private static String read(String url) throws IOException {
        while (!Thread.currentThread().isInterrupted()) {
            FutureTask<HttpPage> task = new FutureTask<>(() -> readPage(url));
            FutureTask<HttpPage> running = pendingPages.putIfAbsent(url, task);
            if (running == null) {
                try {
                    task.run();
                } finally {
                    pendingPages.remove(url, task);
                }
            } else {
                task = running;
            }
            try {
                return task.get().body();
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            } catch (ExecutionException failed) {
                Throwable cause = failed.getCause();
                // Another screen may have cancelled the owner of this shared read.
                if (running != null && cause instanceof ReadCancelled) {
                    pendingPages.remove(url, task);
                    continue;
                }
                if (cause instanceof IOException) throw (IOException) cause;
                throw new IOException(cause);
            }
        }
        throw new ReadCancelled();
    }

    private static final class ReadCancelled extends IOException {}

    private static void checkReading() throws ReadCancelled {
        if (Thread.currentThread().isInterrupted()) throw new ReadCancelled();
    }

    record HttpPage(String body, Instant at) {}

    static final class HttpStatusException extends IOException {
        final int status;
        final long retryAfterSeconds;

        HttpStatusException(int status, long retryAfterSeconds) {
            super("Unexpected HTTP response: " + status);
            this.status = status;
            this.retryAfterSeconds = retryAfterSeconds;
        }
    }

    // Separate outages of the vehicle feed from failures on a stop page.
    static final class FeedHealth {
        private int failures;
        private long until, latency = -1;
        private boolean probing;
        synchronized boolean start(long now) {
            if (now < until || probing) return false;
            probing = until != 0;
            return true;
        }

        synchronized void finish(long now, long elapsed, boolean failed, long retrySeconds, boolean cancelled) {
            probing = false;
            if (cancelled) return;
            latency = elapsed;
            if (!failed) {
                failures = 0;
                until = 0;
            } else if (++failures >= 3 || retrySeconds > 0) {
                long seconds = Math.max(retrySeconds, 30L << Math.min(3, Math.max(0, failures - 3)));
                until = Math.max(until, now + Math.min(seconds, 3600) * 1000);
            }
        }

        synchronized String status(long now) {
            if (probing) return "проверка";
            if (now < until) return "пауза " + ((until - now + 999) / 1000) + " с";
            if (until != 0) return "ждём запроса";
            if (latency < 0) return "—";
            return (failures > 0 ? "ошибка · " : "") + latency + " мс";
        }
    }

    private static final ConcurrentHashMap<String, FeedHealth> feeds = new ConcurrentHashMap<>();

    private static long monotonicMs() { return System.nanoTime() / 1_000_000L; }

    static String feedStatus(Source source, boolean vehicles) {
        FeedHealth feed = feeds.get(source.name() + vehicles);
        return feed == null ? "—" : feed.status(monotonicMs());
    }

    static HttpPage readPage(String url) throws IOException {
        checkReading();
        Source source = url.startsWith(VOLGA) ? Source.VOLGA : url.startsWith("https://yandex.ru/")
                ? Source.YANDEX : url.startsWith("https://ru.busti.me/") ? Source.BUSTIME : null;
        if (source == null) return downloadPage(url);
        boolean vehicles = url.startsWith(VOLGA + "/vehicles") || url.startsWith(YANDEX + "transport/");
        FeedHealth feed = feeds.computeIfAbsent(source.name() + vehicles, key -> new FeedHealth());
        long start = monotonicMs();
        if (!feed.start(start)) throw new IOException("Feed cooling down");
        boolean failed = true;
        long retry = 0;
        try {
            HttpPage page = downloadPage(url);
            failed = false;
            return page;
        } catch (HttpStatusException error) {
            failed = error.status >= 500 || error.status == 408 || error.status == 429;
            if (failed) retry = error.retryAfterSeconds;
            throw error;
        } finally {
            long end = monotonicMs();
            feed.finish(end, end - start, failed, retry, Thread.currentThread().isInterrupted());
        }
    }

    private static HttpPage downloadPage(String url) throws IOException {
        checkReading();
        HttpsURLConnection connection = (HttpsURLConnection) new URL(url).openConnection();
        connection.setConnectTimeout(8_000);
        connection.setReadTimeout(8_000);
        connection.setInstanceFollowRedirects(false);
        connection.setRequestProperty("User-Agent", "TverBus-Android/0.5");
        try {
            int status = connection.getResponseCode();
            checkReading();
            if (status != 200) {
                long retryAt = connection.getHeaderFieldDate("Retry-After", 0);
                long seconds = retryAt > 0 ? (retryAt - System.currentTimeMillis()) / 1000
                        : connection.getHeaderFieldInt("Retry-After", 0);
                throw new HttpStatusException(status, seconds);
            }
            long date = connection.getDate();
            int age = connection.getHeaderFieldInt("Age", 0);
            if (age > 0 && date > 0) date = Math.min(date, System.currentTimeMillis() - age * 1000L);
            Instant pageTime = date > 0 ? Instant.ofEpochMilli(date) : null;
            try (InputStreamReader reader = new InputStreamReader(
                    connection.getInputStream(), StandardCharsets.UTF_8)) {
                StringBuilder body = new StringBuilder();
                char[] buffer = new char[4096];
                int count;
                while ((count = reader.read(buffer)) != -1) {
                    checkReading();
                    if (body.length() + count > 3_000_000) {
                        throw new IOException("Response is too large");
                    }
                    body.append(buffer, 0, count);
                }
                return new HttpPage(body.toString(), pageTime);
            }
        } finally {
            connection.disconnect();
        }
    }
}

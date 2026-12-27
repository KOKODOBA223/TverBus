package ru.tverbus.arrivals;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import ru.tverbus.arrivals.Arrivals.Kind;
import ru.tverbus.arrivals.Arrivals.Result;
import ru.tverbus.arrivals.Arrivals.Stop;
import ru.tverbus.arrivals.Arrivals.Time;

final class Bustime {
    private static final String CITY = "https://ru.busti.me/tver";
    private static final ZoneId TVER = ZoneId.of("Europe/Moscow");
    private static final int MAX_PLATFORM_DISTANCE_METERS = 55;
    private static final Duration DIRECTORY_LIFETIME = Duration.ofHours(12);
    private static final Duration MAX_PAGE_AGE = Duration.ofMinutes(3);
    private static final Duration MAX_WAIT = Duration.ofHours(4);

    private static final Pattern STOP_LINK = Pattern.compile(
            "<a class=\"st-name\" href=\"(/tver/stop/[a-z0-9-]+/)\">([^<]+)</a>");
    private static final Pattern PLATFORM_LIST = Pattern.compile(
            "\\bvar\\s+astops\\s*=\\s*\\{(.*?)\\};", Pattern.DOTALL);
    private static final Pattern PLATFORM = Pattern.compile(
            "\\bid:\\s*\\d+,\\s*name:\\s*\"(?:\\\\.|[^\"\\\\])*\","
                    + "(?:\\s*slug:\\s*\"[a-z0-9-]+\",)?"
                    + "\\s*moveto:\\s*(\"(?:\\\\.|[^\"\\\\])*\")"
                    + ",\\s*x:\\s*(-?\\d+(?:\\.\\d+)?),\\s*y:\\s*(-?\\d+(?:\\.\\d+)?)");
    private static final Pattern PANEL = Pattern.compile("<div class=\"stop-dir-panel\">");
    private static final Pattern DIRECTION = Pattern.compile(
            "<div class=\"stop-dir-name\">(.*?)</div>", Pattern.DOTALL);
    private static final Pattern TABLE = Pattern.compile(
            "<table class=\"stop-timetable\"[^>]*>(.*?)</table>", Pattern.DOTALL);
    private static final Pattern ROW = Pattern.compile(
            "<tr>\\s*<td class=\"stop-time\">\\s*((?:[01]\\d|2[0-3]):[0-5]\\d)\\s*</td>\\s*"
                    + "<td class=\"stop-buses-cell\">(.*?)(?=</td>|</tr>|</tbody>|$)", Pattern.DOTALL);
    private static final Pattern BUS = Pattern.compile(
            "<a\\b[^>]*href=\"/tver/bus-[^\"/]+/\"[^>]*>([^<]+)</a>");
    private static final Pattern VEHICLES = Pattern.compile(
            "<script\\b[^>]*\\bid=\"stop-vehicles\"[^>]*>(.*?)</script>", Pattern.DOTALL);

    private Map<String, List<String>> directory = new HashMap<>();
    private Instant directoryUpdated;
    private Instant retryAfter;
    private StopPage cachedPage;
    private long cachedStopId;
    private Instant cachedAt;

    private record StopPage(Arrivals.HttpPage page, Match match, String status) {}

    static Result terminalPlan(Stop stop, String number) throws IOException, JSONException {
        if (!number.matches("[0-9]{1,4}[а-яА-ЯёЁa-zA-Z]{0,3}")) return Arrivals.unavailable("Нет плана отправлений");
        Arrivals.HttpPage page = Arrivals.readPage(CITY + "/bus-" + Arrivals.encode(number.toLowerCase(Locale.ROOT)) + "/");
        return LayerSchedule.terminal(page.body(), stop, page.at(), Instant.now());
    }

    synchronized Result fetch(Stop stop, String route) throws IOException, JSONException {
        StopPage stopPage = loadStopPage(stop);
        if (stopPage.page() == null) return Arrivals.unavailable(stopPage.status());
        Arrivals.HttpPage page = stopPage.page();
        return parseArrivals(page.body(), stopPage.match(), route, page.at(), Instant.now());
    }

    synchronized Map<String, Result> forecasts(Stop stop, List<String> routes) throws IOException, JSONException {
        StopPage stopPage = loadStopPage(stop);
        if (stopPage.page() == null) return Collections.emptyMap();
        Arrivals.HttpPage page = stopPage.page();
        Instant now = Instant.now();
        Map<String, Result> results = new HashMap<>();
        for (String route : routes) {
            results.put(route, parseArrivals(page.body(), stopPage.match(), route, page.at(), now));
        }
        return results;
    }

    synchronized List<LiveVehicles.Position> vehicles(Stop stop, String route) throws IOException, JSONException {
        return vehicles(stop, Collections.singleton(route)).get(route);
    }

    synchronized Map<String, List<LiveVehicles.Position>> vehicles(Stop stop, Set<String> routes)
            throws IOException, JSONException {
        StopPage stopPage = loadStopPage(stop);
        if (stopPage.page() == null) throw new IOException(stopPage.status());
        if (!LiveVehicles.isFresh(stopPage.page().at(), Instant.now())) return LiveVehicles.emptyRoutes(routes);
        return parseVehicles(stopPage.page().body(), routes);
    }

    static List<LiveVehicles.Position> parseVehicles(String html, String route) throws JSONException {
        return parseVehicles(html, Collections.singleton(route)).get(route);
    }

    static Map<String, List<LiveVehicles.Position>> parseVehicles(String html, Set<String> routes) throws JSONException {
        Map<String, List<LiveVehicles.Position>> result = LiveVehicles.emptyRoutes(routes);
        Matcher script = VEHICLES.matcher(html);
        if (!script.find()) return result;
        JSONArray items = new JSONArray(script.group(1));
        for (int i = 0; i < items.length(); i++) {
            JSONObject vehicle = items.optJSONObject(i);
            if (vehicle == null) continue;
            int type = vehicle.optInt("tt", -1);
            if (type == 0 || type == 5) {
                List<LiveVehicles.Position> positions = LiveVehicles.matchingRoute(result, vehicle.optString("n"));
                if (positions != null) {
                    LiveVehicles.addValid(positions, vehicle.optDouble("y"), vehicle.optDouble("x"),
                            null, vehicle.optInt("d", -1));
                }
            }
        }
        return result;
    }

    private StopPage loadStopPage(Stop stop) throws IOException, JSONException {
        Instant now = Instant.now();
        if (cachedPage != null && cachedStopId == stop.id() && now.isBefore(cachedAt.plusSeconds(25))) {
            return cachedPage;
        }
        if (retryAfter != null && now.isBefore(retryAfter)) {
            return new StopPage(null, null, "Bustime временно ограничил обновления");
        }

        try {
            if (directoryUpdated == null || now.isAfter(directoryUpdated.plus(DIRECTORY_LIFETIME))) {
                directory = parseDirectory(Arrivals.readPage(CITY + "/stop/").body());
                directoryUpdated = now;
            }
            List<String> paths = directory.get(stopNameKey(stop.name()));
            if (paths == null || paths.size() > 3) {
                return new StopPage(null, null, "Не удалось сопоставить площадку с Bustime");
            }

            Match nearest = null;
            Arrivals.HttpPage nearestPage = null;
            for (String path : paths) {
                Arrivals.HttpPage page = Arrivals.readPage("https://ru.busti.me" + path);
                Match match = findPlatform(page.body(), stop);
                if (match != null && (nearest == null || match.distance() < nearest.distance())) {
                    nearest = match;
                    nearestPage = page;
                }
            }
            if (nearest == null) {
                return new StopPage(null, null, "Площадка не найдена в Bustime");
            }
            cachedPage = new StopPage(nearestPage, nearest, "");
            cachedStopId = stop.id();
            cachedAt = Instant.now();
            return cachedPage;
        } catch (Arrivals.HttpStatusException failure) {
            if (failure.status == 429) {
                retryAfter = Instant.now().plusSeconds(Math.max(120, failure.retryAfterSeconds));
                return new StopPage(null, null, "Bustime временно ограничил обновления");
            }
            throw failure;
        }
    }

    static Map<String, List<String>> parseDirectory(String html) throws JSONException {
        Map<String, List<String>> stops = new HashMap<>();
        Matcher links = STOP_LINK.matcher(html);
        while (links.find()) {
            List<String> paths = stops.computeIfAbsent(stopNameKey(unescape(links.group(2))),
                    name -> new ArrayList<>());
            String path = links.group(1);
            if (!paths.contains(path)) paths.add(path);
        }
        if (stops.isEmpty()) throw new JSONException("Bustime stop directory missing");
        return stops;
    }

    static Match findPlatform(String html, Stop stop) throws JSONException {
        Matcher list = PLATFORM_LIST.matcher(html);
        if (!list.find()) return null;
        Matcher item = PLATFORM.matcher(list.group(1));
        List<String> directions = new ArrayList<>();
        double best = MAX_PLATFORM_DISTANCE_METERS;
        int bestIndex = -1;
        boolean ambiguous = false;
        while (item.find()) {
            String direction = new JSONArray("[" + item.group(1) + "]").getString(0);
            double east = (Double.parseDouble(item.group(2)) - stop.lng()) * 111_200
                    * Math.cos(Math.toRadians(stop.lat()));
            double north = (Double.parseDouble(item.group(3)) - stop.lat()) * 111_200;
            double distance = Math.hypot(east, north);
            if (distance < best) {
                ambiguous = bestIndex >= 0 && best - distance < 5;
                best = distance;
                bestIndex = directions.size();
            } else if (bestIndex >= 0 && distance - best < 5) {
                ambiguous = true;
            }
            directions.add(direction);
        }
        return bestIndex < 0 || ambiguous ? null : new Match(bestIndex, best, directions);
    }

    static Result parseArrivals(String html, Match match, String route, Instant pageTime, Instant now)
            throws JSONException {
        if (pageTime == null) return Arrivals.unavailable("Не удалось проверить свежесть прогноза Bustime");
        Duration age = Duration.between(pageTime, now);
        if (age.compareTo(MAX_PAGE_AGE) > 0 || age.compareTo(Duration.ofMinutes(-2)) < 0) {
            return Arrivals.unavailable("Прогноз Bustime устарел");
        }

        String[] panels = PANEL.split(html);
        if (panels.length != match.directions().size() + 1) {
            throw new JSONException("Bustime stop directions did not match");
        }
        for (int i = 0; i < match.directions().size(); i++) {
            Matcher heading = DIRECTION.matcher(panels[i + 1]);
            if (!heading.find() || !stopNameKey(unescape(heading.group(1).replaceAll("<[^>]+>", "")))
                    .equals(stopNameKey(match.directions().get(i)))) {
                throw new JSONException("Mismatch between Bustime platform and table");
            }
        }

        List<Time> arrivals = new ArrayList<>();
        Matcher table = TABLE.matcher(panels[match.index() + 1]);
        if (table.find()) {
            Matcher rows = ROW.matcher(table.group(1));
            while (rows.find()) {
                Matcher buses = BUS.matcher(rows.group(2));
                while (buses.find()) {
                    if (Arrivals.sameName(route, unescape(buses.group(1)))) {
                        Instant at = nextTime(LocalTime.parse(rows.group(1)), pageTime);
                        if (at.isAfter(now) && !at.isAfter(pageTime.plus(MAX_WAIT))) {
                            String nextStop = match.directions().get(match.index());
                            arrivals.add(new Time(at, nextStop.isEmpty() ? "" : "В сторону «" + nextStop + "»",
                                    Kind.PREDICTION));
                        }
                        break;
                    }
                }
            }
        }
        return Arrivals.upcoming(arrivals, now, "Ближайших онлайн-прогнозов нет");
    }

    private static Instant nextTime(LocalTime time, Instant pageTime) {
        ZonedDateTime page = pageTime.atZone(TVER);
        ZonedDateTime arrival = page.toLocalDate().atTime(time).atZone(TVER);
        if (arrival.isBefore(page.minusHours(12))) arrival = arrival.plusDays(1);
        return arrival.toInstant();
    }

    static String stopNameKey(String name) {
        String expanded = name.toLowerCase(Locale.ROOT).replace('ё', 'е')
                .replaceAll("пр[.\\s-]*кт\\.?|просп\\.", "проспект")
                .replaceAll("б[.\\s-]*р\\.?|бульв\\.", "бульвар");
        expanded = expanded.replaceAll("(?<![а-я])пл\\.", "площадь")
                .replaceAll("(?<![а-я])ул\\.", "улица")
                .replaceAll("(?<![а-я])наб\\.", "набережная")
                .replaceAll("(?<![а-я])пер\\.", "переулок")
                .replaceAll("(?<![а-я])мкр\\.", "микрорайон")
                .replaceAll("(?<![а-я])им\\.", "имени")
                .replaceAll("(?<![а-я])тц(?![а-я])", "торговый центр")
                .replaceAll("(?<![а-я])ж\\s*/\\s*д(?![а-я])", "железнодорожный")
                .replaceAll("[^а-яa-z0-9]+", " ").trim();
        String[] words = expanded.split("\\s+");
        Arrays.sort(words);
        return String.join(" ", words);
    }

    private static String unescape(String text) {
        return text.replace("&nbsp;", " ").replace("&#39;", "'").replace("&#x27;", "'")
                .replace("&quot;", "\"").replace("&amp;", "&");
    }

    record Match(int index, double distance, List<String> directions) {}
}

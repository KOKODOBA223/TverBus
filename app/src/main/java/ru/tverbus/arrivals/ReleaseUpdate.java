package ru.tverbus.arrivals;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.regex.Pattern;

record ReleaseUpdate(String version, String url, Channel channel) {
    enum Channel { GLOBAL, MICRO }

    private static final String REPOSITORY = "KOKODOBA223/TverBus";
    private static final String RELEASES_ENDPOINT = "https://api.github.com/repos/" + REPOSITORY + "/releases";
    private static final Pattern VERSION = Pattern.compile("v?[0-9]{1,6}\\.[0-9]{1,6}\\.[0-9]{1,6}");
    private static final int PAGE_SIZE = 30;

    static ReleaseUpdate latestGlobal(String installed) throws IOException, JSONException {
        JSONObject release = new JSONObject(Arrivals.readPage(RELEASES_ENDPOINT + "/latest").body());
        return eligible(release, installed, Channel.GLOBAL);
    }

    static ReleaseUpdate latestMicro(String installed) throws IOException, JSONException {
        ReleaseUpdate newest = null;
        for (int page = 1; ; page++) {
            JSONArray releases = new JSONArray(Arrivals.readPage(
                    RELEASES_ENDPOINT + "?per_page=" + PAGE_SIZE + "&page=" + page).body());
            newest = latestMicroOnPage(releases, installed, newest);
            if (releases.length() < PAGE_SIZE) return newest;
        }
    }

    static ReleaseUpdate latestMicroOnPage(JSONArray releases, String installed, ReleaseUpdate newest) {
        for (int i = 0; i < releases.length(); i++) {
            JSONObject release = releases.optJSONObject(i);
            if (release == null) continue;
            String minimumVersion = newest == null ? installed : newest.version();
            ReleaseUpdate candidate = eligible(release, minimumVersion, Channel.MICRO);
            if (candidate != null) newest = candidate;
        }
        return newest;
    }

    static ReleaseUpdate eligible(JSONObject release, String installed, Channel channel) {
        String tag = release.optString("tag_name");
        if (release.optBoolean("draft") || release.optBoolean("prerelease") != (channel == Channel.MICRO)
                || !newer(tag, installed)) return null;
        JSONArray assets = release.optJSONArray("assets");
        String prefix = "https://github.com/" + REPOSITORY + "/releases/download/" + tag + "/";
        for (int i = 0; assets != null && i < assets.length(); i++) {
            JSONObject asset = assets.optJSONObject(i);
            if (asset == null) continue;
            String download = asset.optString("browser_download_url");
            if ("uploaded".equals(asset.optString("state")) && asset.optString("name").endsWith(".apk")
                    && download.startsWith(prefix) && download.endsWith(".apk")) {
                return new ReleaseUpdate(tag, download, channel);
            }
        }
        return null;
    }

    private static boolean newer(String candidate, String installed) {
        if (installed == null || !VERSION.matcher(candidate).matches() || !VERSION.matcher(installed).matches()) {
            return false;
        }
        String[] offered = candidate.replaceFirst("^v", "").split("\\.");
        String[] current = installed.replaceFirst("^v", "").split("\\.");
        for (int i = 0; i < 3; i++) {
            int order = Integer.compare(Integer.parseInt(offered[i]), Integer.parseInt(current[i]));
            if (order != 0) return order > 0;
        }
        return false;
    }
}

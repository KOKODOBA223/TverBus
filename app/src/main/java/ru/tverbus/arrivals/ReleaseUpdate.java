package ru.tverbus.arrivals;

import org.json.JSONArray;
import org.json.JSONException;

import java.io.IOException;
import org.json.JSONObject;

record ReleaseUpdate(String version, String url) {
    private static final String REPOSITORY = "KOKODOBA223/TverBus";

    static ReleaseUpdate latest(String installed) throws IOException, JSONException {
        JSONObject release = new JSONObject(Arrivals.readPage(
                "https://api.github.com/repos/" + REPOSITORY + "/releases/latest").body());
        String tag = release.optString("tag_name");
        if (!newer(tag, installed) || release.optBoolean("draft") || release.optBoolean("prerelease")) return null;
        JSONArray assets = release.optJSONArray("assets");
        for (int i = 0; assets != null && i < assets.length(); i++) {
            JSONObject asset = assets.getJSONObject(i);
            String download = asset.optString("browser_download_url");
            String prefix = "https://github.com/" + REPOSITORY + "/releases/download/" + tag + "/";
            if ("uploaded".equals(asset.optString("state")) && asset.optString("name").endsWith(".apk")
                    && download.startsWith(prefix) && download.endsWith(".apk")) {
                return new ReleaseUpdate(tag, download);
            }
        }
        return null;
    }

    static boolean newer(String candidate, String installed) {
        if (installed == null || !candidate.matches("v?[0-9]{1,6}\\.[0-9]{1,6}\\.[0-9]{1,6}")
                || !installed.matches("[0-9]{1,6}\\.[0-9]{1,6}\\.[0-9]{1,6}")) return false;
        String[] offered = candidate.replaceFirst("^v", "").split("\\.");
        String[] current = installed.split("\\.");
        for (int i = 0; i < 3; i++) {
            int order = Integer.compare(Integer.parseInt(offered[i]), Integer.parseInt(current[i]));
            if (order != 0) return order > 0;
        }
        return false;
    }
}

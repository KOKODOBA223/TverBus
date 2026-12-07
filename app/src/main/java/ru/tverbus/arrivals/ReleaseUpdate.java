package ru.tverbus.arrivals;

import android.util.Xml;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserException;

import java.io.IOException;
import java.io.StringReader;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import javax.net.ssl.HttpsURLConnection;
import java.util.regex.Pattern;

record ReleaseUpdate(String version, String url, Channel channel) {
    enum Channel { GLOBAL, MICRO }

    private static final String REPOSITORY = "KOKODOBA223/TverBus";
    private static final String RELEASES_PAGE = "https://github.com/" + REPOSITORY + "/releases";
    private static final String MICRO_TITLE_SUFFIX = " · микро-релиз";
    private static final String RELEASES_ENDPOINT = "https://api.github.com/repos/" + REPOSITORY + "/releases";
    private static final Pattern VERSION = Pattern.compile("v?[0-9]{1,6}\\.[0-9]{1,6}\\.[0-9]{1,6}");
    private static final int PAGE_SIZE = 30;

    static ReleaseUpdate latestGlobal(String installed) throws IOException, JSONException {
        JSONObject release = new JSONObject(Arrivals.readPage(RELEASES_ENDPOINT + "/latest").body());
        return eligible(release, installed, Channel.GLOBAL);
    }

    static ReleaseUpdate latestMicro(String installed) throws IOException, JSONException {
        try {
            return latestMicroFromApi(installed);
        } catch (IOException | JSONException unavailable) {
            return latestMicroFromFeed(installed);
        }
    }

    private static ReleaseUpdate latestMicroFromApi(String installed) throws IOException, JSONException {
        ReleaseUpdate newest = null;
        for (int page = 1; ; page++) {
            JSONArray releases = new JSONArray(Arrivals.readPage(
                    RELEASES_ENDPOINT + "?per_page=" + PAGE_SIZE + "&page=" + page).body());
            newest = latestMicroOnPage(releases, installed, newest);
            if (releases.length() < PAGE_SIZE) return newest;
        }
    }

    private static ReleaseUpdate latestMicroFromFeed(String installed) throws IOException {
        String feed = Arrivals.readPage(RELEASES_PAGE + ".atom").body();
        for (String tag : microTagsFromFeed(feed, installed)) {
            String filename = "TverBus-" + tag.replaceFirst("^v", "") + ".apk";
            String url = RELEASES_PAGE + "/download/" + tag + "/" + filename;
            if (apkAvailable(url)) return new ReleaseUpdate(tag, url, Channel.MICRO);
        }
        return null;
    }

    static List<String> microTagsFromFeed(String feed, String installed) throws IOException {
        List<String> candidates = new ArrayList<>();
        String tagPrefix = RELEASES_PAGE + "/tag/";
        String title = "";
        String link = "";
        try {
            XmlPullParser parser = Xml.newPullParser();
            parser.setInput(new StringReader(feed));
            parser.nextTag();
            parser.require(XmlPullParser.START_TAG, null, "feed");
            for (int event = parser.next(); event != XmlPullParser.END_DOCUMENT; event = parser.next()) {
                if (event == XmlPullParser.START_TAG && parser.getDepth() == 2 && "entry".equals(parser.getName())) {
                    title = "";
                    link = "";
                } else if (event == XmlPullParser.START_TAG && parser.getDepth() == 3) {
                    if ("title".equals(parser.getName())) title = parser.nextText();
                    if ("link".equals(parser.getName())) {
                        String href = parser.getAttributeValue(null, "href");
                        if (href != null && href.startsWith(tagPrefix)) link = href;
                    }
                } else if (event == XmlPullParser.END_TAG && parser.getDepth() == 2
                        && "entry".equals(parser.getName()) && title.trim().endsWith(MICRO_TITLE_SUFFIX)
                        && !link.isEmpty()) {
                    String tag = link.substring(tagPrefix.length());
                    if (newer(tag, installed)) candidates.add(tag);
                }
            }
        } catch (XmlPullParserException invalidFeed) {
            throw new IOException("Invalid GitHub release feed", invalidFeed);
        }
        candidates.sort((first, second) -> newer(first, second) ? -1 : newer(second, first) ? 1 : 0);
        return candidates;
    }

    private static boolean apkAvailable(String url) throws IOException {
        HttpsURLConnection connection = (HttpsURLConnection) new URL(url).openConnection();
        connection.setRequestMethod("HEAD");
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(8_000);
        connection.setReadTimeout(8_000);
        connection.setRequestProperty("User-Agent", "TverBus-Android/0.5");
        try {
            int status = connection.getResponseCode();
            if (status == 404) return false;
            if (status == 200) return true;
            String redirect = connection.getHeaderField("Location");
            if (status == 302 && redirect != null && redirect.startsWith("https://release-assets.githubusercontent.com/")) {
                return true;
            }
            throw new IOException("Could not verify the APK: HTTP " + status);
        } finally {
            connection.disconnect();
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
        String prefix = RELEASES_PAGE + "/download/" + tag + "/";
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

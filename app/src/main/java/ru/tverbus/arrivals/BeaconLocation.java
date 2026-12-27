package ru.tverbus.arrivals;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.wifi.ScanResult;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.SystemClock;
import android.telephony.CellInfo;
import android.telephony.CellInfoGsm;
import android.telephony.CellInfoLte;
import android.telephony.CellInfoWcdma;
import android.telephony.TelephonyManager;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

import javax.net.ssl.HttpsURLConnection;

final class BeaconLocation {
    private static final String ENDPOINT = "https://api.beacondb.net/v1/geolocate";
    private static final String USER_AGENT = "TverBus (https://github.com/KOKODOBA223/TverBus)";
    private static final long MAX_SIGNAL_AGE_MS = 120_000;
    private static final int MAX_WIFI_POINTS = 12;
    private static final int MAX_CELLS = 8;
    private static final Pattern BSSID = Pattern.compile("[0-9a-f]{2}(:[0-9a-f]{2}){5}");

    record Estimate(double latitude, double longitude, double accuracy) {}
    static final class NoSignalsException extends IOException {}

    private BeaconLocation() {}

    static Estimate locate(Context context) throws IOException, JSONException, InterruptedException {
        JSONObject request = request(wifiPoints(context), cellTowers(context));
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        byte[] body = request.toString().getBytes(StandardCharsets.UTF_8);
        HttpsURLConnection connection = (HttpsURLConnection) new URL(ENDPOINT).openConnection();
        try {
            connection.setInstanceFollowRedirects(false);
            connection.setRequestMethod("POST");
            connection.setConnectTimeout(8_000);
            connection.setReadTimeout(8_000);
            connection.setRequestProperty("User-Agent", USER_AGENT);
            connection.setRequestProperty("Content-Type", "application/json");
            connection.setDoOutput(true);
            connection.setFixedLengthStreamingMode(body.length);
            try (var output = connection.getOutputStream()) {
                output.write(body);
            }
            int status = connection.getResponseCode();
            if (status == 404) return null;
            if (status != 200) throw new IOException("beaconDB HTTP " + status);
            try (var reader = new InputStreamReader(connection.getInputStream(), StandardCharsets.UTF_8)) {
                char[] response = new char[4_096];
                int length = 0;
                while (length < response.length) {
                    int count = reader.read(response, length, response.length - length);
                    if (count < 0) break;
                    length += count;
                }
                if (length == response.length && reader.read() != -1) throw new IOException("beaconDB response too large");
                return estimate(new JSONObject(new String(response, 0, length)));
            }
        } finally {
            connection.disconnect();
        }
    }

    static JSONObject request(JSONArray wifi, JSONArray cells) throws JSONException, NoSignalsException {
        if (wifi.length() < 2 && cells.length() == 0) throw new NoSignalsException();
        JSONObject result = new JSONObject().put("considerIp", false)
                .put("fallbacks", new JSONObject().put("ipf", false).put("lacf", cells.length() > 0));
        if (wifi.length() >= 2) result.put("wifiAccessPoints", wifi);
        if (cells.length() > 0) result.put("cellTowers", cells);
        return result;
    }

    static Estimate estimate(JSONObject response) throws JSONException {
        if (!response.isNull("fallback") && !"lacf".equals(response.optString("fallback"))) return null;
        JSONObject point = response.getJSONObject("location");
        double latitude = point.getDouble("lat");
        double longitude = point.getDouble("lng");
        double accuracy = response.getDouble("accuracy");
        if (Arrivals.coordinate(latitude, longitude) == null || !Double.isFinite(accuracy)
                || accuracy <= 0 || accuracy > 10_000) return null;
        return new Estimate(latitude, longitude, accuracy);
    }

    private static JSONArray wifiPoints(Context context) throws JSONException, InterruptedException {
        WifiManager wifi = context.getSystemService(WifiManager.class);
        if (wifi == null) return new JSONArray();
        try {
            JSONArray points = wifiPoints(wifi.getScanResults());
            if (points.length() >= 2) return points;
            CountDownLatch scanned = new CountDownLatch(1);
            BroadcastReceiver receiver = new BroadcastReceiver() {
                @Override public void onReceive(Context ignored, Intent intent) {
                    if (WifiManager.SCAN_RESULTS_AVAILABLE_ACTION.equals(intent.getAction())) scanned.countDown();
                }
            };
            IntentFilter filter = new IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION);
            if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED);
            else context.registerReceiver(receiver, filter);
            try {
                if (wifi.startScan()) scanned.await(6, TimeUnit.SECONDS);
                return wifiPoints(wifi.getScanResults());
            } finally {
                context.unregisterReceiver(receiver);
            }
        } catch (SecurityException | UnsupportedOperationException unavailable) {
            return new JSONArray();
        }
    }

    private static JSONArray wifiPoints(List<ScanResult> scans) throws JSONException {
        if (scans == null || scans.isEmpty()) return new JSONArray();
        List<ScanResult> ordered = new ArrayList<>(scans);
        ordered.sort(Comparator.comparingInt((ScanResult scan) -> scan.level).reversed());
        JSONArray points = new JSONArray();
        Set<String> seen = new HashSet<>();
        long now = SystemClock.elapsedRealtime();
        for (ScanResult scan : ordered) {
            long age = now - scan.timestamp / 1_000;
            String mac = scan.BSSID == null ? "" : scan.BSSID.toLowerCase(Locale.ROOT);
            String ssid = scan.SSID;
            if (age < 0 || age > MAX_SIGNAL_AGE_MS || scan.timestamp <= 0 || !usableWifi(mac, ssid)
                    || !seen.add(mac)) continue;
            points.put(new JSONObject().put("macAddress", mac).put("signalStrength", scan.level)
                    .put("age", age).put("frequency", scan.frequency));
            if (points.length() == MAX_WIFI_POINTS) break;
        }
        return points;
    }

    static boolean usableWifi(String mac, String ssid) {
        return ssid != null && !ssid.trim().isEmpty() && !"<unknown ssid>".equalsIgnoreCase(ssid)
                && !ssid.toLowerCase(Locale.ROOT).endsWith("_nomap") && BSSID.matcher(mac).matches()
                && !"00:00:00:00:00:00".equals(mac) && (Integer.parseInt(mac.substring(0, 2), 16) & 3) == 0;
    }

    private static JSONArray cellTowers(Context context) throws JSONException, InterruptedException {
        JSONArray cells = new JSONArray();
        TelephonyManager manager = context.getSystemService(TelephonyManager.class);
        if (manager == null) return cells;
        List<CellInfo> available;
        try {
            available = manager.getAllCellInfo();
        } catch (SecurityException | UnsupportedOperationException unavailable) {
            return cells;
        }
        cells = cellTowers(available);
        if (cells.length() > 0 || Build.VERSION.SDK_INT < 29) return cells;
        try {
            CountDownLatch updated = new CountDownLatch(1);
            AtomicReference<List<CellInfo>> refreshed = new AtomicReference<>();
            manager.requestCellInfoUpdate(Runnable::run, new TelephonyManager.CellInfoCallback() {
                @Override public void onCellInfo(List<CellInfo> info) {
                    refreshed.set(info);
                    updated.countDown();
                }

                @Override public void onError(int errorCode, Throwable detail) {
                    updated.countDown();
                }
            });
            if (updated.await(4, TimeUnit.SECONDS)) return cellTowers(refreshed.get());
        } catch (SecurityException | UnsupportedOperationException unavailable) {
            return cells;
        }
        return cells;
    }

    private static JSONArray cellTowers(List<CellInfo> available) throws JSONException {
        JSONArray cells = new JSONArray();
        if (available == null) return cells;
        List<CellInfo> ordered = new ArrayList<>(available);
        ordered.sort(Comparator.comparing(CellInfo::isRegistered).reversed());
        long now = SystemClock.elapsedRealtime();
        for (CellInfo cell : ordered) {
            long age = now - cell.getTimeStamp() / 1_000_000;
            if (age < 0 || age > MAX_SIGNAL_AGE_MS || cell.getTimeStamp() <= 0) continue;
            JSONObject item = null;
            if (cell instanceof CellInfoLte lte) {
                var id = lte.getCellIdentity();
                item = tower("lte", id.getMcc(), id.getMnc(), id.getTac(), id.getCi(), lte.getCellSignalStrength().getDbm(), age);
            } else if (cell instanceof CellInfoWcdma wcdma) {
                var id = wcdma.getCellIdentity();
                item = tower("wcdma", id.getMcc(), id.getMnc(), id.getLac(), id.getCid(), wcdma.getCellSignalStrength().getDbm(), age);
            } else if (cell instanceof CellInfoGsm gsm) {
                var id = gsm.getCellIdentity();
                item = tower("gsm", id.getMcc(), id.getMnc(), id.getLac(), id.getCid(), gsm.getCellSignalStrength().getDbm(), age);
            }
            if (item != null) cells.put(item);
            if (cells.length() == MAX_CELLS) break;
        }
        return cells;
    }

    static JSONObject tower(String radio, int mcc, int mnc, int area, int cell, int strength, long age)
            throws JSONException {
        if (mcc < 1 || mcc > 999 || mnc < 0 || mnc > 999 || area < 0 || area >= 65_535
                || cell < 0 || cell > 268_435_455) return null;
        JSONObject item = new JSONObject().put("radioType", radio).put("mobileCountryCode", mcc)
                .put("mobileNetworkCode", mnc).put("locationAreaCode", area).put("cellId", cell).put("age", age);
        if (strength >= -160 && strength < 0) item.put("signalStrength", strength);
        return item;
    }
}

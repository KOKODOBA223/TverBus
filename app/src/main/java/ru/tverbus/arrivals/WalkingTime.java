package ru.tverbus.arrivals;

import android.location.Location;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.Locale;

import ru.tverbus.arrivals.Arrivals.Stop;

final class WalkingTime {
    static final String COPYRIGHT = "https://www.openstreetmap.org/copyright";
    static final String REPORT_MAP = "https://www.openstreetmap.org/fixthemap";

    record Estimate(long seconds, long meters, boolean routed, boolean approximateLocation) {}

    private WalkingTime() {}

    static Estimate toStop(Location from, Stop to) {
        float[] distance = new float[1];
        Location.distanceBetween(from.getLatitude(), from.getLongitude(), to.lat(), to.lng(), distance);
        boolean approximateLocation = from.hasAccuracy() && from.getAccuracy() > 100;
        if (distance[0] <= 12) return new Estimate(0, Math.round(distance[0]), false, approximateLocation);

        String url = String.format(Locale.ROOT,
                "https://routing.openstreetmap.de/routed-foot/route/v1/driving/%.5f,%.5f;%.5f,%.5f?overview=false&steps=false",
                from.getLongitude(), from.getLatitude(), to.lng(), to.lat());
        try {
            JSONObject response = new JSONObject(RoadRouting.read(url));
            JSONObject path = response.getJSONArray("routes").getJSONObject(0);
            return new Estimate(Math.round(path.getDouble("duration")), Math.round(path.getDouble("distance")),
                    true, approximateLocation);
        } catch (IOException | JSONException unavailable) {
            // Estimate at 4.5 km/h with a 25% allowance for detours.
            long meters = Math.round(distance[0] * 1.25);
            return new Estimate(Math.round(meters / 1.25), meters, false, approximateLocation);
        }
    }
}

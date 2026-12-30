package ru.tverbus.arrivals;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import ru.tverbus.arrivals.Arrivals.Coordinate;
import ru.tverbus.arrivals.Arrivals.Route;
import ru.tverbus.arrivals.Arrivals.YandexBranch;
import ru.tverbus.arrivals.Arrivals.YandexLine;

final class RouteGeometry {
    record Track(String variant, List<List<Coordinate>> paths, boolean approximate, String destination, List<Coordinate> stops) {}
    record Plan(List<List<Coordinate>> paths, boolean approximate, List<YandexBranch> branches, List<Track> tracks, List<Coordinate> stops) {}

    private RouteGeometry() {}

    static Plan plan(YandexLine line, List<Route> operatorRoutes, String number) {
        List<Track> tracks = new ArrayList<>();
        List<List<Coordinate>> visible = new ArrayList<>();
        List<Coordinate> visibleStops = new ArrayList<>();
        List<Coordinate> operatorStops = new ArrayList<>();
        for (YandexBranch branch : line.branches()) {
            tracks.add(new Track("y:" + branch.id(), branch.paths(), false, branch.destination(), branch.stops()));
            if (line.boardingIds().contains(branch.id())) {
                visible.addAll(branch.paths());
                visibleStops.addAll(branch.stops());
            }
        }

        List<Route> unmatched = new ArrayList<>();
        List<List<Coordinate>> operatorPaths = new ArrayList<>();
        for (Route route : operatorRoutes) {
            if (route.id() < 0) continue;
            if (!Arrivals.sameName(number, route.number()) || route.stops().size() < 2) continue;
            YandexBranch branch = match(route, line.branches());
            if (branch == null) {
                unmatched.add(route);
            } else {
                operatorPaths.addAll(branch.paths());
                operatorStops.addAll(route.stops());
                if (route.id() > 0) tracks.add(new Track("v:" + route.id(), branch.paths(), false, branch.destination(), branch.stops()));
            }
        }
        if (!visible.isEmpty()) return new Plan(visible, false, line.branches(), tracks, visibleStops);
        if (!operatorPaths.isEmpty()) return new Plan(operatorPaths, false, line.branches(), tracks, operatorStops);

        for (Route route : unmatched) {
            Track track = operatorTrack(route, line.branches());
            visible.addAll(track.paths());
            visibleStops.addAll(route.stops());
            if (route.id() > 0) tracks.add(track);
        }
        return new Plan(visible, true, line.branches(), tracks, visibleStops);
    }

    static Track operatorTrack(Route route, List<YandexBranch> branches) {
        YandexBranch shape = match(route, branches);
        if (shape != null) return new Track("v:" + route.id(), shape.paths(), false, shape.destination(), shape.stops());
        return new Track("v:" + route.id(), RoadRouting.throughStops(Collections.singletonList(route.stops())),
                true, route.destination(), route.stops());
    }

    static YandexBranch match(Route route, List<YandexBranch> branches) {
        List<Coordinate> stops = route.stops();
        if (stops.size() < 2) return null;
        YandexBranch best = null;
        double bestScore = 0.0;
        double secondScore = 0.0;
        for (YandexBranch branch : branches) {
            List<Coordinate> candidates = branch.stops();
            if (candidates.size() < 2 || distance(stops.get(0), candidates.get(0)) > 200
                    || distance(stops.get(stops.size() - 1), candidates.get(candidates.size() - 1)) > 200) continue;
            double score = orderedMatches(stops, candidates) / (double) Math.max(stops.size(), candidates.size());
            if (score > bestScore) {
                secondScore = bestScore;
                bestScore = score;
                best = branch;
            } else {
                secondScore = Math.max(secondScore, score);
            }
        }
        return bestScore >= 0.82 && bestScore - secondScore >= 0.05 ? best : null;
    }

    private static int orderedMatches(List<Coordinate> first, List<Coordinate> second) {
        int[] counts = new int[second.size() + 1];
        for (Coordinate stop : first) {
            int diagonal = 0;
            for (int j = 1; j < counts.length; j++) {
                int previous = counts[j];
                if (distance(stop, second.get(j - 1)) <= 125) counts[j] = diagonal + 1;
                else counts[j] = Math.max(counts[j - 1], counts[j]);
                diagonal = previous;
            }
        }
        return counts[second.size()];
    }

    private static double distance(Coordinate from, Coordinate to) {
        double latitude = Math.toRadians((from.lat() + to.lat()) / 2);
        return 111_195 * Math.hypot(to.lat() - from.lat(), (to.lng() - from.lng()) * Math.cos(latitude));
    }
}

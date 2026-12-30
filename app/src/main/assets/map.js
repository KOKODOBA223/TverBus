'use strict';

const darkMap = new URLSearchParams(window.location.search).get('theme') === 'dark';
document.documentElement.classList.toggle('dark-map', darkMap);
const tverBounds = L.latLngBounds([[56.71, 35.63], [57.02, 36.23]]);
const map = L.map('map', {
    preferCanvas: true,
    zoomControl: false,
    minZoom: 11,
    maxZoom: 19,
    maxBounds: tverBounds
}).setView([56.86, 35.91], 14);
L.control.zoom({position: 'bottomright', zoomInTitle: 'Приблизить карту', zoomOutTitle: 'Отдалить карту'}).addTo(map);
const cityTiles = L.tileLayer('https://tile.openstreetmap.org/{z}/{x}/{y}.png', {
    minZoom: 8,
    maxZoom: 19,
    keepBuffer: 1,
    attribution: '&copy; <a href="https://www.openstreetmap.org/copyright">OpenStreetMap</a>'
}).addTo(map);
map.attributionControl.setPrefix(false);

map.createPane('stops').style.zIndex = 410;
const stopIcon = L.divIcon({className: 'stop-marker', html: '<span aria-hidden="true"></span>',
    iconSize: [34, 34], iconAnchor: [17, 17], tooltipAnchor: [0, -10]});
const stops = L.layerGroup().addTo(map);
const stopMarkers = new Map();
map.createPane('favoriteLines').style.zIndex = 388;
map.createPane('favoriteLabels').style.zIndex = 395;
const favoriteLines = L.featureGroup().addTo(map);
const favoriteLabels = L.featureGroup().addTo(map);
map.createPane('routeLine').style.zIndex = 390;
const routeLine = L.featureGroup().addTo(map);
map.createPane('vehicleRoute').style.zIndex = 392;
const vehicleRoute = L.featureGroup().addTo(map);
map.createPane('userLocation').style.zIndex = 625;
const locationIcon = L.divIcon({className: 'user-location-dot', iconSize: [20, 20], iconAnchor: [10, 10]});
const locationLayer = L.layerGroup().addTo(map);
const vehicleLayers = new Map([
    ['YANDEX', {color: '#be303c', label: 'Яндекс Карты', layer: L.layerGroup().addTo(map), markers: []}],
    ['VOLGA', {color: '#1d5dba', label: 'Волга', layer: L.layerGroup().addTo(map), markers: []}],
    ['BUSTIME', {color: '#117746', label: 'Bustime', layer: L.layerGroup().addTo(map), markers: []}]
]);
let active;
let activePlatformId;
function highlightStop(marker, id) {
    activePlatformId = id;
    if (marker === active) return;
    if (active) {
        active.getElement()?.classList.remove('stop-marker--selected');
        active.setZIndexOffset(0);
    }
    active = marker;
    if (active) {
        active.getElement()?.classList.add('stop-marker--selected');
        active.setZIndexOffset(1000);
    }
}
let selectedRoute;
let favoriteRouteData = [];
const vehicleTracks = new Map();
const requestedVehicleTracks = new Set();
let openBusPopup;
let arrivalFocus;
let showApproaching = true;
function refreshBusIndicators() {
    if (!mapEnabled || document.hidden) return;
    for (const entry of vehicleLayers.values()) {
        for (const bus of entry.markers) {
            const age = bus.fixTime ? Math.max(0, (Date.now() - bus.fixTime) / 1000) : null;
            const stale = age !== null && age >= 60;
            const elapsed = age ?? (Date.now() - bus.receivedAt) / 1000;
            bus.badge.style.filter = 'grayscale(' + Math.max(0, Math.min(1, (elapsed - 30) / 60)) + ')';
            let approaching;
            let sameSide = !arrivalFocus;
            if (arrivalFocus && (!arrivalFocus.number || arrivalFocus.number === bus.number)
                    && Number.isFinite(bus.bearing)) {
                const track = bus.variant ? trackFor(bus.number, bus.variant) : nearbyTrack(bus);
                const focus = active?.points.get(activePlatformId)?.yandex || arrivalFocus.point;
                const servesPlatform = track && track.stopPoints.some(point => {
                    const distance = meters(point, focus);
                    if (distance > 35) return false;
                    for (const candidate of nearbyStops(point)) {
                        if (!candidate.yandex) continue;
                        const location = candidate.point;
                        if (meters(location, focus) > 3 && meters(point, location) + 3 < distance) return false;
                    }
                    return true;
                });
                const matches = [];
                for (const path of servesPlatform ? track.segments : []) {
                    const position = projectOnLine(bus.target, path);
                    const stop = projectOnLine(focus, path);
                    if (position && stop && position.distance <= 25 && stop.distance <= 25
                            && Math.abs(turnAngle(position.bearing, bus.bearing)) < 50) {
                        const remaining = stop.traveled - position.traveled;
                        if (Math.abs(remaining) > 20) matches.push(remaining > 0);
                        sameSide = true;
                    }
                }
                if (matches.length && matches.every(value => value === matches[0])) approaching = matches[0];
            }
            bus.sameSide = sameSide;
            bus.badge.classList.toggle('bus-approaching', showApproaching && !stale && approaching === true);
            bus.badge.classList.toggle('bus-muted', stale || showApproaching && approaching === false);
            if (bus.freshness) {
                const detail = age === null ? 'Время GPS неизвестно'
                    : (bus.source === 'VOLGA' ? 'GPS · ' : 'Позиция · ') + (
                        age < 10 ? 'только что' : age < 60 ? Math.floor(age) + ' сек. назад'
                            : Math.floor(age / 60) + ' мин. назад');
                bus.freshness.textContent = detail + (approaching === true ? ' · едет к остановке'
                    : approaching === false ? ' · остановка позади' : '');
            }
        }
    }
    mergeVehicleMarkers();
}
window.setApproaching = function (enabled) {
    showApproaching = enabled;
    refreshBusIndicators();
};
window.setArrivalFocus = function (lat, lng, number) {
    arrivalFocus = Number.isFinite(lat) ? {point: [lat, lng], number} : undefined;
    refreshBusIndicators();
};
let indicatorTimer;
let mapEnabled = true;
let cameraMoving = false;
let lastBusFrame = -Infinity;
map.on('movestart', () => { cameraMoving = true; });
map.on('moveend', () => { cameraMoving = false; });

function syncRendering() {
    clearInterval(indicatorTimer);
    if (!mapEnabled || document.hidden) {
        cancelAnimationFrame(animationFrame);
        cancelAnimationFrame(indicatorFrame);
        animationFrame = indicatorFrame = 0;
        return;
    }
    indicatorTimer = setInterval(refreshBusIndicators, 5000);
    if (movingBuses.size && !animationFrame) animationFrame = requestAnimationFrame(advanceBuses);
    scheduleIndicators();
}

window.setMapEnabled = enabled => {
    mapEnabled = enabled;
    if (!enabled) {
        vehicleTracks.clear();
        requestedVehicleTracks.clear();
        projections = new WeakMap();
    }
    syncRendering();
};
document.addEventListener('visibilitychange', syncRendering);
let saveCameraTimer;
map.on('moveend', () => {
    clearTimeout(saveCameraTimer);
    saveCameraTimer = setTimeout(() => {
        const center = map.getCenter();
        TverBus.saveViewport(center.lat, center.lng, map.getZoom());
    }, 350);
});

const roadAttribution = '<a href="https://www.openstreetmap.org/fixthemap">Исправить карту</a>';
let roadAttributionVisible = false;

const directionMarks = L.layerGroup().addTo(map);
let previewSegments = null;

function drawDirections() {
    directionMarks.clearLayers();
    if (map.getZoom() < 13) return;
    const paths = previewSegments || (selectedRoute?.visible ? selectedRoute.segments : []);
    const bounds = map.getBounds().pad(0.1);
    const used = new Set();
    for (const path of paths) {
        let remaining = 54;
        for (let i = 1; i < path.length; i++) {
            const a = map.latLngToLayerPoint(path[i - 1]);
            const b = map.latLngToLayerPoint(path[i]);
            const length = a.distanceTo(b);
            if (!length) continue;
            while (remaining <= length) {
                const point = between(path[i - 1], path[i], remaining / length);
                remaining += 108;
                if (!bounds.contains(point)) continue;
                const pixel = map.latLngToLayerPoint(point);
                const cell = Math.floor(pixel.x / 52) + ':' + Math.floor(pixel.y / 52);
                if (used.has(cell)) continue;
                used.add(cell);
                const angle = Math.atan2(b.y - a.y, b.x - a.x);
                const icon = L.divIcon({className: 'route-chevron', iconSize: [12,12],
                    html: '<i style="transform:rotate(' + angle + 'rad)"></i>'});
                L.marker(point, {icon, pane:'vehicleRoute', interactive:false, keyboard:false}).addTo(directionMarks);
            }
            remaining -= length;
        }
    }
}
map.on('moveend', drawDirections);

function drawProgress(track, bus) {
    const point = bus.marker.getLatLng();
    let best;
    for (const path of track.segments) {
        const hit = projectOnLine([point.lat, point.lng], path);
        if (!hit || hit.distance > 45 || (best && hit.distance >= best.distance)) continue;
        if (Number.isFinite(bus.bearing) && Math.abs(turnAngle(bus.bearing, hit.bearing)) > 75) continue;
        best = {...hit, path};
    }
    const color = darkMap ? '#ffd16f' : '#ad5c07';
    if (!best) {
        drawLine(vehicleRoute, track.segments, track.approximate, 'vehicleRoute', color);
        return track.segments;
    }
    const ahead = track.segments.map(path => path === best.path
        ? [best.point, ...path.slice(best.index + 1)] : path);
    drawLine(vehicleRoute, ahead, track.approximate, 'vehicleRoute', color);
    L.polyline([...best.path.slice(0, best.index + 1), best.point],
        {pane:'vehicleRoute', smoothFactor: routeTolerance(), color, weight:5, opacity:0.36, interactive:false}).addTo(vehicleRoute);
    return ahead;
}

// Leaflet simplifies in screen pixels after projection, leaving GPS paths untouched.
function routeTolerance() {
    const zoom = map.getZoom();
    return zoom <= 12 ? 2.5 : zoom <= 14 ? 1.5 : zoom <= 16 ? 0.75 : 0;
}

map.on('zoomend', () => {
    const tolerance = routeTolerance();
    for (const group of [routeLine, vehicleRoute, favoriteLines, transitDiagram]) {
        group.eachLayer(line => {
            if (line.options.smoothFactor !== tolerance) {
                line.options.smoothFactor = tolerance;
                line.redraw();
            }
        });
    }
});

function drawLine(group, segments, approximate, pane, color) {
    group.clearLayers();
    if (!segments.length) return;
    const style = {pane, interactive: false, smoothFactor: routeTolerance()};
    {
        L.polyline(segments, {...style, color: darkMap ? '#131d17' : '#fff', weight: 9, opacity: approximate ? 0.45 : 0.95})
            .addTo(group);
    }
    L.polyline(segments, {...style, color, weight: approximate ? 5 : 6,
        opacity: 0.95, dashArray: approximate ? '7 7' : null}).addTo(group);
}

function updateRoadAttribution(preview) {
    const visible = Boolean((selectedRoute && selectedRoute.visible && selectedRoute.approximate
            && selectedRoute.segments.length)
        || favoriteRouteData.some(item => item.approximate && item.segments.length)
        || (preview && preview.approximate && preview.segments.length));
    if (visible === roadAttributionVisible) return;
    roadAttributionVisible = visible;
    if (visible) map.attributionControl.addAttribution(roadAttribution);
    else map.attributionControl.removeAttribution(roadAttribution);
}

function parseTracks(rows) {
    return rows.map(([variant, segments, approximate, destination, stopPoints = []]) => ({variant, segments, approximate, destination, stopPoints}));
}

function routeTracks(number) {
    const tracks = new Map();
    for (const item of favoriteRouteData) {
        if (item.number === number) item.tracks.forEach(track => tracks.set(track.variant, track));
    }
    if (selectedRoute && selectedRoute.number === number) {
        selectedRoute.tracks.forEach(track => tracks.set(track.variant, track));
    }
    return [...tracks.values()];
}

function trackFor(number, variant) {
    const published = routeTracks(number).find(track => track.variant === variant && track.segments.length);
    const fetched = vehicleTracks.get(variant);
    return published && (!fetched || !published.approximate || !fetched.segments.length) ? published : fetched || published;
}

function drawBusPreview() {
    const bus = openBusPopup && openBusPopup.bus;
    const track = bus && (bus.variant ? trackFor(bus.number, bus.variant) : nearbyTrack(bus));
    if (bus && !track && bus.variant.startsWith('v:') && !requestedVehicleTracks.has(bus.variant)) {
        requestedVehicleTracks.add(bus.variant);
        TverBus.previewVolgaRoute(Number(bus.variant.slice(2)), bus.number);
    }
    if (bus) {
        const waiting = !track && requestedVehicleTracks.has(bus.variant);
        bus.destination.textContent = track && track.segments.length
            ? [track.destination, track.approximate ? 'Примерный путь по дорогам' : ''].filter(Boolean).join(' · ')
            : waiting ? 'Загружаем направление…' : 'Направление на карте не подтверждено';
    }
    const route = track;
    vehicleRoute.clearLayers();
    previewSegments = route?.segments.length ? drawProgress(route, bus) : null;
    map.getPane('routeLine').style.opacity = previewSegments ? '0.14' : '1';
    drawDirections();
    updateRoadAttribution(route);
    filterStops(route && route.stopPoints.length ? route.stopPoints : selectedRoute?.stopPoints);
}

window.setVehicleRoute = function (row) {
    const [track] = parseTracks([row]);
    requestedVehicleTracks.delete(track.variant);
    if (!mapEnabled) return;
    vehicleTracks.delete(track.variant);
    vehicleTracks.set(track.variant, track);
    if (vehicleTracks.size > 24) vehicleTracks.delete(vehicleTracks.keys().next().value);
    drawBusPreview();
};

let citySearchStops;
window.setCitySearchStops = function(ids, fit) {
    citySearchStops = Array.isArray(ids) ? new Set(ids) : undefined;
    drawBusPreview();
    if (fit && citySearchStops) {
        const points = [];
        for (const id of citySearchStops) {
            const marker = stopMarkers.get(id);
            if (marker) points.push(marker.getLatLng());
        }
        if (points.length) map.fitBounds(points, {maxZoom: 16, padding: [28, 28]});
    }
};

// A 0.002 degree cell is at least 110 m wide around Tver. A 3x3
// neighbourhood covers both the 65 m route and 35 m direction checks.
const stopGrid = new Map();
const platforms = [];
const mountedStops = new Set();
let routeCache = new WeakMap();
let routeStops;
let bufferedArea;
let viewportFrame = 0;

function indexPoint(marker, point, yandex, order) {
    const key = Math.floor(point[0] * 500) * 200000 + Math.floor(point[1] * 500);
    if (!stopGrid.has(key)) stopGrid.set(key, []);
    stopGrid.get(key).push({marker, point, yandex, order});
}

function* nearbyStops(point) {
    const lat = Math.floor(point[0] * 500), lng = Math.floor(point[1] * 500);
    for (let y = lat - 1; y <= lat + 1; y++) {
        for (let x = lng - 1; x <= lng + 1; x++) {
            const bucket = stopGrid.get(y * 200000 + x);
            if (bucket) yield* bucket;
        }
    }
}

function matchStops(points) {
    const result = new Set();
    for (const point of points) {
        let nearest, limit = 65;
        for (const candidate of nearbyStops(point)) {
            const distance = meters(point, candidate.point);
            if (distance < limit || (distance === limit && nearest && candidate.order < nearest.order)) {
                limit = distance;
                nearest = candidate;
            }
        }
        if (nearest) result.add(nearest.marker);
    }
    return result;
}

function filterStops(points) {
    routeStops = undefined;
    if (Array.isArray(points)) {
        if (!routeCache.has(points)) routeCache.set(points, matchStops(points));
        routeStops = routeCache.get(points);
    }
    updateStopViewport(true);
    if (!transitOnline) showStopNames();
}

function updateStopViewport(force) {
    const bounds = map.getBounds();
    if (!force && bufferedArea && bufferedArea.contains(bounds.pad(0.08))) return;
    bufferedArea = bounds.pad(0.22);
    for (const marker of platforms) {
        let show = bufferedArea.contains(marker.getLatLng());
        if (show && routeStops) show = marker === active || routeStops.has(marker);
        else if (show && citySearchStops) {
            show = false;
            for (const id of marker.points.keys()) {
                if (citySearchStops.has(id)) { show = true; break; }
            }
        }
        if (show === mountedStops.has(marker)) continue;
        if (show) {
            mountedStops.add(marker);
            stops.addLayer(marker);
            if (marker === active) marker.getElement()?.classList.add('stop-marker--selected');
        } else {
            mountedStops.delete(marker);
            stops.removeLayer(marker);
        }
    }
}

map.on('move', () => {
    if (!viewportFrame && platforms.length) viewportFrame = requestAnimationFrame(() => {
        viewportFrame = 0;
        updateStopViewport(false);
    });
});
map.on('moveend', () => updateStopViewport(true));

// The offline schematic uses ordered public platforms only. No map tiles are prefetched.
const transitDiagram = L.layerGroup();
const stopLabels = L.layerGroup();
let offlinePaths = [];
let transitOnline = true;
const catalogBounds = L.latLngBounds([]).extend(tverBounds);

window.setTransitOnline = function (connected) {
    transitOnline = connected;
    if (connected) {
        transitDiagram.remove();
        stopLabels.remove();
        if (!map.hasLayer(cityTiles)) cityTiles.addTo(map);
    } else {
        cityTiles.remove();
        transitDiagram.addTo(map);
        stopLabels.addTo(map);
        drawOfflineNetwork();
    }
};

function drawOfflineNetwork() {
    transitDiagram.clearLayers();
    if (transitOnline || !offlinePaths.length) return;
    const sections = [];
    const seen = new Set();
    for (const route of offlinePaths) {
        for (let i = 1; i < route.length; i++) {
            const from = route[i - 1], to = route[i];
            const key = Math.min(from, to) + '/' + Math.max(from, to);
            if (from === to || seen.has(key) || !stopMarkers.has(from) || !stopMarkers.has(to)) continue;
            seen.add(key);
            sections.push([stopMarkers.get(from).getLatLng(), stopMarkers.get(to).getLatLng()]);
        }
    }
    L.polyline(sections, {pane: 'overlayPane', interactive: false, color: darkMap ? '#7ca39a' : '#71968e',
        opacity: 0.6, weight: 2, smoothFactor: routeTolerance()}).addTo(transitDiagram);
    showStopNames();
}

function showStopNames() {
    stopLabels.clearLayers();
    if (transitOnline || map.getZoom() < 14) return;
    const grid = new Set();
    const area = map.getBounds();
    for (const marker of mountedStops) {
        const point = marker.getLatLng();
        if (!area.contains(point)) continue;
        const pixel = map.latLngToContainerPoint(point);
        const key = Math.floor(pixel.x / 145) + '/' + Math.floor(pixel.y / 56);
        if (grid.has(key)) continue;
        grid.add(key);
        const label = document.createElement('span');
        label.textContent = marker.options.title;
        L.tooltip({permanent: true, interactive: false, direction: 'top', offset: [0, -9], opacity: 0.94,
            className: 'offline-stop-name'}).setLatLng(point).setContent(label).addTo(stopLabels);
    }
}
map.on('moveend', showStopNames);

window.focusPlatform = function (id) {
    const marker = stopMarkers.get(id);
    if (!marker) return;
    map.setView(marker.getLatLng(), Math.max(map.getZoom(), 16));
    highlightStop(marker, id);
};

window.setStops = function (rows, paths = []) {
    offlinePaths = paths;
    stops.clearLayers();
    stopMarkers.clear();
    platforms.length = 0;
    mountedStops.clear();
    stopGrid.clear();
    routeCache = new WeakMap();
    routeStops = bufferedArea = undefined;
    active = undefined;
    const groups = new Map();
    for (const group of sharedPlatforms) {
        for (const [id] of group.slice(1)) groups.set(id, group);
    }
    const shared = new Map();
    rows.forEach(([id, lat, lng, name, yLat, yLng]) => {
        const group = groups.get(id);
        let marker = shared.get(group);
        if (!marker) {
            const position = group ? group[0] : platformCoordinates[id] || [lat, lng];
            marker = L.marker(position, {pane: 'stops', icon: stopIcon, title: name, alt: name, keyboard: true});
            marker.points = new Map();
            const label = document.createElement('span');
            label.textContent = name;
            marker.bindTooltip(label, {direction: 'top'});
            marker.on('click', () => {
                const choose = key => {
                    map.closePopup();
                    highlightStop(marker, key);
                    TverBus.selectStop(key);
                };
                if (marker.points.size === 1) return choose(id);
                const options = group.slice(1).filter(([key]) => marker.points.has(key)
                        && (!citySearchStops || citySearchStops.has(key)));
                if (options.length === 1) return choose(options[0][0]);
                const panel = document.createElement('div');
                panel.className = 'platform-options';
                panel.textContent = name;
                for (const [key, caption] of options.length ? options : group.slice(1).filter(([key]) => marker.points.has(key))) {
                    const button = document.createElement('button');
                    button.textContent = caption;
                    button.onclick = () => choose(key);
                    panel.append(button);
                }
                L.popup().setLatLng(position).setContent(panel).openOn(map);
            });
            if (group) shared.set(group, marker);
            platforms.push(marker);
        }
        marker.points.set(id, {operator: [lat, lng], yandex: Number.isFinite(yLat) ? [yLat, yLng] : [lat, lng]});
        const position = marker.points.get(id);
        indexPoint(marker, position.yandex, true, stopMarkers.size);
        if (position.yandex[0] !== lat || position.yandex[1] !== lng) {
            indexPoint(marker, position.operator, false, stopMarkers.size);
        }
        catalogBounds.extend([lat, lng]);
        stopMarkers.set(id, marker);
    });
    map.setMinZoom(8);
    // Expanding the permissible area for an explicit regional search must never reframe the city.
    map.setMaxBounds(catalogBounds.pad(0.03));
    drawOfflineNetwork();
    drawBusPreview();
};

window.setMapInsets = function (top, bottom) {
    const style = map.getContainer().style;
    style.setProperty('--top-ui', top + 'px');
    style.setProperty('--bottom-ui', bottom + 'px');
};
let restoreControls;
map.on('dragstart', () => {
    clearTimeout(restoreControls);
    map.getContainer().classList.add('moving-map');
    TverBus.mapDragging(true);
});
map.on('dragend', () => {
    restoreControls = setTimeout(() => {
        map.getContainer().classList.remove('moving-map');
        TverBus.mapDragging(false);
    }, 350);
});

window.resizeMap = function () {
    map.invalidateSize({pan: true, animate: false});
};

window.setRouteLine = function (segments, approximate, stopId, number, visible, tracks = [], stopPoints = null) {
    selectedRoute = {segments, approximate, number, visible, tracks: parseTracks(tracks), stopPoints};
    drawLine(routeLine, visible ? segments : [], approximate, 'routeLine', darkMap ? '#67dcc0' : '#097d76');
    highlightStop(stopMarkers.get(stopId), stopId);
    drawBusPreview();
};

const favoriteColors = ['#783bb3', '#bb5a13', '#1456a7', '#a73664', '#426c20', '#7059ad', '#05788a', '#976213'];

window.setFavoriteRoutes = function (routes) {
    favoriteLines.clearLayers();
    favoriteLabels.clearLayers();
    favoriteRouteData = routes.map(([number, , , segments, approximate, tracks = []]) =>
        ({number, segments, approximate, tracks: parseTracks(tracks)}));
    const labelsByStop = new Map();
    routes.forEach(([number, lat, lng, segments, approximate], index) => {
        const color = favoriteColors[index % favoriteColors.length];
        if (segments.length) {
            const style = {pane: 'favoriteLines', interactive: false, smoothFactor: routeTolerance()};
            if (!approximate) {
                L.polyline(segments, {...style, color: darkMap ? '#131d17' : '#fff', weight: 8, opacity: 0.85})
                    .addTo(favoriteLines);
            }
            L.polyline(segments, {...style, color, weight: approximate ? 4 : 5,
                opacity: 0.95, dashArray: approximate ? '7 7' : null}).addTo(favoriteLines);
        }
        const key = lat + ',' + lng;
        let labels = labelsByStop.get(key);
        if (!labels) {
            labels = document.createElement('span');
            labels.className = 'favorite-route-labels';
            L.marker([lat, lng], {
                pane: 'favoriteLabels',
                icon: L.divIcon({html: labels, className: 'favorite-route-marker', iconSize: [0, 0]}),
                interactive: false,
                keyboard: false
            }).addTo(favoriteLabels);
            labelsByStop.set(key, labels);
        }
        const badge = document.createElement('span');
        badge.textContent = number;
        badge.style.backgroundColor = color;
        labels.append(badge);
    });
    drawBusPreview();
};

function extendBounds(bounds, layer) {
    const other = layer.getBounds();
    if (other.isValid()) bounds.extend(other);
}

function addVehicleBounds(bounds) {
    for (const entry of vehicleLayers.values()) {
        entry.markers.forEach(bus => bounds.extend(bus.deferredPoint || bus.marker.getLatLng()));
    }
}

window.fitFavoriteRoutes = function () {
    const bounds = L.latLngBounds([]);
    extendBounds(bounds, favoriteLines);
    extendBounds(bounds, favoriteLabels);
    addVehicleBounds(bounds);
    if (bounds.isValid()) {
        map.invalidateSize({pan: false});
        map.fitBounds(bounds, {maxZoom: 14, padding: [24, 36]});
    }
};

// A provider's vehicle IDs only identify vehicles inside that provider.
function compatibleBuses(a, b) {
    if (a.source === b.source || a.number !== b.number) return false;
    if (Math.abs(a.observedAt - b.observedAt) > 20000) return false;
    const distance = meters(a.target, b.target);
    if (!Number.isFinite(a.bearing) || !Number.isFinite(b.bearing)) return distance <= 10;
    return distance <= 38 && Math.abs(turnAngle(a.bearing, b.bearing)) <= 40;
}

// At Tver latitudes a 0.001° cell spans over 55 m on both axes.
// Compare each nearby pair once, retaining source order and ambiguous matches.
function matchVehicles(eligible) {
    const grid = new Map(), matches = new Map();
    function record(bus, other) {
        const choices = matches.get(bus);
        choices.set(other.source, choices.has(other.source) ? null : other);
    }
    for (const bus of eligible) {
        matches.set(bus, new Map());
        const y = Math.floor(bus.target[0] * 1000), x = Math.floor(bus.target[1] * 1000);
        const key = y * 400000 + x;
        const nearby = [];
        for (let dy = -1; dy <= 1; dy++) {
            for (let dx = -1; dx <= 1; dx++) {
                const bucket = grid.get(key + dy * 400000 + dx);
                if (!bucket) continue;
                for (const other of bucket) {
                    if (compatibleBuses(bus, other)) nearby.push(other);
                }
            }
        }
        // Layer iteration order determines the order of colours in the gradient.
        if (nearby.length > 1) nearby.sort((a, b) => a.matchOrder - b.matchOrder);
        for (const other of nearby) {
            record(bus, other);
            record(other, bus);
        }
        bus.matchOrder = matches.size;
        if (!grid.has(key)) grid.set(key, []);
        grid.get(key).push(bus);
    }
    return matches;
}

function mergeVehicleMarkers() {
    const now = Date.now();
    const routes = new Map();
    for (const entry of vehicleLayers.values()) {
        for (const bus of entry.markers) {
            bus.merged = false;
            bus.observedAt = bus.fixTime || bus.receivedAt;
            if (!routes.has(bus.number)) routes.set(bus.number, []);
            routes.get(bus.number).push(bus);
        }
    }
    for (const buses of routes.values()) {
        const eligible = buses.filter(bus => bus.sameSide && now - bus.observedAt < 60000);
        const matches = matchVehicles(eligible);
        const used = new Set();
        for (const bus of buses) {
            if (used.has(bus)) continue;
            const group = [bus];
            for (const other of matches.get(bus)?.values() || []) {
                if (!other || used.has(other)) continue;
                if (group.every(member => matches.get(other).get(member.source) === member
                        && matches.get(member).get(other.source) === other)) group.push(other);
            }
            const primary = group.find(item => item === openBusPopup?.bus) ||
                group.reduce((best, item) => item.fixTime > best.fixTime ? item : best);
            const labels = group.map(item => vehicleLayers.get(item.source).label).join(' · ');
            const colors = group.map(item => vehicleLayers.get(item.source).color);
            for (const item of group) {
                used.add(item);
                item.merged = item !== primary;
                const element = item.marker.getElement();
                if (element) {
                    const visibility = item.sameSide && !item.merged ? '' : 'hidden';
                    if (!visibility && item.deferredPoint) {
                        item.marker.setLatLng(item.deferredPoint);
                        item.deferredPoint = null;
                    }
                    if (element.style.visibility !== visibility) element.style.visibility = visibility;
                    const title = labels + ' · автобус № ' + item.number;
                    if (element.title !== title) element.title = title;
                }
            }
            if (primary.palette === labels) continue;
            primary.providers = labels;
            if (primary.provider) primary.provider.textContent = labels;
            const stops = colors.length === 3
                ? [colors[0] + ' 19%', colors[1] + ' 48% 54%', colors[2] + ' 81%']
                : [colors[0] + ' 25%', colors[1] + ' 75%'];
            if (primary.palette !== labels) {
                if (primary.palette && !reduceMotion.matches) {
                    const previous = document.createElement('span');
                    previous.className = 'bus-previous';
                    previous.style.background = getComputedStyle(primary.badge).background;
                    primary.badge.append(previous);
                    const fade = previous.animate([{opacity:1},{opacity:0}], {duration:320});
                    fade.onfinish = () => previous.remove();
                }
                primary.palette = labels;
            }
            if (colors.length > 1) {
                primary.badge.style.setProperty('--bus-color', 'linear-gradient(115deg,' + stops.join(',') + ')');
            } else {
                primary.badge.style.removeProperty('--bus-color');
            }
        }
    }
    spreadVehicleMarkers();
}

function spreadVehicleMarkers() {
    const groups = [], cells = new Map();
    for (const [source, entry] of vehicleLayers) {
        for (const bus of entry.markers) {
            if (bus.merged || !bus.sameSide) continue;
            const point = map.latLngToLayerPoint(bus.marker.getLatLng());
            const x = Math.floor(point.x / 17), y = Math.floor(point.y / 17);
            let group, best = groups.length;
            for (let dy = -1; dy <= 1; dy++) {
                for (let dx = -1; dx <= 1; dx++) {
                    const bucket = cells.get((y + dy) * 16777216 + x + dx);
                    if (!bucket) continue;
                    for (const index of bucket) {
                        if (index >= best) break;
                        const items = groups[index];
                        if (items[0].point.distanceTo(point) < 17 &&
                                items.every(item => item.source !== source || item.number !== bus.number)) {
                            group = items;
                            best = index;
                            break;
                        }
                    }
                }
            }
            if (!group) {
                group = [];
                const key = y * 16777216 + x;
                if (!cells.has(key)) cells.set(key, []);
                cells.get(key).push(groups.length);
                groups.push(group);
            }
            group.push({source, number: bus.number, point, badge: bus.badge});
        }
    }
    for (const group of groups) {
        group.forEach((bus, index) => {
            const offset = (index - (group.length - 1) / 2) * 26;
            const transform = 'translateX(' + offset + 'px)';
            if (bus.badge.style.transform !== transform) bus.badge.style.transform = transform;
        });
    }
}

function updateStopScale() {
    const scale = Math.max(0.35, Math.min(1, 1 + (map.getZoom() - 17) * 0.13));
    map.getPane('stops').style.setProperty('--stop-scale', String(scale));
}
map.on('zoom', updateStopScale);
updateStopScale();
map.on('zoomend', spreadVehicleMarkers);
map.on('popupopen', event => {
    if (!event.popup.bus) return;
    openBusPopup = event.popup;
    openBusPopup.bus.badge.classList.add('bus-selected');
    map.getContainer().classList.add('inspecting-bus');
    drawBusPreview();
    const close = event.popup.getElement().querySelector('.leaflet-popup-close-button');
    if (close) close.setAttribute('aria-label', 'Закрыть карточку автобуса');
});
map.on('popupclose', event => {
    if (event.popup !== openBusPopup) return;
    openBusPopup.bus.badge.classList.remove('bus-selected');
    map.getContainer().classList.remove('inspecting-bus');
    openBusPopup = undefined;
    drawBusPreview();
});

const movingBuses = new Set();
let animationFrame = 0;
const reduceMotion = window.matchMedia('(prefers-reduced-motion: reduce)');

function meters(a, b) {
    const longitudeScale = Math.cos((a[0] + b[0]) * Math.PI / 360);
    return 111195 * Math.hypot(b[0] - a[0], (b[1] - a[1]) * longitudeScale);
}

function between(a, b, ratio) {
    return [a[0] + (b[0] - a[0]) * ratio, a[1] + (b[1] - a[1]) * ratio];
}

// Coordinates and paths are replaced on update. Weak keys release old samples.
let projections = new WeakMap();
function projectOnLine(point, path) {
    let hits = projections.get(point);
    if (!hits) {
        hits = new WeakMap();
        projections.set(point, hits);
    }
    if (!hits.has(path)) hits.set(path, calculateProjection(point, path));
    return hits.get(path);
}

function calculateProjection(point, path) {
    let best;
    let traveled = 0;
    const eastScale = Math.cos(point[0] * Math.PI / 180);
    for (let i = 1; i < path.length; i++) {
        const a = path[i - 1];
        const b = path[i];
        const north = b[0] - a[0];
        const east = (b[1] - a[1]) * eastScale;
        const denominator = north * north + east * east;
        if (!denominator) continue;
        const ratio = Math.max(0, Math.min(1, ((point[0] - a[0]) * north
            + (point[1] - a[1]) * eastScale * east) / denominator));
        const candidate = between(a, b, ratio);
        const distance = meters(point, candidate);
        const length = meters(a, b);
        if (!best || distance < best.distance) {
            const bearing = Math.atan2(east, north) * 180 / Math.PI;
            best = {point: candidate, distance, index: i - 1, traveled: traveled + length * ratio, bearing};
        }
        traveled += length;
    }
    return best;
}

function nearbyTrack(bus) {
    const tracks = routeTracks(bus.number);
    const unique = tracks.some(track => track.variant.startsWith('y:'))
        ? tracks.filter(track => track.variant.startsWith('y:')) : tracks;
    const candidates = [];
    for (const track of unique) {
        const near = track.segments.map(path => projectOnLine(bus.target, path))
            .filter(hit => hit && hit.distance <= 45 && (!Number.isFinite(bus.bearing)
                || Math.abs(turnAngle(hit.bearing, bus.bearing)) < 75))
            .sort((a, b) => a.distance - b.distance)[0];
        if (near) candidates.push({track, distance: near.distance});
    }
    candidates.sort((a, b) => a.distance - b.distance);
    if (candidates.length === 1 || candidates.length > 1 && candidates[1].distance - candidates[0].distance >= 20) {
        return candidates[0].track;
    }
}

function movementPath(bus, origin, destination, direct) {
    const track = bus.variant ? trackFor(bus.number, bus.variant) : nearbyTrack(bus);
    let best;
    for (const path of track ? track.segments : []) {
        const a = projectOnLine(origin, path);
        const b = projectOnLine(destination, path);
        if (!a || !b || a.distance > 35 || b.distance > 35 || b.traveled < a.traveled) continue;
        const length = b.traveled - a.traveled;
        if (length > direct * 2.3 + 45) continue;
        const score = a.distance + b.distance + Math.abs(length - direct) * 0.15;
        if (!best || score < best.score) {
            best = {score, points: [origin, a.point, ...path.slice(a.index + 1, b.index + 1), b.point, destination]};
        }
    }
    return best ? best.points : [origin, destination];
}

function turnAngle(from, to) {
    return ((to - from + 180) % 360 + 360) % 360 - 180;
}

function updateHeading(bus, bearing) {
    if (!Number.isFinite(bearing)) {
        bus.heading.hidden = true;
        return;
    }
    bus.heading.hidden = false;
    bus.angle = Number.isFinite(bus.angle) ? bus.angle + turnAngle(bus.angle, bearing) : bearing;
    bus.heading.style.transform = 'rotate(' + bus.angle + 'deg)';
}

function placeBus(bus, point) {
    if ((bus.merged || bus.sameSide === false) && openBusPopup?.bus !== bus) {
        bus.deferredPoint = point;
        return;
    }
    bus.deferredPoint = null;
    bus.marker.setLatLng(point);
    if (openBusPopup && openBusPopup.bus === bus) openBusPopup.setLatLng(point);
}

function advanceBuses(now) {
    animationFrame = 0;
    if (!mapEnabled || document.hidden) return;
    const interval = 1000 / (cameraMoving ? 60 : 30);
    if (now - lastBusFrame < interval - 1) {
        if (movingBuses.size) animationFrame = requestAnimationFrame(advanceBuses);
        return;
    }
    lastBusFrame = now;
    for (const bus of movingBuses) {
        const movement = bus.movement;
        const progress = Math.min(1, (now - movement.started) / movement.duration);
        if (progress === 1) {
            placeBus(bus, bus.target);
            if (openBusPopup?.bus === bus) drawBusPreview();
            movingBuses.delete(bus);
            bus.movement = null;
            continue;
        }
        const t = Math.max(0, progress);
        const distance = movement.total * (movement.ease ? t * t * (3 - 2 * t) : t);
        while (movement.leg < movement.lengths.length - 1 && movement.lengths[movement.leg] < distance) {
            movement.leg++;
        }
        const prior = movement.leg === 0 ? 0 : movement.lengths[movement.leg - 1];
        const length = movement.lengths[movement.leg] - prior;
        const fraction = length > 0 ? (distance - prior) / length : 0;
        placeBus(bus, between(movement.points[movement.leg], movement.points[movement.leg + 1], fraction));
    }
    if (movingBuses.size) animationFrame = requestAnimationFrame(advanceBuses);
    else spreadVehicleMarkers();
}

function updateBus(bus, sample, now, viewport) {
    const variantChanged = bus.variant !== sample.variant;
    bus.variant = sample.variant;
    bus.direction = sample.direction;
    if (sample.fixTime && bus.fixTime >= sample.fixTime) {
        if (variantChanged && openBusPopup && openBusPopup.bus === bus) drawBusPreview();
        return;
    }
    bus.fixTime = sample.fixTime;
    const movement = meters(bus.target, sample.target);
    if (movement >= 18 && movement <= 350 && !variantChanged) {
        const north = sample.target[0] - bus.target[0];
        const east = (sample.target[1] - bus.target[1]) * Math.cos(bus.target[0] * Math.PI / 180);
        const observed = (Math.atan2(east, north) * 180 / Math.PI + 360) % 360;
        bus.bearing = !Number.isFinite(sample.bearing) || Math.abs(turnAngle(sample.bearing, observed)) > 75
            ? observed : sample.bearing;
    } else {
        bus.bearing = Number.isFinite(sample.bearing) ? sample.bearing : variantChanged ? null : bus.bearing;
    }
    updateHeading(bus, bus.bearing);
    if (variantChanged && openBusPopup && openBusPopup.bus === bus) drawBusPreview();
    if (movement < 0.5) return;
    bus.target = sample.target;
    const shown = bus.marker.getLatLng();
    const origin = bus.deferredPoint || [shown.lat, shown.lng];
    const direct = meters(origin, bus.target);
    const offscreen = openBusPopup?.bus !== bus && viewport &&
            !viewport.intersects(L.latLngBounds(origin, bus.target));
    const discontinuity = direct > 850 || (variantChanged && direct > 150);
    if (offscreen || !mapEnabled || document.hidden || reduceMotion.matches || direct < 2 || discontinuity) {
        bus.movement = null;
        // A discontinuity is a correction, not a journey across the city.
        if (discontinuity && !offscreen && mapEnabled && !document.hidden && !reduceMotion.matches && !bus.merged) {
            bus.badge.animate([{opacity: 0}, {opacity: 1}], {duration: 320});
        }
        movingBuses.delete(bus);
        placeBus(bus, bus.target);
        if (openBusPopup?.bus === bus) drawBusPreview();
        return;
    }
    const points = movementPath(bus, origin, bus.target, direct);
    let total = 0;
    const lengths = points.slice(1).map((point, i) => {
        total += meters(points[i], point);
        return total;
    });
    bus.movement = {points, lengths, total, leg: 0, started: now, ease: direct > 100,
        duration: Math.max(650, Math.min(5500, total * 35))};
    movingBuses.add(bus);
    if (!animationFrame) animationFrame = requestAnimationFrame(advanceBuses);
}

function createBus(entry, source, sample) {
    const {number, target, bearing} = sample;
    const badge = document.createElement('span');
    const digits = document.createElement('span');
    digits.className = 'bus-number';
    digits.textContent = number;
    badge.append(digits);
    const width = Math.min(120, Math.max(28, 12 + number.length * 8));
    badge.className = 'bus-mark bus-mark--' + source.toLowerCase();
    const heading = document.createElement('span');
    heading.className = 'bus-heading';
    heading.setAttribute('aria-hidden', 'true');
    badge.append(heading);
    const label = entry.label + ' · автобус № ' + number;
    const marker = L.marker(target, {
        icon: L.divIcon({html: badge, className: 'bus-marker', iconSize: [width, 24], iconAnchor: [width / 2, 12]}),
        title: label,
        alt: label,
        keyboard: true
    }).addTo(entry.layer);
    const bus = {...sample, marker, badge, heading, source};
    updateHeading(bus, bearing);
    marker.on('click', () => {
        const popup = document.createElement('div');
        popup.className = 'bus-info';
        const title = document.createElement('strong');
        title.textContent = 'Автобус № ' + number;
        const provider = document.createElement('span');
        bus.provider = provider;
        provider.textContent = bus.providers || entry.label;
        bus.destination = document.createElement('span');
        bus.destination.className = 'bus-destination';
        bus.freshness = document.createElement('span');
        const copy = document.createElement('button');
        copy.type = 'button';
        copy.className = 'bus-copy';
        copy.textContent = 'Скопировать данные';
        const copyDetails = () => {
            const track = bus.variant ? trackFor(number, bus.variant) : nearbyTrack(bus);
            const details = ['Автобус № ' + number, 'Позиция: ' + (bus.providers || entry.label),
                'Направление: ' + (track && track.destination || bus.variant || 'неизвестно'),
                'Линия: ' + (track && track.segments.length
                    ? (track.approximate ? 'примерная, OSRM' : 'геометрия Яндекса') : 'нет данных'),
                'Координаты: ' + bus.target.map(value => value.toFixed(6)).join(', ')];
            TverBus.copyRouteDetails(details.join('\n'));
        };
        copy.addEventListener('click', copyDetails);
        title.addEventListener('contextmenu', event => { event.preventDefault(); copyDetails(); });
        popup.append(title, provider, bus.destination, bus.freshness, copy);
        refreshBusIndicators();
        const maxWidth = Math.max(120, Math.min(300, map.getSize().x - 90));
        const card = L.popup({offset: [0, -17], className: 'bus-popup', maxWidth, autoPanPadding: [12, 20]})
            .setLatLng(marker.getLatLng()).setContent(popup);
        card.bus = bus;
        card.openOn(map);
    });
    return bus;
}

function nearestAnonymous(sample, candidates) {
    let nearest, first = Infinity, second = Infinity;
    for (const bus of candidates) {
        if (bus.id || bus.number !== sample.number || bus.direction !== sample.direction) continue;
        const distance = meters(bus.target, sample.target);
        if (distance < first) {
            second = first;
            first = distance;
            nearest = bus;
        } else if (distance < second) second = distance;
    }
    if (first <= 650 && second - first >= 28) return nearest;
}

// Provider callbacks often arrive together. Reconcile all layers once before paint.
let indicatorFrame = 0;
function scheduleIndicators() {
    if (!mapEnabled || document.hidden) return;
    if (!indicatorFrame) indicatorFrame = requestAnimationFrame(() => {
        indicatorFrame = 0;
        refreshBusIndicators();
    });
}

window.setVehicles = function (source, routes) {
    const entry = vehicleLayers.get(source);
    if (!entry) return;
    const previous = entry.markers;
    const seen = new Set();
    const identified = new Map(previous.filter(bus => bus.id).map(bus => [bus.id, bus]));
    const samples = [];
    for (const [number, positions] of routes) {
        for (const [lat, lng, bearing, id = '', variant = '', fixTime = 0, direction = -1] of positions) {
            samples.push({number, receivedAt: Date.now(), target: [lat, lng], bearing, id, variant, fixTime, direction});
        }
    }
    const now = performance.now();
    const viewport = map.getBounds().pad(0.25);
    entry.markers = samples.map(sample => {
        let bus = sample.id ? identified.get(sample.id) : nearestAnonymous(sample, previous);
        if (bus && (bus.number !== sample.number || seen.has(bus)
                || !sample.id && nearestAnonymous(bus, samples) !== sample)) bus = undefined;
        if (!bus) return createBus(entry, source, sample);
        seen.add(bus);
        bus.receivedAt = sample.receivedAt;
        updateBus(bus, sample, now, viewport);
        return bus;
    });
    for (const bus of previous) {
        if (!seen.has(bus)) {
            movingBuses.delete(bus);
            bus.movement = null;
            if (openBusPopup?.bus === bus) map.closePopup();
            entry.layer.removeLayer(bus.marker);
        }
    }
    scheduleIndicators();
};

let locationRequest;
window.stopLeafletLocation = function () {
    locationRequest = undefined;
    map.stopLocate();
    locationLayer.clearLayers();
};

function centerOnFix(fix) {
    const {latlng, bounds} = fix;
    locationRequest.center = false;
    map.setMaxBounds(catalogBounds.contains(latlng) ? catalogBounds : null);
    const zoom = Math.max(map.getMinZoom(), Math.min(17, map.getBoundsZoom(bounds)));
    map.setView(latlng, zoom);
}

window.startLeafletLocation = function (session, forWalk, center) {
    if (!forWalk && locationRequest && !locationRequest.forWalk) {
        locationRequest.session = session;
        if (center) {
            const fix = locationRequest.fix;
            const age = fix ? Date.now() - fix.timestamp : Infinity;
            if (age >= 0 && age <= 15000) centerOnFix(fix);
            else {
                locationRequest.center = true;
                locationRequest.errorReported = false;
            }
        }
        return;
    }
    window.stopLeafletLocation();
    locationRequest = {session, forWalk, center};
    map.locate({watch: true, setView: false, enableHighAccuracy: true,
        timeout: forWalk ? 20000 : 60000, maximumAge: 0});
};

map.on('locationfound', event => {
    if (!locationRequest) return;
    const {latlng, accuracy} = event;
    if (locationRequest.forWalk) {
        const {session} = locationRequest;
        window.stopLeafletLocation();
        TverBus.walkingLocation(session, latlng.lat, latlng.lng, accuracy);
        return;
    }
    locationLayer.clearLayers();
    L.circle(latlng, {pane: 'userLocation', radius: accuracy, color: '#1762c4',
        weight: 1, fillOpacity: 0.14, interactive: false}).addTo(locationLayer);
    L.marker(latlng, {pane: 'userLocation', icon: locationIcon,
        interactive: false, keyboard: false}).addTo(locationLayer);
    locationRequest.fix = event;
    if (locationRequest.center) centerOnFix(event);
});

map.on('dragstart', () => {
    if (locationRequest && !locationRequest.forWalk) locationRequest.center = false;
});

map.on('locationerror', event => {
    if (!locationRequest) return;
    const {session, forWalk, center, errorReported} = locationRequest;
    const terminal = event.code === 0 || event.code === 1;
    if (forWalk || terminal) window.stopLeafletLocation();
    else if (center) locationRequest.errorReported = true;
    if (forWalk || terminal || (center && !errorReported)) {
        TverBus.mapLocationError(session, event.code, forWalk || center);
    }
});

window.readMapCamera = function () {
    const center = map.getCenter();
    return {lat: center.lat, lng: center.lng, zoom: map.getZoom()};
};

window.restoreMapCamera = function (state) {
    if (!state || !Number.isFinite(state.lat) || !Number.isFinite(state.lng) || !Number.isFinite(state.zoom)) return;
    const center = L.latLng(state.lat, state.lng);
    map.setMaxBounds(catalogBounds.contains(center) ? catalogBounds : null);
    map.setView(center, state.zoom);
};

// Personal places
(() => {
    const paths = {
        home: 'M3 11 12 3l9 8M5 10v11h5v-7h4v7h5V10',
        work: 'M9 7V4h6v3M3 7h18v13H3zM3 12q9 4 18 0M12 13v2',
        star: 'm12 3 3 6 7 1-5 5 1 7-6-3-6 3 1-7-5-5 7-1z',
        shop: 'M4 10v11h16V10M3 10l2-7h14l2 7q-3 4-6 0-3 4-6 0-3 4-6 0',
        school: 'M2 9l10-6 10 6-10 6zM6 12v6q6 5 12 0v-6M22 9v8',
        health: 'M9 3h6v6h6v6h-6v6H9v-6H3V9h6z',
        park: 'M12 22v-8M6 15q-6-4 0-9 2-7 6-3 5-2 7 4 5 5-1 8z',
        cafe: 'M4 8h13v7q0 5-6 5H10q-6 0-6-5zM17 9h2q5 4-2 6M8 3v2M13 3v2',
        edit: 'M4 16 16 4q2-2 4 0t0 4L8 20l-5 1zM14 6l4 4'
    };
    const labels = {home:'Дом', work:'Работа', star:'Избранное', shop:'Магазин', school:'Учёба', health:'Медицина', park:'Парк', cafe:'Кафе'};
    const extraIcons = {
  "heart": [
    "Близкие",
    "M12 21 3 12C-2 4 7 0 12 7c5-7 14-3 9 5Z"
  ],
  "book": [
    "Библиотека",
    "M12 6Q7 3 2 5v14q5-2 10 1 5-3 10-1V5q-5-2-10 1v14"
  ],
  "sport": [
    "Спорт",
    "M2 10v4m3-8v12m3-9v6m8-6v6m3-9v12m3-8v4M8 12h8"
  ],
  "car": [
    "Парковка",
    "M5 21V3h8a6 6 0 0 1 0 12H5"
  ],
  "food": [
    "Ресторан",
    "M4 3v6q3 5 6 0V3M7 3v18M19 21V3q-6 3-4 11h4"
  ],
  "train": [
    "Вокзал",
    "M6 17V4q6-3 12 0v13H6M6 11h12M9 14h.1m5.9 0h.1M9 17l-4 5m10-5 4 5"
  ],
  "plane": [
    "Аэропорт",
    "M10 9V4q2-5 4 0v5l8 5v2l-8-2v4l2 3-4-1-4 1 2-3v-4l-8 2v-2Z"
  ],
  "sun": [
    "Отдых",
    "M17 12a5 5 0 1 1-10 0 5 5 0 1 1 10 0M12 2v2m0 16v2M2 12h2m16 0h2M5 5l1 1m12 12 1 1M5 19l1-1M18 6l1-1"
  ],
  "music": [
    "Музыка",
    "M9 17V5l11-2v12M9 17a3 3 0 1 1-6 0 3 3 0 1 1 6 0m11-2a3 3 0 1 1-6 0 3 3 0 1 1 6 0"
  ],
  "camera": [
    "Фото",
    "M3 7h5l2-3h4l2 3h5v13H3zM16 13a4 4 0 1 1-8 0 4 4 0 1 1 8 0"
  ],
  "bank": [
    "Банк",
    "M2 9l10-6 10 6H2M6 12v6m6-6v6m6-6v6M3 21h18"
  ],
  "box": [
    "Пункт выдачи",
    "M3 7l9-5 9 5v10l-9 5-9-5zM3 7l9 5 9-5M12 12v10M8 5l9 5"
  ],
  "gift": [
    "Подарки",
    "M3 8h18v5H3zM5 13v8h14v-8M12 21V8C1 8 8-3 12 8c4-11 11 0 0 0"
  ],
  "flag": [
    "Цель",
    "M5 22V4q4-3 8 0t7 0v10q-3 3-7 0t-8 0"
  ],
  "water": [
    "Бассейн",
    "M2 16q3-3 6 0t6 0 7 0M2 21q3-3 6 0t6 0 7 0M6 13V5q0-4 4-2m4 10V5q0-4 4-2M6 7h8M6 11h8"
  ],
  "bike": [
    "Велосипед",
    "M9 16a4 4 0 1 1-8 0 4 4 0 1 1 8 0m14 0a4 4 0 1 1-8 0 4 4 0 1 1 8 0M5 16l5-8h6l-5 8-3-11H6m13 11L15 4h3"
  ],
  "mail": [
    "Почта",
    "M3 5h18v14H3zM3 6l9 7 9-7"
  ],
  "mountain": [
    "Природа",
    "M2 20 11 4l5 9 2-3 5 10zM8 10l3 2 3-2"
  ],
  "hotel": [
    "Гостиница",
    "M3 4v17m0-5h18v5M3 12h18v4M7 9h1m4 2V7h6l3 4"
  ],
  "tools": [
    "Мастерская",
    "M14 4q-5 2-3 8l-8 7 3 3 8-8q8 1 7-8l-4 4-3-3 3-4z"
  ],
  "film": [
    "Кино",
    "M3 4h18v16H3zM7 4v16M17 4v16M3 9h4m10 0h4M3 15h4m10 0h4"
  ],
  "leaf": [
    "Дача",
    "M4 19Q1 5 21 3q0 20-17 16zM3 22 15 10"
  ]
};
    for (const [key, [label, path]] of Object.entries(extraIcons)) {
        labels[key] = label;
        paths[key] = path;
    }
    const palette = {'Хвоя':'#126449','Океан':'#2068a1','Ирис':'#7148ab','Вишня':'#b0315b','Терракота':'#b54a23','Графит':'#44556b'};
    const colors = Object.values(palette);
    const colorOf = p => colors.includes(p.color) ? p.color : colors[0];
    const icon = key => '<svg width="22" height="22" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="' + paths[key] + '"/></svg>';
    const panel = L.DomUtil.create('div', 'places');
    L.DomEvent.disableClickPropagation(panel);
    L.DomEvent.disableScrollPropagation(panel);
    const control = new L.Control({position:'topleft'});
    control.onAdd = () => panel;
    control.addTo(map);
    const bar = L.DomUtil.create('div', 'place-bar', panel);
    const menu = L.DomUtil.create('div', 'place-menu', panel);
    const editor = L.DomUtil.create('div', 'place-editor', panel);
    const pin = L.DomUtil.create('div', 'place-pin', map.getContainer());
    const markers = new Map();
    let places = [];
    let editing = null;
    let visible = true;
    let selectedIcon = 'star';
    function button(parent, label, html, action) {
        const el = L.DomUtil.create('button', '', parent);
        el.type = 'button';
        el.title = label;
        el.setAttribute('aria-label', label);
        el.innerHTML = html;
        el.onclick = action;
        return el;
    }
    function persist() { TverBus.writePlaces(JSON.stringify(places)); }
    try {
        const saved = TverBus.readPlaces();
        if (saved) places = JSON.parse(saved);
        else {
            for (const key of ['home','work']) {
                const old = TverBus.readPlace(key);
                if (old) {
                    const [lat,lng] = JSON.parse(old);
                    places.push({id:key, name:labels[key], icon:key, lat, lng});
                }
            }
        }
        places = places.filter(p => p && Object.prototype.hasOwnProperty.call(labels,p.icon) && Number.isFinite(p.lat) && Number.isFinite(p.lng));
    } catch (invalid) { places = []; }
    function close() {
        editing = null;
        editor.classList.remove('positioning');
        menu.hidden = editor.hidden = pin.hidden = true;
        bar.hidden = false;
    }
    function focus(p) {
        close();
        map.setView([p.lat,p.lng], Math.max(16,map.getZoom()));
    }
    function draw() {
        for (const marker of markers.values()) marker.remove();
        markers.clear();

        for (const p of places) {
            if (!visible) break;
            const marker = L.marker([p.lat,p.lng], {title:p.name, alt:p.name, zIndexOffset:1200,
                icon:L.divIcon({className:'place-symbol', html:icon(p.icon), iconSize:[36,36], iconAnchor:[18,18]})}).addTo(map);
            marker.getElement().style.backgroundColor = colorOf(p);
            marker.on('click', () => { if (!editing) edit(p); });
            markers.set(p.id,marker);

        }
        updateLabels();
        drawBar();
    }
    function updateLabels() {
        for (const p of places) {
            const marker = markers.get(p.id);
            if (!marker) continue;
            if (map.getZoom() < 17) marker.unbindTooltip();
            else if (!marker.getTooltip()) {
                const label = document.createElement('span');
                label.textContent = p.name;
                marker.bindTooltip(label, {permanent:true, direction:'bottom', offset:[0,18], className:'place-caption'});
            }
        }
    }
    map.on('zoomend', updateLabels);
    map.on('contextmenu', event => {
        if (editing || event.originalEvent?.target !== map.getContainer()) return;
        map.setView(event.latlng, map.getZoom(), {animate:false});
        TverBus.placeFeedback();
        edit(null);
    });
    function drawBar() {
        bar.replaceChildren();
        for (const p of places.slice(0,5)) {
            const shortcut = button(bar,p.name,icon(p.icon),() => focus(p));
            shortcut.style.setProperty('--swatch', colorOf(p));
        }
        button(bar,'Управление метками',icon('edit'),showMenu);
    }
    function startDrag(event, row, place) {
        if (!event.isPrimary || event.button !== 0 || places.length < 2) return;
        event.preventDefault();
        event.stopPropagation();
        const handle = event.currentTarget;
        const id = event.pointerId;
        handle.setPointerCapture(id);
        const from = places.indexOf(place);
        const rows = Array.from(menu.querySelectorAll('.place-row'));
        const height = row.getBoundingClientRect().height;
        const start = event.clientY;
        const initialScroll = menu.scrollTop;
        let y = start;
        let to = from;
        let frame;
        row.classList.add('dragging');

        function update() {
            const bounds = menu.getBoundingClientRect();
            if (y < bounds.top + 30 && y < start) menu.scrollTop -= 5;
            if (y > bounds.bottom - 30 && y > start) menu.scrollTop += 5;
            const delta = y - start + menu.scrollTop - initialScroll;
            const offset = Math.max(-from * height, Math.min((rows.length - 1 - from) * height, delta));
            row.style.transform = 'translateY(' + offset + 'px)';
            const target = from + Math.round(offset / height);
            if (target !== to) {
                to = target;
                TverBus.placeFeedback();
                rows.forEach((item, index) => {
                    if (index === from) return;
                    let shift = 0;
                    if (index > from && index <= to) shift = -height;
                    if (index < from && index >= to) shift = height;
                    item.style.transform = 'translateY(' + shift + 'px)';
                });
            }
        }
        function tick() {
            update();
            frame = requestAnimationFrame(tick);
        }
        function finish(e) {
            if (e.pointerId !== id) return;
            cancelAnimationFrame(frame);
            handle.onpointermove = handle.onpointerup = handle.onpointercancel = handle.onlostpointercapture = null;
            if (e.type === 'pointerup') {
                y = e.clientY;
                update();
            } else {
                to = from;
            }
            row.classList.remove('dragging');
            rows.forEach(item => item.style.transform = '');
            if (from === to) return;
            places.splice(from, 1);
            places.splice(to, 0, place);
            menu.insertBefore(row, to < from ? rows[to] : rows[to].nextSibling);
            persist();
            drawBar();
        }
        handle.onpointermove = e => { if (e.pointerId === id) y = e.clientY; };
        handle.onpointerup = handle.onpointercancel = handle.onlostpointercapture = finish;
        tick();
    }

    function showMenu() {
        close();
        menu.replaceChildren();
        for (const p of places) {
            const row = L.DomUtil.create('div','place-row',menu);
            const go = button(row,p.name,'',() => focus(p));
            go.innerHTML = icon(p.icon);
            go.style.setProperty('--swatch', colorOf(p));
            go.append(document.createTextNode(p.name));
            button(row,'Изменить '+p.name,icon('edit'),() => edit(p));
            const handle = button(row, 'Перетащить «' + p.name + '»', '<span></span>', null);
            handle.className = 'place-grip';
            handle.onpointerdown = event => startDrag(event, row, p);
        }
        button(menu,'Добавить метку','＋ Добавить метку',() => edit(null));
        if (places.length) {
            const action = visible ? 'Скрыть метки' : 'Показать метки';
            button(menu, action, action, () => { visible = !visible; close(); draw(); });
        }
        button(menu,'Закрыть','Закрыть',close);
        menu.hidden = false;
    }
    function edit(p) {
        close();
        map.closePopup();
        editing = p || {id:Date.now().toString(36)+Math.random().toString(36).slice(2), name:'', icon:'star'};
        selectedIcon = editing.icon;
        if (p) {
            markers.get(p.id)?.remove();
            map.setView([p.lat,p.lng],Math.max(16,map.getZoom()));
        }
        editor.replaceChildren();
        const title = L.DomUtil.create('strong','',editor);
        title.textContent = p ? 'Изменить метку' : 'Новая метка';
        const name = L.DomUtil.create('input','',editor);
        name.placeholder = 'Название';
        name.maxLength = 32;
        name.value = editing.name;
        const icons = L.DomUtil.create('div','place-icons',editor);
        for (const key of Object.keys(labels)) {
            const choice = button(icons,labels[key],icon(key),() => {
                selectedIcon = key;
                for (const child of icons.children) child.classList.toggle('chosen',child === choice);
                pin.innerHTML = icon(key);
            });
            choice.classList.toggle('chosen',key === selectedIcon);
        }
        let color = colorOf(editing);
        const swatches = L.DomUtil.create('div','place-colors',editor);
        for (const [label, value] of Object.entries(palette)) {
            const swatch = button(swatches, label, '', () => {
                color = value;
                for (const item of swatches.children) item.setAttribute('aria-pressed', String(item === swatch));
            });
            swatch.style.setProperty('--swatch',value);
            swatch.setAttribute('aria-pressed', String(color === value));
        }
        button(editor,'Выбрать точку','Выбрать точку',() => {
            name.blur();
            editor.classList.add('positioning');
            editor.scrollTop = 0;
            pin.style.setProperty('--pin',color);
            pin.hidden = false;
        });
        L.DomUtil.create('small','',editor).textContent = 'Подвинь карту под указатель';
        pin.innerHTML = icon(selectedIcon);
        button(editor,'Сохранить','Сохранить',() => {
            const point = map.getCenter();
            const updated = {...editing, color, name:name.value.trim() || labels[selectedIcon], icon:selectedIcon, lat:point.lat, lng:point.lng};
            const index = places.findIndex(item => item.id === updated.id);

            if (index < 0) places.push(updated);
            else places[index] = updated;
            persist();
            visible = true;
            TverBus.placeFeedback();
            close();
            draw();
        });
        button(editor,'Назад','Назад',() => {
            editor.classList.remove('positioning');
            pin.hidden = true;
        });
        if (p) button(editor,'Удалить','Удалить',() => {
            places = places.filter(item => item.id !== p.id);
            persist();
            close();
            draw();
        });
        button(editor,'Отмена','Отмена',() => { close(); draw(); });
        bar.hidden = true;
        editor.hidden = false;
    }
    close();
    draw();
})();

syncRendering();

// Collect frame timings only while the developer sheet is open.
let statsFrame = 0, statsStart = 0, statsCount = 0, statsFps = -1;
function sampleFrames(now) {
    if (!statsStart) statsStart = now;
    else statsCount++;
    if (now - statsStart >= 1000) {
        statsFps = Math.round(1000 * statsCount / (now - statsStart));
        statsStart = now;
        statsCount = 0;
    }
    statsFrame = requestAnimationFrame(sampleFrames);
}
window.enableMapStats = enabled => {
    cancelAnimationFrame(statsFrame);
    statsStart = statsCount = 0;
    statsFps = -1;
    if (enabled) statsFrame = requestAnimationFrame(sampleFrames);
};
window.mapStats = () => {
    if (!statsFrame) window.enableMapStats(true);
    const bounds = map.getBounds();
    let visible = 0, buses = 0, combined = 0;
    for (const marker of mountedStops) if (bounds.contains(marker.getLatLng())) visible++;
    for (const layer of vehicleLayers.values()) {
        for (const bus of layer.markers) {
            if (!bus.sameSide || !bounds.contains(bus.deferredPoint || bus.marker.getLatLng())) continue;
            if (bus.merged) combined++;
            else buses++;
        }
    }
    return [statsFps, visible, buses, combined];
};

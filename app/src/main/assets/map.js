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
const networkLocationLayer = L.layerGroup().addTo(map);
const vehicleLayers = new Map([
    ['YANDEX', {label: 'Яндекс Карты', layer: L.layerGroup().addTo(map), markers: []}],
    ['VOLGA', {label: 'Волга', layer: L.layerGroup().addTo(map), markers: []}],
    ['BUSTIME', {label: 'Bustime', layer: L.layerGroup().addTo(map), markers: []}]
]);
let active;
function highlightStop(marker) {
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
    for (const entry of vehicleLayers.values()) {
        for (const bus of entry.markers) {
            const age = bus.fixTime ? Math.max(0, (Date.now() - bus.fixTime) / 1000) : null;
            const stale = age !== null && age >= 60;
            let approaching;
            let sameSide = !arrivalFocus;
            if (arrivalFocus && (!arrivalFocus.number || arrivalFocus.number === bus.number)
                    && Number.isFinite(bus.bearing)) {
                const track = bus.variant ? trackFor(bus.number, bus.variant) : nearbyTrack(bus);
                const servesPlatform = track && track.stopPoints.some(point => {
                    const distance = meters(point, arrivalFocus.point);
                    if (distance > 35) return false;
                    for (const marker of stopMarkers.values()) {
                        const other = marker.getLatLng();
                        const location = [other.lat, other.lng];
                        if (meters(location, arrivalFocus.point) > 3 && meters(point, location) + 3 < distance) return false;
                    }
                    return true;
                });
                const matches = [];
                for (const path of servesPlatform ? track.segments : []) {
                    const position = projectOnLine(bus.target, path);
                    const stop = projectOnLine(arrivalFocus.point, path);
                    if (position && stop && position.distance <= 25 && stop.distance <= 25
                            && Math.abs(turnAngle(position.bearing, bus.bearing)) < 50) {
                        const remaining = stop.traveled - position.traveled;
                        if (Math.abs(remaining) > 20) matches.push(remaining > 0);
                        sameSide = true;
                    }
                }
                if (matches.length && matches.every(value => value === matches[0])) approaching = matches[0];
            }
            const icon = bus.marker.getElement();
            if (icon) icon.style.visibility = sameSide ? '' : 'hidden';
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
}
window.setApproaching = function (enabled) {
    showApproaching = enabled;
    refreshBusIndicators();
};
window.setArrivalFocus = function (lat, lng, number) {
    arrivalFocus = Number.isFinite(lat) ? {point: [lat, lng], number} : undefined;
    refreshBusIndicators();
};
setInterval(refreshBusIndicators, 5000);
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

function drawLine(group, segments, approximate, pane, color) {
    group.clearLayers();
    if (!segments.length) return;
    const style = {pane, interactive: false, smoothFactor: 0};
    if (!approximate) {
        L.polyline(segments, {...style, color: darkMap ? '#131d17' : '#fff', weight: 8, opacity: 0.95})
            .addTo(group);
    }
    L.polyline(segments, {...style, color, weight: approximate ? 4 : 5,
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
    drawLine(vehicleRoute, route ? route.segments : [], route && route.approximate,
        'vehicleRoute', darkMap ? '#ffd16f' : '#ad5c07');
    updateRoadAttribution(route);
    filterStops(route && route.stopPoints.length ? route.stopPoints : selectedRoute?.stopPoints);
}

window.setVehicleRoute = function (row) {
    const [track] = parseTracks([row]);
    requestedVehicleTracks.delete(track.variant);
    vehicleTracks.set(track.variant, track);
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

function filterStops(points) {
    let visible;
    if (Array.isArray(points)) {
        visible = new Set(active ? [active] : []);
        for (const point of points) {
            let nearest;
            let limit = 65;
            for (const marker of stopMarkers.values()) {
                const position = marker.getLatLng();
                const distance = meters(point, [position.lat, position.lng]);
                if (distance < limit) {
                    limit = distance;
                    nearest = marker;
                }
            }
            if (nearest) visible.add(nearest);
        }
    }
    for (const [id, marker] of stopMarkers) {
        const show = visible ? visible.has(marker) : !citySearchStops || citySearchStops.has(id);
        if (show && !stops.hasLayer(marker)) stops.addLayer(marker);
        if (!show && stops.hasLayer(marker)) stops.removeLayer(marker);
    }
    if (!transitOnline) showStopNames();
}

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
        opacity: 0.6, weight: 2, smoothFactor: 0}).addTo(transitDiagram);
    showStopNames();
}

function showStopNames() {
    stopLabels.clearLayers();
    if (transitOnline || map.getZoom() < 14) return;
    const grid = new Set();
    const area = map.getBounds();
    for (const marker of stopMarkers.values()) {
        const point = marker.getLatLng();
        if (!stops.hasLayer(marker) || !area.contains(point)) continue;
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
    highlightStop(marker);
};

window.setStops = function (rows, paths = []) {
    offlinePaths = paths;
    stops.clearLayers();
    stopMarkers.clear();
    active = undefined;
    rows.forEach(([id, lat, lng, name]) => {
        const label = document.createElement('span');
        label.textContent = name;
        const marker = L.marker([lat, lng], {pane: 'stops', icon: stopIcon, title: name, alt: name, keyboard: true});
        marker.bindTooltip(label, {direction: 'top'});
        marker.on('click', () => {
            highlightStop(marker);
            TverBus.selectStop(id);
        });
        catalogBounds.extend([lat, lng]);
        stopMarkers.set(id, marker);
        stops.addLayer(marker);
    });
    map.setMinZoom(8);
    // Expanding the permissible area for an explicit regional search must never reframe the city.
    map.setMaxBounds(catalogBounds.pad(0.03));
    drawOfflineNetwork();
    drawBusPreview();
};

window.resizeMap = function () {
    map.invalidateSize({pan: true, animate: false});
};

window.setRouteLine = function (segments, approximate, stopId, number, visible, tracks = [], stopPoints = null) {
    selectedRoute = {segments, approximate, number, visible, tracks: parseTracks(tracks), stopPoints};
    drawLine(routeLine, visible ? segments : [], approximate, 'routeLine', darkMap ? '#67dcc0' : '#097d76');
    highlightStop(stopMarkers.get(stopId));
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
            const style = {pane: 'favoriteLines', interactive: false, smoothFactor: 0};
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
        entry.markers.forEach(bus => bounds.extend(bus.marker.getLatLng()));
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

function spreadVehicleMarkers() {
    const groups = [];
    for (const [source, entry] of vehicleLayers) {
        for (const bus of entry.markers) {
            const point = map.latLngToLayerPoint(bus.marker.getLatLng());
            let group = groups.find(items => items[0].point.distanceTo(point) < 17
                && items.every(item => item.source !== source || item.number !== bus.number));
            if (!group) {
                group = [];
                groups.push(group);
            }
            group.push({source, number: bus.number, point, badge: bus.badge});
        }
    }
    for (const group of groups) {
        group.forEach((bus, index) => {
            const offset = (index - (group.length - 1) / 2) * 26;
            bus.badge.style.transform = 'translateX(' + offset + 'px)';
        });
    }
}

function updateStopScale() {
    map.getPane('stops').classList.toggle('stops-compact', map.getZoom() < 15);
}
map.on('zoomend', updateStopScale);
updateStopScale();
map.on('zoomend', spreadVehicleMarkers);
map.on('popupopen', event => {
    if (!event.popup.bus) return;
    openBusPopup = event.popup;
    drawBusPreview();
    const close = event.popup.getElement().querySelector('.leaflet-popup-close-button');
    if (close) close.setAttribute('aria-label', 'Закрыть карточку автобуса');
});
map.on('popupclose', event => {
    if (event.popup !== openBusPopup) return;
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

function projectOnLine(point, path) {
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
    bus.marker.setLatLng(point);
    if (openBusPopup && openBusPopup.bus === bus) openBusPopup.setLatLng(point);
}

function advanceBuses(now) {
    animationFrame = 0;
    for (const bus of movingBuses) {
        const movement = bus.movement;
        const progress = Math.min(1, (now - movement.started) / movement.duration);
        if (progress === 1) {
            placeBus(bus, bus.target);
            movingBuses.delete(bus);
            continue;
        }
        const distance = movement.total * Math.max(0, progress);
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

function updateBus(bus, sample, now) {
    const variantChanged = bus.variant !== sample.variant;
    bus.variant = sample.variant;
    bus.direction = sample.direction;
    if (sample.fixTime && bus.fixTime >= sample.fixTime) {
        if (variantChanged && openBusPopup && openBusPopup.bus === bus) drawBusPreview();
        return;
    }
    const sameTarget = meters(bus.target, sample.target) < 0.5;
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
    if (sameTarget) return;
    bus.target = sample.target;
    const shown = bus.marker.getLatLng();
    const origin = [shown.lat, shown.lng];
    const direct = meters(origin, bus.target);
    if (reduceMotion.matches || direct < 2 || direct > 850 || (variantChanged && direct > 150)) {
        movingBuses.delete(bus);
        placeBus(bus, bus.target);
        return;
    }
    const points = movementPath(bus, origin, bus.target, direct);
    let total = 0;
    const lengths = points.slice(1).map((point, i) => {
        total += meters(points[i], point);
        return total;
    });
    bus.movement = {points, lengths, total, leg: 0, started: now, duration: Math.max(1400, Math.min(10500, total * 75))};
    movingBuses.add(bus);
    if (!animationFrame) animationFrame = requestAnimationFrame(advanceBuses);
}

function createBus(entry, source, sample) {
    const {number, target, bearing} = sample;
    const badge = document.createElement('span');
    badge.textContent = number;
    badge.className = 'bus-mark bus-mark--' + source.toLowerCase();
    const heading = document.createElement('span');
    heading.className = 'bus-heading';
    heading.setAttribute('aria-hidden', 'true');
    badge.append(heading);
    const label = entry.label + ' · автобус № ' + number;
    const marker = L.marker(target, {
        icon: L.divIcon({html: badge, className: 'bus-marker', iconSize: [28, 24], iconAnchor: [14, 12]}),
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
        provider.textContent = entry.label;
        bus.destination = document.createElement('span');
        bus.destination.className = 'bus-destination';
        bus.freshness = document.createElement('span');
        const copy = document.createElement('button');
        copy.type = 'button';
        copy.className = 'bus-copy';
        copy.textContent = 'Скопировать данные';
        const copyDetails = () => {
            const track = bus.variant ? trackFor(number, bus.variant) : nearbyTrack(bus);
            const details = ['Автобус № ' + number, 'Позиция: ' + entry.label,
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
    const matches = candidates.filter(bus => !bus.id && bus.number === sample.number && bus.direction === sample.direction)
        .map(bus => ({bus, distance: meters(bus.target, sample.target)}))
        .sort((a, b) => a.distance - b.distance);
    if (matches.length && matches[0].distance <= 650
            && (matches.length === 1 || matches[1].distance - matches[0].distance >= 28)) return matches[0].bus;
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
            samples.push({number, target: [lat, lng], bearing, id, variant, fixTime, direction});
        }
    }
    const now = performance.now();
    entry.markers = samples.map(sample => {
        let bus = sample.id ? identified.get(sample.id) : nearestAnonymous(sample, previous);
        if (bus && (bus.number !== sample.number || seen.has(bus)
                || !sample.id && nearestAnonymous(bus, samples) !== sample)) bus = undefined;
        if (!bus) return createBus(entry, source, sample);
        seen.add(bus);
        updateBus(bus, sample, now);
        return bus;
    });
    for (const bus of previous) {
        if (!seen.has(bus)) {
            movingBuses.delete(bus);
            entry.layer.removeLayer(bus.marker);
        }
    }
    spreadVehicleMarkers();
    refreshBusIndicators();
};

let locationRequest;
let networkLocationRequest;

window.beginNetworkLocation = function (request) {
    networkLocationRequest = {request, center: true};
    networkLocationLayer.clearLayers();
};

window.cancelNetworkLocation = function () {
    networkLocationRequest = undefined;
    networkLocationLayer.clearLayers();
};

window.showNetworkLocation = function (request, lat, lng, accuracy) {
    if (networkLocationRequest?.request !== request) return;
    const {center} = networkLocationRequest;
    networkLocationRequest = undefined;
    const fix = locationRequest?.fix;
    const age = fix ? Date.now() - fix.timestamp : Infinity;
    if (age >= 0 && age <= 15000 && fix.accuracy <= accuracy) {
        TverBus.networkLocationShown(request, false, 0);
        return;
    }
    locationLayer.clearLayers();
    const point = L.latLng(lat, lng);
    const area = L.circle(point, {pane: 'userLocation', radius: accuracy, color: '#3e8783',
        weight: 2, dashArray: '5 5', fillOpacity: 0.18}).addTo(networkLocationLayer);
    area.bindTooltip('Примерное местоположение · beaconDB');
    if (center) {
        map.setMaxBounds(catalogBounds.contains(point) ? catalogBounds : null);
        map.fitBounds(area.getBounds(), {maxZoom: 16, padding: [24, 24]});
    }
    TverBus.networkLocationShown(request, true, Math.round(accuracy));
};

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
    networkLocationLayer.clearLayers();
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
    if (networkLocationRequest) networkLocationRequest.center = false;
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

// Personal places stay separate from the transit layers.
(() => {
    const names = {home: 'Дом', work: 'Работа'};
    const paths = {
        home: 'M3 11 12 3l9 8M5 10v11h5v-7h4v7h5V10',
        work: 'M9 7V4h6v3M3 7h18v13H3zM3 12q9 4 18 0M12 13v2',
        edit: 'M4 16 16 4q2-2 4 0t0 4L8 20l-5 1zM14 6l4 4'
    };
    const icon = key => '<svg width="22" height="22" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="' + paths[key] + '"/></svg>';
    const markers = new Map();
    const shortcuts = new Map();
    const panel = L.DomUtil.create('div', 'places');
    L.DomEvent.disableClickPropagation(panel);
    L.DomEvent.disableScrollPropagation(panel);
    const control = new L.Control({position: 'topright'});
    control.onAdd = () => panel;
    control.addTo(map);
    const bar = L.DomUtil.create('div', 'place-bar', panel);
    const menu = L.DomUtil.create('div', 'place-menu', panel);
    const editor = L.DomUtil.create('div', 'place-editor', panel);
    const pin = L.DomUtil.create('div', 'place-pin', map.getContainer());
    let editing = null;

    function button(parent, label, html, action) {
        const el = L.DomUtil.create('button', '', parent);
        el.type = 'button';
        el.title = label;
        el.setAttribute('aria-label', label);
        el.innerHTML = html;
        el.onclick = action;
        return el;
    }

    function render(key, point) {
        const marker = L.marker(point, {
            title: names[key], alt: names[key], zIndexOffset: 1200,
            icon: L.divIcon({className: 'place-symbol', html: icon(key), iconSize: [36,36], iconAnchor: [18,18]})
        });
        marker.on('click', () => edit(key));
        markers.set(key, marker.addTo(map));
        shortcuts.get(key).classList.add('saved');
    }

    function close() {
        if (editing && markers.has(editing)) markers.get(editing).addTo(map);
        editing = null;
        menu.hidden = editor.hidden = pin.hidden = true;
        bar.hidden = false;
    }

    function edit(key) {
        close();
        map.closePopup();
        editing = key;
        const old = markers.get(key);
        if (old) {
            old.remove();
            map.setView(old.getLatLng(), Math.max(16, map.getZoom()));
        }
        pin.innerHTML = icon(key);
        editor.firstChild.textContent = names[key] + ' · двигай карту';
        bar.hidden = true;
        editor.hidden = pin.hidden = false;
    }

    for (const key of Object.keys(names)) {
        shortcuts.set(key, button(bar, names[key], icon(key), () => {
            const marker = markers.get(key);
            if (!marker) return edit(key);
            close();
            map.setView(marker.getLatLng(), Math.max(16, map.getZoom()));
        }));
        button(menu, 'Изменить метку «' + names[key] + '»', icon('edit') + names[key], () => edit(key));
        const saved = TverBus.readPlace(key);
        if (saved) {
            try {
                const [lat, lng] = JSON.parse(saved);
                if (Number.isFinite(lat) && Number.isFinite(lng)) render(key, [lat, lng]);
            } catch (invalid) {
                // A damaged preference only affects this shortcut.
            }
        }
    }
    button(bar, 'Изменить метки', icon('edit'), () => { menu.hidden = !menu.hidden; });
    L.DomUtil.create('strong', '', editor);
    button(editor, 'Сохранить метку', 'Сохранить', () => {
        const point = map.getCenter();
        TverBus.savePlace(editing, point.lat, point.lng);
        render(editing, point);
        close();
    });
    button(editor, 'Отменить перенос', 'Отмена', close);
    map.on('click', () => { menu.hidden = true; });
    close();
})();

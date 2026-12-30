package ru.tverbus.arrivals;

import android.Manifest;

import android.app.Activity;
import android.app.DownloadManager;
import android.app.Dialog;
import android.app.NotificationManager;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.location.Location;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.InputFilter;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.webkit.GeolocationPermissions;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.time.LocalDate;
import java.time.Instant;
import java.time.Duration;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import ru.tverbus.arrivals.Arrivals.Result;
import ru.tverbus.arrivals.Arrivals.Coordinate;
import ru.tverbus.arrivals.Arrivals.Route;
import ru.tverbus.arrivals.Arrivals.Source;
import ru.tverbus.arrivals.Arrivals.Stop;
import ru.tverbus.arrivals.Arrivals.Time;
import ru.tverbus.arrivals.Arrivals.YandexStop;
import ru.tverbus.arrivals.Arrivals.YandexBranch;
import ru.tverbus.arrivals.Arrivals.YandexLine;

public final class MainActivity extends Activity {
    private record Palette(int background, int card, int ink, int muted, int accent, int pale,
                           int border, int surface, int danger, int dangerPale, int handle) {}

    private static final Palette LIGHT = new Palette(0xFFF8F8F2, 0xFFFFFFFF, 0xFF142D25, 0xFF50675D,
            0xFF126449, 0xFFE8F2EB, 0xFFDCE7DF, 0xFFF2F6F1, 0xFF9E333C, 0xFFFBEDEF, 0xFFB8C9BE);
    private static final Palette DARK = new Palette(0xFF101714, 0xFF19241F, 0xFFEFF7F3, 0xFF93AFA0,
            0xFF78E5B0, 0xFF22332B, 0xFF35493D, 0xFF1E2C24, 0xFFFFADB3, 0xFF492A30, 0xFF708A7B);
    private static final int WHITE = 0xFFFFFFFF;
    private static final int HERO = 0xFF133D33;
    private static final int ETA_PANEL = 0xFF17352E;
    private static final int LIVE_TIME = 0xFFAFF2B8;
    private static final int ARRIVAL_DETAIL = 0xFFD3E5DB;
    private static final int MAX_VISIBLE_ARRIVALS = 6;
    private static final int LOCATION_PERMISSION_REQUEST = 41;
    private static final int NOTIFICATION_PERMISSION_REQUEST = 42;
    private static final long VEHICLE_REFRESH_MS = 15_000;
    private static final String ASSET_HOST = "appassets.androidplatform.net";
    private static final String MAP_URL = "https://" + ASSET_HOST + "/assets/map.html";
    private static final String OSM_CREDIT = "https://www.openstreetmap.org/copyright";
    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm", new Locale("ru"))
            .withZone(ZoneId.of("Europe/Moscow"));

    private final Handler main = new Handler(Looper.getMainLooper());
    // Accessed only from the main thread. Each screen owns its pending work.
    private final class Requests {
        private final List<Future<?>> tasks = new ArrayList<>();

        void execute(Runnable job) {
            tasks.removeIf(Future::isDone);
            tasks.add(workers.submit(job));
        }

        void cancel() {
            for (Future<?> task : tasks) task.cancel(true);
            tasks.clear();
        }
    }

    private final Requests chooserReads = new Requests();
    private final Requests forecastReads = new Requests();
    private final Requests geometryReads = new Requests();
    private final Requests searchReads = new Requests();
    private final List<Future<?>> vehicleReads = new ArrayList<>();

    private final ExecutorService workers = Executors.newFixedThreadPool(3);
    private final ExecutorService walkingWorker = Executors.newSingleThreadExecutor();
    private final ExecutorService vehicleWorkers = Executors.newFixedThreadPool(3);
    private final ExecutorService favoriteLineWorker = Executors.newSingleThreadExecutor();
    private final Bustime bustime = new Bustime();
    private final Map<Long, Stop> stops = new HashMap<>();
    private final Map<Long, String> yandexIds = new HashMap<>();
    private final Map<Source, SourceCard> cards = new EnumMap<>(Source.class);
    private final EnumSet<Source> expanded = EnumSet.noneOf(Source.class);
    private final Map<Source, Result> results = new EnumMap<>(Source.class);
    private final Map<Source, CheckBox> vehicleSwitches = new EnumMap<>(Source.class);
    private final Map<Source, Map<String, List<LiveVehicles.Position>>> vehiclePositions = new EnumMap<>(Source.class);
    private final Map<String, FavoriteLine> favoriteLines = new LinkedHashMap<>();
    private final Map<Source, Long> vehicleLastRequest = new EnumMap<>(Source.class);
    private final Set<Long> vehicleRouteRequests = new LinkedHashSet<>();
    private final EnumSet<Source> vehiclePending = EnumSet.noneOf(Source.class);
    private final EnumSet<Source> vehicleFailed = EnumSet.noneOf(Source.class);

    private final Runnable refreshLater = () -> refresh(null);
    private final Runnable refreshVehiclesLater = this::refreshVehicleLayers;
    private final Runnable ticker = new Runnable() {
        @Override public void run() {
            long minute = Instant.now().getEpochSecond() / 60;
            if (minute != currentMinute && currentChooser != null && choices != null) {
                showRouteChoices(currentChooser);
            }
            if (minute != currentMinute) forecastCache.prune(System.currentTimeMillis());
            currentMinute = minute;
            render();
            main.postDelayed(this, 5_000);
        }
    };

    private SharedPreferences preferences;
    private Palette colors;
    private boolean darkTheme;
    private float layoutScale = 1f;
    private boolean compactMapToolbar;
    private boolean themeRecreating;
    private final Runnable themeCheck = this::refreshTheme;
    private String mapPageUrl;
    private String savedMapCamera;
    private boolean restoreMapTrip;
    private long restoreChooserId = -1;
    private Favorites favorites;
    private CheckBox showFavoriteRoutes;
    private List<Favorites.Entry> savedTrips = Collections.emptyList();
    private Future<?> loadingFavoriteLines;
    private int favoriteLineGeneration;
    private LinearLayout mapScreen;
    private LinearLayout floatingHeader;
    private LinearLayout floatingFooter;
    private LinearLayout routePanel;
    private LinearLayout favoriteStrip;
    private android.widget.HorizontalScrollView favoriteScroller;
    private LinearLayout panelBody;
    private int panelLevel = 1;
    private LinearLayout routeChoices;
    private ScrollView routeScroll;
    private TextView routePanelTitle;
    private Button routePanelBack;
    private TextView routePanelStatus;
    private TextView routePanelDirection;
    private TextView mapEta;
    private Sheet boardRouteSheet;
    private RouteChooser boardRouteChooser;
    private final ForecastCache forecastCache = new ForecastCache();
    private long cachedBoardAt, cachedChoicesAt;
    private ScrollView board;
    private WebView map;
    private TextView mapStatus;
    private Button citySearchButton;
    private Button clearCitySearch;
    private String citySearchRoute;
    private JSONArray citySearchStops;
    private int citySearchRequest;
    private TextView vehicleStatus;
    private Button mapRetry;
    private Button locationButton;
    private TextView stopTitle;
    private TextView routeBadge;
    private TextView stopAddress;
    private TextView updateInfo;
    private Button refreshButton;
    private Button walkButton;
    private Button alertButton;
    private boolean mapReady;
    private boolean loadingStops;
    private Stop choosingStop;
    private List<Route> choices;
    private YandexStop chooserYandex;
    private final Map<Source, Map<String, Result>> choiceForecasts = new EnumMap<>(Source.class);
    private volatile TransitNetwork network;
    private ScheduleStore schedules;
    private ConnectivityManager connectivity;
    private volatile boolean online;
    private final ExecutorService scheduleWorker = Executors.newSingleThreadExecutor();
    private final Map<Source, TextView> sourceHeadings = new EnumMap<>(Source.class);
    private long currentMinute = -1;
    private boolean resumeChooser;
    private boolean scheduledChoices;
    private boolean choiceDaySaved;
    private Map<Source, Result> savedPlans = Collections.emptyMap();
    private Result planned;
    private RouteChooser currentChooser;
    private boolean scheduledBoard;
    private Future<?> latestSchedule;
    private final ConnectivityManager.NetworkCallback connectionChanges = new ConnectivityManager.NetworkCallback() {
        @Override public void onCapabilitiesChanged(Network changed, NetworkCapabilities capabilities) {
            main.post(MainActivity.this::updateNetwork);
        }

        @Override public void onLost(Network lost) {
            main.post(MainActivity.this::updateNetwork);
        }
    };

    private boolean active;
    private boolean showBoard;
    private boolean locationRequested;
    private int selectionRequest;
    private int queryRequest;
    private volatile int vehicleGeneration;
    private boolean fitFavoritesOnLoad;
    private int pending;
    private long lastRefresh;
    private Stop stop;
    private String route;
    private JSONArray routePaths = new JSONArray();
    private RouteGeometry.Plan routeGeometry;
    private boolean approximateRoute;
    private boolean routeLineStarted;
    private boolean routeLineLoading;
    private int routeLineRequest;
    private ArrivalAlert.Target pendingAlert;
    private int pendingAlertMinutes;
    private boolean locateForWalk;
    private WalkComparison walkComparison;
    private boolean mapLocationRunning;
    private boolean walkLocationPending;
    private int locationSession;

    @Override protected void onCreate(Bundle state) {
        preferences = getSharedPreferences("tver_bus", MODE_PRIVATE);
        darkTheme = shouldUseDarkTheme(themeMode());
        colors = darkTheme ? DARK : LIGHT;
        mapPageUrl = MAP_URL + (darkTheme ? "?theme=dark" : "");
        if (darkTheme) setTheme(R.style.AppThemeDark);
        super.onCreate(state);
        schedules = ScheduleStore.open(this);
        connectivity = getSystemService(ConnectivityManager.class);
        online = hasInternet();
        Configuration window = getResources().getConfiguration();
        layoutScale = Math.max(0.85f, Math.min(1f, Math.min(window.screenWidthDp / 380f,
                window.screenHeightDp / 600f)));
        compactMapToolbar = window.screenWidthDp < 360 * Math.max(1f, window.fontScale);
        if (state != null) {
            savedMapCamera = state.getString("mapCamera");
            restoreMapTrip = state.getBoolean("mapTrip");
            restoreChooserId = state.getLong("chooserId", -1);
        }
        favorites = new Favorites(preferences);
        savedTrips = favorites.entries();
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(colors.background());
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets safe = insets.getInsets(
                        WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                view.setPadding(safe.left, safe.top, safe.right, safe.bottom);
            } else {
                view.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                        insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            }
            return insets;
        });
        buildMap();
        root.addView(mapScreen, new FrameLayout.LayoutParams(-1, -1));
        setContentView(root);
        root.requestApplyInsets();
        ArrivalAlert.Target opened = ArrivalAlert.readTarget(getIntent());
        if (opened != null) {
            openBoard(opened.stop(), opened.route(), null);
            setIntent(new Intent(this, MainActivity.class));
        }
        boolean restore = opened == null && state != null && state.getBoolean("showBoard");
        root.postOnAnimation(() -> { if (!isDestroyed()) loadStops(restore); });
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        ArrivalAlert.Target opened = ArrivalAlert.readTarget(intent);
        if (opened != null) openBoard(opened.stop(), opened.route(), null);
    }

    private void cancelGeometry() {
        geometryReads.cancel();
        if (routeLineLoading) {
            routeLineRequest++;
            routeLineStarted = routeLineLoading = false;
        }
    }

    private void syncMapActivity() {
        boolean enabled = active && !showBoard;
        if (mapReady) map.evaluateJavascript("setMapEnabled(" + enabled + ")", null);
        if (!enabled) {
            cancelGeometry();
            if (loadingFavoriteLines != null) {
                favoriteLineGeneration++;
                loadingFavoriteLines.cancel(true);
                loadingFavoriteLines = null;
            }
        }
    }

    @Override protected void onStart() {
        super.onStart();
        active = true;
        syncMapActivity();
        connectivity.registerDefaultNetworkCallback(connectionChanges);
        updateNetwork();
        refreshTheme();
        if (themeRecreating) return;
        if (resumeChooser && choosingStop != null && currentChooser != null) chooseRoute(choosingStop);
        resumeChooser = false;
        if (mapEta != null && !showBoard && !routeLineStarted) loadRouteLine(null, null);
        if (online) main.post(checkForUpdates);
        main.post(ticker);
        if (hasArrivalScreen()) refresh(null);
        if (!showBoard) {
            startMapLocation();
            loadFavoriteLines();
            refreshVehicleLayers();
        }
    }

    @Override protected void onStop() {
        active = false;
        syncMapActivity();
        resumeChooser = choosingStop != null && currentChooser != null;
        chooserReads.cancel();
        selectionRequest++;
        forecastReads.cancel();
        queryRequest++;
        if (latestSchedule != null) latestSchedule.cancel(true);
        connectivity.unregisterNetworkCallback(connectionChanges);
        suspendVehicleLayers();
        stopLocating();
        main.removeCallbacks(refreshLater);
        main.removeCallbacks(ticker);
        main.removeCallbacks(themeCheck);
        main.removeCallbacks(checkForUpdates);
        super.onStop();
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        state.putBoolean("showBoard", showBoard);
        state.putBoolean("mapTrip", mapEta != null);
        state.putLong("chooserId", !showBoard && choosingStop != null ? choosingStop.id() : -1);
        state.putString("mapCamera", savedMapCamera);
        super.onSaveInstanceState(state);
    }

    @Override protected void onDestroy() {
        scheduleWorker.shutdownNow();
        workers.shutdownNow();
        walkingWorker.shutdownNow();
        vehicleWorkers.shutdownNow();
        favoriteLineWorker.shutdownNow();
        main.removeCallbacksAndMessages(null);
        map.removeJavascriptInterface("TverBus");
        ((android.view.ViewGroup) map.getParent()).removeView(map);
        map.destroy();
        super.onDestroy();
    }

    private boolean hasInternet() {
        NetworkCapabilities caps = connectivity.getNetworkCapabilities(connectivity.getActiveNetwork());
        return caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
    }

    private void publishConnectivity() {
        if (mapReady) map.evaluateJavascript("setTransitOnline(" + online + ")", null);
        if (!stops.isEmpty()) {
            mapStatus.setText("Офлайн · схема остановок и маршрутов");
            mapStatus.setVisibility(online ? View.GONE : View.VISIBLE);
        }
    }

    private void updateNetwork() {
        if (!active || isDestroyed()) return;
        boolean connected = hasInternet();
        if (connected == online) return;
        online = connected;
        publishConnectivity();
        results.clear();
        lastRefresh = 0;
        pending = 0;
        ++queryRequest;
        ++routeLineRequest;
        routeLineStarted = false;
        routeLineLoading = false;
        favoriteLines.clear();
        restartFavoriteLayers(false);
        if (choosingStop != null && currentChooser != null) {
            chooseRoute(choosingStop);
        } else if (mapEta != null) {
            loadRouteLine(null, null);
        }
        if (hasArrivalScreen()) refresh(null);
        if (online) saveFavoriteSchedules();
    }

    private void readCurrentChoices() {
        Stop selected = choosingStop;
        int request = selectionRequest;
        workers.execute(() -> {
            Instant now = Instant.now();
            Timetable table = schedules.read(network, selected.id(), now);
            Map<Source, Map<String, Result>> saved = schedules.layers(network, selected.id(), table, now)
                    .forecasts(now);
            main.post(() -> {
                if (!isChoosing(request) || !scheduledChoices || currentChooser == null) return;
                choiceForecasts.clear();
                choiceForecasts.putAll(saved);
                choiceDaySaved = table.hasToday();
                showRouteChoices(currentChooser);
            });
        });
    }

    private void saveFavoriteSchedules() {
        Set<Long> platforms = new LinkedHashSet<>();
        for (Favorites.Entry entry : savedTrips) platforms.add(entry.stop().id());
        for (long id : platforms) cachePlatform(id);
    }

    private void cachePlatform(long id) {
        if (!online || network == null || !network.downloadStops(true).contains(id)) return;
        scheduleWorker.execute(() -> {
            LocalDate today = ScheduleStore.today();
            for (int offset : new int[]{0, 1, -1}) {
                if (!online || Thread.currentThread().isInterrupted()) return;
                if (offset == -1 && Instant.now().atZone(Timetable.TVER).getHour() >= 5) continue;
                try {
                    if (schedules.save(id, today.plusDays(offset))) {
                        main.post(() -> {
                            if (isDestroyed() || !active) return;
                            if (hasArrivalScreen() && stop.id() == id) readPlanned(stop, route, queryRequest);
                            if (scheduledChoices && choosingStop != null && choosingStop.id() == id
                                    && currentChooser != null) readCurrentChoices();
                        });
                    }
                } catch (IOException | JSONException | android.database.sqlite.SQLiteException unavailable) {
                    // Retain every previously committed service date.
                    return;
                }
            }
        });
    }

    private void loadSavedTimes(Stop selected, String number, int request) {
        if (network == null) {
            planned = Arrivals.unavailable("Загружаем справочник…");
            return;
        }
        if (online) {
            cachePlatform(selected.id());
            cacheTerminal(selected, number);
        }
        readPlanned(selected, number, request);
    }

    private void cacheTerminal(Stop selected, String number) {
        boolean atOrigin = network.routes(selected.id()).stream().anyMatch(variant ->
                Arrivals.sameName(number, variant.number()) && !variant.stops().isEmpty()
                        && variant.stops().get(0).equals(new Coordinate(selected.lat(), selected.lng())));
        if (!atOrigin) return;
        scheduleWorker.execute(() -> {
            try {
                Instant now = Instant.now();
                if (!online || schedules.hasPlan(selected.id(), number, Source.BUSTIME, now)) return;
                Result times = Bustime.terminalPlan(selected, number);
                schedules.savePlan(selected.id(), number, Source.BUSTIME, times, now);
                if (!times.times().isEmpty()) main.post(() -> {
                    if (!isDestroyed() && active && hasArrivalScreen() && stop.id() == selected.id()
                            && number.equals(route)) readPlanned(stop, route, queryRequest);
                });
            } catch (IOException | JSONException | android.database.sqlite.SQLiteException unavailable) {
                // Scheduled departures from other sources can still be displayed.
            }
        });
    }

    private void readPlanned(Stop selected, String number, int request) {
        if (latestSchedule != null) latestSchedule.cancel(false);
        latestSchedule = workers.submit(() -> {
            Instant now = Instant.now();
            Timetable table = schedules.read(network, selected.id(), now);
            Map<Source, Result> stored = schedules.layers(network, selected.id(), table, now).forRoute(number);
            Result saved = stored.getOrDefault(Source.VOLGA, Arrivals.unavailable(table.status()));
            main.post(() -> {
                if (isDestroyed() || request != queryRequest || !hasArrivalScreen()) return;
                savedPlans = stored;
                planned = saved;
                render();
            });
        });
    }

    private void showOfflineData() {
        TransitNetwork catalog = network;
        if (catalog == null) {
            Toast.makeText(this, "Подождите загрузки остановок", Toast.LENGTH_SHORT).show();
            return;
        }
        Sheet sheet = sheet("Расписание офлайн", "Тверь · остановок с рейсами — " + catalog.downloadStops(false).size());
        TextView progress = text("Проверяем расписание…", 15, colors.ink(), true);
        add(sheet.body(), progress, 2);
        add(sheet.body(), text("По умолчанию загружаются только остановки Твери. "
                + "Чтобы сохранить расписание до Бурашево и других конечных за городом, включите пригород. "
                + "Расписание хранится без ограничения срока. Для каждого дня недели используется свой график. В праздники возможны изменения. "
                + "Яндекс и Bustime используют свои сохранённые рейсы, а при их отсутствии — план Волги. Загрузка идёт в фоне, её можно продолжить после обрыва.",
                14, colors.muted(), false), 8);
        CheckBox region = new CheckBox(this);
        region.setText("Включить пригородные остановки");
        region.setTextColor(colors.ink());
        add(sheet.body(), region, 6);
        CheckBox wifi = new CheckBox(this);
        wifi.setText("Только через безлимитную сеть");
        wifi.setTextColor(colors.ink());
        wifi.setChecked(true);
        add(sheet.body(), wifi, 6);
        Button city = button("Скачать расписание", HERO, WHITE);
        Button pause = button("Приостановить загрузку");
        addSheetAction(sheet, city);
        addSheetAction(sheet, pause);
        int[] revision = {0};
        Runnable counts = new Runnable() {
            @Override public void run() {
                if (!sheet.dialog().isShowing() || isDestroyed()) return;
                android.app.job.JobInfo job = ScheduleDownload.pending(MainActivity.this);
                boolean running = job != null;
                if (running) region.setChecked(ScheduleDownload.includesSuburbs(job));
                region.setEnabled(!running);
                Set<Long> scope = catalog.downloadStops(region.isChecked());
                int generation = ++revision[0];
                city.setVisibility(running ? View.GONE : View.VISIBLE);
                wifi.setVisibility(running ? View.GONE : View.VISIBLE);
                pause.setVisibility(running ? View.VISIBLE : View.GONE);
                workers.execute(() -> {
                    StringBuilder report = new StringBuilder();
                    boolean[] complete = {false};
                    try {
                        Set<Long> saved = schedules.savedStops(running ? job.getExtras().getLong("since", 1) : 0);
                        saved.retainAll(scope);
                        complete[0] = saved.containsAll(scope);
                        report.append(running ? "Загружено" : "Сохранено").append(" · ").append(saved.size())
                                .append(" из ").append(scope.size()).append(" остановок");
                    } catch (android.database.sqlite.SQLiteException unavailable) {
                        report.setLength(0);
                        report.append("Не удалось прочитать расписание");
                    }
                    main.post(() -> {
                        if (isDestroyed() || !sheet.dialog().isShowing() || generation != revision[0]) return;
                        progress.setText(report.toString());
                        city.setText(complete[0] ? "Обновить расписание" : "Скачать расписание");
                        main.postDelayed(this, 3_000);
                    });
                });
            }
        };
        region.setOnClickListener(view -> {
            main.removeCallbacks(counts);
            counts.run();
        });
        View.OnClickListener start = view -> {
            if (!ScheduleDownload.start(this, wifi.isChecked(), region.isChecked())) {
                Toast.makeText(this, "Не удалось запланировать загрузку", Toast.LENGTH_LONG).show();
            }
            main.removeCallbacks(counts);
            main.post(counts);
        };
        city.setOnClickListener(start);
        pause.setOnClickListener(view -> {
            ScheduleDownload.cancel(this);
            main.removeCallbacks(counts);
            main.post(counts);
        });
        sheet.dialog().setOnDismissListener(dialog -> {
            main.removeCallbacks(counts);
            if (!isDestroyed() && active && hasArrivalScreen()) refresh(null);
        });
        showSheet(sheet);
        counts.run();
    }

    private void buildMap() {
        mapScreen = column();
        floatingFooter = column();
        LinearLayout heading = column();
        floatingHeader = heading;
        heading.setPadding(dp(6), dp(5), dp(6), dp(5));
        heading.setBackground(shape(colors.card() & 0xF5FFFFFF, 23));
        heading.setElevation(dp(5));
        LinearLayout titleBar = row();
        add(heading, titleBar, 0);
        Button layers = button("Меню");
        citySearchButton = button(searchLabel(), colors.card(), colors.muted());
        setButtonIcon(citySearchButton, R.drawable.ic_map_search, colors.accent());
        citySearchButton.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        citySearchButton.setSingleLine(true);
        citySearchButton.setEllipsize(android.text.TextUtils.TruncateAt.END);
        citySearchButton.setEnabled(false);
        citySearchButton.setOnClickListener(view -> searchCityRoute());
        titleBar.addView(citySearchButton, new LinearLayout.LayoutParams(0, touchSize(), 1));
        showFavoriteRoutes = new CheckBox(this);
        showFavoriteRoutes.setText("");
        showFavoriteRoutes.setContentDescription("Отображать избранные маршруты");
        showFavoriteRoutes.setTooltipText("Отображать избранные маршруты");
        showFavoriteRoutes.setTextColor(colors.ink());
        showFavoriteRoutes.setTextSize(textSize(12));
        showFavoriteRoutes.setButtonTintList(ColorStateList.valueOf(colors.accent()));
        showFavoriteRoutes.setMinHeight(touchSize());
        showFavoriteRoutes.setPadding(0, 0, 0, 0);
        showFavoriteRoutes.setMinimumWidth(0);
        showFavoriteRoutes.setMinWidth(0);
        showFavoriteRoutes.setBackground(null);
        showFavoriteRoutes.setGravity(Gravity.CENTER_VERTICAL);
        showFavoriteRoutes.setChecked(preferences.getBoolean("map_favorite_routes", false));
        FrameLayout toggleSlot = new FrameLayout(this);
        toggleSlot.addView(showFavoriteRoutes, new FrameLayout.LayoutParams(-2, -1, Gravity.CENTER));
        toggleSlot.setOnClickListener(view -> showFavoriteRoutes.performClick());
        toggleSlot.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        titleBar.addView(toggleSlot, new LinearLayout.LayoutParams(touchSize(), touchSize()));
        showFavoriteRoutes.setOnCheckedChangeListener((view, checked) -> {
            preferences.edit().putBoolean("map_favorite_routes", checked).apply();
            restartFavoriteLayers(true);
            if (checked) {
                enableDefaultFavoriteSource();
                if (savedTrips.isEmpty()) {
                    Toast.makeText(this, "В избранном пока нет маршрутов", Toast.LENGTH_SHORT).show();
                }
            }
        });
        titleBar.addView(favoritesButton(), new LinearLayout.LayoutParams(touchSize(), touchSize()));
        Button theme = button(themeButtonLabel());
        theme.setOnClickListener(view -> chooseTheme(theme));
        LinearLayout vehicleControls = column();
        add(vehicleControls, text("Автобусы на карте", 15, colors.ink(), true), 0);
        addVehicleControls(vehicleControls);
        CheckBox approaching = new CheckBox(this);
        approaching.setText("Выделять автобусы к остановке");
        approaching.setTextColor(colors.ink());
        approaching.setTextSize(textSize(14));
        approaching.setMinHeight(touchSize());
        approaching.setButtonTintList(ColorStateList.valueOf(colors.accent()));
        approaching.setChecked(preferences.getBoolean("approaching_buses", true));
        add(vehicleControls, approaching, 0);
        approaching.setOnCheckedChangeListener((view, checked) -> {
            preferences.edit().putBoolean("approaching_buses", checked).apply();
            if (mapReady) map.evaluateJavascript("setApproaching(" + checked + ")", null);
        });
        microReleaseButton = button("Микро-релизы");
        microReleaseButton.setOnClickListener(view -> {
            if (microRelease == null) checkMicroRelease(true);
            else downloadRelease(microRelease);
        });
        add(vehicleControls, text("Приложение", 15, colors.ink(), true), 12);
        Button offlineData = button("Расписание офлайн");
        offlineData.setOnClickListener(view -> showOfflineData());
        addSettingsRow(vehicleControls, theme, R.drawable.ic_theme_sun);
        addSettingsRow(vehicleControls, offlineData, R.drawable.ic_offline_schedule);
        addSettingsRow(vehicleControls, microReleaseButton, R.drawable.ic_refresh_board);
        layers.setContentDescription("Открыть настройки");
        layers.setOnClickListener(view -> {
            Sheet settings = sheet("Настройки", "");
            TextView version = text("TverBus", 13, colors.muted(), false);
            try {
                version.setText("TverBus · версия " + installedVersion());
            } catch (PackageManager.NameNotFoundException ignored) {}
            version.setGravity(Gravity.CENTER);
            version.setMinHeight(dp(44));
            version.setOnClickListener(new View.OnClickListener() {
                int taps;
                long last;
                @Override public void onClick(View v) {
                    long now = SystemClock.elapsedRealtime();
                    if (now - last > 1000) taps = 0;
                    last = now;
                    if (++taps == 5) {
                        settings.dialog().dismiss();
                        showDiagnostics();
                    }
                }
            });
            add(settings.body(), vehicleControls, 0);
            add(settings.body(), version, 6);
            settings.dialog().setOnDismissListener(dialog -> settings.body().removeView(vehicleControls));
            showSheet(settings);
            checkMicroRelease(false);
        });
        mapStatus = text("Загружаем остановки…", 13, colors.muted(), false);
        add(heading, mapStatus, 3);
        clearCitySearch = button("");
        clearCitySearch.setVisibility(View.GONE);
        clearCitySearch.setOnClickListener(view -> {
            citySearchRequest++;
            citySearchRoute = null;
            citySearchStops = null;
            setCitySearchBusy(false);
            clearCitySearch.setVisibility(View.GONE);
            publishCitySearch(false);
        });
        add(heading, clearCitySearch, 3);
        mapRetry = button("Повторить загрузку");
        mapRetry.setVisibility(View.GONE);
        mapRetry.setOnClickListener(view -> loadStops(false));
        add(heading, mapRetry, 5);
        locationButton = iconButton(R.drawable.ic_my_location, "Моё местоположение", colors.card(), colors.accent());
        locationButton.setTooltipText("Моё местоположение");
        locationButton.setElevation(dp(3));
        locationButton.setOnClickListener(view -> locateOnMap());

        FrameLayout mapFrame = new FrameLayout(this);
        mapFrame.setBackground(shape(colors.pale(), 26));
        mapFrame.setClipToOutline(false);
        map = new WebView(this);
        map.setBackgroundColor(colors.pale());
        map.setContentDescription("Карта остановок Твери");
        WebSettings settings = map.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setGeolocationEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setUserAgentString("TverBus-Android/0.2 ru.tverbus.arrivals");
        map.addJavascriptInterface(new MapActions(), "TverBus");
        map.setWebChromeClient(new WebChromeClient() {
            @Override public void onGeolocationPermissionsShowPrompt(String origin,
                                                                      GeolocationPermissions.Callback callback) {
                String mapOrigin = "https://" + ASSET_HOST;
                boolean allow = (mapOrigin.equals(origin) || (mapOrigin + "/").equals(origin))
                        && hasLocationPermission();
                callback.invoke(origin, allow, false);
            }
        });
        map.setWebViewClient(new WebViewClient() {
            @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                String path = uri.getPath();
                if (!"https".equals(uri.getScheme()) || !ASSET_HOST.equals(uri.getHost())
                        || path == null || !path.matches("/assets/[A-Za-z0-9./_-]+") || path.contains("..")) {
                    return null;
                }
                String mime = path.endsWith(".js") ? "text/javascript" : path.endsWith(".css") ? "text/css"
                        : path.endsWith(".png") ? "image/png" : "text/html";
                try {
                    return new WebResourceResponse(mime, "image/png".equals(mime) ? null : "UTF-8",
                            getAssets().open(path.substring("/assets/".length())));
                } catch (IOException missing) {
                    return null;
                }
            }

            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                String destination = request.getUrl().toString();
                if (request.isForMainFrame() && (OSM_CREDIT.equals(destination) || WalkingTime.REPORT_MAP.equals(destination))) {
                    external(request.getUrl());
                }
                return true;
            }

            @Override public void onPageFinished(WebView view, String url) {
                if (mapPageUrl.equals(url)) {
                    mapReady = true;
                    syncMapActivity();
                    updateMapInsets();
                    publishConnectivity();
                    map.evaluateJavascript("setApproaching(" + approaching.isChecked() + ")", null);
                    if (savedMapCamera != null) {
                        map.evaluateJavascript("restoreMapCamera(" + savedMapCamera + ")", null);
                        savedMapCamera = null;
                    }
                    publishStops();
                    startMapLocation();
                    publishCitySearch(citySearchStops != null);
                    if (stops.isEmpty()) publishRouteLine();
                    loadFavoriteLines();
                    refreshVehicleLayers();
                }
            }
        });
        mapFrame.addView(map, new FrameLayout.LayoutParams(-1, -1));
        FrameLayout.LayoutParams locationParams = new FrameLayout.LayoutParams(touchSize(), touchSize(),
                Gravity.BOTTOM | Gravity.END);
        locationParams.setMargins(0, 0, dp(10), dp(23));
        mapFrame.addView(locationButton, locationParams);
        mapScreen.addView(mapFrame, new LinearLayout.LayoutParams(-1, 0, 1f));
        favoriteScroller = new android.widget.HorizontalScrollView(this);
        favoriteScroller.setHorizontalScrollBarEnabled(false);
        favoriteStrip = row();
        favoriteScroller.addView(favoriteStrip);
        add(floatingFooter, favoriteScroller, 0);
        updateFavoriteStrip();
        buildRoutePanel();
        LinearLayout navigation = row();
        Button overview = button("Карта", colors.card(), colors.accent());
        overview.setOnClickListener(view -> {
            closeRoutePanel();
            if (mapReady) map.evaluateJavascript("map.setView([56.86,35.91],14)", null);
        });
        Button saved = button("Избранное");
        saved.setOnClickListener(view -> showFavorites());
        for (Button item : new Button[]{overview, saved, layers}) {
            item.setSingleLine(true);
            item.setPadding(dp(3), 0, dp(3), 0);
            item.setTextSize(textSize(13));
            LinearLayout.LayoutParams slot = new LinearLayout.LayoutParams(0, touchSize(), item == saved ? 1.35f : 1f);
            slot.setMarginStart(dp(2));
            slot.setMarginEnd(dp(2));
            navigation.addView(item, slot);
        }
        navigation.setBackground(shape(colors.card() & 0xF5FFFFFF, 28));
        navigation.setPadding(dp(5), dp(5), dp(5), dp(5));
        navigation.setElevation(dp(4));
        add(floatingFooter, navigation, 5);
        for (LinearLayout overlay : new LinearLayout[]{floatingHeader, floatingFooter}) {
            FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(-1, -2,
                    overlay == floatingHeader ? Gravity.TOP : Gravity.BOTTOM);
            params.setMargins(dp(10), dp(9), dp(10), dp(9));
            mapFrame.addView(overlay, params);
            overlay.addOnLayoutChangeListener((v, l, t, right, bottom, ol, ot, or, ob) -> {
                if (bottom - t != ob - ot) updateMapInsets();
            });
        }
        map.loadUrl(mapPageUrl);
    }

    private void updateMapInsets() {
        int bottom = floatingFooter.getVisibility() == View.VISIBLE ? floatingFooter.getHeight() + dp(9) : 0;
        FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) locationButton.getLayoutParams();
        if (params.bottomMargin != bottom + dp(24)) {
            params.bottomMargin = bottom + dp(24);
            locationButton.setLayoutParams(params);
        }
        if (!mapReady) return;
        float density = getResources().getDisplayMetrics().density;
        map.evaluateJavascript("window.setMapInsets?.(" + (floatingHeader.getHeight() + dp(9)) / density
                + "," + bottom / density + ")", null);
    }

    private String searchLabel() {
        return compactMapToolbar ? "Автобус, остановка" : "Автобус или остановка";
    }

    private void updateFavoriteStrip() {
        favoriteStrip.removeAllViews();
        for (Favorites.Entry entry : savedTrips) {
            Button chip = button("№ " + entry.route() + "  ·  " + entry.label(), colors.card(), colors.accent());
            chip.setSingleLine(true);
            chip.setMaxWidth(dp(190));
            chip.setEllipsize(android.text.TextUtils.TruncateAt.END);
            chip.setTextSize(textSize(13));
            chip.setOnClickListener(view -> {
                view.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY);
                openBoard(stops.getOrDefault(entry.stop().id(), entry.stop()), entry.route(), null);
            });
            LinearLayout.LayoutParams slot = new LinearLayout.LayoutParams(-2, touchSize());
            slot.setMarginEnd(dp(6));
            favoriteStrip.addView(chip, slot);
        }
        favoriteScroller.setVisibility(savedTrips.isEmpty() || (routePanel != null && routePanel.isShown())
                ? View.GONE : View.VISIBLE);
    }

    private void setPanelLevel(int level) {
        panelLevel = Math.max(0, Math.min(2, level));
        panelBody.setVisibility(panelLevel == 0 ? View.GONE : View.VISIBLE);
        routeScroll.requestLayout();
    }

    private void buildRoutePanel() {
        routePanel = new LinearLayout(this) {
            private float startX;
            private float startY;
            private boolean canOpenBoard;
            private boolean dragHeader;

            @Override public boolean dispatchTouchEvent(MotionEvent event) {
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN -> {
                        dragHeader = event.getY() <= touchSize() + dp(26);
                        canOpenBoard = mapEta != null && !showBoard;
                        startX = event.getRawX();
                        startY = event.getRawY();
                    }
                    case MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> dragHeader = canOpenBoard = false;
                    case MotionEvent.ACTION_UP -> {
                        float up = startY - event.getRawY();
                        float sideways = Math.abs(event.getRawX() - startX);
                        if (dragHeader && Math.abs(up) >= dp(28) && Math.abs(up) > sideways * 1.4f
                                && (up < 0 || panelLevel == 0 || mapEta == null)) {
                            MotionEvent cancel = MotionEvent.obtain(event);
                            cancel.setAction(MotionEvent.ACTION_CANCEL);
                            super.dispatchTouchEvent(cancel);
                            cancel.recycle();
                            performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY);
                            if (up < 0 && panelLevel == 0) closeRoutePanel();
                            else setPanelLevel(panelLevel + (up > 0 ? 1 : -1));
                            return true;
                        }
                        if (canOpenBoard && mapEta != null && !showBoard && stop != null
                                && up >= dp(36) && up > sideways * 1.4f) {
                            MotionEvent cancel = MotionEvent.obtain(event);
                            cancel.setAction(MotionEvent.ACTION_CANCEL);
                            super.dispatchTouchEvent(cancel);
                            cancel.recycle();
                            canOpenBoard = false;
                            openBoard(stop, route, null);
                            return true;
                        }
                    }
                    default -> { }
                }
                return super.dispatchTouchEvent(event);
            }

            @Override public boolean onTouchEvent(MotionEvent event) {
                return true;
            }
        };
        routePanel.setOrientation(LinearLayout.VERTICAL);
        routePanel.setBackground(outlined(colors.card(), 24));
        routePanel.setPadding(dp(12), dp(5), dp(12), dp(8));
        if (Build.VERSION.SDK_INT >= 28) routePanel.setAccessibilityPaneTitle("Маршруты остановки");
        View grip = new View(this);
        grip.setBackground(shape(colors.muted(), 3));
        LinearLayout.LayoutParams gripSize = new LinearLayout.LayoutParams(dp(38), dp(4));
        gripSize.gravity = Gravity.CENTER_HORIZONTAL;
        gripSize.bottomMargin = dp(5);
        routePanel.addView(grip, gripSize);
        LinearLayout header = row();
        header.setOnClickListener(view -> setPanelLevel(panelLevel == 0 ? 1 : 0));
        routePanelBack = iconButton(R.drawable.ic_arrow_back, "Назад к автобусам на остановке",
                colors.pale(), colors.accent());
        routePanelBack.setVisibility(View.GONE);
        routePanelBack.setOnClickListener(view -> chooseRoute(stop));
        LinearLayout.LayoutParams backParams = new LinearLayout.LayoutParams(touchSize(), touchSize());
        backParams.setMarginEnd(dp(8));
        header.addView(routePanelBack, backParams);
        routePanelTitle = text("", 19, colors.ink(), true);
        routePanelTitle.setMaxLines(2);
        markHeading(routePanelTitle);
        header.addView(routePanelTitle, new LinearLayout.LayoutParams(0, -2, 1));
        Button close = iconButton(R.drawable.ic_close_panel, "Закрыть панель маршрута", colors.pale(), colors.accent());
        close.setOnClickListener(view -> closeRoutePanel());
        header.addView(close, new LinearLayout.LayoutParams(touchSize(), touchSize()));
        add(routePanel, header, 0);
        panelBody = column();
        add(routePanel, panelBody, 0);
        routePanelDirection = text("", 13, colors.muted(), false);
        routePanelDirection.setVisibility(View.GONE);
        add(panelBody, routePanelDirection, 0);
        routePanelStatus = text("", 12, colors.muted(), false);
        add(panelBody, routePanelStatus, 0);
        routeScroll = cappedScroll(0.26f);
        routeChoices = column();
        routeScroll.addView(routeChoices, new ScrollView.LayoutParams(-1, -2));
        add(panelBody, routeScroll, 3);
        routePanel.setVisibility(View.GONE);
        LinearLayout.LayoutParams panelParams = new LinearLayout.LayoutParams(-1, -2);
        panelParams.setMargins(dp(6), dp(4), dp(6), dp(5));
        mapScreen.addView(routePanel, panelParams);
        map.addOnLayoutChangeListener((view, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
            if (mapReady && bottom - top != oldBottom - oldTop) map.evaluateJavascript("resizeMap()", null);
        });
    }

    private void addSettingsRow(LinearLayout group, Button action, int icon) {
        setButtonIcon(action, icon, colors.accent());
        action.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        action.setCompoundDrawablePadding(dp(12));
        action.setTextColor(colors.ink());
        action.setBackground(new RippleDrawable(ColorStateList.valueOf(0x260A624A),
                shape(colors.card(), 12), null));
        add(group, action, 3);
    }

    private void addVehicleControls(LinearLayout heading) {
        LinearLayout toggles = row();
        toggles.setPadding(dp(3), dp(3), dp(3), dp(3));
        toggles.setBackground(outlined(colors.card(), 18));
        add(heading, toggles, 9);
        for (Source source : Source.values()) {
            CheckBox toggle = new CheckBox(this);
            toggle.setText(source == Source.YANDEX ? "Яндекс" : source.label);
            toggle.setTextColor(colors.ink());
            toggle.setTextSize(textSize(13));
            toggle.setGravity(Gravity.CENTER_VERTICAL);
            toggle.setMinimumHeight(dp(46));
            int color = sourceColor(source);
            toggle.setButtonTintList(ColorStateList.valueOf(color));
            toggle.setChecked(preferences.getBoolean("map_vehicles_" + source.name(), false));
            styleSourceToggle(toggle, source);
            toggle.setContentDescription("Автобусы: " + source.label);
            vehicleSwitches.put(source, toggle);
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, -2, 1);
            params.setMargins(dp(1), 0, dp(1), 0);
            toggles.addView(toggle, params);
            toggle.setOnCheckedChangeListener((view, checked) -> {
                styleSourceToggle(toggle, source);
                fitFavoritesOnLoad = false;
                preferences.edit().putBoolean("map_vehicles_" + source.name(), checked).apply();
                if (!checked) {
                    vehiclePositions.remove(source);
                    vehicleFailed.remove(source);
                    vehicleLastRequest.remove(source);
                    publishVehicles(source);
                }
                refreshVehicleLayers();
            });
        }
        vehicleStatus = text("", 13, colors.muted(), false);
        vehicleStatus.setVisibility(View.GONE);
        add(heading, vehicleStatus, 5);
    }

    private int sourceColor(Source source) {
        return switch (source) {
            case YANDEX -> darkTheme ? 0xFFFF919A : 0xFFBE303C;
            case VOLGA -> darkTheme ? 0xFF9AC6FF : 0xFF1D5DBA;
            case BUSTIME -> darkTheme ? 0xFF85DFAB : 0xFF117746;
        };
    }

    private void styleSourceToggle(CheckBox toggle, Source source) {
        toggle.setTextColor(toggle.isChecked() && !darkTheme ? sourceColor(source) : colors.ink());
        int fill = toggle.isChecked() ? switch (source) {
            case YANDEX -> darkTheme ? 0xFF482A2E : 0xFFFCEEF0;
            case VOLGA -> darkTheme ? 0xFF23374C : 0xFFEDF2FB;
            case BUSTIME -> colors.pale();
        } : colors.card();
        toggle.setBackground(new RippleDrawable(ColorStateList.valueOf(0x170A624A), shape(fill, 13), null));
    }

    private void refreshVehicleLayers() {
        main.removeCallbacks(refreshVehiclesLater);
        renderVehicleStatus();
        if (!online || !active || showBoard || !mapReady
                || vehicleSwitches.values().stream().noneMatch(CheckBox::isChecked)) return;

        Map<String, List<Stop>> targets = favoriteRouteGroups();
        boolean includeFavorites = !targets.isEmpty();
        if (stop != null && route != null) addVehicleTarget(targets, route, stop);
        if (targets.isEmpty()) return;
        int generation = vehicleGeneration;
        long now = SystemClock.elapsedRealtime();
        long refreshDelay = VEHICLE_REFRESH_MS;
        for (Map.Entry<Source, CheckBox> layer : vehicleSwitches.entrySet()) {
            Source source = layer.getKey();
            if (!layer.getValue().isChecked()) continue;
            Long last = vehicleLastRequest.get(source);
            long untilDue = last == null ? 0 : VEHICLE_REFRESH_MS - (now - last);
            if (untilDue > 0) {
                refreshDelay = Math.min(refreshDelay, untilDue);
                continue;
            }
            if (!vehiclePending.add(source)) continue;
            vehicleLastRequest.put(source, now);
            vehicleReads.removeIf(Future::isDone);
            vehicleReads.add(vehicleWorkers.submit(() -> {
                if (generation != vehicleGeneration) return;
                Map<String, List<LiveVehicles.Position>> positions;
                try {
                    positions = switch (source) {
                        case YANDEX -> yandexVehicles(targets, includeFavorites);
                        case VOLGA -> LiveVehicles.volga(targets.keySet());
                        case BUSTIME -> bustimeVehicles(targets, generation);
                    };
                } catch (IOException | JSONException unavailable) {
                    positions = null;
                }
                Map<String, List<LiveVehicles.Position>> received = positions;
                main.post(() -> {
                    if (isDestroyed() || vehicleGeneration != generation) return;
                    vehiclePending.remove(source);
                    if (!vehicleSwitches.get(source).isChecked()) return;
                    if (received == null) {
                        vehicleFailed.add(source);
                        vehiclePositions.remove(source);
                    } else {
                        vehicleFailed.remove(source);
                        Map<String, List<LiveVehicles.Position>> previous = vehiclePositions.get(source);
                        if (source == Source.BUSTIME && last != null && previous != null) {
                            received.replaceAll((number, points) ->
                                    LiveVehicles.bustimeBearings(previous.get(number), points, now - last));
                        }
                        vehiclePositions.put(source, received);
                    }
                    publishVehicles(source);
                    renderVehicleStatus();
                });
            }));
        }
        renderVehicleStatus();
        main.postDelayed(refreshVehiclesLater, refreshDelay);
    }

    private Map<String, List<Stop>> favoriteRouteGroups() {
        Map<String, List<Stop>> groups = new LinkedHashMap<>();
        if (showFavoriteRoutes.isChecked()) {
            for (Favorites.Entry trip : savedTrips) addVehicleTarget(groups, trip.route(), trip.stop());
        }
        return groups;
    }

    private static void addVehicleTarget(Map<String, List<Stop>> targets, String number, Stop platform) {
        for (Map.Entry<String, List<Stop>> target : targets.entrySet()) {
            if (!Arrivals.sameName(target.getKey(), number)) continue;
            if (target.getValue().stream().noneMatch(saved -> saved.id() == platform.id())) {
                target.getValue().add(platform);
            }
            return;
        }
        List<Stop> platforms = new ArrayList<>();
        platforms.add(platform);
        targets.put(number, platforms);
    }

    private static Map<String, List<LiveVehicles.Position>> yandexVehicles(Map<String, List<Stop>> targets,
            boolean includeFavorites)
            throws IOException, JSONException {
        List<Stop> platforms = new ArrayList<>();
        for (List<Stop> group : targets.values()) platforms.addAll(group);
        Stop first = platforms.get(0);
        if (!includeFavorites) {
            return LiveVehicles.yandex(first.lat(), first.lng(), 13, targets.keySet());
        }
        double south = first.lat();
        double north = south;
        double west = first.lng();
        double east = west;
        for (Stop platform : platforms) {
            south = Math.min(south, platform.lat());
            north = Math.max(north, platform.lat());
            west = Math.min(west, platform.lng());
            east = Math.max(east, platform.lng());
        }
        double lat = (south + north) / 2;
        double lng = (west + east) / 2;
        try {
            Map<String, List<LiveVehicles.Position>> city = LiveVehicles.yandex(lat, lng, 12, targets.keySet());
            if (city.values().stream().anyMatch(points -> !points.isEmpty())) return city;
        } catch (IOException | JSONException ignored) {
            // Retry with the usual map zoom if the wide view is unavailable.
        }
        return LiveVehicles.yandex(lat, lng, 13, targets.keySet());
    }

    private record BustimeTarget(Stop platform, Set<String> numbers) {}

    private Map<String, List<LiveVehicles.Position>> bustimeVehicles(Map<String, List<Stop>> targets, int generation)
            throws IOException {
        Map<Long, BustimeTarget> byStop = new LinkedHashMap<>();
        for (Map.Entry<String, List<Stop>> target : targets.entrySet()) {
            for (Stop platform : target.getValue()) {
                byStop.computeIfAbsent(platform.id(), ignored -> new BustimeTarget(platform, new LinkedHashSet<>()))
                        .numbers().add(target.getKey());
            }
        }
        Map<String, List<LiveVehicles.Position>> positions = LiveVehicles.emptyRoutes(targets.keySet());
        boolean received = false;
        for (BustimeTarget target : byStop.values()) {
            if (generation != vehicleGeneration || Thread.currentThread().isInterrupted()) return positions;
            try {
                Map<String, List<LiveVehicles.Position>> page = bustime.vehicles(target.platform(), target.numbers());
                page.forEach((number, points) -> LiveVehicles.mergeBustime(positions.get(number), points));
                received = true;
            } catch (IOException | JSONException ignored) {
                // A missing stop page must not hide the other favorite routes.
            }
        }
        if (!received) throw new IOException("Bustime stop pages unavailable");
        return positions;
    }

    private void suspendVehicleLayers() {
        main.removeCallbacks(refreshVehiclesLater);
        vehicleGeneration++;
        for (Future<?> task : vehicleReads) task.cancel(true);
        vehicleReads.clear();
        vehiclePending.clear();
        vehicleLastRequest.clear();
        vehiclePositions.clear();
        vehicleFailed.clear();
        fitFavoritesOnLoad = false;
        for (Source source : vehicleSwitches.keySet()) publishVehicles(source);
    }

    private void publishVehicles(Source source) {
        if (!mapReady) return;
        JSONArray routes = new JSONArray();
        Map<String, List<LiveVehicles.Position>> positions = vehiclePositions.get(source);
        if (positions != null) {
            for (Map.Entry<String, List<LiveVehicles.Position>> entry : positions.entrySet()) {
                JSONArray coordinates = new JSONArray();
                for (LiveVehicles.Position point : entry.getValue()) {
                    try {
                        JSONArray marker = new JSONArray().put(point.lat()).put(point.lng())
                                .put(point.bearing() == null ? JSONObject.NULL : point.bearing())
                                .put(point.id()).put(point.variant()).put(point.fixTime()).put(point.routeDirection());
                        coordinates.put(marker);
                    } catch (JSONException malformed) {
                        // Skip an individual unusable point.
                    }
                }
                routes.put(new JSONArray().put(entry.getKey()).put(coordinates));
            }
        }
        map.evaluateJavascript("setVehicles(" + JSONObject.quote(source.name()) + "," + routes + ")", null);
    }

    private void renderVehicleStatus() {
        if (vehicleStatus == null) return;
        if (!online) {
            boolean selected = vehicleSwitches.values().stream().anyMatch(CheckBox::isChecked);
            vehicleStatus.setText("Офлайн · время по плану, позиции автобусов недоступны");
            vehicleStatus.setVisibility(selected ? View.VISIBLE : View.GONE);
            return;
        }
        boolean any = vehicleSwitches.values().stream().anyMatch(CheckBox::isChecked);
        boolean favoritesShown = showFavoriteRoutes.isChecked();
        Map<String, List<Stop>> groups = favoriteRouteGroups();
        vehicleStatus.setVisibility(any || favoritesShown ? View.VISIBLE : View.GONE);
        if (favoritesShown && groups.isEmpty()) {
            vehicleStatus.setText("В избранном пока нет маршрутов");
            return;
        }
        if (!favoritesShown && (stop == null || route == null)) {
            vehicleStatus.setText("Выберите остановку и маршрут, чтобы увидеть автобусы.");
            return;
        }
        StringBuilder status = favoritesShown ? new StringBuilder("Избранные маршруты: ").append(groups.size())
                : new StringBuilder("Маршрут № ").append(route);
        for (Map.Entry<Source, CheckBox> layer : vehicleSwitches.entrySet()) {
            if (!layer.getValue().isChecked()) continue;
            Source source = layer.getKey();
            Map<String, List<LiveVehicles.Position>> positions = vehiclePositions.get(source);
            status.append(" · ").append(source == Source.YANDEX ? "Яндекс" : source.label).append(": ");
            if (positions != null) {
                int count = positions.values().stream().mapToInt(List::size).sum();
                status.append(count == 0 ? "нет GPS" : Integer.toString(count));
            }
            else if (vehicleFailed.contains(source)) status.append("недоступен");
            else status.append("…");
        }
        vehicleStatus.setText(status);
    }

    private void buildBoard() {
        board = new ScrollView(this) {
            private float startX;
            private float startY;
            private boolean canGoBack;

            @Override public boolean dispatchTouchEvent(MotionEvent event) {
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN -> {
                        canGoBack = getScrollY() == 0;
                        startX = event.getX();
                        startY = event.getY();
                    }
                    case MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> canGoBack = false;
                    case MotionEvent.ACTION_UP -> {
                        float dy = event.getY() - startY;
                        float dx = Math.abs(event.getX() - startX);
                        if (canGoBack && showBoard && dy >= dp(72) && dy > dx * 1.4f && getScrollY() == 0) {
                            MotionEvent cancel = MotionEvent.obtain(event);
                            cancel.setAction(MotionEvent.ACTION_CANCEL);
                            super.dispatchTouchEvent(cancel);
                            cancel.recycle();
                            canGoBack = false;
                            openMap();
                            return true;
                        }
                    }
                    default -> { }
                }
                return super.dispatchTouchEvent(event);
            }
        };
        board.setFillViewport(true);
        board.setBackgroundColor(colors.background());
        LinearLayout content = column();
        content.setPadding(dp(16), dp(5), dp(16), dp(16));
        board.addView(content, new ScrollView.LayoutParams(-1, -2));
        board.setVerticalScrollBarEnabled(false);

        LinearLayout toolbar = row();
        add(content, toolbar, 0);
        Button back = button("Карта");
        setButtonIcon(back, R.drawable.ic_list_chevron, colors.accent());
        back.setContentDescription("Свернуть табло и вернуться на карту");
        back.setOnClickListener(view -> openMap());
        toolbar.addView(back, new LinearLayout.LayoutParams(-2, -2));
        updateInfo = text("", 13, colors.muted(), false);
        updateInfo.setGravity(Gravity.END);
        LinearLayout.LayoutParams updateParams = new LinearLayout.LayoutParams(0, -2, 1);
        updateParams.setMargins(dp(8), 0, dp(8), 0);
        toolbar.addView(updateInfo, updateParams);
        LinearLayout.LayoutParams savedParams = new LinearLayout.LayoutParams(touchSize(), touchSize());
        savedParams.setMarginEnd(dp(6));
        toolbar.addView(favoritesButton(), savedParams);
        refreshButton = iconButton(R.drawable.ic_refresh_board, "Обновить прогнозы",
                colors.pale(), colors.accent());
        refreshButton.setOnClickListener(view -> refresh(null));
        toolbar.addView(refreshButton, new LinearLayout.LayoutParams(touchSize(), touchSize()));

        LinearLayout tripHeader = row();
        add(content, tripHeader, 10);
        LinearLayout stopLabels = column();
        tripHeader.addView(stopLabels, new LinearLayout.LayoutParams(0, -2, 1));
        stopTitle = text("", 22, colors.ink(), true);
        markHeading(stopTitle);
        add(stopLabels, stopTitle, 0);
        stopAddress = text("", 13, colors.muted(), false);
        add(stopLabels, stopAddress, 2);
        Button choose = button("");
        choose.setOnClickListener(view -> chooseRoute(stop));
        setButtonIcon(choose, R.drawable.ic_list_chevron, colors.accent(), true);
        routeBadge = choose;
        LinearLayout.LayoutParams chooseParams = new LinearLayout.LayoutParams(-2, -2);
        chooseParams.setMarginStart(dp(8));
        tripHeader.addView(choose, chooseParams);

        LinearLayout tools = row();
        add(content, tools, 8);
        walkButton = button("Успею?");
        walkButton.setOnClickListener(view -> locate(true));
        tools.addView(walkButton, new LinearLayout.LayoutParams(0, -2, 1));
        alertButton = button("Напомнить", HERO, WHITE);
        setButtonIcon(alertButton, R.drawable.ic_arrival_bell, WHITE);
        alertButton.setOnClickListener(view -> chooseAlert());
        LinearLayout.LayoutParams alertParams = new LinearLayout.LayoutParams(0, -2, 1);
        alertParams.setMarginStart(dp(8));
        tools.addView(alertButton, alertParams);

        for (Source source : Source.values()) {
            createSourceCard(content, source);
        }
    }

    private void createSourceCard(LinearLayout content, Source source) {
        LinearLayout card = panel(colors.card(), 20);
        card.setPadding(dp(12), dp(10), dp(12), dp(8));
        card.setBackground(outlined(colors.card(), 20));
        add(content, card, 8);

        LinearLayout heading = row();
        add(card, heading, 0);
        View mark = new View(this);
        mark.setBackground(shape(sourceColor(source), 5));
        heading.addView(mark, new LinearLayout.LayoutParams(dp(8), dp(8)));
        TextView label = text(source.label, 17, colors.ink(), true);
        markHeading(label);
        LinearLayout.LayoutParams labelParams = new LinearLayout.LayoutParams(0, -2, 1);
        labelParams.setMarginStart(dp(8));
        heading.addView(label, labelParams);

        Button toggle = iconButton(R.drawable.ic_list_chevron, "Показать остальные автобусы",
                colors.card(), colors.accent());
        toggle.setOnClickListener(view -> {
            if (!expanded.remove(source)) expanded.add(source);
            renderSource(source, Instant.now());
        });
        heading.addView(toggle, new LinearLayout.LayoutParams(touchSize(), touchSize()));
        TextView status = text("", 14, colors.muted(), false);
        add(card, status, 7);

        LinearLayout arrivals = column();
        add(card, arrivals, 2);
        List<ArrivalRow> rows = new ArrayList<>();
        for (int i = 0; i < MAX_VISIBLE_ARRIVALS; i++) {
            LinearLayout item = column();
            add(arrivals, item, i == 0 ? 0 : 7);
            if (i > 0) {
                View divider = new View(this);
                divider.setBackgroundColor(colors.border());
                item.addView(divider, new LinearLayout.LayoutParams(-1, dp(1)));
            }
            LinearLayout timing = row();
            timing.setPadding(dp(9), 0, dp(9), 0);
            timing.setBackground(shape(ETA_PANEL, 9));
            add(item, timing, i == 0 ? 0 : 5);
            TextView waiting = text("", i == 0 ? 20 : 17, WHITE, true);
            timing.addView(waiting, new LinearLayout.LayoutParams(0, -2, 1));
            TextView clock = text("", 15, WHITE, true);
            clock.setPadding(dp(8), 0, 0, 0);
            timing.addView(clock, new LinearLayout.LayoutParams(-2, -2));
            TextView detail = text("", 12, colors.muted(), false);
            add(item, detail, 3);
            rows.add(new ArrivalRow(item, waiting, clock, detail));
        }
        sourceHeadings.put(source, label);
        cards.put(source, new SourceCard(status, arrivals, rows, toggle));
    }

    private String themeMode() {
        String fallback = preferences.contains("dark_theme")
                ? (preferences.getBoolean("dark_theme", false) ? "dark" : "light") : "system";
        return preferences.getString("theme_mode", fallback);
    }

    private boolean shouldUseDarkTheme(String mode) {
        return switch (mode) {
            case "light" -> false;
            case "dark" -> true;
            case "day_night" -> {
                int hour = java.time.LocalTime.now().getHour();
                yield hour < 7 || hour >= 18;
            }
            default -> (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                    == Configuration.UI_MODE_NIGHT_YES;
        };
    }

    private static final String[] THEME_MODES = {"system", "light", "dark", "day_night"};
    private static final String[] THEME_LABELS = {"Системная", "Светлая", "Тёмная", "День и ночь"};

    private int themeIndex() {
        return Math.max(0, java.util.Arrays.asList(THEME_MODES).indexOf(themeMode()));
    }

    private String themeButtonLabel() {
        return "Тема · " + THEME_LABELS[themeIndex()];
    }

    private void chooseTheme(Button button) {
        new android.app.AlertDialog.Builder(this).setTitle("Тема оформления")
                .setSingleChoiceItems(THEME_LABELS, themeIndex(), (dialog, which) -> {
                    preferences.edit().putString("theme_mode", THEME_MODES[which]).apply();
                    dialog.dismiss();
                    button.setText(themeButtonLabel());
                    refreshTheme();
                }).setNegativeButton("Отмена", null).show();
    }

    private void refreshTheme() {
        main.removeCallbacks(themeCheck);
        if (!active || themeRecreating || isFinishing() || isDestroyed()) return;
        String mode = themeMode();
        if (shouldUseDarkTheme(mode) != darkTheme) {
            themeRecreating = true;
            if (mapReady) {
                map.evaluateJavascript("readMapCamera()", camera -> {
                    if (isFinishing() || isDestroyed()) return;
                    if (camera != null && !camera.equals("null")) savedMapCamera = camera;
                    recreate();
                });
            } else {
                recreate();
            }
        } else if ("day_night".equals(mode)) {
            main.postDelayed(themeCheck, 60_000L);
        }
    }

    private static final long UPDATE_CHECK_INTERVAL = 30 * 60_000L;
    private static final long UPDATE_POSTPONE_INTERVAL = 24 * 60 * 60_000L;
    private static final long MICRO_RELEASE_CHECK_INTERVAL = 5 * 60_000L;
    private final Runnable checkForUpdates = this::checkRelease;
    private boolean releaseCheckRunning;
    private Button microReleaseButton;
    private ReleaseUpdate microRelease;
    private boolean microCheckRunning;
    private long nextMicroReleaseCheck;
    private android.app.AlertDialog updateDialog;

    private void checkRelease() {
        if (!active || isFinishing() || isDestroyed()) return;
        main.removeCallbacks(checkForUpdates);
        main.postDelayed(checkForUpdates, UPDATE_CHECK_INTERVAL);
        if (releaseCheckRunning || updateDialog != null) return;
        releaseCheckRunning = true;
        workers.execute(() -> {
            ReleaseUpdate update = null;
            try {
                update = ReleaseUpdate.latestGlobal(installedVersion());
            } catch (IOException | JSONException | PackageManager.NameNotFoundException unavailable) {
                // Retry the next time the app checks for updates.
            }
            ReleaseUpdate result = update;
            main.post(() -> {
                releaseCheckRunning = false;
                if (result == null || !active || isFinishing() || isDestroyed()) return;
                if (result.version().equals(preferences.getString("postponed_release", ""))
                        && System.currentTimeMillis() < preferences.getLong("postponed_until", 0)) return;
                if (alreadyDownloadingRelease(result)) return;
                updateDialog = new android.app.AlertDialog.Builder(this)
                        .setTitle("Доступна версия " + result.version())
                        .setMessage("APK начнёт загружаться сразу. После загрузки откройте уведомление Android для установки.")
                        .setNegativeButton("Позже", (dialog, which) -> postponeRelease(result))
                        .setPositiveButton("Обновить", (dialog, which) -> downloadRelease(result))
                        .create();
                updateDialog.setOnCancelListener(dialog -> postponeRelease(result));
                updateDialog.setOnDismissListener(dialog -> updateDialog = null);
                updateDialog.show();
            });
        });
    }

    private void showDiagnostics() {
        Sheet panel = sheet("Диагностика", "Карта и источники");
        TextView stats = text("Собираем данные…", 15, colors.ink(), false);
        stats.setLineSpacing(dp(4), 1f);
        add(panel.body(), stats, 8);
        Runnable poll = new Runnable() {
            @Override public void run() {
                if (isDestroyed() || !panel.dialog().isShowing()) return;
                if (active && mapReady) map.evaluateJavascript("window.mapStats && mapStats()", json -> {
                    if (json == null) return;
                    if (isDestroyed() || !panel.dialog().isShowing()) return;
                    try {
                        JSONArray data = new JSONArray(json);
                        Runtime vm = Runtime.getRuntime();
                        long used = (vm.totalMemory() - vm.freeMemory()) / 1048576;
                        StringBuilder info = new StringBuilder("FPS WebView   ")
                                .append(data.getInt(0) < 0 ? "…" : data.getString(0))
                                .append("\nПамять Java   ").append(used).append(" МБ")
                                .append("\nОстановок на экране   ").append(data.getInt(1))
                                .append("\nАвтобусов на экране   ").append(data.getInt(2))
                                .append("\nСкрыто дублей   ").append(data.getInt(3))
                                .append("\nПрогнозов в кеше   ").append(forecastCache.size())
                                .append("\n\nПоследний запрос · данные / позиции");
                        for (Source source : Source.values()) {
                            info.append("\n").append(source.label).append("   ")
                                    .append(Arrivals.feedStatus(source, false));
                            if (source != Source.BUSTIME) info.append(" / ").append(Arrivals.feedStatus(source, true));
                        }
                        stats.setText(info.append("\nBustime использует общую страницу."));
                    } catch (JSONException ignored) {
                        stats.setText("Карта загружается…");
                    }
                });
                main.postDelayed(this, 1000);
            }
        };
        panel.dialog().setOnDismissListener(dialog -> {
            main.removeCallbacks(poll);
            if (!isDestroyed() && mapReady) map.evaluateJavascript("window.enableMapStats && enableMapStats(false)", null);
        });
        showSheet(panel);
        if (mapReady) map.evaluateJavascript("window.enableMapStats && enableMapStats(true)", null);
        main.post(poll);
    }

    private String installedVersion() throws PackageManager.NameNotFoundException {
        return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
    }

    private void checkMicroRelease(boolean manual) {
        if (!active || isFinishing() || isDestroyed() || microCheckRunning) return;
        if (!manual && SystemClock.elapsedRealtime() < nextMicroReleaseCheck) return;
        microCheckRunning = true;
        microReleaseButton.setText("Проверяем микро-релизы…");
        microReleaseButton.setEnabled(false);
        workers.execute(() -> {
            ReleaseUpdate result;
            try {
                result = ReleaseUpdate.latestMicro(installedVersion());
            } catch (IOException | JSONException | PackageManager.NameNotFoundException unavailable) {
                main.post(() -> finishMicroReleaseCheck(null, false));
                return;
            }
            main.post(() -> finishMicroReleaseCheck(result, true));
        });
    }

    private void finishMicroReleaseCheck(ReleaseUpdate update, boolean success) {
        microCheckRunning = false;
        if (isFinishing() || isDestroyed()) return;
        microRelease = update;
        microReleaseButton.setEnabled(true);
        if (!success) {
            microReleaseButton.setText("Микро-релизы · повторить проверку");
            return;
        }
        nextMicroReleaseCheck = SystemClock.elapsedRealtime() + MICRO_RELEASE_CHECK_INTERVAL;
        microReleaseButton.setText(update == null ? "Новых микро-релизов нет"
                : "Скачать микро-релиз " + update.version());
    }

    private void postponeRelease(ReleaseUpdate update) {
        preferences.edit().putString("postponed_release", update.version())
                .putLong("postponed_until", System.currentTimeMillis() + UPDATE_POSTPONE_INTERVAL).apply();
    }

    private boolean alreadyDownloadingRelease(ReleaseUpdate update) {
        String suffix = update.channel() == ReleaseUpdate.Channel.MICRO ? "_micro" : "";
        if (!update.version().equals(preferences.getString("update_download_version" + suffix, ""))) return false;
        long id = preferences.getLong("update_download_id" + suffix, -1);
        DownloadManager manager = getSystemService(DownloadManager.class);
        if (manager == null || id < 0) return false;
        try (android.database.Cursor cursor = manager.query(new DownloadManager.Query().setFilterById(id))) {
            return cursor != null && cursor.moveToFirst()
                    && cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                    != DownloadManager.STATUS_FAILED;
        } catch (IllegalArgumentException | SecurityException unavailable) {
            return false;
        }
    }

    private void downloadRelease(ReleaseUpdate update) {
        if (alreadyDownloadingRelease(update)) {
            Toast.makeText(this, "Загрузка уже запущена. Проверьте уведомления Android.", Toast.LENGTH_LONG).show();
            return;
        }
        try {
            DownloadManager manager = getSystemService(DownloadManager.class);
            if (manager == null) throw new IllegalStateException("DownloadManager unavailable");
            String file = "TverBus-" + update.version() + "-" + System.currentTimeMillis() + ".apk";
            DownloadManager.Request request = new DownloadManager.Request(Uri.parse(update.url()))
                    .setTitle("TverBus " + update.version())
                    .setMimeType("application/vnd.android.package-archive")
                    .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                request.setDestinationInExternalPublicDir(android.os.Environment.DIRECTORY_DOWNLOADS, file);
            } else {
                request.setDestinationInExternalFilesDir(this, android.os.Environment.DIRECTORY_DOWNLOADS, file);
            }
            long id = manager.enqueue(request);
            String suffix = update.channel() == ReleaseUpdate.Channel.MICRO ? "_micro" : "";
            preferences.edit().putString("update_download_version" + suffix, update.version())
                    .putLong("update_download_id" + suffix, id).apply();
            Toast.makeText(this, "Загрузка обновления началась", Toast.LENGTH_SHORT).show();
        } catch (IllegalArgumentException | IllegalStateException | SecurityException unavailable) {
            Toast.makeText(this, "Не удалось начать загрузку APK", Toast.LENGTH_LONG).show();
        }
    }

    private boolean containsCitySearchStop(long stopId) {
        for (int i = 0; citySearchStops != null && i < citySearchStops.length(); i++) {
            if (citySearchStops.optLong(i) == stopId) return true;
        }
        return false;
    }

    private void publishCitySearch(boolean fit) {
        if (mapReady) map.evaluateJavascript("setCitySearchStops(" + citySearchStops + "," + fit + ")", null);
    }

    private void searchCityRoute() {
        EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setHint("№ автобуса или название остановки");
        if (citySearchRoute != null) input.setText(citySearchRoute);
        android.app.AlertDialog dialog = new android.app.AlertDialog.Builder(this)
                .setTitle("Поиск по Твери").setView(input)
                .setNegativeButton("Отмена", null).setPositiveButton("Найти", null).create();
        dialog.show();
        dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            String number = Arrivals.routeNumber(input.getText().toString().trim().replaceAll("\\s*/\\s*", "/"));
            if (!number.matches("[0-9]{1,4}(?:/[0-9]{1,4})?[а-яА-ЯёЁa-zA-Z]{0,3}")
                    && (network == null || network.find(number).isEmpty())) {
                if (number.length() >= 2 && network != null) {
                    dialog.dismiss();
                    searchPlatform(number);
                    return;
                }
                input.setError("Введите номер или часть названия остановки");
                return;
            }
            dialog.dismiss();
            findCityRoute(number);
        });
    }

    private void searchPlatform(String query) {
        Sheet sheet = sheet("Остановки", query);
        String term = query.toLowerCase(Locale.ROOT).replace('ё', 'е');
        List<Stop> matches = new ArrayList<>();
        for (Stop item : stops.values()) {
            if (item.name().toLowerCase(Locale.ROOT).replace('ё', 'е').contains(term)
                    || network.alternateName(item.id()).toLowerCase(Locale.ROOT).replace('ё', 'е').contains(term)) matches.add(item);
        }
        matches.sort(java.util.Comparator.comparing(Stop::name).thenComparing(Stop::address));
        if (matches.isEmpty()) add(sheet.body(), text("Остановки не найдены", 15, colors.ink(), false), 0);
        for (Stop platform : matches) {
            Set<String> numbers = new java.util.TreeSet<>(MainActivity::compareRouteNumbers);
            for (Route variant : network.routes(platform.id())) numbers.add(variant.number());
            Button pick = button(platform.name() + (platform.address().isEmpty() ? "" : "\n" + platform.address())
                    + (numbers.isEmpty() ? "" : "\n№ " + String.join(", ", numbers)));
            pick.setSingleLine(false);
            pick.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
            pick.setOnClickListener(view -> {
                sheet.dialog().dismiss();
                if (showBoard) openMap();
                clearCitySearch.performClick();
                closeRoutePanel();
                map.evaluateJavascript("focusPlatform(" + platform.id() + ")", null);
                chooseRoute(platform);
            });
            add(sheet.body(), pick, 5);
        }
        showSheet(sheet);
    }

    private void setCitySearchBusy(boolean busy) {
        citySearchButton.setEnabled(!busy);
        citySearchButton.setContentDescription(busy ? "Ищем автобус" : "Поиск автобуса или остановки");
        citySearchButton.setAlpha(busy ? 0.6f : 1f);
        citySearchButton.setText(busy ? "Ищем…" : searchLabel());
    }

    private void findCityRoute(String number) {
        searchReads.cancel();
        int request = ++citySearchRequest;
        setCitySearchBusy(true);
        searchReads.execute(() -> {
            Set<Long> matches = network == null ? null : network.find(number);
            try {
                if (online && (matches == null || matches.isEmpty())) matches = Arrivals.routeStopsInTver(number);
            } catch (IOException | JSONException unavailable) {
                // Keep the previous search if the provider is unavailable.
            }
            Set<Long> result = matches;
            main.post(() -> {
                if (isDestroyed() || request != citySearchRequest) return;
                setCitySearchBusy(false);
                if (result == null) {
                    Toast.makeText(this, "Не удалось загрузить маршрут. Попробуйте ещё раз.", Toast.LENGTH_SHORT).show();
                    return;
                }
                JSONArray ids = new JSONArray();
                for (long id : result) {
                    if (stops.containsKey(id)) ids.put(id);
                }
                if (ids.length() == 0) {
                    Toast.makeText(this, "Автобус № " + number + " не найден на карте Твери", Toast.LENGTH_SHORT).show();
                    return;
                }
                if (showBoard) openMap();
                closeRoutePanel();
                citySearchRoute = number;
                citySearchStops = ids;
                clearCitySearch.setText("№ " + number + " · остановки на карте   ×");
                clearCitySearch.setContentDescription("Сбросить поиск автобуса № " + number);
                clearCitySearch.setVisibility(View.VISIBLE);
                publishCitySearch(true);
            });
        });
    }

    private void loadStops(boolean restore) {
        if (loadingStops) return;
        loadingStops = true;
        mapStatus.setText("Загружаем остановки…");
        mapStatus.setVisibility(View.VISIBLE);
        mapRetry.setVisibility(View.GONE);
        workers.execute(() -> {
            try {
                network = TransitNetwork.read(getAssets().open("tver-network.json"));
            } catch (IOException | JSONException brokenAsset) {
                // A failed asset read can still use the operator's online list.
            }
            List<Stop> response = network == null ? Collections.emptyList() : network.stops();
            if (response.isEmpty() && online) {
                try {
                    response = Arrivals.stops();
                } catch (IOException | JSONException ignored) {
                    // Show the existing retry control.
                }
            }
            List<Stop> loaded = response;
            String payload = encodeStops(loaded);
            main.post(() -> {
                if (isDestroyed()) return;
                loadingStops = false;
                if (loaded.isEmpty()) {
                    mapStatus.setText("Остановки не загрузились. Проверьте подключение.");
                    mapRetry.setVisibility(View.VISIBLE);
                    return;
                }
                pendingStops = payload;
                for (Stop item : loaded) {
                    stops.put(item.id(), item);
                    if (item.yandexId() != null) yandexIds.put(item.id(), item.yandexId());
                }
                publishConnectivity();
                if (online) saveFavoriteSchedules();
                if (hasArrivalScreen()) refresh(null);
                loadFavoriteLines();
                citySearchButton.setEnabled(true);
                publishStops();
                Stop saved = stops.get(Stop.canonicalId(preferences.getLong("platform", -1)));
                String number = Arrivals.routeNumber(preferences.getString("routeNumber", ""));
                boolean restoreSelection = restore || restoreMapTrip || restoreChooserId != -1;
                if (saved != null && !number.isEmpty() && stop == null
                        && (restoreSelection || network == null || network.inCity(saved.id()))) {
                    if (restore && !locationRequested && choosingStop == null && !showBoard) {
                        openBoard(saved, number, null);
                    } else {
                        suspendVehicleLayers();
                        stop = saved;
                        route = number;
                        if (choosingStop == null && restoreMapTrip) showMapTrip(null, null);
                        else loadRouteLine(null, null);
                        refreshVehicleLayers();
                    }
                }
                Stop chooser = stops.get(Stop.canonicalId(restoreChooserId));
                restoreChooserId = -1;
                if (chooser != null && !showBoard && choosingStop == null) chooseRoute(chooser);
            });
        });
    }

    private String pendingStops;

    private String encodeStops(Iterable<Stop> platforms) {
        JSONArray rows = new JSONArray();
        for (Stop item : platforms) {
            JSONArray row = new JSONArray();
            try {
                row.put(item.id()).put(item.lat()).put(item.lng()).put(item.name());
                Arrivals.Coordinate point = network == null ? null : network.yandexPoint(item.id());
                if (point != null) row.put(point.lat()).put(point.lng());
                rows.put(row);
            } catch (JSONException invalidCoordinates) {
                // A single malformed coordinate should not hide the other stops.
            }
        }
        return "setStops(" + rows + "," + (network == null ? "[]" : network.linesJson()) + ")";
    }

    private void publishStops() {
        if (!mapReady || stops.isEmpty()) return;
        map.evaluateJavascript(pendingStops == null ? encodeStops(stops.values()) : pendingStops, null);
        pendingStops = null;
        publishRouteLine();
    }

    public final class MapActions {
        @JavascriptInterface public void mapDragging(boolean moving) {
            main.post(() -> {
                if (isDestroyed()) return;
                for (View overlay : new View[]{floatingHeader, floatingFooter, locationButton}) {
                    overlay.animate().alpha(moving ? 0f : 1f).setDuration(moving ? 120 : 200).start();
                }
            });
        }

        @JavascriptInterface public void placeFeedback() {
            main.post(() -> map.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY));
        }

        @JavascriptInterface public String readPlace(String key) {
            if (!"home".equals(key) && !"work".equals(key)) return "";
            return preferences.getString("place_" + key, "");
        }

        @JavascriptInterface public String readPlaces() {
            return preferences.getString("personal_places", "");
        }

        @JavascriptInterface public void writePlaces(String json) {
            if (json == null) return;
            try {
                org.json.JSONArray places = new org.json.JSONArray(json);

                for (int i = 0; i < places.length(); i++) {
                    org.json.JSONObject place = places.getJSONObject(i);
                    double lat = place.getDouble("lat");
                    double lng = place.getDouble("lng");
                    if (!Double.isFinite(lat) || !Double.isFinite(lng) || Math.abs(lat) > 85 || Math.abs(lng) > 180) return;
                }
                preferences.edit().putString("personal_places", json).apply();
            } catch (org.json.JSONException invalid) {
                // Keep the previous collection.
            }
        }

        @JavascriptInterface public void walkingLocation(int session, double lat, double lng, double accuracy) {
            main.post(() -> {
                if (!active || !showBoard || !walkLocationPending || locationSession != session) return;
                stopLocating();
                if (!hasLocationPermission() || Arrivals.coordinate(lat, lng) == null
                        || !Double.isFinite(accuracy) || accuracy < 0 || accuracy > 200) {
                    Toast.makeText(MainActivity.this, "Геопозиция слишком приблизительная для расчёта пешком.",
                            Toast.LENGTH_LONG).show();
                    return;
                }
                Location point = new Location("webview");
                point.setLatitude(lat);
                point.setLongitude(lng);
                point.setAccuracy((float) accuracy);
                calculateWalk(point, stop, route);
            });
        }

        @JavascriptInterface public void mapLocationError(int session, int code, boolean announce) {
            main.post(() -> {
                if (!active || locationSession != session) return;
                boolean walking = walkLocationPending;
                if (walking || code == 0 || code == 1) stopLocating();
                if (!announce) return;
                String message = switch (code) {
                    case 0 -> "Геолокация недоступна на карте";
                    case 1 -> "Карта не получила доступ к геолокации";
                    default -> walking ? "Не удалось определить исходную точку для расчёта пешком"
                            : "Свежей позиции пока нет.";
                };
                Toast.makeText(MainActivity.this, message, Toast.LENGTH_LONG).show();
            });
        }

        @JavascriptInterface public void saveViewport(double lat, double lng, int zoom) {
            if (Arrivals.coordinate(lat, lng) == null || zoom < 8 || zoom > 19) return;
            main.post(() -> {
                if (showBoard || isDestroyed()) return;
                String viewport = "{\"lat\":" + lat + ",\"lng\":" + lng + ",\"zoom\":" + zoom + "}";
                savedMapCamera = viewport;
            });
        }

        @JavascriptInterface public void copyRouteDetails(String details) {
            if (details == null || details.length() > 500 || details.trim().isEmpty()) return;
            main.post(() -> {
                if (isDestroyed()) return;
                getSystemService(android.content.ClipboardManager.class).setPrimaryClip(
                        android.content.ClipData.newPlainText("Маршрут автобуса", details));
                if (Build.VERSION.SDK_INT < 33) Toast.makeText(MainActivity.this, "Данные скопированы", Toast.LENGTH_SHORT).show();
            });
        }

        @JavascriptInterface public void previewVolgaRoute(long id, String number) {
            main.post(() -> loadVehicleRoute(id, number));
        }

        @JavascriptInterface public void selectStop(long id) {
            main.post(() -> {
                Stop selected = stops.get(id);
                if (!showBoard && selected != null && !isDestroyed()) {
                    chooseRoute(selected, containsCitySearchStop(selected.id()));
                }
            });
        }
    }

    private void chooseRoute(Stop selected) {
        chooseRoute(selected, false);
    }

    private void chooseRoute(Stop selected, boolean openSearchResult) {
        chooserReads.cancel();
        int request = ++selectionRequest;
        comparingRoutes = false;
        comparedRoutes.clear();
        comparisonStatus = null;
        stopMapArrivals();
        choosingStop = selected;
        choices = null;
        chooserYandex = null;
        choiceForecasts.clear();
        scheduledChoices = false;
        choiceDaySaved = false;
        RouteChooser chooser;
        if (showBoard) {
            if (boardRouteSheet == null) {
                Sheet sheet = sheet("Выберите автобус", selected.name());
                TextView status = text("", 13, colors.muted(), false);
                add(sheet.body(), status, 0);
                LinearLayout rows = column();
                add(sheet.body(), rows, 6);
                boardRouteChooser = new RouteChooser(status, sheet.scroll(), rows);
                boardRouteSheet = sheet;
                sheet.dialog().setOnDismissListener(dialog -> {
                    if (boardRouteSheet == sheet) closeRoutePanel();
                });
                showSheet(sheet);
            }
            chooser = boardRouteChooser;
        } else {
            routePanelTitle.setText(selected.name());
            showPlatformDetail(selected.address());
            chooser = new RouteChooser(routePanelStatus, routeScroll, routeChoices);
            routePanelBack.setVisibility(View.GONE);
            revealRoutePanel();
            publishRouteLine();
        }
        currentChooser = chooser;
        chooser.status().setText("Загружаем маршруты…");
        chooser.status().setVisibility(View.VISIBLE);
        chooser.rows().removeAllViews();
        chooser.scroll().scrollTo(0, 0);
        cachedChoicesAt = 0;
        if (online && network != null && !openSearchResult) {
            cachedChoicesAt = forecastCache.restore(selected.id(), null, choiceForecasts, System.currentTimeMillis());
            if (cachedChoicesAt != 0) {
                choices = network.routes(selected.id());
                showRouteChoices(chooser);
            }
        }
        if (online) cachePlatform(selected.id());
        chooserReads.execute(() -> {
            List<Route> loaded = null;
            if (online) {
                try {
                    loaded = Arrivals.volgaRoutes(selected);
                } catch (IOException | JSONException ignored) {
                    // The city index also covers platforms never selected before.
                }
            }
            boolean local = loaded == null || !online;
            Timetable saved = local && network != null ? schedules.read(network, selected.id(), Instant.now()) : null;
            List<Route> response = saved != null ? saved.routes(network, selected.id())
                    : network == null ? loaded : network.mergeRoutes(selected.id(),
                            loaded == null ? Collections.emptyList() : loaded);
            Map<Source, Map<String, Result>> schedulesBySource = saved == null ? Collections.emptyMap()
                    : schedules.layers(network, selected.id(), saved, Instant.now()).forecasts(Instant.now());
            main.post(() -> {
                if (!isChoosing(request)) return;
                if (response == null) {
                    chooser.status().setText("Не удалось загрузить маршруты");
                    Button retry = button("Попробовать ещё раз");
                    retry.setOnClickListener(view -> chooseRoute(selected));
                    add(chooser.rows(), retry, 4);
                    return;
                }
                if (cachedChoicesAt != 0) {
                    cachedChoicesAt = 0;
                    choiceForecasts.clear();
                }
                scheduledChoices = local && !online;
                choiceDaySaved = saved != null && saved.hasToday();
                choices = response;
                if (choices.isEmpty()) {
                    chooser.status().setText("Для этой остановки пока нет маршрутов");
                    return;
                }
                List<String> numbers = new ArrayList<>();
                for (Route candidate : choices) {
                    if (!numbers.contains(candidate.number())) numbers.add(candidate.number());
                }
                Map<String, Result> volga = new HashMap<>();
                Instant now = Instant.now();
                for (String number : numbers) volga.put(number, Arrivals.volga(choices, number, now));
                if (scheduledChoices) choiceForecasts.putAll(schedulesBySource);
                else saveChoices(selected, Source.VOLGA, volga);
                if (openSearchResult && !showBoard && citySearchRoute != null && containsCitySearchStop(selected.id())) {
                    for (String number : numbers) {
                        if (Arrivals.sameName(number, citySearchRoute)) {
                            selectMapRoute(number);
                            return;
                        }
                    }
                }
                showRouteChoices(chooser);
                if (online) loadChoiceForecasts(selected, request, numbers, chooser);
            });
        });
    }

    private boolean isChoosing(int request) {
        return request == selectionRequest && choosingStop != null && !isDestroyed();
    }

    private void saveChoices(Stop selected, Source source, Map<String, Result> forecasts) {
        choiceForecasts.put(source, forecasts);
        long now = System.currentTimeMillis();
        forecasts.forEach((number, value) -> forecastCache.put(selected.id(), number, source, value, now));
    }

    private static String cacheLabel(long timestamp) {
        return "Кеш " + CLOCK.format(Instant.ofEpochMilli(timestamp)) + " · обновляем…";
    }

    private void loadChoiceForecasts(Stop selected, int request, List<String> numbers, RouteChooser chooser) {
        String cachedId = yandexIds.get(selected.id());
        chooserReads.execute(() -> {
            YandexStop data = null;
            Map<String, Result> forecasts = new HashMap<>();
            try {
                data = Arrivals.yandexStop(cachedId == null ? Arrivals.findYandexStop(selected) : cachedId);
                Instant now = Instant.now();
                for (String number : numbers) {
                    forecasts.put(number, data.forecast(number, now));
                    schedules.rememberYandex(selected.id(), number, data, now);
                }
            } catch (IOException | JSONException ignored) {
                // Leave unavailable forecasts blank.
            }
            YandexStop received = data;
            main.post(() -> {
                if (!isChoosing(request)) return;
                chooserYandex = received;
                if (received != null && !received.id().isEmpty()) yandexIds.put(selected.id(), received.id());
                saveChoices(selected, Source.YANDEX, forecasts);
                showRouteChoices(chooser);
            });
        });
        chooserReads.execute(() -> {
            Map<String, Result> forecasts;
            try {
                forecasts = bustime.forecasts(selected, numbers);
            } catch (IOException | JSONException ignored) {
                forecasts = Collections.emptyMap();
            }
            Map<String, Result> received = forecasts;
            main.post(() -> {
                if (!isChoosing(request)) return;
                saveChoices(selected, Source.BUSTIME, received);
                showRouteChoices(chooser);
            });
        });
    }

    private final Set<String> comparedRoutes = new LinkedHashSet<>();
    private boolean comparingRoutes;
    private TextView comparisonStatus;

    private record RouteChooser(TextView status, ScrollView scroll, LinearLayout rows) {}
    private record TileState(String number, String direction, boolean current, TextView eta) {}
    private record RouteChoice(String number, String direction, Map<Source, Time> times, Instant nearest) {}

    private void showRouteChoices(RouteChooser chooser) {
        int scroll = chooser.scroll().getScrollY();
        LinearLayout rows = chooser.rows();
        Map<String, View> reusable = new HashMap<>();
        if (!comparingRoutes) {
            for (int i = 0; i < rows.getChildCount(); i++) {
                View child = rows.getChildAt(i);
                if (child.getTag() instanceof TileState tile) reusable.put(tile.number(), child);
            }
        }
        if (reusable.isEmpty()) rows.removeAllViews();
        Map<String, Set<String>> destinations = new TreeMap<>(MainActivity::compareRouteNumbers);
        Set<String> operatorNumbers = new LinkedHashSet<>();
        for (Route candidate : choices) {
            if (candidate.id() > 0 && !candidate.destination().isEmpty()) operatorNumbers.add(candidate.number());
        }
        for (Route candidate : choices) {
            if (candidate.id() < 0 && operatorNumbers.contains(candidate.number())) continue;
            Set<String> stops = destinations.computeIfAbsent(candidate.number(), key -> new LinkedHashSet<>());
            if (!candidate.destination().isEmpty()) stops.add(candidate.destination());
        }
        Instant now = Instant.now();
        List<RouteChoice> sorted = new ArrayList<>();
        for (Map.Entry<String, Set<String>> item : destinations.entrySet()) {
            String number = item.getKey();
            Map<Source, Time> times = new EnumMap<>(Source.class);
            Instant nearest = Instant.MAX;
            for (Map.Entry<Source, Map<String, Result>> source : choiceForecasts.entrySet()) {
                Time time = nextArrival(source.getValue().get(number), now);
                if (time == null) continue;
                times.put(source.getKey(), time);
                if (time.at().isBefore(nearest)) nearest = time.at();
            }
            sorted.add(new RouteChoice(number, String.join(" / ", item.getValue()), times, nearest));
        }
        sorted.sort((left, right) -> {
            int order = left.nearest().compareTo(right.nearest());
            return order == 0 ? compareRouteNumbers(left.number(), right.number()) : order;
        });
        chooser.status().setText(cachedChoicesAt != 0 ? cacheLabel(cachedChoicesAt) : scheduledChoices
                ? (choiceDaySaved ? "По расписанию · сначала ближайшие" : "Расписание на сегодня не сохранено")
                : choiceForecasts.size() == Source.values().length
                ? "Сначала ближайшие" : "Загружаем прогнозы…");
        comparisonStatus = comparingRoutes ? chooser.status() : null;
        renderRouteComparison(Instant.now());
        boolean hasCompare = !reusable.isEmpty() && rows.getChildAt(0) instanceof Button;
        if (hasCompare && sorted.size() <= 1) rows.removeViewAt(0);
        if (!hasCompare && sorted.size() > 1) {
            Button compare = button(comparingRoutes ? "Завершить сравнение" : "Сравнить автобусы");
            compare.setOnClickListener(view -> {
                comparingRoutes = !comparingRoutes;
                if (!comparingRoutes) comparedRoutes.clear();
                showRouteChoices(chooser);
            });
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
            params.topMargin = dp(2);
            rows.addView(compare, 0, params);
        }
        int position = sorted.size() > 1 ? 1 : 0;
        for (RouteChoice item : sorted) {
            boolean current = stop != null && stop.id() == choosingStop.id() && item.number().equals(route);
            CharSequence label = scheduledChoices ? plannedEta(item.times(), now) : etaText(item.times(), now);
            View existing = reusable.get(item.number());
            if (existing != null && existing.getTag() instanceof TileState tile
                    && tile.direction().equals(item.direction()) && tile.current() == current) {
                if (!label.equals(tile.eta().getText())) tile.eta().setText(label);
                if (rows.getChildAt(position) != existing) {
                    rows.removeView(existing);
                    rows.addView(existing, position);
                }
                position++;
                continue;
            }
            TextView eta = etaView();
            eta.setText(label);
            LinearLayout choice = tripTile(item.number(), item.direction(), "", current, eta);
            choice.setOnClickListener(view -> {
                if (showBoard) openBoard(choosingStop, item.number(), cachedChoicesAt == 0 ? choices : null);
                else selectMapRoute(item.number());
            });
            if (comparingRoutes) {
                LinearLayout compareRow = row();
                CheckBox check = new CheckBox(this);
                check.setButtonTintList(ColorStateList.valueOf(colors.accent()));
                check.setContentDescription("Сравнить автобус № " + item.number());
                check.setChecked(comparedRoutes.contains(item.number()));
                check.setOnCheckedChangeListener((view, checked) -> {
                    if (checked) comparedRoutes.add(item.number());
                    else comparedRoutes.remove(item.number());
                    renderRouteComparison(Instant.now());
                });
                choice.setOnClickListener(view -> check.toggle());
                compareRow.addView(check, new LinearLayout.LayoutParams(touchSize(), touchSize()));
                compareRow.addView(choice, new LinearLayout.LayoutParams(0, -2, 1));
                add(chooser.rows(), compareRow, 5);
            } else {
                choice.setTag(new TileState(item.number(), item.direction(), current, eta));
                LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
                params.topMargin = dp(5);
                rows.addView(choice, position++, params);
            }
        }
        if (!comparingRoutes && rows.getChildCount() > position) rows.removeViews(position, rows.getChildCount() - position);
        chooser.scroll().post(() -> chooser.scroll().scrollTo(0, scroll));
    }

    private void renderRouteComparison(Instant now) {
        if (comparisonStatus == null || choosingStop == null) return;
        if (comparedRoutes.size() < 2) {
            comparisonStatus.setText("Отметьте минимум два маршрута");
            return;
        }
        Map<String, Time> nearest = new HashMap<>();
        for (String number : comparedRoutes) {
            for (Map<String, Result> source : choiceForecasts.values()) {
                Time next = nextArrival(source.get(number), now);
                Time current = nearest.get(number);
                if (next != null && (current == null || next.at().isBefore(current.at()))) nearest.put(number, next);
            }
        }
        List<String> ordered = new ArrayList<>(comparedRoutes);
        ordered.sort((a, b) -> {
            Time left = nearest.get(a);
            Time right = nearest.get(b);
            int order = (left == null ? Instant.MAX : left.at()).compareTo(right == null ? Instant.MAX : right.at());
            return order == 0 ? compareRouteNumbers(a, b) : order;
        });
        StringBuilder summary = new StringBuilder();
        for (String number : ordered) {
            if (summary.length() > 0) summary.append(" · ");
            Time next = nearest.get(number);
            summary.append("№").append(number).append(" ").append(next == null ? "—" : waitLabel(next, now));
        }
        comparisonStatus.setText(summary);
    }

    private static Time nextArrival(Result result, Instant now) {
        if (result == null) return null;
        for (Time time : result.times()) {
            if (time.at().isAfter(now)) return time;
        }
        return null;
    }

    private TextView etaView() {
        TextView eta = text("", 13, colors.ink(), true);
        eta.setPadding(0, dp(2), 0, dp(2));
        return eta;
    }

    private CharSequence plannedEta(Map<Source, Time> times, Instant now) {
        if (times.isEmpty()) return "По плану · —";
        return etaText(times, now);
    }

    private CharSequence etaText(Map<Source, Time> times, Instant now) {
        SpannableStringBuilder label = new SpannableStringBuilder();
        for (Source source : Source.values()) {
            if (label.length() > 0) label.append("   ");
            int dot = label.length();
            label.append("● ");
            label.setSpan(new ForegroundColorSpan(sourceColor(source)), dot, dot + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            label.setSpan(new android.text.style.TtsSpan.TextBuilder(source.label).build(),
                    dot, dot + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            Time time = times.get(source);
            if (time == null) {
                label.append("—");
                continue;
            }
            int start = label.length();
            label.append(waitLabel(time, now));
            if (time.kind() == Arrivals.Kind.PREDICTION) {
                label.setSpan(new ForegroundColorSpan(darkTheme ? LIVE_TIME : 0xFF08713B), start, label.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
        }
        return label;
    }

    private static int compareRouteNumbers(String left, String right) {
        if (left.length() != right.length()) return Integer.compare(left.length(), right.length());
        return left.compareTo(right);
    }

    private record Sheet(Dialog dialog, LinearLayout surface, LinearLayout body, ScrollView scroll,
                         LinearLayout footer) {}

    private Sheet sheet(String heading, String subtitle) {
        Dialog dialog = new Dialog(this);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout surface = panel(colors.card(), 28);
        surface.setBackground(outlined(colors.card(), 28));
        surface.setPadding(dp(17), 0, dp(17), dp(13));
        FrameLayout grip = new FrameLayout(this);
        grip.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        surface.addView(grip, new LinearLayout.LayoutParams(-1, dp(20)));
        View handle = new View(this);
        handle.setBackground(shape(colors.handle(), 3));
        grip.addView(handle, new FrameLayout.LayoutParams(dp(34), dp(4), Gravity.CENTER));
        grip.setOnTouchListener(new View.OnTouchListener() {
            private float startedAt;

            @Override public boolean onTouch(View view, MotionEvent event) {
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN -> {
                        surface.animate().cancel();
                        surface.setAlpha(1f);
                        surface.setTranslationY(0f);
                        startedAt = event.getRawY();
                    }
                    case MotionEvent.ACTION_MOVE ->
                            surface.setTranslationY(Math.max(0f, event.getRawY() - startedAt));
                    case MotionEvent.ACTION_UP -> {
                        if (surface.getTranslationY() > dp(55)) dialog.dismiss();
                        else surface.animate().translationY(0f).setDuration(130L).start();
                    }
                    case MotionEvent.ACTION_CANCEL -> surface.animate().translationY(0f).setDuration(130L).start();
                    default -> { }
                }
                return true;
            }
        });
        LinearLayout titleRow = row();
        add(surface, titleRow, 0);
        TextView title = text(heading, 24, colors.ink(), true);
        title.setLetterSpacing(-0.025f);
        markHeading(title);
        LinearLayout.LayoutParams titleParams = new LinearLayout.LayoutParams(0, -2, 1);
        titleParams.setMarginEnd(dp(8));
        titleRow.addView(title, titleParams);
        Button close = iconButton(R.drawable.ic_close_panel, "Закрыть", colors.surface(), colors.accent());
        close.setOnClickListener(view -> dialog.dismiss());
        titleRow.addView(close, new LinearLayout.LayoutParams(touchSize(), touchSize()));
        if (!subtitle.isEmpty()) add(surface, text(subtitle, 14, colors.muted(), false), 3);

        ScrollView scroll = cappedScroll(0.54f);
        LinearLayout.LayoutParams scrollParams = new LinearLayout.LayoutParams(-1, 0, 1f);
        scrollParams.topMargin = dp(10);
        surface.addView(scroll, scrollParams);
        LinearLayout body = column();
        scroll.addView(body, new ScrollView.LayoutParams(-1, -2));
        LinearLayout footer = column();
        footer.setVisibility(View.GONE);
        add(surface, footer, 10);
        FrameLayout frame = new FrameLayout(this);
        frame.setPadding(0, 0, 0, dp(8));
        frame.addView(surface, new FrameLayout.LayoutParams(-1, -2));
        dialog.setContentView(frame);
        dialog.setCanceledOnTouchOutside(true);
        return new Sheet(dialog, surface, body, scroll, footer);
    }

    private ScrollView cappedScroll(float fraction) {
        ScrollView scroll = new ScrollView(this) {
            @Override protected void onMeasure(int widthSpec, int heightSpec) {
                int limit = (int) (getResources().getDisplayMetrics().heightPixels * (this == routeScroll && panelLevel == 2 ? 0.48f : fraction));
                if (MeasureSpec.getMode(heightSpec) != MeasureSpec.UNSPECIFIED) {
                    limit = Math.min(limit, MeasureSpec.getSize(heightSpec));
                }
                super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST));
            }
        };
        scroll.setScrollBarStyle(View.SCROLLBARS_INSIDE_OVERLAY);
        return scroll;
    }

    private void showSheet(Sheet sheet) {
        Window window = sheet.dialog().getWindow();
        window.setBackgroundDrawable(new ColorDrawable(android.graphics.Color.TRANSPARENT));
        window.setGravity(Gravity.BOTTOM);
        window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        window.setDimAmount(0.29f);
        int inputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE;
        if (sheet.surface().findFocus() instanceof EditText) {
            inputMode |= WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE;
        }
        window.setSoftInputMode(inputMode);
        window.setWindowAnimations(0);
        sheet.surface().setTranslationY(dp(28));
        sheet.surface().setAlpha(0f);
        sheet.dialog().show();
        int width = Math.min(dp(528), getResources().getDisplayMetrics().widthPixels - dp(20));
        window.setLayout(width, -2);
        sheet.surface().animate().translationY(0f).alpha(1f).setDuration(185L).start();
    }

    private void addSheetAction(Sheet sheet, Button action) {
        sheet.footer().setVisibility(View.VISIBLE);
        add(sheet.footer(), action, sheet.footer().getChildCount() == 0 ? 0 : 6);
    }

    private void showSettingsSheet(String title, String detail, Intent intent) {
        Sheet sheet = sheet(title, detail);
        Button settings = button("Открыть настройки", HERO, WHITE);
        settings.setOnClickListener(view -> {
            sheet.dialog().dismiss();
            openLocationSettings(intent);
        });
        addSheetAction(sheet, settings);
        showSheet(sheet);
    }

    private LinearLayout tripTile(String number, String title, String subtitle, boolean selected) {
        return tripTile(number, title, subtitle, selected, null);
    }

    private LinearLayout tripTile(String number, String title, String subtitle, boolean selected, TextView eta) {
        return tripTile(number, title, subtitle, selected, eta, R.drawable.ic_route_next);
    }

    private LinearLayout tripTile(String number, String title, String subtitle, boolean selected, TextView eta,
                                  int endIcon) {
        LinearLayout tile = row();
        tile.setPadding(dp(10), dp(9), dp(12), dp(9));
        tile.setMinimumHeight(dp(64));
        tile.setBackground(new RippleDrawable(ColorStateList.valueOf(0x22125A48),
                eta == null ? outlined(selected ? colors.pale() : colors.surface(), 17)
                        : shape(selected ? colors.pale() : colors.card(), 16), null));
        tile.setFocusable(true);
        TextView badge = text(number, number.length() > 4 ? 14 : 20, selected ? WHITE : colors.accent(), true);
        badge.setMaxWidth(dp(92));
        badge.setMaxLines(2);
        badge.setEllipsize(android.text.TextUtils.TruncateAt.END);
        badge.setGravity(Gravity.CENTER);
        badge.setPadding(dp(7), dp(4), dp(7), dp(4));
        badge.setMinWidth(dp(51));
        badge.setMinHeight(dp(43));
        badge.setBackground(shape(selected ? HERO : colors.pale(), 13));
        tile.addView(badge, new LinearLayout.LayoutParams(-2, -2));
        LinearLayout labels = column();
        LinearLayout.LayoutParams labelParams = new LinearLayout.LayoutParams(0, -2, 1);
        labelParams.setMarginStart(dp(11));
        labelParams.setMarginEnd(dp(6));
        tile.addView(labels, labelParams);
        if (!title.isEmpty()) add(labels, text(title, 16, colors.ink(), true), 0);
        if (!subtitle.isEmpty()) add(labels, text(subtitle, 13, colors.muted(), false), title.isEmpty() ? 0 : 3);
        if (eta != null) add(labels, eta, title.isEmpty() ? 0 : 4);
        android.widget.ImageView arrow = new android.widget.ImageView(this);
        arrow.setImageResource(endIcon);
        arrow.setImageTintList(ColorStateList.valueOf(colors.accent()));
        arrow.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        tile.addView(arrow, new LinearLayout.LayoutParams(dp(20), dp(20)));
        return tile;
    }

    private Button favoritesButton() {
        Button button = iconButton(R.drawable.ic_trip_star, "Избранное", colors.pale(), colors.accent());
        button.setOnClickListener(view -> showFavorites());
        return button;
    }

    private void showFavorites() {
        Sheet sheet = sheet("Избранное", "");
        List<Favorites.Entry> saved = favorites.entries();
        if (showBoard) {
            Favorites.Entry existing = null;
            for (Favorites.Entry entry : saved) {
                if (entry.matches(stop, route)) {
                    existing = entry;
                    break;
                }
            }
            Favorites.Entry previous = existing;
            Button save = button(previous == null ? "Сохранить эту поездку" : "Переименовать эту поездку",
                    HERO, WHITE);
            save.setOnClickListener(view -> {
                sheet.dialog().dismiss();
                editFavorite(stop, route, previous);
            });
            add(sheet.body(), save, 0);
        }
        if (saved.isEmpty()) {
            LinearLayout empty = panel(colors.surface(), 18);
            add(empty, text("Здесь будут ваши поездки", 16, colors.ink(), true), 0);
            add(empty, text("Откройте табло нужного автобуса и сохраните поездку через звезду.", 14, colors.muted(), false), 4);
            add(sheet.body(), empty, 8);
        }
        for (Favorites.Entry entry : saved) {
            LinearLayout line = row();
            LinearLayout shortcut = tripTile(entry.route(), entry.label(), entry.stop().name(), false);
            shortcut.setContentDescription(entry.label() + ", " + entry.stop().name() + ", автобус № " + entry.route());
            shortcut.setOnClickListener(view -> {
                sheet.dialog().dismiss();
                openBoard(stops.getOrDefault(entry.stop().id(), entry.stop()), entry.route(), null);
            });
            line.addView(shortcut, new LinearLayout.LayoutParams(0, -2, 1));
            Button remove = iconButton(R.drawable.ic_remove_trip, "Удалить «" + entry.label() + "»", colors.dangerPale(), colors.danger());
            remove.setOnClickListener(view -> {
                sheet.dialog().dismiss();
                confirmRemoveFavorite(entry);
            });
            LinearLayout.LayoutParams removeParams = new LinearLayout.LayoutParams(touchSize(), touchSize());
            removeParams.setMarginStart(dp(6));
            line.addView(remove, removeParams);
            add(sheet.body(), line, 8);
        }
        showSheet(sheet);
    }

    private void confirmRemoveFavorite(Favorites.Entry entry) {
        Sheet sheet = sheet("Убрать поездку из избранного?", entry.label());
        Button remove = button("Убрать из избранного", darkTheme ? 0xFF7F2832 : colors.danger(), WHITE);
        remove.setOnClickListener(view -> {
            favorites.remove(entry);
            favoriteTripsChanged();
            sheet.dialog().dismiss();
        });
        addSheetAction(sheet, remove);
        Button cancel = button("Оставить поездку");
        cancel.setOnClickListener(view -> sheet.dialog().dismiss());
        addSheetAction(sheet, cancel);
        sheet.dialog().setOnDismissListener(dialog -> {
            if (!isFinishing() && !isDestroyed()) showFavorites();
        });
        showSheet(sheet);
    }

    private void editFavorite(Stop selected, String number, Favorites.Entry previous) {
        Sheet sheet = sheet(previous == null ? "Сохранить поездку" : "Переименовать поездку",
                selected.name() + " · автобус № " + number);
        TextView inputLabel = text("Название", 14, colors.ink(), true);
        EditText name = new EditText(this);
        name.setId(View.generateViewId());
        inputLabel.setLabelFor(name.getId());
        add(sheet.body(), inputLabel, 0);
        name.setSingleLine();
        name.setHint("Например, Дом");
        name.setTextSize(textSize(16));
        name.setTextColor(colors.ink());
        name.setHintTextColor(colors.muted());
        name.setMinHeight(dp(52));
        name.setPadding(dp(12), dp(8), dp(12), dp(8));
        name.setBackground(outlined(colors.surface(), 14));
        name.setImeOptions(EditorInfo.IME_ACTION_DONE);
        name.setFilters(new InputFilter[]{new InputFilter.LengthFilter(45)});
        name.setText(previous == null ? selected.name() : previous.label());
        name.setSelectAllOnFocus(true);
        add(sheet.body(), name, 5);
        Button save = button("Сохранить", HERO, WHITE);
        addSheetAction(sheet, save);
        save.setOnClickListener(view -> {
            String label = name.getText().toString().trim();
            if (label.isEmpty()) {
                name.setError("Введите название");
                return;
            }
            favorites.save(new Favorites.Entry(label, selected, number));
            favoriteTripsChanged();
            sheet.dialog().dismiss();
            Toast.makeText(this, "Поездка в избранном", Toast.LENGTH_SHORT).show();
        });
        name.setOnEditorActionListener((view, action, event) -> {
            if (action != EditorInfo.IME_ACTION_DONE) return false;
            save.performClick();
            return true;
        });
        name.requestFocus();
        showSheet(sheet);
    }

    private void openBoard(Stop selected, String number, List<Route> prefetched) {
        stopLocating();
        suspendVehicleLayers();
        closeRoutePanel();
        if (walkComparison != null) walkComparison.dialog().dismiss();
        setTrip(selected, number);
        if (board == null) {
            buildBoard();
            ((FrameLayout) mapScreen.getParent()).addView(board, new FrameLayout.LayoutParams(-1, -1));
        }
        showBoard = true;
        syncMapActivity();
        expanded.clear();
        stopTitle.setText(selected.name());
        routeBadge.setText("№ " + number);
        routeBadge.setContentDescription("Автобус № " + number + ". Сменить автобус");
        stopAddress.setText(selected.address());
        stopAddress.setVisibility(selected.address().isEmpty() ? View.GONE : View.VISIBLE);
        mapScreen.setVisibility(View.GONE);
        board.setVisibility(View.VISIBLE);
        board.scrollTo(0, 0);
        refresh(prefetched);
    }

    private void setTrip(Stop selected, String number) {
        if (stop == null || stop.id() != selected.id() || !number.equals(route)) {
            results.clear();
            planned = null;
            savedPlans = Collections.emptyMap();
            lastRefresh = 0;
            routeLineStarted = false;
            routeLineLoading = false;
            routeLineRequest++;
            approximateRoute = false;
            routePaths = new JSONArray();
            routeGeometry = null;
        }
        stop = selected;
        route = number;
        preferences.edit().putLong("platform", selected.id()).putString("routeNumber", number).apply();
    }

    private void selectMapRoute(String number) {
        routePanel.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY);
        Stop selected = choosingStop;
        List<Route> loaded = cachedChoicesAt == 0 ? choices : null;
        YandexStop yandex = chooserYandex;
        Map<Source, Result> preview = new EnumMap<>(Source.class);
        for (Map.Entry<Source, Map<String, Result>> source : choiceForecasts.entrySet()) {
            Result result = source.getValue().get(number);
            if (result != null) preview.put(source.getKey(), result);
        }
        closeRoutePanel();
        suspendVehicleLayers();
        setTrip(selected, number);
        results.putAll(preview);
        showMapTrip(loaded, yandex);
        refreshVehicleLayers();
    }

    private void showMapTrip(List<Route> prefetched, YandexStop yandex) {
        if (stop == null || route == null) return;
        routePanelTitle.setText(stop.name());
        showPlatformDetail(stop.address());
        routePanelBack.setVisibility(View.VISIBLE);
        routeChoices.removeAllViews();
        mapEta = etaView();
        LinearLayout summary = tripTile(route, "Подробное табло", "", true, mapEta, R.drawable.ic_list_chevron_up);
        View.OnClickListener openDetails = view -> openBoard(stop, route, null);
        summary.setOnClickListener(openDetails);
        add(routeChoices, summary, 0);
        routeScroll.scrollTo(0, 0);
        revealRoutePanel();
        loadRouteLine(prefetched, yandex);
        refresh(prefetched);
    }

    private void showPlatformDetail(String detail) {
        routePanelDirection.setText(detail);
        routePanelDirection.setVisibility(detail.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private void closeRoutePanel() {
        Sheet sheet = boardRouteSheet;
        boardRouteSheet = null;
        boardRouteChooser = null;
        if (sheet != null) sheet.dialog().dismiss();
        chooserReads.cancel();
        selectionRequest++;
        choosingStop = null;
        currentChooser = null;
        comparisonStatus = null;
        comparingRoutes = false;
        comparedRoutes.clear();
        choices = null;
        chooserYandex = null;
        choiceForecasts.clear();
        stopMapArrivals();
        favoriteScroller.setVisibility(savedTrips.isEmpty() ? View.GONE : View.VISIBLE);
        floatingFooter.setVisibility(View.VISIBLE);
        updateMapInsets();
        routePanel.animate().cancel();
        routePanel.setVisibility(View.GONE);
        publishRouteLine();
    }

    private void revealRoutePanel() {
        favoriteScroller.setVisibility(View.GONE);
        floatingFooter.setVisibility(View.GONE);
        updateMapInsets();
        setPanelLevel(1);
        if (routePanel.getVisibility() == View.VISIBLE) return;
        routePanel.setTranslationY(dp(18));
        routePanel.setAlpha(0f);
        routePanel.setVisibility(View.VISIBLE);
        routePanel.animate().translationY(0f).alpha(1f).setDuration(180L).start();
    }

    private void stopMapArrivals() {
        if (mapEta == null) return;
        mapEta = null;
        forecastReads.cancel();
        cancelGeometry();
        queryRequest++;
        main.removeCallbacks(refreshLater);
    }

    private record FavoriteLine(RouteGeometry.Plan plan, JSONArray paths, JSONArray tracks) {
        FavoriteLine(RouteGeometry.Plan plan) {
            this(plan, encodeRoutePaths(plan.paths()), encodeTracks(plan.tracks()));
        }

        boolean approximate() { return plan.approximate(); }
    }

    private void favoriteTripsChanged() {
        boolean firstSaved = savedTrips.isEmpty();
        savedTrips = favorites.entries();
        updateFavoriteStrip();
        if (online) saveFavoriteSchedules();
        favoriteLines.clear();
        if (!showFavoriteRoutes.isChecked()) return;
        restartFavoriteLayers(true);
        if (firstSaved) enableDefaultFavoriteSource();
    }

    private void enableDefaultFavoriteSource() {
        if (!savedTrips.isEmpty() && vehicleSwitches.values().stream().noneMatch(CheckBox::isChecked)) {
            vehicleSwitches.get(Source.VOLGA).setChecked(true);
        }
    }

    private void restartFavoriteLayers(boolean fitRequested) {
        favoriteLineGeneration++;
        if (loadingFavoriteLines != null) {
            loadingFavoriteLines.cancel(true);
            loadingFavoriteLines = null;
        }
        favoriteLines.values().removeIf(line -> line.paths().length() == 0);
        suspendVehicleLayers();
        fitFavoritesOnLoad = fitRequested && showFavoriteRoutes.isChecked();
        publishRouteLine();
        loadFavoriteLines();
        refreshVehicleLayers();
    }

    private void loadFavoriteLines() {
        if (loadingStops || (!online && network == null)) return;
        if (!active || showBoard || !mapReady || !showFavoriteRoutes.isChecked() || loadingFavoriteLines != null) return;
        Map<String, List<Stop>> missing = favoriteRouteGroups();
        if (missing.isEmpty()) return;
        missing.keySet().removeAll(favoriteLines.keySet());
        if (missing.isEmpty()) {
            fitFavoriteView();
            return;
        }
        Map<Long, String> knownYandexIds = new HashMap<>(yandexIds);
        int generation = favoriteLineGeneration;
        loadingFavoriteLines = favoriteLineWorker.submit(() -> {
            Map<Long, YandexStop> yandexPages = new HashMap<>();
            Map<Long, List<Route>> volgaPages = new HashMap<>();
            for (Map.Entry<String, List<Stop>> target : missing.entrySet()) {
                if (Thread.currentThread().isInterrupted()) return;
                String number = target.getKey();
                FavoriteLine line = loadFavoriteLine(number, target.getValue(), knownYandexIds, yandexPages, volgaPages);
                main.post(() -> {
                    if (isDestroyed() || generation != favoriteLineGeneration) return;
                    favoriteLines.put(number, line);
                    publishRouteLine();
                });
            }
            main.post(() -> {
                if (isDestroyed() || generation != favoriteLineGeneration) return;
                loadingFavoriteLines = null;
                fitFavoriteView();
            });
        });
    }

    private FavoriteLine loadFavoriteLine(String number, List<Stop> platforms,
            Map<Long, String> knownYandexIds, Map<Long, YandexStop> yandexPages, Map<Long, List<Route>> volgaPages) {
        if (!online && network != null) return new FavoriteLine(network.diagram(platforms, number));
        Map<String, YandexBranch> branches = new LinkedHashMap<>();
        Set<String> boarding = new LinkedHashSet<>();
        Map<Long, Route> operator = new LinkedHashMap<>();
        for (Stop platform : platforms) {
            if (Thread.currentThread().isInterrupted()) break;
            long id = platform.id();
            try {
                if (!yandexPages.containsKey(id)) {
                    yandexPages.put(id, null);
                    yandexPages.put(id, loadYandexStop(platform, knownYandexIds.get(id)));
                }
                YandexStop page = yandexPages.get(id);
                if (page != null) {
                    YandexLine line = Arrivals.yandexRouteLine(page, number);
                    for (YandexBranch branch : line.branches()) branches.putIfAbsent(branch.id(), branch);
                    boarding.addAll(line.boardingIds());
                }
            } catch (IOException | JSONException ignored) {
                // The operator or another saved platform may still have this direction.
            }
            try {
                if (!volgaPages.containsKey(id)) {
                    volgaPages.put(id, Collections.emptyList());
                    volgaPages.put(id, Arrivals.volgaRoutes(platform));
                }
                for (Route route : volgaPages.get(id)) {
                    if (Arrivals.sameName(route.number(), number)) operator.putIfAbsent(route.id(), route);
                }
            } catch (IOException | JSONException ignored) {
                // Keep the geometry already loaded for other routes and platforms.
            }
        }
        RouteGeometry.Plan line = RouteGeometry.plan(new YandexLine(new ArrayList<>(branches.values()), boarding),
                new ArrayList<>(operator.values()), number);
        if (line.paths().isEmpty() && network != null) line = network.diagram(platforms, number);
        return new FavoriteLine(line);
    }

    private void fitFavoriteView() {
        if (active && !showBoard && mapReady && showFavoriteRoutes.isChecked() && fitFavoritesOnLoad) {
            fitFavoritesOnLoad = false;
            map.evaluateJavascript("fitFavoriteRoutes()", null);
        }
    }

    private static YandexStop loadYandexStop(Stop platform, String cachedId) throws IOException, JSONException {
        return Arrivals.yandexStop(cachedId == null ? Arrivals.findYandexStop(platform) : cachedId);
    }

    private void loadRouteLine(List<Route> prefetched, YandexStop cachedPage) {
        publishRouteLine();
        if (routeLineStarted || !active || showBoard) return;
        geometryReads.cancel();
        routeLineStarted = true;
        routeLineLoading = true;
        int request = ++routeLineRequest;
        Stop selected = stop;
        String number = route;
        String id = yandexIds.get(selected.id());
        if (!online && network != null) {
            applyLine(request, network.diagram(Collections.singletonList(selected), number));
            return;
        }
        geometryReads.execute(() -> {
            YandexLine line = new YandexLine(Collections.emptyList(), Collections.emptySet());
            try {
                YandexStop page = cachedPage != null ? cachedPage : loadYandexStop(selected, id);
                line = Arrivals.yandexRouteLine(page, number);
            } catch (IOException | JSONException ignored) {
                // The ordered stops can still provide a schematic line.
            }
            List<Route> operator = prefetched;
            if (operator == null) {
                try {
                    operator = Arrivals.volgaRoutes(selected);
                } catch (IOException | JSONException ignored) {
                    operator = Collections.emptyList();
                }
            }
            RouteGeometry.Plan plan = RouteGeometry.plan(line, operator, number);
            if (plan.paths().isEmpty() && network != null) {
                plan = network.diagram(Collections.singletonList(selected), number);
            }
            RouteGeometry.Plan response = plan;
            main.post(() -> applyLine(request, response));
        });
    }

    private void applyLine(int request, RouteGeometry.Plan plan) {
        if (isDestroyed() || request != routeLineRequest) return;
        routeLineLoading = false;
        routeGeometry = plan;
        routePaths = encodeRoutePaths(plan.paths());
        approximateRoute = plan.approximate();
        publishRouteLine();
        render();
    }

    private void loadVehicleRoute(long id, String number) {
        if (isDestroyed() || !online || !mapReady || id <= 0 || number == null) return;
        Map<String, List<LiveVehicles.Position>> vehicles = vehiclePositions.get(Source.VOLGA);
        String variant = "v:" + id;
        if (vehicles == null || vehicles.getOrDefault(number, Collections.emptyList()).stream()
                .noneMatch(point -> variant.equals(point.variant())) || !vehicleRouteRequests.add(id)) return;
        List<YandexBranch> branches = new ArrayList<>();
        if (Arrivals.sameName(number, route == null ? "" : route) && routeGeometry != null) {
            branches.addAll(routeGeometry.branches());
        }
        FavoriteLine favorite = favoriteLines.get(number);
        if (favorite != null) {
            for (YandexBranch branch : favorite.plan().branches()) {
                if (branches.stream().noneMatch(known -> known.id().equals(branch.id()))) branches.add(branch);
            }
        }
        workers.execute(() -> {
            RouteGeometry.Track track = new RouteGeometry.Track(variant, Collections.emptyList(), true, "", Collections.emptyList());
            try {
                Route operator = Arrivals.volgaRoute(id);
                if (operator != null && Arrivals.sameName(operator.number(), number)) {
                    track = RouteGeometry.operatorTrack(operator, branches);
                }
            } catch (IOException | JSONException ignored) {
                // An unknown direction must not borrow a different route's shape.
            }
            RouteGeometry.Track result = track;
            main.post(() -> {
                vehicleRouteRequests.remove(id);
                if (isDestroyed() || !mapReady) return;
                map.evaluateJavascript("setVehicleRoute(" + trackJson(result) + ")", null);
            });
        });
    }

    private static JSONArray encodeTracks(List<RouteGeometry.Track> tracks) {
        JSONArray result = new JSONArray();
        for (RouteGeometry.Track track : tracks) result.put(trackJson(track));
        return result;
    }

    private static JSONArray trackJson(RouteGeometry.Track track) {
        return new JSONArray().put(track.variant()).put(encodeRoutePaths(track.paths()))
                .put(track.approximate()).put(track.destination()).put(stopPoints(track.stops()));
    }

    private static JSONArray encodeRoutePaths(List<List<Coordinate>> paths) {
        JSONArray segments = new JSONArray();
        for (List<Coordinate> segment : paths) {
            JSONArray points = new JSONArray();
            for (Coordinate point : segment) {
                try {
                    points.put(new JSONArray().put(point.lat()).put(point.lng()));
                } catch (JSONException ignored) {
                    // Skip a malformed coordinate.
                }
            }
            segments.put(points);
        }
        return segments;
    }

    private static JSONArray stopPoints(List<Coordinate> points) {
        return encodeRoutePaths(Collections.singletonList(points)).optJSONArray(0);
    }

    private void publishRouteLine() {
        if (!mapReady) return;
        JSONArray overlays = new JSONArray();
        boolean favoriteReplacesSelectedLine = false;
        for (Map.Entry<String, List<Stop>> entry : favoriteRouteGroups().entrySet()) {
            String number = entry.getKey();
            Stop platform = entry.getValue().get(0);
            FavoriteLine line = favoriteLines.get(number);
            boolean sameRoute = route != null && Arrivals.sameName(route, number);
            boolean hasFavoritePath = line != null && line.paths().length() > 0;
            boolean useSelectedPath = sameRoute && routePaths.length() > 0
                    && (!hasFavoritePath || line.approximate() && !approximateRoute);
            favoriteReplacesSelectedLine |= useSelectedPath || (sameRoute && hasFavoritePath);
            try {
                overlays.put(new JSONArray().put(number).put(platform.lat()).put(platform.lng())
                        .put(useSelectedPath ? routePaths : hasFavoritePath ? line.paths() : new JSONArray())
                        .put(useSelectedPath ? approximateRoute : !hasFavoritePath || line.approximate())
                        .put(line == null ? new JSONArray() : line.tracks()));
            } catch (JSONException ignored) {
                // Skip an invalid saved platform coordinate.
            }
        }
        Stop highlighted = choosingStop != null ? choosingStop : mapEta != null ? stop : null;
        boolean showSelectedLine = mapEta != null && !favoriteReplacesSelectedLine;
        JSONArray tracks = routeGeometry == null ? new JSONArray() : encodeTracks(routeGeometry.tracks());
        map.evaluateJavascript("setRouteLine(" + routePaths + "," + approximateRoute + ","
                + (highlighted == null ? "null" : Long.toString(highlighted.id())) + ","
                + JSONObject.quote(route == null ? "" : route) + "," + showSelectedLine + "," + tracks
                + "," + (mapEta == null ? "null" : routeGeometry == null ? "[]" : stopPoints(routeGeometry.stops()).toString())
                + ");setFavoriteRoutes(" + overlays + ");setArrivalFocus(" +
                (highlighted == null ? "" : highlighted.lat() + "," + highlighted.lng() + ","
                        + JSONObject.quote(mapEta != null && route != null ? route : ""))
                + ")", null);
    }

    private void openMap() {
        stopLocating();
        showBoard = false;
        syncMapActivity();
        fitFavoritesOnLoad = false;
        queryRequest++;
        main.removeCallbacks(refreshLater);
        board.setVisibility(View.GONE);
        mapScreen.setVisibility(View.VISIBLE);
        if (mapReady) map.post(() -> {
            map.evaluateJavascript("resizeMap()", null);
        });
        showMapTrip(null, null);
        startMapLocation();
        loadFavoriteLines();
        refreshVehicleLayers();
    }

    private void locateOnMap() {
        locationRequested = true;
        fitFavoritesOnLoad = false;
        locate(false);
    }

    private void locate(boolean forWalk) {
        locateForWalk = forWalk;
        if (hasLocationPermission()) {
            requestLeafletLocation(forWalk, !forWalk);
        } else {
            requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION}, LOCATION_PERMISSION_REQUEST);
        }
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grants) {
        super.onRequestPermissionsResult(requestCode, permissions, grants);
        if (requestCode == NOTIFICATION_PERMISSION_REQUEST) {
            ArrivalAlert.Target target = pendingAlert;
            pendingAlert = null;
            if (target != null && grants.length > 0 && grants[0] == PackageManager.PERMISSION_GRANTED) {
                startAlert(target, pendingAlertMinutes);
            } else if (target != null) {
                Toast.makeText(this, "Разрешите уведомления, чтобы получить напоминание.", Toast.LENGTH_LONG).show();
            }
            return;
        }
        if (requestCode != LOCATION_PERMISSION_REQUEST || showBoard != locateForWalk) return;
        if (hasLocationPermission()) {
            requestLeafletLocation(locateForWalk, !locateForWalk);
        } else if (grants.length > 0
                && !shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_COARSE_LOCATION)) {
            showSettingsSheet("Доступ к местоположению", "Разрешите доступ к геопозиции в настройках приложения.",
                    new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", getPackageName(), null)));
        } else {
            Toast.makeText(this, "Для этой кнопки нужен доступ к местоположению.", Toast.LENGTH_LONG).show();
        }
    }

    private boolean hasLocationPermission() {
        return checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
                || checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    private void startMapLocation() {
        if (!showBoard && !mapLocationRunning && hasLocationPermission()) {
            requestLeafletLocation(false, false);
        }
    }

    private void requestLeafletLocation(boolean forWalk, boolean center) {
        if (!active || isDestroyed() || showBoard != forWalk || !hasLocationPermission()) return;
        if (!mapReady) {
            if (forWalk || center) Toast.makeText(this, "Карта ещё загружается.", Toast.LENGTH_SHORT).show();
            return;
        }
        if (forWalk) {
            walkLocationPending = true;
            walkButton.setEnabled(false);
            walkButton.setText("Ищем геопозицию…");
            // WebView must be visible to request a position. The opaque arrivals board covers it.
            mapScreen.setVisibility(View.VISIBLE);
        } else mapLocationRunning = true;
        map.evaluateJavascript("startLeafletLocation(" + ++locationSession + "," + forWalk + "," + center + ")", null);
    }

    private void stopLocating() {
        locationSession++;
        mapLocationRunning = false;
        if (mapReady) map.evaluateJavascript("stopLeafletLocation()", null);
        if (walkLocationPending) {
            walkLocationPending = false;
            walkButton.setText("Успею?");
            walkButton.setEnabled(true);
            if (showBoard) mapScreen.setVisibility(View.GONE);
        }
    }

    private void calculateWalk(Location from, Stop selected, String number) {
        Sheet progress = sheet("Успею?", selected.name() + " · автобус № " + number);
        add(progress.body(), text("Считаем время пешком до остановки…", 16, colors.muted(), false), 0);
        showSheet(progress);
        walkingWorker.execute(() -> {
            WalkingTime.Estimate walk = WalkingTime.toStop(from, selected);
            main.post(() -> {
                if (isDestroyed() || !progress.dialog().isShowing()) return;
                progress.dialog().dismiss();
                if (showBoard && stop.id() == selected.id() && route.equals(number)) {
                    showWalkResult(walk, selected, number);
                }
            });
        });
    }

    private void showWalkResult(WalkingTime.Estimate walk, Stop selected, String number) {
        Sheet sheet = sheet("Успею?", selected.name() + " · автобус № " + number);
        long walkMinutes = (walk.seconds() + 59) / 60;
        LinearLayout estimate = panel(HERO, 19);
        add(estimate, text(walkMinutes == 0 ? "Вы уже у остановки" : "Пешком ≈ " + walkMinutes + " мин",
                24, WHITE, true), 0);
        String detail = walk.meters() < 1_000 ? walk.meters() + " м"
                : String.format(new Locale("ru"), "%.1f км", walk.meters() / 1_000.0);
        if (!walk.routed() && walk.seconds() != 0) detail += " · оценка по расстоянию";
        if (walk.approximateLocation()) detail += " · приблизительная геопозиция";
        add(estimate, text(detail, 14, ARRIVAL_DETAIL, false), 3);
        add(sheet.body(), estimate, 0);

        TextView outcome = text("", 19, colors.ink(), true);
        TextView comparison = text("", 14, colors.muted(), false);
        add(sheet.body(), outcome, 12);
        add(sheet.body(), comparison, 3);
        WalkComparison summary = new WalkComparison(sheet.dialog(), walk.seconds(), outcome, comparison);
        walkComparison = summary;
        sheet.dialog().setOnDismissListener(dialog -> {
            if (walkComparison == summary) walkComparison = null;
        });
        renderWalkComparison(Instant.now());
        if (walk.routed()) {
            Button credit = button("© OpenStreetMap");
            credit.setOnClickListener(view -> external(Uri.parse(WalkingTime.COPYRIGHT)));
            add(sheet.body(), credit, 9);
            Button report = button("Сообщить об ошибке на карте");
            report.setOnClickListener(view -> external(Uri.parse(WalkingTime.REPORT_MAP)));
            add(sheet.body(), report, 5);
        }
        showSheet(sheet);
    }

    private record WalkComparison(Dialog dialog, long walkingSeconds, TextView outcome, TextView source) {}

    private void renderWalkComparison(Instant now) {
        if (walkComparison == null) return;
        Time earliest = null;
        Source provider = null;
        for (Map.Entry<Source, Result> source : results.entrySet()) {
            for (Time arrival : source.getValue().times()) {
                if (arrival.kind() == Arrivals.Kind.PREDICTION && arrival.at().isAfter(now)
                        && (earliest == null || arrival.at().isBefore(earliest.at()))) {
                    earliest = arrival;
                    provider = source.getKey();
                }
            }
        }
        if (earliest == null) {
            walkComparison.outcome().setText(pending > 0 ? "Ждём онлайн-прогноз…" : "Нет онлайн-прогноза для сравнения");
            walkComparison.source().setVisibility(View.GONE);
        } else {
            long margin = Duration.between(now, earliest.at()).getSeconds() - walkComparison.walkingSeconds();
            String outcome = margin >= 60 ? "В запасе ≈ " + margin / 60 + " мин"
                    : margin >= 0 ? "Запас меньше минуты" : "Автобус может уйти раньше";
            walkComparison.outcome().setText(outcome);
            walkComparison.source().setText("Самый ранний прогноз · " + provider.label + " · " + CLOCK.format(earliest.at()));
            walkComparison.source().setVisibility(View.VISIBLE);
        }
    }

    private void chooseAlert() {
        if (ArrivalAlert.isRunning()) {
            boolean current = ArrivalAlert.isTracking(stop, route);
            Sheet sheet = sheet(current ? "Напоминание включено" : "Уже есть напоминание",
                    current ? stop.name() + " · автобус № " + route
                            : "Можно получать напоминание об одном автобусе за раз.");
            if (!current) {
                Button replace = button("Напоминать об этом автобусе", HERO, WHITE);
                replace.setOnClickListener(view -> {
                    sheet.dialog().dismiss();
                    chooseAlertThreshold();
                });
                addSheetAction(sheet, replace);
            }
            Button disable = button("Отключить напоминание", colors.dangerPale(), colors.danger());
            disable.setOnClickListener(view -> {
                sheet.dialog().dismiss();
                stopService(new Intent(this, ArrivalAlert.class));
                main.postDelayed(this::render, 250);
            });
            addSheetAction(sheet, disable);
            showSheet(sheet);
        } else {
            chooseAlertThreshold();
        }
    }

    private void chooseAlertThreshold() {
        ArrivalAlert.Target target = new ArrivalAlert.Target(stop, route);
        Sheet sheet = sheet("Напомнить о прибытии", stop.name() + " · автобус № " + route);
        add(sheet.body(), text("За сколько минут предупредить?", 15, colors.ink(), true), 0);
        LinearLayout options = row();
        add(sheet.body(), options, 8);
        for (int minutes : new int[]{3, 5, 10}) {
            Button choice = button("За " + minutes + " мин", minutes == 5 ? HERO : colors.pale(),
                    minutes == 5 ? WHITE : colors.accent());
            choice.setOnClickListener(view -> {
                sheet.dialog().dismiss();
                if (Build.VERSION.SDK_INT >= 33
                        && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                    pendingAlert = target;
                    pendingAlertMinutes = minutes;
                    requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS},
                            NOTIFICATION_PERMISSION_REQUEST);
                } else {
                    startAlert(target, minutes);
                }
            });
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, -2, 1);
            if (minutes != 3) params.setMarginStart(dp(6));
            choice.setPadding(dp(4), dp(5), dp(4), dp(5));
            options.addView(choice, params);
        }
        add(sheet.body(), text("Напоминание работает по онлайн-прогнозу до 45 минут.", 13, colors.muted(), false), 9);
        showSheet(sheet);
    }

    private void startAlert(ArrivalAlert.Target target, int minutes) {
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (!manager.areNotificationsEnabled()) {
            Toast.makeText(this, "Включите уведомления для приложения в настройках Android.", Toast.LENGTH_LONG).show();
            return;
        }
        try {
            startForegroundService(ArrivalAlert.startIntent(this, target, minutes));
            main.postDelayed(this::render, 500);
        } catch (IllegalStateException | SecurityException unavailable) {
            Toast.makeText(this, "Не удалось запустить напоминание.", Toast.LENGTH_LONG).show();
        }
    }

    private void openLocationSettings(Intent intent) {
        try {
            startActivity(intent);
        } catch (ActivityNotFoundException unavailable) {
            Toast.makeText(this, "Откройте настройки телефона.", Toast.LENGTH_LONG).show();
        }
    }

    @Override public void onBackPressed() {
        if (showBoard) openMap();
        else if (mapEta != null && stop != null) chooseRoute(stop);
        else if (routePanel.getVisibility() == View.VISIBLE) closeRoutePanel();
        else super.onBackPressed();
    }

    private boolean hasArrivalScreen() {
        return showBoard || mapEta != null;
    }

    private void refresh(List<Route> prefetched) {
        if (!hasArrivalScreen() || !active) return;
        main.removeCallbacks(refreshLater);
        forecastReads.cancel();
        final int request = ++queryRequest;
        final Stop selected = stop;
        final String number = route;
        final String cachedYandex = yandexIds.get(selected.id());
        if (!online) {
            pending = 0;
            results.clear();
            loadSavedTimes(selected, number, request);
            main.postDelayed(refreshLater, 60_000);
            render();
            return;
        }
        loadSavedTimes(selected, number, request);
        Map<Source, Map<String, Result>> preview = new EnumMap<>(Source.class);
        cachedBoardAt = forecastCache.restore(selected.id(), number, preview, System.currentTimeMillis());
        results.clear();
        preview.forEach((source, forecasts) -> results.put(source, forecasts.get(number)));
        pending = prefetched == null ? 3 : 2;
        if (prefetched != null) results.put(Source.VOLGA, Arrivals.volga(prefetched, number, Instant.now()));
        render();

        if (prefetched == null) {
            forecastReads.execute(() -> {
                Result result;
                try {
                    result = Arrivals.volga(Arrivals.volgaRoutes(selected), number, Instant.now());
                } catch (IOException | JSONException failure) {
                    result = Arrivals.unavailable("Не удалось загрузить прогноз");
                }
                deliver(request, Source.VOLGA, result, null);
            });
        }

        forecastReads.execute(() -> {
            Result result;
            String match = cachedYandex;
            try {
                if (match == null) match = Arrivals.findYandexStop(selected);
                YandexStop page = Arrivals.yandexStop(match);
                Instant now = Instant.now();
                result = page.forecast(number, now);
                schedules.rememberYandex(selected.id(), number, page, now);
            } catch (IOException | JSONException failure) {
                result = Arrivals.unavailable("Не удалось загрузить карточку остановки");
            }
            deliver(request, Source.YANDEX, result, match);
        });

        forecastReads.execute(() -> {
            Result result;
            try {
                result = bustime.fetch(selected, number);
            } catch (IOException | JSONException failure) {
                result = Arrivals.unavailable("Не удалось загрузить прогноз Bustime");
            }
            deliver(request, Source.BUSTIME, result, null);
        });
    }

    private void deliver(int request, Source source, Result result, String matchedStop) {
        main.post(() -> {
            if (isDestroyed() || request != queryRequest || !hasArrivalScreen()) return;
            if (source == Source.YANDEX && network != null && result != null) {
                readPlanned(stop, route, request);
            }
            if (matchedStop != null && !matchedStop.isEmpty()) yandexIds.put(stop.id(), matchedStop);
            results.put(source, result);
            forecastCache.put(stop.id(), route, source, result, System.currentTimeMillis());
            if (--pending == 0) {
                lastRefresh = System.currentTimeMillis();
                if (active) main.postDelayed(refreshLater, 60_000);
            }
            render();
        });
    }

    private void render() {
        renderRouteComparison(Instant.now());
        if (!hasArrivalScreen()) return;
        Instant now = Instant.now();
        scheduledBoard = !online || (pending == 0 && planned != null
                && results.values().stream().noneMatch(result -> nextArrival(result, now) != null));
        if (!showBoard) {
            Map<Source, Time> nearest = new EnumMap<>(Source.class);
            for (Map.Entry<Source, Result> source : results.entrySet()) {
                Time time = nextArrival(source.getValue(), now);
                if (time != null) nearest.put(source.getKey(), time);
            }
            if (scheduledBoard) {
                nearest.clear();
                for (Source source : Source.values()) {
                    Time departure = nextArrival(LayerSchedule.effective(savedPlans, source, now), now);
                    if (departure != null) nearest.put(source, departure);
                }
            }
            mapEta.setText(scheduledBoard ? plannedEta(nearest, now) : etaText(nearest, now));
            Time operator = nearest.get(Source.VOLGA);
            Time yandex = nearest.get(Source.YANDEX);
            Time direction = operator != null && !operator.direction().isEmpty() ? operator : yandex;
            showPlatformDetail(direction == null || direction.direction().isEmpty()
                    ? stop.address() : "В сторону «" + direction.direction() + "»");
            String status = routeLineLoading ? "Загружаем линию маршрута…"
                    : routePaths.length() == 0 ? "Линия маршрута недоступна"
                    : approximateRoute ? "Пунктир — схема маршрута" : "";
            if (scheduledBoard && planned != null && nearest.isEmpty()) status = planned.status();
            else if (scheduledBoard) {
                boolean usesShared = nearest.keySet().stream().anyMatch(provider -> provider != Source.VOLGA
                        && nextArrival(savedPlans.get(provider), now) == null);
                status = usesShared ? "По плану · пробелы заполнены по Волге" : "По расписанию";
            }
            if (pending > 0 && cachedBoardAt != 0 && online) status = cacheLabel(cachedBoardAt);
            routePanelStatus.setText(status);
            routePanelStatus.setVisibility(status.isEmpty() ? View.GONE : View.VISIBLE);
            return;
        }
        setChanged(updateInfo, scheduledBoard ? (online ? "Плановое время" : "Офлайн · по плану") : pending > 0 ? (cachedBoardAt == 0 ? "Обновляем…" : cacheLabel(cachedBoardAt))
                : lastRefresh == 0 ? "Загружаем табло"
                : "Обновлено в " + CLOCK.format(Instant.ofEpochMilli(lastRefresh)));
        refreshButton.setEnabled(pending == 0);
        walkButton.setEnabled(!scheduledBoard && !walkLocationPending);
        alertButton.setEnabled(!scheduledBoard || ArrivalAlert.isTracking(stop, route));
        setChanged(alertButton, ArrivalAlert.isTracking(stop, route) ? "Напоминание включено" : "Напомнить");
        renderWalkComparison(now);
        for (Source source : Source.values()) {
            renderSource(source, now);
        }
    }

    private void renderSource(Source source, Instant now) {
        SourceCard card = cards.get(source);
        Result result = results.get(source);
        String heading = source.label;
        if (scheduledBoard) {
            result = LayerSchedule.effective(savedPlans, source, now);
            if (result == null) result = planned;
            if (source != Source.VOLGA && result == planned) {
                heading += nextArrival(planned, now) != null ? " · план Волги" : " · офлайн";
            }
            else if (source == Source.BUSTIME) heading += " · с конечной";
            else heading += " · по плану";
        }
        setChanged(sourceHeadings.get(source), heading);
        List<Time> upcoming = new ArrayList<>();
        if (result != null) {
            for (Time arrival : result.times()) {
                if (arrival.at().isAfter(now)) {
                    upcoming.add(arrival);
                    if (upcoming.size() == MAX_VISIBLE_ARRIVALS) break;
                }
            }
        }

        boolean hasArrivals = !upcoming.isEmpty();
        boolean hasLater = upcoming.size() > 1;
        boolean showLater = hasLater && expanded.contains(source);
        card.status().setVisibility(hasArrivals ? View.GONE : View.VISIBLE);
        card.arrivals().setVisibility(hasArrivals ? View.VISIBLE : View.GONE);
        card.toggle().setVisibility(hasLater ? View.VISIBLE : View.GONE);

        if (!hasArrivals) {
            setChanged(card.status(), result == null ? "Загрузка…" : result.status());
            return;
        }

        for (int i = 0; i < card.rows().size(); i++) {
            ArrivalRow row = card.rows().get(i);
            boolean visible = i < upcoming.size() && (i == 0 || showLater);
            row.container().setVisibility(visible ? View.VISIBLE : View.GONE);
            if (visible) renderArrival(row, upcoming.get(i), now);
        }
        if (hasLater) {
            setButtonIcon(card.toggle(), showLater ? R.drawable.ic_list_chevron_up : R.drawable.ic_list_chevron,
                    colors.accent());
            card.toggle().setContentDescription((showLater ? "Свернуть список" : "Показать остальные автобусы")
                    + ", " + source.label);
        }
    }

    private static void setChanged(TextView view, String text) {
        if (!text.contentEquals(view.getText())) view.setText(text);
    }

    private static void renderArrival(ArrivalRow row, Time arrival, Instant now) {
        setChanged(row.waiting(), waitLabel(arrival, now));
        setChanged(row.clock(), CLOCK.format(arrival.at()));
        int color = arrival.kind() == Arrivals.Kind.PREDICTION ? LIVE_TIME : WHITE;
        if (row.waiting().getCurrentTextColor() != color) row.waiting().setTextColor(color);
        if (row.clock().getCurrentTextColor() != color) row.clock().setTextColor(color);
        boolean tomorrow = !arrival.at().atZone(Timetable.TVER).toLocalDate()
                .equals(now.atZone(Timetable.TVER).toLocalDate());
        setChanged(row.detail(), (tomorrow ? "Завтра · " : "") + arrival.kind().label
                + (arrival.direction().isEmpty() ? "" : " · " + arrival.direction()));
    }

    private static String waitLabel(Time arrival, Instant now) {
        long seconds = arrival.at().getEpochSecond() - now.getEpochSecond();
        long minutes = (seconds + 59) / 60;
        return seconds < 60 ? "<1 мин" : minutes + " мин";
    }

    private record SourceCard(TextView status, LinearLayout arrivals, List<ArrivalRow> rows, Button toggle) {}
    private record ArrivalRow(LinearLayout container, TextView waiting, TextView clock, TextView detail) {}

    private void external(Uri uri) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, uri));
        } catch (ActivityNotFoundException ignored) {
            // Attribution remains visible on the map.
        }
    }

    private LinearLayout column() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    private LinearLayout row() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.HORIZONTAL);
        layout.setGravity(Gravity.CENTER_VERTICAL);
        return layout;
    }

    private LinearLayout panel(int color, int radius) {
        LinearLayout panel = column();
        panel.setBackground(shape(color, radius));
        panel.setPadding(dp(16), dp(14), dp(16), dp(15));
        return panel;
    }

    private TextView text(String label, int size, int color, boolean bold) {
        TextView view = new TextView(this);
        view.setText(label);
        view.setTextColor(color);
        view.setTextSize(textSize(size));
        if (bold) view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return view;
    }

    private void markHeading(TextView view) {
        if (Build.VERSION.SDK_INT >= 28) view.setAccessibilityHeading(true);
    }

    private Button button(String label) {
        return button(label, colors.pale(), colors.accent());
    }

    private Button button(String label, int background, int foreground) {
        Button button = new Button(this, null, android.R.attr.borderlessButtonStyle);
        button.setText(label);
        button.setAllCaps(false);
        button.setTextSize(textSize(14));
        button.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        button.setTextColor(foreground);
        button.setMinHeight(touchSize());
        button.setMinimumWidth(touchSize());
        button.setPadding(dp(13), dp(7), dp(13), dp(7));
        int ripple = foreground == WHITE ? 0x26FFFFFF : 0x260A624A;
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(ripple), shape(background, 15), null));
        return button;
    }

    private Button iconButton(int icon, String description, int background, int foreground) {
        Button button = button("", background, foreground);
        button.setContentDescription(description);
        setButtonIcon(button, icon, foreground);
        Drawable drawable = button.getCompoundDrawablesRelative()[0];
        int horizontalPadding = Math.max(0, (touchSize() - drawable.getBounds().width()) / 2);
        button.setPadding(horizontalPadding, 0, horizontalPadding, 0);
        return button;
    }

    private void setButtonIcon(Button button, int resource, int tint) {
        setButtonIcon(button, resource, tint, false);
    }

    private void setButtonIcon(Button button, int resource, int tint, boolean atEnd) {
        if (Integer.valueOf(resource).equals(button.getTag())) return;
        Drawable icon = getDrawable(resource).mutate();
        icon.setTint(tint);
        button.setCompoundDrawablePadding(dp(6));
        icon.setBounds(0, 0, Math.round(icon.getIntrinsicWidth() * layoutScale),
                Math.round(icon.getIntrinsicHeight() * layoutScale));
        button.setCompoundDrawablesRelative(atEnd ? null : icon, null, atEnd ? icon : null, null);
        button.setTag(resource);
    }

    private GradientDrawable shape(int color, int radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(radius));
        return shape;
    }

    private GradientDrawable outlined(int color, int radius) {
        GradientDrawable background = shape(color, radius);
        background.setStroke(dp(1), colors.border());
        return background;
    }

    private void add(LinearLayout parent, View child, int top) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(top);
        parent.addView(child, params);
    }

    private float textSize(int size) {
        return Math.max(Math.min(size, 12), size * layoutScale);
    }

    private int touchSize() {
        return Math.round(48 * getResources().getDisplayMetrics().density);
    }

    private int dp(int value) {
        return Math.round(value * layoutScale * getResources().getDisplayMetrics().density);
    }
}

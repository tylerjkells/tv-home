package com.mihir.tvhome;

import android.animation.ArgbEvaluator;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.ContentUris;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.tv.TvContract;
import android.media.tv.TvInputInfo;
import android.media.tv.TvInputManager;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.CalendarContract;
import android.provider.Settings;
import android.text.SpannableString;
import android.text.SpannableStringBuilder;
import android.text.TextUtils;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.text.style.TypefaceSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.OvershootInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.TextView;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;

/**
 * Apple TV style home screen: clock top-left, pills top-right, the focused dock app's name over an
 * ambient glow, a dock of pinned apps, and every other app in a grid that scrolls up on Down.
 * Plain framework views only (no AndroidX), no network, no background work.
 */
public class MainActivity extends Activity {

    // Hidden apps, Live TV and grid width come from res/values/config.xml. The dock starts from
    // config.xml too, then follows whatever was arranged on the TV (long-press OK on an app).
    private final List<String> dockPkgs = new ArrayList<>();
    private String configDock;
    static final int MAX_DOCK = 8;
    private final Set<String> hidden = new HashSet<>();
    private String liveTvPkg, inputPickerPkg;
    private int cols;

    static final class App {
        String pkg, label;
        ComponentName component;
        Drawable art;
        boolean isBanner;
        int color;
    }

    private final Map<String, Integer> colorCache = new HashMap<>();
    private final List<View> dockCards = new ArrayList<>();
    private final List<View> gridCards = new ArrayList<>();
    private final List<View> pills = new ArrayList<>();

    private HomeScrollView scroll;
    private LinearLayout content, dockRow;
    private FrameLayout hero;
    private LinearLayout grid;
    private View glow;
    private ImageView wallBack, wallFront;
    private View gridShade;
    private String[] wallpapers = new String[0];
    private long wallChangedAt;
    private String look = Sky.DAY;  // the wallpaper look for where the sun is now
    private String testLook;        // preview override sent over ADB (test_look), or null
    private int testWeather = -1;   // preview override sent over ADB (test_weather), or -1
    private int weatherCode = -1;   // the weather now, from the forecast
    private WeatherEffects weatherFx;
    // Smart idle: after a while untouched on the home screen only the photo and a big clock stay.
    private FrameLayout idleLayer;
    private View idleDim;
    private LinearLayout idleText;
    private TextView idleClock, idleAmPm, idleDate, idleWeather;
    private boolean idle;
    private long lastInputAt = SystemClock.uptimeMillis();
    private int swallowUp = -1;     // the key that woke the screen: its release does nothing either
    private final Runnable idleCheck = this::checkIdle;
    private final Runnable driftIdle = this::driftIdleText;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private static final long UPDATE_POLL_MS = 30 * 60_000L;
    /**
     * While the home sits untouched (or in Smart idle), look for updates every half hour, so a change
     * pushed from your phone lands without pressing anything. It never restarts the home under you.
     */
    private final Runnable pollUpdates = new Runnable() {
        @Override
        public void run() {
            if (idle || SystemClock.uptimeMillis() - lastInputAt > 10 * 60_000L) checkForUpdate();
            handler.postDelayed(this, UPDATE_POLL_MS);
        }
    };
    private final Runnable rotateWallpaper = this::nextWallpaper;
    private TextView greeting, clock, ampm, date, title, wifiPill, appsLabel, weatherLine;
    private LinearLayout eventsBox, infoBlock, pillRow;
    private long appliedSettings;   // the settings change the home last took in
    // Now playing: a mini player under the top-right buttons while music plays, big in Smart idle.
    private NowPlaying nowPlaying;
    private MediaController npController;
    private long npPlayedAt;
    private LinearLayout npCard, npIdle;
    private ImageView npArt, npIdleArt;
    private TextView npTitle, npArtist, npPlay, npIdleTitle, npIdleArtist;
    private final List<View> npButtons = new ArrayList<>();
    private boolean resumed;
    private long weatherFetchedAt;
    private final Runnable refreshWeather = this::fetchWeather;
    static final long WEATHER_INTERVAL_MS = 30 * 60 * 1000;
    static final long DAY_MS = 24 * 60 * 60 * 1000;
    private int glowColor = 0xFF3A3A3A;
    private ValueAnimator glowAnim;
    private int lastFocusedId = View.NO_ID;
    private boolean firstShow = true;
    private int packageSeq;
    private PopupWindow popup;
    private View movingCard; // dock card being moved with Left/Right, or null

    private final BroadcastReceiver tick = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) { updateClock(); updateWifi(); updateEvents(); updateSky(); }
    };
    private final BroadcastReceiver packages = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) { buildApps(); }
    };

    // ---------------------------------------------------------------- lifecycle

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        loadDock();
        takeEspnLogin(getIntent());
        hidden.addAll(Arrays.asList(getResources().getStringArray(R.array.hidden_apps)));
        hidden.add(getPackageName());
        liveTvPkg = getString(R.string.live_tv_package);
        inputPickerPkg = getString(R.string.input_picker_package);
        cols = getResources().getInteger(R.integer.columns);
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
        appliedSettings = Home.prefs(this).getLong("settings_changed", 0);
        nowPlaying = new NowPlaying(this, this::showNowPlaying);
        noteUpdated();
        setContentView(buildUi());
        buildApps();
        updateSky();
        takeTestIntent(getIntent());
        // Show the last forecast straight away (if it's from the last 3 hours) while a fresh one loads.
        android.content.SharedPreferences prefs = getPreferences(MODE_PRIVATE);
        String cached = prefs.getString("weather", null);
        long cachedAt = prefs.getLong("weather_at", 0);
        if (cached != null && System.currentTimeMillis() - cachedAt < 3 * 60 * 60 * 1000 && showWeather(cached)) {
            weatherFetchedAt = cachedAt;
        }

        IntentFilter pf = new IntentFilter();
        pf.addAction(Intent.ACTION_PACKAGE_ADDED);
        pf.addAction(Intent.ACTION_PACKAGE_REMOVED);
        pf.addAction(Intent.ACTION_PACKAGE_CHANGED);
        pf.addDataScheme("package");
        registerReceiver(packages, pf, RECEIVER_NOT_EXPORTED);
    }

    @Override
    protected void onResume() {
        super.onResume();
        IntentFilter tf = new IntentFilter(Intent.ACTION_TIME_TICK);
        tf.addAction(Intent.ACTION_TIME_CHANGED);
        tf.addAction(Intent.ACTION_TIMEZONE_CHANGED);
        tf.addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION);
        tf.addAction(android.net.ConnectivityManager.CONNECTIVITY_ACTION);
        registerReceiver(tick, tf, RECEIVER_NOT_EXPORTED);
        resumed = true;
        long changed = Home.prefs(this).getLong("settings_changed", 0);
        if (changed > appliedSettings) {
            appliedSettings = changed;
            applySettings();
        }
        if (Home.nowPlaying(this)) nowPlaying.start(); else showNowPlaying(null);
        checkForUpdate();
        handler.removeCallbacks(pollUpdates);
        handler.postDelayed(pollUpdates, UPDATE_POLL_MS);
        FantasyService.setHomeShowing(true);
        FantasyService.sync(this);
        updateClock();
        updateWifi();
        updateEvents();
        updateSky();
        applyWeatherFx();
        lastInputAt = SystemClock.uptimeMillis();
        scheduleIdle();
        long weatherAge = System.currentTimeMillis() - weatherFetchedAt;
        if (weatherAge >= WEATHER_INTERVAL_MS) fetchWeather();
        else scheduleWeather(WEATHER_INTERVAL_MS - weatherAge);
        View last = lastFocusedId == View.NO_ID ? null : findViewById(lastFocusedId);
        if (last == null && !dockCards.isEmpty()) last = dockCards.get(0);
        if (last != null) last.requestFocus();
        // Catch installs/removals that happened while another app was in front.
        if (getPackageManager().getChangedPackages(packageSeq) != null) buildApps();
        if (firstShow) { firstShow = false; playEntrance(); }
        // New photo on return if the current one has been up for the full interval.
        if (wallChangedAt == 0 || SystemClock.elapsedRealtime() - wallChangedAt >= wallpaperInterval()) nextWallpaper();
        else scheduleWallpaper(wallpaperInterval() - (SystemClock.elapsedRealtime() - wallChangedAt));
    }

    @Override
    protected void onPause() {
        super.onPause();
        resumed = false;
        FantasyService.setHomeShowing(false);
        handler.removeCallbacks(rotateWallpaper);
        handler.removeCallbacks(refreshWeather);
        handler.removeCallbacks(idleCheck);
        handler.removeCallbacks(pollUpdates);
        weatherFx.stop();
        nowPlaying.stop();
        if (idle) exitIdle(false);
        unregisterReceiver(tick);
        stopMoving();
        if (popup != null) popup.dismiss();
    }

    @Override
    protected void onDestroy() {
        unregisterReceiver(packages);
        super.onDestroy();
    }

    /** build-and-install.sh sends the ESPN login (from the git-ignored espn.local) as extras on a launch intent. */
    private void takeEspnLogin(Intent intent) {
        if (intent == null || !intent.hasExtra("espn_s2")) return;
        FantasyService.saveEspnLogin(this, intent.getStringExtra("espn_league"),
                intent.getStringExtra("espn_s2"), intent.getStringExtra("espn_swid"));
        intent.removeExtra("espn_s2");
        intent.removeExtra("espn_swid");
    }

    /**
     * Previews over ADB without waiting for the real thing, for example
     *   adb shell am start -n com.mihir.tvhome/.MainActivity --es test_look night --ei test_weather 61
     * test_look: day, golden, blue or night ("" follows the sun again); test_weather: a WMO weather
     * code (-1 follows the real weather again); test_idle: true starts Smart idle straight away.
     */
    private void takeTestIntent(Intent intent) {
        if (intent == null) return;
        if (intent.hasExtra("test_look")) {
            String l = intent.getStringExtra("test_look");
            testLook = l == null || l.isEmpty() ? null : l;
            updateSky();
            intent.removeExtra("test_look");
        }
        if (intent.hasExtra("test_weather")) {
            testWeather = intent.getIntExtra("test_weather", -1);
            applyWeatherFx();
            intent.removeExtra("test_weather");
        }
        if (intent.getBooleanExtra("test_idle", false)) {
            intent.removeExtra("test_idle");
            handler.postDelayed(() -> { if (resumed && !idle) enterIdle(); }, 1000);
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        takeEspnLogin(intent);
        takeTestIntent(intent);
        checkForUpdate();
        // Home settings > Guest Wi-Fi > Show the code.
        if (intent.getBooleanExtra("guest_wifi", false)) {
            intent.removeExtra("guest_wifi");
            handler.postDelayed(() -> { if (resumed) showGuestWifi(); }, 400);
        }
        // Home pressed while already home: jump back to the first dock app.
        stopMoving();
        if (popup != null) popup.dismiss();
        if (!dockCards.isEmpty()) dockCards.get(0).requestFocus();
        scroll.smoothScrollTo(0, 0);
    }

    @Override
    public void onBackPressed() {
        // Home has nowhere to go back to; Back from the grid returns to the dock.
        if (scroll.getScrollY() > 0 && !dockCards.isEmpty()) dockCards.get(0).requestFocus();
    }

    // ---------------------------------------------------------------- layout

    private View buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        // Wallpaper: two stacked layers so a new photo can crossfade in over the old one.
        wallBack = wallpaperLayer();
        wallFront = wallpaperLayer();
        root.addView(wallBack, new FrameLayout.LayoutParams(-1, -1));
        root.addView(wallFront, new FrameLayout.LayoutParams(-1, -1));
        // Scrim: darker at the top (clock, pills) and bottom (dock) so text stays readable.
        View scrim = new View(this);
        scrim.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xB3000000, 0x40000000, 0x26000000, 0x8C000000, 0xE6000000}));
        root.addView(scrim, new FrameLayout.LayoutParams(-1, -1));
        weatherFx = new WeatherEffects(this);
        root.addView(weatherFx, new FrameLayout.LayoutParams(-1, -1));
        gridShade = new View(this);
        gridShade.setBackgroundColor(0xB3000000);
        gridShade.setAlpha(0f);
        root.addView(gridShade, new FrameLayout.LayoutParams(-1, -1));
        try {
            wallpapers = getAssets().list("wallpapers");
        } catch (java.io.IOException ignored) { }

        glow = new View(this);
        root.addView(glow, new FrameLayout.LayoutParams(-1, -1));
        setGlow(glowColor);

        scroll = new HomeScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        scroll.setFillViewport(true);
        root.addView(scroll, new FrameLayout.LayoutParams(-1, -1));

        content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setClipChildren(false);
        content.setClipToPadding(false);
        scroll.addView(content, new FrameLayout.LayoutParams(-1, -2));

        // Hero: exactly one screen tall, header on top, title + dock at the bottom.
        hero = new FrameLayout(this);
        hero.setClipChildren(false);
        int screenH = getResources().getDisplayMetrics().heightPixels;
        content.addView(hero, new LinearLayout.LayoutParams(-1, screenH));

        hero.addView(buildHeader(), lp(-1, -2, Gravity.TOP, dp(48), dp(36), dp(48), 0));

        LinearLayout bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.VERTICAL);
        bottom.setClipChildren(false);
        bottom.setClipToPadding(false);
        hero.addView(bottom, lp(-1, -2, Gravity.BOTTOM, dp(48), 0, dp(48), dp(30)));

        title = text(34, "sans-serif-light", Color.WHITE);
        title.setShadowLayer(dp(18), 0, 0, 0x66000000);
        title.setSingleLine(true);
        bottom.addView(title, new LinearLayout.LayoutParams(-2, -2));
        ((LinearLayout.LayoutParams) title.getLayoutParams()).setMargins(dp(8), 0, 0, dp(14));

        dockRow = new LinearLayout(this);
        dockRow.setOrientation(LinearLayout.HORIZONTAL);
        dockRow.setGravity(Gravity.CENTER);
        dockRow.setClipChildren(false);
        dockRow.setClipToPadding(false);
        dockRow.setPadding(dp(20), dp(22), dp(20), dp(22));
        GradientDrawable band = new GradientDrawable();
        band.setCornerRadius(dp(26));
        band.setColor(0x1FFFFFFF);
        band.setStroke(dp(1), 0x14FFFFFF);
        dockRow.setBackground(band);
        bottom.addView(dockRow, new LinearLayout.LayoutParams(-1, -2));

        appsLabel = text(11, "sans-serif-medium", 0x99FFFFFF);
        appsLabel.setText("ALL APPS");
        appsLabel.setLetterSpacing(0.22f);
        content.addView(appsLabel, llp(-2, -2, dp(68), dp(8), 0, dp(18)));

        grid = new LinearLayout(this);
        grid.setOrientation(LinearLayout.VERTICAL);
        grid.setClipChildren(false);
        grid.setClipToPadding(false);
        content.addView(grid, llp(-1, -2, dp(68), 0, dp(68), dp(160)));
        root.addView(buildIdleLayer(), new FrameLayout.LayoutParams(-1, -1));
        return root;
    }

    private View buildHeader() {
        FrameLayout header = new FrameLayout(this);
        header.setClipChildren(false);

        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);
        greeting = text(10, "sans-serif-medium", 0xB3FFFFFF);
        greeting.setLetterSpacing(0.25f);
        greeting.setSingleLine(true);
        greeting.setPadding(0, 0, dp(16), 0);
        left.addView(greeting);

        LinearLayout clockRow = new LinearLayout(this);
        clockRow.setGravity(Gravity.BOTTOM);
        clock = text(54, "sans-serif-thin", Color.WHITE);
        clock.setIncludeFontPadding(false);
        clockRow.addView(clock);
        ampm = text(12, "sans-serif-light", 0xCCFFFFFF);
        clockRow.addView(ampm, llp(-2, -2, dp(6), 0, 0, dp(8)));
        left.addView(clockRow, llp(-2, -2, 0, dp(2), 0, dp(2)));

        date = text(10, "sans-serif-medium", 0x99FFFFFF);
        date.setSingleLine(true);
        date.setPadding(0, 0, dp(16), 0); // letterSpacing is not counted in the measured width
        date.setLetterSpacing(0.22f);
        left.addView(date);

        weatherLine = text(12, "sans-serif", 0xF2FFFFFF);
        weatherLine.setSingleLine(true);
        weatherLine.setVisibility(View.GONE);
        left.addView(weatherLine, llp(-2, -2, 0, dp(14), 0, 0));
        eventsBox = new LinearLayout(this);
        eventsBox.setOrientation(LinearLayout.VERTICAL);
        left.addView(eventsBox, llp(-1, -2, 0, dp(8), 0, 0));
        TextView hint = text(10, "sans-serif-medium", 0x99FFFFFF);
        hint.setText("OK  ·  HOME SETTINGS");
        hint.setLetterSpacing(0.18f);
        hint.setVisibility(View.GONE);
        left.addView(hint, llp(-2, -2, 0, dp(10), 0, 0));
        for (TextView t : new TextView[]{greeting, clock, ampm, date, weatherLine, hint}) t.setShadowLayer(dp(10), 0, dp(1), 0xB3000000);

        // The whole block takes focus (Left from the top-right buttons); OK opens Home settings.
        infoBlock = left;
        left.setId(View.generateViewId());
        left.setFocusable(true);
        left.setPadding(dp(14), dp(10), dp(14), dp(12));
        GradientDrawable infoBg = new GradientDrawable();
        infoBg.setCornerRadius(dp(18));
        left.setBackground(infoBg);
        left.setOnClickListener(v -> openSettings(null));
        left.setOnFocusChangeListener((v, has) -> {
            infoBg.setColor(has ? 0x47000000 : Color.TRANSPARENT);
            infoBg.setStroke(dp(1), has ? 0x40FFFFFF : Color.TRANSPARENT);
            hint.setVisibility(has ? View.VISIBLE : View.GONE);
            if (has) { lastFocusedId = v.getId(); scroll.smoothScrollTo(0, 0); fadeGlow(1f); }
        });
        // Pull the padding back out so the text stays where it was.
        FrameLayout.LayoutParams leftLp = new FrameLayout.LayoutParams(dp(448), -2, Gravity.START | Gravity.TOP);
        leftLp.setMargins(-dp(14), -dp(10), 0, 0);
        header.addView(left, leftLp);

        LinearLayout right = new LinearLayout(this);
        right.setOrientation(LinearLayout.VERTICAL);
        right.setGravity(Gravity.END);
        right.setClipChildren(false);
        pillRow = new LinearLayout(this);
        pillRow.setGravity(Gravity.CENTER_VERTICAL);
        pillRow.setClipChildren(false);
        right.addView(pillRow);
        right.addView(buildNowPlaying(), llp(dp(330), -2, 0, dp(18), 0, 0));
        header.addView(right, new FrameLayout.LayoutParams(-2, -2, Gravity.END | Gravity.TOP));
        buildPills();
        return header;
    }

    /** The top-right buttons: the quick buttons picked in Home settings, Update when there is one, and Settings. */
    private void buildPills() {
        pillRow.removeAllViews();
        pills.clear();
        wifiPill = null;
        if (Home.quickButton(this, "inputs")) addPill(pill("Inputs", "⇥"), this::showInputs);
        if (Home.quickButton(this, "wifi")) {
            wifiPill = pill("Wi-Fi", "◉");
            addPill(wifiPill, v -> launch(new Intent(Settings.ACTION_WIFI_SETTINGS)));
        }
        if (Home.quickButton(this, "guest")) addPill(pill("Guest Wi-Fi", "▣"), v -> showGuestWifi());
        if (Home.quickButton(this, "sleep")) addPill(pill("Sleep timer", "◷"), v -> sleepTimer());
        if (Home.quickButton(this, "picture")) addPill(pill("Picture", "◐"), v -> launch(new Intent(Settings.ACTION_DISPLAY_SETTINGS)));
        if (Home.quickButton(this, "screensaver")) addPill(pill("Screensaver", "✦"), v -> screensaver());
        String update = Updater.available(this);
        if (update != null) addPill(pill("Update", "↑"), v -> openSettings("updates"));
        addPill(pill("Settings", "⚙"), v -> openSettings(null));
        updateWifi();
        if (scroll != null) wireFocus();
    }

    private void addPill(TextView p, View.OnClickListener click) {
        p.setOnClickListener(click);
        pillRow.addView(p, llp(-2, dp(30), dp(8), 0, 0, 0));
        pills.add(p);
    }

    private void openSettings(String section) {
        startActivity(new Intent(this, SettingsActivity.class).putExtra("section", section));
    }

    /** Sony's sleep timer, as if the remote's Sleep button was pressed: each press adds time. */
    private void sleepTimer() {
        try {
            sendBroadcast(new Intent("com.sony.dtv.action.timers.sleeptimer").setComponent(
                    new ComponentName("com.sony.dtv.timers", "com.sony.dtv.timers.receiver.SleepKeyReceiver")));
        } catch (RuntimeException e) {
            openPackage("com.sony.dtv.timers");
        }
    }

    /** The TV's screensaver (Sony's Living Decor), now. */
    private void screensaver() {
        if (isInstalled("com.sony.dtv.livingfit")) openPackage("com.sony.dtv.livingfit");
        else launch(new Intent(Settings.ACTION_DREAM_SETTINGS));
    }

    /**
     * The guest Wi-Fi card: a code phones join from with their camera, with the network and password
     * beside it for anyone who'd rather type. Back or OK closes it.
     */
    private void showGuestWifi() {
        if (popup != null) popup.dismiss();
        View from = getCurrentFocus();
        boolean ready = GuestWifi.ready(this);

        LinearLayout card = new LinearLayout(this);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setPadding(dp(24), dp(24), dp(36), dp(24));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(28));
        bg.setColor(0xFFF5F5F7);
        card.setBackground(bg);
        card.setElevation(dp(24));

        LinearLayout info = new LinearLayout(this);
        info.setOrientation(LinearLayout.VERTICAL);
        TextView title = text(22, "sans-serif-medium", 0xFF111111);
        info.addView(title);
        TextView button = text(13, "sans-serif-medium", Color.WHITE);
        if (ready) {
            ImageView code = new ImageView(this);
            Bitmap b = GuestWifi.code(this, dp(250));
            code.setImageBitmap(b);
            card.addView(code, llp(b.getWidth(), b.getHeight(), 0, 0, dp(28), 0));
            title.setText("Join the Wi-Fi");
            addDetail(info, "NETWORK", GuestWifi.ssid(this));
            if (!GuestWifi.isOpen(this) && GuestWifi.showPassword(this)) addDetail(info, "PASSWORD", GuestWifi.password(this));
            TextView hint = text(12, "sans-serif", 0xFF6E6E73);
            hint.setText("Point your phone's camera at the code,\nthen tap the Wi-Fi name it shows.");
            hint.setLineSpacing(dp(2), 1f);
            info.addView(hint, llp(-2, -2, 0, dp(18), 0, 0));
            button.setText("Done");
        } else {
            title.setText("Guest Wi-Fi isn't set up yet");
            TextView hint = text(13, "sans-serif", 0xFF6E6E73);
            hint.setText("Add your network name and password in\nHome settings > Guest Wi-Fi. They stay on this TV.");
            hint.setLineSpacing(dp(2), 1f);
            info.addView(hint, llp(-2, -2, 0, dp(10), 0, 0));
            button.setText("Set up");
        }
        button.setGravity(Gravity.CENTER);
        button.setPadding(dp(22), 0, dp(22), 0);
        button.setFocusable(true);
        GradientDrawable buttonBg = new GradientDrawable();
        buttonBg.setCornerRadius(dp(18));
        buttonBg.setColor(0xFF111111);
        button.setBackground(buttonBg);
        button.setOnFocusChangeListener((v, has) -> buttonBg.setColor(has ? 0xFF0A84FF : 0xFF111111));
        info.addView(button, llp(-2, dp(36), 0, dp(20), 0, 0));
        card.addView(info);

        FrameLayout shade = new FrameLayout(this);
        shade.setBackgroundColor(0xB3000000);
        shade.addView(card, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));
        PopupWindow pw = new PopupWindow(shade, -1, -1, true);
        button.setOnClickListener(v -> {
            pw.dismiss();
            if (!ready) openSettings("guest");
        });
        pw.setOnDismissListener(() -> {
            popup = null;
            if (from != null) from.requestFocus();
        });
        popup = pw;
        pw.showAtLocation(getWindow().getDecorView(), Gravity.CENTER, 0, 0);
        button.requestFocus();
    }

    private void addDetail(LinearLayout into, String label, String value) {
        TextView l = text(10, "sans-serif-medium", 0xFF8E8E93);
        l.setText(label);
        l.setLetterSpacing(0.16f);
        into.addView(l, llp(-2, -2, 0, dp(16), 0, 0));
        TextView v = text(18, "sans-serif-medium", 0xFF111111);
        v.setText(value);
        into.addView(v, llp(-2, -2, 0, dp(3), 0, 0));
    }

    /** A frosted button with its symbol and name. */
    private TextView pill(String label, String glyph) {
        TextView p = text(11, "sans-serif-medium", 0xE6FFFFFF);
        p.setText(glyph + "  " + label);
        p.setSingleLine(true);
        p.setGravity(Gravity.CENTER);
        p.setPadding(dp(12), 0, dp(12), 0);
        p.setFocusable(true);
        p.setId(View.generateViewId());
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(15));
        bg.setColor(0x66000000);
        bg.setStroke(dp(1), 0x33FFFFFF);
        p.setBackground(bg);
        p.setOnFocusChangeListener((v, has) -> {
            bg.setColor(has ? 0xF2FFFFFF : 0x66000000);
            ((TextView) v).setTextColor(has ? 0xFF111111 : 0xE6FFFFFF);
            v.animate().scaleX(has ? 1.08f : 1f).scaleY(has ? 1.08f : 1f)
                    .setInterpolator(new OvershootInterpolator(2f)).setDuration(220).start();
            if (has) { lastFocusedId = v.getId(); scroll.smoothScrollTo(0, 0); fadeGlow(1f); }
        });
        return p;
    }

    // ---------------------------------------------------------------- apps

    private void buildApps() {
        stopMoving();
        PackageManager pm = getPackageManager();
        android.content.pm.ChangedPackages changed = pm.getChangedPackages(packageSeq);
        if (changed != null) packageSeq = changed.getSequenceNumber();
        Intent q = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER);
        Map<String, App> byPkg = new HashMap<>();
        for (ResolveInfo ri : pm.queryIntentActivities(q, 0)) {
            ActivityInfo ai = ri.activityInfo;
            if (hidden.contains(ai.packageName) || byPkg.containsKey(ai.packageName)) continue;
            App a = new App();
            a.pkg = ai.packageName;
            a.label = String.valueOf(ri.loadLabel(pm));
            a.component = new ComponentName(ai.packageName, ai.name);
            Drawable banner = ai.loadBanner(pm);
            if (banner == null) banner = ai.applicationInfo.loadBanner(pm);
            a.isBanner = banner != null;
            a.art = banner != null ? banner : ri.loadIcon(pm);
            a.color = sampleColor(a.pkg, a.art);
            byPkg.put(a.pkg, a);
        }

        List<App> dock = new ArrayList<>();
        for (String p : dockPkgs) if (byPkg.containsKey(p)) dock.add(byPkg.remove(p));
        List<App> rest = new ArrayList<>(byPkg.values());
        Collections.sort(rest, (x, y) -> x.label.compareToIgnoreCase(y.label));

        dockRow.removeAllViews();
        grid.removeAllViews();
        dockCards.clear();
        gridCards.clear();

        for (App a : dock) dockRow.addView(tile(a, true), new LinearLayout.LayoutParams(0, -2, 1f));
        spaceDock();

        LinearLayout row = null;
        for (int i = 0; i < rest.size(); i++) {
            if (i % cols == 0) {
                row = new LinearLayout(this);
                row.setClipChildren(false);
                row.setClipToPadding(false);
                grid.addView(row, llp(-1, -2, 0, 0, 0, dp(26)));
            }
            View tile = tile(rest.get(i), false);
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, -2, 1f);
            p.setMargins(i % cols == 0 ? 0 : dp(10), 0, i % cols == cols - 1 ? 0 : dp(10), 0);
            row.addView(tile, p);
        }
        // Pad the last row so tiles keep their width.
        if (row != null) for (int i = rest.size() % cols; i != 0 && i < cols; i++) {
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, 1, 1f);
            p.setMargins(dp(10), 0, i == cols - 1 ? 0 : dp(10), 0);
            row.addView(new View(this), p);
        }
        appsLabel.setVisibility(rest.isEmpty() ? View.GONE : View.VISIBLE);
        wireFocus();

        if (!dock.isEmpty()) { title.setText(dock.get(0).label); setGlow(dock.get(0).color); }
        View last = lastFocusedId == View.NO_ID ? null : findViewById(lastFocusedId);
        if (last != null) last.requestFocus();
        else if (!dockCards.isEmpty()) dockCards.get(0).requestFocus();
    }

    /** A 16:9 card with the app's banner; the name shows under it while focused. */
    private View tile(App app, boolean inDock) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setClipChildren(false);
        box.setClipToPadding(false);

        FrameLayout card = new AspectFrame(this);
        card.setId(View.generateViewId());
        card.setFocusable(true);
        card.setClickable(true);
        card.setTag(app);
        card.setClipToOutline(true);
        card.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View v, Outline o) {
                o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), dp(10));
            }
        });
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(app.isBanner ? 0xFF1C1C1E : darken(app.color, 0.45f));
        card.setBackground(bg);

        ImageView img = new ImageView(this);
        img.setImageDrawable(app.art);
        if (app.isBanner) {
            img.setScaleType(ImageView.ScaleType.CENTER_CROP);
            card.addView(img, new FrameLayout.LayoutParams(-1, -1));
        } else {
            img.setScaleType(ImageView.ScaleType.FIT_CENTER);
            card.addView(img, new FrameLayout.LayoutParams(-1, -1));
            img.setPadding(dp(22), dp(14), dp(22), dp(14));
        }

        // Focus ring and sheen, drawn above the art.
        GradientDrawable ring = new GradientDrawable();
        ring.setCornerRadius(dp(10));
        ring.setStroke(dp(2), 0xE6FFFFFF);
        ring.setOrientation(GradientDrawable.Orientation.TL_BR);
        ring.setColors(new int[]{0x26FFFFFF, 0x00FFFFFF, 0x00FFFFFF});
        View shine = new View(this);
        shine.setBackground(ring);
        shine.setAlpha(0f);
        card.addView(shine, new FrameLayout.LayoutParams(-1, -1));

        box.addView(card, new LinearLayout.LayoutParams(-1, -2));

        TextView label = text(11, "sans-serif-medium", Color.WHITE);
        label.setText(app.label);
        label.setSingleLine(true);
        label.setGravity(Gravity.CENTER);
        label.setAlpha(0f);
        if (!inDock) box.addView(label, llp(-1, -2, 0, dp(10), 0, 0));

        card.setOnClickListener(v -> launch(new Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER)
                .setComponent(app.component)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)));
        card.setOnLongClickListener(v -> { showAppMenu(v); return true; });
        card.setOnFocusChangeListener((v, has) -> {
            float s = has ? (inDock ? 1.12f : 1.1f) : 1f;
            v.animate().scaleX(s).scaleY(s).translationZ(has ? dp(14) : 0)
                    .setInterpolator(has ? new OvershootInterpolator(1.8f) : new DecelerateInterpolator())
                    .setDuration(has ? 320 : 200).start();
            shine.animate().alpha(has ? 1f : 0f).setDuration(160).start();
            label.animate().alpha(has ? 1f : 0f).translationY(has ? dp(4) : 0).setDuration(200).start();
            if (!has) return;
            lastFocusedId = v.getId();
            if (inDock) {
                title.setText(app.label);
                title.animate().alpha(1f).setDuration(200).start();
                animateGlow(app.color);
                fadeGlow(1f);
                scroll.smoothScrollTo(0, 0);
            } else {
                fadeGlow(0.35f);
                title.animate().alpha(0f).setDuration(200).start();
                scrollToRow(box);
            }
        });

        (inDock ? dockCards : gridCards).add(card);
        return box;
    }

    /** Explicit D-pad targets: one row per press, ends of rows and of the top bar don't wrap. */
    private void wireFocus() {
        int d = dockCards.size(), g = gridCards.size();
        int dockMiddle = d > 0 ? dockCards.get(Math.min(d - 1, d / 2)).getId() : View.NO_ID;
        boolean player = npCard.getVisibility() == View.VISIBLE;
        for (int i = 0; i < pills.size(); i++) {
            View p = pills.get(i);
            p.setNextFocusLeftId(i == 0 ? infoBlock.getId() : pills.get(i - 1).getId());
            p.setNextFocusRightId(i == pills.size() - 1 ? p.getId() : pills.get(i + 1).getId());
            p.setNextFocusUpId(p.getId());
            p.setNextFocusDownId(player ? npPlay.getId() : d > 0 ? dockMiddle : p.getId());
        }
        for (int i = 0; i < npButtons.size(); i++) {
            View b = npButtons.get(i);
            b.setNextFocusUpId(pills.get(pills.size() - 1).getId());
            b.setNextFocusDownId(d > 0 ? dockMiddle : b.getId());
            b.setNextFocusLeftId(i == 0 ? b.getId() : npButtons.get(i - 1).getId());
            b.setNextFocusRightId(i == npButtons.size() - 1 ? b.getId() : npButtons.get(i + 1).getId());
        }
        int topId = pills.get(0).getId();
        infoBlock.setNextFocusLeftId(infoBlock.getId());
        infoBlock.setNextFocusUpId(infoBlock.getId());
        infoBlock.setNextFocusRightId(topId);
        infoBlock.setNextFocusDownId(d > 0 ? dockCards.get(0).getId() : topId);
        for (int i = 0; i < d; i++) {
            View c = dockCards.get(i);
            c.setNextFocusUpId(topId);
            c.setNextFocusLeftId(i == 0 ? c.getId() : dockCards.get(i - 1).getId());
            c.setNextFocusRightId(i == d - 1 ? c.getId() : dockCards.get(i + 1).getId());
            c.setNextFocusDownId(g > 0 ? gridCards.get(Math.min(i, g - 1)).getId() : c.getId());
        }
        int lastRow = (g - 1) / cols;
        for (int j = 0; j < g; j++) {
            View c = gridCards.get(j);
            int r = j / cols, col = j % cols;
            c.setNextFocusUpId(r == 0
                    ? (d > 0 ? dockCards.get(Math.min(col, d - 1)).getId() : topId)
                    : gridCards.get(j - cols).getId());
            c.setNextFocusDownId(j + cols < g ? gridCards.get(j + cols).getId()
                    : r < lastRow ? gridCards.get(g - 1).getId() : c.getId());
            c.setNextFocusLeftId(col == 0 ? c.getId() : gridCards.get(j - 1).getId());
            c.setNextFocusRightId(col == cols - 1 || j == g - 1 ? c.getId() : gridCards.get(j + 1).getId());
        }
    }

    private void scrollToRow(View tileBox) {
        View row = (View) tileBox.getParent();
        int y = grid.getTop() + row.getTop();
        int screenH = getResources().getDisplayMetrics().heightPixels;
        // First grid row: slide the dock band up to the top edge; later rows centre on screen.
        View band = (View) dockRow.getParent();
        int target = grid.indexOfChild(row) == 0
                ? hero.getTop() + band.getTop() + dockRow.getTop() - dp(22)
                : y - (int) (screenH * 0.42f);
        int max = Math.max(0, content.getHeight() - scroll.getHeight());
        scroll.smoothScrollTo(0, Math.max(0, Math.min(target, max)));
    }

    // ---------------------------------------------------------------- dock editing

    /** The dock arranged on the TV, unless config.xml's dock was edited since (then config.xml wins). */
    private void loadDock() {
        configDock = String.join(",", getResources().getStringArray(R.array.dock_apps));
        android.content.SharedPreferences prefs = getPreferences(MODE_PRIVATE);
        String saved = prefs.getString("dock", null);
        boolean useSaved = saved != null && configDock.equals(prefs.getString("dock_config", null));
        String order = useSaved ? saved : configDock;
        dockPkgs.clear();
        if (!order.isEmpty()) dockPkgs.addAll(Arrays.asList(order.split(",")));
    }

    private void saveDock() {
        getPreferences(MODE_PRIVATE).edit()
                .putString("dock", String.join(",", dockPkgs))
                .putString("dock_config", configDock)
                .apply();
    }

    private void spaceDock() {
        int n = dockRow.getChildCount();
        for (int i = 0; i < n; i++) {
            LinearLayout.LayoutParams p = (LinearLayout.LayoutParams) dockRow.getChildAt(i).getLayoutParams();
            p.setMargins(i == 0 ? 0 : dp(10), 0, i == n - 1 ? 0 : dp(10), 0);
        }
        dockRow.requestLayout();
    }

    /** Long-press OK on any app: move/remove dock apps, add grid apps, or open App info. */
    private void showAppMenu(View card) {
        App app = (App) card.getTag();
        List<TextView> rows = new ArrayList<>();
        if (dockCards.contains(card)) {
            if (dockCards.size() > 1) {
                rows.add(menuRow("Move", () -> startMoving(card)));
                rows.add(menuRow("Remove from dock", () -> removeFromDock(card)));
            }
        } else if (dockCards.size() < MAX_DOCK) {
            rows.add(menuRow("Add to dock", () -> addToDock(app)));
        } else {
            rows.add(menuRow("Dock is full", () -> { }));
        }
        rows.add(menuRow("App info", () -> launch(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                android.net.Uri.fromParts("package", app.pkg, null)))));
        showMenu(card, app.label, rows);
    }

    private void addToDock(App app) {
        dockPkgs.remove(app.pkg);
        dockPkgs.add(app.pkg);
        saveDock();
        buildApps();
        for (View c : dockCards) if (((App) c.getTag()).pkg.equals(app.pkg)) c.requestFocus();
        scroll.smoothScrollTo(0, 0);
    }

    private void removeFromDock(View card) {
        int i = dockCards.indexOf(card);
        dockPkgs.remove(((App) card.getTag()).pkg);
        saveDock();
        buildApps();
        if (!dockCards.isEmpty()) dockCards.get(Math.min(i, dockCards.size() - 1)).requestFocus();
    }

    /** Lift the tile; Left/Right then slide it along the dock and any other key puts it down. */
    private void startMoving(View card) {
        movingCard = card;
        ((View) card.getParent()).animate().translationY(-dp(14)).setStartDelay(0).setDuration(200).start();
        title.setText("‹  " + ((App) card.getTag()).label + "  ›");
    }

    private void stopMoving() {
        if (movingCard == null) return;
        ((View) movingCard.getParent()).animate().translationY(0).setStartDelay(0).setDuration(200).start();
        title.setText(((App) movingCard.getTag()).label);
        movingCard = null;
    }

    private void moveDockApp(int dir) {
        int from = dockCards.indexOf(movingCard), to = from + dir;
        if (from < 0 || to < 0 || to >= dockCards.size()) return;
        View moving = dockRow.getChildAt(from), neighbour = dockRow.getChildAt(to);
        float slot = moving.getWidth() + dp(20);
        // Carry the neighbour across rather than the moving tile, so focus never leaves it.
        dockRow.removeViewAt(to);
        dockRow.addView(neighbour, from);
        Collections.swap(dockCards, from, to);
        Collections.swap(dockPkgs, dockPkgs.indexOf(((App) movingCard.getTag()).pkg),
                dockPkgs.indexOf(((App) dockCards.get(from).getTag()).pkg));
        saveDock();
        spaceDock();
        wireFocus();
        // Both tiles start where they were and glide into their new slots.
        moving.setTranslationX(-dir * slot);
        neighbour.setTranslationX(dir * slot);
        for (View v : new View[]{moving, neighbour}) {
            v.animate().translationX(0).setStartDelay(0).setInterpolator(new DecelerateInterpolator()).setDuration(220).start();
        }
    }

    // ---------------------------------------------------------------- inputs

    private void showInputs(View anchor) {
        List<TextView> rows = new ArrayList<>();
        TvInputManager tim = (TvInputManager) getSystemService(TV_INPUT_SERVICE);
        List<TvInputInfo> inputs = new ArrayList<>();
        if (tim != null) for (TvInputInfo t : tim.getTvInputList()) {
            if (t.isPassthroughInput() && !t.isHidden(this)) inputs.add(t);
        }
        Collections.sort(inputs, (x, y) -> inputLabel(x).compareToIgnoreCase(inputLabel(y)));
        for (TvInputInfo t : inputs) {
            rows.add(menuRow(inputLabel(t), () -> {
                Intent i = new Intent(Intent.ACTION_VIEW, TvContract.buildChannelUriForPassthroughInput(t.getId()));
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                if (!launch(i)) openPackage(inputPickerPkg);
            }));
        }
        if (isInstalled(liveTvPkg)) rows.add(menuRow("Live TV", () -> openPackage(liveTvPkg)));
        if (inputs.isEmpty() && isInstalled(inputPickerPkg)) rows.add(menuRow("All sources…", () -> openPackage(inputPickerPkg)));

        if (rows.isEmpty()) rows.add(menuRow("Settings", () -> launch(new Intent(Settings.ACTION_SETTINGS))));
        showMenu(anchor, null, rows);
    }

    private void showMenu(View anchor, String heading, List<TextView> rows) {
        showMenu(anchor, heading, rows, dp(200), false);
    }

    /**
     * A dropdown of rows under (or, near the bottom, above) the anchor; optional small heading on top.
     * stayOpen keeps it up after a row is picked (for tick lists); Back closes it.
     */
    private void showMenu(View anchor, String heading, List<TextView> rows, int width, boolean stayOpen) {
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(dp(8), dp(8), dp(8), dp(8));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(16));
        bg.setColor(0xFF2A2A2E);
        bg.setStroke(dp(1), 0x26FFFFFF);
        list.setBackground(bg);
        if (heading != null) {
            TextView h = text(10, "sans-serif-medium", 0x99FFFFFF);
            h.setText(heading.toUpperCase(Locale.getDefault()));
            h.setLetterSpacing(0.18f);
            h.setSingleLine(true);
            h.setEllipsize(android.text.TextUtils.TruncateAt.END);
            h.setPadding(dp(14), dp(6), dp(14), dp(8));
            list.addView(h);
        }

        PopupWindow pw = new PopupWindow(list, width, -2, true);
        for (TextView r : rows) {
            r.setOnClickListener(v -> { if (!stayOpen) pw.dismiss(); ((Runnable) v.getTag()).run(); });
            list.addView(r, new LinearLayout.LayoutParams(-1, dp(36)));
        }
        for (int i = 0; i < rows.size(); i++) {
            TextView r = rows.get(i);
            r.setNextFocusUpId(rows.get(Math.max(0, i - 1)).getId());
            r.setNextFocusDownId(rows.get(Math.min(rows.size() - 1, i + 1)).getId());
            r.setNextFocusLeftId(r.getId());
            r.setNextFocusRightId(r.getId());
        }
        pw.setOutsideTouchable(true);
        pw.setElevation(dp(16));
        // A dock menu sits over the big app title, so hide the title while it's open.
        boolean overTitle = dockCards.contains(anchor);
        if (overTitle) title.animate().alpha(0f).setStartDelay(0).setDuration(150).start();
        pw.setOnDismissListener(() -> {
            popup = null;
            anchor.requestFocus();
            if (overTitle) title.animate().alpha(1f).setStartDelay(0).setDuration(200).start();
        });
        popup = pw;
        // Place it ourselves: PopupWindow won't flip above a dock tile because the scroll view
        // ignores its request to make room below.
        list.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.UNSPECIFIED);
        int[] at = new int[2];
        anchor.getLocationOnScreen(at);
        int anchorH = Math.round(anchor.getHeight() * anchor.getScaleY());
        int screenW = getResources().getDisplayMetrics().widthPixels;
        int screenH = getResources().getDisplayMetrics().heightPixels;
        int y = at[1] + anchorH + dp(8);
        if (y + list.getMeasuredHeight() > screenH) y = at[1] - list.getMeasuredHeight() - dp(8);
        y = Math.max(dp(16), y); // too tall for either side: overlap the anchor rather than leave the screen
        int x = Math.max(dp(16), Math.min(at[0], screenW - width - dp(16)));
        pw.showAtLocation(anchor, Gravity.NO_GRAVITY, x, y);
        rows.get(0).requestFocus();
    }

    private String inputLabel(TvInputInfo t) {
        CharSequence c = t.loadCustomLabel(this);
        if (c == null || c.length() == 0) c = t.loadLabel(this);
        return String.valueOf(c);
    }

    private TextView menuRow(String label, Runnable action) {
        TextView r = text(13, "sans-serif", Color.WHITE);
        r.setText(label);
        r.setTag(action);
        r.setId(View.generateViewId());
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(dp(14), 0, dp(14), 0);
        r.setFocusable(true);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(10));
        bg.setColor(Color.TRANSPARENT);
        r.setBackground(bg);
        r.setOnFocusChangeListener((v, has) -> {
            bg.setColor(has ? 0xF2FFFFFF : Color.TRANSPARENT);
            r.setTextColor(has ? 0xFF111111 : Color.WHITE);
        });
        return r;
    }

    // ---------------------------------------------------------------- status

    private void updateClock() {
        if (idle) handler.post(this::updateIdleText);
        Calendar now = Calendar.getInstance();
        int h = now.get(Calendar.HOUR_OF_DAY);
        greeting.setText(h < 5 ? "GOOD NIGHT" : h < 12 ? "GOOD MORNING" : h < 17 ? "GOOD AFTERNOON" : "GOOD EVENING");
        boolean is24 = Home.is24Hour(this);
        clock.setText(new SimpleDateFormat(is24 ? "H:mm" : "h:mm", Locale.getDefault()).format(now.getTime()));
        ampm.setText(is24 ? "" : (h < 12 ? "AM" : "PM"));
        date.setText(new SimpleDateFormat("EEEE  d MMMM", Locale.getDefault()).format(now.getTime()).toUpperCase(Locale.getDefault()));
    }

    private void updateWifi() {
        if (wifiPill == null) return;
        String name = "Wi-Fi";
        try {
            // A wired TV has no Wi-Fi network, which would otherwise read as "Offline".
            android.net.ConnectivityManager cm = (android.net.ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            android.net.NetworkCapabilities caps = cm == null ? null : cm.getNetworkCapabilities(cm.getActiveNetwork());
            if (caps != null && caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET)) {
                wifiPill.setText("◉  Ethernet");
                return;
            }
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
            if (wm != null && wm.getConnectionInfo() != null) {
                String s = wm.getConnectionInfo().getSSID();
                if (s != null && !s.contains("unknown ssid")) name = s.replace("\"", "");
                if (wm.getConnectionInfo().getNetworkId() == -1) name = "Offline";
            }
        } catch (SecurityException ignored) { }
        wifiPill.setText("◉  " + name);
    }

    // ---------------------------------------------------------------- weather

    /** Current conditions and today's high/low from Open-Meteo (free, no account), while home is showing. */
    private void fetchWeather() {
        handler.removeCallbacks(refreshWeather);
        String lat = Home.latitude(this), lon = Home.longitude(this);
        if (lat.isEmpty() || lon.isEmpty()) return;
        String url = "https://api.open-meteo.com/v1/forecast?latitude=" + lat + "&longitude=" + lon
                + "&current=temperature_2m,weather_code,is_day&daily=temperature_2m_max,temperature_2m_min"
                + "&forecast_days=1&timezone=auto&temperature_unit="
                + (Home.fahrenheit(this) ? "fahrenheit" : "celsius");
        new Thread(() -> {
            String json = null;
            try {
                java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
                c.setConnectTimeout(10_000);
                c.setReadTimeout(10_000);
                try (java.io.InputStream in = c.getInputStream()) {
                    java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                    byte[] buf = new byte[4096];
                    for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
                    json = out.toString("UTF-8");
                } finally {
                    c.disconnect();
                }
            } catch (java.io.IOException ignored) { }
            String result = json;
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                boolean ok = result != null && showWeather(result);
                if (ok) {
                    weatherFetchedAt = System.currentTimeMillis();
                    getPreferences(MODE_PRIVATE).edit()
                            .putString("weather", result).putLong("weather_at", weatherFetchedAt).apply();
                }
                // Straight after boot the network may not be up yet, so retry a failure sooner.
                scheduleWeather(ok ? WEATHER_INTERVAL_MS : 2 * 60 * 1000);
            });
        }).start();
    }

    private void scheduleWeather(long delay) {
        handler.removeCallbacks(refreshWeather);
        if (resumed) handler.postDelayed(refreshWeather, Math.max(1000, delay));
    }

    private boolean showWeather(String json) {
        try {
            org.json.JSONObject o = new org.json.JSONObject(json);
            org.json.JSONObject now = o.getJSONObject("current"), day = o.getJSONObject("daily");
            int code = now.getInt("weather_code");
            String temp = Math.round(now.getDouble("temperature_2m")) + "°";
            String range = "H " + Math.round(day.getJSONArray("temperature_2m_max").getDouble(0))
                    + "°  L " + Math.round(day.getJSONArray("temperature_2m_min").getDouble(0)) + "°";
            SpannableStringBuilder s = new SpannableStringBuilder();
            s.append(weatherGlyph(code, now.optInt("is_day", 1) == 1)).append("  ");
            s.append(temp, new RelativeSizeSpan(1.5f), 0);
            s.append("  ").append(weatherText(code)).append("   ");
            s.append(range, new ForegroundColorSpan(0xA6FFFFFF), 0);
            weatherLine.setText(s);
            weatherLine.setVisibility(View.VISIBLE);
            weatherCode = code;
            applyWeatherFx();
            if (idle) idleWeather.setText(s);
            return true;
        } catch (org.json.JSONException e) {
            return false;
        }
    }

    /** WMO weather code to words. */
    private static String weatherText(int code) {
        if (code == 0) return "Clear";
        if (code == 1) return "Mostly clear";
        if (code == 2) return "Partly cloudy";
        if (code == 3) return "Cloudy";
        if (code == 45 || code == 48) return "Fog";
        if (code >= 51 && code <= 55) return "Drizzle";
        if (code == 56 || code == 57 || code == 66 || code == 67) return "Freezing rain";
        if (code >= 61 && code <= 65) return code == 65 ? "Heavy rain" : "Rain";
        if (code >= 71 && code <= 77) return "Snow";
        if (code >= 80 && code <= 82) return "Showers";
        if (code == 85 || code == 86) return "Snow showers";
        if (code >= 95) return "Thunderstorms";
        return "";
    }

    /** A text-style symbol (U+FE0E asks for the plain glyph, not a colour emoji). */
    private static String weatherGlyph(int code, boolean isDay) {
        String g = code <= 1 ? (isDay ? "☀" : "☾")
                : code <= 48 ? "☁"
                : (code >= 71 && code <= 77) || code == 85 || code == 86 ? "❄"
                : "☂";
        return g + "\uFE0E";
    }

    // ---------------------------------------------------------------- calendar

    static final class EventLine {
        final String when, what;
        final int color;
        EventLine(String when, String what, int color) { this.when = when; this.what = what; this.color = color; }
    }

    /**
     * Up to three lines from the calendars picked on the TV (or listed in config.xml), as synced by the
     * TV's Google account: what's on now and later today, or else the next event in the coming week.
     */
    private void updateEvents() {
        eventsBox.removeAllViews();
        if (checkSelfPermission(android.Manifest.permission.READ_CALENDAR) != PackageManager.PERMISSION_GRANTED) return;
        Set<Long> ids = CalendarChoice.chosen(this);
        if (ids.isEmpty()) return;

        long now = System.currentTimeMillis();
        long today = localDay(now);
        Uri.Builder window = CalendarContract.Instances.CONTENT_URI.buildUpon();
        ContentUris.appendId(window, now - DAY_MS);
        ContentUris.appendId(window, now + 8 * DAY_MS);
        List<EventLine> rows = new ArrayList<>();
        EventLine next = null;
        // The ids are numbers read back from our own preferences, so they can go straight into the query.
        try (Cursor c = getContentResolver().query(window.build(),
                new String[]{CalendarContract.Instances.TITLE, CalendarContract.Instances.BEGIN,
                        CalendarContract.Instances.END, CalendarContract.Instances.ALL_DAY,
                        CalendarContract.Instances.DISPLAY_COLOR},
                CalendarContract.Instances.CALENDAR_ID + " IN (" + TextUtils.join(",", ids) + ") AND "
                        + CalendarContract.Instances.STATUS + "!=? AND " + CalendarContract.Instances.SELF_ATTENDEE_STATUS + "!=?",
                new String[]{String.valueOf(CalendarContract.Instances.STATUS_CANCELED),
                        String.valueOf(CalendarContract.Attendees.ATTENDEE_STATUS_DECLINED)},
                CalendarContract.Instances.BEGIN + " ASC")) {
            while (c != null && c.moveToNext()) {
                String title = TextUtils.isEmpty(c.getString(0)) ? "Busy" : c.getString(0);
                long begin = c.getLong(1), end = c.getLong(2);
                int color = c.getInt(4) | 0xFF000000;
                if (c.getInt(3) == 1) {
                    // All-day events are stored as UTC midnights, so count their days in UTC.
                    long first = Math.floorDiv(begin, DAY_MS), last = Math.floorDiv(end - 1, DAY_MS);
                    if (last < today) continue;
                    if (first <= today) rows.add(new EventLine("All day", title, color));
                    else if (next == null) next = new EventLine(dayName(first, today), title, color);
                } else {
                    if (end <= now) continue;
                    long day = localDay(begin);
                    if (begin <= now) rows.add(new EventLine("Now", title, color));
                    else if (day == today) rows.add(new EventLine(clockTime(begin), title, color));
                    else if (next == null) next = new EventLine(dayName(day, today) + " " + clockTime(begin), title, color);
                }
            }
        } catch (RuntimeException e) {
            return;
        }
        if (rows.isEmpty() && next != null) rows.add(next);
        for (int i = 0; i < rows.size() && i < 3; i++) {
            EventLine e = rows.get(i);
            boolean more = i == 2 && rows.size() > 3;
            eventsBox.addView(more ? eventRow("+" + (rows.size() - 2), "more today", e.color)
                    : eventRow(e.when, e.what, e.color), llp(-1, -2, 0, dp(3), 0, 0));
        }
    }

    private TextView eventRow(String when, String what, int color) {
        TextView r = text(12, "sans-serif", 0xD9FFFFFF);
        SpannableStringBuilder s = new SpannableStringBuilder();
        s.append("●", new ForegroundColorSpan(color), 0).append("  ");
        s.append(when, new TypefaceSpan("sans-serif-medium"), 0).append("   ").append(what);
        r.setText(s);
        r.setSingleLine(true);
        r.setEllipsize(TextUtils.TruncateAt.END);
        r.setShadowLayer(dp(10), 0, dp(1), 0xB3000000);
        return r;
    }

    private static long localDay(long millis) {
        return Math.floorDiv(millis + TimeZone.getDefault().getOffset(millis), DAY_MS);
    }

    private String clockTime(long millis) {
        boolean is24 = Home.is24Hour(this);
        return new SimpleDateFormat(is24 ? "H:mm" : "h:mm a", Locale.getDefault()).format(new java.util.Date(millis));
    }

    /** "Tomorrow", or the weekday for later this week. Days are counted from 1 Jan 1970. */
    private static String dayName(long day, long today) {
        if (day == today + 1) return "Tomorrow";
        SimpleDateFormat f = new SimpleDateFormat("EEEE", Locale.getDefault());
        f.setTimeZone(TimeZone.getTimeZone("UTC"));
        return f.format(new java.util.Date(day * DAY_MS));
    }

    // ---------------------------------------------------------------- glow

    private void setGlow(int color) {
        glowColor = color;
        GradientDrawable g = new GradientDrawable();
        g.setGradientType(GradientDrawable.RADIAL_GRADIENT);
        g.setGradientCenter(0.5f, 0.78f);
        g.setGradientRadius(getResources().getDisplayMetrics().widthPixels * 0.62f);
        g.setColors(new int[]{withAlpha(color, 0.5f), withAlpha(color, 0.14f), Color.TRANSPARENT});
        glow.setBackground(g);
    }

    private void animateGlow(int to) {
        if (glowAnim != null) glowAnim.cancel();
        glowAnim = ValueAnimator.ofObject(new ArgbEvaluator(), glowColor, to);
        glowAnim.setDuration(450);
        glowAnim.addUpdateListener(a -> setGlow((int) a.getAnimatedValue()));
        glowAnim.start();
    }

    private void fadeGlow(float alpha) {
        glow.animate().alpha(alpha).setDuration(300).start();
        // The grid sits over the photo's busiest middle part, so dim it while browsing apps.
        gridShade.animate().alpha(alpha < 1f ? 1f : 0f).setDuration(300).start();
    }

    // ---------------------------------------------------------------- wallpaper

    private ImageView wallpaperLayer() {
        ImageView v = new ImageView(this);
        v.setScaleType(ImageView.ScaleType.CENTER_CROP);
        return v;
    }

    private String dayNightMode() {
        return getPreferences(MODE_PRIVATE).getString("daynight", "same");
    }

    /**
     * The photos to rotate through now. "same" (the default): each daytime place, in the look for
     * where the sun is (day-NN.jpg plus the -golden/-blue/-night looks tools/make-daynight.py made).
     * "different": day, golden or night photos by time of day. "off": every photo, any time.
     */
    private List<String> photosNow() {
        List<String> all = Arrays.asList(wallpapers), places = new ArrayList<>(), golden = new ArrayList<>(),
                night = new ArrayList<>(), out = new ArrayList<>();
        Set<String> hidden = Home.hiddenPhotos(this);
        for (String w : wallpapers) {
            if (!w.endsWith(".jpg") || w.matches(".*-(golden|blue|night)\\.jpg")) continue; // a look of a place, not a photo of its own
            if (hidden.contains(w)) continue;
            if (w.startsWith("golden-")) golden.add(w);
            else if (w.startsWith("night-")) night.add(w);
            else places.add(w);
        }
        if (places.isEmpty() && golden.isEmpty() && night.isEmpty() && !hidden.isEmpty()) { // everything switched off
            Home.prefs(this).edit().remove("hidden_photos").apply();
            return photosNow();
        }
        String mode = dayNightMode();
        if ("off".equals(mode)) {
            out.addAll(places); out.addAll(golden); out.addAll(night);
        } else if ("different".equals(mode)) {
            out.addAll(Sky.DAY.equals(look) ? places : Sky.GOLDEN.equals(look) ? golden : night);
            if (out.isEmpty()) out.addAll(places);
        } else {
            for (String p : places) {
                String lit = p.replace(".jpg", "-" + look + ".jpg");
                out.add(!Sky.DAY.equals(look) && all.contains(lit) ? lit : p);
            }
        }
        return out;
    }

    /** Each mode keeps its own place in the rotation ("different" one per time of day). */
    private String rotationKey() {
        String mode = dayNightMode();
        if (!"different".equals(mode)) return "wallpaper_" + mode;
        return "wallpaper_different_" + (Sky.DAY.equals(look) ? "day" : Sky.GOLDEN.equals(look) ? "golden" : "night");
    }

    /** Move on to the next photo, crossfading. */
    private void nextWallpaper() {
        handler.removeCallbacks(rotateWallpaper);
        List<String> photos = photosNow();
        if (photos.isEmpty()) return;
        android.content.SharedPreferences prefs = getPreferences(MODE_PRIVATE);
        int i = (prefs.getInt(rotationKey(), -1) + 1) % photos.size();
        prefs.edit().putInt(rotationKey(), i).apply();
        wallChangedAt = SystemClock.elapsedRealtime();
        loadWallpaper(photos.get(i), firstWallpaper ? 600 : 2000);
        scheduleWallpaper(wallpaperInterval());
    }

    /** The same place in a new light: the current photo in the look for the sun, crossfaded slowly. */
    private void relightWallpaper() {
        List<String> photos = photosNow();
        if (photos.isEmpty()) return;
        loadWallpaper(photos.get(Math.max(0, getPreferences(MODE_PRIVATE).getInt(rotationKey(), 0)) % photos.size()), 6000);
    }

    /** Decode a photo off the main thread, then crossfade it in over the current one. */
    private void loadWallpaper(String file, long fadeMs) {
        String name = "wallpapers/" + file;
        new Thread(() -> {
            Bitmap bm = null;
            try (java.io.InputStream in = getAssets().open(name)) {
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inPreferredConfig = Bitmap.Config.RGB_565;
                bm = BitmapFactory.decodeStream(in, null, o);
            } catch (java.io.IOException ignored) { }
            Bitmap result = bm;
            if (bm != null) getPreferences(MODE_PRIVATE).edit().putString("current_photo", file).apply(); // Home settings' backdrop
            runOnUiThread(() -> showWallpaper(result, fadeMs));
        }).start();
    }

    private void showWallpaper(Bitmap bm, long fadeMs) {
        if (bm == null || isDestroyed()) return;
        // Swap roles: the old front becomes the back, the new photo fades in on top.
        ImageView old = wallFront;
        wallFront = wallBack;
        wallBack = old;
        ViewGroup root = (ViewGroup) wallFront.getParent();
        root.removeView(wallFront);
        root.addView(wallFront, 1, new FrameLayout.LayoutParams(-1, -1));
        wallFront.setImageBitmap(bm);
        wallFront.setAlpha(0f);
        wallFront.animate().alpha(1f).setDuration(fadeMs).withEndAction(() -> {
            wallBack.setImageDrawable(null); // release the previous photo
        }).start();
        firstWallpaper = false;
    }

    private long wallpaperInterval() {
        return Home.photoMinutes(this) * 60_000L;
    }

    /** Settings changed on the settings screen: take them in. */
    private void applySettings() {
        buildPills();
        weatherFetchedAt = 0; // maybe a new place or units: fetch again
        look = testLook != null ? testLook : skyLook();
        nextWallpaper();
        updateClock();
        updateEvents();
        applyWeatherFx();
        scheduleIdle();
    }

    /**
     * Each time you go home (at most once a minute), ask GitHub and the PC whether there's a newer
     * build: a few hundred bytes each. A new build installs straight away with auto-install on,
     * otherwise an Update button appears.
     */
    private void checkForUpdate() {
        long last = Home.prefs(this).getLong("update_checked", 0);
        if (!Home.updatesOn(this) || System.currentTimeMillis() - last < 60_000L) return;
        // Pressing Home from an app calls both onNewIntent and onResume: check once.
        Home.prefs(this).edit().putLong("update_checked", System.currentTimeMillis()).apply();
        Updater.check(this, (version, error) -> {
            if (version == null || isDestroyed()) return;
            if (!Updater.shouldAutoInstall(this)) {
                buildPills();
                return;
            }
            Toast.makeText(this, "Updating the home screen…", Toast.LENGTH_LONG).show();
            Updater.install(this, (v, err) -> {
                if (err == null || isDestroyed()) return;
                Toast.makeText(this, err, Toast.LENGTH_LONG).show();
                buildPills();
            });
        });
    }

    /** First start on a new version: say so, and check in with the PC so its window shows the update landed. */
    private void noteUpdated() {
        long now = Updater.installedCode(this);
        long before = Home.prefs(this).getLong("last_run_code", 0);
        if (now == before) return;
        Home.prefs(this).edit().putLong("last_run_code", now).putLong("update_checked", 0).apply();
        if (before != 0) {
            Toast.makeText(this, "Home screen updated to " + Updater.installedName(this), Toast.LENGTH_LONG).show();
        }
    }

    // ---------------------------------------------------------------- now playing

    private View buildNowPlaying() {
        npCard = new LinearLayout(this);
        npCard.setGravity(Gravity.CENTER_VERTICAL);
        npCard.setPadding(dp(10), dp(10), dp(12), dp(10));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(16));
        bg.setColor(0x8C000000);
        bg.setStroke(dp(1), 0x26FFFFFF);
        npCard.setBackground(bg);
        npCard.setVisibility(View.GONE);
        npArt = roundedImage(dp(8));
        npCard.addView(npArt, new LinearLayout.LayoutParams(dp(64), dp(64)));
        LinearLayout info = new LinearLayout(this);
        info.setOrientation(LinearLayout.VERTICAL);
        npTitle = text(13, "sans-serif-medium", Color.WHITE);
        npArtist = text(11, "sans-serif", 0xB3FFFFFF);
        for (TextView t : new TextView[]{npTitle, npArtist}) {
            t.setSingleLine(true);
            t.setEllipsize(TextUtils.TruncateAt.END);
            info.addView(t);
        }
        LinearLayout buttons = new LinearLayout(this);
        buttons.addView(mediaButton("⏮︎", () -> npController.getTransportControls().skipToPrevious()));
        npPlay = mediaButton("❚❚", () -> {
            if (NowPlaying.isPlaying(npController)) npController.getTransportControls().pause();
            else npController.getTransportControls().play();
        });
        buttons.addView(npPlay, llp(dp(30), dp(30), dp(8), 0, dp(8), 0));
        buttons.addView(mediaButton("⏭︎", () -> npController.getTransportControls().skipToNext()));
        info.addView(buttons, llp(-2, -2, 0, dp(6), 0, 0));
        npCard.addView(info, llp(0, -2, dp(12), 0, 0, 0));
        ((LinearLayout.LayoutParams) info.getLayoutParams()).weight = 1;
        return npCard;
    }

    private TextView mediaButton(String glyph, Runnable action) {
        TextView b = text(11, "sans-serif-medium", Color.WHITE);
        b.setText(glyph);
        b.setGravity(Gravity.CENTER);
        b.setFocusable(true);
        b.setId(View.generateViewId());
        b.setLayoutParams(new LinearLayout.LayoutParams(dp(30), dp(30)));
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor(0x33FFFFFF);
        b.setBackground(circle);
        b.setOnFocusChangeListener((v, has) -> {
            circle.setColor(has ? 0xF2FFFFFF : 0x33FFFFFF);
            b.setTextColor(has ? 0xFF111111 : Color.WHITE);
            v.animate().scaleX(has ? 1.12f : 1f).scaleY(has ? 1.12f : 1f).setDuration(160).start();
            if (has) { lastFocusedId = v.getId(); scroll.smoothScrollTo(0, 0); fadeGlow(1f); }
        });
        b.setOnClickListener(v -> { if (npController != null) action.run(); });
        npButtons.add(b);
        return b;
    }

    private ImageView roundedImage(int radius) {
        ImageView v = new ImageView(this);
        v.setScaleType(ImageView.ScaleType.CENTER_CROP);
        v.setBackgroundColor(0x33FFFFFF);
        v.setClipToOutline(true);
        v.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View view, Outline o) { o.setRoundRect(0, 0, view.getWidth(), view.getHeight(), radius); }
        });
        return v;
    }

    /** Show the song while it plays, and for 10 minutes after it's paused; hide it after that. */
    private void showNowPlaying(MediaController m) {
        npController = Home.nowPlaying(this) ? m : null;
        MediaMetadata md = npController == null ? null : npController.getMetadata();
        boolean playing = NowPlaying.isPlaying(npController);
        if (playing) npPlayedAt = SystemClock.elapsedRealtime();
        boolean show = md != null && md.getString(MediaMetadata.METADATA_KEY_TITLE) != null
                && (playing || (npPlayedAt > 0 && SystemClock.elapsedRealtime() - npPlayedAt < 10 * 60_000L));
        if (show) {
            String artist = md.getString(MediaMetadata.METADATA_KEY_ARTIST);
            if (artist == null) artist = md.getString(MediaMetadata.METADATA_KEY_ALBUM);
            Bitmap art = md.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART);
            if (art == null) art = md.getBitmap(MediaMetadata.METADATA_KEY_ART);
            if (art == null) art = md.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON);
            npTitle.setText(md.getString(MediaMetadata.METADATA_KEY_TITLE));
            npArtist.setText(artist == null ? "" : artist);
            npArt.setImageBitmap(art);
            npPlay.setText(playing ? "❚❚" : "▶︎");
            npIdleTitle.setText(npTitle.getText());
            npIdleArtist.setText(npArtist.getText());
            npIdleArt.setImageBitmap(art);
        }
        boolean was = npCard.getVisibility() == View.VISIBLE;
        npCard.setVisibility(show ? View.VISIBLE : View.GONE);
        npIdle.setVisibility(show ? View.VISIBLE : View.GONE);
        if (was != show) {
            if (!show && npButtons.contains(getCurrentFocus()) && !dockCards.isEmpty()) dockCards.get(0).requestFocus();
            wireFocus();
        }
    }

    /** Follow the sun: when it moves into a new part of the day, the photo takes that part of the day's light. */
    private void updateSky() {
        String now = testLook != null ? testLook : skyLook();
        if (now.equals(look)) return;
        look = now;
        if (wallChangedAt == 0 || "off".equals(dayNightMode())) return; // the first photo will use this look
        if ("same".equals(dayNightMode())) relightWallpaper(); else nextWallpaper();
    }

    private String skyLook() {
        try {
            double lat = Double.parseDouble(Home.latitude(this));
            double lon = Double.parseDouble(Home.longitude(this));
            return Sky.look(Sky.altitude(lat, lon, System.currentTimeMillis()));
        } catch (NumberFormatException e) {
            return Sky.lookByClock(Calendar.getInstance().get(Calendar.HOUR_OF_DAY));
        }
    }

    // ---------------------------------------------------------------- weather effects

    private void applyWeatherFx() {
        if (weatherFx == null) return;
        boolean on = getPreferences(MODE_PRIVATE).getBoolean("fx_weather", true);
        weatherFx.setWeather(!on ? 0 : testWeather >= 0 ? testWeather : weatherCode);
        if (resumed) weatherFx.start(); else weatherFx.stop();
    }

    // ---------------------------------------------------------------- smart idle

    private View buildIdleLayer() {
        idleLayer = new FrameLayout(this);
        idleLayer.setVisibility(View.GONE);
        idleDim = new View(this);
        idleLayer.addView(idleDim, new FrameLayout.LayoutParams(-1, -1));
        idleText = new LinearLayout(this);
        idleText.setOrientation(LinearLayout.VERTICAL);
        idleClock = text(96, "sans-serif-thin", Color.WHITE);
        idleClock.setIncludeFontPadding(false);
        idleClock.setSingleLine(true);
        idleAmPm = text(18, "sans-serif-light", 0xCCFFFFFF);
        idleDate = text(12, "sans-serif-medium", 0xB3FFFFFF);
        idleDate.setLetterSpacing(0.22f);
        idleWeather = text(14, "sans-serif", 0xE6FFFFFF);
        for (TextView t : new TextView[]{idleClock, idleAmPm, idleDate, idleWeather}) t.setShadowLayer(dp(14), 0, dp(1), 0xB3000000);
        LinearLayout clockRow = new LinearLayout(this);
        clockRow.setGravity(Gravity.BOTTOM);
        clockRow.addView(idleClock);
        clockRow.addView(idleAmPm, llp(-2, -2, dp(10), 0, 0, dp(16)));
        idleText.addView(clockRow);
        idleText.addView(idleDate, llp(-2, -2, dp(6), dp(4), dp(24), 0));
        idleText.addView(idleWeather, llp(-2, -2, dp(4), dp(14), 0, 0));
        idleLayer.addView(idleText, lp(-2, -2, Gravity.BOTTOM | Gravity.START, dp(72), 0, 0, dp(64)));
        npIdle = new LinearLayout(this);
        npIdle.setOrientation(LinearLayout.VERTICAL);
        npIdle.setGravity(Gravity.END);
        npIdle.setVisibility(View.GONE);
        npIdleArt = roundedImage(dp(14));
        npIdle.addView(npIdleArt, new LinearLayout.LayoutParams(dp(150), dp(150)));
        npIdleTitle = text(16, "sans-serif-medium", Color.WHITE);
        npIdleArtist = text(12, "sans-serif", 0xB3FFFFFF);
        for (TextView t : new TextView[]{npIdleTitle, npIdleArtist}) {
            t.setSingleLine(true);
            t.setEllipsize(TextUtils.TruncateAt.END);
            t.setMaxWidth(dp(320));
            t.setShadowLayer(dp(12), 0, dp(1), 0xB3000000);
            npIdle.addView(t, llp(-2, -2, 0, dp(6), 0, 0));
        }
        idleLayer.addView(npIdle, lp(-2, -2, Gravity.BOTTOM | Gravity.END, 0, 0, dp(72), dp(64)));
        return idleLayer;
    }

    private long idleAfterMs() {
        return getPreferences(MODE_PRIVATE).getInt("idle_minutes", 10) * 60_000L;
    }

    private void scheduleIdle() {
        handler.removeCallbacks(idleCheck);
        long after = idleAfterMs();
        if (resumed && !idle && after > 0) handler.postDelayed(idleCheck, Math.max(1000, lastInputAt + after - SystemClock.uptimeMillis()));
    }

    private void checkIdle() {
        if (!resumed || idle || idleAfterMs() <= 0) return;
        // Not while a menu is open or a dock app is being moved: those wait for the remote.
        if (popup != null || movingCard != null || SystemClock.uptimeMillis() - lastInputAt < idleAfterMs()) {
            scheduleIdle();
            return;
        }
        enterIdle();
    }

    /** Fade the clock, apps and cards away, leaving the photo, its weather and a big quiet clock. */
    private void enterIdle() {
        idle = true;
        handler.removeCallbacks(idleCheck);
        scroll.smoothScrollTo(0, 0);
        updateIdleText();
        for (View v : new View[]{scroll, glow, gridShade}) v.animate().alpha(0f).setStartDelay(0).setDuration(1200).start();
        idleText.setTranslationX(0);
        idleText.setTranslationY(0);
        idleLayer.setAlpha(0f);
        idleLayer.setVisibility(View.VISIBLE);
        idleLayer.animate().alpha(1f).setStartDelay(500).setDuration(1500).start();
        handler.postDelayed(driftIdle, 5 * 60_000L);
    }

    private void exitIdle(boolean animate) {
        idle = false;
        handler.removeCallbacks(driftIdle);
        long d = animate ? 450 : 0;
        scroll.animate().alpha(1f).setStartDelay(0).setDuration(d).start();
        glow.animate().alpha(1f).setStartDelay(0).setDuration(d).start();
        gridShade.animate().alpha(0f).setStartDelay(0).setDuration(d).start();
        idleLayer.animate().alpha(0f).setStartDelay(0).setDuration(d).withEndAction(() -> idleLayer.setVisibility(View.GONE)).start();
        if (gridCards.contains(getCurrentFocus()) && !dockCards.isEmpty()) dockCards.get(0).requestFocus();
        lastInputAt = SystemClock.uptimeMillis();
        scheduleIdle();
    }

    private void updateIdleText() {
        if (idleClock == null) return;
        idleClock.setText(clock.getText());
        idleAmPm.setText(ampm.getText());
        idleDate.setText(date.getText());
        idleWeather.setText(weatherLine.getVisibility() == View.VISIBLE ? weatherLine.getText() : "");
        // Darker overnight, so a TV left on in a dark room isn't a lamp.
        int hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY);
        boolean quiet = hour >= 23 || hour < 6;
        idleDim.setBackground(new GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP,
                quiet ? new int[]{0xCC000000, 0x8C000000} : new int[]{0x99000000, 0x14000000}));
    }

    /** Nudge the clock a little every few minutes so nothing sits in one spot on the panel for hours. */
    private void driftIdleText() {
        if (!idle) return;
        java.util.Random r = new java.util.Random();
        idleText.animate().translationX(r.nextInt(dp(48)) - dp(8)).translationY(-r.nextInt(dp(40)))
                .setStartDelay(0).setDuration(3000).start();
        handler.postDelayed(driftIdle, 5 * 60_000L);
    }

    private boolean firstWallpaper = true;

    private void scheduleWallpaper(long delay) {
        handler.removeCallbacks(rotateWallpaper);
        handler.postDelayed(rotateWallpaper, Math.max(1000, delay));
    }

    /** Average the banner's vivid pixels, then push saturation so the glow reads as a colour. */
    private int sampleColor(String pkg, Drawable d) {
        Integer cached = colorCache.get(pkg);
        if (cached != null) return cached;
        int color = 0xFF3A3A3A;
        try {
            Bitmap bm = Bitmap.createBitmap(24, 14, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(bm);
            d.setBounds(0, 0, 24, 14);
            d.draw(c);
            float[] hsv = new float[3];
            double r = 0, g = 0, b = 0, w = 0;
            for (int y = 0; y < 14; y++) for (int x = 0; x < 24; x++) {
                int p = bm.getPixel(x, y);
                if (Color.alpha(p) < 128) continue;
                Color.colorToHSV(p, hsv);
                double weight = 0.05 + hsv[1] * hsv[2];
                r += Color.red(p) * weight; g += Color.green(p) * weight; b += Color.blue(p) * weight; w += weight;
            }
            bm.recycle();
            if (w > 0) {
                Color.colorToHSV(Color.rgb((int) (r / w), (int) (g / w), (int) (b / w)), hsv);
                if (hsv[1] > 0.12f) { hsv[1] = Math.max(hsv[1], 0.75f); hsv[2] = 0.85f; }
                else { hsv[1] = 0f; hsv[2] = 0.45f; }
                color = Color.HSVToColor(hsv);
            }
        } catch (RuntimeException ignored) { }
        colorCache.put(pkg, color);
        return color;
    }

    // ---------------------------------------------------------------- entrance

    private void playEntrance() {
        View header = hero.getChildAt(0);
        header.setAlpha(0f);
        header.setTranslationY(-dp(12));
        header.animate().alpha(1f).translationY(0).setDuration(500).setStartDelay(80).start();
        title.setAlpha(0f);
        title.animate().alpha(1f).setDuration(500).setStartDelay(200).start();
        for (int i = 0; i < dockRow.getChildCount(); i++) {
            View t = dockRow.getChildAt(i);
            t.setAlpha(0f);
            t.setTranslationY(dp(24));
            t.animate().alpha(1f).translationY(0).setInterpolator(new DecelerateInterpolator(2f))
                    .setDuration(450).setStartDelay(160 + i * 60L).start();
        }
    }

    // ---------------------------------------------------------------- helpers

    private boolean launch(Intent i) {
        try {
            if (!i.hasCategory(Intent.CATEGORY_LEANBACK_LAUNCHER)) i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private boolean isInstalled(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        try {
            getPackageManager().getPackageInfo(pkg, 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    private void openPackage(String pkg) {
        Intent i = getPackageManager().getLeanbackLaunchIntentForPackage(pkg);
        if (i == null) i = getPackageManager().getLaunchIntentForPackage(pkg);
        if (i != null) launch(i);
    }

    private TextView text(float sp, String family, int color) {
        TextView t = new TextView(this);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTypeface(Typeface.create(family, Typeface.NORMAL));
        t.setTextColor(color);
        return t;
    }

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private static FrameLayout.LayoutParams lp(int w, int h, int gravity, int l, int t, int r, int b) {
        FrameLayout.LayoutParams p = new FrameLayout.LayoutParams(w, h, gravity);
        p.setMargins(l, t, r, b);
        return p;
    }

    private static LinearLayout.LayoutParams llp(int w, int h, int l, int t, int r, int b) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(w, h);
        p.setMargins(l, t, r, b);
        return p;
    }

    private static int withAlpha(int c, float a) {
        return Color.argb(Math.round(a * 255), Color.red(c), Color.green(c), Color.blue(c));
    }

    private static int darken(int c, float f) {
        return Color.rgb((int) (Color.red(c) * f), (int) (Color.green(c) * f), (int) (Color.blue(c) * f));
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        int k = e.getKeyCode();
        lastInputAt = SystemClock.uptimeMillis();
        if (idle) {
            if (e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0) {
                swallowUp = k;
                exitIdle(true);
            }
            return true; // the press that wakes the screen does nothing else
        }
        if (k == swallowUp && e.getAction() == KeyEvent.ACTION_UP) {
            swallowUp = -1;
            return true;
        }
        if (e.getAction() == KeyEvent.ACTION_DOWN) scheduleIdle();
        if (movingCard != null) {
            if (k == KeyEvent.KEYCODE_DPAD_LEFT || k == KeyEvent.KEYCODE_DPAD_RIGHT) {
                if (e.getAction() == KeyEvent.ACTION_DOWN) moveDockApp(k == KeyEvent.KEYCODE_DPAD_RIGHT ? 1 : -1);
                return true;
            }
            if (k == KeyEvent.KEYCODE_DPAD_CENTER || k == KeyEvent.KEYCODE_ENTER || k == KeyEvent.KEYCODE_BACK
                    || k == KeyEvent.KEYCODE_DPAD_UP || k == KeyEvent.KEYCODE_DPAD_DOWN) {
                if (e.getAction() == KeyEvent.ACTION_UP) stopMoving();
                return true;
            }
        }
        // Menu key on the remote opens the Inputs dropdown.
        if (e.getKeyCode() == KeyEvent.KEYCODE_MENU && e.getAction() == KeyEvent.ACTION_UP && !pills.isEmpty()) {
            showInputs(pills.get(0));
            return true;
        }
        return super.dispatchKeyEvent(e);
    }

    /** 16:9 container. */
    static final class AspectFrame extends FrameLayout {
        AspectFrame(Context c) { super(c); }
        @Override protected void onMeasure(int w, int h) {
            int width = MeasureSpec.getSize(w);
            super.onMeasure(w, MeasureSpec.makeMeasureSpec(width * 9 / 16, MeasureSpec.EXACTLY));
        }
    }

    /** ScrollView that never auto-scrolls to the focused child; the activity scrolls it by row. */
    static final class HomeScrollView extends android.widget.ScrollView {
        HomeScrollView(Context c) { super(c); }
        @Override protected int computeScrollDeltaToGetChildRectOnScreen(android.graphics.Rect r) { return 0; }
    }
}

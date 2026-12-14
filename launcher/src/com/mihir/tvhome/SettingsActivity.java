package com.mihir.tvhome;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.RenderEffect;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Home settings: a full-screen page with sections on the left and their options on the right,
 * opened from the Settings button or OK on the clock. Changes save as they're made; the home picks
 * them up when it comes back to the front.
 */
public class SettingsActivity extends Activity {

    // {key, glyph, title}
    private static final String[][] SECTIONS = {
            {"look", "◐", "Look & photos"}, {"weather", "☁︎", "Weather"}, {"calendar", "▦", "Calendar"},
            {"fantasy", "◎", "Fantasy scoreboard"}, {"quick", "◉", "Quick buttons"}, {"guest", "▣", "Guest Wi-Fi"},
            {"music", "♪", "Now playing"},
            {"idle", "◷", "Smart idle"}, {"updates", "↑", "Updates"}, {"tv", "⚙", "TV settings"}, {"about", "ⓘ", "About"}};

    private SharedPreferences prefs;
    private LinearLayout sectionList, rows;
    private TextView pageTitle;
    private ScrollView scroller;
    private final List<View> sectionViews = new ArrayList<>();
    private int section;
    private Runnable page;         // what the right side shows: a section, or a page inside one
    private boolean dirty;         // something changed: tell the home on the way out
    private boolean rebuilding;    // redrawing the right side: focus jumps then aren't the user moving
    private String updateStatus;   // the last update check's result
    private String query = "", searchStatus;
    private final List<String[]> places = new ArrayList<>(); // location search results: {name, region, lat, lon}
    private final Map<String, Bitmap> thumbs = new HashMap<>();

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = Home.prefs(this);
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        setContentView(buildUi());
        String start = getIntent().getStringExtra("section");
        int s = 0;
        for (int i = 0; i < SECTIONS.length; i++) if (SECTIONS[i][0].equals(start)) s = i;
        showSection(s);
        sectionViews.get(s).requestFocus();
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (dirty) Home.changed(this);
        dirty = false;
    }

    @Override
    public void onBackPressed() {
        View f = getCurrentFocus();
        if (page != sectionPage(section)) { showSection(section); focusRow(0); } // a page inside a section: back to it
        else if (f != null && !sectionViews.contains(f)) sectionViews.get(section).requestFocus();
        else finish();
    }

    // ---------------------------------------------------------------- layout

    private View buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(0xFF0B0B0F);
        ImageView photo = new ImageView(this);
        photo.setScaleType(ImageView.ScaleType.CENTER_CROP);
        root.addView(photo, new FrameLayout.LayoutParams(-1, -1));
        loadBackdrop(photo);
        View shade = new View(this);
        shade.setBackgroundColor(0xD90B0B10);
        root.addView(shade, new FrameLayout.LayoutParams(-1, -1));

        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);
        TextView title = text(24, "sans-serif-medium", Color.WHITE);
        title.setText("Home settings");
        left.addView(title, llp(-1, -2, dp(12), 0, 0, dp(18)));
        sectionList = new LinearLayout(this);
        sectionList.setOrientation(LinearLayout.VERTICAL);
        for (int i = 0; i < SECTIONS.length; i++) sectionList.addView(sectionRow(i), llp(-1, dp(40), 0, 0, 0, dp(4)));
        left.addView(sectionList);
        root.addView(left, lp(dp(300), -1, Gravity.START | Gravity.TOP, dp(44), dp(34), 0, dp(24)));

        LinearLayout right = new LinearLayout(this);
        right.setOrientation(LinearLayout.VERTICAL);
        pageTitle = text(20, "sans-serif-medium", Color.WHITE);
        right.addView(pageTitle, llp(-1, -2, dp(4), 0, 0, dp(14)));
        scroller = new ScrollView(this);
        scroller.setVerticalScrollBarEnabled(false);
        scroller.setClipToPadding(false);
        scroller.setPadding(0, dp(4), 0, dp(24));
        rows = new LinearLayout(this);
        rows.setOrientation(LinearLayout.VERTICAL);
        scroller.addView(rows, new FrameLayout.LayoutParams(-1, -2));
        right.addView(scroller, new LinearLayout.LayoutParams(-1, 0, 1));
        TextView hint = text(10, "sans-serif", 0x80FFFFFF);
        hint.setText("OK to change  ·  Back to go back");
        right.addView(hint, llp(-2, -2, dp(4), dp(10), 0, 0));
        root.addView(right, lp(-1, -1, Gravity.START | Gravity.TOP, dp(380), dp(38), dp(48), dp(26)));
        return root;
    }

    /** The photo the home is showing, blurred behind everything. */
    private void loadBackdrop(ImageView into) {
        String file = prefs.getString("current_photo", null);
        if (file == null) return;
        new Thread(() -> {
            Bitmap bm = null;
            try (InputStream in = getAssets().open("wallpapers/" + file)) {
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inSampleSize = 4;
                bm = BitmapFactory.decodeStream(in, null, o);
            } catch (Exception ignored) { }
            Bitmap result = bm;
            runOnUiThread(() -> {
                into.setImageBitmap(result);
                if (Build.VERSION.SDK_INT >= 31) into.setRenderEffect(RenderEffect.createBlurEffect(dp(20), dp(20), Shader.TileMode.CLAMP));
            });
        }).start();
    }

    private View sectionRow(int i) {
        LinearLayout r = new LinearLayout(this);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(dp(10), 0, dp(12), 0);
        r.setFocusable(true);
        r.setId(View.generateViewId());
        TextView glyph = text(16, "sans-serif", Color.WHITE);
        glyph.setText(SECTIONS[i][1]);
        glyph.setGravity(Gravity.CENTER);
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor(0x26FFFFFF);
        glyph.setBackground(circle);
        r.addView(glyph, new LinearLayout.LayoutParams(dp(28), dp(28)));
        TextView label = text(14, "sans-serif-medium", 0xD9FFFFFF);
        label.setText(SECTIONS[i][2]);
        label.setSingleLine(true);
        r.addView(label, llp(-2, -2, dp(12), 0, 0, 0));
        r.setBackground(round(Color.TRANSPARENT, dp(14)));
        r.setOnFocusChangeListener((v, has) -> {
            if (has && !rebuilding && section != i) showSection(i);
            styleSections();
        });
        r.setOnClickListener(v -> {
            if ("tv".equals(SECTIONS[i][0])) launch(new Intent(Settings.ACTION_SETTINGS));
            else focusRow(0);
        });
        r.setOnKeyListener((v, code, e) -> {
            if (code == KeyEvent.KEYCODE_DPAD_RIGHT && e.getAction() == KeyEvent.ACTION_DOWN) { focusRow(0); return true; }
            return false;
        });
        r.setNextFocusLeftId(r.getId());
        sectionViews.add(r);
        return r;
    }

    private void styleSections() {
        View focus = getCurrentFocus();
        for (int i = 0; i < sectionViews.size(); i++) {
            LinearLayout r = (LinearLayout) sectionViews.get(i);
            boolean focused = r == focus, current = i == section;
            ((GradientDrawable) r.getBackground()).setColor(focused ? 0xF2FFFFFF : current ? 0x24FFFFFF : Color.TRANSPARENT);
            ((TextView) r.getChildAt(0)).setTextColor(focused ? 0xFF111111 : Color.WHITE);
            ((GradientDrawable) r.getChildAt(0).getBackground()).setColor(focused ? 0x1A000000 : 0x26FFFFFF);
            ((TextView) r.getChildAt(1)).setTextColor(focused ? 0xFF111111 : current ? Color.WHITE : 0xB3FFFFFF);
        }
    }

    // ---------------------------------------------------------------- pages

    private final Map<Integer, Runnable> pages = new HashMap<>();

    private Runnable sectionPage(int i) {
        Runnable p = pages.get(i);
        if (p != null) return p;
        switch (SECTIONS[i][0]) {
            case "look": p = this::lookPage; break;
            case "weather": p = this::weatherPage; break;
            case "calendar": p = this::calendarPage; break;
            case "fantasy": p = this::fantasyPage; break;
            case "quick": p = this::quickPage; break;
            case "guest": p = this::guestPage; break;
            case "music": p = this::musicPage; break;
            case "idle": p = this::idlePage; break;
            case "updates": p = this::updatesPage; break;
            case "tv": p = this::tvPage; break;
            default: p = this::aboutPage;
        }
        pages.put(i, p);
        return p;
    }

    private void showSection(int i) {
        section = i;
        page = sectionPage(i);
        render(-1);
        scroller.scrollTo(0, 0);
        styleSections();
    }

    /** Rebuild the right side, keeping focus on row number keep (-1: leave focus where it is). */
    private void render(int keep) {
        if (keep < 0 && rows.hasFocus()) keep = focusedRow(); // don't let focus fall out of a page that redraws
        rebuilding = true;
        rows.removeAllViews();
        pageTitle.setText(page == sectionPage(section) ? SECTIONS[section][2] : pageTitle.getText());
        page.run();
        rebuilding = false;
        if (keep >= 0) focusRow(keep);
        else if (!rows.hasFocus() && getCurrentFocus() != sectionViews.get(section)) sectionViews.get(section).requestFocus();
        styleSections();
    }

    /** Go to a page inside the current section (Back returns to the section). */
    private void open(Runnable p) {
        page = p;
        render(0);
        scroller.scrollTo(0, 0);
    }

    /** After a change: redraw this page with the same row focused. */
    private void refresh() {
        render(focusedRow());
    }

    private void lookPage() {
        choice("Day & night", "Same place: each photo turns golden, then blue, then moonlit with the sun over your home. "
                        + "Different places: real night skies after dark.",
                new String[]{"Same place", "Different places", "Off"}, new String[]{"same", "different", "off"},
                prefs.getString("daynight", "same"), v -> prefs.edit().putString("daynight", v).apply());
        choice("Each photo stays", null, new String[]{"5 minutes", "10 minutes", "15 minutes", "30 minutes", "1 hour"},
                new String[]{"5", "10", "15", "30", "60"}, String.valueOf(Home.photoMinutes(this)),
                v -> prefs.edit().putInt("photo_minutes", Integer.parseInt(v)).apply());
        choice("Clock", null, new String[]{"Same as TV", "12 hour", "24 hour"}, new String[]{"tv", "12", "24"},
                prefs.getString("clock", "tv"), v -> prefs.edit().putString("clock", v).apply());
        List<String> day = new ArrayList<>(), other = new ArrayList<>();
        try {
            for (String w : getAssets().list("wallpapers")) {
                if (!w.endsWith(".jpg") || w.matches(".*-(golden|blue|night)\\.jpg")) continue;
                (w.startsWith("day-") ? day : other).add(w);
            }
        } catch (java.io.IOException ignored) { }
        header("PLACES");
        for (String w : day) photo(w);
        header("NIGHT AND SUNSET PHOTOS  ·  USED BY DIFFERENT PLACES");
        for (String w : other) photo(w);
    }

    private void photo(String file) {
        Set<String> hidden = Home.hiddenPhotos(this);
        ImageView thumb = new ImageView(this);
        thumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
        thumb.setClipToOutline(true);
        thumb.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View v, Outline o) { o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), dp(6)); }
        });
        Bitmap cached = thumbs.get(file);
        if (cached != null) thumb.setImageBitmap(cached);
        else new Thread(() -> {
            try (InputStream in = getAssets().open("wallpapers/" + file)) {
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inSampleSize = 16;
                Bitmap bm = BitmapFactory.decodeStream(in, null, o);
                runOnUiThread(() -> { thumbs.put(file, bm); thumb.setImageBitmap(bm); });
            } catch (Exception ignored) { }
        }).start();
        LinearLayout r = row(photoName(file), null, check(!hidden.contains(file)), () -> {
            Set<String> h = Home.hiddenPhotos(this);
            if (!h.remove(file)) h.add(file);
            prefs.edit().putStringSet("hidden_photos", h).apply();
        });
        r.addView(thumb, 0, llp(dp(80), dp(45), 0, 0, dp(14), 0));
    }

    private String photoName(String file) {
        for (String s : getResources().getStringArray(R.array.photo_names)) {
            int bar = s.indexOf('|');
            if (bar > 0 && s.substring(0, bar).equals(file)) return s.substring(bar + 1);
        }
        return file;
    }

    private void weatherPage() {
        link("Location", "For the weather, and where the sun is for day & night", Home.place(this), () -> open(this::locationPage));
        choice("Temperature", null, new String[]{"°F", "°C"}, new String[]{"f", "c"}, Home.fahrenheit(this) ? "f" : "c",
                v -> prefs.edit().putBoolean("fahrenheit", "f".equals(v)).apply());
        toggle("Weather effects", "Rain, snow, fog or a storm over the photo when that's the weather outside",
                prefs.getBoolean("fx_weather", true), on -> prefs.edit().putBoolean("fx_weather", on).apply());
    }

    /** Search Open-Meteo's place names (free, no account) and pick one. */
    private void locationPage() {
        pageTitle.setText("Location");
        EditText box = input(query, "Type a town or city, then OK");
        box.setOnEditorActionListener((v, action, e) -> {
            query = box.getText().toString().trim();
            if (!query.isEmpty()) search(query);
            return true;
        });
        for (String[] p : places) {
            link(p[0], p[1], null, () -> {
                prefs.edit().putString("weather_place", p[0] + (p[1].isEmpty() ? "" : ", " + p[1].split(",")[0]))
                        .putString("weather_lat", p[2]).putString("weather_lon", p[3]).apply();
                dirty = true;
                places.clear();
                query = "";
                showSection(section);
                focusRow(0);
            });
        }
        if (searchStatus != null) note(searchStatus);
        if (places.isEmpty()) box.requestFocus();
    }

    private void search(String q) {
        searchStatus = "Searching…";
        places.clear();
        render(-1);
        new Thread(() -> {
            List<String[]> found = new ArrayList<>();
            String status = null;
            try {
                JSONObject j = new JSONObject(get("https://geocoding-api.open-meteo.com/v1/search?count=8&language=en&format=json&name="
                        + URLEncoder.encode(q, "UTF-8")));
                JSONArray results = j.optJSONArray("results");
                for (int i = 0; results != null && i < results.length(); i++) {
                    JSONObject r = results.getJSONObject(i);
                    String region = r.optString("admin1", "");
                    String country = r.optString("country", "");
                    found.add(new String[]{r.getString("name"), region.isEmpty() ? country : region + ", " + country,
                            String.format(Locale.US, "%.4f", r.getDouble("latitude")),
                            String.format(Locale.US, "%.4f", r.getDouble("longitude"))});
                }
                if (found.isEmpty()) status = "Nothing found for \"" + q + "\"";
            } catch (Exception e) {
                status = "Couldn't search: no internet?";
            }
            String s = status;
            runOnUiThread(() -> {
                if (!found.isEmpty()) { // done typing: put the keyboard away so the results show
                    getSystemService(android.view.inputmethod.InputMethodManager.class)
                            .hideSoftInputFromWindow(rows.getWindowToken(), 0);
                }
                searchStatus = s;
                places.addAll(found);
                render(found.isEmpty() ? -1 : 1);
            });
        }).start();
    }

    private void calendarPage() {
        List<CalendarChoice.Cal> cals = CalendarChoice.all(this);
        Set<Long> chosen = CalendarChoice.chosen(this);
        if (cals.isEmpty()) note("No calendars on this TV, or calendar access isn't allowed.");
        for (CalendarChoice.Cal cal : cals) {
            toggle(cal.name, cal.synced ? null : "Not on the TV yet: ticking it starts syncing it", chosen.contains(cal.id), on -> {
                Set<Long> ids = CalendarChoice.chosen(this);
                if (on) {
                    ids.add(cal.id);
                    if (!cal.synced) CalendarChoice.startSyncing(this, cal.id);
                } else {
                    ids.remove(cal.id);
                }
                CalendarChoice.save(this, ids);
            });
        }
    }

    private void fantasyPage() {
        SharedPreferences f = FantasyService.prefs(this);
        choice("Scoreboard", "Auto puts it over what you're watching only while games in your matchups are live",
                new String[]{"Auto", "On", "Off"}, new String[]{FantasyService.MODE_AUTO, FantasyService.MODE_ON, FantasyService.MODE_OFF},
                FantasyService.mode(this), v -> {
                    f.edit().putString("mode", v).apply();
                    FantasyService.sync(this);
                });
        header("LEAGUES");
        List<String[]> leagues = FantasyService.knownLeagues(this);
        if (leagues.isEmpty()) note("Leagues appear once the scoreboard has run.");
        for (String[] league : leagues) {
            toggle(league[1], null, !FantasyService.hiddenLeagues(this).contains(league[0]), on -> {
                Set<String> hidden = FantasyService.hiddenLeagues(this);
                if (on) hidden.remove(league[0]); else hidden.add(league[0]);
                hidden.remove("");
                f.edit().putString("hidden_leagues", android.text.TextUtils.join(",", hidden)).apply();
                FantasyService.settingsChanged();
            });
        }
        header("ON THE CARD");
        String[][] options = {{"compact", "Compact card", "One line per league", "false"}, {"proj", "Projected finals", null, "true"},
                {"win", "Win chance", null, "true"}, {"left", "Players left", null, "true"},
                {"warn", "Lineup warnings", "Injured, on a bye or an empty spot, before kickoff", "true"},
                {"tds", "Touchdown alerts", null, "true"}};
        for (String[] o : options) {
            toggle(o[1], o[2], f.getBoolean(o[0], Boolean.parseBoolean(o[3])), on -> {
                f.edit().putBoolean(o[0], on).apply();
                FantasyService.settingsChanged();
            });
        }
    }

    private void quickPage() {
        String[][] buttons = {{"inputs", "Inputs", "HDMI inputs and Live TV"}, {"wifi", "Network", "Shows the network; opens network settings"},
                {"guest", "Guest Wi-Fi", "A code guests scan with their phone to join your Wi-Fi"},
                {"sleep", "Sleep timer", "Same as the remote's Sleep button: each press adds time"},
                {"picture", "Picture", "Sony's picture modes and adjustments"}, {"screensaver", "Screensaver", "Starts Living Decor now"}};
        for (String[] b : buttons) {
            toggle(b[1], b[2], Home.quickButton(this, b[0]), on -> prefs.edit().putBoolean("qb_" + b[0], on).apply());
        }
        note("Settings is always there: it opens this page.");
    }

    private void guestPage() {
        String ssid = GuestWifi.ssid(this);
        boolean open = GuestWifi.isOpen(this);
        link("Network name", "The Wi-Fi guests join: your guest network, if you have one", ssid.isEmpty() ? "Not set" : ssid,
                () -> open(this::guestNamePage));
        if (!open) {
            link("Password", "Kept only on this TV, never in the project", GuestWifi.password(this).isEmpty() ? "Not set" : "••••••••",
                    () -> open(this::guestPasswordPage));
        }
        choice("Security", "WPA2 / WPA3 fits almost every home network", new String[]{"WPA2 / WPA3", "WPA3 only", "None (open)"},
                new String[]{"wpa", "sae", "open"}, GuestWifi.security(this), v -> prefs.edit().putString("guest_security", v).apply());
        if (!open) {
            toggle("Show the password", "Next to the code, for anyone who'd rather type it", GuestWifi.showPassword(this),
                    on -> prefs.edit().putBoolean("guest_show_password", on).apply());
        }
        link("Show the code", GuestWifi.ready(this) ? "What guests see" : "Add the network name and password first", null, () -> {
            if (dirty) Home.changed(this);
            startActivity(new Intent(this, MainActivity.class).putExtra("guest_wifi", true));
        });
        note("Typing with the remote is slow: the remote in the Google TV or Google Home app on your phone has a keyboard.");
    }

    private void guestNamePage() {
        pageTitle.setText("Network name");
        EditText box = input(GuestWifi.ssid(this), "Exactly as phones show it");
        box.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        box.setOnEditorActionListener((v, action, e) -> {
            prefs.edit().putString("guest_ssid", box.getText().toString()).apply();
            dirty = true;
            showSection(section);
            focusRow(0);
            return true;
        });
        note("Capitals and spaces count: type it the way it appears in a phone's Wi-Fi list, then OK.");
        box.requestFocus();
    }

    private void guestPasswordPage() {
        pageTitle.setText("Password");
        EditText box = input(GuestWifi.password(this), "The Wi-Fi password");
        box.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        box.setOnEditorActionListener((v, action, e) -> {
            prefs.edit().putString("guest_password", box.getText().toString()).apply();
            dirty = true;
            showSection(section);
            focusRow(1);
            return true;
        });
        note("Saved only on this TV. Capitals count. Press OK when it's in.");
        box.requestFocus();
    }

    private void musicPage() {
        toggle("Show what's playing", "Song, artist and cover with play, pause and skip on the home screen, and big in Smart idle",
                Home.nowPlaying(this), on -> prefs.edit().putBoolean("now_playing", on).apply());
        note(new NowPlaying(this, c -> { }).allowed() ? "Allowed to see what's playing."
                : "Not allowed yet: run launcher/build-and-install.sh from the PC once to allow it.");
    }

    private void idlePage() {
        choice("Start after", "Everything but the photo and a big clock fades away, darker overnight. Any button brings it back.",
                new String[]{"5 minutes", "10 minutes", "15 minutes", "30 minutes", "Never"}, new String[]{"5", "10", "15", "30", "0"},
                String.valueOf(prefs.getInt("idle_minutes", 10)), v -> prefs.edit().putInt("idle_minutes", Integer.parseInt(v)).apply());
    }

    private void updatesPage() {
        toggle("Check for updates", "Looks on GitHub and your PC each time you go to the home screen, and every half hour while it sits idle",
                Home.updatesOn(this), on -> prefs.edit().putBoolean("updates", on).apply());
        toggle("Install automatically", "A new build installs by itself and the home restarts on it, no questions. Off: an Update button appears instead",
                Home.autoUpdate(this), on -> prefs.edit().putBoolean("auto_update", on).apply());
        link("Your PC", "For builds made on the PC (tools/serve-update.py)", Home.updateSource(this), () -> open(this::sourcePage));
        String available = Updater.available(this);
        if (available != null) {
            link("Install version " + available, "From " + Updater.availableFrom(this) + ". The home restarts on it", null, () -> {
                updateStatus = "Downloading…";
                refresh();
                Updater.install(this, (v, err) -> {
                    updateStatus = err != null ? err : "Installing… confirm on screen if Android asks";
                    refresh();
                });
            });
        }
        link("Check now", updateStatus, null, () -> {
            updateStatus = "Checking…";
            refresh();
            Updater.check(this, (v, err) -> {
                updateStatus = err != null ? err : v != null ? "Version " + v + " is ready to install" : "Up to date";
                refresh();
            });
        });
        String github = Home.updateGithub(this);
        note(github.isEmpty() ? "GitHub updates are off (update_github in config.xml)."
                : "Also checks GitHub: " + github.replaceFirst("^https?://github\\.com/", "").replaceFirst("/releases.*$", "")
                        + ", built from each change to main.");
        note("Installed: version " + Updater.installedName(this));
    }

    private void sourcePage() {
        pageTitle.setText("Your PC");
        EditText box = input(Home.updateSource(this), "http://your-pc-address:8765");
        box.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        box.setOnEditorActionListener((v, action, e) -> {
            prefs.edit().putString("update_source", box.getText().toString().trim().replaceAll("/+$", "")).apply();
            showSection(section);
            focusRow(2);
            return true;
        });
        note("The PC prints this address when you run tools/serve-update.py.");
        box.requestFocus();
    }

    private void tvPage() {
        link("All TV settings", "Android's own settings: network, accounts, apps, sound and more", null,
                () -> launch(new Intent(Settings.ACTION_SETTINGS)));
        link("Picture", "Sony's picture modes and adjustments", null, () -> launch(new Intent(Settings.ACTION_DISPLAY_SETTINGS)));
        link("Sound", null, null, () -> launch(new Intent(Settings.ACTION_SOUND_SETTINGS)));
        link("Network", null, null, () -> launch(new Intent(Settings.ACTION_WIFI_SETTINGS)));
    }

    private void aboutPage() {
        note("Version " + Updater.installedName(this));
        note("To go back to the stock Google TV home, run RESTORE-TV.cmd on the PC.");
        note("Photos: Wikimedia Commons Featured Pictures (credits in the project). Weather and place search: Open-Meteo. "
                + "Ideas from tv-home and couch-tv.");
    }

    // ---------------------------------------------------------------- rows

    private void header(String label) {
        TextView h = text(10, "sans-serif-medium", 0x80FFFFFF);
        h.setText(label);
        h.setLetterSpacing(0.16f);
        rows.addView(h, llp(-1, -2, dp(6), dp(14), 0, dp(8)));
    }

    private void note(String s) {
        TextView n = text(11, "sans-serif", 0x99FFFFFF);
        n.setText(s);
        rows.addView(n, llp(-1, -2, dp(6), dp(6), dp(6), dp(8)));
    }

    /** A focusable row: title, an optional line under it, and something on the right. OK runs the action. */
    private LinearLayout row(String title, String sub, View trailing, Runnable action) {
        LinearLayout r = new LinearLayout(this);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(dp(16), dp(10), dp(16), dp(10));
        r.setMinimumHeight(dp(48));
        r.setFocusable(true);
        r.setId(View.generateViewId());
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView t = text(14, "sans-serif-medium", Color.WHITE);
        t.setText(title);
        texts.addView(t);
        TextView s = null;
        if (sub != null) {
            s = text(10.5f, "sans-serif", 0x99FFFFFF);
            s.setText(sub);
            texts.addView(s, llp(-1, -2, 0, dp(3), 0, 0));
        }
        r.addView(texts, new LinearLayout.LayoutParams(0, -2, 1));
        if (trailing != null) {
            boolean circle = "check".equals(trailing.getTag());
            r.addView(trailing, circle ? llp(dp(22), dp(22), dp(16), 0, 0, 0) : llp(-2, -2, dp(16), 0, 0, 0));
        }
        GradientDrawable bg = round(0x14FFFFFF, dp(14));
        r.setBackground(bg);
        TextView subView = s;
        r.setOnFocusChangeListener((v, has) -> {
            bg.setColor(has ? 0xF2FFFFFF : 0x14FFFFFF);
            t.setTextColor(has ? 0xFF111111 : Color.WHITE);
            if (subView != null) subView.setTextColor(has ? 0xFF555555 : 0x99FFFFFF);
            if (trailing instanceof TextView && !"check".equals(trailing.getTag())) {
                ((TextView) trailing).setTextColor(has ? 0xFF333333 : 0xB3FFFFFF);
            }
        });
        r.setOnClickListener(v -> {
            if (action == null) return;
            action.run();
            dirty = true;
            if (page != null && rows.indexOfChild(r) >= 0) refresh();
        });
        r.setNextFocusLeftId(sectionViews.get(section).getId());
        r.setNextFocusRightId(r.getId());
        rows.addView(r, llp(-1, -2, 0, 0, 0, dp(8)));
        return r;
    }

    private void choice(String title, String sub, String[] labels, String[] values, String current, Consumer<String> set) {
        int i = Math.max(0, Arrays.asList(values).indexOf(current));
        row(title, sub, value(labels[i]), () -> set.accept(values[(i + 1) % values.length]));
    }

    private void toggle(String title, String sub, boolean on, Consumer<Boolean> set) {
        row(title, sub, check(on), () -> set.accept(!on));
    }

    private void link(String title, String sub, String value, Runnable action) {
        row(title, sub, value(value == null ? "›" : value + "  ›"), action);
    }

    private TextView value(String s) {
        TextView v = text(13, "sans-serif", 0xB3FFFFFF);
        v.setText(s);
        v.setSingleLine(true);
        return v;
    }

    /** A green tick in a circle when on, an empty ring when off. */
    private TextView check(boolean on) {
        TextView c = text(12, "sans-serif-medium", Color.WHITE);
        c.setTag("check");
        c.setText(on ? "✓" : "");
        c.setGravity(Gravity.CENTER);
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(on ? 0xFF30D158 : Color.TRANSPARENT);
        d.setStroke(dp(on ? 0 : 2), 0x66FFFFFF);
        c.setBackground(d);
        return c;
    }

    private EditText input(String value, String hint) {
        EditText box = new EditText(this);
        box.setText(value);
        box.setHint(hint);
        box.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        box.setTextColor(Color.WHITE);
        box.setHintTextColor(0x80FFFFFF);
        box.setSingleLine(true);
        box.setImeOptions(EditorInfo.IME_ACTION_DONE);
        box.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS);
        box.setPadding(dp(16), 0, dp(16), 0);
        GradientDrawable bg = round(0x26FFFFFF, dp(14));
        bg.setStroke(dp(1), 0x40FFFFFF);
        box.setBackground(bg);
        box.setOnFocusChangeListener((v, has) -> bg.setStroke(dp(has ? 2 : 1), has ? Color.WHITE : 0x40FFFFFF));
        box.setNextFocusLeftId(sectionViews.get(section).getId());
        box.setSelection(box.getText().length());
        rows.addView(box, llp(-1, dp(50), 0, 0, 0, dp(12)));
        return box;
    }

    // ---------------------------------------------------------------- helpers

    private int focusedRow() {
        View f = getCurrentFocus();
        int n = 0;
        for (int i = 0; i < rows.getChildCount(); i++) {
            View c = rows.getChildAt(i);
            if (!c.isFocusable()) continue;
            if (c == f) return n;
            n++;
        }
        return -1;
    }

    private void focusRow(int n) {
        for (int i = 0; i < rows.getChildCount(); i++) {
            View c = rows.getChildAt(i);
            if (!c.isFocusable()) continue;
            if (n-- <= 0) { c.requestFocus(); return; }
        }
    }

    private void launch(Intent i) {
        try {
            startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (RuntimeException ignored) { }
    }

    private static String get(String url) throws java.io.IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(8000);
        c.setReadTimeout(8000);
        try (InputStream in = c.getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
            return out.toString("UTF-8");
        } finally {
            c.disconnect();
        }
    }

    private TextView text(float sp, String family, int color) {
        TextView t = new TextView(this);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTypeface(Typeface.create(family, Typeface.NORMAL));
        t.setTextColor(color);
        return t;
    }

    private GradientDrawable round(int color, int radius) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(radius);
        return d;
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
}

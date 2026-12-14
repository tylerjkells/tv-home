package com.mihir.tvhome;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * The fantasy scoreboard: a small card in the top-right corner over whatever is playing, with
 * touchdown alerts sliding in under it. Runs while the mode is Auto or On (Auto only shows the card
 * while games in your matchups are live) and hides while the home screen itself is showing.
 * Mode and display options live in the "fantasy" preferences; the clock menu on the home screen edits them.
 */
public class FantasyService extends Service {

    static final String TAG = "tvhome-fantasy";
    static final String MODE_AUTO = "auto", MODE_ON = "on", MODE_OFF = "off";
    static final int CARD_WIDTH_DP = 236;

    private static FantasyService running;
    private static boolean homeShowing;

    static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("fantasy", MODE_PRIVATE);
    }

    static String mode(Context c) {
        return prefs(c).getString("mode", MODE_AUTO);
    }

    /** Start or stop the service to match the saved mode. */
    static void sync(Context c) {
        Intent i = new Intent(c, FantasyService.class);
        boolean wanted = !MODE_OFF.equals(mode(c)) && Settings.canDrawOverlays(c)
                && (!c.getString(R.string.sleeper_username).isEmpty() || !prefs(c).getString("espn_league", "").isEmpty());
        if (wanted) c.startForegroundService(i);
        else c.stopService(i);
    }

    /**
     * The ESPN login, handed over by the install script with "am start ... --es espn_s2 ..." so it
     * lives in this app's private storage rather than in the APK (which any app can read).
     */
    static void saveEspnLogin(Context c, String league, String s2, String swid) {
        prefs(c).edit().putString("espn_league", league == null ? "" : league.trim())
                .putString("espn_s2", s2 == null ? "" : s2.trim()).putString("espn_swid", swid == null ? "" : swid.trim()).apply();
        c.stopService(new Intent(c, FantasyService.class)); // restart with the new login
        sync(c);
    }

    static void setHomeShowing(boolean showing) {
        homeShowing = showing;
        if (running != null) running.render();
    }

    /** Display options changed in the clock menu. */
    static void settingsChanged() {
        if (running != null) running.render();
    }

    /** Leagues found so far, as {id, name} pairs, for the settings menu. */
    static List<String[]> knownLeagues(Context c) {
        List<String[]> out = new ArrayList<>();
        try {
            JSONArray a = new JSONArray(prefs(c).getString("leagues", "[]"));
            for (int i = 0; i < a.length(); i++) out.add(new String[]{a.getJSONObject(i).getString("id"), a.getJSONObject(i).getString("name")});
        } catch (JSONException ignored) { }
        return out;
    }

    static Set<String> hiddenLeagues(Context c) {
        return new HashSet<>(Arrays.asList(TextUtils.split(prefs(c).getString("hidden_leagues", ""), ",")));
    }

    /** A copy of one league's matchup for the UI thread. */
    static final class Matchup {
        String id, name, myName, theirName, myRecord, theirRecord, warning;
        double myPoints, theirPoints, myProjected, theirProjected;
        int myLeft, theirLeft, winChance;
        boolean live, done;
        long kickoff;
    }

    private HandlerThread thread;
    private Handler worker;
    private final Handler main = new Handler(Looper.getMainLooper());
    private FantasyData data;
    private WindowManager windows;
    private LinearLayout root, card, alerts;
    private List<Matchup> latest = new ArrayList<>();

    // ---------------------------------------------------------------- lifecycle

    @Override
    public void onCreate() {
        super.onCreate();
        running = this;
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel("fantasy", "Fantasy scoreboard", NotificationManager.IMPORTANCE_MIN));
        Notification n = new Notification.Builder(this, "fantasy")
                .setSmallIcon(R.drawable.ic_home).setContentTitle("Fantasy scoreboard").setOngoing(true).build();
        if (Build.VERSION.SDK_INT >= 34) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        else startForeground(1, n);

        try {
            buildWindow();
        } catch (RuntimeException e) { // "display over other apps" was taken away
            Log.w(TAG, "can't draw over other apps: " + e);
            stopSelf();
        }
        SharedPreferences p = prefs(this);
        data = new FantasyData(getString(R.string.sleeper_username), p.getString("espn_league", ""),
                p.getString("espn_s2", ""), p.getString("espn_swid", ""));
        thread = new HandlerThread("fantasy");
        thread.start();
        worker = new Handler(thread.getLooper());
        worker.post(poll);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        render();
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        running = null;
        worker.removeCallbacksAndMessages(null);
        thread.quitSafely();
        main.removeCallbacksAndMessages(null);
        if (root != null && root.isAttachedToWindow()) windows.removeView(root);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // ---------------------------------------------------------------- polling (worker thread)

    private final Runnable poll = new Runnable() {
        @Override public void run() {
            long delay;
            try {
                List<FantasyData.Touchdown> tds = data.refresh();
                List<Matchup> views = snapshot();
                saveLeagueNames();
                main.post(() -> {
                    latest = views;
                    render();
                    for (FantasyData.Touchdown td : tds) showTouchdown(td);
                });
                delay = data.nextDelay();
            } catch (IOException | JSONException | RuntimeException e) {
                Log.w(TAG, "refresh failed: " + e);
                delay = 2 * FantasyData.MINUTE;
            }
            worker.postDelayed(this, delay);
        }
    };

    private List<Matchup> snapshot() {
        List<Matchup> out = new ArrayList<>();
        for (FantasyData.League l : data.leagues) {
            if (l.me == null || l.them == null) continue;
            Matchup v = new Matchup();
            v.id = l.id;
            v.name = l.name;
            v.myName = l.me.name;
            v.theirName = l.them.name;
            v.myRecord = l.me.record;
            v.theirRecord = l.them.record;
            v.warning = l.me.warning;
            v.myPoints = l.me.points;
            v.theirPoints = l.them.points;
            v.myProjected = l.me.projected;
            v.theirProjected = l.them.projected;
            v.myLeft = l.me.toPlay + l.me.playing;
            v.theirLeft = l.them.toPlay + l.them.playing;
            v.winChance = l.winChance;
            v.live = l.live;
            v.done = l.done;
            v.kickoff = l.nextKickoff;
            out.add(v);
        }
        return out;
    }

    private void saveLeagueNames() throws JSONException {
        JSONArray a = new JSONArray();
        for (FantasyData.League l : data.leagues) a.put(new JSONObject().put("id", l.id).put("name", l.name));
        prefs(this).edit().putString("leagues", a.toString()).apply();
    }

    // ---------------------------------------------------------------- card (main thread)

    private void buildWindow() {
        windows = getSystemService(WindowManager.class);
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.END);
        root.setClipChildren(false);

        card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(14), dp(12), dp(14), dp(12));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(14));
        bg.setColor(0xD9141418);
        bg.setStroke(dp(1), 0x1FFFFFFF);
        card.setBackground(bg);
        card.setVisibility(View.GONE);
        root.addView(card, new LinearLayout.LayoutParams(dp(CARD_WIDTH_DP), -2));

        alerts = new LinearLayout(this);
        alerts.setOrientation(LinearLayout.VERTICAL);
        alerts.setGravity(Gravity.END);
        root.addView(alerts, new LinearLayout.LayoutParams(dp(CARD_WIDTH_DP), -2));

        WindowManager.LayoutParams p = new WindowManager.LayoutParams(-2, -2,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        p.gravity = Gravity.TOP | Gravity.END;
        p.x = dp(28);
        p.y = dp(24);
        p.setTitle("Fantasy scoreboard");
        windows.addView(root, p);
    }

    void render() {
        if (card == null) return;
        SharedPreferences prefs = prefs(this);
        Set<String> hidden = hiddenLeagues(this);
        List<Matchup> shown = new ArrayList<>();
        boolean anyLive = false;
        for (Matchup v : latest) if (!hidden.contains(v.id)) { shown.add(v); anyLive |= v.live; }
        boolean visible = !homeShowing && !shown.isEmpty() && (MODE_ON.equals(mode(this)) || anyLive);

        card.removeAllViews();
        card.setVisibility(visible ? View.VISIBLE : View.GONE);
        if (!visible) return;
        boolean showProj = prefs.getBoolean("proj", true), showWin = prefs.getBoolean("win", true),
                showLeft = prefs.getBoolean("left", true);
        if (prefs.getBoolean("compact", false)) {
            renderCompact(shown, showWin);
            return;
        }
        card.setPadding(dp(14), dp(12), dp(14), dp(12));
        for (int i = 0; i < shown.size(); i++) {
            Matchup v = shown.get(i);
            if (i > 0) {
                View rule = new View(this);
                rule.setBackgroundColor(0x1FFFFFFF);
                card.addView(rule, lp(-1, dp(1), 0, dp(10), 0, dp(10)));
            }
            LinearLayout head = new LinearLayout(this);
            TextView name = text(9, "sans-serif-medium", 0x99FFFFFF);
            name.setText(v.name.toUpperCase(Locale.getDefault()));
            name.setLetterSpacing(0.16f);
            name.setSingleLine(true);
            name.setEllipsize(TextUtils.TruncateAt.END);
            head.addView(name, new LinearLayout.LayoutParams(0, -2, 1));
            int result = Double.compare(v.myPoints, v.theirPoints);
            TextView state = text(9, "sans-serif-medium", v.live ? 0xFFFF453A
                    : v.done ? (result > 0 ? 0xFF30D158 : result < 0 ? 0xFFFF9F0A : 0x99FFFFFF) : 0x99FFFFFF);
            state.setLetterSpacing(0.12f);
            state.setText(v.live ? "●  LIVE" : v.done ? (result > 0 ? "FINAL  ·  WON" : result < 0 ? "FINAL  ·  LOST" : "FINAL  ·  TIED")
                    : v.kickoff > 0
                    ? new SimpleDateFormat("EEE h:mm a", Locale.getDefault()).format(new Date(v.kickoff)).toUpperCase(Locale.getDefault())
                    : "");
            head.addView(state);
            card.addView(head);

            boolean ahead = v.myPoints >= v.theirPoints;
            boolean proj = showProj && !v.done;
            card.addView(scoreRow(v.myName, v.myRecord, v.myPoints, v.myProjected, ahead, proj), lp(-1, -2, 0, dp(6), 0, 0));
            card.addView(scoreRow(v.theirName, v.theirRecord, v.theirPoints, v.theirProjected, !ahead, proj), lp(-1, -2, 0, dp(2), 0, 0));

            if (v.warning != null && !v.done && prefs.getBoolean("warn", true)) {
                TextView warn = text(10, "sans-serif-medium", 0xFFFFD60A);
                warn.setText("⚠  " + v.warning);
                warn.setSingleLine(true);
                warn.setEllipsize(TextUtils.TruncateAt.END);
                card.addView(warn, lp(-1, -2, 0, dp(8), 0, 0));
            }
            if (v.done) continue;
            boolean left = showLeft;
            if (!showWin && !left) continue;
            LinearLayout foot = new LinearLayout(this);
            foot.setGravity(Gravity.CENTER_VERTICAL);
            if (showWin) {
                FrameLayout bar = new FrameLayout(this);
                bar.setBackground(round(0x26FFFFFF, dp(2)));
                View fill = new View(this);
                fill.setBackground(round(v.winChance >= 50 ? 0xFF30D158 : 0xFFFF9F0A, dp(2)));
                bar.addView(fill, new FrameLayout.LayoutParams(Math.max(dp(3), dp(CARD_WIDTH_DP - 140) * v.winChance / 100), -1));
                foot.addView(bar, new LinearLayout.LayoutParams(dp(CARD_WIDTH_DP - 140), dp(4)));
                TextView pct = text(10, "sans-serif-medium", Color.WHITE);
                pct.setText(v.winChance + "%");
                foot.addView(pct, lp(-2, -2, dp(8), 0, 0, 0));
            }
            View gap = new View(this);
            foot.addView(gap, new LinearLayout.LayoutParams(0, 1, 1));
            if (left) {
                TextView l = text(9, "sans-serif", 0x99FFFFFF);
                l.setText(v.myLeft + " vs " + v.theirLeft + " left");
                foot.addView(l);
            }
            card.addView(foot, lp(-1, -2, 0, dp(8), 0, 0));
        }
    }

    /** One line per league: a red dot while live, the league, the score, then win chance (or W/L once final). */
    private void renderCompact(List<Matchup> shown, boolean showWin) {
        card.setPadding(dp(12), dp(9), dp(12), dp(9));
        for (int i = 0; i < shown.size(); i++) {
            Matchup v = shown.get(i);
            int result = Double.compare(v.myPoints, v.theirPoints);
            LinearLayout row = new LinearLayout(this);
            row.setGravity(Gravity.CENTER_VERTICAL);
            TextView dot = text(8, "sans-serif", v.live ? 0xFFFF453A : Color.TRANSPARENT); // keeps rows aligned when not live
            dot.setText("●");
            row.addView(dot, lp(-2, -2, 0, 0, dp(6), 0));
            TextView name = text(9, "sans-serif-medium", 0x99FFFFFF);
            name.setText(v.name.toUpperCase(Locale.getDefault()));
            name.setLetterSpacing(0.14f);
            name.setSingleLine(true);
            name.setEllipsize(TextUtils.TruncateAt.END);
            row.addView(name, new LinearLayout.LayoutParams(0, -2, 1));
            TextView score = text(13, "sans-serif-medium", result >= 0 ? Color.WHITE : 0xB3FFFFFF);
            score.setText(String.format(Locale.US, "%.1f – %.1f", v.myPoints, v.theirPoints));
            row.addView(score, lp(-2, -2, dp(8), 0, 0, 0));
            if (v.done || showWin) {
                TextView tail = text(10, "sans-serif-medium", v.done
                        ? (result > 0 ? 0xFF30D158 : result < 0 ? 0xFFFF9F0A : 0x99FFFFFF)
                        : (v.winChance >= 50 ? 0xFF30D158 : 0xFFFF9F0A));
                tail.setText(v.done ? (result > 0 ? "W" : result < 0 ? "L" : "T") : v.winChance + "%");
                tail.setGravity(Gravity.END);
                row.addView(tail, lp(dp(34), -2, dp(6), 0, 0, 0));
            }
            card.addView(row, lp(-1, -2, 0, i == 0 ? 0 : dp(7), 0, 0));
        }
    }

    private LinearLayout scoreRow(String who, String record, double points, double projected, boolean ahead, boolean showProj) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.BOTTOM);
        TextView name = text(12, "sans-serif", ahead ? Color.WHITE : 0xB3FFFFFF);
        android.text.SpannableStringBuilder label = new android.text.SpannableStringBuilder(who);
        if (record != null && !record.isEmpty()) {
            label.append("  " + record, new android.text.style.ForegroundColorSpan(0x80FFFFFF), 0);
            label.setSpan(new android.text.style.RelativeSizeSpan(0.8f), who.length(), label.length(), 0);
        }
        name.setText(label);
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(name, new LinearLayout.LayoutParams(0, -2, 1));
        TextView score = text(15, "sans-serif-medium", ahead ? Color.WHITE : 0xB3FFFFFF);
        score.setText(String.format(Locale.US, "%.1f", points));
        row.addView(score);
        if (showProj) {
            TextView proj = text(10, "sans-serif", 0x80FFFFFF);
            proj.setText(String.format(Locale.US, "▸%.0f", projected));
            proj.setGravity(Gravity.END);
            row.addView(proj, lp(dp(40), -2, 0, 0, 0, dp(2)));
        }
        return row;
    }

    // ---------------------------------------------------------------- touchdown alerts

    private void showTouchdown(FantasyData.Touchdown td) {
        if (homeShowing || !prefs(this).getBoolean("tds", true) || hiddenLeagues(this).contains(td.leagueId)) return;
        // The same player in two leagues scores once: add the league to the alert already showing.
        for (int i = 0; i < alerts.getChildCount(); i++) {
            View a = alerts.getChildAt(i);
            if (td.player.equals(a.getTag())) {
                TextView sub = a.findViewWithTag("league");
                sub.setText(sub.getText() + "  ·  " + td.league.toUpperCase(Locale.getDefault()));
                return;
            }
        }
        int accent = td.mine ? 0xFF30D158 : 0xFFFF9F0A;
        LinearLayout pill = new LinearLayout(this);
        pill.setTag(td.player);
        pill.setGravity(Gravity.CENTER_VERTICAL);
        pill.setPadding(dp(12), dp(9), dp(14), dp(9));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(12));
        bg.setColor(0xF0141418);
        bg.setStroke(dp(1), (accent & 0x00FFFFFF) | 0x66000000);
        pill.setBackground(bg);

        TextView badge = text(11, "sans-serif-black", accent);
        badge.setText(td.mine ? "TD" : "OPP TD");
        pill.addView(badge, lp(-2, -2, 0, 0, dp(10), 0));
        LinearLayout words = new LinearLayout(this);
        words.setOrientation(LinearLayout.VERTICAL);
        TextView who = text(12, "sans-serif-medium", Color.WHITE);
        who.setText(td.player + String.format(Locale.US, "   +%.1f", td.gained));
        who.setSingleLine(true);
        words.addView(who);
        TextView sub = text(8, "sans-serif-medium", 0x99FFFFFF);
        sub.setTag("league");
        sub.setLetterSpacing(0.14f);
        sub.setText(td.league.toUpperCase(Locale.getDefault()));
        words.addView(sub);
        pill.addView(words, new LinearLayout.LayoutParams(0, -2, 1));

        alerts.addView(pill, lp(-1, -2, 0, dp(8), 0, 0));
        pill.setAlpha(0f);
        pill.setTranslationX(dp(60));
        pill.animate().alpha(1f).translationX(0).setInterpolator(new DecelerateInterpolator()).setDuration(350).start();
        main.postDelayed(() -> pill.animate().alpha(0f).translationX(dp(60)).setDuration(300)
                .withEndAction(() -> alerts.removeView(pill)).start(), 8000);
    }

    // ---------------------------------------------------------------- helpers

    private TextView text(float sp, String family, int color) {
        TextView t = new TextView(this);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTypeface(Typeface.create(family, Typeface.NORMAL));
        t.setTextColor(color);
        t.setIncludeFontPadding(false);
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

    private static LinearLayout.LayoutParams lp(int w, int h, int l, int t, int r, int b) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(w, h);
        p.setMargins(l, t, r, b);
        return p;
    }
}

package com.mihir.tvhome;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.List;

/**
 * Updates on the TV, no ADB or Wi-Fi needed: GitHub (a release built from main) or the PC
 * (tools/serve-update.py) offers new builds, the TV checks both for a newer version, downloads it and
 * hands it to Android's installer. On Android 12+ that
 * goes through without a prompt (this app updating itself, holding UPDATE_PACKAGES_WITHOUT_USER_ACTION);
 * otherwise Android asks once on screen. Android only installs it over this app if it's signed with the
 * same key, so nothing else on the network can slip in a different app.
 */
final class Updater {

    interface Result {
        /** newVersion: the version on offer, or null when there's nothing newer; error: why it failed, or null. */
        void done(String newVersion, String error);
    }

    private static final Handler main = new Handler(Looper.getMainLooper());

    static long installedCode(Context c) {
        try {
            return c.getPackageManager().getPackageInfo(c.getPackageName(), 0).getLongVersionCode();
        } catch (PackageManager.NameNotFoundException e) {
            return 0;
        }
    }

    static String installedName(Context c) {
        try {
            String n = c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName;
            return n == null ? "" : n;
        } catch (PackageManager.NameNotFoundException e) {
            return "";
        }
    }

    /** The newer version the PC last offered, remembered so the home can show an Update button. */
    static String available(Context c) {
        long code = Home.prefs(c).getLong("update_code", 0);
        return code > installedCode(c) ? Home.prefs(c).getString("update_name", "") : null;
    }

    /**
     * Auto-install each new version once. If it fails or the prompt is turned down, the Install
     * button stays instead of trying again every time you go home.
     */
    static boolean shouldAutoInstall(Context c) {
        long code = Home.prefs(c).getLong("update_code", 0);
        if (!Home.autoUpdate(c) || Home.prefs(c).getLong("auto_tried_code", 0) == code) return false;
        Home.prefs(c).edit().putLong("auto_tried_code", code).apply();
        return true;
    }

    /**
     * Ask GitHub and the PC what they have (a few hundred bytes each) and remember the newest. The PC
     * is usually off, which is fine. The running version goes along so the PC's window shows when an
     * update landed. Calls back on the main thread.
     */
    static void check(Context c, Result r) {
        Context app = c.getApplicationContext();
        List<String> sources = Home.updateSources(app);
        new Thread(() -> {
            long best = 0;
            String bestName = null, bestFrom = null;
            int reached = 0;
            for (String source : sources) {
                try {
                    String running = URLEncoder.encode(installedName(app), "UTF-8");
                    JSONObject v = new JSONObject(get(source + "/version.json?running=" + running));
                    reached++;
                    long code = v.getLong("versionCode");
                    if (code > best) {
                        best = code;
                        bestName = v.optString("versionName", String.valueOf(code));
                        bestFrom = source;
                    }
                } catch (Exception e) {
                    // That one's off or unreachable right now; the others may still have something.
                }
            }
            SharedPreferences.Editor prefs = Home.prefs(app).edit();
            if (bestFrom != null) {
                prefs.putLong("update_code", best).putString("update_name", bestName).putString("update_from", bestFrom);
            }
            // A failed check counts too, so nothing is asked again every time you go home.
            prefs.putLong("update_checked", System.currentTimeMillis()).apply();
            String newer = best > installedCode(app) ? bestName : null;
            String error = sources.isEmpty() ? "No update source set"
                    : reached == 0 ? "Can't reach GitHub or your PC right now" : null;
            main.post(() -> r.done(newer, error));
        }).start();
    }

    /** Where the newest build was found ("GitHub" or "your PC"), for the settings screen. */
    static String availableFrom(Context c) {
        String from = Home.prefs(c).getString("update_from", "");
        return from.equals(Home.updateGithub(c)) ? "GitHub" : "your PC";
    }

    /** Download the newest build found and hand it to Android's installer. */
    static void install(Context c, Result r) {
        Context app = c.getApplicationContext();
        List<String> sources = Home.updateSources(app);
        String source = Home.prefs(app).getString("update_from", sources.isEmpty() ? "" : sources.get(0));
        new Thread(() -> {
            String error = null;
            File apk = new File(app.getCacheDir(), "update.apk");
            try {
                download(source + "/tvhome.apk", apk);
                PackageInstaller installer = app.getPackageManager().getPackageInstaller();
                PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
                params.setAppPackageName(app.getPackageName());
                if (Build.VERSION.SDK_INT >= 31) {
                    params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED);
                }
                int id = installer.createSession(params);
                try (PackageInstaller.Session session = installer.openSession(id)) {
                    try (InputStream in = new FileInputStream(apk); OutputStream out = session.openWrite("tvhome.apk", 0, apk.length())) {
                        copy(in, out);
                        session.fsync(out);
                    }
                    Intent status = new Intent(app, UpdateReceiver.class);
                    PendingIntent pi = PendingIntent.getBroadcast(app, id, status,
                            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE);
                    session.commit(pi.getIntentSender());
                }
            } catch (Exception e) {
                error = "Update failed: " + e.getMessage();
            } finally {
                apk.delete();
            }
            String err = error;
            main.post(() -> r.done(null, err));
        }).start();
    }

    private static HttpURLConnection open(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(5000);
        c.setReadTimeout(30_000);
        if (c.getResponseCode() != 200) {
            c.disconnect();
            throw new IOException(url + " -> HTTP " + c.getResponseCode());
        }
        return c;
    }

    private static String get(String url) throws IOException {
        HttpURLConnection c = open(url);
        try (InputStream in = c.getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            copy(in, out);
            return out.toString("UTF-8");
        } finally {
            c.disconnect();
        }
    }

    private static void download(String url, File to) throws IOException {
        HttpURLConnection c = open(url);
        try (InputStream in = c.getInputStream(); OutputStream out = new FileOutputStream(to)) {
            copy(in, out);
        } finally {
            c.disconnect();
        }
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[64 * 1024];
        for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
    }
}

package com.mihir.tvhome;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The home screen's settings, shared by the home (MainActivity) and its settings screen. They live
 * in MainActivity's own preferences file; config.xml supplies the starting values.
 */
final class Home {

    static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("MainActivity", Context.MODE_PRIVATE);
    }

    /** Something changed in settings: the home re-reads them when it next comes to the front. */
    static void changed(Context c) {
        prefs(c).edit().putLong("settings_changed", System.currentTimeMillis()).apply();
    }

    // Weather: a place picked on the TV, else config.xml's.
    static String place(Context c) {
        return prefs(c).getString("weather_place", c.getString(R.string.weather_place));
    }

    static String latitude(Context c) {
        return prefs(c).getString("weather_lat", c.getString(R.string.weather_latitude));
    }

    static String longitude(Context c) {
        return prefs(c).getString("weather_lon", c.getString(R.string.weather_longitude));
    }

    static boolean fahrenheit(Context c) {
        return prefs(c).getBoolean("fahrenheit", c.getResources().getBoolean(R.bool.weather_fahrenheit));
    }

    /** The clock follows the TV's own 12/24-hour setting unless picked here ("12" or "24"). */
    static boolean is24Hour(Context c) {
        String clock = prefs(c).getString("clock", "tv");
        return "24".equals(clock) || ("tv".equals(clock) && android.text.format.DateFormat.is24HourFormat(c));
    }

    static int photoMinutes(Context c) {
        return prefs(c).getInt("photo_minutes", 10);
    }

    /** Wallpaper files left out of the rotation. */
    static Set<String> hiddenPhotos(Context c) {
        return new HashSet<>(prefs(c).getStringSet("hidden_photos", new HashSet<>()));
    }

    /** Quick buttons in the top-right row: inputs, wifi, sleep, picture, screensaver. */
    static boolean quickButton(Context c, String key) {
        return prefs(c).getBoolean("qb_" + key, true);
    }

    static boolean nowPlaying(Context c) {
        return prefs(c).getBoolean("now_playing", true);
    }

    /** Where the PC's update server is (tools/serve-update.py), like http://192.168.1.14:8765. */
    static String updateSource(Context c) {
        return prefs(c).getString("update_source", c.getString(R.string.update_source)).trim();
    }

    /** GitHub releases built from main, like https://github.com/you/tv-home/releases/latest/download. */
    static String updateGithub(Context c) {
        return c.getString(R.string.update_github).trim();
    }

    /** Everywhere a new build can come from; the TV takes the newest. */
    static List<String> updateSources(Context c) {
        List<String> sources = new ArrayList<>();
        if (!updateGithub(c).isEmpty()) sources.add(updateGithub(c));
        if (!updateSource(c).isEmpty()) sources.add(updateSource(c));
        return sources;
    }

    static boolean updatesOn(Context c) {
        return prefs(c).getBoolean("updates", true);
    }

    /** Install a new build as soon as the home finds it, instead of waiting for the Install button. */
    static boolean autoUpdate(Context c) {
        return prefs(c).getBoolean("auto_update", true);
    }
}

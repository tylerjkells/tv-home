package com.mihir.tvhome;

import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.provider.CalendarContract;
import android.text.TextUtils;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Which of the TV's synced calendars the home shows events from. */
final class CalendarChoice {

    static final class Cal {
        long id;
        String name;
        boolean synced;
    }

    /** Every calendar the TV's Google account has, synced to the TV or not. */
    static List<Cal> all(Context c) {
        List<Cal> out = new ArrayList<>();
        try (Cursor cur = c.getContentResolver().query(CalendarContract.Calendars.CONTENT_URI,
                new String[]{CalendarContract.Calendars._ID, CalendarContract.Calendars.CALENDAR_DISPLAY_NAME,
                        CalendarContract.Calendars.SYNC_EVENTS},
                null, null, CalendarContract.Calendars._ID)) {
            while (cur != null && cur.moveToNext()) {
                Cal cal = new Cal();
                cal.id = cur.getLong(0);
                cal.name = cur.getString(1);
                cal.synced = cur.getInt(2) == 1;
                out.add(cal);
            }
        } catch (RuntimeException ignored) { } // no calendar permission
        return out;
    }

    /** Picked on the TV, unless config.xml's list was edited since (then config.xml wins). */
    static Set<Long> chosen(Context c) {
        Set<Long> ids = new HashSet<>();
        List<String> names = Arrays.asList(c.getResources().getStringArray(R.array.calendars));
        SharedPreferences prefs = Home.prefs(c);
        String saved = prefs.getString("calendars", null);
        if (saved != null && TextUtils.join("\n", names).equals(prefs.getString("calendars_config", null))) {
            for (String s : saved.split(",")) if (!s.isEmpty()) ids.add(Long.parseLong(s));
            return ids;
        }
        for (Cal cal : names.isEmpty() ? new ArrayList<Cal>() : all(c)) if (names.contains(cal.name)) ids.add(cal.id);
        return ids;
    }

    static void save(Context c, Set<Long> ids) {
        Home.prefs(c).edit()
                .putString("calendars", TextUtils.join(",", ids))
                .putString("calendars_config", TextUtils.join("\n", c.getResources().getStringArray(R.array.calendars)))
                .apply();
    }

    /** The same switch a phone's calendar app flips to sync a calendar to the device; never touches events. */
    static void startSyncing(Context c, long id) {
        ContentValues v = new ContentValues();
        v.put(CalendarContract.Calendars.SYNC_EVENTS, 1);
        v.put(CalendarContract.Calendars.VISIBLE, 1);
        try {
            c.getContentResolver().update(ContentUris.withAppendedId(CalendarContract.Calendars.CONTENT_URI, id), v, null, null);
        } catch (RuntimeException ignored) { } // WRITE_CALENDAR not granted
    }
}

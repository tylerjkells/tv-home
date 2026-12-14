package com.mihir.tvhome;

import java.util.Calendar;
import java.util.TimeZone;

/**
 * Where the sun is over home (config.xml's weather location), and which wallpaper look that calls
 * for. The solar position is the low-precision formula couch-tv uses (github.com/Seagey/couch-tv,
 * MIT), good to about a degree, which is plenty for picking a look.
 */
final class Sky {

    static final String DAY = "day", GOLDEN = "golden", BLUE = "blue", NIGHT = "night";

    /** Day with the sun well up; golden around sunrise and sunset; blue hour; then night. */
    static String look(double altitude) {
        if (altitude > 12) return DAY;
        if (altitude > -4) return GOLDEN;
        if (altitude > -12) return BLUE;
        return NIGHT;
    }

    /** Without a location, a rough guess from the clock. */
    static String lookByClock(int hour) {
        if (hour >= 8 && hour < 17) return DAY;
        if (hour == 7 || hour == 17) return GOLDEN;
        if (hour == 6 || hour == 18) return BLUE;
        return NIGHT;
    }

    /** The sun's height above the horizon, in degrees, at a place and moment. */
    static double altitude(double lat, double lon, long millis) {
        Calendar utc = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
        utc.setTimeInMillis(millis);
        double b = Math.toRadians(360 / 365.25 * (utc.get(Calendar.DAY_OF_YEAR) - 81));
        double equationOfTime = 9.87 * Math.sin(2 * b) - 7.53 * Math.cos(b) - 1.5 * Math.sin(b); // minutes
        double declination = Math.toRadians(23.45 * Math.sin(b));
        double hours = utc.get(Calendar.HOUR_OF_DAY) + utc.get(Calendar.MINUTE) / 60.0 + utc.get(Calendar.SECOND) / 3600.0;
        double solarTime = (hours + lon / 15 + equationOfTime / 60 + 24) % 24;
        double hourAngle = Math.toRadians((solarTime - 12) * 15);
        double latitude = Math.toRadians(lat);
        double sinAlt = Math.sin(latitude) * Math.sin(declination)
                + Math.cos(latitude) * Math.cos(declination) * Math.cos(hourAngle);
        return Math.toDegrees(Math.asin(Math.max(-1, Math.min(1, sinAlt))));
    }
}

package com.mihir.tvhome;

import android.content.Context;
import android.graphics.Bitmap;

/**
 * The guest Wi-Fi card's network and password. They're typed in Home settings and kept only in this
 * app's private storage on the TV: never in the project, the APK or GitHub.
 */
final class GuestWifi {

    static String ssid(Context c) {
        return Home.prefs(c).getString("guest_ssid", "");
    }

    static String password(Context c) {
        return Home.prefs(c).getString("guest_password", "");
    }

    /** "wpa" (WPA2 / WPA3), "sae" (WPA3 only) or "open". */
    static String security(Context c) {
        return Home.prefs(c).getString("guest_security", "wpa");
    }

    static boolean isOpen(Context c) {
        return "open".equals(security(c));
    }

    static boolean showPassword(Context c) {
        return Home.prefs(c).getBoolean("guest_show_password", true);
    }

    static boolean ready(Context c) {
        return !ssid(c).isEmpty() && (isOpen(c) || !password(c).isEmpty());
    }

    /**
     * The join-this-network code, about targetPx across: whole pixels per square so it stays crisp,
     * with the light border cameras need. Null if it isn't set up.
     */
    static Bitmap code(Context c, int targetPx) {
        if (!ready(c)) return null;
        QrCode q = QrCode.encode(QrCode.wifi(ssid(c), password(c), security(c)));
        if (q == null) return null;
        int quiet = 4, cells = q.size + quiet * 2, px = Math.max(1, targetPx / cells), n = cells * px;
        int[] pixels = new int[n * n];
        for (int y = 0; y < n; y++) {
            for (int x = 0; x < n; x++) {
                int mx = x / px - quiet, my = y / px - quiet;
                boolean dark = mx >= 0 && my >= 0 && mx < q.size && my < q.size && q.isDark(mx, my);
                pixels[y * n + x] = dark ? 0xFF111111 : 0xFFFFFFFF;
            }
        }
        return Bitmap.createBitmap(pixels, n, n, Bitmap.Config.ARGB_8888);
    }
}

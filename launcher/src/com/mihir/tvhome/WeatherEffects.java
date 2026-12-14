package com.mihir.tvhome;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.SystemClock;
import android.view.View;

import java.util.Random;

/**
 * Rain, a thunderstorm, snow or fog drawn over the wallpaper to match the weather outside. Motion
 * and the lightning timing follow couch-tv's ambient weather (github.com/Seagey/couch-tv, MIT).
 * Draws about 30 frames a second, only between start() and stop(), and nothing at all when clear.
 */
final class WeatherEffects extends View {

    enum Kind { CLEAR, RAIN, STORM, SNOW, FOG }

    /** WMO weather code (as Open-Meteo reports it) to the effect for it. */
    static Kind kindFor(int code) {
        if (code >= 95) return Kind.STORM;
        if ((code >= 51 && code <= 67) || (code >= 80 && code <= 82)) return Kind.RAIN;
        if ((code >= 71 && code <= 77) || code == 85 || code == 86) return Kind.SNOW;
        if (code == 45 || code == 48) return Kind.FOG;
        return Kind.CLEAR;
    }

    // Busier and brighter than couch-tv's web version: on a TV across the room theirs barely shows.
    static final int RAIN = 90, HEAVY_RAIN = 150, SNOW = 60, HEAVY_SNOW = 110, FOG = 5;
    static final float WIND = 0.16f; // rain leans about 9 degrees

    private Kind kind = Kind.CLEAR;
    private boolean heavy, running;
    private long last, nextFlash;
    private float flash;
    private final Random rnd = new Random();

    // One pool reused for rain or snow, so drawing allocates nothing.
    private final float[] x = new float[HEAVY_RAIN], y = new float[HEAVY_RAIN], len = new float[HEAVY_RAIN],
            speed = new float[HEAVY_RAIN], alpha = new float[HEAVY_RAIN], width = new float[HEAVY_RAIN],
            splash = new float[HEAVY_RAIN], splashMax = new float[HEAVY_RAIN], drift = new float[HEAVY_RAIN],
            wobble = new float[HEAVY_RAIN], wobbleSpeed = new float[HEAVY_RAIN];
    private final float[] fogX = new float[FOG], fogY = new float[FOG], fogSpeed = new float[FOG];
    private final Paint[] fogPaint = new Paint[FOG];
    private final float[] fogRadius = new float[FOG];
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF oval = new RectF();

    WeatherEffects(Context c) {
        super(c);
        paint.setStrokeCap(Paint.Cap.ROUND);
    }

    void setWeather(int code) {
        Kind k = kindFor(code);
        boolean h = code == 65 || code == 67 || code == 82 || code == 75 || code == 86 || code >= 95;
        if (k == kind && h == heavy) return;
        kind = k;
        heavy = h;
        reset();
        invalidate();
    }

    void start() {
        if (running) return;
        running = true;
        last = SystemClock.uptimeMillis();
        invalidate();
    }

    void stop() {
        running = false;
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        reset();
    }

    private float s() { // the numbers are tuned for a 1920-wide screen
        return Math.max(1, getWidth()) / 1920f;
    }

    private float range(float lo, float hi) {
        return lo + rnd.nextFloat() * (hi - lo);
    }

    private int count() {
        return kind == Kind.SNOW ? (heavy ? HEAVY_SNOW : SNOW) : (heavy ? HEAVY_RAIN : RAIN);
    }

    private void reset() {
        if (getWidth() == 0) return;
        for (int i = 0; i < HEAVY_RAIN; i++) {
            if (kind == Kind.SNOW) resetFlake(i, true); else resetDrop(i, true);
        }
        float s = s();
        for (int i = 0; i < FOG; i++) {
            fogX[i] = range(0, getWidth());
            fogY[i] = range(getHeight() * 0.35f, getHeight() * 0.95f);
            fogRadius[i] = range(320, 600) * s;
            fogSpeed[i] = range(0.12f, 0.28f) * (rnd.nextBoolean() ? 1 : -1) * s;
            int a = Math.round(range(0.08f, 0.15f) * 255);
            fogPaint[i] = new Paint();
            fogPaint[i].setShader(new RadialGradient(0, 0, fogRadius[i],
                    new int[]{(a << 24) | 0xDCE6F0, (Math.round(a * 0.45f) << 24) | 0xDCE6F0, 0x00DCE6F0},
                    new float[]{0.1f, 0.6f, 1f}, Shader.TileMode.CLAMP));
        }
        nextFlash = SystemClock.uptimeMillis() + (long) range(8000, 18000);
        flash = 0;
    }

    private void resetDrop(int i, boolean anywhere) {
        float s = s();
        len[i] = range(34, 64) * s;
        x[i] = range(-150 * s, getWidth() + 150 * s);
        y[i] = anywhere ? range(0, getHeight()) : -len[i];
        speed[i] = range(24, 36) * s;
        alpha[i] = range(0.25f, 0.55f);
        width[i] = range(1.6f, 2.6f) * s;
        splash[i] = 0;
        splashMax[i] = range(6, 14) * s;
    }

    private void resetFlake(int i, boolean anywhere) {
        float s = s();
        x[i] = range(-50 * s, getWidth() + 50 * s);
        y[i] = anywhere ? range(0, getHeight()) : -10 * s;
        width[i] = range(2.4f, 5f) * s; // radius
        speed[i] = range(1.2f, 2.8f) * s;
        drift[i] = range(-0.4f, 0.4f) * s;
        wobble[i] = range(0, (float) (Math.PI * 2));
        wobbleSpeed[i] = range(0.015f, 0.035f);
        alpha[i] = range(0.5f, 0.9f);
    }

    @Override
    protected void onDraw(Canvas c) {
        if (kind == Kind.CLEAR) return;
        long now = SystemClock.uptimeMillis();
        float dt = Math.min(0.1f, (now - last) / 1000f);
        last = now;
        float k = dt * 60; // movement is per 60th of a second, so speed doesn't depend on frame rate
        float s = s();
        int w = getWidth(), h = getHeight();

        // A light wash for the weather's mood.
        c.drawColor(kind == Kind.FOG ? 0x14C8D2DC : kind == Kind.SNOW ? 0x0AE6F0FF : heavy ? 0x2E000000 : 0x1F000000);

        if (kind == Kind.RAIN || kind == Kind.STORM) {
            paint.setStyle(Paint.Style.STROKE);
            for (int i = 0; i < count(); i++) {
                if (splash[i] > 0) { // a small ring where the drop landed
                    splash[i] += dt * 30 * s;
                    float fade = Math.max(0, (1 - splash[i] / splashMax[i]) * alpha[i] * 0.7f);
                    paint.setColor(argb(fade, 0xDCEBFF));
                    paint.setStrokeWidth(1.2f * s);
                    oval.set(x[i] - splash[i] * 1.5f, y[i] - splash[i] * 0.6f, x[i] + splash[i] * 1.5f, y[i] + splash[i] * 0.6f);
                    c.drawOval(oval, paint);
                    if (splash[i] >= splashMax[i]) resetDrop(i, false);
                    continue;
                }
                y[i] += speed[i] * k;
                x[i] += speed[i] * k * WIND;
                if (y[i] >= h - range(10, 80) * s) {
                    splash[i] = 1;
                } else {
                    paint.setColor(argb(alpha[i], 0xCDE1FF));
                    paint.setStrokeWidth(width[i]);
                    c.drawLine(x[i], y[i], x[i] - len[i] * WIND, y[i] - len[i], paint);
                }
            }
            if (kind == Kind.STORM) { // a soft wash of lightning now and then, never blinding
                if (now >= nextFlash && flash <= 0) {
                    flash = range(0.20f, 0.35f);
                    nextFlash = now + (long) range(14000, 32000);
                }
                if (flash > 0) {
                    flash = Math.max(0, flash - dt * 1.4f);
                    c.drawColor(argb(flash, 0xE1EBFF));
                }
            }
        } else if (kind == Kind.SNOW) {
            paint.setStyle(Paint.Style.FILL);
            for (int i = 0; i < count(); i++) {
                wobble[i] += wobbleSpeed[i] * k;
                y[i] += speed[i] * k;
                x[i] += ((float) Math.sin(wobble[i]) * 0.75f * s + drift[i]) * k;
                if (y[i] > h + 10 * s || x[i] < -20 * s || x[i] > w + 20 * s) resetFlake(i, false);
                paint.setColor(argb(alpha[i], 0xF5FAFF));
                c.drawCircle(x[i], y[i], width[i], paint);
            }
        } else if (kind == Kind.FOG) {
            for (int i = 0; i < FOG; i++) {
                fogX[i] += fogSpeed[i] * k;
                if (fogSpeed[i] > 0 && fogX[i] - fogRadius[i] > w) fogX[i] = -fogRadius[i];
                if (fogSpeed[i] < 0 && fogX[i] + fogRadius[i] < 0) fogX[i] = w + fogRadius[i];
                c.save();
                c.translate(fogX[i], fogY[i]);
                c.drawCircle(0, 0, fogRadius[i], fogPaint[i]);
                c.restore();
            }
        }
        if (running) postInvalidateDelayed(32); // about 30 frames a second is plenty for weather
    }

    private static int argb(float a, int rgb) {
        return (Math.round(Math.max(0, Math.min(1, a)) * 255) << 24) | rgb;
    }
}

package com.mihir.tvhome;

import android.app.NotificationManager;
import android.content.ComponentName;
import android.content.Context;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.Looper;

import java.util.List;

/**
 * Follows whichever app is playing music (Spotify, YouTube Music...) through Android's media
 * sessions, and tells the home when the song or play state changes. Needs the NowPlayingListener
 * allowed (build-and-install.sh does that over ADB).
 */
final class NowPlaying {

    interface Listener {
        /** controller: the session to show, or null when nothing is playing. */
        void changed(MediaController controller);
    }

    private final Context context;
    private final Listener listener;
    private final ComponentName component;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private MediaController current;
    private boolean started;

    NowPlaying(Context c, Listener l) {
        context = c;
        listener = l;
        component = new ComponentName(c, NowPlayingListener.class);
    }

    boolean allowed() {
        return context.getSystemService(NotificationManager.class).isNotificationListenerAccessGranted(component);
    }

    void start() {
        if (started || !allowed()) return;
        started = true;
        MediaSessionManager msm = context.getSystemService(MediaSessionManager.class);
        try {
            msm.addOnActiveSessionsChangedListener(sessions, component, handler);
            pick(msm.getActiveSessions(component));
        } catch (SecurityException e) {
            started = false;
        }
    }

    void stop() {
        if (!started) return;
        started = false;
        context.getSystemService(MediaSessionManager.class).removeOnActiveSessionsChangedListener(sessions);
        if (current != null) current.unregisterCallback(callback);
        current = null;
    }

    private final MediaSessionManager.OnActiveSessionsChangedListener sessions = this::pick;

    /** The playing session if there is one, else the most recent one that has a song loaded. */
    private void pick(List<MediaController> list) {
        MediaController best = null;
        for (MediaController m : list == null ? java.util.Collections.<MediaController>emptyList() : list) {
            if (m.getMetadata() == null) continue;
            if (isPlaying(m)) { best = m; break; }
            if (best == null) best = m;
        }
        if (current != null && (best == null || !current.getSessionToken().equals(best.getSessionToken()))) {
            current.unregisterCallback(callback);
        }
        if (best != null && (current == null || !current.getSessionToken().equals(best.getSessionToken()))) {
            best.registerCallback(callback, handler);
        }
        current = best;
        listener.changed(current);
    }

    private final MediaController.Callback callback = new MediaController.Callback() {
        @Override public void onMetadataChanged(MediaMetadata metadata) { listener.changed(current); }
        @Override public void onPlaybackStateChanged(PlaybackState state) { listener.changed(current); }
        @Override public void onSessionDestroyed() { pick(null); }
    };

    static boolean isPlaying(MediaController m) {
        PlaybackState s = m == null ? null : m.getPlaybackState();
        return s != null && (s.getState() == PlaybackState.STATE_PLAYING || s.getState() == PlaybackState.STATE_BUFFERING);
    }
}

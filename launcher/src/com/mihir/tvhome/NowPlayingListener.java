package com.mihir.tvhome;

import android.service.notification.NotificationListenerService;

/**
 * Does nothing itself: Android only lets an app see which music is playing (and pause or skip it)
 * if it has a notification listener the user allowed. build-and-install.sh allows it over ADB.
 */
public class NowPlayingListener extends NotificationListenerService {
}

package com.sgmwstarlight.musicdock;

import android.app.Notification;
import android.content.ComponentName;
import android.content.Context;
import android.database.ContentObserver;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.Icon;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.text.TextUtils;
import android.util.Log;

import java.util.ArrayDeque;

/**
 * 1. Enables MediaSessionManager.getActiveSessions() for DockOverlayService.
 * 2. Provides media-notification fallback artwork and title/artist for apps whose
 *    MediaMetadata omits album art or returns an unreadable content:// URI.
 * 3. Keeps DockOverlayService enabled if another app (e.g. a dashcam) overwrites
 *    enabled_accessibility_services, using WRITE_SECURE_SETTINGS.
 */
public class MediaListener extends NotificationListenerService {
    private static final String TAG = DockOverlayService.TAG;
    private static final long REENABLE_DELAY_MS = 1500;
    private static final int MAX_REENABLES = 6;
    private static final long REENABLE_WINDOW_MS = 10 * 60 * 1000;
    private static final int MAX_ART_PX = 192;

    private static volatile MediaListener instance;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ArrayDeque<Long> recentReenables = new ArrayDeque<>();
    private boolean observing;

    private final Runnable ensureEnabled = this::ensureEnabled;

    private final ContentObserver observer = new ContentObserver(handler) {
        @Override
        public void onChange(boolean selfChange) {
            handler.removeCallbacks(ensureEnabled);
            handler.postDelayed(ensureEnabled, REENABLE_DELAY_MS);
        }
    };

    @Override
    public void onListenerConnected() {
        instance = this;
        if (!observing) {
            getContentResolver().registerContentObserver(
                    Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES), false, observer);
            observing = true;
        }
        handler.post(ensureEnabled);
    }

    @Override
    public void onListenerDisconnected() {
        if (instance == this) {
            instance = null;
        }
        stopObserving();
    }

    @Override
    public void onDestroy() {
        if (instance == this) {
            instance = null;
        }
        stopObserving();
        super.onDestroy();
    }

    private void stopObserving() {
        handler.removeCallbacks(ensureEnabled);
        if (observing) {
            getContentResolver().unregisterContentObserver(observer);
            observing = false;
        }
    }

    private void ensureEnabled() {
        if (!AppFilter.isOverlayEnabled(this)) {
            return;
        }
        ComponentName service = new ComponentName(this, DockOverlayService.class);
        String enabled = Settings.Secure.getString(
                getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (PermissionHelper.containsComponent(enabled, service)) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        while (!recentReenables.isEmpty() && now - recentReenables.peekFirst() > REENABLE_WINDOW_MS) {
            recentReenables.pollFirst();
        }
        if (recentReenables.size() >= MAX_REENABLES) {
            Log.w(TAG, "accessibility service removed again; already re-enabled " + MAX_REENABLES
                    + " times in 10 minutes, backing off");
            handler.postDelayed(ensureEnabled, REENABLE_WINDOW_MS - (now - recentReenables.peekFirst()));
            return;
        }
        String updated = enabled == null || enabled.isEmpty()
                ? service.flattenToString() : enabled + ":" + service.flattenToString();
        try {
            Settings.Secure.putString(getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, updated);
            Settings.Secure.putInt(getContentResolver(), Settings.Secure.ACCESSIBILITY_ENABLED, 1);
            recentReenables.addLast(now);
            Log.i(TAG, "accessibility service was removed from enabled list (now: " + enabled + "), re-enabled it");
        } catch (SecurityException e) {
            Log.w(TAG, "accessibility service was removed and WRITE_SECURE_SETTINGS isn't granted");
        }
    }

    /**
     * Fallback cover art loader: reads the active media notification's large icon for {@code packageName}.
     * Safe to call from a background thread.
     */
    public static Bitmap getNotificationArt(Context context, String packageName) {
        MediaListener svc = instance;
        if (svc == null || TextUtils.isEmpty(packageName)) {
            return null;
        }
        StatusBarNotification sbn = findMediaNotification(svc, packageName);
        if (sbn == null) {
            return null;
        }
        Notification n = sbn.getNotification();
        if (n == null) {
            return null;
        }
        try {
            Context pkgCtx = context;
            try {
                pkgCtx = context.createPackageContext(packageName, 0);
            } catch (Exception ignored) {
            }
            Icon largeIcon = n.getLargeIcon();
            if (largeIcon != null) {
                Drawable d = largeIcon.loadDrawable(pkgCtx);
                Bitmap bmp = drawableToScaledBitmap(d);
                if (bmp != null) {
                    return bmp;
                }
            }
            Bundle extras = n.extras;
            if (extras != null) {
                Object raw = extras.get(Notification.EXTRA_LARGE_ICON_BIG);
                if (raw == null) {
                    raw = extras.get(Notification.EXTRA_LARGE_ICON);
                }
                if (raw instanceof Bitmap) {
                    return scaleDown((Bitmap) raw);
                }
                if (raw instanceof Icon) {
                    Drawable d = ((Icon) raw).loadDrawable(pkgCtx);
                    return drawableToScaledBitmap(d);
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "notification art fallback failed for " + packageName + ": " + e);
        }
        return null;
    }

    /**
     * Fallback title/artist from the active MediaStyle notification when MediaMetadata lacks a title.
     * Returns a 2-element array [title, artist] or null.
     */
    public static String[] getNotificationTitleArtist(String packageName) {
        MediaListener svc = instance;
        if (svc == null || TextUtils.isEmpty(packageName)) {
            return null;
        }
        StatusBarNotification sbn = findMediaNotification(svc, packageName);
        if (sbn == null || sbn.getNotification() == null || sbn.getNotification().extras == null) {
            return null;
        }
        Bundle extras = sbn.getNotification().extras;
        if (!isMediaNotification(sbn.getNotification())) {
            return null;
        }
        CharSequence title = extras.getCharSequence(Notification.EXTRA_TITLE);
        if (TextUtils.isEmpty(title)) {
            return null;
        }
        CharSequence artist = extras.getCharSequence(Notification.EXTRA_TEXT);
        if (TextUtils.isEmpty(artist)) {
            artist = extras.getCharSequence(Notification.EXTRA_SUB_TEXT);
        }
        return new String[]{title.toString(), artist != null ? artist.toString() : ""};
    }

    private static StatusBarNotification findMediaNotification(MediaListener svc, String packageName) {
        StatusBarNotification[] list;
        try {
            list = svc.getActiveNotifications();
        } catch (Exception e) {
            return null;
        }
        if (list == null) {
            return null;
        }
        StatusBarNotification fallback = null;
        for (StatusBarNotification sbn : list) {
            if (sbn == null || !packageName.equals(sbn.getPackageName())) {
                continue;
            }
            Notification n = sbn.getNotification();
            if (n == null) {
                continue;
            }
            if (isMediaNotification(n)) {
                return sbn;
            }
            if (fallback == null && sbn.isOngoing() && n.getLargeIcon() != null) {
                fallback = sbn;
            }
        }
        return fallback;
    }

    private static boolean isMediaNotification(Notification n) {
        if (Notification.CATEGORY_TRANSPORT.equals(n.category)) {
            return true;
        }
        Bundle extras = n.extras;
        if (extras == null) {
            return false;
        }
        if (extras.containsKey(Notification.EXTRA_MEDIA_SESSION)) {
            return true;
        }
        String template = extras.getString(Notification.EXTRA_TEMPLATE);
        return template != null && template.contains("MediaStyle");
    }

    private static Bitmap drawableToScaledBitmap(Drawable d) {
        if (d == null) {
            return null;
        }
        if (d instanceof BitmapDrawable) {
            Bitmap b = ((BitmapDrawable) d).getBitmap();
            if (b != null) {
                return scaleDown(b);
            }
        }
        int w = d.getIntrinsicWidth() > 0 ? Math.min(d.getIntrinsicWidth(), MAX_ART_PX) : MAX_ART_PX;
        int h = d.getIntrinsicHeight() > 0 ? Math.min(d.getIntrinsicHeight(), MAX_ART_PX) : MAX_ART_PX;
        Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(out);
        d.setBounds(0, 0, w, h);
        d.draw(c);
        return out;
    }

    private static Bitmap scaleDown(Bitmap b) {
        if (b == null || b.isRecycled()) {
            return null;
        }
        if (b.getWidth() <= MAX_ART_PX && b.getHeight() <= MAX_ART_PX) {
            return b.copy(Bitmap.Config.ARGB_8888, false);
        }
        float scale = MAX_ART_PX / (float) Math.max(b.getWidth(), b.getHeight());
        int w = Math.max(1, Math.round(b.getWidth() * scale));
        int h = Math.max(1, Math.round(b.getHeight() * scale));
        return Bitmap.createScaledBitmap(b, w, h, true);
    }
}

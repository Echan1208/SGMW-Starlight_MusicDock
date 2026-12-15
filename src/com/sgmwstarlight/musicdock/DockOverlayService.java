package com.sgmwstarlight.musicdock;

import android.accessibilityservice.AccessibilityService;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.ContentObserver;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Outline;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSession;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Universal third-party music dock overlay for the 2025 SGMW Starlight head unit.
 * Watches all active MediaSessions, filters out stock sources and non-music apps,
 * draws a look-alike widget over the exact stock dock music slot ([96, 992]-[712, 1080]),
 * and forwards SGMW steering-wheel prev/next keys (codes 3/4) to the active music app.
 */
public class DockOverlayService extends AccessibilityService {
    static final String TAG = "MusicDock";

    public static final String ACTION_STATUS_CHANGED = "com.sgmwstarlight.musicdock.ACTION_STATUS_CHANGED";

    public static final class StatusSnapshot {
        public final boolean serviceConnected;
        public final boolean overlayShown;
        public final String packageName;
        public final String appName;
        public final String title;
        public final String artist;
        public final boolean playing;

        StatusSnapshot(boolean serviceConnected, boolean overlayShown, String packageName,
                       String appName, String title, String artist, boolean playing) {
            this.serviceConnected = serviceConnected;
            this.overlayShown = overlayShown;
            this.packageName = packageName;
            this.appName = appName;
            this.title = title;
            this.artist = artist;
            this.playing = playing;
        }
    }

    private static volatile StatusSnapshot latestStatus =
            new StatusSnapshot(false, false, "", "", "", "", false);

    public static StatusSnapshot getLatestStatus() {
        return latestStatus;
    }

    private static final String SYSUI_PKG = "com.android.systemui";
    // Present in the dock while it is showing its music widget (as opposed to e.g. the navigation island).
    private static final String DOCK_MEDIA_ID = SYSUI_PKG + ":id/media_pause_song";
    // Written by the SGMW media center whenever the user picks one of its sources.
    private static final String MEDIA_CENTER_SOURCE = "source";

    private static final long WINDOW_CHECK_MS = 1000;
    private static final long PROGRESS_MS = 500;
    private static final long REFRESH_DELAY_MS = 100;
    private static final long SESSION_RETRY_MS = 5000;

    // Dock geometry (dp == px on this 160 dpi head unit), kept identical to the stock widget.
    private static final int OVERLAY_LEFT = 96;     // just right of the home button
    private static final int OVERLAY_RIGHT = 712;   // just left of the divider before the HVAC controls
    private static final int DOCK_MAX_HEIGHT = 150;
    private static final String OVERLAY_TITLE = "MusicDock";

    // HardKeyService's codes in its ACTION_MEDIA_BUTTON broadcast.
    private static final int STEERING_PREVIOUS = 3;
    private static final int STEERING_NEXT = 4;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService artLoader = Executors.newSingleThreadExecutor();

    private WindowManager windowManager;
    private MediaSessionManager sessionManager;
    private ComponentName listenerComponent;
    private final List<Watched> watched = new ArrayList<>();
    private MediaController activeController;
    private boolean otherSourceActive;
    private boolean screenOn = true;
    private boolean sessionsReady;

    private Rect dockRect;
    private FrameLayout overlay;
    private ImageView coverView;
    private ImageView badgeView;
    private TextView titleView;
    private TextView artistView;
    private View progressTrack;
    private View progressFill;
    private ImageView playPauseView;
    private boolean overlayShown;
    private Rect overlayRect;
    private String badgePkg;
    private String artKey;

    private final Runnable refresh = this::refresh;

    private final Runnable progressTick = new Runnable() {
        @Override
        public void run() {
            if (overlayShown) {
                updateProgress();
                if (isPlaying(activeController)) {
                    handler.postDelayed(this, PROGRESS_MS);
                }
            }
        }
    };

    private final Runnable windowTick = new Runnable() {
        @Override
        public void run() {
            refresh();
            if (activeController != null && AppFilter.isOverlayEnabled(DockOverlayService.this)) {
                handler.postDelayed(this, WINDOW_CHECK_MS);
            }
        }
    };

    private final Runnable sessionRetry = this::initSessions;

    private final MediaSessionManager.OnActiveSessionsChangedListener sessionsListener = this::onSessionsChanged;

    private final ContentObserver sourceObserver = new ContentObserver(handler) {
        @Override
        public void onChange(boolean selfChange) {
            String source = Settings.Global.getString(getContentResolver(), MEDIA_CENTER_SOURCE);
            Log.i(TAG, "media center source -> " + source
                    + (isPlaying(activeController) ? " (managed music playing, ignored)" : ""));
            if (!isPlaying(activeController)) {
                otherSourceActive = true;
                scheduleRefresh();
            }
        }
    };

    private final BroadcastReceiver configReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            Log.i(TAG, "config changed, re-evaluating sessions");
            if (!AppFilter.isOverlayEnabled(DockOverlayService.this)) {
                hideOverlay();
                publishStatus("", "", "", false);
                return;
            }
            if (sessionsReady) {
                try {
                    onSessionsChanged(sessionManager.getActiveSessions(listenerComponent));
                } catch (SecurityException e) {
                    scheduleRefresh();
                }
            } else {
                initSessions();
            }
        }
    };

    /**
     * Steering-wheel prev/next: HardKeyService broadcasts ACTION_MEDIA_BUTTON with custom codes
     * (3 = previous, 4 = next, key-up only). Forward to the active managed music app only while it
     * owns the dock; ignore when stock media center is active to avoid double-skipping.
     */
    private final BroadcastReceiver mediaButtonReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (!AppFilter.isOverlayEnabled(DockOverlayService.this)) {
                return;
            }
            KeyEvent key = intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT);
            if (key == null || key.getAction() != KeyEvent.ACTION_UP) {
                return;
            }
            int code = key.getKeyCode();
            boolean next = code == STEERING_NEXT || code == KeyEvent.KEYCODE_MEDIA_NEXT;
            boolean previous = code == STEERING_PREVIOUS || code == KeyEvent.KEYCODE_MEDIA_PREVIOUS;
            if (!next && !previous) {
                return;
            }
            if (!managedSourceIsCurrent()) {
                Log.i(TAG, "steering " + (next ? "next" : "previous") + " ignored, no managed app is current");
                return;
            }
            MediaController c = activeController;
            if (c == null) {
                return;
            }
            Log.i(TAG, "steering " + (next ? "next" : "previous") + " -> " + c.getPackageName());
            try {
                if (next) {
                    c.getTransportControls().skipToNext();
                } else {
                    c.getTransportControls().skipToPrevious();
                }
            } catch (Exception e) {
                Log.w(TAG, "steering transport failed for " + c.getPackageName() + ": " + e);
            }
        }
    };

    private final BroadcastReceiver screenReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            screenOn = !Intent.ACTION_SCREEN_OFF.equals(intent.getAction());
            scheduleRefresh();
        }
    };

    /** Callback bound to one MediaController. */
    private final class Watched extends MediaController.Callback {
        final MediaController controller;
        final String pkg;

        Watched(MediaController controller) {
            this.controller = controller;
            this.pkg = controller.getPackageName();
        }

        boolean isAllowed() {
            return AppFilter.isAllowed(DockOverlayService.this, pkg, controller);
        }

        @Override
        public void onPlaybackStateChanged(PlaybackState state) {
            boolean playing = isPlaying(state);
            boolean allowed = isAllowed();
            if (allowed) {
                if (playing) {
                    if (!isSameController(controller, activeController)) {
                        Log.i(TAG, "switching active music app -> " + pkg);
                        setActiveController(controller);
                    }
                    if (otherSourceActive) {
                        Log.i(TAG, pkg + " playing, taking over the dock");
                        otherSourceActive = false;
                    }
                    scheduleRefresh();
                    restartProgress();
                } else if (isSameController(controller, activeController)) {
                    scheduleRefresh();
                    restartProgress();
                }
            } else if (playing && !isPlaying(activeController) && !otherSourceActive) {
                Log.i(TAG, pkg + " (non-managed) started playing, handing the dock back");
                otherSourceActive = true;
                scheduleRefresh();
            }
        }

        @Override
        public void onMetadataChanged(MediaMetadata metadata) {
            if (isSameController(controller, activeController)) {
                scheduleRefresh();
            }
        }

        @Override
        public void onSessionDestroyed() {
            if (isSameController(controller, activeController)) {
                Log.i(TAG, "active music session destroyed: " + pkg);
                setActiveController(findAnyPlayingAllowed(controller));
                scheduleRefresh();
            }
        }
    }

    @Override
    protected void onServiceConnected() {
        // Use Application WindowManager so TYPE_SYSTEM_ALERT is not pinned to the accessibility layer.
        windowManager = getApplicationContext().getSystemService(WindowManager.class);
        sessionManager = getSystemService(MediaSessionManager.class);
        listenerComponent = new ComponentName(this, MediaListener.class);

        IntentFilter screenFilter = new IntentFilter(Intent.ACTION_SCREEN_OFF);
        screenFilter.addAction(Intent.ACTION_SCREEN_ON);
        registerReceiver(screenReceiver, screenFilter);
        registerReceiver(mediaButtonReceiver, new IntentFilter(Intent.ACTION_MEDIA_BUTTON));
        registerReceiver(configReceiver, new IntentFilter(AppFilter.ACTION_CONFIG_CHANGED));
        getContentResolver().registerContentObserver(
                Settings.Global.getUriFor(MEDIA_CENTER_SOURCE), false, sourceObserver);

        publishStatus("", "", "", false);
        Log.i(TAG, "service connected");
        initSessions();
    }

    private void initSessions() {
        try {
            sessionManager.addOnActiveSessionsChangedListener(sessionsListener, listenerComponent, handler);
            List<MediaController> sessions = sessionManager.getActiveSessions(listenerComponent);
            sessionsReady = true;
            onSessionsChanged(sessions);
            if (!isPlaying(activeController) && (anyNonAllowedPlaying() || lastActiveIsNonAllowed(sessions))) {
                otherSourceActive = true;
            }
            Log.i(TAG, "watching " + sessions.size() + " media sessions, active="
                    + (activeController != null ? activeController.getPackageName() : "none")
                    + ", otherSourceActive=" + otherSourceActive);
            scheduleRefresh();
        } catch (SecurityException e) {
            Log.w(TAG, "no media session access yet, waiting for notification listener permission");
            handler.postDelayed(sessionRetry, SESSION_RETRY_MS);
        }
    }

    private void onSessionsChanged(List<MediaController> sessions) {
        for (Watched w : watched) {
            try {
                w.controller.unregisterCallback(w);
            } catch (Exception ignored) {
            }
        }
        watched.clear();

        MediaController previous = activeController;
        MediaController matchedPrevious = null;
        MediaController playingAllowed = null;
        MediaController topAllowed = null;

        if (sessions != null) {
            for (MediaController c : sessions) {
                Watched w = new Watched(c);
                try {
                    c.registerCallback(w, handler);
                } catch (Exception ignored) {
                }
                watched.add(w);
                AppFilter.recordSeenPackage(this, w.pkg);

                if (w.isAllowed()) {
                    if (isSameController(c, previous) && matchedPrevious == null) {
                        matchedPrevious = c;
                    }
                    if (isPlaying(c) && playingAllowed == null) {
                        playingAllowed = c;
                    }
                    if (topAllowed == null && hasValidSessionState(c)) {
                        topAllowed = c;
                    }
                }
            }
        }

        // Priority: currently playing allowed app (prefer previous if still playing) > previous allowed app > top recent allowed app.
        MediaController chosen;
        if (matchedPrevious != null && isPlaying(matchedPrevious)) {
            chosen = matchedPrevious;
        } else if (playingAllowed != null) {
            chosen = playingAllowed;
        } else if (matchedPrevious != null) {
            chosen = matchedPrevious;
        } else {
            chosen = topAllowed;
        }

        boolean switched = !isSameController(chosen, previous);
        setActiveController(chosen);
        if (chosen != null) {
            if (isPlaying(chosen)) {
                otherSourceActive = false;
            } else if (switched && previous == null && !anyNonAllowedPlaying() && !lastActiveIsNonAllowed(sessions)) {
                otherSourceActive = false;
            }
        }

        StringBuilder sb = new StringBuilder("sessions:");
        for (Watched w : watched) {
            PlaybackState st = w.controller.getPlaybackState();
            sb.append(' ').append(w.pkg)
                    .append(w.isAllowed() ? "(on)" : "(off)")
                    .append('=').append(st != null ? st.getState() : -1);
        }
        Log.i(TAG, sb.toString());

        handler.removeCallbacks(windowTick);
        if (activeController != null && AppFilter.isOverlayEnabled(this)) {
            handler.post(windowTick);
        }
        scheduleRefresh();
    }

    private void setActiveController(MediaController next) {
        if (!isSameController(activeController, next)) {
            activeController = next;
            artKey = null;
        } else {
            activeController = next;
        }
    }

    private MediaController findAnyPlayingAllowed(MediaController exclude) {
        for (Watched w : watched) {
            if (!isSameController(w.controller, exclude) && w.isAllowed() && isPlaying(w.controller)) {
                return w.controller;
            }
        }
        return null;
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (activeController != null && AppFilter.isOverlayEnabled(this)) {
            scheduleRefresh();
        }
    }

    @Override
    public void onInterrupt() {
    }

    @Override
    public void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        hideOverlay();
        if (sessionsReady) {
            try {
                sessionManager.removeOnActiveSessionsChangedListener(sessionsListener);
            } catch (Exception ignored) {
            }
        }
        for (Watched w : watched) {
            try {
                w.controller.unregisterCallback(w);
            } catch (Exception ignored) {
            }
        }
        watched.clear();
        try {
            getContentResolver().unregisterContentObserver(sourceObserver);
        } catch (Exception ignored) {
        }
        try {
            unregisterReceiver(screenReceiver);
            unregisterReceiver(mediaButtonReceiver);
            unregisterReceiver(configReceiver);
        } catch (IllegalArgumentException ignored) {
        }
        artLoader.shutdownNow();
        latestStatus = new StatusSnapshot(false, false, "", "", "", "", false);
        super.onDestroy();
    }

    private void scheduleRefresh() {
        handler.removeCallbacks(refresh);
        handler.postDelayed(refresh, REFRESH_DELAY_MS);
    }

    private void refresh() {
        if (!AppFilter.isOverlayEnabled(this)) {
            hideOverlay();
            publishStatus("", "", "", false);
            return;
        }
        if (activeController != null && !AppFilter.isAllowed(this, activeController.getPackageName(), activeController)) {
            setActiveController(findAnyPlayingAllowed(activeController));
        }
        // State callbacks only report changes; a session that shows up already playing never fires one.
        if (!otherSourceActive && !isPlaying(activeController) && anyNonAllowedPlaying()) {
            Log.i(TAG, "another non-managed source is playing, handing the dock back");
            otherSourceActive = true;
        }

        MediaController controller = activeController;
        String pkg = controller != null ? controller.getPackageName() : "";
        MediaMetadata metadata = controller != null ? controller.getMetadata() : null;
        PlaybackState state = controller != null ? controller.getPlaybackState() : null;

        String title = titleOf(metadata);
        String artist = artistOf(metadata);
        if (TextUtils.isEmpty(title) && !TextUtils.isEmpty(pkg)) {
            String[] fallback = MediaListener.getNotificationTitleArtist(pkg);
            if (fallback != null) {
                title = fallback[0];
                if (TextUtils.isEmpty(artist)) {
                    artist = fallback[1];
                }
            }
        }

        boolean wanted = screenOn && managedSourceIsCurrent() && !TextUtils.isEmpty(title);
        Rect dock = wanted ? findDock() : null;
        if (!Objects.equals(dock, dockRect)) {
            Log.i(TAG, dock != null ? "dock music widget at " + dock.toShortString() : "dock music widget not available");
            dockRect = dock;
        }
        if (wanted && dock != null) {
            showOverlay(dock);
            if (overlayShown) {
                bind(controller, metadata, state, title, artist);
            }
        } else {
            hideOverlay();
        }
        publishStatus(managedSourceIsCurrent() ? pkg : "",
                managedSourceIsCurrent() ? title : "",
                managedSourceIsCurrent() ? artist : "",
                managedSourceIsCurrent() && isPlaying(state));
    }

    private void publishStatus(String pkg, String title, String artist, boolean playing) {
        StatusSnapshot next = new StatusSnapshot(
                true,
                overlayShown,
                pkg != null ? pkg : "",
                TextUtils.isEmpty(pkg) ? "" : AppFilter.getAppLabel(this, pkg),
                title != null ? title : "",
                artist != null ? artist : "",
                playing
        );
        StatusSnapshot prev = latestStatus;
        latestStatus = next;
        if (prev.serviceConnected != next.serviceConnected
                || prev.overlayShown != next.overlayShown
                || prev.playing != next.playing
                || !Objects.equals(prev.packageName, next.packageName)
                || !Objects.equals(prev.title, next.title)
                || !Objects.equals(prev.artist, next.artist)) {
            Intent intent = new Intent(ACTION_STATUS_CHANGED);
            intent.setPackage(getPackageName());
            sendBroadcast(intent);
        }
    }

    /**
     * Bounds of the SystemUI dock window while it shows the music widget and nothing is drawn on top of
     * that part of it; null otherwise (dock hidden, full-screen app, notification shade, dialogs...).
     */
    private Rect findDock() {
        List<AccessibilityWindowInfo> windows = getWindows();
        Rect screen = windowManager.getCurrentWindowMetrics().getBounds();
        AccessibilityWindowInfo dockWindow = null;
        Rect dock = null;
        for (AccessibilityWindowInfo window : windows) {
            if (window.getType() != AccessibilityWindowInfo.TYPE_SYSTEM) {
                continue;
            }
            Rect b = new Rect();
            window.getBoundsInScreen(b);
            if (b.width() != screen.width() || b.bottom != screen.bottom || b.height() > DOCK_MAX_HEIGHT) {
                continue;
            }
            AccessibilityNodeInfo root = window.getRoot();
            if (root == null || !SYSUI_PKG.equals(String.valueOf(root.getPackageName()))) {
                continue;
            }
            if (!dockShowsMusic(root)) {
                return null;
            }
            dockWindow = window;
            dock = b;
            break;
        }
        if (dock == null) {
            return null;
        }
        Rect cover = overlayBounds(dock);
        for (AccessibilityWindowInfo window : windows) {
            if (window.getLayer() <= dockWindow.getLayer()
                    || window.getType() == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) {
                continue;
            }
            Rect wb = new Rect();
            window.getBoundsInScreen(wb);
            if (isOwnWindow(window, wb)) {
                continue;
            }
            if (Rect.intersects(wb, cover)) {
                return null;
            }
        }
        return dock;
    }

    private boolean isOwnWindow(AccessibilityWindowInfo window, Rect bounds) {
        return OVERLAY_TITLE.contentEquals(String.valueOf(window.getTitle()))
                || (overlayShown && bounds.equals(overlayRect));
    }

    private boolean dockShowsMusic(AccessibilityNodeInfo root) {
        List<AccessibilityNodeInfo> nodes = root.findAccessibilityNodeInfosByViewId(DOCK_MEDIA_ID);
        for (AccessibilityNodeInfo n : nodes) {
            if (n.isVisibleToUser()) {
                return true;
            }
        }
        return false;
    }

    private Rect overlayBounds(Rect dock) {
        return new Rect(dock.left + dp(OVERLAY_LEFT), dock.top, dock.left + dp(OVERLAY_RIGHT), dock.bottom);
    }

    // ---- overlay -------------------------------------------------------------------------------

    private void showOverlay(Rect dock) {
        Rect bounds = overlayBounds(dock);
        if (overlayShown && bounds.equals(overlayRect)) {
            return;
        }
        hideOverlay();
        if (overlay == null) {
            buildOverlay();
        }
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                bounds.width(), bounds.height(),
                // Layer 47 on this head unit, above the dock (38); see the note in AndroidManifest.xml.
                WindowManager.LayoutParams.TYPE_SYSTEM_ALERT,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.OPAQUE);
        lp.setFitInsetsTypes(0);
        lp.gravity = Gravity.TOP | Gravity.LEFT;
        lp.x = bounds.left;
        lp.y = bounds.top;
        lp.setTitle(OVERLAY_TITLE);
        try {
            windowManager.addView(overlay, lp);
            overlayShown = true;
            overlayRect = bounds;
            Log.i(TAG, "overlay shown at " + bounds.toShortString());
            restartProgress();
        } catch (Exception e) {
            overlayShown = false;
            overlayRect = null;
            Log.w(TAG, "failed to add overlay (check SYSTEM_ALERT_WINDOW permission): " + e);
        }
    }

    private void hideOverlay() {
        if (overlayShown) {
            try {
                windowManager.removeView(overlay);
            } catch (Exception ignored) {
            }
            overlayShown = false;
            overlayRect = null;
            handler.removeCallbacks(progressTick);
            Log.i(TAG, "overlay hidden");
        }
    }

    /** Builds the widget with the exact stock dock's layout; positions are relative to the overlay. */
    private void buildOverlay() {
        overlay = new FrameLayout(this);
        overlay.setBackgroundColor(0xff000000);
        overlay.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);

        View openArea = new View(this);
        openArea.setOnClickListener(v -> openCurrentApp());
        add(openArea, 0, 0, 320, FrameLayout.LayoutParams.MATCH_PARENT);

        coverView = new ImageView(this);
        coverView.setScaleType(ImageView.ScaleType.CENTER_CROP);
        round(coverView, 4);
        add(coverView, 28, 20, 48, 48);

        badgeView = new ImageView(this);
        badgeView.setScaleType(ImageView.ScaleType.FIT_CENTER);
        round(badgeView, 5);
        add(badgeView, 66, 58, 20, 20);

        titleView = text(22, 0xffffffff);
        add(titleView, 108, 8, 208, 28);

        artistView = text(16, 0x99ffffff);
        add(artistView, 108, 35, 208, 20);

        progressTrack = new View(this);
        progressTrack.setBackground(pill(0xff333333));
        add(progressTrack, 109, 61, 200, 5);

        progressFill = new View(this);
        progressFill.setBackground(pill(0xffffffff));
        add(progressFill, 109, 61, 0, 5);

        add(button(R.drawable.dock_prev, v -> transport(MediaController.TransportControls::skipToPrevious)), 324, 0, 88, 88);
        FrameLayout playPause = button(R.drawable.dock_play, v -> togglePlayPause());
        playPauseView = (ImageView) playPause.getChildAt(0);
        add(playPause, 416, 0, 88, 88);
        add(button(R.drawable.dock_next, v -> transport(MediaController.TransportControls::skipToNext)), 508, 0, 88, 88);
    }

    private void add(View v, int left, int top, int width, int height) {
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                width > 0 ? dp(width) : width, height > 0 ? dp(height) : height);
        lp.leftMargin = dp(left);
        lp.topMargin = dp(top);
        lp.gravity = Gravity.TOP | Gravity.LEFT;
        overlay.addView(v, lp);
    }

    private TextView text(float sp, int color) {
        TextView t = new TextView(this);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        t.setSingleLine(true);
        t.setEllipsize(TextUtils.TruncateAt.END);
        t.setIncludeFontPadding(false);
        t.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        return t;
    }

    private FrameLayout button(int icon, View.OnClickListener onClick) {
        FrameLayout frame = new FrameLayout(this);
        ImageView image = new ImageView(this);
        image.setImageResource(icon);
        frame.addView(image, new FrameLayout.LayoutParams(dp(48), dp(48), Gravity.CENTER));
        frame.setOnClickListener(onClick);
        frame.setOnTouchListener((v, e) -> {
            int action = e.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                image.setAlpha(0.5f);
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                image.setAlpha(1f);
            }
            return false;
        });
        return frame;
    }

    private void round(View v, int radiusDp) {
        final float r = dp(radiusDp);
        v.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), r);
            }
        });
        v.setClipToOutline(true);
    }

    private Drawable pill(int color) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(3));
        return d;
    }

    private void bind(MediaController controller, MediaMetadata metadata, PlaybackState state,
                      String title, String artist) {
        String pkg = controller.getPackageName();
        bindBadge(pkg);
        if (!title.contentEquals(titleView.getText())) {
            Log.i(TAG, "now playing [" + pkg + "]: " + title + " / " + artist);
            titleView.setText(title);
        }
        if (!artist.contentEquals(artistView.getText())) {
            artistView.setText(artist);
        }
        boolean playing = isPlaying(state);
        playPauseView.setImageResource(playing ? R.drawable.dock_pause : R.drawable.dock_play);
        bindArt(pkg, title, metadata);
        updateProgress();
    }

    private void bindBadge(String pkg) {
        if (Objects.equals(pkg, badgePkg)) {
            return;
        }
        badgePkg = pkg;
        try {
            badgeView.setImageDrawable(getPackageManager().getApplicationIcon(pkg));
        } catch (Exception e) {
            badgeView.setImageResource(R.drawable.ic_launcher);
        }
    }

    private void updateProgress() {
        MediaController c = activeController;
        if (c == null || progressFill == null || progressTrack == null) {
            return;
        }
        MediaMetadata m = c.getMetadata();
        PlaybackState s = c.getPlaybackState();
        long duration = m != null ? m.getLong(MediaMetadata.METADATA_KEY_DURATION) : 0;
        if (duration <= 0 || s == null || s.getPosition() == PlaybackState.PLAYBACK_POSITION_UNKNOWN) {
            // Graceful fallback when an app doesn't report track duration or position.
            progressTrack.setVisibility(View.INVISIBLE);
            progressFill.setVisibility(View.INVISIBLE);
            return;
        }
        progressTrack.setVisibility(View.VISIBLE);
        long pos = s.getPosition();
        if (s.getState() == PlaybackState.STATE_PLAYING) {
            float speed = s.getPlaybackSpeed() > 0 ? s.getPlaybackSpeed() : 1f;
            pos += (long) ((SystemClock.elapsedRealtime() - s.getLastPositionUpdateTime()) * speed);
        }
        float fraction = Math.max(0f, Math.min(1f, pos / (float) duration));
        int width = Math.round(dp(200) * fraction);
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) progressFill.getLayoutParams();
        if (lp.width != width) {
            lp.width = width;
            progressFill.setLayoutParams(lp);
        }
        progressFill.setVisibility(width > 0 ? View.VISIBLE : View.INVISIBLE);
    }

    private void restartProgress() {
        handler.removeCallbacks(progressTick);
        if (overlayShown) {
            handler.post(progressTick);
        }
    }

    private void bindArt(String pkg, String title, MediaMetadata m) {
        // 1. Direct Bitmap in MediaMetadata
        Bitmap bitmap = m != null ? firstBitmap(m, MediaMetadata.METADATA_KEY_ALBUM_ART,
                MediaMetadata.METADATA_KEY_ART, MediaMetadata.METADATA_KEY_DISPLAY_ICON) : null;
        if (bitmap != null && !bitmap.isRecycled()) {
            String key = "bmp:" + pkg + ":" + title + ":" + bitmap.getWidth() + "x" + bitmap.getHeight()
                    + ":" + System.identityHashCode(bitmap);
            if (!key.equals(artKey)) {
                artKey = key;
                coverView.setImageBitmap(bitmap);
            }
            return;
        }

        // 2. Artwork URI in MediaMetadata, with Notification LargeIcon + App Icon fallbacks
        String uri = m != null ? firstString(m, MediaMetadata.METADATA_KEY_ALBUM_ART_URI,
                MediaMetadata.METADATA_KEY_ART_URI, MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI) : null;
        String key = uri != null ? ("uri:" + pkg + ":" + uri) : ("notif:" + pkg + ":" + title);
        if (key.equals(artKey)) {
            return;
        }
        artKey = key;
        if (uri == null) {
            coverView.setImageDrawable(badgeView.getDrawable());
        }
        artLoader.execute(() -> {
            Bitmap loaded = uri != null ? loadBitmap(uri) : null;
            if (loaded == null) {
                // 3. Fallback to active media notification's LargeIcon
                loaded = MediaListener.getNotificationArt(DockOverlayService.this, pkg);
            }
            final Bitmap finalBitmap = loaded;
            handler.post(() -> {
                if (key.equals(artKey) && coverView != null) {
                    if (finalBitmap != null && !finalBitmap.isRecycled()) {
                        coverView.setImageBitmap(finalBitmap);
                    } else {
                        // 4. Final fallback: current app's launcher icon
                        coverView.setImageDrawable(badgeView.getDrawable());
                    }
                }
            });
        });
    }

    private Bitmap loadBitmap(String uri) {
        try {
            Uri u = Uri.parse(uri);
            String scheme = u.getScheme();
            InputStream in;
            HttpURLConnection conn = null;
            if ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme)) {
                conn = (HttpURLConnection) new URL(uri).openConnection();
                conn.setConnectTimeout(5000);
                conn.setReadTimeout(5000);
                in = conn.getInputStream();
            } else {
                in = getContentResolver().openInputStream(u);
            }
            if (in == null) {
                return null;
            }
            try {
                BitmapFactory.Options opts = new BitmapFactory.Options();
                opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
                Bitmap b = BitmapFactory.decodeStream(in, null, opts);
                if (b != null && b.getWidth() > 192) {
                    Bitmap scaled = Bitmap.createScaledBitmap(
                            b, 192, Math.max(1, Math.round(192f * b.getHeight() / b.getWidth())), true);
                    b.recycle();
                    b = scaled;
                }
                return b;
            } finally {
                in.close();
                if (conn != null) {
                    conn.disconnect();
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "cover load failed for " + uri + ": " + e);
            return null;
        }
    }

    // ---- controls ------------------------------------------------------------------------------

    private interface Transport {
        void run(MediaController.TransportControls controls);
    }

    private void transport(Transport t) {
        MediaController c = activeController;
        if (c != null) {
            try {
                t.run(c.getTransportControls());
            } catch (Exception e) {
                Log.w(TAG, "transport action failed: " + e);
            }
        }
    }

    private void togglePlayPause() {
        MediaController c = activeController;
        if (c == null) {
            return;
        }
        try {
            if (isPlaying(c)) {
                c.getTransportControls().pause();
                playPauseView.setImageResource(R.drawable.dock_play);
            } else {
                c.getTransportControls().play();
                playPauseView.setImageResource(R.drawable.dock_pause);
            }
        } catch (Exception e) {
            Log.w(TAG, "togglePlayPause failed: " + e);
        }
    }

    private void openCurrentApp() {
        MediaController c = activeController;
        if (c == null) {
            return;
        }
        PendingIntent session = c.getSessionActivity();
        try {
            if (session != null) {
                session.send();
                return;
            }
        } catch (PendingIntent.CanceledException e) {
            Log.w(TAG, "session activity canceled, falling back to launcher intent");
        }
        Intent launch = getPackageManager().getLaunchIntentForPackage(c.getPackageName());
        if (launch != null) {
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(launch);
        }
    }

    // ---- helpers -------------------------------------------------------------------------------

    private boolean managedSourceIsCurrent() {
        return activeController != null && !otherSourceActive;
    }

    private boolean anyNonAllowedPlaying() {
        for (Watched w : watched) {
            if (!w.isAllowed() && isPlaying(w.controller)) {
                return true;
            }
        }
        return false;
    }

    private boolean lastActiveIsNonAllowed(List<MediaController> sessions) {
        if (sessions == null || sessions.isEmpty()) {
            return false;
        }
        MediaController first = sessions.get(0);
        PlaybackState st = first.getPlaybackState();
        return !AppFilter.isAllowed(this, first.getPackageName(), first)
                && st != null && st.getState() != PlaybackState.STATE_NONE;
    }

    private static boolean hasValidSessionState(MediaController c) {
        if (c == null) {
            return false;
        }
        PlaybackState st = c.getPlaybackState();
        if (st != null && st.getState() != PlaybackState.STATE_NONE && st.getState() != PlaybackState.STATE_ERROR) {
            return true;
        }
        return !TextUtils.isEmpty(titleOf(c.getMetadata()));
    }

    private static boolean isSameController(MediaController a, MediaController b) {
        if (a == b) {
            return true;
        }
        if (a == null || b == null) {
            return false;
        }
        MediaSession.Token ta = a.getSessionToken();
        MediaSession.Token tb = b.getSessionToken();
        if (ta != null && tb != null) {
            return ta.equals(tb);
        }
        return Objects.equals(a.getPackageName(), b.getPackageName());
    }

    private static boolean isPlaying(MediaController c) {
        return c != null && isPlaying(c.getPlaybackState());
    }

    private static boolean isPlaying(PlaybackState s) {
        if (s == null) {
            return false;
        }
        int st = s.getState();
        return st == PlaybackState.STATE_PLAYING || st == PlaybackState.STATE_BUFFERING
                || st == PlaybackState.STATE_CONNECTING || st == PlaybackState.STATE_FAST_FORWARDING
                || st == PlaybackState.STATE_REWINDING || st == PlaybackState.STATE_SKIPPING_TO_NEXT
                || st == PlaybackState.STATE_SKIPPING_TO_PREVIOUS || st == PlaybackState.STATE_SKIPPING_TO_QUEUE_ITEM;
    }

    private static String titleOf(MediaMetadata m) {
        if (m == null) {
            return "";
        }
        String s = firstString(m, MediaMetadata.METADATA_KEY_TITLE, MediaMetadata.METADATA_KEY_DISPLAY_TITLE);
        return s != null ? s : "";
    }

    private static String artistOf(MediaMetadata m) {
        if (m == null) {
            return "";
        }
        String s = firstString(m, MediaMetadata.METADATA_KEY_ARTIST,
                MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE,
                MediaMetadata.METADATA_KEY_ALBUM_ARTIST,
                MediaMetadata.METADATA_KEY_AUTHOR);
        return s != null ? s : "";
    }

    private static String firstString(MediaMetadata m, String... keys) {
        for (String k : keys) {
            CharSequence v = m.getText(k);
            if (!TextUtils.isEmpty(v)) {
                return v.toString();
            }
        }
        return null;
    }

    private static Bitmap firstBitmap(MediaMetadata m, String... keys) {
        for (String k : keys) {
            Bitmap b = m.getBitmap(k);
            if (b != null) {
                return b;
            }
        }
        return null;
    }

    private int dp(float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }
}

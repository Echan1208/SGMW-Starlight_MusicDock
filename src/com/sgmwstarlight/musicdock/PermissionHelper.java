package com.sgmwstarlight.musicdock;

import android.Manifest;
import android.app.NotificationManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Log;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.concurrent.TimeUnit;

/**
 * Checks the required permissions and grants them.
 *
 * Activation tries, in order: the head unit's own adbd ({@link LocalAdb}, which opens a local channel to
 * it if wireless ADB is off; no root or computer needed), then su (rooted units). If both fail it explains why and
 * offers one manual command. Only overlay, notification listener and WRITE_SECURE_SETTINGS need a shell:
 * with WRITE_SECURE_SETTINGS the app enables its own accessibility service ({@link #ensureAccessibility}).
 */
public final class PermissionHelper {
    public static final String PKG = "com.sgmwstarlight.musicdock";
    public static final String ACCESSIBILITY_SERVICE = PKG + "/" + PKG + ".DockOverlayService";
    public static final String NOTIFICATION_LISTENER = PKG + "/" + PKG + ".MediaListener";

    /** Grant order matters: WRITE_SECURE_SETTINGS first, so MediaListener can enable the a11y service as soon as it binds. */
    private static final String GRANT_CMDS =
            "pm grant " + PKG + " android.permission.WRITE_SECURE_SETTINGS; "
                    + "appops set " + PKG + " SYSTEM_ALERT_WINDOW allow; "
                    + "cmd notification allow_listener " + PKG + "/.MediaListener 0";

    private PermissionHelper() {
    }

    public static final class Status {
        public final boolean overlay;
        public final boolean notificationListener;
        public final boolean accessibility;
        public final boolean writeSecureSettings;

        public Status(boolean overlay, boolean notificationListener,
                      boolean accessibility, boolean writeSecureSettings) {
            this.overlay = overlay;
            this.notificationListener = notificationListener;
            this.accessibility = accessibility;
            this.writeSecureSettings = writeSecureSettings;
        }

        public boolean allCoreGranted() {
            return overlay && notificationListener && accessibility;
        }

        public boolean allGranted() {
            return allCoreGranted() && writeSecureSettings;
        }

        public int grantedCount() {
            return (overlay ? 1 : 0) + (notificationListener ? 1 : 0)
                    + (accessibility ? 1 : 0) + (writeSecureSettings ? 1 : 0);
        }
    }

    /** Why one-click activation could not finish, in terms the UI can explain. */
    public enum Failure {
        NONE,
        /** adbd is off and the system did not let the app open it (or it never answered), and no usable su. */
        ADB_OFF,
        /** adbd answered but asked for a key (ro.adb.secure=1). */
        ADB_NEEDS_AUTH,
        /** Commands ran but some permission still isn't granted. */
        PARTIAL
    }

    public static final class ActivationResult {
        public final boolean success;
        public final Failure failure;
        public final String via;
        public final String detail;
        public final Status status;

        ActivationResult(boolean success, Failure failure, String via, String detail, Status status) {
            this.success = success;
            this.failure = failure;
            this.via = via;
            this.detail = detail;
            this.status = status;
        }
    }

    public static Status check(Context context) {
        return new Status(
                hasOverlayPermission(context),
                hasNotificationListener(context),
                hasAccessibilityService(context),
                hasWriteSecureSettings(context)
        );
    }

    public static boolean hasOverlayPermission(Context context) {
        return Settings.canDrawOverlays(context);
    }

    public static boolean hasNotificationListener(Context context) {
        ComponentName cn = new ComponentName(context, MediaListener.class);
        if (Build.VERSION.SDK_INT >= 27) {
            NotificationManager nm = context.getSystemService(NotificationManager.class);
            if (nm != null) {
                // The Settings.Secure mirror lags behind on Android 13; ask the service directly.
                return nm.isNotificationListenerAccessGranted(cn);
            }
        }
        String enabled = Settings.Secure.getString(
                context.getContentResolver(), "enabled_notification_listeners");
        return containsComponent(enabled, cn);
    }

    public static boolean hasAccessibilityService(Context context) {
        int on = Settings.Secure.getInt(
                context.getContentResolver(), Settings.Secure.ACCESSIBILITY_ENABLED, 0);
        if (on != 1) {
            return false;
        }
        String enabled = Settings.Secure.getString(
                context.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        ComponentName cn = new ComponentName(context, DockOverlayService.class);
        return containsComponent(enabled, cn);
    }

    public static boolean hasWriteSecureSettings(Context context) {
        return context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS)
                == PackageManager.PERMISSION_GRANTED;
    }

    static boolean containsComponent(String colonList, ComponentName cn) {
        if (TextUtils.isEmpty(colonList)) {
            return false;
        }
        String full = cn.flattenToString();
        String shortForm = cn.flattenToShortString();
        for (String entry : colonList.split(":")) {
            if (entry.equalsIgnoreCase(full) || entry.equalsIgnoreCase(shortForm)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Appends (never overwrites) DockOverlayService to enabled_accessibility_services using
     * WRITE_SECURE_SETTINGS. Returns true if it is enabled afterwards.
     */
    public static boolean ensureAccessibility(Context context) {
        if (hasAccessibilityService(context)) {
            return true;
        }
        if (!hasWriteSecureSettings(context)) {
            return false;
        }
        ComponentName service = new ComponentName(context, DockOverlayService.class);
        String enabled = Settings.Secure.getString(
                context.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        try {
            if (!containsComponent(enabled, service)) {
                String updated = TextUtils.isEmpty(enabled) || "null".equals(enabled)
                        ? service.flattenToString() : enabled + ":" + service.flattenToString();
                Settings.Secure.putString(context.getContentResolver(),
                        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, updated);
            }
            Settings.Secure.putInt(context.getContentResolver(), Settings.Secure.ACCESSIBILITY_ENABLED, 1);
            Log.i(DockOverlayService.TAG, "accessibility service enabled (was: " + enabled + ")");
        } catch (SecurityException e) {
            Log.w(DockOverlayService.TAG, "cannot enable accessibility service: " + e);
            return false;
        }
        return hasAccessibilityService(context);
    }

    /** One-click activation. Must be called from a background thread. */
    public static ActivationResult activate(Context context) {
        // 1. The unit's own adbd.
        LocalAdb.Result adb = LocalAdb.run(GRANT_CMDS, 15);
        boolean adbAuth = adb.outcome == LocalAdb.Outcome.NEEDS_AUTH;
        Log.i(DockOverlayService.TAG, "local adb activation: " + adb.outcome + " via=" + adb.via
                + " rc=" + adb.code + " " + adb.out);
        String via = null;
        String detail = adb.out;
        if (adb.outcome == LocalAdb.Outcome.OK) {
            via = "车机调试服务";
        } else {
            // 2. su, for rooted units.
            String su = runSu(GRANT_CMDS);
            if (su != null) {
                via = "root";
                detail = su;
            }
        }

        if (via == null) {
            return new ActivationResult(false, adbAuth ? Failure.ADB_NEEDS_AUTH : Failure.ADB_OFF,
                    null, detail, check(context));
        }

        Status after = waitForGrants(context);
        if (after.allGranted()) {
            return new ActivationResult(true, Failure.NONE, via, detail, after);
        }
        return new ActivationResult(false, Failure.PARTIAL, via, detail, after);
    }

    /** Polls for up to ~3 s while the system binds the listener, then enables the a11y service. */
    private static Status waitForGrants(Context context) {
        Status s = check(context);
        for (int i = 0; i < 15 && !s.allGranted(); i++) {
            if (s.writeSecureSettings) {
                ensureAccessibility(context);
            }
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            s = check(context);
        }
        return s;
    }

    /** Runs {@code script} through su; returns its output, or null if su is unusable or failed. */
    private static String runSu(String script) {
        Process process = null;
        try {
            process = new ProcessBuilder("su").redirectErrorStream(true).start();
            try (OutputStream os = process.getOutputStream()) {
                os.write((script + "\nexit\n").getBytes(StandardCharsets.UTF_8));
            }
            StringBuilder out = new StringBuilder();
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    out.append(line).append('\n');
                }
            }
            if (!process.waitFor(10, TimeUnit.SECONDS) || process.exitValue() != 0) {
                return null;
            }
            return out.toString().trim();
        } catch (Exception e) {
            return null;
        } finally {
            if (process != null) {
                process.destroy();
            }
        }
    }

    /** One command for a computer: works unchanged in macOS/Linux terminals, Windows cmd and PowerShell. */
    public static String computerCommand() {
        return "adb shell \"" + GRANT_CMDS + "\"";
    }

    /** The same command for a phone ADB app's shell window (甲壳虫 ADB etc.), which is already inside adb shell. */
    public static String phoneShellCommand() {
        return GRANT_CMDS;
    }

    /** The head unit's Wi-Fi IPv4 address, or "" if none. */
    public static String wifiIp() {
        try {
            for (NetworkInterface nif : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!nif.isUp() || nif.isLoopback()) {
                    continue;
                }
                String name = nif.getName();
                if (!name.startsWith("wlan") && !name.startsWith("ap") && !name.startsWith("swlan")) {
                    continue;
                }
                for (InetAddress a : Collections.list(nif.getInetAddresses())) {
                    if (a instanceof Inet4Address) {
                        return a.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    /** The adb TCP port this unit is configured for, or "" if wireless ADB isn't configured. */
    public static String adbPort() {
        String p = LocalAdb.sysProp("service.adb.tcp.port");
        if (TextUtils.isEmpty(p) || "0".equals(p) || "-1".equals(p)) {
            p = LocalAdb.sysProp("persist.adb.tcp.port");
        }
        return TextUtils.isEmpty(p) || "0".equals(p) || "-1".equals(p) ? "" : p;
    }
}

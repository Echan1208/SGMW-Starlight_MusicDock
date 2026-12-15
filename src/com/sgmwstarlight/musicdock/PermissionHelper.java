package com.sgmwstarlight.musicdock;

import android.Manifest;
import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageManager;
import android.provider.Settings;
import android.text.TextUtils;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/**
 * Checks the 4 required permissions, runs one-click activation via system su (mode A),
 * and formats the 4 fallback ADB commands when su is unavailable.
 */
public final class PermissionHelper {
    public static final String PKG = "com.sgmwstarlight.musicdock";
    public static final String ACCESSIBILITY_SERVICE = PKG + "/" + PKG + ".DockOverlayService";
    public static final String NOTIFICATION_LISTENER = PKG + "/" + PKG + ".MediaListener";

    private static final String[] SU_PATHS = {
            "/system/xbin/su",
            "/system/bin/su",
            "/sbin/su",
            "/vendor/bin/su"
    };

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
            return overlay && notificationListener && accessibility && writeSecureSettings;
        }
    }

    public static final class ActivationResult {
        public final boolean success;
        public final String message;
        public final Status status;

        public ActivationResult(boolean success, String message, Status status) {
            this.success = success;
            this.message = message;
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
        String enabled = Settings.Secure.getString(
                context.getContentResolver(), "enabled_notification_listeners");
        ComponentName cn = new ComponentName(context, MediaListener.class);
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
     * Attempts one-click activation on the head unit using system su (appending, never overwriting,
     * enabled_accessibility_services). Must be called from a background thread.
     */
    public static ActivationResult activateViaRoot(Context context) {
        String suBin = findSuBinary();
        String script = buildRootScript();
        StringBuilder output = new StringBuilder();
        int exitCode = -1;
        Process process = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(suBin);
            pb.redirectErrorStream(true);
            process = pb.start();
            try (OutputStream os = process.getOutputStream()) {
                os.write(script.getBytes(StandardCharsets.UTF_8));
                os.flush();
            }
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (output.length() > 0) {
                        output.append('\n');
                    }
                    output.append(line);
                }
            }
            if (process.waitFor(10, TimeUnit.SECONDS)) {
                exitCode = process.exitValue();
            } else {
                process.destroyForcibly();
                return new ActivationResult(false, "一键授权超时，请改用下方 ADB 命令手动授权。", check(context));
            }
        } catch (Exception e) {
            return new ActivationResult(false,
                    "当前车机无法在应用内调用 root 权限（" + e.getMessage() + "），请使用下方 4 条 ADB 命令授权。",
                    check(context));
        } finally {
            if (process != null) {
                process.destroy();
            }
        }

        // Give system services a short moment to apply settings.
        try {
            Thread.sleep(400);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }

        Status after = check(context);
        if (after.allGranted()) {
            return new ActivationResult(true, "全部 4 项权限已一键激活，播放任意第三方音乐即可生效！", after);
        }
        String detail = output.toString().trim();
        String reason = exitCode != 0
                ? "root 授权未通过（退出码 " + exitCode + (detail.isEmpty() ? "" : "：" + detail) + "）"
                : "部分权限尚未生效" + (detail.isEmpty() ? "" : "（" + detail + "）");
        return new ActivationResult(false, reason + "，请使用下方 4 条 ADB 命令手动授权。", after);
    }

    private static String findSuBinary() {
        for (String path : SU_PATHS) {
            File f = new File(path);
            if (f.exists() && f.canExecute()) {
                return path;
            }
        }
        return "su";
    }

    private static String buildRootScript() {
        return "appops set " + PKG + " SYSTEM_ALERT_WINDOW allow\n"
                + "cmd notification allow_listener " + NOTIFICATION_LISTENER + " 0\n"
                + "pm grant " + PKG + " android.permission.WRITE_SECURE_SETTINGS\n"
                + "SVC='" + ACCESSIBILITY_SERVICE + "'\n"
                + "OLD=$(settings get secure enabled_accessibility_services | tr -d '\\r')\n"
                + "if [ -z \"$OLD\" ] || [ \"$OLD\" = \"null\" ]; then\n"
                + "  settings put secure enabled_accessibility_services \"$SVC\"\n"
                + "else\n"
                + "  case \":$OLD:\" in\n"
                + "    *\":$SVC:\"*) ;;\n"
                + "    *) settings put secure enabled_accessibility_services \"$OLD:$SVC\" ;;\n"
                + "  esac\n"
                + "fi\n"
                + "settings put secure accessibility_enabled 1\n"
                + "exit\n";
    }

    /** Returns the 4 standalone ADB commands for fallback manual authorization. */
    public static String[] getAdbCommands() {
        return new String[]{
                "adb shell appops set " + PKG + " SYSTEM_ALERT_WINDOW allow",
                "adb shell cmd notification allow_listener " + NOTIFICATION_LISTENER + " 0",
                "adb shell pm grant " + PKG + " android.permission.WRITE_SECURE_SETTINGS",
                "adb shell 'SVC=" + ACCESSIBILITY_SERVICE
                        + "; OLD=$(settings get secure enabled_accessibility_services | tr -d \"\\r\"); "
                        + "if [ -z \"$OLD\" ] || [ \"$OLD\" = \"null\" ]; then "
                        + "settings put secure enabled_accessibility_services \"$SVC\"; "
                        + "else case \":$OLD:\" in *\":$SVC:\"*) ;; *) "
                        + "settings put secure enabled_accessibility_services \"$OLD:$SVC\" ;; esac; fi; "
                        + "settings put secure accessibility_enabled 1'"
        };
    }

    public static String getAdbCommandsBlock() {
        String[] cmds = getAdbCommands();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < cmds.length; i++) {
            if (i > 0) {
                sb.append("\n\n");
            }
            sb.append(cmds[i]);
        }
        return sb.toString();
    }
}

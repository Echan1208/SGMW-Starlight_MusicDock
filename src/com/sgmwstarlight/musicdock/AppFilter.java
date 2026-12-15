package com.sgmwstarlight.musicdock;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.session.MediaController;
import android.os.Build;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Decides which apps' MediaSessions MusicDock should take over on the bottom dock,
 * filters out stock media center sources (to avoid dock conflicts and double steering-wheel skips)
 * as well as non-music apps (video, navigation, browsers, IM), and stores user overrides.
 */
public final class AppFilter {
    public static final String ACTION_CONFIG_CHANGED = "com.sgmwstarlight.musicdock.ACTION_CONFIG_CHANGED";

    private static final String PREFS = "musicdock_prefs";
    private static final String KEY_OVERLAY_ENABLED = "overlay_enabled";
    private static final String KEY_MANUAL_ALLOW = "manual_allow";
    private static final String KEY_MANUAL_BLOCK = "manual_block";
    private static final String KEY_SEEN_SESSIONS = "seen_sessions";

    /** Stock SGMW sources and system/helper packages that must stay with the stock dock. */
    private static final Set<String> STOCK_OR_SYSTEM_EXACT = new HashSet<>(Arrays.asList(
            "com.sgmw.local.media",
            "com.android.bluetooth",
            "com.android.car.media.localmediaplayer",
            "com.sgmw.local.video",
            "com.sgmw.voicecontrol",
            "com.sgmw.voice_engine",
            "com.aispeech.lyra.daemon",
            "com.sgmw.navi",
            "com.sgmw.phone",
            "com.android.server.telecom",
            "com.sgmw.dlna",
            "com.sgmw.launcher",
            "com.android.systemui",
            "com.sgmwstarlight.amdock",
            "com.sgmwstarlight.musicdock",
            "com.sgmwstarlight.stardash",
            "com.sgmwstarlight.gearvoice",
            "com.sgmwstarlight.chargepower",
            "com.sgmwstarlight.dashlab",
            "com.ahuang.pwoff"
    ));

    /** Mainstream third-party music / audio / podcast apps allowed by default. */
    private static final Set<String> KNOWN_MUSIC_EXACT = new HashSet<>(Arrays.asList(
            "com.apple.android.music",
            "com.netease.cloudmusic",
            "com.netease.cloudmusic.iot",
            "com.netease.cloudmusic.lite",
            "com.tencent.qqmusic",
            "com.tencent.qqmusiccar",
            "com.tencent.qqmusicpad",
            "com.luna.music",
            "com.spotify.music",
            "com.spotify.lite",
            "com.google.android.apps.youtube.music",
            "cn.kuwo.player",
            "cn.kuwo.kwmusiccar",
            "com.kugou.android",
            "com.kugou.android.auto",
            "com.kugou.android.lite",
            "com.ximalaya.ting.android",
            "com.ximalaya.ting.android.car",
            "com.moriafly.salt.music",
            "com.salt.music",
            "com.maxmpz.audioplayer",
            "com.foobar2000.foobar2000",
            "com.hiby.music",
            "com.fiio.music",
            "com.neutroncode.mp",
            "cn.toside.music.mobile",
            "cn.wenyu.bodian",
            "cmccwm.mobilemusic",
            "fm.qingting.qtradio",
            "com.xs.fm",
            "com.dragon.read",
            "com.luojilab.player",
            "app.podcast.cosmos",
            "bubei.tingshu",
            "com.audible.application",
            "com.pocketcasts.android",
            "com.aspiro.tidal",
            "com.qobuz.music",
            "deezer.android.app",
            "com.soundcloud.android",
            "tv.plex.labs.plexamp",
            "com.amazon.mp3",
            "com.huawei.music",
            "com.miui.player",
            "com.heytap.music",
            "com.oppo.music",
            "com.vivo.music"
    ));

    /** Non-music apps that commonly create MediaSessions and should be excluded by default. */
    private static final Set<String> KNOWN_NON_MUSIC_EXACT = new HashSet<>(Arrays.asList(
            "com.bilibili.bilithings",
            "tv.danmaku.bili",
            "com.bilibili.app.in",
            "com.arcvideo.car.iqy.video",
            "com.google.android.youtube",
            "com.netflix.mediaclient",
            "mark.via",
            "com.android.chrome",
            "com.microsoft.emmx",
            "org.mozilla.firefox",
            "com.tencent.mtt",
            "com.quark.browser",
            "com.tencent.mm",
            "com.tencent.mobileqq",
            "com.ccffee.shaolegebing",
            "com.zzh.lingfansinstaller",
            "com.yunpan.appmanage"
    ));

    private static final String[] KNOWN_NON_MUSIC_PREFIXES = {
            "com.qiyi.video",
            "com.tencent.qqlive",
            "com.youku.",
            "com.ss.android.ugc.aweme",
            "com.smile.gifmaker",
            "com.hunantv.",
            "com.UCMobile",
            "com.baidu.searchbox",
            "com.autonavi.",
            "com.baidu.BaiduMap",
            "com.baidu.naviauto",
            "com.tencent.map",
            "com.vidure."
    };

    private AppFilter() {
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static boolean isOverlayEnabled(Context context) {
        return prefs(context).getBoolean(KEY_OVERLAY_ENABLED, true);
    }

    public static void setOverlayEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_OVERLAY_ENABLED, enabled).apply();
        notifyConfigChanged(context);
    }

    public static boolean isStockOrSystemMedia(String pkg) {
        if (pkg == null || pkg.isEmpty()) {
            return true;
        }
        if (STOCK_OR_SYSTEM_EXACT.contains(pkg)) {
            return true;
        }
        return pkg.startsWith("com.sgmw.")
                || pkg.startsWith("com.car.sgmw.")
                || pkg.startsWith("com.android.")
                || pkg.equals("android");
    }

    public static boolean isKnownMusicPackage(String pkg) {
        return pkg != null && KNOWN_MUSIC_EXACT.contains(pkg);
    }

    public static boolean isKnownNonMusicPackage(String pkg) {
        if (pkg == null) {
            return false;
        }
        if (KNOWN_NON_MUSIC_EXACT.contains(pkg)) {
            return true;
        }
        for (String prefix : KNOWN_NON_MUSIC_PREFIXES) {
            if (pkg.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    public static boolean isAllowed(Context context, String pkg, MediaController controller) {
        if (pkg == null || pkg.isEmpty() || isStockOrSystemMedia(pkg)) {
            return false;
        }
        SharedPreferences p = prefs(context);
        Set<String> allow = p.getStringSet(KEY_MANUAL_ALLOW, Collections.emptySet());
        if (allow.contains(pkg)) {
            return true;
        }
        Set<String> block = p.getStringSet(KEY_MANUAL_BLOCK, Collections.emptySet());
        if (block.contains(pkg)) {
            return false;
        }
        AudioAttributes attrs = null;
        if (controller != null) {
            MediaController.PlaybackInfo info = controller.getPlaybackInfo();
            if (info != null) {
                attrs = info.getAudioAttributes();
            }
        }
        return isAllowedByDefault(context, pkg, attrs);
    }

    public static boolean isAllowedByDefault(Context context, String pkg, AudioAttributes attrs) {
        if (pkg == null || pkg.isEmpty() || isStockOrSystemMedia(pkg)) {
            return false;
        }
        if (isKnownNonMusicPackage(pkg)) {
            return false;
        }
        if (isKnownMusicPackage(pkg)) {
            return true;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                ApplicationInfo info = context.getPackageManager().getApplicationInfo(pkg, 0);
                int cat = info.category;
                if (cat == ApplicationInfo.CATEGORY_AUDIO) {
                    return true;
                }
                if (cat == ApplicationInfo.CATEGORY_VIDEO
                        || cat == ApplicationInfo.CATEGORY_GAME
                        || cat == ApplicationInfo.CATEGORY_MAPS
                        || cat == ApplicationInfo.CATEGORY_SOCIAL
                        || cat == ApplicationInfo.CATEGORY_NEWS
                        || cat == ApplicationInfo.CATEGORY_IMAGE) {
                    return false;
                }
            } catch (PackageManager.NameNotFoundException ignored) {
            }
        }
        if (attrs != null) {
            int contentType = attrs.getContentType();
            if (contentType == AudioAttributes.CONTENT_TYPE_MOVIE) {
                return false;
            }
            if (contentType == AudioAttributes.CONTENT_TYPE_MUSIC) {
                return true;
            }
        }
        String lower = pkg.toLowerCase(Locale.ROOT);
        if (lower.contains("video") || lower.contains("movie") || lower.contains("browser")
                || lower.contains("navi") || lower.contains("map") || lower.contains("dash")
                || lower.contains("installer") || lower.contains("manage")) {
            return false;
        }
        return lower.contains("music") || lower.contains("audio") || lower.contains("radio")
                || lower.contains("podcast") || lower.contains("tingshu") || lower.contains(".fm");
    }

    public static void setPackageAllowed(Context context, String pkg, boolean allowed) {
        if (pkg == null || pkg.isEmpty() || isStockOrSystemMedia(pkg)) {
            return;
        }
        SharedPreferences p = prefs(context);
        Set<String> allow = new HashSet<>(p.getStringSet(KEY_MANUAL_ALLOW, Collections.emptySet()));
        Set<String> block = new HashSet<>(p.getStringSet(KEY_MANUAL_BLOCK, Collections.emptySet()));
        boolean defaultAllowed = isAllowedByDefault(context, pkg, null);
        allow.remove(pkg);
        block.remove(pkg);
        if (allowed != defaultAllowed) {
            if (allowed) {
                allow.add(pkg);
            } else {
                block.add(pkg);
            }
        }
        p.edit()
                .putStringSet(KEY_MANUAL_ALLOW, allow)
                .putStringSet(KEY_MANUAL_BLOCK, block)
                .apply();
        notifyConfigChanged(context);
    }

    public static void resetOverrides(Context context) {
        prefs(context).edit()
                .remove(KEY_MANUAL_ALLOW)
                .remove(KEY_MANUAL_BLOCK)
                .apply();
        notifyConfigChanged(context);
    }

    public static void recordSeenPackage(Context context, String pkg) {
        if (pkg == null || pkg.isEmpty() || isStockOrSystemMedia(pkg)) {
            return;
        }
        SharedPreferences p = prefs(context);
        Set<String> seen = p.getStringSet(KEY_SEEN_SESSIONS, Collections.emptySet());
        if (seen.contains(pkg)) {
            return;
        }
        Set<String> updated = new HashSet<>(seen);
        updated.add(pkg);
        p.edit().putStringSet(KEY_SEEN_SESSIONS, updated).apply();
    }

    public static Set<String> getSeenPackages(Context context) {
        return new HashSet<>(prefs(context).getStringSet(KEY_SEEN_SESSIONS, Collections.emptySet()));
    }

    public static String getAppLabel(Context context, String pkg) {
        if (pkg == null || pkg.isEmpty()) {
            return "";
        }
        try {
            PackageManager pm = context.getPackageManager();
            ApplicationInfo info = pm.getApplicationInfo(pkg, 0);
            CharSequence label = pm.getApplicationLabel(info);
            return label != null ? label.toString() : pkg;
        } catch (Exception e) {
            return pkg;
        }
    }

    private static void notifyConfigChanged(Context context) {
        Intent intent = new Intent(ACTION_CONFIG_CHANGED);
        intent.setPackage(context.getPackageName());
        context.sendBroadcast(intent);
    }
}

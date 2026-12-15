package com.sgmwstarlight.musicdock;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Car-friendly landscape setup UI for MusicDock:
 * - Live status of all 4 required permissions
 * - Mode A one-click activation via system su
 * - Fallback panel showing the exact 4 ADB commands with one-tap copy
 * - Live playback takeover status card
 * - Installed third-party app allow/block manager
 */
public class MainActivity extends Activity {
    private static final int COLOR_BG = 0xFF0B1018;
    private static final int COLOR_CARD = 0xFF141D2B;
    private static final int COLOR_CARD_INNER = 0xFF0E1520;
    private static final int COLOR_BORDER = 0xFF23324A;
    private static final int COLOR_ACCENT = 0xFF38BDF8;
    private static final int COLOR_ACCENT_DARK = 0xFF0C4A6E;
    private static final int COLOR_GREEN = 0xFF22C55E;
    private static final int COLOR_GREEN_BG = 0xFF0F2E1E;
    private static final int COLOR_AMBER = 0xFFF59E0B;
    private static final int COLOR_AMBER_BG = 0xFF33220B;
    private static final int COLOR_TEXT = 0xFFF1F5F9;
    private static final int COLOR_SUBTEXT = 0xFF94A3B8;
    private static final int COLOR_MUTED = 0xFF64748B;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService bgExecutor = Executors.newSingleThreadExecutor();

    private TextView headerStatusBadge;
    private Switch masterSwitch;

    private TextView permOverlayBadge;
    private TextView permNotifBadge;
    private TextView permAccessBadge;
    private TextView permSecureBadge;
    private Button activateButton;
    private TextView activationFeedback;

    private LinearLayout adbBody;
    private TextView adbToggleText;
    private boolean adbExpanded;
    private boolean adbUserToggled;

    private TextView liveStatusTitle;
    private TextView liveStatusSub;

    private LinearLayout appListContainer;
    private TextView appCountText;

    private boolean activating;
    private boolean showingFailureFeedback;

    private final BroadcastReceiver statusReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            refreshLiveStatus();
        }
    };

    private static final class AppEntry {
        final String pkg;
        final String label;
        final Drawable icon;
        final boolean allowed;
        final boolean seenSession;
        final boolean defaultMusic;

        AppEntry(String pkg, String label, Drawable icon, boolean allowed,
                 boolean seenSession, boolean defaultMusic) {
            this.pkg = pkg;
            this.label = label;
            this.icon = icon;
            this.allowed = allowed;
            this.seenSession = seenSession;
            this.defaultMusic = defaultMusic;
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(COLOR_BG);
        getWindow().setNavigationBarColor(COLOR_BG);
        setContentView(buildRootView());
    }

    @Override
    protected void onResume() {
        super.onResume();
        registerReceiver(statusReceiver, new IntentFilter(DockOverlayService.ACTION_STATUS_CHANGED));
        refreshPermissionStatus();
        refreshLiveStatus();
        loadAppList();
    }

    @Override
    protected void onPause() {
        try {
            unregisterReceiver(statusReceiver);
        } catch (IllegalArgumentException ignored) {
        }
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        bgExecutor.shutdownNow();
        super.onDestroy();
    }

    private View buildRootView() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(COLOR_BG);
        root.setPadding(dp(28), dp(20), dp(28), dp(24));

        root.addView(buildHeader(), new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        View spacer = new View(this);
        root.addView(spacer, new LinearLayout.LayoutParams(1, dp(16)));

        LinearLayout columns = new LinearLayout(this);
        columns.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams colParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        root.addView(columns, colParams);

        ScrollView leftScroll = new ScrollView(this);
        leftScroll.setFillViewport(true);
        leftScroll.setVerticalScrollBarEnabled(false);
        leftScroll.addView(buildLeftColumn());
        LinearLayout.LayoutParams leftLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.MATCH_PARENT, 1.05f);
        leftLp.rightMargin = dp(20);
        columns.addView(leftScroll, leftLp);

        LinearLayout rightCol = buildRightColumn();
        LinearLayout.LayoutParams rightLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.MATCH_PARENT, 1.0f);
        columns.addView(rightCol, rightLp);

        return root;
    }

    private View buildHeader() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackground(cardBg(COLOR_CARD, 16, COLOR_BORDER));
        bar.setPadding(dp(20), dp(14), dp(20), dp(14));

        ImageView icon = new ImageView(this);
        icon.setImageResource(R.drawable.ic_launcher);
        LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(dp(46), dp(46));
        iconLp.rightMargin = dp(16);
        bar.addView(icon, iconLp);

        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        titles.addView(label("音乐底栏控件  MusicDock", 22, COLOR_TEXT, true));
        TextView sub = label("2025 款五菱星光 · 通用第三方音乐底栏显示与方向盘切歌", 14, COLOR_SUBTEXT, false);
        sub.setPadding(0, dp(3), 0, 0);
        titles.addView(sub);
        bar.addView(titles, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        headerStatusBadge = pillText("检测中", 14, COLOR_AMBER, COLOR_AMBER_BG);
        LinearLayout.LayoutParams badgeLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        badgeLp.rightMargin = dp(20);
        bar.addView(headerStatusBadge, badgeLp);

        TextView switchLabel = label("启用控件", 16, COLOR_TEXT, true);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        slp.rightMargin = dp(10);
        bar.addView(switchLabel, slp);

        masterSwitch = new Switch(this);
        masterSwitch.setChecked(AppFilter.isOverlayEnabled(this));
        masterSwitch.setOnCheckedChangeListener((btn, checked) -> {
            AppFilter.setOverlayEnabled(this, checked);
            refreshPermissionStatus();
            refreshLiveStatus();
        });
        bar.addView(masterSwitch);

        return bar;
    }

    private View buildLeftColumn() {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(0, 0, 0, dp(88)); // keep clear of bottom dock when scrolled

        col.addView(buildPermissionsCard());
        col.addView(verticalGap(16));
        col.addView(buildAdbCard());
        col.addView(verticalGap(16));
        col.addView(buildLiveStatusCard());

        return col;
    }

    private View buildPermissionsCard() {
        LinearLayout card = cardContainer();

        LinearLayout topRow = new LinearLayout(this);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);
        topRow.addView(label("权限状态与一键激活", 18, COLOR_TEXT, true),
                new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        Button refreshBtn = secondaryButton("刷新状态", v -> {
            refreshPermissionStatus();
            refreshLiveStatus();
            loadAppList();
        });
        topRow.addView(refreshBtn);
        card.addView(topRow);

        card.addView(verticalGap(12));

        permOverlayBadge = addPermissionRow(card, "1. 悬浮窗权限", "允许在原车底栏音乐位上方绘制控件");
        permNotifBadge = addPermissionRow(card, "2. 通知使用权", "监听全系统音乐播放会话与封面兜底");
        permAccessBadge = addPermissionRow(card, "3. 无障碍服务", "识别底栏音乐卡片状态，避免遮挡弹窗与全屏应用");
        permSecureBadge = addPermissionRow(card, "4. 防掉权守护", "允许自动恢复被其他行车记录仪挤掉的无障碍服务");

        card.addView(verticalGap(14));

        activateButton = primaryButton("一键授权激活（车机内免电脑）", v -> runOneClickActivation());
        card.addView(activateButton, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(50)));

        activationFeedback = label("", 14, COLOR_SUBTEXT, false);
        activationFeedback.setPadding(dp(12), dp(10), dp(12), dp(10));
        activationFeedback.setVisibility(View.GONE);
        LinearLayout.LayoutParams fbLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        fbLp.topMargin = dp(10);
        card.addView(activationFeedback, fbLp);

        return card;
    }

    private TextView addPermissionRow(LinearLayout parent, String title, String desc) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(cardBg(COLOR_CARD_INNER, 10, 0xFF1B2738));
        row.setPadding(dp(14), dp(10), dp(14), dp(10));

        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);
        left.addView(label(title, 15, COLOR_TEXT, true));
        TextView d = label(desc, 12, COLOR_SUBTEXT, false);
        d.setPadding(0, dp(2), 0, 0);
        left.addView(d);
        row.addView(left, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView badge = pillText("未授权", 13, COLOR_AMBER, COLOR_AMBER_BG);
        row.addView(badge);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(8);
        parent.addView(row, lp);
        return badge;
    }

    private View buildAdbCard() {
        LinearLayout card = cardContainer();

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout titleBox = new LinearLayout(this);
        titleBox.setOrientation(LinearLayout.VERTICAL);
        titleBox.addView(label("手动 ADB 授权命令（4 条）", 17, COLOR_TEXT, true));
        TextView hint = label("若车机内一键激活失败，请通过电脑或甲壳虫 ADB 执行", 12, COLOR_SUBTEXT, false);
        hint.setPadding(0, dp(2), 0, 0);
        titleBox.addView(hint);
        header.addView(titleBox, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        Button copyBtn = secondaryButton("复制全部", v -> copyAdbCommands());
        LinearLayout.LayoutParams copyLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(38));
        copyLp.rightMargin = dp(8);
        header.addView(copyBtn, copyLp);

        adbToggleText = label("展开 ▾", 14, COLOR_ACCENT, true);
        adbToggleText.setPadding(dp(10), dp(8), dp(6), dp(8));
        adbToggleText.setOnClickListener(v -> {
            adbUserToggled = true;
            setAdbExpanded(!adbExpanded);
        });
        header.addView(adbToggleText);
        card.addView(header);

        adbBody = new LinearLayout(this);
        adbBody.setOrientation(LinearLayout.VERTICAL);
        adbBody.setPadding(0, dp(12), 0, 0);

        TextView shellTip = label(
                "提示：在电脑终端直接逐条粘贴运行；如果在手机「甲壳虫 ADB」的 Shell 窗口里运行，去掉每条开头的 adb shell 即可。",
                12, COLOR_SUBTEXT, false);
        shellTip.setPadding(0, 0, 0, dp(10));
        adbBody.addView(shellTip);

        String[] titles = {
                "① 悬浮窗权限",
                "② 通知监听权限",
                "③ 防掉权权限（WRITE_SECURE_SETTINGS）",
                "④ 追加启用无障碍服务（保留已有服务不覆盖）"
        };
        String[] cmds = PermissionHelper.getAdbCommands();
        for (int i = 0; i < cmds.length; i++) {
            TextView t = label(titles[i], 13, COLOR_ACCENT, true);
            t.setPadding(0, i == 0 ? 0 : dp(8), 0, dp(4));
            adbBody.addView(t);

            TextView code = new TextView(this);
            code.setText(cmds[i]);
            code.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            code.setTextColor(0xFFE2E8F0);
            code.setTypeface(Typeface.MONOSPACE);
            code.setTextIsSelectable(true);
            code.setBackground(cardBg(COLOR_CARD_INNER, 8, 0xFF1E293B));
            code.setPadding(dp(12), dp(8), dp(12), dp(8));
            adbBody.addView(code, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        }

        card.addView(adbBody);
        return card;
    }

    private View buildLiveStatusCard() {
        LinearLayout card = cardContainer();
        card.addView(label("当前接管状态", 17, COLOR_TEXT, true));
        card.addView(verticalGap(10));

        LinearLayout inner = new LinearLayout(this);
        inner.setOrientation(LinearLayout.VERTICAL);
        inner.setBackground(cardBg(COLOR_CARD_INNER, 10, 0xFF1B2738));
        inner.setPadding(dp(14), dp(12), dp(14), dp(12));

        liveStatusTitle = label("等待第三方音乐播放…", 16, COLOR_TEXT, true);
        liveStatusSub = label("播放 Apple Music、网易云、汽水音乐、Spotify 等即可在左下角底栏显示", 13, COLOR_SUBTEXT, false);
        liveStatusSub.setPadding(0, dp(4), 0, 0);
        inner.addView(liveStatusTitle);
        inner.addView(liveStatusSub);

        card.addView(inner);
        return card;
    }

    private LinearLayout buildRightColumn() {
        LinearLayout card = cardContainer();
        card.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.MATCH_PARENT));

        LinearLayout topRow = new LinearLayout(this);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout titleBox = new LinearLayout(this);
        titleBox.setOrientation(LinearLayout.VERTICAL);
        titleBox.addView(label("托管音乐应用过滤", 18, COLOR_TEXT, true));
        appCountText = label("自动放行音乐软件，过滤视频/导航/原厂音源", 13, COLOR_SUBTEXT, false);
        appCountText.setPadding(0, dp(3), 0, 0);
        titleBox.addView(appCountText);
        topRow.addView(titleBox, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        Button resetBtn = secondaryButton("恢复默认", v -> {
            AppFilter.resetOverrides(this);
            Toast.makeText(this, "已恢复默认音乐过滤规则", Toast.LENGTH_SHORT).show();
            loadAppList();
        });
        topRow.addView(resetBtn);
        card.addView(topRow);

        card.addView(verticalGap(10));

        TextView note = label(
                "原厂媒体中心（内置QQ/酷我/喜马拉雅/USB/FM）和蓝牙默认交由原车底栏处理，避免方向盘切歌重复触发。",
                12, COLOR_MUTED, false);
        card.addView(note);

        card.addView(verticalGap(10));

        ScrollView listScroll = new ScrollView(this);
        listScroll.setVerticalScrollBarEnabled(true);
        appListContainer = new LinearLayout(this);
        appListContainer.setOrientation(LinearLayout.VERTICAL);
        appListContainer.setPadding(0, 0, 0, dp(72));
        listScroll.addView(appListContainer);

        card.addView(listScroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        return card;
    }

    private void runOneClickActivation() {
        if (activating) {
            return;
        }
        activating = true;
        activateButton.setEnabled(false);
        activateButton.setText("正在尝试一键授权激活…");
        showFeedback("正在调用车机系统权限配置悬浮窗、通知监听与无障碍服务…", COLOR_ACCENT, COLOR_ACCENT_DARK);

        bgExecutor.execute(() -> {
            PermissionHelper.ActivationResult result = PermissionHelper.activateViaRoot(this);
            handler.post(() -> {
                activating = false;
                activateButton.setEnabled(true);
                activateButton.setText("一键授权激活（车机内免电脑）");
                applyStatusToUi(result.status);
                if (result.success) {
                    showingFailureFeedback = false;
                    showFeedback(result.message, COLOR_GREEN, COLOR_GREEN_BG);
                    if (!adbUserToggled) {
                        setAdbExpanded(false);
                    }
                } else {
                    showingFailureFeedback = true;
                    showFeedback(result.message, COLOR_AMBER, COLOR_AMBER_BG);
                    setAdbExpanded(true);
                }
                refreshLiveStatus();
            });
        });
    }

    private void refreshPermissionStatus() {
        applyStatusToUi(PermissionHelper.check(this));
    }

    private void applyStatusToUi(PermissionHelper.Status status) {
        updateBadge(permOverlayBadge, status.overlay, "已授权", "未授权");
        updateBadge(permNotifBadge, status.notificationListener, "已授权", "未授权");
        updateBadge(permAccessBadge, status.accessibility, "已启用", "未启用");
        updateBadge(permSecureBadge, status.writeSecureSettings, "已授权", "未授权");

        boolean enabled = AppFilter.isOverlayEnabled(this);
        if (!enabled) {
            setBadgeStyle(headerStatusBadge, "已暂停", COLOR_SUBTEXT, 0xFF1E293B);
        } else if (status.allGranted()) {
            setBadgeStyle(headerStatusBadge, "运行中", COLOR_GREEN, COLOR_GREEN_BG);
        } else if (status.allCoreGranted()) {
            setBadgeStyle(headerStatusBadge, "运行中（缺防掉权）", COLOR_AMBER, COLOR_AMBER_BG);
        } else {
            setBadgeStyle(headerStatusBadge, "待授权", COLOR_AMBER, COLOR_AMBER_BG);
        }

        if (status.allGranted() && showingFailureFeedback) {
            showingFailureFeedback = false;
            activationFeedback.setVisibility(View.GONE);
        }

        if (!adbUserToggled) {
            setAdbExpanded(!status.allGranted());
        }
    }

    private void refreshLiveStatus() {
        DockOverlayService.StatusSnapshot s = DockOverlayService.getLatestStatus();
        if (!AppFilter.isOverlayEnabled(this)) {
            liveStatusTitle.setText("总开关已关闭");
            liveStatusSub.setText("底栏浮层与方向盘转发已暂停，原车底栏正常显示");
            return;
        }
        if (!s.serviceConnected) {
            liveStatusTitle.setText("无障碍服务尚未连接");
            liveStatusSub.setText("请先点击上方「一键授权激活」，或执行 4 条 ADB 授权命令");
            return;
        }
        if (!TextUtils.isEmpty(s.packageName) && !TextUtils.isEmpty(s.title)) {
            String state = s.playing ? "正在播放" : "已暂停（保留底栏控制）";
            liveStatusTitle.setText(s.appName + " · " + state);
            String track = TextUtils.isEmpty(s.artist) ? s.title : (s.title + " — " + s.artist);
            liveStatusSub.setText(track + (s.overlayShown ? "  [底栏已接管]" : "  [当前未显示原车底栏]"));
        } else {
            liveStatusTitle.setText("服务运行正常，等待第三方音乐播放");
            liveStatusSub.setText("当前由原车媒体中心显示；打开任意已启用的第三方音乐软件播放即自动接管");
        }
    }

    private void loadAppList() {
        bgExecutor.execute(() -> {
            PackageManager pm = getPackageManager();
            List<ApplicationInfo> installed = pm.getInstalledApplications(0);
            Set<String> seen = AppFilter.getSeenPackages(this);
            List<AppEntry> entries = new ArrayList<>();
            int enabledCount = 0;

            for (ApplicationInfo info : installed) {
                String pkg = info.packageName;
                if (AppFilter.isStockOrSystemMedia(pkg)) {
                    continue;
                }
                boolean isUserApp = (info.flags & ApplicationInfo.FLAG_SYSTEM) == 0;
                boolean hasLauncher = pm.getLaunchIntentForPackage(pkg) != null;
                boolean isSeen = seen.contains(pkg);
                boolean isKnownMusic = AppFilter.isKnownMusicPackage(pkg);
                if (!isUserApp && !isSeen && !isKnownMusic) {
                    continue;
                }
                if (!hasLauncher && !isSeen && !isKnownMusic) {
                    continue;
                }
                String label = AppFilter.getAppLabel(this, pkg);
                Drawable icon;
                try {
                    icon = pm.getApplicationIcon(info);
                } catch (Exception e) {
                    icon = getDrawable(R.drawable.ic_launcher);
                }
                boolean allowed = AppFilter.isAllowed(this, pkg, null);
                boolean defaultMusic = AppFilter.isAllowedByDefault(this, pkg, null);
                if (allowed) {
                    enabledCount++;
                }
                entries.add(new AppEntry(pkg, label, icon, allowed, isSeen, defaultMusic));
            }

            Collections.sort(entries, (a, b) -> {
                int scoreA = sortRank(a);
                int scoreB = sortRank(b);
                if (scoreA != scoreB) {
                    return Integer.compare(scoreA, scoreB);
                }
                return a.label.compareToIgnoreCase(b.label);
            });

            final int finalEnabledCount = enabledCount;
            handler.post(() -> renderAppList(entries, finalEnabledCount));
        });
    }

    private static int sortRank(AppEntry e) {
        if (e.allowed && e.seenSession) return 0;
        if (e.allowed) return 1;
        if (e.seenSession) return 2;
        if (e.defaultMusic) return 3;
        return 4;
    }

    private void renderAppList(List<AppEntry> entries, int enabledCount) {
        appCountText.setText("已托管 " + enabledCount + " 个应用 · 共检测到 " + entries.size() + " 个第三方应用");
        appListContainer.removeAllViews();

        if (entries.isEmpty()) {
            TextView empty = label("暂未检测到第三方应用，安装音乐软件后会自动出现在此处。", 14, COLOR_SUBTEXT, false);
            empty.setPadding(dp(8), dp(20), dp(8), dp(20));
            appListContainer.addView(empty);
            return;
        }

        for (AppEntry entry : entries) {
            appListContainer.addView(buildAppRow(entry));
        }
    }

    private View buildAppRow(AppEntry entry) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(cardBg(COLOR_CARD_INNER, 10, 0xFF1B2738));
        row.setPadding(dp(14), dp(10), dp(14), dp(10));

        ImageView icon = new ImageView(this);
        icon.setImageDrawable(entry.icon);
        LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(dp(38), dp(38));
        iconLp.rightMargin = dp(12);
        row.addView(icon, iconLp);

        LinearLayout middle = new LinearLayout(this);
        middle.setOrientation(LinearLayout.VERTICAL);

        LinearLayout nameLine = new LinearLayout(this);
        nameLine.setOrientation(LinearLayout.HORIZONTAL);
        nameLine.setGravity(Gravity.CENTER_VERTICAL);

        TextView name = label(entry.label, 15, COLOR_TEXT, true);
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.END);
        nameLine.addView(name);

        if (entry.seenSession) {
            TextView tag = pillText("检测到播放", 11, COLOR_ACCENT, COLOR_ACCENT_DARK);
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            tlp.leftMargin = dp(8);
            nameLine.addView(tag, tlp);
        } else if (entry.defaultMusic) {
            TextView tag = pillText("音乐软件", 11, COLOR_GREEN, COLOR_GREEN_BG);
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            tlp.leftMargin = dp(8);
            nameLine.addView(tag, tlp);
        } else if (!entry.allowed) {
            TextView tag = pillText("已过滤", 11, COLOR_MUTED, 0xFF1E293B);
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            tlp.leftMargin = dp(8);
            nameLine.addView(tag, tlp);
        }

        middle.addView(nameLine);
        TextView pkgText = label(entry.pkg, 12, COLOR_MUTED, false);
        pkgText.setSingleLine(true);
        pkgText.setEllipsize(TextUtils.TruncateAt.END);
        pkgText.setPadding(0, dp(2), 0, 0);
        middle.addView(pkgText);

        LinearLayout.LayoutParams midLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        midLp.rightMargin = dp(12);
        row.addView(middle, midLp);

        Switch toggle = new Switch(this);
        toggle.setChecked(entry.allowed);
        toggle.setOnCheckedChangeListener((btn, checked) -> {
            AppFilter.setPackageAllowed(this, entry.pkg, checked);
            handler.postDelayed(this::loadAppList, 180);
        });
        row.addView(toggle);

        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rowLp.bottomMargin = dp(8);
        row.setLayoutParams(rowLp);
        return row;
    }

    private void copyAdbCommands() {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("MusicDock ADB Commands", PermissionHelper.getAdbCommandsBlock()));
            Toast.makeText(this, "已复制全部 4 条 ADB 授权命令", Toast.LENGTH_SHORT).show();
        }
    }

    private void setAdbExpanded(boolean expanded) {
        adbExpanded = expanded;
        if (adbBody != null) {
            adbBody.setVisibility(expanded ? View.VISIBLE : View.GONE);
        }
        if (adbToggleText != null) {
            adbToggleText.setText(expanded ? "收起 ▴" : "展开 ▾");
        }
    }

    private void showFeedback(String msg, int textColor, int bgColor) {
        activationFeedback.setText(msg);
        activationFeedback.setTextColor(textColor);
        activationFeedback.setBackground(cardBg(bgColor, 10, textColor & 0x55FFFFFF));
        activationFeedback.setVisibility(View.VISIBLE);
    }

    private void updateBadge(TextView badge, boolean ok, String okText, String badText) {
        setBadgeStyle(badge, ok ? okText : badText, ok ? COLOR_GREEN : COLOR_AMBER, ok ? COLOR_GREEN_BG : COLOR_AMBER_BG);
    }

    private void setBadgeStyle(TextView badge, String text, int textColor, int bgColor) {
        badge.setText(text);
        badge.setTextColor(textColor);
        badge.setBackground(cardBg(bgColor, 999, 0));
    }

    private LinearLayout cardContainer() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(cardBg(COLOR_CARD, 16, COLOR_BORDER));
        card.setPadding(dp(20), dp(18), dp(20), dp(18));
        return card;
    }

    private TextView label(String text, float sp, int color, boolean bold) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        tv.setTextColor(color);
        if (bold) {
            tv.setTypeface(Typeface.DEFAULT_BOLD);
        }
        return tv;
    }

    private TextView pillText(String text, float sp, int textColor, int bgColor) {
        TextView tv = label(text, sp, textColor, true);
        tv.setPadding(dp(10), dp(4), dp(10), dp(4));
        tv.setBackground(cardBg(bgColor, 999, 0));
        return tv;
    }

    private Button primaryButton(String text, View.OnClickListener listener) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        b.setTextColor(0xFF06131F);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setBackground(cardBg(COLOR_ACCENT, 12, 0));
        b.setOnClickListener(listener);
        return b;
    }

    private Button secondaryButton(String text, View.OnClickListener listener) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        b.setTextColor(COLOR_TEXT);
        b.setBackground(cardBg(0xFF1E293B, 10, COLOR_BORDER));
        b.setPadding(dp(14), 0, dp(14), 0);
        b.setMinimumHeight(dp(38));
        b.setMinHeight(dp(38));
        b.setOnClickListener(listener);
        return b;
    }

    private View verticalGap(int heightDp) {
        View v = new View(this);
        v.setLayoutParams(new LinearLayout.LayoutParams(1, dp(heightDp)));
        return v;
    }

    private Drawable cardBg(int fillColor, int radiusDp, int strokeColor) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fillColor);
        d.setCornerRadius(dp(radiusDp));
        if (strokeColor != 0) {
            d.setStroke(dp(1), strokeColor);
        }
        return d;
    }

    private int dp(float v) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }
}

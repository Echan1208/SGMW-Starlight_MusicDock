package com.sgmwstarlight.musicdock;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.RenderEffect;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.StateListDrawable;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Setup and status screen, laid out for the 1920x1080 / 160 dpi head unit (dp == px).
 *
 * Until the app is activated it shows an activation guide with one big one-click button and, if that
 * can't work on this unit, one copyable command. Once activated it shows what the dock is playing, a
 * one-line permission summary and the list of apps it manages.
 */
public class MainActivity extends Activity {
    // Palette: close to the head unit's own dark UI, one teal accent.
    private static final int C_BG = 0xFF0A0F16;
    private static final int C_CARD = 0xFF131A24;
    private static final int C_ROW = 0xFF1A2230;
    private static final int C_ROW_PRESSED = 0xFF232E3F;
    private static final int C_LINE = 0xFF222C3A;
    private static final int C_ACCENT = 0xFF2DD4BF;
    private static final int C_ACCENT_DIM = 0x262DD4BF;
    private static final int C_ON_ACCENT = 0xFF04201C;
    private static final int C_GREEN = 0xFF34D399;
    private static final int C_GREEN_DIM = 0x2634D399;
    private static final int C_AMBER = 0xFFFBBF24;
    private static final int C_AMBER_DIM = 0x26FBBF24;
    private static final int C_TEXT = 0xFFF3F6FA;
    private static final int C_SUB = 0xFFA3AEBE;
    private static final int C_MUTED = 0xFF6B7789;

    private static final long TICK_MS = 500;
    private static final long SETUP_POLL_MS = 1500;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService bg = Executors.newSingleThreadExecutor();

    private PermissionHelper.Status status;
    private Boolean shownActivated;

    // Header
    private TextView headerChip;
    private Switch masterSwitch;

    // Columns
    private LinearLayout leftColumn;
    private LinearLayout appListContainer;
    private TextView appListSubtitle;
    private boolean showFiltered;

    // Setup view
    private TextView[] checkIcons;
    private TextView activateButton;
    private LinearLayout failureBox;
    private TextView failureTitle;
    private TextView failureText;
    private LinearLayout manualBox;
    private TextView manualToggle;
    private TextView manualCommand;
    private TextView tabComputer;
    private TextView tabPhone;
    private TextView manualHint;
    private boolean manualForPhone;
    private boolean activating;
    /** Activation starts by itself the first time the app is opened; after a failure it is up to the user. */
    private static boolean autoTried;

    // Dashboard view
    private ImageView npBackdrop;
    private ImageView npCover;
    private ImageView npAppIcon;
    private TextView npAppName;
    private TextView npChip;
    private TextView npTitle;
    private TextView npArtist;
    private ProgressBar npProgress;
    private TextView npTime;
    private ImageView npPlayPause;
    private LinearLayout npContent;
    private LinearLayout npEmpty;
    private TextView npEmptyTitle;
    private TextView npEmptyText;
    private TextView permSummary;
    private LinearLayout permDetails;
    private TextView[] permDetailBadges;

    private MediaSessionManager sessionManager;
    private MediaController controller;
    private String artKey;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (Boolean.TRUE.equals(shownActivated)) {
                updateNowPlaying();
                handler.postDelayed(this, TICK_MS);
            }
        }
    };

    private final Runnable setupPoll = new Runnable() {
        @Override
        public void run() {
            if (Boolean.FALSE.equals(shownActivated) && !activating) {
                refreshStatus();
            }
            handler.postDelayed(this, SETUP_POLL_MS);
        }
    };

    private final BroadcastReceiver statusReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            updateNowPlaying();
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

    // ---- lifecycle -----------------------------------------------------------------------------

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(C_BG);
        getWindow().setNavigationBarColor(C_BG);
        sessionManager = getSystemService(MediaSessionManager.class);
        setContentView(buildRoot());
        bg.execute(LocalAdb::stopListening); // in case the app was killed during an activation
    }

    @Override
    protected void onResume() {
        super.onResume();
        registerReceiver(statusReceiver, new IntentFilter(DockOverlayService.ACTION_STATUS_CHANGED));
        refreshStatus();
        loadAppList();
        if (Boolean.FALSE.equals(shownActivated) && !autoTried && AppFilter.isOverlayEnabled(this)) {
            autoTried = true;
            runActivation();
        }
        handler.removeCallbacks(setupPoll);
        handler.postDelayed(setupPoll, SETUP_POLL_MS);
    }

    @Override
    protected void onPause() {
        try {
            unregisterReceiver(statusReceiver);
        } catch (IllegalArgumentException ignored) {
        }
        handler.removeCallbacks(tick);
        handler.removeCallbacks(setupPoll);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        bg.shutdownNow();
        super.onDestroy();
    }

    // ---- skeleton ------------------------------------------------------------------------------

    private View buildRoot() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(C_BG);
        root.setPadding(dp(32), dp(22), dp(32), dp(20));

        root.addView(buildHeader(), matchWrap());

        LinearLayout columns = new LinearLayout(this);
        columns.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams colLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        colLp.topMargin = dp(20);
        root.addView(columns, colLp);

        ScrollView leftScroll = new ScrollView(this);
        leftScroll.setVerticalScrollBarEnabled(false);
        leftScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        leftColumn = new LinearLayout(this);
        leftColumn.setOrientation(LinearLayout.VERTICAL);
        leftColumn.setPadding(0, 0, 0, dp(90)); // stays clear of the dock when scrolled to the end
        leftScroll.addView(leftColumn);
        LinearLayout.LayoutParams leftLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.15f);
        leftLp.rightMargin = dp(20);
        columns.addView(leftScroll, leftLp);

        columns.addView(buildAppListCard(), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
        return root;
    }

    private View buildHeader() {
        LinearLayout bar = hbox();
        bar.setGravity(Gravity.CENTER_VERTICAL);

        ImageView icon = new ImageView(this);
        icon.setImageResource(R.drawable.ic_launcher);
        LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(dp(52), dp(52));
        iconLp.rightMargin = dp(16);
        bar.addView(icon, iconLp);

        LinearLayout titles = vbox();
        titles.addView(text("音乐底栏控件", 24, C_TEXT, true));
        bar.addView(titles, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        headerChip = chip("检测中", C_AMBER, C_AMBER_DIM, 15);
        LinearLayout.LayoutParams chipLp = wrap();
        chipLp.rightMargin = dp(24);
        bar.addView(headerChip, chipLp);

        bar.addView(text("底栏控件", 17, C_TEXT, true), withRightMargin(wrap(), 12));
        masterSwitch = carSwitch();
        masterSwitch.setChecked(AppFilter.isOverlayEnabled(this));
        masterSwitch.setOnCheckedChangeListener((b, checked) -> {
            AppFilter.setOverlayEnabled(this, checked);
            refreshStatus();
        });
        bar.addView(masterSwitch);
        return bar;
    }

    // ---- state ---------------------------------------------------------------------------------

    private void refreshStatus() {
        PermissionHelper.Status s = PermissionHelper.check(this);
        if (!s.accessibility && s.writeSecureSettings && AppFilter.isOverlayEnabled(this)) {
            PermissionHelper.ensureAccessibility(this);
            s = PermissionHelper.check(this);
        }
        status = s;
        boolean activated = s.allCoreGranted();
        if (!Objects.equals(shownActivated, activated)) {
            boolean firstShow = shownActivated == null;
            shownActivated = activated;
            leftColumn.removeAllViews();
            if (activated) {
                buildDashboard(leftColumn);
                handler.removeCallbacks(tick);
                handler.post(tick);
                if (!firstShow) {
                    Toast.makeText(this, "激活成功，播放音乐试试吧", Toast.LENGTH_LONG).show();
                }
            } else {
                buildSetup(leftColumn);
                handler.removeCallbacks(tick);
            }
        }
        applyStatus(s);
        updateNowPlaying();
    }

    private void applyStatus(PermissionHelper.Status s) {
        boolean enabled = AppFilter.isOverlayEnabled(this);
        if (!s.allCoreGranted()) {
            setChip(headerChip, "未激活", C_AMBER, C_AMBER_DIM);
        } else if (!enabled) {
            setChip(headerChip, "已暂停", C_SUB, 0x22A3AEBE);
        } else {
            setChip(headerChip, "● 运行中", C_GREEN, C_GREEN_DIM);
        }

        boolean[] granted = {s.overlay, s.notificationListener, s.accessibility, s.writeSecureSettings};
        if (checkIcons != null) {
            for (int i = 0; i < checkIcons.length; i++) {
                setCheck(checkIcons[i], granted[i]);
            }
        }
        if (permDetailBadges != null) {
            for (int i = 0; i < permDetailBadges.length; i++) {
                setCheck(permDetailBadges[i], granted[i]);
            }
        }
        if (permSummary != null) {
            if (s.allGranted()) {
                permSummary.setText("权限 4/4 正常");
                permSummary.setTextColor(C_GREEN);
            } else {
                permSummary.setText("权限 " + s.grantedCount() + "/4 · 缺少防掉权守护");
                permSummary.setTextColor(C_AMBER);
            }
        }
    }

    // ---- setup (not yet activated) -------------------------------------------------------------

    private void buildSetup(LinearLayout col) {
        LinearLayout card = card();

        card.addView(text("首次使用，需要激活一次", 22, C_TEXT, true));
        TextView intro = text("App 会自动激活，几秒钟完成，不需要电脑。激活后一直有效，车机重启也不用重新操作。",
                16, C_SUB, false);
        intro.setPadding(0, dp(8), 0, dp(18));
        intro.setLineSpacing(dp(4), 1f);
        card.addView(intro);

        String[][] items = {
                {"悬浮窗", "在底栏音乐位上显示歌曲信息"},
                {"读取播放信息", "知道哪个音乐软件正在播放什么"},
                {"底栏识别", "只在底栏可见时显示，不挡弹窗"},
                {"防掉权守护", "被行车记录仪等软件挤掉时自动恢复"},
        };
        checkIcons = new TextView[items.length];
        LinearLayout grid = vbox();
        for (int r = 0; r < 2; r++) {
            LinearLayout line = hbox();
            for (int c = 0; c < 2; c++) {
                int i = r * 2 + c;
                LinearLayout cell = hbox();
                cell.setGravity(Gravity.CENTER_VERTICAL);
                cell.setBackground(round(C_ROW, 14));
                cell.setPadding(dp(16), dp(14), dp(16), dp(14));
                checkIcons[i] = checkMark();
                cell.addView(checkIcons[i], withRightMargin(new LinearLayout.LayoutParams(dp(30), dp(30)), 14));
                LinearLayout t = vbox();
                t.addView(text(items[i][0], 17, C_TEXT, true));
                TextView d = text(items[i][1], 14, C_SUB, false);
                d.setPadding(0, dp(2), 0, 0);
                t.addView(d);
                cell.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                LinearLayout.LayoutParams cellLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
                if (c == 0) {
                    cellLp.rightMargin = dp(12);
                }
                line.addView(cell, cellLp);
            }
            LinearLayout.LayoutParams lineLp = matchWrap();
            lineLp.bottomMargin = dp(12);
            grid.addView(line, lineLp);
        }
        card.addView(grid);

        activateButton = button("一键激活", true);
        activateButton.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        activateButton.setOnClickListener(v -> runActivation());
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(64));
        btnLp.topMargin = dp(8);
        card.addView(activateButton, btnLp);

        failureBox = vbox();
        failureBox.setBackground(round(C_AMBER_DIM, 14));
        failureBox.setPadding(dp(18), dp(14), dp(18), dp(16));
        failureBox.setVisibility(View.GONE);
        failureTitle = text("", 17, C_AMBER, true);
        failureText = text("", 15, C_TEXT, false);
        failureText.setPadding(0, dp(6), 0, 0);
        failureText.setLineSpacing(dp(4), 1f);
        failureBox.addView(failureTitle);
        failureBox.addView(failureText);
        LinearLayout.LayoutParams fLp = matchWrap();
        fLp.topMargin = dp(14);
        card.addView(failureBox, fLp);

        col.addView(card, matchWrap());
        col.addView(buildManualCard(), topMargin(matchWrap(), 16));
    }

    private View buildManualCard() {
        LinearLayout card = card();

        LinearLayout head = hbox();
        head.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout t = vbox();
        t.addView(text("一键激活不成功？用电脑或手机激活", 18, C_TEXT, true));
        TextView d = text("只需执行一条命令，执行完回到这里会自动变绿", 14, C_SUB, false);
        d.setPadding(0, dp(3), 0, 0);
        t.addView(d);
        head.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        manualToggle = text("展开", 16, C_ACCENT, true);
        manualToggle.setPadding(dp(16), dp(10), dp(4), dp(10));
        manualToggle.setOnClickListener(v -> setManualExpanded(manualBox.getVisibility() != View.VISIBLE));
        head.addView(manualToggle);
        card.addView(head);
        head.setOnClickListener(v -> setManualExpanded(manualBox.getVisibility() != View.VISIBLE));

        manualBox = vbox();
        manualBox.setVisibility(View.GONE);
        manualBox.setPadding(0, dp(16), 0, 0);

        LinearLayout tabs = hbox();
        tabs.setBackground(round(C_ROW, 12));
        tabs.setPadding(dp(4), dp(4), dp(4), dp(4));
        tabComputer = segment("电脑（Windows / Mac）");
        tabPhone = segment("手机（甲壳虫 ADB 等）");
        tabComputer.setOnClickListener(v -> setManualTarget(false));
        tabPhone.setOnClickListener(v -> setManualTarget(true));
        tabs.addView(tabComputer, new LinearLayout.LayoutParams(0, dp(44), 1f));
        tabs.addView(tabPhone, new LinearLayout.LayoutParams(0, dp(44), 1f));
        manualBox.addView(tabs, matchWrap());

        manualHint = text("", 15, C_SUB, false);
        manualHint.setLineSpacing(dp(4), 1f);
        manualHint.setPadding(0, dp(14), 0, dp(10));
        manualBox.addView(manualHint);

        LinearLayout cmdRow = hbox();
        cmdRow.setGravity(Gravity.CENTER_VERTICAL);
        cmdRow.setBackground(round(0xFF0B1119, 12));
        cmdRow.setPadding(dp(16), dp(12), dp(12), dp(12));
        manualCommand = text("", 14, 0xFFE2E8F0, false);
        manualCommand.setTypeface(Typeface.MONOSPACE);
        manualCommand.setTextIsSelectable(true);
        manualCommand.setLineSpacing(dp(3), 1f);
        cmdRow.addView(manualCommand, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView copy = button("复制", false);
        copy.setOnClickListener(v -> copyManualCommand());
        LinearLayout.LayoutParams copyLp = new LinearLayout.LayoutParams(dp(96), dp(48));
        copyLp.leftMargin = dp(12);
        cmdRow.addView(copy, copyLp);
        manualBox.addView(cmdRow, matchWrap());

        card.addView(manualBox, matchWrap());
        setManualTarget(false);
        return card;
    }

    private void setManualExpanded(boolean expanded) {
        manualBox.setVisibility(expanded ? View.VISIBLE : View.GONE);
        manualToggle.setText(expanded ? "收起" : "展开");
    }

    private void setManualTarget(boolean phone) {
        manualForPhone = phone;
        styleSegment(tabComputer, !phone);
        styleSegment(tabPhone, phone);
        String ip = PermissionHelper.wifiIp();
        String port = PermissionHelper.adbPort();
        String addr = !TextUtils.isEmpty(ip) && !TextUtils.isEmpty(port) ? ip + ":" + port : "";
        if (phone) {
            manualHint.setText("在手机 ADB 软件里连接车机"
                    + (addr.isEmpty() ? "" : "（地址填 " + addr + "）")
                    + "，打开「终端 / Shell」窗口，粘贴下面这一整行后回车。");
            manualCommand.setText(PermissionHelper.phoneShellCommand());
        } else {
            manualHint.setText("电脑连上车机后"
                    + (addr.isEmpty() ? "" : "（无线连接：adb connect " + addr + "）")
                    + "，在命令行窗口粘贴下面这一整行后回车。Windows 的 cmd、PowerShell 和 Mac 终端都能直接用。");
            manualCommand.setText(PermissionHelper.computerCommand());
        }
    }

    private void copyManualCommand() {
        ClipboardManager cm = getSystemService(ClipboardManager.class);
        if (cm != null) {
            String cmd = manualForPhone ? PermissionHelper.phoneShellCommand() : PermissionHelper.computerCommand();
            cm.setPrimaryClip(ClipData.newPlainText("MusicDock", cmd));
            Toast.makeText(this, "已复制激活命令", Toast.LENGTH_SHORT).show();
        }
    }

    private void runActivation() {
        if (activating) {
            return;
        }
        activating = true;
        activateButton.setEnabled(false);
        activateButton.setText("正在激活…");
        failureBox.setVisibility(View.GONE);

        bg.execute(() -> {
            PermissionHelper.ActivationResult r = PermissionHelper.activate(this);
            handler.post(() -> {
                activating = false;
                if (isFinishing() || isDestroyed()) {
                    return;
                }
                if (activateButton != null) {
                    activateButton.setEnabled(true);
                    activateButton.setText("一键激活");
                }
                if (!r.success && !r.status.allCoreGranted()) {
                    showFailure(r);
                }
                refreshStatus();
            });
        });
    }

    private void showFailure(PermissionHelper.ActivationResult r) {
        switch (r.failure) {
            case ADB_OFF:
                failureTitle.setText("没能连上车机的调试服务");
                failureText.setText("激活要借助车机自带的调试服务，它没有打开，系统也没让 App 自动打开。"
                        + "可以再点一次「一键激活」；还不行的话，请先打开车机的无线调试（ADB）再试，或用电脑、手机执行下方的一条命令。");
                break;
            case ADB_NEEDS_AUTH:
                failureTitle.setText("车机的调试服务要求先授权");
                failureText.setText("请用电脑或手机 ADB 执行下方的一条命令完成激活。");
                break;
            default:
                failureTitle.setText("激活没有全部完成");
                failureText.setText("已通过" + (r.via != null ? r.via : "调试服务") + "执行授权，但还有权限没生效。"
                        + "可以再点一次「一键激活」，或执行下方命令。"
                        + (TextUtils.isEmpty(r.detail) ? "" : "\n系统返回：" + r.detail));
                break;
        }
        failureBox.setVisibility(View.VISIBLE);
        setManualExpanded(true);
    }

    // ---- dashboard (activated) -----------------------------------------------------------------

    private void buildDashboard(LinearLayout col) {
        checkIcons = null;
        col.addView(buildNowPlayingCard(), matchWrap());
        col.addView(buildPermissionCard(), topMargin(matchWrap(), 16));
        col.addView(buildTipsCard(), topMargin(matchWrap(), 16));
    }

    private View buildTipsCard() {
        LinearLayout card = card();
        card.setPadding(dp(24), dp(20), dp(24), dp(20));
        card.addView(text("使用说明", 18, C_TEXT, true));
        String[][] tips = {
                {"自动切换", "哪个音乐软件最后开始播放，底栏就显示哪个；切回原车电台、蓝牙等音源时自动让回原车底栏。"},
                {"方向盘切歌", "第三方音乐在底栏显示时，方向盘上一曲 / 下一曲直接控制它。"},
                {"回到音乐软件", "点底栏上的封面或歌名，直接打开正在播放的音乐软件。"},
        };
        for (String[] tip : tips) {
            LinearLayout row = hbox();
            row.setPadding(0, dp(12), 0, 0);
            TextView dot = text("•", 16, C_ACCENT, true);
            row.addView(dot, withRightMargin(wrap(), 10));
            LinearLayout t = vbox();
            t.addView(text(tip[0], 16, C_TEXT, true));
            TextView d = text(tip[1], 14, C_SUB, false);
            d.setLineSpacing(dp(3), 1f);
            d.setPadding(0, dp(2), 0, 0);
            t.addView(d);
            row.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            card.addView(row, matchWrap());
        }
        return card;
    }

    private View buildNowPlayingCard() {
        FrameLayout frame = new FrameLayout(this);
        frame.setBackground(round(C_CARD, 20));
        frame.setClipToOutline(true);

        npBackdrop = new ImageView(this);
        npBackdrop.setScaleType(ImageView.ScaleType.CENTER_CROP);
        npBackdrop.setAlpha(0.35f);
        if (Build.VERSION.SDK_INT >= 31) {
            npBackdrop.setRenderEffect(RenderEffect.createBlurEffect(dp(60), dp(60), Shader.TileMode.CLAMP));
        }
        frame.addView(npBackdrop, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        View scrim = new View(this);
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                new int[]{0x66131A24, 0xEE131A24});
        scrim.setBackground(g);
        frame.addView(scrim, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout inner = vbox();
        inner.setPadding(dp(28), dp(24), dp(28), dp(26));
        frame.addView(inner, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout top = hbox();
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.addView(text("正在播放", 18, C_SUB, true), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        npChip = chip("", C_GREEN, C_GREEN_DIM, 14);
        top.addView(npChip);
        inner.addView(top);

        // Content: cover + text + controls
        npContent = hbox();
        npContent.setGravity(Gravity.CENTER_VERTICAL);
        npContent.setPadding(0, dp(20), 0, 0);

        FrameLayout coverFrame = new FrameLayout(this);
        npCover = new ImageView(this);
        npCover.setScaleType(ImageView.ScaleType.CENTER_CROP);
        npCover.setBackground(round(C_ROW, 16));
        npCover.setClipToOutline(true);
        coverFrame.addView(npCover, new FrameLayout.LayoutParams(dp(176), dp(176)));
        npContent.addView(coverFrame, withRightMargin(new LinearLayout.LayoutParams(dp(176), dp(176)), 28));

        LinearLayout info = vbox();
        LinearLayout appLine = hbox();
        appLine.setGravity(Gravity.CENTER_VERTICAL);
        npAppIcon = new ImageView(this);
        appLine.addView(npAppIcon, withRightMargin(new LinearLayout.LayoutParams(dp(24), dp(24)), 8));
        npAppName = text("", 15, C_SUB, false);
        appLine.addView(npAppName);
        info.addView(appLine);

        npTitle = text("", 28, C_TEXT, true);
        npTitle.setSingleLine(true);
        npTitle.setEllipsize(TextUtils.TruncateAt.END);
        npTitle.setPadding(0, dp(10), 0, 0);
        info.addView(npTitle, matchWrap());
        npArtist = text("", 18, C_SUB, false);
        npArtist.setSingleLine(true);
        npArtist.setEllipsize(TextUtils.TruncateAt.END);
        npArtist.setPadding(0, dp(4), 0, 0);
        info.addView(npArtist, matchWrap());

        npProgress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        npProgress.setMax(1000);
        npProgress.setProgressTintList(ColorStateList.valueOf(C_TEXT));
        npProgress.setProgressBackgroundTintList(ColorStateList.valueOf(0x40FFFFFF));
        LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(6));
        pLp.topMargin = dp(18);
        info.addView(npProgress, pLp);
        npTime = text("", 13, C_MUTED, false);
        npTime.setPadding(0, dp(6), 0, 0);
        info.addView(npTime);

        LinearLayout controls = hbox();
        controls.setGravity(Gravity.CENTER_VERTICAL);
        controls.setPadding(0, dp(10), 0, 0);
        ImageView prev = controlButton(R.drawable.dock_prev, 56);
        npPlayPause = controlButton(R.drawable.dock_play, 64);
        npPlayPause.setBackground(oval(0x26FFFFFF));
        ImageView next = controlButton(R.drawable.dock_next, 56);
        prev.setOnClickListener(v -> transport(0));
        npPlayPause.setOnClickListener(v -> transport(1));
        next.setOnClickListener(v -> transport(2));
        controls.addView(prev, withRightMargin(new LinearLayout.LayoutParams(dp(56), dp(56)), 20));
        controls.addView(npPlayPause, withRightMargin(new LinearLayout.LayoutParams(dp(64), dp(64)), 20));
        controls.addView(next, new LinearLayout.LayoutParams(dp(56), dp(56)));
        info.addView(controls);

        npContent.addView(info, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        inner.addView(npContent, matchWrap());

        // Empty state
        npEmpty = vbox();
        npEmpty.setGravity(Gravity.CENTER);
        npEmpty.setPadding(0, dp(36), 0, dp(36));
        TextView note = text("♪", 56, C_MUTED, false);
        note.setGravity(Gravity.CENTER);
        npEmpty.addView(note);
        npEmptyTitle = text("", 20, C_TEXT, true);
        npEmptyTitle.setGravity(Gravity.CENTER);
        npEmptyTitle.setPadding(0, dp(8), 0, 0);
        npEmpty.addView(npEmptyTitle);
        npEmptyText = text("", 15, C_SUB, false);
        npEmptyText.setGravity(Gravity.CENTER);
        npEmptyText.setPadding(dp(20), dp(6), dp(20), 0);
        npEmpty.addView(npEmptyText);
        inner.addView(npEmpty, matchWrap());

        return frame;
    }

    private View buildPermissionCard() {
        LinearLayout card = card();
        card.setPadding(dp(24), dp(18), dp(24), dp(18));

        LinearLayout head = hbox();
        head.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout t = vbox();
        t.addView(text("运行状态", 18, C_TEXT, true));
        permSummary = text("", 15, C_GREEN, false);
        permSummary.setPadding(0, dp(3), 0, 0);
        t.addView(permSummary);
        head.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView more = text("详情", 16, C_ACCENT, true);
        more.setPadding(dp(16), dp(10), dp(4), dp(10));
        head.addView(more);
        card.addView(head);

        permDetails = vbox();
        permDetails.setVisibility(View.GONE);
        permDetails.setPadding(0, dp(10), 0, 0);
        String[] names = {"悬浮窗", "读取播放信息（通知使用权）", "底栏识别（无障碍服务）", "防掉权守护"};
        permDetailBadges = new TextView[names.length];
        for (int i = 0; i < names.length; i++) {
            LinearLayout row = hbox();
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(0, dp(8), 0, dp(8));
            permDetailBadges[i] = checkMark();
            row.addView(permDetailBadges[i], withRightMargin(new LinearLayout.LayoutParams(dp(26), dp(26)), 12));
            row.addView(text(names[i], 16, C_TEXT, false));
            permDetails.addView(row);
        }
        TextView again = button("重新激活", false);
        again.setOnClickListener(v -> {
            again.setEnabled(false);
            again.setText("正在激活…");
            bg.execute(() -> {
                PermissionHelper.ActivationResult r = PermissionHelper.activate(this);
                handler.post(() -> {
                    again.setEnabled(true);
                    again.setText("重新激活");
                    Toast.makeText(this, r.success ? "权限全部正常" : "仍有权限未生效，可用电脑执行激活命令",
                            Toast.LENGTH_LONG).show();
                    refreshStatus();
                });
            });
        });
        LinearLayout.LayoutParams aLp = new LinearLayout.LayoutParams(dp(160), dp(48));
        aLp.topMargin = dp(8);
        permDetails.addView(again, aLp);
        card.addView(permDetails, matchWrap());

        View.OnClickListener toggle = v -> {
            boolean open = permDetails.getVisibility() != View.VISIBLE;
            permDetails.setVisibility(open ? View.VISIBLE : View.GONE);
            more.setText(open ? "收起" : "详情");
        };
        head.setOnClickListener(toggle);
        more.setOnClickListener(toggle);
        return card;
    }

    private void updateNowPlaying() {
        if (!Boolean.TRUE.equals(shownActivated) || npContent == null) {
            return;
        }
        DockOverlayService.StatusSnapshot s = DockOverlayService.getLatestStatus();
        boolean enabled = AppFilter.isOverlayEnabled(this);
        if (!enabled || TextUtils.isEmpty(s.packageName) || TextUtils.isEmpty(s.title)) {
            npContent.setVisibility(View.GONE);
            npEmpty.setVisibility(View.VISIBLE);
            npChip.setVisibility(View.GONE);
            npBackdrop.setImageDrawable(null);
            artKey = null;
            controller = null;
            if (!enabled) {
                npEmptyTitle.setText("底栏控件已关闭");
                npEmptyText.setText("打开右上角开关后，第三方音乐会重新显示在底栏");
            } else if (!s.serviceConnected) {
                npEmptyTitle.setText("服务正在启动…");
                npEmptyText.setText("如果一直停在这里，点下方「详情」里的「重新激活」");
            } else {
                npEmptyTitle.setText("还没有在播放");
                npEmptyText.setText("打开右侧已开启的音乐软件播放，左下角底栏会自动切换过来");
            }
            return;
        }

        npEmpty.setVisibility(View.GONE);
        npContent.setVisibility(View.VISIBLE);
        npChip.setVisibility(View.VISIBLE);
        if (s.overlayShown) {
            setChip(npChip, "底栏已接管", C_GREEN, C_GREEN_DIM);
        } else {
            setChip(npChip, "底栏当前被遮挡", C_SUB, 0x22A3AEBE);
        }

        npAppName.setText(s.appName);
        try {
            npAppIcon.setImageDrawable(getPackageManager().getApplicationIcon(s.packageName));
        } catch (PackageManager.NameNotFoundException e) {
            npAppIcon.setImageDrawable(null);
        }
        if (!s.title.contentEquals(npTitle.getText())) {
            npTitle.setText(s.title);
        }
        if (!s.artist.contentEquals(npArtist.getText())) {
            npArtist.setText(s.artist);
        }

        MediaController c = findController(s.packageName);
        controller = c;
        PlaybackState state = c != null ? c.getPlaybackState() : null;
        MediaMetadata meta = c != null ? c.getMetadata() : null;
        boolean playing = state != null && state.getState() == PlaybackState.STATE_PLAYING;
        npPlayPause.setImageResource(playing ? R.drawable.dock_pause : R.drawable.dock_play);

        long duration = meta != null ? meta.getLong(MediaMetadata.METADATA_KEY_DURATION) : 0;
        if (duration > 0 && state != null && state.getPosition() != PlaybackState.PLAYBACK_POSITION_UNKNOWN) {
            long pos = state.getPosition();
            if (playing) {
                float speed = state.getPlaybackSpeed() > 0 ? state.getPlaybackSpeed() : 1f;
                pos += (long) ((SystemClock.elapsedRealtime() - state.getLastPositionUpdateTime()) * speed);
            }
            pos = Math.max(0, Math.min(duration, pos));
            npProgress.setVisibility(View.VISIBLE);
            npTime.setVisibility(View.VISIBLE);
            npProgress.setProgress((int) (pos * 1000 / duration));
            npTime.setText(clock(pos) + " / " + clock(duration));
        } else {
            npProgress.setVisibility(View.INVISIBLE);
            npTime.setVisibility(View.INVISIBLE);
        }
        bindArt(s.packageName, s.title, meta);
    }

    private MediaController findController(String pkg) {
        if (controller != null && pkg.equals(controller.getPackageName())) {
            return controller;
        }
        if (sessionManager == null) {
            return null;
        }
        try {
            List<MediaController> list = sessionManager.getActiveSessions(new ComponentName(this, MediaListener.class));
            for (MediaController c : list) {
                if (pkg.equals(c.getPackageName())) {
                    return c;
                }
            }
        } catch (SecurityException ignored) {
        }
        return null;
    }

    private void bindArt(String pkg, String title, MediaMetadata meta) {
        Bitmap bmp = null;
        if (meta != null) {
            for (String k : new String[]{MediaMetadata.METADATA_KEY_ALBUM_ART, MediaMetadata.METADATA_KEY_ART,
                    MediaMetadata.METADATA_KEY_DISPLAY_ICON}) {
                bmp = meta.getBitmap(k);
                if (bmp != null && !bmp.isRecycled()) {
                    break;
                }
                bmp = null;
            }
        }
        String key = pkg + "|" + title + "|" + (bmp != null ? System.identityHashCode(bmp) : "n");
        if (key.equals(artKey)) {
            return;
        }
        artKey = key;
        if (bmp != null) {
            setArt(bmp, null);
            return;
        }
        Drawable appIcon = null;
        try {
            appIcon = getPackageManager().getApplicationIcon(pkg);
        } catch (PackageManager.NameNotFoundException ignored) {
        }
        final Drawable fallback = appIcon;
        bg.execute(() -> {
            Bitmap art = MediaListener.getNotificationArt(this, pkg);
            handler.post(() -> {
                if (key.equals(artKey)) {
                    setArt(art, fallback);
                }
            });
        });
    }

    private void setArt(Bitmap bmp, Drawable fallback) {
        if (bmp != null) {
            npCover.setImageBitmap(bmp);
            npBackdrop.setImageBitmap(bmp);
        } else {
            npCover.setImageDrawable(fallback);
            npBackdrop.setImageDrawable(null);
        }
    }

    private void transport(int action) {
        MediaController c = controller;
        if (c == null) {
            return;
        }
        MediaController.TransportControls t = c.getTransportControls();
        try {
            if (action == 0) {
                t.skipToPrevious();
            } else if (action == 2) {
                t.skipToNext();
            } else {
                PlaybackState st = c.getPlaybackState();
                if (st != null && st.getState() == PlaybackState.STATE_PLAYING) {
                    t.pause();
                } else {
                    t.play();
                }
            }
        } catch (Exception ignored) {
        }
        handler.postDelayed(this::updateNowPlaying, 250);
    }

    private static String clock(long ms) {
        long s = ms / 1000;
        return String.format(Locale.US, "%d:%02d", s / 60, s % 60);
    }

    // ---- app list ------------------------------------------------------------------------------

    private View buildAppListCard() {
        LinearLayout card = card();
        card.setPadding(dp(24), dp(22), dp(24), 0);

        LinearLayout top = hbox();
        top.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout t = vbox();
        t.addView(text("音乐软件", 22, C_TEXT, true));
        appListSubtitle = text("", 15, C_SUB, false);
        appListSubtitle.setPadding(0, dp(3), 0, 0);
        t.addView(appListSubtitle);
        top.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView reset = button("恢复默认", false);
        reset.setOnClickListener(v -> {
            AppFilter.resetOverrides(this);
            Toast.makeText(this, "已恢复默认设置", Toast.LENGTH_SHORT).show();
            loadAppList();
        });
        top.addView(reset, new LinearLayout.LayoutParams(dp(120), dp(46)));
        card.addView(top);

        ScrollView scroll = new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        appListContainer = vbox();
        appListContainer.setPadding(0, dp(14), 0, dp(96));
        scroll.addView(appListContainer);
        card.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        card.setLayoutParams(lp);
        return card;
    }

    private void loadAppList() {
        bg.execute(() -> {
            PackageManager pm = getPackageManager();
            List<ApplicationInfo> installed = pm.getInstalledApplications(0);
            Set<String> seen = AppFilter.getSeenPackages(this);
            List<AppEntry> entries = new ArrayList<>();
            for (ApplicationInfo info : installed) {
                String pkg = info.packageName;
                if (pkg.equals(getPackageName()) || AppFilter.isStockOrSystemMedia(pkg)) {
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
                Drawable icon;
                try {
                    icon = pm.getApplicationIcon(info);
                } catch (Exception e) {
                    icon = getDrawable(R.drawable.ic_launcher);
                }
                entries.add(new AppEntry(pkg, AppFilter.getAppLabel(this, pkg), icon,
                        AppFilter.isAllowed(this, pkg, null), isSeen, AppFilter.isAllowedByDefault(this, pkg, null)));
            }
            Collections.sort(entries, (a, b) -> {
                int ra = rank(a), rb = rank(b);
                return ra != rb ? Integer.compare(ra, rb) : a.label.compareToIgnoreCase(b.label);
            });
            handler.post(() -> renderAppList(entries));
        });
    }

    private static int rank(AppEntry e) {
        if (e.allowed && e.seenSession) return 0;
        if (e.allowed) return 1;
        if (e.seenSession) return 2;
        if (e.defaultMusic) return 3;
        return 4;
    }

    private void renderAppList(List<AppEntry> entries) {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        appListContainer.removeAllViews();
        List<AppEntry> on = new ArrayList<>();
        List<AppEntry> off = new ArrayList<>();
        for (AppEntry e : entries) {
            (e.allowed ? on : off).add(e);
        }
        appListSubtitle.setText(on.isEmpty()
                ? "还没有开启任何音乐软件"
                : "已开启 " + on.size() + " 个，播放时会显示在底栏");

        if (on.isEmpty() && off.isEmpty()) {
            TextView empty = text("还没有安装第三方音乐软件。装好后会自动出现在这里。", 16, C_SUB, false);
            empty.setPadding(dp(4), dp(24), dp(4), dp(24));
            appListContainer.addView(empty);
            return;
        }
        for (AppEntry e : on) {
            appListContainer.addView(appRow(e));
        }

        if (!off.isEmpty()) {
            LinearLayout sep = hbox();
            sep.setGravity(Gravity.CENTER_VERTICAL);
            sep.setPadding(dp(4), dp(18), dp(4), dp(10));
            TextView label = text("其他应用（已过滤，不会显示在底栏）· " + off.size(), 15, C_MUTED, true);
            sep.addView(label, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            TextView toggle = text(showFiltered ? "收起" : "展开", 15, C_ACCENT, true);
            toggle.setPadding(dp(12), dp(6), dp(4), dp(6));
            sep.addView(toggle);
            sep.setOnClickListener(v -> {
                showFiltered = !showFiltered;
                renderAppList(entries);
            });
            appListContainer.addView(sep, matchWrap());
            if (showFiltered) {
                for (AppEntry e : off) {
                    appListContainer.addView(appRow(e));
                }
            }
        }

        TextView note = text("原车自带的音源（内置 QQ 音乐、酷我、喜马拉雅、USB、收音机、蓝牙）仍由原车底栏显示，"
                + "所以方向盘不会一次切两首。", 13, C_MUTED, false);
        note.setLineSpacing(dp(3), 1f);
        note.setPadding(dp(4), dp(18), dp(4), 0);
        appListContainer.addView(note);
    }

    private View appRow(AppEntry e) {
        LinearLayout row = hbox();
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(pressable(C_ROW, C_ROW_PRESSED, 14));
        row.setPadding(dp(16), dp(12), dp(16), dp(12));
        row.setMinimumHeight(dp(76));

        ImageView icon = new ImageView(this);
        icon.setImageDrawable(e.icon);
        row.addView(icon, withRightMargin(new LinearLayout.LayoutParams(dp(48), dp(48)), 16));

        LinearLayout mid = vbox();
        LinearLayout nameLine = hbox();
        nameLine.setGravity(Gravity.CENTER_VERTICAL);
        TextView name = text(e.label, 18, e.allowed ? C_TEXT : C_SUB, true);
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.END);
        nameLine.addView(name, wrap());
        DockOverlayService.StatusSnapshot s = DockOverlayService.getLatestStatus();
        if (e.pkg.equals(s.packageName) && s.playing) {
            nameLine.addView(chip("正在播放", C_GREEN, C_GREEN_DIM, 12), withLeftMargin(wrap(), 10));
        }
        mid.addView(nameLine);
        String desc;
        if (e.allowed) {
            desc = e.seenSession ? "播放时显示在底栏 · 已检测到播放" : "播放时显示在底栏";
        } else if (e.defaultMusic) {
            desc = "已手动关闭";
        } else {
            desc = e.seenSession ? "检测到它在播放，但不是音乐软件" : "不是音乐软件";
        }
        TextView d = text(desc, 14, C_MUTED, false);
        d.setPadding(0, dp(3), 0, 0);
        mid.addView(d);
        row.addView(mid, withRightMargin(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f), 12));

        Switch sw = carSwitch();
        sw.setChecked(e.allowed);
        sw.setOnCheckedChangeListener((b, checked) -> {
            AppFilter.setPackageAllowed(this, e.pkg, checked);
            handler.postDelayed(this::loadAppList, 200);
        });
        row.addView(sw);
        row.setOnClickListener(v -> sw.toggle());

        LinearLayout.LayoutParams lp = matchWrap();
        lp.bottomMargin = dp(10);
        row.setLayoutParams(lp);
        return row;
    }

    // ---- small widgets -------------------------------------------------------------------------

    private LinearLayout card() {
        LinearLayout c = vbox();
        c.setBackground(round(C_CARD, 20));
        c.setPadding(dp(28), dp(24), dp(28), dp(26));
        return c;
    }

    private TextView text(String s, float sp, int color, boolean bold) {
        TextView tv = new TextView(this);
        tv.setText(s);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        tv.setTextColor(color);
        tv.setIncludeFontPadding(true);
        if (bold) {
            tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        }
        return tv;
    }

    private TextView chip(String s, int fg, int bgColor, float sp) {
        TextView tv = text(s, sp, fg, true);
        tv.setPadding(dp(14), dp(6), dp(14), dp(6));
        tv.setBackground(round(bgColor, 999));
        return tv;
    }

    private void setChip(TextView tv, String s, int fg, int bgColor) {
        tv.setText(s);
        tv.setTextColor(fg);
        tv.setBackground(round(bgColor, 999));
    }

    private TextView checkMark() {
        TextView tv = text("", 16, C_ON_ACCENT, true);
        tv.setGravity(Gravity.CENTER);
        setCheck(tv, false);
        return tv;
    }

    private void setCheck(TextView tv, boolean ok) {
        tv.setText(ok ? "✓" : "");
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        if (ok) {
            d.setColor(C_GREEN);
        } else {
            d.setColor(Color.TRANSPARENT);
            d.setStroke(dp(2), C_MUTED);
        }
        tv.setBackground(d);
    }

    private TextView button(String s, boolean primary) {
        TextView b = text(s, primary ? 18 : 16, primary ? C_ON_ACCENT : C_TEXT, true);
        b.setGravity(Gravity.CENTER);
        b.setClickable(true);
        b.setFocusable(true);
        if (primary) {
            b.setBackground(pressable(C_ACCENT, 0xFF22A898, 16));
        } else {
            b.setBackground(pressable(0xFF243042, 0xFF2E3C52, 12));
        }
        b.setPadding(dp(18), 0, dp(18), 0);
        return b;
    }

    private TextView segment(String s) {
        TextView t = text(s, 15, C_SUB, true);
        t.setGravity(Gravity.CENTER);
        t.setClickable(true);
        return t;
    }

    private void styleSegment(TextView t, boolean selected) {
        t.setTextColor(selected ? C_ON_ACCENT : C_SUB);
        t.setBackground(selected ? round(C_ACCENT, 10) : null);
    }

    private ImageView controlButton(int res, int sizeDp) {
        ImageView v = new ImageView(this);
        v.setImageResource(res);
        v.setScaleType(ImageView.ScaleType.CENTER);
        v.setClickable(true);
        v.setBackground(oval(0x00000000));
        return v;
    }

    private Switch carSwitch() {
        Switch sw = new Switch(this);
        GradientDrawable thumb = new GradientDrawable();
        thumb.setShape(GradientDrawable.OVAL);
        thumb.setColor(Color.WHITE);
        thumb.setSize(dp(26), dp(26));
        LayerDrawable thumbInset = new LayerDrawable(new Drawable[]{thumb});
        thumbInset.setLayerInset(0, dp(4), dp(4), dp(4), dp(4));
        sw.setThumbDrawable(thumbInset);

        StateListDrawable track = new StateListDrawable();
        track.addState(new int[]{android.R.attr.state_checked}, trackShape(C_ACCENT));
        track.addState(new int[]{}, trackShape(0xFF3A4658));
        sw.setTrackDrawable(track);
        sw.setSwitchMinWidth(dp(60));
        sw.setShowText(false);
        sw.setMinimumHeight(dp(48));
        return sw;
    }

    private GradientDrawable trackShape(int color) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(17));
        d.setSize(dp(60), dp(34));
        return d;
    }

    private GradientDrawable round(int color, int radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(radiusDp));
        return d;
    }

    private GradientDrawable oval(int color) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(color);
        return d;
    }

    private StateListDrawable pressable(int normal, int pressed, int radiusDp) {
        StateListDrawable s = new StateListDrawable();
        s.addState(new int[]{android.R.attr.state_pressed}, round(pressed, radiusDp));
        GradientDrawable disabled = round(normal, radiusDp);
        disabled.setAlpha(140);
        s.addState(new int[]{-android.R.attr.state_enabled}, disabled);
        s.addState(new int[]{}, round(normal, radiusDp));
        return s;
    }

    private LinearLayout vbox() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    private LinearLayout hbox() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.HORIZONTAL);
        return l;
    }

    private static LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private static LinearLayout.LayoutParams wrap() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private LinearLayout.LayoutParams withRightMargin(LinearLayout.LayoutParams lp, int dpv) {
        lp.rightMargin = dp(dpv);
        return lp;
    }

    private LinearLayout.LayoutParams withLeftMargin(LinearLayout.LayoutParams lp, int dpv) {
        lp.leftMargin = dp(dpv);
        return lp;
    }

    private LinearLayout.LayoutParams topMargin(LinearLayout.LayoutParams lp, int dpv) {
        lp.topMargin = dp(dpv);
        return lp;
    }

    private int dp(float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }
}

# 音乐底栏控件（MusicDock）

一款面向 **2025 款五菱星光** 车机的开源通用第三方音乐底栏控件 App（包名 `com.sgmwstarlight.musicdock`）。

让 **Apple Music、网易云音乐、汽水音乐、Spotify、QQ 音乐、酷狗、椒盐音乐、Poweramp** 等第三方音乐软件像原厂音乐一样直接显示在车机底部 Dock 左下角，并支持**方向盘上一曲 / 下一曲切歌**。

---

## 适用车型与系统环境

| 项目 | 要求 / 实测环境 |
|---|---|
| 适用车型 | **2025 款五菱星光**（搭载原厂 LingOS 车机） |
| 车机系统 | Android 13（API 33） |
| 屏幕参数 | `1920 × 1080`，`160 dpi`（底部 Dock 音乐控件坐标 `[96, 992]–[712, 1080]`） |
| 兼容音源 | 所有遵循 Android 标准 `MediaSession` 的第三方音乐 / 音频 / 播客 App |
| 安装包体积 | 约 49 KB（纯原生 Android API，无第三方框架依赖） |

> **说明**：本 App 的浮层位置和按钮布局严格按 2025 款五菱星光原车底栏（`1920×1080 / 160 dpi`）1:1 测量对齐，**仅针对该款车机适配**；不同屏幕分辨率或不同底栏布局的车型可能会出现坐标偏移。

---

## 实车效果预览

### 车机主页（底部左下角已无缝接管）
![车机主页](screenshots/home-screen.png)

### 底部音乐控件对比（正在播放状态）

**Apple Music 正在播放：**

![底部音乐控件 - Apple Music](screenshots/dock-apple-music.png)

**网易云音乐（车机版）正在播放：**

![底部音乐控件 - 网易云音乐](screenshots/dock-netease-music.png)

### App 主界面（权限状态、一键激活 / ADB 引导与音乐应用过滤）
![MusicDock 主界面](screenshots/app-main.png)

---

## 这个 App 的作用

原厂车机的底部 Dock 音乐控件只识别原厂媒体中心内置的音源（内置 QQ 音乐、酷我、喜马拉雅、USB、蓝牙、FM 电台），一旦使用自己安装的第三方音乐软件，底栏就会一直显示「未在播放」，并且方向盘上下曲按键也无法控制切歌。

**MusicDock** 解决的就是这几个痛点：

1. **通用第三方音乐底栏显示**：自动监听系统当前正在播放的第三方音乐，在原车底栏音乐位上无缝显示歌名、歌手、专辑封面、App 角标、实时播放进度条以及上一首 / 播放暂停 / 下一首按钮；点击封面或歌名即可快速跳回对应音乐 App。
2. **全第三方音乐软件支持方向盘切歌**：将五菱原车方向盘上一曲 / 下一曲按键转发给当前活跃的第三方音乐 App，原厂音源播放时自动放行，不会出现按一次切两首歌的问题。
3. **多音乐软件自动切换**：同时装了 Apple Music、网易云音乐、汽水音乐等多个播放器时，谁最新开始播放就自动切到谁；暂停时保留最后播放的软件方便随时继续；一旦切回原厂电台 / 蓝牙 / 内置音源，自动隐藏浮层把底栏还给原车。
4. **智能过滤非音乐类 App**：默认自动放行主流音乐软件，自动过滤原厂音源、视频（如 B 站）、浏览器（如 Via）、导航、行车记录仪等非音乐软件；同时在 App 主界面提供完整开关列表，支持随时手动勾选或恢复默认。
5. **封面、歌名与进度条多级兜底**：兼容不同音乐 App 元数据不规范的情况，最大程度保证封面、标题与进度条正常显示或优雅降级。
6. **防掉权守护**：自动守护自身无障碍服务，防止被部分第三方行车记录仪 App 重写无障碍列表导致底栏控件突然失效。

---

## 工作原理

### 1. 为什么原车底栏认不出第三方音乐？
这台车机的 SystemUI 底栏与桌面音乐卡片都不读取 Android 系统的通用媒体会话，而是只从原厂媒体中心 `com.sgmw.local.media` 的私有服务拉取数据，且原厂媒体中心支持的音源列表是写死的。相关系统组件均使用五菱私钥签名，无法修改重装。

因此，本 App 采用**非侵入式覆盖方案**：不修改任何系统文件，只在第三方音乐成为当前音源且原车底栏音乐位可见时，在 `[96, 992]–[712, 1080]` 区域绘制一个外观与原厂一致的控件。

### 2. 如何监听并兼容所有第三方音乐软件？
- 通过通知监听服务 [MediaListener.java](src/com/sgmwstarlight/musicdock/MediaListener.java) 获得系统 `MediaSessionManager.getActiveSessions()` 访问权限，从而实时监听全系统所有活跃的 `MediaController`。
- [AppFilter.java](src/com/sgmwstarlight/musicdock/AppFilter.java) 会结合包名规则、Android `ApplicationInfo.category`（`CATEGORY_AUDIO` / `CATEGORY_VIDEO` 等）、`AudioAttributes` 内容类型以及用户在界面中的手动开关，自动过滤掉原厂音源与非音乐应用。
- 任意受管第三方音乐进入播放状态时，[DockOverlayService.java](src/com/sgmwstarlight/musicdock/DockOverlayService.java) 将其设为当前活跃控制器，统一读取其 `MediaMetadata` 和 `PlaybackState`，并通过 `TransportControls` 控制播放 / 暂停 / 切歌。

### 3. 为什么悬浮窗能盖在原车 Dock 上面？
这台车机定制过窗口层级：
- 原车底栏 Dock（`TYPE_NAVIGATION_BAR_PANEL`）位于第 **38** 层；
- 标准的无障碍悬浮窗（`TYPE_ACCESSIBILITY_OVERLAY`）位于第 **31** 层，会被底栏压在下面；
- 而旧式系统悬浮窗 `TYPE_SYSTEM_ALERT` 位于第 **47** 层，正好在底栏之上。

因此本 App 在 [AndroidManifest.xml](AndroidManifest.xml) 中**特意将 `targetSdkVersion` 设为 `25`**（Android 8.0 以下的应用只要获得 `SYSTEM_ALERT_WINDOW` 权限即可使用 `TYPE_SYSTEM_ALERT`），并且通过 `getApplicationContext().getSystemService(WindowManager.class)` 添加悬浮窗（如果使用无障碍服务自身的 `WindowManager`，窗口会被绑定到无障碍令牌从而退回第 31 层）。

### 4. 何时显示、何时隐藏（避免误遮挡）？
- 无障碍服务实时检查 SystemUI 底部窗口及原车音乐控件节点 `com.android.systemui:id/media_pause_song` 是否可见；同时遍历所有更高层级的窗口，确认没有弹窗、控制中心、通知栏或全屏页面遮挡该区域。
- 满足以下任一条件时，浮层自动隐藏并把底栏交还原车：
  - 总开关关闭，或屏幕熄灭；
  - 底部 Dock 被隐藏、切换为导航胶囊，或上方有弹窗/全屏应用遮挡；
  - 原厂媒体中心音源变化（`Settings.Global` 的 `source` 字段变更）且当前第三方音乐未在播放；
  - 原厂或其他非受管音源开始播放且当前第三方音乐未在播放。

### 5. 方向盘上一曲 / 下一曲切歌原理
原车按键服务 `com.sgmw.hardkeyservice` 不发送标准媒体键码，而是发送 `android.intent.action.MEDIA_BUTTON` 广播并携带私有键码（松开时触发一次：`3` = 上一曲，`4` = 下一曲）。本 App 监听该广播，**仅在受管第三方音乐是当前音源时**将其转发为当前 `MediaController` 的 `skipToPrevious()` / `skipToNext()`；原厂音源播放时不做拦截，避免原车媒体中心与本 App 同时响应导致按一下切两首歌。

### 6. 封面、标题与进度条多级兜底
- **专辑封面**：依次尝试 `MediaMetadata` 内嵌位图 → `MediaMetadata` 封面 URI（支持 `http`/`https`/`content`）→ [MediaListener.java](src/com/sgmwstarlight/musicdock/MediaListener.java) 读取当前应用媒体通知的 `LargeIcon` → 回退为当前音乐 App 的应用图标。
- **歌名 / 歌手**：优先读取 `MediaMetadata`，若缺失标题则尝试从 `MediaStyle` 通知兜底读取。
- **进度条**：每 500 ms 按 `PlaybackState` 的 `position` 与 `playbackSpeed` 实时插值更新；若播放器未上报总时长或进度，自动隐藏进度条避免卡死在空条。

### 7. 无障碍服务防掉权守护
部分第三方车机行车记录仪会使用高权限直接重写 `enabled_accessibility_services`，把其他 App 的无障碍服务挤掉。本 App 的 `MediaListener`（通知监听服务，不受影响）会监听该系统设置，发现自身无障碍服务被移除时，利用 `WRITE_SECURE_SETTINGS` 权限将自己安全**追加**回原列表（不覆盖已有服务，10 分钟内最多恢复 6 次）。

---

## 安装与授权

### 1. 安装 APK
从本仓库 [Releases 页面](https://github.com/Echan1208/SGMW-Starlight_MusicDock/releases/latest) 下载最新的 `MusicDock-v0.1.0.apk`，拷贝到车机直接安装（或通过 ADB 安装）：

```bash
adb install -r MusicDock-v0.1.0.apk
```

### 2. 授予必需权限

> **为什么需要通过 ADB 授权？**
> 2025 款五菱星光原厂系统精简掉了原生 Android 设置页面（`MANAGE_OVERLAY_PERMISSION`、`ACTION_NOTIFICATION_LISTENER_SETTINGS`、`ACCESSIBILITY_SETTINGS` 均不存在），无法在车机界面里手动点开这几项系统开关；同时原厂固件的 `/system/xbin` 目录权限为 `root:shell (0750)`，未额外 Root 的普通 App 进程无法直接调用系统 `su`。

- **方式 A（已 Root 车机一键激活）**：打开车机桌面上的 **「音乐底栏控件」**，点击 **「一键授权激活（车机内免电脑）」** 即可尝试自动完成全部 4 项授权。
- **方式 B（原厂未 Root 车机 · 4 条 ADB 命令，执行一次永久生效）**：若车机内一键激活提示无权限，App 界面会自动展开以下 4 条命令并支持一键复制。使用电脑终端或手机 **「甲壳虫 ADB」** 连接车机依次执行即可（在甲壳虫 ADB 的 Shell 窗口里执行时，去掉开头的 `adb shell `）：

```bash
# 1. 授予悬浮窗权限
adb shell appops set com.sgmwstarlight.musicdock SYSTEM_ALERT_WINDOW allow

# 2. 授予通知监听权限（读取系统播放会话与封面兜底）
adb shell cmd notification allow_listener com.sgmwstarlight.musicdock/com.sgmwstarlight.musicdock.MediaListener 0

# 3. 授予防掉权守护权限（防止无障碍被其他软件挤掉）
adb shell pm grant com.sgmwstarlight.musicdock android.permission.WRITE_SECURE_SETTINGS

# 4. 追加启用无障碍服务（保留原车及已有的其他无障碍服务，不覆盖）
adb shell 'SVC=com.sgmwstarlight.musicdock/com.sgmwstarlight.musicdock.DockOverlayService; OLD=$(settings get secure enabled_accessibility_services | tr -d "\r"); if [ -z "$OLD" ] || [ "$OLD" = "null" ]; then settings put secure enabled_accessibility_services "$SVC"; else case ":$OLD:" in *":$SVC:"*) ;; *) settings put secure enabled_accessibility_services "$OLD:$SVC" ;; esac; fi; settings put secure accessibility_enabled 1'
```

授权完成后，在 App 内点击 **「刷新状态」**，4 项状态变为绿色 **「已授权 / 已启用」**、右上角显示 **「运行中」** 即激活成功。

### 3. 日志排查（可选）

```bash
adb logcat -s MusicDock
```

---

## 卸载

```bash
adb uninstall com.sgmwstarlight.musicdock
```

---

## 自行编译

本项目不使用 Gradle，直接通过 `javac` + `aapt2` + `d8` + `zipalign` + `apksigner` 构建，单次编译仅需数秒：

```bash
./build.sh
```

环境依赖：
- JDK 17
- Android SDK Build-Tools `34.0.0`
- Android SDK Platform `33`（`android-33`）

---

## 开源协议与免责声明

本项目基于 [MIT License](LICENSE) 开源。

本软件仅供同款车型车友交流与学习使用，不修改任何原厂系统分区与原车控制逻辑；行车过程中请注意驾驶安全，切勿在驾驶时操作设置界面。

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

### App 主界面（激活后：正在播放、运行状态与音乐软件开关）
![MusicDock 主界面](screenshots/app-main.png)

### 首次打开（激活向导：自动激活 / 一条命令兜底）
![MusicDock 激活向导](screenshots/app-setup.png)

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
从本仓库 [Releases 页面](https://github.com/Echan1208/SGMW-Starlight_MusicDock/releases/latest) 下载最新的 `MusicDock-v0.1.2.apk`，拷贝到车机直接安装（或通过 ADB 安装）：

```bash
adb install -r MusicDock-v0.1.2.apk
```

### 2. 激活（只需一次）

打开车机桌面上的 **「音乐底栏控件」**，App 会**自动激活**，几秒钟完成。不需要电脑，不需要 Root，也不需要事先打开车机的无线调试。激活后重启车机依然有效。如果没有自动完成，可以点 **「一键激活」** 再试一次。

> **自动激活的原理**：2025 款五菱星光原厂系统精简掉了悬浮窗、通知使用权、无障碍这几个系统设置页面，没法在车机界面里手动打开。但原厂固件的调试服务（adbd）不校验密钥（`ro.adb.secure=0`）且以 root 运行，App 可以连上它给自己授权，见 [LocalAdb.java](src/com/sgmwstarlight/musicdock/LocalAdb.java)：
> - 车机的无线调试已经打开（如 `5557` 端口）：直接通过本机 `127.0.0.1` 连接，不改动任何设置。
> - 没有打开（车机出厂时的状态）：让调试服务临时监听一个**只有车机内部能访问的本地通道**，授权完立即关闭。不会开放网络端口，同一 Wi-Fi 下的其他设备连不上。这一步需要 Android 12 及以上。
> - 已 Root 的车机还会自动尝试 `su`。

#### 激活不成功时：执行一条命令

如果激活失败，App 会提示原因，并在「一键激活不成功？」卡片里给出下面这**一条**命令（可一键复制，并显示车机的 IP 和端口）。执行前需要先打开车机的无线调试。执行完回到 App，状态会自动变绿。

**电脑**（Windows 的 cmd、PowerShell 和 Mac / Linux 终端都能直接粘贴）：

```bash
adb shell "pm grant com.sgmwstarlight.musicdock android.permission.WRITE_SECURE_SETTINGS; appops set com.sgmwstarlight.musicdock SYSTEM_ALERT_WINDOW allow; cmd notification allow_listener com.sgmwstarlight.musicdock/.MediaListener 0"
```

**手机「甲壳虫 ADB」等软件的终端 / Shell 窗口**（已经在 adb shell 里，不要带 `adb shell` 和引号）：

```bash
pm grant com.sgmwstarlight.musicdock android.permission.WRITE_SECURE_SETTINGS; appops set com.sgmwstarlight.musicdock SYSTEM_ALERT_WINDOW allow; cmd notification allow_listener com.sgmwstarlight.musicdock/.MediaListener 0
```

无障碍服务不需要手动开启：App 拿到 `WRITE_SECURE_SETTINGS` 后会自动把自己**追加**到无障碍列表（保留原车和其他 App 已有的服务，不覆盖）。

激活成功后，右上角显示 **「运行中」**，「运行状态」显示 **「权限 4/4 正常」**。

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

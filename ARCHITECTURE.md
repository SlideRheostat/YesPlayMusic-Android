# YesPlayMusic Mobile（LiteMusic Android）技术架构说明

> 本文基于对 `YesPlayMusic-Android` 全量源码（Kotlin 47 个文件、约 1.5 万行 + XML 资源）的静态阅读整理。
> 目标：说明工程结构、分层、核心模块职责、调用与数据流、关键实现意图、编码约定，并给出静态审查发现的潜在缺陷（只列问题与方案，未改动任何代码）。
>
> 版本基线：`versionName 3.8.26` / `versionCode 168`（`app/build.gradle.kts`）
> 阅读时间点：源码目录 `YesPlayMusic-Android/`（与同仓库的 1.x / 3.x / web 版本相互独立）

***

## 目录

1. [项目定位与工程配置](#1-项目定位与工程配置)
2. [目录组织与模块划分](#2-目录组织与模块划分)
3. [技术栈与第三方依赖](#3-技术栈与第三方依赖)
4. [总体架构与运行模型](#4-总体架构与运行模型)
5. [数据层详解](#5-数据层详解)
6. [播放内核详解](#6-播放内核详解)
7. [UI 层详解](#7-ui-层详解)
8. [主题与视觉体系](#8-主题与视觉体系)
9. [关键数据流（时序）](#9-关键数据流时序)
10. [编码规范与代码约定](#10-编码规范与代码约定)
11. [潜在缺陷清单（症状 / 复现 / 方案）](#11-潜在缺陷清单症状--复现--方案)
12. [维护与扩展建议](#12-维护与扩展建议)

***

## 1. 项目定位与工程配置

### 1.1 产品定位

以 Web 版 YesPlayMusic 的产品形态为参考，用**原生 Android（Kotlin + XML）** 重写一个轻量网易云音乐客户端：

- 不依赖 WebView，全部原生控件与自绘 View；
- 极简依赖（无 OkHttp / Retrofit / Glide / Coil / Room / 协程 / DI 框架），网络、图片、音频缓存、歌词渲染全部自研；
- 兼容到 `minSdk 19`（Android 4.4），并针对高版本 API（21/26/29/33）做隔离适配；
- UI 严格按 Material Design 3（颜色角色、形状、动效曲线）。

### 1.2 构建配置（`app/build.gradle.kts`）

| 配置项                                 | 值                                                    | 说明                                              |
| ----------------------------------- | ---------------------------------------------------- | ----------------------------------------------- |
| `namespace`                         | `com.litemusic`                                      | 源码包名                                            |
| `applicationId`                     | `com.yesplaymusic.mobile`                            | 安装身份（与 namespace 解耦）                            |
| `minSdk`                            | 19                                                   | Android 4.4                                     |
| `targetSdk`                         | 34                                                   | Android 14                                      |
| `compileSdk`                        | 36                                                   | Android 16                                      |
| `versionCode / versionName`         | 168 / 3.8.26                                         | 每次改动 +0.01 的版本策略                                |
| Java                                | 1.8                                                  | 兼容旧工具链                                          |
| Kotlin 插件                           | **未显式声明**                                            | 由 AGP 9.x 内置 Kotlin 支持提供                        |
| `vectorDrawables.useSupportLibrary` | true                                                 | API 19/20 无原生 VectorDrawable，改由 AppCompat 运行时解析 |
| 构建类型                                | debug 与 release **均开启 R8**（`isMinifyEnabled = true`） | minSdk 19 无原生 multidex，靠收缩把方法数压到单 dex 64K 以内    |

`proguard-rules.pro` 只做两件事：保留行号便于崩溃定位；**保留 `PlayerCompat21/26/29` 全部符号**，防止 R8 内联后把高版本 API 调用带进低版本代码路径（否则 API 19 上类校验/链接失败）。

`settings.gradle.kts`：`rootProject.name = "LiteMusic"`，仅 `:app` 一个模块。

### 1.3 清单与权限（`AndroidManifest.xml`）

- 权限：`INTERNET`、`FOREGROUND_SERVICE`(+`_MEDIA_PLAYBACK`)、`POST_NOTIFICATIONS`、`WAKE_LOCK`、`REQUEST_INSTALL_PACKAGES`、`WRITE_EXTERNAL_STORAGE`（maxSdk 28，仅用于保存封面图）。
- 组件：
  - `MainActivity`（LAUNCHER，不锁定方向，手机竖屏 / 平板横屏自适应）
  - `PlayerActivity`（`singleTop`，独立 `Theme.LiteMusic.Player`）
  - `PlaylistActivity` / `LoginActivity` / `ArtistActivity` / `SettingsActivity` / `CachedSongsActivity` / `HistoryActivity` / `AboutActivity`
  - `PlayerService`（`foregroundServiceType="mediaPlayback"`、`stopWithTask="false"`）
  - `PlayerWidgetProvider`（AppWidget，`exported=true`）
  - `MediaButtonReceiver`（`MEDIA_BUTTON`，仅 API 19/20 使用）
- `network_security_config.xml`：显式放行 `music.126.net` / `musictape.net` / `music.163.com` 的明文流量（CDN 播放地址是 http），并放行 `127.0.0.1` / `localhost`（边下边播的本地回环代理）。

***

## 2. 目录组织与模块划分

### 2.1 单一模块 + 包级分层

```text
YesPlayMusic-Android/
├── app/build.gradle.kts
├── proguard-rules.pro
└── src/
    ├── main/
    │   ├── AndroidManifest.xml
    │   ├── java/com/litemusic/
    │   │   ├── App.kt                  Application：初始化 Prefs/缓存/主题，注册主题注入回调
    │   │   ├── Api.kt                  业务接口门面（按功能分 25+ 方法）
    │   │   ├── ApiClient.kt            传输层：eapi / weapi / linuxapi + Cookie 会话 + 风控恢复
    │   │   ├── Eapi.kt / Weapi.kt      两种协议加密
    │   │   ├── Models.kt               Song / Playlist / LyricLine / PlayRecordItem / Parser
    │   │   ├── Prefs.kt                登录态、Cookie、设置的 SharedPreferences 门面
    │   │   ├── AudioCache.kt           音频磁盘缓存 + 边下边播下载器
    │   │   ├── AudioStreamProxy.kt     本地回环 HTTP 代理（支持 Range / 等待下载推进）
    │   │   ├── ImageLoader.kt          图片内存 LRU + 磁盘缓存 + 降采样
    │   │   ├── CoverPalette.kt         封面取色（纯 JVM，可单测）
    │   │   ├── LrcParser.kt            LRC 解析（支持一行多时间标签）
    │   │   ├── Kana.kt                 罗马音 → 平假名
    │   │   ├── HistoryStore.kt         本地最近播放 50 首
    │   │   ├── player/                 播放内核
    │   │   │   ├── PlayerService.kt    队列/状态机/通知/MediaSession/前台服务
    │   │   │   ├── PlayerCompat21.kt   API 21+：MediaSession + MediaStyle
    │   │   │   ├── PlayerCompat26.kt   API 26+：通知渠道 / startForegroundService
    │   │   │   ├── PlayerCompat29.kt   API 29+：foregroundServiceType
    │   │   │   ├── MediaButtonReceiver.kt API 19/20 耳机键转发
    │   │   │   ├── PlayerWidget.kt     RemoteViews 渲染（取色渐变、圆角封面、图标位图）
    │   │   │   └── PlayerWidgetProvider.kt 小组件广播入口
    │   │   └── ui/                     UI 层
    │   │       ├── MainActivity.kt     三页签外壳 + 底栏/导航栏指示器动画
    │   │       ├── HomeFragment.kt     首页（每日推荐 / 私人FM / 歌单广场）
    │   │       ├── SearchFragment.kt   搜索（对象 + 范围筛选 + 历史）
    │   │       ├── MineFragment.kt     我的（音乐库：歌单/专辑/艺人/历史/排行）
    │   │       ├── PlayerActivity.kt   播放页（封面/歌词双态、横屏卡片堆叠动画）
    │   │       ├── PlaylistActivity.kt 歌单 / 专辑 / 每日推荐 / 我喜欢的 通用列表页
    │   │       ├── ArtistActivity.kt   艺人主页（热门/专辑/EP、横屏头像变形）
    │   │       ├── LoginActivity.kt    扫码 / 短信登录
│   │       ├── ScanLoginActivity.kt 扫码确认登录（已登录设备扫未登录设备二维码并授权）
    │   │       ├── SettingsActivity.kt 设置
    │   │       ├── CachedSongsActivity.kt / HistoryActivity.kt / AboutActivity.kt
    │   │       ├── SongAdapter.kt      通用歌曲行适配器（单击/双击/长按手势）
    │   │       ├── LikedStore.kt       红心 id 内存集合
    │   │       ├── MiniPlayerController.kt 迷你播放条控制器（Listener 实现）
    │   │       ├── ThemeAccent.kt      自定义主题色的运行时着色算法
    │   │       ├── ThemeInjector.kt    全局自动注入（挂窗/层级变化时着色）
    │   │       ├── TabStrip.kt         分类条指示条点亮程度的纯计算
│   │       ├── TabStripController.kt 分类条交互控制器（指示条/拖拽/折叠后切页，首页与我的共用）
    │   │       ├── LongPressDelete.kt  长按进度填充删除
    │   │       ├── LoadingBar.kt       自绘 M3 不确定进度条
    │   │       ├── MiniProgressRing.kt 自绘 M3 环形进度
    │   │       ├── NavDragLayout.kt    底栏拖拽切页容器
    │   │       ├── PlayerContentLayout.kt 竖屏播放页「封面+控制区」垂直居中布局
    │   │       ├── SearchRootLayout.kt 点空白收键盘
    │   │       └── CenteredRippleLayout.kt 涟漪热区固定居中
    │   └── res/
    │       ├── layout/           竖屏 + 通用布局
    │       ├── layout-land/      横屏专用（activity_main/player/artist、fragment_home/mine、item_song/item_rank）
    │       ├── values/           M3 浅色主题（DayNight 基类）、colors、strings、ids
    │       ├── values-night*/    深色主题与 API 分级覆盖（v21/v23/v27）
    │       ├── drawable/         图标（矢量）与背景（渐变/遮罩/指示器）
    │       ├── anim*/            M3 fade-through 转场
    │       └── xml/              小组件声明、网络安全配置
    └── test/java/com/litemusic/  纯 JVM 单测（CoverPaletteTest、LyricMotionTest）
```

### 2.2 划分规则（可归纳为四条）

1. **按职责分包**：`com.litemusic`（数据/基础设施）、`player`（播放内核）、`ui`（页面与控件）。
2. **协议细节下沉**：`ApiClient`（传输+会话）、`Eapi`/`Weapi`（加密）、`Api`（业务语义）三层分离，页面只调 `Api`。
3. **平台版本隔离**：所有 21+/26+/29+ API 只出现在 `PlayerCompat*` 中，业务代码通过 `Build.VERSION.SDK_INT` 分派，保证 API 19 上不加载高版本类型。
4. **横竖屏双实现**：`layout/` 与 `layout-land/` 各一套，代码里用 `isLandscape`（`resources.configuration.orientation`）分支；不是简单旋转适配，而是两套交互（竖屏底栏 + 堆叠、横屏导航栏 + 分栏）。

***

## 3. 技术栈与第三方依赖

### 3.1 声明依赖（全部）

| 依赖                                     | 版本     | 用途                                                                                                                             |
| -------------------------------------- | ------ | ------------------------------------------------------------------------------------------------------------------------------ |
| `androidx.core:core`                   | 1.13.1 | `ViewCompat`/`ContextCompat` 等兼容封装                                                                                             |
| `androidx.appcompat:appcompat`         | 1.6.1  | `AppCompatActivity`、DayNight、矢量图兼容解析                                                                                           |
| `com.google.android.material:material` | 1.12.0 | M3 组件（Card/MaterialButton/Chip/Switch/LinearProgressIndicator/TextInputLayout/AppBarLayout/MaterialAlertDialog/MaterialColors） |
| `androidx.constraintlayout`            | 2.1.4  | 仅 `item_playlist.xml` 使用（其余布局为 LinearLayout/FrameLayout/自绘 ViewGroup）                                                          |
| `androidx.recyclerview`                | 1.3.2  | 所有列表                                                                                                                           |
| `androidx.viewpager2`                  | 1.0.0  | 主页三页签、首页分类页、我的音乐库五分类页                                                                                                          |
| `com.google.zxing:core`                | 3.5.3  | 生成登录二维码（`QRCodeWriter`），不开相机、不扫码                                                                                               |
| `junit:junit`                          | 4.13.2 | 纯 JVM 单测                                                                                                                       |

依赖版本被刻意压低以兼容 `minSdk 19`（material 1.13+/core 1.15+ 会抬高 minSdk）。

### 3.2 自研替代（重点）

| 领域   | 自研实现                                                 | 替代的常见方案                      | 关键设计点                                                                               |
| ---- | ---------------------------------------------------- | ---------------------------- | ----------------------------------------------------------------------------------- |
| 网络   | `HttpURLConnection` + `org.json`                     | OkHttp / Retrofit            | 三通道（eapi/weapi/linuxapi）+ Cookie 会话 + 风控恢复                                          |
| 加密   | `Eapi`（AES-ECB）/ `Weapi`（AES-CBC ×2 + RSA NoPadding） | 无                            | 与 NeteaseCloudMusicApi 的 `util/crypto.js` 对齐                                        |
| 图片   | `ImageLoader`                                        | Glide / Coil                 | 内存 LruCache（maxHeap/8）+ 磁盘 96MB LRU + 按需降采样 + CDN `param=WxHq75` 压缩 + http→https 升级 |
| 音频缓存 | `AudioCache` + `AudioStreamProxy`                    | ExoPlayer 的 CacheDataSource  | 先下 \~20s 起播，余下后台续传；本地回环 HTTP 支持 Range 拖动                                            |
| 播放   | `MediaPlayer` + `MediaSession` + `AudioManager`      | ExoPlayer                    | 手写状态机、失败保护、听歌打卡、会话快照恢复                                                              |
| 取色   | `CoverPalette`                                       | Palette                      | 4bit/通道分桶 + 饱和度加权打分 + WCAG 对比度校正，纯 JVM 可测                                           |
| 主题色  | `ThemeAccent` + `ThemeInjector`                      | Dynamic Color / Material You | 运行时按 seed 颜色推导容器色/前景色，并自动遍历控件树着色                                                    |

***

## 4. 总体架构与运行模型

### 4.1 分层视图

```text
┌───────────────────────────── UI 层（ui 包） ─────────────────────────────┐
│ Activity / Fragment / RecyclerView.Adapter / 自定义 View                  │
│   MainActivity ─ HomeFragment / SearchFragment / MineFragment            │
│   PlayerActivity / PlaylistActivity / ArtistActivity / SettingsActivity  │
│   横竖屏双布局（layout / layout-land），ThemeInjector 全局着色            │
└───────────┬───────────────────────────────────────────┬──────────────────┘
            │ 业务调用（回调式）                        │ 播放控制（静态 instance + Listener）
┌───────────▼───────────────┐              ┌────────────▼──────────────────────┐
│ 业务接口层 Api.kt         │              │ 播放内核 PlayerService            │
│  发现/搜索/详情/收藏/账号 │              │  队列 / order / 状态机 / 通知      │
└───────────┬───────────────┘              │  MediaSession / 会话快照          │
            │                              └────────────┬──────────────────────┘
┌───────────▼───────────────┐              ┌────────────▼──────────────────────┐
│ 传输层 ApiClient          │              │ AudioCache（磁盘 LRU + 边下边播）  │
│  eapi / weapi / linuxapi  │              │ AudioStreamProxy（127.0.0.1 代理） │
│  Cookie / csrf / 风控恢复 │              │ ImageLoader（内存+磁盘）          │
└───────────┬───────────────┘              └────────────┬──────────────────────┘
┌───────────▼───────────────┐              ┌────────────▼──────────────────────┐
│ Eapi / Weapi 加密         │              │ 持久化 Prefs / HistoryStore       │
└───────────────────────────┘              └───────────────────────────────────┘
```

### 4.2 通信模型（本项目最重要的架构特征）

- **没有事件总线、没有协程、没有 Flow/LiveData**。
- 网络：`Api.xxx(...) { Result<T> -> }` 回调式；`ApiClient` 内部固定线程池（3 路）+ **回调统一切回主线程**（`Handler(mainLooper).post`）。因此业务回调默认在主线程，可直接改 View，但仍需自行做 `isAdded` / `isFinishing` 守卫。
- 播放：`PlayerService` 是**单进程内唯一实例**，暴露 `companion object.instance`；页面通过 `PlayerService.Listener`（`onSongChanged` / `onPlayStateChanged` / `onProgress`）订阅，监听器列表用 `WeakReference` 存放，`onStart` 注册、`onStop` 注销。
- 状态读取：大量使用"轮询/主动查询"而非推送——例如 `MiniPlayerController.onProgress` 每 500ms 由服务回调（`ticker`）。
- 单例集合：`Prefs`、`AudioCache`、`ImageLoader`、`HistoryStore`、`LikedStore`、`CoverPalette`、`PlayerWidget`、`ThemeInjector`、`ThemeAccent`、`ApiClient`、`Api` 全为 `object`。

### 4.3 线程与并发约定

| 执行体                            | 用途                                                     | 注意                                                                 |
| ------------------------------ | ------------------------------------------------------ | ------------------------------------------------------------------ |
| 主线程                            | 全部 View 操作、`PlayerService` 控制逻辑（`Handler(mainLooper)`） | `position` getter 在暂停时返回缓存值，避免 `MediaPlayer.currentPosition` 阻塞主线程 |
| `ApiClient.executor`（3 线程）     | 所有 API 请求                                              | 回调 `main.post` 回主线程                                                |
| `ApiClient.logExecutor`（单线程）   | 听歌打卡（`startplay` 必须先于 `play`）                          | 保证顺序                                                               |
| `AudioCache.executor`（**单线程**） | 下载/裁剪/清理                                               | 串行化，避免同名文件竞争（也是潜在阻塞点，见 BUG-04）                                     |
| `ImageLoader.executor`（2 线程）   | 图片下载+解码                                                | 命中内存缓存时零线程开销                                                       |
| `AudioStreamProxy` 线程          | 1 个 accept 线程 + 每连接 1 个线程（daemon）                      | 只监听 `127.0.0.1`，session 用随机 token                                  |
| 临时 `Thread`                    | 播放页取色、封面保存、缓存统计                                        | 见 BUG-10                                                           |

加密与风控细节：`ApiClient.doRequestWeapi` 标注 `@Synchronized`（csrf 刷新竞争）；会话恢复有 15s 节流（`allowRecovery`），避免触发服务端 429。

***

## 5. 数据层详解

### 5.1 `ApiClient`：三通道传输与会话

**通道分工**

| 通道              | 端点                                                     | 加密                                 | 典型用途                       |
| --------------- | ------------------------------------------------------ | ---------------------------------- | -------------------------- |
| eapi（iPhone UA） | `https://interface3.music.163.com/eapi/`               | `Eapi` AES-ECB                     | 常规读接口、搜索、播放地址、歌词、账号、部分写操作  |
| eapi-android    | 同上（Android UA `9.5.61`）                                | `Eapi`                             | 敏感写操作（关注 / 取消关注的第一步）       |
| weapi           | `https://music.163.com/weapi/`                         | `Weapi`（AES-CBC×2 + RSA NoPadding） | 手机号登录、匿名注册、部分写操作与回退        |
| linuxapi        | `https://music.163.com/api/linux/forward`              | `AES/ECB/PKCS5Padding` + `eparams` | 风控最宽松的兜底，收藏/关注/歌单增删        |
| clientlog       | `https://clientlog.music.163.com/eapi/feedback/weblog` | `Eapi`                             | 听歌打卡（`startplay` / `play`） |

**关键函数**

- `get / getAndroid / getWeapi / getLinuxApi`：投递到线程池 → 执行 → `main.post(cb)`。
- `getPreferLinux(path, data, antiCheat, cb)`：`linuxapi → eapi → weapi` 三级回退，用于收藏、关注、FM 垃圾桶、登出等写操作。
- `doRequest`：组装 eapi `header`（伪装 iPhone/Android 客户端：`osver/deviceId/appver/versioncode/mobilename/buildver/resolution/__csrf/channel/requestId/NMTID`，登录态塞 `MUSIC_U`、未登录塞 `MUSIC_A`），把 `header` 与 `e_r=false` 一起放进业务 JSON，再 `Eapi.encrypt("/api/$path", json)`，POST `params=十六进制串`；请求头还带一份等价 Cookie。
- `captureCookies`：从 `Set-Cookie` 提取并写入 `Prefs.saveCookie`（全量保存，官方做法）；key 名大小写无关地查找。
- `checkCode`：白名单 `200/201/302/800~803`，其余抛 `ApiException(code, errorText)`；`errorText` 过滤 JSON `null`/`undefined` 文案。
- `parseJson`：响应不是 `{` 开头（被风控/网关拦截返回 HTML）统一转成 `ApiException(-5, "服务器返回异常")`；`doRequest` 中若返回密文则尝试 `Eapi.decrypt`。
- `ensureCsrf / seedSiteCookies / refreshCsrf`：因为登录走 eapi，其下发的 `__csrf` 不参与 web 会话，weapi 写操作会因 csrf 不匹配返回空响应。这里用当前 `MUSIC_U` GET 一次 `music.163.com` 让服务端下发匹配的 `__csrf`。
- `warmSession()`：登录/关注前预热一次 `w/nuser/account/get`，降低 `-460/-462` 风控。
- `doSendWeblog`：clientlog 域名的 eapi 打卡，header 伪装 macOS 客户端（`appver 3.1.10.5100`）。失败只记日志，绝不影响播放。

### 5.2 `Eapi` / `Weapi`

- `Eapi.encrypt(url, text)`：`md5("nobody" + url + "use" + text + "md5forencrypt")`，拼成 `url-36cd479b6b5-text-36cd479b6b5-digest`，AES-128-ECB/PKCS5 加密（key `e82ckenh8dichen8`），输出大写 hex。
- `Weapi.encrypt(text)`：16 位随机 `secret`；`AES-CBC(text, preset)` → `AES-CBC(..., secret)` 得 `params`；`RSA(secret.reversed())` 得 `encSecKey`。**RSA 必须是 `RSA/ECB/NoPadding`**（forge 的 `'NONE'`），且 hex 输出必须按无符号字节格式化（`b.toInt() and 0xFF`），否则 `encSecKey` 长度错误，整个 weapi 请求被服务端丢弃。

### 5.3 `Api`：业务门面（按功能分组）

| 分组   | 方法                                                                                                                                     |
| ---- | -------------------------------------------------------------------------------------------------------------------------------------- |
| 发现   | `personalized(limit)`、`playlistSquare`、`playlistByCat(cat, limit, offset)`、`toplists`                                                  |
| 私人FM | `personalFm()`（`radio/get`）、`fmTrash(song)`（`radio/trash/add`）                                                                         |
| 每日推荐 | `recommendSongs()`（`v3/discovery/recommend/songs`）                                                                                     |
| 搜索   | `search` / `searchPlaylists` / `searchAlbums` / `searchArtists`（统一走 `cloudsearch/pc`，`type` = 1/1000/10/100）                           |
| 详情   | `playlistDetail`（tracks 不全时按 trackIds 补全，上限 300）、`songDetail`（按 100 首分批串行）、`albumDetail`、`artistTopSongs`、`artistAlbums`（分页拉全，封顶 2000） |
| 播放源  | `songUrl(id)`（`song/enhance/player/url/v1`，`level` 取 `Prefs.level`）                                                                    |
| 歌词   | `lyric(id)`（主歌词 + `tlyric` 翻译 + `romalrc` 罗马音，`mergeTranslation` 做时间戳对齐）                                                               |
| 收藏   | `like(id, like, cb)`、`likelist()`、`playlistSubscribe`、`albumSub`、`artistSub`、`likedSongs` 相关入口                                         |
| 歌单管理 | `userPlaylist`、`myCreatedPlaylists`、`createPlaylist`、`addSongToPlaylist`、`deletePlaylist`、`removeSongFromPlaylist`                     |
| 账号   | `sendSmsCode`、`registerAnonymous`、`loginCellphone`、`qrKey`、`qrCheck`、`account`、`verifyLogin`、`logout`                                  |
| 打卡   | `startPlay(songId, sourceId)`、`finishPlay(songId, timeSeconds, sourceId)`                                                              |

**`mergeTranslation` 的设计意图**（`Api.kt:258-318`）：先按时间戳精确匹配；剩余行若数量一致则按序对齐（容忍整体漂移）；数量不一致才做 ±1s 的单调就近配对。同时用正则 `CREDIT_RE` 排除"作词/作曲/编曲…"这类与首句共用 `[00:00.00]` 的制作信息行，避免它们"抢走"首句的译文。

### 5.4 `Models` 与 `Parser`

- `Song(id, name, artists, artistId, artistList, album, albumId, duration, cover, fee, offline)`；派生属性 `needVip`（fee 1/4）、`playable`。
- `Playlist(id, name, cover, playCount, trackCount, subtitle, subscribed, albumCount, localCover, history, creatorId, albumType)`。**一个类型承担四种语义**：歌单、专辑（`subtitle`=歌手）、艺人（`albumCount`/`trackCount`=歌曲数）、本地历史歌单（`history=true`、`localCover`）。
- `LyricLine(time, text, trans, roma)`、`PlayRecordItem(song, playCount)`。
- `Parser.song`：兼容 `ar/artists`、`al/album`、`dt/duration`、`privilege.fee` 与顶层 `fee`；`offline` 由 `privilege.st == -200/-101` 判定。
- `Parser.songSnapshot`：**专用**于解析 `PlayerService.saveSession` 写出的会话快照（`artists/album/cover` 在顶层、`artistList` 为 `[[id,name]]`），若误用 `song()` 会丢歌手与封面。

### 5.5 `Prefs`：持久化门面

单个 `SharedPreferences("lite")`，包含：

| 键                                                                                          | 含义                                        |
| ------------------------------------------------------------------------------------------ | ----------------------------------------- |
| `deviceId` / `musicA` / `musicU` / `csrf` / `extraCookies`                                 | 设备标识、匿名会话、登录会话、站点 Cookie 全量               |
| `ntesNuid` / `ntesNnid` / `nmtid` / `wnmcid`                                               | web 会话必备的稳定访客标识                           |
| `userId` / `nickname` / `avatar` / `vipType`                                               | 用户资料（可自愈）                                 |
| `level` / `cacheMB` / `lyricSize` / `auxMode` / `playMode` / `themeMode` / `themeColorHex` | 设置项                                       |
| `keepScreenOn` / `playerFullscreen`                                                        | 播放页窗口设置                                   |
| `session`                                                                                  | **播放会话快照**（队列/下标/模式/cached/fm），用于服务被回收后恢复 |
| `searchHistory`                                                                            | 最近 50 个搜索词（JSON 数组）                       |

要点：

- `loggedIn = musicU.isNotEmpty()`；
- `level` 会把老值 `higher` 归一化为 `standard`；
- `auxMode` 兼容旧版 `showTrans/showRoma` 两个布尔开关并迁移；
- `weapiCookieHeader()` 拼出官方 web 会话必备字段（`__remember_me`、`ntes_kaola_ad`、`_ntes_nuid`、`_ntes_nnid`、`WNMCID`、`WEVNSM`、`osver`、`deviceId`、`os=pc`、`channel`、`appver`、`NMTID`）+ 全量 `extraCookies`；
- `clearLogin()` 只清登录相关键，**不清 `session`**（见 BUG-12）。

### 5.6 `AudioCache` + `AudioStreamProxy`：音频缓存与边下边播

目录：`filesDir/audio`（刻意不用 `cacheDir`，避免被系统配额回收）；老版本 `cacheDir/audio` 启动时迁移。

- 文件名 `"{songId}-{level}.aud"`，**缓存键含音质**，切音质不会误用旧文件；`cachedAny(id)` 供"离线/缓存列表"忽略音质取任意文件。
- 同目录写 `"{file}.aud.meta"`（JSON：歌曲信息），供"已缓存的歌"离线展示。
- `entries()` 按 `lastModified` 倒序充当 LRU 顺序；`cached()` 命中时刷新 `lastModified`。
- `trim(keep)`：总量超过 `Prefs.cacheMB` 时从最旧开始删；`keep`（正在播放/刚下完）不参与上限计算，允许缓存临时超出一首歌的体积。
- `init` 时清理残留 `.tmp` 与"音频已不存在的孤儿 `.meta`"。

**边下边播流程（`stream` → `downloadStreaming`）**

```text
stream(song,url,isCancelled,onReady,onComplete)
  ├─ 命中 cached(id) → 补 meta → onReady(本地路径) + onComplete(file)
  └─ downloadStreaming
       1. GET url（15s 连接 / 30s 读超时，跟随重定向）
       2. 非 2xx → onComplete(null)
       3. 读 Content-Length；无长度则退化为「完整下载后再播」
       4. prefix = 约 20 秒对应字节（≥256KB，≤total）
       5. AudioStreamProxy.start(tmp, total) → MediaPlayer 从 127.0.0.1:<随机端口>/<token> 播放
       6. 读到 prefix 时嗅探音频头（ID3/MPEG 帧/FLaC/OggS/RIFF/ftyp）判定 MIME → onReady
       7. 继续下载；完成校验长度与音频头 → rename 为正式文件 → 写 meta → markComplete → trim → onComplete
```

`AudioStreamProxy` 为什么存在：`MediaPlayer` 直接读"仍在增长"的本地文件时，会把当前文件长度当整首（时长/EOF 都不对）。代理按完整 `Content-Length` 返回 `Content-Range`，在目标位置未下载完时 `wait/notify` 等待，从而**既得到正确时长，又支持拖动进度（Range 请求）**；20s 无新字节则结束响应（`STALL_TIMEOUT_MS`）。

### 5.7 `ImageLoader`

- 内存：`LruCache<String, Bitmap>`，上限 `maxMemory/8`（单位 KB，`sizeOf` 返回 `byteCount/1024`）。
- 磁盘：`cacheDir/images`，key = `MD5(sizedUrl)`，上限 96MB，写入后按 `lastModified` LRU 淘汰。
- `sizedUrl`：仅对 `music.126.net` / `music.163.net` 追加 `param={px}y{px}q75`，避免拉原图。
- http→https 统一升级（targetSdk 34 默认禁明文）。
- 单连接下载一次，边界探测 + 降采样都在内存字节上完成（`inJustDecodeBounds` → `inSampleSize`），不二次请求；解不出来时删掉磁盘文件下次重下。
- `load(iv,url,px)` 用 `iv.tag` 做请求归属校验，避免复用视图时错图；未命中时先清空旧图。

### 5.8 `HistoryStore` / `LikedStore`

- `HistoryStore`：本地最近 50 首不重复歌曲（全部实例），以 `Playlist(id=-1001, history=true, localCover=cover_history)` 的形式作为"私人歌单"参与列表；`mergeCloud()` 在启动时把云端"最近一周排行"歌曲并入（多设备一致性）。
- `LikedStore`：内存 `HashSet<Long>`；`refresh()`（likelist）、`replace()`（横屏一次性替换）、`setLiked()`、`contains()`。桌面小组件与所有红心按钮共用它作为唯一真相。

***

## 6. 播放内核详解

### 6.1 生命周期与状态

```text
ensureStarted / startWithAction
   └─ onCreate：instance=this → 建通知渠道 → 建 MediaSession → startForeground(基础通知)
                 → 注册耳机拔出广播 → API19/20 注册媒体按键 → 消费 pending 队列 → 刷新小组件
   └─ onStartCommand：PLAY / RESUME / PAUSE / PREV / NEXT / STOP / LIKE（队列为空时先 restoreSession）
   └─ onTaskRemoved：用户未主动停止且队列非空 → AlarmManager 1.5s 后以 ACTION_RESUME 拉起自己
   └─ onDestroy：结算打卡 → 保存会话 → 注销广播/媒体按键/焦点 → release MediaPlayer / MediaSession
```

对外状态：`queue`、`index`、`mode`、`playing`、`duration`、`position`、`currentSong`、`fmQueue`；控制：`setQueue`、`togglePlay`、`resume/pause`、`next/prev`、`playAt`、`seekTo`、`cycleMode`、`queueWindow`、`onQueueAppended`、`onFmNeedMoreFailed`。

### 6.2 队列模型：`queue` + `order` + `orderPos`

这是理解播放行为的关键：

- `queue`：**用户可见的原始列表**（顺序即列表顺序），可能是外部传入的 `MutableList` 实例（FM 依赖这一点原地追加）。
- `order`：**真实播放顺序**（`queue` 下标序列）。顺序/FM 模式下是 `0..n-1`；随机模式下是"当前曲 + 其余打乱"，并且 `ensureOrderAhead()` 会在快用完时追加新一轮随机（避免提前消耗完导致无歌可播）。
- `orderPos`：`order` 中的游标；`index` 始终等于 `order[orderPos]`。
- `queueWindow(back, ahead)`：给"播放列表"弹层用，展示的是真实未来顺序（而不是原始列表顺序）。
- `cycleMode()`：顺序→单曲→随机，并重建 `order`（保持当前曲为起点）。

### 6.3 加载链路与竞态控制

```text
playCurrent()
 ├─ ++loadToken（令牌递增，作废所有旧回调）
 ├─ 重置 scrobbled / playedMs / playingSince / duration / lastPosition
 ├─ 释放旧 MediaPlayer（mp=null，post 到主线程 release，避免在回调栈内重入）
 ├─ saveSession() + onSongChanged + notifyState + 异步取 400px 封面给 MediaSession
 └─ loadCurrentSource()
      ├─ AudioCache.cached(id) / cachedAny(id)（preferCached 时）命中 → beginPlayback(file)
      └─ Api.songUrl(id) → AudioCache.stream(url, isCancelled = { token != loadToken })
            ├─ onReady(proxyUrl|localPath) → handler.post → beginPlayback
            └─ onComplete(null) 且尚未起播 → failCurrent()
```

`beginPlayback` 里所有 `MediaPlayer` 回调都先比较 `token != loadToken` 再执行，这是本项目避免"切歌后旧回调污染新状态"的核心手段。

### 6.4 播放记录（听歌打卡）规则

拆成两条上报，避免"最近播放"与"听歌排行"互相污染：

| 时机                      | 上报                                      | 说明                                   |
| ----------------------- | --------------------------------------- | ------------------------------------ |
| `onPrepared` 真正 start 时 | `Api.startPlay(songId)`                 | 进入"最近播放"；被跳过的歌不写                     |
| 起播时                     | 便利 `HistoryStore.record(song)`          | 本地最近 50 首                            |
| 自然播完                    | `Api.finishPlay(songId, totalMs/1000)`  | 计入排行，要求 `playedMs ≥ min(3s, needMs)` |
| 切歌/退出服务                 | `Api.finishPlay(songId, playedMs/1000)` | 要求 `playedMs ≥ min(30s, 时长/2)`       |

`playedMs` 只累计"真正 playing"的时长（`playingSince` 在 `pause/切歌/结束` 时结算），因此频繁切歌、瞬间播完都不会刷高排行（对应 CHANGELOG 3.8.6 的修复）。

### 6.5 失败保护

- `consecutiveFailures`：连续失败达到 `queue.size` 时停止跳歌并 Toast「整队不可播」，避免后台死循环拉流烧流量；任一成功起播即清零。
- `instantCompletionStreak`：两次 `onCompletion` 间隔 < 1.5s 记为"瞬间播完"，连续 2 次直接 `next()` 兜底（针对"对已结束的流 `seekTo(0)` 无效导致秒级重启死循环"）。
- 单曲循环不用"复用旧播放器 + seekTo(0)"，而是 `reloadCurrent()` 重建 `MediaPlayer`（延迟 300ms，避开与下载线程落盘/重命名的竞争）。

### 6.6 私人FM 的队尾协议

FM 队列不设随机（`fmQueue=true` 时 `rebuildOrder` 不做打乱），顺序播放；播到队尾时：

```text
next() 发现 orderPos 到头 && fmQueue && !fmWaitingAppend && fmNeedMore != null
  ├─ fmWaitingAppend = true，启动 10s 超时兜底（fmWaitTimeout）
  └─ fmNeedMore()（= HomeFragment.onFmQueueEnd）
        ├─ 成功：fmSongs.addAll(newBatch) → svc.onQueueAppended(oldSize)
        │        → order 追新下标 → 若在等歌则 advanceSequential() 立即续播
        └─ 失败/未登录/队列已切换：onFmNeedMoreFailed() → 回绕到队首兜底（不停在队尾无声）
```

### 6.7 会话快照与恢复

- `saveSession()`：把整个 `queue` + `index` + `mode` + `cached` + `fm` 序列化进 `Prefs.session`；在 `setQueue`、`playCurrent`、`next/prev`、`pause`、`onQueueAppended` 等时机调用。
- `restoreSession()`：服务被系统回收后由 `ACTION_PLAY/RESUME/PREV/NEXT/onTaskRemoved` 触发，用 `Parser.songSnapshot` 还原队列。
- `stoppedByUser`：只有 `ACTION_STOP`（通知删除/停止）会置位，用于阻止"用户停止后又被闹钟拉活"。

### 6.8 通知 / 媒体会话 / 兼容层

| 能力     | API 19/20                                           | API 21+                                                   | API 26+                                        | API 29+                                                          |
| ------ | --------------------------------------------------- | --------------------------------------------------------- | ---------------------------------------------- | ---------------------------------------------------------------- |
| 通知样式   | 基础通知 + 3 个系统图标按钮                                    | `Notification.MediaStyle` + 自定义图标 + 异步封面                  | 通知渠道 `playback`(IMPORTANCE\_LOW) + 渠道化 Builder | `startForeground(id, n, FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)` |
| 锁屏/耳机键 | `MediaButtonReceiver` 广播 → `startService(ACTION_*)` | `MediaSession`（`onPlay/onPause/onSkip* /onSeekTo/onStop`） | —                                              | —                                                                |
| 前台服务启动 | `startService`                                      | —                                                         | `startForegroundService`                       | —                                                                |

`PlayerService` 通过 `internal fun compatXxx()` 桥接给 `PlayerCompat21`，避免在 API 19 上引用 `android.media.session.*`。

### 6.9 桌面/负一屏小组件

`PlayerWidget.update(ctx)` 是唯一渲染入口（`PlayerCompat` 无关，全版本通用）：

1. 取 `PlayerService.instance?.currentSong`，服务不在时用 `Prefs.session` 还原（`Parser.songSnapshot`）→ 冷启动也能显示上次的歌。
2. 矢量图标**在代码里渲染成位图**再通过 `RemoteViews.setImageViewBitmap` 下发（API 19/20 的桌面进程不认识 VectorDrawable）；图标按 `res-px-color` 缓存。
3. 背景：`CoverPalette.extract` 取色 → `LinearGradient`（左上亮、右下暗）圆角位图，像素上限 `MAX_GRADIENT_PIXELS=80000` 控制 Binder 事务体积。
4. 封面与背景**必须同批下发**（否则桌面会保留上一首封面），命中缓存时也一起推送（`partiallyUpdateAppWidget`）。
5. 点击：根 → `PlayerActivity`；四个按钮 → `PendingIntent.getBroadcast(PlayerWidgetProvider)` → `PlayerService.startWithAction`（API 26+ 走 `startForegroundService`，避开后台限制）。

### 6.10 音频焦点 / WakeLock / 耳机拔出

- 焦点监听必须是**单例 lambda**（`focusListener`）：若每次请求都传新 lambda，切歌时旧 lambda 收到 `LOSS_TRANSIENT` 会把刚 start 的新播放器立即 pause。
- `AUDIOFOCUS_LOSS / LOSS_TRANSIENT` → `pause()` 并置 `pausedForFocus`（记住"被外界打断"）；`AUDIOFOCUS_GAIN` → 若该标记仍在则自动 `resume()`；用户主动暂停/耳机拔出会清零标记（3.8.27 起）。
- `resume()` 会先重新申请焦点，未获得（通话中等）则不强行出声（3.8.27 起）。
- `PARTIAL_WAKE_LOCK`（`LiteMusic:Playback`，6 小时上限，非引用计数）在起播时申请、暂停/销毁时释放。
- `ACTION_AUDIO_BECOMING_NOISY` → `pause()`。

***

## 7. UI 层详解

### 7.1 布局策略：两套交互

| 维度     | 竖屏                                                         | 横屏                                                         |
| ------ | ---------------------------------------------------------- | ---------------------------------------------------------- |
| 导航     | 底部 M3 Navigation Bar（无文字，64dp，指示 pill 64×32）               | 左侧 Navigation Rail（带文字，垂直居中）                               |
| 页面滑动方向 | ViewPager2 水平                                              | ViewPager2 **垂直**                                          |
| 首页     | 单 RecyclerView（头部 = 每日推荐 + 私人FM 堆叠 + 分类按钮弹窗 + 歌单网格 + 加载更多） | AppBarLayout 折叠头部 + 分类条吸顶 + ViewPager2（每分类独立 RecyclerView） |
| 我的     | 头部 + 单分类内容（弹窗切换：歌单/专辑/艺人/历史/排行）                            | 账号栏 + 我喜欢的音乐大卡片（含 8 首网格）+ 五分类 pager                        |
| 播放页    | 封面↔歌词二选一（淡入淡出 + 控制区下滑收缩）                                   | 封面 + 歌词 + 控制三栏同屏（封面卡片堆叠切换）                                 |
| 歌曲行    | 歌名+歌手+专辑合并                                                 | 独立专辑列（双击专辑列→专辑，双击其余→歌手）                                    |
| 迷你播放条  | 整行悬浮                                                       | 按内容收窄、贴右下                                                  |

### 7.2 `MainActivity`：外壳与指示器

- `ViewPager2(fragment_container)` + `offscreenPageLimit=2`（三页常驻，保留滚动位置与已加载数据）；`isUserInputEnabled=false`（页面不响应滑动，只能通过底栏拖拽/点击切换）。
- `NavDragLayout` 负责把底栏上的横向（竖屏）/纵向（横屏）拖拽转成 `ViewPager2.fakeDragBy()`，`spacing`（页签间距）与 `pagerSize` 换算比例让指示器"跟手"。
- 吸附策略（**解决"松手甩到更远页"**）：松手后先连续 120ms `fakeDragBy(0f)` 把 FakeDrag 内部速度归零，再 `endFakeDrag()` 并 `setCurrentItem(nearest, true)`。
- 指示器动画：拖拽时放大到 `1+NAV_SCALE`；点击时在位移前半程放大、后半程复原（`sin(π·p)` 对称曲线）；IDLE 时 `animate().scaleX/Y(1f)` 归位。
- 点按反馈是"另一层更淡的指示 pill"（`tab_indicator_hint`，alpha 0→0.4→0），而非涟漪（对应产品要求"去掉底栏涟漪"）。
- 启动时：申请 `POST_NOTIFICATIONS`（API 33+）；`Api.verifyLogin` 校验登录态，失效则 `clearLogin + recreate`；有效则刷新红心并把云端排行并入本地历史。

### 7.3 `HomeFragment`

- 分类模型 `Category(label, kind, tag)`：`ALL / RECOMMEND / TOPLISTS / TAG`，共 10 项（全部、推荐、官方、排行榜、欧美、流行、摇滚、电子、说唱、ACG）。
- 竖屏：`GridLayoutManager(spanCount = widthDp/180 ≥ 2)`，头部与"加载更多"独占整行；分页用 `Api.playlistByCat(cat, 24, offset)`。
- 横屏：`AppBarLayout` + `CatPagerAdapter`（每分类一个独立 RecyclerView + `CatPageAdapter`，各自 `items/offset/more/loading/loaded`）。
- **点按切页要先折叠头部**（`collapseThenScroll` → AppBar 完全收起 → `startPageScroll` 用手写缓动驱动内部 RecyclerView 位移，固定 300–640ms），与「我的」音乐库完全同款；动画期间 `transitionActive` 抑制途经页取数。
- 上述交互自 3.8.29 起统一由 `TabStripController` 承载（首页与「我的」共用），页面只通过 `onBeforeSelect / onPageSelected / onSettled / onSelectCurrent` 四个回调接入自己的取数与刷新策略。
- 私人FM 卡片：`FmColorCache` + `ValueAnimator(ArgbEvaluator)` 做背景渐变切换；`bindFmCover` 用 `fmCover.tag` 做"同封面只加载一次"。
- FM 取数策略（`fetchFmSongs` / `ensureFmAhead` / `trimFmWindow` / `onFmQueueEnd`）：`radio/get` 是无参数有状态接口，**每次只能消费一批**，靠 `startplay` 上报让服务端滚动推荐池；客户端只做 5s 最小间隔节流，不做本地去重。
- FM **滑动窗口**（3.8.27 起）：当前歌曲之前保留最近 20 首已听歌曲、之后至少 8 首待播；每首起播后若未来不足 8 首则补一批，随后把更早的已听歌曲从队首裁掉，并调用 `PlayerService.onQueueTrimmed()` 同步服务端下标与播放顺序。队列与会话快照因此保持固定长度。

### 7.4 `MineFragment`

- 竖屏：行模型 `Row(type, ...)`，`type` = 头部/分区标题/条目/提示/排行筛选/排行行/分割线/新建歌单/历史歌曲；由 `MineAdapter` 渲染。
- 横屏：`LibraryPagerAdapter`（5 个独立 RecyclerView）+ `LibPageAdapter`（每页一个行列表）；`PlaylistGroupDivider` 在"自建/收藏"交界画竖分割线。
- 分类条（`library_tabs`）：五个 TextView 等宽，`TabStrip.activation()` 计算点亮程度做颜色渐变；`fakeDrag` 跟手；点击先折叠大卡片再滚动。
- 数据来源：`Api.userPlaylist`（拆出 `specialType==5` 的"我喜欢的音乐"）、`Api.albumSublist`、`Api.followedArtists`、`Api.playRecord(0/1)`、`HistoryStore.songs()`、`Api.playlistDetail(likedId)`。
- 行交互：`attachSongRowClicks`（`GestureDetector`）单击整队播放、双击专辑列/歌手；红心 `bindLike` 用"最新状态取反 + 行复用校验"。

### 7.5 `SearchFragment`

- `Scope(ALL/LIKED/PLAYLISTS/ALBUMS)` × `Type(SONG/PLAYLIST/ALBUM/ARTIST)` 二维筛选；收藏范围搜索走"本地过滤"（`likelist`+`songDetail(≤300)`、`userPlaylist`、`albumSublist`）。
- `requestToken` 递增作废旧请求（切筛选/清空时 `requestToken++`），是这一页唯一的竞态防护。
- 搜索历史：Chip 横向排列，点击回填并搜索，长按删除。
- `SearchRootLayout` 在搜索框外抬手时收键盘（只观察不拦截）；`alignSearchHint` 把提示文字对齐到输入光标位置。

### 7.6 `PlayerActivity`（最复杂的页面）

模块划分：

1. **封面 ↔ 歌词双态（竖屏）**：`animateShowLyrics` / `animateHideLyrics` 用 380ms `emphasizedDecelerate` 同时驱动：封面 alpha、歌词 alpha、作者行高度/边距、控制区高度与 `translationY`（让控制区平滑贴到底部）。`PlayerContentLayout` 保证"封面+控制区"作为整体垂直居中。
2. **切歌动画**：
   - 竖屏：新封面从右侧滑入、旧封面同向左滑出（上一首反向），并可从"跟手拖动位置"继续（`coverDragOffsetX`）。
   - 横屏：卡片堆叠（下一首：旧卡抽向右下淡出、新卡延迟 40% 从 0.88 弹性弹起；上一首：新卡从右下飞回、旧卡下沉淡出），时长/比例常量集中在 `companion object`。
3. **歌词渲染**：`buildLyricRows` 直接 `addView` 构建（行=原文+译文两个 TextView）；高亮：缩放 0.95↔1.05、alpha 0.28↔0.98、颜色 `ArgbEvaluator` 过渡，350ms `cubic-bezier(0.25,0.46,0.45,0.94)`（与官方 `lyrics.vue` 对齐）；`scrollToLine` 让当前行居中并夹在 `[0, maxScroll]`，时长由 `LyricMotion.scrollDuration()` 计算（300–640ms）。
4. **封面取色链路**：`updateCoverAccent` → `ImageLoader.bitmap(url, 600)`（与封面共用缓存）→ 后台线程 `extractCoverColor`（每 4 像素采样）→ `CoverPalette.extractAccent` → `ensureForegroundContrast`（与 `colorSurface` 对比度 ≥ 4.5）→ 应用到进度条 `setTag(tag_custom_indicator)` + `setIndicatorColor` + 当前歌词行；`themeInjector` 检测到该 tag 时不会再改回主题色。
5. **进度条**：透明触摸层 `seek_touch` 实时预览（拖动时 `userSeeking=true` 阻止回调覆盖），松手 `seekTo()`；平时用 500ms `ValueAnimator` 线性补间，避免"一节一节"。
6. **翻译/注音**：`Prefs.auxMode`（0/1/2）；非日语歌点"译"直接开关中文翻译，日语歌弹三选一（不显示/中文/平假名）。
7. **其他**：长按封面下载封面（API 29+ 走 MediaStore，低版本走 `WRITE_EXTERNAL_STORAGE`）；加号加入自建歌单（可先新建）；播放列表弹层（`queueWindow(1, 8)`）；模式切换；红心。

### 7.7 其他页面

- `PlaylistActivity`：一个页面承载 4 种类型（歌单 `0` / 每日推荐 `1` / 我喜欢的 `2` / 专辑 `3`）；自建且未收藏可长按移除歌曲；"我喜欢的音乐"长按移除即取消收藏，行尾显示时长而非红心；专辑页用"收藏专辑列表"二次校正收藏态（`syncAlbumSubState`），避免要点两次。
- `ArtistActivity`：竖屏（顶栏 + 分类按钮：热门 12 首 / 所有专辑 / EP 和单曲）；横屏（`AppBarLayout` + 头像 morph：随折叠进度缩到 32dp 并平移到顶栏槽位，信息区前半程淡出、小标题后半程滑入；同时可见）。
- `CachedSongsActivity`：读 `.meta` 列离线歌曲；无 meta 的老缓存按 id 批量补查并回写；播放走 `playCached`（`preferCached=true`）。
- `SettingsActivity`：账号卡（含退出登录）、外观、主题色、音质、歌词字号、缓存上限、已缓存歌曲、清除缓存、防熄屏、播放页全屏、关于。
- `LoginActivity`：扫码（ZXing 生成 512×512，2s 轮询 800/801/802/803）+ 手机号（国家码、60s 倒计时、先匿名注册再 weapi 登录）。
- `AboutActivity`：读 GitHub Releases latest，`isNewer` 逐段比较版本号，命中则 `DownloadManager` 下载并拉起安装。

### 7.8 自定义 View / 控件

| 控件                     | 作用        | 关键实现                                                               |
| ---------------------- | --------- | ------------------------------------------------------------------ |
| `PlayerContentLayout`  | 竖屏播放页容器   | 先量控制区，再给封面正方形（受剩余高度约束），"封面+控制区"整体居中；封面 GONE 时控制区贴底                 |
| `NavDragLayout`        | 底栏拖拽容器    | 超过 `touchSlop` 才接管；`onDragStart/onDrag/onDragEnd` 回调交给宿主           |
| `SearchRootLayout`     | 搜索页根布局    | `dispatchTouchEvent` 里判断抬手点是否在搜索框外 → 收键盘，不拦截事件                     |
| `CenteredRippleLayout` | 导航项       | 重写 `drawableHotspotChanged` 强制涟漪圆心为视图中心                            |
| `LoadingBar`           | M3 不确定进度条 | `postOnAnimation` 逐帧自绘，段长随 `sin(πt)` 变化；不依赖系统动画时长设置                |
| `MiniProgressRing`     | 迷你播放器环形进度 | 2dp 描边 + 14° 缺口；`setProgress(animated)` 450ms 线性补间                 |
| `LongPressDelete`      | 长按进度删除    | `ViewOverlay` 上叠加半透明主题色矩形（自左向右生长）+ `PopupWindow` 提示；抬手/滚动取消；长按起手震动 |
| `TabStrip`             | 分类条计算     | `activation()` 返回点亮程度（指示条前沿碰边界=0，中心重合=1），`blend()` 混色              |

***

## 8. 主题与视觉体系

三层结构：

1. **XML 层（静态）**：`Theme.LiteMusic.Base` 继承 `Theme.Material3.DayNight.NoActionBar`，显式声明全部 M3 颜色角色（= `values/colors.xml` 与 `values-night/colors.xml`）；`windowBackground = colorSurface`；统一 `m3_fade_through` Activity 转场；形状令牌 `ShapeAppearance.Lite.Rounded8/12/16/Circle`；API 分级覆盖 `values-v21/v23/v27/themes.xml`（系统栏）。
2. **运行时主题色（动态）**：`ThemeAccent` 以用户 `#RRGGBB` 为 seed，推导 `container = blend(accent, surface, 0.72)`、`onAccent/onContainer`（按亮度选黑/白），并针对 `MaterialSwitch / LinearProgressIndicator / LoadingBar / MiniProgressRing / Chip / CheckedTextView(自绘 AccentRadio) / MaterialButton(描边/填充/文本三种) / TextInputLayout / EditText(光标+选区+手柄) / TextView(命中主题色时替换) / MaterialCardView / ImageView(tint)` 逐一着色；`applyDialog` 专门处理对话框独立窗口。
3. **自动注入（`ThemeInjector`）**：`App` 注册 `ActivityLifecycleCallbacks`，每个 Activity 创建时整树 `scan`，为每个 View 挂 `OnAttachStateChangeListener`，为每个 ViewGroup 挂 `OnHierarchyChangeListener`（新子树递归扫描）；按 `tag_theme_accent` 去重，同一主题下每个控件只着色一次。**目的**：新增控件（含 `addView` 动态创建的）不再需要手动调用着色。

配套的取色体系 `CoverPalette`：`extract()`（私人FM/小组件背景，面积+饱和度加权，近灰封面落中性深灰，并保证白字对比度 ≥3）、`extractAccent()`（播放页强调色，面积占比降到 2%、按 饱和度²×面积 打分）、`ensureForegroundContrast()`（按背景明暗提亮/压暗到 ≥4.5:1）、`gradientColors()`（左上 +18% 白、右下 +16% 黑）。

M3 动效常量（多处复用）：`emphasizedDecelerate = cubic-bezier(0.05, 0.7, 0.1, 1)`、`emphasizedAccelerate = cubic-bezier(0.3, 0, 0.8, 0.15)`、歌词过渡 `cubic-bezier(0.25, 0.46, 0.45, 0.94)`。

***

## 9. 关键数据流（时序）

### 9.1 点击歌曲播放

```text
SongAdapter.onSingleTap → onClick(index)
  → PlayerService.play(ctx, songs, index)
      ├─ instance != null → setQueue(songs, index)
      └─ instance == null → pending = songs to index + ensureStarted()
  → setQueue：结算上一首打卡 → queue/order 重建 → saveSession → playCurrent()
  → playCurrent：++loadToken → onSongChanged(UI) → notifyState(通知/小组件) → loadCurrentSource()
  → AudioCache 命中 ? beginPlayback(本地文件)
                   : Api.songUrl → AudioCache.stream → onReady → beginPlayback(回环代理地址)
  → MediaPlayer.onPrepared：请求音频焦点 → start → WakeLock → Api.startPlay + HistoryStore.record
                            → notifyState + startTicker(500ms 进度回调)
```

### 9.2 收藏/取消收藏

```text
UI(红心/小组件) → Api.like(id, like) → ApiClient.getPreferLinux("radio/like")
   ├─ linuxapi 成功 → cb(success)
   ├─ linuxapi 失败 → eapi 重试 → 仍失败 → weapi 重试
   └─ 成功 → LikedStore.setLiked() → PlayerWidget.update() → 刷新按钮图标/Toast
```

### 9.3 登录（扫码）

```text
LoginActivity.onCreate → ApiClient.warmSession()
 → Api.qrKey（eapi login/qrcode/unikey，type=3）→ ZXing 生成二维码
 → 每 2s Api.qrCheck（eapi login/qrcode/client/login）
      ├─ 801 待扫码 / 802 待确认 / 800 过期（可点击刷新）
      └─ 803 成功：captureCookies 已写入 MUSIC_U → Api.account() 自愈 userId/昵称 → saveAccount → afterLogin()
 → finish()；MainActivity / MineFragment onResume 重新拉数据
```

### 9.4 缓存淘汰

```text
下载完成 → trim(keep = 刚完成文件)
  total = Σ文件长度 - keep长度
  按 lastModified 倒序遍历，超过 Prefs.cacheMB 就从最旧删（跳过 keep 与其 meta）
设置页改上限 → AudioCache.applyLimit(currentSongId)
清除缓存 → clearAll(keepId = 当前播放 id)
```

***

## 10. 编码规范与代码约定

**架构与分层**

1. 页面/控件不直接调用 `ApiClient` 或拼 URL，业务语义一律进 `Api`。
2. 平台版本差异一律封装进 `PlayerCompat21/26/29`，业务代码只做 `SDK_INT` 分派；`proguard-rules.pro` 必须保留这些类。
3. 单例统一用 `object`，需要上下文的一律 `init(ctx)`（`App.onCreate` 顺序：`Prefs → AudioCache → ImageLoader → HistoryStore`）。
4. 跨页面通信只用 `PlayerService.instance` + `Listener`，没有 EventBus/LiveData。

**回调与线程**

5. 所有网络/异步入口统一 `(Result<T>) -> Unit`；`ApiClient` 保证回调在主线程。
6. 页面回调第一行几乎都做 `if (!isAdded) return@xxx` / `if (isFinishing || isDestroyed) return`。
7. 涉及"最后一次请求才有效"的场景用**递增 token**（`requestToken`、`loadToken`、`coverAccentToken`、`coverSwapToken`、`pageScrollToken`）。
8. 长耗时操作（磁盘扫描、图片解码、取色、下载）一律离开主线程；主线程只做 View 与状态机。

**UI**

9. 横竖屏是两套实现：`layout/` ↔ `layout-land/`，命名保持一致（`item_song.xml` / `layout-land/item_song.xml`）；代码用 `isLandscape` 分支，横屏专属控件用 `findViewById` 返回 null 做兼容（如 `album_column`）。
10. 资源命名：`ic_*`（矢量图标）、`bg_*`（背景/遮罩）、`item_*`（列表项）、`activity_*`/`fragment_*`（页面）、`md_*`（M3 颜色角色）。
11. 颜色不在 XML 写死自定义色，统一交给 `ThemeAccent`/`ThemeInjector`；对话框必须额外 `ThemeAccent.applyDialog()`（独立窗口不经过页面注入）。
12. 动画时长/曲线用常量集中在 `companion object`（如播放页 `LYRIC_ANIM_MS`、`DECK_NEXT_MS`），曲线统一 M3 emphasized。
13. 列表适配器普遍 `setHasFixedSize(true)` + `itemAnimator = null` + 固定 `setItemViewCacheSize`（低配设备流畅度优先）。
14. 列表项手势统一 `GestureDetector`：单击播放、双击分区域（专辑列/歌手）、长按走 `LongPressDelete`；`setOnClickListener { }` 占位以保证可点击。

**注释与文档**

15. 注释写"为什么"而不是"做什么"，且大量记录**历史 bug 与对齐依据**（如"官方 lyrics.vue 的 transition"、"FakeDrag 速度未归零会甩页"、"RSA 必须 NoPadding"），是本项目最有价值的隐性知识。
16. `CHANGELOG.md` 按版本记录"修复/调整"及原因，可作为回归测试清单。
17. 纯逻辑抽成可单测对象：`CoverPalette`、`LyricMotion`、`TabStrip`（`app/src/test` 有 `CoverPaletteTest`、`LyricMotionTest`）。

**发布约定**

18. 每次改动版本号 +0.01；构建产物重命名为 `yesplaymusic-vX.X.X-debug.apk` 放在 `YesPlayMusic-Android/` 根目录（仓库内已保留 3.8.9\~3.8.26 的 APK）。
19. 交互与视觉遵循 Material Design 3。

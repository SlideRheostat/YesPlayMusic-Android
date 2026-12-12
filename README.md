# 写在前面
本人只是一个无能的高中生，近期沉迷vibe coding，想要一个小而美的移动端听歌软件，看到yesplaymusic开源（[https://github.com/qier222/YesPlayMusic](https://github.com/qier222/YesPlayMusic)）但是只有电脑端，遂让AI以它为参考，生成了手机应用，同时融入了自己对UI设计的喜好和理解。
本项目由 deepseek-V4.1-Flash 和 Qwen3.8-Flash 共同制作和编译，希望大家喜欢，也欢迎批评和指正。
### 与yesplaymusic不同之处
- 本项目基于Kotlin实现，不依赖 WebView，
- 本项目使用Material Design 3主题与动效，同时融入我自己的好恶，个人认为UI还算优雅
- 目前适配了Android 4.4及以上的移动设备

接下来看一下AI写的README.md吧

# YesPlayMusic Mobile

一个基于 Kotlin + Material Design 3 的原生 Android 网易云音乐客户端。

项目以 YesPlayMusic 的产品形态为参考，使用原生 Android 重新实现，不依赖 WebView。整体定位是**轻量、低依赖、兼容低版本设备**：`minSdk 19`，核心网络、图片加载、音频缓存、歌词渲染均为vibe coding实现。

> 本项目仅用于学习与个人使用，与网易云音乐官方无关。接口可能随官方调整而失效，请勿用于商业用途。

---

## 功能特性

### 音乐发现
- 首页个性化推荐歌单
- 歌单广场分页加载
- 每日推荐歌曲
- 搜索单曲、歌单、专辑、艺人
- 搜索范围筛选：全站 / 我喜欢的音乐 / 收藏的歌单 / 收藏的专辑
- 歌单详情、专辑详情、艺人主页
- 艺人关注 / 取消关注（横竖屏统一的空心/实心状态按钮）
- 艺人页分类：热门歌曲（12 首）、所有专辑、EP 和单曲；横屏头部滚动时头像缩小滑入顶栏
- 歌单、专辑收藏 / 取消收藏

### 播放
- 后台播放服务 + 前台通知
- 顺序播放 / 单曲循环 / 随机播放
- 上一首、下一首、进度拖动
- 锁屏媒体控制（API 21+）；通知栏三键与耳机按键（API 19+）
- 耳机拔出自动暂停
- 音频焦点管理
- 播放失败自动跳过，连续失败保护
- 边下边播：先缓存约 20 秒即可起播，剩余部分后台下载，完成后校验并落盘（本地回环代理支持拖动进度）
- 音频磁盘缓存，按音质分键，LRU 淘汰
- 桌面 / 负一屏播放器小组件：圆角封面、歌名歌手、上一首/播放暂停/下一首/喜欢；卡片背景按封面取色生成圆角渐变（与私人 FM 同一算法）

### 歌词
- LRC 解析，支持一行多时间标签
- 中文翻译 / 日语罗马音转平假名注音（二选一显示）
- 当前行高亮、自动滚动；高亮缩放 0.95→1.05，原文与译文同亮度，350ms 缓动与官方 `src/views/lyrics.vue` 对齐
- 当前歌词行与播放进度条使用**歌曲封面主色**（随切歌更新，取不到时回落主题色），并按明暗模式自动提亮/压暗保证可读性；切换行时颜色渐变过渡，翻译/注音同步强调
- 竖屏点封面切换歌词：歌词淡入、封面淡出，仅作者行收起（歌名保留），控制区收缩并平滑滑到屏幕底部，点击歌词空白处反向恢复；“译”按钮随动画淡入淡出
- 竖屏切歌：新封面从屏幕右侧外左滑进入、旧封面同向滑出屏幕，上一首时整体反向；封面上左滑切下一首、右滑切上一首
- 横屏切歌：封面绕右侧圆心旋转进入，全程完整显示，显示区域允许超出原封面范围；控制区始终在顶层
- 横屏时封面、歌词、控制同屏显示

### 账号
- 网易云 App 扫码登录
- 反向扫码授权：已登录设备扫描其它设备上的登录二维码，为对方授权登录（对照官方 `login/qrcode/server/login`，type=1）
- 手机号 + 短信验证码登录（国家/地区代码、60 秒倒计时，与扫码登录可切换）
- 登录态、Cookie、用户资料持久化
- 红心歌曲同步

### 外观与交互
- Material Design 3 主题与动效
- 自定义主题色由 `ThemeInjector` 全局自动注入：XML 控件与动态 `addView` 的控件在挂接时自动着色，新控件无需手动调用
- 跟随系统 / 浅色 / 深色模式
- 竖屏 Navigation Bar，横屏 Navigation Rail
- 横屏「我的」音乐库布局：账号栏 + 我喜欢的音乐卡片 + 两列歌曲网格 + 歌单/专辑/艺人/历史/排行切换条（点击或拖拽切换，内容与指示条同步跟手滚动，点击后吸顶）
- 竖屏「我的」音乐库：分类选择器与设置图标同一行，弹窗切换歌单/专辑/艺人/历史/排行
- 历史记录：音乐库中的独立分类「历史」，展示最近 50 首不重复歌曲，行内带专辑（横屏）与收藏爱心，点击整队播放
- 搜索历史：最近 50 个关键词以横向小按钮展示，点击可再次搜索
- 「我喜欢的音乐」与「每日推荐」使用第一首歌的封面
- 横屏「我的」卡片网格列数与首页一致，随屏幕宽度自适应
- 听歌排行：最近一周 / 所有时间，显示播放次数，可直接按排行播放；横屏带独立专辑列
- 听歌打卡：起播同步「最近播放」，真实收听到足够时长后才计入「听歌排行」，瞬间播完与频繁切歌不再刷高排行
- 迷你播放器：竖屏整行悬浮，横屏按内容收窄并靠右
- 横屏长按歌名区域进入艺人选择，长按专辑列进入专辑
- 播放页歌名/歌手名过长时可左右滑动查看，不再省略号截断

### 设置
- 外观模式
- 音质：标准 128Kbps / 高 320Kbps / 无损 FLAC（切换后从下一首歌曲生效）
- 歌词字号
- 歌曲缓存上限（仅统计音频缓存，不含图片缓存）
- 清除歌曲缓存（正在播放的歌曲会保留）

---

## 技术栈

| 类型 | 方案 |
|---|---|
| 语言 | Kotlin |
| 构建 | Gradle Kotlin DSL + Android Gradle Plugin 9.4.1 |
| 最低版本 | Android 4.4（API 19） |
| 目标版本 | Android 14（API 34） |
| 编译版本 | Android 16（API 36） |
| UI | XML 布局 + Material Components 1.12 |
| 主题 | Material Design 3（DayNight） |
| 网络 | `HttpURLConnection` + `org.json` |
| 播放 | `MediaPlayer` + `MediaSession` + `AudioManager` |
| 图片 | 自研 `ImageLoader`（内存 LruCache + 磁盘缓存） |
| 音频缓存 | 自研 `AudioCache`（磁盘 LRU） |
| 持久化 | `SharedPreferences` |
| 二维码 | ZXing Core |

主要依赖：

```kotlin
androidx.core:core:1.13.1
androidx.appcompat:appcompat:1.6.1
com.google.android.material:material:1.12.0
androidx.constraintlayout:constraintlayout:2.1.4
androidx.recyclerview:recyclerview:1.3.2
androidx.viewpager2:viewpager2:1.0.0
com.google.zxing:core:3.5.3
```

依赖版本为兼容 `minSdk 19` 特意选择，未使用 OkHttp、Retrofit、Glide、Coil、Room、Coroutines 或依赖注入框架。

---

## 项目结构

```text
YesPlayMusic-Android/
├── app/
│   ├── build.gradle.kts
│   └── src/main/
│       ├── AndroidManifest.xml
│       ├── java/com/litemusic/
│       │   ├── App.kt                 应用入口与主题初始化
│       │   ├── Api.kt                 业务接口门面
│       │   ├── ApiClient.kt           网络传输、多通道与 Cookie 会话
│       │   ├── Eapi.kt                 eapi 加密
│       │   ├── Weapi.kt                weapi 加密
│       │   ├── Prefs.kt               登录态与设置持久化
│       │   ├── Models.kt              Song / Playlist / LyricLine / Parser
│       │   ├── AudioCache.kt          音频磁盘缓存
│       │   ├── ImageLoader.kt         图片内存 + 磁盘缓存
│       │   ├── LrcParser.kt           LRC 歌词解析
│       │   ├── Kana.kt                罗马音转平假名
│       │   ├── player/
│       │   │   ├── PlayerService.kt   播放服务、队列、通知、媒体会话
│       │   │   ├── PlayerWidget.kt     桌面小组件 RemoteViews 渲染
│       │   │   ├── PlayerWidgetProvider.kt 小组件广播与刷新
│       │   │   ├── PlayerCompat21.kt  API 21+ 专属实现隔离
│       │   │   ├── PlayerCompat26.kt  API 26+ 通知渠道/前台服务隔离
│       │   │   ├── PlayerCompat29.kt  API 29+ 前台服务类型隔离
│       │   │   └── MediaButtonReceiver.kt  API 19/20 媒体按键转发
│       │   └── ui/
│       │       ├── MainActivity.kt
│       │       ├── HomeFragment.kt
│       │       ├── SearchFragment.kt
│       │       ├── MineFragment.kt
│       │       ├── PlayerActivity.kt
│       │       ├── PlayerContentLayout.kt 竖屏封面/控制区垂直居中
│       │       ├── PlaylistActivity.kt
│       │       ├── ArtistActivity.kt
│       │       ├── LoginActivity.kt
│       │       ├── SettingsActivity.kt
│       │       ├── CachedSongsActivity.kt
│       │       ├── HistoryActivity.kt
│       │       ├── AboutActivity.kt
│       │       ├── SongAdapter.kt
│       │       ├── LikedStore.kt
│       │       ├── MiniPlayerController.kt
│       │       ├── ThemeAccent.kt      运行时主题色着色
│       │       ├── TabStrip.kt         分类条指示器的纯计算
│       │       ├── MiniProgressRing.kt
│       │       └── CenteredRippleLayout.kt
│       └── res/
│           ├── layout/                竖屏布局
│           ├── layout-land/           横屏布局
│           ├── xml/player_widget_info.xml 小组件声明
│           ├── values/                M3 浅色主题
│           ├── values-night/          M3 深色主题
│           ├── drawable/
│           └── anim/
├── build.gradle.kts
├── settings.gradle.kts
├── gradle.properties
└── README.md
```

---

## 架构说明

项目采用轻量分层结构，没有引入额外架构框架：

```text
UI 层
  Activity / Fragment / RecyclerView Adapter / 自定义 View
        │
        ├── 业务接口 ──── Api.kt ──── ApiClient.kt ──── Eapi / Weapi / linuxapi
        │                                      │
        │                                      └── Parser ──── Song / Playlist
        │
        └── 播放控制 ──── PlayerService ──── MediaPlayer / MediaSession
                              │
                              ├── AudioCache
                              └── ImageLoader
持久化
  Prefs（SharedPreferences）
```

### 网络通道

| 通道 | 用途 |
|---|---|
| eapi | 常规业务接口、搜索、播放地址、部分写操作 |
| weapi | 手机号登录、匿名注册、关注艺人、收藏/歌单写操作与回退 |
| linuxapi | 敏感写操作的最终兜底 |

`ApiClient` 统一处理加密、Cookie、登录态、风控错误与会话恢复；weapi 的 RSA 使用官方同款**无填充**模式。

### 播放数据流

```text
用户点击歌曲
  → PlayerService.play()
  → 建立队列与当前索引
  → 命中 AudioCache 则本地播放
  → 否则 Api.songUrl() 获取地址
  → AudioCache.fetch() 下载到磁盘
  → MediaPlayer 播放
  → Listener 回调 UI / 更新通知与 MediaSession
```

### 缓存策略

- 音频：`filesDir/audio`（不用系统会自动回收的 `cacheDir`），文件名为 `歌曲ID-音质.aud`，按体积上限 LRU 淘汰；单曲体积大于上限时保留当前播放文件，缓存可临时超出上限一首歌；升级后自动迁移旧目录缓存
- 图片内存：`LruCache`，约为最大堆的 1/8
- 图片磁盘：`cacheDir/images`，键为 URL 的 MD5，上限 96MB
- 歌词：内存 LRU，最多 50 首

---

## 构建

### 环境要求

- Android Studio
- JDK 17 或更高版本
- Android SDK 36
- Gradle 9.9.0（仓库包含 Gradle Wrapper）

### 配置 SDK

在 `YesPlayMusic-Android/local.properties` 中配置：

```properties
sdk.dir=C\:\\Users\\<用户名>\\AppData\\Local\\Android\\Sdk
```

### 构建 Debug APK

使用 Android Studio 打开 `YesPlayMusic-Android` 目录，或使用仓库自带的 Wrapper：

```bash
./gradlew :app:assembleDebug
```

输出文件：

```text
app/build/outputs/apk/debug/app-debug.apk
```

### 版本信息

- `versionName`: 3.8.34
- `versionCode`: 176
- `applicationId`: `com.yesplaymusic.mobile`
- 源码 namespace: `com.litemusic`

---

## 使用说明

1. 安装并打开应用。
2. 在“我的”页点击登录。
3. 使用网易云音乐 App 扫描二维码，或切换到“手机号登录”输入手机号与短信验证码。
4. 登录后可同步红心歌曲、收藏歌单、收藏专辑和关注艺人。

未登录状态下仍可浏览推荐内容与搜索，但 VIP / 付费歌曲可能无法播放。

---

## 已知限制

- 项目依赖网易云音乐非公开接口，接口变更或风控可能导致部分功能失效。
- VIP、付费或下架歌曲可能无法播放。
- 项目未包含单元测试与仪器测试。
- 仓库不提交 APK 与构建产物，APK 建议通过 GitHub Releases 分发。
- `minSdk 19` 限制了部分依赖版本与系统媒体 API 的使用，相关兼容逻辑集中在 `PlayerCompat21/26/29` 与 `MediaButtonReceiver`；API 19/20 无系统 MediaSession，锁屏媒体面板不可用，但通知栏三键与耳机按键仍可控制播放。

---

## 免责声明

本项目为个人学习项目，与网易云音乐官方无任何关联。项目不提供音乐内容，所有内容版权归原权利方所有。请遵守相关服务条款与版权规定。



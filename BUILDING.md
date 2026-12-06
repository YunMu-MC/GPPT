# 构建说明

本仓库是 Winlator 的定制分支，应用包名 `com.ugcc.gpt`，Java 命名空间仍沿用 `com.winlator`。
目标是在 Android 上通过 Wine + box64 运行 `Prison Architect64.exe`（Prison Architect 64 位）。
`PA64.exe` 只是运行时别名：`GameProvisioner` 会在游戏目录里建一个同名符号链接，
真正的启动入口（也是 `GameProvisioner.GAME_EXE` 校验的文件名）是 `Prison Architect64.exe`。

## 环境

| 项目 | 版本 |
| --- | --- |
| JDK | 17 |
| Android SDK | compileSdk 35 / buildTools 35.0.0 |
| Gradle | 8.12（`gradle/wrapper/gradle-wrapper.properties` 里就是这个版本，直接用仓库自带 `gradlew`） |
| NDK | 24.0.8215888（`app/src/main/cpp` 与 `jniLibs`） |
| CMake | 3.22.1 |

`local.properties` 不进版本库，clone 后自己创建：

```properties
sdk.dir=/path/to/android-sdk
```

## 缺失资源

### 已经在库里的

- `app/src/main/assets/rootfs-*.tzst`：Wine rootfs，1535 个分片，共约 99 MB。
  **必须保留**，解压后是完整的 Wine 运行环境。分片是独立的 zstd 帧，
  拼接后再解压只能拿到第一个条目，处理时请逐片解压。

- `app/src/main/assets/{box64,dxwrapper,graphics_driver,wincomponents}/`
  ：box64、DXVK、Turnip/Zink/VirGL、Wine 组件等预置二进制。

### 需要自己补的

`app/src/main/assets/prisonarchitect/` **不在版本库内**，因为其中的
`main.dat`（156.7 MB）和 `sounds.dat`（136.6 MB）超过 GitHub 单文件 100 MB 限制。

需要放入以下文件才能构建出可运行的包：

```
app/src/main/assets/prisonarchitect/
├── Prison Architect64.exe   # 真正的启动入口，GameProvisioner.GAME_EXE 校验的就是它
│                            # （PA64.exe 只是运行时符号链接，不要只放 PA64.exe）
├── main.dat
├── sounds.dat
├── prisons.dat
├── collectables.dat
├── Galaxy.dll
├── Galaxy64.dll
└── pops_api.dll
```

缺 `Prison Architect64.exe` 时 `GameProvisioner` 会在首次 provision 阶段
抛 `IOException: 游戏文件尚未下载（模块和 APK 里都没有）`，游戏起不来。
注意这个失败发生在**运行时**，构建阶段不会报错 —— 只按本文件放一个 `PA64.exe`
能构建成功，但装机后第一步就失败。

## 构建

```bash
./gradlew assembleDebug
```

产物：`app/build/outputs/apk/debug/app-debug.apk`（约 620 MB，主要体积来自 assets）。

首次全量构建约 7 分钟，增量约 10 秒。

## 版本号

`app/build.gradle` 里两处：

```gradle
versionCode 1212
versionName "Alpha-0.0.2-1204-rc.5"
```

`versionNameSuffix` 会自动追加通道标记：`-B` 走 preview 通道，`-A` 走 stable。
发版前把 `versionCode` 和 `versionName` 里的 `rc.N` 一起递增。

## 代码结构

```
app/src/main/java/com/winlator/
├── game/                   # 本分支新增：游戏专用流程
│   ├── GameProvisioner.java        # rootfs 解压、二进制修补、容器创建
│   ├── GameSettingsActivity.java   # 游戏设置页
│   └── ...
├── container/              # 容器管理
├── xenvironment/           # XServer / Wine 环境、音频服务
├── xserver/                # X11 服务端实现
└── core/                   # 通用工具
```

`app/src/main/cpp/` 是 JNI 层，负责 XServer 图形、ALSA/SysV 共享内存等原生部分。

## 音频链路

排查音频问题时按这个顺序看，每一层都可能导致静音：

```
winealsa.drv (32 位 Windows DLL)
  → winealsa.so (64 位 unix)
  → libasound.so.2（定制版，内含 android_aserver PCM 类型）
  → 读 alsa.conf → @hooks 加载 etc/alsa/conf.d/android_aserver.conf → pcm.!default
  → 连 UNIX socket …/rootfs/tmp/.sound/AS0
  → Java ALSAServer → Android AudioTrack
```

两个已知坑：

1. `SDL_AUDIODRIVER=dummy` 会让 SDL 丢弃全部采样，表现为完全静音且无任何报错。
   容器环境变量里不能带这一项。
2. rootfs 里的部分二进制和配置硬编码了 `/data/data/com.winlator/files/rootfs`。
   包名是 `com.ugcc.gpt` 时必须做等长字节替换（两个包名都是 12 字符），
   否则 `alsa.conf` 加载 `android_aserver.conf` 会静默失败，
   wine 报 `ALSA lib pcm.c:2722:(snd_pcm_open_noupdate) Unknown PCM default`。
   `GameProvisioner.patchRootfsPackagePaths()` 负责这件事。

## 调试

设置页里有日志上传入口，会在 `files/` 下打包 logcat、perf 采样和 guest 输出。
关键 tag：

- `PAExec`：进程启动、环境变量快照、guest 的 stdout/stderr
- `PAProvisioner`：rootfs 解压与二进制修补
- `PAStartup`：组件启动与自检（含音频自检）
- `PA_PERF`：帧率与 CPU/GPU 采样

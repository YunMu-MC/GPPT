# 代码交接：文件职责与实现依据

> 项目背景见 [README.md](README.md)，构建步骤见 [BUILDING.md](BUILDING.md)。
> 本文只记录每个文件做什么、为什么这么做、踩过哪些坑，供接手的人快速定位。

---

## 0. 版本与发布

### `app/build.gradle`

| 字段 | 当前值 | 说明 |
|---|---|---|
| `versionCode` | `1245` | 每次发布 +1，云增量更新靠它判断 |
| `versionName` | `Alpha-0.0.2-1204-rc.38` | Gradle 会追加 `-B`，实际装机显示 `rc.38-B` |

**注意**：`buildConfig` 特性是关闭的，`BuildConfig.VERSION_NAME` 拿不到值。要读版本号必须走：

```java
getPackageManager().getPackageInfo(getPackageName(), 0).versionName
```

### 发布链路

本地脚本（不在此仓库）`publish_patch.py <fromVC> <toVC> "<versionName>"`：
1. 用 `aapt` 读新 APK 的 versionCode 校验
2. 与上一版 APK 做**中央目录差分**，只打包变化的条目
3. 上传到服务端，登记进 `app_releases` 表（channel = `preview`）

差分只带 `classes.dex` 和 `AndroidManifest.xml` 时，**assets 里的文件不会更新** —— 这是下面 `InputControlsManager` 把布局写成 Java 常量而不是读 assets 的直接原因。

---

## 1. 图形栈：A / B 两条路线

### `app/src/main/java/com/winlator/core/DeviceSupport.java`

判定设备该走哪条路线，是整个图形栈的唯一决策点。

```java
public enum Route { A_VULKAN, B_OPENGL }

public static Route route(Context context) {
    if (isHuawei()) {
        if (GPUHelper.getAdrenoModelId(context) <= 0) return Route.B_OPENGL;
    }
    return Route.A_VULKAN;
}
```

| 路线 | 判定条件 | 图形驱动 | DX 包装 |
|---|---|---|---|
| `A_VULKAN` | Adreno / 骁龙 / 一切非华为 | `vortek,zink` | `dxvk` |
| `B_OPENGL` | 华为 Kirin / Mali / Maleoon | `vortek,gladio` | `wined3d` |

**为什么按 GPU 而不是按厂商判定**：荣耀有骁龙机型（如荣耀 Magic 系列高通版），按厂商会把这些误判成 B 路线。

**为什么 Mali 只能走 B**：`turnip` 和 `vortek` 都是给高通 Adreno 写的 Vulkan 驱动，在 Mali/Maleoon 上 zink 建不出 Vulkan device：

```
MESA: error: ZINK: vkCreateDevice failed (VK_ERROR_EXTENSION_NOT_PRESENT)
X connection to ... broken
guest 进程退出, status=137
```

**B 路线的代价**：gladio 把桌面 OpenGL 1.x 固定管线翻译成 GLES shader，**纹理坐标会错位**。真机表现是墙面贴图全错、铺满拉伸的 "CELL" 字样。这是 gladio 自身的 bug（见 §1.3），只能换驱动，没法靠配置修。

保留的旧方法（`isHuawei()` / `needsOpenGLFallback()` / `fixGraphicsDriver()` / `fixDXWrapper()`）仍在别处被调用，新代码请用 `route()` 系列。

### `app/src/main/java/com/winlator/XServerDisplayActivity.java`

游戏运行主界面，也是图形栈装配的总入口。

**启动时应用路线**（约 285 行）：只要用户没在设置里手动锁定驱动，就**强制**按 `DeviceSupport.route()` 覆盖容器里的历史配置。

```java
String gfxOverride = getSharedPreferences(
        com.winlator.game.GameSettingsActivity.PREFS, MODE_PRIVATE)
        .getString("pa_gfx_override", "");
boolean gfxPinned = gfxOverride != null && !gfxOverride.trim().isEmpty();

if (!gfxPinned) {
    Route route = DeviceSupport.route(this);
    graphicsDriver = DeviceSupport.driverFor(route);
    dxwrapper      = DeviceSupport.dxwrapperFor(route);
}
```

**为什么必须强制覆盖**：容器里存的是创建时的驱动。从旧版本升上来的机器会带着上一条路线的残留跑，表现就是「换版本后画面突然坏掉」。只做「华为才降级」的修补不够，A 路线同样需要校正。

**`ensureLibEgl(File rootDir)`**：非 gladio 路线解压完驱动后，单独从 gladio 包里取 `libEGL.so.1`。

```java
if (!graphicsDriver[1].equals(GraphicsDrivers.GLADIO)) ensureLibEgl(rootDir);
```

原因：五个驱动包里**只有 gladio 带 `libEGL.so.1`**。

| 包 | libEGL.so.1 | libGL.so.1.7.0 |
|---|---|---|
| `zink-22.2.5.tzst` | 无 | 有 |
| `vortek-2.1.tzst` | 无 | — |
| `gladio-1.1q.tzst` | **有** | 有 |
| `virgl-23.1.9.tzst` | 无 | 有 |
| `turnip-26.2.0.tzst` | 无 | — |

缺了它，box64 桥接 wine 的 `opengl32` 时直接失败：

```
[guest] [BOX64] Error initializing native libEGL.so.1
        (libEGL.so.1: cannot open shared object file: No such file or directory)
```

随后 explorer/PA64 空转十几秒就 `status=0` 退出，玩家看到的现象是「点了没反应 / 不能玩」。

**实现要点**：先解到 `cache/egl-bridge` 临时目录，只拷 `libEGL.so.1`，再删临时目录。**不能整包解 gladio** —— 那会把 `libGL.so.1.7.0` 一起覆盖，而它正是 zink 的 GL 实现，等于把 A 路线偷偷换成 B 路线。

**驱动解压与 env 注入**（约 1690–1720 行）：

| 驱动 | 解压包 | 注入的 env |
|---|---|---|
| `vortek` | `vortek-<ver>.tzst` | — |
| `turnip` | `turnip-<ver>.tzst` | `TurnipConfigDialog.setEnvVars` |
| `zink` | `zink-<ver>.tzst` | `GALLIUM_DRIVER=zink`、`ZINK_CONTEXT_THREADED=1`，配合 vortek 时 `MESA_GL_VERSION_OVERRIDE=3.3` |
| `virgl` | `virgl-<ver>.tzst` | `GALLIUM_DRIVER=virpipe`、`VIRGL_NO_READBACK=true`、`VIRGL_SERVER_PATH` |
| `gladio` | `gladio-<ver>.tzst` | `GLADIO_NO_ERROR=1` |

**`graphicsDriverFilesMissing`**：检查 `.so` 是否齐。缺失时强制重解压，避免驱动目录半成品导致永久坏档。

### `app/src/main/java/com/winlator/container/GraphicsDrivers.java`

驱动标识符解析。

- `DEFAULT_VULKAN_DRIVER = vortek`，`DEFAULT_OPENGL_DRIVER = gladio`
- `parseIdentifiers("vortek,zink")` → `{"vortek", "zink"}`，前者是 Vulkan 驱动，后者是 GL 驱动
- 只写一个 OpenGL 驱动（如 `"zink"`）会被补成 `{vortek, zink}` —— **即纯 `zink` 仍绑在 vortek 的 Adreno ICD 上**

这一条很重要：如果以后要让 Mali 上的 zink 走**系统 Vulkan**，不能指望改标识符实现，得动 ICD 挂载。

### `app/src/main/java/com/winlator/renderer/GLRenderer.java`

启动时打印真实 GL 能力，排查贴图/黑屏先看这行：

```
GL 能力: vendor=Qualcomm · renderer=Adreno (TM) 730 · version=OpenGL ES 3.2 V@0615.73
GL 能力: vendor=ARM · renderer=Mali-G76 · version=OpenGL ES 3.2 v1.r34p0-01eac0...
```

### `app/src/main/java/com/winlator/xserver/extensions/XInputExtension.java` / `InputDeviceManager.java`

X11 输入扩展。改动围绕手柄/键鼠事件转发，与虚拟按键的指针事件有交互，改一处要确认另一处没被绕过。

---

## 2. 虚拟按键

### `app/src/main/assets/inputcontrols/profiles/controls-1.icp`

运行时布局文件，**单行 JSON**。

```json
{"id":1,"name":"RTS","cursorSpeed":1,"elements":[...]}
```

元素字段：

```json
{
  "type": "BUTTON",
  "shape": "CIRCLE",
  "bindings": ["KEY_R", "NONE", "NONE", "NONE"],
  "scale": 0.9,
  "x": 0.66,
  "y": 0.64,
  "toggleSwitch": false,
  "text": "R",
  "iconId": 0
}
```

- `x` 按屏宽归一化（0..1），`y` 按屏高归一化（0..1）。**同一个 scale 在宽屏上纵向占的像素比例更大**，排纵向布局时必须按宽高比折算。
- `bindings` 四槽位。`STICK` 类型顺序是 `{up, right, down, left}`，`STICK_DEAD_ZONE = 0.15`。

当前布局（12 个控件）：

| # | 类型 | 形状 | 绑定 | x | y | scale |
|---|---|---|---|---|---|---|
| 0 | BUTTON | SQUARE | `KEY_ESC` | 0.050 | 0.160 | 1.00 |
| 1 | BUTTON | SQUARE | `KEY_SHIFT_L` | 0.210 | 0.160 | 1.15 |
| 2 | BUTTON | CIRCLE | `KEY_UP` | 0.130 | 0.604 | 0.80 |
| 3 | BUTTON | CIRCLE | `KEY_LEFT` | 0.082 | 0.660 | 0.80 |
| 4 | BUTTON | CIRCLE | `KEY_RIGHT` | 0.178 | 0.660 | 0.80 |
| 5 | BUTTON | CIRCLE | `KEY_DOWN` | 0.130 | 0.716 | 0.80 |
| 6 | BUTTON | CIRCLE | `KEY_R` | 0.660 | 0.640 | 0.90 |
| 7 | BUTTON | CIRCLE | `KEY_BKSP` | 0.760 | 0.640 | 0.90 |
| 8 | BUTTON | CIRCLE | `MOUSE_LEFT_BUTTON` | 0.865 | 0.640 | 1.10 |
| 9 | BUTTON | CIRCLE | `MOUSE_RIGHT_BUTTON` | 0.945 | 0.640 | 1.10 |
| 10 | BUTTON | CIRCLE | `KEY_SPACE` | 0.865 | 0.800 | 1.10 |
| 11 | BUTTON | CIRCLE | `KEY_ENTER` | 0.945 | 0.800 | 1.10 |

### `app/src/main/java/com/winlator/inputcontrols/ControlElement.java`

尺寸计算在 `computeBoundingBox`。`snappingSize = screenWidth / 100`。

| 类型 / 形状 | halfWidth / halfHeight |
|---|---|
| `BUTTON` + `RECT` / `ROUND_RECT` | `4×` / `2×` |
| `BUTTON` + `SQUARE` | `2.5×` / `2.5×` → 直径约等于屏宽 5% |
| `BUTTON` + `CIRCLE` | `3×` / `3×` → 直径约等于屏宽 6% |
| `D_PAD` | `7×` |
| `STICK` / `TRACKPAD` | `6×` |

最后统一 `halfWidth *= scale; halfHeight *= scale;`。

**`D_PAD` 不画字母**，它画的是一条连续箭头路径（约 477 行）。想要「四个带字母的圆」必须用四个独立 `BUTTON + CIRCLE`，不能用 `D_PAD`。

### `app/src/main/java/com/winlator/inputcontrols/InputControlsManager.java`

布局的推送中心。三个关键点：

**1. `BUILTIN_RTS_LAYOUT` 是硬编码的 Java 字符串常量**，不读 assets。

原因：云增量更新只传 `classes.dex` + `AndroidManifest.xml` 时，assets 里的 `.icp` 根本不会更新到用户机上。写进 dex 才能保证布局一定到位。

**2. `BUILTIN_LAYOUT_VERSION`（当前 `8`）是唯一的重推开关。**

`forceUpdateBuiltinLayoutIfNeeded()` 用 `pa_builtin_layout_version` 这个独立 pref 比对，`!=` 才重写文件。

**注意**：提升这个版本号会**覆盖玩家自己拖动过的位置**。只有在确实要强制换布局时才加一。

**3. `cleanProfilesDir()` 清理重复方案文件。**

`loadProfiles()` 会把 `files/profiles/` 下**每一个文件**都当方案解析，不看扩展名。早期版本把 `controls-1.icp` 备份成 `controls-1.icp.bak` 放进过 assets，它被复制到设备后就成了第二个 `id=1`、`name=RTS` 的方案（内容是原始布局）。`getProfile(1)` 遍历命中哪个不确定，于是屏幕上同时出现新旧两套按键。

现在启动时先清同 id 的备份：

```java
if (name.startsWith("controls-1.icp") && !name.equals("controls-1.icp")) f.delete();
```

只清 `controls-1.icp` 的备份，不动玩家自建的其它方案。

**已知坑**：`copyAssetProfilesIfNeeded()` 会**先写** `inputcontrols_app_version` 再复制，而且只 catch `IOException`。一次 `JSONException` 就会中断循环，但 pref 已经存了，导致永远不再重试。所以这里另起了 `pa_builtin_layout_version` 独立通道，不依赖它。

### `app/src/main/java/com/winlator/inputcontrols/ControlsProfile.java`

`loadElements()` 每次加载写一份 `files/last-layout-load.txt`：

```
file=
bytes=
elements=
viewSize=
first=
last=
```

同步打日志：

```
PAInput: 布局加载: file=.../controls-1.icp bytes=1904 elements=12 viewSize=2400x1080
```

排查「布局没生效」先看这两处：`elements=` 对不对、`bytes=` 是不是预期大小。

### `app/src/main/java/com/winlator/widget/InputControlsView.java`

- `editMode` 时走 `ACTION_MOVE` 拖动元素，按 `snappingSize` 网格对齐，`ACTION_UP` 调 `profile.save()`
- 非 `editMode` 时才派发按键。两段互斥，靠 `if (editMode ...)` / `if (!editMode ...)` 分开
- `ACTION_DOWN` 里有左右键互斥保护：某元素绑定了 `MOUSE_LEFT_BUTTON` 且命中时，关掉 `setPointerButtonLeftEnabled`，避免同一次触摸既点按键又点屏幕

### `app/src/main/java/com/winlator/widget/TouchpadView.java`

鼠标移动两种模式，由 `moveCursorToTouchpoint` 决定：

| 值 | 行为 | 实现 |
|---|---|---|
| `true` | **绝对** —— 光标跳到触点位置 | `sendPointerMove(finger pos)` |
| `false` | **相对** —— 光标按手指滑动量移动（触控板手感） | `injectPointerMoveDelta(dx, dy)` |

`XServerDisplayActivity` 默认读 `preferences.getBoolean("move_cursor_to_touchpoint", false)`。**必须是 `false`**，设成 `true` 会变成「光标跟着手指跳」，玩家反馈为「不是跟随滑动」。

---

## 3. 游戏容器与设置

### `app/src/main/java/com/winlator/game/GameProvisioner.java`

容器生命周期：创建、修正、游戏文件校验。

**`healContainerStatic(Context, Container)`** —— 每次启动都跑一遍，把会破坏画面的旧配置纠回来：

- 图形驱动：读 `pa_gfx_override`，没设就写默认；**注意实际生效值会被 `XServerDisplayActivity` 的路线逻辑再覆盖一次**
- 分辨率：只补默认值，不覆盖玩家选的档位
- **环境变量规范化**：

```java
envVars = envVars.replaceAll("\\s+", " ").trim();
```

修的是 `DXVK_FRAME_RATE` 那段历史 bug —— 旧代码用 `replaceAll("DXVK_FRAME_RATE=\\d+", "")` 删除后会留下连续空格，`EnvVars.putAll` 按空格切分时切出空 token，`indexOf("=")` 返回 -1，`substring(0, -1)` 抛 `StringIndexOutOfBoundsException`，**导致游戏永久起不来**。现在解析器和写入端都做了防护 + 自愈。

**`applyUiScaleDpi(Context)`** —— 把「游戏内界面大小」写进 `user.reg` 的 `Control Panel\Desktop` / `LogPixels`。

依据：`Prison Architect64.exe` 自带 manifest `dpiAware>true`，并调用 `GetDeviceCaps` / `GetDpiForMonitor`，是 DPI-aware 的，会按系统 DPI 自己放大界面元素。

档位表 `{96, 120, 144, 168, 192}` 对应 100% / 125% / 150% / 175% / 200%。每次启动跑一次（幂等），首次装 prefix 还没建、写不进去，下次启动补上。

**明确废弃的做法**：靠「降低渲染分辨率让 UI 变大」。试过，玩家明确否掉（`那你这降低分辨率的做法根本不可行`），现在只调 DPI，不碰分辨率。

### `app/src/main/java/com/winlator/game/GameSettingsActivity.java`

设置页。当前所有 KEY：

| KEY | pref 名 | 用途 |
|---|---|---|
| `KEY_RESOLUTION` | `opt_res_tier` | 分辨率档位 |
| `KEY_PRESET` | `opt_preset` | 容器调度策略 |
| `KEY_FPS` | `opt_fps` | 帧率限制开关 |
| `KEY_MAX_FPS` | `opt_max_fps` | 帧率上限 |
| `KEY_QUALITY` | `opt_quality` | 画质档 |
| `KEY_DEBUG_HUD` | `opt_debug_hud` | 性能 HUD 开关 |
| `KEY_UI_SCALE` | `opt_ui_scale` | 游戏内界面大小（DPI） |
| `KEY_GFX_DRIVER` | `pa_gfx_override` | 渲染驱动手动覆盖 |

**`pa_gfx_override` 是「显式锁定」标志**：非空时 `XServerDisplayActivity` 不再按路线覆盖。取值：

| 选项 | 值 |
|---|---|
| 自动（按机型选） | `""` |
| Gladio · OpenGL ES | `vortek,gladio` |
| Zink · Vulkan 转译 | `vortek,zink` |
| VirGL · 虚拟 GL | `vortek,virgl` |

**`pickUiScale()` 里绝对不能加 `setMessage()`** —— 它会和 `setSingleChoiceItems` 抢内容区，列表被挤到看不见，点开等于只有一段提示。踩过，玩家反馈「点开就一个提示」。

**`uploadDebugLog()`** 用 `uploadingLog` 挡连点。一次上传要读整份日志 + gzip + 网络，约 0.4 秒；这期间副标题变成「正在上传…」但按钮仍可点，实测被连点 7 次，白耗 7 份流量和服务端配额（单机器码限 10 条/小时）。

**`resetInputLayout()`** —— 从 assets 拷回内置布局并报字节数，日志 `PAInput: 手动重置布局`。

### `app/src/main/java/com/winlator/core/EnvVars.java`

环境变量解析器，必须容忍脏输入：

```java
public void putAll(String[] items) {
    if (items == null) return;
    for (String item : items) {
        if (item == null) continue;
        String token = item.trim();
        if (token.isEmpty()) continue;
        int index = token.indexOf("=");
        if (index <= 0) continue;          // 没等号 / 等号在开头，直接跳过
        data.put(token.substring(0, index), token.substring(index + 1));
    }
}
```

`index <= 0` 这个判断是血的教训：`indexOf` 返回 -1 时 `substring(0, -1)` 会抛 `StringIndexOutOfBoundsException`。

### `app/src/main/java/com/winlator/xenvironment/RootFSInstaller.java`

rootfs 解压与路径修补。华为设备的图形栈降级、`libEGL` 补入都发生在这一层之上的启动流程里，改解压逻辑要同步确认驱动目录没被清掉。

---

## 4. 日志与诊断

### `app/src/main/java/com/winlator/debug/DebugLog.java`

采集方式：`logcat -v threadtime --pid=<自己的 pid>`，加上应用自己的打点。

日志文件：`files/<DIR_NAME>/gpt-debug.log`，轮转文件 `gpt-debug.old.log`。

**`enqueue(String)` 是唯一注入点，做了两件事：**

**1. 噪音过滤** —— 直接丢弃：

```java
private static boolean isNoise(String line) {
    return line.contains("InputTransport: channel ")
            && line.contains("receive message failed");
}
```

`errno=11` 是 EAGAIN（暂无数据），Android 输入通道空轮询时的固定输出，同一个 channel 每秒几十行。实测一份 1375 行日志里 1266 行（92%）是它，后果有两个：

- 触发系统 `LOGLIMIT`，把真实日志挤丢（实测 `drop 193 lines`，正好切在游戏退出瞬间）
- 上传时体积几乎全是噪音，真正的错误埋在中间

**2. 连续重复折叠** —— `FOLD_AFTER = 3`，同一内容（剥离时间戳、线程号、`seq =`、`id=` 后比较）超过 3 条只计数不写。`foldedLines()` 可以拿到折叠总数。

### `app/src/main/java/com/winlator/debug/LogUploader.java`

上传协议：`POST /api/v1/app/feedback`，body 是日志原文（`text/plain`），元数据走 query，body 可 gzip。

服务端限制：单机器码 10 条/小时、单 IP 40 条/小时、单条 gzip 后 8 MB / 解压后 24 MB。

**客户端两道闸：**

```java
// 1) 互斥：正在上传就直接返回
if (!UPLOADING.compareAndSet(false, true)) { out.message = "正在上传，请稍候"; return out; }

// 2) 节流：成功上传后 60 秒内不再接受
if (lastUploadAt > 0 && now - lastUploadAt < MIN_INTERVAL_MS) { ... }
```

`lastUploadAt` 只在**成功**后更新，失败可立即重试。

`looksLikeError()` 靠 `] E/`、`FATAL`、`Exception`、`崩溃` 判断 level。噪音过滤之后这个判断才有意义 —— 之前它天天被 `InputTransport` 的 `E/` 触发，日志全被标成 `level=error`。

### `app/src/main/java/com/winlator/debug/PerfSampler.java` / `PerfHud.java`

`PERIOD_MS` 周期采样，写 `files/perf/perf-*.csv` 和 logcat（tag `PA_PERF`）。`PerfHud` 用 `REFRESH_MS` 刷新。

采样行格式：`S2 <时间>,<fps>,<每核占用>,<每核频率>,<内存>...`。排查「某条渲染路径 0 帧」就是数这些行的 fps 字段。

---

## 5. 排查入口速查

| 现象 | 先看 |
|---|---|
| 布局没生效 | `PAInput: 布局加载: ... elements=N bytes=N`、`files/last-layout-load.txt` |
| 按键叠了两套 | `PAInput: 清理重复方案文件: ...` |
| 游戏起不来 | `图形路线: A/B 路线...`、`EGL 桥接: ...`、`guest 进程退出, status=` |
| 黑屏 | `GL 能力: vendor=... renderer=...`、`MESA: error: ZINK:` |
| 贴图错位 | 是不是走了 B 路线（gladio）；A 路线不该有这个问题 |
| 画面撕裂/卡顿 | `PA_PERF` 采样行的 fps 字段 |
| 日志传不上去 | `LogUploader: 上传失败 http=... result=...`，`result` 是服务端错误码 |

logcat tag 汇总：`PAStartup`、`PAExec`、`PAInput`、`PAProvisioner`、`PA_TOUCH`、`PA_PERF`、`PA_LICENSE`。

---

## 6. 已知问题与未验证项

### 未修复

1. **A 路线补 `libEGL` 之后是否真能跑，未验证。** 骁龙日志里有两条独立失败：
   ```
   Error initializing native libEGL.so.1
   MESA: error: ZINK: vkCreateRenderPass2 failed (VK_ERROR_DEVICE_LOST)
   ```
   第一条这版已修（补 `libEGL.so.1`）。第二条**没有把握**：可能是 EGL 不完整导致的连锁，也可能就是 `zink-22.2.5` 与 Adreno 730 的 Vulkan 驱动（`0615.73`）不兼容 `vkCreateRenderPass2`。若是后者，要升 zink 或改 turnip 直连。

2. **B 路线的贴图错位无法修。** gladio 二进制里只有一个开关 `GLADIO_NO_ERROR`，没有任何纹理相关选项。只能换驱动。

3. **Mali 上的 zink 需要系统 Vulkan，当前架构做不到。** `parseIdentifiers("zink")` 会补成 `{vortek, zink}`，仍绑 Adreno ICD。要走系统 Vulkan 得改 ICD 挂载。

4. **软键盘弹出瞬间会闪一下。** 已能隐藏，但从隐藏到弹出的过渡有可见闪烁。已知未处理，玩家说过一次，优先级低。

5. **`assets/prisonarchitect/` 不在仓库里。** 游戏数据（`main.dat` 156.7 MB、`sounds.dat` 136.6 MB）超过 GitHub 单文件 100 MB 限制，且属第三方发行内容。构建前按 [BUILDING.md](BUILDING.md) 的「缺失资源」一节放置 14 个文件；入口文件名是 `Prison Architect64.exe`（带空格），只放 `PA64.exe` 能构建成功但装机后首次 provision 会抛「游戏文件尚未下载」。

6. **`assets/rootfs-*.tzst` 必须提交。** 它是运行时 Wine rootfs 分片（1535 个，共 98.8 MB），缺了构建出的 APK 无法启动游戏。改 `.gitignore` 时别误伤。

### 无法在本机验证

`adb devices` 一直是空的，所有真机行为（能不能进游戏、贴图对不对、驱动切换是否生效）都只能由装机反馈确认。本仓库里的改动只验证到：

- Gradle `assembleDebug` 通过
- `aapt dump badging` 版本号正确
- dex 里关键字符串/常量存在
- 布局资源 ID 已注册

**这些都证明不了「在手机上能跑」。**

---

## 7. 改动纪律

- 动 `controls-1.icp` 后必须同步 `InputControlsManager.BUILTIN_RTS_LAYOUT`（两份要一致），否则新装机器和老机器表现不同
- 提升 `BUILTIN_LAYOUT_VERSION` 会覆盖玩家拖过的位置，非必要不动
- 改图形栈先想清楚影响的是 A 还是 B 路线，别只在一条路上验证
- `EnvVars` 的解析端和写入端要一起改，只改一边会重新踩空 token 的坑
- 发布前 `aapt dump badging` 核对 versionCode / versionName

<p align="center">
	<img src="logo.png" width="376" height="128" alt="GPPT Logo" />
</p>

# GPPT

基于 [Winlator](https://github.com/brunodev85/winlator) 的 Android 定制版，用于在手机上通过 Wine + Box64 运行
`Prison Architect64.exe`（Prison Architect 64 位；运行时用 `PA64.exe` 这个符号链接别名启动）。
应用包名 `com.ugcc.gpt`，Java 命名空间沿用 `com.winlator`。

本分支在上游基础上主要改动：

- 新增 `game/` 流程：rootfs 解压、关键二进制修补、容器创建、游戏设置页
- 音频链路修复：移除会静音的 `SDL_AUDIODRIVER=dummy`，修补 rootfs 内写死旧包名的路径
- 云增量更新：基于 APK 中央目录做差分，只下载变化条目
- MOD 管理与云发布
- 图形栈按 GPU 分流：Adreno 走 A 路线（zink + DXVK），Kirin/Mali 走 B 路线（gladio + wined3d）

## 文件职责与交接

各文件的职责、实现依据、踩过的坑和已知问题，见 **[HANDOFF.md](HANDOFF.md)**。
遇到「布局没生效 / 游戏起不来 / 贴图错位」这类问题先查那份文档的排查入口表。

## 打包与发布

怎么改版本号、构建、做增量包、上传服务器、登记发布、失败回滚，见 **[PUBLISH.md](PUBLISH.md)**。
发布脚本在 `tools/publish_patch.py`，凭据从环境变量读，仓库里不放密码。

## 构建

见 [BUILDING.md](BUILDING.md)。简要步骤：

```bash
./gradlew assembleDebug
```

需要 JDK 17、Android SDK 35、Gradle 8.12（用仓库自带 `gradlew`）。

**注意**：`app/src/main/assets/prisonarchitect/` 不在版本库内，构建出可运行包需要自行放入游戏文件，
具体清单见 `BUILDING.md`。

## 目录结构

```
app/src/main/java/com/winlator/
├── game/           本分支新增的游戏专用流程
├── container/      容器管理
├── license/        授权与云更新协议常量
├── xenvironment/   XServer / Wine 环境、音频服务
├── xserver/        X11 服务端实现
└── core/           通用工具

app/src/main/cpp/   JNI 层（XServer 图形、ALSA / SysV 共享内存）
```

## 许可证

本项目采用 [GPPT Non-Commercial License 1.0](LICENSE)：

- **允许**：个人学习、研究、教学、技术验证、非营利组织的非商业使用；可修改、可分发。
- **禁止**：任何商业用途（销售、集成进收费产品或服务、广告与内购变现、企业生产环境部署、
  以本作品提供收费技术支持或托管）。如需商用须另行取得授权。
- **强制署名**：分发时必须保留协议与版权声明，并标注来源仓库
  `https://github.com/YunMu-MC/GPPT`；修改版本须说明改了什么。

本仓库包含来自下列项目的代码与二进制，它们各自保留原有许可证，
不受上述非商业条款约束：

- Winlator（上游，LGPL-2.1）
- Wine（LGPL-2.1）
- Box86/Box64 by [ptitseb](https://github.com/ptitSeb)（MIT）
- Mesa Turnip / Zink / VirGL（MIT）
- DXVK（Zlib）
- VKD3D（LGPL-2.1）
- CNC DDraw（MIT）
- GLIBC Patches by [Termux Pacman](https://github.com/termux-pacman/glibc-packages)

`app/src/main/java/com/winlator/core/WineUtils.java`、
`app/src/main/java/com/winlator/xserver/WindowAttributes.java`、
`app/src/main/java/com/winlator/xserver/requests/WindowRequests.java`
三个文件头部保留上游的 GPL 声明，未作改动。

感谢上述所有项目的开发者。

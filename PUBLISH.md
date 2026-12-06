# 打包与云更新发布指南

给接手发布的人（或 AI）用。按顺序执行即可，不需要理解原理；但第 6 节讲了脚本内部逻辑，出错时要看。

适用对象：`com.ugcc.gpt`（GPPT）这个 Android 包。发布走**增量**：客户端只拉变化的条目，服务器拼出完整 APK。

> **所有命令在 Git Bash 或 WSL 里执行。** 本机是 Windows，`source` / `chmod` / `head` 这些
> 在 PowerShell 里不可用。第 2 节末尾给了 PowerShell 对照写法，但路径里的 `~` 和
> 环境变量文件语法不同，建议直接用 Git Bash。

---

## 1. 一次性准备

### 1.1 环境

| 依赖 | 版本 | 说明 |
|---|---|---|
| JDK | 17 | |
| Android SDK | compileSdk 35、buildTools 35.0.0 | 要用 `build-tools` 里的 `aapt` 校验 APK |
| Gradle | **8.12** | 就是 `gradle/wrapper/gradle-wrapper.properties` 里的版本；用仓库自带 `gradlew` 即可，不必另装 |
| NDK | 24.0.8215888 | `app/src/main/cpp` 编译用 |
| CMake | 3.22.1 | 同上 |
| Python | 3.9+ | 需要 `paramiko`：`pip install paramiko` |
| Node.js | — | **服务器端**拼装用，本机不需要 |
| MySQL 客户端 | — | **本机不需要**。用 `tools/db.py` 走 SSH 到服务器执行查询 |

NDK 和 CMake 在有网时会由 Gradle 自动下载；**离线构建必须先装好**，否则 `externalNativeBuild` 直接失败。

### 1.2 凭据

**仓库里没有任何密码**，脚本全部从环境变量读。

共 8 个变量，其中 4 个必须配，4 个有默认值：

| 变量 | 必配 | 默认 |
|---|---|---|
| `GPPT_SSH_HOST` | ✅ | — |
| `GPPT_SSH_PW` | ✅ | — |
| `GPPT_DB_USER` | ✅ | — |
| `GPPT_DB_PASS` | ✅ | — |
| `GPPT_SSH_PORT` | | `22` |
| `GPPT_SSH_USER` | | `root` |
| `GPPT_DB_NAME` | | `ugcc` |
| `GPPT_ROOT` | | `/www/wwwroot/horizon/storage/apps/gppt` |

写进本机一个文件：

```bash
cat > ~/.gppt-publish.env <<'EOF'
export GPPT_SSH_HOST=
export GPPT_SSH_PW=
export GPPT_DB_USER=
export GPPT_DB_PASS=
# 下面四个有默认值，要改再写
# export GPPT_SSH_PORT=22
# export GPPT_SSH_USER=root
# export GPPT_DB_NAME=ugcc
# export GPPT_ROOT=/www/wwwroot/horizon/storage/apps/gppt
EOF
chmod 600 ~/.gppt-publish.env
```

**这个文件只能放在仓库目录之外（`~` 下）。**

仓库 `.gitignore` 第 48–49 行虽然已经挡了 `*.env` 和 `.gppt-publish.env`，但别依赖它——一旦哪天 `.gitignore` 被改、或者用 `git add -f`，SSH 和数据库口令就进公开仓库了。放在 `~` 下没有这个风险。

### 1.3 游戏资源

`app/src/main/assets/prisonarchitect/` **不在版本库内**（`main.dat` 156.7 MB、`sounds.dat` 136.6 MB，超 GitHub 单文件 100 MB 限制）。

需要放 14 个文件，清单和说明见 **[BUILDING.md](BUILDING.md) 的「缺失资源」一节**。

关键一点：**启动入口文件名是 `Prison Architect64.exe`（带空格）**，这是 `GameProvisioner.GAME_EXE` 校验的名字。`PA64.exe` 只是运行时建的符号链接别名，**只放 `PA64.exe` 能构建成功，但装机后首次 provision 会抛 `游戏文件尚未下载`**。

---

## 2. 每次发布的完整步骤

以下六步，一条不漏。

### 步骤 1：确认当前线上版本号

```bash
source ~/.gppt-publish.env
python tools/db.py "SELECT version_code,version_name,status FROM app_releases WHERE app_id='gppt' AND status='published' ORDER BY version_code DESC LIMIT 3"
```

输出形如：

```
1245	Alpha-0.0.2-1204-rc.38-B	published
1244	Alpha-0.0.2-1204-rc.37-B	published
...
```

记下最大的 `version_code`，下面叫它 `<FROM_VC>`。

### 步骤 2：改版本号

编辑 `app/build.gradle` 第 11 行附近：

```gradle
versionCode 1245
versionName "Alpha-0.0.2-1204-rc.38"
```

改成：

```gradle
versionCode 1246            // 必须严格大于 <FROM_VC>，否则脚本会拒绝
versionName "Alpha-0.0.2-1204-rc.39"
```

**`versionName` 里不要自己写 `-B`。**

`build.gradle` 第 59 行：

```gradle
versionNameSuffix = android.defaultConfig.versionName.endsWith("-B") ? "" : "-B"
```

debug 构建会检查一次：末尾已经有 `-B` 就不加，没有才加。所以你写 `rc.39`，装到手机上显示 `rc.39-B`；你写 `rc.39-B`，最终还是 `rc.39-B`（不会变成 `-B-B`）。

约定仍然是不写：因为 release 构建（第 74–76 行）会先把 `-B` 去掉再加 `-A`，基础名里混着 `-B` 容易在切换通道时看错。

### 步骤 3：构建

```bash
cd <仓库根目录>
./gradlew assembleDebug
```

产物：`app/build/outputs/apk/debug/app-debug.apk`

首次全量约 7 分钟，增量约 10 秒。

### 步骤 4：校验 APK

```bash
<android-sdk>/build-tools/35.0.0/aapt dump badging app/build/outputs/apk/debug/app-debug.apk | head -1
```

必须看到：

```
package: name='com.ugcc.gpt' versionCode='1246' versionName='Alpha-0.0.2-1204-rc.39-B' ...
```

- `versionCode` 必须等于步骤 2 填的值
- `versionName` 必须带 `-B`

**这一步不能跳过。** 版本号写错的话，客户端会认为没有新版本，或者装完显示旧版本号。

### 步骤 5：发布

```bash
python tools/publish_patch.py 1245 1246 "Alpha-0.0.2-1204-rc.39-B"
```

三个参数：

| 参数 | 含义 |
|---|---|
| `1245` | `<FROM_VC>`，**线上当前版本**，脚本用它做底包 |
| `1246` | `<TO_VC>`，**这次要发的版本**，必须大于 `FROM_VC` |
| `"Alpha-0.0.2-1204-rc.39-B"` | 写进数据库的 `version_name`，**用 aapt 读出来的完整串（带 `-B`）** |

> 第三个参数和 build.gradle 写法不同：build.gradle 写 `rc.39`，这里传 `rc.39-B`。因为这里写的是「装机后实际显示的版本名」，build.gradle 写的是「后缀加上去之前的基础名」。

可选第四个参数指定 APK 路径，不传就默认 `./app/build/outputs/apk/debug/app-debug.apk`（**相对当前工作目录，所以要在仓库根目录执行**）。

### 步骤 6：核对输出

正常输出（体积按实际产物，游戏资源在时会到 600 MB 量级）：

```
新包: 648772593 B  sha=a1b2c3d4e5f60718
底包: vc=1245 release=91
底包 CD 200123 B 条目 2609
未变 2596  变化 13 -> ['classes.dex', 'AndroidManifest.xml', 'resources.arsc', ...]
overlay 2.341 MB（变化条目 2.301 MB）
已上传 2.34 MB
大小: 648772593 head修正: 0 补零: 0 CD: 2609/2609
拼装: a1b2c3d4e5f60718...
一致: true
线上文件: ...  app-debug.apk
登记: 92
horizon: active
发布完成: vc=1246
```

必须满足：

- `一致: true` —— 服务器拼出来的包和本地包 sha 完全相同
- `登记: <数字>` —— 拿到了新的 release id（拿不到脚本会报错退出）
- `horizon: active` —— 服务重启后活着（不是 active 脚本会报错退出，并提示数据库已写入）
- `发布完成: vc=1246`

任何一条不满足，看第 7 节。

### PowerShell 对照

如果不用 Git Bash：

```powershell
# 环境变量文件改成 .ps1 形式，或者直接设
$env:GPPT_SSH_HOST='...'
$env:GPPT_SSH_PW='...'
$env:GPPT_DB_USER='...'
$env:GPPT_DB_PASS='...'

python tools\db.py "SELECT version_code FROM app_releases WHERE app_id='gppt' ORDER BY version_code DESC LIMIT 3"
& <gradle-8.12>\bin\gradle.bat assembleDebug --console=plain
& <android-sdk>\build-tools\35.0.0\aapt.exe dump badging app\build\outputs\apk\debug\app-debug.apk
python tools\publish_patch.py 1245 1246 "Alpha-0.0.2-1204-rc.39-B"
```

---

## 3. 发布成功后验证

```bash
python tools/db.py -t "SELECT r.id, r.version_code, r.version_name, r.status, f.size, LEFT(f.sha256,16), f.storage_path FROM app_releases r JOIN app_release_files f ON f.release_id = r.id AND f.kind = 'apk' WHERE r.app_id='gppt' AND r.version_code = 1246"
```

确认：`status='published'`、`size` 与本地一致、`storage_path` 是 `gppt/1246/app-debug.apk`。

再用手机上的旧版本点一次「检查更新」，确认能拉到新版本。

---

## 4. 服务器侧结构

排错时需要知道的东西。

| 项 | 值 |
|---|---|
| 对外站点 | `https://ugcc.top:8443` |
| 反代后端 | `http://127.0.0.1:8787`（只从服务器本机访问） |
| APK 存放根 | `/www/wwwroot/horizon/storage/apps/gppt/<version_code>/app-debug.apk` |
| 拼装模块 | `/www/wwwroot/horizon/server/apk-delta.js` |
| 服务名 | `horizon`（systemd） |
| 数据库 | MySQL，库 `ugcc` |

**每个版本一个独立目录**，脚本用 `cp xxx.n xxx && mv` 原子替换，**不会覆盖旧版本**。发坏了改数据库 `status` 就能回滚，不用重新上传文件。

### 相关表

`app_releases` —— 一个版本一行

| 字段 | 说明 |
|---|---|
| `app_id` | 固定 `'gppt'` |
| `channel` | `'preview'` |
| `version_code` / `version_name` | 版本号 |
| `status` | `'published'` 才会被客户端看到 |
| `notes` | 脚本固定写 `'增量发布'` |
| `rollout` | 脚本固定写 `100`（灰度比例，100 = 全量） |

`app_release_files` —— 版本的文件清单

| 字段 | 说明 |
|---|---|
| `release_id` | 指向 `app_releases.id` |
| `kind` | `'apk'` |
| `rel_path` | `'app-debug.apk'` |
| `size` / `sha256` | 必须与线上文件严格一致 |
| `storage_path` | `gppt/<version_code>/app-debug.apk` |

---

## 5. 体积：完整包与 overlay 是两个量级

这里的数字容易混淆，先说清楚。

| 对象 | 典型大小 | 说明 |
|---|---|---|
| **完整 APK（含游戏资源）** | **约 619 MB** | 当前产物实测 648,772,593 B，其中 `assets/prisonarchitect/` 14 个文件占 419.7 MB |
| **完整 APK（不含游戏资源）** | **约 199 MB** | 619 − 420。主要是 rootfs 分片、box64、D3D 组件、图形驱动 |
| **overlay（每次发布实际传输）** | **1–3 MB** | 只有变化的条目，通常就 `classes.dex`、`AndroidManifest.xml`、`resources.arsc` |

所以：

- **日常发布只传 overlay**，1–3 MB，很快
- 但**改了 assets**（换驱动包、改 rootfs 分片）时，overlay 会跟着涨到几十上百 MB
- **全量兜底要传 619 MB**，按这个预期规划时间（家用宽带上行可能十几分钟）和服务器磁盘

服务器每个版本都存一份完整包，**619 MB × 版本数**。发多了要清理旧版本目录。

---

## 6. 脚本内部做了什么

`tools/publish_patch.py` 的执行顺序：

1. 算本地 APK 的 sha256 和大小
2. 查数据库拿到 `<FROM_VC>` 对应的 `release id`
3. **通过 SSH 在服务器本机** `curl http://127.0.0.1:8787/api/v1/app/apk-cd?release=<id>` 取底包中央目录
   （不在本机直连 8443 —— 本机出口访问会被掐 TLS 握手）
4. 解析本地 APK 的 EOCD / 中央目录 / 各条目本地头，算出每个条目的 `span`
5. 逐条目比对 `crc + csize`，判定「未变 / 变化」
6. 打 overlay：所有条目的头部 + 变化条目的完整字节 + 中央目录 + EOCD，写 `overlay.bin` 和 `overlay-meta.json`
7. SFTP 上传这两个文件到 `/tmp/`，**上传后核对服务器端文件大小**，不符就重传（最多 6 次）
8. 把一段 Node 脚本 base64 传到 `/tmp/pub.mjs` 并执行，让服务器拼装并打印 sha
9. 校验 `一致: true`，不满足立即中止
10. 拼装结果拷到 `<ROOT>/<TO_VC>/app-debug.apk`，原子替换
11. `sha256sum` 复核线上文件
12. 写 SQL 插入 `app_releases` + `app_release_files`，**校验拿到的 release id 是不是数字**
13. `systemctl restart horizon`，等 6 秒，**确认 `is-active` 输出真的是 `active`**
14. 打印发布结果表

### 容错设计（不要随手删掉）

- **`run()` 会取 `recv_exit_status()`**。这是「假成功」的根因所在：只读 stdout/stderr 而不看退出码的话，`mysql` 插入失败、`cp` 失败、`systemctl restart` 失败全都不会触发重试，脚本还会一路打印「发布完成」，把坏状态当成功。
- **`R()` 在远端非零退出码时也重试**（共 5 次），不只是 SSH 传输异常。
  个别命令非零是正常结果（`grep -v Warning` 没匹配到返回 1），这些显式传 `check=False`，不计失败。
- **`C()`** 每条命令前 ping 一下连接，断了自动重连 —— 这台机器的 SSH 会偶发 `WinError 10054` 掐断。
- **`upload()`** 上传后比对大小，不符重传，最多 6 次。
- **拼装 sha 不一致直接 `SystemExit`** —— 宁可发不出去，也不要把坏包推到线上。
- **数据库口令走 `MYSQL_PWD` 环境变量**，不写成 `mysql -p<密码>`：命令行参数在服务器上 `ps aux` 对所有用户可见。

### 关于「带填充的条目一律当变化」

AGP 增量构建会在条目之间的对齐空洞里留下旧 `classes.dex` 的残渣。这些残渣新旧包不一定相同，如果只按 `crc + csize` 判定为「未变」而从底包复制，拼装侧遇到长度不一致只能补零，最终 sha 就对不上。所以判定条件是：

```python
ok = (crc 相同 and csize 相同 and span == 本地头长度 + 压缩数据长度)
```

只有**完全没有填充**的条目才允许复用底包字节。

---

## 7. 失败处理对照表

| 输出 | 原因 | 处理 |
|---|---|---|
| `未配置 GPPT_SSH_HOST / GPPT_SSH_PW` | 没 `source` 环境变量文件 | 先 `source ~/.gppt-publish.env` |
| `找不到 APK` | 没构建，或不在仓库根目录执行 | 先 `./gradlew assembleDebug`；确认当前目录 |
| `to_vc 必须大于 from_vc` | 参数顺序反了或版本号没加 | 改参数；`versionCode` 必须真的加上去并重新构建 |
| `查询无结果: SELECT id FROM app_releases ...` | `<FROM_VC>` 在库里不存在或不是 `published` | 用步骤 1 查真实的最大版本号 |
| `SSH 连不上` | 地址 / 密码错，或服务器 SSH 挂了 | 核对环境变量；用 `ssh` 手动连一次确认 |
| `命令失败（退出码 N: ...），重试` | 远端命令失败 | 看退出码里的错误文本；连续 5 次失败会终止 |
| `命令反复失败（退出码 N: ...）` | 同上，且重试耗尽 | 按错误文本查：磁盘满、路径不存在、SQL 语法错 |
| `上传反复失败: /tmp/overlay.bin` | SFTP 链路不稳 | 重跑；连续失败检查服务器磁盘和 `/tmp` 权限 |
| `拼装结果与本地包不一致，已中止` | 见下方专项 | **没有改动任何线上版本**，修好再发 |
| `线上文件 sha 与本地不一致` | 拷贝过程出错 | 重跑；反复失败查磁盘满没满 |
| `登记失败，未拿到 release id` | SQL 插入失败 | 看随后的 SQL 输出；常见是字段约束或库连不上 |
| `horizon 未启动（inactive）` | 服务起不来 | **数据库已写入**，先 `systemctl status horizon` / `journalctl -u horizon -n 50`；必要把该 release 的 `status` 改回 `archived` 回滚 |

### 「拼装结果与本地包不一致」专项

这是最常见的失败，原因通常是：

1. **本地构建不是从同一个底包演化来的** —— 中间换了 Gradle、换了签名、改过 `zipalign` 配置
2. **`.gitignore` 里的文件被临时改了** 导致条目集合变化
3. **APK 被外部工具改过**（重签名、二次压缩）—— 脚本要求本地包就是 `assembleDebug` 的原始产物

排查顺序：

```bash
# 确认没有二次处理过 APK
ls -l app/build/outputs/apk/debug/app-debug.apk

# 看脚本输出的条目数是否等于 aapt 报的条目数
```

**兜底：发全量。** 把整个 APK（约 619 MB）拷到 `<ROOT>/<TO_VC>/app-debug.apk`，再手工插两条 SQL（`app_releases` + `app_release_files`，`sha256` 用 `sha256sum` 的结果），`systemctl restart horizon`。

```bash
# sha256
sha256sum app/build/outputs/apk/debug/app-debug.apk
```

客户端不区分全量/增量，能认。但要按 619 MB 估上传时间和磁盘占用。

---

## 8. 发布前检查清单

- [ ] `versionCode` 严格大于线上最大版本
- [ ] `versionName` 不自己写 `-B`
- [ ] `assembleDebug` 成功
- [ ] `aapt dump badging` 的 `versionCode` 与 `build.gradle` 一致
- [ ] `aapt dump badging` 的 `versionName` 带 `-B`
- [ ] `assets/prisonarchitect/` 里有 `Prison Architect64.exe`（不是只有 `PA64.exe`）
- [ ] 脚本输出 `一致: true`
- [ ] 脚本输出 `登记: <数字>`
- [ ] 脚本输出 `horizon: active`
- [ ] 数据库里新版本 `status='published'`、`sha256` 与本地一致
- [ ] 手机旧版本能检查到更新

---

## 9. 回滚

不用重新上传文件，改数据库即可：

```bash
python tools/db.py "UPDATE app_releases SET status='archived' WHERE app_id='gppt' AND version_code=<坏版本>"
python tools/db.py -t "SELECT version_code,status FROM app_releases WHERE app_id='gppt' ORDER BY version_code DESC LIMIT 5"
```

`status != 'published'` 的版本客户端不会看到，会自然回落到上一版。上一版文件一直在它自己的目录里，没被覆盖。

改完 `systemctl restart horizon`（通过 SSH 执行，或用 `tools/db.py` 旁边的流程）。

**注意**：已经装上新版的客户端不会自动降级，需要用户自己重装上一版 APK。`versionCode` 只能增不能减，所以回滚后如果还要再发一版，得继续往上加。

# 打包与云更新发布指南

给接手发布的人（或 AI）用。按顺序执行即可，不需要理解原理；但第 6 节讲了脚本内部逻辑，出错时要看。

适用对象：`com.ugcc.gpt`（GPPT）这个 Android 包。发布走**增量**：客户端只拉变化的条目，服务器拼出完整 APK。

---

## 1. 一次性准备

### 1.1 环境

| 依赖 | 版本 / 说明 |
|---|---|
| JDK | 17 |
| Android SDK | compileSdk 35，含 `build-tools`（要用里面的 `aapt`） |
| Gradle | 8.14.5，用仓库自带 `gradlew` 即可，不必另装 |
| Python | 3.9+，需要 `paramiko`：`pip install paramiko` |
| Node.js | 服务器端拼装用，**本机不需要装** |

### 1.2 凭据

**仓库里没有任何密码**，脚本全部从环境变量读。找仓库所有者要这 6 个值，然后写进本机一个不进版本库的文件：

```bash
cat > ~/.gppt-publish.env <<'EOF'
export GPPT_SSH_HOST=    # 服务器地址
export GPPT_SSH_PORT=22
export GPPT_SSH_USER=root
export GPPT_SSH_PW=      # SSH 密码
export GPPT_DB_USER=     # MySQL 用户
export GPPT_DB_PASS=     # MySQL 密码
export GPPT_DB_NAME=ugcc
export GPPT_BASE=https://ugcc.top:8443
export GPPT_ROOT=/www/wwwroot/horizon/storage/apps/gppt
EOF
chmod 600 ~/.gppt-publish.env
```

**这个文件绝不能提交到 Git。** 仓库根目录的 `.gitignore` 已经挡了 `*.env` 类文件，但你自己新建时别放进仓库目录。

### 1.3 游戏资源

`app/src/main/assets/prisonarchitect/` 不在版本库里（单文件超 GitHub 100 MB 限制）。构建前按该目录下 `README.md` 的清单把游戏数据放好，否则打出来的包进游戏会黑屏。

---

## 2. 每次发布的完整步骤

以下五步，一条不漏。

### 步骤 1：确认当前线上版本号

```bash
source ~/.gppt-publish.env
mysql -u"$GPPT_DB_USER" -p"$GPPT_DB_PASS" "$GPPT_DB_NAME" \
  -e "SELECT version_code,version_name FROM app_releases WHERE app_id='gppt' AND status='published' ORDER BY version_code DESC LIMIT 3"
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

**注意：`versionName` 里不要自己写 `-B`。**

`build.gradle` 第 59 行有这条规则：

```gradle
versionNameSuffix = android.defaultConfig.versionName.endsWith("-B") ? "" : "-B"
```

debug 构建会自动追加 `-B`，release 构建追加 `-A`（第 74–76 行）。所以你写 `rc.39`，装到手机上显示 `rc.39-B`。自己再写一遍会变成 `rc.39-B-B`。

### 步骤 3：构建

```bash
cd <仓库根目录>
./gradlew assembleDebug
```

产物：`app/build/outputs/apk/debug/app-debug.apk`

Windows 上如果 `gradlew` 有问题，可直接用 Gradle 8.14.5：

```powershell
& <gradle-8.14.5>\bin\gradle.bat assembleDebug --console=plain
```

### 步骤 4：校验 APK

```bash
<android-sdk>/build-tools/<版本>/aapt dump badging app/build/outputs/apk/debug/app-debug.apk | head -1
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

> 第三个参数和 build.gradle 里的写法不同：build.gradle 写 `rc.39`，这里传 `rc.39-B`。因为这里写的是「装机后实际显示的版本名」，而 build.gradle 写的是「后缀还没加上去的基础名」。

可选第四个参数：指定 APK 路径。不传就默认 `./app/build/outputs/apk/debug/app-debug.apk`（相对当前工作目录，**所以要在仓库根目录执行**）。

### 步骤 6：核对输出

正常输出长这样，逐行对着看：

```
新包: 2345678 B  sha=a1b2c3d4e5f60718
底包: vc=1245 release=91
底包 CD 200123 B 条目 1823
未变 1810  变化 13 -> ['classes.dex', 'AndroidManifest.xml', 'resources.arsc', ...]
overlay 2.341 MB（变化条目 2.301 MB）
已上传 2.34 MB
大小: 2345678 head修正: 0 补零: 0 CD: 1823/1823
拼装: a1b2c3d4e5f60718...
一致: true
线上文件: <sha>  app-debug.apk
登记: 92
horizon: active
发布完成: vc=1246
```

必须满足：

- `一致: true` —— 服务器拼出来的包和本地包 sha 完全相同
- `线上文件:` 那段包含的 sha 与 `新包:` 的 sha 前缀一致
- `horizon: active` —— 服务重启后活着
- `发布完成: vc=1246`

任何一条不满足，看第 7 节。

---

## 3. 发布成功后验证

```bash
source ~/.gppt-publish.env
mysql -u"$GPPT_DB_USER" -p"$GPPT_DB_PASS" "$GPPT_DB_NAME" -e "
SELECT r.id, r.version_code, r.version_name, r.status, f.size, LEFT(f.sha256,16), f.storage_path
FROM app_releases r
JOIN app_release_files f ON f.release_id = r.id AND f.kind = 'apk'
WHERE r.app_id='gppt' AND r.version_code = 1246"
```

确认：`status='published'`、`size` 与本地一致、`storage_path` 是 `gppt/1246/app-debug.apk`。

再用手机上的旧版本点一次「检查更新」，确认能拉到新版本。

---

## 4. 服务器侧结构

排错时需要知道的东西。

| 项 | 值 |
|---|---|
| 对外站点 | `https://ugcc.top:8443` |
| 反代后端 | `http://127.0.0.1:8787` |
| APK 存放根 | `/www/wwwroot/horizon/storage/apps/gppt/<version_code>/app-debug.apk` |
| 拼装模块 | `/www/wwwroot/horizon/server/apk-delta.js` |
| 服务名 | `horizon`（systemd） |
| 数据库 | MySQL，库 `ugcc` |

**每个版本一个独立目录**，脚本用 `cp xxx.n xxx && mv` 的原子替换，**不会覆盖旧版本**。所以发坏了可以直接把数据库里的 `status` 改回上一版本来回滚，不用重新上传文件。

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

## 5. 为什么是增量，不是整个 APK

APK 完整包约 2.2 MB（不含游戏资源时）。每次全量上传虽然也能工作，但：

- 客户端下载要重新走一遍完整包
- 服务器同一份内容存 N 份

所以脚本走**中央目录差分**：

1. 取服务器上 `<FROM_VC>` 那版的中央目录（约 200 KB，只含条目名 / crc / 压缩后大小 / 偏移）
2. 和本地新包的中央目录逐条目比 `crc + csize`
3. 只把**变化的条目**切出来（典型 2 MB 上下，实际传输一般 2–3 MB）
4. 上传 overlay 后，服务器用 `<FROM_VC>` 完整包做底，按布局把「未变条目」从底包复制、"变化条目"用 overlay 覆盖，拼出完整包
5. **拼装结果的 sha 必须等于本地包 sha**，否则脚本中止，一行线上数据都不改

---

## 6. 脚本内部做了什么

`tools/publish_patch.py` 的执行顺序：

1. 算本地 APK 的 sha256 和大小
2. 查数据库拿到 `<FROM_VC>` 对应的 `release id`
3. **通过 SSH 在服务器本机** `curl http://127.0.0.1:8787/api/v1/app/apk-cd?release=<id>` 取底包中央目录
   （不在本机直连 8443 —— 本机出口访问会被掐 TLS 握手）
4. 解析本地 APK 的 EOCD / 中央目录 / 各条目本地头，算出每个条目的 `span`
5. 逐条目比对，判定「未变 / 变化」
6. 打 overlay：所有条目的头部 + 变化条目的完整字节 + 中央目录 + EOCD，写 `overlay.bin` 和 `overlay-meta.json`
7. SFTP 上传这两个文件到 `/tmp/`，**上传后核对服务器端文件大小**，不符就重传（最多 6 次）
8. 把一段 Node 脚本 base64 传到 `/tmp/pub.mjs` 并执行，让服务器拼装并打印 sha
9. 校验 `一致: true`，不满足立即中止
10. 拼装结果拷到 `<ROOT>/<TO_VC>/app-debug.apk`，原子替换
11. `sha256sum` 复核线上文件
12. 写 SQL 插入 `app_releases` + `app_release_files`，取回新 `release id`
13. `systemctl restart horizon`，等 6 秒，确认 `is-active`
14. 打印发布结果表

### 关键的容错设计（不要随手删掉）

- `C()`：每次命令前 ping 一下连接，断了自动重连。这台机器的 SSH 会偶发 `WinError 10054` 掐断
- `R()`：命令失败重试 5 次
- `upload()`：上传后比对大小，不符重传，最多 6 次
- **拼装 sha 不一致就直接 `SystemExit`** —— 宁可发不出去，也不要把坏包推到线上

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
| `to_vc 必须大于 from_vc` | 参数顺序反了或版本号没加 | 改参数，`versionCode` 必须真的加上去并重新构建 |
| `查询无结果: SELECT id FROM app_releases ...` | `<FROM_VC>` 在库里不存在或不是 `published` | 用第 2 节步骤 1 查真实的最大版本号 |
| `SSH 连不上` | 地址 / 密码错，或服务器 SSH 挂了 | 核对环境变量；用 `ssh` 手动连一次确认 |
| `命令反复失败: ...` | 连接反复被掐 | 重跑；脚本自身会重连 5 次 |
| `上传反复失败: /tmp/overlay.bin` | SFTP 链路不稳 | 重跑；连续失败检查服务器磁盘和 `/tmp` 权限 |
| `拼装结果与本地包不一致，已中止` | 见下方专项 | **没有改动任何线上版本**，修好再发 |
| `线上文件 sha 与本地不一致` | 拷贝过程出错 | 重跑；反复失败查磁盘满没满 |
| `horizon:` 不是 `active` | 服务起不来 | `systemctl status horizon`、`journalctl -u horizon -n 50` |

### 「拼装结果与本地包不一致」专项

这是最常见的失败，原因通常是：

1. **本地构建不是从同一个底包演化来的** —— 中间换了 Gradle、换了签名、或者改过 `zipalign` 配置
2. **`.gitignore` 里的文件被临时改了** 导致条目集合变化
3. **APK 被外部工具改过**（重签名、二次压缩）—— 脚本要求本地包就是 `assembleDebug` 的原始产物

排查顺序：

```bash
# 确认没有二次处理过 APK
ls -l app/build/outputs/apk/debug/app-debug.apk

# 和服务器上底包的条目数对比（脚本输出里有「底包 CD ... 条目 N」）
# 如果条目数差很多，说明构建配置变了，只能全量发（见下）
```

**实在拼不出来时的兜底**：直接发全量。把整个 APK 拷到 `<ROOT>/<TO_VC>/app-debug.apk`，然后手工插两条 SQL（`app_releases` + `app_release_files`，`sha256` 用 `sha256sum` 的结果），再 `systemctl restart horizon`。客户端逻辑不区分全量/增量，能认。

---

## 8. 发布前检查清单

- [ ] `versionCode` 严格大于线上最大版本
- [ ] `versionName` 不自己写 `-B`
- [ ] `assembleDebug` 成功
- [ ] `aapt dump badging` 的 `versionCode` 与 `build.gradle` 一致
- [ ] `aapt dump badging` 的 `versionName` 带 `-B`
- [ ] 游戏资源目录已放好（否则黑屏）
- [ ] 脚本输出 `一致: true`
- [ ] 脚本输出 `horizon: active`
- [ ] 数据库里新版本 `status='published'`、`sha256` 与本地一致
- [ ] 手机旧版本能检查到更新

---

## 9. 回滚

不用重新上传文件，改数据库即可：

```sql
-- 把发坏的版本下掉
UPDATE app_releases SET status='archived' WHERE app_id='gppt' AND version_code=<坏版本>;

-- 确认上一版还在
SELECT version_code, status FROM app_releases
WHERE app_id='gppt' ORDER BY version_code DESC LIMIT 5;
```

`status != 'published'` 的版本客户端不会看到，会自然回落到上一版。上一版文件一直在它自己的目录里，没被覆盖。

改完 `systemctl restart horizon`。

**注意**：已经装上新版的客户端不会自动降级，需要用户自己重装上一版 APK。版本号只能增不能减，所以回滚时如果还要再发一版，`versionCode` 得继续往上加。

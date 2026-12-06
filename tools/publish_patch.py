# -*- coding: utf-8 -*-
"""
发布一个「只含变化条目」的增量包，由服务器拼出完整 APK 并登记新版本。

用法：
  python publish_patch.py <from_vc> <to_vc> <version_name> [local_apk]

凭据全部从环境变量读，仓库里不放任何密码：

  GPPT_SSH_HOST    服务器地址
  GPPT_SSH_PORT    SSH 端口（默认 22）
  GPPT_SSH_USER    SSH 用户（默认 root）
  GPPT_SSH_PW      SSH 密码
  GPPT_DB_USER     MySQL 用户
  GPPT_DB_PASS     MySQL 密码
  GPPT_DB_NAME     库名（默认 ugcc）
  GPPT_BASE        对外站点地址（默认 https://ugcc.top:8443）
  GPPT_ROOT        APK 存放根目录（默认 /www/wwwroot/horizon/storage/apps/gppt）

做的事：
  1. 本地拿服务器 from_vc 那版的中央目录（约 200KB），和本地新包逐条目比 crc+csize，
     只把「变了」的条目切出来（通常 2MB 量级）。
  2. 把 overlay + 布局元数据传到服务器。
  3. 服务器用 from_vc 那版完整包做底，按布局拼出新包，校验 sha 必须等于本地新包。
  4. 落盘到 <ROOT>/<to_vc>/app-debug.apk（独立目录，绝不覆盖旧版），登记发布行。
"""
import sys, os, json, ssl, struct, time, base64, hashlib, urllib.request

try:
    import paramiko
except ImportError:
    sys.exit("缺少 paramiko，先执行：pip install paramiko")

sys.stdout.reconfigure(encoding="utf-8")

SSH_HOST = os.environ.get("GPPT_SSH_HOST", "")
SSH_PORT = int(os.environ.get("GPPT_SSH_PORT", "22"))
SSH_USER = os.environ.get("GPPT_SSH_USER", "root")
SSH_PW = os.environ.get("GPPT_SSH_PW", "")
DB_USER = os.environ.get("GPPT_DB_USER", "")
DB_PASS = os.environ.get("GPPT_DB_PASS", "")
DB_NAME = os.environ.get("GPPT_DB_NAME", "ugcc")
# 口令走环境变量 MYSQL_PWD，不要写成 mysql -p<密码>：
# 命令行参数在服务器上 `ps aux` 对所有用户可见。
# 单引号包裹，所以密码里不能含单引号（当前值不含）。
DB = "env MYSQL_PWD='%s' mysql -u%s %s" % (DB_PASS, DB_USER, DB_NAME)
ROOT = os.environ.get("GPPT_ROOT", "/www/wwwroot/horizon/storage/apps/gppt")

if not SSH_HOST or not SSH_PW:
    sys.exit("未配置 GPPT_SSH_HOST / GPPT_SSH_PW。先 source 你的发布环境变量文件。")
if not DB_USER or not DB_PASS:
    sys.exit("未配置 GPPT_DB_USER / GPPT_DB_PASS。")

ctx = ssl.create_default_context()
ctx.check_hostname = False
ctx.verify_mode = ssl.CERT_NONE


def http_get(path, timeout=300):
    """走 SSH 到服务器本机取（本机出口访问 8443 会被掐 TLS 握手）。"""
    tmp = "/tmp/pg_http_%d.bin" % int(time.time() * 1000)
    R("curl -s -m %d 'http://127.0.0.1:8787%s' -o %s" % (timeout, path, tmp), timeout + 60)
    sf = C().open_sftp()
    try:
        with sf.open(tmp, "rb") as f:
            data = f.read()
    finally:
        sf.close()
        R("rm -f %s" % tmp, 60)
    return data


def ssh():
    for _ in range(60):
        try:
            c = paramiko.SSHClient()
            c.set_missing_host_key_policy(paramiko.AutoAddPolicy())
            c.connect(SSH_HOST, SSH_PORT, SSH_USER, SSH_PW, timeout=90, banner_timeout=90,
                      auth_timeout=90, allow_agent=False, look_for_keys=False)
            c.get_transport().set_keepalive(20)
            return c
        except Exception:
            time.sleep(4)
    raise SystemExit("SSH 连不上")


def run(c, cmd, timeout=900):
    """执行远端命令，返回 (stdout, stderr, exit_code)。

    必须取 recv_exit_status()：只读 stdout/stderr 的话，mysql 插入失败、
    cp 失败、systemctl restart 失败全都看不出来，脚本会一路打印「发布完成」。
    stdout/stderr 要先读完再取退出码，否则大输出会死锁。
    """
    _, o, e = c.exec_command(cmd, timeout=timeout)
    out = o.read().decode("utf-8", "ignore")
    err = e.read().decode("utf-8", "ignore")
    code = o.channel.recv_exit_status()
    return out, err, code


_CONN = {"c": None}


def C():
    """拿到（必要时重连）一个可用连接。这台机器的 SSH 偶尔 10054 掐断，必须能自愈。"""
    if _CONN["c"] is not None:
        try:
            _CONN["c"].exec_command("true", timeout=20)[1].read()
            return _CONN["c"]
        except Exception:
            try:
                _CONN["c"].close()
            except Exception:
                pass
            _CONN["c"] = None
    _CONN["c"] = ssh()
    return _CONN["c"]


def R(cmd, timeout=900, check=True):
    """执行远端命令并重试。

    check=True 时，远端**非零退出码**也当成失败重试 —— 这是修「假成功」的关键，
    否则 mysql/cp/systemctl 失败都会被当成成功。
    check=False 用于「非零是正常结果」的命令，例如 `grep -v Warning` 没匹配到就返回 1。
    """
    last = ""
    for _ in range(5):
        try:
            out, err, code = run(C(), cmd, timeout)
            if not check or code == 0:
                return out, err
            last = "退出码 %d: %s" % (code, ((err or out).strip().replace("\n", " "))[:200])
            print("  命令失败（%s），重试" % last)
        except Exception as ex:
            print("  重试（%s）" % type(ex).__name__)
        try:
            _CONN["c"].close()
        except Exception:
            pass
        _CONN["c"] = None
        time.sleep(3)
    raise SystemExit("命令反复失败%s: %s" % (("（%s）" % last) if last else "", cmd[:80]))


def scalar(sql):
    out, err = R("%s -N -e \"%s\" 2>/dev/null" % (DB, sql), 180)
    vals = out.split()
    if not vals:
        raise SystemExit("查询无结果: %s / %s" % (sql[:60], err[:120]))
    return vals[0]


def upload(local, remote):
    """上传并核对大小；这条链路的 SFTP 会半途 EOFError，所以必须能重传。"""
    want = os.path.getsize(local)
    for _ in range(6):
        try:
            s = C().open_sftp()
            s.put(local, remote)
            s.close()
            out, _ = R("stat -c%%s %s" % remote, 120)
            if out.strip() == str(want):
                return
            print("  大小不符（%s != %d），重传" % (out.strip(), want))
        except Exception as ex:
            print("  上传重试（%s）" % type(ex).__name__)
            try:
                _CONN["c"].close()
            except Exception:
                pass
            _CONN["c"] = None
        time.sleep(3)
    raise SystemExit("上传反复失败: " + remote)


def parse_cd(cd):
    out, p = [], 0
    while p + 46 <= len(cd):
        if struct.unpack_from("<I", cd, p)[0] != 0x02014b50:
            break
        crc = struct.unpack_from("<I", cd, p + 16)[0]
        csize = struct.unpack_from("<I", cd, p + 20)[0]
        nl, el, cl = struct.unpack_from("<HHH", cd, p + 28)
        lo = struct.unpack_from("<I", cd, p + 42)[0]
        name = cd[p + 46:p + 46 + nl].decode("utf-8", "replace")
        out.append(dict(name=name, crc=crc, csize=csize, localOffset=lo))
        p += 46 + nl + el + cl
    return out


def sha256_file(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        while True:
            b = f.read(1 << 20)
            if not b:
                break
            h.update(b)
    return h.hexdigest()


def main():
    if len(sys.argv) < 4:
        sys.exit("用法: python publish_patch.py <from_vc> <to_vc> <version_name> [local_apk]")

    from_vc = int(sys.argv[1])
    to_vc = int(sys.argv[2])
    version_name = sys.argv[3]
    local_apk = sys.argv[4] if len(sys.argv) > 4 else \
        os.path.join(os.getcwd(), "app", "build", "outputs", "apk", "debug", "app-debug.apk")

    if to_vc <= from_vc:
        sys.exit("to_vc 必须大于 from_vc（%d -> %d）" % (from_vc, to_vc))
    if not os.path.isfile(local_apk):
        sys.exit("找不到 APK: " + local_apk)

    expect = sha256_file(local_apk)
    size_b = os.path.getsize(local_apk)
    print("新包: %d B  sha=%s" % (size_b, expect[:16]))

    fid = int(scalar("SELECT id FROM app_releases WHERE app_id='gppt' AND version_code=%d "
                     "AND status='published' ORDER BY id DESC LIMIT 1" % from_vc))
    print("底包: vc=%d release=%d" % (from_vc, fid))

    blob = http_get("/api/v1/app/apk-cd?release=%d" % fid)
    cd_len = struct.unpack_from("<I", blob, 0)[0]
    cd_a = blob[4:4 + cd_len]
    eA = {e["name"]: e for e in parse_cd(cd_a)}
    print("底包 CD %d B 条目 %d" % (cd_len, len(eA)))

    with open(local_apk, "rb") as f:
        f.seek(0, os.SEEK_END)
        size = f.tell()
        tail_len = min(size, 65536 + 22)
        f.seek(size - tail_len)
        tail = f.read(tail_len)
        eocd = -1
        for i in range(tail_len - 22, -1, -1):
            if struct.unpack_from("<I", tail, i)[0] == 0x06054b50:
                eocd = i
                break
        if eocd < 0:
            raise SystemExit("本地包没有 EOCD")
        cd_size_b = struct.unpack_from("<I", tail, eocd + 12)[0]
        cd_off_b = struct.unpack_from("<I", tail, eocd + 16)[0]
        eocd_b = tail[eocd:]
        f.seek(cd_off_b)
        cd_b = f.read(cd_size_b)
        eB = parse_cd(cd_b)

        def read_at(off, ln):
            f.seek(off)
            return f.read(ln)

        heads, data_end = {}, 0
        for e in eB:
            h = read_at(e["localOffset"], 30)
            if struct.unpack_from("<I", h, 0)[0] != 0x04034b50:
                raise SystemExit("坏头 " + e["name"])
            hl = 30 + struct.unpack_from("<H", h, 26)[0] + struct.unpack_from("<H", h, 28)[0]
            heads[e["name"]] = read_at(e["localOffset"], hl)
            e["entryEnd"] = e["localOffset"] + hl + e["csize"]
            if e["entryEnd"] > data_end:
                data_end = e["entryEnd"]
        sig_b = read_at(data_end, cd_off_b - data_end)

        by_off = sorted(eB, key=lambda x: x["localOffset"])
        span = {}
        for i, e in enumerate(by_off):
            nxt = by_off[i + 1]["localOffset"] if i + 1 < len(by_off) else data_end
            span[e["name"]] = nxt - e["localOffset"]

        changed, same, layout = [], 0, []
        for e in eB:
            a = eA.get(e["name"])
            body_len = e["entryEnd"] - e["localOffset"]
            # span 除了「本地头 + 压缩数据」之外可能还有对齐填充。
            # 填充区的内容新旧包不一定相同（AGP 增量构建会在空洞里留下旧 classes.dex 的残渣），
            # 所以只有完全没有填充的条目才能只凭 crc+csize 复用底包字节；
            # 带填充的一律当"变化"整段上传，否则拼装侧只能补零，和新包对不上。
            ok = (a is not None and a["crc"] == e["crc"] and a["csize"] == e["csize"]
                  and span[e["name"]] == body_len)
            same += 1 if ok else 0
            if not ok:
                changed.append(e["name"])
            layout.append({"n": e["name"], "span": span[e["name"]], "same": 1 if ok else 0})

        print("未变 %d  变化 %d -> %s" % (same, len(changed), changed))

        meta = {"layout": layout, "heads": {}, "changed": {}}
        b = bytearray()

        def put(x):
            off = len(blob0)
            blob0.extend(x)
            return [off, len(x)]

        blob0 = b
        for n, h in heads.items():
            meta["heads"][n] = put(h)
        emap = {e["name"]: e for e in eB}
        tot = 0
        for n in changed:
            e = emap[n]
            # 连填充区一起切出来（span 而不是 entryEnd），否则拼装侧补零会对不上
            body = read_at(e["localOffset"], span[n])
            tot += len(body)
            meta["changed"][n] = put(body)
        meta["sigB"] = put(sig_b)
        meta["cdB"] = put(cd_b)
        meta["eocdB"] = put(eocd_b)

    outdir = os.path.dirname(os.path.abspath(__file__))
    op = os.path.join(outdir, "overlay.bin")
    mp = os.path.join(outdir, "overlay-meta.json")
    open(op, "wb").write(bytes(blob0))
    open(mp, "w", encoding="utf-8").write(json.dumps(meta))
    print("overlay %.3f MB（变化条目 %.3f MB）" % (len(blob0) / 1048576, tot / 1048576))

    upload(op, "/tmp/overlay.bin")
    upload(mp, "/tmp/overlay-meta.json")
    print("已上传 %.2f MB" % (os.path.getsize(op) / 1048576))

    js = r'''
import fs from 'node:fs';
import crypto from 'node:crypto';
import { readApkStructure } from '/www/wwwroot/horizon/server/apk-delta.js';
const A_PATH="__ROOT__/__FROM__/app-debug.apk";
const OUT="/tmp/assembled_pub.apk";
const EXPECT="__EXPECT__";
const meta=JSON.parse(fs.readFileSync('/tmp/overlay-meta.json','utf8'));
const blob=fs.readFileSync('/tmp/overlay.bin');
const get=p=>blob.subarray(p[0],p[0]+p[1]);
const A=await readApkStructure(A_PATH);
const mapA=new Map(A.entries.map(e=>[e.name,e]));
const fdA=fs.openSync(A_PATH,'r'); const asize=fs.statSync(A_PATH).size;
function RR(off,len){const b=Buffer.allocUnsafe(len);const g=fs.readSync(fdA,b,0,len,off);return g===len?b:b.subarray(0,g);}
const out=fs.openSync(OUT,'w'); let written=0; const no=new Map();
const W=b=>{fs.writeSync(out,b,0,b.length);written+=b.length;};
const Z=Buffer.alloc(4096); let hf=0,pad=0;
for(const it of meta.layout){
  no.set(it.n,written); const st=written, sp=it.span;
  if(it.same){
    const e=mapA.get(it.n); if(!e) throw new Error('缺 '+it.n);
    const hB=get(meta.heads[it.n]); const hA=RR(e.localOffset,e.headLen);
    if(hA.equals(hB)){ W(RR(e.localOffset, Math.min(sp, asize-e.localOffset))); }
    else { hf++; const hl=Math.min(hB.length,sp); W(hB.subarray(0,hl)); const room=sp-hl;
           if(room>0&&e.csize>0) W(RR(e.dataStart,Math.min(e.csize,room))); }
  } else { const b=get(meta.changed[it.n]); W(b.subarray(0,Math.min(b.length,sp))); }
  let p=sp-(written-st); if(p>0)pad++;
  while(p>0){const k=Math.min(p,Z.length);W(Z.subarray(0,k));p-=k;}
}
fs.closeSync(fdA); W(get(meta.sigB));
const cd=Buffer.from(get(meta.cdB)); let p=0,pt=0;
while(p+46<=cd.length&&cd.readUInt32LE(p)===0x02014b50){
  const nl=cd.readUInt16LE(p+28),el=cd.readUInt16LE(p+30),cl=cd.readUInt16LE(p+32);
  const nm=cd.toString('utf8',p+46,p+46+nl); const off=no.get(nm);
  if(off===undefined) throw new Error('CD 缺 '+nm);
  cd.writeUInt32LE(off,p+42); pt++; p+=46+nl+el+cl;
}
const cdStart=written; W(cd);
const eo=Buffer.from(get(meta.eocdB));
let ep=-1; for(let i=eo.length-22;i>=0;i--) if(eo.readUInt32LE(i)===0x06054b50){ep=i;break;}
eo.writeUInt32LE(cd.length,ep+12); eo.writeUInt32LE(cdStart,ep+16); W(eo);
fs.closeSync(out);
function shaOf(f){const h=crypto.createHash('sha256');const fd=fs.openSync(f,'r');const b=Buffer.allocUnsafe(1<<20);let q=0;
 for(;;){const n=fs.readSync(fd,b,0,b.length,q);if(!n)break;h.update(b.subarray(0,n));q+=n;}fs.closeSync(fd);return h.digest('hex');}
const got=shaOf(OUT);
console.log("大小:",written,"head修正:",hf,"补零:",pad,"CD:",pt+"/"+meta.layout.length);
console.log("拼装:",got);
console.log("一致:", got===EXPECT);
'''
    js = (js.replace("__ROOT__", ROOT)
            .replace("__FROM__", str(from_vc))
            .replace("__EXPECT__", expect))
    R("echo %s | base64 -d > /tmp/pub.mjs" % base64.b64encode(js.encode()).decode(), 180)
    time.sleep(2)
    out, err = R("node --max-old-space-size=2500 /tmp/pub.mjs 2>&1", 1200)
    print(out.strip())
    if "一致: true" not in out:
        raise SystemExit("拼装结果与本地包不一致，已中止，未改动任何线上版本")

    dst = "%s/%d/app-debug.apk" % (ROOT, to_vc)
    R("mkdir -p %s/%d && cp /tmp/assembled_pub.apk %s.n && mv %s.n %s" % (ROOT, to_vc, dst, dst, dst), 900)
    time.sleep(3)
    got, _ = R("sha256sum %s && stat -c%%s %s" % (dst, dst), 300)
    got = got.strip()
    print("线上文件:", got)
    if expect not in got:
        raise SystemExit("线上文件 sha 与本地不一致")

    sql = ("INSERT INTO app_releases (app_id,channel,version_code,version_name,status,notes,rollout,"
           "created_at,published_at) VALUES ('gppt','preview',%d,'%s','published','增量发布',100,"
           "UTC_TIMESTAMP(),UTC_TIMESTAMP()); SET @rid=LAST_INSERT_ID(); "
           "INSERT INTO app_release_files (release_id,kind,rel_path,size,sha256,storage_path) "
           "VALUES (@rid,'apk','app-debug.apk',%d,'%s','gppt/%d/app-debug.apk'); SELECT @rid;"
           % (to_vc, version_name, size_b, expect, to_vc))
    sftp = C().open_sftp()
    with sftp.open("/tmp/pub.sql", "w") as f:
        f.write(sql)
    sftp.close()
    out, err = R("%s < /tmp/pub.sql 2>&1 | grep -v Warning" % DB, 180, check=False)
    text = out.strip()
    rid = text.split()[-1] if text else ""
    if not rid.isdigit():
        raise SystemExit("登记失败，未拿到 release id。"
                         "SQL 输出: %s / %s" % (text[:200], err.strip()[:200]))
    print("登记:", rid)

    R("systemctl restart horizon", 240)
    time.sleep(6)
    out, _ = R("systemctl is-active horizon", 120, check=False)
    state = out.strip()
    print("horizon:", state)
    if state != "active":
        # 到这一步数据库里已经登记了，必须说清楚，别让人以为发布成功
        raise SystemExit("horizon 未启动（%s）。注意：release %s 已写入数据库，"
                         "线上可能是坏的，先查 systemctl status horizon / "
                         "journalctl -u horizon -n 50，必要时把 status 改回 archived 回滚。"
                         % (state, rid))
    out, _ = R("%s -e \"SELECT r.id,r.version_code,f.storage_path,f.size,LEFT(f.sha256,16) "
               "FROM app_releases r JOIN app_release_files f ON f.release_id=r.id AND f.kind='apk' "
               "ORDER BY r.id\" 2>/dev/null" % DB, 120)
    print(out)
    print("发布完成: vc=%d" % to_vc)


if __name__ == "__main__":
    main()

# -*- coding: utf-8 -*-
"""
在服务器上执行一条 SQL，结果打到本机终端。

本机不需要装 mysql 客户端 —— 走 SSH 到服务器执行，口令用 MYSQL_PWD 传给 mysql，
不写进命令行（否则服务器上 `ps aux` 能看到）。

用法：
  python tools/db.py "SELECT version_code,version_name,status FROM app_releases WHERE app_id='gppt' ORDER BY version_code DESC LIMIT 3"

带表格输出用 -t：
  python tools/db.py -t "SELECT * FROM app_releases ORDER BY id DESC LIMIT 5"

凭据同 publish_patch.py，从 GPPT_* 环境变量读。
"""
import sys, os, time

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

if not SSH_HOST or not SSH_PW:
    sys.exit("未配置 GPPT_SSH_HOST / GPPT_SSH_PW。先 source 你的发布环境变量文件。")
if not DB_USER or not DB_PASS:
    sys.exit("未配置 GPPT_DB_USER / GPPT_DB_PASS。")

if len(sys.argv) < 2:
    sys.exit('用法: python tools/db.py [-t] "SQL"')

args = sys.argv[1:]
table = False
if args[0] in ("-t", "--table"):
    table = True
    args = args[1:]
if not args:
    sys.exit('用法: python tools/db.py [-t] "SQL"')

sql = args[0]

client = paramiko.SSHClient()
client.set_missing_host_key_policy(paramiko.AutoAddPolicy())
client.connect(SSH_HOST, SSH_PORT, SSH_USER, SSH_PW, timeout=90, banner_timeout=90,
               auth_timeout=90, allow_agent=False, look_for_keys=False)
client.get_transport().set_keepalive(20)

# 单引号包裹 SQL；SQL 里本身有单引号时用 " 包裹并转义，两种都试
flag = "-t" if table else "-N"
cmd = "env MYSQL_PWD='%s' mysql -u%s %s %s -e %s" % (
    DB_PASS, DB_USER, DB_NAME, flag,
    "'" + sql.replace("'", "'\"'\"'") + "'")

_, o, e = client.exec_command(cmd, timeout=180)
out = o.read().decode("utf-8", "ignore")
err = e.read().decode("utf-8", "ignore")
code = o.channel.recv_exit_status()
client.close()

if out.strip():
    print(out.rstrip())
if err.strip():
    print(err.rstrip(), file=sys.stderr)
if code != 0:
    sys.exit("mysql 退出码 %d" % code)

# 家庭版 ECS 部署、配对与撤销

适用范围为 1–2 台 Android 手机、一个专用 Ubuntu 24.04 x86_64 主机、一个 API 进程。家人日常只需网络和已配对的 App。下面的命令分在离线签发机、构建机和服务器三处执行。仓库内的测试不代表已部署或通过真机验收。

## 1. 维护者先准备离线客户端 CA

在受信任的 macOS 或 Linux 签发机上先用 Python 3.12.13 和 `uv sync --locked` 准备开发依赖，包括 `cryptography`。然后断网，在项目根目录操作。把签发目录放在仓库、云盘和发布包之外。

```sh
umask 077
CA="$HOME/guojing-family-ca"
uv run --offline python deploy/family_ca.py --state "$CA" init
```

交互输入至少 16 字节的独立长口令。目录须尚不存在，创建后权限为 0700。将加密私钥 `client-ca.key` 与口令分开离线保管。每次发证或撤销后更新受限的离线备份，保留最新登记簿 `ledger.json`。**不得上传私钥、整个签发目录或登记簿到服务器。** 这套 CA 专用于家庭手机，不能签发下级 CA。

| 文件 | 去向 |
| --- | --- |
| `client-ca.pem` | 公开 CA 证书，给 Android 构建机和 Nginx，核对两份 SHA-256 指纹一致 |
| `A-<序列号>.pem` 或 `B-<序列号>.pem` | 单张客户端证书，仅交给对应手机导入 |
| `clients.map` | 最新完整名单，通过可信管理通道交给服务器 root。安装后独立于数据库和应用版本 |
| `ledger.json` | 仅离线，记录代号、安装 ID、公钥指纹、序列号、失效时间和当前状态 |

构建机另在受限环境中配置 `GUOJING_SIGNING_STORE_FILE`、`GUOJING_SIGNING_STORE_PASSWORD`、`GUOJING_SIGNING_KEY_ALIAS` 和 `GUOJING_SIGNING_KEY_PASSWORD`。分别填写自己的域名和公开 CA 的绝对路径。APK 签名密钥、客户端 CA 密钥和服务器域名私钥各自独立。

```sh
cd android
./gradlew assembleRelease -PGUOJING_API_BASE_URL=https://api.example.com \
  -PGUOJING_CLIENT_CA_FILE=/secure/public/client-ca.pem
```

## 2. 新主机与入口

仅在新建专用主机上以 root 初始化。已有试点先按第 6 节隔离。使用云安全组和主机防火墙同时覆盖 IPv4 与 IPv6，公网仅开 TCP 443。SSH 限运维地址，80、8000、容器和数据库端口均关闭。安装软件包期间也保持这些限制。预留足够内存，按实际模型与并发压测决定规格。

初始化前检查 `/proc/swaps` 只有标题行，`/proc/sys/kernel/core_pattern` 不指向管道收集器。专用机按系统管理流程关闭交换、崩溃收集、休眠、含内存快照和自动诊断上传，重启后复查。脚本拒绝带交换或管道转储的环境，不代为更改这些主机全局策略。只用已审核的发布目录，由 root 持有且服务用户不可写。不要上传本地配置、证书、数据库、测试图片、APK、缓存、`.git` 或 `.venv`。

如果看到交换设备，先核实这台空闲专用机的可用内存足够，按来源停用 swap 分区或文件及其开机配置。如果 `core_pattern` 以 `|` 开头，检查 Apport 或 systemd-coredump，停用相应收集器并核对持久化的内核设置。服务单元的 `LimitCORE=0` 不能代替主机上的管道收集器检查。每次系统升级后复核。

```sh
cd /opt/guojing/releases/family-001
bash deploy/bootstrap-ecs.sh
install -o root -g guojing -m 0640 deploy/production.env.example /etc/guojing/production.env
```

脚本准备专用 Nginx、Certbot、rootless Docker、uv、Python 与 systemd 配置，停止默认站点和 rootful Docker，初始化空白名单。请逐项核对 [配置样例](../deploy/production.env.example)。将模型密钥和接收固定告警码的 HTTPS Webhook 填在受限的环境文件内。禁用模型追踪、调试日志与请求回放，设置模型方消费上限。

- 生产固定使用 `GUOJING_ENVIRONMENT=production`，SQLite 路径为 `sqlite:////var/lib/guojing/family/guojing.db`。新库仅保留设备授权、额度、预占和运维状态。保护整个 0700 目录及 WAL。示例限制 2 台设备、每设备 50 次和全站 100 次每天。
- 默认 `legacy_hardened` 需要预拉取的可信镜像与实际固定 digest，`GUOJING_SANDBOX_DOCKER_HOST` 使用 `unix:///run/user/<UID>/docker.sock`，UID 取 `id -u guojing`。验证 rootless、cgroup v2、systemd 委派、只读根、无网络、图片临时挂载、异常清理和无转储。API 的 `ProtectHome=read-only` 保留对该本机套接字的访问。另一引擎 `bounded` 运行不需要 Docker，切换前仍需真实模型与真机对照验收。
- `/run/guojing` 权限 0750，`api.sock` 权限 0660，属主组为 `guojing:guojing-proxy`。代理用户 `www-data` 只加入套接字组。不要把普通用户或其他网站放在这台专用代理上。套接字权限就是本机信任边界。

把 API 域名指向主机。默认采用 [Certbot DNS-01 RFC 2136 插件](https://certbot-dns-rfc2136.readthedocs.io/en/stable/)，需要支持动态更新的权威 DNS，或将验证子域委派给支持该协议的 DNS。按插件文档将服务器地址、端口、TSIG 名称、密钥及算法写入 `/etc/guojing/rfc2136.ini`，root 持有，权限 0600。密钥只应允许更新该域名的 `_acme-challenge` TXT 记录。若当前 DNS 不支持，先完成验证子域委派。无需开放 HTTP。向服务器单独传输已核对的 `client-ca.pem`，再执行以下命令。

```sh
bash deploy/install-ingress.sh api.example.com ops@example.com /root/client-ca.pem
certbot renew --dry-run --run-deploy-hooks
systemctl list-timers certbot.timer
nginx -t
```

[入口模板](../deploy/nginx.conf.template) 仅转发激活和指引路径。整个业务站点强制验证专用客户端 CA，按[证书序列号](https://nginx.org/en/docs/http/ngx_http_ssl_module.html#var_ssl_client_serial)查询白名单，覆盖 `X-Guojing-Installation`。未配对的 HTTP 拒绝为 403，响应带 `X-Guojing-Error: installation_denied`，TLS 握手失败时可能没有 HTTP 响应。默认站点拒绝握手，禁用会话票据及缓存。健康和管理路径不对外转发。服务端域名证书由 Certbot 定时续期，部署钩子只重载已运行的入口。

## 3. 发布和本机验收

首次使用新库，`/var/lib/guojing/family` 应为空。确认旧的备份、清理任务与 OSS 权限已按第 6 节处置。以 root 执行。

```sh
bash deploy/release.sh /opt/guojing/releases/family-001
stat -c '%U:%G %a %n' /run/guojing /run/guojing/api.sock
curl --noproxy '*' --unix-socket /run/guojing/api.sock -fsS http://localhost/ready
curl --noproxy '*' --unix-socket /run/guojing/api.sock -fsS http://localhost/internal/status
systemctl show guojing nginx -p MemorySwapMax -p LimitCORE
ss -lnt
```

发布脚本检查家庭版迁移和服务入口，后续升级先暂停并尝试排空 125 秒，停止在途任务，校验库结构，执行沙箱门禁。启动后只通过 Unix 套接字确认依赖就绪、接入暂停、缺失可信安装头的激活和建会话均被拒绝，才恢复接入。监控每分钟通过同一套接字检查，不依赖 OSS。没有遗留 TCP 8000 监听才可继续。

检查实际 `nginx -T` 输出时不要复制到共享日志。确认仅有预期站点、禁访问日志、禁代理缓冲与缓存。进入运行中 Nginx 的挂载命名空间核对 `/var/lib/nginx`，进入 API 的命名空间核对 `/tmp`，两者均应为 64 MiB、`noswap` 的 tmpfs。检查系统告警接收及证书续期。用合成数据核查请求、超时、取消、重启和临时空间耗尽后的日志、SQLite、WAL、临时目录及转储。不要仅凭配置文件判定通过。

## 4. 当面配对

1. 将签名 APK 安装到手机。手机离线生成并导出 PKCS#10 请求。通过 USB 交给签发机，**直接从手机屏幕**核对安装 UUID 与完整公钥 SHA-256 指纹。指纹按 DER 编码的 SubjectPublicKeyInfo 计算。
2. 在签发机设置 `ID` 和 `FP` 为手机显示值，然后运行下方命令。工具仅接受唯一 CN 为规范小写 UUIDv4 的 P-256、ECDSA-SHA256 请求，校验签名并拒绝请求扩展。签发的叶证书仅用于客户端认证，期限 365 天。把输出的单张叶证书交给原手机导入。

```sh
uv run --offline python deploy/family_ca.py --state "$CA" issue \
  --slot A --csr /secure/phone.csr --installation "$ID" --fingerprint "$FP"
```

3. 核对当前两台手机的登记信息。把最新完整 `clients.map` 传到服务器的 `/root/clients.map`。每行仅允许 40 位大写十六进制序列号、空格、安装 UUID 和末尾分号。序列号和 UUID 各自唯一，最多两行，空文件表示全部拒绝。不要从旧版本覆盖新名单。以下命令会短暂停止专用代理，确认旧进程退出再安装。

```sh
systemctl stop nginx
python3 deploy/install_clients.py /root/clients.map
nginx -t && systemctl start nginx
bash deploy/admin.sh invite --label A
```

4. 仅当面交付邀请码，避免终端录屏与共享日志。30 分钟内保存并开始首次求助，激活成功后相同安装凭据可在 5 分钟内查回激活结果。第二台手机使用代号 B。初次激活前请先用专用测试设备与合成界面确认代理校验、结果流、网络恢复和证书失效行为。

## 5. 续期、停用与换机

- `bash deploy/admin.sh devices` 查看设备 ID 和授权到期时间，`bash deploy/admin.sh usage` 查看今日用量。设备授权 90 天，监控在临近失效时告警。到期前 14 天内，核实仍在家人手中且仍配对后执行 `bash deploy/admin.sh renew "$DEVICE_ID"` 延长 90 天。已失效或撤销的授权需重新配对。
- 手机证书期限单独管理。按离线登记簿提前 14 天提醒。核对原手机、原安装和公钥后，重复第 4 节签发命令并加 `--renew`，导入新证书，再停入口、替换完整名单、启动并测试。旧序列号不再生效。新机、重装或密钥丢失均应先撤销旧身份，再使用全新密钥与安装 ID。
- **遗失手机时先关入口。** 停止专用 Nginx 和 API 并核对进程退出，关闭已有 SSE 与连接。仅平滑重载会让[旧进程继续处理已有连接](https://nginx.org/en/docs/control.html#reconfiguration)。服务端执行 `bash deploy/admin.sh revoke "$DEVICE_ID"`，同时作废未使用邀请。离线签发机执行 `uv run --offline python deploy/family_ca.py --state "$CA" revoke --slot A`。离线撤销本身不会更改服务器。重新核对和传输最新名单，按下方命令恢复。另一台手机需重新开始当前指引。

```sh
python3 deploy/install_clients.py /root/clients.map
nginx -t
systemctl start guojing
curl --noproxy '*' --unix-socket /run/guojing/api.sock -fsS http://localhost/ready
systemctl start nginx
```

## 6. 旧环境与故障

- 旧试点先隔离外部入口，排空或终止旧任务并停止 API。盘点旧库、WAL、导出、快照、日志和 OSS 授权对象。核实保留期和处置后停止旧备份与清理计时器、移除旧 RAM 权限。优先使用全新主机，禁止原地运行新机初始化脚本或把旧库交给新服务。家庭版没有自动授权备份，整机或授权库丢失时保持入口关闭，核对额度或等北京时间次日重置，使用新空库和新配对。
- 升级失败时检查接入是否已暂停、API 是否已停。回退仅允许同样强制 mTLS、采用相同家庭库结构的前一版本，使用 `bash deploy/rollback.sh`。不降级数据库，不回退 CA、白名单或旧授权。无合适版本时保持停服。
- 放行前必须在真实入口分别验证无证书、错 CA、过期、未登记、撤销均不能接入，外部身份头无法覆盖证书身份。用两台手机验证不能互读，断网只查旧任务，重启提示重新确认并保留设备开通状态。另做真实模型、沙箱与非敏感真机验收。完整清单见[家庭版数据保护方案](family-database-privacy-design.md)。

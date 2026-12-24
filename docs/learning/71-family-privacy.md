# 71 · 家庭版内存会话和双向证书认证

2026-12-19。适用范围为一台专用服务器、一个 API 进程和最多两台已配对手机。实际安装、证书签发与丢机处置见[部署手册](../deployment-aliyun-ecs.md)，威胁边界见[设计方案](../family-database-privacy-design.md)。

## 一份数据库副本里有什么

[家庭版迁移](../../migrations/versions/20261219_14_family_storage.py)完成后，除了 Alembic 版本记录，只有 `devices`、`device_invitations`、`daily_usage`、`run_reservations`、`operations`。攻击者仍能看到设备代号、随机标识、授权与近期用量。仅有数据库读写权限的人可以干扰可用性、额度和设备记录，但不能仅凭新记录获得手机密钥或更改入口白名单。

[应用组装](../../src/guojing/main.py)使用[加锁的内存会话仓储](../../src/guojing/infrastructure/persistence/memory_agent_repository.py)。旧 SQL 会话映射独立在 `LegacyBase`，用于原有回归测试。家庭库的 Alembic 元数据不含它们。升级前先验证数据库，旧试点文件保持隔离。**新库无法消除旧磁盘、旧备份或历史快照中的数据。**

| 数据 | 生命周期 |
|---|---|
| 目标、应用包名、指引和摘要 | 仅在进程内。最近 6 步，单会话最多 100 个轮次标识。空闲 15 分钟或创建满 60 分钟失效。读取时判定，按分钟清扫 |
| 终态 | 完成时只保留可查询的最终结果，安全停止只留固定停止信号及关联标识，最长 5 分钟。显式结束可提前清除 |
| 图片 | 请求、内存队列和模型处理期间使用。旧引擎还会在临时容器中处理。释放对象不能保证擦除所有副本 |
| 邀请和额度 | 邀请 30 分钟有效，成功后可用原凭据重取 5 分钟。用量按北京时间保留今天和昨天，未结算预占对应的日期除外 |

服务在取得单进程锁后对账。[设备仓储](../../src/guojing/infrastructure/persistence/device_repository.py)在同一事务内处理预占和用量。模型调用前取消或重启退回原日额度，调用后保留扣费，结算删除预占，重复结算无副作用。关闭旧会话或丢失上传响应不能使任务自动重跑。

## 请求如何绑定手机

1. Android 在 Keystore 生成每次安装独有的密钥。[离线工具](../../deploy/family_ca.py)验证证书申请、手机显示的安装 UUID 与公钥指纹。签发私钥和登记簿留在维护者电脑，APK 只包含专用 CA 的公开证书。
2. [客户端传输层](../../android/app/src/main/java/com/xisha/guojing/data/FamilyTransport.kt)仍使用系统信任链和 HTTPS 域名校验。没有协商本机证书时不发送业务请求。首次确认目标前只在本机处理配对与邀请码。
3. [Nginx](../../deploy/nginx.conf.template)验证客户端 CA 和当前证书序列号，覆盖安装身份头。白名单独立于 SQLite。生产与预发布的 [API 中间件](../../src/guojing/api/middleware.py)只接受指定 Unix 套接字上的请求。未配对、重复或无效的身份不能领取授权。通过设备凭据后仍要核对内存会话创建时的安装标识、设备 ID 和会话令牌。
4. 后续每一步都由用户主动触发，截图前先检查会话并复核目标窗口。只有有效会话的 `404 turn_not_found` 可以提示用户另点一次重新截图。普通 404、身份不符和服务重启均终止旧会话，保留仍有效的设备开通资料。

遗失手机时必须更新服务器上的独立名单并切断旧连接。仅更新数据库，或仅修改离线登记簿，均不足以撤销访问。若丢失首次激活响应，先用原安装与原码重取。超过窗口后由维护者查看设备是否已经登记。已登记但无法取回凭据时，先按丢机流程撤销，再以全新安装重新配对。

## 验证记录

下列验证使用临时证书、合成输入、临时数据库和模拟模型。没有把家人数据送到服务，也没有向真实服务器发布。

| 2026-12-19 检查 | 结果 |
|---|---|
| Python 常规测试 | 259 通过，3 项按条件跳过。Nginx 联调随后单独通过。真实 Docker 和付费模型未运行。16 条警告来自旧引擎使用的上游 beta 接口 |
| 代码检查 | Ruff 检查、格式、严格 mypy、uv 锁文件一致性、Git 空白检查通过 |
| Android | JVM 122 项、常规模拟器 34 项通过。配对申请、导入和握手另测通过。Lint 无错误，9 条警告 |
| 发行配置 | 临时签名材料与测试 CA 通过 Release 配置预检和构建配置缓存复用。缺失 CA 被拒绝。未构建正式发行包 |

- 后端离线回归覆盖[内容不落库、数据库改写与重启](../../tests/api/test_family_privacy.py)、[预占中断](../../tests/api/test_submit_cancel.py)、[迁移保护](../../tests/infrastructure/persistence/test_migrations.py)、[授权续期及撤销](../../tests/operations/test_family_enrollment.py)和[签发及白名单](../../tests/deploy/test_family_gateway.py)。
- [本机传输联调](../../tests/deploy/test_family_transport.py)用 Nginx 1.31.11 临时构建和真实 Uvicorn 套接字。模板只替换测试域名、路径和监听地址。验证缺证、撤销、身份头覆盖、激活、会话检查、合成上传、结果流和关闭。测试不改系统服务。
- Android 16 临时模拟器实际生成 Keystore 密钥，导出 CSR，由 Python 签发，原机成功导入，拒绝截断及重复证书。另一次回环握手确认服务端收到了签发的客户端证书。Android 与 Nginx 分别做了本机联调，尚未用正式域名把家人手机接入生产环境。

后端复现需本地已安装编译了 SSL 模块的 Nginx。未指定二进制路径时，常规 pytest 跳过该联调。

```sh
uv run pytest
GUOJING_TEST_NGINX="$(command -v nginx)" uv run pytest -q tests/deploy/test_family_transport.py
```

### 可选的 Android 模拟器互操作复测

使用全新专用模拟器，提前在项目外创建临时签发目录，按[部署手册](../deployment-aliyun-ecs.md)设置 `CA`。将 `SERIAL` 指向该模拟器，在仓库根目录设置 `WORK` 为仅本人可读写的临时目录。先安装用该测试 CA 构建的 Debug 和 androidTest APK。下面三次调用之间保留同一份应用数据。

```sh
runner=com.xisha.guojing.test/androidx.test.runner.AndroidJUnitRunner
pairing=com.xisha.guojing.data.FamilyPairingSmokeTest
adb -s "$SERIAL" shell am instrument -w -e class "$pairing" -e guojingFamilySmoke request "$runner"
adb -s "$SERIAL" exec-out run-as com.xisha.guojing cat files/phone.csr > "$WORK/phone.csr"
adb -s "$SERIAL" exec-out run-as com.xisha.guojing cat files/installation.txt > "$WORK/installation.txt"
ID=$(sed -n '1p' "$WORK/installation.txt")
FP=$(sed -n '2p' "$WORK/installation.txt")
uv run --offline python deploy/family_ca.py --state "$CA" issue --slot A \
  --csr "$WORK/phone.csr" --installation "$ID" --fingerprint "$FP"
```

仅在上述模拟器测试中通过调试通道取值。家人手机配对要当面核对屏幕显示。把刚生成的单张叶证书路径赋给 `LEAF`，核对文件完整后继续。

```sh
adb -s "$SERIAL" push "$LEAF" /data/local/tmp/family-test-public.pem
adb -s "$SERIAL" shell 'cat /data/local/tmp/family-test-public.pem | run-as com.xisha.guojing dd of=files/leaf.pem'
adb -s "$SERIAL" shell am instrument -w -e class "$pairing" -e guojingFamilySmoke import "$runner"
adb -s "$SERIAL" shell am instrument -w -e class com.xisha.guojing.data.LocalHandshakeTest \
  -e guojingFamilySmoke handshake "$runner"
```

## 上线前的剩余工作

- 复核[审计记录](../family-launch-audit-2026-12-19.md)列出的依赖安全公告。已在解码前[限定声明的图像格式](https://pillow.readthedocs.io/en/stable/reference/Image.html#PIL.Image.open)，本轮没有批量升级运行时依赖。
- 在隔离的目标主机验证 systemd 用户权限、实际挂载、转储和交换策略、DNS-01 自动续期、镜像与 rootless Docker。核实历史数据副本处置及外部消费上限。
- 使用正式签名、专用生产 CA 和实际域名，在两台手机演练首次配对、断网恢复、证书轮换、停服撤销与换机。核实旧结果流已断开。
- 先用非敏感页面验收真实模型的中文指引、风险停止及多轮表现。被控制的运行中主机或反向代理仍能接触当时的明文，模型也会收到推理所需内容。

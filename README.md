# 老牌子（GuoJing）

老牌子由 Python 后端与 Android 客户端组成。用户从当前应用的“帮我”悬浮入口确认目标，客户端才激活设备、截图并请求单步视觉指引；应用展示目标位置并朗读完整说明。无障碍服务不执行点击或手势，也不读取节点文字。

家庭版供 1–2 台 Android 手机使用。家人只安装老牌子，首次由维护者当面配对，日常通过 HTTPS 双向证书认证（mTLS）直接连接。代码、部署模板和离线签发工具已配套更新。正式域名、签名发行包、云端、真实模型与家人手机仍需单独验收。

## 家庭版配置

| 项目 | 默认值与行为 |
|---|---|
| API | Python 3.12.13，单进程 Uvicorn。专用 Nginx 只在 443 提供业务服务，后端只接受受限 Unix 套接字 |
| 数据 | SQLite WAL 仅保留授权和用量等运维状态。会话只在内存工作，空闲 15 分钟、创建满 60 分钟失效，终态最多保留 5 分钟 |
| 准入 | 每台手机独立 Keystore 密钥、客户端证书和安装标识。白名单独立于数据库。邀请码 30 分钟有效，首次兑换后同一安装可在 5 分钟内取回结果，设备授权 90 天 |
| 容量 | 2 个分析任务同时运行、8 个等待。排队 30 秒、分析 90 秒、清理 5 秒。每台设备最多一个进行中的会话 |
| 额度 | 北京时间每日每设备 50 次、全站 100 次。开始模型调用后的任务计一次。已结算预占立即移除 |
| 模型 | 默认 `deepseek-flash`。每轮最多 12 次、单次最多输出 2,048 tokens。双阶段链路正常 2 次、最多 4 次 |
| 引擎 | 默认 `legacy_hardened`，通过 `GUOJING_GUIDANCE_ENGINE=bounded` 显式选择新链路 |
| 容器 | 旧链路每轮一个、全站最多两个临时沙箱。无网络、只读根、0.5 CPU、512 MiB、64 PIDs。新链路无需 Docker |
| 恢复 | 重启后旧指引失效，已开通的手机可重新求助。生产关闭授权导出、恢复和 OSS 定时备份。授权库丢失需重新配对 |

先读[家庭版部署、配对与撤销手册](docs/deployment-aliyun-ecs.md)。首次发布必须使用新空库，旧数据库、快照和备份由维护者单独隔离处置。访问数据库文件或改写授权记录无法取得已配对手机的私钥。运行中的主机、反向代理和模型仍会处理明文，详见[数据保护边界](docs/family-database-privacy-design.md)和[第 71 模块](docs/learning/71-family-privacy.md)。

## 代码结构

```text
src/guojing/api/                  HTTP、SSE、认证前置与请求大小限制
src/guojing/application/agent/   任务、队列、模型调用预算
src/guojing/application/         设备准入与配额用例
src/guojing/domain/              无框架的状态与规则
src/guojing/infrastructure/      内存会话、SQLite、Deep Agents、Docker 和进程锁
src/guojing/operations/          服务器命令、受限套接字、监控与容器验收
android/app/                     Android 客户端
migrations/                      Alembic 历史迁移
deploy/                          离线签发、ECS 初始化、发布、systemd、Nginx
tests/                           离线回归及显式启用的集成测试
```

领域层不导入 FastAPI、SQLAlchemy、Docker 或 Agent 框架。截图仅用于本轮请求和内存处理；旧链路另写入本轮临时沙箱。家庭版数据库不保存目标、包名、指引、坐标、截图或图片摘要，所有路径关闭 tracing、自动文件卸载和模型摘要。队列与 Android 图片缓冲尽力清零；Python Base64 等不可变副本无法保证物理擦除。跨轮只传递最近 6 条完整文字指引，序列化历史上限 4,000 字符，且不将历史指引当作已执行事实。

## DeepAgents 调用链

后端使用 DeepAgents **0.7.32**（依赖范围 `>=0.7.32,<0.8`，完整解析结果见 `uv.lock`），提供两种保持同一 HTTP 协议的实现：

- `legacy_hardened`：主模型按固定顺序委派视觉分析和文本审校，成功路径 5 次调用。执行前限制工具与委派顺序，审校必须绑定同一候选，最终输出不得改写已审校内容；否决直接返回无法判断。
- `bounded`：代码依次调用视觉候选和独立视觉复核，两者使用同一张当前截图。正常 2 次调用；仅有视觉证据的措辞问题允许修订一次并再次复核，最多 4 次。无效结构、审校否决或不确定风险返回现有 `cannot_determine`，不隐式重试或切回旧引擎。该模式不创建 Docker 连接、容器或图片文件。

两个实现只开放本阶段允许的工具，拒绝文件、命令及额外委派；保留每轮 12 次共同预算、90 秒运行上限及既有配额。候选、风险、审校标识与版本只供内部校验，不加入 `schema_version=1.0` 响应。日志包含阶段调用数、tokens、耗时、引擎/提示词版本和固定拒绝代码，不包含模型正文。

实现与验证见 [受限视觉工作流与会话恢复](docs/learning/65-bounded-guidance-workflow.md)，设计依据见 [重构方案](docs/deepagents-refactor-plan-2026-10-31.md)。默认保留加固旧链路，待真实模型对照与试点验收后再切换。旧链路 fork 子智能体仍属于上游 beta API。

## 本地开发

需要 Python 3.12.13 和 uv；默认旧链路还需要 Docker Engine。把 [`.env.example`](.env.example) 复制为 `.env.local` 并填写本地模型密钥；评估新链路时设置 `GUOJING_GUIDANCE_ENGINE=bounded`，可跳过 Docker 拉取。本机 HTTP 仅供离线后端调试。Android 联调必须使用可信 HTTPS 域名和专用客户端 CA。

本地默认库为 `sqlite:///./data/family.db`。若已有 `.env.local` 指向旧库，请先将 `GUOJING_DATABASE_URL` 指向新的空文件路径。迁移检测到旧库会停止，保留原库。

```sh
uv sync
uv run alembic upgrade head
docker pull python:3.12-slim
uv run uvicorn guojing.main:app --reload
```

本地 API 验证也需邀请码。生产用服务器上的 `deploy/admin.sh`，只允许代号 A 或 B。

```sh
uv run guojing-admin invite --label A
uv run guojing-admin devices
uv run guojing-admin usage
```

Android 构建时通过 `-PGUOJING_CLIENT_CA_FILE=/绝对路径/client-ca.pem` 指定专用客户端 CA 公开证书，另按构建类型设置 `-PGUOJING_DEBUG_API_BASE_URL` 或 `-PGUOJING_API_BASE_URL`。无配置的 Debug 包仅供离线界面测试。签发工具的开发依赖 `cryptography` 由 `uv sync` 安装。私钥和登记簿必须留在仓库与发布包之外。

## 接口与首次使用

- `POST /api/v1/devices/activate`：邀请码、安装 UUID、客户端随机秘密绑定本次安装；经 mTLS 核对安装标识后才兑换。
- 所有 `/api/v1/agent` 请求都要 `Authorization: Bearer <device_id>.<secret>`；会话相关请求还要 `X-Agent-Session-Token`。查询、SSE 与取消同时检查设备所有权；停用后拒绝请求，后台任务在 15 秒内取消。
- `POST /api/v1/agent/sessions` 和 `POST /api/v1/agent/sessions/{session_id}/runs` 成功响应保留 `schema_version=1.0`。提交前保存 `client_turn_id`；响应丢失可用 `GET /api/v1/agent/sessions/{session_id}/turns/{client_turn_id}` 找回任务。重新执行必须用新的请求编号。
- 每次手动请求下一步，先通过 `HEAD /api/v1/agent/sessions/{session_id}` 确认仍可继续。仅 204 放行，随后重新检查窗口。
- `GET /health` 检查进程；`GET /ready` 检查数据库、迁移、模型配置和后台处理器，旧链路另检查 Docker 镜像，不调用付费模型。`GET /internal/status` 仅本机访问，返回既有数字化队列及模型用量。

Android 首页按当前进度提示下一步。点“听一听”可以离线听说明，点“停止朗读”随时停下。没有可用的中文离线语音时，点“放大看”阅读。首次使用先在首页导出本机申请。维护者核验公钥指纹、签发并登记证书，手机导入成功后再粘贴邀请码并保存。点“没有邀请码怎么办？”可查看说明。更换已保存的邀请码需要二次确认。

保存后，首页会解释系统的“完全控制”提示。不同意可以选“拒绝”，已保存的邀请码仍会保留。开通后想收回权限，回到老牌子首页，点“界面指引服务”，在系统设置里关闭。

准备好后，爷爷奶奶可以这样用。

1. 在要用的应用里点“帮我”。如果挡住了内容，按住拖到另一边。
2. 选“找到扫一扫”“调大字体”“找到设置”“找到搜索框”之一，也可以自己写。核对应用名，确认页面没有隐私，再点“开始指引”上传当前截图。
3. 按提示自己操作。想再听一次点“重播”。没有语音时可以“放大”或“还原”，长文点“后文”翻页。做完可以直接点“结束”。需要确认结果或继续指引时，点“下一步”上传当前截图。提示完成后，点“完成”收起指引。

如果键盘推荐了刚复制的邀请码，误粘到求助框会被拦住。可以直接选一个目标，或点“清空重选”。应用不会主动清空剪贴板。两轮首次使用实测与局限见 [70 · Skydive 首次使用复测](docs/learning/70-skydive-first-use.md)。

“查结果”只查询原任务。仅服务明确返回 `404 turn_not_found` 且会话仍可用时，才允许另点“重新截图”。旧会话失效时，需重新点“帮我”并确认。明确的风险会让指引停下，仅保留重听或放大、翻页和结束。常见的转账、密码和验证码等输入会先在本机拦截。分屏、画中画或不明窗口遮挡时请先恢复全屏。保护依赖文字规则、模型判断和系统报告的窗口信息，不能识别所有风险。请勿在支付或包含隐私的页面使用。

有会话时关闭“悬浮入口”需确认结束，关闭状态在本机保留。更多实现与验收见 [69 · 长辈使用与安全暂停](docs/learning/69-senior-guidance.md)。

客户端只在本机加密保存邀请码，确认目标之后才联网激活，再核对目标窗口才截图。断网时先查回原任务，已结束就使用校验过的结果，进行中才恢复监听，不取消原任务或再次截图。恢复旧会话不会重放目标框。会话代次及 run/session 身份校验阻止迟到结果写回、展示或朗读。截图前后、上传前和显示前核对窗口及显示几何。设备停用、设备和全站额度用尽、服务繁忙有明确提示。卸载重装需撤销旧证书、重新配对和邀请。

后端按最近一次放行时间回收限流记录，每轮只从进程内存读取最近 6 步。正常完成的任务在内存中保存结果、结算设备额度后即可通知客户端，沙箱清理仍占用执行名额和会话锁。实现、离线性能对比及 Android 验收见 [68 · 首页与单步指引优化](docs/learning/68-guidance-efficiency.md)。

## 验证

```sh
uv run pytest
uv run ruff check .
uv run ruff format --check .
uv run mypy
uv lock --check
git diff --check
cd android && ./gradlew testDebugUnitTest lintDebug assembleDebug assembleDebugAndroidTest
cd android && ./gradlew connectedDebugAndroidTest
```

本机已安装支持 TLS 的 Nginx 时，可单独验证完整的合成请求链路。测试仅监听本机，临时生成证书、数据库和无个人信息的图片，不调用模型服务。

```sh
GUOJING_TEST_NGINX="$(command -v nginx)" uv run pytest -q tests/deploy/test_family_transport.py
```

真实 Docker 检查需显式设置 `GUOJING_RUN_DOCKER_TESTS=1`。付费 DeepSeek 合成评测需显式设置 `GUOJING_RUN_DEEPSEEK_EVALUATION=1`，通过 `GUOJING_GUIDANCE_ENGINE` 选择被测实现，目标是状态正确率 ≥90%、目标框 IoU≥0.5 的比例 ≥80%。现有合成集不能代替方案要求的复杂页面、拒绝、完成及多轮留出集。两台家人手机的并发、断网恢复、续期和撤销仍需另行验收。

详细本地步骤见 [后端启动与测试指南](docs/startup-and-testing.md)、[Android 启动与测试指南](docs/android-startup-and-testing.md) 和 [Android 真机验证教程](docs/android-real-device-validation.md)。真机教程从 USB 连接、构建安装和邀请码配置开始，覆盖新版首页、完整指引、断网恢复与大字体检查。模块学习记录见 [后端](docs/learning/59-deep-agent-backend.md)、[Android](docs/learning/60-android-agent-client.md)、[试点部署](docs/learning/61-cloud-pilot.md) 和 [Android 首页重构](docs/learning/64-android-home-redesign.md)。

支线研究：[Jev 图像与 Box 接入评估](docs/learning/62-jev-vision-evaluation.md)（2026-10-16）。建议先验证“视觉模型生成候选 + Jev 定位及核验”的混合方案；当前仅完成资料、代码和离线兼容性评估，尚未接入默认链路或取得真实模型效果数据。

[项目说明与代码审计](docs/project-audit-2026-11-06.md)（2026-11-06）涵盖架构、接口、数据、部署、验证证据及整改条件。原 2 项 P1、6 项 P2 已修复，见 [66 · 项目审计](docs/learning/66-project-audit.md) 和 [67 · 审计问题修复](docs/learning/67-audit-remediation.md)。2026-12-17 最新本地回归通过后端 219 项、Android JVM 115 项、Pixel 7 模拟器常规测试 33 项和独立全屏窗口检查 1 项。真实模型、Docker 和厂商设备场景仍须现场验收。

当前创建会话限制为每设备每分钟 6 次、最多 100 条未过期会话（已关闭也计数，默认保留 24 小时）；拒绝返回 429 和重试提示。数据库阻塞操作最多并发 4 个，SQLite 锁超时返回 503 `service_busy`。监控观察到接入连续暂停超过 10 分钟时告警，恢复后清除计时。

## License

本项目使用 [GNU General Public License v3.0](LICENSE)。

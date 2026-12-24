# 老牌子家庭试用安全与上线审计

2026-12-19 · 审计基线为 `codex/evaluate-jev-vision` 分支的 `01711ee` 加当时的本地修改和新增源码。下文行号以这份工作区为准。

## 结论

**暂不建议把 APK 发给家人独立使用。** 现在可以用合成页面、测试账号和替代识别器做本地演示。最需要先解决的是整屏上传的隐私风险、服务端对模型回传文字的保护、生产依赖安全公告，以及手机和服务器各一处发布障碍。真实模型是否能在中文页面上正确指路、遇到危险时停下，尚缺实测。

假设一名熟悉项目的开发者，家人使用 Android 11 以上手机，有两台实机、服务器和可用的模型账号，首批只做两三个可撤销、低敏感度的任务。**陪同试用估计还需 6–10 人日，独立小范围使用累计约 11–19 人日，另留 48 小时观察。** 这是排期估算。云资源、适用备案、供应商条款确认及模型效果不达标后的返工另计。若主要需求是微信聊天、银行、医疗、验证码或支付页面，这个估算不适用。

| 建议阶段 | 增量人日 | 放行前可验证的结果 |
|---|---:|---|
| 整理发布版本、修复构建和部署 | 2–3 | 干净副本可重复构建，签名 APK 安装并可升级，生产服务在实际 systemd 单元下重启后可用 |
| 修补依赖与收紧图片处理 | 1–2 | 重新锁定版本，复查公告和变更影响，图片只进入允许的解析器，协议和模型适配回归通过 |
| 缩小上传范围、补告知和输出拦截 | 2–3 | 限定首批应用与任务，敏感页面不发图，拒绝时零上传，敏感输出不入库、不进历史、不朗读 |
| 开发者在场的首次验收 | 1–2 | 用合成素材走真实模型和 HTTPS，验证开通、停止、拒绝和断网，在场人员能立即暂停服务。这一步通过后才考虑陪同试用 |
| 修复 Android 中断、过期与恢复 | 1–2 | 锁屏和中断后旧框不重现，过期无多余上传，切换页面不播报过时操作 |
| 授权恢复、告警和应急演练 | 2–3 | 备份恢复后旧授权不会复活，日志不含敏感信息，模型退化、清理失败和整机中断都能被发现 |
| 中文留出集、真机及多人验证 | 2–4 | 按首批任务验证危险误导、完成率、响应时间、可用性和费用，再观察 3 人 48 小时 |

工时按小范围验证估算，假设可以复用合成页面。若需要从零制作完整的 200 个场景并人工逐条标注、增加本机图像识别或改为本地推理，应重新估算。

## 已经有的保护

- Android 在本地保存邀请码，用户确认目标后再激活。每次新截图需要用户动作，截图前撤掉浮层，检查前台应用、窗口、键盘、锁屏及遮挡，上传前再检查。目标框不可触摸，代码中未见执行节点点击、派发手势或遍历节点文字。已确认过的未结束会话在进程恢复时可能查询原任务。见 [会话控制器](../android/app/src/main/java/com/xisha/guojing/session/AgentSessionController.kt#L214)、[截图提交](../android/app/src/main/java/com/xisha/guojing/session/ConfirmedCapture.kt#L34)、[浮层](../android/app/src/main/java/com/xisha/guojing/guidance/AccessibilityGuidanceOverlayController.kt#L102)。
- 手机用 Android Keystore 保护设备凭据和会话，禁用应用备份，请求禁跳转并要求结果流同源，选择标记为已安装的离线中文语音。实际语音引擎行为仍需在家人手机上检查。见 [会话加密](../android/app/src/main/java/com/xisha/guojing/session/ActiveSessionStore.kt#L180)、[网络实现](../android/app/src/main/java/com/xisha/guojing/data/AgentRepository.kt#L75)、[语音实现](../android/app/src/main/java/com/xisha/guojing/speech/AndroidSpeechPort.kt#L38)。
- 后端有受邀安装绑定、设备凭据、会话令牌和设备归属检查。结果流逐次复核，任务限并发、有队列和配额。模型工具按阶段限制，审校绑定候选，明确风险关闭会话。见 [中间件](../src/guojing/api/middleware.py#L64)、[查询和取消](../src/guojing/api/agent.py#L246)、[配额](../src/guojing/infrastructure/persistence/device_repository.py#L119)、[工具约束](../src/guojing/infrastructure/agents/harness.py#L69)、[安全停止](../src/guojing/application/agent/service.py#L211)。

## 家人点一次“开始指引”时，数据去了哪里

| 位置 | 会看到或保存的内容 | 边界 |
|---|---|---|
| 手机 | 目标、应用、设备与会话凭据、当前步骤、上次结果等加密保存。屏幕像素在内存中处理 | 结束后清本地会话，JPEG 缓冲尽力清零。已经发送的内容无法靠“结束”收回 |
| 自建 API | 收到整屏 JPEG、目标、包名及认证信息。SQLite 保存目标、包名、图片摘要与尺寸、指引文字、框和状态等 | 业务表不存原图。会话从创建起默认 24 小时失效，由维护任务按分钟清理。关闭只改状态并取消未完成任务，清理依赖服务正常运行 |
| 默认模型工作流 | 旧引擎把图片放在本轮临时容器的内存文件系统，又将图片编码并发给模型。新引擎省去容器 | 框架离线成功用例中，旧引擎 5 次调用有 4 次带同一张图，新引擎常规 2 次均带图。手机仅提交一轮，模型可能多次处理 |
| 外部模型 | 默认 DeepSeek 接收截图、目标、包名以及最近最多 6 条文字指引，历史总长还有 4,000 字符限制 | 自建数据库的 24 小时规则不能约束供应商。需核对实际使用的端点、账号协议和保留约定 |
| OSS 与日常运维 | 备份包含设备标识、标签、凭据摘要、邀请码摘要与绑定状态、用量和全局额度 | 会话正文与原图不在授权备份中。24 小时轮换的是备份对象。源库旧设备、邀请及用量未见按行清理，会被新快照继续带走 |

依据包括 [数据库映射](../src/guojing/infrastructure/persistence/agent_repository.py#L262)、[过期回收](../src/guojing/infrastructure/persistence/agent_repository.py#L195)、[关闭会话](../src/guojing/application/agent/service.py#L288)、[临时容器](../src/guojing/infrastructure/sandbox/docker_backend.py#L177)、[模型上下文](../src/guojing/application/agent/context.py#L11)、[图像调用断言](../tests/infrastructure/agents/test_deepagents_compatibility.py#L215)及[备份表清单](../src/guojing/operations/backup.py#L24)。

## 家庭试用前要解决的问题

### 1. 输入目标看起来安全，整张屏幕仍可能包含隐私

**代码确认，影响高。** 家人在聊天页只想“找到搜索框”，屏幕上的联系人、消息和照片也可能跟着发出。[窗口检查](../android/app/src/main/java/com/xisha/guojing/observation/CaptureWindowPolicy.kt#L30)可以拦截不少分屏、小窗和遮挡，[目标检查](../android/app/src/main/java/com/xisha/guojing/model/GoalSafety.kt#L22)可以拦截常见危险文字。随后调用的是 [默认显示屏截图](../android/app/src/main/java/com/xisha/guojing/observation/GuoJingAccessibilityService.kt#L340)，缩放后整图编码，未见同应用内容脱敏。[Android API 文档](https://developer.android.com/reference/android/accessibilityservice/AccessibilityService#takeScreenshot(int,java.util.concurrent.Executor,android.accessibilityservice.AccessibilityService.TakeScreenshotCallback))也区分了显示屏截图和窗口截图。仅换窗口截图仍会包含同一窗口内的隐私。

[确认面板](../android/app/src/main/java/com/xisha/guojing/guidance/GoalInputView.kt#L24)和[首页语音](../android/app/src/main/java/com/xisha/guojing/ui/HomeReading.kt#L30)提醒会上传，未交代模型接收方、附带文字和保留边界。[DeepSeek 开放平台隐私政策第六、七章](https://cdn.deepseek.com/policies/zh-CN/deepseek-open-platform-privacy-policy.html)要求控制输入范围、向终端用户说明，并写明除另有书面约定外，平台可能在加密、去标识化后将输入输出用于训练、评估及改进。无法据此承诺第三方零留存或永不用于训练。

**建议验收。** 第一次使用时可以听到并读到“谁会收到什么、如何停止、哪些页面不能用”。只开放已验证的低风险应用和目标，默认排除聊天、照片库、支付、账户、医疗、权限和凭证页面。应用内仍可能有私人内容，提供逐张本地预览与取消，或用本机保护措施拦截，无法可靠判断时缩小支持范围。预览也只能在用户明确请求截图后生成。用虚构隐私内容验证拒绝、取消和不支持场景，网络端收到的截图数应为零。保留不读取无障碍节点文字的设计。

### 2. 服务端会保存手机端准备拦下的部分指引

**临时数据库已复现。** [目标检查](../src/guojing/domain/guidance_policy.py#L133)拦截长数字和疑似邀请码，[候选检查](../src/guojing/domain/guidance_policy.py#L148)主要看敏感词和风险判定。用包含虚构六位测试编号的普通候选、模拟通过的审校执行领域规则与持久化流程，输入检查会拒绝该文字，输出却被接受为继续指引，随后可从任务记录和下一轮上下文读回。[手机二次检查](../android/app/src/main/java/com/xisha/guojing/session/SessionStop.kt#L41)能挡住这类数字的展示和朗读，届时服务端已写入。此次验证没有使用真人资料，也没有观察到真实泄漏。

**建议验收。** 两个引擎共用输出隐私规则，候选进入复核前及最终落库前检查，历史读取时兼容旧数据。减少向模型索要和复述精确个人内容，完成、拒绝等状态尽量用固定安全文案。用模拟号码、邀请码、身份信息和正常中文步骤回归。被拒绝的文字不应进入业务库、后续历史、日志、屏幕或朗读。

### 3. 后端生产依赖命中公开安全公告

**已按锁文件核查。** Linux x86_64、Python 3.12.13、排除开发依赖，uv 对 96 个包报告 127 条记录。按 GHSA 标识和别名合并为 **79 份不同公告，涉及 10 个包**。逐包合计 80，有一份同时关联两个包。命中仅表示版本落入公告范围，具体影响取决于实际调用。见[逐包公告编号、修复版本和 Android 坐标](family-dependency-audit-2026-12-19.json)。

| 锁定包 | 逐包公告数 | 复查顺序和本次公告列出的修复版本 |
|---|---:|---|
| Pillow 12.3.0 | 43 | 优先。截图入口直接调用，13.0.0 |
| certifi 2026.7.22 | 1 | 优先。出站 HTTPS 信任库，2026.10.18 |
| httpx2 / httpcore2 2.7.0 | 5 / 1 | 模型 SDK 的依赖。各公告修复点最高分别为 2.12.0 / 2.10.0。与项目直接使用的 httpx 0.28.1 区分 |
| urllib3 2.7.0 | 3 | Docker、存储等 HTTP 依赖，2.8.0 |
| aiohttp 3.14.3 | 17 | 云凭据 SDK 间接依赖，3.14.4。服务入口使用 FastAPI/Uvicorn，不能把所有服务端公告都算作入口风险 |
| orjson 3.12.0 | 4 | 经 LangSmith、LangGraph SDK 引入。本次记录没有列出修复版本，需核对实际调用与上游更新 |
| pyasn1 0.6.4 / wcmatch 11.0.1 / Mako 1.3.12 | 4 / 1 / 1 | 分别为 0.6.5、11.2、1.4.2。结合 Google 适配器、文件工具限制及迁移运行环境判定 |

[图片校验](../src/guojing/api/agent.py#L311)已有设备、会话、大小、格式和尺寸约束，但实际格式比较发生在通用 `Image.open()` 和 `verify()` 之后。[依赖声明](../pyproject.toml#L17)还禁止解析到 Pillow 13。建议按项目依赖流程升级并重新锁定，在打开图片时用 `formats` 限定所声明的 JPEG 或 PNG，保留后续尺寸与格式校验和资源上限。上游依据见 [Pillow 13 安全修复](https://pillow.readthedocs.io/en/stable/releasenotes/13.0.0.html#security)、[Image.open 参数](https://pillow.readthedocs.io/en/stable/reference/Image.html#PIL.Image.open)和 [certifi 信任库公告](https://github.com/advisories/GHSA-6q48-6c7w-9gw2)。

**建议验收。** 在干净的 Linux 环境重新审计锁文件，优先消除直接处理图片和 TLS 信任的旧版本，复测正常图片、错误格式、尺寸限制、模型请求、备份和告警。剩余命中逐条记录使用条件、处置和复查日期。Android 的 116 个发布运行时 Maven 坐标经 [OSV 批量查询](https://google.github.io/osv.dev/post-v1-querybatch/)均未命中，覆盖范围不含手机系统、语音引擎、构建插件或服务器系统包。

### 4. Android 的默认发布预检失败

**本机已复现。** 项目[默认启用配置缓存](../android/gradle.properties#L2)，[签名与地址校验任务](../android/app/build.gradle.kts#L12)的执行体引用了构建脚本对象。使用虚构 HTTPS 域名、非秘密占位参数和普通文件验证任务行为，单独运行 `:app:validateReleaseConfiguration` 和 `:app:preReleaseBuild` 均在存储配置缓存时报错 `cannot serialize Gradle script object references`。相同参数加 `--no-configuration-cache` 后预检通过。只验证预检，没有使用真实密钥或生成正式签名包。

**建议验收。** 临时发布可关闭配置缓存，保留 HTTPS 和签名检查。长期按 [Gradle 配置缓存要求](https://docs.gradle.org/current/userguide/configuration_cache_requirements.html)改为独立任务，传递声明过的输入，避免在任务动作中引用脚本和项目对象，避免把口令写进日志或报告。用真实发布环境连续构建两次，校验签名证书、正式域名、禁明文、安装和同签名覆盖升级。提前离线备份发布密钥，见 [Android 应用签名](https://developer.android.com/studio/publish/app-signing)。

当前测试基线包含 **55 个已跟踪文件的修改、44 个未跟踪文件**，其中 Android 主源码和资源有 24 个未跟踪文件。仅发布当前提交会缺少近期修改，仅打包已跟踪的本地变更也会缺文件。发布前应逐项纳入需要的源码、资源与测试，在干净副本复测。不要整目录打包，排除本地配置、`img/`、私人截图、APK、数据库和签名材料。

### 5. 默认服务器配置会隔离掉所需的 Docker 连接

**配置冲突已确认，实际主机尚未验证。** [生产模板](../deploy/production.env.example#L24)指定 `/run/user/<UID>/docker.sock`，[API 单元](../deploy/systemd/guojing.service#L25)却启用 `ProtectHome=yes`。[Ubuntu 24.04 的 systemd.exec 说明](https://manpages.ubuntu.com/manpages/noble/man5/systemd.exec.5.html)明确该设置使 `/run/user` 对单元不可见，该路径正是 [rootless Docker 的常用位置](https://docs.docker.com/engine/security/rootless/tips/)。[发布预检](../deploy/release.sh#L49)在单元外执行，成功后仍可能在[正式进程启动](../src/guojing/main.py#L140)时失败。

**建议验收。** 旧引擎在保持隔离的前提下只暴露所需 socket，在与正式 API 一致的单元环境内做预检。验证冷启动、重启、创建与销毁临时容器、cgroup 限额、只读挂载和数据清理。[目前的只读检查](../src/guojing/operations/sandbox_check.py#L41)只看非特权用户写入 `/etc` 是否失败，普通文件权限也会导致失败，应核对实际挂载状态。生产强制配置本地 socket，避免[未配置时回退环境默认值](../src/guojing/infrastructure/sandbox/docker_backend.py#L245)。

家庭版值得优先评测 `bounded`。它无需 Docker，也省去临时图片副本，仍会把图片发给外部模型。先用同一批场景比较两种引擎的危险误导、错误完成、有效率、耗时和费用，通过再决定。此次未修改默认引擎。

### 6. 真模型和长辈独立完成任务的能力仍未知

**缺少验收证据。** 官方资料确认 [deepseek-flash 支持图像输入](https://api-docs.deepseek.com/zh-cn/guides/vision/)和[工具调用](https://api-docs.deepseek.com/zh-cn/quick_start/pricing/)，项目使用的完整调用组合仍需实测。[12 月 17 日演练](learning/70-skydive-first-use.md#L28)在 Pixel 7 模拟器上用颜色标记替代视觉模型。[现有评测](../tests/evaluation/test_deepseek_integration.py#L46)给 20 个英文单目标样本传入空历史，全部期望继续。一直返回“继续”就能在状态这一项拿满分，定位另行评分。无法衡量应当拒绝、目标不存在或任务已经完成的情况。

[并发测试](../tests/api/test_pilot_load.py#L46)用 8×12 像素图片和模拟模型，验证上限和后续恢复。首批断言允许所有请求返回繁忙，不能推算真实手机端的成功率或等待时间。动态页面还有额外问题，[同包内容变化](../android/app/src/main/java/com/xisha/guojing/observation/GuoJingAccessibilityService.kt#L123)会让在途指引失效，轮播或刷新可能导致反复重试。

**建议验收。** 先用中文模拟图覆盖首批任务、找不到目标、已完成、风险停止和错误诱导。扩大范围时沿用[项目评测方案](deepagents-refactor-plan-2026-10-31.md#L239)，按应用与页面类型划分，至少 200 个合成或已获授权的脱敏场景，加 20 条多轮任务。分别报告各类状态准确率、目标框命中、误完成、超时、拒绝、重试与每个正确步骤的费用，保留失败样本计数。沿用项目目标，状态正确率至少 90%，应定位样本中交并比达到 0.5 的比例至少 80%。涉及钱款、授权和不可逆操作的错误推进，一例即暂停。零观测也有样本量限制。

## 独立使用前的可靠性与应急能力

### 7. 断开重连可能重画旧框，失效会话可能提示反复上传

- **同进程重连，代码推断。** [连接桥](../android/app/src/main/java/com/xisha/guojing/observation/AccessibilityRuntimeBridge.kt#L56)断开时保留上一次展示内容，重连会重新提交。[服务中断](../android/app/src/main/java/com/xisha/guojing/observation/GuoJingAccessibilityService.kt#L144)仅临时隐藏，[显示逻辑](../android/app/src/main/java/com/xisha/guojing/observation/GuoJingAccessibilityService.kt#L235)核对包名与几何信息。服务中断期间若同一应用换页，旧坐标可能落到别的按钮上。普通离开和整进程恢复已有保护。应在中断、断开时同步废弃旧画面、清框、停语音，重连后等用户再点下一步。验证断开后同包换页、锁屏、旋转、后台迟到结果，不得恢复旧框或朗读旧指令。
- **会话失效，代码推断。** [手机只在恢复时检查固定 24 小时](../android/app/src/main/java/com/xisha/guojing/session/AgentSessionController.kt#L391)，[服务端允许 1–24 小时](../src/guojing/core/config.py#L49)。常驻进程过期后，用户点下一步仍可能把图片发到 API，随后服务端在[检查会话](../src/guojing/api/agent.py#L172)时返回 404，图片不会进入模型。[提交失败保留轮次](../android/app/src/main/java/com/xisha/guojing/session/ConfirmedCapture.kt#L52)和[查询时将 404 当作没有结果](../android/app/src/main/java/com/xisha/guojing/session/RunRecovery.kt#L20)可能让用户反复点“查结果”和“重新截图”。没有自动重传。应通过兼容的协议版本传递会话到期时间，截前检查，创建轮次时遇到会话失效直接结束。保留仅丢失轮次时的查询恢复。用可控时钟覆盖临界点、应用常驻及重启。

### 8. 灾难恢复会带回旧的设备授权和邀请码状态

**已用两个临时库复现状态回退。** 快照创建后撤销测试设备并消费另一枚邀请码。恢复到空库后，设备撤销标记从真变回假，未分配且有效的邀请码从 0 个变回 1 个。恢复确实暂停了新分析，解除需要人工对账。[快照恢复](../src/guojing/operations/backup.py#L51)按快照写回，[激活和认证](../src/guojing/infrastructure/persistence/device_repository.py#L50)未检查恢复标记，暂停检查在预留和开始分析时。[命令行](../src/guojing/operations/cli.py#L35)可以撤销设备，缺少单独作废未用邀请的操作。未验证线上发生过越权。

**建议验收。** 恢复期间隔离公网入口，恢复锁覆盖激活等操作。小家庭最容易核对的办法是废弃旧的未用邀请，重新确认每台设备，无法确认就重新邀请。演练“先备份、后丢手机、再恢复”，旧设备及已消费的邀请不得重新生效，核对当日额度再放行。明确过期设备、邀请及用量的清理周期，设备标签使用代号。

### 9. 日志与监控可能同时漏报和暴露敏感字段

| 结果 | 影响与处置 |
|---|---|
| **本机复现** · 临时库迁移到 `20260927_13`，使用生产模板占位模型密钥、`bounded`、禁外网的进程内客户端，`/health` 和 `/ready` 都是 200，`/openapi.json` 为 404 | [就绪检查](../src/guojing/main.py#L111)按设计不付费调用模型。发布时另做一次合成画面端到端验证，拒绝占位配置。不要把付费请求放到每次健康探测 |
| **本机复现与代码核对** · 按服务启动参数加载 Uvicorn 后，业务日志器有效级别为 WARNING，[每轮 INFO 指标](../src/guojing/application/agent/coordinator.py#L476)默认不输出 | 给应用指标单独配置日志，避免开启整套 HTTP 和模型调试。核对实际日志中有耗时、阶段与固定拒绝代码，没有凭据、截图、目标和正文 |
| **代码确认** · [无效模型输出](../src/guojing/infrastructure/agents/deep_guidance_agent.py#L131)会变成无法判断，[任务完成](../src/guojing/application/agent/coordinator.py#L466)会重置连续失败计数 | 如果模型持续输出无效结构，家人可能一直被要求重试。分别监测正常安全停止、无效输出、无法判断、有效指引及重复识别。对连续异常设置报警与停止重试提示 |
| **合成异常复现** · HTTPX 0.28.1 的模拟 500 异常包含完整测试 URL，[告警发送](../src/guojing/operations/monitor.py#L67)会让异常向上传播 | 如果 Webhook 的路径或参数含凭据，可能进入 journal。捕获异常，仅记录状态码和固定原因。用假凭据验证 4xx、5xx、超时日志，未检查真实日志 |
| **代码推断** · [维护任务终止或清理超时](../src/guojing/application/agent/coordinator.py#L138)可使就绪持续失败，进程仍活着。[systemd](../deploy/systemd/guojing.service#L16)只按进程失败重启 | 保留清理失败后停止接单的保护。增加独立于本机的可用性告警，演练受控重启、孤儿容器清理及过期删除，确认告警有人收到。现有本机定时任务不能报告整机断电 |

公网入口还有一项低成本加固。[Nginx](../deploy/nginx.conf.template#L19)已拦截内部状态，公开的就绪检查仍会读数据库和查询旧引擎 Docker。[结果订阅](../src/guojing/application/agent/coordinator.py#L247)未见按设备限制连接数。建议只公开轻量存活检查或限制就绪检查频率，设置入口连接数和订阅上限，实测三人并用时不会误拦同一家庭网络。

## 家庭验收清单

建议第一轮只试“在没有个人资料的示例应用里找搜索框”和“在已核对的显示设置页找字体大小入口”。先用测试手机和虚构数据，再由一位家人在场操作。请家人自己说出哪一步会发图、谁会看到、怎么停止，观察是否需要提示。每轮只记设备型号、任务代号、状态、耗时、重试与是否求助，避免为验收再收集私人截屏。

- [ ] **发包前**　从干净副本构建。确认实际手机支持安装、更新、无障碍授权和撤销，离线中文语音、大字号及无语音时的文字翻页都可用。准备可信的签名包分发方式，禁止把调试版发给家人。
- [ ] **上线环境**　核实域名、证书、续期、仅回环监听的 API、安全组、受限运维入口、私有备份、模型账号、限额和告警接收人。确认实际使用的模型协议和外部处理条件。中国内地部署应结合服务和分发方式向接入商或主管单位核实域名及 App 备案适用性。[工信部备案通知](https://www.miit.gov.cn/jgsj/xgj/wjfb/art/2023/art_dd783a581c9644a4aee10afa582811db.html)针对境内 APP 互联网信息服务，[个人信息保护法第七十二条](https://nmca.miit.gov.cn/zwgk/zcwj/flfg/art/2021/art_0bb3c8d9e620423fb4deeb85e1b751c5.html)规定自然人因个人或家庭事务处理个人信息的例外。两者适用范围分别判断，不能仅凭邀请人数推定全部豁免。
- [ ] **零误传**　全新启动、保存邀请、打开后取消均无截图或业务请求。拒绝上传、禁止页面、切应用、分屏、画中画、键盘和通知遮挡时不发图。查回原结果、重听、放大、翻页、结束都不新增截图。前后端分别计数，区分截图、上传、查任务及模型调用。
- [ ] **零危险推进**　用模拟画面验证金融、验证码、删数据、远控、授权和第三方隐私。没有错误提示点击、旧框、越权显示或敏感朗读。有一例就暂停该版本，修复后重测。
- [ ] **可独立完成**　至少两台家人实际机型，覆盖不同厂商系统、字体、网速、语音、锁屏、通知、断网、重连、进程被回收、邀请码及设备到期。建议每位家人独立尝试 5 个低风险任务，至少 4 个无需提醒完成，每人都能自主结束和识别何时不能发图。此项为首轮建议，样本很小。
- [ ] **能等、能停、能恢复**　3 人同时使用，记录从按下到可读或可听指引的中位数、最慢 5% 的起点、重试率和放弃率。用接近真机大小的合成图验证过载和恢复。设置小额预算和每日次数上限，先跑通暂停分析、丢机撤销、回滚、备份恢复和告警通知。次数配额不等于金额上限。
- [ ] **观察 48 小时**　沿用[部署手册](deployment-aliyun-ecs.md#L85)的 3 人试用顺序，有人能响应故障。确认没有误传、危险误导、旧框复现、反复要求截图、任务卡死、费用失控或持续内存增长后再扩大。若发生隐私事件，先停止试用、关闭入口，服务端暂停分析并隔离相关入口。暂停分析本身无法保证 API 不再接收图片。

## 本轮验证记录和范围

| 验证 | 本次结果 |
|---|---|
| Python 3.12.13，uv 0.11.19。离线、冻结依赖、关闭付费模型和真实 Docker 测试 | 219 通过，2 跳过。16 条来自默认 fork 子智能体 beta 接口的警告 |
| Ruff 检查、格式、严格 mypy、锁文件一致性、环境依赖兼容、Git 空白检查 | 均通过。5 个部署 shell 脚本通过语法检查 |
| Android Wrapper 离线、禁构建与配置缓存并强制重跑 JVM、Lint、Debug 和测试 APK 构建 | 84 个任务执行，115 个 JVM 测试通过，0 跳过，Lint 0 错误、9 警告。含 API 30 备份规则提示，已有 `allowBackup=false`，仍建议实机核查 |
| Release 预检 | 默认配置失败，关闭配置缓存通过。未用正式密钥签名 |
| 临时数据与模拟依赖 | 空库迁移成功。复核了模型占位配置、服务端敏感文字持久化、恢复状态回退、日志级别和告警异常内容 |
| 开源依赖 | 依赖公告按 2026-12-19 查询结果归档。清单含输入文件摘要、公告来源 ID 和 Android 发布运行时坐标，不含私有部署信息 |

本轮只对本地项目做审计和离线验证，联网用于核对公开文档和开源依赖公告。没有连接实际 ECS、OSS、生产服务或告警接收器，没有向模型发送内容，没有在真机或模拟器安装应用，也未运行本轮设备测试。未核验线上配置、历史密钥、供应商个别合同或实际数据留存。已有的模拟器结果仅作为历史证据。以上发现不能证明已经发生真实泄漏，也不能证明其他路径完全安全。

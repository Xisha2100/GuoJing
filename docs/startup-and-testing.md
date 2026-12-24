# 后端启动与测试

## 本地启动

使用 Python 3.12.13 和 uv。默认 `GUOJING_GUIDANCE_ENGINE=legacy_hardened` 需要正在运行的 Docker Engine 和已经拉取的 `python:3.12-slim` 镜像。复制根目录 `.env.example` 为 `.env.local`，把 `GUOJING_DEEPSEEK_API_KEY` 替换为个人测试密钥；文件不入库。显式改为 `bounded` 可测试正常 2 次、最多 4 次调用的双阶段视觉链路，此时跳过 Docker 拉取，不需 Docker 服务。

```sh
uv sync
uv run alembic upgrade head
docker pull python:3.12-slim
uv run uvicorn guojing.main:app --reload
```

本地默认 `sqlite:///./data/family.db`。首次升级前先把现有 `.env.local` 中的旧路径切到新空库。家庭版迁移会拒绝已有试点数据的库。SQLite WAL 在迁移时开启。第二个连接同一数据库的 API 进程会因独占锁而拒绝启动。`GET /health` 只说明进程可响应；`GET /ready` 检查数据库、迁移、模型配置和处理协程，不调用模型。旧链路另检查 Docker 镜像，生产须使用部署手册中的 rootless Docker、固定镜像 digest 与受限配置。未知引擎值启动失败；切换需重启服务，没有请求级自动回退，也无需数据库迁移。

## 邀请及接口验证

```sh
uv run guojing-admin invite --label A
uv run guojing-admin devices
uv run guojing-admin usage
```

本机 HTTP 只用于后端调试。Android 联调须先完成[独立的客户端证书签发与白名单安装](deployment-aliyun-ecs.md)。配对与保存邀请码均不联网，确认目标后才用本次安装 UUID 与客户端生成的随机秘密兑换设备。`POST /api/v1/devices/activate` 请求体字段为 `schema_version=1.0`、`invitation_code`、`installation_id`、`device_secret`。邀请码在 30 分钟内首次兑换，成功后相同三元组可在 5 分钟内重取结果。其他安装不能重用邀请码。开发时可用脚本生成 UUID 和秘密，且不得在 shell 历史或日志记录真实凭据。

所有 `/api/v1/agent/*` 请求需 `Authorization: Bearer <device_id>.<secret>`。已有会话的 run、GET、SSE、DELETE 还需 `X-Agent-Session-Token`。创建会话的请求示例：

```json
{"schema_version":"1.0","client_session_id":"11111111-1111-4111-8111-111111111111","goal":"帮我找到扫一扫","target_package":"com.tencent.mm"}
```

创建 run 仍使用 `client_turn_id`、`image_media_type`、`screen_width`、`screen_height`、`screenshot_base64`。图片接受 JPEG/PNG，解码后最多 8 MiB，单边最多 4096 像素；后端按实际接收的 HTTP 字节限制为 12 MiB。上传响应丢失时，用 `GET /api/v1/agent/sessions/{session_id}/turns/{client_turn_id}` 查原任务；重复提交相同编号不再执行模型。新的模型执行使用新编号。SSE `/api/v1/agent/runs/{run_id}/events` 与 `GET /api/v1/agent/runs/{run_id}` 返回同一状态。

后续每一步在截图前调用 `HEAD /api/v1/agent/sessions/{session_id}`，收到 204 才可继续。查询轮次仅 `404 turn_not_found` 可在用户再次点击后重截，其他 404 结束旧会话。

邀请码兑换按已核验的安装标识限制每分钟 5 次，本地开发按 IP 限制每分钟 5 次，创建设备任务每分钟 6 次。单设备同时仅一个未完成任务。额度在入队时预留；开始模型调用前排队超时、取消或拒绝会退还。模型调用后即使失败也计一次。北京时间零点换日。实际成本还要结合每轮 token 汇总和模型价格估算。

## 检查命令

```sh
uv run pytest
uv run ruff check .
uv run ruff format --check .
uv run mypy
uv lock --check
git diff --check
```

默认测试无需网络、模型或数据库服务。真实 Docker 隔离验收仅在明确允许创建短时测试容器时运行：

```sh
GUOJING_RUN_DOCKER_TESTS=1 uv run pytest -q tests/infrastructure/sandbox/test_docker_integration.py
```

付费模型评测使用合成数据，不上传真实用户截图：

```sh
GUOJING_GUIDANCE_ENGINE=bounded GUOJING_RUN_DEEPSEEK_EVALUATION=1 uv run pytest -q tests/evaluation/test_deepseek_integration.py
```

将引擎改为 `legacy_hardened` 可在同一合成集上对照旧链路；旧链路每个样本独立创建和销毁沙箱，新链路不访问 Docker。评测门槛是状态正确率至少 90%，目标框 IoU≥0.5 的比例至少 80%；这项评测仍须在提供真实模型密钥后实际运行。模型调用数不等于真实速度或质量改善，默认切换还需[重构方案](deepagents-refactor-plan-2026-10-31.md)中的留出集和真机验收。

## 故障及恢复

`GET /ready` 返回 503 时，先在服务器本机看 `/internal/status` 与 `journalctl -u guojing`，然后检查数据库迁移版本、磁盘、模型配置和工作协程。旧链路再检查 rootless Docker socket 与镜像；其容器清理失败会停止接受新分析，排除 Docker 故障后按部署手册重启服务清理同部署标签的遗留容器。新链路不会因 Docker 未安装而不可就绪。家庭版生产不提供 OSS 自动备份和授权恢复。API 重启后需重新开始会话，授权库丢失时需撤销旧身份、重新配对。

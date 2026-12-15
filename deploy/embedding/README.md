# deploy/embedding — 隔离 CPU embedding 端点（#229 并发硬化）

## 这是什么

`embedding.py` 是运行在**运行机**（192.144.137.185）上的独立 CPU embedding HTTP 服务，监听
`61462`，供 WeKnora app / 质检评分 / 进化测评等调用。它**不随主应用 Docker 镜像构建**，而是以
systemd 单元 `linggan-knowledge-embedding.service` 直接在宿主机 venv 里运行。

## 为何放在 deploy/ 而非主线

历史上这个文件从未纳入 git，只存在于运行机 `/home/ubuntu/weknora-finance-poc/embedding.py`。
2026-12-15 运行机磁盘写满、SSH 不可达，暴露了「运维关键文件无版本备份」的风险：一旦运行机
救不回来，这个承载 #229 并发修复的文件就永久丢失。本目录是把它纳入版本控制的补救。

## #229 修复了什么

原版用单线程 `HTTPServer`，三类故障：

1. **串行化** —— 一次只处理一个请求，并发延迟线性增长（实测 12 并发末位 4197ms，是首位的 5x）。
2. **TCP 拒绝** —— `request_queue_size=5`，accept backlog 满即拒连（TCP_CONNECT_FAIL），拖垮共享
   该服务的无关 QA/测评流量（wedge 事故）。
3. **无存活探针** —— 没有 `/health` 路由，`GET /health` 返回 501，监控无法区分「慢」与「死」。

修复**只改服务层**，模型 / token / 校验 / 响应字节逐字不变：

- `ThreadingHTTPServer`（accept backlog 5 → 128）
- `threading.Semaphore(核数)` 限制并发推理：连接立即被接受，推理在进程内排队（廉价、可观测），
  而非在 TCP 层被拒
- 新增 `/health` 路由
- JSONL 证据写入加锁（多线程下让不变量显式，而非依赖 O_APPEND 的平台细节）

**为何 threads=1 保留**：fastembed 的 `.embed()` 经验证并发线程安全（12 worker 结果逐元素等同
串行，3.03x wall-clock 加速，ONNX 推理期间释放 GIL）。吞吐来自请求级并发，而非单请求内的 ONNX
多线程；4 核机上 4 个并发单线程推理即打满所有核，再提 `threads` 会过订阅、拖慢每个调用方。

LOAD_PROOF=PASS 且有鉴别力：同负载下旧版 CONN_FAIL 16/96 + health p50 1.3s，新版 0 失败 + 2.9ms。

## 部署

- **路径**：`/home/ubuntu/weknora-finance-poc/embedding.py`
- **单元**：`linggan-knowledge-embedding.service`（已硬化；env
  `WEKNORA_EMBEDDING_MODEL_DIR=/opt/linggan-knowledge-embedding/model`）
- **venv**：`/opt/linggan-knowledge-embedding/venv/bin/python`
- **端口**：`61462`（生产）；canary 用 `61499` 在隔离目录验证后再 swap
- 改 embedding 后必先证输出逐字节同一（canary 61499 比对生产 61462）再重启单元
- ⚠️ 同名同端口的 `weknora-embedding.service` **缺** `WEKNORA_EMBEDDING_MODEL_DIR` env → 模型加载
  即崩（永远到不了 bind），已 stop+disable，**勿启用**（零 failover 价值；可逆 `enable --now`）

## 校验状态（诚实标注）

本副本来自本地 2026-12-14 的 #229 部署源（经 `swap229.sh` 部署、LOAD_PROOF=PASS 验证通过），
特征齐全：`ThreadingHTTPServer`×3、`Semaphore`、`/health`、backlog 注释均在。

**其与运行机线上版的逐字节 sha256 一致性，待运行机 SSH 恢复后补做校验**（当前运行机磁盘满、
sshd 无法 fork 会话，不可达）。若届时线上版与此不同，以线上版为准更新本文件。

## 仍缺失、待补的运维文件

审计（构建机全新 clone github/main）确认以下文件也从未进 git、只在运行机，待 SSH 恢复后一并纳入：

- `compose.yaml` —— 服务编排（8 容器的 run 参数 / network alias / healthcheck）
- 根 `.dockerignore` —— 被 `.gitignore` 第 2 行 `.*` 规则吞掉（`intent-engine/.dockerignore` 已
  force-add 在册，根级仍缺）

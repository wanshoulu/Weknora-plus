# deploy/embedding — 隔离 CPU embedding 端点（#229 并发硬化）

## 这是什么

`embedding.py` 是隔离的 CPU embedding HTTP 服务，默认监听 `61462`，供 WeKnora app / 质检评分 /
进化测评等调用。历史上它以 systemd 单元 `linggan-knowledge-embedding.service` 直接在运行机
venv 里运行；现在也可以通过 `docker-compose.plus.yml` 的 `embedding` 服务（`Dockerfile`）
以容器方式启动，环境变量可覆盖监听地址、端口、模型目录和 token：

- `WEKNORA_EMBEDDING_BIND_HOST`（容器内默认 `0.0.0.0`）
- `WEKNORA_EMBEDDING_PORT`（默认 `61462`）
- `WEKNORA_EMBEDDING_ROOT`（默认脚本所在目录）
- `WEKNORA_EMBEDDING_MODEL_DIR`、`WEKNORA_EMBEDDING_MODEL`
- `WEKNORA_EMBEDDING_TOKEN`（未设置时沿用 `private/embedding-token` 文件）
- `WEKNORA_EMBEDDING_LOCAL_FILES_ONLY`（默认 `true`）

通用一键部署见 `../PLUS_DEPLOY.md`；下面保留运行机 systemd 部署的历史记录。

> 默认模型 `BAAI/bge-small-zh-v1.5` 输出 **512 维**。`docker-compose.plus.yml` 会同时设置
> `QWEN_EMBEDDING_DIM=512` 和 `INTENT_EMBEDDING_ROUTE=qwen3.7-text-embedding`，供 graph-builder
> 正确创建向量索引；若改用外部 1024 维模型，请同步调整这两个变量。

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

## 校验状态（2026-12-16 SSH 恢复后已补做）

首次入库（commit `4759732`）时运行机磁盘满、SSH 不可达，本副本取自本地 2026-12-14 的 #229
部署源，当时诚实标注「与线上逐字节一致性待校验」。SSH 恢复后已补做校验，**发现并修正了一处差异**：

- 用 `sha256sum` 对比运行机线上 `/home/ubuntu/weknora-finance-poc/embedding.py`（sha `421180f5…`，
  157 行，纯 LF）与首次入库版（sha `15275156…`）：**逐字节不同**。
- `diff` 定位**唯一差异在第 70 行**的模型 fallback 默认路径：
  - 首次入库版（本地副本，陈旧）：`/home/ubuntu/worktrees/knowledge-factory-m1-probes/.m1-local/embedding-model`
  - 运行机线上版（正确）：`/opt/linggan-knowledge-embedding/model`
- 根因：本地副本取自 `fix-bge/embedding.py`（12-14 18:07 建），**早于**同目录 `fix-fallback-path.sh`
  （12-14 21:51）对 fallback 路径的 sed 修正；线上跑的是修正后版本。这正是本文件早已记录的
  「fallback 模型路径陈旧 → 任何不设 `WEKNORA_EMBEDDING_MODEL_DIR` 的新单元都会重蹈崩溃」的坑，
  只是这次陈旧的是**入库副本自身**。
- 处置：**以线上版为准**更新本文件（现 sha `421180f5…`，与线上逐字节一致）。#229 服务层特征
  （`ThreadingHTTPServer`×3、`Semaphore`、`/health`、backlog 注释）在两版中均在，本次只修 fallback。

## 配套运维文件（同批纳入）

- `../compose.yaml` —— 8 容器编排（**参考拓扑，已陈旧**，现役以 `../live-deploy-params.json` 为准）
- `../live-deploy-params.json` —— 现役 4 容器 `docker inspect` 提取的权威部署参数
- `../README.md` —— deploy 目录总说明

> 根 `.dockerignore` 经审计确认运行机上也**不存在**（构建走自足的 `Dockerfile.app.graph`），
> 故非真缺口，不再列为待补。

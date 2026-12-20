# deploy/ — WeKnora Graph 预览栈的部署真相

> **面向外部用户的一键部署请见 [PLUS_DEPLOY.md](./PLUS_DEPLOY.md)（英文版 [PLUS_DEPLOY_EN.md](./PLUS_DEPLOY_EN.md)）与根目录 `docker-compose.plus.yml`、`scripts/start_plus.sh`。**
> 本文件记录内部预览机（`192.144.137.185`）上的历史部署真相，包含内网 IP、固定路径和手工 `docker run` 操作，仅供内部排查参考，不是通用安装指南。

本目录记录运行机（`192.144.137.185`）上 8 容器预览栈的部署工件。它们历史上**从未纳入 git**，
只散落在运行机本地。2026-12-15 运行机磁盘写满至 0 字节导致 sshd 无法 fork 会话（整机经 SSH
不可达），暴露了这个单点：编排/部署文件一旦随机器丢失，整个栈无法重建。本目录是补救。

## ⚠️ 先读：compose.yaml 已陈旧，现役部署以 docker run 为权威

本目录提供**两份**互补的部署记录，用途不同，别拿错：

| 文件 | 性质 | 用途 |
|---|---|---|
| `compose.yaml` | **参考拓扑**（陈旧） | 看服务依赖、网络、卷、healthcheck 设计意图 |
| `live-deploy-params.json` | **现役权威**（2026-12-16 从运行中容器 `docker inspect` 提取） | 真要重建/排查，以这份为准 |

**为什么 compose.yaml 不能直接用来部署**：它声明的镜像 tag 全部落后于现役，且现役容器是手工
`docker run` 换镜像起的（不经 compose），连 healthcheck 都和 compose 里写的不一致。实测对照：

| 服务 | `compose.yaml` 声明 | 现役 `docker inspect`（权威） |
|---|---|---|
| frontend | `weknora-frontend-progress:v16` | `weknora-frontend-progress:v55` |
| app | `weknora-graph-app:stalefix` | `weknora-graph-app:stopfix228`（healthcheck=**null**，compose 里却写了 healthcheck） |
| graph-builder | `graph-builder:latest` | `graph-builder:v20261211` |
| intent-engine | `weknora-intent-engine:profile1` | `weknora-intent-engine:stopfix` |

→ 直接 `docker compose up` 会**拉起一整套过时镜像**（前端 v16 缺 #233 之后的所有质检/进化工作台
改动）。要部署当前版本，读 `live-deploy-params.json` 里的现役 tag 与参数，手工 `docker run`。

## 服务清单（端口以 compose 声明为准，现役 tag 见上表）

| 服务 | 端口 | 说明 |
|---|---|---|
| `frontend` | `0.0.0.0:61470->80` | nginx，对外**唯一入口**，代理 `/api` 到 `app:8080` |
| `app` | `127.0.0.1:61471->8080` | Go 主应用。**仅绑回环**，外部直连必失败（设计如此，非故障） |
| `graph-builder` | 容器内 `18090`（不映射宿主） | Java 图谱构建上游，**零鉴权** |
| `intent-engine` | `127.0.0.1:18091->18091` | Node 侧车；容器名**无前缀**，Go 靠 network alias 寻址 |
| `docreader` | 容器内 `50051` | 文档解析（gRPC） |
| `postgres` | 容器内 `5432` | 主库（ParadeDB，非裸 PG） |
| `redis` | 容器内 `6379` | `maxmemory 128mb` + `noeviction` |
| `neo4j` | 容器内 `7474/7687`（7687 不对外） | 图库；HTTP tx 走**容器 IP:7474**（比 bolt 快 3.2x） |

命名卷（5 个）：`files`、`database`、`docreader-tmp`、`neo4jdata`、`graph-builder-data`。
网络：`weknora-graph-preview-net`，subnet `172.20.0.0/24`，gateway `172.20.0.1`。

> 第 8 个组件 embedding.py（`172.20.0.1:61462`，512 维）跑在**宿主机** systemd 单元
> `linggan-knowledge-embedding.service` 上，不在容器编排内，但 graph-builder 的向量化强依赖它。
> 见 `deploy/embedding/`。

## 脱敏说明（入库前已处理，并用独立探测器交叉验证）

`compose.yaml` 原文件含 **3 处明文密钥**（均在 `intent-engine.environment`）：

- `QWEN_KEY` 与 `LOCAL_EMBED_TOKEN`（值相同，64 位 hex）
- `DEEPSEEK_KEY`（UUID 形态）

三处已改为 `${VAR}` 引用，与文件中本就存在的其他密钥引用（`DB_PASSWORD` / `REDIS_PASSWORD` /
`NEO4J_PASSWORD` / `GRAPH_BUILDER_SERVICE_TOKEN`）处理方式一致。真实值来自部署目录的 `.env`，
**不入库**（安全红线）。

**保留未动**的 4 处 `@sha256:` 是**镜像固定 digest**（docreader / paradedb / redis / neo4j），属可复现
构建锚点而非密钥——脱敏它们会破坏「拉到的就是验证过的那个镜像」这一保证。

脱敏用脚本 `sanitize_compose.py`（**按 KEY NAME 脱敏，不按值形态**——值形态匹配会漏短密钥），
自带 7 项自检 + **交叉对账**：一个完全不看键名的「值形态探测器」独立扫出凭据键，必须与键名脱敏集
完全吻合，否则拒绝产出（`SAFE_TO_COMMIT=NO`）。该守卫经故障注入验证有鉴别力：
- 注入「漏脱敏一个键」→ 交叉对账报红拦截（`S7 CROSS-CHECK FAILED`）；
- 注入「未知 6 字符短密钥」→ 仍被捕获（证明非硬编码）；
- 注入「删一个镜像 digest」→ `S2` 报红。

`live-deploy-params.json` 同理由 `extract_deploy_params.py` 按字段投影提取，敏感键只留键名进
`env_secret_keys_REDACTED`，自检泄漏/重复键/长 hex 字面量均为 0。

## 运维要点（踩过坑的）

- 手动 `docker run` 重建容器时**必须补 `--network-alias`**，否则 nginx 解析不到 upstream，进
  emergency mode 循环。
- **healthcheck 不在镜像里**（镜像无 HEALTHCHECK 指令），是 compose/run 时传入的 → 重建必须显式
  复现；app 的 `--health-timeout` 是 **5s**（不是 500ms）。
- env 一律走 `--env-file`，不要手敲 `-e`。
- 旧容器下线用 **stop + rename 保留，不删**，以保留回滚能力。
- 前端在 3.6G 内存的服务器上必须用 `NODE_OPTIONS=--max-old-space-size=3072 npm run build-only` 构建（默认约 1.8G 堆在 vite transform 阶段 OOM）。
- 镜像 tag 迭代很快（前端已到 v55）。**swap 前必须 `docker inspect <容器> --format '{{.Config.Image}}'`**
  读现役 tag：若比你预期的新，说明有并发流水线在迭代，**默认放弃 swap 而非覆盖**。
- 磁盘满会让 sshd 无法 fork（TCP 22 可 accept、ping 通，但 banner 握手超时）。带内路径全死时只能走
  云控制台 VNC。释放几百 MB 即恢复。

## 校验状态

- `compose.yaml` 来源：运行机 `/home/ubuntu/weknora-graph-preview/compose.yaml`（218 行，2026-12-16 抢救），
  与原件唯一差异是上述 3 行密钥脱敏（脚本 S3 断言 diff 行 == 脱敏行）。
- `live-deploy-params.json` 来源：4 个运行中容器的 `docker inspect`（2026-12-16）。
- 抢救后已验证生产健康：`61470` 返回 200，带 token 的 `/api/v1/knowledge-bases` 返回 200，
  app 容器内 `curl 127.0.0.1:8080/health` 返回 `{"status":"ok"}`，4 容器 `RestartCount=0`、8 容器全 Up。

## 本目录文件

- `compose.yaml` —— 参考拓扑（陈旧，见上）
- `live-deploy-params.json` —— 现役权威部署参数（重建以此为准）
- `embedding/embedding.py` —— #229 并发硬化版 embedding 端点（宿主 systemd 运行，不走 compose）

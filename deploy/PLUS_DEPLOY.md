# WeKnora-Plus 一键部署指南

本文面向第一次部署 WeKnora-Plus 的用户，说明如何用根目录的
`docker-compose.plus.yml` 和 `scripts/start_plus.sh` 一次启动完整图谱工作台。

> 普通 WeKnora（RAG / Agent / Wiki）仍按根 [README](../README_CN.md) 的快速开始部署即可；
> 本文覆盖包含 `graph-builder`、`intent-engine`、Neo4j 和本地 embedding 的 Plus 完整栈。

## 1. 前置条件

- Docker 24+，Docker Compose v2（`docker compose version` 可用）
- 建议 4 核 CPU / 8 GB 内存 / 20 GB 可用磁盘（构建镜像和本地 embedding 模型需要空间）
- 可访问 Docker Hub / npm / Maven / PyPI 的网络；国内环境可通过 `.env` 配置镜像源
- 不需要宿主机安装 Node.js、Go、Java 或 Python

## 2. 快速开始

```bash
git clone https://github.com/wanshoulu/Weknora-plus.git
cd Weknora-plus

# 1) 生成 .env（从 .env.example 复制），自动补全内部密钥和 Plus 默认地址
bash scripts/start_plus.sh init

# 2) 编辑 .env：至少填写 LLM 配置；按需填写 QWEN_KEY / DEEPSEEK_KEY
#    LLM_ENDPOINT=...
#    LLM_KEY=...
#    LLM_MODEL=...

# 3) 构建并启动全部服务（首次构建时间较长）
bash scripts/start_plus.sh up

# 4) 等待健康检查通过后验证
bash scripts/start_plus.sh verify
```

启动后访问 `http://<服务器地址>/`（默认 80 端口）。如果修改了 `FRONTEND_PORT`，访问
`http://<服务器地址>:<FRONTEND_PORT>/`。

`start_plus.sh init` 只会填充空值，不会覆盖已有配置。首次生成 `.env` 时，它会自动生成：

- `GRAPH_BUILDER_SERVICE_TOKEN`、`WEKNORA_EMBEDDING_TOKEN`
- `NEO4J_PASSWORD`、`JWT_SECRET`、`SYSTEM_AES_KEY`
- `DB_PASSWORD`、`REDIS_PASSWORD`（替换示例弱密码；已有 `.env` 不会被自动改密）
- `QWEN_EMBEDDING_API_KEY`、`LOCAL_EMBED_TOKEN`（默认复用 `WEKNORA_EMBEDDING_TOKEN`）

## 3. 启动了什么

`docker-compose.yml` + `docker-compose.plus.yml` 合并后包含：

| 服务 | 作用 | 说明 |
|---|---|---|
| `frontend` | Web UI + Nginx | 构建 Plus 前端镜像 |
| `app` | WeKnora API / Agent / 知识库 | 注入 graph-builder、intent-engine、Neo4j 连接 |
| `docreader` | 文档解析 | HTML/ZIP/MHTML 等解析 |
| `postgres` | 主数据库 | 数据卷持久化 |
| `redis` | 缓存/队列 | 数据卷持久化 |
| `neo4j` | 图谱数据库 | 由 `--profile neo4j` 激活，首次启动需初始化密码 |
| `embedding` | 本地 CPU Embedding | OpenAI 兼容 `/v1/embeddings`，默认 `BAAI/bge-small-zh-v1.5` |
| `graph-builder` | 图谱构建/质量/本体服务 | 依赖 Neo4j 和 embedding |
| `intent-engine` | 图谱意图识别 sidecar | 可选配置 `QWEN_KEY` / `DEEPSEEK_KEY` |

## 4. 模型配置

### 4.1 本地 Embedding（默认）

`embedding` 服务在构建镜像时下载 `BAAI/bge-small-zh-v1.5`，运行时离线加载。平台界面中配置
Embedding 模型时使用：

- Endpoint：`http://embedding:61462/v1/embeddings`
- Model：`BAAI/bge-small-zh-v1.5`
- API Key：`.env` 里的 `WEKNORA_EMBEDDING_TOKEN`
- 向量维度：`QWEN_EMBEDDING_DIM=512`（graph-builder 用它创建 Neo4j 向量索引）

如果要接外部 Embedding，覆盖 `.env` 中的 `QWEN_EMBEDDING_ENDPOINT`、
`QWEN_EMBEDDING_API_KEY`、`QWEN_EMBEDDING_MODEL`、`QWEN_EMBEDDING_DIM`（例如 1024 维模型改为
`1024`），并同步修改平台界面里的 Embedding 模型配置。`INTENT_EMBEDDING_ROUTE` 必须使用
graph-builder 认识的键（默认 `qwen3.7-text-embedding`；旧的 `qwen` 是无效键，会自动回落到
SiliconFlow）；外部 DashScope 可用 `text-embedding-v4` / `qwen3.7-text-embedding-flash`。

### 4.2 图谱抽取 LLM

`graph-builder` 使用 `.env` 中的 `LLM_ENDPOINT`、`LLM_KEY`、`LLM_MODEL`，与平台聊天模型可以不同。
这些值为空时服务仍会启动，但图谱抽取、增强等需要 LLM 的操作会失败。

### 4.3 意图识别

`intent-engine` 需要 `QWEN_KEY` 或 `DEEPSEEK_KEY` 至少配置一个；未配置时意图识别相关能力不可用，
但核心知识库/图谱工作台仍可启动。

## 5. 常用命令

```bash
bash scripts/start_plus.sh init          # 生成/补全 .env
bash scripts/start_plus.sh config        # 校验合并后的 compose 配置
bash scripts/start_plus.sh build         # 只构建镜像
bash scripts/start_plus.sh up            # 构建并启动
bash scripts/start_plus.sh up --no-build # 用已有镜像启动
bash scripts/start_plus.sh status        # 查看容器状态
bash scripts/start_plus.sh logs          # 跟踪全部日志
bash scripts/start_plus.sh logs app      # 跟踪单个服务日志
bash scripts/start_plus.sh verify        # 检查前端、app 及内部 Plus 服务健康
bash scripts/start_plus.sh down          # 停止并移除容器（保留数据卷）
bash scripts/start_plus.sh down --volumes # 同时删除数据卷（危险）
```

## 6. 升级与回滚

```bash
git pull
bash scripts/start_plus.sh build
bash scripts/start_plus.sh up --no-build
```

- 升级前建议先备份 PostgreSQL 和 Neo4j 数据卷。
- 回滚：`git checkout <old-commit>` 后重新执行 `build` 和 `up --no-build`。
- 数据库迁移由 `app` 启动时执行；跨大版本升级前请先备份。

## 7. 数据持久化与备份

- Compose 数据卷：`postgres`、`redis`、`neo4j` 及 Plus 的 `graph-builder-data`、
  `embedding-data`。`down` 默认保留数据卷，只有显式 `down --volumes` 才会删除。
- 备份 PostgreSQL：

```bash
docker compose exec -T postgres sh -c 'pg_dump -U "$DB_USER" "$DB_NAME"' > backup.sql
```

- 备份 Neo4j：停止写入后备份 `neo4j` 数据卷，或使用 `neo4j-admin database dump`。
- `.env` 包含密钥，不要提交到版本库或随镜像分发。

## 8. 常见问题

**构建时内存不足 / 进程被杀**
- 在 `.env` 设置 `NODE_MAX_OLD_SPACE_SIZE=2048` 降低前端构建内存。
- 不需要 anydoc 解析时设置 `WITH_ANYDOC=0` 跳过 Rust 构建。
- 降低 `GRAPH_BUILDER_JAVA_XMX`（默认 `1g`）。

**构建/拉取依赖慢或失败**
- 配置 `NPM_REGISTRY`、`APK_MIRROR_ARG`、`GOPROXY_ARG`、`PLAYWRIGHT_DOWNLOAD_HOST` 等构建参数；
  具体变量见根 [README](../README_CN.md) 和 `docker/Dockerfile.app`、`frontend/Dockerfile`。
- 确认磁盘剩余空间不少于 10 GB。

**端口被占用**
- 修改 `.env` 中的 `FRONTEND_PORT`、`APP_PORT`、`INTENT_ENGINE_PORT`。
- 根 compose 的 Neo4j 默认只映射到 `127.0.0.1:7474/7687`；如端口冲突可修改
  `NEO4J_HTTP_PORT` / `NEO4J_BOLT_PORT`。确需远程直连时再设置
  `NEO4J_HTTP_BIND=0.0.0.0` / `NEO4J_BOLT_BIND=0.0.0.0` 并配置防火墙。

**graph-builder 启动后接口返回 503 / 图谱抽取失败**
- 查看 `bash scripts/start_plus.sh logs graph-builder`。
- 检查 `.env` 的 `LLM_ENDPOINT`、`LLM_KEY`、`LLM_MODEL`、`NEO4J_DEPLOY_PASSWORD` 是否正确。
- 确认 Neo4j 健康：`docker compose ps neo4j`。
- 若向量化失败，确认 `INTENT_EMBEDDING_ROUTE=qwen3.7-text-embedding` 且
  `QWEN_EMBEDDING_DIM` 与模型实际维度一致（内置 `bge-small-zh-v1.5` 为 512）。

**修改了 NEO4J_PASSWORD 后无法连接**
- Neo4j 只在首次初始化数据卷时读取密码。修改 `.env` 后需要删除 Neo4j 数据卷并重新启动，
  或在 Neo4j 中手动修改密码。删除数据卷前请确认已备份。

**本地 embedding 构建时下载模型失败**
- 检查构建机到 Hugging Face 的网络；也可以改用外部 Embedding 服务，覆盖
  `QWEN_EMBEDDING_ENDPOINT` / `QWEN_EMBEDDING_API_KEY` / `QWEN_EMBEDDING_MODEL`，
  并忽略 `embedding` 服务启动失败。

## 9. 安全提示

- 新的 `start_plus.sh init` 会为全新 `.env` 生成随机 `DB_PASSWORD`、`REDIS_PASSWORD`；已有
  `.env` 若仍使用示例弱密码会收到警告，请在首次启动前手动修改（已初始化的 PostgreSQL 数据卷
  需要同步改库密码）。
- 不要把 Neo4j、PostgreSQL、Redis 等端口直接暴露到公网；建议只暴露前端端口，其余走内网或防火墙。
- `.env` 中的 `LLM_KEY`、`QWEN_KEY`、`DEEPSEEK_KEY`、`SYSTEM_AES_KEY` 等均为敏感信息，请妥善保管。
- `deploy/README.md` 记录的是内部预览机的历史部署真相（含内网 IP 和手工操作），仅供排查参考；
  通用部署以本文和 `docker-compose.plus.yml` 为准。

## 10. 当前边界

- 目前 Plus 服务镜像需要本地构建，尚未提供预构建镜像仓库。
- 本指南假设使用仓库自带的 `docker-compose.yml` 作为底座；如果你已经自定义了该文件，请先对比
  服务名、网络名和端口，再叠加 `docker-compose.plus.yml`。
- 本地 embedding 默认使用 CPU 推理，适合中小规模验证；大规模生产建议接入独立 GPU/外部
  Embedding 服务。

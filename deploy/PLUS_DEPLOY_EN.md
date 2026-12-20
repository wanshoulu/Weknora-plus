# WeKnora-Plus One-Command Deployment

This guide is for first-time users who want the complete WeKnora-Plus graph
workbench. It uses the root `docker-compose.yml` plus `docker-compose.plus.yml`
and the `scripts/start_plus.sh` helper.

> Plain WeKnora (RAG / Agent / Wiki) still follows the root [README](../README.md)
> quick start. This guide covers the full Plus stack with `graph-builder`,
> `intent-engine`, Neo4j and the local embedding service.

## 1. Prerequisites

- Docker 24+ and Docker Compose v2 (`docker compose version` must work)
- Recommended: 4 CPU cores, 8 GB RAM, 20 GB free disk
- Network access to Docker Hub, npm, Maven and PyPI (or configure mirrors in `.env`)
- No Node.js, Go, Java or Python installation is required on the host

## 2. Quick Start

```bash
git clone https://github.com/wanshoulu/Weknora-plus.git
cd Weknora-plus

# 1) Create .env from .env.example and fill missing internal secrets/defaults
bash scripts/start_plus.sh init

# 2) Edit .env: set LLM_ENDPOINT / LLM_KEY / LLM_MODEL.
#    Optionally set QWEN_KEY or DEEPSEEK_KEY for intent-engine.

# 3) Build and start the full stack (the first build can take a while)
bash scripts/start_plus.sh up

# 4) Wait for health checks, then verify
bash scripts/start_plus.sh verify
```

Open `http://<host>/` (port 80 by default), or
`http://<host>:<FRONTEND_PORT>/` if you changed `FRONTEND_PORT`.

`start_plus.sh init` only fills empty values and never overwrites existing
settings. For a new `.env` it generates `GRAPH_BUILDER_SERVICE_TOKEN`,
`WEKNORA_EMBEDDING_TOKEN`, `NEO4J_PASSWORD`, `JWT_SECRET`, `SYSTEM_AES_KEY`,
`DB_PASSWORD`, `REDIS_PASSWORD`, `QWEN_EMBEDDING_API_KEY` and `LOCAL_EMBED_TOKEN`
(an existing `.env` is not re-keyed; weak example passwords produce a warning).

## 3. Services

| Service | Purpose |
|---|---|
| `frontend` | Web UI + Nginx |
| `app` | WeKnora API / Agent / knowledge base |
| `docreader` | Document parser (HTML/ZIP/MHTML, etc.) |
| `postgres` | Main database |
| `redis` | Cache / queue |
| `neo4j` | Graph database (enabled by the `neo4j` profile) |
| `embedding` | Local CPU OpenAI-compatible embedding endpoint |
| `graph-builder` | Graph construction, quality and ontology service |
| `intent-engine` | Graph intent sidecar |

## 4. Model Configuration

### Local embedding (default)

The `embedding` image downloads `BAAI/bge-small-zh-v1.5` at build time and
runs offline. Configure the platform Embedding model with:

- Endpoint: `http://embedding:61462/v1/embeddings`
- Model: `BAAI/bge-small-zh-v1.5`
- API key: `WEKNORA_EMBEDDING_TOKEN` from `.env`
- Dimension: `QWEN_EMBEDDING_DIM=512` (used by graph-builder for its Neo4j
  vector index)

To use an external embedding service, override `QWEN_EMBEDDING_ENDPOINT`,
`QWEN_EMBEDDING_API_KEY`, `QWEN_EMBEDDING_MODEL` and `QWEN_EMBEDDING_DIM` (for
example `1024` for a 1024-dimensional model), and update the platform model
settings accordingly. `INTENT_EMBEDDING_ROUTE` must be a key known to
graph-builder (default `qwen3.7-text-embedding`; the old `qwen` key is invalid
and silently falls back to SiliconFlow). For external DashScope use
`text-embedding-v4` or `qwen3.7-text-embedding-flash`.

### Graph extraction LLM

`graph-builder` reads `LLM_ENDPOINT`, `LLM_KEY` and `LLM_MODEL` from `.env`.
If they are empty the service still starts, but graph extraction and quality
enhancement fail until they are configured.

### Intent recognition

Set at least one of `QWEN_KEY` / `DEEPSEEK_KEY` for `intent-engine`. Without
them, intent recognition is unavailable, while the core knowledge base and
graph workbench can still start.

## 5. Commands

```bash
bash scripts/start_plus.sh init
bash scripts/start_plus.sh config
bash scripts/start_plus.sh build
bash scripts/start_plus.sh up
bash scripts/start_plus.sh up --no-build
bash scripts/start_plus.sh status
bash scripts/start_plus.sh logs [service]
bash scripts/start_plus.sh verify
bash scripts/start_plus.sh down
bash scripts/start_plus.sh down --volumes   # destructive: removes data volumes
```

## 6. Upgrade and Rollback

```bash
git pull
bash scripts/start_plus.sh build
bash scripts/start_plus.sh up --no-build
```

Back up PostgreSQL and Neo4j volumes before upgrading. To roll back, check out
the previous commit, then rebuild and start with `--no-build`. Database
migrations run when `app` starts, so always back up before a major upgrade.

## 7. Data and Backup

Compose volumes hold PostgreSQL, Redis, Neo4j, `graph-builder-data` and
`embedding-data`. `down` keeps volumes; only `down --volumes` removes them.
Back up PostgreSQL with
`docker compose exec -T postgres sh -c 'pg_dump -U "$DB_USER" "$DB_NAME"' > backup.sql`,
and back up the Neo4j volume or use `neo4j-admin database dump` while writes are stopped.
Never commit `.env`.

## 8. Troubleshooting

- **Build runs out of memory**: set `NODE_MAX_OLD_SPACE_SIZE=2048`,
  `WITH_ANYDOC=0` (if anydoc is not needed), and lower
  `GRAPH_BUILDER_JAVA_XMX` (default `1g`).
- **Slow dependency downloads**: set `NPM_REGISTRY`, `APK_MIRROR_ARG`,
  `GOPROXY_ARG` or `PLAYWRIGHT_DOWNLOAD_HOST`; keep at least 10 GB free disk.
- **Port conflicts**: change `FRONTEND_PORT`, `APP_PORT` or
  `INTENT_ENGINE_PORT`. The root compose binds Neo4j to
  `127.0.0.1:7474/7687` by default; change `NEO4J_HTTP_PORT` /
  `NEO4J_BOLT_PORT` if needed. Set `NEO4J_HTTP_BIND=0.0.0.0` /
  `NEO4J_BOLT_BIND=0.0.0.0` only when remote access is required, behind a
  firewall.
- **graph-builder returns 503 / extraction fails**: inspect
  `bash scripts/start_plus.sh logs graph-builder`, and check `LLM_*`,
  `NEO4J_DEPLOY_PASSWORD` and Neo4j health.
- **Embedding fails**: confirm `INTENT_EMBEDDING_ROUTE=qwen3.7-text-embedding`
  and that `QWEN_EMBEDDING_DIM` matches the model (512 for bundled
  `bge-small-zh-v1.5`).
- **Neo4j password change does not take effect**: the password is read only
  when the data volume is first initialized. Remove the Neo4j volume (after
  backup) or change the password inside Neo4j.
- **Embedding model download fails during build**: check access to Hugging
  Face, or switch to an external embedding endpoint.

## 9. Security Notes

- A fresh `start_plus.sh init` generates random `DB_PASSWORD` and
  `REDIS_PASSWORD`. Existing `.env` files using the example values receive a
  warning; change them before first start (an initialized PostgreSQL volume
  also needs its database password updated).
- Do not expose Neo4j, PostgreSQL or Redis to the public internet; expose only
  the frontend port or use a private network/firewall.
- Keep `LLM_KEY`, `QWEN_KEY`, `DEEPSEEK_KEY` and `SYSTEM_AES_KEY` secret.
- `deploy/README.md` documents the internal preview host's historical
  deployment and is not a general-purpose guide; use this file and
  `docker-compose.plus.yml` instead.

## 10. Current Limits

- Plus images are built locally; prebuilt images are not published yet.
- This guide assumes the repository's root `docker-compose.yml`. If you have
  customized it, compare service names, networks and ports before applying
  `docker-compose.plus.yml`.
- Local embedding uses CPU inference and is intended for small/medium
  validation; use a dedicated GPU or external embedding service at scale.

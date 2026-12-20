#!/usr/bin/env bash
# One-command helper for the WeKnora-Plus stack.
#
# It composes docker-compose.yml with docker-compose.plus.yml, enables the
# neo4j profile, and (on `init`/`up`) fills only missing internal secrets in
# .env. It never overwrites secrets or model settings that already exist.
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

ENV_FILE="${ENV_FILE:-$ROOT_DIR/.env}"
COMPOSE=(docker compose --env-file "$ENV_FILE" --profile neo4j -f docker-compose.yml -f docker-compose.plus.yml)

log() { printf '%s\n' "$*"; }
warn() { printf 'Warning: %s\n' "$*" >&2; }
die() { printf 'Error: %s\n' "$*" >&2; exit 1; }

usage() {
  cat <<'EOF'
Usage: bash scripts/start_plus.sh <command> [options]

Commands:
  init              Create .env from .env.example if missing and fill missing
                    internal secrets/defaults. Existing values are preserved.
  config            Validate the merged compose configuration.
  build             Build frontend, app, docreader, graph-builder,
                    intent-engine and embedding images.
  up [--no-build]   Start the full Plus stack (builds by default).
  down [args...]    Stop the stack. Pass --volumes to also remove volumes.
  status            Show compose container status.
  logs [service]    Follow logs (all services or one service).
  verify            Check frontend, app and internal Plus service health.
  help              Show this help.

Environment:
  ENV_FILE          Override the .env path (default: <repo>/.env).
  SKIP_PREFLIGHT=1  Skip the disk/memory warning checks.
  FRONTEND_PORT     Host frontend port (default: 80).
  APP_PORT          Host app port (default: 8080).
EOF
}

gen_hex() {
  local bytes="${1:-32}"
  if command -v openssl >/dev/null 2>&1; then
    openssl rand -hex "$bytes"
  elif command -v python3 >/dev/null 2>&1; then
    python3 -c 'import secrets, sys; print(secrets.token_hex(int(sys.argv[1])))' "$bytes"
  else
    head -c "$bytes" /dev/urandom | od -An -tx1 | tr -d ' \n'
  fi
}

get_env() {
  local key="$1"
  [ -f "$ENV_FILE" ] || return 0
  awk -v key="$key" '
    $0 ~ "^[[:space:]]*" key "=" {
      sub(/^[^=]*=/, "")
      print
      exit
    }
  ' "$ENV_FILE" | tr -d '\r'
}

set_env() {
  local key="$1" value="$2" tmp
  tmp="$(mktemp "${ENV_FILE}.XXXXXX")"
  awk -v key="$key" -v value="$value" '
    BEGIN { found = 0 }
    $0 ~ "^[[:space:]]*" key "=" { print key "=" value; found = 1; next }
    { print }
    END { if (!found) print key "=" value }
  ' "$ENV_FILE" > "$tmp"
  mv "$tmp" "$ENV_FILE"
}

set_default() {
  local key="$1" value="$2"
  [ -n "$(get_env "$key")" ] || set_env "$key" "$value"
}

ensure_secret() {
  local key="$1" bytes="$2" allow_weak="${3:-0}" current
  current="$(get_env "$key")"
  if [ -z "$current" ] || [ "$current" = "password" ]; then
    set_env "$key" "$(gen_hex "$bytes")"
    log "Generated $key in $ENV_FILE"
  elif [ "$allow_weak" = "1" ] && is_weak_default "$current"; then
    set_env "$key" "$(gen_hex "$bytes")"
    log "Generated $key in $ENV_FILE"
  fi
}

is_weak_default() {
  case "$1" in
    "postgres123!@#"|"redis123!@#"|"password") return 0 ;;
    *) return 1 ;;
  esac
}

init_env() {
  local created=0
  if [ ! -f "$ENV_FILE" ]; then
    if [ -f "$ROOT_DIR/.env.example" ]; then
      cp "$ROOT_DIR/.env.example" "$ENV_FILE"
      log "Created $ENV_FILE from .env.example"
    else
      : > "$ENV_FILE"
      log "Created empty $ENV_FILE"
    fi
    created=1
  fi

  ensure_secret GRAPH_BUILDER_SERVICE_TOKEN 32
  ensure_secret WEKNORA_EMBEDDING_TOKEN 32
  ensure_secret NEO4J_PASSWORD 16
  ensure_secret JWT_SECRET 32
  ensure_secret SYSTEM_AES_KEY 16
  # For a brand-new .env also replace the well-known example database
  # passwords. Existing .env files are left untouched (rotating DB_PASSWORD
  # on an initialized volume would lock the stack out); we only warn below.
  if [ "$created" = "1" ]; then
    ensure_secret DB_PASSWORD 16 1
    ensure_secret REDIS_PASSWORD 16 1
  fi

  # graph-builder defaults: local compose services unless explicitly overridden.
  set_default GRAPH_BUILDER_ADDR "http://graph-builder:18090"
  set_default GRAPH_BUILDER_AUTO_APPROVE "false"
  set_default GRAPH_INTENT_ENGINE_ADDR "http://intent-engine:18091"
  set_default NEO4J_ENABLE "true"
  set_default NEO4J_URI "bolt://neo4j:7687"
  set_default NEO4J_USERNAME "neo4j"
  set_default NEO4J_DEPLOY_URL "bolt://neo4j:7687"
  set_default QWEN_EMBEDDING_ENDPOINT "http://embedding:61462/v1/embeddings"
  set_default QWEN_EMBEDDING_MODEL "BAAI/bge-small-zh-v1.5"
  set_default QWEN_EMBEDDING_DIM "512"
  set_default QWEN_EMBEDDING_API_STYLE "openai"
  set_default QWEN_EMBEDDING_API_KEY "$(get_env WEKNORA_EMBEDDING_TOKEN)"
  set_default LOCAL_EMBED_TOKEN "$(get_env WEKNORA_EMBEDDING_TOKEN)"
  set_default EMBEDDING_CACHE "true"
  set_default EMBEDDING_CACHE_MAX_ENTRIES "3000"
  set_default LLM_TIMEOUT_MILLIS "120000"
  set_default INTENT_EMBEDDING_ROUTE "qwen3.7-text-embedding"
  # "qwen" was an old stale route key (not present in EmbeddingRoutes) and
  # silently fell back to SiliconFlow. Migrate it to the configurable route.
  if [ "$(get_env INTENT_EMBEDDING_ROUTE)" = "qwen" ]; then
    set_env INTENT_EMBEDDING_ROUTE "qwen3.7-text-embedding"
    log "Migrated INTENT_EMBEDDING_ROUTE from invalid 'qwen' to 'qwen3.7-text-embedding'"
  fi

  log "Environment ready: $ENV_FILE"
  if [ -z "$(get_env LLM_ENDPOINT)" ] || [ -z "$(get_env LLM_KEY)" ] || [ -z "$(get_env LLM_MODEL)" ]; then
    warn "LLM_ENDPOINT / LLM_KEY / LLM_MODEL are not set. Core WeKnora starts, but graph extraction and quality enhancement will fail until you set them."
  fi
  if [ -z "$(get_env QWEN_KEY)" ] && [ -z "$(get_env DEEPSEEK_KEY)" ]; then
    warn "QWEN_KEY and DEEPSEEK_KEY are not set; intent-engine model calls may be unavailable. Set at least one if you use intent recognition."
  fi
  if [ -z "$(get_env DB_PASSWORD)" ] || is_weak_default "$(get_env DB_PASSWORD)"; then
    warn "DB_PASSWORD still uses a well-known example value. Change it before exposing the stack (an existing PostgreSQL volume keeps the old password until altered manually)."
  fi
  if [ -z "$(get_env REDIS_PASSWORD)" ] || is_weak_default "$(get_env REDIS_PASSWORD)"; then
    warn "REDIS_PASSWORD still uses a well-known example value. Change it before exposing the stack."
  fi
  log "Internal secrets and service defaults are filled in; model keys and ports were not overwritten."
}

need_docker() {
  command -v docker >/dev/null 2>&1 || die "docker is not installed or not in PATH."
  docker compose version >/dev/null 2>&1 || die "docker compose v2 is required (docker compose version failed)."
}

require_up_env() {
  if [ ! -f "$ENV_FILE" ]; then
    log "No .env found; initializing one first."
    init_env
  fi
  local missing=""
  local key
  for key in GRAPH_BUILDER_SERVICE_TOKEN WEKNORA_EMBEDDING_TOKEN NEO4J_PASSWORD; do
    if [ -z "$(get_env "$key")" ]; then
      missing="$missing $key"
    fi
  done
  if [ -n "$missing" ]; then
    die "Missing required values in $ENV_FILE:$missing. Run 'bash scripts/start_plus.sh init' first."
  fi
}

preflight() {
  [ "${SKIP_PREFLIGHT:-0}" = "1" ] && return 0
  local avail_kb
  avail_kb="$(df -Pk "$ROOT_DIR" 2>/dev/null | awk 'NR==2 {print $4}')"
  if [ -n "$avail_kb" ] && [ "$avail_kb" -lt 10485760 ] 2>/dev/null; then
    warn "Less than 10 GB free on the workspace filesystem; image builds can run out of disk. See deploy/PLUS_DEPLOY.md (SKIP_PREFLIGHT=1 to silence)."
  fi
  if [ -r /proc/meminfo ]; then
    local mem_kb
    mem_kb="$(awk '/^MemTotal:/ {print $2}' /proc/meminfo)"
    if [ -n "$mem_kb" ] && [ "$mem_kb" -lt 6291456 ] 2>/dev/null; then
      warn "Less than 6 GB RAM detected; reduce GRAPH_BUILDER_JAVA_XMX or NODE_MAX_OLD_SPACE_SIZE if builds or services are killed."
    fi
  fi
}

cmd_build() {
  need_docker
  require_up_env
  preflight
  "${COMPOSE[@]}" build frontend app docreader graph-builder intent-engine embedding
}

cmd_up() {
  need_docker
  require_up_env
  preflight
  if [ "${1:-}" = "--no-build" ]; then
    "${COMPOSE[@]}" up -d
  else
    "${COMPOSE[@]}" up -d --build
  fi
  "${COMPOSE[@]}" ps
  log "WeKnora-Plus is starting. Run 'bash scripts/start_plus.sh verify' after the containers become healthy."
}

cmd_verify() {
  need_docker
  local frontend_port="${FRONTEND_PORT:-$(get_env FRONTEND_PORT)}"
  local app_port="${APP_PORT:-$(get_env APP_PORT)}"
  local frontend_url="${FRONTEND_URL:-http://127.0.0.1:${frontend_port:-80}}"
  local app_url="${APP_URL:-http://127.0.0.1:${app_port:-8080}}"
  local failed=0
  if curl -fsS --max-time 10 "$frontend_url/" >/dev/null; then
    log "OK   frontend  $frontend_url/"
  else
    warn "frontend did not answer at $frontend_url/"
    failed=1
  fi
  if curl -fsS --max-time 10 "$app_url/health" >/dev/null; then
    log "OK   app       $app_url/health"
  else
    warn "app did not answer at $app_url/health"
    failed=1
  fi
  if "${COMPOSE[@]}" exec -T graph-builder bash -c 'exec 3<>/dev/tcp/127.0.0.1/18090' >/dev/null 2>&1; then
    log "OK   graph-builder  internal port 18090"
  else
    warn "graph-builder did not answer on internal port 18090"
    failed=1
  fi
  if "${COMPOSE[@]}" exec -T intent-engine node -e "require('http').get('http://127.0.0.1:18091/health',r=>process.exit(r.statusCode===200?0:1)).on('error',()=>process.exit(1))" >/dev/null 2>&1; then
    log "OK   intent-engine  internal /health"
  else
    warn "intent-engine did not answer on internal /health"
    failed=1
  fi
  if "${COMPOSE[@]}" exec -T embedding python -c "import urllib.request,sys; sys.exit(0 if urllib.request.urlopen('http://127.0.0.1:61462/health', timeout=5).status == 200 else 1)" >/dev/null 2>&1; then
    log "OK   embedding  internal /health"
  else
    warn "embedding did not answer on internal /health"
    failed=1
  fi
  "${COMPOSE[@]}" ps
  return "$failed"
}

main() {
  local cmd="${1:-help}"
  shift || true
  case "$cmd" in
    init) init_env ;;
    config) need_docker; require_up_env; "${COMPOSE[@]}" config ;;
    build) cmd_build ;;
    up) cmd_up "$@" ;;
    down) need_docker; "${COMPOSE[@]}" down "$@" ;;
    status) need_docker; "${COMPOSE[@]}" ps ;;
    logs) need_docker; "${COMPOSE[@]}" logs -f --tail=100 "$@" ;;
    verify) cmd_verify ;;
    help|-h|--help) usage ;;
    *) usage >&2; die "Unknown command: $cmd" ;;
  esac
}

main "$@"

#!/usr/bin/env bash
# 本地拉起 Milvus 2.6.0 standalone（单容器 + 内嵌 etcd + 本地存储），供联调验收用：
# docs/07-milvus-keyword-recall.md §10.3 的 A1 ~ A14 与批次 0 / 批次 5。
#
#   scripts/milvus-standalone.sh up       拉起（默认动作，已在跑则直接复用）
#   scripts/milvus-standalone.sh status   容器状态 + REST 探活 + collection 列表
#   scripts/milvus-standalone.sh logs     跟日志（Ctrl-C 退出）
#   scripts/milvus-standalone.sh down     停止并删除容器（数据目录保留）
#   scripts/milvus-standalone.sh probe    up → 等健康 → 跑 scripts/milvus-lexicon-probe.py
#
# 环境变量：
#   MILVUS_IMAGE   默认 milvusdb/milvus:v2.6.0（生产基线，别随手换版本）
#   CONTAINER      默认 milvus-standalone
#   DATA_DIR       默认 /tmp/milvus-standalone（宿主侧数据目录，down 不删）
#   MILVUS_PORT    默认 19530（gRPC + REST v2 同端口）
#   METRICS_PORT   默认 9091（/healthz、/metrics）
#   透传给探针：MILVUS_DB / MILVUS_TOKEN / MILVUS_USER / MILVUS_PASSWORD / MILVUS_LEXICON_DIM / KEEP
#
# ⚠ 仅开发 / 联调用：不设鉴权、端口直接暴露在本机、数据不做备份。**不要**拿它当生产 Milvus。
# ⚠ 内嵌 etcd 必须同时给 DEPLOY_MODE=STANDALONE，否则 2.6.0 启动即 panic：
#   "embedded etcd can not be used under distributed mode"（本脚本已带上，别删）。
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
IMAGE="${MILVUS_IMAGE:-milvusdb/milvus:v2.6.0}"
CONTAINER="${CONTAINER:-milvus-standalone}"
DATA_DIR="${DATA_DIR:-/tmp/milvus-standalone}"
MILVUS_PORT="${MILVUS_PORT:-19530}"
METRICS_PORT="${METRICS_PORT:-9091}"
MILVUS_URL="${MILVUS_URL:-http://localhost:$MILVUS_PORT}"

# ⚠ docker inspect 对不存在的容器会先吐一个空行再报错，必须 tr 掉空白再判空，
# 否则 case 分支匹配不到 absent、会错走 docker start（No such container）。
state() {
  local status
  status="$(docker inspect -f '{{.State.Status}}' "$CONTAINER" 2>/dev/null | tr -d '[:space:]' || true)"
  if [ -z "$status" ]; then echo "absent"; else echo "$status"; fi
}

up() {
  case "$(state)" in
    running) echo "[milvus] $CONTAINER 已在运行，直接复用" ;;
    absent)
      mkdir -p "$DATA_DIR/volumes"
      cat > "$DATA_DIR/embedEtcd.yaml" << 'YAML'
listen-client-urls: http://0.0.0.0:2379
advertise-client-urls: http://0.0.0.0:2379
quota-backend-bytes: 4294967296
auto-compaction-mode: revision
auto-compaction-retention: '1000'
YAML
      echo "[milvus] 创建容器（image=$IMAGE data=$DATA_DIR/volumes）"
      docker run -d --name "$CONTAINER" --security-opt seccomp:unconfined \
        -e ETCD_USE_EMBED=true \
        -e ETCD_DATA_DIR=/var/lib/milvus/etcd \
        -e ETCD_CONFIG_PATH=/milvus/configs/embedEtcd.yaml \
        -e COMMON_STORAGETYPE=local \
        -e DEPLOY_MODE=STANDALONE \
        -v "$DATA_DIR/volumes:/var/lib/milvus" \
        -v "$DATA_DIR/embedEtcd.yaml:/milvus/configs/embedEtcd.yaml" \
        -p "$MILVUS_PORT:19530" -p "$METRICS_PORT:9091" \
        "$IMAGE" milvus run standalone > /dev/null
      ;;
    *) echo "[milvus] 启动已存在的容器（当前 $(state)）"; docker start "$CONTAINER" > /dev/null ;;
  esac
  wait_healthy
}

wait_healthy() {
  echo -n "[milvus] 等待 $MILVUS_URL 就绪"
  for _ in $(seq 1 90); do
    if curl -fsS -m 3 -X POST "$MILVUS_URL/v2/vectordb/collections/list" \
         -H 'Content-Type: application/json' -d '{}' > /dev/null 2>&1; then
      echo " ✓"; return 0
    fi
    echo -n "."; sleep 2
  done
  echo " ✗ 超时"; docker logs --tail 30 "$CONTAINER" 2>&1 | tail -30; return 1
}

status() {
  echo "[milvus] 容器：$CONTAINER $(state)（image=$IMAGE）"
  echo -n "[milvus] /healthz："; curl -fsS -m 3 "http://localhost:$METRICS_PORT/healthz" || echo "不可达"
  echo ""
  echo -n "[milvus] collections："; curl -fsS -m 5 -X POST "$MILVUS_URL/v2/vectordb/collections/list" \
    -H 'Content-Type: application/json' -d '{}' || echo "不可达"
  echo ""
}

case "${1:-up}" in
  up) up ;;
  status) status ;;
  logs) docker logs -f --tail 100 "$CONTAINER" ;;
  down) docker rm -f "$CONTAINER" > /dev/null 2>&1 && echo "[milvus] 已删除容器（数据留在 $DATA_DIR/volumes）" || echo "[milvus] 容器不存在" ;;
  probe) up; MILVUS_URL="$MILVUS_URL" python3 "$ROOT/scripts/milvus-lexicon-probe.py" ;;
  *) echo "用法：$0 {up|status|logs|down|probe}" >&2; exit 2 ;;
esac

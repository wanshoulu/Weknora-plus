#!/usr/bin/env bash
# ci-readonly-guard.sh — 只读不变量守卫（c12「结束时证明已有内容逐字节未变」的自动化形态）
#
# 为什么需要它：本用例集的铁律是「对正式资产零写入」。但「零写入」不能靠
# 人肉承诺——POST 类端点里已经实证出一条例外：quality-scan 会写
# quality/scans/latest.json（扫描结果缓存，不是图资产）。
# 守卫把这个已知例外显式白名单化，于是任何**超出白名单**的写入都会失败。
#
# 三层观测面（实测确认 graph 状态全部落 gb volume，WeKnora DB 无 graph 表）：
#   1. gb volume   —— 图资产/版本/质检缓存的唯一落地处，逐文件 md5 快照
#   2. WeKnora DB  —— 通用表行数（kb/knowledges/chunks/embeddings/spans/audit/temp）
#   3. Neo4j       —— 部署态顶点数（只读契约里绝不该变）
#
# 用法：用例开头 ro_snapshot_begin；结尾 ro_snapshot_end（内部做 diff + 断言）。

CI_GB_CONTAINER="${CI_GB_CONTAINER:-graph-builder}"
CI_NEO_CONTAINER="${CI_NEO_CONTAINER:-weknora-graph-preview-neo4j}"
CI_PSQL="${CI_PSQL:-docker exec weknora-graph-preview-postgres psql -U graph -d weknora_graph -tAc}"

# ── 观测原语 ────────────────────────────────────────────

# gb volume 全仓逐文件指纹：「相对路径 + md5」排序后再整体 md5，
# 这样新增/删除/改名/改内容任一发生都会变。
_ro_volume_fingerprint() {
  docker exec "$CI_GB_CONTAINER" sh -c \
    "find ${CI_GB_DATA_DIR:-/data/graphs} -type f -exec md5sum {} \; 2>/dev/null | sed 's|${CI_GB_DATA_DIR:-/data/graphs}/||' | sort" \
    2>/dev/null | md5sum | cut -d' ' -f1
}

# 自 mark 时刻起被改动的文件（相对路径列表）
_ro_volume_changed() {
  docker exec "$CI_GB_CONTAINER" sh -c \
    "find ${CI_GB_DATA_DIR:-/data/graphs} -type f -newermt \"$1\" 2>/dev/null | sed 's|^${CI_GB_DATA_DIR:-/data/graphs}/org/custom/kb-[^/]*/||; s|^${CI_GB_DATA_DIR:-/data/graphs}/||'" \
    2>/dev/null
}

_ro_volume_count() {
  docker exec "$CI_GB_CONTAINER" sh -c \
    "find ${CI_GB_DATA_DIR:-/data/graphs} -type f 2>/dev/null | wc -l" 2>/dev/null | tr -d ' '
}

# WeKnora DB 行数摘要。逐表查再拼，避免「一个表名错则整条 SELECT 全空」——
# 这个坑实测踩过（graph_versions 表不存在，导致 || 表达式返回空串）。
_ro_db_summary() {
  local out="" t
  for t in knowledge_bases knowledges chunks embeddings knowledge_processing_spans audit_logs temporary_documents; do
    local n
    n="$($CI_PSQL "select count(*) from $t" 2>/dev/null | tr -d ' ')"
    out="${out}${t}=${n:-ERR};"
  done
  printf '%s' "$out"
}

_ro_neo_count() {
  docker exec "$CI_NEO_CONTAINER" sh -c \
    'cypher-shell -u neo4j -p "${NEO4J_PASSWORD:-${NEO4J_AUTH#*/}}" "MATCH (n) RETURN count(n)" --format plain 2>/dev/null | tail -1' \
    2>/dev/null | tr -d ' \r'
}

# ── 快照生命周期 ────────────────────────────────────────

ro_snapshot_begin() {
  _RO_MARK="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
  _RO_VOL_BEFORE="$(_ro_volume_fingerprint)"
  _RO_VOLCNT_BEFORE="$(_ro_volume_count)"
  _RO_DB_BEFORE="$(_ro_db_summary)"
  _RO_NEO_BEFORE="$(_ro_neo_count)"
  ci_info "只读基线：volume=${_RO_VOL_BEFORE} (${_RO_VOLCNT_BEFORE} 文件) neo=${_RO_NEO_BEFORE:-n/a}"
}

# ro_snapshot_end <用例名>：三层比对。
# volume 允许出现 RO_ALLOWED_WRITES 白名单内的改动（逐行精确匹配相对路径）。
ro_snapshot_end() {
  local label="${1:-case}"
  local changed unexpected

  # 1) DB 必须逐表行数不变
  local db_after; db_after="$(_ro_db_summary)"
  if [ "$db_after" = "$_RO_DB_BEFORE" ]; then
    ci_ok "${label}: WeKnora DB 行数未变（只读）"
  else
    ci_bad "${label}: WeKnora DB 行数发生变化！ before=[${_RO_DB_BEFORE}] after=[${db_after}]"
  fi

  # 2) Neo4j 顶点数必须不变（容器不可用则跳过，不误判）
  local neo_after; neo_after="$(_ro_neo_count)"
  if [ -z "$_RO_NEO_BEFORE" ] && [ -z "$neo_after" ]; then
    ci_skip "${label}: Neo4j 观测不可用（cypher-shell 未就绪）"
  elif [ "$neo_after" = "$_RO_NEO_BEFORE" ]; then
    ci_ok "${label}: Neo4j 顶点数未变（${neo_after}，部署态只读）"
  else
    ci_bad "${label}: Neo4j 顶点数变化！ before=[${_RO_NEO_BEFORE}] after=[${neo_after}]"
  fi

  # 3) gb volume：允许白名单写入，其余一律失败
  local vol_after; vol_after="$(_ro_volume_fingerprint)"
  if [ "$vol_after" = "$_RO_VOL_BEFORE" ]; then
    ci_ok "${label}: gb volume 逐字节未变（${_RO_VOLCNT_BEFORE} 文件）"
    return 0
  fi

  changed="$(_ro_volume_changed "$_RO_MARK")"
  unexpected=""
  while IFS= read -r f; do
    [ -z "$f" ] && continue
    if _ro_is_allowed_write "$f"; then
      continue
    fi
    unexpected="${unexpected}${f} "
  done <<EOF
$changed
EOF

  if [ -z "$unexpected" ]; then
    ci_ok "${label}: gb volume 仅白名单缓存变动（$(printf '%s' "$changed" | tr '\n' ',' | sed 's/,$//')）"
  else
    ci_bad "${label}: gb volume 出现白名单外写入！ [$unexpected] 白名单=[${RO_ALLOWED_WRITES}]"
  fi
}

# 白名单匹配：RO_ALLOWED_WRITES 为换行/空格分隔的相对路径集合
_ro_is_allowed_write() {
  local target="$1" allowed
  for allowed in $RO_ALLOWED_WRITES; do
    case "$target" in
      *"$allowed") return 0 ;;
    esac
  done
  return 1
}

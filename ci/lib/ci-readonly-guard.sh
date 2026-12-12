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

# Postgres 拆成「容器 + 库内 psql 参数」两段，是为了把 7 次 docker exec 压成 1 次
# （见 _ro_db_summary）。原先的 CI_PSQL 是整条命令串，没法在容器内复用。
CI_PG_CONTAINER="${CI_PG_CONTAINER:-weknora-graph-preview-postgres}"
CI_PG_USER="${CI_PG_USER:-graph}"
CI_PG_DB="${CI_PG_DB:-weknora_graph}"
CI_RO_TABLES="${CI_RO_TABLES:-knowledge_bases knowledges chunks embeddings knowledge_processing_spans audit_logs temporary_documents}"

# Neo4j 观测走 HTTP transactional 端点。实测对比（2026-12-12）：
#   cypher-shell  2.21s/次   ← 每次冷启 JVM（光 `cypher-shell --version` 就要 1.1s）
#   HTTP commit   0.013s/次  ← 快 170 倍，返回值一致（333）
# 守卫每个用例要付 3 对快照，cypher-shell 单项就吃掉 ~13s，是整套用例最大的
# 单项浪费。HTTP 拿不到时（端口未监听/凭据缺失/服务未就绪）回落 cypher-shell，
# 绝不让「观测手段换了」变成「观测不到就当没事」。
CI_NEO_DB="${CI_NEO_DB:-neo4j}"
CI_NEO_HTTP_URL="${CI_NEO_HTTP_URL:-}"        # 留空 = 自动探测容器 IP:7474
CI_NEO_FALLBACK_SHELL="${CI_NEO_FALLBACK_SHELL:-1}"
CI_NEO_HTTP_TIMEOUT="${CI_NEO_HTTP_TIMEOUT:-10}"

# ── 观测原语 ────────────────────────────────────────────

# gb volume 全仓逐文件指纹：「相对路径 + md5」排序后再整体 md5，
# 这样新增/删除/改名/改内容任一发生都会变。
# `-exec md5sum {} +`（批量）而非 `\;`（逐文件 fork）：155 文件从 0.81s 降到 0.24s。
# 实测两种写法输出指纹逐字相同（e734ee9f033b），因为后面有 sort，批内顺序不影响结果。
_ro_volume_fingerprint() {
  docker exec "$CI_GB_CONTAINER" sh -c \
    "find ${CI_GB_DATA_DIR:-/data/graphs} -type f -exec md5sum {} + 2>/dev/null | sed 's|${CI_GB_DATA_DIR:-/data/graphs}/||' | sort" \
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

# WeKnora DB 行数摘要。7 张表各查一次，但**合并进单次 docker exec**——把循环搬到
# 容器内的 sh 里跑，宿主侧只付一次 exec（0.75s → 0.35s）。
#
# 为什么不用「一条 SQL 出 7 个 count」：那样任何一个表名写错，整条 SELECT 失败、
# 返回空串，守卫就会拿空串跟空串比、**静默判过**——这个坑实测踩过（graph_versions
# 表不存在）。容器内逐表查则只坏自己那一格：实测传入不存在的表得
# `graph_versions_not_exist=ERR`，其余表照出行数，隔离性保住了。
#
# 输出格式必须与改造前逐字一致（含末尾分号），否则历史快照比对会假报。
_ro_db_summary() {
  docker exec "$CI_PG_CONTAINER" sh -c "
    for t in $CI_RO_TABLES; do
      n=\$(psql -U '$CI_PG_USER' -d '$CI_PG_DB' -tAc \"select count(*) from \$t\" 2>/dev/null | tr -d ' ')
      printf '%s=%s;' \"\$t\" \"\${n:-ERR}\"
    done
  " 2>/dev/null
}

# ── Neo4j 观测：HTTP 优先，cypher-shell 回落 ──────────────

_RO_NEO_HTTP_URL=""
_RO_NEO_PW=""
_RO_NEO_PROBED=0

# 惰性探测一次并缓存：容器 IP + 凭据。用例被 source 进同一进程，
# 故整套跑下来只探测一次，不会每个用例重复付 docker inspect/exec 的成本。
_ro_neo_probe() {
  [ "$_RO_NEO_PROBED" -eq 1 ] && return 0
  _RO_NEO_PROBED=1

  _RO_NEO_HTTP_URL="$CI_NEO_HTTP_URL"
  if [ -z "$_RO_NEO_HTTP_URL" ]; then
    local ip
    ip="$(docker inspect "$CI_NEO_CONTAINER" \
      --format '{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}' \
      2>/dev/null | head -1 | tr -d ' \r')"
    [ -n "$ip" ] && _RO_NEO_HTTP_URL="http://${ip}:7474/db/${CI_NEO_DB}/tx/commit"
  fi

  _RO_NEO_PW="$(docker exec "$CI_NEO_CONTAINER" \
    sh -c 'printf "%s" "${NEO4J_PASSWORD:-${NEO4J_AUTH#*/}}"' 2>/dev/null | tr -d '\r\n')"
}

# 顶点总数。HTTP 走通就用 HTTP（0.013s）；拿不到有效数字才回落 cypher-shell（2.21s）。
# ★ 两条通道都必须「要么给数字、要么给空」，绝不给 0 冒充。给 0 会让守卫
#   拿 0 跟 0 比而静默判过——把「查不到」伪装成「没变化」，正是守卫要防的事。
_ro_neo_count() {
  _ro_neo_probe
  local resp n

  if [ -n "$_RO_NEO_HTTP_URL" ] && [ -n "$_RO_NEO_PW" ] && command -v jq >/dev/null 2>&1; then
    resp="$(curl -s --max-time "$CI_NEO_HTTP_TIMEOUT" \
      -u "neo4j:${_RO_NEO_PW}" \
      -H 'Content-Type: application/json' \
      -d '{"statements":[{"statement":"MATCH (n) RETURN count(n)"}]}' \
      "$_RO_NEO_HTTP_URL" 2>/dev/null)"
    # errors 非空说明查询本身失败（库名错/权限不足），不能当成「顶点数 0」
    if [ -n "$resp" ] && [ "$(printf '%s' "$resp" | jq -r '(.errors|length)' 2>/dev/null)" = "0" ]; then
      n="$(printf '%s' "$resp" | jq -r '.results[0].data[0].row[0] // empty' 2>/dev/null)"
      if [ -n "$n" ]; then
        printf '%s' "$n" | tr -d ' \r'
        return 0
      fi
    fi
  fi

  [ "$CI_NEO_FALLBACK_SHELL" != "1" ] && return 0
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

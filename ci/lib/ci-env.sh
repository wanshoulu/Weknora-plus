#!/usr/bin/env bash
# ci-env.sh — 契约用例的环境准备：自包含鉴权（可重复运行，不依赖人工预置 token）
#
# 鉴权链路：DB 取未过期 refresh_token → POST /auth/refresh 换 access_token。
#   · 为什么不用预取的 access_token：它 30 分钟就过期，用例无法重复跑；
#   · 为什么用 e2e-probe-user-0001：它是 tenant 10000 的 owner，对 223-graph 有读权限，
#     且是探针专用账号（不碰真人账号）。
#
# ★ 「同秒重复 token」陷阱（2026-12-12 实测踩坑，变异验证第 6 轮暴露）：
#   /auth/refresh 会**吊销旧 refresh_token 并轮换发新的**。JWT 的 iat 只有秒级精度，
#   故同一秒内连续两次 refresh 会产出**逐字节相同**的 token 字符串。此时 DB 里出现
#   两行相同 token：一行 is_revoked=true（被轮换吊销的），一行 false（新发的）。
#   服务端按 token 字符串查库，命中被吊销的那行 → 报 "refresh token is revoked"，
#   于是「明明还有 16 条未吊销 token」却换不出 access_token。
#   对策（两层，缺一不可）：
#     1) SQL 侧用 NOT EXISTS 排掉有「已吊销双胞胎」的 token；
#     2) 取**多条**候选逐个试，任一条换出 access_token 即成功——
#        不把成败押在单条 token 上，DB 状态再怎么脏都能跑。
#   若两层都失败，报错信息会直接告诉运维该往哪查（不静默 exit）。
#
# 可被环境变量覆盖（适配不同部署）：
#   APP_URL       默认 http://127.0.0.1:61471/api/v1
#   KB_ID         默认 223-graph（4ec2a9eb-...），只读契约用
#   TENANT_ID     默认 10000
#   CI_DB         psql 连接前缀
#   CI_PROBE_USER 默认 e2e-probe-user-0001
#   CI_ACCESS_TOKEN  若已人工持有有效 access_token，直接用它跳过 refresh（应急逃生口）

APP_URL="${APP_URL:-http://127.0.0.1:61471/api/v1}"
KB_ID="${KB_ID:-4ec2a9eb-9db8-4840-bd86-c0a982b506e7}"
TENANT_ID="${TENANT_ID:-10000}"
CI_PROBE_USER="${CI_PROBE_USER:-e2e-probe-user-0001}"
CI_DB="${CI_DB:-docker exec weknora-graph-preview-postgres psql -U graph -d weknora_graph -tAc}"
# 候选 token 条数：多取几条做逐个重试，抵抗上面的同秒重复陷阱
CI_TOKEN_CANDIDATES="${CI_TOKEN_CANDIDATES:-8}"

# 从 DB 取一批「无已吊销双胞胎」的未过期 refresh_token，按新→旧排序，每行一条
_ci_fetch_refresh_tokens() {
  $CI_DB "select token from auth_tokens rt
          where rt.user_id='${CI_PROBE_USER}'
            and rt.token_type='refresh_token'
            and rt.expires_at > now()
            and rt.is_revoked = false
            and not exists (
              select 1 from auth_tokens d
              where d.token = rt.token and d.is_revoked = true)
          order by rt.created_at desc
          limit ${CI_TOKEN_CANDIDATES}" 2>/dev/null | tr -d ' \r' | sed '/^$/d'
}

# 用单条 refresh_token 换 access_token；成功则 echo token 并返回 0
_ci_try_refresh() {
  local rt="$1" resp at
  resp="$(curl -sS -m 15 -X POST "${APP_URL}/auth/refresh" \
            -H 'Content-Type: application/json' \
            -d "{\"refreshToken\":\"${rt}\"}" 2>/dev/null)"
  at="$(printf '%s' "$resp" | jq -r '.access_token // empty' 2>/dev/null)"
  if [ -n "$at" ]; then
    printf '%s' "$at"
    return 0
  fi
  # 把失败原因留给调用方打印（只取 details/message，避免整段 JSON 刷屏）
  _CI_LAST_REFRESH_ERR="$(printf '%s' "$resp" | jq -r '(.error.details // .error.message // .error // "empty response")|tostring' 2>/dev/null)"
  return 1
}

ci_login() {
  # 应急逃生口：外部直接给了 access_token 就不碰 DB
  if [ -n "${CI_ACCESS_TOKEN:-}" ]; then
    AT="$CI_ACCESS_TOKEN"
    export AT
    return 0
  fi

  local cands n=0 at
  cands="$(_ci_fetch_refresh_tokens)"
  if [ -z "$cands" ]; then
    echo "ci_login 失败：DB 中查不到 ${CI_PROBE_USER} 的可用 refresh_token" >&2
    echo "  排查方向：" >&2
    echo "    1) 该 user_id 是否存在、是否属 tenant ${TENANT_ID}" >&2
    echo "    2) auth_tokens 里 token_type='refresh_token' 是否有未过期未吊销行" >&2
    echo "    3) 是否全部被同秒轮换吊销（NOT EXISTS 过滤后为空）" >&2
    echo "    4) 应急：设 CI_ACCESS_TOKEN=<有效token> 跳过 refresh 链路" >&2
    return 1
  fi

  while IFS= read -r _rt; do
    [ -z "$_rt" ] && continue
    n=$((n + 1))
    if at="$(_ci_try_refresh "$_rt")"; then
      AT="$at"
      export AT
      [ "$n" -gt 1 ] && ci_info "第 ${n} 条候选 token 才成功（前面几条已失效，属预期）"
      return 0
    fi
  done <<EOF
$cands
EOF

  echo "ci_login 失败：${n} 条候选 refresh_token 全部换不出 access_token" >&2
  echo "  最后一次错误：${_CI_LAST_REFRESH_ERR:-未知}" >&2
  echo "  应急：设 CI_ACCESS_TOKEN=<有效token> 跳过 refresh 链路" >&2
  return 1
}

ci_env_up() {
  ci_require_cmd curl jq
  ci_login || { echo "无法取得测试 token，终止"; exit 2; }
  ci_log "已鉴权（access_token len=${#AT}）→ ${APP_URL}，KB=${KB_ID} tenant=${TENANT_ID}"
}

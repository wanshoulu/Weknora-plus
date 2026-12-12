#!/usr/bin/env bash
# ci-common.sh — graph-builder 域契约用例的断言框架与 HTTP 原语
#
# 设计口径（学 finance-knowledge-tools ci/lib/ci-common.sh，适配我方在线服务）：
#   · 断言失败**不**中断（不用 set -e 杀进程），累计 PASS/FAIL/SKIP，用例末尾按计数定退出码；
#   · **只断言形状，不断言答案**：契约用例钉的是「响应键序 / 类型 / 错误码 / 枚举值域」，
#     不是「模型答得对不对」。默认套件仍有两处过真实模型（document-triage 的相关性半边、
#     quality-scan 的 llm:true 降级对照），但正因为只断言形状，模型抖动不会造成假红；
#     非确定值（confidence / contentTypes / reasons 文案 / semantic 条数）一律不钉。
#   · 只读铁律：本框架默认只发 GET 与「无副作用 POST」(quality-scan llm:false /
#     document-triage / release-gate / deploy-preview)，绝不写 223-graph 等正式资产。
#
# 由 run-ci.sh 或单个用例 source；依赖 ci-env.sh 提供 APP_URL/KB_ID/TENANT_ID/AT。

# ── 计数器 ──────────────────────────────────────────────
CI_PASS=${CI_PASS:-0}
CI_FAIL=${CI_FAIL:-0}
CI_SKIP=${CI_SKIP:-0}

# ── 颜色（非 tty 时自动降级为空）─────────────────────────
if [ -t 1 ]; then
  C_RESET=$'\033[0m'; C_GREEN=$'\033[32m'; C_RED=$'\033[31m'
  C_YELLOW=$'\033[33m'; C_BLUE=$'\033[34m'; C_DIM=$'\033[2m'
else
  C_RESET=""; C_GREEN=""; C_RED=""; C_YELLOW=""; C_BLUE=""; C_DIM=""
fi

ci_log()  { printf '%s[ci]%s %s\n' "$C_BLUE" "$C_RESET" "$*"; }
ci_step() { printf '\n%s▶ %s%s\n' "$C_YELLOW" "$*" "$C_RESET"; }
ci_info() { printf '  %s%s%s\n' "$C_DIM" "$*" "$C_RESET"; }
ci_ok()   { CI_PASS=$((CI_PASS + 1)); printf '  %s✔%s %s\n' "$C_GREEN" "$C_RESET" "$*"; }
ci_bad()  { CI_FAIL=$((CI_FAIL + 1)); printf '  %s✘%s %s\n' "$C_RED" "$C_RESET" "$*"; }
ci_skip() { CI_SKIP=$((CI_SKIP + 1)); printf '  %s!%s 跳过：%s\n' "$C_YELLOW" "$C_RESET" "$*"; }

ci_require_cmd() {
  for c in "$@"; do
    command -v "$c" >/dev/null 2>&1 || { echo "缺少命令: $c"; exit 127; }
  done
}

# ── HTTP 原语 ───────────────────────────────────────────
# 每次调用把响应体写入 $HTTP_BODY、状态码写入 $HTTP_CODE，供断言读取。
CI_HTTP_TIMEOUT=${CI_HTTP_TIMEOUT:-40}
HTTP_BODY=""; HTTP_CODE=""

_http() {
  local method="$1" path="$2" body="${3:-}"
  local url="$path"
  case "$path" in http*) url="$path" ;; *) url="${APP_URL}${path}" ;; esac
  HTTP_BODY="$(mktemp)"
  local -a args=(-sS -o "$HTTP_BODY" -w '%{http_code}' -m "$CI_HTTP_TIMEOUT" -X "$method"
                 -H "Authorization: Bearer ${AT}" -H "X-Tenant-ID: ${TENANT_ID}")
  [ -n "$body" ] && args+=(-H 'Content-Type: application/json' --data-binary "$body")
  HTTP_CODE="$(curl "${args[@]}" "$url" 2>/dev/null || echo 000)"
}

# kb_path <action> [query]：拼 /graph-builder/kbs/$KB_ID/<action>[?query]
kb_path() {
  local p="/graph-builder/kbs/${KB_ID}/$1"
  [ -n "${2:-}" ] && p="${p}?$2"
  printf '%s' "$p"
}

api_get()        { _http GET  "$1"; }              # <path>
api_post_json()  { _http POST "$1" "$2"; }         # <path> <json文本>
api_get_raw()    { _http GET  "$1"; }              # 用于无 token 探测见 api_anon_get

# 匿名请求（不带 Authorization），用于鉴权契约
api_anon_get() {
  local url="${APP_URL}$1"
  HTTP_BODY="$(mktemp)"
  HTTP_CODE="$(curl -sS -o "$HTTP_BODY" -w '%{http_code}' -m "$CI_HTTP_TIMEOUT" "$url" 2>/dev/null || echo 000)"
}

# api_post_json_retry <path> <json> [max_tries]
# 针对**LLM 支撑**的端点（如 document-triage 的相关性半边，实测每次 1.5-2.1s
# 且要过模型）：上游偶发瞬时错误时重试，而不是把一次抖动当成契约破坏。
# 每次失败都把 HTTP 码与响应片段打出来，便于事后区分「瞬时抖动」与「真回归」。
# 重试耗尽后 HTTP_CODE/HTTP_BODY 保留**最后一次**结果，交由断言判定。
# 只用于确定性契约之外的调用；确定性端点（quality-scan llm:false 等）不该用它，
# 否则重试会把真失败盖过去。
api_post_json_retry() {
  local path="$1" body="$2" max="${3:-3}" i
  for i in $(seq 1 "$max"); do
    api_post_json "$path" "$body"
    if [ "$HTTP_CODE" = "200" ]; then
      [ "$i" -gt 1 ] && ci_info "第 ${i} 次尝试才成功（前 $((i - 1)) 次瞬时失败）"
      return 0
    fi
    ci_info "第 ${i}/${max} 次尝试失败 HTTP=${HTTP_CODE} body=$(head -c 160 "$HTTP_BODY" 2>/dev/null | tr -d '\n')"
  done
  return 1
}

# jq 助手：jqf 取值（-r），jqc 紧凑取结构（-c），都作用于最近一次响应体
jqf() { jq -r "$1" "$HTTP_BODY" 2>/dev/null; }
jqc() { jq -c "$1" "$HTTP_BODY" 2>/dev/null; }

# ── 断言 ────────────────────────────────────────────────
assert_eq() { # <actual> <expected> <label>
  if [ "$1" = "$2" ]; then ci_ok "$3"; else ci_bad "$3 (期望 [$2] 实得 [$1])"; fi
}
assert_ne() { # <actual> <not-expected> <label>
  if [ "$1" != "$2" ]; then ci_ok "$3"; else ci_bad "$3 (不应等于 [$2])"; fi
}
assert_contains() { # <haystack> <needle> <label>
  case "$1" in *"$2"*) ci_ok "$3" ;; *) ci_bad "$3 ([$1] 不含 [$2])" ;; esac
}
assert_ge() { # <actual> <min> <label>   整数比较
  if [ "${1:-0}" -ge "${2:-0}" ] 2>/dev/null; then ci_ok "$3"; else ci_bad "$3 ($1 < $2)"; fi
}
assert_http() { # <expected-code> <label>
  assert_eq "$HTTP_CODE" "$1" "$2 (HTTP)"
}
# assert_body <jq-filter> <expected> <label>：对最近响应体跑 jq filter 比对
assert_body() {
  local got; got="$(jqf "$1")"
  assert_eq "$got" "$2" "$3"
}
# assert_keyseq <jq-path-to-object> <expected-json-array> <label>：冻结对象键序
assert_keyseq() {
  local got; got="$(jqc "$1 | keys_unsorted")"
  assert_eq "$got" "$2" "$3"
}

# assert_keyseq_omit <jq-path> <expected-array> <omit-key> <label>
# 冻结键序，但豁免**单个位置会抖动**的键：先剔除该键再比其余键的精确顺序，
# 然后单独断言该键存在 + 总键数不变。
#
# 用于上游已知会偶发换插入位置、但键集合恒定的字段（实测 quality-scan 的
# cacheHit 约 1/50 概率从位置 18 跳到 27，因缓存回显与新建响应走不同序列化路径）。
# 剔除后比对仍然能抓住任何真实契约变更：增键、删键、改名、其余键换序都会报警。
assert_keyseq_omit() {
  local path="$1" expected="$2" omit="$3" label="$4" got
  got="$(jq -c --arg o "$omit" "$path | keys_unsorted | map(select(. != \$o))" "$HTTP_BODY" 2>/dev/null)"
  assert_eq "$got" "$expected" "$label"
}

# assert_keyset <jq-path> <expected-json-array-sorted> <label>
# 顺序无关的键**集合**比对。用于「骨架不缩水」这类断言：只要键都在就算过，
# 不关心顺序（顺序由 assert_keyseq / assert_keyseq_omit 专门负责）。
assert_keyset() {
  local got; got="$(jq -c "$1 | keys_unsorted | sort" "$HTTP_BODY" 2>/dev/null)"
  assert_eq "$got" "$2" "$3"
}

# assert_key_present <jq-path> <key> <expected-total> <label>
# 断言某个被 omit 的键确实存在，且对象总键数不变（防止「豁免」变成「字段丢了也没人发现」）
assert_key_present() {
  local path="$1" key="$2" total="$3" label="$4"
  local has n
  has="$(jqf "$path | has(\"$key\")")"
  n="$(jqf "$path | keys_unsorted | length")"
  if [ "$has" = "true" ] && [ "$n" = "$total" ]; then
    ci_ok "$label"
  else
    ci_bad "$label (has=$has 键数=$n 期望键数=$total)"
  fi
}

# 用例收尾：打印小结，FAIL>0 时退出码 1
ci_summary() {
  printf '\n%s—— 小结：PASS=%d FAIL=%d SKIP=%d —%s\n' "$C_DIM" "$CI_PASS" "$CI_FAIL" "$CI_SKIP" "$C_RESET"
  [ "$CI_FAIL" -eq 0 ]
}

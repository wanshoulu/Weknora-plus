#!/usr/bin/env bash
# run-ci.sh — graph-builder 域只读契约用例驱动
#
#   ./ci/run-ci.sh              # 默认套件：370 断言，实测 ~91s（开销全在只读守卫，见 README）
#   CI_INCLUDE_AUDIT_STREAM=1 ./ci/run-ci.sh   # 追加 SSE 审计流：+30 断言，+~50s（真实 LLM）
#   CASE_FILTER=quality ./ci/run-ci.sh         # 只跑文件名含 quality 的用例
#
# 铁律（这套用例存在的前提，不可破坏）：
#   1. **只读**：只发 GET 与「无副作用 POST」。全程不写 223-graph 等正式资产。
#      唯一例外已实证并白名单：quality-scan 会写 gb volume 的 quality/scans/latest.json
#      （扫描结果缓存）。只读守卫在每个用例首尾做三面快照（gb volume 逐文件 md5 /
#      WeKnora DB 行数 / Neo4j 顶点数），任何超出白名单的写入直接判失败。
#   2. **LLM 用量最小化（不是零）**：默认套件仍有两处会过真实模型——
#      document-triage 的相关性半边（1.5-2.1s/次，故该用例 23.4s 远高于 12.5s 地板），
#      以及 quality-scan 的 llm:true 降级对照。这两处**只断言形状不断言答案**，
#      模型抖动不会造成假红。audit-stream 无法关掉语义审查（上游忽略 llm:false，
#      实测确认），单轮 37s，故隔离进 CI_INCLUDE_AUDIT_STREAM 开关、不进默认套件。
#   3. **可重复运行**：鉴权走 refresh_token → /auth/refresh 自包含换取，
#      不依赖人工预置的、30 分钟就过期的 access_token。
#
# 断言失败不中断（不用 set -e 杀进程），累计 PASS/FAIL/SKIP，末尾按 FAIL 定退出码。

set -uo pipefail

CI_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
export CI_DIR

# shellcheck source=lib/ci-common.sh
. "${CI_DIR}/lib/ci-common.sh"
# shellcheck source=lib/ci-keys.sh
. "${CI_DIR}/lib/ci-keys.sh"
# shellcheck source=lib/ci-env.sh
. "${CI_DIR}/lib/ci-env.sh"
# shellcheck source=lib/ci-readonly-guard.sh
. "${CI_DIR}/lib/ci-readonly-guard.sh"

ci_require_cmd curl jq docker

# _http 每次把响应体写进 mktemp 文件，一轮跑下来上百个。
# 用**本轮专属**临时目录承接，收尾整目录删除——绝不用 rm /tmp/tmp.*，
# 那会连带删掉同机其它进程的 mktemp 文件。
_CI_RUN_TMP="$(mktemp -d "${TMPDIR:-/tmp}/gb-ci.XXXXXX")"
export TMPDIR="$_CI_RUN_TMP"
trap 'rm -rf "$_CI_RUN_TMP"' EXIT

printf '%s\n' "════════════════════════════════════════════════════════════"
printf '%s\n' " graph-builder 域 · 只读契约用例集"
printf '%s\n' "  target : ${APP_URL}"
printf '%s\n' "  kb     : ${KB_ID} (tenant ${TENANT_ID})"
printf '%s\n' "  audit  : CI_INCLUDE_AUDIT_STREAM=${CI_INCLUDE_AUDIT_STREAM:-0}"
printf '%s\n' "════════════════════════════════════════════════════════════"

# ── 鉴权 ────────────────────────────────────────────────
ci_env_up || { echo "环境准备失败，终止"; exit 2; }

# ── 前置探活：服务不通就别白跑一堆断言 ──────────────────
api_get "$(kb_path deploy-state)"
if [ "$HTTP_CODE" != "200" ]; then
  echo "前置探活失败：deploy-state 返回 HTTP=$HTTP_CODE（服务未就绪或鉴权无效）" >&2
  echo "响应片段：$(head -c 300 "$HTTP_BODY" 2>/dev/null)" >&2
  exit 2
fi
ci_log "前置探活通过（deploy-state HTTP=200）"

# ── 跑用例 ──────────────────────────────────────────────
# 顺序有意为之：先鉴权（最便宜的失败）→ 只读 GET 面 → 质检/门禁 → 分诊 → AI 降级
#             → 跨端点一致性（不钉绝对值，最后压轴）→ SSE（可选）
CASES=(
  c-ro-auth.sh
  c-ro-deploy.sh
  c-ro-content.sh
  c-ro-validate.sh
  c-ro-quality.sh
  c-ro-gate.sh
  c-ro-triage.sh
  c-ro-ai-degradation.sh
  c-ro-consistency.sh
  c-ro-audit-stream.sh
)

_run=0
for _c in "${CASES[@]}"; do
  if [ -n "${CASE_FILTER:-}" ] && [ "${_c#*$CASE_FILTER}" = "$_c" ]; then
    continue
  fi
  _f="${CI_DIR}/cases/${_c}"
  if [ ! -f "$_f" ]; then
    ci_bad "用例文件缺失: cases/${_c}"
    continue
  fi
  _run=$((_run + 1))
  # shellcheck disable=SC1090
  . "$_f"
done

if [ "$_run" -eq 0 ]; then
  echo "没有匹配的用例（CASE_FILTER=${CASE_FILTER:-}）" >&2
  exit 2
fi

# ── 总收尾：全局只读终检 ────────────────────────────────
ci_step "全局只读终检"
ci_info "确认整轮跑完后正式资产未被触碰"
_final_vol="$(_ro_volume_fingerprint)"
_final_db="$(_ro_db_summary)"
_final_cnt="$(_ro_volume_count)"
_final_neo="$(_ro_neo_count)"
ci_log "volume 指纹=${_final_vol}（${_final_cnt} 文件）"
ci_log "DB 摘要=${_final_db}"
ci_log "Neo4j 顶点=${_final_neo:-n/a}"

printf '\n%s\n' "════════════════════════════════════════════════════════════"
ci_summary && _rc=0 || _rc=1
printf '%s\n' " 退出码=${_rc}"
printf '%s\n' "════════════════════════════════════════════════════════════"
exit "$_rc"

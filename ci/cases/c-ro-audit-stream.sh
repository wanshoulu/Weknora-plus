#!/usr/bin/env bash
# c-ro-audit-stream.sh — 审计流（SSE）契约（对应 Fkt c11 的语义半边）
#
# ★ 本用例默认**不跑**，需 CI_INCLUDE_AUDIT_STREAM=1 显式开启。原因（实测 probe13）：
#   audit-stream 每次都要跑真实语义审查，单轮 30-50 秒；且上游**忽略** llm:false /
#   semantic:false / mode:deterministic 三个开关（我方 Go 代理是逐键透传的，
#   已读源码确认，故这是上游行为不是我方的 bug）。放进默认套件会把每轮耗时从实测
#   ~91s 拉到 ~142s，且让「默认套件可无条件廉价重跑」这个前提失效——它不像其它
#   两处模型触点那样能被重试吸收，单轮 30-50s 是纯等待。
#
# ★ 本轮最有价值的发现（实测）：存在**条件 warning 帧**
#   {"type":"warning","message":"AI 语义输出解析失败，本次结果不含语义发现"}
#   出现时 done.summary.semantic 降为 0，但 deterministic 半边照常给 3 条。
#   这正是 c11 要的「降级必须可见」：上游不静默吞掉模型故障，而是显式发一帧警告，
#   同时把语义计数归零。所以帧序不能钉死成固定四帧——warning 允许出现在
#   merged 之后、done 之前。
#
# 断言口径（哪些能钉、哪些不能）：
#   能钉（确定性）：Content-Type、帧前缀 "data: "（带空格）、必需帧按序出现、
#     各帧键序、done.summary 的 nodes/edges/deterministic/batches/coverage、
#     deterministic findings 的 category 与必备字段、零写入。
#   不能钉（非确定）：semantic 条数（实测 0/5/9 漂移）、semantic 的 category 集合、
#     任何 message/suggestion/issue 文案、warning 帧是否出现（取决于模型输出能否解析）。

ci_step "c-ro-audit-stream 审计流 SSE 契约"

if [ "${CI_INCLUDE_AUDIT_STREAM:-0}" != "1" ]; then
  ci_skip "audit-stream 未开启（需 CI_INCLUDE_AUDIT_STREAM=1；单轮 30-50s 真实 LLM 审查）"
  return 0 2>/dev/null || exit 0
fi

ro_snapshot_begin

_ro_headers="$(mktemp)"; _ro_stream="$(mktemp)"; _ro_frames="$(mktemp)"
_t0=$(date +%s)
curl -sS -N -m "${CI_AUDIT_TIMEOUT:-180}" -D "$_ro_headers" \
  -X POST "${APP_URL}$(kb_path audit-stream)" \
  -H "Authorization: Bearer ${AT}" -H "X-Tenant-ID: ${TENANT_ID}" \
  -H 'Content-Type: application/json' -d '{}' > "$_ro_stream" 2>/dev/null
_rc=$?
_t1=$(date +%s)
_bytes="$(wc -c < "$_ro_stream" | tr -d ' ')"
ci_info "SSE 收流完成：exit=$_rc 耗时 $((_t1 - _t0))s 字节 $_bytes"

# ── 把 SSE 帧解析成 JSON 数组（每帧一行，剥掉 "data: " 前缀后用 jq -s 收集）──
# 解析口径：只认 "data: " 开头的行；剥前缀得到 payload；用 jq -s 汇成数组。
# （早期版本用 grep -o '"type":"done".*' + sed 剥前缀，会把 payload 截成非法 JSON，
#   导致后续断言全拿空串——已改为按行剥前缀 + slurp，见本文件头说明。）
sed -n 's/^data: //p' "$_ro_stream" | jq -s '.' > "$_ro_frames" 2>/dev/null
_nframes="$(jq -r 'length' "$_ro_frames" 2>/dev/null || echo 0)"

# ── 传输层契约 ───────────────────────────────────────────
if [ "$_rc" -eq 0 ] || [ "$_rc" -eq 28 ]; then
  ci_ok "SSE 连接建立成功（exit=$_rc；28=超时截断亦可接受）"
else
  ci_bad "SSE 连接失败 exit=$_rc"
fi
assert_contains "$(tr -d '\r' < "$_ro_headers" | tr 'A-Z' 'a-z')" "content-type: text/event-stream" \
  "Content-Type 是 text/event-stream"

# ── 帧前缀：必须是 "data: "（带空格），不得混入无空格变体 ──
_nospace="$(grep -c '^data:{' "$_ro_stream" 2>/dev/null | head -1 || true)"
_nospace="${_nospace:-0}"
assert_eq "$_nospace" "0" "★ 帧前缀统一为 'data: '（带空格）；无 'data:{' 无空格变体"
assert_ge "$_nframes" 4 "至少 4 帧（progress/findings/merged/done），实测 $_nframes"
# 每帧都必须是合法 JSON（解析不出来说明帧被截断或前缀口径错了）
assert_eq "$(jq -r '[.[]|select(.type==null)]|length' "$_ro_frames" 2>/dev/null)" "0" \
  "所有帧都能解析出 type（无非法 JSON 帧）"

# ── 帧序：必需帧按序出现；warning 是条件帧，只允许在 merged 之后 ──
_order="$(jq -r '[.[].type]|join(" ")' "$_ro_frames" 2>/dev/null)"
ci_info "实测帧序：[$_order]"
# 必需帧的相对顺序必须是 progress findings merged done（warning 可插在 merged 与 done 之间）
_req="$(jq -r '[.[].type|select(. == "progress" or . == "findings" or . == "merged" or . == "done")]|join(" ")' "$_ro_frames" 2>/dev/null)"
assert_eq "$_req" "$SSE_REQUIRED_FRAMES" "★ 必需帧按序=[$SSE_REQUIRED_FRAMES]（warning 为条件帧已排除）"
assert_eq "$(jq -r '[.[].type|select(.=="done")]|length' "$_ro_frames" 2>/dev/null)" "1" \
  "恰有 1 帧 done（流必须闭合）"
assert_eq "$(jq -r '.[0].type' "$_ro_frames" 2>/dev/null)" "progress" "首帧必须是 progress"
assert_eq "$(jq -r '.[-1].type' "$_ro_frames" 2>/dev/null)" "done" "末帧必须是 done"
# 若出现 warning，必须在 merged 之后（它是语义审查阶段的降级信号）
_widx="$(jq -r '[.[].type]|index("warning") // -1' "$_ro_frames" 2>/dev/null)"
_midx="$(jq -r '[.[].type]|index("merged") // -1' "$_ro_frames" 2>/dev/null)"
if [ "$_widx" != "-1" ] && [ -n "$_widx" ]; then
  if [ "$_widx" -gt "$_midx" ] 2>/dev/null; then
    ci_ok "★ warning 帧出现在 merged 之后（索引 $_widx > $_midx）：语义降级信号位置合理"
    assert_contains "$(jq -r '.[].message // empty' "$_ro_frames" 2>/dev/null)" "$SSE_WARNING_MSG_KEYWORD" \
      "warning 帧带可读 message（点名语义层降级）"
  else
    ci_bad "warning 帧出现在 merged 之前（索引 $_widx ≤ $_midx）：位置异常"
  fi
else
  ci_info "本轮未出现 warning 帧（模型语义输出解析成功，属正常情况）"
fi

# ── 各帧键序 ─────────────────────────────────────────────
assert_eq "$(jq -c '[.[]|select(.type=="findings")][0]|keys_unsorted' "$_ro_frames" 2>/dev/null)" \
  "$SSE_FRAME_FINDINGS_KEYS" "findings 帧键序冻结=[type,deterministic,semantic,batch]"
assert_eq "$(jq -c '[.[]|select(.type=="merged")][0]|keys_unsorted' "$_ro_frames" 2>/dev/null)" \
  "$SSE_FRAME_MERGED_KEYS" "merged 帧键序冻结=[type,deterministic,semantic]"
assert_eq "$(jq -c '[.[]|select(.type=="done")][0]|keys_unsorted' "$_ro_frames" 2>/dev/null)" \
  "$SSE_FRAME_DONE_KEYS" "done 帧键序冻结=[type,summary]"

# ── done.summary 契约 ────────────────────────────────────
assert_eq "$(jq -c '[.[]|select(.type=="done")][0].summary|keys_unsorted' "$_ro_frames" 2>/dev/null)" \
  "$SSE_DONE_SUMMARY_KEYS" "done.summary 键序冻结"
assert_eq "$(jq -r '[.[]|select(.type=="done")][0].summary.nodes' "$_ro_frames" 2>/dev/null)" \
  "$EXPECT_NODES" "summary.nodes=$EXPECT_NODES（与画布节点数一致）"
assert_eq "$(jq -r '[.[]|select(.type=="done")][0].summary.edges' "$_ro_frames" 2>/dev/null)" \
  "$EXPECT_CANVAS_EDGES" "summary.edges=$EXPECT_CANVAS_EDGES（画布边口径，非部署边）"
assert_eq "$(jq -r '[.[]|select(.type=="done")][0].summary.deterministic' "$_ro_frames" 2>/dev/null)" \
  "$EXPECT_AUDIT_DETERMINISTIC" "summary.deterministic=$EXPECT_AUDIT_DETERMINISTIC（确定性半边稳定）"
assert_eq "$(jq -r '[.[]|select(.type=="done")][0].summary.coverage' "$_ro_frames" 2>/dev/null)" \
  "full" "coverage=full（全量审查）"
# semantic 条数**非确定**（实测 0/5/9 漂移，取决于模型输出能否解析），只钉类型与非负
_sc="$(jq -r '[.[]|select(.type=="done")][0].summary.semantic' "$_ro_frames" 2>/dev/null)"
case "$_sc" in
  ''|null)  ci_bad "summary.semantic 缺失或为 null（语义审查未产出计数）" ;;
  *[!0-9]*) ci_bad "summary.semantic=[$_sc] 不是整数" ;;
  *)        ci_ok "summary.semantic=$_sc（非确定值，只验类型与非负）" ;;
esac
# ★ 降级一致性：若出现 warning（语义解析失败），summary.semantic 必须为 0，
#   不能一边说"不含语义发现"一边又报非零语义计数——那是自相矛盾的假成功。
if [ "$_widx" != "-1" ] && [ -n "$_widx" ]; then
  assert_eq "$_sc" "0" \
    "★ warning 帧出现时 summary.semantic 必须为 0（与『不含语义发现』自洽，不得假成功）"
fi

# ── deterministic findings 契约 ──────────────────────────
_dcount="$(jq -r '[.[]|select(.type=="findings")][0].deterministic|length' "$_ro_frames" 2>/dev/null)"
assert_eq "$_dcount" "$EXPECT_AUDIT_DETERMINISTIC" "findings.deterministic 条数=$EXPECT_AUDIT_DETERMINISTIC"
assert_eq "$(jq -c '[.[]|select(.type=="findings")][0].deterministic[0]|keys_unsorted' "$_ro_frames" 2>/dev/null)" \
  "$SSE_FINDING_KEYS" "finding 项键序冻结=[severity,category,node_ids,edge_ids,issue,suggestion]"
# 每条确定性 finding 必须有 severity/category/suggestion（可行动三件套）
for _f in severity category suggestion; do
  _miss="$(jq -r --arg f "$_f" \
    '[.[]|select(.type=="findings")][0].deterministic|map(select((.[$f]//"")==""))|length' \
    "$_ro_frames" 2>/dev/null)"
  assert_eq "$_miss" "0" "每条 deterministic finding 都有 $_f"
done
# merged 帧的 deterministic 应与 findings 帧一致（合并后不丢确定性发现）
assert_eq "$(jq -r '[.[]|select(.type=="merged")][0].deterministic|length' "$_ro_frames" 2>/dev/null)" \
  "$_dcount" "merged.deterministic 条数与 findings 帧一致（合并不丢确定性发现）"

# ── 与 github graph-builder 的 graph-audit.js 逐字一致（同血统铁证）──
# 这是本套用例里唯一的「跨实现一致性」断言：证明我方在线服务与开源参考包同源。
_cats="$(jq -r '[.[]|select(.type=="findings")][0].deterministic|[.[].category]|join(" ")' "$_ro_frames" 2>/dev/null)"
for _c in $AUDIT_CATEGORY_SHARED; do
  assert_contains "$_cats" "$_c" "★ category [$_c] 与 graph-audit.js 逐字一致（同血统）"
done

rm -f "$_ro_headers" "$_ro_stream" "$_ro_frames"
ro_snapshot_end "c-ro-audit-stream"

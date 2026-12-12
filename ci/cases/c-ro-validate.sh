#!/usr/bin/env bash
# c-ro-validate.sh — 草稿校验与运维只读面（对应 Fkt c04 校验半边 + c06）
#
# 覆盖：validate（草稿/模板双层校验）、draft-history（草稿历史）、
#       deploy-status（部署作业查询的错误契约）。
# 全部零写入、零 LLM、确定性。
#
# validate 的价值：它把「资产本身合法吗」与「模板要求满足吗」分成两层各自给
# valid/errors/warnings，每条问题都带 code+message+path（可定位到具体字段）。
# 223-graph 实测有 111 条 warning，全是同一个 code（OPTIONAL_PRIMARY_LABEL_EMPTY），
# 即「可选主标签为空」——是提示不是阻断，故 valid 仍为 true。

ci_step "c-ro-validate 草稿校验与运维只读面"
ro_snapshot_begin

# ── validate：双层校验 ───────────────────────────────────
api_post_json "$(kb_path validate)" '{}'
assert_http 200 "validate 空 body → 200（校验存储草稿）"
assert_body '.data | keys_unsorted|@json' "$KEYS_VAL_DATA" "validate 键序冻结=[valid,validation]"
assert_body '.data.validation | keys_unsorted|@json' "$KEYS_VAL_VALIDATION" "validation 键序冻结=[asset,template]"
assert_body '.data.validation.asset | keys_unsorted|@json' "$KEYS_VAL_LAYER" "asset 层键序冻结=[valid,errors,warnings]"
assert_body '.data.validation.template | keys_unsorted|@json' "$KEYS_VAL_LAYER" "template 层键序冻结=[valid,errors,warnings]"
assert_body '.data.valid|type' "boolean" "valid 是布尔"
assert_body '.data.valid' "true" "223-graph 草稿整体合法"
assert_body '.data.validation.asset.valid' "true" "资产层合法"
assert_body '.data.validation.asset.errors|length' 0 "资产层零错误"
assert_body '.data.validation.template.errors|length' 0 "模板层零错误（warning 不阻断）"

# ── 每条问题必须可行动：code + message + path 三件套 ──────
assert_ge "$(jqf '.data.validation.template.warnings|length')" 1 "模板层至少 1 条 warning（223-graph 实测 111 条）"
assert_body '.data.validation.template.warnings[0] | keys_unsorted|@json' "$KEYS_VAL_ISSUE" \
  "★ 问题项键序冻结=[code,message,path]（三件套缺一不可）"
assert_ne "$(jqf '.data.validation.template.warnings[0].code')" "" "warning 有 code"
assert_ne "$(jqf '.data.validation.template.warnings[0].message')" "" "warning 有 message"
assert_ne "$(jqf '.data.validation.template.warnings[0].path')" "" "warning 有 path（能定位到具体字段）"
# path 必须是 JSONPath 风格、指向 graph.* 的具体位置，否则运维无法据此修数据
assert_contains "$(jqf '.data.validation.template.warnings[0].path')" "graph." \
  "path 指向 graph.* 具体位置（实测形如 graph.edges[0].properties.evidence）"
# 所有 warning 都得是已知 code，出现陌生 code 说明上游加了新校验而用例没跟上
_unknown="$(jqf '[.data.validation.template.warnings[].code]|unique|map(select(. != "OPTIONAL_PRIMARY_LABEL_EMPTY"))|join(",")')"
assert_eq "$_unknown" "" "warning code 全在已知集合内（新 code 需先更新用例）"

# ── 畸形 body → 400，不得 500 ────────────────────────────
api_post_json "$(kb_path validate)" '{bad'
assert_http 400 "validate 畸形 body → 400"
assert_body '.error.code' "$ERR_CODE_BAD_REQUEST" "validate 畸形 body code=$ERR_CODE_BAD_REQUEST"

# ── draft-history：草稿历史（本资产无草稿改动，items 为空但形状稳定）──
api_get "$(kb_path draft-history)"
assert_http 200 "draft-history → 200"
assert_body '.data | keys_unsorted|@json' "$KEYS_DRAFT_HISTORY" "draft-history 键序冻结=[asset,items]"
assert_body '.data.asset' "kb-${KB_ID}" "draft-history 绑定本资产"
assert_body '.data.items|type' "array" "items 是数组（空数组不是 null——前端直接 map 不会炸）"

# ── deploy-status：缺 deploy_id 的错误契约 ───────────────
# deploy-status 要 ?deploy_id=xxx；不给就是 400，且消息点名缺哪个参数。
api_get "$(kb_path deploy-status)"
assert_http 400 "deploy-status 缺 deploy_id → 400"
assert_body '.error.code' "$ERR_CODE_BAD_REQUEST" "deploy-status code=$ERR_CODE_BAD_REQUEST"
assert_contains "$(jqf '.error.message')" "deploy_id" "错误消息点名 deploy_id（可行动）"

ro_snapshot_end "c-ro-validate"

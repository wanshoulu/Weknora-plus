#!/usr/bin/env bash
# c-ro-gate.sh — 发布门禁只读面（对应 Fkt c04 的只读部分）
#
# release-gate 是发布确认对话框在真正 publish 之前预演 blockers/warnings 的入口。
# 它**不是**纯只读的 GET，但实测归因（probe_attr）确认它零写入：
#   volume UNCHANGED / Neo4j 不变 / WeKnora DB 不变。
# 原因：门禁只「校验」调用方给的画布文档；请求省略 document 时，代理会
#   gbLoadCanvasGraph + gbLoadAssetSchema **读**存储的草稿，再走与 save-draft
#   相同的 canvas→document 转换，让门禁看到的正是下次 publish 会发的东西。
#   读 ≠ 写，故仍在只读范围内。
#
# 本用例只做 c04 的只读半边（门禁判定 + 错误契约）。
# c04 的写半边（publish → 审批 → 版本落地）需要探针 KB，按用户「只做只读用例」
# 的决定不在本套范围内。

ci_step "c-ro-gate 发布门禁只读面"
ro_snapshot_begin

# ── 门禁主路径：省略 document，回落到存储草稿 ────────────
api_post_json "$(kb_path release-gate)" '{}'
assert_http 200 "release-gate 空 body → 200（回落读存储草稿）"
assert_body '.data | keys_unsorted|@json' "$KEYS_RG_DATA" "release-gate 键序冻结=[passed,checkedAt,blockers,warnings,quality]"
assert_body '.data.quality | keys_unsorted|@json' "$KEYS_RG_QUALITY" "quality 子块键序冻结"
assert_body '.data.passed|type' "boolean" "passed 是布尔（门禁结论）"
assert_body '.data.blockers|type' "array" "blockers 是数组"
assert_body '.data.warnings|type' "array" "warnings 是数组"
assert_ne "$(jqf '.data.checkedAt')" "" "checkedAt 非空（门禁确实跑过）"
assert_ne "$(jqf '.data.checkedAt')" "null" "checkedAt 非 null"

# 223-graph 是已部署的健康资产，门禁应当放行
assert_body '.data.passed' "true" "223-graph 门禁 passed=true（健康资产应放行）"
assert_body '.data.blockers|length' 0 "无阻断项（blockers 为空）"

# quality 子块的计数必须与 findings 自洽：errorCount=0 才可能 passed=true
assert_body '.data.quality.errorCount' 0 "quality.errorCount=0（与 passed=true 自洽）"
assert_body '.data.quality.warningCount|type' "number" "warningCount 是数值"
assert_body '.data.quality.infoCount|type' "number" "infoCount 是数值"
assert_body '.data.quality.topErrors|type' "array" "topErrors 是数组"
# ★ 实测：门禁内嵌质检的 modelSource 是 "none"，与 quality-scan 的 "derived" 不同。
#   这不是笔误——门禁只跑确定性校验，压根没有模型参与，故连「派生」都算不上。
#   钉住这个差异，否则有人「顺手统一」两处取值就会破坏前端对降级来源的判断。
assert_body '.data.quality.modelSource' "none" \
  "★ 门禁 modelSource=none（与 quality-scan 的 derived 刻意不同：门禁完全不碰模型）"
assert_ne "$(jqf '.data.quality.modelSource')" "$QS_MODEL_SOURCE_DERIVED" \
  "门禁 modelSource 不得等于 quality-scan 的 derived（两处口径独立）"
assert_body '.data.quality.score|type' "object" "quality.score 是对象（复用质检评分）"
assert_ne "$(jqf '.data.quality.scanId')" "" "quality.scanId 非空（可追溯到具体扫描）"

# ── 门禁与 quality-scan 的一致性：同一资产两处评分必须同源 ──
_gate_score="$(jqf '.data.quality.score.overall')"
api_post_json "$(kb_path quality-scan)" '{"llm":false}'
_scan_score="$(jqf '.data.score.overall')"
assert_eq "$_gate_score" "$_scan_score" \
  "门禁内嵌评分($_gate_score) == quality-scan 评分($_scan_score)：两处同源不漂移"

# ── 门禁的 quality 必须带 dimensions（前端复用同一评分环组件）──
api_post_json "$(kb_path release-gate)" '{}'
assert_body '.data.quality.score.dimensions|length' 4 "门禁评分同样 4 维"
assert_body '[.data.quality.score.dimensions[]|{key,skipped}]|@json' "$QS_DIMS_SKIPPED" \
  "★ 门禁内嵌的 AI 降级形状与 quality-scan 一致（recall/semantic skipped）"

# ── 调用方传 document 时代理必须强制用自己的 asset ───────
# 安全契约：asset 键由代理 gbAssetKey(kbId) 覆盖，调用方无法越权指定别的资产。
# 实测行为（需钉住，因为它容易被人「顺手修掉」）：
#   · 传入伪造 asset="kb-evil" → HTTP 200，代理静默忽略并强制用本资产键；
#   · 一旦调用方显式给了 document，门禁就不再回落读存储草稿，也就不再内嵌质检，
#     于是 quality 变成 null（不是 {}，不是缺字段）。骨架仍是 5 键。
api_post_json "$(kb_path release-gate)" \
  '{"asset":"kb-someone-elses-asset","document":{"nodes":[],"edges":[]}}'
assert_http 200 "传入伪造 asset → 200（代理静默忽略，不越权、不报错）"
assert_body '.data | keys_unsorted|@json' "$KEYS_RG_DATA" "伪造 asset 下骨架仍完整 5 键"
assert_body '.data.quality' "null" \
  "★ 显式传 document 时 quality=null（不再回落读草稿、不再内嵌质检）"
assert_body '.data.passed|type' "boolean" "显式 document 下仍给出门禁结论（passed 是布尔）"

# 对照组：省略 document 时 quality 必须是对象（回落读存储草稿 + 内嵌质检）
api_post_json "$(kb_path release-gate)" '{}'
assert_body '.data.quality|type' "object" "省略 document 时 quality 是对象（回落读草稿）"

# 畸形 body → 400 且消息点名 release gate（可行动）
api_post_json "$(kb_path release-gate)" '{oops'
assert_http 400 "release-gate 畸形 body → 400"
assert_body '.error.code' "$ERR_CODE_BAD_REQUEST" "畸形 body code=$ERR_CODE_BAD_REQUEST"
assert_body '.error.message' "Invalid release gate request body" \
  "畸形 body 消息精确命中（点名 release gate）"

ro_snapshot_end "c-ro-gate"

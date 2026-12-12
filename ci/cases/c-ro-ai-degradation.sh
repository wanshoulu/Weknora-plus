#!/usr/bin/env bash
# c-ro-ai-degradation.sh — AI 链路的「失败形状」必须稳定可预期（对应 Fkt c11）
#
# Fkt c11 头注的洞察，本用例照搬为断言目标：
#   「AI 端点最容易出现的回归不是『模型答错了』，而是『模型不可用时静默返回空结果』
#     ——前端看不出区别，用户以为图谱没问题。」
#
# 所以这里断言的不是分数高低，而是**降级必须可见**：
#   1. 无模型时 recall/semantic 两维必须显式 skipped=true 且 score=null（不是 0）；
#   2. 必须带机器可读的降级标记（modelSource=derived / modelDerived=true / score.skipped）；
#   3. 打了分的维度必须真有数值，不能全 null 假装扫过；
#   4. triage 的相关性判定是 fail-open：闸门命中时 relevance=null（不是 false）——
#      null 表示「没能判定」，false 表示「判定为不相关」，混用会让一次 gb 故障
#      变成对正常文档的错误否决；
#   5. 降级时仍必须给出**完整骨架**（键序不变），前端才不会因字段缺失而崩。
#
# ★ 这条用例把 P0-A 的前端修复钉成了契约：223-graph 在 llm:false 下拿
#   overall=100/grade=A，而 93/94 个节点其实「说法不足」。A 级不是假分数，
#   但它**必须**伴随「两维被跳过」的信号，否则前端画出满分环就是误导。
#   前端 GraphQualityTab.vue 靠 score.dimensions[].skipped 画那条警示横幅，
#   所以这里断言该信号存在且形状正确。
#
# 全程零真实 LLM 调用：只走 llm:false / 缺省 / 闸门路径。

ci_step "c-ro-ai AI 降级形状契约"
ro_snapshot_begin

# ── 1. 降级形状：skipped 维度显式声明 ────────────────────
api_post_json "$(kb_path quality-scan)" '{"llm":false}'
assert_http 200 "quality-scan llm:false → 200"
assert_body '[.data.score.dimensions[]|{key,skipped}]|@json' "$QS_DIMS_SKIPPED" \
  "★ 降级形状：recall/semantic 显式 skipped=true（不是静默省略）"
assert_body '[.data.score.dimensions[]|select(.skipped==true)]|length' 2 \
  "恰有 2 个维度被跳过（recall + semantic）"
assert_body '[.data.score.dimensions[]|select(.skipped==false)]|length' 2 \
  "恰有 2 个维度真打了分（structure + connectivity）"

# ── 2. 跳过维度的 score 必须是 null，不是 0 ──────────────
# 0 会被前端画成「这一维得了零分」，null 才是「这一维没评」。语义不同，必须钉死。
for _k in recall semantic; do
  assert_body ".data.score.dimensions[]|select(.key==\"$_k\")|.score" "null" \
    "★ ${_k}.score=null（不是 0：未评 ≠ 零分）"
  assert_body ".data.score.dimensions[]|select(.key==\"$_k\")|.skipped" "true" \
    "${_k}.skipped=true"
done
# 打了分的维度必须是数值
for _k in structure connectivity; do
  assert_body ".data.score.dimensions[]|select(.key==\"$_k\")|.score|type" "number" \
    "★ ${_k}.score 是数值（降级时仍有真实产出，不是全 null 假装扫过）"
  assert_body ".data.score.dimensions[]|select(.key==\"$_k\")|.skipped" "false" \
    "${_k}.skipped=false"
done

# ── 3. 机器可读的降级标记 ────────────────────────────────
assert_body '.data.modelSource' "$QS_MODEL_SOURCE_DERIVED" "modelSource=$QS_MODEL_SOURCE_DERIVED（明示派生，不冒充模型结果）"
assert_ne "$(jqf '.data.modelSource')" "model" "modelSource 不得谎称为 model"
assert_body '.data.modelDerived' "true" "modelDerived=true（前端据此判断是否为模型结论）"
assert_body '.data.score.skipped|@json' "$QS_SCORE_SKIPPED" "score.skipped 声明 source 层被跳过"
assert_body '.data.semantic' "null" "semantic 块为 null（语义规则未跑）"
# 语义摘要为 null 时，summary 的语义计数必须是 0 而不是缺失——前端算总数不会 NaN
assert_body '.data.summary.byLayer | keys_unsorted|@json' "$KEYS_QS_SUMMARY_BYLAYER" \
  "summary.byLayer 两层齐全（降级也保留骨架）"
assert_body '.data.summary.byLayer.source' 0 "source 层 findings=0（该层规则未执行，计数为 0 不是缺失）"
assert_body '.data.summary.findingCount|type' "number" "findingCount 是数值"

# ── 3b. 权重契约：四维加权必须闭合到 100 ─────────────────
# 前端评分环按 weight 加权，权重和不是 100 时 overall 就会算歪。
# structure35 + recall20 + semantic20 + connectivity25 = 100（实测冻结）。
assert_body '[.data.score.dimensions[].weight]|add' 100 "★ 四维权重之和=100（加权口径闭合）"
assert_body '[.data.score.dimensions[]|{key,weight}]|@json' "$QS_DIM_WEIGHTS" "各维权重冻结"
# connectivity 是**派生维度**：它没有对应规则，由 score.metrics 的连通性指标算出
# （components/orphanRatio/edgeNodeRatio）。这解释了为什么无模型时它仍能打分。
assert_body '[.data.rules[]|select(.score.dimension=="connectivity")]|length' 0 \
  "★ connectivity 无对应规则（派生自 metrics，故降级时仍能打分）"
assert_body '.data.score.metrics.nodeCount' "$EXPECT_NODES" "metrics.nodeCount=$EXPECT_NODES（与画布节点数一致）"
assert_body '.data.score.metrics.edgeCount' "$EXPECT_CANVAS_EDGES" "metrics.edgeCount=$EXPECT_CANVAS_EDGES（画布边口径）"
assert_body '.data.score.metrics.components' 1 "components=1（223-graph 是单连通图，无孤岛）"
assert_body '.data.score.metrics.orphanRatio' 0 "orphanRatio=0（无孤立节点）"

# ── 4. 降级时仍给完整骨架（键序不变）────────────────────
# 「模型挂了→响应少几个字段」是最隐蔽的回归。钉死骨架：降级路径与正常路径同构。
assert_keyset '.data' "$KEYS_QS_DATA_SORTED" "★ 降级时 .data 仍是完整 29 键集合（骨架不缩水）"
assert_key_present '.data' "cacheHit" "$KEYS_QS_DATA_N" "降级时 cacheHit 仍在（键数=$KEYS_QS_DATA_N）"
assert_body '.data.score | keys_unsorted|@json' "$KEYS_QS_SCORE" "降级时 score 键序完整"
assert_body '.data.rules | length' "$QS_RULES_N" "降级时仍返回全部 $QS_RULES_N 条规则定义"
# 规则清单必须仍含需要模型的语义规则：规则「可见」但本次「未执行」，
# 前端才能解释为什么这一维是灰的，而不是让用户以为没有这条规则。
assert_body '[.data.rules[]|select(.engine=="llm" or .engine=="mixed")]|length' \
  "$QS_RULES_NEED_MODEL_N" \
  "★ 仍列出 $QS_RULES_NEED_MODEL_N 条依赖模型的规则（可见但未执行）"
assert_body '[.data.rules[]|select(.engine=="deterministic")]|length' \
  "$QS_RULES_DETERMINISTIC_N" \
  "$QS_RULES_DETERMINISTIC_N 条确定性规则（降级时照常执行）"
# 机制闭环：能阻断发布的只有确定性那两条，故「无模型时门禁仍可放行」是自洽的
assert_body '[.data.rules[]|select(.blocking==true)]|length' "$QS_RULES_BLOCKING_N" \
  "★ 仅 $QS_RULES_BLOCKING_N 条规则可阻断（都是确定性规则：降级不影响门禁判定）"
assert_body '[.data.rules[]|select(.blocking==true and .engine!="deterministic")]|length' 0 \
  "不存在「需模型且可阻断」的规则（否则无模型时门禁会瞎判）"
# 跳过的维度必须正好是被跳过那层规则所占的维度（机制自洽，不是随机少几个字段）
assert_body '[.data.rules[]|select(.layer=="source")|.score.dimension]|unique|@json' \
  "$(printf '%s' '["recall","semantic"]')" \
  "★ source 层规则恰好覆盖 recall+semantic 两维（与 skipped 的两维一一对应）"
assert_body '[.data.rules[]|select(.layer=="graph")|.score.dimension]|unique|@json' \
  "$(printf '%s' '["structure"]')" \
  "graph 层规则覆盖 structure 维（故该维降级时仍能打分）"
# overall/grade 必须存在且类型正确：降级不等于不给结论
assert_body '.data.score.overall|type' "number" "overall 是数值"
assert_ne "$(jqf '.data.score.grade')" "" "grade 非空"
assert_body '.data.score.blocking|type' "boolean" "blocking 是布尔"

# ── 5. P0-A 契约：高分必须伴随可见的跳过信号 ─────────────
# 这条是 P0-A 修复的反向锁：如果哪天 overall 拿满分而 skipped 信号消失了，
# 前端就会重新画出「无警示的满分 A 环」——即 P0-A 修的那个误导。
_ov="$(jqf '.data.score.overall')"
_sk="$(jqf '[.data.score.dimensions[]|select(.skipped==true)]|length')"
if [ "$_ov" -ge 90 ] 2>/dev/null; then
  if [ "$_sk" -ge 1 ] 2>/dev/null; then
    ci_ok "★ 高分(overall=$_ov)伴随 $_sk 个 skipped 维度：前端可据此画警示横幅（P0-A 契约）"
  else
    ci_bad "overall=$_ov 但零个 skipped 维度：前端无法得知有维度未评（P0-A 误导回归）"
  fi
else
  ci_info "overall=$_ov < 90，P0-A 满分误导前提不成立，跳过该断言"
  CI_SKIP=$((CI_SKIP + 1))
fi
# 反向：skipped 存在时 score.skipped 也必须非空（两处信号一致，前端读哪个都对）
if [ "$_sk" -ge 1 ] 2>/dev/null; then
  assert_ge "$(jqf '.data.score.skipped|length')" 1 "有维度 skipped 时 score.skipped 也非空（信号双写一致）"
fi

# ── 6. triage 的 fail-open 语义：null ≠ false ────────────
# 闸门命中（<50 字符）时上游根本没调模型，此时 relevance.relevant 必须是 null。
# 若变成 false，一次 gb 故障/闸门误判就会升级成「文档不相关」的错误否决。
_s="$(cat "${CI_DIR}/fixture/triage-short.txt")"
api_post_json "$(kb_path document-triage)" "$(jq -n --arg t "$_s" '{text:$t}')"
assert_http 200 "triage 短文本 → 200"
assert_body '.data.relevance.relevant' "null" \
  "★ fail-open：未判定时 relevant=null（不是 false，不冒充否决结论）"
assert_body '.data.relevance.confidence' "null" "未判定时 confidence=null（不是 0）"
assert_body '.data.recommendation.mode' "reject" "闸门 reject 由确定性规则给出（不依赖模型）"
# reject 的理由必须点名确定性原因（字符数），而非「模型认为不相关」
assert_contains "$(jqc '.data.recommendation.reasons|join(",")')" "50" \
  "reject 理由点名 50 字符闸门（确定性依据，可复核）"

# ── 7. llm:true 在模型不可用/命中缓存时不得 5xx ──────────
# 「请求了模型但没有」必须优雅降级成 200 + derived 形状，不能 500 让前端白屏。
api_post_json "$(kb_path quality-scan)" '{"llm":true}'
assert_http 200 "quality-scan llm:true → 200（模型不可用/缓存命中均不得 5xx）"
assert_ne "$HTTP_CODE" "503" "不得因模型侧问题回 503（gbReadError 只该在上游真不可达时触发）"
assert_keyset '.data' "$KEYS_QS_DATA_SORTED" "llm:true 骨架与 llm:false 同构（键集合一致）"
assert_body '.data.score.dimensions | length' 4 "llm:true 仍 4 维（维度数不随模型可用性变化）"

ro_snapshot_end "c-ro-ai-degradation"

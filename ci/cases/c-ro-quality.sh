#!/usr/bin/env bash
# c-ro-quality.sh — 质量流水线契约（对应 Fkt c09）
#
# 这是全套用例里最硬的一条：**冻结质检响应的 29 键序**。
# 前端 GraphQualityTab.vue 按位置/按名读 score.dimensions[].skipped 来画评分环，
# 上游改字段顺序或增删键时前端不会报错、只会静默错位——所以顺序必须钉死。
#
# 只读口径（实测归因，probe_attr）：
#   quality-scan **不是**纯只读——它会写 gb volume 的 quality/scans/latest.json
#   （扫描结果缓存）。它不动图资产、不动 Neo4j、不动 WeKnora DB。
#   因此 ci-keys.sh 的 RO_ALLOWED_WRITES 白名单了这一条，守卫只放行它。
#   若哪天质检开始写别的文件，ro_snapshot_end 会立刻失败。
#
# 全程 llm:false（确定性通道），断言形状与降级，不断言模型答得对不对。

ci_step "c-ro-quality 质量流水线契约"
ro_snapshot_begin

# ── 主扫描：llm:false 确定性通道 ─────────────────────────
api_post_json "$(kb_path quality-scan)" '{"llm":false}'
assert_http 200 "quality-scan llm:false → 200"

# ★ 顶层键序冻结：cacheHit 位置上游会偶发抖动（见 ci-keys.sh 说明），故剔除它
#   后冻结其余 28 键的精确顺序，再单独断言 cacheHit 存在且总键数为 29。
assert_keyseq_omit '.data' "$KEYS_QS_DATA_NO_CACHEHIT" "cacheHit" \
  "★ quality-scan .data 键序冻结（28 键，豁免位置抖动的 cacheHit）"
assert_key_present '.data' "cacheHit" "$KEYS_QS_DATA_N" \
  "★ cacheHit 存在且总键数恒为 $KEYS_QS_DATA_N（字段未丢）"
assert_body '.data.cacheHit|type' "boolean" "cacheHit 是布尔（前端按名读，不按位置）"
assert_body '.data.score | keys_unsorted|@json' "$KEYS_QS_SCORE" "score 键序冻结"
assert_body '.data.score.dimensions[0] | keys_unsorted|@json' "$KEYS_QS_DIM" "dimensions[] 项键序冻结"
assert_body '.data.summary | keys_unsorted|@json' "$KEYS_QS_SUMMARY" "summary 键序冻结"
assert_body '.data.score.metrics | keys_unsorted|@json' "$KEYS_QS_METRICS" "score.metrics 键序冻结"
assert_body '.data.layers | keys_unsorted|@json' "$KEYS_QS_LAYERS" "layers 键序冻结（source/graph 两层）"

# ── 规则清单：6 条确定性规则 ─────────────────────────────
assert_body '.data.rules | length' "$QS_RULES_N" "确定性规则数=$QS_RULES_N"
assert_body '[.data.rules[].id]|@json' "$QS_RULE_IDS" "规则 ID 清单=[R01..R04,G01,G02]"
assert_body '.data.rules[0] | keys_unsorted|@json' "$KEYS_QS_RULE" "rules[] 项键序冻结"
# 6 条规则必须**共用同一套键序**（实测 unique|length=1）。
# 若某条规则少一个字段，前端按统一列渲染质检表就会出现空洞——钉住防止形状分叉。
assert_body '[.data.rules[]|keys_unsorted]|unique|length' 1 \
  "★ $QS_RULES_N 条规则共用同一套键序（无形状分叉）"
assert_body '.data.score.rulesVersion' "$QS_RULES_VERSION" "rulesVersion=$QS_RULES_VERSION（版本漂移即报警）"
# 规则必须分属两层，且每条都带可执行建议
assert_body '[.data.rules[]|select(.layer=="source")]|length' 4 "源表层规则 4 条（R01-R04）"
assert_body '[.data.rules[]|select(.layer=="graph")]|length' 2 "图层层规则 2 条（G01/G02）"
assert_body '[.data.rules[]|select((.suggestion//"")=="" )]|length' 0 "每条规则都有 suggestion（可行动）"

# ── AI 降级形状（c11 的核心）─────────────────────────────
# 无模型时：recall/semantic 两维 skipped（score=null 不参与加权），
# structure/connectivity 仍然算分。这个形状必须稳定，否则前端评分环会画错。
assert_body '[.data.score.dimensions[]|{key,skipped}]|@json' "$QS_DIMS_SKIPPED" \
  "★ AI 降级形状：structure/connectivity 打分，recall/semantic 跳过"
assert_body '.data.modelSource' "$QS_MODEL_SOURCE_DERIVED" "modelSource=$QS_MODEL_SOURCE_DERIVED（派生，非模型）"
assert_body '.data.modelDerived' "true" "modelDerived=true"
assert_body '.data.score.skipped|@json' "$QS_SCORE_SKIPPED" "score.skipped 声明 source 层"
assert_body '.data.semantic' "null" "semantic 块为 null（未跑语义规则）"
# 两维 skipped 时 score 必须是 null 而非 0——0 会被前端当成「得了零分」
assert_body '.data.score.dimensions[]|select(.key=="recall")|.score' "null" "recall.score=null（非 0，不参与加权）"
assert_body '.data.score.dimensions[]|select(.key=="semantic")|.score' "null" "semantic.score=null（非 0，不参与加权）"
# 打了分的两维必须有数值且非 skipped
assert_body '.data.score.dimensions[]|select(.key=="structure")|.score|type' "number" "structure.score 是数值"
assert_body '.data.score.dimensions[]|select(.key=="connectivity")|.score|type' "number" "connectivity.score 是数值"

# ── 分页与筛选契约 ───────────────────────────────────────
assert_body '.data.totalFindings|type' "number" "totalFindings 是数值"
assert_body '.data.hasMore' "false" "本资产无分页截断（findings 少于 limit）"
assert_body '.data.limit' 500 "默认 limit=500"
assert_body '.data.findings|type' "array" "findings 是数组"
# ★ .data.ignores 是**对象**不是数组（实测，名字是复数容易误判）：
#   它是「本轮扫描生效的豁免聚合」，含 ruleIds/findingIds/计数/staleFindingIds。
assert_body '.data.ignores | type' "object" "ignores 是对象（豁免聚合，不是数组）"
assert_body '.data.ignores | keys_unsorted|@json' "$KEYS_QS_IGNORES" "★ ignores 键序冻结（6 键）"
assert_body '.data.ignores.ruleIds|type' "array" "ignores.ruleIds 是数组"
assert_body '.data.ignores.findingIds|type' "array" "ignores.findingIds 是数组"
assert_body '.data.ignores.ignoredCount|type' "number" "ignores.ignoredCount 是数值"
# 豁免计数必须与 id 清单长度自洽，否则前端「已忽略 N 条」会显示错数
# 注意 jq 优先级：必须给两个 length 各自加括号，否则
#   .data.ignores.ruleIds|length + (.findingIds|length)
# 会被解析成 .ruleIds | (length + (.findingIds|length))，
# 此时 .findingIds 在数组上下文里不存在 → 报错 → 断言拿到空串。
assert_body '.data.ignores.ignoredCount' \
  "$(jqf '((.data.ignores.ruleIds|length) + (.data.ignores.findingIds|length))')" \
  "ignoredCount == ruleIds+findingIds 长度（计数自洽）"
assert_body '.data.ignores.staleFindingIds|type' "array" "staleFindingIds 是数组（失效豁免，前端可提示清理）"

# ── llm 字段缺省 == llm:false（不得隐式调模型）───────────
# 实测：不传 llm 与 llm:false 形状完全一致，且 llm:true 也走同一缓存路径。
# 钉住「缺省不烧模型」，否则一次前端漏传参数就会变成静默的模型开销。
api_post_json "$(kb_path quality-scan)" '{}'
assert_http 200 "quality-scan 空 body → 200（跑当前草稿）"
assert_body '.data.modelSource' "$QS_MODEL_SOURCE_DERIVED" "缺省 llm 字段仍走 derived（不隐式调模型）"
assert_body '[.data.score.dimensions[]|{key,skipped}]|@json' "$QS_DIMS_SKIPPED" "缺省时降级形状与 llm:false 一致"

# ── llm:true 的形状稳定性（不断言模型结果）───────────────
# 实测 llm:true 命中缓存、0.03s 返回，键序与 llm:false 完全一致。
# 这里只钉「开了 llm 也不许改响应骨架」，不钉具体分数（非确定性）。
api_post_json "$(kb_path quality-scan)" '{"llm":true}'
assert_http 200 "quality-scan llm:true → 200（不因模型不可用而 500）"
assert_keyset '.data' "$KEYS_QS_DATA_SORTED" "llm:true 的 .data 键集合与 llm:false 相同（骨架不缩水）"
assert_key_present '.data' "cacheHit" "$KEYS_QS_DATA_N" "llm:true 时 cacheHit 仍在（键数=$KEYS_QS_DATA_N）"
assert_body '.data.score | keys_unsorted|@json' "$KEYS_QS_SCORE" "llm:true 的 score 键序相同"
assert_body '.data.score.dimensions | length' 4 "llm:true 仍是 4 个维度"

# ── 豁免清单只读面 ───────────────────────────────────────
api_get "$(kb_path quality-ignores)"
assert_http 200 "quality-ignores → 200"
assert_body '.data | keys_unsorted|@json' "$KEYS_IGNORES_DATA" "quality-ignores 键序冻结"
assert_body '.data.assetId' "kb-${KB_ID}" "豁免清单绑定到本资产"
assert_body '.data.activeRuleIds|type' "array" "activeRuleIds 是数组"
assert_body '.data.activeFindingIds|type' "array" "activeFindingIds 是数组"

ro_snapshot_end "c-ro-quality"

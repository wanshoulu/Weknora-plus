#!/usr/bin/env bash
# c-ro-triage.sh — document-triage 确定性判定契约（对应 Fkt c07）
#
# 分诊是抽取前的健康检查：在烧一次完整抽取之前先拦掉过短/乱码/离题文档。
# 拦截成本分两档（实测）：<50 字符闸门是**零 LLM** 的确定性判定（故 relevance=null，
# 证明闸门生效时根本没调模型）；乱码/离题判定要走相关性半边，实测 1.5-2.1s/次真实
# 模型调用——远小于一次完整抽取，但不是免费的。本用例因此只钉前者与各处形状。
#
# ★ 确定性 vs 非确定性的分界（实测 probe7，这是本用例的命门）：
#   确定性、可断言：
#     · <50 字符闸门 → mode=reject，且 relevance.relevant=null（证明闸门生效时根本没调模型）
#     · 5 块键序、profile 键序、plan 三键、structure 形状
#     · 空 body 的错误码 ORG_GRAPH_TRIAGE_EMPTY
#   非确定性、**绝不断言**：
#     · relevance.confidence / contentTypes / recommendation.reasons 的文案与数值
#     实测同一输入跑两遍：confidence 0.95→0.98、contentTypes 7→10、reasons 文本全变。
#     且 llm:false **不能**让 relevance 变确定（实测仍 0.95/ct=4 vs ct=9）——
#     分诊的相关性半边不吃 llm 开关。钉这些值只会造出一套随机红的假用例。
#
# 只读：probe_attr 归因 document-triage = volume UNCHANGED（纯文本通道不落任何东西）。

ci_step "c-ro-triage 文档分诊契约"
ro_snapshot_begin

_fix() { printf '%s' "$(cat "${CI_DIR}/fixture/$1")"; }

# ── 5 块键序 + 子块键序 ──────────────────────────────────
# 长文本会过 relevance 的 LLM 通道（实测 1.5-2.1s/次），上游偶发瞬时错误，故用重试版。
# 注意：重试只用于「形状断言」这类不依赖具体模型结论的调用；下面的 <50 字符闸门
# 走的是确定性短路（不调模型），**不**重试，否则会把真失败盖过去。
_t="$(_fix triage-long.txt)"
_body="$(jq -n --arg t "$_t" '{text:$t}')"
api_post_json_retry "$(kb_path document-triage)" "$_body"
assert_http 200 "document-triage 正常文本 → 200"
assert_body '.data | keys_unsorted|@json' "$KEYS_DT_DATA" "★ triage 5 块键序冻结"
assert_body '.data.profile | keys_unsorted|@json' "$KEYS_DT_PROFILE" "profile 键序冻结"
assert_body '.data.plan | keys_unsorted|@json' "$KEYS_DT_PLAN" "plan 键序冻结（blocks/estSeconds/llmCalls）"
assert_body '.data.recommendation | keys_unsorted|@json' "$KEYS_DT_RECOMMENDATION" "recommendation 键序冻结"
assert_body '.data.relevance | keys_unsorted|@json' "$KEYS_DT_RELEVANCE" "relevance 键序冻结"

# ── plan 恒非空：分诊的核心卖点就是抽取成本预估 ──────────
# P0-B 补的就是这块 UI；它按文本长度算，不依赖模型，故必须稳定可断言。
assert_body '.data.plan.blocks|type' "number" "plan.blocks 是数值（抽取分块数）"
assert_body '.data.plan.estSeconds|type' "number" "plan.estSeconds 是数值（预计秒数）"
assert_body '.data.plan.llmCalls|type' "number" "plan.llmCalls 是数值（预计模型调用次数）"
assert_ge "$(jqf '.data.plan.blocks')" 1 "plan.blocks ≥ 1（非空预估）"
assert_ge "$(jqf '.data.plan.llmCalls')" 1 "plan.llmCalls ≥ 1"

# ── profile 确定性：字符/行数统计不吃模型 ────────────────
assert_ge "$(jqf '.data.profile.chars')" 50 "profile.chars ≥ 50（长文本）"
assert_body '.data.profile.garbledRatio|type' "number" "garbledRatio 是数值"
assert_body '.data.profile.garbledRatio' 0 "正常中文文本 garbledRatio=0"
assert_body '.data.profile.tableLikeRatio|type' "number" "tableLikeRatio 是数值"

# ── 纯文本通道 structure 恒为 null（P0-B 的实证依据）─────
assert_body '.data.structure' "null" "纯文本通道 structure=null（structure 派生自 sheets 入参）"

# ── <50 字符闸门：确定性 reject ──────────────────────────
_s="$(_fix triage-short.txt)"
api_post_json "$(kb_path document-triage)" "$(jq -n --arg t "$_s" '{text:$t}')"
assert_http 200 "极短文本 → 200（判定为 reject，不是错误）"
assert_body '.data.recommendation.mode' "reject" "★ <50 字符确定性 reject"
assert_body '.data.recommendation.reasons|type' "array" "reject 带 reasons 数组"
assert_ge "$(jqf '.data.recommendation.reasons|length')" 1 "reject 至少 1 条理由（可行动）"
assert_contains "$(jqc '.data.recommendation.reasons|join(",")')" "50" "reject 理由点名 50 字符阈值"
# 闸门生效时 relevance.relevant 必须是 null：证明「没调模型就否掉了」，
# 这是分诊省钱的机制证据，也是 fail-open 语义的锚点（null ≠ false）。
assert_body '.data.relevance.relevant' "null" "★ 闸门命中时 relevance=null（未调模型，非 false）"

# ── 长度边界：49/50 字符都在闸门内（chars 含换行则 +1）──
# 实测：printf 49 个 A → chars=50 仍 reject；50 个 A → chars=51 仍 reject。
# 说明闸门判的是「有效内容」而非裸长度，钉「短文本必 reject」即可，不钉精确边界。
for n in 10 30 45; do
  _p="$(printf 'A%.0s' $(seq 1 $n))"
  api_post_json "$(kb_path document-triage)" "$(jq -n --arg t "$_p" '{text:$t}')"
  assert_body '.data.recommendation.mode' "reject" "${n} 字符 → reject（闸门内）"
done

# ── 长英文无关文本：只钉**形状**，不钉 mode（mode 也是非确定的）──
# 实测纠正：离题文本的 recommendation.mode 同样由 LLM 决定，会翻转——
#   同一份 fixture 多轮里出现过 reject，也出现过 extract。
#   因此「离题→必须 reject」不是契约而是模型倾向，钉它会造出随机红的假用例
#   （本用例头部的铁律：confidence/reasons/mode 这类模型产物一律不断言）。
# 真正的契约是：无论模型怎么判，响应骨架必须稳定——5 块齐全、mode 是合法枚举、
# relevance 结构完整。这才能保证前端渲染不崩。
#
# ★ 为什么要用重试版 + 失败即诊断（2026-12-12 实测教训）：
#   这条调用走 LLM，上游偶发瞬时错误。一次抖动会让后续 4 条形状断言全部拿到空值，
#   刷出一屏「期望 [..] 实得 []」的噪音，把真回归淹在里面（当轮就是这样红的）。
#   故：调用失败先重试；重试仍失败则**只报一条**带 HTTP 码与响应体的诊断，
#   跳过后续形状断言——让失败信息一眼可辨「瞬时抖动」还是「契约破坏」。
_i="$(_fix triage-irrelevant.txt)"
_ib="$(jq -n --arg t "$_i" '{text:$t}')"
_modes=""
for _ in 1 2; do
  if ! api_post_json_retry "$(kb_path document-triage)" "$_ib"; then
    ci_bad "离题长文本分诊调用失败（重试后仍非 200，HTTP=$HTTP_CODE）：$(head -c 200 "$HTTP_BODY" 2>/dev/null | tr -d '\n')"
    ci_info "上游瞬时错误还是契约破坏，看上面的响应体；本轮跳过该次形状断言"
    continue
  fi
  assert_body '.data | keys_unsorted|@json' "$KEYS_DT_DATA" "无关长文本仍返回完整 5 块"
  assert_body '.data.recommendation.mode|type' "string" "mode 是字符串"
  # mode 必须落在已知枚举内（extract/review/reject），出现陌生值才是回归
  case "$(jqf '.data.recommendation.mode')" in
    extract|review|reject) ci_ok "mode=[$(jqf '.data.recommendation.mode')] 是合法枚举值" ;;
    *) ci_bad "未知 mode 枚举值 [$(jqf '.data.recommendation.mode')]" ;;
  esac
  # relevance 半边结构必须完整（relevant/confidence/contentTypes 都在，值可为 null）
  assert_body '.data.relevance | keys_unsorted|@json' "$KEYS_DT_RELEVANCE" "relevance 结构完整"
  _modes="${_modes}$(jqf '.data.recommendation.mode') "
done
# 记录两遍的 mode 供人工观察 LLM 抖动（不断言相等——它们本就可能不同）
# 实测同一 fixture 连打 6 次：reject/extract 交替出现，rel 恒 false
ci_info "离题文本两遍 mode 观测：[${_modes% }]（非确定，仅记录不断言）"

# ── 空 body：错误码契约（上游精确理由优先于我方泛化 400）──
# 代理刻意放行空 body，让上游回自己的 ORG_GRAPH_TRIAGE_EMPTY，
# 因为那条消息才是运维能行动的（点名缺 text 字段）。
api_post_json "$(kb_path document-triage)" '{}'
assert_http 400 "空 body → 400"
assert_body '.error.code' "$ERR_CODE_BAD_REQUEST" "空 body code=$ERR_CODE_BAD_REQUEST"
assert_contains "$(jqf '.error.message')" "$ERR_MSG_TRIAGE_EMPTY_CODE" \
  "空 body 透传上游精确错误码 $ERR_MSG_TRIAGE_EMPTY_CODE"
assert_contains "$(jqf '.error.message')" "text" "错误消息点名缺失的 text 字段"

# ── sheets 通道：structure 变非空（验 P0-B 条件渲染可达）──
# 实测 sheets 的契约形状：{name:string, rows:number, headers:string[]}。
# rows 传二维数组或改名 rowCount/headerRow 都会被上游忽略（rows=0/headers=[]），
# 说明我方 TriageSheet 接口的四个字段名与上游逐字对应，不是猜的。
# structure 派生自 sheets 入参、不吃模型，是确定性的；但这次调用带的是长文本，
# 仍会走 relevance 的 LLM 通道，故调用用重试版，断言只钉确定性的 structure。
api_post_json_retry "$(kb_path document-triage)" \
  "$(jq -n --arg t "$_t" '{text:$t, sheets:[{name:"功能清单", rows:3, headers:["模块","功能","说明"]}]}')"
assert_http 200 "带 sheets → 200"
assert_body '.data.structure | type' "array" "★ sheets 通道下 structure 变数组（P0-B 渲染路径可达）"
assert_body '.data.structure | length' 1 "structure 回显 1 个工作表"
assert_body '.data.structure[0].name' "功能清单" "sheet.name 透传"
assert_body '.data.structure[0].rows' 3 "sheet.rows 是数值 3（不是数组）"
assert_body '.data.structure[0].headers | length' 3 "sheet.headers 3 列"
assert_body '.data.structure[0] | keys_unsorted|@json' '["name","headers","rows","match"]' \
  "★ sheet 项键序冻结=[name,headers,rows,match]（与前端 TriageSheet 接口逐字对应）"
# 传了 headers 后上游会算表头与模板的匹配度，match 从 null 变成对象
assert_body '.data.structure[0].match | type' "object" "带 headers 时 match 非 null（上游算了表头匹配度）"
assert_body '.data.structure[0].match.headerCount' 3 "match.headerCount=3"
assert_body '.data.structure[0].match | keys_unsorted|@json' \
  '["score","matchedCount","headerCount","matched"]' "match 键序冻结"
# 反向对照：不给 headers 时 match 为 null（证明 match 由 headers 驱动）
api_post_json_retry "$(kb_path document-triage)" \
  "$(jq -n --arg t "$_t" '{text:$t, sheets:[{name:"S1", rows:3}]}')"
assert_body '.data.structure[0].match' "null" "无 headers 时 match=null（对照组）"
assert_body '.data.structure[0].headers | length' 0 "无 headers 时 headers=[]"

# ── 畸形 sheets：不得 500 ────────────────────────────────
api_post_json "$(kb_path document-triage)" "$(jq -n --arg t "$_t" '{text:$t, sheets:"not-an-array"}')"
assert_ne "$HTTP_CODE" "500" "sheets 传非数组不得 500（实测 HTTP=$HTTP_CODE）"

ro_snapshot_end "c-ro-triage"

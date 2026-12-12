#!/usr/bin/env bash
# ci-keys.sh — 冻结契约的唯一事实源（键序 / 错误码 / 资产期望值）
#
# 这里所有字面量都是 2026-12-12 对运行机 223-graph（kb 4ec2a9eb）实测取得，
# 不是从文档或猜测抄来的。探测脚本见 ci/probes/。
#
# 键序冻结的意义：前端按位置解析这些响应（GraphQualityTab.vue 直接读
# score.dimensions[].skipped，GraphExplorer.vue 读 plan.blocks），
# 上游一旦调整字段顺序或增删键，前端会静默错位而不报错。
# 用例把顺序钉死，改契约必须先改用例——这就是「防倒退」。

# ── quality-scan 响应形状（c09 对应）────────────────────
# .data 顶层：29 键。注意是 29 不是 28（早期笔记记错，以实测为准）。
#
# ★ 已知上游键序抖动（2026-12-12 实测，约 1/50 采样）：
#   `cacheHit` 的**位置**会在两条序列化路径间变化，键集合恒定 29 个：
#     形态 A（常态）：... changes, cacheHit, totalFindings ...                  cacheHit@18
#     形态 B（偶发）：... changes, totalFindings ... ignoreStore, cacheHit, semantic  cacheHit@27
#   成因：gb 侧 quality/scans/latest.json 自身是**另一套持久化键序**
#   （实测为 ... changes, cacheHit, documentDigest, savedAt），故「命中缓存回显」
#   与「新建响应」走不同插入顺序。连续 25 次采样全为形态 A、破坏缓存文件后仍是
#   形态 A，说明抖动不由 cacheHit 真假驱动，而是上游序列化路径的偶发分支。
#   前端按名读 cacheHit（布尔）不按位置，故无功能影响。
#   对策：把 cacheHit 从顺序断言中单独摘出——
#     · KEYS_QS_DATA_NO_CACHEHIT 冻结其余 28 键的**精确顺序**（任何增删改名换序都报警）
#     · 另断言 cacheHit 存在且为布尔、且总键数恒为 29（字段不许丢）
#   这样既不让上游抖动造成随机红，也不放过任何真实契约变更。
KEYS_QS_DATA='["schema","scanId","assetId","scope","generatedAt","sourceDigest","modelSource","modelDerived","pendingDigest","semanticDigest","incremental","layers","summary","findings","metrics","score","ignores","changes","cacheHit","totalFindings","returned","offset","limit","hasMore","nextOffset","filters","rules","ignoreStore","semantic"]'
KEYS_QS_DATA_NO_CACHEHIT='["schema","scanId","assetId","scope","generatedAt","sourceDigest","modelSource","modelDerived","pendingDigest","semanticDigest","incremental","layers","summary","findings","metrics","score","ignores","changes","totalFindings","returned","offset","limit","hasMore","nextOffset","filters","rules","ignoreStore","semantic"]'
KEYS_QS_DATA_N=29
# 上面 29 键排序后的集合，供「骨架不缩水」类断言用（顺序无关）
KEYS_QS_DATA_SORTED='["assetId","cacheHit","changes","filters","findings","generatedAt","hasMore","ignoreStore","ignores","incremental","layers","limit","metrics","modelDerived","modelSource","nextOffset","offset","pendingDigest","returned","rules","scanId","schema","scope","score","semantic","semanticDigest","sourceDigest","summary","totalFindings"]'
KEYS_QS_SCORE='["overall","grade","blocking","rulesVersion","dimensions","metrics","advice","skipped"]'
KEYS_QS_DIM='["key","name","score","weight","issues","skipped"]'
KEYS_QS_RULE='["layer","enabled","engine","subject","blocking","score","id","code","category","severity","title","target","rescan","enhance","description","suggestion"]'
KEYS_QS_METRICS='["nodeCount","edgeCount","components","largestRatio","edgeNodeRatio","orphanRatio"]'
KEYS_QS_SUMMARY='["findingCount","errorCount","warningCount","infoCount","enhancedCount","byLayer","byCategory","byRule","ignoredCount","ignoredByRule","findingIgnoredCount"]'
KEYS_QS_LAYERS='["source","graph"]'
KEYS_QS_SUMMARY_BYLAYER='["source","graph"]'

# 四维加权（实测冻结）：structure35 + recall20 + semantic20 + connectivity25 = 100。
# 权重和被钉住是因为前端评分环按 weight 加权，和不等于 100 时 overall 会算歪。
# connectivity 是**派生维度**——它没有任何对应规则，由 score.metrics 的
# components/orphanRatio/edgeNodeRatio 算出，这正是无模型时它仍能打分的原因。
QS_DIM_WEIGHTS='[{"key":"structure","weight":35},{"key":"recall","weight":20},{"key":"semantic","weight":20},{"key":"connectivity","weight":25}]'

# 确定性规则清单：6 条，源表层 R01-R04 + 图层 G01/G02
QS_RULES_N=6
QS_RULE_IDS='["R01","R02","R03","R04","G01","G02"]'
QS_RULES_VERSION='2026-10-29.1'

# 规则 → 引擎 → 维度 → 阻断性的完整映射（实测冻结）。
# 这张表是「降级形状」的机制解释，不是装饰：
#   · 4 条 source 层规则（R01-R04）全部依赖模型（engine=llm/mixed），维度落在
#     recall 与 semantic 上，且 blocking=false → 无模型时这两个维度只能 skipped，
#     于是 score.skipped 精确等于 ["source"]（整层跳过），且不阻断发布；
#   · 2 条 graph 层规则（G01/G02）是 deterministic，维度落在 structure 上，
#     blocking=true → 无模型时照样能算分，且它们才是真正能阻断发布的。
# 所以「A 级满分」与「两维跳过」不是矛盾，而是同一张表的必然结果：
# 能算的维度（structure/connectivity）都满分，算不了的维度被显式跳过。
QS_RULE_ENGINE_MAP='[{"blocking":false,"dimension":"semantic","engine":"llm","id":"R01","layer":"source"},{"blocking":false,"dimension":"recall","engine":"mixed","id":"R02","layer":"source"},{"blocking":false,"dimension":"semantic","engine":"mixed","id":"R03","layer":"source"},{"blocking":false,"dimension":"recall","engine":"mixed","id":"R04","layer":"source"},{"blocking":true,"dimension":"structure","engine":"deterministic","id":"G01","layer":"graph"},{"blocking":true,"dimension":"structure","engine":"deterministic","id":"G02","layer":"graph"}]'
QS_RULES_DETERMINISTIC_N=2      # G01/G02
QS_RULES_NEED_MODEL_N=4         # R01-R04（llm + mixed）
QS_RULES_BLOCKING_N=2           # 只有图层两条能阻断
KEYS_QS_RULE_SCORE='["dimension","per","cap","graded"]'
KEYS_QS_IGNORE_STORE='["schema","updatedAt","entries","audit"]'
QS_SCHEMA_VERSION=1
QS_SCOPE='draft'

# AI 降级形状：无模型时 recall/semantic 两维 skipped，structure/connectivity 仍打分
QS_DIMS_SKIPPED='[{"key":"structure","skipped":false},{"key":"recall","skipped":true},{"key":"semantic","skipped":true},{"key":"connectivity","skipped":false}]'
QS_MODEL_SOURCE_DERIVED='derived'
QS_SCORE_SKIPPED='["source"]'

# ── release-gate（c04 对应）─────────────────────────────
KEYS_RG_DATA='["passed","checkedAt","blockers","warnings","quality"]'
KEYS_RG_QUALITY='["scanId","generatedAt","errorCount","warningCount","infoCount","topErrors","modelSource","score"]'

# ── document-triage 5 块（c07 对应）─────────────────────
KEYS_DT_DATA='["profile","structure","relevance","plan","recommendation"]'
KEYS_DT_PROFILE='["chars","lines","emptyLineRatio","garbledRatio","tableLikeRatio","sample"]'
KEYS_DT_PLAN='["blocks","estSeconds","llmCalls"]'
KEYS_DT_RECOMMENDATION='["mode","reasons"]'
KEYS_DT_RELEVANCE='["relevant","confidence","reasons","contentTypes"]'

# ── 部署只读面（c12 对应）───────────────────────────────
KEYS_DS_DATA='["counts","deployed","deployed_at","embedding_model","mode","state","target"]'
KEYS_DS_COUNTS='["edges","nodes","scene_texts","scenes"]'
KEYS_DP_DATA='["asset","version","activeVersion","targets","note"]'
KEYS_DP_TARGETS='["remote","hg-remote"]'
# 两个部署目标的形状**不对称**（实测）：remote 是 WeKnora 主部署目标，带清单与内容；
# hg-remote 是 HugeGraph 侧，只给基线提示与 diff。不要假设两者同构。
KEYS_DP_REMOTE='["baseline","deployedAt","lastMode","diff","hints","manifest","content"]'
KEYS_DP_HG_REMOTE='["baseline","hint","diff"]'
KEYS_DP_DIFF='["nodes","edges","vectors"]'
# ★ hg-remote（HugeGraph 侧）读不到基线时的降级形状（实测）：
#   diff=null、baseline=null，只给 hint 解释「服务器上读不到该 graph_id 的数据
#   （库为空或连接失败）；增量没有对比起点，只能走全量」。
#   这与 remote 侧形成对照：remote 有基线 → diff 是对象；hg-remote 无基线 → diff=null。
#   钉住它是为了防「无基线时前端拿到 null 去 .nodes 就崩」这类回归。
KEYS_DP_HG_REMOTE_NO_BASELINE_HINT='增量没有对比起点'
KEYS_DP_DIFF_NODES='["total","added","changed","removed","unchanged","idDrifted","changeRate","idDriftRate"]'
KEYS_VERSION_ITEM='["created_at","edge_count","node_count","remark","status","version"]'

# 223-graph 部署态实测值（deploy-state）
EXPECT_EMBEDDING_MODEL=${EXPECT_EMBEDDING_MODEL:-'BAAI/bge-small-zh-v1.5'}
EXPECT_DEPLOY_MODE=${EXPECT_DEPLOY_MODE:-full}
EXPECT_DEPLOY_STATE=${EXPECT_DEPLOY_STATE:-deployed}
EXPECT_DEPLOY_TARGET=${EXPECT_DEPLOY_TARGET:-remote}
EXPECT_ACTIVE_VERSION=${EXPECT_ACTIVE_VERSION:-org-graph-v1}

# ── 内容浏览（c06 对应）─────────────────────────────────
KEYS_CT_DATA='["assetId","version","total","matched","typeCounts","nodes","offset","limit"]'
KEYS_CT_NODE='["id","type","properties"]'
KEYS_GRAPH_DATA='["edges","meta","nodes"]'
KEYS_GRAPH_META='["asset","generated_at","kb_id","loaded_from","status","template_id","version"]'
KEYS_GRAPH_NODE='["description","id","name","props","type"]'
KEYS_GRAPH_EDGE='["id","props","source","target","type"]'
KEYS_NODE_DETAIL='["assetId","version","node","degree","edges","neighbors"]'
KEYS_IGNORES_DATA='["assetId","store","active","activeRuleIds","activeFindingIds"]'
# quality-scan 的 .data.ignores 是**对象**不是数组（实测），含 6 个键。
# 易错点：名字是复数 ignores，直觉会以为是数组，实为「本轮扫描生效的豁免聚合」。
KEYS_QS_IGNORES='["ruleIds","findingIds","ignoredCount","ignoredByRule","findingIgnoredCount","staleFindingIds"]'

# ── validate / draft-history（c04 校验半边 + c06）────────
KEYS_VAL_DATA='["valid","validation"]'
KEYS_VAL_VALIDATION='["asset","template"]'
KEYS_VAL_LAYER='["valid","errors","warnings"]'
KEYS_VAL_ISSUE='["code","message","path"]'
KEYS_DRAFT_HISTORY='["asset","items"]'
# 223-graph 实测：111 条模板 warning，全是同一个 code（可选主标签为空，提示不阻断）
EXPECT_VAL_WARNING_CODE=${EXPECT_VAL_WARNING_CODE:-OPTIONAL_PRIMARY_LABEL_EMPTY}

# ── audit-stream SSE（c11 对应，可选跑：单次 30-50s 真实 LLM）──
# 帧前缀是 "data: "（**带空格**），与 app 自身 SSE 的 "data:{"（无空格）口径不同，
# 不要套用同一条断言。
SSE_FRAME_PREFIX='data: '
# ★ 帧序（实测纠正）：progress → findings → merged → [warning] → done
#   warning 是**条件帧**：AI 语义输出解析失败时才出现，
#   形如 {"type":"warning","message":"AI 语义输出解析失败，本次结果不含语义发现"}，
#   同时 done.summary.semantic 降为 0。
#   这正是 c11 要的「降级必须可见」——上游不静默吞掉模型故障，而是显式发一帧警告。
#   故不能把帧序钉成固定四帧，而是钉「必需帧按序出现 + warning 只允许出现在 merged 之后」。
SSE_REQUIRED_FRAMES='progress findings merged done'
SSE_FRAME_FINDINGS_KEYS='["type","deterministic","semantic","batch"]'
SSE_FRAME_MERGED_KEYS='["type","deterministic","semantic"]'
SSE_FRAME_DONE_KEYS='["type","summary"]'
SSE_DONE_SUMMARY_KEYS='["nodes","edges","deterministic","semantic","batches","coverage"]'
SSE_FINDING_KEYS='["severity","category","node_ids","edge_ids","issue","suggestion"]'
SSE_WARNING_MSG_KEYWORD='语义'
# deterministic 半边稳定为 3 条；semantic 半边**非确定**（实测 0/5/9 漂移），只断言类型不断言值
EXPECT_AUDIT_DETERMINISTIC=${EXPECT_AUDIT_DETERMINISTIC:-3}
# 与 github graph-builder 的 graph-audit.js 逐字一致的三个 category（同血统铁证）
AUDIT_CATEGORY_SHARED='near_duplicate_description insufficient_utterances utterance_dimension_gap'

# ── 错误壳契约（c15 对应）───────────────────────────────
# 两种形状，不可混用：
#   A 结构化壳 {error:{code,details,message}, success:false} —— 业务层错误
#   B 裸字符串壳 {error:"..."}                              —— 鉴权中间件错误
KEYS_ERR_STRUCT='["error","success"]'
KEYS_ERR_BARE='["error"]'
ERR_CODE_BAD_REQUEST=1000
ERR_CODE_NOT_EXPOSED=1002
ERR_CODE_KB_NOT_FOUND=1003
ERR_MSG_NOT_EXPOSED='this graph-builder endpoint is not exposed through WeKnora'
ERR_MSG_KB_NOT_FOUND='knowledge base not found'
ERR_MSG_TRIAGE_EMPTY_CODE='ORG_GRAPH_TRIAGE_EMPTY'

# ── 223-graph 资产期望值（换 KB 必须同步改，用 env 覆盖）───
EXPECT_NODES=${EXPECT_NODES:-94}          # 画布节点数 = 内容浏览 total
EXPECT_CANVAS_EDGES=${EXPECT_CANVAS_EDGES:-111}  # 画布边数（含 related_to 等不落库类型）
EXPECT_DEPLOY_NODES=${EXPECT_DEPLOY_NODES:-94}
EXPECT_DEPLOY_EDGES=${EXPECT_DEPLOY_EDGES:-100}  # 部署边白名单 5 类，故 < 画布边
EXPECT_SCENE_TEXTS=${EXPECT_SCENE_TEXTS:-154}
EXPECT_SCENES=${EXPECT_SCENES:-77}
EXPECT_NEO_NODES=${EXPECT_NEO_NODES:-333}  # Neo4j 全库顶点数（跨 KB）

# 只读不变量：quality-scan 唯一允许触碰的文件（扫描结果缓存）。
# 守卫会断言「本轮被改动的文件 ⊆ 白名单」，一旦质检开始写图资产立刻失败。
RO_ALLOWED_WRITES='quality/scans/latest.json'

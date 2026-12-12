#!/usr/bin/env bash
# c-ro-deploy.sh — 部署只读面（对应 Fkt c12）
#
# 覆盖：deploy-state（部署态权威计数）、deploy-preview（增量预演，不碰部署目标）、
#       versions（版本清单）。
# 铁律实证：deploy-preview 是 POST 但**不写任何东西**（probe_attr 归因 UNCHANGED），
#           它与真部署的唯一区别就是「只算 diff 不落库」。用例结束用只读守卫证明
#           gb volume / WeKnora DB / Neo4j 三面逐字节未变。
#
# 注意区分两个计数口径（记忆铁律：发布边数 > 部署边数不是丢边）：
#   画布态 graph.edges = 111（含 related_to 等设计上不落库的类型）
#   部署态 deploy-state.counts.edges = 100（Neo4j 部署边白名单 5 类）

ci_step "c-ro-deploy 部署只读面"
ro_snapshot_begin

# ── deploy-state：部署态权威计数 ─────────────────────────
api_get "$(kb_path deploy-state)"
assert_http 200 "deploy-state → 200"
assert_body '.data | keys_unsorted|@json' "$KEYS_DS_DATA" "deploy-state 键序冻结"
assert_body '.data.counts | keys_unsorted|@json' "$KEYS_DS_COUNTS" "counts 键序冻结"
assert_body '.data.deployed' "true" "223-graph 已部署（deployed=true）"
assert_body '.data.counts.nodes' "$EXPECT_DEPLOY_NODES" "部署顶点数=$EXPECT_DEPLOY_NODES"
assert_body '.data.counts.edges' "$EXPECT_DEPLOY_EDGES" "部署边数=$EXPECT_DEPLOY_EDGES（白名单 5 类）"
assert_body '.data.counts.scene_texts' "$EXPECT_SCENE_TEXTS" "场景文本数=$EXPECT_SCENE_TEXTS"
assert_body '.data.counts.scenes' "$EXPECT_SCENES" "场景数=$EXPECT_SCENES"
# 部署边必须少于画布边，否则说明白名单失效或画布塌了
_cedge="$(jqf '.data.counts.edges')"
assert_ge "$EXPECT_CANVAS_EDGES" "$_cedge" "画布边($EXPECT_CANVAS_EDGES) ≥ 部署边($_cedge)：白名单口径自洽"
assert_ne "$(jqf '.data.deployed_at')" "null" "deployed_at 非空（有真实部署时刻）"
assert_body '.data.state' "$EXPECT_DEPLOY_STATE" "state=$EXPECT_DEPLOY_STATE"
assert_body '.data.mode' "$EXPECT_DEPLOY_MODE" "mode=$EXPECT_DEPLOY_MODE（上次部署模式）"
assert_body '.data.target' "$EXPECT_DEPLOY_TARGET" "target=$EXPECT_DEPLOY_TARGET"
# 嵌入模型是 intent-engine local-embed 调本地 bge 的那只，写死则漂移可被发现
assert_body '.data.embedding_model' "$EXPECT_EMBEDDING_MODEL" "embedding_model=$EXPECT_EMBEDDING_MODEL"

# ── deploy-preview：增量预演（POST 但零写入）─────────────
api_post_json "$(kb_path deploy-preview)" '{}'
assert_http 200 "deploy-preview → 200"
assert_body '.data | keys_unsorted|@json' "$KEYS_DP_DATA" "deploy-preview 键序冻结"
assert_body '.data.targets | keys_unsorted|@json' "$KEYS_DP_TARGETS" "部署目标清单=[remote,hg-remote]"
assert_ne "$(jqf '.data.targets.remote')" "null" "remote 目标有 diff 详情"
assert_ne "$(jqf '.data.targets["hg-remote"]')" "null" "hg-remote 目标有 diff 详情"
# 两个目标形状**不对称**，各自冻结（remote 带清单/内容，hg-remote 只给基线提示）
assert_body '.data.targets.remote | keys_unsorted|@json' "$KEYS_DP_REMOTE" "remote 目标键序冻结"
assert_body '.data.targets["hg-remote"] | keys_unsorted|@json' "$KEYS_DP_HG_REMOTE" "hg-remote 目标键序冻结"
# diff 的三件套必须在（nodes/edges/vectors），前端按此渲染预演
assert_body '.data.targets.remote.diff | keys_unsorted|@json' "$KEYS_DP_DIFF" "remote.diff 含 nodes/edges/vectors 三类"
assert_body '.data.targets.remote.diff.nodes | keys_unsorted|@json' "$KEYS_DP_DIFF_NODES" "diff.nodes 键序冻结（含 idDrifted/changeRate）"
# ★ hg-remote 侧的降级契约写成**状态无关的不变量**，而不是钉死当前值。
#   现状（实测）：HugeGraph 读不到该 graph_id 的基线，故 diff=null、baseline=null，
#   只给 hint 说明「增量没有对比起点，只能走全量」。
#   但若哪天 hg-remote 真部署了数据，diff 就该变成三键对象——两种状态都合法。
#   真正不可接受的是「diff=null 且 hint 也空」：那会让前端静默显示"无差异"，
#   而实际是"读不到基线"。这才是本条要防的回归（Fkt c12 的"失败形状必须可解释"）。
_hgdiff_type="$(jqf '.data.targets["hg-remote"].diff | type')"
if [ "$_hgdiff_type" = "null" ]; then
  ci_ok "hg-remote.diff=null（无基线，走全量）"
  assert_ne "$(jqf '.data.targets["hg-remote"].hint')" "" \
    "★ hg-remote.diff=null 时 hint 必须非空（降级可解释，不得静默显示无差异）"
  assert_contains "$(jqf '.data.targets["hg-remote"].hint')" "$KEYS_DP_HG_REMOTE_NO_BASELINE_HINT" \
    "hint 点名降级原因（增量无对比起点）"
  assert_body '.data.targets["hg-remote"].baseline' "null" "无基线时 baseline 也为 null（两者一致）"
else
  assert_body '.data.targets["hg-remote"].diff | keys_unsorted|@json' "$KEYS_DP_DIFF" \
    "hg-remote 有基线时 diff 同样含 nodes/edges/vectors 三类"
  assert_ne "$(jqf '.data.targets["hg-remote"].baseline')" "null" "有 diff 时 baseline 非空（自洽）"
fi
# remote 侧必须有基线（它是 WeKnora 主部署目标，2026-12-11 已全量部署过）
assert_ne "$(jqf '.data.targets.remote.baseline')" "null" "remote.baseline 非空（有部署基线可对比）"
assert_ne "$(jqf '.data.targets.remote.deployedAt')" "" "remote.deployedAt 非空（有上次部署时刻）"
assert_body '.data.targets.remote.lastMode' "$EXPECT_DEPLOY_MODE" "remote.lastMode=$EXPECT_DEPLOY_MODE（与 deploy-state.mode 一致）"
assert_ne "$(jqf '.data.activeVersion')" "" "activeVersion 非空（预演针对当前活跃版本）"
assert_body '.data.activeVersion' "$EXPECT_ACTIVE_VERSION" "activeVersion=$EXPECT_ACTIVE_VERSION"
# 版本名必须符合 org-graph-v\d+ 正则（记忆铁律）
case "$(jqf '.data.version')" in
  org-graph-v[0-9]*) ci_ok "version 名符合 ^org-graph-v\\d+\$ 约定" ;;
  *) ci_bad "version 名 [$(jqf '.data.version')] 不符合 org-graph-v\\d+ 约定" ;;
esac
# asset 键必须是 kb-<uuid>，代理强制用自己的资产键、忽略调用方传入
assert_body '.data.asset' "kb-${KB_ID}" "asset 被强制为 kb-\$KB_ID（调用方无法越权指定）"

# ── versions：版本清单 ───────────────────────────────────
api_get "$(kb_path versions)"
assert_http 200 "versions → 200"
assert_body '.data | type' "array" "versions 返回数组"
assert_ge "$(jqf '.data | length')" 1 "至少 1 个版本"
assert_body '.data[0] | keys_unsorted|@json' "$KEYS_VERSION_ITEM" "版本项键序冻结"
assert_ne "$(jqf '.data[0].version')" "" "版本号非空"
assert_ne "$(jqf '.data[0].status')" "" "版本状态非空"

ro_snapshot_end "c-ro-deploy"

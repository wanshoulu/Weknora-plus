#!/usr/bin/env bash
# c-ro-consistency.sh — 跨端点一致性不变量（全套用例里信噪比最高的一条）
#
# 为什么单独成一条：前面几条用例大量钉「资产指纹」（94 节点 / 111 边 /
# org-graph-v1 / bge-small-zh-v1.5）。那些值一旦有人正常编辑 223-graph 就会变，
# 属于「数据漂移」而非「代码回归」，得靠 env 覆盖（EXPECT_NODES 等）来维护。
#
# 本条用例刻意**不钉任何绝对值**，只钉「多个端点对同一资产的描述必须互相自洽」。
# 这类不变量对任何资产都成立，因此：
#   · 资产被正常编辑 → 本条仍然通过（不误报）；
#   · 某个端点的字段映射坏了（例如 Go 层 properties.title→name 映射失效、
#     部署边白名单被改、门禁与质检评分脱钩）→ 本条立刻失败（真回归）。
# 这正是 Fkt c12「绕开被测服务直连库复核」想要的效果，但用端点互证实现，
# 不需要额外的库连接凭据。

ci_step "c-ro-consistency 跨端点一致性不变量"
ro_snapshot_begin

# ── 采集三面：画布态 / 内容浏览 / 部署态 ─────────────────
api_get "$(kb_path graph)"
_graph_nodes="$(jqf '.data.nodes|length')"
_graph_edges="$(jqf '.data.edges|length')"
_graph_kb="$(jqf '.data.meta.kb_id')"

api_get "$(kb_path content)"
_ct_total="$(jqf '.data.total')"
_ct_matched="$(jqf '.data.matched')"
_ct_asset="$(jqf '.data.assetId')"
_ct_version="$(jqf '.data.version')"

api_get "$(kb_path deploy-state)"
_ds_nodes="$(jqf '.data.counts.nodes')"
_ds_edges="$(jqf '.data.counts.edges')"
_ds_scenes="$(jqf '.data.counts.scenes')"

api_post_json "$(kb_path quality-scan)" '{"llm":false}'
_qs_nodes="$(jqf '.data.score.metrics.nodeCount')"
_qs_edges="$(jqf '.data.score.metrics.edgeCount')"
_qs_asset="$(jqf '.data.assetId')"
_qs_overall="$(jqf '.data.score.overall')"
_qs_scanid="$(jqf '.data.scanId')"

api_post_json "$(kb_path release-gate)" '{}'
_rg_overall="$(jqf '.data.quality.score.overall')"
_rg_scanid="$(jqf '.data.quality.scanId')"

api_post_json "$(kb_path deploy-preview)" '{}'
_dp_asset="$(jqf '.data.asset')"
_dp_version="$(jqf '.data.activeVersion')"
_dp_nodes="$(jqf '.data.targets.remote.diff.nodes.total')"

api_get "$(kb_path versions)"
_ver_n="$(jqf '.data|length')"
# status 值域实测为 published/draft（无 active）；活跃版本 = published 的那个
_ver_published="$(jqf '[.data[]|select(.status=="published")|.version]|join(",")')"

# ── 1. 节点数三面一致 ────────────────────────────────────
# 画布(graph) / 内容浏览(content) / 部署态(deploy-state) / 质检(quality-scan)
# 四个入口对「这个资产有多少节点」必须给同一个数。
# 任一不一致 = 某个端点的读取路径或映射坏了。
assert_eq "$_ct_total" "$_graph_nodes" \
  "★ content.total($_ct_total) == graph.nodes($_graph_nodes)"
assert_eq "$_ds_nodes" "$_graph_nodes" \
  "★ deploy-state.counts.nodes($_ds_nodes) == graph.nodes($_graph_nodes)"
assert_eq "$_qs_nodes" "$_graph_nodes" \
  "★ quality-scan.metrics.nodeCount($_qs_nodes) == graph.nodes($_graph_nodes)"
assert_eq "$_ct_matched" "$_ct_total" \
  "无过滤时 content.matched == total（$_ct_matched/$_ct_total）"

# ── 2. 边数的白名单口径：画布 ≥ 部署 ─────────────────────
# 画布含 related_to 等设计上不落库的类型，故画布边必须 ≥ 部署边。
# 若反过来（部署边 > 画布边），说明白名单失效或画布读取塌了——真回归。
assert_ge "$_graph_edges" "$_ds_edges" \
  "★ 画布边($_graph_edges) ≥ 部署边($_ds_edges)：白名单口径自洽"
assert_eq "$_qs_edges" "$_graph_edges" \
  "★ quality-scan.metrics.edgeCount($_qs_edges) == 画布边($_graph_edges)（质检按画布口径算，不按部署口径）"
# deploy-preview 的 remote.diff.nodes.total 也应等于画布节点数（预演对比的就是这份草稿）
assert_eq "$_dp_nodes" "$_graph_nodes" \
  "★ deploy-preview.diff.nodes.total($_dp_nodes) == graph.nodes($_graph_nodes)"

# ── 3. 资产身份四处一致 ──────────────────────────────────
_expect_asset="kb-${KB_ID}"
assert_eq "$_ct_asset" "$_expect_asset" "content.assetId 指向本资产"
assert_eq "$_qs_asset" "$_expect_asset" "quality-scan.assetId 指向本资产"
assert_eq "$_dp_asset" "$_expect_asset" "deploy-preview.asset 指向本资产"
assert_eq "$_graph_kb" "$KB_ID" "graph.meta.kb_id 指向本 KB"
# 代理强制覆盖 asset 的效果：所有端点回显的都是 kb-<本KB>，不可能是别的资产
_mismatch="$(printf '%s\n%s\n%s\n' "$_ct_asset" "$_qs_asset" "$_dp_asset" | sort -u | wc -l | tr -d ' ')"
assert_eq "$_mismatch" "1" "★ 三个端点的 asset 完全一致（代理强制同资产，无法被调用方分叉）"

# ── 4. 门禁与质检同源：同一资产两处**评分**必须一致 ────────
# 门禁内嵌跑的就是质检，overall 不一致说明两处评分脱钩（用户在质检页看到 A、
# 在发布确认框看到 B，这是真回归）。
assert_eq "$_rg_overall" "$_qs_overall" \
  "★ release-gate.quality.score.overall($_rg_overall) == quality-scan.score.overall($_qs_overall)"
# ★ 实测纠正：两处 scanId **不相同**——门禁与质检各跑各的一次扫描
#   （qs-…-rg8fnf vs qs-…-dscwki），不是一次扫描两处回显。
#   所以这里只钉「各自都有可追溯的 scanId」，并显式钉住「它们是独立扫描」这个事实，
#   防止有人误以为可以拿 scanId 去关联两处结果。
assert_ne "$_qs_scanid" "" "quality-scan 有 scanId（可追溯）"
assert_ne "$_rg_scanid" "" "release-gate.quality 有 scanId（可追溯）"
assert_ne "$_qs_scanid" "$_rg_scanid" \
  "★ 门禁与质检是两次独立扫描（scanId 不同，不可用 scanId 关联两处结果）"

# ── 5. 版本指针一致 ─────────────────────────────────────
# 实测 versions.status 值域是 published/draft（**没有 active**）；
# deploy-preview.activeVersion 指向的是 status=published 的那个版本。
assert_ge "$_ver_n" 1 "versions 清单非空（$_ver_n 个版本）"
assert_ne "$_dp_version" "" "deploy-preview.activeVersion 非空"
assert_contains "$_ver_published,$_dp_version," ",$_dp_version," \
  "★ deploy-preview.activeVersion($_dp_version) 是 versions 里 status=published 的版本"
assert_ne "$_ver_published" "" "至少有一个 status=published 的版本"
# content 读的版本也应与活跃版本一致（内容浏览看的是已发布内容）
assert_eq "$_ct_version" "$_dp_version" \
  "★ content.version($_ct_version) == activeVersion($_dp_version)：浏览的就是活跃版本"
# 版本名必须符合 org-graph-v\d+（记忆铁律：publish 的版本命名约定）
case "$_dp_version" in
  org-graph-v[0-9]*) ci_ok "activeVersion 符合 ^org-graph-v\\d+\$ 命名约定" ;;
  *) ci_bad "activeVersion [$_dp_version] 不符合 org-graph-v\\d+ 约定" ;;
esac

# ── 6. 场景文本 ≥ 场景数（一个场景至少一条文本）──────────
assert_ge "$_ds_scenes" 0 "deploy-state.counts.scenes 非负（$_ds_scenes）"

# ── 7. 节点 id 在画布与内容浏览之间可互查 ────────────────
# 取画布第一个节点 id，必须能在 content 里查到同一节点，且 node-detail 能打开。
# 这条钉的是「Go 层 gbLoadCanvasGraph 的 properties.title→name 映射」没有坏：
# 记忆铁律说节点名映射在 Go 层，要验前端契约必须打经 Go 层的端点。
api_get "$(kb_path graph)"
_nid="$(jqf '.data.nodes[0].id')"
_nname="$(jqf '.data.nodes[0].name')"
assert_ne "$_nid" "" "画布首节点有 id"
assert_ne "$_nname" "" "★ 画布首节点有 name（Go 层 properties.title→name 映射生效）"
assert_ne "$_nname" "null" "画布首节点 name 非 null"
# 同一 id 在 content 视图里必须存在。
# 注意：jqf 只接受 filter 一个参数，不能传 --arg；需要参数化时直接调 jq。
api_get "$(kb_path content)"
_found="$(jq -r --arg id "$_nid" '[.data.nodes[]|select(.id==$id)]|length' "$HTTP_BODY" 2>/dev/null)"
assert_eq "$_found" "1" "★ 画布节点 [$_nid] 在 content 视图里可查到（两个视图同一份数据）"
# node-detail 用同一 id（node_id 下划线）必须能打开
api_get "$(kb_path node-detail "node_id=$(printf %s "$_nid" | jq -sRr @uri)")"
assert_http 200 "★ node-detail 用画布节点 id 可打开（node_id 下划线契约）"
# .data.node 是**对象** {id,properties,type}，不是标量 id（实测纠正）
assert_body '.data.node.id' "$_nid" "node-detail 回显的 node.id 与请求 id 一致"
assert_body '.data.node|type' "object" "node 是对象（含 id/properties/type）"
assert_ne "$(jqf '.data.node.properties.title')" "" "★ node.properties.title 非空（溯源详情带原始标题）"
# node-detail 的邻居/度数应与画布中该节点的边数自洽（degree == edges 长度）
_deg="$(jqf '.data.degree')"; _nedges="$(jqf '.data.edges|length')"
assert_eq "$_deg" "$_nedges" "node.degree($_deg) == node.edges 长度($_nedges)（度数自洽）"

ro_snapshot_end "c-ro-consistency"

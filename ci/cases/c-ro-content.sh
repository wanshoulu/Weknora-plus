#!/usr/bin/env bash
# c-ro-content.sh — 内容浏览 / 实体详情 / 画布图（对应 Fkt c06）
#
# 覆盖：content（分页/搜索/类型过滤）、node-detail（实体溯源详情）、graph（画布态）。
# 全部 GET，只读。
#
# ★ node-detail 的参数名是 node_id（下划线），不是 nodeId。
#   实测：传 nodeId=余额查询 → 400（代理读 c.Query("node_id") 得空串，
#   gbValidateEntityID 回 "missing node_id"）。传 node_id=余额查询 → 200。
#   这不是 bug 是契约，钉住防止前端哪天改成驼峰就全线 400。
# ★ node-detail 的 id 校验拒 '/' '\' '%' '..'（防路径穿越伪造上游请求），
#   但接受中文人类标签（gbValidateEntityID 注释明说：实体 id 是"储蓄账户账户余额查询"
#   这类标签，不是 hex/uuid，用 gbTaskIDPattern 校验会让 94 个节点全 400）。

ci_step "c-ro-content 内容浏览与实体详情"
ro_snapshot_begin

# ── content 全量（不带 q）────────────────────────────────
api_get "$(kb_path content)"
assert_http 200 "content 全量 → 200"
assert_body '.data | keys_unsorted|@json' "$KEYS_CT_DATA" "content 键序冻结"
assert_body '.data.nodes[0] | keys_unsorted|@json' "$KEYS_CT_NODE" "content.nodes[] 项键序冻结"
assert_body '.data.total' "$EXPECT_NODES" "content.total=$EXPECT_NODES（资产节点总数）"
assert_body '.data.matched' "$EXPECT_NODES" "无 q 时 matched=total（全量命中）"
assert_body '.data.assetId' "kb-${KB_ID}" "content 绑定到本资产"
assert_body '.data.typeCounts | type' "object" "typeCounts 是对象（按类型计数）"
# 四个节点类型必须在（ROOT/CATEGORY/LEAF/DOMAIN 是金融图谱的层级骨架）
for _t in ROOT CATEGORY LEAF DOMAIN; do
  assert_ne "$(jqf ".data.typeCounts.$_t // \"__MISSING__\"")" "__MISSING__" "typeCounts 含 $_t"
done
assert_body '.data.offset' 0 "默认 offset=0"
assert_ge "$(jqf '.data.limit')" 1 "默认 limit ≥ 1"

# ── content 带 q（搜索）：matched ≤ total ────────────────
api_get "$(kb_path content 'q=%E4%BD%99%E9%A2%9D')"   # q=余额
assert_http 200 "content?q=余额 → 200"
_m="$(jqf '.data.matched')"; _tot="$(jqf '.data.total')"
assert_ge "$_tot" "$_m" "搜索命中($_m) ≤ 总数($_tot)"
assert_ge "$_m" 1 "关键词「余额」至少命中 1 个节点（金融图谱核心词）"

# ── content 搜索一个不存在的词：matched=0 但不报错 ───────
api_get "$(kb_path content 'q=zzz_nonexistent_xyz_9999')"
assert_http 200 "搜不存在的词 → 200（空结果不是错误）"
assert_body '.data.matched' 0 "不存在的词 matched=0"
assert_body '.data.nodes | length' 0 "不存在的词返回空 nodes 数组"

# ── 分页：limit 生效，返回不超过 limit 条 ────────────────
api_get "$(kb_path content 'limit=5')"
assert_http 200 "content?limit=5 → 200"
assert_body '.data.limit' 5 "limit=5 回显"
assert_ge 5 "$(jqf '.data.nodes|length')" "返回节点数 ≤ limit"
assert_body '.data.total' "$EXPECT_NODES" "分页不改变 total（total 是过滤后全集大小）"

# ── graph 画布态 ─────────────────────────────────────────
api_get "$(kb_path graph)"
assert_http 200 "graph 画布 → 200"
assert_body '.data | keys_unsorted|@json' "$KEYS_GRAPH_DATA" "graph 键序冻结（edges/meta/nodes）"
assert_body '.data.meta | keys_unsorted|@json' "$KEYS_GRAPH_META" "graph.meta 键序冻结"
assert_body '.data.nodes[0] | keys_unsorted|@json' "$KEYS_GRAPH_NODE" "graph.nodes[] 项键序冻结"
assert_body '.data.edges[0] | keys_unsorted|@json' "$KEYS_GRAPH_EDGE" "graph.edges[] 项键序冻结"
assert_body '.data.nodes | length' "$EXPECT_NODES" "画布节点数=$EXPECT_NODES"
assert_body '.data.edges | length' "$EXPECT_CANVAS_EDGES" "画布边数=$EXPECT_CANVAS_EDGES（含不落库类型，故 > 部署边）"
assert_body '.data.meta.kb_id' "$KB_ID" "meta.kb_id 回指本 KB"
assert_body '.data.meta.asset' "kb-${KB_ID}" "meta.asset=kb-\$KB_ID"
# 节点名映射在 Go gbLoadCanvasGraph（properties.title→name），必须有 name 字段
assert_ne "$(jqf '.data.nodes[0].name')" "" "画布节点有 name（Go 层 properties.title→name 映射生效）"
assert_ne "$(jqf '.data.nodes[0].id')" "" "画布节点有 id"

# ── node-detail：正确参数名 node_id ─────────────────────
_nid="$(curl -sS -m 20 "${APP_URL}$(kb_path graph)" -H "Authorization: Bearer ${AT}" -H "X-Tenant-ID: ${TENANT_ID}" | jq -r '.data.nodes[0].id')"
assert_ne "$_nid" "" "取到一个真实节点 id（$_nid）"
assert_ne "$_nid" "null" "节点 id 非 null"
api_get "$(kb_path node-detail "node_id=$(printf %s "$_nid" | jq -sRr @uri)")"
assert_http 200 "node-detail?node_id=<真实id> → 200"
assert_body '.data | keys_unsorted|@json' "$KEYS_NODE_DETAIL" "★ node-detail 键序冻结=[assetId,version,node,degree,edges,neighbors]"
assert_body '.data.assetId' "kb-${KB_ID}" "node-detail 绑定本资产"
assert_body '.data.degree|type' "number" "degree 是数值（节点度数）"
assert_body '.data.edges|type' "array" "edges 是数组"
assert_body '.data.neighbors|type' "array" "neighbors 是数组"

# ── node-detail 参数名契约：nodeId（驼峰）必须 400 ───────
# 这条钉的是「前端别改错参数名」。实测驼峰版恒 400。
api_get "$(kb_path node-detail "nodeId=$(printf %s "$_nid" | jq -sRr @uri)")"
assert_http 400 "★ node-detail?nodeId=（驼峰）→ 400：参数名必须是 node_id"

# ── node-detail 缺参 → 400 ──────────────────────────────
api_get "$(kb_path node-detail)"
assert_http 400 "node-detail 缺 node_id → 400"

# ── node-detail 非法字符 → 400（防路径穿越）──────────────
api_get "$(kb_path node-detail "node_id=$(printf %s '../../etc/passwd' | jq -sRr @uri)")"
assert_http 400 "node_id 含 '..' → 400（拒绝路径穿越）"
api_get "$(kb_path node-detail "node_id=$(printf %s 'a/b' | jq -sRr @uri)")"
assert_http 400 "node_id 含 '/' → 400（上游无法寻址编码分隔符）"

# ── node-detail 合法但不存在的 id → 由上游决定，不得 500 ─
api_get "$(kb_path node-detail "node_id=__definitely_not_a_real_node__")"
assert_ne "$HTTP_CODE" "500" "不存在的 node_id 不得 500（实测 HTTP=$HTTP_CODE）"

ro_snapshot_end "c-ro-content"

#!/usr/bin/env bash
# c-ro-auth.sh — 鉴权与横切错误契约（对应 Fkt c15）
#
# 断言的是「错误壳形状与状态码口径」稳定可预期，不是业务对不对。
# 全程零写入（只发 GET / 畸形 POST，均被上游拒绝，不落任何资产）。
# 依赖 run-ci.sh 已 source lib 并导出 AT/APP_URL/KB_ID/TENANT_ID。

ci_step "c-ro-auth 鉴权与错误契约"
ro_snapshot_begin

# ── 401：无 token ────────────────────────────────────────
api_anon_get "$(kb_path deploy-state)"
assert_http 401 "无 token 访问 deploy-state → 401"
# 裸字符串壳：{error:"Unauthorized: ..."}
assert_body 'keys_unsorted|@json' "$KEYS_ERR_BARE" "401 用裸字符串错误壳"
assert_contains "$(jqf '.error')" "Unauthorized" "401 消息含 Unauthorized"

# ── 401：坏 token ────────────────────────────────────────
_good_at="$AT"
AT="this-is-not-a-valid-token"
api_get "$(kb_path deploy-state)"
assert_http 401 "坏 token → 401"
AT="$_good_at"

# ── 403：越租户（token 有效但 X-Tenant-ID 不对）──────────
_tid_save="$TENANT_ID"
TENANT_ID="99999"
api_get "$(kb_path graph)"
assert_http 403 "跨租户访问 → 403"
assert_contains "$(jqf '.error')" "Forbidden" "403 消息含 Forbidden"
TENANT_ID="$_tid_save"

# ── 404：不存在的 KB（结构化壳 code=1003）────────────────
api_get "/graph-builder/kbs/00000000-0000-0000-0000-000000000000/graph"
assert_http 404 "不存在 KB → 404"
assert_body 'keys_unsorted|@json' "$KEYS_ERR_STRUCT" "404 用结构化错误壳"
assert_body '.error.code' "$ERR_CODE_KB_NOT_FOUND" "404 code=$ERR_CODE_KB_NOT_FOUND"
assert_body '.error.message' "$ERR_MSG_KB_NOT_FOUND" "404 message=$ERR_MSG_KB_NOT_FOUND"
assert_body '.success' "false" "404 success=false"

# ── 400：畸形 JSON body（结构化壳 code=1000）─────────────
api_post_json "$(kb_path quality-scan)" '{not valid json'
assert_http 400 "畸形 body → 400"
assert_body '.error.code' "$ERR_CODE_BAD_REQUEST" "畸形 body code=$ERR_CODE_BAD_REQUEST"
assert_body 'keys_unsorted|@json' "$KEYS_ERR_STRUCT" "畸形 body 用结构化错误壳"

# ── 403/1002：未暴露端点（只读白名单外）──────────────────
# GET quality-scan 不在只读白名单：代理刻意不放行，回 1002。
# 这正是「编排接线 ≠ 前端可用」里 graphBuilderReadOnlyPaths 的行为。
api_get "$(kb_path quality-scan)"
assert_http 403 "GET quality-scan（方法不匹配）→ 403"
assert_body '.error.code' "$ERR_CODE_NOT_EXPOSED" "未暴露端点 code=$ERR_CODE_NOT_EXPOSED"
assert_body '.error.message' "$ERR_MSG_NOT_EXPOSED" "未暴露端点 message 命中"

# ── 200 基线：带齐 token + tenant 的正常读能通 ───────────
api_get "$(kb_path deploy-state)"
assert_http 200 "带 token+tenant 的 deploy-state → 200"

ro_snapshot_end "c-ro-auth"

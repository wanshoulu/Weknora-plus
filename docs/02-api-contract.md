# API 契约对照

本文是网关分流与前端联调的依据。Node 侧的完整字段级契约见 `graph-builder/docs/api.md`；
本文只描述 **Java 版的覆盖情况**与**必须逐字节一致的约定**。

## 1. 响应壳

| 场景 | 形状 |
| --- | --- |
| 成功 | `{"success":true,"data":{...}}` |
| 失败 | `{"success":false,"error":{"code":"...","message":"..."}}` |
| 校验失败 | 失败壳 + `"validation":{"asset":{...},"template":{...}}` |
| 门禁阻断 | 失败壳 + `"details":{"blockers":[...]}`，HTTP 409 |

**三个例外**（Node 侧就是裸响应，Java 保持一致）：

- `GET /healthz`、`GET /api/health` → 三键裸响应 `{"ok":true,"service":"graph-builder","time":"..."}`。
  **恒三键**：批次 3A-2 起在 `MODEL_MODE=offline` 时追加的 `models` 键已随内置离线信封模块删除
  （现状记录与破坏面见 §2.8 的批次记录）。
- `POST /api/graph-builder/tools/node-review` → 成功 `{"items":[...],"generatedAt":"..."}`、
  失败 `{"error":"一句话"}`（批次 3E-1 已落地）。⚠ 失败体的 `error` 是**字符串**而不是
  `{code,message}` 对象，且**没有** `success` 键——前端 `GraphDisplayView` 直接 `fetch`
  这个端点并读 `json.items`，套上标准壳会让它拿到 `undefined`（见 §2.8）
- `POST /api/org-graph/audit-stream` → **SSE 帧流**
  `text/event-stream; charset=utf-8`，每帧是 `data: <紧凑 JSON>\n\n`（批次 3E-2 落地；
  台账 **#297** 把路径从 `builder-agent` 前缀下摘出）。
  ⚠ **HTTP 状态码恒 200**：Node 的 `res.writeHead(200, …)` 在任何校验**之前**就发出了，
  此后一切失败只能靠**事件**表达（`{type:"error"}` / `{type:"warning"}` / 直接断流），
  **网关不能按状态码判活、也不能在这里做「统一错误壳」改写**；⚠ 也**不能缓冲**
  （`proxy_buffering off`，否则前端拿不到进度）。事件契约见 §2.6

HTTP 头：`Content-Type: application/json;charset=utf-8`、`Cache-Control: no-store`
（**SSE 端点例外**：`text/event-stream; charset=utf-8` + `Cache-Control: no-cache` +
`Connection: keep-alive`，且逐帧 flush）。
JSON 一律紧凑输出、UTF-8、**不转义非 ASCII**（中文原样输出）。

**响应头另有 `X-Request-Id`**（上游 commit `338b6c6`，`server/web/RequestLogFilter` 签发，
`@Order(HIGHEST_PRECEDENCE)` ⇒ 所有端点、含四个例外都有）：请求头里带了非空
`X-Request-Id` 就**原样回显**，否则服务端生成一个 `req-<startedAt 的 36 进制>-<4 位随机>`。
后端每个请求都会用它记一条「请求完成」，前端 `web/src/utils/logger.ts` 打的也是同一个 id ⇒
**排障时拿这个 id 能把浏览器控制台与后端日志串成一条链**。网关改写响应头时别把它剥掉。

⚠ **带空格的那几个 `Content-Type` 是逐字契约，不是排版随意**（批次 **V8e**，台账 **#281**）：
Node 的 `res.writeHead` 把字面量**原样**写上线路，而 Tomcat 对这个头有**特例**——先解析成
`contentInfo`（媒体类型 + charset 两段）、提交时再**重新序列化** ⇒ `setContentType` / `setHeader` /
`addHeader` / 小写 `content-type` **四条标准 API 全部**会把 `text/event-stream; charset=utf-8`
归一化成 `text/event-stream;charset=utf-8`（**分号后少一个空格**）。Java 侧靠
`server/web/ContentTypeWriter`（反射拿到 `coyote.getMimeHeaders()`、先 `setContentType(null)`
清掉 `contentInfo` 再逐字塞回去）保证 wire 与 Node 一致；**SSE 与 vector-qa 的两个 CSV 下载**
三处都走它。⚠ 按 RFC 9110 的 OWS 规则两者**语义等价**，所以浏览器与 `curl` 都不报错——
只有**逐字对拍**才会红。⚠ 宿主若把容器换成 Jetty / Undertow，这一层反射**静默降级**，
wire 会退回「少一个空格」（排查见 `../V9-host-runbook.md` §10）。

## 2. 端点覆盖表

状态：✅ 已实现 · ⬜ 501 `ORG_GRAPH_NOT_PORTED`（含规划批次）

### 2.1 资产与模板

| 方法 | 路径 | 状态 | 批次 |
| --- | --- | --- | --- |
| GET | `/api/org-graph/assets` | ✅ | P1 |
| POST | `/api/org-graph/assets` | ✅ | P1 |
| PATCH | `/api/org-graph/assets/{assetId}` | ✅ | P1.5 |
| DELETE | `/api/org-graph/assets/{assetId}` | ✅ | P1.5 |
| GET | `/api/org-graph/assets/{assetId}/latest` | ✅ | P1 |
| GET | `/api/org-graph/assets/{assetId}/audit` | ✅ | P1 |
| GET | `/api/org-graph/assets/{assetId}/content` | ✅ | P1.5 |
| GET | `/api/org-graph/assets/{assetId}/entities/{nodeId}` | ✅ | P1.5 |
| GET | `/api/org-graph/assets/{assetId}/diff` | ✅ | P1.5 |
| GET | `/api/org-graph/templates` | ✅ | P1 |
| GET | `/api/org-graph/template?asset=` | ✅ | P1 |

### 2.2 草稿与版本

| 方法 | 路径 | 状态 | 批次 |
| --- | --- | --- | --- |
| GET | `/api/org-graph/status?asset=` | ✅ | P1 |
| GET | `/api/org-graph/load?asset=&version=` | ✅ | P1 |
| POST | `/api/org-graph/save` | ✅ | P1 |
| GET | `/api/org-graph/draft-history?asset=` | ✅ | P1 |
| POST | `/api/org-graph/draft-restore` | ✅ | P1 |
| DELETE | `/api/org-graph/assets/{assetId}/draft` | ✅ | P1.5 |
| PUT | `/api/org-graph/assets/{assetId}/active` | ✅ | P1.5 |
| DELETE | `/api/org-graph/assets/{assetId}/versions/{version}` | ✅ | P1.5 |
| POST | `/api/org-graph/assets/{assetId}/versions/{version}/to-draft` | ✅ | P1 |

### 2.3 校验与发布

| 方法 | 路径 | 状态 | 批次 |
| --- | --- | --- | --- |
| POST | `/api/org-graph/validate` | ✅ | P1 |
| POST | `/api/org-graph/release-gate` | ✅ | P1 |
| POST | `/api/org-graph/publish` | ✅ | P1 |
| GET | `/api/org-graph/assets/{assetId}/publish-requests` | ✅ | P1 |
| POST | `/api/org-graph/assets/{assetId}/publish-requests` | ✅ | P1 |
| POST | `/api/org-graph/assets/{assetId}/publish-requests/{requestId}/approve` | ✅ | P1 |
| POST | `/api/org-graph/assets/{assetId}/publish-requests/{requestId}/reject` | ✅ | P1 |
| POST | `/api/org-graph/review-state` | ✅ | P2 |

`POST /review-state` 的服务端契约（与 Node 一致）：

- 入参：`asset`（`body.asset` 优先，其次 `?asset=`）、`scope`、`version`、`document`
- `scope` 判定：`document.nodes` 是数组 → `edit`（**即使** body 同时给了 `scope:"version"`，
  此时 `version` 原样保留在响应里）；否则 `body.scope === 'version'`（严格相等、不 trim）→
  `version`；再否则 → `draft`
- `version` 走 `String(body.version || '')`：`"" / 0 / false / null` 都归空串；`scope=version`
  且版本为空时回落 `manifest.active_version`，仍为空则 404 `ORG_GRAPH_VERSION_NOT_FOUND`
  「该资产还没有已发布版本」；版本名不合 `^org-graph-v\d+$` → 400 `ORG_GRAPH_VERSION_INVALID`
  （目录穿越同样卡在这一关）；名字合法但文件不存在 → 404「版本不存在：<v>」
- `scope=draft` 且无草稿 → 404 `ORG_GRAPH_DRAFT_MISSING`「没有可读取的草稿」
- 响应键序：`assetId` · `scope` · `version`（空串落 `null`）· `checkedAt` ·
  `documentFingerprint`（= `graphDocumentDigest(document)`）· `documentMeta`
  （`name` / `sourceFileName` / `publishedAt`(取自 `metadata.published_at`) / `status`）·
  `reviewLog`（`metadata.review_log`，非数组给 `[]`）· `validation`
- `documentMeta` 四个字段是 JS 真值判定：假值归空串，真值**原样透出**（数字 `12.5`、
  对象 `{code:7}` 都不做 `String()` 强转）
- `validation.asset`（骨架关 `GEN_*`）与 `validation.template`（X6 模板关）各是
  `{valid, errorCount, warningCount, errors}`，`errors` 各截断到 50 条，`warnings` 只给计数；
  两关的问题形状不同——骨架关只有 `{code, message}`，模板关才带 `path`
- 模板缺失/损坏**不报错**：两关都退化成 `{valid:true, errorCount:0, warningCount:0, errors:[]}`
  （审核面板要的是「有多少待审」，模板缺失是另一个问题）

### 2.4 质量流水线

| 方法 | 路径 | 状态 | 批次 |
| --- | --- | --- | --- |
| POST | `/api/org-graph/quality/scan` | ✅ | P1 + P2 |
| GET | `/api/org-graph/quality/ignores` | ✅ | P1 |
| POST | `/api/org-graph/quality/ignores` | ✅ | P1 |
| POST | `/api/org-graph/enhance/proposals` | ✅ | P2（批次 2B-1） |
| GET | `/api/org-graph/enhance/proposals/task` | ✅ | P2（批次 2B-1） |

`POST /quality/scan` 的服务端契约（与 Node 一致）：

- 分页：`offset`（默认 0）、`limit`（默认 500，上限 2000）
- 过滤：`filters.layer` / `filters.severity` / `filters.ruleId`（值可为字符串或数组）、
  `filters.keyword`（在 `title + message + code` 上做小写子串匹配）
- 响应：报告体 + `findings`（当页）+ `totalFindings` / `returned` / `offset` / `limit` /
  `hasMore` / `nextOffset` + `filters` 回显 + `rules` 清单 + `ignoreStore` +
  `modelSource` / `modelDerived` / `cacheHit` / `semantic`
- 无源模型且无文档 → 404 `ORG_GRAPH_QUALITY_NO_DATA`
- `scope=version` → 400 `ORG_GRAPH_QUALITY_DRAFT_ONLY`（质检与增强只针对草稿；
  已发布版本请先「回滚为草稿」再处理）
- `modelSource` 取值 `request` / `draft` / `staged` / `none`（`derived` 属 Phase 2，
  依赖尚未移植的 `SourceModel.fromGraphDocument`）
- `llm`（默认 true）：关掉则跳过语义质检，且**扫描缓存键不同**（确定性扫描与含语义扫描
  互不命中）
- `cacheHit`：命中扫描缓存时为 `true`，且该键**位置前移**到 `changes` 之后；未命中时排在
  响应最后。命中与否都会回落到 `quality/scans/latest.json`（翻页与带筛选的请求不重写）
- `semantic`：`{llmAvailable, promptVersion, rules}`，`rules` 每项是
  `{ruleId, status, count, digest, truncated, error}`，`status ∈ ran | cached | skipped |
  failed | empty`；`llm:false`、无源模型或无判定项时整个 `semantic` 为 `null`
- 落盘产物两份：`quality/scans/latest.json`（报告全量 + `documentDigest` / `modelSource` /
  `modelDerived` / `savedAt`，目录只保留最新一份）与
  `quality/llm-cache/<ruleId>-<digest>.json`（每规则每摘要一份，每规则最多留 100 份）

`POST /enhance/proposals` 的服务端契约（与 Node 一致）：

- 入参：`asset`、`document`（带 `nodes` 数组才算「自带文档」，否则回落当前草稿）、`model`、
  `filters.{severity,ruleId,layer}`、`options.maxLlmTargets`、`operator`、`async`
- 响应键序固定：`proposalId, reviewId, llm, summary, proposals, filters, findings, scan, session`
  - `llm` 是 `{available, calls, failed}`；无可用模型路由时恒为 `{false,0,0}`，提议全部来自确定性规则
  - `filters` 只在**收窄生效**时回显（`severity` / `ruleId` 任一为非空数组），否则为 `null`
  - `findings` 是筛选后报告的条数，`scan` 块却是**语义追加之前**那份原始扫描
    （`{scanId, generatedAt, summary, sourceDigest, semanticDigest}`）——两者刻意不同源，
    前端用 `scan` 显示「本次提议对应的原始质检口径」
  - `session` 只给 `{reviewId, stats}`，完整会话要再打 `GET /review-session`
- `async` 为真时立即返回 `{taskId, status:"running"}`，提议在后台线程生成（N07：LLM 耗时长，
  同步等会撞网关的长连接超时）
- 错误：`scope=version` → 400 `QUALITY_DRAFT_ONLY`；既无源表也无草稿 → 404 `QUALITY_NO_DATA`
  「**没有可增强的**源模型或图谱」（与 `/quality/scan` 的「没有可质检的…」刻意不同文案）
- 落盘产物三份，目录各只保留最新一份：`quality/scans/latest.json`（未筛选的完整口径，
  由 meta 把真实 `modelSource` 覆盖回报告体）、`quality/proposals/<proposalId>.json`
  （**不带** `savedAt`，报告自己有 `generatedAt`）、`quality/reviews/<reviewId>.json`

`GET /enhance/proposals/task?taskId=` 的轮询契约：

- 响应键序固定：`taskId, status, assetId, elapsedMs, progress, result, error`
- `status ∈ running | done | failed`；`done` 时 `result` 就是同步分支那份完整响应体，
  `failed` 时 `error` 是 `{code, message}`（无 code 的异常归 `ORG_GRAPH_ENHANCE_FAILED`）
- `progress` 是 `{percent, phase, taskId, task, done, total, message}`：流水线自身的三段
  （`prepare` 1% → `scan` 2% → `semantic` 6% → `proposals` 8%）用 `phase` + 中文 `message`，
  提议内部的任务级/批次级进度映射到 **8%–99%** 区间并带 `taskId`（`E01`–`E07`）与批次计数
- 任务表在内存里，TTL **30 分钟**；进度回调同时刷新 `updatedAt` 当心跳，长任务不会被清掉。
  进程重启即丢，前端拿到 404 应重新发起
- 错误：缺 `taskId` → 400 `TASK_ID_REQUIRED`「缺少 taskId 参数」；未知或已过期 →
  404 `TASK_NOT_FOUND`「任务不存在或已过期：」+ 原样回显（**不 trim**，`?taskId=%20` 会得到
  一条尾部带空格的 404）

### 2.5 审核工作台

| 方法 | 路径 | 状态 | 批次 |
| --- | --- | --- | --- |
| GET | `/api/org-graph/reviews` | ✅ | P2（批次 2B-1） |
| GET | `/api/org-graph/review-session` | ✅ | P2（批次 2B-1） |
| POST | `/api/org-graph/reviews/decide` | ✅ | P2（批次 2B-1） |
| POST | `/api/org-graph/reviews/apply` | ✅ | P2（批次 2B-2） |

- `GET /reviews?asset=` → `{asset, reviews}`；`reviews` 每项是
  `{reviewId, createdAt, updatedAt, scanId, stats, bytes}`，按 `updatedAt` **降序**
  （`localeCompare` 口径），目录不存在时为空数组而不是报错
- `GET /review-session?asset=&reviewId=` → 整份会话：
  `{schema, reviewId, assetId, createdAt, updatedAt, operator, scanId, proposalId,
  sourceDigest, semanticDigest, baseline, items, log, stats}`；`items` 每项带
  `decision / editedValue / note / operator / decidedAt / apply`
- `POST /reviews/decide` → `{reviewId, session, updated, ignored, byDecision, stats}`
  - `decisions` 每项 `{proposalId, action, value?, note?}`，`action ∈ accept | reject | edit | skip`
    （大小写不敏感）
  - `decisions` **不是数组时按空数组处理**：返回 200 + 零改动，而不是 400
  - `ignored` 每项 `{index, proposalId, reason}`，`reason ∈ PROPOSAL_NOT_FOUND |
    MANUAL_REQUIRES_VALUE | EDIT_VALUE_REQUIRED | ACTION_INVALID`；manual 条目缺值先判
    `MANUAL_REQUIRES_VALUE`，普通条目 edit 缺值才判 `EDIT_VALUE_REQUIRED`（顺序不能颠倒）
  - `operator` 缺省是 `local` 而**不是**沿用会话上一次的操作人（Node 路由恒传非空串，
    `decideReview` 自己的 `session.operator` 兜底从路由面走不到）
  - 只有 `updated > 0` 才往 `log` 追加一条 `decide`；每次调用都会落盘并刷新 `updatedAt`
- 错误：`GET /review-session` 缺 `reviewId` → 400 `REVIEW_ID_REQUIRED`「缺少 reviewId **参数**」；
  `POST /reviews/decide` 缺 `reviewId` → 400 `REVIEW_ID_REQUIRED`「缺少 reviewId **字段**」
  （两处文案刻意不同）；会话不存在 → 404 `REVIEW_NOT_FOUND`「审核会话不存在：」+ reviewId

`POST /reviews/apply` → `{saved, reviewId, summary, warnings, applied, recheck, sessionStats,
items, document, sourceDigest, semanticDigest}`；`saved:false` 时在 `document` 之后**多插一个**
`modelDigest`。两种形状的键序都按 Node 逐字对齐，不能靠 Map 的哈希序。

- 请求体 `{asset?, reviewId, decisions?, operator?, save?, model?, document?, scope?}`；
  `asset` 同时接受查询参数（POST 口径：`body.asset` 优先，其次 `?asset=`，再回落默认资产）
- `decisions` 是**非空数组**时先在服务端跑一次 `decideReview(save:true)` 再应用——「决策 + 应用」
  在一次请求里原子完成；缺省、非数组或空数组则直接应用会话里已有的决策（不写 log）
- `save = body.save !== false && !!result.document`：只有布尔字面量 `false` 才跳过落盘
  （`0` / `null` / 缺省都算「要落盘」）。落盘分支整段跑在资产文件锁内，依次
  `saveDraft(force:true, sourceModel)` → `saveReview`，**响应体在落盘之后组装**
  ——`saveDraft` 会就地改写 `document.metadata`，先组装就会少一份落盘后的 metadata
- 落盘意味着旧草稿被归档（`drafts/history/draft-…-<n>.json` + 同名 `.source.json`），
  因此这个端点是**写路径**，灰度分组见 §6 的 B3 组
- `summary` = `{total, actionable, applied, failed, skipped, verified, reprojected}`；
  `applied[]` 每项 `{proposalId, taskId, task, status, reason, detail, field, target, appliedValue,
  verified, remaining}`，`remaining` 是复检后仍未消除的 finding，**最多 5 条**
  `{ruleId, code, message, target}`；`recheck` = `{scanId, summary, resolvedByRule, addedByRule}`，
  **没有文档时为 `null`**（复检整段跳过，此时 `applied[].verified` 也不会被赋值）。
  复检与重投影是两件独立的事：`reproject:false` 只会让条目落 `REPROJECT_DISABLED`，
  只要文档还在，复检照跑
- `reason` 共 15 种，与 Node 1:1。失败 11 种：`ACTION_UNSUPPORTED` / `DOCUMENT_REQUIRED` /
  `EDGE_ENDPOINT_UNRESOLVED` / `EDIT_VALUE_REQUIRED` / `FIELD_UNSUPPORTED` / `MODEL_REQUIRED` /
  `PROJECTION_FAILED` / `ROW_NOT_FOUND` / `STALE_TARGET` / `TARGET_UNSUPPORTED` / `VALUE_INVALID`；
  跳过 4 种：`ALREADY_SATISFIED` / `MANUAL_REQUIRES_VALUE` / `NO_EFFECT` / `REPROJECT_DISABLED`
- 可打补丁的源表字段：数组 `aliases / negatives / keywords / termSets / capabilityRefs /
  sameIds / samePaths / confusedIds / confusedPaths`（**不含** `confusedNotes`，它只读不写），
  标量 `description / name / level / path / parentId / jumpParam`；E03 / E04 走语义边补丁
  （有模型时写回 `sameIds` / `confusedIds` 再重投影，无模型时直接追加文档边）
- 源表来源沿用 `resolveQualityContext`，因此会出现 `modelSource=derived`（只有草稿文档、没有
  源表时用 `fromGraphDocument` 反推）⇒ `skipDigestCheck=true`：反推出来的源表与图谱同源，
  摘要比对是自证式的，不跳过就会恒判「源表已改、图谱未重建」
- 错误：缺 `reviewId` → 400 `REVIEW_ID_REQUIRED`「缺少 reviewId **字段**」；会话不存在 →
  404 `REVIEW_NOT_FOUND`；资产不存在 → 404 `ASSET_NOT_FOUND`；`scope:"version"` →
  400 `QUALITY_DRAFT_ONLY`（**在会话查到之后**才判，顺序与 Node 一致）
- `reviewId:"  "` 是个反直觉出口：Node 的 `String(body.reviewId || '')` 对纯空白串取到**真值**，
  于是绕过 400 直接拿去查会话，`review-store.text()` 又把它 trim 成空串，最终抛裸 `Error`
  → 500 `ORG_GRAPH_ERROR`「loadReview 需要 reviewsDir 与 reviewId」。Java 侧同样让
  `ReviewStore` 的入参守卫抛 `IllegalStateException`（而不是带 code 的领域异常），
  才能落到同一个 `500 + ORG_GRAPH_ERROR` 出口

### 2.6 建图输入（AI 链路）

| 方法 | 路径 | 状态 | 批次 |
| --- | --- | --- | --- |
| POST | `/api/org-graph/extract` | ✅ | P3（批次 **3D-3** 已交付；内核此前已就绪：分块 / 摘要 / 断点缓存 / 进度表在 3D-1a，ID 直连通道（`SourceModel.fromRows` + `validate`）与路径前缀降级通道（`fromPathRows` + `IdTreeMapper.buildDocumentFromPathTree`）在 **3D-1b**，抽取内核 `GraphExtractor` 的 **23 个确定性方法**在 **3D-2a**（名称归一 / 条目归一 / 回包解析与截断抢救 / prompt / 归并与冲突 / 改名与乱码修复 / 端点守卫 / 路径字段 / 孤儿补挂 / 去冗余祖先边），**7 个出网方法**在 **3D-2b**（`_callLLM` / `_extractBatch` / `_runExtraction` / `extractFromContent` / `extractFromDocsResumable` / `_repairOrphansAndGaps` / `_discoverCrossChunkRelations`）⇒ `tools/graph-extractor.js` 的 **30 个方法已全部落地**）。3D-3 补上**路由编排**（ID 直连 → 路径前缀降级 → 分块抽取 → 全失败 502 → `pruneExtractCache`）与新 SPI `ExtractEngineFactory`（默认实现 `GraphExtractorEngineFactory` 把 `RoutedExtractorLlm` 装进 `GraphExtractor`）。**至此 `/api/org-graph/*` 的 48 个端点全部实现、无条件 501 归零**（台账 **#298** 移除了 `/generate`；本轮再下线 `/audit` 与 `/eval-dataset`，原为 51 个） |
| GET | `/api/org-graph/extract-progress` | ✅ | P3（批次 3D-1a） |
| POST | `/api/org-graph/fill-gaps` | ✅ | P3（批次 3B-1） |
| POST | `/api/org-graph/resolve-entities` | ✅ | P3（批次 3B-1） |
| POST | `/api/org-graph/parse-document` | ✅ | P2（批次 2D-1 文本通道 + 2D-2 二进制通道） |
| POST | `/api/org-graph/document-triage` | ✅ | P2（批次 2D-1） |
| POST | `/api/org-graph/source-model/export` | ✅ | P2（批次 2D-1） |
| POST | `/api/org-graph/audit-stream` | ✅ | P3（批次 **3E-2**，台账 **#297** 改路径）。⚠ **SSE 帧流**、状态码恒 **200**、请求体上限 **64MB**（不是 1MB，见 §4）。事件契约见下面「SSE 审核流」一节 |
| ANY | `/api/org-graph/builder-agent/**` | ➖ | **已整体移除**（台账 **#297**）：对话建图与 Python 代理都不再提供。Java 侧落 `/**` 兜底 ⇒ **404** `ORG_GRAPH_ROUTE_NOT_FOUND`；网关不要再把该前缀指向任何服务 |

#### SSE 审核流：`POST /api/org-graph/audit-stream`（批次 3E-2，台账 #297 改路径）

本端点复用审核内核（`GraphAudit` / `AuditPrompt` / `PartitionedAudit`）：确定性规则、内容索引、
prompt 组装、分治编排、回包解析与原先的 `/audit` 外壳完全相同，差别只在「结果怎么交出去」——
**边算边推事件**，前端 `streamAuditGraph` 按帧渲染进度与发现。

请求体 `{document, asset?}`（⚠ **`asset` 只从 body 读**，查询参数 `?asset=` **被忽略**）；
路径上**没有**任何变量，原先 Node 的 `:sessionId` 占位随对话建图一起移除。
请求体上限 **64MB**，且**超限与解析失败一起吞成空对象**（随后按「缺 document」处理），见 §4。

响应头（Node 的 `res.writeHead` 字面量，Java 逐字保留）：

```
HTTP/1.1 200 OK
Content-Type: text/event-stream; charset=utf-8
Cache-Control: no-cache
Connection: keep-alive
```

六种事件（**键序即契约**，帧是 `data: ` + 紧凑 JSON + `\n\n`）：

| `type` | 形状 | 什么时候发 |
| --- | --- | --- |
| `progress` | `{type,current,total,step}` | 起手一帧 `{0,1,"规则检查完成，启动语义审查…"}`；大图路径另有分治编排的 `{0,N,"分批并行审查中"}` → `{k,N,"已完成 k/N 批"}` → `{N,N,"跨批一致性汇总中"}` |
| `error` | `{type,message}` | **只有一种**：`缺少图谱文档`（缺 `document`、或 `document.nodes` 不是数组）。发完立刻 `end()` |
| `findings` | `{type,deterministic,semantic,batch}` | 小图发一帧 `batch:1`；大图先发 `batch:0`（**仅当确定性发现非空**），再按批推 `batch:n`（**仅当该批成功且发现非空**，空批不推） |
| `merged` | `{type,deterministic,semantic}` | 恒发一次（模型挂了也要把确定性发现交出去 ⇒ **fail-open**） |
| `warning` | `{type,message}` | 三种文案：`AI 语义输出解析失败，本次结果不含语义发现` / `LLM 不可用：<原因>` / `部分批次审查失败：<明细>，结果仅含成功批次` |
| `done` | `{type,summary:{nodes,edges,deterministic,semantic,batches,coverage}}` | 收尾一帧。`coverage` 是 `full`（小图）或 `batched`（大图，`nodes`/`edges` 取自 `stats`） |

事件次序（**两条 `warning` 的相对位置相反，Node 原文如此，前端两种都要能吃**）：

```
小图  coverage:full    ：progress(0/1) → findings(batch 1) → merged → [warning] → done
小图  模型抛错         ：progress(0/1) → warning → merged → done          ← warning 在 merged 之前
大图  coverage:batched ：progress(0/1) → [findings(batch 0)] → (progress | findings(batch n))* → merged → [warning] → done
```

⚠ **四类失败表现为「零帧 / 半截断流」而不是错误事件**——`resolveAsset` 与 `loadTemplate` 都在
`handleAuditStream` 的 `try` **之外**，抛出后冒到 `routes/org-graph.js:2436` 的外层 `.catch`
（只 `console.error` + `res.end()`）：

| 情况 | 客户端看到 |
| --- | --- |
| 资产不存在 / `asset` 不是字符串 | 200 + SSE 头 + **空 body**（零帧） |
| 模板缺失 / 模板损坏 | 同上 |
| 大图里有悬挂边（`partitionGraph` 抛 TypeError） | 200 + `progress` + `findings(batch 0)` **两帧后断流**，没有 `merged` / `done` |
| `edges` 是真值非数组（`deterministicAudit` 抛，台账 #211） | 200 + `progress` **一帧后断流** |

⇒ **前端必须以 `done` 帧作为「流正常结束」的唯一判据**，不能靠连接关闭。

⚠ **本端点没有错误码**：`ErrorCodes` 里一个都不用，也**没有** `{success,error}` 外壳；
审核内核原本会返回的 4xx/5xx（如 `ORG_GRAPH_ASSET_NOT_FOUND`）在这里全部退化成「零帧断流」。

`POST /extract` → `{success:true, data:{…}}`（**标准外壳，但两条通道的 `data` 键序不同**；批次 **3D-3**）。

- 请求体 `{content, asset?, fileName?, maxChunks?, gleaning?, jobId?}`；`asset` 同时接受 `?asset=`
  （**`body.asset` 优先**，查询参数缺省折成 `''`）。`content` 经 JS 真值判定 + `jsTrim`，
  空则 **400** `ORG_GRAPH_EXTRACT_CONTENT_REQUIRED`「缺少 content 字段（文档内容）」
- ⚠ **`data` 有两套键序，前端必须按 `mode` 分支**：
  - **零模型通道**（ID 直连 / 路径前缀）＝ `document, stats, mode, sourceModel, validation, entities, relations, resume`
    ——`entities` / `relations` **恒为空数组**（只为兼容旧 `ExtractResult` 消费方），
    真正的图在 `document` 里；`mode` 取值 `id-tree` / `path-tree`；`sourceModel` 是
    **6 键**（`schema, digest, origin, rows, headers, mode`——`rows` / `headers` 是**计数**不是数组，
    `digest` 取自暂存结果的 `canonicalDigest`；暂存失败时整个 `sourceModel` 是 **`null`**）；
    `validation` 是 **3 键** `{asset, template, valid}`（`valid = asset.valid && template.valid`，
    与发布门禁用的是同一对校验器）；`resume` 是 **4 键**
    `{total, fromCache, failed, failedDocs}`（`failedDocs` **截到前 5 条**）
  - **LLM 通道** ＝ `entities, relations, stats, resume`，**没有 `document` / `mode` / `sourceModel` / `validation`**
- **三条通道，次序即契约**：①ID 直连（`detectIdTreeColumns` + `rows.length >= 2`）→
  ②路径前缀降级（`detectPathTreeColumns`）→ ③LLM 分块抽取。前两条**零模型调用**
  ⇒ 未配 LLM 也能用，`getLLMRoute()` **一次都不调**；只有走到第三条才可能 **503**
- `maxChunks` 的口径是 `min(max(Number(body.maxChunks) || 10, 10), 80)`（**下限 10、上限 80**，
  非数字回落 10）；分块参数固定 `chunkContent(content, 4000, 400, maxChunks, isTabular)`
- ⚠ `isTabular` 由 `fileName` 的后缀决定，正则必须是 `\.(xlsx|xls|csv)\z`（**不是 `$`**）
  ⇒ `fileName:'a.csv\n'` **不算**表格（走句子边界切分而不是行边界硬切），
  `fileName` 缺省是 `'组织文档'`（**无后缀 ⇒ 非表格**）
- `gleaning`（二次补捞）的开关是**严格比较** `body.gleaning !== false`
  ⇒ 只有字面量 `false` 能关掉，`0` / `''` / `null` / `'false'` 全算**开启**
- **断点续跑是自动的**：摘要键 `buildExtractDigest(asset, content, maxChunks, isTabular ? 'rows2' : 'sent')`
  命中缓存的块直接复用（`resume.fromCache` 计数），完成后 `pruneExtractCache` 清过期条目。
  ⚠ **摘要键用的是请求里的原始 `asset` 值**（缺省空串），而**缓存文件落在解析后的资产目录下**
  ⇒ 两者不是同一个东西，运维排查时不要按摘要去猜目录
- `jobId` 只在**真值**时写进度表（`jobId:0` **不写**，`GET /extract-progress` 随即 404）；
  写入的四态是 `total` / `completed` / `phase` / `gleanTotal`，由
  `onDocDone` / `onGleanStart` / `onGleanDone` 三个回调推进
- `/extract` **在** `LARGE_BODY_PATHS` 白名单里 ⇒ 请求体上限 **64MB**（见 §4），超限 413
- 四个错误出口：**400** `ORG_GRAPH_EXTRACT_CONTENT_REQUIRED` / **404** `ORG_GRAPH_ASSET_NOT_FOUND` /
  **503** `ORG_GRAPH_LLM_UNAVAILABLE`「未配置 LLM API Key」/ **502** `ORG_GRAPH_EXTRACT_ALL_FAILED`
  「分块抽取全部失败（N 块）：<首条 error 或 `undefined`>」。⚠ 全失败判定是
  `entities` 为空**且** `failedDocs.length >= total`，且 `pruneExtractCache` 在这个判定**之后**
  ⇒ **502 时不清缓存**（下次重试仍能复用已成功的块）
- 副作用：零模型通道会**写盘**（`stageSourceModel` 落 `source-model.staged.json`，
  并在 `metadata` 里记 `sourceDigest` / `sourceModelFile`）；暂存失败**不阻塞建图**，只记一条日志。
  LLM 通道只写断点缓存，**不落草稿**
- 对拍口径：抽取引擎在**整体**这一层打桩（新 SPI `ExtractEngineFactory`），
  **96 例路由面 golden 逐字对拍**（见 `03-parity-testing.md` §3.20 段 F）；
  真出网的模型行为由 3D-2b 的 **381 例**内核 golden 覆盖

`GET /extract-progress?jobId=…` → `{success:true, data:{…}}`（**标准外壳**；批次 3D-1a）。

- `data` 的**键序固定** `jobId, completed, total, phase, gleanTotal`，而**值为 `undefined` 的键整个不写**
  （Node 的 `JSON.stringify` 会丢掉它们；Java 侧同样不写键，**不是**写 `null`）。
  于是「进度表里没有 `gleanTotal`」与「`gleanTotal` 是 `null`」在响应里**可分辨**
- ⚠ **`jobId` 缺参数或空参数都 404**，不是 400：Node 走 `String(url.searchParams.get('jobId') || '')`
  ⇒ 折成 `""` 再查表查不到 ⇒ **404** `ORG_GRAPH_PROGRESS_NOT_FOUND`「抽取任务不存在或已过期」。
  这与 `/deploy-progress` 的口径**相反**（那条缺 `asset` 是 400 `ASSET_REQUIRED`）——
  两个进度端点长得像、错误码语义不一样，网关不要复用同一套参数校验
- `phase` 有**双重默认**：进度表写入时 `phase || 'extracting'` 兜一次，路由读出后**再兜一次**
  （第二次是给「`extra` 里显式带了 `phase:''`」这种情况）。⇒ 响应里的 `phase` **永不为空串**
- **`updatedAt` 与 `extra` 的其它键永不外泄**：进度表内部存 `updatedAt`（30 分钟 TTL 的依据），
  路由只挑上面五个键出门。宿主若通过 `extra` 塞了自定义字段，**不会**出现在这个响应里
- ⚠ **进度表是进程内存**（Node 侧也是模块级 `Map`，**重启即失**、多副本不共享）⇒
  这个端点**必须与 `POST /extract` 同切**，否则前端轮询恒得 404（与 `/deploy-progress` 同一类约束，见 §6 的 B5 组）。
  **批次 3D-3 之后 `/extract` 也在 Java 侧**，这条约束自动满足；多副本部署时仍需网关按 `jobId` 粘性路由
- 过期口径是 `Date.now() - updatedAt > 30 * 60 * 1000`（**严格** `>`），过期时**顺手把条目删掉**再返回 null
  ⇒ 同一个 `jobId` 第二次查也是 404，不是「查得到但标记为过期」
- `/extract-progress` 是 **GET**，无请求体，不受 §4 的体积上限约束
- 对拍口径：**147 例逐字对拍**（其中 E 段 12 个路由场景），零模型调用（见 `03-parity-testing.md` §3.20）

`POST /resolve-entities` → `{document, merges, stats, warnings}`（4 键，顺序固定；批次 3B-1）。

- 请求体 `{document, asset?}`；`asset` 同时接受 `?asset=`（`body.asset` 优先，其次查询参数，
  再回落默认资产）。`document.nodes` 不是数组 → 400 `ORG_GRAPH_DOCUMENT_REQUIRED`
  「缺少 document 字段**（图文档）**」——⚠ 这条文案与 `/fill-gaps` 的**不同**（那条不带括号后缀）
- **零模型调用**：纯 `GraphQualityTools.resolveDuplicateNodes` 计算。名称归一（全角折半 /
  空白折叠 / 尾标点剥离 / 小写化）后按 `(type, 归一名)` 分组，同组多于一个即合并
- 合并的 kept 选择是**信息量排序**：非空属性数降序 → 有 `name` 者优先 → 原序兜底。
  `merges[]` 每项 `{keptId, keptName, droppedId, droppedName, type}`，
  其中 **`keptName` 是合并之后才算的**（kept 节点原本可能没有 `name`，由 dropped 的属性补上）
- `stats` = `{groups, mergedNodes, movedEdges, droppedEdges}`。**`movedEdges` 在丢弃判定之前计数**：
  一条边先被重定向（`movedEdges++`）、随后因自环或重复被丢弃（`droppedEdges++`）时**两个计数都加**
- **无 merges 时返回的 `document` 是入参那个对象引用**（不是副本），有 merges 时才重建节点数组；
  但 `kept.properties` 是**就地写**的，所以调用方传进来的节点对象会被改到
- 模板缺失或损坏被**吞掉**（Node 的 `try { loadTemplate } catch {}`），退化成「只按节点自身名称
  合并」，仍是 **200**；模板外类型的节点**不参与消解**并进 `warnings`
- 错误：资产不存在 → 404 `ASSET_NOT_FOUND`；`document` 缺失 → 400 `ORG_GRAPH_DOCUMENT_REQUIRED`

`POST /fill-gaps` → `{document, fills, rejected, warnings, stats}`（5 键，顺序固定；批次 3B-1）。

- 请求体 `{document, asset?, sourceText?}`；`asset` 口径同上。`sourceText` 走 `String(...)`
  （传数字也会被转成字符串），在 prompt 里按 **30000** 字截断
- **校验顺序是契约**：document → asset → template → LLM 路由。所以「document 缺失」永远先于
  「asset 不存在」报出来，「模板缺失」也先于「模型未配置」
- 模板缺失/损坏 → **500** `ORG_GRAPH_TEMPLATE_MISSING`（**不吞**，与 `/resolve-entities` 相反：
  没有 schema 就无从判断哪些字段该填）；`message` 里带模板的**绝对路径**
- 模型未配置（`LlmClient` 为 null 或 `route()` 为 null）→ **503** `ORG_GRAPH_LLM_UNAVAILABLE`
  「未配置 LLM API Key」。这条判定在缺口计算**之前**，所以「无缺口 + 无模型」仍是 **503** 而不是 200
- `gaps` 为空时**压根不调模型**，直接回 `{document: 入参原对象, fills: [], rejected: [], warnings,
  stats: {gaps:0, filled:0, rejected:0}}`
- `warnings` 只在有模板外类型节点时出现一条：`<n> 个节点类型（<去重 join ", ">）不在当前模板中，
  无法识别其缺失字段；建议先校对节点类型再填充`。⚠ `n` 是**节点数**不是类型数，
  类型清单去重后**保插入序**；这条与 `/resolve-entities` 的告警是**两条不同文案**（那条说「未参与消解」）
- 缺口上限 **40**（`DEFAULT_GAP_CAP`，Node 是硬编码的 `collectFillGaps(doc, template, 40)`）。
  双层循环都带 `gaps.length < limit`，所以**截断落在节点中途**（一个节点可能只出前几个缺口）
- system 提示词固定为 `FILL_SYSTEM_PROMPT`，**不传 options**（于是 maxTokens / temperature /
  timeout 全走 `LlmClient` 默认值 8192 / 0.2 / 300s）
- 模型抛错时**原样向上传播**（不 fail-open）——填充是写路径，静默降级会让用户以为补全成功了。
  这与 `/document-triage` 的 `relevance` fail-open 是**刻意相反**的取舍
- 回包解析容错四层：围栏代码块 → 顶层数组 → `fills` 键 → **大括号切片兜底**；
  解析不出就回 `[]`（一个都不套用）。解析用**严格 JSON**（整串必须恰好是一个值，
  对齐 `JSON.parse`；宽松模式会让带解释文字的回包被整套采纳，见 03-parity-testing.md §7 #149）
- `fills[]` 每项要过四道白名单：节点存在 + 字段在模板声明 + 当前值是占位 + 新值非空。
  被拒的进 `rejected[]`，每项 `{nodeId, field, reason}`，`reason` 是**逐字**的五种之一：
  `节点不存在` / `字段 <f> 未在模板类型 <t> 中声明` / `字段已有非占位值，拒绝覆盖` /
  `填充值为空` / `填充值为空或仍是占位符`。同一 `(nodeId, field)` 第二次出现会落到第三条
  ——因为第一次套用已经写进了 `node.properties`（**副作用在同一次调用内累积**）
- 套用成功的进 `fills[]`，每项 `{nodeId, nodeType, nodeLabel, field, before, value, evidence}`
  （7 键，顺序固定）。`before` 走 `String(...)` 且 `undefined`/`null` 折成**空串**，
  `evidence` 按 **200** 字截断。`multi_enum` 与 `tags` 按分隔符切分，数组里的 `null` 经
  `String(null)` 变成字面量 `"null"` 并**保留**
- `document` 是**重建过的副本**（`{...document, nodes: 深一层的节点副本}`），入参对象不被改；
  但 `/fill-gaps` 的**无缺口**分支返回的是入参 `document` 原对象
- `stats` = `{gaps, filled, rejected}`，三个数分别是缺口数、套用数、被拒数

#### 审核内核（`/audit-stream` 共用）

以下口径描述 `AuditStreamService` 复用的 `GraphAudit` 内核，不再对应独立 HTTP 端点：

- `deterministic` 是**规则发现，压根不发模型**：**18 类** `category`（`unused_type` /
  `orphan_node` / `orphan_parent` / `duplicate_nodes` / `same_name_cross_branch` /
  `duplicate_description` / `near_duplicate_description`（相似度阈值 **0.75**，`issue` 里带
  两位小数的实测值）/ `placeholder_name` / `hub_node` / `insufficient_utterances` /
  `utterance_dimension_gap` / `utterance_pattern_monotone`（同一首词占比 **≥70%**）/
  `alias_length` / `alias_digits` / `invalid_edge_endpoint` / `undeclared_edge_type` /
  `description_utterance_mismatch` / `cross_intent_utterance`），每项 **6 键**
  `{severity, category, node_ids, edge_ids, issue, suggestion}`（**键序即契约**），
  `issue` 与 `suggestion` 是**逐字中文文案**。总数上限 `maxFindings = 60`
- `semantic` 是模型的语义发现：小图走**单次全量 prompt**，大图走**分批 + 跨批一致性汇总**后
  `mergeAuditFindings` 合并去重（`SEV_RANK` 排序、`overlapRatio ≥ 0.5` 判重叠）
- **分治触发条件**：`nodes > 1000 || edges > 1000`（`needsPartitionedAudit`）。切片参数：
  `partitionNodeCap 300` / `partitionEdgeCap 400` / `smallComponentMax 8`（小于它的连通片
  直接并入全局层）/ `externalEdgeCap 80`（每批带出去的外接边上限）/ `globalNodeListCap 3000`
- 内核的 `llm` 是**状态串而不是布尔**：小图三态 `"ok"` / `"parse_error"`（**解析失败绝不静默当
  0 条 finding**）/ 错误串（初值 `"unavailable"`，模型未配置时是 `未配置 LLM API Key`）；
  分治**四态**，多一个 `"partial"`（部分批次成功），全失败时取 `failedBatches[0].error`
- system 提示词固定为 `你是知识图谱质检专家，输出严格 JSON，不输出任何解释。`，**不传 options**
  （maxTokens / temperature / timeout 全走 `LlmClient` 默认值 8192 / 0.2 / 300s）
- **成本口径**：分治路径的模型调用次数 = `批次数 + 1`（批次各一次 + 跨批一致性汇总一次），
  每层最多 `retries = 2`（即 **3 次尝试**，退避 `1200ms → 2400ms`），并发度
  `auditConcurrency = 4`（同一时刻最多 4 个在途请求）。接入方按这个上限估配额与限流
- 回包解析容错与小图/分治共用 `parseAuditResponse`：围栏代码块 → 顶层数组 → `findings` 键 →
  **大括号切片兜底**，解析不出回 `null`（⇒ 内核 `llm = "parse_error"`，SSE 侧推 `warning`）
- ⚠ **已知缺陷（Node 侧同款，照抄）**：大图（走分治）里若有一条边的端点不在 `nodes` 里，
  `partitionGraph` 的连通片 BFS 会崩，SSE 流在两帧后断流（没有 `merged` / `done`）；
  **小图路径不受影响**（照常产出 `invalid_edge_endpoint` finding）。
  详见 `03-parity-testing.md` §7 #152

`POST /parse-document` → `{fileName, format, totalLength, truncated, maxChars, sheets, text,
preview}`（8 键，顺序固定）。

- 请求体 `{fileName, content?, base64?}`。两条通道**互斥且 `base64` 优先**：前端把
  txt/md/csv 直接读成文本走 `content`，docx/pdf/xlsx 传 base64 走服务端解码。所以一个
  `.txt` 同时带 `base64` 时得到的是 400 `ORG_GRAPH_PARSE_UNSUPPORTED`「…收到扩展名：txt」，
  而不是「用 base64 覆盖文本」
- 校验顺序是契约：先 `fileName` → 再「base64 与 content 至少有一个」→ 最后才解码。
  `{fileName:"e.xlsx", base64:"!"}` 这种「字符串为真值但解码得零字节」的输入落 400
  `ORG_GRAPH_PARSE_EMPTY`，**不是** `PARSE_CONTENT_REQUIRED`
- `fileName:"   "`（纯空白串）是**真值** → 走正常解析而不是 400，扩展名判定为「无扩展名」
- `format` 恒为 `"text"`（文本通道）或由适配器给出（二进制通道）；`sheets` 在文本通道下
  是 `null` 而**不是空数组**（键仍存在）
- `maxChars` = 190000，超出部分截断并置 `truncated:true`，但 `totalLength` 报的是**截断前**的
  长度；`preview` 是 `text` 的前 **300** 字符。**`xlsx` / `xls` 永不截断**——ID 直连建树零 LLM
  需要全量行，截断既丢行又会把末行切在引号中间，导致整段 CSV 作废
- `sheets` 只在二进制表格通道出现，每项 `{name, headers, rows, data, dataTruncated}`：
  `rows` 是全量行数，`data` 最多 2000 行（`TABULAR_SHEET_MAX_ROWS`）、单格最多 500 字符
  （`TABULAR_CELL_MAX_CHARS`），截断时置 `dataTruncated:true`
- base64 解码复刻 `Buffer.from(x,'base64')` 的**宽松**语义：非法字符静默跳过
  （`java.util.Base64` 会抛异常，那条分支就永远走不到，前端拿到的是 500 而不是 400）

**三条二进制通道**（批次 2D-2 起有默认实现，见 04-integration-guide.md §4）：

| 扩展名 | `format` | 解码器 | `sheets` | 对齐口径 |
| --- | --- | --- | --- | --- |
| `xlsx` | `"xlsx"` | Apache POI + `SheetJsFormat` | 每张表一项 | 与 Node（SheetJS）逐字段一致 |
| `xls` | `"xlsx"` ← 不是笔误 | 同上（BIFF8） | 同上 | 同上 |
| `docx` | `"docx"` | DOM 遍历 `word/document.xml` | `null` | 与 Node（mammoth raw text）逐字段一致 |
| `pdf` | `"pdf"` | PDFBox | `null` | **刻意偏离**：Node 侧恒 500，见下 |

- `xlsx` / `xls` 一张表要出**两种**取值：`sheets[].data` 是 `sheet_to_json(header:1)` 的
  **原始值**，`text` 里的 CSV 是 `cell.w` 的**渲染值**。渲染值由 SheetJS 的 SSF 引擎算出，
  Java 侧用 `core/text/SheetJsFormat`（SSF 逐行移植，9295 行 golden 零差异）而**不是** POI 的
  `DataFormatter`——后者实测有 40.37% 的格子与 SheetJS 不一致（03-parity-testing.md §7）
- `text` 的形状是各表 `'## Sheet: <名>\n' + CSV` 用 `\n\n` 拼接；空表（没有 `!ref`）也照样
  出一段 `## Sheet: <名>`，只是后面什么都没有
- **隐藏行列不跳过**：路由没传 `skipHidden`，所以隐藏的行列照样进 `sheets` 与 `text`
- 二进制通道**不过** `cleanTextContent`：只有文本通道在路由里被预先清洗过。于是 docx 里
  空段落产生的连续四个 `\n` 会原样留在响应里（Node 同）
- 解码失败（截断的 ZIP、非 PDF 字节）→ 500 `ORG_GRAPH_ERROR`，与 Node 的裸 `throw` 同口径；
  `message` 是底层库自己的措辞，两侧不逐字对齐
- **pdf 是刻意登记的偏离**：Node 侧 `pdf-parse` 已升到 2.x（导出对象而非函数）而路由仍按
  1.x 调用，任何 pdf 都恒抛 `TypeError` → 500。Java 侧按**设计意图**返回 200 与真实文本；
  扫描件抽不出文本时两侧都落 422 `ORG_GRAPH_PARSE_NO_TEXT`（Java 是解析成功后判空，
  Node 是压根没走到那一步）
- **条件性 501 仍然存在，但只在宿主没引 POI / PDFBox 时**：两个库是 server 模块
  `<optional>true</optional>` 的编译依赖，缺席时对应的 `@Configuration` 整体退避，
  该扩展名返回 501 `ORG_GRAPH_NOT_PORTED`（文案是「**缺少运行期能力**：宿主未注册
  `DocumentTextExtractor` 适配器（POI / PDFBox 缺席）」，走 `NotPorted.capability` 而**不是**
  「尚未移植」那一支——端点本身早已落地）。graph-builder 自带的 fat jar 两个库都在,
  所以开箱即 200；宿主以 starter 方式集成时需自行引入或注册同名 Bean

`POST /document-triage` → `{profile, structure, relevance, plan, recommendation}`（5 键）。

- 请求体 `{asset?, text, sheets?}`；`asset` 同时接受 `?asset=`（`body.asset` 优先，
  其次查询参数，再回落默认资产）
- `profile` = `{chars, lines, emptyLineRatio, garbledRatio, tableLikeRatio, sample}`，
  全是确定性计算，**不走 LLM**；`sample` 是清洗后文本的前若干字符
- `structure` = 每张工作表一条 `{name, headers, rows, match}`，`match` =
  `{score, matchedCount, headerCount, matched[]}`，`matched[]` 每项 `{header, field, nodeType}`。
  **`sheets` 缺失或不是数组时 `structure` 是 `null`**（键仍存在）；单张表形状不对
  （`headers` 不是数组）时该表 `match` 为空匹配而不是整段报错
- `relevance` = `{relevant, confidence, reasons, contentTypes}`，由 LLM 给出；
  LLM 不可用时**fail-open**（按「相关」处理，`reasons` 换成降级文案），
  所以体检不会因为网关抖动而把用户的语料判死。`maxTokens=300`，system 提示词固定
- `plan` = `{blocks, estSeconds, llmCalls}`，纯按 `text.length` 算
- `recommendation` = `{mode, reasons}`；命中 ID 直连表时**追加**第三个键
  `idTree:{sheet}`，`mode` 为 `suggest_tabular`。判定优先级是刻意的：
  `idTree`（含功能ID/菜单ID 外键列，确定性零 LLM）> 通用表格映射 > `extract` > `reject`
- 模板**按需加载**：只有「sheets 非空且某张表的 headers 是非空数组」或「画像没有必然
  reject」时才读模板。于是「模板缺失 + 文档过短」是 200 而不是 500
- 错误：`text` 缺失或 trim 后为空 → 400 `ORG_GRAPH_TRIAGE_EMPTY`「缺少 text 字段（分诊内容为空）」；
  资产不存在 → 404 `ASSET_NOT_FOUND`

`POST /source-model/export` → **裸二进制**（`application/vnd.openxmlformats-…sheet`），
**不套** `{success,data}` 壳，前端直接当文件流下载。响应头是契约的一半：

| 响应头 | 值 |
| --- | --- |
| `Content-Type` | `application/vnd.openxmlformats-officedocument.spreadsheetml.sheet` |
| `Content-Disposition` | `attachment; filename*=UTF-8''<encodeURIComponent(fileName)>`（中文文件名走百分号编码，如 `导出名.xlsx` → `%E5%AF%BC%E5%87%BA%E5%90%8D.xlsx`） |
| `Content-Length` | 实际字节数。**注定与 Node 不同**：xlsx 是 zip，压缩器实现不同，对拍口径是「读回 AOA 逐格相同」而不是逐字节相同 |
| `X-Source-Scope` | 实际生效的作用域：`draft` / `graph-backfill` / 版本名。请求显式带 `model` 时用**请求里的** `scope` 原值（缺省 `draft`），不是解析出的作用域 |
| `X-Source-Digest` | `encodeURIComponent(model.canonicalDigest)`；表头为空时是**空串** |

- 请求体 `{asset?, scope?, version?, model?, fileName?, sheetName?}`；`asset` 口径同上
- 模型来源三选一，顺序不可换：请求显式带 `model`（前端刚编辑完、还没落盘）→ 按 `scope`
  读草稿或版本快照 → 都没有时按草稿图谱反推（`graph-backfill`，**不落盘**）
- `scope:"version"` 下**只查快照文件、不查 manifest**：manifest 里根本没有的版本名
  （如 `org-graph-v9`）得到的是 404 `SOURCE_MODEL_NOT_FOUND` 而**不是** `VERSION_NOT_FOUND`；
  版本名合法性校验发生在查文件**之前**，`../evil` 先被 400 `VERSION_INVALID` 拦下
- 模板不可用时**不报错**，退回默认扩展列（空表）——导出的首要目标是原样还原业务列
- xlsx 写出走 `XlsxWriter` SPI，默认实现是零依赖的 `SimpleXlsxWriter`（纯 JDK），
  所以这个端点**不依赖 POI 也是可用的 200**；宿主注册自己的 `XlsxWriter` Bean 即覆盖
- 错误：资产不存在 → 404 `ASSET_NOT_FOUND`；三条来源都拿不到模型 → 404
  `ORG_GRAPH_SOURCE_MODEL_NOT_FOUND`「该资产尚无源模型，请先导入源表」

### 2.7 部署

| 方法 | 路径 | 状态 | 批次 |
| --- | --- | --- | --- |
| GET | `/api/org-graph/deploy-targets` | ✅ | P2（批次 2C-1） |
| GET | `/api/org-graph/deploy-preview` | ✅ | P2（批次 2C-2c） |
| POST | `/api/org-graph/deploy-graph` | ✅ | P2（批次 2C-2c） |
| GET | `/api/org-graph/deploy-progress` | ✅ | P2（批次 2C-1） |

#### 2.7.1 `GET /deploy-targets`

前端「同步到图库」弹窗的目标选择器数据源。**无参数、无错误出口，永远 200**。

响应 `{success:true,data:{targets:[…]}}`，`targets` 恒为两条、顺序固定：

| 字段 | 取值 |
| --- | --- |
| `id` | `remote` / `hg-remote` |
| `label` | `远程 Neo4j` / `远程 HugeGraph + Milvus` |
| `backend` | `neo4j` / `hugegraph` |
| `vector` | `neo4j-native` / `milvus` |
| `available` | 连接信息是否就绪（判定口径见下） |

`available` 的判定（`DeployTargets.targetFromEnv`，与 Node 的 `tools/graph-deployer.js` 同源）：

- **直连 URL 优先**：`NEO4J_DEPLOY_URL` / `HUGEGRAPH_DEPLOY_URL` + `MILVUS_URL`；取值时 trim
  首尾空白并去掉尾部斜杠（`http://hg:8080/` → `http://hg:8080`）
- 未配直连时**回落到 SSH 隧道监听地址**：只要配了对应的 `*_SSH_HOST`（trim 后非空）就算可用，
  地址是 `bolt://127.0.0.1:<listenPort>` / `http://127.0.0.1:<listenPort>`；
  `*_SSH_LISTEN_PORT` 缺失、为 `0` 或非数字时回落默认 **17687 / 18080 / 19531**
- `hg-remote` 要求 HugeGraph 与 Milvus **两侧都解析得出地址**，缺一即 `available:false`
- 本端点**不含任何凭据**。`targetFromEnv` 的完整结果（含 `uri` / `user` / `password` /
  `vector.token`）只在服务端内部流转，不出 HTTP 面

> `available:true` 只表示「配置就绪」，**不代表连得上**。真正建连发生在
> `POST /deploy-graph`：未配直连 URL 时由 SSH 隧道（Apache MINA SSHD 2.13.2，SPI + 条件装配，
> 照 `DocumentTextExtractor` 的模式）在部署前建好，隧道失败按 502 明确报错、不静默降级
> （错误码见 §2.7.4）。配置项与环境变量对照见 `04-integration-guide.md` §7。
>
> **`remote` 通道解析出的 `bolt://127.0.0.1:<listenPort>` 会在驱动层被重写成
> `http://127.0.0.1:7474`**（批次 2C-2b-2b：Java 侧走 Neo4j 的 HTTP tx 端点而不是 Bolt，
> 见 §2.2 选型）。因此 `NEO4J_SSH_FORWARD_PORT` 必须配 **7474**——本端点的响应形状与
> `available` 判定**完全不受影响**（它只看配置能否解析出地址），受影响的是随后能不能真连上。

#### 2.7.2 `GET /deploy-progress`

| 参数 | 必填 | 说明 |
| --- | --- | --- |
| `asset` | ✅ | 资产 id。缺失或空串 → 400；**纯空白（`?asset=%20%20`）是真值**，照常 200 并原样回显 |
| `deployId` | ➖ | 部署作业 id。带上则精确取；不带则取该资产下 `startedAt` 最大的一条 |

- 查不到记录 → **200** `{status:"idle",asset,deployId}`：「没有进行中的部署」是正常状态，
  刻意不给 404
- 命中时返回部署作业记录（写路径见 §2.7.4，批次 2C-2c 已落地）：
  `{deployId,asset,version,graphId,status,startedAt,updatedAt,embedding,targets,error}`，
  `status ∈ running|done|failed`，收尾后追加 `durationMs`；
  `targets[id] = {status,backend,phase,steps[],data?,error?,summary?}`，
  `steps[]` 按后端固定顺序渲染（`pending → running → done|failed`）。⚠ **上游 commit `f07499e` 之后
  `hugegraph` 在 `prune` 与 `closure` 之间多一个 `reconcile` 阶段**（校准向量库标量）：
  `DEPLOY_STEP_PLAN.hugegraph` = `diff, connecting, schema, cleaning, vertices, edges, vectors,
  prune, reconcile, closure`（**增量 10 步**），`DEPLOY_STEP_PLAN.neo4j` = `diff, connecting,
  cleaning, indexing, vectors, vectorIndex, tree, sceneMeta, reconcile, closure`（**增量 10 步**）；
  `mode=full` 时两边都**滤掉 `diff` 与 `reconcile`**（全量路径不会发射这两个阶段）⇒ 8 / 8 步。
  **键序即前端渲染顺序，不可调整**；
  缺项会被当作未知阶段追加到末尾
- `vectors` 只表示**向量内容写入**；Neo4j 的场景文本引用 / 标题校准已移到独立的 `reconcile` 阶段。
  增量下 `vectors` 写入集按 `needEmbeddingKeys`（added ∪ textChanged）裁剪，无需重算时不发批次事件，
  前端显示「已跳过」而不是「已完成」
- `embedding` 事件带 `materials`（全量素材数）与 `pending/requested/cacheHits`：`pending` 是本轮
  真正需要重算的条数（= `total`），`requested` 是实际发往 embedding 服务的条数，
  `cacheHits = pending - requested`；增量的 `vectors` 汇总事件额外带 `written`（真正 upsert 的行数）
- **进度表是进程内存**（`DeployProgressRegistry`），进程重启即失；多副本部署时必须由网关把
  同一 `deployId` 的轮询粘到同一实例，否则轮询会随机拿到 `idle`
- 返回的是**同一个对象引用**而非快照：后台部署线程边跑边改，轮询读到的就是当下的中间态
- 前缀匹配带冒号（`assetId + ':'`），所以 `asset-a` 的记录不会被 `asset-ab` 查到
- 错误：`asset` 缺失 / 空串 → 400 `ORG_GRAPH_ASSET_REQUIRED`「缺少 asset 参数」

#### 2.7.3 `GET /deploy-preview`（批次 2C-2c）

增量预演：只算差异、不写库。前端据此展示「本次会写多少、能省多少」，由人决定用哪种模式。

| 参数 | 必填 | 说明 |
| --- | --- | --- |
| `asset` | ➖ | 资产 id，缺失回落默认资产（与其余端点同一口径） |
| `version` | ➖ | 版本名，留空回落 `manifest.active_version` |
| `targets` | ➖ | 逗号分隔，逐项 trim 后丢弃空项；留空或空串回落 `remote,hg-remote` |

响应 `{success:true,data:{asset,version,activeVersion,targets,note}}`（键序固定）。
`targets[id]` 有两种形状：

| 情况 | 形状 |
| --- | --- |
| 读到服务器基线 | `{baseline:"服务器实际数据", deployedAt?, lastMode?, diff, hints[], manifest, content}` |
| 读不到（库为空 / 连接失败 / 目标未配置） | `{baseline:null, hint, diff:null}` |

- `deployedAt` / `lastMode` 取自 `manifest.deployedVersions[id]`，没有过部署记录时这两个键不出现
- `diff` 三块：`nodes` / `edges` / `vectors`。计数键 `total,added,changed,removed,unchanged`，
  `nodes` 另有 `idDrifted,changeRate,idDriftRate`；
  比率是 0–1 的小数（`0.75` 而不是 `75%`），`hints[]` 才是给人看的百分比文案
- ⚠ **`vectors` 的计数键自上游 commit `f07499e` 起变多**（键序固定，**不可调整**）：
  `total, added, changed, textChanged, metaChanged, removed, unchanged, pending,
  rewriteAll, rewriteReason, needEmbedding, changeRate`。
  向量差异从 `changed` 一态拆成 **`added` / `textChanged` / `metaChanged` / `unchanged` 四态**，
  而 `changed` **保留旧口径**（= `textChanged + metaChanged`）以免老调用方与前端字段同步改。
  ⚠ **`needEmbedding` 只统计「必须调用 embedding」的部分 = `added + textChanged`**：
  `metaChanged` **复用已有向量**、只补写标量（由 hugegraph 序列的 `reconcile` 阶段处理）⇒ 不计入。
  `rewriteAll`（缺省 `false`）/ `rewriteReason`（缺省 `null`）由编排层按**部署清单指纹**覆写，
  reason 码见下表；`diff.vectors` 明细侧另有 `pendingKeys[]`（编排层默认的写入集合 =
  `added ∪ textChanged ∪ metaChanged`），明细键序是 `added, changed, textChanged, metaChanged,
  removed, unchanged, pendingKeys, rewriteAll, rewriteReason`
- **`hints[]` 的向量行同步改文案**（`describeImpact`）：从「新增 X · 变更 Y · 删除 W」改成
  **`向量：新增 X · 改文案 Y · 改元数据 Z · 删除 W（共 N）`**；`rewriteAll` 为真时**另起一行**
  `向量全量重写 N 条：<REWRITE_REASON_TEXT>`（`needEmbedding == 0` 时那行仍是
  `向量全部可复用，无需调用 embedding`）。⚠ 这些是**逐字进响应体**的中文运维串
- **顶点 id 漂移**（`idDrifted`）单独提示：通常是节点在层级间移动（如分类改叶子），
  增量会删旧顶点再重建，比例很高时建议改走全量
- **预演不校验目标可用性**：未知 target id 照常出现在 `targets` 里，只是基线为 `null`
  （Node 侧同一行为，刻意不做 400）
- `note` 逐字写明「增量与全量都由你显式选择；系统不会自动切换」——**没有**「变更率超阈值
  自动回落全量」这类隐式降级
- **`manifest`（上游 commit `f07499e` 新增，键序紧跟 `hints`、在 `content` 之前）= 部署清单的
  「向量要不要整表重写」预判**。键序固定 **`source, embeddingKey, model, dim[, rewriteAll,
  rewriteReason]`**：`source ∈ graph|file|missing`（L2 图库 `DeployMeta` 优先、L1 本地 JSON 兜底、
  都没有是 `missing`）；`embeddingKey` / `model` / `dim` 是**本轮**的模型指纹
  （`embeddingFingerprint(embeddingStatus())`）；`rewriteAll` / `rewriteReason` **只在读到清单时出现**
  （`source != "missing"`）——只有「确实读到清单且指纹不同」才提示整表重写，避免本地清单缺失造成误报。
  ⚠ **预演阶段没有目标库连接，只能读 L1**（`previewManifestPath()`）。
  ⚠ **读不到时整个 `manifest` 键是 `null`**（`NullNode`），读取抛异常只记一条 warn
  （`预演：部署清单读取失败，本次跳过向量重写提示`）——**预演绝不因此 500**。
  `rewriteReason` 的取值（`decideVectorRewrite` 的 reason 码矩阵）：
  `manifest_parse_error` / `manifest_version_unsupported` / `manifest_key_mismatch` /
  `manifest_embedding_missing` / `manifest_counts_invalid:<field>` / `manifest_missing` /
  `manifest_invalid` / `embedding_changed` / `baseline_untrusted` / `no_manifest` /
  `baseline_count_mismatch:<field>` / `baseline_counts_unavailable`；判不出问题时是 `null`。
  ⚠ **清单只记「业务关系」的边数**（层级边 + `same_as` + `confusable_with`，上游 commit `e8b640e`）：
  此前基线回读把 `FunctionNode → Scene` 的 `HAS_SCENE` 锚定边也算进去 ⇒ **只要图里有场景，
  回读边数必然多于清单** ⇒ 每轮判 `baseline_count_mismatch:edges`、增量**永久**降级全量
- **`content`（上游 commit `7b1d6c1` 新增；键序原为紧跟 `hints`，`f07499e` 之后紧跟 `manifest`）
  = 增量预演的「内容体检」**。
  `diff` 只比**文档语义**，看不到库里的标题 / Scene 字段 / SceneText 文本 / `HAS_SCENE` 端点
  是否已经漂了；`content` 补的就是这一层。期望侧由 `DeployService.buildPreviewContent` 按
  **真实落库口径**构造（`buildTreeRows` + `buildSceneRows` + `collectSceneMaterials` →
  `buildVectorRowsWithAnchors`；素材的 `embedding` 置成空数组只为复用同一套 id 规则，
  **不触发向量化**），实际侧是 `readServerBaseline` 新增的 `raw`
  （`{vertices, edges, sceneTexts, scenes}`，**不参与 diff**）。形状：
  `{ok, titles, scenes, texts, hasSceneAnchor, failures[], samples[]}`——
  `titles` = `{ok, failures[], samples:{node,scene}}`，`scenes` = `{ok, failures[], samples, fields}`
  （`fields[<字段>] = {mismatch, missing}`），`texts` / `hasSceneAnchor` =
  `{ok, failures[], mismatch, missing[, extra], samples[]}`。失败文案是**面向运维的中文串**、
  逐字进响应体（`Scene.scene_type 不一致=2（含缺失场景 2）`、
  `SceneText.text 不一致=1，缺失=0，多余=0`、`HAS_SCENE 边缺失=1`）
- `content` **只在「读到基线」那一支出现**，而且要「基线 `raw` + 内容期望」两侧都在；
  期望构建失败只记一条 warn（`预演：目标版本内容期望构建失败，本次跳过内容体检`）并落 `null`
  ——**预演绝不因为体检算不出来而 500**。场景字段白名单按目标分：`remote`（Neo4j）比
  `scene_type, scene_index, leaf_ref, leaf_key`，`hg-remote` 与其余 id 比前三个
  （HugeGraph 没有 `leaf_key`）。⚠ 体检结果**不阻断**：`CLOSURE_CONTENT_STRICT` 只管
  **真部署**的闭合校验，预演永远如实报偏差（`ok:false` 也照样 200）
- 服务器基线走 `ServerBaselineReader`：`hg-remote` 打 4 次 Gremlin（`FunctionNode` /
  边 / `SceneText` / `Scene`），**读失败或库为空一律返回「无基线」，绝不中断请求**
- **Neo4j 通道（`targets=remote`）的基线回读**（批次 2C-2b-2b 已接通）：先 `ensureNeo4jTunnel`
  拿隧道地址并覆盖 `target.uri`，再调 `Neo4jBackend.readGraphState({uri,user,password,graphId})`
  分页读回 `{nodes, edges, sceneTexts, scenes}`；`nodes` 为空即「无基线」，否则与 `hg-remote`
  **共用** `GraphServerBaseline.documentFromHugeGraph` 还原出「文档 + 素材」再算 diff。
  「读失败」与「读到空」在响应面上**逐字节相同**（golden 的 `previewRemoteBaselineFails` 与
  `previewRemoteBaselineEmpty` 两条即是），读到数据的那条也已真跑通
  （golden 键名 `previewRemoteBaselineOk_DEFERRED_2C2b2b` 里的后缀是历史痕迹，见
  `03-parity-testing.md` §7 #120）
- 错误：资产不存在 → 404 `ORG_GRAPH_ASSET_NOT_FOUND`；无已发布版本 → 404
  `ORG_GRAPH_NO_PUBLISHED_VERSION`；版本名不在 manifest → 404 `ORG_GRAPH_VERSION_NOT_FOUND`；
  版本条目在但文件丢了 → 500 `ORG_GRAPH_VERSION_FILE_MISSING`（**仅竞态可达**，见下）

> `ORG_GRAPH_VERSION_FILE_MISSING` 为什么是 500 而不是 404：启动时的 `reconcileManifests()`
> 会把「文件缺失的版本」从 manifest 里剔掉，所以正常路径只会撞到 404
> `ORG_GRAPH_VERSION_NOT_FOUND`。只有「校准之后文件才消失」这个竞态能走到 500——
> 对拍语料里靠手工把版本塞回 manifest 复现（`deployVersionFileMissing` /
> `previewVersionFileMissing` 两条）。

#### 2.7.4 `POST /deploy-graph`（批次 2C-2c）

一键同步部署到远程图库（发布版本 → 树结构 + 场景向量一体导入）。

请求体 `{asset, version, mode, targets}`，`?asset=` 作兜底（`body.asset` 优先）。

| 字段 | 取值 |
| --- | --- |
| `asset` | 资产 id，缺失回落默认资产 |
| `version` | 版本名，留空回落 `manifest.active_version` |
| `mode` | `full`（默认）/ `incremental`；**大小写不敏感、前后空白会被 trim**（`" INCREMENTAL "` 合法） |
| `targets` | 字符串数组；留空回落 `remote,hg-remote`；**非数组（如字符串 `"remote"`）按缺失处理**，同样回落默认两个 |

**异步执行**：立即 200，不等待部署完成。响应 data 键序固定：
`{status:"started", deployId, asset, version, graphId, targets, mode, baselines}`。

- `deployId` = `deploy-<Date.now().toString(36)>-<Math.random().toString(36).slice(2,6)>`
- `graphId` = `SCENE_VECTOR_GRAPH_ID`（trim 后）|| `assetId`——**不是**文档里的 `graphId` 字段
- `baselines[id]`：增量模式下**逐目标恒为「服务器实际数据」**（读不到基线不再记 `null`，
  而是整个请求 409，见下表）；全量模式恒为 `{}`
- 前端拿 `deployId` 轮询 `GET /deploy-progress`（§2.7.2）

校验顺序即错误优先级（改一步就会让错误码错位）：
**资产 → manifest → 版本名 → 版本条目 → 版本文件 → mode → targets → 目标可用性 → 隧道
→ 增量基线**。最后一步自上游 commit `2762ce2` 起存在，且**排在 `deployId` 生成之前**
⇒ 409 的那些用例里 `randomCalls` 恒为 0，响应体也不含 `deployId`。

| 错误码 | HTTP | 触发条件 |
| --- | --- | --- |
| `ORG_GRAPH_ASSET_NOT_FOUND` | 404 | 资产不在注册表 |
| `ORG_GRAPH_NO_PUBLISHED_VERSION` | 404 | manifest 里没有已发布版本 |
| `ORG_GRAPH_VERSION_NOT_FOUND` | 404 | 版本名不在 manifest（含被启动校准剔掉的） |
| `ORG_GRAPH_VERSION_FILE_MISSING` | 500 | 版本条目在但文件丢了（仅竞态可达，见 §2.7.3） |
| `ORG_GRAPH_DEPLOY_MODE_INVALID` | 400 | `mode` 不是 `full` / `incremental`（「mode 只能是 full 或 incremental」） |
| `ORG_GRAPH_DEPLOY_TARGETS_REQUIRED` | 400 | `targets` 是空数组，或逐项 trim 后一个都不剩 |
| `ORG_GRAPH_DEPLOY_NO_TARGET` | 400 | 所选目标全都解析不出连接地址 |
| `ORG_GRAPH_DEPLOY_TUNNEL_FAILED` | 502 | Neo4j SSH 隧道建立失败 |
| `ORG_GRAPH_DEPLOY_HUGEGRAPH_TUNNEL_FAILED` | 502 | HugeGraph SSH 隧道建立失败 |
| `ORG_GRAPH_DEPLOY_MILVUS_TUNNEL_FAILED` | 502 | Milvus SSH 隧道建立失败 |
| `ORG_GRAPH_DEPLOY_BASELINE_UNAVAILABLE` | **409** | **增量**模式下有任一目标读不到基线（上游 commit `2762ce2` 新增） |

三条隧道错误的文案是 `SSH 隧道建立失败: <原因>`（各通道前缀不同），**不静默降级**：
配了 `*_SSH_HOST` 却没配认证就是 502，而不是悄悄改走直连。

> ⚠ **增量不再静默降级为全量**（`ORG_GRAPH_DEPLOY_BASELINE_UNAVAILABLE`，409）。
> 旧口径是「读不到基线就把 `baselines[id]` 记成 `null`，随后按全量执行」——而全量会**清空整图重写**，
> 与用户选的 `incremental` 相悖，且失败原因（库空 / 连接不通）在响应里完全看不出来。
> 现在只要有一个目标缺基线就**整个请求失败**，文案逐字是
> `增量同步缺少基线，已中止（不会自动降级为全量）：<id>：<原因>；<id>：<原因>。请先修复连接后重试，或显式改用全量模式。`
> 逐目标明细用中文分号 `；` 连接，`<原因>` 有两种：读到空壳（`got` 为空或没有 `document`）是
> `服务器上读不到该 graph_id 的数据`；回读抛异常则是**异常自己的 message**（如 `Gremlin 查询失败`）。
> ⇒ **多个目标都缺基线时全部列出**，不是遇到第一个就返回。全量模式不受影响。
>
> **前端与网关的处理**：409 不是「重试就好」的临时错误，需要人介入（修连接或改选全量）；
> 别把它并进「按 5xx 回退 Node」的兜底里。回读抛异常时后端另有一条
> `error 增量基线读取失败` 日志，带 `{asset, version, target, error, stack}`，按 `X-Request-Id` 可关联。

写副作用（都在部署作业收敛之后、同一把 per-asset 文件锁里）：

- `manifest.deployedVersions[targetId] = {version, deployId, graphId, mode, at}`——
  **只写 `status == "ok"` 的目标**；已存在的键保持原位（不重排）
- `manifest.auditLog` 追加一条 `deploy_graph`：
  `{at, action, deployId, version, graphId, targets, mode, backends, vectorProviders, results}`
- 审计写入失败只记日志、**不影响部署结果**（Node 侧同一取舍）

> **两条通道均已可用**（Neo4j 写入主体随批次 2C-2b-2b 落地）：`targets:["remote"]` 走
> `Neo4jBackend.deployDocument`，进度表的步骤计划是
> `diff → connecting → cleaning → indexing → vectors → vectorIndex → tree → sceneMeta → reconcile → closure`
> （`DEPLOY_STEP_PLAN.neo4j`，增量十步，与 HugeGraph 的十步**不同序**）；`targets:["hg-remote"]` 走
> `HugeGraphBackend`，步骤计划是
> `diff → connecting → schema → cleaning → vertices → edges → vectors → prune → reconcile → closure`
> （前端标签「场景文本引用校准 / 校准向量库标量」；`mode=full` 时两个后端的 `diff` 与 `reconcile`
> 都不列出。Neo4j 的 `reconcile` 只校准 SceneText 的 `leaf_ref/scene_ref/title` 且仅增量发射；
> HugeGraph 的 `reconcile` 干的是「库内 Milvus 标量 vs 本轮期望标量」的逐 pk 补写，
> 灰度键 `CLOSURE_VECTOR_SCALARS`）。任一路失败仍是 POST 200 `started`，失败体现在进度表的
> `targets[id].status = "failed"` 与审计的 `results` 里，`deployedVersions` 不写它——
> **不静默降级**。
>
> **Neo4j 走的是 HTTP tx 端点，不是 Bolt**（§2.2 既定选型，不引 `neo4j-driver`）：
> 连接串 `bolt://host:7687` 会被 `Neo4jHttpDriver` 重写成 `http://host:7474`
> （`+s` / `+ssc` → `https`），库名取 `NEO4J_DEPLOY_DATABASE`（缺省 `neo4j`）。
> **因此 SSH 隧道的 `NEO4J_SSH_FORWARD_PORT` 必须配 7474**，否则隧道建好了也连不上
> （见 `04-integration-guide.md` §7）。宿主要保留 Bolt，注入自己的 `Neo4jDriver.Factory`
> 或 `GraphBackends.registerBackend("neo4j", 自定义实现)` 整体换掉后端。

契约测试：`server/service/SshTunnelsTest`（隧道三通道）、
`server/service/DeployProgressStateMachineTest`（进度状态机）、
`server/service/DeployRoutesEndpointTest`（43 个路由场景，**43 全跑，无延期**）、
`server/service/ServerBaselineReaderTest`（基线回读四态 + `remote` 通道三态）；
写入主体与语句序列另见 `core/backend/Neo4jBackendDeployTest`（42 例）与
`core/backend/HugeGraphBackendTest`（27 例）；上游 commit `f07499e` 新增的四个内核模块
（`ContentHash` / `ClosureHash` / `DeployManifest` / `VectorClosure`）另有
`core/backend/IncrementalClosureHardeningTest`（**21 例**，与上游
`tests/incremental-closure-hardening.test.js` 的 21 个 `test()` **1:1 对位**）。

### 2.8 其他

| 方法 | 路径 | 状态 | 备注 |
| --- | --- | --- | --- |
| GET | `/healthz`、`/api/health` | ✅ | 裸响应，**恒三键** `{ok,service,time}`，**键序即契约**。⚠ 批次 3A-2 起的「`MODEL_MODE=offline` 追加 `models = OfflineModel.describe()`（四键，`models` 是 `{mode,source,problems,chat,embedding}`）」已随内置离线信封模块**整体删除**——`server.js:82` 那个分支在 Java 侧不再有对应实现，`HealthController` 回到无参构造。非法 / 未知的环境变量现在不起任何作用（Spring 忽略未知属性），公网模式响应逐字节未变（台账 #147 保留为历史记录；探针与巡检脚本的改法见 `04-integration-guide.md` §8 的 ⑩e） |
| POST | `/api/graph-builder/tools/node-review` | ✅ | 逐节点 / 逐边 AI 字段审核（批次 **3E-1**）。**专有外壳**：成功 `{items,generatedAt}`、失败裸 `{error:"一句话"}`，**不套** `{success,data}`、**没有** `error.code`。`Content-Type` 显式带 `charset=utf-8`（Node 的 `sendJSON` 写死，Spring 默认不带）。状态码 **400**（请求体不是合法 JSON / `String(element.id \|\| '')` 为空）、**404**（`assetId` 非空但资产不存在，走 Node 的 `e.statusCode \|\| 404`）、**502**（模型调用失败 `AI 审核服务调用失败：<message>`，或回包剥壳后解析不出 JSON `AI 审核结果解析失败`）；**没有 500 兜底**。⚠ **两处刻意不调模型**：`fieldLines` 为空时直接 200 + 空 `items`（`data` 只有 `raw`、或压根没有可审核字段）。⚠ **请求体无大小上限**：`BodyLimitFilter` 只拦 `/api/org-graph/`，Node 侧的本地 `parseBody` 也没有上限 ⇒ 两侧一致，网关要限流得自己加。⚠ **请求体恒按 UTF-8 读字节**，不看 `Content-Type` 的 charset（控制器直接读 `getInputStream()`，不用 `@RequestBody String`） |
| ANY | `/api/vector-qa/**` | ✅ | **19 个端点全部实现**（批次 **V7**）⇒ 这一条原来的「不移植」已翻案。⚠ 404 是 `VECTOR_QA_NOT_FOUND`（**不是** `ORG_GRAPH_ROUTE_NOT_FOUND`）、响应壳与 `/api/org-graph/*` 有三处不同、OPTIONS 在匹配路由**之前**就 204 + 三条 CORS 头（⚠ 批次 **V8d**：这一发由 `VectorQaOptionsFilter` 在**进 `DispatcherServlet` 之前**答，Spring 自己的 `OPTIONS` 默认处理与 CORS 层都轮不到） ⇒ 详见 §7 与 `04-integration-guide.md` §5.3。⚠ **那个 404 壳有前提**：`VECTOR_QA_NOT_FOUND` 是 router **自己**答的，只有在 **Spring 的注册路径正确**时才轮得到它——批次 **V8c** 之前方法级 `@RequestMapping` 写了绝对前缀、与类级**拼接**成双前缀 ⇒ 19 个端点在真机上**全部** 404 `ORG_GRAPH_ROUTE_NOT_FOUND`（台账 **#276**）。✅ 原有那条已知分歧（浏览器的**真预检**带 `Origin` 时 Java 侧是 **403**，台账 **#277**）**已由 V8d 关闭**：同一个 Filter 在 CORS 层之前答，真预检也是 **204 + 三条头**（台账 **#279**） |
| ANY | 未匹配的 `/api/org-graph/**` | ✅ | 404 `ORG_GRAPH_ROUTE_NOT_FOUND` |

**统计**：Node 侧 `/api/org-graph/*` 共 51 个（方法, 路径）组合（不含 `/builder-agent/**`
通配代理），Java 版现实现 **48 个**（批次 3D-3 交付 `POST /extract` 之后
**无条件 501 归零**；台账 **#298** 移除 `/generate`，本轮再下线 `/audit` 与 `/eval-dataset`，
原为 51 个）。**批次 3E-2 又多实现 1 个** SSE 审核流（已计入 48 个）；台账 **#297** 把它从
`builder-agent/**` 前缀挪到 `/api/org-graph/audit-stream`，并**移除**整个对话建图前缀
（Node 侧的 `proxyBuilderAgent` 与 Python `graph-builder-agent` 不再有对应物）。
因此 `/api/org-graph/` 前缀**可以整体一次性切到 Java 版**，不再需要 D2 组的分流规则。
**批次 3E-1 交付 `POST /api/graph-builder/tools/node-review` 之后，全工程无条件 501 归零**
（它不在这个前缀里，所以「整前缀切换」在 3D-3 就已成立，3E-1 影响的是 §6 的 **D 组**）。
批次 2D-2 之后**条件性 501 归零**：`/parse-document` 的三条二进制通道都有默认实现，
只有宿主主动排除了 POI / PDFBox 时才会退回 501（见 §2.6 与 04-integration-guide.md §4）。
批次 2C-1 把部署的**只读半边**（`/deploy-targets`、`/deploy-progress`）落地；
批次 2C-2a 交付了这两条写端点的**下层依赖**（向量库 `core/vector/*` + 语义向量化
`core/embedding/*`），批次 2C-2b-1 再补上 **HugeGraph 协议层**（`core/backend/HugeGraphClient`
REST/Gremlin 客户端 + `HugeGraphSchema` 演进），批次 2C-2b-2a 再补上**图后端主体**
（`HugeGraphBackend.deployDocument` 全流程 + `GraphBackends` 注册表 + `Neo4jBackend` 的
Cypher 常量层；golden 230 → 263 用例，九段 A–I，G 段的 `defer` 已撤销）。
**批次 2C-2c 交付部署的写半边**：`/deploy-preview` 与 `/deploy-graph` 落地，
无条件 501 出口 9 → **7**，`/api/org-graph/*` 的部署四件套全部就位。
**批次 2C-2b-2b 收尾 Phase 2**：`Neo4jBackend` 写入主体 + `Neo4jDriver` SPI +
`Neo4jHttpDriver` 默认实现，`remote` 通道从「明确失败」变成「与 `hg-remote` 能力对等」，
`ServerBaselineReader` 的 Neo4j 基线回读一并接通；端点数与 501 出口**不变**（零新增端点），
golden 263 → **305** 用例（I-2 段 `neo4jDeploy` 42 条），全仓显式 `defer` **清零**
（累计 **852** 用例；对拍语料见 `03-parity-testing.md` §3.12 / §3.13）。
`/api/graph-builder/tools/node-review` 不在这 48 个里，~~仍是 ⬜ P3~~
**已随批次 3E-1 交付**（全工程无条件 501 归零；台账 #298 后端点计数为 **50**，本轮下线
`/audit` 与 `/eval-dataset` 后为 **48**）。

**批次 3A（Phase 3 开工）零新增端点**，端点数与 501 出口**均不变**（仍 44 / 7），
但那 7 条 501 出口的**公共地基已经铺完**：离线模型适配层（`core/llm/offline/*`，
内网 ccbNewClient 信封协议）+ LLM 路由注册表（`core/llm/LlmRoutes`）+ env 驱动的默认客户端
（`core/llm/RoutedLlmClient`，公网 / 自定义网关 / 离线三种模式一个入口）。⚠ 第三种已删除，现两种。
3B–3E 的每个端点都经 `LlmClient` 出网，**契约面不变**：宿主既可以配
`graph-builder.llm.apiKey` 走 `OpenAiCompatibleLlmClient`，也可以只给环境变量走
`RoutedLlmClient`，还可以给 `MODEL_MODE=offline` 让它自动切到信封通道——
三条路径的对外契约都是 `LlmClient`，端点层不感知差别（见 `04-integration-guide.md` §3）。
累计 **968** 用例（对拍语料另见 `03-parity-testing.md` §3.14）。

**批次 3A-2（3A 装配面与出口层收尾）新增端点 0 个**，端点数与 501 出口仍为 **44 / 7**，
但**改到了一个已交付端点的响应壳**：`GET /healthz` 与 `GET /api/health` 在
`MODEL_MODE=offline` 下现在会多返回一个 `models` 键（对齐 `server.js:82`，见 §2.8）。
公网模式（默认）下这两个端点的响应**逐字节未变**，所以对现有探针是纯增量、不破坏兼容。

其余三处改的不是契约面，而是「契约面能不能真被用起来」：内置离线配置随 jar 发布
（第三级来源 `ClasspathOfflineConfigStore`）、`application.yml` 补齐 3A 的 5 个 env 绑定与
12 个 `provider-keys` 键、`llm.offline-debug` 补成真属性（台账 #144–#147）。
对内网部署的影响是「离线通道从开箱不可用变成开箱可用」：此前只配 `MODEL_MODE=offline`
会得到 `problems:["配置文件不存在：…"]` 且两条通道全禁用，**而 `/healthz` 还看不出来**。
`describe()` 自身的形状与键序**未变**（仍是 `{mode, source, problems, chat, embedding}`），
只是 `problems` 现在真的为空、`chat.origin` / `chat.pathname` 真的有值。
累计 **986** 用例（装配自检另见 `03-parity-testing.md` §3.15）。

**批次 SPI 改造（2026-11，新增端点 0 个）**——上面两段关于批次 3A / 3A-2 的内容**回滚了一半**：
内网 ccbNewClient 信封（`core/llm/offline/*` 11 个类、`OfflineEmbeddingClient`、
`ClasspathOfflineConfigStore` 与两份 `offline-model.json`、`offlinemodel-golden.json` 的 287 例、
`MODEL_MODE` / `OFFLINE_MODEL_*` 四个环境变量、`graph-builder.llm.{mode,offline-*}` 五个属性、
`/healthz` 的 `models` 键）整体删除，LLM 路由收口（`LlmRoutes` / `RoutedLlmClient` /
`HttpTransport` SPI）与 `LlmClient` 契约**保留** ⇒ **端点数与 501 出口不变，但 `/healthz` 少了一
个键**，这是本轮唯一的对外契约变化（破坏面就是还在读 `.models.*` 的探针与巡检脚本会**静默失效**：键缺失 ≠ 通道异常，改法见 `04-integration-guide.md` §8 的 ⑩e）。
私有接口改由对接团队注册 Bean 覆盖点（`04-integration-guide.md` §4）；`RoutedLlmClient` 的模式从三种变两种
（公网 / 自定义网关），路由链仍是 `getLLMRoute()` 的四级：自定义网关 → `deepseek-chat` →
`qwen-plus` → 全缺则调用时 503 `LLM_UNAVAILABLE`。

**批次 3B-1（缺口填充 + 确定性实体消解）新增 2 个端点**：`POST /fill-gaps` 与
`POST /resolve-entities` 从无条件 501 变成真实现，端点数 44 → **46**、无条件 501 出口 7 → **5**
（剩 `/generate`、`/extract`、`/extract-progress`、`/audit`、`/eval-dataset`）。
响应契约见 §2.6——两个端点的形状都是 Node 原样（`{document, merges, stats, warnings}` 与
`{document, fills, rejected, warnings, stats}`），**键序即契约**，错误码也全部沿用 Node 的
（`ORG_GRAPH_DOCUMENT_REQUIRED` / `ORG_GRAPH_TEMPLATE_MISSING` / `ORG_GRAPH_LLM_UNAVAILABLE` /
`ASSET_NOT_FOUND`，无新增码）。

对现有前端的影响是纯增量：这两条路径此前恒 501，前端要么走 Node 要么按 501 降级，
切过来之后才开始拿到真实数据。**唯一需要网关注意的**是 `/fill-gaps` 的 503：
未配模型时它是 `ORG_GRAPH_LLM_UNAVAILABLE`（503）而**不是** 501，所以「按 501 回退 Node」
的兜底策略对它不生效（见 §6）。

Phase 3 的这批端点**不写盘**：两个都只把结果回给调用方（`document` 在响应体里），
不动草稿、不动 manifest、不动版本，因此灰度粒度与 `/parse-document` / `/document-triage`
同级（§6 的 B 组）。累计 **1067** 用例（对拍语料另见 `03-parity-testing.md` §3.16）。

**批次 3B-2（图谱审计）新增 1 个端点**：`POST /audit` 从无条件 501 变成真实现，
端点数 46 → **47**、无条件 501 出口 5 → **4**（剩 `/generate`、`/extract`、
`/extract-progress`、`/eval-dataset`）。⚠ **`POST /audit` 已下线**：审核能力现由
`POST /api/org-graph/audit-stream` 提供（内核同一套，见上「审核内核」），
错误码 `ORG_GRAPH_AUDIT_DOC_REQUIRED` 一并删除；本节以下内容仅作历史记录保留。
响应契约见 §2.6——形状是 Node 原样的 4 键
`{deterministic, semantic, stats, llm}`（分治时 `stats` 多 4 键），**键序即契约**；
新增一个错误码 `ORG_GRAPH_AUDIT_DOC_REQUIRED`（400，「缺少图谱文档」），其余沿用 Node 的
（`ORG_GRAPH_TEMPLATE_MISSING` / `ASSET_NOT_FOUND` / `ORG_GRAPH_ERROR`）。

对现有前端的影响是纯增量：这条路径此前恒 501。**唯一需要网关注意的**与 `/fill-gaps`
恰好相反——`/audit` 是 **fail-open**：模型不可用时它仍返回 **200**，只把原因写进
`data.llm`（`未配置 LLM API Key`），所以「按 501/503 回退 Node」的兜底策略对它**完全无效**，
切之前必须确认 Java 侧配了 `LlmClient`（见 §6）。另注意分治路径（`nodes/edges > 1000`）
的模型调用次数是 `批次数 + 1`、并发度 4，大图上的成本放大要先按批次数算一遍。

这个端点同样**不写盘**（findings 只回给调用方，不动草稿、不动 manifest、不动版本），
灰度粒度与 `/fill-gaps` 同级（§6 的 B 组）。累计 **1159** 用例
（对拍语料另见 `03-parity-testing.md` §3.17）。

**批次 3C-1（图谱知识测试集）新增 1 个端点**：`POST /eval-dataset` 从无条件 501 变成真实现，
端点数 47 → **48**、无条件 501 出口 4 → **3**（剩 `/generate`、`/extract`、`/extract-progress`）。
⚠ **`POST /eval-dataset` 已整体下线**：评测数据集功能（`EvalDatasetTools` / `EvalDatasetService`
与全部 `EVAL_*` 错误码、golden、测试）已从工程中移除；本节以下内容仅作历史记录保留。
响应契约见 §2.6——五个动作（`scaffold` / `derive` / `validate` / `save` / `load`）各一种形状，
键序即契约；**新增 10 个 `EVAL_*` 错误码**（与 Node 同码同文案，见 §5），
`validate` 的六类校验错误另用一组**无前缀裸码**。

对现有前端的影响是纯增量：这条路径此前恒 501。三处需要网关与前端注意的：
①**不读 `?asset=`**（唯一一个），资产只能从请求体的 `asset` 来；②`details` 在**顶层**
（`{success:false, error:{code,message}, details}`），只有 `save` 校验未过的那条 422 会带；
③`derive` / `save` 在**空图或无可执行叶子意图**时是 **500** 而不是「200 + 空 case 列表」
——这是照抄的 Node 真实缺陷（§2.6 与 `03-parity-testing.md` §7 #162）。

这个端点**会写盘**，但只写 `<data>/evals/`（不动草稿、不动 manifest、不动版本），
且 Node 侧同样**不过 `withFileLock`**，所以它不属于 A 组的「整组切换」约束；
灰度粒度按 §6 的 B 组处理即可，多实例并发 `save` 是「最后写入者胜」。
累计 **1203** 用例（对拍语料另见 `03-parity-testing.md` §3.18）。

**批次 3C-2（自然语言生成）新增 1 个端点**：`POST /generate` 从无条件 501 变成真实现，
端点数 48 → **49**、无条件 501 出口 3 → **2**（剩 `/extract`、`/extract-progress`）。
⚠ **台账 #298 已把该端点与下述两个错误码整体移除**（「无材料时按需求描述直接生成」功能下线），
本节以下内容仅作历史记录保留，当前契约以 §2.6 的端点表为准。
响应契约见 §2.6——⚠ **这是 `/api/org-graph/*` 里的第二个专有外壳**
`{success, document, validation}`（**不套** `{success,data}`），
新增一个错误码 `ORG_GRAPH_GENERATE_INVALID_JSON`（502，「LLM 生成的 JSON 无法解析，请重试或调整描述」），
其余沿用 Node 的（`ORG_GRAPH_LLM_UNAVAILABLE` / `ORG_GRAPH_GENERATE_DESC_REQUIRED` /
`ASSET_NOT_FOUND` / `ORG_GRAPH_TEMPLATE_MISSING` / `ORG_GRAPH_ERROR` / `LLM_UNAVAILABLE`）。

对现有前端的影响是纯增量：这条路径此前恒 501。**四处需要网关与前端注意的**：
①**`success` 是校验结论不是「请求成功」**——产物不合法时端点仍返回 **200** 且 `success:false`，
**网关不能按 `success` 判活**，只能按 HTTP 状态码；②**四步校验顺序**是
资产 → LLM 路由 → `description` → 模板，所以「既没配模型又没给描述」报 **503** 而不是 400，
「按 501 回退 Node」的兜底策略对它不生效（未配模型是 503），**必须与模型通道同批切**；
③**两条 503 的码不同**：路由缺失是 `ORG_GRAPH_LLM_UNAVAILABLE`（端点自己判），
调用中失败是 `LLM_UNAVAILABLE`（**无** `ORG_GRAPH_` 前缀，客户端抛）；
④模型回**数组**时响应 `document` 是那个数组本身（`[1,2]`），而校验读的是补齐后的空图 ⇒
**200 + `success:false`**，前端不能假设 `document` 一定是对象（`03-parity-testing.md` §7 #171）。

这个端点**不写盘**（产物只回给调用方，不落草稿、不改 manifest、不动版本），
灰度粒度与 `/audit` 同级（§6 的 B 组），但它是 B 组里**唯一必须出网调模型**的。
请求体上限 **1MB**（`/generate` 不在 `LARGE_BODY_PATHS` 白名单里，见 §4），
长描述应在网关侧截断而不是放宽上限。累计 **1233** 用例
（对拍语料另见 `03-parity-testing.md` §3.19）。

**批次 3D-1a（抽取地基）新增 1 个端点**：`GET /extract-progress` 从无条件 501 变成真实现，
端点数 49 → **50**、无条件 501 出口 2 → **1**（只剩 `/extract`，归 3D-3）。
响应契约见 §2.6——形状是 Node 原样的标准外壳 `{success,data}`，
**新增一个错误码** `ORG_GRAPH_PROGRESS_NOT_FOUND`（**404**，「抽取任务不存在或已过期」），
其余无新增码。

这一批**不动前端可见的其它任何契约**：它是 `POST /extract` 的**零模型地基**
（长文分块 / 断点缓存 / jobId 进度表三块），`/extract` 本体要到 3D-3 才落地。
对网关的影响是**一条新约束**：进度表在**进程内存**里（Node 侧同款），
所以 `/extract-progress` **必须与 `/extract` 同切**（§6 的 B5 组），
否则「POST 打到 Java、GET 打到 Node」的组合会让前端轮询**恒得 404**——
这与 `/deploy-progress` 必须跟 `/deploy-graph` 同切是同一类问题（B4 组）。
另外两处容易踩的口径：①**缺 `jobId` 是 404 而不是 400**（与 `/deploy-progress` 相反）；
②`data` 里值为 `undefined` 的键**整个不出现**（不是 `null`），前端解构要给默认值。
累计 **1260** 用例（对拍语料另见 `03-parity-testing.md` §3.20）。

**批次 3D-1b（源模型构建 + 路径前缀建树）新增 0 个端点**：端点数仍 **50**、
无条件 501 出口仍 **1**（`/extract`）。**契约面零变化**——不加错误码、不改响应外壳、
不动 nginx 分组（§6 的 B5 组照旧：`/extract` 与 `/extract-progress` 同切）。

这一批改的是 `POST /extract` 的**第二条地基**：ID 直连走 `SourceModel.fromRows` + `validate`，
路径前缀降级走 `fromPathRows` + `IdTreeMapper.buildDocumentFromPathTree`，
四个函数的唯一调用方都是 `/extract`（归 3D-3）。宿主此刻**看不到任何行为变化**，
但它顺手修掉了 **5 处会让草稿文件字节分叉的内核缺陷**（`03-parity-testing.md` §7 #177–#180、#184），
其中 **#179 是宿主可见的**：`normalize` 的 `pending` 口径原先与 Node 不一致 ⇒
`pendingDigest = sha256(stableStringify(pending))` 分叉 ⇒ 而 `POST /reviews/apply` 用
`pendingDigest` / `canonicalDigest` 判 `sourceChanged` ⇒ **会把已应用的审核项重跑一遍冲突检测**
（前端表现为「明明应用过了又说源变了」）。修正后灰度期两侧的草稿不再无谓 diff。
⚠ 因此**灰度期升级顺序上有个提示**：Java 侧升级后，**升级前落盘的旧草稿**其 `pendingDigest`
会与 Node 算出的不同（这是**修正**，不是回归），第一次 `apply` 可能报一次 `sourceChanged`；
重新 `parse-document` / `save` 一次即自愈。
累计 **1315** 用例（对拍语料另见 `03-parity-testing.md` §3.20–§3.21）。

**批次 3D-2a（`GraphExtractor` 确定性内核）新增 0 个端点**：端点数仍 **50**、
无条件 501 出口仍 **1**（`/extract`）。**契约面零变化**——不加错误码、不改响应外壳、
不动 nginx 分组（§6 的 B5 组照旧：`/extract` 与 `/extract-progress` 同切）。

这一批把 `tools/graph-extractor.js`（1829 行 / **30 个方法**）里**不碰模型的 23 个**落地成
`core/extract/GraphExtractor.java`（**2361 行**），宿主此刻**看不到任何行为变化**
（唯一调用方 `POST /extract` 归 3D-3）。但它决定了 3D-3 的三件契约事实，值得先记在这里：

- **抽取产物的键序就是落盘字节**：`coerceEntity` 产出
  `name,type,description,sourceDoc,sourceChunk,confidence[,fields]`；`coerceRelation` 产出
  `source,type,target,sourceDoc,confidence`；而 `attachOrphansFromPaths` 补出来的边是
  `source,target,type,sourceDoc,confidence`（**与 `coerceRelation` 顺序不同**），
  占位实体是 `name,type,description,sourceDoc,confidence`（**没有 `sourceChunk`**）。
  ⇒ 同一份文档在两侧**逐字节相同**，`/save` 之后不会产生无谓的版本 diff；
- **`confidence` 可能是 `null`**：`Math.min(1, Math.max(0, e.confidence || 0.7))` 遇到
  非数字（`"abc"`）会算出 NaN，`JSON.stringify` 写成 **`null`** ⇒ 文档里真会出现
  `"confidence": null`。前端与下游按数字读的地方要给默认值（`03-parity-testing.md` §7 #188）；
- **日志是契约的一部分**：守卫链每条 `console.error` 都带一个**别处观察不到的计数**
  （`_fillFieldsFromPaths` 的 `overridden`、`_enforceRelationEndpoints` 的 swapped / retyped / dropped、
  `_dropRedundantAncestorEdges` 的 dropped / edits、`_attachOrphansFromPaths` 的 attached / createdCount）
  ⇒ Java 侧收在可注入的 `GraphExtractor.LogSink` 后面（默认 JDK `System.Logger`），
  golden 的 **79 例**逐字比对日志。宿主若想把这些计数接进自己的可观测体系，
  覆盖 `LogSink` 即可，**不需要改抽取逻辑**。

⚠ 另有一条**刻意不对齐**（#187）：Node 侧 18 张索引表是普通对象字面量，名字归一成
`toString` / `constructor` 这类 `Object.prototype` 键时会读到**继承来的函数**并把边**丢弃**；
Java 的 `HashMap` 读到 `null` ⇒ **原样保留**。方向是「Java 更宽松」，
触发条件是「实体名归一后恰好是这 12 个 ASCII 标识符之一」，而本抽取器的输入域是中文菜单功能名。
累计 **1371** 用例（对拍语料另见 `03-parity-testing.md` §3.20–§3.22）。

**批次 3D-2b（`GraphExtractor` 的 7 个出网方法）同样新增 0 个端点**：端点数仍 **50**、
无条件 501 出口仍 **1**（`/extract`）。**契约面依旧零变化**——不加错误码、不改响应外壳、
不动 nginx 分组。`GraphExtractor.java` 2361 → **3715 行**，另加 `RoutedExtractorLlm.java`
（**237 行**）把抽取通道接到 3A 的 LLM 路由上。宿主此刻仍看不到行为变化，但这一批定了
3D-3 的另外三条契约事实：

- **出网形状是固定四常量 + 一条「不发 `top_p`」**（⚠ 下面这条的「离线通道」一半已随内网信封删除，`_callLLM` 现在只有公网形状；记录保留是为了说明 `topP` 为什么必须 `null`）：`_callLLM` 走离线通道时传
  `ChatOptions{maxTokens:8192, temperature:0.2, topP:null, timeout:300000}`，公网通道走
  OpenAI 兼容协议（`max_tokens:8192` / `temperature:0.2` / `req.setTimeout(300000)` /
  `route.model || 'deepseek-chat'`）。⚠ **`topP` 必须是 `null`**：Node 侧压根不发这个参数，
  而 `OfflineChat` 只在 `topP != null` 时才落 `top_p` 键 ⇒ 传 `0.9` 会让信封多出一个
  Node 没有的字段（这条口径原先在对拍夹具里**不可见**，是反向验证 K10 逮出来的，
  已把 `RecordingOffline` 改成「非 null 才记 `topP`」）。宿主换模型供应商**不用改抽取代码**，
  只改 `llm.*` 属性；`route.provider === 'custom'` 时的 `reasoning_effort`
  （环境变量 `LLM_REASONING_EFFORT`，`off` 恢复默认思考）也照旧透传；
- **重试与退避是契约的一部分**：批失败与解析失败各有重试次数与退避间隔，
  `failedDocs[i].error` 的文案被截到 **200 字**，且重试后仍失败会带
  `解析失败(已重试): ` 前缀 ⇒ 前端展示与运维排查都依赖这两条；
- **并发上限 8、缺省 3**：`extractFromDocsResumable` 的 worker 池是
  `Math.max(1, Math.min(Number(opts.concurrency) || 3, 8))` 再 `ceil`；`POST /extract` 传的是
  **`concurrency: 5`**。补捞（gleaning）的开关是**严格比较** `opts.gleaning !== false`
  ⇒ 只有字面量 `false` 能关掉，`0` / `''` / `null` / `'false'` 都算开。

累计 **1397** 用例（对拍语料另见 `03-parity-testing.md` §3.20–§3.22）。

**批次 3D-3（`POST /extract` 路由本体）新增 1 个端点 —— Phase 3 的里程碑**：
端点数 50 → **51**、无条件 501 出口 1 → **0**。`/api/org-graph/*` 的 **51 个端点全部落地**，
条件性 501 早在 2D-2 就归零 ⇒ **网关不再需要按路径灰度分流，整个 `/api/org-graph/` 前缀
可以一次性切到 Java 版**（§6 的 B5 组约束同时解除：`/extract` 与 `/extract-progress`
现在都在 Java 侧，进度表的进程内存语义两侧一致）。

对现有前端的影响是纯增量（这条路径此前恒 501），但有**五处必须知会前端与网关**：

- ⚠ **`data` 有两套键序**（零模型 8 键 vs LLM 4 键），必须按 `mode` 是否存在分支，
  不能一律解构 `data.document`（LLM 通道**没有** `document`）；
- ⚠ **未配模型不再恒 503**：ID 直连与路径前缀两条通道**零模型调用**，
  所以「按 501/503 回退 Node」的兜底策略对它们既**不需要**也**不生效**（它们本来就是 200）；
  只有第三条通道才 503 `ORG_GRAPH_LLM_UNAVAILABLE` ⇒ **必须与模型通道同批切**；
- ⚠ **全失败是 502 而不是 200 + 空数组**：`ORG_GRAPH_EXTRACT_ALL_FAILED` 的文案带块数与
  首条失败原因（截到 200 字），且此时**不清断点缓存**，重试能复用已成功的块；
- ⚠ **零模型通道有写副作用**（`source-model.staged.json` + `metadata.sourceDigest` /
  `sourceModelFile`），灰度期若两侧交替命中同一资产，staged 源模型会被互相覆盖
  （内容按 Node 同口径 `normalize`，因此**逐字节相同**，不会产生无谓 diff）；
- **请求体上限 64MB**（`/extract` 在 `LARGE_BODY_PATHS` 里），网关的 `client_max_body_size`
  要按 64MB 配置。

**新增 1 个 SPI（宿主可见）**：`server/spi/ExtractEngineFactory` +
默认实现 `server/adapter/GraphExtractorEngineFactory`（`@Bean @ConditionalOnMissingBean`，
`@Bean` 总数 18 → **19**）。宿主若要接平台侧统一的抽取网关，声明同类型 Bean 即**整体替换**
（与 `DocumentTextExtractor` / `SshTunnelTransport` 同一套路，
见 `04-integration-guide.md` §4）。

累计 **1398** 用例（对拍语料另见 `03-parity-testing.md` §3.20 / §3.22 / §7.19）。

> **两条部署通道均端到端可用**：`hg-remote`（2C-2b-2a 的后端主体 + 2C-2c 的编排与隧道）
> 与 `remote`（2C-2b-2b 的 Neo4j 写入主体）。`available:true` 的判定口径不变——
> 只看「连接信息是否解析得出」（`DeployTargets.availableTargets`），**不探活**，
> 所以 `/deploy-targets` 报可用不等于库真的连得上；真连不上时失败落在进度表的
> `targets[id].status = "failed"` 与审计的 `results` 里，POST 照样 200 `started`，
> **不静默降级**（见 §2.7.4）。
> Neo4j 侧的运行时前提是 `NEO4J_SSH_FORWARD_PORT` 配 **7474**（HTTP tx 通道，不是 Bolt 的
> 7687），见 `04-integration-guide.md` §7。

**批次 3E-1（`POST /api/graph-builder/tools/node-review`）新增 0 个 `/api/org-graph/*` 端点，
但清掉了全工程最后一条无条件 501**：端点数仍 **51**（这个端点不在 `/api/org-graph/` 前缀里），
无条件 501 出口 1 → **0**。`NotPorted` 的 501 出口只剩
`server/service/DocumentParseService.java:102` 那**一处条件性**用法（`capability`；
宿主主动排除了 POI / PDFBox 时才走）。`raise` 工厂已于 **#298** 随死代码清理删除。

对现有前端的影响是纯增量（这条路径此前恒 501），但有**四处必须知会前端与网关**：

- ⚠ **响应壳是专有的**：成功 `{"items":[...],"generatedAt":"..."}`、失败 `{"error":"一句话"}`，
  **不套** `{success,data}`、失败体里**没有** `error.code`。这是全工程第二个这样的端点
  （另一个是 `/healthz`）；
- ⚠ **`Content-Type` 显式带 `charset=utf-8`**：Node 的 `sendJSON` 写死了
  `application/json; charset=utf-8`，Spring 默认只给 `application/json`。响应体是纯 ASCII 时
  两者等价，但 `items[].payload.issue` / `suggestion` 是中文，按 charset 解码的老前端会分叉；
  ⚠ **但「分号后那个空格」在真机上并没有保住（批次 V8e 核实，台账 #281 的同族第四处，刻意未修）**：
  这个端点走 `ResponseEntity`，头最终仍由 Spring 交给 `setContentType` / `setHeader`
  ⇒ Tomcat 重新序列化后 wire 上是 `application/json;charset=utf-8`。
  **charset 那半段是保住了**（这才是这条注意点的实质：老前端能正确解码中文），
  少的只是那个**语义无关**的空格。要逐字对齐就得改成正文自己写 `HttpServletResponse`，
  而序列化路径会从 `MappingJackson2HttpMessageConverter` 换成手写 ⇒ 牵连面比这个空格大得多，
  **本轮刻意没做**；网关与前端**都不要**按「有空格」去断言这一条。
  （vector-qa 的两个 CSV 下载与 org-graph 的 SSE 三处**已经**用 `ContentTypeWriter` 逐字保住了。）
- ⚠ **请求体恒按 UTF-8 读字节**，不看 `Content-Type` 里的 charset（Node 是
  `Buffer.concat(chunks).toString('utf8')`）。控制器因此直接读 `getInputStream()` 而不用
  `@RequestBody String`——后者会走 `StringHttpMessageConverter` 按请求头 charset 解码，
  客户端写 `charset=gbk` 时 prompt 里的中文字段值会整段乱码；
- ⚠ **请求体无大小上限**：`BodyLimitFilter` 只拦 `/api/org-graph/`，Node 侧
  `graph-builder-tools.js` 的本地 `parseBody` 也没有上限 ⇒ 两侧一致。

**四处语义必须逐字对齐**（golden 的 102 例逐条钉住，见 `03-parity-testing.md` §3.23）：

- **四道丢弃门禁的次序即契约**：①`field` trim 后空 → 丢；②`issue` 与 `suggestion` **都**空 → 丢；
  ③`newValue` == 当前字段值 → 只清空 `newValue`、条目**保留**；④清空后 `newValue` 与 `issue`
  都空 → 丢 ⇒ **只有 suggestion 的条目最终会被丢掉**（golden 的 `itemSuggestionOnlyIsSkipped`）；
- **`kind === 'edge'` 是严格比较**：`kind:'EDGE'` 的 contextLine 首段照样渲染成
  「当前审核元素：EDGE #e1」、连线段照样出现，但 prompt 正文走**节点**分支，
  且模板通道读的是 `node_types` + `data.nodeType`（`kindUppercaseEdgeReadsNodeTypes`）；
- **`t.type === elementType` 也是严格比较**：模板里把 `type` 写成数字时**永不匹配**，
  而 `types.length === 1` 的兜底**与类型无关**、照样命中；
- **`item.id` 的 sha1 种子四段直接拼接、无分隔符**：
  `'nr-' + sha1(elementId + field + issueType + (newValue || issue)).slice(0,12)`
  ⇒ 存在构造碰撞的可能（与 `ExtractDigests` 的 `|` 分隔符同类问题），Node 既有设计，照抄不「修好」。

模型侧的口径：`callLLMJson(prompt, systemPrompt, { maxTokens: 12000 })`——`maxTokens` 写死
**12000**（不受请求体影响），
`temperature` / `timeout` 走默认（0.2 / 300s）。**未配模型是 502 而不是 503**：
`RoutedLlmClient` 抛的 503 `未配置 LLM API Key` 被路由的 catch 折成
`502 AI 审核服务调用失败：未配置 LLM API Key`（Node 同样写死 502）。

累计 **1412** 用例（对拍语料另见 `03-parity-testing.md` §3.23 / §7.20）。

## 3. 资产解析规则

与 Node 完全一致，前后端都依赖它：

- `GET` 类端点：取查询参数 `?asset=`
- `POST` 类端点：`body.asset` 优先，其次 `?asset=`
- 都缺省：取注册表里第一个自建资产
- `assetId` 格式：`^[a-z][a-z0-9-]{2,63}$`
- `/assets/{assetId}/**` 系列：只认路径参数，且用严格解析（不存在直接 404
  `ORG_GRAPH_ASSET_NOT_FOUND`，不回退到默认资产）

### 3.1 `GET /templates` 的条目契约

前端（`RegisterAssetModal.tsx`）直接按下表的**字段名**取值拼下拉框文案，
名字错了就显示 `undefined`，因此逐个钉死。响应形状为 `{success:true,data:{templates:[…]}}`。

| 字段 | 类型 | 来源与回落 |
| --- | --- | --- |
| `key` | string | 文件名去掉 `.json` 后缀（**大小写不敏感**） |
| `file` | string | 原始文件名 |
| `templateId` | string | `template_id` → `key` |
| `name` | string | `name` → `template_id` → `key` |
| `version` | string | `template_version` → `""` |
| `description` | string | `description` → `""` |
| `nodeTypeCount` | int | `node_types.length`，非数组为 `0` |
| `edgeTypeCount` | int | `edge_types.length`，非数组为 `0` |
| `defaultLayout` | any | `layout.default_layout` → `""`（Node 侧未做 `String()`，非字符串原样透传） |
| `error` | string | **仅解析失败时出现**，值为 `模板解析失败`；此时上面 7 个字段全部缺席 |

两条容易漏的规则：

- **解析失败的文件也要出现在清单里**（只带 `key` / `file` / `error`），前端据此显示为禁用项，
  而不是让它凭空消失——否则用户会以为模板被删了。
- 排序按 `name` 的 **zh-CN 拼音序**（`localeCompare(name, 'zh-CN')`），不是码位序；
  坏文件没有 `name`，参与排序的字面量是 `"undefined"`（Node 侧 `String(undefined)` 的行为）。

实现：`server/store/AssetRegistryStore.listTemplateLibrary`；
契约测试：`server/store/AssetRegistryStoreTest`。

### 3.2 资产维护端点的写副作用

Phase 1.5 的八个端点都在 `server/service/OrgGraphService.java`（写）与
`AssetContentService.java`（读）里；Phase 1 的 `POST /assets/{id}/versions/{v}/to-draft`
同属这组资产写路径，一并列在下表。写路径一律持 per-asset 锁。
响应体只有下表这几个键（键序即 Node 的对象字面量顺序），**副作用**才是契约的重点：

| 端点 | 响应 | 副作用 | 失败分支（不落盘） |
| --- | --- | --- | --- |
| `PATCH /assets/{id}` | `{assetId,updated}` | 只改注册表的 `name` / `description`，其余字段与其它资产不动 | 名称 trim 后为空 → 400 `ASSET_NAME_EMPTY`；资产不存在 → 404 |
| `DELETE /assets/{id}` | `{assetId,deleted}` | 摘注册表记录 + **递归删整个存储目录**（私有模板、草稿与历史、全部版本、质量产物） | 资产不存在 → 404；`assetId` 越出 `graphs/org/` → 400 `ASSET_ID_INVALID` |
| `PUT /assets/{id}/active` | `{assetId,activeVersion,previous}` | 切 `active_version` 指针 + 追加 `rollbacks[{from,to,at}]` + 审计 `rollback`；版本文件不动 | 版本不存在 → 404；已是 active → 400 `VERSION_ALREADY_ACTIVE` |
| `DELETE /assets/{id}/draft` | `{assetId,discarded,hadDraft}` | 删草稿文件 + 清空 `quality/{scans,proposals,reviews}/*.json` + 审计 `discard_draft` | 资产不存在 → 404。**本来没草稿时完全不动 manifest**，`hadDraft:false` |
| `DELETE /assets/{id}/versions/{v}` | `{assetId,version,deleted,remaining}` | 摘版本条目 + 剪掉指向它的 `rollbacks` + 审计 `delete_version` + 删 `<v>.json` | active 版本 → 400 `VERSION_ACTIVE`；版本不存在 → 404 |
| `POST /assets/{id}/versions/{v}/to-draft` | `{assetId,version,saved,stats,sourceModel}` | 版本内容覆盖草稿（旧草稿进历史）+ `<v>.source.json` 还原成草稿源表 + 清空 `quality/{scans,proposals,reviews}/*.json` + 审计 `rollback_to_draft{version,from}`；**不写 `rollbacks`** | 版本名非法 → 400 `VERSION_INVALID`；版本不在版本链 → 404 `VERSION_NOT_FOUND`（先于读文件） |

六条容易被前端/运维误解的语义（均与 Node 一致）：

- **删除范围**：`DELETE /draft` 不删源表快照（`drafts/source-model.json`）、不删暂存、不删草稿历史；
  `DELETE /versions/{v}` 不删随版本的源表快照（`<v>.source.json`）与质检报告
  （`quality/<v>.quality.json`）。要彻底清理只能删资产。
- **`DELETE /assets/{id}` 不动外部系统**：已部署到 Neo4j / HugeGraph 的图与运行时 V4 文件
  无法归因到资产，不会被删。
- **`PATCH` 的 `String()` 强转**：`{"name":null}` 会把名称写成字面量 `"null"`，`{"name":12.5}`
  写成 `"12.5"`，`{"name":["a","b"]}` 写成 `"a,b"`；`name` 会 trim，`description` 不会。
  不传字段（键不存在）才表示「保持原值」。
- **manifest 键的补写**：`rollbacks` 与 `auditLog` 原本缺失时，`PUT active` 与
  `DELETE version` 会把它们补出来（`rollbacks` 补成 `[]`），Node 的 `x = (x || []).filter(...)`
  就是这个行为。`to-draft` 只补 `auditLog`，**不碰 `rollbacks`**。
- **回滚为草稿 ≠ `PUT active`**：前者用旧版内容覆盖草稿（版本文件不动），记
  `rollback_to_draft` 审计；后者只切 `active_version` 指针，记 `rollbacks` 与 `rollback` 审计。
  两者都不删版本文件。
- **`to-draft` 的 `sourceModel` 是摘要不是内容**：9 个键
  `{schema,digest,pendingDigest,origin,rows,headers,columns,file,pending}`，其中 `rows` /
  `headers` / `pending` 是**条数**；该版本没有 `.source.json` 快照时整个值为 `null`
  （键仍在）。回滚后草稿源表就是这份快照归一化的结果，文件里带 `assetId` 键（排在最后）。

契约测试：`server/service/OrgGraphServiceMaintenanceTest`（golden 由
`parity/drive-endpoints.js` 驱动 Node 真实路由产出）。

### 3.3 内容浏览端点的响应契约

三个只读端点都**只看已发布版本**（草稿走 `/load`）：`version` 查询参数优先，缺省取
manifest 的 `active_version`，两者都没有 → 404 `NO_PUBLISHED_VERSION`。
实现在 `core/query/ContentQuery.java` 与 `core/query/VersionDiff.java`（纯函数），
装配层在 `server/service/AssetContentService.java`。

`GET /assets/{id}/content?q=&type=&limit=&offset=&version=`

| 字段 | 说明 |
| --- | --- |
| `total` | 该版本节点总数（**过滤前**） |
| `matched` | 过滤后命中数（**分页前**），前端据此算总页数 |
| `typeCounts` | 全量节点的类型分布（**过滤前**统计）；缺 `type` 的节点落在键 `"undefined"` 下 |
| `nodes[]` | 当前页，每项只有 `id` / `type` / `properties`；原节点缺哪个键就不输出哪个键 |
| `offset` / `limit` | 实际生效值（回显，可能不等于入参，见下） |

四条口径与 JS 严格对齐，前端翻页依赖它们：

- `limit` 走 `parseInt(x,10) || 50` 再 `min(…,200)`：`limit=0`、`limit=abc` 都回到 50，
  `limit=2px` 取 2，`limit=9999` 收敛到 200；`offset` 同理但下限 0（`offset=-3` → 0）。
- 分页切片是 JS 的 `Array#slice`：**负 `limit` 会从尾部倒数**（7 条 + `limit=-5` → 前 2 条），
  `offset` 越界 → 空页但 `matched` 仍是全量。
- `q` 的命中面是 `[id, properties.name, title, label, description].filter(Boolean).join(' ')`
  的小写形式——四个属性全为假值（`''` / `null` / `0` / `false`）时只剩 id 参与匹配，
  大小写不敏感。
- `type` 是严格相等比较，数字型 `type` 不等于同形字符串。

`GET /assets/{id}/entities/{nodeId}?version=` → `{assetId,version,node,degree,edges,neighbors}`：
`node` 是原始节点全量字段；`edges` 是出边 + 入边；`neighbors` 按文档顺序、去重后取节点，
自环边不把自己算成邻居；重复 id 的节点会各出一条。实体不存在 → 404 `ENTITY_NOT_FOUND`。

`GET /assets/{id}/diff?from=&to=` → `{assetId,from,to,summary,nodes,edges}`：
`summary.{nodes,edges}` 各含 `{from,to,added,removed,changed}`（`from`/`to` 是**去重前**的原始条数），
`nodes`/`edges` 各含 `{added[],removed[],changed[]}`，元素是摘要而非全文
（节点 `{id,type,name}`，`name` 走 `properties.name → title → ""`；边 `{id,type,source,target}`）。
节点比对前会剥掉布局态字段 `x/y/px/py/fixed/physics`（纯拖拽不算变更），**边不剥**。
`from` 无缺省，缺任一参数 → 400 `DIFF_PARAMS`（先于版本不存在的 404）。

契约测试：`core/query/ContentQueryTest`、`core/query/VersionDiffTest`、
`server/service/AssetContentServiceTest`。

## 4. 请求体大小限制

| 范围 | 上限 | 超限响应 |
| --- | --- | --- |
| `/api/org-graph/{save,parse-document,extract,document-triage,validate,publish,resolve-entities,fill-gaps,review-state,release-gate,source-model/export,quality/scan,enhance/proposals,reviews/decide,reviews/apply}` | 64 MB | 413 `REQUEST_TOO_LARGE`「请求体过大」 |
| 其余 `/api/org-graph/*` | 1 MB | 同上 |
| ⚠ `POST /api/org-graph/audit-stream` | **64 MB，且不走本过滤器** | **不返回 413**：超限与解析失败**一起吞成空对象**，随后按「缺 document」推一个 `{type:"error",message:"缺少图谱文档"}` 事件（HTTP 仍是 **200**） |

实现：`server/web/BodyLimitFilter.java`。带 `Content-Length` 的请求直接按头判定（不缓冲）；
分块传输的请求边读边计数。只拦 `/api/org-graph/` 前缀，避免误伤宿主平台自身接口。

⚠ **一条放行例外**（批次 3E-2）：`POST /api/org-graph/audit-stream` 整条**不拦**
（`BodyLimitFilter.shouldNotFilter` 里按精确正则放行）。该端点自己
`parseBody(req, 64 * 1024 * 1024).catch(() => ({}))`。若这里照 1MB 拦，超限会变成
**413 + 标准壳**，与契约分叉；上限与折算由 `AuditStreamController.readBody` 复刻。

## 5. 错误码

完整清单见 `core/error/ErrorCodes.java`（与 `graph-builder/docs/api.md` 一一对应）。迁移期新增：

| 错误码 | HTTP | 含义 |
| --- | --- | --- |
| `ORG_GRAPH_NOT_PORTED` | 501 | 请路由到 Node 版。**两种文案**：①端点**尚未移植**（`NotPorted.raise`，消息含规划批次）——批次 3E-1 之后**全工程已无用户**；②**能力缺口**（`NotPorted.capability`，消息是「缺少运行期能力：宿主未注册 `DocumentTextExtractor` 适配器（POI / PDFBox 缺席）」）——只剩 `/parse-document` 的二进制通道在宿主排除 POI / PDFBox 时触发。⚠ 两者都是**条件性/迁移期**出口，**不要**拿来做灰度回退 |
| `REQUEST_TOO_LARGE` | 413 | 请求体超限 |
| `REQUEST_JSON_INVALID` | 400 | JSON 解析失败 |

⚠ **一个不用错误码的端点**（批次 3E-2，台账 #297 起路径为 `POST /api/org-graph/audit-stream`）
**没有任何错误码**、状态码**恒 200**、也**没有** `{success,error}` 外壳——资产不存在 /
模板缺失 / 模板损坏 / 大图悬挂边这四类失败全部退化成「**零帧或半截帧后断流**」，
模型不可用退化成 `{type:"warning"}` 事件（详见 §2.6 的「SSE 审核流」一节）。
⇒ 网关与前端都**只能按 `done` 帧**判断流是否正常结束。

部署写路径（批次 2C-2c，与 Node 同码同文案；完整触发条件见 §2.7.3 / §2.7.4）：

| 错误码 | HTTP | 含义 |
| --- | --- | --- |
| `ORG_GRAPH_NO_PUBLISHED_VERSION` | 404 | 该资产尚无已发布版本，无可同步内容 |
| `ORG_GRAPH_VERSION_FILE_MISSING` | 500 | 版本条目在但文件丢了（仅「校准后文件才消失」的竞态可达） |
| `ORG_GRAPH_DEPLOY_MODE_INVALID` | 400 | `mode` 只能是 `full` 或 `incremental` |
| `ORG_GRAPH_DEPLOY_TARGETS_REQUIRED` | 400 | 缺少 `targets`（可选值 `remote` / `hg-remote`） |
| `ORG_GRAPH_DEPLOY_NO_TARGET` | 400 | 所选部署目标均未配置连接 |
| `ORG_GRAPH_DEPLOY_TUNNEL_FAILED` | 502 | Neo4j SSH 隧道建立失败 |
| `ORG_GRAPH_DEPLOY_HUGEGRAPH_TUNNEL_FAILED` | 502 | HugeGraph SSH 隧道建立失败 |
| `ORG_GRAPH_DEPLOY_MILVUS_TUNNEL_FAILED` | 502 | Milvus SSH 隧道建立失败 |
| `ORG_GRAPH_DEPLOY_BASELINE_UNAVAILABLE` | **409** | 增量同步缺少基线，已中止（**不会**自动降级为全量清图重写）。文案含逐目标明细，见 §2.7.4 |

资产维护与内容浏览（Phase 1.5，与 Node 同码同文案）：

| 错误码 | HTTP | 含义 |
| --- | --- | --- |
| `ORG_GRAPH_ASSET_NAME_EMPTY` | 400 | `PATCH` 的名称 trim 后为空 |
| `ORG_GRAPH_ASSET_ID_INVALID` | 400 | 注册表里的 `assetId` 越出存储根，拒绝递归删除 |
| `ORG_GRAPH_VERSION_ACTIVE` | 400 | 删除的是 active 版本 |
| `ORG_GRAPH_VERSION_ALREADY_ACTIVE` | 400 | 回滚目标已经是 active |
| `ORG_GRAPH_VERSION_NOT_FOUND` | 404 | 版本条目不存在 |
| `ORG_GRAPH_VERSION_INVALID` | 400 | 版本名不匹配 `^org-graph-v\d+$`（含路径穿越串） |
| `ORG_GRAPH_NO_PUBLISHED_VERSION` | 404 | 内容浏览时该资产还没有已发布版本 |
| `ORG_GRAPH_ENTITY_NOT_FOUND` | 404 | 实体详情：节点 id 不存在 |
| `ORG_GRAPH_DIFF_PARAMS` | 400 | 版本对比缺 `from` / `to` |

增强提议与审核工作台（批次 2B-1 / 2B-2，与 Node 同码同文案）：

| 错误码 | HTTP | 含义 |
| --- | --- | --- |
| `ORG_GRAPH_TASK_ID_REQUIRED` | 400 | `GET /enhance/proposals/task` 缺 `taskId` 参数 |
| `ORG_GRAPH_TASK_NOT_FOUND` | 404 | 任务不存在或已过 TTL（30 分钟），消息里原样回显 taskId（不 trim） |
| `ORG_GRAPH_REVIEW_ID_REQUIRED` | 400 | 缺 `reviewId`：GET 是「缺少 reviewId **参数**」，POST 是「缺少 reviewId **字段**」 |
| `ORG_GRAPH_REVIEW_NOT_FOUND` | 404 | 审核会话不存在，消息里回显 reviewId |
| `ORG_GRAPH_ENHANCE_FAILED` | —（不体现在 HTTP 状态码上） | 异步任务失败且异常自带 code 时的兜底，出现在 `error.code` 里 |
| `ORG_GRAPH_ERROR` | 500 | Node 侧裸 `throw new Error` 的统一兜底码。`POST /reviews/apply` 传 `reviewId:"  "`（纯空白）会走到这里：`String(x \|\| '')` 对空白串取真值 ⇒ 绕过 400，`review-store` 内部 trim 后为空 ⇒ 抛「loadReview 需要 reviewsDir 与 reviewId」。Java 侧用 `IllegalStateException` 对齐，**不能**换成带 code 的领域异常（会变成 400 或 `ORG_GRAPH_REVIEW_INVALID`） |

文档解析与源表导出（批次 2D-1，与 Node 同码同文案）：

| 错误码 | HTTP | 含义 |
| --- | --- | --- |
| `ORG_GRAPH_PARSE_NAME_REQUIRED` | 400 | `/parse-document` 缺 `fileName` 字段 |
| `ORG_GRAPH_PARSE_CONTENT_REQUIRED` | 400 | `base64` 与 `content` 都没有 |
| `ORG_GRAPH_PARSE_EMPTY` | 400 | base64 宽松解码后为零字节 |
| `ORG_GRAPH_PARSE_UNSUPPORTED` | 400 | 二进制通道收到白名单外的扩展名（`docx/pdf/xlsx/xls`），消息里回显扩展名（无扩展名时写「无」） |
| `ORG_GRAPH_PARSE_NO_TEXT` | **422** | 清洗后无文本（扫描件、整篇都是标签的 html/md、纯空白）。注意 422 不是 400 |
| `ORG_GRAPH_TRIAGE_EMPTY` | 400 | `/document-triage` 缺 `text` 或 trim 后为空 |
| `DATA_PARSE_INVALID` | 400 | CSV 严格解析失败。**刻意不带 `ORG_GRAPH_` 前缀**——Node 侧 `parseCsv` 抛的就是这个裸码 |

建图输入（批次 3B-1，与 Node 同码同文案；**无新增码**，完整触发条件见 §2.6）：

| 错误码 | HTTP | 含义 |
| --- | --- | --- |
| `ORG_GRAPH_DOCUMENT_REQUIRED` | 400 | 缺 `document` 或 `document.nodes` 不是数组。⚠ **两个端点的文案不同**：`/resolve-entities` 是「缺少 document 字段（图文档）」、`/fill-gaps` 是「缺少 document 字段」 |
| `ORG_GRAPH_TEMPLATE_MISSING` | 500 | 仅 `/fill-gaps`：模板缺失或损坏（`/resolve-entities` 把同一种情况**吞掉**、仍 200）。`message` 里带模板的绝对路径 |
| `ORG_GRAPH_LLM_UNAVAILABLE` | 503 | 仅 `/fill-gaps`：未配置 LLM 路由。**不是 501**，网关「按 501 回退 Node」的兜底对它不生效 |
| `ASSET_NOT_FOUND` | 404 | `asset` 解析不到（两个端点都在 document 校验**之后**才解析资产） |

图谱审计（批次 3B-2）：`POST /audit` 已下线，`ORG_GRAPH_AUDIT_DOC_REQUIRED` 随之从
`ErrorCodes` 删除；`/audit-stream` **不返回任何错误码**（见 §2.6）。原先该端点复用的
`ORG_GRAPH_TEMPLATE_MISSING` / `ASSET_NOT_FOUND` / `ORG_GRAPH_ERROR` 仍由其它端点使用。

图谱知识测试集（批次 3C-1）：`POST /eval-dataset` 已整体下线，`EVAL_*` 错误码与
`validate` 的六类裸码均已从工程中移除。

模型通道的通用错误码（`/fill-gaps`、`/node-review`、`/audit-stream` 等共用；台账 **#298** 移除 `/generate` 后，`ORG_GRAPH_GENERATE_INVALID_JSON` / `ORG_GRAPH_GENERATE_DESC_REQUIRED` 一并退役）：

| 错误码 | HTTP | 含义 |
| --- | --- | --- |
| `ORG_GRAPH_LLM_UNAVAILABLE` | 503 | 未配置 LLM 路由（`LlmClient` 为 null 或 `route()` 为 null） |
| `LLM_UNAVAILABLE` | 503 | 模型**调用中**失败，由 `RoutedLlmClient` 抛出后原样传播（**不 fail-open**）。⚠ 码**没有** `ORG_GRAPH_` 前缀，与上面那条是两个不同的码 |
| `ASSET_NOT_FOUND` | 404 | `body.asset \|\| ?asset=` 解析不到 |
| `ORG_GRAPH_TEMPLATE_MISSING` | 500 | 模板缺失或损坏 |
| `ORG_GRAPH_ERROR` | 500 | 兜底 |

抽取进度查询（批次 3D-1a，与 Node 同码同文案；**新增 1 个码**，完整触发条件见 §2.6）：

| 错误码 | HTTP | 含义 |
| --- | --- | --- |
| `ORG_GRAPH_PROGRESS_NOT_FOUND` | **404** | **本批新增**：`String(?jobId \|\| '')` 在进度表里查不到，**或**查到但已超过 **30 分钟** TTL（过期时**顺手删掉**条目再返回 null）。⚠ **缺参数 / 空参数也是 404 而不是 400**——与 `/deploy-progress` 的 `ASSET_REQUIRED`（400）口径**相反** |

> 这个端点**没有别的错误出口**：它不读盘、不碰模型、不解析请求体，
> 所以既没有 500 兜底路径也没有 503。唯一会让它变成 500 的情况是宿主自己的过滤器抛异常。

分块抽取（批次 **3D-3**，与 Node 同码同文案；**新增 2 个码**，完整触发条件见 §2.6）：

| 错误码 | HTTP | 含义 |
| --- | --- | --- |
| `ORG_GRAPH_EXTRACT_CONTENT_REQUIRED` | 400 | **本批新增**：`content` 经 JS 真值判定 + trim 后为空。文案「缺少 content 字段（文档内容）」——⚠ 与 `/fill-gaps` 的 `ORG_GRAPH_DOCUMENT_REQUIRED` 是**两个不同的码** |
| `ORG_GRAPH_EXTRACT_ALL_FAILED` | **502** | **本批新增**：`entities` 为空**且** `failedDocs.length >= total`（全部块都失败）。文案「分块抽取全部失败（N 块）：<首条 `error`，没有则字面量 `undefined`>」。⚠ 抛这个错时**不跑** `pruneExtractCache`，缓存留着给下次重试复用 |
| `ORG_GRAPH_ASSET_NOT_FOUND` | 404 | `body.asset \|\| ?asset=` 解析不到。⚠ **排在 `content` 校验之后**，所以「缺 content + 资产写错」报 400 |
| `ORG_GRAPH_LLM_UNAVAILABLE` | 503 | 未配置 LLM 路由。⚠ **只有走到第三条通道才可能触发**——ID 直连与路径前缀两条通道**零模型调用**，未配模型照样 200 |

> 这个端点的 500 兜底来自两处：零模型通道的模板校验（`validateGraph`，模板缺失时退化成
> `{valid:true, errors:[], warnings:[]}`）抛出的异常，以及模板损坏。**「SourceModel 暂存失败」不是错误出口**——它被 `catch` 成一条
> 日志（`SourceModel 暂存失败（不阻塞建图）: …`）后继续返回 200，与 Node 一致。

节点评审（批次 **3E-1**，`POST /api/graph-builder/tools/node-review`）——
⚠ **这个端点一个错误码都没有**，失败体是裸 `{"error":"一句话"}`：

| HTTP | 失败体文案 | 触发条件 |
| --- | --- | --- |
| 400 | `请求体解析失败：<解析器文案>` | 请求体不是合法 JSON。⚠ **纯空白体也算失败**（Node 的 `raw ? JSON.parse(raw) : {}` 里 `'   '` 是真值）；只有**空串 / 没有 body** 才折成 `{}`。解析器文案 V8 与 Jackson 不同，不构成契约（台账 #171 / #175 同口径） |
| 400 | `element.id 必填` | `String(element.id \|\| '')` 为空。⚠ **空白串 `id:'  '` 非空、过门禁**（不 trim）；`id:0` / `false` / `null` 是假值 ⇒ 折成空串 ⇒ 400 |
| 404 | `图谱资产不存在：<id>` | `assetId` trim 后非空但注册表里没有。状态码走 Node 的 `e.statusCode \|\| 404`，所以资产解析抛 400 时会**原样透传**（只是这条路径实际不可达：`resolve` 只在 assetId 非空时才被调用） |
| 502 | `AI 审核服务调用失败：<message>` | 模型调用抛错；`message` 为假值时回落成 `AI 审核服务调用失败：未知错误`。⚠ **未配模型也是 502 而不是 503** |
| 502 | `AI 审核结果解析失败` | 回包剥掉 markdown 代码围栏后仍解析不出 JSON（文案**不带**原因） |

> **没有 500 兜底，也没有 `ORG_GRAPH_ERROR`**：`NodeReviewService` 自己吃掉所有异常，
> 因为一旦逃逸到 `GlobalExceptionHandler` 就会被翻成标准壳
> `{success:false,error:{code,message}}`，前端读 `json.items` 拿到 `undefined`
> 而且**看不到**原因（它会去读 `json.error`，那是个对象不是字符串）。
> **模板缺失 / 损坏也不是错误出口**——折成空串后 prompt 里的模板小节整个消失、审核继续（200）。

质量门禁相关（发布链路会返回）：`QUALITY_SCAN_ERROR`（blocker）、`QUALITY_SCAN_WARNING`、
`QUALITY_SCAN_UNAVAILABLE`、`TEMPLATE_UNAVAILABLE`、`ASSET_VALIDATION_FAILED`、
`TEMPLATE_VALIDATION_FAILED`、`ORG_GRAPH_RELEASE_GATE_BLOCKED`（409，带 `details.blockers`）。

Milvus 关键词词表（`docs/07-milvus-keyword-recall.md` §3.5 / §5.2，批次 5 登记，U-15）——
⚠ **这三个码是 `RemoteServiceException.code`（内部码），不是对外错误码**：

| 内部码 | 触发条件 | 对外表现 |
| --- | --- | --- |
| `MILVUS_LEXICON_VALUE_TOO_LONG` | 词表任一标量字段超 `max_length`，或 `rp_*` 的**任一元素**超 512 —— 🔴 单位是 **UTF-8 字节**，不是字符（Milvus 2.6.0 实测口径）。错误 body 带 `{pk, field, chars, bytes, max}` | `500` + `ORG_GRAPH_ERROR` + 原始中文文案 |
| `MILVUS_LEXICON_ARRAY_TOO_LARGE` | 词表 `rp_*` 的**元素个数**超 `max_capacity = 512` | 同上 |
| `MILVUS_LEXICON_MISMATCH` | 词表写完 `count(graph_id == <graphId>)` ≠ 本轮期望行数（闭合校验等价物，§5.2 步骤 6） | 同上 |

> ⚠ **网关 / 前端不要按这三个码分流。** 它们发生在**部署写路径内部**，异常原样上抛后被
> `GlobalExceptionHandler` 统一翻成 `500 + ORG_GRAPH_ERROR + 原始文案`（`RemoteServiceException` 没有专用 handler）；
> 部署接口的可见结果是**该 target 的 `status: "failed"`**（`docs/07` §5.3 / U-4：词表同步失败**不静默**）。
> 这里登记只是为了让运维在**日志与 `error.message`** 里看到码时能查到含义。
>
> ⚠ 另有 **5 个既有码被词表复用**（**不是新增**，语义与主 collection 一致）：
> `MILVUS_SCHEMA_MISMATCH`（14 个字段名集合不符）、`MILVUS_PARTITION_KEY_MISSING`（`graph_id` 不是 partition key）、
> `MILVUS_DIM_MISMATCH`（占位向量维度不符）、`MILVUS_ENTITY_INVALID`（词表行不是对象 / 缺 `sceneId`）、
> `MILVUS_GRAPH_ID_REQUIRED`（`graphId` 为空）。
> ⚠ 词表**不新增任何 HTTP 端点、不新增任何部署阶段名**（`docs/07` §9.3），部署摘要只**加**一个 `lexicon` 段
> （本期前端不渲染，U-16）。

## 6. 网关分流建议

```nginx
# A 组：资产写路径（整组切换，不可拆分——见 00-migration-plan.md §5.1）
# 注：/assets/{id}/{latest,audit,content,entities,diff} 是只读的，被前缀规则一并归入 A 组；
#     它们无写副作用，跟着整组切即可，也可按精确路径单独放进 B 组先灰度。
location ~ ^/api/org-graph/(assets/|save$|publish$|draft-restore$) { proxy_pass http://JAVA_UPSTREAM; }
# B 组：只读 / 计算，可逐端点灰度
location ~ ^/api/org-graph/(status|load|templates?|validate|release-gate|quality/|reviews$|review-session$) { proxy_pass http://JAVA_UPSTREAM; }
# B 组（批次 2D-1 新增）：三个文档端点都是 POST 但无写副作用（只读 data/，产物只回给调用方），
#   按只读口径逐端点灰度即可。批次 2D-2 之后 /parse-document 的三条二进制通道（docx/pdf/xlsx）
#   都有默认实现，不再需要按能力探测分流——唯一例外是宿主主动排除了 POI/PDFBox 的部署，
#   那种情况下这两个扩展名仍是 501，网关按 501 回退 Node 即可（见本节末尾）
location ~ ^/api/org-graph/(parse-document$|document-triage$|source-model/export$) { proxy_pass http://JAVA_UPSTREAM; }
# B2 组：增强与审核写路径。/enhance/proposals 与其 /task 必须同切——
#        async 任务表在进程内存里，跨实现轮询必然 404 TASK_NOT_FOUND
location ~ ^/api/org-graph/(enhance/proposals|reviews/decide$) { proxy_pass http://JAVA_UPSTREAM; }
# B3 组：批次 2B-2 起 /reviews/apply 也落草稿与草稿源表（saveDraft(force:true) + 归档旧草稿），
#        写副作用与 A 组同级，只能单副本 / 停机窗口切换。若暂不切，务必让它继续走 Node，
#        不要与 A 组分别灰度——两侧同时写同一份草稿会互相归档对方的产物
location ~ ^/api/org-graph/reviews/apply$ { proxy_pass http://JAVA_UPSTREAM; }
# B 组（批次 2C-1 新增）：部署目标清单。只读、无状态、无写副作用，可单独灰度
location ~ ^/api/org-graph/deploy-targets$ { proxy_pass http://JAVA_UPSTREAM; }
# B4 组（批次 2C-2c 起可切）：/deploy-progress 读的是**进程内存**里的进度表，
#        必须与 /deploy-graph 同切，否则前端轮询恒得 idle（与 B2 组同一类约束）。
#        部署作业本身也是进程内的：多副本时 POST 与轮询必须粘到同一实例
location ~ ^/api/org-graph/(deploy-graph$|deploy-progress$) { proxy_pass http://JAVA_UPSTREAM; }
# B 组（批次 2C-2c 新增）：预演只读 data/ 与远端图库，无写副作用，可单独灰度
location ~ ^/api/org-graph/deploy-preview$ { proxy_pass http://JAVA_UPSTREAM; }
# B 组（批次 3B-1 新增）：两个建图输入端点都是 POST 但无写副作用（/resolve-entities 零模型调用，
#   /fill-gaps 只出网调模型，产物只回给调用方、不落盘），按只读口径逐端点灰度即可。
#   ⚠ /fill-gaps 未配模型时是 503 ORG_GRAPH_LLM_UNAVAILABLE 而不是 501，
#     「按 501 回退 Node」的兜底对它不生效——要么保证 Java 侧配了 LlmClient，要么先别切这一条
location ~ ^/api/org-graph/(resolve-entities$|fill-gaps$) { proxy_pass http://JAVA_UPSTREAM; }
# B5 组（批次 3D-1a 新增，**批次 3D-3 起约束解除**）：抽取两端点。进度表在**进程内存**里
#        （Node 侧同样是模块级 Map，重启即失、多副本不共享），所以 3D-1a~3D-2b 期间
#        /extract-progress **必须与 /extract 同切**；3D-3 之后**两条都在 Java 侧**，
#        这个约束自然消失，B5 组可以并入下面的「整前缀切换」。
#   ⚠ 缺 jobId 是 **404** ORG_GRAPH_PROGRESS_NOT_FOUND 而不是 400（与 /deploy-progress 相反）
#   ⚠ 响应 data 里值为 undefined 的键**整个不出现**（不是 null），前端解构要给默认值
location ~ ^/api/org-graph/extract-progress$ { proxy_pass http://JAVA_UPSTREAM; }
# B6 组（批次 3D-3 新增）：分块抽取。这是 /api/org-graph/* 里**最后一个**无条件 501 出口，
#        交付后整个前缀已无 501 ⇒ **上面 A~B5 的分组可以整体删掉，直接用下面这条**。
#   ⚠ 请求体上限 **64MB**（在 LARGE_BODY_PATHS 里），`client_max_body_size` 按 64MB 配置
#   ⚠ 前两条通道（ID 直连 / 路径前缀）**零模型调用**、未配 LLM 也 200；
#     只有第三条通道会 503 ORG_GRAPH_LLM_UNAVAILABLE ⇒ 「按 501/503 回退 Node」的兜底
#     对前两条既不必要也不生效，切之前务必确认 Java 侧配了 LlmClient
#   ⚠ 零模型通道**有写副作用**（source-model.staged.json），与 /save、/reviews/apply 同组切换更稳
location ~ ^/api/org-graph/extract$ { proxy_pass http://JAVA_UPSTREAM; }
# D2 组（台账 #297 已撤销）：对话建图与 builder-agent 前缀整体移除后，这条分流规则不再需要。
#   /api/org-graph/audit-stream 已归入下面的 /api/org-graph/ 前缀；若要单独灰度，仍可：
location ~ ^/api/org-graph/audit-stream$ {
    proxy_pass http://JAVA_UPSTREAM;
    proxy_http_version 1.1;
    proxy_set_header Connection '';
    proxy_buffering off;
    proxy_cache off;
    proxy_read_timeout 3600s;
    client_max_body_size 64m;
}
#   ⚠ 不要再写 `location /api/org-graph/builder-agent/` 指 Python：该前缀已不存在，
#     任何残留调用都应由 Java 的 /** 兜底给出 404 ORG_GRAPH_ROUTE_NOT_FOUND。
# ★ 批次 3D-3 之后的推荐配置：整个 /api/org-graph/ 前缀一次性切到 Java（无 501、无需按路径灰度）
#   前提只剩一条：Java 侧装配好 LlmClient（否则 /fill-gaps、/extract、/audit-stream 的
#   LLM 通道会 503 / 降级）。批次 3E-1 之后 /api/graph-builder/tools/node-review 也能切了（见下面 D 组）
location /api/org-graph/ { proxy_pass http://JAVA_UPSTREAM; }
# D 组（批次 3E-1 新增）：节点评审。这是**全工程最后一条**无条件 501 出口，交付后已可切换。
#   ⚠ 响应壳是**专有的**（成功 {items,generatedAt} / 失败裸 {error:"一句话"}，不套 {success,data}、
#     没有 error.code），网关**不要**在这里做任何「统一错误壳」的改写
#   ⚠ 请求体**无大小上限**（BodyLimitFilter 只拦 /api/org-graph/），要限流得在这里自己加
#   ⚠ 响应头**源码里的字面量**是 application/json; charset=utf-8（带那个空格，对位 Node 的
#     res.writeHead），不是 Spring 默认的裸 application/json ⇒ 别按 Spring 默认形状去断言；
#     ⚠ 但「分号后那个空格」在真机 wire 上**没有**保住（Tomcat 会重新序列化 Content-Type，
#     批次 V8e 核实；实到 application/json;charset=utf-8，按 RFC 9110 的 OWS 规则两者等价
#     ⇒ **刻意未修**）⇒ 别按「有空格」去逐字断言这一条。
#     ⚠ vector-qa 的 CSV 那一面是**另一回事**：那边靠 server/web/ContentTypeWriter 反射直写
#     Tomcat 的 MimeHeaders 才把 text/csv; charset=utf-8 的空格保住（批次 V8e，见 §7 与 docs/04 §8.2）
#   ⚠ 前提同样是 Java 侧装配好 LlmClient，否则恒 502「AI 审核服务调用失败：未配置 LLM API Key」
location = /api/graph-builder/tools/node-review { proxy_pass http://JAVA_UPSTREAM; }
# C 组：其余（/api/graph-builder/** 里除 node-review 之外的路径）继续走 Node
# E 组（批次 V7 新增）：vector-qa 的 19 个端点已全部实现 ⇒ 这一条前缀**可以整条切**了，
#   但 ⚠ **不可与 Node 双跑**（两侧的 prune 会互删 data/vector-qa/tasks/），
#   ⚠ 网关**别再注入 CORS**（Java 侧自己在 OPTIONS 上写 204 + 三条头，叠加会变成重复头），
#     ✅ V8d 之后**带不带 Origin 都一样**：那三条头由 VectorQaOptionsFilter 在进 DispatcherServlet
#     **之前**答（Spring 的 OPTIONS 默认处理与 CORS 层都轮不到）⇒ 浏览器的真预检也是 204 + 三条头，
#     台账 #277 / docs/05 §12 R10 **已关闭**（用户拍板同源部署 ⇒ 没配 allowed origins，那三条是固定值）。
#     ⚠ 仍**别用 add_header 补**：Access-Control-Allow-Origin 出现两次浏览器直接拒。
#   ⚠ 切之前先在 Java 侧自证两发：curl -i .../api/vector-qa/env 必须 **200**（否则是注册路径拼错了，
#     V8c 已修；此时切 nginx 会让 vector-qa **全域 404**，现场很像「网关分流错了」）；
#     curl -i -X OPTIONS .../api/vector-qa/tasks 必须 **204 + 正好三条 CORS 头**、
#     **且没有 Allow / Accept-Patch**（若拿到 200 + Allow ⇒ vectorQaOptionsFilter 这个 Bean
#     被宿主覆盖了或没装上，V8d 的回归钉是 VectorQaOptionsFilterTest）
#   ⚠ 413 有**两个来源**、形状不同：网关先拦下的是 nginx 自己的 HTML 413，应用层那一发才是
#     {success:false,error:{code:'REQUEST_TOO_LARGE'}}（20MB 上限在 VectorQaRouteContext.body() 里判，
#     与 Node 的 routes/vector-qa.js:87 **同一个 code**）⇒ client_max_body_size 要 ≥20M，
#     否则网关那份会把应用层的壳顶掉（⚠ 原写 PAYLOAD_TOO_LARGE 是文档错，两侧都不是这个串，台账 #274）
location /api/vector-qa/ { proxy_pass http://JAVA_UPSTREAM; }
location /api/ { proxy_pass http://NODE_UPSTREAM; }
```

**批次 3D-3 之后，上面 A~B6 的分组已经不再是必需的**：`/api/org-graph/*` 的 48 个端点
全部实现（台账 **#298** 移除了 `/generate`，本轮再下线 `/audit` 与 `/eval-dataset`，原为 51 个）、
**无条件 501 归零**，所以最省事的方案就是
**Java 版整体接管 `/api/org-graph/` 前缀**（§6 配置块里那条 `location /api/org-graph/`）。
前提是 Java 侧装配好 `LlmClient`——否则 `/fill-gaps`
与 `/extract` 的 LLM 通道会 503、`/audit-stream` 的语义审查会退化成 `warning` 事件
（详见 §2.6 与 `04-integration-guide.md` §6.3）。

⚠ **台账 #297 之后「整前缀一次性切」不再有额外约束**：`builder-agent/**` 已整体移除，
对话建图与 Python 代理都不再是切换前提；SSE 审核流在 `/api/org-graph/audit-stream`，
与其余端点同属一个前缀。唯一的运维注意事项仍是 **SSE 那条要 `proxy_buffering off`**，
否则帧被缓冲在网关、前端进度条一路卡到结束才跳完（§6 里保留了一条可选的正则 location）。

分组表仍然保留，用途变成**回滚粒度**：整体切换后若某条路径出问题，可以按组把它单独指回 Node。
⚠ 回滚时注意「501 当作回退信号」这条老策略**已经失效**——现在没有任何 `/api/org-graph/*`
端点会返回 501，网关必须按**路径**而不是按状态码分流。

**批次 3E-1 之后，全工程已经没有任何无条件 501 出口**：`/api/graph-builder/tools/node-review`
也落地了（§6 配置块里的 **D 组**）。剩下唯一会返回 501 的路径是
`POST /api/org-graph/parse-document` 在**宿主主动排除了 POI / PDFBox** 时对
`.xlsx` / `.docx` / `.pdf` 的**条件性**回落（见 `04-integration-guide.md` §4）——
那条 501 是「能力缺失」信号，不是「未移植」信号，**不要**用它做灰度回退。

**批次 3E-2 之后 Phase 3 全部收尾**：SSE 审核流 `POST /api/org-graph/audit-stream`
也已落地，`/api/org-graph/` 下归 Java 的（方法, 路径）组合是 **52** 个
（台账 #297 把路径从 `builder-agent` 前缀下摘出）。⚠ 其后台账 **#298** 移除 `/generate`、
本轮再下线 `/audit` 与 `/eval-dataset`，当前组合数为 **48**。⚠ 它是全工程**唯一**一个
「状态码恒 200、失败只靠事件表达」的端点，**不能**用状态码做灰度回退判据；
要回滚只能按**路径**把它单独指回 Node。

---

## 7. vector-qa（Phase 4：**✅ 19 个端点已全部实现**，批次 V7）

> ✅ **本章描述的契约已在 Java 侧全部落地（批次 V7，2026-11-12/13）。**
> `/api/vector-qa/**` 的 **19 个端点全部实现**：路由表在 `server/web/VectorQaRouter`（393 行）、
> Servlet 皮在 `server/web/VectorQaController`（104 → **139** 行：V8c 修两级 `@RequestMapping` 的拼接、V8d 抽出 `urlOf`、V8e 让 `Content-Type` 改走 `ContentTypeWriter`）、
> `OPTIONS` 那一发的唯一出口在 `server/web/VectorQaOptionsFilter`（**108** 行，V8d 新增）、
> `Content-Type` 逐字上 wire 的那一层在 `server/web/ContentTypeWriter`（**155** 行，V8e 新增，⚠ org-graph 的 SSE 也共用它）、
> 业务半在 `server/service/VectorQaService`（1380 行）、
> 两条作业队列在 `server/service/VectorQaJobRegistry`（**1280** 行，V8b 加 `cancelAllInFlight()`、V8f 给它加**逐 job 认领**、V8g 把认领 + 取消并进**同一次持锁**）、
> 维护定时器 + **父进程关停保险**在 `server/service/VectorQaMaintenance`（**188** → **296** 行，V8b 装/摘 shutdown hook、V8f 据实纠正两处「天然幂等」的假 javadoc、**V8h** 加「**关停轮次闩**」；互斥由 `VectorQaJobRegistry.cancelAllInFlight()` 的**逐 job 认领**保证，**顺序**由「关停轮次闩」保证——后到那条关停路径必须 join 先到那条的**完整一轮（含日志语句本身）**才返回，否则那行关停日志会写进已被 Spring 停掉的 logback）。
> **验收物 = L 段 golden 182 例逐字节 0 diff**（`vectorqa-routes-golden.json`，
> md5 `b70b488032ccd063d1d799c7241624e6`，见 `03-parity-testing.md` §3.39）——
> 本章下面每一条「必须逐字节满足」的规则都在那 182 例里有对位用例。
> ⚠ **切换口径一行没变**：仍是「`/api/vector-qa/**` **整条前缀一次切**」、**不可与 Node 双跑**
> （两侧的 `prune` 会互删任务目录，§7.6 与 `05-vector-qa-migration-plan.md` §10.2）；
> 什么时候把流量翻过来由宿主网关决定，Java 侧已经就绪。
> **批次 V1a 已交付存储层**（`core/vectorqa/` 4 个类：ID 与正则 / 任务目录读写 / f32 向量文件 /
> JSONL 明细，89 例 golden 0 diff，见 `03-parity-testing.md` §3.26）——它落盘的
> `task.json` 18 键固定序、`vectors.f32` + `vectors.index.json`、`runs/run-<id>/<检查项>.jsonl`
> 与 7 天 TTL 都是本章 §7.4 / §7.5 那些形状规则的**底层事实来源**，但**不改变任何 HTTP 契约**
> （端点数仍是 0，V7a/V7b 才有）。
> **批次 V1b 又交付了文本抽取层**（`core/vectorqa/` 再加 3 个类：工作表视图 / 字段配置 /
> 文本抽取，D 段 113 例 golden 0 diff，见 `03-parity-testing.md` §3.27）。本章 §7.4 的
> **第 9 条**从此有了 Java 侧的纯函数支撑：`config` / `validation` / `preview` / `intent`
> 四个产物的字段名与**键序**都由 `VectorQaConfig.toJson()` / `Validation.toJson()` /
> `VectorQaTexts.Preview.toJson()` / `IntentSummary.toJson()` 逐字产出，
> 「单表时自动补 `config.sheet`」对应 `VectorQaConfig.withSheet(...)`
> （Node 是原地改，Java 的配置不可变 ⇒ 派生新实例，可观察产物相同）。
> ⚠ 但**仍然不改变任何 HTTP 契约**：端点数还是 0，`dryRun` 的 5 键外壳、
> `preview.intent` 的就地挂载、以及 `validation.warnings` 追加 `queryWarnings` 的次序
> 都还在 V7b 的路由层里。
> **批次 V2a 又交付了 CSV 通道**（`core/vectorqa/` 再加 3 个类 + `core/text/JsUtf8`：
> `{sheets}` 工作簿壳与 `summarizeSheets` / `getSheet` 两个纯函数 / `readCsv` 的 Buffer 与
> 字符串两条通道 / 带 `branch()` 的拒绝异常，C 段 **109 例** golden 0 diff：`csv` 87 /
> `workbook` 22，见 `03-parity-testing.md` §3.28）。它撑起的是 §7.1 里**上传测试集**那几个端点
> 的「`.csv` / `.tsv` 文件 → `{name, headers, rows}`」这一步，以及 §7.4 **第 9 条**里
> `config.sheet` 的候选来源（`summarizeSheets` 的产物形状 `{name, headers: filter(Boolean), rowCount}`
> 就是「工作表选择器」渲染的东西，**没有 `rows` 键**）。
> ⚠ 两条与本章有关的后果：① `readCsv` 的表名**恒为 `Sheet1`**（SheetJS 的 `sheet_to_workbook`
> 写死），Node 的 `name || 'csv'` 回落是**死代码** ⇒ 前端若按 `'csv'` 查表恒得 `null`，
> 这一条两侧一致；② `.csv` 里装 **HTML 表格**或 **SocialCalc 存档**时 Node 会走 SheetJS 的
> 旁路解析器**成功返回**，Java 侧**明确拒绝**（台账 **#226**）⇒ V7b 的路由层要把
> `VectorQaTextFormatException.branch()` 翻成一个**明确的 400**（而不是 500），
> ⚠ 原先写的「`zip` / `cfb` 两支会在 **V2b** 改成转交 POI」**已被批次 V2b 证伪、不再执行**
> （台账 **#231**）：实测 `readCsv` 拿 zip 字节时 **Node 自己也抛**（`Bad compressed size` /
> `Unsupported ZIP file`），而 `.xls` 那例 Node 虽然**成功**、走的却**不是** CFB 支
> （`bstrify` 把 `D0` 解出的 U+FFFD 重新 UTF-8 编码 ⇒ 首字节变 `EF BF BD` ⇒ 落 `read_prn`）
> ⇒ 两侧产物逐字相同。转交 POI 会让 Java 在 Node 抛错的地方成功，那是**新**分叉
> ⇒ **`readCsv` 的 `zip` / `cfb` 两支保持明确拒绝**，本章 V7b 那条「`branch()` 翻成明确 400」
> 的要求因此**覆盖全部十三条分支**，没有例外。
> **批次 V2b 又交付了 xlsx 通道**（`server/spi/WorkbookReader` + `server/adapter/PoiWorkbookReader`
> + 从 `PoiXlsxTextExtractor` 提出的 `SheetJsCell` / `SheetJsRange` / `SheetJsGrid`，
> 外加 core 的 `VectorQaBinaryFormats`（`firstbyte` 的 **buffer** 支）与 `JsNumberNode`，
> B 段 **40 例** golden 0 diff，见 `03-parity-testing.md` §3.29）。它撑起的是 §7.1 里
> **上传源表 / 上传测试集**那几个端点的「`.xlsx` → `{name, headers, rows}`」这一步。
> ⚠ 本章要记住三条：
> ① **`raw` 在两条通道指的是不同参数**（台账 **#229**）——`readWorkbook` 两处都不传 ⇒
> `sheet_to_json` 走默认 **true** ⇒ **原始值**（数字是 JSON 数字、布尔是 JSON 布尔、
> 日期是**序列号** `45306.33383101852`），所以 §7.4 里「数值型 ID 可能已丢前导零」那条
> 前端提示**拿得到 `typeof`**；`date1904` 与显式 `numFmt` 在这条通道上**一律不可观察**。
> ② **`!ref` 决定响应形状**（台账 **#232**）：`<dimension ref="A1"/>` 这种**单格 ref 不被
> SheetJS 采纳** ⇒ `headers:[]` / `rows:[]`，与「整张表没有 `<dimension>`」**同形**；
> 而 ref 指到没有格子的区域（`C4:D5`）⇒ `headers:["",""]` / `rows:[["",""]]`。
> 前端「工作表选择器」因此可能收到**空表头数组**，V7b 的路由层不得把它折成 400。
> ③ 新增一个 **SPI Bean 覆盖点 `workbookReader`**（`@ConditionalOnClass(XSSFWorkbook.class)`
> + `@ConditionalOnMissingBean(name = "workbookReader")`，与 `xlsxTextExtractor` **刻意分开**：
> 一个要 `cell.v` **原始值**、一个要 `cell.w` **渲染值**，覆盖时**不能互换**）。
> ⚠ V2b 仍然**不改变任何 HTTP 契约**：端点数还是 **0**，`/api/vector-qa/**` 在 Java 侧仍是 404，
> 要到 V7a/V7b 才有；**零新增第三方依赖**（POI 是批次 2D-2 已引入的 optional 依赖）。
> **批次 V3a 又交付了数值核**（`core/vectorqa/VectorQaMaths`（384 行，九个纯数值函数 +
> `EXACT_PAIR_LIMIT` / `HIST_BIN` / `HIST_BINS` / `FINE_BINS` / `FINE_SCALE` 五个常量）
> + `VectorQaDataset`（188 行，`buildDataset`），F 段 **55 例** golden 0 diff，
> 见 `03-parity-testing.md` §3.30）。它撑起的是 §7.4 里 `headline` / `summary` /
> `items.rows` / `equivalence` 那些**分数、分位数、直方图字段**的产生过程。
> ⚠ 本章要记住四条（**都是「键存在性」之外的「数值形状」事实**）：
> ① 所有分数走 `round4` = `Math.round(v*10000)/10000`，而 `-0.0` 序列化时**必须折成 `0`**
> （走 `JsonValues` 的 JS 数值口径，不是 Jackson 默认）；⚠ 台账 **#234**：「先除后舍」与
> 「先乘后舍」在 `|v| ≥ 1e11` 上分叉，生产只喂 `[-1,1]` 所以够不到，但**重构时不许换序**。
> ② 余弦**每次内积之后**就夹取到 `[-1, 1]`（不是最后统一夹）⇒ 前端拿到的分数**恒在闭区间内**，
> 不会出现 `1.0000000000000002`。
> ③ `quantile` 对**空数组返 `null`**（不是缺席、不是 `0`）⇒ 前端 `describe` 那一族的
> `null` 是**合法值**，V7a 的读端点不得把它过滤掉。
> ④ `Stats.toJson()` 的 **API 形状**是：八个键全是 **JSON 数字**、`NaN` / `±Infinity` 折成
> **`null`**、`-0.0` 折成 **`0`**，而 `count` 也是数字（⚠ golden 里那套 `describeToJson`
> 把八个键**全记成字符串**含 `count`，那是**对拍口径**不是 API 口径，两者刻意分开实现）。
> ⚠ V3a 同样**不改变任何 HTTP 契约**：端点数还是 **0**，`/api/vector-qa/**` 仍是 404；
> **零新增第三方依赖 · 纯 core · 宿主无需注册任何 SPI 或 Bean**（与 V2b 不同，
> V3a 连一个覆盖点都没加）。新登记台账 **#234 / #235 / #236**。
> **批次 V3b-1 又交付了前置纯函数**（`core/vectorqa/VectorQaEquivalence`（370 行）
> + `VectorQaRunParams`（327 行）+ `VectorQaChecks`（363 行，**只有排序判定那半边**），
> G0 段 **159 例** golden 0 diff：`equivalence` 55 / `runparams` 56 / `ranking` 48，
> 见 `03-parity-testing.md` §3.31）。⚠ 这一批虽然**仍然零端点**，却第一次把
> **一批用户直接看得见的中文字面量**搬进了 Java，本章因此多了七条「文案即契约」的事实：
> ① **判定状态的四条文案**（§7.5 表格「判定」那一行）落在 `VectorQaChecks.STATUS_LABELS`
> ——⚠ 它是 `Collections.unmodifiableMap` 包过的 `LinkedHashMap`，**键序即插入序**
> （`correct → wrong → indistinguishable → not_evaluable`），前端状态图例按这个序渲染；
> ② **聚合方式的三个值与顺序**落在 `VectorQaChecks.AGGREGATES`（`max / topkMean / vote`），
> 下拉框按它渲染，`normalizeRunParams` 用 `contains` **严格相等**校验（非法值回落 `max`，不报错）；
> ③ **五条运行参数错误文案**落在 `VectorQaRunParams` 的五个 `ERROR_*` 常量，前端在「开始质检」
> 的表单上**直接渲染**：`候选库至少勾选 1 个字段`、
> `离群文本分级：「较明显」的差值不能大于「明显」的差值`、
> `没有配置分隔符的字段，无法做列内留一法：请「复制为新任务」并为作查询的字段配置分隔符`、
> `查询字段须配置分隔符（留一法在列内比较，一格要能拆出多条文本）：<列名、列名>`
> （⚠ 多个列名用**顿号**连接、且顺序是**配置里的字段序**，不是用户勾选序）、
> `查询至少勾选 1 个字段`；⚠ 五条的**出现顺序与互斥关系**也是契约：
> 候选库 → （`evaluate` 类型在此**早退**）→ 差值分级 → 后三条**互斥**（只出最先命中的那条）；
> ④ **`RunParams` 的 15 个键的顺序**（`PARAM_KEYS`）就是 Node 对象字面量的书写顺序
> （`aggregate → aggregateK → topK → libraryFields → queryFields → useEquivalence →
> excludeNonIntent → minQueries → minTextLength → thinFields → pairWrongRatePct →
> pairLowMarginPct → idLowAccuracyPct → outlierStrongGap → outlierMediumGap`），
> `toJson()` 的键序与它**逐条相同**；⚠ `minQueries` 的缺省值是 **`null`**（「不设下限」），
> 与 §7.5 那条「旧记录里缺席」的口径并存：`null` 与**缺席**是两回事，V7a 的读端点不得互转；
> ⑤ **最近邻组合的 `key` / `label` 形状**由 `VectorQaChecks.nearestCombos` 产出：
> `all>all`（`全部 → 全部`）、`<kind>>all`（`<kind> → 全部`）、`<kind>><kind>`（`<kind> → 仅<kind>`），
> ⚠ **只有 `kinds.length > 1` 才有第三段**，且**不去重**（调用方自己去重）；
> ⑥ **等价 ID 解析的两条告警文案**由 `VectorQaEquivalence` 产出：`第 <n> 行只有 1 个 ID，已忽略`
> （行号**从 1 起**）与 `<k> 个 ID 不在任务中：<id、id…>`（**一条汇总、追加在最后**，
> 最多列 **20** 个，超出补一个 `" …"`——⚠ 后缀**前面带一个空格**）；
> ⑦ **`judge` 的四个产物字段的可空性**：`not_evaluable` 时 `rank` / `correct` / `margin`
> 都是 **`null`** 但 **`bestOther` 照给**；没有 `bestOther` 时状态**硬编码 `correct`**；
> `margin` 是 `correct.score - bestOther.score`（**这个方向**，不是反过来），
> 因此**可以为负**、也可以是 `-0`（序列化折成 `0`）。
> ⚠ V3b-1 同样**不改变任何 HTTP 契约**：端点数还是 **0**，`/api/vector-qa/**` 仍是 404；
> **零新增第三方依赖 · 纯 core · 宿主无需注册任何 SPI 或 Bean**（`@Bean` 总数仍 **19**、
> 覆盖点仍 **17**）。唯一的跨面改动是把 `core/json/JsonValues.isJsWhitespace` 改成 `public`
> （让分隔符扫描复用**同一份** JS 空白字符集，不是新增能力）。新登记台账 **#237–#244**。
> 移植方案、工作量与批次计划见 [`05-vector-qa-migration-plan.md`](05-vector-qa-migration-plan.md)。
> **批次 V3b-2 又交付了文本体检**（`core/vectorqa/VectorQaTextChecks`（420 行，八个 record +
> `shortLabel` + 七个文案常量）+ 共享工具类 `core/json/JsObjectKeys`（118 行），
> I 段 **57 例** golden 0 diff，见 `03-parity-testing.md` §3.32）。⚠ 这一批**仍然零端点**，
> 但它落地的是 `CheckReport.text` 那一整块（前端 `vectorQa.ts:433–439` 的 `text` interface），
> 本章因此多了八条「文案即契约 / 键序即契约」的事实：
> ① **三条 `reasonLabel` 中文文案**落在 `VectorQaTextChecks` 的 `LABEL_*` 常量：
> `占位词（未向量化）`（⚠ **全角括号**）、`与功能名称相同`、以及**模板串** `少于 N 字`
> （`LABEL_SHORT_PREFIX = "少于 "` + `minTextLength` + `LABEL_SHORT_SUFFIX = " 字"`，
> ⚠ 前后各带**一个半角空格**，且 `N` 是**归一之后**的 `params.minTextLength`——
> 用户传 `300` 会回落成 `8` ⇒ 文案跟着变成「少于 8 字」，**不是**「少于 300 字」）；
> ② **三个 `reason` 取值**是 `placeholder` / `same_as_name` / `short`
> （⚠ **下划线**，不是驼峰；而 `summary.thin` 里对应的**计数字段**却是驼峰
> `placeholder` / `sameAsName` / `short` ⇒ 两套命名并存，不能互相推导），
> 且三者是 **`else if`** ⇒ 每行**恰好**带一个 `reason`（占位词行不参与 `else if`，它先于文本扫）；
> ③ **`short` 这个 JSON 键名**（`summary.thin.short`）是契约的一部分——Java 侧 `short` 是
> **保留字** ⇒ record 组件名写成 `shortRows`，但 `toJson()` 必须写回 `short`
> （组件名泄漏到 JSON 就违约）；同理 **`placeholderXX` 的 `XX` 是大写**（不是 `placeholderXx`）；
> ④ **五组键序**都是契约：顶层 `summary / fieldMissing / thin / placeholder`；
> `summary` 内 `fieldMissing / thin / placeholderXX / textCountHistogram / textCountByKind`；
> `thin` 内 `count / placeholder / sameAsName / short / fields / minTextLength`；
> `placeholderXX` 内 `rows / texts / ids`；`missingCount` 内 `missing / missingWithContent`。
> ⚠ 三张明细表的**行**键序还各不相同：`fieldMissing` 是 `column / kind / id / name / otherTexts`
> （**列名打头**），`thin` 是 `id / name / column / kind / text / reason / reasonLabel`，
> `placeholder` 是 `id / name / kind / text`（**没有 `column`**）；
> ⑤ **`summary.fieldMissing` 与 `summary.textCountByKind` 的键序是 JS 的 own-property 序**
> （整数样键提到最前并按**数值**升序，其余保插入序）——⚠ 这两个对象的键来自**用户数据**
> （表格列名 / `config.fields[].kind`），电子表格里叫 `0` / `10` / `2024` 的**数字表头**完全可能。
> 前端的 `Record<string, …>` 用 `Object.keys` 遍历**恰好也是这个序** ⇒ 两侧一致；
> 但**任何把它灌进 Java `LinkedHashMap` 再遍历的中间层都会分叉**，所以 Java 侧统一走
> `JsObjectKeys.order(...)`。⚠ 反过来 **`summary.thin.fields` 是数组**、保 `pick` 之后的
> **config 字段序**（不是用户传入序，红线 #18）⇒ 两种顺序在**同一个产物里并存**，不能互推；
> ⑥ **两张直方图的键在 JSON 里是字符串**（`"0"` / `"3"`，十进制、不带前导零），
> 值是**记录条数**；`textCountByKind` 是**两层**（外层 kind、内层还是条数直方图），
> 与前端 `Record<string, Record<string, number>>` 对上；⚠ 内层键**数值升序**
> （不是插入序），外层键走 ⑤ 的 own-property 序；
> ⑦ **`otherTexts` 的名字是误导**：它数的是 `rec.texts.length`（该 ID 的**全部**文本条数），
> **不是**「除本列以外的条数」⇒ 前端若按字面渲染成「其它列的文本数」会错，
> 这条**照抄 Node**（`missingWithContent` 的判据也是它的 `!== 0`）；
> ⑧ **`name` 恒为字符串**（`rec.name || ''`，⇒ `null` / `undefined` / `0` / `false` 一律**空串**，
> 三张表都一样），`fieldMissing` / `thin` / `placeholder` 三张表在 `records` 为空时都是 `[]`，
> 但 **`summary.fieldMissing` 仍按 `config.fields` 逐列给出 `{missing: 0, missingWithContent: 0}`**
> （不是空对象）⇒ 「一份空报告」与「一份没有列的报告」在契约上是两回事。
> ⚠ V3b-2 同样**不改变任何 HTTP 契约**：端点数还是 **0**，`/api/vector-qa/**` 仍是 404；
> **零新增第三方依赖 · 纯 core · 宿主无需注册任何 SPI 或 Bean**（`@Bean` 总数仍 **19**、
> 覆盖点仍 **17**、无条件 501 仍 **0**）。⚠ 但 `core/json/JsObjectKeys` 是**共享工具类**
> （不属于 vector-qa），第一个非 vector-qa 的调用方应当直接复用它（见 `04-integration-guide.md`）。
> 新登记台账 **#245–#248**，新立**生成器纪律 13**。
> **批次 V3b-3 又交付了易混淆 ID 对与判定汇总**（`core/vectorqa/VectorQaPairs`（1399 行，
> 七个函数 + 十六个 record + 九个常量面 + 两个鸭子类型接口），
> H 段 **95 例** golden 0 diff，见 `03-parity-testing.md` §3.33）。⚠ 这一批**仍然零端点**，
> 但它落地的是 `CheckSummary.looColumns[].idTiers` / `wrongByRank`、`LooRow`（`/items?check=loo&format=raw`）
> 与 `LooByIdRow`（`/items?check=byId&format=raw`）那几整块
> （前端 `vectorQa.ts` 的 `PairRow` / `PairEvidence` / `PairDirection` / `PairsSummary` /
> `LooRow` / `LooByIdRow` 六个 interface），
> 本章因此多了九条「文案即契约 / 键序即契约」的事实：
> ① **`DIAGNOSES` 五级的 `label` + `action` 全是产物**（不是前端自绘）：
> `identical` = 完全相同文本 / 只保留在一个 ID 下或改写；`indistinguishable` = 无法区分 /
> 两边得分相同：检查是否为几乎相同的说法，只保留在一个 ID 下或改写；`mutual` = 双向混淆 /
> 核对两个 ID 是否同义，同义则合并；`oneWay` = 单向混淆 /
> 查看被误判的文本：可能挂错 ID，或对方文本过宽；`lowMargin` = 区分度偏低 / 补充有区分度的说法。
> ⚠ **键序即优先级**（Node 注释：每对只取**第一个**命中的）⇒ 换成 `HashMap` 就会改诊断结果；
> ② **`TIER_LABELS` 三级文案**：必须处理 / 建议处理 / 酌情处理（键序 = `TIERS` = `must` /
> `suggest` / `optional`，而 `TIERS.indexOf(tier)` **就是** `PairRow._sort[0]` ⇒ 换序会改行序）；
> ③ **`EVIDENCE_LABELS` 四条**：完全相同 / 无法区分 / 误判 / 领先幅度偏低
> （键序 = `EVIDENCE_TYPES` = `identical` / `indistinguishable` / `wrong` / `lowMargin`，
> ⚠ 第三个键**复用** `VectorQaChecks.STATUS_WRONG` 这同一个串，不是另写一份字面量）；
> ④ **`idTierLabel` 的五个 ID 分级文案**：全错 / `准确率低于 N%`（**模板串**，
> `N` = 归一后的 `params.idLowAccuracyPct`，⚠ 内插走 **JS 数字串**口径——
> `1e21` 写成 `1e+21`、`0.1 + 0.2` 写成 `0.30000000000000004`，**不是** `Double.toString`）/
> 部分错 / 全对 / 无法评测；⚠ 五个合法 tier 之外的值 Node 返回 `undefined` ⇒
> `JSON.stringify` **把整个 `tierLabel` 键丢掉**，Java 侧必须返回 `null` 并让条件 `put` 缺席；
> ⑤ **`PairRow` 的 18 键行序**是契约：`tier / tierLabel / diagnosis / diagnosisLabel / action /
> aId / aName / aPairs / bId / bName / bPairs / ab / ba / identical / maxRate / conflict /
> evidenceTotal / evidence`，⚠ **没有 `_sort`**——Node 侧排完序就 `delete` 掉了，
> 它泄漏到 JSON 就是违约；
> ⑥ **`PairEvidence` 的 12 键且 `typeLabel` 在线上序的最后**（`type / column / from / text /
> kinds / ownText / ownScore / otherText / otherKinds / otherScore / margin / typeLabel`）
> ——`typeLabel` 是最后一步 `map` 追加的 ⇒ 位置固定；⚠ 前端 interface 把 `typeLabel` 写在
> `type` **之后**，那是 TS 的声明序、**不是**线上序（线上序由 Node 的对象字面量决定，
> 而前端只做 `obj.typeLabel` 取值、不遍历键 ⇒ 不构成冲突，但 Java 侧必须按线上序写）；⚠ `identical` 那条的 `otherScore` 是**硬编码的 1**、
> `column` 与 `ownText` / `ownScore` 是 `null`；
> ⑦ **`LooRow` 的 21 键**（`column / id / name / kind / kinds / text / status / statusLabel /
> rank / correctId / correctScore / correctText / correctKinds / bestOtherId / bestOtherName /
> bestOtherScore / bestOtherText / bestOtherKinds / margin / topk / equivalentCopies`）
> ——⚠ `kinds` / `topk` / `margin` 为 `null` 时是 **JSON `null`**，不是空数组也不是缺席；
> ⑧ **条件键的位置也是契约**：`IdAccuracy` 的 `topkHits` **夹在 `accuracy` 与 `meanMargin` 中间**
> （`topK == 0` 时整个键**缺席**，不是写成 `0` 或 `null`）；`IdTiers` 的键序是 **`ID_TIERS`**
> （`zero / low / partial / full / none`）而**不是**数据里的出现顺序、缺席的分级**补 0**，
> `lowAccuracyPct` **排在最后**；`IdHealthRow` 是在 `IdAccuracy` 之上**追加**
> `tier` / `tierLabel` / `confusedWith` 三个键；
> ⑨ **内部字段不外泄**：产物里的 `ab` / `ba`（`PairSide`）只有 **4 键**
> （`evaluated` / `wrong` / `indistinguishable` / `lowMargin`），内部另外三个累加量
> （`problems` / `rate` / `lowRate`）**不进** JSON；`conflict` 行是 **3 键** `a / b / count`，
> 其中 `a` / `b` 是 `kinds.join("/")` 的串（⚠ 分块的 key 也是它，而 A/B 会**翻面**：
> 同一对 kind 组合按「谁在前」归一到同一个 tally）；`sharedRows` 行是 **5 键**
> `text / idCount / ids / names / kinds`；`buildPairs` 返回的 `summary` 是 **10 键**
> （`total / must / suggest / optional / involvedIds / sharedTexts / sharedTextIds /
> wrongRatePct / lowMarginPct / lowMarginMax`）——⚠ 而前端 `PairsSummary` interface 是 **11 键**，
> 多出来的 `ids` 由 `runChecks`（`checks.js:630` 的 `pairs: { ids: records.length, ...pairs.summary }`）
> **前置**上去 ⇒ 属 **V3b-4**（✅ **已落地**：G 段 32 例逐字钉住 `pairs` 的 **11 键**、且 `ids` **恒在最前**），
> `buildPairs` 自己**不产** `ids`（两侧都不能提前加）。
> ⚠ `summary` 里 `wrongRatePct` / `lowMarginPct` 是**原样回显**入参（归一之后、**不过** `round4`），
> **只有** `lowMarginMax` 过 `round4`（红线 #6）；⚠ `pairLowMarginPct` 的归一化区间是
> **`[0, 50]`** 而不是 `[0, 100]`、缺省 **5**，`pairWrongRatePct` 是 `[1, 100]`、缺省 **50**
> （红线 #18），而 `pairLowMarginPct > 0` 才算 `lowMarginMax`、否则它整个是 `null`。
> ⚠ V3b-3 同样**不改变任何 HTTP 契约**：端点数还是 **0**，`/api/vector-qa/**` 仍是 404；
> **零新增第三方依赖 · 纯 core · 宿主无需注册任何 SPI 或 Bean**（`@Bean` 总数仍 **19**、
> 覆盖点仍 **17**、无条件 501 仍 **0**）。⚠ 唯一的跨面改动是把 `VectorQaMaths.describeValues`
> 的排序核提成**公共** `sortValues(double[])`（V3b-4 的 `interVals` 会复用同一处实现）。
> ⚠ 另有一条**调用方必须知道的隐式前置条件**（台账 **#249**）：`buildPairs` 的留一法行里
> `bestOtherId` 非空时 `bestOtherKinds` **必须**非 `null`，否则 Node 抛 `TypeError`、
> Java 抛 NPE——**这是预期行为，不许兜**。
> 新登记台账 **#249–#251**（其中 **#250** 是本批抓出的**真实移植缺陷**：
> `ConflictTally` 的 `count` 初值一度是 `1` ⇒ 冲突列每种组合整体多 1）。
>
> **批次 V3b-4 又交付了库内质检的十项明细**（`core/vectorqa/VectorQaChecks` 补完 `runChecks`
> （363 → **1390 行**）+ 新建 `VectorQaMatrixWriter`（**157 行**，对应 `checks.js:347–:361` 的
> `openMatrixWriter`）+ `VectorQaCsvExport`（**45 行**，V3b-4 只装 `csvCell`，**十一张**导出表留 V3b-5），
> golden 加 **G 段 `checks` 27 例**、机械抽取串加 **4 条**（`runChecksSource` 是 **288 行全文**）
> ⇒ core **67** 条、两份累计 **83** 条。**十一条「键序即契约 / 文件即契约」的事实**
> （G 段 27 例 + `runChecksSource` 双重钉住）：
> ① `summary` **八键**：`scale` → `distribution` → `nearest` → `duplicates` → `looColumns`
> → `pairs` → `outliers` → `text`；`details` **十一键**：`nearest` → `duplicates` → `loo`
> → `looById` → `pairs` → `sharedTexts` → `outliers` → `coverage` → `fieldMissing`
> → `thinTexts` → `placeholderTexts`（导出下拉就是按这个序渲染的）。
> ② `summary.looColumns[]` **17 键**：`column` → `kind` → **展开** `summarizeJudged` 的 11 键
> → `equivalentCopies` → `idTiers` → `wrongByRank` → `coverage`。⚠ 展开的**位置**就是键的位置，
> Java 侧用 `setAll` 复刻，挪一格前端表头就错位。
> ③ `summary.pairs` **11 键**：`{ ids: records.length, ...pairs.summary }` ⇒ `ids` **在最前**
> （V3b-3 记的「前端 11 键 vs `PairsSummary` 10 键」那一格差就在这里补齐，
> `buildPairs` 自己仍**不产** `ids`）。
> ④ `details.nearest[]` **14 键**（`combo` → `comboLabel` → `status` → `id` → `name` → `kind`
> → `text` → `bestSameText` → `bestSameScore` → `nnId` → `nnName` → `nnText` → `nnScore` → `gap`），
> `status` 只有 `tie` / `miss` 两个值，`gap` = `nnScore - bestSameScore`（**可为负**）且过 `round4`。
> ⑤ `details.outliers[]` **11 + 3 键**：`severity` / `severityLabel` / `looWrong` 三个键
> **恒在最后且按这个序**——Node 是先建 11 键的字面量、排完序再逐个赋值 ⇒ Java 侧必须用
> 「中间态 + 事后补齐」（`OutlierDraft`）而不是一个大 record 构造器。
> ⑥ `looWrong` 是**三态**：该 `(id, text)` 在留一法里评测过 ⇒ `true` / `false`；没评测过
> （`not_evaluable`）或压根不在任何查询列 ⇒ **`null`**（key 是 `id` + NUL + `text`）。
> 而 `summary.outliers.inLooWrong` 数的是**严格** `=== true`（`null` 不算）。
> ⑦ `summary.outliers` **8 键**，其中三个档位计数键的**键序来自 `SEVERITIES`**
> （`strong` → `medium` → `mild`），与语料里哪一档先出现**无关**；分级是「先比 `strongGap`、
> 再比 `mediumGap`、否则 mild」的两级三元链（都用 `>=`），且比的是 `round4` **之后**的 `gap`。
> ⑧ `details.coverage[]` **8 键** + `summary.looColumns[].coverage` **6 键**：`belowMin` 在
> `minQueries` 为 `null` **或 0** 时是 `null`（JS 真值判据），`category` 是四分类
> `no_query` / `single_query` / `below_min` / `ok`，判据顺序**不能换**（先 0 条、再 1 条、
> 再低于 `minQueries`）；`textCount` / `libraryCount` 数的是该 ID 的**条目**不是文本数。
> ⑨ `details.looById[]` = `{column, ...idHealth.rows[i]}` ⇒ **`column` 在最前**；`details.loo`
> 是**按查询列分段**的 flatMap（同一列的行相邻、列序 == `queryFields` 序），
> **不是**留一法的产生顺序。
> ⑩ `summary.distribution` **5 键**，`inter` 在近似分支**多一个** `approximate: true`
> （精确分支没有该键），`method` 是 `exact` / `histogram-1e-4` 两值之一；`histogram` **4 键**
> （`binWidth` 0.02 / `from` **-1** / `intra` / `inter`，两个数组恒 100 格）。
> ⚠ 另有一条**数值口径**：`s > intraMedian` 在同 ID 一条两两对都没有时比的是 **`s > 0`**
> （JS 把 `null` 折成 0），不是「跳过统计」；`kindOf.get(column) || column` 对**空串** kind
> 也退回列名。⚠ 红线 #18 的**近似分支本体在这一批第一次真跑**（`docs/05` §12 R3 关闭）：
> 三千万对的阈值造不出真语料 ⇒ 生成器改用「把 `EXACT_PAIR_LIMIT` 换成 3 的 `checks.js` 副本」，
> Java 侧走 `runChecks` 的**五参重载**（第五参只为对拍存在，生产一律走两参 / 四参）。
> ⑪ 相似度矩阵是**独立的文件契约**（不是 JSON）：UTF-8 **BOM 只在开头一次**、行尾恒 **CRLF**、
> 前两行是「两个空单元格 + 每列的 ID」与「两个空单元格 + 每列的原文」（⚠ `['','',…].join(',')`
> 只有**两个**前导逗号，台账 **#252** 就是把它写成了三个）、每个相似度恒 `toFixed(6)`
> （`-0` → `0.000000` **不带**负号、`-1e-9` → `-0.000000` **带**负号、`0.1234565` → `0.123456`
> ⇒ 必须走 `JsNumbers.toFixed`，`String.format` 会在中点上给另一半）；落盘先写 `<file>.tmp`、
> `close()` 才**改名**，异常路径 `abort()` 关句柄并删 tmp ⇒ 正文件要么完整、要么不存在。
> ⚠ V3b-4 同样**不改变任何 HTTP 契约**：端点数还是 **0**，`/api/vector-qa/**` 仍是 404；
> **零新增第三方依赖 · 纯 core · 宿主无需注册任何 SPI 或 Bean**（`@Bean` 总数仍 **19**、
> 覆盖点仍 **17**、无条件 501 仍 **0**）。新登记台账 **#252**（本批抓出的**真实移植缺陷**：
> 矩阵表头多写一个前导逗号 ⇒ 表头两行各多一个空列，数据行反而是对的）。
>
> **批次 V3b-5 又交付了 CSV 导出面**（`core/vectorqa/VectorQaCsvExport` 45 → **668 行**，
> 对应 `checks.js:975–:1026` 的 **52 行 Node**：`pct` / `directionText` / `conflictText` /
> `evidenceText` / `BY_ID_COLUMNS` / `DETAIL_COLUMNS` / `toCsv`；golden 加 **K 段 `csvexport`
> 30 例**、机械抽取串加 **7 条** ⇒ core **74** 条、两份累计 **90** 条）。
> **五条「列序即契约」的事实**（K 段 30 例 + 7 条机械抽取串双重钉住）：
> ① **导出列就是端点 12 / 13 的响应形状**：`GET …/runs/:runId/items` 的 `columns` 是
> `DETAIL_COLUMNS[check].map(([key, label]) => ({key, label}))`（**只取前两元**，getter 不进响应），
> 而 `display` 行由**同一批 getter** 算出（`get ? get(r) : r[key]`，⚠ `undefined` 折成 **`null`**
> 而**不是**空串）；`GET …/runs/:runId/export` 直接 `res.end(toCsv(raw, columns))`
> ⇒ **列序 == 表头序 == `display` 的键序**，三处同源（`routes/vector-qa.js:791` / `:818` / `:830`）。
> ② **11 个表名逐字进 400 文案**：`check` 不在表里时是
> `check 须为 nearest / duplicates / loo / looById / pairs / sharedTexts / outliers / coverage / fieldMissing / thinTexts / placeholderTexts 之一`
> （`Object.keys(all).join(' / ')`）⇒ **键序不只是导出下拉框的序，还是错误文案的序**（V7 逐字照抄）。
> ③ `DETAIL_COLUMNS` 是 **11 张表 / 101 列**（⚠ **不是「十张」**——那个数字的真实来源是
> `BY_ID_COLUMNS` 的 **10 列**被混成了表数，台账 **#254**），逐表列数 `nearest` 13 / `duplicates` 5 /
> `loo` 16 / `looById` 13 / `pairs` 15 / `sharedTexts` 5 / `outliers` 13 / `coverage` 8 /
> `fieldMissing` 4 / `thinTexts` 5 / `placeholderTexts` 4；`BY_ID_COLUMNS` 是**跨文件共享**定义
> （`evaluate.js:167` 的 `oosById` 直接 `.concat` 它 ⇒ **V4 复用同一份**，不许抄第二份）。
> ④ **CSV 字节契约**：UTF-8 **BOM 只在开头一次**、行尾恒 **CRLF（最后一行也有）**、分隔符半角逗号、
> 表头取 **`label`**（不是 `key`）且照样过 `csvCell`；数组列一律用**中文分号 `；`** 连接，
> `pairs` 的 `evidence` 列在导出时**再截一次** `slice(0, 3)`（label 里的「前 3 组」与
> `EVIDENCE_EXPORT_LIMIT` **同源**）；⚠ 与端点 14 的相似度矩阵是**两套各自私有**的 BOM/EOL 常量
> （Node 侧也是两处各写一遍字面量，合并会让两条互不相干的路径共享改动面）。
> ⑤ **同一个 `null` 在导出路径上有三种写法**：`pct` 把 `null` / `undefined` 折成**空串**
> （`accuracy` 列走它）、`meanMargin` **不带** getter ⇒ 它的 `null` 由 `csvCell` 兜成空串、
> 而 `evidenceText` 的两个得分是**模板插值** ⇒ `null` 写成字面量 **`null`**（**不是**空串）。
> ⚠ 由此得出一条**反向验证结论**（台账 **#256**）：`pct` 在 **CSV 路径上是冗余的**
> （`csvCell` 已经兜住 nullish）⇒ 去掉它产物恒等；但它仍**必须照抄**，因为
> `BY_ID_COLUMNS` 是共享定义、`evaluate.js` 的 `oosById` 也用它，且「有没有 getter」本身就是
> K 段钉住的契约（多一个 getter 就多一次函数调用）。
> ⚠ V3b-5 同样**不改变任何 HTTP 契约**：端点数还是 **0**，`/api/vector-qa/**` 仍是 404；
> **零新增第三方依赖 · 零新类 · 纯 core · 宿主无需注册任何 SPI 或 Bean**（`@Bean` 总数仍 **19**、
> 覆盖点仍 **17**、无条件 501 仍 **0**）。⚠ 但 **`checks.js` 到此整文件清零**
> （1061 行全部有 Java 对应物，`module.exports` 那 34 行由 `CHECKS_EXPORTS_SOURCE` 机械抽取看守）。
> 新登记台账 **#254–#257**（**#254** 是六处文档「十张」错误的根因，**#255** 新立**生成器纪律 14**：
> CSV 面的值必须编成 `[类型标签, 字面量]` 二元组，**#257** 是两条反向验证 harness 事故）。
>
> **批次 V4 又交付了库外评测**（新增主类 `core/vectorqa/VectorQaEvaluate`，**1013 行**，
> 对应 `evaluate.js` 的 **161 行代码**（整文件 172 行）：`parseTestset` / `runEvaluate` /
> `rejectionSweep` / 它自己那份 `DETAIL_COLUMNS`；golden 加 **J 段 `evaluate` 53 例**、
> 机械抽取串加 **7 条** ⇒ core **81** 条、两份累计 **97** 条）。
> **四条与 HTTP 契约直接相关的事实**（V7 要逐字照抄）：
> ① **评测运行有它自己的一套明细表名**：`run.type === 'evaluate'` 时端点 12 / 13 的 `check`
> 白名单是 **`oos` / `oosById` / `oosReject` 三个**（`Object.keys(E.DETAIL_COLUMNS).join(' / ')`），
> 与库内质检那 **11 个**表名**互不相交** ⇒ 400 文案也是两套，Java 侧
> `VectorQaEvaluate.detailColumns` 的报错文案含这三个表名（`未知的明细表：<t>（可选：oos、oosById、oosReject）`，
> ⚠ 用**中文顿号**而不是 ` / `，因为 Node 那条路径的文案在 `routes/vector-qa.js` 里另写一遍，
> V7 落地时以路由那份为准）。逐表列数 **oos 15 / oosById 11 / oosReject 9 = 35 列**。
> ② **`oosById` 的前 10 列与库内质检的 `looById` 共享同一批列定义**（Node 是
> `C.BY_ID_COLUMNS.concat([['topkHits', '前k名命中']])`）⇒ Java 侧 `oosByIdColumns()` 直接
> `addAll(VectorQaCsvExport.BY_ID_COLUMNS)`、**不抄第二份**，且**不需要** `lift`
> （行类型同为 `IdAccuracy`）。⚠ 台账 **#256** 那条「`pct` 仍必须照抄，因为 `evaluate.js:167`
> 的 `oosById` 也 `concat` 它」的**预言在这一批兑现**：`accuracy` 列去掉 `pct` 现在会让
> **J 段的 `display` 投影**变红（`null` 与 `''` 在 `display` 里**可区分**，因为 `display` 走的是
> `get ? get(r) : r[key]` 而**不过** `csvCell`）⇒ **N01 由 ⓒ 转 RED**，而 `pairs.maxRate`
> 那处（**N02**）仍只有 CSV 一条路径 ⇒ **仍是 ⓒ**。
> ③ **`summary` 的键集随样本形状变**：有正样本时 **21 个键**、只有负样本时 **17 个键**，
> 差集恰是 `excludedExpected` / `negativeTop1` / `positiveTop1` / `rejection` 四个；
> 且 `excludedExpected` **紧跟在 `rank` 之后**（`...judged` 展开之后、`negativeTop1` 之前）
> ⇒ 前端读的是**键序无关**的字段，但 golden 逐字全比 ⇒ 键序也是契约。
> ④ **`toCsv` 不在 evaluate 里**（Node 侧走 `C.toCsv`）⇒ Java 侧 `detailCsv` 委托
> `VectorQaCsvExport.toCsv`，而 `oos.topk` 那一列的 getter 要调 `joinTopk` ⇒
> `joinTopk` 由 `private` 放宽成**包内可见**（**刻意**的可见性放宽，不是疏漏；
> `lift` / `joinConfused` / `joinEvidence` 仍 private）。
> ⚠ V4 同样**不改变任何 HTTP 契约**：端点数还是 **0**，`/api/vector-qa/**` 仍是 404；
> **零新增第三方依赖 · 纯 core · 宿主无需注册任何 SPI 或 Bean**（`@Bean` 总数仍 **19**、
> 覆盖点仍 **17**、无条件 501 仍 **0**；⚠ 与 V3b-5 不同，本批**新增 1 个主类**）。
> ⚠ **`evaluate.js` 到此整文件清零** ⇒ `tools/vector-qa/` 七个文件里只剩 `embed.js`（**V5**）
> 与 `worker.js`（**V6**）。**红线不新增也不关闭**（20 条里仍只剩 17 / 19 / 20 与第 12 条的
> 三值逻辑那一半，属 V6/V7）。
> ⚠ **V5（`embed.js` 整文件 134 行 / 103 行代码）已交付** ⇒ 七个文件里**六个已清零**，
> 只剩 `worker.js`（105 行，**V6**）。Java 侧新增 **4 个主类 / 766 行**
> （`VectorQaEmbed` **517** + `VectorQaException` **135** + `VectorQaEmbeddingPort` **62**
> + `VectorQaEmbeddingAdapter` **52**；⚠ **后三个原计划里都没有**）。
> ⚠ **V5 对 HTTP 契约的唯一影响是「把推断变成实测」**：端点数还是 **0**、
> `/api/vector-qa/**` 仍是 404、**零新增错误码**（`embed.js` 用的五个码
> `EMBEDDING_DISABLED` / `CANCELLED` / `EMBED_FAILED` / `DIM_MISMATCH` / `CACHE_INCONSISTENT`
> 全在 §7.3 那 15 个之内）、**响应外壳与响应头一个字节没动**；
> 但 §7.3 那一行「向量化与缓存 500」把 **`DIM_MISMATCH` 归错了档**（实测 **400**，
> 因为四个抛出点都没传第三个实参 ⇒ 落 JS 默认值）⇒ **本轮据实修正**，台账 **#260**。
> ⚠ **零新增第三方依赖 · 第八次连续纯 core · 零新 Bean / 零新 SPI 注册**（`@Bean` 总数仍 **19**、
> 覆盖点仍 **17**、无条件 501 仍 **0**）——`VectorQaEmbeddingPort` / `VectorQaEmbeddingAdapter`
> 只是普通接口与普通类、**尚未装配**，注册成 Bean 是 **V7b** 的事。
> ⚠ **红线不新增也不关闭**（§6 那 20 条里**没有一条**讲 `embed.js`；第 **12** 条剩下的
> 三值逻辑仍在 `worker.js:59` ⇒ 属 **V6**）。
> ⚠ 还有一处**契约读法**是 V5 才弄清的（详见 §7.3）：`embed.js` 的五个错误有**两条出口**——
> **异步 job 路径**上被 route 的 `catch` 吃掉、写进**任务记录**（`t.error = {code, message}`
> + `t.embedding.consistency = e.consistency || null`），**`statusCode` 压根用不到**；
> **同步路径**上（上传测试集的两个守卫）才走 `fail` → `sendError` 按 `statusCode` 定 HTTP 码。
> ⇒ 前端读的是**任务记录里的 `error.code` / `embedding.consistency`**，不是 HTTP 错误体。
> ⚠ **反向验证 118 处 → 106 RED + 6 条可证明等价（ⓒ）+ 3 条不可达的防御分支（ⓓ）
> + 3 处「变异面已消除」**（第一轮 114 处 97 RED + 17 GREEN；17 条里 **6 条是语料缺口**
> ⇒ 补 **6 例** golden 后全部转红、**6 条给出等价证明**、**3 条是不可达的防御分支**、
> **3 处变异面在扫描前就已被改掉**；累计 **680 → 798 处** = **763 RED + 29 ⓒ + 3 ⓓ + 3 消除**，
> 「跑绿先怀疑夹具」累计 **119 → 125**），新登记台账 **#260–#262**。
> ⚠ 契约面**没有**因此变化：补的 6 例全在既有的 `embed` 段之内，
> 且**四个错误文案逐字照抄**（`graph-builder 的 embedding 未启用，请按 graph-builder 的方式配置向量模型 Key`
> 在 Node 侧**写了两遍、不共用常量** ⇒ Java 侧收成一个 `MSG_EMBEDDING_DISABLED`；
> `已取消` 恒为这两个字、前端只认 code；`第 <k+1> 段有文本未返回向量`；
> `缓存与当前模型不一致（抽检「<text>」余弦 <rounded>[，<reason>]）`——⚠ 那个可选的
> `，<reason>` 走的是**真值**判断，`reason` 为 `0` / `''` / `false` / `null` / 缺席**五种**都不挂）。
> ⚠ **反向验证 115 处 → 109 RED + 6 条可证明等价（ⓒ）**（第一轮 99 RED + 16 GREEN；
> 16 条里 **10 条是语料缺口** ⇒ 补 **9 例** golden 后全部转红，**6 条给出等价证明**；
> 累计 **565 → 680 处** = **657 RED + 23 ⓒ**，「跑绿先怀疑夹具」累计 **103 → 119**），
> 新登记台账 **#258–#259**。**#259** 记的是两条**夹具缺陷**：① 生成器把
> `runEvaluateWideLibraryVote` 的投影写成 `result.summary.judged`——`runEvaluate` 用
> `...judged` **展开**、产物上压根没有 `judged` 这个键 ⇒ `assertNoUndefined` 把整例
> **改判成一条 `throws`**（golden「合法却什么都没观测到」，与 #245 同源而方向相反）；
> ② `B01`（`libraryIdx` 去掉 `break`）在 **C1 上不可观测**——`extractTexts` 的 `byText` 是
> **按行（按 ID）**建的 ⇒ C1 的「人工客服」是 H 的 `问题` 与 I 的 `答案` 两个**各自单列**的
> item ⇒ 得靠新语料 **MF1**（同一个 ID 的两列写同一条文本）才转红，且**只有 `topkMean`
> 观测得到**。⚠ 契约面**没有**因此变化：补的 9 例全在既有的三个表名与 35 列之内。
> 本章的作用**曾经是契约冻结**、现在是**已实现的验收记录**：前端
> （`web/src/api/vectorQa.ts`，**39 个 interface**）**一行没改**，
> 下面每一条都是 Java 实现**已经逐字节满足**的验收条件（L 段 182 例为证）。
>
> ⚠ **§2 的端点覆盖表统计口径**：那里统计的是 `/api/org-graph/*` 的 48 个 + `node-review` 1 个
> = **49 个**（台账 **#298** 移除 `/generate`、本轮再下线 `/audit` 与 `/eval-dataset` 之后；
> 此前为 51 + 1 = 52），本章的 19 个**仍单独计数**
> （两个前缀、两套响应壳、两条网关分组）⇒ **全工程端点数 49 → 68**（§2 末尾那行统计已同步；
> `00-migration-plan.md` 与 `README.md` 同）。

### 7.1 端点表（19 个）

前缀 `/api/vector-qa`，Node 侧路由表在 `routes/vector-qa.js:932`（`:param` 段匹配，段数必须相等）。

| # | 方法 | 路径 | 请求体 / 查询参数 | `data` 形状 |
| --- | --- | --- | --- | --- |
| 1 | GET | `/env` | — | `{enabled, provider, model, dim}` |
| 2 | GET | `/tasks` | — | `TaskListItem[]`（**调用即触发一次惰性过期清理**） |
| 3 | POST | `/tasks` | `{fileName, base64, name?}` | `{taskId, expiresAt, task}`；只接受 `.xlsx` |
| 4 | GET | `/tasks/:id` | — | `TaskDetail`（`task.json` 全部键 + 末尾追加 `activity`） |
| 5 | DELETE | `/tasks/:id` | — | `{taskId, deleted:true}` |
| 6 | PUT | `/tasks/:id/config` | `{config, dryRun?}` | 非 dryRun `{task, validation, preview}`；dryRun `{dryRun:true, config, validation, preview, intent}` |
| 7 | PUT | `/tasks/:id/intent` | `{intentColumn, intentValues, dryRun?}` | `{task, validation, intent}` 或 dryRun 形状 |
| 8 | POST | `/tasks/:id/embed` | — | `{task, position}` |
| 9 | POST | `/tasks/:id/cancel` | — | `{embedding:boolean, testsets:number, runs:number}` |
| 10 | POST | `/tasks/:id/runs` | `RunParams` 的部分键 | `{runId, status, position}` |
| 11 | GET | `/tasks/:id/runs/:runId` | — | `RunDetail`（run 文件全部键 + 末尾 `progress`、`position`） |
| 12 | GET | `/tasks/:id/runs/:runId/items` | `check`、`page`、`pageSize`、`q`、`format=raw`、`f.<字段>=<值>` | `{check, page, pageSize, total, columns:[{key,label}], rows}` |
| 13 | GET | `/tasks/:id/runs/:runId/export` | 同 12（无分页） | **CSV 下载**（裸响应，不套外壳） |
| 14 | GET | `/tasks/:id/matrix` | — | **CSV 下载**（流式，带 `Content-Length`） |
| 15 | POST | `/tasks/:id/testsets` | `{fileName, base64}` | `TestsetSummary` + `position`；接受 `.xlsx` / `.csv` |
| 16 | POST | `/tasks/:id/testsets/:tsId/evaluate` | `RunParams` 的部分键 | `{runId, status, position}` |
| 17 | PUT | `/tasks/:id/equivalence` | `{text, fileName?}` | `{equivalence, warnings?}` |
| 18 | GET | `/tasks/:id/equivalence/suggest` | `excludeNonIntent` | `EquivalenceSuggestion` |
| 19 | POST | `/tasks/:id/clone` | — | `{taskId, expiresAt, task}` |

`position` 的口径：**0 = 正在执行**，`n = 队列里第 n 位`（`queue.indexOf(job) + 1`）。

### 7.2 响应壳与响应头（⚠ 与 `/api/org-graph/*` 有三处不同）

| 项 | vector-qa | `/api/org-graph/*` |
| --- | --- | --- |
| `Content-Type` | `application/json;charset=utf-8`（**分号后无空格**） | `application/json; charset=utf-8`（带空格） |
| 请求体上限 | **20MB** 固定（`MAX_BODY_BYTES`） | 默认 1MB / 白名单 64MB |
| 未匹配路由 | 404 `VECTOR_QA_NOT_FOUND`「接口不存在」 | 404 `ORG_GRAPH_ROUTE_NOT_FOUND` |

- 成功：`{success:true, data:<handler 返回值>}`，`Cache-Control: no-store`。
- 失败：`{success:false, error:{code, message[, details]}}`；`details` **只在有值时才出现**。
- 未识别异常：500 + `VECTOR_QA_INTERNAL_ERROR`，服务端打整栈日志（响应里不含栈）。
- ⚠ **上表那行「未匹配路由」有个前提（批次 V8c）**：`VECTOR_QA_NOT_FOUND` 是 `VectorQaRouter`
  **自己**答的，前提是 Spring 真的把这一发派给了 `VectorQaController.dispatch`。
  V7 把方法级 `@RequestMapping` 写成绝对前缀 ⇒ 与类级**拼接**成
  `/api/vector-qa/api/vector-qa/**` ⇒ 19 个端点全部落到 `GlobalExceptionHandler`，
  真机看到的是 **404 `ORG_GRAPH_ROUTE_NOT_FOUND`** + 日志 `No mapping for GET /api/vector-qa/env`。
  ⇒ **看到 `ORG_GRAPH_ROUTE_NOT_FOUND` 就等于「vector-qa 一条都没注册上」**，
  不等于「这条前缀被 org-graph 吃了」；注册面由 `VectorQaControllerMappingTest`（6 例）钉住，
  见 `03-parity-testing.md` §3.41 与台账 **#276**。
- `OPTIONS`（前缀本身与任意子路径）：**204** + `Access-Control-Allow-Origin: *` +
  `Access-Control-Allow-Methods: GET, POST, PUT, DELETE, OPTIONS` +
  `Access-Control-Allow-Headers: Content-Type`，**空体**、**无 `Content-Type`**、
  **无 `Allow` / `Accept-Patch`**（多一条头就是分叉，golden 逐字比）。
  ⚠ 已确认由 **Java 侧保留**这三条头（`05-vector-qa-migration-plan.md` §0 C5）⇒
  **宿主网关不得在同一前缀上重复注入 CORS 头**，否则浏览器会因为
  `Access-Control-Allow-Origin` 出现两次而直接拒绝。
  ⚠ **答这一发的不是 controller，是一个 `Filter`**（批次 **V8d**，台账 **#279**）：
  `server/web/VectorQaOptionsFilter`（第 **27** 个 `@Bean @ConditionalOnMissingBean`，
  Bean 名 `vectorQaOptionsFilter` = 覆盖点）在**进 `DispatcherServlet` 之前**把它交回
  `VectorQaRouter`，状态码与三条头**全部来自 router**（Filter 自己一个字面量都不抄）、
  **不读请求体**（对位 Node 在 `parseBody` 之前就 `writeHead`）、
  **只拦这一条前缀**（org-graph 那 49 个端点没有 `OPTIONS` 短路，不能替它们答）。
  为什么非得有个 Filter：方法级注解**不写** method 列表时，spring-webmvc **6.1.14** 会把
  `OPTIONS` 判成不匹配、交给 Spring 自己的 `HttpOptionsHandler` ⇒ **200 + `Allow`**，
  `dispatch` 一次都不跑；而**写全** method 列表虽然能进 `dispatch`，
  `FrameworkServlet.doOptions` 又会**补一条** `Allow` ⇒ 两条路都违反「正好三条头」。
  ✅ **顺带把台账 #277 关闭了**：带 `Origin` + `Access-Control-Request-Method` 的
  **浏览器真预检**现在也是 **204 + 那三条**（Filter 跑在 Spring 的 CORS 层之前，
  `PreFlightHandler` 与第 0 位 CORS 拦截器都轮不到）；用户已拍板**同源部署**
  ⇒ **不需要**配 allowed origins（那三条是 golden 里的固定值，不按 `Origin` 算）。
  ⚠ **运维口径**：宿主若**覆盖**这个 Bean（比如平台自带统一 CORS 网关），`OPTIONS` 会退回
  `DispatcherServlet` 那条路 ⇒ 现象是 **200 + `Allow`** 而不是 204；回归钉是
  `VectorQaOptionsFilterTest`（**9 例**），见 `03-parity-testing.md` **§3.42**。
- 两个下载端点（13、14）自己写响应，**不套外壳**：
  `Content-Type: text/csv; charset=utf-8`（⚠ **分号后那一个空格是逐字契约**：批次 **V8e** 之前
  真机 wire 上是 `text/csv;charset=utf-8`，被 Tomcat 重新序列化吃掉了；现在由 `ContentTypeWriter`
  保住，回归钉是 `ContentTypeWriterTest` 的 `csvDownloadPinsTheWireLiteral`，
  见 §1 那条与 `03-parity-testing.md` **§3.43**）、`Cache-Control: no-store`、
  `Content-Disposition: attachment; filename="<非 \x20-\x7e 折成 _，且 " 与 \ 也折成 _>"; filename*=UTF-8''<encodeURIComponent>`。
  **前端只读 `filename*`**（`vectorQa.ts:611` 的正则），ASCII 那半段是给浏览器的兜底。
  矩阵下载额外带 `Content-Length`（流式）。
- CSV 正文 = `\uFEFF`（BOM）+ 每行 `\r\n` 结尾（**末尾也有一个 `\r\n`**）。

### 7.3 错误码

15 个 `VECTOR_QA_*`（括号内是 Node 侧出现次数，可当作覆盖度参考）：
`STATUS_INVALID`(10)、`BAD_REQUEST`(8)、`PARSE_FAILED`(6)、`CANCELLED`(6)、`DIM_MISMATCH`(5)、
`NOT_FOUND`(4)、`EMBEDDING_DISABLED`(4)、`TASK_BUSY`(3)、`EMBED_FAILED`(3)、`CONFIG_INVALID`(3)、
`TASK_NOT_FOUND`(2)、`DATA_DIR`(2)、`CACHE_INCONSISTENT`(2)、`INTERRUPTED`(1)、`INTERNAL_ERROR`(1)。

- ⚠ `NOT_FOUND`（资源/接口不存在）与 `TASK_NOT_FOUND`（任务 ID 不存在）是**两个码**，不能合并。
- 复用既有码：413 `REQUEST_TOO_LARGE`「请求体超过 20 MB」、400 `REQUEST_JSON_INVALID`「JSON 请求体无效」
  （两个都已在 `core/error/ErrorCodes.java:71`、`:72`）。
- `VECTOR_QA_CONFIG_INVALID` 的 message 是 `validation.errors.join('；')`（**中文分号**），
  且带 `details:{validation}`（`preview.uniqueTexts` 为 0 时是 `details:{validation, preview}`）。
- 状态码口径：业务态冲突一律 **409**（`STATUS_INVALID` / `CANCELLED` / `TASK_BUSY`），
  参数与解析 **400**，缺失 **404**，向量化与缓存 **500**（`EMBED_FAILED` /
  `CACHE_INCONSISTENT`），未启用 embedding **503 语义但用 400+`EMBEDDING_DISABLED`**。
  ⚠ **`DIM_MISMATCH` 原先被本行归在 500 那一档，实测是 400 ⇒ 批次 V5 据实修正**（台账 **#260**）。
  判据是 Node 侧**四个**抛出点**一个都没传第三个实参**：`embed.js:87`（`embedAll` 的行间/与配置）、
  `embed.js:116`（`embedQueries` 的配置守卫）、`embed.js:129`（`embedQueries` 的行守卫）、
  `routes/vector-qa.js:859`（上传测试集时的守卫）⇒ 全部落到 `VectorQaError` 的
  **JS 默认参数 `statusCode = 400`**（`routes/vector-qa.js:60` 的 `fail(code, message, statusCode = 400, details)`
  同口径）。
  ⚠ 这一条现在**不再是推断**：V5 的 **E 段 79 例** golden 把五个码的
  `code` / `statusCode` / `message` 三件套**逐字钉死**了（`embedErrorShape` 一例拍**九键**：
  `name` / `ownKeys` / `string` / `code` / `statusCode` / `message` / `consistency` /
  `isVectorQaError` / `isError`），Java 侧对位是 `VectorQaException` 的
  `CODE_*` / `STATUS_DEFAULT = 400` / `STATUS_CONFLICT = 409` / `STATUS_SERVER = 500` 三组常量
  ⇒ **V7a 落地路由时直接复用，不要再照本表推断**。
  ⚠ **五个码的实测状态码一览**：`EMBEDDING_DISABLED` **400** / `CANCELLED` **409** /
  `EMBED_FAILED` **500** / `DIM_MISMATCH` **400** / `CACHE_INCONSISTENT` **500**；
  另 ⚠ **`CACHE_INCONSISTENT` 是唯一挂额外字段的**——Node 侧 `err.consistency = consistency`
  直接挂在**异常对象**上（`embed.js:98`，⚠ **不是** `error.details`）
  ⇒ Java 侧 `VectorQaException.consistency()`，其余四个码**恒为 `null`**；
  它是 own-enumerable 的，所以 `Object.keys(err)` 的键集从 `[code, statusCode]`
  变成 `[code, statusCode, consistency]`（`ownKeys()` 就是钉这个的）。
  ⚠ **`statusCode` 只在同步路径上可观测**——这一点原先没写清，V5 实测补上：
  `embed.js` 的五个错误有**两条完全不同的出口**。
  ① **异步 job 路径**（`runTaskEmbedding` / `runTestsetEmbedding`）：错误被 route 的 `catch`
  **吃掉、写进任务记录**而**不是**变成 HTTP 响应——`routes/vector-qa.js:410` 写
  `t.error = {code: e.code || 'VECTOR_QA_EMBED_FAILED', message: e.message}`、
  `:414` 写 `t.embedding.consistency = e.consistency || null`（⚠ **`|| null`**：
  四个不挂 `consistency` 的码在这里**显式落成 `null`**，而不是键缺席）；
  测试集那条更简（`:438`：`s.error = e.message`、`s.errorCode = e.code || 'VECTOR_QA_EMBED_FAILED'`，
  ⚠ **没有 `consistency`**）⇒ 这条路径上 **`statusCode` 压根用不到**，
  `EMBED_FAILED` / `CACHE_INCONSISTENT` 的 **500** 只在**异常对象自身**上可观测。
  ② **同步路径**（`routes/vector-qa.js:858` 上传测试集时的 `EMBEDDING_DISABLED` 守卫、
  `:859` 的 `DIM_MISMATCH` 守卫）：走 `fail(...)` ⇒ `sendError`（`:66–:73`）
  按 `statusCode` 定 HTTP 状态码、响应体是 `{success:false, error:{code, message}}`
  （⚠ `error.details` **只在 `fail` 传了第四个实参时才有**，这两个守卫都没传）
  ⇒ **`DIM_MISMATCH` 的 400 是在这条路径上实测到的**。
  ⚠ 于是 `EMBEDDING_DISABLED` 那个「**503 语义但用 400**」的说法在两条路径上**都成立**
  （`embed.js:44` / `:114` 与 `routes:858` 都没传第三个实参）。
  ⚠ **V5 零新增错误码**：五个码全在上面那 15 个之内 ⇒ **本章的契约面一个字节都没变**；
  变的是「哪些数字是**实测**的、哪些还是**推断**的」。

### 7.4 ⚠ 十条「键存在性 / 形状」规则（核对前端 39 个 interface 的产出）

字段名与嵌套结构 Java 侧照 TS 抄即可；**真正容易错的是「哪些键在什么条件下缺席」**——
写错的后果是前端拿到 `undefined` 而不是报错，极难发现。逐条的 Node 位置见
`05-vector-qa-migration-plan.md` §3.4。

1. `GET /tasks/:id` = `{...task, activity}`：`activity` **恒存在**且**排在最后**。
2. `activity.embedding` / `activity.testsets[]` 把进度**摊平**进同一层；
   `activity.runs[].progress` 却是**嵌套**的 `{done,total}` 或 `null`——同一函数两种形状。
   `testsets[]` 的 `tsId` 排在最前。
3. `headline` 有**三种形状**：evaluate 型 6 键；check 型有 `looColumns` 时是 `{loo:[…]}`；
   没有时是**平铺**的 4 键（**没有 `loo` 键**）。
4. `zeroIds`、`pairsMust`/`pairsSuggest`/`pairsOptional`/`sharedTexts`、`outliersStrong`
   都是**条件缺席**（不是 `null`），用于兼容旧运行记录。
5. `runs[]` 里的 `intent` 是**剥掉 `excludedIds`** 后的副本（其余键序保留）；`null` 原样传。
6. `GET …/runs/:runId` = `{...run, progress, position}`：两个键**追加在末尾**，无作业时都是
   **`null`**；而 `summary` / `detailCounts` 只有 `done` 才有 ⇒ 其余状态**缺席**。
7. `TaskListItem` 是**投影**：`preview` 只留 3 键、`embedding` 只留 3 键且门禁是
   「`embedding` 存在**且**有 `model`」、`runs` / `testsets` 是**数字**（条数）不是数组。
8. 测试集有**两种形状**：磁盘上的 `testsets/<id>.json` 含 `rows` / `vectors`，
   `task.json` 里的摘要不含；`errorCode` **只在失败时追加**。
9. `PUT …/config` 的 dryRun 返回 **5 键**；`intent` 还会**就地挂到 `preview.intent`**
   （仅当 preview 与 intent 都为真）；单表时服务端**自动补 `config.sheet`**，返回的是补过的那份。
10. 明细过滤是 `q` + **`f.<字段>=<值>`** 前缀约定（要求键长 > 2），按**原始行**精确匹配
    （`hasOwnProperty` + `String()` 比较），而 `q` 是按**格式化后的显示值**做小写包含匹配。

⚠ **V3a 补充：数值面的四条「值形状」事实**（不改上面**十条**的计数——那十条是 V0 冻结的
「键存在性」规则，这四条是批次 V3a 落地数值核时钉死的「值怎么写」规则，见本章开头 V3a 那段）：
分数恒 `round4` 且 `-0.0` → `0`、余弦恒夹在 `[-1, 1]`、`quantile` 空数组返 **`null`**（合法值，
不许过滤）、`Stats` 的 `NaN` / `±Infinity` → **`null`** 而 `count` 是**数字**。
⚠ 另记一条**生成器纪律**（台账 **#236**，新立**纪律 12**）：结果表**一律用数组不用对象**——
JS 的「整数样对象键」会被提到最前并按数值升序排，而 Jackson 的 `ObjectNode` 保插入序 ⇒
`quantile` / `histogramIndex` / `round4` 三张表在 golden 里都是 `[输入, 输出]` 二元组的数组。
这条对**响应契约同样成立**：V7a 实现读端点时，凡是「以数字当键」的映射都必须按 Node 的
整数键升序输出，不能照 Java 的插入序。

### 7.5 状态机字面量（前端直接渲染中文）

| 面 | 取值 | 中文 |
| --- | --- | --- |
| 任务 | `uploaded` / `configured` / `embedding` / `ready` / `failed` / `interrupted` | 已上传 / 已配置 / 向量化中 / 向量已生成 / 向量化失败 / 已中断 |
| 运行 | `queued` / `running` / `done` / `failed` / `cancelled` / `interrupted` | —（前端自绘） |
| 判定 | `correct` / `wrong` / `indistinguishable` / `not_evaluable` | 正确 / 误判 / 无法区分 / 无法评测 |
| ID 对分级 | `must` / `suggest` / `optional` | 必须处理 / 建议处理 / 酌情处理 |
| 离群分级 | `strong` / `medium` / `mild` | 明显 / 较明显 / 轻微 |
| 聚合方式 | `max` / `topkMean` / `vote` | —（前端自绘） |
| 薄弱文本 | `placeholder` / `same_as_name` / `short` | 占位词（未向量化） / 与功能名称相同 / 少于 N 字（**模板串**，N = 归一后的 `minTextLength`） |
| ID 体检 | `zero` / `low` / `partial` / `full` / `none` | 全错 / `准确率低于 N%`（**模板串**，N = 归一后的 `idLowAccuracyPct`）/ 部分错 / 全对 / 无法评测 |

⚠ `RunParams` 的 `excludeNonIntent` / `pairWrongRatePct` / `pairLowMarginPct` /
`idLowAccuracyPct` / `outlierStrongGap` / `outlierMediumGap` 六个键在**旧运行记录里是缺席的**
（不是 `null`）⇒ Java 序列化必须保持缺席，前端靠 `?:` 判可选。

⚠ **「判定」与「聚合方式」两行自批次 V3b-1 起在 Java 侧有了落点**：
`VectorQaChecks.STATUS_LABELS`（四条中文文案 + 键序）与 `VectorQaChecks.AGGREGATES`
（三个值 + 顺序），两者的**值与顺序**都由 golden 的 `statusLabelsConstant` /
`aggregatesConstant` 两例 + 机械抽取的源码串双重钉住（见 `03-parity-testing.md` §3.31）。
⚠ **「薄弱文本」一行自批次 V3b-2 起在 Java 侧有了落点**：三个 `reason` 取值与三条
`reasonLabel` 文案落在 `VectorQaTextChecks` 的 `REASON_*` / `LABEL_*` 七个常量上
（⚠ `reason` 是**下划线**、`summary.thin` 的计数字段是**驼峰**，两套命名并存），
由 golden 的 I 段 57 例 + 机械抽取的 `textChecksSource` 双重钉住（见 `03-parity-testing.md` §3.32）。
⚠ **「ID 对分级」与「ID 体检」两行自批次 V3b-3 起在 Java 侧有了落点**：
`TIERS` / `TIER_LABELS` / `ID_TIERS` 三组常量 + `idTierLabel` 的五个文案
（含 `准确率低于 N%` 这个模板串）都落在 `VectorQaPairs` 上，
由 golden 的 H 段 **constants 4 例 + `idTierOf` 3 例 + `idTierLabel` 3 例** +
机械抽取的 `tiersSource` / `tierLabelsSource` / `idTiersSource` / `idTierOfSource` /
`idTierLabelSource` 五条源码串双重钉住（见 `03-parity-testing.md` §3.33）。
⚠ V3b-3 还顺带把**「诊断五级」与「证据四类」**这两张前端直接渲染的文案表也落了地
（`DIAGNOSES` 的 `label` + `action`、`EVIDENCE_TYPES` + `EVIDENCE_LABELS`），
它们不在上面这张枚举表里，但在 §7 开头的九条事实里（①③④）。
其余三行仍在 Node 侧，但要分两半看：⚠ **「任务」与「运行」两行的中文文案不在
`tools/vector-qa/store.js` 里，而在 `routes/vector-qa.js:36`** ⇒ 属 **V7a** 的路由层；
V1a 落地的只是**取值**那一半（`VectorQaStore` 写 `task.json` 的 `status: "uploaded"` 等，
A 段 89 例已钉）。⚠ **「离群分级」一行自批次 V3b-4 起也在 Java 侧有了落点**：
`SEVERITIES` / `SEVERITY_LABELS`（三个文案 `明显` / `较明显` / `轻微`）落在 `VectorQaChecks` 上，
由 golden 的 G 段 `severitiesConstant` 1 例 + 机械抽取的 `severitiesSource` /
`severityLabelsSource` 两条源码串双重钉住；同一批还落地了**离群三档的判据**
（`gap >= outlierStrongGap` → `>= outlierMediumGap` → 否则 mild，比的是 `round4` 之后的值）
与 `nearest[].status` 的 `tie` / `miss`、`distribution.method` 的 `exact` / `histogram-1e-4`、
`coverage[].category` 的四分类（见 `03-parity-testing.md` §3.34）。
⇒ 这张枚举表的**六行全部在 Java 侧有落点**，只剩「任务 / 运行」两行的**路由层文案**属 V7a。

### 7.6 网关与并存

```nginx
# vector-qa：整条前缀一次切到 Java（✅ 已确认，禁止与 Node 双跑）
location /api/vector-qa/ {
    proxy_pass http://JAVA_UPSTREAM;
    client_max_body_size 32m;   # 请求体上限 20MB，base64 后正文更大
}
```

- ⚠ **禁止双跑**：`GET /tasks` 每次都会惰性清理过期任务，而「是否正在忙」只认**本进程**的
  作业表 ⇒ 两个实现并行时，一方会把另一方**正在跑的**过期任务整目录删掉。
  这条前缀**不接受逐端点灰度**（与 `/api/org-graph/*` 的分组灰度口径不同）。
  真要灰度只能按数据目录隔离（给 Java 配独立的 `VECTOR_QA_DATA_DIR`）。
- 数据目录两边**同构**（`<data>/vector-qa/tasks/<taskId>/…`）⇒ 指同一份卷即可**无缝接管历史任务**；
  接管瞬间所有「进行中」的作业按 Node 既有语义显示 `interrupted`（**不是回归**），
  向量化的断点目录 `embed-partial/seg-*.json` 同样能续跑。
- 回滚：`location` 指回 Node 即可，无需数据迁移；⚠ **不要按状态码触发回滚**
  （vector-qa 没有 501 出口，除了 POI 缺席时上传端点那一处条件性 501）。
- ⚠ **切网关前先在 Java 侧确认注册路径（批次 V8c）**：
  `curl -i http://127.0.0.1:<port>/api/vector-qa/env` 必须是 **200**；
  若是 **404 `ORG_GRAPH_ROUTE_NOT_FOUND`** + 日志 `No mapping for GET /api/vector-qa/env`，
  说明两级 `@RequestMapping` 拼错了（§7.2 与 `03-parity-testing.md` §3.41）
  ⇒ **此时切 nginx 会让 vector-qa 全域 404**，且故障现场很像「网关分流错了」。
- ⚠ **切网关前再自证一发 `OPTIONS`（批次 V8d）**：
  `curl -i -X OPTIONS http://127.0.0.1:<port>/api/vector-qa/tasks` 必须是
  **204 + 正好三条 CORS 头**、**且没有 `Allow` / `Accept-Patch` / `Content-Type`**；
  若拿到 **200 + `Allow: GET,HEAD,POST,PUT,PATCH,DELETE,OPTIONS`**，说明
  `vectorQaOptionsFilter` 这个 Bean **被覆盖了或没装上**（§7.2 那条与 §3.42）
  ⇒ 此时切 nginx，前端所有 vector-qa 调用**都会被浏览器挡住**（预检的形状不对）。
- ⚠ **切网关前再自证一发 CSV 下载的响应头（批次 V8e）**：
  `curl -sD- -o /dev/null 'http://127.0.0.1:<port>/api/vector-qa/tasks/<id>/runs/<runId>/details/checks/export'`
  的 `Content-Type` 必须是 **`text/csv; charset=utf-8`**（**分号后有且只有一个空格**）；
  若是 `text/csv;charset=utf-8`，说明 `ContentTypeWriter` 的反射**降级**了
  （宿主换了非 Tomcat 容器，或升级 Tomcat 后 `ResponseFacade#response` 字段名变了）
  ⇒ 功能不受影响（RFC 9110 的 OWS 规则下两者等价），但**逐字对拍会红**（§1 那条与 §3.43）。
- ⚠ **优雅关停时日志里必须出现那一行、且只出现一次（批次 V8e + V8f + V8h）**：`kill -TERM` 之后 stdout 应有
  **`[vector-qa] 关停：已取消在跑/排队作业 N 个`**（有在跑或排队的作业时），
  `grep -c` 的结果应为 **1**。
  若**行为全对**（作业取消、盘上 `cancelled`、无孤儿进程）**但这行不见了**，
  说明 `VectorQaLogSink.SYSTEM` 被换回了 `System.Logger`——JDK 内建的 `LoggerFinder` 把它接到
  JUL 上，而 `LogManager$Cleaner` 会在关停时刻 `reset()` 掉所有 JUL handler ⇒ **桥被拆、日志静默丢失**
  （`03-parity-testing.md` **§3.44**、台账 **#282**）。
  ⚠ **但「换对门面」只解决了一半（批次 V8h）**：`logging.register-shutdown-hook` **缺省就是 `true`** ⇒
  `LogbackLoggingSystem` 的 `LoggerContext.stop()` 挂在 Spring `SpringApplicationShutdownHook` 的**第 ③ 步**，
  而 `destroyMethod = "stop"` 跑在**第 ① 步**（`closeAndWait` 同步关上下文）**里面** ⇒ 上下文一关完 logback 就死了。
  **V8f–V8g 那两版真机上这行是 0 行**（行为面全对）：hook 那一路先抢到作业、`stop()` 数到 **0**
  **毫秒级返回** ⇒ logback 在 t+ε 被停，而 hook 那一路 t+5 s 才写 ⇒ **落进死 appender**。
  现在由 `VectorQaMaintenance` 的「**关停轮次闩**」挡住（join 上界 `ROUND_JOIN_MILLIS ≈ 11 s`）；
  ⚠ 若宿主**覆盖** `vectorQaMaintenance` 这个 Bean，join 语义随之消失 ⇒ 顺序得由平台自己保证
  （`03-parity-testing.md` **§3.47**、台账 **#288**、`04-integration-guide.md` §5.6 第五条陷阱）。
  ⚠ 若这行打了**两行**（同一毫秒、线程名分别是 `[tor-qa-shutdown]` 与 `[ionShutdownHook]`），
  说明 `VectorQaJobRegistry.cancelAllInFlight()` 的**逐 job 认领**被去掉了：**V8f 之前**真机就是两行——
  JVM shutdown hook 与 Spring 的 `destroyMethod` 同一毫秒并发，而 `cancelTaskWork` 对**活跃**运行
  只置 `cancelled` 标志、**不清** `runActive` ⇒ 两路都数到同一个作业（取消本身幂等 ⇒ **行为无害**，
  但 SIGTERM / 5 s 等待各来一遍 ⇒ **关停墙钟可能翻倍**）。回归钉是 `VectorQaMaintenanceTest`
  的 **13** 例（含两颗**并发交错**的、一颗**取消原子性**的与一颗**关停顺序**的），
  见 `03-parity-testing.md` **§3.45 / §3.46 / §3.47**、台账 **#284 / #286 / #288**。
- ⚠ **优雅关停时「排队那条」也必须当场落 `cancelled`、且不许被顺手启动（批次 V8g）**：
  关停时若同时有**一条活跃 + 一条排队**的运行，两条都必须是 `cancelled`，
  且 `pgrep -af VectorQaWorkerMain` **只应看到那一个**子进程（不许在关停期间**新起**一个）。
  若排队那条停在 `queued`（要等下次启动的 `StartupReconciler` 才收敛成 `interrupted`）、
  或关停瞬间冒出第二个子进程，说明 `cancelAllInFlight()` 的**认领 + 取消**不再在**同一次持锁**里：
  取消活跃运行会让 waiter 走 `finishRun` → `runActive = null` → **`pumpRuns()`**，
  把排队那条**提起来并真启动**；而按 `taskId` 逐个取消的第二轮若恰好在 `job.child` 还没赋值那一刻
  看到它 ⇒ 置了 `cancelled` 却**一发 `terminate()` 都发不出去** ⇒ 白起一个子进程（真机上是孤儿，
  只能靠 worker 的父 PID 看门狗自退）。⚠ 这个窗口只有几微秒 ⇒ **间歇性**（沙箱实测约 1/11），
  Node 单线程天生没有它。回归钉是 `cancellingTheActiveRunMustNotPumpTheQueuedOne`
  （用 `signalDelayMillis` 把窗口放大成必然命中），见 `03-parity-testing.md` **§3.46**、台账 **#286**。
- ✅ **跨域真预检那条已知分歧已关闭（台账 #277 ⇒ #279）**：V8d 之后带 `Origin` +
  `Access-Control-Request-Method` 的**浏览器真预检**也是 **204 + 三条头**（Filter 跑在 Spring 的
  CORS 层之前）⇒ **同源与跨域都能过**。用户已拍板**同源部署**，所以 Java 侧**没有**配 allowed origins。
  网关仍然**不要**用 `add_header` 补 CORS 头——`Access-Control-Allow-Origin` 出现两次浏览器直接拒。
- ⚠ **关停面（批次 V8b）**：`systemctl stop` / `kill -TERM` 打给 Java 进程时，
  `vector-qa-shutdown` hook 会**先取消在跑与排队的作业**（活跃的发 SIGTERM、等
  `kill-wait-millis`（缺省 **5000**）不退再升级 SIGKILL；排队的**立刻**写终态 `cancelled`；
  ⚠ **V8g** 起这一段对 `pumpRuns()` 是**原子**的 ⇒ 取消活跃运行不会把排队那条「顺手拉起来」），
  再关守护定时器 ⇒ 盘上**不会**留下 `status:"running"` 的僵尸运行。
  用 systemd 托管时 `TimeoutStopSec` 要 **> 10 s**（SIGTERM 等 `kill-wait-millis` 5 s + 升级 SIGKILL 后再等 5 s；⚠ 两条队列都是**全局串行**的 ⇒ 同时至多**一个**计算子进程，**不是** 5 s × N；⚠ **V8h** 起 `stop()` 还会**阻塞**到本轮关停做完（含 join，上界 ≈ **11 s**）⇒ 墙钟可能比 V8g 那版**多几秒**，但**不会翻倍**），建议 **60**
  否则 systemd 会在 hook 跑完之前把整个进程组 `SIGKILL` 掉 ⇒ 又变回孤儿。
  ⚠ `kill -9` 打给父进程时 hook **不会跑**，此时靠子进程自己轮询父 PID（**1 s**）退出（**2**），
  盘上停在 `running`、由下次 `GET /tasks` 的 reconcile 收敛成 `interrupted`（Node 同语义）。
  真机验证步骤见 `../V9-host-runbook.md` §5。
### 7.7 计算子进程（批次 V6）：错误文案面与退出码

⚠ **V6 零新增错误码**——`worker.js` 抛的是**普通 `Error`** 而**不是** `VectorQaError`
（整个文件只 `require` 了 `fs` / `store` / `texts` / `checks` / `evaluate` 五件，
**没有** `embed.js`，而 `VectorQaError` 定义在 `embed.js:22`）⇒ **§7.3 那张 15 个
`VECTOR_QA_*` 的表一个字节都没变**。本节记的是**另一套契约面**：子进程的
**文案 / 退出码 / IPC 消息 / 运行记录键序**——它们**不经过 HTTP**，
消费者是父进程（**V7b** 的 `VectorQaJobRegistry`）与运维脚本。

#### 四句文案（⚠ 逐字照抄，连 CLI 那句 `node tools/vector-qa/worker.js` 都不许「就地更正」）

| 文案 | Node 出处 | Java 落点 | 触发条件 |
| --- | --- | --- | --- |
| `运行记录不存在` | `worker.js:29` | `VectorQaWorker.ERROR_RUN_MISSING`（`VectorQaWorker.java:68`） | `if (!run)`：**JS 真值**判据 ⇒ JSON 的 `null` / `0` / `""` / `false` **四个假值全算「不存在」**（不是「键缺席」一种） |
| `任务数据不完整（缺少 task.json / texts.json / 向量文件）` | `worker.js:33` | `VectorQaWorker.ERROR_TASK_INCOMPLETE`（`VectorQaWorker.java:71`） | `!task \|\| !extracted \|\| !vectors`：**三件缺任一件**（⚠ 是 `\|\|` 不是 `&&`），文案里**两个斜杠段**一个都不能少 |
| `测试集不存在或尚未向量化` | `worker.js:52` | `VectorQaWorker.ERROR_TESTSET_MISSING`（`VectorQaWorker.java:74`） | 只在 `run.type === 'evaluate'` 那一支：`!ts \|\| !Array.isArray(ts.vectors)` |
| `用法：node tools/vector-qa/worker.js <任务目录> <运行ID>` | `worker.js:83` | `VectorQaWorkerMain.ERROR_USAGE`（`VectorQaWorkerMain.java:60`） | `!dir \|\| !store.validSubId(runId)`：空串与缺参都是 JS 假值 |

⚠ **第四句是「照抄不改」的典型**：Java 侧跑的明明不是 `node`，但这条文案存在的意义是
**给人一条能直接粘进终端的复现命令**，而 Node 版仍在生产上跑 ⇒ 改了就等于
**改坏了运维手册**。反向验证的 `M01`（就地更正成 `java VectorQaWorkerMain`）因此必须红。

⚠ **另有一句 Java 独有的文案**：`运行记录不是对象`（`VectorQaWorker.java:179`）。
Node 侧那条路径抛的是**内建 `TypeError`**（`run.status = …` 写在字符串/数组/数字上），
两侧**只比「抛了没有」不比文案**（M1 的 `workerRunStringRecordThrows` 等四例）；
Java 侧不能靠 `ClassCastException` 兜，因为 `ObjectNode` 的强转点必须先判 `isObject()`
⇒ 显式补一句。⚠ **它不是错误码**，`§7.3` 那张表里**不该出现**。

#### 三个退出码 + SIGTERM 的 143

| 场景 | 退出码 | Node | Java |
| --- | --- | --- | --- |
| 成功 | **0** | `process.exit(0)`（`worker.js:86`） | `EXIT_OK`（`VectorQaWorkerMain.java:71`） |
| 任何异常 | **1** | `process.exit(1)`（`worker.js:101`） | `EXIT_FAILED`（`VectorQaWorkerMain.java:73`） |
| 父进程消失（IPC 断开） | **2** | `process.on('disconnect', …)`（`worker.js:81`） | `EXIT_DISCONNECTED` + `Runtime.halt`（`VectorQaWorkerMain.java:75`） |
| 被 SIGTERM 取消 | **143** | = 128 + 15，**JVM 与 Node 同口径** | 同（实测，见 `04-integration-guide.md` §8.1 ③） |

⚠ **`1` 与 `2` 不能撞码**：`2` 的语义是「**父进程没了**，作业是被连带杀掉的」，
父进程侧据此把运行记录标成 `interrupted` 而**不是** `failed`；反向验证的 `M03`
（`EXIT_FAILED` 改成 `2`）因此必须红。⚠ **SIGTERM 那条路径盘上停在 `running`**
（终态没机会写）⇒ 父进程**必须**自己补写 `cancelled`，这条归 **V7b**
（✅ 已实现；**V8b** 起 JVM 关停那一路也复用同一个 `cancelAllInFlight()`）。
⚠ `EXIT_DISCONNECTED` 走的是 `Runtime.halt` 而**不是** `System.exit`：
`System.exit` 会跑 shutdown hook、可能被卡住，而「父死子亡」的全部意义就是**不留孤儿**。

#### stdout 的三种消息（= Node 的 IPC 通道）

| 消息 | 形状 | Node | Java |
| --- | --- | --- | --- |
| 进度 | `{"type":"progress","done":N,"total":M}` | `worker.js:47` | `VectorQaWorker.progressMessage`（`MESSAGE_PROGRESS` 在 `VectorQaWorker.java:89`） |
| 完成 | `{"type":"done"}` | `worker.js:85` | `VectorQaWorkerMain.doneMessage`（`MESSAGE_DONE` 在 `:66`） |
| 失败 | `{"type":"error","message":"…"}` | `worker.js:99` | `VectorQaWorkerMain.errorMessage`（`MESSAGE_ERROR` 在 `:69`） |

⚠ **五条口径**：
① **键序也是契约**：`error` 那条恒为 `type` 在前、`message` 在后；
② **`message` 存的是 `e.message` 而**不是** `{code, message}` 对象**——Node 侧就是
`run.error = e.message`（`worker.js:93`），所以运行记录里的 `error` 是**字符串**，
这一点与 §7.3 的 `error:{code,message}` 响应壳**完全不同形**，别混；
③ **发送守卫是两个析取项**：`typeof process.send === 'function' && process.connected`
（`worker.js:23`）⇒ Java 侧对位是 `channel != null`；
④ **节流是严格 `>`**：`done === total || now - lastSent > 500`
（`worker.js:47`，`PROGRESS_THROTTLE_MS` 在 `VectorQaWorker.java:86`）⇒
恰好 **500 ms 不发**，且 `done === total` 那一项**无条件发**（保证最后一条进度一定到）；
⚠ 被节流吃掉的那些回调**不会**把 `lastSent` 推后（`lastSent = now` 写在 `if` **里面**）。
⑤ **`console.error(e.stack || e.message)`（`worker.js:100`）走 stderr**，
所以 stdout 上**永远只有紧凑 JSON 行**；父进程侧解析不出的行必须
**转进 stderr 缓冲**（`ForkedJvmVectorQaWorker.handleStdoutLine`）而不是丢掉。

#### 运行记录的键序（前端轮询 `GET /tasks/:id` 时直接看到）

| 时刻 | 键数 | 键序 |
| --- | --- | --- |
| 中途（先写 `running`） | **12** | `runId, type, testsetId, status, params, equivalence, intent, createdAt, startedAt, finishedAt, error, pid` |
| 终态（成功） | **13** | `runId, type, testsetId, status, params, equivalence, intent, createdAt, startedAt, finishedAt, error, summary, detailCounts` |

⚠ **四条容易写错的口径**：
① **`summary` / `detailCounts` 排在 `error` 之后**——它们是**新增**键，按写入顺序追加；
而 `startedAt` / `finishedAt` / `error` 是**既有**键（`store` 建运行记录时就带 `null`），
**`put` 不移动既有键的位置**。⇒ 反向验证的 `W11`（`startedAt` 与 `pid` 的赋值顺序对调）
是**可证明等价**的变异：`pid` 是新键，两种顺序都追加在末尾。
② **终态是 `delete run.pid`（键消失）而**不是**置 `null`**（`worker.js:75`）⇒
前端靠 `'pid' in run` 判「还在跑吗」，置 `null` 会让它**永远以为在跑**。
③ **`error` 相反**：终态是 `run.error = null`（**键恒在**，`worker.js:74`）⇒
`error` 键要能区分「缺席」与「为 null」，golden 用哨兵串 `'@absent'` 钉这一点。
④ **失败终态只有四个动作**：`status = 'failed'` / `error = e.message` /
`finishedAt = …` / `delete pid`（`worker.js:92–95`）⇒ **不写 `summary`、不写 `detailCounts`**，
键数**回到种子的 11 键**（`store` 建运行记录时就有
`runId, type, testsetId, status, params, equivalence, intent, createdAt, startedAt,`
`finishedAt, error` 十一个键，那三个动作改的都是**既有**键 ⇒ 一个键都不新增，
`pid` 又被删掉）。
⚠ 那个内层 `catch` 是**空块**（`worker.js:98`，注释写「写失败状态也失败时，由父进程按退出码标记」）
⇒ Java 侧同样**一个字都不打**；最典型的触发方式是 `dir` 缺参（`Path.of(null)` 直接 NPE）。

⚠ **`detailCounts` 的键集 = 十一张明细表**（`coverage` / `duplicates` / `fieldMissing` /
`loo` / `looById` / `nearest` / `outliers` / `pairs` / `placeholderTexts` / `sharedTexts` /
`thinTexts`），与 §7.4 那张 `DETAIL_COLUMNS` 表**同源**；库外评测那一支只有**三张**
且**从不生成矩阵**（见 `03-parity-testing.md` §3.38 的 M3 分组）。

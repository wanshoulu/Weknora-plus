# 模块映射：JS 源文件 → Java 类

状态图例：✅ 已移植 · 🟡 部分移植（缺口见备注） · ⬜ 未移植（返回 501） · ➖ 不移植 · 🗑 曾移植、现已删除
（⬜ 的含义按前缀分两种：`/api/org-graph/*` 曾返回 501，**批次 3E-2 之后已归零**；
⚠ **批次 V7 之后这条已经不成立了**——`/api/vector-qa/**` 的 **19 个端点全部实现**，全工程再没有 ⬜ 行；未匹配的 `/api/vector-qa/**` 是 **404 `VECTOR_QA_NOT_FOUND`「接口不存在」**，见 `05-vector-qa-migration-plan.md` 与 `02-api-contract.md` §7）

> ⚠ **批次 3A 自带的内网离线信封已整体删除**（不是废弃、不是关掉）：`core/llm/offline/` 11 个类、
> `core/embedding/OfflineEmbeddingClient`、`server/adapter/ClasspathOfflineConfigStore` 与两份
> `config/offline-model.json`、`offlinemodel-golden.json` 及其十个对拍类、`MODEL_MODE` /
> `OFFLINE_MODEL_*` 四个环境变量与 `graph-builder.llm.{mode,offline-*}` 五个属性都不在了。
> 下文指向这些东西的行状态列已改 **🗑**，备注只保留「当时怎么做的」；**上面这段就是删除清单**
> （逐项落在下文各 🗑 行的备注里），环境变量与属性的现状见 `04-integration-guide.md` §7 配置对照表，
> `/healthz` 少一个键的破坏面见 `02-api-contract.md` §2.8，验证面的变化见 `03-parity-testing.md` §1。
> 私有接口的新入口是 `04-integration-guide.md` §4 覆盖点表里的四个 Bean 接缝：`LlmClient`（chat）、`EmbeddingClient` + `EmbeddingRoute` 伪路由（向量化）、`GraphExtractor.LlmCall`（`/extract` 的出网层）。

> ⚠ **台账 #298 起 `/generate` 已整体退役**：`POST /generate` 端点、`core/generate/`（`GeneratePrompt` +
> `OrgDocumentGenerator`）、`server/service/GenerateService.java`、`GeneratePromptTest` /
> `GenerateSystemPromptTest` / `GenerateParseTest` / `GenerateEndpointTest` 与两份 generate golden
> 均已删除。下文所有 3C-2 / `/generate` 行（状态列已改 **🗑**）只保留「当时怎么做的」。

## 1. 入口与 HTTP 层

| Node | 行数 | Java | 状态 | 备注 |
| --- | --- | --- | --- | --- |
| `server.js` | 165 | `server/GraphBuilderApplication.java` | ✅ | 静态托管不移植（前端由 nginx / 宿主提供） |
| `server.js` `/healthz`（`:80-84`） | — | `server/web/HealthController.java` | ✅ | 裸响应，不套 `{success,data}`。现**恒三键** `{ok,service,time}`：`MODEL_MODE=offline` 才追加 `models = OfflineModel.describe()` 的那半边（`server.js:82` 的 `if (offlineModel.isOfflineMode())`）已随内网信封模块删除，`HealthController` 也随之回到无参构造。台账 **#147** 作为历史记录保留——它登记的是当时的漏移植，不是现在的缺口（配置面见 `04-integration-guide.md` §7，`/healthz` 的破坏面见 `02-api-contract.md` §2.8） |
| `routes/org-graph.js` 路由分发 | — | `server/web/OrgGraphController.java` | ✅ | **48 个端点全部实现，无条件 501 归零**（台账 **#298** 移除 `/generate`；本轮再下线 `/audit` 与 `/eval-dataset`，原 51 个）（批次 3D-3 起 `POST /extract` 落地：新增 SPI `server/spi/ExtractEngineFactory` + 默认实现 `server/adapter/GraphExtractorEngineFactory`，`@Bean` 18 → **19**；`ExtractService` 除 3D-1a 的 `(ExtractCacheStore, ExtractProgressRegistry)` 测试构造外，新增 5 参 `@Autowired` 生产构造与 7 参全量测试构造（末位是 `Consumer<String> logSink`））。它的**两条内核通道此前已落地**——分块·摘要·断点缓存·进度表在 3D-1a，`SourceModel.fromRows` / `fromPathRows` / `validate` 与 `IdTreeMapper.buildDocumentFromPathTree` 在 3D-1b，抽取内核 30 个方法在 3D-2a/2b。⚠ 本控制器**已无 501 出口**；原先唯一残留的 `/api/graph-builder/tools/node-review`（不在本控制器里）已由**批次 3E-1** 落地 ⇒ **全工程无条件 501 归零**。批次 3B-1 起 `/fill-gaps` 与 `/resolve-entities` 落地（新增 `server/service/GraphToolsService`，控制器多一个构造参数）；批次 3B-2 曾落地 `/audit`（`GraphAuditService`，构造 6 → **7** 参）与批次 3C-1 的 `/eval-dataset`（`EvalDatasetService`，7 → **8** 参）——**两者均已下线**（`/audit` 由 `audit-stream` 取代，评测数据集整体移除）⇒ 当前控制器为 **7** 参；批次 3C-2 的 `/generate`（构造 8 → **9** 参）已由台账 **#298** 移除；批次 3D-1a 起 `/extract-progress` 落地（新增 `server/service/ExtractService`；⚠ 原桩读的查询参数名是 `job`，**Node 读的是 `jobId`**，本轮按 Node 改正）。批次 2D-2 之后**条件性 501 归零**：`/parse-document` 的三条二进制通道都有默认实现，只在宿主排除 POI / PDFBox 时才退回 501。⚠ **`/api/org-graph/*` 是 49 个端点**：多出来的那一个不在本控制器里，而是 `POST /api/org-graph/audit-stream`（见下一行的 `AuditStreamController`）。⚠ **台账 #297 起 `builder-agent/**` 前缀整体移除**——对话建图不再交付，Java 侧该前缀落本控制器的 `/**` 兜底 ⇒ **404** `ORG_GRAPH_ROUTE_NOT_FOUND`（Node 侧仍是 503 代理错误，台账 #212） |
| `routes/org-graph.js` `sendJson` | — | `server/web/Api.java` | ✅ | `{success,data}` / `{success,error}` |
| `routes/org-graph.js` `fail()` + catch | — | `core/error/GraphBuilderException.java` + `server/web/GlobalExceptionHandler.java` | ✅ | 三种响应形状（普通 / `validation` / `details`） |
| `routes/org-graph.js` `parseBody` + `LARGE_BODY_PATHS` | — | `server/web/BodyLimitFilter.java` | ✅ | 默认 1MB，白名单 64MB，超限 413 `REQUEST_TOO_LARGE`。⚠ **一条放行例外**（批次 3E-2，台账 #297 起路径为 `POST /api/org-graph/audit-stream`）整条**不拦**——Node 在 `:2435` 把它分派给 `handleAuditStream`，**早于**构造 `bodyPromise` 的那段（也就是早于 `LARGE_BODY_PATHS` 的判定），由端点自己限 64MB 且把超限折成**空对象**而不是 413 |
| `server.js:77-196`（请求日志 / `requestId` / 慢请求 / 同步异常兜底） | 115 | **`server/web/RequestLogFilter.java`** + **`server/web/RequestContexts.java`** | ✅ | 上游 commit `338b6c6`。`OncePerRequestFilter`，`@Bean @Order(HIGHEST_PRECEDENCE)` ⇒ 早于 `BodyLimitFilter`，**所有路径**（含 `/healthz` 与四个裸响应例外）都会带上 `X-Request-Id` 响应头并记一行。requestId = 请求头 trim 后非空则**原样复用**，否则 `req-<startedAt 的 36 进制>-<Math.random().toString(36).slice(2,6)>`。四条出口短路（**判序即契约**）：`status>=500` → `error 请求处理失败`（带 stack）；`>=400` → `warn 请求返回错误状态`；`durationMs>=SLOW_REQUEST_MS` → `warn 慢请求`；`/healthz` / `/api/health` / 非 `/api/` 前缀 → `debug 请求完成`（避免健康检查与静态资源刷屏），其余 → `info 请求完成`。meta 键序 `requestId, method, path, status, durationMs, completed`。`initFilterBean()` 另打一行 `日志配置生效 {logLevel, slowRequestMs}`（对齐 Node 的 `server.listen` 回调）。⚠ Node 是 `res.on('finish'/'close')` 双挂钩 + `logged` 布尔去重；Java 侧 `finally` 里记一次即可（Servlet 容器保证 filter 链返回时响应已写完），`completed` 折成 `response.isCommitted()` 语义上对应 `res.writableFinished`。⚠ `RequestContexts` 走 `RequestContextHolder` 而**不是**给方法加 `HttpServletRequest` 形参：Node 的 `req.requestId` 顺着 req 对象流下去，Java 若穿透形参会污染十几个与日志无关的签名；取不到时折 `null` / `0`，正好被 `AppLog.Fields.putIfPresent` 丢掉整个键（= Node 的 `undefined`） |
| `routes/org-graph.js` 的 `execute().catch(…)` 失败日志（`org-graph 请求失败` / `被拒绝`） | — | **`server/web/OrgGraphRequestLogs.java`** | ✅ | 上游 commit `338b6c6`。抽成独立类而不是塞进 `GlobalExceptionHandler`，两个理由：① Node 那条 catch **只包 org-graph 路由**，而 `GlobalExceptionHandler` 是全局的 ⇒ 用 `PATH_PREFIX = "/api/org-graph/"` 做门禁；② 对拍要能收集整行（`extract-routes-golden.json` 的 `logs` 数组逐字比对），测试需要一个带收集 sink 的 `AppLogger` 走同一段渲染代码 ⇒ `failure(...)` 有「默认 logger」与「注入 logger」两个重载。上下文键序 `requestId, method, path, asset, status, code, durationMs, message[, stack]`；`code` 空则回落 `ORG_GRAPH_ERROR`；`status>=500` 才带 stack 并记 `error`，4xx 记 `warn`（避免刷屏）。⚠ `GlobalExceptionHandler` 的**方法签名一个都没改**（改签名会炸 7 个测试文件），非 org-graph 路径仍回落原来的 slf4j 分支 |
| `web/src/utils/logger.ts`（新）+ `web/src/api/{orgGraph,vectorQa}.ts` + `web/src/main.tsx` 的全局兜底 | 56 | `web/src/utils/logger.ts`（同名同内容） | ✅ | 上游 commit `338b6c6` 的**前端半边**。`web/` 已迁入本仓 ⇒ 四个文件直接取 Node HEAD 的同名版本，`diff -rq` 实测两侧 `web/src` **完全一致**。浏览器侧是同一套级别 / 脱敏 / 截断口径（级别从 `localStorage.gb:logLevel` 读，隐私模式下静默回落 `info`），行格式与后端逐字同构；`newRequestId()` = `web-<Date.now().toString(36)>-<4 位随机>`，`apiFetch` 每次请求都带上 `X-Request-Id` 并同时打进浏览器控制台 ⇒ 与后端 `RequestLogFilter` 的日志**凭同一个 id 串成一条链**（后端会原样回显，不会另生成一个）。`main.tsx` 另挂 `window.addEventListener 的 `error` / `unhandledrejection` 两个事件` 两个全局兜底（模块名 `global`），组件外异常此前只丢在控制台、排查时分不清来源 |
| —（Node 无此概念） | — | `server/web/NotPorted.java` | ✅ | 501 `ORG_GRAPH_NOT_PORTED`，迁移期专用出口。**两个工厂**（遗留收口轮拆分）：`raise(endpoint, phase)` = 端点**尚未移植**（文案含规划批次，批次 3E-1 之后全工程已无用户）；`capability(endpoint, requirement)` = 端点**已移植**、只是当前进程缺运行期能力（现只剩 `DocumentParseService` 的二进制通道）。状态码与错误码相同，**只有 message 文案不同** |
| `encodeURIComponent`（`/source-model/export` 的响应头编码） | — | `server/web/UriEncoding.java` | ✅ | **不能用 `URLEncoder`**：三处口径不同（空格 → `%20` 而非 `+`、`~` 编码为 `%7E`、`*` 保持不编码）。代理对按 UTF-8 逐字节百分号编码 |
| `routes/graph-builder-tools.js` | 294 | **`core/review/NodeReview.java`（510 行）**<br>**`core/review/NodeReviewText.java`（190 行，机器生成）**<br>**`server/service/NodeReviewService.java`（216 行）**<br>`server/web/GraphBuilderToolsController.java`（66 行） | ✅ | 批次 **3E-1** **294 行全量移植**，`POST /api/graph-builder/tools/node-review` 从无条件 501 变成真实现 ⇒ **全工程无条件 501 归零**（`NotPorted.raise` 在 main 只剩 `DocumentParseService.java:102` 一处**条件性**用法）。六个模块内私有函数分别落到：`buildReviewId` → `Json.sha1Hex` + `NodeReview.reviewId`、`sendJson` 的字面量 `Content-Type` → 控制器、`readBody`/`parseBody` → `NodeReviewService.handle`、`buildFieldLines` → `NodeReview.fieldLines`、`buildTemplateFieldSpec` → `NodeReview.templateFieldSpec`、`handleNodeReview` 主体 → `NodeReviewService.handle`。⚠ **专有外壳**：成功 `{items,generatedAt}`、失败**裸** `{error:"一句话"}`（不套 `{success,data}`）。⚠ 控制器收 `HttpServletRequest` **自己按 UTF-8 读字节**（Node 无条件 UTF-8，Spring 的 `@RequestBody` 会跟请求头 charset）。**两条刻意偏离**：**#205** `reviews` 里的 `null` 条目 / 回复正文是字面量 `null` ⇒ Node 的 `handleGraphBuilderToolsRequest`（`routes/graph-builder-tools.js:287`）**既不 await 也不 catch** ⇒ TypeError 变成未处理 rejected promise、`res.end()` 永不调用、**客户端挂起**，Java 刻意宽松（跳过 / 200 + 空 items）；**#206** 模板 `node_types`/`edge_types` 是「真值但非数组」⇒ Node `types.find is not a function` 被外层 catch 接成 **404**（泄露 V8 文案），Java 折成**空串**、审核继续 200。判据见 `03-parity-testing.md` §7.20 |
| `routes/org-graph.js:2367`（`handleAuditStream`）+ `:2435`（分发正则） | 70 | **`server/web/AuditStreamController.java`（135 → **143** 行，⚠ V8e 起 `Content-Type` 改走 `ContentTypeWriter`：SSE 的 `text/event-stream; charset=utf-8` 与 vector-qa 的 CSV 是**同族 bug**，真机 wire 上同样少一个空格）**<br>**`server/service/AuditStreamService.java`（359 行）** | ✅ | 批次 **3E-2**；台账 **#297** 起路径为 `POST /api/org-graph/audit-stream`（不再是 `builder-agent` 前缀）——**SSE 帧流**，`text/event-stream; charset=utf-8` + `data: <json>\n\n`。⚠ **第五种响应形状**（不套 `{success,data}`、不是裸 `{error}`、不是 `{items,generatedAt}`、不是 `{success,document,validation}`），且 **HTTP 状态码恒 200**（`res.writeHead` 在校验之前就发出）。⚠ 控制器**自己读请求体**并限 **64MB**（Node 是 `parseBody(req, 64*1024*1024).catch(() => ({}))`，超限与解析失败**一起吞成空对象**）⇒ `BodyLimitFilter` 为这条路径开**放行例外**。⚠ 路径上**没有** `sessionId`（对话建图已移除，原先那个 `@PathVariable` 也不取）；**不读查询参数** `asset`（与 `/audit` 的 `body.asset \|\| queryAsset` 刻意不同）。内核**零重写**，复用 3B-2 的 `GraphAudit` / `AuditPrompt` / `PartitionedAudit` / `AssetRules` |
| `routes/org-graph.js:2305`（`proxyBuilderAgent`） | 60 | — | ➖ | **整体移除**（台账 **#297**）：对话建图与 Python 的 graph-builder-agent 都不再是交付物。Java 侧 `builder-agent/**` 落 `OrgGraphController` 的 `/**` 兜底 ⇒ **404** `ORG_GRAPH_ROUTE_NOT_FOUND`；本地保留的 SSE 审核已改到 `POST /api/org-graph/audit-stream`，网关**不要**再给 `builder-agent/` 前缀写 `location` |
| `routes/vector-qa.js` | 998 | **`server/web/VectorQaRouter.java`（393 行）**<br>**`server/service/VectorQaService.java`（1380 行）**<br>**`server/service/VectorQaJobRegistry.java`（1135 → **1202** → **1265** → **1280** 行，V8b 加 `cancelAllInFlight()`、V8f 给它加**逐 job 认领**、V8g 把认领 + 取消并进**同一次持锁**）**<br>**`server/web/VectorQaQuery.java`（120 行）**<br>**`server/web/VectorQaController.java`（104 → **119** → **124** → **139** 行，V8c 修两级 `@RequestMapping` 的拼接、V8d 抽出 `urlOf`、V8e 让 `write` 的 `Content-Type` 改走 `ContentTypeWriter`）**<br>**`server/web/ContentTypeWriter.java`（**155** 行，V8e 新增：Tomcat 会把 `Content-Type` 解析成 `contentInfo` 再重新序列化 ⇒ 分号后那个空格上不了 wire，这一层用反射把它逐字塞进 `coyote.getMimeHeaders()`；⚠ **org-graph 的 SSE 也共用它**，所以严格说不只属于 vector-qa）**<br>**`server/web/VectorQaOptionsFilter.java`（**108** 行，V8d 新增：`OPTIONS /api/vector-qa/**` 的唯一出口，在进 `DispatcherServlet` 之前交回 router）**<br>**`server/service/VectorQaRouteException.java`（89 行）**<br>**`server/web/VectorQaHttpResponse.java`（88 行）**<br>**`server/web/VectorQaRouteContext.java`（87 行）**<br>**`server/service/VectorQaMaintenance.java`（86 → **178** → **188** → **296** 行，V8b 装/摘 shutdown hook、V8f 据实纠正两处「天然幂等」的假 javadoc、**V8h** 加「**关停轮次闩**」——后到那条关停路径必须 join 先到那条的**完整一轮（含日志语句本身）**才返回，否则那行会写进已被 Spring 停掉的 logback）**<br>**`server/service/VectorQaLogSink.java`（60 → **84** → **99** 行，V8e 把生产出口从 `System.Logger` 换成 SLF4J：JDK 内建的 `LoggerFinder` 把 `System.Logger` 接到 JUL 上，而 `LogManager$Cleaner` 会在 JVM 关停时刻 `reset()` 掉所有 JUL handler ⇒ 关停日志静默丢失；**V8h** 再据实补上「换了 SLF4J 也**不**保证接收方那一刻还活着」那条边界——`logging.register-shutdown-hook` 缺省 `true` ⇒ `LoggerContext.stop()` 排在 Spring `SpringApplicationShutdownHook` 的第 ③ 步，顺序得由 `VectorQaMaintenance` 的「关停轮次闩」保证）**<br>**`server/web/VectorQaHttpRequest.java`（38 行）**<br>**`core/vectorqa/VectorQaDetailRows.java`（169 → **177** 行，V8 抽 `jsonValue` 包内 seam）**<br>（V6 的三个类各扩一点：`server/spi/VectorQaWorkerLauncher` 95 → **148**、`server/adapter/ForkedJvmVectorQaWorker` 371 → **418**（V7 **416**、V8b 只改注释 +2）、`server/adapter/InProcessVectorQaWorker` 109 → **131**，V8 修 `alive()` 竞态后 **139**） | ✅ | 批次 **V7**（= V7a + V7b 合并成一轮）：**998 行整文件清零** ⇒ **Phase 4 的 Node 侧一行不剩**。**19 个端点全部实现**（端点数 **0 → 19**、全工程 **52 → 71**）、`@Bean` **20 → 26**、Bean 覆盖点 **18 → 24**（六个新覆盖点见 `04-integration-guide.md` §4；⚠ **V8d 再加 `vectorQaOptionsFilter` ⇒ 现值 `@Bean` **27**、覆盖点 **25**、vector-qa 覆盖点 **8****）。**998 → 4449 行 ≈ 4.5×**（按 **855** 行纯代码算 ≈ **5.2×**，仍是 Phase 4 各批里**最低**的倍率——路由层没有数值口径要复刻；⚠ **4449** 是 **V8h 之后**的实测合计 = server 那 **13** 个类 **4272** + core 的 `VectorQaDetailRows` **177**，V7 交付当时是 **3757**，V8b 给 `VectorQaJobRegistry` +67、`VectorQaMaintenance` +92，V8c 给 `VectorQaController` +15 ⇒ **3931**，V8d 给 `VectorQaController` +5 并新增 `VectorQaOptionsFilter` 108 ⇒ **4044**，V8e 给 `VectorQaController` +15、`VectorQaLogSink` +24 并新增 `ContentTypeWriter` 155 ⇒ **4238**，V8f 给 `VectorQaJobRegistry` +63、`VectorQaMaintenance` +10 ⇒ **4311**，V8g 给 `VectorQaJobRegistry` +15 ⇒ **4326**，**V8h 给 `VectorQaMaintenance` +108、`VectorQaLogSink` +15 ⇒ 4449**）。验收物：golden 的 **L 段 182 例**（只读半 93 / 写半 89）+ `05-vector-qa-migration-plan.md` §7.4 的 **C8 对照表**（Node 侧 `tests/vector-qa-core.test.js` 40 例 + `tests/vector-qa-routes.test.js` 14 例逐条指到段与例名）；反向验证 **92 处**属批次 **V8**（见 `03-parity-testing.md` §3.39）。⚠ **原计划的 `VectorQaBodyLimitFilter` 没做、也不该做**：20MB 上限必须留在 `VectorQaRouteContext.body()` 里——Node 的 `parseBody` 是「**先累积再判长度**」（`bodyOver20MbIs413` 与 `bodyChunksAfterTooLargeAreIgnored` 两例钉的就是这个次序），挪进 Servlet `Filter` 会变成「读之前就拒」⇒ 与 golden 分叉；⚠ **原计划的「两个 Runner」也没有独立成类**：`VectorQaEmbedRunner` / `VectorQaRunLauncher` 那两半分别落在 `VectorQaJobRegistry` 的**两条队列**里（Node 侧本来就是同一个文件的模块级状态，拆成类反而要再造一层共享）；⚠ **两处 `Content-Type` 刻意不同**：JSON 是 `application/json;charset=utf-8`（分号后**无**空格）、CSV 下载是 `text/csv; charset=utf-8`（**有**空格）；⚠ **V7 自己撞出两条真 bug**（`intentScopeOf` 多剥一个 `excludedIds` ⇒ 「排除非意图节点」静默失效；`reconcileTask` 里 `status.equals(…)` 对缺键 **NPE**），V8 各留一条反向变异体钉住；✅ **父进程侧 `addShutdownHook → SIGTERM → 5s → SIGKILL` 已由批次 V8b 装上**（hook 落在 `VectorQaMaintenance`：`start()` 装 / `stop()` 摘，取消动作复用 `VectorQaJobRegistry.cancelAllInFlight()`；`destroyMethod="stop"` 现在也**先取消作业**再关定时器 ⇒ 两路都覆盖。真机验证步骤见 `../V9-host-runbook.md` §5）；✅ **`OPTIONS` 那一发已由批次 V8d 交给 `VectorQaOptionsFilter`**（宿主机复验 V8c 时撞出的第二条真 bug：spring-webmvc **6.1.14** 对「**空** methods 列表 + `OPTIONS`」**判不匹配** ⇒ 交给 Spring 自己的 `HttpOptionsHandler` 答 **200 + `Allow`**，`dispatch` 一次都不跑；而写全 method 列表又会被 `FrameworkServlet.doOptions` **补一条** `Allow` ⇒ 两条路都违反「204 + 正好三条 CORS 头」）⇒ **台账 #277 / `05` §12 R10 关闭**（带 `Origin` 的真预检也是 204 + 三条头；用户已拍板同源部署 ⇒ 不配 allowed origins），回归钉 `VectorQaOptionsFilterTest`（**9 例 / 310 行**）+ 反向验证 **8 处全 RED**，见 `03-parity-testing.md` **§3.42**、台账 **#279**） |

## 2. 配置与装配

| Node | Java | 状态 | 备注 |
| --- | --- | --- | --- |
| `process.env.*` 散落各处 | `server/config/GraphBuilderProperties.java` | ✅ | 前缀 `graph-builder`；类注释含环境变量对照表 |
| —（Node 无 DI） | `server/config/GraphBuilderServerConfiguration.java` | ✅ | `@Import` 即可并入宿主；Bean 全部 `@ConditionalOnMissingBean` |
| `migrateRegistryAssetTemplates()` 启动调用 | `server/config/StartupReconciler.java` | ✅ | 私有模板迁移 + manifest 校准 |
| `application.yml` | `server/src/main/resources/application.yml` | ✅ | 环境变量名沿用 Node 版。⚠ 批次 3A 主体**漏绑**了离线三件套与 12 个厂商密钥键（Spring 的宽松绑定只认 `GRAPH_BUILDER_LLM_OFFLINE_CONFIG_PATH` 这种形式，沿用 Node 的 `.env` 时那些变量根本不生效），3A-2 已逐个补齐（§7 #145）。⚠ 其中「离线三件套」后来随内网信封模块删除，`application.yml` 与 `config/config.yml.example` 里的同名条目一并清掉，厂商密钥那 12 个键仍在 |
| `config/offline-model.json`（内置离线配置，随仓库发布，Dockerfile `COPY config ./config`） | —（`server/src/main/resources/config/offline-model.json` 与 `server/adapter/ClasspathOfflineConfigStore.java` **已删除**） | 🗑 | 批次 3A-2 曾把这份配置打进 jar 当离线配置的**第三级来源**（缓存键 `classpath:<资源名>:<字节数>`，回落只认内置路径，§7 #144）。整套三级来源随内网信封模块一起删除：私有接口的配置来源由对接团队自持（`04-integration-guide.md` §4 / §7） |

## 3. 存储层（文件即数据库）

| Node | Java | 状态 | 备注 |
| --- | --- | --- | --- |
| `routes/org-graph.js` 路径常量（`STORAGE_DIR` / `REGISTRY_PATH` / `TEMPLATE_DIR`） | `server/store/DataPaths.java` | ✅ | 含 `assetGraphId()`（运行时按 `data/graphs/{graphId}.json` 直读） |
| `loadRegistry` / `saveRegistry` / `buildRegistryAsset` / `migrateRegistryAssetTemplates` | `server/store/AssetRegistryStore.java` | ✅ | 注册表 + 模板库 + 资产定义派生 |
| `listTemplateLibrary`（`routes/org-graph.js:337`） | `AssetRegistryStore.listTemplateLibrary` | ✅ | 9 个字段名与键序、zh-CN 拼音排序、坏文件保留并标 `error`；Node 侧的 5 秒 TTL 缓存未实现（按次读盘） |
| `loadManifest` / `saveManifest` / `appendAudit` / `saveDraft` / `loadDraft` / `archiveDraft` / `listDraftHistory` / `withFileLock` / `atomicWriteJson` | `server/store/AssetStore.java` | ✅ | per-asset `ReentrantLock`、原子写、manifest 损坏备份、草稿骤减防线 |
| `buildRegistryAsset()` 返回的对象字面量 | `server/store/AssetDefinition.java` | ✅ | record |
| 源模型读写（`drafts/source-model.json`、`source-model.staged.json`、`<v>.source.json`） | `AssetStore.readDraftSourceModel` / `writeDraftSourceModel` / `readStagedSourceModel` / `writeStagedSourceModel` / `clearStagedSourceModel` / `readVersionSourceModel` | ✅ | 两个写助手与 Node 同口径：落盘前 `normalize` 并注入 `assetId`（键序在最后），见 `03-parity-testing.md` §7 #43。**批次 3D-3 改了 `writeStagedSourceModel` 的返回类型 `void` → `ObjectNode`**（返回 `normalized`）——Node 的 `stageSourceModel` 同样 `return normalized`，`/extract` 路由要读它的 `schema` / `canonicalDigest` / `origin` / `rows.length` / `headers.length` 拼 `metadata.sourceModelFile` 与 `sourceDigest`；既有 6 处调用方忽略返回值，故安全 |
| `resolveSourceModelScope`（`routes/org-graph.js:1199`） | `AssetStore.resolveSourceModelScope` + record `SourceModelScope(model, scope)` | ✅ | 批次 2D-1：导出的模型来源三选一。三条判定顺序不可换——`version` 作用域**只查快照文件不查 manifest**（未知版本名得到 `SOURCE_MODEL_NOT_FOUND` 而不是 `VERSION_NOT_FOUND`）、版本名合法性校验在查文件**之前**（`../evil` 先被 400 拦下）、草稿源表读出后必须再 `normalize` 一次（旧 schema 会让 `X-Source-Digest` 与 Node 对不上） |
| `clearQualityArtifacts`（`routes/org-graph.js:1290`） | `AssetStore.clearQualityArtifacts` | ✅ | 清 `quality/{scans,proposals,reviews}/*.json`；非 `.json` 文件保留。回滚为草稿与放弃草稿两处调用 |
| `fs.rmSync(draftPath/versionFile/storageDir)` | `AssetStore.deleteDraft` / `deleteVersionFile` / `deleteStorageDir` | ✅ | 递归删除前校验目标仍在 `graphs/org/` 内（注册表是磁盘上可人工编辑的 JSON） |
| `registry.assets.splice(index,1)` / `record.name = …` | `AssetRegistryStore.removeRecord` / `updateMetadata` | ✅ | Phase 1.5 的注册表写侧 |
| `saveScanReport`（`routes/org-graph.js:1408`）+ 目录只留最新一份的 mtime 裁剪 | `AssetStore.saveScanReport` + 私有 `pruneDirByMtime` / `mtimeMillis` | ✅ | 报告体 `deepCopy` 后追加 `documentDigest` / `modelSource` / `modelDerived`，`savedAt` 恒在最后；原子写 `quality/scans/latest.json` 再按 mtime 裁到 1 份。落盘失败只记 warn，不影响扫描响应 |
| `saveProposalReport` + `reviewStore.reviewDirFor(a.storageDir)` | `AssetStore.saveProposalReport` / `reviewsDir` | ✅ | 提议报告写 `quality/proposals/<proposalId>.json`，同样按 mtime 裁到 1 份；与 `saveScanReport` 的两处差别是刻意的——**不追加** `savedAt`（报告自己有 `generatedAt`，再盖一个时间戳会让两版实现产生 diff），也**不校验** `findings` 数组（提议报告本来就没有）。落盘失败只记 warn，不阻塞提议返回 |

## 4. 领域内核（`graph-builder-core`，零 Spring）

| Node | 行数 | Java | 状态 | 备注 |
| --- | --- | --- | --- | --- |
| `tools/x6-graph-template-validator.js` | 523 | `core/template/X6GraphTemplateValidator.java` | ✅ | FIELD_TYPES / FIELD_KEYS / CONSTRAINT_KEYS / SEMANTIC_KEYS 常量与错误码逐条对齐 |
| `tools/template-driven-graph-validator.js` | 97 | `core/template/TemplateDrivenGraphValidator.java` | ✅ | 骨架校验（第一关） |
| —（Node 用对象字面量） | — | `core/template/ValidationIssue.java` / `ValidationReport.java` | ✅ | record + `toJson()` 保持键序 |
| `tools/quality-rules.js` | 295 | `core/quality/QualityRules.java` + `QualityRule.java` + `ScoreSpec.java` + `EnhanceTrigger.java` | ✅ | 规则注册表、维度权重、增强任务映射，顺序敏感（`LinkedHashMap`） |
| `tools/quality-scan.js` | 787 | `core/quality/QualityScan.java` + `QualityFinding.java` + `ConnectivityMetrics.java` | ✅ | 扫描引擎、finding 指纹（`qf-` + sha1 前 16 位）、`filterReport`、`appendFindings` |
| `tools/quality-score.js` | 329 | `core/quality/QualityScore.java` | ✅ | 五维评分 + 等级 + 建议；数字经 `Json.putNumber` |
| `tools/quality-ignores.js` | 297 | `core/quality/QualityIgnores.java` | ✅ | 规则级 + finding 级豁免、过期、审计流水 |
| `tools/quality-semantic.js` | 436 | `core/quality/QualitySemantic.java` | ✅ | 四条 LLM 规则（R01–R04）的判定项采集、`digestOf`、prompt 拼装（`PROMPT_VERSION="v4"`）、宽松 JSON 解析、`index` 强制转换、`qf-` 指纹、按规则并发的 `Promise.all` → 4 线程 daemon 池；`quality/llm-cache/<ruleId>-<digest>.json` 读写与每规则 100 份裁剪 |
| `tools/quality-cache.js` | 74 | `core/quality/QualityScanCache.java` | ✅ | 进程内 LRU + TTL 扫描缓存（默认 50 条 / 10 分钟），`hits` / `misses` 计数为进程级静态，`clear()` 不清计数 |
| `tools/graph-quality-tools.js` | 290 | **`core/quality/GraphQualityTools.java`（860 行，批次 3B-1）**<br>+ 既有的 `core/quality/QualityScore.java` | ✅ | 批次 3B-1 把**七个纯函数**全量移植：`isPlaceholderValue`（占位符真值表）/ `nodeLabel` / `collectFillGaps`（`cap\|\|40` 回落、截断落在**节点中途**）/ `buildFillPrompt`（30000 字截断，整段 prompt 逐字对拍）/ `parseFillResponse`（围栏 / 顶层数组 / `fills` 键 / **大括号切片兜底**）/ `applyFills`（五种拒绝理由逐字、副作用**跨调用累积**）/ `normalizeNodeName`（全角折半 / 尾标点剥离 / **JS 宽空白集**）/ `resolveDuplicateNodes`（信息量排序、边重定向、`keptName` **合并之后**才算）。公开常量 `PLACEHOLDER_TOKENS` / `DEFAULT_GAP_CAP=40` / `SOURCE_TEXT_LIMIT=30000` / `EVIDENCE_LIMIT=200` / `FILL_SYSTEM_PROMPT`。连通性指标此前已并入 `QualityScore`；CLI 入口（`require.main`）不移植 |
| `tools/source-model.js` | 805 | `core/source/SourceModel.java` | ✅ | `normalize` / `normalizeRow` / `digest` / `pendingDigest` / `canonicalPayload` / `stableStringify` / **`toRows`（批次 2B-2）** / **`fromGraphDocument`（批次 2B-2，`modelDerived` 不再恒 false）** / **`normalizeColumnMap` + `fromRows` + `fromPathRows` + `validate` + public `pathSegments`（批次 3D-1b）** 已移植——**全文件导出齐了**。⚠ `normalizeColumnMap` 在 Java 侧**只有 1 个参数**：Node 的 `headers` 形参在函数体里从没被用到，照抄只会让人以为它参与了判定。3D-1b 顺手修掉 4 处潜在缺陷：`text()` 改走 `jsText`（宽空白集，#177）、`normalizeDerived` 的 `Object.assign` 落键序（#178）、**`normalizePending` 不补键 + 数组透传 + `pendingDigest` 的真值口径**（#179）、`defaultColumns()` 的 `Map.copyOf` 丢迭代序（#180） |
| `tools/source-excel.js` | 198 | `core/source/SourceExcel.java` | ✅ | 批次 2D-1：Node 的四个导出（`DEFAULT_EXPORT_COLUMNS` / `exportColumns` / `exportAnchor` / `exportSourceModel`）全部移植。`exportSourceModel` 只交出 `ExportPlan{fileName, sheetName, headers, extraColumns, aoa, rowCount, warnings}`——**规划与产字节分离**，AOA 交给 `server` 侧的 `XlsxWriter` SPI 落字节，于是 `core` 不感知 POI |
| —（JS 隐式行为） | — | `core/text/JsNumbers.java` | ✅ | 批次 2D-1：`Number(x.toFixed(n))` 的等价实现。必须用 `new BigDecimal(double)`（二进制精确值）而不是 `BigDecimal.valueOf`（最短十进制），否则 `(0.145).toFixed(2)` 在 V8 是 `0.14`、在 Java 会得到 `0.15`。用在分诊画像的比率与表头匹配分数上。批次 2D-2 从「一个 `toFixedNumber`」扩成**完整的 JS 数字口径**：`toString` / `toFixed` / `toPrecision` / `toExponential` / `round` / `floor` / `toInt32`——SSF 渲染出的值最终要经 `String(v)` 落进 CSV，xlsx 的 AOA 也要靠 `toString` 预字符串化。3264 行 V8 实跑语料 **0 diff**（`parity/nums.js` → `jsnums-golden.tsv`，见 `03-parity-testing.md` §3.9） |
| `node_modules/xlsx` 的 SSF 引擎（`xlsx.js:238-1200`） | — | `core/text/SheetJsFormat.java` | ✅ | 批次 2D-2：SheetJS 数字格式引擎的**逐行移植**（`safeFormat(char, Object, int, String, boolean)` / `format` / `tableFormat` / `errorText` / `general` / `generalNum`），四张内建表由 `parity/tables.js` **机械抽取**而非手抄（`SSFImplicit[41]` 的 `\(` 会塌成 `(`，而 `SSF_default_str[41]` 保留反斜杠）。9295 行 V8 实跑语料 **0 diff**。**不用 POI 的 `DataFormatter`**：同一批语料上实测 40.37% 的格子与 SheetJS 不一致、完全干净的格式数为 0（`03-parity-testing.md` §3.9 与 §7 #70） |
| `tools/graph-deploy-diff.js` | ~~411~~ → **537** | `core/deploy/GraphDeployDiff.java`（**710 行**） | ✅ | NOISE_KEYS、语义键、nodeIdDrift、`keyByCypher`、影响面描述。⚠ **上游 commit `f07499e`（+125 行）之后**：向量差异从 `changed` 一态拆成 **`added` / `textChanged` / `metaChanged` / `unchanged` 四态**（`changed` **保留旧口径** = `textChanged + metaChanged`，以免老调用方与前端字段同步改）；`MaterialKey` 扩成 4 参（多带元数据维度）；新增 `pendingVectorKeys`（编排层默认的写入集合 = `added ∪ textChanged ∪ metaChanged`；⚠ `metaChanged` **复用已有向量**、只补写标量，所以不计入 `needEmbedding`）与 `applyVectorRewrite`（按部署清单指纹覆写 `rewriteAll` / `rewriteReason`）；`describeImpact` 的向量行改成 **`向量：新增 X · 改文案 Y · 改元数据 Z · 删除 W（共 N）`**，另有 `rewriteAll` 行 `向量全量重写 N 条：<REWRITE_REASON_TEXT>`。summary 键序 `total, added, changed, textChanged, metaChanged, removed, unchanged, pending, rewriteAll, rewriteReason`，明细键序 `added, changed, textChanged, metaChanged, removed, unchanged, pendingKeys, rewriteAll, rewriteReason`（都是 Node 的对象字面量序，**不可调整**） |
| `tools/graph-projector.js` | 244 | `core/projection/GraphProjector.java` | ✅ | Node 的三个导出（`project` / `semanticDigest` / `stableStringify`）全部移植，另加内部函数 `semanticPayload`。`project()` 含 derived 三件套（`sceneType` / `relationMeta` / `capabilityMeta`）、布局与 `review_status` 继承、metadata 合并、`stampProvenance` |
| `routes/org-graph.js` `/assets/:id/content` + `/entities/:nodeId` 内联逻辑 | （含在 3903 行内） | `core/query/ContentQuery.java` | ✅ | 检索命中面 `filter(Boolean).join(' ')`、`parseInt(x)\|\|默认`、`Array#slice`、`typeCounts` 的 `"undefined"` 键、缺键不输出 |
| `routes/org-graph.js` `/assets/:id/diff` 内联逻辑（`normalizeNode` / `stableStringify` / `diffById` / `indexBy`） | （含在 3903 行内） | `core/query/VersionDiff.java` | ✅ | 布局态剥离（只剥节点）、重复 id 后者覆盖前者、变更判定走 `Json.canonicalize` 而非 `stableStringify` |
| —（JS 隐式行为） | — | `core/json/JsonValues.jsString` / `parseIntOr` / `truthy` / `jsNumber` / `isJsInteger` | ✅ | `String(v)`（含对象键与 join 的隐式转换）、`parseInt(s,10)\|\|d`、`Boolean(v)`、`Number(v)`（`null`→0、`undefined`→NaN、`[]`→0、`''`→0、`[3]`→3、`[1,2]`→NaN）、`Number.isInteger(v)`；`jsNumber` 内含十进制与 `0x/0o/0b` 字面量解析，拒绝 `"1d"` / `"12px"` 这类 JS 也判 NaN 的写法。`truthy` 由 `AssetRegistryStore` 的私有副本收敛而来 |
| `tools/edge-properties.js` | 90 | `core/template/EdgeProperties.java` | ✅ | `ATTRIBUTE_FREE_EDGE_TYPES`（只有 `same_as`）、`buildFieldIndex`（边类型 → 字段定义）、`acceptsProperties`、`sanitizeEdgeProperties`（丢掉未声明字段与空值/空数组）。`options` 用 `JsonNode` 原样保留，枚举比较走**严格相等**（`containsStrict`：`1` 不等于 `"1"`），复刻 JS 的 `indexOf` |
| —（JS 隐式行为 + `path.extname`） | — | `core/source/DocumentParse.java` | ✅ | 批次 2D-1：`extensionOf`（对齐 `path.extname`：无点、多点、末位点、纯点名的边界，43 例语料 0 diff）、`cleanTextContent`（**从 `DocumentTriage` 迁来**，两处调用方共用一份实现）、`sheetEntry`（工作表整形 + 2000 行 / 500 字符截断）、`assemble`（响应体 8 键拼装、19 万字符截断、422 `PARSE_NO_TEXT`）。三个上限常量 `MAX_CHARS` / `TABULAR_SHEET_MAX_ROWS` / `TABULAR_CELL_MAX_CHARS` 与 Node 模块级常量同值 |
| `routes/org-graph.js` 内联的 5 个分诊函数（`buildDocumentProfile:731` / `matchHeadersToTemplate:757` / `parseLLMJson:786` / `assessCorpusRelevance:800` / `triageRecommendation:817`） | （含在 3903 行内） | `core/triage/DocumentTriage.java` | ✅ | 批次 2D-1：确定性画像（`MIN_CHARS=50`、`MAX_GARBLED_RATIO=0.2`、`TABULAR_SCORE=0.5`）、表头-模板字段匹配（`label`/`key` 全等 → 双向部分匹配且较短者 ≥ 2 字符，`score` 走 `toFixed(3)`）、裁决矩阵（`idTree` > `suggest_tabular` > `extract` > `reject`）、相关性 prompt 与回包归一（`RELEVANCE_MAX_TOKENS=300` + 固定 system）、`structure` / `plan` 整形、`triage` 总装。**注意别与 `IdTreeMapper` 的 19 张表头别名表混淆**：分诊这里比的是模板自己声明的字段。`cleanTextContent` 已迁到 `DocumentParse`（`parseDocumentToText` 与分诊共用） |
| `tools/graph-server-baseline.js` | 262 | `core/backend/GraphServerBaseline.java` | ✅ | 批次 2C-1：把图库里**实际**的数据读回来还原成「文档 + 素材」当增量基线（按版本文件比对答不了「库里现在是什么」）。`SCENE_PLACEHOLDER` / `EDGE_PROPERTY_KEYS`、`str`/`arr`/`num`/`endpointId` 四个 JS 语义助手、`nodeFromHugeGraphVertex`（含场景摘要合并）、`edgeFromHugeGraph`（`idToDocId` / `idToNodeKey` 双映射）、`documentFromHugeGraph`（`leafRef` 缺失时 `leafId` **整键不写**）、`leafKeyOf`（`funcIdByVertexId` 优先，回落到「顶点 id 尾段是纯数字」）。Neo4j 通道的 Cypher 基线读回在 `routes/org-graph.js` `readServerBaseline`，随批次 2C-2 |
| `tools/llm-client.js` | 110 | `core/llm/{LlmClient,LlmRoute}.java`（SPI）<br>**`core/llm/RoutedLlmClient.java`（默认实现，批次 3A）**<br>`server/adapter/OpenAiCompatibleLlmClient.java` | ✅ | 批次 3A：`callLLMJson` 与 `getLLMRoute` 的四级优先级（自定义网关 → `deepseek-chat` → `qwen-plus` → 全缺则 null）逐字移植。公网 / 自定义网关**两种模式同一个入口**，与 Node 的单一函数一一对应；Node 那个 `isOfflineChat()` 分支连同内网信封一起删除，本类现在只留公网链。三处 Node 硬编码口径原样保留：`temperature` 恒 0.2（不读 `Options.temperature`）、公网恒 `https` + `443`（自定义网关也不例外）、`max_tokens` 走 JS 真值判定（`0` 视为未设 → 回落 8192）。`reasoning_effort` 只在 `provider=='custom'` 时出现，`LLM_REASONING_EFFORT=off` 表示不写。`OpenAiCompatibleLlmClient` 保留为 properties 驱动的宿主覆盖实现，装配层按 `graph-builder.llm.apiKey` 是否非空二选一 |
| `config/api-keys.js` | 241 | **`core/llm/LlmRoutes.java`** | ✅ | 批次 3A：`API_ROUTES` 路由注册表 + `DEFAULT_CHAT_MODEL`。**键序与缺省键都是可观测契约**：`qwen-plus` / `qwen-vl` 源字面量里**没有 `model` 键**，所以 `getLLMRoute` 必须回落 `r.model \|\| preferred`；`siliconflow-embedding` 的 `dimensions` 只在 qwen3-embedding 系列上出现（固定维度模型带上它会被 SiliconFlow 拒 400 `code 20015`）。注册顺序：17 条内置 → 自定义网关（键名取 `LLM_MODEL`）；原 `offline-chat` / `offline-embedding` 两条伪路由已随信封模块删除（配置面见 `04-integration-guide.md` §7）。embedding 四条复用 `EmbeddingRoutes.routes()` 再按 `API_ROUTES` 原序重排（`reorderBuiltins`），避免写第二份 `QWEN_EMBEDDING_*` / `SILICONFLOW_*` 解析。自定义网关三项缺一即静默跳过、端点 URL 非法也跳过——配置写错不该让整张路由表起不来 |
| `tools/offline-model/*`（8 文件） | 1126 | **`core/llm/offline/` 11 个类**：`OfflineModel`（门面）、`OfflineModelSettings`、`OfflineModelConfig`、`OfflineModelError`、`OfflinePaths`、`OfflineEnvelope`、`OfflineTransport`、`OfflineChat`、`OfflineEmbedding`、`OfflineConfigStore` + `PathOfflineConfigStore` | ✅ | 批次 3A：内网 ccbNewClient 信封协议**全量移植**（`index.js` 45 / `config.js` 250 / `errors.js` 60 / `path.js` 90 / `envelope.js` 160 / `transport.js` 130 / `chat.js` 228 / `embedding.js` 156）。`OfflineModel` 的 13 个出口方法与 Node 一一对应（另多 `settings()` / `chat()` / `embedding()` 三个 Java 特有访问器供装配层取内部件，导出面对拍时显式排除）。**唯一开关**是 env `MODEL_MODE=public\|offline`（默认 public），public 模式下**零 IO**（连内置配置文件都不读）。chat 与 embedding 各自可单独关（`chat.enabled` / `embedding.enabled`）。传输走既有 `HttpTransport` SPI，不引任何新依赖。287 例 golden **0 diff**。🗑 **本行全部已删除**（含那 287 例语料），替代入口是 `04-integration-guide.md` §4 的 Bean 覆盖点 |
| `tools/offline-model/*` 在 embedding 主链路上的接入点（`embedding-service.js:168`） | （含在 327 行内） | —（`core/embedding/OfflineEmbeddingClient.java` **已删除**） | 🗑 | 批次 3A 曾在 `route` 的 provider 为 offline 时分流到 `OfflineModel.embeddings`，否则原样委托被装饰的 `EmbeddingClient`。装饰器删除后 `HttpEmbeddingClient` 是 `EmbeddingClient` 的**内置默认**实现（现已升为 Bean `embeddingClient`，`@ConditionalOnMissingBean @Order(400)`），私有 embedding 接口注册同类型 Bean + 一条 `EmbeddingRoute` 伪路由即顶掉它（`04-integration-guide.md` §4）（`03-parity-testing.md` 那 43 例 F 段随之作废） |
| `tools/graph-backend/rows.js`（257）/ `closure.js`（~~406~~ → **704**） | ~~663~~ → **961** | `core/backend/TreeRows.java` + `DeployClosure.java`（**1272 行**） | ✅ | 批次 2C-1：部署的**确定性内核**。`TreeRows`：`SCENE_META_SECTIONS` / `SCENE_META_SCENE_TYPES` 两张表、`buildTreeRows`（Cypher 语句 + 参数 + `cypherIdByDocId`）、`buildVectorRows` 与 `buildVectorRowsWithAnchors`（Map / JsonNode 两个重载 + `null` 锚点）、`buildSceneRows`、`normalizeSceneMetaValue`。`DeployClosure`：`TREE_TYPES` / `DEPLOYED_EDGE_TYPES` / `zeroByType` / `buildExpectedClosure` / `evaluateClosure`（计数型闭合校验）。两者都是纯函数，45 段闭合 + 14 段树行 + 19 段场景行 golden **0 diff**。上游 commit `7b1d6c1` 之后：`buildSceneRows` 每行**多带 `title`**（Neo4j 的 `SCENE_UPSERT` 不再 `SET s.title=n.title`，改从行里取）、`buildTreeRows` 多算 `edgeFieldKeys`（关系边的模板字段清单，供边属性「先清后写」与闭合的期望侧使用）、`TREE_NODE_CYPHER` 补 `n.title=row.name`；`buildExpectedClosure` 的产物在 Java 侧是 `DeployClosure.Expected(json, scenes, texts)` record，`evaluateClosure` 在计数之外**多比四类内容**（节点/场景标题、Scene 业务字段、SceneText 文本、HAS_SCENE · HAS_TEXT · 关系边的**端点身份**），灰度由 `CLOSURE_CONTENT_STRICT`（`fail` 默认 / `warn` / `skip`）与 `CLOSURE_STRICT_LEAF`（`fail` 默认 / `warn`）控制，`FunctionLeaf` 改**严格相等**（少写恒失败；多写在 `warn` 下只告警不计失败）。**golden 的段数未变**（45 / 14 / 19），内容已按上游 HEAD 重刷。⚠ **上游 commit `f07499e`（`closure.js` +302 行）之后**：闭合校验从「数量 + 内容」再扩成**五类独立灰度**的检查——内容摘要（`ClosureHash`）、ID 集合、向量标量、向量新鲜度、多余属性（后四类见 `VectorClosure`）；`Options` 扩成 **8 参**、`Expected` 扩成 **4 参**、`buildExpectedClosure` 扩成 **7 参**、`evaluateClosure` 扩成 **5 参**，新增 `ActualSide` record（承载 Node 侧「先挂 actual 再 `delete`」的那五个键，见 §6）、`formatHashIssue`（告警文案 `[哈希] ` / `[ID集合] ` / `[向量库] ` / `[向量新鲜度] ` / `[多余属性] ` 前缀）与 `opaqueCategoryMap`。五个新灰度键 `CLOSURE_HASH_MODE` / `CLOSURE_ID_SET_MODE` / `CLOSURE_VECTOR_SCALARS` / `CLOSURE_VECTOR_FRESHNESS` / `CLOSURE_PROPS_MODE` 都是**三态 `off` / `warn` / `fail`**、缺省 `warn`（⚠ 与 `7b1d6c1` 那两个缺省 `fail` 的键**不同**：五类新检查是首版观察期）。**golden 段数仍未变**，内容已按上游 HEAD 重刷 |
| `tools/graph-backend/property-registry.js` | ~~137~~ → **209** | **`core/backend/PropertyRegistry.java`（180 → 277 行）** | ✅ | 上游 commit `7b1d6c1` 新增。「哪些属性归部署链路管」此前散落在各条 Cypher / schema 常量里，于是**字段从写入口径下线后旧值在库里永久残留**（两个后端都不会自动删属性），而增量清理的范围又只能按「当前版本写了什么」推 ⇒ 下线的字段永远进不了清理列表。登记表把它收成一处：`NEO4J` / `HUGEGRAPH` 两张 `label → {written, deprecated}` 表 + `STORES` / `SAFE_KEY` / `SCENE_META_PROPS`（15 个，**从 `TreeRows.SCENE_META_SECTIONS` 派生**，避免两处清单漂移；本地扩展：新增 `boundaryDefinition` → `sd_boundary_definition`，仅落场景元数据、不进向量化）+ `writtenKeys` / `deprecatedKeys` / `managedKeys` / `sceneCleanupKeys`。Neo4j 只删 `deprecated`，HugeGraph 的「先清后写」删 `managed`（written + deprecated）；`sceneCleanupKeys` **刻意不含** `scene_type` / `scene_index` / `leaf_key` / `leaf_ref` / `title`——这五个由 `SCENE_UPSERT` 无条件覆盖写，先删反而会在「场景锚点缺失、场景被跳过」时抹掉在用的数据。`graph_id` / `id` 是结构键，不参与清理故不登记。⚠ 字段下线时的纪律：把 key 从 `written` **挪到** `deprecated` 并注明下线版本，**不要删记录**（删了存量库里的旧值就再也清不掉）。⚠ **上游 commit `f07499e`（+72 行）之后新增四张表 / 两个函数**：`HASH_EXCLUDE`（**不进内容哈希**的字段：`updated_at` 这类系统字段每轮都漂，进哈希会让增量恒判「内容变了」）、`STRUCTURAL_KEYS`（`graph_id` / `id` 这类结构键）、`FIELD_ALIAS`（同一语义在两个后端叫不同名字时的归一）、`hashFields(backend, label)`（`ClosureHash` 用它决定哈希哪些字段）与 `allowedPropKeys(backend, label)`（`VectorClosure.countExtraProps` 用它判「多余属性」——凡不在登记表里的字段都算历史迁移残留）；`SAFE_KEY` 同步扩口径 |
| `tools/graph-backend/content-check.js` | 353 | **`core/backend/ContentCheck.java`（779 行）** | ✅ | 上游 commit `7b1d6c1` 新增。闭合校验从「数量对齐」升级到「数量 + 内容」的**纯函数**层：`buildExpectedContent`（标题 / 场景字段 / 文本 / ROOT id 四类期望）、`buildActualContent`（把 `readServerBaseline` 回读的原始集合归一成同口径，兼容 Neo4j 的 `nodes` 与 HugeGraph 的 `vertices`）、`compareTitles` / `compareSceneFields` / `compareTexts` / `compareHasSceneAnchors` / `compareContent`、`multisetDiff` / `contentMode` / `endpointId` / `trunc`。两个后端与增量预演**共用同一套比较口径**（三个调用点不再各写一套）。⚠ Node 的 `scenes` / `texts` 是 `Map`，而 `JSON.stringify(new Map(…))` **恒为 `{}`** ⇒ Java 用 `ExpectedContent(json, scenes, texts)` record 把「可序列化视图」与「内存映射」拆开（见 §6）。失败文案是**面向运维的中文串**，会原样进部署进度 / 审计日志 / 预演响应，因此逐字复刻：`Scene.<字段> 不一致=<n>（含缺失场景 <m>）`、`SceneText.text 不一致=<m>，缺失=<n>，多余=<k>`、`HAS_SCENE 边缺失=<n>` / `HAS_SCENE 端点不一致=<n>`、`关系边端点不一致：缺失=<n>，多余=<m>`；样例上限 5 条、失败信息里引用的样例上限 3 条、`trunc` 超 160 UTF-16 码元截断加 `…` |
| `tools/graph-backend/content-hash.js`（93） | 93 | **`core/backend/ContentHash.java`（213 行）** | ✅ | 上游 commit `f07499e` 新增。**逐内容摘要**的最底层：`normalize`（把值折成可比较的稳定形态：`undefined` ≡ `null`、数字走 `JsNumbers.toString`、字符串 `jsTrim`、数组/对象递归）→ `canonical`（键排序后的紧凑串）→ `hash`（`sha1` 前 16 位）。`DeployClosure` 与 `ClosureHash` 都建立在它之上 ⇒ **两侧必须逐字节同口径**，差一个空格就是「明明没改内容却判成全量变更」 |
| `tools/graph-backend/closure-hash.js`（352） | 352 | **`core/backend/ClosureHash.java`（626 行）** | ✅ | 上游 commit `f07499e` 新增。闭合校验的**内容摘要**那一类：`hashFields(backend, label)`（哪些字段进哈希，取自 `PropertyRegistry.hashFields`——**系统字段与结构字段一律排除**，否则 `updated_at` 每轮都漂）、`actualHashFields`（回读语句要 `RETURN` 哪些列，对拍假驱动按它逐字段建行）、`buildExpectedHashes` / `compareHashes`（逐 ID 比对，缺失 / 多余 / 不一致三态）、`hashRecords`（期望摘要表，`Map<id, Map<field, value>>` ⇒ Java 用 `ObjectNode`，见 §6）。四类对象各一份：`FunctionNode` / `Scene` / `SceneText` / 关系边。灰度开关 `CLOSURE_HASH_MODE`（`off` / `warn` / `fail`，缺省 `warn`），告警前缀 `[哈希] ` |
| `tools/graph-backend/deploy-manifest.js`（391） | 391 | **`core/backend/DeployManifest.java`（809 行）** | ✅ | 上游 commit `f07499e` 新增，边数口径修正来自 `e8b640e`。**部署清单**：记录「上一轮成功部署」无法从库内容反推的两类事实——① 模型 / 维度 / 方言指纹（向量本身不记录由哪个模型生成，事后无法判断新旧）；② 上一轮确认成功的应有数量（用来判断本次回读到的基线是否完整）。存储两层：**L2** 目标库内 `DeployMeta` 顶点（权威，随库备份 / 迁移）+ **L1** `data/deploy-manifests.json`（快速读取、离线兜底）；读取顺序 L2 → L1 → `manifest_missing`，写入顺序 L2 → L1（都发生在闭合 ok 之后），**任意一层失败都不阻断部署**（最坏情况是下一轮读不到清单 ⇒ 保守地全量重写一次向量）。`embeddingFingerprint` / `decideVectorRewrite`（reason 码矩阵见 §4 的 `GraphDeployDiff` 行）/ `readDeployManifest` / `writeDeployManifest` / `countBusinessEdges`（**只数**层级边 + `same_as` + `confusable_with`，`e8b640e`）。⚠ `COUNTED_EDGE_TYPES` 必须与清单**同口径**，否则 `HAS_SCENE` 锚定边会让增量**永久**降级全量 |
| `tools/graph-backend/vector-closure.js`（215） | 215 | **`core/backend/VectorClosure.java`（405 行）** | ✅ | 上游 commit `f07499e` 新增。向量库那一侧的两类闭合：① **标量对账**（`compareScalars`：库内标量 vs 本轮期望标量，逐 pk 比对，`CLOSURE_VECTOR_SCALARS`）；② **新鲜度抽样**（`compareFreshness`：读回库内 `embedding` 与本轮目标向量算**余弦**，判定「库里那条是不是这一轮该写的版本」，`CLOSURE_VECTOR_FRESHNESS`）。两者的读回语句都逐字复刻（新鲜度是 `MATCH (t:SceneText {graph_id:$gid}) WHERE t.id IN $ids RETURN t.id AS id, t.embedding AS embedding`）。另含 **多余属性检测**（`countExtraProps`：回读时带 `keys(n) AS __propKeys`，凡不在 `PropertyRegistry.allowedPropKeys` 登记表里的字段都算多余，`CLOSURE_PROPS_MODE`）。告警前缀分别是 `[向量库] ` / `[向量新鲜度] ` / `[多余属性] ` |
| `tools/graph-backend/contract.js`（79）/ `model.js`（50） | 129 | `core/template/TemplateDrivenGraphValidator.java` + `core/backend/GraphIds.java` | ✅ | 骨架关的 11 个 `GEN_*` 与顶点/边 ID 规则，Phase 1 / 批次 2A 已交付 |
| `tools/graph-backend/contract.js` 的**接口面 + 注册表** | 79 | `core/backend/{GraphBackend,GraphBackends,DeployRequest,DeployProgress,BatchProgress}.java` | ✅ | 批次 2C-2b-1 从 Phase 1 的占位骨架**重塑成 Node 契约**：`GraphBackend` 只剩 `id()` / `capabilities()` / `deployDocument(DeployRequest)`（Node 的 `REQUIRED_METHODS` 就只有 `deployDocument`），`DeployRequest` 改成不可变 + `Builder`（`document` / `graphId` / `target` / `batch` / `steps` / `prebuilt` / `vectorStore` / `onProgress`，批次 2C-2b-2a 再补 `mode` / `diff` / `clean` / `storeEmbedding` / `template` / `client` 六项）。**Phase 1 那个 `DeployResult` 已删除**——Node 侧没有对应物，`summary` 是动态对象，直接用 `ObjectNode` 返回。新增 `DeployProgress(step, payload)` 与 `BatchProgress(done, total, batches)` 两个回调接口（刻意不合并，也不与 `VectorProgress` 合并：后者多一个 `extra`）。注册表 `GraphBackends` 已随 **批次 2C-2b-2a** 落地：`REQUIRED_METHODS=['deployDocument']`、`BUILTIN_BACKENDS=['neo4j','hugegraph']`（neo4j 在前）、`backendIdOf` / `validateBackend` / `registerBackend` / `unregisterBackend` / `resolveBackend` / `listBackends`，**5 条 golden 0 diff**（§3.12 段 G）；G 段的 `defer()` 登记同步撤销 |
| `tools/vector-store/contract.js` 的**接口面** | 79 | `core/backend/{VectorStore,VectorProgress}.java` | ✅ | 批次 2C-2a 从 Phase 1 的占位骨架**重塑成 Node 契约**：`ensure` / `upsert` / `count` / `pruneStale` / `close` + 三个 external-only 的 `listPks` / `sample` / `search`，`external()==false` 时编排层跳过 upsert/count。参数一律 `ObjectNode` 而非 record——各 provider 认的键并不一样，用 `ObjectNode` 才能让 Java 与 Node 消费**同一份** golden 语料 |
| `tools/graph-backend/hugegraph-client.js` | 670 | `core/backend/HugeGraphClient.java` | ✅ | 批次 2C-2b-1。HugeGraph REST + Gremlin 客户端：`request` 的重试/退避与错误码矩阵（`HG_HTTP_<s>` / `HG_RETRYABLE` / `HG_TIMEOUT` / `HG_NETWORK_ERROR` / `HG_UNKNOWN`）、`gremlin` 的两条 `HG_GREMLIN_ERROR` 出口、schema CRUD 的 `taskId` 提取、`getTask` / `waitTask` / `waitAnyTask`、计数与取值族、批量写入分片、`dropVertices` / `dropVerticesByIds`（`dropVertices` 的轮次上限自上游 commit `4c13a11` 起**按数据量自适应**：`ceil(initial / batch) + 20`，不再是静态 50——配小批量时静态上限会把「还在正常下降」误判成 `HG_DROP_INCOMPLETE`，因此 `initial` 必须先算出来）；上游 commit `7b1d6c1` 再补三个读回/清理方法——`readVertexFields(label, graphId, fields)`（按字段白名单读回，供内容体检）、`dropVertexProperties(label, graphId, keys)`（删已下线属性，返回 `{label, dropped}`）、`readEdges(graphId, edgeLabels)`（`elementMap` 形态 `{id, label, OUT:{id,label}, IN:{id,label}, …props}`，供端点身份校验）。传输走 `core/http/HttpTransport` SPI（**不引 `hugegraph-client` npm 的对等 Java 库**，避免与宿主依赖冲突），对拍口径是「有序 `(url, method, headers, body)` + 归一化结果 + 错误码」，不比传输层字节。76 + 23 + 49 = **148 条 golden 0 diff**（§3.12 段 B/C/D） |
| `tools/graph-backend/hugegraph-schema.js` | 414 | `core/backend/HugeGraphSchema.java` | ✅ | 批次 2C-2b-1。schema 常量（37 `PROPERTY_KEYS` / 3 `VERTEX_LABELS` / 5 `EDGE_LABELS` / 9 `INDEX_LABELS`）+ `planSchema` 三桶划分 + `validateExisting` / `appendable{Vertex,Edge}Label` + `ensureSchema` / `inspectGraph` / `resetGraph`。**「只增不减」演进策略**：已有 label 只缺新增属性时走 `action=append`，不重建（重建会连带清数据）；实际存在期望里没有的属性时 append 删不掉 → 落回严格校验报 `SCHEMA_MISMATCH`。29 + 24 = **53 条 golden 0 diff**（§3.12 段 E/F） |
| `tools/graph-backend/hugegraph-backend.js` | 779 | `core/backend/HugeGraphBackend.java` | ✅ | 批次 2C-2b-2a。`clientForTarget`（url 只从 target 取，`graph/graphspace/user/password/apiStyle` 五项回落 `HUGEGRAPH_*`）/ `buildHugeGraphRows`（树 + 向量三层 + 场景元数据合并到 Scene 顶点，`sceneId` 去重）/ `collectCounts`（九条计数脚本）/ `deployDocument` 全流程：`connecting → schema → cleaning → vertices → edges → [vectors → prune → reconcile] → closure → done`，含 7 条错误出口、增量分支（只写 diff 点名的顶点/边/向量 + `nodeIdDrift` 清理，向量写入集按 `GraphDeployDiff.needEmbeddingKeys` 裁剪、无需重算时 `vectors` 只发汇总事件）、`storeEmbedding` 时 SceneText 批上限夹到 50、`replaceEdgeWithProps`（先 drop 再单条 upsert，因为批量边接口幂等跳过不覆盖属性）。上游 commit `7b1d6c1`：Scene 顶点改**先清后写**（`dropVertexProperties` 用 `managedKeys` 全量、元数据用 `sceneCleanupKeys`）、关系边**整表重建**、新增 `computeOrphans(functionIds, expectedRootIds, childIds)`（孤儿判定改按**期望 ROOT id** 豁免——自带 `node_type=ROOT` 的游离顶点不再被放过；id 一律按字符串对齐，数字/字符串混用也能豁免）、闭合并入内容级比对且 `summary.references` 换成 `actualReferences.deepCopy()`（含 `hasSceneAnchorMismatch` / `hasTextAnchorMismatch`）、场景锚点缺失时**显式告警并跳过**场景顶点与挂载边更新（`summary.skippedSceneAnchors`）。`HUGEGRAPH_CLEAN_BATCH` 的代码默认值经两轮下调：`935125f` 只改部署建议值（1000 → 500，代码不动），`b840d5e` 才把代码默认值降到 **100**（实测 33k 顶点库：100≈0.3s / 300≈29.5s / 500 超时整批回滚），Java 两轮都跟随（见 §6）。**27 条 golden 0 diff**（§3.12 段 H），其中 7 条走通了「闭合校验成功」路径 |
| `tools/graph-backend/neo4j-backend.js` | 1213 | `core/backend/Neo4jBackend.java`<br>`core/backend/Neo4jDriver.java`<br>`core/backend/Neo4jHttpDriver.java` | ✅ | 批次 2C-2b-2a 落地**常量层与纯函数**：11 条 Cypher 常量（`VECTOR` / `VECTOR_LEAF_LABEL` / `SCENE_META` / `TREE_NODE` / `TREE_LEAF` / `TREE_EDGE` / `SAME_AS_EDGE` / `CONFUSABLE_EDGE` / `PRE_CLEAN` / `PRE_CLEAN_BATCH` + `PRE_CLEAN_BATCH_SIZE=2000`）、`RELATION_LABELS` 白名单、`relationCypherForType` / `treeCypherForType`（label 不能参数化，白名单是唯一防线）、后端形状（**6 条 golden 0 diff**，§3.12 段 I）。批次 2C-2b-2b 补齐**写入主体**（`Neo4jBackend` 250 → **1749** 行）：`deployDocument` 全路径（`connecting → cleaning → indexing → vectors → vectorIndex → tree → sceneMeta → reconcile → closure → done`，`reconcile` 仅增量发射，只校准 SceneText 的 `leaf_ref / scene_ref / title`；含抽样一致性自检、增量分支、场景元数据未纳管字段告警、闭合失败与严格模式两条错误出口）、`readGraphState`（四类分页读回，形状对齐 HugeGraph 侧以共用还原适配器）、`readPaged`（2000/页 + 单页失败**重建 session** 重试 5 次 + `1500×(attempt+1)` 退避 + 只对连接类错误重试 + `skip` 上限 500000 安全阀）、`preClean`（安全轮次上限 `ceil(2e6/batchSize)`）、`deleteByCypherIds`（批 500，**Node 未导出**）、`ensureIdIndex` / `findVectorIndex` / `waitIndexOnline`（120 轮 × 2s）、`SCENE_UPSERT_CYPHER`（Node 内部常量，Java 侧保持 **private**）。上游 commit `7b1d6c1`：`SCENE_UPSERT` 的 `title` 改从 `row.title` 取（不再 `SET s.title=n.title`）、`TREE_NODE_CYPHER` 补 `n.title=row.name`、已下线属性按 `deprecatedKeys("neo4j", label)` 清理、孤儿判定改 `WHERE NOT (n.id IN $rootIds)`（`expected.rootIds` 为空才退回 `NOT (n:ROOT)`）、闭合并入内容级比对 ⇒ `readGraphState` 新增标题 / 场景字段 / 文本 / 端点四类读回语句。⚠ 顶点上**没写过**的属性在 Node 侧读回是 `undefined`（`JSON.stringify` 整键省略），而 `RETURN n.x AS x` 拿到的是 **null**（Bolt 语义）⇒ 前者用私有助手 `putDefined`（null 不写键）、后者仍走 `putRaw`，两条口径不能混。**42 条 golden 0 diff**（§3.12 段 I-2；条数未变，`deployFullHappy` 的语句数 37 → **45**、调用数 42 → **50**，即内容级读回**加**了语句而不是替换） |
| —— Node 无对应物（`neo4j-driver` npm 包） | — | `core/backend/Neo4jDriver.java`（167）<br>`core/backend/Neo4jHttpDriver.java`（436） | ✅ | 批次 2C-2b-2b 的**新增接缝层**。`Neo4jDriver` 是 `driver → session → (run \| beginTransaction)` 的最小 SPI（含 `Result` / `Record` / `Transaction` / `Factory`；`Record.get(String)` 对**未知字段抛错**以对齐 Bolt），对拍的接缝就定在这里。`Neo4jHttpDriver` 是默认实现：走 Neo4j 的 **HTTP transactional API**（自动提交 `POST /db/{db}/tx/commit`；显式事务 `POST /db/{db}/tx` 取 `commit` URI → `POST …/tx/{id}` → `POST …/commit` / `DELETE …/tx/{id}`），Basic 认证，响应壳 `errors` 非空即映射成带服务端 `code`/`status`/`path` 的 `RemoteServiceException`，单请求超时 600s，整数参数走 `Long`（Cypher 的 `LIMIT` 不收 `2000.0`）。**Bolt 地址重写**见 §6。传输走 `HttpTransport` SPI，另有 **21 例非 golden 自检**（`Neo4jHttpDriverTest`）钉住地址重写 / 事务映射 / 参数类型 / 错误映射 |
| `tools/graph-deployer.js` | 340 | `server/service/DeployTargets.java`<br>`core/deploy/GraphDeployer.java` | ✅ | 批次 2C-1 移植**目标层四件套**（`DEPLOY_TARGET_META` / `targetFromEnv` / `availableTargets` / `deployTargetsInfo`，17 组环境变量组合 0 diff）；批次 2C-2c 补上 `resolveDeployDocument`（五种文档来源）与 `deployGraph`（逐目标编排 + 进度事件 + `results`/`failed`/`failures` 聚合），`GraphDeployer` 落在 **core**（零 Spring、日志走 `System.Logger`），路由侧通过 `server/service/DeployOrchestrator` 这个单方法接缝调用。对拍 59 例（`parity/dump-deployer.js` 的 B+C 段），见 `03-parity-testing.md` §3.13 |
| `tools/vector-store/*` | ~900 | `core/vector/{VectorStores,MilvusClient,MilvusStore,Neo4jNativeVectorStore}.java` | ✅ | 批次 2C-2a（Milvus REST + 原生通道）。**是 `POST /deploy-graph` 的硬依赖**：`graph-deployer.js:26` require `vector-store/contract.resolveVectorStore`（原先误判为 Phase 3 `/extract` 的附属，见 `00-migration-plan.md` §3）。`VectorStores` 是**实例级**注册表（不是 Node 的模块级全局）——milvus 工厂需要 transport + env + 假时钟，`MilvusClient` 的 867 行含全部重试/退避/`loadState` 轮询/`normalizeCount`/`normalizeHits` 口径，`MilvusStore` 含 408 批大小减半与 `deadline` 语义。对拍 328 用例（`parity/dump-vectorstore.js` 九段 A–I），见 `03-parity-testing.md` §3.11。⚠ **上游 commit `f07499e`（`milvus-store.js` +159 行 → 498 行）之后**：`MilvusStore`（**1013 行**）新增 `SCALAR_FIELDS` 常量与 `expectedScalars` / `scalarsOfRow` / `readScalars` / `readEmbeddings` / `reconcileScalars` / `readSchemaFields` / `queryData`，承接部署序列里 `prune` 之后那个新阶段 **`reconcile`**（前端标签「校准向量库标量」）；`VectorStore` 接口同步新增 **4 个 `CAP_*` 能力位 + `supports(String)` + 4 个 default 方法**（替代 Node 的 `typeof store.X === 'function'` 运行时探测，见 §6）。`vectorstore-golden.json` 本轮**已重刷** |
| `tools/embedding-service.js` | 327 | `core/embedding/{EmbeddingRoutes,EmbeddingRoute,EmbeddingClient,HttpEmbeddingClient,EmbeddingService,EmbeddingProgress}.java` | ✅ | 批次 2C-2a。三处调用方：`scene-text-exporter.vectorizeMaterials`（2C-2c 已接，`SceneMaterials.vectorizeMaterials` 的 `Embedder` 参数）、`graph-deployer.js:23` 的 `flushDiskCache`（2C-2c 已接，`GraphDeployer` 构造器第五参 + `@Bean(destroyMethod="shutdown")`）、两个后端各自的 `embeddingStatus` / `verifyEmbeddingConsistency`（随 2C-2b）。路由解析（`EMBEDDING_*` / `SILICONFLOW_*` 环境变量 → qwen / siliconflow / maas；原 `MODEL_MODE` 随内网信封删除，见上面 🗑 那两行）、磁盘缓存（sha256 键 + 2s 落盘定时器）、批处理与并发上限 2、进度事件全部逐字对齐；`HttpEmbeddingClient` 刻意放在 `core` 而不是 `server`，走 `HttpTransport` SPI 注入 |
| `tools/scene-text-exporter.js` | 79 | `core/source/SceneMaterials.java` | ✅ | 批次 2C-1 移植 `collectSceneMaterials`（`SCENE_NODE_TYPES` = LEAF/CATEGORY/DOMAIN、`scenes` 必须以 `[` 开头且能 `JSON.parse` 成数组、两类素材 `title_description`（`userGoal：description` 合并 + 单侧降级）/ `alias`（`recall_term_set` 已移除，召回词组只留在场景元数据里供词法通道使用，不再进向量）、`leafKey` = `func_id \|\| node.id`、`stats` 三计数）；批次 2C-2c 补上 `vectorizeMaterials`（`Embedder` 单方法接口注入，生产侧接 `EmbeddingService::embedTexts`）。Node 那句「向量化不闭合」守卫恒不成立，属**死代码，原样保留**（`03-parity-testing.md` §7 #128） |
| `tools/{neo4j,hugegraph,milvus}-ssh-tunnel.js` | 398 | `server/spi/SshTunnelTransport.java`<br>`server/spi/SshTunnelSpec.java`<br>`server/adapter/MinaSshTunnelTransport.java`<br>`server/service/SshTunnels.java`<br>`server/config/SshTunnelConfiguration.java` | ✅ | 批次 2C-2c：三份几乎同构的文件（差异只有五处：env 前缀、`directUrl` 读的键、两个默认端口、错误文案里的产品名、URL scheme）收成**一个 `Descriptor` + 一份状态机**，避免同一段逻辑写三遍后各自漂。传输层用 **Apache MINA SSHD 2.13.2**（不用 JSch），照 `DocumentTextExtractor` 的模式做成 **SPI + 条件装配**（`@ConditionalOnClass(SshClient.class)` + `@ConditionalOnMissingBean(name="sshTunnelTransport")`），宿主注册同名 Bean 即整体替换；`sshd-core` 以 `<optional>true</optional>` 停在 server 并排掉 `jcl-over-slf4j`。SPI 的三个方法刻意一一对应 Node 的三次 socket 操作，于是**七步状态机留在 `SshTunnels` 里逐字对拍**（`directUrl` 8 组 + `ensure` 35 组 + 单例复用，见 `03-parity-testing.md` §3.13）；传输层本身不对拍（沙箱禁 socket）。`readConfig()` 的错误文案逐字对齐（§3.10 / §3.13） |
| `tools/graph-extractor.js` | 1829 | **`core/extract/GraphExtractor.java`（3715 → **3746** 行）**<br>**`core/extract/RoutedExtractorLlm.java`（237 行）** | ✅ | **30 个方法全量移植**（批次 3D-2a + 3D-2b）。3D-2a 落地 **不碰模型的 23 个**：名称归一三件套（`normalizeEntityName` / `stripCommonSuffix` / `matchType`）、条目归一与截断抢救（`coerceEntity` / `coerceRelation` / `salvageObjects` / `parseExtractionResult`）、prompt 两件套（`extractionSystemPrompt` / `buildExtractionPrompt`）、归并与冲突（`resolveEntities` / `mergeEntity` / `detectAndResolveConflicts`）、改名与乱码修复（`normalizeMergedNames` / `repairMojibakeNames`）、三条类型与唯一性守卫（`promotePathParents` / `promoteTopLevelDomains` / `enforceRootUniqueness`）、端点守卫与对齐（`enforceRelationEndpoints` / `alignRelationEndpoints`）、路径字段填充与文件名守卫（`fillFieldsFromPaths` / `dropFilenameEntities`）、孤儿补挂与去冗余祖先边（`attachOrphansFromPaths` / `dropRedundantAncestorEdges`）。**381 例 golden 0 diff**（`03-parity-testing.md` §3.22 十八段 A–R）。三条设计约束：①**键序即契约**（`coerceEntity` 是 `name,type,description,sourceDoc,sourceChunk,confidence[,fields]`，而 `attachOrphansFromPaths` 补的边是 `source,target,type,sourceDoc,confidence`，与 `coerceRelation` 的 `source,type,target,…` **顺序不同**）⇒ 一律 `ObjectNode`，不用 POJO；②**就地改写**（守卫链大半是「返回 relations、就地改 entities」，换向修复还是**原地交换值**、键位不动）；③**对象身份**（`resolved[seen[key]]` / `entityKeep.has(e)` / `e !== keep` 全是**引用相等**，而 Jackson 的 `equals` 比内容 ⇒ 这些位置一律用 `IdentityHashMap` 撑的集合）。日志走可注入的 `LogSink`（默认 `System.Logger`）。**3D-2b 落地剩余 7 个出网方法**（`_callLLM` / `_extractBatch` / `_runExtraction` / `extractFromContent` / `extractFromDocsResumable` / `_repairOrphansAndGaps` / `_discoverCrossChunkRelations`），出网经 3A 收口的 `LlmClient` 抽象、由 **`RoutedExtractorLlm`** 承接（`ChatOptions` 透传 `temperature` / `topP`）；三个可注入接缝 `Sleeper` / `Clock` / worker `Executor` 让退避、时间戳与并发在测试里**完全确定**（对拍注入的是单线程 FIFO executor，**不真睡**）。`extractFromDocsResumable` 的 worker 池宽度对拍口径是 `clampConcurrency` = **`ceil` 之后的整数**（`Math.max(1, Math.min(Number(opts.concurrency) \|\| 3, 8))`），并由 `assertExtractedExpressions()` 对 Node 原文那两行表达式做**逐字对拍**。**批次 3D-3 的两处可见性调整**（+31 行，零行为变化）：①`ResumableOptions` 的 `docDone()` / `gleanStart()` / `gleanDone()` / `concurrency()` / `completed()` / `gleaned()` 六个建造者访问器由包级转 **public**，并补一个 `public JsonNode gleaning()`——因为 SPI `ExtractEngineFactory` 在 `server` 模块里构造它，包级访问器够不到；②新增只读 `public ObjectNode snapshot()`（7 键，键序 = Node 对象字面量的书写序，三个 `on*` 回调记成 `typeof === 'function'` 的**布尔值**），随 SPI 一起暴露给宿主做诊断 |
| —（Node 在路由里直接 `new (require('../tools/graph-extractor'))({...})`） | — | `server/spi/ExtractEngineFactory.java`（54 行，含内嵌 `@FunctionalInterface ExtractEngine`）<br>`server/adapter/GraphExtractorEngineFactory.java`（53 行） | ✅ | 批次 3D-3 的**新增接缝层**。为什么必须在**整引擎**这一层打桩而不是在 `_callLLM` 那层：`GraphExtractor` 是 `final` 的（30 个方法已被 `graphextractor-golden.json` 的 **381 例**逐字钉住），**无法子类化**；而 Node 侧的 `/extract` 路由面生成器就是把 `tools/graph-extractor.js` 在 `require.cache` 里**整体换掉**的。若只在 `_callLLM` 层打桩，路由面用例会被内核行为污染，3D-2b（内核）与 3D-3（路由）两批语料的边界就糊了。SPI 只一个方法 `create(JsonNode routeSpec, JsonNode entityTypes, JsonNode relationTypes, String rootTitle) → ExtractEngine`，`ExtractEngine` 只一个方法 `extract(ArrayNode docs, JsonNode options) → JsonNode`。默认实现把 `RoutedExtractorLlm` 装进去、返回 `extractor::extractFromDocsResumable`；装配是 `@Bean @ConditionalOnMissingBean`（`GraphBuilderServerConfiguration`，插在 `llmClient` bean 之后），**必须走 `@Bean`** 而不能在 `@Service` 里自造，因为它要读 `modelEnv(properties)`（`private static`）。宿主接平台侧统一抽取网关时声明同类型 Bean 即整体替换（与 `DocumentTextExtractor` / `SshTunnelTransport` / `OfflineConfigStore` 同一套路）|
| `tools/graph-audit.js` | 1220 | **`core/quality/GraphAudit.java`（1253 行）**<br>**`core/quality/AuditPrompt.java`（538）**<br>**`core/quality/AuditPartition.java`（275）**<br>**`core/quality/PartitionedAudit.java`（391）**<br>**`core/quality/AssetRules.java`（185）** | ✅ | 批次 3B-2 **全量移植**，按职责拆成五个类（Node 是一个 1220 行的模块）：`GraphAudit` 持 `AUDIT_LIMITS` 13 个常量 + `buildContentIndex` + `deterministicAudit`（**18 类 finding**；⚠ 批次 3E-2 起它的 `nodes`/`edges` 走 `iterableOf`——真值非数组时**抛** `UnsupportedOperationException("<field>.forEach is not a function")` 而不是折成空表，台账 **#211**，与只读 `.length` 的 `needsPartitionedAudit`（走 `listOf`，**不抛**）刻意并存不合并）+ `mergeAuditFindings` / `overlapRatio` / `severityRank` + `parseAuditResponse`；`AuditPrompt` 持 prompt 的三段拼装（`auditPreambleLines` / `nodeLines` / `edgeDistributionLines` / `groupedEdgesLines` / `auditFocusLines`）与 `buildAuditPrompt` / `buildPartitionAuditPrompt` / `buildGlobalAuditPrompt`；`AuditPartition` 持 `needsPartitionedAudit` / `splitComponent` / `partitionGraph`；`PartitionedAudit` 持 `runPartitionedAudit` 的编排（**注入式 `Sleeper` 与 `executor`**，测试里同步跑完）；`AssetRules` 持 `deriveEntityTypes` / `deriveRelationTypes`——这两个函数在 Node 是 `routes/org-graph.js` 的**模块内私有函数**，审核外壳（原 `/audit`，现 `/audit-stream`）只用它们的 `desc` / `examples`，`fields` / `source_types` / `target_types` 是给 3C `/generate`、3D `/extract` 用的，一并移植是因为它们与 `desc` 出自同一次遍历。golden 生成器靠**追加导出**（往路由文件副本尾部 append 一行 `module.exports.__derive`）才拍到它们。CLI 入口（`require.main`）不移植。**247 例内核 golden 0 diff**（`parity/dump-graphaudit.js`，见 `03-parity-testing.md` §3.17；M 段的 24 个路由场景已随 `/audit` 下线删除） |
| `tools/id-tree-mapper.js` | 1051 | `core/projection/IdTreeMapper.java` | ✅ | 批次 2B-2 提前拉进来（`/reviews/apply` 的重投影硬依赖）：`buildDocumentFromIdTree`（427 行）+ `detectIdTreeColumns` / `detectPathTreeColumns` / `inferSceneType` + 19 张表头别名表。批次 2D-1 补上 `parseTabularSections`（多表文本 → 表格区段，含末行截断重试）。**批次 3D-1b 补上 `buildDocumentFromPathTree`（路径前缀建树，315 行，`IdTreeMapper.java:862`）——全文件导出齐了**。唯一调用方是 `POST /extract`（`routes/org-graph.js:2969`，**批次 3D-3 已接通**）；2D 当时改判到 Phase 3 是因为「没有端点能驱动 ⇒ 无法对拍」，3D-1b 用**纯函数 golden**（D 段 74 例）解决了这一半，3D-3 的 F 段（96 例路由面）解决了另一半 |
| `tools/enhance-proposals.js` | 989 | `core/quality/EnhanceProposals.java` | ✅ | 七类任务（E01–E07）的注册表与双向校验、按 `code` + `values.mode` 的任务分派、`propose()` 编排（活跃任务作进度分母、任务级/批次级进度、`pp-` + sha1 指纹的稳定提议 ID）、E01/E06 的 LLM 批次生成（每批 10 个目标、失败降级为 `deferred`）、`suggestRelation` / `relationExists` 的关系提议、`groupByFuncId` 走 `JsonValues.jsObjectKeys`（JS 对象键序：数组索引样式键按数值升序在前） |
| `tools/review-store.js` | 349 | `core/review/ReviewStore.java` | ✅ | 会话 schema、`itemFromProposal`（JS 的「值为 undefined 时整键不出现」逐条对齐）、`computeStats`（自增条件是「decision 恰好是 stats 的键」而非「属于五种合法决策」）、`createReview` + `keep` 淘汰、`load/save/list/latest/prune`、`decideReview` 的四类 `ignored` 原因与判定顺序、`recordApplyResults` |
| `tools/review-apply.js` | 538 | `core/review/ReviewApply.java` | ✅ | 批次 2B-2：源表补丁（`SOURCE_ARRAY_FIELDS` 的 add/remove/replace + `SOURCE_SCALAR_FIELDS` 的标量写）、语义边补丁（E03/E04，有模型时写回 `sameIds`/`confusedIds` + `derived.relationMeta` 再重投影，无模型时直接追加文档边并按 sha1 兜底生成边 id）、前置值校验与 `touched` 链、复检归因（`verified` / `remaining`）、`metadata.review_log` 审计（保留 200 条） |
| `tools/eval-dataset-tools.js` | 654 | ~~`core/eval/EvalDatasetTools.java`~~（🗑 已删除） | 🗑 | **本轮已整体撤回**：端点 `/eval-dataset`、`EvalDatasetService`、10 个 `EVAL_*` 错误码、两份 golden 与全部测试一并删除。以下为批次 3C-1 当时的移植记录：Node 的 12 项导出一一对应（`DATASET_ID` / `DEFAULT_LIMITS` 十个键 / `canonicalJson` / `digest` / `loadGraph` / `buildEvalScaffold` / `deriveEvalDataset` / `validateEvalDataset` / `saveEvalDataset` / `loadEvalDataset` / `runEvalDatasetAction` / `summarize`）+ 4 个 record（`LoadedGraph` / `Derived` / `Saved` / `Loaded`）。`CONNECTIVES` / `uniqueStrings` / `resolveManifestPath` / `buildCases` 四项 Node 也没导出，Java 侧同样只做**包级可见**，免得导出面偏离。`EvalDatasetError` 折进 `GraphBuilderException(code,msg,status)`，422 那条再 `.withDetails(errors)`；10 个 `EVAL_*` 错误码用**内联字面量**而不进 `ErrorCodes`（与 `ReviewStore` / `X6GraphTemplateValidator` 同风格）。**结构性差别只有一处**：Node 的 `DATA_ROOT` 是模块级常量无法注入，Java 每个方法显式收 `Path dataRoot`，由 `EvalDatasetService` 注入 `DataPaths.dataDir()`。`canonicalJson` 复用 `Json.canonicalize`（与 `graph-deploy-diff.js` 那份同构）；5 处 `localeCompare` 走 `JsCollations.compare`、`[...set].sort()` 走 `String.compareTo`；`limits` 一律按 `double` 参与比较与切片（`NaN` 天然表示「零次」，`i < 2.7` 跑 3 次）；落盘字节是 `Json.writePretty(dataset) + "\n"`，改用**原子写**（临时文件 + `REPLACE_EXISTING`，字节相同，属刻意改进）。⚠ **照抄 1 处 Node 真实缺陷**：`buildCases` 的 MULTI 段在 `byDomain` 为空时算出 `domains[NaN]` ⇒ 读 `pool.length` 抛 `TypeError`，于是**空图 / 无可执行叶子意图的图 `derive` 与 `save` 一律 500**（`03-parity-testing.md` §7 #162）。对拍 170 例 golden（`parity/dump-evaldataset.js` 十一段 A–I（生成器另有 J 段路由面）），见 `03-parity-testing.md` §3.18 |
| `routes/org-graph.js:424`（`buildGeneratePrompt`）+ `:596`（`generateOrgDocument`） | （含在 3903 行内） | **`core/generate/GeneratePrompt.java`（541 行，新包 `core/generate/`）**<br>**`core/generate/OrgDocumentGenerator.java`（241）** | 🗑 | **台账 #298 已删除**；批次 3C-2 当时做的是**全量移植**（两个函数本来就在 Node 路由的 `module.exports` 里，不需要「追加导出」那套手法）。`GeneratePrompt` 持五条分支（`intent-graph-v4` 增量 / 新建、`intent-graph` 增量 / 新建、其余走通用）+ schema 段 + 相近节点投影（**V4 截整串 400 码元、IG 逐字段截 160，两边口径不同**，白名单也不同：V4 收字符串**与数组**共 8 键、IG 只收字符串共 7 键）+ few-shot；`OrgDocumentGenerator` 持四句 system prompt、回复整形（`trim` → 围栏剥离 → 首尾大括号提取 → **严格** `JSON.parse`）与七键骨架补齐。⚠ **这两个 `.java` 整个文件是机器生成的**（`parity/emit-generate-prompt.py` / `parity/emit-org-document-generator.py`，从 golden 的五个「裸模板」用例逐字提取长中文文案），**手改会在下次重跑提取脚本时被覆盖**，要改就改脚本。新增 `Json.parseStrict`（堵住 Jackson `readTree` 比 `JSON.parse` 宽松的两处）与错误码 `ORG_GRAPH_GENERATE_INVALID_JSON`。**113 例 golden 0 diff**（§3.19 段 A/B/C） |
| `routes/org-graph.js:945`（`chunkContent`）+ `:880`（`buildExtractDigest`） | （含在 3903 行内） | **`core/extract/ExtractChunker.java`（406 行，新包 `core/extract/`）**<br>**`core/extract/ExtractDigests.java`（59）** | ✅ | 批次 3D-1a **全量移植**（两个函数都是 `routes/org-graph.js` 的**内部**函数，用「copy 路由 + 尾部 append `module.exports.__extract`」的追加导出手法取 golden）。`ExtractChunker` 是 `chunkContent` 的 **JS 全保真**移植，公开 `chunk(JsonNode×5)`（golden 面）与 `chunk(String,int,int,int,boolean)`（给 3D-3 的便捷重载）。三处怪癖一个不落：`maxLen\|\|2400` / `overlap\|\|200` / `maxBlocks\|\|10` 是 **JS 真值判定**（`0`/`''`/`null`/`NaN` 都回落）；`remaining[j]` 的 `j` 必须是**规范数组下标**字符串（`^(?:0\|[1-9][0-9]*)$`，长度 ≤ 9）才取得到字符 ⇒ **小数 `maxLen` 恒走「找不到边界 → 硬切」**；`bestCut = j + 1` 在 `j` 是字符串时是**字符串拼接**（`'40' + 1 === '401'`，随后 `slice(0,'401')` 折回 401）⇒ 整段剩余**一次推完**。另需 `slice` 两端先 `ToIntegerOrInfinity` 再做偏移运算（`slice(-5.9)` 是倒数第 **5** 个字符，顺序颠倒会红）、`slice(-0)===slice(0)` 返回整串、列表正则 `/^[-*•]\|\d+[.)）]/` 的**第二个分支没有 `^` 锚**（必须 `Matcher.find()`，不是 `lookingAt()`）、所有 `trim()` 走 `JsonValues.jsTrim` 的宽空白集。`ExtractDigests` 是断点缓存的文件名摘要 `sha1(jsString(asset)\|jsString(maxChunks)\|(truthy?jsString:"sent")\|jsString(content))`；⚠ 分隔符 `\|` 与各段**都不转义** ⇒ 存在构造碰撞的可能，这是 Node 既有设计，golden 用 `pipeCollisionSame` **把这条性质本身钉住**（不悄悄「修好」）。**81 例 golden 0 diff**（§3.20 段 A/B） |
| `routes/graph-builder-tools.js`（`buildFieldLines` / `buildTemplateFieldSpec` / `buildReviewId` / `buildNodeReviewPrompt` / 围栏剥离） | 294 | **`core/review/NodeReview.java`（510 行，新包 `core/review/`）** | ✅ | 批次 3E-1：节点评审的**纯逻辑层**（零 Spring、零 I/O 之外只读模板文件）。⚠ **两处 `===` 严格比较照抄**——`kind === 'edge'` 出现 3 次（prompt 标题 / 审核要求分支 / `templateFieldSpec`）、`t.type === elementType` 1 次 ⇒ 大写 `EDGE` **不匹配**、模板 `type` 写成数字时**永不匹配**只能靠 `types.length === 1` 兜底。审核 ID = `nr-` + `sha1(payload)` 的 `slice(0,12)`（payload **键序** + 整数样式键的**规范化位置**都被 golden 钉住）。`maxTokens` **12000** |
| —（Node 的字面量散在 `graph-builder-tools.js` 各处） | — | **`core/review/NodeReviewText.java`（190 行）** | ✅ | 批次 3E-1：**整个文件由 `parity/emit-nodereview-text.py`（290 行）从 Node 源码机械生成**（`KIND_EDGE` / `KIND_DEFAULT` / `MAX_TOKENS` / `FENCE_JSON` / `FENCE` 五个常量 + 全部中文文案模板），**手改会在下次重跑提取脚本时被覆盖**。⚠ **Javadoc 里绝不能出现 `*/`**——Node 剥围栏正则的尾巴是 `\s*/gi`，照抄进注释块会**提前闭合**、编译报一串「class, interface, enum, or record expected」⇒ 生成器把正则**写成散文**（`describe()`） |
| `tools/knowledge-builder-data-import.js` | 85 | `core/text/CsvParser.java` | ✅ | 批次 2D-1：`parseCsv` 是 `id-tree-mapper.parseTabularSections` 的硬依赖（多表文本按 `## Sheet:` 切段后每段都要严格解析），所以从「一次性导入脚本」里单独摘出来移植。逐字符状态机：引号纪律（`""` 转义、引号后必须是分隔符或行尾）、BOM、裸 CR、表头唯一性与列数校验。错误码统一 `DATA_PARSE_INVALID`（**Node 侧就是无前缀的裸码**）。脚本的 CLI 入口与 `setOwn` 不移植 |
| `tools/vector-qa/store.js` | 257 | **`core/vectorqa/VectorQaIds.java`（115 行）**<br>**`core/vectorqa/VectorQaStore.java`（555 行）**<br>**`core/vectorqa/VectorQaVectors.java`（116 行）**<br>**`core/vectorqa/VectorQaJsonl.java`（58 行）** | ✅ | 批次 **V1a**：向量质检的存储层全量移植（**89 例 golden 0 diff**，见 `03-parity-testing.md` §3.26）。四条要命的口径：①**过期只看 `task.json` 的 `createdAt` + 7 天**，不看文件 mtime（写质检结果会改 mtime ⇒ 按 mtime 判等于「越用越不过期」），只有 `task.json` **缺失或损坏**时才退回目录 mtime；②`task.json` 是**紧凑** JSON、无尾换行、18 个键顺序固定（与 org-graph 那套两空格缩进**不同**，两边共用一个 `data/` 卷但格式各自独立）；③`input.name \|\| input.fileName` 与 `input.now \|\| Date.now()` 都是 **JS falsy** 判断 ⇒ 空串与 **0** 都算缺省，而 `'   '` 是 truthy 原样当任务名（「trim 后为空就当没传」在**路由层**，V7b 才移植）；④向量是 **f32 小端** + `vectors.index.json`，double→float 的窄化发生在**写盘那一刻**，`-0` 的符号位与 `NaN`/`Infinity` 都要活着过一趟。⚠ 两个 ID 正则收尾写 **`\z`** 而不是照抄 Node 的 `$`：`matches()` 下两者等价，但 `find()` 下 `$` 会放过尾换行，而这两个正则是 `taskDir` 防路径穿越的**唯一**防线。⚠ `renameWithRetry` 在 Node 侧**没导出**，它的 transient 集合（`EPERM/EBUSY/EACCES`）与 `attempts = 5` 改由**机械抽取的源码串**钉住 |
| `tools/vector-qa/texts.js` | 315 | **`core/vectorqa/VectorQaSheet.java`（114 行）**<br>**`core/vectorqa/VectorQaConfig.java`（610 行）**<br>**`core/vectorqa/VectorQaTexts.java`（440 行）** | ✅ | 批次 **V1b**：向量质检的文本抽取层全量移植（**D 段 113 例 golden 0 diff**，见 `03-parity-testing.md` §3.27）。六条要命的 JS 口径：①`str()` **只对字符串** trim，`5` / `null` / `{}` / `true` 一律折成空串，而 trim 走的是 JS **宽空白集**（U+00A0 / U+3000 / U+FEFF / U+2028 ⇒ 必须用 `JsonValues.jsTrim`，台账 #148 / #177）；②`emptyValues` **只有非数组**才回落 `['无']`——显式传 `[]` 得到空表（写反了会让「无」这种占位值重新被当成真文本向量化）；③`inLibrary` 是 `!(f.inLibrary === false)`，**只有严格 false** 关得掉（`0` 与缺失都是 true），而 `asQuery` 是 `!!(f.asQuery)` 真值判定 ⇒ 两者**不同口径**；④`separators` **不 trim**（空格是合法分隔符），只滤空串与非字符串；⑤`split` 的分隔符是**字面量不是正则**，`''.split('')` 是 `[]` 而不是 `['']`，且尾部空段必须保留（Java 的 `String.split` 默认会丢 ⇒ 自己写 `splitLiteral`）；⑥`valueCounts` 按计数降序且**稳定**（同计数保持首次出现序 ⇒ 只能用 `List.sort` 的 TimSort），截断到 20 种后 `validateIntent` 会**跳过**「取值没出现」的告警（看不全就硬判会误报）。⚠ `cellText` 的数值**不能**复用 `JsonValues.jsString`：它对数字走 `Json.numberText`，而后者在 `\|x\| >= 1e21` 时退回 `Double.toString` ⇒ 给出 `"1.0E21"`，JS 的 `String(1e21)` 是 `"1e+21"`（台账 **#222**，xlsx 里出现大数就会分叉）。⚠ `suggestIntent` 与 `cellText` 在 Node 侧**没导出**，只能经 `suggestConfig` / `splitCell` 间接观察，它们的常量改由**机械抽取的源码串**钉住（A 段 `renameWithRetry` 同法）。⚠ `routes/vector-qa.js` 的 `putConfig` 会**原地改** `config.sheet`（只有一个工作表时自动选中），Java 的配置不可变 ⇒ 提供 `withSheet` / `withNameColumn` 派生，可观察产物相同 |
| `tools/vector-qa/workbook.js`（**CSV + xlsx 两条通道** + `summarizeSheets` / `getSheet`） | **37（全部）** | **`core/vectorqa/VectorQaWorkbook.java`（138 行）**<br>**`core/vectorqa/VectorQaCsv.java`（577 行）**<br>**`core/vectorqa/VectorQaTextFormatException.java`（43 行）**<br>**`core/text/JsUtf8.java`（123 行）**<br>（`VectorQaSheet.java` 114 → **162 行**：加 `of()` 工厂与 `toJson()`）<br>——**批次 V2b 再加（xlsx 通道）**——<br>**`core/vectorqa/VectorQaBinaryFormats.java`（200 行，`firstbyte` 的 buffer 支）**<br>**`core/json/JsNumberNode.java`（142 行，JS 数字字面量节点）**<br>**`server/spi/WorkbookReader.java`（42 行）**<br>**`server/adapter/PoiWorkbookReader.java`（92 行）**<br>**`server/adapter/SheetJsCell.java`（219）/ `SheetJsRange.java`（150）/ `SheetJsGrid.java`（172）**（三个都从 `PoiXlsxTextExtractor` 的内部类**提出来**，后者 499 → **116 行**）<br>**`server/config/WorkbookReaderConfiguration.java`（41 行）** | ✅ | 批次 **V2a**：`readCsv` 的两条通道（Buffer / 字符串）+ 两个与文件格式无关的纯函数全量移植（**C 段 109 例 golden 0 diff**：`csv` 87 / `workbook` 22，见 `03-parity-testing.md` §3.28）。⚠ **这一批复刻的不是「一个 CSV 解析器」，而是「SheetJS 在 `{type:'string', raw:true}` 下会怎么走」**——`workbook.js` 自己只写了三行，真正的语义散在 `node_modules/xlsx/xlsx.js` 的四处，Java 按调用顺序**逐层**复刻：①`readSync` 的**首字节分发**（zip / cfb / biff / dbf / xlml / html / dif / rtf / png / tiff / lotus / utf16 十二条分支，未移植的抛 `VectorQaTextFormatException`、`branch()` 报出 SheetJS 的分发名）→ ②`read_plaintext`（跳前导 `\n \r 空格`，撞 `<` 就 **`slice(i)`** 转 `parse_xlml`，**前导空白真丢了**）→ ③`parse_xlml` 的 opening 嗅探（前 1024 字符转小写、**抹掉 `"…"` 片段**，比「`>` 的位置」与「`,` / `;` 的位置」，`-1 & 1023 === 1023` 是关键）→ ④`PRN.dsv_to_sheet_str`（`sep=` 前缀 → `guessSep` → 逐格 `finish_cell` → range 生长 → `defval:''` 矩形化）。六条要命的口径：`raw:true` 让 `finish_cell` 在 `else if(o.raw)` 处**短路** ⇒ 数字 / 日期 / `TRUE` / `=公式` **一律字符串**、SSF 完全不参与；空格子 `t:'z'` **不写进表**但 range **照样生长**（⇒ `a,,c` 与 `a, ,c` 不同、`""` 是空格子）；引号**只在格子首字符是引号时**翻转 `instr`（`startcc === 0x22` ⇒ `x"y"` 是字面量，**落单**的引号不开引号区）；收尾 `finish_cell` 有条件 `end - start > 0`（⇒ **尾随换行不多出一行**）；**表头 trim 而数据行不 trim**（JS trim 吃 U+FEFF ⇒ 「双 BOM」那例第二个 BOM 是被 **trim** 吃掉的）；嗅探窗口只有前 **1024** 字符。另三条只在首字节分发上成立：分发看的是 **`bstrify` 之后**的字节（⇒ 非 ASCII 开头恒落 `0xC2..0xF4`，`0xD0` / `0xFF` / `0x89` 三支**不可达**，`0xEF` 可达只因「双 BOM」）；`firstbyte` 缺位是 **NaN** 而 `NaN <= 12` 为**假** ⇒ Java 哨兵必须取 **`0x100`**（取 `0` 或 `-1` 会让内容为 `"1"` 的 CSV 被当 DBF 拒收）；`guess_sep` 按（计数，权重）**升序**排后 **`pop()` 取最后一个**，遍历序是 JS 整数键升序 **9, 44, 59, 124**、权重 `,`3 > `\t`2 > `;`1 > `\|`0，一个都没数到 ⇒ **恒选逗号**。⚠ 台账 **#226**（已登记的行为分叉）：`.csv` 里装 **HTML 表格**或 **SocialCalc 存档**时 Node 走 SheetJS 旁路解析器成功返回、Java **明确拒绝**（`branch()` = `html` / `eth`）；真 xlsx 改名 `.csv`（`PK\x03\x04`）同理落 `zip` 分支 —— ⚠ 台账 **#231 证伪了「V2b 把 `zip` / `cfb` 转交 POI」这条原计划**：实测 `readCsv` 拿 zip 字节时 **Node 自己也抛**（`Bad compressed size: 0 != 54667068` / `Unsupported ZIP file`），而 `sample-legacy.xls` 那例 Node **成功**却走的**不是** CFB 支——`bstrify` 的实现是 `!data.match(/[^\x00-\x7F]/) ? data : utf8write(data)`，`D0` 解出的 U+FFFD 是非 ASCII ⇒ 重新 UTF-8 编码 ⇒ 首字节变 `EF BF BD` ⇒ 落 `read_prn`（DSV），两侧产物**逐字相同**。转交 POI 会让 Java 在 Node 抛错的地方成功，那才是**新**分叉 ⇒ **两支保持拒绝**。⚠ 台账 **#227**：Buffer 通道**不能**用 `new String(bytes, UTF_8)`——Node 的 `Buffer#toString('utf8')` 是 **WHATWG** 口径，代理区三字节 `ED A0 80` Node 给 **3** 个 U+FFFD、JDK 只给 **1** 个 ⇒ 另立 `core/text/JsUtf8`。⚠ 与 `core/text/CsvParser`（org-graph 的**严格**逗号解析）**语义相反**，绝不可互相替换。<br>——**批次 V2b（xlsx 通道，`readWorkbook`）**——**B 段 40 例 golden 0 diff**（server 专用那份，见 `03-parity-testing.md` §3.29）。⚠ 要害是 **`raw` 这个词在两条通道指的是不同参数**（台账 **#229**，订正了本方案 §4.1 与 `docs/05` §5 D2 的旧说法）：`readCsv` 的 `raw:true` 是给 **`XLSX.read`** 的、它给 `sheet_to_json` 传 `raw:false`；`readWorkbook` **两处都不传** ⇒ `sheet_to_json` 走默认 **true** ⇒ 保留原类型。所以「xlsx 走 SSF、csv 不走」是**反的**：**两边都不走 SSF**（`date1904` / 显式 `z` / 内建格式号全不可观察）。另三条：①`!ref` **决定输出形状**，而 `<dimension ref="A1"/>` 这种**单格 ref 不被 SheetJS 采纳**（`dimregex = /"(\w*:\w*)"/` 要求有冒号，且只在 50 字符窗口里找）⇒ `!ref` 保持 `undefined` ⇒ `sheet_to_json` 返 `[]`（台账 **#232**，2D-2 的出口把它掩盖了半年）；②表头是 `String(rawV).trim()` 而**数据行不 trim**，`#NULL!`（错误码 0）在表头得字面量 `"null"`、在数据行得 JSON `null`，其余 7 个错误码得 `""`；③数值字面量必须是 JS 写法（`1e21` → `1e+21`、`-0` → `0`、`NaN` → `null`）⇒ 新增 `Json.jsNumber` + `JsNumberNode`。⚠ **B3 组 8 条已登记分叉**（台账 **#230**）：`readWorkbook` 拿非表格字节时 SheetJS 回落到 DSV / HTML / XLML / UTF-16 并**成功返回**（还带类型猜测），Java 一律抛 `VectorQaTextFormatException`；可接受是因为 `routes/vector-qa.js:119` 的 `XLSX_MAGIC` 守卫**在 `readWorkbook` 之前**就把非 zip 字节挡掉了（机械抽取串 `routeMagicGuardSource` 钉的就是这个前提）。⚠ `PoiWorkbookReader`（原始值 `cell.v`）与 `PoiXlsxTextExtractor`（渲染值 `cell.w`）**取值口径相反、绝不可互换** |
| `tools/vector-qa/checks.js`（**数值核** + **前置纯函数** + **文本体检** + **易混淆 ID 对** + **库内质检主体** + **CSV 导出面**六段：`buildDataset` / `cosineToRows` / `cosineOfRows` / `normalizeVector` / `quantile` / `describeSorted` / `describeValues` / `makeFineHistogram` / `histogramIndex` / `round4` + 五个常量；`equivalenceIndex` / `groupOf` / `parseEquivalenceText` / `suggestEquivalenceByName` / `normalizeRunParams`（含内嵌的 `intIn` / `numIn` / `pick`）/ `splittableColumns` / `nearestCombos` / `rankIds` / `compareFor` / `judge` / `topList` + `AGGREGATES` / `STATUS_LABELS`；`textChecks`（`:900–:976`）+ `PLACEHOLDER_RE`（`:27`）；`buildPairs`（`:669–:806`）/ `summarizeJudged`（`:809`）/ `byIdAccuracy`（`:831`）/ `idTierOf`（`:853`）/ `idTierLabel`（`:860`）/ `idHealth`（`:868`）/ `wrongByRank`（`:890`） + `:29–:47` 的九组常量；`runChecks`（`:371–:658`）+ `openMatrixWriter`（`:347–:361`）+ `csvCell`（`:341–:344`）+ `SEVERITIES` / `SEVERITY_LABELS`（`:47–:48`）；`pct`（`:975`）/ `directionText`（`:977`）/ `conflictText`（`:985`）/ `evidenceText`（`:991`）/ `BY_ID_COLUMNS`（`:997`）/ `DETAIL_COLUMNS`（`:999–:1020`）/ `toCsv`（`:1022`）） | **1061（✅ V3b-5 之后整文件清零：账面余额的据实修正见 `05-vector-qa-migration-plan.md` §8.1）** | **`core/vectorqa/VectorQaMaths.java`（399 行，⚠ V3b-3 把排序核提成公共 `sortValues(double[])`）**<br>**`core/vectorqa/VectorQaDataset.java`（188 行）**<br>**`core/vectorqa/VectorQaEquivalence.java`（370 行）**<br>**`core/vectorqa/VectorQaRunParams.java`（327 行）**<br>**`core/vectorqa/VectorQaChecks.java`（363 行，⚠ 只有排序判定那半边）**<br>——**批次 V3b-2 再加（文本体检）**——<br>**`core/vectorqa/VectorQaTextChecks.java`（420 行）**<br>**`core/json/JsObjectKeys.java`（118 行，⚠ 共享工具类，不属 vector-qa）**<br>——**批次 V3b-3 再加（易混淆 ID 对与判定汇总）**——<br>**`core/vectorqa/VectorQaPairs.java`（1399 行）**<br>——**批次 V3b-4 再加（库内质检主体）**——<br>**`core/vectorqa/VectorQaChecks.java`（363 → 1390 行，补齐 `runChecks`）**<br>**`core/vectorqa/VectorQaMatrixWriter.java`（157 行，`openMatrixWriter`）**<br>**`core/vectorqa/VectorQaCsvExport.java`（45 行，⚠ 本批只装 `csvCell`）**<br>——**批次 V3b-5 再加（CSV 导出面）**——<br>**`core/vectorqa/VectorQaCsvExport.java`（45 → **668 行**：`toCsv` / `DETAIL_COLUMNS`（**11 张表 / 101 列**）/ `BY_ID_COLUMNS`（**10 列**）/ `pct` / `directionText` / `conflictText` / `evidenceText` + `Column` record + 私有 `lift`）** | ✅ | 批次 **V3a**：向量质检的**数值核**全量移植（**F 段 55 例 golden 0 diff**，见 `03-parity-testing.md` §3.30）。`VectorQaMaths` 含 `Stats`（八键，`toJson()` 是 **API 形状**：JSON 数字、NaN/Inf→`null`、`-0.0`→`0`）与 `FineHistogram` 两个值类型，以及 `EXACT_PAIR_LIMIT=30_000_000` / `HIST_BIN=0.02` / `HIST_BINS`（**从 `HIST_BIN` 算出来**，⚠ 不许写死成 `100`，见 **#235**）/ `FINE_BINS=20001` / `FINE_SCALE=10000` 五个常量。`VectorQaDataset.build` 复刻 `buildDataset`：float32 读入 → **float64** 归一化 → `items` / `records` / `names`，三条报错文案逐字照抄（`向量数据长度不一致：<len> ≠ <M> × <dim>` / `向量范数为 0：<text>` / `文本缺少向量：<text>`）。六条要命的口径：①**范数累加先 float→double 再乘**（`double v = row[k]`，不是 float 累加、也不换累加序）；②`!(n > 0)` 的**三值语义**（NaN 同样落这条）；③余弦**每次内积之后**就夹取到 `[-1, 1]`，不是最后统一夹；④`quantile` 是 numpy 默认的**线性插值**口径（`pos=(n-1)*q` / `lo=floor` / `hi=ceil`），空数组返 `null`；⑤`round4` 是 `round(v*10000)/10000`，⚠ 台账 **#234**：「先除后舍」与「先乘后舍」在 `\|v\| ≥ 1e11` 上**分叉**（200 万个随机位模式里 29 万个反例），生产只喂 `[-1,1]` 但表里已补一行钉住；⑥`histogramIndex` 返回 **`double` 不是 `int`**，上下界夹取都在 double 上做。⚠ 台账 **#235**：`HIST_BINS` 写死 `100` 与 `(int) round(2/0.02)` **可证明恒等**（`2/0.02` 的精确商 `99.999999999999997918` 在 ulp `1.42e-14` 下舍入到恰好 `100.0`），是 vector-qa 系列的**第二条 ⓒ**。⚠ 台账 **#236**（新立**生成器纪律 12**）：JS 的**整数样对象键**会被提前并按数值升序排、Jackson 的 `ObjectNode` 保插入序 ⇒ `quantile` / `histogramIndex` / `round4` 三张结果表**必须记成 `[输入, 输出]` 数组**。<br>**批次 V3b-1** 又落地了「**不碰数据集**的前置纯函数」≈180 行（**G0 段 159 例 golden 0 diff**，见 `03-parity-testing.md` §3.31）：`VectorQaEquivalence`（等价 ID 四件套，含 `Parsed` / `Group` / `Suggestion` 三个值类型与 `UNKNOWN_IDS_SHOWN=20` / `UNKNOWN_IDS_MORE` / `WARNING_SINGLE_ID` 三条文案；`suggestEquivalenceByName` 有 **`JsonNode` 与 `List<IdRecord>` 两个重载**）、`VectorQaRunParams`（`RunParams` 15 字段按 Node 对象字面量序、`Result`、`PARAM_KEYS`、五条 `ERROR_*` 文案，以及三个 `private static` 的 `intIn` / `numIn` / `pick`——⚠ `intIn` 与 `numIn` 对 `null` / `''` / boolean 的处理**相反**，`minQueries` 的默认值**就是 `null`**）、`VectorQaChecks`（`AGGREGATES` / `STATUS_LABELS` + 四个 `STATUS_*` / `nearestCombos` + `Combo` / `rankIds` + `Scored` + `Ranked` / `judge` + `Verdict` / `topList` + `TopEntry`；⚠ Node 侧**模块私有**的 `compareFor` 只能是 `private`，由 `rankIds` 与 `judge` 间接对拍）。四组要命的口径：① `equivalenceIndex` 的传递闭包**共享同一个 `Set` 对象**、成员序 ≠ 键序；② `parseEquivalenceText` 的 `knownIds` 是**三态**（`undefined` / `null` 跳过、**空集合照样检查**），未知 ID 告警是**一条汇总追加在最后**（前 20 个 + `' …'`），分隔符集是 `；;，,、` **加 JS 的 `\s`**（复用 `JsonValues.isJsWhitespace`，⚠ 与 `Character.isWhitespace` 在 `U+00A0` / `U+FEFF` / `U+001C` 上不同）；③ `pick` 的过滤方向是**配置 → 入参** ⇒ 产物顺序恒为字段序（红线 #18）；④ `rankIds` 的 `max` / `maxJ` **冻在条目创建那一刻**、ID 平票兜底是 **UTF-16 码元序**且**压过** Map 插入序，`compareFor('vote')` 的 `\|\|` 对 **0 / -0 / NaN 都短路**，`judge` 的 `-0 === 0` 判「无法区分」而 **NaN 落「误判」**，`topList` 的 `slice(0,-1)` 是「**去掉末尾一条**」。<br>**批次 V3b-2** 又落地了**文本体检**（`checks.js:900–:976` 的 `textChecks` + `:27` 的 `PLACEHOLDER_RE`，合计 **≈78 行 Node** → **538 行 Java**，**≈6.9×**；**I 段 57 例 golden 0 diff**，见 `03-parity-testing.md` §3.32）：`VectorQaTextChecks` 含 `Result` / `Summary` / `MissingRow` / `MissingCount` / `ThinRow` / `ThinSummary` / `PlaceholderRow` / `PlaceholderSummary` **八个 record** + `shortLabel` + `REASON_*` / `LABEL_*` **七个文案常量**（⚠ `short` 是 **Java 保留字** ⇒ record 组件写 `shortRows`、`toJson()` 的键仍是 `short`），另加一个**共享工具类** `core/json/JsObjectKeys`（JS 的 `OrdinaryOwnPropertyKeys` 枚举序：整数样键提前并按**数值**升序、其余保插入序、去重；`MAX_ARRAY_INDEX = 2^32-2`，规范**刻意排除** `2^32-1`）。五条要命的口径：① `fieldMissing` 的行序是**字段优先**（外层 `config.fields`），缺失判据是**真值**而不是「键存在」（`0` 算缺失、**负数算有**），`otherTexts` 数的是 `rec.texts.length`（**全部**条数，名字里的 "other" 是误导）；② `kindOf` 是**后写胜**且**只经占位词行可观测**（`short` / `same_as_name` 行用的是 `t.kind`），占位词行**无条件**产出（**不过** `thinSet` 过滤）、**先于**文本扫；③ 长度是 **UTF-16 码元数**（代理对算 **2**）、判据**严格 `<`**，`reasonLabel` 的 `少于 N 字` 是**模板串**（`N = params.minTextLength`）；④ 命中列取 `t.fields` 里的**第一个**（`break`），按 **`t.fields` 序**而不是 config 序；⑤ `summary.fieldMissing` 与 `summary.textCountByKind` 的键来自**用户数据**（列名 / 类型名）⇒ 必须走 `JsObjectKeys`，而**同一个产物**里 `summary.thin.fields` 是**数组**、保 `pick` 之后的 config 序 ⇒ **两种顺序并存不能互推**（台账 **#236** 的生成器纪律 12 因此从「结果表记成数组」延伸到「Java 侧也要能算出同一个键序」）。⚠ 台账 **#245**（新立**生成器纪律 13**）：生成器的 `rec()` 一度把 `placeholders` 当 `[column, value]` 二元数组传 ⇒ Node 读 `p.column` 得 `undefined` ⇒ **`JSON.stringify` 静默丢掉整个键**，golden「合法却错」，把「Java 多写两个键」钉成了缺陷；现在 `rec()` 展开成 `{column, value}`，并由**递归**的 `assertNoUndefined(value, path)` 在每份编码产物上把关（⚠ 显式 `null` 仍要照原样通过——`thinNullPlaceholdersTreatedAsEmpty` 钉的正是 Node 的 `\|\| []` 兜底）。⚠ `records == null` 必须**抛 NPE**（对齐 Node 的 `TypeError`），**不能**兜成空表<br>**批次 V3b-3** 又落地了**易混淆 ID 对与判定汇总**（`checks.js` 的 `buildPairs`（`:669–:806`）/ `summarizeJudged`（`:809`）/ `byIdAccuracy`（`:831`）/ `idTierOf`（`:853`）/ `idTierLabel`（`:860`）/ `idHealth`（`:868`）/ `wrongByRank`（`:890`）七个函数 + `:29–:47` 的九组常量，合计 **≈237 行 Node** → **1399 行 Java**，**≈5.9×**；**H 段 95 例 golden 0 diff**，见 `03-parity-testing.md` §3.33）：`VectorQaPairs` 含 `LooRow` / `SharedText` / `Evidence` / `Conflict` / `PairSide` / `PairRow` / `PairsSummary` / `Pairs` / `JudgedSummary` / `WrongByRank` / `IdAccuracy` / `ConfusedWith` / `IdHealthRow` / `IdTiers` / `IdHealth` / `Diagnosis` **十六个 record**（另加 `PairState` / `IdenticalEntry` / `RawEvidence` / `SideStats` / `Sortable` / `ConflictTally` **六个私有件**与 `EVIDENCE_ORDER` / `ROW_ORDER` / `BY_ID_ORDER` / `HEALTH_ORDER` **四个比较器**）+ `TIERS` / `TIER_LABELS` / `DIAGNOSES` / `EVIDENCE_TYPES` / `EVIDENCE_LABELS` / `MAX_EVIDENCE` / `SHARED_TEXT_MIN_IDS` / `ID_TIERS` / `MAX_CONFUSED_WITH` **九个 `public static final` 常量面** + `Judged` / `Identified` **两个鸭子类型接口**（Node 侧靠 JS 的结构类型，Java 侧必须显式声明；⚠ `idTierOf` / `idTierLabel` 在 Node 侧**没有** `module.exports` ⇒ 生成器走 `__private` 补丁拿源码串，Java 侧只能取 `public`）。九条要命的口径：① `tier` 的三级是 `must` / `suggest` / `optional`，判定式**逐字照抄**——`identical.length \|\| indistinguishable \|\| mutual \|\| 任一侧 (problems && rate >= wrongRate)` ⇒ `must`，否则 `wrong` ⇒ `suggest`，否则 `optional`；⚠ 与它**同名不同物**的是 `wrongByRank` 的三个桶 `second`（`rank === 2`）/ `withinTopK`（`rank >= 3 && rank <= topK`）/ `beyondTopK`（`rank > Math.max(2, topK)`）——三档**互斥**，且 `beyondTopK` 的下界**故意**与 `withinTopK` 的上界不一致（`topK` 为 1 时两档都空）；② 证据的四类 `type` 是 `identical` / `indistinguishable` / `wrong` / `lowMargin`（= `EVIDENCE_TYPES`，**展示顺序**），排序键是「类型序 → margin（`null` 折成 `-Infinity` ⇒ **排在最前**）→ text 码元序」；⚠ `identical` 那条是**合成**的：`column: null`、`from: 'A'`、`ownText` / `ownScore` 是 `null`、`otherText` 就是同一句、`otherScore` **硬编码 1**、`margin: null`；而 `typeLabel` 由**最后一步** `.map` 追加 ⇒ 排在 12 键的**最后**；③ `conflict` 的分块 key 是 `[ka.join('/'), kb.join('/')]` 的 JSON 串，产物里的 `a` / `b` 是**同两个**串 ⇒ `kinds` **必须 ≥2 元素**才分得开 `join("/")` 与 `[0]`（台账 **#251** 的 P40）；⚠ `[ka, kb]` 的取向按 `from === 'A'` **翻面**，而 `from` 是 A/B 归一**之后**才定的；④ `_sort` 是**五级排序键**（`[2]` 与 `[4]` 两级各自需要前面全打平才可观测，#251 的 P45 / P46），而且 Node 排完序就 `delete r._sort` 并**回填** `aPairs` / `bPairs`（它们在字面量里写死成 `0`、位置在 `aName` / `bName` 之后）⇒ 键序与「`_sort` 不外泄」两件事都是产物；⑤ `summary` 里**只有 `lowMarginMax` 过 `round4`**，`wrongRatePct` / `lowMarginPct` **原样回显**入参（红线 #6）；⑥ 两条归一化缺省是 `pairWrongRatePct` **50**（区间 `[1, 100]`）/ `pairLowMarginPct` **5**（⚠ 区间是 `[0, 50]` 而非 `[0, 100]`，红线 #18），而 `pairLowMarginPct > 0` 才算 `lowMarginMax`、否则整个是 `null`；⑦ **两处相反的判空**：`buildPairs` 写 `!r.bestOtherId`（**真值**判断 ⇒ `null` 与**空串**都跳过），`idHealth` 写 `r.bestOtherId === null`（**严格** null 判断 ⇒ 空串照统计）；⑧ `sharedTexts` 里的文本让留一法行**整条跳过**（连 `dir` 计数都不加），而 `evaluatedOf` 是在跳过**之前**建的 ⇒ 被跳过那行**照样计入** `evaluated`，`rate` 的分母比证据条数大；另 `r.text === r.bestOtherText` 那一句的位置在**计数之后** ⇒ 计数照加、只是不产证据；⑨ `idHealth` 的 `confusedWith` 排序是「`count` 降序 → `id` 码元升序」，去掉 `id` 那道平票兜底就退回 `Map` 插入序 ⇒ 语料必须让插入序**不是** ID 升序才照得到（#251 的 H05）。⚠ 台账 **#249**（隐式前置条件）：`bestOtherId` 非空时 `bestOtherKinds` **必须**非 null，否则 Node 在 `checks.js:765` 的 `ka.join("/")` 抛 `TypeError` ⇒ Java 必须**同样抛 NPE**、不许兜；H 段用 **2 条 `throws` 用例**看守，生成器的 `loo()` 让 `bestOtherKinds` 缺省**跟着** `bestOtherId` 走（否则首跑 19/40 全抛）。⚠ 台账 **#250**（本批抓出的**真实移植缺陷**，Java 侧先红、golden 是对的）：`ConflictTally` 构造器一度把 `count` 初始化成 **1**，而循环里又无条件 `tally.count++` ⇒ 冲突列每种组合**整体多 1**；Node 是 `{count: 0}` 后 `c.count++`（新建与命中**同一条**自增）。**这是保序缺陷**——只在「同一种 kind 组合出现 ≥2 次」时才显形，且逐字全比才抓得住。⚠ 台账 **#251**（九处夹具缺口）：P08 `sharedRows` 的 text 平票 / P20 `mutual` 被 `rateHit` 掩盖 / P26 `heavier` 前两级符号总一致 / P32 证据 `null` margin 需「一条 null 一条有值」/ P40 `kinds` ≥2 元素 / P45 `_sort[2]` 需前两位打平 / P46 `_sort[4]` 需前四位打平 / P51 `lowMarginMax` 需 >4 位小数 / H05 `confused` 插入序需**不是** ID 升序 ⇒ 补 9 例语料后 9 条变异体全部转红。⚠ 本段**不需要** `JsObjectKeys`（`docs/05` §4.2 曾预期复用）：H 段「键来自用户数据」的容器在 Node 侧**全是 `Map`**（恒插入序），唯一的普通对象 `idHealth().tiers` 键来自**常量** `ID_TIERS` ⇒ Java 侧全用 `LinkedHashMap` 就够。⚠ `pairOf` 的 key 用 `List.of(x, y)` 而**不是** `JSON.stringify([x, y])`（对两个字符串是单射，少一层编码）<br>**批次 V3b-4** 又落地了**库内质检主体** ≈300 行（**G 段 32 例 golden 0 diff**，见 `03-parity-testing.md` §3.34）：`runChecks`（`:371–:658`，**288 行**）开了**三个重载**——两参（`Opts.EMPTY`）/ 四参 / **五参带 `exactPairLimit`**（⚠ 第五参是**只为对拍开的缝**，生产路径恒传 `VectorQaMaths.EXACT_PAIR_LIMIT` = 30M；**红线第 8 条的近似分支本体到此关闭**，生成器把 `checks.js` 复制一份、只把那一行阈值换成 **3** 后 require 副本）、**21 个 record**（`Opts` / `ProgressListener` / `NearestRow` 13 键 / `OutlierRow` 14 键 / `DuplicateRow` / `CoverageRow` / `Coverage` / `LooByIdRow` / `LooColumn` 17 键 / `Scale` / `Histogram` / `Distribution` / `NearestSummary` / `DuplicatesSummary` / `PairsBlock` / `OutliersSummary` / `Summary` 八键 / `Details` 十一张表 / `Result` + 私有 `QueryColumn` / `ComboState` / `OutlierDraft`）、四个常量面（`SEVERITIES` / `SEVERITY_LABELS` / `METHOD_EXACT` / `METHOD_HISTOGRAM`）与五个 JS 语义件（`jsCompare` / `isTruthy` / `orEmpty` / `countTrue` / `nullableNumber`）；`openMatrixWriter` 落在新类 `VectorQaMatrixWriter`（**157 行**：`row` / `close` / `abort`、写 `.tmp` 再 `ATOMIC_MOVE` 改名、`JsNumbers.toFixed(x, 6)`）；`csvCell` 落在新类 `VectorQaCsvExport`（**45 行**）。七条要命的口径：① `s > intraMedian` 在 median 为 **null** 时比的是 `s > 0`（JS 把 null 折成 0）而**不是**跳过统计；② `kindOf.get(column) \|\| column`——列为空串 kind 也退回列名（⚠ 归一后**不可达**，是防御性代码）；③ `rate`（`evaluated ? misses/evaluated : null`）与 `belowMin`（`minQueries ? counts.below_min : null`，**0 也算假**）都是 JS 真值判据；④ 离群分级用 `round4` **之后**的 gap、两级三元链都是 `>=`，而排序比较器必须用 `jsCompare`（NaN→0）**不能** `Double.compare`；⑤ `looWrong` 是**三态**（key = `id + '\u0000' + text`）、`inLooWrong` 只数**严格 true**；⑥ `summary.pairs` = `{ids, ...pairs.summary}` ⇒ **`ids` 在最前**，`outliers[]` 的三个派生键恒在**最后**（Node 是事后赋值 ⇒ Java 用 `OutlierDraft` 中间态）；⑦ 矩阵文件契约：BOM **一次** / 行尾恒 CRLF / 前两行表头**各两个**前导逗号（⚠ 台账 **#252**：一度写了**三个**）/ `toFixed(6)`（`-0`→`0.000000`、`-1e-9`→`-0.000000`、`0.1234565`→`0.123456`，必须 `JsNumbers.toFixed`）/ `.tmp`→改名原子落盘 / `abort` 删 tmp。⚠ 反向验证 **74 处 → 70 RED + 4 条 ⓒ**（第一轮 61 RED + 13 GREEN：**8 处夹具缺口**补 **5 例**语料后全部转红、**1 处编码盲区**（`rate` 的零除保护——`JSON.stringify(NaN)` 与 `Json.jsNumber(NaN)` 都折成 `null` ⇒ 改由 Java-only 断言钉）、**4 条可证明等价**）<br>**批次 V3b-5** 又落地了 **CSV 导出面**（`:975–:1026`，**只有 52 行 Node**；**K 段 30 例 golden 0 diff**，见 `03-parity-testing.md` §3.35）：`VectorQaCsvExport` 45 → **668 行**（**新写 623**，**≈12.0×**——本工程**分母有意义**的批次里最高，因为这一面**全是契约、没有一行是算法**）。⚠ 类名**不能**叫 `VectorQaCsv`（V2a 已用于**读入**方向）。七条要命的口径：① `DETAIL_COLUMNS` 是 **11 张表 / 101 列**（⚠ **不是「十张」**——那个数字的真实来源是 `BY_ID_COLUMNS` 的 **10 列**被混成了表数，台账 **#254**），键序 = 对象字面量序 = 前端导出下拉框的序，逐表列数 `nearest` 13 / `duplicates` 5 / `loo` 16 / `looById` 13 / `pairs` 15 / `sharedTexts` 5 / `outliers` 13 / `coverage` 8 / `fieldMissing` 4 / `thinTexts` 5 / `placeholderTexts` 4；② `Column` 用 `get` / `plain` **恰有一个非空**承接 JS 三元组的 `c.length > 2`，`get` 非空时行里的同名字段**整个被忽略**；③ `looById` 是 `['column', ...BY_ID_COLUMNS, …]` 的**展开** ⇒ 13 = 1 + 10 + 2，Java 侧用私有 `lift` 把**共享**的 `BY_ID_COLUMNS` 抬到 `LooByIdRow` 上（`evaluate.js:167` 的 `oosById` 也 `concat` 它 ⇒ **V4 直接复用**，不许抄第二份）；④ `pct` 把 `null` / `undefined` 折成**空串**而不是 `null`、非空值**原样**返回（数字仍是数字）；⑤ `conflictText` **长度 1 走另一条分支**（`a ↔ b`，**不带**`（N 组）`）、长度 0 是**空串**（**不是** `无`，与 `directionText` 的空分支相反）、只有 ≥2 才用中文分号连接；⑥ `evidenceText` 有**两种格式**——`identical` 用中文冒号 + `kinds.join("/")`、**不出现任何得分**，其余三种共用 `[typeLabel·column] …（ownScore vs otherScore）`，其中 `column` 走**真值**判断（`null` 与**空串**都不加点号）、两个得分是**模板插值** ⇒ `null` 写成字面量 `null` 而**不是**空串（与 `pct` **相反**）；⑦ `toCsv` 的 **BOM 只在开头一次、行尾恒 CRLF（最后一行也有）** ⇒ CRLF 数 == `rows + 1`，表头取 `label` 而**不是** `key`、且照样过 `csvCell`。⚠ 本段**不需要** `JsObjectKeys`（11 张表的键全来自**常量表**，`LinkedHashMap` 保键序就够）；⚠ 反向验证 **89 处**（结论见 `03-parity-testing.md` §3.35）；⚠ **`checks.js` 到此整文件清零** ⇒ 下一批 **V4** 已转 `evaluate.js`（✅ **已交付**，见下一行） |
| `tools/vector-qa/evaluate.js`（**库外评测**：`parseTestset`（`:21–:54`）/ `runEvaluate`（`:62–:130`）/ `rejectionSweep`（`:133–:161`）/ `DETAIL_COLUMNS`（`:163–:170`，**3 张表 / 35 列**：oos 15 / oosById 11 / oosReject 9）+ `COLS` / `ID_SEP` 两个模块私有常量） | **172（✅ V4 之后整文件清零）** | **`core/vectorqa/VectorQaEvaluate.java`（1013 行，对应 161 行代码 ⇒ **≈6.3×**）** | ✅ | 批次 **V4**：库外评测全量移植（**J 段 53 例 golden 0 diff** + **12 个 Java-only 断言**，见 `03-parity-testing.md` §3.36）。一个主类装下三个函数、**十个 record**（`TestRow` / `Testset` / `TestsetStats` / `EvalRow` / `RejectRow` / `Rejection` / `EvalSummary` / `EvalDetails` / `EvalResult` / `Opts`）与 **`Rejectable` 一个接口**（`rejectionSweep` 只读 `top1Score` 与 `status` 两个键 ⇒ 调用方可以喂自己的行类型，`EvalRow` 与测试夹具的 `SweepRow` 都实现它）。**六条要命的口径**：① `oosById` = `C.BY_ID_COLUMNS.concat([['topkHits', '前k名命中']])` ⇒ Java 侧 `oosByIdColumns()` 直接 `addAll(VectorQaCsvExport.BY_ID_COLUMNS)`，**前 10 列是同一批 `Column` 实例**（`isSameAs` 钉住，连 `widen` 抬进 `DETAIL_COLUMNS` 的副本一起钉）且**不需要** `lift`（行类型同为 `IdAccuracy`，这正是它与 `checks.DETAIL_COLUMNS.looById` 的区别）；② `top1Score` 是**第一名 ID 的最高余弦**（`.max`）而**不是**聚合分 ⇒ 缺省与 `topkMean` 下两者全等、**`vote` 下分道扬镳**；③ `f1` 的 `precision` 走**真值**判断（`precision ? round4(2pr/(p+r\|\|1)) : 0` ⇒ `p = 0` 与 `p = null` **都**给 0）；④ `expectedIds` 的 `split(ID_SEP)` 要 **`-1`** 语义；⑤ `Testset` 有**两种形状**（缺 `query` 列时早退成 `ok` / `errors` / `warnings` / `rows` **四个键**，`sheet` 与 `stats` 是 `undefined` ⇒ Java 侧 `null`；正常支**六个键**）；⑥ `bestF1` 用 `reduce((a, b) => b.f1 > a.f1 ? b : a)` ⇒ **并列取第一个**（严格大于）。⚠ `toCsv` **不在本类**（Node 侧走 `C.toCsv`）⇒ `detailCsv` 委托 `VectorQaCsvExport.toCsv`，为此把 `joinTopk` 由 `private` 放宽成**包内可见**（**刻意**的可见性放宽，测试类两侧都钉）；⚠ 反向验证 **115 处**（结论见 `03-parity-testing.md` §3.36）；⚠ **红线不新增也不关闭**（20 条里只剩 17 / 19 / 20 与第 12 条的三值逻辑那一半，都属 V6/V7） |
| `tools/vector-qa/embed.js`（**分段向量化**：`SEGMENT_SIZE = 100` / `class VectorQaError extends Error` / `segmentHash`（**模块私有**）/ `segFile`（**模块私有**）/ `embedAll` / `embedQueries`） | **134（✅ V5 之后整文件清零**：103 行代码 + 21 注释 + 10 空行） | **`core/vectorqa/VectorQaEmbed.java`（517 行）**<br>**`core/vectorqa/VectorQaException.java`（135 行）**<br>**`core/vectorqa/VectorQaEmbeddingPort.java`（62 行）**<br>**`core/vectorqa/VectorQaEmbeddingAdapter.java`（52 行）**<br>（合计 **766 行**，按整文件算 **≈5.7×**、按 103 行代码算 **≈7.4×**） | ✅ | 批次 **V5**：分段向量化全量移植（**E 段 79 例 golden 0 diff** + **2 条 Java-only 断言**，见 `03-parity-testing.md` §3.37）。⚠ **四个类里三个原计划里没有**：`VectorQaException` 原先被算在 `VectorQaEmbed` 里，实测它的 `code`（**五个**：`EMBEDDING_DISABLED` / `EMBEDDING_CANCELLED` / `EMBEDDING_FAILED` / `EMBEDDING_DIM_MISMATCH` / `EMBEDDING_INCONSISTENT`）/ `statusCode` / `jsString()` 三件套是 **V6 的 worker 终态**与 **V7 的错误外壳**都要复用的东西；`VectorQaEmbeddingPort` / `VectorQaEmbeddingAdapter` 则是**语料逼出来的**——E 段那 **34 例**错误 / 取消 / 抽检路径要逐字复现「第 N 次调用抛错 / 第 M 次调用后取消 / `stats` 的键序」，**只有假实现能做到**（生产实现会真打模型）⇒ 必须先把 `EmbeddingService` 抽成**三方法**只读接口（`embeddingStatus` / `embedTexts` / `verifyEmbeddingConsistency`，与 `embed.js` 那三个调用**一一对应**；⚠ 取消是 `VectorQaEmbed.Request` 上的 `BooleanSupplier shouldCancel` 入参、`enabled` 从 `embeddingStatus()` 读，**都不是端口方法**）。**四条要命的口径**：① `segmentHash` = `sha256(model + '\u0000' + texts.join('\u0001'))` ⇒ **空 `texts` 给的是 `sha256(model + NUL)` 而不是 `sha256(model)`**，且 `["a\u0001b"]` 与 `["a","b"]` **撞出同一个 hash**（断点复用只比 `hash` 与 `model` 两项 ⇒ 这对撞车挡不住，`model` 那侧的 NUL 撞车被 `saved.model === model` 挡住）；② **两个空值口径拍不进语料**（Node 侧真传 `null` 产物会带 `undefined` ⇒ 撞生成器纪律 13）⇒ 由 2 条 Java-only 钉住：`model` 为 null 时 JS 的字符串拼接折成字面量 `"null"`（**不是** `"undefined"`）、`texts` 里的 null 按 `Array.prototype.join` 折成**空串**；③ `segFile` 的 `padStart(4, '0')` **只补不截**（`k = 123456` 给 `seg-123456.json`、`k = -1` 给 `seg-00-1.json`）⇒ **不能用 `String.format("%04d", k)`**（负数会给 `-001`）；④ 回填下标用 **`segmentSize`** 而不是段长（`rows[k * segmentSize + i]`；末段通常更短，误用段长会留下空洞），且 `rows` 是 **JS 数组**——预填 `null` 到 `texts.length` 但**可以被撑长**（服务返回的向量比段长多时 `rows` 会长过 `texts`）。⚠ **断点续跑的判据是五项连乘**（`saved` 存在 + `hash` 相同 + `model` 相同 + `vectors` 是数组 + 长度相同）⇒ E3 用 **18 例**钉「1 命中 + **13** 种单独不命中」。⚠ 反向验证逼出**四处收口**：`jsString()` 的**空 message 不带冒号**（`Error.prototype.toString()` 口径）、**删 `PARTIAL_DIR_NAME` 死常量**（与 `VectorQaStore.partialDir` 重复、全仓零引用）、`segmentHash` 的空值口径改成与 JS 逐字一致、**删 `numberOf`**（`configuredDim` 直接用 `JsonValues.jsNumber(status.get("dim"))`，缺键给 **NaN** 与 JS 模板插值同形，兜 `0` 反而分叉）；⚠ 反向验证 **118 处**（结论见 `03-parity-testing.md` §3.37）；⚠ **零新 Bean、零新 SPI 注册**——`VectorQaEmbeddingAdapter` **尚未装配**，注册成 Bean 是 **V7b** 的事 ⇒ `@Bean` 仍 **19** / Bean 覆盖点仍 **17**；⚠ **红线不新增也不关闭**（§6 那 20 条里**没有一条**讲 `embed.js`） |
| `tools/vector-qa/worker.js`（**计算子进程入口**：`send` 的通道守卫（`:22–:24`）/ `main(dir, runId)`（`:26–:77`）/ 三处错误文案（`:29` 运行记录不存在、`:33` 任务数据不完整、`:52` 测试集不存在或尚未向量化）/ `running` 快照（`:37–:40`）/ `excludedIds` 与 `buildDataset`（`:42–:43`）/ 进度节流（`:44–:48`）/ `evaluate` 分支（`:50–:53`）/ **`matrixFile` 的三值逻辑**（`:55–:61`，注释在 `:58`、判据在 `:59`）/ 明细写盘循环与 `detailCounts`（`:63–:69`）/ `done` 终态（`:70–:76`）/ CLI 那一半（`:79–:103`：`require.main` 守卫、`process.argv.slice(2)`、`process.on('disconnect')` 退出码 **2**、用法守卫、`failed` 终态、退出码 **0 / 1**）/ `module.exports = { main }`（`:105`）） | **105（✅ V6 之后整文件清零**：85 行代码 + 13 注释 + 7 空行） | **`core/vectorqa/VectorQaWorker.java`（321 行）**<br>**`core/vectorqa/VectorQaWorkerMain.java`（273 → **274** 行，V8b 改注释）**<br>——**server 侧同批交付（fork 接缝与两个实现）**——<br>**`server/spi/VectorQaWorkerLauncher.java`（95 行）**<br>**`server/adapter/ForkedJvmVectorQaWorker.java`（371 行）**<br>**`server/adapter/InProcessVectorQaWorker.java`（109 行）**<br>（core 侧合计 **594 → 595 行**，按整文件 105 行算 **≈5.7×**、按 85 行代码算 **≈7.0×**；连 server 侧合计 **1169 行**、按整文件算 **≈11.1×**——⚠ 这两个合计是 **V6 交付当时**的值，那三个 server 类后来被 V7 / V8 / V8b 各扩了一点（现值 **148 + 418 + 139 = 705**，见 §1 的 `routes/vector-qa.js` 行），core 侧现值 **321 + 274 = 595** ⇒ 现合计 **1300 行 ≈12.4×**） | ✅ | 批次 **V6**：计算子进程整文件移植（**M 段 52 例 golden 0 diff** + **4 个 Java-only 方法**，见 `03-parity-testing.md` §3.38）⇒ **`tools/vector-qa/` 七个文件到此全部清零**，Phase 4 只剩 `routes/vector-qa.js`（998 行 / 19 个端点）属 **V7a + V7b**。⚠ **拆成两个 core 类是刻意的**：`VectorQaWorker` 装 `main(dir, runId)` 的**全部业务**（可被测试直接在进程内调），`VectorQaWorkerMain` 只装 Node 那半 `if (require.main === module)` 的**进程边界**（`argv` 解析 / 三个退出码 / `failed` 终态兜底 / 父死子亡看门狗）——Node 靠 `require.main === module` 一个判据分开的两半，Java 没有模块作用域 ⇒ 只能靠**两个类**。⚠ **四个「进程级钉子」在 Java 侧落成 `Options` 的四个接缝**：`process.pid` → `pid()`、`process.send` / `process.connected` → `channel()`（`connected:false` ⇒ `channel == null`）、生成器 monkeypatch 的 `store.writeJsonAtomic` → `onRunWrite()`、钉死的 `Date.now()` → `millis()`（⚠ 与 store 的时钟**刻意分开**：`startedAt` / `finishedAt` 走 `store.nowIso()`，恒钉在 `FIXED_NOW`；只有节流那一句读 `Date.now()`）。**五条要命的口径**：① **进度节流是严格 `>`**（`done === total \|\| now - lastSent > 500`）且 `lastSent = now` 写在 **if 里面**（挪到外面会把节流窗口一路推后）；② **终态的键序**——`delete run.pid`（键**消失**）而 `run.error = null`（键**恒在**），`summary` / `detailCounts` **追加**在 `pid` 之后 ⇒ `pid` 被删后它们落在 `error` 之后（终态 **13** 键、中途 **12** 键且 `pid` 在 `error` 之后）；③ **`excludedIds` 取自 `run.intent`**（不是 `run` 本身），且 `intent` 为 null 时给**空集**；④ **库外评测从不生成矩阵**（`evaluate` 那一支压根没有 `matrixFile` 参数）；⑤ **`groups` 的水合**是 `equivalence ? equivalence.groups : []`，`groups` 缺席或不是数组都给空表。⚠ **红线第 12 条到此关闭**（`:59` 那处三值逻辑是它剩下的最后一块，由 M5 那 **3** 例钉住）；⚠ **V6 零新增错误码**——worker 抛的是普通 `Error` 而**不是** `VectorQaError`（没有 `code` / `statusCode`），Java 侧对位成 `IllegalStateException`，三句文案**逐字照抄**；⚠ **CLI 的用法文案连 `node tools/vector-qa/worker.js` 都照抄**——它是给人看的复现命令，改成 `java …` 反而与 golden 分叉；⚠ 反向验证逼出**一处真修**：父死子亡原先**每轮重新问** `ProcessHandle.current().parent()`，而父进程一死本进程立刻被 reparent 到 PID 1 ⇒ 问到的恒是 init（永远活着）、看门狗**永不触发**；改成启动时一次性抓 `ParentRef(pid, startedAt)` 再轮询比对（`startInstant` 兼防 PID 复用）；⚠ **父进程侧的 `addShutdownHook → SIGTERM → 5s → SIGKILL` 刻意不在 `ForkedJvmVectorQaWorker` 里装**（hook 要知道「哪些运行还活着」）——**V8b 的最终落点是 `VectorQaMaintenance`**（`start()` 装 / `stop()` 摘），取消动作走 `VectorQaJobRegistry.cancelAllInFlight()`，`ForkedJvmVectorQaWorker` 里只留一行注释指过去；⚠ `vectorQaWorkerLauncher` 是 **V6 唯一的新 `@Bean`** ⇒ `@Bean` **19 → 20**、Bean 覆盖点 **17 → 18**；⚠ 反向验证 **130 处**（结论见 `03-parity-testing.md` §3.38）；⚠ **真 fork 冒烟四种形态已实测**（fat jar + `PropertiesLauncher` + 清空环境 / exploded classes / SIGTERM / 父死子亡），见 `05-vector-qa-migration-plan.md` §12 的 OQ-1 与 R2） |
| —（JS 隐式行为） | — | `core/json/Json.java` | ✅ | Jackson 门面：mapper、读、写、两空格美化、canonicalize、sha256/sha1、`putNumber` |
| —（JS 隐式行为） | — | `core/json/JsonValues.java` | ✅ | `text()` / `isMeaningful()` / `strictDate()` / `validUrl()` 等 JS 语义等价物。⚠ **宽空白集只剩一张表**（遗留收口，台账 **#217**）：`trimmed` / `text` / `isJsWhitespace` / `jsTrim` 全部走 `JS_TRIM_SPACES`（ECMA-262 的 WhiteSpace + LineTerminator），重复的私有 `trimJsWhitespace` 已删；不再混用 `String.trim()`（会剥 C0 控制符，JS 不剥）与 `Character.isWhitespace`（多算 `U+001C`–`U+001F`，JS 不算 ⇒ `parseInt` / `Number` 会分叉） |
| —（JS 隐式行为） | — | `core/json/JsObjectKeys.java`（118 行） | ✅ | 批次 **V3b-2** 新增：JS 对象**自有属性键**的枚举顺序（ECMAScript `OrdinaryOwnPropertyKeys`）——**数组索引键先出并按数值升序**、其余字符串键按插入序、去重。`isArrayIndex` 的判据是「全数字 + 无前导零（`"0"` 本身除外）+ 数值 ≤ `MAX_ARRAY_INDEX = 2^32-2`」，⚠ `4294967295`（`2^32-1`）规范**刻意排除**；长度上限 10 防 `parseLong` 抛。两个重载：`order(Collection<String>)`（对 `null` 兜底）与 `order(Map<String,V>)`（返回重排后的 `LinkedHashMap`）。**为什么需要它**：`JSON.stringify` 按这个顺序写键，而 Jackson 的 `ObjectNode` 一律保**插入序** ⇒ 键集来自**用户数据**时两侧必然分叉（台账 **#236** 的生成器纪律 12 只解决了「语料侧记成数组」，Java 侧仍要能算出同一个顺序）。⚠ **这是共享工具类，不属于 vector-qa**：首个调用方是 `VectorQaTextChecks` 的 `summary.fieldMissing`（键 = 表格列名）与 `summary.textCountByKind`（键 = `config.fields[].kind`），第一个**非** vector-qa 的调用方应当直接复用而不是另写一份（见 `04-integration-guide.md`） |
| —（JS 隐式行为） | — | `core/json/Timestamps.java` | ✅ | 对齐 `new Date().toISOString()`（恒 3 位毫秒） |
| —（JS 隐式行为） | — | `core/text/JsCollations.java` | ✅ | 对齐 `String#localeCompare`：root 序（图 id）与 zh-CN 拼音序（模板名）。码位序在大小写混排 id 上会分叉，见 `03-parity-testing.md` §4.3 |
| —（JS 隐式行为） | — | `core/error/ErrorCodes.java` | ✅ | 错误码常量表 |
| `tools/logger.js` | 115 | **`core/logging/AppLog.java`（463 行）** + **`core/logging/AppLogger.java`（148 行）** | ✅ | 上游 commit `338b6c6`。`createLogger(module)` / `log.{debug,info,warn,error}` / `log.timer()` / `sanitizeMeta` / `errorFields` / `format` / `LEVELS` / `currentLevel()` 一一对应，另加 `install(Runtime)` / `installLevel(String)` 两个**宿主接管**接缝（Node 侧没有：它直接读 `process.env` 与 `console.*`）。**行格式即契约**：`<ISO> <LEVEL 左对齐 5> [<module>] <message> <meta JSON>`，`parity/dump-*.js` 捕获的就是这一整行、golden 逐字比对 ⇒ 改一个空格、换一个键序、多写一个 null 键都会红。四类折叠/脱敏常量与 Node 同值：`MAX_STRING=300` / `MAX_STACK=2000` / `MAX_ARRAY=20` / `MAX_DEPTH=3`、`SENSITIVE_KEY` 正则逐字照抄（`token` **整词**匹配，于是 `max_tokens` / `tokenUsage` 这类用量字段不被脱敏）。⚠ **零 Spring 依赖、刻意不套 slf4j**：Node 自己拼好整行交给 `console.error/warn/log` 直出，Java 再套一层日志框架会被框架二次加前缀，golden 就对不上（宿主接管见 `04-integration-guide.md` §5.6）。⚠ `AppLogger` 把 Node 那条「meta 可以是对象也可以是 Error」拆成**两条显式重载**（`(String, JsonNode)` / `(String, Throwable)`），避免调用点手动包一层；`timer()` 的 `durationMs` **恒排第一**且调用方同名键会覆盖它（`Object.assign({durationMs}, meta)` 的键序语义） |
| —（Node 用 `err.name` / `err.code` / `err.statusCode` 三个动态属性） | — | **`core/error/JsErrorName.java`** | ✅ | 上游 commit `338b6c6`。`errorFields` 要长成 Node 那个样子，就不能用 Java 类名——`GraphBuilderException` 这种名字在 Node 侧根本不存在，直接用会让日志多一段前缀、golden 对不上。实现 `jsName()` / `jsCode()` / `jsStatus()` 三个方法即可；`errorName` 的回落链是「`jsName()` 非空 → 用它；裸 `RuntimeException` / `Exception` → `Error`（对齐 `new Error(msg).name`）；其余 → `getClass().getSimpleName()`」。现有实现：`GraphBuilderException`、`RemoteServiceException`、`HttpTransportException`、`EmbeddingClient.HttpStatusException`、`GraphExtractor` 内部那个解析异常（⚠ `RoutedLlmClient.LlmHttpStatusException` **没有**实现它，自带 `statusCode()` 访问器由调用点自取） |
| —（JS 隐式行为） | — | `core/model/GraphDocument.java` / `GraphNode.java` / `GraphEdge.java` / `GraphDigests.java` | ✅ | `ObjectNode` 只读视图 + 内容摘要 |
| `routes/org-graph.js` 顶点/边 ID 规则 | — | `core/backend/GraphIds.java` | ✅ | |

## 5. 服务层

| Node | Java | 状态 | 备注 |
| --- | --- | --- | --- |
| `routes/org-graph.js` 资产生命周期（`listAssets` / `registerAsset` / `status` / `load` / `saveDraft` / `draftHistory` / `restoreDraft` / `publishDocument` / `createPublishRequestFromDocument` / `rollbackVersionToDraft` / `latestPublishedGraphId`） | `server/service/OrgGraphService.java` | 🟡 | 已覆盖上述方法，外加 Phase 1.5 的五个写端点（`updateAsset` / `deleteAsset` / `setActiveVersion` / `discardDraft` / `deleteVersion`）与私有助手 `sourceModelSummary`、Phase 2 的 `reviewState`（审核工作台两关校验 + 待审汇总）；`rollbackVersionToDraft` 的响应形状、版本源表还原与审计字段已按 Node 实跑 golden 校准（§7 #42）；仍缺源模型摘要不匹配时的 backfill（依赖 `SourceModel.fromGraphDocument`，Phase 2） |
| `routes/org-graph.js` `/assets/:id/{content,entities,diff}` 的资产解析与定版 | `server/service/AssetContentService.java` | ✅ | `version` 缺省取 `active_version`、`diff` 的 `to` 缺省同理而 `from` 无缺省；检索与比对本身在 `core/query/*` |
| `routes/org-graph.js` 质量相关（`loadQualityContext` / `scanQualityCached` / `qualityScanGate` / `buildReleaseGate` / `/quality/scan` / `/quality/ignores`） | `server/service/QualityPipelineService.java` + `QualityContext.java` | ✅ | `resolveQualityContext` 的源表优先级（request → draft → staged）、门禁 `topRules` 口径、`/quality/scan` 的键序·分页·筛选已逐字段对齐 Node；Phase 2 补齐 LLM 语义追加（`QualitySemantic` + `appendFindings`）、扫描缓存（`scanCached`，门禁与端点共用）与结果落盘（`saveScanReport`）。仍缺 `derived` 源表（依赖 `SourceModel.fromGraphDocument`）。批次 2B-1 追加 `runEnhanceProposals`（同步与异步共用的提议主体）、`enhanceEndpoint` / `enhanceTask` / `listReviews` / `reviewSession` / `reviewDecide` 五个端点方法与 `enhanceLlm()` / `newEnhanceTaskRegistry()` 两个测试注入点 |
| `routes/org-graph.js` 的模块级 `enhanceTasks` Map + `createEnhanceTask` / `finishEnhanceTask` / `failEnhanceTask` / `getEnhanceTask` / `pruneEnhanceTasks`（`routes/org-graph.js:2045`） | `server/service/EnhanceTaskRegistry.java` | ✅ | N07 异步提议任务表。Node 靠事件循环单线程保证「读改」原子，Java 侧任务跑后台线程、轮询跑请求线程，所有方法收在同一个监视器上。TTL 30 分钟、进度回调兼作心跳、`poll()` 返回响应体深拷贝。刻意不是 Spring bean（Node 侧也是模块级状态），后台线程是 daemon |
| `routes/org-graph.js` 的 `parseDocumentToText:656` / `documentTriage:839` / `resolveSourceModelScope:1199` 三个路由处理器（`:2514` / `:3090` / `:3103`） | `server/service/DocumentParseService.java` | ✅ | 批次 2D-1：`parseDocument` / `documentTriage` / `exportSourceModel` 三个方法 + 包内 `decodeBase64`（复刻 `Buffer.from(x,'base64')` 的**宽松**解码，非法字符静默跳过；`java.util.Base64` 会抛异常，那条 400 分支就永远走不到）+ 私有 `assessRelevance`（fail-open）与 `needsTemplate`（**模板按需加载**，复刻 Node 只在有可用表头或非 doomed 时才 `loadTemplate`，于是「模板缺失 + 文档过短」是 200 而不是 500）。批次 2D-2 之后二进制通道也有默认实现了（见下两行），三个文档端点全部完整交付 |
| —（Node 用 `require('mammoth'/'pdf-parse'/'xlsx')` 就地解码） | `server/spi/DocumentTextExtractor.java` + `DocumentTextExtractors.java` | ✅ | 批次 2D-1 立边界、批次 2D-2 补实现：`supports(ext)` / `extract(bytes, ext)` → `Extracted(text, format, sheets)`。**默认实现见 §5 下面三行**（POI × 2 + PDFBox × 1），宿主要换成平台自己的文档转换服务，注册**同名 Bean**（`xlsxTextExtractor` / `docxTextExtractor` / `pdfTextExtractor`）即可顶掉，不必排除整个配置类。`DocumentTextExtractors` 用 `ObjectProvider` 收口，让「零适配器」是正常状态而不是装配错误——一个都注册不上时该扩展名返回 501，绝不返回「结构对但内容为空」的假成功 |
| —（Node 用 `XLSX.write`） | `server/spi/XlsxWriter.java` + `server/adapter/SimpleXlsxWriter.java` | ✅ | 批次 2D-1：**零依赖**的 xlsx 写出（`ZipOutputStream` + 手写 5 个 OOXML 部件，约 190 行）。`inlineStr` 单元格、空串也显式落位、写 `dimension`、XML 转义并剔除非法控制字符、代理对保全。于是 `/source-model/export` 在宿主什么都没装的情况下也是可用的 200；宿主若已有 POI，注册自己的 `XlsxWriter` Bean 即覆盖（`@ConditionalOnMissingBean`） |
| —（Node 用 `require('xlsx')` + `sheet_to_json` + `sheet_to_csv`） | `server/adapter/PoiXlsxTextExtractor.java` | ✅ | 批次 2D-2：xlsx / xls 通道。**POI 只当容器解析器用**，取值与渲染一律走 SheetJS 的口径——`sheets[].data` 是 `sheet_to_json(header:1)` 的原始值（每格预字符串化成 TextNode），`text` 里的 CSV 是 `cell.w` 的渲染值（`SheetJsFormat.safeFormat`）。内嵌 `Modelled` / `Range` / `Grid` 三个私有类复刻 `!ref` 的四条采纳检查、refguess 包围盒、空白格「不存在」语义与「公式无缓存值整格丢弃」（§7 #74–#76） |
| —（Node 用 `mammoth.extractRawText`） | `server/adapter/PoiDocxTextExtractor.java` | ✅ | 批次 2D-2：docx 通道。mammoth 的 raw-text 三行规则（`text`→value、`tab`→`"\t"`、其它→children 拼接 +（paragraph ? `"\n\n"` : `""`））**只有段落贡献分隔符**，所以直接 DOM 遍历 `word/document.xml`（`namespaceAware(false)`）比用 POI 的 `XWPFDocument` 更贴：内嵌 `Walker` + `Piece(inline, extra)`，`w:pict` 的内容走 `toExtra()` 冒泡成**兄弟节点**补在外层段落之后（§7 #81–#83） |
| —（Node 用 `pdf-parse`） | `server/adapter/PdfBoxTextExtractor.java` | ✅ | 批次 2D-2：pdf 通道，`Loader.loadPDF` + `PDFTextStripper`。**与 Node 刻意偏离**：Node 侧 `pdf-parse` 已升到 2.x 而路由仍按 1.x 调用，任何 pdf 都恒 500（§7 #69），Java 侧按设计意图正常返回 200。`lineSeparator` 与 `pageEnd` 必须显式钉成 `"\n"`（默认取 `System.lineSeparator()`，Windows 上会是 `\r\n`，而 `pageEnd` 才是页间换行的来源，PDFBox 3 没有 `setPageSeparator`） |
| —（Node 无 DI） | `server/config/PoiDocumentExtractorConfiguration.java` | ✅ | 批次 2D-2：`@ConditionalOnClass(XSSFWorkbook.class)` + Bean `xlsxTextExtractor` / `docxTextExtractor`，各带 `@ConditionalOnMissingBean(name=…)`。POI 是 `<optional>true</optional>` 的编译依赖（fat jar 自带、宿主以 starter 方式集成时不继承），缺席时本配置整体退避、服务照常启动。条件判断走 ASM 元数据，类不存在时本类根本不会被加载，不会因为 `import` 而 `NoClassDefFoundError` |
| —（Node 无 DI） | `server/config/PdfBoxDocumentExtractorConfiguration.java` | ✅ | 批次 2D-2：同上，`@ConditionalOnClass(PDDocument.class)` + Bean `pdfTextExtractor`。两个配置的装配面由 `DocumentExtractorConfigurationTest`（5 例，用 `FilteredClassLoader` 真模拟「类不存在」）守护 |
| `tools/graph-deployer.js` 的目标层（`DEPLOY_TARGET_META` / `targetFromEnv` / `availableTargets` / `deployTargetsInfo`） | `server/service/DeployTargets.java` | ✅ | 批次 2C-1：配置 → `remote`（Neo4j）/ `hg-remote`（HugeGraph + Milvus）两个部署目标。**直连 URL 优先**（trim + 去尾部斜杠），未配则回落到 SSH 隧道监听地址（只配 `*_SSH_HOST` 就算可用，真正的建连在部署时发生）；`hg-remote` 要两侧都解析得出地址。JS 语义三处照搬：`String(x \|\| '')`（null 归空串但**不 trim**）、`String(x \|\| 默认)`、`Number(x) \|\| 默认`（Java 侧 `int` 不可能是 NaN，判据收窄成 `!= 0`，负数照透）。硬编码回落常量与 Node 字面量同号（17687 / 18080 / 19531 / 1024 / 500 / `hugegraph` / `DEFAULT` / `legacy` / `graph_scene_text` / `COSINE` / `HNSW` / `neo4j`） |
| `routes/org-graph.js:1664` 的模块级 `deployProgress` Map（+ `:3453` `/deploy-progress` 的读取分支） | `server/service/DeployProgressRegistry.java` | ✅ | 批次 2C-1：key = `assetId + ':' + deployId`，**内存态、进程重启即失**（Node 就是这个语义，前端轮询只在一个部署会话内有意义，因此刻意不落盘、不进 Redis）。全部方法收在同一个监视器上——Node 靠事件循环单线程保证「读改」原子，Java 侧部署跑后台线程、轮询跑请求线程。存的是**同一个对象引用**而非快照：后台边跑边改，轮询读到当下中间态，这正是进度条要的效果。`latestFor` 用严格 `>` 比较 `startedAt`，并列时保留先插入的；前缀匹配带冒号，`asset-a` 不会被 `asset-ab` 命中。刻意**不是** Spring bean，生命周期跟着进程走 |
| `routes/org-graph.js` 的四个部署路由分支（`/deploy-targets:3447`、`/deploy-progress:3453`、`/deploy-graph:3261`、`/deploy-preview:3356`） | `server/service/DeployService.java` | ✅ | 批次 2C-1 交付**只读半边**（`deployTargetsInfo` / `availableTargets` / `deployProgress`：`asset` 缺失 → 400 `ORG_GRAPH_ASSET_REQUIRED`；查不到记录 → 200 `{status:'idle',asset,deployId}`，「没有进行中的部署」是正常状态而不是 404）；批次 2C-2c 交付**写半边**（81 → 910 行，上游 commit `7b1d6c1` 之后 **1108 行**）：`deployGraph`（九步校验链 + 隧道 + 增量基线 + `deployId` 生成 + 后台作业）、`deployPreview`（逐目标基线预演 + diff + hints + **`content` 内容体检**）、`runDeployJob` / `applyProgress` / `writeAudit`。`7b1d6c1` 还带来两个包内静态方法：`buildPreviewContent(document, graphId, template)`（按真实落库口径构造期望：`buildTreeRows` + `buildSceneRows` + `collectSceneMaterials` → 每条素材 `deepCopy()` 后把 `embedding` 置成空数组 → `buildVectorRowsWithAnchors` → `ContentCheck.buildExpectedContent`；**不触发向量化**，空数组只为复用同一套 id 规则）与 `previewSceneFields(targetId)`（`remote` 四个字段含 `leaf_key`，其余三个——Node 的 `PREVIEW_SCENE_FIELDS` 里 `hg-remote` 与默认值同值，Java 收敛成一个分支）。期望构建失败只记 warn 并把 `content` 落 `null`，**绝不让预演 500**；`pvTemplate` 也从内层 try 提到外层复用（同一份模板不再读两遍盘）。三个构造器：`@Autowired` 全量、只读二参（`/deploy-targets` 与 `/deploy-progress` 不碰资产存储）、全参（含 `LongSupplier clock` / `DoubleSupplier random` / `Executor jobExecutor` 三个测试注入点——对拍靠它们把 `deployId`、时间戳与后台作业全部钉成确定值） |
| `routes/org-graph.js` 的 `DEPLOY_STEP_PLAN:1730` / `initDeploySteps:1735` / `applyTargetStep` | `server/service/DeployStepPlan.java` | ✅ | 批次 2C-2c：进度状态机。两套阶段计划（⚠ **增量下 `hugegraph` 与 `neo4j` 都是 10 个阶段**：`DEPLOY_STEP_PLAN.hugegraph` 在 `prune` 与 `closure` 之间多一个 `reconcile`「校准向量库标量」；`DEPLOY_STEP_PLAN.neo4j` 在 `sceneMeta` 与 `closure` 之间多一个 `reconcile`「场景文本引用校准」（`leaf_ref / scene_ref / title` 条件更新），`vectors` 阶段不再兼职做引用校准；`mode=full` 时两边都滤掉 `diff` 与 `reconcile`，渲染出 8 / 8 步）、计划外阶段 push 成新步骤、`detail` 累积（数字递增 / 数组取长度 / 对象跳过 / null 保留）、`labels[]` 的多 label 合并与 `note` 拼接（连接符 `" · "`）、`markFinished(target, succeeded)`（`ok` → running 与 pending 全标 done；`failed` → **只标 running**，pending 保持 pending）。对齐 golden 的 D 段 **8 组**脚本化事件流（条数本轮未变，`03-parity-testing.md` §3.13） |
| `routes/org-graph.js` 的 `readServerBaseline:1678` | `server/service/ServerBaselineReader.java` | ✅ | 批次 2C-2c：`hg-remote` 通道完整（四次 Gremlin 按 `Promise.all` 语义**全部发起**再抛首个失败、库为空即返回 null、`GraphServerBaseline.documentFromHugeGraph` 还原「文档 + 素材」）。批次 2C-2b-2b 补齐 `remote`（Neo4j）通道：`Neo4jStateReader` 注入点（单方法窄接口，生产侧 `withTransport(...)` 接真的 `Neo4jBackend::readGraphState`）+ 5 参构造器（4 参版保留，读取器缺席即静默 null）；`t.uri = tunnelUrl` 的隧道地址覆盖、`{uri,user,password,graphId}` 的 opts 键序、`state.nodes` 为空即 null、**两条通道共用同一个还原适配器**都逐字对齐。`readGraphState` 抛错**不在本类兜**，与 Node 一致由两个调用方 catch 成「无基线」。上游 commit `7b1d6c1`：两条通道的返回值都**多带一个 `raw`**（`{vertices, edges, sceneTexts, scenes}`，Neo4j 分支的 `vertices` 取 `state.nodes`），供预演做内容体检；`raw` **不参与 diff**，也不进 `documentFromHugeGraph`。**读不到一律返回 null，绝不因读失败中断部署**是本类最重要的契约。HugeGraph 客户端经 `BaselineSourceFactory` 注入（窄接口，两方法） |
| —（Node 直接 `require('../tools/graph-deployer').deployGraph`） | `server/service/DeployOrchestrator.java` | ✅ | 批次 2C-2c：路由层与编排层之间的**单方法接缝**（`ObjectNode deployGraph(JsonNode opts, Consumer<ObjectNode> onProgress)`）。存在理由是 Node 侧靠 `require.cache` 打补丁替换 `deployGraph` 来对拍进度状态机，Java 没有等价手法，于是把这一层显式抽出来：D 段（进度状态机）注入脚本化实现、E 段（路由面）注入真编排。宿主也可以整体替换（例如换成消息队列驱动的异步部署） |
| —（Node 无 DI） | `server/config/SshTunnelConfiguration.java` | ✅ | 批次 2C-2c：`@ConditionalOnClass(SshClient.class)` + `@Bean(name="sshTunnelTransport")` + `@ConditionalOnMissingBean(name=…)`，照 `PoiDocumentExtractorConfiguration` 的风格。`sshd-core` 缺席时整体退避，`SshTunnels` 拿到 null transport（§7 #130） |
| `routes/org-graph.js:3079`（`/resolve-entities`）与 `:3156`（`/fill-gaps`）两个路由处理器 | `server/service/GraphToolsService.java`（190 行） | ✅ | 批次 3B-1：构造注入 `OrgGraphService` / `AssetStore` / `LlmClient`。两者的分工**刻意不对称**——`/resolve-entities` 零模型调用，模板缺失/损坏被**吞掉**（Node 的 `try { loadTemplate } catch {}`）后仍 200；`/fill-gaps` 模板缺失/损坏直接 **500** `ORG_GRAPH_TEMPLATE_MISSING`、模型未配置 **503** `ORG_GRAPH_LLM_UNAVAILABLE`。**校验顺序是契约**：document → asset → template → LLM 路由，且**无缺口时不调模型**（但「模型未配置」的判定在缺口计算之前，所以「无缺口 + 无模型」仍是 503）。两个端点的 `ORG_GRAPH_DOCUMENT_REQUIRED` 文案**不同**：`/resolve-entities` 带「（图文档）」后缀、`/fill-gaps` 不带 |
| `routes/org-graph.js:3113`（`/audit`）路由处理器 | ~~`server/service/GraphAuditService.java`~~（🗑 已删除） | 🗑 | **`/audit` 端点已下线**（审核能力改由 `POST /api/org-graph/audit-stream` 提供，内核复用下面这套编排；以下为历史记录）：构造注入 `OrgGraphService` / `AssetStore` / `LlmClient`。**校验顺序与 3B-1 相反**——`asset`（body 优先于 query）→ `resolveAsset` → `loadTemplate`（模板缺失/损坏在这里就 **500** `ORG_GRAPH_TEMPLATE_MISSING`）→ `document` 校验（`!doc \|\| !Array.isArray(doc.nodes)` → **400** `ORG_GRAPH_AUDIT_DOC_REQUIRED`「缺少图谱文档」）→ `buildContentIndex` **只建一次并复用**给确定性规则与分治编排 → `deterministicAudit` → `AssetRules.of(template)` → `needsPartitionedAudit ? PartitionedAudit.run : 小图单次`。响应恒为 4 键 `{deterministic, semantic, stats, llm}`，分治时 `stats` 多 4 键（`coverage:'batched'` / `auditedNodes` / `auditedEdges` / `batches` / `batchDetail{ok,failed,failedBatches,globalPass}`）。`llm` 是**三态**：`'ok'` / `'parse_error'`（**绝不静默当 0 条 finding**）/ `e.message`（初值 `'unavailable'`）。**fail-open**：模型不可用仍 **200**（与 `/fill-gaps` 的 503 刻意相反），所以网关的「对 5xx 回退 Node」兜底对它无效。`callLlm` **刻意不预判路由**——Node 的假 client 是「先记录再抛」，预判会让 `llmCallCount` 从 21 掉到 15（台账 #157） |
| `routes/org-graph.js:3186`（`/eval-dataset`）路由处理器 | ~~`server/service/EvalDatasetService.java`~~（🗑 已删除） | 🗑 | **本轮已整体撤回**（以下为历史记录）：构造注入 `DataPaths`，薄到只做两件事——把 `paths.dataDir()` 作为 `dataRoot` 注入 `EvalDatasetTools.runEvalDatasetAction`（Node 那边 `DATA_ROOT` 是模块级常量无法注入，这是 Java 侧唯一的结构性差别），以及把请求体**原样**当作动作参数传下去。**整条链路零模型调用**，于是它不需要 `LlmClient`。⚠ 与其余 `/api/org-graph/*` 端点的一处刻意差别：**不读查询参数 `?asset=`**——Node 的路由没有 `resolveAsset(body.asset \|\| queryAsset)` 那一步，所以 `?asset=eval-rich` 会被**静默忽略**而回落到默认资产 `intent-graph`（golden 的 `routes.queryAssetIgnored` 钉住）。错误翻译也不在这里做：`EvalDatasetError` 已折进 `GraphBuilderException`，由 `GlobalExceptionHandler` 渲染成 `{success:false, error:{code,message}, details}`（`details` 在**顶层**，与 Node 的 `error.details = err.details` 同形状）。⚠ **安全隐患（Node 本来就有，照抄）**：`outputDir` / `version` / `datasetId` 从请求体直通到 `save` / `load` 的文件路径上，调用方可指定任意目录读写；接入方若把该端点暴露到不可信网络，应在网关按白名单剥掉 `outputDir`（`04-integration-guide.md` §8） |
| `routes/org-graph.js:2876`（`/generate`）路由处理器 | `server/service/GenerateService.java`（170 行） | 🗑 | **台账 #298 已删除**；批次 3C-2：构造注入 `OrgGraphService` / `AssetStore` / `LlmClient`（+ 可注入 `Clock`，默认 `systemUTC()`，生产构造上打了 `@Autowired`——宿主没有 `Clock` Bean）。**响应外壳是专有的** `{success, document, validation}`，**不套** `{success,data}`；且 `success` 是**校验结论**（产物不合法仍 **200** + `success:false`）。**四步校验顺序不可换**：资产（404 / 400）→ LLM 路由（503）→ `description` 非空（400）→ 模板加载（500）。校验跑补齐后的 `effective`，响应 `document` 写模型原样的 `wire`（数组回复时两者分家，#171）。`maxTokens` 走 `body.maxTokens \|\| 8000`（**不是** `LlmClient` 的 8192 默认值），折算口径见 #168 |
| `routes/org-graph.js` `resolveAsset` / `resolveAssetStrict` | `AssetRegistryStore.resolve` / `resolveStrict` + `OrgGraphService.resolve` | ✅ | `/assets/{id}/**` 全线走 `resolveStrict`：不 trim、不回落默认资产（见 §6） |

| `routes/org-graph.js:885`（`readExtractCheckpoint`）+ `:893`（`upsertExtractCheckpoint`）+ `:915`（`pruneExtractCache`） | `server/service/ExtractCacheStore.java`（287 行） | ✅ | 批次 3D-1a：断点缓存 `<asset>/drafts/extract-cache/<sha1>.json`（`DataPaths.extractCacheDir`，本轮新增）。`read` 的三重守卫 `!parsed \|\| typeof parsed !== 'object' \|\| !parsed.docs` 一律回 `null` **不抛**（`docs:{}` 是**真值** ⇒ 算有缓存，`docs:null` / 缺失才算没有）；`upsert` 遇到没有 `docs` 的旧文件**整份丢弃**回骨架 `{digest,total,docs:{},gleaned:{},updatedAt:''}`、有 `docs` 则**自定义键与既有键位全保**（`total` 覆盖保位、`updatedAt` 缺失时追加末尾），`kind==='glean'` 落 `gleaned`、其余落 `docs`；落盘是 `JSON.stringify` 的紧凑形态、**无末尾换行**。`prune` 的 `/\.json$/` **大小写敏感**、`Date.now()-mtimeMs > 7d` 是**严格** `>`、目录不存在回 `0`、单文件异常**吞掉**——⚠ Java 侧必须写 **`\.json\z`**（`$` 还认「末尾换行之前」，#174）。内嵌 `TestableClock`（`fix(long)` / `system()`）把 `Date.now()` 变成可钉的接缝 |
| `routes/org-graph.js:929`（`setExtractProgress`）+ `:933`（`getExtractProgress`） | `server/service/ExtractProgressRegistry.java`（155 行） | ✅ | 批次 3D-1a：jobId → 进度的**进程内** Map（Node 也是模块级 Map，**重启即失**；不引入 Redis 是刻意的，多实例部署的口径见 `04-integration-guide.md`）。`set` 是 `Object.assign({completed,total,phase:phase\|\|'extracting',updatedAt:Date.now()}, extra\|\|{})` 的**整对象覆盖**（漏带 `gleanTotal` 会把它抹掉），`completed` / `total` **不做任何强制转换**；`get` 的 30 分钟 TTL 是**严格** `>`、过期时**顺手删掉**并返回 null、未过期返回**同一个对象引用**（不做防御性拷贝——进度条要读中间态）。Map 键用**原值**（`set(123)` 后 `get('123')` 查不到），Java 侧另做**数字归一**（JS 的 `123` 与 `123.0` 是同一个 Number，Jackson 的 `IntNode` / `DoubleNode` 不是；#176 说明这条归一是**防御性**的、golden 照不到） |
| `routes/org-graph.js:2911-3069`（`POST /extract` 路由本体，159 行） | `server/service/ExtractService.extract`（`ExtractService.java` 93 → **631 行**） | ✅ | 批次 3D-3：**三条通道，次序即契约**——①**ID 直连**（`detectIdTreeColumns` + `rows.length >= 2` + `buildDocumentFromIdTree` + `validateDocument` + `validateGraph` + `console.error` 建树日志 + `SourceModel.fromRows` → `stageSourceModel` → `metadata.sourceDigest` / `sourceModelFile`，`mode:'id-tree'`）→ ②**路径前缀降级**（同结构，`fromPathRows`，日志 `'边（'` 前**无空格**，与 ① 的 `' 边（'` 不同，`mode:'path-tree'`）→ ③**LLM 分块抽取**（`getLLMRoute()` → `chunkContent(content,4000,400,maxChunks,isTabular)` → `extractFromDocsResumable`）。前两条**零 LLM** ⇒ `getLLMRoute()` 一次都不调、未配模型也不会 503。**四处反直觉口径**：①**摘要键 ≠ 缓存目录**（`buildExtractDigest` 用请求里的**原始 asset 值**、缺省空串；`readExtractCheckpoint` / `pruneExtractCache` 用**解析后的资产目录**）；②`gleaning !== false` 是**严格比较**（只有字面量 `false` 关掉二次扫描）；③`isTabular` 的正则必须 `\.(xlsx\|xls\|csv)\z`（`$` 会误认「末尾换行之前」，`'a.csv\n'` 在 Node 里**不是**表格）；④`pruneExtractCache` 在全失败 502 判定**之后**（502 时不清缓存）。`maxChunks = min(max(Number(body.maxChunks)\|\|10, 10), 80)`；`docs[i]` 的 `id` 是 `fileName + '#chunk' + (i+1)`、`title` 是 `fileName + ' 第' + (i+1) + '段'`；进度四态 `jobId` / `total` / `doneCount` / `gleanTotalSeen` 由 `onDocDone` / `onGleanStart` / `onGleanDone` 推进。**两条通道返回不同的 `data` 键序**：零模型 = `document, stats, mode, sourceModel, validation, entities, relations, resume`（`entities` / `relations` 恒空数组）；LLM = `entities, relations, stats, resume`（**没有 `document`**）。四个错误码：400 `ORG_GRAPH_EXTRACT_CONTENT_REQUIRED` / 404 `ORG_GRAPH_ASSET_NOT_FOUND` / 503 `ORG_GRAPH_LLM_UNAVAILABLE` / 502 `ORG_GRAPH_EXTRACT_ALL_FAILED`（文案带块数与 `error \|\| undefined`）。**96 例 golden 0 diff**（`03-parity-testing.md` §3.20 段 F） |
| `routes/graph-builder-tools.js`（`handleNodeReview` + `readBody`） | `server/service/NodeReviewService.java`（216 行） | ✅ | 批次 3E-1：`record Result(int status, ObjectNode body)` + `handle(String rawBody)`。**四道门禁次序即契约**——请求体解析失败（400 `请求体解析失败：X`）→ `element.id` 空白（400 `element.id 必填`）→ `fieldLines` 为空（**一次模型都不调**、直接 200 空 items）→ LLM 未配置（**502** `AI 审核服务调用失败：未配置 LLM API Key`，⚠ **不是 503**）。这个端点**一个 `ErrorCodes` 常量都没有**、也没有 500 兜底（外层 catch 折成 502 `未知错误`）。⚠ **有两个构造器** ⇒ 生产那个必须标 `@Autowired`，否则 Spring 报 `No default constructor found` |
| `routes/org-graph.js:3072`（`/extract-progress`）路由处理器 | `server/service/ExtractService.java`（93 → **631** 行） | ✅ | 批次 3D-1a：构造注入 `DataPaths`（生产构造打了 `@Autowired`）或 `(ExtractCacheStore, ExtractProgressRegistry)`（测试）。`String(url.searchParams.get('jobId')\|\|'')` ⇒ 缺参数 / 空参数都折成 `""` 然后 **404** `ORG_GRAPH_PROGRESS_NOT_FOUND`（**不是 400**，与 `/deploy-progress` 的 `ASSET_REQUIRED` 口径**相反**）。响应套标准 `{success,data}`，`data` 键序固定 `jobId, completed, total, phase, gleanTotal`、值为 `undefined` 的键**整个不写**；`phase` 有**双重默认**（registry 一次、路由一次，第二次是给 `extra` 里带 `phase:''` 兜底）；`updatedAt` 与 `extra` 的其它键**永不外泄** |
| `routes/org-graph.js:2367`（`handleAuditStream` 主体） | `server/service/AuditStreamService.java`（359 行） | ✅ | 批次 3E-2：`stream(JsonNode body, EventSink sink[, PartitionedAudit.Options])`。**同一套内核、两种外壳**——确定性规则 / 内容索引 / prompt / 分治编排 / 回包解析全部复用 `GraphAudit` / `AuditPrompt` / `PartitionedAudit` / `AssetRules`，本类只负责把结果**切成事件序列**。⚠ **五条与 `/audit` 的外壳差异**：状态码恒 200、**校验顺序反过来**（document 优先）、缺 document 推 `error` 事件而不是抛异常、**资产/模板失败 ⇒ 零事件断流**（`resolveAsset` 与 `loadTemplate` 都在 `try` 之外，冒到 `:2436` 的外层 `.catch`）、模型不可用是 `warning` 事件而不是 502/503。⚠ **两条 `warning` 的相对位置相反**（解析失败在 `merged` **之后**、模型抛错在 `merged` **之前**，Node 原文如此）。⚠ **两道门禁**：`deterministic.length` 决定有没有 `findings(batch 0)`、`r.ok && r.findings.length` 决定空批推不推帧（`ok()` 是冗余项，台账 #214，**照抄保留**）。`EventSink` 是 `@FunctionalInterface`，生产实现写 `HttpServletResponse`、对拍实现收进 `List` |

## 6. 已知语义差异（移植时刻意保留或无法完全对齐）

| 位置 | 差异 | 处理 |
| --- | --- | --- |
| `DeployTargets` 的配置来源 | Node 直接读 `process.env`，其中 `envRaw()` / `loadEnvFile()` 是为修 `node --env-file` 把值里的 `#` 当行内注释（导致密码被截断）而做的「`.env` 原文回退」 | Java 读 Spring 配置绑定，**不会截断 `#`**，因此这套修正在 Java 侧没有对应物、也不需要。同名的环境变量由 `application.yml` 的 `${VAR:default}` 逐项绑定 |
| `DeployTargets` 的端口 / 批量解析 | 非数字的环境变量（如 `NEO4J_SSH_LISTEN_PORT=abc`）：Node 是 `Number('abc') \|\| 默认`，**静默回落** | Java 在 **Spring 绑定阶段 fail-fast**（启动即失败）。可观察的回落结果一致，但「配置写错时的暴露时机」不同。对拍夹具 `DeployRoutes.number()` 把非数字归一成 `0`，再由 `DeployTargets` 的 `!= 0` 分支回落，于是 golden 的 `neo4jSshBadPort` 段仍然逐字节对齐（`03-parity-testing.md` §7 #92） |
| `GraphBuilderProperties.Deploy.Milvus.upsertBatch` | 默认值曾是 **100**（早期骨架值），与 Node 的 `Number(MILVUS_UPSERT_BATCH) \|\| 500` 不符 | 批次 2C-1 修正为 **500**，`application.yml` 与字段初始化值同步改。此前没有任何端点读它，所以是静默偏差；`/deploy-targets` 一落地就会把 `upsertBatch:100` 透出到 HTTP 面（`03-parity-testing.md` §7 #93） |
| `GraphBuilderProperties.Deploy.Milvus.username` | 绑定的环境变量是 **`MILVUS_USER`** 而不是 `MILVUS_USERNAME` | 与 Node 逐字一致（`process.env.MILVUS_USER`）。字段名与 env 名不同名是刻意的，改名会让既有 `.env` 失效 |
| Neo4j 后端的传输层（批次 2C-2 预告） | Node 用真 Bolt driver（`neo4j-driver`），Java 按 §2.2 的既定方案改走 HTTP tx 端点（`POST /db/{db}/tx/commit`），不引入 driver | Cypher 语句保持**逐字相同**，对拍口径定在「有序 `(cypher, params)` 序列 + summary / closure 结果」，不比传输层字节。传输错误码与重试语义两侧不可能逐字对齐，只比可观察结果 |
| `QualityPipelineService.resolveContext` | 缺 `version` 快照源模型与 `derived`（按文档反推）两条来源 | 依赖 `SourceModel.fromGraphDocument`，Phase 2 |
| `QualityPipelineService.runEnhanceProposals` | 扫描时照抄 Node 的「不精确」：不传 `modelSource` 与 `modelDerived`，于是报告体里的 `modelSource` 恒退化成 `draft`/`none`、源表层计分恒不跳过 | 刻意保留。两处都不影响响应体（响应的 `scan` 块只取 5 个键），真实的来源标注由落盘 meta 覆盖回 `latest.json`；自作主张补齐反而会让 `latest.json` 与 Node 分叉 |
| `EnhanceProposals.parseJsonLoose` | 二次解析失败时 `deferred[].detail` 的文案带 Java 异常类名（Node 带 JS 引擎的 `SyntaxError` 文案） | 不可复现：这段文案来自运行时解析器本身。只出现在「模型回了非法 JSON」的降级路径里，`code` 与 `taskId` 仍然一致，前端按 code 分支 |
| `EnhanceProposals` 的 `GENERATOR_FAILED` 分支 | 防御性不可达：七个生成器都自带 try/catch，Java 侧再多一层兜底 | 保留。Node 侧同样有这层兜底，删掉会让「生成器抛异常」从 deferred 变成整个请求 500 |
| `EnhanceTaskRegistry.fail` | 无 message 的异常退化成 `Throwable.toString()`（`java.lang.IllegalStateException`），Node 是 `String(error)`（`Error`） | 形状一致、字符串不同，且真实链路抛的都是带 message 的 `GraphBuilderException`，走不到这条分支 |
| `QualityPipelineService.scan` | `skipDigestCheck` 与 Node 同为 `modelDerived \|\| skipDigestCheck`（反推源表的摘要比对是自证式的，恒跳过） | 已对齐；审批通过发布走 `skipDigestCheck=true`，因为复核对象是提交时固化的不可变快照。批次 2B-2 起 `modelDerived` 真的会为 true（`resolveContext` 的 derived 分支），此前恒 false |
| `QualityPipelineService.resolveContext` | 多一个 `allowDerived` 入参（缺省 true） | Node 用 `opts.allowDerived !== false` 表达同一件事：质检/增强/应用三处允许反推，**发布门禁不允许**（反推源表做摘要比对是自证式的，必然误报 G02）。Java 侧改成显式布尔参数，`qualityScanGate` 传 false |
| `ReviewStore` 的入参守卫 | 抛 `IllegalStateException` 而不是带 code 的 `GraphBuilderException` | Node 侧是裸 `throw new Error(...)`，路由的统一 catch 走 `error.code \|\| 'ORG_GRAPH_ERROR'`，HTTP 面恒为 `500 + ORG_GRAPH_ERROR + 原始文案`。`IllegalArgumentException` 会被翻译成 400，同样跑偏。`POST /reviews/apply` 传 `reviewId: "  "` 就是这条路径，见 §7 #60 |
| `OrgGraphService.createPublishRequest` | 源模型摘要不匹配时不做 backfill | `fromGraphDocument` 已在批次 2B-2 移植，但发布申请这条调用点尚未接（Node 侧也只在 `/reviews/apply` 与 `resolveQualityContext` 用它），留待后续批次 |
| `QualityPipelineService.qualityCacheKey` | 缓存键**比 Node 多一维** `skipDigestCheck`（`"digest"` / `"skipdigest"`） | 刻意修复：Node 的键缺这一维，发布审批（`skipDigestCheck=true`）会命中门禁那份缓存，而门禁缓存里的 G02「节点未挂到树上」是自证式误报（反推源表的摘要比对恒跳过）。见 `03-parity-testing.md` §7 #49 |
| `QualitySemantic` | 不实现 Node 的模块级 `inFlight` 跨请求去重；`LlmCall` 只返回 `String`（Node 的 `callLLM` 允许直接返回已解析对象） | 去重是单进程 Node 的省 token 优化，Java 侧由宿主平台的并发策略接管；`LlmCall` 收窄返回类型是为了让「宽松 JSON 解析」只有一份实现（`parseJsonLoose`），避免调用方绕过缓存键口径 |
| `QualityScanCache` | 进程内静态缓存，多实例部署时各自独立 | 与 Node 单进程语义等价；命中只影响 `cacheHit` 与响应延迟，不影响结果内容 |
| `ValidationIssue.path` | 为 null 时**整键不输出** | 两个校验器在 Node 侧形状本就不同：骨架关（`GEN_*`）只有 `{code, message}`，X6 模板关恒带 `path`（含显式空串）。此前 Java 一律补 `path`，导致 `/validate`、`/review-state`、发布失败的 `details.validation` 都多出一个 Node 没有的字段，见 §7 #50 |
| `QualityIgnores.isActive` | 到期时间解析失败按「已过期」处理 | 对齐 JS `NaN > stamp === false`；`Timestamps.parse` 已补宽松回退 |
| 排序 | 已用 `JsCollations` 对齐 `localeCompare`（root 序 + zh-CN 三档脚本重排 + 拼音序） | 图 id 排序曾误用码位序，会导致 `semanticDigest` 分叉；已修，见 `03-parity-testing.md` §4.3 与 §7 #10 |
| `JsCollations.byChinese` 档内细序 | 与 ICU 的 zh-CN 两两比对一致率 93.75%（跨档零分歧）；残差是多音字主读（`曾` céng/zēng、`长` zhǎng/cháng）、生僻字（`龥`）、纯标点数字串与全角 Latin 的细序 | JDK 随 CLDR 提供的排序数据与 ICU 本身的差异，不带拼音表无法消除。影响面仅模板名列表里首字为多音字的相对位置。详见 `03-parity-testing.md` §4.3.1 |
| `Json.writePretty` | 与 `JSON.stringify(v, null, 2)` 逐字节一致（两空格缩进、`: ` 键值分隔、空容器 `{}` / `[]`） | 空容器分隔符是 Jackson 2.16+ 的独立开关，默认会写出 `{ }`，见 §7 #26 |
| 模板库缓存 | Node 侧有 5 秒 TTL 缓存，Java 侧按次读盘 | 模板文件量级为个位数，语义不受影响；宿主可自行包一层缓存 |
| 路由字符集 | Node 的路由正则把 `{assetId}` / `{version}` 限定在 `[a-z0-9-]+`，越界请求（如版本名带大写）落到 404 `ORG_GRAPH_ROUTE_NOT_FOUND`；Java 由容器匹配路径，同样 404 但 code 是 `ASSET_NOT_FOUND` / `VERSION_NOT_FOUND` / `VERSION_INVALID` | 状态码一致，仅 code 不同。真实客户端不会产生这类 id（资产 id 来自注册表、版本名来自 manifest，都受 `^[a-z][a-z0-9-]{2,63}$` 与 `^org-graph-v\d+$` 约束），故不额外加字符集守卫 |
| 资产解析口径 | `/assets/{id}/**` 改用 `resolveStrict`（Node 的 `resolveAssetStrict`）：不 trim、空 id 不回落默认资产 | 此前统一走宽松的 `resolve`，`/assets/%20asset-a/versions/v1/to-draft` 这类带空白的 id 在 Node 是 404、Java 会命中 `asset-a` 并**覆盖它的草稿**。已切换 6 个既有方法 + 5 个新方法，见 §7 #41 |
| 损坏版本文档 | `nodes` / `edges` 不是数组时按空集合处理（`total:0`、空页） | Node 抛 TypeError → 500 `ORG_GRAPH_ERROR`。与既有读路径（`status` / `load` / `listDraftHistory` 的 `isArray ? size : 0`）同口径，不新造错误码 |
| 回显原文里的数字字面量 | Node 经 `JSON.stringify` 把 `1.0` 写成 `1`；Java 直接回显 Jackson 解析出的 `DoubleNode` → `1.0` | 仅当磁盘文件里真的写着 `1.0` 才可见（JS 前端 `JSON.stringify` 不产生这种写法）。影响所有回显原文的端点（`/load`、`/content`、`/entities`）；`/diff` 不受影响，因为比对走 `Json.canonicalize`（#9 已修数字口径） |
| `DocumentParseService.parseBinary` | 对应扩展名的 `DocumentTextExtractor` 一个都注册不上时返回 501 `ORG_GRAPH_NOT_PORTED`（Node 侧是就地 `require('mammoth'/'pdf-parse'/'xlsx')` 解码） | 批次 2D-2 之后这**只在宿主主动排除 POI / PDFBox 时**才发生（⚠ 文案走 `NotPorted.capability`：「缺少运行期能力：宿主未注册 `DocumentTextExtractor` 适配器（POI / PDFBox 缺席）」，**不再**写「规划批次：Phase 2 批次 2D-2」——那一批早已交付，旧文案读起来像还没移植）：两个库是 server 模块 `<optional>true</optional>` 的编译依赖，graph-builder 自带的 fat jar 两个都在，开箱即 200。宿主以 starter 方式集成时需自行引入这两个构件，或注册同名 Bean（`xlsxTextExtractor` / `docxTextExtractor` / `pdfTextExtractor`）。构件坐标见 `04-integration-guide.md` §2，覆盖点见 §4 |
| `PdfBoxTextExtractor`（pdf 通道） | Node 侧**恒 500**：`package.json:25` 声明 `pdf-parse: ^2.4.5`（2.x 导出的是对象 `{PDFParse, Line, Table, …}`），而 `routes/org-graph.js:670-671` 仍按 1.x 写 `await pdfParse(buf)` → `TypeError: pdfParse is not a function` | **刻意偏离并显式登记**：Java 侧用 PDFBox 按设计意图返回 200 与真实文本。golden 照实记录 Node 的 500，测试**同时**断言「golden status == 500」与「Java 200 + 精确文本」，两侧都不含糊。扫描件抽不出文本时两侧都落 422 `PARSE_NO_TEXT`（Java 是解析成功后判空，Node 压根没走到那一步）。Node 侧修法：`new (require('pdf-parse').PDFParse)({data: buf})` |
| `SheetJsFormat` 取代 POI 的 `DataFormatter` | xlsx 单元格的渲染值（`cell.w`）不用 POI 现成的 `DataFormatter`，而是把 SheetJS 的 SSF 引擎整体移植到 `core` | 实测取舍，不是洁癖：1558 组语料上 `DataFormatter` 与 SheetJS 有 **40.37% 不一致、完全干净的格式数为 0**（`0.145→"0.14"` vs POI 的 `0.15`、日期格式 + 负值 → 空串、`m/d/yy` + 0 → `1/0/00`、`[h]:mm:ss` + 1234.5678 → `29629:37:38` vs POI 的 `37`、`# ?/?` + 0 → `"0    "` 的补位空格、`General` 输出**大写 E**）。移植后 9295 行语料 0 diff，见 `03-parity-testing.md` §3.9 |
| `PoiXlsxTextExtractor` 的错误格与「公式无缓存值」 | POI 的 `FormulaError` 枚举缺 `#GETTING_DATA`(0x2B)，`getErrorCellValue()` 会抛 `IllegalArgumentException: Unknown error code`；「只有 `<f>` 没有 `<v>`」的格子 POI 报 FORMULA + cached **NUMERIC** 值 0，而 SheetJS 因 JS 的 `0 == ""` 为真而**整格丢弃** | 错误格改用 `getErrorCellString()` 取文件字面量（= SheetJS 的 `p.w`），HSSF 才用字节码查 `SheetJsFormat.errorText`（为此把 BErr 表公开）；公式格查 `XSSFCell.getCTCell().isSetV()` / `isSetT()`，无缓存值就当「格子不存在」。不这么做 CSV 会凭空多一个 `0`（§7 #73–#74） |
| `PoiXlsxTextExtractor` 的 `date1904` / `PoiDocxTextExtractor` 的 `w:sym` | HSSF（`.xls`）**不建模** 1904 纪元（POI 没给 DATEMODE 公开访问器），只有 XSSF 走 `getCTWorkbook().getWorkbookPr().isSetDate1904()`；docx 的 `w:sym` 符号字符不转换（不移植 `dingbat-to-unicode` 整表），`w:sdt` 的 checkbox 分支与脚注/尾注/批注正文也不展开 | 已知简化，写在两个类的 javadoc 里。影响面：1904 纪元的**老 `.xls`** 里的日期会按 1900 纪元渲染（`.xlsx` 不受影响，且 `sample-date1904.xlsx` 已覆盖 XSSF 这条链）；`w:sym` 在真实语料里极罕见，Node 侧的 mammoth 同样只出 warning 不产字符 |
| `SimpleXlsxWriter` 的 xlsx 字节流 | 与 Node 的 `XLSX.write` **不逐字节相同**（zip 条目顺序、压缩器、`docProps` 内容都不同），`Content-Length` 因此注定对不上 | 对拍口径改成「用测试侧的 `XlsxProbe` 读回 AOA 逐格比对」+ 响应头逐项比对（`Content-Length` 只做自洽校验后剔除）。前端只把它当文件流下载，不解析字节 |
| `DocumentTriage.triage` 的 `structure[].rows` | `Number(s.rows) \|\| 0`：数字**字符串** `'3'` 会被 `Number()` 收下得 3，而不是 0 | 刻意复刻。测试初版按「非数字即 0」实现，被 golden 的 `relGarbage` / `sheetsBadShape` 段揪出（见 `03-parity-testing.md` §7 #67） |
| 相关性评估的两条失败分支 | 「LLM 回包解析失败」与「LLM 调用抛异常」不是一回事：前者 `parseLLMJson(out) \|\| {}` 归一后是 `{relevant:null, …, reasons:""}`，只有后者才走 fail-open 文案 | 刻意保留。混为一谈会让「模型在线但回了垃圾」的场景产出 Node 侧不存在的降级文案（§7 #66） |
| `VectorStores` 的注册表形态（批次 2C-2a） | Node 的 `vector-store/contract.js` 用**模块级全局** `customStores`（`registerVectorStore` 一调就全进程可见） | Java 改成**实例级**注册表：milvus 工厂需要 `HttpTransport` + env + 假时钟/假 sleeper，做成静态全局就没法在对拍里注入。同一 JVM 内多个 `VectorStores` 实例互不可见；宿主装配成单例 Bean 时行为与 Node 等价 |
| `VectorStores.validateStore` 对「非 `VectorStore` 对象」的报错 | Node 逐个检查 `REQUIRED_METHODS` 并报**第一个缺失的方法名** | Java 侧 `impl` 是 `Object`（无法反射出 JS 的动态方法名），对「是对象但不是 `VectorStore`」统一报第一个契约方法名 → `向量存储 <id> 缺少契约方法: ensure`。`null` / `CharSequence` / `Number` / `Boolean` / `Character` 仍报 `向量存储实现必须是非空对象: <id>`，与 Node 逐字一致 |
| `VectorStore.upsert` 的进度回调位置 | Node 从 **`args.onProgress`** 取回调（`upsert(args)` 一个参数） | Java 是**第二个参数** `upsert(ObjectNode args, VectorProgress progress)`，并留 `upsert(args)` 默认方法转调 `upsert(args, null)`。原因是 `ObjectNode` 里塞回调会让 golden 语料不可序列化 |
| ~~`EmbeddingRoutes` 缺 `offline-embedding` 路由~~（**批次 3A 已翻正，登记作废**） | 原先的理由是「`tools/offline-model/` 是独立功能域，本项目不移植」 | 3A 已把离线适配层**全量移植**：`LlmRoutes.offlineEmbeddingRoute(settings)` 把 `offline-embedding` 伪路由翻成 `EmbeddingRoute`，`server` 侧再用 `core/embedding/OfflineEmbeddingClient` 装饰器把 `provider=="offline"` 的调用转给 `OfflineModel.embeddings`。`EmbeddingRoutes` 本身仍只产公网四条（与 Node 同口径：offline 那条是 `config/api-keys.js` 追加的，不在 `embedding-service.js` 里） |
| embedding 并发上限 2 的可观察顺序 | Node 用 `Promise.all` + 事件循环，`http.request` **同步入队**，于是 calls 恒为组序 | Java 的 `runPair` 是真两线程并发，**两个请求的 calls 顺序不保证**。进度事件仍严格按组序发出（这一点两侧一致）。对拍用 `EmbeddingGolden.flowConcurrent` 把两侧 calls 各自 `Json.canonicalize` 排序后比对；只在 `embedTexts:batching`(12) 与 `embedTexts:threeGroups`(25) 两段启用（文本数 > batchSize=10 才有真并发分组） |
| `HttpEmbeddingClient` 的归属模块 | Node 里 embedding 调用与 HTTP 传输是同一个模块 | Java 刻意放在 **`core`** 而不是 `server`：`core` 零 HTTP 依赖是靠 `HttpTransport` SPI 达成的，把客户端放 core 才能让 `EmbeddingService`（也在 core）直接用它，传输实现由宿主/server 注入 |
| embedding 端点 URL 的端口 | Node 的 `new URL(...).origin` 对默认端口**不输出** `:443` / `:80` | Java 显式拼端口（`:443` / `:80`），于是 `endpointUrl` 字符串与 Node 差这一段。已登记为刻意偏离；实际请求打到同一地址，`HttpTransport` 侧不敏感 |
| `MilvusClient.normalizeCount` 的「单值回落」 | JS 里 `Object.values([3]) === [3]`——**数组也是 object**，所以 `{data:[[3]]}` 会被读出 3 | 移植初版只走 `isObject` 分支 → 恒返回 0，被 golden 的 `milvusClient` 段揪出，已补数组分支（`03-parity-testing.md` §7 #97）。同源陷阱：`Number(null)===0` 但 `Number(undefined)===NaN`，`normalizeHits` 的 falsy hit 因此必须给 `score: 0` 而不是 `null`（§7 #98） |
| `HugeGraphClient` 的传输层（批次 2C-2b-1） | Node 用全局 `fetch` + `AbortController`，超时靠 `setTimeout(() => controller.abort())` | Java 走 `core/http/HttpTransport` SPI（生产实现 `server/adapter/JdkHttpTransport`），超时交给 `Request.timeoutMillis`。对拍口径是「有序 `(url, method, headers, body)` + 归一化结果 + 错误码」，**不比传输层字节**。`abort` 位映射：`HttpTransportException.abort()` 或 message 命中 `/abort/i` → `HG_TIMEOUT`，否则 `HG_NETWORK_ERROR`（与 Node 的 `name==='AbortError' \|\| /abort/i.test(message)` 等价） |
| `gremlin` 的数字第二参 | Node 的 `readVertices` / `readEdges` / `dropVertices` / `dropVerticesByIds` 都写成 `gremlin(script, 180000)` / `gremlin(script, 120000)`——把超时误当 bindings 传了进去 | `Object.keys(180000)` 是空数组 → 参数被**静默忽略**，实际超时仍是 `gremlin` 内建的 120000。Java 侧 `gremlin(String, JsonNode)` 只认对象 bindings，**不提供数字入口**，行为与 Node 的实际效果一致（§7 #106） |
| `FETCH_UNAVAILABLE` 的文案 | 「当前 **Node** 运行时不支持 fetch」 | **保留 Node 原文**。这条错误会直接透到前端与部署日志，宿主可能已在按这句话做提示；改成 Java 口径会让 golden 红（§7 #108）。Java 侧的触发条件是 `Options.transport == null`（Node 是「`opts.fetchImpl` 与全局 `fetch` 都不存在」） |
| `maxBatch` 不夹下界 | `Math.min(Number(opts.maxBatch) \|\| 500, 500)`：`-5` → `-5` | **忠实保留**。Node 侧 `writeVertices` 的 `cursor += batch` 遇负值会死循环，这是 Node 的缺陷而不是契约，但「修好」会让 golden 对不上，也会让「Java 版比 Node 版更好」这种最难查的差异混进移植期（§7 #107，golden 用例 `maxBatchNegative`） |
| `waitTask` 的 `timeoutMs:0` | `Number(options.timeoutMs) \|\| 180000` → **0 回落成 180000**，不是「立刻超时」 | 同上，忠实保留（§7 #107，golden 用例 `waitTaskZeroTimeoutFallsBack`）。同源：`retries` 走 `Number.isFinite`（不做字符串强转），所以 `retries:'1'` 回落 2 而 `retries:0` 是**合法值** |
| 往 error 对象上挂动态属性 | Node 直接 `error.batchIndex = …` / `err.detail = {…}` | Java 收进 `RemoteServiceException.details()` 袋子（`withDetail(k, v)` 链式），`GraphBackendGolden.shapeError` 按固定键序（`message, code, name, status, path, body, detail, batchIndex, batchFrom, batchSize`）摊平回 JSON。与 2C-2a 的 `VectorStores.validateStore` 同源：**JS 的异常是普通对象，Java 不是** |
| `batchVertices({a:1})` 这类「传了个非数组」 | Node 有 `!Array.isArray(rows) \|\| rows.length === 0` 守卫 | Java 形参是 `ArrayNode`，非数组在编译期就不可表达，测试用 `null` 触发同一条守卫（golden 用例 `batchVerticesNotArray` 与 `batchVerticesNull` 的期望值本来就相同）。与 §7 #99 是同一类问题的**反面**：那里要放宽形参才能表达错误文案，这里放宽了也没意义 |
| `UriEncoding` 的归属模块 | Node 里 `encodeURIComponent` 是内建 | Java 原先只在 `server/web` 下；批次 2C-2b-1 **下移到 `core/text/UriEncoding`**，因为 `HugeGraphClient` 拼 REST 路径要用（`basePath` / `deleteSchema` / `getTask` 都得编码 label 与 task id），而 core 不能依赖 server。server 的测试类数与用例数因此各减 1 类 / 3 例（§7 #109） |
| `core` 的日志出口（批次 2C-2b-2a） | Node 侧 `hugegraph-backend.js` 有三处 `console.warn`：向量模型一致性告警、一致性自检跳过、未纳管场景字段 | Java 用 JDK 自带的 **`System.Logger`**（`core` 零依赖，全仓首次引入）。三者都是「不阻断部署但运维要看」的信号，宿主接了 slf4j 桥接即可看到；不引 slf4j-api 是为了保住 `core` 的零依赖约束 |
| `Object.freeze` 的 Java 对应物（批次 2C-2b-2a） | Node 把两个后端的 `capabilities` 与 `RELATION_LABELS` 都 `Object.freeze` 了 | `RELATION_LABELS` 用 `Collections.unmodifiableMap(LinkedHashMap)`（**真的**不可变，改键序即红）；`capabilities()` 返回 `ObjectNode`，Jackson 没有不可变视图，改为**返回共享常量实例 + 约定不得修改**，golden 的 `frozen:true` 由「两次调用是同一实例」断言（`Neo4jBackendTest.backendShape` / `HugeGraphBackendTest.constants`） |
| `VectorStore.sample` 的能力探测（批次 2C-2b-2a） | Node 判据是 `typeof store.sample === 'function'`——只有 `milvus-store` 导出 sample | Java 的接口方法恒存在，无法「探测不到」，因此把 `sample` 的默认实现从「抛 `UnsupportedOperationException`」改成**返回 null**（语义等价于「这个 provider 没有 sample」）。`MilvusStore` 有自己的 override，行为不变 |
| `target.client` 的传递方式（批次 2C-2b-2a） | Node 的 `clientForTarget(target)` 先看 `target.client`（一个活的客户端对象） | `target` 在 Java 里是 `JsonNode`，装不下活对象，因此统一收到 `DeployRequest.client` 与 `clientForTarget(target, injected)` 的第二个形参上 |
| `EmbeddingService` 缺省时的状态与维度（批次 2C-2b-2a；**上游同步轮 4 起改写**） | Node **永远**调模块级 `embeddingStatus()`（读 `process.env`），与「有没有注入 embedding 实例」**无关**；维度来自真实路由配置 | ⚠ **旧口径已作废**（原文写的是「为 null 时维度**回落 1024**」）。上游 `f07499e` 之后 `embeddingFingerprint()` 也走同一个模块级 `embeddingStatus()`，若 Java 在 `embedding == null` 时传 null，指纹会退化成 `sha16("undefined\|undefined\|NaN\|undefined")` = `84a683ee2c5d008c`，而真值是 `sha16("siliconflow\|Qwen/Qwen3-Embedding-4B\|1024\|openai")` = `8d49ffb87464115e` ⇒ `decideVectorRewrite` 判成 `embedding_changed`、**每次增量都全量重写向量而部署仍报成功**（台账 #292）。**现口径**：`HugeGraphBackend` / `Neo4jBackend` 各持一个 `private final EmbeddingService statusFallback`（构造器里 `new EmbeddingService(null, this.env, null, null)`），私有 `embeddingStatus()` 在注入实例为 null 时**用它按 env 现造的只读实例取真实状态**（HG 3 处 / Neo4j 2 处调用点），维度不再回落 1024。⚠ **兜底只覆盖「取状态」**：`verifyEmbeddingConsistency`（模型一致性自检）仍要求**真注入**，因为它要打模型端点；为 null 时整体跳过，但**仍然调 `store.sample(...)`**（golden 的 `storeCalls` 里有那条 `{op:'sample'}`）。宿主接了 embedding 后行为与 Node 一致 |
| Neo4j 的 Bolt → HTTP（批次 2C-2b-2b 已落地） | Node 用真 `neo4j-driver`（Bolt，`session.run` / `beginTransaction`） | 按 §2.2 既定选型改走 HTTP tx 端点，**不引 driver**，避免与宿主平台依赖冲突。接缝抽成 `Neo4jDriver` SPI，对拍口径**不比传输层**，定在「Cypher 语句逐字 + 有序 `(cypher, params)` 序列 + `progress` 事件流 + summary / closure + session/tx 生命周期计数」（I-2 段 42 例 0 diff）；传输层本身另有 21 例非 golden 自检。宿主坚持 Bolt 就注入自己的 `Neo4jDriver.Factory`（`Neo4jBackend` 六参构造器） |
| Bolt 地址 → HTTP 地址的重写（批次 2C-2b-2b） | Node 直接把 `bolt://host:7687` 交给 driver | `Neo4jHttpDriver.httpBaseUrl` 把 `bolt://` / `neo4j://`（含 `+s` / `+ssc` → `https`）重写成 `http(s)://`，端口 `7687` → `7474`（**没写端口也补 `7474`**，因为 Bolt 的缺省端口正是 7687，不补会连到 80），IPv6 字面量只换最后一个冒号后的端口，非 Bolt 端口与 `http(s)://` 原样透传，空 authority 报 `NEO4J_URL_REQUIRED`、未知协议报 `NEO4J_URL_UNSUPPORTED`。**连带影响运维口径**：SSH 隧道默认转发的 `NEO4J_SSH_FORWARD_PORT` 是 7687，走 HTTP 通道必须改成 7474（重写时打 WARNING 明说，见 `04-integration-guide.md` §7） |
| Node 的 `vectorRows` 作用域缺陷（批次 2C-2b-2b） | `neo4j-backend.js:692` 在 `if (steps.sceneMeta)` 块里引用 `vectorRows`，而那个 `const` 是在 `if (steps.vectors)` 块内解构的（该块 621 行就闭合了）。于是 `steps.vectors=false` + `prebuilt.tree` 缺席 + `steps.tree=false` 三者同时成立时必然 `ReferenceError: vectorRows is not defined` | Java 改读 `prebuilt.vectorRows`（显然的设计意图：那段注释写的是「用向量行里的 `leafRef` 反查」）。**忠实保留会让「只导树 + 只写场景元数据」这个合法组合直接崩**，且崩在一个与配置无关的变量名上。偏离已登记（§7 #132）；golden 里没有这条组合（Node 跑不出来），Java 侧由 `deploySceneMetaOnly` 等用例覆盖正常路径 |
| `deleteByCypherIds` 的导出面（批次 2C-2b-2b） | Node 里它是模块内私有函数，**不在** `module.exports` 里 | Java 侧做成 `public`：`ServerBaselineReader` 之外的运维路径（宿主想按 `cypherId` 精确删一批顶点）没有别的入口，且它与 `preClean` 是同一族能力。因此 `Neo4jBackendTest.exportKeys` 的反射推导只扫 **public static 常量**（12 个，含 `PRE_CLEAN_BATCH_SIZE`），函数导出面仍按 Node 的 9 项显式登记——两边都不会因为多了这个方法而对不上 golden |
| `summary.counts.edgeProps` 恒不生效 | Node 在 `summary.counts` 还没赋值时就写了 `if (summary.counts) summary.counts.edgeProps = expectedEdgeProps;` → 条件恒假 | **忠实保留**（Java 用 `JsonValues.truthy(summary.get("counts"))` 复刻）。这是 Node 的缺陷而不是契约，「修好」会让 golden 对不上（§7 #110） |
| SSH 隧道的传输层（批次 2C-2c） | Node 用 `ssh2` 的 `Client` + `net.createServer().listen()` 在进程内搭本地端口转发 | Java 抽成 `server/spi/SshTunnelTransport`（三方法刻意一一对应 Node 的三次 socket 操作），默认实现 `server/adapter/MinaSshTunnelTransport` 用 **Apache MINA SSHD 2.13.2**（不用 JSch：授权与 API 稳定性）。**七步状态机留在 `SshTunnels` 里逐字对拍，传输层本身不对拍**（沙箱禁 socket，Node 侧同样只能靠假模块）；对拍口径定在「传给 `ssh2` 的 `connectCfg`」↔「传给 SPI 的 `SshTunnelSpec`」的逐字段一致（`03-parity-testing.md` §7 #131） |
| 宿主没引 `sshd-core`（批次 2C-2c） | Node 侧**不存在**这个状态——`ssh2` 是 `dependencies` 里的硬依赖 | `SshTunnelConfiguration` 整体退避（`@ConditionalOnClass`），`SshTunnels` 拿到 null transport，`ensure` 抛 `IllegalStateException`，文案写明「未找到 `SshTunnelTransport` 实现…请改配直连地址 `<directKey>`」并由路由层收成 502 `ORG_GRAPH_DEPLOY_*_TUNNEL_FAILED`。**不静默降级**；配了直连 URL 时整条路径不碰 transport（§7 #130） |
| `NEO4J_SSH_DEBUG` 的类型（批次 2C-2c） | Node 是 `process.env.NEO4J_SSH_DEBUG === 'true' ? fn : undefined`——**严格字符串相等** | `GraphBuilderProperties.Deploy.SshTunnel.debug` 刻意用 **String** 而不是 boolean 承接：Spring 的宽松绑定会把 `yes` / `on` / `1` 也当成 true，那样 `"yes"` 就会误开协议级调试日志。只有 Neo4j 通道有这个开关，另两个通道的 `Descriptor.debugEnvKey()` 是 null（§7 #124） |
| ~~Neo4j 的服务器基线回读~~（**批次 2C-2c 的缺口，2C-2b-2b 已补齐**） | Node 的 `readServerBaseline('remote', …)` 调 `neo4j-backend.readGraphState` 真读出基线 | 当时 `readGraphState` 尚未移植，`readNeo4j` 抛 `UnsupportedOperationException` 并被两个调用方 catch 成「无基线」——**可观察等价性有据可查**：golden 的 `previewRemoteBaselineFails`（读失败）与 `previewRemoteBaselineEmpty`（读到空）两条响应逐字节相同。2C-2b-2b 已把 `readGraphState` 落地、`readNeo4j` 换成真读，那条 `defer` 已撤销并**真跑通**（还原出的基线文档与 `hg-remote` 通道逐字节相同，两条通道共用 `documentFromHugeGraph`）。golden 的键名 `previewRemoteBaselineOk_DEFERRED_2C2b2b` **沿用不改**：改名会动 golden 字节与 md5，只作为历史痕迹保留（§7 #120） |
| `Promise.all` 的求值时机（批次 2C-2c） | `readServerBaseline` 的四个读请求写在数组字面量里，在 `Promise.all` 之前就**全部发起**了——即便第一个就失败，四次 Gremlin 也已经打到服务器上 | Java 没有可借的并发语义，改成「按源码顺序依次全部发起、记住第一个失败、最后再抛」。这不是洁癖：少打三条查询会让「连接失败」与「库为空」在服务端日志上无法区分（§7 #121） |
| `undefined` 的键会被 `JSON.stringify` 丢掉（批次 2C-2c） | `createHugeGraphClient` 的六个入参里**只有 `url` 没有 `\|\| ''` 兜底**，环境变量没配时它是 `undefined`，那条记录**没有 `url` 键** | Java 侧值为 null / 空时**不放这个键**（其余五个键都有兜底，恒在）。注意 `""` 与 `undefined` 在 JS 里不是一回事（前者会被保留），而 Spring 把「未配置」绑定成空串，所以这里把空串也当作 Java 世界的 `undefined`（§7 #122） |
| `runDeployJob` 丢弃两个键（批次 2C-2c） | Node 的 `runDeployJob` 组装 `deployGraph` 入参时**漏了** `baseMaterialsByTarget` 与 `baseSources` | **忠实保留**：路由层算出来的服务器基线素材与「基线来源」标记传不进编排层。golden 的 `droppedKeys` 字段专门钉住它。修好会让增量部署与 Node 分叉，那是独立的行为变更（§7 #127） |
| 审计时间戳不可注入（批次 2C-2c） | Node 的 `appendAudit` 直接用 `Date.now()` | Java 的 `Timestamps.now()` 同样不可注入，只有编排器的时钟能注入。对拍夹具因此必须**按注入时钟把 `audit.at` 复原**之后才能逐字节比对 manifest（§7 #123） |
| `DEFAULTS` 被 `deepMerge` 写脏（批次 3A） | Node 的 `config.js` 用 `Object.assign({}, base)` **浅拷贝**：传入配置里没有 `endpoint` 键时 `merged.endpoint === DEFAULTS.endpoint`（同一引用），紧接着 `normalize` 往它写 `protocol/hostname/port/pathname/origin` 就把**模块级 `DEFAULTS` 改脏了**（`chat.reason` 同理）。golden 是在跑完 30 个用例之后采的，于是 `config.defaultsShape` 记到了那 5 个派生键 | Java 的 `defaults()` 每次新建整棵树，**无共享可变状态**，派生键只出现在归一化结果里。已按台账 #104 手法双向登记（`OfflineModelConfigGoldenTest.defaultsShape`）：断言 golden 带泄漏键、断言 Java 不带、再断言去掉泄漏键后所有真实默认值逐字相同。**不在 Java 里复刻这个 bug**——它是 Node 侧的全局状态污染，会让「第二个使用方的默认值取决于第一个使用方传了什么」 |
| 离线 `postForm` 不设 `Content-Length`（批次 3A） | Node 的 `transport.postForm` 显式 `headers['Content-Length'] = Buffer.byteLength(formBody)`，因为 `http.request` 不会自动补 | Java 交给 `JdkHttpTransport` 的 `BodyPublishers.ofString` 自己算，`OfflineTransport.postForm` 的 header 表里**只有配置里那三个**（`MBC-User-Agent` / `UserToken` / `Content-Type`）。对拍语料的替身 poster 两侧都不含它（E/F/G 段逐字相同）；只有 I 段 `callOfflineGoesThroughEnvelope` 走真实 `postForm` 时 Node 会补、Java 不补，已按 #104 双向登记。**公网那条相反**：`RoutedLlmClient` **显式设置** `Content-Length`（Node 的 `https.request` 也是显式设的，golden 录到了，值是数字） |
| `choices` 整段缺失时的行为（批次 3A） | Node 的 `json.choices[0].message.content` 直接踩 V8 的 `TypeError: Cannot read properties of undefined (reading '0')` | Java 按本仓读路径口径（`isArray ? size : 0`）当**空正文**返回，与既有 `OpenAiCompatibleLlmClient` 一致。已按 #104 双向登记：既钉住 golden 里的 V8 原文，也钉住 Java 返回空串，同时逐字对齐真正有契约意义的 `requests`。**不**在 Java 里硬写 V8 文案，也不为这一例新造 `JsTypeError` |
| 信号量的交错顺序不对拍（批次 3A） | Node 的 `createLimiter(limit).run(task)` 是异步的，`start/end` 的交错完全由单线程微任务调度决定（`limit=0` 时恒为 `start1,start2,start3,end1,end2,end3`） | Java 的 `HttpTransport.exchange` 是**同步阻塞**的，逐任务跑必然得到 `start1,end1,start2,end2,…`。两者都满足限流的真正契约，所以 golden 只记 `{maxInFlight, completions, results}` 三项；FIFO 公平性由 `Semaphore(fair=true)` 保证，另用真线程在非 golden 测试里钉（`OfflineTransportGoldenTest.fairSemaphoreServesWaitersInOrder`） |
| 日志一律不进 golden（批次 3A，本仓既有约定的再次适用） | Node 侧 `console.warn` / `console.log` 有六处：`MODEL_MODE` 非法值（warn-once）、配置无效（每次装载都打）、embedding 顺序回落（warn-once）、`OFFLINE_MODEL_DEBUG` 的成功路径诊断 | 生成器用 `withWarnings` 把它们**全部静音**，Java 侧走 JDK `System.Logger`。按本仓约定日志不算契约，**有契约意义的告警必须以返回值暴露**（对照 `EmbeddingService.configWarning()`）。`debugSwitchDoesNotChangeResult` 两段（chat / embedding）钉的正是「开了 debug 也不改变结果与调用次数」 |
| 不拆 `OfflineChatLlmClient`（批次 3A） | Node 的 `callLLMJson` 是**一个函数里一个 `isOfflineChat()` 分支** | Java 同样收在 `RoutedLlmClient` 一个类里。拆成两个 `LlmClient` 实现等于同一条契约两处维护，早晚会在默认值或错误码上分叉。代价是这个类里有两段风格不同的出站代码——用注释划清，不用类型划清 |
| 离线配置的 classpath 回落**只认内置路径**（批次 3A-2） | Node 的三级来源是代码里写死的顺序：`OFFLINE_MODEL_CONFIG_JSON` → `OFFLINE_MODEL_CONFIG` 指向的文件 → `BUILTIN_CONFIG_PATH`（`path.join(__dirname,'..','..','config','offline-model.json')`）。第三级是**常量**，与第二级不可能撞车 | Java 侧第二级与第三级在 `OfflineConfigStore.load(path)` 这一层**都只是一个路径字符串**，接口分不清调用方给的是哪一个。`ClasspathOfflineConfigStore` 因此靠构造时传入的 `builtinPath` 逐字比对：**只有等于内置路径才回落 classpath**。宿主显式配的 `OFFLINE_MODEL_CONFIG` 读不到时**原样透传**文件系统那条错误——悄悄换成 jar 里的默认端点会让 ConfigMap 挂载失败完全不可见：服务看起来「离线通道正常」，实际连的是仓库里那份内置网关（§7 #144） |
| JS 的宽空白集（批次 3B-1，台账 #148） | JS 的 `\s` 与 `String.prototype.trim()` 认 U+00A0 / U+1680 / U+2000–U+200A / U+2028 / U+2029 / U+202F / U+205F / U+3000 / U+FEFF，Java 的 `\s` 与 `String.trim()` **都不认**（U+200B 两侧都不算空白） | `GraphQualityTools` 自建 `JS_SPACE` 常量 + `jsTrim()`，并用它拼尾标点剥离与连续空白折叠的正则。不做这层就会**静默分叉**：带不换行空格的节点名两侧归一出不同结果（该合并的不合并），值为 `"待补充\u00a0"` 时一侧判占位、一侧判有值。已实测反向验证（`jsTrim` 换回 `String.trim()` 后 `GraphQualityToolsPlaceholderTest` 立刻 2 红：断言 + 覆盖守卫） |
| `JSON.parse` 的严格性（批次 3B-1，台账 #149） | Jackson 默认 `FAIL_ON_TRAILING_TOKENS=false`，读完第一个合法值就停；JS 的 `JSON.parse` 要求**整串恰好是一个值** | `parseFillResponse` 用专用 `ObjectReader`（`STRICT_JSON`）打开该 feature。`parseFillResponse` 的「大括号切片兜底」正是靠这次**失败**才触发，放宽就会走错分支：带解释文字的回包在 Node 侧一个 fill 都不采纳、在宽松模式下会被整套写进草稿（`/fill-gaps` 是**写路径**）。已实测反向验证（关掉该 feature 后 `GraphQualityToolsFillTest` 立刻 2 红） |
| 三条 `null` 用例的容忍度（批次 3B-1，台账 #150 ③） | Node 的 `collectFillGaps` / `applyFills` / `resolveDuplicateNodes` 遇到列表里的 `null` 元素或 `null` 文档直接抛 V8 的 `TypeError` | Java 按本仓读路径口径**不崩**（`JsonValues` 的 null 安全取值）。按 #104 的手法**双向登记**：golden 用 `capture()` 如实记下 `{name, message}`，Java 侧断言「Node 崩 / Java 给出确定结果」两条并列。判据是 §7 表尾那条——**照抄会不会让一个合法输入直接崩** |
| `CONTENT_CACHE`（WeakMap）不复刻（批次 3B-2，台账 #158 ①） | Node 的 `buildContentIndex` 用模块级 `WeakMap` 把 `document → index` 缓存起来（反推源表约 40ms/次），命中条件是 `!opts.model \|\| cached.model === opts.model` | Java **不缓存**：index 是 `(document, model)` 的纯函数，缓存只影响性能；而两个调用方（`GraphAuditService` 与 `PartitionedAudit`）本来就**只建一次并显式传递**，缓存收益为零。`ContentIndex` 的 javadoc 已写明这条偏离 |
| `modelSource:'none'` 在 Java 不可达（批次 3B-2，台账 #158 ②） | Node 的 `try { sourceModel.fromGraphDocument(document) } catch { modelSource='none' }` 只能靠「访问 `document.edges` 就抛」的**敌意对象**触发（golden `contentIndex.noneModelHostileEdges`） | Jackson 的 `JsonNode` 造不出 getter 抛异常的对象，Java 恒为 `'derived'`。**分支保留不删**（删了就是按不可达裁剪语义），测试 `GraphAuditContentIndexTest.noneModelSourceIsUnreachableInJava` 按 #104 **双向登记**：断言 golden 是 `none`、Java 同形状文档是 `derived` |
| `otherEndpoint` 的比较口径（批次 3B-2） | Node 是 `e.source === id` **严格相等**；Java 把两端都过 `JsonValues.jsString`（等价于 `String()`）后比较 | 只有「节点 id 是数字、边端点是同值字符串」这种**混合类型**才会分叉，而真实文档与 `X6GraphTemplateValidator` 的 id 校验都不允许这种组合。选 `String()` 归一是为了让 `Map<String,…>` 能当索引用（Java 没有 JS 那种「键自动字符串化」的对象） |
| `Object.keys` 与 `JSON.stringify` 的 `undefined` 键（批次 3B-2，台账 #153） | `AssetRules` 派生的字段对象在 Node 是字面量 `{key, label, type: f.type, required, options}`，五个键**恒被声明**；模板没写 `type` 时值是 `undefined` ⇒ `Object.keys` 看得见、`JSON.stringify` 丢掉 | golden 钉的是 `Object.keys` 那一侧（`assetRules.entityFieldKeysFull`），Java 只有 Jackson 的形状。两个口径**各自对拍**：`GraphAuditLimitsTest.fieldKeyLists` 按 Node 声明序把 `type` **插回第 3 位**再比。同类问题的判据是「**JS 有而 Java 没有的状态**一律保留分支 + 双向登记」 |
| `concatQuirkDoc` 夹具怪癖（批次 3B-2，台账 #154） | 生成器写的是 `chain(20).nodes.concat(chain(15, 'm'))`——第二个实参**不是数组**，`Array.prototype.concat` 不展开它，于是 nodes 末项是**整份文档对象**（没有 `id`） | **刻意保留**：它是唯一能让 `partitionGraph` 的「悬挂端点 → return」分支真正走到的输入（其余场景该分支被 BFS 崩溃挡在前面，是死代码）。`GraphAuditGolden.concatQuirkDoc(...)` 在 Java 侧复刻同一份怪文档；`partitionFull` 的 `rawId(item)` 把 id 缺失（JS 的 `undefined`）折成 JSON `null`，所以 `partition.twoMediumComponents` 的第 2 批 nodeIds 是 `[null]` |
| `onProgress` 确定、`onBatch` 不确定（批次 3B-2，台账 #159） | `runPartitionedAudit` 里 `completed++` 与进度字符串拼接之间**没有 `await`**，所以 `onProgress` 的序列是确定的；而 `onBatch` 的调用点在各批次自己的微任务里，次序依赖调度 | golden 把 `onBatch` **按 batchNo 排序后**记录、`onProgress` **原序**记录。Java 侧注入 `Runnable::run` 的 executor 复现同一序列，前提是「分批并行审查中」必须在**提交任务之前**发出（反向验证 M3：挪到汇总层前 → 8 红）。`PartitionedAudit.Options` 同时暴露 `sleeper` 与 `executor`，因为**两个都是编排语义的一部分** |
| V8 的整数键序（批次 3B-2，台账 #160） | `uttOwner` / `descOwner` / `firstWords` / `buckets` / `byType` / `typeDist` / `funcIdOf` / `indexRecord` 的 `content`+`hasContent` 都可能是**纯数字键**，V8 会提前并按升序排 | 一律走既有的 `JsonValues.jsObjectKeys`（§4.4）。golden 为此**专钉 8 条**（`numericAliasOwnerOrder` / `numericDescOwnerOrder` / `monotoneNumericFirstWord` / `funcIdOfNumericNodeIds` / `numericEdgeTypeOrder` / `globalNumericTypeOrder`（实测 `一、类型分布：2 ×1，10 ×1，zz ×2`）/ `partition.numericNodeIds` / `lines.numericNodeIds`）。**新增任何按 id / type 建映射的地方都要过这个函数** |
| `parseAuditResponse` 的非字符串输入（批次 3B-2，台账 #161） | Node 靠 `String(text \|\| '')` 归一：`12345` → `"12345"`、`{…}` → `"[object Object]"`、`[{…}]` → **同样是** `"[object Object]"`（不是 `""`） | Java 签名只收 `String`（放宽成 `JsonNode` 就要在 core 里重写一遍 JS 的 `ToString`，成本远大于收益），测试传**等价字面量** `"12345"` / `"[object Object]"` / `"[object Object]"`，夹具注释写明原始输入类型。K 段其余 34 例是真实字符串输入 |
| 模型 `opts` 的双向登记（批次 3B-2，同 #140 / 3B-1 的口径） | Node 的 `callLLMJson(prompt, system)` 不传第三个参数，golden 记 `opts: null` | Java 显式传 `LlmClient.Options.defaults()`（8192 / 0.2 / 300s）。`GraphAuditRoutes.assertSystemPromptSet` 把两者判为**等价**——在 `LlmClient` SPI 上「不传」与「传默认值」是同一件事。routes golden 的 `llmOpts` 因此只有 `["null"]` 一项（⚠ `GraphAuditRoutes` 与 routes golden 已随 `/audit` 下线删除，本行仅作历史口径保留） |
| `promptRecord` 的 150 行门槛（批次 3B-2，对拍口径而非代码差异） | 分治路径的 prompt 动辄上千行，全文入 golden 会让文件膨胀到没法 review | prompt 行数 ≤ **150** 存全文 `{lines, full}`，否则只存 `{lines, head: 前 20 行, tail: 后 5 行}`。行数变化会先在 diff 里露头，再去比头尾。两侧用同一个常量（生成器 `PROMPT_FULL_LIMIT` / `GraphAuditRoutes.PROMPT_FULL_LIMIT`；后者已随 `/audit` 下线删除） |
| 照抄 Node 的「大图 + 悬挂边 → 500」（批次 3B-2，台账 #152） | `partitionGraph` 的边分派处写着 `if (si === undefined \|\| ti === undefined) return; // 悬挂端点由 schema 校验器负责`，但连通片 BFS **先一步**执行 `adj['ghost'].forEach(...)` 抛 `TypeError` ⇒ 那句守卫是**死代码** | **照抄不修**（修掉会让灰度期的 A/B 对比出现「同一份文档 Node 500、Java 200」的假差异）。golden 双向登记：core `partition.danglingEdgeThrows` 记 `{throws:{name:"TypeError"}}`、routes `auditPartitionedDanglingEdge` 记 **500 `ORG_GRAPH_ERROR`**（message 用 `{scrubMessage:true}` 折成哨兵 `"<internal>"`）。Java 侧 `adj.get(id)` 返回 null → NPE，由 `GlobalExceptionHandler.java:63` 的 `@ExceptionHandler(Exception.class)` 映射到同一出口；小图路径不受影响，由 `partition.danglingEdgeDeterministicSurvives` 钉住 |
| `/generate` 的响应外壳（批次 3C-2） | Node 用 `sendJson(res, 200, {success, document, validation})` 直接出门，**不套** `{success,data}`；且 `success` 是**校验结论**——产物不合法时仍 **200** 且 `success:false` | `Api.java` 的**第二个例外**（另一个是 `/healthz`），由 `GenerateService` 自己拼外壳，控制器原样返回。**网关不能按 `success` 判活**，只能按 HTTP 状态码（已写进 `02-api-contract.md` §6 与 `04-integration-guide.md` §6.3） |
| `/generate` 的 `maxTokens`（批次 3C-2，台账 #168） | Node 是 `{maxTokens: body.maxTokens \|\| 8000}`，把请求体里的**原值**一路透传进 HTTP 载荷：`"999"` 发字符串、`1234.7` 发小数、`-5` 发负数 | `LlmClient.Options` 只有 `int maxTokens`，于是按「JS 真值 → `Number()` → int 截断」折算，非有限值回落 8000、非正数再由 `maxTokensOr` 回落 8192。**整数额度（8000 / 1234）两侧完全一致**，所以这条折算不会掩盖服务层回归；分叉只发生在客户端本来就在乱传的时候。golden 的 `llmOpts` 去重集两侧按同一口径折算后比对 |
| 模型回复非字符串（批次 3C-2，台账 #169） | Node 的 `extractJsonText(text)` 对数字回复抛 `text.trim is not a function`（TypeError） | `OrgDocumentGenerator.LlmCall` 的返回类型是 `String`，**这种情况在 Java 的类型系统里不存在**（编译期就挡掉了）。golden 的 `nonStringReply` 用例 Java 侧只断言「`replyType != "string"` 且 Node 记了 `ok:false`」，**不复刻** TypeError |
| `/generate` 的大整数（批次 3C-2，台账 #170，#164 的新站点） | Node 的 `JSON.parse` 把 `12345678901234567890` 折成 double `12345678901234567000` | Jackson 保 `BigInteger` 全精度 ⇒ 文档里的数字**字面量不同**。按 #158② / #164 的既定口径**照抄不修**（改成折 double 会让 Java 侧丢精度、且与其它端点不一致），golden 比对时 Java 侧用一份全精度期望串、并额外断言 golden 里含 Node 那个折损值 |
| 数组回复的 `wire` 与 `effective`（批次 3C-2，台账 #171） | 模型回 `[1,2]` 时，七键骨架挂在数组上是**隐藏属性**，`JSON.stringify` 看不见 ⇒ 响应 `document` 是 `[1,2]`，而 `validateDocument` / `validateGraph` 读到的是刚补齐的空 `nodes`/`edges` ⇒ 资产校验反而**通过** | `OrgDocumentGenerator.GeneratedDocument(wire, effective)` 显式表达这一对：响应写 `wire`、校验跑 `effective`。**不做「统一成一个对象」的简化**——那会让「模型回了个数组」这条错误输入静默变成一张空图的合法产物 |
| `Json.parseStrict`（批次 3C-2） | Node 的 `JSON.parse` 对空串与尾随内容都抛 | Jackson 的 `readTree` 两处都更宽松（空串 → `MissingNode`、`{"a":1} {"b":2}` → 只读第一个）⇒ 新增 `Json.parseStrict` 把两处都堵掉。**只在 `OrgDocumentGenerator.parseReply` 用**，其余读盘路径仍是 `Json.read`（宽松度对文件内容无害，且改了会动既有对拍） |
| `jsTrim` 在 `/generate` 上的等价变异（批次 3C-2，反向验证记录） | — | 把 `JsonValues.jsTrim` 换成 `String.trim()` 在本批 golden 上**仍绿**：56 条回复全是 ASCII 空白。判据是「宽空白集契约由 `GraphQualityToolsPlaceholderTest` 单独钉住（#148）」，不是本批的盲区。已在 `03-parity-testing.md` §3.19 末表登记为等价变异 |
| 进度表的 `undefined` 键（批次 3D-1a，台账 #172） | `setExtractProgress(jobId, undefined, 5, …)` 之后，Node 的 `Object.keys(progress)` 是 **4 项**（`completed` 键在、值是 `undefined`），而 `JSON.stringify(progress)` 只有 **2 键** | Jackson 的 `ObjectNode` **表达不出「值为 undefined 的键」** ⇒ 键不存在。比对走**双轨**：`result`（序列化串）逐字全比（这一侧两侧真的一致），`keys` 用**显式剔除表** `UNDEFINED_KEYS` 剔掉后再比顺序——**剔除表本身也是断言**（Node 哪天修了这怪癖，golden 的 `keys` 变短就会红） |
| 断点缓存的 `undefined` 赋值（批次 3D-1a，台账 #173） | Node 的 `Object.assign` 在值为 `undefined` 时**把目标上已有的同名键删掉**（不是保持原值）⇒ prev 的 `total:7` 会**整个消失** | `ExtractCacheStore.assignUnlessUndefined` 用 **`remove`** 而不是 `skip`。⚠ 与 `GenerateService` 那两处 `putUnlessUndefined`（#168 邻域）**方向相反**：那边只管「新键不出现」，这边还要管「已有键被抹掉」。两处的分叉面**都只在 `Object.keys`**，序列化后一致 ⇒ 两侧都用「先比序列化串、再单独比键列表」的双轨口径 |
| `prune` 的 `/\.json$/`（批次 3D-1a，台账 #174） | JS 的 `/\.json$/`（无 `m`）**只认输入末尾** | Java 的 `$` 还认「**末尾换行之前**」⇒ 必须写 **`\.json\z`**（否则名为 `stale.json\n` 的文件会被 Java 当成缓存删掉、Node 不会）。⚠ 与 §3.18 那条「`^…$` 与 `\A…\z` 在 `Matcher.matches()` 下等价」是**一对镜像**：同一个正则差异在 `matches()` 下等价、在 `find()` 下**不等价**——判据是「先看用哪个匹配方法」，不能凭上次的结论类推 |
| 非对象 `docs` 桶（批次 3D-1a，台账 #175） | `routes/org-graph.js` 是 `'use strict'` ⇒ `checkpoint.docs[docId]=…` 遇到字符串 / 数字抛 `TypeError: Cannot create property … on string` → **500** | Java 侧对应 `ClassCastException` → **500**，**状态码与错误码都相同**（`ORG_GRAPH_ERROR`），只有 message 不同（V8 文案不是契约，golden 折成 `<internal>`）。按 **#166** 的既定口径**照抄、不预先校验**——加「非对象就回 400」这类守卫会造成两侧状态码分叉 |
| JS 宽空白集的 `jsText`（批次 3D-1b，台账 #177） | `String(v).trim()` 剥的是 ECMA-262 的 WhiteSpace + LineTerminator（含 `U+00A0` / `U+2028` / `U+2029` / `U+FEFF` / `U+3000`），且 `String({})` 是 `"[object Object]"`、`String([1,2])` 是 `"1,2"` | `JsonValues.jsText` 原先写成 `jsString(v).trim()`——`String.trim()` 只吃 `<= U+0020`，而 `asText` 对对象 / 数组一律返回 `""` ⇒ 脏数据（功能ID 尾部带 BOM、单元格是对象）在两侧走出**不同的 `rowStatus`**、并让 `generatedFuncId` / `document_id` 的哈希分叉。改走 `jsTrim(jsString(v))`，`SourceModel.text` 同步改走 `jsText`。**与 #148 是同一条口径的两个站点** |
| `derived` 的 `Object.assign` 落键序（批次 3D-1b，台账 #178） | `normalizeDerived` 是「先铺 `sceneType` / `relationMeta` / `capabilityMeta` 三个默认键，再用源字段 `set` 覆盖」⇒ **源字段的位置不变**，最后就地把非对象值重置成 `{}` | Java 原先按「有就用、没有才补」写，源字段缺失时三默认键的**键位跑到最后** ⇒ `stableStringify` 出来的串不同 ⇒ `digest` / `canonicalDigest` 分叉。改成显式 `DERIVED_KEYS` 列表 + 三段式（铺默认 → 覆盖 → 就地重置） |
| `normalize` 的 `pending` 口径（批次 3D-1b，台账 #179，**本轮最有价值**） | Node **不给已存在的 pending 补 `schema` / `batchId`**（只在假值时回落成 `{schema:1,batchId:'',items:[]}` 三键字面量）；且 `typeof [] === 'object'` + `[]` 为真值 ⇒ **数组整体透传**（随后那行 `pending.items = []` 挂的是数组上的**命名属性**，`JSON.stringify` 直接忽略） | `normalizePending` 原先无条件补两个键、且把数组当假值 ⇒ `pendingDigest = sha256(stableStringify(pending))` 分叉，而 `review-apply` 用 `pendingDigest` / `canonicalDigest` 判 `sourceChanged` ⇒ **会把已应用的审核项重跑一遍冲突检测**（用户看到「明明应用过了又说源变了」）。⚠ 这条**不在任何已交付端点的路径上**，是被「给 `normalize` 本体补一段 golden」照出来的。`pendingDigest` 的回落判定同步改成 JS `\|\|` 真值口径，且**回落字面量没有 `batchId`**（与 `normalize` 那个三键回落不同） |
| 字符串取下标 + 9 位规范下标（批次 3D-1b，台账 #183） | `remaining[j]` 的 `j` 必须是**规范数组下标**字符串（`^(?:0\|[1-9][0-9]*)$`）才取得到字符，且 `readCell` 用 `String(x)[idx]` 取下标 | Java 侧 `canonicalIndex` 用同一正则**并且只放行 <= 9 位**（Node 的 `arr[1e10]` 也是 `undefined`，但 `String(x)[1e10]` 同样是 `undefined` ⇒ 两侧一致）。⚠ 首版把上限定成 10 位时反向验证**跑绿**，是 golden 缺 `rowScalarWithHugeIndexColumn`（`columns.idColumn:'9999999999'`）这一例 |
| `matches()` 不能换成 `find()`（批次 3D-1b，台账 #184） | JS 的 `ID_FORMAT` 用 `$`（无 `m` 标志）**只认字符串末尾** | Java 默认模式下 `$` 还认「**末尾的最后一个行终止符之前**」，行终止符集含 `U+0085`(NEL) / `U+2028` / `U+2029` ⇒ `'ABC\u0085'` 在 `matches()` 下判**非法**（与 Node 一致），换成 `find()` 会判**合法** ⇒ 该行从 `invalid_id` 变成 `valid`。**与 #174 是一对镜像**：#174 是「`find()` 下 `$` 不等价 ⇒ 写 `\z`」，本条是「`matches()` 下 `$` 也会因 NEL 不等价 ⇒ 别换成 `find()`」 |
| `e.name.length > existE.name`（批次 3D-2a，台账 #186） | 左边是**数字**、右边是**字符串** ⇒ JS 把右边 `ToNumber` 成 `NaN` ⇒ 比较**恒为假**；紧挨着的注释「保留更长的名称作为规范名」**从没生效过** | **照抄成恒假分支**（不删，理由同 #181 / #182）。唯一能让它为真的形状是既有实体名恰好是**纯数字串**（`'0004'` → `4`），golden 用 `fuzzyMergeKeepsShorterExistingName` + `numericExistingNameEnablesLengthCompare` 把两个方向都钉住 |
| 普通对象字面量的**原型链 12 键**（批次 3D-2a，台账 #187） | `GraphExtractor` 里 18 张索引表都是 `var x = {}`，且**大量位置直接 `x[key]` 读**（无 `hasOwnProperty` 守卫）⇒ 名字归一成 `toString` / `constructor` 这类键时读到**继承来的函数**：真值（不登记）又永不等于任何字符串（`indexOf(fn) === -1`）⇒ Node 把边当**非法组合丢弃** | Java 的 `HashMap` 没有原型链、读到 `null` ⇒ **原样保留**，方向是「**Java 更宽松**」。**刻意不模拟**（抽取对象是中文菜单功能名，撞上这 12 个 ASCII 标识符的概率为零；模拟要在 18 张表上逐处加分支）。口径同 #176。⚠ 唯一**有**守卫的是 `_matchType` 的精确命中，golden `matchTypePrototypeKeyNotOwn` 钉住 |
| `confidence` 的 **NaN → `null`**（批次 3D-2a，台账 #188） | `Math.min(1, Math.max(0, e.confidence \|\| 0.7))` 遇到 `'abc'` 时 `\|\|` 取到 `'abc'` ⇒ 结果是 **NaN** ⇒ `JSON.stringify` 写成 `null`、落盘的文档里也真是 `"confidence": null` | Java 照抄 NaN（`jsNum` 返回 `Double.NaN`、`clamp01` **不吞** NaN），但**比对必须走 `Json.stringify`**——`Json.write` 会写成 `"NaN"`。#164 / #170 的第三个站点 |
| **两套关系去重键序**（批次 3D-2a，台账 #189） | `_detectAndResolveConflicts` 是 `src::tgt::type`（全小写），`_discoverCrossChunkRelations` 是 `src::type::tgt` | 两套都照抄、**不统一**（统一会让跨块补抽的去重范围悄悄变大）。⚠ 单看 `detectAndResolveConflicts` 这一段，键序换位是**等价变异**（碰撞集同构，反向验证 `E4` 实测绿）；能分辨两套口径的只有 3D-2b 的 `_discoverCrossChunkRelations` |
| `allowHasChild` 的 `!(length > 0)`（批次 3D-2a，台账 #190） | Node 写 `!hcDef.source_types \|\| !hcDef.source_types.length`：`source_types` **不是数组**时 `.length` 是 `undefined` ⇒ 走「放行」支路 | `jsLength` 对非字符串 / 非数组返回 **NaN**，而 `NaN == 0` 为假 ⇒ 必须写 `!(jsLength(x) > 0d)` 才能把 NaN 归到放行侧；照字面写 `length == 0` 会把补边无理由拦掉 |
| `_repairMojibakeNames` ① 的 `split('>')` **不滤空段**（批次 3D-2a，台账 #191） | 本类其它三处切法都做 `filter(Boolean)`，只有这一处不做 ⇒ `'手机银行>'` 的末段是**空串** ⇒ `tail` 为假 ⇒ 落到 ② 的通配匹配 | 保留第四种切法 `splitGt`（不滤空）。若「顺手统一」加上 `filter(Boolean)`，① 会直接命中 ⇒ **两条恢复路径的优先级翻转** |
| `pathRe` 的**尾先行断言**（批次 3D-2a，台账 #192） | `/(?:^\|[\n,])([^<>"\n,]{1,20}(?:>[^<>"\n,]{1,20}){1,7})(?=[\n,])/g`：尾部是 `(?=[\n,])` ⇒ **最后一行若无尾换行则整条路径不参与索引**；且每段 ≤20 字符、最多 8 段 | 照抄（三处共用：`fillFieldsFromPaths` / `attachOrphansFromPaths` / `dropRedundantAncestorEdges`）。golden `fillLastLineWithoutTrailingNewlineNotMatched` / `fillPathNeedsTrailingBoundary` 正面钉住；这条也是本轮 **12 处 golden 空测**里最隐蔽的一处 |
| 围栏正则的 `\s*` 用 Java 窄集（批次 3D-2a，台账 #193） | ```` ```json ```` 围栏里的 `\s*` 少剥 JS 宽空白集的那几个字符 | **等价**：紧跟其后的 `group(1)` 一定被 `jsTrim` 一次，而 `jsTrim` 的字符集就是 JS 的 `\s`。登记为等价变异（`EQ3` 实测绿），与 `GraphQualityTools.FENCED_JSON` 保持同一写法 |
| `attachOrphansFromPaths` 的 `entity != rootEntity`（批次 3D-2a，台账 #194） | 这是一道**死守卫**：`rootEntity` 只在 `type == "ROOT"` 的实体里选，而同一分支上已经有 `!"ROOT".equals(orEmpty(entity.get("type")))` ⇒ 走到这一行的 `entity` 必然不是 `rootEntity` | **照抄**（不删，理由同 #181 / #182），并登记为**等价变异** `X2`（反向验证去掉它产物不变，实测绿） |
| `dropRedundantAncestorEdges` 的 `nodeByName`（批次 3D-2a，台账 #195） | 键**就是** `jsStr(entity.get("name"))`，而唯一的读法是 `jsStr(parentNode.get("name"))` ⇒ 「同名实体」在这张表里名字必然相同，`putIfAbsent`（首个胜出）与 `put`（末个胜出）**不可分辨** | 保持 Node 的 `putIfAbsent`，并登记为**等价变异** `X4`。⚠ 等价性来自「只按键读值」：一旦后续批次改成读 `type` / `fields.menu`，这条等价性**立刻失效**（javadoc 已写明） |
| `GraphAudit.deterministicAudit` 的入参守卫（批次 3E-2，台账 **#211**，**已修的真实缺陷**） | Node 是 `var nodes = document.nodes \|\| []; nodes.forEach(...)` ⇒ `edges:'nope'` 这类**真值非数组**在 V8 里抛 `TypeError: edges.forEach is not a function`：`POST /audit` 变 **500**、`audit-stream` **只有 1 帧 `progress` 就断流**。Java 原先一律折成空表 ⇒ 返回 **200 + 一份看起来正常的审查结果**（「静默成功」类分叉里最坏的一种：调用方拿到的是「这份图没问题」） | 新增 `iterableOf(document, field)`：假值 → 空表（`\|\| []` 的兜底）、真值非数组 → **抛**、null 文档 → NPE（同 #104）。⚠ **与 `listOf` 并存不合并**：`needsPartitionedAudit` 只读 `.length`（`'nope'.length === 4`），Node 那边**不抛**，合并成「都抛」会多出一条 Node 没有的失败路径。看门狗两条：`GraphAuditDeterministicTest.truthyNonArrayFieldsThrowOnlyInDeterministicAudit` + golden 的 `edgesNotArrayStillAudits` |
| `builder-agent/**` 的反向代理（批次 3E-2，台账 **#212**，**刻意偏离**；⚠ 台账 **#297** 起**整体移除**） | Node 的 `proxyBuilderAgent`（`routes/org-graph.js:2305`）把 `builder-agent/**` 里**除** `POST …/audit-stream` 之外的路径代理给 Python 的 graph-builder-agent，代理失败给 **503** + `{"error":"builder_agent_unavailable","message":"图谱构建 Agent 服务不可用：<err>"}` + `application/json;charset=utf-8`（**无空格**） | **不移植**（`services/builder-agent/` 在「明确不移植」清单里，宿主网关本来就直连它）。Java 侧这些路径落 `OrgGraphController` 的 `/**` 兜底 ⇒ **404** `ORG_GRAPH_ROUTE_NOT_FOUND`。⚠ **台账 #297 起对话建图整体移除**：`audit-stream` 已迁到 `POST /api/org-graph/audit-stream`，**不再需要**「精确路径 `location` 排在 `builder-agent/` 前缀之前」那条网关硬约束（`02-api-contract.md` §6 的 D2 组撤销） |
| `AssetRegistryStore.resolve` 的 `trim`（批次 3E-2 登记，台账 **#213**，**已收口**） | Node 的 `resolveAsset` **不 trim**：只有 `undefined` / `null` / `''` 三种值回落默认资产 ⇒ `asset:"   "` 原样进注册表严格查找 ⇒ **404**（`audit-stream` 上是**零帧**）。Java 的 `resolve` 会 `assetId.trim().isEmpty()` ⇒ 回落 `defaultAssetId()` ⇒ **审的是默认资产**（不是调用方指定的那个） | 与 `POST /audit` **同源**、非本批引入 ⇒ 本轮**刻意不改**（改法只能在共享的 `resolve` 上去掉 trim，会动到十几个端点的既有 golden）。**⇒ 遗留收口轮已修**：共享的 `resolve` 去掉两处 `trim`（只有 `null` / `''` 回落默认资产，404 文案保留**原样**空白，与 Node 的 `'图谱资产不存在：' + assetId` 逐字相同），两侧对齐；特征测试升级为**对齐看门狗** `AuditStreamEndpointTest.blankAssetStringIsNotFoundLikeNode`（谁把 trim 加回去这条就红），另有 `OrgGraphServiceAssetTest.resolveUnknownAssetFails` 在共享层钉同一件事。⚠ 这曾是已知分叉里**唯一一条会让调用方拿到别的资产的结果**的条目，现已清零（判据见 `03-parity-testing.md` §7.22） |
| `onBatch` 门禁里的 `r.ok`（批次 3E-2，台账 **#214**，**可证明等价**） | Node 写 `if (r.ok && r.findings.length)`，但两侧的批次结果构造都保证「`ok === false` ⇒ `findings` 是空数组」（Node `results[idx] = {findings: [], ok: false, error}`、Java 的 `findings` 只在 `parsed != null` 时赋值且同时置 `settled = true`）⇒ 去掉 `ok()` **逐字节等价** | **照抄保留**（判据同 #194 / #209 / #210）：它是「失败批不推帧」这条语义的唯一显式载体，若哪天 `PartitionedAudit` 改成「失败批也带部分解析结果」，少了这一项就会把半截发现推给前端 |
| `jsLength` 的「真值非数组 → `undefined`」支（批次 3E-2，台账 **#215**，**不可观测**） | Node 的 `done.summary` 用 `(doc.edges \|\| []).length`：`edges` 是字符串时给**码元数**、是对象时给 `undefined`（`JSON.stringify` 会**丢掉整个键**）。Java 照抄了四支（返回 `null` ⇒ `doneEvent` 跳过该键），但这一支**永远走不到**——`edges` 是真值非数组时 `deterministicAudit` 先抛（#211），流在 `progress` 之后就断了 | 登记为不可观测（同 #204 / #208）。⚠ **照抄保留**：`AuditStreamEndpointTest.jsLengthMirrorsJsLengthOperator` 直接对四支逐个断言（含 `null` 那支），于是「照抄但不可观测」有红灯守着，不会被后来的重构当死代码删掉 |
| SSE 完成计数帧的位置（批次 3E-2，台账 **#216**，**对拍口径**） | Node 的重试退避是 `setTimeout(1200 * (attempt + 1))` 宏任务 ⇒ 失败批会被其余批次**超车**（golden 里 `partitionedBatchTwoFails` 的完成序是 1、3、4、2）；Java 生产走 4 线程池**同样会超车**，但对拍夹具注入的是**同步执行器**（完成序恒 1、2、3、4）⇒ 「`已完成 N/M 批`」计数帧相对 `findings` 的落点不同 | 夹具改**两级比对**：先按原序逐字比；不过则要求 golden 的这一例**确有重试**（同一 `promptSha1` 出现两次以上，从 golden 数据算出来、不写死用例名），再把计数帧从两侧同时摘出来分别按原序比。判据：**生产里这个次序本来就不确定**（取决于各批模型时延），钉死它等于钉一个计时假象；摘掉之后剩下的帧仍须逐字逐序相同。⚠ 模型调用因此也是**按 sha1 排序后比集合 + 总数**，不比原始次序 |
| 静态资源 | `web/` 已迁入本仓；`web/dist` 由 `WebStaticConfiguration` **按条件**同源托管（目录里有 `index.html` 才注册 `/**`，SPA 深链回落 index.html）；`/docs/**`（`docs-dir`，默认 `docs`）与 `/tools/**`（`tools-dir`，默认 `web/public/tools`）另各注册一条资源 handler，排在 `/**` **之前**，目录请求回落该目录的 `index.html`；`/favicon.ico` 由 `StaticExtrasController` 固定 **204**（台账 #291） | 前端默认随 fat jar 一起出（`WEB_DIST_DIR=` 置空即回到纯 API，宿主 starter 集成不加载本仓 yml ⇒ 天然关闭）；`DOCS_DIR=` / `TOOLS_DIR=` 同样可置空关掉对应托管，宿主仍可用 nginx 提供 |
| `POST /assets` 的默认模板（`graph-builder.template.default-key`，env `DEFAULT_TEMPLATE_KEY`） | Node 在 `templateKey` / `template` / `copyFrom` **三选一都缺**时给 400 `ORG_GRAPH_TEMPLATE_REQUIRED`（`routes/org-graph.js:3632`），没有「默认模板」这个概念 | Java 多一条**第四来源**：配了 `default-key` 就用它 `loadTemplateByKey`。⚠ **默认空 = 关闭**，关闭时行为与 Node 逐字一致（含错误文案，`DefaultTemplateKeyTest` 钉住）；开启即**刻意偏离**，只建议在 Node 版已下线的纯 Java 部署里用。key 拼错是 404 `TEMPLATE_NOT_FOUND`，**不静默降级** |
| 模板库的启动期播种（`BuiltinTemplateLibrary`） | Node 的模板库就是仓内 `data/graph-builder-templates/`，随仓库发布，空目录就是空表 | jar 里带一份（构建期由 `graph-builder-server/pom.xml` 从仓内 `data/graph-builder-templates/` 拷入，**不新增手维护副本**），启动时把数据目录里**缺的**同名文件补出来。幂等、**绝不覆盖**（模板会被人在数据目录里改，覆盖等于启动期静默回滚用户编辑）；扫描/写盘失败只 WARN 不阻断启动。要升级内置模板请换文件名或先删旧文件 |
| `GraphExtractor.LogSink` / `ExtractService.logSink`（上游 commit `338b6c6`） | Node 的 `console.error` 是**一个**出口，抽取内核里所有级别的日志都从它出去；Java 侧 `AppLog` 分了四个级别，而这个接缝历史上就是「`console.error` 的替身」 | **收窄成只收 error 级**，其余级别走 `AppLog` 的全局输出端。判据：`parity/dump-extract.js` 打桩的正是 `console.error`，`extract-routes-golden.json` 的 `logs` 数组里只有 error 级的行；若把 info/warn 也灌进 sink，golden 会多出几十行。⇒ `ExtractService` 的两个生产构造器 `logSink` 传 `null`（不再显式给 `STDERR`），sink 的语义由类型注释钉住 |
| SSH 隧道的转发失败日志（`MinaSshTunnelTransport`） | Node 三份隧道文件**各写一份**文案（`隧道转发失败` / `HugeGraph 隧道转发失败` / `Milvus 隧道转发失败`），且只有 neo4j 那份带 `remotePort` | Java 三通道共用一条代码路径 ⇒ 统一成**不带产品名**的文案 + `{target, remotePort, error}` **全量上下文**（模块名仍逐通道：`neo4j-tunnel` / `hugegraph-tunnel` / `milvus-tunnel`，与 Node 三份文件的 `createLogger(...)` 同名，所以「哪个通道」靠 `[module]` 段区分，不靠文案）。信息量严格多于 Node，不是丢失 |
| `SshTunnels.ensure` 的 `listen()` 之后（上游 commit `2762ce2`） | Node 在 `listen()` 成功之后还有一道 `if (lost)` 兜底，处理「监听成功到登记单例之间 SSH 就断了」这个窄竞态 | **刻意不搬**：它依赖 `client.once('close')` 的事件时序，而 `SshTunnelTransport.Session` 只有 `isListening()` 一个存活探针，复用它会与「单例复用前先验存活」那一步的语义打架。少这一道的后果只是「本次调用可能返回一条刚死的隧道」，而下一次 `ensure` 必定探测到并重建——`GraphDeployer` 的 `refreshTargetUri` 恰好在**每个目标连接前**重新 `ensure` 一次，所以自愈点与 Node 一致 |
| `SshTunnels` 的存活校验覆盖范围（上游 commit `2762ce2`） | Node 那次只给 `neo4j-ssh-tunnel.js` 加了 `tunnel.server.listening` 校验，`hugegraph-ssh-tunnel.js` / `milvus-ssh-tunnel.js` 仍是 `if (tunnel) return url` | Java 侧一份 `SshTunnels` 服务三个通道，**刻意不把这个漏修复制过来** ⇒ hugegraph / milvus 的 `singleton` 段与 golden 有一处**登记的偏离**：golden 是「第二次 ensure 直接命中单例」，Java 是「先销毁再重建」。测试用 `SshTunnelsTest.withLivenessRebuild(golden)` **变换 golden** 而不是写死 Java 的期望——Node 哪天补上存活校验，golden 变成三轮，这个变换会多插一轮 ⇒ 断言变红，提示删掉该方法。返回值契约（`log` 四步）两侧完全一致，偏离只体现在 socket 轨迹上 |
| `SshTunnelSpec` 的 keepalive 参数（上游 commit `2762ce2`） | Node 只把 neo4j 通道调成 `keepaliveInterval: 10000` / `keepaliveCountMax: 10`（≈100s 才判断开），另两个通道仍是 `ssh2` 默认的 15s × 3 | Java 三通道合一，但**逐通道保留各自的值**（`Descriptor.keepaliveIntervalMillis` / `keepaliveCountMax`，常量在 `SshTunnelSpec`）：`keepaliveInterval` 是 golden 逐字比对的字段，统一成 10s 会让另两个通道的 `ssh[]` 段变红。⚠ 背景是「部署先跑分钟级向量化，等真正要写库时隧道已被误判失效」，所以**别把 neo4j 那组值调回 15s × 3** |
| 日志覆盖面：`vector-qa` / `offline-model` / `builder-agent` 代理（上游 commit `338b6c6`） | Node 那次给 `routes/vector-qa.js`（任务与子进程）、`tools/offline-model/*`、`routes/org-graph.js` 的 `proxyBuilderAgent` 都补了日志 | **无接缝可补**：`vector-qa` 与 `builder-agent` 代理在「明确不移植」清单里（台账 #212），`offline-model` 已随内网信封模块整体删除（状态 🗑）。⇒ Java 侧不存在 `builder-agent 代理请求失败` 这条日志，宿主网关直连 Python 时那条日志由 Node / Python 侧自己出 |
| `ExtractService` 的模板加载（上游 commit `338b6c6`） | Node 在 `/extract` 里有**两处** `loadTemplate`，各带一条 `debug`：`routes/org-graph.js:3031` 建树用的 `抽取建树：模板不可用，按裸树组装`，`:3139` ROOT 标题注入用的 `抽取：模板缺 starter graph，跳过 ROOT 标题注入` | Java 侧模板只加载一次（`loadTemplateOrNull`，`ExtractService.java:633`），两处 catch **合并成前一条文案**。⇒ 同一次请求 Java 少一行 debug；error 级的对拍面不受影响（`extract-routes-golden.json` 的 `logs` 只收 error 级） |
| `AssetRegistryStore.migrateAssetTemplates` 的外层异常 | Node 把整个迁移包在 try/catch 里，失败折成一条 `error 资产模板迁移失败` 后**继续启动** | Java **刻意不吞**外层异常（只给「私有模板补空 `starter_graph`」那一步加了 try/catch → `warn`，并新增「源文件缺失」的 `info` 分支）。判据：启动期迁移失败意味着数据目录不可写或注册表已损坏，静默继续会让后续每个写端点以更难懂的方式失败；Spring Boot 的启动失败堆栈比一条 error 日志更容易定位。**这是行为偏离，不只是日志偏离**，改回去之前先确认调用方（`StartupReconciler`）的容错预期 |
| `server.js` 的三个进程级兜底（上游 commit `338b6c6`） | Node 新增 `server.on('error')` → `HTTP 服务启动/运行失败`、`process.on('unhandledRejection')` → `未处理的 Promise 拒绝`、`process.on('uncaughtException')` → 记录后 `setTimeout(exit(1), 200)` | **未移植**：Spring Boot 自己就会记端口占用 / 启动失败（`APPLICATION FAILED TO START`），而 JVM 侧没有「未处理 rejected promise」这个概念；`uncaughtException` 的等价物是线程的 `UncaughtExceptionHandler`，交给宿主平台 / 容器 restart 策略更合适。⇒ **请求内**的同步异常兜底**有**对应物（`RequestLogFilter` 的 catch → `error 请求处理异常` + 未提交时回 500 `{ok:false,error:'INTERNAL_ERROR',requestId}`，逐字对齐 Node），**请求外**的进程级兜底没有 |
| `eraseVolatile` 的两份副本（上游 commit `338b6c6`） | — | core 的 `GraphExtractorGolden.eraseVolatile` 与 server 的 `ExtractRoutes.eraseVolatile` **各一份**：server 模块拿不到 core 的 test-jar（`maven-jar-plugin` 的 `test-jar` goal 未启用），为一个工具类改构建不划算。⚠ 两份**口径不完全相同**（刻意）：共同部分是把行首 ISO 时间戳 → `<iso>`、`"stack"` → `<stack>`、`"durationMs"` → `<ms>`；core 那份**还要**把 `"error"` 里的 JS 引擎错误文案折成 `<syntax>`（`SYNTAX_PREFIX` + `ENGINE_ERROR` 两张正则表），server 的 F 段日志一条都没有 `error` 键 ⇒ 用不上。两处 javadoc 都写了「改一边记得改另一边」 |
| `EmbeddingService.flushDiskCache` 的落盘方式（本机实测 OOM 后改） | Node 是 `fs.writeFileSync(CACHE_PATH, JSON.stringify(Object.fromEntries(entries)))`：整份缓存拼成一个字符串再一次写出。`tools/embedding-service.js` 的注释自己就写着这个峰值会「顶穿小内存机器的 Node 默认堆上限（1g 容器约 512MB）」，并给出 `EMBEDDING_CACHE_MAX_ENTRIES` 当救命开关 | Java **刻意改成逐条流式写**（私有方法 `writeCacheFile`）：`{` + 每条 `Json.quote(key) + ":" + Json.stringify(value)` 用逗号相连 + `}`，写进 `<cache>.tmp` 再 `Files.move(REPLACE_EXISTING)`。两条理由：① JVM 默认最大堆是物理内存的 1/4，而 Java 的向量是装箱 `DoubleNode`（单条常驻约 29KB，比 Node 的紧凑 double 数组重约 3.5 倍）⇒ 同一份实现在 Java 侧**先炸**，本机 4GB 内存实测部署收尾 `OutOfMemoryError`（台账 #229）；② 流式写的窗口是**整个写过程**，被打断会留下半份 JSON，而 `loadDiskCache` 对损坏文件是「静默当空缓存」⇒ 全部向量重算，所以必须 `tmp + move`（本仓 `ReviewStore` 已有同款写法）。**产出字节与 `Json.stringify(payload)` 完全相同**，由 `EmbeddingRoutesTest.flushWritesSameBytesAsStringify` 钉住。⚠ 顺带修的是那个开关本身：`EMBEDDING_CACHE_MAX_ENTRIES` 此前既不在 `modelEnv` 的固定映射、也不在 `provider-keys` 直传表里 ⇒ 恒用默认 20000 条，现已补绑并由 `ServerConfigurationWiringTest` 断言 |
| `ORG_GRAPH_ASSETS_DIR` / `ORG_GRAPH_REGISTRY_PATH`（上游 commit `7b1d6c1`） | Node 给资产根目录与注册表路径各加了一个环境变量覆盖，`routes/org-graph.js` 的 `ASSETS_ROOT` / `REGISTRY_PATH` 从此可注入 | **不移植**。上游加这两个键的唯一动机是「单测用临时目录夹具，避免测试产物落进运行期数据」（同 commit 里 `tests/quality-pipeline-routes.test.js` 的那次改造），生产 / 容器内不设置。Java 侧同一动机已由 `DATA_DIR`（`graph-builder.data-dir`，按**进程工作目录**解析）满足，测试用 `@TempDir` + `DATA_DIR` 即可隔离 ⇒ 再开两个键只会多两处「配了但没人读」的空头承诺（`03-parity-testing.md` §7 #145 那一类）。宿主若真要「资产目录与数据目录分开」，注入存储 Bean 才是正路（`04-integration-guide.md` §4） |
| `ContentCheck` / `DeployClosure` 承载 Node 的 `Map`（上游 commit `7b1d6c1`） | Node 的 `buildExpectedContent` 返回 `{titles, scenes:Map, texts:Map, rootIds}`，而 `JSON.stringify(new Map(…))` **恒为 `{}`** ⇒ 那两份 Map 只活在内存里，永远不出现在部署摘要 / 审计日志 / 预演响应中 | Java 用 `ObjectNode`（插入有序的 `LinkedHashMap`）承载同样的映射，**直接挂进 JSON 就会多出成千上万个场景 / 文本条目**（对拍必红，HTTP 契约也会漂）⇒ 拆成 record：`ContentCheck.ExpectedContent(json, scenes, texts)` 与 `DeployClosure.Expected(json, scenes, texts)`。`json()` 是与 Node 逐字节相同的可序列化视图（`scenes` / `texts` **恒为空对象**），`scenes()` / `texts()` 是只喂给 `compareSceneFields` / `compareTexts` 的真身。⚠ 调用点必须走 record 旁路：`evaluateClosure` 内部只有两处内容比对读 `expected.scenes()` / `.texts()`，回显仍是 `result.set("expected", expected.json().deepCopy())`；测试夹具同理（`Neo4jBackendDeployTest.putContentQueues` 传 `.json()` 会得到空对象、让所有 deploy 用例假失败） |
| `HUGEGRAPH_CLEAN_BATCH` 与 `BUILDER_AGENT_MAX_ITERATIONS`（上游 commit `935125f` → `b840d5e`） | `935125f` 把两个默认值「修正」为 500 / 20，但**只改了 `docker-compose.yml`、`deploy/k8s/*.yaml` 与 `.env.example` 里的建议值**，`hugegraph-backend.js:266` 的代码默认值仍是 1000；两天后的 `b840d5e` 才把**代码默认值**改成 100（compose / k8s 同步） | **两轮分开处理，都不自作主张**：`935125f` 时代码默认值照抄不动（改 1000 → 500 是**制造**分叉而不是消除分叉），只把 500 作为部署建议值写进 `config/config.yml.example`；`b840d5e` 改了代码，Java 立刻跟随（`HugeGraphBackend` 的 `envInt(…, 100d)`），配置样例与文档也一并从 500 改成 100 并抄进上游的实测数据（33k 顶点库：100≈0.3s / 300≈29.5s / 500 超时整批回滚）。⚠ 这条改动的**对拍盲点**见 `03-parity-testing.md` §7.28 #236：清理阶段假库是空的 ⇒ `limit(<batch>).drop()` 脚本根本不会发出，golden 逐字节不变，只能靠 Java-only 行为测试钉住。`BUILDER_AGENT_MAX_ITERATIONS` 在本仓**零命中**（builder-agent 已整体移除，台账 #297）⇒ 那半个 commit 是 no-op |
| `.env.example` 章节重排（上游 commit `d4dfe35`） | 上游把 `.env.example` 的章节顺序与注释重排、与实际 `.env` 对齐；逐行核对后**没有任何新键**，新增行全是被移动的既有键 | **Java no-op**：本仓没有 `.env.example`（Spring Boot **不读** `.env`，见 `04-integration-guide.md` §7），对位文件是 `config/config.yml.example`，它的章节编号（1–12）是**本仓自己的**、与上游顺序无耦合 ⇒ 无行可改。⚠ 但本仓新增配置项时仍必须同步 `config/config.yml.example` 与 `application.yml`（#145 的门禁），本轮三个新键就是这么接的 |
| 进 golden 的参数 `Map` 一律 `LinkedHashMap`（上游 commit `f07499e`） | Node 的对象字面量**天然保插入序**，`JSON.stringify` 出来就是源码里的顺序 | Java 的 `Map.of` / `Map.copyOf` 带**每 JVM 随机盐** ⇒ `DeployManifest.orderedParams` 的产物键序在不同 run 之间变，**同一份 golden 在「2 例失败」与「15 例失败」之间完美交替**（expected / actual **等长**、逐字段**零差异**，看着像间歇性竞态，实际是确定性的）。已改成 `LinkedHashMap`（插入序 = 迭代序）。⇒ **纪律：凡是要进 golden 的 `Map` 一律 `LinkedHashMap`**，症状识别法见 `03-parity-testing.md` #293 |
| `DeployManifest.defaultManifestPath` 的基准目录（上游 commit `f07499e`） | Node 是 `path.join(__dirname, '../..', 'data/deploy-manifests.json')`——以**仓库根**为基准 | Java 没有 `__dirname`，改成以**进程工作目录**为基准解析 `<cwd>/data/deploy-manifests.json`（`Paths.get("data", "deploy-manifests.json")`）。语义等价：服务进程的工作目录就是部署根目录，与 `graph-builder.data-dir` 缺省值同一口径。⚠ **单测 / 联调一律显式传** `DeployRequest.manifestPath`（对应 Node 的 `ORG_GRAPH_MANIFEST_PATH`），不依赖默认值；该文件已进 `.gitignore` |
| `DeployManifest` 的时钟注入（上游 commit `f07499e`） | Node 用 `new Date().toISOString()`，对拍靠**全局钉桩** `Date`（`parity/dump-graphbackend.js` 的 `EventClockDate`） | Java 用注入的 `LongSupplier clock`（对拍里接 `EventClock`），因为 `Timestamps.now()` 走真 `Instant.now()`、**测试里没有全局钉桩** ⇒ 凡进 golden 的时间戳都必须走注入时钟，否则含真实墙钟泄入（同 #219 那类既有漂移）。⚠ **连带影响 harness**：Node 侧的 `new Date()` 也必须**跟着 tick 走**才能与 Java 对齐（`03-parity-testing.md` #294 第 ① 条） |
| `e6a6ce5`（docs 体系重排）在本仓无对应物 | 上游把 `docs/` 整体重排成「业务模块 + 运维专项」两层（65 files / +6445 −5175），26 张 SVG 统一到 `docs/assets`、Excel 模板移入 `docs/templates` | **不搬**。本仓 `docs/00–05` 是**迁移工作区自己的编号体系**（迁移计划 / 模块映射 / 契约冻结 / 集成手册 / 对拍方法论 / vector-qa 专项），与上游那棵文档树**没有对应关系**；照搬会让本仓同时存在两套互不引用的 docs。⇒ **可落地部分只有「本仓代码 / 配置里引用了上游文档路径的那些行」**：`rg` 扫出 2 处（`DeployTargets.java:146` 的注释、`DeployManifest` 的 javadoc）改指上游新路径 `docs/modules/graph-database-sync.md` 的「部署清单」一节（#296） |
| `withTimeout` 的实现（上游 commit `f07499e`） | Node 是 `Promise.race([work, new Promise((_, rej) => setTimeout(rej, 3000))])` + `.finally(clearTimeout)`：那个 3000ms 定时器在**成功路径上从不触发** | Java 用 `Future.get(3000, MILLISECONDS)` + 守护线程池 `META_POOL`（读 `DeployMeta` 的 L2 通道），超时文案 `DeployMeta 读取超时（3000ms）` 逐字一致。⇒ **对拍口径的连带影响**：`sleeps` 数组必须记「**定时器真的触发了**」而不是「注册过」，否则会多一条 Java 永远复现不了的幻影 `sleeps:[3000]`；harness 侧已改成触发时才记账（`03-parity-testing.md` #290 第 3 处、#294 第 ③ 条） |
| `embedding == null` 时的 embedding 状态（上游 commit `f07499e`） | Node 的 `embeddingFingerprint()` **永远**调模块级 `embeddingStatus()`（读 `process.env`），与有没有注入实例无关 | Java 用 env **现造一个只读 `EmbeddingService`** 当兜底（`statusFallback`），只用于**取状态**，不用于真调用。理由与影响面见本节上面那条「`EmbeddingService` 缺省时的状态与维度」（台账 #292）。⚠ 这是**消除分叉**而不是制造分叉：不兜底时指纹会退化成 `84a683ee2c5d008c`，与 Node 的 `8d49ffb87464115e` 不同 ⇒ 增量部署每轮都判 `embedding_changed` |
| `DeployClosure` 的 actual 侧走 `ActualSide` 旁路（上游 commit `f07499e`） | Node 是「先把 `actual` 挂上、算完再 `delete` 掉那几个键」——`hashes` / `hashRecords` / `hashDigests` / `idSets` / `propKeys` 五个键**只在计算过程中存在**，不进最终 JSON | Java 没有 `delete` 语义可用（`ObjectNode.remove` 会打乱既有序列化时机），改成把这五个键收进独立的 `DeployClosure.ActualSide` record，`expectedOut` / `actualOut` 各自只序列化该出现的键。⚠ `actual.vectorStore` **仍在 actual 里**（它本来就该进 JSON），别一起挪走 |
| `VectorStore.supports(capability)` 替代能力探测（上游 commit `f07499e`） | Node 判据是 `typeof store.reconcileScalars === 'function'` 这类**运行时探测** | Java 的接口方法（含 default 实现）恒存在，探测不到 ⇒ 新增 4 个 `CAP_*` 能力位 + `supports(String)`，`MilvusStore` 声明自己支持标量读写与新鲜度回读。与批次 2C-2b-2a 的 `sample` 那条同源（本节上面「`VectorStore.sample` 的能力探测」），是**同一个语言差异的第二次出现** |
| 认证 | 与 Node 版一致：不做认证 | 由宿主平台过滤器统一接管 |

## 7. 测试与对拍设施

| 载体 | 对应 Node | 说明 |
| --- | --- | --- |
| `core/template/X6GraphTemplateValidatorTest` | `tests/x6-graph-template-validator.test.js`<br>`tests/intent-graph-v4-template.test.js` | 40+ 错误码逐条钉死；另用真实生产模板 fixture 跑全量校验 |
| `core/template/TemplateDrivenGraphValidatorTest` | `tests/graph-backend-contract.test.js`（骨架部分） | 第一关校验的 11 个 `GEN_*` 错误码 |
| `core/quality/QualityRulesTest` / `QualityScanTest` / `QualityScoreTest` / `QualityIgnoresTest` | `tests/quality-*.test.js` | 规则注册表、扫描引擎、五维评分、豁免存储 |
| `core/quality/QualitySemanticTest` | `tests/quality-semantic.test.js` | 19 个用例：采集范围与紧凑串、四条 digest 逐字节、60 对截断、prompt 全文、issue→finding 键序、`index` 强制转换（`"1"` / `null` / 越界 / 0.5 / 重复 / 缺键）、缓存文件名与文件形状、回放、`failed` / `garbage` / `skipped`、`parseJsonLoose` 8 例、`appendFindings` 的 `origin` 落位与分数不变 |
| `core/quality/QualityScanCacheTest` | —（Node 无对应测试） | LRU 淘汰与命中移位、TTL 回落与过期、`hits`/`misses` 增量、`clear()` 保留计数 |
| `core/source/SourceModelTest` | `tests/source-model.test.js` | 18 列顺序、缺省值、digest |
| `core/deploy/GraphDeployDiffTest` | `tests/graph-deploy-diff.test.js` | 业务键口径、噪声字段、pk+text 双重比对、id 漂移、`keyByCypher` |
| `core/projection/GraphProjectorTest` | `tests/graph-projector.test.js`（语义部分） | `semanticDigest` golden + `localeCompare` 排序口径 |
| `core/source/SourceModelRowsTest` + `core/source/ApplyGolden`（跨包共用夹具） | —（Node 侧 `toRows` / `fromGraphDocument` **没有**测试） | 10 个用例，对齐 golden 的 A 段（12 段）：行化的 `{model, rows, columns}` 三件套与 18 个列名映射键序、自定义列映射、`RENDERABLE_STATUS` 过滤、空表；反推的**幂等性**（投影 → `fromGraphDocument` → 再投影，摘要回到同一份）、带 `previous` 时沿用 origin/表头/行号、语义边还原成 `sameIds`/`confusedIds`/`confusedNotes`、无 `func_id` 锚点时生成 ID。反推的输入刻意用 **Java 侧** `GraphProjector.project` 的产物，让两个模块互相印证 |
| `core/projection/IdTreeMapperTest` | —（Node 侧 `id-tree-mapper.js` **没有**测试） | 13 个用例，对齐 golden 的 B 段（13 段）：四张表（冲突/关系/能力/脏数据）建树、类型判定、`same_as`/`confusable_with` 语义边（ID 优先、路径兜底、同名兄弟歧义、自环、悬空引用、说明溢出）、无模板时的兜底字段集、`ID_TREE_COLUMNS_REQUIRED`、历史别名列（菜单ID/pid）、两个列检测器（含「★人工必填」标记剥离与父列配对优先）、`inferSceneType` 的规则优先级 |
| `core/projection/GraphProjectorProjectTest` | `tests/graph-projector.test.js`（`project` 部分 Node 侧无覆盖） | 13 个用例，对齐 golden 的 C 段（15 段）：基线投影、`SOURCE_MODEL_EMPTY`、无模板、语义边与 `stats.relations` 计数、`excludedRows` 告警、`previousDocument` 的 document_id/metadata.status/position/review_status 继承与自定义键保留、derived 三件套、`generatedAt` 选项覆盖时钟、`stableStringify` 的递归键排序 |
| `core/json/JsonTest` / `TimestampsTest`、`core/text/JsCollationsTest`、`core/backend/GraphIdsTest` | —（Node 无对应测试） | 测的是**语言运行时差异**，不是业务逻辑。`JsCollationsTest` 另含 65 条语料 / 2080 组两两比对得出的 zh-CN 脚本档位断言（见 `03-parity-testing.md` §4.3.1） |
| `server/store/AssetRegistryStoreTest` | —（Node 无对应测试） | 模板库清单的字段名 / 键序 / 排序契约 |
| `server/store/AssetStoreDraftTest` | `tests/org-graph-draft-history.test.js` | 草稿保存 / 归档 / 历史裁剪 / 源表随草稿归档 / 覆盖防线（旧稿先归档再报错） |
| `server/service/OrgGraphServiceAssetTest` | `tests/org-graph-asset.test.js` | `listAssets` 五行 golden（字段名·键序·`draftPublished`·`graphId`）、坏模板跳过、发布申请入口 |
| `server/service/QualityPipelineServiceTest` | `tests/release-gate-quality.test.js` | 门禁 blocker/warning 口径、`topRules` 标签与排序、逐条豁免后分数变化、空文档放行 |
| `server/service/QualityScanEndpointTest` | `tests/quality-pipeline-routes.test.js` | `/quality/scan` 响应 30 键键序、分页、四类筛选、规则清单、豁免存储读写、404/400；Phase 2 追加 4 个用例覆盖语义追加项的 `origin` 落位、`semantic` 三元组、`cacheHit` 键位移动、`latest.json` 落盘与目录裁剪、`llm:false` 时确定性缓存与含语义缓存互不命中。该 Node 文件里的 `rollbackVersionToDraft` 用例由 `OrgGraphServiceMaintenanceTest` 承接（第一轮漏搬，见 `03-parity-testing.md` §7 #42） |
| `core/json/JsonValuesTest` | —（Node 无对应测试） | `Boolean(v)` / `String(v)` / `parseInt(s,10)\|\|d` 三条 JS 语义看门狗（Phase 1.5 的查询参数与响应形状都建在这上面） |
| `core/query/ContentQueryTest` / `VersionDiffTest` | —（Node 侧这 8 个端点**没有**测试） | 检索命中面、分页与切片、类型分布、邻居与自环、布局态剥离、重复 id、`1` 与 `1.0` 等值；golden 由 `parity/drive-endpoints.js` 驱动 Node 真实路由产出 |
| `server/service/OrgGraphServiceMaintenanceTest` | —（同上） | 五个写端点 + 回滚为草稿的响应体、注册表/manifest 形状与键序、删除后残留文件清单、草稿源表与质量产物的清理范围、失败分支不落盘 |
| `server/service/AssetContentServiceTest` | —（同上） | 三个读端点的定版规则与全部错误分支（404/400 的 code 与文案逐条对齐 Node 实跑） |
| `core/extract/GraphExtractor*Test`（**18 个类**）+ `core/extract/GraphExtractorGolden`（共用夹具）+ `core/extract/GraphExtractorNetwork`（假 `LlmClient` 与脚本回放解释器） | —（Node 侧 `graph-extractor.js` **没有**测试） | **82** 个方法，对齐 golden 的十八段（A–R 共 **381 例**）：名称归一 42 / 条目归一 38 / 回包解析 23 / prompt 11 / 归并与冲突 24 / 改名与守卫 34 / 端点守卫 14 / 路径字段 29 / 孤儿补挂 18 / 去冗余祖先边 21 / `_callLLM` 18 / 批处理 9 / 编排流水线 12 / `extractFromContent` 4 / 断点续跑 19 / 跨块发现 16 / 孤儿与缺口修复 24 / 并发与补捞口径 25。全是**解释器**（按 `args.op` 分派），零手抄夹具；`assertCase` 连 **`logs` 一起比**（79 例带日志），`assertConstants` 逐字对拍两张常量类型表并**顺带交叉验证 3B-2 的 `AssetRules.deriveEntityTypes` / `deriveRelationTypes`**；K–R 八段另断言 **`calls` / `https` / `offline` / `sleeps` / `throws` / `hooks`** 六个面，R 段的 `assertExtractedExpressions()` 逐字对拍 Node 源码里的并发与补捞表达式 |
| `parity/dump-golden.js` + `server/parity/NodeParityTest` | 全部 | 双跑对拍：Node 版实现在真实数据上算 golden，Java 版重算比对 |
| `parity/drive-endpoints.js` + `parity/fixture-tree.js` | Phase 1.5 的 8 个端点 + `to-draft` | 端点级对拍（64 个场景）：在一次性工作目录里铺夹具、驱动 `handleOrgGraphRequest` 打真实路由（含写端点），固定时钟与 `Math.random`（草稿归档名带随机串）后产出可复现 golden |
| `parity/dump-semantic.js` | `tools/quality-semantic.js` | 语义质检 golden（26 段）：假 `callLLM` + 固定时钟把不可复现的模型输出隔离在外，其余（采集项、digest、prompt、finding 映射、缓存文件）全是确定性的 |
| `server/service/OrgGraphServiceReviewStateTest` + `parity/dump-review-state.js` | —（Node 侧 `review-state` **没有**测试） | 端点级对拍（31 个场景）：单独铺一棵**带模板**的夹具树（`fixture-tree.js` 那棵没有模板，两关校验会全部退化成空结果），驱动真实路由产出响应体、错误 code 与文案、`documentFingerprint` |
| `core/template/EdgePropertiesTest` | —（Node 侧 `edge-properties.js` **没有**测试） | 5 个用例：`ATTRIBUTE_FREE_EDGE_TYPES`、字段索引的键序与坏形状容错、`acceptsProperties` 的 trim 与 nullish、`sanitizeEdgeProperties` 丢未声明字段/空值/空数组、枚举严格相等（`1` ≠ `"1"`） |
| `core/quality/EnhanceProposalsTest` + `core/quality/EnhanceGolden`（跨包共用夹具） | `tests/enhance-proposals.test.js` | 22 个用例，逐段对齐 golden 的 B/C 两段（38 段）：任务注册表与双向校验、七类任务全覆盖的**合成 finding 注入**、批次顺序（含 JS 对象键序陷阱）、E01/E06 的假 LLM 回包与失败降级、`pp-` 指纹稳定性、`summary` 的 `byTask`/`byAction`/`deferred`/`skipped` |
| `core/review/ReviewStoreTest` | —（Node 侧 `review-store.js` **没有**测试） | 8 个用例，对齐 golden 的 D 段（22 段）：会话条目形状、`computeStats` 的键序与未知 decision、四类 `ignored` 原因与判定顺序、决策的 clone 语义、`recordApplyResults`、`list/latest/prune` 与坏文件跳过。**会话条目不是手搓的**，而是先跑一遍 `propose()` 再喂给 `createReview`——这正是 Node 侧 `runEnhanceProposals` 的顺序 |
| `core/review/ReviewApplyTest` | —（Node 侧 `review-apply.js` **没有**测试） | 19 个用例，对齐 golden 的 D 段（19 段）：列表字段四种动作 + 标量字段、五类守卫（`EDIT_VALUE_REQUIRED` / `ROW_NOT_FOUND` / `FIELD_UNSUPPORTED` / 非 actionable 决策）、前置值三态（`STALE_TARGET` / `ALREADY_SATISFIED` / `NO_EFFECT`）与 `touched` 链、`strictCurrent:false`、缺模型/缺文档、有模型与无模型两条语义边路径、E07 重投影与 `reproject:false`、`TARGET_UNSUPPORTED`、摘要漂移告警、复检的 `verified`/`remaining` 与豁免、`review_log` 的 200 条截断（rejected 进日志、skipped 不进）、缺 session 抛错文案 |
| `parity/dump-enhance.js` | `tools/edge-properties.js` / `enhance-proposals.js` / `review-store.js` + 5 个路由 | 批次 2B-1 的对拍 golden（五段 A–E，两次跑逐字节相同）。确定性三件套：`global.Date = FixedDate`、`Math.random = () => 0.5`、`crypto.randomBytes = size => Buffer.alloc(size, 0xab)`，并 delete 全部 LLM 环境变量。`--core-out` / `--routes-out` 一条命令同时写全量 golden 与两个模块子集 |
| `parity/dump-docparse.js` | `tools/knowledge-builder-data-import.js` / `source-excel.js` / `id-tree-mapper.js` + `routes/org-graph.js` 内联的 5 个分诊函数 + 3 个路由 | 批次 2D-1 的对拍 golden，批次 2D-2 追加 G 段（**七段 A–G**，两次跑逐字节相同）：A `parseCsv` 22 段 / B `parseTabularSections` 17 段 / C `source-excel` 28 段 / D `documentTriage` 42 段 / E 相关性评估 13 段 / F 51 个路由场景 / **G 14 个二进制路由场景**。确定性三件套与 `dump-enhance.js` 一致，LLM 桩换成 `require.cache` 注入。G 段用 `binaryRoute(名字, 夹具名)` 把 `fixtures/` 下的字节读成 base64 塞进请求体，`--fixtures-dir=` 可改路径 |
| `parity/build-binary-fixtures.js` | `node_modules/xlsx`（`XLSX.write`）+ `jszip` + 手写 PDF | 批次 2D-2 生成 **14 个**、批次 **V2b** 追加 **18 个 `vq-*`**、批次 **V7** 追加 **3 个 `vq-routes*`** ⇒ 共 **35 个二进制夹具 / 841371 字节 ≈ 822KB**（提交进 `server/src/test/resources/fixtures/`）。独立于 golden 生成器，因为 G 段必须读**与 Java 测试同一份字节**。生成是**确定的**（SheetJS 的 `XLSX.write` 实测逐字节确定，jszip 与手写 PDF 都喂固定 `date`），重跑不会让 golden 失效。有些分支只能靠改字节造出来：删掉 `<dimension>` 逼出 refguess、用 JSZip 回patch hidden 标记、把合法 ZIP **截断**成 corrupt（随机文本不行，SheetJS 会退回当 CSV 猜，§7 #79–#80） |
| `parity/nums.js` / `parity/tables.js` / `parity/ssf.js` / `parity/node-repo.js` | V8 内建的 `Number.prototype.*` + `node_modules/xlsx` 的 `SSF` | 批次 2D-2：三份 **TSV 语料**（一行一条「输入 → 期望字符串」，共 12641 行），载体与场景 golden 不同，理由见 `03-parity-testing.md` §3.9。`node-repo.js` 是三者共用的仓库定位 + `parityDir()` + `write()` + `key()`（`key()` 负责把 `-0` 与 `0` 区分开）。⚠ **`tables.js` 必须先于 `ssf.js` 跑**（后者要把 `SSFImplicit` 的串追加进语料，缺文件直接抛错）；`tables.js` 只 emit `table` + `implicit` 两种 kind（§7 #91） |
| `parity/dump-apply.js` | `tools/source-model.js` / `id-tree-mapper.js` / `graph-projector.js` / `review-apply.js` + `POST /reviews/apply` | 批次 2B-2 的对拍 golden（五段 A–E，两次跑逐字节相同）：A 源表行化与反推 12 段 / B ID 树 13 段 / C 投影 15 段 / D 应用 19 段 / E 路由 13 场景。确定性三件套与 `dump-enhance.js` 一致，另加本批特有的一条——`buildDocumentFromIdTree` 内部直接 `new Date().toISOString()`，`applyReview` 生成 `appliedAt` 与 `ap-<base36>-<随机>` 形式的 `applyId`，两者都被固定时钟与固定 `Math.random` 钉住 |
| `server/service/ReviewApplyEndpointTest` + `server/service/ApplyRoutes`（共用夹具） | —（Node 侧该路由**没有**测试） | 14 个用例，对齐 golden 的 E 段（13 场景 + 会话形状）：会话是**真跑一遍** `POST /enhance/proposals` 得到的，不是手搓条目；每个用例各铺一棵全新夹具树（`applySaved` 会改写草稿与源表，串味就会让后一个场景的摘要对不上）。断言覆盖响应体切片、`envelopeKeys`、错误信封（把异常交给真实的 `GlobalExceptionHandler` 渲染后再比对状态码与 `{code,message}`）与落盘副作用（目录树 / 草稿语义摘要 / metadata / `review_log` 长度 / 源表摘要与别名） |
| `server/service/EnhanceTaskRegistryTest` | —（Node 无对应测试） | 9 个用例，用假时钟把 30 分钟 TTL 的边界钉死（恰好等于 TTL 不过期、进度心跳续命）、响应体键序、终态后到达的进度被丢弃、`submit` 的成功/失败两条路径、按资产清理 |
| `core/text/CsvParserTest` | —（Node 侧 `parseCsv` **没有**测试） | 批次 2D-1：7 个用例，对齐 golden 的 A 段（22 段）：引号内逗号与换行、`""` 转义、引号后跟垃圾、BOM、裸 CR / CRLF、空行跳过、表头重复与列数不符的 `DATA_PARSE_INVALID` 文案 |
| `core/projection/IdTreeMapperSectionsTest` | —（Node 侧无测试） | 批次 2D-1：6 个用例，对齐 golden 的 B 段（17 段）：`## Sheet:` 分段、末行截断重试、段内表头缺失、空段跳过。**这一批就是靠它揪出 `parseTabularSections` 恒返回 `[]` 的缺陷**（§7 #64） |
| `core/source/SourceExcelTest` + `core/source/DocParseGolden`（跨包共用夹具） | `tests/source-excel.test.js`（105 行 / 3 用例） | 批次 2D-1：12 个用例，对齐 golden 的 C 段（28 段）：默认列与模板扩展列的并集去重、锚点插列、列序幂等（导出两次表头相同）、派生列取值（关系条目、`capabilityRefs`）、空模型、`fileName`/`sheetName` 覆盖。比对前剔除 Node 侧的 `bufferBytes`/`bufferSha256`（那是 `XLSX.write` 的字节，Java 侧不产）。Node 那 3 条用例全部有对应段：「默认零扩展列 + `exportAnchor` 返回 `备注`」→ `exportColumnsNoTemplate`/`anchorDefault`，「未知列原样回写 + `易混淆功能说明` 按源模型原位写值」→ `exportMissingRaw`/`exportInPlaceStandardColumn`，「路径合成节点不写回主表」→ `exportSynthesizedSkipped` |
| `core/triage/DocumentTriageTest` | `tests/org-graph-document-triage.test.js`（118 行 / 14 用例） | 批次 2D-1：17 个用例，对齐 golden 的 D 段（42 段）+ E 段（13 段）：画像五指标与 `sample`、19 张别名表的表头匹配分数、裁决矩阵四条出口与 `reasons` 文案、`idTree` 键的**追加**时机（命中才出现）、相关性回包的三态（正常 / 垃圾 / 抛异常）、`plan` 的分块与秒数估算。Node 那 14 条用例逐条有对应段：画像 4 条 → `profilePlain`/`profileGarbled`/`profileTableLike`/`profileLongSample`，表头匹配 3 条 → `matchExactLabel`/`matchNoHit`/`matchNull`+`matchEmpty`，裁决矩阵 7 条 → `recRejectShort`/`recRejectGarbled`/`recLowRelevance`/`recIrrelevant`/`recSuggestTabular`/`recExtractNoStructure`/`recRelevantNull`。Node 侧刻意不测 `assessCorpusRelevance`（走真实 LLM），Java 侧靠 golden 的 E 段（13 段）把它变成确定性的 |
| `core/source/DocumentParseTest` | —（Node 侧无测试） | 批次 2D-1：10 个用例：`extensionOf` 的 43 例语料（与 Node `path.extname` 0 diff）、`cleanTextContent` 的控制字符与三换行折叠、`sheetEntry` 的两级截断、`assemble` 的 8 键键序与 19 万字符截断、422 `PARSE_NO_TEXT`（空白串也算） |
| `server/service/ParseDocumentEndpointTest` + `server/service/DocParseRoutes`（共用夹具） | —（Node 侧该路由**没有**测试） | 批次 2D-1：11 个用例，对齐 golden 的 F 段（19 个 parse 场景）：三级校验顺序、base64 优先、宽松解码得零字节、大写扩展名、无扩展名、`fileName:"   "` 是**真值** → 200、截断与否的边界。批次 2D-2 追加 **G 段 6 例 → 共 17 例**，对齐 golden 的 G 段（14 个 `parseBin*` 场景）：xlsx 的整份响应体与 `sheets` 结构（含 41 种格式的渲染值、2005 行的 `dataTruncated`、refguess）、docx 的精确文本、pdf 的**刻意偏离**（同时断言「golden 是 500」与「Java 是 200 + 精确文本」）、三个 corrupt 场景**只比 status 与 code**（`message` 是底层库自己的措辞，两侧不可对齐）。原 `parseXlsx` 用例保留，但语义从「本工程没有解码能力」变成「**宿主没引 POI** → 501」 |
| `server/service/DocumentTriageEndpointTest` | —（Node 侧测的是 5 个**纯函数**，路由 `POST /document-triage` 本身零覆盖） | 批次 2D-1：6 个用例，对齐 golden 的 F 段（18 个 triage 场景）：整份响应体逐字段比对、`asset` 的三来源优先级（`body.asset` > `?asset=` > 默认资产）、`llmCalls` 的调用次数与 `{prompt, system, maxTokens}` 三件套（钉死 `maxTokens=300` 与固定 system 文案）、模板按需加载（模板缺失 + 短文档仍是 200） |
| `server/service/SourceModelExportEndpointTest` + `server/service/XlsxProbe`（测试用 xlsx 读回器） | —（Node 侧该路由**没有**测试） | 批次 2D-1：8 个用例，对齐 golden 的 F 段（14 个 export 场景）：走**真实** `OrgGraphController`，比 5 个响应头（`Content-Length` 只做自洽校验后剔除）+ 用 `XlsxProbe`（纯 JDK zip + DOM，不引 POI）读回 AOA 逐格比对 + `after.tree`（确认导出**没有**写盘副作用）。覆盖 draft / version / active / 无快照 / 未知版本 / 非法版本名 / 显式 model / graph-backfill / 自定义文件名 |
| `server/adapter/SimpleXlsxWriterTest` | —（Node 侧无对应物） | 批次 2D-1：8 个用例：写出 → `XlsxProbe` 读回的往返一致性、列号的 26 进制（`Z` → `AA`）、XML 转义与非法控制字符剔除、代理对保全、单元格类型（数字 vs 文本 vs 空串也显式落位）、退化输入（空 AOA、null 行、行内空洞） |
| `server/web/UriEncodingTest` | —（Node 用内置 `encodeURIComponent`） | 批次 2D-1：3 个用例，把与 `URLEncoder` 的三处差异钉死（空格 → `%20`、`~` → `%7E`、`*` 不编码）+ 中文文件名 + 保留字符集 |
| `core/text/JsNumbersTest` | —（Node 侧无测试；语料由 `parity/nums.js` 在 V8 上**实跑**产出） | 批次 2D-2：16 个用例 / **3264 行**语料（`jsnums-golden.tsv`）：`toString` / `round` / `floor` / `toInt32` 各 64 个值，`toFixed` / `toExponential` 各 64×13，`toPrecision` 64×21。整份语料的比对做成**一个**用例收集全部差异再断言——失败时要看到的是「哪几个方法、哪些值分叉」的清单，不是 3264 行 surefire 噪音；方法级语义另用显式用例逐条钉住（`-0`、2^53 边界、`1e21` 分界、次正规数、`toPrecision` 的指数分界是 `e ≤ −6 \|\| e > p`） |
| `core/text/SheetJsFormatTest` | —（同上；语料由 `parity/tables.js` + `parity/ssf.js` 实跑产出） | 批次 2D-2：11 个用例 / **9295 + 82 行**语料：`ssf-golden.tsv` 的 `str` 段（86 种格式串 × 55 个值）与 `id` 段（83 个内建 fmtid × 55 个值）分别覆盖 SSF 的**两条 id 解析链**（`safe_format` 走 `table_fmt → SSFImplicit → "General"`，`SSF_format(id,…)` 直调走 `table_fmt → table_fmt[SSF_default_map[id]] → SSF_default_str[id]`，id 5~8、32~36 两条链解出的串不同）；`ssf-table-golden.tsv` 钉住内建表结构（table 29 + implicit 53 = 82 行，**行数与 kind 都是断言的一部分**，§7 #91） |
| `server/config/DocumentExtractorConfigurationTest` | —（Node 无 DI） | 批次 2D-2：5 个用例，用 `ApplicationContextRunner` + `FilteredClassLoader` **真实**验证装配面：三个 Bean 名与扩展名归属、同名 Bean 覆盖默认实现、POI 缺席时两个 Bean 整体退避、PDFBox 缺席时 `pdfTextExtractor` 退避、两库全缺时 `DocumentTextExtractors.isEmpty()`。这是 `04-integration-guide.md` §4 对宿主的**书面承诺**，不能靠人工验证；`@ConditionalOnClass` 走 ASM 元数据这件事也由它证明（配置类真被加载就会当场 `NoClassDefFoundError`） |
| `server/service/EnhanceProposalsEndpointTest` + `ReviewSessionEndpointTest` + `server/service/EnhanceRoutes`（共用夹具） | `tests/quality-pipeline-routes.test.js`（增强/审核部分） | 端点级对拍（24 个场景，对齐 golden 的 E 段）：**整份响应体**与 Node 实跑逐字段比对，只归一四类随机 ID（按字段名而非整体正则替换，「proposalId 与 taskId 写反」仍会被抓到）、时间戳、`elapsedMs` 与 `bytes`。异步分支的中间态用可暂停任务表复现：后台线程写下 `semantic` 进度后停在闩上，于是两侧都停在 percent=6 |

| `core/backend/TreeRowsTest`（20）+ `DeployClosureTest`（8）+ `GraphServerBaselineTest`（7）+ `core/source/SceneMaterialsTest`（9）+ `core/backend/DeployGolden`（跨包共用夹具） | `tests/graph-backend-rows.test.js`<br>`tests/graph-backend-closure.test.js`<br>`tests/graph-server-baseline.test.js`<br>`tests/scene-text-exporter.test.js` | 批次 2C-1：**44 个用例**，断言口径统一是 `Json.write(actual)` 与 `DeployGolden.segment(段, 名)` 的**整段逐字节**比对。四组测试刻意共用一份 `DeployGolden` 夹具（public，跨 `backend` / `source` 两个包）：素材收集 → 向量行 → 闭合期望是一条链，各写各的输入会把链路上的偏差掩盖成「各自的夹具差异」——`collectSceneMaterials` 与 `buildSceneRows` 的 `leafKey` 口径就是靠共用夹具钉住的。夹具一律用**内联 JSON 文本块**而不是逐个 `put`：dump 脚本里写的是 JS 对象字面量，逐字段翻译成构造语句最容易漏键错序 |
| `core/backend/ContentCheckTest`（9）+ `PropertyRegistryTest`（3） | `tests/graph-content-check.test.js`（209 行 / 9 例，上游 commit `7b1d6c1` 新增） | **非 golden 的行为测试**（先例：`Neo4jBackendIncrementalTest` / `AppLogTest`）：夹具与上游逐条对应（`TREE` / `VECTOR_ROWS` / `SCENE_ROWS` / `RAW`），断言的是「期望怎么构建 + 偏差怎么计数 + 失败文案长什么样」。三处 Java 侧的加严：① `ExpectedContent.json()` 的**整串**逐字节钉住（Node 的 `Map` 序列化不出来，Java 一不小心就会把上万条场景 / 文本带进响应体，见 §6）；② `compareContent(null, …)` 的早退口径（`scenes.fields` 必须是 `{}`、`texts.extra` 必须是 0——传空对象会把库内文本全判成「多余」，这是本轮**实测揪出并修掉**的一处偏离，见 `03-parity-testing.md` §7.27 #232）；③ 登记表的 `written` 与 `sceneCleanupKeys` **逐键逐序**钉死（上游只校验「键名安全 + written/deprecated 不重叠 + managed 覆盖两者」）：这两份清单是清理语句的唯一来源，少一个键就是线上留一片清不掉的旧属性。`computeOrphans` 的那一例并进 `HugeGraphBackendTest`（对应上游 `tests/hugegraph-backend.test.js` 新增的同名用例） |
| `core/backend/IncrementalClosureHardeningTest`（**21**） | `tests/incremental-closure-hardening.test.js`（**573 行 / 21 个 `test()`**，上游 commit `f07499e` 新增 549 行 + `e8b640e` 补 28 行） | **非 golden 的行为测试**，**947 行 / 21 例**，与上游是 **21 : 21 的 1:1 对位**（不是「挑一部分」）。钉住的是本轮四个新主类的**纯函数面**：内容摘要的归一口径（`undefined` ≡ `null`、数字 / 字符串 / 嵌套的 `canonical` 形态）、哈希字段白名单（系统字段与结构字段**不进**哈希）、清单的两层读写与 reason 码矩阵（`manifest_parse_error` / `manifest_version_unsupported` / `manifest_key_mismatch` / `manifest_embedding_missing` / `manifest_counts_invalid:<field>` / `manifest_missing` / `manifest_invalid` / `embedding_changed` / `baseline_untrusted` / `no_manifest` / `baseline_count_mismatch:<field>` / `baseline_counts_unavailable`）、`countBusinessEdges` 的**边数口径**（`e8b640e` 那条回归：带 `HAS_SCENE` 锚定边的图不再判基线不可信）、向量四态与 `pendingVectorKeys` 的默认写入集合（`added ∪ textChanged ∪ metaChanged`）。⚠ 上游另改的 4 个测试文件（`hugegraph-backend` +4 / `hugegraph-schema` ±2 / `neo4j-backend-deploy` +4 / `org-graph-deploy-progress` ±2）**全部由 golden 覆盖**，无需新写 |
| `server/service/DeployTargetsEndpointTest`（17）+ `DeployProgressEndpointTest`（11）+ `server/service/DeployRoutes`（共用夹具） | `tests/org-graph-deploy-targets.test.js`（+ `routes/org-graph.js` 的两个路由分支，Node 侧**零覆盖**） | 批次 2C-1：**28 个用例**。目标解析侧把 17 组环境变量组合各拼成 golden 那个七键对象 `{env,info,available,remote,hgRemote,unknownId,meta}` 做**整段逐字节**比对（含 `env` 的键序），路由侧覆盖 7 + 7 个场景的 `status` / `envelopeKeys` / `data` / `error`。`DeployRoutes.properties()` 那份「env → `GraphBuilderProperties`」翻译表本身就是资产：它把 `application.yml` 里几十个 `${VAR:default}` 的默认值钉在测试上，yml 改错默认值会立刻炸。进度表另有一组**非 golden** 的行为测试（`latestFor` 的严格 `>` / 并列保留先插入 / `startedAt` 缺失时的 NaN 语义 / 前缀隔离 / 返回同一对象引用），它是批次 2C-2 写路径的唯一读端，验收基准先立在这里 |
| `core/backend/HugeGraphClientConfigTest`（6）+ `HugeGraphClientTest`（23）+ `HugeGraphSchemaTest`（19）+ `HugeGraphBackendTest`（26）+ `Neo4jBackendTest`（7）+ **`Neo4jBackendDeployTest`（23 个方法 / 42 例）** + **`Neo4jHttpDriverTest`（21）** + `GraphBackendsTest`（5）+ `core/backend/GraphBackendGolden`（共用夹具） | —（Node 侧只有 `tests/graph-backend-*.test.js` 的行/闭合/基线部分，客户端、schema 与后端主体 **零覆盖**） | 批次 2C-2b-1 + 2C-2b-2a + **2C-2b-2b**：**127 个用例 / 305 条 golden**（A 24 + B 76 + C 23 + D 49 + E 29 + F 24 + G 5 + H 27 + I 6 + **I-2 42**，`defer` 已清零）。断言口径统一是 `Json.stringify(actual)` 与 golden 载荷的**整体逐字节**比对；三类共用 `GraphBackendGolden`（`EventClock` 事件时钟 / `FakeTransport` / `Outcome` / `always`-`byIndex`-`router`-`gremlinRouter` 四种 handler / `shapeError` / `callsJson`-`batchCallsJson` 两种 calls 形状 / `defer` + `assertSectionCovered` 覆盖守卫）。**对拍的价值在 `calls`**：HugeGraph 没有 SDK 兜底，REST 路径、method、请求体键序、以及逐字的 Gremlin 脚本就是全部契约。这四条主代码缺陷是它当场揪出来的：`getTask` 漏 `allowErrorBody`（§7 #101）、`HugeGraphSchema` 静态初始化顺序（§7 #102）、**HTTP 通道拼 `statements` 时漏 `body.add(item)`**（每条请求都会发出空语句数组，连得上也什么都写不进去，§7 #133）、**`bolt://` 的空 authority 被拼成 `http://:7474`**（§7 #134）。I-2 段另有 1 处与 Node 的**刻意偏离**：`vectorRows` 作用域（§7 #132）。⚠ 这一段另有 **2 条非 golden 的行为测试**（上游同步轮 3）：`HugeGraphClientTest.dropVerticesAdaptiveMaxRounds`（轮次上限自适应，要 51 轮才看得出与静态 50 的差别）与 `HugeGraphBackendTest.cleaningBatchDefaultsTo100`（清理批量默认 100，要**先铺库**才看得见 `limit(…)` 脚本）——两处都是 golden 的盲点，判据见 `03-parity-testing.md` §7.28 #236 |
| `core/deploy/GraphDeployerTest`（10 个方法 / 59 例）+ `core/deploy/DeployerGolden`（共用夹具） | `tests/graph-deployer-compat.test.js`（207 行 / 7 例，其中 `targetFromEnv` 三例已由 `DeployTargetsEndpointTest` 承接） | 批次 2C-2c：B 段 `resolveDeployDocument` 15 例（五种文档来源 + 版本回落链 + 错误文案）与 C 段 `deployGraph` 44 例（按 `backend` 分发、vectorStore 注入、非 `uri` 目标不被过滤、`buildPrebuiltVectorRows` 的锚点对齐与 `leafKey` 回落、闭合失败汇总、事件序列）。夹具内置 `FakeBackend` / `FakeVectorStore` / 假 embedder 与 `ScriptOutcome`-`BackendScript`-`EmbedScript` 三种脚本形状。**本轮从 golden 反查出两个真实缺陷**：`deployGraph` 多转发 `template` 键（§7 #119）、假后端在「只给 summary」时漏发 `connecting`/`done`（§7 #125，生成器侧） |
| `server/service/SshTunnelsTest`（7）+ `DeployProgressStateMachineTest`（3）+ `DeployRoutesEndpointTest`（3）+ `ServerBaselineReaderTest`（8）+ `server/service/DeployerRoutes`（共用夹具） | —（三份 `*-ssh-tunnel.js`、`runDeployJob` 的进度状态机、`readServerBaseline` 在 Node 的 49 个测试文件里**全部零覆盖**） | 批次 2C-2c：A 段隧道三通道（`exports` 映射 + `directUrl` 8 组 + `ensure` 35 组 + 单例复用）、D 段进度状态机 8 组脚本化事件流、E 段两个写端点 43 个路由场景（**43 全跑**，批次 2C-2b-2b 撤销了原先那 1 条延期）、F 段基线回读 4 种服务器状态。**每段 golden 的覆盖守卫恰好落在一个类**（同 §7 #118 的纪律）；另有 12 条**非 golden** 断言钉住 golden 照不到的地方：`NEO4J_SSH_DEBUG` 的严格字符串相等（golden 的 `hasDebug` 结构性恒 false）、transport 缺失时的 `IllegalStateException`、`readConfig` 在单例检查之前、注入的作业线程池同步收敛、未知 targetId 不建客户端、`ctx.hugegraphUrl` 优先于直连配置、边标签白名单顺序、**`remote` 通道在读取器缺席 / 抛错时静默降级**、**`readGraphState` 的 opts 键序 `uri,user,password,graphId` 与隧道地址覆盖**、**两条通道还原出的基线文档逐字节相同**（共用 `documentFromHugeGraph`）。**两个主代码缺陷由 E/F 段当场揪出**：`readServerBaseline` 顺序读（§7 #121）、`opts.url` 空串 vs `undefined`（§7 #122） |
| 批次 3A 的十个对拍类：`core/llm/offline/OfflinePathsGoldenTest`（7 个方法 / 36 例 golden）+ `OfflineModelErrorGoldenTest`（8/19）+ `OfflineModelConfigGoldenTest`（16/33）+ `OfflineEnvelopeGoldenTest`（8/33）+ `OfflineChatGoldenTest`（20/53）+ `OfflineEmbeddingGoldenTest`（14/43）+ `OfflineTransportGoldenTest`（13/18）+ `OfflineModelSurfaceGoldenTest`（3/3）+ `LlmRoutesGoldenTest`（13/19）+ `core/llm/RoutedLlmClientGoldenTest`（14/30）+ `core/llm/offline/OfflineModelGolden`（共用夹具） | 6 个 `tests/offline-model-*.test.js`（1177 行 / 60 用例）；`tools/llm-client.js` 与 `config/api-keys.js` 在 Node 侧**零覆盖** | 批次 3A：十段 A–moduleSurface，共 **116 个方法 / 287 例 golden**，由 `parity/dump-offlinemodel.js` 一次跑出。装载器 `OfflineModelGolden` 提供 `setEnv` / `offlineEnv` / `offlineInline` / `harness` / `activateOffline` / `capture` / `chatInner` / `embeddingInner` 等夹具：时钟固定在 `1794215411123`、随机数是 `0.1+(++c%7)*0.01` 的确定性序列（每例归零）、traceId 前缀化。每个类在 `@AfterAll` 里做**双向守卫**（`assertSectionSize` + `assertSectionCovered`）——golden 里多一条没用到的、或少一条没生成的，都当场红。🗑 **本行整批已删除**：内网信封连同这 10 个类、共用夹具与 287 例语料一起移出仓库。与公网有关的部分由 `core/llm/RoutedLlmClientTest`（10 例）、`core/llm/LlmRoutesTest`（9 例）、`core/http/JsUrlTest`（6 例）接替，不依赖语料（`03-parity-testing.md` §1） |
| `server/config/ServerConfigurationWiringTest`（3） | —（Node 无 DI） | 批次 3A-2 用 `ApplicationContextRunner` 把 `GraphBuilderServerConfiguration` **整张 Bean 图**拉起来（**非 web** 上下文，一个端口都不绑，沙箱里能跑）。⚠ 原第 2 条靠 `graph-builder.llm.mode=offline` 走 `/healthz` 四键——**内网信封删除后该属性不存在**。现在三条：① 默认属性下上下文 `hasNotFailed()` 且 18 个 Bean 齐、没有 `models` 自检残留；② 另挂 `ConfigDataApplicationContextInitializer` 真读 `application.yml`，验 Node 风格 env 名（`DEEPSEEK_KEY` / `QWEN_EMBEDDING_MODEL` / `KIMI_KEY` 留空）确实绑上，且默认 `LlmClient` 是 `RoutedLlmClient`——**#145 那类「文档承诺了 env 名但 yml 没绑」的缺陷只有这条能抓到**；③ 宿主自带 `LlmClient` Bean 时 `@ConditionalOnMissingBean` 让位（同时钉住 P2：`ExtractEngineFactory` 仍是 `GraphExtractorEngineFactory`，覆盖 `LlmClient` 不影响 `/extract`） |
| `server/web/HealthControllerTest`（**2**） | —（Node 的 `/healthz` 在 `server.js` 里，`tests/` 下**零覆盖**） | 批次 3A-2 曾钉三种形状（公网三键 / `MODEL_MODE` 非法值仍三键 / 离线四键且键序 `{mode,source,problems,chat,embedding}`）+ 反静默那条。⚠ **内网信封删除后只剩公网形状**，现为 2 例：① `/healthz` 与 `/api/health` 恒三键 `{ok,service,time}`、**不套** `{success,data}`、且 `models` 键**不存在**（探针若还在读 `.models.chat.enabled`，键缺失 ≠ 通道异常——`04-integration-guide.md` §8 的 ⑩e 自检）；② `time` 的 ISO-8601 口径（#147） |
| —（`server/adapter/ClasspathOfflineConfigStoreTest`（10）**已删除**） | —（Node 的 `BUILTIN_CONFIG_PATH` 随仓库发布，不存在「jar 里找不到内置配置」这个问题） | 🗑 批次 3A-2 给离线配置三级来源写的看门狗：sha256 钉住 jar 内那份与 Node 逐字节相同、只配 `MODEL_MODE=offline` 时 `describe()` 与 Node 实跑逐字节相同、`endpoint.timeoutMs` 必须是文件里的 300000（第三级真的生效）……内网信封整体删除后这些都不再存在，装配面回归并入 `ServerConfigurationWiringTest`（上一行） |
| 批次 3B-1 的**五个 core 对拍类**：`core/quality/GraphQualityToolsPlaceholderTest`（6 个方法 / A 段 35 例）+ `GraphQualityToolsNormalizeTest`（8 / B 段 60 例）+ `GraphQualityToolsGapsTest`（18 / C+D+D′ 共 64 例）+ `GraphQualityToolsFillTest`（20 / E+F 共 80 例）+ `GraphQualityToolsResolveTest`（16 / G 段 34 例） | —（Node 侧 `tools/graph-quality-tools.js` 在 49 个 `tests/*.test.js` 里**一个用例都没有**） | 批次 3B-1：`tools/graph-quality-tools.js` 七个纯函数的 **273 例 golden** 对拍（`parity/dump-qualitytools.js` 的 A–G 段）。共用夹具 `core/quality/QualityToolsGolden.java`——`template()` **直接读 golden 自带的 `template` 字段**（不在 Java 里重打一份夹具模板，否则「Node 改了夹具」会静默变成两侧各用一份）。每个类在 `@AfterAll` 里同时调 `assertSectionSize` 与 `assertSectionCovered`（双向守卫） |
| `server/service/ResolveEntitiesEndpointTest`（4）+ `FillGapsEndpointTest`（9） | —（Node 侧这两个路由**没有**测试） | 批次 3B-1：H 段 **33 个路由场景**（`resolve*` 13 / `fill*` 20），共用夹具 `server/service/QualityToolsRoutes.java`（`@TempDir` 铺三资产：`asset-a` 有模板 / `asset-b` **刻意没有** / `asset-c` 模板是 `{oops`；`StubLlm` 可切 `noRoute` / `reply(String)` / `failWith(...)` 并逐次记录 `Call(prompt, system, options)`）。**输入（`requestBody` 与 `url`）直接取自 golden**，所以扰动输入字段不会让测试变红、只有扰动输出才会（台账 #151，数据驱动对拍的固有属性）。`scrub` 把 `@TempDir` 擦成 `<work>/data` 与 Node 侧对齐；两个类各在 `@AfterAll` 里按前缀清点覆盖 |
| 批次 3B-2 的**八个 core 对拍类**：`core/quality/GraphAuditLimitsTest`（5 个方法 / A+B 段 16 例）+ `GraphAuditContentIndexTest`（7 / C 段 13 例）+ `GraphAuditDeterministicTest`（19 / D 段 41 例）+ `AuditPromptTest`（14 / E+F+G 段 46 例）+ `AuditPartitionTest`（12 / H 段 32 例）+ `AuditPromptPartitionTest`（7 / I 段 16 例）+ `GraphAuditMergeParseTest`（12 / J+K 段 60 例）+ `PartitionedAuditTest`（10 / L 段 23 例） | `tests/graph-audit.test.js`（310 行 / 22 例） | 批次 3B-2：`tools/graph-audit.js` 全模块的 **247 例 golden** 对拍（`parity/dump-graphaudit.js` 的 A–L 十二段）。Node 那 22 例被覆盖为**超集**（同一批夹具另加边界）。共用夹具 `core/quality/GraphAuditGolden.java`——`template()` 与 `minimalTemplate()` **直接读 golden 自带的字段**，`indexRecord` 的 `content`/`hasContent` 与 `partitionFull` 的 `rawId` 各自处理 V8 键序与 `undefined → null`，`concatQuirkDoc(...)` 复刻生成器的 `concat` 夹具事故。L 段的编排靠注入 `Sleeper`（记退避序列）与 `Runnable::run` 的 executor **同步跑完**，不引入真实等待。八个类各在 `@AfterAll` 里同时调 `assertSectionSize` 与 `assertSectionCovered` |
| **（本轮已下线）** `server/service/AuditEndpointTest`（6 个方法 / 24 场景） | —（Node 侧 `/audit` 路由**没有**测试） | 批次 3B-2：M 段 **24 个路由场景**（14×200 / 4×400 / 2×404 / 4×500），共用夹具 `server/service/GraphAuditRoutes.java`（约 470 行，仿 `QualityToolsRoutes`）。三处值得记：`StubLlm` **先记录再抛**（镜像 Node 假 client 的行为，否则 `llmCallCount` 21 → 15）、内部 `SyncAuditService extends GraphAuditService` 覆写两参 `audit` 以注入 `sleeper(noop)` + `executor(Runnable::run)`、`call()` 的三段 catch 把非 `GraphBuilderException` 折成 500 / `ORG_GRAPH_ERROR`（镜像 `GlobalExceptionHandler.onUnexpected`，于是 #152 的 NPE 与 Node 的 500 落在同一出口）。`assertSystemPromptSet()` 额外比对 golden 的 `llmSystems` 与 `llmOpts`，`assertPrefixCovered("audit", 24)` 守覆盖。**输入取自 golden**（同 #151） |
| **（本轮已撤回）** 批次 3C-1 的**六个 core 对拍类**：`core/eval/EvalCanonicalTest`（5 个方法 / A+B 段 41 例）+ `EvalLoadGraphTest`（5 / C+D 段 34 例，含附属的 `scaffoldKeys` section）+ `EvalCasesTest`（7 / E 段 15 例）+ `EvalDeriveValidateTest`（10 / F+G 共 34 例）+ `EvalSaveLoadTest`（7 / H 段 20 例）+ `EvalActionSummarizeTest`（4 / I 段 26 例，含附属的 `summarize` section） | —（Node 侧 `tools/eval-dataset-tools.js` 在 49 个 `tests/*.test.js` 里**一个用例都没有**） | 批次 3C-1：`tools/eval-dataset-tools.js` 全模块的 **170 例 golden** 对拍（`parity/dump-evaldataset.js` 的 A–I 十一段（生成器编号到 J，J 是路由面））。共用夹具 `core/eval/EvalDatasetGolden.java`（662 行）——`fixture()` / `fixtureConstant()` **直接读 golden 自带的 11 份文档 + 2 个 manifest 常量**，`buildFixtureTree` 与生成器逐目录同构（含「目录名≠asset_id」「两个 custom 目录声称同一个 asset_id」「有目录但没 manifest」三种扫描分支）。E 段的驱动方式与生成器一致：`buildCases` 没有导出，只能经「临时铺一份资产 + `deriveEvalDataset`」间接驱动，每例一棵一次性目录。H 段是**有序的文件系统脚本**，整个类共用一个 `@TempDir` 并按 `@Order(1..7)` 跑；唯一的时序依赖（`loadEvalDataset` 按 mtime 倒序）两侧都用「显式钉 mtime」消除（生成器 `fs.utimesSync`、Java `pinMtime`）。`publicApiNames()` 用反射钉住导出面与 Node 的 12 项一致。六个类各在 `@AfterAll` 里同时调 `assertSectionSize` 与 `assertSectionCovered`（双向守卫） |
| **（本轮已撤回）** `server/service/EvalDatasetEndpointTest`（6 个方法 / 27 场景） | —（Node 侧 `/eval-dataset` 路由**没有**测试） | 批次 3C-1：J 段 **27 个路由场景**（12×200 / 7×400 / 4×404 / 1×409 / 2×422 / 2×500），共用夹具 `server/service/EvalDatasetRoutes.java`（468 行，仿 `GraphAuditRoutes`）。三处值得记：**场景之间有先后状态**（`evals/` 由前一个场景写出来），所以 `RESET` / `PREPARE_CORRUPT` / `filesAfter` 三个开关逐场景照抄生成器、测试类按 `@Order(1..6)` 跑，`assertScriptConsistent()` 反过来守「开关里的名字都真实存在」；harness 只装 `EvalDatasetService` 一件，`OrgGraphController` 的其余七个依赖全传 `null`（零模型调用）；`requestBody` 要先 `unscrub`（`<work>` → `@TempDir`）再解析，因为 `loadDirMissing` 的 `outputDir` 是 golden 里的哨兵路径。`WORK_SENTINEL = "<work>"`（**不带 `/data`**，与 `GraphAuditRoutes` 的 `"<work>/data"` 不同）|
| **（台账 #298 已删除）** 批次 3C-2 的**三个 core 对拍类**：`core/generate/GeneratePromptTest`（8 个方法 / A 段 46 例）+ `GenerateSystemPromptTest`（3 / B 段 11 例）+ `GenerateParseTest`（9 / C 段 56 例） | —（Node 侧 `buildGeneratePrompt` / `generateOrgDocument` 在 49 个 `tests/*.test.js` 里**一个用例都没有**） | 批次 3C-2：`routes/org-graph.js` 两个导出的 **113 例 golden** 对拍（`parity/dump-generate.js` 的 A–C 三段，D 是路由面）。共用夹具 `core/generate/GenerateGolden.java`——`template(key)` / `defaultRules()` / `descriptionOf()`（`__undef__` 哨兵 → `MissingNode`）/ `contextOf()`（golden 存的是 `JSON.stringify` 后的**字符串**，要再解一层）。三处值得记：①**每条 system 用例顺带断言 `prompt` 的行数**，把「system 的分支判定」与「prompt 的分支判定」钉在同一条用例上（两侧各算各的，见 `GeneratePrompt.isIncremental` 与 `OrgDocumentGenerator.isCreateMode` 的注释）；②`assertExactlySixDistinctSystems()` 断言四句 system **两两不同**且 golden 里出现过的 system 恰好是这四句；③抛错用例断言 Java 侧是 `NullPointerException` / `UnsupportedOperationException`、golden 侧记 `throws.name=="TypeError"` 且 message 已折成 `<internal>`（V8 文案不是契约）。三个类各在 `@AfterAll` 里同时调 `assertSectionSize` 与 `assertSectionCovered`（双向守卫） |
| **（台账 #298 已删除）** `server/service/GenerateEndpointTest`（10 个方法 / 56 场景） | —（Node 侧 `/generate` 路由**没有**测试） | 批次 3C-2：D 段 **56 个路由场景**（44×200 / 9×400 / 4×404 / 3×500 / 1×502 / 3×503），共用夹具 `server/service/GenerateRoutes.java`（465 行，仿 `GraphAuditRoutes`）。**模型是纯数据驱动回放**：golden 的每条 `llmCalls[]` 记 `{prompt, system, opts, reply, throws}`，`StubLlm` 按次序消费 `reply`/`throws` 并把实际发出的 `(prompt, system, options)` 逐字回比 ⇒ 「哪个场景喂了哪段回复」由 Node 侧录制决定，Java 不可能靠手写夹具把分叉掩盖掉。`@AfterAll` 除双向覆盖守卫外另跑**模型调用总量守卫**（`llmCallCount` / `llmSystems` / `llmOpts` 三个全局字段）。`generated_at` 走真实时钟，两侧按同一规则擦成 `<iso>` 并各自统计**出现次数**与**合法 ISO 次数**（回复自带 `generated_at:'OLD'` 时 `Object.assign` 覆盖回来但**键位不变**，只擦值看不出差别）。`generateWrongMethod`（golden 里唯一一条 GET）**不打控制器**：控制器不是 MVC 装配，打过去只会得 200 反而掩盖映射缺失，改成用反射断言 `OrgGraphController.generate` 只有 `@PostMapping("/generate")` |


| 批次 3D-1a 的**两个 core 对拍类**：`core/extract/ExtractChunkerTest`（9 个方法 / A 段 57 例）+ `ExtractDigestTest`（6 / B 段 24 例） | —（Node 侧零覆盖：`routes/org-graph.js` 的 `chunkContent` / `buildExtractDigest` / `read`·`upsertExtractCheckpoint` / `pruneExtractCache` / `set`·`getExtractProgress` 在 49 个 `tests/*.test.js` 里**一个用例都没有**） | 批次 3D-1a：**81 例 golden**（A 分块 57 / B 摘要 24）。共用夹具 `core/extract/ExtractGolden.java`（`arg()` 把 `__undef__` 哨兵折成 `MissingNode`、`stringList` / `intList` / `flag` 三种入参解码、`DIGEST_FLAGS` 三个布尔结论键）。两个类都在 `@AfterAll` 里同时调 `assertSectionSize` 与 `assertSectionCovered`（**双向**守卫） |
| 批次 3D-1b 的**四个 core 对拍类**：`core/source/SourceModelFromRowsTest`（14 个方法 / A 段 60 例）+ `SourceModelFromPathRowsTest`（10 / B 段 36 例）+ `SourceModelValidateTest`（7 / C 段 20 例）+ `core/projection/PathTreeMapperTest`（14 / D 段 74 例）+ `core/source/SourceModelNormalizeTest`（10 / E 段 28 例） | —（Node 侧零覆盖：`tools/source-model.js` 的 `fromRows` / `fromPathRows` / `validate` / `normalizeColumnMap` 与 `tools/id-tree-mapper.js` 的 `buildDocumentFromPathTree` 在 49 个 `tests/*.test.js` 里**一个用例都没有**） | 批次 3D-1b：**218 例 golden**、**48** 个方法。共用夹具 `core/source/SourceBuildGolden.java`（263 行）：`args(section,name)` 反解实参并把 `@template:v4` 哨兵换成 `fixtures/template.intent.v4.json`、`assertCase` 归一时钟（ISO → `<ts>`）后逐字比、**`assertCaseRaw` 不归一**（专给 4 例显式时间戳：`fromRows.importedAtExplicit` / `fromPathRows.importedAtExplicit` / `normalize.sourceFileImportedAtExplicit` / `normalize.idempotentOnFullModel`）、`assertTotal` 守住 `total == 五段之和 == 218`。五个类都在 `@AfterAll` 里跑 `assertSectionSize` + `assertSectionCovered`（**双向**守卫）。⚠ `assertThat(ObjectNode)` 会解析成 `AbstractIterableAssert`、**没有 `doesNotContain(String)`** ⇒ 比字符串要 `assertThat(Json.write(node))` |
| `server/service/ExtractCacheStoreTest`（4 个方法 / C 段 36 步）+ `ExtractProgressRegistryTest`（4 / D 段 18 步）+ `ExtractProgressEndpointTest`（4 / E 段 12 场景） | —（同上） | 批次 3D-1a：C/D/E 三段 **66 例**，都是**有序脚本**（后一步依赖前一步留下的盘上 / 内存状态），因此每段在**一个 `@TempDir`、一个测试方法**里按 golden 的 `<section>Steps` 顺序跑完，末尾再 `assertStepOrder` 对拍顺序本身。⚠ **Java 侧不重写任何夹具**：每一步「往盘上摆什么、调哪个函数、参数是什么」全部来自 golden 的 `prepare` + `script` / 全实参 / `setup`，由 `ExtractRoutes.prepareCacheDir` 与 `runCacheOp` **解释执行** ⇒ 夹具不可能与生成器分叉（直接堵住 #167 那条盲区）。三个类各 guard **自己那一段**（`ExtractRoutes.COVERED` 是类级静态 map、三类共用，段名不同所以不串）。E 段的 `generateWrongMethod` 式反射断言这里换成：`jobId` 缺参数 / 空参数都 **404**（不是 400），且 404 的码与文案是契约 |
| `server/service/ExtractEndpointTest`（**1** 个方法 / F 段 **96** 场景） | —（同上） | 批次 3D-3：一个 `@Test` 按 golden 顺序跑完 96 例（**顺序即契约**：断点缓存与进度表都是有状态的），每例比 **11 个断言面**——HTTP 状态 / `data` 键序 / `entities` / `relations` / `stats` / `resume` / `mode` / `sourceModel` / `validation` / `cacheAfter`（**遍历全部资产**，因为摘要键与缓存目录不是同一个东西）/ `progressAfter`；`@AfterAll` 跑 `assertSectionSize("extract")` + `assertSectionCovered("extract")` 双向守卫。夹具 `ExtractRoutes.java` 593 → **1113 行**：F 段解释器（`extractHarness` / `runExtractPrepare` 的 `rmCache`·`mkdirCache`·`seedCache` 三算子 / `cacheSnapshot` / `callExtract`）+ 两个桩（`ScriptedLlm` 按 `script` 逐条回放、`ScriptedEngines` 顶掉 `ExtractEngineFactory`）+ `scrubIsoAny`（**按值形状擦** ISO 时间戳，与 C 段只认 `updatedAt` 键名的 `scrubIso` 是两套，擦除与计数一起做）|

测试资源：

- `graph-builder-core/src/test/resources/fixtures/template.intent.v4.json` —— 真实生产模板（35KB），
  用于「全量模板零错误零警告」的回归。
- 🗑 `graph-builder-core/src/test/resources/parity/offlinemodel-golden.json`（十段 A–moduleSurface
  共 287 例）、`core/src/test/resources/fixtures/offline-model.json`（Node 那份内置配置的逐字节
  副本）与 `server/src/main/resources/config/offline-model.json`（运行时第三级来源）**已随内网信封
  模块整体删除**，「改一处必须改三处」这条纪律同时作废。
  删除前的复算方式留在 `03-parity-testing.md` §3.14 / §3.15（已标 🗑）。
  由 `parity/dump-golden.js` 生成，数据变更后重新生成。
- `graph-builder-core/src/test/resources/parity/enhance-golden.json`（133KB）与
  `graph-builder-server/src/test/resources/parity/enhance-routes-golden.json`（57KB）——
  由 `parity/dump-enhance.js` 一次跑出的两份子集。golden 走测试资源文件而不是内联字面量：
  单个提议条目就有 30+ 个字段、七类任务同时命中时一份报告上千行，内联会让用例变成
  一万行字符串拼接，改一次 Node 就得手改期望值（沿用 `parity/golden.json` 的既有先例）。
- `graph-builder-core/src/test/resources/parity/apply-golden.json`（244KB）与
  `graph-builder-server/src/test/resources/parity/apply-routes-golden.json`（62KB）——
  由 `parity/dump-apply.js` 一次跑出的两份子集（`--core-out` / `--routes-out`）。
  `applySessionShape` 一段**两份都写**：它由 enhance 提议链产出（属路由面），但 core 的
  `ReviewApplyTest` 手搓条目时要以它为准，放两处省得跨模块读文件。断言落在
  `ReviewApplyEndpointTest`。
- `graph-builder-core/src/test/resources/parity/docparse-golden.json`（48KB）与
  `graph-builder-server/src/test/resources/parity/docparse-routes-golden.json`（**710KB**）——
  由 `parity/dump-docparse.js` 一次跑出的两份子集（`--core-out` / `--routes-out`）。
  路由面那份之所以有 700 多 KB，是因为 **65 个场景**（批次 2D-1 的 51 个 + 2D-2 的 G 段 14 个）
  里每个都带**整份响应体**与 `after.tree`（导出端点要证明「没有写盘副作用」，只能把目录树
  快照下来比）；G 段那 14 个还各带一份完整解析结果（`sample-formats.xlsx` 一个就有 41×6 格）。
- `graph-builder-core/src/test/java/.../source/DocParseGolden.java` —— 批次 2D-1 的
  golden 装载器（public，跨包共用）：`segment(group, name)` 取一段，另有
  `row` / `model` / `list` / `conflictModel` / `template` 五个夹具构造器。
  段内的 `data` / `error` / `after` / `headers` 都是 **`JSON.stringify` 后的字符串**，
  需先 `Json.read` 再取子键。
- `graph-builder-server/src/test/java/.../service/DocParseRoutes.java` —— 路由面夹具，
  与 `ApplyRoutes` / `EnhanceRoutes` 同样的「两份构造器逐字段对应」处境（不共用 test-jar，
  理由见上一条）。`StubLlm` 记录每次调用的 `{prompt, system, maxTokens}`，
  于是「相关性评估的 LLM 契约」是可断言的而不只是「跑通了」。
  `Harness.controller()` 返回**真实**的 `OrgGraphController`，导出端点的响应头因此是
  Spring 真装配出来的，不是测试里手搓的。批次 2D-2 追加 `BIN_FIXTURES` / `fixtureBytes(name)` /
  `fixtureBody(name)` / `binaryHarness(dataDir)` 四个入口：G 段的请求体就是把夹具读成 base64，
  与 `parity/dump-docparse.js` 的 `fixtureBase64` **读同一份字节**——两侧解码的不是同一个文件，
  对拍就没有意义。
- `graph-builder-core/src/test/resources/parity/deploy-golden.json`（110KB）与
  `graph-builder-server/src/test/resources/parity/deploy-routes-golden.json`（23KB）——
  批次 2C-1，由 `parity/dump-deploy.js` 一次跑出的两份子集（`--core-out` / `--routes-out`）。
  core 子集含 A–F 六段（`treeRows` 14 / `sceneRows` 19 / `vectorRows` 10 / `materials` 11 /
  `closure` 45 / `baseline` 9），server 子集含 G 段（`targets` 17 组 + `routes` 14 个场景）。
  **G 段用假凭据**（`golden-user` / `hg-password` / `mv-token` 等）：`targetFromEnv('remote')`
  会经 `envRaw()` 读到 Node 仓库真实的 `.env`，不覆盖就会把生产口令写进提交的 golden。
- `graph-builder-core/src/test/resources/parity/graphbackend-golden.json`
  （**1.06MB / 1110680 字节**，md5 `61f7b596b6d0dd84b49612ae805c5671`）——
  批次 2C-2b-1 + 2C-2b-2a + **2C-2b-2b**，由 `parity/dump-graphbackend.js`（**2549** 行）产出
  （**只有 core 子集**：这几批都没有新增路由面端点）。九段 A–I 共 **305 条**
  （`hgClientConfig` 24 / `hgRequest` 76 / `hgGremlinScripts` 23 / `hgBatch` 49 /
  `hgSchemaStatic` 29 / `hgSchemaFlow` 24 / `hgDeploy` 27 / `neo4jStatic` 6 /
  **`neo4jDeploy` 42** / `backendContract` 5），已**无 `defer` 项**。
  H 段的 27 条里 7 条走通了「闭合校验成功」路径，靠的是生成器内那个
  最小内存 HugeGraph 模拟器（顶点与边真的存下来，计数由实际写入算出）。
  **I-2 段（`neo4jDeploy` 42 条）是动态对拍**：Node 侧替换 `require.cache` 里的
  `neo4j-driver`、Java 侧注入 `Neo4jDriver.Factory`，两边的假 driver 都只做三件事——
  记录调用、按脚本回响应、统计 session / tx 生命周期。语句先按 `classOf` 归类成约 14 类，
  每类一个响应队列，**耗尽后回该类的中性默认值**（count→0、ref→`{empty:0,missing:0}`、
  页→空页、索引→空列表），因此循环一定终止；计数队列由 `closure.buildExpectedClosure` 的
  产物**反推**，「闭合成功」那几条不需要手调魔数（魔数一旦与行构建口径漂移，golden 就只剩
  记录失败的价值）。`waitIndexOnline` 的 2s 轮询与 `readPaged` 的 1.5s 退避改用**记录型
  sleeper**（真等的话「120 轮超时」那条要跑 240s），延时序列一并进 golden；事件时钟是
  「每执行一条语句 +1 tick」，于是 `summary.durationMs` 恒等于本次部署发出的语句条数。
  与 `deploy-golden.json` 的差别有两处：**没有字符串化那一层**（`deploy-golden` 里
  `targets.<name>` 存的是 `JSON.stringify` 后的串，这份全是真对象），以及**事件时钟**——
  `Date.now()` 由「出站请求次数」驱动（每请求 +1ms），于是 `waitTask` 的轮询次数可复现。
  装载器是 `core/backend/GraphBackendGolden.java`（详见 `03-parity-testing.md` §3.12）。
- `graph-builder-core/src/test/resources/parity/vectorstore-golden.json`（379KB，328 个用例）——
  批次 2C-2a，由 `parity/dump-vectorstore.js`（1407 行）产出（**只有 core 子集**：那批没有
  路由面端点）。九段 A–I：响应归一化 51 / collection schema 与鉴权头 14 / 实体映射 28 /
  客户端错误码矩阵与请求体 35 / 双游标翻页 14 / store 行为 57 / 向量存储契约 20 /
  embedding 纯函数 66 / embedding 流程 43。装载器是 `core/vector/VectorStoreGolden.java`
  （详见 `03-parity-testing.md` §3.11）。
- `graph-builder-core/src/test/resources/parity/deployer-golden.json`（229KB，
  md5 `507df6c8986a56b1854052dda6e2ed4c`）与
  `graph-builder-server/src/test/resources/parity/deployer-routes-golden.json`（135KB，
  md5 `c4d99bb685f0ccc1490571ec661faf39`）—— 批次 2C-2c，由 `parity/dump-deployer.js`
  （1293 行）一次跑出的两份子集（`--core-out` / `--server-out`）。core 子集含 B+C 两段
  （`resolve` 15 / `orchestrate` 44），server 子集含 A+D+E+F 四段（`tunnels` 3 通道 /
  `steps` 8 / `routes` 43 / `baseline` 4），共 **117 条**，**已无 `defer` 项**
  （`previewRemoteBaselineOk_DEFERRED_2C2b2b` 那条在批次 2C-2b-2b 撤销并真跑通；键名里的
  `_DEFERRED_2C2b2b` 后缀是历史痕迹——改名会动 golden 字节与 md5，故沿用）。
  已实测可复现：重跑后两份
  golden 的 md5 与提交版本一致。装载器是 `core/deploy/DeployerGolden.java` 与
  `server/service/DeployerRoutes.java`（详见 `03-parity-testing.md` §3.13）。
  **A 段是对象、D/E/F 段是紧凑串**（`JSON.stringify` 后的文本），两种形状并存是照抄
  dump 脚本的 `compact(...)` 用法，装载器分别提供 `tunnel(name)` 与 `stepCase` /
  `routeCase` / `baselineCase`。
- `graph-builder-core/src/test/java/.../backend/DeployGolden.java` —— 批次 2C-1 的 golden
  装载器（public，跨 `backend` / `source` 两个包共用）：`segment(group, name)` 取一段，另有
  `template` / `treeDoc` / `cleanDoc` / `embedded` / `sceneFixture` / `sceneDoc` /
  `serverVertices` / `serverEdges` / `serverInput` 等十余个夹具构造器。
- `graph-builder-server/src/test/java/.../service/DeployerRoutes.java` —— 批次 2C-2c 的
  A/D/E/F 四段夹具（约 950 行），四个测试类共用。四个假实现各有不同的取舍，都是被 Node 的
  实现细节逼出来的：`FakeTunnelTransport`（三个方法恰好对应 Node 的三次 socket 操作，
  日志记成 golden 里的 `net[]` / `ssh[]`，状态机仍由 `SshTunnels` 真跑）、
  `ScriptedBaseline`（`ServerBaselineReader` 的注入点，替掉 HugeGraph 客户端）、
  `ScriptedBackend`（E 段要跑**真的** `GraphDeployer`，只把最外层「写库」换掉）、
  `ScriptedOrchestrator`（D 段反过来：要跑**真的** `runDeployJob`，把整个编排换成脚本化事件流）。
  `Harness` 把时钟 / 随机数 / 线程池全部注入，后台作业改成**同步执行**（`Runnable::run`），
  于是「POST 返回时作业已收敛」，不必像 Node 侧那样 `settle(12)` 轮空转；
  `current` 字段是可热切的编排器（service 拿到的是读它的间接 lambda），D/E 两段因此共用一套装配。
- `graph-builder-server/src/test/java/.../service/DeployRoutes.java` —— 路由面夹具，与
  `ApplyRoutes` / `EnhanceRoutes` / `DocParseRoutes` 同样的「不共用 test-jar」处境。
  两个入口值得单独记：`envCases()`（17 组，键名与 dump 脚本的 `ENV_CASES` 完全一致，
  且**键序**也一致——凭据常量刻意用有序 Map，`Map.of` 的迭代顺序未定义会让逐字节比对随机失败）
  与 `controller(DeployService)`（其余四个依赖传 **null**，故意钉住「这两个端点不碰资产存储」，
  哪天真去读了测试会 NPE 而不是悄悄通过）。
- `graph-builder-core/src/test/resources/parity/{jsnums-golden,ssf-golden,ssf-table-golden}.tsv`
  —— 批次 2D-2 的三份**语料**（3264 / 9295 / 82 行），由 `parity/nums.js`、`parity/ssf.js`、
  `parity/tables.js` 在 Node 侧实跑产出，格式是 `kind \t key \t value [\t param] \t expected`。
  与 `*-golden.json` 的区别：那几份是「场景 → 响应体」，这三份是「输入 → 单个字符串」，
  一行一条、便于逐行 diff。`tables.js` **必须先于** `ssf.js` 跑（后者要把 `SSFImplicit` 的串
  追加进语料），重跑方式见 `03-parity-testing.md` §3.9。
- `graph-builder-server/src/test/resources/fixtures/`（`sample*` 与 `vq-*` 两组，
  `.{xlsx,xls,docx,pdf}`）—— **35 个二进制夹具 / 841371 字节 ≈ 822KB**（提交进仓库；
  ⚠ 同目录另有 3 个 `.json` 文档夹具不在此列），
  由 `parity/build-binary-fixtures.js`（**687 行**）生成：
  **2D-2 那组 14 个 `sample*`**——7 个 xlsx/xls（功能树、41 种数字格式、1904 纪元、
  2005 行触发 `dataTruncated`、错误码/公式/超长格/空表/隐藏行列/缺格的边界表、
  删掉 `<dimension>` 逼出 refguess、BIFF8 老格式）、2 个 docx（全要素 + 只有空段落 → 422）、
  2 个 pdf（两页文本 + 无文本扫描件 → 422）、3 个 corrupt（截断的 ZIP / 非 ZIP 字节 / 非 PDF 字节）。
  **V2b 追加 18 个 `vq-*`**（只被 `dump-vectorqa.js` 的 B 段读，G 段一个都不碰）——
  `vq-numbers`（`-0` / `1e21` / `1e-7` / `0.1+0.2` / `MAX_VALUE` / `MIN_VALUE` / 超 2^53 整数 / 布尔）、
  `vq-headers` 与 `vq-headerraw`（表头是数字 / 布尔 / null / 带空格 / 带 U+00A0 / 带换行
  ⇒ `String(v).trim()` 的六种输入，以及**数据行不 trim** 的对照）、`vq-datarow`、
  `vq-shortrows`（`defval:''` 补齐）、`vq-blankrow`（范围内空行**保留**）、
  `vq-nocells` / `vq-refaway` / `vq-noref`（`!ref` 的三种坏形状，台账 **#232**）、
  `vq-formulas`（有缓存值取缓存值；**只有 `<f>` 没有 `<v>` ⇒ 整格丢弃**）、
  `vq-errors`（8 个错误码，**只有 `#NULL!`（码 0）落 JSON `null`**）、`vq-nan`、
  `vq-dates`（序列号**不**格式化）、`vq-textlike`、`vq-multisheet`（表序与表名原样）、
  `vq-hidden`（隐藏行列**照样进结果**）、`vq-chain`（`readWorkbook` → `summarizeSheets` →
  `getSheet` 三段链路）、`vq-legacy.xls`（BIFF8 与 xlsx **同形**）。
  **V7 追加 3 个 `vq-routes*`**（只被 `dump-vectorqa.js` 的 **L 段**读，B / G 两段一个都不碰）——
  `vq-routes.xlsx`（路由面的**源表**：8 行 / 5 列，含跨 ID 同文本、空查询列、`无` 空值、
  `；` 多值、意图标记列的是/否，**外加第二张表** ⇒ 钉 `summarizeSheets` 两表与
  `config.sheet` 不自动补的那条分支）、`vq-routes-testset.xlsx`（路由面的**测试集**：4 行，
  1 条负样本 + 1 条多期望 ID ⇒ 钉 `parseTestset` 与库外评测的入口形状）、
  `vq-routes-blank.xlsx`（只有一张**没有任何格子**的表 ⇒ 钉 `headers:[]` / `rows:[]`
  那条「空表也能建成任务」的分支）。
  ⚠ 两组夹具**刻意不合并**：B 段钉的是 `sheet_to_json` 在 `raw` 默认 true 下的**原始值**，
  G 段钉的是 `sheet_to_csv` 的**渲染值**，同一份字节在两边的期望**不同**
  （`45306.333…` vs `"2024-01-15 08:00"`）⇒ 混在一张表里，改一边必然碰坏另一边。
  ⚠ 错误格必须用**数值码** `{t:'e', v:0x00}` 写（用字符串 `v:'#NULL!'` 写出来读不回错误类型）。
  生成器是**确定的**
  （SheetJS 的 `XLSX.write` 实测逐字节确定，jszip 与手写 PDF 都喂固定 `date`），
  所以重跑不会让 golden 失效；隐藏行列是写完后用 JSZip 回头 patch `sheet5.xml` 打上去的
  （SheetJS 的 write 路径本身会丢掉 hidden，§7 #79）。
- `graph-builder-server/src/test/java/.../service/XlsxProbe.java` —— 测试用的 xlsx 读回器
  （public，纯 JDK：`ZipInputStream` + DOM 解析 `sharedStrings.xml` / `sheet1.xml`），
  产出 `[{name, aoa}]`。存在的理由是**对拍口径**：xlsx 字节流注定与 Node 不同，
  所以比的是「读回后每格相同」。它同时是 `SimpleXlsxWriterTest` 与
  `SourceModelExportEndpointTest` 的断言基座，且不引入任何测试期依赖。
- `graph-builder-server/src/test/java/.../service/EnhanceRoutes.java` —— server 侧自己的
  golden 装载器 + 夹具构造器，与 core 的 `EnhanceGolden` **不共用**：Maven 的 test-jar 依赖
  会把 `maven-jar-plugin` 拖进 `mvn test` 生命周期，而本机仓库里没有这个插件（见 README
  「已知限制」）。两份夹具构造器逐字段对应，改一处必须同步另一处。
- `graph-builder-server/src/test/java/.../service/ApplyRoutes.java` —— 批次 2B-2 的路由面夹具：
  装载 apply golden + 铺三资产目录树（asset-a 模板/草稿/源表齐全、asset-b 只有模板、
  asset-c 只有草稿）。**复用** `EnhanceRoutes` 的归一器（同一套 ID 与时间戳口径，另加
  `applyId` 与归档草稿文件名）、`tree()`、`harness()`，只把夹具树构造器换成
  `EnhanceRoutes.Fixture` 的一个实现。注意它的 `conflictModel()` 与
  `EnhanceRoutes.conflictModel()` **不是同一张表**（这份每行带完整菜单路径，10001 行多
  `capabilityRefs` 与 `jumpParam`），因为 apply 的草稿必须与源表同源。
- `graph-builder-core/src/test/resources/parity/qualitytools-golden.json`（256KB / 301 行，
  md5 `11fd0bd1ec53054ce998d53ecd8eded3`）与
  `graph-builder-server/src/test/resources/parity/qualitytools-routes-golden.json`
  （46KB / 340 行，md5 `a1f8ae42187b2448cb60417a45a9f494`）—— 批次 3B-1，由
  `parity/dump-qualitytools.js`（767 行）**一次跑出的两份子集**（`--core-out` / `--routes-out`
  必须一起给）。core 子集含 A–G 段 + `promptLineCounts` 共 **273 例**，server 子集含 H 段
  **33 个路由场景**；两份都自带 `caseCounts`，Java 侧的 `assertSectionSize` 直接读它。
  已实测可复现：连续两跑逐字节相同。core 侧另存了一份 `template` 字段（H 段与 D 段共用同一份
  夹具模板），`QualityToolsGolden.template()` 直接读它而不是在 Java 里重打。
  复算方式与八段的逐段说明见 `03-parity-testing.md` §3.16。
- `graph-builder-core/src/test/resources/parity/graphaudit-golden.json`（232KB / 288 行，
  md5 `37adabe2834d14fc837883a6ecee8a38`）—— 批次 3B-2，由
  `parity/dump-graphaudit.js`（1248 行）生成。core 子集含 A–L 十二段共 **247 例**，
  自带 `caseCounts`，Java 侧的 `assertSectionSize` 直接读它。已实测可复现：连续两跑逐字节相同。
  ⚠ **`graphaudit-routes-golden.json`（443KB / M 段 24 个路由场景）与
  `GraphAuditRoutes.java` 已随 `/audit` 端点下线删除**；本份 A–L 内核 golden 继续保留，
  因为 `GraphAudit` 内核仍被 `/audit-stream` 复用。复算方式见 `03-parity-testing.md` §3.17。
- **（已删除，本轮下线）** `graph-builder-core/src/test/resources/parity/evaldataset-golden.json`
  （388KB）与 `graph-builder-server/src/test/resources/parity/evaldataset-routes-golden.json`
  （40KB）、夹具 `EvalDatasetRoutes.java`、helper `EvalDatasetGolden.java` 及全部 eval 测试类：
  评测数据集功能已整体撤回（`EvalDatasetTools` / `EvalDatasetService` 同步删除）。
- `graph-builder-server/src/test/java/.../service/QualityToolsRoutes.java` —— 批次 3B-1 的
  路由面夹具，与 `ApplyRoutes` / `EnhanceRoutes` / `DocParseRoutes` / `DeployRoutes` 同样是
  「不共用 test-jar」的处境。三处值得记：`buildFixtureTree` 的**三资产**设计
  （`asset-a` 有模板 / `asset-b` 刻意没有 / `asset-c` 模板是 `{oops`，正好覆盖
  「模板缺失在 `/resolve-entities` 被吞掉、在 `/fill-gaps` 是 500」这处不对称）、
  `StubLlm` 可热切三种状态（`noRoute` / `reply(String)` / `failWith(GraphBuilderException)`）
  并逐次记录 `Call(prompt, system, options)`、以及 `scrub` 把 `@TempDir` 擦成 `<work>/data`
  与 Node 侧的 `<work>` 对齐。**输入取自 golden**（`call(harness, name)` 直接读
  `requestBody` 与 `url`），所以只有输出字段被钉住（台账 #151）。
- **（已删除，台账 #298）** `graph-builder-core/src/test/resources/parity/generate-golden.json`（213KB / 892 行，
  md5 `8086e54ff27727c4a2afeeb7167fff28`）与
  `graph-builder-server/src/test/resources/parity/generate-routes-golden.json`
  （291KB / 689 行，md5 `57813cdb2b7d40488d5cdbe850d2ca39`）—— 批次 3C-2，由
  `parity/dump-generate.js`（824 行）**一次跑出的两份子集**。core 子集含 A–C 三段
  共 **113 例**（prompt 46 / system 11 / parse 56）+ 14 份模板夹具，server 子集含 D 段
  **56 个路由场景** + 注册表 + `routeTemplateSpecs` + 用到的 4 份模板；两份都自带 `caseCounts`，
  Java 侧的 `assertSectionSize` 直接读它。已实测可复现：换两个不同的 `--work-dir`
  连跑两遍逐字节相同。routes 那份体积大是因为**每条场景都把整段 prompt 录进去了**
  （录制回放的必要代价，别为了体积瘦身——瘦身后「prompt 分叉」就再也测不出来）。
  复算方式与四段的逐段说明见 `03-parity-testing.md` §3.19。
- **（已删除，台账 #298）** **`parity/emit-generate-prompt.py`（573 行）与 `parity/emit-org-document-generator.py`（289 行）**
  —— 批次 3C-2 新增的**首批两个字面量提取脚本**（批次 3E-1 又加了第三个
  `parity/emit-nodereview-text.py`，见下），它们**生成整个 Java 文件**
  （`core/generate/GeneratePrompt.java` 与 `OrgDocumentGenerator.java`）。
  做法是从 golden 的五个「裸模板」用例（`textV4Create` / `textIgCreate` / `textGeneric` /
  `textV4Incremental` / `textIgIncremental`——裸模板只有 `template_id` + `template_version`，
  于是那几段 prompt **只剩静态文案与固定 few-shot**）里做切片提取，注释里的用例数也从
  golden 的 `caseCounts` 取。脚本内嵌断言：四句 system **两两不同**、通用模板的 system 是
  `undefined`、few-shot 的七键顺序、切片边界（create 分支尾部**自带**一句空行、
  边 few-shot 的 `properties` 是 `{}` 而节点的是 `{name:'...'}`，**刻意不对称**）。
  ⚠ **重算顺序是先 `dump-generate.js` 刷 golden、再跑这两个脚本**；
  **手改那两个 `.java` 会被覆盖**，要改就改脚本。
- `graph-builder-server/src/test/java/.../service/GenerateRoutes.java` —— 批次 3C-2 的
  路由面夹具，与 `QualityToolsRoutes` /
  `ApplyRoutes` / `EnhanceRoutes` 同样是「不共用 test-jar」的处境，因此 `buildFixtureTree` /
  `scrub` / `scrubDeep` / `StubLlm` 在本地又实现了一份（改一处必须同步另一处）。
  六份资产夹具（`asset-a` generic / `asset-ok` valid / `asset-ig` ig / `asset-v4` v4 /
  `asset-b` **刻意没有** `template.json` / `asset-c` 模板是 `{oops`）与注册表都取自 golden
  的 `registry` + `routeTemplateSpecs`，**不手写**。`WORK_SENTINEL = "<work>/data"`。
  `DEFAULT_MAX_TOKENS = 8000` 与 `foldMaxTokens` 必须与 `GenerateService` 同口径（#168）。
- `graph-builder-core/src/test/resources/parity/extract-golden.json`（124KB / 775 行，
  md5 `bbce06ee2ad5074edb644317013fb054`）与
  `graph-builder-server/src/test/resources/parity/extract-routes-golden.json`
  （批次 3D-1a：68KB / 1214 行 / 66 例 → 批次 **3D-3**：**730KB / 3142 行 / 162 例**，
  md5 `33072f6ecd4dbeb01e09f8cdde6d8e49` → **`dc6722ae7a2ebbc47082c626fd9a6cf0`**）——
  由 `parity/dump-extract.js`（725 → **1351 行**，五段 A–E → **六段 A–F**）**一次跑出的两份子集**。
  core 子集含 A/B 两段共 **81 例**（md5 `bbce06ee…` **一字未动**——F 段跑在**独立沙箱**
  `<workDir>/f/` 自己的 `data/` 下，与 A–E 段完全隔离）
  （chunk 57 / digest 24，其中 3 项是 `pipeCollisionSame` 这类**布尔结论键**而不是用例），
  server 子集含 C/D/E/**F** 四段共 **162 例**（`cache` 36 / `progress` 18 / `routes` 12 /
  **`extract` 96**）+ `registry` / `template` / `cacheDirRel` /
  三份 `<section>Steps` / `cacheDigests` / `extractCacheTtlMs` / `progressBase` / `progressTtlMs`
  + 一份 B 段**副本** `digest`（撑 server 面的**自足守卫**：`constantsMatchGolden` 拿 core 的
  `ExtractDigests.build` 复算同一个摘要，证明「缓存文件名的来源」在两个模块里是同一件事，
  而**不跨模块共用夹具**）。两份都自带 `caseCounts`。已实测可复现：换两个不同的 `--work-dir`
  连跑两遍逐字节相同。复算方式与六段的逐段说明见 `03-parity-testing.md` §3.20。
- `graph-builder-core/src/test/resources/parity/sourcebuild-golden.json`（664KB / 905 行，
  md5 `eaa7c00b6143f4efcf7890a2147cb160`）—— 批次 3D-1b，由 `parity/dump-sourcebuild.js`
  （976 行）跑出，**只写 core 一份**（四个函数全是纯函数、零 I/O ⇒ 不需要 `--work-dir`，
  也没有 server 面）。五段 A–E 共 **218 例**（`fromRows` 60 / `fromPathRows` 36 / `validate` 20 /
  `pathTree` 74 / `normalize` 28），**零个 throws**。顶层还带九个全局量：`fixedNow`
  （`2026-11-07T08:09:10.123Z`）、`templateSentinel`（`@template:v4`）、`columnKeys` /
  `defaultColumns` / `schemaVersion` / `idFormatSource` / `renderableStatus` /
  `detectPathTreeColumns` / `detectIdTreeColumns` 等常量**副本**（Java 侧 `constantsMatchGolden`
  拿主代码复算比对 ⇒ 常量分叉必红）、`caseCounts`（含 `total`）。
  E 段（`normalize`）**必须存在**：A/B/C/D 四段都传不到 `pending`，#179 那条缺陷只有 E 段照得出来。
- `graph-builder-core/src/test/resources/parity/graphextractor-golden.json`（742KB / 2705 行，
  md5 `bf06ef1d5511716cb34147816c63584a`）—— 批次 3D-2a + **3D-2b**，由
  `parity/dump-graphextractor.js`（**2772 行**）跑出，**只写 core 一份**（30 个方法要么纯函数、
  要么经假 `_callLLM` 脚本回放 ⇒ 不需要 `--work-dir`，也没有 server 面）。十八段 A–R 共
  **381 例**、**79 例带 `logs`**、K–R 八段 **127 例**带 `calls` / `https` / `offline` /
  `sleeps` / `throws` / `hooks` 六个断言面。每例记 `{args, opts, result, logs}` 四件，
  前三个都是 `JSON.stringify` 后的紧凑串；K–R 各例的 `args` 另含 `script`
  （按调用序 pop 的应答串，支持 `{error}` 抛异常与 `{undefined:true}` 回 `undefined`）。
  ⚠ **`opts` 必须与 `args` 分开存**：被测方法就地改写入参、`resolveArgs` 只浅拷贝 ⇒
  混在一起记下的是**后置状态**。顶层另带 `defaultBatch`、三个 options 哨兵字面量、
  两个 `typeMap` 哨兵字面量、**两张常量类型表全文**（`entityTypesDefault` / `relationTypesDefault`）、
  v4 派生表（`v4EntityTypes` / `v4RelationTypes` / `hasChildOnlyRelations`）、`rootTitleV4`、
  `fixedNow`、`caseCounts`（含 `total`）。3D-2b 另加第四个 options 哨兵 `@schema:mini`、
  新关系哨兵 `@schema:miniCase`（`has_child` 与 `Has_Child` 两个只差大小写的键，用来钉
  「去重键**不**把 type 转小写」）、以及两个**纯字符串**顶层量 `concurrencyExpr`
  （`Math.max(1, Math.min(Number(opts.concurrency) || 3, 8))`）与 `gleaningExpr`
  （`opts.gleaning !== false`）——⚠ 这两个是从 Node 源码机械抽出的**表达式原文**，
  不是 `compact()` 过的 JSON ⇒ Java 侧必须用 `GraphExtractorGolden.compact(key)` 读，
  用 `value(key)` 会 `Json.read` 从而抛 `Unrecognized token 'Math'`。
  复算方式与十八段的逐段说明见 `03-parity-testing.md` §3.22。
- `graph-builder-core/src/test/java/.../extract/GraphExtractorGolden.java`（792 行）—— 批次 3D-2a + 3D-2b
  的共用夹具，与 `SourceBuildGolden` / `ExtractGolden` 同样是「不共用 test-jar」的处境。
  值得记的六点：①**`options()` 把四个哨兵换成真表**（`@schema:v4` 读 `fixtures/template.intent.v4.json`
  后走 `AssetRules` 派生、`@schema:hasChildOnly` 只留 `has_child`、`@schema:none` 不传 schema、
  `@schema:mini` 是 K–R 八段共用的最小表），
  于是「用哪套类型表」这件事**由 golden 决定**而不是由用例名猜（首版就是猜错过一条）；
  ②**`logs` 也是断言**，`eraseSyntax` / `eraseParseError` 在**两侧**各擦一次
  （V8 的 `SyntaxError` 与 `PatternSyntaxException` 的文案注定不同）；
  ③期望串一律用 **`Json.stringify`** 重算而不是 `Json.write`——`confidence` 的 NaN 要写成 `null`（#188）；
  ④`arrayOf` 把 `null` 元素折成 `NullNode`（JS 的 `[null]` 与 Jackson 的 `nullNode()` 才可比）；
  ⑤**段边界用三个 `subList` 常量登记**（`DETERMINISTIC_SECTIONS` = 0..10、`NETWORK_SECTIONS` = 10..17、
  `CONCURRENCY_SECTIONS` = 17..18），它们**没有生产调用方**、纯粹是「这条边界写在代码里而不是只写在文档里」，
  加段时忘了挪就会在 `CASE_COUNTS` 的双向守卫上红；
  ⑥`concurrencyExpr` / `gleaningExpr` 必须用 **`compact(key)`** 读（见上条 golden 说明的 ⚠）。
- `graph-builder-core/src/test/java/.../extract/GraphExtractorNetwork.java`（231 行）—— 批次 3D-2b 的
  出网面夹具：`RecordingOffline` 是 golden `script` 的**解释器**（按调用序 pop，`{error}` 抛异常、
  `{undefined:true}` 回 `undefined`），同时把每次调用的 prompt 与 `ChatOptions` 记进 `calls`，
  并把退避记进 `sleeps`、把 `extractFromDocsResumable` 的回调记进 `hooks`。
  ⚠ **`topP` 只在非 null 时追加**：原先完全不记 `ChatOptions` 的第三参 ⇒ `null → 0.9` 这条口径
  在 golden 里**不可见**（变异 K10 跑绿）。改成条件追加后，**缺省用例的 golden 字节一字未变**，
  只有真正传了 `topP` 的用例多一个键。
- `graph-builder-core/src/test/java/.../source/SourceBuildGolden.java`（263 行）—— 批次 3D-1b 的
  共用夹具，与 `ExtractGolden` / `GenerateRoutes` 同样是「不共用 test-jar」的处境。
  值得记的三点：①**模板走哨兵**（`@template:v4`）而不是把 35KB 模板抄进 golden；
  ②`assertCase` 与 `assertCaseRaw` **两个口径并存**（归一时钟 vs 逐字），
  选错任何一个都会让「显式时间戳」或「固定时钟」其中一类用例失去意义；
  ③`markCovered` + `assertSectionCovered` 是**双向**守卫（golden 里的每个用例名都必须被跑到，
  Java 侧跑的每个名字都必须在 golden 里）。
- `graph-builder-server/src/test/java/.../service/ExtractRoutes.java`（593 → **1113** 行）
  —— 批次 3D-1a 立、批次 **3D-3** 扩出 F 段的路由面夹具，与 `GenerateRoutes` /
  `QualityToolsRoutes` / `ApplyRoutes` /
  `EnhanceRoutes` 同样是「不共用 test-jar」的处境。
  三处值得记：①**它是 C/D/E 三段脚本的解释器**（`prepareCacheDir` 铺盘、`runCacheOp` 跑七个算子、
  `TestClock.offsetBy` 喂进度表的绝对时刻），夹具本身**零手写数据**；
  ②`scrubIso` 把 ISO 毫秒擦成 `<iso>` 时**同时返回 seen / iso 两个计数**
  （只擦值不计数，把时间戳写成 `Instant.toString()` 的 6/9 位小数也会是绿的）；
  ③`cacheFileState` 把目录状态折成「存在性 + 排序后的文件名 + 每个文件擦除后的内容 + 两个计数」，
  C 段的 `before` / `after` 都用它 ⇒ 「prune 少删了一个文件」这类回归必然红。
  ⚠ `CASE_COUNTS` 与 `assertSectionSize` 是**双向**守卫（既比 golden 的 `caseCounts`、也比这里写死的常量）。
  **F 段（3D-3）另加四处**：④两个桩必须在 `require(路由副本)` **之前**装进 `require.cache`
  （整引擎打桩；Java 侧对应 `ScriptedEngines` 顶掉 `ExtractEngineFactory`）；
  ⑤`extractTemplateSentinel` 比 `extractTemplates` **多包一层引号**（`compact(哨兵)`），
  Java 侧要先 `Json.read(...).asText()` 才拿得到哨兵名；⑥夹具必须按「先铺模板、后跑
  `AssetRegistryStore.migrateAssetTemplates()`」的顺序（= Node `require` 时的
  `migrateRegistryAssetTemplates()`，给缺 `starter_graph` 的私有模板补空图并回写），
  否则会多出一条 `STARTER_GRAPH_INVALID`；⑦`progressAfter` 的回读判据是
  `String(body.jobId) !== ''`，与路由自己的 `String(body.jobId \|\| '')` **不是同一个口径**
  （`jobId:0` 在前者算「有」、在后者算「无」），别在夹具里抹平——`jobIdFalsyZeroWritesNoProgress`
  这一例就是专门钉这条差异的。
- `graph-builder-server/src/test/resources/fixtures/template.intent.v4.json` —— 与 core 那份
  **逐字节相同**（`md5sum` 一致）。server 模块的用例要在自己的临时目录树里铺模板，
  跨模块引用 `src/test/resources` 不会被 Maven 打进依赖，因此各留一份；改一处必须同步另一处。
- `{graph-builder-core,graph-builder-server}/src/test/resources/fixtures/content.v{1,2}.json`
  —— 内容浏览与版本 diff 的版本文档夹具，同样两份逐字节相同，且
  `parity/fixture-tree.js` 直接读 core 那份铺 Node 侧的目录树：**三方共用同一份数据**，
  golden 才有意义。夹具刻意含缺 `type` 的节点、重复 id、四个检索字段全为假值的节点、
  数组/对象型属性、自环边、只有 `x`/`y` 变化的「纯拖拽」节点。
- `graph-builder-core/src/test/resources/parity/nodereview-golden.json`（4.2KB / 4232 字节 /
  153 行，md5 `f072c9f7a8bc779cacee6ccaf0a36975`）与
  `graph-builder-server/src/test/resources/parity/nodereview-routes-golden.json`
  （280KB / 286432 字节 / 832 行，md5 `b0c256cebca9f44c9fa155fc61b2f08e`）—— 批次 **3E-1**，
  由 `parity/dump-nodereview.js`（**577 行**，三段 A–C）**一次跑出的两份子集**。
  core 子集只有 A 段 `fieldLines` **29 例**；server 子集含 B 段 `templateSpec` **27 例** +
  C 段 `routes` **75 例**（状态码分布 **200×57 / 400×10 / 404×2 / 502×6**），
  C 段每例比 **5 个断言面**——status / contentType / bodyKeys / body 逐字 /
  `llmCalls[{system,opts,prompt}]`。顶层另带六个守卫：`registry` / `templates`（**6 份资产**）/
  `llmCallCount`（**60**，模型调用总量）/ `llmSystems` / `llmOpts`（`["{\"maxTokens\":12000}"]`）/
  `fixedNow`（`2026-01-02T03:04:05.678Z`）。已实测换 `--work-dir` 双跑逐字节相同。
  复算方式与三段的逐段说明见 `03-parity-testing.md` §3.23。
- `graph-builder-core/src/test/java/.../review/NodeReviewGolden.java`（169 行）—— 批次 3E-1 的
  core 面夹具。三处值得记：①`UNDEF = "__undef__"` 哨兵——`JSON.stringify` **丢掉 undefined 的键**
  而 `Object.keys` 不丢，`arg()` 把哨兵还原成 **`NullNode`**（第一版 golden 让 Java 返 `""`、
  Node 返 `- name：（空）`，就是这条撞出来的）；②`CASE_COUNTS` 与 `@AfterAll` 的
  **双向覆盖守卫**；③`template` 字段的 `"null"` / `{"__corrupt":true}` 两个哨兵在 Java 侧都
  还原成 **null**。⚠ `generatedAt` **不擦哨兵**：Node 把 `global.Date` 钉死、Java 注入同一个
  `Clock.fixed` ⇒ 逐字可比（比 §3.19 `/generate` 的 `<iso>` 擦除法严一档）。
- `graph-builder-server/src/test/java/.../service/NodeReviewRoutes.java`（515 行）—— 批次 3E-1 的
  路由面夹具，与 `ExtractRoutes` / `GenerateRoutes` /
  `QualityToolsRoutes` / `ApplyRoutes` / `EnhanceRoutes` 同样是「不共用 test-jar」的处境。
  四处值得记：①`harness()` 铺 **6 份资产**（`asset-a` 富模板 / `asset-b` **无 template.json** /
  `asset-c` **模板损坏 `{oops`** / `asset-d` 单类型零字段 / `asset-e` 单类型无 label +
  `edge_types:[]` / **`asset-f` `type` 写成数字**），每份都带 `starter_graph` ⇒ Node 的
  `migrateRegistryAssetTemplates()` 幂等空转、不回写 ⇒ **Java 侧不必复刻迁移**
  （与 3D-3 段 F 的纪律**相反**）；②`StubLlm` 是**纯回放**（按 golden 的 `llmCalls` 顺序
  弹 `reply` / 抛 `throws`），**不重算**；③`templateSpecOf` / `templateSpecFromGoldenTemplate`
  两个入口分别覆盖「Java 侧算」与「golden 直读」；④`LLM_CALL_COUNT = 60` 的**总量守卫**
  ——任何一例多调或少调一次模型都会红。
- **`parity/emit-nodereview-text.py`（290 行）** —— 批次 3E-1 新增的**第三个字面量提取脚本**，
  它**生成整个 `core/review/NodeReviewText.java`（190 行）**：从 Node 源码机械抽出
  `KIND_EDGE` / `KIND_DEFAULT` / `MAX_TOKENS` / `FENCE_JSON` / `FENCE` 五个常量与全部中文文案模板。
  ⚠ **重算顺序是先 `dump-nodereview.js` 刷 golden、再跑这个脚本**；**手改那个 `.java` 会被覆盖**。
  ⚠ 生成器把 Node 的围栏正则**写成散文**（`describe()`）而不是字面量，因为 `\s*/gi` 里的 `*/`
  会**提前闭合 Javadoc 注释块**。
- `graph-builder-server/src/test/resources/parity/auditstream-golden.json`（**台账 #297 后** 356236 字节 /
  871 行，md5 `6a6e5e68f79f90dacc5aeebec93bd5ab`；交付时 372KB / 381380 字节 / 1009 行 /
  md5 `55c3ad616a237eb863c9db552f1b5d5b`）—— 批次 **3E-2**，由
  `parity/dump-auditstream.js`（**470 行**，一段 `streams` **49 例** / **71 次**模型调用）产出；
  **#297 删掉 6 例代理 + 2 例 session-id ⇒ 41 例 / 69 次**。
  ⚠ 与 3E-1 不同，这一批**只有 server 一份 golden**：确定性规则 / 内容索引 / prompt 组装 /
  分治编排 / 回包解析已由 3B-2 的 `graphaudit-golden.json`（247 例）逐字钉住，本批只钉
  「同一套内核 → **SSE 事件序列**」这层外壳。每例记 **14 个键**（`method` / `url` /
  `requestBody` / `recipe` / `requestBodyBytes` / `handled` / `status` / `headers` /
  **`frames[]`（`res.write` 的原文，含 `data: ` 前缀与 `\n\n` 帧尾）** / `eventTypes` /
  `ended` / `payload` / `timeout` / `llmCalls[]`），另落 `template` / `llmCallCount` /
  `llmSystems` / `llmOpts` / `auditLimits` / `streamPath` / `sseHeaders` 七个顶层守卫。
  ⚠ 跑一次 **60–100 秒**（退避是真 sleep，不能换成假 `setTimeout`——本批要拍的正是
  「退避期间其余批次先跑完」这个次序效应）。已实测换 `--work-dir` 双跑逐字节相同。
- `graph-builder-server/src/test/java/.../service/AuditStreamRoutes.java`（956 行）—— 批次 3E-2 的
  SSE 对拍夹具，与 `NodeReviewRoutes` 同样是「不共用 test-jar」的处境。
  五处值得记：①**回放主键是 `promptSha1`（全文 sha1）而不是 `promptRecord`**——`tree(40,26)`
  切 4 批时第 2、3 批的 `lines` 都是 440、head/tail 逐字相同（差异全在中间的节点清单里），
  而假模型的回复是「批内发现第N批」⇒ 按 record 建索引会**串台且仍然跑绿**；
  ②**9 个大图用例的请求体按 `recipe` 重建**（`wide` / `tree` / `chain` / `pad`），
  用 golden 的 `requestBodyBytes` 钉字节数（⚠ `wide` 的边**不带** `properties` 键，
  其余三个走 `edge()` 助手**带** `properties:{}`——键序差一个就是几百 KB 正文全错）；
  ③**帧序两级比对**（台账 #216）；④`streamPathMatches` 的 `PathPattern` 是**从控制器注解反推**的
  （`@RequestMapping` + `@PostMapping` 拼起来），再与 Node 的分发正则在 49 条 url 上互相校验，
  于是「映射改了 ⇒ 哪些用例该走代理」不会与生产代码脱钩；⑤夹具**多铺一个 Node 侧没有的资产
  `"12"`**（带可用模板，排在注册表末尾以免动到 `defaultAssetId()`）——没有它，
  「把非字符串 `asset` 折成字符串再查」这个错误实现也会因为查不到而给出同样的零帧，
  `assetNotStringZeroFrames` 就成了空测（反向验证第 24 条因此**转红**）。
- `graph-builder-server/src/test/java/.../web/AuditStreamControllerTest.java`（144 行）—— 批次 3E-2
  补的**控制器层自检**，钉三件 golden 表达不出来的事：**64MB 上限的折算分支**（golden 只有
  「收得下」那一支，「超限」那支要真造 64MB ⇒ 直接给 `readBody` 传一个小上限走同一条分支）、
  **读流抛 IOException 也折成空对象**（`MockHttpServletRequest.getInputStream()` 没有
  `throws IOException`、覆写不了 ⇒ 用**动态代理**造一个读流就抛的请求）、
  **帧用 `Json.stringify` 而不是 `Json.write`**（两者对整值双精度数的写法不同：`1` vs `1.0`）。
  另钉 `BodyLimitFilter` 只对这一条路径放行（`/extract`、`/audit-stream` 的
  末尾多斜杠与多段变体都**仍受管辖**）。
- `parity/dump-vectorqa.js`（**10374 行**）—— 批次 V1a + V1b + V2a + V2b + V3a + V3b-1 + V3b-2 + V3b-3 + V3b-4 + V3b-5 + V4 + **V5** + **V6** + **V7** 的 golden 生成器（⚠ **V8 是纯验证批、一行没动这个脚本** ⇒ 三份 golden 的 md5 逐字未变）
  （V2b 起**一次写两份**：`--core-out` 写 core 的**二十二段**、`--server-out` 写 server 的 B 段；
  ⚠ **V7 起一次写三份**：再加 `--routes-out` 写 server 的 **L 段**，见下面那一条）：
  A 段（存储层）**89 例**（`ids` 31 / `paths` 4 / `task` 22 / `ttl` 13 / `vectors` 7 /
  `jsonl` 7 / `atomic` 5）+ D 段（文本抽取）**113 例**（`config` 68 / `texts` 45）
  + C 段（CSV 通道）**109 例**（`csv` 87 / `workbook` 22，**拆两段**是因为 Java 的覆盖守卫是
  「一个测试类守一段」，混在一段里会让先跑完的类因为「另一类的用例还没覆盖」假红），
  + F 段（数值核，**V3a**）**55 例**（`maths`：F1 `buildDataset` 13 / F2 余弦 8 /
  F3 `normalizeVector` 5 / F4 `quantile` 7 / F5 `describe*` 9 / F6 `makeFineHistogram` 8 /
  F7 `histogramIndex` 1 / F8 `round4` 2 / F9 常量面 2），
  + **G0 段**（前置纯函数，**V3b-1**）**159 例**——它是**三个顶层段**，段名不占 G
  （G 留给 V3b-4 的 `runChecks`）：`equivalence` **55**（G0-①：`equivalenceIndex` 14 /
  `groupOf` 5 / `parseEquivalenceText` 24 / `suggestEquivalenceByName` 12）+
  `runparams` **56**（G0-②：`splittableColumns` 5 / `normalizeRunParams` 51）+
  `ranking` **48**（G0-③：常量面 2 / `nearestCombos` 6 / `rankIds` 15 / `judge` 16 / `topList` 9），
  其中 **7 条是 `throws` 用例**（`equivalence` 2 / `runparams` 4 / `ranking` 1），
  + **I 段**（文本体检，**V3b-2**）**57 例**（`textchecks`：fieldMissing **12** / thin **23** /
  placeholder **11** / histogram **8** / shape **3**。⚠ 段名是 **I** 不是 G——**G** 留给 V3b-4 的
  `runChecks`、**K** 是 V3b-5 的 CSV 导出（✅ **已交付**）；
  ⚠ **没有 `throws` 用例**：`records == null` 的 NPE 由 Java-only 断言钉，
  因为 Node 侧是 `TypeError`、消息文本不跨语言），
  + **H 段**（易混淆 ID 对与判定汇总，**V3b-3**）**95 例**（`pairs`：constants **4** /
  `summarizeJudged` **8** / `wrongByRank` **4** / `byIdAccuracy` **11** / `idTierOf` **3** /
  `idTierLabel` **3** / `idHealth` **13** / `buildPairs` **49**；⚠ **H 已交付**，
  段名取自 `buildPairs` 的**产物**——「易混淆 ID **对**」；
  ⚠ 含 **2 条 `throws` 用例**看守 #249 的隐式前置条件：`bestOtherId` 非空而 `bestOtherKinds` 为
  `null` 时 Node 抛 `TypeError`、Java 抛 NPE，两侧只比「抛了没有」不比文案），
  + **G 段**（库内质检主体，**V3b-4**）**32 例**（`checks`：常量面 **1** /
  `openMatrixWriter` **6** / 全量产物 **5** / `pick` 投影 **17** / `keys` 投影 **1** /
  自定义投影 **2**。⚠ **G 已交付**，到这一批十八段齐了 G0 / G / H / I（**K 段见下**）；
  ⚠ 四条口径与前几段不同：①**产物一律不编码**（同 H 段，`summary` 八键 + `details`
  十一张表直接 `JSON.stringify` 逐字比）；②**入参是三件套**（数据集 + `config` + `raw`，
  Java 侧照 F 段的缝还原）；③**只记投影、不重复记全量**（全量只在 5 例里出现，其余用
  `pick` / `keys` 投影，解析器两侧各写一份：生成器的 `resolve` 与 Java 的 `JsonPaths.resolve`，
  ⚠ 每例**只能有 `pick` 与 `keys` 之一**）；④**近似分支第一次真跑**——`checksWithLimit(limit)`
  把 `checks.js` 复制一份、只把 `const EXACT_PAIR_LIMIT = 30_000_000;` 换成小值后 require 副本
  （写盘前先 `includes` 断言，替换没命中就红）；
  ⚠ **没有 `throws` 用例**；反向验证逼出的 **5 例夹具补强**（C2 / C3×2 / C4 / C5）也在这一段），
  + **K 段**（CSV 导出面，**V3b-5**）**30 例**（`csvexport`：列定义面 **5** / `pct` **1** /
  `directionText` **2** / `conflictText` **2** / `evidenceText` **2** / `toCsv` **3** /
  **十一张明细表 15**。⚠ **K 已交付** ⇒ **十九段齐了 G0 / G / H / I / K**，
  `docs/05` §7.1 里 V3 那几段的段号到此**全部落地**（只剩 E / J / L / M 四段属 V4–V7；
  ⚠ **J 段已在批次 V4 落地、E 段已在批次 V5 落地、M 段已在批次 V6 落地**，见下面那三条
  ⇒ **L 段是最后一段，已在批次 V7 落地**（⚠ 它写在**第三份**产物里，见下面那条）；
  `docs/05` §7.1 的段号到此**全部落地**）；
  ⚠ 三条口径与前几段都不同：① **语料一律喂 `runChecks` 的真实产物**（`details.*` 十一张表），
  **不手拼行对象**——否则 getter 的入参形状会与生产路径分叉；② **值编码用 `[类型标签, 字面量]`
  二元组**（生成器 `valueSpec` / Java `reviveValue`），因为 CSV 路径上 `undefined` / `null` /
  `''` / `0` / `'0'` / `-0` / `NaN` **会撞车**（`JSON.stringify` 把 `undefined` 的键整个丢掉、
  把 `-0` 写成 `0`）；③ **101 列的列序与中文表头逐列钉**（`[key, label, 有无 getter]` 三元组），
  另钉 `looById` 的 `...BY_ID_COLUMNS` **展开**与 `module.exports` 的**导出面**
  （`pct` / `directionText` / `conflictText` / `evidenceText` 四个**模块私有** ⇒
  走 `__private` 补丁，与 `openMatrixWriter` 同法）；
  ⚠ **没有 `throws` 用例**：`detailColumns` 收到未知表名在 Node 侧是 `toCsv(rows, undefined)`
  的 `TypeError`、Java 侧是 `IllegalArgumentException`，由 Java-only 断言钉；
  反向验证逼出的**新语料 C6**（三列配置 `RC_CONFIG2`）也在这一段——一次补三处夹具缺口：
  `conflictText` 的**长度 ≥2** 支、`sharedTexts` 的**非空**支（`SHARED_TEXT_MIN_IDS=3`
  要三个 ID 共用同一条文本）、`placeholderTexts` 的**命中**支；⚠ **只加不改**：
  综合语料 **C1 一行未动**），
  + **J 段**（库外评测，**V4**）**53 例**（`evaluate`：表面与常量 **5** / `parseTestset` **18** /
  `runEvaluate` **17** / `rejectionSweep` **9** / CSV 导出与列定义 **4**；⚠ 其中 **9 例是
  反向验证补的语料**——J1 五例 + J2 三例 + J3 一例，**只加不改**：既有 44 例与综合语料
  C1 / EV1 / EV2 一字未动。⚠ **J 已交付** ⇒
  **二十段到此齐了**；⚠ 四条口径与 K 段又不同：① **产物直接逐字全比**（`summary` 的 21 个键 /
  负样本 `EvalRow` 的 17 个键都要照到「键存在性」⇒ 不用 `valueSpec`，但 `top1Score` 这类
  可能是 `-0` / `NaN` 的量走 **`jsnum`** 串）；② **入参记投影**——`runEvaluate` 只读 dataset 的
  `items` / `records` / `names` 三张表与测试集的 `rows`，生成器用 `oeSpec` / `oeArgs` 把它们
  编成紧凑串，Java 侧 `oeRevive` 反解（⚠ 投影路径 `details.oos.0` 这种**数组下标**要
  `JsonPaths.resolve` 支持「`current` 是数组且字段名全是数字 ⇒ 走 `get(int)`」，V4 补的）；
  ③ **语料是 EV1 / EV2 / MF1 三份自造向量集** + 一份被排除 ID 的测试集（`OE_EXCLUDED_TESTSET`），
  `runEvaluate` 的十七例一律喂 `buildDataset` 的**真实产物**、**不手拼 dataset**（同 K 段的纪律；
  ⚠ **MF1** 是反向验证逼出来的第三份：`extractTexts` 的 `byText` **按行**建 ⇒ 只有「同一个 ID
  的两列写同一条文本」才造得出 `fields` 有两个元素的 item，C1 的「人工客服」分属两个 ID ⇒
  观测不到重复入库，见台账 **#259**）；
  ④ **含 2 条 `throws`**（维度不符 / 查询向量缺失）+ 一条**进度序列**用例
  （`runEvaluateProgressSequence`，钉 `onProgress(n + 1, total)` 的调用次数与实参）
  + 一条**键序**用例（`runEvaluateKeyOrder`，钉 `summary` 与 `details` 的键序本身）。
  ⚠ J 段的生成器助手**刻意改名**（`oeSpec` / `oeArgs` / `runOe` / `recordEvaluate` /
  `recordTestset` / `recordSweep` / `recordEvaluateCsv` / `oeRevive`）以避开 K 段已占用的
  `evSpec`——同一个生成器里两套同义助手并存是**有意**的，别合并），
  + **E 段**（分段向量化，**V5**）**79 例**（`embed`：E0 导出面与常量 **5** /
  E2 `embedAll` 正常路径 **8** / E3 断点续跑 **18** / E4 错误与取消 **17** /
  E5 缓存一致性抽检 **14** / E6 `embedQueries` **17**；⚠ 其中 **6 例是反向验证补的语料**
  ——E3 五例 + E5 一例，**只加不改**：既有 73 例与 `HASH_INPUTS` / 断点种子语料一字未动。
  ⚠ **E 已交付** ⇒ **V5 交付时二十一段到此齐了**、`embed.js` **整文件清零**；
  ⚠ 五条口径与 J 段又不同：
  ① **语料靠 `VectorQaEmbeddingPort` 注入假服务**——每例的 `args` 带一份脚本
  （`{threw,value}` / `{threw,error}` 两种 attempt）、一份**逐字节**的断点文件种子
  `seed[{name,raw}]` 与一对取消计数器 `cancelAt` / `cancelTruthy` ⇒ 测试类**只读 golden
  重建现场**，一条期望值都不写死；② **E 段每例都真写盘**（`embed-partial/seg-XXXX.json`）
  ⇒ 一例一个 `sandbox(label)`；③ **没有 `throws` 用例**——五个错误码走
  `embedErrorShape` 那种「把异常拍成**九键**对象」的口径（`name` / `ownKeys` / `string` /
  `code` / `statusCode` / `message` / `consistency` / `isVectorQaError` / `isError`），
  两侧过**同一个序列化器** ⇒ 对称归一（⚠ golden 的 `isVectorQaError:false` 时两侧都剥掉
  `string` 与 `message`，因为那是 JS 引擎自带的文本、不跨语言）；
  ④ **数字入参走 `emNums`**（生成器的 `numToStr`）——⚠ 但**参与 JS 真值判定的值绝不能过它**
  （数字 `0` 会变字符串 `"0"`，真值反过来），这是生成器纪律 ③ 在 E 段的具体形态；
  ⑤ **`segmentHash` 的两个空值口径拍不进语料**（Node 侧真传 `null` 进 `model` / `texts`，
  产物会带 `undefined` ⇒ 直接撞纪律 **13** 的 `assertNoUndefined`）⇒ 改由 **2 条 Java-only
  断言**钉住。⚠ E 段的生成器助手同样**刻意改名**（统一 `em` 前缀：`emMakeSpec` / `emMakeArgs` /
  `emNums` / `emFake` / `emAttempt` / `emCancel` / `emSeed` / `emSeedRaw` / `emBuildSeed` /
  `emDump` / `emErr` / `emVectors` / `emBatches` / `emProject` / `emProjectQueries` /
  `emRunAll` / `emRunQueries` / `emCase` / `emQueryCase`）以避开 J / K 两段已占用的名字；
  ⚠ **28 条机械抽取串拆得最细**：`embedAll` 一个函数就拆成 **14** 条、`embedQueries` 拆 **8** 条
  ——因为它内含**三层 try/catch 与两个提前 return**，整段抽取会让「哪一条守卫变了」
  在漂移报告里看不出来 ⇒ 按**语义单元**逐条抽，漂移时直接指出是哪一条），
  + **M 段**（worker 的一次完整运行，**V6**）**52 例**（`worker`：M1 缺件与非法运行记录 **18**
  （**全是 `throws`**）/ M2 库内质检 **12** / M3 库外评测 **6** / M4 `run.intent.excludedIds` **6** /
  M5 `matrixFile` 三值逻辑 **3** / M6 进度节流 **7**。⚠ **M 已交付** ⇒
  **二十二段到此齐了**、`worker.js` **整文件清零** ⇒ `docs/05` §7.1 里 V4–V7 那几段的段号
  **只剩 L 一段属 V7**（⚠ **已在批次 V7 落地**，且它是**唯一一段不写进 core 那份产物**的：
  见上面那条 L 段）；⚠ **五条口径与前面所有段都不同**：
  ① **它拍的不是「一个纯函数的返回值」而是「一次 `main()` 从头跑到尾在盘上留下的全部痕迹」**
  ——观测面 `wkObserve` 有 **20 + 1 个键**（`threw` / `messages` / `writes` / `runIsNull` /
  `runKeys` / `status` / `startedAt` / `finishedAt` / `error` / `hasPid` / `pid` /
  `detailCounts` / `summaryKeys` / `detailFiles` / `detailLines` / `matrixExists` /
  `matrixLines` / `matrixText` / `ticks` / `files`，`args.fullRun` 那 **2** 例再在**最后**
  追加一个 `run`）；
  ② **每例都真建任务目录、真写 `task.json` / `texts.json` / `vectors.f32` / 测试集 / 已存在的矩阵、
  真跑 `runChecks` 或 `runEvaluate`**（⇒ M 段是二十二段里最慢的一段）；
  ③ **Node 的四个「进程级钉子」在两侧各有对位**——生成器 `wkCall` 装的是
  `Object.defineProperty(process,'pid',{value:4242})` / `process.send` + `process.connected` /
  monkeypatch `store.writeJsonAtomic` / `FixedDate.now` 单独步进，Java 侧对位成 `Options` 的
  `pid()` / `channel()` / `onRunWrite()` / `millis()`（⚠ **与 store 的时钟刻意分开**）；
  ④ **`args` 自带全部语料**（生成器 `wkArgs`：`files` 含 `testset` 时恒给 `testsetRows` /
  `testsetVectors`，含 `equivalence` 时恒给 `equivalence`）⇒ 测试类**只读 golden 重建现场**，
  一条期望值都不写死；⑤ **`rawRun` 那几例铺的是运行记录的逐字节原文**
  （先 `mkdirSync` 再写原文，绕过 `writeJsonAtomic`）——钉的是「运行记录是字符串 / `true` /
  数字 / 数组」这四例：Node 抛 **TypeError**（V8 措辞），Java 提前抛
  `IllegalStateException("运行记录不是对象")`，两侧**只比「抛了没有」**不比文案），
  + **L 段**（19 个端点的 HTTP 回放，**V7**，⚠ **不在上面那份产物里**）：**182 例**
  ——只读半 **93** 例（`route*` 11 / `body*` 5 / `env*` 3 / `tasks*` 14 / `taskDetail*` 13 /
  `items*` 20 / `export*` 4 / `matrix*` 3 / `suggestEquivalence*` 6 / `internalError*` 2 /
  `runDetail*` 12）+ 写半 **89** 例（`createTask*` **14** / `createRun*` **13** / 其余 62）。
  产物 `server/src/test/resources/parity/vectorqa-routes-golden.json`
  （**182 例 / 471825 字节**，md5 `b70b488032ccd063d1d799c7241624e6`）。
  ⚠ **五条口径与前二十二段都不同**：① 拍的不是「一个纯函数的返回值」而是
  「**一次 HTTP 请求进去、响应 + 盘上 + 内存里留下了什么**」——观测面 **11 键**
  （`method` / `url` / `handled` / `status` / `headers` / `bodyKind` / `body` / `bodyKeys` /
  `filesAfter` / `stateAfter` / `sideEffects`），写半那 89 例再在**最后**追加 extras
  （`taskJsonAfter` 等）；② **响应头逐字节比**（JSON 是 `application/json;charset=utf-8`
  **无空格**、CSV 下载是 `text/csv; charset=utf-8` **有空格**，`Content-Disposition`
  含 RFC 5987 段）；③ 每例存的是一串**回放脚本**（`seed` / `resetAll` / `maintenance` /
  `call` / `observe`）而不是一组入参，两侧过同一个脚本；④ ⭐ **Node 的两级延迟**
  （向量化是微任务级、假子进程是 `setImmediate` 级）在 Java 侧必须分成两种等待，
  这是本批最贵的一条洞察；⑤ embed 状态**跨例继承** ⇒ **整个 L 段只有一个测试类、
  例序不能打乱**。④⑤ 两条的完整推导见 `03-parity-testing.md` **§3.39**。
  ⚠ **L 段一次跑成**：`--core-out` 与 `--server-out` 那两份**逐字未变**
  （md5 仍 `5f80e76f7b56b82921fd5d0ed1edbae2` 与 `ae45e633a364d398a2b2147e53cbb594`）。
  产物 `core/src/test/resources/parity/vectorqa-golden.json`（**923 例 / 1743187 字节**，
  md5 `5f80e76f7b56b82921fd5d0ed1edbae2`；⚠ V2a 加段时**逐字比对过 A 段 89 例 + D 段 113 例
  的子对象与全部既有顶层键**，**V3a 加段时同法比对过 A/C/D 三段 311 例**，
  **V3b-1 加段时同法比对过既有 523 例**——新旧 golden 唯一变化的顶层键是 `runparams`（+1 例）、
  `ranking`（+1 例）与 `caseCounts`，**没有任何既有用例被改**；新增的那 2 例是反向验证逼出来的
  语料缺口，见台账 #242 / #243；**V3b-2 加段时同法比对过既有 525 例**——既有顶层键里
  **只有 `caseCounts` 变了**，新增的三个顶层键是 `textchecks` / `placeholderReSource` /
  `textChecksSource`，同样**没有任何既有用例被改**；**V3b-3 加段时同法比对过既有 582 例**
  （`existing pairs changed: 0 of 86`）——既有顶层键里同样**只有 `caseCounts` 变了**，
  新增的顶层键是 `pairs` 与 H 段的 **16 条** `*Source`，**没有任何既有用例被改**；⚠ 但 I 段**自己的 3 例**被反向验证改写过
  （#246 的 `kindOf` 只经占位词行可观测、#247 的门槛没卡在码元数上、#248 的变异体本身编译不过），
  另有**一处生成器缺陷 #245**（`placeholders` 没展开 ⇒ `JSON.stringify` 静默丢键）
  改写记录见 `03-parity-testing.md` §3.32）。**全声明式**：每例存 `args`（紧凑串）+ `result`
  或 `throws`，Java 侧从 `args` 反解入参 ⇒ 生成器改了用例，Java 侧不可能「照旧绿」。
  确定性三件套：`Date` 钉在 `2026-11-11T01:02:03.456Z`、`crypto.randomBytes` 钉成全 `0xab`
  （⇒ `newId` 尾巴恒 `ababab`）、`Math.random` 钉成 `0.5`；数据根走 `--work-dir` 的
  **一次性沙箱**（`VECTOR_QA_DATA_DIR` 指进去、跑完自删），**绝不读真实 `data/vector-qa/`**
  （#219 的教训）。⚠ 「不可注入/不可观察」的口径改用**机械抽取的源码串**钉：
  A 段的 `newId` 格式、`renameWithRetry` 的 transient 集合与 `attempts = 5`、两个正则与 `TTL_MS`，
  加 D 段的 `INTENT_COLUMNS` / `INTENT_YES_VALUES` / `INTENT_VALUE_COUNTS_MAX` / 行号偏移 /
  `texts.js` 的 `module.exports` 表面，再加 C 段的 `workbook.js` 的 `module.exports` 与 `readCsv`
  全函数 + **6 条抠自 `node_modules/xlsx/xlsx.js`** 的关键片段（`guess_sep` 全函数 /
  `finish_cell` 的 raw 短路 / 引号剥离 / 收尾条件 / `read_plaintext` 全函数 /
  `parse_xlml` 的 opening 嗅探三行），共 19 条。
  **V3a 再加 13 条 ⇒ core 那份累计 32 条**：`checks.js` 的 `module.exports` 表面
  （`checksExportsSource`，32 个导出名 + 其中 7 个 public、`cosineOfRows` /
  `makeFineHistogram` / `histogramIndex` 三个 private）、`EXACT_PAIR_LIMIT` 与 `HIST_BIN`
  两个**阈值表达式**（`exactPairLimitSource` / `histBinSource`，同 3D-2b 的
  `concurrencyExpr` 手法——这两个量的**近似分支造不出语料**，只能靠源码串 + 变异体钉），
  以及九个函数各自的**全函数体**（`buildDatasetSource` / `cosineToRowsSource` /
  `cosineOfRowsSource` / `normalizeVectorSource` / `quantileSource` / `describeSortedSource`
  / `describeValuesSource` / `fineHistogramSource` / `histogramIndexSource` / `round4Source`）。
  **V3b-1 再加 13 条 ⇒ core 那份累计 45 条**（全工程合计 **61** 条，server 那份仍 16 条）：
  G0-① 的四个函数全文（`equivalenceIndexSource` / `groupOfSource` / `parseEquivalenceTextSource`
  / `suggestEquivalenceByNameSource`）、G0-② 的两个（`normalizeRunParamsSource`——**含内嵌的
  `intIn` / `numIn` / `pick` 三个闭包**，它们在 Node 侧导不出来 ⇒ 只能靠全函数体串钉、
  `splittableColumnsSource`）、G0-③ 的七个（`aggregatesSource` / `statusLabelsSource` /
  `nearestCombosSource` / `rankIdsSource` / `compareForSource`——**模块私有**，走「追加导出副本」
  手法拿到、`judgeSource` / `topListSource`）。
  **V3b-2 再加 2 条 ⇒ core 那份累计 47 条**（全工程合计 **63** 条，server 那份仍 16 条）：
  `placeholderReSource`（`PLACEHOLDER_RE` 那一行原文 ⇒ Java 侧存的是**正则文本**
  `PLACEHOLDER_PATTERN` 而不是 `Pattern`，两侧直接比字符串）与 `textChecksSource`
  （`textChecks` 全函数体，含内嵌的 `histogram` / `nameOrEmpty` 两个闭包——它们在 Node 侧
  是函数体里的局部函数，**导不出来**）。
  **V3b-3 再加 16 条 ⇒ core 那份累计 63 条**（全工程合计 **79** 条，server 那份仍 16 条）：
  H 段一口气加 **16** 条 = **九个常量各一条**（`tiersSource` / `tierLabelsSource` /
  `diagnosesSource` / `evidenceTypesSource` / `evidenceLabelsSource` / `maxEvidenceSource` /
  `sharedTextMinIdsSource` / `idTiersSource` / `maxConfusedWithSource`）+ **七个函数各一条**
  （`buildPairsSource` / `summarizeJudgedSource` / `byIdAccuracySource` / `idTierOfSource` /
  `idTierLabelSource` / `idHealthSource` / `wrongByRankSource`，全是**函数体全文**）。
  ⚠ `idTierOf` / `idTierLabel` 在 Node 侧**没有** `module.exports` ⇒ 用例求值只能走生成器的
  `__private` 补丁（在临时副本上追加 `module.exports.__private = { … }`），
  源码串那一半则是直接对 `checks.js` 的**原文**做正则抽取（不需要导出）；Java 无模块作用域 ⇒
  这两个方法只能取 `public`。
  **V2b 的 server 那份再加 16 条**：`workbook.js` 的 `readWorkbook` 全函数与表头 trim 行、
  `routes/vector-qa.js` 的 `XLSX_MAGIC` 守卫与两通道分发（这**两条钉的是可达性前提**——
  B3 组那 8 条分叉之所以能接受，全靠「守卫在 `readWorkbook` 之前」），
  以及 12 条 `xlsx.js` 片段（`firstbyte` 的 buffer 支 / `readSync` 的首字节分发 /
  `make_json_row` 的 raw 取值·defval·错误格三值 / `sheet_to_json` 的空行保留与无 `!ref` 短路 /
  `finish_cell` 的类型猜测 / `set_text_arr`，再加台账 **#232** 的三条：`dimregex` 本体、
  `parse_ws_xml` 的 **50 字符窗口**、`parse_ws_xml_dim` 的 `s.r<=e.r && s.c<=e.c` 合法性检查）。
  两份累计 **83** 条（core **67** + server **16**；Java 侧用 `VectorQaGolden.compact(key)`（core）/
  `VectorQaWorkbookGolden.compact(key)`（server）读，它们是**纯字符串**不是 JSON）。D 段那条钉的是「**哪些函数是私有的**」——
  `suggestIntent` 与 `cellText` 都不在 exports 里，Node 侧一旦导出面变了这里就红；
  C 段那 6 条钉的是**第三方依赖**（台账 **#225**，新立**纪律 10**）：`readCsv` 的语义压根不在
  被测模块里，宿主一升级 xlsx 这些串就变 ⇒ golden 变 ⇒ 这里红，
  这是「依赖升级导致对拍漂移」的唯一早期信号。
  ⚠ D 段是**纯函数**（`texts.js` 不碰 fs / 时钟 / 随机源），所以既不需要沙箱也没有确定性接缝，
  但入参仍是全声明式：工作表在 `args` 里记成 **spec**，两侧各自用同一份 spec 重建
  （约定 `rows: null` 表示「这张表没有 `rows` 键」，对应 `summarizeSheets` 的产物形状；
  `omitValue: true` 表示 JS 的 `undefined`，因为 JSON 装不下它）。
  ⚠ f32 的 `-0` / `NaN` / `Infinity` 在 `args` 与 `result` 里都是**字符串**：
  `JSON.stringify` 会把它们分别写成 `0` / `null` / `null`，Java 侧就还原不出符号位与 NaN 了。
  ⚠ C 段同样是**纯函数**（不碰 fs / 时钟 / 随机源）⇒ 既不需要沙箱也没有确定性接缝，
  入参三选一：`{text}`（JS 字符串，走 `String(buffer || '')` 支）/ `{bytes}`（0–255 的数组，
  Java 侧还原成同一串 UTF-8 字节，走 `Buffer.isBuffer` 支）/ `{nonString}`（钉 `null` 与假值两支）。
  ⚠ **V2b 的 B 段（xlsx 通道）另写一份 golden**：`--server-out` →
  `server/src/test/resources/parity/vectorqa-workbook-golden.json`（**40 例 / 28940 字节**，
  md5 `ae45e633a364d398a2b2147e53cbb594`）。**必须落 server 模块**，因为 POI 是 server 的
  optional 依赖、core 的 `VectorQaGolden` 读不到 xlsx 字节；同一份生成器写两个文件，
  是为了让「B 段与 C 段共用同一个 Node 进程、同一份夹具目录」这件事在语料上看得出来
  （键序固定：`generator → phase → fixedNow → fixedMillis → fixtureDir → 16 条 *Source →
  xlsx → caseCounts`）。⚠ **core 那份逐字节未变**（md5 仍 `4e2208fd…`、311 例）——
  加 `--server-out` 前后各跑一次、`cmp` 实证。⚠ **V3a 反过来也成立**：加 F 段只动
  `--core-out` 那份（311 → **366** 例、md5 → `b7c384da…`），**server 那份 40 例
  `cmp` 逐字节相同**（md5 仍 `ae45e633a364d398a2b2147e53cbb594`）。
  ⚠ **V3b-1 同理**：加 G0 段只动 `--core-out` 那份（366 → **525** 例、md5 → `14dda6ef…`），
  **server 那份 40 例仍 `cmp` 逐字节相同**。⚠ **V3b-2 再同理**：加 I 段只动 `--core-out` 那份
  （525 → **582** 例、md5 → `6580f4fb…`），**server 那份仍 `cmp` 逐字节相同**；
  确定性**三跑**实证（`/tmp/gb-vq-n3` / `n4` / `doc` 三个不同 `--work-dir`，两两 `cmp` 相同）。
  ⚠ **V3b-3 又同理**：加 H 段只动 `--core-out` 那份（582 → **677** 例、md5 → `dbc81c54…`），
  **server 那份 40 例 / 28940 字节仍 `cmp` 逐字节相同**（md5 仍 `ae45e633a364d398a2b2147e53cbb594`、
  机械抽取串仍 **16** 条）；确定性**三跑**再实证（`/tmp/gb-vq-h5` / `h6` / `h7`，两两 `cmp` 相同，
  其中 **h6 是落库版**）。⚠ **V3b-4 又同理**：加 G 段只动 `--core-out` 那份
  （677 → **709** 例、md5 → `029ce51d…`；首跑 704 例，补完反向验证的夹具缺口后 **+5 例**，
  子对象比对实证**既有 704 例逐字未变**——`changed 0 / added 5`、67 个机械抽取串一个未变），
  **server 那份 40 例 / 28940 字节仍 `cmp` 逐字节相同**（md5 仍 `ae45e633a364d398a2b2147e53cbb594`、
  机械抽取串仍 **16** 条）。⚠ **V3b-5 又同理**：加 K 段只动 `--core-out` 那份
  （709 → **739** 例、md5 → `41c71c3d…`，子对象比对实证**既有 709 例逐字未变**——
  既有顶层键里**只有 `caseCounts` 变了**、新增顶层键 = **7 个 `*Source`** + `csvexport`，
  67 个既有机械抽取串**一个未变**），**server 那份 40 例 / 28940 字节仍 `cmp` 逐字节相同**
  （md5 仍 `ae45e633a364d398a2b2147e53cbb594`、机械抽取串仍 **16** 条）。
  ⚠ **V4 又同理**：加 J 段只动 `--core-out` 那份（739 → **792** 例、md5 → `ec05d1da…`，
  子对象比对实证**既有 739 例逐字未变**——既有顶层键里**只有 `caseCounts` 变了**、
  新增顶层键 = **7 个 `*Source`** + `evaluate`、**19 个既有段的用例对象一个没动**，
  74 个既有机械抽取串**一个未变**），**server 那份 40 例 / 28940 字节仍 `cmp` 逐字节相同**
  （md5 仍 `ae45e633a364d398a2b2147e53cbb594`、机械抽取串仍 **16** 条）。
  ⚠ **V5 又同理**：加 E 段只动 `--core-out` 那份（792 → **871** 例、md5 → `3c4afdad…`；
  首跑 **865** 例，反向验证补完 6 条语料缺口后 **+6 例**，子对象比对实证**既有 792 例逐字未变**
  ——既有顶层键里**只有 `caseCounts` 变了**、新增顶层键 = **28 个 `embed*Source`** + `embed`、
  **20 个既有段的用例对象一个没动**，81 个既有机械抽取串**一个未变**；
  补 6 例时又比了一次：865 → 871，既有 **73** 个 `embed` 用例**一个没动**），
  **server 那份 40 例 / 28940 字节仍 `cmp` 逐字节相同**
  （md5 仍 `ae45e633a364d398a2b2147e53cbb594`、机械抽取串仍 **16** 条）；
  ⚠ **V6 又同理**：加 M 段只动 `--core-out` 那份（871 → **923** 例、md5 → `5f80e76f…`、
  1426195 → **1743187** 字节），既有顶层键里**只有 `caseCounts` 变了**、
  新增顶层键 = **32 个 `worker*Source`** + `worker`、**21 个既有段的用例对象一个没动**，
  109 个既有机械抽取串**一个未变**；**M 段一次跑成、没有「首跑后补语料」那一轮**
  （生成器 `wkArgs` 在写第一版时就已做到「`files` 含 `testset` 恒给 `testsetRows` /
  `testsetVectors`、含 `equivalence` 恒给 `equivalence`」⇒ 不需要为反向验证回头改生成器）；
  **server 那份 40 例 / 28940 字节仍 `cmp` 逐字节相同**
  （md5 仍 `ae45e633a364d398a2b2147e53cbb594`、机械抽取串仍 **16** 条）；
  ⚠ 确定性**双跑**再实证（换一个 `--work-dir` 重跑，两份输出 `cmp` 逐字节相同）。
  ⚠ **`--core-out` 与 `--server-out` 都不能省**：省了 `--server-out`，B 段不重算，
  门禁会**静默漏掉**那份 40 例的 golden。B 段的入参四选一：`{fixture}`（读仓库里的
  二进制夹具名）/ `{bytes}`（0–255 数组）/ `{base64}` / `{nonString}`（钉 `null`）。
  ⚠ **V3a 的 F 段有两条编码口径与前三段都不同**：**入参走 `jsnum`**
  （`Object.is(v,-0) ? '-0' : String(v)`，能把 `-0` 与 `0` 分开）、**出参走 `outnum`**
  （普通 `String(v)`，`-0` 折成 `"0""`——因为 Node 那侧产物就是这么进 JSON 的）、
  **向量行走 `f32row`**（先建真 `Float32Array` 再把 float32 精确字面量记下来
  ⇒ Java 侧 `(float) Double.parseDouble(s)`，绕开 double→float 的二次舍入）。
  另：`describeToJson` 把**八个键全记成字符串**（含 `count`，写成 `"0"` / `"3"`），
  与 `Stats.toJson()` 的 API 形状是**两套**，Java 侧分开实现。
  ⚠ **V3b-1 的 G0 段再加两个哨兵**：`UNDEF = '@undefined'`（JSON 装不下 JS 的 `undefined`，
  而 `normalizeRunParams` 的 `type` 与 `splittableColumns` 的 `config.fields` 缺省值**恰恰是
  `undefined` 而不是 `null`**）与 `NEG_ZERO = '@-0'`（`JSON.stringify(-0)` 是 `"0"` ⇒
  **入参侧也会丢符号位**，而 `numIn` 会**原样返回 `-0`**，台账 #238）。⚠ 哨兵可能嵌在
  `raw` 的**里层** ⇒ 夹具的 `revive()` 必须**递归**下钻（台账 #241）；`encodeRaw()`
  记的是哨兵、**真正喂给 Node 的还是原值**（记录与求值分离）。
  ⚠ **V3b-2 的 I 段有四条自己的口径**：① `args` 里只出现**原始** `config` 与 `raw`，
  两侧都在**现场**归一（`normalizeConfig(raw)` / `normalizeRunParams(raw, cfg, 'check').params`，
  D 段与 G0-② 已钉死）⇒ 走的是**同一条**入口，于是「`thinFields` 缺省 = 所有 `!asQuery` 的列」
  与「`minTextLength` 缺省 8、越界回落 8」两条口径**顺带**被钉住，不用再放专门用例；
  ② `texts` 记成**四元组** `[text, kind, kinds?, fields?]`（`kinds` 缺省 `[kind]`、`fields` 缺省 `[]`
  ⇒ 缺省规则本身就是语料格式的一部分）；③ `placeholders` **必须展开成对象** `{column, value}`
  （台账 **#245**），并由**递归**的 `assertNoUndefined(value, path)` 在每份编码产物上把关
  ——**生成器纪律 13**：`JSON.stringify` 会**静默丢掉**值为 `undefined` 的键（既不写 `null`
  也不留缺键标记），golden 看着合法却是错的，⚠ 显式 `null` 仍要照原样通过；
  ④ `summary.fieldMissing` / `summary.textCountByKind` / 两张直方图这三处对象**记成有序数组**
  （键来自用户数据 ⇒ JS 的 own-property 顺序是产物，纪律 12 的延续；
  Java 侧对应 `JsObjectKeys` + `TreeMap`）。
  ⚠ **V3b-3 的 H 段有五条自己的口径**：① **产物不编码**——H 段的一切值都是普通 JSON
  能装下的（没有 `-0` / `NaN` / `undefined` 需要哨兵），所以既不用 `jsnum` 也不用 `outnum`，
  只有「排序键」这一层需要 `sortValues` 的数值序保证；② **入参记投影**而不是整条记录——
  `judged()` / `identified()` 只记被测函数真正读到的字段，避免语料与无关字段耦合；
  ③ **params 现场归一**：`args` 里只出现原始 `params`，两侧都调 `normalizeRunParams(…, "check")`
  ⇒ `pairWrongRatePct` / `pairLowMarginPct` / `topK` 的缺省值走**同一条**入口（与 I 段同法）；
  ④ **常量面也出 golden**：`TIERS` / `DIAGNOSES` / `EVIDENCE_*` / `ID_TIERS` / `TIER_LABELS`
  的**键序与中文文案**逐字进 golden（4 例），因为前端直接渲染它们；
  ⑤ `low` 是**模板串**（`准确率低于 N%`，`N` 来自 `params.lowAccuracyPct`）⇒ 语料必须覆盖
  「改 `lowAccuracyPct` 文案就变」这一支。
  复算方式见 `03-parity-testing.md` §3.26（A 段）/ §3.27（D 段）/ §3.28（C 段）/ §3.29（B 段）/
  §3.30（F 段）/ §3.31（G0 段）/ §3.32（I 段）/ **§3.33（H 段）**
- `graph-builder-core/src/test/java/.../vectorqa/VectorQaGolden.java`（~~**2469 行**~~ → **3095 行**）—— 批次 V1a + V1b + V2a + V3a + V3b-1 + V3b-2 + V3b-3 + V3b-4 + **V3b-5** + **V4** + **V5** + **V6**
  的共用夹具（⚠ **V7 / V8 一行没动它**：L 段的夹具是另两个新文件
  `VectorQaRoutesGolden` / `VectorQaRouteSources`，见下面那条）：`args()` 反解入参、`assertCase` 逐字比产物（两侧时钟都钉死 ⇒ **不需要归一**）、
  `assertThrows` 按两档处理异常（Node 抛**域内 `Error`** 的逐字比文案，抛 **JS 内建错误**
  （`SyntaxError` / `TypeError` / `RangeError`）的只比「抛了没有」）、`assertSources()`
  逐字对拍机械抽取串（⚠ **63 是 V3b-4 时的值**，V6 之后 core 那份是 **141** 条、
  V7 又在第三份产物里加 **93** 条 ⇒ 全工程 **250** 条，逐批增量见本条末尾的 ⚠ 行）
  + Java 侧的对应量（V2a 另比 6 个：`SNIFF_LIMIT` /
  `DEFAULT_SHEET_NAME` / `HTML_NO_TABLE_MESSAGE` / `SEPARATOR_CODES` / `SEPARATOR_WEIGHTS` /
  `HTML_TAGS`；**V3a 另比 5 个**：`VectorQaMaths.EXACT_PAIR_LIMIT` / `HIST_BIN` / `HIST_BINS`
  / `FINE_BINS` / `FINE_SCALE`；**V3b-1 另比 11 个**：`VectorQaChecks.AGGREGATES` 的三个值与**顺序**、
  `STATUS_LABELS` 的键集与四个**中文文案**（各一条）、`VectorQaEquivalence.UNKNOWN_IDS_SHOWN`（20）
  / `UNKNOWN_IDS_MORE`（`" …"`，前面那个空格是产物）、`VectorQaRunParams.PARAM_KEYS`（**15 个键的顺序
  就是契约**）与五条 `ERROR_*` 文案常量）、`fixedRandom()` / `tickingRandom()` 两个随机源接缝、
  `createIn()` 复刻生成器的默认值合并口径（**只有 4 样有默认值**，`name` / `now` / `config`
  一律以 overrides 为准）、`rel()` 把路径折成相对根目录的 posix 串、`sortedListing()` /
  `keyOrder()` / `component()` / `rows()` / `texts()`，以及 `assertSectionSize` /
  `assertTotal`（守住 `total == 十五段之和 == 525`；⚠ **V6 之后是二十二段之和 == 923**）
  / `assertSectionCovered`（**双向**覆盖守卫）
  / **`assertPrefixCovered(section, expected, prefixes…)`**（V3a 新增：**同一段被两个测试类
  共享**时用的守卫——`maths` 段的 13 例归 `VectorQaDatasetTest`、42 例归 `VectorQaMathsTest`，
  而 JUnit **不保证跨类顺序** ⇒ 两个类各自断言「我这份前缀清单恰好覆盖该段 N 例、不重不漏」，
  否则日后往 F 段加例会**静默漏测**）。
  ⚠ `CASE_COUNTS` 用 `Map.ofEntries` 而不是 `Map.of`：后者最多十个键值对，第十一段一到就编不过
  （而且报错长得像「找不到符号」，很容易误查成导入问题）。
  V1b 另加 **7 个入参还原接缝**：`sheets()` / `sheet()`（从 spec 重建工作表）、
  `normalized(args, field)`（**先归一化再喂给被测方法**，与路由层 `putConfig` / `putIntent`
  的次序一致 ⇒ 归一化自身的偏差也会在这一步暴露）、`extracted(args)`、
  `separators()` / `drop()`（JSON `null` ⇒ Java `null`，两支都要能走）、`value()`
  （`omitValue: true` ⇒ `MissingNode`）、`strings()`。
  V2a 另加 **5 个入参还原接缝**：`csvText()` / `csvBytes()`（`{bytes}` ⇒ Java `byte[]`）/
  `csvNonString()`（`{nonString}` ⇒ `null`）/ `csvWorkbook()`（从 spec 重建工作簿，
  **`sheets` 缺失时返回 `sheets() == null` 的壳**）/ `csvQuery()`（表名查询，`null` 对应 JS 的 `undefined`）。
  **V3a 另加 8 个还原接缝 + 4 个编码助手**：`floatRows()`（`f32row` 字面量 ⇒ `float[][]`）/
  `vectors()` / `datasetExtracted()` / `dataset()`（从 spec 重建 `VectorQaDataset`）/
  `values()` / `quantiles()` / `numStrings(double[])` / `outNum(Double)`（复刻 `outnum` 的
  出参口径），以及 `statsNode(Stats)`（把八键 `Stats` 拼成与 golden **同键同序**的产物）/
  `isNegativeZero(double)`（`Double.doubleToRawLongBits` 比位模式，golden 表达不了 `-0.0`）。
  **V3b-1 另加 15 个还原接缝 + 编码助手**：`revive(JsonNode)`（**递归**认 `@undefined` / `@-0`
  两个哨兵）/ `revivedArg`（取出参里某个键并还原）/ `jsNum` / `maybeNum` / `parseJsNum`
  （三个数字口径：保号串 → double）/ `rankItems()`（`[[id, text], …]` ⇒ `List<Item>`）/
  `scored()` / `ranked()`（四键对象 ⇒ `Scored` / `Ranked`）/ `nameMap()` / `group()`
  （`knownIds` 的**三态**：`undefined` / `null` / 集合，台账 #237）/ `runParamsConfig()` /
  `equivalenceGroups()` / `equivalenceEntries()` / `knownIds()` / `equivalenceText()`。
  **V3b-3 另比 16 个机械抽取串**（H 段的七个函数体全文 `BUILD_PAIRS_SOURCE` /
  `SUMMARIZE_JUDGED_SOURCE` / `BY_ID_ACCURACY_SOURCE` / `ID_HEALTH_SOURCE` / `ID_TIER_OF_SOURCE` /
  `ID_TIER_LABEL_SOURCE` / `WRONG_BY_RANK_SOURCE`，加九组常量原文），
  并新增 H 段的还原接缝 `pairRows()` / `evidences()` / `sharedRows()` / `looRows()` /
  `judged()` / `identified()` / `idAccuracy()` / `idTiers()` / `conflictTally()`——
  ⚠ 其中 `looRows()` 必须让 `bestOtherKinds` 的缺省**跟着** `bestOtherId` 走（台账 **#249**）。
  **V3b-2 另比 2 个机械抽取串**（`PLACEHOLDER_RE_SOURCE` / `TEXT_CHECKS_SOURCE`），
  并新增一条**正则字符类穷举**断言：从 Node 原文里 `compact` 出 `PLACEHOLDER_RE` 那一行，
  断言它**包含** `"/" + VectorQaTextChecks.PLACEHOLDER_PATTERN + "/"` ⇒ 字符类里少一个全角字符
  就红（`assertSources()` 只比字符串，比不出「Java 的 `Pattern` 与 Node 的正则**语义**一致」）。
  ⚠ I 段的**入参还原接缝没有进 `VectorQaGolden`**，而是**局部**在 `VectorQaTextChecksTest` 里
  （`records()` 从四元组 spec 建 `IdRecord` / `run()` 现场归一 config 与 params /
  `project()` 把 `Result.toJson()` 折成生成器 `encodeTextChecks` 的**同一套有序数组形状** /
  `keys()` / `pairs()` / `strings()`）——因为这一段的还原只服务一个测试类，
  放进共用夹具反而会让「谁在用这个接缝」看不出来。
  ⚠ `CASE_COUNTS` 从十二段涨到**二十一段**（`TOTAL = 871`；⚠ **V6 加 `worker: 52` 之后是
  二十二段 / `TOTAL = 923`**），`Map.ofEntries` 那条注意仍然成立
  ⚠ **V3b-4 另加 4 条机械抽取串**（`runChecksSource` 的 **288 行全函数体** /
  `openMatrixWriterSource`（**模块私有** ⇒ 走 `__private` 补丁追加导出）/
  `severitiesSource` / `severityLabelsSource`）⇒ core **63 → 67** 条
  ⚠ **V3b-5 另加 7 条机械抽取串**（`pctSource` / `directionTextSource` / `conflictTextSource` /
  `evidenceTextSource`——四个都是**模块私有** ⇒ 同走 `__private` 补丁——加 `byIdColumnsSource`
  （**2 行**、10 列）/ `detailColumnsSource`（**22 行**、11 张表 / 101 列，单条 **2877 字符**
  是全工程最长的一条）/ `toCsvSource`）⇒ core **67 → 74** 条、全工程 **83 → 90** 条
  ⚠ **V4 另加 7 条机械抽取串**（`evaluateExportsSource`（**4 个**导出名：`parseTestset` /
  `runEvaluate` / `rejectionSweep` / `DETAIL_COLUMNS`）/ `colsSource` / `idSepSource` 两行常量 /
  `parseTestsetSource` / `runEvaluateSource` / `rejectionSweepSource` 三个**全函数体** /
  `evaluateDetailColumnsSource`（evaluate 自己那张 **3 张表 / 35 列**，⚠ 与 `checks.js` 那张
  **11 张 / 101 列**是**两张不同的表**、两条串分别钉；`oosById` 那行是
  `C.BY_ID_COLUMNS.concat([...])` ⇒ 跨文件共享的那 10 列由 K 段的 `byIdColumnsSource` 钉））
  ⇒ core **74 → 81** 条、全工程 **90 → 97** 条
  ⚠ **V5 另加 28 条机械抽取串**（`embed.js` 拆得最细：`embedAll` 一个函数就拆 **14** 条、
  `embedQueries` 拆 **8** 条——它内含三层 try/catch 与两个提前 return，整段抽取会让
  「哪一条守卫变了」在漂移报告里看不出来 ⇒ 按**语义单元**逐条抽）
  ⇒ core **81 → 109** 条、全工程 **97 → 125** 条
  ⚠ **V6 另加 32 条机械抽取串**（M 段 **32 条 / 105 行**，是二十二段里**密度最高**的一段）
  ⇒ core **109 → 141** 条、全工程 **125 → 157** 条
  ⚠ **V7 另加 93 条机械抽取串**——⚠ **它们不在 core 那份里**：`routeSources` 的 **93** 条
  全部住在**第三份产物**（`vectorqa-routes-golden.json`）里，钉的是 `routes/vector-qa.js`
  的原文（19 条映射规则、两个 `Content-Type` 字面量、`PRUNE_INTERVAL_MS` / `KILL_WAIT_MS` /
  `MAX_BODY_BYTES` 一类**造不出语料**的常量与不可注入的口径）
  ⇒ core 仍 **141** 条、workbook 仍 **16** 条、routes **0 → 93** 条、
  **全工程 157 → 250 条**（⚠ 前面那些「全工程 N 条」的累计到此为止都是
  「core + workbook 两份」的口径，V7 起是**三份**）
- `graph-builder-core/src/test/java/.../vectorqa/` 与 server 侧共 **29 个对拍类**
  （**24** 个在 core + **5** 个在 server；共 **348** 个 `@Test` / `@TestFactory` 方法。⚠ 这个数
  **不等于用例数**——`VectorQaRoutesEndpointTest` 那 **1** 个 `@TestFactory` 一个就展开成
  **182** 例。⚠ 原写「**23** 个 / **297** 个方法」是 **V5 收尾时**的值：V6 加了
  `VectorQaWorkerTest` + `VectorQaWorkerLauncherTest`、V7 又加了 `VectorQaDetailRowsTest`
  + `VectorQaRoutesEndpointTest` + `VectorQaControllerTest` ⇒ **V8 据实修正**）——
  A 段（V1a）：`VectorQaIdsTest`（8）/ `VectorQaPathsTest`（8）/ `VectorQaTaskTest`（12）/
  `VectorQaTtlTest`（6）/ `VectorQaVectorsTest`（6）/ `VectorQaJsonlTest`（3）；
  D 段（V1b）：`VectorQaConfigTest`（12）/ `VectorQaTextsTest`（9）；
  C 段（V2a）：`VectorQaCsvTest`（19）/ `VectorQaWorkbookTest`（11）；
  **B 段（V2b，server 模块）**：`PoiWorkbookReaderTest`（18）/ `WorkbookReaderConfigurationTest`（3）；
  **Java-only（V2b，core 模块）**：`VectorQaBinaryFormatsTest`（6）；
  **F 段（V3a）**：`VectorQaDatasetTest`（19）/ `VectorQaMathsTest`（26）；
  **G0 段（V3b-1）**：`VectorQaEquivalenceTest`（12，314 行）/ `VectorQaRunParamsTest`（8，273 行）/
  `VectorQaRankingTest`（12，378 行）——**三段各由一个类独占**，所以覆盖守卫只要
  `assertSectionSize` + `assertSectionCovered`（F 段那种 `assertPrefixCovered` 只在
  「一段被两个类分头拍」时才需要）；
  **I 段（V3b-2）**：`VectorQaTextChecksTest`（**13**，507 行）——**一个顶层键、一个类独占**，
  5 个 golden 分组方法（`fieldMissingScansColumnsOutermost` / `thinScansPlaceholdersThenTexts` /
  `placeholderScansEveryText` / `histogramsFollowJsKeyOrder` / `shapesAreTheContract`）
  各带一份**显式用例清单**（`FIELD_MISSING_CASES` 12 / `THIN_CASES` 23 / `PLACEHOLDER_CASES` 11 /
  `HISTOGRAM_CASES` 8 / `SHAPE_CASES` 3，五份合起来恰好 57、不重不漏）。
  **H 段（V3b-3）**：`VectorQaPairsTest`（**19**，756 行）——**一个顶层键、一个类独占**，
  8 个 golden 分组方法（`constantsAreTheContract` / `summarizeJudgedMatchesGolden` /
  `wrongByRankMatchesGolden` / `byIdAccuracyMatchesGolden` / `idTierOfMatchesGolden` /
  `idTierLabelMatchesGolden` / `idHealthMatchesGolden` / `buildPairsMatchesGolden`）
  各带一份**显式用例清单**（4 / 8 / 4 / 11 / 3 / 3 / 13 / 49，八份合起来恰好 95、不重不漏），
  另含 **2 条 `throws` 用例**（#249）与 **11 个 Java-only 断言**。
  **G 段（V3b-4）**：`VectorQaChecksRunTest`（**20**，564 行）——**一个顶层键、一个类独占**，
  7 个 golden 分组方法（`severitiesConstantMatchesGolden` / `matrixWriterMatchesGolden` /
  `runChecksFullMatchesGolden` / `runChecksPickMatchesGolden` / `runChecksKeysMatchesGolden` /
  `progressSequenceMatchesGolden` / `matrixWiringMatchesGolden`）各带一份**显式用例清单**
  （`CONSTANT_CASES` 1 / `MATRIX_CASES` 6 / `FULL_CASES` 5 / `PICK_CASES` 17 / `KEYS_CASES` 1 /
  `CUSTOM_CASES` 2，六份合起来恰好 32、不重不漏），另含 **13 个 Java-only 断言**。
  ⚠ 本段多一条**入参还原缝**：生成器的 `MW_ITEMS`（矩阵用例的缺省条目表）没进 `args`
  ⇒ 测试类里的 `MW_DEFAULT_ITEMS` 是它的**镜像**（三个条目 A / B / C）。
  **K 段（V3b-5）**：`VectorQaCsvExportTest`（**21**，746 行）——**一个顶层键、一个类独占**，
  **13 个** golden 分组方法（K1 列定义面 **5**：`byIdColumnsSurfaceMatchesGolden` /
  `detailColumnsTableOrderMatchesGolden` / `detailColumnsSurfaceMatchesGolden` /
  `looByIdSpreadsByIdMatchesGolden` / `exportSurfaceMatchesGolden`；K2 `pctNullishMatchesGolden` **1**、
  K3 `directionTextMatchesGolden` **2**、K4 `conflictTextMatchesGolden` **2**、
  K5 `evidenceTextMatchesGolden` **2**、K6 `toCsv*` **3**、K7 `detailTablesMatchGolden` **15**）
  各带一份**显式用例清单**（5 / 1 / 2 / 2 / 2 / 3 / 15，七组合起来恰好 **30**、不重不漏），
  另含 **8 个 Java-only 断言**。⚠ 本段的**入参还原缝也全在测试类里**（同 I 段）：
  `reviveValue`（认 `[类型标签, 字面量]` 二元组）/ `rowsOf`（把 `details.*` 的行数组还原成
  对应的 record）/ `mapColumns`（把三元组 spec 还原成 `Column`）/ `countOf`（数不重叠出现次数，
  ⚠ **空串必须直接拒绝**，否则 `indexOf("")` 步长为 0 ⇒ 测试 JVM 挂死，台账 **#257**）。
  **J 段（V4）**：`VectorQaEvaluateTest`（**27**，1201 行）——**一个顶层键、一个类独占**，
  **15 个** golden 分组方法（J0 表面与常量 **5**：`exportSurfaceMatchesGolden` /
  `colsAndIdSepMatchGolden` / `detailColumnsTableOrderMatchesGolden` /
  `detailColumnsSurfaceMatchesGolden` / `oosByIdConcatsByIdMatchesGolden`；
  J1 `parseTestset*` **18**、J2 `runEvaluate*` **17**、J3 `rejectionSweep*` **9**、
  J4 `evaluateCsv*` 与 display 投影 **4**）各带一份**显式用例清单**
  （`SURFACE_CASES` 5 / `TESTSET_CASES` 18 / `FULL_CASES` 5 / `PICK_CASES` 6 / `KEYS_CASES` 1 /
  `CUSTOM_CASES` 1 / `PROJECTION_CASES` 2 / `THROW_CASES` 2 / `SWEEP_CASES` 9 / `EXPORT_CASES` 3 /
  `DISPLAY_CASES` 1，十一组合起来恰好 **53**、不重不漏），另含 **12 个 Java-only 断言**。
  ⚠ 本段的**入参还原缝也全在测试类里**（同 I / K 段）：`Run` record（`EvalResult` + 进度序列）/
  `SweepRow`（自己实现 `Rejectable`，用来喂 NaN 这类 golden 造不出的入参）/ `params()`
  （走 `normalizeRunParams` 而不是手拼）/ `parseTestset()`（`VectorQaGolden.revive` 深还原 +
  `VectorQaSheet.fromJson` + `known` 集合）/ `vectors()`（`jsnum` 串 → `double[]`，
  ⚠ **可以比 rows 短**，用来造「查询向量缺失」那一例）/ `encodeSweep`（9 条各自的投影，
  **键序必须逐字对**）/ `projectionOf`（J2 那两条自定义投影：`summary` 整份 + `oosReject` +
  行数，或 `summary` + 每行的 `status`/`rank`/`top1Id`/`top1Score`/`topk` 拼接串 + `oosById`）
  / `jsnumOf`（生成器的 `jsnum`：⚠ `null` 走 JS 的 `String(null)` ⇒ 字面量 `"null"`，
  与 `VectorQaGolden.maybeNum` 的口径**不同**）/ `bestOf`（严格大于，镜像 Node 的 `reduce`）/ `rowsOf` / `displayRow`。
  **E 段（V5）**：`VectorQaEmbedTest`（**6 个 `@Test` + 1 个 `@AfterAll`**，926 行）
  ——**一个顶层键、一个类独占**，⚠ **6 个分组方法是十一批里最少的**（E 段六个分组各由
  **一个** `@Test` 按显式清单跑完：`GROUP_E0` 5 / `GROUP_E2` 8 / `GROUP_E3` 18 /
  `GROUP_E4` 17 / `GROUP_E5` 14 / `GROUP_E6` 17，六组合起来恰好 **79**、不重不漏），
  另含 **2 条 Java-only 断言**（`assertSegmentHashNullSemantics`）。
  ⚠ 本段的**入参还原缝也全在测试类里**（同 I / K / J 段）：`FakePort`（按 golden 的脚本
  逐次返回 / 抛错，并记下 `shouldCancel` 的**调用次数**）/ `numToStr`（= 生成器的 `emNums`）/
  `attempt`（`{threw,value}` 与 `{threw,error}` 两种形状）/ `errorShape`（**九键**、键序固定）/
  `dumpPartial`（把断点目录逐文件读回 `{name, raw}`）/ `runEmbedAll` / `runEmbedQueries` /
  `runEmbedQueriesWithCallProjection` / `runTwiceInSameDir`（连跑两趟那一例）/
  `stripBuiltinErrorText`（golden 的 `isVectorQaError:false` 时两侧都剥 `string` + `message`）/
  `assertEmbedCase`（两侧过**同一个序列化器** ⇒ 对称归一）。
  ⚠ 那道 `@AfterAll sectionIsPartitionedAndCovered` 做的是「**五分组 + E0 恰好铺满 79 例
  且与 golden 键集双向一致**」的守卫（照 V3a「`maths` 段被两个类共享 ⇒ 静默漏测」的教训）。
  **M 段（V6）**：`VectorQaWorkerTest`（**10 个 `@Test` + 1 个 `@AfterAll`**，931 行；core）
  / `VectorQaWorkerLauncherTest`（**8 个 `@Test`**，425 行；server，⚠ **V7 扩到 10 例**）
  ——**第一次一个批次同时给 core 与 server 各加一个对拍类**。
  **L 段（V7，server 模块）**：`VectorQaRoutesEndpointTest`（**4 道守卫 `@Order(1)`–`@Order(4)`
  + 1 个 `@TestFactory` `@Order(5)`（182 例回放）+ V8 补的 `@Order(6)` / `@Order(7)` ⇒ 188 例**，
  146 行）+ 两个夹具 `VectorQaRoutesGolden`（**1745 行**，在 `server/parity/`）与
  `VectorQaRouteSources`（**793 行**，在 `server/service/`，93 条机械抽取串的字面量副本）；
  另加 `VectorQaControllerTest`（**8 例**，222 行，钉 Servlet 皮的 `read` / `write` / `dispatch`）
  与 core 的 `VectorQaDetailRowsTest`（**9 例**，428 行，钉 14 张明细表的 round-trip）。
  ⚠ **L 段没有「一个分组方法拍一整段」那种结构**：182 例是**脚本回放**，每例只花一行
  `VectorQaRoutesGolden.assertCase(name)`，**还原接缝全在夹具里**（时序归一 / 沙箱归一 /
  盘上状态快照三件事各做一次）；⚠ 也**只有一个端点测试类**（取舍 ②）：embed 的
  **队列状态跨例继承**，拆成多个类会互相踩。
  ⚠ **V8 是纯验证批**：没加段、没加类、没动语料，只补 **7 条断言**（`1961 → 1968` 例）
  与 **1 个包内 seam**（`VectorQaDetailRows.jsonValue`），见 `03-parity-testing.md` §3.39。
  ⚠ **V8b（父进程关停面）新增 1 个 Java-only 测试类**：`VectorQaMaintenanceTest`（**9 例**，**443 行**，
  server 模块）——钉 hook 的装/摘/线程名/非守护位、`stop()` 与 hook 两路都取消作业、
  SIGTERM 就退且**等到盘上终态落定**、无视 SIGTERM 时**实测等满 5 s** 再升级 SIGKILL、
  排队作业立刻落 `cancelled` 且**永不启动**（跨两个任务）、向量化作业只置协作式标志、
  两路撞车只取消一次、`stop()` → `start()` 重新装 hook；`1968 → 1977` 例。
  ⚠ 关停面 **Node 侧没有对位物**（Node 的 fork 子进程靠 `process.on('disconnect')` 自己退）
  ⇒ **不进 golden、也不算对拍类**，上面「**29 个对拍类 / 348 个方法**」的计数**不变**；
  期望值一律写**字面量**（`"cancelled"` / 那行中文关停日志），见 `03-parity-testing.md` §3.40。
  ⚠ **V8c（Spring 注册路径面）再新增 1 个 Java-only 测试类**：`VectorQaControllerMappingTest`
  （**6 例**，**341 行**，server 模块）——钉**注解拼出来的注册路径**：用 Spring 自己的
  `RequestMappingInfo.combine` 把类级 + 方法级拼一遍并断言正好是 `{"/api/vector-qa", "/api/vector-qa/**"}`
  （`PathPatternParser` 与 `AntPathMatcher` 两种策略都钉）、真起 `RequestMappingHandlerMapping`
  把 **19** 条端点逐个 `getHandler` ⇒ 全落到 `dispatch`、`OPTIONS` 三发 ⇒ 204 + 三条 CORS 头 + 空体
  （⚠ **V8d 改了这条的写法**：先断 mapping 层拿到的是 Spring 内部的 `HttpOptionsHandler`、**不是**我们的
  `dispatch`——原先只断 `isInstanceOf(HandlerMethod.class)` 是条**假保险**，那个内部类也被包成 `HandlerMethod`）、
  裸前缀的 404 壳逐字是 `VECTOR_QA_NOT_FOUND`、前缀外 6 条一条都不吃、
  跨域真预检**到不了** `dispatch`（⚠ 原记为已知分歧 #277，**V8d 已关闭**：现在这条钉的是
  「Spring 那一层的原始行为」= `VectorQaOptionsFilter` 被摘掉 / 被宿主覆盖时的**报警器**）；`1977 → 1983` 例。
  ⚠ 这一面**也是 Node 侧没有对位物**（Node 的挂载点由宿主决定）⇒ **不进 golden、也不算对拍类**，
  「**29 个对拍类 / 348 个方法**」的计数**仍不变**；期望值一律写**字面量**
  （`"/api/vector-qa"` / `19`，**不引** `VectorQaRouter.PREFIX`），见 `03-parity-testing.md` §3.41。
  ⚠ **它存在的唯一理由是一条真 bug**：V7 把方法级写成绝对前缀 ⇒ Spring **拼接**成
  `/api/vector-qa/api/vector-qa/**` ⇒ 19 个端点在真机上**全部 404**，而 L 段 182 例与
  `VectorQaControllerTest` 8 例驱动的都是**直接构造**的 `VectorQaHttpRequest`、
  **绕开了 Spring 的派发** ⇒ 三轮全绿都没发现（台账 **#276**）。
  ⇒ **纪律**：**注册面也是被测面**。
  ⚠ **V8d（Servlet 派发面）再新增 1 个 Java-only 测试类**：`VectorQaOptionsFilterTest`
  （**9 例**，**310 行**，server 模块）——钉 `OPTIONS /api/vector-qa/**` **由谁在哪一层答**：
  前缀内四发 ⇒ **204** + `containsExactlyElementsOf` **正好三条 CORS 头（含插入序）** + 空体 +
  **无 `Content-Type`** + `chain.doFilter` **0 次**；带 `Origin` + `Access-Control-Request-Method` 的
  **真预检同形**（⇒ **#277 / R10 关闭**）；六种别的方法与前缀外五发一律放行（且 `isSameAs(request)`）；
  router 说不管时交回 chain、一个头都不写；**1MB** 请求体**不被缓冲**；
  两例**真起 `DispatcherServlet`** 钉「没 Filter = **200 + `Allow` + `Accept-Patch`**、`dispatch` 不跑」
  与「串上 Filter = **204 + 三条头**、没有 `Allow`」；反射钉它是 `GraphBuilderServerConfiguration`
  的**第 27 个** `@Bean @ConditionalOnMissingBean`；`1983 → 1992` 例。
  ⚠ 这一面**也是 Node 侧没有对位物**（那三条头 V7 就移植进 `VectorQaRouter` 了、**在 golden 里**；
  没有对位物的是「**谁在什么位置答这一发**」——Node 的分发器直接挂在 `server.js` 的 `req` 上）
  ⇒ **不进 golden、也不算对拍类**，「**29 个对拍类 / 348 个方法**」的计数**仍不变**；
  期望值一律写**字面量**（三条头的名与值、`Allow` 那一串、`204`、`27`），
  见 `03-parity-testing.md` **§3.42**。
  ⚠ **它存在的理由也是一条真 bug**（宿主机复验 V8c 时冒烟第②步撞出）：`1983 例全绿`、
  `GET /env` 已 200，但 `OPTIONS /tasks` 是 **200 + `Allow`** 而不是 204 ⇒
  **纪律再补一条**：**注册面对了 ≠ Servlet 派发面对了**（钉派发面必须**真起 `DispatcherServlet`**；
  V8c 那个夹具只起 `RequestMappingHandlerMapping`，照不到这一层）。
  ⚠ **V8e（wire 面 + 关停日志面）再新增 2 个 Java-only 测试类**（宿主机复验 V8d 时撞出的
  第三、第四条真 bug）：`ContentTypeWriterTest`（**9 例**，**317 行**，server 模块）——
  **真 connector `Response` + `ResponseFacade`、不绑端口**，按 `Http11Processor.prepareResponse`
  的规则把它投影成「wire 上的值」再断言；含**根因对照组**（只用 `setHeader` ⇒ wire 是
  `text/csv;charset=utf-8`，钉住「不是我们抄错字面量」）、剥两层 `HttpServletResponseWrapper`、
  「会归一化但不是 Tomcat」的容器 ⇒ **不抛且头绝不丢**、其它头的名字/值/相对次序与
  `Content-Length` 一概不碰，以及**两个真端点的端到端**（`VectorQaController.write` 的 CSV 下载
  与 `AuditStreamController.auditStream` 的 SSE；正文那一面由夹具 `BodyCapturingResponse` 接走，
  因为裸 connector `Response` 没有 `OutputBuffer`）。`VectorQaLogSinkTest`（**4 例**，**149 行**）——
  logback 的 `ListAppender` 挂在**字面量**名 `"com.graphbuilder.server.vectorqa"` 上，
  根因那颗先把 JUL 根 handler **全摘掉**复现关停时刻（`@AfterEach` 逐个装回去）⇒ 旧实现必红；
  另钉 `{}` / `{0}` 逐字透传与 `stackTraceOf` 的第一行形状。
  `ServerConfigurationWiringTest` 补 1 条断言钉「注册表拿到的 `logSink()` 就是
  `VectorQaLogSink.SYSTEM`」（例数仍 **8**）；`1992 → 2005` 例、`181 → 183` 类。
  ⚠ 这两面**同样是 Node 侧没有对位物**（`Content-Type` 的字面量与那行中文日志文案
  **早在 golden 里**，没有对位物的是「**谁在哪一层把它写出去**」「**关停时刻哪个日志门面还活着**」）
  ⇒ **不进 golden、也不算对拍类**，「**29 个对拍类 / 348 个方法**」的计数**仍不变**；
  三份 golden 的 md5 **逐字未变**（连续第五个零语料改动批次）。
  ⇒ **纪律再补两条**：① **wire 面 ≠ 容器 API 面**（容器会把 `Content-Type` **重新序列化**，
  而 `MockHttpServletResponse` **不归一化** ⇒ 既有测试「看起来一直是对的」）；
  ② **关停路径上别用 `System.Logger`**。见 `03-parity-testing.md` **§3.43 / §3.44**、台账 **#281–#283**。
  ⚠ **V8f（关停双路径的并发面）零新增测试类、给 `VectorQaMaintenanceTest` 补 2 例**
  （宿主机复验 V8e 时撞出的第五条真 bug：SIGTERM 下那行「已取消在跑/排队作业 1 个」打了**两行**、
  线程名分别是 `[tor-qa-shutdown]` 与 `[ionShutdownHook]`、**同一毫秒**）：
  `hookAndDestroyPathRacingCancelOnlyOnce` 用 `CyclicBarrier` 让 hook 与 `destroyMethod`
  **同一毫秒**放闸，再用 `launcher.ignoreSigterm = true` 让 `runActive` **挂住**
  （子进程不退 ⇒ waiter 不清活跃位）⇒ **确定性**复现真机那个交错，断 `signals`
  `containsExactly("SIGTERM","SIGKILL")`（不是各来一遍）、日志 `containsExactly` **一行**、
  盘上 `cancelled`、活跃位已清；`racingPathsClaimAnInFlightEmbeddingJobOnlyOnce`
  是向量化那一侧的同款（`cancelTaskWork` 对活跃 embed 也只置标志、不清 `embedActive`
  ⇒ **同一个形状**，且不吃那 5 s）。`9 → 11` 例、`2005 → 2007` 例、测试类仍 **183** 个
  （钉的是「双路径的**互斥**」：认领挂在 **job 对象**上 ⇒ 日志一行、SIGTERM 一发、只等一轮）。
  ⚠ 这一面**同样是 Node 侧没有对位物**（Node 没有「两条关停路径」这回事，`cancelAllInFlight()`
  本身零 golden 覆盖）⇒ **不进 golden、也不算对拍类**，「**29 个对拍类 / 348 个方法**」的计数**仍不变**；
  三份 golden 的 md5 **逐字未变**（连续第六个零语料改动批次）。
  ⇒ **纪律再补一条**：**并发面也是被测面**——双路径/多线程的**互斥**不能用**顺序**调用钉
  （旧那颗 `hookAndDestroyPathDoNotCancelTwice` 钉的正是顺序交错，`1992 例全绿` 照不到真机；
  V8b 当时写下的「`cancelAllInFlight()` 天然幂等 ⇒ 第二路返回 0、连日志都不打」那句**只在顺序时成立**）。
  见 `03-parity-testing.md` **§3.45**、台账 **#284**。
  ⚠ **V8g（取消对 `pumpRuns()` 的原子性）零新增测试类、再给 `VectorQaMaintenanceTest` 补 1 例**
  （**V8f 收尾自证**时撞出来的**间歇性**失败：11 例里挂 1 例、`expected: "cancelled" but was: "queued"`、
  整例 **10.04 s**；单跑 0.379 s 全绿、整类连跑 10 次全绿 ⇒ 约 **1/11**，而源码与 V8f 收尾时**逐字节相同**）：
  根因是 `cancelAllInFlight()` 当时「认领在锁里、按 `taskId` 逐个取消在**锁外**」，取消活跃运行会让
  waiter 走 `finishRun` → `runActive = null` → **`pumpRuns()`**，把**排队那条提起来并真启动子进程**；
  第二轮 `cancelTaskWork` 若恰好在 `job.child` 还没赋值那一刻看到它 ⇒ 置了 `cancelled` 却
  **一发 `terminate()` 都发不出去** ⇒ 关停期间白起子进程、盘上那条运行停在 `queued`、
  测试里 `awaitIdle` 空转满 10 s。修法：认领 + 取消并进**同一次** `synchronized (lock)`
  （`lock` 可重入、段内无任何等闩动作），等子进程退出那段**刻意留在锁外**。
  新钉 `cancellingTheActiveRunMustNotPumpTheQueuedOne` 给 `RecordingLauncher` 加 `signalDelayMillis`
  （发完信号后卡在调用方线程里 400 ms）⇒ 把那个几微秒的窗口放大成**必然命中**（修前确定性 RED、
  修后确定性 GREEN）。`11 → 12` 例、`2007 → 2008` 例、测试类仍 **183** 个、`541 → 580` 行。
  ⚠ 这一面**同样是 Node 侧没有对位物**（Node 单线程 ⇒ 那个取消循环天生原子）⇒ **不进 golden、
  也不算对拍类**，「**29 个对拍类 / 348 个方法**」的计数**仍不变**；三份 golden 的 md5
  **逐字未变**（连续第七个零语料改动批次）。
  ⇒ **纪律再补一条**：**间歇性失败一律当缺陷查到底，不许靠复跑洗绿**——V8b 那颗
  「排队的作业不会被顺手启动」的钉子**本来就冲着这个性质写**，只是窗口太窄 ⇒ 11 次才撞上 1 次；
  钉不住不是「测试写错了」，是**被测代码真有竞态**。
  见 `03-parity-testing.md` **§3.46**、台账 **#286**。
  ⚠ **V8h（关停日志与 logging 系统 teardown 的发生顺序）零新增测试类、再给 `VectorQaMaintenanceTest` 补 1 例**
  （**宿主机复验 V8f/V8g** 时撞出来的第六条真机偏差：行为面**全对**，但那行「`[vector-qa] 关停：已取消在跑/排队作业 1 个`」
  在 stdout 里 `grep -c` = **0**、整个关停阶段无任何输出，而手册 §5.1 的判据是**恰好一行**）：
  根因不在「日志走哪个门面」而在「**谁先谁后**」——`logging.register-shutdown-hook` 缺省 **true** ⇒
  `LogbackLoggingSystem` 的 `LoggerContext.stop()` 挂在 Spring `SpringApplicationShutdownHook` 的**第 ③ 步**，
  而 `destroyMethod = "stop"` 跑在**第 ① 步**（`closeAndWait` 同步关上下文）里面；V8f 的逐 job 认领让
  hook 那一路**几乎总是先抢到**作业 ⇒ `stop()` 数到 **0**、**毫秒级返回**（探针实测 **0.023 s**）⇒
  上下文立刻关完、logback 在 **t+ε** 被停 ⇒ hook 那一路 **t+5 s** 写的那行**落进死 appender**。
  修法：`VectorQaMaintenance` 加「**关停轮次闩**」（`roundLock` + `roundLatch` + `enterRound()` / `exitRound()`
  + 上界常量 `ROUND_JOIN_MILLIS ≈ 11 s`）——**后到那一路必须 join 先到那一路的完整一轮（含日志语句本身）才返回**，
  join 之后**仍跑自己那一遍**（不重开 V8f 拒绝掉的「一次性闸门」那个洞）。
  新钉 `theLatePathMustNotReturnBeforeTheShutdownLogLineIsWritten` 给 `CollectingLogs` 加
  `enteredShutdownLine` / `logDelayMillis` 两个旋钮 ⇒ 修前确定性 RED、修后确定性 GREEN；
  另用**真 JVM + 真 `SIGTERM`** 探针复核（修前 `grep -c` = **0**、修后连跑四次都是 **1**，
  墙钟 `5.0217 s` → `5.0231–5.0244 s`，**没翻倍**）。
  `12 → 13` 例、`2008 → 2009` 例、测试类仍 **183** 个、`580 → 642` 行；主代码 `VectorQaMaintenance`
  `188 → 296`、`VectorQaLogSink` `84 → 99`（全是注释），`VectorQaJobRegistry` **一行未改**。
  ⚠ 这一面**同样是 Node 侧没有对位物**（单线程 + `console.log` **天生直达 stdout**，既没有「两条关停路径」、
  也没有「框架会在关上下文之后把日志系统停掉」这回事）⇒ **不进 golden、也不算对拍类**，
  「**29 个对拍类 / 348 个方法**」的计数**仍不变**；三份 golden 的 md5 **逐字未变**（连续第八个零语料改动批次）。
  ⇒ **纪律再补两条**：① **「日志能不能落盘」是发生顺序问题、不是门面选择问题**（V8e 换到 SLF4J
  只保证「有人接」，不保证「接的那一刻它还活着」）；② **给重复副作用去重之前，先查它是否顺带承担着
  另一个隐性职责**（V8f 的「数到 0 就早退」既是「两行日志」的成因，也是「挡住 logging teardown」的机制）。
  见 `03-parity-testing.md` **§3.47**、台账 **#288**。
  每类 `@AfterAll` 跑段守卫 + 双向覆盖守卫，core **923** 例 + server **40** 例（workbook）
  + server **182** 例（routes）一例不漏。
  ⚠ C 段除 golden 走表外另有 **12 个 Java-only 断言**（V2b 再加 **11** 个、V3a 再加 **14** 个、
  V3b-1 再加 **17** 个（6 + 5 + 6）、V3b-2 再加 **8** 个、V3b-3 再加 **11** 个、
  V3b-4 再加 **13** 个、V3b-5 再加 **8** 个、V4 再加 **12** 个、V5 再加 **2** 个、
  **V6 再加 4** 个，累计 **112**；⚠ V6 起这一项按 Java-only **方法**计——`VectorQaWorkerTest` 的
  四个方法各钉一组口径（CLI 三面 / 三个水合器 / 父死子亡探针 / 等价组差分），
  再往下数「断言条数」会与前面几批不同口径；
  ⚠ **V7 / V8 起这一项停更**：L 段那 182 例**全走 golden 回放**、不算 Java-only，
  而 Java-only 那部分改由两个**独立类**承接（`VectorQaControllerTest` **8** 例、
  `VectorQaDetailRowsTest` **9** 例），**V8 补的 7 条**、**V8b 的 `VectorQaMaintenanceTest` 9 例**、
  **V8c 的 `VectorQaControllerMappingTest` 6 例**、**V8d 的 `VectorQaOptionsFilterTest` 9 例**
  也全是 Java-only ⇒ 与「累计 112」不是同一口径，**不并入**），
  钉的是 golden 表达不出来的东西：
  已登记分叉 #226 的两侧（`documentedDivergences`）、未移植分支的**拒绝面**
  （`unportedBranchesAreLabelled`：`branch()` 要能报出 zip / lotus / rtf / dbf / xlml / html / eth / dif）、
  `firstbyte` 哨兵的**为什么**（`missingBytesNeverSatisfyComparisons`）、`jsTrim` 的宽空白集
  （`headersUseJsTrim`）、表名恒 `Sheet1`（`sheetNameIsAlwaysSheet1`）、`guessSep` 的
  （计数，权重）裁决（`guessSepPicksByCountThenWeight`）、手写 `stripQuotedSpans` 与 JS 正则的等价
  （含 **U+0085 在 JS 里不是行终止符**这条：Java 的 `.` 默认吃它 ⇒ 不能用 `Pattern`）、
  `JsUtf8` 的替换粒度（`jsUtf8MatchesNodeReplacementGranularity`）、
  以及「`toJson()` 对 null 字段就是**没有这个键**」（`nullSheetsWorkbookOmitsKeyFromJson`）。
  ⚠ **V2b 的 11 个 Java-only 断言**分两处：`PoiWorkbookReaderTest` 里 5 个
  （数值字面量的 JS 写法、`NaN` 在表头是 `"NaN"` 而在数据行是 `null`、表头 trim 而数据行不 trim、
  分叉的 Node 产物**确实带类型猜测**、以及**倒序 `<dimension ref>` 不被采纳** ⇒ 与「没有 `!ref`」同形），
  `VectorQaBinaryFormatsTest` 整个类 6 个（`firstbyte` 的 **14 个分支**表驱动 + `zip` 支的
  `n[2]<9 && n[3]<9` 上界 + 缺位哨兵 `0x100` + DBF 兜底的**月日合理性** +
  `isPoiReadable` 正好三支 + 穷举 256 个首字节证明 `labelOf` **永不返回 null**）。
  这 11 个是反向验证第 02 / 18 / 20 条**唯一**的看守（#224 三分法里属 ⓐ：产物没进 golden）。
  ⚠ **V3a 的 14 个 Java-only 断言**钉的是 golden **表达不出来**的四类东西：
  ① `-0.0` 与 `0.0` 的**位模式**区分（golden 的出参口径把 `-0` 折成了 `"0"`，
  只能靠 `Double.doubleToRawLongBits` 在 Java 侧单独钉）；② `HIST_BINS` 是**推导量**
  （`javaOnlyHistBinsIsDerived`：断言它等于 `(int) JsNumbers.round(2.0d / 0.02d)`，
  这条正是 #235 那个 ⓒ 的**另一半**——写死成同一个值不可观测，但「依赖显式」这件事可观测）；
  ③ `CHECKS_EXPORTS_SOURCE` 里的 **32 个导出名**逐个存在于源码串（用
  `Pattern.compile("(?m)^ {2}([A-Za-z_$][A-Za-z0-9_$]*),?$")` 从串里**解析出来**再比，
  不是手抄一张表 ⇒ Node 侧导出面一变就红）；④ `Stats.toJson()` 的 **API 形状**
  与 golden 的 `describeToJson`（全字符串）是**两套**、互不混淆。
  它们是反向验证第 2 / 2b / 32 条的看守。
  ⚠ **V3b-1 的 17 个 Java-only 断言**（G0-① 6 + G0-② 5 + G0-③ 6）钉的是**五类**东西：
  ① 七个值类型 `toJson()` 的 **API 形状与键序**（`Parsed` / `Suggestion` / `RunParams` / `Result` /
  `Ranked` / `Verdict` / `Combo` / `TopEntry`——golden 记的是紧凑串，「数字而非串」
  「`null` 而非 `0`」「`-0.0` 写成 `0`」这三条只有在 Java 侧**重新构造对象**时才照得到）；
  ② `PARAM_KEYS` 与 `RunParams.toJson()` 的键序**逐条相同**（`paramKeysMatchJsonOrder`：
  15 个键的顺序就是契约，前端表单按它渲染）；③ `STATUS_LABELS` **不可变**且四个 `STATUS_*`
  常量与键集一致、`AGGREGATES` 的三个值与**顺序**（`constantsAreTheContract` /
  `statusLabelsAreFrozen`）；④ **对象同一性**：`groupOf` 返回的是索引里**同一个** `Set`
  （`isSameAs` 而不是 `isEqualTo`——「共享」这件事 golden 表达不出来，而它是
  「改一个组等于改索引」这条语义的全部）；⑤ **入参不被改动** + `splittableColumns` 的顺序恒为字段序
  + 五条错误文案常量与产物里的串**逐字相同**（`errorMessagesAreTheContract`）
  + `suggestEquivalenceByName` 的**两个重载**产物一致（`typedEntryMatchesJsonEntry`）。
  它们是反向验证 **12 条**变异体的**唯一**看守：E05 / E09（共享 `Set`）、
  R25（`PARAM_KEYS` 换序）、R26 / R27 / R29（`toJson` 的形状与键序）、
  C01 / C02 / C03（两个常量的值、文案与键序）、C29 / C30 / C32（三个 `toJson` 的键序与
  `jsNumber` vs `put`）。
  ⚠ **V3b-2 的 8 个 Java-only 断言**（全在 `VectorQaTextChecksTest`）钉的是**四类**东西：
  ① 八个 record 的 `toJson()` 是 **API 形状**（`jsonShapesAreApiShapes`：数字而非串、
  `null` 而非 `0`、`short` 而不是 Java 组件名 `shortRows`）——golden 记的是紧凑串，
  「JSON 键名与值类型」这一层只有重新构造对象才照得到；
  ② `JsObjectKeys` 的**边界表**（`arrayIndexRuleIsExact`：`"0"` / `"10"` / `"4294967294"` 是数组索引，
  而 `"01"` / `"1.0"` / `"-1"` / `" 1"` / `"1 "` / `"4294967295"` / `""` / 21 位数字串**都不是**；
  `jsKeyOrderSortsIndicesAndDedupes`：整数样键提前 + 数值升序 + 非索引键去重保首次出现序 +
  `order(Collection)` 对 `null` 兜底）——**golden 里根本没有「非法键」这种输入**，
  这一整张表只能靠 Java-only 钉；
  ③ **对象同一性**（`thinSummaryFieldsIsTheSameListInstance`：`summary.thin.fields` 用的是
  `params.thinFields()` 那个 `List` **实例**，`isSameAs` 而不是 `isEqualTo`——与 G0 段
  「共享 `Set`」同一口径）与**迭代序即产物序**（`histogramIterationOrderIsProductOrder`：
  `TreeMap` 升序 vs `JsObjectKeys` 序两张表**分开**钉）；
  ④ **纯函数性与拒绝面**（`textChecksIsPureAndToleratesMissingSubObjects`：`fieldCounts` /
  `placeholders` 缺失时走 `|| {}` / `|| []` 兜底且不改入参；`nullRecordsThrowsLikeNode`：
  `records == null` **抛 NPE**，对齐 Node 的 `TypeError`，**不许**兜成空表；
  `placeholderPatternCoversExactlyFourCharacters`：字符类穷举四个码位任意混排、
  `{2,}` 无上界、无锚 ⇒ `find()` 而不是 `matches()`）。
  它们是反向验证 **10 条**变异体的**唯一**看守：T23（`fields` 存副本）、
  T47（`null` 兜成空表）、J01 / J02 / J03 / J04 / J07 / J09 / J10（`JsObjectKeys` 的
  上界、前导零、长度上限、去重、负号与 `null` 兜底）。
  ⚠ **V3b-3 的 11 个 Java-only 断言**（全在 `VectorQaPairsTest`）钉的是 **golden 照不到的那一类东西**：
  ① **键序即契约**——`LooRow` 的 **21 键**序（就是 `checks.js:496` 那个字面量的序）+
  「`null` 的 `kinds` / `topk` 是 JSON `null` 而**不是**空数组」、`PairRow` 恰好 **18 键**且
  **没有** `_sort`（Node 侧排序后 `delete` 掉了）、`Evidence` 的 `typeLabel` 排在**最后**
  （它是最后一步 `map` 追加的）+ identical 那条的 `otherScore` 是**硬编码的 1**、
  `IdTiers` 的键序是 `ID_TIERS` 而**不是**出现顺序 + 缺席的分级**补 0**、
  `IdHealthRow` 在 base 之上**追加**三个键（**13 键**）；
  ② **条件键的位置**——`IdAccuracy.topkHits` 是**夹在中间**的条件键（`topK == 0` 时整个键缺席，
  所以它「在不在」与「在哪」都是产物，台账 **B02** 的判据正靠它）；
  ③ **内部键不外泄**——`PairSide`（产物里的 `ab` / `ba`）只有 **4 键**
  （`evaluated` / `wrong` / `indistinguishable` / `lowMargin`），内部的 `problems` / `rate` /
  `lowRate` **不进**产物；
  ④ **三张文案表不可变** + `EVIDENCE_TYPES` 复用 `VectorQaChecks.STATUS_WRONG` 这个**同一个串**
  （两处文案漂移会同时红）+ `MAX_EVIDENCE`(10) / `SHARED_TEXT_MIN_IDS`(3) / `MAX_CONFUSED_WITH`(3)
  三个门槛的字面值；
  ⑤ **纯函数性与 JS 语义的残留**——`VectorQaMaths.sortValues` 返回**新数组**且不改入参
  （`buildPairs` 的 `correctMargins` 与 V3b-4 的 `interVals` 共用它）、
  `idTierLabel` 对五个合法 tier 之外的值返回 **`null`**（Node 侧是 `undefined` ⇒
  `JSON.stringify` 会把整键丢掉）而 `low` 的内插是 **JS 数字串**（`1e+21` /
  `0.30000000000000004`，不是 `Double.toString`）、空集 margin 产物**没有** `approximate` 键 +
  `summarizeJudged` 的 `queries` 就是**行数**（含 `not_evaluable` 的行）、
  `byIdAccuracy` 对同一行里**重复出现的 ID 各记一次**（⇒ 各 ID 的 `queries` 之和可以**大于**行数）。
  另有一条 **#249 的拒绝面**（`buildPairsRejectsNullKinds`：`kinds` / `bestOtherKinds` 为 `null` 时
  两侧都**必须抛**，Node 是 `ka.join` 的 `TypeError`、Java 是 `String.join` 的 NPE，只比「抛了没有」）。
  ⚠ `assertTotal()` 在 V1a 交付时**只定义未调用**（`VectorQaGolden.java` 里有、没人跑），
  V1b 已接进 `VectorQaIdsTest.nodeSourceExpressions`，`total` 这条守卫从此真的生效
- `parity/verify-goldens.sh`（**220 行**）—— 遗留收口轮补的**语料漂移门禁**：
  「快照 → 重跑全部生成器 → 逐字节比对 → 还原（`trap … EXIT INT TERM`）」。
  命令清单**直接从 README 的 bash 块里抽**（单一事实来源，不另维护 manifest），
  被比对的产物是两个模块的 `src/test/resources/parity/` 加三个由 `emit-*.py` **整文件生成**的
  `.java`。27 条命令里 **23 条**参与校验、3 条只写 `/tmp`（期望值内联在 Java 常量里，自动跳过）、
  1 条（`golden`）读真实 `data/` 属**环境相关**（默认跳过，`--with-env-dependent` 才校验，台账 **#219**）。
  本机实跑 **23/23 逐字节相同**（含 `auditstream` 49s 重算，md5 仍是 `55c3ad61…`；
  批次 V1a 新增的 `vectorqa` 已在门禁内）。
  用法与分片建议见 `03-parity-testing.md` §3.25

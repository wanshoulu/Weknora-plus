# graph-builder 后端 Java 化转换方案

> 目标：把 Node.js 版 `graph-builder` 的后端能力移植到 JDK 17，代码落在
> `graph-builder-java/`，最终作为模块并入既有 Java 平台；迁移期间与 Node 版
> **共用同一份 `data/` 目录**，支持按路径灰度、随时回滚。

本文是方案总纲。配套文档：

| 文档 | 内容 |
| --- | --- |
| `01-module-mapping.md` | JS 源文件 → Java 类的逐文件映射与移植状态 |
| `02-api-contract.md` | HTTP 端点对照（已实现 / 501 未移植）、响应壳、错误码 |
| `03-parity-testing.md` | 双跑对拍方法、golden fixture、JS↔Java 语义差异专项 |
| `04-integration-guide.md` | 宿主 Java 平台集成手册（依赖、装配、Bean 覆盖点、配置对照） |

> ⚠ **本文各节里凡涉及批次 3A 的「内网 ccbNewClient 信封 / `MODEL_MODE=offline` / `OFFLINE_MODEL_*` /
> `offlinemodel-golden.json`（287 例）」的内容，都已在 SPI 改造中整体删除**（不是废弃、不是关掉）。
> LLM 路由收口（`LlmRoutes` / `RoutedLlmClient` / `HttpTransport` SPI）**保留**，删掉的只是内网协议那一半。
> 现状与破坏面统一见 `01-module-mapping.md` 顶部那段（删除清单）、`02-api-contract.md` §2.8
> （`/healthz` 少一个键）与 `04-integration-guide.md` §4 / §7（私有接口的 Bean 覆盖点与配置面），
> 下文的分批记录只保留「当时怎么做的」。

## 1. 现状盘点

Node 侧（`graph-builder/`）后端规模：

| 区域 | 行数 | 说明 |
| --- | --- | --- |
| `server.js` | 165 | HTTP 入口、健康检查、静态托管、路由分发 |
| `routes/org-graph.js` | 3903 | 主战场：资产/模板/草稿/校验/发布/质量/部署，35+ 端点 |
| `routes/graph-builder-tools.js` | 294 | 节点评审（依赖 LLM） |
| `routes/vector-qa.js` | 998 | 向量质检（独立功能域） |
| `tools/*.js` | ~20400 | 领域逻辑：校验器、质量流水线、源模型、图后端、向量库、LLM、离线模型 |
| `scripts/*.js` | 1173 | 运维脚本（schema 初始化、部署、对拍） |
| `tests/*.test.js` | 13208 / 49 文件 | `node:test`，移植期的行为基准 |

决定转换策略的五个特征：

- **无框架**：原生 `http` + 手工路由 + 手工 JSON 收发，没有 ORM、没有 DI。
- **文件即数据库**：状态全部落在 `data/graphs/org/custom/<assetId>/` 的 JSON 文件里
  （manifest / 草稿 / 版本 / 质检 / 豁免 / 发布请求快照），配 per-asset 进程内锁。
- **文档是开放结构**：图谱文档、模板、源模型的字段由模板驱动，不是固定 schema。
- **外部依赖重**：Neo4j / HugeGraph / Milvus / SSH 隧道 / LLM 网关 / xlsx·docx·pdf 解析。
- **产物要逐字节兼容**：草稿与版本文件、内容摘要（sha256）、质检 finding 指纹
  （sha1 前 16 位）都参与跨版本比对，序列化差异会直接表现成「无谓的全量变更」。

## 2. 转换策略

### 2.1 三条硬约束

1. **契约不变**：URL、查询参数、请求体字段、响应体字段与**字段顺序**、错误码、HTTP 状态码
   与 Node 版一致，前端（`web/`，React）零改动。
2. **数据不变**：Java 版读写的文件与 Node 版是**同一份**、同一格式（两空格缩进、键序保留、
   UTF-8 不转义中文）。这是灰度与回滚的前提——任何时刻切回 Node 版都不需要数据迁移。
3. **缺口不伪装**：未移植端点一律 `501 ORG_GRAPH_NOT_PORTED`，绝不返回「结构正确但内容为空」
   的假成功；网关据此把该路径继续分流到 Node 版。

### 2.2 技术选型

| 维度 | 选择 | 理由 |
| --- | --- | --- |
| 构建 | Maven 多模块 | 与既有 Java 平台一致；可只发布 `core` 供宿主直接依赖 |
| JDK | 17（`maven.compiler.release=17`） | 用户指定；record / switch 模式匹配大幅减少样板 |
| Web | Spring Boot 3.3.5 | 宿主大概率同栈；`@Import` 即可并入，也可独立起进程 |
| JSON | Jackson 2.17.2，动态结构一律 `ObjectNode`/`JsonNode` | 不做全量 POJO 化：模板驱动文档字段开放，POJO 会丢字段、乱键序 |
| 图后端 | `java.net.http.HttpClient` 直连 REST | 不引 neo4j-driver / hugegraph-client，避免与宿主驱动版本冲突 |
| 文档解析 | SPI 隔离（`DocumentTextExtractor` / `XlsxWriter`）；POI 5.3.0 / PDFBox 3.0.3 以 `<optional>true</optional>` 停在 `server`，配 `@ConditionalOnClass` 退避 | 体积大、CVE 多、升级节奏与宿主不一致，`core` 一律不感知；导出侧自带零依赖的 JDK 实现（见下） |
| SSH 隧道 | Apache MINA SSHD，做成 SPI + 条件装配（批次 2C-2） | 替代 Node 的 `ssh2`；不用 JSch（授权与 API 稳定性）。SPI 化让宿主可以用平台自己的网络出口方案整体替换，隧道未配置时相关端点按 Node 语义返回对应错误 |
| 测试 | JUnit 5 + AssertJ | 与 Node 侧 `node:test` 断言逐条对齐 |

**为什么导出侧自带 JDK 实现而不是等 POI**：`source-model/export` 的产物是「单工作表、
纯值、无样式」的 AOA，用得上 OOXML 的部分只有五个部件。`SimpleXlsxWriter` 用
`java.util.zip` + 手写 XML 就能覆盖（约 190 行、零传递依赖），于是这个端点在宿主什么都没装
的情况下也是可用的 200；宿主若已有 POI，注册自己的 `XlsxWriter` Bean 即可覆盖
（`@ConditionalOnMissingBean`）。

**解码侧的取舍在批次 2D-2 落定**（2D-1 时因为拿不到构件，SPI 后面一度是空的）：
读 docx/pdf/xlsx 要与 Node 的 `mammoth` / `pdf-parse` / `sheet_to_csv` **逐格对齐**，
难的不是解析容器，而是数字与日期的格式化。原以为可以直接用 POI 现成的 `DataFormatter`，
实测把它否掉了——1558 组语料上与 SheetJS 有 **40.37% 不一致、完全干净的格式数为 0**
（`0.145→"0.14"` 而 POI 给 `0.15`、日期格式遇上负值 POI 照样出数而 SheetJS 出空串、
`[h]:mm:ss` 的跨日进位、`General` 的指数用大写 `E`）。这类分歧正是「结构对但内容 subtly 错」，
比 501 难查得多。所以最终方案是**把 SheetJS 的 SSF 引擎整体移植**成 `core/text/SheetJsFormat`
（配套把 JS 的数字口径补全成 `core/text/JsNumbers`），POI 只当容器解析器用；
移植后 9295 行 V8 实跑语料 **0 diff**（重算方式见 `03-parity-testing.md` §3.9）。
docx 侧同理：不用 `XWPFDocument`，而是直接 DOM 遍历 `word/document.xml` 复刻
mammoth 的 raw-text 规则。SPI 边界保留，宿主注册**同名 Bean**
（`xlsxTextExtractor` / `docxTextExtractor` / `pdfTextExtractor`）即可整体替换；
两个库都缺席时对应扩展名仍明确返回 501，绝不返回假成功。

**为什么不全量 POJO 化**：Node 侧到处是 `Object.assign({}, node.properties, {...})` 与
「模板里有什么字段就校验什么」。POJO 化会带来三类破坏：未知字段被丢弃、键序不可控、
需要 `@JsonAnySetter` 兜底。因此定下规则：

> 结构固定的小对象（`AssetDefinition`、`QualityContext`、`IgnoreResult`）用 `record`；
> 凡是会被写盘或原样返回给前端的 JSON，一律 `ObjectNode` 透传。

`GraphNode` / `GraphEdge` / `GraphDocument` 是包在 `ObjectNode` 外的**只读视图**：
提供类型安全取值，序列化仍走原始节点。

### 2.3 模块划分

```
graph-builder-java/
  pom.xml                       parent: graph-builder-parent:1.0.0
  graph-builder-core/           领域 + 纯计算，零 Spring 依赖
    com.graphbuilder.core
      json/                     Jackson 门面、JS 语义取值助手、ISO 时间戳
      text/                     localeCompare 的等价实现（排序口径）+ 严格 CSV 解析 + JS 数字口径 + SheetJS SSF
      error/                    错误码表 + 业务异常
      model/                    图文档视图 + 内容摘要
      template/                 X6 模板校验器 + 模板驱动校验器
      quality/                  规则注册表 / 扫描引擎 / 评分 / 豁免 / LLM 语义质检 / 扫描缓存 / 增强提议
      review/                   审核会话存储 + 审核应用（补丁 / 重投影 / 复检）
      source/                   源模型规范化与摘要 + 行化与图谱反推 + 源表导出规划 + 文档解析
      triage/                   文档分诊（画像 / 表头匹配 / 裁决矩阵 / 相关性归一）
      projection/               语义投影 + ID 树映射
      query/                    已发布版本的内容检索与版本对比
      deploy/                   部署差异（增量 vs 全量的决策依据）
      backend/                  图后端 SPI + 顶点/边 ID 规则
      llm/                      LLM SPI
  graph-builder-server/         Spring Boot 服务层
    com.graphbuilder.server
      config/                   配置项 + 装配 + 启动自检 + 二进制解码的条件装配（POI / PDFBox）
      store/                    文件存储（注册表 / manifest / 草稿 / 版本 / 锁）
      service/                  资产生命周期 + 质量流水线 + 增强任务表 + 文档解析与源表导出
      spi/                      文档解码 SPI（DocumentTextExtractor）+ xlsx 写出 SPI
      adapter/                  LLM SPI 的 OpenAI 兼容实现 + 零依赖 xlsx 写出实现
                                + POI 的 xlsx / docx 解码器 + PDFBox 的 pdf 解码器
      web/                      控制器 + 响应壳 + 异常翻译 + 请求体限制 + 501 出口 + URI 组件编码
```

拆两个模块的目的：宿主若只想复用「模板校验 + 质量评分」（例如在自己的发布流程里插一道
门禁），依赖 `graph-builder-core` 即可，不必吞下 Spring Boot 与文件存储。

### 2.4 JS → Java 通用映射规则

| JS 写法 | Java 对应 | 备注 |
| --- | --- | --- |
| `obj.a`（可能 undefined） | `JsonValues.asText(node.get("a"))` | 统一空值归一，避免 NPE |
| `String(x ?? '').trim()` | `JsonValues.trimmed(...)` / `trimmedField(...)` | 同口径 |
| `Array.isArray(v)` | `JsonValues.isArray(v)` | 含 null 判断 |
| `Object.assign({}, base, extra)` | `ObjectNode.setAll` / 显式 `put` | 必须保持键序 |
| `JSON.stringify(v, null, 2)` | `Json.writePretty(v)` | 两空格 `DefaultIndenter` |
| 键排序后 stringify 做摘要 | `Json.canonicalize(v)` | 递归排序对象键，数组顺序保留 |
| `crypto.createHash('sha256')` | `Json.sha256Hex` | 摘要必须逐字节一致 |
| `new Date().toISOString()` | `Timestamps.now()` | ⚠ 不能用 `Instant.toString()`，见下 |
| `Math.round(x*1000)/1000` | `QualityScore.round3` + `Json.putNumber` | ⚠ 整值 double 要写成 `1` 而非 `1.0` |
| `x.sort((a,b) => a.localeCompare(b))` | `JsCollations.byRoot()` / `byChinese()` | ⚠ 码位序在大小写混排 id 与中文上都会分叉，见 `03-parity-testing.md` §4.3 |
| `Number.isFinite(v)` | `JsonValues.isFiniteNumber(v)` | 排除 NaN / Infinity |
| 抛 `{code, statusCode}` | `throw new GraphBuilderException(code, msg, status)` | `GlobalExceptionHandler` 翻译 |
| 模块级 `const MAP = new Map()` | `static final LinkedHashMap` | 注册表顺序影响规则清单输出 |

五个「一眼看不出但会炸」的差异，已在代码里处理：

- **数字序列化**：JS `JSON.stringify(1.0)` → `1`，Jackson `DoubleNode(1.0)` → `1.0`。
  凡 Node 侧直接输出数字处，Java 统一走 `Json.putNumber`（整值降级为 long）。
- **时间戳格式**：JS `toISOString()` 恒为 3 位毫秒；`Instant.toString()` 在整秒时省略小数、
  纳秒非 0 时输出 6/9 位。所有写盘时间字段统一走 `Timestamps`。
- **undefined vs null**：JS `{a: undefined}` 序列化后**没有 a 键**，Java `ObjectNode.set(k, null)`
  会写出 `null`。凡是 Node 侧可能 undefined 的字段，Java 侧必须先判存在再写。
- **`Date.parse` 宽松度**：JS 能解析 `2026/12/01`，`Instant.parse` 不能。`Timestamps.parse`
  补了 `OffsetDateTime` / `LocalDateTime` / `LocalDate` 三级回退，解析失败返回 null（对应 NaN）。
- **排序口径**：`localeCompare` 走 ICU/CLDR 语言排序，`String#compareTo` 是 UTF-16 码位序。
  真实节点 id 形如 `ROOT:6934105ad5` 与 `n-leaf`（大写类型前缀 + 小写业务 id 混排），
  两种口径**顺序不同**——本机 380 个真实 id 实测有 6 处错位。`semanticDigest` 先排序再 sha256，
  顺序一错摘要就错。统一走 `core/text/JsCollations`。

## 3. 分阶段范围

阶段划分原则：**先移植「有测试基准 + 无外部依赖」的纯计算内核，再移植 IO 与外部集成**。
每阶段独立验收，验收方式是「与 Node 版双跑对拍」，不是「看起来能跑」。

### Phase 1 — 资产生命周期 + 质量内核（本次交付）

- 资产注册表、模板库、私有模板迁移、manifest 版本链校准（启动自检）
- 草稿读写、历史归档与恢复、骤减防线（shrink guard）
- 两关校验：`TemplateDrivenGraphValidator`（骨架）+ `X6GraphTemplateValidator`（字段/枚举/条件必填）
- 发布门禁 `release-gate`、发布 `publish`、发布申请与审批（提交 / 列表 / 批准 / 驳回）
- 质量流水线全量：规则注册表、扫描引擎、五维评分、豁免存储（规则级 + finding 级，带过期与审计）
- 源模型规范化与摘要、部署差异计算、顶点/边 ID 规则
- HTTP 层：响应壳、异常翻译、健康检查、按路径的请求体限制、501 未移植出口

不含：LLM 语义质检、抽取/建图、审核工作台、图后端部署、Excel 导出、向量库。
验收：`03-parity-testing.md` 的 P1 用例集全绿。

### Phase 1.5 — 资产维护类端点（小、快、独立，已交付）

八个端点全部落地，501 出口从 29 条降到 21 条：

- 写侧：`PATCH /assets/{id}`、`DELETE /assets/{id}`、`PUT /assets/{id}/active`、
  `DELETE /assets/{id}/draft`、`DELETE /assets/{id}/versions/{v}`
- 读侧：`GET /assets/{id}/content`、`GET /assets/{id}/entities/{nodeId}`、`GET /assets/{id}/diff`

单个端点逻辑都很短（20–60 行 JS），但都会写注册表/manifest，必须与 Phase 1 的写路径
**同批切换**（见 §5.1），所以单独排一批，不混进 Phase 1。

落地时用同一套 Node golden 顺带校准了 Phase 1 的四处缺口（前两条是漏实现，后两条是移植时自造的行为）：

- `AssetStore.clearQualityArtifacts` —— 丢弃草稿要连带清掉 `quality/{scans,proposals,reviews}/*.json`
  （`ignores.json` 与非 JSON 文件保留），Phase 1 的草稿路径里没有这一步；
- `AssetRegistryStore.resolveStrict` —— `/assets/{id}/**` 全线改成严格解析（不 trim、不回落默认资产）。
  原先 6 个既有方法走宽松的 `resolve`，`POST /assets/%20asset-a/versions/org-graph-v1/to-draft`
  在 Node 是 404，Java 会命中 `asset-a` 并**覆盖它的草稿**；
- `rollbackVersionToDraft` —— 回滚为草稿的响应形状、随版本源表的还原、`rollback_to_draft` 审计的
  `from` 字段整套按 Node 实跑 golden 重写（原实现是自造形状，还多写了一条 `rollbacks`）；
- `AssetStore.writeDraftSourceModel` / `writeStagedSourceModel` —— 补上 Node 写助手里的
  `normalize` + `assetId` 注入，否则 `drafts/source-model.json` 缺键、摘要对不上。

读侧的两个纯计算内核放在 core（零 Spring 依赖）：`query/ContentQuery`（分页 / 关键字 / 类型分布 /
单实体详情）与 `query/VersionDiff`（版本间节点与边的增删改）；server 侧只做 IO 与响应壳组装。

### Phase 2 — IO 与外部集成

范围（原始清单）：

- 图后端：Neo4j / HugeGraph（HTTP 客户端 + schema 初始化 + rows/closure 构建）
- 向量库：Milvus 存储、embedding 服务、场景文本导出
- 文档解析：POI（xlsx/docx）、PDFBox；源模型 Excel 导出
- LLM 语义质检（`quality-semantic`）、扫描结果缓存与落盘
- 增强提议（`enhance-proposals`）、审核工作台（`review-store` / `review-apply`）
- 边属性白名单（`edge-properties`）
- SSH 隧道（Apache MINA SSHD / JSch 替代 `ssh2`）
- 部署编排（`graph-deployer`）与部署进度轮询

这批太大且外部依赖差异极大，按「依赖顺序 + 是否需要新构件」拆成四小批推进：

#### 批次 2A — 语义质检 / 扫描缓存 / 结果落盘 / review-state（已交付）

- `core/quality/QualitySemantic.java`（← `tools/quality-semantic.js`，436 行）：四条 LLM 规则的
  判定项采集、`digestOf`、prompt 拼装、宽松 JSON 解析、`index` 强制转换、`qf-` 指纹、
  按规则并发、`quality/llm-cache/` 读写与裁剪
- `core/quality/QualityScanCache.java`（← `tools/quality-cache.js`）：进程内 LRU + TTL
- `AssetStore.saveScanReport`：`quality/scans/latest.json` 原子落盘 + 目录只留最新一份
- `QualityPipelineService.scanCached`：门禁与 `/quality/scan` 共用同一层缓存
- `POST /review-state`：审核工作台的两关校验 + 待审汇总

只新增 1 个端点，但把 `/quality/scan` 从「`semantic` 恒 null、`cacheHit` 恒 false」的半成品
补成全量对齐，501 出口 21 → 20。**必须排在 2B-1 之前**：`runEnhanceProposals`
（`routes/org-graph.js:2094`）硬依赖 `qualitySemantic.run` 产出的增强触发项。

#### 批次 2B — 增强提议与审核工作台（6 个端点，拆成 2B-1 / 2B-2）

原计划把 `enhance-proposals`（989 行）+ `review-store`（349）+ `review-apply`（538）+
`edge-properties`（90）当一批做完，理由是「全部只依赖 2A 的产物与既有文件存储」。
**这个判断对前 5 个端点成立，对第 6 个不成立**——`review-apply` 会把两个 Phase 3 模块拖进来：

```
POST /reviews/apply
  └─ reviewApply.applyReview            tools/review-apply.js:435
       └─ graphProjector.project()      tools/graph-projector.js:174
            ├─ buildDocumentFromIdTree  tools/id-tree-mapper.js:298-724（427 行，Phase 3）
            └─ sourceModel.toRows       tools/source-model.js:706（Java 未移植）
```

任何被采纳的行级补丁都会触发一次重投影，绕不过去。因此按依赖边界拆成两小批：

##### 批次 2B-1 — 增强提议 + 审核会话（已交付，5 个端点）

- `core/template/EdgeProperties.java`（← `tools/edge-properties.js`，90 行）：边属性白名单与
  `sanitizeEdgeProperties`，枚举比较走严格相等（`1` ≠ `"1"`，复刻 JS 的 `indexOf`）
- `core/quality/EnhanceProposals.java`（← `tools/enhance-proposals.js`，989 行）：七类任务
  （E01–E07）注册表与双向校验、按 `code` + `values.mode` 分派、`propose()` 编排、
  E01/E06 的 LLM 批次生成（每批 10 个目标、失败降级为 `deferred`）、`pp-` 指纹
- `core/review/ReviewStore.java`（← `tools/review-store.js`，349 行）：会话 schema、
  `computeStats`、`createReview` + `keep` 淘汰、`list/latest/prune`、`decideReview` 的
  四类 `ignored` 原因与判定顺序、`recordApplyResults`（**为 2B-2 预留**，本轮已被单测覆盖）
- `server/service/EnhanceTaskRegistry.java`（← `routes/org-graph.js:2045-2091`）：N07 异步任务表，
  TTL 30 分钟、进度回调兼作心跳
- `QualityPipelineService`：`runEnhanceProposals` / `enhanceEndpoint` / `enhanceTask` /
  `listReviews` / `reviewSession` / `reviewDecide` + `enhanceLlm()` / `newEnhanceTaskRegistry()`
  两个测试注入点
- `AssetStore.saveProposalReport` / `reviewsDir`；`OrgGraphService.deleteAsset` 追加
  `clearEnhanceTasks(assetId)`（资产删除后轮询不该还能取到结果）

端点：`POST /enhance/proposals`（含 `async` + 任务轮询契约）、`GET /enhance/proposals/task`、
`GET /reviews`、`GET /review-session`、`POST /reviews/decide`。501 出口 20 → **15**。

##### 批次 2B-2 — 采纳与应用（已交付，1 个端点）

`POST /reviews/apply`。为了它把两个原属 Phase 3 的模块提前拉进来，501 出口 15 → **14**：

- `core/source/SourceModel.java` 补 `toRows`（规范值 → 表头文本行，投影器的输入）与
  `fromGraphDocument`（GraphDocument → 源模型，辅助建图同步 / 历史回填）
- `core/projection/IdTreeMapper.java`（← `tools/id-tree-mapper.js:298-724`，新增）：
  `buildDocumentFromIdTree` + `detectIdTreeColumns` / `detectPathTreeColumns` / `inferSceneType`
  + `hash`（sha1 前 10 位）。同文件的 `parseTabularSections` 与 `buildDocumentFromPathTree`
  留给批次 2D（见 `01-module-mapping.md`）
- `core/projection/GraphProjector.java` 补 `project()`：derived 三件套（sceneType /
  relationMeta / capabilityMeta）、布局与 `review_status` 继承、metadata 合并、
  `stampProvenance`
- `core/review/ReviewApply.java`（← `tools/review-apply.js`，538 行，新增）：源表补丁
  （add / remove / replace / manual + 标量）、语义边补丁（E03 / E04）、重投影、复检归因
  （`verified` / `remaining`）、`metadata.review_log` 审计（保留 200 条）
- `QualityPipelineService.applyEndpoint` + `resolveContext` 的 `derived` 分支
  （`modelSource=derived` ⇒ `modelDerived=true` ⇒ 复检 `skipDigestCheck=true`），
  顺带消掉 Phase 1 遗留的「`modelDerived` 恒 false」缺口
- `ReviewStore` 的入参守卫改抛 `IllegalStateException`：Node 侧是裸 `throw new Error`，
  HTTP 面为 `500 + ORG_GRAPH_ERROR`，带 code 的领域异常会跑出不同的错误码（见
  `03-parity-testing.md` §7 #60）

⚠ 这个端点**会写草稿与草稿源表**（`saveDraft(force:true)` + 归档旧草稿），因此它属于
写路径，灰度分组从 B2 组的「无需停机」改判为「单副本 / 停机窗口」，详见 §5.1。

#### 批次 2C — 图后端与部署（4 个端点，拆成 2C-1 / 2C-2）

`deploy-targets` / `deploy-preview` / `deploy-graph` / `deploy-progress`，依赖
`graph-backend/*`（4132 行，Neo4j + HugeGraph 双后端）与 SSH 隧道。原先排在 2B 之后是因为
要等宿主平台定图数据库选型与网络出口策略；**选型已定**（见下），于是按「是否需要外部构件 /
是否碰真实图库」重切成两批。

四条选型决策（用户已确认，不可回退）：

1. **双后端全移植**：Neo4j 与 HugeGraph 两条通道都做，功能与 Node 对等，不做二选一。
2. **`java.net.http.HttpClient` 直连 REST**（§2.2 既定方案）：不引入 `neo4j-driver` /
   `hugegraph-client`，避免与宿主平台的驱动版本冲突。对拍口径因此定在
   **「有序 `(cypher, params)` 序列 + summary / closure 结果」**，不比传输层字节。
3. **SSH 隧道用 Apache MINA SSHD**（不用 JSch），照 `DocumentTextExtractor` 的模式做成
   **SPI + 条件装配**；隧道未配置时相关端点按 Node 语义返回对应错误。
4. **`graph-deployer` 完整移植**：4 个端点全落地，不留 Node 分流。

##### 批次 2C-1 — 确定性内核 + 两个只读端点（已交付）

先把「不需要网络、不需要外部构件、结果完全由输入决定」的那半边做完：

- `core/backend/TreeRows.java`（← `tools/graph-backend/rows.js`，243 行）：`SCENE_META_SECTIONS`
  与 `SCENE_META_SCENE_TYPES` 两张表、`buildTreeRows`（Cypher 语句 + 参数 + `cypherIdByDocId`）、
  `buildVectorRows` / `buildVectorRowsWithAnchors`、`buildSceneRows`、`normalizeSceneMetaValue`
- `core/backend/DeployClosure.java`（← `closure.js`，275 行）：`TREE_TYPES` /
  `DEPLOYED_EDGE_TYPES` / `zeroByType` / `buildExpectedClosure` / `evaluateClosure`
- `core/backend/GraphServerBaseline.java`（← `tools/graph-server-baseline.js`，262 行）：
  把库里**实际**的数据还原成「文档 + 素材」当增量基线
- `core/source/SceneMaterials.java`（← `scene-text-exporter.js` 的 `collectSceneMaterials`）
- `server/service/DeployTargets.java`（← `tools/graph-deployer.js` 的目标层四件套）+
  `DeployProgressRegistry.java`（← 路由里的模块级 `deployProgress` Map）+ `DeployService.java`
- 端点：`GET /deploy-targets`、`GET /deploy-progress`（**完整交付**）
- 配置面：`GraphBuilderProperties.Deploy` 补齐三套 `SshTunnel` 子树、`api-style`、`metric`、
  `token`、`prune-batch`、`scene-vector-graph-id`，`application.yml` 同步
- 未移植端点的无条件 501 出口：11 → **9**（部署只剩 `deploy-preview` / `deploy-graph`）

> **为什么这么切**：部署的进度状态机（`DEPLOY_STEP_PLAN` / `initDeploySteps` /
> `applyTargetStep` / `runDeployJob`）**唯一的生产调用方是 `runDeployJob`**，而它只在
> `POST /deploy-graph` 里被触发。提前移植等于提交一批没有调用方、也没有对拍基准的死代码；
> 所以本轮只把它的**读端**（`DeployProgressRegistry`）落地并用非 golden 的行为测试钉住语义，
> 写路径连同状态机一起放到 2C-2。

##### 批次 2C-2 — 两个后端实现 + 部署编排（拆成 2C-2a / 2C-2b-1 / 2C-2b-2a / 2C-2b-2b / 2C-2c）

按「是否碰真实图库 / 是否需要外部构件」再切：**2C-2a** 是纯内部层（向量库 +
语义向量化，不新增端点但被写路径硬依赖）、**2C-2b** 是两个图后端主体（再切成
**2C-2b-1** 的 HugeGraph 协议层、**2C-2b-2a** 的 HugeGraph 后端主体 + Neo4j 常量层 +
注册表、与 **2C-2b-2b** 的 Neo4j 写入主体）、**2C-2c** 是隧道 + 部署编排 + 两个写端点。

###### 批次 2C-2a — 向量库客户端 + 语义向量化（已交付）

`graph-deployer.js` 硬依赖 `vector-store/contract.resolveVectorStore`，两个后端的
部署前自检又硬依赖 `embedding-service`，因此这一层必须先于写路径落地：

- `core/http/{HttpTransport,HttpTransportException,RemoteServiceException}.java`（**新增层**）：
  出站 HTTP 传输 SPI。三条外呼链路（Milvus / HugeGraph 用 `fetch`、embedding 用
  `http.request`）在 Java 侧统一收到这一个接口上，实现方是 `server` 模块的 JDK
  `HttpClient` 适配器。`RemoteServiceException` 合并了 Node 的 `MilvusError` 与
  `HugeGraphError`（两者 `name/code/status/path/body` 完全同型）
- `core/vector/MilvusClient.java`（← `milvus-client.js`，416 行）：错误码矩阵
  `MV_TIMEOUT / MV_NETWORK_ERROR / MV_RETRYABLE / MV_HTTP_<s> / MILVUS_DB_NOT_FOUND /
  MV_CODE_<c>`、退避 `300·2^attempt`、`listPks` 的 **offset + pk 双游标翻页**
  （Milvus 硬约束 `offset+limit ≤ 16384`；Node 早期写死 16000 导致 33143 条只读到
  16000、prune 清不干净）、`deleteByPks` 分块 filter
- `core/vector/MilvusStore.java`（← `milvus-store.js`，339 行）：`ensure` 的四类
  schema 校验、`upsert` 遇 408/timeout/deadline 的**批大小减半重试**（减半到 1 仍失败才透出）、
  `count / listPks / sample / pruneStale / search`（`ef` 抬到 `max(base.ef, limit+32)`）
- `core/vector/Neo4jNativeVectorStore.java`（← `neo4j-store.js`）：`external=false` 的哨兵实现，
  向量由图后端原生管理，`upsert/count/pruneStale` 一律抛 `NATIVE_VECTOR_MANAGED_BY_BACKEND`
- `core/vector/VectorStores.java`（← `vector-store/contract.js`，79 行）：注册表与解析器
- `core/backend/VectorStore.java`：**从 Phase 1 骨架重塑成 Node 契约**（原签名与
  `contract.js` 完全不符，且经 grep 确认无任何实现方与调用方）
- `core/embedding/{EmbeddingRoute,EmbeddingRoutes,EmbeddingClient,HttpEmbeddingClient,
  EmbeddingProgress,EmbeddingService}.java`（← `embedding-service.js`，327 行 +
  `config/api-keys.js` 的四条 embedding 路由）：磁盘 + 内存两级缓存、LRU 淘汰、
  两两并发分批、单次重试、四种 cache 模式、`verifyEmbeddingConsistency` 一致性自检
- `core/json/Json.java`：补 `quote(String)`（= `JSON.stringify(String)`，Gremlin / filter
  拼串全靠它）与 `putNumber(ArrayNode, double)`（数组版，整值写 long）
- golden：`parity/dump-vectorstore.js`（1407 行，九段 A–I，**328 个用例**）→
  `vectorstore-golden.json`（379KB），Java 侧五个测试类逐用例整体对拍
- **不新增端点**：两个写端点仍是 501，无条件 501 出口维持 **9**

> **为什么单独切一批**：这一层全部是「给定输入 → 给定 HTTP 请求序列 + 给定返回值」的
> 确定性逻辑，注入 fake transport 就能完全离线对拍，不碰真实图库也不需要任何新构件。
> 先做完它，2C-2b-2 的两个后端就只剩「Cypher / Gremlin 语句 + 事务编排」，
> 2C-2c 的隧道也不会再阻塞向量链路。

###### 批次 2C-2b-1 — HugeGraph 协议层 + 契约面重塑（已交付）

两个后端的 `deployDocument` 都要先有「能发请求、能建 schema」的底座，因此先切出这一批：
全部是「给定输入 → 给定 HTTP 请求序列 + 给定返回值」的确定性逻辑，注入 fake transport
就能完全离线对拍，不碰真实图库也不需要任何新构件。

- `core/backend/HugeGraphClient.java`（← `hugegraph-client.js`，601 行）：`request` 的
  重试/退避（`300·2^attempt`）与错误码矩阵 `HG_HTTP_<s> / HG_RETRYABLE / HG_TIMEOUT /
  HG_NETWORK_ERROR / HG_UNKNOWN`、`gremlin` 的两条 `HG_GREMLIN_ERROR` 出口（非 2xx，
  以及 **2xx 但响应体带 `exception`**——HugeGraph 会把脚本错误塞进 200 里）、schema CRUD
  的 `taskId` 提取（`createSchema` **只对 `indexlabels` 提**，其余 kind 的响应 id 不是 task id；
  `deleteSchema` 反过来**除 `propertykeys` 外都提**）、
  `getTask` / `waitTask` / `waitAnyTask`、计数与取值族、批量写入分片（上限 500）、
  `dropVertices`（轮次推进 + `HG_DROP_STALLED` / `HG_DROP_INCOMPLETE` 两条防御性出口）与
  `dropVerticesByIds`（顶点 id 走 `hasId`、业务键走 `biz_id`/`func_id` 双口径）
- `core/backend/HugeGraphSchema.java`（← `hugegraph-schema.js`，414 行）：37 个
  `PROPERTY_KEYS` / 3 个 `VERTEX_LABELS` / 5 个 `EDGE_LABELS` / 9 个 `INDEX_LABELS` 常量、
  `planSchema` 的 create-reuse-append 三桶划分、`validateExisting` /
  `appendable{Vertex,Edge}Label`、`ensureSchema`（dryRun 与实跑）/ `inspectGraph` /
  `resetGraph`（三种 mode + 四条出口）。**「只增不减」演进策略**：已有 label 只缺新增属性时
  走 `action=append`，不重建（重建会连带清数据）
- `core/backend/{GraphBackend,DeployRequest}.java`：**从 Phase 1 骨架重塑成 Node 契约**；
  Phase 1 那个 `DeployResult.java` **已删除**（Node 无对应物，`summary` 是动态对象 →
  直接返回 `ObjectNode`）。新增 `DeployProgress(step, payload)` 与
  `BatchProgress(done, total, batches)` 两个回调接口
- `core/http/RemoteServiceException.java`：新增 `details()` 袋子 + `withDetail(k, v)`，
  用来承接 Node 往 error 对象上挂的任意属性（`batchIndex` / `batchFrom` / `batchSize`、
  `SCHEMA_MISMATCH` 的 `detail`）
- `core/text/UriEncoding.java`：**从 `server/web` 下移到 core**（HugeGraph 的 REST 路径要
  `encodeURIComponent`，而 core 不能依赖 server）
- `server/adapter/JdkHttpTransport.java`（2C-2a 补的传输实现）挂上
  `@Bean @ConditionalOnMissingBean HttpTransport`，装配链闭合
- golden：`parity/dump-graphbackend.js`（1283 行，七段 A–G，**230 个用例**）→
  `graphbackend-golden.json`（326KB），Java 侧三个测试类 **47 个用例**逐条整体对拍
- **不新增端点**：两个写端点仍是 501，无条件 501 出口维持 **9**

> **为什么再切一刀**：HugeGraph 的协议层（客户端 + schema）与两个后端的 `deployDocument`
> 是**两层不同的对拍口径**——前者比「HTTP 请求序列 + 逐字 Gremlin 脚本」，后者比
> 「部署步骤序列 + summary/closure 结果」。混在一批里 golden 会同时有两套载荷形状，
> 出错时很难判断是协议层还是编排层漂了。切开之后 2C-2b-2a/2b 只需专注编排，
> 而且这一批已经把两条主代码缺陷提前暴露掉了（`getTask` 漏 `allowErrorBody`、
> `HugeGraphSchema` 静态初始化顺序，见 `03-parity-testing.md` §7 #101–#102）。

###### 批次 2C-2b-2a — HugeGraph 后端主体 + Neo4j 常量层 + 注册表（已交付，零新增端点）

- `tools/graph-backend/hugegraph-backend.js`（679）→ `core/backend/HugeGraphBackend.java`
  （1289 行）：`clientForTarget`（url 只从 target 取，`graph`/`graphspace`/`user`/`password`/
  `apiStyle` 五项回落 `HUGEGRAPH_*`；`target.client` 因 `JsonNode` 装不下活对象，改走
  `DeployRequest.client` 与 `clientForTarget(target, injected)`）/ `buildHugeGraphRows`
  （树 + 向量三层 + 场景元数据按 `sceneId` 合并进 Scene 顶点，`sceneId` 去重）/
  `collectCounts`（**9** 个计数，不是原计划的 8 个）/ `deployDocument` 全流程
  （写入顺序 `connecting → schema → cleaning → vertices → edges → [vectors → prune] →
  closure → done`，7 条错误出口、增量分支、`storeEmbedding` 时 SceneText 批上限夹到 50、
  `replaceEdgeWithProps` 的「先 drop 再单条 upsert」）+ `capabilities`
  （`{nativeVector:false, multiLabel:false, externalVector:true}`，共享只读常量）
- `tools/graph-backend/contract.js`（79）→ `core/backend/GraphBackends.java`：照
  `VectorStores` 的**实例式**注册表（`backendIdOf` / `validateBackend` / `registerBackend` /
  `unregisterBackend` / `resolveBackend` / `listBackends`，错误码 `INVALID_GRAPH_BACKEND` /
  `UNKNOWN_GRAPH_BACKEND`；自定义后端可**遮蔽**内建 id）
- `tools/graph-backend/neo4j-backend.js`（922）→ `core/backend/Neo4jBackend.java`
  **只落常量层与纯函数**：11 条 Cypher 逐字节 + `RELATION_LABELS` 白名单 +
  `relationCypherForType` / `treeCypherForType`（label 不能参数化，白名单是唯一防线）+
  后端形状；`deployDocument` 抛 `UnsupportedOperationException` 并指向 2C-2b-2b
- golden：`dump-graphbackend.js`（1283 → **1866** 行）追加 H（`hgDeploy` 27）/
  I（`neo4jStatic` 6）两段，G 段 `backendContract` 的 5 条 `defer` **已撤销**；
  共 **230 → 263** 条。H 段靠生成器内新增的**最小内存 HugeGraph 模拟器**跑通了 7 条
  「闭合校验成功」路径（顶点与边真的存下来，计数由实际写入算出），另加一个假外置向量库
  记录 `storeCalls`
- 三条主代码缺陷由对拍当场揪出（`prune` 进度事件多两个键、`capabilities` 非只读、
  `batch` 回落值写成 1 而不是 300），见 `03-parity-testing.md` §7 #114–#116

###### 批次 2C-2b-2b — Neo4j 写入主体（已交付，**Phase 2 收尾**，零新增端点）

> 这一批不新增端点，但决定 `targets` 里的 `remote`（Neo4j）通道能不能真写。交付前配 `remote`
> 会在部署作业里明确失败（进度表 `status:"failed"`、审计 `results` 记失败原因、
> `deployedVersions` 不写它），**不会静默降级**；交付后两条通道能力对等。
> 至此 Phase 2 规划的 14 个端点（2A 1 + 2B 6 + 2C 4 + 2D 3）与全部内部层**齐活**，
> 无条件 501 出口停在 **7**（全是 Phase 3 的 AI 链路）。

- `core/backend/Neo4jDriver.java`（**新增接缝**，167 行）：`driver → session →
  (run | beginTransaction)` 的最小 SPI，含 `Result` / `Record`（未知字段抛错，对齐 Bolt）/
  `Transaction` / `Factory`。**接缝刻意定在这里而不是 HTTP 层**：Node 走真 Bolt driver、
  Java 按 §2.2 走 HTTP tx，传输层（错误码 / 重试 / 事务语义）注定对不上，
  能逐字对拍的是**语句序列**
- `core/backend/Neo4jHttpDriver.java`（436 行）：默认实现，走 Neo4j 的 HTTP transactional API
  ——自动提交 `POST /db/{db}/tx/commit`，显式事务 `POST /db/{db}/tx` 拿 `commit` URI →
  `POST …/tx/{id}` 跑语句 → `POST …/tx/{id}/commit` 或 `DELETE …/tx/{id}` 回滚；
  Basic 认证；响应壳的 `errors` 非空即映射成带服务端 `code` / `status` / `path` 的
  `RemoteServiceException`；单请求超时 600s。**Bolt 地址重写**：`bolt://` / `neo4j://`
  （含 `+s` / `+ssc` → `https`）改写成 `http(s)://`，端口 `7687` → `7474`
  （没写端口也补 `7474`，IPv6 字面量只换最后一个冒号后的端口），重写时打一条 WARNING
  ——**SSH 隧道默认转发的是 Bolt 端口**，走本实现必须把 `NEO4J_SSH_FORWARD_PORT` 配成 7474
- `core/backend/Neo4jBackend.java`（250 → **1749** 行）：`deployDocument` 全路径
  （事件顺序 `connecting → cleaning → indexing → vectors → vectorIndex → tree → sceneMeta →
  reconcile → closure → done`，`guards` 在 `connecting` 之前；`reconcile` 只在增量下发射，
  校准 SceneText 的 `leaf_ref / scene_ref / title`）+ `readGraphState`（节点 / 边 / 场景 /
  场景文本四类分页读回，形状与 HugeGraph 侧对齐以便共用还原适配器）+ `readPaged`
  （SKIP/LIMIT 2000 一页、单页失败**重建 session** 重试 5 次、退避 `1500 × (attempt+1)`、
  只对连接类错误重试、`skip` 上限 500000 的安全阀）+ `preClean`（分批删净，安全轮次上限
  `ceil(2000000 / batchSize)`，超限文案 `预清理超过安全轮次上限（…）已中止以免误删`）+
  `deleteByCypherIds`（分批 500，**Node 未导出**）+ `ensureIdIndex` / `findVectorIndex` /
  `waitIndexOnline`（120 轮 × 2s，超时即失败）+ `probeEmbeddingConsistency`（模型一致性自检，
  **仅告警不阻断**）+ `SCENE_UPSERT_CYPHER`（Node 内部常量，**不在**导出面里，
  Java 侧保持 private，否则导出面反射推导会多一项）
- 装配：`GraphBuilderServerConfiguration.deployEnv` 补 `NEO4J_DEPLOY_DATABASE`
  （HTTP tx 通道按库名拼 `/db/{db}/tx`，缺了会一律打到默认库上）；
  `ServerBaselineReader` 新增 `Neo4jStateReader` 注入点 + 5 参构造器，
  `withTransport(...)` 接真的 `Neo4jBackend::readGraphState`，`remote` 通道的服务器基线
  回读就此接通（两条通道**共用** `GraphServerBaseline.documentFromHugeGraph`）
- **零新增依赖**：只用已有的 `HttpTransport` SPI 与 JDK 自带的 `System.Logger`；
  宿主若坚持 Bolt，注入自己的 `Neo4jDriver.Factory`（`Neo4jBackend` 六参构造器）
  或 `registerBackend("neo4j", …)` 整体换掉后端
- golden：`dump-graphbackend.js`（1866 → **2549** 行）的 I 段从「静态常量」扩成**动态**——
  用假 driver（替换 `require.cache` 里的 `neo4j-driver`）记录有序的 `(cypher, params)` 序列、
  `progress` 事件流、`summary`、以及 session / tx 生命周期计数；退避与轮询用**记录型 sleeper**
  替代真等（否则「120 轮超时」那条要跑 240s），`Date.now()` 绑到语句条数上使
  `summary.durationMs` 可复现。新增 `neo4jDeploy` **42 例**
  （`graphbackend-golden.json` 263 → **305** 例、628KB → **1.06MB**）。对拍口径**不比传输层**
- 本轮揪出并修掉 **2 个真实缺陷**（都在新写的传输层自检里，不是 golden）：
  HTTP 通道拼 `statements` 数组时漏了 `body.add(item)`——每条请求都会发出**空语句数组**，
  连得上也什么都写不进去；`bolt://` 这种空 authority 被拼成 `http://:7474` 而不是报
  `NEO4J_URL_REQUIRED`。另登记 **1 处与 Node 的刻意偏离**：Node 原文在
  `steps.vectors=false` 且 `prebuilt.tree` 缺席时引用块级 `vectorRows`
  （`neo4j-backend.js:692`，该 `const` 在 621 行就已出块）必然 `ReferenceError`，
  Java 改读 `prebuilt.vectorRows`——这是显然的设计意图（见 `01-module-mapping.md` §6、
  `03-parity-testing.md` §7 #132）

###### 批次 2C-2c — SSH 隧道 + 部署编排 + 两个写端点（已交付，2 个端点）

- **隧道 SPI**：`server/spi/SshTunnelTransport`（三方法刻意贴着 Node 的三次 socket 操作：
  `isPortOpen` / `connect` / `Session.listen`+`close`）+ `SshTunnelSpec`（值对象，含
  `readyTimeout=20000` / `keepaliveInterval=15000`）+ 默认实现
  `server/adapter/MinaSshTunnelTransport`（MINA SSHD 2.13.2）+ `SshTunnelConfiguration`
  （`@ConditionalOnClass(SshClient.class)` +
  `@ConditionalOnMissingBean(name="sshTunnelTransport")`，照 `PoiDocumentExtractorConfiguration`
  的模式，宿主注册同名 Bean 即整体替换）
- **`server/service/SshTunnels`**：三份 `*-ssh-tunnel.js`（132/133/133 行）收成一个
  `Descriptor` + 一份状态机。七步顺序逐字对齐 Node（直连优先 → `readConfig` → 单例复用 →
  端口已被占用则复用 → 建连 → 监听失败视为已有隧道 → 登记单例）；三条隧道**各自独立加锁**
  （Neo4j 建连慢不该挡住 Milvus）。`readConfig()` 的错误文案已逐字对拍（§3.10 / §3.13）
- **`core/deploy/GraphDeployer`**：`resolveDeployDocument`（五种文档来源）+ `deployGraph`
  编排（逐目标：建连 → 树/向量写入 → 闭合校验 → 汇总 `results` / `failed` / `failures`）
- **进度状态机**：`server/service/DeployStepPlan`（`DEPLOY_STEP_PLAN` / `initDeploySteps` /
  `applyTargetStep` / `markFinished`）+ `DeployService.runDeployJob` +
  `server/service/ServerBaselineReader`（`readServerBaseline` 的两条通道）
- **`core/source/SceneMaterials.vectorizeMaterials`**（← `tools/scene-text-exporter.js`，
  依赖 2C-2a 的 `EmbeddingService`）
- **装配**：`GraphBuilderServerConfiguration` 新增 8 个 Bean（`deployTargets` / `sshTunnels` /
  `embeddingService` / `graphBackends` / `vectorStores` / `graphDeployer` / `deployOrchestrator` /
  `serverBaselineReader`）；`server/service/DeployOrchestrator` 是路由层与编排层之间的
  **单方法接缝**，宿主可整体替换
- 端点：`POST /deploy-graph`、`GET /deploy-preview` → 无条件 501 出口 9 → **7**
  （余下 7 个全是 AI 链路，归 Phase 3）
- 对拍：`parity/dump-deployer.js` 六段 A–F / **117 个用例**（core 侧 B+C 段 59 例、
  server 侧 A+D+E+F 段 58 例），详见 `03-parity-testing.md` §3.13
- 本轮从 golden 反查出并修掉的 **4 个真实移植缺陷**：`deployGraph` 多转发 `template`、
  假后端在「只给 summary」时漏发 `connecting`/`done` 事件、`readServerBaseline` 顺序读导致
  失败时只发出 1 次 Gremlin（Node 的 `Promise.all` 是 4 次）、HugeGraph 客户端 `opts.url`
  未配置时应**整个键缺席**而不是空串（见 §7 #119 / #121 / #122 / #125）

> **交付时的缺口（已在批次 2C-2b-2b 补齐）**：Neo4j 写入主体
> （`Neo4jBackend.deployDocument` + `readGraphState`）当时尚未移植，`targets` 含 `remote`
> 的那一路会在部署作业里明确失败（进度表 `status:"failed"`，`deployedVersions` 不写它），
> 对拍语料里因此留了 1 条显式延期用例（`previewRemoteBaselineOk_DEFERRED_2C2b2b`）。
> 2C-2b-2b 已把写入主体与 `readGraphState` 全部落地、那条延期用例已撤销并**真跑通**；
> golden 里的键名沿用旧后缀不改（改名会动 golden 字节与 md5），只作为历史痕迹保留。

#### 批次 2D — 文档解析与源表导出（3 个端点，拆成 2D-1 / 2D-2）

原计划一并引入 Apache POI 与 PDFBox（体积大、CVE 多，按 §2.2 用 SPI 隔离在 server 模块），
并把向量库（Milvus + embedding）与 `id-tree-mapper` 剩下的两个建树器一起补完。
实际推进时按「能不能拿到构件」重切成两批：

##### 批次 2D-1 — 确定性逻辑 + 零依赖导出（已交付，3 个端点全部落地）

- `core/text/CsvParser.java`（← `tools/knowledge-builder-data-import.js` 的 `parseCsv`）：
  逐字符状态机的严格 CSV 解析，引号纪律 / BOM / 裸 CR / 表头唯一性与列数校验，
  错误码统一 `DATA_PARSE_INVALID`（Node 侧就是无前缀的裸码）
- `core/text/JsNumbers.java`：`Number(x.toFixed(n))` 的等价实现。必须用
  `new BigDecimal(double)`（二进制精确值）而不是 `BigDecimal.valueOf`（最短十进制），
  否则 `(0.145).toFixed(2)` 在 V8 是 `0.14`、在 Java 会得到 `0.15`
- `core/projection/IdTreeMapper.parseTabularSections`：多表文本 → 表格区段（含末行截断重试）
- `core/source/SourceExcel.java`（← `tools/source-excel.js`，198 行）：导出规划的全部逻辑
  （扩展列清单 / 锚点插列 / 列序幂等 / 派生列取值），**只交出 AOA 不产生字节**
- `core/source/DocumentParse.java`：`path.extname` 口径的扩展名识别、文本通道清洗、
  工作表整形（`sheetEntry`）、响应体拼装与 19 万字符截断规则
- `core/triage/DocumentTriage.java`（← `routes/org-graph.js` 内联的 5 个函数）：确定性画像、
  表头匹配、裁决矩阵、相关性 prompt 与回包归一
- `server/spi/`：`DocumentTextExtractor`（本批只立边界、不给默认实现，2D-2 已补齐）、`XlsxWriter`、`DocumentTextExtractors`
  （用 `ObjectProvider` 收口，让「零适配器」成为正常状态而不是装配错误）
- `server/adapter/SimpleXlsxWriter.java`：零依赖 xlsx 写出
- `server/service/DocumentParseService.java` + `AssetStore.resolveSourceModelScope`
- 端点：`POST /document-triage`（**完整交付**）、`POST /source-model/export`（**完整交付**，
  响应头与读回 AOA 都对齐 golden）、`POST /parse-document`（文本通道 + 全部错误出口交付，
  base64 二进制通道走 SPI）
- 未移植端点的无条件 501 出口：14 → **11**；`/parse-document` 的二进制通道变成
  **条件性** 501（宿主注册适配器即翻成 200，无需改任何其它代码）——**批次 2D-2 已把它归零**，见下

##### 批次 2D-2 — POI / PDFBox 解码适配器（已交付，`/parse-document` 二进制通道补全）

`parse-document` 的 docx / pdf / xlsx / xls 二进制通道。**条件性 501 归零**，
`/parse-document` 从「文本通道 + 错误出口」变成完整端点：

- `server/adapter/PoiXlsxTextExtractor.java`（499 行）：xlsx / xls。POI **只当容器解析器**，
  取值与渲染一律走 SheetJS 口径——`sheets[].data` 是 `sheet_to_json(header:1)` 的原始值
  （每格预字符串化），`text` 里的 CSV 是 `cell.w` 的渲染值。复刻 `!ref` 的四条采纳检查与
  refguess 包围盒、空白格「不存在」语义、错误格字面量、「公式无缓存值整格丢弃」
- `server/adapter/PoiDocxTextExtractor.java`（313 行）：docx。直接 DOM 遍历
  `word/document.xml` 复刻 `mammoth.extractRawText` 的三行规则与 `w:pict` 的 `toExtra()` 冒泡
- `server/adapter/PdfBoxTextExtractor.java`（73 行）：pdf。`Loader.loadPDF` + `PDFTextStripper`，
  分隔符全部显式钉死（默认取 `System.lineSeparator()`，跨平台会漂）
- `core/text/SheetJsFormat.java`（**2275 行**）：SheetJS SSF 引擎的逐行移植，四张内建表由
  `parity/tables.js` 机械抽取。这是本批真正的工作量所在，理由见 §2.2
- `core/text/JsNumbers.java`（328 行）：从「一个 `toFixedNumber`」扩成完整 JS 数字口径
  （`toString` / `toFixed` / `toPrecision` / `toExponential` / `round` / `floor` / `toInt32`）
- `server/config/PoiDocumentExtractorConfiguration.java` + `PdfBoxDocumentExtractorConfiguration.java`：
  `@ConditionalOnClass` 退避 + `@ConditionalOnMissingBean(name=…)` 覆盖点
- 14 个二进制夹具（`server/src/test/resources/fixtures/sample*.{xlsx,xls,docx,pdf}`，约 560KB）
  由新脚本 `parity/build-binary-fixtures.js` 生成，**Node 与 Java 读同一份字节**
- `parity/dump-docparse.js` 追加 G 段 14 个场景 → `docparse-routes-golden.json` 51 场景 / 510KB
  → **65 场景 / 710KB**
- 三份新语料脚本与产物：`parity/nums.js` → `jsnums-golden.tsv`（3264 行）、
  `parity/tables.js` → `ssf-table-golden.tsv`（82 行）、`parity/ssf.js` → `ssf-golden.tsv`（9295 行）

构件（已进 `server` 模块的 `<optional>true</optional>` 编译依赖，fat jar 自带、宿主不继承）：

```
org.apache.poi:poi-ooxml:5.3.0     （连带 poi / poi-ooxml-lite / xmlbeans / commons-compress / commons-io / log4j-api）
org.apache.pdfbox:pdfbox:3.0.3     （连带 fontbox / pdfbox-io）
commons-codec:1.17.0               （parent pom 显式钉版：spring-boot-dependencies 会压到 1.16.1，而 POI 5.3.0 要 1.17.0）
```

> 2D-1 的开发环境无网络且本地仓库不含这两个构件，任何编译期依赖它们的代码都无法验证，
> 因此把适配器切到 2D-2。SPI 边界就是为此而设：**补适配器不需要改动 2D-1 的任何代码**
> ——本轮实测兑现，2D-1 的生产代码只动了一处 javadoc（`DocumentTextExtractor` 的
> 「没有默认实现」改成「有默认实现 + 同名 Bean 覆盖点」）。
>
> ⚠ 原估「各 100~150 行」低估了一个数量级：容器解析确实只有几百行，但**渲染值**必须与
> SheetJS 逐格相同，而 POI 的 `DataFormatter` 实测不可用（40.37% 不一致），
> 于是 SSF 只能整体移植。这条教训记在 `03-parity-testing.md` §7 #70。
>
> ⚠ pdf 通道与 Node 存在**刻意登记的偏离**：Node 侧 `pdf-parse` 已升到 2.x（导出对象而非函数）
> 而 `routes/org-graph.js:670-671` 仍按 1.x 调用，任何 pdf 都恒 500。Java 侧按设计意图返回 200，
> golden 照实记录 Node 的 500，测试同时断言两者（§7 #69）。**建议回头修 Node 侧**：
> `new (require('pdf-parse').PDFParse)({data: buf})`。

##### 从 2D 移出的一项（另一项在批次 2C 归位）

- `id-tree-mapper.buildDocumentFromPathTree`（路径前缀建树，315 行）：唯一调用方是
  `POST /extract`（`routes/org-graph.js:2969`），属 Phase 3。2D 没有任何端点能驱动它，
  现在移植就是死代码，且无法对拍。已记入 `01-module-mapping.md` 的 `id-tree-mapper` 行。
- ~~向量库（Milvus + embedding + 场景文本导出）改随 Phase 3 的 `/extract` 链路处理~~
  ——**批次 2C 更正：这条判断本身也是错的**。`tools/graph-deployer.js:22-26` 直接 `require` 了
  `scene-text-exporter.vectorizeMaterials`、`embedding-service.flushDiskCache` 与
  `vector-store/contract.resolveVectorStore`，`:284` 在部署过程中真的调用 `vectorizeMaterials`；
  两个后端（`neo4j-backend.js:14`、`hugegraph-backend.js:25`）还各自 `require`
  `embedding-service` 的 `embeddingStatus` / `verifyEmbeddingConsistency`。
  **向量库与 embedding 是 `POST /deploy-graph` 的硬依赖**，不是 `/extract` 的附属，
  因此随批次 2C-2 一起移植。判错的原因是只查了「哪些**端点**调用它」，
  没查「哪些**模块**调用它」——部署编排本身就是那个调用方。

> `parseTabularSections` 的唯一调用方其实也是 `/extract`（`:2914`），但它只有 43 行、
> 与 `parseCsv` 成对且能独立对拍，因此仍随 2D-1 交付。

> `SourceModel.fromGraphDocument` 与 `modelDerived` 恒 false 这两处 Phase 1 遗留缺口已在
> 批次 2B-2 消掉（`/reviews/apply` 的 derived 分支硬依赖它）。发布申请 backfill 仍未接。

#### Phase 2 收尾小结（批次 2C-2b-2b 交付后）

| 维度 | 结果 |
| --- | --- |
| 端点 | 规划的 **14 个**（2A 1 + 2B 6 + 2C 4 + 2D 3）**全部落地**；`/api/org-graph/*` 的 51 个组合里 **44 个已实现**，无条件 501 出口停在 **7** 个（全是 Phase 3 的 AI 链路） |
| 条件性 501 | **归零**：`/parse-document` 的二进制通道在宿主注册 `DocumentTextExtractor` 后即通；SSH 隧道在宿主引入 `sshd-core` 后即通 |
| 部署通道 | Neo4j（`remote`）与 HugeGraph（`hg-remote`）**能力对等**，两条都能真写、真回读基线、真算增量 diff |
| 新增依赖 | Phase 2 全程只有一批新增：`org.apache.sshd:sshd-core`（2.13.2，`<optional>`，停在 `server`）。2C-2b-2b **零新增**（Neo4j 走自研 `HttpTransport` + JDK `HttpClient`） |
| 测试 | `mvn -B test` **BUILD SUCCESS**，**76 个类 / 852 个用例**全绿（core 51 类 611 例 / server 25 类 241 例） |
| 对拍语料 | 12 个 dump 脚本 + 3 份 TSV 语料；`graphbackend-golden.json` 增至 **305 例 / 1.06MB**，显式 `defer` 登记**清零** |
| 剩余缺口 | 只剩 Phase 3（AI 建图链路，7 个端点）与两处「宿主侧才能验收」的项：Neo4j HTTP tx 在真实集群 / 反代下的冒烟、隧道在容器里能否开本地监听端口 |

### Phase 3 — AI 建图链路

`graph-extractor`（1829 行，分块抽取 + 断点续跑）、`graph-audit`（🗑 对应端点 `/audit` 已下线）、
`id-tree-mapper`、`eval-dataset-tools`（🗑 已整体删除）、`generate` / `fill-gaps` /
`resolve-entities`、离线模型适配层
（`offline-model/*`，内网信封协议——🗑 已整体删除）、节点评审。

这批的上游依赖 LLM 输出，**模型那一侧无法做确定性对拍**，验收改为「录制 LLM 响应 +
fixture 回放」。但要把这句话划清楚：**只有模型的自由文本产物不可对拍**，
模型之外的确定性逻辑（信封协议、路由表、分块与游标、审计规则、评测集整形）
照样走 golden 逐字对拍——批次 3A 就是这么做的（287 例，零录制回放；⚠ 这 287 例连同信封实现已在 SPI 改造中删除，路由表那部分改由 `RoutedLlmClientTest` / `LlmRoutesTest` / `JsUrlTest` 三个显式单测钉住）。

体量大，按依赖顺序拆成五个子批，每批独立交付、独立汇报：

| 子批 | 内容 | Node 源 | 端点 | 状态 |
| --- | --- | --- | --- | --- |
| **3A** | 离线模型适配层 + LLM 路由收口（地基） | `tools/offline-model/*`（8 文件 1126 行）、`tools/llm-client.js`（110）、`config/api-keys.js`（241） | **0** | ✅ **已交付** → 🗑 信封那一半已删除（LLM 路由收口保留，清单见 `01-module-mapping.md`） |
| **3B-1** | 缺口填充 + 确定性实体消解 | `tools/graph-quality-tools.js`（290） | `/fill-gaps`、`/resolve-entities` | ✅ **已交付** |
| **3B-2** | 图谱审计 | `tools/graph-audit.js`（1220） | `/audit` | ✅ 已交付 ⇒ **已下线**（改由 `POST /api/org-graph/audit-stream`） |
| **3C-1** | 图谱知识测试集（确定性派生，零模型调用） | `tools/eval-dataset-tools.js`（654）、`routes/org-graph.js:3186` | `/eval-dataset` | ✅ 已交付 ⇒ **已下线（整体撤回）** |
| **3C-2** | 自然语言生成 | `routes/org-graph.js:424`（`buildGeneratePrompt`）、`:596`（`generateOrgDocument`）、`:2876` | `/generate` | ✅ **已交付** |
| **3D-1a** | 抽取地基：分块 / 摘要 / 断点缓存 / 进度表（**零模型**） | `routes/org-graph.js:880-1050`（七个辅助函数）、`:3072`（路由） | `/extract-progress` | ✅ **已交付** |
| **3D-1b** | 源模型与路径树映射 | `tools/source-model.js`（`fromRows` / `fromPathRows` / `validate` / `normalizeColumnMap`）、`tools/id-tree-mapper.js`（`buildDocumentFromPathTree` 315） | **0** | ✅ **已交付** |
| **3D-2a** | `GraphExtractor` **确定性内核**（23 个不碰模型的方法：名称归一 / 条目归一 / 回包解析与截断抢救 / prompt / 归并与冲突 / 改名与乱码修复 / 端点守卫 / 路径字段 / 孤儿补挂 / 去冗余祖先边） | `tools/graph-extractor.js` | **0** | ✅ **已交付** |
| 3D-2b | `GraphExtractor` **LLM 编排**（7 个出网方法：`_callLLM` / `_extractBatch` / `_runExtraction` / `extractFromContent` / `extractFromDocsResumable` / `_repairOrphansAndGaps` / `_discoverCrossChunkRelations`）⇒ **录制 LLM 响应 + fixture 回放** | `tools/graph-extractor.js` | **0** | ✅ **已交付** |
| 3D-3 | `POST /extract` 路由本体（ID 直连 → 路径前缀降级 → LLM 分块抽取） | `routes/org-graph.js:2911-3069` | `/extract` | ✅ **已交付** |
| **3E-1** | 节点评审 | `routes/graph-builder-tools.js:95`（整份 294 行） | `tools/node-review`（**0 个新端点**：不在 `/api/org-graph/*` 前缀里，但**全工程最后一条无条件 501**） | ✅ **已交付** |
| **3E-2** | SSE 审核流 | `routes/org-graph.js:2367`（`handleAuditStream`）+ `:2435`（分发正则） | `POST /api/org-graph/audit-stream`（**1 个新端点**；台账 **#297** 起路径从 `builder-agent` 前缀下摘出，`proxyBuilderAgent` 随对话建图整体移除） | ✅ **已交付** ⇒ **Phase 3 全部收尾** |

> **3A 为什么排第一**：3B–3E 的每一个端点都要经 `callLLMJson` 出网，而内网部署走的是
> `MODEL_MODE=offline` 的 ccbNewClient 信封通道。先不收口这一层，后面四批都得在
> 「模型怎么调」上各自打一遍桩，且桩与桩之间必然漂移。3A 交付 **0 个端点**，
> 但把 501 出口那 7 条路径的公共地基铺完了。⚠ 内网部署现在没有「一行配置零代码」这条路：私有接口
> 由对接团队注册 Bean 覆盖点（`04-integration-guide.md` §4），内置的 ccbNewClient 信封已整体删除（清单见 `01-module-mapping.md`）。

#### 批次 3A — 离线模型适配层 + LLM 路由收口（已交付，零新增端点；⚠ 内网信封那一半 🗑 已删除）

| 维度 | 结果 |
| --- | --- |
| 新增主代码 | `core/llm/offline/` 9 个类（`OfflineModel` 门面 + settings / config / errors / path / envelope / transport / chat / embedding）+ `core/llm/{LlmRoutes,RoutedLlmClient}.java` + `core/embedding/OfflineEmbeddingClient.java` |
| 装配 | `GraphBuilderProperties.Llm` 新增 `offlineConfigPath` / `offlineConfigJson` / `offlineBuiltinConfigPath`（默认 `config/offline-model.json`）/ `offlineDebug` / `providerKeys`；`GraphBuilderServerConfiguration` 新增 `offlineConfigStore` + `offlineModel` 两个 Bean，默认 `LlmClient` 按 `llm.apiKey` 是否非空在 `OpenAiCompatibleLlmClient` 与 `RoutedLlmClient` 之间二选一，`embeddingService` 用 `OfflineEmbeddingClient` 装饰 |
| 端点 | **0**（地基批）。7 个无条件 501 出口位置未变，但它们要的模型通道已经通了 |
| 新增依赖 | **零**。传输继续走既有 `HttpTransport` SPI（生产实现 `JdkHttpTransport`） |
| 测试 | `mvn -B test` **BUILD SUCCESS**，**89 个类 / 986 个用例**全绿（core 61 类 727 例 / server 28 类 259 例），较 Phase 2 基线 **+13 类 / +134 例** |
| 对拍语料 | 新增 `parity/dump-offlinemodel.js`（十段 A–moduleSurface，**287 例**）+ `offlinemodel-golden.json`（md5 `667f28fa013e0fe1f9177d0b91a5e0fb`）+ `fixtures/offline-model.json`（Node `config/offline-model.json` 的副本，测试不再依赖 Node 仓库路径）。dump 脚本 12 → **13** |
| 修掉的真实缺陷 | 主体 1 处 + 收尾 4 处。主体：`OfflineModelSettings.channelDescription` 把 `origin/pathname/model/mode/txCode` 过了 `JsonValues.jsText`，而 Node 的 `describe()` 是**原样透传**——配置写 `"txCode": null` 时 Java 给 `""`、Node 给 `null`，健康检查里两者含义不同（#141）。收尾：内置离线配置在 jar 里无处可寻（#144）、`application.yml` 缺 3A 的 env 绑定（#145）、`llm.offline-debug` 属性文档写了代码没有（#146）、`/healthz` 漏了离线模式的 `models` 键（#147，**已交付端点的响应壳差异**），详见 `03-parity-testing.md` §7 |
| 剩余缺口 | 3B–3E（7 个端点）。3A 自身无遗留（收尾批 3A-2 已把三处装配缺口补齐） |

#### 批次 3A-2 — 3A 装配面收尾（已交付，零新增端点）

主体交付后复查「宿主真按 `docs/04` 接进去会发生什么」，发现四处会让**内网部署静默半瘫**
的缺口。前三处在装配层、第四处在出口层（`/healthz` 的响应壳），都不改 `core` 的对拍面，
所以 core 的 287 例 golden 与 `offlinemodel-golden.json` 的 md5 **一字未动**。

| 维度 | 结果 |
| --- | --- |
| #144 内置配置无处可寻 | Node 的 `BUILTIN_CONFIG_PATH` 随仓库发布（Dockerfile `COPY config ./config`），只配 `MODEL_MODE=offline` 就能跑；Java 侧默认属性 `config/offline-model.json` 是**文件系统相对路径**，而 server 资源目录里只有 `application.yml` ⇒ `problems:["配置文件不存在：…"]` ⇒ `config == null` ⇒ **chat 与 embedding 两条通道全禁用**。修法：Node 那份配置逐字节复制进 `graph-builder-server/src/main/resources/config/`，新增 `server/adapter/ClasspathOfflineConfigStore` 承接第三级来源 |
| 回落只认内置路径 | `store.load(path)` 分不清「第二级」与「第三级」——两者都只是一个路径字符串。所以 classpath 兜底**只在路径逐字等于 `offlineBuiltinConfigPath` 时生效**；宿主显式配的 `OFFLINE_MODEL_CONFIG` 读不到时**原样透传文件系统那条错误**。悄悄换成 jar 里的默认端点会让 ConfigMap 挂载失败完全不可见 |
| #145 yml 缺 env 绑定 | 文档 §7 承诺「环境变量名已对齐 Node 版，可直接复用现有 `.env`」，但 `OFFLINE_MODEL_CONFIG` / `_CONFIG_JSON` / `OFFLINE_MODEL_DEBUG` 与 12 个厂商密钥键**一个都没绑**。Spring 的宽松绑定只认 `GRAPH_BUILDER_LLM_OFFLINE_CONFIG_PATH` 这种形式 ⇒ 宿主沿用 Node 的 `.env` 时这些变量根本不生效，`provider-keys` 漏一个键就是**静默降级** |
| #146 `offline-debug` 属性不存在 | 补成真属性，类型刻意用 `String`：Node 的判据是「非空即真」（`"0"` 也算真），Spring 会把 `"0"` 绑成 `false`——与 `Deploy.SshTunnel.debug` 同一个取舍 |
| #147 `/healthz` 漏了离线自检出口 | Node 的 `server.js:82` 是 `if (offlineModel.isOfflineMode()) health.models = offlineModel.describe()`，Java 的 `HealthController` 只返回 `{ok, service, time}` 三键。3A 主体把 `describe()` 接到了伪路由（`LlmRoutes`）与错误文案（`chat.js` / `embedding.js` 的 `NOT_CONFIGURED`）上，**唯独漏了这个出口** ⇒ 「配置读不到 ⇒ 两条通道全禁用」在健康检查里完全不可见，探针拿到的是一个正常的 200。修法：`HealthController` 注入 `OfflineModel`，离线模式追加 `models` 键（**键序即契约**：恒在最后）。这是本轮唯一的**已交付端点响应壳变更**（`02-api-contract.md` §1） |
| 新增主代码 | `server/adapter/ClasspathOfflineConfigStore.java`（107 行）+ `graph-builder-server/src/main/resources/config/offline-model.json`（2824 字节）+ `HealthController` 改造（构造注入 `OfflineModel`）。server 主类 43 → **44**（行数 10177 → **10340**） |
| 新增依赖 | **零**。只用 JDK 的 `ClassLoader.getResourceAsStream` |
| 测试 | 三个类共 **18 例**。`server/config/ServerConfigurationWiringTest`（3 例）：用 `ApplicationContextRunner` 把 `GraphBuilderServerConfiguration` **整张 Bean 图**拉起来（非 web 上下文、不绑端口，沙箱里能跑）——本仓其余测试一律直接 `new` 被测对象，「Bean 之间的依赖关系」此前没有任何用例经过，而 `HealthController` 改成构造注入 `OfflineModel` 之后这个盲区就是真实风险（单测全绿、宿主一启动就 `UnsatisfiedDependencyException`）。第 2 条只给 `graph-builder.llm.mode=offline` **一个属性**就走到 `/healthz` 的四键响应且两条通道 enabled，是「开箱可用」在真实装配下的证明；第 3 条另挂 `ConfigDataApplicationContextInitializer` 把 `application.yml` 真读进来，验 `${NODE_STYLE_ENV:}` 那层间接（#145 的正面证据）。`server/adapter/ClasspathOfflineConfigStoreTest`（10 例）：sha256 逐字节钉住内置资源、`MODEL_MODE=offline` 单独配置时 `describe()` 与 **Node 实跑输出逐字节相同**、`endpoint.timeoutMs` 必须是文件里的 **300000** 而不是 `DEFAULTS` 的 120000（「第三级真生效」的唯一可观测证据）、宿主路径不回落、损坏/空资源的 Node 同款文案、公网模式仍是零 IO 死路径、Bean 装配面、yml 的 12 个键名逐个断言。`server/web/HealthControllerTest`（5 例）：`/healthz` 的三种形状（公网三键 / 离线四键且通道 enabled / 离线但配置读不到时 `problems` 非空且通道 disabled，最后一条是**反静默**断言）+ `MODEL_MODE` 非法值按 public 处理 + `time` 的 ISO-8601 口径。**已实测反向验证**：把 jar 内那份资源与 `target/classes` 下的副本一起移走后 4 条立刻红 |
| 测试数 | 968 → **986**（core 727 未变 / server 241→**259**），类数 86 → **89** |

#### 批次 3B-1 — 缺口填充 + 确定性实体消解（已交付，2 个端点）

`tools/graph-quality-tools.js`（290 行）的**七个纯函数**全量移植，两个端点从无条件 501
变成真实现。这一批是 Phase 3 里**唯一不依赖模型输出结构**的一批：`/resolve-entities`
零模型调用，`/fill-gaps` 虽然出网但**回包解析与白名单套用全是确定性的**，
所以整批仍走 golden 逐字对拍（**306 例**），不需要「录制 LLM 响应 + fixture 回放」。

| 维度 | 结果 |
| --- | --- |
| 新增主代码 | `core/quality/GraphQualityTools.java`（860 行，七个纯函数 + `PLACEHOLDER_TOKENS` / `DEFAULT_GAP_CAP=40` / `SOURCE_TEXT_LIMIT=30000` / `EVIDENCE_LIMIT=200` / `FILL_SYSTEM_PROMPT` 五个公开常量）+ `server/service/GraphToolsService.java`（190 行）。core 主类 90 → **91**（32468 → **33328** 行）、server 44 → **45**（10340 → **10548** 行） |
| 端点 | **2 个**：`POST /fill-gaps`、`POST /resolve-entities`（`OrgGraphController` 的两个 501 出口换成真实现，各加一个 `?asset=` 查询参数，与既有端点同一套 body 优先合并口径）。无条件 501 出口 7 → **5** |
| 新增依赖 | **零**。七个纯函数只用 Jackson；路由面复用批次 3A 的 `LlmClient` SPI |
| 测试 | `mvn -B test` **BUILD SUCCESS**，**96 个类 / 1067 个用例**全绿（core 66 类 795 例 / server 30 类 272 例），较批次 3A-2 基线 **+7 类 / +81 例** |
| 对拍语料 | 新增 `parity/dump-qualitytools.js`（767 行，八段 A–H，**306 例**）+ 两份 golden：`qualitytools-golden.json`（256KB / 273 例，md5 `11fd0bd1ec53054ce998d53ecd8eded3`）与 `qualitytools-routes-golden.json`（46KB / 33 场景，md5 `a1f8ae42187b2448cb60417a45a9f494`），已实测两跑逐字节相同。dump 脚本 13 → **14**，复算方式见 `03-parity-testing.md` §3.16 |
| 修掉的真实缺陷 | 2 处**语言运行时差异**（在侦察阶段识别、由 golden 事后证实，都已实测反向验证）：JS 的宽空白集与 Java 不同（#148，会让 `/resolve-entities` 少合并、`/fill-gaps` 少填），`JSON.parse` 比 Jackson 默认严格（#149，会让「大括号切片兜底」走错分支、把带解释的回包整套采纳进草稿）。另在生成器侧修掉 **4 处夹具失真**（#150），其中一处让 `keptNameChangesAfterMerge` 想钉的语义**压根没发生** |
| 登记的边界 | 1 条：H 段的**输入取自 golden 本身**（数据驱动对拍的固有属性），扰动输入字段不会让测试变红，只有扰动输出才会（#151）。另有 3 条 `null` 用例按 #104 手法**双向登记**（Node 抛 `TypeError`、Java 不崩） |
| 测试数 | 986 → **1067**（core 727→**795** / server 259→**272**），类数 89 → **96** |

#### 批次 3B-2 — 图谱审计（已交付，1 个端点）

> ⚠ **本批已下线（撤回）**：`POST /audit` 端点、`server/service/GraphAuditService` 与其
> `graphaudit-routes-golden.json` 已删除；审核内核（`GraphAudit` / `AuditPrompt` /
> `AuditPartition` / `PartitionedAudit` / `AssetRules`）保留，现由
> `POST /api/org-graph/audit-stream` 复用。以下交付记录仅作迁移历史保留。

`tools/graph-audit.js`（1220 行）**全量移植**，`/audit` 从无条件 501 变成真实现。
这一批是 Phase 3 里**确定性逻辑体量最大**的一批：18 类 finding 的规则、prompt 的三段拼装、
大图分治编排全是确定性的，只有模型回包的**自由文本内容**不可对拍——所以整批仍走
golden 逐字对拍（**271 例**），不需要「录制 LLM 响应 + fixture 回放」。

| 维度 | 结果 |
| --- | --- |
| 新增主代码 | core 5 个类：`quality/GraphAudit.java`（1219 行，`AUDIT_LIMITS` 13 个常量 + `buildContentIndex` + `deterministicAudit` + `mergeAuditFindings` / `overlapRatio` / `severityRank` + `parseAuditResponse`）、`quality/AuditPrompt.java`（538 行，preamble / nodeLines / 边分布 / focus / `buildAuditPrompt` / `buildPartitionAuditPrompt` / `buildGlobalAuditPrompt`）、`quality/AuditPartition.java`（275 行，`needsPartitionedAudit` / `splitComponent` / `partitionGraph`）、`quality/PartitionedAudit.java`（391 行，`run` + 注入式 `Sleeper` / `executor`）、`quality/AssetRules.java`（185 行，含 Node 侧**没有出口**的 `deriveEntityTypes` / `deriveRelationTypes`）+ server `service/GraphAuditService.java`（141 行）。core 主类 91 → **96**（33328 → **35958** 行）、server 45 → **46**（10548 → **10702** 行） |
| 端点 | **1 个**：`POST /audit`（`OrgGraphController` 的 501 出口换成真实现，控制器构造 6 → **7** 参）。无条件 501 出口 5 → **4** |
| 新增依赖 | **零**。五个新类只用 Jackson + JDK 并发原语；路由面复用批次 3A 的 `LlmClient` SPI |
| 测试 | `mvn -B test` **BUILD SUCCESS**，**105 个类 / 1159 个用例**全绿（core 74 类 881 例 / server 31 类 278 例），较批次 3B-1 基线 **+9 类 / +92 例** |
| 对拍语料 | 新增 `parity/dump-graphaudit.js`（1248 行，十三段 A–M，**271 例**）+ 两份 golden：`graphaudit-golden.json`（232KB / **247** 例，md5 `37adabe2834d14fc837883a6ecee8a38`）与 `graphaudit-routes-golden.json`（443KB / **24** 场景，md5 `4d2f5fc3ec98340e17750047dd0564a3`），已实测两跑逐字节相同。`parity/*.js` 19 → **20**（14341 行），复算方式见 `03-parity-testing.md` §3.17 |
| 发现并照抄的 Node 缺陷 | **1 处**：`partitionGraph` 对「大图 + 悬挂边」崩成 **500**——那句 `// 悬挂端点由 schema 校验器负责` 的守卫其实是**死代码**，连通片 BFS 先一步对未声明端点抛 `TypeError`（#152）。按判据**照抄**并双向登记：core 记 `{throws:{name:"TypeError"}}`、routes 记 500 / `ORG_GRAPH_ERROR`，Java 侧由 NPE + `GlobalExceptionHandler` 的兜底映射到同一出口 |
| 修掉的移植缺陷 | **3 处**，全部由对拍揪出：`buildContentIndex(null)` 被误加空值守卫（Node 是 `(document && document.nodes) \|\| []`，**不抛**，#155）、`auditPreambleLines(null)` 被误加守卫（Node 直接解引用 `template.node_types`，**必须抛**，#156）、`callLlm` 预判 `route()==null` 导致模型调用计数 **6 → 0**（Node 的假 client 是「先记录再抛」，#157） |
| 登记的偏离 | **6 条**：不复刻 `CONTENT_CACHE`（WeakMap）且 `modelSource:'none'` 在 Java 不可达（#158）、`Object.keys` 看得见而 `JSON.stringify` 丢掉的 `undefined` 键（#153）、生成器的 `concat` 夹具事故**刻意保留**（#154，它是唯一激活死代码分支的输入）、`onProgress` 确定而 `onBatch` 需排序（#159）、V8 整数键序 8 处（#160）、`parseAuditResponse` 的非字符串输入按等价字面量对拍（#161） |
| 反向验证 | **6 处已实测**（`NEAR_DUPLICATE_THRESHOLD` 0.75→0.70 / `DESC_PREVIEW`→40 / 首条进度挪到提交任务之后 / `setUnlessAbsent`→无条件 `set` / 篡改 golden 的 `相似度0.89`→`0.88` / `splitComponent` 种子选择 `>`→`>=`），**每处都红**，详见 `03-parity-testing.md` §3.17 末表 |
| 测试数 | 1067 → **1159**（core 795→**881** / server 272→**278**），类数 96 → **105** |

#### 批次 3C-1 — 图谱知识测试集（已交付，1 个端点）

> ⚠ **本批已下线（撤回）**：`POST /eval-dataset` 端点与整条评测数据集链路
> （`core/eval/EvalDatasetTools`、`server/service/EvalDatasetService`、`EVAL_*` 错误码、
> `evaldataset-golden.json` / `evaldataset-routes-golden.json` 与全部相关测试）已删除。
> 以下交付记录仅作迁移历史保留。

`tools/eval-dataset-tools.js`（654 行）**全量移植**，`/eval-dataset` 从无条件 501 变成真实现。
这是 Phase 3 里**唯一零模型调用**的一批：评测集完全由已发布图谱的声明确定性派生
（`scope_in` / `scope_out` / `acts_on_object` / `has_knowledge_answer` / `RUNTIME_BOUNDARY`），
`generatedAt` 取自 manifest 的 `published_at` 而不是当前时钟 ⇒ 同一份发布版本任何时候派生
都是同一份字节、同一个 digest。所以整批走 **golden 逐字对拍（197 例）**，
既不需要「录制 LLM 响应 + fixture 回放」，也没有任何时序/随机注入点（唯一的 mtime 依赖两侧都显式钉死）。

3C 因此拆成两批：3C-1 是这批，3C-2 才是 `/generate`（要出网调模型）。

| 维度 | 结果 |
| --- | --- |
| 新增主代码 | core 1 个类：`core/eval/EvalDatasetTools.java`（1536 行，**新包 `core/eval/`**）——Node 的 12 项导出一一对应（`DATASET_ID` / `DEFAULT_LIMITS` 十个键 / `canonicalJson` / `digest` / `loadGraph` / `buildEvalScaffold` / `deriveEvalDataset` / `validateEvalDataset` / `saveEvalDataset` / `loadEvalDataset` / `runEvalDatasetAction` / `summarize`）+ 4 个 record（`LoadedGraph` / `Derived` / `Saved` / `Loaded`）；`CONNECTIVES` / `uniqueStrings` / `resolveManifestPath` / `buildCases` 四项 Node 也没导出，Java 侧同样只做**包级可见** + server `service/EvalDatasetService.java`（59 行）。core 主类 96 → **97**（35958 → **37494** 行）、server 46 → **47**（10702 → **10776** 行） |
| 端点 | **1 个**：`POST /eval-dataset`（`OrgGraphController` 的 501 出口换成真实现，控制器构造 7 → **8** 参）。无条件 501 出口 4 → **3** |
| 新增依赖 | **零**。只用 Jackson + JDK NIO；**不需要 `LlmClient`**（零模型调用） |
| 唯一的结构性差别 | Node 的 `DATA_ROOT` 是模块级常量无法注入，Java 每个方法显式收 `Path dataRoot`，由 `EvalDatasetService` 注入 `DataPaths.dataDir()` |
| 测试 | `mvn -B test` **BUILD SUCCESS**，**112 个类 / 1203 个用例**全绿（core 80 类 919 例 / server 32 类 284 例），较批次 3B-2 基线 **+7 类 / +44 例** |
| 对拍语料 | 新增 `parity/dump-evaldataset.js`（907 行，十段 A–J，golden 里落成 **12 个 section / 197 例**）+ 两份 golden：`evaldataset-golden.json`（388KB / 9132 行 / **170** 例，md5 `41d387e9d18856ca87bf29eeb0773c53`）与 `evaldataset-routes-golden.json`（40KB / 301 行 / **27** 场景，md5 `288a290777e67f55718c4ba7c20937e5`），已实测换两个不同 `--work-dir` 连跑两遍逐字节相同。**两份都自带同一份 `fixture`**（11 份图谱文档 + 2 个 manifest 常量），因为 core 与 server 不共用 test-jar ⇒ 路由面与 core 面的图谱夹具**逐字节同源**。`parity/*.js` 20 → **21**（15248 行），复算方式见 `03-parity-testing.md` §3.18 |
| 发现并照抄的 Node 缺陷 | **1 处**：`buildCases` 的 MULTI 段在 `byDomain` 为空时算 `domains[i % 0]` = `domains[NaN]` = `undefined`，再读 `pool.length` 抛 `TypeError` ⇒ **空图 / 没有任何 `is_executable_leaf:true` 意图的图，`derive` 与 `save` 一律 500**（`scaffold` 与 `validate` 不受影响；小图只要有 1 个可执行叶子就正常）。按判据**照抄不修**并双向登记（#162）：core 记 `{throws:{name:"TypeError"}}`、routes 记 500 / `ORG_GRAPH_ERROR`（文案折成 `<internal>`） |
| 登记的安全隐患 | **1 处（Node 本来就有，照抄 + 大声登记）**：`outputDir` / `version` / `datasetId` 都能从请求体**直通**到 `save` / `load` 的文件系统路径上 ⇒ 调用方可指定任意目录读写。另：该端点是 `/api/org-graph/*` 里**唯一不读 `?asset=`** 的（golden `routes.queryAssetIgnored` 钉住）。两条都写进 `02-api-contract.md` §2.6 与 `04-integration-guide.md` §8 |
| 登记的偏离 | **6 条**（全部双向登记，值与 JSON 全文两侧一致，只有「键的清单」或 `undefined` 的表达不同）：对象里值为 `undefined` 的键 Node 写字面量而 Java 键不存在、数组里的 `undefined` 元素 Node 折成空串而 Java 是 `[null]`、顶层 `undefined` Node 返回 JS `undefined` 而 Java 返回 `""`、`Object.keys` 看得见 `undefined` 键导致的**四处键数不同**、缺 `template_ref` 时 `derive.undefQuirk.digest` **分叉**（Java 侧逐字复现 Node 的 canonical 并验证 sha256 与 golden 相同）、大整数按 #158② 口径登记（#162） |
| 刻意改进 | **1 处（字节相同）**：`saveEvalDataset` 用**原子写**（临时文件 + `REPLACE_EXISTING`），Node 是裸 `writeFileSync`；`EvalSaveLoadTest` 的 `@Order(7)` 断言不留 `.tmp` 残留 |
| 反向验证 | **10 处已实测每处都红**（`DEFAULT_LIMITS.ambiguous` 30→29 / `putUnlessMissing`→无条件 `set` / `slice` 的 `ToIntegerOrInfinity`→四舍五入 / 路由脚本的 `RESET` 少一个场景 / digest 自指 / `mergedLimits` 忽略 `options.limits` / `OUTPUT_SUBDIR` `evals`→`eval` / `CONNECTIVES` 前两个互换 / `EvalDatasetService` 注入 `orgStorageDir` / `Api.failWithDetails` 把 `details` 塞进 `error`）。另有 **3 处经实测证明是等价变异或当前夹具不可分辨**，已逐条给出判据（`^…$` 与 `\A…\z` 在 `Matcher.matches()` 下等价；两处 `JsCollations` → `compareTo` 在本夹具数据上排序完全相同，collation 契约由 `JsCollationsTest` 单独钉住）。详见 `03-parity-testing.md` §3.18 末表 |
| 测试数 | 1159 → **1203**（core 881→**919** / server 278→**284**），类数 105 → **112** |

#### 批次 3C-2 — 自然语言生成（已交付，1 个端点）

`routes/org-graph.js` 的两个模块级导出 **`buildGeneratePrompt`（`:424`）与
`generateOrgDocument`（`:596`）全量移植**，`POST /api/org-graph/generate`（`:2876`）
从无条件 501 变成真实现。这是 Phase 3 里**第一个必须出网调模型**的端点，
验收方式按本节开头的口径改成「**录制 LLM 响应 + fixture 回放**」——但要把这句话划清楚：
**只有模型的自由文本产物不可对拍**，回复整形、骨架补齐、四步校验顺序、响应外壳
**照样走 golden 逐字对拍**（113 + 56 = **169 例**）。

| 维度 | 结果 |
| --- | --- |
| 新增主代码 | **新包 `core/generate/`**：`GeneratePrompt.java`（541 行，五条分支的 prompt 组装 + schema 段 + 相近节点投影 + few-shot）、`OrgDocumentGenerator.java`（241 行，四句 system prompt + 回复整形 + 七键骨架补齐）+ `server/service/GenerateService.java`（170 行）。core 主类 97 → **99**（37494 → **38312** 行）、server 47 → **48**（10776 → **10956** 行） |
| **字面量的来源** | `GeneratePrompt.java` 与 `OrgDocumentGenerator.java` **整个文件是机器生成的**：`parity/emit-generate-prompt.py`（573 行）与 `parity/emit-org-document-generator.py`（289 行）从 golden 的五个「裸模板」用例（`textV4Create` / `textIgCreate` / `textGeneric` / `textV4Incremental` / `textIgIncremental`）里逐字提取那 170 多行中文文案、四句 system prompt 与几 KB 的 few-shot，再生成整个 Java 源文件（连注释里的用例数都从 golden 的 `caseCounts` 取）。**手改这两个 `.java` 会在下次重跑提取脚本时被覆盖**，要改就改脚本 |
| 端点 | **1 个**：`POST /generate`（`OrgGraphController` 的 501 出口换成真实现，控制器构造 8 → **9** 参）。无条件 501 出口 3 → **2** |
| 新增依赖 | **零**。只用 Jackson；模型走既有 `LlmClient` SPI（未装配 → 503） |
| **验收口径** | golden 的每条 `llmCalls[]` 记 `{prompt, system, opts, reply, throws}`，Java 侧的桩**按次序回放** `reply` / `throws`，并把实际发出的 `(prompt, system, options)` **逐字回比** ⇒ 「哪个场景喂了哪段回复」由 Node 侧录制决定，Java 不可能靠手写夹具把分叉掩盖掉。`generated_at` 走真实时钟，两侧按同一规则擦成 `<iso>` 并各自统计**出现次数**与**合法 ISO 次数**（回复自带 `generated_at:'OLD'` 时 `Object.assign` 会覆盖回来但**键位不变**，只擦值就看不出差别） |
| **响应外壳是专有的** | `{success, document, validation}` 三键，**不套** `{success,data}`；且 `success` 是**校验结论**而不是「请求成功了」——产物不合法时端点仍返回 **200** 且 `success:false`（`generateOk` 就是这样一条）。**网关不能按 `success` 判活**，只能按 HTTP 状态码 |
| **四步校验顺序是契约** | 资产（404 / 400）→ LLM 路由（503 `ORG_GRAPH_LLM_UNAVAILABLE`）→ `description` 非空（400 `ORG_GRAPH_GENERATE_DESC_REQUIRED`）→ 模板加载（500）。golden 用四条互为对照的场景钉住：`generateNoLlmRouteNoDescription`（**503** 不是 400）、`generateNoLlmRouteUnknownAsset`（**404**）、`generateNoLlmRouteTemplateMissing`（**503**）、`generateTemplateMissingNoDescription`（**400**） |
| 测试 | `mvn -B test` **BUILD SUCCESS**，**116 个类 / 1233 个用例**全绿（core 83 类 939 例 / server 33 类 294 例），较批次 3C-1 基线 **+4 类 / +30 例** |
| 对拍语料 | 新增 `parity/dump-generate.js`（824 行，四段 A–D）+ 两份 golden：`generate-golden.json`（213KB / 892 行 / **113** 例，md5 `8086e54ff27727c4a2afeeb7167fff28`）与 `generate-routes-golden.json`（291KB / 689 行 / **56** 场景，md5 `57813cdb2b7d40488d5cdbe850d2ca39`），已实测换两个不同 `--work-dir` 连跑两遍逐字节相同。`parity/*.js` 21 → **22**（16072 行）+ **首批** `parity/*.py`（2 个提取脚本）。复算方式见 `03-parity-testing.md` §3.19 |
| 登记的偏离 | **4 条**：`maxTokens` 的原值透传（#168）、非字符串回复在 Java 类型系统里不可表达（#169）、大整数按 #164 口径的**新站点**（#170）、数组回复的 `wire` / `effective` 分家（#171） |
| 反向验证 | **16 处已实测每处都红**（详见 `03-parity-testing.md` §3.19 末表）。另有 **1 处经实测是等价变异**并给出判据（`jsTrim`→`String.trim()`）。⚠ **其中两处 `putUnlessUndefined` 一开始是绿的**：12 份模板夹具都带 `template_id` + `template_version`，「`JSON.stringify` 丢掉值为 undefined 的键」这条语义**没有输入能激活**。已补 `noVersion` / `noId` 两份缺键模板与 5 个用例（prompt 44→**46** / parse 53→**56**），补完两处都红，且 **routes golden 的 md5 未变** |
| 测试数 | 1203 → **1233**（core 919→**939** / server 284→**294**），类数 112 → **116** |

#### 批次 3D-1a — 抽取地基（分块 / 摘要 / 断点缓存 / 进度表）+ `/extract-progress`（已交付，1 个端点）

`routes/org-graph.js` 的**七个抽取辅助函数**（`chunkContent` `:945`、`buildExtractDigest` `:880`、
`readExtractCheckpoint` `:885`、`upsertExtractCheckpoint` `:893`、`pruneExtractCache` `:915`、
`setExtractProgress` `:929`、`getExtractProgress` `:933`）**全量移植**，
`GET /api/org-graph/extract-progress` 从无条件 501 变成真实现。

3D 是 Phase 3 最大的一批（`tools/graph-extractor.js` **1829 行 / 30 个方法** + `POST /extract` 本体
+ `SourceModel.fromRows` / `fromPathRows` + `buildDocumentFromPathTree` 315 行），
按依赖顺序拆成 **3D-1a（本批：零模型地基）→ 3D-1b（源模型与路径树映射）→
3D-2a（`GraphExtractor` 确定性内核 23 个方法）→ 3D-2b（`GraphExtractor` 的 7 个出网方法）→
3D-3（`POST /extract` 路由本体）**。**3D 的五个子批已全部交付**：
`tools/graph-extractor.js` 的 **30 个方法全部落地**（`GraphExtractor.java` **3746 行** +
`RoutedExtractorLlm.java` **237 行**），`POST /extract` 的路由编排也已在 3D-3 接通 ⇒
**`/api/org-graph/*` 的 51 个端点全部实现，无条件 501 归零**。
本批的四块**都不碰模型**，因此照旧走**确定性 golden 对拍**（147 例）——
Phase 3 规划的「录制 LLM 响应 + fixture 回放」口径只在 **3D-2b / 3D-3** 才用得上
（3D-2a 的 23 个方法一个都不碰模型，照旧走确定性 golden）。

| 维度 | 结果 |
| --- | --- |
| 新增主代码 | **新包 `core/extract/`**：`ExtractChunker.java`（406 行，`chunkContent` 的 **JS 全保真**移植）、`ExtractDigests.java`（59 行）+ `server/service/ExtractCacheStore.java`（287 行，含可钉时钟的接缝 `TestableClock`）、`ExtractProgressRegistry.java`（155 行）、`ExtractService.java`（93 行）。core 主类 99 → **101**、server 48 → **51**；`ErrorCodes` 新增 `ORG_GRAPH_PROGRESS_NOT_FOUND`，`DataPaths` 新增 `extractCacheDir(assetId)`（`<asset>/drafts/extract-cache`） |
| 端点 | **1 个**：`GET /extract-progress`（`OrgGraphController` 的 501 出口换成真实现，控制器构造 9 → **10** 参）。无条件 501 出口 2 → **1**（只剩 `/extract`）。⚠ 原桩读的查询参数名是 `job`，**Node 读的是 `jobId`** ⇒ 本轮按 Node 改正（桩是笔误，前端一直发 `jobId`） |
| 新增依赖 | **零**。分块与摘要只用 Jackson，缓存与进度表只用 JDK NIO |
| **验收口径** | 本批**不录制回放**：四块全是确定性纯函数 / 文件 IO，147 例逐字对拍（81 core + 66 server）。三处不可对拍量分别处理——`upsert` 的 `updatedAt`（擦成 `<iso>` 且**分别记 seen / iso 两个计数**）、`prune` 的 `mtime` 与 `Date.now()`（`utimesSync` 钉 mtime + TTL 两侧那两例把 now 也钉成绝对值）、进度表的 30 分钟 TTL（`progressBase` + 每步 `at` 偏移 + Java 侧 `TestClock`） |
| **生成器改成「全声明式」** | C/D/E 三段原先只记**结果**、不记**入参** ⇒ Java 侧只能手抄夹具（#167 的盲区）。现在每例把 `prepare` + `script`（C 段七个算子 `mkdir` / `write` / `utimes` / `utimesAt` / `read` / `upsert` / `prune`）、全 5 个实参（D 段）、`setup`（E 段）都写进 golden，Java 侧是**解释器** ⇒ 夹具不可能与生成器分叉。**3D-3 的路由面脚本沿用这套算子表** |
| 测试 | `mvn -B test` **BUILD SUCCESS**，**121 个类 / 1260 个用例**全绿（core 85 类 954 例 / server 36 类 306 例），较批次 3C-2 基线 **+5 类 / +27 例** |
| 对拍语料 | 新增 `parity/dump-extract.js`（725 行，五段 A–E）+ 两份 golden：`extract-golden.json`（124KB / 775 行 / **81** 例，md5 `bbce06ee2ad5074edb644317013fb054`）与 `extract-routes-golden.json`（68KB / 1214 行 / **66** 例，md5 `33072f6ecd4dbeb01e09f8cdde6d8e49`），已实测换两个不同 `--work-dir` 连跑两遍逐字节相同。`parity/*.js` 22 → **23**（16797 行）。复算方式见 `03-parity-testing.md` §3.20 |
| 登记的偏离 | **5 条**：`Object.keys` 看得见值为 `undefined` 的键（#172，`keys` 改用**显式剔除表**比）、`assignUnlessUndefined` 必须用 `remove` 而不是 `skip`（#173）、`\.json\z` 与 `\.json$` 在 `find()` 下**不等价**（#174）、非对象 `docs` 桶的 TypeError vs `ClassCastException`（#175，同状态同码、文案不同）、进度表 Map 键的数字归一是**防御性**的（#176，golden 照不到 ⇒ 另写非 golden 自检） |
| 反向验证 | **44 处已实测每处都红**（分块常量 / 边界集 / JS 语义 / 控制流 / 列表正则 / 摘要 / 缓存 / prune / 进度表 / 路由面十组，详见 `03-parity-testing.md` §3.20 末表）。另有 **5 处经证明是等价变异**并逐条给出判据。⚠ **首轮 13 处变异有 4 处跑绿，全部是夹具退化**（`maxBlocks` 默认值 / 句子边界集里的 `；` / 列表正则的**行内**匹配 / 小数 `maxLen` 走进硬切），第二轮又逮到 3 处；补 **15 个 A 段例 + 9 个 C 段例**后全部转红，既有两份 golden 的 md5 **未变** |
| 测试数 | 1233 → **1260**（core 939→**954** / server 294→**306**），类数 116 → **121** |

#### 批次 3D-1b — 源模型构建（表格 / 路径导入）+ 路径前缀建树（已交付，0 个端点）

`tools/source-model.js` 的**四个导入导出**（`normalizeColumnMap` `:181`、`fromRows` `:277`、
`fromPathRows` `:334`、`validate` `:761`）与 `tools/id-tree-mapper.js` 的**路径前缀建树**
（`buildDocumentFromPathTree` `:725-1042`，315 行）**全量移植**。
本批**不新增端点**：这四个函数的唯一调用方是 `POST /extract`（归 3D-3）——
ID 直连通道走 `fromRows` + `validate`，路径前缀降级通道走 `fromPathRows` + `buildDocumentFromPathTree`。
2D 之所以没顺手做，是因为当时**没有任何端点能驱动它们**（移植即死代码、且无法对拍）；
3D-1b 用**纯函数 golden** 解决了「无法对拍」这一半，剩下一半等 3D-3 接通。

| 维度 | 结果 |
| --- | --- |
| 新增主代码 | `core/source/SourceModel.java`（1494 行）新增 `normalizeColumnMap` / `fromRows` / `fromPathRows` / `validate` 四个导出与 public `pathSegments`；`core/projection/IdTreeMapper.java`（1734 行）新增 `buildDocumentFromPathTree`（`:862`）。core 主类数**不变**（101，只增方法不增文件） |
| 端点 | **0 个**。端点总数仍 **50**、无条件 501 出口仍 **1**（`/extract`，归 3D-3） |
| 新增依赖 | **零**。`SourceModel` 与 `IdTreeMapper` 只用 Jackson，纯函数、零 I/O、**宿主无需注册任何 SPI**（与 2D-2 的 `DocumentTextExtractor` 不同） |
| **5 处移植期潜在缺陷主动修掉** | 不是本批引入的，是给这几个函数补 golden 时照出来的：`JsonValues.jsText` 用了 `String.trim()` 而不是 `jsTrim()`（#177）、`derived` 的三默认键必须先铺再被源字段覆盖（`Object.assign` 的落键序，#178）、**`normalize` 的 `pending` 口径**（#179）、`defaultColumns()` 用 `Map.copyOf` 丢了迭代序（#180）、`ID_FORMAT` 不能从 `matches()` 换成 `find()`（#184）。其中 **#179 最有价值**：Node 不给已存在的 pending 补 `schema` / `batchId`、且数组整体透传 ⇒ Java 原先的无条件补键让 `pendingDigest` 分叉，而 `review-apply` 用它判 `sourceChanged` ⇒ **会把已应用的审核项重跑一遍冲突检测**。⚠ 这条**不在任何已交付端点的路径上** |
| **验收口径** | 本批**不录制回放**：全是确定性纯函数，**218 例逐字对拍**。三处不可对拍量分别处理——`importedAt` / `generatedAt` 用固定时钟（`fixedNow`）并在 Java 侧归一成 `<ts>`；4 例**显式传入**时间戳的走 `assertCaseRaw`（**不归一**，逐字比）；模板用 `templateSentinel`（`@template:v4`）指代 `fixtures/template.intent.v4.json`，避免把 35KB 模板抄进 golden |
| 测试 | `mvn -B test` **BUILD SUCCESS**，**126 个类 / 1315 个用例**全绿（core 90 类 1009 例 / server 36 类 306 例），较批次 3D-1a 基线 **+5 类 / +55 例**（4 个对拍类 + 1 个共用夹具类） |
| 对拍语料 | 新增 `parity/dump-sourcebuild.js`（976 行，五段 A–E）+ 一份 golden：`sourcebuild-golden.json`（664KB / 905 行 / **218** 例：A `fromRows` 60 / B `fromPathRows` 36 / C `validate` 20 / D `pathTree` 74 / E `normalize` 28，md5 `eaa7c00b6143f4efcf7890a2147cb160`），已实测连跑两遍逐字节相同（**纯函数 ⇒ 不需要 `--work-dir`**）。`parity/*.js` 23 → **24**（17773 行）。四份既有 golden 的 md5 **一字未动**。复算方式见 `03-parity-testing.md` §3.21 |
| 登记的偏离 | **9 条**：JS 宽空白集的 `jsText`（#177）、`Object.assign` 的落键序（#178）、`pending` 不补键 + 数组透传 + `pendingDigest` 的真值口径（#179）、`Map.copyOf` 丢序（#180）、合成行 `rowNumber` **恒为 2** + `generated_id` 死分支（#181）、路径树的 `unresolved` / `ambiguous` **恒 0**（#182）、字符串取下标 + 9 位规范下标（#183）、`matches()` vs `find()` 的 NEL（#184，与 #174 镜像）、`asset_id` / `importedAt` 原值透传 + `template_ref` 的 `setUnlessMissing`（#185） |
| 反向验证 | **49 处已实测每处都红**，另有 **5 处经证明是等价变异**并逐条给出判据（`fromPathRows` 的 `generated_id` 死分支 / `addPathRelation` 的 `target == null` 分支 / ROOT 的 `scope_in` 守卫 / 边端点换一种读法取同一映射 / `if (hasRelationColumns)` → `if (true)`）。⚠ **首轮 5 处变异跑绿，全部是 golden 缺例**（第四次撞上同一条教训：跑绿时先怀疑夹具）——补 `rowScalarWithHugeIndexColumn` / `rowStatusDuplicateInvalidId` / `rowStatusIdWithNelTerminator` / `capabilityReferencedByUsesRawCellId` / `relationPathFallbackRequiresExactMatch` 五例后全部转红，既有 golden 的 md5 未变 |
| ⚠ **生成器首版 9 个「用例名与内容不符」的空测** | 5 个 `scene*` + `rootNeverGetsScenes` 传的是 `template: null` ⇒ `declared` 回落默认字段集（**默认集里没有 `scenes`**）⇒ 场景块整段跳过、断言全空；`descriptionOmittedWhenEmpty` / `navigationTermsOmittedWhenEmpty` 同理。`capabilityStopwordsDoNotRegister` 传的 `'无;-'` 走 **`splitComma`** ⇒ 整串一个 token、不是停用词 ⇒ **登记成功**（与名相反）。`intentExplicitFalseOnLeaf` 的 `intent` 公式是 `!hasChildren \|\| record.intentExplicit === true` ⇒ **叶子恒为意图**、`false` 不生效。全部改挂真模板 / 改输入 / 改用例名后：D 段 66 → **74**、A 段 57 → **60**，总 179 → **218**（表见 `03-parity-testing.md` §3.21） |
| 测试数 | 1260 → **1315**（core 954→**1009** / server 306→**306**），类数 121 → **126** |

#### 批次 3D-2a — `GraphExtractor` 确定性内核（已交付，0 个端点）

`tools/graph-extractor.js`（**1829 行 / 30 个方法**）里**不碰模型的 23 个方法**全量移植到
`core/extract/GraphExtractor.java`（**2361 行**）。剩下 7 个出网方法（`_callLLM` / `_extractBatch` /
`_runExtraction` / `extractFromContent` / `extractFromDocsResumable` / `_repairOrphansAndGaps` /
`_discoverCrossChunkRelations`）归 **3D-2b**，走 Phase 3 规划的「录制 LLM 响应 + fixture 回放」口径。
本批**不新增端点**：`GraphExtractor` 的唯一调用方是 `POST /extract`（归 3D-3）。

| 维度 | 结果 |
| --- | --- |
| 新增主代码 | `core/extract/GraphExtractor.java`（**2361 行**，新类；`core/extract/` 包内第三个类）。core 主类数 101 → **102**、主代码 51378 → **53739 行**。内部另含 `LogSink`（可注入日志接缝）、`PathHit` / `EdgeEdit` 两个 `record` |
| 落地的 23 个方法 | 名称与类型：`normalizeEntityName` / `stripCommonSuffix` / `matchType`；条目归一：`coerceEntity` / `coerceRelation` / `salvageObjects` / `parseExtractionResult`；prompt：`extractionSystemPrompt` / `buildExtractionPrompt`；归并与冲突：`resolveEntities` / `mergeEntity` / `detectAndResolveConflicts` / `normalizeMergedNames` / `repairMojibakeNames` / `promotePathParents` / `promoteTopLevelDomains` / `enforceRootUniqueness`；端点守卫：`enforceRelationEndpoints` / `alignRelationEndpoints`；路径与善后：`fillFieldsFromPaths` / `dropFilenameEntities` / `attachOrphansFromPaths` / `dropRedundantAncestorEdges`。**3D-2b 的管线顺序已经由这批钉死**（实测 Node `tools/graph-extractor.js:62-146` 的 `_runExtraction`，共 18 步）：`_extractBatch(first)` → gleaning（实体数 < 3 的 doc 再扫一遍，按 `name::type` / `src::type::tgt` 去重合并）→ `repairMojibakeNames` → `normalizeMergedNames` → `resolveEntities` → `detectAndResolveConflicts` → `dropFilenameEntities` → `fillFieldsFromPaths` → `promotePathParents` → `promoteTopLevelDomains` → **await** `discoverCrossChunkRelations` → `enforceRootUniqueness` → `enforceRelationEndpoints` → `alignRelationEndpoints` → `enforceRelationEndpoints`（**二次**）→ `attachOrphansFromPaths` → `dropRedundantAncestorEdges` → **await** `repairOrphansAndGaps` |
| 端点 | **0 个**。端点总数仍 **50**、无条件 501 出口仍 **1**（`/extract`，归 3D-3） |
| 新增依赖 | **零**。只用 Jackson；日志走可注入的 `GraphExtractor.LogSink`（默认 JDK `System.Logger`，与 `HugeGraphBackend` / `Neo4jBackend` 同口径）⇒ **宿主无需注册任何 SPI**（与 2D-2 的 `DocumentTextExtractor` 不同） |
| **验收口径** | 本批**不录制回放**：23 个方法全是纯函数（零 I/O、零模型、零时钟、零随机）⇒ **254 例逐字对拍**。四处不可对拍量分别处理——`options` 用**三个哨兵**（`@schema:v4` / `@schema:hasChildOnly` / `@schema:none`）指代真实模板派生表；`matchType` 的 `typeMap` 用**两个哨兵**（`@table:entityTypes` / `@table:relationTypes`）区分 Node 的**两套常量表**；`SyntaxError` 文案擦成 `<syntax>`、`JSON.parse` 的错误文案擦成 `<parse-error>`；`confidence` 的 **NaN** 由 `Json.stringify` 写成 `null`（#188） |
| **`opts` 与 `args` 必须分开存** | 生成器本轮新增的**结构性约定**：每例另记一份「实际用来 `new GraphExtractor(options)` 的那份 options」。原因是被测方法**就地改写入参**、而 `resolveArgs` 只做浅拷贝 ⇒ 若把 options 塞进 `args` 一起存，fn 跑完再序列化记下的是**后置状态** |
| 测试 | `mvn -B test` **BUILD SUCCESS**，**136 个类 / 1371 个用例**全绿（core 100 类 1065 例 / server 36 类 306 例），较批次 3D-1b 基线 **+10 类 / +56 例**（10 个对拍类 + 1 个共用夹具类 `GraphExtractorGolden`，夹具无 `@Test` 故不计入类数） |
| 对拍语料 | 新增 `parity/dump-graphextractor.js`（**1411 行**，十段 A–J）+ 一份 golden：`graphextractor-golden.json`（259KB / 1740 行 / **254** 例：A `nameNorm` 42 / B `coerce` 38 / C `parse` 23 / D `prompt` 11 / E `resolve` 24 / F `rename` 34 / G `endpoints` 14 / H `fields` 29 / I `orphans` 18 / J `ancestor` 21，md5 `673f87af99549a0e86cb2a78da44f297`），已实测连跑两遍逐字节相同（**纯函数 ⇒ 不需要 `--work-dir`**）。`parity/*.js` 24 → **25**（19184 行）。五份既有 golden 的 md5 **一字未动**。复算方式见 `03-parity-testing.md` §3.22 |
| 登记的偏离 | **10 条**（#186–#195）：`e.name.length > existE.name` 的**数字 > 字符串恒假**（#186，照抄死分支）、普通对象字面量的**原型链 12 键** vs Java `Map`（#187，方向是 **Java 更宽松**，刻意不模拟）、`confidence` 的 **NaN → `null`**（#188）、**两套关系去重键序**（#189）、`allowHasChild` 必须写 `!(length > 0)` 才能把 NaN 归到放行侧（#190）、`_repairMojibakeNames` ① 的 `split('>')` **不做** `filter(Boolean)`（#191）、`pathRe` 的**尾先行断言**（#192）、围栏正则 `\s*` 用窄集的**等价性**（#193）、`attachOrphansFromPaths` 的 `entity != rootEntity` 是**死守卫**（#194）、`dropRedundantAncestorEdges` 的 `nodeByName` **首个/末个不可分辨**（#195） |
| 反向验证 | **83 处变异 = 71 处已实测每处都红 + 12 处经证明是等价变异**（`E1a` / `E1b` / `E4` / `G4b` / `X2` / `X4` / `EQ1`–`EQ6`），每处都给出判据；按面分组的明细表见 `03-parity-testing.md` §3.22 末表 |
| ⚠ **本轮最有价值的产出：28 处「预期 RED 却 GREEN」（v1 21 + v2 7）** | 逐个查证后分成四类，**没有一处是「变异太弱」**：**(a) golden 空测 20 处**（v1 15 + v2 的 `E1c` / `X1` / `X3` / `X5` / `X6`）——menu 只有 72 字符 ⇒ 120 的截断没发生；`'>账户'` 只剩 1 段被 `>= 2` 兜住；置信度**没有并列**的对；宽分隔符用的是**本来就显式列出**的 `｜` / `．`；候选评分 0 vs 3 **不并列**；乱码阶梯第 2 级就唯一命中；最深路径放在**末行无尾换行**⇒ 被先行断言挡掉；30 字的段超出 `{1,20}` ⇒ 整条路径不匹配；doc base 只有 1–2 字符被更早的门槛挡住；11 段塞进一个单元格超出 `{1,7}`；`bestParent` 恰好还是既有父级；文件名包含门槛 / 深度②前缀段数 / `maxDepth` 门槛三处同因；v2 的 5 处是「顶级段门禁、`relKeys` 去重、同名实体的 `menus` 覆盖序、规则 0 的门禁、模糊基名门槛」都没有对应用例；**(b) J 段两例把 Node 的模糊匹配方向写反了**（Node 是 `parentName.indexOf(n) === 0`，即「**实体名是路径段的前缀**」，原用例的 `fuzzy` 恒为空集）；**(c) 4 处变异自身的设计缺陷**（门槛是**成对**的两处只改一处 ⇒ 等价；tie-break 方向写反 ⇒ 等于没改；只改了 `source` 那一行；`E1c` 的替换只作用于首处）；**(d) 2 处经证明是可证明等价**（`X2` 死守卫 ⇒ #194、`X4` 只按键读值 ⇒ #195，不计入缺陷）。修完 (a)(b) 后 golden 234 → **249** 例，v2 再补 5 例 ⇒ **254** 例。这是**第五次**撞上「跑绿先怀疑夹具」 |
| ⚠ **两条基础设施纪律** | ① **一次只能有一个变异进程**：首轮 v2 与上一轮被中断的 v1 **同时在跑**，两个进程交替改写同一个 `GraphExtractor.java`、共用同一个 `target/` ⇒ 产出 4 处**假结果**（3 处假 GREEN、1 处假 RED）。判据是日志里出现 **NUL 空洞**（两个 writer 的 offset 不同 ⇒ 文件被打成稀疏）。重跑改成**在 `/tmp` 的一次性副本里跑**，主仓库工作树一行都不动。② **「BUILD SUCCESS」不足以判定 GREEN**：另解析 surefire 的 `Tests run: N` 并要求 **`N >= 50`**，堵住「`-Dtest` 没匹配上 / 测试没编译」这条假绿路径。⚠ 只能写**下限**：`Tests run` 会浮动（正常 56，某个 `@AfterAll` 容器级失败会多记一条合成条目 ⇒ 57 / 58），写死等号会把真绿与真红一起误判 |
| 测试数 | 1315 → **1371**（core 1009→**1065** / server 306→**306**），类数 126 → **136** |

#### 批次 3D-2b — `GraphExtractor` 的 7 个出网方法（已交付，0 个端点）

3D-2a 剩下的 **7 个出网方法**全量移植：`_callLLM` / `_extractBatch` / `_runExtraction` /
`extractFromContent` / `extractFromDocsResumable` / `_repairOrphansAndGaps` /
`_discoverCrossChunkRelations`。至此 `tools/graph-extractor.js`（1829 行 / 30 个方法）
**30 个方法全部落地**，Java 侧 `GraphExtractor.java` 2361 → **3715 行**。
本批**不新增端点**：`GraphExtractor` 的唯一调用方仍是 `POST /extract`（归 3D-3）。

| 维度 | 结果 |
| --- | --- |
| 新增主代码 | `core/extract/GraphExtractor.java` 2361 → **3715 行**（+1354，7 个出网方法 + `clampConcurrency` / `sleep` / `nowIso` 三个可注入接缝）+ **新类** `core/extract/RoutedExtractorLlm.java`（**237 行**，把抽取通道接到 3A 的 `RoutedLlmClient` 上，含 `ChatOptions` 的 `temperature` / `topP` 透传）。core 主类数 102 → **103**、主代码 53739 → **55330 行** |
| 端点 | **0 个**。端点总数仍 **50**、无条件 501 出口仍 **1**（`/extract`，归 3D-3） |
| 新增依赖 | **零**。出网走 3A 已收口的 `LlmClient` 抽象；`sleep` 走 `Thread.sleep` 但经 `Sleeper` 接缝注入（对拍里换成记录器，**不真睡**） |
| **验收口径** | 按 Phase 3 规划走**「录制 LLM 响应 + fixture 回放」**，但落地形态是**假 `_callLLM` 的脚本化回放**：golden 每例存一份 `script`（Node 侧按调用序逐条 pop 的应答串），Java 侧 `GraphExtractorNetwork.RecordingOffline` 是同一份脚本的解释器 ⇒ **两侧喂的是同一串字节**，不存在「录制环境漂移」。**K–R 八段共 127 例**（`llmCall` 18 / `batch` 9 / `pipeline` 12 / `content` 4 / `resumable` 19 / `crossChunk` 16 / `repair` 24 / `concurrency` 25） |
| **六个断言面** | 出网方法只记结果不够，每例按需记 **`calls`**（调用序 + 每次的 prompt / `ChatOptions`）、**`https`**（真实出网路径的请求形状）、**`offline`**（离线通道的信封）、**`sleeps`**（退避间隔序列）、**`throws`**（抛出点与文案）、**`hooks`**（`extractFromDocsResumable` 的 `onDocDone` / `onGleanDone` 回调序）。脚本项支持 `{error}`（抛异常）与 `{undefined:true}`（回 `undefined`）两种非字符串应答 |
| ⚠ **并发口径是「不可观测量」，用机械抽取表达式对拍** | `extractFromDocsResumable` 的 worker 池宽度在 K–Q 七段的**任何**断言面上都不可见（两侧调用序都是 doc 下标序、产物也相同，且 Java 对拍注入的是**单线程 FIFO executor**）⇒ 「`Number(x) \|\| 3` 的 0 分支」与「上限 `8 → 4`」两处变异**双双跑绿**。解法与 `parity/tables.js` 机械抽取 SheetJS SSF 内建表同法：从 `tools/graph-extractor.js` 原文里**正则抽出那一行表达式**再 `new Function` eval，记下真正起到的 **worker 数**（= `ceil` 之后的整数）。golden 顶层新增 `concurrencyExpr` / `gleaningExpr` 两个**纯字符串**（不是 `compact()` 过的 JSON ⇒ Java 侧必须用 `GraphExtractorGolden.compact(key)` 读）。Node 改了那两行、或 Java 转录漂了，`assertExtractedExpressions()` 都会红 |
| 测试 | `mvn -B test` **BUILD SUCCESS**，**144 个类 / 1397 个用例**全绿（core 108 类 1091 例 / server 36 类 306 例），较批次 3D-2a 基线 **+8 类 / +26 例**（7 个出网面对拍类 + 1 个并发对拍类 `GraphExtractorConcurrencyTest`） |
| 对拍语料 | `parity/dump-graphextractor.js` 1411 → **2772 行**；`graphextractor-golden.json` 259KB / 1740 行 / 254 例 → **742KB / 2705 行 / 381 例**（十八段 A–R，md5 `bf06ef1d5511716cb34147816c63584a`），已实测连跑两遍逐字节相同。**A–J 十段的 254 例逐字未变**，只有 3 例因反向验证需要被改写（`content.rawEntityCountFeedsEntitiesExtracted` / `resumable.gleanCheckpointReusedWithoutLlm` / `repair.noHasChildInSchemaFallsBackToCategoryDomain`）。`parity/*.js` 仍 **25 个**（20545 行）。复算方式见 `03-parity-testing.md` §3.22 |
| 登记的偏离 | **3 条**（#196–#198，全是**可证明等价变异**，判据逐条写在 `04-integration-guide.md`）：gleaning 合并时已有边那侧 `jsStr(...)` ≡ `orEmpty(...)`（#196）、`_discoverCrossChunkRelations` 的 `r.source !== r.target` 是**死守卫**（#197，上游两条解析路径都已过滤自环）、`parentNorms` 的首见优先 vs 末个覆盖**不可分辨**（#198） |
| 反向验证 | **72 处变异**（L1–L6 / M1–M8 / N1–N4 / O1–O11 / P1–P10 / Q1–Q19 共 58 处打 `GraphExtractor.java`，K1–K14 共 14 处打 `RoutedExtractorLlm.java`）。首轮 **51 RED + 21 GREEN**；补完夹具后复验 **18 RED + 3 GREEN**，剩下 3 处（`M4` / `P7` / `Q12`）**全部经证明是等价变异**并给出判据 ⇒ **零真实盲区** |
| ⚠ **21 处「预期 RED 却 GREEN」的处置** | **没有一处是主代码写错**：14 处是 golden 缺用例（补 14 个新例）、3 处是既有空测（`N1` 两个数恰好都是 2 / `O9` 首抽 3 实体压根不进 glean 支路 / `Q11` 用例名说回落 DOMAIN 但夹具只有 CATEGORY）、2 处是并发不可观测（⇒ 新增 R 段 25 例）、1 处是 Java 夹具**根本不记 `topP`**（`K10`：`RecordingOffline` 只在非 null 时追加 `topP` 键，缺省不记 ⇒ 既有 golden 字节不变）、1 处（`M8`）需要**靠 `sourceDoc` 拼接序**才暴露。这是**第六次**撞上「跑绿先怀疑夹具」 |
| ⚠ **四条夹具陷阱 + 一条基础设施纪律** | ① `pathRe` 的尾先行断言 `(?=[\n,])` ⇒ **末行无尾换行的路径压根不匹配**（#192 的复发），`csvOf` 不自动补尾换行；② 给顶级段单独一行 CSV 会让它拿到**单段 menu**，从而**毁掉** `_dropRedundantAncestorEdges` 的规则 0（门禁是 `!tMenu && !topSegs[t]`）；③ `_detectAndResolveConflicts` 按归一名分组只留置信度最高者 ⇒ **会掩盖消解顺序的差异**，必须让副本带**不同的 `sourceDoc`** 靠 `_mergeEntity` 的来源拼接暴露；④ **并发不可观测**（见上）。纪律：`cp -a` **保留 mtime** ⇒ 还原源文件后 Maven 认为 class 更新而不重编，**陈旧变异体会假装 RED**，还原后必须 `touch` 或 `clean` |
| 测试数 | 1371 → **1397**（core 1065→**1091** / server 306→**306**），类数 136 → **144** |

#### 批次 3D-3 — `POST /extract` 路由本体（已交付，1 个端点）

`routes/org-graph.js:2911-3069`（159 行的路由本体）**全量移植**成
`server/service/ExtractService.extract`（**631 行**），`POST /api/org-graph/extract`
从无条件 501 变成真实现。**这是 Phase 3 的里程碑**：`/api/org-graph/*` 的 **51 个端点全部落地**，
无条件 501 出口 1 → **0**（条件性 501 早在批次 2D-2 归零）⇒ 网关可以把整个
`/api/org-graph/` 前缀一次性切到 Java 版，不再需要按路径灰度分流（§6 的 B5 组约束解除）。

| 维度 | 结果 |
| --- | --- |
| 新增主代码 | `server/service/ExtractService.java` 93 → **631 行**（+538，编排主体）+ **新接口** `server/spi/ExtractEngineFactory.java`（**54 行**）+ **新类** `server/adapter/GraphExtractorEngineFactory.java`（**53 行**）。server 主类数 51 → **53**、主代码 55330 → **56058 行**。另改两处既有主代码：`GraphExtractor.ResumableOptions` 的 7 个访问器转 `public` + 新增只读 `snapshot()`（3715 → **3746 行**），`AssetStore.writeStagedSourceModel` 的返回类型 `void` → **`ObjectNode`**（Node 的 `stageSourceModel` 也 `return normalized`）。`ErrorCodes` 新增 `ORG_GRAPH_EXTRACT_CONTENT_REQUIRED` / `ORG_GRAPH_EXTRACT_ALL_FAILED` |
| 端点 | **1 个**：`POST /extract`。端点总数 50 → **51**、无条件 501 出口 1 → **0** ⇒ **`/api/org-graph/*` 全线贯通**。控制器方法签名补 `@RequestParam(name="asset", required=false)`（Node 是 `body.asset \|\| queryAsset`，body 优先） |
| 新增依赖 | **零**。新增一个 `@Bean @ConditionalOnMissingBean ExtractEngineFactory`（装配总数 18 → **19**），出网仍走 3A 已收口的 `HttpTransport`；`MODEL_MODE=offline` 时抽取链路自动切到内网 ccbNewClient 信封协议（`RoutedExtractorLlm` 双通道） |
| **三条通道，次序即契约** | ①**ID 直连**（`detectIdTreeColumns` + `buildDocumentFromIdTree`，`mode:'id-tree'`，含 `SourceModel.fromRows` 暂存）→ ②**路径前缀降级**（`detectPathTreeColumns` + `buildDocumentFromPathTree`，`mode:'path-tree'`，含 `fromPathRows` 暂存）→ ③**LLM 分块抽取**（`chunkContent(content,4000,400,maxChunks,isTabular)` → `extractFromDocsResumable` → 全失败 502 → `pruneExtractCache`）。前两条**零 LLM** ⇒ 「未配模型」只在第三条才 503，`getLLMRoute()` 在前两条命中时**一次都不调**（golden 记 `routeCalls:0`） |
| **为什么需要 `ExtractEngineFactory` 这个 SPI** | `GraphExtractor` 是 `public final class`（30 个方法全部由 `graphextractor-golden.json` 的 381 例逐字钉住）⇒ **无法子类化**；而路由面的对拍必须在「整个 `GraphExtractor`」这一层打桩——Node 侧生成器就是把 `tools/graph-extractor.js` 在 `require.cache` 里**整体换掉**的，桩记录的是**构造入参 + docs + opts + hook 触发序 + 返回值**。若只在 `_callLLM` 那层打桩，路由面的用例会被内核行为污染，两批语料的边界也就糊了。宿主若要接平台侧统一的抽取网关，声明同类型 Bean 即整体替换（与 `DocumentTextExtractor` / `SshTunnelTransport` 同一个套路）。**必须走 `@Bean` 而不能在 `@Service` 里自造**：`modelEnv(properties)` 是 `GraphBuilderServerConfiguration` 的 `private static` |
| **两条通道返回不同的 `data` 键序** | 零模型通道是 `document, stats, mode, sourceModel, validation, entities, relations, resume`（`entities` / `relations` **恒为空数组**，只为兼容旧 `ExtractResult` 消费方：document 优先）；LLM 通道是 `entities, relations, stats, resume`，**没有 `document`**。响应都套标准 `{success,data}` 外壳（与 `/generate` 的专有外壳不同） |
| **四处反直觉口径** | ①**摘要键 ≠ 缓存目录**：`buildExtractDigest(asset,…)` 用请求里的**原始 asset 值**（缺省是空串），`readExtractCheckpoint(a,…)` / `pruneExtractCache(a)` 用**解析后的资产目录** ⇒ 「不带 asset」的请求摘要键是 `sha1(''\|10\|sent\|内容)`、文件却落在注册表第一个资产的 `drafts/extract-cache/` 下（⇒ golden 的 `cacheAfter` 快照**必须遍历全部资产**，首版只快照一个资产是**夹具盲区**）；②`gleaning !== false` 是**严格比较**，只有字面量 `false` 关掉二次扫描，`0` / `''` / `null` / `'false'` 全算开启；③`isTabular` 的正则必须写 **`\.…\z`**（Java 的 `$` 还认「末尾换行之前」，JS 非 multiline 的 `$` 只认串尾 ⇒ `'a.csv\n'` 在 Node 里**不是**表格，#174 同类）；④`pruneExtractCache` 的调用位置在全失败 502 判定**之后**（502 时不清缓存） |
| **验收口径** | 走 Phase 3 规划的「录制 + 回放」，但落地形态是**整引擎打桩的声明式脚本**：golden 每例存 `route`（`getLLMRoute()` 的返回值）、`hooks`（要触发的回调序）、`result`（引擎返回值）、`throws`（要抛的异常），Java 侧 `ExtractRoutes.ScriptedEngines` / `ScriptedLlm` 是同一份脚本的解释器 ⇒ **两侧喂的是同一串字节**。**F 段 96 例**，每例记 **11 个断言面**：`status` / `envelopeKeys` / `payload`（逐字）/ `isoCount` / `dataKeys` / `routeCalls` / `ctor` / `invocations` / `cacheAfter` / `progressAfter` / `logs` |
| 测试 | `mvn -B test` **BUILD SUCCESS**，**145 个类 / 1398 个用例**全绿（core 108 类 1091 例 / server 37 类 307 例），较批次 3D-2b 基线 **+1 类 / +1 例**（`ExtractEndpointTest` 一个方法按 golden 顺序跑完 96 例，与 `ExtractProgressEndpointTest` 的 12 场景同一套写法；进度表跨用例累积 ⇒ 必须共用一个 harness） |
| 对拍语料 | `parity/dump-extract.js` 725 → **1351 行**（新增 F 段）；`extract-routes-golden.json` 四段 **162 例**（C `cache` 36 / D `progress` 18 / E `routes` 12 / **F `extract` 96**），68KB / 1214 行 → **730KB / 3142 行**，md5 `dc6722ae7a2ebbc47082c626fd9a6cf0`，已实测连跑两遍逐字节相同。**core 子集 md5 一字未动**（`bbce06ee2ad5074edb644317013fb054`，A/B 两段 81 例）——F 段跑在**独立沙箱** `<workDir>/f/`（自己的 `data/`）里，与 A–E 段完全隔离。`parity/*.js` 仍 **25 个**（20545 → **21171 行**）。复算方式见 `03-parity-testing.md` §3.20 |
| ⚠ **F 段的三条生成器纪律** | ①两个桩（`tools/graph-extractor.js` + `tools/llm-client.js`）必须在 `require(fRouteCopy)` **之前**装进 `require.cache`——路由 require 时就解构了 `const { GraphExtractor } = …`；②每例**隐式前置一条 `{op:'rmCache'}`**（清掉**所有**资产的 cache 目录）并**如实记进 golden** 的 `prepare`，Java 侧只是解释器；③顶层标识符 `ENT` / `REL` 与 A–E 段冲突 ⇒ F 段改名 `F_ENT` / `F_REL` |
| ⚠ **两条夹具陷阱（本轮实测踩出来的）** | ①golden 的 `extractTemplateSentinel` 是 `compact(TEMPLATE_SENTINEL)`——比 `extractTemplates` **多包一层引号**，直接 `.asText()` 拿到的是带引号的 14 字符 ⇒ 「哨兵 → 真 v4 模板」的替换静默失效、`asset-f1` 的模板文件被写成 12 字节的哨兵串（`entityTypes` 派生成 `{}`、`rootTitle` 折成 `null`）。必须先 `Json.read(...).asText()`；②Node 侧 `require` 路由模块时就跑 `migrateRegistryAssetTemplates()`，给缺 `starter_graph` 的私有模板**补空图并回写磁盘**（幂等）⇒ Java 夹具必须按「先铺模板、后跑迁移」的顺序调 `AssetRegistryStore.migrateAssetTemplates()`（= `StartupReconciler` 调的那个），否则模板校验会多出一条 `STARTER_GRAPH_INVALID`、`idTreeOnTemplatelessAsset` 直接红 |
| 反向验证 | **30 处变异**（`M1`–`M30`，全部打 `ExtractService.java`，在 `/tmp/gbcheck3` 的一次性副本里跑）。首轮 **23 RED + 7 GREEN**；补 5 个用例后复验 **27 RED + 3 GREEN**，剩 3 处**全部给出判据** ⇒ **零真实盲区**。覆盖面：4000 / 400 两个分块常量、`maxChunks` 的 10 / 80 两道门槛与 `\|\| 10` 假值回落、`rows2` / `sent` 两个盐、`concurrency:5`、`gleaning !== false` 的严格比较、`slice(0,5)`、`>= total` 的全失败门禁、`#chunk` / `第N段` 两个命名模板、`fileName` 缺省值 `组织文档`、`isTabular` 正则、三条通道的先后次序、`fromCache` 只数 `docs` 不数 `gleaned`、`pruneExtractCache` 的调用位置、`rootTitle` 的 `title \|\| name` 回落、摘要用原始 asset 值、503 门禁在构造之前、`rows.length < 2` 的门槛、`jobId` 的假值回落、`gleanTotal` 随每帧重发、建树日志的空格与文案、`fileName` / `content` 的 `String()` + `trim()` 折算、暂存源模型的 `drafts/source-model.json` 字面量 |
| ⚠ **7 处「预期 RED 却 GREEN」的处置** | **没有一处是主代码写错**：**4 处是 golden 缺用例**（补 5 例后全转红）——`overlap=400` 只在「段落装不下 ⇒ 带上一块尾巴 `slice(-overlap)`」那一支才进块长，旧的 BIG 语料走**句子边界** ⇒ `step=bestCut`、压根不回退 overlap（新增 `paragraphOverlapUsesTrailingChars`，块长 `[3002,3404,1902]`）；`isTabular` 传给分块器这件事要靠**同一份硬切内容 + 只差文件名后缀**的一对用例才照得到（新增 `tabularHardCutAlignsToLineEnd` / `plainHardCutUsesSentenceBoundary`：行尾 `\n` 在 2999、句号 `。` 在 3500，`preferLineBreaks` 取 3000 / 否则取 3501）；`$` vs `\z`（新增 `isTabularTrailingNewlineIsNotTabular`）；`jobId:0` 的假值回落（新增 `jobIdFalsyZeroWritesNoProgress`，注意**生成器回读进度表的判据是 `String(body.jobId) !== ''`，与路由自己的 `String(body.jobId \|\| '')` 不是同一个口径**，别在夹具里抹平）。剩 **2 处经证明等价**（`M5` 的 `Number(x) \|\| 10` 假值回落被后面的 `Math.max(…,10)` 完全覆盖；`M16` 的两条通道次序——`detectPathTreeColumns` 见到父列**一律返回 null**、`detectIdTreeColumns` **要求**父列 ⇒ 两个检测器**互斥**，换序不可能改变结果）、**1 处不可观测**（`M23` 的 `SourceModel 暂存失败` 日志文案：96 例里没有一例能让 `stageSourceModel` 抛异常，从路由侧也造不出来）。这是**第七次**撞上「跑绿先怀疑夹具」 |
| 登记的偏离 | **3 条**（#202–#204，判据逐条写在 `03-parity-testing.md` §7.19）：`M5` 假值回落可证明等价（#202）、两条零模型通道次序不可分辨（#203）、`SourceModel 暂存失败` 日志不可观测（#204） |

#### 批次 3E-1 — `POST /api/graph-builder/tools/node-review`（已交付，0 个新端点 / 全工程无条件 501 归零）

`routes/graph-builder-tools.js`（294 行）**全量移植**成 `core/review/NodeReview.java`（**510 行**，逻辑主体）
+ `core/review/NodeReviewText.java`（**190 行**，**机器生成**的文案常量层，不要手改）
+ `server/service/NodeReviewService.java`（**216 行**，`handle(String rawBody)`）
+ `server/web/GraphBuilderToolsController.java`（**66 行**，从 `NotPorted.raise` 桩换成真实现）。
**这是全工程最后一条无条件 501**：`node-review` 不在 `/api/org-graph/*` 前缀里 ⇒ 端点计数仍是 **51**、
本批 **0 个新端点**，但**无条件 501 出口 1 → 0**（`NotPorted.raise` 在 main 只剩
`server/service/DocumentParseService.java:102` 一处**条件性**用法——宿主排除 POI/PDFBox 时才触发，
不要拿它做灰度回退）。

| 维度 | 结果 |
| --- | --- |
| 新增主代码 | core 主类 103 → **105**（`NodeReview` + 机器生成的 `NodeReviewText`）、server 主类 53 → **54**（`NodeReviewService`）；主代码 56058 → **57016 行**（core 43855 → **44555** / server 12203 → **12461**） |
| 端点 | **0 个新端点**（`/api/graph-builder/tools/node-review` 属 D 组独立域，不在 51 个 `/api/org-graph/*` 里）；**全工程无条件 501 归零** |
| 新增依赖 | **零**。审核出网复用 3A 已收口的 `LlmClient` SPI（`MODEL_MODE=offline` 自动切内网 ccbNewClient 信封），文案常量由 Python 提取器从 Node 源码机械生成，`@Bean` 装配总数仍 **19**（`NodeReviewService` 是 `@Service`、控制器是 `@RestController`，都走组件扫描） |
| **专有外壳** | 与 `/generate` 同类：成功 `{items,generatedAt}`、失败**裸** `{error:"一句话"}`（**不是** `{success:false,…}` 标准壳，也**不是** `{"error":{…}}`）⇒ 网关不能按标准壳判错 |
| **控制器三个反直觉口径** | ①收 `HttpServletRequest` **自己按 UTF-8 读字节**（Spring 的 `@RequestBody` 会跟请求头 charset，Node 是无条件 UTF-8）；②`Content-Type` 存**字面量** `application/json; charset=utf-8`（带空格）——`MediaType.valueOf(...).toString()` 会把空格规范化掉（#207，RFC 9110 OWS 语义等价）；③`NodeReviewService` 有**两个构造器** ⇒ 生产那个必须标 `@Autowired`，否则 Spring 报 `No default constructor found` |
| **四道门禁，次序即契约** | 请求体解析失败（400 `请求体解析失败：X`）→ `element.id` 空白（400 `element.id 必填`）→ `fieldLines` 为空（**一次模型都不调**，直接 200 空 items）→ LLM 未配置（**502** `AI 审核服务调用失败：未配置 LLM API Key`，⚠ **不是 503**）。这个端点**一个 `ErrorCodes` 常量都没有**、也没有 500 兜底（外层 catch 折成 502 `未知错误`），错误码表见 `02-api-contract.md` §5 |
| **两处 `===` 严格比较** | `kind === 'edge'` 出现 **3 次**（prompt 标题 / 审核要求分支 / `templateFieldSpec`），`t.type === elementType` **1 次** ⇒ 大写 `EDGE` **不匹配**、退回节点文案；模板 `type` 写成数字时严格比较**永不匹配**、只能靠 `types.length === 1` 的兜底（`asset-f` 专门把这两件事分开钉） |
| **模型口径** | `maxTokens` **12000**；system prompt 与 opts 都进 golden（`llmSystems` / `llmOpts`）；本批录制 **60 次**模型调用，Java 侧 `StubLlm` **纯回放**、不重算。回复先剥 ` ```json ` 围栏再解析，**两个 replace 的次序**被反向验证钉住 |
| **审核 ID 种子** | `nr-` + `sha1(payload)` 的 `slice(0,12)` ⇒ `reviewId` 与 Node 逐字相同（payload **键序**、整数样式键的**规范化位置**、对象值的 `JSON.stringify` 折法全被 golden 钉住） |
| **验收口径** | 走 Phase 3 规划的「录制 + 回放」：`parity/dump-nodereview.js`（**577 行**）产**两份** golden——core 侧 `nodereview-golden.json`（A 段 `fieldLines`，**29 例** / 4.2KB / 153 行 / md5 `f072c9f7a8bc779cacee6ccaf0a36975`）+ server 侧 `nodereview-routes-golden.json`（B 段 `templateSpec` **27** + C 段 `routes` **75** = **102 例** / 280KB / 832 行 / md5 `b0c256cebca9f44c9fa155fc61b2f08e`）。C 段每例比 **5 个断言面**——status / contentType / bodyKeys / body 逐字 / `llmCalls[{system,opts,prompt}]`；routes 状态码分布 **200×57 / 400×10 / 404×2 / 502×6**。已实测换 `--work-dir` 双跑逐字节相同。复算方式见 `03-parity-testing.md` §3.23 |
| ⚠ **六份资产夹具** | `asset-a` 富模板（2 个 node_types：INTENT 带 required/description/options/缺 label/无 key 字段/null 条目，DOMAIN 带 options；2 个 edge_types：`has_child` 带字段、`same_as` 零字段）/ `asset-b` **无 template.json** / `asset-c` **模板损坏 `{oops`** / `asset-d` 单类型零字段 / `asset-e` 单类型无 label + `edge_types:[]` / **`asset-f` `type` 写成数字**（node_types `{type:7}`/`{type:8}` + edge_types `{type:9}`）。每份都带 `starter_graph` ⇒ Node 的 `migrateRegistryAssetTemplates()` 幂等空转、不回写 ⇒ **Java 侧不必复刻迁移**（与 3D-3 段 F 的纪律**相反**） |
| ⚠ **三处擦除/哨兵 + 一处不擦** | ①`请求体解析失败：X` → `…：<parse-error>`（V8 vs Jackson 文案不同，#171/#175 同口径）；②`{name: undefined}` 的 `data` 记成 `{"name":"__undef__"}`——`JSON.stringify` **丢掉 undefined 的键**而 `Object.keys` 不丢（第一版 golden 让 Java 返 `""`、Node 返 `- name：（空）`），Java 侧 `NodeReviewGolden.arg()` 把哨兵还原成 `NullNode`；③`template` 记成 `"null"`（无文件）/ `{"__corrupt":true}`（损坏），Java 侧都还原成 **null**；④`generatedAt` **不擦哨兵**——Node 把 `global.Date` 钉成 `2026-01-02T03:04:05.678Z`，Java 注入同一个 `Clock.fixed` ⇒ 逐字可比（比 §3.19 `/generate` 的 `<iso>` 擦除法严一档） |
| ⚠ **golden 表达不出来的一条** | JS 对象把「数组索引样式」的键规范化到最前且数值升序 ⇒ 字面量 `{z:'1',2:'b',a:'3',1:'a'}` 在 V8 里插入序**已经是** `1,2,z,a`，生成器**带不出**「敌意插入序」；Jackson 的 `ObjectNode` 用 `LinkedHashMap` 原样保留 ⇒ `NodeReviewFieldLinesTest.integerLikeKeysAreCanonicalizedRegardlessOfInsertionOrder` 手工构造 `z,2,a,1` 断言输出 `1,2,z,a` |
| 反向验证 | **57 处变异**（`/tmp/mut3e.py` 45 条 + `/tmp/mut3e2.py` 13 条），**54 RED + 3 GREEN** ⇒ **零真实盲区**。覆盖面：四道门禁次序、`join(', ')` vs `join(',')`（字段行 + 当前值比较两处）、`raw` 只在回落分支排除、`=== 'edge'` 严格比较 **×3**、`types.length===1` 兜底（放宽 + 删除）、`t.type===elementType`、必填/可选互换、`label\|\|key`、枚举 join `/`、零字段也输出标题、边通道读错 `node_types`、丢字段说明后缀、contextLine 的 `" \| "` / `source&&target` / 首段用原始 kind / 丢业务域段 / `" #"`、模板小节 3 行 vs 2 行 / 恒出现、severity 白名单、`issueType` 回落、`newValue\|\|issue` 种子、`slice(0,12)`、`nr-` 前缀、payload 键序、整数键规范化、对象值 `JSON.stringify` vs `[object Object]`、`\n` vs `\r\n`、裸数组回复兜底、值不 trim、围栏两个 replace 的**次序** / 只剥一个、502 vs 503、`未知错误` 回落、解析失败文案带原因、`fieldLines` 为空不调模型、成功体键序、空白体折成 `{}`、`elementId` 是否 trim、`kind` 是否小写、`id` 的 `\|\| ''` 兜底、`maxTokens` 12000、模板读盘 `readIfExists` vs `read` |
| ⚠ **3 处 GREEN 的处置 + 第八次「跑绿先怀疑夹具」** | **没有一处是主代码写错**：#208 `e.statusCode \|\| 404` 折成恒 404 **不可观测**（`resolve` 只在 assetId 非空时调用，400 分支要求「assetId 空白**且**注册表为空」）；#209 `readRequest` 把非数组 `fieldKeys` 折成 `Json.arr()` 是**冗余归一**（唯一消费方 `fieldLines` 自带 `isArray && size()>0` 门禁）；#210 `issueType` 回落值不 trim **不可分辨**（回落值是编译期字面量 `"style"`）。另外 M22c（`templateFieldSpec` 的 `edge` 放宽成 `equalsIgnoreCase`）**首轮绿** ⇒ 先查夹具 ⇒ B 段没有「大写 `EDGE` + 带 `assetId`」的组合、C 段的 `kindUppercaseEdgeIsNotEdge` **没给 `assetId`**、压根不进模板通道 ⇒ 补 `kindUppercaseEdgeReadsNodeTypes` 后**转红**。这是**第八次**撞上「跑绿先怀疑夹具」（累计 56 → **59** 处） |
| 登记的偏离 | **3 条刻意偏离 + 3 条可证明等价**（#205–#210，判据逐条写在 `03-parity-testing.md` §7.20）：**#205** `reviews` 里的 `null` 条目 / 回复正文是字面量 `null` ⇒ Node 的 `handleGraphBuilderToolsRequest` **既不 await 也不 catch**（`routes/graph-builder-tools.js:287`）⇒ TypeError 变成未处理 rejected promise、`res.end()` 永不调用、**客户端挂起**，Java 刻意宽松（跳过 / 200 + 空 items），**golden 刻意不覆盖**（会让生成器挂死）；**#206** 模板 `node_types`/`edge_types` 是「真值但非数组」⇒ Node `types.find is not a function` 被外层 catch 接成 **404**（泄露 V8 文案），Java 折成**空串**、审核继续 200（只在手改磁盘 template.json 时可达）；**#207** `Content-Type` 差一个空格（见上）；**#208/#209/#210** 见上 |
| 测试数 | 1398 → **1412**（core 1091→**1094** / server 307→**318**），类数 145 → **147** |

#### 批次 3E-2 — SSE 审核流（交付时是 `POST …/builder-agent/v1/sessions/:id/audit-stream`，台账 **#297** 起为 `POST /api/org-graph/audit-stream`；已交付，1 个新端点 / Phase 3 全部收尾）

`routes/org-graph.js` 的 `handleAuditStream`（`:2367`，约 70 行）+ `:2435` 的分发正则移植成
`server/service/AuditStreamService.java`（**359 行**，事件序列本体）
+ `server/web/AuditStreamController.java`（**135 行**，SSE 写出与请求体折算）。
**内核零重写**：确定性规则、内容索引、prompt 组装、分治编排、回包解析全部复用批次 3B-2 已逐字钉住的
`GraphAudit` / `AuditPrompt` / `PartitionedAudit` / `AssetRules`——这一层只负责把同一批结果
**切成事件序列推出去**。于是本批的工作量几乎全在「外壳」上。

| 维度 | 结果 |
| --- | --- |
| 新增主代码 | server 主类 54 → **56**、主代码 57016 → **57561 行**（core 44555 → **44589**：`GraphAudit.iterableOf` 修 #211 / server 12461 → **12972**） |
| 端点 | **1 个新端点**（`/api/org-graph/*` 51 → **52**）。⚠ 交付时它落在 `docs/02-api-contract.md` 原先整条标成「不移植」的 `builder-agent/**` 前缀里；**台账 #297 起该前缀整体移除**，此端点已迁到 `/api/org-graph/audit-stream`，不再需要前缀例外 |
| 新增依赖 | **零**。SSE 用 `HttpServletResponse.getOutputStream()` 直写（不引 `SseEmitter` / WebFlux），出网复用 3A 已收口的 `LlmClient` SPI，`@Bean` 装配总数仍 **19**（`AuditStreamService` 是 `@Service`、控制器是 `@RestController`，都走组件扫描） |
| **第五种响应形状** | `text/event-stream` 的 `data: <json>\n\n` 帧流：**不套** `{success,data}`、**不是**裸 `{error}`、也**不是** `{items,generatedAt}`。⚠ **HTTP 状态码恒 200**——`res.writeHead` 在校验之前就发出去了，此后任何失败只能靠事件表达（`02-api-contract.md` §1 的第四个例外） |
| **五条与 `/audit` 的外壳差异** | ①状态码恒 200；②**校验顺序反过来**（document 优先，`/audit` 是 asset → template → document）；③缺 document **不抛异常**而是推一个 `{type:"error"}` 事件后 `end()`；④**资产 / 模板失败 ⇒ 零事件断流**（`resolveAsset` 与 `loadTemplate` 都在 `try` 之外，冒到 `:2436` 的外层 `.catch`，客户端拿到 200 + 头 + **空 body**）；⑤模型不可用是 `warning` 事件而不是 502/503 |
| **两条 `warning` 的相对位置相反** | 解析失败分支：`progress → findings → merged → **warning** → done`；模型抛错分支：`progress → **warning** → merged → done`。**不是笔误，Node 原文如此**，前端两种次序都要能吃 |
| **两道「有没有这一帧」的门禁** | `deterministic.length` 决定有没有 `findings(batch 0)`；`r.ok && r.findings.length` 决定空批推不推帧（`ok` 是冗余项，见台账 #214，**照抄保留**）。多一帧空 `findings` 前端就会闪一个空面板 |
| **请求体上限 64MB，且超限折成空对象** | Node 是 `parseBody(req, 64 * 1024 * 1024).catch(() => ({}))`——这个端点**不看** `LARGE_BODY_PATHS`，而且把「超限」与「解析失败」**一起吞掉**。⇒ `BodyLimitFilter` 必须**放行**这条路径（否则超限变成 413 + 标准壳），上限与折算改由 `AuditStreamController.readBody` 复刻 |
| **不读查询参数** | Node 只取 `body.asset`，与 `/audit` 的 `body.asset \|\| queryAsset` 刻意不同 ⇒ `?asset=asset-b`（无模板）仍走 body 里的默认资产并**成功** |
| **`sessionId` 不进逻辑** | 交付时它只是 Node 正则里的 `[^/]+` 占位，审核对象完全由 `body.document` 决定 ⇒ 控制器连 `@PathVariable` 都不取；golden 用 `aaa` 与 `%E4%B8%AD%E6%96%87` 两例钉「帧逐字相同」。⚠ 台账 **#297** 起新路径**没有 session 段**，这两例已从 golden 删除（49 → 41 例） |
| **模型口径** | system prompt 与 `/audit` 同一句（`GraphAudit.AUDIT_SYSTEM_PROMPT`）、同样**不传 opts**（走默认 8192 / 0.2 / 300s）。本批录制 **71 次**模型调用，Java 侧 `StubLlm` **按 prompt 全文 sha1 查表回放**（不是按序 shift，理由见下） |
| **验收口径** | 走 Phase 3 规划的「录制 + 回放」：`parity/dump-auditstream.js`（**470 行**）产 **1 份** golden——`auditstream-golden.json`。交付时 `streams` 段 **49 例** / 372KB / 381380 字节 / 1009 行，md5 `55c3ad616a237eb863c9db552f1b5d5b`；**台账 #297 删掉 8 例（6 代理 + 2 session-id）后为 41 例 / 356236 字节 / 871 行，md5 `6a6e5e68f79f90dacc5aeebec93bd5ab`**。每例比 **6 个断言面**——分发归属 / status / headers / **帧逐字** / eventTypes / `llmCalls` 集合（#297 后分发归属改由 `assertRouteGuards()` 的精确路径负例承担）。已实测换 `--work-dir` 双跑逐字节相同。复算方式见 `03-parity-testing.md` §3.24 |
| ⚠ **回放主键必须是 `promptSha1`** | `promptRecord`（行数 + 头 20 行 + 尾 5 行）**不足以区分批次**：`tree(40,26)` 切 4 批时第 2、3 批的 `lines` 都是 440、head/tail 逐字相同（差异全在中间的节点清单里），而假模型的回复是「批内发现第N批」⇒ 按 record 建索引会**串台且仍然跑绿**。golden 两个都记：record 给人看，sha1 给机器用 |
| ⚠ **调用序不是契约、帧序才是** | Node 的重试退避走 `setTimeout` 宏任务、4 个 worker 轮转（实测完成序 1、3、4、2），Java 对拍用**同步执行器**是 1、2、3、4 ⇒ 模型调用**按 sha1 排序后比集合 + 总数**；帧则**两级比对**（原序逐字 → 确有重试时把「已完成 N/M 批」计数帧摘出来分别比）。判据见台账 #216 |
| **四处大请求体按 recipe 重建** | 9 个大图用例的正文有 60KB–1.1MB，golden 只记配方（`wide` / `tree` / `chain` / `pad`），Java 侧按同名配方重建并用 `requestBodyBytes` 钉住字节数。⚠ `wide` 的边**不带** `properties` 键（Node 原文是对象字面量），`tree`/`chain`/`pad` 走 `edge()` 助手**带** `properties:{}`——键序差一个就是几百 KB 的正文全错 |
| 反向验证 | **35 处变异**（`/tmp/mut3e2.py`），**33 RED + 2 GREEN** ⇒ **零真实盲区**。覆盖面：五处文案字面量、`coverage` 两个字面量、`findings` 与 `done.summary` 的**键序**、`progress` 的 `current`/`total` 互换、小图 `batch` 号、**`warning` 相对 `merged` 的位置**、两处 `done` 计数、两道门禁、`jsErrorText` 的空串回落、`jsLength` 的数组支、汇总失败的**全角括号**、`warning` 门禁反转、`batches` 写死、system prompt、解析失败折空数组、非字符串 `asset` 折字符串、`data: ` 的空格、`\n\n` 帧尾、64MB→1MB、`Content-Type` 的空格、`Json.stringify`→`Json.write`、`readBody` 的三条折算、`BodyLimitFilter` 的放行、`iterableOf` 的抛 |
| ⚠ **2 处 GREEN 的处置 + 第九次「跑绿先怀疑夹具」** | #213（`asset` 空串判定改 trim）是**既有分叉**、#214（`onBatch` 门禁去掉 `ok()`）是**可证明等价**。另有 1 处是**预判到会是空测、先补夹具再变异**：「非字符串 `asset` 折成字符串」在夹具里没有 id 为 `"12"` 的资产时必然 GREEN（折了也查不到 ⇒ 同样零帧）⇒ 先在注册表末尾补一个带可用模板的 `"12"`，该变异**转红**。这是**第九次**撞上「跑绿先怀疑夹具」（累计 59 → **61** 处） |
| 登记的偏离与缺陷 | **#211–#216**（判据逐条写在 `03-parity-testing.md` §7.21）：**#211 是一条真实缺陷（已修）**——`deterministicAudit` 把「真值非数组」的 `nodes`/`edges` 折成空表，而 Node 是崩的（`/audit` 500、`audit-stream` 断流），Java 却返回 200 + 一份看起来正常的结果；**#212** Java 不实现 `proxyBuilderAgent`（6 例 503 → Java 404）；**#213** `resolve` 的 trim 分叉（既有，本批第一次上红灯）；**#214 / #215** 可证明等价 / 不可观测；**#216** 对拍口径（重试时计数帧的位置依赖计时） |
| 测试数 | 1412 → **1438**（core 1094→**1095** / server 318→**343**），类数 147 → **149**（+`AuditStreamEndpointTest` 19 例、+`AuditStreamControllerTest` 6 例） |

#### 遗留收口（Phase 3 之后，0 个端点 —— 把「登记但未修」的清单清零）

Phase 3 收尾之后跑了一轮遗留清单，把此前几批**登记在案但刻意没修**的问题一并收口。
**不新增端点、不改任何响应形状**（除了一条**条件性** 501 的 message 文案），
全量 `mvn -B -o test` **BUILD SUCCESS**：**149 类 / 1440 例**（core 109/1097 + server 40/343）。

| 维度 | 结果 |
| --- | --- |
| **#213 收口**（曾是唯一一条「调用方拿到**别的资产**结果」的分叉） | `AssetRegistryStore.resolve` 去掉两处 `trim`：只有 `null` / `''` 回落默认资产，其余**原样**进注册表严格查找，404 文案也保留原样空白（与 Node 的 `'图谱资产不存在：' + assetId` 逐字相同）。特征测试 `blankAssetStringDivergesFromNode` → **`blankAssetStringIsNotFoundLikeNode`**（升级为对齐看门狗），共享层另加 `OrgGraphServiceAssetTest.resolveUnknownAssetFails` 的纯空白 404 断言。**回归面**：`/deploy-progress` 不走 `resolve`（Node 侧同样直接用原串），其余十几个端点走它 ⇒ 全量 1440 例无回归 |
| **#217 新登记（已修）**：宽空白集有两套实现 | `JsonValues.isJsWhitespace` 旧实现是 `Character.isWhitespace(c) \|\| isSpaceChar(c) \|\| c == '\ufeff'`，比 ECMA-262 **多算** `U+001C`–`U+001F` ⇒ `parseInt("\u001c12", 10)` 在 V8 是 **NaN**、Java 得到 **12**（分页 `limit` 与数字查询参数因此走不同分支），`Number(...)` 同理；`trimmed` / `text` 另有一处**反向**分叉（走 `String.trim()`，会剥 C0 控制符而 JS 不剥 ⇒ `"\u0001"` 在 Node 是**真值**、Java 判成空白）。修法：三处统一到 `JS_TRIM_SPACES` **一张表**，删掉重复的私有 `trimJsWhitespace`（`parseNumericLiteral` 改用 `jsTrim`）。看门狗 +2 例，期望值先在 Node 上实跑确认 |
| **#218 新登记（已修）**：偶发 flake 的根因是**数据竞争** | `QualitySemantic.run` 按规则并发（4 线程池），而 `QualitySemanticTest.promptCarriesExplicitIndex` 的 LLM 回调把 prompt / system 收进 `HashMap` + `ArrayList` ⇒ 并发写偶发丢条目，`hasSize(4)` 时不时红（红的时候像「golden 漂了」，很容易误查生成器）。修法：`ConcurrentHashMap` + `Collections.synchronizedList`。⚠ **方法论**：被测代码里有线程池，测试的收集容器就必须按并发写来选；这类 flake 与 golden 无关，**别用「重跑一次就绿」掩盖** |
| **#219 新登记（不改 golden，改成显式标注）** | `parity/dump-golden.js` 扫的是 `data/graphs/org/custom/` 下的**散装**旧布局文件，而现在资产都住在 per-asset 子目录里 ⇒ 本机重跑得到 `documents=0 / sourceModels=0`（1311 字节），与已提交的 `documents=2 / sourceModels=2`（8493 字节）不同。**不是生成器坏了、也不是 Node 实现漂了**，是那份 golden 依赖宿主机 `data/` 的历史布局 ⇒ 归进 `ENV_DEPENDENT`，默认不参与漂移门禁。推论：**读真实 `data/` 的生成器不适合进 CI 门禁**，要进就得先给它 `--work-dir` 沙箱（其余 25 个都满足） |
| 新增**语料漂移门禁** | `parity/verify-goldens.sh`（**220 行**）：快照 → 重跑全部生成器 → 逐字节比对 → 还原（`trap … EXIT INT TERM`，异常与 Ctrl-C 也还原）。命令清单**直接从 README 的 bash 块里抽**（单一事实来源，不另维护 manifest）；26 条命令里 **22 条**参与校验、3 条只写 `/tmp`（期望值内联在 Java 常量里，自动跳过）、1 条环境相关。本机实跑 **22/22 逐字节相同**（含最慢的 `auditstream`：49s 重算，md5 仍是 `55c3ad61…`）。用法与分片建议见 `03-parity-testing.md` §3.25 |
| 条件性 501 的**文案** | `NotPorted` 拆成 `raise`（尚未移植，文案含规划批次）与 **`capability`**（端点已移植、只缺运行期能力）。`DocumentParseService.java:102` 改用后者：旧文案写「规划批次：Phase 2 批次 2D-2」，而 2D-2 早已交付 ⇒ 读起来像还没移植。**状态码与错误码不变**（501 + `ORG_GRAPH_NOT_PORTED`），只有 message 变（契约见 `02-api-contract.md` §5） |
| **离线打包出口** | `spring-boot-maven-plugin` 收进**默认激活**的 `boot-jar` profile ⇒ `mvn -o -DskipTests -DskipBootJar package` 能在纯离线环境出**普通 jar**（已实测 BUILD SUCCESS）。原因：`repackage` 这个 goal 自己要拉七个构件（`spring-boot-loader-tools` / `spring-boot-buildpack-platform` / `maven-common-artifact-filters` / `plexus-build-api` / `micrometer-observation` / `maven-shade-plugin` / `plexus-utils`），缺件时**整个 package 阶段**都失败，而 `-Dspring-boot.repackage.skip=true` **救不了**（Maven 得先解析插件才读得到参数）。**默认行为（打 fat jar）不变**。⚠ **后续更新（2026-11-11）**：那七个构件已全部进本地仓库 ⇒ `mvn -B -o -DskipTests package` **离线也能出 fat jar**（**46019817 字节 ≈ 44 MB**、`BOOT-INF/lib` **49** 个嵌套 jar、`Main-Class` 是 `JarLauncher`、`Start-Class` 是 `GraphBuilderApplication`），`-DskipBootJar` 退回成「宿主只要普通 jar」时的更快出口 |
| 编译告警 | `PartitionedAuditTest` 调 `GraphAuditGolden.array(...)` 时补 `(Object[])` 显式转换，消掉 non-varargs 告警（`array` 的形参是 `Object...`） |
| 台账**编号漂移** | 4 个 server 源文件的注释把「Java 不实现代理」写成 #211、把 trim 分叉写成 #212，与 `03-parity-testing.md` §7.21 的权威编号不一致 ⇒ 统一为 **#212 / #213**（只改注释与 `@DisplayName`，断言一行没动） |
| **反向验证**（3 处全 RED） | **A** 把 `resolve` 的 `trim` 加回去（#213 复发）⇒ `OrgGraphServiceAssetTest.resolveUnknownAssetFails` + `AuditStreamEndpointTest.blankAssetStringIsNotFoundLikeNode` 双红（实跑 27 例 / 2 类）；**B**/**C** 把 `isJsWhitespace` / `trimmed` 退回旧实现（#217 复发）⇒ `JsonValuesTest` 两条新看门狗各红一次。⚠ A 条首轮是**假 GREEN**：`-Dtest=A+B` 的 `+` 不是 surefire 分隔符（必须逗号）⇒ 零测试也 BUILD SUCCESS；判定改成**解析 `surefire-reports/*.xml`** 实证「预期的类跑了且 `tests > 0`」，否则记 `INVALID`（§7.22） |
| 文档 | `03-parity-testing.md` 补 §3.25（漂移门禁）+ §7.22（本轮台账），并把上一轮**误接在文件末尾**的 §7.21 搬回 §7.20 之后（§8 之前）；`04-integration-guide.md` §3 补 `-pl … -am` 与 `--only=` 分片说明；六份文档的计数与总行数全部回填 |

### Phase 4 — vector-qa 向量质检域（**V0–V8h 已交付**，只剩 V9 的「nginx 灰度切换 + 前端真机联调」两步）

Phase 3 收尾之后，宿主决定把原本列在「明确不移植」里的**向量质检域**也移植过来。
完整方案、工作量评估（**≈44 人日**）与批次计划（**V0–V9**）单独成文：
[`05-vector-qa-migration-plan.md`](05-vector-qa-migration-plan.md)；
契约冻结清单落在 [`02-api-contract.md`](02-api-contract.md) **§7**。这里只记总纲差异：

> ⚠ **本节所有计数口径都是「迁移工作区」的**（那边没有前端同源托管与内置模板库，却还带着后来被删掉的
> 离线信封测试类）：下文出现的「`@Bean` 总数仍 **19**」「**19 → 20**」「**20 → 26**」
> 「Bean 覆盖点 **17 → 18 → 24 → 25**」「**183 类 / 2009 例**」等数字**不要照搬到本仓**。
> **本仓合入 Phase 4 之后的实测值**：`GraphBuilderServerConfiguration` 的 `@Bean` 是 **20 → 28**
> （Phase 4 净增 8 个）、`04-integration-guide.md` §4 的 Bean 覆盖点表是 **18 行 → 27 行**、
> 全量测试是 **188 类 / 2010 例**（core **131** 类 / **1353** + server **57** 类 / **657**，
> `mvn -B -o clean test` **BUILD SUCCESS**、0 失败）；⚠ **上游同步轮 4 之后为 189 类 / 2031 例**
> （core **134** 主类 / **132** 测试类 / **1374** + server **83** / **57** / **657**，2026-11-16 实测）。

| 维度 | 与 Phase 1–3 的不同 |
| --- | --- |
| 规模 | Node **3079 行**（`routes/vector-qa.js` 998 + `tools/vector-qa/*` 2081 / 7 文件）⇒ Java 预计 ~~≈8800 行 / ≈30 个类~~ → ~~≈13000~~ → ~~≈13200 行 / ≈33 个类~~ → **实测 17098 行 / 53 个类 ≈ 5.6×**（**V8h 之后已全部落地**：core **31 个类 / 11405 行** = `core/vectorqa/` **28** 类 **11022** 行 + `core/text/JsUtf8` 123 + `core/json/JsNumberNode` 142 + `core/json/JsObjectKeys` 118；server **22 个类 / 5693 行** = V2b 的 **6** 个 **716** 行（`WorkbookReader` SPI 42 + `PoiWorkbookReader` 92 + `SheetJsCell` 219 + `SheetJsRange` 150 + `SheetJsGrid` 172 + `WorkbookReaderConfiguration` 41）+ V6 的 **3** 个 **705** 行（`VectorQaWorkerLauncher` SPI **148** + `ForkedJvmVectorQaWorker` **418** + `InProcessVectorQaWorker` **139**，⚠ 三个都被 V7 各扩了一点、`InProcessVectorQaWorker` 又被 **V8** 修 `alive()` 竞态时 +8 行注释、`ForkedJvmVectorQaWorker` 又被 **V8b** +2 行注释）+ **V7 的 11 个 3754 行**（⚠ **V8d 之后这一组是 12 个 3867 行**：`VectorQaController` 104 → **119**（V8c）→ **124**（V8d 抽出 `urlOf`），并新增 `VectorQaOptionsFilter` **108**；⚠ **V8e 之后是 13 个 4061 行**：`VectorQaController` **124 → 139**、`VectorQaLogSink` **60 → 84**，并新增 `ContentTypeWriter` **155**；⚠ **V8g 之后是 13 个 4149 行**：`VectorQaJobRegistry` **1202 → 1265 → 1280**（`cancelAllInFlight()` 的逐 job 认领 + `releaseClaims`）、`VectorQaMaintenance` **178 → 188**（两处「天然幂等」的假 javadoc 据实纠正），**类数不变**；⚠ **V8h 之后是 13 个 4272 行**：`VectorQaMaintenance` **188 → 296**（「**关停轮次闩**」= `roundLock` + `roundLatch` + `enterRound()` / `exitRound()` + 上界常量 `ROUND_JOIN_MILLIS` ≈ **11 s**）、`VectorQaLogSink` **84 → 99**（据实补上「换了 SLF4J 也**不**保证接收方那一刻还活着」那条边界），**类数不变**、`VectorQaJobRegistry` **一行未改**）；⚠ **V8 是纯验证批**，主代码只 +16 行注释（另一处是 core 的 `VectorQaDetailRows` **169 → 177**）；⚠ **V8b 又 +168 行**（`VectorQaJobRegistry` 加 `cancelAllInFlight()` **1135 → 1202**、`VectorQaMaintenance` 装 shutdown hook **86 → 178**、`ForkedJvmVectorQaWorker` **416 → 418**、core 的 `VectorQaWorkerMain` +1 行注释）⇒ 上面每个合计数都是 **V8h 之后**的实测值（`716 + 705 + 4272 = 5693`、`11405 + 5693 = 17098` 都真加过一遍）；⚠ **V8c 又 +15 行**（只动 `VectorQaController` **104 → 119**：方法级 `@RequestMapping` 从绝对前缀改成相对路径 `{"", "/**"}` + 15 行「两级注解是拼接不是覆盖」的警示注释）⇒ 每个合计数都已按 **V8c 之后**回填；⚠ **V8d 又 +136 行**（新增 `server/web/VectorQaOptionsFilter` **108**、`VectorQaController` **119 → 124**、`GraphBuilderServerConfiguration` **+23** = 第 **27** 个 `@Bean` 的 javadoc + 注解与方法 + import）；⚠ **V8e 又 +211 行**（新增 `server/web/ContentTypeWriter` **155**、`VectorQaController` **124 → 139**、`VectorQaLogSink` **60 → 84**；⚠ 另有两处**不计入 vector-qa**的 org-graph 侧改动：`AuditStreamController` **135 → 143** 与 `GraphBuilderToolsController` **+9** 纯 javadoc）⇒ 每个合计数都已按 **V8e 之后**回填；⚠ **V8f 又 +73 行**（`VectorQaJobRegistry` **1202 → 1265**、`VectorQaMaintenance` **178 → 188**，**零新类 / 零新 `@Bean` / 零改 `pom.xml`**）⇒ 每个合计数都已按 **V8f 之后**回填；⚠ **V8g 又 +15 行**（只动 `VectorQaJobRegistry` **1265 → 1280**：把「认领 + 取消」并进**同一次持锁**，让取消对 `pumpRuns()` 原子，**零新类 / 零新 `@Bean` / 零改 `pom.xml`**）⇒ 每个合计数都已按 **V8g 之后**回填；⚠ **V8h 又 +123 行**（`VectorQaMaintenance` **188 → 296**、`VectorQaLogSink` **84 → 99**，**零新类 / 零新 `@Bean` / 零改 `pom.xml`**）⇒ 每个合计数都已按 **V8h 之后**回填；⚠ V3b-4 与 V4 两轮都**漏改了这一行**（一直停在 V3b-3 之后的「21 个类 / 6860 行」）⇒ V5 起据实补上、**V7 收尾时按 `wc -l` 据实改成实测值**；⚠ 原计划「≈33 个类」少了 **18** 个——多出来的全是原计划里没有的类（`05` §4.2 逐个写了为什么必须单独成类）；**19 个端点**（`/api/vector-qa/**`，与 `/api/org-graph/*` 的 52 个分开计数 ⇒ **V7 之后全工程 71 个**） |
| 前端 | **不移植**（`web/src/pages/VectorQa/*` + `web/src/api/vectorQa.ts`，2279 行 / **39 个 interface**）⇒ 第一约束是**契约冻结**，验收标准里含「前端一行不改跑通全流程」 |
| 新增依赖 | **零**。POI 已在工程里（`<optional>`，宿主已确认引入），`spawn` → `ProcessBuilder`，`crypto` → `SecureRandom` + `MessageDigest` |
| 复用的既有件 | `core/embedding/EmbeddingService` 的三个方法签名与 `embed.js` 的调用**逐一对上**；`SheetJsFormat`（SSF）、`JsNumbers`、`UriEncoding`、`JsonValues`、`ErrorCodes`（413 / 坏 JSON 两个码已存在）；`PoiXlsxTextExtractor.Grid` 提成共用件 |
| 新架构面 | **计算子进程**：Node 用 `spawn` 拉 `worker.js`（清空 8 个模型 Key、IPC 报进度、SIGTERM→5s→SIGKILL、父死子亡）⇒ Java **fork 一个 JVM** 跑 `VectorQaWorkerMain`，fat jar 场景走 `PropertiesLauncher`（已拍板，`05` §0 D1/OQ-1）。**父死子亡也已拍板（2026-11-11）**：worker 启动时抓住父 `pid` + `startInstant`，之后每 **1 s** 轮询 `ProcessHandle.of(ppid)`，为空 / `!isAlive()` / `startInstant` 变了（PID 被复用）即 `System.exit(2)`（退出码对齐 Node 的 `disconnect`）；父进程侧保留 `addShutdownHook` → SIGTERM → 5 s → SIGKILL 双保险（`05` §5 D1）⇒ **Phase 4 无未决项** |
| 数值红线 | **20 条**（`05` §6）：f32 小端、归一化必须 float64 且累加序不变、余弦每次夹取、numpy 口径分位数、`Float64Array.sort` vs `Arrays.sort` 的 `-0.0`/NaN、`round4`、`EXACT_PAIR_LIMIT=30M` 的近似降级分支、CSV 的 BOM+CRLF、矩阵生成的三值条件。**V5 之后的落地进度**（⚠ **V5 的 `embed.js` 同样不新增也不关闭任何红线**——那 20 条里**没有一条**讲分段 / `segmentHash` / 断点续跑 / 维度守卫 / 缓存抽检，五条口径全靠 **E 段 79 例**语料自证；⚠ V4 的 `evaluate.js` 也不新增不关闭任何红线——它复用 V3b-5 已钉住的 `BY_ID_COLUMNS` 与 `toCsv`，J 段只给第 **5** 条另钉了一处旁证：`rejectionSweep` 的得分全被过滤掉时**早退成空表**；⚠ V3b-3 的 `buildPairs` 家族**不新增红线**，只是给第 **5** / **6** / **18** 条各加了一处钉子：`Float64Array.sort` 的数值序由本批**新提成的公共 API** `VectorQaMaths.sortValues(double[])` 承接（`interVals` 与 `_sort` 的两级排序键都走它，`describeValues` 改为委托）、`lowMarginMax` 是 `summary` 里**唯一**过 `round4` 的量而 `wrongRatePct` / `lowMarginPct` **原样回显**、两条归一化缺省是 `pairWrongRatePct` **50**（区间 `[1, 100]`）/ `pairLowMarginPct` **5**（⚠ 区间是 `[0, 50]` 而非 `[0, 100]`），三条都由 H 段 95 例钉住）：✅ 已钉死 **9 条**（1–7 / **8** / 9：2–5、7、9 由 V3a 的 F 段 55 例钉住，**6 的 NaN 次序与 9 的 `nearestCombos` 枚举由 V3b-1 的 G0 段 159 例补齐**，**8 的近似分支本体由 V3b-4 的 G 段 32 例真跑关闭**——生成器把 `checks.js` 复制一份、只把 `EXACT_PAIR_LIMIT` 换成 3 后 require 副本，Java 侧走 `runChecks` 的五参重载 ⇒ `05` §12 的 **R3 翻 ✅**、20 条红线里再没有开着的 R 项）、✅ V1a 已落地 **4 条**（13–16 存储面）、✅ V3b-1 另落地 **1 条**（**18 参数归一**：`intIn` / `numIn` / `pick` 三者的相反口径 + 五条错误的顺序与互斥）、✅ **V6 落地最后 1 条**（**12 相似度矩阵**：写盘格式那一半已由 V3b-4 落地——BOM 只一次 / 行尾恒 CRLF / 前两行表头**各两个**前导逗号 / `toFixed(6)` / 写 `.tmp` 再改名；剩下的**生成条件三值逻辑** `existsSync(matrix) \|\| excluded.size ? null : matrix` ⚠ **不在** `routes/vector-qa.js` 的 run handler 里（此前六处文档一直这么写），而在 **`worker.js:59`** ⇒ 由 V6 的 **M5 三例**关闭，**20 条红线到此全部落地**，只剩 17 / 19 / 20 三条属 V7 的端点面）、✅ **V3b-5 落地 2 条**（**10 CSV 导出** + **11 明细列**：`toCsv` 的 BOM 只一次 / 行尾恒 CRLF（最后一行也有）与 `DETAIL_COLUMNS` 的 **11 张表 / 101 列**逐列钉住，K 段 **30 例** + **7 条**机械抽取串；⚠ 六处文档长期写的「十张」是把 `BY_ID_COLUMNS` 的 **10 列**混成了表数，台账 **#254**）、⬜ 未开工 **3 条**（17 / 19 / 20 属 V7） |
| 灰度 | ⚠ **与 org-graph 不同**：`/api/vector-qa/` 必须**整条前缀一次切、禁止与 Node 双跑**——`GET /tasks` 每次都惰性清理过期任务，而「是否正在忙」只认本进程的作业表 ⇒ 双跑时一方会删掉另一方**正在跑**的任务目录（已拍板接受，`05` §0 C1、§10.2） |
| 副本数 | **单副本**（已拍板，`05` §0 OQ-2）：队列、`position`、`deleting`、子进程句柄全在进程内存，不做队列外置 |
| 对拍 | 十四段 ~~≈470~~ → ~~≈964~~ → ~~≈1036~~ → **实测 1145 例** golden（**已交付 1145 例**：A 89 + B 40 + C 109 + D 113 + F 55 + **G0 159** + **I 57** + **H 95** + **G 32** + **K 30** + **J 53** + **E 79** + **M 52** + **L 182**，⚠ 分**三份**产物：core 923 / workbook 40 / **routes 182**）+ **≥60 处**反向验证（**已累计 1067 处 ⇒ 这条验收线提前达标**，其中数值面 46 处 + 分段向量化面 118 处 + 计算子进程面 130 处 + 路由面 92 处 + **关停面 17 处** + **注册路径面 4 处** + **Servlet 派发面 8 处** + **wire 面 9 处** + **关停日志面 3 处** + **关停双路径的并发面 6 处** ≫ 原定的 ≥25 处）；向量语料用**自造 LCG**（不用 `Math.random`），embedding 用脚本化假客户端；⚠ 原计划「子进程不进 golden（另做真 fork 冒烟）」**在 V6 被推翻了一半**：M 段那 **52 例**拍的正是「**进程内**一次完整运行」（靠 `Options` 的四个接缝把 `process.pid` / `process.send` / `writeJsonAtomic` / `Date.now()` 钉住），而**真 fork 冒烟四种形态另行实测**（fat jar + `PropertiesLauncher` + 清空环境 / exploded classes / SIGTERM / 父死子亡），见 `05-vector-qa-migration-plan.md` §12 的 OQ-1 与 R2 |
| 测试数 | 预计 ~~1561 → ≈1835 例~~、~~162 → ≈186 类~~ → **V7 + V8 + V8b + V8c + V8d + V8e + V8f + V8g + V8h 之后实测 2009 例 / 183 类，双双超出原估上沿**（V1a + V1b + V2a + V2b + V3a + V3b-1 + V3b-2 + V3b-3 + V3b-4 + V3b-5 + V4 + V5 + V6 + **V7 + V8 + V8b + V8c + V8d + V8e + V8f + V8g + V8h** 已落地 **2009 例 / 183 类**：core **133** 类 **1399** 例 + server **50** 类 **610** 例；V3b-2 净增 **1 类 / 13 例**、V3b-3 净增 **1 类 / 19 例**、V3b-4 净增 **1 类 / 20 例**、V3b-5 净增 **1 类 / 21 例**、V4 净增 **1 个主类 + 1 个测试类 / 27 例**、V5 净增 **4 个主类 + 1 个测试类 / 6 例**、**V6 净增 2 个 core 主类 + 3 个 server 主类 + 2 个测试类 / 18 例**（core 10 + server 8）——⚠ **V6 是第二次一个批次同时动 core 与 server**（上一次是 V2b）、**V7 净增 1 个 core 主类 + 11 个 server 主类 + 3 个测试类 / 205 例**（core 8 + server **197** = `VectorQaRoutesEndpointTest` **186** + `VectorQaControllerTest` **7** + `VectorQaWorkerLauncherTest` 8 → **10** + `ServerConfigurationWiringTest` 3 → **5**）——⚠ **V7 是净增例数最多的一批**（占 Phase 4 全部语料的 **18%**），也是**第一次 server 侧的例数超过 core 侧的单批增量**；**V8 是纯验证批：零新增主代码、零语料改动**（三份 golden 的 md5 **逐字未变**），只补 **7 条 Java-only 断言**（`1961 → 1968` 例、测试类仍 **178** 个）；**V8b 净增 1 个测试类 / 9 例**（`VectorQaMaintenanceTest`，另给 `ServerConfigurationWiringTest` 补 2 条断言、例数不变）⇒ `1968 → 1977` 例 / `178 → 179` 类；**V8c 净增 1 个测试类 / 6 例**（`VectorQaControllerMappingTest`，**Java-only**、钉 Spring 的注册路径）⇒ `1977 → 1983` 例 / `179 → 180` 类；**V8d 净增 1 个测试类 / 9 例**（`VectorQaOptionsFilterTest`，**Java-only**、钉 Servlet 派发面）⇒ `1983 → 1992` 例 / `180 → 181` 类；**V8e 净增 2 个测试类 / 13 例**（`ContentTypeWriterTest` **9 例** + `VectorQaLogSinkTest` **4 例**，都 **Java-only**、钉 wire 面与关停日志面，另给 `ServerConfigurationWiringTest` 补 1 条断言、例数不变）⇒ `1992 → 2005` 例 / `181 → 183` 类；**V8f 净增 0 个测试类 / 2 例**（给 `VectorQaMaintenanceTest` 补两颗**并发交错**的钉子，钉「关停双路径的互斥」）⇒ `2005 → 2007` 例 / 类数仍 **183**；**V8g 净增 0 个测试类 / 1 例**（给 `VectorQaMaintenanceTest` 补一颗钉「取消对 `pumpRuns()` **原子**」的钉子，用 `signalDelayMillis` 把那个几微秒的窗口放大成必然命中）⇒ `2007 → 2008` 例 / 类数仍 **183**；**V8h 净增 0 个测试类 / 1 例**（给它再补一颗钉「**后到那条关停路径返回时那行日志已经写完**」的钉子，用 `logDelayMillis` 把「写日志」这个动作推迟到 `stop()` 返回之后）⇒ `2008 → 2009` 例 / 类数仍 **183**+ 抽 **1 个包内 seam**（`VectorQaDetailRows.jsonValue` 从 `private static` 放宽到**包内可见**，纪律同 V6 的 `tryParse` / `parentRefOf`）+ **1 处根因修**（`InProcessVectorQaWorker.alive()` 的**竞态**，V6 就带着、被 V8 的「**假 RED**」暴露），见 `03-parity-testing.md` §3.39 与台账 **#270 / #271**）。⚠ **V4 与 V5 的「1738 例」是同数不同构**：V4 那 1738 = core 1374 + server **364**（`server.parity.NodeParityTest` 在真实 `data/` 上贡献 **6** 组双跑对拍），V5 这 1738 = core **1380** + server **358**——那 6 例现在**整类自跳过**，因为它 `@BeforeAll` 里的 `Assumptions.assumeTrue(resolveDataDir() != null)` 找的是**工作区外**的 `/lqh/code/graph-builder/data`，那个目录已不存在（⇒ `mvn -B -o test` **不再需要** `-Dgraphbuilder.parity.dataDir` override；`Skipped` 计数仍是 0，JUnit 5 把「容器级 assumption 失败」记成**没跑**而不是**跳过**））；`verify-goldens.sh` 参与校验 **22 → 23** 条（✅ V1a 已到 23，V1b / V2a / V2b / V3a / V3b-1 / V3b-2 / V3b-3 / V3b-4 / V3b-5 / **V4** 都不新增生成器——V2b 只是让 `vectorqa` 那**一条**命令多写一份 `--server-out`，V3a / V3b-1 / V3b-2 / V3b-3 / V3b-4 / V3b-5 / V4 / V5 / **V6** 只是让同一份 `--core-out` 多写 `maths`、`equivalence` / `runparams` / `ranking`、`textchecks`、`pairs`、`checks`、`csvexport`、`evaluate`、`embed` 与 **`worker`**（F / G0 / I / H / G / K / J / E / **M** 九批的段）；门禁 md5 已更新为 `5f80e76f7b56b82921fd5d0ed1edbae2`，**923 例 / 1743187 字节**，server 那份仍 **40 例 / 28940 字节**；⚠ **V7 起 `verify-goldens.sh` 一次跑写三份**——README 的 bash 块里加了 `--routes-out=`，**脚本本身一行没改**（它是从 README 那个块里抽命令的），第三份 `vectorqa-routes-golden.json` **182 例 / 471825 字节**、md5 `b70b488032ccd063d1d799c7241624e6`，参与校验仍是 **23** 条） |
| 进度 | **V0 已交付**（契约冻结：`02-api-contract.md` §7、`01-module-mapping.md` 两行 ➖→⬜、39 个 interface 逐条核对）；**V1a 已交付**（`core/vectorqa/` 存储层 4 个类 + A 段 89 例 golden + 6 个测试类 43 例 + 反向验证 14/14 RED，见 §7 与 `03-parity-testing.md` §3.26）；**V1b 已交付**（`texts.js` 315 行 → `VectorQaSheet` / `VectorQaConfig` / `VectorQaTexts` 三个类共 1164 行 + D 段 113 例 golden + 2 个测试类 21 例 + 反向验证 **24/24 RED**，见 §7 与 `03-parity-testing.md` §3.27）；**V2a 已交付**（`workbook.js` 的 CSV 通道 + 两个纯函数 → `VectorQaWorkbook` / `VectorQaCsv` / `VectorQaTextFormatException` / `core/text/JsUtf8` 四个新类共 881 行 + C 段 109 例 golden（`csv` 87 / `workbook` 22）+ 2 个测试类 30 例 + 反向验证 **46/46 RED**，见 §7 与 `03-parity-testing.md` §3.28）；**V2b 已交付**（`workbook.js` 的 **xlsx 通道**：`server/spi/WorkbookReader` + `PoiWorkbookReader` + 从 `PoiXlsxTextExtractor` 提出的 `SheetJsCell` / `SheetJsRange` / `SheetJsGrid` 三件，外加 core 的 `VectorQaBinaryFormats`（`firstbyte` 的 **buffer** 支，200 行）与 `Json.jsNumber` + `JsNumberNode`（JS 数字字面量节点，142 行）；B 段 **40 例** golden 0 diff（server 专用那份，**core 的 311 例逐字节未变**）+ 3 个测试类 27 例 + 反向验证 **25 RED + 1 等价证明 / 26**，见 §7 与 `03-parity-testing.md` §3.29；新登记 **#229–#233**）；**V3a 已交付**（`checks.js` 1061 行里的**数值核** ≈110 行 → `core/vectorqa/VectorQaMaths`（**384 行**：`cosineToRows` / `cosineOfRows` / `normalizeVector` / `quantile` / `describeSorted` / `describeValues` / `makeFineHistogram` / `histogramIndex` / `round4` 九个纯函数 + `EXACT_PAIR_LIMIT` / `HIST_BIN` / `HIST_BINS` / `FINE_BINS` / `FINE_SCALE` 五个常量 + `Stats` / `FineHistogram` 两个值类型）+ `VectorQaDataset`（**188 行**，`buildDataset`）；F 段 **55 例** golden 0 diff（生成器 1730 → **2183** 行，core golden **366 例 / 186004 字节**，md5 `b7c384daf74fcb0955aa2c55e781773d`，**A/C/D 三段 311 例逐字未变**、**server 那份 40 例 `cmp` 逐字节相同**）+ 夹具 `VectorQaGolden` 740 → **1147** 行（机械抽取串 **19 → 32** 条）+ 2 个测试类 **45** 个方法（含 **14 个 Java-only 断言**）+ 反向验证 **45 RED + 1 等价证明 / 46**，见 §7 与 `03-parity-testing.md` §3.30；新登记 **#234–#236**，新立**生成器纪律 12**；⚠ **零新增依赖 · 纯 core · 宿主无需注册任何 SPI/Bean**）；**V3b-1 已交付**（`checks.js` 里**「不碰数据集」的前置纯函数** ≈180 行 → `core/vectorqa/VectorQaEquivalence`（**370 行**：`equivalenceIndex` / `groupOf` / `parseEquivalenceText` + `Parsed` / `suggestEquivalenceByName`（**两个重载**）+ `Group` / `Suggestion`）、`VectorQaRunParams`（**327 行**：`normalizeRunParams` + `RunParams`（15 字段）/ `Result` + `splittableColumns` + `PARAM_KEYS` + 五条 `ERROR_*` 文案 + 私有的 `intIn` / `numIn` / `pick`）、`VectorQaChecks`（**363 行**：`AGGREGATES` / `STATUS_LABELS` + 四个 `STATUS_*` + `nearestCombos` + `Combo` / `rankIds` + `Scored` / `Ranked` / `judge` + `Verdict` / `topList` + `TopEntry`，⚠ `runChecks` 那半边留 V3b-4）；**G0 段 159 例** golden 0 diff（`equivalence` 55 / `runparams` 56 / `ranking` 48；生成器 2183 → **2766** 行，core golden **525 例 / 322168 字节**，md5 `14dda6ef7c686920f232a1fe731225bc`，**既有 523 例逐字未变**已用子对象比对实证、**server 那份 40 例 `cmp` 逐字节相同**）+ 夹具 `VectorQaGolden` 1147 → **1644** 行（机械抽取串 **32 → 45** 条）+ 3 个测试类 **32** 个方法（含 **17 个 Java-only 断言**）+ 反向验证 **90 RED + 3 等价证明 / 93**，见 §7 与 `03-parity-testing.md` §3.31；新登记 **#237–#244**，新立**反向验证纪律 3**；⚠ **零新增依赖 · 纯 core · 宿主无需注册任何 SPI/Bean**，唯一的跨面改动是 `JsonValues.isJsWhitespace` 改 `public`）；**V3b-2 已交付**（`checks.js` 里**最小的一个函数** `textChecks`（`:900–:976`）+ `:27` 的 `PLACEHOLDER_RE`，合计 **≈78 行 Node** → `core/vectorqa/VectorQaTextChecks`（**420 行**：`textChecks` + `Result` / `Summary` / `MissingRow` / `MissingCount` / `ThinRow` / `ThinSummary` / `PlaceholderRow` / `PlaceholderSummary` 八个 record + `shortLabel` + `REASON_*` / `LABEL_*` 七个文案常量）**≈6.9×**，外加一个**共享工具类** `core/json/JsObjectKeys`（**118 行**，JS 的 `OrdinaryOwnPropertyKeys` 枚举序：整数样键提前 + 数值升序 + 去重；⚠ 它**不属于 vector-qa**，第一个非 vector-qa 的调用方应当直接复用）；**I 段 57 例** golden 0 diff（生成器 2766 → **3342** 行，core golden **582 例 / 468743 字节**，md5 `6580f4fba0b1d5ea3e1fc21411671cb8`，**既有 525 例逐字未变**已用子对象比对实证、**server 那份 40 例 `cmp` 逐字节相同**）+ 夹具 `VectorQaGolden` 1644 → **1769** 行（机械抽取串 **45 → 47** 条）+ 1 个测试类 **13** 个方法（含 **8 个 Java-only 断言**）+ 反向验证 **56 RED + 1 等价证明 / 57**，见 §7 与 `03-parity-testing.md` §3.32；新登记 **#245–#248**，新立**生成器纪律 13**（编码后的产物必须递归断言「没有 `undefined`」，因为 `JSON.stringify` 会**静默丢键**）；⚠ **零新增依赖 · 纯 core · 宿主无需注册任何 SPI/Bean**，`@Bean` 总数仍 **19**、Bean 覆盖点仍 **17**、无条件 501 仍 **0**）；**V3b-3 已交付**（`checks.js` 里的**易混淆 ID 对与判定汇总** ≈237 行 Node（`buildPairs`（`:669–:806`）/ `summarizeJudged`（`:809`）/ `byIdAccuracy`（`:831`）/ `idTierOf`（`:853`）/ `idTierLabel`（`:860`）/ `idHealth`（`:868`）/ `wrongByRank`（`:890`）七个函数 + `:29–:47` 的九组常量）→ `core/vectorqa/VectorQaPairs`（**1399 行**：七个函数 + `TIERS` / `TIER_LABELS` / `DIAGNOSES` / `EVIDENCE_TYPES` / `EVIDENCE_LABELS` / `MAX_EVIDENCE` / `SHARED_TEXT_MIN_IDS` / `ID_TIERS` / `MAX_CONFUSED_WITH` 九个常量面 + `LooRow` / `SharedText` / `Evidence` / `Conflict` / `PairSide` / `PairRow` / `PairsSummary` / `Pairs` / `JudgedSummary` / `WrongByRank` / `IdAccuracy` / `ConfusedWith` / `IdHealthRow` / `IdTiers` / `IdHealth` / `Diagnosis` 十六个 record（另加六个私有件与四个比较器）+ `Judged` / `Identified` 两个鸭子类型接口）**≈5.9×**；**H 段 95 例** golden 0 diff（constants **4** / `summarizeJudged` **8** / `wrongByRank` **4** / `byIdAccuracy` **11** / `idTierOf` **3** / `idTierLabel` **3** / `idHealth` **13** / `buildPairs` **49**，含 **2 条 throws** 用例看守 #249 的隐式前置条件；生成器 3342 → **4272** 行、**十七个顶层段**，core golden **677 例 / 654185 字节**，md5 `dbc81c54d620ea9c70ea0a9d5e3b4379`，**既有 582 例逐字未变**已用子对象比对实证（`existing pairs changed: 0 of 86`）、**server 那份 40 例 `cmp` 逐字节相同**、三跑 `h5` / `h6` / `h7` 确定性已证）+ 夹具 `VectorQaGolden` 1769 → **2137** 行（机械抽取串 core **47 → 63** 条、全工程 **79** 条）+ 1 个测试类 `VectorQaPairsTest`（**756 行 / 19 个方法**，含 **11 个 Java-only 断言**）+ 反向验证 **96 处 → 92 RED + 4 条可证明等价（ⓒ）**（第一轮 83 RED + 13 GREEN，其中 **9 处是夹具缺口**、补 9 例语料后全部转红，**4 处给了「按产物证明」的判据**）；⚠ 本批抓出一条**真实移植缺陷 #250**（`ConflictTally` 构造器把 `count` 初始化成 **1** 而循环里又无条件 `tally.count++` ⇒ 冲突列每种组合整体多 1；Node 是 `{count: 0}` 后 `c.count++`；**保序缺陷、只有逐字全比才抓得住**），另新登记 **#249**（`bestOtherId` 非空时 `bestOtherKinds` 必须非 null，否则 Node 抛 `TypeError`、Java 必须**同样抛 NPE**）与 **#251**（九处夹具缺口）；见 §7 与 `03-parity-testing.md` §3.33；⚠ **零新增依赖 · 纯 core · 宿主无需注册任何 SPI/Bean**，唯一的跨面改动是把 `describeValues` 的排序核提成**公共** `VectorQaMaths.sortValues(double[])`（384 → **399 行**，V3b-4 的 `interVals` 要用））；**V3b-4 已交付**（`checks.js` 的**库内质检主体** ≈300 行 Node（`runChecks`（`:371–:658`，**288 行**）/ `openMatrixWriter`（`:347–:361`，**模块私有**）/ `SEVERITIES` 与 `SEVERITY_LABELS`（`:47–:48`））→ `core/vectorqa/VectorQaChecks`（363 → **1390 行**：`runChecks` 的**三个重载**（两参 / 四参 / **五参带 `exactPairLimit`**，第五参是近似分支的对拍缝、生产路径恒传 30M）+ **21 个 record**（`Summary` 八键 / `Details` 十一张表 / `NearestRow` 13 键 / `LooColumn` 17 键 / `OutlierRow` 14 键…）+ 四个常量面 + `jsCompare` / `isTruthy` / `orEmpty` / `countTrue` / `nullableNumber` 五个 JS 语义件）+ 两个新类 `VectorQaMatrixWriter`（**157 行**：`row` / `close` / `abort` + `.tmp`→改名原子落盘）与 `VectorQaCsvExport`（**45 行**，本批只装 `csvCell`），合计 **1229 行新写主代码**、**≈4.1×**；**G 段 32 例** golden 0 diff（常量面 1 / `openMatrixWriter` 6 / 全量产物 5 / `pick` 17 / `keys` 1 / 自定义 2；生成器 4272 → **4719 行**、**十八个顶层段**，core golden **677 → 709 例 / 855123 字节**，md5 `029ce51d5ede617a50ed8a6904065a14`，**既有 704 例逐字未变**已用子对象比对实证（`changed 0 / added 5`）、67 个机械抽取串一个未变、**server 那份 40 例 `cmp` 逐字节相同**）+ 夹具 `VectorQaGolden` 2137 → **2469 行**（机械抽取串 core **63 → 67** 条、全工程 **79 → 83** 条）+ 1 个测试类 `VectorQaChecksRunTest`（**564 行 / 20 个方法**，含 **13 个 Java-only 断言**）+ 1 个投影解析器 `JsonPaths`（**72 行**）+ 反向验证 **74 处 → 70 RED + 4 条可证明等价（ⓒ）**（第一轮 61 RED + 13 GREEN：**4 条 ⓒ**、**1 条编码盲区**（`rate` 的零除保护——`JSON.stringify(NaN)` 与 `Json.jsNumber(NaN)` 都折成 `null` ⇒ 改由 Java-only 断言钉）、**8 条夹具缺口**补 5 例语料后全部转红）；⚠ **红线第 8 条与 `05` §12 R3 到此关闭**；⚠ 抓出**真实移植缺陷 #252**（矩阵前两行表头写了**三个**前导逗号，Node 的 `['', '', …].join(',')` 只有**两个**；Java 侧先红、golden 是对的）；见 §7 与 `03-parity-testing.md` §3.34；⚠ **零新增依赖 · 纯 core · 宿主无需注册任何 SPI/Bean**，唯一的跨面改动是复用 V3b-3 提成的 `VectorQaMaths.sortValues(double[])` 排 `interVals`）；**V3b-5 已交付**（`checks.js` 的 **CSV 导出面**，**只有 52 行 Node**（`:975–:1026`）→ `core/vectorqa/VectorQaCsvExport` 45 → **668 行**（**新写 623**，**≈12.0×**——本工程**分母有意义**的批次里最高，因为这一面**全是契约、没有一行是算法**）：`Column` record（`get` / `plain` **恰有一个非空** = Node 的 `c.length > 2`）+ `BY_ID_COLUMNS` **10 列** + 11 个具名列常量 + `DETAIL_COLUMNS`（**11 张表 / 101 列**，`LinkedHashMap` 保键序）+ `detailColumns` / `detailCsv` / `toCsv` + 私有 `lift`（承接 `looById` 的 `...BY_ID_COLUMNS` **展开**，`evaluate.js:167` 的 `oosById` 也 `concat` 它 ⇒ **V4 直接复用**）+ `pct` / `directionText` / `conflictText` / `evidenceText` / `jsString` / `csvCell(Object)`；**K 段 30 例** golden 0 diff（列定义面 5 / `pct` 1 / `directionText` 2 / `conflictText` 2 / `evidenceText` 2 / `toCsv` 3 / **十一张明细表 15**；生成器 4719 → **5118 行**、**十九个顶层段**，core golden **709 → 739 例 / 950116 字节**，md5 `41c71c3d0793e9a458e24a5b4c9fac50`，**既有 709 例逐字未变**已用子对象比对实证（既有顶层键里只有 `caseCounts` 变了、新增顶层键 = **7 个 `*Source`** + `csvexport`）、67 个既有机械抽取串一个未变、**server 那份 40 例 `cmp` 逐字节相同**）+ 夹具 `VectorQaGolden` 2469 → **2566 行**（机械抽取串 core **67 → 74** 条、全工程 **83 → 90** 条）+ 1 个测试类 `VectorQaCsvExportTest`（**746 行 / 21 个方法** = 13 个分组 + **8 个 Java-only 断言**）+ 反向验证 **89 处 → 86 RED + 3 条可证明等价（ⓒ）**（结论见 `03-parity-testing.md` §3.35、台账 **#256**）；⚠ **红线第 10 / 11 条双双翻 ✅**；⚠ 抓出**六处文档的「十张」错误**（真实是 **11 张**，根因是 `BY_ID_COLUMNS` 的 **10 列**被混成表数，台账 **#254**）、新立**生成器纪律 14**（CSV 面的值必须编成 `[类型标签, 字面量]` 二元组，否则 `undefined` / `null` / `''` / `0` / `'0'` / `-0` / `NaN` 会撞车，**#255**）、并给出 `pct` 在 CSV 路径上**冗余**的等价证明（**#256**）；见 §7 与 `03-parity-testing.md` §3.35；⚠ **零新增依赖 · 零新类 · 第六次连续纯 core · 宿主无需注册任何 SPI/Bean**；⚠ **`checks.js` 到此整文件清零**）；**V4 已交付**（`evaluate.js` 的 **161 行代码**（整文件 **172 行**）→ 新增 **1 个主类** `core/vectorqa/VectorQaEvaluate`（**1013 行**、**≈6.3×**）：`parseTestset` / `runEvaluate` / `rejectionSweep` 三个函数 + evaluate 自己那张 `DETAIL_COLUMNS`（**3 张表 / 35 列**：oos 15 / oosById 11 / oosReject 9）+ 十个 record 与 `Rejectable` 一个接口 + **J 段 53 例** golden（表面与常量 5 / `parseTestset` 18 / `runEvaluate` 17 / `rejectionSweep` 9 / CSV 导出与列定义 4，含 **2 条 throws**；生成器 5118 → **5989 行**、**二十个顶层段**，core golden **739 → 792 例 / 1217853 字节**，md5 `ec05d1daf841560548a3f14ce78b83ad`，**既有 739 例逐字未变**已用子对象比对实证（既有顶层键里只有 `caseCounts` 变了、新增顶层键 = **7 个 `*Source`** + `evaluate`、**19 个既有段的用例对象一个没动**）、74 个既有机械抽取串一个未变、**server 那份 40 例 `cmp` 逐字节相同**）+ 夹具 `VectorQaGolden` 2566 → **2757 行**（机械抽取串 core **74 → 81** 条、全工程 **90 → 97** 条）+ 1 个测试类 `VectorQaEvaluateTest`（**1201 行 / 27 个方法** = 15 个分组 + **12 个 Java-only 断言**，Java-only 累计 **94 → 106**）+ 反向验证 **115 处 → 109 RED + 6 条可证明等价（ⓒ）**（第一轮 99 RED + 16 GREEN；16 条里 **10 条是语料缺口** ⇒ 补 **9 例** golden 后全部转红，**6 条给出等价证明**；累计 **565 → 680 处** = **657 RED + 23 ⓒ**，「跑绿先怀疑夹具」累计 **103 → 119**）；⚠ **`oosById` 不抄第二份**——Node 是 `C.BY_ID_COLUMNS.concat([['topkHits', '前k名命中']])`，Java 侧直接 `addAll(VectorQaCsvExport.BY_ID_COLUMNS)` ⇒ 前 **10 列是同一批 `Column` 实例**（`isSameAs` 钉住，连 `widen` 的副本一起钉）且**不需要** `lift`（行类型同为 `IdAccuracy`）；⚠ 台账 **#256** 的预言**兑现**：`BY_ID_COLUMNS.accuracy` 去掉 `pct` 在 J 段的 display 投影上**变得可观测**（**N01 由 ⓒ 转 RED**）；⚠ 一处**刻意的可见性放宽**：`detailCsv` 委托 `VectorQaCsvExport.toCsv`、`oos.topk` 的 getter 要调 `joinTopk` ⇒ `joinTopk` 由 private 放宽成**包内可见**；见 §7 与 `03-parity-testing.md` §3.36；⚠ **零新增依赖 · 第七次连续纯 core · 宿主无需注册任何 SPI/Bean**；⚠ **`evaluate.js` 到此整文件清零**、**红线不新增也不关闭**）；**V5 已交付**（`embed.js` **整文件 134 行**（**103 行代码** + 21 注释 + 10 空行）→ **4 个新主类 / 766 行**：`VectorQaEmbed`（**517 行**：`SEGMENT_SIZE = 100` 的分段、`segmentHash = sha256(model + NUL + texts.join(SOH))`、`seg-000k.json` 的断点续跑、维度校验、缓存一致性抽检、`embedAll` 的 `meta` **十键** / `embedQueries` 的 `meta` **四键**）+ **三个原计划里没有的类** `VectorQaException`（**135 行**，`VectorQaError(code, message, statusCode)` 的 Java 对位：五个 `code` + `statusCode` + `jsString()`）/ `VectorQaEmbeddingPort`（**62 行**，对 `EmbeddingService` 的**三方法**只读接口）/ `VectorQaEmbeddingAdapter`（**52 行**，默认实现，⚠ **尚未装配**）；E 段 **73 → 79 例** golden 0 diff（E0 导出面与常量 **5** / E2 `embedAll` 正常路径 **8** / E3 断点续跑 **18** = 1 命中 + **13** 种单独不命中 + 段基址 + 统计聚合 + 老文件兼容 + 连跑两趟 / E4 错误与取消 **17** / E5 缓存一致性抽检 **14** / E6 `embedQueries` **17**；⚠ 其中 **6 例是反向验证补的语料**，**只加不改**：既有 73 例一字未动；core golden **792 → 871 例 / 1426195 字节**、md5 `3c4afdadaf853f9e38829234affd3d38`，子对象比对实证**既有 792 例逐字未变**（既有顶层键里**只有 `caseCounts` 变了**、新增顶层键 = **28 个 `embed*Source`** + `embed`，机械抽取串一个未变、**server 那份 40 例 `cmp` 逐字节相同**、**双跑 `cmp` 逐字节相同**）+ 夹具 `VectorQaGolden` 2757 → **2938** 行（机械抽取串 core **81 → 109** 条、全工程 **97 → 125** 条）+ 1 个测试类 `VectorQaEmbedTest`（**926 行 / 6 个 `@Test` + 1 个 `@AfterAll` 覆盖守卫** = 6 个分组 + **2 条 Java-only 断言**，Java-only 累计 **106 → 108**；⚠ **6 个分组方法是十一批里最少的**，而 **1.44× 的测试/主代码比是九批里最高的**——E 段每例都要重建一份假服务脚本 + 逐字节断点种子 + 取消计数器）+ 反向验证 **118 处 → 106 RED + 6 条可证明等价（ⓒ）+ 3 条不可达的防御分支（ⓓ）+ 3 处「变异面已消除」**（第一轮 114 处 97 RED + 17 GREEN；17 条里 **6 条是语料缺口** ⇒ 补 **6 例** golden 后全部转红、**6 条给出等价证明**、**3 条是不可达的防御分支**、**3 处变异面在扫描前就已被改掉**；累计 **680 → 798 处** = **763 RED + 29 ⓒ + 3 ⓓ + 3 消除**，「跑绿先怀疑夹具」累计 **119 → 125**）；⚠ **反向验证逼出四处收口**：`jsString()` 的**空 message 不带冒号**（`Error.prototype.toString()` 口径）、**删 `PARTIAL_DIR_NAME` 死常量**（与 `VectorQaStore.partialDir` 重复、全仓零引用）、`segmentHash` 的**空值口径改成与 JS 逐字一致**（`model` 为 null 靠字符串拼接折成 `"null"` 而**不是** `"undefined"`；`texts` 里的 null 按 `Array.prototype.join` 折成**空串**）、**删 `numberOf`**（`configuredDim` 缺键给 **NaN** 与 JS 模板插值同形）；⚠ **端口存在的唯一理由是语料**——E 段那 **34 例**错误 / 取消 / 抽检路径要逐字复现「第 N 次调用抛错 / 第 M 次调用后取消」，**只有假实现能做到**；见 §7 与 `03-parity-testing.md` §3.37；⚠ **零新增依赖 · 零新 Bean · 零新 SPI 注册 · 第八次连续纯 core**；⚠ **`embed.js` 到此整文件清零** ⇒ `tools/vector-qa/` 七个文件里**六个已清零**、只剩 `worker.js`（105 行，**V6**）；**红线不新增也不关闭**）；**V6 已交付**（`worker.js` **105 行整文件清零** ⇒ `tools/vector-qa/` 七个文件**全部移植完毕**，Phase 4 只剩 `routes/vector-qa.js`（998 行 / 19 个端点）属 **V7a + V7b**。core 侧 `VectorQaWorker`（**321 行**，`main(dir, runId)` 的全部业务）+ `VectorQaWorkerMain`（**273 行**，CLI 那一半：`argv` 解析 / 三个退出码 **0 / 1 / 2** / `failed` 终态兜底 / 父死子亡看门狗）；server 侧 `VectorQaWorkerLauncher` SPI（**95 行**）+ `ForkedJvmVectorQaWorker`（**371 行**）+ `InProcessVectorQaWorker`（**109 行**）⇒ **M 段 52 例 golden 0 diff** + **4 个 Java-only 方法**、机械抽取串 core **109 → 141** 条（M 段 **32** 条 / 105 行，是二十二段里密度最高的一段）、生成器 **7088 → 7641 行**、core golden **871 → 923 例 / 1743187 字节**、md5 `5f80e76f7b56b82921fd5d0ed1edbae2`，**server 那份 40 例 `cmp` 逐字节相同**；⚠ **Node 的四个「进程级钉子」在 Java 侧落成 `Options` 的四个接缝**（`process.pid` → `pid()`、`process.send` + `process.connected` → `channel()`、monkeypatch 的 `writeJsonAtomic` → `onRunWrite()`、钉死的 `Date.now()` → `millis()`，⚠ 与 store 的时钟**刻意分开**）⇒ 这才让「进程内一次完整运行」可被语料复现，**原计划那句「子进程不进 golden」被推翻了一半**；⚠ **反向验证逼出一处真修**：父死子亡原先**每轮重新问** `ProcessHandle.current().parent()`，而父进程一死本进程立刻被 reparent 到 PID 1 ⇒ 问到的恒是 init（永远活着）、看门狗**永不触发**；改成启动时一次性抓 `ParentRef(pid, startedAt)` 再轮询比对（`startInstant` 兼防 PID 复用）；⚠ **`worker.js:59` 那一行就是红线第 12 条剩下的三值逻辑** ⇒ **V6 关闭，20 条红线到此全部落地**；⚠ **V6 零新增错误码**（worker 抛的是普通 `Error` 而**不是** `VectorQaError`，三句文案逐字照抄，连 CLI 那句 `node tools/vector-qa/worker.js` 都照抄——它是给人看的复现命令）、**端点数仍 0**（V7 才有）；⚠ **`@Bean` 19 → 20、Bean 覆盖点 17 → 18**（新增 `vectorQaWorkerLauncher`，`@ConditionalOnMissingBean` 缺省给 `ForkedJvmVectorQaWorker`）；⚠ **真 fork 冒烟四种形态已实测**（fat jar + `PropertiesLauncher` + `env -i` 清空环境 / exploded classes 朴素 `-cp` / SIGTERM ⇒ 退出码 **143** 且盘上停在 `running` / 父死子亡 ⇒ 退出码 **2**），`05` §12 的 **OQ-1 与 R2 据此翻 ✅**；⚠ **fat jar 判据要往 jar 里看一眼**——不只看「单个条目 + `.jar`」，还要能读到 `PropertiesLauncher.class` 条目，否则 surefire 的 `surefirebooter*.jar` 也是「单个 jar」，会拼出一条 `ClassNotFoundException` 的命令；⚠ **两处刻意不做**：父进程侧的 `addShutdownHook → SIGTERM → 5s → SIGKILL` 归 **V7b** 的 `VectorQaJobRegistry`（hook 要知道「哪些运行还活着」，装在 launcher 里就得挂一张静态活表），配置口 `graph-builder.vector-qa.worker.jvm-args` 延到 **V7**（`GraphBuilderProperties` 目前没有 vector-qa 段 ⇒ jvmArgs 走构造器缺省）；反向验证 **130 处 → **124 RED + 5 条可证明等价/不可达（4 ⓒ + 1 ⓓ）+ 1 条变异体自身编译不过**（第一轮 106 RED + 23 GREEN + 1 INVALID；23 条 GREEN 里 **18 条补断言后转红**，定向复跑 **`RED 18 / 18`**）**（累计 **798 → 928 处**），见 §7 与 `03-parity-testing.md` §3.38）；**V7 已交付**（= **V7a + V7b 合并成一轮**：`routes/vector-qa.js` **998 行整文件清零** ⇒ **Phase 4 的 Node 侧一行不剩**；server 侧新增 **11 个类 / 3580 行**——`VectorQaService` **1380** / `VectorQaJobRegistry` **1135** / `VectorQaRouter` **393** / `VectorQaQuery` **120** / `VectorQaController` **104**（Servlet 皮：`read` / `write` / `dispatch` 三面）/ `VectorQaRouteException` **89** / `VectorQaHttpResponse` **88** / `VectorQaRouteContext` **87** / `VectorQaMaintenance` **86** / `VectorQaLogSink` **60** / `VectorQaHttpRequest` **38**，再加 core 侧 **1 个类** `VectorQaDetailRows`（**169**，⚠ V8 抽 `jsonValue` 包内 seam 后 **177**）⇒ **998 → 3757 行 ≈ 3.8×**（按 **855** 行纯代码算 ≈ **4.4×**，是 Phase 4 各批里**最低**的倍率——路由层没有数值口径要复刻）；V6 的三个类各扩一点（`VectorQaWorkerLauncher` 95 → **148** / `ForkedJvmVectorQaWorker` 371 → **416** / `InProcessVectorQaWorker` 109 → **131**，⚠ V8 修竞态后 **139**）；golden **加第三份产物**：**L 段 182 例**（`--routes-out`，只读半 **93** / 写半 **89**，**471825 字节**，md5 `b70b488032ccd063d1d799c7241624e6`；⚠ **core 与 workbook 那两份逐字未变**）、机械抽取串 **157 → 250** 条（`routeSources` **93** 条）、生成器 **7641 → 10374 行**；⚠ **端点数 0 → 19**（全工程 **52 → 71**）、`@Bean` **20 → 26**、Bean 覆盖点 **18 → 24**（六个新覆盖点见 `04-integration-guide.md` §4）；⚠ **零新增依赖**；⚠ **原计划的 `VectorQaBodyLimitFilter` 没做、也不该做**——20MB 上限必须留在 `VectorQaRouteContext.body()` 里，因为 Node 的 `parseBody` 是「**先累积再判长度**」（`bodyOver20MbIs413` 与 `bodyChunksAfterTooLargeAreIgnored` 两例钉的就是这个次序），挪进 Servlet `Filter` 会变成「读之前就拒」⇒ 与 golden 分叉；⚠ **原计划的「两个 Runner」也没有独立成类**——`VectorQaEmbedRunner` / `VectorQaRunLauncher` 那两半分别落在 `VectorQaJobRegistry` 的**两条队列**里（Node 侧本来就是同一个文件的模块级状态，拆成类反而要再造一层共享）；⚠ **两处 `Content-Type` 刻意不同**：JSON 是 `application/json;charset=utf-8`（分号后**无**空格）、CSV 下载是 `text/csv; charset=utf-8`（**有**空格）；⚠ **V7 自己撞出两条真 bug**：① `intentScopeOf` 原先把 `excludedIds` **也剥掉**（剥三个键），而 worker 的排除集正是取自 `run.intent.excludedIds` ⇒ 剥掉等于让「排除非意图节点」**静默失效**（结果照出、范围是错的）；② `reconcileTask` 里一度写成 `!status.equals("queued")`，而 `text(JsonNode)` 对**缺键 / null 值一律返回 `null`** ⇒ 运行摘要少写一个 `status` 就 **NPE**（Node 的 `r.status !== 'queued'` 对 `undefined` 是安全的）；⚠ **配置口只落地 3 个键**（`vector-qa.data-dir` / `…worker.jvm-args` / `…worker.kill-wait-millis`）——原计划的 8 个键里另 5 个被 `routeSources` 的机械抽取串**逐字钉住**，开了就会与 golden 分叉（据实修正见 `05` §11）；✅ **父进程侧的 `addShutdownHook → SIGTERM → 5s → SIGKILL` 在批次 V8b 装上了**（V6 那条注记说它归 V7b 的 `VectorQaJobRegistry`，V7 没做、V8 记为遗留、**V8b 收口**）：`VectorQaJobRegistry.cancelAllInFlight()` 按 `taskId` 复用 `cancelTaskWork` 再等 `exited` **闩**（SIGTERM → 5 s → SIGKILL），`vectorQaMaintenance` 的 `start()` 装 `vector-qa-shutdown` hook、`stop()` **先取消在跑与排队的作业**再关定时器最后摘 hook ⇒ 宿主重启不再留孤儿子进程、盘上也不再停在 `status:"running"`；宿主机验收步骤见 `../V9-host-runbook.md` §5，见 §7 与 `03-parity-testing.md` §3.40）；**V8 已交付**（**纯验证批**：反向验证 **92 处 → 86 RED + 2 条可证明等价（ⓒ）+ 4 条无观测点（ⓓ）**，跑了**三轮**才收敛——第一轮按面分派 **74 RED + 18 GREEN**、第二轮把那 18 条**全部改用不带 `-Dtest` 的全面复跑** ⇒ **2 条转红**、第三轮补断言之后复跑 12 条 ⇒ **`RED 12 / 12`**；累计 **928 → 1020 处** = **973 RED + 35 ⓒ + 8 ⓓ + 3 处变异面已消除 + 1 处变异体自身编译不过**，「跑绿先怀疑夹具」累计 **143 → 155**；⚠ 扫描面 = V7 落地的 **13 个源文件**，**本仓第一次把测试夹具 `VectorQaRoutesGolden` 也列进扫描面**（L 段的时序与沙箱归一全在夹具里，它写错了一样会让 182 例「合法却错」）；⚠ **新立两条纪律**：① 「**测试面纪律**」——`GREEN` 先怀疑**测试面选窄了**、再怀疑夹具（与 V2b 那条「reactor 停在 core ⇒ server 报告不生成」是**同一类错误的第三面**：那一面是「假 INVALID」，这一面是「**假 GREEN**」）；② 「**跑红也要先怀疑夹具**」——一条 RED 必须能说出「**是哪个断言、为什么这个变异会让它红**」，`V8-G05` 那条 RED 的凶手**根本不是变异体打红的**，而是一条 **V6 就带着的竞态 flaky 用例**（同一份**未变异**源码单跑 **8** 次挂 **2** 次、且两次挂在**不同**断言行上）⇒ 根因修成三个方法**挂在同一个栅栏上**，改完 **14 / 14** 全绿；⚠ 最贵的一条判据是 **`V8-G03`**：**走容器永远照不到** `DataPaths.vectorQaTasksDir()` 的 `.normalize()`——实测 **Spring Boot 的 binder 在 `String → Path` 时自己就归一过了**，同一个根因也让 **`V8-G04`** 成为 ⓒ（binder 对非 `String` 类型**把空串折成 `null`** ⇒ `setDataDir` 的 `isEmpty()` 那一支在容器路径上是**死支**）⇒ 判据必须区分「**容器路径**」与「**直接调用路径**」，而两处代码都**照抄不删**（形态 B 里宿主用 Java 代码直接调 setter 时靠它们）；⚠ **零语料改动、零新增依赖、零新增主类**，见 §7 与 `03-parity-testing.md` §3.39）；**V8b 已交付**（**父进程关停面** = `05` §5 D1「父死子亡」的另一半，Node 侧**没有对位物**：Node 的 fork 子进程靠 `process.on('disconnect')` 自己退，Java 的子进程**会活下来**；主代码 **+168 行**、测试 **+1 类 / 9 例**，反向验证 **17 处 → 16 RED + 1 GREEN**，对那条 GREEN 的处置是**把被变异的「只取消一次」闸门删掉**（`cancelAllInFlight()` 本身幂等，闸门反而会漏掉两路之间新排进来的作业）⇒ 收尾 **15 RED + 2 处变异面已消除**，累计 **1020 → 1037 处**；⚠ 自己撞出一条竞态：等待判据必须挂 `exited` **闩**而不是 `finished` **标志**（`finishRun` 先置标志、再写终态、最后才落闩），与 V8 修掉的 `alive()` **同一族**；⚠ **零语料改动** ⇒ 三份 golden 的 md5 **逐字未变**，见 §7 与 `03-parity-testing.md` §3.40、台账 **#273–#274**）；**V8c 已交付**（⚠ 原计划里没有这一批，是**宿主机跑 V9 冒烟第①步**撞出来的：**Spring 注册路径面**——V7 把 `dispatch` 的方法级 `@RequestMapping` 写成绝对前缀，与类级 `@RequestMapping(VectorQaRouter.PREFIX)` **拼接**成 `/api/vector-qa/api/vector-qa/**` ⇒ **19 个端点在真机上全部 404**，壳是 `ORG_GRAPH_ROUTE_NOT_FOUND`、日志 `No mapping for GET /api/vector-qa/env`；修法是方法级只写**相对**路径 `{"", "/**"}`，主代码 **+15 行**（`VectorQaController` 104 → **119**）、测试 **+1 类 / 6 例**（`VectorQaControllerMappingTest`，**Java-only**）、反向验证 **4 处全 RED**，累计 **1037 → 1041 处**；⚠ 它**逃过了 V7/V8/V8b 三轮 1977 例全绿**（L 段 182 例与 `VectorQaControllerTest` 8 例驱动的都是**直接构造**的 `VectorQaHttpRequest`、绕开了 Spring 的注册与派发）⇒ **新立纪律「注册面也是被测面」**，见 §7 与 `03-parity-testing.md` §3.41、台账 **#276–#278**）；**V8d 已交付**（⚠ 同样原计划里没有，是**宿主机复验 V8c** 时撞出来的第二条真 bug：**Servlet 派发面**——冒烟第②步 `OPTIONS /api/vector-qa/tasks` 拿到 **200 + `Allow`** 而不是契约的 **204 + 三条 CORS 头**，带 `Origin` 的真预检是 **403**；根因是 spring-webmvc **6.1.14** 的 `RequestMethodsRequestCondition` 对「**空** methods 列表 + `OPTIONS`」**判不匹配** ⇒ 交给 Spring 自己的 `HttpOptionsHandler`，`dispatch` 一次都不跑（⚠ `getHandler` 返回的**也是** `HandlerMethod` ⇒ V8c 那条 `isInstanceOf` 断言是**假保险**、绿了三轮）；另一条路（方法级**写全** method 列表）能进 `dispatch`，但 `FrameworkServlet.doOptions` 会**补一条** `Allow` ⇒ 两条路都不通。修法：新增 `server/web/VectorQaOptionsFilter`（**108 行**，`extends OncePerRequestFilter`，第 **27** 个 `@Bean @ConditionalOnMissingBean`），在进 `DispatcherServlet` **之前**把这一发交回 router（**不抄一份头** / **不读请求体** / **只拦这一条前缀** / router 不管就交回 chain）；主代码 **+136 行**、测试 **+1 类 / 9 例**（`VectorQaOptionsFilterTest` **310 行**，含两例**真起 `DispatcherServlet`**）、反向验证 **8 处全 RED**，累计 **1041 → 1049 处**；`@Bean` **26 → 27**、Bean 覆盖点 **24 → 25**、端点数仍 **19**；✅ **顺带关闭 #277 / `05` §12 的 R10**（跨域真预检也是 204 + 三条头；用户已拍板**同源部署** ⇒ 不配 allowed origins）；⚠ **零语料改动**（连续第四个）⇒ 三份 golden 的 md5 **逐字未变**；⇒ **新立纪律「注册面对了 ≠ Servlet 派发面对了」**，见 §7 与 `03-parity-testing.md` **§3.42**、台账 **#279**）；**V8e 已交付**（⚠ 同样原计划里没有，是**宿主机复验 V8d** 时撞出来的第三、第四条真 bug：① **wire 面**——CSV 下载与 SSE 的 `Content-Type` 在真机上少一个空格（`text/csv;charset=utf-8`），根因是 Tomcat 把这个头**解析成 `contentInfo` 再重新序列化**，四条标准 API（`setContentType` / `setHeader` / `addHeader` / 小写）**全部归一化** ⇒ 纯 Servlet API 表达不出带空格的字面量，修法是新增 `server/web/ContentTypeWriter`（**155 行**，全程反射：标准 `setHeader` → 字面量相同就短路 → 否则剥壳拿到 `coyote.getMimeHeaders()`、**先 `setContentType(null)` 清 `contentInfo`** 再 `setValue(...).setString(字面量)`，反射失败**静默降级**），顺带修掉 org-graph SSE 那处同族；② **关停日志面**——优雅关停行为全对但那行「已取消在跑/排队作业 N 个」**凭空消失**，根因是 `System.Logger` 由 JDK 内建的 `JULWrapper` 实现（两跳到 logback），而 `LogManager$Cleaner` 在关停时刻先 `reset()` 掉所有 JUL handler ⇒ **桥被拆**（探针实测关停时刻 JUL 根 handler `0[]`、同时刻直接走 SLF4J 的那条每次都落盘），修法是把 `VectorQaLogSink.SYSTEM` 换成 **SLF4J**、**logger 名字面量不变**；主代码 **+211 行**（vector-qa 计数内）、测试 **+2 类 / 13 例**（`ContentTypeWriterTest` **317 行** + `VectorQaLogSinkTest` **149 行**）、反向验证 **12 处全 RED**，累计 **1049 → 1061 处**；`@Bean` 仍 **27**、Bean 覆盖点仍 **25**、端点数仍 **19**；⚠ **零语料改动**（连续第五个）⇒ 三份 golden 的 md5 **逐字未变**；⇒ **新立纪律两条「wire 面 ≠ 容器 API 面」与「关停路径上别用 `System.Logger`」**，见 §7 与 `03-parity-testing.md` **§3.43 / §3.44**、台账 **#281–#283**）；**V8f 已交付**（⚠ 同样原计划里没有，是**宿主机复验 V8e** 时撞出来的第五条真 bug：**关停双路径的并发面**——SIGTERM 时那行「`[vector-qa] 关停：已取消在跑/排队作业 1 个`」打了**两行**（线程名 `[tor-qa-shutdown]` 与 `[ionShutdownHook]`、**同一毫秒**），根因是 `VectorQaMaintenance` 的 JVM shutdown hook 与 Spring 的 `destroyMethod` **同一毫秒并发**，而 `cancelTaskWork` 对**活跃**运行只置 `cancelled` 标志、**不清** `runActive` ⇒ 两路都数到同一个作业（⚠ **V8b 写下的「`cancelAllInFlight()` 天然幂等」那条不变式只在顺序调用时成立**，旧测试钉的正是顺序交错），修法是 `cancelAllInFlight()` 在 `lock` 里**逐 job 认领**（`shutdownClaimed`）——认领到的才取消/才等/才计数、没认领到的立刻返回 0，**刻意不做**「只取消一次」的一次性闸门（会漏掉两路之间新排进来的作业），新增 `releaseClaims` 只在半途抛异常时回滚；主代码 **+73 行**、测试 **+2 例 / 零新类**（`VectorQaMaintenanceTest` **9 → 11**）、反向验证 **6 处 → 5 RED + 1 ⓒ**，累计 **1061 → 1067 处**；`@Bean` 仍 **27**、端点数仍 **19**；⚠ **零语料改动**（连续第六个）⇒ 三份 golden 的 md5 **逐字未变**；⇒ **新立纪律「并发面也是被测面」**，见 §7 与 `03-parity-testing.md` **§3.45**、台账 **#284**）；**V8g 已交付**（⚠ 同样原计划里没有，是 **V8f 收尾自证**时撞出来的**间歇性**失败：`VectorQaMaintenanceTest` 11 例里挂 1 例（`expected: "cancelled" but was: "queued"`、整例 **10.04 s**），单跑 0.379 s 全绿、整类连跑 10 次全绿 ⇒ 约 **1/11**，而三份源码与 V8f 收尾时**逐字节相同** ⇒ 是**一直存在**的竞态。根因：`cancelAllInFlight()` 当时「认领在锁里、按 `taskId` 逐个取消在**锁外**」，取消活跃运行会让 waiter 走 `finishRun` → `runActive = null` → **`pumpRuns()`**，把**排队那条提起来并真启动子进程**；第二轮 `cancelTaskWork` 若恰好在 `job.child` 还没赋值那一刻看到它 ⇒ 置了 `cancelled` 却**一发 `terminate()` 都发不出去** ⇒ 关停期间白起一个子进程（真机上是孤儿）、盘上那条运行**永远停在 `queued`**（要等下次启动的 `StartupReconciler`）、测试里 `awaitIdle` 空转满 10 s。⚠ Node 单线程 ⇒ 那个循环天生原子，这一面同样**没有对位物**。修法是认领 + 取消并进**同一次** `synchronized (lock)`（`lock` 可重入、段内无任何等闩动作），等子进程退出那段**刻意留在锁外**（挪进去就是自锁，变异 `G02` 实测 5 红 / 整类 81 s）；主代码 **+15 行**、测试 **+1 例 / 零新类**（`VectorQaMaintenanceTest` **11 → 12**、`541 → 580` 行）、反向验证 **4 处 → 3 RED + 1 ⓒ**，累计 **1067 → 1071 处**；`@Bean` 仍 **27**、端点数仍 **19**；⚠ **零语料改动**（连续第七个）⇒ 三份 golden 的 md5 **逐字未变**；⇒ **新立纪律「间歇性失败一律当缺陷查到底，不许靠复跑洗绿」**，见 §7 与 `03-parity-testing.md` **§3.46**、台账 **#286**）；**V8h 已交付**（⚠ 同样原计划里没有，是**宿主机复验 V8f/V8g** 时撞出来的第六条真 bug：行为面**全对**（作业真 `running` 时 SIGTERM ⇒ 父进程 12 s 内退、盘上 `cancelled` + `已取消` + 无 `pid` 键、零孤儿、重启 reconcile 正常），但那行「`[vector-qa] 关停：已取消在跑/排队作业 1 个`」在 stdout 里 `grep -c` = **0**、**整个关停阶段无任何日志输出**（V8e 那轮是**两行**、V8f 之后变 **0** 行），而手册 §5.1 的判据是**恰好一行**。用户猜的两条（「日志路径没走到」/「logback 没 flush」）**都被实证否证**：真 JVM 探针的 trace 里 `logSink.info CALLED` **确实发生了**、`cancelled == 1`。根因是**发生顺序**：`logging.register-shutdown-hook` 缺省 **true** ⇒ `LogbackLoggingSystem` 的 `LoggerContext.stop()` 挂在 `SpringApplicationShutdownHook` 的**第 ③ 步**，而 `destroyMethod` 跑在**第 ① 步**（`closeAndWait` 同步关上下文）里面 ⇒ V8f 的逐 job 认领让 hook 那一路**几乎总是先抢到**作业、`stop()` 数到 **0** **毫秒级返回**（探针实测 **0.023 s**）⇒ 上下文立刻关完、logback 在 **t+ε** 被停 ⇒ hook 那一路 **t+5 s** 写的那行**落进死 appender**；⚠ **V8e 时看得见两行，恰恰是因为两路各跑完整一轮、`stop()` 把 `context.close()` 阻塞了 ~10 s ⇒ V8f 修掉「两行」时顺手拆掉了这个隐性副作用**。修法是给 `VectorQaMaintenance` 加「**关停轮次闩**」：**后到那一路必须 join 先到那一路的完整一轮（含日志语句本身）才返回**（`enterRound()` 先换闩再 await、`exitRound()` 的 `countDown` 刻意放在日志之后、join 有上界 `ROUND_JOIN_MILLIS ≈ 11 s` ≪ Spring 的 10 min、join 之后**仍跑自己那一遍** ⇒ 不重开 V8f 拒绝掉的「一次性闸门」那个洞）；主代码 **+123 行**（`VectorQaMaintenance` **188 → 296**、`VectorQaLogSink` **84 → 99** 全是注释）、测试 **+1 例 / 零新类**（`VectorQaMaintenanceTest` **12 → 13**、`580 → 642` 行）、反向验证**新增 5 处 → 3 RED + 1 ⓒ + 1 ⓓ**、另**重跑前批 7 处**（⚠ `G03` / `M02r` **由 RED 转 GREEN** ⇒ 登记 **2 处「变异面已消除」，5 → 7**），累计 **1071 → 1078 处**；`@Bean` 仍 **27**、端点数仍 **19**、`VectorQaJobRegistry` **一行未改**；⚠ **零语料改动**（连续第八个）⇒ 三份 golden 的 md5 **逐字未变**；⚠ 沙箱内已用**真 JVM + 真 `SIGTERM`** 探针确定性钉住（修前 `grep -c` = **0**、修后连跑四次都是 **1**，墙钟 `5.0217 s` → `5.0231–5.0244 s`，**没翻倍**）⇒ **宿主不需要新步骤**；⇒ **新立纪律两条**：①「**日志能不能落盘**」是**发生顺序**问题、不是**门面选择**问题；② **给重复副作用去重之前，先查它是否顺带承担着另一个隐性职责**，见 §7 与 `03-parity-testing.md` **§3.47**、台账 **#288**） |

### 明确不移植

- ~~`routes/vector-qa.js` + `tools/vector-qa/*`~~（**已翻案 ⇒ 见上面的 Phase 4**）：原判断是
  「独立功能域、与图谱资产生命周期无耦合，建议保留 Node 版作为独立微服务」。
  ⚠ **本条已翻案，且 V0–V8h 已全部交付（只剩 V9 的「nginx 灰度切换 + 前端真机联调」两步）**：实测 Node 侧是 **3079 行**（`routes/vector-qa.js` 998 + `tools/vector-qa/*` 2081，7 个文件 / 19 个端点），
  完整转换方案、工作量评估（原估 ≈44 人日，⚠ 那套推算基数已作废 ⇒ 改以逐批实测相加 ≈32.5 人日为准，见 `05` §8.3 的合计行）与 V0–V9 批次计划见 [`05-vector-qa-migration-plan.md`](05-vector-qa-migration-plan.md)。
  前端（`web/src/pages/VectorQa/*` + `web/src/api/vectorQa.ts`，2279 行）**仍不移植**，因此那一侧是**契约冻结**而不是重写。
- `web/`：前端不在范围内（契约不变 ⇒ 前端零改动）。
- `services/builder-agent/`：Python 服务，**不移植**；台账 **#297** 起对话建图整体移除，Java 侧连代理都不再提供（`builder-agent/**` 落 404 兜底）。
- `scripts/*`：运维脚本，改由平台定时任务承接或保留 Node 脚本。

## 4. 数据与文件兼容

Java 版**不引入数据库**，沿用 Node 版的文件布局：

```
<data-dir>/
  graph-assets-registry.json              资产注册表
  graph-builder-templates/                模板库
  graphs/org/custom/<assetId>/
    template.json                         私有模板
    org-graph-manifest.json               版本链 + active 指针 + 审计流水 + 发布请求
    org-graph-v{N}.json                   已发布版本（只读）
    org-graph-v{N}.source.json            版本配对的源模型快照
    publish-requests/pr-*.json            发布申请快照（+ .source.json）
    drafts/org-graph-draft.json           工作草稿
    drafts/source-model[.staged].json     草稿源模型
    drafts/history/draft-*.json           草稿历史（保留 10 份）
    quality/                              质检报告 / ignores.json / LLM 缓存
```

写代码时的红线：

- 写盘一律**原子写**（临时文件 + `ATOMIC_MOVE`），避免半截 JSON 毁掉 manifest。
- 两空格缩进、键序保留、UTF-8 不转义非 ASCII。
- manifest 解析失败时**先备份损坏文件**再重建，绝不静默清空版本链。
- per-asset 锁：Node 用进程内 `Map<assetId, Promise>`，Java 用
  `ConcurrentHashMap<String, ReentrantLock>`（`AssetStore.withLock`）。
  ⚠ **跨进程不安全** —— 这是 §5.1 必须按「写路径整组切换」的根本原因。

## 5. 灰度切换与回滚

### 5.1 按路径分组，而不是按端点

锁只在进程内生效，两个进程同时写同一资产会丢更新。所以网关分流的最小单位是**写路径分组**：

| 组 | 路径 | 切换粒度 |
| --- | --- | --- |
| A. 资产写路径 | `/api/org-graph/assets/**`、`/save`、`/publish`、`/draft-restore` | 整组同时切，不可拆 |
| B. 只读 / 计算 | `/status`、`/load`、`/template(s)`、`/validate`、`/release-gate`、`/quality/**`、`/reviews`、`/review-session`、`/parse-document`、`/document-triage`、`/source-model/export`、`/deploy-targets`、`/deploy-preview`、`/resolve-entities`、`/fill-gaps`、`/generate` | 可逐端点切（`/generate` 会出网调模型，见下）。⚠ 原属本组的 `/audit`（已下线，改由 `/audit-stream`）与 `/eval-dataset`（已整体撤回）已移除 |
| B2. 增强与审核写路径 | `/enhance/proposals`、`/enhance/proposals/task`、`/reviews/decide` | 见下方说明 |
| B3. 采纳与应用写路径 | `/reviews/apply` | **随 A 组一起切**（会写草稿与草稿源表） |
| B4. 部署编排 | `/deploy-graph`、`/deploy-progress` | **两者必须同切**（进度表与部署作业都在进程内存）；批次 2C-2c 已交付，多副本时还需把同一 `deployId` 的轮询粘到同一实例 |
| B5. 抽取链路 | `/extract`、`/extract-progress` | **两者必须同切**（进度表在进程内存，与 B4 同一类约束）；批次 3D-1a 只交付了 GET 那半边 ⇒ 当时整组留在 Node，**批次 3D-3 交付 `POST /extract` 后约束自动满足**，两条都在 Java 侧，多副本时还需把同一 `jobId` 的轮询粘到同一实例 |
| C. 未移植 | 所有返回 501 的路径 | 保持指向 Node。**批次 3D-3 之后 `/api/org-graph/*` 已无 501**，本组在 org-graph 前缀里**清空**；**批次 3E-1 之后本组在全工程范围内清空**（最后一条无条件 501 `/api/graph-builder/tools/node-review` 已落地，属 D 组） |
| D. 独立域 | `/api/vector-qa/**`、`/api/graph-builder/tools/**` | `/api/vector-qa/**` **保持指向 Node**（明确不移植）；`/api/graph-builder/tools/node-review` **批次 3E-1 起可切**（`02-api-contract.md` §6 的 D 组，⚠ 失败时返回**裸** `{error:"…"}`，不是标准壳），其余 `/api/graph-builder/**` 仍归 Node。**台账 #297 起对话建图与 `builder-agent/**` 前缀整体移除**：网关不再为该前缀写 `location`；原归 Java 的 SSE 审核已迁到 `POST /api/org-graph/audit-stream`（属 A/B 同前缀，随 `/api/org-graph/` 整组切） |

> A 组的 `/assets/**` 前缀会把 `/assets/{id}/{latest,audit,content,entities,diff}` 一并收进去。
> 它们只读、无写副作用，跟着整组切即可；也可以按**精确路径**单独放进 B 组先灰度
> （口径与 `02-api-contract.md` §6 一致）。

> **批次 2D-1 把三个文档端点从 C 组移进 B 组**：`POST /parse-document`、
> `POST /document-triage`、`POST /source-model/export` 虽然是 POST，但都**无写副作用**
> （只读 `data/` 下的资产与源模型，产物只回给调用方，不落盘、不改 manifest），
> 所以按只读口径逐端点灰度即可。
>
> **批次 2D-2 取消了原先那个例外**：`/parse-document` 的 base64 二进制通道
> （docx / pdf / xlsx / xls）已有默认实现，整条路径可以按只读口径**整体切换**，
> 不再需要能力探测分流。唯一的残留条件是宿主主动排除了 POI / PDFBox
> （两者是 `<optional>true</optional>` 依赖，fat jar 自带），那时对应扩展名退回 501。
> 另注意 pdf 通道 Java 返回 200 而 Node **恒 500**（`pdf-parse` 2.x 的 API 漂移，
> §7 #69）：这个端点上 Java 的行为**优于** Node，灰度时不要把「Node 500 / Java 200」
> 当成回归。

> **批次 3B-1 把两个建图输入端点从 C 组移进 B 组**：`POST /resolve-entities` 与
> `POST /fill-gaps` 虽然是 POST，但都**无写副作用**（`document` 只回给调用方，
> 不落草稿、不改 manifest、不动版本），所以按只读口径逐端点灰度即可，与 2D-1 那三个
> 文档端点同级。⚠ 但 `/fill-gaps` 有一个**网关层面的例外**：未配模型时它返回
> **503** `ORG_GRAPH_LLM_UNAVAILABLE` 而不是 501，所以「对 501 做 `proxy_next_upstream`
> 回退 Node」的兜底策略对它不生效——切这条路径前请先确认 Java 侧的 `LlmClient` 有路由。
> `/resolve-entities` **零模型调用**，无此顾虑。
>
> **批次 3B-2 把 `POST /audit` 从 C 组移进 B 组**：它同样**无写副作用**（`document` 与
> findings 只回给调用方，不落草稿、不改 manifest）。⚠ 但它的失败语义与 `/fill-gaps`
> **恰好相反**——`/audit` 是 **fail-open**：模型不可用时仍返回 **200**，只把 `data.llm`
> 填成 `未配置 LLM API Key`（初值 `unavailable`）。所以「对 501/503 做 `proxy_next_upstream`
> 回退 Node」的兜底策略对它**完全无效**，切这条路径前必须确认 Java 侧的 `LlmClient` 有路由，
> 否则会静默退化成「只有确定性规则、没有语义审查」的结果（前端看不出差别）。
> 另注意分治路径（`nodes > 1000 || edges > 1000`）的模型调用次数是 **批次数 + 1**、
> 并发度 `auditConcurrency = 4`，大图上的成本放大要在灰度前按批次数算一遍。
>
> **批次 3C-1 把 `POST /eval-dataset` 从 C 组移进 B 组，但它是 B 组里唯一会写盘的**：
> `save` 动作写 `<data>/evals/<datasetId>.<version>.json`，**不动**草稿 / manifest / 版本，
> 且 **Node 侧同样不过 `withFileLock`** ⇒ 它不受 A 组那条「写路径整组切换」的约束，
> 可按只读口径逐端点灰度；多实例并发 `save` 是「最后写入者胜」（Java 侧改成原子写，
> 不会出现半截 JSON，#166）。它是 Phase 3 里**唯一零模型调用**的端点，
> 所以「没配模型」不影响它——它需要的是**已发布的版本文件**（fresh clone 缺失 ⇒
> **409** `EVAL_VERSION_FILE_MISSING`，文案里带可执行的修复指引）。
> ⚠ **切之前先看一眼网关**：`outputDir` / `version` / `datasetId` 从请求体**直通**文件路径
> （Node 本来就有，#165），`outputDir` **完全不净化** ⇒ 暴露到不可信网络时务必按白名单剥掉它。
> ⚠ 另注意它**不读 `?asset=`**（`/api/org-graph/*` 里唯一一个），资产只从请求体的 `asset` 来；
> 且**空图 / 无可执行叶子意图**的图跑 `derive`·`save` 会 **500**（照抄的 Node 真实缺陷，#162）。
>
> **批次 3C-2 把 `POST /generate` 从 C 组移进 B 组**：它**无写副作用**（产物只回给调用方，
> 不落草稿、不改 manifest、不动版本），按只读口径逐端点灰度即可。⚠ 但它是 B 组里
> **唯一必须出网调模型**的：未装配 `LlmClient`（或路由为空）时返回 **503**
> `ORG_GRAPH_LLM_UNAVAILABLE`，所以「对 501 做 `proxy_next_upstream` 回退 Node」的兜底策略
> 对它不生效——**必须与模型通道同批切**，Node 侧配了 env 而 Java 侧没装配 `LlmClient` 时
> 两边行为会不一致。⚠ **网关不能按响应体的 `success` 判活**：这个端点用专有外壳
> `{success, document, validation}`（**不套** `{success,data}`），且 `success` 是**校验结论**
> ——产物不合法时仍返回 **200** 且 `success:false`。另：`/generate` **不在** Node 的
> `LARGE_BODY_PATHS` 里 ⇒ 请求体上限 **1MB**（`BodyLimitFilter` 已镜像），
> 长描述应在网关侧截断而不是放宽上限。
>
> **B2 组是批次 2B-1 新增的**，三条约束：
> ① `async` 模式的提议任务表是**进程内存**（`EnhanceTaskRegistry`，TTL 30 分钟），Node 签发的
> `taskId` 在 Java 进程里查不到，反之亦然——`/enhance/proposals` 与其 `/task` **必须同切**，
> 否则前端会在轮询时拿到 404 `TASK_NOT_FOUND`；
> ② `/reviews/decide` 与 `/enhance/proposals` 写的都是 `quality/{reviews,proposals}/*.json`，
> 两个实现的文件格式逐字节相同（`ReviewStoreTest` 已把会话文件的字段与键序钉死），
> 所以它们**不进 A 组**、不需要停机窗口；
> ③ `/reviews/apply` 在批次 2B-2 交付后**从 C 组移到新的 B3 组**：它会 `saveDraft(force:true)`
> 覆盖 `drafts/org-graph-draft.json` 与 `drafts/source-model.json`，并把旧草稿归档到
> `drafts/history/`。per-asset 锁只在进程内生效，两个实现同时接受 apply 会丢更新——
> 所以它必须与 A 组同切（停机窗口），或全集群单副本。
>
> **B5 组是批次 3D-1a 新增、批次 3D-3 解除约束的**：`/extract-progress` 读的是
> `ExtractProgressRegistry`——**进程内存**里的进度表（Node 侧同样是模块级 `Map`，重启即失），
> 而写入方是 `POST /extract` 的三个回调（`onDocDone` / `onGleanStart` / `onGleanDone`）。
> 3D-1a~3D-2b 期间 `/extract` 还在 Node ⇒ **整组必须留在 Node**，只切 GET 那半边会让前端轮询
> **恒得 404**（比 501 更难查，与 B2 / B4 同一类约束）。批次 3D-3 交付 `POST /extract` 后
> 两条都在 Java 侧，约束自动满足。⚠ **`/extract` 不能纯按只读口径灰度**：它的零模型通道
> 会写 `source-model.staged.json`（并在 `metadata` 里记 `sourceDigest` / `sourceModelFile`），
> LLM 通道会写 `<asset>/drafts/extract-cache/`。staged 源模型两侧按 Node 同口径 `normalize`、
> **逐字节相同**，因此灰度期交替命中不会产生无谓 diff；但**稳妥做法是与 A / B3 组同批切**。
> 另注意 `/extract` 的请求体上限是 **64MB**（在 `LARGE_BODY_PATHS` 里），
> 与同属 B 组的 `/generate`（**1MB**）不同，网关的 `client_max_body_size` 不要复用同一套。
>
> **B4 组是批次 2C-1 新增的**，两条约束：
> ① `/deploy-progress` 读的是 `DeployProgressRegistry`——**进程内存**里的进度表
> （Node 侧同样是模块级 `Map`，进程重启即失）。`POST /deploy-graph` 在哪个进程里跑，
> 进度就只有那个进程知道，所以两者**必须同切**；只切 `/deploy-progress` 会让前端轮询恒得
> `{status:"idle"}`，比 501 更难查（与 B2 组 `/enhance/proposals` + `/task` 同一类约束）。
> 批次 2C-2 交付 `/deploy-graph` 之前，**整组继续指向 Node**。
> ② `/deploy-targets` 不在此组：它只读配置、无状态，可以按只读口径单独灰度进 B 组。
> 注意它读的是 Spring 绑定后的 `GraphBuilderProperties.Deploy`，Node 读的是 `process.env`，
> 两侧的**环境变量名逐项相同**，所以只要宿主用同一份 `.env` / ConfigMap 就不会分叉；
> 唯一的可观察差异是「非数字端口」：Node 静默回落默认值，Java 在**启动阶段**就失败
> （§6 风险表，`03-parity-testing.md` §7 #92）。

### 5.2 切换步骤

1. Java 版 `graph-builder.data-dir` 指向 Node 版的 `data/`，先只读跑通 B 组对拍。
2. 停 Node 版 → 启 Java 版 → 切 A+B 组流量（**必须有停机窗口**，避免双写）。
3. 观察 24h：错误率、`ORG_GRAPH_*` 错误码分布、是否产生 manifest 损坏备份文件。
4. 回滚：网关把 A+B 组指回 Node 版即可，数据零迁移（文件是同一份）。

### 5.3 回滚触发条件

- 出现 `ORG_GRAPH_MANIFEST_CORRUPT`（写盘不兼容）
- 摘要对拍失败率 > 0（序列化有差异，会导致「假全量变更」）
- 任一端点返回结构正确但内容缺失（501 出口被绕过）

## 6. 风险与缓解

| 风险 | 影响 | 缓解 |
| --- | --- | --- |
| JS/Java 数字与时间格式差异 | 摘要不一致 → 部署误判为全量变更 | `Json.putNumber` + `Timestamps` + 对拍用例专项覆盖 |
| 排序语义差异（`localeCompare`） | `semanticDigest` 分叉 → 质检缓存永久失效；中文列表顺序不同 | `JsCollations`（root 序 + zh-CN 三档脚本重排 + 拼音序）+ 顺序断言 + 真实数据排序摘要对拍（已修，见 `03-parity-testing.md` §7 #10 / #27 与 §4.3.1） |
| 正则方言差异 | 校验漏判 / 误判 | 逐条登记用到的正则并加单测（见 `03-parity-testing.md` §4） |
| ~~JDK 就位前只能静态扫描~~（已消除） | 早期 6 个编译错误（模式变量作用域、lambda 捕获非 final、泛型装箱、multi-catch 子类关系）与 3 个语义缺陷漏到实跑才暴露 | JDK 17.0.20.1 + Maven 3.8.7 已就位、构件已缓存，每轮以 `mvn -B test` 作正规验证（当前 **1371** 个用例全绿）。早期的 `javac` + stub 脚手架已废弃（见 `03-parity-testing.md` §7 #26–#43）。**但「编译通过」仍然不等于「行为对」**：批次 2C-2b-1 的两条主代码缺陷（`getTask` 漏 `allowErrorBody`、`HugeGraphSchema` 静态初始化顺序）都是在主代码落地**一轮之后**才由对拍测试揪出来的，见 §7 #101–#102 |
| 端点内联逻辑没有 Node 侧测试兜底 | Phase 1.5 那 8 个端点与 Phase 2 的 `review-state` 在 Node 的 49 个 `tests/*.test.js` 里**零覆盖**，静态阅读代码看不出 JS 语义差（`parseInt \|\| 50`、`String(null)`、`Array#slice` 负数、`Number(null)===0`） | 六个对拍脚本驱动 Node 真实路由产 golden：`drive-endpoints.js`（64 场景）、`dump-semantic.js`（26 段）、`dump-review-state.js`（31 场景）、`dump-enhance.js`（五段 A–E）、`dump-apply.js`（五段 A–E）、`dump-docparse.js`（**七段 A–G，65 个路由场景**）；另有三份「输入 → 单个字符串」的语料脚本 `nums.js` / `tables.js` / `ssf.js`（批次 2D-2，共 12641 行）。Java 侧逐字节对齐；缺陷台账见 `03-parity-testing.md` §7 #35–#91 |
| 跨进程文件锁缺失 | 双写丢更新 | 灰度按写路径整组切 + 停机窗口；Phase 2 可引入 `FileLock` |
| ~~POI / PDFBox 构件缺失~~（**已解除**，批次 2D-2 已交付） | 曾是 2D-2 的开工前置条件 | 构件已进本地仓库并以 `<optional>true</optional>` 引入 `server`；配 `@ConditionalOnClass` 退避——宿主没引时服务照常启动，只是对应扩展名 501。`DocumentExtractorConfigurationTest`（5 例，`FilteredClassLoader` 真模拟「类不存在」）守护这条退避路径。**连带坑**：`commons-codec` 必须在本工程 parent pom 里显式钉 1.17.0，否则 `spring-boot-dependencies` 会把它压到 1.16.1，而 POI 5.3.0 要 1.17.0（离线环境直接构建失败，§7 #89） |
| POI 的 `DataFormatter` 与 SheetJS 的渲染值不一致 | xlsx 的 `cell.w` 是响应体的一部分，差一位小数就是「结构对但内容错」 | 实测 1558 组语料 **40.37% 不一致、完全干净的格式数为 0** ⇒ 放弃 `DataFormatter`，改为把 SSF 引擎整体移植成 `core/text/SheetJsFormat`，9295 行 V8 实跑语料 0 diff（`03-parity-testing.md` §3.9 / §7 #70） |
| Jackson 键序/缩进与 `JSON.stringify` 不一致 | 文件 diff 噪音 | 统一走 `Json` 门面，禁止业务代码自建 `ObjectMapper` |
| 未移植端点被前端静默降级 | 用户以为功能可用 | 501 + 明确文案（含规划批次与「请路由到 Node 版」提示）。⚠ 遗留收口轮拆成两个工厂：`NotPorted.raise`（**尚未移植**）与 `NotPorted.capability`（端点已移植、只缺运行期能力，例如宿主排除 POI / PDFBox）——状态码与错误码相同，**只有 message 不同**，网关不必区分 |
| ~~Neo4j 传输层要从 Bolt 改写成 HTTP~~（**已落地**，批次 2C-2b-2b 已交付） | Node 用真 Bolt driver，Java 按 §2.2 不引 driver、改走 `POST /db/{db}/tx/commit`；事务语义、错误码、重试行为两侧不可能逐字对齐 | 对拍口径**不比传输层**，定在「有序 `(cypher, params)` 序列 + `progress` 事件流 + summary / closure 结果」——Cypher 语句逐字相同，两侧各注入一个假 driver（Node 换 `require.cache`、Java 注入 `Neo4jDriver.Factory`）断言调用序列，共 **42 例** 0 diff；传输层本身另有 21 例非 golden 自检（地址重写 / 事务映射 / 参数类型 / 错误映射）。**残留风险**：真正连库的冒烟仍要在宿主环境做一次——HTTP tx 端点在集群路由、反代子路径、超大事务上的行为沙箱里拿不到 |
| Neo4j 的 HTTP tx 通道要求把隧道转发端口改成 7474 | Node 侧 `NEO4J_SSH_FORWARD_PORT` 默认转发 Bolt 的 7687，Java 侧走 HTTP 通道，隧道建好了也连不上，且报错信息不会让人联想到端口 | `Neo4jHttpDriver` 在重写 Bolt 地址时打一条 WARNING 明说要配 7474；`04-integration-guide.md` §7 的部署清单里加了醒目告警。宿主要保留 7687 就注入自己的 `Neo4jDriver.Factory` 走 Bolt |
| ~~`org.apache.sshd:sshd-core` 不在本地仓库~~（**已解除**，批次 2C-2c 已交付） | 曾阻塞批次 2C-2c 的隧道 SPI | 宿主已拉 **MINA SSHD 2.13.2**（`sshd-core` + `sshd-common` + `mina-core`）进本地仓库，离线可解析。依赖以 `<optional>true</optional>` 停在 `server`，配 `@ConditionalOnClass(SshClient.class)` 退避——宿主没引时服务照常启动，只是「未配直连 URL 又需要建隧道」的部署按 502 明确失败（`SshTunnels` 拿到 null transport 时抛 `IllegalStateException`，**不静默降级**）。至此 2C-2a / 2C-2b-1 / 2C-2b-2a / 2C-2b-2b / 2C-2c 均已交付，**Phase 2 就此收尾** |
| SSH 隧道的传输层无法在沙箱里对拍 | 沙箱禁一切 socket，MINA SSHD 的建连 / 端口转发 / 保活行为拿不到 golden | 对拍口径**定在 SPI 边界之上**：把 Node 的三次 socket 操作（`net.connect` 探端口 / `net.createServer().listen()` / `server.close()`+`client.end()`）抽成 `SshTunnelTransport` 的三个方法，golden 逐字段记录传给 `ssh2` 的 `connectCfg`，Java 侧对应记录传给 SPI 的 `SshTunnelSpec`——**状态机与配置推导全对拍，传输层本身不对拍**。真正连库连隧道的验收放到宿主环境做一次冒烟（与 Neo4j Bolt→HTTP 同一处置） |
| 部署进度表是进程内存 | 多副本部署时轮询会随机命中没有该作业的实例，前端恒得 `idle` | 与 Node 单进程语义等价（Node 侧也是模块级 `Map`）。灰度按 B4 组整组切；多副本时由网关把同一 `deployId` 的轮询粘到同一实例。`DeployProgressRegistry` 全部方法收在同一监视器上，因为 Java 侧部署跑后台线程、轮询跑请求线程（Node 靠事件循环单线程天然原子） |
| Spring Boot 版本与宿主冲突 | 集成失败 | `core` 零 Spring；`server` 的 Bean 全部 `@ConditionalOnMissingBean` |

## 7. 交付物清单

- `graph-builder-java/` Maven 工程（2 模块，JDK 17）
- Phase 1 全量代码 + Phase 1.5 八个端点 + Phase 2 批次 2A + 批次 2B-1（5 个端点）
  + **批次 2B-2（1 个端点）** + **批次 2D-1（3 个端点）** + **批次 2D-2（`/parse-document`
  二进制通道补全，条件性 501 归零）** + **批次 2C-1（2 个端点：`/deploy-targets`、
  `/deploy-progress`）** + **批次 2C-2a（零新增端点：`HttpTransport` SPI + 其 `JdkHttpTransport`
  默认实现 + Milvus 客户端与存储 + 向量存储契约 + embedding 服务，全部是
  `POST /deploy-graph` 的硬依赖）** + **批次 2C-2b-1（零新增端点：HugeGraph REST + Gremlin
  客户端、HugeGraph schema 常量与 `ensureSchema`/`inspectGraph`/`resetGraph`、
  `GraphBackend`/`DeployRequest` 契约面重塑，全部是两个 `deployDocument` 的硬依赖）**
  + **批次 2C-2b-2a（零新增端点：HugeGraph 后端主体 `deployDocument` 全流程、
  Neo4j 常量层与两个纯函数、`GraphBackends` 注册表；`POST /deploy-graph` 的
  HugeGraph 通道就此打通，Neo4j 通道待 2C-2b-2b）**
  + **批次 2C-2c（2 个端点：`POST /deploy-graph`、`GET /deploy-preview`；SSH 隧道 SPI +
  MINA SSHD 默认实现、`SshTunnels` 三通道状态机、`GraphDeployer` 编排、进度状态机、
  `ServerBaselineReader`、`vectorizeMaterials`。部署四件套就此齐活，HugeGraph 通道
  端到端可用，Neo4j 写入主体待 2C-2b-2b）**
  + **批次 2C-2b-2b（零新增端点，Phase 2 收尾：`Neo4jDriver` SPI + `Neo4jHttpDriver`
  默认实现 + `Neo4jBackend` 写入主体（`deployDocument` / `readGraphState` / `readPaged` /
  `preClean` / `deleteByCypherIds` / 索引族 / 一致性自检）+ `ServerBaselineReader` 的
  `remote` 通道接通。Neo4j 与 HugeGraph 两条部署通道就此能力对等，
  零新增依赖）**
  + **批次 3A（零新增端点，Phase 3 开工：离线模型适配层 `core/llm/offline/` 9 个类 +
  `LlmRoutes` 路由注册表 + `RoutedLlmClient` 三模式一入口 + `OfflineEmbeddingClient`
  装饰器。7 个 501 出口要的模型通道就此铺完，`MODEL_MODE=offline` 的内网信封协议可用，
  零新增依赖）**
  + **批次 3B-1（2 个端点：`POST /fill-gaps`、`POST /resolve-entities`；
  `core/quality/GraphQualityTools` 七个纯函数 + `server/service/GraphToolsService`。
  两个端点就此从无条件 501 变成真实现，零新增依赖）**
  + **批次 3B-2（1 个端点：`POST /audit`；`core/quality/` 五个新类
  （`GraphAudit` 1219 行 / `AuditPrompt` 538 / `PartitionedAudit` 391 / `AuditPartition` 275 /
  `AssetRules` 185）+ `server/service/GraphAuditService`。18 类确定性 finding、prompt 三段拼装、
  大图分治编排（`nodes/edges > 1000` 触发，并发度 4）全量落地，零新增依赖）**
  + **批次 3C-1（1 个端点：`POST /eval-dataset`；`core/eval/EvalDatasetTools` 1536 行
  （新包 `core/eval/`，Node 的 12 项导出一一对应）+ `server/service/EvalDatasetService`。
  五个动作 `scaffold`/`derive`/`validate`/`save`/`load` 全量落地，
  **零模型调用**（评测集由已发布图谱确定性派生），零新增依赖）**
  + **批次 3C-2（1 个端点：`POST /generate`；**新包 `core/generate/`** 两个类
  （`GeneratePrompt` 541 行 / `OrgDocumentGenerator` 241 行，
  **两个文件都由 `parity/emit-*.py` 机器生成**）+ `server/service/GenerateService`。
  五条分支的 prompt 组装、四句 system prompt、回复整形（围栏剥离 → 大括号提取 →
  严格 `JSON.parse`）、七键骨架补齐、四步校验顺序与专有响应外壳全量落地，零新增依赖）**
  + **批次 3D-1a（1 个端点：`GET /extract-progress`；**新包 `core/extract/`** 两个类
  （`ExtractChunker` 406 行 / `ExtractDigests` 59 行）+ `server/service/` 三个类
  （`ExtractCacheStore` 287 / `ExtractProgressRegistry` 155 / `ExtractService` 93）。
  长文分块、断点缓存 read/upsert/prune、jobId 进度表与查询端点全量落地，零新增依赖）**
  + **批次 3D-1b（**0 个端点**：`core/source/SourceModel` 新增 `normalizeColumnMap` /
  `fromRows` / `fromPathRows` / `validate` 四个导出 + public `pathSegments`，
  `core/projection/IdTreeMapper` 新增 `buildDocumentFromPathTree`（315 行的路径前缀建树）。
  两者的唯一调用方都是 `POST /extract`（归 3D-3），本批是它的**第二条地基**；
  顺手修掉 5 处移植期潜在缺陷（#177–#180、#184），零新增依赖）**
  + **批次 3D-2a（**0 个端点**：`core/extract/GraphExtractor.java` **2361 行**，
  落地 `tools/graph-extractor.js` 30 个方法里**不碰模型的 23 个**——名称归一 / 条目归一 /
  回包解析与截断抢救 / prompt 拼装 / 归并与冲突消解 / 改名与乱码修复 / 三条类型与唯一性守卫 /
  端点约束守卫与对齐 / 路径字段填充 / 文件名实体守卫 / 孤儿补挂 / 去冗余祖先边。
  7 个出网方法归 3D-2b，`POST /extract` 本体归 3D-3。零新增依赖，
  日志走可注入的 `GraphExtractor.LogSink`）**
  + **批次 3D-2b（**0 个端点**：`core/extract/GraphExtractor.java` 2361 → **3715 行** +
  新类 `core/extract/RoutedExtractorLlm.java` **237 行**，落地剩下 **7 个出网方法**
  ——`_callLLM`（公网 + 内网信封双通道）/ `_extractBatch` / `_runExtraction` /
  `extractFromContent` / `extractFromDocsResumable`（断点续跑 + worker 池）/
  `_repairOrphansAndGaps` / `_discoverCrossChunkRelations`。
  至此 `tools/graph-extractor.js` 的 **30 个方法全部移植**，`POST /extract` 只剩路由编排（3D-3）。
  零新增依赖：出网走 3A 已收口的 `LlmClient` 抽象，退避 / 时钟 / worker 池是
  `Sleeper` / `Clock` / `Executor` 三个构造参数接缝）**
  + **批次 3D-3（**1 个端点**：`POST /api/org-graph/extract` 路由本体，
  `server/service/ExtractService.java` 93 → **631 行**，落地三条通道的编排
  ——ID 直连 → 路径前缀降级 → LLM 分块抽取（`chunkContent` + `extractFromDocsResumable`
  + 全失败 502 + `pruneExtractCache`）。新增 SPI `server/spi/ExtractEngineFactory`
  与默认实现 `server/adapter/GraphExtractorEngineFactory`（`@Bean` 18 → **19**），
  因为 `GraphExtractor` 是 `final` 的、路由面对拍必须在**整引擎**这一层打桩。
  至此 `/api/org-graph/*` 的 **51 个端点全部实现，无条件 501 归零**。零新增依赖）**
  + **批次 3E-1（`POST /api/graph-builder/tools/node-review` 真实现，**0 个新端点**：
  `core/review/NodeReview.java` **510 行** + 机器生成的 `core/review/NodeReviewText.java` **190 行**
  + `server/service/NodeReviewService.java` **216 行**，控制器由 `NotPorted.raise` 桩换成
  `server/web/GraphBuilderToolsController.java` **66 行**——按 UTF-8 自己读字节、
  `Content-Type` 存字面量、成功 `{items,generatedAt}` / 失败裸 `{error}` 专有外壳。
  **全工程无条件 501 归零**，零新增依赖）**
  + **批次 3E-2（**1 个端点**：`POST /api/org-graph/audit-stream`，交付时在
  `…/builder-agent/v1/sessions/:id/audit-stream`，台账 **#297** 起摘出
  —— SSE 帧流。`server/service/AuditStreamService.java` **359 行**（事件序列本体：小图
  `coverage:'full'` 与大图 `coverage:'batched'` 两条路径、四道事件构造器、两条 `warning` 的
  相对位置、`batchFailureDetail` 的两种形态）+ `server/web/AuditStreamController.java` **135 行**
  （三个 SSE 响应头、`data: <json>\n\n` 帧、`readBody` 的 64MB 上限与三条折算）。
  内核**零重写**，全部复用 3B-2 的 `GraphAudit` / `AuditPrompt` / `PartitionedAudit` / `AssetRules`。
  另修 **#211**：`GraphAudit.iterableOf` 让「真值非数组」的 `nodes`/`edges` 按 Node 语义抛错
  而不是折成空表。`BodyLimitFilter` 为这条路径开**放行例外**。零新增依赖）**
  + 未移植端点的 501 出口（**0 条无条件**；`NotPorted.raise` 在 main 只剩
  `server/service/DocumentParseService.java:102` 一处**条件性**用法）
- `src/test/java` 单元测试 **185 个类 / 1838 个用例**（core **129** 类 / **1358** 例 + server **56** 类 / **480** 例，
  `mvn -B -o test -pl graph-builder-core,graph-builder-server` 编译通过、2026-11-16 实测；
  ⚠ Windows 上 44 例因路径分隔符失败，Linux/macOS 全绿；
  ⚠ Phase 4 合入当时是 **188 类 / 2010 例**，上游同步轮 4 净增 1 个测试类 / 21 例，
  台账 #297/#298 又删掉 4 个 core + 1 个 server 测试类与 2 份 generate golden）
  > ⚠ **下面两条子项的类数、例数递推与模块名清单，口径都是「迁移工作区」的**（core **133** 类 / **1399** 例、
  > server **50** 类 / **610** 例，合计 **183 类 / 2009 例**）：那边 core 还带着 **2 个离线信封测试类**
  > （本仓已随内网信封模块整体删除），server 则**没有**本仓这 **7 个**前端同源托管 / 内置模板库 /
  > 请求日志一类的测试类。逐批次的净增数字按迁移工作区读即可，**本仓的权威值就是上面这一行**。
  - core **133** 个：校验器 / 质量规则 / 评分 / 扫描 / 豁免 / 语义质检 / 扫描缓存 / 增强提议 /
    审核会话存储 / **审核应用** / 边属性白名单 / 部署差异 / 投影摘要 / **确定性投影** /
    **ID 树映射** / 源模型 / **源表行化与图谱反推** / ID 规则 / JSON / JS 语义助手 / 时间戳 /
    排序口径 / 模板驱动校验 / 内容查询 / 版本差异 / **CSV 严格解析** / **源表导出规划** /
    **文档解析** / **文档分诊** / **JS 数字口径** / **SheetJS SSF 移植** /
    **部署树行与向量行** / **部署闭合校验** / **图库基线还原** / **场景素材收集** /
    **Milvus 客户端** / **Milvus 存储** / **向量存储契约** / **embedding 路由与纯函数** /
    **embedding 服务流程** / **URI 编码**（本轮从 server 下移） /
    **HugeGraph 客户端配置** / **HugeGraph 客户端请求与批量** / **HugeGraph schema** /
    **HugeGraph 后端主体** / **Neo4j 常量层** / **Neo4j 写入主体（42 例语句序列对拍）** /
    **Neo4j HTTP 通道** / **图后端注册表** / **部署编排与文档解析** /
    **批次 3A 的十个对拍类**（路径解析 / 错误 / 配置 / 信封 / chat / embedding / 传输 /
    路由表 / `RoutedLlmClient` / 门面导出面，共 **287 例 golden**）/
    **批次 3B-1 的五个对拍类**（占位符真值表 / 名称归一 / 缺口采集与 prompt /
    回包解析与白名单套用 / 重复合并，共 **273 例 golden**）/
    **批次 3B-2 的八个对拍类**（`AUDIT_LIMITS` 与资产规则 / 内容索引 / 18 类确定性 finding /
    prompt 三段 / 分治切片 / 分批与全局 prompt / merge+parse / 分治编排，
    共 **247 例 golden**、86 个方法）/
    **批次 3C-1 的六个对拍类**（canonical 与常量面 / 资产与版本解析 + scaffold /
    五类 case 的构造 / derive 与 validate / save 与 load 的有序脚本 / action 分派与 summarize，
    共 **170 例 golden**、38 个方法）/
    **批次 3C-2 的三个对拍类**（五条分支的 prompt 逐字 / 四句 system prompt 与分支判定 /
    回复整形与骨架补齐，共 **113 例 golden**、20 个方法；另加**两个机器生成器**
    `parity/emit-generate-prompt.py` 与 `parity/emit-org-document-generator.py`）/
    **批次 3D-1a 的两个对拍类**（长文分块 57 例 / 断点摘要 24 例，共 **81 例 golden**、15 个方法）/
    **批次 3D-1b 的五个对拍类**（`fromRows` 60 例 / `fromPathRows` 36 例 / `validate` 20 例 /
    `pathTree` 74 例 / `normalize` 28 例，共 **218 例 golden**、**48** 个方法，
    共用夹具 `core/source/SourceBuildGolden.java`：`args()` 解析入参并把 `@template:v4` 哨兵
    换成真模板、`assertCase` 归一时钟、`assertCaseRaw` 给 4 例显式时间戳逐字比、
    `assertTotal` 守住 `total == 五段之和 == 218`、`@AfterAll` 跑**双向覆盖守卫**）/
    **批次 3D-2a 的十个对拍类**（名称归一 42 例 / 条目归一 38 例 / 回包解析 23 例 /
    prompt 11 例 / 归并与冲突 24 例 / 改名与守卫 34 例 / 端点守卫 14 例 / 路径字段 29 例 /
    孤儿补挂 18 例 / 去冗余祖先边 21 例，共 **254 例 golden**、**56** 个方法，
    共用夹具 `core/extract/GraphExtractorGolden.java`：`args()` 反解入参、`options()` 把
    `@schema:v4` / `@schema:hasChildOnly` / `@schema:none` 三个哨兵换成真表、
    `assertCase` 连 `logs` 一起比（`<syntax>` / `<parse-error>` 双侧擦除）、
    `assertConstants` 逐字对拍**两张常量类型表**并顺带交叉验证 3B-2 的 `AssetRules` 派生表、
    `assertTotal` 守住 `total == 十段之和 == 254`、`@AfterAll` 跑**双向覆盖守卫**）/
    **批次 3D-2b 的八个对拍类**（`_callLLM` 18 例 / `_extractBatch` 9 例 / `_runExtraction` 12 例 /
    `extractFromContent` 4 例 / `extractFromDocsResumable` 19 例 / `_discoverCrossChunkRelations` 16 例 /
    `_repairOrphansAndGaps` 24 例 / 并发与补捞口径 25 例，共 **127 例新 golden**（累计 **381** 例）、
    **26** 个方法，另加出网面夹具 `core/extract/GraphExtractorNetwork.java`（231 行，
    假 `LlmClient` + `script` 回放解释器 + `calls` / `sleeps` / `hooks` 记录器）；
    `GraphExtractorGolden.java` 516 → **792 行**，`assertTotal` 守住
    `total == 十八段之和 == 381`，另加 `assertExtractedExpressions()` 逐字对拍
    **机械抽取的 Node 并发与补捞表达式**）/
    **批次 3E-1 的字段行对拍类**（`fieldLines` **29 例 golden**、3 个方法，共用夹具
    `core/review/NodeReviewGolden.java`：`CASE_COUNTS` 守住 29、`UNDEF="__undef__"` 哨兵还原成
    `NullNode`、`@AfterAll` 跑**双向覆盖守卫**；另加两条 golden **表达不出来**的手工断言——
    「敌意插入序的整数键规范化」与「非数组 `*_types` 折空串」）/
    **批次 3E-2 的一例缺陷看门狗**（`GraphAuditDeterministicTest.truthyNonArrayFieldsThrowOnlyInDeterministicAudit`：
    `nodes`/`edges` 是真值非数组时 `deterministicAudit` 抛 `UnsupportedOperationException`、
    而 `needsPartitionedAudit` **不抛**，含 `nodes` 先于 `edges` 的次序与 `iterableOf` 的四支）/
    **批次 V1a 的六个对拍类**（vector-qa 存储层：`ids` 31 例 / `paths` 4 例 / `task` 22 例 /
    `ttl` 13 例 / `vectors` 7 例 / `jsonl` 7 例 / `atomic` 5 例，共 **89 例 golden**、**43** 个方法，
    共用夹具 `core/vectorqa/VectorQaGolden.java`：`args()` 反解入参（**全声明式**）、
    `assertThrows` 按「域内 `Error` 逐字比文案 / JS 内建错误只比抛没抛」两档处理、
    `assertSources()` 逐字对拍机械抽取的 Node 源码串（`newId` 格式、
    `renameWithRetry` 的 transient 集合与 `attempts = 5`、两个正则、`TTL_MS`）、
    `fixedRandom()` / `tickingRandom()` 两个随机源接缝、`rel()` 把路径折成相对根目录的 posix 串、
    `@AfterAll` 跑**双向覆盖守卫**）/
    **批次 V1b 的两个对拍类**（vector-qa 文本抽取层：`config` 68 例 / `texts` 45 例，
    共 **113 例 golden**、**21** 个方法；夹具同步扩到 **11 个机械抽取串**——A 段 6 条之外
    加 `INTENT_COLUMNS` / `INTENT_YES_VALUES` / `INTENT_VALUE_COUNTS_MAX` / 行号偏移 /
    `texts.js` 的 `module.exports` 表面，`assertTotal` 守住 `total == 九段之和 == 202`，
    并新增 `sheets()` / `sheet()` / `normalized()` / `extracted()` / `separators()` / `drop()` /
    `value()` 七个入参还原接缝。D 段是**纯函数**，没有时钟/随机源/数据根这三个接缝，
    难点全在 JS 的隐式转换上，**反向验证 24/24 真 RED**，其中 4 条一开始是 GREEN——
    全是**语料盲区**而不是等价变异，补了 4 例后转红，见 `03-parity-testing.md` §3.27）/
    **批次 V2a 的两个对拍类**（vector-qa 的 CSV 通道：`csv` 87 例 / `workbook` 22 例，
    共 **109 例 golden**、**30** 个方法；夹具同步扩到 **19 个机械抽取串**——D 段 11 条之外
    加 `workbook.js` 的 `module.exports` 与 `readCsv` 全函数，再加 **6 条抠自
    `node_modules/xlsx/xlsx.js`** 的关键片段（`guess_sep` / `finish_cell` 的 raw 短路、
    引号剥离、收尾条件 / `read_plaintext` / `parse_xlml` 的 opening 嗅探），
    `assertTotal` 守住 `total == 十一段之和 == 311`，并新增 `csvText()` / `csvBytes()` /
    `csvNonString()` / `csvWorkbook()` / `csvQuery()` 五个入参还原接缝。
    C 段复刻的是 **SheetJS 在 `{type:'string', raw:true}` 下会怎么走**（四层：首字节分发 →
    `read_plaintext` → `parse_xlml` 嗅探 → `PRN.dsv_to_sheet_str`），**不是**「一个 CSV 解析器」，
    **反向验证 46/46 真 RED**，其中 5 条一开始是 GREEN——同样全是**语料盲区**，
    补了 4 例 golden + 1 个 Java-only 测试后转红，见 `03-parity-testing.md` §3.28 与台账 #225–#228）/
    **批次 V2b 的一个 Java-only 对拍类**（`VectorQaBinaryFormatsTest`，6 个 `@Test`：
    SheetJS `firstbyte` 的 **14 个分支**表驱动 + `zip` 支的 `n[2]<9 && n[3]<9` 上界 +
    缺位哨兵 `0x100` + DBF 兜底的**月日合理性** + `isPoiReadable` 正好三支 +
    穷举 256 个首字节证明 `labelOf` **永不返回 null**。期望值机械镜像自 `xlsx.js:23706`
    的 switch，并用真 `XLSX.read` 复核过四条关键分支；它是反向验证第 20 条**唯一**的看守，
    因为 B 段的夹具字节全是真 xlsx/xls、碰不到其余十二个分支）/
    **批次 V3a 的两个对拍类**（vector-qa 的**数值核**：`VectorQaDatasetTest` 19 个方法
    + `VectorQaMathsTest` 26 个方法 = **45** 个，对拍 golden `maths` 段的 **55 例**
    （F1 `buildDataset` 13 / F2 余弦 8 / F3 `normalizeVector` 5 / F4 `quantile` 7 /
    F5 `describe*` 9 / F6 `makeFineHistogram` 8 / F7 `histogramIndex` 1 / F8 `round4` 2 /
    F9 常量面 2），另含 **14 个 Java-only 断言**（golden 表达不了的那些：`-0.0` 与 `0.0` 的
    **位模式**区分、`HIST_BINS` 是「算出来而不是写死」的推导量、`CHECKS_EXPORTS_SOURCE`
    里 32 个导出名逐个存在于源码串、`Stats.toJson()` 与 golden 的 `describeToJson`
    **两套形状**互不混淆）。夹具 `VectorQaGolden` 740 → **1147** 行：机械抽取串
    **19 → 32** 条（新增 `checksExportsSource` / `exactPairLimitSource` / `histBinSource`
    / 九个函数各自的全函数体），新增 `floatRows()` / `vectors()` / `dataset()` /
    `values()` / `quantiles()` / `numStrings()` / `outNum()` / `statsNode()` 等还原接缝，
    `assertTotal` 守住 `total == 十二段之和 == 366`。⚠ 新增守卫
    **`assertPrefixCovered(section, expected, prefixes…)`**：`maths` 这一段被**两个测试类共享**，
    而 JUnit **不保证跨类顺序** ⇒ 两个类各自断言「我这份前缀清单恰好覆盖该段 N 例、不重不漏」，
    否则日后往 F 段加例会**静默漏测**。**反向验证 46 处 → 45 RED + 1 条可证明等价（ⓒ）**，
    2 处第一轮 GREEN：#234（`round4` 的「先除后舍」在 `|v| ≥ 1e11` 分叉，语料盲区，
    补一行 `-6389043493914.1875` 后转红）、#235（`HIST_BINS` 写死 `100` 与
    `(int) round(2/0.02)` **可证明恒等**，同 #233 ④），见 `03-parity-testing.md` §3.30
    与台账 #234–#236）/
    **批次 V3b-1 的三个对拍类**（vector-qa 的**前置纯函数**：`VectorQaEquivalenceTest` 12 个方法
    + `VectorQaRunParamsTest` 8 个 + `VectorQaRankingTest` 12 个 = **32** 个，对拍 golden 的
    **G0 段 159 例**（`equivalence` 55 = 索引 14 / `groupOf` 5 / 解析 24 / 建议 12；
    `runparams` 56 = `splittableColumns` 5 / `normalizeRunParams` 51；
    `ranking` 48 = 常量 2 / `nearestCombos` 6 / `rankIds` 15 / `judge` 16 / `topList` 9），
    另含 **17 个 Java-only 断言**（七个 `toJson()` 的 API 形状与键序、`PARAM_KEYS` 与
    `RunParams.toJson()` 的键序逐条相同、五条错误文案常量、`STATUS_LABELS` 不可变且四个状态常量
    与键集一致、`groupOf` 返回的是索引里**同一个** `Set` 对象、`topList` 不改入参、
    `rankIds` 的重复 ID 折叠与 `-0` 保号）。夹具 `VectorQaGolden` 1147 → **1644** 行：
    机械抽取串 **32 → 45** 条，新增 `@undefined` / `@-0` 两个哨兵与**递归**的 `revive()`、
    `rankItems()` / `scored()` / `ranked()` / `nameMap()` / `group()` / `runParamsConfig()` /
    `equivalenceGroups()` / `equivalenceEntries()` / `knownIds()` / `equivalenceText()` 等还原接缝，
    `assertTotal` 守住 `total == 十五段之和 == 525`。**反向验证 93 处 → 90 RED + 3 条可证明等价（ⓒ）**：
    2 处是**语料盲区**（#242 报错文案的顿号连接符只有单列用例、#243 `judge` 的组内过滤在降序输入下
    恒不可观测 ⇒ 补 2 例后转红）、2 处是**变异体自己的问题**（#244：E01 构造成了恒等变异、
    C05 没 import `LinkedHashSet` 编译不过 ⇒ 修好后转红）、3 条 ⓒ 都给了「按产物证明」的判据
    （`split` 的尾部空串不可观测、`aggregate` 的严格相等与真值判定恒等、`ArrayNode.get(String)`
    与 `MissingNode.get(String)` 都返回 `null`），见 `03-parity-testing.md` §3.31 与台账 #237–#244）/
    **批次 V3b-2 的一个对拍类**（vector-qa 的**文本体检**：`VectorQaTextChecksTest` **13** 个方法，
    对拍 golden 的 **I 段 57 例**（fieldMissing **12** / thin **23** / placeholder **11** /
    histogram **8** / shape **3**），另含 **8 个 Java-only 断言**——其中**只有它们看守**的变异体是
    T23 / T47 / J01–J04 / J07 / J09 / J10（`JsObjectKeys` 的**边界表**与 `records == null` 的 NPE），
    夹具 `VectorQaGolden` 1644 → **1769** 行：机械抽取串 **45 → 47** 条
    （新增 `placeholderReSource` / `textChecksSource`），新增 `textCheckRecords()` / `rec()` /
    `textCheckConfig()` / `runParamsOf()` / `project()` 等还原接缝，
    `assertTotal` 守住 `total == 十六段之和 == 582`。⚠ `args` 里只出现**原始** `config` 与 `raw`，
    两侧都在现场归一（`normalizeConfig` / `normalizeRunParams(…, "check")`）⇒ 走的是**同一条**入口。
    **反向验证 57 处 → 56 RED + 1 条可证明等价（ⓒ）**：2 处是**语料盲区**
    （#246 `kindOf` 只经占位词行可观测、#247 门槛没卡在码元数上 ⇒ 改语料后转红）、
    1 处是**变异体自己的问题**（#248：T04 交换循环后 `field` 出作用域、编译不过 ⇒ 改写成
    记录优先 + `tally` 汇总表后转红）、1 条 ⓒ 给了「按产物证明」的判据
    （T38：`kinds` 去重与否对 `LinkedHashMap` 的键序与值都无影响，差别只是 O(n²) → O(n)），
    另有一条**夹具缺陷 #245**（生成器把 `placeholders` 当二元数组传 ⇒ Node 读 `p.column` 得
    `undefined` ⇒ **`JSON.stringify` 静默丢键**，golden 合法却把「Java 多写两个键」钉成了缺陷；
    新立**生成器纪律 13**：`assertNoUndefined` 递归守卫），
    见 `03-parity-testing.md` §3.32 与台账 #245–#248）/
    **批次 V3b-3 的一个对拍类**（vector-qa 的**易混淆 ID 对与判定汇总**：`VectorQaPairsTest` **19** 个方法，
    对拍 golden 的 **H 段 95 例**（constants **4** / `summarizeJudged` **8** / `wrongByRank` **4** /
    `byIdAccuracy` **11** / `idTierOf` **3** / `idTierLabel` **3** / `idHealth` **13** / `buildPairs` **49**），
    另含 **11 个 Java-only 断言**——钉的是 golden 照不到的那一类东西：
    十六个 record `toJson()` 的 **API 形状与键序**（`LooRow` 21 键 / `PairRow` 18 键且**没有**
    `_sort` / `Evidence` 12 键且 `typeLabel` **最后** / `PairSide` 只有 **4 键**、内部的
    `problems` / `rate` / `lowRate` **不外泄**）、**条件键夹在中间**的位置
    （`IdAccuracy.topkHits`）、`IdTiers` 的键序恒为 `ID_TIERS` 且缺席分级**补 0**、
    三张文案表**不可变** + `EVIDENCE_TYPES` 复用 `VectorQaChecks.STATUS_WRONG` 这同一个串、
    `VectorQaMaths.sortValues` 是**纯函数**、`idTierLabel` 对五个合法 tier 之外返回 `null`
    且 `low` 的内插走 **JS 数字串**（`1e+21` / `0.30000000000000004`）、
    `byIdAccuracy` 对同一行里**重复出现的 ID 各记一次**。
    ⚠ 另有 **#249 的拒绝面**（`buildPairsRejectsNullKinds`）与十条「产物形状类」变异体的看守；
    而 **#250** 是 golden 自己抓红的（`buildPairsIdenticalTwoIds` 期望 1、实得 2），不靠 Java-only。
    夹具 `VectorQaGolden` 1769 → **2137** 行：机械抽取串 core **47 → 63** 条
    （H 段一口气加 **16** 条，把 `buildPairs` / `summarizeJudged` / `byIdAccuracy` / `idHealth` /
    `idTierLabel` / `idTierOf` / `wrongByRank` 七个函数体全文都钉住），
    新增 `pairRows()` / `evidences()` / `sharedRows()` / `looRows()` / `judged()` / `identified()` /
    `idAccuracy()` / `idTiers()` / `conflictTally()` 等还原接缝，
    `assertTotal` 守住 `total == 十七段之和 == 677`。
    ⚠ H 段**不需要** `JsObjectKeys`（`docs/05` §4.2 曾预期复用）：本段「键来自用户数据」的容器在 Node 侧
    全是 `Map`（恒插入序），唯一普通对象 `idHealth().tiers` 的键来自常量 `ID_TIERS` ⇒ 全用 `LinkedHashMap`。
    **反向验证 96 处 → 92 RED + 4 条可证明等价（ⓒ）**：第一轮 83 RED + 13 GREEN，
    **9 处是夹具缺口**（#251：P08 `sharedRows` 的 text 平票 / P20 `mutual` 被 `rateHit` 掩盖 /
    P26 `heavier` 前两级符号总一致 / P32 证据 null margin 需「一条 null 一条有值」/
    P40 `kinds` 需 ≥2 元素才分得开 `join("/")` 与 `[0]` / P45 `_sort[2]` 需前两位打平 /
    P46 `_sort[4]` 需前四位打平 / P51 `lowMarginMax` 需 >4 位小数 / H05 `confused` 插入序需**不是** ID 升序
    ⇒ 补 9 例语料后全部转红），
    4 条 ⓒ 都给了「按产物证明」的判据（P03 单 ID 恒在自己的等价组里、P19 `x.problems &&` 冗余、
    P37 conflict key `(ka,kb)`→`(kb,ka)` 的 swap 是双射、B02 `topK != 0 &&` 只影响被丢弃的字段），
    另抓出一条**真实移植缺陷 #250**（Java 侧先红、golden 是对的），
    见 `03-parity-testing.md` §3.33 与台账 #249–#251）/
    **批次 V3b-4 的一个对拍类**（vector-qa 的**库内质检主体**：`VectorQaChecksRunTest` **20** 个方法，
    对拍 golden 的 **G 段 32 例**（常量面 **1** / `openMatrixWriter` **6** / 全量产物 **5** /
    `pick` 投影 **17** / `keys` 投影 **1** / 自定义投影 **2**），另含 **13 个 Java-only 断言**
    ——钉的是 golden 照不到的那一类东西：三档文案表**不可变**且键序 == `SEVERITIES`、
    两参重载与 `Opts.EMPTY` **等价**、阈值缝真的能翻 `method`、BOM **只出现一次**、
    `close` 之后再写要抛、`abort` **幂等**、`csvCell` 的五种转义、
    **进度回调抛错时矩阵必须被 `abort`**（正文件不落地、tmp 也删掉）、
    矩阵开在不存在的目录里要抛 `UncheckedIOException`、二十一个 record 的键数、
    无回调时不 NPE、`details.loo` 的**按列分段**性质、以及
    **`evaluated == 0` 时 `rate` 是 `null` 而不是 `NaN`**（golden 逐字比分不出这两者：
    `JSON.stringify(NaN)` 与 `Json.jsNumber(NaN)` 都折成 `null` ⇒ 只能钉在对象层）。
    夹具 `VectorQaGolden` 2137 → **2469** 行：机械抽取串 core **63 → 67** 条
    （G 段加 **4** 条：`runChecks` 的 **288 行全函数体** + `openMatrixWriter` 全函数体
    + `SEVERITIES` / `SEVERITY_LABELS` 两行常量），`assertTotal` 守住
    `total == 十八段之和 == 709`；另新增一个投影解析器 `JsonPaths`（**72 行**，
    与生成器那个 `resolve` 同语义：`a.b[0].c`，每例**只能有 `pick` 与 `keys` 之一**）。
    **反向验证 74 处 → 70 RED + 4 条可证明等价（ⓒ）**：第一轮 61 RED + 13 GREEN，
    **8 处是夹具缺口**（`intraMedian` 为 null 时折成 0 / `exactPairLimit` **恰等于** `interCount` /
    同 ID 两条候选**等分** / `gap` **恰等于** `outlierStrongGap` / 重复文本表 `ids` 去重 /
    按 `idCount` 降序 / `below_min` 的 `<` 边界 / 零条目记录让 `idsWithContent` 与 `ids` 分家
    ⇒ 补 **5 例**语料后全部转红，重跑 **RED 9 / 13**），
    **1 处是编码盲区**（`rate` 的零除保护 ⇒ 改由 Java-only 断言钉），
    4 条 ⓒ 都给了「按产物证明」的判据（`kindOf` 归一后永不为空串、分布循环的 `j == i`
    立刻被「同 ID 跳过」吃掉、`buildDataset` 对零范数**直接抛错** ⇒ 余弦恒有限 ⇒ 比较器
    拿不到 NaN、`names` 由 `rec.name || ''` 建 ⇒ 永不为 null），
    另抓出一条**真实移植缺陷 #252**（Java 侧先红、golden 是对的），
    见 `03-parity-testing.md` §3.34 与台账 #252）/
     **批次 V3b-5 的一个对拍类**（vector-qa 的 **CSV 导出面**：`VectorQaCsvExportTest` **21** 个方法，
     对拍 golden 的 **K 段 30 例**（列定义面 **5** / `pct` **1** / `directionText` **2** /
     `conflictText` **2** / `evidenceText` **2** / `toCsv` **3** / **十一张明细表 15**），
     另含 **8 个 Java-only 断言**——两张列定义表**不可变**（⚠ 连 `widen` 抬进 `DETAIL_COLUMNS`
     的那 **11 份副本**也要逐份钉，见 #256）、11 张表的**键序与逐表列数写死**（合计 **101** 列）、
     `detailColumns` 对**未知表名**要抛（Node 侧是 `toCsv(rows, undefined)` 的 `TypeError`）、
     `Column` 的 `get` 与 `plain` **恰有一个非空**（= Node 的 `c.length > 2`）、
     `looById` 与 `BY_ID_COLUMNS` 是**真共享**（`lift` 抬上来的、不是抄的第二份）、
     `jsString(-0)` 是 `"0"`（**产物**口径）而 `jsNum(-0)` 是 `"-0"`（**入参**口径）、
     BOM **只在 index 0** + CRLF 数恒等于 `rows + 1` + **空表也有表头行**、
     `pairs` 的 `evidence` 列**再截一次** `slice(0,3)` 且 label 里的「前 3 组」与
     `EVIDENCE_EXPORT_LIMIT` **同源**、四个文案函数与两张列定义表都是 `public static`
     （Node 侧四个文案函数**模块私有** ⇒ 生成器走 `__private` 补丁，Java 无模块作用域只能取 public）。
     夹具 `VectorQaGolden` 2469 → **2566** 行：机械抽取串 core **67 → 74** 条
     （K 段加 **7** 条：`pct` / `directionText` / `conflictText` / `evidenceText` / `toCsv`
     五个**全函数体** + `BY_ID_COLUMNS` / `DETAIL_COLUMNS` 两张列定义表的**整表原文**），
     `assertTotal` 守住 `total == 十九段之和 == 739`。⚠ **主类零新增**：只把 V3b-4 建的
     `VectorQaCsvExport` 从 **45 行**扩到 **668 行**（对应 `checks.js:975–:1026` 的 **52 行 Node**
     ⇒ **≈12.0×**）⇒ **`checks.js` 到此整文件清零**、**红线第 10 / 11 条双双翻 ✅**。
     **反向验证 89 处 → 86 RED + 3 条可证明等价（ⓒ）**：第一轮 85 RED + 4 GREEN，
     **1 处是断言缺口**（`widen` 的 `List.copyOf` 换成 `new ArrayList<>`：「源表不可变」的断言
     **照不到表里那份副本** ⇒ 补一段 `forEach` 断言后转红）、3 条 ⓒ 都给了「按产物证明」的判据
     （两处 `pct` 在 CSV 路径上**冗余**：`csvCell(null)` 与 `csvCell('')` **都给空串**；
     `topk[].score` **恒非 nullish** ⇒ `csvCell` 与模板插值恒等。⚠ **同一手法在 `evidenceText`
     上是 RED**——那里的 `ownScore` / `otherScore` **真的可以是 `null`**），
     另抓出**六处文档的「十张」错误**（真实是 **11 张**，#254）、新立**生成器纪律 14**
     （CSV 面的值必须编成 `[类型标签, 字面量]` 二元组，否则七个值会**撞车**，#255）
     与两条**反向验证 harness 事故**（#257），
     见 `03-parity-testing.md` §3.35 与台账 #254–#257）/
     **批次 V4 的一个对拍类**（vector-qa 的**库外评测**：`VectorQaEvaluateTest` **27** 个方法
     = **15** 个按 golden 分组 + **12** 个 Java-only，对拍 golden 的 **J 段 53 例**
     （表面与常量 **5** / `parseTestset` **18** / `runEvaluate` **17** / `rejectionSweep` **9** /
     CSV 导出与列定义 **4**，含 **2 条 throws**；⚠ 其中 **9 例是反向验证补的语料**——
     J1 五例 + J2 三例 + J3 一例，**只加不改**：既有 44 例与综合语料 C1 / EV1 / EV2 一字未动），
     12 个 Java-only 断言钉的是：
     三张列定义表**逐层不可变**（源表 + `widen` 抬进 `DETAIL_COLUMNS` 的副本）、
     `detailColumns` 对未知表名要抛且文案含三个表名、`oosById` 的前 **10 列与
     `VectorQaCsvExport.BY_ID_COLUMNS` 是同一批实例**（`isSameAs`）、`Column` 的 `get` / `plain`
     **恰有一个非空**（3 getter / 32 plain / 35 列）、`Testset.earlyExit` 只有**四个键**
     而正常支**六个键**、四参重载 ≡ `Opts.EMPTY`、负样本 **17 键** / 正样本 **21 键**且
     `excludedExpected` **紧跟** `rank`、**NaN ⇒ `rejectionSweep` 早退成空表**（golden 造不出）、
     `top1Score` 取 `.max`（缺省与 `topkMean` 下与聚合分**全等**、`vote` 下**分道扬镳**）、
     `EvalRow` 真满足 `Rejectable`（三处消费点与产物一致）、`TestRow` 的 JSON 往返、
     `ID_SEP.split` 的 **`-1`** 语义、四个导出名 `public static` 而 `toCsv` **不在本类**。
     夹具 `VectorQaGolden` 2566 → **2757** 行：机械抽取串 core **74 → 81** 条
     （J 段加 **7** 条：`module.exports` 表面 + `COLS` / `ID_SEP` 两行常量 +
     `parseTestset` / `runEvaluate` / `rejectionSweep` 三个**全函数体** +
     evaluate 自己那张 `DETAIL_COLUMNS` 的**整表原文**），
     `assertTotal` 守住 `total == 二十段之和 == 792`。⚠ **新增 1 个主类**
     `VectorQaEvaluate`（**1013 行**，对应 `evaluate.js` 的 **161 行代码** ⇒ **≈6.3×**）
     ⇒ **`evaluate.js` 到此整文件清零**、**红线不新增也不关闭**。
     ⚠ 一处**刻意的可见性放宽**：`detailCsv` 委托 `VectorQaCsvExport.toCsv`，而 `oos.topk`
     那一列的 getter 要调 `joinTopk` ⇒ `joinTopk` 由 `private` 放宽成**包内可见**
     （`lift` / `joinConfused` / `joinEvidence` 仍 private，测试类两侧都钉）。
     **反向验证 115 处 → 109 RED + 6 条可证明等价（ⓒ）**（第一轮 99 RED + 16 GREEN；
     16 条里 **10 条是语料缺口** ⇒ 补 **9 例** golden 后全部转红，**6 条给出等价证明**；
     累计 **565 → 680 处** = **657 RED + 23 ⓒ**，「跑绿先怀疑夹具」累计 **103 → 119**），
     另抓出**两条夹具缺陷**
     （生成器把 `runEvaluateWideLibraryVote` 的投影写成 `result.summary.judged`——产物上压根
     没有 `judged` 这个键 ⇒ `assertNoUndefined` 把整例改判成一条 `throws`；`B01` 在 C1 上
     **不可观测**——`extractTexts` 的 `byText` 是按行建的 ⇒ 得靠新语料 **MF1** 才转红），
     见 `03-parity-testing.md` §3.36 与台账 #258–#259）/
     **批次 V5 的一个对拍类**（vector-qa 的**分段向量化**：`VectorQaEmbedTest` **926 行**、
     **6 个 `@Test` + 1 个 `@AfterAll` 覆盖守卫** = **6** 个按 golden 分组 + **2** 条 Java-only，
     对拍 golden 的 **E 段 79 例**（E0 导出面与常量 **5** / E2 `embedAll` 正常路径 **8** /
     E3 断点续跑 **18** / E4 错误与取消 **17** / E5 缓存一致性抽检 **14** / E6 `embedQueries` **17**；
     ⚠ 其中 **6 例是反向验证补的语料**——E3 五例 + E5 一例，**只加不改**：既有 73 例一字未动），
     ⚠ **6 个分组方法是十一批里最少的**（E 段六个分组各由**一个** `@Test` 按显式清单跑完），
     那道 `@AfterAll sectionIsPartitionedAndCovered` 做的是「**五分组 + E0 恰好铺满 79 例
     且与 golden 键集双向一致**」的守卫（照 V3a「`maths` 段被两个类共享 ⇒ 静默漏测」的教训）。
     ⚠ **测试类一条期望值都不写死**：只读 golden 的 `args` 重建现场——假服务脚本
     （`{threw,value}` / `{threw,error}` 两种 attempt）、逐字节的断点文件种子
     `seed[{name,raw}]`、取消计数器 `cancelAt` / `cancelTruthy`，两侧过**同一个序列化器**
     ⇒ 对称归一；光是 `numToStr` / `attempt` / `errorShape` / `dumpPartial` / `runEmbedAll` /
     `runEmbedQueries` / `runEmbedQueriesWithCallProjection` / `runTwiceInSameDir` /
     `stripBuiltinErrorText` / `assertEmbedCase` **十个还原构件**就占了测试类的三分之一
     ⇒ **1.44× 的测试/主代码比是九批里最高的**。
     2 条 Java-only 断言钉的是 **`segmentHash` 的两个空值口径**——**拍不进语料**：
     生成器的 `HASH_INPUTS` 全是真值，而 Node 侧真传 `null` 进 `model` / `texts` 的话产物会带
     `undefined` ⇒ 直接撞生成器纪律 **13** 的 `assertNoUndefined`。两条口径是
     `model` 为 null 时 JS 的字符串拼接折成字面量 `"null"`（**不是** `"undefined"`）、
     `texts` 里的 null 按 `Array.prototype.join` 折成**空串**（`['a', null].join('|')` 是 `"a|"`）。
     夹具 `VectorQaGolden` 2757 → **2938** 行：机械抽取串 core **81 → 109** 条
     （E 段加 **28** 条：`module.exports` 表面 + `SEGMENT_SIZE` 常量 + `class VectorQaError`
     **整段类体** + `segmentHash` / `segFile`（⚠ 两个都**模块私有** ⇒ 走 __private 补丁）
     + `embedAll` 拆 **14** 条 + `embedQueries` 拆 **8** 条；⚠ **拆成 28 条而不是一条全函数体**
     是 E 段与前几段最大的不同——`embedAll` 一个函数就有 60 行、内含**三层 try/catch
     与两个提前 return**，整段抽取会让「哪一条守卫变了」在漂移报告里看不出来），
     `assertTotal` 守住 `total == 二十一段之和 == 871`。⚠ **新增 4 个主类 / 766 行**
     （`VectorQaEmbed` **517** + `VectorQaException` **135** + `VectorQaEmbeddingPort` **62**
     + `VectorQaEmbeddingAdapter` **52**，对应 `embed.js` 的 **103 行代码** ⇒ 按整文件 134 行算
     **≈5.7×**、按代码行算 **≈7.4×**）⇒ **`embed.js` 到此整文件清零**、**红线不新增也不关闭**。
     ⚠ **后三个类原计划里都没有**：`VectorQaException` 原先被算在 `VectorQaEmbed` 里，
     实测它的 `code` / `statusCode` / `jsString()` 三件套是 **V6 的 worker 终态**与
     **V7 的错误外壳**都要复用的东西；`VectorQaEmbeddingPort` / `VectorQaEmbeddingAdapter`
     则是**语料逼出来的**——E 段那 **34 例**错误 / 取消 / 抽检路径要逐字复现
     「第 N 次调用抛错 / 第 M 次调用后取消 / `stats` 的键序」，**只有假实现能做到**
     ⇒ 必须先把 `EmbeddingService` 抽成**三方法**只读接口 `VectorQaEmbeddingPort`
     （`embeddingStatus` / `embedTexts` / `verifyEmbeddingConsistency`；⚠ 取消是
     `VectorQaEmbed.Request` 上的 `BooleanSupplier shouldCancel` 入参、`enabled` 从
     `embeddingStatus()` 读，**都不是端口方法**）。
     ⚠ **反向验证逼出四处收口**：`jsString()` 的**空 message 不带冒号**
     （`Error.prototype.toString()` 口径）、**删 `PARTIAL_DIR_NAME` 死常量**、
     `segmentHash` 的空值口径改成与 JS 逐字一致、**删 `numberOf`**
     （`configuredDim` 缺键给 **NaN** 与 JS 模板插值同形，兜 `0` 反而分叉）。
     **反向验证 118 处 → 106 RED + 6 ⓒ + 3 ⓓ + 3「变异面已消除」**（第一轮 114 处
     97 RED + 17 GREEN；那 17 条**拆成四堆**——**6 条语料缺口**（补 6 例后全部转红）、
     **6 条 ⓒ**、**3 条 ⓓ（不可达的防御分支）**、**3 处「变异面已消除」**；
     累计 **680 → 798 处** = **763 RED + 29 ⓒ + 3 ⓓ + 3 消除**，
     「跑绿先怀疑夹具」累计 **119 → 125**），
     ⚠ **ⓓ 与「消除」是本仓新立的两类处置**：ⓒ 说「测试没白写」、ⓓ 说「**代码白写了**」
     （那条防御分支结构上不可达，但**照抄不删**——删了就与 Node 的字节级形状分叉，
     且 V7 接线后 `EmbeddingService` 可能换实现）、「消除」说「**代码已经改对了**」
     （变异面在扫描之前就不存在了）；
     另记下**两条 harness 事故**（**#262**：V3b-5 那轮的孤儿扫描进程在交付后**一直活着**、
     每 25 s 把 `VectorQaCsvExport.java` 还原成旧备份 ⇒ core 编译不过，靠核对 5 个源文件 md5
     发现；`mutv4.py` 的 `RED x / y` 计数器判据写成 `endswith("RED")` **恒假**），
     见 `03-parity-testing.md` §3.37 与台账 #260–#262）/
     **批次 V6 的两个对拍类**（vector-qa 的**计算子进程**，⚠ **第一次一个批次同时给 core 与
     server 各加一个对拍类**：core 的 `VectorQaWorkerTest` **931 行**、
     **10 个 `@Test` + 1 个 `@AfterAll` 覆盖守卫** = **6** 个按 golden 分组（M1 缺件与非法运行记录
     **18** / M2 库内质检 **12** / M3 库外评测 **6** / M4 `excludedIds` **6** / M5 `matrixFile`
     三值逻辑 **3** / M6 进度节流 **7**）+ **4** 个 Java-only（CLI 三面 / **四个**水合器 /
     父死子亡探针与 `parentRefOf` 不兜底 / 等价组差分），对拍 golden 的 **M 段 52 例**；server 的
     `VectorQaWorkerLauncherTest` **425 行**、**8 个 `@Test`**，钉 fork 接缝的命令拼装
     （fat jar / exploded classes / `classPath` 为 null 三种形态）、`splitJvmArgs` 的连续空格、
     fat jar 判据、`applyChildEnvironment` 的就地净化、`tryParse` 的严格解析与
     `handleStdoutLine` 的脏行转 stderr、stderr 环形缓冲的**截尾不截头**、取消与退出码），
     见 `03-parity-testing.md` §3.38 与台账 #263–#266）/
     **批次 V7 的一个对拍类**（vector-qa 的**明细行还原层**：`VectorQaDetailRowsTest` **428 行**、
     V7 落地时 **8 个 `@Test`**、**V8 补一条后 9 个**，钉 14 张明细表的「JSON 行 ↔ 具名 record」
     往返与 `display` 投影，含「库内 `VectorQaCsvExport.detailCsv` 与库外
     `VectorQaEvaluate.detailCsv` 必须**逐字节相同**」那条 round-trip 断言、以及
     「`Json.convert` **吃不下** `toJson()` 直出的节点、明细行必须**先落盘再读回**」那条口径；
     ⚠ **V8** 补的是 `jsonValueCoversAllFourBranches`，并把 `VectorQaDetailRows.jsonValue`
     从 `private static` 抽成**包内 seam**——14 张表的列定义里没有一个 getter 交出裸 `Boolean`
     （唯一的布尔字段 `OutlierRow.looWrong` 已被列的 getter 翻成「是 / 否」文案）
     ⇒ 那三支靠语料**够不着或照不全**，只能钉对象层），
     见 `03-parity-testing.md` §3.39 与台账 #267–#272；**V8b** 另加 `VectorQaMaintenanceTest`（关停面 **9** 例，见 §3.40 与台账 #273）；**V8c** 再加 `VectorQaControllerMappingTest`（Spring 注册路径面 **6** 例，见 §3.41 与台账 #276–#277）；**V8d** 再加 `VectorQaOptionsFilterTest`（Servlet 派发面 **9** 例，见 §3.42 与台账 #279）；**V8e** 再加 `ContentTypeWriterTest`（wire 面 **9** 例，见 §3.43 与台账 #281）与 `VectorQaLogSinkTest`（关停日志面 **4** 例，见 §3.44 与台账 #282）；**V8f** 再给 `VectorQaMaintenanceTest` 补 **2** 例（关停双路径的**并发交错**面，见 §3.45 与台账 #284）；**V8g** 再给它补 **1** 例（取消对 `pumpRuns()` 的**原子性**，见 §3.46 与台账 #286）；**V8h** 再给它补 **1** 例（关停日志与 logging teardown 的**先后顺序**，见 §3.47 与台账 #288））
  - server **50** 个（用例 239 → 241 → 259 → 272 → 278 → 284 → 294 → 306 → 307 → 318 → 343 → 364 → 358 → 366 → **563** → **569** → **578** → **584** → **593** → **606** → **608** → **609** → **610**；⚠ **364 → 358 不是回归**：`NodeParityTest` 那 **6** 例读的是**工作区外**的 `/lqh/code/graph-builder/data`，那个目录已不存在 ⇒ `@BeforeAll` 里的 `Assumptions.assumeTrue(resolveDataDir() != null)` 恒假、整类 `Tests run: 0` **自跳过**，`Skipped` 计数仍是 0）：模板库契约 / 草稿归档与历史 / 资产读侧与发布申请 /
    资产维护写端点 /
    内容浏览端点 / 发布门禁 / `/quality/scan` 路由 / `/review-state` /
    `/enhance/proposals` 同步与异步 / 审核工作台三端点 / **`/reviews/apply` 路由面** /
    N07 任务表 / **`/parse-document`（含二进制通道 14 个场景）** / **`/document-triage`** /
    **`/source-model/export`** / **零依赖 xlsx 写出器** /
    **二进制解码的条件装配** / **`/deploy-targets` 与目标解析** / **`/deploy-progress` 与进度表** /
    **`JdkHttpTransport` 传输口径** / **SSH 隧道三通道** / **部署进度状态机** /
    **离线配置三级来源 + `/healthz` 的离线自检出口 + 整张 Bean 图的可解析性（批次 3A-2）** /
    **`/deploy-graph` 与 `/deploy-preview` 路由面（43 个场景）** / **服务器基线回读** /
    **`/resolve-entities` 与 `/fill-gaps` 路由面（33 个场景，批次 3B-1）** /
    ~~**`/audit` 路由面（24 个场景，批次 3B-2）**~~（🗑 已随端点下线删除） /
    ~~**`/eval-dataset` 路由面（27 个场景，批次 3C-1）**~~（🗑 已随功能整体撤回删除） /
    **`/generate` 路由面（56 个场景，批次 3C-2：录制回放 + 模型调用总量守卫）** /
    **断点缓存 36 步 + 进度表 18 步 + `/extract-progress` 路由面 12 个场景
    （批次 3D-1a：三段都是**有序脚本**，另跑 `assertStepOrder`）** /
    **`/extract` 路由面 96 个场景（批次 3D-3：`ExtractEndpointTest` 一个 `@Test`
    按 golden 顺序跑完，每例比 **11 个断言面**——HTTP 状态 / `data` 键序 / `entities` /
    `relations` / `stats` / `resume` / `mode` / `sourceModel` / `validation` /
    `cacheAfter`（遍历**全部**资产）/ `progressAfter`）** /
    **`/api/graph-builder/tools/node-review` 路由面 102 个场景（批次 3E-1：B 段 `templateSpec` 27 +
    C 段 `routes` 75，每例比 **5 个断言面**——status / contentType / bodyKeys / body 逐字 /
    `llmCalls[{system,opts,prompt}]`，模型走录制回放；夹具 `NodeReviewRoutes.java` 另守
    `llmCallCount == 60` 的**模型调用总量**）** /
    **`…/sessions/:id/audit-stream` 的 SSE 帧流 49 个场景（批次 3E-2：`AuditStreamEndpointTest`
    一个 `@Test` 按 golden 顺序跑完，每例比 **6 个断言面**——分发归属 / status / 三个响应头 /
    **帧逐字**（含 `data: ` 前缀与 `\n\n` 帧尾）/ eventTypes / `llmCalls` 集合，模型按
    **prompt 全文 sha1** 查表回放；另加 18 个 golden 表达不出来的关系型断言——两个 session id 的帧
    必须逐字相同、两条 `warning` 的相对位置必须相反、两道门禁成对成立、`?asset=` 不被读取、
    台账 #213 的特征测试。`AuditStreamControllerTest` 另钉 `readBody` 的三条折算与
    `BodyLimitFilter` 的放行例外）** /
    **vector-qa 的 xlsx 通道 40 例（批次 V2b：`PoiWorkbookReaderTest` 18 个 `@Test`，
    B1 6 例走 2D-2 那批 `sample*` 夹具、B2 17 例走 V2b 新造的 18 个 `vq-*` 夹具、
    B3 10 例是 8 条已登记分叉 + 两个 throws、B4 4 例钉 `readCsv` 拿二进制字节的口径；
    另含 5 个 Java-only 断言）+ `WorkbookReaderConfigurationTest` 3 例（默认装配 /
    同名 Bean 覆盖 / `FilteredClassLoader` 退避）** /
    **vector-qa 的 HTTP 路由面 182 例（批次 V7：`VectorQaRoutesEndpointTest` **146 行**，
    **4 道守卫（`@Order(1)`–`@Order(4)`）+ 1 个 `@TestFactory`（`@Order(5)`）** ⇒ V7 落地时
    **186 例** = 4 + 182；**V8** 又加 `@Order(6)` `intParamFoldsEmptyStringToFallback` 与
    `@Order(7)` `taskListItemFoldsFalsyActualDimToNull` ⇒ **188 例**。夹具
    `VectorQaRoutesGolden`（**1745 行**，在 `server/parity/`）按 golden 里存的
    「一串 HTTP 调用 + 每次调用后的盘上与内存状态」逐例**重建现场**，
    `VectorQaRouteSources`（**793 行**，在 `server/service/`）是 **93 条机械抽取串**在
    Java 侧的字面量副本；⚠ **只有一个端点测试类**是刻意的（取舍 ②）：embed 的
    **队列状态跨例继承**，拆成多个类会互相踩）+ `VectorQaControllerTest`（**222 行**，
    V7 落地时 **7 例**、**V8** 补 `bodyRejectsTrailingContentAfterFirstValue` ⇒ **8 例**，
    钉 Servlet 皮的 `read` / `write` / `dispatch` 三面与「第一个值之后还有 token 就拒」的
    严格 JSON）+ `VectorQaWorkerLauncherTest` 8 → **10** 例、`ServerConfigurationWiringTest`
    3 → **5**（V7）→ **8**（V8，其中 `vectorQaDataDirIsNormalized` 必须**绕开容器**直接
    `new DataPaths(properties)`——Spring Boot 的 binder 在 `String → Path` 时自己就归一过了）
    ⇒ 见 `03-parity-testing.md` §3.39 与台账 #267–#272** / Node 双跑对拍
- 双跑对拍设施：`parity/dump-golden.js`（纯函数 golden）+ `parity/drive-endpoints.js` 与
  `parity/fixture-tree.js`（route 级 golden，64 个场景）+ `parity/dump-semantic.js`（语义质检
  golden，26 段）+ `parity/dump-review-state.js`（`review-state` golden，31 个场景）+
  `parity/dump-enhance.js`（增强与审核 golden，五段 A–E：`edge-properties` / 任务注册表 /
  `propose()` 38 段 / `review-store` 22 段 / 24 个路由场景）+
  **`parity/dump-apply.js`（应用链路 golden，五段 A–E：`toRows`/`fromGraphDocument` 12 段 /
  ID 树 13 段 / 投影 15 段 / `applyReview` 19 段 / 13 个路由场景）** +
  **`parity/dump-docparse.js`（文档解析 golden，七段 A–G：`parseCsv` 22 段 /
  `parseTabularSections` 17 段 / `source-excel` 28 段 / `documentTriage` 42 段 /
  相关性评估 13 段 / 51 个路由场景 + **G 段 14 个二进制场景**）** +
  **批次 2D-2 新增的四个脚本**：`parity/build-binary-fixtures.js`（生成 14 个二进制夹具，
  确定性可重跑；⚠ 同一个脚本后来被 **V2b** 追加 18 个 `vq-*`、被 **V7** 追加 3 个
  `vq-routes*` ⇒ 现在一次跑写 **35** 个 / **841371 字节 ≈ 822KB**，**687 行**）+ `parity/node-repo.js`（三个语料脚本共用的仓库定位与 `-0` 的 key 处理）+
  `parity/nums.js`（→ `jsnums-golden.tsv` 3264 行）+ `parity/tables.js`（→
  `ssf-table-golden.tsv` 82 行，**必须先于 `ssf.js` 跑**）+ `parity/ssf.js`（→
  `ssf-golden.tsv` 9295 行） +
  **`parity/dump-deploy.js`（批次 2C-1，部署链路 golden，七段 A–G：`buildTreeRows` 14 段 /
  `buildSceneRows` 19 段 / `buildVectorRows` 10 段 / `collectSceneMaterials` 11 段 /
  `closure` 45 段 / `graph-server-baseline` 9 段 / **G 段 17 组目标解析 + 14 个路由场景**）** +
  **`parity/dump-vectorstore.js`（批次 2C-2a，向量库与 embedding golden，九段 A–I：
  响应归一化 51 段 / collection schema 与鉴权头 14 段 / 实体映射 28 段 /
  **客户端错误码矩阵与请求体 35 段** / 双游标翻页 14 段 / **store 行为 57 段** /
  向量存储契约 20 段 / embedding 纯函数 66 段 / **embedding 流程 43 段**，共 **328 个用例**）** +
  **`parity/dump-graphbackend.js`（批次 2C-2b-1 + 2C-2b-2a + **2C-2b-2b**，图后端 golden，
  九段 A–I，2549 行：客户端配置推导 24 段 / **request 错误码矩阵与 schema-task 端点 76 段** /
  **逐字 Gremlin 脚本 23 段** / 批量写入与删除 49 段 / schema 常量与只读规划 29 段 /
  `ensureSchema`-`inspectGraph`-`resetGraph` 流程 24 段 / **HugeGraph 后端主体 27 段**
  （含 7 条闭合成功路径，靠生成器内的最小内存 HugeGraph 模拟器 + 假外置向量库）/
  **Neo4j 常量层 6 段**（Cypher 逐字节 + label 白名单）/
  **I-2 段 Neo4j 写入主体 42 段**（假 driver 上的有序 `(cypher, params)` 序列 +
  `progress` 事件流 + summary + session/tx 生命周期计数；退避与索引轮询用记录型 sleeper，
  `Date.now()` 绑到语句条数上）/ 后端契约 5 段（`defer` 已撤销），
  共 **305 个用例**；`Date.now()` 绑到出站请求次数上，故 `waitTask` 的轮询次数与
  `summary.durationMs` 都可复现）** +
  **`parity/dump-offlinemodel.js`（批次 3A，离线模型适配层 + LLM 路由 golden，
  十段 A–moduleSurface：迷你路径解析器 36 段 / 错误族 19 段 / 配置归一化 33 段 /
  信封解析 33 段 / chat 53 段 / embedding 43 段 / 传输与限流 18 段 / 路由注册表 19 段 /
  `llm-client` 30 段 / 门面导出面 3 段，共 **287 个用例**。`Date.now()` / `Math.random` /
  `setTimeout` 三件套固定，出站 HTTP 全部走替身 poster 与 `http(s).request` 桩，
  故信封 `traceId`、退避序列与 `Content-Length` 都可复现。另附 `parity/node-repo.js`
  共用的仓库定位）** +
  **`parity/dump-deployer.js`（批次 2C-2c，SSH 隧道 + 部署编排 + 两个写端点 golden，
  六段 A–F：隧道三通道（`directUrl` 8 组 + `ensure` 35 组 + 单例复用）/
  `resolveDeployDocument` 15 段 / `deployGraph` 编排 44 段 / 进度状态机 8 段脚本 /
  **两个写端点 43 个路由场景** / 服务器基线回读 4 段，共 **117 个用例**。
  一次跑出 core 与 server **两份**子集；`Date` / `Math.random` / `crypto.randomBytes`
  三件套固定，`deployId` 恒为 `deploy-mw7m38vn-i`，故审计与进度时间戳都可复现）** +
  **`parity/dump-qualitytools.js`（批次 3B-1，缺口填充 + 确定性实体消解 golden，767 行，
  八段 A–H：占位符真值表 35 段 / 名称归一 60 段 / 缺口采集 34 段 / **prompt 逐字 15 段** /
  prompt 行数 15 段 / 回包解析 34 段 / 白名单套用 46 段 / 重复合并 34 段 /
  **两个端点 33 个路由场景**，共 **306 个用例**。A–G 段全是纯函数（不碰时钟、随机数、
  文件系统与网络，因此不需要注入式脚手架）；H 段把 `tools/llm-client.js` 用
  `require.cache` 抢占成假实现并逐次记录 `{prompt, system, opts}`，夹具树落在
  `<work-dir>/data` 下，绝不指向仓库里的 `data/`）** +
  **`parity/dump-graphaudit.js`（批次 3B-2，AI 质检 golden，1248 行，十三段 A–M；
  ⚠ 端点已下线 ⇒ L/M 两段的路由场景随 `graphaudit-routes-golden.json` 删除，
  A–K 的审核内核 golden（`graphaudit-golden.json`）仍随仓保留：
  `AUDIT_LIMITS` 2 段 / 资产规则 14 段 / 内容索引 13 段 / **确定性 finding 41 段** /
  preamble 14 段 / 节点与边行 19 段 / **小图 prompt 逐字 13 段** / 分治切片 32 段 /
  分批与全局 prompt 16 段 / merge 23 段 / parse 37 段 / **分治编排 23 段** /
  **`/audit` 24 个路由场景**，共 **271 个用例**。A–K 段全是纯函数；L 段用**假 `setTimeout`**
  把退避记成 `sleeps` 数组（Java 侧注入 `Sleeper` + `Runnable::run` 的 executor 同步复现）；
  M 段沿用 `require.cache` 抢占假 `llm-client`，并用**追加导出**把 Node 的模块内私有函数
  `deriveEntityTypes` / `deriveRelationTypes` 挂到副本的 `module.exports.__derive` 上。
  触发分治用最便宜的输入（**2 节点 + 1001 条平行边**），故 4 个场景各带约 60KB 的
  `requestBody`，刻意不瘦身）** +
  **`parity/dump-evaldataset.js`（批次 3C-1，图谱知识测试集 golden，907 行，十二段 A–J；
  🗑 评测数据集功能已整体撤回，生成器、两份 golden 与全部用例均已删除，本段仅作历史记录）：
  A canonical 37 段 / B 常量面 4 段 / C 资产与版本解析 21 段 / D scaffold 8 段
  （另附 `scaffoldKeys` 5 段）/ E 五类 case 15 段 / F derive 12 段 / G validate 22 段 /
  H save+load 的**有序文件系统脚本** 20 段 / I action 分派 16 段（另附 `summarize` 10 段）/
  **J `/eval-dataset` 27 个路由场景**，共 **197 个用例**。
  A–I 段全是纯函数 + 本地文件系统（模块里没有 `Date.now` / `Math.random`，
  `generatedAt` 取自 manifest 的 `published_at`）；唯一的时序依赖是 `loadEvalDataset` 的
  mtime 倒序，生成器用 `fs.utimesSync` 显式钉死；J 段的 `evals/` 目录状态是**有序脚本**
  （`reset` / `prepare` / `filesAfter` 三个开关逐场景照抄），Java 侧同样按 `@Order` 跑）** +
  **`parity/dump-generate.js`（批次 3C-2，自然语言生成 golden，824 行，四段 A–D：
  A `buildGeneratePrompt` 46 段（含 5 条「裸模板」纯文案用例，Java 的字符串常量就是从这五段
  **机器提取**的）/ B `systemPrompt` 11 段 / C 回复整形与骨架补齐 56 段 /
  **D `/generate` 56 个路由场景**，共 **169 个用例**。A–C 段直接调 Node 路由的
  **两个既有导出**（`buildGeneratePrompt` / `generateOrgDocument` 本来就在 `module.exports` 里，
  不需要「追加导出」那套手法），靠第三个形参 `llmCall` 注入捕获 `(prompt, system)` 与喂回复；
  D 段仍需沙箱（copy 路由 + symlink `tools`/`config`/`node_modules` + 在 require 路由**之前**
  用 `require.cache` 顶掉 `tools/llm-client.js`）。假 LLM 把每次调用记成
  `{prompt, system, opts, reply, throws}` ⇒ Java 侧的桩是**纯数据驱动回放**，
  两侧不会因各自手写夹具而互相掩盖。14 份模板夹具里 12 份是手写形态覆盖、
  1 份是仓库里真实的 `template.intent.v4.json`（35KB）、2 份是**缺键模板**
  （`noVersion` / `noId`，专门激活「`JSON.stringify` 丢掉 undefined 键」这条语义）。
  另加**首批两个 Python 提取脚本**（批次 3E-1 又加了第三个，见下）：`parity/emit-generate-prompt.py`（573 行）与
  `parity/emit-org-document-generator.py`（289 行）——它们**生成整个 Java 文件**，
  内嵌断言（四句 system 两两不同、通用模板的 system 是 undefined、few-shot 七键顺序、
  五个裸模板用例的切片边界），重算顺序是「先 `dump-generate.js` 刷 golden，再跑这两个脚本」）** +
  **`parity/dump-extract.js`（批次 3D-1a + **3D-3**，抽取地基与 `/extract` 路由面 golden，725 → **1351 行**，六段 A–F：
  A `chunkContent` 57 段 / B `buildExtractDigest` 24 段（21 例 + 3 个**布尔结论键**
  `pipeCollisionSame` / `maxChunksSensitive` / `chunkModeSensitive`，把「摘要的三条性质」
  也写进 golden）/ C 断点缓存 **36 步有序脚本** / D 进度表 **18 步有序脚本** /
  **E `/extract-progress` 12 个路由场景** / **F `/extract` 96 个路由场景（批次 3D-3）**，
  共 **147 → 243 个用例**（core 子集 81 例不变，routes 子集 66 → **162** 例）。
  七个函数全在 `routes/org-graph.js` 内部（不在 `module.exports` 里），
  A/B 段用「copy 路由 + 尾部 append `module.exports.__extract`」的追加导出手法。
  ⚠ **C/D/E 三段本轮改成「全声明式」**：每例把 `prepare` + `script`（C 段七个算子
  `mkdir` / `write` / `utimes` / `utimesAt` / `read` / `upsert` / `prune`）、
  `set` 步的全 5 个实参、E 段的 `setup` 都写进 golden，Java 侧是**解释器**而不是手抄夹具
  ——直接堵住 #167 那条「生成器里的脚本不进 golden」的盲区。三处不可对拍量：
  `updatedAt` 擦成 `<iso>` 且**分别记 seen / iso 两个计数**、`prune` 用 `utimesSync` 钉 mtime
  （TTL 两侧那两例把 `Date.now` 也钉成绝对值）、进度表用 `progressBase` + 每步 `at` 偏移。
  ⚠ **F 段（3D-3）沿用同一套声明式算子表**，另有三条专属纪律：①跑在**独立沙箱**
  `<workDir>/f/`（自己的 `data/`）里 ⇒ **core 子集 md5 一字未动**；②把
  `tools/graph-extractor.js` 与 `tools/llm-client.js` 两个桩在 `require(路由副本)`
  **之前**塞进 `require.cache`（整引擎打桩，不是 `_callLLM` 打桩）；③`updatedAt`
  用 `scrubIsoAny`（**按值形状擦**，不是 C 段那个只认键名的 `scrubIso`），
  且擦除与计数必须一起做）** +
  **`parity/dump-sourcebuild.js`（批次 3D-1b，源模型构建与路径前缀建树 golden，976 行，五段 A–E：
  A `fromRows` 60 例 / B `fromPathRows` 36 例 / C `validate` 20 例 /
  D `buildDocumentFromPathTree` 74 例 / E `normalize` 28 例，共 **218 个用例**、**零个 throws**。
  全是 `module.exports` 里的**公开纯函数** ⇒ 不需要 3D-1a 那套「copy 路由 + append 导出」手法，
  也**不需要 `--work-dir`**（零 I/O），因此连跑两遍逐字节相同的成本很低。
  每例记 `{args: JSON.stringify(实参数组), result: JSON.stringify(返回值)}`，
  Java 侧是**解释器**：`args()` 反解实参、把 `@template:v4` 哨兵换成真模板夹具。
  三处不可对拍量：`importedAt` / `generatedAt` 用顶层 `fixedNow` 钉住并在 Java 侧归一成 `<ts>`；
  4 例**显式传入**时间戳的走 `assertCaseRaw`（**不归一**，逐字比）；
  35KB 的 v4 模板用 `templateSentinel` 指代，不抄进 golden。
  ⚠ **首版有 9 个「用例名与内容不符」的空测**（模板传 `null` ⇒ 场景块整段跳过等），
  已全部修正，见 `03-parity-testing.md` §3.21）** +
  **`parity/dump-graphextractor.js`（批次 3D-2a + **3D-2b**，`GraphExtractor` golden，
  **2772 行**，十八段 A–R：A `nameNorm` 42 / B `coerce` 38 / C `parse` 23 / D `prompt` 11 /
  E `resolve` 24 / F `rename` 34 / G `endpoints` 14 / H `fields` 29 / I `orphans` 18 /
  J `ancestor` 21 ‖ K `llmCall` 18 / L `batch` 9 / M `pipeline` 12 / N `content` 4 /
  O `resumable` 19 / P `crossChunk` 16 / Q `repair` 24 / R `concurrency` 25，
  共 **381 个用例**、**8 个 throws**、**79 例带 logs**、K–R 八段带 `calls` / `https` /
  `offline` / `sleeps` / `throws` / `hooks` **六个断言面**。
  30 个被测方法都是 `GraphExtractor` 的实例方法 ⇒ 生成器直接 `new GraphExtractor(options)`
  调真身，**不复刻算法**；每例记 `{args, opts, result, logs}` 四件（`args` / `opts` / `result`
  都是 `JSON.stringify` 后的紧凑串），`throws` / `sleeps` 是**记录级**的键（与 `result` 平级互斥）。
  ⚠ **`opts` 必须与 `args` 分开存**——被测方法就地改写入参、`resolveArgs` 只浅拷贝 ⇒
  混在一起记下的是**后置状态**。四个 options 哨兵 + 两个 `typeMap` 哨兵 +
  关系哨兵 `@schema:miniCase` 见 `03-parity-testing.md` §3.22。
  ⚠ **K–R 八段不真出网**：Node 的 `_callLLM` 被换成按 `args.script` 逐条 `shift()` 的假实现，
  Java 侧 `GraphExtractorNetwork.RecordingOffline` 是**同一份脚本**的解释器 ⇒ 两侧喂同一串字节。
  ⚠ **R 段的口径是「机械抽取 Node 源码表达式」**（并发度在行为面**不可观测**）：正则不匹配就
  `throw`，golden 顶层落 `concurrencyExpr` / `gleaningExpr` 两个**纯字符串**。
  **`parity/dump-nodereview.js`（批次 3E-1，**577 行**，三段 A–C，产**两份** golden：
  core 侧 A 段 `fieldLines` **29 例** / server 侧 B 段 `templateSpec` **27** + C 段 `routes` **75**。
  C 段把 `tools/llm-client.js` 换成录回放桩、每例记 `{status,contentType,bodyKeys,body,llmCalls}`
  五个断言面，`llmCalls` 连 `reply` / `throws` 一起录 ⇒ Java 侧 `StubLlm` 是**纯数据驱动回放**；
  另落 `registry` / `templates`（6 资产）/ `llmCallCount`（**60**）/ `llmSystems` / `llmOpts`
  （`["{\"maxTokens\":12000}"]`）/ `fixedNow`（`2026-01-02T03:04:05.678Z`）六个顶层守卫。
  `recDeep` / `recArg` 专门**保留 undefined 的键**（`JSON.stringify` 丢键而 `Object.keys` 不丢
  ⇒ 哨兵 `__undef__`）。⚠ **生成器纪律**：Node 的 `handleGraphBuilderToolsRequest` **不 catch**
  `null` 条目引发的 TypeError ⇒ 那种用例会让生成器**挂死**、golden 刻意不覆盖（#205）。
  见 `03-parity-testing.md` §3.23）** +
  **`parity/dump-auditstream.js`（批次 3E-2，**470 行**，一段 `streams` **49 例**（台账 **#297**
  删掉 6 例代理 + 2 例 session-id ⇒ **41 例**），产 1 份 golden。
  沙箱四件套同 §3.17 的 M 段（copy 路由 + symlink `tools`/`config`/`node_modules` +
  在 require 路由**之前**用 `require.cache` 顶掉 `tools/llm-client.js`），但**打的是真的
  `handleOrgGraphRequest`**——`handleAuditStream` 没有 `module.exports` 出口，从分发入口打是
  唯一能同时覆盖「`:2435` 的路径正则」与「事件序列」的路子，假 res 因此必须同时支持
  `writeHead` / `write` / `end` / `on('close')`（`pipe` 是给 Node 侧代理分流预留的，台账 **#297**
  起那 6 例已删）。每例记 `{method,url,requestBody,recipe,requestBodyBytes,handled,
  status,headers,frames[],eventTypes,ended,payload,timeout,llmCalls[]}`，`frames` 是 `res.write`
  的**原文**。另落 `template` / `llmCallCount`（交付时 **71**，台账 **#297** 后 **69**）/ `llmSystems` / `llmOpts` /
  `auditLimits` / `streamPath` / `sseHeaders` 七个顶层守卫。⚠ **三条生成器纪律**：
  ①回放主键必须是 `promptSha1`（`promptRecord` 的头尾行不足以区分批次，会串台且仍跑绿）；
  ②9 个大图用例只记 `recipe`（`wide`/`tree`/`chain`/`pad`），Java 侧按同名配方重建并用
  `requestBodyBytes` 钉字节数；③**触发条件要先算批数**——首版用 `wide(1001)` 只切 1 批，
  「第 2 批失败」压根不可达（空测）。见 `03-parity-testing.md` §3.24）** +
  **第三个 Python 提取脚本 `parity/emit-nodereview-text.py`（**290 行**，从 Node 源码机械抽出
  整份 `core/review/NodeReviewText.java`（190 行，**手改会在下次重跑时被覆盖**）：
  `KIND_EDGE` / `KIND_DEFAULT` / `MAX_TOKENS` / `FENCE_JSON` / `FENCE` 五个常量 + 全部中文文案模板。
  ⚠ **Javadoc 里绝不能出现 `*/`**——Node 剥围栏的正则尾巴是 `\s*/gi`，照抄进注释块会**提前闭合**
  ⇒ 编译报一大串「class, interface, enum, or record expected」，所以生成器把正则**写成散文**
  （`describe()`），Javadoc 只 `{@link NodeReviewText#FENCE_JSON}`）** +
  ⚠ **反向验证共照出 61 处「预期 RED 却 GREEN」**（3D-2a 的 28 处：golden 空测 20 + J 段两例
  把 Node 的模糊匹配方向写反 + 4 处变异设计缺陷 + 2 处可证明等价；3D-2b 的 21 处：缺用例 14 +
  既有空测 3 + 不可观测 2 + 夹具记录面不全 1 + 可证明等价 3；**3D-3 的 7 处：缺用例 4 +
  可证明等价 2 + 不可观测 1**——4 处缺用例已补 5 例 golden 杀掉（段落 overlap /
  表格硬切对齐 / `isTabular` 的 `\z` / `jobId:0` 假值），3 处登记为 #202–#204；
  **3E-1 的 3 处：不可观测 1 + 可证明等价 2**，登记为 #208–#210，另有 3 条**刻意偏离** #205–#207；
  **3E-2 的 2 处：既有分叉 1 + 可证明等价 1**，登记为 #213 / #214，另有 1 条**刻意偏离** #212、
  1 条**不可观测** #215、1 条**对拍口径** #216，以及**一条真实缺陷 #211（已修）**），
  已全部修正或登记，golden 234 → 254 → **381** 例；routes golden 66 → **162** 例；
  nodereview golden **29 + 102** 例（批次 3E-1 新增）；
  auditstream golden **49** 例（批次 3E-2 新增））** +
  `NodeParityTest`（Java 侧重算比对）+ 已提交的 `golden.json` / `enhance-golden.json`（132KB）/
  `enhance-routes-golden.json`（56KB）/ **`apply-golden.json`（244KB）/
  `apply-routes-golden.json`（62KB）** / **`docparse-golden.json`（48KB）/
  `docparse-routes-golden.json`（710KB，65 个场景）** / **`deploy-golden.json`（110KB）/
  `deploy-routes-golden.json`（23KB）** / **`vectorstore-golden.json`（379KB，328 个用例）** /
  **`graphbackend-golden.json`（1.06MB / 1110680 字节，305 个用例，
  md5 `61f7b596b6d0dd84b49612ae805c5671`）** /
  **`deployer-golden.json`（229KB，59 个用例）/ `deployer-routes-golden.json`
  （135KB，58 个用例）** / ~~**`offlinemodel-golden.json`（批次 3A，287 个用例，
  md5 `667f28fa013e0fe1f9177d0b91a5e0fb`）~~ 🗑 **已随内网信封模块整体删除** / **`qualitytools-golden.json`（批次 3B-1，
  256KB，273 个用例，md5 `11fd0bd1ec53054ce998d53ecd8eded3`）/
  `qualitytools-routes-golden.json`（46KB，33 个路由场景，
  md5 `a1f8ae42187b2448cb60417a45a9f494`）** / **`graphaudit-golden.json`（批次 3B-2，
  232KB，247 个用例，md5 `37adabe2834d14fc837883a6ecee8a38`）/
  `graphaudit-routes-golden.json`（443KB，24 个路由场景，
  md5 `4d2f5fc3ec98340e17750047dd0564a3`）** / **`evaldataset-golden.json`（批次 3C-1，
  388KB / 9132 行，170 个用例，md5 `41d387e9d18856ca87bf29eeb0773c53`）/
  `evaldataset-routes-golden.json`（40KB / 301 行，27 个路由场景，
  md5 `288a290777e67f55718c4ba7c20937e5`）** / **`generate-golden.json`（批次 3C-2，
  213KB / 892 行，113 个用例，md5 `8086e54ff27727c4a2afeeb7167fff28`）/
  `generate-routes-golden.json`（291KB / 689 行，56 个路由场景，
  md5 `57813cdb2b7d40488d5cdbe850d2ca39`）** / **`extract-golden.json`（批次 3D-1a，
  124KB / 775 行，81 个用例，md5 `bbce06ee2ad5074edb644317013fb054`）/
  `extract-routes-golden.json`（批次 3D-1a + **3D-3**：68KB / 1214 行 → **730KB / 3142 行**，
  66 → **162** 个用例（C `cache` 36 / D `progress` 18 / E `routes` 12 / **F `extract` 96**），
  md5 `dc6722ae7a2ebbc47082c626fd9a6cf0`）** / **`sourcebuild-golden.json`（批次 3D-1b，
  664KB / 905 行，218 个用例，md5 `eaa7c00b6143f4efcf7890a2147cb160`）** /
  **`graphextractor-golden.json`（批次 3D-2a + 3D-2b，742KB / 2705 行，md5
  `bf06ef1d5511716cb34147816c63584a` 属删除前口径；⚠ K 段的两条离线用例已删 ⇒ 现 **379** 例、
  K 段 18 → **16**，`caseCounts` 与 `GraphExtractorGolden` 同步）** / **`nodereview-golden.json`（批次 3E-1，
  4.2KB / 4232 字节 / 153 行，29 个用例，md5 `f072c9f7a8bc779cacee6ccaf0a36975`）/
  `nodereview-routes-golden.json`（280KB / 286432 字节 / 832 行，102 个用例，
  md5 `b0c256cebca9f44c9fa155fc61b2f08e`）** / **`auditstream-golden.json`（批次 3E-2，
  372KB / 381380 字节 / 1009 行，49 个用例 / 71 次模型调用，
  md5 `55c3ad616a237eb863c9db552f1b5d5b`；**台账 #297 后为 41 个用例 / 69 次模型调用 /
  356236 字节 / 871 行 / md5 `6a6e5e68f79f90dacc5aeebec93bd5ab`**）** /
  **三份 TSV 语料（12641 行）**
- 测试 fixture：真实生产模板 `template.intent.v4.json` 与内容浏览夹具 `content.v1.json` /
  `content.v2.json`（三份都是 core / server 各一份，逐字节相同）；批次 3A / 3A-2 曾另加
  `core/src/test/resources/fixtures/offline-model.json`（2824 字节）与
  `server/src/main/resources/config/offline-model.json`（同一份字节的**运行时**副本，第三级配置
  来源，sha256 `16c252b0…74e9` 由 `ClasspathOfflineConfigStoreTest` 钉住，⚠ 内置配置共三份副本
  的纪律）——🗑 **这两份副本连同那个测试一起删除**，「改一处必须改三处」同时作废。批次 2D-2 另加
  **14 个二进制夹具**（`server/src/test/resources/fixtures/sample*.{xlsx,xls,docx,pdf}`，约 560KB）
  ——Node 的 golden 生成器与 Java 测试读**同一份字节**，否则对拍的是两个文件；
  Phase 4 批次 **V2b** 再加 **18 个 `vq-*`**（xlsx / xls）、批次 **V7** 再加 **3 个 `vq-routes*`**
  （`vq-routes.xlsx` / `vq-routes-testset.xlsx` / `vq-routes-blank.xlsx`，只被 L 段读）
  ⇒ 共 **35 个**、**841371 字节 ≈ 822KB**。
  ⚠ 两组**刻意不合并**：B 段钉 `sheet_to_json` 的**原始值**、G 段钉 `sheet_to_csv` 的
  **渲染值**，同一份字节在两边期望不同（`45306.333…` vs `"2024-01-15 08:00"`）
- **上游同步轮新增**（Node 侧 4 个 commit `1f32784` / `044e394` / `338b6c6` / `2762ce2`，
  不是新批次、0 个新端点）：主代码 6 个新文件（`core/logging/{AppLog,AppLogger}.java`、
  `core/error/JsErrorName.java`、`server/web/{RequestLogFilter,RequestContexts,OrgGraphRequestLogs}.java`）
  + 前端 1 个新文件（`web/src/utils/logger.ts`，与 Node HEAD 逐字相同）；
  配置面新增 `graph-builder.log-level`（env `LOG_LEVEL`）与 `graph-builder.slow-request-ms`
  （env `SLOW_REQUEST_MS`，默认 5000），`@Bean` 19 → **20**（+`requestLogFilter`，
  `@Order(HIGHEST_PRECEDENCE)`）；SPI 面 `SshTunnelTransport.Session` 新增
  `isListening()`（default `true`）、`SshTunnelSpec` 新增 `keepaliveCountMax`、
  `DeployOrchestrator` 新增 3 参 default 重载、`GraphDeployer` 新增 `TargetUriRefresher`
  函数式接口；错误码新增 `ORG_GRAPH_DEPLOY_BASELINE_UNAVAILABLE`（**409**）。
  **零新增依赖**（日志只用 JDK 的 `System.Logger` 做兜底门面）。
  ⚠ **重刷 7 份 golden**（生成器从删除前的副本临时取回，按 4 个 commit 逐个重跑），
  其余 24 份 md5 一字未动；新增 6 个测试类（`AppLogTest` 20 / `RequestLogFilterTest` 9 /
  `OrgGraphRequestLogsTest` 10 / `Neo4jBackendIncrementalTest` 5 /
  `GraphDeployerIncrementalTest` 2 / `DeployStepPlanTest` 5），台账 **#222–#228** + **10 条刻意偏离**（`01-module-mapping.md` §6）。
  明细见 `03-parity-testing.md` §7.25
- **上游同步轮 2 新增**（Node 侧 3 个 commit `7b1d6c1` / `935125f` / `d4dfe35`，
  不是新批次、**0 个新端点**、1 个新响应字段）：主代码 2 个新文件
  （`core/backend/PropertyRegistry.java` 180 行 ← `tools/graph-backend/property-registry.js`、
  `core/backend/ContentCheck.java` 779 行 ← `tools/graph-backend/content-check.js`），
  闭合校验从「数量对齐」升级为「数量 + 内容」；配置面新增 `graph-builder.deploy.closure-content-strict`
  （env `CLOSURE_CONTENT_STRICT`，空 = **`fail`**）、`deploy.closure-strict-leaf`
  （env `CLOSURE_STRICT_LEAF`，空 = **`fail`**）与 `deploy.hugegraph.clean-batch`
  （env `HUGEGRAPH_CLEAN_BATCH`，空 = **100**，⚠ 别调大：实测 300≈29.5s、500 超时回滚），三个键都绑成 **String** +
  `putIfFilled`（未配置时该键整个缺席，core 才回落到默认值，台账 #235）；
  `@Bean` 数不变（仍 **20**）；SPI 面 `HugeGraphClient` 新增 `readVertexFields` /
  `dropVertexProperties` / `readEdges` 三个方法；HTTP 面 `GET /deploy-preview` 的 `targets[id]`
  多一个 `content` 键（`readServerBaseline` 的返回值多带 `raw`，**不参与 diff**）。
  **零新增依赖**。⚠ **重刷 3 份 golden**（假驱动升级 5 处，台账 #230），**用例条数一条未变**，
  其余 28 份 md5 一字未动；新增 3 个测试类（`ContentCheckTest` 9 / `PropertyRegistryTest` 3 /
  `HugeGraphBackendTest` 的 `computeOrphans` 1），台账 **#230–#235** + **4 条刻意偏离**
  （`01-module-mapping.md` §6）。明细见 `03-parity-testing.md` §7.27
- **上游同步轮 3 新增**（Node 侧 3 个 commit `b840d5e` / `e8ff8d2` / `4c13a11`，
  不是新批次、**0 个新端点 / 0 个新响应字段**，上游一共只动了 6 个文件 / 11 行）：
  **无新文件、无新配置键、无新 SPI 方法、零新增依赖**，三处都落在既有实现里——
  `HugeGraphBackend` 的 `envInt("HUGEGRAPH_CLEAN_BATCH", 1000d)` → `100d`（`b840d5e`）、
  `HugeGraphClient.dropVertices` 的 `maxRounds` 由静态 `50` 改成 `ceil(initial / batch) + 20`
  且 `initial` 的计算**提到 `maxRounds` 之前**（`4c13a11`）、以及一组纯文档的实测数据同步
  （`e8ff8d2`，落 `config/config.yml.example` + 本文 §配置面 + `04-integration-guide.md` §7）。
  ⚠ **重刷 0 份 golden**：三个生成器重跑后产物与仓内 5 份 golden 逐字节相同、`caseCounts` 一条未变，
  但**这不等于行为没变**——两处真改动都落在对拍语料盲点（清理阶段假库恒空 / 最大库只 9 个顶点），
  ⇒ 补 2 条 Java-only 行为测试（`HugeGraphClientTest.dropVerticesAdaptiveMaxRounds`、
  `HugeGraphBackendTest.cleaningBatchDefaultsTo100`）并各做 1 次反向验证，
  台账 **#236–#237**，**刻意偏离无新增**。明细见 `03-parity-testing.md` §7.28
- **上游同步轮 4 新增**（Node 侧 3 个 commit `e6a6ce5` / `f07499e` / `e8b640e`，
  不是新批次、**0 个新端点**、4 处新响应字段；四轮同步里**最大的一轮**，
  上游 `f07499e` 单个 commit 就动了 24 个文件 / +2838 −77 行）：主代码 **4 个新文件**
  （`core/backend/ContentHash.java` 213 行 ← `tools/graph-backend/content-hash.js`、
  `ClosureHash.java` 626 ← `closure-hash.js`、`DeployManifest.java` 809 ← `deploy-manifest.js`、
  `VectorClosure.java` 405 ← `vector-closure.js`）⇒ core 主类 **130 → 134**，
  另 **17 个既有主类**改动（core 13 + server 4；⚠ `DeployTargets` 只改了一行注释、属 `e6a6ce5`
  不计入）：闭合校验从「数量 + 内容」扩成**摘要 / ID 集合 / 向量标量 /
  新鲜度 / 多余属性**五类且各自独立灰度；向量差异从 `changed` 一态拆成
  **`added` / `textChanged` / `metaChanged` / `unchanged` 四态**；增量固定回读服务器实际数据作基线；
  Neo4j / HugeGraph / Milvus 接入对账与清单指纹）。
  配置面新增 **6 个键**：`deploy.closure-hash-mode`（env `CLOSURE_HASH_MODE`）、
  `deploy.closure-id-set-mode`（`CLOSURE_ID_SET_MODE`）、`deploy.closure-vector-scalars`
  （`CLOSURE_VECTOR_SCALARS`）、`deploy.closure-vector-freshness`（`CLOSURE_VECTOR_FRESHNESS`）、
  `deploy.closure-props-mode`（`CLOSURE_PROPS_MODE`）五个都是空 = **`warn`** 的三态开关，
  加 `deploy.graph-manifest-path`（`ORG_GRAPH_MANIFEST_PATH`，空 = `<工作目录>/data/deploy-manifests.json`）；
  六个键都绑成 **String** + `putIfFilled`（未配置时该键整个缺席，core 才回落默认值，同 #235）。
  `@Bean` 数不变（仍 **20**）；SPI 面 `VectorStore` 新增 4 个 `CAP_*` 能力位 + `supports()` +
  4 个 default 方法（标量读写 / 新鲜度回读），`HugeGraphClient.readVertexFields` 扩成 4 参
  （多带 `__propKeys`）；HTTP 面 `GET /deploy-preview` 的 `targets[id]` 多一个 **`manifest`** 键
  （键序 `source, embeddingKey, model, dim[, rewriteAll, rewriteReason]`）、`diff.summary.vectors`
  多 `textChanged` / `metaChanged` / `pending` 三个计数、`hints` 的向量行改成
  「新增 X · 改文案 Y · 改元数据 Z · 删除 W（共 N）」，hugegraph 的部署步骤序列在 `prune`
  之后插入 **`reconcile`**（前端标签「校准向量库标量」）。**零新增依赖**。
  `e8b640e` 是 `f07499e` 的口径修正：清单只记「层级边 + `same_as` + `confusable_with`」，
  基线回读却把 `HAS_SCENE` 锚定边也算进去 ⇒ **只要图里有场景就必然多于清单** ⇒ 增量
  **永久**降级全量；Java 并入 `DeployManifest.COUNTED_EDGE_TYPES` + `countBusinessEdges`。
  `e6a6ce5`（65 files / +6445 −5175 的 docs 重排）在本仓**无对应物**（`docs/00–05` 是本仓
  自己的编号体系），只同步失效引用（`DeployTargets.java:146`、`DeployManifest` javadoc
  改指上游新路径 `docs/modules/graph-database-sync.md`），理由见 #296。
  ⚠ **重刷 5 份 golden**（四轮里最多：core 的 `deploy` / `deployer` / `graphbackend` /
  `vectorstore` + server 的 `deployer-routes`），`caseCounts` **一条未变**；假驱动升级 **7 处** +
  Java 侧镜像 **5 处**（台账 **#290**，#230 的教训第二次应验），其余 26 份未重跑。
  新增 **1 个测试类** `IncrementalClosureHardeningTest`（**21 例 / 947 行**，与上游新增的
  `tests/incremental-closure-hardening.test.js` 573 行 / 21 个 `test()` 是 **21 : 21 的 1:1 对位**），
  台账 **#290–#296** + **8 条新刻意偏离**（`01-module-mapping.md` §6：清单默认路径以进程工作目录为基准 /
  `VectorStore.supports` 能力位 / `ActualSide` 旁路 / `LongSupplier clock` 注入 /
  进 golden 的 `Map` 一律 `LinkedHashMap` / `e6a6ce5` 无对应物 /
  `withTimeout` 用 `Future.get` / `embedding == null` 时按 env 现造只读兜底实例）。
  ⚠ **用真值重刷当场揪出 3 处主代码偏差**（#292，与 #236「0 diff ≠ 没改坏」互为镜像），
  其中 `embeddingFingerprint(null)` 指纹退化会让**每次增量都全量重写向量而部署仍报成功**。
  明细见 `03-parity-testing.md` §7.29
- 本目录 6 份文档（含当时新增的 `05-model-gateway-spi.md`；🗑 该文件已随内网信封模块删除，一度剩 **5** 份；Phase 4 又补了 `05-vector-qa-migration-plan.md` ⇒ 现仍 **6** 份）+ `README.md`
- 验证结论：JDK 17.0.20.1 / Maven 3.8.7，`mvn -B test` **BUILD SUCCESS**，L1+L2 共
  **1440 个用例全绿**（core 109 类 / 1097 + server 40 类 / 343，共 149 个测试类；⚠ 内网信封删除后为 core 102 类 / 1006 + server 44 类 / 364 = **1370** 例，见 `03-parity-testing.md` §1，含
  `NodeParityTest` 在真实 `data/` 上的 6 组对拍；⚠ **上游同步轮 + #229 落盘修复之后为
  core 105 类 / 1036 + server 47 类 / 384 = 1420 例**，**上游同步轮 2 之后为
  core 107 类 / 1049 + server 47 类 / 384 = 1433 例**，**上游同步轮 3 之后为
  core 107 类 / 1051 + server 47 类 / 384 = 1435 例**（无新测试类，+2 例非 golden 行为测试），
  **Phase 4（vector-qa）合入之后为 core 131 类 / 1353 + server 57 类 / 657 = 2010 例**，
  **上游同步轮 4 之后为 core 132 类 / 1374 + server 57 类 / 657 = 2031 例**
  （+1 个测试类 `IncrementalClosureHardeningTest` / +21 例，2026-11-16 实测），
  `NodeParityTest` 的 6 例因 Node 仓挪位置而**整组跳过**，
  见 `03-parity-testing.md` §7.25 末尾的环境记录）。Spring Boot、POI 5.3.0、PDFBox 3.0.3、MINA SSHD 2.13.2 构件均已在
  本地仓库，走的是真实编译与真实依赖，不再需要早期的 `javac` + stub 脚手架。
  批次 2C-1 / 2C-2a / 2C-2b-1 / 2C-2b-2a / **2C-2b-2b** / **3A** / **3A-2** / **3B-1** /
  **3B-2** / **3C-1** / **3C-2** / **3D-1a** / **3D-1b** / **3D-2a** / **3D-2b** / **3D-3** / **3E-1** /
  **3E-2** / **V1a** / **V1b** / **V2a** / **V2b** / **V3a** / **V3b-1** / **V3b-2** / **V3b-3** / **V3b-4** / **V3b-5** / **V4** / **V5** 均**零新增依赖**（vector-qa 的存储层只用
  Jackson + JDK NIO，文本抽取层与 CSV 通道是**纯函数**、连 NIO 都不碰 ⇒ 宿主无需注册任何 SPI；
  **V2b 的 xlsx 通道用 Apache POI，但 POI 是批次 2D-2 已引入的 `<optional>` 依赖** ⇒
  仍是「零**新增**依赖」；它带来的是**第二个 SPI**：`workbookReader` Bean 覆盖点，
  装配在独立的 `WorkbookReaderConfiguration` 里、`@ConditionalOnClass(XSSFWorkbook.class)` 退避，
  宿主排除 POI 时 vector-qa 的上传端点按 `NotPorted.capability(...)` 回条件性 501；
  **V3a 回到纯 core**：数值核只用 Jackson + JDK（`Math` / `Arrays`），
  **既没有新 SPI 也没有新 Bean**，宿主升级时无需改任何装配；
  **V3b-1 同样是纯 core**：前置纯函数只用 Jackson + JDK（`Pattern` / `LinkedHashMap`），
  唯一的跨面改动是把 `core/json/JsonValues.isJsWhitespace` 从包私有改成 `public`
  （让 `parseEquivalenceText` 的分隔符扫描复用**同一份** JS 空白字符集，台账 #148 的口径）；
  **V3b-2 第三次连续纯 core**：文本体检只用 Jackson + JDK（`Pattern` / `TreeMap` / `LinkedHashMap`），
  **V3b-3 第四次连续纯 core**：易混淆 ID 对与判定汇总只用 Jackson + JDK（`LinkedHashMap` / `ArrayList` / `Map.Entry`），
  **V3b-4 第五次连续纯 core**：库内质检主体只用 Jackson + JDK（`Files` / `Arrays` / `LinkedHashMap` /
  `LinkedHashSet`），矩阵写盘走 `Files.newByteChannel` + `ATOMIC_MOVE` 改名，连新工具类都没加，
  `@Bean` 总数仍 **19**、Bean 覆盖点仍 **17**、无条件 501 仍 **0**、`/api/vector-qa/**` 仍 **404**；
  **V3b-5 第六次连续纯 core**：CSV 导出面只用 Jackson + JDK（`LinkedHashMap` 保 **11 张表**的键序），
  **零新类**（只把 `VectorQaCsvExport` 从 45 行扩到 **668** 行）；
  **V4 第七次连续纯 core**：库外评测只用 Jackson + JDK，新增 **1 个主类** `VectorQaEvaluate`
  （**1013** 行），唯一的跨面改动是把 `VectorQaCsvExport.joinTopk` 由 `private` 放宽成**包内可见**
  （`detailCsv` 委托 `toCsv`、`oos.topk` 的 getter 要调它）；
  **V5 第八次连续纯 core**：分段向量化只用 Jackson + JDK（`Files` / `Path` / `BooleanSupplier` /
  `Consumer`，`segmentHash` 走既有的 `Json.sha256Hex`、断点文件落盘复用 V1a 的
  `VectorQaStore.writeJsonAtomic` 与 `partialDir`），新增 **4 个主类 / 766 行**，
  ⚠ **零新 Bean、零新 SPI 注册**——`VectorQaEmbeddingPort` 只是一个普通接口、
  `VectorQaEmbeddingAdapter` 只是普通类，**尚未装配**（注册成 Bean 是 **V7b** 的事）
  ⇒ `@Bean` 总数仍 **19**、Bean 覆盖点仍 **17**、无条件 501 仍 **0**、`/api/vector-qa/**` 仍 **404**；
  **V6 第九次连续零新增依赖**：计算子进程只用 JDK 的 `ProcessBuilder` / `ProcessHandle` /
  `ZipFile`（`spawn` → `ProcessBuilder`、`crypto` → `SecureRandom`），新增 **5 个主类 / 1169 行**
  与 **1 个新 SPI** `VectorQaWorkerLauncher` ⇒ `@Bean` **19 → 20**、Bean 覆盖点 **17 → 18**；
  **V7 是 Phase 4 唯一一次动到端点面的一批**：`routes/vector-qa.js` 998 行整文件清零 ⇒
  **19 个端点全部实现**（端点数 **0 → 19**、全工程 **52 → 71**），新增 **12 个主类 / 3757 行**
  与 **6 个新 Bean**（`vectorQaStore` / `vectorQaEmbeddingPort` / `vectorQaJobRegistry` /
  `vectorQaService` / `vectorQaRouter` / `vectorQaMaintenance`，六个都带
  `@ConditionalOnMissingBean`）⇒ `@Bean` **20 → 26**、Bean 覆盖点 **18 → 24**；
  ⚠ **仍是零新增第三方依赖、零改 `pom.xml`**（Servlet API 与 Jackson 都是既有的，
  `VectorQaController` 只用 `HttpServletRequest` / `HttpServletResponse`）；
  **V8 是纯验证批**：零新类、零新 Bean、零新依赖、零语料改动，主代码只 **+16 行注释**
  （`VectorQaDetailRows` 抽 `jsonValue` 包内 seam、`InProcessVectorQaWorker` 修 `alive()` 竞态）；
  **V8b**（父进程关停面）零新类、零新 Bean：`VectorQaMaintenance` 装/摘 shutdown hook +
  `VectorQaJobRegistry.cancelAllInFlight()`，主代码 **+168 行**（Node 侧无对位物）；
  **V8c**（Spring 注册路径面）**只改一行注解** + 15 行警示注释（`@Bean` / 覆盖点 / 端点数一个没动）；
  **V8d**（Servlet 派发面）新增 `server/web/VectorQaOptionsFilter`（**108 行**）与第 **27** 个
  `@Bean @ConditionalOnMissingBean` ⇒ `@Bean` **26 → 27**、Bean 覆盖点 **24 → 25**
  （vector-qa **7 → 8**）、端点数仍 **19**；⚠ 用的还是既有的 `spring-web`（`OncePerRequestFilter`）
  ⇒ **仍是零新增第三方依赖、零改 `pom.xml`**（与 V7/V8/V8b/V8c 同一口径）；**V8e**（wire 面 + 关停日志面）新增 `server/web/ContentTypeWriter`（**155 行**，**全程反射**、零 `org.apache.catalina.*` import ⇒ 编译期不绑 Tomcat）+ `VectorQaLogSink` 的生产出口从 `System.Logger` 换成 **SLF4J**（**60 → 84** 行、logger 名 `com.graphbuilder.server.vectorqa` 这个**字面量不变**）⇒ `@Bean` / 覆盖点 / 端点数**一个没动**，用的还是既有的 `slf4j-api` 与 JDK 反射 ⇒ **仍是零新增第三方依赖、零改 `pom.xml`**；**V8f**（关停双路径的并发面）与 **V8g**（取消对 `pumpRuns()` 的原子性）都是**零新类 / 零新 `@Bean` / 零新依赖 / 零改 `pom.xml`**——只在既有的 `VectorQaJobRegistry` 与 `VectorQaMaintenance` 里加**逐 job 认领**（主代码 **+73 行**、测试 **+98 行 / +2 例**，Node 侧无对位物）⇒ 与 V7/V8/V8b/V8c/V8d/V8e **同一口径**（与 V7/V8/V8b/V8c/V8d 同一口径）；
  ⚠ V3b-3 唯一的跨面改动是把 `VectorQaMaths.describeValues` 的排序核**提成公共 API**
  `sortValues(double[])`（384 → 399 行）——V3b-4 的 `interVals.sort()` 会直接复用；
  ⚠ 但它新增了 `core/json/JsObjectKeys`——一个**不属于 vector-qa** 的共享工具类
  （JS 的 own-property 键序），第一个非 vector-qa 的调用方应当直接复用它（见 `04-integration-guide.md`）；
  图后端只读内核是纯函数，
  SSE 用 `HttpServletResponse.getOutputStream()` 直写、不引 `SseEmitter` / WebFlux，
  节点评审的 `NodeReview` 只用 Jackson、文案常量机器生成，路由面复用既有 `LlmClient` SPI，
  3D-3 的路由编排只用 Jackson + JDK NIO，出网走既有 `HttpTransport`，
  抽取引擎收在新 SPI `ExtractEngineFactory` 后面，
  源模型构建与路径前缀建树的六个导出只用 Jackson（纯函数、零 I/O、宿主无需注册任何 SPI），
  `GraphExtractor` 的 23 个确定性方法只用 Jackson（日志走可注入的 `LogSink`，默认 `System.Logger`），
  3D-2b 的 7 个出网方法走 3A 已收口的 `LlmClient` 抽象（`RoutedExtractorLlm` 只用
  `java.net.http` 与 Jackson；退避 / 时钟 / worker 池是三个构造参数接缝），
  抽取地基的分块与摘要只用 Jackson、断点缓存与进度表只用 JDK NIO，
  评测集的十二个导出只用 Jackson + JDK NIO（且**不需要 `LlmClient`**），
  自然语言生成的两个类只用 Jackson（模型走既有 `LlmClient` SPI，未装配 → 503），
  缺口填充与实体消解的七个纯函数只用 Jackson，
  AI 质检的五个新类只用 Jackson + JDK 并发原语（`ExecutorService` / `CompletableFuture`），
  离线模型适配层只用到 Jackson + JDK 自带的 `System.Logger`，出站仍走 `HttpTransport` SPI；
  目标解析只读 Spring 配置，向量库、embedding、HugeGraph 客户端与两个后端主体全部走自研
  `HttpTransport` SPI，其默认实现 `JdkHttpTransport` 用的是 JDK 自带的
  `java.net.http.HttpClient`；`HugeGraphBackend` 的三处运维告警用 JDK 自带的 `System.Logger`，
  以保住 `core` 的零依赖约束）。**批次 2C-2c 是 Phase 2 里唯一新增依赖的一批**：
  `org.apache.sshd:sshd-core`（2.13.2，连带 `sshd-common` + `mina-core`）以
  `<optional>true</optional>` 停在 `server`，并排掉 sshd 父 POM 强塞的
  `org.slf4j:jcl-over-slf4j`（它钉在 1.7.32，与 Spring Boot 3 管理的 2.0.16 冲突）；
  配 `@ConditionalOnClass(SshClient.class)` 退避，宿主没引时服务照常启动，
  `core` 一律不感知（详见 `04-integration-guide.md` §4 / §7）

## 8. 待宿主平台确认的开放项

1. Java 平台的 Spring Boot 版本（本工程按 3.3.5 编译，3.2+ 应可直接引入）
2. 是否复用平台已有 LLM 网关（若是，实现 `LlmClient` SPI 并注册为 Bean 即可覆盖默认实现）。
   现在有**两条内置路径 + 一条 SPI 路径**，按优先级：① 配 `graph-builder.llm.api-key` →
   走 properties 驱动的 `OpenAiCompatibleLlmClient`；② 什么都不配、只给 `DEEPSEEK_KEY` /
   `QWEN_KEY` / `LLM_*` 等环境变量 → 走 env 驱动的 `RoutedLlmClient`（与 Node 逐字对齐，
   默认路径）；③ 内网 / 信创私有接口：原「给 `MODEL_MODE=offline` 就自动切 ccbNewClient 信封」
   那条已随内置实现整体删除，改由对接团队注册 `04-integration-guide.md` §4 的 Bean 覆盖点：
   `LlmClient`（chat）+ `EmbeddingClient` / `EmbeddingRoute` 伪路由（向量化）+
   `GraphExtractor.LlmCall`（`/extract` 的出网层），要连分块与编排一起换才覆盖
   `ExtractEngineFactory`。⚠ **只覆盖 `LlmClient` 覆盖不到 `POST /extract`**，那是另一个调用点。
   ①② 的对外契约都是 `LlmClient`，3B–3E 的端点不感知差别
3. 鉴权：Node 版**不做任何认证**（依赖内网边界）。并入平台后建议由平台过滤器统一接管，
   本工程不引入认证逻辑
4. `data/` 目录归属：容器化后需挂 PVC；多副本部署时 per-asset 锁失效，需先单副本或引入分布式锁
5. ~~图数据库选型与网络出口策略~~（**批次 2C 已定**）：双后端全移植（Neo4j + HugeGraph）、
   `java.net.http.HttpClient` 直连 REST 不引 driver、SSH 隧道用 Apache MINA SSHD 做成 SPI、
   `graph-deployer` 完整移植不留 Node 分流。见 §3 批次 2C 开头
6. ~~**待宿主提供构件**：`org.apache.sshd:sshd-core`~~（**已到位**）：宿主已拉 Apache MINA
   SSHD **2.13.2**（`sshd-core` + `sshd-common` + `mina-core`）进本地仓库，批次 2C-2c 的
   隧道 SPI 不再阻塞。仍待宿主确认的是**运行时是否允许开本地监听端口**——隧道 SPI 要在
   `127.0.0.1:17687 / 18080 / 19531` 上起 `ServerSocket`，容器化后若被安全策略禁止，
   需改由宿主提供网络出口方案（SPI 化正是为了这种整体替换）
7. 部署进度表的多副本策略：`DeployProgressRegistry` 是进程内存，多副本时需网关按 `deployId`
   粘性路由，或改由宿主提供共享存储（Node 侧同样是进程内存，迁移不改语义）
8. ~~vector-qa 是否移植~~（**已定：移植**，Phase 4）+ 该批的四个决策已拍板：
   **fork JVM** 计算子进程、fat jar 场景走 **`PropertiesLauncher`**、**单副本**、
   **整条前缀一次切**。详见 `05-vector-qa-migration-plan.md` §0
9. ~~**（Phase 4 硬前置）待宿主提供 7 个构件**~~（✅ **已解除，2026-11-11 实测**）：
   `spring-boot-loader-tools:3.3.5`(464236 B)、`spring-boot-buildpack-platform:3.3.5`(289049 B)、
   `maven-common-artifact-filters:3.3.2`(58339 B)、`plexus-build-api:0.0.7`(8482 B)、
   `micrometer-observation:1.12.11`(71763 B)、`maven-shade-plugin:3.5.0`(146605 B) 六个**连 jar 都在**，
   `plexus-utils:1.1` **只有 POM 没有 jar**——⚠ 这**不是缺件**，`repackage` 对它只解析 POM。
   ⇒ `mvn -B -o -DskipTests package` **完全离线** BUILD SUCCESS（14.5 s），
   fat jar **46019817 字节 ≈ 44 MB** / `BOOT-INF/lib` **49** 个嵌套 jar。
   worker 走 `PropertiesLauncher` ⇒ **必须有 fat jar**，这条前置现在**已经满足**；
   ⚠ 而且 **`PropertiesLauncher.class` 随默认的 `JarLauncher` 布局一起打进了 jar** ⇒
   V6 **不需要改 pom**（不必切 `<layout>ZIP</layout>`），实测
   `java -cp graph-builder-server-1.0.0.jar -Dloader.main=<主类> '
   'org.springframework.boot.loader.launch.PropertiesLauncher --spring.main.web-application-type=none`
   → `Started GraphBuilderApplication in 2.365 seconds`。
   ⚠ 另：`<optional>` 的 POI 5.3.0 / PDFBox 3.0.3 / MINA SSHD 2.13.2 **都进了 `BOOT-INF/lib`** ⇒
   形态 A（独立进程）下 2D-2 与 V2b 的**条件性 501 走不到**，只有形态 B（`@Import`）才需要宿主自己引入。
   ⚠ 唯一**没验到**的是 HTTP 面：`java -jar` 时 Spring 上下文完整初始化（1419 ms）、
   `StartupReconciler` 自检正常，只在 Tomcat `bind()` 处被沙箱拦
   （`java.net.SocketException: Operation not permitted`）⇒ `04-integration-guide.md` §8 的
   `curl` 清单仍需在宿主机上跑
10. **（Phase 4）网关不得在 `/api/vector-qa/` 上重复注入 CORS 头**：Node 那三条
    （`Allow-Origin: *` / `Allow-Methods` / `Allow-Headers`）由 Java 侧原样保留以保证前端零改动，
    宿主网关若再加一遍，浏览器会因为 `Access-Control-Allow-Origin` 出现两次而**直接拒绝**
11. **（Phase 4）宿主需引入 `org.apache.poi:poi-ooxml:5.3.0`**：vector-qa 的**唯一入口**是
    上传 xlsx/csv，POI 缺席 ⇒ 上传端点条件性 501 ⇒ **整个模块不可用**
    （不像 org-graph 只影响 `/parse-document`）。另：7 天 TTL 到期即删整个任务目录，
    Java 侧新增了 `ttl-days=0` 表示**永不清理**（Node 没有这个语义，属 Java 超集），
    生产要不要设 0 由宿主定

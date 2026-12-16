# 06 — 软件设计文档（graph-builder-java）

| 项 | 值 |
| --- | --- |
| 文档版本 | 1.0 |
| 编制日期 | 2026-11-19 |
| 适用代码版本 | `com.graphbuilder:graph-builder-parent:1.0.0`（仓库 HEAD） |
| 文档状态 | 正式（与代码同源维护） |
| 主要读者 | 架构评审、后端/前端开发、测试、运维、宿主平台集成方 |

本文是 **graph-builder-java 的软件设计文档（SDD）**：从整体方案到模块细节，说明这套系统
「做什么、怎么分层、接口长什么样、业务怎么流转、数据存在哪里、每个模块负责什么、
横切关注点怎么处理」。它面向**要理解或改动本系统的人**，不重复迁移过程的历史记录
（那部分在 `docs/00` ~ `docs/05`）。

## 目录

- [1. 文档说明](#1-文档说明)
- [2. 系统概述](#2-系统概述)
- [3. 整体方案](#3-整体方案)
- [4. 领域模型与数据模型](#4-领域模型与数据模型)
- [5. 接口设计](#5-接口设计)
- [6. 业务处理流程](#6-业务处理流程)
- [7. 数据存储设计](#7-数据存储设计)
- [8. 模块设计](#8-模块设计)
- [9. 横切设计](#9-横切设计)
- [10. 质量保障与测试设计](#10-质量保障与测试设计)
- [11. 部署与运维设计](#11-部署与运维设计)
- [12. 已知限制与技术债](#12-已知限制与技术债)
- [13. 演进方向与未决项](#13-演进方向与未决项)
- [14. 附录](#14-附录)

---

## 1. 文档说明

### 1.1 目的

1. 给出一套**自洽的系统设计视图**：不依赖「Node 版原实现」这个前提也能读懂本系统。
2. 作为**改动前的设计基线**：任何新增能力都应能落到本文的某一分层/模块/流程里；
   落不进去说明设计边界需要重新讨论。
3. 作为**集成方的技术说明书**：宿主平台按第 3.4、5、9.7、11 章即可完成对接。

### 1.2 阅读路径建议

| 你是谁 | 建议先读 |
| --- | --- |
| 架构评审 | §2 → §3 → §9 → §12 |
| 后端开发（改业务） | §4 → §6 → §8 → §7 |
| 前端 / 联调 | §5 → §6 |
| 测试 | §5.5 → §6 → §10 |
| 运维 / 集成方 | §3.4 → §9.1 → §11 → §12 |

### 1.3 范围

**在范围内**：`graph-builder-core`、`graph-builder-server` 两个 Maven 模块，`web/` 前端，
`config/` 外置配置，`data/` 数据目录约定，以及与外部系统（LLM 网关、向量化端点、
Neo4j、HugeGraph、Milvus、SSH）的交互设计。

**不在范围内**：宿主平台自身的鉴权/网关/发布体系；图谱的业务语义规范
（见 `docs/intent-graph-schema-v4` 一类的上游规范）；Node 版实现细节
（仅在「刻意保留的兼容口径」处引用）。

### 1.4 与其他文档的关系

| 文档 | 定位 | 与本文的关系 |
| --- | --- | --- |
| `README.md` | 快速开始、验证状态、批次台账 | 本文是它的**结构化设计视图**；操作命令以 README 为准 |
| `docs/00-migration-plan.md` | 转换方案总纲、灰度分组、风险表 | 本文 §3.1 的三条硬约束来自它 §2.1 |
| `docs/01-module-mapping.md` | JS 源文件 → Java 类逐文件映射 | 本文 §8 讲**职责与协作**，它讲**对应关系** |
| `docs/02-api-contract.md` | 68 个端点的字段级契约 | 本文 §5 是**接口设计**，它是**字段级对照表** |
| `docs/03-parity-testing.md` | 三层验证、对拍缺陷台账 #1–#297 | 本文 §10 讲**测试设计**，它是**证据与台账** |
| `docs/04-integration-guide.md` | 三种集成形态、Bean 覆盖点、冒烟清单 | 本文 §9.7 / §11 是**设计意图**，它是**操作手册** |
| `docs/05-vector-qa-migration-plan.md` | vector-qa 域移植方案与红线 | 本文 §6.7 / §8.1.19 是**设计摘要** |
| `V9-host-runbook.md` | 真机验收手册（需 socket 的环境） | 本文 §11.6 指向它 |

### 1.5 书写约定

- 「**必须 / 不得**」表示契约级约束，改动即破坏兼容；「**建议**」表示可权衡。
- 代码引用一律给可点击路径，例如 `graph-builder-server/src/main/java/com/graphbuilder/server/store/AssetStore.java:72`。
- 「Node 侧同口径」表示该行为是为了与既有前端/既有数据保持逐字节兼容而**刻意保留**的，
  不是历史包袱；改动前必须先看 `docs/03-parity-testing.md`。
- 文中「资产」「图谱」「草稿」「版本」等术语的定义见 §4.1 与 §14.1。

---

## 2. 系统概述

### 2.1 产品定位

graph-builder 是一套**图谱资产建设与治理平台**：把组织的业务文档（Word / PDF / Excel / CSV /
纯文本）转换成**模板约束下的意图图谱**，在图谱上跑**质量流水线**（规则扫描 + 评分 +
AI 审核 + 增强提议 + 人工审核），把通过门禁的版本**部署**到图数据库与向量库供运行时消费，
并用**向量质检**域独立评估「召回素材的向量可区分度」。

它是**后端服务 + 同源前端**的一体化应用：一个 Java 进程同时提供 REST API、SSE 流、
静态前端页面与文档页面。

### 2.2 核心能力

| 能力域 | 说明 | 主要入口 |
| --- | --- | --- |
| 图谱资产管理 | 资产注册、私有模板、草稿、版本链、active 指针、审计日志、回滚 | `/api/org-graph/assets/**`、`/save`、`/publish` |
| 模板驱动校验 | 两关校验：骨架（资产校验器）+ 字段/枚举/条件必填（X6 模板校验器） | `/validate`、`/review-state` |
| 智能建图输入 | 文档解析 → 分诊 → 三条抽取通道（ID 直连 / 路径前缀 / LLM 分块） → 确定性投影 | `/parse-document`、`/document-triage`、`/extract` |
| 质量流水线 | 规则扫描、四维评分、豁免、LLM 语义质检、AI 图谱审核（SSE 流式）、增强提议、审核工作台 | `/quality/**`、`/audit-stream`、`/enhance/**`、`/reviews/**` |
| 发布治理 | 发布门禁（blockers/warnings）、审批流（发布请求 → 批准/驳回）、骤减防线 | `/release-gate`、`/publish`、`/assets/{id}/publish-requests/**` |
| 图谱部署 | 多目标（Neo4j / HugeGraph + Milvus）、增量/全量、SSH 隧道、内容级闭合校验、部署清单 | `/deploy-targets`、`/deploy-preview`、`/deploy-graph`、`/deploy-progress` |
| 语义向量化 | 端点路由、磁盘缓存、攒批并发、素材收集 | 部署链路内部；`EmbeddingService` |
| 向量质检 | 上传测试表 → 配置字段与意图 → 向量化 → 库内质检/库外评测 → 明细/导出/矩阵 | `/api/vector-qa/**`（19 个端点） |
| 内容浏览与对比 | 已发布版本的分页检索、类型分布、实体详情、版本 diff | `/assets/{id}/content`、`/entities/{nodeId}`、`/diff` |

### 2.3 角色与典型场景

| 角色 | 场景 |
| --- | --- |
| 图谱建设者 | 上传业务文档 → 自动建图 → 在编辑器里补全 → 跑质检 → 处理提议 → 提交发布 |
| 审核者 / 治理者 | 查看发布请求 → 看门禁清单与质检报告 → 批准或驳回 |
| 运维 / 平台方 | 配置图库与模型通道 → 部署图谱到 Neo4j/HugeGraph + Milvus → 看部署进度与闭合校验结果 |
| 算法 / 数据质量 | 用向量质检域评估召回素材的可区分度，导出明细做离线分析 |
| 宿主平台 | 以 starter 方式 `@Import` 复用「模板校验 + 质量评分」内核，或整体接管 Bean |

### 2.4 系统边界与外部依赖

```
                        ┌────────────────────────────────────────────┐
   浏览器 / 调用方  ───► │  graph-builder-java（单进程，默认 :3000）   │
                        │  静态前端 + REST + SSE                      │
                        └───┬───────────┬──────────┬─────────┬───────┘
                            │           │          │         │
                    本地文件系统    LLM 网关   向量化端点   SSH 隧道
                    data/（唯一     (OpenAI     (qwen /     (MINA SSHD)
                    持久化介质)     兼容)       siliconflow)     │
                                                    │      ┌────┴─────────────┐
                                                    ▼      ▼                  ▼
                                                 Milvus  Neo4j(HTTP tx)   HugeGraph(REST/Gremlin)
```

| 外部依赖 | 是否必需 | 缺席时的行为 |
| --- | --- | --- |
| 本地可写文件系统（`data/`） | **必需** | 无法启动自检 / 无法保存任何产物 |
| LLM 网关（`LLM_*` 或厂商 Key） | 可选 | 服务照常启动；抽取的 LLM 通道、`/fill-gaps`、语义质检、AI 审核、节点评审返回 503 / 降级 / 502 |
| 向量化端点（`*_EMBEDDING_*`） | 部署时需要 | 部署链路的素材向量化失败并落进进度表 |
| Neo4j / HugeGraph | 部署时需要 | `available:false`；无可用目标时 `/deploy-graph` 报 400 `ORG_GRAPH_DEPLOY_NO_TARGET` |
| Milvus | 部署到 external 向量库时需要 | 同上；Neo4j 原生向量则不需要 |
| SSH 通道（`*_SSH_HOST`） | 可选 | 留空即不建隧道，只有配了直连 URL 的目标算 available |
| POI / PDFBox | 可选（`<optional>true</optional>`） | 对应扩展名的解析返回条件性 501 |

### 2.5 非目标（明确不做）

- **不做内置鉴权与多租户**：应用自身没有登录态、没有权限模型；认证授权由宿主平台或网关承担。
- **不做数据库化的元数据存储**：资产/版本/质检产物一律落 JSON 文件（§7.1 给出理由）。
- **不做对话式建图**：`builder-agent/**` 前缀与对话建图能力已整体移除，
  残留调用落 `/**` 兜底返回 404 `ORG_GRAPH_ROUTE_NOT_FOUND`。
- **不做「结构正确但内容为空」的假成功**：能力缺失必须显式失败（501 / 503 / 502），
  这是 §3.1 的第三条硬约束。
- **不引入官方图库 SDK**：Neo4j / HugeGraph / Milvus 全部走 JDK `HttpClient` 直连 REST，
  避免与宿主平台的依赖版本冲突。

### 2.6 规模度量（HEAD 实测）

| 维度 | 数量 |
| --- | --- |
| `graph-builder-core` 主代码 | 131 个 `.java` / 58,609 行（**零 Spring 依赖**） |
| `graph-builder-server` 主代码 | 81 个 `.java` / 20,116 行 |
| 测试代码 | 207 个 `.java` / 70,463 行（core 140 / server 67），约为主代码的 0.89× |
| 测试用例 | ≈1,780 个 `@Test` / `@ParameterizedTest`（README 记录为 177 类 / 1783 例） |
| 前端 | `web/src` 70 个文件 / 22,456 行（Vite + React 18 + antd 5） |
| REST 端点 | 68 个业务端点（`/api/org-graph` 49 + `/api/vector-qa` 19）+ 探活 + 节点评审 |
| 对拍语料 | 32 份 golden（已冻结，随仓提交） |
| 文档 | README + `docs/` 7 份，约 2.4 万行 |

---

## 3. 整体方案

### 3.1 设计目标与三条硬约束

系统的第一设计目标不是「功能多」，而是**可替换性与可验证性**：它要能顶替既有 Node 版
后端上线，前端一行不改、数据一份不迁、行为可逐字节验证。由此派生三条硬约束：

| # | 约束 | 设计后果 |
| --- | --- | --- |
| 1 | **契约不变** | URL、请求/响应字段与**字段顺序**、错误码、HTTP 状态码全部冻结。⇒ JSON 用 `ObjectNode` 视图而非 POJO（§3.6-A1）、键序即契约、`Content-Type` 里分号后的空格都要保住（§5.1） |
| 2 | **数据不变** | 沿用既有 `data/` 目录结构与文件格式（两空格缩进、键序保留、UTF-8 不转义中文）。⇒ 「文件即数据库」（§7.1）、`Json` 门面统一序列化口径（§8.1.1） |
| 3 | **缺口不伪装** | 未实现/不可用的能力一律显式失败：501 `ORG_GRAPH_NOT_PORTED`（能力缺席）、503 `ORG_GRAPH_LLM_UNAVAILABLE`（模型未配）、502（远端失败）。⇒ 不允许「返回空数组当成功」 |

派生的次级目标：

- **内核可独立复用**：`graph-builder-core` 零 Spring 依赖，宿主只想要「模板校验 + 质量评分」
  时不必吞下 Spring Boot 与文件存储。
- **一切外部影响可注入**：时钟、随机数、HTTP 传输、LLM、模型路由、子进程启动器都是接口，
  测试可完全确定性地复现（§3.6-A5）。
- **可灰度、可回滚**：端点按写副作用分组切换，任何时刻切回 Node 版都不需要数据迁移
  （分组表见 `docs/02-api-contract.md` §6）。

### 3.2 架构总览

系统采用**四层 + 一个兼容层**的结构。分层的核心判据是「依赖方向单向向下」与
「纯计算与 IO 分离」。

```
┌──────────────────────────────────────────────────────────────────────────┐
│ 表现层  web/（Vite + React 18 + antd）                                    │
│   pages/GraphBuilder（手工编辑 / 自动建图 / 审核工作台）                     │
│   pages/GraphManagement（资产注册表 / 内容浏览 / 版本 diff）                 │
│   pages/VectorQa（向量质检工作台）  api/orgGraph.ts  api/vectorQa.ts        │
└───────────────────────────────┬──────────────────────────────────────────┘
                                │ HTTP（相对路径 /api/**，必须同源）
┌───────────────────────────────▼──────────────────────────────────────────┐
│ 接口层  graph-builder-server/web                                          │
│   过滤器：RequestLogFilter → BodyLimitFilter → VectorQaOptionsFilter        │
│   控制器：OrgGraphController / VectorQaController+Router /                  │
│           GraphBuilderToolsController / AuditStreamController /            │
│           HealthController / StaticExtrasController                        │
│   契约件：Api（响应壳）/ GlobalExceptionHandler / ContentTypeWriter /       │
│           NotPorted（501 出口）/ SpaResourceResolver                       │
├──────────────────────────────────────────────────────────────────────────┤
│ 服务层  graph-builder-server/service                                       │
│   OrgGraphService（资产生命周期）  QualityPipelineService（质量流水线）      │
│   ExtractService（抽取编排）       AuditStreamService（SSE 审核）           │
│   DeployService + DeployTargets + DeployProgressRegistry + DeployStepPlan   │
│   + ServerBaselineReader + SshTunnels + DeployOrchestrator（部署）          │
│   DocumentParseService / GraphToolsService / NodeReviewService              │
│   VectorQaService + VectorQaJobRegistry + VectorQaMaintenance（向量质检）    │
│   内存态注册表：EnhanceTaskRegistry / ExtractProgressRegistry /             │
│                 ExtractCacheStore                                          │
├──────────────────────────────────────────────────────────────────────────┤
│ 存储与适配层  graph-builder-server/{store,adapter,spi,config}               │
│   store：DataPaths / AssetRegistryStore / AssetStore / AssetDefinition      │
│   spi：DocumentTextExtractor(s) / WorkbookReader / XlsxWriter /             │
│        SshTunnelTransport / ExtractEngineFactory / VectorQaWorkerLauncher   │
│   adapter：POI / PDFBox / MINA SSHD / JDK HttpClient / OpenAI 兼容 LLM /     │
│            SimpleXlsxWriter / Forked JVM Worker                             │
│   config：GraphBuilderProperties + 装配（全部 @ConditionalOnMissingBean）    │
│            + StartupReconciler（启动自检）                                   │
├──────────────────────────────────────────────────────────────────────────┤
│ 领域内核  graph-builder-core（零 Spring）                                   │
│   model / template / quality / review / source / projection / triage /      │
│   extract / query / deploy / backend / vector / embedding / vectorqa /      │
│   llm / http / error / logging                                              │
├──────────────────────────────────────────────────────────────────────────┤
│ JS 语义兼容层（横切，位于 core 内）                                          │
│   json（Json / JsNumberNode / JsObjectKeys / JsonValues / Timestamps）      │
│   text（JsCollations / JsNumbers / JsUtf8 / CsvParser / SheetJsFormat /     │
│         UriEncoding）  error（JsErrorName）  http（JsUrl）                  │
└──────────────────────────────────────────────────────────────────────────┘
                    │                                │
             本地文件系统 data/                外部服务（LLM / 向量化 / Neo4j /
             （唯一持久化介质）                 HugeGraph / Milvus / SSH）
```

### 3.3 模块划分与依赖方向

| 模块 | Maven 坐标 | 职责 | 允许依赖 |
| --- | --- | --- | --- |
| `graph-builder-core` | `com.graphbuilder:graph-builder-core` | 领域模型 + **纯计算** + 出站 SPI 定义 | Jackson、slf4j-api；**不得**依赖 Spring、文件存储、任何图库 SDK |
| `graph-builder-server` | `com.graphbuilder:graph-builder-server` | HTTP 接口、装配、文件存储、外部系统适配器 | core、Spring Boot 3.3.5、POI/PDFBox/MINA SSHD（均 `<optional>true</optional>`） |
| `web` | npm 私有包 `graph-builder-web` | 前端 SPA 与独立工具页 | React 18 / antd 5 / react-router 6 / dagre / Vite 5 |

依赖规则（强制）：

1. `core` **不得**出现 `org.springframework.*`、`java.nio.file` 之外的持久化假设、
   任何具体 HTTP 实现。出站调用一律经 `core/http/HttpTransport` 这个 SPI。
2. `server` 可以做 IO、读配置、起线程、fork 子进程；但**业务判定**（校验规则、评分口径、
   闭合校验、投影算法）必须留在 `core`，`server` 只做编排与翻译。
3. 前端**不得**依赖后端的实现细节，只依赖 §5 的接口契约；前端调后端一律用相对路径
   （`web/src/api/orgGraph.ts` 的 `BASE = '/api/org-graph'`），因此页面与接口必须同源。

拆两个模块的直接收益：宿主若只想在自己的发布流程里插一道「模板校验 + 质量门禁」，
依赖 `graph-builder-core` 即可（§3.4 形态三）。

### 3.4 运行形态

| 形态 | 说明 | 装配要点 |
| --- | --- | --- |
| **一：独立 fat jar（推荐）** | 一个进程同时出 API + 前端页面 + 文档页面 | `mvn -DskipTests package` → `java -jar graph-builder-server/target/graph-builder-server-1.0.0.jar`；`web/dist` 里有 `index.html` 才托管前端，否则整体退避成纯 API |
| **二：纯 API 服务** | 前端由 nginx / 宿主网关提供 | `WEB_DIST_DIR=`（空串）显式关掉静态托管；未匹配路径继续走 404 契约 |
| **三：宿主 starter 集成** | 宿主 `@Import(GraphBuilderServerConfiguration.class)`，或只依赖 `core` | 所有 `@Bean` 都是 `@ConditionalOnMissingBean`，宿主注册同名 Bean 即整体接管（§9.7）；POI/PDFBox/SSHD 是 optional 依赖，宿主需自行引入或注册替代 Bean |

静态托管的三个挂载点（形态一）：

| 路径 | 来源目录 | 配置键 | 关闭方式 |
| --- | --- | --- | --- |
| `/`（含 SPA 深链回落） | `web/dist` | `graph-builder.web.dist-dir` / `WEB_DIST_DIR` | 置空，或目录内无 `index.html` 时自动退避 |
| `/docs/**` | `docs` | `graph-builder.web.docs-dir` / `DOCS_DIR` | 置空 |
| `/tools/**` | `web/public/tools` | `graph-builder.web.tools-dir` / `TOOLS_DIR` | 置空；**不依赖 dist 构建** |

设计要点：控制器映射（order 0）优先级高于资源 handler（order `Integer.MAX_VALUE - 1`），
所以 `/api/**` 与 `/healthz` 永远不会被静态文件盖掉；开启静态托管后未匹配路径由
`NoResourceFoundException` 抛出，`GlobalExceptionHandler` 对它与 `NoHandlerFoundException`
给出**同一个** 404 响应体，对外行为不变
（`graph-builder-server/src/main/java/com/graphbuilder/server/config/WebStaticConfiguration.java:50`）。

### 3.5 技术选型

| 领域 | 选型 | 版本 | 理由 |
| --- | --- | --- | --- |
| 语言/运行时 | JDK | 17（`maven.compiler.release=17`） | 宿主平台基线；record / sealed / 文本块够用 |
| 应用框架 | Spring Boot | 3.3.5 | 宿主生态一致；仅用 web + 装配能力，不用 Data/Security |
| JSON | Jackson（`jackson-bom` 锁版） | 2.17.2 | 需要 2.16+ 的 `Separators.Spacing` 才能对齐 `JSON.stringify` 的 `{"a":1}` 间距 |
| Excel | Apache POI（`poi-ooxml`） | 5.3.0 | 读写 xlsx/xls；`commons-codec` 被 parent pom 显式钉到 1.17.0（Boot BOM 会压到 1.16.1） |
| PDF | Apache PDFBox | 3.0.3 | 文本抽取；2.x/3.x API 差异已在适配层吸收 |
| SSH | Apache MINA SSHD（`sshd-core`） | 2.13.2 | 替代 Node 的 `ssh2`；**刻意不用 JSch**（授权与 API 稳定性更差） |
| 出站 HTTP | JDK `java.net.http.HttpClient` | 内置 | 不引 neo4j-driver / hugegraph-client / milvus-sdk，避免依赖冲突 |
| 测试 | JUnit 5 + AssertJ | 5.10.3 / 3.26.3 | 单测 + golden 对拍 |
| 前端 | Vite + React + TypeScript + antd | Vite 5 / React 18.3 / antd 5.20 | 既有前端原样迁入，构建产物 `web/dist` |
| 构建 | Maven（parent + 2 module） | compiler 3.13.0 / surefire 3.2.5 / boot 3.3.5 | `boot-jar` profile 默认激活；`-DskipBootJar` 出普通 jar |

### 3.6 关键架构决策（ADR 摘要）

| # | 决策 | 备选 | 理由与后果 |
| --- | --- | --- | --- |
| **A1** | JSON 用 `ObjectNode` **视图对象**（`GraphDocument` / `GraphNode` / `GraphEdge`），不做全字段 POJO | POJO + `@JsonProperty` | 节点上有大量编辑态字段（`position` / `review_status` / `provenance` / `_inferred`）与模板自定义属性，POJO 化会在写回时**丢字段**；且键序是契约。后果：取值必须走 `JsonValues` 助手，类型安全靠视图方法 |
| **A2** | 设立独立的 **JS 语义兼容层**（`core/json`、`core/text`、`core/error/JsErrorName`、`core/http/JsUrl`） | 直接用 Java 惯用语义 | 排序（`localeCompare`）、数字（`toFixed` / `1e21` 字面量）、UTF-8 替换粒度、对象键枚举序、真值判据都与 JDK 不同；集中在兼容层可被单测逐个钉住。后果：新增用户数据参与的序列化必须复用这层（见 §9.8） |
| **A3** | **文件即数据库**：所有持久化落 `data/` 下的 JSON/二进制文件 | 关系库 / 嵌入式 KV | 数据兼容是硬约束（约束 2），且需要「任何时刻切回 Node 版不用迁数据」。后果：并发靠 per-asset 进程内锁 + 原子写，**多副本写路径不安全**（§9.4） |
| **A4** | **纯计算内核 + SPI 边界**：`core` 只算不 IO，出站统一 `HttpTransport`，文档解码/工作簿/SSH/子进程都是 SPI | 内核直接调 HTTP 与文件 | 对拍测试注入 fake 即可确定性复现重试/超时/错误码矩阵；宿主可整体替换实现。后果：SPI 数量多（§9.7 表），装配层需要 33 个 `@Bean` |
| **A5** | **时钟与随机数注入**：`LongSupplier clock` / `DoubleSupplier random` | 直接 `System.currentTimeMillis()` | `deployId`、时间戳、审计 `at` 都要可复算才能对拍。后果：服务类构造函数多两个参数，生产装配传 `System::currentTimeMillis` / `Math::random` |
| **A6** | 长任务**同步返回 + 后台收敛 + 内存态进度表** | 消息队列 / 数据库任务表 | 契约要求 `POST` 立刻回 `{status:'started', id}`，前端轮询进度。后果：进度/任务表在**进程内存**，多副本时 POST 与轮询必须粘到同一实例（§9.4） |
| **A7** | vector-qa 的重计算 **fork 子 JVM** 执行 | 同进程线程池 | 计算密集且需要「不留孤儿、可随时强杀」；子进程环境走白名单三键（`PATH`/`JAVA_HOME`/`LANG`），使「计算过程不调模型」成为**结构性保证**。后果：需要看门狗 + 两级信号升级（SIGTERM→5s→SIGKILL），`TimeoutStopSec` 必须 > 10s |
| **A8** | vector-qa 的路由**不用 Spring MVC 逐个声明**，而是 `VectorQaController` 把整条前缀交给自研 `VectorQaRouter` | 19 个 `@GetMapping`/`@PostMapping` | 需要复刻 `:param` 段匹配、段数必须相等、`OPTIONS` 在进 `DispatcherServlet` **之前**答 204 + 三条 CORS 头。后果：`ContentTypeWriter` 反射写头、`VectorQaOptionsFilter` 独立成 Bean |
| **A9** | 所有装配 `@Bean` 一律 `@ConditionalOnMissingBean`（内置模型实现另加 `@Order`） | 固定装配 | 宿主集成时注册同名 Bean 即整体接管，不需要改本仓代码。后果：宿主覆盖 `embeddingService` 时必须自己保证 `shutdown()` 仍被触发，否则最后一批向量缓存不落盘 |
| **A10** | 业务日志走 **`core/logging/AppLog` 直出 stdout/stderr**，不套 slf4j | 统一 slf4j/logback | 行格式（`<ISO> <LEVEL> [<module>] <msg> <meta JSON>`）本身就是对拍契约，套框架会被二次加前缀。后果：`logging.level.*` **管不到**业务行，级别走 `LOG_LEVEL` / `graph-builder.log-level`；宿主接管用 `AppLog.install(Sink)` |
| **A11** | 二进制解码与工作簿读取**条件装配**（`@ConditionalOnClass` POI / PDFBox / SSHD） | 硬依赖 | 宿主排除这些依赖时服务照常启动，对应能力退化成**条件性 501**而不是启动失败。后果：全工程只剩这一处 501 出口，不得拿它做灰度回退 |

### 3.7 请求处理管线

```
请求
 │
 ├─ RequestLogFilter（@Order HIGHEST_PRECEDENCE）
 │    · 签发/回显 X-Request-Id · 记「请求开始/完成」· 慢请求 warn（SLOW_REQUEST_MS，默认 5000）
 │    · durationMs 覆盖整条链路，连 413 也能记到
 │
 ├─ BodyLimitFilter（只拦 /api/org-graph/ 前缀）
 │    · 带 Content-Length 直接按头判定（不缓冲）；分块传输边读边计数
 │    · 超限 → 413 REQUEST_TOO_LARGE；audit-stream 精确正则放行（自己限 64MB）
 │
 ├─ VectorQaOptionsFilter（只拦 /api/vector-qa 前缀的 OPTIONS）
 │    · 在进 DispatcherServlet 之前答 204 + 三条 CORS 头（固定值，同源部署）
 │
 ├─ DispatcherServlet
 │    ├─ 控制器（org-graph / vector-qa / tools / audit-stream / health）
 │    ├─ 静态资源 handler（web/dist、docs、web/public/tools；SPA 深链回落 index.html）
 │    └─ 无匹配 → NoHandlerFoundException / NoResourceFoundException
 │
 └─ GlobalExceptionHandler（@RestControllerAdvice）
      · GraphBuilderException → {success:false,error:{code,message}}(+validation/+details) + 原状态码
      · HttpMessageNotReadableException → 400 REQUEST_JSON_INVALID
      · NoHandler/NoResource → 404 ORG_GRAPH_ROUTE_NOT_FOUND（两个来源同一响应体）
      · IllegalArgumentException → 400 ORG_GRAPH_BAD_REQUEST
      · Exception → 500 ORG_GRAPH_ERROR（原始 message 透传）
      · 仅 /api/org-graph/ 前缀的失败另记一行业务日志（OrgGraphRequestLogs）
```

**设计要点**：异常翻译与失败日志被刻意拆开——`@ExceptionHandler` 只负责响应体，
`OrgGraphRequestLogs` 只负责日志，请求上下文经 `RequestContexts` 从 `RequestContextHolder`
取，避免每个端点测试都要凭空造 request 对象。

---

## 4. 领域模型与数据模型

### 4.1 核心概念

| 概念 | 定义 | 标识 | 持久化位置 |
| --- | --- | --- | --- |
| **资产（Asset）** | 一套独立治理的图谱（如「建行意图图谱」），自带私有模板、草稿、版本链 | `assetId`，正则 `^[a-z][a-z0-9-]{2,63}$` | `data/graph-assets-registry.json` + `data/graphs/org/custom/<assetId>/` |
| **模板（Template）** | 图谱的 schema 约束：节点类型、边类型、属性分节、条件必填、校验规则、起始图 | `template_id` + `template_version`；文件名去 `.json` 即 `templateKey` | 模板库 `data/graph-builder-templates/*.json`；私有副本 `<asset>/template.json` |
| **图谱文档（GraphDocument）** | 一份完整的图：`document_id` / `template_ref` / `metadata` / `nodes[]` / `edges[]` | `document_id` | 草稿、版本文件、模板的 `starter_graph` 三处同构 |
| **草稿（Draft）** | 资产的当前工作副本，可反复保存；保存即归档旧稿 | 固定文件名 | `<asset>/drafts/org-graph-draft.json`（+ `source-model.json`） |
| **版本（Version）** | 一次成功发布的**只读**快照 | `org-graph-v{N}`（单调递增） | `<asset>/org-graph-v{N}.json`（+ `.source.json` 源模型快照） |
| **manifest** | 版本链 + `active_version` 指针 + 审计日志 + 已部署版本记录 | — | `<asset>/org-graph-manifest.json` |
| **源模型（SourceModel）** | 图谱的「表格态」：规范化的行列数据，是投影器的输入，也是导出 Excel 的来源 | — | 草稿源表 / 暂存源表 / 版本源表快照 |
| **发布请求（PublishRequest）** | 审批流下的一次发布申请，含固化的文档与源模型快照 | `requestId` | manifest 内 |
| **质检报告（ScanReport）** | 一次质量扫描的 finding 列表 + 四维评分 + 摘要 | — | `<asset>/quality/scans/latest.json` |
| **增强提议（Proposal）** | 由 finding 派生的可采纳修改建议（七类任务 E01–E07） | `pp-` + sha1 指纹（稳定可复算） | `<asset>/quality/proposals/<id>.json` |
| **审核会话（ReviewSession）** | 一次人工审核的上下文与决策记录 | `reviewId` | `<asset>/quality/reviews/*.json` |
| **部署清单（DeployManifest）** | 上一轮成功部署的**模型指纹**与**应有数量**（无法从库内容反推的两类事实） | 按 `graphId` + 目标 | L2：图库内 `DeployMeta` 顶点（权威）；L1：`data/deploy-manifests.json`（兜底） |
| **向量质检任务（VectorQaTask）** | 一次「召回素材可区分度」评估的独立工作区 | `taskId` | `<data>/vector-qa/tasks/<taskId>/` |

概念间的关系：

```
模板库 ──(注册时选/复制)──► 资产.template.json
                              │
   业务文档 ──解析/分诊/抽取──► 源模型 ──投影──► 图谱文档(草稿)
                              │                  │
                              │            两关校验 + 质量流水线
                              │                  │
                              └──版本源表快照── 发布 ──► 版本(只读) ──► active 指针
                                                         │
                                                    部署(增量/全量)
                                                         │
                                     Neo4j / HugeGraph + Milvus + DeployMeta
```

### 4.2 图谱文档结构

```jsonc
{
  "document_id": "ccb-intent",
  "document_version": "1.0.0",
  "template_ref": { "template_id": "intent-graph-v4", "template_version": "1.0.0" },
  "metadata": {
    "name": "…", "status": "draft|published", "updated_at": "ISO-8601",
    "published_at": "ISO-8601", "publish_note": "…",
    "sourceDigest": "sha1:…",            // 文档与源模型的绑定摘要（G02 漂移校验用）
    "review_log": [ /* 最多保留 200 条 */ ],
    "v4ResourceRegistries": { /* 资源注册表不入图，存这里 */ }
  },
  "nodes": [
    { "id": "ccb.wealth.fund", "type": "CATEGORY",
      "properties": { /* 模板定义的字段 + 场景数组等 */ },
      "position": { "x": 0, "y": 0 },      // 编辑态：布局
      "review_status": "pending|approved", // 编辑态：审核继承
      "provenance": { /* 抽取来源标注，由 stampProvenance 写入 */ } }
  ],
  "edges": [
    { "id": "edge.hc.fund", "type": "has_child",
      "source": "ccb.wealth", "target": "ccb.wealth.fund",
      "properties": { /* 受 EdgeProperties 白名单约束 */ } }
  ]
}
```

设计要点：

- **视图而非 POJO**：`GraphDocument.wrap(ObjectNode)` / `GraphNode.of(JsonNode)` 只包装原始节点，
  未知字段与编辑态字段原样保留（决策 A1）。
- **`undefined` 与 `null` 有别**：JS 里值为 `undefined` 的键在 `JSON.stringify` 后**整个消失**，
  本系统在响应构造时逐键挑选（`copyUnlessUndefined` 一类手法），而不是塞 `null`。
- **`review_status` 与 `position` 是可继承的编辑态**：重投影时按 ID 继承，避免「跑一次增强就把
  人工审核结果冲掉」。

### 4.3 内置模板：意图图谱 V4.1

内置模板 `data/graph-builder-templates/template.intent.v4.json`（`template_id = intent-graph-v4`）
定义了本系统默认的图谱语义：

| 元素 | 取值 | 说明 |
| --- | --- | --- |
| 节点类型（4） | `ROOT` / `DOMAIN` / `CATEGORY` / `LEAF` | 单一功能节点树，层级角色由 `node_role` 表达 |
| 边类型（4） | `has_child`（层级）/ `same_as`（同义）/ `confusable_with`（易混淆）/ `related_to`（相关） | 层级用边表达，导出时派生 `parent_intent_id` / `path` |
| 属性分节（3） | `structure` / `binding` / `semantics` | 模板 `metadata.property_sections`，决定属性面板分组 |
| 校验规则 | `unique_node_ids` / `unique_edge_ids` / `no_orphan_edges` 为真，`allow_self_loop` 为假 | 骨架关（`TemplateDrivenGraphValidator`）的判据来源 |
| 布局 | `tree_edges=[has_child]`、`tree_parent=source`、`default_layout=force`、`initial_collapse_depth=2` | 前端布局与折叠初值 |
| 起始图 | 5 节点 5 边的示例（`ccb` → `ccb.wealth` → `ccb.wealth.fund` → 两个 LEAF） | 新建资产的默认内容 |
| 资源注册表 | **不入图**，存 `metadata.v4ResourceRegistries` | 刻意决策：避免资源节点污染功能树 |

模板对系统的作用链：`AssetRules` 从模板派生资产业务规则与实体/关系类型（喂给抽取器）→
`X6GraphTemplateValidator` 用模板做字段/枚举/条件必填校验 → `EdgeProperties` 用模板做边属性白名单
→ `GraphProjector` 用模板派生 `sceneType` / `relationMeta` / `capabilityMeta`。

### 4.4 ID 与派生字段规则

| 对象 | 规则 | 实现 |
| --- | --- | --- |
| 节点 ID | 层级路径式点分串（`ccb.wealth.fund.subscription`），由源表的 ID 列或路径列决定 | `IdTreeMapper` / `GraphProjector` |
| 边 ID | 层级边 `edge.hc.<段>`；关系边 `edge.<缩写>.<源>-<目标>` | `GraphProjector` |
| 图库顶点/边 ID | 由 `graphId` + 业务 ID 派生，两后端各有前缀与转义口径 | `core/backend/GraphIds` |
| 内容摘要 | `sha1` / `sha256` 前缀串（如 `sha256:edff56…`），入 `metadata.sourceDigest` 与部署指纹 | `core/model/GraphDigests`、`core/backend/ContentHash` |
| 提议 ID | `pp-` + sha1（由 `code` + 关键 values 派生，稳定可复算） | `core/quality/EnhanceProposals` |
| 部署 ID | `Date.now().toString(36)` + `Math.random().toString(36)` 后缀（时钟与随机数均注入） | `DeployService.randomSuffix` |
| 请求 ID | `req-<startedAt 的 36 进制>-<4 位随机>`；请求头带了非空 `X-Request-Id` 则原样回显 | `web/RequestLogFilter` |
| `graphId`（运行时消费用） | `org/custom/<assetId>/org-graph-v{N}`（相对 `data/graphs/` 去 `.json`） | `DataPaths.assetGraphId` |

---

## 5. 接口设计

### 5.1 通用约定

**响应壳（5 种形状，全部冻结）**

| # | 场景 | 形状 | 使用范围 |
| --- | --- | --- | --- |
| 1 | 成功 | `{"success":true,"data":{…}}` | 绝大多数端点 |
| 2 | 失败 | `{"success":false,"error":{"code":"…","message":"…"}}` | 绝大多数端点 |
| 3 | 校验失败 | 失败壳 + `"validation":{"asset":{…},"template":{…}}` | `/validate`、`/save`、`/publish`、`/review-state` |
| 4 | 门禁阻断 | 失败壳 + `"details":{"blockers":[…]}`，HTTP **409** | `/release-gate`、`/publish` |
| 5 | 专有壳 | 见下 | `/healthz`、`/api/health`、`node-review`、`audit-stream`、vector-qa 的两个 CSV |

专有壳明细：

- `GET /healthz`、`GET /api/health` → **恒三键**裸响应 `{"ok":true,"service":"graph-builder","time":"…"}`。
- `POST /api/graph-builder/tools/node-review` → 成功 `{"items":[…],"generatedAt":"…"}`；
  失败 `{"error":"一句话"}`（`error` 是**字符串**、**没有** `success` 键、**没有**错误码）。
- `POST /api/org-graph/audit-stream` → SSE 帧流（§5.6）。
- vector-qa 的 `/export` 与 `/matrix` → **裸 CSV 下载**，不套外壳。

**响应头**

| 头 | 值 | 说明 |
| --- | --- | --- |
| `Content-Type` | `/api/org-graph/*`：`application/json; charset=utf-8`（**带空格**）；`/api/vector-qa/*`：`application/json;charset=utf-8`（**不带空格**） | 两个前缀的字面量不同，都是逐字契约；靠 `web/ContentTypeWriter` 反射写 Tomcat 的 `MimeHeaders` 才保得住空格 |
| `Cache-Control` | `no-store`（SSE 例外：`no-cache`） | — |
| `X-Request-Id` | 回显或 `req-<base36>-<rand4>` | **所有**端点都有（含四个例外）；网关不得剥掉；前端 `web/src/utils/logger.ts` 打同一个 id |
| `Connection` | SSE 为 `keep-alive` | — |

**序列化口径（强制）**

- JSON 一律**紧凑**输出、UTF-8、**不转义非 ASCII**（中文原样输出）。
- 落盘的 org-graph 数据文件用**两空格缩进**；vector-qa 的任务文件用**紧凑**格式（两边不同，各自独立）。
- **键序即契约**：响应体的键顺序由构造顺序决定，不得重排；`ObjectNode` 天然保插入序。
- 浮点输出走 JS 字面量口径（`1e+21` 而不是 `1.0E21`），由 `core/json/JsNumberNode` 保证。

### 5.2 端点总览

**A. 资产与模板（`/api/org-graph`）**

| 方法 | 路径 | 用途 | 写副作用 |
| --- | --- | --- | --- |
| GET | `/assets` | 资产列表（坏模板/坏 manifest 的条目跳过，不整体 500） | 无 |
| POST | `/assets` | 注册资产（`templateKey` / `template` / `copyFrom` 三选一） | 注册表 + 资产目录 |
| PATCH | `/assets/{assetId}` | 改名称/描述 | 注册表 |
| DELETE | `/assets/{assetId}` | 删除资产（连带清空内存态提议任务） | 注册表 + 资产目录 |
| GET | `/templates` | 模板库清单（zh-CN 排序） | 无 |
| GET | `/template?asset=` | 资产生效模板 | 无 |

**B. 草稿与版本**

| 方法 | 路径 | 用途 | 写副作用 |
| --- | --- | --- | --- |
| GET | `/status?asset=` | 资产状态（manifest / 版本链 / 草稿摘要） | 无 |
| GET | `/load?asset=&version=` | 读草稿或指定版本 | 无 |
| POST | `/save` | 保存草稿（归档旧稿 + 骤减防线 + 同步源模型） | 草稿 + 历史 |
| GET | `/draft-history?asset=` | 草稿历史列表 | 无 |
| POST | `/draft-restore` | 从历史恢复草稿 | 草稿 + 历史 |
| DELETE | `/assets/{assetId}/draft` | 丢弃草稿（连带清空质量产物） | 草稿 + `quality/` |
| PUT | `/assets/{assetId}/active` | 切换 active 版本（回退即重发旧版） | manifest |
| DELETE | `/assets/{assetId}/versions/{version}` | 删除版本（active 版本不可删） | manifest + 版本文件 |
| POST | `/assets/{assetId}/versions/{version}/to-draft` | 版本回滚成草稿 | 草稿 + manifest |
| GET | `/assets/{assetId}/latest` | 最新已发布版本 | 无 |
| GET | `/assets/{assetId}/audit` | 审计日志 | 无 |

**C. 校验与发布**

| 方法 | 路径 | 用途 | 写副作用 |
| --- | --- | --- | --- |
| POST | `/validate` | 两关校验，响应 `{valid, validation:{asset,template}}` | 无 |
| POST | `/review-state` | 审核工作台的两关校验 + 待审汇总 | 无 |
| POST | `/release-gate` | 发布门禁预检（blockers / warnings / TOP 规则） | 无 |
| POST | `/publish` | 发布（审批开启时转成发布请求） | 版本 + manifest |
| GET/POST | `/assets/{assetId}/publish-requests` | 列表 / 提交发布请求 | manifest |
| POST | `/assets/{assetId}/publish-requests/{requestId}/approve` | 批准（含审批复核质检，`skipDigestCheck=true`） | 版本 + manifest |
| POST | `/assets/{assetId}/publish-requests/{requestId}/reject` | 驳回 | manifest |

**D. 质量流水线与审核工作台**

| 方法 | 路径 | 用途 | 写副作用 |
| --- | --- | --- | --- |
| POST | `/quality/scan` | 确定性扫描 + LLM 语义追加 + 服务端分页（默认 500 / 上限 2000） | `quality/scans/latest.json` |
| GET | `/quality/ignores` | 豁免清单 | 无 |
| POST | `/quality/ignores` | 增删豁免（按规则或按 finding） | 豁免文件 |
| POST | `/enhance/proposals` | 生成增强提议（支持 `async`） | `quality/proposals/*.json` |
| GET | `/enhance/proposals/task?taskId=` | 轮询异步提议任务（内存态，TTL 30 分钟） | 无 |
| GET | `/reviews` | 审核会话列表 | 无 |
| GET | `/review-session?reviewId=` | 会话详情 | 无 |
| POST | `/reviews/decide` | 提交决策（空数组 = 零改动探针，只刷 `updatedAt`） | `quality/reviews/*.json` |
| POST | `/reviews/apply` | 采纳并应用（源表补丁 → 重投影 → 复检） | **草稿 + 草稿源表 + 历史** |

**E. 建图输入（AI 链路）**

| 方法 | 路径 | 用途 | 模型依赖 |
| --- | --- | --- | --- |
| POST | `/parse-document` | 文档解析（base64：docx / pdf / xlsx / xls / csv / txt） | 无 |
| POST | `/document-triage` | 文档分诊（确定性画像 + 表头模板匹配 + 裁决矩阵） | 无 |
| POST | `/extract` | 抽取建图（三通道，见 §6.2） | 仅第三通道需要 |
| GET | `/extract-progress?jobId=` | 抽取进度轮询（内存态，TTL 30 分钟） | 无 |
| POST | `/fill-gaps` | 原文取证补缺口 | **需要**（未配 → 503） |
| POST | `/resolve-entities` | 确定性实体消解 | 无 |
| POST | `/source-model/export` | 源表导出（xlsx / csv 的 AOA → 字节） | 无 |
| POST | `/audit-stream` | **SSE** AI 图谱审核（§5.6） | 可降级（warning 事件） |
| POST | `/api/graph-builder/tools/node-review` | 单节点 AI 评审（专有壳） | **需要**（未配 → 502） |

**F. 部署**

| 方法 | 路径 | 用途 | 说明 |
| --- | --- | --- | --- |
| GET | `/deploy-targets` | 目标清单与可用性 | `available:true` 只表示**配置就绪**，不代表建连成功 |
| GET | `/deploy-preview` | 增量预演（diff / hints / manifest / content） | 只读 `data/` 与远端图库 |
| POST | `/deploy-graph` | 触发部署，**立即**返回 `{status:'started', deployId}` | 后台收敛，进度写内存表 |
| GET | `/deploy-progress?asset=&deployId=` | 轮询部署进度（缺 `deployId` → 400） | 与 `/deploy-graph` **必须同实例** |

**G. 内容浏览**

| 方法 | 路径 | 用途 |
| --- | --- | --- |
| GET | `/assets/{assetId}/content?version=&q=&type=&limit=&offset=` | 分页检索 + 类型分布 |
| GET | `/assets/{assetId}/entities/{nodeId}?version=` | 单实体详情（404 `ORG_GRAPH_ENTITY_NOT_FOUND`） |
| GET | `/assets/{assetId}/diff?from=&to=` | 版本对比（缺参数 → 400 `ORG_GRAPH_DIFF_PARAMS`） |

**H. vector-qa（前缀 `/api/vector-qa`，19 个端点）**

| # | 方法 | 路径 | `data` 形状要点 |
| --- | --- | --- | --- |
| 1 | GET | `/env` | `{enabled, provider, model, dim}` |
| 2 | GET | `/tasks` | 任务列表；**调用即触发一次惰性过期清理** |
| 3 | POST | `/tasks` | `{taskId, expiresAt, task}`；只接受 `.xlsx`，请求体上限 **20MB** |
| 4 | GET | `/tasks/{id}` | `task.json` 全部键 + 末尾追加 `activity` |
| 5 | DELETE | `/tasks/{id}` | `{taskId, deleted:true}`；要等子进程真死 |
| 6 | PUT | `/tasks/{id}/config` | 非 dryRun `{task, validation, preview}`；dryRun 另有 `config`/`intent` |
| 7 | PUT | `/tasks/{id}/intent` | `{task, validation, intent}` |
| 8 | POST | `/tasks/{id}/embed` | `{task, position}`（入向量化队列） |
| 9 | POST | `/tasks/{id}/cancel` | `{embedding:boolean, testsets:number, runs:number}` |
| 10 | POST | `/tasks/{id}/runs` | `{runId, status, position}`（入质检队列，fork 子进程） |
| 11 | GET | `/tasks/{id}/runs/{runId}` | run 文件全部键 + 末尾 `progress`、`position` |
| 12 | GET | `/tasks/{id}/runs/{runId}/items` | `{check, page, pageSize, total, columns:[{key,label}], rows}` |
| 13 | GET | `/tasks/{id}/runs/{runId}/export` | **CSV 下载**（裸响应） |
| 14 | GET | `/tasks/{id}/matrix` | **CSV 下载**（流式，带 `Content-Length`） |
| 15 | POST | `/tasks/{id}/testsets` | 上传库外测试集（`.xlsx` / `.csv`） |
| 16 | POST | `/tasks/{id}/testsets/{tsId}/evaluate` | `{runId, status, position}` |
| 17 | PUT | `/tasks/{id}/equivalence` | `{equivalence, warnings?}` |
| 18 | GET | `/tasks/{id}/equivalence/suggest` | 等价组建议 |
| 19 | POST | `/tasks/{id}/clone` | `{taskId, expiresAt, task}` |

`position` 的口径：**0 = 正在执行**，`n = 队列里第 n 位`。

**I. 其他**

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/healthz`、`/api/health` | 探活，恒三键裸响应 |
| GET | `/`、`/docs/**`、`/tools/**` | 静态托管（§3.4） |
| ANY | `/api/org-graph/**` 未匹配 | `/**` 兜底 → 404 `ORG_GRAPH_ROUTE_NOT_FOUND` |
| ANY | `/api/vector-qa/**` 未匹配 | 由 `VectorQaRouter` 兜底 → 404 |

### 5.3 参数解析规则

| 规则 | 说明 |
| --- | --- |
| **资产解析** | `body.asset` 优先，其次 `?asset=`；两者都空则回落「注册表第一个资产」；解析失败 → 404 `ORG_GRAPH_ASSET_NOT_FOUND`。⚠ 抽取链路里**摘要键用原始值**（缺省是空串），**缓存目录用解析后的资产**，两者刻意不同 |
| **空请求体** | 写端点的 `body` 一律可选（`@RequestBody(required=false)`），空体等价于 `{}` |
| **字符串归一** | `String(x \|\| '')` 语义：`"" / 0 / false / null` 都归空串；`scope` 一类字段是**严格相等**判定，不 trim |
| **路径变量** | `{assetId:[a-z0-9-]+}`、`{version:[a-z0-9-]+}` 用正则约束，目录穿越卡在版本名正则 `^org-graph-v\d+$` |
| **分页** | `limit` 默认 500 / 上限 2000，`offset` 默认 0；vector-qa 明细另有 `pageSize` |
| **布尔开关** | `gleaning !== false`（严格比较）⇒ `null / 0 / '' / 'false'` 都算「开启」 |

### 5.4 典型接口示例

**保存草稿**

```http
POST /api/org-graph/save
Content-Type: application/json

{ "asset": "ccb-intent", "document": { "nodes": […], "edges": […], "metadata": {…} },
  "sourceModel": {…}, "force": false }
```

```json
{ "success": true, "data": { "saved": true, "asset": "ccb-intent", "nodes": 412,
  "edges": 517, "previousArchivedAs": "draft-2026-11-19-09-12-03-481-a7k2-9n.json",
  "validation": { "asset": {…}, "template": {…} } } }
```

失败（骤减防线）：HTTP 400 + `ORG_GRAPH_DRAFT_SHRINK_GUARD`，message 里给出原节点数、
新节点数与「原草稿已归档到草稿历史」的提示；调用方确认后可带 `force:true` 重试。

**触发部署**

```http
POST /api/org-graph/deploy-graph
{ "asset": "ccb-intent", "version": "org-graph-v3", "mode": "incremental",
  "targets": ["hugegraph-prod", "neo4j-prod"] }
```

```json
{ "success": true, "data": { "status": "started", "deployId": "m3k9x2a1b7c" } }
```

随后前端轮询 `GET /deploy-progress?asset=ccb-intent&deployId=m3k9x2a1b7c`，
拿到 `{status, steps:[{phase,status,label,done,total,labels,detail}], targets:{…}}`；
步骤对象的**键序与数组下标**都是前端渲染契约。

**质量扫描**

```http
POST /api/org-graph/quality/scan
{ "asset": "ccb-intent", "scope": "draft", "filters": { "severity": ["error","warning"] },
  "offset": 0, "limit": 500, "llm": true }
```

响应 `data` 含：报告本体（finding 列表 + `score` + `summary`）、LLM 语义追加项、
分页回显、`filters` 回显、规则清单、豁免存储、源表来源标注、`cacheHit`（**命中时才出现该键**，
位置在 `changes` 之后）、`semantic`（`{llmAvailable, promptVersion, rules[]}`）。

### 5.5 错误码体系

**分层**

| 层 | 载体 | 说明 |
| --- | --- | --- |
| 对外错误码 | `core/error/ErrorCodes`（`ORG_GRAPH_*` 为主，另有 `REQUEST_TOO_LARGE` / `REQUEST_JSON_INVALID` / `DATA_PARSE_INVALID`） | 前端按 `code` 分支，**重命名即破坏契约** |
| 内部错误码 | `RemoteServiceException.code`（如 `MV_HTTP_408`、`HG_TASK_FAILED`、`MV_TIMEOUT`） | 只在服务端内部分支（如 Milvus 遇 408 批大小减半重试），对外仍翻成 `500 + ORG_GRAPH_ERROR + 原始文案` |
| 异常载体 | `GraphBuilderException(code, message, statusCode=400)`，可挂 `validation` / `details` | 实现 `JsErrorName`，日志里的 `error.name` 是 `Error` 而不是 Java 类名 |

**状态码约定**

| HTTP | 典型错误码 | 触发场景 |
| --- | --- | --- |
| 400 | `ORG_GRAPH_ASSET_REQUIRED` / `TEMPLATE_REQUIRED` / `DOCUMENT_REQUIRED` / `VERSION_INVALID` / `DEPLOY_MODE_INVALID` / `DATA_PARSE_INVALID` / `REQUEST_JSON_INVALID` | 参数缺失或非法 |
| 404 | `ORG_GRAPH_ASSET_NOT_FOUND` / `VERSION_NOT_FOUND` / `DRAFT_MISSING` / `REVIEW_NOT_FOUND` / `TASK_NOT_FOUND` / `PROGRESS_NOT_FOUND` / `ENTITY_NOT_FOUND` / `ROUTE_NOT_FOUND` | 资源不存在（**含**进度表 TTL 过期） |
| 409 | `ORG_GRAPH_RELEASE_GATE_BLOCKED`（带 `details.blockers`）、`ORG_GRAPH_DEPLOY_BASELINE_UNAVAILABLE` | 门禁阻断；增量缺基线（**刻意不静默降级为全量**） |
| 413 | `REQUEST_TOO_LARGE` | 请求体超限（org-graph 由 `BodyLimitFilter`，vector-qa 由 `VectorQaRouteContext.body()`） |
| 422 | `ORG_GRAPH_PARSE_NO_TEXT` | 文档解析成功但抽不出文本（如扫描件 PDF） |
| 500 | `ORG_GRAPH_ERROR` / `MANIFEST_CORRUPT` / `MANIFEST_UNREADABLE` / `VERSION_FILE_MISSING` / `TEMPLATE_MISSING` | 服务端/数据损坏 |
| 501 | `ORG_GRAPH_NOT_PORTED` | **能力缺席**；全工程只剩 `DocumentParseService` 一处**条件性**出口（宿主排除 POI/PDFBox 时） |
| 502 | `ORG_GRAPH_EXTRACT_ALL_FAILED`、`*_TUNNEL_FAILED`、node-review 的裸 `{"error":"AI 审核服务调用失败：…"}` | 远端/子任务失败 |
| 503 | `ORG_GRAPH_LLM_UNAVAILABLE` | 模型通道未配置 |

**设计要点**

- **500 兜底透传原始 message**：`GlobalExceptionHandler.onUnexpected` 用 `error.getMessage()`，
  这是为了与既有前端行为一致；因此**不得**把内部细节包装成对用户无意义的文案。
- **门禁相关的码是「清单元素」而不是 HTTP 错误**：`QUALITY_SCAN_ERROR`（blocker）、
  `QUALITY_SCAN_WARNING`、`QUALITY_SCAN_UNAVAILABLE`、`TEMPLATE_UNAVAILABLE`、
  `ASSET_VALIDATION_FAILED`、`TEMPLATE_VALIDATION_FAILED` 出现在 `blockers[]` / `warnings[]` 里。
- **两个端点没有错误码**：`audit-stream`（状态码恒 200，失败只靠事件）与 `node-review`
  （裸 `{"error":"一句话"}`，自己吃掉所有异常，避免被翻成标准壳后前端读不到原因）。

### 5.6 流式接口设计（SSE）

`POST /api/org-graph/audit-stream` 是系统唯一的流式端点，用于 AI 图谱审核。

| 设计项 | 取值 | 理由 |
| --- | --- | --- |
| 状态码 | **恒 200** | 响应头在任何校验**之前**就发出，此后失败无法改状态码 |
| Content-Type | `text/event-stream; charset=utf-8`（带空格，走 `ContentTypeWriter`） | 逐字契约 |
| 帧格式 | `data: <紧凑 JSON>\n\n`，逐帧 flush | — |
| 请求体上限 | **64MB，且不走 `BodyLimitFilter`**（精确正则放行，控制器自己折算） | 若照 1MB 拦会变成 413 + 标准壳，与契约分叉 |
| 网关要求 | `proxy_buffering off` | 否则前端拿不到进度 |

事件类型与序列（**序列即契约**，golden 逐帧比字节）：

| `type` | 形状 | 何时发 |
| --- | --- | --- |
| `progress` | `{type,current,total,step}` | 起手一帧 `{0,1,"规则检查完成，启动语义审查…"}`；大图路径另有 `{0,N,"分批并行审查中"}` → `{k,N,"已完成 k/N 批"}` → `{N,N,"跨批一致性汇总中"}` |
| `findings` | 一批确定性/AI 发现 | 空批**不推帧**（门禁是 `ok && findings.length`） |
| `merged` | 跨批汇总结果 | — |
| `warning` | `{type,message}` | 模型不可用 / 部分批次失败 / 回包解析失败 |
| `error` | `{type,message}` | **只有一种**：`缺少图谱文档`；发完立刻结束流 |
| `done` | 结束标记 | **唯一的正常结束判据** |

两条路径：小图 `coverage=full`；大图 `coverage=batched`（分片 + 并行 + 跨批汇总）。
两处刻意保留的次序差异：小图「模型抛错」时 `warning` 在 `merged` **之前**，
「回包解析失败」时 `warning` 在 `merged` **之后**——前端两种次序都要能吃。

失败语义（**fail-open**）：资产/模板失败 ⇒ 零事件断流（客户端拿到 200 + 头 + 空 body）；
模型不可用 ⇒ `warning` 事件，确定性发现照交；既不 503 也不 502。

### 5.7 异步任务与轮询模式

系统有三套彼此独立的异步模式，共同点是「POST 立即返回 + 内存态登记 + GET 轮询」：

| 模式 | 签发者 | 登记处 | 生命周期 | 多副本约束 |
| --- | --- | --- | --- | --- |
| 抽取进度 | `POST /extract`（`jobId` 可由调用方带入） | `ExtractProgressRegistry` | TTL 30 分钟；查询时惰性清理 | `/extract-progress` 必须与 `/extract` 同实例，否则 404 |
| 增强提议任务 | `POST /enhance/proposals?async` | `EnhanceTaskRegistry` | TTL 30 分钟；进度回调兼作心跳；资产删除时清空 | `/enhance/proposals` 与其 `/task` **必须同切** |
| 部署作业 | `POST /deploy-graph` → `deployId` | `DeployProgressRegistry` | 进程内；作业跑在 `graph-deploy-N` 线程 | `/deploy-graph` 与 `/deploy-progress` **必须同实例** |
| vector-qa 作业 | `POST /tasks/{id}/embed`、`/runs`、`/evaluate` | `VectorQaJobRegistry`（**两条全局串行队列**） | 任务文件 7 天 TTL；队列态在内存 | 不可与 Node 版双跑（两侧 prune 会互删任务目录） |

设计要点：

- **队列用 `ArrayList` 而不是 `ExecutorService`**：`position` 的定义是 `queue.indexOf(job) + 1`，
  线程池的内部队列既取不到 index 也拿不到「正在执行的那个」。
- **串行 = 同时最多 1 个**：`pumpEmbed` / `pumpRuns` 的第一句都是「有活跃作业就返回」，
  作业结束后在 `finally` 里再 pump 一次。
- **取消分两半**：排队中的作业立刻写终态；正在执行的只置标志（向量化在下一段停、
  子进程收 SIGTERM），终态由收尾逻辑补写。
- **`poll()` 返回深拷贝**：避免调用方改到内存态。

### 5.8 请求体限制与 CORS

| 范围 | 上限 | 实现 |
| --- | --- | --- |
| `/api/org-graph/{save,parse-document,extract,document-triage,validate,publish,resolve-entities,fill-gaps,review-state,release-gate,source-model/export,quality/scan,…}` | **64MB** | `BodyLimitFilter` 的 `LARGE_BODY_PATHS` 白名单 |
| 其余 `/api/org-graph/*` | **1MB** | 同上 |
| `POST /api/org-graph/audit-stream` | **64MB**，但**不走过滤器** | 控制器自行折算 |
| `/api/vector-qa/**` | **20MB** → 413 `REQUEST_TOO_LARGE` | `VectorQaRouteContext.body()` |
| `POST /api/graph-builder/tools/node-review` | **无上限** | 过滤器只拦 `/api/org-graph/`；要限流得在网关加 |
| multipart | `max-file-size` / `max-request-size` = 64MB | Spring 配置 |

实现细节：带 `Content-Length` 的请求直接按头判定（**不缓冲**）；分块传输边读边计数。
Tomcat 的 `max-swallow-size: -1` 保证返回 413 后仍把客户端剩余请求体吞掉，
否则连接被 RST、前端拿不到错误体。

CORS：同源部署，**不配 allowed origins**。`/api/vector-qa` 的 `OPTIONS` 由
`VectorQaOptionsFilter` 在进 `DispatcherServlet` 之前答 **204 + 三条固定 CORS 头**；
网关**不得**再 `add_header` 补（重复头会被浏览器直接拒）。`/api/org-graph/*` 的 52 个端点
没有 OPTIONS 特判，过滤器也不替它们答（`shouldNotFilter` 双重把关）。

### 5.9 契约冻结与变更管理

- **冻结面**：URL、方法、字段名、**字段顺序**、错误码、状态码、响应头字面量、
  中文文案、SSE 事件序列、落盘文件格式与键序。
- **允许的变更**：只加键不改既有键语义（历史上 `deploy-preview` 加 `targets[id].content`、
  `manifest` 两键即属此类）；但**逐字节比对响应体的客户端**（网关录制回放、契约测试）需要同步。
- **变更流程（强制）**：改契约 → 同步 `docs/02-api-contract.md` → 更新/重刷 golden →
  `mvn -B test` 全绿 → 在 `docs/03-parity-testing.md` 台账登记。
- **禁止**：为了「更好的措辞」改写面向运维的中文失败文案（这些串会原样进部署进度、
  审计日志与预演响应）。

---

## 6. 业务处理流程

### 6.1 资产生命周期

```
                 POST /assets（注册：选 templateKey / 复制已有资产 / 直接给模板）
                            │
                            ▼
   ┌──────────────────  草稿态（drafts/org-graph-draft.json）  ◄──────────────────┐
   │                        │  ▲                                                 │
   │  POST /save            │  │ 版本回滚 to-draft / 草稿恢复 draft-restore        │
   │  （归档旧稿 + 骤减防线） │  │                                                 │
   │                        ▼  │                                                 │
   │              POST /validate · /review-state · /release-gate                  │
   │                        │                                                     │
   │                        ▼                                                     │
   │        ┌── 审批关闭（REQUIRE_PUBLISH_APPROVAL=false）──► POST /publish ──┐     │
   │        │                                                                │     │
   │        └── 审批开启（默认 true）──► POST /publish-requests（固化快照）    │     │
   │                                     │                                   │     │
   │                        approve ─────┤───── reject                        │     │
   │                          │          │        └──► 状态 rejected（终态）   │     │
   │                          ▼          ▼                                    │     │
   └──────────────────  版本态 org-graph-v{N}（只读）+ active_version 指针 ◄────┘     │
                              │                                                    │
                              ├── PUT /assets/{id}/active  → 回退（重发旧版为 active）│
                              ├── DELETE /assets/{id}/versions/{v}（active 不可删）  │
                              └── POST /deploy-graph → 图库 + 向量库                 │
```

状态与不变量：

| 不变量 | 保证方式 |
| --- | --- |
| **单 active 版本**（无 alias 灰度） | manifest 的 `active_version` 是唯一指针；回退 = 把旧版重新指向 active |
| **版本文件只读** | 发布后不再改写；改内容只能回滚成草稿再发新版 |
| **草稿历史有限** | `draft-history-keep`（默认 10）；超出即淘汰最旧 |
| **骤减防线** | 新草稿节点数 < 原一半且原 ≥ 10 → 400 `ORG_GRAPH_DRAFT_SHRINK_GUARD`，除非 `force:true`；原草稿**已先归档**，可恢复 |
| **manifest 损坏不按空 manifest 继续** | 先备份现场再报 `ORG_GRAPH_MANIFEST_CORRUPT`（否则后续保存会把真实版本列表整体覆盖） |
| **审计可追** | manifest 的审计日志记录发布/审批/切 active/删除/部署等事件，`deployedVersions` **只写 `status=='ok'` 的目标** |

### 6.2 建图输入流程（文档 → 图谱）

```
① 上传/粘贴                     ② 分诊                       ③ 抽取（三通道，次序即契约）
POST /parse-document     ──►   POST /document-triage   ──►   POST /extract
 · base64 或纯文本               · 确定性画像                    ┌─ 通道1：ID 直连（零 LLM）
 · 按扩展名选解码器               · 表头 ↔ 模板匹配                │   源表含「功能ID + 上级功能ID」外键列对
   xlsx/xls → POI（渲染值 w）     · 裁决矩阵 + 相关性归一           │   ⇒ mode:'id-tree'，树是精确 join 出来的
   docx     → POI                · 输出「该用哪条通道」的建议       ├─ 通道2：路径前缀降级（零 LLM）
   pdf      → PDFBox                                             │   无上级列但有「功能ID + 功能菜单路径」
   csv      → 严格 CSV 状态机                                     │   ⇒ mode:'path-tree'，按路径段建树
   txt/md   → 原文                                                └─ 通道3：LLM 分块抽取
 · 抽不出文本 → 422 PARSE_NO_TEXT                                     未配模型 → 503 LLM_UNAVAILABLE
 · 宿主排除 POI/PDFBox → 条件性 501                                    全部块失败 → 502 EXTRACT_ALL_FAILED
```

**通道 3（LLM 分块抽取）内部流程**

```
content ──► ExtractChunker.chunk(4000, overlap 400, maxChunks∈[10,80], isTabular)
        ──► 逐块构造 doc{id:"<fileName>#chunkN", title, content}
        ──► ExtractDigests.build(asset原始值, content, maxChunks, mode)  ⇒ sha1 摘要
        ──► ExtractCacheStore.read(assetId, digest)                     ⇒ 断点续跑
        ──► GraphExtractor（并发 5，gleaning 二次扫描默认开启）
             · 每块结果 upsert 进 <asset>/drafts/extract-cache/<sha1>.json（TTL 7 天）
             · 进度经 ExtractProgressRegistry 回调（jobId → completed/total/phase/gleanTotal）
        ──► 合并实体与关系 → SourceModel 规范化
        ──► IdTreeMapper / GraphProjector 投影成 GraphDocument
        ──► 暂存源模型 <asset>/drafts/source-model.staged.json
        ──► 两关校验（validateGraph）→ 响应
        ──► pruneExtractCache（顺手清过期）
```

两条通道的响应键序**不同**（都是契约）：

| 通道 | `data` 键序 |
| --- | --- |
| 零模型（id-tree / path-tree） | `document, stats, mode, sourceModel, validation, entities, relations, resume`（`entities`/`relations` 恒空数组，只为兼容旧消费方） |
| LLM | `entities, relations, stats, resume`（**没有** `document`） |

**投影（projection）是确定性纯函数**：`GraphProjector.project()` 负责派生三件套
（`sceneType` / `relationMeta` / `capabilityMeta`）、布局、`review_status` 继承、`metadata` 合并、
`stampProvenance`。同样的源模型 + 模板必然得到同样的文档——这是「增强提议 E07 全量重投影」
和「审核应用后重投影」可以安全反复执行的前提。

### 6.3 发布流程（含门禁与审批）

```
POST /release-gate（预检，不写盘）
  ├─ 质检门禁：scanQuality → error 级 finding ⇒ blocker QUALITY_SCAN_ERROR
  │                          质检自身异常     ⇒ blocker QUALITY_SCAN_ERROR / warning QUALITY_SCAN_UNAVAILABLE
  │                          warning 级       ⇒ warning QUALITY_SCAN_WARNING
  ├─ 模板可用性：模板缺失/损坏 ⇒ blocker TEMPLATE_UNAVAILABLE
  ├─ 两关校验：资产关 error>0 ⇒ blocker ASSET_VALIDATION_FAILED
  │            模板关 error>0 ⇒ blocker TEMPLATE_VALIDATION_FAILED
  └─ 输出 {gate:'pass'|'blocked', blockers[], warnings[], summary{topRules(≤5)}}

POST /publish
  ├─ REQUIRE_PUBLISH_APPROVAL=false → 直接发布
  └─ =true（默认）→ 建发布请求（固化 document + sourceModel 快照）
        POST /assets/{id}/publish-requests/{rid}/approve
          ├─ 用**快照**复核质检（skipDigestCheck=true：草稿源表可能已推进，不跳过会误判摘要漂移）
          ├─ 复核不过 → 保持 pending 并返回门禁明细
          └─ 通过 → 写 org-graph-v{N}.json + .source.json → 更新 manifest（versions / active_version / 审计）
        POST …/reject → 状态 rejected（终态，不可再决策 → 400 PUBLISH_REQUEST_CLOSED）
```

发布成功后的副作用：`active_version` 指向新版本；草稿保留（不自动清）；
质检产物保留；manifest 审计追加一条；`quality/<version>.quality.json` 记录该版本质检快照。

### 6.4 质量流水线

```
                    ┌────────────── resolveContext（唯一入口，三处共用）──────────────┐
                    │ 源模型优先级：请求自带快照 → 草稿源表 → 暂存源表（需摘要匹配）      │
                    │ allowDerived：质检面板/增强/应用 = true；**发布门禁 = false**       │
                    │ derived 时 modelDerived=true ⇒ 源表层不计分、复检 skipDigestCheck  │
                    └────────────────────────────┬─────────────────────────────────────┘
                                                 ▼
① 扫描 QualityScan（确定性规则）          ② 评分 QualityScore（纯函数）
   · 源表层 R01–R04（warning）               Q_rule = min(cap, per × finding 数)
     R01 描述与别名/词组语义不一致             Q_dim  = Σ Q_rule
     R02 负例与别名冲突                       维度分 = 100 × (1 - min(1, Q_dim / budget))
     R03 描述跨功能冲突                       总分   = 有效维度加权平均
     R04 别名跨功能冲突                       等级   = A≥90 / B≥75 / C≥60 / D≥40 / F
   · 图谱层 G01–G02（error）                  存在阻断项 ⇒ 封顶 D
     G01 模板 schema 违规                     维度权重：structure 35 / recall 20 /
     G02 结构缺陷（含源表摘要漂移）                     semantic 20 / connectivity 25
   · 四维：structure / recall /                SCORE_VERSION = 2026-10-29.1
     semantic / connectivity                   LLM 语义 finding（origin='semantic'）**不计分**
   · 豁免过滤 QualityIgnores（按规则或按 finding）
   · 缓存 QualityScanCache（进程内 LRU 50 条 / TTL 10 分钟）
                                                 ▼
③ LLM 语义质检 QualitySemantic（可选，fail-open）
   · 未配模型 ⇒ semantic.llmAvailable=false，确定性结果照出
                                                 ▼
④ 增强提议 EnhanceProposals（七类任务，纯函数 + 注入式 LlmCall）
   R01 → E01 召回素材对齐（llm，每批 10 个目标；失败降级 deferred）
   R02 → E02 负例清理（完全相同自动移除，语义等价转人工）
   R03 → E03 same_as（exact）/ E04 confusable_with（semantic）
   R04 → E05 别名去重裁决 + E03；或 E06 别名优化 + E04
   G02 → E07 全量重投影
   提议 ID = `pp-` + sha1(code + 关键 values) ⇒ 稳定可复算
                                                 ▼
⑤ 审核工作台 ReviewStore + ReviewApply
   POST /reviews/decide：四类 ignored 原因、判定顺序固定、recordApplyResults
   POST /reviews/apply ：源表补丁（数组字段 add/remove/replace/manual + 标量写）
                        → 语义边补丁（E03/E04）
                        → **重投影**（绕不过去：任何行级补丁都会触发）
                        → STALE_TARGET 前置值校验 + touched 链
                        → 复检归因（verified / remaining ≤ 5 条）
                        → metadata.review_log 审计（保留 200 条）
                        → saveDraft(force:true)：覆盖草稿与草稿源表 + 归档旧稿
                        15 种 reason
```

**缓存键的刻意偏离**：`QualityScanCache` 的键比 Node 侧多一维 `skipDigestCheck`。
Node 的键里没有它，于是「发布门禁（不跳过摘要比对）」先跑过一次之后，
「审批复核（跳过比对）」会命中同一份缓存，把一条自证式的 G02 漂移误报带进发布审批。
缓存键不是对外契约，因此按更严的口径拆开。

### 6.5 AI 图谱审核流程（SSE）

```
POST /audit-stream（状态码恒 200，先写头）
  ├─ resolveAsset / loadTemplate 在 try 之外：失败 ⇒ 零事件断流（200 + 头 + 空 body）
  ├─ document 校验：缺 document 或 nodes 不是数组 ⇒ 推 {type:"error", message:"缺少图谱文档"} 后 end()
  ├─ GraphAudit：AUDIT_LIMITS（13 常量）→ 内容索引 → 18 类确定性 finding
  ├─ 小图（coverage=full）
  │    progress(0/1) → AuditPrompt（preamble + 节点边行 + focus 三段）→ LLM
  │    → parse → findings → merged → [warning] → done
  └─ 大图（coverage=batched）
       AuditPartition 切片 → PartitionedAudit（分批并行 + 跨批汇总，Sleeper/executor 注入）
       progress(0/1) → progress(0/N,"分批并行审查中") → (progress|findings)* 
       → progress(N/N,"跨批一致性汇总中") → merged → [warning] → done
```

### 6.6 部署流程

```
GET /deploy-targets
  └─ DeployTargets.targetFromEnv：Neo4j（url 或 ssh）、HugeGraph（url 或 ssh）、Milvus（url 或 ssh）
     available:true 只表示**配置就绪**

GET /deploy-preview?asset=&version=&wanted=
  ├─ ServerBaselineReader 回读远端基线（读不到 ⇒ hint「增量同步缺少基线」）
  ├─ GraphDeployDiff 算增量 vs 全量的差异依据
  ├─ ContentCheck.buildExpectedContent 构建期望内容（标题 / Scene 字段 / SceneText 文本 / 端点身份）
  ├─ DeployManifest.read（L2 图库 DeployMeta → L1 本地 JSON）+ embeddingFingerprint
  └─ 响应 {mode, diff{summary{vectors{textChanged,metaChanged,pending,…}}}, hints, 
            targets[id]{manifest, content}}    ← 只加键不改语义的两处历史变更

POST /deploy-graph  ⇒ **立即** {status:'started', deployId}
  │
  └─（后台线程 graph-deploy-N）
     ① 解析目标；mode 空 ⇒ full；无可用目标 ⇒ 400 DEPLOY_NO_TARGET（同步阶段就报）
     ② incremental 且有目标读不到基线 ⇒ **409 DEPLOY_BASELINE_UNAVAILABLE**（不静默降级为全量）
     ③ SSH 隧道（SshTunnels 状态机 + MINA SSHD）：失败 ⇒ 502 *_TUNNEL_FAILED
     ④ decideVectorRewrite：清单缺失/无效 ⇒ manifest_missing / manifest_invalid；
        指纹不一致 ⇒ embedding_changed ⇒ **整表重写向量**（编排层据此按全量素材向量化）
     ⑤ 素材收集（SceneMaterials）→ 向量化一次（多目标共用）→ 进度事件 type:'embedding'
     ⑥ 逐目标导入（进度事件 type:'target'，phase 依次推进）
        hugegraph：diff → connecting → schema → cleaning → vertices → edges → vectors
                   → prune → reconcile → closure
        neo4j    ：diff → connecting → cleaning → indexing → vectors → vectorIndex
                   → tree → sceneMeta → reconcile → closure
        （full 模式不列 diff 与 reconcile，否则会一直停在「待执行」）
     ⑦ 闭合校验 DeployClosure：数量 + 引用 + **内容级** + 五类增量加固
        CLOSURE_CONTENT_STRICT（默认 fail）：标题 / Scene 字段 / SceneText 文本 / 端点身份
        CLOSURE_STRICT_LEAF（默认 fail）：FunctionLeaf 严格相等（少写恒失败，多写按配置）
        五类各自 off/warn/fail（默认 warn）：
          [哈希] 逐 ID 内容摘要（ContentHash：normalize → canonical → sha1 前 16 位）
          [ID集合] ID 集合相等（与哈希互补）
          [向量库] Milvus 标量逐 pk 对账
          [向量新鲜度] 库内向量 vs 本轮目标向量的余弦抽样
          [多余属性] 登记表（PropertyRegistry）之外的字段
     ⑧ 写部署清单：L2 图库 DeployMeta 顶点（权威）+ L1 data/deploy-manifests.json（兜底）
        ⚠ 任意一层失败都**不阻断部署**；最坏情况是下一轮读不到清单 ⇒ 保守地全量重写向量
     ⑨ 进度表收口：status = done / failed；durationMs；审计 results；
        deployedVersions **只写 status=='ok'** 的目标（不静默降级）
```

前端轮询 `GET /deploy-progress?asset=&deployId=` 拿
`{status, startedAt, updatedAt, durationMs, embedding, targets{id:{status,mode,backend,phase,steps}}, error}`；
步骤累积规则：新阶段到来时把之前 `running` 的步骤收口为 `done`；同阶段不同 `label`
（如 vertices 的 FunctionNode / Scene / SceneText）合并成一行、`done/total` 取各分项之和；
其余标量进 `detail`、数组取长度、对象整个丢弃。

### 6.7 向量质检流程

```
POST /tasks（.xlsx，≤20MB）
  └─ 落 <data>/vector-qa/tasks/<taskId>/：task.json（18 键，顺序固定）+ source.xlsx（非原子写）
PUT  /tasks/{id}/config      字段配置（支持 dryRun 预览）
PUT  /tasks/{id}/intent      意图列与意图值
POST /tasks/{id}/embed       入**向量化队列**（全局串行）
  └─ 抽文本 VectorQaTexts → 分段向量化（EmbeddingService）→ vectors.f32 + vectors.index.json
     断点落 embed-partial/seg-NNNN.json；取消在下一段生效
PUT  /tasks/{id}/equivalence 等价组（GET /equivalence/suggest 给建议）
POST /tasks/{id}/runs        入**质检队列**（全局串行）→ fork 子 JVM
POST /tasks/{id}/testsets/{tsId}/evaluate  库外评测（同样 fork）
GET  /tasks/{id}/runs/{runId}[/items|/export]  明细（14 张表）/ CSV 导出
GET  /tasks/{id}/matrix      相似度矩阵 CSV（只在「首次 + 未排除任何 ID」时生成）
POST /tasks/{id}/clone       复制任务（含向量，避免重跑向量化）
DELETE /tasks/{id}           取消 → 等 5s → SIGKILL → 再等 → 删目录
```

子进程（`VectorQaWorkerMain`）设计：

| 设计项 | 取值 | 理由 |
| --- | --- | --- |
| 启动方式 | `java -cp <自身 fat jar> -Dloader.main=… PropertiesLauncher` | 不需要额外依赖；判据要能读到 `PropertiesLauncher.class` 条目（否则 surefire 的 booter jar 也是「单个 jar」，会拼出 `ClassNotFoundException` 的命令） |
| JVM 参数 | `VECTOR_QA_WORKER_JVM_ARGS`，默认 `-Xshare:auto -XX:TieredStopAtLevel=1` | 压冷启动时间 |
| 环境变量 | **白名单三键** `PATH` / `JAVA_HOME` / `LANG` | 使「计算过程不调模型」成为**结构性保证**（模型 Key 天然缺席） |
| IPC | stdout 上**一行紧凑 JSON**；日志走 stderr | `ProcessBuilder` 没有 Node 的 `ipc` 通道；⚠ 子进程绝不能往 stdout 写别的东西，脏行转进 stderr 缓冲而不是丢掉 |
| 父死子亡 | 守护线程每 N ms 查父进程；不在则 `Runtime.halt` | 用 `halt` 而不是 `exit`：跑 shutdown hook 会让「不留孤儿」取决于 hook 有没有卡住 |
| 父进程身份 | `ParentRef` = PID + **启动瞬间**，启动时一次性抓住 | 父死后本进程被 reparent 到 PID 1，事后再问拿到的是 init（恒活着）；带 `startInstant` 防 PID 复用 |
| 关停升级 | SIGTERM → 等 `VECTOR_QA_KILL_WAIT_MILLIS`（默认 5000）→ SIGKILL | systemd `TimeoutStopSec` 必须 > 10s（建议 60） |
| 计算内容 | 只读 `vectors.f32` 做纯计算与文件 IO | **不调用任何模型接口** |

子进程的写盘口径（对拍红线）：先写 `running`（含 `status`/`startedAt`/`pid`）再算；
终态**删掉** `pid`（键消失）而 `error` 是**置 null**（键恒在）；`summary`/`detailCounts`
的键序在 `pid` 被删之后才定下来；进度节流是严格 `>`（恰好 500ms 不发）且 `lastSent`
只在真发时更新。

明细共 **14 张表**：库内质检 11 张（`nearest`、`duplicates`、`loo`、`looById`、`pairs`、
`sharedTexts`、`outliers`、`coverage`、`fieldMissing`、`thinTexts`、`placeholderTexts`）
+ 库外评测 3 张（`oos`、`oosById`、`oosReject`）。离群分三档 `strong` / `medium` / `mild`。

### 6.8 启动自检流程

`StartupReconciler` 在装配完成后跑三步，**顺序有意义**：

```
① BuiltinTemplateLibrary.seed()
   把 jar 内置 classpath:graph-builder-templates/ 下**数据目录里缺的**同名模板补出来
   （幂等、**绝不覆盖**已有文件）⇒ 全新空 DATA_DIR 起来就能注册资产
   日志：「模板库 补 N 个 / 已有 M 个：[…]」
② AssetRegistryStore.migrateAssetTemplates()
   把旧版本写在模板库里的**私有模板**搬进资产目录（库还没铺好就迁移等于迁了个空 ⇒ 必须在 ① 之后）
③ AssetRegistryStore.reconcileManifests()
   剔除文件已不存在的版本条目；active 失效则回退到最后一个有效版本
   （要读各资产的版本文件，与模板无关 ⇒ 放最后）
```

设计目的：避免「起得来但数据不对」。任何一步失败都记日志并继续，不阻断启动。

---

## 7. 数据存储设计

### 7.1 存储选型：文件即数据库

| 维度 | 决策 | 理由 |
| --- | --- | --- |
| 持久化介质 | **本地文件系统**（`data/`），无数据库 | 硬约束 2「数据不变」：必须与既有实现共用同一份数据目录，任何时刻可切回而不迁数据 |
| 格式 | JSON（`.json`）+ 少量二进制（`.xlsx` 上传原件、`.f32` 向量、`.csv` 明细） | 人可读、可 diff、可手工修复 |
| 事务 | **无跨文件事务**；靠 per-asset 锁 + 单文件原子写 + 损坏备份 | 单实例部署下足够；多副本写路径不安全（§9.4） |
| 并发控制 | 进程内 `ReentrantLock`（按 assetId） | 跨进程无效 ⇒ 写路径必须整组切换/单副本 |
| 查询能力 | 无索引；按需全量读文件 + 内存过滤 | 资产数量级小（数十），单资产文档量级中等（数千节点） |
| 外部存储 | 图数据 → Neo4j / HugeGraph；向量 → Milvus 或 Neo4j 原生 | 运行时消费端，不是本系统的主存储 |

### 7.2 数据目录布局

```
<data-dir>/                              默认 ./data（DATA_DIR 覆盖；相对**进程工作目录**解析）
├── graph-assets-registry.json           资产注册表（唯一的全局索引）
├── graph-builder-templates/             模板库（注册新资产时可选的 schema 来源）
│   └── template.intent.v4.json          内置模板（启动播种，绝不覆盖）
├── embeddings-cache.json                语义向量磁盘缓存（sha256(model + '\0' + text) → 向量）
├── deploy-manifests.json                部署清单 L1（兜底层；⚠ 基准是**进程工作目录**，不是 DATA_DIR）
├── vector-qa/tasks/<taskId>/            向量质检任务（VECTOR_QA_DATA_DIR 可整体改根）
│   ├── task.json                        任务元数据（18 个键，顺序固定）
│   ├── source.xlsx                      上传原件（**非**原子写）
│   ├── texts.json                       抽取出的文本
│   ├── vectors.f32 + vectors.index.json 向量与索引
│   ├── embed-partial/seg-NNNN.json      向量化断点（按段）
│   ├── equivalence.json                 等价组
│   ├── similarity-matrix.csv            任务级相似度矩阵
│   ├── testsets/<tsId>.json             库外测试集（含 rows 与 vectors）
│   └── runs/run-<runId>.json            运行记录
│       runs/run-<runId>/<检查项>.jsonl  明细（逐行 JSON）
└── graphs/org/custom/<assetId>/         一个资产一个目录
    ├── template.json                    私有模板（与模板库解耦）
    ├── org-graph-manifest.json          版本链 + active 指针 + 审计日志 + deployedVersions
    ├── org-graph-v{N}.json              已发布版本（只读）
    ├── org-graph-v{N}.source.json       该版本的源模型快照
    ├── drafts/
    │   ├── org-graph-draft.json         工作草稿
    │   ├── source-model.json            草稿源模型
    │   ├── source-model.staged.json     抽取链路的暂存源模型
    │   ├── history/                     草稿历史归档（保留 10 份）
    │   └── extract-cache/<sha1>.json    抽取断点缓存（TTL 7 天）
    └── quality/
        ├── scans/latest.json            最新质检报告（单文件，只留当前草稿这一份）
        ├── proposals/<proposalId>.json  增强提议报告（只留最新一份，**不带** savedAt）
        ├── reviews/*.json               审核会话
        ├── ignores.json                 豁免存储
        └── <version>.quality.json       版本质检快照
```

`.gitignore` 已排除全部运行时产物（`data/graphs/`、`data/embeddings-cache.json`、
`data/graph-assets-registry.json`、`data/deploy-manifests.json`、`data/vector-qa/`），
**只有模板库入库**。

### 7.3 文件格式与序列化口径

| 数据面 | 缩进 | 键序 | 编码 | 实现 |
| --- | --- | --- | --- | --- |
| org-graph 的 JSON（注册表 / manifest / 草稿 / 版本 / 质检产物） | **两空格**（`JSON.stringify(v,null,2)` 等价） | 保插入序 | UTF-8，**不转义中文** | `core/json/Json.writePretty` |
| vector-qa 的 JSON（task.json / runs / testsets） | **紧凑**（无缩进、无尾换行） | 保插入序 | 同上 | `Json.write` |
| 响应体 JSON | 紧凑 | 构造顺序即契约 | 同上 | `Api` + Jackson |
| `.jsonl` 明细 | 一行一条紧凑 JSON | — | 同上 | `VectorQaJsonl` |
| `.f32` 向量 | 裸二进制（小端 float32）+ 旁挂 `vectors.index.json` | — | — | `VectorQaVectors` |
| `.csv` | BOM 一次 + CRLF + `toFixed(6)` + `.tmp` 后改名原子落盘 | 列定义固定 | — | `VectorQaMatrixWriter` |
| `.xlsx` 导出 | 由 `SimpleXlsxWriter`（零依赖）或 POI 产出 | — | — | ⚠ 字节与 SheetJS 产物注定不同（zip 条目顺序、压缩器、docProps）；对拍口径是「读回 AOA 逐格相同 + 响应头逐项相同」 |

**为什么键序是存储契约**：注册表/manifest/草稿会被两个实现（Java 与既有 Node 版）交替读写，
键序不同会造成无意义的 diff 与「看起来像被改过」的误判；对拍 golden 也是按
`JSON.stringify` 整串比对。

### 7.4 并发、原子性与损坏防护

| 机制 | 实现 | 防的是什么 |
| --- | --- | --- |
| **per-asset 互斥锁** | `AssetStore.withLock(assetId, action)`，`ConcurrentHashMap<String, ReentrantLock>` | 并发保存/发布把 manifest 切成半截 JSON |
| **原子写** | 先落 `.tmp` 再 `rename`；Windows 上 `renameWithRetry` 重试 5 次（`EPERM/EBUSY/EACCES` → `AccessDeniedException`，等待 `10 * i` ms） | 进程被杀时留下半截文件；杀软/索引器短暂占用 |
| **流式落盘** | 向量缓存逐条流式写 + `.tmp` → `move` | 几百万字符的中间 `String` 触发 `OutOfMemoryError` |
| **manifest 损坏防护** | IO 错误 → 500 `MANIFEST_UNREADABLE`（不备份，文件本身不可读）；JSON 坏 → **先备份现场**再报 `MANIFEST_CORRUPT` | 「按空 manifest 继续」会让后续保存把真实版本列表整体覆盖 |
| **骤减防线** | 见 §6.1 | 前端 bug 或误操作把大图存成小图 |
| **草稿历史** | 保存前归档旧稿（`draft-YYYY-MM-DD-HH-mm-ss-SSS-<4位>-<n>n.json`），保留 10 份 | 覆盖后无法回退 |
| **质量产物联动清理** | 草稿被整体替换或丢弃时清空 `quality/{scans,proposals,reviews}` 下的 `*.json` | 旧草稿的质检结果被误当成新草稿的 |
| **删除的破坏面控制** | 删版本时保留 `<version>.source.json` 与 `quality/<version>.quality.json` | 版本删了还能追溯源表与质检 |

### 7.5 缓存与内存态数据

| 名称 | 位置 | 生命周期 | 丢失后果 |
| --- | --- | --- | --- |
| 质检扫描缓存 `QualityScanCache` | 进程内 LRU | 50 条 / TTL 10 分钟 | 重算一次扫描（无正确性影响） |
| 抽取断点缓存 `ExtractCacheStore` | `<asset>/drafts/extract-cache/<sha1>.json` | TTL 7 天，抽取结束顺手 prune | 已烧掉的 token 要重烧 |
| 抽取进度 `ExtractProgressRegistry` | 进程内 | TTL 30 分钟 | 前端轮询 404，抽取本身不受影响 |
| 增强任务 `EnhanceTaskRegistry` | 进程内 | TTL 30 分钟，进度回调兼作心跳 | `taskId` 查不到 → 404 `TASK_NOT_FOUND` |
| 部署进度 `DeployProgressRegistry` | 进程内 | 进程生命周期 | 轮询恒得 idle；**重启即失** |
| vector-qa 队列态 `VectorQaJobRegistry` | 进程内（两条 `ArrayList` 队列 + `deleting` 集合） | 进程生命周期；启动时从盘上恢复运行态记录 | 正在跑的作业失联 |
| 向量磁盘缓存 | `data/embeddings-cache.json` | 条数上限默认 20000 | 重算向量（花钱）；⚠ 常驻堆 ≈ 条数 × 29KB |

向量缓存的三条口径（都是踩过坑后写死的）：**加载与落盘同方向**（都取尾部 N 条，
历史上方向相反会来回丢弃有效缓存）；**加载上限取磁盘/内存更严的一个**（只按磁盘上限截断
会让配置的上限永远不生效）；**`limit <= 0` 一律返回空**（`slice(-0) === slice(0)` 会返回全部）。

### 7.6 外部存储设计

| 目标 | 协议 | 写入内容 | 关键设计 |
| --- | --- | --- | --- |
| **Neo4j** | HTTP transactional 端点（`Neo4jHttpDriver`） | 树顶点、Scene/SceneText、关系边、原生向量与向量索引 | ⚠ `NEO4J_SSH_FORWARD_PORT` **必须是 7474**；响应壳读的是 `results[0].data`（不是 `rows`）；向量由图后端原生管理（`external=false`），编排层不得直接 upsert/count |
| **HugeGraph** | REST + Gremlin（`HugeGraphClient`），`api-style: legacy` | schema（label 演进）→ 顶点 → 边 → 向量 → prune → reconcile | ⚠ `HUGEGRAPH_CLEAN_BATCH` **别调大**（默认 100）：服务端 `evaluationTimeout=30s` 是硬上限，33k 顶点库实测 100≈0.3s / 300≈29.5s / 500 直接超时并**整批回滚**；清理轮次上限是 `ceil(initial/batch)+20` |
| **Milvus** | REST（`MilvusClient`） | ① **主 collection `graph_scene_text`**：场景文本向量 + 标量字段；② ✅ **关键词词表 collection `graph_scene_text_lexicon`**（14 字段，`docs/07`，**已落地**）：关键词 / 关键词组 / 别名 / 负例的**全量拉取式**词法召回，占位向量恒为常量、**不做 ANN** | 单批过大 408 → **自动减半重试**（主链路 `MILVUS_UPSERT_BATCH` 默认 500、远端建议 100；⚠ **词表侧缺省 100、上限钳 500**）；主 collection 维度必须与 embedding 模型一致，否则 `MILVUS_DIM_MISMATCH`；⚠ 词表字段的 `max_length` 按 **UTF-8 字节**判、**超限一律报错不截断**（`MILVUS_LEXICON_VALUE_TOO_LONG`） |

公共设计：

- **后端 SPI + 注册表**：`GraphBackend` 定义契约，`GraphBackends` 按 `target.backend` 解析；
  宿主注入 `GraphBackends` Bean 后 `registerBackend("neo4j", 自己的实现)` 即可遮蔽内建工厂。
- **`HugeGraphClient` / `HugeGraphSchema` / 两个后端实现刻意不是 Bean**：每次 `resolveBackend`
  新建实例，跨部署复用会让进度回调漏到下一次。
- **属性登记表 `PropertyRegistry`**：`written` / `deprecated` / `managed` / `sceneCleanupKeys`
  四类字段清单，是内容哈希的字段白名单来源，也是「多余属性检测」的判据；
  两库字段差异（`node_type ↔ type`）由 `FIELD_ALIAS` 吸收。
- **`DeployMeta` 顶点（L2 清单）**：存模型指纹与上一轮应有数量，随库备份迁移，是权威层；
  L1 本地 JSON 只做快速读取与离线兜底。L2 读不到时**保守地全量重写向量**（宁可多写、不可少写）。
- **内容哈希 `ContentHash`**：`normalize → canonical → sha1 前 16 位`；`undefined ≡ null`、
  数字走 `JsNumbers.toString`、字符串 `jsTrim`；⚠ 系统字段与结构字段**不进**哈希，
  否则 `updated_at` 每轮都漂；归一化口径或字段白名单变更时必须升 `HASH_VERSION`。
- **业务边计数口径**：`countBusinessEdges` **只数**层级边 + `same_as` + `confusable_with`；
  多算 `HAS_SCENE` 锚定边会让增量**永久降级全量**。

### 7.7 数据生命周期与清理

| 数据 | 保留策略 | 触发点 |
| --- | --- | --- |
| 草稿历史 | 10 份（`draft-history-keep`） | 每次 `saveDraft` |
| 抽取断点缓存 | 7 天 | 抽取结束时 prune |
| 抽取进度 / 增强任务 | 30 分钟 | 查询时惰性清理 |
| 质检报告 | 只留最新一份 | 每次扫描覆盖 |
| 提议报告 | 只留最新一份（按 proposalId） | 每次生成 |
| 审核会话 | `ReviewStore` 的 `keep` 淘汰规则 | 创建新会话时 |
| `metadata.review_log` | 200 条 | 每次应用审核 |
| vector-qa 任务 | `task.json` 的 `createdAt` + **7 天**（⚠ 不看文件 mtime，写质检结果会改 mtime；只有 `task.json` 缺失或损坏时才退回按目录 mtime） | `GET /tasks` 惰性清理 + `VectorQaMaintenance` 守护线程 |
| 向量磁盘缓存 | 条数上限（默认 20000） | 落盘时截断 |

### 7.8 备份、迁移与容量

- **备份**：备份 `data/` 整个目录即可（含注册表、模板库、草稿、版本、质检产物、向量缓存、
  vector-qa 任务）；图库侧的 `DeployMeta` 顶点随图库备份迁移。
- **迁移**：换机器只需搬 `data/` 并用 `DATA_DIR` 给**绝对路径**（相对路径按进程工作目录解析，
  容器/systemd 的 cwd 往往不是仓库根，不给绝对路径会**静默写到别处**）。
- **可写性要求**：`data/` 必须可写（部署清单 L1、向量缓存、质检产物都要落盘）。
- **容量经验**：向量缓存常驻堆 ≈ 条数 × 29KB（1024 维装箱后）；经验公式
  **条数 × 29KB × 1.4 < `-Xmx`**。4GB 内存机器（JVM 默认最大堆约物理内存 1/4 ≈ 930MB）
  建议 `EMBEDDING_CACHE_MAX_ENTRIES=3000~5000` 并显式给 `-Xmx2g`。

---

## 8. 模块设计

### 8.1 `graph-builder-core`（领域内核，零 Spring）

设计准则：**只做纯计算与协议编解码，不做 IO 决策**。凡是要读配置、读文件、起线程、
出网的地方，都通过接口把实现留给 `server`。

包级规模（HEAD 实测，`.java` 主代码）：

| 包 | 类数 | 行数 | 包 | 类数 | 行数 |
| --- | --- | --- | --- | --- | --- |
| `backend` | 23 | 13,268 | `template` | 5 | 1,678 |
| `vectorqa` | 28 | 11,016 | `deploy` | 2 | 1,490 |
| `quality` | 18 | 8,950 | `json` | 5 | 1,320 |
| `extract` | 4 | 4,515 | `embedding` | 6 | 1,298 |
| `text` | 6 | 3,037 | `logging` | 2 | 611 |
| `source` | 4 | 2,389 | `triage` | 1 | 605 |
| `review` | 4 | 2,208 | `llm` | 4 | 603 |
| `projection` | 2 | 2,196 | `query` | 2 | 397 |
| `vector` | 4 | 2,131 | `http` | 4 | 353 |
| `model` | 4 | 346 | `error` | 3 | 198 |

规模分布直接反映了本系统的设计重心：**部署内核（`backend`）、向量质检（`vectorqa`）与
质量域（`quality`）三个包合计 33,234 行、占内核的 **57%****，因为它们既要承载业务判定，又要把
JS 语义显式化（§9.8）。

#### 8.1.1 `json/` — JS 语义 JSON 门面

| 类 | 职责 |
| --- | --- |
| `Json` | 统一 `ObjectMapper`（保键序、两空格缩进、`Separators.Spacing.AFTER`、不转义非 ASCII）；`read` / `write` / `writePretty` / `obj` / `arr` / `putNumber` / `jsNumber` / `canonicalize` / `stringify` |
| `JsonValues` | JS 语义取值助手：`truthy`（真值判据）、`jsString`（`String(x)`，对象成 `[object Object]`）、`jsText`、`jsTrim`（JS 宽空白集）、`asText` / `asObject` / `orObject`、`jsObjectKeys` |
| `JsNumberNode` | 以 **JS 字面量**写出的浮点节点：`1e21 → 1e+21`、`1e-7 → 1e-7`、`0.1+0.2 → 0.30000000000000004`；非有限值折成 `NullNode`（`JSON.stringify` 把 `NaN`/`±Infinity` 写成 `null`） |
| `JsObjectKeys` | JS 对象**自有属性键**的枚举序（`OrdinaryOwnPropertyKeys`）：数组索引键先出并按**数值**升序、其余保插入序、去重；`MAX_ARRAY_INDEX = 2^32-2`（规范刻意排除 `2^32-1`） |
| `Timestamps` | ISO-8601 时间戳（毫秒 + `Z`） |

设计要点：`Json.mapper()` 是全系统唯一的 `ObjectMapper`，`default-property-inclusion: always`、
`escape-non-ascii: false`、`write-dates-as-timestamps: false` 都在 yml 里钉死。
**键集来自用户数据的序列化必须复用 `JsObjectKeys`**——`ObjectNode` 保插入序，
而 `JSON.stringify` 按 JS 枚举序写键，两侧在用户数据上必然分叉。

#### 8.1.2 `text/` — 文本与格式口径

| 类 | 职责 |
| --- | --- |
| `JsCollations` | `localeCompare` 的等价实现（zh-CN 排序口径），并按调用点记录「是否可用 `compareTo` 替代」 |
| `JsNumbers` | `toFixed` / `toFixedNumber` 的等价实现；**必须**用 `new BigDecimal(double)`（二进制精确值）而非 `BigDecimal.valueOf`（最短十进制），否则 `(0.145).toFixed(2)` 在 V8 是 `0.14`、在 Java 会得到 `0.15` |
| `JsUtf8` | WHATWG UTF-8 解码：Node 的 `Buffer#toString('utf8')` 与 JDK 在**代理区替换粒度**上不同 |
| `CsvParser` | 严格 CSV 解析：逐字符状态机，引号纪律 / BOM / 裸 CR / 表头唯一性与列数校验，错误码 `DATA_PARSE_INVALID`（裸码，无前缀） |
| `SheetJsFormat` | SheetJS SSF 数字/日期格式渲染引擎（xlsx 单元格渲染值 `w`） |
| `UriEncoding` | URI 组件编码（`encodeURIComponent` 口径） |

#### 8.1.3 `error/` 与 8.1.4 `logging/`

- `ErrorCodes`：对外错误码常量表（§5.5）；前端按 code 分支，**重命名即破坏契约**。
- `GraphBuilderException`：携带 `code` / `statusCode`（默认 400）/ `validation` / `details`。
- `JsErrorName`：让日志里的 `error.name` / `errorCode` / `statusCode` 长成既有形状（`Error`）
  而不是 Java 类名。
- `AppLog` / `AppLogger`：统一业务日志（§9.2）。行格式即契约；提供 `install(Sink)` 与
  `installLevel(String)` 两个宿主接管接缝；`AppLogger` 四级别各三重载 + `timer()`
  （`durationMs` 恒排第一）。

#### 8.1.5 `model/` — 领域视图

`GraphDocument`（文档视图）、`GraphNode` / `GraphEdge`（只读视图）、`GraphDigests`（内容摘要）。
设计要点见 §4.2 与决策 A1。

#### 8.1.6 `template/` — 两关校验

| 类 | 职责 | 输出形状 |
| --- | --- | --- |
| `TemplateDrivenGraphValidator` | **骨架关**：文档对象、`nodes`/`edges` 是数组、`id`/`type`/`source`/`target` 非空、id 唯一、类型属于模板、按 `validation_rules` 禁自环、边端点存在 | `{code:"GEN_*", message}`，**不带 `path`**（定位信息已写进 message） |
| `X6GraphTemplateValidator` | **字段关**：三段管线顺序不可调——骨架 → 字段（必填/类型/枚举/禁模板外字段）→ 条件必填；`isFilled` 语义为「`false` 布尔算已填，仅 `undefined/null/''` 算缺失」；`mock:*` 占位只给 warning | `{code, message, path}` |
| `ValidationReport` / `ValidationIssue` | 报告与问题项载体（`errorCount` / `warningCount` / `errors` 截断到 50 条） | — |
| `EdgeProperties` | 边属性白名单：`buildFieldIndex` / `acceptsProperties` / `sanitizeEdgeProperties`；枚举比较**严格相等**（`1 ≠ "1"`） | — |

发布门禁要求**两关同时通过**；两关的问题形状不同，前端据此区分来源。
模板缺失/损坏时两关都退化成 `{valid:true, errorCount:0, warningCount:0, errors:[]}`
（审核面板要的是「有多少待审」，模板缺失是另一个问题，由 `TEMPLATE_UNAVAILABLE` blocker 单独表达）。

#### 8.1.7 `quality/` — 质量域（18 个类，规则/评分/审核/提议的单一事实源）

| 类 | 职责 |
| --- | --- |
| `QualityRules` | 规则注册表（**唯一事实源**）：`LAYERS`（source/graph）、`CATEGORIES`、`DIMENSIONS`（含权重与预算）、`SCORE_VERSION`、`ENHANCE_TASKS`、`RULES`（R01–R04 / G01–G02）、`listRules` 过滤 |
| `QualityRule` / `ScoreSpec` / `QualityFinding` | 规则、计分规格、发现项的数据形状 |
| `QualityScan` | 扫描引擎：跑确定性规则 → 产出 finding → 交给评分 |
| `QualityScore` | 五段计分模型（§6.4）；纯函数零 IO；LLM 语义 finding 不计分 |
| `ConnectivityMetrics` | 图连通性维度的度量 |
| `QualityIgnores` | 豁免存储（按规则或按 finding） |
| `QualityScanCache` | 进程内 LRU + TTL 缓存（键含 `skipDigestCheck`，刻意比既有实现多一维） |
| `QualitySemantic` | LLM 语义质检（fail-open） |
| `GraphQualityTools` | 缺口填充与确定性实体消解的七个纯函数：占位符真值表 / 名称归一 / 缺口采集 / prompt 拼装 / 回包解析 / 白名单套用 / 重复合并（服务 `/fill-gaps`、`/resolve-entities`） |
| `GraphAudit` | AI 图谱审核的确定性半边：`AUDIT_LIMITS`（13 常量）、内容索引、**18 类**确定性 finding、merge、parse |
| `AuditPrompt` | prompt 三段拼装（preamble + 节点边行 + focus）；小图 / 分批 / 全局三种 prompt |
| `AuditPartition` | 大图切片 |
| `PartitionedAudit` | 分批并行 + 跨批汇总编排（`Sleeper` / `executor` 注入） |
| `EnhanceTrigger` / `EnhanceProposals` | 增强提议：七类任务 E01–E07 的注册表与双向校验、按 `code` + `values.mode` 分派、`propose()` 编排、E01/E06 的 LLM 批次生成（每批 10 个目标，失败降级 `deferred`）、稳定提议 ID |
| `AssetRules` | 从模板派生资产业务规则与实体/关系类型（喂给抽取器） |

#### 8.1.8 `review/` — 审核域

| 类 | 职责 |
| --- | --- |
| `ReviewStore` | 审核会话存储：会话 schema、`computeStats`、`createReview` + `keep` 淘汰、`list/latest/prune`、`decideReview` 的四类 `ignored` 原因与判定顺序、`recordApplyResults`；5 处入参守卫抛 `IllegalStateException`（让 HTTP 面落回 `500 + ORG_GRAPH_ERROR`） |
| `ReviewApply` | 审核应用：源表补丁（数组字段 add/remove/replace/manual + 标量写）、语义边补丁（E03/E04）、重投影、`STALE_TARGET` 前置值校验与 `touched` 链、复检归因（`verified` / `remaining` ≤ 5 条）、`metadata.review_log` 审计（保留 200 条）、**15 种 `reason`** |
| `NodeReview` | 逐节点/逐边 AI 字段审核的**纯函数**部分：字段行、模板字段定义、prompt 组装、item 归一 |
| `NodeReviewText` | 文案常量（由脚本从既有源**机械抽取**生成整个 Java 文件，抽不到就抛，绝不回落成硬编码） |

#### 8.1.9 `source/` — 源模型与文档

| 类 | 职责 |
| --- | --- |
| `SourceModel` | 源模型规范化与摘要；`toRows`（规范值 → 表头文本行，投影器的输入）与 `fromGraphDocument`（图谱 → 源模型，历史资产回填）；`fromRows` / `fromPathRows` / `validate` / `normalizeColumnMap`（表格与路径导入） |
| `SourceExcel` | 源表导出规划：**只产 AOA（数组的数组）不产字节**，字节由 `server` 侧的 `XlsxWriter` 或 CSV 通道产出 |
| `DocumentParse` | 文档解析的纯计算部分（文本归一、分页、元信息） |
| `SceneMaterials` | Scene 素材收集与向量化输入：**2 类素材**（`title_description` = `"userGoal：description"`，空值降级；`alias` = `retrieval_profile.aliases`），每条素材独立一个 SceneText 顶点（多向量设计，检索侧按场景取 max 相似度）；召回词组 `recallTermSets` **不参与向量化**，字段仍保留供词法通道使用（✅ **该词法通道的建图侧已落地**：独立词表 collection `graph_scene_text_lexicon`，方案与实现见 `docs/07-milvus-keyword-recall.md`（**v3.6，U-1 ~ U-20 全部关闭、批次 0 ~ 5 全部完成**）；⚠ **检索侧改造仍未排期**（`docs/07` §7.3 是消费契约）；⚠ 实测检索侧 `lex_hg` 读的是 `SceneText` 顶点而本仓只产 2 类素材 ⇒ **该词法路目前只有 alias**，缺陷见 `docs/07-milvus-keyword-recall.md` §9.5，改读词表 collection 即可拿到全部四类字段） |

#### 8.1.10 `projection/` — 投影

| 类 | 职责 |
| --- | --- |
| `GraphProjector` | 语义投影与语义摘要 + 确定性 `project()`：派生三件套（`sceneType` / `relationMeta` / `capabilityMeta`）、布局、`review_status` 继承、`metadata` 合并、`stampProvenance` |
| `IdTreeMapper` | `buildDocumentFromIdTree` + 列检测（`detectIdTreeColumns` / `detectPathTreeColumns` / `inferSceneType`）+ **19 张表头别名表** + `parseTabularSections`（多表文本 → 表格区段，含末行截断重试）+ `buildDocumentFromPathTree`（路径首现序建行 → 节点 ID / 边 ID / 能力表 / 九键 stats） |

#### 8.1.11 `triage/` — 文档分诊

`DocumentTriage`：上传语料先体检再决定是否进入全量 LLM 抽取（一次全量抽取是几十次
串行调用、几万 token，而「这份文档根本不该抽」在抽取前就能零成本判定）。刻意分两半：
**确定性画像与裁决**（`buildProfile` / `matchHeaders` / `recommendation`，纯函数零 LLM）
+ **相关性评估**（`relevancePrompt` + `normalizeRelevance`，单次 LLM，**fail-open**——
模型不可用时返回 `relevant:null` 由确定性规则兜底，绝不因为「问不到模型」就判用户文档无关）。

#### 8.1.12 `extract/` — 抽取

| 类 | 职责 |
| --- | --- |
| `ExtractChunker` | 长文分块（`maxLen` / `overlap` / `maxChunks` / `isTabular`），表格与非表格两套策略 |
| `ExtractDigests` | 抽取摘要（`sha1(asset原始值 + content + maxChunks + chunkMode)`），策略变更即旧缓存失效 |
| `GraphExtractor` | LLM 驱动的实体/关系抽取管线：30 个方法里**只有 7 个出网**（`_callLLM` / `_extractBatch` / `_runExtraction` / `extractFromContent` / `extractFromDocsResumable` / `_repairOrphansAndGaps` / `_discoverCrossChunkRelations`），另外 **23 个是确定性方法**（类型容错匹配、条目归一、截断抢救、回包解析、两段 prompt 组装、实体消解、冲突归约、乱码恢复、合并名归一、四条类型提升/唯一性守卫、端点约束守卫与对齐、路径字段填充、文件名实体守卫、路径补边、跳级边去冗余） |
| `RoutedExtractorLlm` | `GraphExtractor.LlmCall` 的生产实现（**不复用** `core/llm` 的 `LlmClient`：那是 `callLLMJson`，抽取要的是另一套调用口径） |

`GraphExtractor` 是 `final` 的、无法子类化，因此路由面对拍通过 `server/spi/ExtractEngineFactory`
这个单方法 SPI 在「整个 `GraphExtractor`」这一层打桩。

#### 8.1.13 `query/` — 内容检索与版本对比

- `ContentQuery`：实体检索 + 类型分布 + 单实体详情（纯函数，只吃已加载的版本文档）。
  口径：`limit` 走 `parseInt(x,10) || 50`（`limit=0` 与 `limit=abc` 都回 50，上限 200）；
  分页是 JS 的 `Array#slice`（负数 end 从尾部计数）；关键字命中面是
  `[id,name,title,label,description].filter(Boolean).join(' ')` 的小写形式（空字段**不参与拼接**，
  不会多出空格）；`type` 过滤是严格比较；输出节点上不存在的键**整个省略**。
- `VersionDiff`：按节点/边 id 集合比对。节点先剥布局态字段（`x/y/px/py/fixed/physics`）
  再比对（否则画布拖拽会虚报成内容变更），**边不剥**；同 id 重复时后者覆盖值但保留首次键位；
  变更判定走 `Json.canonicalize`（不是 `SourceModel.stableStringify`——后者经 Jackson 输出
  会把 `1.0` 与 `1` 区分开，而 JS 对两者都输出 `1`）。

#### 8.1.14 `deploy/` 与 8.1.15 `backend/` — 部署内核

| 类 | 职责 |
| --- | --- |
| `GraphDeployDiff` | 增量 vs 全量的决策依据 |
| `GraphDeployer` | 部署编排：解析发布版本 → 素材收集 + 向量化（**多目标共用一次**）→ 按 `target.backend` / `target.vector.provider` 解析后端与向量存储 → 分发并聚合结果/进度。进度事件的**对象形状与键序就是契约**（被 `DeployStepPlan` 逐键消费）。✅ **新增 `syncLexicon`（`:277`）**：图 + 主 collection 部署成功**之后**同步关键词词表，摘要加 `lexicon` 段；⚠ 接线点在**编排层**（不在 `HugeGraphBackend` 里）⇒ 与图后端无关，且**全程不读 HugeGraph**；跳过时**不写 `lexicon` 键**（`docs/07` §5.1 / §5.4） |
| `GraphBackend` / `GraphBackends` | 后端 SPI 与注册表；契约只强制 `deployDocument`，`id()` / `capabilities()` 不强制；summary 是 `ObjectNode` 而非 record（两个后端键集不同） |
| `Neo4jBackend` / `Neo4jDriver` / `Neo4jHttpDriver` | Neo4j 写入主体 + 传输 SPI + HTTP tx 实现 |
| `HugeGraphBackend` / `HugeGraphClient` / `HugeGraphSchema` | HugeGraph 全流程 + REST/Gremlin 客户端 + schema 演进 |
| `GraphIds` / `TreeRows` | 顶点/边 ID 规则；树行/场景行/向量行（部署的确定性内核） |
| ✅ `LexiconRows` | 关键词词表行构建（`docs/07` §4.2）：`sceneMeta.rows` → **14 字段**的 Milvus 实体，键序即契约；⚠ 全部输入都是**建图进程内存**产物（原始文档 + `TreeRows` 结果），**零 HugeGraph 请求**；⚠ `requireFit` 按 **UTF-8 字节**判长，超限**一律抛错不截断** |
| `PropertyRegistry` | 属性登记表：`written` / `deprecated` / `managed` / `sceneCleanupKeys`；`FIELD_ALIAS` 吸收两库字段差异（`node_type ↔ type`） |
| `ContentCheck` | 内容比对纯函数（标题 / Scene 字段 / SceneText 文本 / `HAS_SCENE`·`HAS_TEXT`·关系边端点身份），两后端与预演共用；失败文案是**面向运维的中文串**，逐字复刻不改写 |
| `ContentHash` / `ClosureHash` | 逐内容摘要与逐 ID 摘要比对（四类各一份：FunctionNode / Scene / SceneText / 关系边）；系统字段与结构字段**不进**哈希 |
| `DeployClosure` | 闭合校验：从树行/向量行推导期望值 → 用同一套规则判定实际值 → 输出统一 `failures` / `warnings`；已扩成**五类独立灰度检查** |
| `DeployManifest` | 部署清单两层（L2 图库 `DeployMeta` 权威 + L1 本地 JSON 兜底）；`embeddingFingerprint`、`decideVectorRewrite` 的 reason 码矩阵（`manifest_missing` / `manifest_invalid` / `embedding_changed`）、`countBusinessEdges` |
| `VectorClosure` | Milvus 标量逐 pk 对账 + 向量新鲜度余弦抽样 + 多余属性检测 |
| `GraphServerBaseline` | 图库读回还原（增量基线） |
| `DeployRequest` / `DeployProgress` / `BatchProgress` / `VectorProgress` | 请求与进度回调形状（`BatchProgress` 与 `VectorProgress` 同形但少一个 `extra`，**刻意不合并**：HugeGraph 批量写入没有「批大小被下调」这种事，而 Milvus 遇 408 会减半并透 `{downshift:n}`） |

#### 8.1.16 `vector/` 与 8.1.17 `embedding/`

- `VectorStore` / `VectorStores`：向量存储契约（`ensure` / `upsert` / `count` / `pruneStale` / `close`）
  与注册表；`external=false` 表示向量由图后端原生管理（Neo4j），编排层不得直接 upsert/count。
  注册表是**实例**而非静态全局（内建 `milvus` 工厂需要 `HttpTransport` 与环境变量视图才能构造）。
- `MilvusClient` / `MilvusStore`：Milvus REST 客户端与存储实现。
  ✅ `MilvusClient` 另有 `buildLexiconCollectionSchema`（`:819`）—— ⚠ **不参数化既有 `buildCollectionSchema`**
  （它硬编码 11 个 SceneText 字段，是主链路的冻结契约）。
- ✅ `MilvusLexiconStore`（`docs/07`）：关键词词表 collection 的存储实现（`ensure` / `sync` / `pruneStale` /
  `count` / `listPks` / `readAll` / `close`）。⚠ **刻意不实现 `VectorStore` SPI** —— 它没有向量语义
  （不做 ANN、不做 embedding），塞进 SPI 会污染 `external()` / `capabilities()` 的既有含义；
  由 `VectorStores.resolveLexiconStore`（`:137`）解析，返回 `null` 即「本目标没有词表可写」。
  ⚠ `MilvusStore` **一个字都没改**：翻页常量按同口径私有复制，只复用了它的 `public static fieldDim`。
- `Neo4jNativeVectorStore`：Neo4j 原生向量。
- `EmbeddingService`：语义向量化（草稿试问 / 发布导出 / 图谱部署三处复用同一份实现与同一份磁盘缓存）；
  同批去重（重复文本只请求一次，第二遍按 key 重放回填）；两两并发，进度事件推迟到一组
  **都完成之后**按组序发出（不依赖线程调度，对拍可复现）。
- `EmbeddingRoutes` / `EmbeddingRoute` / `EmbeddingClient` / `HttpEmbeddingClient`：路由表与端点推导。
  优先级：`INTENT_EMBEDDING_ROUTE` 显式指定 > 外部通道钩子 > 默认 `siliconflow-embedding`；
  第二参是可空钩子，留给私有化部署注入伪路由（`ObjectProvider` 收口，多个时按 `@Order` 取最小）。

#### 8.1.18 `llm/` 与 8.1.19 `http/`

- `LlmRoutes`：模型路由注册表（**单一事实来源**）。所有 LLM 访问都从这里取路由与密钥；
  密钥一律环境变量注入，仓库不提交任何真实密钥；未配任何 key 时服务照样启动，
  AI 能力在调用时返回明确的 `LLM_UNAVAILABLE`。注册顺序也是契约：**17 条内置路由 → 自定义网关**。
  每条路由存成 `ObjectNode` 而不是 record——路由表的**键序**与**缺省键**都是可观测契约
  （`qwen-plus` 就是没有 `model` 键，所以要回落 `r.model || pref`）。
- `LlmClient` / `RoutedLlmClient` / `LlmRoute`：调用 SPI、默认实现与路由值对象。
- `HttpTransport`：出站传输 SPI。既有实现的三条外呼链路各用不同原语（Milvus/HugeGraph 用
  `fetch`，embedding 用 `http.request`），这里统一收口，理由：**依赖隔离**（不引官方 SDK）
  与**可测性**（注入 fake 即可确定性复现重试/超时/错误码矩阵）。
- `HttpTransportException`（连不上/中断/超时/超限，`abort()` 区分超时与普通网络错误）、
  `RemoteServiceException`（远端业务失败，`name/code/status/path/body` 同型合并）、
  `JsUrl`（`new URL()` 等价物，端点归一化：`/v1` 与 `/v1///` 必须得到同一个 path）。

#### 8.1.20 `vectorqa/` — 向量质检域（28 个类）

| 分组 | 类 | 职责 |
| --- | --- | --- |
| 存储 | `VectorQaIds`、`VectorQaStore`、`VectorQaVectors`、`VectorQaJsonl`、`VectorQaSheet`、`VectorQaWorkbook` | 任务 ID、目录读写（§7.2）、`.f32` + 索引、jsonl、工作表视图、上传工作簿 |
| 配置与输入 | `VectorQaConfig`、`VectorQaTexts`、`VectorQaBinaryFormats`、`VectorQaCsv`、`VectorQaDataset` | 字段配置校验、文本抽取、二进制格式判定、CSV 通道、数据集装载 |
| 计算 | `VectorQaMaths`、`VectorQaEmbed`、`VectorQaEquivalence` | 数值核（余弦、分位数、直方图、`round4`）、向量化编排、等价组 |
| 质检 | `VectorQaTextChecks`、`VectorQaPairs`、`VectorQaChecks`、`VectorQaEvaluate` | 文本体检（缺失/过短/占位词）、易混淆 ID 对与判定汇总、库内质检主体（`runChecks` 三个重载 + 21 个 record）、库外评测 |
| 产出 | `VectorQaDetailRows`、`VectorQaCsvExport`、`VectorQaMatrixWriter` | 14 张明细表的行还原、CSV 导出列定义、矩阵写出（BOM + CRLF + `toFixed(6)` + `.tmp` 改名） |
| 进程 | `VectorQaWorker`、`VectorQaWorkerMain`、`VectorQaRunParams`、`VectorQaEmbeddingPort` / `Adapter`、`VectorQaException` / `TextFormatException` | 纯计算主体、CLI 入口（进程边界/退出码/父死子亡）、运行参数、向量化端口与适配、异常 |

移植比例说明（设计约束的量化体现）：`checks.js` 的文本体检 ≈78 行 → 420 行 Java（**≈6.9×**），
易混淆 ID 对 ≈237 行 → 1399 行（**≈5.9×**），库内质检主体 ≈300 行 → 1390 行（**≈4.1×**）。
膨胀来自「把 JS 的隐式语义显式化」：真值判据、`null` 折 0 的比较、UTF-16 码元长度、
稳定排序、键序、`-0 === 0`、`NaN` 落「误判」等，每一条都要写成显式代码并被 golden 钉住。

### 8.2 `graph-builder-server`（服务层）

#### 8.2.1 `config/` — 配置与装配

| 类 | 职责 |
| --- | --- |
| `GraphBuilderProperties` | `@ConfigurationProperties("graph-builder")`；嵌套 `Template` / `Web` / `Llm`（含 `provider-keys` 直传表）/ `Deploy`（`Neo4j` / `HugeGraph` / `Milvus` / `SshTunnel`）/ `VectorQa`（`Worker`）。类注释里有完整的环境变量对照表 |
| `GraphBuilderServerConfiguration` | **28 个 `@Bean`，全部 `@ConditionalOnMissingBean`**（内置模型实现另加 `@Order`）；宿主注册同名 Bean 即整体接管 |
| `PoiDocumentExtractorConfiguration` | `xlsxTextExtractor` / `docxTextExtractor`（`@ConditionalOnClass` POI） |
| `PdfBoxDocumentExtractorConfiguration` | `pdfTextExtractor`（`@ConditionalOnClass` PDFBox） |
| `WorkbookReaderConfiguration` | `workbookReader`（`@ConditionalOnClass` POI）。⚠ **刻意不并入**上面那个：两者产出的东西相反——`xlsxTextExtractor` 给**渲染值** `cell.w`，`workbookReader` 给**原始值** `cell.v` |
| `SshTunnelConfiguration` | `sshTunnelTransport`（`@ConditionalOnClass` MINA SSHD） |
| `WebStaticConfiguration` | 前端/文档/工具页同源托管 + SPA 回落（§3.4） |
| `StartupReconciler` | 启动自检三步（§6.8） |

`provider-keys` 直传表的设计理由：键名就是环境变量名，`LlmRoutes` 的路由表认的就是这些键；
逐个建字段等于把 17 条路由的密钥槽位再抄一遍，**漏一个就静默降级**。空串等价于未配置。

#### 8.2.2 `store/` — 文件存储

| 类 | 职责 |
| --- | --- |
| `DataPaths` | 数据目录布局的**唯一**定义处（§7.2）；`vectorQaTasksDir()` 支持 `VECTOR_QA_DATA_DIR` 覆盖；`assetGraphId()` 生成运行时消费端直读的 `graphId` |
| `AssetDefinition` | record：注册表记录 + 派生路径（`storageDir` / `manifestPath` / `draftPath` / `templatePath`） |
| `AssetRegistryStore` | 注册表读写 + `resolve(assetId)` + 两项启动幂等迁移；`ASSET_ID_PATTERN = ^[a-z][a-z0-9-]{2,63}$` |
| `AssetStore` | manifest / 草稿 / 版本 / 草稿历史 / 源模型 / 质检产物的读写；per-asset 锁、原子写、损坏防护、骤减防线（§7.4） |

#### 8.2.3 `service/` — 业务编排（24 个类 / 10,853 行）

| 类 | 职责 | 行数 |
| --- | --- | --- |
| `OrgGraphService` | 资产生命周期：模板/草稿/版本/发布/回滚/资产维护；发布语义是**单 active（无 alias 灰度）**，回退 = 版本列表重发旧版 | 1154 |
| `QualityPipelineService` | 质量流水线：`resolveContext`（唯一入口）→ 扫描 → 评分 → 豁免 → 门禁 → 审核 → 提议；`scanEndpoint` / `enhanceEndpoint` 等 HTTP 面 | 1080 |
| `DeployService` | 部署四端点 + 作业编排；**同步返回、后台收敛**；时钟与随机数注入 | 1263 |
| `DeployTargets` | 目标解析（`targetFromEnv` / `availableTargets` / `deployTargetsInfo`）——要读配置，所以刻意留在 `server` | 219 |
| `DeployStepPlan` | 进度状态机：把后端的 `onProgress(phase,data)` 累积成前端可渲染的步骤表；键序即契约 | 330 |
| `DeployProgressRegistry` | 内存态进度表 | 73 |
| `DeployOrchestrator` | 编排接缝（可被宿主替换） | 42 |
| `ServerBaselineReader` | 增量基线回读 | 407 |
| `SshTunnels` | 三通道 SSH 隧道状态机（含存活校验） | 473 |
| `ExtractService` | 抽取三通道编排 + 进度查询 | 702 |
| `ExtractCacheStore` / `ExtractProgressRegistry` | 断点缓存 / 进度表 | 287 / 155 |
| `DocumentParseService` | 文档解析与源表导出（**全工程唯一的条件性 501 出口**在此） | 324 |
| `GraphToolsService` | `/resolve-entities`（零模型）+ `/fill-gaps`（原文取证补缺口） | 206 |
| `NodeReviewService` | 节点评审路由面；**自己吃掉所有异常**（逃逸到 `GlobalExceptionHandler` 会被翻成标准壳，前端读 `json.items` 拿到 `undefined` 且看不到原因） | 262 |
| `AuditStreamService` | SSE 审核外壳（事件序列即契约） | 362 |
| `AssetContentService` | 内容浏览三端点 | 87 |
| `VectorQaService` | vector-qa 19 个端点的**业务半**（一个方法对一个 handler，顺序与路由表一致） | 1380 |
| `VectorQaJobRegistry` | **两条全局串行队列** + 位置号 + 取消 + 删除 + 启动恢复 | 1280 |
| `VectorQaMaintenance` | 惰性过期清理的守护线程 + 关停 hook（调 `cancelAllInFlight()`） | 296 |
| `VectorQaLogSink` / `VectorQaRouteException` / `QualityContext` | 日志出口 / 路由异常（`fail(code,message[,statusCode])`，第三参缺席时落默认值，用重载复刻）/ 质检上下文 record | 99 / 89 / 17 |

#### 8.2.4 `spi/` — 可替换边界（6 个 SPI 接口 + 1 个注册表 + 1 个参数值对象）

| SPI | 默认实现 | 替换理由 |
| --- | --- | --- |
| `DocumentTextExtractor`（+ `DocumentTextExtractors` 注册表） | `PoiXlsxTextExtractor` / `PoiDocxTextExtractor` / `PdfBoxTextExtractor` | 宿主已有文档解析中台 |
| `WorkbookReader` | `PoiWorkbookReader`（取**原始值** `cell.v`） | 宿主排除 POI |
| `XlsxWriter` | `SimpleXlsxWriter`（零依赖） | 要 SheetJS 兼容字节 |
| `SshTunnelTransport` | `MinaSshTunnelTransport` | 宿主有自己的网络出口（VPC peering / 堡垒机 / K8s port-forward） |
| `ExtractEngineFactory` | `GraphExtractorEngineFactory` | 对整个 `GraphExtractor` 打桩（它是 `final`） |
| `VectorQaWorkerLauncher` | `ForkedJvmVectorQaWorker` / `InProcessVectorQaWorker` | 换成容器作业、或测试内直跑 |
| `SshTunnelSpec` | — | 隧道参数值对象 |

`core` 侧另有四个 SPI：`HttpTransport`、`LlmClient`、`EmbeddingClient`(+`EmbeddingRoute`)、
`GraphBackend`(+`GraphBackends`) / `VectorStore`(+`VectorStores`)。

#### 8.2.5 `adapter/` — 外部系统适配（15 个类）

`OpenAiCompatibleLlmClient`（properties 驱动，供宿主覆盖 `RoutedLlmClient`）、
`JdkHttpTransport`（Milvus / HugeGraph / embedding 共用）、`MinaSshTunnelTransport`、
`PoiXlsxTextExtractor` + `SheetJsCell` / `SheetJsRange` / `SheetJsGrid`（三个包级类被两个
extractor 与 `PoiWorkbookReader` **共用一份单元建模**）、`PoiDocxTextExtractor`、
`PdfBoxTextExtractor`、`PoiWorkbookReader`、`SimpleXlsxWriter`、`BuiltinTemplateLibrary`、
`GraphExtractorEngineFactory`、`ForkedJvmVectorQaWorker`、`InProcessVectorQaWorker`。

#### 8.2.6 `web/` — 接口层（21 个类）

| 类 | 职责 |
| --- | --- |
| `OrgGraphController` | `/api/org-graph` 的 49 个端点；`@RequestMapping("/**")` 兜底给 404 |
| `VectorQaController` + `VectorQaRouter` | 类级 `@RequestMapping(PREFIX)` + 方法级 `{"", "/**"}` 把整条前缀交给自研 router（`:param` 段匹配、段数必须相等）（决策 A8） |
| `VectorQaHttpRequest/Response`、`VectorQaQuery`、`VectorQaRouteContext` | 把 Servlet 请求/响应适配成 router 需要的形状；`body()` 里判 20MB 上限 |
| `VectorQaOptionsFilter` | 在进 `DispatcherServlet` **之前**答 OPTIONS（204 + 三条 CORS 头） |
| `GraphBuilderToolsController` | `/api/graph-builder/tools/node-review`（专有壳、专有 Content-Type） |
| `AuditStreamController` | SSE 端点（自己折算 64MB 上限、逐帧 flush） |
| `HealthController` / `StaticExtrasController` | 探活（恒三键）/ 文档与工具页 |
| `Api` | 响应壳工厂（`ok` / `fail` / `fail(+validation)` / `failWithDetails`） |
| `GlobalExceptionHandler` | 异常翻译（§3.7） |
| `RequestLogFilter` / `OrgGraphRequestLogs` / `RequestContexts` | 访问日志 + `X-Request-Id` + 请求上下文 |
| `BodyLimitFilter` | 请求体限制（§5.8） |
| `ContentTypeWriter` | 反射写 Tomcat `MimeHeaders`，保住 `; charset=utf-8` 的空格 |
| `NotPorted` | 501 出口的统一构造 |
| `SpaResourceResolver` | SPA 深链回落 `index.html` |

### 8.3 `web/`（前端）

技术栈：Vite 5 + React 18 + TypeScript 5.5 + antd 5.20 + react-router 6 + dagre（布局）+
react-resizable-panels。`@` 别名指向 `/src`；`base` 由 `VITE_BASE` 控制（子路径部署用）。

| 路由 | 页面 | 说明 |
| --- | --- | --- |
| `/` → `/auto-build` | `pages/GraphBuilder/AutoBuilderPage` | 默认落地页；**纯文件导入驱动**（对话建图已移除） |
| `/builder` | `pages/GraphBuilder` | 图谱编辑器：`manual/`（节点面板、属性面板、场景列表编辑、AI 辅助抽屉、模板库抽屉、领域树）+ `display/GraphDisplayView`（画布与节点评审）+ `lib/`（布局、图算法、diff、边规则、模板 schema、画布视觉、iframe 桥） |
| `/review` | `pages/GraphBuilder/review/ReviewWorkbenchPage` | 审核工作台：质量流水线面板、发布预览、门禁弹框、审核导出 |
| `/management` | `pages/GraphManagement` | 资产管理：注册弹框、资产详情抽屉、内容浏览、版本 diff |
| `/vector-qa` | `pages/VectorQa` | 向量质检工作台：配置面板、意图卡、向量化面板、评测面板、报告面板、明细表、LOO/离群/配对视图、运行对比 |
| `/knowledge/graph/*` | — | 旧路径重定向 |

共享件：`shared/`（草稿历史抽屉、资源注册表抽屉、版本 diff 抽屉）、
`api/orgGraph.ts`（org-graph 全量客户端 + 39 个 interface）、`api/vectorQa.ts`（2279 行，
按契约冻结处理）、`utils/logger.ts`（浏览器侧同一套日志口径 + `X-Request-Id` 串联）、
`utils/antdStatic.tsx`。

开发拓扑：`npm run dev:web` 起 Vite（:5273），`/api` 代理到后端（`GRAPH_SERVICE_URL`，
默认 `http://localhost:3000`）；`/tools` **不代理**——唯一源是 `web/public/tools/`，
dev 由 Vite 从 `public/` 静态出（Vite 的 proxy 中间件注册在 `servePublicMiddleware`
**之前**，一旦代理就会把 `public/tools/` 整个盖掉，builder 页的 iframe 直接白屏）。

### 8.4 模块协作矩阵

| 业务动作 | 接口层 | 服务层 | 内核 | 存储/外部 |
| --- | --- | --- | --- | --- |
| 注册资产 | `OrgGraphController` | `OrgGraphService` | `Json` / `Timestamps` | `AssetRegistryStore` + `BuiltinTemplateLibrary` |
| 抽取建图 | 同上 | `ExtractService` | `ExtractChunker` / `GraphExtractor` / `IdTreeMapper` / `GraphProjector` / 两关校验 | `ExtractCacheStore` + `LlmClient` |
| 质量扫描 | 同上 | `QualityPipelineService` | `QualityScan` / `QualityScore` / `QualityIgnores` / `QualitySemantic` | `AssetStore`（`quality/scans`）+ `QualityScanCache` |
| AI 审核 | `AuditStreamController` | `AuditStreamService` | `GraphAudit` / `AuditPrompt` / `AuditPartition` / `PartitionedAudit` | `LlmClient`（SSE 输出） |
| 增强与审核应用 | `OrgGraphController` | `QualityPipelineService` | `EnhanceProposals` / `ReviewStore` / `ReviewApply` / `GraphProjector` | `AssetStore`（草稿 + `quality/`） |
| 发布 | 同上 | `OrgGraphService` + `QualityPipelineService` | 两关校验 + `QualityScore` | `AssetStore`（版本 + manifest） |
| 部署 | 同上 | `DeployService` + `DeployTargets` + `DeployStepPlan` + `ServerBaselineReader` + `SshTunnels` | `GraphDeployer` / `SceneMaterials` / `EmbeddingService` / 两后端 / `DeployClosure` / `DeployManifest` | Neo4j / HugeGraph / Milvus + `deploy-manifests.json` |
| 向量质检 | `VectorQaController` + `Router` | `VectorQaService` + `VectorQaJobRegistry` + `VectorQaMaintenance` | `vectorqa/*` 全域 | `VectorQaStore`（任务目录）+ fork 子 JVM |

---

## 9. 横切设计

### 9.1 配置管理

**来源与优先级**（已实测）：

```
命令行 --key=value  ＞  -D 系统属性  ＞  真环境变量  ＞  config/config.yml  ＞  jar 内 application.yml 默认值
```

- 外置配置靠 `spring.config.import: "optional:file:config/config.yml"` 加载，
  **相对进程工作目录**解析；`optional:` 保证文件缺失照常启动。
- ⚠ Spring Boot **不读 `.env`**。要复用既有 `.env`，需由外部灌进环境
  （`docker run --env-file` / systemd `EnvironmentFile=` / `set -a; source .env; set +a`）。
- ⚠ `config.yml` 里**一律用环境变量名**（`DATA_DIR`、`LLM_ENDPOINT`…），不用 Spring 属性名。
  用属性名并写**字面值**会把 jar 内那条 `${DATA_DIR:data}` 整条顶掉 ⇒ **环境变量从此失效**；
  要用属性名就仍写成占位符形式（`data-dir: ${DATA_DIR:/abs/data}`）。
- 少数项在 jar 内 yml 里就是字面值（`draft-history-keep`、两个 body 上限），只能用属性名改。

**配置分组**

| 组 | 关键项（默认值） | 说明 |
| --- | --- | --- |
| 服务与数据 | `PORT`(3000)、`DATA_DIR`(`data`)、`REQUIRE_PUBLISH_APPROVAL`(true)、`draft-history-keep`(10) | 相对路径按**进程工作目录**解析 |
| 静态托管 | `WEB_DIST_DIR`(`web/dist`)、`DOCS_DIR`(`docs`)、`TOOLS_DIR`(`web/public/tools`) | 置空即关；dist 内无 `index.html` 自动退避 |
| 模板库 | `BUILTIN_TEMPLATE_DIR`(`graph-builder-templates`)、`DEFAULT_TEMPLATE_KEY`(空=关闭) | 开启默认模板 key 是**刻意偏离**既有 400 契约 |
| LLM | `LLM_ENDPOINT` / `LLM_KEY` / `LLM_MODEL` / `LLM_PATH`(`/chat/completions`) / `LLM_REASONING_EFFORT`(low) / `LLM_MAX_TOKENS`(8192) / `LLM_TIMEOUT_MILLIS`(300000) + `provider-keys` 直传表（`DEEPSEEK_KEY` / `QWEN_KEY` / `KIMI_KEY` / `GLM_KEY` / `VOLCANO_KEY` / `SILICONFLOW_KEY` 等） | 全空也能启动，AI 端点调用时 503 |
| 向量化 | `QWEN_EMBEDDING_*`、`SILICONFLOW_EMBEDDING_MODEL`、`INTENT_EMBEDDING_ROUTE`、`EMBEDDING_CACHE_MAX_ENTRIES`(20000) | 条数直接决定常驻堆 |
| 部署 | `deploy.neo4j.*` / `deploy.hugegraph.*` / `deploy.milvus.*`（各含 `ssh.*` 七件套）、`HUGEGRAPH_CLEAN_BATCH`(空→100)、`SCENE_VECTOR_GRAPH_ID` | 隧道 host 留空即不建隧道 |
| 闭合校验 | `CLOSURE_CONTENT_STRICT`(fail)、`CLOSURE_STRICT_LEAF`(fail)、`CLOSURE_HASH_MODE` / `CLOSURE_ID_SET_MODE` / `CLOSURE_VECTOR_SCALARS` / `CLOSURE_VECTOR_FRESHNESS` / `CLOSURE_PROPS_MODE`（空→warn）、`ORG_GRAPH_MANIFEST_PATH` | 五类各自 off/warn/fail 独立灰度 |
| 向量质检 | `VECTOR_QA_DATA_DIR`、`VECTOR_QA_WORKER_JVM_ARGS`(`-Xshare:auto -XX:TieredStopAtLevel=1`)、`VECTOR_QA_KILL_WAIT_MILLIS`(5000) | — |
| 日志 | `LOG_LEVEL`(info)、`SLOW_REQUEST_MS`(5000)、`logging.level.*` | 前两个管 AppLog 业务行，第三个只管框架日志 |
| Spring 原生 | `server.tomcat.max-swallow-size`(-1)、`spring.servlet.multipart.*`(64MB)、`spring.jackson.*` | 一般不用动 |

### 9.2 日志与可观测性

**两套日志并存，刻意不合并**（决策 A10）：

| 套 | 载体 | 级别控制 | 用途 |
| --- | --- | --- | --- |
| 业务日志 | `core/logging/AppLog` 直出 `System.out`/`System.err` | `LOG_LEVEL` / `graph-builder.log-level`（`debug｜info｜warn｜error｜silent`，默认 info） | 业务链路开始/结束 + 耗时、逐批进度、失败原因 |
| 框架日志 | slf4j + logback | `logging.level.*` | Spring / Tomcat / 装配期问题 |

**行格式即契约**：`<ISO> <LEVEL 左对齐 5> [<module>] <message> <meta JSON>`。

脱敏与截断（`AppLog` 常量）：

| 项 | 值 |
| --- | --- |
| 敏感键正则命中 | 值替换成 `[REDACTED]`（API Key / 密码 / token 一类） |
| 字符串截断 `MAX_STRING` | 300 |
| 堆栈截断 `MAX_STACK` | 2000 |
| 数组截断 `MAX_ARRAY` | 20 项，超出追加 `…(+N项)` |
| 嵌套深度 `MAX_DEPTH` | 3 |
| `errorFields` | `Throwable` 折成结构化字段，键序固定 |

**请求链路可观测**：

- 每个请求签发/回显 `X-Request-Id`；后端记「请求开始/完成」，前端 `web/src/utils/logger.ts`
  打同一个 id ⇒ 浏览器控制台与后端日志能串成一条链。
- 超过 `SLOW_REQUEST_MS`（默认 5000）额外记一条「慢请求」warn。
- `durationMs` 覆盖整条链路（过滤器在最外层，连 413 也能记到）。
- `log.timer()` 给业务链路计时，`durationMs` 恒排第一。
- 排障建议：`LOG_LEVEL=debug` 打开请求明细与逐批处理进度。

**其他可观测量**：部署进度表（`GET /deploy-progress`）、抽取进度（`GET /extract-progress`）、
vector-qa 队列位置与运行记录、manifest 审计日志（`GET /assets/{id}/audit`）、
闭合校验的 failures/warnings（中文串，原样进部署进度与审计）。

### 9.3 异常处理设计

| 层 | 策略 |
| --- | --- |
| 内核（core） | 纯函数**不抛业务异常**，返回结构化结果（`ValidationReport` / `Comparison` / `Decision`）；协议层失败抛 `RemoteServiceException`（带内部 code）或 `HttpTransportException` |
| 服务层（server） | 把内核结果翻译成 `GraphBuilderException(code, message, statusCode)`；入参守卫一类抛 `IllegalStateException`（落回 `500 + ORG_GRAPH_ERROR`） |
| 接口层 | `GlobalExceptionHandler` 统一翻译（§3.7）；**专有壳端点自己吃掉异常**（`NodeReviewService`、`AuditStreamService`），避免被翻成标准壳 |
| 后台作业 | 部署/抽取/vector-qa 的后台失败**不冒泡到 HTTP**：写进进度表的 `status:"failed"` 与 `error`，`POST` 仍返回 200 `started` |
| fail-open 场景 | 语义质检、AI 审核、文档分诊的相关性评估：模型不可用只降级/告警，**不阻断**确定性结果 |
| fail-closed 场景 | 发布门禁、部署闭合校验（默认 fail）、增量缺基线（409）、骤减防线：**宁可失败也不静默降级** |

设计原则：**「静默降级」是本系统最忌讳的失败模式**。历史上两处真实事故都属于这一类
（增量缺基线静默转全量清图重写；图库 HTTP 响应壳读错字段导致每条查询返回 0 行但写入照发），
修复方式都是改成显式失败 + 明确文案。

### 9.4 并发与线程模型

| 执行体 | 类型 | 命名 | 用途 |
| --- | --- | --- | --- |
| Tomcat 请求线程 | 容器池 | — | 所有同步端点 |
| 部署作业 | `Executors.newCachedThreadPool` | `graph-deploy-N`（守护） | `POST /deploy-graph` 的后台收敛 |
| 增强提议任务 | `Executors.newCachedThreadPool` | `org-graph-enhance`（守护） | `async` 提议生成 |
| vector-qa 向量化 | **单线程串行队列**（`ArrayList` + pump） | — | 全局最多 1 个 |
| vector-qa 质检/评测 | **单线程串行队列** + fork 子 JVM | — | 全局最多 1 个 |
| vector-qa 维护 | `ScheduledExecutorService`（守护线程） | — | 惰性过期清理 + 关停 hook |
| 分批 AI 审核 | 注入式 `executor`（`PartitionedAudit`） | — | 大图分批并行 |
| 向量化攒批 | 固定 2 并发（`EmbeddingService.CONCURRENCY`） | — | 进度事件按组序发出，不依赖调度 |

**锁与共享状态**

- `AssetStore` 的 per-asset `ReentrantLock`：同一资产的写路径串行化（**仅进程内有效**）。
- 内存态注册表（进度/任务/队列）都是单实例状态：`ConcurrentHashMap` 或 `synchronized` 保护。
- 时钟与随机数注入（决策 A5）⇒ 无隐藏的全局可变状态。

**多副本部署的硬约束**（源于 A3 + A6）：

| 约束 | 原因 |
| --- | --- |
| 写路径（`/save`、`/publish`、`/reviews/apply`、`/draft-restore`、资产维护）**必须单副本或停机窗口切换** | per-asset 锁跨进程无效，两侧同时写会互相归档对方产物、丢更新 |
| `POST` 与其进度轮询**必须粘到同一实例** | 进度表在进程内存（部署、抽取、增强任务三处） |
| vector-qa **不可与既有 Node 版双跑** | 两侧的 prune 会互删 `data/vector-qa/tasks/` |
| 只读/计算端点可逐端点灰度 | 无写副作用 |

### 9.5 性能与容量设计

| 关注点 | 设计 |
| --- | --- |
| 常驻堆 | 向量缓存是主要来源：≈ 条数 × 29KB（1024 维装箱 `DoubleNode`；紧凑 double 数组约 8KB）。默认上限 20000 ≈ **580MB**；经验公式 **条数 × 29KB × 1.4 < `-Xmx`** |
| OOM 防护 | 向量缓存落盘改成**逐条流式写** + `.tmp` → `move`（不再有几百万字符的中间 `String`） |
| 批大小 | Milvus `upsert`/`prune` 默认 500（远端建议 100，遇 408 自动减半重试）；HugeGraph 清理批默认 **100**（服务端 `evaluationTimeout=30s` 是硬上限，实测 300≈29.5s、500 超时并整批回滚）；清理轮次上限 `ceil(initial/batch)+20` |
| 缓存 | 质检扫描 LRU 50 条 / 10 分钟；向量磁盘缓存 sha256 键；抽取断点缓存避免重烧 token |
| 超时 | LLM 默认 300s；慢请求阈值 5s；nginx 侧 `proxy_read_timeout 3600s`（分块抽取实测 ~128s/块，22 块 3 并发 ≈16 分钟，900s 会正点超时） |
| 冷启动 | vector-qa 子进程用 `-Xshare:auto -XX:TieredStopAtLevel=1` 压启动时间 |
| 分页 | 质检 finding 服务端分页（默认 500 / 上限 2000）；内容浏览 `limit` 上限 200；vector-qa 明细独立 `pageSize` |
| 前端体积 | `vite build` ≈4671 模块；产物由后端同源托管，nginx 侧开 gzip |

### 9.6 安全设计

| 方面 | 现状与设计 |
| --- | --- |
| 认证授权 | **应用自身不做**（§2.5）。必须由宿主平台或网关承担；`/docs/**` 与 `/tools/**` 默认对外暴露，不需要时用 `DOCS_DIR=` / `TOOLS_DIR=` 关掉 |
| 凭据管理 | 全部经环境变量注入，仓库不提交任何真实密钥；`config/config.yml`、`.env`、`*.key`、`*.pem`、`.npmrc` 均已 gitignore |
| 日志脱敏 | `AppLog.SENSITIVE_KEY` 命中即 `[REDACTED]`；长文本/堆栈/数组/深度四道截断，避免把整份文档写进日志 |
| 子进程隔离 | vector-qa 子进程环境**白名单三键**（`PATH`/`JAVA_HOME`/`LANG`）⇒ 模型 Key 天然缺席，「计算过程不调模型」是结构性保证；父死子亡看门狗防孤儿 |
| 输入限制 | 请求体分档限流（64MB / 20MB / 1MB）；multipart 64MB；`assetId` 与 `version` 用正则约束（目录穿越卡在 `^org-graph-v\d+$`） |
| 路径安全 | 所有落盘路径由 `DataPaths` 从 `data-dir` 派生，不接受调用方给的路径；上传文件名先 `slice(0,200)` 再取扩展名 |
| CORS | 同源部署，不配 allowed origins；vector-qa 的 OPTIONS 由应用自己答三条固定头，网关不得叠加 |
| 错误信息 | `server.error.include-message: never`、`include-stacktrace: never`；但 ⚠ `GlobalExceptionHandler` 的 500 兜底会透传原始 `message`（契约要求），因此内部异常消息**不得**包含凭据 |
| 静态资源 | SPA 回落只回 `index.html`；`SpaResourceResolver` 不做任意路径拼接 |
| 依赖授权 | 刻意选 Apache MINA SSHD（Apache 2.0）而非 JSch（LGPL 争议）；POI/PDFBox/SSHD 均 optional，宿主可整体排除 |

### 9.7 扩展点设计

**Bean 覆盖点**（全部 `@ConditionalOnMissingBean`，注册同名 Bean 即整体接管）：

| 覆盖点 | 类型 | 典型场景 |
| --- | --- | --- |
| `llmClient` | `LlmClient` | 接私有模型网关（覆盖后 `RoutedLlmClient` 让位） |
| `embeddingClient` / `EmbeddingRoute` Bean | 向量化通道 | 私有化向量化服务（注入伪路由） |
| `httpTransport` | `HttpTransport` | 换成宿主的出站客户端（带熔断/代理） |
| `graphBackends` / `vectorStores` | 注册表 | `registerBackend("neo4j", 自己的实现)` 遮蔽内建工厂 |
| `sshTunnelTransport` | `SshTunnelTransport` | 宿主有自己的网络出口 |
| `xlsxTextExtractor` / `docxTextExtractor` / `pdfTextExtractor` / `workbookReader` / `xlsxWriter` | 文档与工作簿 | 排除 POI/PDFBox，或换解析中台 |
| `extractEngineFactory` | `ExtractEngineFactory` | 换抽取引擎 |
| `vectorQaWorkerLauncher` | `VectorQaWorkerLauncher` | 换成容器作业 / 进程内直跑 |
| `embeddingService` | `EmbeddingService` | ⚠ 覆盖后必须自己保证 `shutdown()`（挂在 `destroyMethod`）仍被触发，否则最后一批缓存不落盘 |
| `dataPaths` / `assetStore` / `assetRegistryStore` | 存储层 | 换成数据库存储（需自行保证文件格式兼容或整体替换） |
| `deployOrchestrator` / `serverBaselineReader` / `deployTargets` | 部署编排 | 接入宿主的发布系统 |

⚠ 两个同类型 Bean 并存会 `NoUniqueBeanDefinitionException`；`@ConditionalOnBean` 在
`@Import` 的配置类里不可靠，因此内置实现让位一律靠 `@ConditionalOnMissingBean` + `@Order`。

**内核复用**：只依赖 `graph-builder-core` 即可在自己的发布流程里插一道
「模板校验 + 质量评分」门禁（`X6GraphTemplateValidator` + `QualityScan` + `QualityScore`
都是纯函数，零 IO、零 Spring）。

### 9.8 JS 语义兼容层（横切约束）

本系统的一个显著设计特征是**显式建模 JavaScript 语义**。原因是硬约束 1 与 2：
响应体与落盘文件都要与既有产物逐字节一致，而 JS 与 Java 在下列口径上不同。

| 口径 | JS 行为 | Java 默认行为 | 兼容层 |
| --- | --- | --- | --- |
| 真值判定 | `0 / '' / null / undefined / NaN / false` 为假 | 无此概念 | `JsonValues.truthy` |
| 字符串化 | `String({})` = `[object Object]`、`String(null)` = `''` | 抛异常或 `null` | `JsonValues.jsString` |
| trim | 含 JS 宽空白集（`\uFEFF` 等） | `String.trim` 只到 `\u0020` | `JsonValues.jsTrim` |
| 对象键枚举序 | 数组索引键按数值升序先出，其余保插入序 | 保插入序 | `JsObjectKeys` |
| 浮点字面量 | `1e21 → "1e+21"` | `Double.toString → "1.0E21"` | `JsNumberNode` |
| `toFixed` | 按二进制精确值舍入 | `BigDecimal.valueOf` 走最短十进制 | `JsNumbers` |
| 排序 | `Array#sort` 稳定，比较结果 `NaN` 当 `+0`；`\|\|` 对 `0/-0/NaN` 都短路 | `Double.compare` 区分 `NaN` | `jsCompare` 一类的局部实现 |
| 相等 | `-0 === 0`、`1 ≠ "1"`（严格比较处） | — | 逐调用点显式处理 |
| UTF-8 解码 | 代理区替换粒度不同 | — | `JsUtf8` |
| `localeCompare` | ICU 排序 | `Collator` 实现相关 | `JsCollations`（并记录哪些点可安全用 `compareTo`） |
| `undefined` 键 | `JSON.stringify` **整个丢掉该键** | 写 `null` | 逐键挑选（`copyUnlessUndefined`） |
| `error.name` | `Error` | Java 类名 | `JsErrorName` |
| `new URL()` | WHATWG 归一化 | `URI` 语义不同 | `JsUrl` |
| 正则 | `$` 只匹配串尾（非 multiline） | `$` 还匹配末尾换行前 | 用 `\z` 替代（如表格后缀判定） |

**纪律**：新增任何「键集来自用户数据」的序列化路径，必须复用兼容层而不是直接
`ObjectNode.put`；否则两侧产物在用户数据上必然分叉，而这种分叉**只有逐字全比才抓得住**
（历史上已出现三次「golden 没变 ≠ 行为没变」的盲点事故，见 `docs/03-parity-testing.md` §7.28）。

---

## 10. 质量保障与测试设计

### 10.1 三层验证策略

| 层 | 载体 | 期望值来源 | 何时跑 | 保证什么 |
| --- | --- | --- | --- | --- |
| **L1 单元/契约** | 两个模块的 `src/test`（207 个测试文件，≈1780 个用例） | 内联常量或**随仓提交的 golden 资源**（32 份） | 每次 `mvn -B test` | 算法本身对（纯函数逐字节对拍） |
| **L2 双跑对拍** | `NodeParityTest`（6 例） | 既有实现**现场算出**，作用于真实资产数据 | 移植期每轮、上线前 | 在真实数据规模与真实字段组合下对 |
| **L3 端到端 HTTP** | 两个服务并行、共用同一份 `data/`，逐端点比响应 | 既有实现进程 | 灰度切换前 | HTTP 契约（状态码、响应壳、键序、错误码）对 |

L1/L2 便宜、可进 CI；L3 需要环境（socket + 双服务），人工执行。
本仓**不含** golden 生成器（`parity/` 已随既有实现下线一并删除），golden 是**冻结语料**：
`mvn -B test` 直接读，不需要 Node 环境。

### 10.2 测试分类

| 类别 | 代表 | 特点 |
| --- | --- | --- |
| 纯函数 golden 对拍 | `GraphAuditGolden`、`EnhanceGolden`、`GraphBackendGolden`、`DeployGolden`、`EmbeddingGolden`、`VectorQa*Golden` | 读 `src/test/resources/parity/*.json`，逐字段（含键序）比对；golden 里另存 `caseCounts`，Java 侧有**覆盖守卫**直接读它，防止「少跑了用例还算绿」 |
| 数值/字节口径 TSV 语料 | `ssf-golden.tsv`、`ssf-table-golden.tsv`、`jsnums-golden.tsv` | 钉 SheetJS SSF 渲染与 JS 数字口径 |
| 路由面契约 | `*RoutesEndpointTest`、`VectorQaControllerMappingTest`、`VectorQaOptionsFilterTest` | 钉注册路径、响应壳、响应头字面量、Servlet 派发面 |
| 行为测试（非 golden） | `Neo4jBackendIncrementalTest`、`IncrementalClosureHardeningTest`、`HugeGraphBackendTest.cleaningBatchDefaultsTo100` | 钉 golden 语料**盲点**上的行为（例如「清理阶段假库恒空」「最大库只 9 个顶点」） |
| 二进制夹具 | `src/test/resources/fixtures/sample*.{docx,pdf,xlsx,xls}`、`vq-*.xlsx`（含损坏件、扫描件、1904 纪元、隐藏行列、公式、多 sheet） | 解码器的边界与降级 |
| 装配测试 | `ServerConfigurationWiringTest`、`HealthControllerTest`、`SpaResourceResolverTest` | 用 `MockHttpServletRequest` 压 `ResourceHttpRequestHandler`，**不绑端口**（验证环境禁 socket） |

### 10.3 测试纪律（防「假绿」）

1. **只跑 server 模块必须带 `-am`**：core 没 `mvn install` 进本地仓库时，
   `mvn -pl graph-builder-server test` 会因解析不到 `graph-builder-core:1.0.0` 直接失败，
   报错看起来像依赖缺件而不是模块没构建。
2. **定向跑多个测试类用逗号**：`-Dtest=A,B`。写成 `-Dtest=A+B` 会**匹配不到任何类**，
   再配上 `-Dsurefire.failIfNoSpecifiedTests=false` 就成了「零测试也 BUILD SUCCESS」的假绿。
3. **判定不能只看退出码**：跑变异/反向验证时必须解析 `target/surefire-reports/*.xml`，
   实证「预期的测试类确实出现且 `tests > 0`」，否则记 INVALID（既不算红也不算绿）。
4. **golden 没变 ≠ 行为没变**：上游改动可能整体落在语料盲点上（历史上发生过：重跑后 0 diff，
   但两处真改动都没被语料覆盖）。⇒ 每次同步都要补**行为测试**兜住盲点。
5. **文案常量不手抄**：`NodeReviewText` 一类由脚本从源机械抽取生成整个 Java 文件，
   抽不到就抛，绝不回落成硬编码。

### 10.4 验证命令

```bash
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64
mvn -B test                                      # 全量（每轮的正规验证命令）
mvn -B -o test -pl graph-builder-core,graph-builder-server   # 离线
mvn -B -pl graph-builder-server -am test                       # 只跑 server（必须 -am）
mvn -B -Dtest=QualityScoreTest,GraphAuditGolden test           # 定向（逗号，不是加号）
mvn -q -DskipTests package                     # 出 fat jar
mvn -q -DskipTests -DskipBootJar package       # 只出普通 jar（宿主以 starter 集成时更快）
npm run build:web                              # 前端产物（tsc && vite build → web/dist）
```

⚠ **平台差异**：Linux/macOS 全绿；Windows 上另有 32 例因路径分隔符失败（core 6 + server 26），
属已知问题，不是回归。

### 10.5 验收口径

| 项 | 口径 |
| --- | --- |
| 单元/契约 | `mvn -B test` BUILD SUCCESS，用例数不少于上一轮 |
| 冒烟 | `docs/04-integration-guide.md` §8 的清单（探活 → 模板库 → 资产 → 校验 → 质检 → 内容浏览 → 增强与审核 → 部署目标） |
| 真机 | `V9-host-runbook.md`：需要 socket 的部分（SSH 握手、真实图库部署、SSE 真机、vector-qa 真机 HTTP 冒烟 ①–⑨、nginx 灰度切换） |
| 端到端 diff | 逐端点比响应体字节（含键序与响应头字面量） |

---

## 11. 部署与运维设计

### 11.1 构建

```bash
# 后端（JDK 17 + Maven）
mvn -q -DskipTests package                 # fat jar：graph-builder-server/target/graph-builder-server-1.0.0.jar
mvn -q -DskipTests -DskipBootJar package   # 普通 jar（宿主以 starter 方式集成）
mvn -B -o -DskipTests package              # 离线也能出 fat jar（repackage 所需的七个构件已在本地 ~/.m2）

# 前端（Node ≥ 18；node_modules 随仓带来，离线可构建）
npm run install:web && npm run build:web   # → web/dist（含 tools/graph-intent-visual.html）
```

`spring-boot-maven-plugin` 收在**默认激活**的 `boot-jar` profile 里；换机器缺件时用
`-DskipBootJar` 退回普通 jar。parent pom 显式钉 `commons-codec:1.17.0`
（Boot BOM 会压到 1.16.1，而 POI 5.3.0 要 1.17.0）。

### 11.2 启动

```bash
# 必须在**仓库根**起服务（data-dir / web.dist-dir / config/config.yml 都按进程工作目录解析）
PORT=3000 java -jar graph-builder-server/target/graph-builder-server-1.0.0.jar

# 换数据目录 / 换前端产物 / 只要 API
DATA_DIR=/abs/data WEB_DIST_DIR=/abs/web/dist PORT=3000 java -jar <jar>
WEB_DIST_DIR= java -jar <jar>          # 纯 API

# 排障
LOG_LEVEL=debug SLOW_REQUEST_MS=3000 java -jar <jar>

# 小内存机器（务必）
EMBEDDING_CACHE_MAX_ENTRIES=4000 JAVA_OPTS="-Xmx2g" scripts/dev-up.sh
```

| 探活 | 说明 |
| --- | --- |
| `GET /healthz`、`GET /api/health` | 恒三键裸响应 `{"ok":true,"service":"graph-builder","time":"…"}` |
| 启动自检日志 | 「模板库 补 N 个 / 已有 M 个」、「可用资产数」；`Started GraphBuilderApplication in X.Xs` |
| 自检（不绑端口） | `java -jar <jar> --spring.main.web-application-type=none` |

### 11.3 进程与资源要求

| 项 | 要求 |
| --- | --- |
| JDK | 17（ fat jar 内含 `PropertiesLauncher`，vector-qa 子进程要用） |
| 堆 | 见 §9.5 的经验公式；4GB 机器务必显式给 `-Xmx` 并压低 `EMBEDDING_CACHE_MAX_ENTRIES` |
| 磁盘 | `data/` **必须可写**；向量缓存与 vector-qa 任务（含上传原件与 `.f32`）会持续增长 |
| 副本数 | 写路径**单副本**或停机窗口切换；只读端点可多副本（§9.4） |
| systemd | `TimeoutStopSec` **> 10s**（建议 60）：关停要 SIGTERM → 5s → SIGKILL 两级升级 |
| 网络出口 | LLM 网关、向量化端点、Neo4j(7474 HTTP tx)/HugeGraph(8080)/Milvus(19530)，或对应的 SSH 主机 |

### 11.4 灰度切换与回滚

按**写副作用**分组切换（完整表见 `docs/02-api-contract.md` §6）：

| 组 | 路径 | 粒度 |
| --- | --- | --- |
| A 资产写路径 | `/assets/**`、`/save`、`/publish`、`/draft-restore` | **整组同切**，不可拆（per-asset 锁只在进程内生效） |
| B 只读/计算 | `/status`、`/load`、`/template(s)`、`/validate`、`/release-gate`、`/quality/**`、`/reviews`、`/review-session`、三个文档端点、`/deploy-targets`、`/deploy-preview`、`/resolve-entities`、`/fill-gaps` | 可逐端点灰度 |
| B2 增强与审核写 | `/enhance/proposals` + 其 `/task`、`/reviews/decide` | `/enhance/proposals` 与其 `/task` **必须同切**（任务表在进程内存） |
| B3 采纳与应用 | `/reviews/apply` | **随 A 组同切**（写草稿 + 草稿源表 + 归档旧稿） |
| B4 部署编排 | `/deploy-graph` + `/deploy-progress` | **两者必须同切**；且两侧必须**同版本**（旧版对「增量缺基线」会静默转全量清图重写） |
| D 独立域 | `/api/vector-qa/**`、`/api/graph-builder/tools/node-review` | vector-qa 整条前缀一次切，**不可双跑**；网关**别再注入 CORS** |

当前状态：全工程**无条件 501 已归零**，只剩 `DocumentParseService` 一处**条件性** 501
（宿主排除 POI/PDFBox 时）⇒ 推荐配置是**整个 `/api/org-graph/` 前缀一次性切换**，
前提只剩「Java 侧装配好 `LlmClient`」。

回滚触发条件：任一组的响应体字节 diff 不为零、5xx 比例异常、写路径出现互相归档/丢更新。
回滚动作：网关把该组路径指回既有实现即可——**数据目录共用，无需迁移**。

### 11.5 常见故障与排查

| 现象 | 可能原因 | 处置 |
| --- | --- | --- |
| 数据写到了意料之外的目录 | 相对路径按**进程工作目录**解析，而 cwd 不是仓库根 | 给 `DATA_DIR` 绝对路径 |
| `config/config.yml` 不生效 | 用了 Spring 属性名 + 字面值，把 `${DATA_DIR:data}` 整条顶掉；或 cwd 不对 | 改用环境变量名，或属性名仍写占位符形式 |
| `.env` 不生效 | Spring Boot **不读 `.env`** | `docker run --env-file` / systemd `EnvironmentFile=` / `set -a; source .env; set +a` |
| 部署收尾 `OutOfMemoryError` | 向量缓存常驻堆（条数 × 29KB）超过默认堆 | 压低 `EMBEDDING_CACHE_MAX_ENTRIES` + 给 `-Xmx` |
| HugeGraph 清理「看起来没生效」 | `HUGEGRAPH_CLEAN_BATCH` 调大导致 30s `evaluationTimeout` 超时并**整批回滚** | 保持默认 100（或更小） |
| 部署卡在 `indexing` | Neo4j HTTP tx 响应壳字段读错（历史 bug，已修）；或转发端口不是 7474 | 核对 `NEO4J_SSH_FORWARD_PORT=7474` |
| 增量每轮都降级全量 | 基线边数口径把 `HAS_SCENE` 锚定边算进业务边（已修）；或清单读不到 ⇒ 保守全量重写 | 看 `decideVectorRewrite` 的 reason 码（`manifest_missing` / `manifest_invalid` / `embedding_changed`） |
| 部署突然失败并提示内容偏差 | `CLOSURE_CONTENT_STRICT` / `CLOSURE_STRICT_LEAF` 默认 **fail** | 按报错文案的偏差类别判断：历史残留 → 跑一次全量对齐，或临时配 `warn`（**别配 `skip`/`off`**） |
| 前端拿不到 SSE 进度 | 网关缓冲了 | `proxy_buffering off`；长文档还要放宽 `proxy_read_timeout` |
| vector-qa 全域 404 | 注册路径拼错 | 先自证：`curl -i .../api/vector-qa/env` 必须 **200** |
| vector-qa 预检拿到 200 + `Allow` | `vectorQaOptionsFilter` Bean 被宿主覆盖或没装上 | 期望 **204 + 正好三条 CORS 头**，且没有 `Allow` / `Accept-Patch` |
| 413 的响应体是 nginx 的 HTML | 网关的 `client_max_body_size` 小于应用层上限 | org-graph 按 64MB、vector-qa 按 ≥20M（建议 32m）配置 |
| `Content-Type` 少了分号后的空格 | 容器换成 Jetty/Undertow，`ContentTypeWriter` 的反射**静默降级** | 语义等价（RFC 9110 OWS），但逐字对拍会红；换回 Tomcat 或接受偏离 |
| 关停后留下孤儿子进程 | `TimeoutStopSec` 太短，两级升级没跑完 | systemd 设 ≥ 60s |

### 11.6 真机验收

需要 socket 的验证项（SSH 握手与端口转发、真实图库部署、SSE 真机、vector-qa 真机 HTTP 冒烟、
nginx 灰度切换）全部收在 `V9-host-runbook.md`。设计上的取舍是：**能在沙箱里对拍的一律进 L1**，
剩下的显式列成人工验收项，而不是假装已验证。

---

## 12. 已知限制与技术债

| # | 限制 | 影响 | 缓解 |
| --- | --- | --- | --- |
| 1 | **无跨进程并发控制**（文件即数据库 + 进程内锁） | 写路径多副本会丢更新/互相归档 | 单副本或停机窗口切换（§9.4） |
| 2 | **进度与任务表在进程内存** | 重启即失；多副本轮询错位 | POST 与轮询粘同一实例；vector-qa 启动时从盘上恢复运行态 |
| 3 | **无内置鉴权** | 直接暴露即无访问控制 | 由宿主/网关承担；不需要时用 `DOCS_DIR=` / `TOOLS_DIR=` 关掉额外暴露面 |
| 4 | **向量缓存吃常驻堆** | 小内存机器部署大图会 OOM | 压条数 + 给堆；落盘已改流式 |
| 5 | **golden 已冻结、生成器不在本仓** | 上游改动后无法重刷期望值；且「golden 没变 ≠ 行为没变」 | 补行为测试兜盲点；生成器副本的正式归属是**未决项** |
| 6 | **Windows 上 32 例失败**（路径分隔符） | 本地开发体验 | 以 Linux/macOS 为准 |
| 7 | **xlsx 导出字节不与既有实现相同** | `Content-Length` 对不上，逐字节比对的客户端会红 | 对拍口径改为「读回 AOA 逐格相同 + 响应头逐项相同」 |
| 8 | **解码器两处简化** | HSSF（`.xls`）不建模 1904 纪元（老 `.xls` 日期按 1900 渲染，`.xlsx` 不受影响）；docx 的 `w:sym` 符号字符不转换，`w:sdt` checkbox 与脚注/尾注/批注正文不展开 | 已登记；必要时补实现 |
| 9 | **pdf 通道是已登记的刻意偏离** | 既有实现因 `pdf-parse` 2.x API 漂移对任何 pdf 恒 500；本实现按设计意图返回 200 | 端到端 diff 时不要当回归 |
| 10 | **`FETCH_UNAVAILABLE` 文案保留原文**（「当前 Node 运行时不支持 fetch」） | Java 侧触发条件是「没给 `HttpTransport`」，文案与事实不符 | 改写就对不上 golden，刻意保留 |
| 11 | **SSH 与 HugeGraph 通道未在真实服务上跑过**（验证环境禁 socket） | 首次联网部署有风险 | 按 `V9-host-runbook.md` 人工验收；建连失败报 502，**不静默降级** |
| 12 | **`ContentTypeWriter` 依赖 Tomcat 内部 API** | 换容器静默降级（少一个空格） | 语义等价；逐字对拍时需注意 |
| 13 | **`core` 的 JS 语义兼容层是长期负担** | 每处新增用户数据序列化都可能分叉 | 纪律见 §9.8；兼容层集中且有单测 |
| 14 | **500 兜底透传原始 message** | 内部异常文案可能对外可见 | 内部异常消息不得含凭据；日志侧有脱敏 |
| 15 | **对话建图能力已移除** | 旧客户端打 `builder-agent/**` 得 404 | `/auto-build` 页面保留（改为纯文件导入驱动） |

---

## 13. 演进方向与未决项

### 13.1 已明确的未决项

| 项 | 说明 |
| --- | --- |
| golden 生成器的正式归属 | 生成器目前只在仓外两处副本（且已不同步、其中一处不持久）。需要决定：正式收进本仓、独立成仓、还是彻底放弃重刷能力 |
| 版本快照源表 | `QualityPipelineService.resolveContext` 里标了 `TODO(phase-2)`：质检上下文还缺「版本快照源表」这条来源 |
| V9 剩余两步 | vector-qa 的 nginx 灰度切换 + 前端真机联调（都需要有 socket 的宿主机） |
| Windows 路径分隔符 | 32 例失败待修（不影响 Linux/macOS 交付） |

### 13.2 设计层面的演进方向

| 方向 | 动机 | 需要动的边界 |
| --- | --- | --- |
| **元数据落库** | 解除「写路径单副本」约束，支持水平扩展 | 替换 `store/` 的 `DataPaths` / `AssetRegistryStore` / `AssetStore`；需保证文件格式兼容或提供双向迁移；per-asset 锁改成分布式锁 |
| **作业外置** | 进度/任务表跨实例可见，重启不丢 | 把三个内存态注册表与 vector-qa 队列换成持久化任务表；`position` 语义要保持 |
| **鉴权内置** | 独立部署场景的最小访问控制 | 新增过滤器层；必须保证 `X-Request-Id`、响应壳与 404 契约不变 |
| **可观测性接入** | 指标/追踪进平台体系 | `AppLog.install(Sink)` 已经是接缝；再加 Micrometer 指标（当前刻意未引） |
| **兼容层瘦身** | 既有实现下线后，JS 语义兼容层的必要性下降 | 需先解除「逐字节对拍」这个约束；在此之前**不得**动 |
| **图库 SDK 化** | 官方 SDK 的功能面（事务、集群、类型映射）比裸 REST 强 | 与「不引 SDK 避免依赖冲突」的既定决策冲突，需宿主层面拍板 |

### 13.3 变更控制

任何改动都要回答三个问题（对应三条硬约束）：

1. **契约变了吗？** 变了就要走 §5.9 的变更流程，并评估前端与网关的影响面。
2. **数据格式变了吗？** 变了就要提供迁移路径，并确认「切回既有实现」是否仍可行。
3. **有测试钉住吗？** 纯函数改动补 golden/行为测试；路由面改动补 `*RoutesEndpointTest`；
   装配改动补 wiring 测试。

---

## 14. 附录

### 14.1 术语表

| 术语 | 含义 |
| --- | --- |
| 资产 / Asset | 一套独立治理的图谱（含私有模板、草稿、版本链） |
| 图谱文档 / GraphDocument | `nodes` + `edges` + `metadata` + `template_ref` 的完整 JSON |
| 源模型 / SourceModel | 图谱的表格态，投影器的输入 |
| 投影 / Projection | 源模型 → 图谱文档的**确定性**变换 |
| 两关校验 | 骨架关（`GEN_*`）+ 字段关（X6 模板校验器） |
| 门禁 / Release Gate | 发布前的强制检查，产出 blockers / warnings |
| finding | 一条质检发现（含 `code` / `severity` / `origin` / `layer`） |
| 提议 / Proposal | 由 finding 派生的可采纳修改建议（E01–E07） |
| 审核会话 / Review Session | 一次人工审核的上下文与决策记录 |
| 闭合校验 / Closure | 部署后「库里实际有的」与「本该有的」逐项比对 |
| 部署清单 / Deploy Manifest | 记录模型指纹与应有数量，L2（图库 `DeployMeta`）+ L1（本地 JSON） |
| 素材 / Scene Material | 向量化的输入单元（`title_description` / `alias` 两类） |
| golden | 冻结的对拍语料（期望值），随仓提交 |
| 对拍 / Parity | 与既有实现逐字节比对 |
| fail-open / fail-closed | 依赖不可用时「降级继续」还是「显式失败」 |

### 14.2 配置项索引（按环境变量名）

| 分组 | 环境变量 |
| --- | --- |
| 服务 | `PORT`、`DATA_DIR`、`REQUIRE_PUBLISH_APPROVAL`、`LOG_LEVEL`、`SLOW_REQUEST_MS` |
| 静态托管 | `WEB_DIST_DIR`、`DOCS_DIR`、`TOOLS_DIR` |
| 模板 | `BUILTIN_TEMPLATE_DIR`、`DEFAULT_TEMPLATE_KEY` |
| LLM | `LLM_ENDPOINT`、`LLM_KEY`、`LLM_MODEL`、`LLM_PATH`、`LLM_REASONING_EFFORT`、`LLM_MAX_TOKENS`、`LLM_TIMEOUT_MILLIS`、`DEEPSEEK_KEY`、`QWEN_KEY`、`KIMI_KEY`、`GLM_KEY`、`VOLCANO_KEY`、`SILICONFLOW_KEY` |
| 向量化 | `QWEN_EMBEDDING_API_KEY`、`QWEN_EMBEDDING_ENDPOINT`、`QWEN_EMBEDDING_MODEL`、`QWEN_EMBEDDING_API_STYLE`、`SILICONFLOW_EMBEDDING_MODEL`、`INTENT_EMBEDDING_ROUTE`、`EMBEDDING_CACHE_MAX_ENTRIES` |
| Neo4j | `NEO4J_DEPLOY_URL`、`NEO4J_DEPLOY_USER`、`NEO4J_DEPLOY_PASSWORD`、`NEO4J_DEPLOY_DATABASE`、`NEO4J_SSH_{HOST,PORT,USER,PASSWORD,KEY_FILE,LISTEN_PORT,FORWARD_HOST,FORWARD_PORT,DEBUG}` |
| HugeGraph | `HUGEGRAPH_DEPLOY_URL`、`HUGEGRAPH_DEPLOY_GRAPH`、`HUGEGRAPH_DEPLOY_GRAPHSPACE`、`HUGEGRAPH_DEPLOY_USER`、`HUGEGRAPH_DEPLOY_PASSWORD`、`HUGEGRAPH_API_STYLE`、`HUGEGRAPH_CLEAN_BATCH`、`HUGEGRAPH_SSH_*` |
| Milvus | `MILVUS_URL`、`MILVUS_COLLECTION`、`MILVUS_DB`、`MILVUS_INDEX`、`MILVUS_METRIC`、`MILVUS_DIM`、`MILVUS_UPSERT_BATCH`、`MILVUS_PRUNE_BATCH`、`MILVUS_TOKEN`、`MILVUS_USER`、`MILVUS_PASSWORD`、`MILVUS_SSH_*`；✅ 词表另有两个**可选**覆盖口 `MILVUS_LEXICON_COLLECTION`（默认派生 `<MILVUS_COLLECTION>_lexicon`）、`MILVUS_LEXICON_DIM`（默认 **4**，⚠ 2.6.0 拒绝 `dim=1`）——**都不必填**，⚠ 服务端部署目标不下发这两项 ⇒ 生产路径恒用派生名 + `dim=4`（`docs/07` §7.4） |
| 闭合与清单 | `CLOSURE_CONTENT_STRICT`、`CLOSURE_STRICT_LEAF`、`CLOSURE_HASH_MODE`、`CLOSURE_ID_SET_MODE`、`CLOSURE_VECTOR_SCALARS`、`CLOSURE_VECTOR_FRESHNESS`、`CLOSURE_PROPS_MODE`、`ORG_GRAPH_MANIFEST_PATH`、`SCENE_VECTOR_GRAPH_ID` |
| 向量质检 | `VECTOR_QA_DATA_DIR`、`VECTOR_QA_WORKER_JVM_ARGS`、`VECTOR_QA_KILL_WAIT_MILLIS` |
| 仅属性名 | `graph-builder.draft-history-keep`、`graph-builder.large-body-limit-bytes`、`graph-builder.default-body-limit-bytes` |

全量说明与默认值见 `config/config.yml.example`（14.5KB，逐条带注释）。

### 14.3 错误码索引

完整常量表在 `graph-builder-core/src/main/java/com/graphbuilder/core/error/ErrorCodes.java:7`；
按域分组的 HTTP 映射见 `docs/02-api-contract.md` §5 与本文 §5.5。
vector-qa 域另有自己的码表（`docs/02-api-contract.md` §7.3）。

### 14.4 关键文件索引

| 想看什么 | 去哪 |
| --- | --- |
| 数据目录布局的唯一定义 | `graph-builder-server/src/main/java/com/graphbuilder/server/store/DataPaths.java:26` |
| 响应壳 | `graph-builder-server/src/main/java/com/graphbuilder/server/web/Api.java:13` |
| 异常翻译 | `graph-builder-server/src/main/java/com/graphbuilder/server/web/GlobalExceptionHandler.java:37` |
| 端点声明（org-graph） | `graph-builder-server/src/main/java/com/graphbuilder/server/web/OrgGraphController.java:41` |
| 端点声明（vector-qa） | `graph-builder-server/src/main/java/com/graphbuilder/server/web/VectorQaRouter.java:82` |
| Bean 装配与覆盖点 | `graph-builder-server/src/main/java/com/graphbuilder/server/config/GraphBuilderServerConfiguration.java:94` |
| 配置项定义 | `graph-builder-server/src/main/java/com/graphbuilder/server/config/GraphBuilderProperties.java:49` |
| 存储层锁与原子写 | `graph-builder-server/src/main/java/com/graphbuilder/server/store/AssetStore.java:72` |
| 质量流水线入口 | `graph-builder-server/src/main/java/com/graphbuilder/server/service/QualityPipelineService.java:96` |
| 抽取三通道 | `graph-builder-server/src/main/java/com/graphbuilder/server/service/ExtractService.java:213` |
| 部署作业 | `graph-builder-server/src/main/java/com/graphbuilder/server/service/DeployService.java:616` |
| 部署步骤计划 | `graph-builder-server/src/main/java/com/graphbuilder/server/service/DeployStepPlan.java:76` |
| vector-qa 队列 | `graph-builder-server/src/main/java/com/graphbuilder/server/service/VectorQaJobRegistry.java:72` |
| 规则与维度定义 | `graph-builder-core/src/main/java/com/graphbuilder/core/quality/QualityRules.java:27` |
| 计分模型 | `graph-builder-core/src/main/java/com/graphbuilder/core/quality/QualityScore.java:36` |
| 内置模板 | `data/graph-builder-templates/template.intent.v4.json` |
| 默认配置 | `graph-builder-server/src/main/resources/application.yml` |
| 前端路由 | `web/src/main.tsx:93` |

### 14.5 参考文档

| 文档 | 用途 |
| --- | --- |
| `README.md` | 快速开始、验证状态、批次台账 |
| `docs/00-migration-plan.md` | 转换方案总纲、灰度分组、风险表 |
| `docs/01-module-mapping.md` | JS 源文件 → Java 类逐文件映射、已知语义差异 |
| `docs/02-api-contract.md` | 68 个端点的字段级契约、错误码、nginx 分流建议 |
| `docs/03-parity-testing.md` | 三层验证、对拍缺陷台账 #1–#297 |
| `docs/04-integration-guide.md` | 三种集成形态、Bean 覆盖点、配置对照表、冒烟清单 |
| `docs/05-vector-qa-migration-plan.md` | vector-qa 域移植方案与 20 条数值/字节级红线 |
| `V9-host-runbook.md` | 真机验收手册（需 socket 的环境） |
| `config/config.yml.example` | 全量配置项与默认值（逐条带注释） |

---

**文档维护约定**：本文与代码同源维护。改动落在下列任一处时，必须同步更新本文对应章节——
新增/删除端点（§5.2）、新增配置项（§9.1 + §14.2）、新增错误码（§5.5）、
新增模块或 SPI（§8 + §9.7）、改变数据目录布局（§7.2）、改变并发/副本约束（§9.4）、
改变部署阶段或闭合校验类别（§6.6）。

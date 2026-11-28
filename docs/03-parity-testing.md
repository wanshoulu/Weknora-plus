# 对拍验证：怎么证明 Java 版与 Node 版行为一致

> ## 🗑 本文件现在是**历史文档**
>
> 生成器目录 `parity/`（31 个脚本 / 23590 行：24 个 `dump-*.js`、`drive-endpoints.js`、
> `build-binary-fixtures.js`、`nums.js` / `tables.js` / `ssf.js`、3 个 `emit-*.py`、
> `verify-goldens.sh`、`node-repo.js`、`fixture-tree.js`）**已随 Node 版 `graph-builder`
> 仓废弃一并删除**。本文件里所有 `node parity/...` / `python3 parity/...` /
> `bash parity/verify-goldens.sh` 命令**都不可再执行**，只作为「这份 golden 是怎么来的、
> 当时踩了哪些坑」的记录保留。
>
> **仍然有效的部分**：
> - 31 份 golden 已提交在 `graph-builder-core/src/test/resources/parity/`（18 份）与
>   `graph-builder-server/src/test/resources/parity/`（13 份），`mvn -B test` 直接读，
>   **不需要 Node 环境**。删除 `parity/` 后实测 1469 用例全绿；内网信封那批删除之后是 1370 用例。
> - ⚠ **批次 3A 的离线语料已整体删除**（清单见 `01-module-mapping.md` 顶部那段）：`offlinemodel-golden.json`
>   十段 287 例与它的 10 个对拍类、`RoutedLlmClientGoldenTest`（I 段 30 例）都不在了；
>   `graphextractor-golden.json` 的 K 段 18 例 → **16 例**、总例数 381 → **379**（另十条 `result`
>   里的空 `"offline":[]` 记录面一并删除），`GraphExtractorGolden` 的 `CASE_COUNTS` / `CASE_TOTAL` 同步。
>   全文出现的 **287 例 / 381 例 / 段 H·I / §3.14 / §3.15** 都是删除前的历史口径，只作「这份 golden
>   当时怎么来的」的记录。与公网有关的那部分没有一起扔掉，改成三个不依赖语料的显式单测：
>   `core/llm/RoutedLlmClientTest`（10 例）、`core/llm/LlmRoutesTest`（9 例）、`core/http/JsUrlTest`（6 例）。
> - §7 的台账 **#26–#296** 是这次移植最有价值的产出：每条都是一个「Node 与 Java 行为分叉」
>   的实例与判定依据，改代码前仍应查阅。
> - `NodeParityTest`（L2，6 例）仍需 Node 版那份**真实 `data/`**：从 cwd 逐级向上找
>   `<ancestor>/graph-builder/data`，找不到就整组**跳过而非失败**。
>
> **冻结的代价**：Node 侧实现若再变更，无法重刷 golden 来发现漂移，`verify-goldens.sh`
> 那道门禁也没有了。⚠ 这个代价**已经付了四次**：上游同步轮（§7.25，Node 侧 4 个 commit，重刷 7 份）、
> 上游同步轮 2（§7.27，3 个 commit，重刷 3 份）、上游同步轮 3（§7.28，3 个 commit，重跑后 **0 diff**）
> 与上游同步轮 4（§7.29，3 个 commit，**重刷 5 份**）
> 都必须把生成器请回来——上游改了实现，冻结语料就成了**错的期望值**；而轮 3 更进一步证明
> 「**0 diff 也不是好消息**」：两处真改动都落在语料盲点，全量 1433 例照样全绿（见 #236）；
> 轮 4 则证明了**它的镜像**——「diff 非 0 也不等于 golden 错」，用真值重刷当场揪出 3 处主代码偏差（见 #292）。
> 四轮都从仓外副本取回生成器（`/lqh/code/java/graph-builder-java/parity/` 与它的工作拷贝
> `/tmp/gbpar/parity/`，**仓内一份都没有**，`/tmp` 还不持久）⇒ 本节开头那句「命令都不可再执行」
> 只对「没有那份副本的机器」成立，副本该放哪里见 §7.27 末尾。三个由脚本**整文件生成**的 Java 源（`NodeReviewText.java`、
> `GeneratePrompt.java`、`OrgDocumentGenerator.java`）从此只能手改——它们承载的是逐字文案契约，
> 改动前请对照 golden 里的原文。
>
> ⚠ **Phase 4（vector-qa）合入时追加的各段**（§3.30 起）沿用了迁移工作区的口径：里面提到的
> `parity/dump-vectorqa.js` / `verify-goldens.sh` / `mutv4.py` 等生成器与门禁脚本**不在本仓**
> （随 `parity/` 一起没有合入），只作**历史记录**读；本仓能直接跑的是 `mvn -B -o test`，
> 它读的 `src/test/resources/parity/vectorqa*-golden.json` 三份语料**已随仓提交**。
> 这次移植的风险不在「能不能跑」，而在「跑出来的东西和 Node 版是否**逐字节一致**」。
> 摘要（sha256）、finding 指纹（sha1 前 16 位）、写盘 JSON 的键序与缩进，都是跨版本比对的输入。
> 差一个空格、差一次排序，表现就是「明明没改内容，却判定为全量变更」——这类 bug 不会抛异常，
> 只会静默地把增量同步变成全量，或让质检缓存永久失效。
>
> 所以验收标准不是「测试通过」，而是「与 Node 版对拍通过」。

## 1. 三层验证

| 层 | 载体 | 期望值来源 | 什么时候跑 |
| --- | --- | --- | --- |
| L1 单元 | `graph-builder-core/src/test`（**124** 个文件 / **107** 个测试类）+ `graph-builder-server/src/test`（**60** 个文件 / **47** 个测试类；⚠ Phase 4 合入之后为 core **150** 个文件 / **131** 个测试类 + server **73** 个文件 / **57** 个测试类；⚠ 上游同步轮 4 之后为 core **151** 个文件 / **132** 个测试类 + server **73** 个文件 / **57** 个测试类） | 内联常量或 golden 资源文件，全部由 Node 实测产出（纯函数走 `dump-golden.js`，route 级走 `drive-endpoints.js` / `dump-review-state.js`，语义面走 `dump-semantic.js`，增强与审核面走 `dump-enhance.js`，源表↔图谱映射与审核应用走 `dump-apply.js`，文档解析与源表导出走 `dump-docparse.js`，**JS 数字口径与 SSF 渲染走 `nums.js` / `tables.js` / `ssf.js` 的 TSV 语料**（见 §3.9），**部署链路与目标解析走 `dump-deploy.js`**（见 §3.10），**向量库与语义向量化走 `dump-vectorstore.js`**（见 §3.11），**图后端客户端与 schema 走 `dump-graphbackend.js`**（见 §3.12），**SSH 隧道 / 部署编排 / 两个写端点走 `dump-deployer.js`**（见 §3.13），**缺口填充与确定性实体消解走 `dump-qualitytools.js`**（见 §3.16），**AI 质检（确定性规则 + 分治编排 + 路由面）走 `dump-graphaudit.js`**（见 §3.17），**自然语言生成走 `dump-generate.js`**（见 §3.19），**抽取地基（分块 / 摘要 / 断点缓存 / 进度表 / `/extract-progress`）走 `dump-extract.js`**（见 §3.20），**节点评审（字段行 / 模板字段定义 / prompt 组装 / item 归一 / 路由面）走 `dump-nodereview.js`**（见 §3.23），**SSE 流式审核（帧字节 / 事件键序 / 分支次序 / 分发正则）走 `dump-auditstream.js`**（见 §3.24）） | 每次 `mvn -B test` |
| L2 双跑对拍 | `parity/dump-golden.js` → `golden.json` → `NodeParityTest` | Node 版实现**现场算出**，作用于真实资产数据（⚠ 两组含时钟的期望值已停用，见 §7.24 / #221） | 移植期每轮、上线前 |
| L3 端到端 HTTP | 两个服务并行、同一 `data/`，逐端点比响应 | Node 版进程 | 灰度切换前 |

三层的分工：L1 保证「算法本身对」，L2 保证「在真实数据规模与真实字段组合下对」，
L3 保证「HTTP 契约（状态码、响应壳、键序、错误码）对」。L1/L2 便宜、可进 CI；L3 需要环境，人工执行。

**最近一次实跑结果（JDK 17.0.20.1 / Maven 3.8.7）**：

```bash
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64
cd graph-builder-java && mvn -B test          # BUILD SUCCESS
```

L1 共 **1435 个用例全绿**（**154 个测试类**：core **107** 类 / **1051** 用例 + server **47** 类 /
**384** 用例）。这是**上游同步轮 3**（Node 侧 3 个 commit `b840d5e` / `e8ff8d2` / `4c13a11`，见 §7.28：
无新测试类，+2 例——`HugeGraphClientTest.dropVerticesAdaptiveMaxRounds` 与
`HugeGraphBackendTest.cleaningBatchDefaultsTo100`，两条都是**非 golden** 的行为测试）之后的实测值；
上一轮（**上游同步轮 2** 3 个 commit `7b1d6c1` / `935125f` / `d4dfe35`，见 §7.27：
新增 `ContentCheckTest` 9 例 + `PropertyRegistryTest` 3 例 + `HugeGraphBackendTest` 的 `computeOrphans` 1 例）
是 1433 例 / 154 类（core 107 / 1049 + server 47 / 384）；再上一轮（**上游同步轮** 4 个 commit `1f32784` / `044e394` / `338b6c6` / `2762ce2`，见 §7.25，
加 **#229 落盘修复**，见 §7.26）是 1420 例 / 152 类（core 105 / 1036 + server 47 / 384），
再上一轮（内网 ccbNewClient 信封删除 + #221 摘掉两条含时钟断言）是 1370 例 / 146 类
（core 102 / 1006 + server 44 / 364）。⚠ **Phase 4（vector-qa）合入之后为 L1 共 2010 个用例全绿（188 个测试类：core 131 类 / 1353 + server 57 类 / 657）**；
⚠ **上游同步轮 4（`e6a6ce5` / `f07499e` / `e8b640e`，见 §7.29）之后为 L1 共 2031 个用例全绿（189 个测试类：core **132** 类 / **1374** + server **57** 类 / **657**，2026-11-16 实测 `mvn -B -o test -pl graph-builder-core,graph-builder-server`）**。
⚠ **台账 #297/#298 之后为 L1 共 1838 个用例（185 个测试类：core **129** 类 / **1358** + server **56** 类 / **480**，2026-11-16 实测）**——generate 对拍 4 类、`GenerateEndpointTest`、`generate-golden` / `generate-routes-golden` 均已删除；Windows 上另有 44 例路径分隔符失败。
⚠ **L2 的 `NodeParityTest` 在 Windows 实测是 6 例里 1 例失败**（`documentDigestsMatchNode`：找不到 Node 版真实文档时断言「对拍不能空转」），这 1 例**已计入**上面的 server 480。
（Node 仓挪到了 `/lqh/code/temp/graph-builder`，
`resolveDataDir()` 逐级向上找不到 `<ancestor>/graph-builder/data`），给 `-Dgraphbuilder.parity.dataDir=<path>` 后 6 例全绿；
详见 §7.25 末尾的环境记录。
批次 **3E-2**（SSE 流式审核）之后
server 多两个类（`AuditStreamEndpointTest` 19 例 + `AuditStreamControllerTest` 6 例），
core 多一例（`GraphAuditDeterministicTest.truthyNonArrayFieldsThrowOnlyInDeterministicAudit`，
钉本轮修掉的 #211）。批次 2C-2b-1（HugeGraph 客户端 + schema）、
2C-2b-2a（HugeGraph 后端主体 + Neo4j 常量层 + 后端注册表）与 **2C-2b-2b（Neo4j 写入主体 +
`Neo4jDriver` SPI + `Neo4jHttpDriver`）**
**仍零新增依赖**——HTTP 走 `core/http/HttpTransport` SPI，传输实现由测试夹具与宿主提供，
因此 HugeGraph REST 与 Gremlin 调用都不需要任何新构件（用户已定：不引 `hugegraph-client` /
`neo4j-driver`，避免与宿主平台依赖冲突）。批次 2C-2a 的向量库与 embedding 同理。
`core/text/UriEncoding` 本轮从 server 下移到 core（HugeGraph 的 REST 路径要 `encodeURIComponent`），
因此 server 的测试类数 22 → **21**、用例 223 → **220**（少的 3 条即 `UriEncodingTest`，现在算在 core 里）。
批次 2C-2c 起 core 49 类 / 568 用例（+`GraphDeployerTest`）、server 25 类 / 239 用例
（+`SshTunnelsTest`、`DeployProgressStateMachineTest`、`DeployRoutesEndpointTest`、
`ServerBaselineReaderTest`）。批次 2C-2b-2b 起 core **51** 类 / **611** 用例
（+`Neo4jBackendDeployTest` 23 个方法 / 42 例 golden、+`Neo4jHttpDriverTest` 21 例；
`Neo4jBackendTest` 少 1 例——「`deployDocument` 尚未移植」那条已随主体落地删除）、
server 25 类 / **241** 用例（`ServerBaselineReaderTest` +2 例：`remote` 通道的 opts 形状
与「两条通道还原结果逐字节相同」）。**批次 3A 起 core 61 类 / 727 用例**
（+10 个对拍类，见 §3.14），server 侧类数与用例数**均未变**——3A 只动装配，
`GraphBuilderServerConfiguration` 的三个 Bean 改法由既有的上下文加载测试兜住。
**批次 3A-2（3A 装配面与出口层收尾）起 server 28 类 / 259 用例**
（+`ClasspathOfflineConfigStoreTest` 10 例、+`HealthControllerTest` 5 例、
+`ServerConfigurationWiringTest` 3 例，见 §3.15），
core 侧 61 类 / 727 用例**未变**——3A-2 只补装配层、资源与 `/healthz` 的响应壳，
`core` 的 287 例 golden 与 `offlinemodel-golden.json` 的 md5 **一字未动**。
**批次 3B-1（缺口填充 + 确定性实体消解）起 core 66 类 / 795 用例、server 30 类 / 272 用例**
（core +5 个对拍类共 **68** 个方法 / 273 例 golden，server +`ResolveEntitiesEndpointTest` 4 例
与 `FillGapsEndpointTest` 9 例共 **33** 个路由场景，见 §3.16），
两份既有 golden（`offlinemodel-golden.json` / `graphbackend-golden.json`）的 md5 **一字未动**，
批次 3B-1 **同样零新增依赖**（七个纯函数只用 Jackson，路由面复用既有的 `LlmClient` SPI）。
**批次 3B-2（AI 质检 `/audit`）起 core 74 类 / 881 用例、server 31 类 / 278 用例**
（core +8 个对拍类共 **86** 个方法 / **247** 例 golden，server +`AuditEndpointTest` 6 方法 /
**24** 个路由场景，见 §3.17），两份既有 golden（`qualitytools-golden.json` /
`qualitytools-routes-golden.json`）的 md5 **一字未动**，批次 3B-2 **同样零新增依赖**
（五个新类只用 Jackson + JDK 并发原语，路由面复用既有的 `LlmClient` SPI）。
**批次 3C-1（图谱知识测试集 `/eval-dataset`）起 core 80 类 / 919 用例、server 32 类 / 284 用例**
（core +6 个对拍类共 **38** 个方法 / **170** 例 golden，server +`EvalDatasetEndpointTest` 6 方法 /
**27** 个路由场景，见 §3.18），两份既有 golden（`graphaudit-golden.json` /
`graphaudit-routes-golden.json`）的 md5 **一字未动**，批次 3C-1 **同样零新增依赖**
（`EvalDatasetTools` 只用 Jackson + JDK NIO，且**不需要 `LlmClient`**——评测集是确定性派生的，
整条链路零模型调用，因此也不需要「录制 LLM 响应 + fixture 回放」）。
> ⚠ **本轮下线 `/audit` 与 `/eval-dataset` 后**：上面两批的对拍类、路由测试与 3 份 golden
> 已删除，当前实测为 **177 类 / 1783 例**（core 123 类 / 1317 例 + server 54 类 / 466 例）；
> `graphaudit-golden.json` 仍保留（审核内核继续被 `/audit-stream` 使用）。

**批次 3C-2（自然语言生成 `/generate`）起 core 83 类 / 939 用例、server 33 类 / 294 用例**
（core +3 个对拍类共 **20** 个方法 / **113** 例 golden，server +`GenerateEndpointTest` 10 方法 /
**56** 个路由场景，见 §3.19），两份既有 golden（`evaldataset-golden.json` /
`evaldataset-routes-golden.json`）的 md5 **一字未动**，批次 3C-2 **同样零新增依赖**
（`GeneratePrompt` / `OrgDocumentGenerator` 只用 Jackson，路由面复用既有的 `LlmClient` SPI）。
这是 Phase 3 里**第一个走「录制 LLM 响应 + fixture 回放」验收口径**的批次——但要把这句话划清楚：
**只有模型的自由文本产物不可对拍**，回复整形、骨架补齐、四步校验顺序、响应外壳与键序
**照样逐字对拍**（113 + 56 = **169** 例）。
**批次 3D-1a（抽取地基 + `GET /extract-progress`）起 core 85 类 / 954 用例、server 36 类 / 306 用例**
（core +2 个对拍类共 **15** 个方法 / **81** 例 golden，server +3 个类共 **12** 个方法 / **66** 例 golden，
见 §3.20），两份既有 golden（`generate-golden.json` / `generate-routes-golden.json`）的 md5
**一字未动**，批次 3D-1a **同样零新增依赖**（分块与摘要只用 Jackson，缓存与进度表只用 JDK NIO）。
这一批是 3D 的**零模型地基**：`POST /extract` 本体归 3D-3，而它要的
「长文分块 + 摘要 + 断点缓存 + jobId 进度回写」四块**全都不需要模型**，
因此**照样走确定性 golden 对拍**（147 例），Phase 3 规划的「录制回放」口径只在 3D-2/3D-3 才用得上。
**批次 3D-1b（源模型构建 + 路径前缀建树）起 core 90 类 / 1009 用例、server 36 类 / 306 用例**
（core +4 个对拍类共 **48** 个方法 / **218** 例 golden，见 §3.21），
`extract-golden.json` / `extract-routes-golden.json` 两份既有 golden 的 md5 **一字未动**，
批次 3D-1b **同样零新增依赖**（`SourceModel` 与 `IdTreeMapper` 只用 Jackson，纯函数、零 I/O）。
这一批**不新增端点**：`fromRows` / `fromPathRows` / `validate` / `buildDocumentFromPathTree`
的唯一调用方是 `POST /extract`（归 3D-3），2D/3C 都没有端点能驱动它们。
但它顺手修掉了 **5 处移植期的潜在缺陷**（#177–#180、#184），其中 #179（`normalize` 的 pending 口径）
会让**草稿源模型的 `pendingDigest` 与 Node 分叉**、进而让 `review-apply` 误判 `sourceChanged`——
这是本轮最有价值的一条：它不在任何已交付端点的路径上，是被「给 `normalize` 本体补一段 golden」
这个动作照出来的。
**批次 3D-2a（`GraphExtractor` 确定性内核）起 core 100 类 / 1065 用例、server 36 类 / 306 用例**
（core +10 个对拍类共 **56** 个方法 / **254** 例 golden + 1 个共用夹具类，见 §3.22），
五份既有 golden 的 md5 **一字未动**，批次 3D-2a **同样零新增依赖**
（`GraphExtractor` 只用 Jackson；日志走可注入的 `GraphExtractor.LogSink`，默认 `System.Logger`）。
这一批把 `tools/graph-extractor.js`（1829 行 / **30 个方法**）里**不碰模型的 23 个**全部落地，
剩下 7 个出网方法（`_callLLM` / `_extractBatch` / `_runExtraction` / `extractFromContent` /
`extractFromDocsResumable` / `_repairOrphansAndGaps` / `_discoverCrossChunkRelations`）归 3D-2b。
**仍然不新增端点**：`GraphExtractor` 的唯一调用方是 `POST /extract`（归 3D-3）。
本轮最有价值的产出是反向验证照出的 **28 处「预期 RED 却 GREEN」**（v1 21 + v2 7）——其中
**20 处是 golden 空测**、2 处把 Node 的模糊匹配**方向写反**、4 处是变异自身的设计缺陷、
2 处经证明是**可证明等价**（§3.22 的四张表），这是**第五次**撞上「跑绿先怀疑夹具」。
**批次 3D-2b（`GraphExtractor` 的 7 个出网方法）起 core 108 类 / 1091 用例、server 36 类 / 306 用例**
（core +8 个对拍类共 **26** 个方法 / **127** 例新 golden，累计 18 类 / **82** 方法 / **381** 例，见 §3.22），
六份既有 golden 里只有 `graphextractor-golden.json` 的 md5 变了
（`673f87af…` → **`bf06ef1d5511716cb34147816c63584a`**），且 **A–J 十段里 251 例字节未动**
（只改了 3 个空测）；批次 3D-2b **同样零新增依赖**（出网走 3A 已收口的 `LlmClient` 抽象，
`sleep` / `Clock` / worker `Executor` 三个接缝都靠注入）。
至此 `tools/graph-extractor.js`（1829 行 / **30 个方法**）**全量落地**：`GraphExtractor.java`
2361 → **3715 行** + 新类 `RoutedExtractorLlm.java`（**237 行**）。**仍然不新增端点**
（唯一调用方 `POST /extract` 归 3D-3）。本轮最有价值的产出是照出**并发口径不可观测**这件事
⇒ R 段改成**机械抽取 Node 源码表达式**再 eval（与 `parity/tables.js` 抽 SheetJS SSF 内建表同法），
以及第六次「跑绿先怀疑夹具」的 **21 处「预期 RED 却 GREEN」**（14 处缺用例 + 3 处空测 +
2 处不可观测 + 1 处夹具记录面不全 + 3 处可证明等价，见 §3.22）。
**批次 3D-3（`POST /extract` 路由本体）起 core 108 类 / 1091 用例、server 37 类 / 307 用例**
（server +1 个对拍类 `ExtractEndpointTest`，**1** 个方法跑完 F 段 **96** 例、每例比 **11 个断言面**，
见 §3.20 段 F）。两份既有 golden 里**只有 `extract-routes-golden.json` 的 md5 变了**
（`33072f6e…` → **`dc6722ae7a2ebbc47082c626fd9a6cf0`**，68KB / 1214 行 / 66 例 →
**730KB / 3142 行 / 162 例**），而 **`extract-golden.json` 的 md5 一字未动**
（`bbce06ee…`，A/B 两段 81 例）——F 段跑在**独立沙箱** `<workDir>/f/` 里，与 A–E 段完全隔离。
批次 3D-3 **同样零新增依赖**（路由编排只用 Jackson + JDK NIO，出网走既有 `HttpTransport`，
抽取引擎收在新 SPI `ExtractEngineFactory` 后面）。**这是 Phase 3 的里程碑**：
`POST /extract` 落地后端点数 50 → **51**、`/api/org-graph/*` 的**无条件 501 归零**。
本轮最有价值的产出是第七次「跑绿先怀疑夹具」的 **7 处「预期 RED 却 GREEN」**
（4 处缺用例 + 2 处可证明等价 + 1 处不可观测，见 §3.20 与 §7.19 的 #202–#204）。
**批次 3E-1（`POST /api/graph-builder/tools/node-review`）起 core 109 类 / 1094 用例、
server 38 类 / 318 用例**（core +`NodeReviewFieldLinesTest` 3 方法 / **29** 例 golden + 2 条
golden 表达不出来的 JS 语义，server +`NodeReviewEndpointTest` 11 方法 / **102** 例 golden，
见 §3.23）。**两份 golden 都是本批新增**（`nodereview-golden.json` 29 例 /
`nodereview-routes-golden.json` 102 例），既有 golden 的 md5 **一字未动**。
批次 3E-1 **同样零新增依赖**（`NodeReview` 只用 Jackson；路由面复用既有的 `LlmClient` SPI，
文案常量由 `parity/emit-nodereview-text.py` 从 Node 源机械抽取）。
**新增端点 0 个**（`node-review` 不在 `/api/org-graph/*` 的 51 个里），但**清掉了全工程
最后一条无条件 501**——`NotPorted` 的 501 出口只剩 `DocumentParseService.java:102`
那一处**条件性**用法（**台账 #298** 起 `raise` 已删除，只剩 `NotPorted.capability`）。本轮最有价值的产出是第八次「跑绿先怀疑夹具」的
**3 处「预期 RED 却 GREEN」**（1 处不可观测 + 2 处可证明等价，见 §3.23 与 §7.20 的 #208–#210），
以及 **3 条刻意登记的偏离**（#205–#207）。
批次 3A **同样零新增依赖**：离线适配层的出站仍走 `HttpTransport` SPI，
日志用 JDK 自带的 `System.Logger`（与 `HugeGraphBackend` 同口径，保住 `core` 的零依赖约束）。Spring Boot、`junit-platform-launcher`、
**Apache POI 5.3.0 与 PDFBox 3.0.3**（含全部传递依赖）均已在本地仓库，`graph-builder-server`
走的是真实编译与真实 Spring 依赖，不再需要早期那套 `org.springframework.*` stub 脚手架。
**Apache MINA SSHD 2.13.2** 也已进本地仓库，并已在 `graph-builder-server/pom.xml` 以
`<optional>true</optional>` 声明（批次 2C-2c，Phase 2 唯一新增的依赖）。
L3 未执行（需要 Node 版与 Java 版并行起服务）。

## 2. L1：单元测试与 Node 测试的映射

Node 侧共 49 个 `tests/*.test.js`（13208 行）。按移植范围归类：

| 归属 | 数量 | 说明 |
| --- | --- | --- |
| ✅ 已有 Java 对应用例 | **32** | 见下表（批次 3A 起含离线模型 6 件套） |
| ⬜ Phase 3 | **7** | 图库 / 向量库那 7 个文件（`hugegraph-client` / `hugegraph-schema` / `hugegraph-backend` / `milvus-client` / `milvus-store` / `vector-store-contract` / `graph-backend-contract`）——这 7 个 Node 侧断言的是**传输层与 SDK 形状**，Java 按 §2.2 换了传输实现，改由 golden 对拍承接（§3.11 / §3.12），不逐文件映射 |
| ⬜ Phase 3 | 2 | `org-graph-chunk` / `org-graph-extract-resume` |
| ➖ 不移植 | 8 | `vector-qa-*`、`embedding-*`、`db-direct-url`、`graph-scripts` |

已覆盖的对应关系：

| Node 测试 | Java 测试 | 钉死的东西 |
| --- | --- | --- |
| `x6-graph-template-validator.test.js` (386) | `core/template/X6GraphTemplateValidatorTest` | 40+ 个错误码、path 表达式、报告键序 |
| `intent-graph-v4-template.test.js` | 同上 `productionTemplateValidatesClean` | 真实生产模板（35KB fixture）零错误零警告 |
| `quality-scan.test.js` (815) | `core/quality/QualityScanTest` | 6 条规则、finding 指纹、`filterReport`、排序 |
| `quality-score.test.js` (158) | `core/quality/QualityScoreTest` | 五维权重、等级、blocking 封顶 D |
| `quality-ignores.test.js` (187) | `core/quality/QualityIgnoresTest` | 规则级/finding 级豁免、过期、审计流水键序 |
| `source-model.test.js` (263) | `core/source/SourceModelTest` | 18 列顺序、`normalizeRow` 缺省值、digest |
| `graph-deploy-diff.test.js` (293) | `core/deploy/GraphDeployDiffTest` | 业务键口径、噪声字段、pk+text 双重比对、id 漂移、`keyByCypher`。上游 `1f32784` 给 Node 那份补了 61 行（目标素材与服务器基线参数、`removed` 边按基线 id 映射翻译），Java 侧同步补断言 |
| `graph-deploy-incremental.test.js`（上游 `1f32784` 新增 187 行，`044e394` 改 10 行） | `core/backend/Neo4jBackendIncrementalTest`（5）<br>+ `core/deploy/GraphDeployerIncrementalTest`（2） | 增量同步的**数据一致性**回归。线上故障复盘：① diff 拿不到 `targetMaterials` ⇒ `vectors.added/changed` 恒空 ⇒ SceneText 一条都写不进去（闭合校验报 `SceneText=1665/24492`、`空场景=1925`）；② 只按 diff 过滤写入行 ⇒ 顶点 id 漂移 / 跨层级移动之后旧边删不掉、孤儿 Scene / SceneText 残留、未重写的 SceneText 还指向已删除的锚点。修复口径是「**小表全量重写 + 差分清理**」：前者由 `GraphDeployerIncrementalTest` 钉编排顺序（目标素材在 diff **之前**收集一次、diff 与向量化共用），后者由 `Neo4jBackendIncrementalTest` 钉清理与校准语句本身（`pruneStaleNodes` / 陈旧边删除 / SceneText 引用轻量校准）；写入序列的 golden 仍见 `Neo4jBackendDeployTest` |
| `org-graph-deploy-progress.test.js`（上游 `1f32784` 新增 88 行） | `server/service/DeployStepPlanTest`（**5**，新类）<br>+ `server/service/DeployProgressStateMachineTest`（既有 3） | 部署进度的三处修正：① `initDeploySteps` 的**步骤顺序**必须与后端真实执行顺序一致，且 `diff` 恒在**首位**（`applyTargetStep` 不能把它追加到末尾）；② 增量 / 树 / 场景元数据的**汇总事件不参与进度累加**、不产生额外子项（此前汇总被重复计数）；③ 无进度的阶段（连接 / 建索引 / 闭合）保持 `total=0`，供前端渲染**不确定态**进度条（长耗时阶段此前显示成「0/0 已完成」）。事件流的 golden 仍由 `DeployProgressStateMachineTest` 承接，`DeployStepPlanTest` 是**非 golden** 的行为测试 |
| —（Node 侧**零覆盖**：`tests/` 下没有 `logger.test.js`） | `core/logging/AppLogTest`（**20**） | 上游 `338b6c6` 的统一日志口径。行格式即契约（`parity/dump-*.js` 捕获的就是这一整行、golden 逐字比对），但 Node 侧一个用例都没有 ⇒ Java 侧自己钉：级别左对齐宽度、模块前缀、meta 键序、四类折叠/脱敏规则、`putIfPresent` 的丢键语义、`timer` 的 `durationMs` 位次。两条时钟注入坑见 §7.25 #228 |
| —（Node 侧**零覆盖**：`tests/` 下没有一个用例碰 `server.js` 的 http 回调） | `server/web/RequestLogFilterTest`（**9**） | 上游 `338b6c6` 的 HTTP 请求日志。`RequestLogFilter` 是「前后端凭 `X-Request-Id` 串成一条链」的**唯一生产者**，而它的四条出口（500 / 4xx / 慢请求 / 正常）是**短路且判序敏感**的：判序一改，500 就退化成「慢请求」、4xx 就退化成「请求完成」，**级别错了而日志行还是那一行**，肉眼几乎看不出来 ⇒ Java 侧自己钉：`X-Request-Id` 的复用 / 生成 / 回显、四条出口的级别与消息、`slow-request-ms` 可配、meta 键序 `requestId,method,path,status,durationMs,completed`、`initFilterBean` 的启动自检行、同步异常兜底 500 与 `RequestContexts` 暴露的 `requestId` / `elapsedMs`。时钟与随机数都从构造器注入 ⇒ `requestId` 与 `durationMs` 可复算。⚠ 信封时间戳取的是**记日志那一刻**的时钟，不是请求起点：链路里推进过 N 毫秒，整行前缀就是 `STARTED_AT + N`（与 `durationMs` 同源），别按起点断言 |
| —（Node 侧**零覆盖**：`tests/` 下没有一个用例碰 org-graph 的 catch；golden 的 `logs` 段只有 error 分支） | `server/web/OrgGraphRequestLogsTest`（**10**） | 上游 `338b6c6` 的「一发请求一行」失败日志。`extract-routes-golden.json` 只覆盖 **error 分支、且行里没有 `requestId` 键**（见 #227）⇒ warn 分支、带 `requestId` 的路径、`code` 回落、`asset` 兜底这四条 golden 里**一条都看不见**，而它们正是「4xx 不刷屏、5xx 必带 stack」这条纪律的全部实现。这里钉：`covers()` 的前缀门禁（含 `null` 与 `/api/org-graphX`）、分级门禁是 `status >= 500`（499 warn / 500 error）、无异常对象的 5xx 仍写 `stack` 键（值为空串，不因缺 stack 而换分支）、4xx 整行逐字（含 `WARN` 左对齐补出来的**两个空格**）、`requestId` 的 null 与空串都**丢键**、`message` 为 null 写成 JSON null、两个 `failure` 重载共用同一段渲染代码、`LOG_LEVEL=error` 时 warn 行整条被丢。⚠ stack 进 meta 后还要过 sanitize 的 300 字截断（尾巴是 `…(+N字)`），别按 `AppLog.stackTrace()` 的原长断言 |
| `graph-projector.test.js`（语义部分） | `core/projection/GraphProjectorTest` | `semanticDigest` golden、`localeCompare` 排序口径 |
| `org-graph-draft-history.test.js` | `server/store/AssetStoreDraftTest` | 归档命名与保留份数、历史条目键序、源表随草稿归档、覆盖防线「先归档再报错」 |
| `org-graph-asset.test.js` | `server/service/OrgGraphServiceAssetTest` | `listAssets` 五行 golden、坏模板/缺模板跳过而非 500、`name` 回落链、发布申请入口 |
| `release-gate-quality.test.js` | `server/service/QualityPipelineServiceTest` | 门禁三类 blocker 的键序与计数、`topRules` 标签口径、逐条豁免后 overall 63→67、空文档放行 |
| `quality-semantic.test.js` (257) | `core/quality/QualitySemanticTest` | Node 那 9 条用例全覆盖，另加 10 条：四条 digest 逐字节、prompt 全文、`index` 强制转换的 6 种畸形回包、缓存文件名与文件形状、`garbage` / `skipped` 降级、`parseJsonLoose` 8 例、`clip` 160 与 `rowStatus` 可渲染性 |
| `enhance-proposals.test.js` (715) | `core/quality/EnhanceProposalsTest`<br>+ `core/review/ReviewStoreTest` | 七类任务（E01–E07）的注册表与双向校验、按 `code` + `values.mode` 的分派、`pp-` 指纹稳定性、E01/E06 的批次生成与失败降级、`summary` 的 `byTask`/`byAction`/`deferred`/`skipped`；golden 由 `parity/dump-enhance.js` 的 B/C/D 三段产出（见 §3.6） |
| `review-apply.test.js` (502) | `core/review/ReviewApplyTest`（19）<br>+ `core/source/SourceModelRowsTest`（10） | 源表补丁四种动作与 15 种 `reason`、E03/E04 语义边（有模型写回 `sameIds`/`confusedIds` 再重投影、无模型直接追加文档边并按 sha1 兜底生成边 id）、`STALE_TARGET` 前置值校验与 `touched` 链、复检归因（`verified` / `remaining` ≤ 5 条）、`metadata.review_log` 的 200 条上限；golden 由 `parity/dump-apply.js` 的 A/D 两段产出（见 §3.7） |
| `id-tree-mapper.test.js` (753) | `core/projection/IdTreeMapperTest`（13）<br>+ `core/projection/GraphProjectorProjectTest`（13） | `buildDocumentFromIdTree` 的 ROOT/DOMAIN/LEAF 类型判定与 `has_child` 边、19 张表头别名表的 `detectIdTreeColumns` / `detectPathTreeColumns`、`inferSceneType`、场景与能力注册表；投影侧的 derived 三件套、布局与 `review_status` 继承、`semanticDigest` / `stableStringify`；golden 由 `parity/dump-apply.js` 的 B/C 两段产出（**只覆盖已移植的那半**：`parseTabularSections` 与 `buildDocumentFromPathTree` 属批次 2D） |
| `quality-pipeline-routes.test.js` | `server/service/QualityScanEndpointTest`<br>+ `EnhanceProposalsEndpointTest` / `ReviewSessionEndpointTest`<br>+ `OrgGraphServiceMaintenanceTest`（回滚为草稿部分） | 响应 30 键键序、5 条 finding 指纹、分页/筛选、规则清单、豁免存储读写、404·400；同一文件里的 `rollbackVersionToDraft` 用例（覆盖草稿 / 旧稿归档 / 三类质量产物清空 / 审计留痕） |
| `source-excel.test.js` (105) | `core/source/SourceExcelTest`（12） | 批次 2D-1：`exportColumns` 的「模板清单即唯一事实源，默认零扩展列」、`exportAnchor` 返回 `备注`、未知列原样回写、`易混淆功能说明` 按源模型原位写值（不是扩展列）、路径合成节点不写回主表。Node 侧读回 AOA 用 `XLSX.read`，Java 侧用测试专用的 `XlsxProbe`（纯 JDK），比的是同一份 AOA |
| `org-graph-document-triage.test.js` (118) | `core/triage/DocumentTriageTest`（17）<br>+ `server/service/DocumentTriageEndpointTest`（6） | 批次 2D-1：画像四指标（乱码率阈值、表格行判定、单行长文本）、表头匹配的三种命中方式与空表头 → `null`、裁决矩阵七条出口（过短 / 乱码 / 高置信无关 / 低相关 / 表格 / 正常放行 / `relevant:null` 不阻塞）。表头匹配比的是**模板自己声明的字段**（`label`/`key` 全等 + 双向部分匹配），与 `IdTreeMapper` 的 19 张别名表是两套东西。Node 侧刻意**不测** `assessCorpusRelevance`（走真实 LLM），Java 侧靠 golden 的 E 段（13 段）把它变成确定性的 |
| `graph-backend-rows.test.js`<br>`graph-backend-closure.test.js` | `core/backend/TreeRowsTest`（20）<br>+ `core/backend/DeployClosureTest`（8） | 批次 2C-1：树行 / 场景行 / 向量行的构建与闭合校验的期望推导 + 判定矩阵。对齐 golden 的 A（14 段）/ B（19 段）/ C（10 段）/ E（45 段），断言口径是**整段逐字节**（`Json.write(actual)` vs `DeployGolden.segment(段, 名)`） |
| `graph-server-baseline.test.js` | `core/backend/GraphServerBaselineTest`（7） | 批次 2C-1：图库读回行 → 「文档 + 素材」的还原。对齐 golden 的 F 段（9 段），含顶点/边/场景/场景文本四类行、空映射、无参调用、`leafKey` 的两条回落链 |
| `scene-text-exporter.test.js` | `core/source/SceneMaterialsTest`（9） | 批次 2C-1：两类素材（`title_description` 合并与单侧降级 / `alias`）与 `stats` 三计数（`recall_term_set` 已随上游 commit `044e394` 移除，召回词组不再向量化）。对齐 golden 的 D 段（11 段） |
| `org-graph-deploy-targets.test.js`<br>+ `routes/org-graph.js` 两个路由分支（Node 侧零覆盖） | `server/service/DeployTargetsEndpointTest`（17）<br>+ `server/service/DeployProgressEndpointTest`（11） | 批次 2C-1：目标解析的 17 组环境变量组合（**整段七键对象逐字节**，含 `env` 的键序）+ `GET /deploy-targets` 7 个路由场景 + `GET /deploy-progress` 7 个路由场景。进度表另有一组**非 golden** 的行为测试，见 §3.10 |
| `neo4j-backend-deploy.test.js` (350) | `core/backend/Neo4jBackendDeployTest`（23 个方法 / 42 例 golden）<br>+ `core/backend/Neo4jHttpDriverTest`（21） | 批次 2C-2b-2b：Neo4j 写入主体的**有序 `(cypher, params)` 序列**、`progress` 事件流、`summary` 键序、session / tx 生命周期计数、`sleeps` 退避曲线。Node 侧那份测试断言的是 Bolt driver 的调用形状，Java 换了传输实现，因此**不逐条映射**——同一批行为改由 I-2 段 golden 承接（§3.12），HTTP tx 通道另有 21 例非 golden 自检 |
| `graph-deployer-compat.test.js` (207) | `core/deploy/GraphDeployerTest`（10 个方法 / 59 例 golden）<br>+ `server/service/DeployRoutesEndpointTest`（43 例） | 批次 2C-2c：Node 那 7 条用例里 `targetFromEnv` 的三条已由 `DeployTargetsEndpointTest` 承接（批次 2C-1），本轮补上剩下的编排面——`resolveDeployDocument` 的五种文档来源（B 段 15 例）、`deployGraph` 的事件序列与结果聚合（C 段 44 例：按 `backend` 分发、vectorStore 注入、非 `uri` 目标不被过滤、`buildPrebuiltVectorRows` 的锚点对齐与 `leafKey` 回落、闭合失败汇总），以及两个写端点的 43 个路由场景。golden 由 `parity/dump-deployer.js` 产出（见 §3.13） |
| —（Node 侧零覆盖） | `server/service/SshTunnelsTest`（7）、`server/service/DeployProgressStateMachineTest`（3）、`server/service/ServerBaselineReaderTest`（6） | 批次 2C-2c：三份 `*-ssh-tunnel.js`（132/133/133 行）在 Node 的 49 个测试文件里**一个用例都没有**，`runDeployJob` 的进度状态机与 `readServerBaseline` 同样零覆盖。golden 全靠 `parity/dump-deployer.js` 的 A / D / F 三段把真实模块跑出来：隧道三通道（`directUrl` 8 组 + `ensure` 35 组 + 单例复用）、进度状态机 8 段脚本化事件流、基线回读 4 种服务器状态。另有一组**非 golden** 的行为断言钉住 golden 照不到的地方（`NEO4J_SSH_DEBUG` 的严格相等、transport 缺失时的 `IllegalStateException`、`readConfig` 在单例检查之前、未知 targetId 不建客户端、`ctx.hugegraphUrl` 优先于直连配置） |
| —（Node 无对应测试） | `core/json/JsonTest`、`core/json/TimestampsTest`、`core/text/JsCollationsTest`、`core/backend/GraphIdsTest`、`core/template/TemplateDrivenGraphValidatorTest`、`server/store/AssetRegistryStoreTest` | JS↔Java 语义差异的看门狗用例 |
| —（Node 侧零覆盖） | `core/query/ContentQueryTest`、`core/query/VersionDiffTest`、`core/json/JsonValuesTest`、`server/service/AssetContentServiceTest`、`server/service/OrgGraphServiceMaintenanceTest`（Phase 1.5 那部分） | 八个端点的响应体、写盘副作用与错误分支；golden 由 `parity/drive-endpoints.js` 驱动 Node 真实路由产出（64 个场景，见 §3.4） |
| —（Node 侧零覆盖） | `core/quality/QualityScanCacheTest`、`server/service/OrgGraphServiceReviewStateTest` | 扫描缓存的 LRU/TTL/计数语义；`POST /review-state` 的 10 组断言（scope 判定、版本回落链、模板不可用降级、`documentMeta` 真值口径、两关校验的问题形状）。golden 由 `parity/dump-review-state.js` 驱动 Node 真实路由产出（31 个场景，见 §3.5） |
| —（Node 侧零覆盖，语料由 `parity/nums.js` / `ssf.js` / `tables.js` 实跑产出） | `core/text/JsNumbersTest`（16）、`core/text/SheetJsFormatTest`（11）、`server/config/DocumentExtractorConfigurationTest`（5） | 批次 2D-2：**语言运行时差异**的另一半——JS 的数字口径与 SheetJS 的 SSF 渲染（12641 行 TSV 语料，§3.9）；以及两个 `@ConditionalOnClass` 配置的装配面（Bean 名、同名覆盖、依赖缺席时整体退避），用 `FilteredClassLoader` 真模拟「类不存在」 |
| `offline-model-config.test.js` (199 / 13 用例)<br>`offline-model-envelope.test.js` (185 / 12)<br>`offline-model-hooks.test.js` (230 / 7)<br>`offline-model-parse.test.js` (273 / 15)<br>`offline-model-routes.test.js` (85 / 4)<br>`offline-model-transport.test.js` (205 / 9) | 批次 3A 的**十个对拍类**：`OfflinePathsGoldenTest` / `OfflineModelErrorGoldenTest` / `OfflineModelConfigGoldenTest` / `OfflineEnvelopeGoldenTest` / `OfflineChatGoldenTest` / `OfflineEmbeddingGoldenTest` / `OfflineTransportGoldenTest` / `LlmRoutesGoldenTest` / `RoutedLlmClientGoldenTest` / `OfflineModelSurfaceGoldenTest` | Node 那 6 个文件共 **60 条**用例，是「一个模块一个测试文件」的写法；Java 侧改由 `parity/dump-offlinemodel.js` 的 **287 例 golden** 统一承接（§3.14），覆盖面是 Node 那 60 条的**超集**——多出来的部分主要是 Node 侧没测的 `chat.js` / `embedding.js` 主体、`config/api-keys.js` 的路由表键序、`tools/llm-client.js` 的请求体逐字节与六个错误出口。六个 Node 文件的对应关系：`config` → C 段、`envelope` → D 段、`parse` → A+E+F 段（路径解析与两个通道的 `parse.*` 配置）、`transport` → G 段、`routes` → H 段、`hooks` → E+I 段（`isOfflineChat()` 的调用点分流） |
| —（Node 侧零覆盖） | `core/template/EdgePropertiesTest`、`core/review/ReviewStoreTest`、`server/service/EnhanceTaskRegistryTest` | 边属性白名单与 `sanitizeEdgeProperties`；审核会话存储的 22 段 golden（条目形状、`computeStats` 键序、四类 `ignored` 原因与判定顺序、`list/latest/prune`）；N07 异步任务表用假时钟钉死 30 分钟 TTL 边界 |
| —（Node 侧零覆盖：`tools/graph-quality-tools.js` 在 49 个 `tests/*.test.js` 里**一个用例都没有**） | 批次 3B-1 的**七个对拍类**：`core/quality/GraphQualityToolsPlaceholderTest`（6 方法 / A 段 35 例）+ `GraphQualityToolsNormalizeTest`（8 / B 段 60 例）+ `GraphQualityToolsGapsTest`（18 / C+D+promptLineCounts 共 64 例）+ `GraphQualityToolsFillTest`（20 / E+F 共 80 例）+ `GraphQualityToolsResolveTest`（16 / G 段 34 例）<br>+ `server/service/ResolveEntitiesEndpointTest`（4）与 `FillGapsEndpointTest`（9）共 **H 段 33 场景** | `tools/graph-quality-tools.js`（290 行）的七个纯函数与 `routes/org-graph.js:3079` / `:3156` 两个路由：占位符真值表（`isPlaceholderValue`）、名称归一（`normalizeNodeName` 的全角折半 / U+3000 / 尾标点剥离 / 空白折叠 / 小写化）、缺口采集（`collectFillGaps` 的 `cap\|\|40` 回落与**节点中途截断**）、**整段 prompt 逐字**（`buildFillPrompt`，含 30000 字截断与 `JSON.stringify` 的当前值）、回包解析（`parseFillResponse` 的围栏 / 顶层数组 / `fills` 键 / 大括号切片兜底）、白名单套用（`applyFills` 的五种拒绝理由逐字、`multi_enum`/`tags` 切分、evidence 200 截断、**副作用累积**）、重复合并（`resolveDuplicateNodes` 的信息量排序、边重定向与三类计数、**`keptName` 在合并之后才算**）；路由面钉住两个端点的**校验顺序**（document → asset → template → LLM）、「模板缺失在 `/resolve-entities` 被吞掉、在 `/fill-gaps` 是 500」这处不对称、以及「无缺口时不调模型但仍先 503」。golden 由 `parity/dump-qualitytools.js` 的 A–H 八段产出（**306 例**，见 §3.16） |
| `graph-audit.test.js` (310 行 / 22 例) | 批次 3B-2 的**八个对拍类**：`core/quality/GraphAuditLimitsTest`（5 方法 / A+B 段 16 例）+ `GraphAuditContentIndexTest`（7 / C 段 13 例）+ `GraphAuditDeterministicTest`（19 / D 段 41 例）+ `AuditPromptTest`（14 / E+F+G 段 46 例）+ `AuditPartitionTest`（12 / H 段 32 例）+ `AuditPromptPartitionTest`（7 / I 段 16 例）+ `GraphAuditMergeParseTest`（12 / J+K 段 60 例）+ `PartitionedAuditTest`（10 / L 段 23 例）<br>+ `server/service/AuditEndpointTest`（6 方法 / **M 段 24 路由场景**） | `tools/graph-audit.js`（1220 行）与 `routes/org-graph.js:3113` 的 `/audit`。Node 那 22 例被 **247 例 golden 覆盖为超集**（同一批夹具另加边界）：钉住 `AUDIT_LIMITS` 13 个常量的**值与键序**、模板派生的资产规则（`desc` / `examples` / `fields` / `source_types` / `target_types`，含 `setUnlessAbsent` 的「已声明就不覆盖」）、`buildContentIndex` 的 `modelSource` 三态与 `funcIdOf` 键序、**18 类确定性 finding 的 `category` / `issue` / `suggestion` 逐字**（`unused_type`、`orphan_node`、`duplicate_nodes`、`same_name_cross_branch`、`near_duplicate_description` 的 0.75 阈值、`placeholder_name`、`hub_node`、`insufficient_utterances`、`utterance_dimension_gap`、`utterance_pattern_monotone` 的 70% 首词占比、`alias_length` / `alias_digits`、`invalid_edge_endpoint` / `undeclared_edge_type`、`duplicate_description` / `description_utterance_mismatch` / `cross_intent_utterance` / `orphan_parent`）、prompt 的三段拼装（preamble / nodeLines+边分布 / focus）、分治切片的**分批前沿延续**（`splitComponent` 的种子选择用严格 `>`、`partitionNodeCap 300` / `partitionEdgeCap 400` / `externalEdgeCap 80` / `smallComponentMax 8`）、`mergeAuditFindings` 的 `SEV_RANK` 排序与 `overlapRatio ≥ 0.5` 去重、`parseAuditResponse` 的围栏 / 顶层数组 / 大括号切片兜底、`runPartitionedAudit` 的**进度字符串序列与退避 `sleeps`**；路由面钉住 `/audit` 的**校验顺序**（asset → template → document，与 `/fill-gaps` 的 document 优先相反）、`llm` 的三态（`ok` / `parse_error` / 错误文案）与 **fail-open**（模型不可用仍 200，与 `/fill-gaps` 的 503 刻意相反）、分治时 `stats` 多出的 4 个键。golden 由 `parity/dump-graphaudit.js` 的 A–M 十三段产出（**271 例**，见 §3.17） |
| —（Node 侧零覆盖：`routes/org-graph.js` 的 `buildGeneratePrompt` / `generateOrgDocument` 在 49 个 `tests/*.test.js` 里**一个用例都没有**） | 批次 3C-2 的**三个 core 对拍类**：`core/generate/GeneratePromptTest`（8 方法 / A 段 46 例）+ `GenerateSystemPromptTest`（3 / B 段 11 例）+ `GenerateParseTest`（9 / C 段 56 例）<br>+ `server/service/GenerateEndpointTest`（10 / D 段 56 场景） | 批次 3C-2：**169 例 golden**（113 core + 56 路由）。prompt 五条分支**全文逐字**比对（不折叠成头尾）、四句 system prompt 逐字、回复整形的四层容错、七键骨架补齐的 JS 真值与键序、`/generate` 的四步校验顺序与**专有响应外壳**。模型自由文本走**录制回放**：golden 的每条 `llmCalls[]` 记 `{prompt, system, opts, reply, throws}`，Java 侧按次序回放并把实际发出的 `(prompt, system, opts)` 逐字回比（见 §3.19） |
| —（Node 侧零覆盖：`routes/org-graph.js` 的 `chunkContent` / `buildExtractDigest` / `readExtractCheckpoint` / `upsertExtractCheckpoint` / `pruneExtractCache` / `setExtractProgress` / `getExtractProgress` 在 49 个 `tests/*.test.js` 里**一个用例都没有**） | 批次 3D-1a 的**两个 core 对拍类**：`core/extract/ExtractChunkerTest`（9 方法 / A 段 57 例）+ `ExtractDigestTest`（6 / B 段 24 例）<br>+ **三个 server 类**：`service/ExtractCacheStoreTest`（4 / C 段 36 步）+ `ExtractProgressRegistryTest`（4 / D 段 18 步）+ `ExtractProgressEndpointTest`（4 / E 段 12 场景） | 批次 3D-1a：**147 例 golden**（81 core + 66 server）。长文分块的 JS 真值判定与规范数组下标、`slice` 的 `ToIntegerOrInfinity`、`bestCut = j + 1` 的**字符串拼接**、列表正则**第二个分支没有 `^` 锚**、宽空白集 `trim`；摘要的分隔符与四项入参；断点缓存的三重守卫 / `docs`·`gleaned` 两桶 / 骨架键序 / 7 天 TTL 两侧 / `\.json\z`；进度表的整对象覆盖 / 30 分钟 TTL / Map 键原值；`/extract-progress` 的 `jobId` 折空串后 **404**（不是 400）与 `data` 键序。C/D/E 三段是**有序脚本**，golden 连**入参**一起记（`prepare` + `script` / 全实参 / `setup`），Java 侧写成解释器 ⇒ 夹具不可能退化（见 §3.20） |
| —（Node 侧零覆盖：`tools/eval-dataset-tools.js` 在 49 个 `tests/*.test.js` 里**一个用例都没有**） | 批次 3C-1 的**六个对拍类**：`core/eval/EvalCanonicalTest`（5 方法 / A+B 段 41 例）+ `EvalLoadGraphTest`（5 / C+D 段 34 例）+ `EvalCasesTest`（7 / E 段 15 例）+ `EvalDeriveValidateTest`（10 / F+G 段 34 例）+ `EvalSaveLoadTest`（7 / H 段 20 例）+ `EvalActionSummarizeTest`（4 / I 段 26 例）<br>+ `server/service/EvalDatasetEndpointTest`（6 方法 / **J 段 27 路由场景**） | `tools/eval-dataset-tools.js`（654 行）与 `routes/org-graph.js:3186` 的 `/eval-dataset`：**170 例 golden** 钉住 `canonicalJson` 的完整真值表（键排序是 UTF-16 码元序、`-0`/`NaN`/`±Infinity`、`undefined` 三态）、`DATASET_ID` 与 `DEFAULT_LIMITS` 十个上限的**值与键序**、**导出面恰好 12 项**（反射）、资产解析的全部分支（直配 / 目录名≠asset_id / `custom/` / 同 id 取排序首个 / 五类错误出口含 **409** 版本文件缺失）、`buildEvalScaffold` 六键与四个 `signals` 计数、五类 case 的派生规则与**四种排序口径**、dataset 的 12 个键与 **digest 自签口径**、`validateEvalDataset` 的六类错误码与 `details` 截断到 10 条、文件名净化（**同一正则、两个不同替换串**）与 `mtime` 倒序、`runEvalDatasetAction` 五个动作的返回形状、`summarize` 的 `Math.max(1, Number(x \|\| 2))` 三个怪癖；路由面钉住**不读 `?asset=`**（`/api/org-graph/*` 里唯一一个）、`details` 在**顶层**、以及**照抄的 Node 真实缺陷**（空图 / 无可执行叶子 ⇒ `derive`·`save` 一律 500，台账 #162）。golden 由 `parity/dump-evaldataset.js` 的 A–J 十段产出（**197 例**，见 §3.18） |

> `quality-pipeline-routes.test.js` 在 Node 侧还覆盖了 `/quality/enhance/*` 与 `/reviews/*`
> 的 HTTP 行为。批次 2B 已把其中 6 个端点全部移植过来（`/enhance/proposals`、
> `/enhance/proposals/task`、`/reviews`、`/review-session`、`/reviews/decide`、`/reviews/apply`），
> 对拍方式与 `/quality/scan` 一致：路由的 `supertest` 外壳被替换成直接调服务方法，少一层 HTTP
> 但比对的是同一个响应体。`/reviews/apply` 的错误场景另外把异常交给真实的
> `GlobalExceptionHandler` 渲染后再比状态码与响应壳（`ReviewApplyEndpointTest`），
> 因为它的 500 出口靠的是「异常类型」而不是「异常码」（§7 #60）。
>
> ⚠ 这个文件还有一条 `rollbackVersionToDraft` 用例（Phase 1 端点，见上表）。第一轮移植只搬了
> 质量流水线部分、把它漏了，于是 Java 侧那套响应形状一直是自造的——直到本轮把对拍驱动扩到
> `to-draft` 才发现（§7 #42）。教训：**按文件整体清点 Node 用例**，别只挑与模块同名的那几条。

> `JsonTest` / `TimestampsTest` / `JsCollationsTest` / `JsonValuesTest` 在 Node 侧没有对应测试文件——
> 它们测的不是业务逻辑，而是**语言运行时差异**。Node 侧不需要，因为 JS 只有一种行为；
> Java 侧必须有，因为默认行为与 JS 不同（见 §4）。

> Phase 1.5 那 8 个端点（`PATCH /assets/{id}`、`DELETE /assets/{id}`、`PUT /assets/{id}/active`、
> `DELETE /assets/{id}/draft`、`DELETE /assets/{id}/versions/{v}`、`GET /assets/{id}/content`、
> `GET /assets/{id}/entities/{nodeId}`、`GET /assets/{id}/diff`）在 Node 的 49 个 `tests/*.test.js`
> 里**一个用例都没有**：golden 只能靠 §3.4 的 `parity/drive-endpoints.js` 把真实路由跑在一次性
> 夹具目录上，逐场景抄 `JSON.stringify` 原文。本轮 §7 #35–#41 那 7 条缺陷全部由此暴露——
> 没有 Node 侧测试可参照时，实跑输出是唯一的真值来源。

## 3. L2：双跑对拍

### 3.1 怎么跑

```bash
# ① 用 Node 版实现算出 golden（作用于真实 data/）
cd graph-builder-java
node parity/dump-golden.js                       # 默认自动探测同机的 graph-builder 仓库
node parity/dump-golden.js --node-repo=/path/to/graph-builder --data-dir=/path/to/data

# ② 用 Java 版重算并逐条比对
mvn -pl graph-builder-server test -Dtest=NodeParityTest \
    -Dgraphbuilder.parity.dataDir=/path/to/graph-builder/data
```

`--node-repo` 缺省时按候选路径逐个探测，取第一个**装了 `node_modules`** 的目录
（脚本会 `require('routes/org-graph.js')` 拿摘要算法的权威实现，它连带 require xlsx / docx 解析器）。
数据目录未指定时，`NodeParityTest` 从当前目录逐级向上找 `<ancestor>/graph-builder/data`，
要求含 `graphs/org/custom`；找不到就**跳过**（`Assumptions.assumeTrue`）而不是失败——
golden 依赖宿主机上是否存在 Node 版数据，不该让没有该数据的 CI 直接红。

### 3.2 比什么

`golden.json`（本次实测：1 个模板库条目 / 1 个模板 / 2 份文档 / 2 份源模型，8.5KB）：

| 段 | 字段 | 对应 Java 实现 |
| --- | --- | --- |
| `templateLibrary` | 整个条目的紧凑 JSON | `AssetRegistryStore.listTemplateLibrary` |
| `templates[]` | `valid` / `errorCount` / `warningCount` / `reportSha256` / 类型清单 | `X6GraphTemplateValidator.validateTemplate` |
| `documents[]` | `documentDigest` | `GraphDigests.documentDigest` |
| | `draftContentDigest` | `GraphDigests.draftContentDigest` |
| | `semanticDigest` | `GraphProjector.semanticDigest` |
| | `metrics` | `QualityScore.connectivityMetrics` + `metricsJson` |
| | `nodeIdOrderSha256` / `edgeIdOrderSha256` | `JsCollations.byRoot()` 排序后 sha256 |
| | `validation.reportSha256` + 警告码直方图 | `X6GraphTemplateValidator.validateGraph` |
| | `deployDiffSummary` / 前 10 个节点键 / 前 10 条边键 | `GraphDeployDiff.diffDocuments` |
| `sourceModels[]` | `digest` / `pendingDigest` / `normalizedSha256` / `rowCount` | `SourceModel.digest` / `pendingDigest` / `normalize` + `stableStringify` |

用 sha256 而不是原文比对，是为了让 golden 文件保持在 KB 量级：
373 节点的图校验报告原文约 60KB，摘要后只有 64 字节，但**任何一个字段、任何一次键序变化都会让摘要变**。

### 3.3 本次实测的交叉验证

golden 里有两个「独立来源互相印证」的点，值得单独记一笔：

- `documents[*].semanticDigest` = `sha256:edff564e…`，与
  `quality/scans/latest.json` 里 Node 运行时写下的 `semanticDigest` **完全一致**；
- `sourceModels[*].digest` / `pendingDigest` 同样与扫描报告里的 `sourceDigest` / `pendingDigest` 一致。

也就是说 golden 不是「脚本自己算给自己看」，而是与线上真实产物对上了。

### 3.4 route 级 golden 怎么复算

`parity/dump-golden.js` 只覆盖**纯函数**（摘要、校验、diff）。server 层那些测试里的期望值
（`listAssets` 五行、`/quality/scan` 的 30 个键、门禁 blocker、草稿历史，以及 Phase 1.5 八个端点的
响应体与写盘副作用）来自**路由内部函数的实跑输出**，Node 侧没有导出。这套已经固化成入库脚本：

```bash
cd graph-builder-java
node parity/drive-endpoints.js                       # 自动探测同机的 graph-builder 仓库
node parity/drive-endpoints.js --node-repo=/path/to/graph-builder \
     --work-dir=/tmp/gbp-verify --out=/tmp/gbp-verify/endpoints.json
```

它做的事：在 `<work-dir>` 下铺一棵最小目录树（`routes/org-graph.js` 的**副本** + `tools` / `config` /
`node_modules` 符号链接 + `parity/fixture-tree.js` 铺的自建 `data/` 夹具），把 `Date` 钉在
`2026-11-07T08:09:10.123Z`（审计与回滚记录里的 `at` 才可复现），再用假的 `req`/`res` 逐个打端点。
`org-graph.js` 的 `STORAGE_DIR` 由 `__dirname` 推出，所以副本放在 `<work-dir>/routes` 就能把全部
读写关进 `<work-dir>/data`，碰不到真实资产。

输出是 `{场景名: {method, url, status, body, after}}`：`body` 为 Node 原样输出的
`{success,data}` / `{success,error}` 串，`after` 为写端点执行后的注册表 / manifest / 目录树快照。
Java 侧测试里的 golden 常量就取自这两段。当前 64 个场景，连续两次运行输出逐字节相同
（`Math.random` 也被钉住了——草稿归档名里带 4 位随机串，不钉住目录树快照就不可复现）。

要点：

- **写端点必须跑在一次性工作目录**（默认 `/tmp/graph-builder-parity`）。脚本会删资产、删草稿、
  删版本，每次运行开头还会 `rmSync` 整个工作目录重建——**绝不能把 `--work-dir` 指向仓库里的
  `data/`**。源仓库只读时同样绕得开：只拷贝 `routes/org-graph.js`，其余依赖走符号链接。
- **必须符号链接 `node_modules`**，不能拷贝：`routes/org-graph.js` 会 `require` xlsx / docx 解析器，
  体积大且有原生依赖。
- **每个场景用独立资产目录**。`scanQualityCached` 的缓存键
  `[assetId, docDigest, modelDigest, modelSource, templateId@version, SCORE_VERSION, ignores.updatedAt, llm]`
  **不含 `skipDigestCheck`**，同进程内连测两次会命中缓存，第二次拿到的是第一次的结果。
  对拍时必须绕开，否则 golden 本身就是错的。Java 侧同样有这层缓存（`QualityScanCache`），
  但键里**多带一维** `skipDigestCheck`——这是刻意修复，见 §7 #49。
- 期望值一律用 `JSON.stringify(v)` 的**紧凑原文**贴进 Java 常量，不要手抄——
  键序、`1` 与 `1.0`、缺键与 `null` 这三件事都只有原文能钉住。
- 写端点的 golden 要**同时钉响应体和落盘结果**：`after` 里的 manifest 键序、审计条目键数、
  哪些文件被删哪些被留，都是契约的一部分（本轮 #39 / #40 两条只看响应体是发现不了的）。

### 3.5 语义质检与 review-state 的 golden 怎么复算

这两块各有一个独立脚本，因为它们对沙箱的要求与 `drive-endpoints.js` 不同：

```bash
cd graph-builder-java

# ① LLM 语义质检（tools/quality-semantic.js + qualityScan.appendFindings）
node parity/dump-semantic.js --out=/tmp/sem/golden.json

# ② POST /review-state（含两关校验，必须有模板）
node parity/dump-review-state.js --node-repo=/lqh/code/graph-builder \
     --work-dir=/tmp/gb-review-state --out=/tmp/review-state/golden.json
```

**`dump-semantic.js`（26 段）**：模型输出本身不可复现，但「采集哪些判定项、`digestOf` 怎么算、
prompt 怎么拼、模型结论怎么映射成 finding、缓存文件长什么样」全是确定性的。脚本把 `callLLM`
换成固定返回的假实现、把时钟钉在 `2026-11-07T08:09:10.123Z`、并**清掉所有 LLM 相关环境变量**
（`DEEPSEEK_KEY` / `LLM_MODEL` / `MODEL_MODE` …），于是「未配置模型 → `skipped`」这条分支也变成
确定性的。`QualitySemanticTest` 的 19 个用例全部取自这份输出。

**`dump-review-state.js`（31 个场景）**：`review-state` 的产出有一半是两关校验结果，而
`fixture-tree.js` 那棵树**没有模板**——直接复用它会让 `loadTemplate` 抛错、两关校验全部退化成
空结果，golden 就没有信息量。因此这个脚本单独铺一棵与
`OrgGraphServiceReviewStateTest.buildFixtureTree()` **逐资产对应**的树（含
`template.intent.v4.json`），改动任一侧的夹具都要同步另一侧。

两个必须记住的坑：

- **`org-graph.js` 在 `require` 时会自跑一次 `reconcileManifests()`**（模块级副作用，Node 源第
  238 行）。脚本必须**先铺夹具再 `require`**，顺序才与 Java 侧 `setUp`（`buildFixtureTree` →
  `registryStore.reconcileManifests`）一致。反过来的话 `asset-e` 那种「manifest 指向已删除版本」
  的资产不会被校准，`scope=version` 的 404 文案会从「该资产还没有已发布版本」变成
  「版本不存在：org-graph-v9」——一条静默分叉的 golden。
- **`review-state` 是只读端点**，整轮共用一棵树即可，不必逐场景重铺（`drive-endpoints.js`
  逐场景重铺是因为它跑写端点）。

输出形状：`{fixedNow, scenarios: {场景名: {url, requestBody, status, envelope, data, error}}}`。
`data` / `error` / `envelope` 都是**紧凑 JSON 字符串**而非对象，Java 侧直接贴进断言常量；
`data` 是内层 `{success,data}` 的 `data`，它的键序就是前端拿到的键序。响应里唯一的易变字段是
`checkedAt`，Java 侧比对前用 `normalized()` 把它换成 `fixedNow`，并单独断言它匹配 ISO 瞬时格式。

### 3.6 增强提议与审核工作台的 golden 怎么复算

批次 2B-1 一个脚本覆盖五个模块，因为它们在 Node 侧本来就是一条链
（`enhance-proposals.propose()` 的产物直接喂给 `review-store.createReview()`，再被路由包一层）：

```bash
cd graph-builder-java
node parity/dump-enhance.js --node-repo=/lqh/code/graph-builder --work-dir=/tmp/gb-enhance \
  --out=/tmp/enh/golden.json \
  --core-out=graph-builder-core/src/test/resources/parity/enhance-golden.json \
  --routes-out=graph-builder-server/src/test/resources/parity/enhance-routes-golden.json
```

一条命令同时写「全量」与「两个模块子集」：core 的子集含 A–D 四段（`edge-properties` /
任务注册表 / `propose()` 38 段 / `review-store` 22 段），server 的子集只含 E 段（24 个路由场景）。
两次跑逐字节相同（已实测）。

五段的分工，以及为什么这么切：

| 段 | 覆盖 | 手法 |
| --- | --- | --- |
| A | `tools/edge-properties.js` 全量导出 | 纯函数直调，含坏形状模板与 `1` vs `"1"` 的枚举严格相等 |
| B | `TASKS` / `RULE_TASKS` 注册表 | 纯常量，另用 `Object.keys(...).sort()` 钉住按 **rule.code** 而非 ruleId 索引 |
| C | `propose()` 的 38 段 | **合成 finding 注入**：`findingOf(ruleId, funcId, values, message, target)` + `syntheticReport(findings)`，让 E01–E07 七类任务逐个与同时命中；假 LLM 按 `taskId` 固定回包 |
| D | `review-store.js` 的 22 段 | 先跑一遍 `propose()`（`full` 场景，9 条提议）拿真实报告再喂 `createReview`——拆开测会漏掉「提议形态变化导致会话条目变化」 |
| E | 5 个端点的 24 个场景 | 铺一棵一次性夹具树后 `require` 真实 `routes/org-graph.js`，驱动 `handleOrgGraphRequest` |

**确定性三件套**必须在 `require` 任何 `tools/*` **之前**装好，否则模块级常量会捕获真时钟：

```js
global.Date = FixedDate;                                  // FIXED_NOW = 2026-11-07T08:09:10.123Z
Math.random = () => 0.5;                                  // proposalId / scanId 的尾串
crypto.randomBytes = (size) => Buffer.alloc(size, 0xab);  // reviewId / taskId 的尾串 → "ababab"
for (const name of ['DEEPSEEK_KEY', 'LLM_MODEL', 'MODEL_MODE', ...]) delete process.env[name];
```

**两个面的分工是刻意的**：

- **路由面（E 段）全程无 LLM**——环境变量已清空，于是 `llm` 恒为 `{available:false,calls:0,failed:0}`，
  提议全部来自确定性规则。这样 24 个场景比的是「路由怎么组装响应、怎么落盘、怎么报错」，
  不掺模型行为。
- **LLM 面（C 段）走假适配器**——按 `taskId` 固定回包（只有 E01 与 E06 用模型），
  顺带把「回包是 ```json 包裹的串」这条 `parseJsonLoose` 路径永远覆盖到。

三个必须记住的坑：

- **C 段的 `batchOrder` 场景**故意把 `many` 的功能号写成乱序 `['10003','10001','10002']`，
  用来钉住 JS 对象键序陷阱：`groupByFuncId` 遍历时数组索引样式的键会按**数值升序**排在前面，
  与插入序不同。Java 侧走 `JsonValues.jsObjectKeys` 复刻（`EnhanceProposals.groupByFuncId`）。
- **D 段的 `listReviews` 排序**：`saveReview` 恒定把 `updatedAt` 盖成当前时钟，固定时钟下三份
  会话的时间戳完全相同 ⇒ 排序退化成 `readdirSync` 的文件系统顺序，**不可复现**。脚本因此绕过
  `saveReview` 直接改写落盘文件的 `updatedAt`（`zzz` 最新、`aaa` 最旧，刻意与文件名字典序相反），
  这样「按 `updatedAt` 降序」与「按名字排序」两种实现会给出不同结果，写错口径立刻暴露。
- **E 段的 `taskImmediate`** 是「微任务刚好推进到语义质检那一步」的快照（percent=6）。
  Node 侧靠 `Promise.resolve().then(...)` 的微任务时序天然确定；Java 侧用线程池，
  靠 `EnhanceProposalsEndpointTest.PausableRegistry` 复现：后台线程写下 `semantic` 进度后停在
  `CountDownLatch` 上，测试线程读到这份快照再放行。**等待动作必须放在 `super.recordProgress`
  之外**——注册表所有方法共用一个监视器，持锁等闩会让测试线程的 `poll` 永远拿不到锁。

**golden 为什么落测试资源文件而不是内联字面量**：单条提议就有 30+ 个字段，`full` 场景一份报告
上千行，会话条目再把它们整个包一层。内联会让用例退化成一万行字符串拼接，且改一次 Node 就要
手改期望值——那正是 golden 最该避免的事。沿用 `parity/golden.json` 的既有先例。

**Java 侧的归一口径**（`server/service/EnhanceRoutes.normalized`）：四类随机 ID
（`ep-` 提议 / `ep-` 任务 / `rv-` 会话 / `qs-` 扫描）按**字段名**替换而非整体正则——否则
`proposalId` 与 `taskId` 会被归一成同一个占位符，「两个 ID 写反」这类错误就抓不到了。
另外归一时间戳、`elapsedMs`（→0）与 `reviews[].bytes`（→0，因为文件里嵌着 ID，Node 的固定时钟
把尾串压成 1 个字符而真实时钟是 8 个，长度差直接体现在字节数上；「写盘格式一致」由 core 的
`ReviewStoreTest` 逐字段校验，`bytes` 的**语义**另有一条断言拿它和磁盘上的真实文件长度比）。
其余字段一律逐字节比对。

### 3.7 源表 ↔ 图谱映射与审核应用的 golden 怎么复算

批次 2B-2 只有 1 个端点，却是**四个模块串成的一条链**：
`source-model.toRows` → `id-tree-mapper.buildDocumentFromIdTree` → `graph-projector.project`
→ `review-apply.applyReview` → 路由。链上任何一环偏差都会被下游放大成「摘要对不上」，
所以仍然用一个脚本整体覆盖：

```bash
cd graph-builder-java
node parity/dump-apply.js --node-repo=/lqh/code/graph-builder --work-dir=/tmp/gb-apply \
  --out=/tmp/apply/golden.json \
  --core-out=graph-builder-core/src/test/resources/parity/apply-golden.json \
  --routes-out=graph-builder-server/src/test/resources/parity/apply-routes-golden.json
```

与 `dump-enhance.js` 一样同时写「全量 + 两个模块子集」：core 子集含 A–D 四段
（12 + 13 + 15 + 19 = **59 段**，外加 `applySessionShape` 两段钉住会话条目的形状），
server 子集只含 E 段（**13 个路由场景**）。两次跑逐字节相同（已实测，244KB + 62KB）。

五段的分工，以及为什么这么切：

| 段 | 覆盖 | 手法 |
| --- | --- | --- |
| A | `source-model.toRows` / `fromGraphDocument`（12 段） | 四张源表直调；反推的输入是 C 段投影出的文档，于是「行化 → 建树 → 投影 → 反推」形成闭环，`fromGraphDocumentDigestStable` 钉住闭环后的 digest 不再漂移 |
| B | `id-tree-mapper.buildDocumentFromIdTree` + 列检测（13 段） | 同样四张源表建树，另加无模板 / 缺列 / 空表 / 历史别名列（`菜单ID` + `pid`）/ 关系列缺失五种变体；`detectIdTreeColumns`（含「★人工必填」标记剥离与「无父列」变体）、`detectPathTreeColumns`、`inferSceneType`（查询类词优先于操作类）用字面表头数组直调 |
| C | `graph-projector.project`（15 段） | derived 三件套（sceneType / relationMeta / capabilityMeta）与「只有场景」「只有关系」两种半量输入、布局与 `review_status` 继承、metadata 合并、`semanticDigest` / `stableStringify` |
| D | `review-apply.applyReview`（19 段） | **手搓**会话条目（`applyItem` + `applySession`），逐个打 add / remove / replace / manual / 标量补丁、E03/E04 语义边、重投影开关、`STALE_TARGET` 前置值校验、`touched` 链、复检归因、`review_log` 200 条上限、15 种 `reason` 的守卫分支 |
| E | `POST /reviews/apply` 的 13 个场景 | 铺一棵三资产夹具树后 `require` 真实 `routes/org-graph.js`，驱动 `handleOrgGraphRequest` |

**四张源表夹具是全套段落共用的输入**（`ApplyGolden` 在 Java 侧提供逐字段对应的一份，
四组测试必须喂同一份，否则链路上的偏差会被各自的夹具差异掩盖）：

| 夹具 | 行数 | 逼出的分支 |
| --- | --- | --- |
| `conflict` | 5 | 与 `dump-enhance.js` 同一套基线：R04 exact（别名跨功能相同）+ R02 exact（负例与别名相同）+ R01（描述与别名冲突） |
| `relations` | 10 | ID 引用 / 路径兜底 / 说明对齐 / 同名兄弟歧义 / 自环 / 悬空引用 / 说明溢出 |
| `capabilities` | 7 | `capabilityRefs` 与「无」「暂无」占位、`jumpParam`、显式 `intentFlag`、场景类型五类关键词 |
| `dirty` | 8 | 重复 ID / 超长非法 ID / 孤儿父级 / 多根 / `rowStatus` 非 `valid` 的不可渲染行 |

**确定性三件套**与 §3.6 完全一致（`FixedDate` / `Math.random = () => 0.5` /
`crypto.randomBytes = size => Buffer.alloc(size, 0xab)`，同样必须在 `require` 任何 `tools/*`
之前装好）。本批多一条：`buildDocumentFromIdTree` 内部直接 `new Date().toISOString()` 生成
`generatedAt`，`applyReview` 生成 `appliedAt` 与 `'ap-' + Date.now().toString(36) + '-' + 随机`
形式的 `applyId`，两者都被固定时钟与固定 `Math.random` 钉住（applyId 尾串恒为 `"i"`）。

**D 段手搓、E 段真跑，是刻意的分工**：D 段要覆盖的是 15 种 `reason` 与各种畸形条目，
真实提议生成器根本不会产出这些形状，只能手搓；E 段的会话则**必须**先真跑一遍
`POST /enhance/proposals` 拿到真实 `reviewId` 与条目 id（`ensureSession`），再用
`ctx.pick('E02')` 这类选择器按 `taskId` 挑条目组 `decisions`——手搓条目会漏掉
「提议形态变化导致应用行为变化」。E 段还额外把会话形状（4 条 `taskId/action/field` 与
4 个 `target`）单独记进 `applySessionShape`，让 Java 侧能断言「我搓的条目和 Node 真产出的一致」。

**E 段的写盘纪律**：前 5 个场景是错误出口（400 / 404 / 500），不写盘，因此共用同一棵树与
同一份会话（`reset:false` + `session:null`）；后 8 个都会写盘，**每条各自重铺夹具并重新生成会话**，
否则上一个场景改过的草稿会让下一个场景的摘要对不上。`after` 快照除了 `treeOf` 落盘树，
还记 `draftSemanticDigest` / `draftMetadata` / `draftReviewLog` 长度 / `modelDigest` /
`modelAliases`（逐行的 `funcId=别名` 串）——只看响应体抓不到「响应说应用成功、盘上没落地」。

**三资产夹具也是刻意的**（`buildFixtureTree`）：

| 资产 | 铺了什么 | 逼出的分支 |
| --- | --- | --- |
| `asset-a` | 模板 + 草稿文档 + 草稿源表 | 主路径：`modelSource=draft`，补丁打回源表后重投影并 `saveDraft(force:true)` |
| `asset-b` | 只有模板 | `document` / `model` 双缺 ⇒ row 补丁全部 `MODEL_REQUIRED`，`saved=false` |
| `asset-c` | 模板 + 草稿文档，**无源表** | `fromGraphDocument` 反推 ⇒ `modelSource=derived` ⇒ `skipDigestCheck=true` |

`asset-c` 是 derived 分支唯一的真实入口。Phase 1 移植时 `resolveContext` 缺了这个分支，
`modelDerived` 恒 false（§7 #61），没有这条夹具它永远不会被发现。另外 `asset-b` / `asset-c`
的会话是用 `copySession` 从 `asset-a` 复制过来再改 `assetId` 的——提议生成器在无数据资产上
产不出可应用的条目。

四个必须记住的坑：

- **两个脚本的 `treeOf` 根不同**：`dump-enhance.js` 从 `quality/` 起算（落盘树是
  `proposals/ep-….json`），`dump-apply.js` 从**资产目录**起算（`quality/proposals/ep-….json`、
  `drafts/history/…`）。Java 侧的归一正则因此把目录前缀做成捕获组
  `^((?:quality/)?proposals/)ep-[^/]+\.json$`，一套正则同时服务两个脚本（§7 #62）。
  写死任一种都会让另一半场景的落盘树整片对不上。
- **归档草稿的文件名只归一前两段**：`drafts/history/draft-<时间戳>-<随机>-<节点数>n.json` 里
  时间戳与随机串不可复现，但**节点数可复现且有意义**（它证明归档的是哪一版），所以正则
  `^(drafts/history/)draft-.+-(\d+n)\.json$` 保留第三段。整段替换会把这个信号一起抹掉，
  「归档了错的版本」就抓不到了。同名的 `.source.json` 要另写一条正则（后缀不同）。
- **时间戳归一不能只替换 `FIXED_NOW`**：apply 链路里的时间戳来自四个源
  （`buildDocumentFromIdTree` 的 `generatedAt`、`saveDraft` 的 `updatedAt`、`review_log` 的
  `appliedAt`、`decideReview` 的 `decidedAt`），Node 侧全被固定时钟钉成同一个串，Java 侧走真实
  时钟则各不相同。归一必须按 **ISO 形状**（`\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\.\d{3}Z`）
  整体替换成 `<ts>`，而不是 `replace(FIXED_NOW, …)`（§7 #63）。代价是「显式传入的时间戳」也会
  被吃掉——那条分支由 `GraphProjectorProjectTest.generatedAtOption` 单独断言原值。
- **E03/E04 的 `target` 键序由 Node 的对象字面量书写顺序决定**：语义边条目的 `target` 是
  `{kind, sourceId, targetId, sourceFuncId, targetFuncId}`（会话里另带 `edgeId` / `edgeType` /
  两个 `*Title`）。Java 侧必须按同样顺序 `put`，用 `Map.of` 或先建 `targetId` 再补 `sourceId`
  都会让 `edgeWithModel` / `edgeWithoutModel` 两段的 golden 串对不上（§7 #63）。

**Java 侧的读取入口**：core 走 `source/ApplyGolden`（`root()` + 四张夹具 + `normalize(String)`，
归一 ISO 时间戳与 `ap-…` / `qs-…` 的随机尾串），server 走 `service/ApplyRoutes`
（golden 读取 + 三资产夹具树 + `after()` 快照 + `copySession()`），归一函数复用
`EnhanceRoutes.normalized`（同一套 ID 口径，另加 `applyId` token 与上面两条落盘树正则）。

### 3.8 文档解析与源表导出的 golden 怎么复算

批次 2D 的三个端点分属**两条独立链路**：`/document-triage` 与 `/parse-document` 是
「文档 → 文本/表格 → 画像 → 裁决」，`/source-model/export` 是「源模型 → 导出规划 → AOA → 字节」。
两条链路共用的只有 `CsvParser`（分诊读表格、建树也读表格），所以放在同一个脚本里。
批次 2D-2 又在同一个脚本上加了 **G 段**（二进制通道），因此重跑前要先确认夹具在位：

```bash
cd graph-builder-java
# ① 二进制夹具（14 个，已提交进仓库；只有需要重建时才跑）
node parity/build-binary-fixtures.js --node-repo=/lqh/code/graph-builder
# ② golden（G 段直接读 ① 产出的那份字节，--fixtures-dir 可改路径）
node parity/dump-docparse.js --node-repo=/lqh/code/graph-builder --work-dir=/tmp/gb-docparse \
  --out=/tmp/docparse/golden.json \
  --core-out=graph-builder-core/src/test/resources/parity/docparse-golden.json \
  --routes-out=graph-builder-server/src/test/resources/parity/docparse-routes-golden.json
```

三份输出的写法与 `dump-enhance.js` / `dump-apply.js` 相同（`--out` / `--core-out` /
`--routes-out` 必须一起重跑）。core 子集含 A–E 五段（22 + 17 + 28 + 42 + 13 = **122 段**，
批次 2D-2 没有新增 core 段落），server 子集含 F + G 两段（51 + 14 = **65 个路由场景**）。
两次跑逐字节相同（已实测，48KB + **710KB**）。

| 段 | 覆盖 | 手法 |
| --- | --- | --- |
| A | `knowledge-builder-data-import.parseCsv`（22 段） | 逐字符状态机的全部分支：引号内逗号/换行、`""` 转义、引号后跟垃圾、BOM、CRLF 与裸 CR、表头 trim 与空表头、表头重复、列数不符（多与少两个方向）、未闭合引号。**错误文案也逐字比**，因为前端直接把它显示给用户 |
| B | `id-tree-mapper.parseTabularSections`（17 段） | `## Sheet:` 分段的各种畸形：标记不在行首、标记后无空格、标记后多空格、只有表名没有表头、空段、`null`/`undefined` 入参、CRLF、末行被截断（触发重试）、整段被截断 |
| C | `source-excel` 的四个导出（28 段） | `DEFAULT_EXPORT_COLUMNS` 1 段 + `exportColumns` 的 7 种输入形状（无模板 / 空 / 字符串数组 / 对象数组 / 缺 `name` 回落 / 去重 / 根本不是数组）+ `exportAnchor` 的 5 种（缺省 / `insert_after` / `after` / 两者同时给时 `insert_after` 胜 / 空白）+ `exportSourceModel` 的 15 种（无模板、扩展列、锚点列不存在、文件名带与不带扩展名、`assetId` 回落、`sheetName` 超长截断、空表头、**两次导出列序幂等**、合成行跳过、原始值缺失、派生列、标准列原位写值） |
| D | `buildDocumentProfile` / `matchHeadersToTemplate` / `triageRecommendation`（42 段） | 画像 9 段（含 `sample` 的 800/801 边界）、表头匹配 11 段（`label` 全等 / `key` 全等 / 双向部分匹配 / 较短者 < 2 字符不匹配 / 假值表头跳过 / 空与非数组 → `null` / 混合）、裁决矩阵 22 段（含**优先级冲突**的四组：`reject` > `irrelevant` > `low_relevance` > `suggest_tabular` > `extract`，以及 `idTree` 与 `tabular` 谁先） |
| E | `assessCorpusRelevance` 的回包解析（13 段） | **假 LLM**：`tools/llm-client.js` 被换成 `require.cache` 里的桩模块，回包由 `LLM_STATE` 逐场景设定。覆盖围栏代码块 / 裸 JSON / 前后带散文、置信度上下夹取、字段类型错、缺键、彻底垃圾、回包是数组、长文本截断、调用抛异常的降级、画像已 doomed（过短 / 乱码）时**根本不调用** LLM |
| F | `POST /parse-document`（19）+ `/document-triage`（18）+ `/source-model/export`（14） | 铺一棵三资产夹具树后 `require` 真实 `routes/org-graph.js`，驱动 `handleOrgGraphRequest` |
| **G** | `POST /parse-document` 的**二进制通道**（14） | 同上，但请求体是把 `fixtures/sample*.{xlsx,xls,docx,pdf}` 读成 base64；Node 侧就地 `require('xlsx'/'mammoth'/'pdf-parse')` 真解码 |

**确定性三件套**与 §3.6 / §3.7 完全一致（`FixedDate` / `Math.random = () => 0.5` /
`crypto.randomBytes = size => Buffer.alloc(size, 0xab)`，必须在 `require` 任何 `tools/*`
之前装好），另外照例 `delete` 掉全部 LLM 环境变量——本批的 LLM 桩走 `require.cache`
而不是环境变量，但留着真实 key 会让「桩没装上」这种错误静默变成真调用。

**E 段的桩为什么只能这么打**：`assessCorpusRelevance` 是 `routes/org-graph.js` 的**模块私有**
函数（未导出），无法像 D 段那样直调。唯一入口是 `POST /document-triage`，但那样就同时
耦合了路由与画像。折中办法是把 `require.cache[llmClientPath]` 换成桩，然后从路由面驱动、
只断言 `relevance` 子树与 `llmCalls` 计数——既拿到了确定性，又顺带把
「doomed 时零 LLM 调用」这条**成本约束**钉死（`relDoomedShort` / `relDoomedGarbled` 两段
断言 `calls === 0`）。

**F 段的三资产夹具**（`buildFixtureTree`，形状与 `dump-apply.js` 那棵**刻意不同**）：

| 资产 | 铺了什么 | 逼出的分支 |
| --- | --- | --- |
| `asset-a` | 模板 + 草稿文档 + 草稿源表 + manifest（`active_version: org-graph-v2`）+ v1/v2 两个版本文档，但**只有 v2 带源表快照** | 导出的主路径（`draft` / `version` / `version` 缺省取 active），以及 v1 的 404 `SOURCE_MODEL_NOT_FOUND`（早于 SourceModel 落盘的历史版本） |
| `asset-b` | 只有模板 | 导出三条来源全空 ⇒ 404；分诊的模板按需加载 |
| `asset-c` | 模板 + 草稿文档，**无源表** | `graph-backfill` 反推（`X-Source-Scope: graph-backfill`） |

> v1 **刻意不带**源表快照。少了这条夹具，「版本作用域只查快照文件、不查 manifest」
> 与「未知版本名」这两个出口就分不出差别——两者都返回 404，但 code 一个是
> `SOURCE_MODEL_NOT_FOUND`、一个是 `VERSION_NOT_FOUND`，只有「manifest 里有这个版本、
> 但没有快照」的输入能把前者单独逼出来（`exportVersionNoSnapshot`）。

**xlsx 不能逐字节对拍，这是本批最大的口径变化**。`/source-model/export` 的响应体是
SheetJS 写出的 xlsx 字节流，任何其它实现（POI 或本工程的 `SimpleXlsxWriter`）写出的容器
都**不可能**逐字节相同：ZIP 条目顺序、压缩器与压缩级别、条目时间戳、`sharedStrings`
策略、`docProps` 内容全都不同。所以：

- golden 记的是「把 buffer 读回后的 AOA」+ 全部响应头 + `bytes`/`sha256`；
- Java 侧用测试专用的 `XlsxProbe`（纯 JDK：`ZipInputStream` + DOM 解 `sharedStrings.xml` /
  `sheet1.xml`）读回自己写出的字节，再与 golden 的 AOA **逐格**比对；
- `Content-Length` 只做「等于实际字节数」的自洽校验后**剔除**，不与 golden 比；
- C 段的 `bufferBytes` / `bufferSha256` 同理，比对前剔除（它们仅供人工排查
  「Node 那边到底写出了什么」）。

判据与 §3.7 那条一样：**这个值在两个实现下是否可能相同**。AOA、响应头（除长度）、
落盘树都相同，容器字节不同——所以比前者、剔除后者。

**F 段还记 `after.tree`**：导出与解析都声称「无写副作用」，但声称不算数。
`exportDraft` 等场景各带一份导出后的资产目录树快照，Java 侧同样在跑完后快照比对，
于是「导出偷偷改了草稿」会被抓到。

**Java 侧的读取入口**：core 走 `source/DocParseGolden`（`segment(group, name)` +
`row` / `model` / `list` / `conflictModel` / `template` 五个夹具构造器），server 走
`service/DocParseRoutes`（golden 读取 + 三资产夹具树 + `StubLlm` + `goldenTree`），
夹具树与脚本的 `buildFixtureTree` **逐字段对应**，`normalizeTree` 复用
`EnhanceRoutes` 的那一份。段内的 `data` / `error` / `after` / `headers` 都是
**`JSON.stringify` 后的字符串**，必须先 `Json.read` 再取子键（§7 #68 就栽在这上面）。
批次 2D-2 给 `DocParseRoutes` 加了 `BIN_FIXTURES` / `fixtureBytes(name)` / `fixtureBody(name)` /
`binaryHarness(dataDir)` 四个入口，与脚本侧的 `fixtureBase64` / `binaryRoute` 一一对应。

#### 3.8.1 G 段：二进制通道的对拍口径（批次 2D-2）

G 段的 14 个场景是本工程**第一次拿真实二进制字节对拍**，三条口径与前几段不同：

| 通道 | 能不能比字节 | 比什么 |
| --- | --- | --- |
| `xlsx` / `xls`（7 个场景） | **不能比输入字节之外的任何东西**——输入是同一份夹具（可比），输出是 JSON 响应体（可比） | 整份响应体逐字段：`sheets[].{name,headers,rows,data,dataTruncated}` 与 `text` 里的 CSV **逐格、逐字符**相同。这一段同时是 `SheetJsFormat` 的端到端验收（41 种格式 × 6 个值那份夹具就是为它铺的） |
| `docx`（2 个场景） | 同上 | `text` 精确相等（含连续四个 `\n` 与首尾空格：二进制通道**不过** `cleanTextContent`）；空文档 → 422 `PARSE_NO_TEXT` |
| `pdf`（2 个场景） | **无 golden 可比** | **显式登记的偏离**：golden 记的是 Node 的 500（`pdf-parse` 2.x 的 API 漂移，§7 #69），Java 断言「golden status == 500」**且**「Java 自己 200 + 精确文本」。两条断言写在同一个用例里，任何一方变化都会红 |
| `corrupt`（3 个场景） | 只能比一半 | **只比 `status` 与 `error.code`**（都是 500 `ORG_GRAPH_ERROR`）。`message` 是 SheetJS / jszip / PDFBox 各自的措辞，不可能对齐——用例方法名就叫 `assertDecodeFailure` 并在注释里写明理由 |

**为什么夹具必须是「生成后提交」而不是「测试现场造」**：

1. G 段必须读**与 Java 测试同一份字节**。现场造的话，Node 侧用 SheetJS 造、Java 侧用 POI 造，
   对拍的就是两个不同的文件，结论毫无意义；
2. 生成器是**确定的**（SheetJS 的 `XLSX.write` 实测逐字节确定，jszip 与手写 PDF 都喂固定
   `date`），所以重跑不会让已提交的 golden 失效；
3. 有些分支**只能靠改字节造出来**：`sample-nodim.xlsx` 是写完后删掉 `<dimension>` 才逼出
   SheetJS 的 refguess 包围盒分支，`sample-edge.xlsx` 的隐藏行列是写完后用 JSZip 回头 patch
   `sheet5.xml` 打上去的（SheetJS 的 write 路径本身会丢掉 hidden，§7 #79），
   `sample-corrupt.xlsx` 必须是**截断的合法 ZIP**——随机文本不行，因为 SheetJS 读不出 ZIP
   魔数时会退回把字节当 CSV 猜，随手一段文本反而「解析成功」返回 200（§7 #80）。

**夹具清单**（`graph-builder-server/src/test/resources/fixtures/`，14 个 / 约 560KB）：

| 夹具 | 逼出的分支 |
| --- | --- |
| `sample-tree.xlsx` | 两张表（CJK / 引号 / 逗号），ID 直连建树的典型语料；`## Sheet:` 分段拼接 |
| `sample-formats.xlsx` | 41 种数字格式 × 6 个值——`SheetJsFormat` 的主战场 |
| `sample-date1904.xlsx` | 1904 纪元工作簿（`date1904` 全链路） |
| `sample-large.xlsx` | 2005 行数据 → `dataTruncated` 翻真（`data` 只留 2000 行，`rows` 报全量） |
| `sample-edge.xlsx` | 错误单元格 / 公式 / 超 500 字符单元格 / 空表 / 隐藏行列 / 中间缺格 |
| `sample-nodim.xlsx` | 每张表都没有 `<dimension>` → refguess 包围盒 |
| `sample-legacy.xls` | BIFF8；扩展名是 `xls` 但 `format` 仍报 `"xlsx"`（Node 原样行为） |
| `sample.docx` | 段落 / 制表位 / 断行 / 空段 / 表格 / 超链接 / 修订 / 域代码 / VML 文本框（`toExtra` 冒泡）/ 内容控件 / `mc:Fallback` / 脚注引用 |
| `sample-empty.docx` | 只有一个空段落 → 无文本 → 422 |
| `sample.pdf` | 两页 ASCII 文本（Java 200；Node 恒 500） |
| `sample-scan.pdf` | 有页面但没有文本 → 扫描件口径 → 422 |
| `sample-corrupt.{xlsx,docx,pdf}` | 截断的 ZIP / 非 ZIP 字节 / 非 PDF 字节 → 500，只比 status 与 code |

> **PDFBox 的分隔符必须显式钉死**：`lineSeparator` 与 `pageEnd` 默认都取
> `System.lineSeparator()`（Windows 上是 `\r\n`），而 `pageEnd` 才是页间那个换行的来源
> （PDFBox 3 没有 `setPageSeparator`）。不钉的话同一份 pdf 在不同平台上会给出不同文本，
> 而 CI 恰好只在一个平台上跑——这类缺陷不会在开发机上复现（§7 #84）。

### 3.9 JS 数字口径与 SheetJS SSF 的语料怎么复算

批次 2D-2 有两块代码的「正确」不是场景级的，而是**逐值**的：`JsNumbers`（JS 的数字 → 字符串
口径）与 `SheetJsFormat`（SheetJS 的 SSF 渲染引擎）。给它们做场景 golden 会很浪费——
一个格式串配 55 个值就是一个场景，几百个场景的 `JSON.stringify` 外壳全是噪音。
所以这一段改用 **TSV 语料**：一行一条「输入 → 期望字符串」，逐行 diff，失败时直接看到
是哪几个值分叉。

```bash
cd graph-builder-java
node parity/nums.js   --node-repo=/lqh/code/graph-builder     # → jsnums-golden.tsv    （3264 行）
node parity/tables.js --node-repo=/lqh/code/graph-builder     # → ssf-table-golden.tsv （82 行）
node parity/ssf.js    --node-repo=/lqh/code/graph-builder     # → ssf-golden.tsv       （9295 行）
```

⚠ **`tables.js` 必须先于 `ssf.js` 跑**：`ssf.js` 会把 `ssf-table-golden.tsv` 里 `SSFImplicit`
的格式串追加进 `str` 语料（那批串——5~8 货币、41~44 会计、63~66——在 xlsx 读取路径上真的会用到，
但 `id` 通道走的是 `SSF_default_map → SSF_default_str`，两条链解出的串并不相同，
只按 id 对拍会漏掉隐式表那条链）。缺文件时 `ssf.js` 直接抛错并提示先跑哪个脚本。
三个脚本共用 `parity/node-repo.js`（仓库定位 + `parityDir()` + `write()` + `key()`），
产物一律落在 `graph-builder-core/src/test/resources/parity/`，可用 `--parity-dir=` 改。

| 产物 | 行数 | 格式 | 覆盖 |
| --- | --- | --- | --- |
| `jsnums-golden.tsv` | 3264 | `kind \t value [\t param] \t expected` | `toString` / `round` / `floor` / `toInt32` 各 64 个值；`toFixed` / `toExponential` 各 64×13（`f`=0..12）；`toPrecision` 64×21（`p`=1..21）。值集刻意含 ±0、次正规数（`5e-324`）、2^53 边界（`9007199254740991` / `…993`）、最大有限值、`1e21` 分界、日期序列号 |
| `ssf-table-golden.tsv` | 82 | `kind \t id \t escapedFormat` | `table`（`SSF._table`，29 行）+ `implicit`（`SSFImplicit`，53 行）。**只 dump 这两张**：`SSF_default_map` / `SSF_default_str` 的效果已被 `ssf-golden.tsv` 的 `id` 段端到端覆盖，单独比结构是重复劳动（多 emit 两种 kind 会让行数从 82 变 136，而 Java 侧的行数与 kind 都是断言的一部分，§7 #91） |
| `ssf-golden.tsv` | 9295 | `kind \t key \t value \t expected` | `str` 段 86 种格式串 × 55 个值 = 4730；`id` 段 83 个内建 fmtid（0..82）× 55 个值 = 4565。两段分别覆盖 SSF 的**两条 id 解析链** |

三条约定：

- **`key(value)` 必须区分 `-0`**：`String(-0)` 在 JS 里塌成 `"0"`，直接用 `String(v)` 当 key
  会让 `-0` 的用例等于没测。三个脚本统一走 `node-repo.js` 的 `key()`
  （`Object.is(value, -0) ? '-0' : String(value)`）。
- **`__THROW__:<message>`**：SSF 遇到非法格式串会抛，语料里记成这个前缀，Java 侧要同样抛。
  当前这批语料**一条都没触发**（`ssf.js` 跑完会打印「抛异常 N 条」），约定保留着以防将来扩语料。
- **转义**：`ssf-table-golden.tsv` 的格式串按 `\\` / `\t` / `\n` 转义保证一行一条，
  Java 侧 `SheetJsFormatTest.unescape` 还原。

**为什么这四张表只能机械抽取**：`tables.js` 从 `xlsx.js` 源码里正则抠出对象字面量再 `eval`，
绝不手抄。原因是同一张表在不同来源里**转义不同**——
`SSFImplicit[41]` = `_(* #,##0_);_(* (#,##0);_(* "-"_);_(@_)`（单引号串里 `\(` 塌成 `(`），
而 `SSF_default_str[41]` = `_(* #,##0_);_(* \(#,##0\);_(* "-"_);_(@_)`（保留反斜杠）。
肉眼抄必错，而且错出来的是「渲染值差一个括号」这种极难定位的差异（§7 #71）。

**Java 侧的读取入口**：`core/text/JsNumbersTest`（16 例）与 `core/text/SheetJsFormatTest`（11 例）。
两者的整份语料比对都做成**一个**用例收集全部差异再断言，方法级语义另用显式用例逐条钉住——
失败时要看到的是「哪几个方法、哪些值分叉」的清单，而不是 3264 行 surefire 噪音。

### 3.10 部署链路与目标解析的 golden 怎么复算（批次 2C-1）

`parity/dump-deploy.js`（857 行）覆盖「图后端与部署」这半条链路，一次跑出**两份**子集
（`--core-out` / `--routes-out`），与 `dump-apply.js` / `dump-docparse.js` 同款分工：

```bash
node parity/dump-deploy.js --node-repo=/lqh/code/graph-builder --work-dir=/tmp/gb-deploy \
  --out=/tmp/deploy/golden.json \
  --core-out=graph-builder-core/src/test/resources/parity/deploy-golden.json \
  --routes-out=graph-builder-server/src/test/resources/parity/deploy-routes-golden.json
# 产出：treeRows 14 / sceneRows 19 / vectorRows 10 / materials 11 / closure 45 / targets 17 / routes 14
# 已实测可复现：重跑后与提交的两份 golden（110KB + 23KB）逐字节相同
```

固定时钟 `FIXED_NOW = 2026-11-08T09:10:11.123Z`；确定性三件套（`global.Date` /
`Math.random` / `crypto.randomBytes`）与 `dump-docparse.js` 一致，且必须在 `require` 任何
`tools/*` **之前**装好。A–F 六段全是纯函数、用不到假时钟，但 G 段要 `require`
`routes/org-graph.js`（连带拉起 `tools/*` 全家），先装上省事。

| 段 | 内容 | 段数 | Java 侧断言 |
| --- | --- | --- | --- |
| A `treeRows` | `graph-backend/rows.buildTreeRows`：确定性 id、层级计数、边跳过、属性白名单 | 14 | `core/backend/TreeRowsTest` |
| B `sceneRows` | `buildSceneRows` + `SCENE_META_SECTIONS`（场景元数据字段口径） | 19 | 同上 |
| C `vectorRows` | `buildVectorRows` / `buildVectorRowsWithAnchors`：`seq` 跨锚点递增、锚点的 Map / 对象 / 空 / `null` / 部分命中五种形态、6 位小数截断 | 10 | 同上 |
| D `materials` | `scene-text-exporter.collectSceneMaterials`：两类素材与 `stats` 三计数 | 11 | `core/source/SceneMaterialsTest` |
| E `closure` | `closure.buildExpectedClosure` + `evaluateClosure`：期望推导与判定矩阵，含 `TREE_TYPES` / `DEPLOYED_EDGE_TYPES` / `zeroByType` | 45 | `core/backend/DeployClosureTest` |
| F `baseline` | `graph-server-baseline`：服务器行 → 文档 / 素材还原 | 9 | `core/backend/GraphServerBaselineTest` |
| G `routes` | `GET /deploy-targets`（**17 组 env** + 7 个路由场景）与 `GET /deploy-progress`（7 个路由场景） | 17 + 14 | `server/service/DeployTargetsEndpointTest` + `DeployProgressEndpointTest` |

四组 core 测试刻意共用一份 `DeployGolden` 夹具（public，跨 `backend` / `source` 两个包）：
素材收集 → 向量行 → 闭合期望是一条链，各写各的输入会把链路上的偏差掩盖成「各自的夹具差异」
——`collectSceneMaterials` 与 `buildSceneRows` 的 `leafKey` 口径就是靠共用夹具钉住的。

四个必须记住的口径：

- **G 段的 env 用假凭据**（`golden-user` / `golden-password` / `hg-user` / `hg-password` /
  `mv-token` / `mv-user` / `mv-password`）。原因是 `targetFromEnv('remote')` 会走 `envRaw()`
  去读 Node 仓库**真实的** `.env`（存在，6676 字节），不覆盖就会把生产口令写进提交的 golden。
  `envRaw` 只在「env 值是文件值的真前缀且更短」时才回退到文件值，假凭据不可能是真值的前缀，
  因此可复现。
- **`targets.<name>` 存的是 `JSON.stringify` 后的字符串**（不是嵌套对象），Java 侧要先
  `Json.read` 再取子键；`routes.<name>` 才是真对象，但它的 `data` / `error` / `envelopeKeys`
  三个字段同样是串化后的字符串。与 `dump-docparse.js` 的 F/G 段一致。
- **`env` 字段的键序也是契约**。JS 侧写的是 `Object.assign({...显式}, CREDS)`，Java 侧的
  `DeployRoutes.envCases()` 因此必须「显式键在前、凭据在后」，且凭据常量要用**有序 Map**
  ——`Map.of` 的迭代顺序未定义，会让整段逐字节比对随机失败（§7 #94 / #95）。
- **`env → GraphBuilderProperties` 的翻译表**（`DeployRoutes.properties`）把
  `application.yml` 里几十个 `${VAR:default}` 的默认值钉在了测试上；另有一条断言直接比
  「`new GraphBuilderProperties()` 的解析结果 == `nothing` 那组 env」，yml 改错默认值会立刻炸。

**G 段的路由沙箱**与 `dump-docparse.js` 同款：`workDir/routes/org-graph.js` 是复制品，
`tools` / `config` / `node_modules` 是 symlink；每个场景用 `withEnv(env, fn)` 临时替换
`process.env` 后调 `call(orgGraph, method, url, body)`。

**2C-1 刻意不覆盖的部分**（留给 2C-2）：`POST /deploy-graph`、`GET /deploy-preview`、
进度状态机（`DEPLOY_STEP_PLAN` / `initDeploySteps` / `applyTargetStep` / `runDeployJob`）、
两个图后端的实际写入、向量库、SSH 隧道。原因是它们的**生产调用方还没移植**，提前对拍
只能对到桩上。因此 `DeployProgressRegistry` 的语义（`latestFor` 的严格 `>`、并列保留先插入、
`startedAt` 缺失时的 `NaN` 行为、前缀隔离、返回同一对象引用）本轮用**非 golden 的行为测试**
钉住，2C-2 落地写路径时这组断言就是它的验收基准。

**2C-2 要用的 SSH 隧道口径**（三份 `tools/{neo4j,hugegraph,milvus}-ssh-tunnel.js` 已读全文，
文案逐字记录在这里，移植时不必再回读 Node 源码）。`readConfig()` 只有两条错误出口，
三个产品同型、只换前缀与产品名：

| 产品 | 缺 host | 缺认证 |
| --- | --- | --- |
| Neo4j | `未配置 NEO4J_DEPLOY_URL 或 NEO4J_SSH_HOST（Neo4j 连接地址二选一）` | `Neo4j SSH 隧道缺少认证配置（NEO4J_SSH_PASSWORD 或 NEO4J_SSH_KEY_FILE）` |
| HugeGraph | `未配置 HUGEGRAPH_DEPLOY_URL 或 HUGEGRAPH_SSH_HOST（HugeGraph 连接地址二选一）` | `HugeGraph SSH 隧道缺少认证配置（HUGEGRAPH_SSH_PASSWORD 或 HUGEGRAPH_SSH_KEY_FILE）` |
| Milvus | `未配置 MILVUS_URL 或 MILVUS_SSH_HOST（Milvus 连接地址二选一）` | `Milvus SSH 隧道缺少认证配置（MILVUS_SSH_PASSWORD 或 MILVUS_SSH_KEY_FILE）` |

两者都是裸 `throw new Error(...)`（无 `code`），经路由的统一 catch 后 HTTP 面是
`500 + ORG_GRAPH_ERROR + 原始文案`——与 `ReviewStore` 的入参守卫同一类（§7 #60），
Java 侧要抛 `IllegalStateException` 而**不是**带 code 的 `GraphBuilderException`。
默认值口径：`port = Number(env) || 22`、`username = env || 'root'`、
`forwardHost = env || '127.0.0.1'`、`listenPort` / `forwardPort` 各自 `Number(env) || 默认`
（17687/7687、18080/8080、19531/19530），`keyFile` 优先于 `password`。

`ensureRemoteTunnel()` 的四条分支（顺序不可换）：① 直连 URL 有 → **原样返回**，不建隧道；
② 单例已存在 → 返回 `bolt://127.0.0.1:<listenPort>`（HugeGraph / Milvus 同型换协议）；
③ `isPortOpen`（超时 **1500ms**）命中 → 复用已有隧道；④ 否则起 ssh2 `Client`
（`readyTimeout: 20000`、`keepaliveInterval: 15000`）+ `net.createServer`，每连接 `forwardOut`，
`EADDRINUSE` 视为「已有隧道」而不是错误。

> 2C-2 补路由面 golden 时的手法（已推导完，记在这里省得重来）：在
> `require('routes/org-graph.js')` **之前**往 `require.cache` 塞 `tools/graph-deployer.js` 的桩
> ——re-export 真的 `targetFromEnv` / `availableTargets` / `deployTargetsInfo`，只把 `deployGraph`
> 换成「按脚本发 `onProgress` 事件序列并 resolve 指定 result」的假实现；配
> `NEO4J_DEPLOY_URL=bolt://stub:7687` 让 `ensureRemoteTunnel()` 直接返回直连 URL、不碰 SSH；
> 归一化 `deployId`（`'deploy-'+Date.now().toString(36)+'-'+Math.random().toString(36).slice(2,6)`）
> 与 `startedAt` / `updatedAt` / `durationMs` / `at`。
> **部署写路径必须用一次性目录**（`--work-dir`）：它会往 `data/graphs/org/custom/<asset>/`
> 落审计记录，跑在真实仓库上会污染 `data/`。

### 3.11 向量库与语义向量化的 golden 怎么复算（批次 2C-2a）

`parity/dump-vectorstore.js`（1407 行）覆盖 `tools/vector-store/*` 与 `tools/embedding-service.js`
两个模块族，一次跑出**一份** core golden（这批没有路由面端点，所以没有 `--routes-out`）：

```bash
node parity/dump-vectorstore.js --node-repo=/lqh/code/graph-builder --work-dir=/tmp/gb-vectorstore \
  --out=/tmp/vectorstore/golden.json \
  --core-out=graph-builder-core/src/test/resources/parity/vectorstore-golden.json
# 产出：milvusNormalize 51 / milvusSchema 14 / milvusEntity 28 / milvusClient 35 /
#       milvusPaging 14 / milvusStore 57 / contract 20 / embeddingPure 66 / embeddingFlow 43  = 328
# 已实测可复现：连续两次重跑 md5 相同 = bb14a8ab54fd8dda9dbfad55698bcbc2（379KB）
# golden 里另存了一份 caseCounts，Java 侧的覆盖守卫直接读它
```

九段与 Java 测试类的对应关系（**段号是 dump 脚本里的注释字母，不是 golden 的键名**）：

| 段 | golden 键 | 用例 | Java 测试类 | 覆盖内容 |
| --- | --- | --- | --- | --- |
| A | `milvusNormalize` | 51 | `core/vector/MilvusClientTest` | `normalizeCount` / `normalizeHits` / `normalizeIds` 等归一化口径（含「JS 数组也是 object」「`Number(null)===0` 但 `Number(undefined)===NaN`」两个陷阱） |
| B | `milvusSchema` | 14 | `core/vector/MilvusClientTest` | collection schema / index 参数装配、`hasCollection` / `createCollection` / `loadCollection` 的请求体 |
| C | `milvusEntity` | 28 | `core/vector/MilvusStoreTest` | 实体行的字段装配（pk / `graph_id` partition key / 标量字段 / 向量），`describePayload` 逐键比对 |
| D | `milvusClient` | 35 | `core/vector/MilvusClientTest` | `ensureLoaded` 的 `loadState` 轮询（靠假时钟 `AtomicLong.getAndIncrement` 推进）、HTTP 错误码 → `RemoteServiceException` 的 code/message/status/path/body |
| E | `milvusPaging` | 14 | `core/vector/MilvusClientTest` | query / search 的 offset-limit 分页游标与「取满即停」的边界 |
| F | `milvusStore` | 57 | `core/vector/MilvusStoreTest` | `ensure` / `upsert` / `count` / `pruneStale` / `listPks` / `sample` / `search` 全契约面，含 408 批大小减半（`{downshift:n}`）、`deadline` 可重试判定、halving floor 重抛、非可重试错误立即 rethrow |
| G | `contract` | 20 | `core/vector/VectorStoresTest` | `providerOf` / `validateStore` / `registerVectorStore` / `resolveVectorStore` / `listVectorStores` 的错误码与文案（`INVALID_VECTOR_STORE` / `UNKNOWN_VECTOR_STORE`） |
| H | `embeddingPure` | 66 | `core/embedding/EmbeddingRoutesTest` | `EmbeddingRoutes` 的环境变量 → 路由解析（qwen / siliconflow / maas）、`splitEmbeddingEndpoint`、`endpointUrl`、缓存键与 sha256 指纹 |
| I | `embeddingFlow` | 43 | `core/embedding/EmbeddingServiceTest` | `embedTexts` 的端到端流：磁盘缓存命中/回填、批处理、并发上限 2、进度事件序列、`flushDiskCache` 落盘内容 |

固定时钟与确定性三件套沿用 `dump-deploy.js` 的做法（`global.Date` / `Math.random` /
`crypto.randomBytes` 必须在 `require` 任何 `tools/*` **之前**装好）。凭据一律用假值常量
（`golden-qwen-key` / `golden-siliconflow-key` / `golden-maas-key` / `golden-milvus-token`），
Java 侧同名常量在 `VectorStoreGolden` 与 `EmbeddingGolden` 里。

**I 段的载荷键序是固定契约**：`{progress, stats, calls, cacheFile, error|result}`。
`stats` 为空对象时写 `null`；快照必须**取完才** `shutdown()`（等价 Node 的
`drainEmbeddingModules()`），再删临时缓存目录。

**Java 侧的覆盖守卫**（本批新增，比 `assertSectionSize` 更强）：`VectorStoreGolden.markCovered(section,name)`
在每个用例被消费时打点，各测试类在 `@AfterAll` 调 `assertSectionCovered(...)`——golden 里
只要有用例没被任何测试方法消费，测试就红。这堵住了「golden 有 57 条、测试只写了 40 条却全绿」
这类静默漏测（`assertSectionSize` 只能证明表本身齐，不能证明每条都被跑过）。

#### 3.11.1 三个沙箱坑（dump 脚本本身的，记下来省得重来）

1. **`capture(fn)` 必须返回延迟 thunk**。早期版本直接调用 `fn()` 收集结果，于是 monkey-patch
   （假的 `global.fetch` / `http.request`）在前一个用例还没卸掉时就装上了下一个 → 段间串台，
   表现为「A 段的用例出现在 D 段的输出里」。改成 `cases.push({name, run: () => fn()})`，
   全部收集完再逐个 `run()`，并在每个 `run()` 前后各装卸一次补丁。
2. **`installHttpFake` 的 `record` 必须带 `body: payload`**。漏了这一个键，`calls` 段就只有
   `{url, method, headers}`，于是所有「请求体装配」类断言**静默变成空比对**（对拍通过但什么都没证明）。
   Java 侧的 `FakeTransport.callsJson()` 与之逐键对齐：`{url, method, headers, body}`；
   `storeCallsJson()` 再降一层，取 `{path: url.split('/vectordb/')[1], body: JSON.parse(body)}`。
3. **验证沙箱禁止一切 socket 操作**（`bind` 与 `connect` 都返回 `Operation not permitted`），
   所以**任何测试都起不了本地监听端口**。这条不影响 A–I 九段（向量库与 embedding 的 golden
   全部由注入的 `FakeTransport` 驱动，压根不碰网络），但影响 `server` 侧的
   `JdkHttpTransport`——它是本批唯一真的调 JDK HTTP 客户端的类。处理办法是把「不开 socket
   也能验」的三处口径拆成**包可见静态助手**（`toHttpRequest` / `readCapped` / `failure` /
   `restricted`）直接单测：restricted header 过滤（`HttpEmbeddingClient` 显式写
   `Content-Length`，JDK 会拒绝）、响应体上限（超限文案必须是 Node 的 `响应过大`）、
   `abort` 位映射（超时/中断 → true，`IOException` → false）。`exchange` 的失败出口用
   「连 `127.0.0.1:1`」覆盖——沙箱里是 `Operation not permitted`，宿主环境里是 connection
   refused，两者都是 `IOException` → `abort=false`，断言不含环境相关文案。**这条纪律对
   2C-2c 的 SSH 隧道同样适用**：`isPortOpen` 必须做成可注入的接缝，否则隧道逻辑一行都测不了。
4. **embedding 的 2s 落盘定时器会跨用例醒来**。`EmbeddingService` 的磁盘缓存是「攒批 + 定时 flush」，
   Node 侧那个 `setTimeout` 不 `unref`，于是它会在**下一个** flow 用例执行中途醒过来，把上一个
   用例的缓存写进当前用例的临时目录 → `cacheFile` 与 `cacheKeys` 随机不一致。修法是每个 flow
   前后都调一次 `drainEmbeddingModules()`（等价于把定时器排空），Java 侧对应
   `FlowContext.shutdown()` **必须在快照之后**调用。

> **一个刻意偏离**：I 段的 `embedTexts:batching`(12) 与 `embedTexts:threeGroups`(25) 两条用例
> 文本数 > `batchSize`(10)，Node 靠事件循环把两个 `http.request` **同步入队**，于是 `calls` 恒为组序；
> Java 的 `runPair` 是真两线程并发，**两个请求的 calls 顺序不保证**。这两条走
> `EmbeddingGolden.flowConcurrent`——两侧 `calls` 各自 `Json.canonicalize` 排序后再比对，
> `progress` 仍严格按组序比对（进度顺序两侧确实一致）。这是事件循环的副产物，不是契约，
> 已登记在 `01-module-mapping.md` §6。


### 3.12 图后端（HugeGraph 客户端 / schema / 后端主体、Neo4j 常量层与写入主体、后端契约）的 golden 怎么复算（批次 2C-2b-1 + 2C-2b-2a + 2C-2b-2b）

`parity/dump-graphbackend.js`（**2549** 行）覆盖 `tools/graph-backend/` 下的四个模块：
`hugegraph-client.js`（601）、`hugegraph-schema.js`（414）、`hugegraph-backend.js`（679）
与 `contract.js`（79），外加 `neo4j-backend.js`（922）的**常量层、纯函数与写入主体**。
这三批**不碰网络也不落盘**：HugeGraph 侧全部靠注入 `fetchImpl`，Neo4j 侧靠替换
`require.cache` 里的 `neo4j-driver`（假 driver，见下），所以没有 `--work-dir` 参数。

```bash
node parity/dump-graphbackend.js --node-repo=/lqh/code/graph-builder \
  --out=/tmp/graphbackend/golden.json \
  --core-out=graph-builder-core/src/test/resources/parity/graphbackend-golden.json
# 产出：hgClientConfig 24 / hgRequest 76 / hgGremlinScripts 23 / hgBatch 49 /
#       hgSchemaStatic 29 / hgSchemaFlow 24 / hgDeploy 27 / neo4jStatic 6 /
#       neo4jDeploy 42 / backendContract 5  = 305
# 已实测可复现：连续两次重跑 md5 相同 = 61f7b596b6d0dd84b49612ae805c5671
# （1110680 字节 / 1.06MB，约 6s）
# golden 里另存了一份 caseCounts，Java 侧的覆盖守卫直接读它
```

九段与 Java 测试类的对应关系（**段号是 dump 脚本里的注释字母，不是 golden 的键名**）：

| 段 | golden 键 | 用例 | Java 测试类 | 覆盖内容 |
| --- | --- | --- | --- | --- |
| A | `hgClientConfig` | 24 | `core/backend/HugeGraphClientConfigTest` | `createHugeGraphClient` 的配置推导：`url` 剥尾斜杠、`basePath` / `aliases` 拼装、`maxBatch` 夹取、`retries` 的 `Number.isFinite` 口径、`Authorization` 头派生，以及 `HUGEGRAPH_NOT_CONFIGURED` / `FETCH_UNAVAILABLE` 两条构造期错误 |
| B | `hgRequest` | 76 | `core/backend/HugeGraphClientTest` | `request` 的错误码矩阵（`HG_HTTP_<s>` / `HG_RETRYABLE` / `HG_TIMEOUT` / `HG_NETWORK_ERROR` / `HG_UNKNOWN`）与重试额度、`gremlin` 的两条 `HG_GREMLIN_ERROR` 出口、schema CRUD 的 `taskId` 提取规则、`getTask` / `waitTask` / `waitAnyTask` 的五条出口；末尾 4 条直打模块级导出的纯函数（`extractTaskId` / `isRetryableStatus` / `quote` / `MAX_BATCH`） |
| C | `hgGremlinScripts` | 23 | `core/backend/HugeGraphClientTest` | 计数与取值族的**逐字 Gremlin 脚本**：`quote()` 的 JSON 转义（标签里带引号 / 反斜杠 / 中文时脚本不能破）、`graphId` 为 falsy 时 `.has('graph_id', …)` 整段消失、`Number(data[0]) \|\| 0` 的六种归一化 |
| D | `hgBatch` | 49 | `core/backend/HugeGraphClientTest` | `batchVertices` / `batchEdges` / `writeEdgeOne` / `writeVertices` / `writeEdges` 的分片与失败上下文（`batchIndex` / `batchFrom` / `batchSize`）、`readVertices` / `readEdges` 的 `orderBy` 与 falsy 过滤、`dropVertices` 的两条防御性出口（`HG_DROP_STALLED` / `HG_DROP_INCOMPLETE`）、`dropVerticesByIds` 的「顶点 id 走 `hasId`、业务键走 `biz_id`/`func_id`」双口径 |
| E | `hgSchemaStatic` | 29 | `core/backend/HugeGraphSchemaTest` | 常量逐字对拍（37 个 `PROPERTY_KEYS` / 3 个 `VERTEX_LABELS` / 5 个 `EDGE_LABELS` / 9 个 `INDEX_LABELS` / `SCHEMA`）+ `planSchema` 的三桶划分与 14 种 `SCHEMA_MISMATCH` + `validateExisting` / `appendable{Vertex,Edge}Label` |
| F | `hgSchemaFlow` | 24 | `core/backend/HugeGraphSchemaTest` | `ensureSchema`（dryRun 与实跑、already-exists 归 reuse、append 演进、三条失败出口）、`inspectGraph`、`resetGraph` 的四条出口与三种 mode |
| G | `backendContract` | 5 | `core/backend/GraphBackendsTest` | `backendIdOf`（10 种 target 形态）/ `validateBackend`（两级校验 8 例）/ **注册表生命周期**（19 步顺序语义：自定义遮蔽内建 id、`listBackends` 去重、`unregister` 会 trim、四条错误出口）/ 两个内建后端的形状 / `REQUIRED_METHODS`。2C-2b-1 曾 `defer` 这一段，**2C-2b-2a 已撤销** |
| H | `hgDeploy` | 27 | `core/backend/HugeGraphBackendTest` | HugeGraph 后端主体：`constants` + 5 条 `clientForTarget`（缺 url / 显式字段 / env 回落 / 注入透传 / `uri` 兜底）、5 条 `buildRows*`（只导树 / 带向量与场景元数据 / `storeEmbedding` / 只给 graphId / 同 `sceneId` 去重）、`collectCounts`（九条计数脚本的顺序）、15 条 `deployDocument`（7 条错误出口 + 7 条**闭合成功** + 1 条写失败） |
| I | `neo4jStatic` | 6 | `core/backend/Neo4jBackendTest` | Neo4j 常量层：导出面快照（21 项）、11 条 Cypher **逐字节**、`RELATION_LABELS` 白名单、`relationCypherForType`（6 例，4 条报「未知关系类型」）、`treeCypherForType`（10 例，6 条报「非法节点类型」）、后端形状 |
| **I-2** | **`neo4jDeploy`** | **42** | **`core/backend/Neo4jBackendDeployTest`** | **Neo4j 写入主体**：`preClean` 6 例（首批删净 / 多轮 / 自定义批大小 / 批大小回落 2000 / 超安全轮次上限 / 批内失败先回滚）、索引族 7 例（`ensureIdIndex` 建与复用与失败两态、`waitIndexOnline` 缺失与 120 轮超时、`findVectorIndex` 命中与未命中）、`readGraphState` 4 例（形状 / 空库 / 重试后成功 / 致命错误不重试）、`deployDocument` **25 例**（happy、`clean:false`、无 `prebuilt.tree`、`batch=1` 与 `batch` 回落、id 索引与向量索引复用、一致性自检失败、闭合不过、批量写失败回滚、缺 `prebuilt`、三个 step 全关、只导向量、只导树、场景元数据 5 例（含未纳管字段告警与严格模式）、增量 4 例（有漂移 / 无漂移 / 混合键 / 有 mode 无 diff）） |

**载荷形状三种，键序即契约**：A/B/C 段是 `{result|error, calls}`（`calls` 是
`{url, method, headers, body}` 明细数组，body 是**请求体原文字符串**）；D 段是
`{result|error, progress, calls}`，`progress` 是 `[[done, total, batches], …]`，
`calls` 降成紧凑形状 `{url, method, size, body}`（**数组超过 4 行时 body 置 null**——
500 行 × 3 批会把 golden 撑到几 MB，而"发了多少行"已经足以钉住分片行为）；
F 段是 `{result|error, progress, calls}`，但 `progress` 是**事件对象数组**、
`calls` 是**调用次数（数字）**（一次全量 `ensureSchema` 要发 47 个请求，明细同样撑爆 golden，
而次数足以证明「reuse 不发请求、只有 indexlabels 等 Task」）；
H 段的非 deploy 用例仍是 `{result|error}`，deploy 用例则是最宽的一种
`{result|error, progress, calls, storeCalls, vertices, edges}`——`calls` 是**归一化**后的
（`/gremlin` 只留 `{path, script}`、批量写只留 `{path, method, size}`、其余 `{path, method}`），
`storeCalls` 是外置向量库的调用序列（`ensure` / `sample` / `upsert` / `pruneStale` / `count`，
没有 store 时是 `null`），`vertices` / `edges` 是模拟器里**真实存下来的**条数；
I 段是纯 `{result}`，没有 calls（不比传输层）；
**I-2 段是最宽的一种** `{result|error (+errorSummary), progress, cyphers, calls, opens, counters,
sleeps, ticks}`——`calls[i]` 是 `{c, tx, params}`（`c` 为 Cypher 原文、`tx` 为该语句是否在
显式事务里、`params` 为参数对象或 `null`），`cyphers` 是去重后的语句清单，
`opens[i]` 是 `{uri, user, mode}`（`mode` 为 `"WRITE"` 或 `null`），
`counters` 是 `{drivers, sessions, writeSessions, closedSessions, closedDrivers, tx, committed,
rolledBack}` 七项生命周期计数，`sleeps` 是记录型 sleeper 收下的延时序列，
`ticks` 是语句条数（== `summary.durationMs`）。

**事件时钟（这批最关键的设计）**：`Date.now()` **不自增**，而是由 `recordingFetch` 在每次
出站请求时把 `clockTicks += 1`（+1ms）。于是 `waitTask` 的轮询次数、`HG_TASK_TIMEOUT` 的
触发点、以及 2C-2b-2 里 `summary.durationMs` 全都等于「期间发生了多少次 HTTP 调用」，
与 Node 内部有没有偷偷调 `Date.now()` 无关 → 重跑必然逐字节相同。自增式时钟做不到这点：
一次 stray 调用就会让 `waitTaskTimeout` 的 calls 条数差 1（`dump-vectorstore.js` 的
`ensureLoaded` 用自增时钟是因为 Milvus 那边没有「按时间判轮次」的逻辑）。
`CLOCK_BASE = 1700000000000`、`CLOCK_STEP = 1`。**不 patch `setTimeout`**——真实 sleep 保留，
靠「`retries:0` + `intervalMs:1` + 轮次 ≤ 3」把总耗时压到 5s。
Java 侧的 `GraphBackendGolden.EventClock` 必须**同时**交给 `FakeTransport`（在 `exchange` 里 tick）
与 `HugeGraphClient.Options.clock`：两者不同源，轮次就会差。

**F 段需要一个假 HugeGraph 服务端**：schema 的读（GET 列表）与写（POST 建 / PUT 追加 /
DELETE 删）**共用同一条 URL**，只靠 method 区分，所以不能复用 `GraphBackendGolden.router`
（它只看 URL 片段）。dump 脚本里是 `schemaServer(config)`，Java 侧在
`HugeGraphSchemaTest.schemaServer` 逐条照抄：按 `method + path` 分派，`/gremlin` 按脚本里的
`hasLabel("X")` 取 `counts` 队列（值既可是定值也可是**值队列**——`resetDataMode` 需要
「巡检读到 2 → drop 初值 2 → 轮后重数 0」三值），`/tasks/<id>` 回 `taskBody`。

**H 段需要一个内存版 HugeGraph**（`hgSimulator`）：`deployDocument` 的最后一步是闭合校验——
它把「期望值」与「从库里读回的实际值」逐项比对。若假服务端只回固定数字，就得手调十几个魔数
才能让 expected 与 actual 对上，而魔数一旦与行构建口径漂移，golden 就只剩「忠实记录一次失败」
的价值。模拟器把顶点与边**真的存下来**，计数 / ids / values / elementMap 全部由
「实际写入了什么」算出，于是 7 条成功路径能真的闭合（`closure.ok=true`）。
它有**三条口径必须照抄真实 HugeGraph**，写错任何一条都会让闭合假失败：

1. gremlin 的 `.count()` 必须回**数组** `[N]`——真实响应是 `{result:{data:[N]}}`，
   客户端读的是 `Number(data[0])`，回裸数字会让所有计数变 0；
2. `hasLabel` 的引号**两种都要认**：客户端 `quote()` 出双引号，而 backend 里 `childIds`
   那条脚本硬编码单引号（`hasLabel('FunctionNode')`），只认一种会漏掉孤儿检测；
3. `/graph/edges/batch` 对已存在的 `(label, outV, inV)` 是**幂等跳过且不覆盖属性**
   ——这正是 `replaceEdgeWithProps` 必须先 drop 再单条写的原因（单条 `/graph/edges`
   才是 upsert 覆盖属性）。模拟器若按 upsert 实现，增量重跑会把边数算错。

`schemaMode:'full'` 让 GET `/schema/<kind>` 回全量常量（全部 reuse），`'empty'` 回 `[]`
（全部 create，且 `indexlabels` 的 POST 回 `[12345]` 以触发 Task 等待）；
`writeFail:{status, body}` 驱动批量写失败。`deployIncremental` 另需 `config.before` 预热：
先全量铺一次库，增量部署才建立在「库里已有未变数据」之上。
Java 侧的 `HugeGraphBackendTest.HgSimulator` 逐条照抄，包括上面那三条。

**I-2 段的假 driver（这批最关键的设计）**：接缝定在 `Neo4jDriver` 而**不是** HTTP——
Node 走真 Bolt driver、Java 按 §2.2 走 HTTP tx，传输层（错误码 / 重试 / 事务语义）注定对不上；
能逐字对拍的是**语句序列**。Node 侧替换 `require.cache` 里的 `neo4j-driver`，
Java 侧注入 `Neo4jDriver.Factory`，两边的假实现（JS 的 `installFakeNeo4jDriver` ↔
Java 的 `Neo4jBackendDeployTest.FakeNeo4j`）都只做三件事：记录调用、按脚本回响应、
统计 session / tx 生命周期。四条口径必须两侧一致，写错任何一条都对不上：

1. **语句先归类，每类一个响应队列**。`classOf(cypher)` 把语句归成约 14 类
   （`preClean` / `count` / `ref` / `page` / `showNamed` / `showVector` / `createIndex` /
   `write` / `sample` …），队列**耗尽后回该类的中性默认值**（count→0、ref→`{empty:0,missing:0}`、
   页→空页、索引→空列表），因此分页与轮询循环**一定会终止**；
2. **计数队列由 `closure.buildExpectedClosure` 的产物反推**，不是手调魔数——
   魔数一旦与行构建口径漂移，golden 就只剩「忠实记录一次失败」的价值（同 H 段模拟器的理由）；
3. **退避与轮询用记录型 sleeper**。`waitIndexOnline` 的 2s × 120 轮与 `readPaged` 的
   `1500 × (attempt+1)` 都是硬编码的，真等会让「120 轮超时」那条跑 240s。
   两侧都把延时序列记进 `sleeps` 一起对拍——**比真等更强**，连退避曲线都钉住了；
4. **事件时钟 = 每执行一条语句 +1 tick**，于是 `summary.durationMs` 恒等于本次部署发出的
   语句条数（`ticks`）。这与 A–H 段「每次出站 HTTP +1ms」是同一套思路的另一个落点。
   `deployFullHappy` 因此是 42 calls / `tx=7` / `durationMs=42`，`waitIndexTimeout` 是
   120 calls + 120×2000 的 sleeps。

语义向量端点在两侧都被隔离罩挡住（Node 把 `http(s).request` 换成同步抛错、Java 用
`new EmbeddingService(null, Map.of(), 抛错 client, null)`），于是「模型一致性自检」稳定走
catch 分支、`summary` 里**没有** `embeddingConsistency` 键；成功路径另有一条**非 golden**
单测（`embeddingConsistencySuccess`）覆盖。夹具（文档 / 已嵌入素材 / 模板 / `prebuilt`）
在两侧各自重建，**入参不进 golden**：golden 只记可观察产物。

**`defer(section, reason, names...)`（覆盖守卫配套件）**：显式登记「这一轮不移植、
留待后续子批次」的用例。登记后 `assertSectionCovered` 不再报它缺失，但会校验名字在 golden 里
**真实存在**（写错名字照样红）。这比「悄悄少写一个 `assertCase`」强：漏项是可见的、有归期的。
2C-2b-1 曾用它把 G 段 5 条延期，**2C-2b-2a 已随 `GraphBackends` 落地而撤销**——
现在 `graphbackend-golden.json` 的九段 **305** 条**全部有 `assertCase`**，没有 defer 项
（全仓的 `defer` 调用点已清零，`defer` 机制本身保留在 `GraphBackendGolden` /
`DeployerGolden` / `DeployerRoutes` 里备用）。
（`defer` 与 `assertSectionCovered` 的覆盖状态是**跨类共享的静态 Map**，因此
「谁 `markCovered` 都行，但必须恰好有一个类在 `@AfterAll` 里断言」；JUnit 不保证类间顺序，
G 段的守卫已从 `HugeGraphSchemaTest` 迁到 `GraphBackendsTest`。）

### 3.13 SSH 隧道、部署编排与两个写端点的 golden 怎么复算（批次 2C-2c）

`parity/dump-deployer.js`（1293 行）覆盖编排层与写路径，一次跑出**两份**子集
（`--core-out` / `--server-out`），与 `dump-deploy.js` 同款分工：

```bash
node parity/dump-deployer.js --node-repo=/lqh/code/graph-builder --work-dir=/tmp/gb-deployer \
  --core-out=graph-builder-core/src/test/resources/parity/deployer-golden.json \
  --server-out=graph-builder-server/src/test/resources/parity/deployer-routes-golden.json
# core   子集：resolve 15 / orchestrate 44                        （59 例，229KB，md5 507df6c8…ed4c）
# server 子集：tunnels 3 / steps 8 / routes 43 / baseline 4       （58 例，135KB，md5 c4d99bb6…af39）
# 已实测可复现：重跑后与提交的两份 golden 逐字节相同（md5 一致）
```

六段的分工与「谁真跑、谁被换掉」：

| 段 | 被测对象 | 真跑的部分 | 被换掉的部分 |
| --- | --- | --- | --- |
| A `tunnels` | 三份 `*-ssh-tunnel.js` | `readConfig` / `directUrl` / `ensure*` 的七步状态机与单例复用 | `net` 与 `ssh2` 两个模块（`require.cache` 代理），日志记成 `net[]` / `ssh[]` |
| B `resolve` | `graph-deployer.resolveDeployDocument` | 全部（纯函数 + 读一次性 DATA_DIR 夹具） | 无 |
| C `orchestrate` | `graph-deployer.deployGraph` | 事件序列、结果聚合、失败汇总 | 图后端 / 向量库（`contract.register*` 注入假实现）+ embedder |
| D `steps` | 路由的进度状态机 + `runDeployJob` | `DEPLOY_STEP_PLAN` / `initDeploySteps` / `applyTargetStep` / 审计与 `deployedVersions` 落盘 | **整个 `deployGraph`**（换成脚本化事件流） |
| E `routes` | `POST /deploy-graph` + `GET /deploy-preview` | 校验链、隧道、基线回读、真编排、落盘 | 图后端 / 向量库 / embedder / `hugegraph-client` / `neo4j-backend.readGraphState` |
| F `baseline` | `readServerBaseline` | 四次 Gremlin 的参数与顺序、基线还原、diff 计算 | `hugegraph-client`（假 client 按脚本回行） |

D 段与 E 段刻意**互补**：D 把编排换成脚本、只测「事件 → 进度树」；E 跑真编排、只把最外层
「写库」换成假实现。两段合起来才覆盖写路径，任何一段单独都会漏。

**确定性三件套**（`Date` / `Math.random` / `crypto.randomBytes`）与 `dump-deploy.js` 一致，
必须在 require 任何 `tools/*` 之前装好。本批对时钟的依赖比前几批更深：

- `deployId` = `deploy-<Date.now().toString(36)>-<Math.random().toString(36).slice(2,6)>`，
  固定时钟 `1794129011123` + 固定随机 `0.5` ⇒ 恒为 **`deploy-mw7m38vn-i`**
  （`0.5.toString(36) === "0.i"`，`slice(2,6)` 只剩一个字符——这个巧合值得记下来，
  否则看到单字符后缀会以为是 bug）
- `runDeployJob` 的 `startedAt` / `updatedAt` / `durationMs` 全部走 `Date.now()`
- 审计的 `at` 也走 `Date.now()`

**沙箱纪律**：本机禁一切 socket（`bind` / `connect` 都是 EPERM）。因此所有需要真建隧道、
真连图库的分支都不进 golden——A 段的隧道只覆盖「直连 URL 原样返回」与「`readConfig` 抛错」
两个无 socket 出口，加上「`listen` 失败视为已有隧道」这条回落（假 `net.createServer` 恒
`EADDRINUSE`）。Java 侧同口径：`SshTunnelTransport` 是 SPI 边界，对拍只到边界为止，
**SSHD 传输层本身不做运行时对拍**（真正连库连隧道的验收放到宿主环境冒烟）。

**四条必须照抄的 JS 语义**（写错任何一条，Java 侧怎么改都对不上）：

1. **`Promise.all` 是「先全部发起，再等结果」**。`readServerBaseline` 的四个读请求写在数组
   字面量里，在 `Promise.all` 之前就全部发出了，所以**即便第一个就失败，四次调用也已经打到
   服务器上**。Java 没有可借的并发语义，改成「按源码顺序依次全部发起、记住第一个失败、
   最后再抛」（§7 #121）。
2. **`undefined` 的键会被 `JSON.stringify` 整个丢掉**。`createHugeGraphClient` 的六个入参里
   只有 `url` 没有 `|| ''` 兜底，环境变量没配时它是 `undefined`，golden 里那条记录
   **没有 `url` 键**（而不是 `"url":null`、也不是 `"url":""`，§7 #122）。
3. **`audit.at` 走的是不可注入的 `Timestamps.now()`**。Java 侧只有编排器的时钟能注入，
   审计时间戳拿不到，因此 `manifestAfter()` 必须**按注入时钟把 `at` 复原**之后才能逐字节
   比对（§7 #123）。
4. **`hasDebug` 在 golden 里结构性恒为 `false`**。Node 把 debug 钩子挂在 `new Client({debug})`
   上，而假 `ssh2` 只记录 `connect(cfg)` 的入参，因此这一项永远照不到真值。Java 侧的假
   transport 照抄同一口径，另用一条**非 golden** 单测
   （`SshTunnelsTest.debugFlagIsStrictStringEquality`）钉住 `=== 'true'` 的严格相等
   （`"yes"` / `"TRUE"` 都不算开；另两个通道 Node 侧根本没有这个开关，§7 #124）。

**延期用例已清零**：E 段的 `previewRemoteBaselineOk_DEFERRED_2C2b2b` 曾要 Node 的
`neo4j-backend.readGraphState` 真读出基线并算出 diff，而当时 Java 侧那个方法还没移植，
于是用 `defer("routes", …)` 登记（名字写错照样红）；批次 2C-2b-2b 落地后**已撤销并真跑通**，
E 段 43 条全跑。**键名里的 `_DEFERRED_2C2b2b` 后缀沿用不改**——改名会动 golden 字节与 md5，
只在 `DeployRoutesEndpointTest.NEO4J_BASELINE_OK` 的注释里说明它是历史痕迹（§7 #120）。
同段的 `previewRemoteBaselineFails`（读失败）与 `previewRemoteBaselineEmpty`（读到空）两条
golden **响应逐字节相同**，这条事实本身仍然有价值：它证明「读失败」与「读到空」在路由面上
可观察等价，因此 `readGraphState` 抛错**不需要**在 `ServerBaselineReader` 里兜。

**E 段的逐用例状态表是累积的**：dump 脚本用 `hgClientScript` / `backendScript` /
`neoStateScript` 三个模块级变量，用例之间**不复位**，只在特定位置重新赋值。Java 侧必须
把它翻译成一张显式的「用例 → 状态」表（`DeployRoutesEndpointTest.SETUPS`），
照抄顺序而不去猜——`deployBackendFails` 就同时继承了上一条的
「基线抛 `Gremlin 查询失败`」与自己新设的「后端抛 `闭合校验失败`」。

**`raceCase` 的两个用例**（`deployVersionFileMissing` / `previewVersionFileMissing`）需要
「校准之后版本文件才消失」这个竞态：`reconcileManifests()` 在模块加载时就会把缺文件的版本
剔掉，所以 `ORG_GRAPH_VERSION_FILE_MISSING`(500) 正常路径不可达。复现手法是
**先让 harness 构造完（含校准）、再手工把 `org-graph-v9` 塞回 manifest**。顺序反了就变成
404 `ORG_GRAPH_VERSION_NOT_FOUND`（那是隔壁 `*VersionDroppedByReconcile` 两条）。

Java 侧的对拍夹具是 `core/deploy/DeployerGolden`（B+C 段）与
`server/service/DeployerRoutes`（A+D+E+F 段），四个测试类各自持有**恰好一段** golden 的
覆盖守卫（同 §3.12 末尾的纪律）：

| 测试类 | golden 段 | 用例数 |
| --- | --- | --- |
| `core/deploy/GraphDeployerTest` | `resolve` + `orchestrate` | 15 + 44 |
| `server/service/SshTunnelsTest` | `tunnels` | 3 通道 × (8 `directUrl` + 11~13 `ensure` + 1 `singleton`) |
| `server/service/DeployProgressStateMachineTest` | `steps` | 8 |
| `server/service/DeployRoutesEndpointTest` | `routes` | 43（42 跑 + 1 延期） |
| `server/service/ServerBaselineReaderTest` | `baseline` | 4 |

### 3.14 离线模型适配层与 LLM 路由的 golden 怎么复算（批次 3A）

> 🗑 **本节已作废**：`offlinemodel-golden.json`、本节列出的十个对拍类与 `OfflineModelGolden`
> 夹具连同被测的 `core/llm/offline/` 一起删除（清单见 `01-module-mapping.md` 顶部那段），下面的复算命令
> 与表格**既不可执行、也无语料可对**。公网路由与 `callLLMJson` 报文那部分改由
> `RoutedLlmClientTest` / `LlmRoutesTest` / `JsUrlTest` 三个显式单测钉住。

```bash
cd graph-builder-java
node parity/dump-offlinemodel.js \
  --node-repo=/lqh/code/graph-builder \
  --work-dir=/tmp/gb-offlinemodel \
  --out=/tmp/om-a/golden.json
cp /tmp/om-a/golden.json \
   graph-builder-core/src/test/resources/parity/offlinemodel-golden.json
```

产物 **287 个用例**，md5 `667f28fa013e0fe1f9177d0b91a5e0fb`（已实测**两跑逐字节相同**）。
十段：

| 段 | 对应 Node | 用例数 | 钉什么 |
| --- | --- | --- | --- |
| A `paths` | `offline-model/path.js` | 36 | 迷你路径解析器：`a.b` / `a[0]` / `a["x"]` / 缺键 / 非对象；**非数字下标 `arr[x]` 返回数组本身**、`bracketWithoutKey` 返回整个数组 |
| B `errorKinds` | `offline-model/errors.js` | 19 | 五个错误码的 message 前缀、`statusCode`、`snippet` 的 200 字截断与省略号 |
| C `config` | `offline-model/config.js` | 33 | 内置文件 → `OFFLINE_MODEL_CONFIG` → `OFFLINE_MODEL_CONFIG_JSON` 三层合并、`normalize` 的派生键、`problems` 文案、文件缓存命中 |
| D `envelope` | `offline-model/envelope.js` | 33 | 外层双状态（`header.status` / `response[0].status`）、内层二次 JSON 解析、`codeid` 业务码、`traceId` 生成（19 位） |
| E `chat` | `offline-model/chat.js` | 53 | `normalizeMessages` / `buildInnerPayload` 键序 / `toCompletion` / `chatTransport` 不抛错 |
| F `embedding` | `offline-model/embedding.js` | 43 | `normalizeInput` / `buildParams` 键序 / **`parseVectors` 按 id 还原顺序** / OpenAI 形状输出 |
| G `transport` | `offline-model/transport.js` | 18 | 只重试 `HTTP_ERROR`、`attempt*200ms` 退避、`formBody` 跨重试逐字相同、限流不变量、`upstreamResponse` 形状 |
| H `routes` | `config/api-keys.js` | 19 | 17 条内置路由的**键序与缺省键**、自定义网关三项缺一即跳过、2 条离线伪路由 |
| I `llmClient` | `tools/llm-client.js` | 30 | `getLLMRoute` 四级优先级、请求体逐字节（含 `Content-Length`）、六个错误出口 |
| J `moduleSurface` | `offline-model/index.js` | 3 | 门面 13 个出口的名字与「都是 function」、public 模式惰性 |

**确定性三件套**：`Date.now()` 钉死在 `1794215411123`（`FIXED_NOW = 2026-11-09T09:10:11.123Z`）、
`Math.random` 换成 `Number((0.1 + (++counter % 7) * 0.01).toFixed(4))` 且**每个用例起跑前归零**
（于是 `newTraceId` 恒得 `1794215411123110000`，带前缀时是 `PFX-1794215411123110000`）、
`setTimeout` 换成记录型（退避时长进 golden 的 `sleeps` 序列，不真等）。
出站 HTTP 全部走替身：E/F/G 段用 `fakePoster(script)`（对应 Java 的
`OfflineModelGolden.RecordingTransport` + `Step` 脚本），I 段离线那条与全部公网那条用
`stubRequest(http|https, responder)` 桩掉 `http.request`（对应 Java 的 `llmCalls()` 投影）。

**擦除规则**（两侧同一套，见 `scrubText` / `OfflineModelGolden.scrub*`）：绝对路径与仓库根
擦成 `<repo>` / `<work>`；JSON 解析失败的原文擦成 `<json-parse>`（V8 与 Jackson 的文案不可能相同，
按**类型**归一而不是按文案）；文件系统的 errno 详情擦成 `<fs-detail>`；
**变体配置文件的自增序号**（`offline-model-case-N.json`）擦成固定名——N 取决于「本次运行第几次
写变体配置」，是生成器产物而不是契约（台账 #138）。

**日志一律不进 golden**（生成器用 `withWarnings` 把 `console.warn` / `console.error` /
`console.log` 全部静音）。按本仓约定日志走 JDK `System.Logger`、不算契约；
**有契约意义的告警必须以返回值暴露**（对照 `EmbeddingService.configWarning()`）。
因此 `MODEL_MODE` 非法值的 warn-once、配置无效的重复打印、embedding 顺序回落的 warn-once
都不对拍，只有 `debugSwitchDoesNotChangeResult`（chat / embedding 各一条）钉住
「开了 `OFFLINE_MODEL_DEBUG` 也不改变结果与调用次数」。

**Java 侧的十个对拍类各自持有恰好一段 golden 的覆盖守卫**（同 §3.12 / §3.13 末尾的纪律，
`assertSectionSize` + `assertSectionCovered` 双向：用例数既要与 golden 自带的 `caseCounts`
一致、也要与夹具里写死的 `CASE_COUNTS` 一致，且**每个**用例都必须被断言过）：

| 测试类 | golden 段 | 用例数 |
| --- | --- | --- |
| `core/llm/offline/OfflinePathsGoldenTest` | A `paths` | 36 |
| `core/llm/offline/OfflineModelErrorGoldenTest` | B `errorKinds` | 19 |
| `core/llm/offline/OfflineModelConfigGoldenTest` | C `config` | 33 |
| `core/llm/offline/OfflineEnvelopeGoldenTest` | D `envelope` | 33 |
| `core/llm/offline/OfflineChatGoldenTest` | E `chat` | 53 |
| `core/llm/offline/OfflineEmbeddingGoldenTest` | F `embedding` | 43 |
| `core/llm/offline/OfflineTransportGoldenTest` | G `transport` | 18 |
| `core/llm/offline/LlmRoutesGoldenTest` | H `routes` | 19 |
| `core/llm/RoutedLlmClientGoldenTest` | I `llmClient` | 30 |
| `core/llm/offline/OfflineModelSurfaceGoldenTest` | J `moduleSurface` | 3 |

夹具 `OfflineModelGolden`（865 行）另含两样别处没有的东西：

1. **`fixtures/offline-model.json`**：Node `config/offline-model.json` 的逐字节副本
   （2824 字节）。对拍测试**不再依赖 Node 仓库路径**——Node 侧改了内置配置而 Java 没跟上时，
   `OfflineModelConfigGoldenTest` 会直接红，而不是静默用旧默认值跑绿。
2. **限流的真线程夹具**：G 段的 `limiterRun(limit, taskCount, failFirst)` 必须让峰值并发
   真的顶到 limit，同时又要让 `completions` 与调度快慢无关。做法是**逐个放行入场**
   （等第 i 个任务拿到名额或排进公平队列，再提交第 i+1 个）+ **每任务一条完成闸**
   （按提交序开闸）。只用「睡 i 毫秒」做 stagger 实测约四分之一概率翻序，
   只用「入场就开闸」则会让后提交的任务先抢到名额从而死锁（台账 #143）。

### 3.15 离线配置三级来源与 `/healthz` 出口的**装配自检**（批次 3A-2，非 golden）

> 🗑 **本节同样作废**：三级配置来源（`OfflineConfigStore` / `ClasspathOfflineConfigStore` /
> `config/offline-model.json`）与 `/healthz` 的 `models` 自检节点已随内网信封模块删除；
> `/healthz` 现**恒三键** `{ok, service, time}`，`ServerConfigurationWiringTest` 也改钉三键 +
> 公网 env 绑定 + `@ConditionalOnMissingBean` 覆盖。

`server/adapter/ClasspathOfflineConfigStoreTest`（10 例）+ `server/web/HealthControllerTest`（5 例）
+ `server/config/ServerConfigurationWiringTest`（3 例）。这一节与前面 14 节的性质**不同**：
它不是 golden 对拍，而是**装配层与出口层的非 golden 自检**，存在的理由写在台账 #144–#147 的收尾评注里
——`core` 的 287 例 golden 全绿，但那些用例一律**直接 `new`** `OfflineModelSettings`
（env / store / builtinPath 三个参数都由夹具给），于是「Spring 会把哪个 env 绑到哪个属性」
与「jar 里到底有没有那份资源」这两件事**没有任何一条用例经过**。

唯一一处真的取了 Node 实跑值的是 `describe()` 那条，期望值逐字抄自：

```bash
cd /lqh/code/graph-builder && MODEL_MODE=offline node -e \
  "console.log(JSON.stringify(require('./tools/offline-model/config.js').describe(),null,2))"
```

两侧的**唯一**差别是 `source`：Node 给绝对路径（`path.join(__dirname,'..','..')` 的产物），
Java 给属性里那个相对路径字符串本身——`readRawConfig()` 记的 `source` 是**传给 store 的路径**，
不是解析后的落点。这条没有进 `offlinemodel-golden.json`：它测的是**装配**而不是 `core` 的纯函数，
塞进去会动 golden 字节与 md5、还要改十段的双向守卫计数，代价与收益不匹配。

十条用例钉住的东西：

| # | 用例 | 钉住什么 |
| --- | --- | --- |
| 1 | `builtinPathFallsBackToJarResource` | 文件系统读不到内置路径时回落 classpath；缓存键是 `classpath:<资源名>:<字节数>`；**`endpoint.timeoutMs == 300000`** |
| 2 | `fileSystemWinsOverJarResource` | 第二级命中时**不看** classpath，委托方结果原样返回（`isSameAs`） |
| 3 | `explicitHostPathNeverFallsBack` | 宿主显式配的路径读不到 ⇒ **原样透传**文件系统那条错误，不回落（防静默分叉） |
| 4 | `missingJarResourcePropagatesFileError` | jar 里也没有该资源时仍透传文件系统文案（它才是宿主该去修的路径） |
| 5 | `corruptOrEmptyJarResourceReportsNodeStyleMessage` | 损坏资源给 `配置文件读取/解析失败：<资源名>（…）`、空资源给 `（内容为空）`——两个前缀与 Node 逐字一致 |
| 6 | `shippedResourceMatchesNodeBuiltinConfig` | 内置资源 2824 字节 + sha256 `16c252b0…74e9`（与 Node `config/offline-model.json` 逐字节相同）；且**不含凭证**（`UserToken` 空串、`headersFromEnv` 空对象） |
| 7 | `jarBuiltinConfigEnablesBothChannels` | **只配 `MODEL_MODE=offline`**：`isOfflineChat()` / `isOfflineEmbedding()` 都为真，`describe()` 与 Node 实跑逐字节相同 |
| 8 | `publicModeStaysInert` | 公网模式仍是死路径：`describe()` **没有 `problems` 键**、`source` 为空串 |
| 9 | `wiringUsesPropertyDrivenBuiltinPath` | Bean 装配面：`offlineConfigStore(properties)` 用属性里的内置路径构造；`offlineModel(…)` 出来的 `settings().debug()` 在 `offline-debug="0"` 时为**真**（JS 的「非空即真」口径，#146） |
| 10 | `ymlDefaultMatchesPropertyDefault` | `application.yml` 的 5 个离线绑定 + **12 个 `provider-keys` 键名**逐个断言（#145：漏一个键就是静默降级） |

第 1 条里的 `timeoutMs` 值得单独说：内置文件与 `OfflineModelConfig.DEFAULTS` 的**唯一**实质
差别就是它（300000 vs 120000，实测比对结论；另一个差别是无契约意义的 `$schema` 注释键）。
所以「读到 300000」是**第三级来源真的生效了**的唯一可观测证据——读成 120000 就意味着
回落没发生、只是 `DEFAULTS` 在兜底，而那种情况下 `config` 是 null、两条通道全禁用。

**反向验证已实测**：把 `graph-builder-server/src/main/resources/config/offline-model.json`
与 `target/classes/` 下的同名副本一起移走，10 条里立刻红 4 条（#1 / #6 / #7 / #9），
其中就包含「两条通道 enabled」那条。⚠ 只移源文件不移 `target/classes` 是**测不出来的**：
`maven-resources-plugin` 不会删陈旧副本，classpath 上仍然找得到。

#### `/healthz` 的三种形状（`HealthControllerTest`，5 例）

对应 `server.js:80-84`：

```js
const health = { ok: true, service: 'graph-builder', time: new Date().toISOString() };
if (offlineModel.isOfflineMode()) health.models = offlineModel.describe();
```

| # | 用例 | 期望形状 |
| --- | --- | --- |
| 1 | `publicModeHasExactlyThreeKeys` | `{ok, service, time}` 三键，**没有** `models`；且不套 `{success,data}` 包装 |
| 2 | `invalidModeFallsBackToPublicShape` | `MODEL_MODE=offlin`（拼错）→ 仍三键。`mode()` 把非法值按 public 处理，探针不该因此看到一个半残的 `models` |
| 3 | `offlineModeAppendsModelsLast` | `{ok, service, time, models}`，`models` 键序 `{mode, source, problems, chat, embedding}`；`problems` 空、两条通道 `enabled:true`、`NZKA08` / `NZK101` / `dim 1024` |
| 4 | `offlineModeWithUnreadableConfigSurfacesProblems` | 仍四键，但 `problems` 恰一条、两条通道 `enabled:false` 且 `reason` 等于那条错误文案；不可用通道只有 `{enabled, reason}` **两键**（Node 的 `unavailableChannel` 形状，没有 `origin`/`pathname`/`model`/`txCode`）。这条是**反静默**断言 |
| 5 | `timeIsIso8601Utc` | `time` 匹配 `\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\.\d{3}Z`（Node 用 `new Date().toISOString()`） |

第 4 条的期望值取自 Node 实跑（`MODEL_MODE=offline OFFLINE_MODEL_CONFIG=/tmp/nope…`），
逐字对齐；两侧的差别只有括号里的底层细节（libuv 的 `ENOENT: …` vs `NoSuchFileException`），
与 §3.14 的归一化口径一致。

⚠ 这一节与前面 14 节的关键差别：**它测的是一个已交付端点的响应壳**。3A 主体把
`describe()` 接到了伪路由与 `NOT_CONFIGURED` 错误文案上，却漏了 `/healthz` 这个出口
（台账 #147），所以「配置读不到 ⇒ 两条通道全禁用」在健康检查里完全不可见。
端点响应壳的对拍此前一直靠 golden（`drive-endpoints.js` 那套），而 `/healthz` 不在
`routes/org-graph.js` 里、golden 语料**照不到它**——这类「不在路由表里的出口」必须单独写自检。

#### 整张 Bean 图的可解析性（`ServerConfigurationWiringTest`，2 例）

上面两节仍然是**手工 `new`** 出被测对象的。本仓所有测试都是这个套路（沙箱禁 socket，
起不了真服务），代价是「Bean 之间的依赖关系」这件事**没有任何用例经过**——
`HealthController` 改成构造注入 `OfflineModel` 之后，这个盲区立刻变成真实风险：
单测全绿，宿主一启动就 `UnsatisfiedDependencyException`。

补法是用 `ApplicationContextRunner` 把 `GraphBuilderServerConfiguration` **整体**拉起来。
两个要点：

- 它是**非 web** 上下文，一个端口都不绑，所以沙箱里能跑（与 §3.11 / §3.13 的同源纪律一致）；
- `@RestController` 在非 web 上下文里只是个普通 Bean，**照样会被构造**，
  所以控制器的构造注入也一并验到——这正是本测试的主要目的。

| # | 用例 | 钉住什么 |
| --- | --- | --- |
| 1 | `contextLoadsWithDefaults` | 默认属性下 `hasNotFailed()`；`OfflineConfigStore` 恰一个且是 `ClasspathOfflineConfigStore`；`OfflineModel` / `HealthController` 各恰一个；public 模式下 `/healthz` **没有** `models` 键（惰性零 IO 在真实装配下也成立） |
| 2 | `offlineModeWiresThroughToHealth` | 只给一个属性 `graph-builder.llm.mode=offline`，`/healthz` 就是四键、`models.problems` 为空、两条通道 `enabled:true` |
| 3 | `ymlBindsNodeStyleEnvNames` | 另挂 `ConfigDataApplicationContextInitializer` 把 **`application.yml` 真读进来**，验 `${NODE_STYLE_ENV:}` 那层间接（台账 #145 的正面证据）：`MODEL_MODE` → `llm.mode`、`DEEPSEEK_KEY` / `QWEN_EMBEDDING_MODEL` → `provider-keys` 对应键、`OFFLINE_MODEL_DEBUG` → `llm.offline-debug`（值是字符串 `"0"`，不是 `false`）、`OFFLINE_MODEL_CONFIG_JSON` → 内联覆盖真的生效（`chat.model` 变成 `probe`，而 `chat.txCode` 仍是内置配置的 `NZKA08`）。**未设的键绑成空串**（`KIMI_KEY=""`）而不是缺席——`modelEnv` 的 `putIfFilled` 会把空串整个跳过，所以 `LlmRoutes` 看到的是「这个键不存在」 |

第 2 条是**「开箱可用」在真实 Spring 装配下的证明**：它没有手工传 env、没有手工 `new`
store、没有指定 `offline-builtin-config-path`，全靠属性默认值 + jar 内那份资源走到
「两条通道都活」。第 3 条再往前一步，把 `application.yml` 也读进来——#145 那类
「文档承诺了 env 名，但 yml 里没绑」的缺陷，**只有这一条能抓到**。
前面 15 条用例验的是零件，这三条验的是**装起来的整机**。
`data-dir` 用 `@TempDir` 指到一次性目录，所以三条用例都没有写副作用、可反复跑。


### 3.16 缺口填充与确定性实体消解的 golden 怎么复算（批次 3B-1）

```bash
cd graph-builder-java
node parity/dump-qualitytools.js \
  --node-repo=/lqh/code/graph-builder \
  --work-dir=/tmp/gb-qt-final \
  --out=/tmp/qt-final.json \
  --core-out=graph-builder-core/src/test/resources/parity/qualitytools-golden.json \
  --routes-out=graph-builder-server/src/test/resources/parity/qualitytools-routes-golden.json
```

一次跑出**两份子集**（同 `dump-enhance.js` / `dump-apply.js` 的写法：`--core-out` 与
`--routes-out` 必须一起给，否则两个模块的 golden 会各自漂移到不同版本）。
产物共 **306 个用例**，已实测**两跑逐字节相同**：

| 输出 | 段 | 用例数 | 体积 | md5 |
| --- | --- | --- | --- | --- |
| `qualitytools-golden.json`（core） | A–G + `promptLineCounts` | **273** | 256KB / 301 行 | `11fd0bd1ec53054ce998d53ecd8eded3` |
| `qualitytools-routes-golden.json`（server） | H | **33** | 46KB / 340 行 | `a1f8ae42187b2448cb60417a45a9f494` |

`--out` 那份全量文件只是调试用，**测试不读它**。八段（段号是 dump 脚本注释里的字母，
golden 的键名是 `placeholder` / `normalize` / … / `routes`）：

| 段 | 对应 Node | 用例数 | 钉什么 |
| --- | --- | --- | --- |
| A `placeholder` | `isPlaceholderValue` | 35 | 占位符真值表：`undefined` / `null` / 空串 / 纯空白 / 12 个占位词（`待补充` / `无` / `N/A` / `-` …）/ 数组（**逐项判、全占位才算占位**）/ 数字（`0` 不占位）/ 布尔 / 对象 |
| B `normalize` | `normalizeNodeName` | 60 | 全角折半、`U+3000` 与不换行空格、尾标点剥离（中英两套）、连续空白折叠、小写化；**JS 的宽空白集**是这一段的主要风险（台账 #148） |
| C `gaps` | `collectFillGaps` | 34 | `cap\|\|40` 的回落（0 → 40、负数等价「不收」）、必填判定、模板外类型跳过、`current` 的 `String()` 口径、双层循环的 `gaps.length < limit` 让**截断落在节点中途** |
| D `prompt` | `buildFillPrompt` | 15 | **整段 prompt 逐字**：`sourceText` 的 30000 字截断、缺口清单的 `待填充缺口（N 个）` 抬头、当前值走 `JSON.stringify`（于是 `undefined` 变成字面量 `"undefined"`） |
| D′ `promptLineCounts` | 同上（派生） | 15 | 每条 prompt 的**行数**——单独一段是为了让「prompt 结构变了」在 diff 里先以行数变化露头，再去比全文 |
| E `parseFill` | `parseFillResponse` | 34 | 围栏代码块 / 顶层数组 / `fills` 键 / **大括号切片兜底** / 过滤非法项（非对象、缺 `nodeId`、缺 `field`）；严格 JSON 解析是这一段的前提（台账 #149） |
| F `applyFills` | `applyFills` | 46 | 五种拒绝理由**逐字**（节点不存在 / 字段未声明 / 当前值不是占位 / 新值为空 / 同一 `(nodeId,field)` 第二次被拒）、`multi_enum` 与 `tags` 的切分、`evidence` 的 200 字截断、**不改入参**、副作用**跨调用累积** |
| G `resolve` | `resolveDuplicateNodes` | 34 | 信息量排序（非空属性数 → 有 `name` → 原序）、边重定向与三类计数（`movedEdges` 在**丢弃判定之前**计数）、`merges[].keptName` 是**合并之后**才算的、模板外类型警告、**无 merges 时返回入参引用** |
| H `routes` | `routes/org-graph.js:3079` / `:3156` | 33 | 两个端点的响应壳与全部错误出口：校验顺序（document → asset → template → LLM）、「模板缺失在 `/resolve-entities` 被**吞掉**、在 `/fill-gaps` 是 **500**」这处不对称、`asset` 的 body 优先于 query、**无缺口时不调模型但仍先 503** |

**确定性**：A–G 段全是纯函数，不碰时钟、随机数、文件系统与网络，所以这份 golden
不需要 §3.11 / §3.13 那套「注入 `fetchImpl` + 步进时钟」的脚手架。H 段要跑真实路由，
沙箱有两处沿用既有做法、一处是本轮的取舍：

- `setupSandbox()` 把 `routes/org-graph.js` **复制**进 `<work-dir>/routes/`，再把
  `tools` / `config` / `node_modules` 三个目录 **symlink** 回 Node 仓库
  （「先铺夹具、再 `require` 路由」的纪律同 §7 #52）；
- `tools/llm-client.js` 用 **`require.cache` 抢占**换成假实现——路由在 `require` 时就解构了
  `getLLMRoute` / `callLLMJson`，所以必须在 `require('routes/org-graph.js')` **之前**塞进 cache。
  假实现逐次记录 `{prompt, system, opts}`，Java 侧逐字比对 prompt。
  这里**刻意不重跑** `getLLMRoute` 的四级优先级：那是批次 3A 的 I 段
  （`RoutedLlmClientGoldenTest`）的职责，重复覆盖只会让两份 golden 一起漂移；
- 夹具树是三个资产：`asset-a` 有模板、`asset-b` **刻意不放** `template.json`
  （`/resolve-entities` 吞掉、`/fill-gaps` 抛 500）、`asset-c` 的模板是 `{oops`（解析失败）。
  写路径全部落在 `<work-dir>/data` 下，**绝不指向仓库里的 `data/`**。

**擦除规则**：`scrub` 把 `<work-dir>` 擦成 `<work>`、Node 仓库根擦成 `<node>`，
且**必须递归**（数组与对象都下钻）——`ORG_GRAPH_TEMPLATE_MISSING` 的 500 文案里带模板的
**绝对路径**，只擦顶层字符串会让 golden 一落盘就绑死机器（台账 #150）。
Java 侧 `QualityToolsRoutes.scrub` 把 `@TempDir` 同样擦成 `<work>/data`，两侧才可比。

**H 段的输入取自 golden 本身**（`requestBody` 与 `url` 由 `QualityToolsRoutes.call()` 从
golden 读出再发给控制器）。这是数据驱动对拍的**固有属性**，后果要写明：扰动 golden 的
**输入**字段不会让测试变红（两侧一起变），只有扰动**输出**（`status` / `envelopeKeys` /
`data` / `error`）才会。输入的正确性由 A–G 段在 core 侧独立钉住（台账 #151）。

**三条 `null` 用例走 `capture()` 双向登记**（手法同 §7 #104）：C 段的 `nullNodeInList`、
F 段的 `fillEntryNull`、G 段的 `nullDocument` 在 Node 侧直接抛 V8 的 `TypeError`
让生成器整个崩掉，golden 如实记下 `{name, message}`；Java 侧按本仓读路径口径**不崩**。
判据仍是 §7 表尾那条：**照抄会不会让一个合法输入直接崩**——会崩就偏离并双向登记。

**Java 侧的七个对拍类各自持有覆盖守卫**（同 §3.14 末尾的纪律，`assertSectionSize` +
`assertSectionCovered` / `assertPrefixCovered` 双向：用例数既要与 golden 自带的 `caseCounts`
一致、也要与夹具里写死的 `CASE_COUNTS` 一致，且**每个**用例都必须被断言过；
两个 server 测试类另在 `@AfterAll` 里按前缀清点 `resolve` 13 / `fill` 20）：

| 测试类 | golden 段 | 方法数 | 用例数 |
| --- | --- | --- | --- |
| `core/quality/GraphQualityToolsPlaceholderTest` | A `placeholder` | 6 | 35 |
| `core/quality/GraphQualityToolsNormalizeTest` | B `normalize` | 8 | 60 |
| `core/quality/GraphQualityToolsGapsTest` | C `gaps` + D `prompt` + D′ `promptLineCounts` | 18 | 64 |
| `core/quality/GraphQualityToolsFillTest` | E `parseFill` + F `applyFills` | 20 | 80 |
| `core/quality/GraphQualityToolsResolveTest` | G `resolve` | 16 | 34 |
| `server/service/ResolveEntitiesEndpointTest` | H `routes`（`resolve*` 前缀） | 4 | 13 |
| `server/service/FillGapsEndpointTest` | H `routes`（`fill*` 前缀） | 9 | 20 |

两份夹具各有一处别处没有的东西：

1. **`QualityToolsGolden.template()` 直接读 golden 自带的 `template` 字段**，不在 Java 里
   重打一份夹具模板——否则「Node 侧改了夹具模板」会静默变成「两侧各用一份」，
   D 段的 prompt 逐字比对就失去意义（同 §3.14 那条「`fixtures/offline-model.json`
   是 Node 内置配置的逐字节副本」的道理）。
2. **模型 `opts` 的双向登记**：Node 的 `callLLMJson(prompt, system)` 不传第三个参数，
   golden 记 `opts: null`；Java 侧显式传 `LlmClient.Options.defaults()`（8192 / 0.2 / 300s）。
   `QualityToolsRoutes.assertLlmCalls` 把这两者判为等价——在 `LlmClient` SPI 上
   「不传」与「传默认值」是同一件事，硬比字面量只会钉住一个不存在的差异。
   另一处交叉核对：routes golden 里 `待填充缺口（3 个）` 恰好出现 **9 次**，
   与 `llmCallCount: 9` 一致（**真的调了 9 次模型**，不是同一条记录被复制 9 遍，§7 #140 的教训）。

**四处反向验证已实测**（本轮又逐条重跑确认，证明 golden 在承重、不是摆设；
每处都恰好 **2 红**——一条是逐字/场景断言、一条是覆盖守卫，两道防线互相独立）：

| 变异 | 结果 |
| --- | --- |
| core golden 改 `normalize.trailingPeriodCn` 的值 | `GraphQualityToolsNormalizeTest` **2 红**：`trailingPunctuation`（逐字断言）+ `guardSection`（覆盖守卫） |
| routes golden 改 `fillNoGapsUnknownTypeWarning` 的 `data.warnings` 计数 | `FillGapsEndpointTest` **2 红**：`noGapsShortCircuit`（场景断言）+ `guardSection`（`fill*` 前缀守卫） |
| `GraphQualityTools.jsTrim` 换成 `String.trim()` | `GraphQualityToolsPlaceholderTest` **2 红**：`javaWideWhitespace`（golden 用例 `placeholder.nbspOnly`）+ `guardSection` 覆盖守卫（台账 #148）。⚠ `GraphQualityToolsNormalizeTest` **不红**——它的宽空白用例走的是 `JS_SPACES_RUN`（折叠）而不是 `jsTrim`（首尾），这条变异只碰到后者 |
| `STRICT_JSON` 关掉 `FAIL_ON_TRAILING_TOKENS` | `GraphQualityToolsFillTest` **2 红**：`braceSliceFallback`（golden 用例 `parseFill.brokenJsonBraceSlice`）+ `guardSections` 覆盖守卫（台账 #149） |

⚠ 做反向验证时改的是 `src/test/resources` 下的 golden，`mvn test` 会经
`maven-resources-plugin` 重新拷进 `target/test-classes`（本轮实测确认**会**覆盖）。
§3.15 那条「只移源文件不移 `target/classes` 是测不出来的」告警只适用于**删除**资源的场景
——删除不会清掉陈旧副本，改动会。


### 3.17 AI 质检（确定性规则 + prompt 组装 + 分治编排 + 路由面）的 golden 怎么复算（批次 3B-2）

> ⚠ **已下线（撤回）**：`/audit` 路由段（`graphaudit-routes-golden.json` / `GraphAuditRoutes` /
> `AuditEndpointTest`）已删除；仅 `graphaudit-golden.json` 的 A–K 内核段继续随仓。

```bash
cd graph-builder-java
node parity/dump-graphaudit.js \
  --node-repo=/lqh/code/graph-builder \
  --work-dir=/tmp/gb-ga \
  --core-out=graph-builder-core/src/test/resources/parity/graphaudit-golden.json \
  --routes-out=graph-builder-server/src/test/resources/parity/graphaudit-routes-golden.json
```

一次跑出**两份子集**（同 §3.16：`--core-out` 与 `--routes-out` 必须一起给）。
生成器共 **1248 行**，约 8 秒跑完，已实测**两跑逐字节相同**；stderr 里那句
`[org-graph] 私有模板补空 starter_graph 失败：asset-c → …` 是 `asset-c` 损坏模板的**预期噪音**。

| 输出 | 段 | 用例数 | 体积 | md5 |
| --- | --- | --- | --- | --- |
| `graphaudit-golden.json`（core） | A–L 十二段 | **247** | 232KB / 288 行 | `37adabe2834d14fc837883a6ecee8a38` |
| `graphaudit-routes-golden.json`（server） | M `routes` | **24** | 443KB / 250 行 | `4d2f5fc3ec98340e17750047dd0564a3` |

routes 那份体积大是**刻意的**：`needsPartitionedAudit` 的触发条件是 `nodes > 1000 || edges > 1000`，
最便宜的触发方式是 **2 个节点 + 1001 条平行边**（`wideDoc(1001)`），于是 4 个分治场景各带一份
约 60KB 的 `requestBody`。**别为了体积去瘦身这些输入**——M 段的输入取自 golden 本身（同 #151），
瘦身后两侧一起变，分治路径就再也触发不了了。

| 段 | 对应 Node | 用例数 | 钉什么 |
| --- | --- | --- | --- |
| A `limits` | `AUDIT_LIMITS` | 2 | 13 个常量的**值与键序**（`nodeCap 1000` / `edgeCap 1000` / `edgeTypeCap 200` / `partitionNodeCap 300` / `partitionEdgeCap 400` / `smallComponentMax 8` / `externalEdgeCap 80` / `globalNodeListCap 3000` / `auditConcurrency 4` / `maxFindings 60` / `descPreview 48` / `aliasPreview 16` / `aliasSample 2`）——键序即契约，prompt 的类型分布行按它排版 |
| B `assetRules` | `AssetRules.of`（Node 的 `deriveEntityTypes` / `deriveRelationTypes`） | 14 | 模板派生的 `desc` / `examples` / `fields` / `source_types` / `target_types`，`setUnlessAbsent` 的「已声明就不覆盖」、`fields` 五键的**声明序**（台账 #153）、`examples` 按 `aliasSample 2` 取样 |
| C `contentIndex` | `buildContentIndex` | 13 | `modelSource` 三态（`request` / `derived` / `none`）、`rowCount`、`funcIdOf` 的键序（纯数字 id 走 `JsonValues.jsObjectKeys`）、`indexRecord` 的 `content` / `hasContent`、**null 文档不抛**（返回 `derived` + rowCount 0，台账 #155） |
| D `deterministic` | `deterministicAudit` | 41 | **18 类 finding 的 `category` / `severity` / `issue` / `suggestion` 逐字**；`utteranceOwner` / `descriptionOwner` / `firstWords` 三个映射的**纯数字键序**；`maxFindings 60` 截断；`document = null` 抛而 `template = null` 不抛这处不对称 |
| E `preamble` | `auditPreambleLines` | 14 | 前导行的逐字与顺序、确定性 finding 的**摘要回灌**、**null 模板必须抛**（Node 直接解引用 `template.node_types`，台账 #156） |
| F `lines` | `nodeLines` / `edgeDistributionLines` / `groupedEdgesLines` | 19 | 节点行的 `descPreview 48` 截断与 `aliasPreview 16` / `aliasSample 2`、边类型分布、`byType` 分组与每类型上限 |
| G `prompt` | `buildAuditPrompt` | 13 | **整段 prompt 逐字**（小图单次路径），含 `edgeTypeCap 200` 的类型清单截断 |
| H `partition` | `needsPartitionedAudit` / `splitComponent` / `partitionGraph` | 32 | 1000/1000 触发门槛、`splitComponent` 的种子选择用**严格 `>`**（改成 `>=` 立刻 3 红，见本节末的反向验证表）、重启后的 seed cap、`externalEdgeCap 80` 的外接边采样、`smallComponentMax 8` 直挂全局、**悬挂边在分治路径崩成 500**（Node 真实缺陷，台账 #152） |
| I `partitionPrompt` | `buildPartitionAuditPrompt` / `buildGlobalAuditPrompt` | 16 | 分批 prompt 与跨批一致性 prompt 逐字、`globalNodeListCap 3000`、`typeDist` 的纯数字类型键序（实测 `一、类型分布：2 ×1，10 ×1，zz ×2`） |
| J `merge` | `mergeAuditFindings` / `overlapRatio` / `severityRank` | 23 | `SEV_RANK` 排序（未知 severity 当 medium）、`overlapRatio ≥ 0.5` 去重、`maxFindings` 的 `null`/`0` 都回落 60 |
| K `parse` | `parseAuditResponse` | 37 | 围栏代码块 / 顶层数组 / `findings` 键 / 大括号切片兜底 / 非对象项过滤，以及三例**非字符串输入**靠 `String(text \|\| '')` 归一（台账 #161） |
| L `orchestrate` | `runPartitionedAudit` | 23 | 批次数、`onProgress` 的**完整字符串序列**、`onBatch` 的 `{ok, failed, failedBatches, globalPass}`、退避 `sleeps`（如 `[1200, 2400]`）、`auditConcurrency 4` 的并发前沿 |
| M `routes` | `routes/org-graph.js:3113` | 24 | `/audit` 的响应壳与全部错误出口：**14 个 200**（11 小图 + 3 分治）/ **4 个 400**（`ORG_GRAPH_AUDIT_DOC_REQUIRED`「缺少图谱文档」）/ **2 个 404**（`ORG_GRAPH_ASSET_NOT_FOUND`）/ **4 个 500**（3 个 `ORG_GRAPH_TEMPLATE_MISSING` + 1 个 `ORG_GRAPH_ERROR`）；`llmCallCount 21`、`llmSystems` 只有一条「你是知识图谱质检专家，输出严格 JSON，不输出任何解释。」、`llmOpts` 只有 `null` |

**确定性**：A–K 段全是纯函数，不碰时钟、随机数、文件系统与网络。L 段要跑异步编排、
M 段要跑真实路由，沙箱沿用 §3.16 的三件既有做法（复制 `routes/org-graph.js` + symlink
`tools` / `config` / `node_modules`、用 `require.cache` 抢占假 `llm-client`、写路径全落在
`<work-dir>/data`），本轮另加**三个手法**：

1. **追加导出**：`setupSandbox()` 把 `routes/org-graph.js` 复制到 `<work-dir>/routes/` 之后
   `fs.appendFileSync(copy, "\nmodule.exports.__derive = { deriveEntityTypes, deriveRelationTypes };\n")`。
   这两个函数在 Node 是**模块内函数、没有出口**，而 `AssetRules` 的 B 段要拍它们的
   `fields` / `source_types` / `target_types`（`/audit` 自己只用 `desc` / `examples`，
   另三个留给 3C `/generate` 与 3D `/extract`）。原件只读，所以只能改副本。
2. **假定时器**：L 段的 `runWithFakeTimers()` 把 `global.setTimeout` 换成「记下 ms 后立刻
   `setImmediate` 触发」，退避于是成为 golden 里的 `sleeps` 数组。Java 侧用**注入式 `Sleeper`**
   记同一序列（`PartitionedAuditTest` 传 `Options.builder().sleeper(noop).executor(Runnable::run)`），
   编排因此在测试里是**同步跑完**的，不引入真实等待与线程调度。
3. **`promptRecord` 的 150 行门槛**：prompt 行数 ≤ **150** 存全文 `{lines, full}`，
   否则只存 `{lines, head: 前 20 行, tail: 后 5 行}`。分治路径的 prompt 动辄上千行，
   全文入库会让 golden 膨胀到没法 review；行数变化会先在 diff 里露头，再去比头尾。
   Java 侧 `GraphAuditRoutes.PROMPT_FULL_LIMIT` 是同一个常量。

**六处反向验证已实测**（每处都红，且多数是「逐字断言 + 覆盖守卫」两道独立防线一起红）：

| 变异 | 结果 |
| --- | --- |
| `GraphAudit.NEAR_DUPLICATE_THRESHOLD` 0.75 → **0.70** | `GraphAuditDeterministicTest` **2 红**：`nearDuplicateBelowThreshold` + `guardSection` |
| `AuditPrompt.java:236` 的 `GraphAudit.DESC_PREVIEW` → **40** | `AuditPromptTest` **2 红**：`lines.withContent` + `guardSections`。⚠ 改成 **47 不红**——夹具里最长描述只有 43 字，压根没触发截断；登记变异值时按 40 记 |
| `PartitionedAudit` 的 `reportProgress(… "分批并行审查中")` 从**提交任务前**挪到汇总层前 | `PartitionedAuditTest` **8 红**（含 `progressSequenceConcurrencyOne`）+ `guardSection`——`onProgress` 的首条必须早于任何批次完成（台账 #159） |
| `AssetRules.setUnlessAbsent` → 无条件 `set`（undefined 落成 null） | `GraphAuditLimitsTest` **2 红**：`entityTypesFull` + `guardSections` |
| **golden 篡改**：`deterministic.nearDuplicateAboveThreshold` 的 `相似度0.89` → `0.88` | **2 红** + `guardSection`；还原后 md5 回到 `37adabe2834d14fc837883a6ecee8a38` |
| `AuditPartition.splitComponent` 的种子选择 `degree > best` → `>= best` | `AuditPartitionTest` **3 红**：`splitComponentRestartSeedCapOne`、`chain700ExternalSample` + `guardSection` |

**两条夹具怪癖，都是如实记录而非修掉**：

- `GraphAuditGolden.concatQuirkDoc(firstChain, secondChain, secondPrefix)` 复刻生成器里
  `chain(20).nodes.concat(chain(15, 'm'))` 的写法——`Array.prototype.concat` 对**非数组实参
  不展开**，于是 nodes 的末项是**整份文档对象**（没有 `id`）。这个「事故」被刻意保留：
  它是唯一能让 `partitionGraph` 边分派处「悬挂端点 → return」真正走到的输入
  （其余场景该分支被 BFS 的崩溃挡在前面，是死代码，台账 #152 / #154），
  顺带覆盖「节点缺 id」。`partitionFull` 的 `rawId(item)` 也因此要把 id 缺失折成 JSON `null`
  （JS 的 `undefined` 在 `JSON.stringify` 里就是这个结果），
  `partition.twoMediumComponents` 的第 2 批 nodeIds 正是 `[null]`。
- **`Object.keys` 与 `JSON.stringify` 在 JS 内部自相矛盾**：`AssetRules` 派生的字段对象在 Node
  是字面量 `{key, label, type: f.type, required, options}`，五个键**恒被声明**，
  模板没写 `type` 时它的值是 `undefined` ⇒ `Object.keys` 看得见、`JSON.stringify` 丢掉。
  golden 的 `assetRules.entityFieldKeysFull` 钉的是**前者**，Java 只有后者，
  于是测试里按 Node 的声明序把 `type` **插回第 3 位**再比，两个口径各自对拍（台账 #153）。

**Java 侧的八个对拍类各自持有覆盖守卫**（同 §3.16 末尾的纪律：`assertSectionSize` 既比 golden
自带的 `caseCounts`、也比夹具里写死的常量；`assertSectionCovered` 保证**每个**用例都被断言过；
server 侧用 `assertPrefixCovered("audit", 24)`）。247 + 24 = **271 例全覆盖**，无 `defer` 项。

### 3.18 图谱知识测试集（确定性派生 + 有序落盘脚本 + 路由面）的 golden 怎么复算（批次 3C-1）

> ⚠ **已下线（撤回）**：整条评测数据集链路（`dump-evaldataset.js`、两份 eval golden、
> `EvalDatasetRoutes` / `EvalDatasetEndpointTest` 与全部 core 对拍类）已删除。

```bash
cd graph-builder-java
node parity/dump-evaldataset.js \
  --node-repo=/lqh/code/graph-builder \
  --work-dir=/tmp/gb-ev \
  --core-out=graph-builder-core/src/test/resources/parity/evaldataset-golden.json \
  --routes-out=graph-builder-server/src/test/resources/parity/evaldataset-routes-golden.json
```

一次跑出**两份子集**（同 §3.16 / §3.17：`--core-out` 与 `--routes-out` 必须一起给）。
生成器共 **907 行**，约 3 秒跑完。已实测**换一个不同的 `--work-dir` 连跑两遍逐字节相同**
（`/tmp/gb-ev-r1` 与 `/tmp/gb-ev-r2` 的两份产物 md5 一致）。

| 输出 | 段 | 用例数 | 体积 | md5 |
| --- | --- | --- | --- | --- |
| `evaldataset-golden.json`（core） | A–I 十一个 section | **170** | 388KB / 9132 行 | `41d387e9d18856ca87bf29eeb0773c53` |
| `evaldataset-routes-golden.json`（server） | J `routes` | **27** | 40KB / 301 行 | `288a290777e67f55718c4ba7c20937e5` |

生成器按 **A–J 十个字母**编号，但 golden 里落成 **12 个 section**：D 段另有一个附属的
`scaffoldKeys`（5 例，专钉 scaffold 五层对象的**键序**）、I 段另有一个附属的 `summarize`
（10 例，专钉 `samplePerCategory` 的三个怪癖）。`caseCounts` 按 section 记，
Java 侧的 `assertSectionSize` 直接读它，于是「新增 section 忘了对拍」会立刻红。

**两份 golden 都自带同一份 `fixture`**（11 份图谱文档 + `manifestPublishedAt` /
`manifestActiveVersion` 两个常量）。这是刻意的：core 与 server **不共用 test-jar**
（见 README「已知限制」），如果各写一份夹具，「Java 少写一个字段」这类偏差就会被两侧的
夹具差异互相掩盖。现在路由面读的图谱文档与 core 面**逐字节同源**。

| 段 | 对应 Node | 用例数 | 钉什么 |
| --- | --- | --- | --- |
| A `canonical` | `canonicalJson` / `digest` | 37 | 规范化序列化的完整真值表：键排序是 **UTF-16 码元序**（`Collections.sort`，**不是** `jsObjectKeys` 的整数键提前，也不是 `localeCompare`）、`-0` → `0`、`NaN` / `±Infinity` → `null`、`1.0` 与 `1` 同值、大整数按 #158② 口径登记、`undefined` 的**三态**（#163）、`digestStability` 与 `keyOrderInsensitive`（键序不同 ⇒ canonical 与 digest 都相同） |
| B `constants` | `DATASET_ID` / `DEFAULT_LIMITS` / `CONNECTIVES` / `module.exports` | 4 | `intent-graph-knowledge-eval-v1`；十个上限的**值与键序**（`multiWithinDomain 8` / `multiCrossDomain 8` / `multiAskDo 4` / `multiQueryChange 4` / `ambiguous 30` / `switchCrossDomain 10` / `switchWithinDomain 10` / `boundaryOoc 10` / `positiveUtterances 4` / `negativeUtterances 3`）；`CONNECTIVES` **没有导出**，只能从多意图 case 的 `query` 里反推轮转序；`moduleExports` 用反射钉住**导出面恰好 12 项**（多一个少一个都红） |
| C `loadGraph` | `resolveManifestPath` / `loadGraph` | 21 | 资产解析的全部分支：直配命中、**目录名 ≠ asset_id**（`intent` 目录里放 `intent-graph`）、`custom/` 子目录、两个目录声称同一个 `asset_id` 时按 `readdirSync().sort()` **取第一个**、有目录但没 manifest 时跳过；资产 ID 归一 `String(asset \|\| 'intent-graph').trim()` 的三态（`undefined` / `null` / **空串是 falsy ⇒ 回落默认资产**，而 `'   '` 是 truthy ⇒ trim 成空串后报 `EVAL_ASSET_INVALID`）；`graphDigest` = `digest({nodes, edges})`；**五类错误出口**（非法 id 400 / 找不到 404 / 版本不在表里 400 / 版本文件缺失 **409** / 文档形状 400） |
| D `scaffold` + `scaffoldKeys` | `buildEvalScaffold` | 8 + 5 | `{graph, leaves, domains, aggregates, signals, derivation}` 六键的**值与键序**，`signals` 的四个计数（`declaredScopeConflicts` / `sharedSurfaces` / `sharedObjectFamilies` / `boundary`），`derivation` 的三键常量（含那句 `utteranceSource`）；八份图各跑一遍（含空图、缺 `RUNTIME_BOUNDARY`、`undefined` 怪图） |
| E `cases` | `buildCases`（**没有导出**） | 15 | 五类 case 的派生规则：`SINGLE_INTENT`（每个 INTENT 一条，含不可执行叶子与知识意图，`subcategory` 分 `execute` / `knowledge`）、`MULTI_INTENT`（四个子类的配对与 `Math.floor(i / pool.length)` 的轮转下标）、`AMBIGUOUS_INTENT`（共享说法 + `scope_in`/`scope_out` 冲突）、`INTENT_SWITCH`（跨域与域内）、`BOUNDARY`（`scope_out` 越界）。另钉**四种排序口径**（intents by id 走 `localeCompare`、`declaredPairs` 的**布尔减法首键 + 三级 `\|\|` 短路**、`sharedPhrases`、`domainSortIsCodeUnitOrder`）、`limits` 覆盖与「未知键被忽略」、`zeroFallsBackToTwo`，以及 **Node 真实缺陷的三条**（`emptyGraphCrashes` / `noExecutableCrashes` / `nullDocCrashes`，#162）。⚠ `buildCases` 没有出口，只能经「临时铺一份资产 + `deriveEvalDataset`」间接驱动，**每例一棵一次性目录** |
| F `derive` | `deriveEvalDataset` | 12 | dataset 的 **12 个键与键序**（`schemaVersion` / `datasetId` / `coverageKind` / `generatedAt` / `graph` / `categories` / `counts` / `cases` / `results` / `digest`）、`generatedAt` 取自 **manifest 的 `published_at`**（不是当前时钟）、`template_ref` 的两种形状（`{id,…}` 与裸字符串）与缺失、`digestSensitiveToCaseEdit`（改一个 case 的 `query` ⇒ digest 变）、`digest` 的自签口径（**对不含 `digest` 的 `unsigned` 算**）、三个抛错出口 |
| G `validate` | `validateEvalDataset` | 22 | 六类校验错误的**码与 `details` 形状**（`dataset_invalid` / `duplicate_case_id` / `single_intent_coverage_incomplete` / `unknown_intent_id` / `unknown_node_id` / `graph_digest_mismatch`），后两类的 `details` **截到前 10 条**，`unknown_*` 的三个来源（`intentId` / `expected.steps[].intentId` / `expected.candidateIntentIds[]`）与 `derivation.sourceNodeIds`；⚠ `dataset.graph` 有真值守卫（缺失即**跳过** digest 比对）而 `doc.nodes` **没有**（`doc` 为 `null` ⇒ Node 抛 `TypeError`、Java 抛 NPE，#162 同款手法双向登记）；非对象输入的五种（`null` / `undefined` / 数字 / 字符串 / 数组）全部折成 `dataset_invalid` |
| H `saveLoad` | `saveEvalDataset` / `loadEvalDataset` | 20 | **有序的文件系统脚本**（不是彼此独立的纯函数，见下）：文件名净化（**同一个正则 `/[^a-z0-9.-]/gi`、两个不同的替换串**——`datasetId` 换成 `-`、`version` 换成**空串**，`version` 为空回落 `unversioned`）、落盘字节（`JSON.stringify(dataset,null,2) + '\n'`）、`explicitOutputDir`、`mtime` 倒序取最新、指定 `version` / `datasetId` 精确匹配、四个错误出口（目录不存在 404 / 指定版本文件不存在 404 / 目录里没有该 datasetId 404 / 文件损坏 **422**）、`loadIgnoresForeignFiles`、`loadAfterCleanup` |
| I `action` + `summarize` | `runEvalDatasetAction` / `summarize` | 16 + 10 | 五个动作的返回形状（`scaffold` 6 键 / `derive`·`save` 6+1 键 / `validate` 2–3 键 / `load` 5 键）、`save` 在 `dataset` 缺席时**自己派生**、`validate` 的 `counts` 是 `putUnlessMissing(…, dataset.counts)` 来的（⇒ `dataset` 缺失时**只有 2 键**）、未知动作的文案用 `String(action)`（`null` → `"null"`、缺失 → `"undefined"`）、`switch` 的**严格相等**（只有字符串命中）；`summarize` 的 `Math.max(1, Number(x \|\| 2))` 三个怪癖：**`0` 是 falsy 回落到 2**、非数字得 `NaN` ⇒ `slice(0,NaN)` 是**空数组**（不是 1 条）、小数按 `ToIntegerOrInfinity` **向零截断**（`2.7` → 2） |
| J `routes` | `routes/org-graph.js:3186` | 27 | `/eval-dataset` 的响应壳与全部错误出口：**12 个 200** / **7 个 400** / **4 个 404** / **1 个 409** / **2 个 422** / **2 个 500**。三处最值得钉：①**不读 `?asset=`**（`queryAssetIgnored` 传了 `?asset=eval-rich` 却回落默认资产——`/api/org-graph/*` 里唯一一个）；②`details` 在**顶层**（`saveValidationFails` 的外壳是 `["success","error","details"]`，不是 `error.details`）；③两个 500 是照抄的 Node 真实缺陷（#162），文案按 `{scrubMessage:true}` 折成 `<internal>`，只钉 `status` + `error.code` |

**确定性**：模块里**没有** `Date.now` / `Math.random` / `crypto.randomBytes`
（`generatedAt` 取自 manifest 的 `published_at`），所以不需要假时钟、假随机、假哈希。
唯一的时序依赖是 `loadEvalDataset` 的 **mtime 倒序**，两侧都用「显式钉 mtime」消除
（生成器 `fs.utimesSync`、Java `EvalDatasetGolden.pinMtime`）。
沙箱沿用 §3.16 / §3.17 的做法，本轮只有一处新的：

1. **`DATA_ROOT` 是模块级常量、无法注入**（`path.join(__dirname, '..', 'data')`）。
   所以生成器把 `eval-dataset-tools.js` **复制**进 `<work-dir>/tools/`，它的 `DATA_ROOT`
   就成了 `<work-dir>/data`；`<work-dir>/tools` 的其余条目逐个 symlink 回 Node 仓库，
   于是 `routes/org-graph.js` 里的 `require('../tools/eval-dataset-tools')` 也落到这份副本上
   ——**写路径绝不碰仓库里的 `data/`**。Java 侧对应的是「每个方法显式收 `Path dataRoot`」，
   这是本批**唯一的结构性差别**（`01-module-mapping.md` §4）。
2. **H 段与 J 段都是有序脚本**：后一步读到的目录状态由前一步写出来。生成器把
   `reset` / `prepare` / `filesAfter` 三个开关写在 `route(name, body, opts)` 的调用点上
   （**golden 里只记 `filesAfter`，不记 reset/prepare**），Java 侧照抄成
   `EvalDatasetRoutes.RESET` / `PREPARE_CORRUPT` 两个集合 + `@Order(1..6)` 的方法次序，
   并用 `assertScriptConsistent()` 反过来守「开关里的名字都真实存在、带 `filesAfter` 的场景
   必先 reset 或紧接一次 reset」。⚠ 后来人重算 golden 时若调整了场景次序，
   **必须同步这两个集合**，否则测试会以「莫名的 404」变红（台账 #167）。

**十三处反向验证已实测**（10 处红、3 处经证明是等价变异或当前夹具不可分辨）：

| 变异 | 结果 |
| --- | --- |
| `DEFAULT_LIMITS.ambiguous` 30 → **29** | `EvalCanonicalTest` **2 红**：`constants.defaultLimits` + `guardSection` |
| `putUnlessMissing` → **无条件 `set`**（undefined 落成 null） | **7 红**，跨 4 个类：`cases.undefQuirk` / `derive.undefQuirk` / `action.validateWithoutDataset.keys` / `summarize.datasetWithoutCategories.keys` 四处键序 + 三个 `guardSection`（#163 的四处键数差异就是靠这条钉住的） |
| `slice` 的 `ToIntegerOrInfinity` → **四舍五入** | `EvalActionSummarizeTest` **2 红**：`summarize.floatFloored`（2.7 该截成 2 条，四舍五入会给 3 条）+ `guardSection` |
| **路由脚本**：`RESET` 少一个 `loadCorruptFile` | `EvalDatasetEndpointTest` **1 红**：`guardSection` 的「prepare 必然伴随 reset」——证明 J 段的有序脚本真的在承重，不是摆设 |
| `digest` **自指**（先塞空 `digest` 再对 `dataset` 算） | **11 红**，跨 3 个类：`derive.rich` / `derive.digestSensitiveToCaseEdit` / `derive.undefQuirk` / `action.derive` / `action.saveWithDataset` / `summarize.default` / `saveLoad.loadLatestByMtime` + 三个 `guardSection` |
| `mergedLimits` **忽略 `options.limits` 覆盖** | **24 红**（19 个是 NPE：`!truthy(override)` 让 `override` 为 null 时进了分支），含 `cases.richTightLimits` 与 `derive.richTightLimits` |
| `OUTPUT_SUBDIR` `evals` → **`eval`** | **5 红**：`saveLoad.savedRich` / `sanitizedDatasetId` / `loadsNewestByMtime` / `reportsCorruptFile` + `guardSection` |
| `CONNECTIVES` 前两个连接词**互换** | **16 红**，跨 5 个类：`constants.connectivesVisibleInQueries` + 所有多意图 case 的 `query` + `guardSection` |
| `EvalDatasetService` 注入 **`orgStorageDir()`** 而不是 `dataDir()` | `EvalDatasetEndpointTest` **6 红**（6 个方法全红：状态码从 200 变 404）+ `guardSection`——证明 `dataRoot` 注入点在路由面也被钉住 |
| `Api.failWithDetails` 把 `details` **塞进 `error` 里**（不在顶层） | `EvalDatasetEndpointTest` **2 红**：`routes.saveValidationFails 的外壳键序` + `guardSection`——`details` 在顶层这条契约只有路由面能钉 |
| `ASSET_ID_PATTERN` 的 `\A…\z` → **`^…$`** | **绿（等价变异）**：`Matcher.matches()` 要求**消费整个 region**，而 `$` 是零宽断言，`"eval-rich\n"` 在两种写法下都返回 false（已用 `java.util.regex` 单独实测）。⚠ 源码注释里那句「`$` 会匹配末尾换行符**之前**」针对的是 `find()`，在 `matches()` 下不构成差异；golden 的四条非法 id（`../evil` / `eval rich` / `eval_rich` / trim 后为空）也都不带换行 |
| `intents.sort` 的 `JsCollations.compare` → **`String.compareTo`** | **绿（当前夹具不可分辨）**：用 Node 实测过夹具里那 15 个 id，`localeCompare` 与码元序给出**完全相同**的顺序（分歧需要 `i.card.query` 与 `i.cardquery` 这种「标点 vs 无标点」的对，夹具里没有）。collation 契约本身由 `core/text/JsCollationsTest`（65 条语料 / 2080 组两两比对）单独钉住，不依赖本批夹具 |
| `sortedDirectoryNames` 的 `Collections.sort` → **`JsCollations`** | **绿（同上）**：实测夹具里那 14 个目录名两种口径顺序完全相同。`scanPicksSortedFirst` 钉的是「取排序后的第一个」这条**规则**，不是「用哪种排序」 |

后三条**不是覆盖缺口**，但记下来是有用的：它们说明 A/C 段的夹具数据在「排序口径」这一维上
是**退化**的（全 ASCII、无标点歧义）。若将来给评测集加中文资产 id 或带标点的意图 id，
这两处 `JsCollations` 会立刻变成承重墙——届时应补一条能分辨的用例，而不是假定它已经被钉住。

**Java 侧的六个 core 对拍类 + 一个 server 端点类各自持有覆盖守卫**（同 §3.16 / §3.17 的纪律）：
`assertSectionSize` 既比 golden 自带的 `caseCounts`、也比夹具里写死的常量；
`assertSectionCovered` 保证**每个**用例都被断言过；server 侧用 `assertCovered()`
（27 个场景**全量**清点，双向：漏对拍会红、`COVERED` 里有 golden 没有的名字也会红）。
170 + 27 = **197 例全覆盖**，无 `defer` 项。

### 3.19 自然语言生成（prompt 组装 + 回复整形 + 路由面录制回放）的 golden 怎么复算（批次 3C-2）

```bash
cd graph-builder-java
node parity/dump-generate.js \
  --node-repo=/lqh/code/graph-builder \
  --work-dir=/tmp/gb-gen \
  --core-out=graph-builder-core/src/test/resources/parity/generate-golden.json \
  --routes-out=graph-builder-server/src/test/resources/parity/generate-routes-golden.json

# 刷完 golden 必须重跑两个字面量提取脚本（它们**生成整个 Java 文件**）
python3 parity/emit-generate-prompt.py
python3 parity/emit-org-document-generator.py
```

一次跑出**两份子集**（同 §3.16–§3.18：`--core-out` 与 `--routes-out` 必须一起给）。
生成器共 **824 行**，约 0.4 秒跑完。已实测**换一个不同的 `--work-dir` 连跑两遍逐字节相同**
（`/tmp/gb-gen` 与 `/tmp/gb-gen2` 的两份产物 md5 一致）。

| 输出 | 段 | 用例数 | 体积 | md5 |
| --- | --- | --- | --- | --- |
| `generate-golden.json`（core） | A `prompt` 46 / B `system` 11 / C `parse` 56 | **113** | 213KB / 892 行 | `8086e54ff27727c4a2afeeb7167fff28` |
| `generate-routes-golden.json`（server） | D `routes` 56 | **56** | 291KB / 689 行 | `57813cdb2b7d40488d5cdbe850d2ca39` |

另附 14 份模板夹具（`templates` 字段，core 全带、routes 只带用得上的 4 份——
35KB 的 `v4Real` 是仓库里真实的 `data/graph-builder-templates/template.intent.v4.json`，
不往 routes 那份里复制）、`registry`、`routeTemplateSpecs`（`[{assetId, template}]`，
`template` ∈ `generic`/`valid`/`ig`/`v4`/`null`/`"corrupt"`）与三个全局字段
`llmCallCount` / `llmSystems` / `llmOpts`。

#### A–C 段不需要沙箱，D 段需要

与 §3.17 的 `dump-graphaudit.js` 不同：`buildGeneratePrompt` 与 `generateOrgDocument`
**本来就在 `routes/org-graph.js` 的 `module.exports` 里**，所以 A/B/C 三段直接 `require` 真路由调用即可，
不需要「往副本尾部 append 一行 `module.exports.__derive`」那套追加导出的手法。
B/C 段靠这两个函数的**第三个形参 `llmCall`** 注入：B 段用一个只记录 `(prompt, system)`
就返回 `'{}'` 的假回调把 system 抓出来，C 段用它喂回复文本。

D 段仍需沙箱：copy `routes/org-graph.js` 到 `workDir`、symlink `tools` / `config` / `node_modules`、
并在 **require 路由之前**用 `require.cache` 顶掉 `tools/llm-client.js`（路由 require 时就解构了
`callLLMJson` / `getLLMRoute`，晚了顶不掉）。

#### 录制回放的验收口径（Phase 3 的第一次落地）

`docs/00-migration-plan.md` Phase 3 把 AI 链路的验收方式改成「录制 LLM 响应 + fixture 回放」，
因为模型的自由文本产物**不可确定性对拍**。但这句话必须划清楚边界：

- **假 LLM 把每次调用记成 `{prompt, system, opts, reply, throws}`**。`reply` / `throws`
  是「录制」的部分（由生成器逐场景设定），`prompt` / `system` / `opts` 是「回放后要逐字回比」的部分。
- Java 侧的 `GenerateRoutes.StubLlm` 是**纯数据驱动**的：按 golden 的 `llmCalls[]` 次序消费
  `reply` / `throws`，同时把实际收到的 `(prompt, system, options)` 记下来比对。
  ⇒ **「哪个场景喂了哪段回复」不由 Java 测试代码决定**，两侧不可能因各自手写夹具而互相掩盖。
- `@AfterAll` 除双向覆盖守卫外，另跑**模型调用总量守卫**：`llmCallCount`（累计调用次数）、
  `llmSystems`（system 去重集，含 `null`——通用模板不给 system）、`llmOpts`（opts 去重集）。
  这三个是**全局**字段而不是逐场景字段，专门用来抓「某条分支悄悄多调/少调了一次模型」。
- `llmOpts` 的比对要过 #168 的折算口径（Node 透传原值、Java 只有 `int`），
  5 项折成 4 项（`1234` 与 `1234.7` 同值）——这本身就是台账要登记的分叉面。

#### 两个不可对拍量的处理

- **`generated_at`**：它是 `new Date().toISOString()`。生成器把「**真的匹配 ISO 毫秒格式**的」
  擦成 `<iso>`，并**分别记两个计数**：`generatedAtSeen`（出现次数）与 `generatedAtIso`（合法 ISO 次数）。
  为什么要两个：`generateMetadataHasGeneratedAt` 场景里回复自带 `generated_at:'OLD'`，
  `Object.assign` 会把时钟值**覆盖回来**但**键位不动** ⇒ `seen=1 / iso=0`。
  只擦值不计数，就看不出「Java 把 `generated_at` 放在了错误的位置」或「格式写错了」。
  Java 侧走真实时钟（`Clock.systemUTC()`），按同一规则擦与计数。
- **V8 的 TypeError 文案**：模型回标量时 Node 抛 `Cannot create property 'document_id' on number`。
  文案不是契约，两侧都折成 `<internal>`，只钉**状态码 500** 与 `error.code == ORG_GRAPH_ERROR`。

#### 五个「裸模板」用例是字面量的唯一来源

`GeneratePrompt.java` 与 `OrgDocumentGenerator.java` 里有 170 多行中文 prompt 文案、
四句各一百多字的 system prompt 与几 KB 的 few-shot JSON。**这些常量不是手抄的**：
`parity/emit-generate-prompt.py`（573 行）与 `parity/emit-org-document-generator.py`（289 行）
**生成整个 Java 文件**，素材是 golden 里五个「裸模板」用例——
`textV4Incremental` / `textIgIncremental` / `textV4Create` / `textIgCreate` / `textGeneric`
用的模板**只有** `template_id` + `template_version`，没有 `name` / `node_types` / `edge_types`，
于是那几段 prompt **只剩静态文案与固定 few-shot**，可以整段切片提取。

提取脚本内嵌的断言（防「复制粘贴时切错边界」）：四句 system **两两不同**、
通用模板的 system 是 `undefined`、few-shot 的七键顺序、
`v4i[len(head)] == '- {"id":"X"}'` 这类切片边界、
以及 **create 分支尾部自带一句 `lines.push('')`**（切片必须含它，少一行整段就错位）。
连注释里的用例数都从 golden 的 `caseCounts` 取，**不写死**——加了用例忘了改注释是常态。

⚠ **重算顺序是先 `dump-generate.js` 刷 golden、再跑这两个提取脚本**；
⚠ **手改那两个 `.java` 会在下次重跑提取脚本时被覆盖**，要改就改脚本。

#### 14 份模板夹具里最容易被删掉的两份

`noVersion`（缺 `template_version`）与 `noId`（缺 `template_id`）是**本轮补的**，
起因是反向验证时 `putUnlessUndefined → 无条件 set` **居然是绿的**：
原来 12 份夹具**全都带** `template_id` + `template_version`，
「`JSON.stringify` 丢掉值为 `undefined` 的键」这条语义**没有任何输入能激活**。
补了两份缺键模板与 5 个用例（prompt 44→**46** / parse 53→**56**）之后，
`GeneratePrompt` 与 `OrgDocumentGenerator` 两处的 `putUnlessUndefined` **都红了**。
补夹具时 **routes golden 的 md5 未变**（`routeTemplatesUsed` 只收 D 段真正用到的 4 份）。

`valid` 那份同样不能删：它是**唯一能过 X6 `validateTemplate` 的**模板，
`success:true` 的主路径（`generateSuccessTrue` 等 4 个场景）全靠它——
`validateGraph(template, graph)` **先校验模板**，模板不合法就只返回模板错误，
于是合成模板必须 X6 合法才拍得到 `success:true`。

#### 反向验证（16 处红 + 1 处经证明等价）

每处单独改一个常量/一行，跑对应的测试类，**必须红**；改完立刻还原并复核 md5。

| 变异 | 结果 |
| --- | --- |
| `NEARBY_LIMIT` 40 → **41** | `GeneratePromptTest` **3 红**（相近节点投影的截断长度） |
| `V4_NEARBY_JSON_LIMIT` 400 → **399** | `GeneratePromptTest` **2 红**（V4 增量分支截整串的码元数） |
| V4 与 IG 两份 `SAFE_KEYS` **互换** | `GeneratePromptTest` **3 红**（白名单键集不同：V4 收字符串**与数组**共 8 键、IG 只收字符串共 7 键） |
| create 分支尾部**去掉那句空行** | `GeneratePromptTest` **5 红**（V4 / IG / 通用三条新建分支的 prompt 全错位） |
| 边 few-shot 的 `properties` **加回 `name`** | `GeneratePromptTest` **3 红**——Node 的两个对象字面量**刻意不对称**（节点 `{name:'...'}`、边 `{}`），「顺手统一」就红 |
| `joinElement` 对 `null` 返回 **`"null"`** | `GeneratePromptTest` **3 红**（`[null,5].join('/')` 是 `"/5"`，`lines.join('\n')` 对 undefined 描述出**空行**） |
| `OrgDocumentGenerator.putUnlessUndefined` → **无条件 `set`** | **2 红**（补 `noVersion` / `noId` 夹具**之前是绿的**，见上） |
| `GeneratePrompt.putUnlessUndefined` → **无条件 `set`** | **3 红**（同上，few-shot 的 `asset_id` / `template_ref` 两键） |
| `lastIndexOf('}')` → **`indexOf('}')`** | `GenerateParseTest` **6 红**（`nestedBraces` / `proseAroundBraces` / `braceInsideString` / `fullValidDocument` …） |
| `parseReply` 用宽松的 **`Json.read`** 替 `Json.parseStrict` | `GenerateParseTest` **3 红**（`emptyReply` 与 `twoObjects`：Jackson 的 `readTree` 对空串给 `MissingNode`、对 `{"a":1} {"b":2}` 只读第一个，两处都比 `JSON.parse` 宽松） |
| V4 **增量**那句 system 换成**新建**那句 | `GenerateSystemPromptTest` **2 红**（`assertExactlySixDistinctSystems` + 对应用例）——这就是提取脚本要断言「四句两两不同」的原因 |
| `GenerateService` 把 **LLM 路由检查与 description 检查对调** | `GenerateEndpointTest` **2 红**（`llmAvailabilityAndOrder`：`generateNoLlmRouteNoDescription` 从 503 变 400） |
| `DEFAULT_MAX_TOKENS` 8000 → **8192** | `GenerateEndpointTest` **9 红**（`maxTokens` 一组全红 + 所有假值回落场景） |
| metadata 合并顺序换成 **`source` 在前** | `GenerateEndpointTest` **8 红**（`Object.assign` 的键序即契约） |
| 校验跑 **`wire`** 而不是 `effective` | `GenerateEndpointTest` **2 红**（`generateLlmArrayReply`：数组上没有补齐的 `nodes`/`edges`） |
| 响应 `document` 写 **`effective`** 而不是 `wire` | `GenerateEndpointTest` **2 红**（同上，#171 那对拆分两侧都承重） |
| `JsonValues.jsTrim` → **`String.trim()`** | **绿（等价变异）**：本批 golden 的 56 条回复**全是 ASCII 空白**，宽空白集（U+00A0 / U+3000 / U+FEFF / U+2028 …）在这批数据上不可分辨。判据是「宽空白集契约由 `GraphQualityToolsPlaceholderTest` 单独钉住（#148）」，不是本批的盲区 |

**16 处红 + 1 处经证明等价**。⚠ 其中两处**一开始是绿的**，这不是「变异太弱」而是**夹具退化**——
补输入之后立刻变红。教训与 §3.18 末尾那三条同源：**反向验证跑绿时必须先怀疑夹具，
而不是先怀疑变异**。

**Java 侧的三个 core 对拍类 + 一个 server 端点类各自持有覆盖守卫**（同 §3.16–§3.18 的纪律）：
`assertSectionSize` 既比 golden 自带的 `caseCounts`、也比夹具里写死的常量；
`assertSectionCovered` 保证**每个**用例都被断言过；server 侧用 `assertCovered()`
（56 个场景**全量**清点，双向：漏对拍会红、`COVERED` 里有 golden 没有的名字也会红）
+ `assertLlmTotals()`（三个全局字段）。113 + 56 = **169 例全覆盖**，
唯一的 `NOT_APPLICABLE` 是 `nonStringReply`（#169，Java 的类型系统里不存在这种输入）。

`generateWrongMethod`（golden 里唯一一条 **GET**，Node 落到路由表末尾的
`ORG_GRAPH_ROUTE_NOT_FOUND` 404）**不打控制器**：控制器不是 MVC 装配，
打过去只会得到 200，反而掩盖「映射缺失」。改成用反射断言 `OrgGraphController.generate`
只有 `@PostMapping("/generate")`、没有 `@GetMapping` / 裸 `@RequestMapping`（**结构等价物**），
再单独 `markCovered` 登记覆盖。

### 3.20 抽取地基与 `/extract` 路由面（分块 / 摘要 / 断点缓存 / 进度表 / `/extract-progress` / `/extract`）的 golden 怎么复算（批次 3D-1a + **3D-3**）

```bash
cd graph-builder-java
node parity/dump-extract.js \
  --node-repo=/lqh/code/graph-builder \
  --work-dir=/tmp/gb-ext \
  --core-out=graph-builder-core/src/test/resources/parity/extract-golden.json \
  --routes-out=graph-builder-server/src/test/resources/parity/extract-routes-golden.json
```

一次跑出**两份子集**（同 §3.16–§3.19：`--core-out` 与 `--routes-out` 必须一起给）。
生成器共 725 → **1351 行**（批次 3D-3 新增 F 段），约 1.5 秒跑完。
已实测**换一个不同的 `--work-dir` 连跑两遍逐字节相同**。

| 输出 | 段 | 用例数 | 体积 | md5 |
| --- | --- | --- | --- | --- |
| `extract-golden.json`（core） | A `chunk` 57 / B `digest` 24 | **81** | 124KB / 775 行 | `bbce06ee2ad5074edb644317013fb054`（**3D-3 后一字未动**） |
| `extract-routes-golden.json`（server，3D-1a） | C `cache` 36 / D `progress` 18 / E `routes` 12 | **66** | 68KB / 1214 行 | `33072f6ecd4dbeb01e09f8cdde6d8e49` |
| `extract-routes-golden.json`（server，**+3D-3**） | C 36 / D 18 / E 12 / **F `extract` 96** | **162** | **730KB / 3142 行** | **`dc6722ae7a2ebbc47082c626fd9a6cf0`** |

B 段的 24 例里有 **3 个布尔结论键**（`pipeCollisionSame` / `maxChunksSensitive` /
`chunkModeSensitive`）——它们不是用例，而是 `buildExtractDigest` 的三条**性质**：
分隔符 `\|` 会不会撞车、`maxChunks` 与 `chunkMode` 各自是否真的进摘要。
把「性质」写进 golden 而不是只在 Java 侧断言，是为了让 Node 那边改了摘要口径时
golden 自己会先红。

server golden 另带一批**全局量**：`registry` / `template`（E 段的资产与模板夹具）、
`cacheDirRel`（`data/graphs/org/custom/asset-a/drafts/extract-cache`）、
`cacheSteps` / `progressSteps` / `routeSteps`（三段的**有序步骤清单**，
以 `JSON.stringify` 后的字符串存放，Java 侧再解一层）、`cacheDigests`（`a` / `b`）、
`extractCacheTtlMs`（604800000）、`progressBase`（1767225600000）、`progressTtlMs`（1800000），
以及一份 B 段的**副本** `digest`——它撑的是 server 面的**自足守卫**：
`ExtractCacheStoreTest.constantsMatchGolden` 拿 core 的 `ExtractDigests.build` 复算同一个摘要，
证明「缓存文件名的来源」在两个模块里是同一件事，而**不跨模块共用夹具**。

#### 生成器本轮改成「全声明式」（关键决策，也是 3D-3 的前提）

C/D/E 三段原先只记**结果**、不记**入参**，Java 侧只能照生成器源码手抄夹具——
这正是台账 **#167** 那条盲区的温床（golden 记「结果」，而生成器里的「脚本」不会自动进 golden）。
现在三段把**脚本本身**也写进 golden：

| 段 | golden 里新增的字段 | Java 侧的解释器 |
| --- | --- | --- |
| C `cache` | 每例 `prepare` + `script` | `ExtractRoutes.prepareCacheDir` / `ExtractRoutes.runCacheOp` |
| D `progress` | `set` 步记全 5 个实参 `{op,at,jobId,completed,total,phase,extra}`；`get` 步记 `{op,jobId,at,result,keys,updatedAtOffset}` | `ExtractProgressRegistryTest` 逐步解释 |
| E `routes` | 每例 `setup`（`[{op:'set',at,jobId,…}]`，`at` 是**相对真实时钟的偏移**） | `TestClock.offsetBy(at)` → `registry.set(…)` → `TestClock.system()` |

`extra` 存的是 `JSON.stringify` 后的串（`undefined` 用哨兵 `__undef__`），
Java 侧 `ExtractRoutes.extraOf` 再解一层成 `ObjectNode`。

C 段的**算子表**（生成器断言每例**恰好一个** call 算子）：

| 算子 | 参数 | 语义 |
| --- | --- | --- |
| `mkdir` | — | 建缓存目录（不打桩，真建） |
| `write` | `name?` / `text` | 往缓存目录写一个文件；`name` 缺省 = `<DIGEST_A>.json` |
| `utimes` | `name?` / `ageMs` | mtime 钉成「相对现在的偏移」；`name` 缺省 = 目录里全部文件 |
| `utimesAt` | `name?` / `atMs` | mtime 钉成**绝对**毫秒 |
| `read` | `digest` | 调 `readExtractCheckpoint`（`digest` ∈ `a` / `b`） |
| `upsert` | `digest` / `entry` | 调 `upsertExtractCheckpoint` |
| `prune` | `atMs?` | 调 `pruneExtractCache`；`atMs` 非零时**打桩 `Date.now`** |

#### 六处生成器脚本事故（都是 harness bug，不是 Node 产品语义）

| # | 事故 | 修法 |
| --- | --- | --- |
| 1 | `prepare && prepare.write` 的真值判定**吃掉了 `write:''`** ⇒ `readEmptyFile` 从没写过空文件，只是把 `readCorrupt` 重跑一遍 | 一律用 `prepare.write !== undefined`（同 §4.2：空串是有效输入） |
| 2 | `pruneDeletesStale` 当时目录里**根本没有 `.json`** ⇒ 返回 0，与用例名完全不符 | 先 `write` 一个再整体钉旧 ⇒ 返回 1；顺带钉住「超期的**非** `.json` 必须留下」 |
| 3 | `pruneMixedFreshAndStale` 去 `utimesSync` **上一步已删掉**的文件 ⇒ 抛 ENOENT（golden 记 `throws`），「一新一旧只删旧的」主路径**零覆盖** | 两份都重新写出来 ⇒ 返回 1 |
| 4 | 文件名带换行（`stale.json\n`）两侧口径不同：JS 的 `/\.json$/` 无 `m` 只认输入末尾，**Java 的 `$` 还认「末尾换行之前」** | 新增 `pruneNewlineInNameIsNotJson`；Java 侧写 `\.json\z`（台账 **#174**） |
| 5 | prune 的 TTL 两侧（恰好 7 天 / 超 1 毫秒）用**相对**偏移踩不到 | 新增 `pruneExactTtlBoundaryKept` / `pruneExactTtlPlusOneDeleted`：`utimesAt` + `prune.atMs` 把 mtime 与 now **都**钉成绝对值（`PRUNE_BASE=1767225600000`） |
| 6 | `entry` 缺 `entities` / 缺 `total`、`docId` 缺失或是对象、大写扩展名——这几条语义**没有输入** | 新增 `upsertUndefinedEntitiesDropped` / `upsertUndefinedTotalDropsPrevTotal` / `upsertMissingDocId` / `upsertObjectDocId` / `pruneUppercaseExtensionKept` |

#### A 段本轮补的 15 例（42 → 57）

`defaultMaxBlocksCaps` · `sentenceFullWidthSemicolon` · `sentenceFullWidthExclamation` ·
`sentenceFullWidthQuestion` · `sentenceAsciiSemicolon` · `sentenceAsciiPeriod` ·
`softBoundaryAsciiComma` · `softBoundaryDun` · `softBoundarySpace` ·
`listMarkerDigitsMidLine` · `listMarkerFullWidthParenMidLine` · `floatMaxLenHardCutNoIndex` ·
`stringMaxLenBoundaryConcat` · `nbspIsTrimmed` · `ideographicSpaceSplitsParagraph`

补这 15 例的**直接原因是反向验证跑绿**（见下）：`maxBlocks` 的默认值、句子边界集里的 `；`、
列表正则的**行内**匹配、以及小数 `maxLen` 走进硬切分支，这四条路径原先**一例都没激活**。

#### 必须钉住的 Node 语义（都由 golden 钉住，实现细节见各类注释）

- `maxLen\|\|2400` / `overlap\|\|200` / `maxBlocks\|\|10` 是 **JS 真值判定**：`0` / `''` / `null` / `NaN` 都回落。
- `remaining[j]` 的 `j` 必须是**规范数组下标**字符串（`^(?:0\|[1-9][0-9]*)$`，长度 ≤ 9）才取到字符
  ⇒ `40.7` → `"40.7"` → `undefined`，所以**小数 `maxLen` 恒走「找不到边界 → 硬切」**。
- `bestCut = j + 1` 在 `j` 是字符串时是**字符串拼接**（`'40' + 1 === '401'`），
  随后 `slice(0,'401')` 折回 401 ⇒ 整段剩余**一次推完**（`stringMaxLenBoundaryConcat` = 1 块 241 字符）。
- `slice` 两端必须先 `ToIntegerOrInfinity` **再**做偏移运算：`slice(-5.9)` 是倒数第 **5** 个字符，
  不是第 6 个（顺序颠倒会让 `floatMaxLen` 红——本轮就是这么抓到的）。
- `prev.slice(-overlap)`：`overlap===0` ⇒ `slice(-0)===slice(0)` ⇒ **整个 prev**；`overlap<0` ⇒ `slice(\|overlap\|)`。
- 段落循环末尾的 `blocks.slice(0, maxBlocks)` 是**唯一真正生效的上限**（循环内两处提前退出与它等价，见下面的等价表）。
- 列表正则 `/^[-*•]\|\d+[.)）]/` 的**第二个分支没有 `^` 锚** ⇒ 必须用 `Matcher.find()`，
  不是 `lookingAt()` / `matches()`。
- 所有 `trim()` 走 `JsonValues.jsTrim`（JS 宽空白集认 U+00A0 / U+3000，`String.trim()` 不认）。
- `readExtractCheckpoint` 的三重守卫 `!parsed \|\| typeof parsed !== 'object' \|\| !parsed.docs`
  一律回 `null` 而**不抛**；`docs:{}` 是**真值**（算有缓存），`docs:null` / 缺失才算没有。
- `upsertExtractCheckpoint`：`prev` 没 `docs` ⇒ **整份丢弃**回骨架
  `{digest,total,docs:{},gleaned:{},updatedAt:''}`；有 `docs` ⇒ **自定义键与既有键位全保**
  （`total` 覆盖保位、`updatedAt` 缺失时追加末尾）。`kind==='glean'` 落 `gleaned`，其余落 `docs`。
  落盘是 `JSON.stringify` 的紧凑形态、**无末尾换行**。
- `routes/org-graph.js` 是 `'use strict'` ⇒ `checkpoint.docs[id]=…` 遇到非对象抛 TypeError → **500**（台账 **#175**）。
- `pruneExtractCache`：目录不存在 ⇒ `0`；`/\.json$/` **大小写敏感**；单文件异常**吞掉**；
  `Date.now()-mtimeMs > 7d` 是**严格** `>`。
- `setExtractProgress` = `Object.assign({completed,total,phase:phase\|\|'extracting',updatedAt:Date.now()}, extra\|\|{})`：
  **整对象覆盖**（漏带 `gleanTotal` 会把它抹掉）；`completed` / `total` **不做任何强制转换**；
  Map 键用**原值**（`set(123)` 之后 `get('123')` 查不到）。
- `getExtractProgress`：`Date.now()-updatedAt > 30*60*1000` 严格 `>` ⇒ **顺手删掉**并返回 null；
  否则返回**同一个对象引用**（不做防御性拷贝——进度条要读中间态）。
- `GET /extract-progress`：`String(url.searchParams.get('jobId')\|\|'')` ⇒ 缺参数 / 空参数都折成 `""`
  然后 **404**（**不是 400**，与 `/deploy-progress` 的 `ASSET_REQUIRED` 口径**相反**）；
  响应套标准 `{success,data}`；`phase` 有**双重默认**（registry 一次、路由一次，
  第二次是给 `extra` 里带 `phase:''` 兜底）；`gleanTotal` 为 `undefined` 时**整键消失**；
  `updatedAt` 与 `extra` 的其它键**永不外泄**。

#### 三处不可对拍量

- **`upsert` 的 `updatedAt`** = `new Date().toISOString()`：生成器擦成 `<iso>` 并**分别记 seen / iso
  两个计数**（只擦值不计数，把它写成 `Instant.toString()` 的 6/9 位小数也会是绿的）。
- **`prune` 的 `Date.now()` 与文件 `mtime`**：生成器用 `utimesSync` 显式钉 mtime
  （`ageMs` / `atMs` 进 golden），Java 侧用 `Files.setLastModifiedTime` 钉同一个偏移；
  TTL 两侧那两例把 now **也**钉成绝对值（打桩 `Date.now`）。
- **进度表的 30 分钟 TTL**：生成器**打桩了 `Date.now`**，golden 记 `progressBase` + 每步的 `at` 偏移，
  Java 侧用 `ExtractRoutes.TestClock` 喂同一个绝对值。E 段的 `setup.at` 是**相对真实时钟的偏移**
  （端点走 Spring 装配，不能整体钉死时钟）。

#### 反向验证：**44 处红 + 5 处经证明等价**

| 变异 | 结果 |
| --- | --- |
| **分块常量**：`maxLen` 默认 2400→2401 / `overlap` 200→199 / `maxBlocks` 10→11 | 各红（`ExtractChunkerTest`） |
| **句子边界集**去 `；` / 去 `！`；**软边界集**去 `、` | 各红 |
| **JS 语义**：`slice` 不做 `ToIntegerOrInfinity` / `slice(-overlap)`→`slice(0,overlap)` / `charAtJs` 不校验规范下标 / `j+1` 不做字符串拼接 / `jsTrim`→`String.trim()` / 假值回落改成「只有 `null` 才回落」 | 各红 |
| **控制流**：末尾 `blocks.slice(0,maxBlocks)` 删掉 / `foundBoundary` 两支互换 / 表格·列表形态切换不 flush | 各红 |
| **列表正则** `find()`→`lookingAt()` | 红（第二个分支没有 `^` 锚，只有 `find()` 才认行内匹配） |
| **摘要**：分隔符 `\|`→`:` / `chunkMode\|\|'sent'` 的默认值改掉 | 各红 |
| **缓存 read/upsert**：`read` 的 `!docs` 守卫删掉 / `upsert` 的 `prev.docs` 守卫删掉 / `glean`·`docs` 两桶互换 / 骨架键序把 `updatedAt` 提前 / `gleaned` 补位守卫删掉 / `assignUnlessUndefined`→无条件 `set(null)` / `ensureDir` 删掉 / 写盘改 pretty / `docId` 不走 `String()` | 各红 |
| **prune**：TTL 7d→8d / `\.json\z`→`\.json$` / `\.json\z` 加 `CASE_INSENSITIVE` / `> TTL`→`>= TTL` / 目录不存在时抛 / 不再吞单文件异常 | 各红 |
| **进度表**：TTL `>`→`>=` / `DEFAULT_PHASE` 改掉 / `set` 改成与旧记录合并 / `phase\|\|'extracting'` 的默认去掉 / `extra` 合并到 `updatedAt` **之前**（键序变） / `key()` 的数字归一去掉 / 过期时不删条目 | 各红 |
| **路由面**：响应 `gleanTotal` 无条件写 `null` / `phase` 双重默认去掉 / `jobId` 不折空串 / `data` 的 `jobId` 挪到最后 | 各红 |

另有 **4 处变异作废**（`JsonValues.jsTrim(` 改名成不存在的方法 / 删掉 catch 块 /
键序改了个寂寞的等价改写 / `if(false){` 花括号 hack）——前三处是编译错，
已分别改成 `throw error` 与「真换序」重跑取红；第四处的等价面已由别处覆盖。

**5 处跑绿且已证明等价**（判据逐条给出，不是「变异太弱」）：

| 变异 | 判据 |
| --- | --- |
| `prev.length() > numOverlap` → `>=` | 只在 `prev.length() === overlap` 时有别。而 `prev` 就是刚 `flush()` 出去的 `current.trim()`，`current` 由「已 trim 的段落 + `\n\n`」拼成、**永不含首尾空白** ⇒ `prev.length() === current.length` ⇒ 触发 flush 的 `current.length()+p.length()+2 > maxLen` 与 `tail.length()+p.length()+2 <= maxLen` **互斥** ⇒ 两支都落到 `current = p` |
| 段落循环 `blocks.size() >= numMaxBlocks` → `>` | 块只追加，末尾 `blocks.slice(0,maxBlocks)` 保留前 N 个 ⇒ 输出恒同。该 slice 本身由上一张表的 RED 钉住 |
| `pushHard` 的 `while` 去掉 `blocks.size() < numMaxBlocks` | 同上 |
| `prune` 的文件名排序去掉 | `pruned` 计数与最终盘上状态都**与顺序无关**（单文件异常被吞）。排序只为可复现 |
| `read` 的 `isObject(parsed)` 守卫删掉 | Jackson 里 `IntNode` / `TextNode` / `BooleanNode` / `NullNode` / `ArrayNode` 的 `.get("docs")` 全返回 `null`、`MissingNode.get` 返回 `MissingNode`，而 `JsonValues.truthy` 对两者都是 false ⇒ 与 Node 的 `typeof !== 'object'` **同结论**。保留它是为了逐字镜像 Node 的三段守卫 |

⚠ **首轮 13 处变异有 4 处跑绿，全部是夹具退化**（不是变异太弱）。第二轮又逮到 3 处
（`\.json\z` vs `$` / prune TTL 恰好相等 / `assignUnlessUndefined`）。
补齐 15 个 A 段例 + 9 个 C 段例后**全部转红**。
这是 §3.18 / §3.19 之后**第三次**撞上同一条教训：**反向验证跑绿时先怀疑夹具，
不要先怀疑变异**。

**覆盖守卫**：core 两个类在 `@AfterAll` 里调 `ExtractGolden.assertSectionSize` +
`assertSectionCovered`；server 三个类各自 guard **自己那一段**（`cache` / `progress` / `routes`）——
`ExtractRoutes.COVERED` 是**类级静态** map、三个测试类共用，段名不同所以不会串。
`assertSectionCovered` 是**双向**的（漏拍 / 多拍都红）；C/D/E 三段另跑 `assertStepOrder`
（它们是**有序脚本**，后一步依赖前一步留下的盘上 / 内存状态，把 `@Order` 写乱或漏跑一步都会红）。
81 + 66 = **147 例全覆盖**，无 `defer` 项。
**批次 3D-3 之后是 81 + 162 = 243 例全覆盖**（F 段 96 例由 `ExtractEndpointTest` 一个类 guard）。

#### F 段（批次 3D-3）：`/extract` 路由面 **96 例 / 11 个断言面**

`parity/dump-extract.js` 725 → **1351 行**，新增 F 段：驱动**真实路由副本**跑
`POST /api/org-graph/extract`，把响应与盘上状态一起记进 `extract-routes-golden.json`。
每例记 **11 个断言面**——HTTP 状态 / `data` 的**键序** / `entities` / `relations` / `stats` /
`resume` / `mode` / `sourceModel` / `validation` / `cacheAfter` / `progressAfter`。
Java 侧 `ExtractEndpointTest` 用**一个 `@Test`** 按 golden 顺序跑完 96 例
（顺序即契约：断点缓存与进度表都是有状态的），`@AfterAll` 跑
`assertSectionSize("extract")` + `assertSectionCovered("extract")` 双向守卫。

**八条口径（都是本轮实测踩出来的，改夹具前先读）**：

| # | 口径 | 为什么 |
| --- | --- | --- |
| 1 | **摘要键 ≠ 缓存目录** ⇒ `cacheAfter` 必须**遍历全部资产** | `buildExtractDigest(asset,…)` 用请求里的**原始 asset 值**（缺省是空串），而 `readExtractCheckpoint(a,…)` / `pruneExtractCache(a)` 用**解析后的资产目录** ⇒ 「不带 `asset`」的请求摘要键是 `sha1(''\|…)`、文件却落在注册表第一个资产的目录下。只快照「当前资产」会漏掉跨资产落盘 |
| 2 | **整引擎打桩，不是 `_callLLM` 打桩** | `GraphExtractor` 是 `final` 的（30 个方法被 `graphextractor-golden.json` 的 381 例逐字钉住）⇒ **无法子类化**。Node 侧生成器就是把 `tools/graph-extractor.js` 在 `require.cache` 里整体换掉；Java 侧对应新 SPI `ExtractEngineFactory` + 测试桩 `ScriptedEngines`。若只在 `_callLLM` 层打桩，路由面用例会被内核行为污染，**3D-2b（内核）与 3D-3（路由）两批语料的边界就糊了** |
| 3 | **`scrubIsoAny` 按值形状擦**，不是 C 段那个只认 `updatedAt` 键名的 `scrubIso`；且**擦除与计数必须一起做** | F 段的 ISO 时间戳出现在多个键位（`stats` / `sourceModel` / 缓存条目）。只擦值不计数，把时间戳写成 `Instant.toString()` 的 6/9 位小数也会是绿的（与 #199 同一类盲区） |
| 4 | **F 段跑独立沙箱 `<workDir>/f/`**（自己的 `data/`） | 与 A–E 段完全隔离 ⇒ **core 子集 md5 一字未动**（`bbce06ee…`）。F 段的夹具树要铺模板 + 注册表，若与 C/E 段共用 `data/` 会互相污染 |
| 5 | **两个桩必须在 `require(路由副本)` 之前装进 `require.cache`** | `tools/graph-extractor.js` 与 `tools/llm-client.js` 都是路由在 `require` 时就抓住引用的 ⇒ 晚一步塞桩，路由拿到的还是真实现（症状是 golden 里出现真模型调用的不确定输出） |
| 6 | **`extractTemplateSentinel` 比 `extractTemplates` 多包一层引号**（存的是 `compact(哨兵)`） | Java 侧要先 `Json.read(...).asText()` 才拿得到哨兵名；直接当字符串比会带上引号而恒不匹配 |
| 7 | **夹具顺序：先铺模板，后跑 `AssetRegistryStore.migrateAssetTemplates()`** | 这一步等价于 Node `require` 时的 `migrateRegistryAssetTemplates()`（给缺 `starter_graph` 的私有模板补空图并**回写**）。顺序颠倒会多出一条 `STARTER_GRAPH_INVALID`，而且**只在这一批用例里出现** |
| 8 | **`progressAfter` 的回读判据是 `String(body.jobId) !== ''`，与路由自己的 `String(body.jobId \|\| '')` 不是同一个口径** | `jobId:0` 在前者算「有」、在后者算「无」⇒ 路由**不写**进度表，而夹具**仍去回读**（读到 404）。别在夹具里抹平这条差异——`jobIdFalsyZeroWritesNoProgress` 这一例就是专门钉它的 |

#### 反向验证（批次 3D-3）：**30 处变异 → 首轮 23 RED + 7 GREEN → 补 5 例后 27 RED + 3 GREEN**

30 处变异全部打在 `ExtractService.java` 上，跑在 `/tmp` 的**一次性副本**里
（主仓工作树一行都不动，沿用 #201 的纪律：还原后必须 `touch`，且**一次只能有一个变异进程**）。

**4 处「缺用例」的 GREEN 已补 5 例 golden 杀掉**（补例后复验全红）：

| 变异 | 补的用例 | 判据 |
| --- | --- | --- |
| `M2` `chunkOverlap` 400→0 | `paragraphOverlapUsesTrailingChars`（5×1500 字段落） | 块长从 `[3002,3404,1902]` 变成别的 ⇒ 红。段落模式下 overlap 取的是**上一块尾部字符**，只有「段落本身长于 maxLen」才触发 |
| `M24` `tabularFlagToChunker`（`isTabular` 恒传 false） | `tabularHardCutAlignsToLineEnd`（`b.csv` + HARD 内容）与 `plainHardCutUsesSentenceBoundary`（`b.txt`，同内容）**成对** | 同一份内容、只差扩展名：表格走**行边界**硬切得 `[3000,2501]`，非表格走**句子边界**得 `[3501,2000]`。⚠ 必须成对——只留一例时「两种切法都退化成硬切」也会绿。HARD = `'数'.repeat(999)+'\n'` ×3 + `'功'.repeat(500)+'。'+'能'.repeat(2000)`（行尾 `\n` 在 2999、`。` 在 3500） |
| `M15` `tabularDollar`（`\z` → `$`） | `isTabularTrailingNewlineIsNotTabular`（`fileName:'a.csv\n'`） | 摘要与 `a.csv.bak` **相同**（`b73cd9f4…`）、与 `a.csv` **不同**（`2a67fc0f…`）⇒ 直接钉住「末尾换行不算表格」。与 #174（`prune` 的 `\.json\z`）同源：Java 的 `$` 还认「末尾换行之前」，JS 非 multiline 的 `$` 只认串尾 |
| `M25` `jobIdTruthy`（改成 `!== undefined`） | `jobIdFalsyZeroWritesNoProgress`（`jobId:0`） | `progressAfter.status` 必须是 **404**。这条同时钉住上面第 8 条口径 |

**3 处 GREEN 登记为台账 #202–#204**（判据见 §7.19），**零真实盲区**。
这是 §3.18 / §3.19 / §3.20 / §3.22 之后**第七次**撞上同一条教训：
**反向验证跑绿时先怀疑夹具，不要先怀疑变异**。

**覆盖守卫**：F 段的 96 例由 `ExtractEndpointTest` 一个类 guard（`CASE_COUNTS` 里写死
`"extract", 96`，与 golden 的 `caseCounts` **双向**比对）。

### 3.21 源模型构建与路径前缀建树的 golden 怎么复算（批次 3D-1b）

```bash
cd graph-builder-java
node parity/dump-sourcebuild.js \
  --node-repo=/lqh/code/graph-builder \
  --out=/tmp/sourcebuild/golden.json \
  --core-out=graph-builder-core/src/test/resources/parity/sourcebuild-golden.json
```

只产**一份** golden（这一批全在 `core`，没有路由面）。生成器共 **976 行**，约 0.1 秒跑完，
**不需要 `--work-dir`**——四个被测函数都是纯函数，零 I/O、零沙箱。
已实测连跑两遍逐字节相同（md5 `eaa7c00b6143f4efcf7890a2147cb160`）。

| 输出 | 段 | 用例数 | 体积 | md5 |
| --- | --- | --- | --- | --- |
| `sourcebuild-golden.json`（core） | A `fromRows` 60 / B `fromPathRows` 36 / C `validate` 20 / D `pathTree` 74 / E `normalize` 28 | **218** | 664KB / 905 行 | `eaa7c00b6143f4efcf7890a2147cb160` |

**全声明式**（沿用 §3.20 的口径）：每例把**入参**一起记进 golden——`args` 是
`JSON.stringify` 后的紧凑串，Java 侧 `SourceBuildGolden.args(section,name)` 解析出来直接喂给被测方法，
**不手抄任何夹具** ⇒ 生成器改了用例，Java 侧不可能「照旧绿」。
本批 218 例**零个 `throws`**：四个函数对任何入参都不抛（`options === undefined` 与 `null`
一律回落 `{}`，生成器对两者存的都是 `"null"`）。

#### 三个夹具约定

| 约定 | 做法 | 为什么 |
| --- | --- | --- |
| **模板哨兵** | `args.template === '@template:v4'` 时，生成器换成真实 `template.intent.v4.json` 调 Node，**golden 里存的是哨兵串**；Java 侧解析完 `args` 再把哨兵换成 `fixtures/template.intent.v4.json` | 35KB 的模板不逐用例复制进 golden，两侧读的是**同一份字节** |
| **时钟归一** | `SourceBuildGolden.normalize` 把两侧的 ISO 时间戳（`\d{4}-…\.\d{3}Z`）折成 `"<ts>"` | Node 侧 `Date` 被钉成 `FIXED_NOW`、Java 侧走真实 `Timestamps.now()`，`importedAt` / `generatedAt` 注定不同 |
| **不归一的例外** | 4 例走 `assertCaseRaw`（**逐字**全比）：`fromRows.importedAtExplicit` / `fromPathRows.importedAtExplicit` / `normalize.sourceFileImportedAtExplicit` / `normalize.idempotentOnFullModel` | 归一会把「显式传入的时间戳」一起吃掉；这 4 例恰恰要证明 `opts.importedAt \|\| new Date()` 走的是**真值分支**、原值透传 |

golden 另带一批**全局量**（都是 `JSON.stringify` 后的紧凑串），Java 侧
`SourceModelFromRowsTest.globalsMatchNodeExports` / `detectedColumnsMatchGolden` 逐一对拍：
`columnKeys`（18 个规范字段名）· `defaultColumns` · `schemaVersion`（2）· `idFormatSource`
（`/^[0-9A-Za-z_-]{1,32}$/` 的字面量）· `renderableStatus` · `detectIdTreeColumns` ·
`detectPathTreeColumns` · `minPathColumns`（只有两列时其余 16 列回落 `__key` 虚拟列）·
`pathHeaders` / `idHeaders` · `generatedFuncIdOfSegmentsJoin` · `fixedNow` · `templateSentinel` ·
`caseCounts`（含 `total`，由 `assertTotal` 双向守卫）。
把「列探测的产物」也存进 golden 是为了让 D 段的输入**可复核**：`PATH_COLUMNS` / `MIN_PATH_COLUMNS`
不是手写的，是 `detectPathTreeColumns(headers)` 的真实返回值。

#### E 段（`normalize` 本体）为什么必须存在

A/B/C/D 四个函数都**各自返回一个新的对象字面量**再交给 `normalize`，从不把 `opts.pending` 传下去
（golden `fromRows.pendingPassthrough` 就是把这条钉住：传了 `pending:{schema:1,batchId:'b1',items:[{id:1}]}`，
产物仍是三键回落）。于是 `normalize` 里两条最容易被 Java 写错的口径在 A/B/C/D 里**完全不可观察**：

1. **`Object.assign` 的键序**——目标是**默认字面量**、源覆盖上去，默认键**留在原位**、
   源里多出来的键**追加到末尾**（#178）；
2. **pending 已存在时不补键**——只补非数组的 `items`；数组整体透传（#179）。

第 2 条不是学究细节：草稿源模型是**落盘后再 normalize** 的（`routes/org-graph.js` 的
`loadDraftSourceModel`），而 `review-apply` 用 `canonicalDigest` / `pendingDigest` 判 `sourceChanged`
——摘要一变就等于「用户改了源表」，会把已应用的审核项重新走一遍冲突检测。
E 段 28 例把 `normalize` 当成**一等被测函数**打，顺带钉住了「顶层键的位置取决于模型原本有没有那个键」
（`Object.assign({}, model)` 先铺模型自己的键，之后 `next.schema = 2` 是**追加**）。

#### D 段本轮修掉的 9 个「用例名与内容不符」

`dump-sourcebuild.js` 首版有 9 例**是空测**——用例名声称要钉某条语义，但输入压根激活不了它。
判据来自 §3.20 末尾那条纪律：**每条新用例都该能做一次反向验证**。

| 用例 | 为什么是空测 | 修法 |
| --- | --- | --- |
| `rootNeverGetsScenes` · `sceneIsJsonStringOfSingleElementArray` · `sceneTypeInference` · `sceneOmittedForNonIntentLeaf` · `sceneBindingsOnlyWhenCapability` | 都传 `template: null` ⇒ `declaredByType` 为空 ⇒ `declared` 回落成默认集 `[title,node_role,menu,scope_in,func_id]`，**里面没有 `scenes`** ⇒ 场景块整段跳过，`sceneCount` 恒 0 | 五例改挂 `TEMPLATE_SENTINEL`（v4 模板给 DOMAIN/CATEGORY/LEAF 都声明了 `scenes`，唯独 ROOT 没有）；**另加** `scenesRequireTemplateDeclaration` 把「没模板 ⇒ 不挂场景」这条**反面**单独钉住 |
| `descriptionOmittedWhenEmpty` · `navigationTermsOmittedWhenEmpty` | 同上：默认声明集里也没有 `description` / `navigation_terms` ⇒ 无论值空不空都不落键 | 改挂 `TEMPLATE_SENTINEL`，并**各加一个正面例** `descriptionEmittedWhenPresent` / `navigationTermsEmittedWhenPresent`（只有「省略」没有「落键」等于没测） |
| `capabilityStopwordsDoNotRegister` | 输入是 `'无;-'`，而能力码走的是 **`splitComma`** ⇒ 整串是**一个** token，既不等于停用词 `无` 也不等于 `-` ⇒ 它**登记成功了**，与用例名相反 | 输入改成 `'无，-，CAP1，n/a'`（真停用词被滤掉、只剩 CAP1）；原输入**另立一例** `capabilitySemicolonIsNotASeparator` 钉住「分号不是能力码的分隔符」 |
| `intentExplicitFalseOnLeaf` · `sceneOmittedForNonIntentLeaf` | `intent = !hasChildren \|\| !!(record && record.intentExplicit === true)` ⇒ **叶子恒为意图**，显式写「否」被 `!hasChildren` 短路掉。两例的产物里 `intentCount` 是 1、场景块**照挂**，与用例名相反 | 改名 `intentExplicitFalseOnLeafIsIgnored` / `sceneStillEmittedForExplicitlyFalseLeaf`；**另加** `intentExplicitFalseOnNonLeaf` / `sceneOmittedForNonIntentNonLeaf` 钉住「显式否**只在非叶子上**生效」 |

D 段因此 66 → **74** 例，A 段 57 → **60** 例（另 3 例见下面的反向验证）。

#### 反向验证：**49 处 RED + 5 处等价变异**

每处单独改一处语义 → 只跑这 5 个新测试类（约 13 秒/处）→ 记录红绿 → 还原。

| 面 | 处数 | 代表 |
| --- | --- | --- |
| 路径切段与列映射 | 5 | `PATH_SEPARATOR` 去掉全角 `＞`；`normalizeColumnMap` 缺失列回落空串而不是 `__key`；列守卫只查 `pathColumn`；`hasRelationColumns` 去掉（**等价**） |
| JS 取值口径 | 4 | `text()` 退回 `asText().trim()`；`objectKeysOf` 对字符串不取下标；`canonicalIndex` 上限 9→10；`jsText` 的 `jsTrim` 退回 `String.trim()` |
| `fromRows` 的三态与行号 | 4 | `rowNumber` index+2→1；三态判定顺序（去重提到格式之前）；`matches()`→`find()`；`rawCopy` 只拷已知列 |
| `fromPathRows` | 4 | 合成行 `normalizeRow(input,0)`→`(input,1)`；orphan 插在节点之前；`generatedFuncId` 种子分隔符 `>`→`/`；`origin` 默认 `path-tree`→`import`；删死分支（**等价**） |
| `normalize` | 2 | `derived` 退回「先拷源再补默认」；`pending` 重新注入 `schema`/`batchId` |
| `validate` | 3 | 不跳过 `synthesized`；`SCHEMA_ID_MISSING` 不再 `return`；去重索引不登记非法 ID；该 finding 也带 `funcId` 键 |
| 路径树节点面 | 9 | `nodeIdOf` 种子 `join("/")`→`join(">")`；`confidence` 0.9→0.95；`confidence` 写成三元（int 被提升成 `1.0`）；`DEFAULT_DECLARED` 加 `scenes`；`intent` 改成「显式 false 也压掉叶子」；节点类型深度 1→2；`provenance.rowNumber` 写 0；`provenance.mode` 写 `id-tree`；`scope_in` 用祖先 funcId |
| 路径树文档面 | 8 | `document_id` 与**行数**绑定；`asset_id` 一律回落；`setUnlessMissing` 改成总写 `null`；`fileName` 缺省改空串；`metadata.source` / `idColumn`·`pathColumn` / `document_version`；`skippedRows` 的重复路径分支不计数 |
| 路径树 stats 与边面 | 8 | `stats` 的 `relations` 提前写；九键里 `capabilityCount` 与 `sceneCount` 换位；`typeCounts` 落键前排序（丢插入序）；`relations` 六键换序；`menu` 用 `/` 拼；`has_child` 边 ID 掺进父路径；边 `confidence` 写 0.9；无向对去重改成有向 |
| 能力表与关系解析 | 3 | `referencedBy` 用 `node.funcId` 而不是 `record.funcId`；`source` 键挪到 `referencedBy` 之后；`pathResolveTarget` 的兜底改成「逐段下走、匹配不到退回首段」 |
| 等价变异（**实测绿**） | 5 | `addPathRelation` 的 `target == null` 分支删掉（不可达，#182）；ROOT 的 `scope_in` 也走 `ancestorTitlesOf`（根的祖先表本来就是 `[]`）；边端点 `idBySegments.get(segmentKey(...))`→`nodeIdOf(node)`（同一个映射的两个读法）；`fromPathRows` 的死分支（#181）；`hasRelationColumns` 守卫（与逐列的 `columns.x ? … : []` 重复） |

⚠ **首轮有 5 处跑绿，全部是 golden 缺例**（不是变异太弱），补齐后**全部转红**——
这是 §3.18 / §3.19 / §3.20 之后**第四次**撞上同一条教训：
**反向验证跑绿时先怀疑夹具，不要先怀疑变异**。

| 跑绿的变异 | 缺的是什么输入 | 补的用例 |
| --- | --- | --- |
| `canonicalIndex` 上限 9→10 | 没有「行是字符串 + 列名是 10 位数字」的输入 | `fromRows.rowScalarWithHugeIndexColumn` |
| `fromRows` 三态判定顺序 | A 段没有「两行同一个**非法** ID」 | `fromRows.rowStatusDuplicateInvalidId` |
| `matches()`→`find()` | 没有尾部带 NEL（U+0085）的 ID | `fromRows.rowStatusIdWithNelTerminator` |
| `referencedBy` 用 `node.funcId` | 能力表 4 例的 ID 要么合法要么为空，两种取值恰好相同 | `pathTree.capabilityReferencedByUsesRawCellId`（ID **非法**时两者才分叉） |
| `pathResolveTarget` 退回首段 | 关系列的路径引用要么精确命中、要么首段也不存在 | `pathTree.relationPathFallbackRequiresExactMatch`（首段存在、整串不存在） |

**覆盖守卫**：4 个测试类各在 `@AfterAll` 里调 `SourceBuildGolden.assertSectionSize` +
`assertSectionCovered`（**双向**：golden 里有没拍的会红、Java 拍了 golden 里没有的也会红），
`assertTotal` 另守 `caseCounts.total` 与五段之和。60 + 36 + 20 + 74 + 28 = **218 例全覆盖**，无 `defer` 项。
本批**没有有序脚本段**（四段都是纯函数），因此不需要 §3.20 的 `assertStepOrder`。

### 3.22 `GraphExtractor`（确定性内核 + LLM 编排）的 golden 怎么复算（批次 3D-2a + 3D-2b）

```bash
cd graph-builder-java
node parity/dump-graphextractor.js \
  --node-repo=/lqh/code/graph-builder \
  --out=/tmp/gx/a.json \
  --core-out=graph-builder-core/src/test/resources/parity/graphextractor-golden.json
```

只产**一份** golden（两批全在 `core`，没有路由面）。生成器 **2772 行**，不到 1 秒跑完，
**不需要 `--work-dir`**——A–J 十段的 23 个方法全是纯函数（零 I/O、零模型、零时钟、零随机），
K–R 八段的 7 个出网方法**也不真出网**：生成器给 Node 的 `_callLLM` 换上一个按 `script`
逐条 pop 的假实现，Java 侧 `GraphExtractorNetwork.RecordingOffline` 是**同一份脚本**的解释器
⇒ 两侧喂的是同一串字节，没有「录制环境漂移」，也就没有临时目录要清。
已实测连跑两遍逐字节相同（md5 `bf06ef1d5511716cb34147816c63584a`）。

| 输出 | 段 | 用例数 | 体积 | md5 |
| --- | --- | --- | --- | --- |
| `graphextractor-golden.json`（core） | A `nameNorm` 42 / B `coerce` 38 / C `parse` 23 / D `prompt` 11 / E `resolve` 24 / F `rename` 34 / G `endpoints` 14 / H `fields` 29 / I `orphans` 18 / J `ancestor` 21 ‖ K `llmCall` 18 / L `batch` 9 / M `pipeline` 12 / N `content` 4 / O `resumable` 19 / P `crossChunk` 16 / Q `repair` 24 / R `concurrency` 25 | **381** | 742KB / 2705 行 | `bf06ef1d5511716cb34147816c63584a` |

> ⚠ **SPI 改造后的现状**：K 段两条离线用例（`offlineBranchSendsSystemAndUser` /
> `offlineBranchSkipsFalsySystem`）连同十条 `result` 里的空 `"offline":[]` 记录面一起从语料删除
> ⇒ 现在 **K 段 16 例 / 总例数 379**，`caseCounts`、`GraphExtractorGolden.CASE_COUNTS` 与
> `CASE_TOTAL` 同步收窄；下表与下文的「18 例 / 381 例」是当时的口径。

> **`‖` 左边是 3D-2a 的十段（254 例）**，右边是 **3D-2b 新增的八段（127 例）**。
> A–J 里只有 **3 例**因反向验证需要被改写（`content.rawEntityCountFeedsEntitiesExtracted` /
> `resumable.gleanCheckpointReusedWithoutLlm` / `repair.noHasChildInSchemaFallsBackToCategoryDomain`，
> 三处都是**空测**，见下文），其余 **251 例字节不动**。

十八段与被测方法一一对应（`args.op` 就是分派键，Java 侧十八个对拍类全是**解释器**，不手抄入参）：

| 段 | `args.op`（例数） | Node 方法（`tools/graph-extractor.js`） |
| --- | --- | --- |
| A `nameNorm` | `normalizeEntityName` 18 / `stripCommonSuffix` 9 / `matchType` 15 | `_normalizeEntityName:583` / `_stripCommonSuffix:599` / `_matchType:395` |
| B `coerce` | `coerceEntity` 23 / `coerceRelation` 6 / `salvageObjects` 9 | `_coerceEntity:512` / `_coerceRelation:537` / `_salvageObjects:551` |
| C `parse` | `parseExtractionResult` 23（**8 例带 logs**） | `_parseExtractionResult:470` |
| D `prompt` | `extractionSystemPrompt` 2 / `buildExtractionPrompt` 9 | `_extractionSystemPrompt:388` / `_buildExtractionPrompt:411` |
| E `resolve` | `resolveEntities` 17 / `detectAndResolveConflicts` 7 | `_resolveEntities:603` / `_detectAndResolveConflicts:1626`。⚠ `_mergeEntity:645` **没有独立 op**，由这两段的就地改写钉住（它是唯一被外部调用的 `void` 合并原语） |
| F `rename` | `normalizeMergedNames` 9 / `repairMojibakeNames` 11 / `promotePathParents` 4 / `promoteTopLevelDomains` 6 / `enforceRootUniqueness` 4（**21 例带 logs**） | `:771` / `:1033` / `:1003` / `:815` / `:1262` |
| G `endpoints` | `enforceRelationEndpoints` 9 / `alignRelationEndpoints` 5（**8 例带 logs**） | `_enforceRelationEndpoints:673` / `_alignRelationEndpoints:738` |
| H `fields` | `fillFieldsFromPaths` 20 / `dropFilenameEntities` 9（**15 例带 logs**） | `_fillFieldsFromPaths:1488` / `_dropFilenameEntities:1455` |
| I `orphans` | `attachOrphansFromPaths` 18（**14 例带 logs**） | `_attachOrphansFromPaths:1290` |
| J `ancestor` | `dropRedundantAncestorEdges` 21（**13 例带 logs**） | `_dropRedundantAncestorEdges:854` |
| K `llmCall` | `callLLM` 18（**6 例是 `throws`**，其余 12 例同时记 `https` 与 `offline` 两条通道） | `_callLLM:1766` |
| L `batch` | `extractBatch` 9（**4 例带 logs**） | `_extractBatch:362` |
| M `pipeline` | `runExtraction` 12（**11 例带 logs**） | `_runExtraction:62` |
| N `content` | `extractFromContent` 4（**2 例带 logs**，1 例 `throws`） | `extractFromContent:154` |
| O `resumable` | `extractFromDocsResumable` 19（**14 例带 logs**，7 例带 `sleeps`，7 例的 `hooks` 非空，1 例 `throws`） | `extractFromDocsResumable:186` |
| P `crossChunk` | `discoverCrossChunkRelations` 16（**5 例带 logs**） | `_discoverCrossChunkRelations:1677` |
| Q `repair` | `repairOrphansAndGaps` 24（**17 例带 logs**） | `_repairOrphansAndGaps:1091` |
| R `concurrency` | `clampConcurrency` 18 / `gleaningEnabled` 7（**唯一不记 `opts` 的一段**，口径见下） | `extractFromDocsResumable:201` 的 `var concurrency = …` / `_runExtraction:69` 的 `if (opts.gleaning !== false)` |

**全声明式**（沿用 §3.20 / §3.21 的口径）：每例把**入参**一起记进 golden，`args` 是
`JSON.stringify` 后的紧凑串，Java 侧 `GraphExtractorGolden.args(section,name)` 解析出来直接喂给被测方法。
A–J 的 254 例**零个 `throws`**：23 个确定性方法对任何入参都不抛——连 `_parseExtractionResult` 都把
解析失败折成 `parseError` 字段而不是抛（三条出口的键序见 §4 的表）。
K–R 的 127 例里有 **8 个 `throws`**（`llmCall` 6 + `content` 1 + `resumable` 1），
⚠ `throws` 是**记录级**的键（与 `result` 互斥、平级），不是 `result` 里的字段。

#### 四个夹具约定（前两条是本批新增的）

| 约定 | 做法 | 为什么 |
| --- | --- | --- |
| **`opts` 与 `args` 必须分开存** | 每例除 `args` 外另记一份 `opts`——**实际用来 `new GraphExtractor(options)` 的那份 options**。生成器由 `ge()` 把 options 推进 `SEEN_OPTIONS`、`rec()` 在 fn 跑完后用 `encodeOptions`（引用反查 `SCHEMA_BY_REFERENCE`）折成哨兵写入；一条用例里出现**两套** options 直接抛错 | 被测方法会**就地改写入参**，而 `resolveArgs` 只做浅拷贝 ⇒ 若把 options 塞进 `args` 一起存，fn 跑完再序列化记下的是**后置状态**，Java 侧就会拿「被改过的 options」去构造被测对象。这条是**结构性**的，不是洁癖 |
| **options 哨兵** | `@schema:v4`（真实 `template.intent.v4.json` 派生的 `entityTypes` / `relationTypes` / `rootTitle`）· `@schema:hasChildOnly`（关系表只留 `has_child`）· `@schema:none`（不传 schema ⇒ 回落常量表） | 35KB 的 v4 模板不逐用例复制进 golden；两侧读的是**同一份字节**（`fixtures/template.intent.v4.json`） |
| **`args.typeMap` 哨兵** | `matchType` 的 15 例把第二参记成 `@table:entityTypes` / `@table:relationTypes` / `@schema:v4` | Node 有**两套**常量类型表，且值形状不同：`ENTITY_TYPES` 是 `{desc, examples}`、`RELATION_TYPES` 是 `{desc, example}`（**单复数不同** ⇒ prompt 里拼出来的文案也不同）。没有哨兵时 Java 侧只能**按用例名猜**用哪张表——实测**猜错过一条**（`matchTypeCompactDashUnderscore` 打的是**关系表**） |
| **顶层全局量** | `defaultBatch`（`parse` 段的默认 batch）· 三个哨兵字面量 · `entityTypesDefault` / `relationTypesDefault`（两张常量表**全文**）· `v4EntityTypes` / `v4RelationTypes` / `hasChildOnlyRelations` · `rootTitleV4`（`手机银行`）· `fixedNow` · `caseCounts`（含 `total`） | 把「常量表本身」也存进 golden ⇒ Java 侧 `assertConstants()` 逐字对拍，两张表里**任何一处 `desc` / `examples` 文案**被改动都会红；`assertTotal` 另守 `caseCounts.total == 十段之和 == 254` |

#### `logs` 也是断言，且要**双侧擦除**

C/F/G/H/I/J 六段共 **79 例**带 `logs`：Java 侧把 `GraphExtractor.LogSink`（默认落
`System.Logger`）换成收集器，逐条与 golden 比；生成器同样把 Node 的 `console.log` 收进数组。
两侧各做**两种擦除**，因为这两处文案注定不同：

- `<syntax>`——`_repairMojibakeNames` 构造通配正则失败时，Node 打 JS 的 `SyntaxError` 文案、
  Java 打 `PatternSyntaxException` 文案 ⇒ `eraseSyntax` 把整段折成 `<syntax>`；
- `<parse-error>`——`_parseExtractionResult` 的失败分支带 `err.message`（`JSON.parse` vs
  `Json.parseStrict` 的文案不同）⇒ `eraseParseError` 同理。

⚠ 比对必须走 `Json.stringify` 而不能用 `Json.write`：`_coerceEntity` 的
`confidence = Math.min(1, Math.max(0, e.confidence \|\| 0.7))` 遇到 `'abc'` 会算出 **NaN**，
`JSON.stringify(NaN)` 写成 **`null`**，而 Jackson 会写成 `"NaN"`（#188）。

#### 第五次「跑绿先怀疑夹具」：**28 处「预期 RED 却 GREEN」（v1 21 + v2 7）**

首轮（v1）反向验证 **73 处变异**：46 处 RED + 6 处等价 GREEN 符合预期（**52 处**），
**21 处预期 RED 却跑绿**；修好夹具与验证环境之后的**干净重跑（v2，83 处变异）又照出 7 处**。
两轮逐个查证后分成四类，**没有一处是「变异太弱」**——这是 §3.18 / §3.19 / §3.20 / §3.21 之后
**第五次**撞上同一条纪律。

**(a) v1 的 15 处是 golden 空测**（用例名声称要钉某条语义，输入压根激活不了它）。
下表列出其中 12 处的代表用例与修法；另 3 处（`H5` 文件名包含门槛 `0.6→0.5`、
`J7` 深度②前缀段数少算一层、`J8` `maxDepth` 门槛 `1→2`）由**同一批**夹具改动一并转红
（v2 的干净重跑已实测这三处都是 RED）：

| 用例 | 为什么是空测 | 修法 |
| --- | --- | --- |
| `coerce.entityMenuTruncatedTo120` | menu 只有 **72** 字符 ⇒ `slice(0,120)` 根本不截断，`MENU_LIMIT` 改 121 照样绿 | menu 换成 `'手机银行>' + '段'.repeat(130)`（135 字符，截后正好 120） |
| `coerce.entityMenuLeadingDelimiterIgnored` | `'>账户'` 切完只剩 **1 段**，被 `segments.size() >= 2` 兜住 ⇒ `indexOf('>') > 0` 改 `>= 0` 观察不到 | **新增** `entityMenuLeadingDelimiterWithTwoSegments`（`'>甲>乙'`，两段但仍不建 `fields`） |
| `resolve.*`（置信度并列） | 语料里没有「置信度相同**且两条描述都非空**」的对 ⇒ `_mergeEntity` 的 `>` 改 `>=` 观察不到 | **新增** `equalConfidenceKeepsExistingDescription` |
| `rename.mergedNamesWideSeparators` | 用的是 `｜` / `．`（本来就**显式列在**分隔符集里）⇒ 宽空白集没被覆盖 | **新增** `mergedNamesWideSpaceSeparator`（U+3000） |
| `rename.mergedNamesPicksRichestFields` | 两个候选评分 **0 vs 3**，不并列 ⇒ `fieldScore` 的 `>` 改 `>=` 观察不到 | **新增** `mergedNamesTieKeepsFirstCanon`（两边都只有 `fields.menu` ⇒ 都是 2 分） |
| `rename.mojibakeWildcardLengthLadder` | 第 **2** 级就唯一命中 ⇒ 阶梯上限 6→5 观察不到 | **新增** `mojibakeWildcardLadderReachesSix`（`'甲乙丙丁戊己 庚辛壬癸子'`：≤5 级都歧义、第 6 级唯一） |
| `fields.fillDeepestAncestorChainWins` | 最深那条是**最后一行且无尾换行**，被 `pathRe` 的**尾先行断言**挡掉 ⇒ 压根没进索引 | 末尾补一行 `['尾']`；现在 `scope_in` 真是 `["手机银行","账户"]` |
| `fields.fillOverlongPathCellIgnored` | 30 字的段超出 `pathRe` 的 `{1,20}` ⇒ **整条路径不匹配**，`length > 120` 那行 `continue` 从没执行过 | 改成 `new Array(8).join('长'.repeat(18) + '>') + '末'`（8 段 / 134 字符：能匹配、且 >120） |
| `fields.dropFilenameSecondChunkIdIgnored` | 第一个 doc 的 base 只有 **1 字符**，被「归一后 <4」提前返回 ⇒ `break` 在不在都一样 | 两个 doc 都改成 4 字 base（`甲文件名.docx#chunk1` / `乙文件名.docx#chunk2`） |
| `fields.dropFilenameShortBaseIgnored` | base `'ab'` 只有 2 字符，`<4` 与 `<3` **都真** ⇒ 门槛改 3 观察不到 | 改成 `'abc'`（恰 3 字符）；**另留** `dropFilenameShorterBaseIgnored`（`'ab'`）钉住 4 的门槛 |
| `orphans.alreadyOnTreeUntouched` | 去掉 `hasChildIn` 门禁后 `bestParent` **恰好**还是既有父级 ⇒ 产物不变 | **新增** `onTreeEntityNotReparented`（路径声明的父级 `明细查询` ≠ 既有父级 `账户`） |
| `orphans.loopGuardStopsAtEight` | 11 段塞进**一个单元格** ⇒ 超出 `{1,7}` 上限，`pathRe` 不匹配、`parentCount` 为空，整例空测 | 改成**跨 9 个单元格**接链（`一>二`…`九>十` + 尾行）；现在真是 8 条边 / 8 个占位实体 |

**(b) J 段两例把 Node 的模糊匹配方向写反了**（也是空测）：Node 的条件是
`parentName.indexOf(n) === 0`——找的是「**实体名 `n` 是路径段的前缀**」（LLM 给路径段起了短名），
不是反过来。原 `declaredParentFuzzyPrefixMatch` / `ambiguousFuzzyPrefixNotApplied` 的 `fuzzy`
恒为空集。已重写：前者实体 `首页` + menu `手机银行>首页（总览和列表页）>横幅`（**真发生重定向**）；
后者 `首页` 与 `首页总` **都是** `首页总览` 的前缀（歧义 ⇒ 不套用）。

**(c) 4 处是变异自身的设计缺陷**（不是夹具问题）：

| 变异 | 缺陷 | v2 的修法 |
| --- | --- | --- |
| `E1` 模糊基名门槛 4→3 | 门槛是**成对**的两处（建索引 `:976` + 查索引 `:958`），只改一处**等价** | 拆成 `E1a` / `E1b`（各改一处，预期 **GREEN**）+ `E1c`（两处同改，预期 **RED**，`count=2`） |
| `F5` ROOT 唯一守卫的 tie-break | 方向写反了（改完等于没改） | 改成 `left.compareTo(right)` |
| `G4` `align` 的原名索引失效 | 只改了 `source` 那一行，`target` 仍走原名索引 | 拆成 `G4a`（改 `target`，**RED**）+ `G4b`（改 `source`，语料里 source 的原名与归一名同值 ⇒ **等价 GREEN**） |
| `E4` 关系去重键序 `src::tgt::type` → `src::type::tgt` | v1 判成「等价」，**首轮 v2 报 RED**——但那是两个进程互相干扰的**假结果**；干净重跑确认是 **GREEN（等价）** | 维持「等价」判定，并给出判据：两种键序只在「**同一对端点、不同关系类型**」时才分叉，而 `detectAndResolveConflicts` 的去重是**按 key 是否已见过**判定，键序换位置不改变「是否碰撞」⇒ 语料里两种键序的碰撞集**同构**。真正能分辨它的是 3D-2b 的 `_discoverCrossChunkRelations`（它的键序是 `src::type::tgt`，与这里**不同**） |

**(d) v2 的干净重跑又照出 7 处**（`E1c` + `X1`–`X6`）：**5 处仍是 golden 空测**、
**2 处经证明是可证明等价**（不计入缺陷，登记进 §7.17 的台账）：

| 变异 | 首轮 | 查证 | 处置 |
| --- | --- | --- | --- |
| `E1c` 模糊基名门槛 `>= 4` → `>= 3`（两处同改） | GREEN | **双重缺陷**：① 变异脚本 `orig.replace(old, new, 1)` 只改了两处里的**第一处**（`count=2` 只用于校验、没用于全替换）；② 用例 `resolve.fuzzyMatchRequiresFourCharBase` 传的 `'甲系统'` 与 `'甲系统app'` 经 `_stripCommonSuffix`（正则锚在 `\z`、**只剥一次**）后基名分别是 `'甲'`（1 字符）与 `'甲系统'`（3 字符）：**既不相同、也都 < 4** ⇒ 门槛改 3 根本观察不到（走的是「基名不同 ⇒ 不并」那条路）。这条用例真正钉住的是「**后缀只剥一次**」，与它的名字不符 | 修脚本（`count > 1` 时**全替换**）+ 原内容改名 `fuzzyMatchStripsSuffixOnlyOnce`、`fuzzyMatchRequiresFourCharBase` 换成 `'甲乙丙'` + `'甲乙丙系统'`（两个基名**都是 3 字符且相同** ⇒ Node 的 `>= 4` 不并、改成 `>= 3` 就会并）⇒ **RED** |
| `X1` 补边的顶级段门禁失效（任何零关系实体都挂 ROOT） | GREEN | golden 空测：没有「游离功能**不是** menu 顶级段」的用例 ⇒ `topSegs.contains(exact)` 这道门禁从没被跨过 | 补 `orphans.nonTopSegmentOrphanNotAttachedToRoot`（ROOT 手机银行 + 账户 + `游离功能`）⇒ **RED** |
| `X3` 补边的 `relKeys` 去重失效（重复边照加） | GREEN | golden 空测：没有「两条路径解析到**同一** `childNorm`」的用例 | 补 `orphans.dashedTailSharesChildWithSibling`（`余额查询` 与 `账户-余额查询`）⇒ **RED** |
| `X5` 去冗余的 `menus` 改取首个而非末个 | GREEN | golden 空测：没有「**同名实体、menu 不同**」的用例 ⇒ `menus.put` 的覆盖语义不可观察 | 补 `ancestor.sameNameEntitiesLastMenuWins`（两个都叫 `账户`、menu 不同）⇒ **RED** |
| `X6` 去冗余的规则 0 改成「有 ROOT 入边就撤」 | GREEN | golden 空测：没有「target 本身就是**顶级段**」的用例 ⇒ 规则 0 的 `!topSegs.contains(target)` 门禁不可观察 | 补 `ancestor.rule0SkippedWhenTargetIsTopSegment`（`账户` 无 menu 但是 `明细` 的 menu 第 2 段）⇒ **RED** |
| `X2` 补边去掉 `entity != rootEntity` | GREEN | **可证明等价**：`rootEntity` 只在 `type == "ROOT"` 的实体里选，而同一分支上已经有 `!"ROOT".equals(orEmpty(entity.get("type")))` ⇒ 这是一道**死守卫**（照抄 Node，口径同 #181 / #182） | 归**等价变异**，登记 **#194** |
| `X4` 去冗余的 `nodeByName.putIfAbsent` → `put` | GREEN | **可证明等价**：`nodeByName` 的键就是 `jsStr(entity.get("name"))`，而它唯一的读法是 `jsStr(parentNode.get("name"))`（`GraphExtractor.java:2250` / `:2259` / `:2262`）⇒ 首个与末个同名实体的**名字必然相同**，取谁都一样 | 归**等价变异**，登记 **#195** |

**两轮合计 28 处「预期 RED 却 GREEN」（v1 21 + v2 7）**，按成因分四类：**golden 空测 20 处**
（v1 的 15 + v2 的 `E1c` / `X1` / `X3` / `X5` / `X6`）、**J 段把 Node 的模糊匹配方向写反 2 例**、
**变异自身的设计缺陷 4 处**（v1 的 (c)）、**可证明等价 2 处**（v2 的 `X2` / `X4`，非缺陷）。
golden 因此从 234 例涨到 **254 例**（+20）。

⚠ 这 7 处是**在修好验证环境之后**才照出来的：v1 与首轮 v2 都因为「两个变异进程互相干扰」
而给不出可信结论（(c) 那 4 处里也有一处是被干扰出来的假 RED）。
教训因此有两条：**跑绿先怀疑夹具**，以及**先确认验证环境本身没有并发写入**。

修完 (a)(b) 后 golden 从 234 例涨到 **249 例**（+15）；随后 v2 的干净重跑又照出 **5 处空测**（见 (d)），
再补 5 例（`E1c` 的 `resolve` +1 ⇒ **250 例**，`X1` / `X3` 的 `orphans` +2 与 `X5` / `X6` 的
`ancestor` +2 ⇒ **254 例**），md5 变为 `673f87af99549a0e86cb2a78da44f297`；
五份既有 golden 的 md5 **一字未动**。

#### 反向验证 v2（干净重跑）：**71 处 RED + 12 处等价变异**（共 83 处）

每处单独改一处语义 → 只跑这 10 个对拍类（56 个 `@Test`，约 15 秒/处）→ 记录红绿 → 还原。
⚠ 跑这一轮有两条**基础设施纪律**（都是本轮实测踩出来的）：

1. **一次只能有一个变异进程**。首轮 v2 与上一轮被中断的 v1 **同时在跑**，两个进程交替改写
   同一个 `GraphExtractor.java`、共用同一个 `target/`，产出 4 处**假结果**（3 处假 GREEN、
   1 处假 RED）。判据是日志里出现 **NUL 空洞**（两个 writer 的 offset 不同 ⇒ 文件被打成稀疏）。
   v2 重跑时改成**在 `/tmp` 的一次性副本里跑**，主仓库工作树一行都不动。
2. **「BUILD SUCCESS」不足以判定 GREEN**。`run_tests()` 另解析 surefire 的
   `Tests run: N`，要求 **`N >= 50`**（脚本里的 `EXPECT_MIN = 50`）；否则（`-Dtest` 没匹配上、
   测试没编译）一律不算绿。这条守卫正是为了堵住「假 GREEN」的第二个来源。
   ⚠ 门槛只能写成**下限**、不能写成 `N == 56`：`Tests run` 会**浮动**——正常是 56，
   但某个 `@AfterAll`（段大小守卫 / 覆盖守卫）失败时 JUnit 会额外记一条**容器级**合成条目 ⇒
   变成 57 或 58。写死等号会同时误判「真红」与「真绿」（本轮踩过）。

| 面 | 处数 | RED / 等价 | 代表变异 |
| --- | --- | --- | --- |
| A 名称归一与类型容错 | 4 | 4 / 0 | `A1` 尾标点 `\z`→`$`（NEL 会被误剥）· `A2` `JS_SPACES_RUN` 宽空白集→Java 窄 `\s` · `A3` `COMMON_SUFFIX` 去掉 `CASE_INSENSITIVE` |
| B 条目归一与截断抢救 | 8 | 8 / 0 | `B2` `MENU_LIMIT` 120→121 · `B5` `menu.indexOf('>') > 0`→`>= 0` · `B6` 关系键序 `type`/`target` 互换 · `B7` 抢救的形状过滤失效 |
| C 回包解析 | 4 | 4 / 0 | `C2` 末花括号不含进截取 · `C4` 名字长度上限 100→101 · `C1` `discardedTypeItems` 恒 0 |
| D prompt | 4 | 4 / 0 | `D1` system prompt 文案 · `D2` `PROMPT_CONTENT_LIMIT` 4000→4001 · `D3` `CONTEXT_ENTITY_LIMIT` 50→51 |
| E 归并与冲突 | 7 | 4 / 3 | `E1c` 模糊基名门槛 4→3（两处同改）· `E3` `mergeEntity` 置信度 `>`→`>=` · `E5` 冲突取最高置信度 `>`→`>=`。**等价 3**：`E1a` / `E1b`（成对门槛只改一处）、`E4`（键序换位，见 (c)） |
| F 改名与三条守卫 | 7 | 7 / 0 | `F2` 乱码长度阶梯 6→5 · `F5` ROOT 唯一守卫并列取末个 · `F7` 规范名评分 `>`→`>=` · `F3` `promotePathParents` 把末段也当父级 |
| G 端点守卫与对齐 | 6 | 5 / 1 | `G1` 自环守卫失效 · `G2` 换向修复支路关掉 · `G4a` `align` 的 target 原名索引失效。**等价 1**：`G4b`（语料里 source 的原名与归一名同值） |
| H 路径字段与文件名守卫 | 7 | 7 / 0 | `H1` `best` 取首个而非祖先链最深 · `H5` 文件名包含门槛 0.6→0.5 · `H6` 文件名守卫不 `break` · `H7` 短基名门槛 4→3 |
| I 孤儿补挂（含 `X1` / `X2` / `X3` / `X7`） | 15 | 14 / 1 | `I4` 环守卫 8→9 · `I9`「上级-尾段」门槛 2→5 · `X1` 顶级段门禁失效 · `X3` `relKeys` 去重失效。**等价 1**：`X2`（死守卫，#194） |
| J 去冗余祖先边（含 `X4` / `X5` / `X6`） | 15 | 14 / 1 | `J8` `maxDepth` 门槛 1→2 · `J12` 规则 2 的父级名比较用归一名 · `X5` `menus` 改取首个 · `X6` 规则 0 改成「有 ROOT 入边就撤」。**等价 1**：`X4`（`nodeByName` 只被按名读，#195） |
| 等价变异（预期就绿） | 6 | 0 / 6 | `EQ1` 补边 split 加 `filter(Boolean)` · `EQ2` 端点用归一名代替首见显示名 · `EQ3` 围栏语言标注大小写 · `EQ4` 单元格上限 120→121 · `EQ5` / `EQ6` 两处 `Map` 自然遍历序 |
| **合计** | **83** | **71 / 12** | 每处 RED 都由**具体的 golden 用例**指认（surefire 的失败方法名可回溯到段与用例名） |

**覆盖守卫**：10 个测试类各在 `@AfterAll` 里调 `assertSectionSize` + `assertSectionCovered`
（**双向**：golden 里有没拍的会红、Java 拍了 golden 里没有的也会红）；
`GraphExtractorNameNormTest.goldenGuardsAndConstants` 另调 `assertTotal` + `assertConstants`。
254 例全覆盖，无 `defer` 项。本批**没有有序脚本段**（十段都是纯函数），因此不需要 §3.20 的
`assertStepOrder`。
**3D-2b 之后守卫扩到 18 个测试类 / 381 例**，K–R 八段**是有序脚本段**（`calls` 的次序即契约：
首抽 → 补捞 → 跨块发现 → 孤儿与缺口修复），所以这一批把 §3.20 的**步序口径**接了过来，
另加 `GraphExtractorConcurrencyTest.guard()` 的 `assertExtractedExpressions()`（见下）。

`assertConstants()` 顺带**交叉验证了批次 3B-2 的 `AssetRules`**：golden 里的
`v4EntityTypes` / `v4RelationTypes` 是 Node `routes/org-graph.js:240` 那两个派生函数的
**真实输出**，Java 侧拿 `AssetRules.deriveEntityTypes` / `deriveRelationTypes` 重算后逐字比
⇒ 实测一致。也就是说这一批顺手给 3B-2 补了一条**它自己当时没有的**回归线。

#### K–R 八段的语料口径：假 `_callLLM` 的**脚本化回放**（批次 3D-2b）

Phase 3 规划写的是「录制 LLM 响应 + fixture 回放」，落地形态是**脚本化**而不是**录制**：
每例的 `args` 里带一份 `script`（字符串数组），Node 侧生成器把 `_callLLM` 换成
「按调用序 `shift()` 一条」的假实现，Java 侧 `GraphExtractorNetwork.RecordingOffline`
是**同一份脚本**的解释器。这样做的三点好处：

- **两侧喂的是同一串字节**，不存在「录制时的模型版本 / 网关 / 时间」漂移；
- 脚本项支持两种**非字符串应答**：`{error}`（抛异常，钉 `_callLLM` reject 后的重试与
  `failedDocs` 路径）与 `{undefined:true}`（回 `undefined`，钉「`content` 缺失时 resolve
  `undefined`」这条 Node 特有语义——Java 侧刻意**不**把 `null` 折成空串，因为空串会走
  `parseError` 分支，与 Node 的「TypeError → 同一分支但文案不同」分叉）；
- **`script` 长度必须与实际调用次数逐例相符**：多写就是「用例声称会发生的调用压根没发生」
  的空测。本轮用 `/tmp/gxcheck.py` 逐例核对 `calls` / `https` / `prompts` 的长度与 `script`
  长度，要求 **`OVER: 0` 且 `UNDER: 0`**（`M8` 那例首版就多写了一项 `'{"repairs":[]}'`
  ⇒ UNDER 1，已删）。⚠ 这条体检**不进 CI**，是本轮的生成期一次性核对，但口径值得复用。

**六个断言面**（出网方法只比 `out` 远远不够）：

| 面 | 位置 | 例数 | 钉什么 |
| --- | --- | --- | --- |
| `calls` | `result.calls` | **82**（L 9 / M 12 / N 3 / O 18 / P 16 / Q 24） | 每次出网的 prompt 全文 + `ChatOptions`（`maxTokens` / `temperature` / `topP`）⇒ **调用序与调用次数**都是契约 |
| `https` | `result.https` | **12**（K 段） | 公网通道的请求形状：`hostname` / `port` / `path` / `method` / `headers`（含 `Content-Length`）/ `body`（`model` / `max_tokens` / `temperature` / `reasoning_effort`） |
| `offline` | `result.offline` | **12**（K 段） | 离线通道的 `messages` 形状（system 为**假值**时不下发）+ `ChatOptions{8192, 0.2, null, 300000}` |
| `sleeps` | **记录级**（与 `result` 平级） | **7**（全在 O 段） | 退避间隔序列，全是 `[2000]`（解析失败 / 抛异常都歇 2s 重试一次）⇒ Java 侧 `Sleeper` 是记录器，**不真睡** |
| `throws` | **记录级** | **8**（K 6 / N 1 / O 1） | 抛出点的 `name` + `message`，含 `ROUTE_MISSING`（缺路由必须 reject，**不能**静默空串）与 `TIMEOUT_MESSAGE` |
| `hooks` | `result.hooks` | **18**（O 段，其中 **7** 例非空） | `extractFromDocsResumable` 的 `onDocDone` / `onGleanDone` 回调**次序**——断点续跑的进度语义全靠它 |

⚠ **`topP` 的坑（反向验证 K10 逮出来的）**：`RecordingOffline` 原先**完全不记** `ChatOptions`
的第三参 ⇒ 把 `null` 改成 `0.9d` 在 golden 里**不可见**（跑绿）。改成「**只在非 null 时追加**
`topP` 键」后，缺省用例的 golden **字节不变**（Node 侧压根不发 `top_p`，`OfflineChat` 也只在
`topP != null` 时才落键），只有真传了 `topP` 的用例多一个键。⚠ `OfflineChat` 已随内网信封删除，
这句话只解释 golden 里为什么没有 `top_p`，不代表现在还有第二条通道。这是**夹具记录面必须覆盖被测方法的
每一个出参**这条纪律的又一次印证。

#### ⚠ 并发口径**不可观测** ⇒ R 段改成机械抽取 Node 源码表达式（登记的偏离）

`extractFromDocsResumable` 的 worker 池宽度在 K–Q 七段的**任何**断言面上都观测不到：

- **不改调用序**——两侧都是按 doc 下标序发起（Java 对拍注入的还是**单线程 FIFO executor**
  `Runnable::run`）；
- **不改产物**——`_mergeEntity` 与守卫链都与执行序无关；
- **不改 `hooks`**——回调按 doc 完成序，而 FIFO executor 下完成序 == 提交序。

⇒ 两处变异（`O1`：`Number(x) || 3` 的 0 分支；`O2`：上限 `8 → 4`）**双双跑绿**，
而且**加多少功能用例都救不回来**。解法不是硬造并发时序（那必然 flaky，见 §7 #143 的教训），
而是把口径**从「行为对拍」降级成「源码表达式对拍」**——与 `parity/tables.js` 机械抽取
SheetJS SSF 内建表同法：

```js
const EXTRACTOR_SOURCE = fs.readFileSync(path.join(nodeRepo, 'tools', 'graph-extractor.js'), 'utf8');
const CONCURRENCY_MATCH = /var concurrency = (Math\.max\(1, Math\.min\(Number\(opts\.concurrency\) \|\| 3, 8\)\));/.exec(EXTRACTOR_SOURCE);
if (!CONCURRENCY_MATCH) throw new Error('Node 的并发口径变了…请同步 R 段');
const GLEANING_MATCH = /if \((opts\.gleaning !== false)\) \{/.exec(EXTRACTOR_SOURCE);
const nodeWorkerCount = new Function('opts', 'var concurrency = ' + CONCURRENCY_MATCH[1]
  + '; var n = 0; for (var w = 0; w < concurrency; w += 1) { n += 1; } return n;');
const nodeGleaningEnabled = new Function('opts', 'return ' + GLEANING_MATCH[1] + ';');
out.concurrencyExpr = CONCURRENCY_MATCH[1];
out.gleaningExpr = GLEANING_MATCH[1];
```

四点必须记牢：

- **记的是 worker 数，不是表达式求值结果**：`for (w = 0; w < concurrency; w++)` 真正起到的
  次数 = **`ceil` 之后的整数**（`2.5` 起 **3** 个），与 Java 的 `GraphExtractor.clampConcurrency`
  直接返回 `(int) Math.ceil(...)` 对齐。±Infinity 被 `Math.max/min` 夹在循环之前 ⇒ 不会挂死；
- **正则不匹配就 `throw`**：Node 改了那两行，生成器**立刻炸**而不是悄悄产出一份新 golden
  （这是「机械抽取」与「手抄常量」的本质差别）；
- ⚠ **`concurrencyExpr` / `gleaningExpr` 是纯字符串，不是 `compact()` 过的 JSON** ⇒
  Java 侧必须用 `GraphExtractorGolden.compact(key)` 读；用 `value(key)` 会走 `Json.read`
  从而抛 `Unrecognized token 'Math'`（**已踩过并修好**）；
- **18 例 clamp + 7 例 gleaning**：clamp 段 `absent / null / 0 / '' / false / 'abc' / {} / []`
  全落回 **3**；`-5 / true / 0.2 / 1` → **1**；`2.5` → **3**；`'4'` → 4；`[7]` → 7；`8` → 8；
  `9 / 100` → **8**。gleaning 段只有字面量 `false` 能关掉；`undefined / true / 0 / '' / null /
  'false'` 都算开（`!== false` 是**严格比较**）。
- R 段是**唯一不记 `opts` 的一段**（25 例都没有），因为它比的是 `opts → worker 数` 这个
  纯映射，不需要构造 `GraphExtractor`。

#### 第六次「跑绿先怀疑夹具」：3D-2b 的 **21 处「预期 RED 却 GREEN」**

首轮 72 处变异跑出 **51 RED + 21 GREEN**（`ANOMALY=0` / `SKIP=0`）。逐个查证后，
**没有一处是主代码写错**，分成五类：

| 类 | 处数 | 处置 |
| --- | --- | --- |
| **(a) golden 缺用例** | **14** | 补 14 个新例（`L2` / `M1` / `M3` / `M5` / `M6` / `M8` / `O5` / `O6` / `P5` / `Q8` / `Q14` / `Q19` 等），每例的关键设计见下表 |
| **(b) 既有空测** | **3** | `N1`：两个「账户」合并成 1、第 5 步又注入占位 ROOT ⇒ `rawEntityCount` 与 `entitiesExtracted` **恰好都是 2**（改成 3 raw → 2 resolved）；`O9`：首抽**恰好 3** 个实体 ⇒ 压根不进 `gleanDocs`，checkpoint 支路（含 `onGleanDone`）不执行（改成 2 实体后 `hooks` 里出现 `{"hook":"gleanDone",…}`）；`Q11`：用例名说「回落 CATEGORY+DOMAIN」但夹具只有 CATEGORY 父级（补一个 `账户条线`(DOMAIN) 并让 LLM 选它） |
| **(c) 不可观测量** | **2** | `O1` / `O2` ⇒ 新增 R 段 25 例（见上） |
| **(d) 夹具记录面不全** | **1** | `K10`（`topP`）⇒ 改 `RecordingOffline` |
| **(e) 可证明等价** | **3** | `M4` / `P7` / `Q12` ⇒ 登记 #196–#198，**不补例** |

补完后对 21 处子集复验：**18 RED + 3 GREEN**，剩下 3 处全是 (e) ⇒ **零真实盲区**。

**(a) 类里几例的关键设计**（「怎么造出一个能分辨的输入」比「补一例」难得多）：

| 用例 | 钉的变异 | 设计 |
| --- | --- | --- |
| `batch.failureLogUsesSliceStartIndex` | `L2` | `batchSize:2` + 3 块 + 第 **2** 批失败 ⇒ 日志必须是 `Batch 2 failed`（切片**起始下标**）；变异成 `i/batchSize` 会写 `Batch 1` |
| `pipeline.threeEntitiesSkipGleaning` | `M1` | 首抽**恰好 3** 个实体 ⇒ 不补捞（门禁是 `< 3`）；变异 `<= 3` 会多烧一次调用 |
| `pipeline.gleaningRelationKeyOrderIsSourceTypeTarget` | `M3` | pass1 边 `甲功能 has_child related_to`、pass2 边 `甲功能 related_to has_child`（**实体名故意取成关系类型名**）⇒ 只有键序是 `src::type::tgt` 时才不碰撞 |
| `pipeline.secondEnforceSwapsAfterAlignRewrite` | `M5` | 边端点写 `账户（总览）` / `余额查询（明细）`（实体真名是 `账户`(LEAF) / `余额查询`(CATEGORY)）⇒ 一次守卫因 `!st\|\|!tt` 原样保留、对齐重写成真名、**二次守卫换向** |
| `pipeline.attachCreatedEdgeRedirectedByAncestorGuard` | `M6` | 两块给出 `丙组>目标功能` 与 `甲组>乙组>目标功能` ⇒ 补边按频次选 `丙组`、去冗余规则 2 按 menu 倒数第二段**重定向**成 `乙组`（日志 `重定向 1 条`） |
| `pipeline.mergedNamesUnifiedBeforeResolve` | `M8` | `甲/乙`(带 menu, chunk1) + `甲 乙`(chunk2) + `甲/乙`(chunk3) ⇒ 正确顺序下 `sourceDoc` 拼成 `chunk1, chunk2, chunk3`。⚠ 首版**改不动**：`_detectAndResolveConflicts` 按归一名分组只留置信度最高者，会把「先归一 vs 先消解」的差异重新收拢 ⇒ 必须靠 `_mergeEntity` 的**来源拼接**才暴露 |
| `resumable.failedDocErrorTruncatedToTwoHundred` | `O5` | `'网关抖动'.repeat(63)` = **252** 字 ⇒ `slice(0,200)`；变异成 100 可辨 |
| `resumable.thrownThenParseErrorCarriesRetryPrefix` | `O6` | 首调**抛异常** + 重试**解析不出** ⇒ `failedDocs[0].error` = `解析失败(已重试): LLM 输出无法解析为实体 JSON: <syntax>` |
| `crossChunk.dedupKeyDoesNotLowerCaseType` | `P5` | 新哨兵 `@schema:miniCase`（`has_child` 与 `Has_Child` 两个只差大小写的键）；已有边用 `Has_Child`、模型回 `has_child` ⇒ 去重键里 type **不转小写**才不碰撞 |
| `repair.typeByNormPrefersParentTypeOverFirstEntity` | `Q8` | 内联 `has_child.target_types:['LEAF']`；`游离甲`(LEAF) 与 `游离甲（总览）`(CATEGORY) 归一同键 ⇒ `typeByNorm` 先建 parents 索引取到 CATEGORY（被拒）；变异取 LEAF（放行） |
| `repair.relationWithFalsyEndpointSkippedInDegree` | `Q19` | 边 `甲功能 related_to ''` ⇒ 跳过后甲功能是**孤儿**(A 类)、不跳过则变**缺口**(B 类)，prompt 分类随之改变 |
| `repair.secondBatchFailureLogsBatchOrdinal` | `Q14` | 32 实体（1 父 + 31 游离）⇒ 2 批，第 2 批失败 ⇒ 日志 `第 2 批失败`；变异 `b+1` 会写 `第 31 批` |

#### 反向验证（批次 3D-2b）：**72 处 = 51 RED + 21 GREEN → 18 RED + 3 处经证明等价**

跑法沿用 §3.22 的两条基础设施纪律（**一次只能有一个变异进程** + **「BUILD SUCCESS」不足以判定
GREEN，另解析 surefire 的 `Tests run: N` 并要求 `N >= 60`**），全程在 `/tmp/gbcheck/graph-builder-java`
的**一次性副本**里跑，主仓库工作树一行不动；每处约 18s，全量约 22 分钟。

| 面 | 处数 | 打哪个文件 | 首轮 RED / GREEN | 复验 RED / GREEN |
| --- | --- | --- | --- | --- |
| `L1`–`L6` 批处理与切片 | 6 | `GraphExtractor.java` | 5 / 1（`L2`） | 6 / 0 |
| `M1`–`M8` 编排流水线与守卫链次序 | 8 | 同上 | 2 / 6（`M1 M3 M4 M5 M6 M8`） | 5 / 3（`M4` 等价） |
| `N1`–`N4` `extractFromContent` 与统计 | 4 | 同上 | 3 / 1（`N1`） | 4 / 0 |
| `O1`–`O11` 断点续跑 / 退避 / 失败文案 | 11 | 同上 | 6 / 5（`O1 O2 O5 O6 O9`） | 9 / 2（`O1 O2` 走 R 段） |
| `P1`–`P10` 跨块发现与去重键 | 10 | 同上 | 8 / 2（`P5 P7`） | 9 / 1（`P7` 等价） |
| `Q1`–`Q19` 孤儿与缺口修复 | 19 | 同上 | 15 / 4（`Q8 Q11 Q12 Q14 Q19`） | 17 / 2（`Q12` 等价） |
| `K1`–`K14` `_callLLM` 双通道 | 14 | `RoutedExtractorLlm.java` | 13 / 1（`K10`） | 14 / 0 |
| **合计** | **72** | 58 处打 `GraphExtractor.java` + 14 处打 `RoutedExtractorLlm.java` | **51 / 21** | **18 / 3**（复验只跑 21 处子集） |

**三处等价变异的判据**（另见 `04-integration-guide.md` #196–#198）：

- **`M4`（#196）**：gleaning 合并时已有边那侧 `jsStr(...)` → `orEmpty(...)`。进入这个合并的
  `allRelations` **全部**来自 `_coerceRelation`（`tools/graph-extractor.js:537`），它产出的三个端点
  恒为 JS 字符串——`source: (r.source||'').trim()`、`type: _matchType(...)` 返回的**表键**、
  `target: (r.target||'').trim()`。对任何字符串 `s` 都有 `String(s) === (s || '')`（含 `s === ''`
  时两边都是 `''`）⇒ 两种写法产出的 key **逐字相同**。这是一条**潜在**分叉（若哪天有非
  `_coerceRelation` 产物混进来就会显现），但在当前调用图里**不可达**。
- **`P7`（#197）**：`_discoverCrossChunkRelations` 的 `r.source !== r.target` 自环守卫是**死守卫**。
  上游 `_parseExtractionResult` 在**正常解析**（`tools/graph-extractor.js:492`）与**截断抢救**（`:500`）
  两条路径上都已经 `filter(r => r && r.source.length > 1 && r.target.length > 1 && r.source !== r.target)`。
  已实测：喂一条 `甲功能 related_to 甲功能` 得到 `{"entities":[],"relations":[],"discardedTypeItems":0}`
  （⚠ 自环**不计入** `discardedTypeItems`，它只统计 type 不匹配）。与 #194 / #195 同类。
- **`Q12`（#198）**：`parentNorms` 用 `put`（末个覆盖）→ `putIfAbsent`（首见优先）**不可分辨**。
  `parentNorms[pNorm]` 只被两处消费——真值门禁 `if (pNorm && parentNorms[pNorm])` 与
  `var pType = parentNorms[pNorm]` 后喂给 `allowHasChild(pType, oType)`；它的值恒是某个 `parents`
  成员的 `type`，即 ∈ `parentTypes`。分两种情况：①`hcDef.source_types` 非空 ⇒
  `parentTypes = source_types 去 ROOT ⊆ source_types` ⇒ `source_types.indexOf(pType) >= 0`
  **恒成立**；②回落到 `['CATEGORY','DOMAIN']` 只发生在 `source_types` 缺失/为空（⇒ `allowHasChild`
  第一行就 `return true`）或恰为 `['ROOT']`（⇒ 任何 pType 都 `indexOf === -1`，两种写法**都拒**）。
  类型串恒非空 ⇒ 真值门禁也不受影响。

#### ⚠ 四条夹具陷阱 + 一条基础设施纪律（本轮新踩）

| # | 陷阱 | 后果与做法 |
| --- | --- | --- |
| 1 | **`pathRe` 的尾先行断言 `(?=[\n,])`**（#192 的**复发**） | 无尾换行的**末行路径压根不匹配** ⇒ 补边与去冗余都不发生，用例名声称钉的语义**完全没被激活**。`csvOf` **不会**自动补尾换行，必须在末行后再加一行（如 `['尾','']`） |
| 2 | **给顶级段单独一行 CSV 会毁掉规则 0** | `_fillFieldsFromPaths` 有一条 `if (!hit && tops[exact] && rootName) hit = { ancestors:[rootName], menu: String(e.name) }`（`tools/graph-extractor.js:1563`）⇒ 顶级段会拿到**单段 menu**（如 `menu: '账户'`），而 `_dropRedundantAncestorEdges` 规则 0 的门禁是 `!tMenu && !topSegs[t]` ⇒ 有了 menu 就**再也不撤** ROOT 直挂边 |
| 3 | **`_detectAndResolveConflicts` 会掩盖消解顺序的差异** | 它按**归一名**分组、`group.length > 1` 时只保留置信度最高的一个（`>` 严格 ⇒ 并列取**首个**）。所以「先归一后消解」vs「先消解后归一」若只差实体**个数**，会被它重新收拢 ⇒ 必须让副本带上**不同的 `sourceDoc`**，靠 `_mergeEntity` 的来源拼接差异才能暴露（`M8` 就是这么修好的） |
| 4 | **并发不可观测** | 见上：任何「只改 worker 池宽度」的变异在 FIFO executor 下都是绿的 ⇒ 只能靠**源码表达式对拍** |
| 5 | **`cp -a` 保留 mtime ⇒ 陈旧 class 假装 RED** | 还原源文件后 Maven 认为 `target/classes` 里的 class **更新**（变异那次编译产生的）⇒ **不重编**，跑出来的是变异体，于是「还原后仍然红」被误读成「夹具没修好」。本轮**实测撞到**：还原后 `GraphExtractor.java` 的 md5 与主仓一致，`GraphExtractor*Test` 仍报 2 处失败；`touch` 那个 `.java` 后立刻 **82 例全绿**。⇒ 变异harness 的还原步骤必须 `touch` 或 `mvn clean`，**不能只靠 md5 判定已还原** |

### 3.23 节点评审（字段行 / 模板字段定义 / prompt 组装 / item 归一 / 路由面）的 golden 怎么复算（批次 3E-1）

```bash
cd graph-builder-java
node parity/dump-nodereview.js \
  --node-repo=/lqh/code/graph-builder \
  --work-dir=/tmp/gb-nr \
  --core-out=graph-builder-core/src/test/resources/parity/nodereview-golden.json \
  --routes-out=graph-builder-server/src/test/resources/parity/nodereview-routes-golden.json

# 文案常量 NodeReviewText.java 由这个脚本机械抽取，抽不到就抛，绝不回落成硬编码
python3 parity/emit-nodereview-text.py --node-repo=/lqh/code/graph-builder
```

一次跑出**两份子集**（同 §3.16–§3.20：`--core-out` 与 `--routes-out` 必须一起给）。
生成器共 **577 行**，不到 1 秒跑完。已实测**换一个不同的 `--work-dir` 连跑两遍逐字节相同**。

| 输出 | 段 | 用例数 | 体积 | md5 |
| --- | --- | --- | --- | --- |
| `nodereview-golden.json`（core） | A `fieldLines` 29 | **29** | 4.2KB / 153 行 | `f072c9f7a8bc779cacee6ccaf0a36975` |
| `nodereview-routes-golden.json`（server） | B `templateSpec` 27 / C `routes` 75 | **102** | 280KB / 832 行 | `b0c256cebca9f44c9fa155fc61b2f08e` |

生成器分三段，难度递增，**三段都调 Node 的真实实现**（不复刻算法）：

| 段 | 驱动方式 | 为什么这么绕 |
| --- | --- | --- |
| A `fieldLines` | 「copy 路由 + 尾部 append `module.exports.__nr`」把 `buildFieldLines` / `buildTemplateFieldSpec` / `sha12` 三个**模块内私有**函数挂出来 | `routes/graph-builder-tools.js`（294 行）只导出 `handleGraphBuilderToolsRequest` 一个符号，三个纯函数够不到。不改 Node 源（只读），改的是**沙箱里的副本** |
| B `templateSpec` | 同 A，但额外要 `resolveAsset` + 读盘 ⇒ 沙箱里铺 6 份资产夹具，并**把解析后的模板 JSON 一并记进 golden** | 记进 golden 之后 core 侧也能拿它直接喂 `NodeReview.templateFieldSpec(template,kind,element)`，于是「模板解析 + 类型匹配」与「资产解析 + 读盘」两层可以**分开钉**（`templateSpecFromGoldenTemplate` vs `templateSpecOf`）——夹具树铺错不会把 core 的回归一起掩盖掉 |
| C `routes` | 直接驱动真路由（`handleGraphBuilderToolsRequest` + 假 `res`），记 `requestBody`（**原始串**）/ `status` / `contentType` / `bodyKeys` / `body` / `llmCalls[{system,opts,prompt,reply,throws}]` | `reply` / `throws` 也录进 golden ⇒ Java 的 `StubLlm` 是**纯回放**，「哪个场景喂了哪段回复」不靠两边测试代码各自手写，这一层不可能悄悄分叉 |

沙箱四件套（`<workDir>`）：

- `routes/graph-builder-tools.js`（**副本 + 追加导出**）与 `routes/org-graph.js`（副本）；
  `tools` / `config` / `node_modules` 三个目录 symlink 回真仓库
- `tools/llm-client.js` 用 `require.cache` 抢占成假实现——**必须在 require 路由副本之前装好**
  （路由 require 时就解构了 `callLLMJson`），与 §3.20 段 F 同一条纪律
- 夹具树 `<workDir>/data`（`__dirname/../data` 自动命中）：6 份资产 + `graph-assets-registry.json`
- `global.Date` 钉成 `FIXED_NOW='2026-01-02T03:04:05.678Z'` ⇒ `generatedAt` **逐字可比**，
  Java 侧给 `NodeReviewService` 注入同一个 `Clock.fixed`，**不必擦成哨兵**
  （比 §3.19 `/generate` 的 `<iso>` 擦除法严一档）

**6 份资产夹具各钉一条口径**：`asset-a` = 富模板（两个 `node_types`：INTENT 带
required / description / options / 缺 label / 无 key 的字段 / null 条目，DOMAIN 带 options；
两个 `edge_types`：`has_child` 带字段、`same_as` 零字段）、`asset-b` = **没有 template.json**、
`asset-c` = **模板损坏**（`{oops`）、`asset-d` = 单类型零字段、`asset-e` = 单类型无 label +
`edge_types:[]`、`asset-f` = **`type` 写成数字**（两个 `node_types` + 一个 `edge_types`，
把「`===` 严格比较永不匹配」与「`types.length===1` 兜底与类型无关」两条口径**分开**钉）。
每份模板都带 `starter_graph` ⇒ Node require 时的 `migrateRegistryAssetTemplates()` 是
**幂等空转**、不回写文件 ⇒ **Java 侧不必复刻迁移这一步**（与 §3.20 段 F 的夹具纪律**相反**，
那边缺 `starter_graph`，所以要按「先铺模板、后跑迁移」的顺序调）。

**三处擦除 / 哨兵**（每一处都对应一条真实的表达力边界，不是偷懒）：

| 处理 | 为什么 |
| --- | --- |
| `请求体解析失败：X` → `请求体解析失败：<parse-error>` | V8 与 Jackson 的 SyntaxError 文案不同，不构成契约（台账 #171 / #175 同口径）。⚠ 但**状态码与「解析失败」这个事实是契约**，所以只擦冒号后面那截——`whitespaceOnlyRawBody` 就是靠这条区分「400 解析失败」与「400 `element.id 必填`」的 |
| `{name: undefined}` 的 `data` 记成 `{"name":"__undef__"}` | `JSON.stringify` 会**丢掉**值为 undefined 的**键**，而 `Object.keys` 不会 ⇒ 不这么记，`undefinedValue` 用例的入参就成了 `{}`，Node 的输出 `- name：（空）` 与 Java 的 `""` 谁对都看不出来（**本轮实测撞到了这条**：第一版 golden 跑出来 Java 返 `""`）。Java 侧的 `NodeReviewGolden.arg()` 再把哨兵还原成 `NullNode`——对这个端点而言 undefined 与 null 的每一条口径都相同 |
| `template` 记成 `"null"` / `{"__corrupt":true}` | 生成器读盘失败时用哨兵表达「读不出来」，Java 侧还原成 null 再喂 `templateFieldSpec`（缺失与损坏在 Node 那边都是内层 catch → `return ''`，语义等价） |

**golden 表达不出来、只能在 Java 侧单独钉的一条**：JS 对象把「数组索引样式」的键
**规范化**到最前且数值升序，于是 `{ z:'1', 2:'b', a:'3', 1:'a' }` 这个字面量在 V8 里的插入序
**已经是** `1,2,z,a`——生成器写出的 JSON 带不出「敌意插入序」。而 Jackson 的 `ObjectNode`
用 `LinkedHashMap`、插入序**原样保留**，所以 `NodeReviewFieldLinesTest`
的 `integerLikeKeysAreCanonicalizedRegardlessOfInsertionOrder` 手工构造 `z,2,a,1` 进去，
断言出来仍是 `1,2,z,a`。少了 `JsonValues.jsObjectKeys` 的规范化，上游用非规范序拼出的
`data` 会让 prompt 行序与 Node 分叉，**而 golden 一片绿**。

#### 第八次「跑绿先怀疑夹具」：**57 处变异，54 RED / 3 GREEN**

变异打在 `NodeReview.java`（31 处：四道门禁次序、`join(', ')` vs `join(',')`、`raw` 只在
回落分支排除、`=== 'edge'` 严格比较 ×3、`types.length===1` 兜底、`t.type===elementType`
严格比较、severity 白名单、`issueType` 回落 `'style'`、`newValue||issue` 种子、`slice(0,12)`、
`nr-` 前缀、contextLine 五段的真值门禁与 `source&&target`、整数键规范化、对象值
`JSON.stringify` vs `[object Object]`、`\n` vs `\r\n`、裸数组回复兜底）与
`NodeReviewService.java` + 归一层（26 处：围栏两个 replace 的**次序**、只剥一个、
502 vs 503、`未知错误` 回落、解析失败文案、`fieldLines` 为空不调模型、成功体键序、
`e.statusCode||404`、空白体折成 `{}`、`elementId` 是否 trim、`kind` 是否小写、
`id` 的 `|| ''` 兜底、`maxTokens` 12000、模板读盘 `readIfExists` vs `read`）。

**3 处 GREEN 登记为台账 #208–#210**（判据见 §7.20），**零真实盲区**。
其中 1 处（`templateFieldSpec` 的 `edge` 判定放宽成 `equalsIgnoreCase`）**首轮是绿的**：
按纪律先查夹具 ⇒ 发现 B 段没有「大写 `EDGE` + 带 `assetId`」的组合，而 C 段的
`kindUppercaseEdgeIsNotEdge` **没给 `assetId`**、压根不进模板通道 ⇒
补 `kindUppercaseEdgeReadsNodeTypes` 一例（`asset-a` 上两个通道各有能命中的类型，
于是读错通道会让结果整段换成边字段定义）后**转红**。

### 3.24 SSE 流式审核（`POST /api/org-graph/audit-stream`）的 golden 怎么复算（批次 3E-2，台账 #297 改路径）

```bash
cd graph-builder-java
node parity/dump-auditstream.js --node-repo=../graph-builder --work-dir=/tmp/gb-as \
  --out=graph-builder-server/src/test/resources/parity/auditstream-golden.json
```

产出 **1 份 golden**（`streams` 段 **41 例**，348KB / **356236 字节** / **871 行**，
md5 `6a6e5e68f79f90dacc5aeebec93bd5ab`），跑一次约 **60–100 秒**——分治路径的重试退避是
**真 sleep**（`setTimeout(1200 * (attempt + 1))`，「模型不可用」与「全批失败」两例各睡 7.2 秒），
不能像 §3.17 那样用假 `setTimeout` 换掉：本批要拍的正是「退避期间其余批次先跑完」这个**次序效应**。
已实测**换 `--work-dir` 连跑两遍逐字节相同**。

**内核不重拍**：确定性规则、内容索引、prompt 组装、分治编排、回包解析已由 §3.17 的
`graphaudit-golden.json`（247 例）+ `graphaudit-routes-golden.json`（24 例）逐字钉住，
这一批只钉「同一套内核 → **SSE 事件序列**」这层外壳，所以 golden 只有 server 一份、
Java 侧也只有 server 一个新夹具（`AuditStreamRoutes.java`）。

#### 沙箱四件套 + 一个必须的 deviation

| 手法 | 为什么 |
| --- | --- |
| 把 `routes/org-graph.js` **复制**进 `<work-dir>/routes/`，再 symlink `tools` / `config` / `node_modules` | 原件只读；复制才能改 |
| 在 `require` 路由副本**之前**用 `require.cache` 顶掉 `tools/llm-client.js` | 路由在 require 时就解构了 `callLLMJson`，晚一步就顶不上 |
| 用**假 req / res**（`EventEmitter` + `writeHead` / `write` / `end` / `on`，req 带 `resume` / `pipe`）打**真的** `handleOrgGraphRequest` | `handleAuditStream` **没有 `module.exports` 出口**，从分发入口打是唯一能同时覆盖「`:2435` 的路径正则」与「事件序列」的路子；`pipe` / `on('close')` 是给 Node 侧 `proxyBuilderAgent` 分流预留的（⚠ 台账 **#297** 起 Java 侧该分流已整体移除，golden 里那 6 例 503 代理场景也一并删掉） |
| 每例记 `{method,url,requestBody,recipe,requestBodyBytes,handled,status,headers,frames[],eventTypes,ended,payload,timeout,llmCalls[]}` | `frames` 记的是 `res.write` 的**原文**（含 `data: ` 前缀与 `\n\n` 帧尾）⇒ Java 侧比的是响应体字节，不是解析后的对象 |

#### 四个 recipe：golden 只记配方，两侧各自造文档

9 个大图用例的正文有 60KB–1.1MB，全存进 golden 会让它涨到 3MB 且没法 review，
于是 golden 只记 `{kind,…}`，Java 侧 `AuditStreamRoutes.buildDocument` 按**同名配方**重建，
再用 golden 记的 `requestBodyBytes` 钉住「重建出来的字节数与 Node 实发的一致」：

| kind | 形状 | 用途 |
| --- | --- | --- |
| `wide(edgeCount,nodeCount[,danglingEdge])` | 两节点间 1001 条**平行边**（⚠ 边**不带** `properties` 键，键序 `id,type,source,target`） | 越过 `edgeCap` 触发分治，prompt 与 golden 都小一个量级；`hub_node` 保证有确定性发现 ⇒ 有 `findings(batch 0)` 那一帧 |
| `tree(domains,leavesPer)` | 三层树，`tree(40,26)` = **1081 节点 / 1080 边 ⇒ 4 批** | 扇出 26 < hub 阈值 45、叶子只有 `title`（无描述 ⇒ 内容类规则全跳过）⇒ **确定性发现为空**，钉「没有 `batch 0` 那一帧」 |
| `chain(count)` | `chain(1001)` 单连通长链 | LEAF→LEAF 违反 `source_types/target_types` + `unused_type`；全批失败那例用它 |
| `pad(chars)` | 单节点塞 1100000 个 `x` ⇒ 请求体 **1100280 字节** | 钉 `handleAuditStream` 自带的 **64MB**（不是 `LARGE_BODY_PATHS` 的 1MB） |

⚠ **首版踩过的坑**：`partitionedBatchTwoFails` 与 `partitionedLlmUnavailable` 原先用 `wide`，
而 `wide(1001)` 只切出 **1 批** ⇒ 「第 2 批失败」压根不可达，那条用例是**空测**（跑绿但什么都没钉）。
改成 `tree(40,26)`（4 批）之后才有意义。**触发条件要先算批数**：`partitionNodeCap` 是 300。

#### 回放主键必须是 `promptSha1`，不是 `promptRecord`

每条 `llmCalls` 同时记 `prompt`（`promptRecord` 折叠：≤150 行存全文，否则存「行数 + 头 20 行 + 尾 5 行」）
与 `promptSha1`（全文 sha1）。**机器回放一律用 sha1**：`tree(40,26)` 切成 4 批时，
第 2 批与第 3 批的 `lines` 都是 440、head / tail **逐字相同**（差异全在中间的节点清单里），
而假模型的回复是「批内发现第N批」⇒ 按 `promptRecord` 建索引会把两批的回复**串台**，
而且串台之后仍然跑绿（回复形状合法）。`promptRecord` 只给人看：prompt 组装漂移时能读出差异在哪几行。

#### 调用**次序**不是契约，帧序才是：两级比对

Node 的重试退避走 `setTimeout` 宏任务、4 个 worker 轮转，实测 `partitionedAllBatchesFail` 的
sha1 序是 `[A,B,C,D]` 三轮再 `[G]` 三轮；Java 的对拍注入**同步执行器**（`Runnable::run` + 不退避的
`sleeper`）是逐批跑完（`A,A,A,B,B,B,…`）。两侧的**调用序必然不同**，但：

- `onProgress` / `onBatch` 的**触发次序**在「所有批次等深」时相同 ⇒ 帧序相同；
- `semantic` 合并数组两侧都按**批次下标**归位（不是完成序）⇒ `merged` 帧逐字相同。

于是夹具分两处处理：

| 比什么 | 怎么比 |
| --- | --- |
| 模型调用 | **按 sha1 排序后的集合 + 总数**（`assertLlmCalls`），不比原始次序；每条另比 `system` / `promptLines` / `promptRecord` / `opts`（Node 记 `null`、Java 记 `Options.defaults()`，双向登记，同 §3.17） |
| SSE 帧 | **先按原序逐字比**；不过则要求 golden 的这一例**确有批次重试**（同一 sha1 出现两次以上），再把「`已完成 N/M 批`」这类**完成计数帧**从两侧同时摘出来分别按原序比 |

第二级不是放水：**生产里这个次序本来就不确定**（取决于各批模型的真实时延），把它钉死等于钉一个
计时假象。摘完之后剩下的帧（起手 `progress`、全部 `findings`、`跨批一致性汇总中`、`merged`、
`warning`、`done`）仍须**逐字逐序**相同，计数帧自身的字节（`current` 递增到 `total`）也仍逐字钉住。
唯一受影响的是 `partitionedBatchTwoFails`（Node 的完成序 1、3、4、2 vs Java 的 1、2、3、4）。

#### 夹具多出一个 Node 侧没有的资产 `"12"`

`resolveAsset` 是 `r.assetId === assetId` 的**严格比较** ⇒ 数字 `12` 永不匹配 ⇒ 404 ⇒ **零帧**。
但若 Java 夹具里没有 id 为 `"12"` 的资产，那么「把非字符串折成字符串再查」这个**错误实现**
也会因为查不到而给出同样的零帧——`assetNotStringZeroFrames` 就成了空测。
所以 Java 夹具在注册表**末尾**多铺一个 `"12"`（带可用模板），折字符串的实现会给出 4 帧而红掉。
排在末尾是因为两侧的 `defaultAssetId()` 都取注册表**第一条**（= `asset-a`）。
反向验证第 24 条正是这个变异，**已转红**。

#### 三资产夹具与「零帧断流」

`asset-a` 有模板（三种节点类型**都有实例**，否则 `unused_type` 会污染「零确定性发现」那例）、
`asset-b` **没有** `template.json`、`asset-c` 的模板是损坏的 `{oops`。
后两者钉的是本端点最反直觉的形状：`resolveAsset` 与 `loadTemplate` 都在 `handleAuditStream` 的
`try` **之外**，抛出后冒到 `routes/org-graph.js:2436` 的外层 `.catch`（只 `console.error` + `res.end()`）
⇒ 客户端拿到 **200 + SSE 头 + 空 body**，既没有 `error` 事件也没有 `done`。
大图里的悬挂边（`partitionGraph` 抛 TypeError）同理，只是断在**已经写出两帧之后**。

⚠ Node 侧 `require(routes/org-graph.js)` 会跑 `migrateRegistryAssetTemplates()`，给缺 `starter_graph`
的私有模板补空图并**回写磁盘**（本轮实测 `<work>/data/graphs/org/custom/asset-a/template.json`
确实多出了 `starter_graph:{nodes:[],edges:[]}`）。**Java 夹具不复刻这一步**：`tools/graph-audit.js`
全文不读 `starter_graph`（grep 零命中），prompt 与派生表都不受影响，41 例逐帧全绿即为实证
（与 §3.23 的六资产夹具同结论，与 §3.20 段 F 的纪律相反）。

#### 41 例的分组

| 组 | 例数 | 钉什么 |
| --- | --- | --- |
| A 小图 `coverage:'full'` | 9 | 四帧基线 / 围栏回复 / 解析不出（`warning` 在 `merged` **之后**）/ 回复是对象不是数组 / 空数组**不发** `warning` / 混合数组 / 模型抛错（`warning` 在 `merged` **之前**）/ **空 message ⇒ `LLM 不可用：Error`** / 模型未配置 |
| B 入参校验 | 14 | 11 例「200 + 一个 `error` 帧」：缺 `document`、`nodes` 非数组、`document` 是 null / 字符串 / 数字、空对象体、`{oops`、纯空白体、空体、体是数组、体是标量；另 3 例**不是** `error` 帧：`nodes:[]` 照审、缺 `edges` 兜空、**`edges:'nope'` 只有 1 帧 `progress` 就断流**（照出 #211） |
| C 资产 / 模板 | 8 | 4 例**零帧**（资产不存在 / 无模板 / 模板损坏 / `asset` 是数字）+ 3 例假值回落默认资产 + **`?asset=asset-b` 被忽略**（流式端点不读查询参数，与 `/audit` 的 `body.asset \|\| queryAsset` 刻意不同） |
| D 路由守卫 | 0（不在 golden 里） | 台账 **#297**：原「路径正则与代理分流」8 例（6 例 503 + 2 例 session id 不进逻辑）随对话建图整体移除。改为 `AuditStreamRoutes.assertRouteGuards()`：golden `streamPath` 与 41 例的 `method/url` 全等于 `/api/org-graph/audit-stream`，并显式反证 `GET` / 末尾斜杠 / 多一段路径 / 旧 `builder-agent` 前缀**四条都不命中** |
| E 大图 `coverage:'batched'` | 9 | 8 帧基线 / 零确定性发现时**没有** `batch 0` / 汇总解析失败 ⇒ `（partial）` 形态 / 第 2 批失败 ⇒ `第2批(第二批挂了)` / 全批失败（15 次调用）/ 模型未配置（4 批 `、` 连接）/ progress 三元组序 / **空批不推帧** / 悬挂边断流 |
| F 请求体上限 | 1 | 1100280 字节的正文被接受、4 帧正常 ⇒ 钉 64MB 而不是 1MB |

#### 反向验证：35 处变异，33 RED / 2 GREEN

变异打在 `AuditStreamService.java`（25 处：`STEP_START` 文案与 ASCII 省略号、`error` 帧文案、
两条 `warning` 文案、`coverage` 两个字面量、`findings` 与 `done.summary` 的**键序**、
`progress` 的 `current`/`total` 互换、小图 `batch` 号 1→0、**解析失败 `warning` 挪到 `merged` 之前**、
两处 `done` 计数、`batch 0` 门禁放开、`onBatch` 门禁去掉 `ok()`、起手 `progress` 的 `current`、
`jsErrorText` 的空串回落、`jsLength` 的数组支、汇总失败的**全角括号**、`warning` 门禁反转、
`batches` 写死 1、system prompt 换句、解析失败不再折空数组、非字符串 `asset` 折成字符串）与
`AuditStreamController.java`（8 处：`data: ` 的空格、`\n\n` 帧尾、64MB→1MB、`Content-Type` 的空格、
`Json.stringify`→`Json.write`、超限不折算、IOException 不折算、解析失败不折算）+
`BodyLimitFilter`（1 处：取消放行）+ `GraphAudit.iterableOf`（1 处：不再抛）。

**2 处 GREEN 登记为 #213 / #214，零真实盲区**（判据见 §7.21）。
另有 **1 处是「预判到会是空测、先补夹具再变异」**：#24「非字符串 `asset` 折成字符串」在补进
`"12"` 资产**之前**必然 GREEN（折了也查不到 ⇒ 同样零帧）⇒ 这是**第九次**撞上
「跑绿先怀疑夹具」（累计 59 → **61** 处）。

### 3.25 一键校验「所有语料还能不能逐字节复算」：`parity/verify-goldens.sh`

golden 的一致性此前只靠**每批交付时手工复算**，没有统一门禁 ⇒ 生成器被改坏、或 Node 侧实现
悄悄变了，都要等到下一批对拍才暴露。补一个脚本把它收成一条命令：

> 🗑 **本仓跑不了这一条**：`parity/` 已随台账 **#219** 整体删除，golden 转为**冻结语料**。
> 本节的命令、条数（26 → **27** 条 / 参与校验 22 → **23** 条）与「一致 23 · 漂移 0 · 跳过 4」
> 都是**迁移工作区**（那边 `parity/` 还在）的实测记录，只作历史读；Phase 4 追加的 §3.26 起各段同理。
> 本仓能直接跑的验证是 `mvn -B -o test`，它读的 `src/test/resources/parity/` 下 **34** 份语料
> （core 19 + server 15）**已随仓提交**。详见本文开头那段说明。

```bash
cd graph-builder-java
bash parity/verify-goldens.sh --list              # 看会跑哪些生成器（27 条）
bash parity/verify-goldens.sh                     # 默认：23 个可比对的生成器全跑一遍
bash parity/verify-goldens.sh --only=auditstream  # 只跑一个
bash parity/verify-goldens.sh --exclude=auditstream,graphextractor,extract   # 跳过最慢的几个
bash parity/verify-goldens.sh --node-repo=/path/to/graph-builder
```

做法是**快照 → 重跑 → 逐字节比对 → 还原**（`trap … EXIT INT TERM`，异常与 Ctrl-C 也会还原），
所以跑完之后工作树与跑之前逐字节相同。命令清单**直接从 README 的 bash 块里抽**
（单一事实来源，不另维护 manifest ⇒ README 改了脚本自动跟着改）；被比对的产物是
两个模块的 `src/test/resources/parity/` 加上三个由 `emit-*.py` **整文件生成**的 `.java`。

| 类别 | 条数 | 说明 |
| --- | --- | --- |
| 参与校验 | **23** | 产物落在 `src/test/resources/parity/`、或整文件生成的 `.java`（三个 `emit-*.py`）、或 35 个二进制夹具（批次 V1a 起含 `vectorqa`；V2b 起那**一条**命令写**两份** golden、**V7 起加 `--routes-out` ⇒ 写三份**） |
| 只写 `/tmp`，自动跳过 | 3 | `drive-endpoints` / `semantic` / `review-state`：期望值**内联在 Java 测试常量里**，文件比对够不着，改了得人工比 |
| 环境相关，默认跳过 | 1 | `golden`（`dump-golden.js` 读真实 `data/`，见 #219）；加 `--with-env-dependent` 才校验 |

**本机实跑（2026-11-12，批次 V6 之后）**：**一致 23 · 漂移 0 · 生成器失败 0 · 跳过 4**，
含最慢的 `auditstream`（49s 重算，md5 仍是 `55c3ad616a237eb863c9db552f1b5d5b`；
⚠ 台账 **#297** 删掉 8 例后是 `6a6e5e68f79f90dacc5aeebec93bd5ab`、41 例 / 356236 字节）；
`vectorqa` 逐字节相同（1s）——core 那份 md5 是 `5f80e76f7b56b82921fd5d0ed1edbae2`
（**V6 加 M 段之后的值**，**923 例 / 1743187 字节**；server 那份仍
`ae45e633a364d398a2b2147e53cbb594`、**40 例 / 28940 字节**；V5 收尾时是
`3c4afdadaf853f9e38829234affd3d38`、871 例 / 1426195 字节，V4 收尾时是
`ec05d1daf841560548a3f14ce78b83ad`、792 例，V4 刚加完 J 段时是
`ea1e77bf49b392963d84d4c3ac3f49ee`、783 例，V3b-5 当时是
`41c71c3d0793e9a458e24a5b4c9fac50`、739 例，V3b-4 当时是
`029ce51d5ede617a50ed8a6904065a14`、709 例，V3b-3 当时是
`dbc81c54d620ea9c70ea0a9d5e3b4379`、677 例，V3b-2 当时是
`6580f4fba0b1d5ea3e1fc21411671cb8`、582 例，V3b-1 当时是
`14dda6ef7c686920f232a1fe731225bc`、525 例，V3a 是
`b7c384daf74fcb0955aa2c55e781773d`、366 例，V2b 是 `4e2208fdcecf03b75dfca3f631dbd67f`、
V1b 是 `3cd6046b225c2ba4be45d7b898238f6e`、V1a 是 `d4ac4377df6c7f7ed9c7a9ede8a30554`——
⚠ V1a 那轮文档里记的 `7bc22c1d…` **有误**，见台账 **#223**），**server 那份**
（`vectorqa-workbook-golden.json`）md5 **仍是** `ae45e633a364d398a2b2147e53cbb594`
（40 例 / 28940 字节 / 16 条机械抽取串；F / G0 / I / H / G / K / J / **E** 八段都只进 core ⇒ B 段逐字节未变，`cmp` 实证）；
`build-binary-fixtures` 逐字节相同（32 个夹具，V3a 起未新增）；
`docparse` 逐字节相同 ⇒ **2D-2 的 G 段没被 V3a / V3b 碰坏**。
⚠ V2a / V2b / V3a / V3b-1 / V3b-2 / V3b-3 / **V3b-4** 都**没有新增生成器**（B / C / F / G0 / I / H / G 七段都由
`dump-vectorqa.js` 产出，只是多了一个 `--server-out` 参数），所以「参与校验」仍是 **23** 条；
⚠ 但 `WATCHED` 早就包含
`graph-builder-server/src/test/resources/parity` ⇒ **新 golden 自动纳入门禁**，
唯一的动作是往 README 的 bash 块里加一行 `--server-out=…`（命令清单从 README 抽，见上）。
`golden` 加 `--with-env-dependent` 后如预期报漂移。
退出码 0 = 全部一致、1 = 有漂移或生成器失败（会列出具体文件）、2 = 用法/环境错误。
⚠ CI 里建议**按 id 分片**（`--only=` / `--exclude=`）：全量一轮约 80 秒，其中 `auditstream`
一个就占 50–100 秒（分治重试的退避是真 sleep，见 §3.24）。

### 3.26 vector-qa 存储层（`tools/vector-qa/store.js`）的 golden 怎么复算（批次 V1a，Phase 4）

Phase 4 的第一批。语料是 **A 段 89 例**，覆盖 `store.js` 的全部导出：

> ⚠ 本节的 stdout 与 md5 是 **V1a 交付当时**的快照：同一个生成器在批次 V1b 又加了
> **D 段（`texts.js`，113 例）**，所以现在的输出与 md5 见 **§3.27**。
> A 段 89 例本身**逐字未变**（V1b 加段时用「解析成 JSON 后逐段子对象比对」实证过，
> 连同 12 个既有顶层键一起比）。下面那张段表与「确定性接缝 / 异常两档 / f32 特殊值」
> 三节仍然只对 A 段有效。

```bash
cd graph-builder-java
node parity/dump-vectorqa.js --node-repo=../graph-builder --work-dir=/tmp/gb-vq \
  --core-out=graph-builder-core/src/test/resources/parity/vectorqa-golden.json
# → vectorqa golden: 89 例（A 段存储层：ids 31 / paths 4 / task 22 / ttl 13 / vectors 7 / jsonl 7 / atomic 5）
md5sum graph-builder-core/src/test/resources/parity/vectorqa-golden.json
# → 7bc22c1d96d0f83ee0cbc3f2d998aea4   （21202 字节）
```

| 段 | 例数 | 打的是什么 |
| --- | --- | --- |
| `ids` | 31 | 两个 ID 正则的 20 种形状 + 3 种非字符串入参 + `newId` 4 例 + `sha256` 3 例 + 数据根 1 例 |
| `paths` | 4 | `files.*` 的 **14 个路径**（记成相对根目录的 posix 串）+ `taskDir` 的 2 条拒绝 + 1 条通过 |
| `task` | 22 | `createTask` 8 例（紧凑文本 / 18 键序 / 名字回落 / `now=0` / sha256）+ `readTask`·`readJsonSafe` 6 例 + `writeTask`·`listTaskIds`·`listTasks` 5 例 + `cloneTask`·`deleteTask` 3 例 |
| `ttl` | 13 | `TTL_MS` + `isExpired` 的 4 个边界与 4 种「拿不到 createdAt」+ `pruneExpiredTasks` 的 4 条路径 |
| `vectors` | 7 | f32 **小端**写读往返（整份 sha256 + 前 24 字节 hex + 逐分量）+ 维度校验 2 例 + 读回守卫 2 例 + 窄化 1 例 |
| `jsonl` | 7 | 空表 0 字节 / 单行尾换行 / 键序与紧凑 / 跳空行 / 缺文件是 null / 坏行是硬错 / 空文件是空表 |
| `atomic` | 5 | 建父目录不留 tmp / 覆盖写 / jsonl 截断 / rename 失败留 tmp / tmp 名恒为 `<file>.tmp` |

**确定性接缝（两侧一一对应）**：

| 不可控源 | Node 侧怎么钉 | Java 侧怎么钉 |
| --- | --- | --- |
| 时钟 | `global.Date` 换成钉死在 `2026-11-11T01:02:03.456Z` 的子类（`Date.now()` 返回 `1794358923456`） | `VectorQaStore(root, LongSupplier, Supplier<byte[]>)` 的第二个参数 |
| 随机源 | `crypto.randomBytes` 钉成全 `0xab` ⇒ `newId` 尾巴恒 `ababab` | `VectorQaGolden.fixedRandom()` |
| 随机源（`cloneTask` 一例） | `withTickingRandom`：最后一个字节按调用次数与 `0xab` 异或 ⇒ `ababaa` | `VectorQaGolden.tickingRandom()`（同一算式） |
| 数据根 | `process.env.VECTOR_QA_DATA_DIR` 指进 `--work-dir` 沙箱，跑完 `rmSync` 自删 | 构造参数 `root`（**core 不读环境变量**，宿主在 server 侧注入配置） |
| `Math.random` | 钉成 `0.5`（`store.js` 其实不用，防后续段落引入） | — |

⚠ **绝不读真实 `data/vector-qa/`**（#219 的教训）：本机那份 15MB 的真实任务
（`vq-1793850544563-89f23f`）只当端到端冒烟语料，生成器与门禁都碰不到它。

**6 个机械抽取的源码串**（`store.js` 里不可注入或不可观察的口径，改为直接抠源码那一行）：
`newIdSource`（`newId` 的模板串）、`renameRetrySource`（transient 集合 = `EPERM`/`EBUSY`/`EACCES`）、
`renameAttemptsSource`（`attempts = 5`）、`taskIdReSource`、`subIdReSource`、`ttlSource`。
Java 侧用 `VectorQaGolden.compact(key)` 读（它们是**纯字符串**，不是 JSON），
并在 `assertSources()` 里同时比 Java 的对应量（两个 `Pattern.pattern()`、`RANDOM_BYTES == 3`、
`TTL_MS`、`RENAME_ATTEMPTS == 5`）。Node 一改实现，串不匹配就红 ⇒ 必须**同时**改 golden 与 Java。

**异常比对分两档**（`VectorQaGolden.assertThrows`）：

| golden 的 `throws.name` | 比什么 | 本批的用例 |
| --- | --- | --- |
| `Error`（Node 自己 `throw new Error(文案)`） | 抛了 **+ 文案逐字** | `taskDirRejectsIllegalId` / `taskDirRejectsRunIdShape`（`非法任务 ID`）、`dimMismatchThrows`（`第 0 行向量维度 3 ≠ 4`）、`nullRowThrows`（`第 0 行向量维度 0 ≠ 2`）、`readVectorsLengthMismatchThrows`（`向量文件长度与索引不一致`） |
| JS 内建（`SyntaxError` / `TypeError` / `RangeError`） | **只比抛了没有** | `readCorruptLineThrows`（`JSON.parse` 的 SyntaxError，Java 是 `UncheckedIOException`；V8 的 message 带 position/line/column，比它等于比运行库措辞） |

**f32 的三个特殊值走字符串**：`-0` / `NaN` / `Infinity` 经 `JSON.stringify` 会分别变成
`0` / `null` / `null` ⇒ 在 `args` 里写成 `"-0"` / `"NaN"` / `"Infinity"`（两侧各自用
`Number(str)` / `Double.parseDouble(str)` 解回，得到同一个 double），在 `result` 里用
`String(v)`（= `JsNumbers.toString`，ECMA 最短往返表示）。于是 `writeReadRoundtrip`
既钉住整份字节（`sha256` + `hexFirst24`，其中 `-0` 的 `00000080` 就在里面），
也钉住解回的 12 个分量（含 `1e-45` 的非规格化值 `1.401298464324817e-45` 与
`3.4028235e38` 被夹到 `3.4028234663852886e+38`）。

**readdir 序一律不进逐字对拍**：`listTaskIds` / `pruneExpiredTasks` / 目录清单的顺序都是
文件系统相关的 ⇒ 生成器里能排序的都 `.sort()`；`listTasks` 那例要钉的「排序稳定性」压成一个
**布尔** `stableOk`（两侧各自在自己的 readdir 序上反算一次稳定排序，都必须是 `true`），
逐字比的是与并列无关的 `createdAtOrder` / `namesSorted`。

**Java 侧**：夹具 `core/vectorqa/VectorQaGolden.java`（459 行）+ 6 个对拍类（43 个方法）
`VectorQaIdsTest` 8 / `VectorQaPathsTest` 8 / `VectorQaTaskTest` 12 / `VectorQaTtlTest` 6 /
`VectorQaVectorsTest` 6 / `VectorQaJsonlTest` 3。每类 `@AfterAll` 跑 `assertSectionSize` +
`assertSectionCovered`（**双向**覆盖守卫：golden 里有没对拍的会红，Java 侧断言了 golden 里
没有的名字也会红）。⚠ `assertTotal`（守住 `total == 各段之和`）在 V1a 交付时
**只定义未调用**——`VectorQaGolden.java` 里有这个方法，六个对拍类谁都没跑它 ⇒
`caseCounts.total` 这条守卫当时是**空的**；V1b 已接进 `VectorQaIdsTest.nodeSourceExpressions`
（见台账 **#223**），现在守的是 `total == 九段之和 == 202`。

**反向验证：14/14 处真 RED**（判定解析 `target/surefire-reports/*.xml`，实证「预期的类跑了且
`tests > 0`」）：

| # | 变异 | 结果 | 红在哪 |
| --- | --- | --- | --- |
| 1 | `TASK_ID` 的收尾 `\z` 改回 `$` | RED | `nodeSourceExpressions` + `trailingNewlineIsRejected`（`find()` 口径） |
| 2 | `SUB_ID` 同上 | RED | 同上 |
| 3 | f32 改**大端**序 | RED | `writeReadRoundtrip` + `f32Narrowing` |
| 4 | `decode` 不再校验字节数与索引一致 | RED | `readVectorsGuards` |
| 5 | `TTL_MS` 7 天 → 8 天 | RED（9 例） | `ttl` 全段 + `createTask` 的 `expiresAt` + 克隆 |
| 6 | `render` 末尾不再补 `\n` | RED | `writeShapes` |
| 7 | 任务名的 falsy 判断加 `trim()` | RED | `nameFallback`（`'   '` 会被吃掉） |
| 8 | `listTasks` 改正序 | RED | `listTasks` |
| 9 | `createTask` 不再把 `now == 0` 当缺省 | RED | `timestamps` |
| 10 | `cloneTask` 的后缀「（副本）」改半角 | RED | `cloneTask` |
| 11 | tmp 名 `.tmp` → `.tmp2` | RED（3 类） | `tmpNameIsFilePlusDotTmp` + `writeJsonAtomicOntoDirectory` |
| 12 | `taskDir` 拆掉 ID 校验 | RED | `taskDirGuards` |
| 13 | `pruneExpiredTasks` 忽略 `isBusy` | RED | `pruneSkipsBusy` |
| 14 | `isExpired` 的边界 `>=` → `>` | RED | `isExpiredBoundaries` |

第 1/2 条要说清楚：`validTaskId` 用的是 `matches()`（要求吃满整串），`$` 与 `\z` 在这一口径下
**等价**（实测 `Pattern.compile("^a$").matcher("a\n").matches()` 也是 `false`）；分家的是
`find()`（`$` 版返回 `true`）。所以除了 golden 的四条换行用例，`trailingNewlineIsRejected`
另钉 `find()` 口径——这两个正则是 `taskDir` 防路径穿越的**唯一**防线，日后谁把它用在
`find()` / `lookingAt()` 上（例如从一段文本里抠 ID），`$` 立刻变成口子。

### 3.27 vector-qa 文本抽取层（`tools/vector-qa/texts.js`）的 golden 怎么复算（批次 V1b，Phase 4）

Phase 4 的第二批。**同一个生成器**（`parity/dump-vectorqa.js`，718 → **1210 行**）加了
**D 段**，覆盖 `texts.js` 的全部 12 个导出：

> ⚠ 本节的 stdout 与 md5 是 **V1b 交付当时**的快照：同一个生成器在批次 V2a 又加了
> **C 段（`workbook.js` 的 CSV 通道，109 例）**，所以现在的输出与 md5 见 **§3.28**。
> D 段 113 例本身**逐字未变**（V2a 加段时用「解析成 JSON 后逐段子对象比对」实证过，
> 连同 A 段 89 例与全部既有顶层键一起比）。下面那张段表与「spec 入参约定 / 5 条抽取串」
> 两节仍然只对 D 段有效。

```bash
cd graph-builder-java
node parity/dump-vectorqa.js --node-repo=../graph-builder --work-dir=/tmp/gb-vq \
  --core-out=graph-builder-core/src/test/resources/parity/vectorqa-golden.json
# → vectorqa golden: 202 例（A 段存储层 + D 段文本抽取：ids 31 / paths 4 / task 22 / ttl 13 /
#   vectors 7 / jsonl 7 / atomic 5 / config 68 / texts 45）
md5sum graph-builder-core/src/test/resources/parity/vectorqa-golden.json
# → 3cd6046b225c2ba4be45d7b898238f6e   （125365 字节）
bash parity/verify-goldens.sh --only=vectorqa     # → 一致 1 · 漂移 0（1s）
```

⚠ **加段没有动 A 段**：`texts.js` 是纯函数模块，D 段既不碰沙箱也不碰时钟，所以理论上不可能
影响存储层语料——但「理论上」不算数，V1b 每次重算后都用
「解析成 JSON → 逐段（`ids`/`paths`/`task`/`ttl`/`vectors`/`jsonl`/`atomic`）比子对象 +
比 12 个既有顶层键」实证过 **A 段 89 例逐字未变**。⚠ 这也是为什么整份文件的 md5 会变
（多了两段 + 五个新顶层键），**不能**拿「md5 变了」当漂移信号。

| 段 | 例数 | 打的是什么 |
| --- | --- | --- |
| `config` | 68 | `DEFAULT_CONFIG` 1 例（四键固定序 + 副本改不动共享默认值）+ `suggestConfig` 7 例（v0.1 三列嗅探 / 取第一个满足的表 / 摘要形状无 `rows` / 三种 null）+ `suggestIntent` 6 例（选列优先级 / 取值输出序 / trim / 大小写敏感 / 没有「是」类取值就不设）+ 不污染默认值 1 例 + `normalizeConfig` 19 例 + `validateConfig` 18 例 + `validateIntent` 8 例 + `intentSummary` 8 例 |
| `texts` | 45 | `splitCell` 15 例（链式拆分 / 字面量分隔符 / 空分隔符拆码元 / `cellText` 的隐式转换 / 宽空白 trim / `undefined`）+ `extractTexts` 13 例（行号偏移 / 空行与无效行 / 占位值 / 同 ID 去重 / 跨 ID 保留 / 短行 / 列解析）+ `buildPreview` 5 例 + `uniqueTexts` 2 例 + `queryWarnings` 3 例 + `withoutIds` 5 例 |

**D 段没有确定性接缝**（`texts.js` 不碰 `fs` / `Date` / `crypto` / `Math.random`），
所以 §3.26 那张「不可控源」表在这里**全不适用**。难点换成「**入参怎么声明式地记进 golden**」：

| 约定 | 为什么 | 两侧怎么用 |
| --- | --- | --- |
| 工作表记成 **spec**（`{name?, headers, rows?, rowCount?}`） | `sheet` 是嵌套结构，直接记「已经建好的对象」等于把 JS 的形状当契约 | 生成器 `buildSheet(spec)` / Java `VectorQaSheet.fromJson(spec)`，两份实现读**同一份** spec |
| `rows: null` ⇒ **这张表没有 `rows` 键** | `summarizeSheets` 的产物就是 `{name, headers, rowCount}`，而 `suggestIntent` 用 `(sheet.rows \|\| [])`、`extractTexts` 直接 `sheet.rows.forEach` ⇒ 「没有 rows」与「rows 是空表」是两件事 | Node `buildSheet` 跳过赋值 / Java `rows()` 返回 `null`、`rowsOrEmpty()` 返回空表 |
| `omitValue: true` ⇒ JS 的 `undefined` | `JSON.stringify` 装不下 `undefined`（纪律 7） | Java 还原成 `MissingNode` |
| `asSet: true` ⇒ 传 `new Set(ids)` 而不是数组 | `withoutIds` 用 `ids instanceof Set` 分流 | Java 统一收 `Collection`，但仍按 `asSet` 传真集合 / 真列表，让入参形状在两侧都显式 |
| `config` 一律先过 `normalizeConfig` 再喂给被测方法 | 路由层（`putConfig` / `putIntent`）就是这个次序；`validateConfig` 只认归一化后的形状 | 夹具的 `normalized(args, "config")` ⇒ **归一化自身的偏差也会在这一步暴露** |

**5 条新增的机械抽取串**（`texts.js` 里不可注入或不可观察的口径）：
`intentColumnsSource`（选列优先级 = 常量顺序，**不是**表头顺序）、
`intentYesValuesSource`（取值输出序 + 大小写敏感）、`intentValueCountsMaxSource`（截断到 20 种）、
`rowNumberSource`（`const rowNumber = r + 2;` ⇒ 表头算第 1 行）、
`textsExportsSource`（**整个 `module.exports` 块**）。最后一条钉的是「**哪些函数是私有的**」：
`suggestIntent` 与 `cellText` 都不在 exports 里 ⇒ 只能经 `suggestConfig` / `splitCell`
间接对拍（A 段的 `renameWithRetry` 同法，#221 ②）。加上 A 段的 6 条，
`VectorQaGolden.assertSources()` 现在逐字比对 **11 条**串 + Java 侧的对应量
（两个 `List.of(...)` 常量、`INTENT_VALUE_COUNTS_MAX`、`ROW_NUMBER_OFFSET`、`REASON_EMPTY_ID`）。

⚠ **不记 Node 单侧的事实**（本批新立的一条纪律）：`DEFAULT_CONFIG` 那例原先想记
`Object.isFrozen(...)` 与「strict 模式下给冻结对象赋值抛 TypeError」，但 Java 的 `ObjectNode`
天生可写，这两个字段在 Java 侧只能**硬编码一个 `true`** ⇒ 那不是对拍，是自证。
改成两侧都可观察的不变量：**「拿到手的副本随便改，污染不到共享默认值」**
（Node 靠递归 `Object.freeze`，Java 靠 `defaultConfig()` 每次发深拷贝），
golden 里落 `deeplyFrozen` / `copyIsIndependent` 两个布尔，Java 侧用
「改一份、再取一份仍然完好」**实测**出来。同法还有 `suggestConfigDoesNotMutateDefault`。

**Java 侧**：主代码 `core/vectorqa/` 加 3 个类——`VectorQaSheet`（114 行，工作表只读视图）/
`VectorQaConfig`（610 行，含 `Field` / `Validation` / `ValueCount` / `IntentSummary` 四个 record）/
`VectorQaTexts`（440 行，含 `Extracted` / `IdRecord` / `TextItem` / `Placeholder` / `InvalidRow` /
`Preview` 六个 record）；夹具 `VectorQaGolden.java` 459 → **587** 行（加 7 个入参还原接缝：
`sheets()` / `sheet()` / `normalized()` / `extracted()` / `separators()` / `drop()` / `value()`，
以及 `strings()`）；对拍类加 **2 个 / 21 个方法**——`VectorQaConfigTest`（12）+
`VectorQaTextsTest`（9）。每类 `@AfterAll` 跑 `assertSectionSize` + `assertSectionCovered`，
`assertTotal` 守 `total == 九段之和 == 202`。

**反向验证：24/24 处真 RED**（判定解析 `target/surefire-reports/*.xml`，实证「预期的类跑了且
`tests > 0`」）。⚠ 其中 **4 处第一轮是 GREEN**，而且**没有一条是等价变异**——全是语料盲区，
补了 4 例后转红（见下面的 ✱ 标记与 #224）：

| # | 变异 | 结果 | 红在哪 |
| --- | --- | --- | --- |
| 1 | `VectorQaConfig.str` 的 `jsTrim` → `String.trim()` | RED | `normalizeStrings`（`normalizeConfigWideWhitespaceIsTrimmed`） |
| 2 | `splitCell` 的 `jsTrim` → `String.trim()` | RED | `splitCellCoercion`（`…WideWhitespaceTrimmed`） |
| 3 | `cellText` 的 `JsNumbers.toString` → `JsonValues.jsString` | RED | `splitCellCoercion`（`splitCellNumberExponential`，#222） |
| 4 | `splitLiteral`：`''.split('')` 从 `[]` 变成 `['']` | RED | `splitCellSeparators`（`…EmptyValueWithEmptySeparator`） |
| 5 ✱ | `splitLiteral` 换成 `String.split(Pattern.quote(…))`（丢尾部空段） | 第一轮 **GREEN** → 补 `splitCellTrailingSeparatorKeepsEmptyPart` / `…ConsecutiveSeparatorsKeepEmptyParts` 后 RED | `splitCellSeparators` |
| 6 | `INTENT_COLUMNS` 顺序对调 | RED | `suggestIntent`（`…PrefersIntentColumnsOrderOverHeaderOrder`） |
| 7 | `INTENT_YES_VALUES` 把 `'1'` 提到最前 | RED | `suggestIntent`（`…KeepsYesValuesInConstantOrder`） |
| 8 | `INTENT_VALUE_COUNTS_MAX` 20 → 21 | RED（3 例） | `intentSummary` + `validateIntent` |
| 9 | `emptyValues` 空数组也回落成 `['无']` | RED | `normalizeEmptyValues`（`…EmptyArrayStaysEmpty`） |
| 10 | `inLibrary` 的「严格 false」判定换成真值判定（`0` 会变成 false） | RED | `normalizeFields`（`normalizeConfigFieldFlags`） |
| 11 | `separators` 顺手 `trim` 掉空格类分隔符 | RED | `normalizeFields`（`…KeepSpacesAndDropNonStrings`） |
| 12 | `suggestConfig` 取**最后**一个满足的工作表（不 `break`） | RED | `suggestConfig`（`…PicksFirstMatchingSheet`） |
| 13 | `suggestConfig` 名称列不在表头时不再清空 | RED | `suggestConfig`（`…OnV01ThreeColumns`） |
| 14 ✱ | `validateConfig` 的重复 ID 扫描挪出 `if (!errors.length)` | 第一轮 **GREEN** → 把该例的错误从「idColumn 不存在」换成「nameColumn 不存在」后 RED | `validateConfig`（`…SkipsDuplicateScanWhenErrorsExist`） |
| 15 | 重复 ID 的截断从 20 放宽到 21 | RED | `validateConfig`（`…DuplicateIdsTruncatedAt20`） |
| 16 | `intentSummary` 的 `valueCounts` 改成升序 | RED | `intentSummary` |
| 17 | `intentSummary` 不再跳过空 ID 行 | RED | `intentSummary`（`…StableOnTiesAndSkipsBlankIds`） |
| 18 | `ROW_NUMBER_OFFSET` 2 → 1 | RED（4 例） | `extractTextsRows` / `…Texts` / `…Columns` |
| 19 | `extractTexts` 同 ID 内不再去重 | RED（3 例） | `extractTextsTexts` + `buildPreview` |
| 20 | `extractTexts` 占位值也计进 `fieldCounts` | RED（4 例） | `extractTextsRows` / `…Texts` / `…Columns` |
| 21 ✱ | `buildPreview` 的 `libraryTexts` 从 `anyMatch` 改成 `allMatch` | 第一轮 **GREEN** → 补 `buildPreviewMixedFlagSources`（同一条文本同时来自「只进候选库」与「只作查询」两列）后 RED | `buildPreview` |
| 22 ✱ | `uniqueTexts` 不再全局去重 | 第一轮 **GREEN** → 补 `uniqueTextsDedupesAcrossIds`（`count 3` vs `beforeDedupe 6`）后 RED | `uniqueTexts` |
| 23 | `queryWarnings` 的阈值从 `>= 2` 放宽到 `>= 1` | RED | `queryWarnings` |
| 24 | `withoutIds` 空集合也重建（丢掉「返回原对象」语义） | RED | `withoutIds`（`sameObject`） |

**六条最要命的 JS 口径**（每条都有专例，改一处就红）：

| 口径 | 用例 | 写错的后果 |
| --- | --- | --- |
| `str()` **只对字符串** trim，其余折空串；trim 走 JS **宽空白集** | `normalizeConfigNonStringsBecomeEmpty` / `…WideWhitespaceIsTrimmed` / `splitCellWideWhitespaceTrimmed` | ID 尾部带 BOM（U+FEFF）或全角空格（U+3000）时两侧抽出**不同的 ID**，一路影响去重、意图判定与向量行序（#148 / #177 的同源纪律） |
| `emptyValues` **只有非数组**才回落 `['无']` | `normalizeConfigEmptyValuesEmptyArrayStaysEmpty` | 写反了 ⇒ 用户显式清空占位值后「无」又被当成真文本向量化，白烧 token 还污染候选库 |
| `inLibrary` 是 `!(x === false)`，`asQuery` 是 `!!(x)` | `normalizeConfigFieldFlags` | `inLibrary: 0` 在 Node 是 **true**；按真值判定移植会变成 false ⇒ 字段整列从候选库消失 |
| `separators` **不 trim** | `normalizeConfigSeparatorsKeepSpacesAndDropNonStrings` | 空格是合法分隔符（英文表常见），顺手 trim 等于把它删掉 |
| `split` 的分隔符是**字面量**；`''.split('')` 是 `[]`；尾部空段保留 | `splitCellMultiCharLiteralSeparator` / `…EmptySeparatorSplitsChars` / `…EmptyValueWithEmptySeparator` / `…TrailingSeparatorKeepsEmptyPart` | Java 的 `String.split` 是**正则**且默认丢尾部空段 ⇒ `'a::b'` 配 `[':']` 会切错，`splitCell` 的公开产物也少一段 |
| `valueCounts` 稳定排序 + 截断 20 种；截断后**跳过**「取值没出现」告警 | `intentSummaryValueCountsStableOnTiesAndSkipsBlankIds` / `…CappedAt20` / `validateIntentSkipsAbsentCheckWhenCountsTruncated` | 自己写快排 ⇒ 同计数的取值顺序随实现变；不跳过截断检查 ⇒ 意图取值明明在表里却报「没有出现」 |

⚠ 另有一条**不属于 `texts.js` 但被它暴露**的既有缺陷（台账 **#222**）：
`JsonValues.jsString` 对数字走 `Json.numberText`，而后者在 `|x| >= 1e21` 时退回
`Double.toString` ⇒ 给出 `"1.0E21"`，而 JS 的 `String(1e21)` 是 `"1e+21"`。
`Json.numberText` 的 Javadoc 早就写明「极端量级在**图文档**里不存在」，所以它本身不算错；
但 vector-qa 的单元格来自 xlsx，**大数是可能的** ⇒ `VectorQaTexts.cellText` 对数值改走
`JsNumbers.toString`（完整的 ECMA `Number::toString`），**不动** `Json.numberText`
（改它会波及 `Json.canonicalize` / 图文档摘要那一大片既有 golden，收益不抵风险）。

### 3.28 vector-qa 的 CSV 通道（`tools/vector-qa/workbook.js` 的 `readCsv` + 两个纯函数）的 golden 怎么复算（批次 V2a，Phase 4）

Phase 4 的第三批。**同一个生成器**（`parity/dump-vectorqa.js`，1210 → **1485 行**）加了
**C 段**，而且拆成两小节（Java 侧的覆盖守卫是「一个测试类守一段」，混在一段里会让先跑完的
类因为「另一类的用例还没覆盖」假红）：

```bash
cd graph-builder-java
node parity/dump-vectorqa.js --node-repo=../graph-builder --work-dir=/tmp/gb-vq \
  --core-out=graph-builder-core/src/test/resources/parity/vectorqa-golden.json
# → vectorqa golden: 311 例（A 段存储层 + D 段文本抽取 + C 段 CSV 通道：ids 31 / paths 4 / task 22 /
#   ttl 13 / vectors 7 / jsonl 7 / atomic 5 / config 68 / texts 45 / csv 87 / workbook 22）
md5sum graph-builder-core/src/test/resources/parity/vectorqa-golden.json
# → 4e2208fdcecf03b75dfca3f631dbd67f   （154972 字节）
bash parity/verify-goldens.sh --only=vectorqa     # → 一致 1 · 漂移 0（0s）
```

⚠ **加段没有动 A 段与 D 段**：`workbook.js` 的 CSV 通道同样是纯函数（不碰 `fs` / 时钟 / 随机源），
V2a 每次重算后都用「解析成 JSON → 逐段比子对象 + 比全部既有顶层键」实证过
**A 段 89 例 + D 段 113 例逐字未变**，连 `csv` / `workbook` 两段自己的既有用例也一例未改
（本轮只**追加** 4 例，见下面「反向验证」）。整份文件的 md5 变了是因为多了两段 + 八个新顶层键，
**不能**拿「md5 变了」当漂移信号。

| 段 | 例数 | 打的是什么 |
| --- | --- | --- |
| `csv` | **87** | `readCsv` 的全部分发路径：空与边界 9 例 + 行结束符 5 例 + 分隔符嗅探 11 例 + `sep=` 前缀 11 例 + 引号 10 例 + 矩形化 5 例 + BOM 7 例 + `raw:true` 恒字符串 4 例 + 表头 trim 与 UTF-8/Buffer 通道 11 例 + SheetJS 格式嗅探 13 例 + 非 Buffer 强转 2 例，另有 **2 例已登记的行为分叉**（#226） |
| `workbook` | **22** | `summarizeSheets` 9 例（产物形状 / 表序 / `filter(Boolean)` / 键序 / 三种坏入参）+ `getSheet` 13 例（精确匹配 / 重名取第一 / 四种「查不到」/ `undefined` 查 `undefined` / 两种坏入参 / 打在 `readCsv` 的产物上） |

**C 段与 A/D 段最大的不同：语义不在被测模块里。** `workbook.js` 的 `readCsv` 只有三行
（剥 BOM → `XLSX.read(text, {type:'string', raw:true})` → `sheet_to_json(ws, {header:1, defval:'', raw:false})`），
真正的口径散在**第三方依赖** `node_modules/xlsx/xlsx.js` 的四处。Java 侧按调用顺序逐层复刻：

| 层 | SheetJS 的函数 | Java 落点 | 这一层决定什么 |
| --- | --- | --- | --- |
| 1 | `readSync` 的首字节 `switch` | `VectorQaCsv.parse` | 上传的到底是 CSV 还是 zip / cfb / biff / dbf / xlml / html / dif / rtf / png / tiff / lotus / utf16 —— 未移植的分支抛 `VectorQaTextFormatException`，`branch()` 报出 SheetJS 的分发名 |
| 2 | `read_plaintext` | `VectorQaCsv.plaintext` | 前导 `\n \r 空格` 被**真的丢掉**（`slice(i)`），撞 `<` 从那里转 `parse_xlml` |
| 3 | `parse_xlml` 的 opening 嗅探 | `VectorQaCsv.xlml` | PRN（= CSV）／HTML／XLML 三分，靠「`>` 的位置」与「`,` / `;` 的位置」比大小 |
| 4 | `PRN.dsv_to_sheet_str` | `VectorQaCsv.dsv` + `Cursor` | `sep=` 前缀 → `guessSep` → 逐格 `finish_cell` → range 生长 → `defval:''` 矩形化 |

**六条最容易移植错的口径**（每条都有 golden 用例逐字钉住，用例名写在 `VectorQaCsvTest` 各组的
`@DisplayName` 里）：

| # | 口径 | 钉它的用例 |
| --- | --- | --- |
| 1 | `raw:true` 让 `finish_cell` 在 `else if(o.raw)` 处短路 ⇒ 数字 / 日期 / `TRUE` / `=公式` **一律是字符串**，SSF 完全不参与（⚠ 别把 2D-2 的 SSF 语料搬到这条通道上） | `readCsvNumbersStayStrings` / `readCsvBooleansStayStrings` / `readCsvFormulaTextStaysString` / `readCsvDateTextStaysString` |
| 2 | 空格子（`t:'z'`）**不写进 sheet**，但 range **照样生长** ⇒ `defval:''` 补出矩形。这条决定「`a,,c` 与 `a, ,c` 不同」以及「`""` 是空格子」 | `readCsvEmptyCellsRow` / `readCsvOnlySeparators` / `readCsvShortRowPaddedWithEmpty` / `readCsvEmptyQuotedCellsBecomeBlank` |
| 3 | 引号只在**格子首字符是引号**时翻转 `instr`（`startcc === 0x22`）⇒ `x"y"` 是字面量；**落单**的引号不开引号区 | `readCsvQuoteNotAtCellStartIsLiteral` / `readCsvQuoteTogglesOnlyAtCellStart` / `readCsvOddQuoteNotAtCellStartDoesNotOpenQuote` |
| 4 | 循环外补的那次 `finish_cell` 有条件 `end - start > 0` ⇒ **尾随换行不多出一行** | `readCsvTrailingNewlineAddsNoRow` / `readCsvLoneCrIsRowSeparator` |
| 5 | **表头 trim、数据行不 trim**；JS 的 trim 吃 `U+FEFF` ⇒ 「双 BOM」那例第二个 BOM 是被 **trim** 吃掉的，不是被 debom 吃掉的 | `readCsvHeadersTrimmedRowsNot` / `readCsvHeaderSpacesBecomeEmpty` / `readCsvSecondBomEatenByHeaderTrim` / `readCsvBomBeforeQuoteEnablesQuoting` |
| 6 | 嗅探窗口只有前 **1024** 字符（`guessSep` 与 opening 都是 `slice(0, 1024)`）⇒ 第 1025 个字符之后的分隔符**不算票** | `readCsvGuessSepOnlySniffsFirst1024` / `readCsvGuessSepLateSeparatorsDoNotVote` |

另外三条只在「首字节分发」上成立的口径：

- 分发看的是 **`bstrify` 之后**的字节（文本重新按 UTF-8 编码），**不是**上传的原始字节 ⇒
  非 ASCII 开头的文本首字节永远落在 `0xC2..0xF4`，`0xD0 / 0xFF / 0x89` 三个分支**不可达**；
  `0xEF` 可达只因为「双 BOM」剥掉一个还剩一个（`readCsvDoubleBomThenAngleGoesXlmlPrn` /
  `readCsvDoubleBomThenAngleGoesXlml`）。
- `firstbyte` 的缺位是 **NaN**，而 `NaN <= 12` 为**假** ⇒ Java 的哨兵必须取 `0x100`；
  取 `0` 或 `-1` 会让一个内容为 `"1"` 的 CSV 落进 DBF 分支被整例拒收
  （`readCsvSingleDigitIsNotDbf` / `readCsvDigitWithTwoNulsIsNotDbf` + Java-only 的
  `missingBytesNeverSatisfyComparisons`）。
- `guess_sep` 数完票按**（计数，权重）升序**排、然后 `pop()` 取**最后一个**；遍历序是 JS 整数键
  升序 **9, 44, 59, 124**，权重 `,`3 > `\t`2 > `;`1 > `|`0；一个都没数到就退化成「按权重排」⇒
  **恒选逗号**（`readCsvTieSemiBeatsPipe` / `readCsvTieCommaBeatsTab` /
  `readCsvNoSeparatorFallsBackToComma` + Java-only 的 `guessSepPicksByCountThenWeight`）。

**8 条新增的机械抽取串**（顶层 `*Source` 键，累计 **19** 条）。⚠ 其中 **6 条来自
`node_modules/xlsx/xlsx.js`**，不是来自被测模块——这是本批新立的做法（台账 **#225**）：
对拍第三方依赖时，把依赖内部的关键函数**原文抠进 golden**，依赖一升级这些串就变 ⇒
golden 变 ⇒ `VectorQaGolden.assertSources()` 红，这是「依赖升级导致对拍漂移」的唯一早期信号。

| 键 | 抠的是哪一段 | Java 侧对应量 |
| --- | --- | --- |
| `workbookExportsSource` | `workbook.js` 的 `module.exports` 表面（4 个导出） | 夹具里逐名字比 |
| `readCsvSource` | `readCsv` 全函数（三行） | `SNIFF` 无关，比的是「debom + `type:'string'` + `raw:true` + `header:1, defval:''`」四个口径 |
| `guessSepSource` | xlsx.js 的 `guess_sep` 全函数 | `SEPARATOR_CODES`（9,44,59,124）+ `SEPARATOR_WEIGHTS`（2,3,1,0） |
| `dsvRawCellSource` | `finish_cell` 里的 `else if(o.raw) { cell.t='s'; cell.v=s; }` | 「一律字符串」这条口径本身 |
| `dsvQuoteStripSource` | `finish_cell` 的引号剥离行 | `Cursor.finishCell` 的首尾引号 + `""` → `"` |
| `dsvTailCellSource` | `if(end - start > 0) finish_cell();` | `Cursor.run` 的收尾条件 |
| `readPlaintextSource` | `read_plaintext` 全函数 | `VectorQaCsv.plaintext` |
| `xlmlSniffSource` | `parse_xlml` 的 opening 嗅探三行 | `VectorQaCsv.xlml` + `SNIFF_LIMIT` + `HTML_TAGS` |

**两处已登记的行为分叉（台账 #226）**：`.csv` 里装 **HTML 表格**或 **SocialCalc 存档**时，
Node 会走 SheetJS 的旁路解析器（`html_to_sheet` / `eth_to_workbook`）**成功返回**，Java 侧
**明确拒绝**（抛 `VectorQaTextFormatException`，`branch()` = `html` / `eth`）。golden 照实记
Node 的产物，测试**同时**断言两边（#69 同法）：`documentedDivergences()` 先断言「golden 里
记的确实是 Node 的成功产物」，再断言「Java 抛、且 `branch()` 说得出是哪条」。
⚠ HTML 那支的**两个出口必须分开**：找不到 `<table>` 时 Node **本来就抛**，文案逐字照抄
（`assertThrows` 对 `name === 'Error'` 的域内错误是**比文案**的）；找到表时才是「未移植」。
真 xlsx 改名 `.csv`（`PK\x03\x04`）Node 会当 zip 打开、Java 拒绝 —— **V2b 会把 zip / cfb
两支改成转交 POI 的 `WorkbookReader`**（那正是 Node 的实际行为），其余分支保持拒绝。

**UTF-8 解码另立一个类**（台账 #227）：`readCsv` 的 Buffer 通道是 `buffer.toString('utf8')`，
而 Node 的这条走的是 **WHATWG** 口径，与 JDK 的 `new String(bytes, UTF_8)` 在**代理区**上
替换粒度不同（`ED A0 80 0A` ⇒ Node 给 **3** 个 U+FFFD、JDK 只给 **1** 个）。
⇒ 新增 `core/text/JsUtf8`（123 行，逐字节状态机），golden 的
`readCsvSurrogateSequenceBecomesThreeReplacements` + Java-only 的
`jsUtf8MatchesNodeReplacementGranularity` 钉住。

**反向验证：46 处变异，46 处真 RED**（脚本 `/tmp/mutv2a.py`，判据见 §3.25 与台账 #224：
必须解析 `target/surefire-reports/*.xml` 实证「预期的类跑了且 `tests>0`」）。
第一轮 **41/46**，5 处 GREEN 全是语料盲区（台账 **#228**），补 4 例 golden + 1 个 Java-only
测试后转红：

| # | 变异 | 抓红的用例 |
| --- | --- | --- |
| 1 | `guessSep` 的比较器去掉权重 tiebreak | `guessSepPicksByCountThenWeight` / `separatorSniffing` |
| 2 | `ranked.get(size-1)` → `ranked.get(0)` | 同上（另加 `headersAndEncoding`） |
| 3 | 空计数回落改成返回 `;` | `guessSepPicksByCountThenWeight` |
| 4 | `guessSep` 去掉「引号内不数票」 | `separatorSniffing` |
| 5 | `sniffWindow` 返回全串（不截断到 1024） | `separatorSniffing`（**补例后**，`readCsvGuessSepLateSeparatorsDoNotVote`） |
| 6 | `sep=` 的 `\r\n` 支并进 `\r\|\n` 支 | `separatorPragma` |
| 7 | `sep=` 无换行也切字符串 | `separatorPragma` |
| 8 | `dsv` 不做 `\r\n` → `\n` 归一 | `lineEndings` / `separatorPragma` |
| 9 | `instr` 翻转去掉「格子首字符是引号」前置 | `quotes`（**补例后**，`readCsvOddQuoteNotAtCellStartDoesNotOpenQuote`） |
| 10 | 引号只剥首字符、不剥尾 | `quotes` / `lineEndings` / `separatorSniffing` / `formatSniffing` |
| 11 | 剥引号加 `length >= 2` 前置（落单引号不再变空格子） | `quotes` |
| 12 | 去掉 `""` → `"` 的还原 | `quotes` |
| 13 | range 生长挪进「非空才写表」里 | `blankAndBoundary` / `quotes` / `rectangularization` / `separatorPragma` |
| 14 | 收尾 `finish_cell` 的条件 `> 0` → `>= 0` | 11 个方法（几乎全表） |
| 15 | `rectangular()` 用 `< maxRow`（丢最后一行） | 14 个方法 |
| 16 | 表头不再 trim | `blankAndBoundary` / `byteOrderMark` / `headersAndEncoding` / `headersUseJsTrim` / `quotes` |
| 17 | 数据行也 trim | `headersAndEncoding` / `headersUseJsTrim` |
| 18 | `jsTrim` → `String.trim()`（JS 宽空白集丢掉） | `byteOrderMark` / `formatSniffing` / `headersUseJsTrim` / `missingBytesNeverSatisfyComparisons` |
| 19 | `parse` 不再剥 BOM | `byteOrderMark` / `formatSniffing`（**补例后**，`readCsvBomBeforeQuoteEnablesQuoting`） |
| 20 | `plaintext` 撞 `<` 后不切片、直接走 PRN | `formatSniffing` |
| 21 | `plaintext` 撞 `<` 后切片但走 PRN | `formatSniffing` |
| 22 | `xlml` 的 `(angle & 1023)` → `angle` | `byteOrderMark` / `formatSniffing` / `sheetNameIsAlwaysSheet1` |
| 23 | `xlml` 不再抹掉引号片段 | `formatSniffing` |
| 24 | `xlml` 的 `Math.min` → `Math.max` | `byteOrderMark` / `formatSniffing` / `sheetNameIsAlwaysSheet1` |
| 25 | `html()` 无条件按「未移植」拒绝（不抄 Node 文案） | `documentedDivergences` / `formatSniffing` |
| 26 | `HTML_TAGS` 去掉 `div` | `documentedDivergences` / `formatSniffing` |
| 27 | `MISSING_BYTE` `0x100` → `-1` | `formatSniffing` / `missingBytesNeverSatisfyComparisons` |
| 28 | `readCsv` 的解码换成 JDK `new String` | `headersAndEncoding` |
| 29 | `JsUtf8` 的 `0xED` 上界 `0x9F` → `0xBF` | `headersAndEncoding` / `jsUtf8MatchesNodeReplacementGranularity` |
| 30 | `isJsLineTerminator` 把 NEL（`U+0085`）也算进去 | `stripQuotedSpansMatchesJsRegex` |
| 31 | `prn` 不再看 SocialCalc 前缀 | `documentedDivergences` / `unportedBranchesAreLabelled` |
| 32 | `isDbfVersion` 丢掉 `n[2] <= 12 && n[3] <= 31` | `formatSniffing` / `missingBytesNeverSatisfyComparisons` / `rawKeepsEverythingAsString` |
| 33 | `firstEight` 不做 `& 0xFF`（符号扩展） | `formatSniffing`（**补例后**，`readCsvDoubleBomThenAngleGoesXlml`） |
| 34 | `Cursor` 不再把裸 CR 当行分隔 | `lineEndings` |
| 35 | `finishCell` 的 `start = end + 1` → `end` | 12 个方法 |
| 36 | `finishCell` 换行时不再把 `column` 归零 | 10 个方法 |
| 37 | `toSheet` 的数据行从第 0 行开始（表头也算一行） | 13 个方法 |
| 38 | `readCsvText` 不再把 `null` 折成空串 | `nonBufferCoercion` |
| 39 | `DEFAULT_SHEET_NAME` `Sheet1` → `csv` | 14 个方法（含 `getSheetOnReadCsvResult`） |
| 40 | `summarizeSheets` 不再 `filter(Boolean)` | `summarizeSheets` |
| 41 | `summarizeSheets` 的 `name` 缺失写成 JSON `null` | `summarizeSheetsNamelessSheet` |
| 42 | `summarizeSheets` 键序：`rowCount` 提到 `headers` 前 | `summarizeSheets` / `summarizeSheetsKeyOrder` / `summarizeSheetsNamelessSheet` |
| 43 | `getSheet` 取最后一个匹配 | `getSheetDuplicateNames` |
| 44 | `getSheet` 的 `Objects.equals` → `name.equals` | `getSheet` / `getSheetUndefinedName` |
| 45 | `VectorQaSheet.toJson` 无条件写 `rows` 键 | `summaryShapedSheetHasNoRows` |
| 46 | `VectorQaWorkbook.toJson` 无条件写 `sheets` 键 | `nullSheetsWorkbookOmitsKeyFromJson`（**新增 Java-only 测试**） |

### 3.29 vector-qa 的 **xlsx** 通道（`tools/vector-qa/workbook.js` 的 `readWorkbook`）的 golden 怎么复算（批次 V2b，Phase 4）

Phase 4 的第四批，也是**第一批动到 server 侧**的（POI 只在 server）。同一个生成器
（`parity/dump-vectorqa.js`，1485 → **1730 行**）加了 **B 段**，并且**一次跑写两份 golden**
（新增 `--server-out`，做法沿用 `dump-docparse.js` 的「一次写三份」先例）：

```bash
cd graph-builder-java
node parity/dump-vectorqa.js --node-repo=../graph-builder --work-dir=/tmp/gb-vq \
  --core-out=graph-builder-core/src/test/resources/parity/vectorqa-golden.json \
  --server-out=graph-builder-server/src/test/resources/parity/vectorqa-workbook-golden.json
# → vectorqa golden: 311 例（core：A 段存储层 + D 段文本抽取 + C 段 CSV 通道）
# → vectorqa workbook golden: 40 例（server：B 段 xlsx 通道）
md5sum graph-builder-core/src/test/resources/parity/vectorqa-golden.json \
       graph-builder-server/src/test/resources/parity/vectorqa-workbook-golden.json
# → 4e2208fdcecf03b75dfca3f631dbd67f   （154972 字节，**与 V2a 交付时逐字节相同**）
# → ae45e633a364d398a2b2147e53cbb594   （28940 字节，本批新增）
bash parity/verify-goldens.sh --only=vectorqa     # → 一致 1 · 漂移 0（3s）
```

⚠ **`--server-out` 不能省**：省了 B 段 golden 就不重算，`verify-goldens.sh` 的漂移门禁
会**静默漏掉**它（门禁的命令清单是**直接从 README 的 bash 块抽**的，见 §3.25）。
`WATCHED` 早已覆盖 server 的 parity 资源目录，所以本批唯一动作就是把这一行补进 README。

⚠ **core 那份 311 例逐字节未变**（`cmp` 实证，不是「md5 看着像」）。B 段是**纯读**通道
（不碰 `fs` / 时钟 / 随机源），生成器只**追加**了 `--server-out` 的写出逻辑与 B 段的
`serverCases`，A/C/D 三段的构造代码一行未改。

**两份 golden 的分工**（为什么要拆成两份，而不是塞进同一份）：

| 文件 | 模块 | 段 | 例数 | 机械抽取串 | 消费它的夹具 |
| --- | --- | --- | --- | --- | --- |
| `vectorqa-golden.json` | **core** | A（存储 89）+ D（文本 113）+ C（CSV 109） | **311** | **19** | `core/vectorqa/VectorQaGolden`（740 行） |
| `vectorqa-workbook-golden.json` | **server** | B（xlsx 40） | **40** | **16** | `server/parity/VectorQaWorkbookGolden`（381 行） |

⚠ 上表是**本批（V2b）交付当时**的快照。批次 **V3a** 之后 core 那份变成
**A + D + C + F 四段 / 366 例 / 32 条机械抽取串**，夹具 `VectorQaGolden` 740 → **1147 行**；
批次 **V3b-1** 之后再变成 **A + D + C + F + G0（三个顶层段）/ 525 例 / 45 条机械抽取串**，
夹具 1147 → **1644 行**（server 那份**两次都未变**）⇒ 现值见 §3.31，**拆成两份的理由不变**。

拆开的理由是**依赖方向**：B 段的每一例都要真跑 POI 读二进制夹具，而 POI 是 server 模块的
`<optional>` 依赖 ⇒ 用例只能落 server；反过来 `VectorQaGolden` 在 core，**server 的测试能读它、
core 的测试读不到 server 的**，但把 B 段塞进 core 的 golden 会让「core 的 golden 里有 core
跑不了的例」——`assertCovered()` 那条覆盖守卫会**永远红**。⇒ 各模块一份、各自一套
`assertTotal()` / `assertSources()` / `assertCovered()`。

**B 段与 C 段最大的不同：两条通道里 `raw` 指的是不同调用的不同参数**（台账 **#229**）。
`readWorkbook` 的两个调用**都不传 `raw`**，而 `make_json_row` 的第一行是
`raw = o.raw || !hasOwnProperty(o,"raw")` ⇒ 求值为 **true** ⇒ 走 `row[hdr[C]] = v`（**原始值**）。
于是 Java 侧要复刻的四层与 C 段**只有第一层同名**：

| 层 | SheetJS 的函数 | Java 落点 | 这一层决定什么 |
| --- | --- | --- | --- |
| 1 | `firstbyte` 的 **`case 'buffer'`** + `readSync` 的分发 `switch` | `core/vectorqa/VectorQaBinaryFormats.labelOf` | 上传的到底是 zip / cfb / biff / prn / xlml / utf16 / …。⚠ 看的是**原始字节**（不是 C 段那种 `bstrify` 之后的），于是 `0xD0` / `0xFF` / `0x89` 三支**在这条通道上可达**（#230） |
| 2 | zip / cfb 解包（`parse_zip` / `parse_xlscfb`）+ `<dimension>` / refguess | `SheetJsRange.resolve`（`dimension` → `decode` → `accept`，回落 `guess`） | `!ref` 到底是什么。**三道门槛**见下面的 #232 |
| 3 | `sheet_to_json` 的表头行与 `defval` 矩形化 | `SheetJsGrid.headerStrings` + `rawRows` | 表头 = `String(v).trim()`（**JS 宽空白集**）、数据行 = `!ref` 的矩形、行比表头短补 `defval` 的 `''` |
| 4 | `make_json_row` 的四分支（`n` / `b` / `e` / 缺格） | `SheetJsCell.rawNode`（+ `rawValue` 给表头用） | 数字是 JSON 数字（**JS 字面量写法**）、布尔是 JSON 布尔、错误格 `v == 0 ? null : undefined`、缺格给 `defval` 且**不动 `isempty`** |

**B 段的四组用例**（40 例；`PoiWorkbookReaderTest` 用三个常量 + 九个单独 `@Test` 把它们
**分割覆盖**，`caseGroupsPartitionTheGolden` 那条守卫钉住「三组 + 九个正好是全部 40 键」）：

| 组 | 例数 | 夹具来源 | 打的是什么 |
| --- | --- | --- | --- |
| **B1** | **8** | 仓库里**已有的** 6 个 `sample*`（2D-2 建的，一个字节都没改）+ 2 个投影/异常例 | 真实规模语料：`sample-tree` / `sample-formats` / `sample-edge` / `sample-nodim`（无 `<dimension>` ⇒ 走 refguess）/ `sample-date1904`（1904 在 raw 模式**不可观察**）/ `sample-legacy.xls`（BIFF8 同形）；另 `sample-corrupt.xlsx` **抛**、`sample-large.xlsx` 走**投影**（产物 20KB 量级，只记形状 + 校验和） |
| **B2** | **18** | V2b 追加的 17 个 `vq-*` 夹具（**每个只改一个变量**）+ 1 个链路例 | 单变量口径：数字种类 / 表头字符串化与 trim / 表头 raw 值 / 数据行不 trim / 短行补齐 / 范围内空行保留 / `!ref` 指到无格区 / `!ref` 指偏 / 无 `!ref` / 公式取缓存值 / 8 个错误码 / `NaN` → JSON `null` / 日期序列号不格式化 / 文本样数字仍是字符串 / 多表表序与原名 / 隐藏行列仍出现 / `.xls` 同形；`vq-chain` 那例把 `readWorkbook → summarizeSheets → getSheet` **三段链路**串起来 |
| **B3** | **10** | 生成的字节串 + 2 个已有夹具 | **8 条已登记的行为分叉**（见下表）+ `docx` 字节**两侧都抛** + `null` 入参（Node `TypeError` ↔ Java `NPE`） |
| **B4** | **4** | 3 个已有夹具 | `readCsv`（**C 段的函数**）拿到二进制字节时会怎样：xlsx / 坏 xlsx / docx 三条 Node **也抛**（⇒ V2a 的「明确拒绝」是对的），`.xls` 那条 Node **成功**但落 DSV 支（#231） |

⚠ **B 段的夹具刻意不与 2D-2 那组合并**：2D-2 的 `parse-document` 走**渲染值 `cell.w`**
（`PoiXlsxTextExtractor`），V2b 的 `readWorkbook` 走**原始值 `cell.v`**（`PoiWorkbookReader`），
同一份夹具喂两个出口会得到**相反**结论。所以 `build-binary-fixtures.js` 在 V2b 之后是
「14 个 `sample*` + 18 个 `vq-*`」共 **32 个 / 786656 字节**
（⚠ **V7 又追加 3 个 `vq-routes*`**——源表 / 测试集 / 空表，只被 L 段读，B / G 两段一个都不碰
⇒ 现在是 **35 个 / 841371 字节 ≈ 822KB**，脚本 **687 行**）。
⚠ 造夹具还有一条坑：`{t:'e', v:0x00}` 会被 SheetJS 写成 `#NULL!`（错误码 0），
想让某格是「空」必须**压根不写这格**（写了就是 `t:'z'`，与「不存在」在 `defval` 上等价、
但在 `!ref` 生长上不等价）。

**16 条机械抽取串**（server golden 的顶层 `*Source` 键，由
`VectorQaWorkbookGolden.assertSources()` 逐字比对；纪律 10 的延续，台账 #225）。
⚠ 其中 **12 条来自 `node_modules/xlsx/xlsx.js`**、2 条来自 `routes/vector-qa.js`、
2 条来自被测模块 `workbook.js`——`readWorkbook` 本身只有 7 行，语义全在依赖里：

| 键 | 抠的是哪一段 | Java 侧对应量 |
| --- | --- | --- |
| `readWorkbookSource` | `workbook.js` 的 `readWorkbook` 全函数（7 行） | 「`type:'buffer'` + **两个调用都不传 `raw`** + `header:1, defval:''`」三个口径 |
| `headerTrimSource` | `readWorkbook` 里的 `headers: (aoa[0] \|\| []).map(v => String(v).trim()), rows: aoa.slice(1)` | `SheetJsGrid.headerStrings`（`jsTrim`）+ `rawRows`（从第 1 行起） |
| `routeMagicGuardSource` | `routes/vector-qa.js` 的 `XLSX_MAGIC` 守卫 | **不是**被移植的代码，而是「B3 那 8 条分叉在生产上不可达」的**前提证据** |
| `routeDispatchSource` | `parseTable` 的 `ext === '.csv' ? readCsv(buffer) : readWorkbook(buffer)` | 两条通道的**分界**（B4 组存在的理由） |
| `firstByteBufferSource` | `firstbyte` 的 `case 'buffer': return [f[0], …, f[7]];` | `VectorQaBinaryFormats.firstEight`（**原始字节**，与 C 段的 `bstrify` 版本相反） |
| `readSyncDispatchSource` | `readSync` 的整个首字节 `switch` | `VectorQaBinaryFormats.labelOf` 的 14 条分支表 |
| `jsonRowRawPickSource` | `make_json_row` 的 `row[hdr[C]] = raw && (val.t !== "n" \|\| …) ? v : format_cell(…)` | **#229 的原文证据**：`raw` 为真 ⇒ 取 `v` 不取 `format_cell` ⇒ SSF 不参与 |
| `jsonRowDefvalSource` | `make_json_row` 的缺格支（`if(defval === undefined) continue; if(hdr[C] != null) row[hdr[C]] = defval;`） | `SheetJsGrid` 的矩形化；⚠ 这一支**不动 `isempty`** |
| `jsonRowErrorSource` | `case 'e': v = (v == 0 ? null : void 0); break;` | `SheetJsCell.rawNode` / `rawValue` 的错误格三值（只有 `#NULL!` 落 JSON `null`） |
| `jsonRowBlankrowsSource` | `if((row.isempty === false) \|\| (header === 1 ? o.blankrows !== false : !!o.blankrows)) out[outi++] = row.row;` | 范围内空行**保留**（`header===1` 时看的是 `blankrows !== false`） |
| `sheetToJsonNoRefSource` | `if(sheet == null \|\| sheet["!ref"] == null) return [];` | 「无 `!ref` ⇒ `{headers:[], rows:[]}`」这条短路 |
| `dsvTypeGuessSource` | `finish_cell` 的类型猜测（`else if(s == "TRUE") { cell.t='b'; … }`） | **B 段回落支**用（C 段被 `o.raw` 短路了）⇒ 分叉产物里数字是数字 |
| `setTextArrSource` | `PRN.set_text_arr` 全函数 | 同上 |
| `dimRegexSource` | `var dimregex = /"(\w*:\w*)"/;` | `SheetJsRange.dimension` 的**冒号检查**（#232 ①） |
| `dimWindowSource` | `var ref = data1.slice(ridx,ridx+50).match(dimregex); if(ref) parse_ws_xml_dim(s, ref[1]);` | 50 字符**窗口**（#232 ②） |
| `dimValiditySource` | `parse_ws_xml_dim` 全函数（含 `d.s.r<=d.e.r && d.s.c<=d.e.c && d.s.r>=0 && d.s.c>=0`） | `SheetJsRange.accept` 的**有效性检查**（#232 ③） |

**#232 是怎么被挖出来的（2D-2 那批为什么没发现）**：`!ref` 有两条来源，
`<dimension ref="…"/>` 与 refguess。V2b 造 `vq-nocells.xlsx`（`!ref` 指到一格都没有的区域）
与 `vq-noref.xlsx`（压根没有 `<dimension>`）时发现，**「单元格 dimension」`<dimension ref="A1"/>`
不被 SheetJS 采纳**——三道门槛缺一不可：① `dimregex` 要求 ref 里**有冒号**；
② 只在 `data1.slice(ridx, ridx+50)` 的 **50 字符窗口**里找；
③ 找到后还要过 `parse_ws_xml_dim` 的有效性检查。
2D-2 那批看不见这件事，是因为它的出口 `sheetEntry` 会**把表头行切掉再滤掉空表头**：
于是「1×1 全空」与「零行」两种情况产物**完全相同**，`toCsv` 两边都给 `""`。
只有 V2b 这种**直接钉 AOA 形状**（`headers` / `rows` 的长度与内容）的出口才分辨得出来。
⚠ 连带一条生成器纪律（**纪律 11**）：`XLSX.write` 写出的 ref **恒为升序**，
所以「倒序 ref」「零格但有 `!ref`」「单元格 dimension」这三种夹具**用生成器造不出来**——
第一种只能在测试里用**内存工作簿**手写 `<dimension ref="B1:A2"/>`
（`reversedDimensionReferenceIsRejected`），第三种**根本造不出来**，只能靠上面那三条
`dim*Source` 抽取串当早期信号。

**8 条已登记的行为分叉（台账 #230）**：`readWorkbook` 拿到「不是表格的字节」时，
SheetJS 会**回落到别的解析器并成功返回**，Java 侧一律抛 `VectorQaTextFormatException`。
golden 照实记 Node 的产物，测试**同时**断言两边（#226 / #69 同法）：
`nonSpreadsheetBytesAreRejected` 断言「Java 抛、且 `branch()` 说得出是哪条」，
`divergentNodeResultsReallyDoGuessTypes` 断言「golden 里记的确实是 Node 的成功产物」
（否则「Node 也拒绝」就不叫分叉），`divergentBranches` 断言「这 8 条都落在
`isPoiReadable == false` 的分支上」（否则会退化成**漏移植**而不是分叉）。

| 用例 | 字节 | Node 落到 | `branch()` | Node 的产物 |
| --- | --- | --- | --- | --- |
| `readWorkbookCsvBytesFallsBackToDsvWithTypes` | `a,b,c\n1,TRUE,x\n` | `read_prn` 的 DSV 支 | `prn` | `rows:[[1,true,"x"]]`——**带类型猜测**，与 C 段的全字符串口径**相反** |
| `readWorkbookTsvBytesSniffsTab` | 同上但用 `\t` | `guess_sep` 嗅出 TAB | `prn` | `rows:[[1,2]]` |
| `readWorkbookBomCsvBytesStripsBom` | 带 `EF BB BF` 的 CSV | debom 后走 DSV | `prn` | 表头不带 BOM |
| `readWorkbookPdfBytesReadAsPrn` | `sample.pdf` | `%PDF` 不是任何魔数 ⇒ PRN | `prn` | 每行按第一个空格切首列（**真的把 PDF 当文本读了**） |
| `readWorkbookEmptyBufferSingleEmptyHeader` | `[]`（空 Buffer） | `firstbyte` 全 `undefined` ⇒ PRN | `prn` | `{name:'Sheet1', headers:[''], rows:[]}` |
| `readWorkbookHtmlBytesParsesTable` | `<table>…` | `html_to_sheet` | `xlml` | `rows:[[1]]`（数字**是数字**） |
| `readWorkbookXlmlBytesYieldsNoSheets` | 合法 XLML 但无 `Worksheet` | `parse_xlml` | `xlml` | `{sheets:[]}`——**空数组，不是抛** |
| `readWorkbookUtf16BytesDecoded` | `FF FE` + UTF-16LE | `read_utf16` 解码后走 DSV | `utf16` | `rows:[[1,2]]` |

**为什么这 8 条可以接受**（`routeMagicGuardSource` 那条抽取串存在的意义）：
`routes/vector-qa.js` 的 `parseTable` 在调 `readWorkbook` **之前**就用
`XLSX_MAGIC`（`50 4B 03 04`）把非 zip 字节挡掉了 ⇒ **这 8 条支在生产上不可达**。
所以这里不是「Java 少移植了功能」，而是「Node 有一个上游守卫，Java 把守卫下移到了
`isPoiReadable`」。⚠ 但**守卫本身必须逐字抠进 golden**：宿主哪天把 `XLSX_MAGIC` 那行删了，
`routeMagicGuardSource` 就变 ⇒ golden 变 ⇒ `assertSources()` 红，这是「分叉从不可达
变成可达」的唯一早期信号。

**B3 的另外两例不是分叉**（两侧都抛，只比「抛了没有」+ Java 侧抛的是**哪一种**）：

- `readWorkbookDocxBytesThrows`：docx **也是 zip** ⇒ `labelOf` 给 `zip` ⇒ `isPoiReadable` 放行
  ⇒ 必须是**试过 POI 之后**才炸（`assertThat(catchThrowable(...)).isNotInstanceOf(VectorQaTextFormatException.class)`），
  不是在首字节分发被拒。Node 的措辞是 `Could not find workbook`（底层库文案，不比）。
- `readWorkbookNullThrows`：Node 是 `TypeError: Cannot read properties of null (reading '0')`
  （`firstbyte` 读 `null[0]`），Java 对位成 **NPE**。⚠ `assertThrowsAny` 只比「抛了没有」，
  必须再钉**抛的是哪一种**：若退化成 `VectorQaTextFormatException(prn)`，就等于把
  「入参是 `null`」当成了「这不是 xlsx」，而 V7b 的路由靠**异常类型**分 400 / 500 ⇒
  会回错状态码（反向验证第 18 条只有这半句能抓红）。

**B4 那 4 例是给 #231 用的**：它们打的是 **C 段的 `readCsv`**（不是 `readWorkbook`），
放在 B 段是因为**只有 server 有二进制夹具**。三条 `zip` 支 Node **也抛**
（`Bad compressed size: …` / `Unsupported ZIP file` / `Unsupported ZIP Compression method NaN`，
都是底层库措辞 ⇒ 只比「抛了没有」+ Java 侧 `branch() == "zip"`），
证明 V2a 的「明确拒绝」是对的；第四条 `.xls` 是唯一一条 Node **成功**的，
而它把「V2b 把 `readCsv` 的 `zip` / `cfb` 两支改成转交 POI」这条原计划**彻底证伪**：
`readCsv` 先把 Buffer 解成字符串、`XLSX.read` 再 `bstrify` 回去，而 `bstrify` 是
`!data.match(/[^\x00-\x7F]/) ? data : utf8write(data)` ⇒ `D0` 解出来的 U+FFFD 是非 ASCII
⇒ **重新按 UTF-8 编码 ⇒ 首字节变成 `EF BF BD`** ⇒ 分发落到 `case 0xEF` 的 `read_prn`，
**跟 CFB 一点关系都没有**。于是 Node 的产物是「把 .xls 字节当乱码 CSV 读」，
而 V2a 已经逐字移植了那条 DSV 通道 ⇒ **两侧投影逐字相等**（`assertCase` 比的是**相等**，
不是「不同」）；转交 POI 反而会得到一份**干净**的解析结果，那才是凭空造出来的新分叉。
⚠ 这一例产物 20KB 量级 ⇒ 只记**投影**（`sheetCount` / `name` / `headerCount` / `rowCount` /
`firstHeaderLength` / `asciiOnly`），并且额外断言 `asciiOnly == false`
（乱码表头里有 U+FFFD，正好证明走的是 DSV 而不是 BIFF 解析）与 `name == "Sheet1"`
（DSV 支的表名恒为 `Sheet1`，CFB 支会给真实表名）。

**反向验证：26 处变异 → 25 RED + 1 条可证明等价（ⓒ）**（脚本 `/tmp/mutv2b.py`，
第 20 条另用 `/tmp/mutv2b_20.py` 单跑；判据见 §3.25 与台账 #224）。
第一轮 **22/26**，4 处 GREEN（台账 **#233**）：3 处属 ⓐ（产物根本没进 golden）已补测转红，
1 处给出等价证明 ⇒ 这是 vector-qa 系列**第一条 ⓒ**。

⚠ **本批新撞的判定坑（模块感知的 `EXPECT`）**：`-Dtest=` 里混了 core 与 server 的类时，
若变异打在 **core 文件**上，reactor 会**停在 core** ⇒ server 的 surefire 报告**根本不生成**
⇒ `EXPECT` 里那两个 server 类「没跑」被判 `INVALID`（既不算红也不算绿）。
⇒ `EXPECT` 必须与变异文件所在模块匹配：`mutv2b.py` 只选 server 的两个类
（`-Dsurefire.failIfNoSpecifiedTests=false` 让无匹配测试的 core 直接过 ⇒ reactor 继续到 server），
打在 core 的 `VectorQaBinaryFormats` 上的第 20 条另用 `mutv2b_20.py`
（`TESTS=VectorQaBinaryFormatsTest`）。这与「BUILD SUCCESS 不足以判定 GREEN」是同一类错误的另一面。

| # | 变异 | 结果 | 抓红的用例 |
| --- | --- | --- | --- |
| 1 | `SheetJsRange.dimension` 不再要求 ref 带冒号（#232 ①） | RED | `existingBinaryFixtures` / `syntheticFixtures` |
| 2 | `SheetJsRange.accept` 去掉 `s<=e` 检查（倒序 ref 被采纳） | RED（**补测后**） | `reversedDimensionReferenceIsRejected`（**新增 Java-only**） |
| 3 | `SheetJsRange.resolve` 忽略 `<dimension>`、一律走 refguess | RED | `syntheticFixtures` |
| 4 | `SheetJsRange.guess` 的空表判定放宽成 `endRow < 0` | **ⓒ 等价** | —（判据见下） |
| 5 | `SheetJsRange.decode` 把行段与列段接反 | RED | 8 处失败（`existingBinaryFixtures` / `syntheticFixtures` / `headersTrimmedButRowsAreNot` / `largeFixtureProjection` / `nanDiffersBetweenHeaderAndRow` / `numericLiteralsUseJsSpelling` / `reversedDimensionReferenceIsRejected` + `@AfterAll` 覆盖守卫） |
| 6 | `SheetJsGrid.headerStrings` 不再 trim | RED | `headersTrimmedButRowsAreNot` / `syntheticFixtures` |
| 7 | `headerStrings` 改用 JDK `String#trim`（不吃 U+00A0） | RED | `headersTrimmedButRowsAreNot` / `syntheticFixtures` |
| 8 | `rawRows` 从第 0 行起（表头没被切掉） | RED | `chainWithSummarizeAndGetSheet` / `existingBinaryFixtures` / `headersTrimmedButRowsAreNot` / `largeFixtureProjection` / `syntheticFixtures` |
| 9 | `SheetJsGrid.read` 的行数改用 POI `getLastRowNum` 而不是 `!ref` | RED | `existingBinaryFixtures` / `syntheticFixtures` |
| 10 | `rawRows` 逐格字符串化（丢掉 raw 的原类型） | RED | `existingBinaryFixtures` / `nanDiffersBetweenHeaderAndRow` / `numericLiteralsUseJsSpelling` / `syntheticFixtures` |
| 11 | `SheetJsCell.rawNode` 的 `'e'` 支一律给 `null` | RED | `existingBinaryFixtures` / `syntheticFixtures` |
| 12 | `rawNode` 的 `'e'` 支一律给空串 | RED | `existingBinaryFixtures` / `syntheticFixtures` |
| 13 | `rawNode` 的 `'n'` 支改用 `DoubleNode` | RED | `existingBinaryFixtures` / `nanDiffersBetweenHeaderAndRow` / `numericLiteralsUseJsSpelling` / `syntheticFixtures` |
| 14 | `SheetJsCell.rawValue` 的 `'e'` 支一律给 `"null"` | RED | `nanDiffersBetweenHeaderAndRow` / `syntheticFixtures` |
| 15 | `rawValue` 的 `'n'` 支改用 JDK `Double.toString` | RED | `nanDiffersBetweenHeaderAndRow` / `syntheticFixtures` |
| 16 | `rawNode` 的 `'b'` 支给字符串而不是 JSON 布尔 | RED | `syntheticFixtures` |
| 17 | `PoiWorkbookReader` 去掉 `isPoiReadable` 守卫（全交 POI） | RED | `nonSpreadsheetBytesAreRejected` |
| 18 | `PoiWorkbookReader` 去掉 `null` 入参的 `requireNonNull` | RED（**收紧断言后**） | `nullContentThrows`（改为断言 **NPE 且不是** `VectorQaTextFormatException`） |
| 19 | 表名多 trim 一次 | RED | `syntheticFixtures` |
| 20 | `VectorQaBinaryFormats` 的 zip 判定不再要求 `n[2]<9 && n[3]<9` | RED（**补测后**，用 `mutv2b_20.py`） | `zipBranchRequiresLowVersionBytes` / `missingBytesNeverSatisfyComparisons`（**新增 core 测试类**） |
| 21 | BOM 支一律判成 XLML（丢掉 `head[3] == 0x3C`） | RED | `divergentBranches` / `nonSpreadsheetBytesAreRejected` |
| 22 | `firstEight` 不做 `& 0xFF`（符号扩展） | RED | `divergentBranches` / `existingBinaryFixtures` / `nonSpreadsheetBytesAreRejected` / `syntheticFixtures` |
| 23 | `Json.jsNumber` 的整值阈值放大到 `1e30` | RED | `numericLiteralsUseJsSpelling` / `syntheticFixtures` |
| 24 | `jsNumber` 不再把 `NaN` / `Infinity` 折成 `null` | RED | `nanDiffersBetweenHeaderAndRow` / `syntheticFixtures` |
| 25 | `JsNumberNode.serialize` 改用 `writeNumber(double)` | RED | `numericLiteralsUseJsSpelling` / `syntheticFixtures` |
| 26 | `JsNumberNode.jsText` 改用 JDK `Double.toString` | RED | `numericLiteralsUseJsSpelling` / `syntheticFixtures` |

**第 4 条的等价证明（ⓒ）**：`SheetJsRange.guess` 里
`endRow < startRow || endColumn < startColumn` 与 `endRow < 0` **恒等价**。
判据：`startRow` / `startColumn` 是对**同一个** `SheetJsCell.exists` 过滤集取 `min`、
`endRow` / `endColumn` 取 `max`。非空 ⇒ `min ≤ max` ⇒ 两个不等式**同假**；
空集 ⇒ `start = Integer.MAX_VALUE`、`end = -1` ⇒ **同真**。
⚠ 这是「按产物算而不是按代码看」的反面教材：两个表达式**长得完全不像**，
但在这个类的不变量下可证明恒等 ⇒ 登记为等价变异而**不是**补夹具。

### 3.30 vector-qa 的**数值核**（`tools/vector-qa/checks.js` 的 `buildDataset` + 九个纯数值函数）的 golden 怎么复算（批次 V3a，Phase 4）

Phase 4 的第五批，**回到纯 core**（零新增依赖、宿主无需注册 SPI、`server` 侧一行未动）。
同一个生成器（`parity/dump-vectorqa.js`，1730 → **2183 行**）加了 **F 段**，
只写 core 那份 golden：

```bash
cd graph-builder-java
node parity/dump-vectorqa.js --node-repo=../graph-builder --work-dir=/tmp/gb-vq \
  --core-out=graph-builder-core/src/test/resources/parity/vectorqa-golden.json \
  --server-out=graph-builder-server/src/test/resources/parity/vectorqa-workbook-golden.json
# → vectorqa golden: 366 例（core：A 段存储层 + D 段文本抽取 + C 段 CSV 通道 + F 段数值核）
#   ids 31 / paths 4 / task 22 / ttl 13 / vectors 7 / jsonl 7 / atomic 5 / config 68 /
#   texts 45 / csv 87 / workbook 22 / maths 55
# → vectorqa workbook golden: 40 例 / 16 条机械抽取串（server：B 段 xlsx 通道，本批未变）
md5sum graph-builder-core/src/test/resources/parity/vectorqa-golden.json \
       graph-builder-server/src/test/resources/parity/vectorqa-workbook-golden.json
# → b7c384daf74fcb0955aa2c55e781773d   （186004 字节）
# → ae45e633a364d398a2b2147e53cbb594   （28940 字节，**与 V2b 交付时逐字节相同**，cmp 实证）
bash parity/verify-goldens.sh --only=vectorqa     # → 一致 1 · 漂移 0（1s）
```

⚠ `--server-out` 仍然**不能省**（F 段不进 server golden，但省了 B 段就不重算，门禁会静默漏掉它）。
⚠ **确定性已双跑实证**：换两个不同的 `--work-dir` 各跑一次，core 与 server 两份产物的 md5
都逐字节相同。

**A/C/D 三段的 311 例逐字未变**，用**子对象比对**实证（不是只看 md5）：新旧两份 golden 的
顶层键集合相同，唯一发生变化的顶层键是 `maths`，其中唯一变化的用例是 `round4Table`
——反向验证补的那一行（台账 **#234**）。

**移植面与 golden 的对应**（`checks.js` 1061 行里，V3a 只取「数值核」这一段；
剩下的 `runChecks` / `buildPairs` / `judge` / `topList` / `textChecks` / `toCsv` 是 V3b）：

| Node（`checks.js`） | 行 | Java 落点 | 可见性 | golden 组 | 例数 |
| --- | --- | --- | --- | --- | --- |
| `EXACT_PAIR_LIMIT` | :25 | `VectorQaMaths.EXACT_PAIR_LIMIT` | public | F9 | 1 |
| `HIST_BIN` | :26 | `VectorQaMaths.HIST_BIN` + `HIST_BINS`（**算出来的**） | public | F9 | 1 |
| `buildDataset` | :55 | `VectorQaDataset.build` + `Item` | public | **F1** | **13** |
| `cosineToRows` | :80 | `VectorQaMaths.cosineToRows` | public | F2 | 5 |
| `cosineOfRows` | :91 | `VectorQaMaths.cosineOfRows` | ⚠ Node 侧**模块私有** | F2 | 3 |
| `normalizeVector` | :99 | `VectorQaMaths.normalizeVector` | public | F3 | 5 |
| `quantile` | :110 | `VectorQaMaths.quantile` | public | F4 | 7 |
| `describeSorted` | :119 | `VectorQaMaths.describeSorted` + `Stats` | public | F5 | 5 |
| `describeValues` | :130 | `VectorQaMaths.describeValues` | public | F5 | 4 |
| `makeFineHistogram` | :135 | `VectorQaMaths.makeFineHistogram` + `FineHistogram` | ⚠ Node 侧**模块私有** | F6 | 8 |
| `histogramIndex` | :153 | `VectorQaMaths.histogramIndex` | ⚠ Node 侧**模块私有** | F7 | 1 |
| `round4` | :283 | `VectorQaMaths.round4` | public | F8 | 2 |
| `module.exports` 表面 | :1044 | `CHECKS_EXPORTS_SOURCE`（**从串里解析**出清单） | — | F9 | 1 |

合计 **55 例**。F1 的 13 例由 `VectorQaDatasetTest`（332 行 / **19** 个方法）对拍，
F2–F9 的 42 例由 `VectorQaMathsTest`（556 行 / **26** 个方法）对拍，
两个类各带 **6** / **8** 个 Java-only 断言。

**三个私有函数怎么拍到的**：沿用批次 3B-2 的「**追加导出副本**」手法——`checks.js` 原件只读，
所以生成器把它**复制**进 `--work-dir` 沙箱成 `checks-with-private.js`，在末尾 append 一行
`module.exports.__private = { cosineOfRows, makeFineHistogram, histogramIndex, EXACT_PAIR_LIMIT, HIST_BIN, HIST_BINS: Math.round(2/HIST_BIN), FINE_BINS: 20001, fineBinIndex: … };`，
然后 `require` **副本**（这行必须在 `require` 之前写好）。`checksExportsSurface` 那例
反过来钉住「这三个确实**不在** `module.exports` 里」⇒ 哪天 Node 把它们导出了，
golden 的 `privateOnes` 会变空、这里就红。Java 侧没有「模块私有」这一层，
`cosineOfRows` / `makeFineHistogram` / `histogramIndex` 只能是 `public`，
约定写在 `VectorQaMaths` 的类注释里：**只有 `VectorQaDataset` 与后续的 `VectorQaChecks` 调用**。

**F 段独有的两条编码纪律**（这是本批最容易踩错的地方，写错不会报错、只会让数值从第一位起分叉）：

| 方向 | 生成器 | 为什么 |
| --- | --- | --- |
| **入参** | `jsnum(v)` = `Object.is(v, -0) ? '-0' : String(v)` | 保住 `-0` 的**符号位**（`String(-0)` 会丢成 `"0"`），`NaN` / `Infinity` 也写成 `Double.parseDouble` 能解回的字面量 ⇒ Java 侧还原出**同一个 double** |
| **产物** | `outnum(v)` = JS 原生 `String(v)` | 它把 `-0` 写成 `"0"` ⇒ **「产物里看不到 `-0`」不是丢了信息，而是被钉住的行为**（红线 #7）。Java 侧必须用 `JsNumbers.toString`：`Double.toString` 会写成 `"-0.0"`、Jackson 默认会写成 `-0.0` |
| **向量行** | `f32row(row)` = 先真的过一遍 `Float32Array`，再记 float32 精确值的字面量 | 红线 #2 要求「float32 读入 → **float64** 归一化」。Java 侧 `(float) Double.parseDouble(s)` 因此拿回**逐位相同**的 float32。⚠ 直接塞 JSON 数字是**错的**：`0.1` 会被 Java 当成 double `0.1`，而 Node 那边是 float32 的 `0.10000000149011612` ⇒ 归一化结果从第一位起就分叉 |

**JS 的「整数样对象键」陷阱**（台账 **#236**）：`quantile` / `histogramIndex` / `round4`
三张表原先想记成 `{ "0": …, "0.05": … }` 这样的对象，但 **JS 的对象键里「整数样键」
（`"0"` / `"1"` / `"2"`）会被提到最前面并按数值升序排**，与 `QUANTILES` 的插入序不同，
而 Jackson 的 `ObjectNode` **保插入序** ⇒ 用对象必然分叉。三张表因此一律记成
**`[输入, 输出]` 二元组的数组**。这是「两侧容器语义不同」的又一条，与 #187（`Map` 的遍历序）同类。

**红线 → 用例的映射**（`docs/05` §6 的第 2–9 条，本批全部落地）：

| 红线 | 钉它的用例 |
| --- | --- |
| #2 float32 读入 → float64 归一化 | `buildDatasetFloat32WidenedToFloat64`（`1e-45` 是 float32 最小次正规数：float 累加得 0 ⇒ 抛「范数为 0」，double 累加归一化后是 **1**）+ Java-only `javaOnlySubnormalFloat32SurvivesNarrowing` |
| #3 `!(n > 0)` 的三值语义 | `buildDatasetNaNNormThrows` / `normalizeVectorNaNNormThrows`（NaN 与全零走**同一条**、同一段文案） |
| #4 夹取发生在**每次内积之后** | `cosineToRowsClampsAboveOne` / `cosineToRowsClampsBelowMinusOne` / `cosineOfRowsSelfIsExactlyOne`（自点积算出 `0.9999999999999999` 时**不会**被抬成 1）+ Java-only `javaOnlyClampPassesNaNThrough` |
| #5 分位数是 numpy 默认的线性插值口径 | `quantileFloatPositionRounding`（`n = 8, q = 0.05` ⇒ `pos = 0.35000000000000003` ⇒ 结果 `1.3500000000000001` **不是** `1.35`）+ `quantileEmptyReturnsNull` + `quantileDoesNotSortItsInput` |
| #6 排序是数值序（不是字典序） | `describeValuesSortsNumericallyNotLexically`（`[10,9,2,1]`）+ `describeValuesNegativeZeroSortsBeforePositiveZero`（TypedArray 的 `SortCompare` 显式规定 `-0 < +0`，与 `Arrays.sort(double[])` 同口径）+ Java-only `javaOnlyArraysSortMatchesTypedArrayOrder` |
| #7 `round4` 与 `-0` 的序列化 | `round4Table`（**18 行**）+ `round4NegativeZeroKeepsSignInternally` + `describeSortedNegativeZeroMinSerializesAsZero` + `buildDatasetNegativeZeroComponentStaysNegativeZero` |
| #8 精确 / 近似两条分位数通道 | `checksConstants`（阈值本身）+ `exactPairLimitSource` / `histBinSource`（原文机械抽取）+ F6 那 8 例走**近似**通道；⚠ **精确通道在 30M 对以下**，语料造不到 ⇒ 阈值改小再跑近似分支这件事**由 F6 直接调 `makeFineHistogram` 完成**，不需要造假语料 |
| #9 `histogramIndex` 的分箱边界 | `histogramIndexBinTable`（16 行，含 `-0.98` → **1**、`±Infinity` → `99` / `0`、`NaN` → **`NaN`**） |

**近似直方图那 8 例钉的是三条 JS 特有行为**（`makeFineHistogram` 只有 18 行，但三条都不显然）：
① **越界箱号被 TypedArray 静默丢弃**——`bins` 只有 20001 格，`v = 1.5` 的箱号是 25000，
写入**不报错也不生效**，而 `count` / `sum` / `min` / `max` **照常累加**；
极端情况下 `at(q)` 扫完所有箱都不满足 `acc > target` ⇒ 回落 `return max`
（`fineHistogramAboveRangeValueDroppedFromBins` / `…BelowRange…` / `…MeanMinMaxTrackOutOfRangeValues`）；
② **`at(q)` 返回的是箱下沿 `b / 10000 - 1` 而不是原值** ⇒ 单值 `0.2` 的分位数是
`0.19999999999999996`（`fineHistogramQuantileComesFromBinIndex`）；
③ **`count === 0` 时直接 `return describeSorted([])`** ⇒ 那一支**没有 `approximate` 键**
（`fineHistogramEmptyDescribesWithoutApproximateKey`；键的**存在性**也是产物）。
Java 侧的 `bins` 是普通 `double[]`，越界会抛 `ArrayIndexOutOfBoundsException`
⇒ 必须**显式加回**那道守卫，否则行为从「静默丢弃」变成「崩」。

**反向验证：46 处变异 → 45 RED + 1 条可证明等价（ⓒ）**（脚本 `/tmp/mutv3a.py`；
两个被测类都在 **core** ⇒ `EXPECT` 不存在 #233 那个「模块感知」的坑）。
第一轮 **44/46**，2 处 GREEN（台账 **#234** / **#235**）：1 处属 ⓐ（语料盲区，已补一行
golden 转红）、1 处给出等价证明。

| # | 变异 | 结果 | 抓红的用例 |
| --- | --- | --- | --- |
| 1 | `HIST_BIN` 从 `0.02` 改成 `0.05` | RED | `checksConstants` / `histogramIndexBinTable` / `javaOnlyHistBinsIsDerived` |
| 2 | `HIST_BINS` 写死 `100`（不再由 `HIST_BIN` 算出） | **ⓒ 等价** | —（判据见下，台账 #235） |
| 2b | `HIST_BINS` 多算一格（`100` → `101`，上界夹取跟着变 100） | RED | `checksConstants` / `histogramIndexBinTable` / `javaOnlyHistBinsIsDerived` |
| 3 | `FINE_BINS` 少一格（`20001` → `20000`） | RED | `checksConstants` |
| 4 | `Stats.toJson` 的键序把 `p5` 与 `p10` 调换 | RED | `describeSortedShape` / `javaOnlyStatsToJsonIsApiShape` |
| 5 | `Stats.toJson` 无条件写 `approximate` | RED | `describeSortedShape` / `javaOnlyStatsToJsonIsApiShape` |
| 6 | `Stats.empty` 的 `count` 从 0 变成 1 | RED | `describeSortedShape` / `describeValues` / `fineHistogram` / `javaOnlyStatsToJsonIsApiShape` |
| 7 | `cosineToRows` 不夹取 | RED | `cosineToRowsWithExternalQuery` / `cosineToRowsWritesIntoCallerBuffer` / `javaOnlyCosineToRowsReusesBuffer` |
| 8 | `clamp` 整体去掉（两条通道都不夹） | RED | `cosineOfRows` / `cosineToRowsWithExternalQuery` / `cosineToRowsWritesIntoCallerBuffer` |
| 9 | `clamp` 只夹上界（丢掉 `< -1` 那一支） | RED | `cosineToRowsWithExternalQuery` |
| 10 | `cosineToRows` 忽略 `qOff` | RED | `cosineToRowsQueryOffsetSelectsRow` |
| 11 | `cosineToRows` 返回 `out.clone()`（不再是调用方那个缓冲区） | RED | `cosineToRowsWritesIntoCallerBuffer` / `javaOnlyCosineToRowsReusesBuffer` |
| 12 | `normalizeVector` 的判据 `!(n>0)` → `n==0`（NaN 溜过去） | RED | `normalizeVectorThrows` |
| 13 | `normalizeVector` 累加不平方 | RED | `normalizeVector` |
| 14 | `normalizeVector` 的文案多带了文本 | RED | `normalizeVectorThrows` |
| 15 | `quantile` 空集返回 `NaN` 而不是 `null` | RED | `quantileTables` |
| 16 | `quantile` 的 `lo` 用 `round` 而不是 `floor` | RED | `describeSortedOnGivenOrder` / `describeValues` / `javaOnlyStatsToJsonIsApiShape` / `quantileTables` |
| 17 | `quantile` 的 `hi` 退化成 `lo`（不插值） | RED | 同第 16 条 |
| 18 | `quantile` 抹平 `pos` 的浮点误差 | RED | `describeSortedOnGivenOrder` / `quantileTables` |
| 19 | `describeSorted` 的均值改成从右往左累加 | RED | `describeSortedOnGivenOrder` |
| 20 | `describeSorted` 的 `min` 用真最小值（不再假设已排序） | RED | `describeSortedOnGivenOrder` |
| 21 | `describeValues` 不排序（红线 #6 的字典序陷阱） | RED | `describeValues` |
| 22 | `describeValues` 就地排序（改调用方的数组） | RED | `javaOnlyDescribeDoesNotMutateInput` |
| 23 | 近似直方图丢掉越界箱号的守卫 | RED | `fineHistogram` |
| 24 | 近似直方图不累加 `count` | RED | `fineHistogram` / `javaOnlyStatsToJsonIsApiShape` |
| 25 | `at(q)` 的比较 `acc > target` → `acc >= target` | RED | `fineHistogram` |
| 26 | `at(q)` 返回箱中心而不是箱下沿 | RED | `fineHistogram` |
| 27 | `describe` 丢掉 `count==0` 的早退（空集也多一个 `approximate`） | RED | `fineHistogram` |
| 28 | `histogramIndex` 用 `round` 而不是 `floor` | RED | `histogramIndexBinTable` |
| 29 | `histogramIndex` 丢掉下界夹取 | RED | `histogramIndexBinTable` / `javaOnlyHistBinsIsDerived` |
| 30 | `histogramIndex` 收成 `int`（`NaN` 变 0） | RED | `histogramIndexBinTable` |
| 31 | `round4` 用 JDK `Math.round`（`NaN` 变 0） | RED | `javaOnlyRound4NullAndHalfUpBins` / `round4NegativeZeroKeepsSignInternally` / `round4Table` |
| 32 | `round4` 先除后舍（乘除换序） | RED（**补例后**，台账 #234） | `round4Table` |
| 33 | `round4` 的 `null` 不再原样返回 | RED | `javaOnlyRound4NullAndHalfUpBins` / `round4Table` |
| 34 | `buildDataset` 不再对 `dim==0` 短路 | RED | `buildDatasetZeroDimThrowsEvenWhenLengthMatches` |
| 35 | `buildDataset` 的归一化累加留在 `float` 里（次正规数被 flush） | RED | **9 处失败**（`buildDatasetBasicShape` / `buildDatasetFloat32WidenedToFloat64` / `cosineOfRows` / `cosineToRows…` 三条 / `javaOnlyEveryRowHasUnitNorm` + `@AfterAll` 覆盖守卫） |
| 36 | `buildDataset` 的范数判据 `!(n>0)` → `n==0` | RED | `buildDatasetNaNNormThrows` |
| 37 | `buildDataset` 的范数文案不带出问题的文本 | RED | `buildDatasetNaNNormThrows` / `buildDatasetZeroNormThrows` / `javaOnlyErrorMessagesAndTypes` |
| 38 | `buildDataset` 不做归一化（`U` 直接是原值） | RED | **10 处失败**（第 35 条那批再加 `buildDatasetNegativeZeroComponentStaysNegativeZero`） |
| 39 | `rowOf` 改成首个胜出（重名文本取小行号） | RED | `buildDatasetDuplicateVectorTextLastRowWins` |
| 40 | `names` 改成首个胜出（同 ID 重复时保留第一次的名） | RED | `javaOnlyNamesKeepFirstPositionAndLastValueOnDuplicateId` |
| 41 | `blankToEmpty` 被去掉（`rec.name` 缺失时是 `null` 而不是空串） | RED | `buildDatasetNameFallbackToEmpty` |
| 42 | 条目的 `idx` 恒为 0 | RED | `buildDatasetItemsCarryTextMetadata` / `buildDatasetSharedTextAcrossIdsReusesRow` |
| 43 | `Item.toJson` 的键序把 `row` 提到最前 | RED | `buildDatasetItemsCarryTextMetadata` / `javaOnlyItemJsonUsesNumbersForIndexes` |
| 44 | `records` 不再回传 `extracted.ids()` | RED | `buildDatasetBasicShape` |
| 45 | `items` 不再是不可变视图 | RED | `javaOnlyViewsAreUnmodifiableAndBufferIsShared` |

**第 2 条的等价证明（ⓒ）**：`(int) JsNumbers.round(2.0d / 0.02d)` 与写死的 `100`
**逐位相同**。判据：`0.02` 的 double 真值是 `0.0200000000000000004163…`，
`2 / 0.02` 的精确商是 `99.999999999999997918…`，而 `100` 附近的 ulp 是 `1.42e-14`
⇒ 偏差 `2.08e-15 < ulp/2` ⇒ **商舍入到恰好 `100.0`**（Node 侧实测 `(2/0.02) === 100` 为 `true`）
⇒ `round(100.0) == 100.0`、`(int)` 得 `100`。⚠ 与 #233 ④ 同法：**两个表达式长得完全不像，
但在 IEEE 754 下可证明恒等** ⇒ 登记为等价变异而**不是**补夹具。
「算出来而不是写死」的价值不在可观测行为，而在**依赖显式**（`HIST_BINS` 与 `HIST_BIN`
必须一起改），以及第 **2b** 条证明的「多算一格立刻红」。

**「跑绿先怀疑夹具」累计 75 → 76 处**（1 条新 ⓐ，见 #234）。

### 3.31 vector-qa 的**前置纯函数**（`tools/vector-qa/checks.js` 的等价 ID / 运行参数 / 排序判定）的 golden 怎么复算（批次 V3b-1，Phase 4）

Phase 4 的第六批，仍然是**纯 core**（零新增依赖、宿主无需注册 SPI 或 Bean、`server` 侧一行未动；
唯一的跨面改动是把 `core/json/JsonValues.isJsWhitespace` 从包私有改成 `public`，
好让 `parseEquivalenceText` 的分隔符扫描与它**共用一份真值表**，见台账 #148 的口径）。
同一个生成器（`parity/dump-vectorqa.js`，2183 → **2766 行**）加了 **G0 段**——
它其实是**三个顶层段**（`equivalence` / `runparams` / `ranking`），只写 core 那份 golden：

```bash
cd graph-builder-java
node parity/dump-vectorqa.js --node-repo=../graph-builder --work-dir=/tmp/gb-vq \
  --core-out=graph-builder-core/src/test/resources/parity/vectorqa-golden.json \
  --server-out=graph-builder-server/src/test/resources/parity/vectorqa-workbook-golden.json
# → vectorqa golden: 525 例（core：A 段存储层 + D 段文本抽取 + C 段 CSV 通道 + F 段数值核 + G0 段前置纯函数）
#   ids 31 / paths 4 / task 22 / ttl 13 / vectors 7 / jsonl 7 / atomic 5 / config 68 /
#   texts 45 / csv 87 / workbook 22 / maths 55 / equivalence 55 / runparams 56 / ranking 48
# → vectorqa workbook golden: 40 例 / 16 条机械抽取串（server：B 段 xlsx 通道，本批未变）
md5sum graph-builder-core/src/test/resources/parity/vectorqa-golden.json \
       graph-builder-server/src/test/resources/parity/vectorqa-workbook-golden.json
# → 14dda6ef7c686920f232a1fe731225bc   （322168 字节）
# → ae45e633a364d398a2b2147e53cbb594   （28940 字节，**与 V2b 交付时逐字节相同**，cmp 实证）
bash parity/verify-goldens.sh --only=vectorqa     # → 一致 1 · 漂移 0（1s）
```

⚠ `--server-out` 仍然**不能省**（G0 段不进 server golden，但省了 B 段就不重算，门禁会静默漏掉它）。
⚠ **确定性已双跑实证**：换两个不同的 `--work-dir`（`/tmp/gb-vq-n1` 与 `/tmp/gb-vq-n2`）各跑一次，
core 与 server 两份产物的 md5 都逐字节相同。
⚠ **段名为什么不叫 G**：`docs/05` §7.1 的 G 段留给 **`runChecks`**（V3b-4）。这一批拍的是
`runChecks` **调用之前**就要备好的三组纯函数，所以生成器里叫 `G0-①/②/③`，
golden 的顶层键则是三个独立段名（`equivalence` / `runparams` / `ranking`）——
**三段各由一个测试类独占**，覆盖守卫因此只要 `assertSectionSize` + `assertSectionCovered` 就够
（F 段那种 `assertPrefixCovered` 只在「一段被两个类分头拍」时才需要）。

**既有 523 例逐字未变**，用**子对象比对**实证（不是只看 md5）：新旧两份 golden 的顶层键集合相同，
唯一发生变化的顶层键是 `runparams`（+1 例）、`ranking`（+1 例）与 `caseCounts`，
**没有任何既有用例被修改或删除**。新加的这 2 例是反向验证逼出来的语料缺口（台账 **#242**、**#243**）：

| 新增用例 | 段 | 钉的是什么 | 对应的变异体 |
| --- | --- | --- | --- |
| `normalizeRunParamsQueryFieldsUnsplittableTwoColumns` | runparams | 报错文案里多个列名用**顿号**连接（`COLUMN_JOINER`），且顺序是 `pick` 过后的 **`config.fields` 顺序**（入参故意写成 `["备注","答案"]`、产物必须是「答案、备注」） | R23（连接符改逗号）——原先只有**单列**用例，连接符压根不出现 |
| `judgeRankSkipsInGroupEvenWhenUnsorted` | ranking | `judge` **不假设入参有序**：`rank` 的 `!group.has(e.id)` 过滤把「领先的组内条目」排除掉（喂 `[A 0.5, B 0.9, C 0.4]` + 组 `{A,B}` ⇒ rank **1**，去掉过滤就变 2） | C17——既有的 `judgeRankCountsOnlyOutsideGroup` 输入是降序的，组内条目分数必然不高于 `correct` ⇒ 照不到这个过滤条件 |

**移植面与 golden 的对应**（`checks.js` 1061 行里，V3b-1 取的是「不碰数据集」的前置纯函数；
`runChecks` / `buildPairs` / `textChecks` / `toCsv` / `openMatrixWriter` 留给 V3b-2…V3b-5）：

| Node（`checks.js`） | 行 | Java 落点 | 可见性 | 段 | 例数 |
| --- | --- | --- | --- | --- | --- |
| `equivalenceIndex` | :219 | `VectorQaEquivalence.equivalenceIndex` | public | G0-① | **14** |
| `groupOf` | :232 | `VectorQaEquivalence.groupOf` | public | G0-① | **5** |
| `parseEquivalenceText` | :241 | `VectorQaEquivalence.parseEquivalenceText` + `Parsed` + `UNKNOWN_IDS_SHOWN` / `UNKNOWN_IDS_MORE` / `WARNING_SINGLE_ID` | public | G0-① | **24** |
| `suggestEquivalenceByName` | :261 | `VectorQaEquivalence.suggestEquivalenceByName`（**两个重载**：`JsonNode` 与 `List<IdRecord>`）+ `Group` / `Suggestion` | public | G0-① | **12** |
| `normalizeRunParams` | :290 | `VectorQaRunParams.normalizeRunParams` + `RunParams`（15 字段）/ `Result` + `PARAM_KEYS` + 五条 `ERROR_*` 文案常量 | public | G0-② | **51** |
| `splittableColumns` | :337 | `VectorQaRunParams.splittableColumns` | public | G0-② | **5** |
| `intIn` / `numIn` / `pick` | :291–:299 | `VectorQaRunParams` 的三个 `private static` | ⚠ Node 侧**内嵌在 `normalizeRunParams` 里** | G0-② | （间接） |
| `AGGREGATES` | :22 | `VectorQaChecks.AGGREGATES` | public | G0-③ | **1** |
| `STATUS_LABELS` | :23 | `VectorQaChecks.STATUS_LABELS` + 四个 `STATUS_*` | public | G0-③ | **1** |
| `nearestCombos` | :159 | `VectorQaChecks.nearestCombos` + `Combo` | public | G0-③ | **6** |
| `rankIds` | :170 | `VectorQaChecks.rankIds` + `Scored` / `Ranked` | public | G0-③ | **15** |
| `compareFor` | :191 | `VectorQaChecks.compareFor` | ⚠ Node 侧**模块私有** | G0-③ | （间接） |
| `judge` | :200 | `VectorQaChecks.judge` + `Verdict` | public | G0-③ | **16** |
| `topList` | :285 | `VectorQaChecks.topList` + `TopEntry` | public | G0-③ | **9** |
| `module.exports` 表面 | :1044 | `CHECKS_EXPORTS_SOURCE`（**从串里解析**出清单） | — | — | （既有） |

合计 **159 例**（`equivalence` 55 / `runparams` 56 / `ranking` 48）。
G0-① 由 `VectorQaEquivalenceTest`（314 行 / **12** 个方法）对拍、
G0-② 由 `VectorQaRunParamsTest`（273 行 / **8** 个方法）、
G0-③ 由 `VectorQaRankingTest`（378 行 / **12** 个方法），
三个类各带 **6** / **5** / **6** 个 Java-only 断言（合计 **17**）。
机械抽取串因此从三十二条涨到**四十五条**（core：A 6 + D 5 + C 8 + F 13 + **G0 13**；
server 那份仍是 16 条，全工程合计 **61** 条）——G0 的 13 条是
`aggregatesSource` / `statusLabelsSource` / `nearestCombosSource` / `rankIdsSource` /
`compareForSource` / `judgeSource` / `topListSource` / `equivalenceIndexSource` / `groupOfSource` /
`parseEquivalenceTextSource` / `suggestEquivalenceByNameSource` / `normalizeRunParamsSource` /
`splittableColumnsSource`，Node 侧改了实现而 golden 照旧绿就会**当场红**。

**`compareFor` 与三个内嵌小函数怎么拍到的**：沿用 V3a 的「**追加导出副本**」手法——
生成器把 `checks.js` 复制进 `--work-dir` 沙箱，在末尾 append 一行导出私有件，再 `require` 副本。
`compareFor` 只有 `rankIds` / `judge` 两个调用方，所以它的行为由
`rankIdsVoteTieBrokenByMax` / `judgeVoteModeComparator` / `judgeVoteModeNaNScoreFallsToMax`
三条**间接**钉住；`intIn` / `numIn` / `pick` 在 Node 侧是 `normalizeRunParams` 函数体里的
闭包函数，压根导不出来 ⇒ 由 G0-② 的 51 条 result 用例分头覆盖（每个分支至少一条）。

**G0 段的五条编码纪律**（写错不会报错、只会让 Java 侧复现不出同一个值）：

| 方向 | 生成器 | 为什么 |
| --- | --- | --- |
| **`undefined` 入参** | `UNDEF = '@undefined'` 哨兵 + `revive()` | JSON 装不下 `undefined`，而 `normalizeRunParams(raw, config, type)` 的 `type` 缺省值恰恰是 `undefined`（≠ `null`：`revive(type) === undefined ? 'check' : type`），`splittableColumns` 的 `config.fields` 缺省也是 `undefined`（⇒ TypeError） |
| **`-0` 入参** | `NEG_ZERO = '@-0'` 哨兵 + `encodeRaw()`（**递归**） | `JSON.stringify(-0)` 是 `"0"` ⇒ **入参侧也会丢符号位**（不只是产物侧）。`numIn(-0, 0, 50, 5)` **原样返回 `-0`**，不记哨兵这一例在 Java 侧压根复现不出来（台账 **#238**）。⚠ 哨兵可能嵌在 `raw` 的**里层** ⇒ `revive` 必须**递归**下钻对象与数组（台账 **#241**） |
| **全部 double** | `jsnum(v)` = `Object.is(v, -0) ? '-0' : String(v)` | 与 F 段同一口径：保住 `-0` 的符号位，`NaN` / `Infinity` 也写成 `Double.parseDouble` 能解回的字面量 |
| **15 个参数键** | 显式记 `paramKeys: Object.keys(result.params)` | Node 侧是**对象字面量的书写顺序**（`aggregate` → `outlierMediumGap`），Jackson 的 `ObjectNode` 保插入序 ⇒ 键序**本身就是产物**；`RunParams.toJson()` 的键序必须与 `PARAM_KEYS` 逐条相同（Java-only 断言钉住） |
| **`rankIds` 产物** | 四键对象 `{id, score, max, maxJ}`，`score` / `max` 走 `jsnum` | `max` / `maxJ` **冻在条目创建那一刻**（Node 只在 `if (!e)` 里写一次）⇒ 它们是独立产物，不能只记 `score` |

⚠ `args` 与 `result` 一律是 `compact()` 之后的**紧凑串**（与 D / E / F 段同风格），
`throws` 用例记 `{name, message}` 对象（G0 共 **7** 条 throws：`equivalence` 2 / `runparams` 4 / `ranking` 1）。

**G0 段钉住的十七条反直觉口径**（「照抄才对、修正就错」，逐条写在三个新类的 Javadoc 里）：

1. `equivalenceIndex` 的传递闭包**共享同一个 `Set` 对象**（不是副本），且**成员序 ≠ 键序**：
   合并时是「新组吸收旧组」，`groupOf` 返回的就是索引里那个对象 ⇒ 改它等于改索引（R05 / R09 看守）。
2. `equivalenceIndex(null)` / `(undefined)` 走 `(groups || [])` ⇒ **空索引**，不抛（E01 看守）。
3. `groupOf` 未命中时返回**只含自己的单元素集合**，不是空集合；`eqIndex` 为 `null` 时刻意**不加**兜底
   ⇒ 直接 NPE（对齐 Node 的 `TypeError`），因为兜住会把调用方的 bug 变成静默的「每个 ID 自成一组」（E07 / E08 看守）。
4. `parseEquivalenceText` 把 falsy 的 `text` 折成 `''`（`String(text || '')`），所以 `0` / `false` / `null` / `undefined` **同果**（E23 看守）。
5. 行分隔是 `/\r?\n/` ⇒ **裸 `\r` 不是换行**（它是分隔符扫描里的空白）；JS 的 `split` **保留尾部空串**
   ⇒ Java 必须 `Pattern.split(source, -1)`（E10/E11 看守，⚠ E10 可证明不可观测，见下）。
6. 分隔符集合是 `；;，,、` **加上 JS 的 `\s`**——而 JS 的 `\s` 含 `U+00A0` / `U+FEFF`、**不含** `U+001C`，
   与 `Character.isWhitespace` **不同** ⇒ 复用 `JsonValues.isJsWhitespace`（E12 / E13 看守）。
7. 「只有 1 个 ID」的告警门槛是 `< 2`，而 **0 个 ID 的行早退**（不报警）；行号**从 1 起**（E14–E16 看守）。
8. 行内去重用 `Set`（**保首次出现序**），跨行不去重（E17 看守）。
9. 未知 ID 的告警是**一条汇总**、**追加在最后**（不是每行一条），文案是
   `${size} 个 ID 不在任务中：` + 前 **20** 个（顿号连接）+ 超过 20 个才补 `' …'`；
   `size` 数的是**全部**未知 ID（不是截断后的个数），重复的未知 ID **只数一次**（E18–E21 看守）。
10. `knownIds` 是**三态**：`undefined` / `null` ⇒ **跳过**检查，空集合 ⇒ **照样检查**（于是全报未知）。
    ⚠ 生成器的包装一度写成 `revive(x) === undefined ? undefined : new Set(x)`，把 `null` 折成了
    **空 Set**（真值！）⇒ golden 与用例名**互相矛盾**（台账 **#237**，E22 看守）。
11. `suggestEquivalenceByName` 用 JS 的**宽 trim 集**裁名字（不是 `String.strip`）、空名字跳过、
    名字非串时**字符串化**；`byName` 是 `Map` ⇒ 组序是**名字首次出现序**（E24–E26 看守）。
12. `sameName` 数的是「同名且 ≥2 个 ID 的**组数**」，不是 ID 数；早退在计数**之后**（E27 / E28 看守）。
13. `excludedIds` 命中后整组**丢弃**并计入 `droppedIds`（数的是**被排除的**），
    剩下的不足 2 个 ID 计入 `skipped`；重复 ID **不去重**（E29–E31 看守）。
14. `intIn` 与 `numIn` 对 `null` / `''` / boolean 的处理**相反**：`intIn` 不特判
    （`Number(null)` 与 `Number('')` 都是 **0**，会真的参与范围判断 ⇒ `minTextLength: null` 得 **0** 而不是默认的 8），
    `numIn` **先折成 NaN**；两者越界都**回落默认值**而不是夹取（R03–R08 看守）。
15. `minQueries` 的默认值**就是 `null`**（「不设下限」）⇒ `intIn` 的 `fallback` 会被条件表达式**拆箱**，
    写成 `? (int) number : fallback` 直接 NPE（台账 **#240**，R17 看守）。
16. `pick` 的过滤方向是**配置 → 入参** ⇒ 产物顺序恒为 `config.fields` 的顺序；
    非数组（含 `null`、字符串、对象）一律回**默认值**而不是空表（红线 #18，R09–R11 看守）。
17. 五条错误的**顺序与互斥关系**是产物：①候选库 → （`evaluate` 在此**早退**）→ ②差值分级 →
    ③ 后三条**互斥**（没有可拆字段 / 查询字段须配分隔符 / 查询至少勾选 1 个）；
    `excludeNonIntent` 需要**有意图列**且 `0 !== false`（严格比较 ⇒ 传 `0` 照样**开启**）（R14–R22 看守）。

**排序判定那半边（G0-③）另有五条**：`max` / `maxJ` 冻结、ID 平票兜底是 **UTF-16 码元序**
（`String.compareTo`，不是 `Collator`）且**压过** Map 插入序、`compareFor('vote')` 的 `||`
对 **0 / -0 / NaN 都短路**（⇒ Java 必须写 `byScore == 0 || Double.isNaN(byScore)`）、
`Array.prototype.sort` 把 **NaN 比较结果当 `+0`** 且稳定、`judge` 的 `-0 === 0` 判「无法区分」
而 **NaN 落「误判」**、`topList` 的 `slice(0, -1)` 是「**去掉末尾一条**」而不是空表
（Java 的 `subList` 直觉写法会抛）。

**反向验证：93 条变异体 → 90 RED + 3 条等价证明（ⓒ）**（脚本 `/tmp/v3b/mutv3b1.py`，
`-pl graph-builder-core` 只跑 G0 的三个测试类，每条 ≈17s；日志 `/tmp/v3b/mutv3b1.log`）：

| # | 变异体 | 结果 | 被抓到的用例（Java 方法名） |
| --- | --- | --- | --- |
| 1 | **E01** equivalenceIndex 去掉 null 兜底（`groups` 为 null 时不再返回空索引 ⇒ 直接 NPE） | RED（**换掉变异体之后**） | `equivalenceIndexBuildsSharedGroups` |
| 2 | **E02** equivalenceIndex 的合并方向反过来（prev 吸收新组，成员序变） | RED | `equivalenceIndexBuildsSharedGroups` |
| 3 | **E03** merged 用 TreeSet（成员序变字典序） | RED | `equivalenceIndexBuildsSharedGroups` |
| 4 | **E04** 索引用 HashMap（键序不再保首次出现序） | RED | `equivalenceIndexBuildsSharedGroups` |
| 5 | **E05** 每个键存副本（不再共享同一个 Set 对象） | RED | `groupOfReturnsSharedSet` |
| 6 | **E06** 传递闭包整条去掉（重叠的组不再合并） | RED | `equivalenceIndexBuildsSharedGroups` / `groupOfReturnsSharedSet` |
| 7 | **E07** groupOf 未命中时返回空集合（不是只含自己） | RED | `groupOfFallsBackToSingleton` / `groupOfReturnsSharedSet` |
| 8 | **E08** groupOf 加了 null 兜底（把调用方的 bug 变成静默的单元素组） | RED | `groupOfNullIndexThrows` |
| 9 | **E09** groupOf 返回副本（不再是索引里那个对象） | RED | `groupOfReturnsSharedSet` |
| 10 | **E10** 行分割丢掉尾部空串（split 不带 -1）⇒ 行号算错 | **ⓒ 等价** | — |
| 11 | **E11** 单独的 \r 也当换行 | RED | `parseEquivalenceTextGroupsAndWarns` / `separatorScanUsesJsWhitespace` |
| 12 | **E12** 分隔符只认标点，不认空白 | RED | `parseEquivalenceTextGroupsAndWarns` / `separatorScanUsesJsWhitespace` |
| 13 | **E13** 分隔符的空白改用 Character.isWhitespace（U+00A0/U+FEFF 漏掉、U+001C 多出来） | RED | `parseEquivalenceTextGroupsAndWarns` / `separatorScanUsesJsWhitespace` |
| 14 | **E14** 行号从 0 起 | RED | `parseEquivalenceTextGroupsAndWarns` / `parsedJsonShape` |
| 15 | **E15** 「只有 1 个 ID」的门槛从 < 2 抬到 < 3 | RED | `parseEquivalenceTextGroupsAndWarns` / `parsedJsonShape` / `separatorScanUsesJsWhitespace` |
| 16 | **E16** 0 个 ID 的行也报警（!ids.isEmpty() 的早退去掉） | RED | `parseEquivalenceTextGroupsAndWarns` |
| 17 | **E17** 行内不去重（去掉 Set） | RED | `parseEquivalenceTextGroupsAndWarns` |
| 18 | **E18** 未知 ID 汇总的省略号条件从 > 改成 >= | RED | `parseEquivalenceTextGroupsAndWarns` |
| 19 | **E19** 未知 ID 汇总的前缀数被截断后的个数取代 | RED | `parseEquivalenceTextGroupsAndWarns` |
| 20 | **E20** 未知 ID 的连接符从顿号改成逗号 | RED | `parseEquivalenceTextGroupsAndWarns` |
| 21 | **E21** 未知 ID 告警不再追加在最后（每行都报） | RED | `parseEquivalenceTextGroupsAndWarns` |
| 22 | **E22** knownIds 的空集合被当成「没传」 | RED | `parseEquivalenceTextGroupsAndWarns` |
| 23 | **E23** text 的真值判定去掉（String(text \|\| '') 变成 String(text)） | RED | `parseEquivalenceTextGroupsAndWarns` |
| 24 | **E24** 空名字不再跳过 | RED | `suggestEquivalenceByNameGroupsByTrimmedName` |
| 25 | **E25** 名字不 trim | RED | `suggestEquivalenceByNameGroupsByTrimmedName` |
| 26 | **E26** byName 用 TreeMap（组序变字典序，不再是名字首次出现序） | RED | `suggestEquivalenceByNameGroupsByTrimmedName` |
| 27 | **E27** sameName 数的是 ID 不是组 | RED | `suggestEquivalenceByNameGroupsByTrimmedName` / `suggestionJsonShape` / `typedEntryMatchesJsonEntry` |
| 28 | **E28** sameName 在「不足 2 个」的早退之前就加 | RED | `suggestEquivalenceByNameGroupsByTrimmedName` / `typedEntryMatchesJsonEntry` |
| 29 | **E29** 排除后不足 2 个的组照样给出候选（skipped 那条分支去掉） | RED | `suggestEquivalenceByNameGroupsByTrimmedName` |
| 30 | **E30** droppedIds 数的是留下的而不是被排除的 | RED | `suggestEquivalenceByNameGroupsByTrimmedName` / `suggestionJsonShape` |
| 31 | **E31** excludedIds 整条失效（排除非意图节点时照样配组） | RED | `suggestEquivalenceByNameGroupsByTrimmedName` |
| 32 | **R01** aggregateK 的默认值 3 → 4 | RED | `normalizeRunParamsPinsContract` / `resultJsonShape` |
| 33 | **R02** topK 的上界 50 → 51 | RED | `normalizeRunParamsPinsContract` |
| 34 | **R03** minTextLength 的下界 0 → 1 | RED | `normalizeRunParamsPinsContract` |
| 35 | **R04** intIn 越界改成夹取到边界（不是回落默认值） | RED | `normalizeRunParamsPinsContract` |
| 36 | **R05** intIn 不再要求整数，且用 round 而不是截断 | RED | `normalizeRunParamsPinsContract` |
| 37 | **R06** numIn 去掉「null/''/boolean 先折成 NaN」那一层 | RED | `normalizeRunParamsPinsContract` |
| 38 | **R07** numIn 的范围判定用闭区间改成半开（上界不含） | RED | `normalizeRunParamsPinsContract` |
| 39 | **R08** pairLowMarginPct 的下界 0 → 1（0 = 不划分酌情处理 就没了） | RED | `negativeZeroSerializesAsZeroInApiShape` / `normalizeRunParamsPinsContract` |
| 40 | **R09** pick 改成按入参顺序过滤（红线 #18） | RED | `columnOrderFollowsConfigAndInputIsUntouched` / `normalizeRunParamsPinsContract` |
| 41 | **R10** pick 对非数组回空表而不是默认值 | RED | `columnOrderFollowsConfigAndInputIsUntouched` / `normalizeRunParamsPinsContract` / `resultJsonShape` |
| 42 | **R11** pick 不再过滤「不在配置里的列」 | RED | `columnOrderFollowsConfigAndInputIsUntouched` / `normalizeRunParamsPinsContract` |
| 43 | **R12** aggregate 的回落值 max → topkMean | RED | `normalizeRunParamsPinsContract` |
| 44 | **R13** aggregate 的校验从严格相等放宽成真值判定 | **ⓒ 等价** | — |
| 45 | **R14** excludeNonIntent 去掉「必须有意图列」这个前提 | RED | `normalizeRunParamsPinsContract` |
| 46 | **R15** excludeNonIntent 的 !== false 放宽成 !truthy（传 0 就关了） | RED | `normalizeRunParamsPinsContract` |
| 47 | **R16** useEquivalence 从真值判定改成严格 true | RED | `normalizeRunParamsPinsContract` |
| 48 | **R17** minQueries 越界时的默认值从 null 改成 1（不再静默变成「不设下限」） | RED | `normalizeRunParamsPinsContract` |
| 49 | **R18** 差值分级那条错的判据从 > 改成 >=（相等也报） | RED | `normalizeRunParamsPinsContract` |
| 50 | **R19** 差值分级那条错挪到候选库那条之前（错误顺序变） | RED | `errorMessagesAreTheContract` / `normalizeRunParamsPinsContract` |
| 51 | **R20** evaluate 的早退挪到候选库校验之前（那条错就不报了） | RED | `normalizeRunParamsPinsContract` |
| 52 | **R21** 早退判据从「等于 evaluate」放宽成「type 非空」 | RED | `normalizeRunParamsPinsContract` |
| 53 | **R22** 后三条错从互斥的 else if 改成并列的 if | RED | `errorMessagesAreTheContract` / `normalizeRunParamsPinsContract` |
| 54 | **R23** unsplittable 的连接符从顿号改成逗号 | RED（**补 1 例之后**） | `normalizeRunParamsPinsContract` |
| 55 | **R24** splittableColumns 不再看 separators（全部字段都可拆） | RED | `columnOrderFollowsConfigAndInputIsUntouched` / `errorMessagesAreTheContract` / `normalizeRunParamsPinsContract` / `splittableColumnsPicksConfiguredSeparators` |
| 56 | **R25** PARAM_KEYS 把 topK 与 aggregateK 调换 | RED | `paramKeysMatchJsonOrder` |
| 57 | **R26** RunParams.toJson 把 aggregateK 写成串（API 形状变） | RED | `resultJsonShape` |
| 58 | **R27** RunParams.toJson 把 minQueries 的 null 写成 0 | RED | `resultJsonShape` |
| 59 | **R28** raw 的「数组也是 object」那一支去掉（数组折成空对象） | **ⓒ 等价** | — |
| 60 | **C01** AGGREGATES 的顺序把 vote 提到最前 | RED | `constantsAreTheContract` / `statusLabelsAreFrozen` |
| 61 | **C02** STATUS_LABELS 的文案改一个字 | RED | `constantsAreTheContract` |
| 62 | **C03** STATUS_LABELS 用 HashMap（键序不再保插入序） | RED | `constantsAreTheContract` |
| 63 | **C04** nearestCombos 的「仅同类型」门槛从 > 1 降到 >= 1 | RED | `nearestCombosExpandsKinds` |
| 64 | **C05** nearestCombos 去重 kinds | RED（**修好变异体之后**） | `nearestCombosExpandsKinds` |
| 65 | **C06** nearestCombos 的 label 少了「仅」字 | RED | `nearestCombosExpandsKinds` |
| 66 | **C07** rankIds 把 max/maxJ 改成跑动最大值（「顺手修正」） | RED | `rankIdsAggregatesAndSorts` / `rankIdsKeepsNegativeZeroAndFrozenMax` |
| 67 | **C08** rankIds 的 topkMean 门槛从 < 改成 <= | RED | `rankIdsAggregatesAndSorts` |
| 68 | **C09** rankIds 的 vote 计数门槛从 < 改成 <= | RED | `rankIdsAggregatesAndSorts` / `rankIdsCollapsesDuplicateIds` |
| 69 | **C10** rankIds 不认识的 aggregate 落到 max（不是 votes/K） | RED | `rankIdsAggregatesAndSorts` / `rankIdsCollapsesDuplicateIds` |
| 70 | **C11** rankIds 的 ID 兜底反了（降序） | RED | `rankIdsAggregatesAndSorts` / `rankIdsKeepsNegativeZeroAndFrozenMax` |
| 71 | **C12** rankIds 的 ID 兜底整条删掉（只剩稳定排序的插入序） | RED | `rankIdsAggregatesAndSorts` |
| 72 | **C13** rankIds 的比较器改用 Double.compare（NaN 被当成「最大」而不是 0） | RED | `rankIdsAggregatesAndSorts` / `rankIdsKeepsNegativeZeroAndFrozenMax` |
| 73 | **C14** compareFor 的 \|\| 判据写成 != 0（NaN 不再落到 max 之差） | RED | `judgeVerdicts` |
| 74 | **C15** compareFor 的 vote 分支判据反了 | RED | `judgeVerdicts` |
| 75 | **C16** compareFor 整个 vote 分支去掉（永远只比 score） | RED | `judgeVerdicts` |
| 76 | **C17** judge 的 rank 也数组内条目 | RED（**补 1 例之后**） | `judgeVerdicts` |
| 77 | **C18** judge 的 rank 判据从 > 0 改成 >= 0 | RED | `judgeVerdicts` |
| 78 | **C19** judge 的 indistinguishable 判据从 == 0 改成 <= 0（NaN 也进这一支） | RED | `judgeVerdicts` / `rankCountsOnlyOutsideGroup` |
| 79 | **C20** judge 没有 bestOther 时不再硬编码 correct | RED | `judgeVerdicts` |
| 80 | **C21** judge 的 not_evaluable 不再给 bestOther | RED | `judgeVerdicts` |
| 81 | **C22** judge 的 correct 取组内最后一个（不是 find 的第一个） | RED | `judgeVerdicts` / `rankCountsOnlyOutsideGroup` |
| 82 | **C23** judge 的 margin 用 bestOther - correct（方向反了） | RED | `judgeVerdicts` / `rankCountsOnlyOutsideGroup` |
| 83 | **C24** topList 的负 k 当 0（slice(0,-1) 变空表） | RED | `topListSlicesAndDecorates` |
| 84 | **C25** topList 的 k 越界改成抛（subList 的直觉写法） | RED | `topListDoesNotMutateInput` / `topListSlicesAndDecorates` |
| 85 | **C26** topList 的 text 取 items[0]（不是 items[maxJ]） | RED | `topListSlicesAndDecorates` |
| 86 | **C27** topList 的 score 不过 round4 | RED | `topListSlicesAndDecorates` |
| 87 | **C28** topList 缺名字时给 null（不是空串） | RED | `topListSlicesAndDecorates` |
| 88 | **C29** Ranked.toJson 的键序把 max 提到 score 前 | RED | `jsonShapesAreApiShapes` |
| 89 | **C30** Verdict.toJson 的 rank 用 put 而非 jsNumber（null 变 0） | RED | `jsonShapesAreApiShapes` |
| 90 | **C31** Combo.toJson 把 query 与 candidates 互换 | RED | `nearestCombosExpandsKinds` |
| 91 | **C32** TopEntry.toJson 的键序把 score 提到 name 前 | RED | `jsonShapesAreApiShapes` |
| 92 | **E32** Parsed.toJson 的键序把 warnings 提到 groups 前 | RED | `parseEquivalenceTextGroupsAndWarns` / `parsedJsonShape` |
| 93 | **R29** Result.toJson 的键序把 errors 提到 params 前 | RED | `resultJsonShape` |

**三条等价证明（ⓒ）**——与 #233 ④ / #235 / #236 同法：**按产物证明，不按代码看**。

- **第 10 条（E10）**：`LINE_BREAK.split(source, -1)` → `split(source)`（丢掉尾部空串）。
  判据：`Pattern.split` 的 limit 0 只删**尾部**空串，前面各行的下标一个都不动；
  而空行进循环立刻 `continue`（既不成组也不报警）⇒ **任何输入下产物都相同**。
  实测 `split("", 0)` 与 `split("", -1)` 都是长度 1、`split("a\n\n", 0)` 是 1 而 `-1` 是 3，
  差别全在尾部空串上。⚠ 所以「保 `-1`」这件事在 `parseEquivalenceText` 里**不可观测**——
  它的价值是**依赖显式**（哪天要用 `lines.length` 就得靠它），与 #235 的 `HIST_BINS` 同类。
- **第 44 条（R13）**：`aggregateNode.isTextual() && AGGREGATES.contains(textValue())` →
  `truthy(node) && AGGREGATES.contains(jsString(node))`。判据：要让两者分叉，必须存在一个
  **非文本**节点使 `jsString(node)` 恰好等于 `max` / `topkMean` / `vote` 之一——
  数字节点只会得到数字串、布尔得到 `true`/`false`、`null` 的 `truthy` 为假、
  数组与对象得到 `''` / `[object Object]` ⇒ **不存在**；反向（文本节点在 `AGGREGATES` 里却 falsy）
  需要空串，而空串不在 `AGGREGATES` 里 ⇒ 也不存在。真值支取的仍是 `textValue()`，故恒等。
- **第 59 条（R28）**：`isJsObject` 去掉 `|| value.isArray()`（数组 `raw` 折成 `MissingNode`）。
  判据：`source` 在 `normalizeRunParams` 里**只**以 `source.get("<字段名>")` 的形式被读，
  而 `ArrayNode.get(String)` 与 `MissingNode.get(String)` **都返回 `null`**（JDK 侧实测）
  ⇒ 十五个参数读到的是同一批 `null`，产物恒等。

**两条变异体自己的问题（都已修好重跑，台账 #244，新立反向验证纪律 3）**：

- **第 1 条（E01）**原先把 `null` 兜底换成 `groups = List.of(List.of())`——一个**空组**在循环体里
  三个内层循环全跑零次 ⇒ 与「直接返回空索引」**可证明等价**，等于没测。改成**整条删掉兜底**
  （`null` 直接 NPE）后 **RED**（`equivalenceIndexNullGroups` 抓住）。
- **第 64 条（C05）**原先写成 `new LinkedHashSet<>(kinds)`，而 `VectorQaChecks` **没有 import**
  `LinkedHashSet` ⇒ **编译不过**（`ran=0`），是**无效变异**而不是「没被测到」。
  改成全限定名 `java.util.LinkedHashSet` 后 **RED**（`nearestCombosDuplicateKinds` 抓住）。

**「跑绿先怀疑夹具」累计 76 → 80 处**（4 条新 ⓐ：#237 的三态折叠、#239 的空转用例、
以及反向验证逼出来的 R23 / C17 两处语料缺口）。

### 3.32 vector-qa 的**文本体检**（`tools/vector-qa/checks.js` 的 `textChecks` + `PLACEHOLDER_RE`）的 golden 怎么复算（批次 V3b-2，Phase 4）

Phase 4 的第七批，仍然是**纯 core**（零新增依赖、宿主无需注册 SPI 或 Bean、`server` 侧一行未动、
`/api/vector-qa/**` 仍旧 404）。范围是 `checks.js` 里**最小的一个函数**——
`textChecks`（`:900–:976`，77 行）加 `:27` 那一行 `PLACEHOLDER_RE`，合计 **≈78 行 Node**——
但它是整个 `checks.js` 里**键序最脏**的一个：`summary.fieldMissing` 与 `summary.textCountByKind`
两个对象的键来自**用户数据**（表格列名 / 类型名），于是 JS 的 own-property 枚举顺序
（整数样键提到最前 + 数值升序）第一次成为**产物的一部分** ⇒ 本批新增一个**共享工具类**
`core/json/JsObjectKeys`（118 行）把它算出来（⚠ 它不属于 vector-qa，见 `docs/04`）。

同一个生成器（`parity/dump-vectorqa.js`，2766 → **3342 行**）加了 **I 段**——
**一个**顶层键 `textchecks`、**57 例**，只写 core 那份 golden：

```bash
cd graph-builder-java
node parity/dump-vectorqa.js --node-repo=../graph-builder --work-dir=/tmp/gb-vq \
  --core-out=graph-builder-core/src/test/resources/parity/vectorqa-golden.json \
  --server-out=graph-builder-server/src/test/resources/parity/vectorqa-workbook-golden.json
# → vectorqa golden: 582 例（core：A 段存储层 + D 段文本抽取 + C 段 CSV 通道 + F 段数值核
#   + G0 段前置纯函数 + I 段文本体检）
#   ids 31 / paths 4 / task 22 / ttl 13 / vectors 7 / jsonl 7 / atomic 5 / config 68 /
#   texts 45 / csv 87 / workbook 22 / maths 55 / equivalence 55 / runparams 56 / ranking 48 /
#   textchecks 57
# → vectorqa workbook golden（B 段，server 专用）: 40 例 / 16 条机械抽取串（本批未变）
md5sum graph-builder-core/src/test/resources/parity/vectorqa-golden.json \
       graph-builder-server/src/test/resources/parity/vectorqa-workbook-golden.json
# → 6580f4fba0b1d5ea3e1fc21411671cb8   （468743 字节）
# → ae45e633a364d398a2b2147e53cbb594   （28940 字节，**与 V2b 交付时逐字节相同**，cmp 实证）
bash parity/verify-goldens.sh --only=vectorqa     # → 一致 1 · 漂移 0（1s）
```

⚠ `--server-out` 仍然**不能省**（I 段不进 server golden，但省了 B 段就不重算，门禁会静默漏掉它）。
⚠ **确定性三跑实证**：`/tmp/gb-vq-n3` 与 `/tmp/gb-vq-n4` 两个 `--work-dir` 各跑一次，
core 与 server 两份产物都 `cmp` 逐字节相同；文档同步阶段又用 `/tmp/gb-vq-doc` 跑第三次，
仍与仓库里那两份 `cmp` 相同。
⚠ **段名为什么是 I**：`docs/05` §7.1 的段号一路排下来，**G** 留给 `runChecks`（V3b-4）、
**H** 留给 `buildPairs`（V3b-3）、**K** 留给 CSV 导出（V3b-5）⇒ 夹在中间的 `textChecks` 拿 **I**。
与 G0 段（三个顶层键、三个测试类分头拍）不同，I 段是**一个**顶层键、由**一个**测试类
`VectorQaTextChecksTest`（507 行 / **13** 个方法）独占 ⇒ 覆盖守卫用
`assertSectionSize` + `assertSectionCovered` 就够，不需要 F 段那种 `assertPrefixCovered`。

**既有 525 例逐字未变**，用**子对象比对**实证（不是只看 md5）：新旧两份 golden 相比，
既有的顶层键里**只有 `caseCounts` 变了**（它记的是各段例数），
新增的顶层键是 `textchecks` / `placeholderReSource` / `textChecksSource` 三个，
**没有任何既有用例被修改或删除**；server 那份 `cmp` 逐字节相同
（md5 仍 `ae45e633a364d398a2b2147e53cbb594`、40 例 / 28940 字节 / 16 条机械抽取串）。

**反向验证逼出来的四处修正**（三条改语料、一条改生成器；台账 **#245–#247**）：

| 改动 | 位置 | 原先 | 现在 | 对应的变异体 / 台账 |
| --- | --- | --- | --- | --- |
| `fieldMissingDuplicateColumnRowsDoubled` | I 段用例 | 只有「重复列名」，记录里**没有占位词** | 记录带 `fieldCounts: {}` + 占位词 `[['答案','XX']]`，文本的 `kind` 是 `answer` 而 config 两列都叫 `答案`（kind 分别是 `answer` / `answer2`）⇒ 占位词行的 kind 是 **`answer2`**（`kindOf` 后写胜）、`short` 行的 kind 是 **`answer`**（`t.kind`）；一条用例同时钉住**两个 kind 来源**与 `pick` **不去重**（`thin.fields` = `["答案","答案"]`） | **T11**（`kindOf` 改 `putIfAbsent`）——`kindOf` **只经占位词行**可观测，原先那条用例没有占位词 ⇒ 跑绿（**#246**） |
| `thinUtf16LengthCountsSurrogatePairAsTwo` | I 段用例 | `minTextLength: 3` | `minTextLength: 2` ⇒ `2 < 2` 假（不出行）而 `1 < 2` 真，**门槛恰好等于码元数**才分得开 `String.length()` 与 `codePointCount` | **T17**（改用 `codePointCount`）——原先两种算法都满足 `< 3` ⇒ 跑绿（**#247**） |
| `fieldMissingScansColumnsOutermost`（T04 变异体本身） | 变异脚本 | 直接把两层循环翻面 ⇒ `missingSummary.put(...)` 掉出 `field` 的作用域，**编译不过**（`ran=0`，记 INVALID） | 改写成**记录优先**的版本、汇总另用一张 `tally` 表 ⇒ 汇总的**值**一模一样、只有**行序**变，是**可观测**的变异 | **T04**（台账 **#248**，同 #244 的反向验证纪律 3） |
| `rec()`（生成器的 I 段夹具） | `parity/dump-vectorqa.js` | `placeholders` 原样传 `[column, value]` 二元数组 ⇒ Node 读 `p.column` 得 `undefined`，`thin` 行只写出 5 个键 | 展开成 `{column, value}`，并新增**递归**的 `assertNoUndefined(value, path)` 守卫（`recordText` 每编码一份产物就调一次） | **#245**：**`JSON.stringify` 会静默丢掉值为 `undefined` 的键** ⇒ golden 看着合法，却把「Java 多写两个键」钉成了缺陷。新立**生成器纪律 13**。⚠ 显式 `null` 仍要**照原样通过**（`thinNullPlaceholdersTreatedAsEmpty` 钉的是 Node 的 `\|\| []`） |

⚠ #245 是**Java 侧抓到的**，门禁抓不到——两份 golden 都「可复算」，漂移门禁只比字节、
不比「这份字节是不是我以为的那个语义」。这也是**生成器纪律 13** 要断言 `undefined` 的原因。

**移植面与 golden 的对应**（78 行 Node → **538 行 Java**：`VectorQaTextChecks` **420** +
`JsObjectKeys` **118**，**≈6.9×**；`core/vectorqa/` 因此到 **17 个类 / 5066 行**，
再加 `core/json/JsObjectKeys` 与 `core/text/JsUtf8`(123) / `core/json/JsNumberNode`(142)
是 **20 个类 / 5449 行**）：

| Node（`checks.js`） | 行 | Java 落点 | 可见性 | 段 | 例数 |
| --- | --- | --- | --- | --- | --- |
| `PLACEHOLDER_RE` | :27 | `VectorQaTextChecks.PLACEHOLDER_PATTERN`（**存正则文本**，与 golden 的 `placeholderReSource` 直接比字符串）+ `private static final Pattern PLACEHOLDER_RE` | public / private | I | **11** |
| `textChecks` | :900–:976 | `VectorQaTextChecks.textChecks` + `Result` / `Summary` / `MissingRow` / `MissingCount` / `ThinRow` / `ThinSummary` / `PlaceholderRow` / `PlaceholderSummary` 八个 record + `shortLabel` + `REASON_*` / `LABEL_*` 七个文案常量 | public | I | **46** |
| `histogram` / `nameOrEmpty` / `histogramNode` | ⚠ Node 侧**内嵌在 `textChecks` 里** | `VectorQaTextChecks` 的三个 `private static` | private | I | （间接） |
| （**无 Node 对应**：JS 的 `OrdinaryOwnPropertyKeys`） | — | `core/json/JsObjectKeys.order(Collection)` / `order(Map)` / `isArrayIndex` / `MAX_ARRAY_INDEX` | public | I（间接） | （**Java-only 8 条**钉边界） |

I 段合计 **57 例**（占位词 **11** + `textChecks` **46**；按内部关注点分是
fieldMissing **12** / thin **23** / placeholder **11** / histogram **8** / shape **3**）。
机械抽取串因此从四十五条涨到**四十七条**（core：A 6 + D 5 + C 8 + F 13 + G0 13 + **I 2**；
server 那份仍是 16 条，全工程合计 **63** 条）——I 段的 2 条是
`placeholderReSource` / `textChecksSource`，Node 侧改了实现而 golden 照旧绿就会**当场红**。

**I 段的六条编码纪律**（写错不会报错、只会让 Java 侧复现不出同一个值）：

| 方向 | 生成器 | 为什么 |
| --- | --- | --- |
| **`config` 与 `params` 都记原始值** | `args` 里只有 `records` / `config` / `raw` | 两侧都在**现场**归一（`normalizeConfig(raw)` / `normalizeRunParams(raw, cfg, 'check').params`，D 段与 G0-② 已钉死）⇒ 走的是**同一条**入口，于是「`thinFields` 缺省 = 所有 `!asQuery` 的列」「`minTextLength` 缺省 8、越界回落 8」这两条口径**顺带**被钉住，不用再放专门用例 |
| **`texts` 是四元组** | `[text, kind, kinds?, fields?]`，`rec()` 里展开 | `kinds` 缺省 `[kind]`、`fields` 缺省 `[]`（Node 的 `extractTexts` 在「同一 ID 内同文本第二次出现」时往这两个表里 push）⇒ **缺省规则本身是语料格式的一部分** |
| **`placeholders` 必须是对象** | `rec()` 展开成 `{column, value}` + `assertNoUndefined` | 见 #245：传二元数组时 `p.column === undefined`，而 `JSON.stringify` **静默丢键** ⇒ golden 合法却是错的（**生成器纪律 13**） |
| **三处对象记成有序数组** | `summary.fieldMissing` / `summary.textCountByKind` / 两张直方图 | 键集来自**用户数据**（列名叫 `0` / `10` / `2024`、类型叫 `0` 都完全可能）⇒ JS 的 own-property 顺序是产物；`Object.entries` 拿到的顺序**就是**它 ⇒ 记成数组等于把键序一并钉住（生成器纪律 12 的延续，Java 侧对应 `JsObjectKeys` + `TreeMap`） |
| **`args` / `result` 是紧凑串** | `compact()` | 与 D / E / F / G0 段同风格 |
| **无 throws 用例** | — | I 段 57 例全是产物对拍；`records` 为 `null` 的 NPE 由 Java-only 断言 `nullRecordsThrowsLikeNode` 钉（Node 侧是 `TypeError`，消息文本不跨语言 ⇒ 不入 golden） |

**I 段钉住的二十一条反直觉口径**（「照抄才对、修正就错」，逐条写在
`VectorQaTextChecks` / `JsObjectKeys` 的 Javadoc 里）：

1. `fieldMissing` 的**行序是字段优先**（外层 `config.fields`、内层 records）⇒ 同一列的缺失行
   **连在一起**；改成记录优先，`summary` 的**值**一模一样、只有**行序**变（T04 看守）。
2. 「缺失」的判据是**真值**而不是「键不存在」：`fieldCounts[col]` 是 `0` 也算缺失、**负数算有**
   （T01 / T02 看守）；`fieldCounts` 为 `null` 走 `|| {}` ⇒ 整条记录**全算缺失**（T03 看守）。
3. `otherTexts` 数的是 `rec.texts.length`（**全部**文本条数），名字里的 "other" 是**误导**——
   照名字直译成「除本列以外」就错（T05 看守）；`missingWithContent` 的门槛是 `!== 0`（T06 看守）。
4. 缺失行的 `name` 走 `|| ''` 兜底 ⇒ `null` / `undefined` / `0` / `false` 一律变**空串**（T07 看守）。
5. `summary.fieldMissing` 的键是**用户列名** ⇒ 走 `JsObjectKeys`（整数样键提前 + 数值升序）；
   而 `summary.thin.fields` 是**数组** ⇒ 保 `pick` 之后的 config 序。
   两种顺序在**同一个产物里并存**，不能互相推导（T42 / J05 / J06 / J08 看守；
   golden 的 `fieldMissingSummaryKeyOrderIntegerLikeColumns` 专钉这件事）。
6. `thinFields` 缺省 = 所有 `!asQuery` 的列、显式传入时按 **config 序**过滤，都由
   `normalizeRunParams` 现场归一 ⇒ 本段顺带钉住（T10 看守：换成 `libraryFields` 就红）。
7. `kindOf` 是**后写胜**（`put` 而不是 `putIfAbsent`）：重复列名时最后一个 `kind` 生效；
   ⚠ 它**只经占位词行**可观测（`short` / `same_as_name` 行用的是 `t.kind`）
   ⇒ 语料必须让同一列**既出占位词又出短文本**才照得到（T11 / T31 看守，台账 **#246**）。
8. 占位词行**无条件**产出（**不过** `thinSet` 过滤），且**每条记录的占位词先于文本**扫
   （T12 / T32 看守）；`placeholders` 为 `null` 走 `|| []`（T13 看守）。
9. `same_as_name` 与 `short` 是 **`else if`** ⇒ 每行**恰好**带一个 `reason`；
   同名判据含 `rec.name &&` 真值前置 ⇒ **空名字 + 空文本**落 `short` 而不是 `same_as_name`
   （T15 / T16 看守）。
10. 长度是 **UTF-16 码元数**（`String.length()`），判据是**严格 `<`** ⇒ 代理对算 **2**；
    门槛**恰好等于**码元数时才分得开 `codePointCount`（T17 / T18 看守，台账 **#247**）。
11. `reasonLabel` 的 `少于 N 字` 是**模板串**，`N` = `params.minTextLength`
    （T19 看守：写死成「少于 8 字」就红）。
12. 命中列取 `t.fields` 里的**第一个**命中项（`break`），且按 **`t.fields` 的顺序**找、
    **不是** config 顺序（T20 / T21 看守）；一个都不命中或 `fields` 为空数组 ⇒ **整条跳过**，不产行。
13. `short` 是 **Java 保留字** ⇒ record 组件写成 `shortRows`，但 `toJson()` 的键必须是 `short`
    （T22 看守：组件名泄漏到 JSON 就红）。
14. `summary.thin.fields` **直接复用** `params.thinFields()` 那个 `List` **实例**（不是副本）
    ⇒ 与 G0 段「共享对象即产物」同一口径（T23 看守，Java-only 断言 `thinSummaryFieldsIsTheSameListInstance`）。
15. `PLACEHOLDER_RE = /[XxＸｘ]{2,}/`：四个字符是 `X`(U+0058) / `x`(U+0078) /
    `Ｘ`(U+FF38 全角大写) / `ｘ`(U+FF58 全角小写)，**任意混排**都算；`{2,}` 无上界、
    **没有 `^` / `$` 锚** ⇒ Java 用 `.find()` 而不是 `.matches()`（T27–T30 看守）。
16. 占位词行的 `kind` 取 `kindOf.get(col) || ''` ⇒ 未知列得**空串**，
    不是 `null`、也不是 `"null"`（T14 看守）。
17. `summary.placeholderXX`（**大写 XX**）的三个键是 `rows` / `texts` / `ids`：
    `rows` 数的是**产出行数**（**不去重**），`texts` / `ids` 是**去重后**的文本与 ID
    （T25 / T26 / T44 看守）。
18. 两张直方图：`textCountHistogram` 的键是**数字** ⇒ `TreeMap` **升序**（不是插入序、也不是降序），
    值数的是**文本条数**而不是类型种数（T36 / T37 / T40 / T41 看守）；
    `textCountByKind` 的键是 kind 字符串 ⇒ 走 `JsObjectKeys`，`kinds` 按 **config 顺序**用
    `includes` **去重**，计数判据是 `t.kinds.includes(k)`（**复数**，不是 `t.kind`）（T39 / T43 看守）。
19. **五组键序**都是产物：顶层 `summary / fieldMissing / thin / placeholderXX`；
    `summary` 内 `fieldMissing / thin / placeholderXX / textCountHistogram / textCountByKind`；
    `thin` 内 `count / placeholder / sameAsName / short / fields / minTextLength`；
    `placeholderXX` 内 `rows / texts / ids`；`missingCount` 内 `missing / missingWithContent`
    （T08 / T09 / T24 / T45 / T46 看守）。三张表的**行**键序还各不相同
    （`column` 打头 vs `id` 打头），由 `shapeRowKeyOrdersForThreeTables` 一例钉住。
20. `records` 为 `null` 必须**抛 NPE**（对齐 Node 的 `TypeError`），**不能**兜成空表——
    兜住会把调用方的 bug 变成「一切正常、0 条问题」的静默产物（T47 看守）。
21. `JsObjectKeys` 的边界：`MAX_ARRAY_INDEX = 2^32 - 2`（规范**刻意排除** `2^32 - 1`）、
    全数字、**无前导零**（`"0"` 本身除外）、**不认**负号与空格、长度上限 10（防 `parseLong` 抛）、
    非索引键**去重**保首次出现序、`order(Collection)` 对 `null` 兜底
    （J01–J04 / J07 / J09 / J10 看守）。

**反向验证：57 条变异体 → 56 RED + 1 条等价证明（ⓒ）**（脚本 `/tmp/v3b/mutv3b2.py`，
`-pl graph-builder-core -Dtest=VectorQaTextChecksTest,VectorQaIdsTest`，每条 ≈17s；
首跑日志 `/tmp/v3b/mutv3b2.log` 是 **53 RED / 3 GREEN / 1 INVALID**，
四条定性完再跑 `/tmp/v3b/mut3.py` 复验 T04 / T11 / T17 ⇒ **3/3 RED**；
⚠ 跑前跑后都要 `--preflight`，两次都必须是 `BAD 0 / 57`——上一批就吃过
「变异脚本被中途杀掉、源文件留在变异态」的亏）：

| # | 变异体 | 结果 | 被抓到的用例（Java 方法名） |
| --- | --- | --- | --- |
| 1 | **T01** 缺失判据从「真值」改成「键存在」 | RED | fieldMissingScansColumnsOutermost |
| 2 | **T02** 缺失判据整条去掉（谁都不算缺失） | RED | fieldMissingScansColumnsOutermost / histogramsFollowJsKeyOrder / placeholderScansEveryText / shapesAreTheContract / thinScansPlaceholdersThenTexts |
| 3 | **T03** fieldCounts 的 \|\| {} 兜底去掉（null 直接 NPE） | RED | fieldMissingScansColumnsOutermost / textChecksIsPureAndToleratesMissingSubObjects |
| 4 | **T04** 两层循环翻面（记录优先 ⇒ 行序变） | RED（**改写变异体之后**） | fieldMissingScansColumnsOutermost / histogramsFollowJsKeyOrder / shapesAreTheContract |
| 5 | **T05** otherTexts 改成「除本列以外的条数」（照名字直译） | RED | fieldMissingScansColumnsOutermost / shapesAreTheContract |
| 6 | **T06** missingWithContent 的门槛从 != 0 抬到 > 1 | RED | fieldMissingScansColumnsOutermost / histogramsFollowJsKeyOrder / shapesAreTheContract |
| 7 | **T07** 缺失行的 name 不走 \|\| '' 兜底 | RED | fieldMissingScansColumnsOutermost / textChecksIsPureAndToleratesMissingSubObjects |
| 8 | **T08** MissingRow 的键序翻面（id 提前） | RED | fieldMissingScansColumnsOutermost / histogramsFollowJsKeyOrder / jsonShapesAreApiShapes / shapesAreTheContract |
| 9 | **T09** MissingCount 的键序翻面 | RED | fieldMissingScansColumnsOutermost / histogramsFollowJsKeyOrder / jsonShapesAreApiShapes / placeholderScansEveryText / shapesAreTheContract / thinScansPlaceholdersThenTexts |
| 10 | **T10** thinSet 用 libraryFields 而不是 thinFields | RED | thinScansPlaceholdersThenTexts |
| 11 | **T11** kindOf 改成首者胜（putIfAbsent） | RED（**补语料之后**） | fieldMissingScansColumnsOutermost |
| 12 | **T12** 占位词行也要过 thinSet 过滤 | RED | thinScansPlaceholdersThenTexts |
| 13 | **T13** placeholders 的 \|\| [] 兜底去掉 | RED | textChecksIsPureAndToleratesMissingSubObjects / thinScansPlaceholdersThenTexts |
| 14 | **T14** 占位词的 kind 用 String.valueOf（null 变 "null"） | RED | thinScansPlaceholdersThenTexts |
| 15 | **T15** same_as_name 与 short 的 else if 拆成两个 if（会双记） | RED | shapesAreTheContract / thinScansPlaceholdersThenTexts |
| 16 | **T16** 同名判据去掉 rec.name && 真值前置 | RED | thinScansPlaceholdersThenTexts |
| 17 | **T17** 长度改用 codePointCount（代理对算 1 而不是 2） | RED（**改门槛之后**） | thinScansPlaceholdersThenTexts |
| 18 | **T18** 长度判据 < 改成 <= | RED | thinScansPlaceholdersThenTexts |
| 19 | **T19** shortLabel 写死成「少于 8 字」 | RED | thinScansPlaceholdersThenTexts / thinSummaryFieldsIsTheSameListInstance |
| 20 | **T20** 命中列取最后一个而不是第一个（去掉 break） | RED | thinScansPlaceholdersThenTexts |
| 21 | **T21** 命中列按 config 序找而不是按 t.fields 序 | RED | fieldMissingScansColumnsOutermost / histogramsFollowJsKeyOrder / placeholderScansEveryText / shapesAreTheContract / thinScansPlaceholdersThenTexts |
| 22 | **T22** ThinSummary 的 JSON 键写成 shortRows（Java 组件名泄漏） | RED | fieldMissingScansColumnsOutermost / histogramsFollowJsKeyOrder / jsonShapesAreApiShapes / placeholderScansEveryText / shapesAreTheContract / thinScansPlaceholdersThenTexts |
| 23 | **T23** ThinSummary.fields 存副本（不再是 params 那个 List 实例） | RED | thinSummaryFieldsIsTheSameListInstance |
| 24 | **T24** ThinRow 的 reasonLabel 排到 reason 前 | RED | fieldMissingScansColumnsOutermost / histogramsFollowJsKeyOrder / jsonShapesAreApiShapes / placeholderScansEveryText / shapesAreTheContract / thinScansPlaceholdersThenTexts |
| 25 | **T25** PlaceholderSummary 的 texts 与 ids 互换 | RED | placeholderScansEveryText |
| 26 | **T26** PlaceholderSummary.rows 用去重后的文本数 | RED | placeholderScansEveryText |
| 27 | **T27** PLACEHOLDER_RE 的 find() 改成 matches()（等于加了锚） | RED | placeholderScansEveryText |
| 28 | **T28** 字符类去掉两个全角字符 | RED | nodeSourceExpressions / placeholderPatternCoversExactlyFourCharacters / placeholderScansEveryText |
| 29 | **T29** {2,} 改成 {1,}（单个 X 也中） | RED | nodeSourceExpressions / placeholderPatternCoversExactlyFourCharacters / placeholderScansEveryText |
| 30 | **T30** {2,} 改成 {2}（三个以上不中） | RED | nodeSourceExpressions |
| 31 | **T31** 占位符行的 kind 取 kinds 的最后一个 | RED | placeholderScansEveryText |
| 32 | **T32** 占位符扫描限制在 thinSet 的列上 | RED | placeholderScansEveryText |
| 33 | **T33** PlaceholderRow 多写一个 column 键 | RED | jsonShapesAreApiShapes / placeholderScansEveryText / shapesAreTheContract |
| 34 | **T34** REASON_SAME_AS_NAME 写成驼峰 | RED | nodeSourceExpressions / shapesAreTheContract / thinScansPlaceholdersThenTexts |
| 35 | **T35** LABEL_PLACEHOLDER 的全角括号改成半角 | RED | nodeSourceExpressions / shapesAreTheContract / thinScansPlaceholdersThenTexts |
| 36 | **T36** 直方图的 TreeMap 改成降序比较器 | RED | fieldMissingScansColumnsOutermost / histogramIterationOrderIsProductOrder / histogramsFollowJsKeyOrder / placeholderScansEveryText / shapesAreTheContract / thinScansPlaceholdersThenTexts |
| 37 | **T37** 直方图不累加（put 覆盖 merge） | RED | fieldMissingScansColumnsOutermost / histogramsFollowJsKeyOrder / placeholderScansEveryText / shapesAreTheContract / thinScansPlaceholdersThenTexts |
| 38 | **T38** kinds 不去重 | **ⓒ 等价** | — |
| 39 | **T39** byKind 的计数判据用 t.kind 而不是 t.kinds | RED | histogramsFollowJsKeyOrder / placeholderScansEveryText / thinScansPlaceholdersThenTexts |
| 40 | **T40** textCountHistogram 数的是类型种数而不是文本条数 | RED | fieldMissingScansColumnsOutermost / histogramIterationOrderIsProductOrder / histogramsFollowJsKeyOrder / placeholderScansEveryText |
| 41 | **T41** histogramNode 的键值互换 | RED | fieldMissingScansColumnsOutermost / histogramsFollowJsKeyOrder / placeholderScansEveryText / shapesAreTheContract / thinScansPlaceholdersThenTexts |
| 42 | **T42** summary.fieldMissing 不走 JsObjectKeys（保插入序） | RED | fieldMissingScansColumnsOutermost / histogramIterationOrderIsProductOrder |
| 43 | **T43** summary.textCountByKind 不走 JsObjectKeys（保插入序） | RED | histogramIterationOrderIsProductOrder / histogramsFollowJsKeyOrder |
| 44 | **T44** summary 的键写成 placeholderXx（小写 x） | RED | fieldMissingScansColumnsOutermost / histogramIterationOrderIsProductOrder / histogramsFollowJsKeyOrder / jsonShapesAreApiShapes / placeholderScansEveryText / shapesAreTheContract |
| 45 | **T45** summary 里 textCountByKind 排到 textCountHistogram 前 | RED | fieldMissingScansColumnsOutermost / histogramsFollowJsKeyOrder / jsonShapesAreApiShapes / placeholderScansEveryText / shapesAreTheContract / thinScansPlaceholdersThenTexts |
| 46 | **T46** 顶层 summary 排到 fieldMissing 之后 | RED | fieldMissingScansColumnsOutermost / histogramsFollowJsKeyOrder / jsonShapesAreApiShapes / placeholderScansEveryText / shapesAreTheContract / thinScansPlaceholdersThenTexts |
| 47 | **T47** records 为 null 时兜成空表（Node 侧是 TypeError） | RED | nullRecordsThrowsLikeNode |
| 48 | **J01** isArrayIndex 去掉 2^32-2 的上界 | RED | arrayIndexRuleIsExact |
| 49 | **J02** MAX_ARRAY_INDEX 改成 2^32-1（规范刻意排除的那个值） | RED | arrayIndexRuleIsExact / nodeSourceExpressions |
| 50 | **J03** 去掉前导零检查（"01" 被当成数组索引） | RED | arrayIndexRuleIsExact |
| 51 | **J04** 长度上限 10 → 20（超长数字串会让 parseLong 抛） | RED | arrayIndexRuleIsExact |
| 52 | **J05** 整数样键排到最后 | RED | fieldMissingScansColumnsOutermost / histogramIterationOrderIsProductOrder / histogramsFollowJsKeyOrder / jsKeyOrderSortsIndicesAndDedupes |
| 53 | **J06** 整数样键按字典序排（0/10/2024/9 而不是 0/9/10/2024） | RED | fieldMissingScansColumnsOutermost |
| 54 | **J07** 非索引键不去重 | RED | jsKeyOrderSortsIndicesAndDedupes |
| 55 | **J08** order(Map) 不重排（直接迭代原键集） | RED | fieldMissingScansColumnsOutermost / histogramIterationOrderIsProductOrder / histogramsFollowJsKeyOrder / jsKeyOrderSortsIndicesAndDedupes |
| 56 | **J09** isArrayIndex 认负号（"-1" 被当成数组索引） | RED | arrayIndexRuleIsExact |
| 57 | **J10** order(Collection) 对 null 不再兜底 | RED | jsKeyOrderSortsIndicesAndDedupes |

**一条等价证明（ⓒ）**——与 #233 ④ / #235 / #236 同法：**按产物证明，不按代码看**。

- **第 38 条（T38）**：`kinds` 的**去重**整条去掉（`if (!kinds.includes(k)) kinds.push(k)` →
  直接 push）。判据：去重只影响 `kinds` 这个**中间表**，它唯一的用途是
  `byKind.put(k, …)`（`LinkedHashMap`）——重复键 `put` 会用**完全相同的值**覆盖，
  且 `LinkedHashMap` **保留首次插入的位置** ⇒ 键序与值都不变；
  Node 侧 `byKind[k] = …` 同理。计数用的判据是 `t.kinds.includes(k)`（原始数据，不经这张表），
  也不受影响 ⇒ **任何输入下产物都相同**，差别只是 O(n²) → O(n)。
  ⚠ 所以「去重」在这里的价值是**依赖显式 + 防未来改动**，与 #235 的 `HIST_BINS`、
  E10 的 `split(-1)` 同类；登记为 ⓒ 而不是改语料（改也无从改起——要让它可观测，
  得先让 `kinds` 本身成为产物，而 Node 侧它不是）。

**一条变异体自己的问题（已改写重跑，台账 #248，沿用 #244 的反向验证纪律 3）**：

- **第 4 条（T04）**原先直接**交换两层循环**，但 `missingSummary.put(field.column(), …)`
  写在 `field` 的循环体里 ⇒ 翻面之后 `field` **出了作用域**、**编译不过**（`ran=0`），
  脚本记成 INVALID 而不是「没被测到」。改写成**记录优先**的版本、汇总另用一张
  `Map<String, int[]> tally` 累加 ⇒ 汇总的**值**与原版**逐项相同**，
  只有 `fieldMissing` 的**行序**从「字段优先」变成「记录优先」，是**可观测**的变异
  ⇒ **RED**（`fieldMissingScansColumnsOutermost` / `histogramsFollowJsKeyOrder` /
  `shapesAreTheContract` 三个抓红）。⚠ 这条再次说明纪律 3 的判据：
  `ran` 必须 > 0，且变异必须**能用产物说清哪里变了**。

**「跑绿先怀疑夹具」累计 80 → 82 处**（2 条新 ⓐ：**#246** 的 `kindOf` 只经占位词行可观测、
**#247** 的门槛没卡在码元数上）。⚠ 本批还有第三条**不是**「跑绿」而是「跑红得莫名其妙」的：
**#245** 的生成器 `undefined` 丢键——它让 Java 侧**先**红了一次，
是**夹具错、实现对**，方向与 ⓐ 相反，所以不计入这 82 处，单独记在生成器纪律 13 名下。

### 3.33 vector-qa 的**易混淆 ID 对与判定汇总**（`tools/vector-qa/checks.js` 的 `buildPairs` + 六个汇总函数 + 九组常量）的 golden 怎么复算（批次 V3b-3，Phase 4）

Phase 4 的第八批，仍然是**纯 core**（零新增依赖、宿主无需注册 SPI 或 Bean、`server` 侧一行未动、
`/api/vector-qa/**` 仍旧 404）。范围是 `checks.js` 里**最大的一块连续逻辑**——
`buildPairs`（`:669–:806`，138 行）+ `:809–:897` 的六个汇总函数（`summarizeJudged` /
`byIdAccuracy` / `idTierOf` / `idTierLabel` / `idHealth` / `wrongByRank`）+ `:29–:47` 的九组常量
（`TIERS` / `TIER_LABELS` / `DIAGNOSES` / `EVIDENCE_TYPES` / `EVIDENCE_LABELS` / `MAX_EVIDENCE=10` /
`SHARED_TEXT_MIN_IDS=3` / `ID_TIERS` / `MAX_CONFUSED_WITH=3`），合计 **≈237 行 Node**。
它是 §6.5「易混淆 ID 对」面板与「留一法按 ID 体检」两块的**全部数据源**，也是 vector-qa 系列里
**第一个产物会原样进 API 响应**的段（V3b-4 的 `runChecks` 直接把它塞进 `details.pairs` 与
`details.looColumns[].idTiers`）。

同一个生成器（`parity/dump-vectorqa.js`，3342 → **4272 行**）加了 **H 段**——
**一个**顶层键 `pairs`、**95 例**，只写 core 那份 golden：

```bash
cd graph-builder-java
node parity/dump-vectorqa.js --node-repo=../graph-builder --work-dir=/tmp/gb-vq \
  --core-out=graph-builder-core/src/test/resources/parity/vectorqa-golden.json \
  --server-out=graph-builder-server/src/test/resources/parity/vectorqa-workbook-golden.json
# → vectorqa golden: 677 例（core：A 段存储层 + D 段文本抽取 + C 段 CSV 通道 + F 段数值核
#   + G0 段前置纯函数 + I 段文本体检 + H 段易混淆 ID 对）
#   ids 31 / paths 4 / task 22 / ttl 13 / vectors 7 / jsonl 7 / atomic 5 / config 68 /
#   texts 45 / csv 87 / workbook 22 / maths 55 / equivalence 55 / runparams 56 / ranking 48 /
#   textchecks 57 / pairs 95
# → vectorqa workbook golden（B 段，server 专用）: 40 例 / 16 条机械抽取串（本批未变）
md5sum graph-builder-core/src/test/resources/parity/vectorqa-golden.json \
       graph-builder-server/src/test/resources/parity/vectorqa-workbook-golden.json
# → dbc81c54d620ea9c70ea0a9d5e3b4379   （654185 字节）
# → ae45e633a364d398a2b2147e53cbb594   （28940 字节，**与 V2b 交付时逐字节相同**，cmp 实证）
bash parity/verify-goldens.sh --only=vectorqa     # → 一致 1 · 漂移 0（<1s）
```

⚠ `--server-out` 仍然**不能省**（H 段不进 server golden，但省了 B 段就不重算，门禁会静默漏掉它）。
⚠ **确定性三跑实证**：`/tmp/gb-vq-h5` / `h6` / `h7` 三个不同 `--work-dir` 各跑一次，
core 与 server 两份产物都两两 `cmp` 逐字节相同；`h6` 那份就是落库版。
⚠ **段名为什么是 H**：`docs/05` §7.1 的段号一路排下来，**H 本来就是留给 `buildPairs` 的**
（V3b-2 的 `textChecks` 插队拿了 **I**）⇒ 本批**照原计划拿 H**，**G** 仍留给 `runChecks`（V3b-4）、
**K** 留给 CSV 导出（V3b-5）。与 G0 段（三个顶层键、三个测试类分头拍）不同，H 段是**一个**顶层键、
由**一个**测试类 `VectorQaPairsTest`（756 行 / **19** 个方法）独占 ⇒ 覆盖守卫用
`assertSectionSize` + `assertSectionCovered` 就够，不需要 F 段那种 `assertPrefixCovered`。

**H 段与 F / I 两段的一个根本差别：产物一律不编码。** F 段把统计量编成**字符串**（为的是保住
`-0` 与 `NaN` 的位模式）、I 段把真 API 形状折成**投影**（另用五组 `*Keys` 数组显式钉键序），
而 H 段是**直接**把 `toJson()` 交给 `assertCase` 逐字比——因为这里的产物**就是**响应体，
「值」与「键序」是同一件事，拆开测反而会漏。只有整体逐字比才钉得住这三条：
`_sort` 是 Node 字面量里的**第 19 个键**、排序之后被 `delete` ⇒ **不进产物**；
`aPairs` / `bPairs` 在字面量里**先写成 0**、排序后再赋值 ⇒ 因为是**已存在的键**、位置**不动**；
`topkHits` 是 `...(topK ? { topkHits } : {})` 的条件展开，而它**夹在中间**
（`accuracy` 之后、`meanMargin` 之前）而不是追加在最后。

**既有 582 例逐字未变**，用**子对象比对**实证（不是只看 md5）：新旧两份 golden 相比，
既有的顶层键里**只有 `pairs` 变了**（它是本批新增的段），`caseCounts` 随之更新，
新增的顶层键是 **16 个 `*Source`** + `pairs`，**没有任何既有用例被修改或删除**
（86 例初版落库时已逐条比对过、本批补 9 例后又比对一次，`existing pairs changed: 0 of 86`）；
server 那份 `cmp` 逐字节相同（md5 仍 `ae45e633a364d398a2b2147e53cbb594`、40 例 / 28940 字节 /
16 条机械抽取串）。

**一处真实移植缺陷（Java 侧先红，台账 #250）**：`buildPairs` 的冲突列计数**整体多 1**。

| 位置 | 原先 | 现在 | 怎么被抓住的 |
| --- | --- | --- | --- |
| `VectorQaPairs.ConflictTally` 的构造器 | `this.count = 1;`，而 `buildPairs` 的循环体里又**无条件** `tally.count++` | `this.count = 0;` + 循环里照旧 `tally.count++` | Node 是 `const c = conflictMap.get(key) \|\| {…, count: 0}; c.count++` ⇒ **新建与命中走同一条自增**。第一例 `buildPairsIdenticalTwoIds` 就红了：`conflict[0].count` 期望 **1**、实得 **2**。⚠ 这条缺陷**每种组合都多 1**，所以「只有一个组合」的语料看不出**相对**差别（排序不变），只有绝对值会错——而 H 段的产物是**逐字全比**，绝对值也逃不掉 |

⚠ 这是本工程**第一次**「Java 侧先红、golden 是对的」（此前 #245 是**夹具错、实现对**）。
两者都要记：**逐字全比**的段能抓住「值整体偏移」这类**保序**缺陷，而投影 / 编码式的段未必。

**反向验证逼出来的九例补语料（台账 #251，「跑绿先怀疑夹具」累计 82 → 91）**：
第一轮 96 处变异只 **83 RED + 13 GREEN**，其中 4 条是可证明等价（见下表），
**9 条是语料没走到那条分支**——逐条补例之后**全部转红**：

| 变异体 | 原语料为什么照不到 | 补的那一例 | 补后的判据 |
| --- | --- | --- | --- |
| **P08** sharedRows 平票兜底按 text 降序 | `buildPairsSharedRowsSortByIdCountThenText` 的两条 `idCount` 是 **4 与 3**，第一级就分出胜负 ⇒ 第二级 `text` 从没被走到 | `buildPairsSharedRowsTextTieBreak`：两条共用文本**都是 3 个 ID**，而 `textIds` 的首次出现序是 bbb 在前 | 产物必须是 `aaa` 在前（升序）；降序立刻红 |
| **P20** must 判据里去掉 `mutual` | `buildPairsMutualWrong` 的 `evaluated` 只有 **1** ⇒ `rate = 1 ≥ 0.5`，`rateHit` 把 `mutual` **整个掩盖** | `buildPairsMutualWithoutRateHit`：两侧各 3 条被评测、各 1 条误判 ⇒ `rate = 1/3 < 50%` | `tier` 必须是 `must`、`diagnosis` 必须是 `mutual`；去掉 `mutual` 会掉到 `suggest` |
| **P26** `heavier` 四级链前两级互换 | 既有语料里 `rate` 差与 `problems` 差的**符号总是一致** ⇒ 谁先谁后同结果 | `buildPairsHeavierRateVersusProblems`：A 侧 `rate 1/2 = 0.5` 但 `problems 1`，B 侧 `rate 2/8 = 0.25` 但 `problems 2` ⇒ **两级方向相反** | `aId` 必须是 `"A"`、`maxRate` 必须是 `0.5`；对调后翻成 `"B"` / `0.25` |
| **P32** `EVIDENCE_ORDER` 的 null margin 折成 `+Infinity` | 既有语料里同一对 ID 的证据要么**都 null**（`-Inf - -Inf` 是 **NaN** ⇒ 落到第三级 text，正负 Infinity 同产物）、要么**都有值** | `buildPairsEvidenceNullMarginSortsFirst`：两条**同为 wrong** 的证据，一条 `margin` 是 null、一条是 `-0.5` | null 那条必须排在**前**（折成 `-Infinity`）；折成 `+Infinity` 就翻到后面 |
| **P40** 冲突列的 `kinds` 用 `[0]` 而不是 `join("/")` | 既有语料的 `kinds` **一律只有一个元素** ⇒ `join("/")` 与 `[0]` 同产物 | `buildPairsConflictMultiKindJoinedWithSlash`：两侧各**两个**类型（`['query','answer']` / `['note','query']`） | `conflict[0]` 必须是 `{a:"query/answer", b:"note/query"}`；顺带钉住**证据里的 `kinds` 数组本身不拼串** |
| **P45** `_sort[2]` 不再把 `identical` 条数算进去 | 既有语料里两行 ID 对的 `_sort` **前两位从没打平过** ⇒ 第三位是什么都无所谓 | `buildPairsSortIdenticalCountBreaksTie`：两对都是 `must` + `da.rate` 都是 `2/4 = 0.5`，(C,D) 多一条「同一句」的 identical ⇒ 第三位 `-3` vs `-2` | 行序必须是 (C,D) → (A,B)；去掉 `identical` 会一路平到 `aId` 比较 ⇒ 翻成 (A,B) → (C,D) |
| **P46** `_sort[4]` 只看 A 侧的 `lowMargin` | 既有语料里 `_sort` **前四位从没同时打平过** ⇒ 第五位（唯一一处把 **db** 侧也算进去的）从没被走到 | `buildPairsSortOtherSideLowMarginBreaksTie`：两对都是 `optional` / `rate 0` / `problems 0` / `da.lowRate` 都是 `0.5`，而 db 侧 `lowMargin` 一个 0 一个 1 | 行序必须是 (C,D) → (A,B)；只数 da 会两行都 `-1` ⇒ 平到 `aId` ⇒ 翻面。⚠ 三条判对行的 margin 必须**全等**（`-0.5`）且 `pairLowMarginPct` 取 **50** ⇒ 中位数正好是 `-0.5`、三条**全部**落进 lowMargin |
| **P51** `summary.lowMarginMax` 不过 `round4` | 既有语料的 `lowMarginMax` 都只有 ≤4 位小数 ⇒ `round4` 是恒等 | `buildPairsLowMarginMaxIsRound4`：`pairLowMarginPct: 12.345`（⚠ 归一化区间是 **[0, 50]**，不是 100）+ `correctMargins [0.1, 0.2]` ⇒ 分位是 `0.11234500000000001` | 产物必须是 **0.1123**；不过 `round4` 就把 IEEE754 的尾巴原样写进响应。⚠ 顺带钉住「`wrongRatePct` / `lowMarginPct` **原样回显 params**、只有 `lowMarginMax` 过 `round4`」 |
| **H05** `confusedWith` 平票兜底返回 0（交给排序稳定性） | `idHealthRealisticCorpus` 里 D 的三条同分，而 `confused` 这张 Map 的**插入序恰好就是** ID 升序（A/B/C）⇒ 「真排序」与「碰巧稳定」不可分 | `idHealthConfusedWithTieByIdAscending`：三行的 `bestOtherId` 依次是 **C → A → B**（插入序**不是**升序） | `confusedWith` 必须是 `[A, B, C]`；靠稳定性会给出 `[C, A, B]` |

⚠ 这九条的共性是**「分支存在、语料没走到」**，而不是「变异体坏了」（#244 / #248 那一类）。
判据仍然沿用**反向验证纪律 3**：`ran` 必须 > 0，且**必须能说清产物哪里变了**——
上表最后一列就是「说清」的形式。补完语料后重跑这 9 条，**9/9 转红**。

**四处可证明等价（ⓒ，按产物证明恒等，不改语料硬凑红）**：

| 变异体 | 等价证明 |
| --- | --- |
| **P03** `ids.size() < 2` 改成 `< 1` | 单 ID 独占的文本**恒被上一道闸拦住**：`VectorQaEquivalence.groupOf(eqIndex, ids.get(0))` 返回的等价组**必然包含它自己** ⇒ 只有一个 ID 时 `allEquivalent` 恒为真 ⇒ `continue`。那道 `size() < 2` 只是**性能**上的提前退出，不是语义闸 |
| **P19** 去掉 `side.problems() != 0 &&` 这个真值前置 | `problems` 为 0 ⇒ `rate = 0 / evaluated = 0`；而 `pairWrongRatePct` 的归一化区间是 **[1, 100]** ⇒ `wrongRate ≥ 0.01` ⇒ `0 >= 0.01` **本来就假**。Node 那句 `x.problems &&` 在**归一化后的 params 下**是可证明冗余的（⚠ 只在 params 未归一时才有意义，而 `buildPairs` 只接 `normalizeRunParams` 的产物） |
| **P37** conflict 的 key 从 `(ka, kb)` 换成 `(kb, ka)` | `swap` 是**双射** ⇒ 两条证据的 `(ka,kb)` 相等**当且仅当** `(kb,ka)` 相等 ⇒ **分块完全相同**；`LinkedHashMap` 的插入序由**首条**证据决定、也不变；而 tally 的**内容**恒取 `new ConflictTally(ka, kb)`（不是 key）⇒ 产物恒等。⚠ 这条变异体**设计得没意义**（纪律 3 的另一面：变异必须**可观测**），登记为 ⓒ 而不是换一条 |
| **B02** `byIdAccuracy` 去掉 `topK != 0 &&` | 这个前置只影响 `tally.topkHits` 的**累加**，而产物那一步是 `topK != 0 ? tally.topkHits : null` ⇒ `topK` 为 0 时该键**整个缺席**、累加值被**丢弃**。`topK != 0` 时两种写法同条件 ⇒ 恒等。（⚠ 键**在不在**由 `IdAccuracy.toJson()` 的条件 `put` 钉住，`byIdAccuracyKeyOrderWithoutTopK` / Java-only 的 `topkHitsIsConditionalKey` 两处看守） |

**移植面与 golden 的对应**（237 行 Node → **1399 行 Java**，**≈5.9×**；`core/vectorqa/` 因此到
**18 个类 / 6477 行**，再加 `core/text/JsUtf8`(123) / `core/json/JsNumberNode`(142) /
`core/json/JsObjectKeys`(118) 是 **21 个类 / 6860 行**）：

| Node（`checks.js`） | 行 | Java 落点 | 可见性 | 段 | 例数 |
| --- | --- | --- | --- | --- | --- |
| `TIERS` / `TIER_LABELS` / `DIAGNOSES` / `EVIDENCE_TYPES` / `EVIDENCE_LABELS` / `MAX_EVIDENCE` / `SHARED_TEXT_MIN_IDS` / `ID_TIERS` / `MAX_CONFUSED_WITH` | :29–:47 | `VectorQaPairs` 的九个 `public static final` + `Diagnosis` record + `TIER_LABEL_LOW_PREFIX` / `TIER_LABEL_LOW_SUFFIX` 两个模板串片段 | public | H | **4** |
| `buildPairs` | :669–:806 | `VectorQaPairs.buildPairs` + `PairState` / `IdenticalEntry` / `RawEvidence` / `SideStats` / `Sortable` / `ConflictTally` 六个私有件 + `LooRow` / `SharedText` / `Evidence` / `Conflict` / `PairSide` / `PairRow` / `PairsSummary` / `Pairs` 八个 record + `EVIDENCE_ORDER` / `ROW_ORDER` 两个比较器 + `pairOf` | public（比较器 private） | H | **49**（含 **2** 条 throws） |
| `summarizeJudged` | :809–:829 | `VectorQaPairs.summarizeJudged` + `JudgedSummary` record | public | H | **8** |
| `byIdAccuracy` | :831–:851 | `VectorQaPairs.byIdAccuracy`（`<T extends Judged>` + `Function<T, List<String>> idsOf`）+ `IdAccuracy` record + `Tally` 私有件 + `BY_ID_ORDER` 比较器 | public | H | **11** |
| `idTierOf` / `idTierLabel` | :853–:862 | `VectorQaPairs.idTierOf` / `idTierLabel` | ⚠ **public**（Node 侧**没有** `module.exports`；Java 无模块作用域，生成器走 `__private` 补丁访问 Node 侧） | H | **3 + 3** |
| `idHealth` | :868–:887 | `VectorQaPairs.idHealth` + `ConfusedWith` / `IdHealthRow` / `IdTiers` / `IdHealth` 四个 record + `HEALTH_ORDER` 比较器 | public | H | **13** |
| `wrongByRank` | :890–:897 | `VectorQaPairs.wrongByRank` + `WrongByRank` record | public | H | **4** |
| （**无 Node 对应**：JS 的鸭子类型） | — | `VectorQaPairs.Judged` / `Identified` 两个接口（`summarizeJudged` / `byIdAccuracy` / `wrongByRank` / `idHealth` 四个函数在**留一法**与**库外评测**两侧共用，靠这两个接口收口） | public | — | （间接） |
| `interVals.sort()` 那一句（`runChecks` 里） | :474 附近 | ⚠ **本批提成公共 API** `VectorQaMaths.sortValues(double[])`（`describeValues` 改为委托它）⇒ `buildPairs` 的 `correctMargins` 与 V3b-4 的 `interVals` **共用一处实现**，口径与红线 #5 / #6 一致 | public | H（间接） | （F 段 55 例 + Java-only 钉） |

H 段合计 **95 例**（constants **4** + `summarizeJudged` **8** + `wrongByRank` **4** +
`byIdAccuracy` **11** + `idTierOf` **3** + `idTierLabel` **3** + `idHealth` **13** +
`buildPairs` **49**，其中 2 条是 throws 用例）。机械抽取串因此从四十七条涨到**六十三条**
（core：A 6 + D 5 + C 8 + F 13 + G0 13 + I 2 + **H 16**；server 那份仍是 16 条，
全工程合计 **79** 条）——H 段的 16 条是九组常量各一条（`tiersSource` / `tierLabelsSource` /
`diagnosesSource` / `evidenceTypesSource` / `evidenceLabelsSource` / `maxEvidenceSource` /
`sharedTextMinIdsSource` / `idTiersSource` / `maxConfusedWithSource`）加七个函数各一条
（`buildPairsSource` / `summarizeJudgedSource` / `byIdAccuracySource` / `idTierOfSource` /
`idTierLabelSource` / `idHealthSource` / `wrongByRankSource`），Node 侧改了实现而 golden
照旧绿就会**当场红**；`VectorQaGolden.assertSources()` 里另有**六条**「机械抽取串必须
`contains` 关键写法」的断言，钉的是「串本身没被生成器悄悄换掉」。

**H 段的五条编码纪律**（写下一段之前先读这五条）：

1. **产物不编码、直接逐字全比**。理由见上（`_sort` / `aPairs` 原位 / `topkHits` 条件键三件事）。
   ⚠ 代价是**数字必须走 JS 字面量口径**：所有 `Double` 一律经 `putDouble` → `Json.jsNumber`
   （`NaN` / `Infinity` 折成 `null`、`-0.0` 写成 `0`），**不能**直接 `out.put(String, double)`。
2. **入参记投影、还原缝留在测试类本地**。`buildPairs` 只读留一法行的 **12** 个键
   （`column` / `id` / `kinds` / `text` / `status` / `correctScore` / `correctText` /
   `bestOtherId` / `bestOtherScore` / `bestOtherText` / `bestOtherKinds` / `margin`）、
   只读 `items` 的 **3** 个键（`id` / `text` / `kinds`）⇒ golden 只记这些，其余 9 个键由
   `VectorQaPairsTest.looRows()` / `items()` 补齐（与 I 段同一手法，**不进** `VectorQaGolden`）。
   ⚠ 补默认值时**不能顺手把 `null` 兜掉**：`kinds` / `bestOtherKinds` 的 `null` 正是 #249 那两条
   throws 用例要压的东西。
3. **`params` 走现场归一，不记归一后的产物**。`args` 里只有**原始** `config` 与 `raw`，
   Java 侧 `VectorQaConfig.normalize` + `VectorQaRunParams.normalizeRunParams` 现场算
   ⇒ `pairWrongRatePct` 缺省 **50**、`pairLowMarginPct` 缺省 **5**（区间 **[0, 50]**）
   这两条被 H 段**顺带**再钉一次（红线 #18）。⚠ `raw` 可能是 `"@undefined"` 哨兵 ⇒
   必须走 `VectorQaGolden.revivedArg`，不能直接 `args.get("raw")`。
4. **常量面也要出 golden**。四例 `constants` 把九组常量的**键序**、**值**、以及
   「`DIAGNOSES` 的键序**就是**优先级」一次钉完（产物在测试侧手工拼：
   `tiers` / `tierLabelKeys` / `tierLabels`、`keys` / `labels` / `actions` / `valueKeys`、
   `types` / `labelKeys` / `labels` / `maxEvidence` / `sharedTextMinIds`、`idTiers` / `maxConfusedWith`）。
   ⚠ 中文文案**就是契约**（前端直接渲染），改一个字就红。
5. **`tier` 的 `low` 文案是模板串**，内插必须走 `JsNumbers.toString`（`50.0` → `50`、
   `12.5` → `12.5`、`1e21` → `1e+21`），**不能**用 `Double.toString`（会给 `50.0` / `1.0E21`）。
   三例 `idTierLabel` + Java-only 的 `idTierLabelFallsBackToNull` 四处看守。

**⚠ 台账 #249（`buildPairs` 的隐式前置条件，两条 throws 用例钉住）**：conflict 段的
`ka.join("/")`（`checks.js:765`）要求留一法行的 `bestOtherId` **非空**时 `bestOtherKinds`
必须**非 null**，否则 Node 抛 `TypeError: Cannot read properties of null (reading 'join')`。
真实数据**不会**出现（`checks.js:509` 那句 `v.bestOther ? items[…].kinds : null` 保证两者
**同生同灭**），但 `buildPairs` 是**导出**的、谁都能调 ⇒ Java 侧必须**同样抛**（`String.join`
的 NPE），**不许**兜成空串、也不许跳过那一条。`e.kinds`（来自留一法行的 `kinds`）为 null 时同理，
而抛点在 **conflict 段**、不在证据构造段 ⇒ 证据数组已经建好了才炸，于是 `evidence` 里的
`kinds: null` **本身是合法的**（`typeLabel` 也照常给）。
⚠ 生成器侧的连带修法：`loo()` 让 `bestOtherKinds` 的**缺省跟着 `bestOtherId` 走**
（`bestOtherId` 非空而调用方没写 `bestOtherKinds` 时默认 `['query']`），
否则**首跑 19/40 例全抛**、语料根本造不出来。

**⚠ 一处与 `docs/05` §4.2 预期不同的决定**：H 段**不需要** `JsObjectKeys`（V3b-2 新建的那个
共享工具类）。理由是：本段所有「键来自用户数据」的容器在 Node 侧都是 **`Map`**
（`textIds` / `pairMap` / `conflictMap` / `evaluatedOf` / `pairCount` / `confused` / `byIdAccuracy`
的那张 `map`）⇒ **恒插入序**、不会被整数样键重排；唯一的普通对象是 `idHealth().tiers`，
而它的键来自常量 `ID_TIERS`（`Object.fromEntries(ID_TIERS.map(…))`）⇒ 也不吃用户数据。
所以全用 `LinkedHashMap` 就够。这条已写进 `VectorQaPairs` 与 `VectorQaGolden` 的类注释，
免得 V3b-4 照 §4.2 的旧预期去引 `JsObjectKeys`。

**96 处反向验证的逐条判定**（脚本 `/tmp/v3b3/mutv3b3.py`，`--preflight` 跑前跑后都是
**BAD 0 / 96**；判定口径沿用「BUILD SUCCESS 不足以判定 GREEN」：必须解析
`target/surefire-reports/*.xml`、要求 `VectorQaPairsTest` 确实出现且 `tests > 0`，否则记 INVALID。
本批 **96 处 → 92 RED + 4 ⓒ，INVALID 0**，`ran` 恒为 19 或 20；第一轮是 83 RED + 13 GREEN，
补九例语料后重跑那 13 条 ⇒ 9 条转红、4 条定性为 ⓒ）：

| # | 变异体 | 判定 | 抓红的测试方法 |
| --- | --- | --- | --- |
| 1 | **P01 textIds 改成首者胜（putIfAbsent）** | RED | buildPairsMatchesGolden |
| 2 | **P02 participating 过滤整条去掉** | RED | buildPairsMatchesGolden |
| 3 | **P03 单 ID 独占的文本也进相同 / 共用两张表** | **ⓒ 等价** | — |
| 4 | **P04 等价组判据 every 翻成 some** | RED | buildPairsMatchesGolden |
| 5 | **P05 共用文本门槛 >= 抬成 >** | RED | buildPairsMatchesGolden |
| 6 | **P06 共用文本的 kinds 不再去重** | RED | buildPairsMatchesGolden |
| 7 | **P07 sharedRows 排序按 idCount 升序** | RED | buildPairsMatchesGolden |
| 8 | **P08 sharedRows 平票兜底按 text 降序** | RED（**补语料之后**） | buildPairsMatchesGolden |
| 9 | **P09 correctMargins 不再只收判对的行** | RED | buildPairsMatchesGolden |
| 10 | **P10 pairLowMarginPct 为 0 时也算阈值** | RED | buildPairsMatchesGolden |
| 11 | **P11 quantile 的分位不再除 100** | RED | buildPairsMatchesGolden |
| 12 | **P12 evaluatedOf 只数判对的行** | RED | buildPairsMatchesGolden |
| 13 | **P13 bestOtherId 改成严格 null 判断（对齐 idHealth）** | RED | buildPairsMatchesGolden |
| 14 | **P14 共用文本不再抑制证据** | RED | buildPairsMatchesGolden |
| 15 | **P15 领先幅度判据 <= 改成 <** | RED | buildPairsMatchesGolden |
| 16 | **P16 方向下标翻面（A/B 计数互换）** | RED | buildPairsMatchesGolden |
| 17 | **P17 「与对方文本相同只跳证据」提到计数之前** | RED | buildPairsMatchesGolden |
| 18 | **P18 must 的比率判据 >= 抬成 >** | RED | buildPairsMatchesGolden |
| 19 | **P19【预定 ⓒ】去掉可证明冗余的 problems 真值前置** | **ⓒ 等价** | — |
| 20 | **P20 must 判据里去掉 mutual** | RED（**补语料之后**） | buildPairsMatchesGolden |
| 21 | **P21 suggest 判据改成看 indistinguishable** | RED | buildPairsMatchesGolden |
| 22 | **P22 诊断优先级 identical 与 indistinguishable 互换** | RED | buildPairsMatchesGolden |
| 23 | **P23 mutual 判据从「两侧都有误判」放宽成「一侧有」** | RED | buildPairsMatchesGolden |
| 24 | **P24 翻面判据从 > 0 改成真值判断（-0 与 NaN 也翻）** | RED | buildPairsMatchesGolden |
| 25 | **P25 heavier 的四级链改成裸减法（NaN 会串味）** | RED | buildPairsMatchesGolden |
| 26 | **P26 heavier 的四级链前两级互换** | RED（**补语料之后**） | buildPairsMatchesGolden |
| 27 | **P27 jsOr 恒返回后备值（rate 差被吃掉）** | RED | buildPairsMatchesGolden |
| 28 | **P28 identical 证据的 otherScore 不再硬编码 1** | RED | buildPairsMatchesGolden |
| 29 | **P29 identical 证据从 B 侧列出** | RED | buildPairsMatchesGolden |
| 30 | **P30 普通证据的 from 翻面判据反过来** | RED | buildPairsMatchesGolden |
| 31 | **P31 evidence.sort 整个去掉** | RED | buildPairsMatchesGolden |
| 32 | **P32 EVIDENCE_ORDER 的 null margin 折成 +Infinity** | RED（**补语料之后**） | buildPairsMatchesGolden |
| 33 | **P33 EVIDENCE_ORDER 的类型序翻面** | RED | buildPairsMatchesGolden |
| 34 | **P34 EVIDENCE_ORDER 的第三级 text 比较去掉** | RED | buildPairsMatchesGolden |
| 35 | **P35 problemEvidence 的过滤条件翻面（只留 lowMargin）** | RED | buildPairsMatchesGolden |
| 36 | **P36 冲突列不再有 problemEvidence 优先** | RED | buildPairsMatchesGolden |
| 37 | **P37 冲突列的 key 用 (kb, ka)** | **ⓒ 等价** | — |
| 38 | **P38 冲突列按 count 升序** | RED | buildPairsMatchesGolden |
| 39 | **P39 ConflictTally 的 count 从 1 起（本轮真修过的那条）** | RED | buildPairsMatchesGolden |
| 40 | **P40 冲突列的 kinds 用第一个而不是 / 连接** | RED（**补语料之后**） | buildPairsMatchesGolden |
| 41 | **P41 maxRate 不再过 round4** | RED | buildPairsMatchesGolden |
| 42 | **P42 evidenceTotal 用截断后的长度** | RED | buildPairsMatchesGolden |
| 43 | **P43 证据截断多留一条** | RED | buildPairsMatchesGolden |
| 44 | **P44 _sort[1] 的 rate 不取负** | RED | buildPairsMatchesGolden |
| 45 | **P45 _sort[2] 不再把 identical 条数算进去** | RED（**补语料之后**） | buildPairsMatchesGolden |
| 46 | **P46 _sort[4] 只看 A 侧的 lowMargin** | RED（**补语料之后**） | buildPairsMatchesGolden |
| 47 | **P47 ROW_ORDER 的 _sort 差值方向翻面** | RED | buildPairsMatchesGolden |
| 48 | **P48 pairCount 只数 aId** | RED | buildPairsMatchesGolden |
| 49 | **P49 involvedIds 不含共用文本的 ID** | RED | buildPairsMatchesGolden |
| 50 | **P50 summary 原样回显的两个阈值互换** | RED | buildPairsMatchesGolden |
| 51 | **P51 lowMarginMax 不再过 round4** | RED（**补语料之后**） | buildPairsMatchesGolden |
| 52 | **P52 pairOf 的 key 不排序（(A,B) 与 (B,A) 分成两对）** | RED | buildPairsMatchesGolden |
| 53 | **S01 not_evaluable 的行不再短路（照样进 evaluated）** | RED | emptyMarginHasNoApproximateKey; summarizeJudgedMatchesGolden |
| 54 | **S02 topkRecall 加上 topK 真值前置（对齐 byIdAccuracy）** | RED | summarizeJudgedMatchesGolden |
| 55 | **S03 topk 命中判据 <= 改成 <** | RED | summarizeJudgedMatchesGolden |
| 56 | **S04 accuracy 也过 round4** | RED | summarizeJudgedMatchesGolden |
| 57 | **S05 queries 用 evaluated 而不是行数** | RED | emptyMarginHasNoApproximateKey; summarizeJudgedMatchesGolden |
| 58 | **S06 JudgedSummary 的 topK 键挪到最后** | RED | summarizeJudgedMatchesGolden |
| 59 | **W01 beyondTopK 的门槛不再取 max(2, topK)** | RED | wrongByRankMatchesGolden |
| 60 | **W02 second 桶放宽成 rank <= 2** | RED | wrongByRankMatchesGolden |
| 61 | **W03 withinTopK 的下界从 3 降到 2** | RED | wrongByRankMatchesGolden |
| 62 | **W04 不再只统计 wrong 的行** | RED | wrongByRankMatchesGolden |
| 63 | **B01 not_evaluable 不再短路（照样进 evaluated）** | RED | byIdAccuracyMatchesGolden; idHealthMatchesGolden |
| 64 | **B02 topkHits 去掉 topK 真值前置（键恒在）** | **ⓒ 等价** | — |
| 65 | **B03 兜底支改成算误判** | RED | byIdAccuracyMatchesGolden; idHealthMatchesGolden |
| 66 | **B04 accuracy 不再过 round4** | RED | byIdAccuracyMatchesGolden; idHealthMatchesGolden |
| 67 | **B05 meanMargin 不再过 round4** | RED | byIdAccuracyMatchesGolden; idHealthMatchesGolden |
| 68 | **B06 IdAccuracy 的 topkHits 挪到最后** | RED | byIdAccuracyMatchesGolden; topkHitsIsConditionalKey |
| 69 | **B07 BY_ID_ORDER 的 null 落最前** | RED | byIdAccuracyMatchesGolden |
| 70 | **B08 BY_ID_ORDER 的 accuracy 降序** | RED | byIdAccuracyMatchesGolden |
| 71 | **B09 name 的 \|\| '' 兜底去掉** | RED | byIdAccuracyCountsDuplicateIds; byIdAccuracyMatchesGolden |
| 72 | **B10 byIdAccuracy 不再排序** | RED | byIdAccuracyMatchesGolden |
| 73 | **T01 idTierOf 去掉 evaluated == 0 那一支** | RED | idHealthMatchesGolden; idTierOfMatchesGolden |
| 74 | **T02 idTierOf 的全对判据放宽成「只差一条」** | RED | idHealthMatchesGolden; idTierOfMatchesGolden |
| 75 | **T03 idTierOf 的比例判据 < 改成 <=** | RED | idHealthMatchesGolden; idTierOfMatchesGolden |
| 76 | **T04 idTierOf 的阈值不再除 100** | RED | idHealthMatchesGolden; idTierOfMatchesGolden |
| 77 | **T05 idTierLabel 的 low 改用 Double.toString** | RED | idHealthMatchesGolden; idTierLabelFallsBackToNull; idTierLabelMatchesGolden |
| 78 | **T06 idTierLabel 的兜底支返回空串而不是 null** | RED | idTierLabelFallsBackToNull |
| 79 | **H01 confusedWith 的 bestOtherId 改成真值判断（对齐 buildPairs）** | RED | idHealthMatchesGolden |
| 80 | **H02 problematic 只看误判、不看无法区分** | RED | idHealthMatchesGolden |
| 81 | **H03 idHealth 调 byIdAccuracy 时传 topK=1（产物里冒出 topkHits）** | RED | idHealthMatchesGolden |
| 82 | **H04 confusedWith 的截断长度用 MAX_EVIDENCE** | RED | idHealthMatchesGolden |
| 83 | **H05 confusedWith 平票兜底返回 0（交给排序稳定性）** | RED（**补语料之后**） | idHealthMatchesGolden |
| 84 | **H06 confusedWith 的 count 降序改成升序** | RED | idHealthMatchesGolden |
| 85 | **H07 IdTiers 的键序改成 counts 的出现顺序** | RED | idTiersKeyOrderIsFrozen |
| 86 | **H08 IdTiers 里 lowAccuracyPct 排到最前** | RED | idHealthMatchesGolden; idTiersKeyOrderIsFrozen |
| 87 | **H09 HEALTH_ORDER 改用 Double.compare（null 直接 NPE）** | RED | idHealthMatchesGolden |
| 88 | **H10 HEALTH_ORDER 的第二级 meanMargin 去掉** | RED | idHealthMatchesGolden |
| 89 | **H11 IdHealthRow 的 tier 三件套插到 base 之前** | RED | idHealthMatchesGolden; topkHitsIsConditionalKey |
| 90 | **H12 IdTiers 缺席的分级不补 0** | RED | idTiersKeyOrderIsFrozen |
| 91 | **J01 LooRow 的 null kinds 折成空数组** | RED | looRowShapeIsFrozen |
| 92 | **J02 putInt 对 null 的 rank 写 0 而不是 null** | RED | looRowShapeIsFrozen |
| 93 | **J03 topkArray 对 null 折成空数组** | RED | looRowShapeIsFrozen |
| 94 | **J04 orEmpty 整条兜底去掉（aName / bName 写成 JSON null）** | RED | buildPairsMatchesGolden; byIdAccuracyCountsDuplicateIds; byIdAccuracyMatchesGolden; idHealthMatchesGolden |
| 95 | **J05 jsNumCompare 改用 Double.compare（-0.0 与 0.0 不等）** | RED | buildPairsMatchesGolden; idHealthMatchesGolden |
| 96 | **J06 nullLast 两个都 null 时返回 -1** | RED | idHealthMatchesGolden |

⚠ 第 8 / 20 / 26 / 32 / 40 / 45 / 46 / 51 / 83 九条标的是「RED（**补语料之后**）」——
第一轮它们是 GREEN，判据与补的那一例见上面那张表。
⚠ 变异体的**分布**是刻意的：`buildPairs` **52** 条（P01–P52，含三个比较器与三处 JS 语义缝）、
`summarizeJudged` **6** 条（S01–S06）、`wrongByRank` **4** 条（W01–W04）、
`byIdAccuracy` **10** 条（B01–B10）、`idTierOf` / `idTierLabel` **6** 条（T01–T06）、
`idHealth` **12** 条（H01–H12）、序列化缝 **6** 条（J01–J06）。
九组常量**不单独变异**（改一个字就会被 4 例 `constants` 与 `assertSources()` 的 63 条
机械抽取串同时抓红，等于重复劳动）。

**本批的 Java-only 断言 11 个**（`VectorQaPairsTest`，累计 **62 → 73**）钉的是
**golden 照不到的那一类东西**：`LooRow` 的 21 键序 + 「`null` 的 `kinds` / `topk` 是 JSON
`null` 而**不是**空数组」、`PairRow` 恰好 18 键且**没有** `_sort`、`PairSide` 只有 4 键
（内部的 `problems` / `rate` / `lowRate` **不进**产物）、`Evidence` 的 `typeLabel` 排在**最后** +
identical 那条的 `otherScore` 是**硬编码的 1**、`IdAccuracy` 的 `topkHits` 是**夹在中间**的条件键 +
`IdHealthRow` 在 base 之上**追加**三个键（13 键）、`IdTiers` 的键序是 `ID_TIERS` 而**不是**出现顺序 +
缺席的分级**补 0**、三张文案表**不可变** + `EVIDENCE_TYPES` 复用 `STATUS_WRONG` 这个串、
`VectorQaMaths.sortValues` 是**纯函数**（返回新数组、不改入参）、
`idTierLabel` 对五个合法 tier 之外的值返回 **`null`**（Node 侧是 `undefined`，
`JSON.stringify` 会把整键丢掉）、空集 margin 产物**没有** `approximate` 键 +
`summarizeJudged` 的 `queries` 就是**行数**、`byIdAccuracy` 对同一行里**重复出现的 ID 各记一次**
（⇒ 各 ID 的 `queries` 之和可以**大于**行数）。

### 3.34 vector-qa 的**库内质检主体**（`tools/vector-qa/checks.js` 的 `runChecks` + `openMatrixWriter` + 两行分级常量）的 golden 怎么复算（批次 V3b-4，Phase 4）

Phase 4 的第九批，仍然是**纯 core**（零新增依赖、宿主无需注册 SPI 或 Bean、`server` 侧一行未动、
`/api/vector-qa/**` 仍旧 404、`@Bean` 仍 **19**、Bean 覆盖点仍 **17**、无条件 501 仍 **0**）。
范围是 `checks.js` 里**最长的一个函数**——`runChecks`（`:371–:658`，**288 行**，十项明细一次算完）
+ `openMatrixWriter`（`:347–:361`，**模块私有**）+ `:47–:48` 的 `SEVERITIES` / `SEVERITY_LABELS`，
合计 **≈300 行 Node**。它是 `POST /tasks/:id/run` 与「质检报告」页的**全部数据源**：
`summary` 八个键直接进 API 响应、`details` 十一张表直接进 CSV 导出与前端表格
⇒ 与 H 段同一条纪律，**产物一律不编码**。

同一个生成器（`parity/dump-vectorqa.js`，4272 → **4719 行**）加了 **G 段**——
**一个**顶层键 `checks`、**32 例**，只写 core 那份 golden：

```bash
cd graph-builder-java
node parity/dump-vectorqa.js --node-repo=../graph-builder --work-dir=/tmp/gb-vq \
  --core-out=graph-builder-core/src/test/resources/parity/vectorqa-golden.json \
  --server-out=graph-builder-server/src/test/resources/parity/vectorqa-workbook-golden.json
# → vectorqa golden: 709 例（core：A 段存储层 + D 段文本抽取 + C 段 CSV 通道 + F 段数值核
#   + G0 段前置纯函数 + I 段文本体检 + H 段易混淆 ID 对 + G 段库内质检）
#   ids 31 / paths 4 / task 22 / ttl 13 / vectors 7 / jsonl 7 / atomic 5 / config 68 /
#   texts 45 / csv 87 / workbook 22 / maths 55 / equivalence 55 / runparams 56 / ranking 48 /
#   textchecks 57 / pairs 95 / checks 32
# → vectorqa workbook golden（B 段，server 专用）: 40 例 / 16 条机械抽取串（本批未变）
md5sum graph-builder-core/src/test/resources/parity/vectorqa-golden.json \
       graph-builder-server/src/test/resources/parity/vectorqa-workbook-golden.json
# → 029ce51d5ede617a50ed8a6904065a14   （855123 字节）
# → ae45e633a364d398a2b2147e53cbb594   （28940 字节，**与 V2b 交付时逐字节相同**，cmp 实证）
bash parity/verify-goldens.sh --only=vectorqa     # → 一致 1 · 漂移 0（<1s）
```

⚠ `--server-out` 仍然**不能省**（G 段不进 server golden，但省了 B 段就不重算，门禁会静默漏掉它）。
⚠ 加段前后各跑一次、**子对象比对**实证「既有用例一例未改」：唯一变化是新增 5 个 `checks.*`
键与 `caseCounts`（`changed 0 / added 5`），67 个机械抽取串**一个未变**
（首跑是 **704 例**，补完反向验证的夹具缺口后 **+5 例** ⇒ **709**）。

**G 段 32 例的构成**（`checks`）：常量面 **1**（`severitiesConstant`）/ `openMatrixWriter` **6** /
`runChecks` 全量产物 **5** / `pick` 投影 **17** / `keys` 投影 **1** / 自定义投影 **2**。
⚠ 段名是 **G**（`docs/05` §7.1 一路排下来，G0 是「前置纯函数」不占 G、H 是 `buildPairs`、
I 是 `textChecks`、**K** 留给 V3b-5 的 CSV 导出）⇒ 到这一批**十八段齐了 G0 / G / H / I**。

#### 四条与前几段不同的口径

1. **产物一律不编码**（同 H 段）：`runChecks` 的返回值原样进 API 响应，「值」与「键序」是同一件事
   ⇒ 直接 `JSON.stringify` 逐字比，不折投影、不编字符串。
2. **入参是三件套**：数据集（`dim` / `texts` / `rows`（走 `f32rows`）/ `ids`）+ `config` + `raw`
   运行参数。Java 侧照 F 段的缝还原：`VectorQaGolden.dataset(args)` +
   `VectorQaConfig.normalize(args.config)` + `normalizeRunParams(args.raw, cfg, "check")`。
3. **只记投影、不重复记全量**：全量结果只在 **5** 例里出现（综合语料 C1 / 双查询列 / 空集 /
   单条目 / 夹具补强语料 C2），其余各例用 `pick`（点路径取值，支持 `[n]`）或 `keys`
   （点路径取键序）投影出被钉的那一小块，免得同一份语料在 golden 里抄十几遍。
   解析器**两侧各写一份**（生成器的 `resolve` 与 Java 的 `JsonPaths.resolve`，**72 行**），
   ⚠ 每例**只能有 `pick` 与 `keys` 之一**。
4. **近似分支（红线 #8 / `docs/05` §12 R3）在这一批第一次真跑**：30M 的阈值造不出真语料 ⇒
   生成器把 `checks.js` **再复制一份**、只把 `const EXACT_PAIR_LIMIT = 30_000_000;` 换成小值后
   require 副本（`checksWithLimit(limit)`，按 limit 缓存；**写盘前先 `includes` 断言**，
   替换没命中就红），Java 侧走 `runChecks` 的**五参重载**。除那一行阈值外副本与原件逐字相同。
   ⚠ 第五参是**只为对拍开的缝**，生产路径（两参 / 四参重载）恒传 `VectorQaMaths.EXACT_PAIR_LIMIT`。

#### 矩阵写盘的字节级口径（`openMatrixWriter` 6 例）

| 例 | 钉的东西 |
| --- | --- |
| `matrixWriterHeaderOnly` | 零行 ⇒ 只有两行表头（`功能ID` 行与 `原文` 行），各自都是「**两个**空单元格 + 每个条目一列」；UTF-8 BOM 只在**文件开头**出现一次；行尾一律 **CRLF**（对齐 v0.1 的 `similarity_matrix.py`） |
| `matrixWriterRowsSixDecimals` | 每行是「ID + 原文 + N 个 `toFixed(6)`」⇒ 恒 6 位小数，整数也补 `.000000` |
| `matrixWriterNegativeZeroAndTiny` | 红线 #7 + `toFixed` 口径：`(-0).toFixed(6)` 是 `0.000000`（**不带**负号）而 `(-1e-9).toFixed(6)` 是 `-0.000000`（**带**负号）；`0.1234565` 的二进制真值略小于中点 ⇒ 舍成 `0.123456`（Java 必须用 `JsNumbers.toFixed`，`String.format` 会给出另一半） |
| `matrixWriterCsvEscapes` | `csvCell` 只转义 `["` + 换行 + 回车 + `]`：命中才整体加引号、内部引号翻倍；空串**原样**（不加引号）⇒ 表头两行里会出现**连续两个逗号** |
| `matrixWriterCloseRenames` | `close()` = 关 fd + 把 `.tmp` **改名**成正文件 ⇒ 正文件在、tmp 不在（原子落盘） |
| `matrixWriterAbortRemovesTmp` | `abort()` = 关 fd + `rmSync(tmp, {force: true})` ⇒ **两个文件都不在**（`runChecks` 主循环抛错时的 catch 分支走这条） |

⚠ 相似度走 `inNums`（jsnum 字面量）而**不是**裸数字：`JSON.stringify(-0)` 是 `0`，裸记就丢了符号位，
Java 侧还原不出 `(-0).toFixed(6)` 与 `(-1e-9).toFixed(6)` 的差别。
⚠ 生成器的 `MW_ITEMS`（缺省条目表）**没进 `args`** ⇒ 测试类里的 `MW_DEFAULT_ITEMS` 是它的**镜像**
（三个条目 A / B / C）——这是本段**唯一**一条「两侧各存一份」的缝，改生成器必须同步改测试类。
⚠ 台账 **#252**（本批抓出的**真实移植缺陷**，Java 侧先红、golden 是对的）：矩阵的前两行表头
一度写了**三个**前导逗号，而 Node 是 `['', '', …].join(',')` ⇒ **只有两个**。

#### 七条只有逐字全比才抓得住的语义口径

1. `s > intraMedian` 在 median 为 **`null`** 时比的是 **`s > 0`**（JS 把 `null` 折成 `0`），
   **不是**「median 为 null 就跳过统计」⇒ 语料 `runChecksIntraMedianNull` 专门钉这一条。
2. `kindOf.get(column) || column`：列为空串 kind 也退回列名
   （⚠ `normalizeConfig` 是 `kind: str(f && f.kind) || column` ⇒ 归一之后**不可达**，纯防御）。
3. `rate`（`evaluated ? misses/evaluated : null`）与 `belowMin`（`minQueries ? counts.below_min : null`，
   **0 也算假**）都是 **JS 真值判据**，不是 `!= null`。
4. 离群分级用 `round4` **之后**的 gap，两级三元链都用 `>=`；排序比较器 `b.gap - a.gap` 可能 NaN
   ⇒ 必须用 `jsCompare`（NaN→0），**不能** `Double.compare`（它给 NaN 一个确定位置）。
5. `looWrong` 是**三态**（`true` / `false` / `null`，key 是 `id + '\u0000' + text`）：
   不在任何查询列中、或留一法无法评测 ⇒ `null`；`inLooWrong` 只数**严格 true**。
6. `summary.pairs` = `{ ids: records.length, ...pairs.summary }` ⇒ **`ids` 在最前**（11 键）；
   `looColumns[]` 是 **17 键**（`summarizeJudged` 的展开**夹在中间**）；
   `looById[]` = `{ column, ...row }` ⇒ **`column` 在最前**；
   `outliers[]` 是 11 + 3 键，三个派生键（`severity` / `severityLabel` / `looWrong`）
   **恒在最后**（Node 是事后赋值 ⇒ Java 用 `OutlierDraft` 中间态承接）。
7. `details.loo` 是**按查询列分段**的 flatMap（同一列的行相邻、列序 == `queryFields` 序），
   不是主循环的原始序。

#### 反向验证：**74 处 → 70 RED + 4 条可证明等价（ⓒ）**（累计 **402 → 476**）

第一轮 61 RED + **13 GREEN**。13 条 GREEN 分三类（台账 **#253**）：

**① 4 条可证明等价（ⓒ）**——都给了「按产物证明」的判据，**不去改语料硬凑红**（纪律 3）：

| 变异体 | 判据 |
| --- | --- |
| **R02** `kindOf` 的空串 kind 不再退回列名 | `texts.js:58` 的 `normalizeConfig` 就是 `kind: str(f && f.kind) \|\| column` ⇒ 归一之后 `kind` **永不为空串**，那一支不可达 |
| **R09** 分布循环 `j = i + 1` → `j = i` | `j == i` 立刻被「同 ID 跳过」那条 `continue` 吃掉 ⇒ 计数与取值都不变 |
| **R27** 候选排序改用 `Double.compare` | `buildDataset` 对零范数**直接抛错**（`向量范数为 0：<text>`）⇒ U 的每行都是单位向量 ⇒ 余弦恒有限 ⇒ 比较器**拿不到 NaN**；`outlierRows` 的 gap 与 `duplicateRows` 的 idCount 同理恒有限 |
| **R29** `bestOtherName` 不再 `orEmpty` | `names` 由 `rec.name \|\| ''` 建 ⇒ **永不为 null**；而 `bestOther.id()` 必是某个 record 的 id ⇒ 必在 `names` 里 |

**② 1 条编码盲区**（`rate` 的零除保护，**R37**）：`JSON.stringify(NaN)` 是 `null`、
Java 侧 `Json.jsNumber(NaN)` 同样折成 `NullNode` ⇒ **golden 逐字比分不出 `null` 与 `NaN`**。
修法不是补语料，而是补一条 **Java-only 断言**（`rateIsNullWhenNothingEvaluated`）直接钉
`NearestSummary.rate() == null`（`evaluated == 0` 时）且非 null 时**必须有限**。
⚠ 这是 vector-qa 系列的**第一处「golden 结构上照不到」的变异**——凡产物要过 JSON 的量，
`NaN` / `Infinity` / `-0` 三个值都得另想办法（`-0` 已由 `jsnum` 字面量解决，见 F 段）。

**③ 8 条夹具缺口**（补 **5 例**语料后重跑 **RED 9 / 13**、9 条全部转红）：

| 补的例 | 语料 | 关掉的变异体 | 原语料为什么照不到 |
| --- | --- | --- | --- |
| `runChecksFixtureGapCorpus` | **C2**：8 条去重文本 / 7 个 ID / 12 个条目，`minQueries: 3` | **R45**（重复文本表 `ids` 去重）/ **R47**（按 `idCount` 降序）/ **R49**（`below_min` 的 `<` 边界）/ **R56**（`idsWithContent` 用 `byId.size()`） | C1（11 ID / 15 去重文本 / 18 条目）里**没有任何 ID 把同一条文本记两遍**（`ids` 去重与不去重同产物）、三份重复文本的 `idCount` **都是 2**（升序 == 降序）、`minQueries: 3` 时**没有** ID 恰好 3 条查询（A/G/J 都是 2）、且**每个 record 都有内容**（`ids` 与 `idsWithContent` 都是 11） |
| `runChecksIntraMedianNull` | **C3**：3 个 ID 各**一条**文本，余弦一正两负 | **R05**（`intraMedian` 为 null 时折成 0） | C1 里有 **6** 个 ID 各带 ≥2 条文本（A 3 / B 2 / C 2 / F 2 / G 2 / J 2）⇒ 同 ID 对非空 ⇒ `intra.median` 恒非 null，`null` 那一支从没走到 |
| `runChecksExactPairLimitBoundary` | **C3** + `exactPairLimit: 3`（**恰等于** `interCount`） | **R07**（`<=` → `<`） | 原有两例是「阈值 3 / 语料 4 对」（近似）与「阈值 30M」（精确），**没有一例卡在边界上** |
| `runChecksSameIdEqualScores` | **C4**：同 ID 两条文本**共用一个向量** | **R14**（同 ID 最高分 `>` → `>=`） | C1 里同 ID 的候选余弦**两两不等** ⇒ 「相等时保留先扫到的那条」这条语义无看守 |
| `runChecksSeverityAtThreshold` | **C5**：`outlierStrongGap: 1` + `gap` **恰好等于 1**（异 ID 最高分 0 减同 ID 最高分 −1） | **R42**（分级链两级 `>=` → `>`） | C1 的十条离群 gap 全在**一般位置**（`0.2911` / `0.2662` / `0.0834` / `0.0355` / `0.0267` / `0.0051` / `0.0037` / `0.0018` / `0.0007` / `0.0005`），没有一个**恰等于** `0.1` 或 `0.05` |

⚠ 这四份补强语料**刻意不去动综合语料 C1**：C1 被 **17 条**用例共用，改一个向量会让十几例的
期望值一起漂、看不出到底关掉了哪条变异体（与 #251 的手法一致：**只加不改**）。
⚠ 共性判据（纪律 3）：`ran` 必须 > 0，且**必须能说清产物哪里变了**；说得清恒等的记 ⓒ，
说不清就补语料，**不要**去改断言硬凑红。

#### 本批的 Java-only 断言 13 个（`VectorQaChecksRunTest`，累计 **73 → 86**）

钉的是 **golden 照不到的那一类东西**：三档文案表**不可变**且键序 == `SEVERITIES`、
两参重载与 `Opts.EMPTY` **等价**、阈值缝真的能翻 `method`（`exact` ↔ `histogram-1e-4`）、
BOM **只出现一次**、`close` 之后再写要抛、`abort` **幂等**、`csvCell` 的五种转义、
**进度回调抛错时矩阵必须被 `abort`**（正文件不落地、tmp 也删掉）、
矩阵开在不存在的目录里要抛 `UncheckedIOException`、**二十一个 record 的键数**、
无回调时不 NPE、`details.loo` 的**按列分段**性质、以及上面 ② 那条
**`evaluated == 0` 时 `rate` 是 `null` 而不是 `NaN`**。

⚠ 本批**不需要** `JsObjectKeys`：`summary` / `details` 与十一张表的键全部来自**常量**
（record 的 `toJson()` 逐键 `put`），没有「键来自用户数据」的容器
（`names` / `byId` / `idsByText` / `inColumn` / `counts` 在 Java 侧全是 `LinkedHashMap`）。


### 3.35 vector-qa 的**CSV 导出面**（`tools/vector-qa/checks.js:975–:1026` 的 `pct` / 三个文案函数 / 两张列定义表 / `toCsv`）的 golden 怎么复算（批次 V3b-5，Phase 4）

Phase 4 的第十批，仍然是**纯 core**（零新增依赖、宿主无需注册 SPI 或 Bean、`server` 侧一行未动、
`/api/vector-qa/**` 仍旧 404、`@Bean` 仍 **19**、Bean 覆盖点仍 **17**、无条件 501 仍 **0**），
而且是 vector-qa 系列**第一次「零新类」**：范围只有 `checks.js:975–:1026` 的 **52 行 Node**
（46 行代码 + 3 行注释 + 3 行空行），全部装进 V3b-4 就已建好的 `VectorQaCsvExport`
（45 → **668 行**，本批新写 **623** 行 ⇒ **≈12.0×**，是**分母有意义**的批次里倍率最高的一次）。
它是「质检报告」页**十一个导出按钮**与 `GET /tasks/:id/export/:table` 的**全部实现**
（`routes/vector-qa.js:791` 的表名白名单 / `:818` 的 `toCsv` 调用 / `:830` 的
`Content-Disposition`）⇒ 关闭 `docs/05` §6 的**红线第 10 条**（CSV 的 BOM + CRLF）与
**第 11 条**（`DETAIL_COLUMNS` 的 **11 张表 / 101 列**）。
⚠ 到这里 **`checks.js` 的 1061 行整文件清零**：账面 1061 − V3a 的 110 − V3b-1 的 166 −
V3b-2 的 78 − V3b-3 的 237 − V3b-4 的 300 − **V3b-5 的 52** = **118**，而这 118 行
= `module.exports`（`:1028–:1061`，34 行，已作为 `checksExportsSource` 机械抽取进 golden）
+ 注释 + 空行 ⇒ **没有一行是待移植的代码**（`docs/05` §8.1 那笔「剩 ≈170 行」的账面余额
到此据实修正）。

同一个生成器（`parity/dump-vectorqa.js`，4719 → **5118 行**）加了 **K 段**——
**一个**顶层键 `csvexport`、**30 例**，只写 core 那份 golden：

```bash
cd graph-builder-java
node parity/dump-vectorqa.js --node-repo=../graph-builder --work-dir=/tmp/gb-vq \
  --core-out=graph-builder-core/src/test/resources/parity/vectorqa-golden.json \
  --server-out=graph-builder-server/src/test/resources/parity/vectorqa-workbook-golden.json
# → vectorqa golden: 739 例（core：A 段存储层 + D 段文本抽取 + C 段 CSV 通道 + F 段数值核
#   + G0 段前置纯函数 + I 段文本体检 + H 段易混淆 ID 对 + G 段库内质检 + K 段 CSV 导出）
#   ids 31 / paths 4 / task 22 / ttl 13 / vectors 7 / jsonl 7 / atomic 5 / config 68 /
#   texts 45 / csv 87 / workbook 22 / maths 55 / equivalence 55 / runparams 56 / ranking 48 /
#   textchecks 57 / pairs 95 / checks 32 / csvexport 30
# → vectorqa workbook golden（B 段，server 专用）：40 例 / 16 条机械抽取串（本批未变）
md5sum graph-builder-core/src/test/resources/parity/vectorqa-golden.json \
       graph-builder-server/src/test/resources/parity/vectorqa-workbook-golden.json
# → 41c71c3d0793e9a458e24a5b4c9fac50   （950116 字节）
# → ae45e633a364d398a2b2147e53cbb594   （28940 字节，**与 V2b 交付时逐字节相同**，cmp 实证）
bash parity/verify-goldens.sh --only=vectorqa     # → 一致 1 · 漂移 0（<1s）
```

⚠ `--server-out` 仍然**不能省**（K 段不进 server golden，但省了 B 段就不重算，门禁会静默漏掉它）。
⚠ 加段前后各跑一次、**子对象比对**实证「既有用例一例未改」：既有顶层键里**只有 `caseCounts`
变了**（709 → **739**），新增顶层键 = **7 个 `*Source`**（`pctSource` / `directionTextSource` /
`conflictTextSource` / `evidenceTextSource` / `byIdColumnsSource` / `detailColumnsSource` /
`toCsvSource`）+ `csvexport`；**既有 709 例逐字未变**，机械抽取串因此从 core **67 → 74** 条、
全工程 **83 → 90** 条。

**K 段 30 例的构成**（`csvexport`）：列定义面 **5**（`csvByIdColumnsSurface` /
`csvDetailColumnsTableOrder` / `csvDetailColumnsSurface` / `csvLooByIdSpreadsById` /
`csvExportSurface`）/ `pct` **1** / `directionText` **2** / `conflictText` **2** /
`evidenceText` **2** / `toCsv` **3**（零行 / getter 覆盖同名字段 / 全部输入类型）/
**十一张明细表 15**（11 张各 1 例，再加 `coverage` 换 `minQueries` 的 1 例与 **C6** 语料的 3 例）。
⚠ 段名是 **K**（`docs/05` §7.1 从 V3b-1 起就把 K 留给这一批：G0 是「前置纯函数」不占 G、
H 是 `buildPairs`、I 是 `textChecks`、J 空着）⇒ 到这一批**十九段齐了**。

#### 四条这一段独有的口径

1. **列序就是契约**：前端按列序渲染 CSV，`DETAIL_COLUMNS` 的**键序**（11 张表 = 导出下拉的顺序）
   与每张表内 `[key, label, getter?]` 的**列序**都逐字钉；`looById` 是
   `['column', ...BY_ID_COLUMNS, …]` 的**展开**语法 ⇒ `column` 恒在最前、`BY_ID_COLUMNS`
   的 10 列紧随其后、`tierLabel` / `confusedWith` 在最后（`csvLooByIdSpreadsById` 一例专钉这条展开，
   Java 侧用 `lift` 把 `BY_ID_COLUMNS` **抬上来**而不是抄第二份 ⇒ Java-only 断言 4 钉「真共享」）。
2. **产物是字符串，不是 JSON 树**：`toCsv` 的返回值**直接**进 golden（BOM `﻿` 与 CRLF 由
   `JSON.stringify` 转义成 `﻿` / `\r\n` 字面量），两侧比的是**同一个字符串**
   ⇒ 少一层「编码错但语义对」的假绿面（与 G / H / I 三段的「产物一律不编码」同源，
   但这里连投影都不做：整份 CSV 逐字比）。
3. **`pct` 的返回值不是字符串**：它把 `null` / `undefined` 折成**空串**、非空值**原样返回**
   （数字仍是数字）⇒ 用例必须同时记 `typeof` 与 `String(v)`；只记字符串会把 `''`（空串）与
   `0`（数字零）混成一谈，这是红线 #11 的**另一半**。
4. **值编码用 `[类型标签, 字面量]` 二元组**（生成器纪律 **14**，台账 **#255**）：`toCsv` 的入参要
   覆盖 `undefined` / `-0` / `NaN` / `±Infinity`，而这四个都装不进 `JSON.stringify`
   （与 G0 段的 `UNDEF` 哨兵同源问题、**不同成因**）⇒ 一律先记类型标签、数字再记 `jsnum`
   字面量（保 `-0` 与 `NaN`）。五个标签：`undefined` / `null` / `number`（走 `jsnum`）/
   `boolean` / `string`；Java 侧的 `reviveValue` 是生成器 `valueSpec` 的**镜像**。
   ⚠ 不这么做的后果是**七个值两两撞车**：`undefined` / `null` / `''` / `0` / `'0'` / `-0` / `NaN`。

#### 十一张表 / 101 列（红线 #11 的逐表口径）

| 表 | 列数 | getter 数 | 钉的东西 |
| --- | --- | --- | --- |
| `nearest` | **13** | 1 | `status` 是**二值映射**（`tie` → `并列`，其余一律 `误判`）；三个得分列（`bestSameScore` / `nnScore` / `gap`）**都不带 getter** ⇒ `null` 由 `csvCell` 兜成空串、非空数字走 `String(v)`（`gap` 可为负） |
| `duplicates` | **5** | 3 | `ids` / `names` / `kinds` **三个数组列都带 getter** 且一律 `join('；')`（**中文分号**）⇒ 空数组是空串、单元素不带分隔符；`idCount` 是裸键（数字） |
| `loo` | **16** | 1 | **列数最多的一张**。`rank` / `correctScore` / `margin` 三个可空数字都是裸键；`topk` 的 getter 是 `` map(t => `${t.id}:${t.score}`).join('；') `` ⇒ 冒号是**半角**、分隔符是**中文分号** |
| `looById` | **13** | 2 | **13 = 1 + 10 + 2**：`column` + **展开的 `BY_ID_COLUMNS` 10 列** + `tierLabel` + `confusedWith`。⚠ `accuracy` 走 `pct`（`null` → 空串）而 `meanMargin` 是裸键（`null` → 空串，**路径不同、结果相同**）；`confusedWith` 每项是 `` `${id} ${name}×${count}` ``（**半角空格 + 全角 ×**） |
| `pairs` | **15** | 5 | **四个 getter 全是文案函数**：`ab` / `ba` → `directionText`、`maxRate` → `pct`、`conflict` → `conflictText`、`evidence` → `slice(0,3)` 后 `evidenceText` 再 `join('；')`。⚠ `evidence.slice(0, 3)` 的**截断在这里**（`MAX_EVIDENCE` 只限产物里的条数，导出**再截一次**）；`evidenceText` 的第二个入参是**整行** `r`（要读 `r.aId` / `r.bId` 来翻面） |
| `sharedTexts` | **5** | 3 | 与 `duplicates` **同形不同源**（一个来自 `textChecks` 的重复文本、一个来自 `buildPairs` 的跨 ID 共享文本）⇒ 两张表的列定义是**各写一份**的，**不共享常量** |
| `outliers` | **13** | 1 | `looWrong` 是**三态**：`undefined` / `null` → `null`（⇒ `csvCell` 空串）、`true` → `是`、`false` → `否`。⚠ 这条 getter 是 101 列里**唯一显式返回 `null`** 的 |
| `coverage` | **8** | 1 | `category` 是**对象字面量查表**，四个取值里 `ok` 映射成**空串**（不是 `null`），而**查不到**时返回 `undefined` ⇒ 两者都被 `csvCell` 兜成空串，但**分支不同**；前三个 label 是整句中文（含**中文冒号**） |
| `fieldMissing` | **4** | **0** | **全裸键无 getter**（最少的一档）。⚠ `column` 的 label 是 `字段`，与 `loo` / `looById` / `coverage` 里 `column` 的 label `查询列` **不同** |
| `thinTexts` | **5** | **0** | 全裸键。⚠ 列序是 `id / name / column / text / reasonLabel`——`column` 在**第三位**（`fieldMissing` 里在第一位），且导出的是 `reasonLabel`（中文）而**不是** `reason`（字面量） |
| `placeholderTexts` | **4** | **0** | 全裸键，是 `thinTexts` 去掉 `column` 与 `reasonLabel`、加上 `kind` 的形状 ⇒ **三张文本表的列序互不相同**，不能共用一份定义 |

合计 **101 列**（13 + 5 + 16 + 13 + 15 + 5 + 13 + 8 + 4 + 5 + 4），其中**带 getter 的 17 列**。
⚠ 台账 **#254**：六处文档（`README.md` 两处、`docs/01` / `docs/02` 各一处、`docs/05` 两处）
一度把这张表写成「**十张**」，真实是 **11 张**（`Object.keys(DETAIL_COLUMNS).length === 11`，
已用 node 跑过）；「十」这个数字的来源大概率是 `BY_ID_COLUMNS` 的 **10 列**被混成了表数。
⚠ `BY_ID_COLUMNS` **10 列**里**只有 `accuracy` 一列带 getter**（`pct`），`meanMargin` 是裸键；
它是**跨文件共享**的定义（`evaluate.js:167` 的 `oosById` 也 `concat` 它）⇒ V4 会直接复用。

#### 七条只有逐字全比才抓得住的语义口径

1. **11 张表 / 101 列**，不是「十张」——表数与逐表列数都是前端导出下拉与表头渲染的输入
   （台账 **#254**）。
2. **`pct` 折的是空串而不是空值**：`pct(null)` 是 `''`、`pct(undefined)` 是 `''`、
   而 `pct(0)` 是 **`0`（数字）**、`pct('')` 是 `''` ⇒ 只记 `String(v)` 会把 0 与 '' 混成一谈。
3. **`conflictText` 长度 1 走另一条分支**：`a ↔ b`（**不带**「（N 组）」），长度 ≥2 才逐项带上
   `（N 组）` 并用**中文分号** `；` 连接；⚠ 长度 **0** 是**空串**（`[].join()` 的自然结果），
   **不是** `无`（`directionText` 才有 `无` 那一支）。
4. **`evidenceText` 有两种格式**：`identical` 用**中文冒号** + `kinds.join("/")` +
   **不出现任何得分**；其余三种共用 `` `[typeLabel·column] own「text」→ other「otherText」（ownScore vs otherScore）` ``，
   其中 `column` 走 **JS 真值判断**（`null` 与**空串**都不加点号）、两个得分是**模板插值**
   ⇒ `null` 写成字面量 `null` 而**不是**空串（**与 `pct` 相反**）；`e.from === 'A'` 决定
   `own` / `other` 的**翻面**。
5. **`toCsv` 的三件字节级事实**：BOM `﻿` **只在开头出现一次**（不是每行一次）、
   行尾**恒 CRLF 且最后一行也有**（⇒ CRLF 数 == `rows + 1`，空表也有一行表头）、
   表头取 `label` 而**不是** `key`、且**照样过 `csvCell`**（表头里的中文括号不受影响，
   但含逗号/引号的 label 会被加引号）。
6. **`get ? get(r) : r[key]`**：getter 非空时**同名字段整个被忽略** ⇒ 同一张表**允许重复 key**
   （`nearest` 的 `kind` 列 label 也叫「类型」，与 `status` 的 label 撞名却各走各的路径）。
   `csvToCsvGetterOverridesKey` 一例专钉这条。
7. **`looById` 的展开 + `BY_ID_COLUMNS` 的真共享**：Node 是 `...BY_ID_COLUMNS` 语法展开，
   Java 侧必须是 `lift(BY_ID_COLUMNS)` 抬上来（保留每列自己的 `key` / `label` / getter），
   **不是抄第二份**——抄第二份时「改一处忘另一处」不会红，`lift` 丢 `key` 立刻红（变异体 H04）。

#### 语料纪律：十五例一律喂 `runChecks` 的**真实产物**，新语料 **C6** 补三处夹具缺口

⚠ **不手拼行对象**：getter 的入参形状必须与生产路径一致（`r.topk` 是 `topList` 的产物、
`r.ab` / `r.ba` 是 `PairSide`、`r.conflict` 是 `Conflict[]`、`r.evidence` 是 `Evidence[]`），
手拼一份「看起来一样」的对象会让 getter 与真实产物**分叉而对拍照旧绿**。
⚠ 也**不动综合语料 C1**（它被 G 段 17 条用例共用，改一个向量会让十几例的期望值一起漂）
⇒ 缺口一律**只加不改**，本批加的是 **C6**（三列配置 `RC_CONFIG2`：`问题` / `追问` / `答案`），
**一份语料同时补三处**：

| 补的例 | 关掉的缺口 | 原语料为什么照不到 |
| --- | --- | --- |
| `csvDetailTablePairsTwoConflicts` | `conflictText` 的**长度 ≥2** 支 | C1 的五个 ID 对**每对只有一个 kind 组合** ⇒ 恒走长度 1 支（`a ↔ b`，不带「（N 组）」）；C6 让 A / B 两个 ID 在**两个查询列**上各自互最近 ⇒ 同一对里出现 `query ↔ query` 与 `followup ↔ followup` 两个组合 ⇒ 长度 2，`evidence` 的 getter 因此也同时出现 `·问题` 与 `·追问` 两种点号后缀 |
| `csvDetailTableSharedTextsThreeIds` | `sharedTexts` 的**非空**支 | `SHARED_TEXT_MIN_IDS = 3`，而 C1 的共用文本都只被**两个** ID 共用（⇒ 走 `identical` 支、`sharedRows` 恒空、这张表只有表头）；C6 的「三共XX」被 C / D / E **三个** ID 共用 |
| `csvDetailTablePlaceholderHits` | `placeholderTexts` 的**命中**支 | C1 没有命中 `PLACEHOLDER_RE = /[XxＸｘ]{2,}/` 的文本；「三共XX」一条同时补上这一支（⚠ 它是 `sharedTexts` ⇒ 该文本的留一法结果**不进** ID 对），且这张表按「条目」而不是按「文本」出行 ⇒ **三行**，与 `sharedTexts` 的**一行**形成对照 |

另有 `csvDetailTableCoverageBelowMin`（同表**换参**：`minQueries = 3`）让 `category` getter 的
**四个映射值同时出现**（`no_query` / `single_query` / `below_min` / `ok` 的空串支）——
C1 的缺省 `minQueries` 下四分类凑不齐。

#### 反向验证：**89 处 → 86 RED + 3 条可证明等价（ⓒ）**（累计 **476 → 565**）

第一轮 **85 RED + 4 GREEN**，补一条断言之后是 **86 RED + 3 条可证明等价（ⓒ）**。
变异体的**分布**是刻意的（开工包点名的五处全在里面）：`conflictText` **6** 条（A01–A06，
点名的「长度 1 分支」）、`evidenceText` **12** 条（B01–B12，点名的「A/B 翻面」与两种格式）、
`directionText` **6** 条（C01–C06）、`pct` **3** 条（D01–D03，点名的「`''` vs `null`」）、
`toCsv` 与两个常量 **8** 条（E01–E08，点名的「末尾 CRLF」与 BOM）、`csvCell` / `jsString`
**7** 条（F01–F07）、`Column` 的两个工厂与 `hasGetter` **3** 条（G01–G03）、`looById` 的展开与
`lift` **7** 条（H01–H07）、`topk` 拼接 **3** 条（I01–I03）、`pairs` 的四个 getter 与
`slice(0,3)` **4** 条（J01–J04）、**十一张表的列序各一条 + `BY_ID_COLUMNS` 一条**（K01–K11，
点名的「每一张的列序」）、各表的 label 与 getter 文案 **13** 条（L01–L13）、`DETAIL_COLUMNS`
的键序 / 不可变性 / 表名校验 **4** 条（M01–M04）、`pct` 的两处冗余 **2** 条（N01–N02）。

**3 条可证明等价（ⓒ）**——都给了「按产物证明」的判据，**不去改语料硬凑红**（纪律 3）：

| 变异体 | 判据 |
| --- | --- |
| **N01** `BY_ID_COLUMNS` 的 `accuracy` 列去掉 `pct` | `pct` 只把 `null` / `undefined` 折成 `''`、非空值**原样返回** ⇒ 产物上只差「`null` → `null`」这一处；而 `toCsv` 的每个值**都要过 `csvCell`**，`csvCell(null)` 与 `csvCell('')` **都给空串** ⇒ 字节级恒等。⚠ 但 `pct` **仍必须照抄**：`BY_ID_COLUMNS` 是**跨文件共享**的定义（`evaluate.js:167` 的 `oosById` 也 `concat` 它），而且「有没有 getter」本身就是 K 段钉住的契约（多一个 getter 就多一次函数调用）⇒ V4 落地 `evaluate.js` 时这条 getter 会**在另一条路径上变得可观测** |
| **N02** `pairs` 的 `maxRate` 列去掉 `pct` | 同 N01：`maxRate` 是各方向 `rate` 的最大值、可为 `null`，但 `csvCell` 已经把 nullish 兜成空串 ⇒ 两条路径同产物 |
| **I02** `topk` 的得分改用 `csvCell` | `csvCell(Object)` 对**非 null** 值就是 `csvCell(jsString(v))`，而 JS 数字的字符串形式**不含** `"` / `,` / 换行 / 回车 ⇒ 「加引号」那一支不可达 ⇒ 与模板插值 `` `${t.score}` `` 恒等（`NaN` / `±Infinity` 同理，两侧都给字面量）。差异只在 nullish 上，而 `topk[].score` **恒非 nullish**：`topList` 是 `score: round4(e.score)`、`round4` 只对 nullish 返回 `null`，而 `rankIds` 的三种聚合（`e.max` / `e.sum / e.n` / `e.votes / aggregateK`）**都是算术表达式** ⇒ 最差是 `NaN`（`aggregateK == 0` 时），而 `NaN` 不是 `null` |

⚠ **I02 与 B10 的对照**恰好说明「等价判据」该怎么给：B10（`evidenceText` 的两个得分改用
`csvCell`）是 **RED**，因为 `Evidence.ownScore` / `otherScore` **真的可以是 `null`**
（留一法无法评测时）⇒ Node 写字面量 `null`、变异体写空串，**分支可达**；I02 的 `topk[].score`
那条分支**不可达** ⇒ 恒等。**同一个手法**（把模板插值换成 `csvCell`）在两处给出**相反**的结论，
靠的是「入参能不能取到 nullish」，不是「看起来一样」。

**1 条测试缺口（M03，补一条断言后转红）**：`widen` 的 `List.copyOf(columns)` 改成
`new ArrayList<>(columns)` 第一轮**跑绿**——因为 Java-only 断言 1 只钉了**源表**
（`NEAREST_COLUMNS` / `BY_ID_COLUMNS` / `LOO_BY_ID_COLUMNS`）不可变，
**没有钉 `widen` 抬进 `DETAIL_COLUMNS` 的那 11 份副本**。修法是补一段
`DETAIL_COLUMNS.forEach` 的不可变断言（`remove(0)` 与 `set(0, …)` 都要抛
`UnsupportedOperationException`），补完 **M03 RED**（连带 `columnGetAndPlainAreExclusive` 与
`detailLookupRejectsUnknownTable` 也红，因为那两条同样读 `DETAIL_COLUMNS` 里的列）。
⚠ 共性同 **#253**：**「不可变」这类性质必须逐层钉**——源表不可变 **≠** 表里那份副本不可变。

#### 两条反向验证 harness 事故（台账 **#257**）

1. **跨 turn 的后台进程被杀 ⇒ 变异体残留在源文件里**。上一轮的扫描 session 在 **#34（E07）** 处
   被回收，`finally` 没执行 ⇒ 那条变异体（`BOM = ""`）**留在了 `VectorQaCsvExport.java` 里**。
   发现方式是**核对 md5**（干净版恒为 `2503d73adce80f9149c2b8788dfd8bd1`），修法是从
   `/tmp/v3b5/mut/backup/` 还原。⇒ 纪律：**扫描 session 绝不跨 turn**（长任务必须在同一轮内跑完）；
   每轮**开跑前与跑完都 `md5sum` 核对源文件**——harness 自己也在开跑前比对 `backup/*.java`、
   不一致就 `ABORT`，但那道闸要等到**下一次**开跑才生效，挡不住「这一轮已经带着变异体交付」。
2. **`countOf("")` 让测试 JVM 死循环 ⇒ maven 永不返回**。E07 把 `BOM` 改成空串之后，
   测试类的 `countOf(haystack, needle)` 用 `indexOf(needle, at + needle.length())` 步进，
   `needle == ""` 时**步长为 0** ⇒ 无限循环、`mvn` **挂死**（不是失败，是**不返回**，
   看日志只表现为「这一条特别慢」）。两处修法：① 测试侧 `countOf` 开头加**空串闸**抛
   `IllegalArgumentException`（⚠ 这是**测试自身的真实缺陷**，不是为变异体开脱：
   `String.indexOf("", i)` 恒返回 `i` ⇒ 任何调用方传空串都会挂）；② harness 侧 `run()` 加
   `timeout=600`（超时返回 `-999` ⇒ verdict 打成 `TIMEOUT(!!)`，不再无限等）。
   ⇒ 纪律：**变异体可以把测试打进死循环**，harness 必须有超时；而「工具方法对退化入参的行为」
   本身也在看守范围内。

#### 本批的 Java-only 断言 8 个（`VectorQaCsvExportTest`，累计 **86 → 94**）

钉的是 **golden 照不到的那一类东西**（`@DisplayName` 顺序）：
① 两张列定义表**不可变**，且 **11 张表的键序与逐表列数写死**（golden 只钉了值，
「表数变了」这件事要靠常量断言）；② `detailColumns` 对**未知表名**要抛
`IllegalArgumentException`（Node 侧是 `toCsv(rows, undefined)` 的 `TypeError`，
两边都不是「静默返回空表」）；③ `Column` 的 `get` 与 `plain` **恰有一个非空**
（= Node 的 `c.length > 2`，两个都填或都不填都是缺陷）；④ `looById` 与 `BY_ID_COLUMNS`
是**真共享**（`lift` 抬上来的，不是抄的第二份）；⑤ `jsString(-0)` 是 `"0"`（**产物**口径）
而 `jsNum(-0)` 是 `"-0"`（**入参**口径）——两个口径**必须分开**，混用会让 `-0` 在
CSV 里丢符号位或在 golden 里丢不掉；⑥ BOM **只在 index 0**、CRLF 数 == `rows + 1`、
**空表也有表头行**；⑦ `pairs` 的 `evidence` 列在导出时**再截一次** `slice(0,3)`，
且 label 里的「前 3 组」与 `EVIDENCE_EXPORT_LIMIT` **同源**（改常量必须改 label）；
⑧ 四个文案函数与两张列定义表在 Java 侧都是 `public static`
（Node 侧四个文案函数**模块私有** ⇒ 生成器走 `__private` 补丁，Java 无模块作用域只能取 public，
这条断言把「有意为之的可见性放宽」钉住，防止后来人再收窄成 package-private 而对拍照旧绿）。

⚠ 本批**不需要** `JsObjectKeys`：11 张表的键全部来自**常量表**（`LinkedHashMap` 保键序就够），
没有「键来自用户数据」的容器。

### 3.36 vector-qa 的**库外评测**（`tools/vector-qa/evaluate.js` 整文件：`parseTestset` / `runEvaluate` / `rejectionSweep` / 它自己那份 `DETAIL_COLUMNS`）的 golden 怎么复算（批次 V4，Phase 4）

Phase 4 的第十一批，仍然是**纯 core**（零新增依赖、宿主无需注册 SPI 或 Bean、`server` 侧一行未动、
`/api/vector-qa/**` 仍旧 404、`@Bean` 仍 **19**、Bean 覆盖点仍 **17**、无条件 501 仍 **0**），
但**不再是「零新类」**：范围是 `evaluate.js` 的**整文件**（172 行 = 8 行文件头注释 +
**161 行代码** + 空行），落成**新增主类** `core/vectorqa/VectorQaEvaluate`（**1013 行** ⇒ **≈6.3×**）。
它是「库外评测」那一整套计算的**全部实现**（`worker.js:64` 在 `run.type === 'evaluate'` 时调
`E.runEvaluate`，`routes/vector-qa.js` 的 items / export 两个端点在评测型运行上走
`E.DETAIL_COLUMNS`）⇒ 但它**不新增也不关闭任何红线**：算余弦、聚合、判定、汇总、导出
**全部委托**前几批已钉住的公共件（`VectorQaMaths.round4` / `describeValues`、
`VectorQaChecks.rankIds` / `judge` / `topList` / `jsCompare` / `orEmpty`、
`VectorQaPairs.summarizeJudged` / `byIdAccuracy` / `IdAccuracy`、
`VectorQaCsvExport.BY_ID_COLUMNS` / `toCsv` / `joinTopk` / `CN_SEMICOLON`）
⇒ **本批新写的只有「装配」与「形状」**，这也正是它倍率（6.3×）低于 V3b-3 / V3b-5 的原因。
⚠ 到这里 **`evaluate.js` 整文件清零**：`module.exports` 那 **1 行 / 4 个导出名**已作为
`evaluateExportsSource` 机械抽取进 golden，剩下的全是注释与空行
⇒ `tools/vector-qa/` 七个文件里 `store.js` / `texts.js` / `workbook.js` / `checks.js` /
`evaluate.js` **五个已清零**，只剩 `embed.js`（134 行，**V5**）与 `worker.js`（105 行，**V6**）。

同一个生成器（`parity/dump-vectorqa.js`，5118 → **5989 行**）加了 **J 段**——
**一个**顶层键 `evaluate`、**53 例**（⚠ 交付时是 44 例，反向验证又补了 **9 例**，见本节末），
只写 core 那份 golden：

```bash
cd graph-builder-java
node parity/dump-vectorqa.js --node-repo=../graph-builder --work-dir=/tmp/gb-vq \
  --core-out=graph-builder-core/src/test/resources/parity/vectorqa-golden.json \
  --server-out=graph-builder-server/src/test/resources/parity/vectorqa-workbook-golden.json
# → vectorqa golden: 792 例（core：A 段存储层 + D 段文本抽取 + C 段 CSV 通道 + F 段数值核
#   + G0 段前置纯函数 + I 段文本体检 + H 段易混淆 ID 对 + G 段库内质检 + K 段 CSV 导出
#   + J 段库外评测）
#   ids 31 / paths 4 / task 22 / ttl 13 / vectors 7 / jsonl 7 / atomic 5 / config 68 /
#   texts 45 / csv 87 / workbook 22 / maths 55 / equivalence 55 / runparams 56 / ranking 48 /
#   textchecks 57 / pairs 95 / checks 32 / csvexport 30 / evaluate 53
# → vectorqa workbook golden（B 段，server 专用）：40 例 / 16 条机械抽取串（本批未变）
# → ec05d1daf841560548a3f14ce78b83ad   （1217853 字节）
# → ae45e633a364d398a2b2147e53cbb594   （28940 字节，**与 V2b 交付时逐字节相同**，cmp 实证）
```

⚠ `--server-out` 仍然**不能省**（J 段不进 server golden，但省了 B 段就不重算，门禁会静默漏掉它）。
⚠ 加段前后各跑一次、**子对象比对**实证「既有用例一例未改」：既有顶层键里**只有 `caseCounts`
变了**，新增顶层键 = **7 个 `*Source`**（`evaluateExportsSource` / `colsSource` / `idSepSource` /
`parseTestsetSource` / `runEvaluateSource` / `rejectionSweepSource` / `evaluateDetailColumnsSource`）
+ `evaluate`，**19 个既有段的用例对象一个没动**、74 个既有机械抽取串**一个未变**；
换 `--work-dir` 双跑逐字节相同（确定性照旧）。
⚠ **补那 9 例时同法又比了一次**：791 例 → 792 例，既有顶层键里**只有 `evaluate` 与
`caseCounts` 变了**，`evaluate` 段里既有的 52 个用例对象**一个没动**（新增的恰好是那 9 个名字）；
其中 `runEvaluateWideLibraryVote` 有一处**只改 `args.note`**（说明文字）、`result` **逐字节相同**
——那是修 #259 那条投影缺陷时顺手改正的描述，不是产物漂移。

**J 段 53 例的构成**（`evaluate`）：表面与常量 **5**（`evaluateExportSurface` /
`evaluateColsAndIdSep` / `evaluateDetailColumnsTableOrder` / `evaluateDetailColumnsSurface` /
`evaluateOosByIdConcatsById`）、`parseTestset` **18**、`runEvaluate` **17**（含 **2 条 throws**：
维度不符 / 查询向量缺失）、`rejectionSweep` **9**、CSV 导出与列定义 **4**
（`evaluateCsvOos` / `evaluateCsvOosById` / `evaluateCsvOosReject` / `evaluateDetailDisplayProjection`）。
⚠ 交付时是 **5 / 13 / 14 / 8 / 4 = 44**，反向验证补的 **9 例**分布在 J1（**+5**）、
J2（**+3**）与 J3（**+1**）⇒ **5 / 18 / 17 / 9 / 4 = 53**。

⚠ 段名是 **J**（`docs/05` §7.1 从 V3b-1 起就把 J 留给 `evaluate`：G0 是「前置纯函数」不占 G、
H 是 `buildPairs`、I 是 `textChecks`、K 是 CSV 导出 ⇒ **二十段到此齐了**，
`docs/05` §7.1 只剩 **E / L / M** 三段属 V5–V7）。
⚠ 生成器里 J 段的助手**刻意改名**（`oeSpec` / `oeArgs` / `runOe` / `recordEvaluate` /
`recordTestset` / `recordSweep` / `recordEvaluateCsv` / `oeRevive`）以避开 K 段已占用的 `evSpec`
⇒ 同一个文件里两套同义助手**并存是有意的**，别合并（合并会让「哪一段在用哪套编码」看不出来）。
⚠ `evaluate.js` 只 `require('./checks')`、没有别的依赖 ⇒ 生成器**不需要**为它做「换阈值」那类副本
（V3b-4 的 `EXACT_PAIR_LIMIT` 手法在这里用不上）；`COLS` / `ID_SEP` 两个**模块私有**常量走
`__private` 补丁追加导出，与 `openMatrixWriter` / `idTierOf` / 四个文案函数同法。

#### 三张表 / 35 列（evaluate 自己那份 `DETAIL_COLUMNS`）

⚠ **与 `checks.DETAIL_COLUMNS` 的 11 张表 / 101 列是两张不同的表**，而且**表名互不相交**
（只有 `run.type === 'evaluate'` 时才走这一份）：`oos` **15** 列 / `oosById` **11** 列 /
`oosReject` **9** 列 = **35** 列。三处必须逐字钉：

- **键序就是错误文案的序**：`routes/vector-qa.js:792` 那句 400 文案是
  `Object.keys(all).join(' / ')` ⇒ `oos / oosById / oosReject` 换序会**直接改掉用户看得见的提示**。
- **getter 分布**：`oos` 的 **2 个** getter 都是数组拼接（`expectedIds` 用**全角分号**连接、
  `topk` 是 `id:score` 对再用全角分号连接 ⇒ 复用 `VectorQaCsvExport.joinTopk`），其余 13 列裸键；
  `oosById` 的 11 列里**只有 `accuracy` 带 getter**（继承自 `BY_ID_COLUMNS` 的 `pct`）、
  新加的 `topkHits` 是裸键；`oosReject` 的 **9 列全裸键**（0 个 getter）。
- **`oosById` 是 `.concat`、不是展开**：Node 侧 `C.BY_ID_COLUMNS.concat([['topkHits', '前k名命中']])`
  ⇒ `.concat` 复制的是**数组元素引用** ⇒ golden 里 `sharedElements` 那一组**全 `true`**。
  Java 侧对应做法是 `oosByIdColumns()` 里 `addAll(VectorQaCsvExport.BY_ID_COLUMNS)`
  ⇒ **前 10 列是同一批 `Column` 实例**（`isSameAs` 断言钉住），且**不需要** V3b-5 的 `lift`
  （行类型同为 `IdAccuracy`；`looById` 要 `lift` 是因为它的行类型是 `LooByIdRow`）。
  ⚠ golden 里**只钉 Node 那一侧的引用共享**：Java 的 `looByIdColumns()` 经 `lift` 之后引用不同，
  所以那一条**不进 golden**、只留在 Javadoc 里（否则会把「Java 的实现手法」当成契约钉死）。

#### 六条只有逐字全比才抓得住的语义口径

① **`top1Score` 是「第一名 ID 的最高余弦」而不是聚合分**：`topList` 的产物里 `score` 是聚合分、
`max` 是最高余弦，`EvalRow.top1Score` 取的是 **`.max`**（表头写「第一名最高余弦」）。
⇒ 缺省聚合（`max`）与 `topkMean` 下**两者恰好全等**（`topkMean` 在 `topK = 1` 时也等于 max），
但 **`vote` 聚合下分道扬镳**，而且**不保证谁大**（`vote` 的分是票数比，可以**大于** 1 个余弦）。
⚠ 这一条**不能钉大小关系**，只能钉「取自 `.max`」——J2 的 `runEvaluateAggregateVote` 就是为此存在的。
② **`f1` 的 `precision` 走 JS 真值判断**：`precision ? round4(2pr / (precision + recall || 1)) : 0`
⇒ `precision === 0`（一个都没拒对）与 `precision === null`（一个都没拒）**都**给 `f1 = 0`，
而 `rejectPrecision` 那一列**分别是 `0` 与 `null`** ⇒ 两列**不同源**，改一处另一处照旧。
分母那个 `|| 1` 是 JS 的兜底：`precision` 为真时 `precision + recall` 恒 > 0 ⇒ **不可达**。
③ **`expectedIds` 的 `split` 必须带 `-1`**：`'A；'.split(ID_SEP)` 在 JS 里给 `['A', '']`，
而 Java 的 `Pattern.split(s)` 默认**吃掉尾随空串** ⇒ 必须 `split(cell, -1)`。
虽然随后 `.map(trim).filter(Boolean)` 会把空串丢掉（⇒ 这条变异在**产物**上等价、反向验证记 **ⓒ**），
但 `ID_SEP` 的**字符集**（只有全角 `；` U+FF1B 与半角 `;`，**没有**逗号 / 顿号 / 空白，
与 `texts.js` 的 `parseEquivalenceText` 那套 `[；;，,、\s]` **正好相反**）与
**去重用 `Set` 保插入序**（换成 `TreeSet` 就红）都是真契约。
④ **`Testset` 有两种形状**：缺 `query` 列时**早退**成 `{ok, errors, warnings, rows}` **四个键**
（`sheet` 与 `stats` 是 `undefined` ⇒ `JSON.stringify` 把这两个键**整个丢掉**，Java 侧必须是 `null`
且 `toJson()` 不写这两个键）；正常支是**六个键**（`ok` / `errors` / `warnings` / `sheet` / `rows` / `stats`）。
⇒ Java 侧专门给了 `Testset.earlyExit(errors)` 工厂，`sheet()` / `stats()` 返回 `null`。
⑤ **`EvalRow` 的键集随正负样本变**：负样本 **17 键**、正样本 **21 键**，差集恰是
`excludedExpected` / `negativeTop1` / `positiveTop1` / `rejection` 四个
（⚠ 后三个在 `summary` 上、`excludedExpected` 在**行**上也在 `summary` 上），
且 `summary` 里 `excludedExpected` **紧跟在 `...judged` 展开之后、`negativeTop1` 之前**
⇒ 键序也是契约（golden 逐字全比）。
⑥ **`bestF1` 并列取第一个**：`reject.reduce((a, b) => (b.f1 > a.f1 ? b : a))` 是**严格大于**
⇒ 一串相等的 `f1` 里取**最靠前**（= 阈值最小）的那一档。J2 的
`runEvaluateRejectionBestTiePicksFirst` 专钉这条：EV2 语料里 `t ∈ (0.3, 0.9]` 这 **60 档**的
`f1` 全是 1 ⇒ `bestF1.threshold` 必须是 **0.31**（第一档），换成 `>=` 就会取到 **0.9**。

#### 语料纪律：EV1 / EV2 / MF1 三份自造向量集 + `OE_EXCLUDED_TESTSET`

⚠ **`runEvaluate` 的十七例一律喂 `buildDataset` 的真实产物**（同 K 段的纪律，**不手拼 dataset**），
生成器的 `runOe(spec)` 现场跑 `C.buildDataset(...)` 再调 `E.runEvaluate(...)`：

- **EV1**（`OE1_ROWS` / `OE1_VECTORS`，8 行查询）复用综合语料 **C1** 的 15 条文本 / 11 个 ID，
  但**候选库只勾 `答案`**（`libraryFields` 缺省）⇒ 候选 6 条；
  `runEvaluateWideLibrary` 把它手动勾成「问题 + 答案」⇒ 候选涨到 13 条，
  `runEvaluateWideLibraryVote` 再把它与 `vote` 聚合组合起来（宽库 + `max` 与窄库 + `vote`
  此前各有语料，**两者的交集没有**）。
  ⚠ **开工包一度以为这一对是反向验证 B01（`libraryIdx` 的 `break`）的照妖镜，实测不是**：
  C1 的「人工客服」虽然同时出现在 H 的 `问题` 与 I 的 `答案`，但 `extractTexts` 的 `byText`
  是**按行（按 ID）**建的（`texts.js:216`）⇒ 它是**两个各自单列**的 item（`fields` 分别只有
  `["问题"]` 与 `["答案"]`）⇒ 去掉 `break` 也**不会重复入库** ⇒ 见下面的 **MF1**。
- **MF1**（`MF_ROWS`，2 维 / 3 条去重文本 / 2 个 ID，**反向验证逼出来的第三份**）：
  A 的 `问题` 与 `答案` 写的是**同一条**文本「共享文案」⇒ 这个 item 的 `fields` 是
  `["问题","答案"]`（`kinds` 也是两个），两列都 `inLibrary` ⇒ `librarySet.has` **命中两次**
  ⇒ 「命中多列的条目**只入库一次**」这条口径**第一次变得可观测**。
  配 `aggregate: 'topkMean'` + `aggregateK: 2`：重复入库会把 A 的两个名额**都**给「共享文案」
  （余弦 1）⇒ 聚合分从 `round4((1 + 0.6) / 2) = 0.8` 变成 `1`。
  ⚠ **只有 `topkMean` 观测得到**：`max` 与位置无关；`vote` 下 A 两例都拿满 `aggregateK` 票
  （用 Node 副本 + `flatMap` 模拟「去掉 break」实测过：`vote SAME? true`）。
- **EV2**（`OE2_ROWS`，4 维**单位基**）让每条候选只在一个维度上 ⇒ **余弦可精确控制**，
  用来造「并列 60 档」与「负分下界」（`rejectionSweepNegativeScoreBounds` 的 `-0.255`
  ⇒ `lo = Math.floor(-25.5) = -26`，档位从**负数**开始）。
- **`OE_EXCLUDED_TESTSET`** = EV1 的 8 行**再加一行**期望 `J`，配 `excludedIds: ['J','K','ZZZ']`
  ⇒ 专钉 `excludedExpected`（期望 ID 全被排除 ⇒ `status = not_evaluable`、
  `statusLabel = 无法评测（期望为非意图节点）`）与 `keptIds` 的过滤。
- ⚠ **只加不改**：综合语料 **C1 一行未动**（它被 G 段 17 条与 K 段 15 条用例共用）。
- ⚠ **`rejectionSweep` 的九例走「行的最小面」**：入参只记 `top1Score` + `status` 两个键
  （因为函数**只读这两个键**），得分用 `valueSpec` 编码（`null` 与数字要分得开）
  ⇒ Java 侧由测试类的 `SweepRow`（自己实现 `Rejectable`）还原，**不经过** `EvalRow`。

#### 入参还原缝（全在测试类里，同 I / K 段）

`Run`（record：`EvalResult` + 进度序列）/ `SweepRow`（实现 `Rejectable`，用来喂 **NaN** 这类
golden 造不出的入参）/ `params()`（走 `VectorQaRunParams.normalizeRunParams(raw, "evaluate")`
而不是手拼 `RunParams`）/ `run(name)` / `testRows()` / `vectors()`（`jsnum` 串 → `double[]`，
⚠ **可以比 rows 短**——`runEvaluateMissingVectorThrows` 就靠这个造「查询向量缺失」）/
`parseTestset(name)`（`VectorQaGolden.revive` 深还原 + `VectorQaSheet.fromJson` + `known` 集合）/
`sweep(name)` / `reviveScore` / `encodeSweep`（**9 条各自的投影**，键序必须逐字对）/
`bestOf`（严格大于，镜像 Node 的 `reduce`）/ `rowsArray` / `thresholdsOf` / `keysOfFirst` /
`rowsOf(EvalDetails, table)` / `displayRow` / `progressArray`，
外加反向验证补的 **`projectionOf`**（J2 那两条自定义投影：`summary` 整份 + `oosReject` + 行数，
或 `summary` + 每行的 `status` / `rank` / `top1Id` / `top1Score` / `topk` 拼接串 + `oosById`）与
**`jsnumOf`**（生成器的 `jsnum` = `Object.is(v, -0) ? '-0' : String(v)`；⚠ `null` 走
`String(null)` ⇒ 字面量 `"null"`，与 `VectorQaGolden.maybeNum` 的口径**不同**，别混用）。
⚠ **本批扩了共享件 `JsonPaths.resolve`**：JS 的 `arr['0'] === arr[0]`，而生成器 J 段的投影路径
写的是 `details.oos.0` ⇒ 加了「`current` 是数组且字段名**全是数字** ⇒ 走 `get(int)`」的兜底
（原来直接抛「投影路径断了」）。这是**测试侧共享件**、不是主代码。

#### 反向验证：**115 处 → 109 RED + 6 条可证明等价（ⓒ）**（累计 **565 → 680**）

第一轮 **99 RED + 16 GREEN**；16 条里 **10 条是真语料缺口**（补 **9 例** golden 后**全部转红**）、
**6 条给出等价证明**。变异体的**分布**是刻意的（开工包点名的五处全在里面）：
`top1Score` 与排序 **5** 条（A01–A05）、候选库筛选 **9** 条（B01–B09）、等价组 **3** 条（C01–C03）、
`evaluable` / `excludedExpected` **8** 条（D01–D08）、正负样本分派与两个 `describeValues` **7** 条
（E01–E07）、`rejectionSweep` 的阈值闭区间 **9** 条（F01–F09）、`precision` / `f1` / `posAccuracy`
**12** 条（G01–G12）、`bestF1` **2** 条（H01–H02）、`ID_SEP` / `splitIds` **5** 条（I01–I05）、
`parseTestset` **20** 条（J01–J20）、键序与文案 **15** 条（K01–K15）、`DETAIL_COLUMNS` 与
三张表的列定义 **9** 条（L01–L09）、`TestRow` / `Testset` 的 JSON 面 **5** 条（M01–M05）、
**复用面**（`VectorQaCsvExport` / `VectorQaChecks`）**6** 条（N01–N06）= **115** 条。
⚠ 判定口径照旧：解析 `surefire` XML（`ran` 必须 > 0，否则记 **INVALID**）、`run()` 带 `timeout`、
扫描 session **绝不跨 turn**、开跑前后各核对一次三个源文件的 md5
（`VectorQaEvaluate` `898df9a7…` / `VectorQaChecks` `df4a0ca4…` / `VectorQaCsvExport` `90e83c71…`，
两轮都对上 ⇒ 没有 #257 那种「变异体残留」）。
⚠ `TESTS=` 只放与变异文件**同模块**的 5 个 core 类（`VectorQaEvaluateTest` /
`VectorQaCsvExportTest` / `VectorQaChecksRunTest` / `VectorQaPairsTest` / `VectorQaRankingTest`），
每条变异体**实跑 99–100 例**、约 20 s ⇒ 115 条一轮约 40 分钟。

**10 条语料缺口 ⇒ 补 9 例**（**只加不改**：既有 44 例与综合语料 C1 / EV1 / EV2 **一字未动**）。
下表「抓住它的那一例」是**实测**的——从失败消息里的 `golden.evaluate.<用例名>` 反查
（另跑一轮带用例名提取的 harness），**不是**照设计意图推断：

| 变异体 | 补的用例（实测抓住它的） | 原语料为什么照不到 |
| --- | --- | --- |
| **J05** `jsStringOf` 的 `null` 支写成空串 | `parseTestsetNullCellsCountAsSkipped` | 既有用例里「全 nullish 的行」三个格子都是 `undefined`（`parseTestsetNullishAndTypedCells` 第 3 行）⇒ 走的是 `undefined` 支，**JSON `null`** 那一支没有语料。⚠ 两支产物**相反**：`String(null)` 是字面量 `null`（非空串 ⇒ **计入** `skipped`），折成空串就变成「全空**串**行 ⇒ 不计」 |
| **J07** `headerIndex` 的全等换成 `contains` | `parseTestsetHeaderMatchIsExactNotSubstring` | 既有表头要么**精确**等于 `query` / `expected_ids` / `note`，要么**整列缺席** ⇒ 「有包含关系但不相等」的表头（`notes` / `expected_ids_v2`）没有语料。换成子串匹配会**同时**改掉三处产物（少一条降级告警、行变成正样本、`note` 拿到值） |
| **J11** 一条有效 query 都没有时不再报错<br>**J12** `ok` 恒为 `true`<br>**K15** `ERROR_NO_VALID_QUERY` 换文案 | `parseTestsetNoValidQuery`（**一例关三条**） | 既有测试集**至少有一行有效 query** ⇒ `errors.push('测试集没有有效的 query')` 那一支压根没走过，`ok` 恒为 `true`、那条文案也无人看守。⚠ 这一例是「**正常支**（六键）里唯一 `ok:false`」的形状，与「缺 `query` 列」的**早退支**（四键、`sheet` / `stats` 为 `null`）分得开，且 `stats` **照样出**（五键全零） |
| **J14** 省略号判据 `>` 换成 `>=` | `parseTestsetUnknownIdsExactly20` | 既有的 `parseTestsetUnknownIdsTruncatedAt20` 是 **25** 个未知 ID ⇒ `> 20` 与 `>= 20` **同真**。补一例**恰好 20 个**才把「判据里的 20」与「`slice(0, 20)` 里的 20」分开（20 个不加省略号、25 个加且只列 20） |
| **J17** `skipped` 告警判据换成 `> 1` | `parseTestsetSingleSkippedRow` | 既有的 `parseTestsetBlankQuerySkipped` 跳过 **3** 行 ⇒ `if (skipped)` 与 `if (skipped > 1)` **同真**。补一例**恰好 1 行**才分得开（JS 的真值判 vs 计数比较） |
| **E03** `rejection` 不再要求 `negatives` 非空 | `runEvaluateNoNegatives` | 既有语料的测试集**都含负样本** ⇒ `negatives.length ? rejectionSweep(...) : []` 的**假支**没走过。去掉守卫会让 `recall = negRejected / 0 = NaN` ⇒ `rejectRecall` 变 `null`、`thresholds` 变非零，`summary.rejection` 与 `summary.negativeTop1` **双双从 `null` 变成对象** |
| **F04** `hi` 用 `Math.floor` 而不是 `Math.ceil` | `rejectionSweepFractionalHiBounds` | 既有几例的最高分都是**两位小数** ⇒ `max * 100` 经 IEEE 舍入后**恰好是整数**（`0.9 * 100 === 90`）⇒ `ceil` 与 `floor` 同值。补一例**四位小数**（`round4` 的真实产物形状）：`0.1234 * 100 = 12.34…` ⇒ `hi = ceil(12.34) + 1 = 14`（8 档、最后一档 `0.14`），换成 `floor` 少一档（7 档、`0.13`） |
| **B01** `libraryIdx` 去掉 `break`（一个条目多列命中会重复入库） | `runEvaluateMultiFieldLibraryMean`（**新语料 MF1**） | ⚠ **这一条最值钱**：开工包以为 EV1 的宽库那一对就是照妖镜，**实测不是**——`extractTexts` 的 `byText` 是**按行（按 ID）**建的（`texts.js:216`）⇒ C1 的「人工客服」是 H 的 `问题` 与 I 的 `答案` **两个各自单列**的 item，`fields` 都只有**一个**元素 ⇒ `librarySet.has` 各命中一次，**去不去 `break` 产物完全一样**。要造出 `fields` 有两个元素的 item，必须**同一个 ID 的两列写同一条文本** ⇒ 新语料 **MF1**。⚠ 且**只有 `topkMean` 观测得到**：`max` 与位置无关；`vote` 下 A 两例都拿满 `aggregateK` 票（用 Node 副本把 `filter` 换成 `flatMap` 模拟「去掉 break」实测：`vote SAME? true`、`topkMean SAME? false`） |

**6 条可证明等价（ⓒ）**——都给了「按产物证明」的判据，**不去改语料硬凑红**（纪律 3）：

| 变异体 | 判据 |
| --- | --- |
| **A04** `top1Name` 去掉 `\|\| ''` | `names` 由 `rec.name \|\| ''`（Node）/ `orEmpty`（Java）建 ⇒ 值**恒为字符串**；且 `top1.id` 来自 `cands` ← `libraryIdx` ← `items`，而 `items` 的每个 `id` 都出自 `extracted.ids` ⇒ **恒在 `names` 里** ⇒ `names.get(id)` 永不为 `null`，兜底**不可达**（与 V3b-4 的 **R29** 同一条判据） |
| **A05** `cands.sort` 的裸减法换成 `Double.compare` | 两个前提：① `cosineToRows` 的累加器是 `let s = 0`（**+0** 起）⇒ `+0 + x` **永不产生 `-0`** ⇒ 余弦**恒非 `-0`**；② `buildDataset` 对零范数**直接抛错**、`cosineToRows` 又 clamp 到 `[-1, 1]` ⇒ **恒非 NaN**。于是 `b.s - a.s` 既非 NaN 也非 `-0` ⇒ 裸减法与 `Double.compare` **同号恒等**（两者只在 NaN 与 `-0` 上分道）。⚠ 与 V3b-4 的 **R27** 同源，但那处只用到「恒非 NaN」，这里**多用到「恒非 `-0`」**——红线 #6 的口径因此仍然照抄，只是这一处**当前不可观测** |
| **G03** `f1` 的 `precision` 真值判换成 `!= null` | 两支只在 `precision === 0` 上分道，而那一档 `round4(2 * 0 * recall / (0 + recall \|\| 1))` = `round4(0)` = **0** = else 支的 `0` ⇒ **恒等**（真值判把 `0` 与 `null` 归成一支，`!= null` 把 `0` 交给公式，而公式在 `p = 0` 时也给 0） |
| **G04** `f1` 的分母去掉 `\|\| 1` | 进这一支的前提是 `precision` **为真** ⇒ `precision > 0`；又 `recall = negRejected / negatives.length ≥ 0` ⇒ `precision + recall` **恒 > 0** ⇒ 兜底**不可达** |
| **I01** `ID_SEP.split(cell, -1)` 换成默认 `split` | 两者的差只在**尾随空串**，而紧接着的 `.map(trim).filter(Boolean)` 会把空串**全部丢掉** ⇒ 产物恒等。⚠ 但 `-1` **仍必须留着**：它是「尾随分隔符」这一档在 Java 侧的**唯一可观测性来源**（Java-only 断言 11 钉的就是它），删了以后一旦有人把 `filter` 换掉就会**静默**分叉 |
| **J04** `jsStringOf` 的 `undefined` 支返回 `"null"` | 唯一消费者是 `hasNonBlankCell` 的 `isEmpty()`，而 `"undefined"` 与 `"null"` **都是非空串** ⇒ 对所有入参恒等。⚠ 与 **J05**（`null` 支写成**空串**）**方向相反**：那条把「非空」改成「空」⇒ **RED**，这条只是把一种非空字面量换成另一种 ⇒ **ⓒ**。判据仍是「入参能不能取到让**产物**变形的值」 |

⚠ **N01 由 ⓒ 转 RED**（台账 **#256** 的预言**兑现**）：`BY_ID_COLUMNS.accuracy` 去掉 `pct`
现在会让 J4 的 `evaluateDetailDisplayProjection` 变红——`display` 走 `get ? get(r) : r[key]`
而**不过** `csvCell` ⇒ `null` 与 `''` **可区分**。同一条变异在 K 段（只有 CSV 一条路径）上是 ⓒ，
在 J 段是 RED ⇒ **「同一条 getter 有几条消费路径」决定了它可不可观测**，这正是 #256 那句
「`pct` 仍必须照抄，因为 `evaluate.js:167` 的 `oosById` 也 `concat` 它」的兑现。
**N02**（`pct` 的 `null` 支返回 `null` 而不是空串）本轮也是 **RED**（K 段的 CSV 路径直接照到）。
⇒ V3b-5 留下的 3 条 ⓒ 现在只剩 **I02** 一条。

⚠ **两条夹具缺陷（台账 #259）**——都不是「Java 写错」，而是「golden 合法却什么都没观测到」：

1. **生成器的投影写了个不存在的键**：`runEvaluateWideLibraryVote` 的投影原本是
   `judged: result.summary.judged`，而 `runEvaluate` 用 `...judged` **展开** ⇒ 产物上压根
   **没有** `judged` 这个键 ⇒ `assertNoUndefined` 抛错 ⇒ 这一例被记成一条 **`throws` 用例**
   （golden 里 `throws.message` 是「产物里出现 undefined（…judged）」）。**Java 侧照旧全绿**
   （`assertThrows` 只要求「抛了」），B01 也就照旧绿。⚠ 与 **#245** 同源而**方向相反**：
   那次是 `JSON.stringify` **静默丢键**、golden 少一个键；这次是**断言把整例改判成 throws**、
   golden 多一条假的错误契约。⇒ **推论**：`throws` 用例的 `message` **必须人读一遍**，
   凡是「产物里出现 undefined」这种**生成器自己的**文案混进 golden，就是投影写错了
   （真 Node 错误文案不会长这样）。修法是投影改成 `summary: result.summary`（十九键整份）。
2. **B01 在 C1 上结构性不可观测**（见上表最后一行）⇒ 补新语料 **MF1**。
   ⚠ 教训是「**同一条文本出现在两列**」这句话有**两种读法**：跨 ID（`extractTexts` 会分成
   两个 item）与**同一个 ID 的两列**（才会合成一个 `fields` 两元素的 item）。开工包按前一种
   读法选的语料，白跑一轮。

#### 本批的 Java-only 断言 12 个（`VectorQaEvaluateTest`，累计 **94 → 106**）

① 三张列定义表**逐层不可变**（源表 `OOS_COLUMNS` / `OOS_BY_ID_COLUMNS` / `OOS_REJECT_COLUMNS`
**与** `widen` 抬进 `DETAIL_COLUMNS` 的三份副本都要钉，⚠ 这条正是 #256 的教训）+
`COLS` / `ID_SEP` / 九个文案与阈值常量的字面值；② `detailColumns` 对**未知表名**要抛
`IllegalArgumentException` 且文案**含三个表名**，`detailCsv` ≡ `VectorQaCsvExport.toCsv`；
③ `oosById` 的前 **10 列与 `VectorQaCsvExport.BY_ID_COLUMNS` 是同一批实例**（`isSameAs`，
含 `widen` 的副本）+ `Column` 的 `get` / `plain` **恰有一个非空**（**3 getter / 32 plain / 35 列**）；
④ `Testset.earlyExit` 只有**四个键**且 `sheet()` / `stats()` 为 `null`，正常支**六个键**；
⑤ 四参重载 ≡ `Opts.EMPTY`（`equivalenceGroups` / `excludedIds` / `onProgress` 全 null）；
⑥ 负样本 **17 键**（`excludedExpected()` 为 `null`）、正样本 **21 键**且 `excludedExpected`
**紧跟** `rank`、两者差集恰是那四个键；⑦ **NaN ⇒ `rejectionSweep` 早退成空表**
（⚠ golden **造不出**这一支：`top1Score` 只可能是数字或 `null`）+ 返回值**不可变**；
⑧ `top1Score` 取 `.max`：缺省聚合与 `topkMean` 下与聚合分**全等**、**`vote` 下分道扬镳**
（⚠ **不钉大小关系**——`vote` 的聚合分可以**大于** max）；⑨ `EvalRow` **真满足** `Judged`
（`summarizeJudged` / `byIdAccuracy` / `rejectionSweep` 三处的消费结果与产物一致）；
⑩ `TestRow` 的 **JSON 往返**（`fromJson(toJson(row))` ≡ `row`）；⑪ `ID_SEP.split` 的 **`-1`** 语义
（`'A；'` 要给出尾随空串）；⑫ **四个导出名**（`parseTestset` / `runEvaluate` / `rejectionSweep` /
`detailColumns` + `detailCsv`）是 `public static`、`toCsv` **不在本类**、
**14 个私有辅助**（`firstQuerySheet` / `headerIndex` / `normalizeHeader` / `hasNonBlankCell` /
`jsStringOf` / `splitIds` / `unknownWarning` / `keptIds` / `bestF1` / `coercedScores` /
`nonNullScores` / `orEmpty` / `countBelow` / `coerce`）都是 `private static`。

⚠ 本批**不需要** `JsObjectKeys`：`unknown`（未知 ID 计数）在 Node 侧是 `Map`（恒插入序），
三张明细表的键全来自**常量表**，`summary` / `EvalRow` 的键来自 record 的 `toJson()` 逐键 `put`
⇒ 没有「键来自用户数据」的普通对象。

### 3.37 vector-qa 的**分段向量化**（`tools/vector-qa/embed.js` 整文件：`SEGMENT_SIZE` / `class VectorQaError` / `segmentHash` / `segFile` / `embedAll` / `embedQueries`）的 golden 怎么复算（批次 V5，Phase 4）

复算命令与前几批完全一致（⚠ `--core-out` 与 `--server-out` **都不能省**：省了 `--server-out`，
B 段不重算，漂移门禁会**静默漏掉**那份 40 例的 golden）：

```bash
cd graph-builder-java
node parity/dump-vectorqa.js --node-repo=../graph-builder --work-dir=/tmp/gb-vq5 \
  --core-out=graph-builder-core/src/test/resources/parity/vectorqa-golden.json \
  --server-out=graph-builder-server/src/test/resources/parity/vectorqa-workbook-golden.json
```

产物：core golden **792 → 871 例 / 1217853 → 1426195 字节**，
md5 `ec05d1daf841560548a3f14ce78b83ad` → **`3c4afdadaf853f9e38829234affd3d38`**；
**server 那份 40 例 / 28940 字节 `cmp` 逐字节相同**（md5 仍 `ae45e633a364d398a2b2147e53cbb594`、
机械抽取串仍 **16** 条）。生成器 5989 → **7088 行**（**+1099**，是十一批里加得最多的一次）、
**二十一个顶层段**；机械抽取串 core **81 → 109** 条 / 全工程 **97 → 125** 条。

⚠ **两项「既有语料一字未动」的实证都做过**（照 V3b-3 起的规矩）：
① **子对象比对**——把新旧 golden 的**既有 20 个顶层段**逐个用例对象比，
结果是**既有 792 例逐字未变**，既有顶层键里**只有 `caseCounts` 变了**，
新增顶层键 = **28 个 `embed*Source`** + `embed`；
② **补 6 例时又比了一次**——865 → 871，既有 **73** 个 `embed` 用例**一个没动**
（**只加不改**：`HASH_INPUTS` 与断点种子语料一字未动）。
另做**双跑实证**：换一个 `--work-dir` 重跑，两份输出 `cmp` 逐字节相同
（E 段每例都**真写盘**，双跑是「沙箱有没有泄漏到产物里」的唯一检法）。

#### E 段 79 例的六个分组

| 分组 | 例数 | 钉的是什么 |
| --- | --- | --- |
| **E0** 导出面与常量 | **5** | `module.exports` 的**五个**导出名（`SEGMENT_SIZE` / `VectorQaError` / `segmentHash` / `embedAll` / `embedQueries`）、`segFile` 是**包内私有**、`VectorQaException` 的**九键**形状、`segmentHash` 的两个分隔符（NUL / SOH）与**撞车**行为、`segFile` 的 `padStart(4,'0')` **只补不截** |
| **E2** `embedAll` 正常路径 | **8** | 单段 / 分段**用 `segmentSize` 而不是段长** / 进度事件序列 / **不传 `onProgress`** / 空 `texts` / **嵌套**断点目录会被 `recursive` 建出来 / 断点文件的**逐字节**布局 / `meta` 的**十键键序** |
| **E3** 断点续跑 | **18** | **五项连乘判据**（`saved` 存在 + `hash` 相同 + `model` 相同 + `vectors` 是数组 + 长度相同）的 **1 命中 + 13 种单独不命中** + 段基址 + 统计聚合 + 老文件兼容 + 连跑两趟。⚠ 后 **5** 条是反向验证补的语料 |
| **E4** 错误与取消 | **17** | `EMBEDDING_DISABLED` 在入口 / **三个**可取消点 / `shouldCancel` 的**调用次数** / `shouldCancel` **不是函数**时被忽略 / `EMBED_FAILED` 的**五种**取回形状（空向量 / 非数组 / `undefined` / 首段零长 / 报到**第三段**）/ `DIM_MISMATCH` 的三条（行间 / **插入序** / 与配置）/ `null` 行抛 **TypeError** / 服务返回**多于**段长时 `rows` 被**撑长** |
| **E5** 缓存一致性抽检 | **14** | **只抽 `hitRows[0]`**、**只发一次** `verifyEmbeddingConsistency`、`consistency` 恒**五键**；`ok` 的真值判定（**真值字符串** vs **假值 `0`**）、`reason` 的**五种**不挂法（缺席 / `null` / `''` / `0` / `false`）、`rounded` 的**整数样模板插值**、**没有命中**时 `consistency` 是 `null`、有 `cacheHits` 但**没有 `hitIndexes`** 时也不抽 |
| **E6** `embedQueries` | **17** | **恒按 `SEGMENT_SIZE` 分段**（不受入参 `segmentSize` 影响）、**两道**维度守卫（配置守卫有 `model` 为空 / `expectedDim` 为 `0` / `undefined` / `null` **四个跳过分支**；行守卫把**非数组**也判成 `DIM_MISMATCH`）、**不写盘**（`dirNames` 恒空）、`meta` 的**四键**、`stats` 累加、取消**到不了第二个检查点** |

⚠ **没有一条 `throws` 用例**——这是 E 段与 H / J 两段最大的不同。五个错误码走的是
`embedErrorShape` 那种「把异常**拍成九键对象**」的口径：

| 键 | 来源 | 备注 |
| --- | --- | --- |
| `name` | `error.name` | ⚠ JS 里**恒是 `"Error"`**（`class VectorQaError extends Error` **没设 `name`**）；Java 侧不伪造这个名字，由测试夹具按 JS 口径现算 |
| `ownKeys` | `Object.keys(error)` | ⚠ 只给 **own-enumerable** 的键——`message` 与 `stack` 在 `Error` 上**不可枚举** ⇒ 键集恒为 `[code, statusCode]`，挂了抽检详情时多一个 `consistency` |
| `string` | `String(error)` | ⚠ 因此是 `"Error: <message>"`；**空 message 时不带冒号**（`Error.prototype.toString()` 口径，反向验证 **K15** 钉住） |
| `code` | `error.code` | 缺席走 `@undefined` 哨兵 |
| `statusCode` | `error.statusCode` | ⚠ **JS 默认参数 `= 400`**，所以「没传第三个实参」与「传了 400」在产物上**不可分** |
| `message` | `String(error.message)` | 四条文案**逐字照抄**（见下） |
| `consistency` | `error.consistency` | ⚠ **只有 `CACHE_INCONSISTENT` 会挂**，其余四个码走 `@undefined` 哨兵 |
| `isVectorQaError` | `error instanceof EM.VectorQaError` | ⚠ 为 **false** 时（例如 `null` 行抛的**原生 TypeError**）两侧都要**剥掉** `string` 与 `message`——那是 JS 引擎自带的文本、**不跨语言** |
| `isError` | `error instanceof Error` | 用来把「原生 TypeError」与「完全不是异常的值」分开 |

**四条错误文案**（Node 侧的字面量，Java 侧收在 `VectorQaException` 的 `MSG_*` 常量里）：
① `graph-builder 的 embedding 未启用，请按 graph-builder 的方式配置向量模型 Key`
（⚠ Node 侧在 `embed.js:44` 与 `:114` **写了两遍、不共用常量** ⇒ Java 侧收成**一个**
`MSG_EMBEDDING_DISABLED`，两处的字面量由 golden 逐字钉住）；
② `已取消`（**恒为这两个字**，前端只认 `code`）；
③ `` 第 ${k + 1} 段有文本未返回向量 ``（⚠ **1-based**）；
④ `` 缓存与当前模型不一致（抽检「${texts[r]}」余弦 ${v.rounded}${v.reason ? '，' + v.reason : ''}） ``
（⚠ 那个可选的 `，<reason>` 走的是**真值**判断 ⇒ `reason` 为 `0` / `''` / `false` / `null` /
**缺席**这**五种**都不挂；⚠ `v.rounded` 走**模板插值**，整数样的值给 `"1"` 而**不是** `"1.0"`）。

#### 五条与前几段都不同的编码口径

① **数字入参走 `emNums`**（生成器的 `numToStr`）：`typeof v === 'number'` 走 `outnum`，
数组与对象**递归**下去，其余原样。⚠ 但**参与 JS 真值判定的值绝不能过它**——
数字 `0` 会变成字符串 `"0"`，而 `!!"0"` 是 **true**、`!!0` 是 **false**，真值**反过来**。
E 段踩这条的地方是 `spec.cancelTruthy`（取消回调的返回值）与 `batch.cacheHits` /
`batch.fetched`（会被 `||` 兜底）⇒ 这几个键**原样存**，不过 `emNums`
（这是 V3b-1 立的生成器纪律 ③ 在 E 段的具体形态）。
② **产物侧也过一遍 `emNums`**（`emProject` / `emProjectQueries`），因为 `progress` 事件里带
`done` / `total` 两个数、`partial` 快照里带 `vectors.length`；两份投影各自跟一句
**`assertNoUndefined(projection, 'embed 段产物')`**（生成器纪律 **13**，递归）。
③ **断点文件记的是「原始字节 + 解析结果」两份**（`emDump`）：`names`（`readdirSync().sort()`）
+ `files[]`（每个文件的 `raw` **逐字节**与 `parsed`）。⚠ 之所以要 `raw`，是因为
`writeJsonAtomic` 的**键序与缩进**本身就是契约，而 `.tmp` 中间文件**如果留在盘上**
也必须被抓到（`names` 会多出 `seg-0000.json.tmp`）。
④ **种子是「逐字节写入」而不是「结构化写入」**（`emSeed`）：`seed[{name, raw}]` 直接
`fs.writeFileSync(path.join(dir, item.name), item.raw, 'utf8')` ⇒ **13 种不命中**里那几种
「文件损坏 / 是数组 / 是空文件 / `hash` 大小写不同 / `model` 需要类型强制」的语料
才造得出来（结构化的话会被 JSON 规范化掉）。
⑤ **取消计数器有两种互斥形态**（`emCancel`）：给了 `cancelTruthy` 就**恒返回那个值**
（用来钉「`shouldCancel` 不是函数时被忽略」与「恒真时第一个检查点就抛」），
给了 `cancelAt` 就**第 N 次调用起返回 true**（用来钉**三个可取消点各自**的位置），
两个都没给就 `fn === undefined`（用来钉 `typeof shouldCancel === 'function'` 那半边）。
⚠ 两种形态**都不能**过 `emNums`（见 ①）。

#### 语料注入：`VectorQaEmbeddingPort` 存在的唯一理由

E 段那 **34 例**错误 / 取消 / 抽检路径（E4 17 + E5 14 + E6 里的 3 例取消与守卫）
要逐字复现「**第 N 次调用抛错**」「**第 M 次调用后取消**」「`stats` 的**键序**」，
而生产的 `EmbeddingService` 会**真打模型** ⇒ **只有假实现能做到**。
于是原计划里那句「只写适配层，不动内核」被推翻：必须先把 `EmbeddingService`
抽成**三方法**只读接口 `VectorQaEmbeddingPort`
（`embeddingStatus()` / `embedTexts(texts, cache, stats)` / `verifyEmbeddingConsistency(text, vector)`，
与 `embed.js` 那三个调用**一一对应**），再写默认实现 `VectorQaEmbeddingAdapter`（**52 行**，逐一委托）。
⚠ **取消与开关都不是端口方法**：取消是 `VectorQaEmbed.Request` 上的
`BooleanSupplier shouldCancel`（`null` 等价于 JS 的「传了个非函数」⇒ 永不取消），
`enabled` 从 `embeddingStatus()` 的返回体里读 ⇒ **端口面恒等于 `embed.js` 的真实调用面**，
不多切一个方法（多切了假实现就要多演一份，反而与生产分叉）。
⚠ **`VectorQaEmbeddingAdapter` 尚未装配**——V5 **零新 Bean、零新 SPI 注册**，
`docs/04` 的 `@Bean` **19** / Bean 覆盖点 **17** 一个未变；真正注册成 Bean 是 **V7b** 的事。

生成器侧的对位是 `emFake(spec)`：一个 `service` 对象 + 一份 `calls` 调用记录。
三处细节是**契约**而不是便利：
① `embedTexts` 记的**不是**入参向量而是 `{op:'embed', index, texts, cache, optionKeys, statsType}`
——`optionKeys` 钉的是 `{cache:'read', stats}` 的**键序**，`statsType` 钉的是
「`stats` 必须是个**对象**」（`Object.assign(options.stats, …)` 才有意义）；
② `stats` 的回填**只在 `options.stats` 是对象时**发生，且三个键的顺序恒为
`cacheHits` / `fetched` / `hitIndexes`（⇒ `embedAllResumeAggregatesStatsAcrossSegments`
与 `embedAllResumeToleratesMissingStatKeys` 两例钉的就是这个）；
③ 脚本用完还再调一次会 `Promise.reject(new Error('fake: 第 N 次 embedTexts 没有脚本'))`
⇒ **「调用次数」本身成了可观测产物**（`embedAllCancelCallSites` 与
`embedQueriesCancelNeverReachesSecondCheck` 两例全靠它）。

⚠ E 段每例都**真写盘** ⇒ **一例一个 `sandbox(label)`**（`emRunAll` 里
`const dir = reuseDir || sandbox(label)`）。⚠ 「连跑两趟」那一例
（`embedAllSecondRunFullyResumed`）是**唯一**复用同一个 `dir` 的，
它靠 `reuseDir` 参数显式传递，**不是**靠共享全局沙箱。

#### 28 条机械抽取串为什么拆得最细

前几段的抽取串最多 16 条（H 段），E 段一口气 **28** 条，而且是**按语义单元拆**、
不是「一个函数一条全函数体」：

| 抽取串 | 条数 | 钉的是什么 |
| --- | --- | --- |
| `embedExportsSource` | 1 | `module.exports` 的**五个**导出名 |
| `embedSegmentSizeSource` | 1 | `const SEGMENT_SIZE = 100;` |
| `embedErrorClassSource` | 1 | `class VectorQaError extends Error` 的**整段类体**（`code` / `statusCode` / 默认参数 `= 400`） |
| `embedSegmentHashSource` / `embedSegFileSource` | 2 | 两个**模块私有**函数 ⇒ 用例求值走生成器的 **__private 补丁**（在临时副本上追加导出），源码串那一半直接对 `embed.js` 原文做正则抽取 |
| `embedAll*Source` | **16** | `Signature` / `Disabled`（入口守卫）/ `Cancelled`（文案）/ `CheckCancel`（那个闭包）/ `SegmentLoop` / `Report` / **`ResumeGuard`（五项连乘判据）** / `Fetch` / `FailedGuard` / `SavedShape`（`saved` 的**八键键序**：`hash` / `model` / `texts` / `vectors` / `hitIndexes` / `cacheHits` / `fetched` / `at`）/ `RowsFill`（回填下标）/ `HitRows`（段基址偏移）/ `DimGuard` / `Consistency`（抽检的触发条件）/ `Inconsistent`（那条文案）/ `Meta`（**十键键序**） |
| `embedQueries*Source` | **5** | `Signature` / `DimGuard`（配置守卫的四个跳过分支）/ `Loop`（恒按 `SEGMENT_SIZE`）/ `RowsGuard`（行守卫）/ `Return`（`meta` 的**四键**） |
| `embedDisabledCountSource` / `embedCancelledCountSource` | 2 | `EMBEDDING_DISABLED` 与 `CANCELLED` 两条文案在 `embedAll` 与 `embedQueries` 里**各写了一遍、不共用常量** ⇒ 各钉一条，防止「只改一处」 |

⚠ 合计 **1 + 1 + 1 + 2 + 16 + 5 + 2 = 28** 条。
⚠ **为什么不整段抽**：`embedAll` 一个函数就有 **60 行**、内含**三层 try/catch
与两个提前 return**，整段抽取会让「**哪一条守卫变了**」在漂移报告里看不出来
（宿主升级 `embedding-service.js` 时，报告只会说「`embedAllSource` 变了」）。
按语义单元拆之后，漂移时直接指出是 `embedResumeGuardSource` 还是 `embedDimGuardSource`。
⚠ 代价是**正则抽取的锚点变多** ⇒ `extractSource(pattern, label, source)` 不匹配就抛，
28 条里任何一条锚点失效都会在**生成阶段**炸掉，不会静默漏掉。

#### 反向验证：**118 处 → 106 RED + 6 ⓒ + 3 ⓓ + 3「变异面已消除」**（累计 **680 → 798**）

两轮：第一轮 `/tmp/v5b/mut/mutv5.py` **114 处 → 97 RED + 17 GREEN**，
第二轮 `/tmp/v5b/mut2/mutv5b.py` **18 处 → 9 RED + 9 GREEN**
（第二轮的 18 处 = **6 条补语料后复跑** + **3 处 A03 替代变异体** + **1 处 J02b 替代** +
**6 条 ⓒ 复核** + **2 条 ⓓ 复核**；⚠ 其中 **4 处是新的变异体**、**14 处是复跑**
⇒ 本批**不重复计数**：114 + 4 = **118**）。
`TESTS=` 只选 **`VectorQaEmbedTest` 一个同模块 core 类**（每条实跑 **6** 个方法 / **79** 例 /
约 **12 s**，是十一批里**最快的一轮**——E 段的 6 个 `@Test` 各拍一整段，没有跨类顺序问题）。

⚠ **第一轮那 17 条 GREEN 拆成四堆**，这是本轮与 V4 最大的不同。V4 那 16 条里只有
「语料缺口」与「ⓒ」两类，V5 多出**第三类 ⓓ（防御分支不可达）**与**第四类「变异面已消除」**：

**① 6 条语料缺口 ⇒ 补 6 例 golden 后全部转红**（第二轮逐条复跑实测确认，不靠设计意图推断）：

| 补的用例 | 抓住的变异 | 原语料为什么照不到 |
| --- | --- | --- |
| `embedAllResumeMissOnHashCase` | `hash` 比较改成**大小写不敏感** | 既有语料的 `hash` 全小写且**没有一个近似命中**（要么完全相同、要么完全不同）⇒ `equalsIgnoreCase` 与 `equals` 同产物 |
| `embedAllResumeMissOnModelTypeCoercion` | `model` 比较改成**类型强制**后相等 | 既有语料的 `saved.model` 与 `status.model` **同为字符串** ⇒ `String(x).equals(String(y))` 与 `sameNode` 同产物；新语料让一侧是**数字样字符串** |
| `embedAllResumeMissOnVectorsLonger` | 长度判据只留 `isArray` | 既有语料的 `saved.vectors` 要么**不是数组**、要么**长度恰好等于段长** ⇒ 「是数组但更长」这一支从没走到 |
| `embedAllResumeMissOnVectorsObjectSameSize` | 长度判据只留 `size()` | 既有语料没有「**是对象、`size()` 相同、但不是数组**」的种子 ⇒ `isArray` 那半边不可观测 |
| `embedAllResumeHitRowsCarrySegmentBase` | `hitRows` 的下标**不加段基址** | 既有命中语料**只有一段**（`k === 0` ⇒ 基址恒 0）⇒ 加不加都一样；新语料让**第二段**命中 |
| `embedConsistencyRoundedIntegralInMessage` | `rounded` 的**模板插值**改成 `String.format` 之类 | 既有语料的 `rounded` 全是**两位小数**（`0.87`）⇒ 整数样（`1`）那一支的 `"1"` vs `"1.0"` 从没被照到 |

**② 6 条 ⓒ（可证明等价）**，判据都是「按产物证明恒等」，**不去改语料硬凑红**（纪律 3）：

| 变异 | 判据 |
| --- | --- |
| **C07** `saved` 的存在性判据换成 `!= null` | 后续 `saved.get("hash")` 对 `NullNode` **必返回 `null`** ⇒ 五项连乘的第二项**同样不命中**，产物恒等 |
| **C09** `isArray(hitIndexes)` 换成 `truthy(hitIndexes) && isArray(hitIndexes)` | `JsonValues.truthy([])` 为**真**（JS 里空数组是真值）⇒ 合取式与裸 `isArray` **同形** |
| **E05** `actualDim` 取**最后一行**而不是第一行 | 第二个析取项生效时 `dims.size() <= 1` ⇒ **全部行等长**，取哪一行都一样 |
| **J03** `orEmptyArray` 换成 `isArray` 三目 | 入参**只可能是数组或缺失**两种形状（`embedQueries` 的 `rows` 由自己 `push` 建）⇒ 兜底不可达 |
| **J05** `sameNode` 在两侧都不存在时判 `false` | `status.model` **恒存在**（`embeddingStatus()` 的契约）⇒ 那条分支不可达 |
| **J07** `jsString(model)` 换成 `asText()` | `embeddingStatus().model` 的**契约就是字符串** ⇒ 两者对字符串恒等 |

**③ 3 条 ⓓ（防御分支不可达）**——本仓**新立的一类处置**：

| 变异 | 判据 |
| --- | --- |
| **F12** 被抽检文本**越界**的兜底 | `hitIndexes` 由 `EmbeddingService` 保证落在段内 |
| **J04** `orNull` 的**缺键**兜底 | `tools/embedding-service.js:290–307` 的 `verifyEmbeddingConsistency` **四个出口恒含 `similarity` / `rounded`** |
| **J02b** `configuredDim` 缺键时兜 `0` | 同上；且 Node 侧真跑出这些分支产物会带 `undefined` ⇒ **直接撞生成器纪律 13 的 `assertNoUndefined`** ⇒ **结构上不可能入语料** |

⚠ **ⓓ 与 ⓒ 的区别要记清**：ⓒ 是「变异体与原码**在全部可达输入上恒等**」（⇒ 测试没白写，
只是这条变异**不可观测**），ⓓ 是「变异体看守的**那条分支本身不可达**」（⇒ **代码白写了**）。
两者都**不该改断言**，但 ⓓ 还多一条结论。
⚠ **V5 对 ⓓ 的处置是「照抄不删」**：删了就与 Node 的**字节级形状**分叉
（Node 侧那个兜底表达式**在源码里**，`embedAll*Source` 那 16 条抽取串会立刻红），
且 **V7 接线后宿主可能换一个 `EmbeddingService` 实现** ⇒ 防御仍在契约内。

**④ 3 处「变异面已消除」**——本仓**新立的第二类处置**：变异体跑绿的原因**不是**等价、
**也不是**不可达，而是**那段代码在反向验证之前就已经被改掉了**，于是**变异面本身不存在**：

| 变异 | 处置 |
| --- | --- |
| **A03** `segmentHash` 的空值兜底写成 `"undefined"` | **改成与 JS 逐字一致**：`model` 为 null 时靠 **Java 字符串拼接**折成 `"null"`（JS 的 `null + '\u0000'` 就是 `"null\u0000"`）。另补 **A03a / A03b / A03c** 三处**替代变异体**（`texts` 里的 null 折成 `"null"` / 折成 `"undefined"` / 整个跳过），**全 RED**，由新的 Java-only 断言 `assertSegmentHashNullSemantics` 钉住 |
| **A10** `PARTIAL_DIR_NAME` 常量改字面量 | **常量已删**——它与 `VectorQaStore.partialDir` **重复**、**全仓零引用**（Node 侧 `partialDir` 是**入参**，不是常量）⇒ 变异面不存在 |
| **J02** `numberOf` 缺键兜 `0` | **`numberOf` 已删**，`embedQueries` 的 `configuredDim` 直接用 `JsonValues.jsNumber(status.get("dim"))` ⇒ **变异体的行为被采纳为正确实现**：缺键给 **NaN**，与 JS 的模板插值同形（`` `${status.dim}` `` 给 `"undefined"`，而 `JsonValues.jsNumber` 的 NaN 走同一套 `jsnum` 口径）；原先兜 `0` 反而**分叉** |

⚠ **四类处置相加恒等于本批处数**：106 RED + 6 ⓒ + 3 ⓓ + 3 消除 = **118**（累计
680 + 118 = **798** = **763 RED + 29 ⓒ + 3 ⓓ + 3 消除**）。
⚠ **只有第一类需要动 golden**，后三类都是「**据实登记**」。把它们混成一条「等价证明」
会让台账失真：ⓒ 说的是「测试没白写」、ⓓ 说的是「**代码白写了**」、
消除说的是「**代码已经改对了**」。

#### 两条 harness 事故（台账 **#262**）

① **跨 turn 的孤儿扫描进程**。**V3b-5** 那轮的 `python3 /tmp/v3b5/mut/mutv3b5.py`
在**交付之后一直活着**（沙箱内 `ps` / `pgrep` **看不见**它，PID namespace 隔离；
判断存活只能看日志行数是否增长）。用户手工 kill 掉它**阻塞中的 surefire 子进程**后，
它从阻塞里返回、跑完剩下 **89** 处（全 `INVALID`，日志尾巴是 `RED 0 / 89`、`EXIT=0`），
期间**每 25 s 把 `VectorQaCsvExport.java` 还原成它自己那份 22:50 的旧备份**
（668 行、`joinTopk` 还是 `private`）⇒ **core 编译不过**
（`VectorQaEvaluate.java:946` 调它，V4 已放宽成包内可见，7 份文档都这么写）。
发现靠的是**收尾前核对 5 个源文件的 md5**，还原靠的是 `/tmp/v4/mut/backup/` 里那份
**正确的 673 行版**。
⇒ **新立两条纪律**：**(a)** 每批收尾前**必须核对被扫源文件的 md5**
（harness 那道「比对 `backup/*.java`、不一致就 `ABORT`」的闸**只在下一次开跑时生效**，
挡不住「这一轮已经带着变异体交付」——这正是 #257 ① 的同一根因，第二次撞上）；
**(b)** **长任务绝不 `nohup &`**（本轮 nohup 起的扫描随父 shell 僵死、日志 **0 字节**、
源文件停在被变异状态），改用 `exec_command`（`yield_time_ms ≤ 30000`，超时返回 session id）
+ `write_stdin` 轮询（`yield_time_ms` 可到 300000），**在同一 turn 内跑完**。

② **`RED x / y` 计数器的判据写反**。`mutv4.py` 末尾那句统计写成
`line.endswith("RED")`，而实际日志行是 `RED rc=1 ran=7 bad=3` ⇒ **恒假**、计数恒 0
（V4 那一轮的「109 RED」是**人工数日志**得来的，不是脚本算的）。
`mutv5.py` 改成 `startswith("RED")` ⇒ 两轮日志的 `RED 97 / 114`、`RED 9 / 18`
都是**修好之后**的数。⚠ 抄 harness 时要连这个判据一起抄。

#### 本批的 Java-only 断言 2 条（`VectorQaEmbedTest`，累计 **106 → 108**）

两条都在 `assertSegmentHashNullSemantics` 里（**算一个方法、两条断言**），
钉的是 `segmentHash` 的**两个空值口径**——**拍不进语料**：生成器的 `HASH_INPUTS`
全是真值，而 Node 侧真传 `null` 进 `model` 或 `texts`，产物会带 `undefined`
⇒ 直接撞生成器纪律 **13** 的 `assertNoUndefined`。

① `model` 为 `null` ⇒ JS 的 `model + '\u0000'` 把 `null` 折成字面量 **`"null"`**
（**不是** `"undefined"`），Java 的字符串拼接**同形**：
`segmentHash(null, [])` ≡ `segmentHash("null", [])` **且** ≠ `segmentHash("undefined", [])`。
② `texts` 里有 `null` ⇒ `Array.prototype.join` 把 `null` / `undefined` 元素折成**空串**
（`['a', null].join('|')` 是 `"a|"`）：`segmentHash("m", ["a", null])` ≡
`segmentHash("m", ["a", ""])` **且** ≠ `segmentHash("m", ["a"])`
（⚠ 后半个不等号钉的是「**空串元素不会被 `join` 丢掉**」——`["a",""]` 给 `"a|"`、
`["a"]` 给 `"a"`，两者不同）。

⚠ 反向验证的 **A03** 与它的三个替代变异体 **A03a / A03b / A03c** 都由这两条钉住
（四条**全 RED**）。⚠ 这两条是 vector-qa 系列里**第一处「因为纪律 13 而必须走 Java-only」
的断言**——此前的 Java-only 都是因为「golden **结构上**表达不了」（#253 的
`JSON.stringify(NaN)` 折成 `null`、V3b-2 的 NPE 文案不跨语言），
这次是「golden **纪律上**不许表达」（`assertNoUndefined` 会先炸）。
⇒ **推论**：凡是「JS 的 `null` / `undefined` 参与**字符串拼接或 `join`**」的口径，
都只能走 Java-only，别试图造语料。

⚠ 本批**不需要** `JsObjectKeys`：`meta` 的十键、`saved` 的八键、`consistency` 的五键
**全来自字面量对象**（Node 侧就是对象字面量、Java 侧是 record 的 `toJson()` 逐键 `put`）
⇒ 没有「键来自用户数据」的普通对象。

### 3.38 vector-qa 的**计算子进程**（`tools/vector-qa/worker.js` 整文件：`main(dir, runId)` 的四个进程级钉子 + CLI 的三个退出码）的 golden 怎么复算（批次 V6，Phase 4）

复算命令与前几批完全一致（⚠ `--core-out` 与 `--server-out` **都不能省**：省了 `--server-out`，
B 段不重算，漂移门禁会**静默漏掉**那份 40 例的 golden）：

```bash
cd graph-builder-java
node parity/dump-vectorqa.js --node-repo=../graph-builder --work-dir=/tmp/gb-vq6 \
  --core-out=graph-builder-core/src/test/resources/parity/vectorqa-golden.json \
  --server-out=graph-builder-server/src/test/resources/parity/vectorqa-workbook-golden.json
```

产物：core golden **871 → 923 例 / 1426195 → 1743187 字节**，
md5 `3c4afdadaf853f9e38829234affd3d38` → **`5f80e76f7b56b82921fd5d0ed1edbae2`**；
**server 那份 40 例 / 28940 字节 `cmp` 逐字节相同**（md5 仍 `ae45e633a364d398a2b2147e53cbb594`、
机械抽取串仍 **16** 条）。生成器 7088 → **7641 行**（**+553**）、**二十二个顶层段**；
机械抽取串 core **109 → 141** 条 / 全工程 **125 → 157** 条；
夹具 `VectorQaGolden.java` 2938 → **3095 行**。

⚠ **「既有语料一字未动」的实证照 V3b-3 起的规矩做过**：把新旧 golden 的**既有 137 个顶层键**
逐个按 `JSON.stringify`（键排序后）比，结果是**既有 871 例逐字未变**；既有顶层键里
**只有 `caseCounts` 变了**（`total` 871 → 923、新增 `worker: 52`），
新增顶层键 = **32 个 `worker*Source`** + `worker` 段本身，**删除的顶层键 0 个**。

#### ⚠ 原计划那句「子进程不进 golden」在 V6 被推翻了一半

`docs/05-vector-qa-migration-plan.md` §7.1 的纪律 3 原话是「子进程不进 golden，另做真 fork 冒烟」。
**V6 的实测结论是：这句话只对了一半。**

- **能进 golden 的那一半 = `main(dir, runId)` 的业务全过程**。Node 侧那四个「进程级钉子」
  在生成器里全部可以就地替换，于是「进程内跑完一次质检」是**可复现**的：

| Node 的进程级依赖 | 生成器怎么钉住 | Java 的对位接缝（`VectorQaWorker.Options`） |
| --- | --- | --- |
| `process.pid` | 直接读，但值由测试环境决定 ⇒ 换成常量 | `pid()`（`LongSupplier`，缺省 `ProcessHandle.current().pid()`） |
| `process.send` / `process.connected` | 临时给 `process` 装上这两个成员，把消息收进数组 | `channel()`（`Channel`，`null` = 不连） |
| `writeJsonAtomic` | **monkeypatch** `store` 上的这个方法，把「文件 + 载荷 + 键序」记成序列 | `onRunWrite()`（`BiConsumer<Path, ObjectNode>`） |
| `Date.now()` | `FixedDate.now` 钉死，另按回调序号加偏移造节流 | `millis()`（⚠ 与 store 的时钟**刻意分开**） |

  ⚠ 第四个钉子最容易踩：**`millis()` 只管进度节流，落盘的 `startedAt` / `finishedAt`
  走的是 `store.nowIso()`**——两个时钟在 Node 侧就是两套（`Date.now()` vs `store` 的
  `fixedNow`），合并成一个会让「节流窗口」与「时间戳」互相污染，M6 那 7 例立刻失真。

- **进不了 golden 的那一半 = 进程边界本身**：`argv` 解析、三个退出码、`{type:'done'}` /
  `{type:'error'}` 两条 IPC 消息、`console.error(e.stack || e.message)`、
  `process.on('disconnect', () => process.exit(2))`。这一半两侧**各自用本语言的测试钉**
  （Java 侧 = `VectorQaWorkerTest` 的 4 个 Java-only 方法 + `VectorQaWorkerLauncherTest` 全类），
  **真 fork 冒烟四种形态另行实测**，见 `04-integration-guide.md` §8.1。

#### M 段 52 例的六个分组

| 分组 | 例数 | 钉的是什么 |
| --- | --- | --- |
| **M1** 缺件与非法运行记录 | **18** | 全部是 `throws` 例。`if (!run)` 的**四个 JS 假值**（JSON 的 `null` / `0` / `""` / `false`）各一例 + 损坏 JSON + 键缺席 + 三个**真值但非对象**（字符串 / `true` / 数组 / 数字记录）⇒ 三句文案 `运行记录不存在` / `任务数据不完整（缺少 task.json / texts.json / 向量文件）` / `测试集不存在或尚未向量化` **逐字**比 |
| **M2** 库内质检 | **12** | `running` → 十一张明细表 + 相似度矩阵 → `done` 的**键序与产物**；等价组带文件 / 不带文件 / 空组三种；`aggregate` 与 `topK` 的透传；`minQueries` 的两例；重跑同一 `runId` |
| **M3** 库外评测 | **6** | `type === 'evaluate'` 那一支：只出**三张**表、**从不生成矩阵**、抛错时盘上**留着 `running`**（终态没写上） |
| **M4** `excludedIds` | **6** | `new Set` 去重、排除**不存在**的 ID 照样压掉矩阵、`intent` 为 `null` / 空 / 有值三种 |
| **M5** `matrixFile` 三值 | **3** | `fs.existsSync(matrixFile) \|\| excluded.size ? null : matrixFile` ⇒ **只有「首次 + 未排除」才生成**（这就是红线 #12 的最后一处） |
| **M6** 进度节流 | **7** | `done === total \|\| now - lastSent > 500`：恰好 **500ms 不发**（严格 `>`）、被节流吃掉的回调**不推后** `lastSent`、`done === total` 那一项**无条件发** |

#### 观测面 `wkObserve`：20 键 + 1 个可选键

`threw, messages, writes, runIsNull, runKeys, status, startedAt, finishedAt, error, hasPid, pid,`
`detailCounts, summaryKeys, detailFiles, detailLines, matrixExists, matrixLines, matrixText, ticks, files`
——**键序逐字复刻**（Java 侧 `VectorQaWorkerTest.observe` 按同一顺序 `put`）；
`args.fullRun` 时在**最后**追加第 21 个键 `run`（终态运行记录的全文），M 段里有
**2 例**用到（`workerCheckFullRunRecord` / `workerEvaluateBaseline`）。

⚠ 三个键的口径值得单记：
- `error` 用 `'@absent'` **区分「键缺席」与「值为 null」**（终态是 `putNull`，键恒在）。
- `hasPid` 与 `pid` **同时存在**：终态是 `delete run.pid`（键消失）而**不是**置 `null`
  ⇒ `hasPid` 钉「键在不在」、`pid` 钉「值是多少」，少一个都测不出「delete 写成 putNull」。
- `writes` 每条记 `{file, status, keys[, snapshot]}`：**`keys` 是落盘瞬间的键序**，
  这是唯一能钉住「先写 `running` 再写 `done` 时键序怎么变」的面——中途 **12 键**
  （`runId, type, testsetId, status, params, equivalence, intent, createdAt, startedAt,`
  `finishedAt, error, pid`），终态 **13 键**（`…error, summary, detailCounts`，`pid` 被 `delete`）。
  ⚠ `summary` / `detailCounts` 排在 `error` **之后**，因为它们是**新增**键、按 `put` 顺序追加；
  而 `startedAt` / `finishedAt` 是**既有**键（种子里就带 `null`），`put` 不移动既有键的位置。

#### ⚠ 反向验证 130 处 → 124 RED + 5 条可证明等价/不可达 + 1 条变异体自身编译不过

扫描面 = V6 落地的 **7 个源文件**（core 的 `VectorQaWorker` / `VectorQaWorkerMain` /
`VectorQaTexts` / `VectorQaRunParams` / `VectorQaVectors` + server 的
`ForkedJvmVectorQaWorker` / `InProcessVectorQaWorker`），按文件分成七组：
**W 46**（`VectorQaWorker`）/ **M 28**（`VectorQaWorkerMain`）/ **V 3**（`VectorQaVectors`）/
**T 7**（`VectorQaTexts`）/ **R 9**（`VectorQaRunParams`）/ **F 31**（`ForkedJvmVectorQaWorker`）/
**I 6**（`InProcessVectorQaWorker`）= **130 处**。

**第一轮：106 RED + 23 GREEN + 1 INVALID。** 23 条 GREEN 按纪律 3「先怀疑夹具」逐条定性，
分成三类处置：

**① 补断言后转红 —— 18 条（`106 → 124 RED`，逐条复跑验证过 `RED 18 / 18`）**

| 存活变异 | 根因 | 补的断言 |
| --- | --- | --- |
| `W07` `groups` 恒空 | 观测面只比明细表的**行数与文件名**，而等价组改的是**行内容**（留一法的 `status` / `correctId`） | 新增 Java-only 方法 `equivalenceGroupsReachRunChecks`：**差分**——同一份 C1 语料，带 `equivalence.json` vs 不带，断言 11 张表的键集相同且**至少一张字节不同** |
| `W08` `groupsOf` 的 `isArray` 判据取反、`W09` 元素读 `toString`（带引号） | 语料里 `groups` 恒为合法数组 ⇒ 判据取反与 `asText`/`toString` 之别都照不到 | `hydratorsRoundTrip` 里**直调** `groupsOf`：`null` / `MissingNode` / `TextNode` 非数组 / `[[],["A","G"],"J",[1,2]]` 四种 |
| `M01` / `M02` / `M03` 三个常量被就地改文案、改字面量、改退出码 | **测试拿被测常量当期望值**（`isEqualTo(VectorQaWorkerMain.EXIT_FAILED)`）⇒ 常量与断言**一起**跟着错，测试照样绿 | 期望值一律换成**字面量**：`0` / `1`、`"done"` / `"failed"` / `"error"`、`"用法：node tools/vector-qa/worker.js <任务目录> <运行ID>"`、`"任务数据不完整（缺少 task.json / texts.json / 向量文件）"` |
| `M25` `currentParent` 抓不到身份时兜成 PID 1 | `ProcessHandle.current().parent()` 在测试 JVM 里**恒非空** ⇒ 空那一支照不到 | 抽出包内 seam `parentRefOf(Optional<ProcessHandle>)`（`currentParent()` 委托它），直调 `parentRefOf(Optional.empty())` 断言 **`null`**（PID 1 恒活着，一兜底看门狗就永不触发） |
| `V02` `rowOf(null)` 给长度 1、`V03` `rowsOf` 跳过非数组元素 | 这两个方法是 V6 新加的，`VectorQaVectorsTest` **压根没引用**过它们 | `hydratorsRoundTrip` 里直调：`rowOf(null)` 长度 **0**、`rowsOf([[1,2],null,"J",[3]])` **恒 4 行**（跳过会让行号与 `texts` 的下标**静默错位**） |
| `F04` / `F05` / `F06` 启动器条目名、类名、`-Dloader.main` 被改错 | 同上：**fixture 与断言都引被测常量** ⇒ 一起错 | 一律换成字面量（`org/springframework/boot/loader/launch/PropertiesLauncher.class`、`org.springframework.boot.loader.launch.PropertiesLauncher`、`-Dloader.main=com.graphbuilder.core.vectorqa.VectorQaWorkerMain`） |
| `F15` `classPath == null` 时 `-cp` 后跟 `"."` | 语料里 `classPath` 恒非 null | `command(java, null, "", dir, runId)` 断言 `-cp` 后面是**空串**（`"."` 会把子进程工作目录当类路径） |
| `F16` `jvmArgs` 按单个空格切 | 既有断言的空格都是单个的 | `splitJvmArgs("  -Xmx256m   -Xshare:auto  ")` ⇒ **连续空格与首尾空白都不产生空参数** |
| `F21` `launch` 不再 `environment.clear()` | `childEnvironment(inherited)` 是**纯函数**，被测的是它的返回值；而 `ProcessBuilder` 那步「先 clear 再 putAll」**在纯函数之外** | 抽出包内 seam `applyChildEnvironment(ProcessBuilder)`（`launch` 委托它），断言净化后 `keySet ⊆ {PATH, JAVA_HOME, LANG}` 且八个 `CLEARED_KEYS` **一个都不在**、命令行未被动过 |
| `F24` 严格解析退化成宽松解析、`F25` 脏行不再转 stderr | 两个都是 `Forked` 的 **`private static`**，测试够不着 | `tryParse` 提为**包内 static**、抽出包内 seam `handleStdoutLine(String, Listener, StderrCapture)`（`pumpMessages` 委托它）；断言 `tryParse("{\"type\":\"done\"} 尾巴")` **必须 null**（`parseStrict` 拒尾随内容、`Json.read` 只读第一个值）+ 脏行进 `stderr.text()` 且 listener 零消息 |
| `F27` stderr 截断截在前面（丢尾部） | 夹具用 `"y".repeat(100)` 填充 ⇒ **首尾同字**，头截与尾截**结果一样** | 换成可区分的字节块 `"ABCDEFGHIJ" + "y".repeat(90)`，断言 `endsWith("ABCDEFGHIJ")` |

⚠ **这 18 条里有 11 条（`M01`–`M03`、`F04`–`F06`、`M25`、`F21`、`F24`、`F25`）是同一个新根因**：
**「拿被测常量当期望值」的自引断言**。此前各批也大量用 `isEqualTo(SomeClass.CONSTANT)`，
但那些常量本身被**机械抽取串**钉着（改了就与 Node 源码串不符 ⇒ 会红）；
V6 的 `ERROR_USAGE` / `EXIT_FAILED` / `PROPERTIES_LAUNCHER_*` / `LOADER_MAIN_PROPERTY`
**没有对应的抽取串**（Node 侧根本没有 `PropertiesLauncher` 这种东西）⇒ 自引断言在这里
**第一次失去了外部锚**。⇒ **新立一条测试侧纪律**（下称「**字面量纪律**」，⚠ 它**不占**「生成器纪律 1–14」那个编号序列）：**凡是「Java 侧独有、无机械抽取串可对」的常量，
测试的期望值一律写字面量，不许引被测常量。** 另 **5 条**（`W07`–`W09`、`V02`、`V03`）
是「新加的方法没有被任何测试引用」，**3 条**（`F21`、`F24`、`F25`）是「逻辑在 `private`
或 `ProcessBuilder` 副作用里，测试够不着」⇒ 一律**抽包内 seam** 而不是放宽可见性到 `public`。

**② 可证明等价 / 不可达 —— 5 条（登记保留，不补断言）**

| 变异 | 判据 | 类别 |
| --- | --- | --- |
| `W11` `startedAt` 与 `pid` 的赋值顺序对调 | 种子里的运行记录**已含 `startedAt: null`** ⇒ `put` 不移动既有键的位置，而 `pid` 是**新键**、两种顺序都追加在末尾。证据：golden 的 `writes[0].keys` 恒为 `[…, finishedAt, error, pid]` | **ⓒ 可证明等价** |
| `W36` 落盘快照不做深拷贝 | **变异面被夹具吸收**：测试的 `writeEntry` 回调自己就 `payload.deepCopy()`，Node 生成器也是在回调里立即 `JSON.stringify` ⇒ 两侧都拍不到「调用方随后改了那个对象」。⚠ 生产那份 `deepCopy()` **保留**（V7b 的作业登记处可能长期持有节点） | **ⓒ 变异面被夹具吸收** |
| `I05` 线程不是 daemon | 变异体是**加**一行 `thread.setDaemon(false)`，而原码**压根没调** `setDaemon`（继承 surefire / Tomcat 线程的非 daemon 属性）⇒ 空操作 | **ⓒ 可证明等价** |
| `F08` 文件不存在时不判假 | 去掉 `Files.isRegularFile` 守卫后 `new ZipFile(…)` 抛 `FileNotFoundException`（`IOException` 的子类），既有的 `catch (IOException) { return false; }` **已经把它折成 `false`** ⇒ 外部行为不变 | **ⓒ 可证明等价** |
| `F31` cancel 直接 SIGKILL（不等 5 s） | 要抓到它需要一个**忽略 SIGTERM 且跑超过 5 s** 的子进程；这属 **ⓓ 设计抓不到**，已由 `04-integration-guide.md` §8.1 ④ 的**宿主机手工冒烟**覆盖（父死子亡 ⇒ 退出码 **2**） | **ⓓ 设计抓不到** |

**③ 变异体自身编译不过 —— 1 条**

`M19`（把 `doneMessage()` 的 `type` 写成 progress）⇒ **变异体本身编译不过**：
`MESSAGE_PROGRESS` 定义在 `VectorQaWorker`（`:89`）而变异把它当 `VectorQaWorkerMain`
的常量用 ⇒ `ran=0`，harness 判 **INVALID**（⚠ 不计入 RED，也不计入等价——它是**无效变异**）。

⇒ **最终口径：130 处 = 124 RED + 5 条可证明等价/不可达（4 ⓒ + 1 ⓓ）+ 1 条变异体编译不过**；
**累计 798 → 928 处**（**887 RED + 33 ⓒ + 4 ⓓ + 3「变异面已消除」+ 1 无效变异**），
「跑绿先怀疑夹具」累计 **125 → 143**（**+18 = 补断言后转红的那 18 条**；
5 条等价/不可达与 1 条无效变异按 #261 立的口径**不计入**）。

⚠ **本批的 harness 事故记在台账 #266**：`exec_command` 的 session 被回收时，
`python3 mutv6.py` 变成**宿主机上的孤儿进程**继续每 25 s 还原源文件，而沙箱内
`ps` / `pgrep` **看不到它**——这是 #257 ①、#262 ① 之后**同一根因第三次撞上**。
⇒ 纪律：**反向验证扫描必须在同一个 turn 内跑完**（`exec_command` + `write_stdin` 轮询），
**绝不 `nohup &`**。

### 3.39 vector-qa 的 **HTTP 路由面**（`routes/vector-qa.js` 整文件：19 个端点 + 路由表 + 响应外壳 + 双队列状态机）的 golden 怎么复算（批次 **V7 + V8**，Phase 4）

复算命令与前几批**多一个 `--routes-out`**（⚠ 三个都不能省：省了哪一个，那一份 golden 就
**静默不参与**漂移门禁——`verify-goldens.sh` 的命令清单**直接从 README 的 bash 块里抽**，
所以只要 README 那一块写全了，第三份自动进门禁，脚本本身一行没改）：

```bash
cd graph-builder-java
node parity/dump-vectorqa.js --node-repo=../graph-builder --work-dir=/tmp/gb-vq7 \
  --core-out=graph-builder-core/src/test/resources/parity/vectorqa-golden.json \
  --server-out=graph-builder-server/src/test/resources/parity/vectorqa-workbook-golden.json \
  --routes-out=graph-builder-server/src/test/resources/parity/vectorqa-routes-golden.json
```

产物：**新文件** `graph-builder-server/src/test/resources/parity/vectorqa-routes-golden.json`
**182 例 / 471825 字节**，md5 **`b70b488032ccd063d1d799c7241624e6`**，`routes` **一个顶层段**装完；
**core 那份 923 例 / 1743187 字节逐字节未变**（md5 仍 `5f80e76f7b56b82921fd5d0ed1edbae2`）、
**server workbook 那份 40 例 / 28940 字节逐字节未变**（md5 仍 `ae45e633a364d398a2b2147e53cbb594`）。
生成器 7641 → **10374 行**（**+2733**）；机械抽取串 **157 → 250 条**
（core **141** + server workbook **16** + **新增 `routeSources` 的 93 条**）。
Java 侧：夹具 **`VectorQaRoutesGolden.java`（1745 行，新文件）** + **`VectorQaRouteSources.java`（793 行，新文件，93 条抽取串的字面量）**
+ **`VectorQaRoutesEndpointTest.java`（95 行，4 道守卫 + 1 个 `@TestFactory` ⇒ 186 例）**。
⚠ **V8 之后这一行变了**：补 `intParamFoldsEmptyStringToFallback` 与
`taskListItemFoldsFalsyActualDimToNull` 两条 ⇒ **146 行 / 188 例**；
`VectorQaRoutesGolden.java` 的**行数未变**（1745），只把注释里的「三处」改成「四处」
与 §3.30 → §3.39（⚠ 它**在 V8 的扫描面里**，harness 的 `finally` 一度把这两处注释还原掉，
靠 md5 逐一核对才发现 ⇒ **纪律：改了被扫源文件就必须刷新 `/tmp/v8/backup/`**）。

分布（全部实测自 golden 的键集，不是估的）：

| 面 | 例数 | 分组（前缀 → 例数） |
| --- | --- | --- |
| **读面**（端点 1/2/4/11/12/13/14/18 + 路由骨架） | **93** | `route*` 11 / `body*` 5 / `env*` 3 / `tasks*` 14 / `taskDetail*` 13 / `items*` 20 / `export*` 4 / `matrix*` 3 / `suggestEquivalence*` 6 / `internalError*` 2 / `runDetail*` 12 |
| **写面**（端点 3/5/6/7/8/9/10/15/16/17/19 + 维护） | **89** | `createTask*` 14 / `putConfig*` 11 / `putIntent*` 7 / `startEmbed*` 9 / `cancel*` 6 / `createRun*` 13 / `uploadTestset*` 10 / `evaluate*` 4 / `putEquivalence*` 7 / `cloneTask*` 2 / `deleteTask*` 4 / `maintenance*` 2 |
| **合计** | **182** | 状态码 **200×108 / 400×27 / 404×22 / 409×17 / 413×2 / 204×2 / 500×2 / `handled=false`×2**；`bodyKind` **json 173 / csv 5 / empty 2 / none 2**；方法 **GET×106 / POST×45 / PUT×25 / DELETE×4 / OPTIONS×2** |

⚠ 两份名单（`READ_CASES` 93 / `WRITE_CASES` 89）在夹具里是**写死的字面量**，
由 `assertPartition()` 做**双向**守卫（不相交 + 并集与 golden 键序逐一相同）⇒
生成器加一例而 Java 没认领，会红在 `@AfterAll` 的 `assertCovered()` 上，
而不是红在「编译期少写了一个方法」这种看不见的地方。

#### 为什么 L 段是「回放脚本」而不是「回放入参」

前面几段（A/B/…/K）的用例都是「一组入参 → 一个产物」的**纯函数**对拍，`args` 就是全部真相。
L 段不是——一条用例是**一串有状态的动作**（铺任务目录 → 装假件 → 打几发 HTTP → 排空队列 →
再拍观测面），只记最后一发的入参等于把前面九步全丢掉。于是生成器把 `ctx.*` 助手的每次调用
**顺手记进 `args.script`**（⚠ 它是调用的**副产品**、不是手写的第二份真相），
Java 侧的 `VectorQaRoutesGolden.Harness` 照着那份脚本一句一句重放
（同一套 op 词汇表：`bootstrap` / `readyRun` / `readyTestset` / `call` / `settle` / `hang` / `observe`，
同一套假件语义）。**生成器改了用例 ⇒ 脚本变 ⇒ Java 侧不可能「照旧绿」**。

#### ⚠ 四条跨语言取舍（`VectorQaRoutesGolden` 的类注释是它们的正本）

**① 假 embedding 服务的状态是「全局」的、且刻意跨例继承。**
Node 的 `rtEmbed` 是生成器**模块级**变量，`rtCase` 只重置 `rtSpawn` 与 `rtLogs`、
**不**重置 `rtEmbed` ⇒ 一条没装假件的用例会**继承上一条**的 `calls` 与 `spec`
（golden 里 `bodyOver20MbIs413` 之类明明没碰 embedding，`sideEffects.embed` 却是
`[{"op":"status"}]`，就是这么来的）。Java 侧**照抄这个泄漏**：`EMBEDDING` 是**静态单例**，
182 例必须**按 golden 的插入序在同一个 JVM 里连着跑**。
⇒ **这也是本段只有一个测试类的原因**：拆成读 / 写两个类，JUnit 不保证类间顺序，
第 94 例继承到的状态就不对了。读 / 写的划分改由两份写死名单 + `assertPartition()` 表达。

**② 沙箱目录名里的全局序号必须两侧一起归一。**
Node 的沙箱是 `<workDir>/sandbox/<全局计数>-rt-<用例名>`，那个计数是生成器**整轮**累加的
（A…K 段也在用）⇒ Java 侧无从复现。两侧同时把 `sandbox/\d+-rt-` 归一成 `sandbox/rt-`
（`SANDBOX_COUNTER`）。⚠ 归一的**只是目录名里的序号**：任务 ID（`vq-<毫秒>-<随机>`）
两侧都由钉死的时钟 + ticking 随机源给出，**逐字相同**，没有被抹掉。

**③ 子进程的「稍后退出」用延时近似（时间近似，不是语义等价）。**
Node 的假 child 在 `setImmediate` 里跑 worker、发消息、再 `emit('close')`，
而 `rtCall` 的 Promise 是在 `res.end()` 里**同步** resolve 的 ⇒
「响应已发出、子进程还没退」这个先后关系在 Node 是**确定**的。
Java 没有 `setImmediate`，改用 `CHILD_EXIT_DELAY_MS = 120` 的延时退出：
观测面在 `handle()` 返回后立刻拍（≪ 延时），`settle` 的超时又远大于延时
⇒ 同一个先后关系被复现。⚠ 取值必须同时满足「大于一次观测的耗时」与「小于 `SETTLE_SHORT_MILLIS`（400）」。

**④ ⭐ Node 的两级延迟，Java 侧必须分成两种等待（本批最贵的一条洞察）。**
Node 是单线程，假件的两半落在**不同**的延迟级别上：

- **向量化 = 微任务级**：`pumpEmbed` 起的是一条 Promise 链，**任何一次 `await` 都会把它排空**
  ⇒ `uploadTestsetCsvIsAccepted` 的脚本里**一个 `settle` 都没有**、`stateAfter` 却是四个 false。
- **假子进程 = `setImmediate` 级**：整个身子（跑 worker / 发消息 / 发 stderr / 自然退出）
  **以及 `kill` 触发的那次 `emit('close')`** 全在 immediate 队列里，
  **只有走完整整一轮事件循环才推进**——而脚本里唯一会走完一轮的地方是 `settle`
  （外加 `bootstrap` / `readyRun` / `readyTestset` 尾巴上那次 `rtSettle`）。

于是 `cancelQueuedRunWritesCancelledFileAtOnce` 能把「`kill('SIGTERM')` 已发出、子进程还没退」
拍下来（`runActive:true`、`kills:["SIGTERM"]`）：`POST /cancel` 之后那发 GET 的 handler 是**同步**的，
`res.end()` 经 nextTick 就 resolve，脚本一路微任务走到 `observe`，**事件循环一轮都没走完**。
而 `runDetailProgressFromIpcMessage` / `cancelRunningRunSendsSigtermAndWritesCancelled`
都**有** `settle` ⇒ 消息与退出都落了地。

Java 侧对位成**两种等待**：`call` 之后只等**向量化**一侧静默
（`DRAIN_AFTER_CALL_MILLIS = 250`，见 `drainEmbeds()`），**运行那一侧一律留给 `settle`**；
子进程的退出（自然的与被 `kill` 的）**统一**延时 `CHILD_EXIT_DELAY_MS`。
⚠ 两条不变量已按 golden **全量核过**：凡 `stateAfter` 非静默的 **16** 例，脚本里必有 `hang` 或 `neverExit`；
凡子进程自然退出的例，`launch` 与 `observe` 之间必有一次 `settle`。
⇒ 反向验证的 `V8-H01`…`V8-H05` 五条就是**专门打这两种等待**的（把它们改坏必须红）。

#### 观测面：11 个基础键 + 至多 6 个附加键，键序参与比对

每例**恰好一个** `final:true` 的 `observe`。11 个基础键**逐字按这个序**：
`method, url, handled, status, headers, bodyKind, body, bodyKeys, filesAfter, stateAfter, sideEffects`；
500 那一档另折出 `errorMessageScrubbed`（`scrubMessage` 命中的现场才出现）。
附加键（`extras`）按需出现：`taskJsonAfter` / `taskFileAfter` / `runFileAfter` /
`runParams` / `taskFileUnchanged` / `logLineCount`。
⚠ 三个附加键**改过名**（生成器里叫 `taskJson` / `taskEquivalence` / `runFile`）——
加 `After` 后缀是为了在观测面里一眼分清「这是**盘上事后**的那一份」，
改名同时发生在生成器与夹具两侧，golden 里存的是**改后**的名字。
⚠ 结构化的一面**全是 `JSON.stringify` 之后的字符串**（与生成器的 `compact()` 同口径）
⇒ **「键序」也参与比对**，这是 L 段能钉住 `{...task, activity}` 那种「追加在末尾」契约的原因。

#### 假件语义：`script` 里的 child spec 分布（182 例实测）

| spec | 例数 | 语义 |
| --- | --- | --- |
| `{neverExit}` | **8** | 进度消息与 stderr **照发**、**只挡退出** ⇒ 「运行中的作业」能被观测到（`runDetailProgressFromIpcMessage` 那几例全靠它） |
| `{runWorker}` | **5** | 真跑一次进程内计算（`itemsOnEvaluateRunUsesEvaluateTables` / `itemsUnknownCheckOnEvaluateRunListsThreeTables` / `exportOnEvaluateRunFileNameSaysOutOfLibrary` / `createRunRecordsEquivalenceSnapshot` / `evaluateCreatesEvaluateRun`）⇒ 「子进程结果与进程内直接计算一致」这条 Node 测试的断言在 golden 里是**产物级**的 |
| `{messages, neverExit}` | **2** | 只发 IPC 进度、不退出 |
| `{code, stderr}` | **1** | 退出码 1 + stderr 尾行进 `run.error`（`createRunChildExitCodeOneWritesStderrLastLine`） |
| `{code, signal}` | **1** | 被信号打死 ⇒ `run.error` 写**信号名**而不是退出码（`createRunChildSignalWritesSignalName`） |
| `{spawnThrows}` | **1** | `spawn` 当场抛 ⇒ `run.status` 直接 `failed`（`createRunSpawnThrowsWritesFailed`） |
| `{ignoreSigterm, neverExit}` | **1** | SIGTERM 无效 ⇒ 删除路径必须升级到 SIGKILL（`deleteTaskEscalatesToSigkillWhenSigtermIgnored`） |

⚠ `neverExit` **只挡退出**、`ignoreSigterm` **只挡 SIGTERM**，两个旗标**正交**——
把它们的语义搞混会让「取消运行中」与「删除运行中」两条路径同时失真。

#### 擦除口径与「合法却什么都没观测到」的防线

- `rtScrubLog`：日志行里的**时间戳、任务 ID、耗时、PID** 一律擦成占位符 ⇒ `logLineCount`
  与擦后的文案参与比对，而**具体数值不参与**（`maintenancePrunesExpiredAndLogsOneLine`
  钉的是「**一行**」这个事实，不是那一行里的毫秒数）。
- `assertNoUndefined`（生成器纪律 **13**）在 L 段**照旧生效**：观测面的每个字符串都是
  `JSON.stringify` 的产物，任何 `undefined` 混进去都会让整例变成一条 `throws` ⇒
  按 #259 立的读盘纪律，`throws` 用例的 `message` **必须人读一遍**。

#### ⚠ 反向验证 92 处 → 86 RED + 2 条可证明等价（ⓒ）+ 4 条无观测点（ⓓ）（累计 **928 → 1020**）

扫描面 = V7 落地的 **13 个源文件**：server 的 `VectorQaService` / `VectorQaJobRegistry` /
`VectorQaRouter` / `VectorQaController` / `VectorQaRouteContext` / `VectorQaMaintenance` /
`DataPaths` / `GraphBuilderProperties` / `GraphBuilderServerConfiguration` /
`ForkedJvmVectorQaWorker` / `InProcessVectorQaWorker` + core 的 `VectorQaDetailRows`
+ **夹具** `VectorQaRoutesGolden`（⚠ 本仓第一次把**测试夹具**也列进扫描面：L 段的时序与
沙箱归一全在夹具里，它写错了一样会让 182 例「合法却错」）。按文件分九组：
**C 5**（`VectorQaRouteContext`）/ **S 20**（`VectorQaService`）/ **J 18**（`VectorQaJobRegistry`）/
**R 9**（`VectorQaRouter`）/ **T 3**（`VectorQaMaintenance`）/ **H 6**（`VectorQaRoutesGolden`）/
**L 10**（两个 `VectorQaWorker` 实现）/ **G 9**（`DataPaths` / `GraphBuilderProperties` /
`GraphBuilderServerConfiguration`）/ **D 12**（`VectorQaDetailRows`）= **92 处**。

⚠ **本批跑了三轮才收敛**，这也是本仓第一次「同一批变异跑三遍」：

- **第一轮**（按面分派，`mutv8.py`）：**74 RED + 18 GREEN**。
- **第二轮**（那 18 条**全部改用全面复跑**，`mutv8all.py` = `-pl graph-builder-server -am`
  **不带 `-Dtest`**，同时解析 core 与 server 两个 surefire 目录）：**2 条转红**
  （`V8-G05` / `V8-D10`）⇒ 16 条 GREEN。
  ⇒ **新立一条纪律**（下称「**测试面纪律**」）：**「GREEN 先怀疑测试面选窄了，再怀疑夹具」**。
  `V8-G05`（`worker.jvm-args` 的 **Java 字段缺省值**）第一轮只跑
  `ServerConfigurationWiringTest` 的 **5** 例，`V8-D10`（`jsonValue` 的 null 支改 `MissingNode`）
  只跑 `VectorQaDetailRowsTest` 的 **8** 例；换成全面复跑之后，一个被
  `inProcessFailureWritesTerminalRun` 抓住、一个被 L 段的 `routes` 对拍抓住。
  ⚠ 这两条**不是**「夹具缺例」，是 harness 的 `EXPECT` 选窄了——与 V2b 撞过的
  「reactor 停在 core ⇒ server 报告不生成」是**同一类错误的第三面**（那一面是「假 INVALID」，
  这一面是「假 GREEN」）。
- **第三轮**（补断言 + 改判测试面之后复跑 12 条）：**12 条全部 RED**（`RED 12 / 12`）。
  ⚠ 其中 `V8-D09` / `D10` / `D11` 三条在 `-pl server -am` 的 reactor 下被 harness 打成
  `COMPILE-RED`——core 一红 reactor 就停、server 的报告压根没生成 ⇒「5 个类都 `tests>0`」
  那条覆盖判定不成立。改用 `detail` 面单跑之后是干净的 `RED 3 / 3`，凶手都是新加的
  `jsonValueCoversAllFourBranches`。

⚠ **本轮最值钱的一条教训是「跑红也要先怀疑夹具」**：第二轮里 `V8-G05` 那条 RED 的凶手
`inProcessFailureWritesTerminalRun` **根本不是被变异体打红的**——它是一条**竞态 flaky 用例**
（同一份**未变异**的源码单跑 **8** 次挂 **2** 次，且两次挂在**不同**的断言行上：`:255` 与 `:345`，
这正是「不是变异体干的」的指纹）。根因在 **V6** 的代码里：`InProcessVectorQaWorker.InProcess`
的 `await()` / `exit()` 挂在 `finished` 闩上，而 `alive()` 挂在 `thread.isAlive()` 上
⇒ 闩在 worker 主体的 `finally` 里落下、线程还要再过一会儿才真死，于是「`await()` 已经带着
退出码返回了、`alive()` 却答 `true`」。fork 版没有这个窗口（`Process.waitFor()` 返回即
`isAlive() == false`）⇒ 修法是让**三个方法挂在同一个栅栏上**（`alive()` 改成
`finished.getCount() > 0`），改完 **14 / 14** 单跑全绿。
⇒ **纪律**：一条 RED 必须能说出「**是哪个断言、为什么这个变异会让它红**」；说不出来就先怀疑
flaky（判据：**同一份未变异的源码连跑几次**，或**换一个不相干的变异看它是否照样红**）。
⚠ 连带后果两条：① `V8-L10`（`InProcess.alive` 取反）的锚点必须跟着改写成新实现
（`return thread.isAlive();` → `return finished.getCount() > 0;`），否则 `--preflight` 直接 BAD；
② harness 的 `finally` 是**按备份还原**的，而备份是开跑前拍的 ⇒ **补断言期间被改过的源文件
必须同步刷新备份**（本轮 `VectorQaRoutesGolden.java` 的 §3.30 → §3.39 注释就被还原过一次，
靠 md5 核对发现）。

**① 补断言 / 改判测试面后转红 —— 12 条（`74 → 86 RED`）**

| 存活变异 | 为什么原来照不到 | 补的断言 |
| --- | --- | --- |
| `V8-C05` `Json.parseStrict` 换成宽松的 `Json.read` | L 段唯一的坏 JSON 语料 `bodyInvalidJsonIs400` 喂的是 `"{"`，两种解析器**都抛**；两者唯一的可观测差别是**第一个值之后的尾随内容**，语料里没有 | `VectorQaControllerTest.bodyRejectsTrailingContentAfterFirstValue`：喂 `{"a":1} {"b":2}` ⇒ 仍 400「JSON 请求体无效」，并对照「只有一个值时照常解析」⇒ 钉的是「**只**在尾随内容上更严」 |
| `V8-S07` `intParam` 的空串不回落缺省 | 两个调用点的 `low` 都是 **1**，而 `Number('') === 0 < 1` ⇒ 早就回落了，那一支在当前语料上**冗余**；但它是 `intParam` 的 javadoc 明写的契约 | `VectorQaRoutesEndpointTest.intParamFoldsEmptyStringToFallback`：`intParam("",5,0,10) == 5`、`null` 同、`"0"` 落在区间内**不**回落、`"999"` 越界**回落缺省而不钳到边界** |
| `V8-S15` `taskListItem` 的 `actualDim` 不把假值折 `null` | golden 里 4 处 `"actualDim":null` 全走「键**缺席**」那条路（`startEmbed` 写的 embedding 压根没有 `actualDim`），而缺席时 `falsyToNull(null)` 与 `set(k,null)` **同样**写出 `null` ⇒ 不可区分；「键在且值是 0」也无语料（`confirmFields` 的 `!preview.uniqueTexts` 守卫 ⇒ `actualDim ≥ 1`） | `…taskListItemFoldsFalsyActualDimToNull`：手造「键**在**、值是 `0`」⇒ 断言**键仍在**（`\|\| null` 不是删键）且**值是 `null`**，再对照 `3` 原样保留 |
| `V8-T02` `start()` 的定时器不装 | `scheduled()` 是 public，但 **routes 面从不读它** | `ServerConfigurationWiringTest.vectorQaWorkerKnobsReachTheLauncherAndMaintenanceStarts`：容器起来后断 `maintenance.scheduled()` 为真（`finally` 里 `stop()` 收干净） |
| `V8-G03` `vectorQaTasksDir()` 不 `normalize()` | ⚠ **走容器永远照不到**：实测 Spring Boot 的 binder 在 `String → Path` 时**自己就归一过了**（`/a/elsewhere/../nested` 绑进来是 `/a/nested`；用 `Binder` + `MapConfigurationPropertySource` 单独跑过一遍实证）⇒ 第一版断言走 `ApplicationContextRunner`，照样 GREEN | 同一条用例改成**直接构造 `DataPaths`**（绕开 binder）：override 与缺省**两支**各喂一份带 `..` 的 `data-dir`。⚠ `normalize()` **不是白写的**：形态 B 里宿主用 Java 代码 `setDataDir(Paths.get("a/../b"))` 时靠它 ⇒ 照抄不删 |
| `V8-G05` / `V8-G06` 两个 worker 旋钮的 **Java 字段缺省值** | 既有用例断到的那份字面量来自 `application.yml`（`${VECTOR_QA_WORKER_JVM_ARGS:-Xshare:auto …}` / `${VECTOR_QA_KILL_WAIT_MILLIS:5000}`）——**yml 盖住了字段初始化值**；而**形态 B 不加载本仓 yml** ⇒ 那时生效的就是字段缺省 | `…vectorQaWorkerDefaultsLiveInJavaToo`：`new GraphBuilderProperties()` 直接断字段缺省（⚠ 期望值按 V6 的**字面量纪律**写死字面量、不引被测常量），顺带断 `vectorQa.dataDir` 字段缺省是 `null` |
| `V8-G07` 启动器 Bean 忽略两个旋钮 | 既有用例只断到 **properties 那一层** ⇒ Bean 里写死一组常量也照样绿 | 同一条 wiring 用例用 AssertJ `extracting("jvmArgs","killWaitMillis")` **反射读私有字段**，断两个旋钮**真的传进了 `ForkedJvmVectorQaWorker` 的构造器** |
| `V8-G09` `vectorQaMaintenance` 去掉 `initMethod` | 既有用例只断「Bean 在」 | 同上那条用例断 `scheduled()`——那是 `initMethod="start"` **跑没跑过**的唯一可观测面 |
| `V8-D09` `jsonValue` 的数字不走 `jsNumber` | 14 张表的语料里，数字那一支的产物**恰好都过 `csvCell`**（CSV 那半另有口径），`display` 那半的整值样本照不到 `DoubleNode`（`3.0`）与 `JsNumberNode`（`3`）的差别 | 新增 `VectorQaDetailRowsTest.jsonValueCoversAllFourBranches`：`jsonValue(3.0)` → `"3"`、`Integer 3` 同、`0.5` → `"0.5"`、`1e21` → `"1e+21"`（红线 #1） |
| `V8-D11` `jsonValue` 的布尔支写成字符串 | ⚠ **14 张表的列定义里没有一个 getter 交出裸 `Boolean`**（唯一的布尔字段 `OutlierRow.looWrong` 在 `outliers` 的列里已被 getter 翻成「是 / 否」文案）⇒ 走 `display` 的语料断言**结构上碰不到**这一支 | 同一条新用例：`jsonValue(Boolean.TRUE)` 必须是 `BooleanNode`、`Json.write(jsonValue(false))` 是 `false` 而不是 `"false"`。⚠ 为此把 `jsonValue` 从 `private static` 抽成**包内 seam**（纪律同 V6 的 `tryParse` / `parentRefOf` / `handleStdoutLine`，**不是**放宽到 `public`） |

⚠ `V8-D10`（null 支改 `MissingNode`）**不在上表**——它**没补断言就转红了**：第二轮全面复跑时
被 L 段的 `routes` 对拍抓住（`detailOf` 的响应里那个键会**整个消失**，而 Node 的
`v === undefined ? null : v` 是「键恒在、值是 `null`」）。上面那条新用例把它的**四个支**
一次钉死（`isInstanceOf(NullNode.class)` + 「`NullNode` 不会让键消失」+ 兜底支的
`String.valueOf`），属于**加固**而不是补漏。

**② 2 条 ⓒ（可证明等价 / 变异面被上游吸收）**

| 存活变异 | 判据 |
| --- | --- |
| `V8-T01` `start()` 不再 `reconcileAll`（改成只 `prune()`） | **变异面被观测路径吸收**：`reconcileAll` 的唯一观测点是 `GET /tasks`，而那一条路由**自己**就先 `prune()` 再逐任务 `reconcileTask(t)`（**且会落盘**）⇒ 启动时做不做同一件事，`taskJsonAfter` 与日志行数都不变。⚠ 仍**照抄不删**：真机上的差别是「服务起来到第一个 `GET /tasks` 之间，盘上遗留的 `running` 记录有没有被回收」，而这一段**没有语料**（L 段每例都是「起服务 → 立刻打路由」） |
| `V8-G04` `setDataDir` 不再把空串折成 `null` | **Spring Boot 的 binder 对非 `String` 类型把空串折成 `null`**：既有用例 `vectorQaDataDirFallsBackUnderDataDir` **已经**断言「空串折 null」却照样绿 ⇒ setter 收不到空串，`isEmpty()` 那一支在**容器路径上是死支**。⚠ 仍照抄不删：形态 B 里宿主用 Java 代码 `setDataDir(Paths.get(""))` 时靠它（与 `V8-G03` 是同一类判据——**「容器路径」与「直接调用路径」的可观测面不一样**） |

**③ 4 条 ⓓ（无观测点）**

| 存活变异 | 为什么钉不住 |
| --- | --- |
| `V8-J03` `activityOf` 的 `queued` 恒 `true` | 实测 golden 的 **21 处 `activity`** 里 `runs` **恒为 `[]`**（`stateAfter` 另有 **8** 例 `runActive` / `runQueue` 非零，但那些例观测的**不是详情面**）⇒ `queued` 这个值压根不进产物。要钉它得让某一例在「队列里排着一个 run」的时刻打 `GET /tasks/:id` |
| `V8-L09` `InProcess.terminate()` 变空操作 | 协作式中断，唯一效果是给 `"vector-qa-worker-in-process"` 线程发 `interrupt()`；语料作业一次跑完 ⇒ `terminate` / `destroy` / `cancel` **从没在线程活着时被调用过**。要钉它得给 `InProcessVectorQaWorker` 加一个「可阻塞作业」接缝（⚠ 与 V6 那条 `F31`「cancel 直接 SIGKILL」是同一个面） |
| `V8-H03` 夹具：自然退出不再延时 | 改的是**夹具** `VectorQaRoutesGolden` 的 `CHILD_EXIT_DELAY_MS`，不是被测代码。跑绿**不等于等价**：那个延时是「**两级延迟**」取舍（本节上面第 ④ 条）的实现，去掉它只是把竞态窗口关小、让判定变得**不稳定**（正是本轮 `inProcessFailureWritesTerminalRun` 那类 flaky 的温床） |
| `V8-H04` 夹具：kill 触发的退出不再延时 | 同上 |

⚠ 4 条 ⓓ **都不改断言、不删代码**：`J03` / `L09` 要新增语料或新接缝（会让 golden md5 变），
`H03` / `H04` 是夹具时序面——「跑绿」在这里**不是**判据。
⚠ 另记一条 **harness 事故**（台账 **#270**）：本轮**没有**出孤儿进程（全程在同一个 turn 内
用 `exec_command` + `write_stdin` 轮询跑完），但**宿主机上两个前一晚 `nohup` 起的
`VectorQaCsvExportTest` surefire 孤儿**（各吃 95% CPU、load 5.7）是用户手工 kill 掉的
⇒ #257 ① / #262 ① / #266 ④ 那条纪律**第四次被验证**：`nohup &` 起的 mvn / surefire
在沙箱内 `ps` **看不见**，只能靠宿主机处置。

**账面**：累计 **928 → 1020 处** = **973 RED + 35 ⓒ + 8 ⓓ + 3 处变异面已消除
+ 1 处变异体自身编译不过**；「跑绿先怀疑夹具」累计 **143 → 155**（本轮 **12** 条：
**2** 条靠改判测试面、**10** 条靠补断言）；测试例数 **1961 → 1968**（core **1399** +
server **569**，测试类仍 **178** 个）；三份 golden 的 md5 **逐字未变**。

### 3.40 vector-qa 的**父进程关停面**（`VectorQaMaintenance` 的 shutdown hook + `VectorQaJobRegistry.cancelAllInFlight()`）怎么反向验证（批次 **V8b**，Phase 4）

⚠ **这一面刻意不进 golden**：Node 侧**没有对位物**——Node 的计算子进程是 `child_process.fork`
出来的，父进程一消失 IPC 通道就断，子进程靠 `process.on('disconnect')` **自己退**（退出码 **2**，
见 §3.38 与 `02-api-contract.md` §7.7），父进程**一行代码都不用写**；Java 的 `ProcessBuilder`
子进程**会活下来** ⇒「父进程关停时把子进程收干净」是 **Java 独有的运维面**，没有 Node 产物可比。
所以本批**零语料改动**、三份 golden 的 md5 **逐字未变**（`5f80e76f…` / `ae45e633…` / `b70b4880…`），
验收只有两样：**9 例 Java-only 单测**（`VectorQaMaintenanceTest`）+ **17 处反向验证**。
⚠ 也因为它不是对拍类，§3.39 那个「**29 个对拍类 / 348 个方法**」的计数**不变**。

#### 被测面：两个方法、两条到达路径

| 落点 | 行数 | 干什么 |
| --- | --- | --- |
| `VectorQaMaintenance.start()` | 86 → **178**（+92） | 装 `vector-qa-shutdown` hook，**显式 `setDaemon(false)`**（daemon 位是**继承创建者**的，不钉就跟着调用方漂）；`addShutdownHook` 的 `IllegalStateException` **吞掉**（JVM 已在退出 ⇒ 装不上也无所谓，退出序列自己会跑完在册的 hook） |
| `VectorQaMaintenance.stop()` | 同上 | **先**取消作业 → **再**关定时器 → **最后**摘 hook（`removeShutdownHook` 的 `IllegalStateException` 同样吞掉）。顺序有讲究：先取消才不会「定时器已关、作业还在跑」地退出去；hook 放到最后摘，是因为摘早了万一取消这一步抛异常，JVM 就再没有第二道保险 |
| `VectorQaJobRegistry.cancelAllInFlight()` | 1135 → **1202**（+67） | 先在锁内收齐 `taskId`（向量化队列 + 运行队列），逐个**复用** `cancelTaskWork(taskId, false)`（排队的**立刻**写终态、活跃的发 SIGTERM），再等 `exited` **闩** `KILL_WAIT_MILLIS`，没退就 `destroy()` 再等一轮 ⇒ 与 `deleteTaskFully` **同一套序列**、只是**不删目录**；返回取消个数 |

**两条到达路径必须都通**（这是本批的验收核心）：
① 正常 `SIGTERM` → Spring 关上下文 → `@Bean(destroyMethod = "stop")` 那一路；
② 上下文**没关成**就退（`System.exit`、`Runtime.halt` 之外的任何 abrupt 退出）→ JVM shutdown hook 那一路。
⚠ 两路**撞在一起是常态**（Spring 自己也装了一个 shutdown hook 去关上下文），处置见下面「变异面已消除」。
⚠ 第三条路（`kill -9` 打给父进程）**两路都不会跑** ⇒ 只能靠子进程自己轮询父 PID（**1 s**）退出（**2**），
盘上停在 `running`、由下次 `GET /tasks` 的 reconcile 收敛成 `interrupted`（Node 同语义）。

#### 观测口：`shutdownHook()` 让 hook 体**不必真退一个 JVM** 就能测

`VectorQaMaintenance.shutdownHook()`（`public synchronized Thread`）是**专为测试开的观测口**：
`Thread#run()` 对一个**从没启动过**的线程就是「直接调它那个 `Runnable`」⇒ 测试里
`maintenance.shutdownHook().run()` 就能把 hook 体在当前线程跑一遍，不必 `System.exit` 一个 JVM
（surefire 里退 JVM 等于把整个测试进程带走）。它同时还钉住三件事：hook **真的注册进 JVM**
（用 `Runtime.getRuntime().removeShutdownHook(hook)` 的**返回值**证明：`true` = 在册）、
**只装一次**（重复 `start()` 后 `isSameAs`）、`stop()` **真的摘掉**（摘完再 `remove` 返回 `false`）。
⚠ 这条纪律与 V6 的 `tryParse` / `parentRefOf` / `handleStdoutLine` 同族：**进程边界的东西
只能靠「把边界本身暴露成可调用对象」来测**，不能靠观察副作用猜。

#### 9 例单测各钉什么（`VectorQaMaintenanceTest`，443 行，server 模块）

| 用例 | 钉的性质 |
| --- | --- |
| `startInstallsTheHookOnceAndStopRemovesIt` | hook 注册进 JVM（`removeShutdownHook` 返 `true`）+ 线程名字面量 `vector-qa-shutdown` + **非守护** + 重复 `start()` `isSameAs` + `stop()` 摘掉且 `scheduled()` 转 `false` |
| `hookBodyCancelsTheRunningChild` | `hook.run()` 直接跑 hook 体：只发**一发** SIGTERM、盘上落 `cancelled`、日志**字面量**「`[vector-qa] 关停：已取消在跑/排队作业 1 个`」 |
| `stopCancelsTheRunningChildWithSigterm` | `destroyMethod` 那一路：SIGTERM 就退的子进程**只发一发**，且 `stop()` **等到盘上终态落定**才返回（⚠ 这条就是下面那个竞态的看守） |
| `stopEscalatesToSigkillWhenSigtermIsIgnored` | 无视 SIGTERM 的子进程：**实测等满 5 s** 才升级 `destroy()`（断言耗时 ≥ `KILL_WAIT_MILLIS`），最后盘上仍是 `cancelled` |
| `stopCancelsQueuedRunsAtOnceAndNeverLaunchesThem` | 排队作业**立刻**落 `cancelled` 且**永不启动**（`launcher.launches` 为空），⚠ 跨**两个任务**各排一个（钉「按 `taskId` 逐个」而不是只收第一个） |
| `stopCancelsAnInFlightEmbeddingJob` | 向量化作业**只置标志**（协作式：跑在本进程守护线程上，没有 SIGKILL 可用），运行记录落取消文案 |
| `hookAndDestroyPathDoNotCancelTwice` | 两路撞车只取消一次——靠**天然幂等**（第二路发现队列已空 ⇒ 返回 0 ⇒ **一行日志都不打**），**不**靠闸门 |
| `startAfterStopReinstallsHookAndReArmsCancel` | `stop()` → `start()` 之后 hook **重新装上**、取消照样有效（上下文重启不失效） |
| `stopWithoutJobsIsSilentAndIdempotent` | 没有作业时 `stop()` **一声不响**（日志零行）、重复调用是空操作、未 `start()` 直接 `stop()` 也不抛 |

⚠ 四个夹具：`RecordingLauncher`（记下 `launches` 与 `signals`，`FakeRun` 的 `terminate()` /
`destroy()` / `cancel()` 各记一笔，**退与不退由用例控制**）/ `BlockingEmbedding`（把向量化卡在
一个 `CountDownLatch` 上，好让「在跑的向量化作业」这个状态**可复现**）/ `CollectingLogs`
（`info` / `error` 全收进 `List`，日志行按**字面量**比）/ `tickingRandom()`（固定时钟 + 递增随机字节
⇒ 连开两个任务 ID 不撞）。⚠ 期望值一律写**字面量**（`"cancelled"` / 那行中文日志），
纪律同 V6 立的「字面量纪律」。⚠ `VectorQaEmbed.embedAll` 的第一道守卫是
`embeddingStatus().enabled` ⇒ 假端口必须返回 `enabled:true`，否则永远走不到 `embedTexts`。

#### ⚠ 自己撞出的一条竞态：`finished` 标志 vs `exited` 闩（与 V8 修掉的 `alive()` **同一族**）

`cancelAllInFlight()` 最初写成 `if (active != null && !active.finished) { await(active.exited, …) }`，
而 `finishRun` 是**先**置 `finished = true`、**再**写终态、**最后**才 `exited.countDown()`
⇒ 子进程「一发 SIGTERM 就退」时，`pumpRuns` 里那个 waiter 线程可能抢在 `cancelTaskWork`
返回之前把标志置上，于是**整段等待被跳过**、方法在终态落盘之前就返回。
表现是 `expected "cancelled" but was "queued"`，而且**只在与别的测试类同 JVM 跑时稳定复现**
（单独跑 7/7 绿；在被测方法里加一行 `System.out` 也绿）⇒ 典型的「**靠竞态才红**」。
修法是判据一律挂**闩**：`if (active != null && !await(active.exited, KILL_WAIT_MILLIS))`。

⇒ **纪律**（与 #270 那条合成一句）：`finished` 的语义是「**已经开始收尾**」，
`exited` 才是「**收尾完了**（含终态落盘）」；要等**盘上终态**就必须等闩，不能看标志。
⚠ `deleteTaskFully` 里那个**同款写法**照不到这个竞态——它传 `deleted=true`，
`finalizeRun` 一进来就 `return`（根本没有盘上终态要等）⇒「同样的代码在别处不出事」
**不是**判据，判据是「那一路有没有终态要落」。

#### 反向验证 17 处 → 15 RED + 2 处变异面已消除（累计 **1020 → 1037**）

harness `/tmp/v8b/mutv8b.py`（面 = `VectorQaMaintenanceTest,ServerConfigurationWiringTest`，
支持 `--preflight` / `--only=`），第一轮 **16 RED + 1 GREEN**：

| 存活变异 | 判定与判据 |
| --- | --- |
| `M07`「去掉『只取消一次』的闸门」 | **GREEN ⇒ 处置是删掉被变异的那段代码**（不是补断言、也不是判 ⓒ）。`cancelAllInFlight()` 本身**幂等**：第二路进来时两条队列已空、`runActive` 已由 waiter 清掉 ⇒ 返回 **0**、连日志都不打（`cancelled > 0` 那个判定）。闸门**没有收益**，反而留一个洞——两路之间**新排进来**的作业会**永远没人取消**，正好留下本类要消灭的那个孤儿。删掉后 `M07` 与随它一起消失的 `M09`（闸门的复位）**两个变异面已消除**（`--preflight` 报 `ANCHOR-BAD count=0`），`M04` / `M08` 复跑**仍 RED** ⇒ 收尾口径 **15 RED + 2 处变异面已消除** |

其余 **15 处全 RED**，逐条都能说出「是哪个断言、为什么这个变异会让它红」：
`M01` 不把 hook 注册进 JVM（只记在字段上）/ `M02` hook 体空转 / `M03` `stop()` 不摘 hook /
`M04` `stop()` 不取消在跑作业（**5 例红**）/ `M05` hook 线程名改掉（**2 例红**：单测 + wiring）/
`M06` hook 设成守护线程 / `M08` 关停日志无条件打（0 个也打一行）/ `M10` 重复 `start()` 装第二次 /
`R01` 不升级 SIGKILL / `R02` 一点都不等（终态还没落盘就返回，**4 例红**）/
`R03` 按「删任务」的口径取消（`deleted=true` ⇒ 一段终态都不写，**6 例红**）/
`R04` 只收运行作业、漏掉向量化作业 / `R05` 返回值恒 0（日志里的个数也就恒 0，**6 例红**）/
`R06` 只取消第一个 `taskId`（跨任务漏掉后面的）/ `R07` SIGTERM 之后只等 1 ms 就升级 SIGKILL。

⇒ **新增一种 GREEN 的处置次序**：先问「**这段代码能不能干脆不要**」（变异面消除），
再考虑「补一条断言把它钉住」。「变异面已消除」这个档在 V5 就有（#261 立的），
但**由一条 GREEN 触发删代码**是第一次。

⚠ **harness 事故第五次**（台账 **#273**）：删掉闸门之后**忘了刷新 `/tmp/v8b/backup/`**
⇒ 复跑时 harness 的 `finally` 把**带闸门的旧版**还原回工作区，`M07` / `M09` 两条判定作废、
工作区被**静默回退**（靠 `md5sum` + `grep -c cancelRan` 才发现，随后重放 refactor 脚本并刷新备份）。
与 #257 ① / #262 ① / #266 / #270 是**同一条纪律**：**改完被扫源文件立刻 `cp` 到 `backup/` 并核 md5**；
复跑前先 `--preflight`（锚点计数会当场暴露「文件不是你以为的那一版」）。

**账面**：累计 **1020 → 1037 处** = **988 RED + 35 ⓒ + 8 ⓓ + 5 处变异面已消除
+ 1 处变异体自身编译不过**；「跑绿先怀疑夹具」累计 **155 → 156**（本轮 **1** 条，
处置是删代码）；测试例数 **1968 → 1977**（core **1399** + server **578**，测试类 **178 → 179**）；
三份 golden 的 md5 **逐字未变**（本批**零语料改动**，是 vector-qa 系列第二个「纯验证批」形态：
V8 是「只补断言」，V8b 是「补代码 + 补单测、不动语料」）。
⚠ **真机验证仍未做**（沙箱禁绑端口、也不能真退 JVM）：`kill -TERM` / `kill -9` 的宿主机步骤
写在 `../V9-host-runbook.md` §5，切换前照跑一次。


### 3.41 vector-qa 的 **Spring 注册路径面**（类级 + 方法级 `@RequestMapping` 怎么拼）怎么反向验证（批次 **V8c**，Phase 4）

⚠ **这一面也不进 golden**：Node 侧**没有对位物**——Node 是自己写的分发器
（`routes/vector-qa.js:932` 那张 `ROUTES` 表 + `PREFIX` 前缀判断），
「哪个 URL 会被送到这个分发器手上」由**宿主的挂载点**决定，不是一段可移植的代码；
Java 侧这一步交给 **Spring 的注解注册**，于是「注解拼出来的路径」成了 **Java 独有的运维面**。
所以本批**零语料改动**、三份 golden 的 md5 **逐字未变**
（`5f80e76f…` / `ae45e633…` / `b70b4880…`），验收只有两样：
**6 例 Java-only 单测**（`VectorQaControllerMappingTest`）+ **4 处反向验证**。
⚠ §3.39 那个「**29 个对拍类 / 348 个方法**」的计数同样**不变**。

#### 真机撞出来的 bug：两级注解是「拼接」不是「覆盖」

**这是 V9 宿主机冒烟第①步就撞出来的第一条真 bug**（`../V9-host-runbook.md` §6）：
fat jar 起在 `PORT=3100`，`GET /api/vector-qa/env` 返回 **404 `ORG_GRAPH_ROUTE_NOT_FOUND`**，
服务端日志 `No mapping for GET /api/vector-qa/env`；而打**双前缀**
`/api/vector-qa/api/vector-qa/env` 反而能命中 router（返回 `VECTOR_QA_NOT_FOUND`）。根因：

| 位置 | V7 的写法（错） | Spring 拼出来的实际注册路径 |
| --- | --- | --- |
| `VectorQaController` 类级 | `@RequestMapping(VectorQaRouter.PREFIX)` = `/api/vector-qa` | — |
| `dispatch` 方法级 | `@RequestMapping({"/api/vector-qa", "/api/vector-qa/**"})` | `/api/vector-qa/api/vector-qa` 与 `/api/vector-qa/api/vector-qa/**` |

⇒ **19 个端点在真机上全部 404**。修法：方法级只写**相对**路径 ——
`@RequestMapping({"", "/**"})`（`""` = 前缀本身，`"/**"` = 前缀下所有子路径），
拼出来正好是 `{"/api/vector-qa", "/api/vector-qa/**"}`。
`VectorQaController` **104 → 119 行**（+15 全是类注释里那条「拼接不是覆盖」的警示段）。

⚠ **404 的壳为什么长得像「前缀被指到别的控制器」**：工程设了
`spring.mvc.throw-exception-if-no-handler-found: true` + `spring.web.resources.add-mappings: false`，
未匹配的路径抛 `NoHandlerFoundException`，由 `GlobalExceptionHandler` 统一答
`ORG_GRAPH_ROUTE_NOT_FOUND`（全工程只有这一个 404 壳）⇒ **看到它就等于「没有任何 handler 注册上」**，
不等于「org-graph 把这个前缀吃了」。

#### ⚠ 逃逸路径：**1977 例全绿也没发现**（V7 交付时就带着，直到真机才暴露）

这条 bug 在 **V8b 那次 `179 类 / 1977 例` 全绿的运行里就在**。逃逸的原因很具体：

| 既有面 | 例数 | 为什么照不到 |
| --- | --- | --- |
| L 段 golden（§3.39） | **182** | 语料是「回放脚本」：夹具**直接构造** `VectorQaHttpRequest` 喂给 `router.handle(...)`，**根本不经过 Spring 的注册与派发** |
| `VectorQaControllerTest` | **8** | 同样直接 `new VectorQaHttpRequest(...)`，测的是 `read()` / `write()` 两个静态方法与「`handled=false` 时什么都不写」 |
| `ServerConfigurationWiringTest` | 装配断言 | 只断 **Bean 存在**与类型，不断**注册出来的路径** |

⇒ **新立纪律**：**注册面也是被测面**。注解拼出来的路径必须有测试钉住；
「直接构造入参」的对拍永远照不到 Spring 的派发。与 #271 的「测试面纪律」同族，
但那一族讲的是**断言要挂在被测代码的出口上**，这一条讲的是**被测代码的入口本身就是一段配置**。

#### 6 例单测各钉什么（`VectorQaControllerMappingTest`，341 行，server 模块）

| 用例 | 钉的性质 |
| --- | --- |
| `registeredPatternsAreTheSinglePrefix` | 用 **Spring 自己的** `RequestMappingInfo.combine` 把两级注解拼一遍，断言结果**正好**是 `{"/api/vector-qa", "/api/vector-qa/**"}`；`PathPatternParser` 与 `AntPathMatcher` **两种策略都钉**；再补一条「任何注册路径都不含双前缀」 |
| `allNineteenEndpointsResolveToDispatch` | **真起**一个只装本控制器的 `RequestMappingHandlerMapping`，把 `router.routes()` 派生出的 **19** 条逐个 `getHandler` ⇒ 全都是 `VectorQaController#dispatch`，并且 `router.matchRoute` 那一侧也确实命中一条；路径由路由表派生 + `hasSize(19)` 的**字面量**双保险 |
| `optionsResolvesToDispatchUnderTheSinglePrefix` | 裸前缀 / `tasks` / 深路径三发 `OPTIONS`（**不带** `Origin`）⇒ **204** + **三条 CORS 头** + **空体** + **无 `Content-Type`**（`Content-Type` 一有就说明 Spring 的 converter 参与了）。⚠ **V8d 补了前半条**：先断 mapping 层拿到的 `getBeanType().getSimpleName()` == `"HttpOptionsHandler"`（**不是**我们的 `dispatch`）——原先只断 `isInstanceOf(HandlerMethod.class)`，而 Spring 那个内部类**也**被包成 `HandlerMethod` ⇒ 那是一条**绿了三轮、线上却是坏的**假保险（见 **§3.42**） |
| `barePrefixIsOursAndAnswersVectorQaNotFound` | `GET /api/vector-qa` 归我们，404 的壳**逐字**是 `{"success":false,"error":{"code":"VECTOR_QA_NOT_FOUND","message":"接口不存在"}}` ⇒ 钉住「不是宿主的兜底壳」 |
| `mappingDoesNotSwallowOtherDomains` | 前缀外 6 条（`/api/org-graph/assets` 等）**一条都不吃**；但 `/api/vector-qa/`（带尾斜杠）**要吃** |
| `crossOriginPreflightNeverReachesDispatch` | ⚠ **V8d 改了这条的定位**：#277 那条分歧**已关闭**（`VectorQaOptionsFilter` 在进 `DispatcherServlet` 之前就把真预检答成 204 + 三条头），本条现在钉的是「**Spring 那一层的原始行为**」= 预检被换成 `PreFlightHandler` ⇒ **403 `Invalid CORS request`**、到不了 `dispatch`，同一发不带 `Origin` 时仍归我们 ⇒ 它是 **Filter 被摘掉 / 被宿主覆盖时的报警器**（见 **§3.42**） |

⚠ 期望值一律写**字面量**（`PREFIX = "/api/vector-qa"`、`ENDPOINTS = 19`，
**不引** `VectorQaRouter.PREFIX`）：引被测常量当期望值 = 变异体自己改自己 ⇒ 恒绿。
这条纪律是 #266 立的（那轮 11 处 GREEN 是同一个根因）。

#### 反向验证 4 处 → 4 RED（累计 **1037 → 1041**）

harness `/tmp/v8c/mutv8c.py`（面 = `VectorQaControllerMappingTest`，
`ran=14` = 6 新 + 8 既有 `VectorQaControllerTest`）：

| 存活变异 | 判定与判据 |
| --- | --- |
| `M01` 方法级改回 V7 的写法（绝对前缀重抄一遍） | **RED ×6**（6 例全红），其中一条现场就是宿主那一发：「`GET /api/vector-qa/env` 拿到 NO-HANDLER」 |
| `M02` 去掉空前缀那一条（只留 `{"/**"}`） | **RED ×1** ⇒ 顺带钉出一条实现细节：`PathPatternParser` 的 `/**` **也**匹配裸前缀，`""` 是**显式**钉（换成 `AntPathMatcher` 就不一定） |
| `M03` 把 `/**` 降级成 `/*`（只吃一层） | **RED ×3**（深路径那几发派不到） |
| `M04` 删掉类级 `@RequestMapping` | **RED ×2**（方法级的 `/**` 变成全站兜底，把 `/api/org-graph/assets` 也吃了） |

**4/4 RED、无 GREEN、无 ⓒ/ⓓ** ⇒ 这一面没有等价变异盲区。
源文件已还原（md5 与 `/tmp/v8c/backup/` 一致：`21a103b7…`；改前那版存
`/tmp/v8c/backup/VectorQaController.java.v7bug`，md5 `129657be…`）。
⚠ 关键佐证：`M01` 跑 scoped 时既有的 `VectorQaControllerTest` **8 例全绿**
⇒ 上面那条逃逸路径**当场坐实**。
⚠ 全工程扫过同类错（类级与方法级都写绝对路径的）：**只有这一处**——
`OrgGraphController` 的 52 个、`AuditStreamController`、`GraphBuilderToolsController`、
`HealthController` 的方法级都是相对路径。

#### ⚠ 顺带撞出的第二条分歧：跨域**真预检**在 Spring 侧是 403（台账 **#277**）

实测（spring-webmvc **6.1.14**，`javap` 反编译核对）：带 `Origin` +
`Access-Control-Request-Method` 的浏览器预检，`AbstractHandlerMapping.getHandler`
会把它换成 `PreFlightHandler`，**并且同时**用 `addInterceptor(0, …)` 把它插到拦截器**第 0 位**
⇒ `DispatcherServlet` 先跑那个拦截器的 `preHandle` →
`DefaultCorsProcessor.processRequest(config = null, …)` → `rejectRequest`
⇒ **403 + `Invalid CORS request`**；而 `PreFlightHandler.handleRequest` 的**本体是空方法**
（`javap` 显示 `Code: 0: return`）。⇒ **我们的 `dispatch` 永远不会被调到**，
Node 那三条 CORS 头（`VectorQaRouter.java:388`–`:390`）在这一发上**发不出来**。
Node 对同一发是 **204 + 三条 CORS 头**（`graph-builder/routes/vector-qa.js:973`；
全仓只有 vector-qa 处理 `OPTIONS`，org-graph 没有）。
全工程**没有**任何 `CorsConfiguration` / `@CrossOrigin` ⇒ Spring 拿不到配置，只能拒。

**影响面（很窄，但要说清）**：① **同源部署不受影响**（nginx 同时发前端 + 代理 `/api`，
浏览器**不发**预检）；② `curl -X OPTIONS`（**不带** `Origin`）也不受影响
⇒ 手册 §6 的冒烟第②步照过；③ **只有跨域前端会被浏览器挡住**。

对齐 Node 的两条路都属**新批次**（都会动装配面 ⇒ `@Bean` **26** 与覆盖点 **24** 的账面要跟着改），
本轮**刻意不改**、报给用户定：
① 一个只拦 `/api/vector-qa/*` 的 `Filter`，在进 `DispatcherServlet` **之前**把预检写成
204 + 那三条头（**逐字节对齐 Node，推荐**）；
② 注册 `CorsConfiguration` 让 Spring 自己答（会是 **200** + 多出 `Vary` /
`Access-Control-Max-Age`，**不是** Node 的形状 ⇒ 等于承认一条新分歧）。
（✅ **V8d 已按 ① 落地**：用户拍板**同源部署**、`Filter` 只拦 `/api/vector-qa/**`，
`@Bean` **26 → 27**、Bean 覆盖点 **24 → 25**、vector-qa 覆盖点 **7 → 8**，#277 / R10 **关闭**，见 **§3.42**。）

**账面**：累计 **1037 → 1041 处** = **992 RED + 35 ⓒ + 8 ⓓ + 5 处变异面已消除
+ 1 处变异体自身编译不过**；「跑绿先怀疑夹具」累计**仍 156**（本轮 **0** 条 GREEN）；
测试例数 **1977 → 1983**（core **1399** + server **584**，测试类 **179 → 180**）；
三份 golden 的 md5 **逐字未变**（本批**零语料改动**，是 vector-qa 系列第三个「纯验证批」形态：
V8 是「只补断言」，V8b 是「补代码 + 补单测、不动语料」，V8c 是「**修一行注解** + 补 1 类 6 例」）。
⚠ **真机复验仍未做**（沙箱禁绑端口）：重新 `mvn -B -o -DskipTests package` 出 fat jar（≈**45 MB**），
照 `../V9-host-runbook.md` §1 起、§6 冒烟，第①步 `GET /api/vector-qa/env` 应是 **200**。


### 3.42 vector-qa 的 **Servlet 派发面**（`OPTIONS` 到底谁答、在哪一层答）怎么反向验证（批次 **V8d**，Phase 4）

⚠ **这一面同样不进 golden**：Node 侧对位的是 `routes/vector-qa.js:973` 那个「在 `parseBody` **之前**就
`writeHead(204, 三条 CORS 头)` + `end()`」的短路——**那三条头本来就在语料里**（L 段的 `OPTIONS` 例逐字比过），
但「**谁在什么位置答这一发**」是 Java 独有的**容器派发面**：Node 的分发器直接挂在 `server.js` 的 `req` 上、
天生第一手；Java 的分发器挂在 Spring 的 `@RequestMapping` 上，前面还站着 `DispatcherServlet`
与它的一整套默认行为（`HttpOptionsHandler`、`FrameworkServlet.doOptions`、`PreFlightHandler` + CORS 拦截器）。
所以本批**零语料改动**、三份 golden 的 md5 **逐字未变**（`5f80e76f…` / `ae45e633…` / `b70b4880…`，
**连续第四个**零语料改动批次），验收只有两样：**9 例 Java-only 单测**（`VectorQaOptionsFilterTest`）
+ **8 处反向验证**。⚠ §3.39 那个「**29 个对拍类 / 348 个方法**」的计数同样**不变**。

#### 宿主机冒烟第②步撞出来的 bug：`OPTIONS` 在 Spring 那一层就轮不到我们

**V8c 修完注册路径、用户重打包复验**：`mvn` **180 类 / 1983 例**全绿、`GET /api/vector-qa/env` **200**、
404 壳 / 413 壳 / tasks 列表全部对上契约。但冒烟第②步那一发 `OPTIONS /api/vector-qa/tasks` 返回
**200 + `Allow`**（Spring 的默认处理截胡，请求**没进** `dispatch`），而契约要 **204 + 三条 CORS 头 + 无 `Content-Type`**；
带 `Origin` 的**真预检**更是 **403**。实测（spring-webmvc **6.1.14**，`javap` 反编译核对 + 真起 `DispatcherServlet` 复现）
**两条「只改注解」的路都不通**：

| 写法 | 实测结果 | 为什么不行 |
| --- | --- | --- |
| 方法级**不写** method 列表（V7–V8c 的写法） | `RequestMethodsRequestCondition.getMatchingCondition` 里有一条硬编码：`methods.isEmpty() && "OPTIONS".equals(method) && dispatcherType != ERROR` ⇒ **返回 null**（判不匹配）⇒ `RequestMappingInfoHandlerMapping.handleNoMatch` 把这一发交给 Spring 自己的 `HttpOptionsHandler` ⇒ **200 + `Allow: GET,HEAD,POST,PUT,PATCH,DELETE,OPTIONS` + `Accept-Patch:`**，`dispatch` **一次都不跑** | ⚠ **`getHandler` 返回的也是一个 `HandlerMethod`**，只是 bean 换成了 `HttpOptionsHandler` ⇒ 只断 `isInstanceOf(HandlerMethod.class)` 是一条**假保险**（V7–V8c 三轮都绿着，线上却是坏的）；要断 `getBeanType().getSimpleName()` 才分得出来 |
| 方法级**写全** method 列表（含 `OPTIONS`） | **能**进 `dispatch`、拿到 204 + 三条头 | 但 `FrameworkServlet.doOptions` 在 `processRequest` **之后**还有一步：「响应里**没有** `Allow` 头，就再跑一遍 `HttpServlet.doOptions`」⇒ 我们那份 204 上被**补一条** `Allow: GET, HEAD, POST, PUT, DELETE, OPTIONS, TRACE, PATCH`（Tomcat 那份）。契约是 **204 + 正好三条**（golden 逐字），多一条就是分叉；而自己先写一条 `Allow` 去骗过那个早退，**同样**多一条 |

⚠ 顺带排掉一个嫌疑：Boot 的 `WebMvcProperties.dispatchOptionsRequest` 缺省值实测就是 **true**
（`javap -c` 看到 `iconst_1`）⇒ **不是**这个开关的问题，`spring.mvc.dispatch-options-request` 怎么配都救不了。

#### 修法：一个只拦这一条前缀的 `Filter`，在进 `DispatcherServlet` 之前把 `OPTIONS` 交回 router

新增 `server/web/VectorQaOptionsFilter`（**108 行**，`extends OncePerRequestFilter`），装配成
`GraphBuilderServerConfiguration` 的**第 27 个** `@Bean @ConditionalOnMissingBean`
（Bean 名 `vectorQaOptionsFilter` 就是覆盖点，只依赖 `VectorQaRouter`）。四条口径：

| 口径 | 落地 | 对位的 Node 语义 |
| --- | --- | --- |
| **不抄一份头** | 状态码与那三条**全部**来自 `router.handle(...)` 的捕获结果，再由 `VectorQaController.write` 誊回容器；Filter 自己一个字面量都不写 | Node 的 `CORS_HEADERS` 只有一份；抄一份就会漂（改了那边、忘了这边，编译期与对拍都一声不响） |
| **不读请求体** | `optionsRequest()` 构造 `VectorQaHttpRequest` 时 `body` **恒 null** | Node 在 `parseBody` **之前**就 `writeHead` 了 ⇒ 带多大的体都不缓冲 |
| **只拦这一条前缀** | `shouldNotFilter` 双重把关：方法必须是 `OPTIONS`、路径必须 `underPrefix()`；判定与 `VectorQaRouter.handle` **同口径**（都用**未解码**的 `getRequestURI()`、都不剥 `context-path`）⇒ 不会出现「Filter 拦了、router 说不管」的裂缝 | Node 全仓只有 `routes/vector-qa.js:973` 一处 `OPTIONS` 短路，org-graph 那 **52** 个端点**没有** ⇒ 不能替它们答 |
| **router 说不管就交回宿主** | `handle` 返回 `false`（URL 解析失败）⇒ `chain.doFilter`、**一个头都不写** | Node 的 `return false` = 「交回宿主继续派」 |

⚠ **Filter 在 `DispatcherServlet` 之前跑**，所以上面那两条路（`HttpOptionsHandler` 与 `doOptions` 补 `Allow`）
**一起绕开**，顺带也绕开了 Spring 的 CORS 层 ⇒ **台账 #277 / `docs/05` §12 的 R10 就此关闭**：
带 `Origin` + `Access-Control-Request-Method` 的**浏览器真预检**现在也是 **204 + 那三条**，与 Node 逐字相同。
用户已拍板**同源部署** ⇒ 这里**不需要**配 allowed origins（那三条头是 golden 里的固定值，不按 `Origin` 算）；
另一条路（注册 `CorsConfiguration` 让 Spring 自己答）刻意**没走**：那会是 **200** + 多出 `Vary` /
`Access-Control-Max-Age`，**不是** Node 的形状。
⚠ **运维口径**：宿主若**覆盖**这个 Bean（比如平台自带统一 CORS 网关），`OPTIONS` 会退回
`DispatcherServlet` 那条路 ⇒ 现象就是 **200 + `Allow`** 而不是 204（`04-integration-guide.md` §4 与
`../V9-host-runbook.md` §10 都记了这条排查）。

#### 9 例单测各钉什么（`VectorQaOptionsFilterTest`，**310 行**，server 模块，**Java-only**）

| 用例 | 钉的性质 |
| --- | --- |
| `optionsUnderPrefixIsAnsweredByTheRouter` | 裸前缀 / `tasks` / 深路径 / `env` 四发 `OPTIONS` ⇒ **204** + `containsExactlyElementsOf` **正好三条头（连插入序一起钉）** + 空体 + **无 `Content-Type`** + `chain.doFilter` **0 次** |
| `crossOriginPreflightIsAnsweredTheSameWay` | 带 `Origin` + `Access-Control-Request-Method` + `Access-Control-Request-Headers` 的**真预检**同样 **204 + 那三条** ⇒ **#277 / R10 关闭**的那颗钉子 |
| `otherMethodsPassThroughUntouched` | `GET` / `POST` / `PUT` / `DELETE` / `PATCH` / `HEAD` 一律放行，且交下去的还是**同一个** request（`isSameAs`）、一个头都不写 |
| `optionsOutsideThePrefixPassesThrough` | 前缀外的 `OPTIONS` 一律放行（`/api/org-graph/save`、`/api/vector-qa-x`、`/api/vectorqa/tasks`、`/`、`/healthz`）+ 直断 `underPrefix` 的边界（前缀本身要吃、同前缀不同段不吃） |
| `unhandledOptionsFallsBackToTheChain` | `Host: %zz`（URL 解析失败）⇒ router 说不管 ⇒ 交回 chain、**一个头都不写**（对位 Node 的 `return false`） |
| `optionsBodyIsNeverRead` | **1MB** 请求体**不被缓冲**：`getInputStream()` 一次都没读，照样 204 |
| `springWithoutTheFilterAnswersOptionsItself` | ⚠ **根因现场**：真起一个 `DispatcherServlet`（`@EnableWebMvc` + `setDispatchOptionsRequest(true)` + `setThrowExceptionIfNoHandlerFound(true)` + `MockServletConfig`），**没有 Filter** 时那一发 = **200** + `Allow: GET,HEAD,POST,PUT,PATCH,DELETE,OPTIONS` + `Accept-Patch:`、`dispatch` **一次都不跑**；对照组 `GET` 裸前缀 = 404 壳（`VECTOR_QA_NOT_FOUND`）⇒ 证明 servlet 本身是通的、**只有 `OPTIONS` 被截胡** |
| `throughTheFilterTheWireShapeMatchesNode` | 把 Filter 串在**同一个** servlet 前面 ⇒ 线上那一发逐字对上 Node：**204** + 三条头、**没有** `Allow` / `Accept-Patch`、servlet 没跑 |
| `registeredAsTheTwentySeventhConditionalBean` | 反射钉装配面：`vectorQaOptionsFilter` 是 `GraphBuilderServerConfiguration` 的**第 27 个** `@Bean`、带 `@ConditionalOnMissingBean`、只依赖 `VectorQaRouter`，且全类 `@Bean` 总数 == **27** |

⚠ 期望值一律写**字面量**（三条头的名字与值、`Allow` 那一串、`204`、`27`），**不引** `VectorQaRouter` 的常量
（引被测常量当期望值 = 变异体自己改自己 ⇒ 恒绿，#266 立的纪律）。
⚠ 装配那条另有 `ServerConfigurationWiringTest` 的**交叉钉**：容器里 `filter.router()` 与容器那份
`VectorQaRouter` 必须是**同一个实例**（`isSameAs`）⇒ 「委托而不是自己抄一份」在装配面上也被钉住。

#### 反向验证 8 处 → 8 RED（累计 **1041 → 1049**）

harness `/tmp/v8d/mutv8d.py`（多文件 + 自动还原 + md5 自证，支持 `--preflight` / `--only=` / `--full`；
`TESTS` 恒 `VectorQaOptionsFilterTest,VectorQaControllerMappingTest,VectorQaControllerTest,ServerConfigurationWiringTest`
⇒ `ran=31`）。**跑了两轮**：第一轮对改动中途的源码、第二轮对**最终**源码（日志 `run-round1.log` / `run.log`），
下面记的是第二轮，每条红都核过落在**预期的那条断言**上。

| 存活变异 | 判定与判据 |
| --- | --- |
| `M01` `shouldNotFilter` 恒 `false`（全站每个请求都进过滤器） | **RED ×1**：`otherMethodsPassThroughUntouched:116`「`GET /api/vector-qa` 必须往下派」 |
| `M02` 去掉「必须是 `OPTIONS`」那一半把关 | **RED ×1**：同一条 `:116`（前缀下的 `GET` 也被接管）⇒ 两半把关各有一颗钉子 |
| `M03` 命中后**永远**交回 chain（等价于没装这个 Filter） | **RED ×4**：`optionsUnderPrefixIsAnsweredByTheRouter:73` / `crossOriginPreflightIsAnsweredTheSameWay:99` / `optionsBodyIsNeverRead:174` / `throughTheFilterTheWireShapeMatchesNode:220` |
| `M04` 把 router 里 `Access-Control-Allow-Headers` 的值改一个字 | **RED ×3**，且**三个测试类都红**：`VectorQaOptionsFilterTest:81` + `VectorQaControllerMappingTest:154` + `VectorQaControllerTest:168` ⇒ **坐实「委托而不是抄一份」**：改 router 的常量会同时打穿三面 |
| `M05` `optionsRequest()` 的 `body` 不再恒 `null`（开始缓冲请求体） | **RED ×1**：`optionsBodyIsNeverRead:177`「body 恒 null ⇒ 不缓冲」 |
| `M06` 去掉 `@ConditionalOnMissingBean` | **RED ×1**：`registeredAsTheTwentySeventhConditionalBean:240` ⇒ 覆盖点被钉住（与其余 26 个 `@Bean` 同一口径） |
| `M07` `underPrefix` 放宽成 `startsWith(PREFIX)` | **RED ×1**：`optionsOutsideThePrefixPassesThrough:140`「前缀边界」。⚠ **循环那一层照不到这条**——放宽之后 router 会说「不归我管」、照样交回 chain ⇒ 只有**直断**那颗钉子会红，正是「同一条性质要挂两个观测点」的例子 |
| `M08` `underPrefix` 去掉裸前缀那一支（只留 `startsWith(PREFIX + "/")`） | **RED ×3**：`optionsOutsideThePrefixPassesThrough:138` + `optionsUnderPrefixIsAnsweredByTheRouter:73` + `throughTheFilterTheWireShapeMatchesNode:220` |

**8/8 RED、无 GREEN、无 ⓒ/ⓓ** ⇒ 这一面没有等价变异盲区。源文件已还原
（**7 份** md5 与 `/tmp/v8d/backup/` 逐一相同：`VectorQaOptionsFilter` `873a79ac…` /
`VectorQaController` `3853dd5d…` / `VectorQaRouter` `fd573178…` / `GraphBuilderServerConfiguration` `2ea3e1f7…` /
`VectorQaOptionsFilterTest` `999db230…` / `VectorQaControllerMappingTest` `be9c62ed…` /
`ServerConfigurationWiringTest` `0a4a5ac3…`）。

#### 顺带修掉 V8c 留下的一条**假保险**

`VectorQaControllerMappingTest.optionsResolvesToDispatchUnderTheSinglePrefix` 原先只断
`isInstanceOf(HandlerMethod.class)`、随后直接调 `controller().dispatch(...)` ⇒ **绿了三轮**，
而线上 `OPTIONS` 是坏的（`HttpOptionsHandler` 也被包成 `HandlerMethod`）。现在它**先**断
`getBeanType().getSimpleName()` == `"HttpOptionsHandler"`（钉住「mapping 层这一发**不是**我们的」），
**再**照旧钉 controller/router 那一层的形状（204 + 三条头）。`crossOriginPreflightNeverReachesDispatch`
的定位也从「**钉一条已知分歧**」改成「**钉 Spring 那一层的原始行为**」= Filter 被摘掉 / 被宿主覆盖时的**报警器**。

**账面**：累计 **1041 → 1049 处** = **1000 RED + 35 ⓒ + 8 ⓓ + 5 处变异面已消除
+ 1 处变异体自身编译不过**；「跑绿先怀疑夹具」累计**仍 156**（本轮 **0** 条 GREEN）；
测试例数 **1983 → 1992**（core **1399** + server **593**，测试类 **180 → 181**）；
`@Bean` 装配总数 **26 → 27**、Bean 覆盖点 **24 → 25**（vector-qa **7 → 8**）、端点数仍 **19**（全工程 **71**）；
三份 golden 的 md5 **逐字未变**（本批**零语料改动**，是 vector-qa 系列第四个「纯验证批」形态：
V8 是「只补断言」，V8b 是「补代码 + 补单测、不动语料」，V8c 是「**修一行注解** + 补 1 类 6 例」，
V8d 是「**补一个 `Filter` + 补 1 类 9 例 + 修一条假保险**、不动语料」）。
⇒ **新立纪律**：**注册面对了 ≠ Servlet 派发面对了**——`@RequestMapping` 只决定「Spring 会不会把这一发
交给你的方法」，而**框架自己还有一层默认应答**（`OPTIONS` / CORS / `Allow`）会抢在 handler 前面；
钉派发面必须**真起 `DispatcherServlet`**，只起 `RequestMappingHandlerMapping` 照不到。
⚠ **真机复验仍未做**（沙箱禁绑端口）：重新 `mvn -B -o -DskipTests package` 出 fat jar（≈**45 MB**），
照 `../V9-host-runbook.md` §1 起、§6 冒烟：第①步 `GET /api/vector-qa/env` 应是 **200**，
第②步 `OPTIONS /api/vector-qa/tasks` 应是 **204 + 三条头**（且**没有** `Allow` / `Accept-Patch`），
带 `Origin` 的真预检也是 **204**。

### 3.43 vector-qa 的 **wire 面**（`Content-Type` 到底怎么被写上线路）怎么反向验证（批次 **V8e**，Phase 4）

**触发**：宿主机复验 V8d 时，CSV 下载的响应头实际是 `Content-Type: text/csv;charset=utf-8`
（**分号后无空格**），而契约（Node `routes/vector-qa.js:829` 的 export 与 `:841` 的 matrix，
两处都是 `res.writeHead(200, {'Content-Type': 'text/csv; charset=utf-8', …})`）要的是**有空格**那版。

**根因（探针实测，tomcat-embed-core 10.1.31；⚠ 用户原本猜「改成 `setHeader/addHeader` 就能绕过」，
但源码本来就在走 `setHeader`）**：Tomcat 对 `Content-Type` 有**特例**——它不把这个头当普通头存，
而是先**解析**成 `contentInfo`（媒体类型 + charset 两段），提交响应时再**重新序列化**写回头表。
四条标准 API **全部归一化**：

| 写法 | `getContentType()` | `MimeHeaders` 里有这个头吗 | wire 上 |
| --- | --- | --- | --- |
| `setContentType("text/csv; charset=utf-8")` | `text/csv;charset=utf-8` | ❌ 没有（提交时才补写） | 少一个空格 |
| `setHeader("Content-Type", …)` | `text/csv;charset=utf-8` | ❌ 没有 | 少一个空格 |
| `addHeader("Content-Type", …)` | `text/csv;charset=utf-8` | ❌ 没有 | 少一个空格 |
| `setHeader("content-type", …)`（小写） | `text/csv;charset=utf-8` | ❌ 没有 | 少一个空格 |

输入侧的变体也**一个都救不回来**：`charset =utf-8` / `charset= utf-8` / `CharSet` / 给值加引号 /
尾随空格 / `text/csv ;` / 重复写两遍 charset —— 全被归一化。**唯一**原样保留的情况是 charset 参数
**不被识别**（如 `text/csv; x= charset=utf-8`）⇒ **纯 Servlet API 表达不出带空格的字面量**。

`Http11Processor.prepareResponse`（字节码偏移 **223–243**）那一段是：
`coyote.getContentType() != null` 就 `mimeHeaders.setValue("Content-Type").setString(它)`，
而 `setValue` 是**覆盖** ⇒ 「先塞头表」会被盖掉，**除非 `contentInfo` 为空**。

**修法**：新增 `server/web/ContentTypeWriter`（**155 行**，**全程反射、不 import 任何
`org.apache.catalina.*`**）。三步：① 标准 `setHeader`（charset 照常登记进 `contentInfo`，
`getCharacterEncoding()` 不失真）；② 字面量与 `getContentType()` 逐字相同就**短路**返回
（JSON 那条 `application/json;charset=utf-8` 与**全部 Mock 场景**都走这一支 ⇒ **零行为变化**）；
③ 否则剥 `ServletResponseWrapper` 链 → `ResponseFacade#response`（反射那个 `protected` 字段，
构造器是 public ⇒ 测试里可直接搭真门面）→ `getCoyoteResponse()` → `getMimeHeaders()`，
**先 `setContentType(null)`** 清空 connector 与 coyote **两侧**的 `contentInfo`、
再 `setValue("Content-Type").setString(字面量)`。反射任何一步失败都**静默降级**成
「保留容器归一化后的值」——绝不让响应少一个 `Content-Type` 头。

**接入点**：`VectorQaController.write`（循环里用 `equalsIgnoreCase` 认出 `Content-Type`）、
`AuditStreamController.auditStream`（SSE 的 `text/event-stream; charset=utf-8` 是**同族第三处**，
既有钉子只在 Mock 层 ⇒ 照不到）。⚠ **同族第四处刻意没修**：`GraphBuilderToolsController` 的
`application/json; charset=utf-8` 走 `ResponseEntity`，要修就得改成正文自己写
（序列化路径会从 `MappingJackson2HttpMessageConverter` 换成手写）⇒ 牵连面比这个空格大得多；
它那条 javadoc 原本写着「既然能一字不差就一字不差」——**这句在真机上是假的**，已据实纠正（纯 javadoc）。

#### 测试 `ContentTypeWriterTest`（9 例 / 317 行，Java-only）

**为什么必须有一层真 Tomcat 夹具**：既有测试全跑在 `MockHttpServletResponse` 上，而 Mock
**不归一化** `Content-Type`（把字面量原样存下来）⇒ 单测里「看起来一直是对的」，真机上少一个空格。
所以这里直接搭一个**不绑端口**的真 connector `Response` + `ResponseFacade`
（`setCoyoteResponse(new org.apache.coyote.Response())`），再按 `prepareResponse` 的规则
把它投影成「wire 上的值」来断言 —— 这就是「直接断言最终写到 wire 上的头字面量」。

| 用例 | 钉的是什么 |
| --- | --- |
| `mockKeepsEveryLiteralVerbatim` | Mock 上 CSV / SSE / JSON 三个字面量逐字保留 ⇒ 短路生效、既有 1992 例的形状一个都不变 |
| `degradesQuietlyWhenMimeHeadersAreUnreachable` | 「会归一化但不是 Tomcat」的容器 ⇒ **不抛**，且**头绝不丢**（值是容器归一化后的那个） |
| `plainSetHeaderLosesTheSpaceOnTheWire` | ⚠ **根因对照组**：只用 `setHeader` ⇒ wire 是 `text/csv;charset=utf-8` ⇒ 钉住「不是我们抄错字面量」 |
| `writerKeepsTheSpaceOnTheWire` | 走 `ContentTypeWriter` ⇒ `coyote.getContentType()` 为 **null**、wire 逐字 `text/csv; charset=utf-8` |
| `unwrapsServletResponseWrappers` | 隔**两层** `HttpServletResponseWrapper` 也照样剥到真身 |
| `leavesOtherHeadersAndContentLengthAlone` | 只动 `Content-Type`：其它头的**名字 / 值 / 相对次序**与 `Content-Length` 一概不碰（`containsExactly` 三条） |
| `csvDownloadPinsTheWireLiteral` | ⚠ **端到端**：`VectorQaController.write` 写一发 CSV 下载 ⇒ wire 上有空格、`Content-Disposition` / `Cache-Control` / `Content-Length` / 正文字节 / `flushBuffer` 全对 |
| `jsonEnvelopeIsUnchangedByTheWriter` | 端到端的 JSON 外壳 ⇒ 走短路，`contentInfo` **不被清**（charset 照常登记） |
| `sseHeaderPinsTheWireLiteral` | ⚠ **端到端**：真 `AuditStreamController.auditStream` ⇒ SSE 的 wire 上也有空格，帧字节照旧 |

⚠ 正文那一面由夹具 `BodyCapturingResponse` 接走：裸 connector `Response` **没有** `OutputBuffer`
（那要真连接器才有），真写字节会 `NullPointerException`。头那一面仍然落到真 Tomcat 上，
于是它**同时**也是「剥壳」的用例。

#### 反向验证 9 处 → 9 RED（Bug A 那一半，累计 **1049 → 1058**）

harness `/tmp/v8e/mutv8e.py`（多文件 + 自动还原 + md5 自证，支持 `--preflight` / `--only=` / `--full`；
`TESTS` 恒 `ContentTypeWriterTest,VectorQaLogSinkTest,VectorQaControllerTest,AuditStreamControllerTest,VectorQaMaintenanceTest,ServerConfigurationWiringTest` ⇒ `ran=44`）。

| 存活变异 | 判定与判据 |
| --- | --- |
| `M01` 去掉「字面量 == `getContentType()` 就短路」 | **RED ×1**：`jsonEnvelopeIsUnchangedByTheWriter:195`「短路那条路不碰 `contentInfo`」 |
| `M02` 去掉 `setContentType(null)`（只补写头表） | **RED ×4**：`writerKeepsTheSpaceOnTheWire:108` + `csvDownloadPinsTheWireLiteral:168` + `sseHeaderPinsTheWireLiteral:218` + `unwrapsServletResponseWrappers:124` ⇒ **坐实「不清 `contentInfo` 就会被 `prepareResponse` 盖回去」** |
| `M03` `mimeHeadersOf` 恒 `null`（= 反射从不尝试） | **RED ×5**：上面四条 + `leavesOtherHeadersAndContentLengthAlone:143` |
| `M04` `VectorQaController.write` 退回「所有头一律 `setHeader`」 | **RED ×1**：`csvDownloadPinsTheWireLiteral:168` ⇒ 接入点被钉住 |
| `M05` `AuditStreamController` 退回 `setHeader` | **RED ×1**：`sseHeaderPinsTheWireLiteral:218` ⇒ 同族第三处也有钉子（不是「顺手改的、没人管」） |
| `M09` 去掉标准路径那一发 `setHeader` | **RED ×5，且两个测试类都红**：`mockKeepsEveryLiteralVerbatim:65` / `degradesQuietly…:79` / `jsonEnvelope…:195` + `VectorQaControllerTest:105` / `:147` ⇒ **坐实「降级也绝不能丢头」**：Mock 与非 Tomcat 容器全靠这一发 |
| `M10` `unwrap` 不剥壳 | **RED ×3**：`unwrapsServletResponseWrappers:124` + `csvDownload…:168` + `sseHeader…:218` |
| `M11` 去掉 `ResponseFacade#response` 的字段回退 | **RED ×5**：真机上 Spring 交进来的**正是门面**（门面自己没有 `getCoyoteResponse()`）⇒ 这一支一断，生产路径全断 |
| `M12` 反射字段不 `setAccessible(true)` | **RED ×5**：`response` 是 `protected`、跨包 ⇒ 拿不到就静默降级 |

### 3.44 vector-qa 的**关停日志面**（`System.Logger` 在 JVM 关停时刻会静默丢日志）怎么反向验证（批次 **V8e**，Phase 4）

**触发**：宿主机 §5.1 优雅关停**行为全对**（SIGTERM → 12 s 内父子全退、盘上 `cancelled` + `已取消` +
无 `pid` 键、子进程消失），但 stdout 里**没有**那行「`[vector-qa] 关停：已取消在跑/排队作业 1 个`」，
整个日志文件**无任何 shutdown 痕迹**。手册 §5.1 的验收判据之一就是这行日志。

**根因（探针实测，run1/2/3 各 3 次 + run4/5 各 2 次全部一致 ⇒ 不是竞态偶发；⚠ 用户原本猜
「logback 没注册 shutdownHook ⇒ 没 flush」，真因不是这个）**：`VectorQaLogSink.SYSTEM` 走的是
`System.Logger`，而 JDK 的 `System.Logger` 由 `sun.util.logging.internal.LoggingProviderImpl$JULWrapper`
实现（`ServiceLoader.load(System.LoggerFinder.class)` 实测为空 ⇒ 用的就是 JDK 内建那个）⇒ **两跳**
`System.Logger → JUL → SLF4JBridgeHandler → logback`。而 `java.util.logging.LogManager` **自己**
注册了一个关停钩子（`LogManager$Cleaner`），JVM 关停时它先 `reset()` 掉**所有** JUL handler ⇒ **桥被拆**。

| 时刻 | JUL 根 handler | `System.Logger` 那条 | 直接走 SLF4J 那条 |
| --- | --- | --- | --- |
| 运行期 | `1[org.slf4j.bridge.SLF4JBridgeHandler]` | ✅ 落盘 | ✅ 落盘 |
| **关停时刻** | **`0[]`** | ❌ **全丢（3/3 次）** | ✅ **每次都落** |

`logging.register-shutdown-hook` 的两种取值（Boot 3.3.5 缺省是 `null` = false）下结论**相同**。
两条关停路径（我们自己的 `vector-qa-shutdown` hook 与 Spring 的 `SpringApplicationShutdownHook`
调 `destroyMethod`）在关停时刻 `jul` 都是 `0[]` ⇒ **两条路都会丢**，与用户观测一致。
`VectorQaJobRegistry.cancelAllInFlight()` 自身**无日志** ⇒ 关停路径上只有这一行会受影响。

**修法**：`VectorQaLogSink.SYSTEM` 从 `System.Logger` 换成 **SLF4J** `LoggerFactory.getLogger`，
**logger 名保持 `com.graphbuilder.server.vectorqa` 这个字面量**（刻意不是类名：它对齐的是 Node 侧
那几行 `console.log('[vector-qa]', …)` 的**子系统**，而 vector-qa 的日志分散在 service / web 两个包
的多个类里，用类名会把同一个子系统劈成好几个 logger）⇒ 运行期的输出形状与级别过滤
（`logging.level.com.graphbuilder`）逐字不变，宿主按名字配的 appender 也不用改。
⚠ **core 侧的 `System.Logger` 一律不动**（core 零第三方依赖这条线要守）；其它 server 类
（`AuditStreamService` / `DeployService` / `SshTunnels` / `MinaSshTunnelTransport`）也用 `System.Logger`，
但都**不在关停路径**上 ⇒ 刻意不动，只记这条通用陷阱。

#### 测试 `VectorQaLogSinkTest`（4 例 / 149 行，Java-only）

logback 的 `ListAppender` 挂在**字面量**名 `"com.graphbuilder.server.vectorqa"` 上
（⚠ 不引被测常量 `VectorQaLogSink.LOGGER_NAME`），`@AfterEach` 摘 appender、复原级别、
**并把摘掉的 JUL 根 handler 逐个装回去**（surefire 复用同一个 JVM，别把后面的测试弄哑）。

| 用例 | 钉的是什么 |
| --- | --- |
| `runtimeCallsReachLogbackWithTheirLevels` | 运行期 `info` → **INFO**、`error` → **ERROR**，且 `getLoggerName()` 逐字是那个子系统字面量 |
| `stillReachesLogbackAfterTheJulBridgeIsTornDown` | ⚠ **根因钉**：先把 JUL 根 handler **全摘掉**复现关停时刻（并先断言 `getHandlers()` 已空 ⇒ 现场成立），再调 `SYSTEM.info/error` ⇒ **仍被抓到**。旧实现在这一例上必红 |
| `messageIsPassedThroughVerbatim` | `{}` 与 `{0}` 都不被当占位符（`getArgumentArray()` 为 null）⇒ 调用方「自己拼好整行」的口径没被偷偷改成参数化 |
| `stackTraceFirstLineMatchesTheJsShape` | `stackTraceOf` 的第一行是 `类名: 消息`（与 JS 栈第一行 `TypeError: 消息` 同形 ⇒ 两侧共用一个擦除正则）、留全栈、`null` → `"null"` |

⚠ 另有**装配面的交叉钉**：`ServerConfigurationWiringTest` 补一条
`registry.logSink()` **`isSameAs(VectorQaLogSink.SYSTEM)`**（例数仍 8）⇒ 「注册表拿到的就是生产出口」
不会因为将来换构造参数而悄悄断掉。

#### 反向验证 3 处 → 3 RED（Bug B 那一半，累计 **1058 → 1061**）

| 存活变异 | 判定与判据 |
| --- | --- |
| `M06` `SYSTEM` 改回 `System.Logger` | **RED ×3**：`runtimeCallsReachLogbackWithTheirLevels:84` + `stillReachesLogbackAfterTheJulBridgeIsTornDown:107` + `messageIsPassedThroughVerbatim:117`（测试 JVM 里没装 JUL→SLF4J 桥 ⇒ 三条全丢；`stackTraceOf` 那条与日志框架无关，照绿 ⇒ 红得有分寸） |
| `M07` logger 名换成另一个字面量 | **RED ×1**：`runtimeCallsReachLogbackWithTheirLevels:88` 那颗 `getLoggerName()` 断言。⚠ **只有这一颗会红**——logback 的**父 logger 追加性**让 `…vectorqa.renamed` 的事件照样冒到 `…vectorqa` 的 appender 上 ⇒ 正是「同一条性质要挂对观测点」的例子。⚠ 这条**第一版写成 `VectorQaLogSink.class.getName()`**，接口内自引用触发**类初始化失败**（6 红 7 错、`NoClassDefFoundError`）⇒ **红的理由不对**，已换成「另一个字面量」重跑 |
| `M08` 改写那行关停日志的文案 | **RED ×6**：`VectorQaMaintenanceTest` 的 `hookBodyCancelsTheRunningChild:125` / `stopCancelsTheRunningChildWithSigterm:143` / `stopCancelsQueuedRunsAtOnceAndNeverLaunchesThem:180` / `stopCancelsAnInFlightEmbeddingJob:199` / `hookAndDestroyPathDoNotCancelTwice:215` / `startAfterStopReinstallsHookAndReArmsCancel:235` ⇒ 手册 §5.1 那句验收判据是**逐字**契约，六个观测点都盯着它 |

**12/12 RED、无 GREEN、无 ⓒ/ⓓ**（`M01`–`M12`，其中 Bug A 占 9 条、Bug B 占 3 条）。
源文件已还原（**5 份** md5 与 `/tmp/v8e/backup/` 逐一相同：`ContentTypeWriter` `7e432a5c…` /
`VectorQaController` `dbcf3c1a…` / `AuditStreamController` `6020854a…` / `VectorQaLogSink` `7fa13f74…` /
`VectorQaMaintenance` `3253d1a2…`）。

**账面**：累计 **1049 → 1061 处** = **1012 RED + 35 ⓒ + 8 ⓓ + 5 处变异面已消除
+ 1 处变异体自身编译不过**；「跑绿先怀疑夹具」累计**仍 156**（本轮 **0** 条 GREEN）；
测试例数 **1992 → 2005**（core **1399** + server **606**，测试类 **181 → 183**）；
`@Bean` 装配总数仍 **27**、Bean 覆盖点仍 **25**（vector-qa **8**）、端点数仍 **19**（全工程 **71**）；
三份 golden 的 md5 **逐字未变**（本批**零语料改动**，是 vector-qa 系列第五个「纯验证批」形态：
V8e 是「**补一个 helper + 换一处日志门面 + 补 2 类 13 例**、不动语料」——wire 头的形状与那行日志文案
在 Node 侧的对位物**早在 golden 里**，本轮改的是「**谁在哪一层把它写出去**」）。
⇒ **新立纪律两条**：① **wire 面 ≠ 容器 API 面**——容器会把 `Content-Type` **重新序列化**，
Mock 照不到 ⇒ 钉 wire 必须搭一层**真容器对象**（不绑端口也行）；② **关停路径上别用
`System.Logger`**——JDK 内建的 `LoggerFinder` 把它接到 JUL 上，而 `LogManager$Cleaner`
会在关停时刻把 JUL 的 handler 全 `reset()` 掉。
⚠ **真机复验仍未做**（沙箱禁绑端口）：重新 `mvn -B -o -DskipTests package` 出 fat jar（≈**45 MB**），
照 `../V9-host-runbook.md` §1 起、**§6 第 ⑦⑧ 步**看 `Content-Type` 分号后**有没有那一个空格**、
**§5.1** 发一发 `SIGTERM` 看那行关停日志**出没出来**。

### 3.45 vector-qa 的**关停双路径并发面**（hook 与 `destroyMethod` 谁答、答几次）怎么反向验证（批次 **V8f**，Phase 4）

**触发**：宿主机复验 V8e 的三步**全过**（`package` 成功 **183 类 / 2005 例**、CSV 与 matrix 的 wire 头都是
`text/csv; charset=utf-8`、§5.1 那行关停日志**已落盘**），但同一轮撞出**第五条**：SIGTERM 时那行
「`[vector-qa] 关停：已取消在跑/排队作业 1 个`」打了**两行**——线程名分别是 `[tor-qa-shutdown]` 与
`[ionShutdownHook]`、**同一毫秒**，而手册 §5.1 的验收判据是「**一行**」。
⚠ 这次**用户的猜测是对的**（确实是「两条路径都触发了取消 + 日志」），但真因比「重复执行」更深一层：
**V8b 当时写下并写进 javadoc 的那条不变式是假的**。

**根因**：`VectorQaMaintenance` 有**两条**关停路径，真机 SIGTERM 下它们**同一毫秒并发**：
① `start()` 装的 JVM shutdown hook（线程名 `vector-qa-shutdown`）；
② Spring 的 `@Bean(initMethod = "start", destroyMethod = "stop")`——`SpringApplicationShutdownHook`
关上下文时调 `stop()`。而 `VectorQaJobRegistry.cancelTaskWork(taskId, false)` 对**活跃**运行
只置 `cancelled` 标志、**不清** `runActive`（清它是 waiter 线程在子进程退出**之后**的事）
⇒ 两路**都**还看得见这个作业、各返回 **1**、各打一行日志，还各发一发 `terminate()`、
各等一轮 `KILL_WAIT_MILLIS`（**5 s**）。

| 交错 | 第一路看到的 `runActive` | 第二路看到的 `runActive` | 日志 | SIGTERM | 5 s 等待 |
| --- | --- | --- | --- | --- | --- |
| **顺序**（旧测试钉的那一种） | 挂着 | **已清**（子进程退了、waiter 收完） | 一行 | 一发 | 一轮 |
| **同一毫秒并发**（真机 SIGTERM 的那一种） | 挂着 | **仍挂着** | **两行** | 两发 | **两轮 ⇒ 墙钟可能翻倍** |

⚠ 取消本身**幂等** ⇒ 盘上照样 `cancelled`、子进程照样收干净，**行为无害**；错的是「日志多一行 +
关停墙钟可能翻倍」，以及**那条被写进 javadoc 的假不变式**：
「`cancelAllInFlight()` 天然幂等——第一路收完之后队列已空、`runActive` 已清 ⇒ 第二路返回 0、
连日志都不打」。**那句只在顺序调用时成立**。向量化那一侧是**同一个形状**
（`cancelTaskWork` 对活跃 embed 也只置标志、不清 `embedActive`）。

**为什么 `1992 例全绿`（V8b 那 9 例）照不到**：旧那颗 `hookAndDestroyPathDoNotCancelTwice`
钉的正是**顺序**交错（`shutdownHook().run()` 跑完再 `stop()`）⇒ 与 V8c / V8d / V8e 是**同一族**逃逸：
「**测试钉住一个交错，真机跑另一个交错**」。

**修法**：在 `VectorQaJobRegistry` 里做**逐 job 认领**——`EmbedJob` / `RunJob` 各加一个
`volatile boolean shutdownClaimed`，`cancelAllInFlight()` 在 `lock` 里先把每个 job 认领下来，
**认领到的才取消、才等 `exited` 闩、才计数**，没认领到的**立刻返回 0**
（于是调用方 `cancelled > 0` 那个判定让日志只打一行）。

- ⚠ **刻意不做「只取消一次」的一次性闸门**：闸门会留下 V8b 早就点出的那个洞——两路之间
  **新排进来**的作业永远没人取消。认领挂在 **job 对象**上 ⇒ 新作业是新对象、标志天然 `false`，
  后到那一路照样认领；`stop()` → `start()` 之后同理。唯一还会双计数的窄口是「**同一个** `taskId`
  在两路之间又排进一个**新**作业」，那时多打一行是**据实**的（已写进 javadoc）。
- ⚠ 新增私有 `releaseClaims(...)`：**只在半途抛 `RuntimeException` 时**回滚认领
  （认领了却没真取消 ⇒ 得把机会还给另一路，双保险不能少一重）。
- ⚠ `VectorQaMaintenance.cancelInFlight()` **仍不走 `synchronized`**：抢 `this` 的监视器会让后到那一路
  **阻塞着**等前一路把 5 s + 5 s 走完 ⇒ 关停墙钟翻倍；本轮只把那两处假 javadoc **据实纠正**
  （`VectorQaMaintenance` **178 → 188**）。⚠ **别把 `cancelInFlight()` 改成 `synchronized`「顺手去重」**。
- ⚠ `cancelTaskWork` **一行未动**（它是 golden 对拍面，`routes/vector-qa.js:552`），
  而 `cancelAllInFlight()` **零 golden 覆盖**（Node 侧无对位物）⇒ 改它不动语料。

#### 测试 `VectorQaMaintenanceTest`（**9 → 11 例**，**零新增测试类**）

钉法的关键是**确定性**复现真机那个交错，两件事缺一不可：
① `CyclicBarrier(2)` 让两条路**同一毫秒**放闸（`awaitTogether` 把 `BrokenBarrierException` /
`TimeoutException` 折成断言失败）；② `launcher.ignoreSigterm = true` 让子进程**无视 SIGTERM**
⇒ `runActive` **一直挂着**（waiter 清不了）⇒ 后到那一路**必然**还看得见这个作业。
线程名照宿主机日志里截断后的样子取（`vector-qa-shutdown` / `SpringApplicationShutdownHook`）。

| 用例 | 钉的是什么 |
| --- | --- |
| `hookAndDestroyPathRacingCancelOnlyOnce` | ⚠ **根因钉**：两路同一毫秒并发 ⇒ `signals` 是 `containsExactly("SIGTERM","SIGKILL")`（**不是各来一遍**）、日志 `containsExactly` **一行**、盘上 `cancelled`、`runActive` 已清。V8f 之前这一颗必红（日志两行 + `SIGTERM` 两发） |
| `racingPathsClaimAnInFlightEmbeddingJobOnlyOnce` | 向量化那一侧的**同款**（第二个观测点）：认领互斥若只做在 run 侧，embed 仍会被两路各数一次。⚠ 不吃那 5 s（向量化没有 SIGKILL 可用、关停面也不等它）；⚠ `maintenance.start()` 刻意放在造任务**之前**，避开 `reconcileAll()` 的日志噪音，`containsExactly` 才干净 |
| `hookAndDestroyPathDoNotCancelTwice`（既有） | **顺序**交错那一面（第一路收完、第二路一无所获）。⚠ 它**照不到**真机那个交错 ⇒ `@DisplayName` 与注释已**据实纠正**成「顺序交错」，别把它当并发面的保险 |

#### 反向验证 6 处 → 5 RED + 1 ⓒ（累计 **1061 → 1067**）

`TESTS` 只跑 `VectorQaMaintenanceTest`（11 例）⇒ 本轮**只跑带 `-Dtest` 的一轮子集**
（子集 RED ⇒ 全量必 RED，全量是超集；取舍同 V8e，见 `05-vector-qa-migration-plan.md` §7.2）。

| 存活变异 | 判定与判据 |
| --- | --- |
| `M01` 去掉 **embed** 侧的认领互斥 | **RED ×1**：`racingPathsClaimAnInFlightEmbeddingJobOnlyOnce:241`。⚠ **第一版是 GREEN**——那时只有 run 侧那颗钉子 ⇒ 按第三条判据纪律（**GREEN 先怀疑测试面选窄**）补上 embed 那颗才转红 = 「**一个行为要两个观测点**」的又一次兑现 |
| `M01b` 去掉 **run** 侧的认领互斥（= **真机那个 bug 原样**） | **RED ×1**：`hookAndDestroyPathRacingCancelOnlyOnce:300`（日志两行 + `SIGTERM` 两发） |
| `M02` 「不等认领、一律等活跃运行」 | **RED ×1**：`hookAndDestroyPathRacingCancelOnlyOnce:300` ⇒ 钉住「没认领到的那一路**连等都不等**」（这就是墙钟不翻倍的那一半） |
| `M03` 去掉 `cancelled > 0` 的判定 | **RED ×4**：`racingPathsClaimAnInFlightEmbeddingJobOnlyOnce:241` / `hookAndDestroyPathDoNotCancelTwice:263` / `hookAndDestroyPathRacingCancelOnlyOnce:303` / `stopWithoutJobsIsSilentAndIdempotent:332` ⇒ 「没作业就一声不响」与「只打一行」是同一个判定的两面 |
| `M05` 「认领到了也不等 `exited` 闩」 | **RED ×5**：`stopCancelsTheRunningChildWithSigterm:142` / `stopEscalatesToSigkillWhenSigtermIsIgnored:160` / `hookAndDestroyPathDoNotCancelTwice:264` / `hookAndDestroyPathRacingCancelOnlyOnce:300` / `startAfterStopReinstallsHookAndReArmsCancel:323` ⇒ V8b 那条「判据挂 `exited` **闩**、不挂 `finished` 标志」的纪律仍在守着 |
| `M04` 去掉 `releaseClaims` 的回滚 | **GREEN ⇒ 记 1 条新 ⓒ**（**无观测点**）：要让 `cancelTaskWork` 半途抛 `RuntimeException` 得往 store 做**故障注入**，而沙箱是 **root**、`chmod` 那套失效 ⇒ 没有不引入新接缝的钉法。⚠ 它**不是等价变异**：真机上 store 写失败时，回滚就是「另一路还能收」的那一重保险 |

**账面**：累计 **1061 → 1067 处** = **1017 RED + 36 ⓒ + 8 ⓓ + 5 处变异面已消除
+ 1 处变异体自身编译不过**；「跑绿先怀疑夹具」累计 **156 → 158**（本轮 **2** 条 GREEN：
`M01` 第一版 = **测试面选窄**、`M04` = **无观测点**）；
测试例数 **2005 → 2007**（core **1399** + server **608**，测试类仍 **183**、`VectorQaMaintenanceTest` **9 → 11**）；
主代码 **+73 行**（`VectorQaJobRegistry` **1202 → 1265**、`VectorQaMaintenance` **178 → 188**）、
测试 **+98 行**；`@Bean` 装配总数仍 **27**、Bean 覆盖点仍 **25**（vector-qa **8**）、端点数仍 **19**
（全工程 **71**）、**零新类 / 零新依赖 / 零改 `pom.xml`**；
三份 golden 的 md5 **逐字未变**（本批**零语料改动**，是 vector-qa 系列**第六个**「纯验证批」形态：
V8f 是「**给既有方法加并发互斥 + 补 2 例**、不动语料」——Node 侧根本没有「两条关停路径」这回事）。
源文件已还原（**2 份** md5 与 `/tmp/v8f/backup/` 逐一相同：`VectorQaJobRegistry` `650616c4…` /
`VectorQaMaintenance` `34a9aa4c…`）。
⇒ **新立纪律一条**：**并发面也是被测面**——双路径/多线程的**互斥**不能用**顺序**调用钉；
钉法 = `CyclicBarrier` 同毫秒放闸 + 让状态**挂住**（`ignoreSigterm=true` 让 `runActive` 不被 waiter 清掉）
做**确定性**复现，断言用 `containsExactly`（不是 `contains`）。
⚠ **真机复验仍未做**（沙箱禁绑端口、也发不了真 SIGTERM 给一个 fat jar）：重新
`mvn -B -o -DskipTests package` 出 fat jar（≈**45 MB**），照 `../V9-host-runbook.md` **§5.1**
发一发 `SIGTERM` ⇒ 那行日志 `grep -c` 应为 **1**（V8f 之前是同一毫秒的 **2**），
且**关停墙钟不再翻倍**（只等一轮 5 s + 5 s）。

### 3.46 vector-qa 的**取消对队列推进的原子性**（`cancelAllInFlight()` 与 `pumpRuns()` 谁让谁）怎么反向验证（批次 **V8g**，Phase 4）

**触发**：`V8f` 收尾时在沙箱重跑定向门禁 `-Dtest=VectorQaMaintenanceTest`，**11 例里挂了 1 例**——
`stopCancelsQueuedRunsAtOnceAndNeverLaunchesThem` 报 `expected: "cancelled" but was: "queued"`、
整例 **10.04 s**（同轮其余 10 例全绿）。三条自证把「本轮改坏了」排除掉：
① 单跑那 1 例 **0.379 s 全绿**；② 整类连跑 **10 次全绿**（8 次循环 + 2 次单跑）⇒ 约 **1/11** 的间歇性；
③ 三份源码与 `V8f` 收尾时**逐字节相同**（`VectorQaJobRegistry` `650616c4…` / `VectorQaMaintenance`
`34a9aa4c…` / 测试类 `d175c20e…`，mtime 也没动）⇒ **不是本轮引入的**，是一直存在的竞态这一次撞上了。
⚠ `V8` 立的那条纪律是「**跑绿先怀疑夹具**」，它的反面同样成立：**跑红先怀疑被测代码**。
**不许靠复跑洗绿**——「复跑十次全绿」恰恰是**窄窗口真竞态**的特征，不是「夹具偶发」的特征。

**根因**：`cancelAllInFlight()` 当时的结构是「**认领在 `lock` 里、按 `taskId` 逐个取消在锁外**」。
取消活跃运行（`cancelTaskWork` 里那一发 `child.terminate()`）会让 waiter 线程走
`finishRun` → `synchronized(lock){ runActive = null; }` → `exited.countDown()` → **`pumpRuns()`**，
而 `pumpRuns()` 一看活跃位空了、队列里还有 ⇒ **把排队那条提起来并真启动子进程**。
于是第二轮 `cancelTaskWork(第二条)` 有三种结局，取决于它抢到哪一刻：

| 第二轮抢到的时刻 | 结果 |
| --- | --- |
| 在 waiter 的 `pumpRuns()` **之前** | 排队那条还在 `runQueue` 里 ⇒ 摘出来 + `markRunCancelled` ⇒ **绿**（绝大多数时候走这一支） |
| 在 `runActive = job2` 之后、`launcher.launch(...)` **返回之前** | `job2.child` 还是 `null`（它是 `launch` 返回**之后**才写进 job 的）⇒ 置了 `cancelled` 却**一发 `terminate()` 都发不出去**，而子进程**照样被启动** ⇒ 盘上停在 **`queued`**、关停期间**白起一个子进程** |
| 在 `launch(...)` **返回之后** | `terminate()` 发得出去 ⇒ 盘上 `cancelled`，但 `launches` 多一条 ⇒ 断言「排队的作业不会被顺手启动」**红** |

实测那次失败落在**中间那一支**，三个症状逐字对上：盘上 `queued`（`expected: "cancelled" but was: "queued"`）、
`launches` 只有一条（那一发 `launch` 还没记上去就被断言读走了）、整例 **10.04 s**
（`tearDown` 的 `registry.awaitIdle(10 s)` 等不到「活跃位已清 + 队列已空」⇒ 空转满 10 s）。
⚠ **真机上这一支的后果**：关停期间**新起一个计算子进程**（父进程正在退 ⇒ 它成了孤儿，
只能靠 `V6` 那个「worker 轮询父 PID」的看门狗在 ≤3 s 内自退），而盘上那条运行**停在 `queued`**，
要等下次启动的 `StartupReconciler` 才收敛成 `interrupted`（= 手册 **§5.3** 那条判据的**误触发**）。
⚠ **Node 侧没有这个竞态**：`cancelAllInFlight` 的对位物在 Node 里根本不存在，而 `cancelTaskWork`
（`routes/vector-qa.js:552`）是**单线程同步**跑完的 ⇒ 那个循环**天生原子**。所以这一面又是
**Java 独有**（同 `V8b` 的「父死子亡」与 `V8f` 的「两条关停路径」）⇒ **零 golden 覆盖、零语料改动**。

**修法**：把**认领 + 取消**并进**同一次** `synchronized (lock)`。
`lock` 是**可重入**的（`cancelTaskWork` 自己也要它），且这一段里**没有任何**「等闩 / 等子进程」的动作
⇒ 不会自锁；waiter 于是卡在 `finishRun` 的 `synchronized(lock)` 上，`pumpRuns()` 只会看到**已清空**的队列。
⚠ 真正要等子进程退出的那段（`await(active.exited, KILL_WAIT_MILLIS)` + 升级 SIGKILL）**刻意留在锁外**——
挪进去就是**自锁**：waiter 拿不到 `lock` ⇒ `exited` 永远不落 ⇒ 白等 5 s + 5 s
（变异 `G02` 实测 **5 红 / 整类 81.32 s**，就是这一条的钉子）。
⚠ `cancelTaskWork` 仍**一行未动**（golden 对拍面）；`VectorQaJobRegistry` **1265 → 1280**
（+15 行，全是注释与缩进）。

#### 测试 `VectorQaMaintenanceTest`（**11 → 12 例**，**零新增测试类**，`541 → 580` 行）

钉法的关键还是**确定性**：那个窗口只有几微秒（`runActive = job2` 到 `launches.add(runId)` 之间），
靠「多跑几次」永远钉不住。所以给 `RecordingLauncher` 加一个 `signalDelayMillis`——
**发完信号后卡在调用方线程里** 400 ms ⇒ 主线程还堵在 `cancelTaskWork(第一条)` 的 `terminate()` 里，
waiter 有充足时间把 `finishRun` + `pumpRuns()` 跑完 ⇒ 窗口从「几微秒」变成「**必然命中**」。

| 用例 | 钉的是什么 |
| --- | --- |
| `cancellingTheActiveRunMustNotPumpTheQueuedOne` | ⚠ **根因钉**：一条活跃 + 一条排队，`stop()` 之后 `launches` **仍只有一条**（排队那条没被顺手拉起来）、`signals` 只有一发 `SIGTERM`、两条运行都 `cancelled`、`runActive` 已清、`runQueue` 已空、日志仍是「2 个」 |
| `stopCancelsQueuedRunsAtOnceAndNeverLaunchesThem`（既有，`V8b`） | 同一个性质的**窄窗口版**——它**本来就是冲这条写的**（`containsExactly(active)`），只是没有延时仪器 ⇒ 11 次才撞上 1 次。⚠ **保留不动**：它钉的是「不加仪器时也应当成立」的那一面 |
| 其余 10 例（`V8b` 8 + `V8f` 2） | 关停面的装/摘、SIGTERM → 5 s → SIGKILL、向量化只置标志、双路径的**顺序**与**并发**互斥 ⇒ 重构后**一例未松**（`G03` 专门验这一点） |

#### 反向验证 4 处 → 3 RED + 1 ⓒ（累计 **1067 → 1071**）

`TESTS` 只跑 `VectorQaMaintenanceTest`（12 例）⇒ 同 `V8e` / `V8f`，本轮**只跑带 `-Dtest` 的一轮子集**
（子集 RED ⇒ 全量必 RED，全量是超集；取舍见 `05-vector-qa-migration-plan.md` §7.2）。

| 存活变异 | 判定与判据 |
| --- | --- |
| `G01` 把取消循环挪回**锁外**（= `V8f` 的结构） | **RED ×1**：`cancellingTheActiveRunMustNotPumpTheQueuedOne:206`（`launches` 里真的多出排队那条的 runId）⇒ 这一颗就是**修复本身**的钉子 |
| `G02` 把「等子进程退出 + 升级 SIGKILL」也塞进锁里 | **RED ×5**：`cancellingTheActiveRunMustNotPumpTheQueuedOne:207` / `hookAndDestroyPathDoNotCancelTwice:291` / `hookBodyCancelsTheRunningChild:127` / `startAfterStopReinstallsHookAndReArmsCancel:351` / `stopCancelsTheRunningChildWithSigterm:140`；整类 **81.32 s**（每例白等 5 s + 5 s）⇒ 钉住「**await 必须在锁外**」 |
| `G03` 去掉 run 侧的**认领互斥**（= `V8f` 的 `M01b` 在新结构里重跑） | **RED ×1**：`hookAndDestroyPathRacingCancelOnlyOnce:329` ⇒ 证明这次重构**没把 V8f 的钉子弄松** |
| `G04` 去掉 `releaseClaims` 的回滚 | **GREEN**（与 `V8f` 的 `M04` 是**同一面**）⇒ 仍是那条**无观测点**的 ⓒ：要让 `cancelTaskWork` 半途抛得往 store 做**故障注入**，而沙箱是 **root**、`chmod` 那套失效 |

**账面**：累计 **1067 → 1071 处** = **1020 RED + 37 ⓒ + 8 ⓓ + 5 处变异面已消除
+ 1 处变异体自身编译不过**；「跑绿先怀疑夹具」累计 **158 → 159**（本轮 **1** 条 GREEN：`G04` = **无观测点**）；
测试例数 **2007 → 2008**（core **1399** + server **609**，测试类仍 **183**、`VectorQaMaintenanceTest` **11 → 12**）；
主代码 **+15 行**（`VectorQaJobRegistry` **1265 → 1280**）、测试 **+39 行**（`541 → 580`）；
`@Bean` 装配总数仍 **27**、Bean 覆盖点仍 **25**（vector-qa **8**）、端点数仍 **19**（全工程 **71**）、
**零新类 / 零新依赖 / 零改 `pom.xml`**；
三份 golden 的 md5 **逐字未变**（本批**零语料改动**，是 vector-qa 系列**第七个**「纯验证批」形态：
V8g 是「**把两段并进一次持锁 + 补 1 例**、不动语料」——Node 单线程 ⇒ 那个循环天生原子，没有对位物）。
源文件已还原（**2 份** md5 与 `/tmp/v8g/backup/` 逐一相同：`VectorQaJobRegistry` `e5edf72c…` /
`VectorQaMaintenance` `34a9aa4c…`）。
⇒ **新立纪律一条**：**间歇性失败一律当缺陷查到底、不许靠复跑洗绿**；
钉法 = 给假协作者加一个**延时旋钮**（这里是 `signalDelayMillis`），把窄窗口放大成必然命中，
做到「**修前确定性 RED、修后确定性 GREEN**」，而不是「跑十次红一次」。
⚠ **这一面在沙箱里已确定性钉住**（不依赖端口与真 SIGTERM）⇒ 宿主机**不需要新步骤**；
重打包后照 `../V9-host-runbook.md` **§5.1** 复验即可（要专门验就起**两条**运行再 SIGTERM：
盘上两条都应是 `cancelled`、`pgrep -af VectorQaWorkerMain` **不许**冒出第二个子进程）。

### 3.47 vector-qa 的**关停日志与 logging 系统 teardown 的发生顺序**怎么反向验证（批次 **V8h**，Phase 4）

**触发**：用户在宿主机复验 `V8f`/`V8g`（手册 **§5.1**）——**行为面全部正确**（在作业真 `running` 时发
`SIGTERM`：父进程 **12 s** 内退出、盘上那条运行落 `cancelled` + `已取消` + 无 `pid` 键、**零孤儿**子进程、
重启后 `StartupReconciler` 收敛正常），但**日志面出现回归**：`V8e` 时那行
「`[vector-qa] 关停：已取消在跑/排队作业 1 个`」能打出来（当时是**两行** ⇒ 那正是 `V8f` 修的），
`V8f` 修成一行之后，真机 `SIGTERM` 场景下它变成了 **0 行**——stdout 重定向文件里
`grep -c '关停'` = **0**，而且**整个关停阶段没有任何日志输出**。用户给的两条猜测是
「`V8f` 的逐 job 认领改造后**日志路径没走到**」或「logback 在 JVM 退出时**没 flush**」。

⚠ **两条猜测都被实证否证**（这一条比结论本身更重要：它说明「关停时刻的日志缺失」有**第三种**成因，
既不是「没调用」也不是「没刷盘」，而是「**调用时接收方已经被停掉了**」）。

**探针与铁证**（`/tmp/v8h/`，沙箱内**真 JVM + 真 `SIGTERM`**，不绑端口）：探针用**真的**
`VectorQaStore` / `VectorQaJobRegistry` / `VectorQaMaintenance` / `VectorQaLogSink.SYSTEM`，
只有「计算子进程」是假的（`StubbornLauncher`：无视 `SIGTERM`、只有 `SIGKILL` 才退 = 宿主机真 worker 的行为），
上下文用 `SpringApplicationBuilder(Cfg.class).web(WebApplicationType.NONE)`，
`@Bean(initMethod = "start", destroyMethod = "stop")` 与生产**逐字同形**；
日志出口包一层 `TracingSink`：既走**真的** SLF4J/logback，又用裸 `FileWriter` 往旁路 trace 里记
「这次调用**发生过**」。修前基线 `r1`（`kill -TERM` 精确打 java pid，`exit=143`、墙钟 **5.02 s**）：

| 观测面 | 修前 `r1` 的结果 |
| --- | --- |
| stdout 里 `grep -c '关停：已取消'` | **0** |
| 旁路 trace | `[vector-qa-shutdown] child.terminate()` → **+5.00 s** `child.destroy()` → `logSink.info CALLED: [vector-qa] 关停：已取消在跑/排队作业 1 个` → `logSink.info RETURNED` |
| trace 里有没有 `[ionShutdownHook]` 的 `logSink` 调用 | **没有** ⇒ `destroyMethod` 那一路**认领不到、立刻返回 0**，连日志语句都没走到 |

⇒ **「日志路径没走到」否证**（`logSink.info` 明明被调用了，`cancelled == 1`、认领与计数全对）；
**「没 flush」否证**（logback 的 `ConsoleAppender` 是**立即写**、没有缓冲可 flush——它是**被 stop 掉了**）。

**根因**（`javap -p -c` 反编译 `spring-boot-3.3.5.jar` 逐条核过）：

1. `logging.register-shutdown-hook` 的**缺省值是 `true`**（从 jar 里的
   `META-INF/spring-configuration-metadata.json` 读出 `default = True`；工程 `application.yml`
   **没有**这个键 ⇒ 吃缺省）。
2. `LoggingApplicationListener.registerShutdownHookIfNecessary` 把
   `LogbackLoggingSystem.getShutdownHandler()` 注册进 `SpringApplication.getShutdownHandlers()`，
   而那个 handler 的字节码就是 **`LoggerContext.stop()`**。
3. `SpringApplicationShutdownHook.run()` 的字节码是**三次顺序 `Set.forEach`**：
   ① `contexts.forEach(this::closeAndWait)` ② `closedContexts.forEach(…)` ③ **`handlerActions.forEach(Runnable::run)`**
   ⇒ **logback 的 stop 发生在所有上下文关完之后、同一个线程里**。
4. `closeAndWait` **同步**调 `context.close()`（就跑在 `SpringApplicationShutdownHook` 线程上 ⇒ 正好对上
   用户看到的线程名 `[ionShutdownHook]`），之后按 `TIMEOUT = TimeUnit.MINUTES.toMillis(10)`
   = **10 分钟**轮询 `isActive()`（`SLEEP = 50 ms`）⇒ **在 `stop()` 里阻塞十几秒完全安全**。
5. 于是链条闭合：`V8f` 的逐 job 认领让 hook 那一路（**没有**关上下文的开销、天生有 head start）
   **几乎总是先抢到**作业 ⇒ `destroyMethod` 那一路数到 `0`、**毫秒级返回** ⇒ `context.close()` 立刻走完
   ⇒ 第 ③ 步把 **logback 停掉** ⇒ hook 那一路在 **t+5 s**（真机 t+10 s）才写的那行日志
   **落进了死 appender**。这也解释了「整个关停阶段无任何日志输出」：logback 停了以后什么都落不了。
6. ⚠ **`V8e` 时为什么看得见**（那时是**两行**）：`V8f` 之前两路**各跑完整一轮**（各等 5 s + 5 s）
   ⇒ `stop()` 把 `context.close()` **阻塞了 ~10 s** ⇒ logback 一直活着 ⇒ 两行都落盘。
   **`V8f` 修掉「两行」的同时，无意中也拆掉了「挡住 logback teardown」这个副作用** ⇒ 变成 0 行。

**修法**：把那个**副作用升格成显式契约**——`VectorQaMaintenance` 里加一个「**关停轮次闩**」
（`roundLock` + `roundLatch`）：**后到的那一路必须 join 先到那一路的完整一轮（含日志语句本身）才返回**。
`enterRound()` **先换闩再 await**（顺序反了会留一个「第三路看到我还没挂牌」的窗口）、
`exitRound()` 的 `countDown` **刻意放在日志之后**（放在之前 = 闩不再代表「日志写完」，变异 `H02` 就是它）、
join **有上界** `ROUND_JOIN_MILLIS = KILL_WAIT_MILLIS * 2 + 1000` ≈ **11 s**（= 一轮关停的最坏耗时：
对活跃运行最多等两轮 `KILL_WAIT`，再留 1 s 给写盘与日志；≪ Spring 自己的 10 分钟）、
join 之后**仍然跑自己那一遍**（⇒ `V8f` 那个「一次性闸门会漏掉两路之间新排进来的作业」的洞**没被重新打开**，
变异 `H03` 就是把 join 换成闸门、**RED**）。
⚠ **无死锁**：`stop()` 是 `synchronized(this)`，但 hook 体走的 `cancelInFlight()` **刻意不 `synchronized`**
⇒ 后到那一路等的是 `roundLatch`（**不需要** `this` 监视器）；`roundLock` 段内**绝不 await**。
⚠ **墙钟仍是一轮**：join 的是**同一轮**、不是「再来一轮」⇒ `V8f` 压回来的「不翻倍」没丢
（探针实测修前 `r1` **5.0217 s** / 修后 `r2`–`r4` **5.0244 / 5.0239 / 5.0232 s**，逐轮同量级）。
⚠ `VectorQaJobRegistry` **一行未改**（md5 仍 `e5edf72c…`、`grep -c shutdownClaimed` 仍 **8**）
⇒ `V8g` 划好的锁边界与 `G01`/`G02` 全保持；`cancelTaskWork` 仍一行未动（golden 对拍面）。
⚠ **别去改 `logging.register-shutdown-hook` 来「修」这一条**：那只是把症状掩盖掉（且宿主自己的配置未必跟着改），
真因是「**日志语句与 logging 系统 teardown 之间没有发生顺序关系**」。

**修后探针复验**（`r2`/`r3`/`r4` 三轮，同一支探针、只换成修后炸开的 fat jar）：
`grep -c '关停：已取消'` = **1 / 1 / 1**，stdout 里那一行是
`INFO … [tor-qa-shutdown] com.graphbuilder.server.vectorqa : [vector-qa] 关停：已取消在跑/排队作业 1 个`
（**logger 名字面量不变**、线程名是 hook 那一路），旁路 trace 里 `logSink.info CALLED` 与
**stdout 那一行的时间戳逐毫秒对上** ⇒ 它是在 logback 还活着时写出去的。

#### 测试 `VectorQaMaintenanceTest`（**12 → 13 例**，**零新增测试类**，`580 → 642` 行）

钉法仍是「**给假协作者加延时旋钮**」（`V8g` 立的纪律）：这一颗的假协作者是**日志出口本身**。
`CollectingLogs` 加两个旋钮——`enteredShutdownLine`（一进 `info()` 且文案含「关停」就 `countDown`，
让主线程**确定性地**知道「另一路已经进到那行日志里」）与 `logDelayMillis`（把「进了 `info()` 但还没写完」
这个原本几微秒的窗口放大成必然命中；真机上它就是「等满 `KILL_WAIT` 才写」的那 5–10 s）。

| 用例 | 钉的是什么 |
| --- | --- |
| `theLatePathMustNotReturnBeforeTheShutdownLogLineIsWritten` | ⚠ **根因钉**：hook 那一路先起跑并**卡在日志里**（`logDelayMillis = 400`），主线程随后调 `stop()`，断 **`stop()` 返回的那一刻** `logs.lines()` 已经 `containsExactly` 那一行。⚠ 断言必须是这个**顺序**性质：只断「最终有那一行」的话，**没有 join 也一样绿**（hook 线程迟早写完）⇒ 照不到本 bug。修前**确定性 RED**（`stop()` **0.023 s** 就返回了，日志还差 400 ms） |
| 其余 12 例（`V8b` 9 + `V8f` 2 + `V8g` 1） | 关停面的装/摘、`SIGTERM` → 5 s → `SIGKILL`、向量化只置标志、双路径的**顺序**与**并发**互斥、取消对 `pumpRuns()` 的原子性 ⇒ 加了 join 之后**一例未松**（`M03r`/`M05r`/`G01`/`G02r` 专门验这一点） |

#### 反向验证 **新增 5 处 → 3 RED + 1 ⓒ + 1 ⓓ**，另**重跑前批 7 处**（其中 **2 处 RED → GREEN**，登记「变异面已消除」）

`TESTS` 只跑 `VectorQaMaintenanceTest`（13 例）⇒ 同 `V8e`–`V8g`，本轮**只跑带 `-Dtest` 的一轮子集**
（子集 RED ⇒ 全量必 RED，全量是超集；取舍见 `05-vector-qa-migration-plan.md` §7.2）。

| 存活变异 | 判定与判据 |
| --- | --- |
| `H01` 后到那一路**不 join**（= `V8f`/`V8g` 的行为） | **RED ×1**：`theLatePathMustNotReturnBeforeTheShutdownLogLineIsWritten:371` ⇒ 这一颗就是**修复本身**的钉子 |
| `H02` `countDown` 挪到**日志之前** | **RED ×1**：同一条 `:371` ⇒ 钉住「闩必须代表**日志写完**」这个**顺序**，不是「代表取消做完」 |
| `H03` 把 join 换成「**一次性闸门**」（= `V8f` 刻意拒绝的那条路） | **RED ×1**：`startAfterStopReinstallsHookAndReArmsCancel:393`（`stop()` → `start()` 之后那一轮被闸门吃掉）⇒ 钉住「join 之后**仍跑自己那一遍**」 |
| `H04` 去掉 join 的**上界**（`await(11 s)` → 无限 `await()`） | **GREEN ⇒ 记 1 条新 ⓒ**。判据：在**全部「一轮 ≤ 11 s」的可达输入**上与原码**恒等**（join 都会成功醒）；唯一能区分两者的输入是「一轮 > 11 s」，而那种输入下原码是**刻意**放弃等待（宁可丢那行日志，也不让 JVM 被一条挂死的关停路径钉住），变异体反而更「对」⇒ **不构成断言面**。上界是**安全阀**、不是行为契约；⚠ 真要钉它得跑一颗 **>11 s** 的用例并在套件里留一条**永久阻塞**的线程，代价与收益不成比例 ⇒ 记为遗留 |
| `H05` `enterRound` 改成**先 await 再换闩** | **GREEN ⇒ 记 1 条新 ⓓ**（第 **9** 条）。判据：两者的差别只在「**第三条**关停路径恰好在『我已放闸、但还没挂牌』的窗口里进来」时才出现，而生产上关停路径**只有两条**（JVM hook 与 `destroyMethod`）⇒ 那条分支**不可达**。⚠ 仍按「先挂牌再 await」写：宿主若自己再调一次 `stop()`（例如平台定时任务与 Spring 关停撞在一起）就不留窗口，属**防御性**代码 |
| `H06` = `V8f` 的 `M01` 在新结构里（去掉**向量化**侧的认领互斥） | **RED ×1**：`racingPathsClaimAnInFlightEmbeddingJobOnlyOnce:275` ⇒ 「逐 job 认领」这个机制**本身仍被钉住**（embed 作业阻塞在端口调用里、两轮之间**必然仍在册**） |
| `G01` = `V8g` 的 `G01`（取消循环挪回**锁外**） | **RED ×1**：`cancellingTheActiveRunMustNotPumpTheQueuedOne:211` ⇒ `V8g` 的钉子**没被这轮重构弄松** |
| `M03r` = `V8f` 的 `M03`（去掉 `cancelled > 0` 的判定） | **RED ×5**（比 `V8f` 的 4 红**多一颗** = 新钉 `:371`）⇒ 「只打一行」的判定仍承重 |
| `M05r` = `V8f` 的 `M05`（认领到了也不等 `exited` 闩） | **RED ×6**（比 `V8f` 的 5 红**多一颗** = 新钉 `:371`）⇒ 「判据挂闩不挂标志」那条纪律仍在守着 |
| `G02r` = `V8g` 的 `G02`（等闩塞进锁里 = **自锁**） | **RED ×6**、整类 **91.73 s**（`V8g` 实测 81.32 s，多出来的正是新钉那一轮）⇒ 「await 必须在锁外」仍承重 |
| `G03` = `V8g` 的 `G03` / `V8f` 的 `M01b`（去掉 **run** 侧的认领互斥） | ⚠ **RED → GREEN ⇒ 登记「变异面已消除」**（第 **6** 处）。判据见下 |
| `H07` `G03` 的同面探针（只去掉认领标志的**写入**、保留读） | **GREEN** ⇒ 与 `G03` 是**同一个面**，只登记一处、不重复计数 |
| `M02r` = `V8f` 的 `M02`（不等认领、一律等活跃运行） | ⚠ **RED → GREEN ⇒ 登记「变异面已消除」**（第 **7** 处）。判据见下 |

⚠⚠ **两处 `RED → GREEN` 的判据（这是本轮最需要说清的一条，按「跑绿先怀疑夹具」的纪律查到底了）**：
`V8h` 的 join 把两条关停路径**完全串行化**——后到那一路的 `cancelAllInFlight()` 是在先到那一路
**连日志都打完之后**才开始的。而先到那一路**不等到活跃子进程退出就不返回**
（`await(active.exited, KILL_WAIT_MILLIS)` + 升级 `SIGKILL` 再等一轮），子进程一退，waiter 就走
`finishRun` 清掉 `runActive` ⇒ 后到那一路进来时 `cancelTaskWork` 的
「`runActive != null && taskId` 相同 ⇒ `runs++`」那一段**根本命中不了**
（⚠ 它对活跃运行**不查**是否已取消过，所以「命中不了」的唯一原因就是**活跃位已清**）。
于是这两个变异体**没有可观测的差别**了：

| 变异 | `V8f`/`V8g` 时为什么红 | `V8h` 之后为什么不红 |
| --- | --- | --- |
| `G03` / `M01b`（run 侧认领互斥） | 两轮**重叠** ⇒ 同一个 `RunJob` 被两路各数一次 ⇒ **两行**日志 | 两轮**串行**，第二轮进来时 `runActive` 已被 waiter 清掉 ⇒ 数不到东西，认领与否都一样 |
| `M02`（不等认领、一律等活跃运行） | 没认领到的那一路**也去等 + 也升级 `SIGKILL`** ⇒ 墙钟翻倍、`signals` 多一发 | 第二轮进来时子进程**早已退出** ⇒ `await(exited)` **立刻**返回 true ⇒ 既不多等也不多杀 |

⇒ 结论**不是**「run 侧认领变成死代码了」，而是「**它的观测点被 join 吃掉了**」：认领仍然是**承重**的，
但只在两种病态输入下才可见——① join **超界**（一轮 > 11 s）⇒ 两轮重新重叠；
② 子进程**连 `SIGKILL` 都不理**（例如卡在 D 状态）⇒ 第一轮返回时作业**仍在册**、第二轮照样看得见它。
⚠ 钉这两种输入都需要一轮 **2 × `KILL_WAIT` = 10 s** 且与 **11 s** 上界只差 **1 s** ⇒ 会引入**间歇性**
（`V8g` 立的硬纪律**不允许**），所以**刻意不加**，改为登记「变异面已消除」并把这条写进遗留。
⚠ 同时**向量化侧的认领仍然确定性 RED**（`H06`）⇒ 「逐 job 认领」这个机制**整体仍在被看守**，
只是 run 那一侧的观测点消失了；这也正好兑现了 `V8f` 立的那条「**一个行为要两个观测点**」——
现在 run 侧那个观测点被上游的串行化拿走了，剩下 embed 侧这一个。

**账面**：累计 **1071 → 1078 处** = **1023 RED + 38 ⓒ + 9 ⓓ + 7 处变异面已消除
+ 1 处变异体自身编译不过**（本轮**新增 5 处** = `H01`–`H05`；另**重跑前批 7 处** = `H06`/`G01`/`M03r`/`M05r`/`G02r`/`G03`/`M02r`
＋1 颗同面探针 `H07`，其中 **2 处**由 RED 转 GREEN ⇒ 登记消除，**不计入新增**）；
「跑绿先怀疑夹具」累计 **159 → 164**（本轮 **5** 条 GREEN：`H04` ⓒ / `H05` ⓓ / `G03`、`M02r` 变异面已消除 / `H07` 同面）；
测试例数 **2008 → 2009**（core **1399** + server **610**，测试类仍 **183**、`VectorQaMaintenanceTest` **12 → 13**）；
主代码 **+123 行**（`VectorQaMaintenance` **188 → 296**、`VectorQaLogSink` **84 → 99**，两边**全是**契约注释与一个闩）、
测试 **+62 行**（`580 → 642`）；
`@Bean` 装配总数仍 **27**、Bean 覆盖点仍 **25**（vector-qa **8**）、端点数仍 **19**（全工程 **71**）、
**零新类 / 零新 `@Bean` / 零新依赖 / 零改 `pom.xml`**；
三份 golden 的 md5 **逐字未变**（本批**零语料改动**，是 vector-qa 系列**第八个**「纯验证批」形态：
`V8h` 是「**给两条关停路径之间加一个顺序闩 + 补 1 例**、不动语料」——Node 侧**没有对位物**：
单线程 + `console.log` **天生直达 stdout**，既没有「两条关停路径」，也没有「logging 系统会被框架停掉」这回事）；
源文件已还原（**2 份** md5 与 `/tmp/v8h/backup/` 逐一相同：`VectorQaJobRegistry` `e5edf72c…` /
`VectorQaMaintenance` `367953ce…`）。
⇒ **新立纪律两条**：① **「日志能不能落盘」是发生顺序问题，不是门面选择问题**——`V8e` 把出口从
`System.Logger` 换到 SLF4J 只保证了「**有人接**」，不保证「**接的时候还活着**」；凡是**在关停路径上
与框架并发写日志**的代码，都必须有一个**顺序闩**把自己挡在 logging teardown 之前。
② **给一个重复副作用去重时，要先查它是不是顺带承担着另一个隐性职责**——`V8f` 把「两行」修成「一行」时，
顺手拆掉了「`stop()` 阻塞 `context.close()` ⇒ logback 还活着」这个**没人写下来的契约**，
于是修好一个偏差、开出另一个（`0 行` 比 `2 行` 更难发现：行为面全对）。
⚠ **这一面在沙箱里已用真 JVM + 真 `SIGTERM` 确定性钉住**（不依赖端口）⇒ 宿主机**不需要新步骤**；
重打包后照 `../V9-host-runbook.md` **§5.1** 复验即可：那行 `grep -c` 应为 **1**
（`V8f` 之前是 **2**、`V8f`–`V8g` 是 **0**），行为面判据**不变**。

## 4. JS ↔ Java 语义差异专项

这四类是本次移植真正踩到的坑，每一类都有对应的看门狗用例。

### 4.1 数字：`JSON.stringify(1.0) === "1"`

JS 的 number 不分整型/浮点，Jackson 的 `DoubleNode(1.0)` 序列化成 `1.0`。
凡是 Node 侧直接输出数字的地方都必须归一，否则产物逐字节不一致：

- `Json.putNumber(node, field, double)` —— 整值降级为 long。
  用于 `QualityScore.metricsJson`（`largestRatio` / `edgeNodeRatio` / `orphanRatio`）
  与 `GraphDeployDiff` 的 `changeRate` / `idDriftRate`。
- `Json.canonicalize` 内部的 `numberText` —— 整值浮点按 JS 写法输出。
  这一处最隐蔽：基线数据从图库还原时数字常是整型，目标文档里可能写成 `1.0`，
  串不同就会把整个节点判成「变更」。
- 极端量级（`>= 1e21` 或 `< 1e-6`，JS 会切到科学计数法）在**图文档**里不存在，
  已在 `Json.numberText` 的 Javadoc 里写明。
- `core/text/JsNumbers`（批次 2D-2）—— 完整的 JS「数字 → 字符串」口径：
  `toString` / `toFixed` / `toPrecision` / `toExponential` / `round` / `floor` / `toInt32`。
  它正好覆盖上面那条极端量级：xlsx 的 AOA **每格预字符串化**成 TextNode 就是靠它，
  否则 `sheetEntry` 会走 `Json.numberText`，在 `>= 1e21` / `< 1e-6` 上与 JS 分叉（§7 #78）。
  另两条 JDK 陷阱：`String.format("%.2f", 0.145)` 给 `0.15` 而 V8 给 `0.14`
  （JDK 走最短十进制、V8 走 IEEE754 精确值），JDK17 的 `Double.toString` **不是**最短表示
  （Ryu 最短算法 JDK19 才落地）。3264 行 V8 实跑语料 0 diff（§3.9 / §7 #85–#87）。

看门狗：`JsonTest`、`GraphDeployDiffTest.canonicalizeNormalizesNumbersLikeJsonStringify`、
**`JsNumbersTest`（16 例 / 3264 行语料）**。

### 4.2 时间：`toISOString()` 恒为 3 位毫秒

`Instant.toString()` 在整秒时省略小数（`…T10:00:00Z`），纳秒非 0 时输出 6 或 9 位。
JS 恒定 3 位。这些字段写进 manifest / 草稿 / 审计流水，格式漂移会让同一份数据在两个版本间产生 diff，
也会让「按字符串排序的时间序列」错位。

- 统一走 `Timestamps.now()` / `Timestamps.iso(instant)`，格式 `yyyy-MM-dd'T'HH:mm:ss.SSS'Z'`（UTC）。
- `Timestamps.parse` 有四级回退（`Instant` → `OffsetDateTime` → `LocalDateTime` → `LocalDate`），
  因为 JS 的 `Date.parse` 比 `Instant.parse` 宽松得多（能解析 `2026-12-01`）；解析失败返回 `null`，对应 JS 的 `NaN`。
- 纪律：全仓禁止 `Instant.now().toString()`（本次清理掉 22 处）。

看门狗：`TimestampsTest`。

### 4.3 排序：`localeCompare` ≠ `compareTo`

这是本次**实测确认会出错**的一类，不是理论风险：

```
ids = ["ROOT:6934105ad5", "n-leaf", "LEAF:b1b16491e4", "root.yk1fl5", "CATEGORY:8a91c656d3"]
localeCompare 序: CATEGORY:… , LEAF:… , n-leaf , ROOT:… , root.yk1fl5
码位序         : CATEGORY:… , LEAF:… , ROOT:… , n-leaf , root.yk1fl5     ← 不同
```

真实数据的节点 id 同时存在大写类型前缀（`ROOT:/DOMAIN:/CATEGORY:/LEAF:`）和小写业务 id
（`n-leaf`、`root.yk1fl5`）。对本机 `data/graphs/` 里 380 个真实节点 id 实测：
**两种口径有 6 个位置错位**。而 `GraphProjector.semanticDigest` 是「先按 id 排序、再 sha256」，
顺序一错摘要就错 → 增量扫描缓存永久失效 + 触发「摘要对拍失败率 > 0」的回滚条件。

处理：新增 `core/text/JsCollations`，把 JS 的两种排序口径显式建模。

| Node | Java | 是否必须换 |
| --- | --- | --- |
| `graph-projector.js` 按 `id` 排序 | `JsCollations.byRoot()` | ✅ 必须（大小写混排） |
| `org-graph.js` 模板库按 `name` 排序（显式 `'zh-CN'`） | `JsCollations.byChinese()` | ✅ 必须（中文按拼音，影响列表展示顺序） |
| `quality-scan.js` 按 `ruleId` / finding `id` 排序 | `Comparator.naturalOrder()` | ❌ 不必：`G01/R01`、`qf-<hex>` 同前缀纯 ASCII，两种口径同序（已实测） |
| `review-store.js` 按 `updatedAt` 倒序 | 码位序 | ❌ 不必：同格式 ISO 时间戳，首个差异位必是数字 |

中文排序实测（Node `localeCompare(x, 'zh-CN')`）：
`开户 < 演示模板 < 余额查询 < 账单 < 转账 < Account`（拼音序，Latin 排在汉字之后）；
码位序则是 `Account < 余额查询 < 开户 < 演示模板 < 账单 < 转账`。

#### 4.3.1 zh-CN 的脚本档位重排

「Latin 排在汉字之后」这条不是 `localeCompare` 的通用行为，而是 **ICU 对 zh 做的脚本重排**，
JDK 随 CLDR 提供的 zh `Collator` **没有**这次重排（Latin 仍在汉字前）。
直接用裸 `Collator` 会让 `Account` 这类英文模板名插到所有中文名前面。

用一份 65 条语料（真实模板名形态 / 多音字 / 生僻字 / 全角与其它脚本 / 纯标点数字）
与 Node 的 `Intl.Collator('zh-CN')` 做 2080 组两两比对，实测出 ICU 的三档结构：

```
标点·数字·空白·符号（档 0）  <  汉字（档 1，档内按拼音）  <  字母 Latin/Greek/Cyrillic/全角（档 2）
```

`JsCollations.compareChinese` 据此实现：**按首码位的档位分档，同档内完全交给 JDK 的 `Collator`**。

- 一致率从 **64.86%（裸 Collator）提到 93.75%**，且**跨档比较零分歧**。
- 档位只能看**首码位**，不能逐码位比较档位序列：那样 `开a` 会因为第二位是 Latin 被推到
  `意图图谱模板` 之后，而 ICU 在第一位就按一级权重分出了 `kāi < yì`。
- 残余 6.25% 全部落在**同一档内部**，是 JDK CLDR 数据与 ICU 的差异，不带拼音表无法消除：
  多音字主读（`曾` ICU=céng / JDK=zēng，`长` ICU=zhǎng / JDK=cháng）、
  生僻字（`龥`）、纯标点数字串之间的相对序、全角与带音标 Latin 的细序。
  影响面仅限模板名列表里首字为多音字的相对位置，功能不受影响。

看门狗：`JsCollationsTest`（含「码位序确实不同」的反向断言，避免用例退化成恒真；
以及 `chineseCollationReordersScriptsLikeIcu` 钉住档位边界）、
`GraphProjectorTest`、`NodeParityTest.documentDigestsMatchNode` 的 `nodeIdOrderSha256`
与 `NodeParityTest.templateLibraryMatchesNode`（真实模板库清单，含 zh-CN 排序）。

> `byRoot()` 不受影响：root 序下 Latin 本就在汉字前，JDK 与 ICU 一致，实测真实节点 id 全对。
> 若宿主用 `--limit-modules` 排除了 `jdk.localedata`，`byChinese()` 的档内拼音序会退化
> （档位重排仍生效）。`JsCollations` 的 Javadoc 里写了这条限制。

### 4.4 `undefined` vs `null`

JS 的 `{a: undefined}` 序列化后**没有 `a` 键**，Jackson 的 `ObjectNode.set("a", null)` 会写出 `"a":null`。
凡是 Node 侧可能 undefined 的字段，Java 侧必须先判存在再写。

实例：`QualityFinding.toJson()` 在 `values == null` 时不写 `values` 键（对应 JS 的 undefined 被丢弃），
但 `enhance == null` 时**要**写 `null`（对应 Node 侧显式赋了 `null`）。两者行为不同，因为 Node 源码就不同。

还有一处更细的：`GraphDeployDiff.semanticKey` 的空值归一只跳过 `''` / `[]` / `{}`，
**不跳过 `null`**——JS 的判断条件是 `val === ''`、空数组、空对象三条，`null` 会原样保留参与比对。
把 `null` 也当空，会让「显式清空某属性」与「该属性从不存在」被判成一致，漏掉一次真实的删除。

看门狗：`GraphDeployDiffTest.semanticKeyNormalizesEmptyContainersOnly`。

### 4.5 正则方言

批次 2D-1 之前，本次移植用到的正则都是字符类 + 锚点，两种引擎语义一致，无需逐条转换：

| 用途 | 表达式 | 位置 |
| --- | --- | --- |
| 资产 ID | `^[a-z][a-z0-9-]{2,63}$` | `AssetRegistryStore.ASSET_ID_PATTERN` |
| 源模型 ID | `^[0-9A-Za-z_-]{1,32}$` | `SourceModel.ID_FORMAT` |
| finding ID | `^qf-[0-9a-f]{16}$` | `QualityIgnores.FINDING_ID_RE` |
| 严格日期 | `^\d{4}-\d{2}-\d{2}$` | `JsonValues.DATE_PATTERN` |
| 逗号/分号类分隔 | `[,，、]` / `[;；]` / `[,，、;；]` / `[;；\n]` | `SourceModel` |
| 顶点 id 安全化 | `[^0-9A-Za-z_]` | `GraphIds.UNSAFE_INDEX_CHARS` |
| 模板里的用户自定义 pattern | 原样 `Pattern.compile`，编译失败降级为 `FIELD_PATTERN_INVALID` | `X6GraphTemplateValidator.compile` |

需要注意的三点：① 分号类分隔**刻意不按逗号兜底**（Node 侧就是分开的两套语义，兜底会改变切分结果）；
② 用户自定义 pattern 是 JS 正则语法，Java 与 JS 在**命名分组、后行断言、`\d` 之外的字符类简写**上有差异，
编译失败时按 Node 的行为返回 `FIELD_PATTERN_INVALID` 而不是抛异常；
③ **批次 2D-2 起「语义一致」不再成立**——`SheetJsFormat` 从 SSF 移植过来的正则与替换串有两处必须改写：

| JS | Java | 为什么 |
| --- | --- | --- |
| `/…$/`（串尾锚点） | `\z` | Java 的 `$` 是**行尾**，在 `MULTILINE` 下（以及输入含 `\n` 时）语义与 JS 不同 |
| 替换串里的 `$10` | 手工拼接 | JS 里 `$10` 在只有 1 个分组时解析成「group1 + 字面量 `0`」；Java 的 `Matcher` 会当成 **group 10** 并抛 `IndexOutOfBoundsException` |

所以 SSF 的所有替换都改成手工拼接，不走 `Matcher.appendReplacement` 的 `$n` 语法（§7 #88）。
另注 `safe_decode_range` 这类**宽松解析**（遇非法字符就地停）在 Java 侧是照抄字符循环、
**不用正则**实现的——用正则会顺手变严格，反而对不上（§7 #75）。

## 5. 含 LLM 的质检项怎么对拍

`R01 / R02 / R03 / R04`（`engine: "llm"` 或 `"mixed"`）的 finding 文本由模型生成，两次真实运行
都不同。但**语义面并不是整体不可复现**——把模型换成固定返回的假实现之后，从「采集哪些判定项」
到「模型结论怎么落成 finding」的整条链路都是确定性的，可以逐字节对拍：

| 对拍项 | 方式 | 可复现？ |
| --- | --- | --- |
| 判定项采集（`collectItems`） | `dump-semantic.js` 的 `items` 段：紧凑串 + 4 条规则的 `digestOf` | ✅ 逐字节 |
| prompt 与 system | `prompts` / `system` 段，含 `PROMPT_VERSION="v4"` 与 60 对截断 | ✅ 逐字节 |
| issue → finding 映射 | 假回包固定，`runIssuesFindings` 段钉键序、`qf-` 指纹、`target`、`enhance` | ✅ 逐字节 |
| `index` 强制转换 | `"1"` / `null` / 越界 / `0.5` / 重复 / 缺键六种畸形回包 | ✅ 逐字节 |
| digest 缓存 | `cacheFiles` / `cacheFileR01` / `runCached` 三段：文件名、文件形状、第二次不再调模型 | ✅ 逐字节（时钟钉住） |
| 降级路径 | `runFailed`（`LLM_TIMEOUT`）/ `runGarbage` / `runUnavailable`（未配模型） | ✅ 逐字节 |
| `appendFindings` 合并 | `mergedFindings` / `mergedSummary` / `mergedLayersSource` / 规则级豁免 | ✅ 逐字节 |
| 排序 | `layer → severity → ruleId → id`，与模型文本无关 | ✅ |
| 评分 | `QualityScore` 只吃 finding 的 `ruleId/severity/blocking` 与 metrics | ✅ |
| **真实模型输出本身** | 不对拍。改为「双跑同一份输入，人工抽查 N 条 finding 的 target 定位是否一致」 | ❌ |

因此 `golden.json`（`dump-golden.js` 的产物）**刻意不含**任何 LLM 产出——它作用于真实 `data/`，
而真实数据上的语义 finding 取决于当时配了哪个模型。语义面走 `dump-semantic.js` 单独产 golden
（§3.5），`quality/scans/latest.json` 里那 57 条 `R01/R03/R04` finding 只被用来交叉验证
`semanticDigest` / `sourceDigest`。

一句话概括这套做法：**不确定性只允许留在最外层的一次模型调用上**，它两侧的一切
（入参构造、输出解析、缓存、合并、评分）都必须可复现。离线模型
（`MODEL_MODE=offline`，`services/offline-model/`）走确定性信封协议，属 Phase 2——⚠ 这句写于
内网信封还在仓库里的时候：那套实现与 `offlinemodel-golden.json` 后来整体删除，Java 侧不再有
内置离线协议，私有接口改走 `04-integration-guide.md` §4 的 Bean 覆盖点。按当时的规划，内网通道一旦打通，
连最外层那次模型调用也能逐字对拍——现在这一层的可复现性只能由对接团队的实现自证（接缝见 `04-integration-guide.md` §4）。

## 6. L3：端到端 HTTP 对拍

灰度切换前执行。两个进程指向**同一份 `data/`**，但同一时刻只有一个接受写请求（per-asset 锁只在进程内）。

```bash
# Node 版
cd graph-builder && PORT=3000 node server.js &
# Java 版（只读端点）
cd graph-builder-java && DATA_DIR=../graph-builder/data PORT=3100 \
  mvn -pl graph-builder-server spring-boot:run &

# 只读端点逐个 diff（B 组，见 00-migration-plan.md §5.1）
for q in "status?asset=ccb-intent" "load?asset=ccb-intent" "templates" "template?asset=ccb-intent" \
         "draft-history?asset=ccb-intent" "assets"; do
  diff <(curl -s "http://127.0.0.1:3000/api/org-graph/$q") \
       <(curl -s "http://127.0.0.1:3100/api/org-graph/$q") && echo "OK  $q" || echo "DIFF $q"
done

# 资产级只读端点（Phase 1.5，路径里带 assetId；from/to 换成该资产真实存在的两个版本）
NODE=$(curl -s "http://127.0.0.1:3000/api/org-graph/load?asset=ccb-intent" \
       | jq -r '.data.document.nodes[0].id')
for q in "assets/ccb-intent/latest" "assets/ccb-intent/audit" \
         "assets/ccb-intent/content?limit=5&offset=0" "assets/ccb-intent/entities/$NODE" \
         "assets/ccb-intent/diff?from=org-graph-v1&to=org-graph-v2"; do
  diff <(curl -s "http://127.0.0.1:3000/api/org-graph/$q") \
       <(curl -s "http://127.0.0.1:3100/api/org-graph/$q") && echo "OK  $q" || echo "DIFF $q"
done
```

判定标准：

- **必须完全相同**：`/templates`、`/template`、`/status`、`/load`、`/validate`、`/release-gate`、`/quality/**`，
  以及 `/assets/{id}/{latest,audit,content,entities,diff}` 的响应体（含键序）。
  时间戳类字段（`generatedAt` / `scanId`）除外——先剔除再比。
- **必须都是 501**：`02-api-contract.md` 里标 ⬜ 的端点。若 Java 版返回了 200，说明 501 出口被绕过，
  这是回滚触发条件之一。
- **写路径**（A 组，以及批次 2B-2 起随 A 组同切的 B3 组 `/reviews/apply`）不做并行对拍，
  改为「停机窗口内切换 + 切换后跑一次 `/status` 与 `/load`」。`/reviews/apply` 另可用
  `save:false` 且不带 `decisions` 的**零副作用探针**在只读态下比响应体
  （键序、`summary`、`applied[].reason`、`recheck`），见 `04-integration-guide.md` §8 的 ⑨。

剔除易变字段的比对脚本：

```bash
jq -S 'del(.. | .generatedAt? // empty) | del(.. | .scanId? // empty) | del(.. | .savedAt? // empty)'
```

## 7. 对拍缺陷台账

移植过程中通过上述手段实际发现并修掉的问题。**#1–#143 每一条都是「不抛异常、只产出错误结果」
的类型**，这正是为什么必须有对拍而不是只有单测。#144–#147 是另一类（批次 3A-2 补的
**装配层与出口层缺口**：算得对但接不上、或算对了却没有任何出口能看见），
它们对拍全绿照样会发生，判据见本节末尾的评注：

| # | 问题 | 影响 | 修法 |
| --- | --- | --- | --- |
| 1 | `Instant.now().toString()` 直接写盘（22 处） | 整秒时少 3 位小数，manifest / 审计流水与 Node 产物不一致 | 全量替换为 `Timestamps.now()`，新增 `Timestamps` |
| 2 | `Json.PRETTY` 用了 Jackson 默认的 `" : "` | 所有落盘 JSON 与 `JSON.stringify(v,null,2)` 差一个空格 → 全量文件 diff | `Separators.withObjectFieldValueSpacing(AFTER)` + 两空格 `DefaultIndenter` |
| 3 | 评分 metrics 走 `valueToTree` | `largestRatio` 输出 `0.0` 而非 `0` | 新增 `Json.putNumber`，`QualityScore.metricsJson` 改用它 |
| 4 | `QualityFinding.toJson()` 在 `values == null` 时写了 `null` | finding 多一个键，指纹与前端解构都可能受影响 | 改为不写该键（`enhance == null` 仍写，因为 Node 侧就不同） |
| 5 | `QualityIgnores.isActive` 把解析失败当作「未过期」 | 坏数据会让豁免永久生效（JS 的 `NaN > stamp` 是 `false`，即已过期） | 解析失败按已过期处理 |
| 6 | 报告 / 规则对象缺 `@JsonPropertyOrder` | 键序与 Node 的对象字面量顺序不同 | `ValidationReport`、`QualityRule` 补注解 |
| 7 | `GraphDeployDiff.keyByCypher` 未实现，恒为 4 个 `null` 且缺 `available` | 增量部署时后端拿不到顶点 id 口径的边键，只能保守全写；`available` 缺失还会让 `&&` 短路判断走错分支 | 实现 `buildEdgeKeysByCypher`，含端点映射不到时跳过该边 |
| 8 | `semanticKey` 把 `null` 也当空值剥离 | 「显式清空属性」与「属性从不存在」被判成一致，漏掉真实删除 | `isEmptyValue` 只对 `''` / `[]` / `{}` 返回 true |
| 9 | `Json.canonicalize` 用 `DoubleNode.asText()` | `1.0` 输出 `"1.0"`，与 JS 的 `"1"` 不同 → 基线（图库还原，整型）与目标（文档，`1.0`）被判为变更 | 新增 `numberText`，整值浮点降级为整数字面量 |
| 10 | `GraphProjector` 用码位序排 id | `semanticDigest` 与 Node 不同（实测 380 个真实 id 有 6 处错位）→ 质检缓存永久失效 | 改用 `JsCollations.byRoot()`，新增 `JsCollations` |
| 11 | `AssetRegistryStore.listTemplateLibrary` 字段名/键序/排序全错，且丢弃解析失败的文件 | 前端注册资产弹窗显示 `undefined`（取的是 `templateId`/`nodeTypeCount`），坏模板凭空消失 | 对齐 Node 的 9 个字段名与键序、zh-CN 拼音排序、坏文件保留并标 `error` |
| 12 | `Timestamps` 残留一行重复的 `ISO_MILLIS` 声明 | 编译失败 | 删除残留行（本环境无 JDK，靠静态扫描发现） |

以下 11 条来自补 server 层测试（`org-graph-asset` / `org-graph-draft-history` /
`quality-pipeline-routes` / `release-gate-quality`）时与 Node 实跑输出逐字段比对，
以及随后的静态审查。**全部是「不抛异常、只产出错误结果」或「压根编译不过」两类**：

| # | 问题 | 影响 | 修法 |
| --- | --- | --- | --- |
| 13 | `qualityScanGate` 的 `topRules[].rule` 只写裸 `ruleId`，且不排序、不截断 | 发布拦截弹框显示 `G01` 而不是 `G01 模板 schema 校验未通过`；`message` 串同步失真；规则多于 5 条时弹框被撑爆 | 新增 `topIssueRules()`：标签取 `ruleId + " " + (title \|\| code)`，按 count 倒序（`List#sort` 与 `Array#sort` 同为稳定排序，同数保持首次出现序），截 `QUALITY_GATE_TOP_RULES=5` |
| 14 | 门禁 `summary.ruleCounts` 直接 `set(report.summary.ruleCounts.deepCopy())` | 该键在 Node 恒为 `undefined`、被 `JSON.stringify` 整键丢弃；Java 侧 `MissingNode` 会序列化出残缺 JSON | 改成「report 里存在才写」，缺失时整个键不出现 |
| 15 | `qualityScanGate` 只用调用方传进来的 `model`，不读盘 | 门禁与 `/quality/scan` 用不同源表，同一份草稿两处结论不一致；`summary.modelSource` 还缺回落链 | 改走 `resolveContext`，并补 `report → ctx → "none"` 三级回落；另开 `(asset, document, model, skipDigestCheck)` 重载 |
| 16 | `resolveContext` 无条件让 staged 源表优先 | 拿上一次自动建图残留的暂存源表比对当前草稿，**稳定误报 G02「源表已修改但图谱未重建」**，用户无法发布 | 改为 Node 的 `request → draft → staged(canonicalDigest 命中 metadata.sourceDigest) → staged(documentDigest 命中内容摘要)` |
| 17 | `/quality/scan` 缺 `scope=version` 分支 | 已发布版本被当成草稿质检，而版本快照是不可变的，结论无意义且会污染豁免存储 | 补 400 `ORG_GRAPH_QUALITY_DRAFT_ONLY` |
| 18 | keyword 过滤对入参做了 `.trim()` | Node 不 trim，`keyword=" G01 "` 两侧命中数不同 | 去掉 `.trim()` |
| 19 | `publishDocument` 没有 `skipDigestCheck` 通道 | 审批通过发布时草稿源表可能已推进，把提交时固化的**合法快照**误判成摘要漂移 → 审批永远过不了 | 增加重载；`decidePublishRequest` 审批通过时传 `true` |
| 20 | `listAssets` 的 `name` 回落链缺最后一环 | `record.name` 与 `template.name` 都为空时列表出现空名字 | 补 `\|\| assetId`（Node 的 `a.name` 在 `buildRegistryAsset` 里根本不存在，链路等价于三级） |
| 21 | `QualityScan.Options.scope` 传 `null` | 扫描报告缺 `scope` 字段，前端「只针对草稿」的提示失效 | 传 `"draft"`（Node 的 `ctx.scope` 恒为 draft） |
| 22 | `createPublishRequest` 在 `document == null` 时 NPE | 500 而不是 400，前端弹「服务器错误」 | 补 null 判断，对齐 `fail(ORG_GRAPH_DOCUMENT_INVALID, 400)` |
| 23 | `QualityRule` 的 record 访问器对 `enhance` 做了 null 合并 | G01 在 Node 是**显式 `null`**（「重投影修不了，必须人工改」），Java 序列化成 `[]` → 前端据此显示「可自动增强」按钮，点了必然失败 | 删除访问器覆写、G01 传 `null`、`QualityRules.enhancersOf` 兜 null、`QualityScore.enhanceTaskOf` 改走 `enhancersOf` |
| 24 | `QualityPipelineService.scan` 未把 `skipDigestCheck` 与 `modelDerived` 合并 | Node 是 `ctx.modelDerived \|\| opts.skipDigestCheck === true`；`derived` 尚未移植所以当前不触发，Phase 2 补上反推后会用自证式摘要比对**必然**误报 G02 | 在 `scan` 内部合并成 `modelDerived \|\| skipDigestCheck`，调用方不再各自拼 |
| 25 | `LlmClient.Options` 缺 `temperatureOr(double)`，`OpenAiCompatibleLlmClient` 却在调 | **编译失败** | 补该访问器（与 `maxTokensOr` / `timeoutOr` 同构），并把调用点那段多余的三元表达式收敛成一次调用 |

以下 9 条来自**拿到 JDK 17 之后的首次真实编译与测试实跑**（此前只有静态扫描）。
前 6 条是编译错误，后 3 条是只有跑起来才暴露的语义缺陷：

| # | 问题 | 影响 | 修法 |
| --- | --- | --- | --- |
| 26 | `Json.PRETTY` 只设了键值分隔符，没设**空容器**分隔符 | Jackson 2.16+ 默认给空容器一个空格，写出 `{ }` / `[ ]}；`JSON.stringify(v,null,2)` 写 `{}` / `[]` → **所有落盘 JSON 与 Node 版差一个空格**，草稿/manifest/豁免存储全量 diff | `Separators.withObjectEmptySeparator("")` + `withArrayEmptySeparator("")`（与 #2 同类但不同成因：#2 修的是 `" : "`，空容器是另一个独立开关） |
| 27 | `JsCollations.compareChinese` 直接用裸 zh `Collator` | ICU 对 zh 做了脚本重排（Latin 在汉字之后），JDK 的 CLDR 表没有 → `Account` 这类英文名插到所有中文模板名前面。2080 组两两比对一致率仅 **64.86%** | 按**首码位**的脚本档位分三档（标点数字 0 < 汉字 1 < 字母 2），同档内交回 `Collator`；一致率升到 **93.75%**，跨档零分歧。详见 §4.3.1 |
| 28 | `AssetStore.loadManifest` 把「读取失败」与「JSON 解析失败」合并成 `MANIFEST_UNREADABLE` | Node 是两个码：IO 错误 `UNREADABLE`（不备份），JSON 坏了 `CORRUPT` 且**先备份现场**。合并后 `.corrupt-<ts>` 备份根本不生成——损坏 manifest 被覆盖时**没有现场可恢复** | 拆开 `Files.readString`（→ `UNREADABLE`）与 `Json.read`（→ `corrupt()`）两段 |
| 29 | `QualityFinding` 缺 `code()` 访问器 | `QualityScanTest` 编译失败 | 补访问器，位置与 Node 的 finding 键序（`id, ruleId, code, layer, …`）对齐 |
| 30 | `GraphDocument.nodesArray/edgesArray` 写成 `if (!(x instanceof ArrayNode array)) { array = … }` | 模式变量只在条件为真时确定赋值，否定分支的 then 里不可见 → 编译失败（6 处） | 改走新增的 `JsonValues.arrayField(parent, key, create)`，与既有 `objectField` 同构 |
| 31 | `QualityScore` 给 `Map<String, Double>` 的 `merge` 传了 `int` | 编译失败。注意不能把 `dimQ` 改成 `Map<String,Integer>`：后面 `dimQ.get(key) / definition.budget()` 会变成整数除法 | 先落到 `double penalty` 再 merge |
| 32 | `X6GraphTemplateValidator.compile` 的 multi-catch 列了 `PatternSyntaxException \| IllegalArgumentException` | 前者是后者的子类，multi-catch 不允许 → 编译失败 | 只 catch `IllegalArgumentException`（覆盖两者，语义等价于 Node 的 `try { new RegExp(p) } catch (e) { return false }`） |
| 33 | `QualityScan.scan` 的 lambda 捕获了随后被重新赋值的 `changed` | 编译失败 | 先攒进局部 `changedFuncIds` 再赋给 `changed`（对应 JS 的 `new Set(ids.map(String))`） |
| 34 | `AssetStore.reconcileManifest` 的 lambda 捕获了随后被回退赋值的 `active` | 编译失败 | 引入 `declaredActive` 供 lambda 捕获 |

> #29–#34 这 6 条全是**编译错误**，静态扫描一条都没抓到——它检查的是「符号是否存在」，
> 而模式变量作用域、lambda 的 effectively-final、泛型容器的装箱、multi-catch 的子类关系
> 都是**类型系统规则**，只有 `javac` 能判。结论：拿到 JDK 后静态扫描应当立刻让位给真实编译。
> #26 / #28 则相反——它们能编译、能跑，只在**产物字节**或**异常分支**上与 Node 分叉，
> 必须靠 golden 与用例才抓得到。三类检查各管一段，缺一不可。

以下 9 条来自 **Phase 1.5 八个端点**的移植，以及用同一套对拍驱动顺带校准的
`POST /assets/{id}/versions/{v}/to-draft`（Phase 1 端点）。那 8 个端点在 Node 的 49 个
`tests/*.test.js` 里**零覆盖**，golden 全部由 `parity/drive-endpoints.js` 驱动真实路由实跑产出
（§3.4），#35–#41 的成因是 JS 的隐式转换与内建函数语义。#42 / #43 不一样——`to-draft` 在
Node 侧**有**现成用例（藏在 `quality-pipeline-routes.test.js` 里），只是第一轮没搬过来：

| # | 问题 | 影响 | 修法 |
| --- | --- | --- | --- |
| 35 | `/content` 的 `typeCounts` 用 `JsonValues.asText` 作键 | Node 是 `String(n.type)`：缺 `type` 的节点落在键 `"undefined"`，Java 会落进空串键 → 前端类型分布图例多一个空项，且与 `matched` / `total` 对不上 | 新增 `JsonValues.jsString`（复刻 JS `String()`：`null` → `"null"`、数字走 JS 字面量、数组逗号连接），属性键统一走它 |
| 36 | `limit` / `offset` 收成 `int`（`@RequestParam int` 或 `Integer.parseInt`） | Node 是 `parseInt(x, 10) \|\| 50`：`limit=0` 与 `limit=abc` 都回 50、`limit=2px` → 2、上限 200；Java 直接 400。分页切片还是 JS `Array#slice`——`limit=-5` 从尾部倒数（7 条取前 2 条），换成 `subList` 会抛 `IndexOutOfBoundsException` | 入参一律收 `String`，走新增的 `JsonValues.parseIntOr` + `ContentQuery.slice` |
| 37 | `/diff` 的变更判定复用 `SourceModel.stableStringify` | 该路径的数字经 Jackson 输出，`1` 与 `1.0` 得到不同串 → 版本对比多出假 `changed`；Node 的 `stableStringify` 走 `JSON.stringify`，两者相同 | 改用 `Json.canonicalize`（#9 的 `numberText` 已在里面） |
| 38 | `PATCH` 的 `name` / `description` 用 `trimmedField`（`null` → 空串） | Node 是 `String(body.name)`：JSON `null` → 字面量 `"null"`、`12.50` → `"12.5"`、`["a","b"]` → `"a,b"`。「显式传 null」在 Java 被误判成 400 `ASSET_NAME_EMPTY`，Node 则把名称改成 `"null"` | 先 `JsonValues.jsString` 再 `.trim()` |
| 39 | `PUT active` / `DELETE version` 只在 `rollbacks` 已存在时才写回 | Node 的 `manifest.rollbacks = (manifest.rollbacks \|\| []).filter(…)` 与 `appendAudit` 会**补出**原本缺失的 `rollbacks` / `auditLog` 键；Java 少写一个键 → manifest 与 Node 产物逐字节不一致，后续文件 diff 全是噪音 | `PUT active` 用 `JsonValues.arrayField(manifest, "rollbacks", true)`（缺则建空数组），`DELETE version` 无条件 `set` 过滤结果 |
| 40 | 校验晚于第一处变更 | `deleteVersion` / `setActiveVersion` 的 400/404 路径下，Node 的 manifest **不留任何痕迹**（`auditLog` 仍为 `[]`、`rollbacks` 不被补出）；Java 会留下半截审计条目，运维看到的是「失败却记了一笔」 | 所有前置校验（版本存在、是否 active、名称非空）挪到任何 `saveManifest` 之前 |
| 41 | `/assets/{id}/**` 沿用宽松的 `AssetRegistryStore.resolve`（trim 入参 + 回落默认资产） | `POST /assets/%20asset-a/versions/org-graph-v1/to-draft` 在 Node 是 404，Java 会命中 `asset-a` 并**覆盖它的草稿**——写路径上的静默数据损坏 | 新增 `AssetRegistryStore.resolveStrict`（不 trim、不回落），14 个入口全部切换，含 6 个 Phase 1 既有方法 |
| 42 | `rollbackVersionToDraft` 的响应与副作用整套是自造的：返回 `{rolledBack,asset,version,sourceDigest,updatedAt}`、往 `rollbacks` 追加一条记录、给草稿 metadata 加 `rolled_back_from`，且**不还原版本源表、不清质量产物、审计缺 `from`**。Node 的 `quality-pipeline-routes.test.js` 里本就有一条用例断言 `saved` / `stats.nodes` / 三类质量产物清空 / 审计留痕——第一轮移植漏搬 | 前端「回滚为草稿」拿不到 `stats` 与 `sourceModel` 摘要（渲染成 `undefined`）；回滚历史里多出 Node 不会写的记录；草稿源表缺失 ⇒ 回滚后质检退回「按文档反推」分支并稳定误报 G02；旧质检产物继续绑在新草稿上 | 按 Node golden 重写：响应 `{assetId,version,saved,stats:{nodes,edges},sourceModel}`（9 键摘要，无快照时为 `null`）；`<v>.source.json` 归一化后作为 `saveDraft` 的 `sourceModel` 传入；随后 `clearQualityArtifacts`；审计 `{at,action,version,from}`；`rollbacks` 完全不碰；400/404 两条失败路径前置到写盘之前 |
| 43 | `AssetStore.writeDraftSourceModel` / `writeStagedSourceModel` 直接落盘入参 | Node 的两个写助手都会 `normalize(model)` 再补 `normalized.assetId = assetIdOf(a)`；Java 少这两步 ⇒ `drafts/source-model.json` 缺 `assetId` 键（前端与导出脚本按它认资产归属），未归一化的模型还会让 `canonicalDigest` 与后续质检的 `sourceDigest` 对不上 | 两个写助手内补齐 normalize + `assetId`（它是归一化之后才加的，键序落在最后）；另新增 `readVersionSourceModel` 供 #42 读版本快照 |

> 这 9 条与 #29–#34 性质不同：后者是**编译错误**，`javac` 一跑就现形；这 9 条能编译、能跑、
> 响应结构也像样，只在**具体取值**、**落盘字节**或**副作用范围**上分叉。也就是说「编译通过 +
> 自测通过」完全不足以证明移植正确——对 Node 侧没有测试兜底的端点，唯一可靠的真值来源是
> 驱动 Node 实跑。#42 尤其说明问题：那段代码不是「细节写错」，而是**整个端点的契约凭空想象**，
> 却在编译与自测里都看不出异常；而它偏偏是这 9 条里唯一**有 Node 现成用例**能拦住的——
> 漏搬一条测试的代价，比漏读一段实现更大。

### 7.1 Phase 2 批次 2A（语义质检 / 扫描缓存 / 结果落盘 / review-state）

这一批的 7 条与前两批性质又不一样：#35–#41 是 JS 隐式转换，#42 / #43 是漏搬 Node 现成用例，
而下面这些几乎全部来自**「Java 有一个值，JS 有一个键」**——对象字面量的键位、键的有无、
以及缓存条目被就地改写。它们不会让测试变红，只会让前端拿到的 JSON 与 Node 差一个字段。

| # | 问题 | 影响 | 修法 |
| --- | --- | --- | --- |
| 44 | 语义 finding 的 `origin` 键位与确定性 finding 不同 | Node 的确定性 finding 在 `buildFinding` 里就把 `origin` 写在 `subject` 之后；语义 finding 走 `Object.assign({}, finding, {origin})`，`origin` 落在**最末尾**（`status` 之后）。缓存文件里回放的 finding 更是**整个键都没有**（`origin` 是合并时才补的）。Java 若统一按一个位置写，`/quality/scan` 的 finding 逐字节比对全线分叉，且 `quality/llm-cache/*.json` 与 Node 互不认账 | `QualityFinding` 增加 `originLast` 双模式 + 私有全字段构造器；`origin == null` 时整键不输出；新增 `fromJson`（缓存回放，不查 `QualityRules`、不重算 `blocking`）与 `withOriginAppended`（已有非空 `origin` 时原样返回，键位不动） |
| 45 | `digestOf` 用了 `Json.canonicalize` | `canonicalize` 会**递归排序对象键**，而 Node 的 `digestOf` 是 `JSON.stringify(items)`——保留采集时的键序。两者对同一份判定项算出不同摘要 ⇒ 缓存永远不命中（每次扫描都重跑四条 LLM 规则），且与 Node 共用同一个 `quality/llm-cache/` 目录时互相认不出对方的缓存文件 | 改用 `Json.write`（保序紧凑）。判定项的键序由 `collectItems` 的构造顺序决定，因此采集侧的 `LinkedHashMap` / `TreeMap` 选择也一并成了契约的一部分 |
| 46 | LLM 回包里的 `index` 用 `intValue()` / `asInt()` 直取 | Node 是 `Number(issue.index)`：`"1"` → 1、`null` → 0、`undefined` → NaN、`0.5` → 0.5（随后被 `Number.isInteger` 挡掉）、`[]` → 0、`[3]` → 3、`[1,2]` → NaN。Java 的 `asInt()` 对 `"1"` 与 `null` 都给 0 ⇒ 模型指到第 2 行的问题会被挂到第 1 行上，**finding 定位静默错位** | 新增 `JsonValues.jsNumber`（完整复刻 `Number()`，含十进制与 `0x/0o/0b` 字面量、拒绝 `"1d"` / `"12px"`）与 `isJsInteger`（`Number.isInteger`）；越界、重复、非整数的 `index` 一律丢弃该条 issue |
| 47 | `cacheHit` 恒定写在响应末尾 | Node 的未命中路径是 `Object.assign({}, report, {cacheHit:false})`（键在最后），命中路径是 `report.cacheHit = true` **在 `changes` 之后**插入——键位随命中与否移动。落盘的 `quality/scans/latest.json` 同样带它（命中时键尾是 `changes,cacheHit,documentDigest,savedAt`） | 命中分支用 `put` 追加到 `changes` 之后再拼 meta；未命中分支保持在响应最后。两处都有用例钉键序 |
| 48 | `scanCached` 直接把缓存里的 `ObjectNode` 交给下游 | 下游（`scanEndpoint` / `qualityScanGate`）会 `put("cacheHit", …)`、`set("semantic", …)`，等于**就地改写缓存条目**：第二次命中时拿到的已经是被上一次响应污染过的对象，`semantic` 会残留上一轮的规则状态。Node 侧不会犯这个错，因为 `Object.assign({}, …)` 天然产新对象 | `scanCached` 命中与未命中都返回 `report.deepCopy()`，缓存里存的原件永不出栈 |
| 49 | **刻意偏离**：`qualityCacheKey` 比 Node 多一维 `skipDigestCheck` | Node 的键是 `[assetId, docDigest, modelDigest, modelSource, templateId@version, SCORE_VERSION, ignores.updatedAt, llm]`。发布审批走 `skipDigestCheck=true`（复核对象是提交时固化的不可变快照，摘要比对是自证式的），门禁走 `false`；两者键相同 ⇒ **审批会命中门禁那份缓存**，把门禁语境下算出的 G02「节点未挂到树上」自证式误报当成审批结论 | 键里加 `"digest"` / `"skipdigest"` 一维。这是修 Node 的 bug 而不是对齐它，因此单独记在这里，`01-module-mapping.md` §6 也有一条 |
| 50 | `ValidationIssue.path` 一律补空串 | Node 两关校验器的问题形状本就不同：骨架关（`template-driven-graph-validator.js`）推入的是 `{code, message}` **两键**对象，定位信息写在 message 前缀里（`nodes[1]: 未知节点类型 X`）；X6 模板关恒带 `path`（含显式空串，如 `TEMPLATE_INVALID`）。Java 把 null 强转成 `""`，于是 `/validate`、`/review-state`、发布失败的 `details.validation`、随版本落盘的质检报告**都多出一个 Node 没有的 `path` 键** | `ValidationIssue` 加 `@JsonInclude(NON_NULL)`，`of()` 不再把 null 折叠成空串；`ValidationReport` 增加 `error(code,message)` / `warn(code,message)` 两个不带 path 的重载，`TemplateDrivenGraphValidator` 全部改走它们。两个校验器各加一条序列化形状用例 |
| 51 | 以为「只含易变键的 metadata 不改变摘要」 | `canonicalGraphValue` 剔除的是 `published_at` / `updated_at` / `publish_note` / `sourceDigest` 这四个**键**，剔除后剩下的空 `metadata:{}` 对象**本身仍是一个键**。因此「没有 metadata」与「有一个只含易变键的 metadata」摘要不同（实测 `f82495…` vs `f98202…`），而「只含 `published_at`」与「只含 `publish_note`+`sourceDigest`」摘要相同 | 不改实现（Node 就是这个行为），改认知：`review-state` 的用例按 Node 实跑的三个场景把这条口径钉死，避免后人再按直觉写断言 |
| 52 | 对拍脚本先 `require('routes/org-graph.js')` 再铺夹具 | `org-graph.js` 第 238 行是模块级的 `reconcileManifests()`——`require` 时就跑。顺序反了等于「在空目录上校准」，`asset-e` 那种 manifest 指向已删除版本的资产不会被清理，`scope=version` 的 404 文案从「该资产还没有已发布版本」变成「版本不存在：org-graph-v9」。golden 本身是错的，Java 再对齐也没用 | `dump-review-state.js` 改成先 `buildFixtureTree()` 再 `require`，与 Java 侧 `setUp`（`buildFixtureTree` → `reconcileManifests`）同序；脚本头部注释写明这条约束 |

> #50 与 #52 值得单独说一句：它们都不是「新写的代码有 bug」，而是**已有的东西在新端点下才暴露**。
> #50 的 `path` 从 Phase 1 起就在 `/validate` 的响应里多写了一个键，只是那时没有任何用例去比对
> 序列化后的形状（只断言了 `hasCode`）；#52 则是脚手架自身的顺序问题，产出的 golden 会安静地
> 偏向错误的一侧。两者的共同解法都是「把断言从『有没有这个错误码』推进到『序列化后逐字节等于什么』」。

### 7.2 Phase 2 批次 2B-1（增强提议 / 审核会话 / 边属性 / N07 异步任务）

这一批的缺陷集中在**「JS 的兜底发生在哪一层」**：同一个默认值，写在路由里和写在被调函数里，
结果可以完全不同。它们的共同特征是——编译通过、单模块自测通过、响应结构也像样，
只有把「前一次调用改写过的状态」带进下一次调用时才会分叉。

| # | 问题 | 影响 | 修法 |
| --- | --- | --- | --- |
| 53 | 把 `String(body.reviewId \|\| '')` 直译成 `JsonValues.jsString(body.get("reviewId"))` | `jsString` 对缺失键返回 `"undefined"`（那是 JS 的 `String(undefined)`），而 Node 是**先 `\|\|` 兜底再转字符串**，缺失键得到空串。于是 `POST /reviews/decide` 不带 `reviewId` 时不进 400 `REVIEW_ID_REQUIRED`「缺少 reviewId 字段」，而是拿字面量 `"undefined"` 去查会话，返回 404 `REVIEW_NOT_FOUND`「审核会话不存在：undefined」——错误码、状态码、文案三处全错 | 改成 `truthy(v) ? jsString(v) : ""`（与 `OrgGraphService.setActiveVersion` 里 `String(body.version \|\| '')` 的既有写法一致）。golden 的 `decideMissingReviewId` 场景直接拦住 |
| 54 | 把 `operator` 的缺省交给 `ReviewStore.decideReview` 兜底 | `decideReview` 自己的缺省链是 `text(opts.operator) \|\| session.operator \|\| 'local'`，也就是「没传就沿用会话上一次的操作人」；而 Node 的路由恒传 `body.operator \|\| 'local'`，**永远非空**，于是「沿用上一次操作人」这条分支从路由面上根本走不到。表现：张三决策完，李四不带 `operator` 再点一次，Node 会把会话 operator 改成 `local`，Java 却留着 `张三` | 兜底上移到路由层（私有 `jsOperator(body)`），`createReview` 与 `decideReview` 两处共用。`decideNoDecisions` 场景（第二次调用不带 operator）拦住 |
| 55 | `/quality/scan` 的 `scope` 判定用了 `JsonValues.trimmedField` | Node 的 `loadQualityContext` 是 `if (opts.scope === 'version')`——**严格相等且不 trim**。Java 多做一次 trim，于是 `scope:" version"` 在 Node 侧正常质检、在 Java 侧 400。这是批次 2A 就存在的分叉，本轮加 `/enhance/proposals` 时才暴露（两个端点共用 `loadQualityContext`，写法必须一致） | 抽出私有 `rejectVersionScope(body)`：只在值是**文本节点且严格等于** `"version"` 时抛错，两个端点共用；`QualityScanEndpointTest` 与 `EnhanceProposalsEndpointTest` 各加一条 `" version"` / `1` 落回草稿分支的用例 |
| 56 | `Number(progress.percent) \|\| 0` 里的 NaN 归零被漏掉 | 进度映射写成 `min(max(jsNumber(percent), 0), 100)`，而 `jsNumber` 对缺失键返回 **NaN**：`max(NaN,0)` = NaN，`round(8 + NaN*0.91)` = `round(NaN)` = **0**。于是提议内部一旦上报不带 `percent` 的进度，前端进度条会从 8% 直接跳回 0% | 先判 `Double.isNaN` 归零再夹区间。`jsNumber` 的 Javadoc 本来就写了「解析失败时为 NaN，调用方自行过滤」——调用方没照做 |
| 57 | 以为 `runEnhanceProposals` 可以复用 `scanCached` | 两处不能复用：① 提议要的是「当下这一份」报告，缓存命中会把上一次扫描的结论带进提议与审核会话（`baseline.scanId` 会指向一份早已过期的扫描）；② Node 在这里**不传** `modelSource` / `modelDerived`，于是报告体里的 `modelSource` 恒退化成 `draft`/`none`、源表层计分恒不跳过。第 ② 点看着像 Node 的疏漏，但真实的来源标注由落盘 meta 覆盖回 `latest.json`，补齐反而会让落盘文件与 Node 分叉 | 直接调 `scan(...)`，`modelSource` 传 `null`、`modelDerived` 传 `false`、`skipDigestCheck` 传 `context.modelDerived()`，并在这两处写下「刻意保留的不精确」。`persistsScanAndProposalArtifacts` 用例断言 `latest.json` 里的 `modelSource` 仍是真实来源 |
| 58 | 拿 `listReviews` 的 `bytes` 做逐字节对拍 | `bytes` 是会话文件的字节数，而文件里嵌着 `scanId` / `proposalId` / `reviewId`。Node 的固定时钟把 base36 尾串压成 **1 个字符**（`ep-mw64gxd7-i`），真实时钟是 **8 个字符**，长度差直接体现在计数上；`scanId` 的随机尾串长度本身还是可变的 | `bytes` 归零后比对整份响应体，另加一条断言拿它和磁盘上的真实文件长度比（语义仍然被验证）。「写盘格式与 Node 一致」由 core 的 `ReviewStoreTest` 逐字段校验，不靠 `bytes` |
| 59 | 异步任务的中间态快照用 `Thread.sleep` + 轮询去撞 | Node 的 `taskImmediate`（percent=6，phase=`semantic`）是微任务时序的产物，天然确定；Java 用线程池，睡多久都可能撞到 percent=2 或 percent=8，是一条**间歇性红**的用例 | 给 `QualityPipelineService` 加 `protected newEnhanceTaskRegistry()` 注入点，测试用 `PausableRegistry` 覆写 `recordProgress`：写下 `semantic` 进度后停在 `CountDownLatch` 上，测试线程读到快照再放行。**等待必须放在 `super.recordProgress` 之外**——注册表所有方法共用一个监视器，持锁等闩会让测试线程的 `poll` 死锁 |

> #53 与 #54 是同一个教训的两面：**JS 的 `||` 兜底写在哪一层，语义就属于哪一层**。
> 直译时最容易犯的错是「反正下游也会兜底」，把路由层的 `|| 'local'` 省掉——下游确实会兜底，
> 但它兜的是**另一个值**（`session.operator`）。移植时凡是看到 `x || 'default'`，
> 都要先问一句「被调函数自己的缺省是什么」，两者不同就必须在这一层显式传下去。
>
> #55 与 #57 则说明：**已有的对齐结论会被新端点重新检验**。`trimmedField` 在批次 2A 只服务
> `/quality/scan` 一个入口，看不出问题；第二个入口出现、两侧必须共用同一个 `loadQualityContext`
> 语义时，分叉才无处可藏。

### 7.3 Phase 2 批次 2B-2（源表行化 / ID 树映射 / 确定性投影 / 审核应用）

这一批的缺陷有个共同模式：**批次 2B-1 留下的「走不到的分支」，被第三个入口复活了**。
`/reviews/decide` 与 `/review-session` 都在路由层判过 `reviewId` 空值，于是 `review-store` 的
入参守卫成了死代码；`fromGraphDocument` 没移植时 `resolveContext` 的 derived 分支也一样。
`/reviews/apply` 一进来，两条死代码同时复活，且复活的样子都是「响应结构正常、只有取值分叉」。

| # | 问题 | 影响 | 修法 |
| --- | --- | --- | --- |
| 60 | `ReviewStore` 的 5 处入参守卫抛带业务码的 `GraphBuilderException("ORG_GRAPH_REVIEW_INVALID", …, 500)` | Node 侧是裸 `throw new Error('loadReview 需要 reviewsDir 与 reviewId')`，路由的统一 catch 走 `error.code \|\| 'ORG_GRAPH_ERROR'`，裸 Error 没有 code ⇒ HTTP 面恒为 `500 + ORG_GRAPH_ERROR + 原始文案`。Java 带上 code 后渲染成 `500 + ORG_GRAPH_REVIEW_INVALID`，前端按 code 分支的处理走进死路。`POST /reviews/apply` 传 `reviewId:"  "` 正好命中：`String(body.reviewId \|\| '')` 对**纯空白串取到真值** ⇒ 绕过 400 校验，`review-store.text()` 又把它 trim 成空 ⇒ 抛守卫 | 5 处守卫改抛 `IllegalStateException`（落到 `GlobalExceptionHandler.onUnexpected` → `500 + ORG_GRAPH_ERROR`）。**不能**用 `IllegalArgumentException`——它会被翻译成 400，同样跑偏。`ORG_GRAPH_REVIEW_CORRUPT` / `WRITE_FAILED` 在 Node 侧本就带 code，保持不变。`ReviewApplyEndpointTest.applyBlankReviewId` 把异常交给**真实的** handler 渲染后逐字比对响应壳 |
| 61 | `resolveContext` 缺 `derived` 分支（Phase 1 遗留：当时 `SourceModel.fromGraphDocument` 还没移植，整段被跳过） | 三处连锁：① `modelDerived` 恒 false ⇒ 复检的 `skipDigestCheck` 恒 false，而反推出的源表与图谱同源、摘要比对是**自证式**的，于是「只有草稿文档、没有源表」的历史资产每次应用都被判「源表已改、图谱未重建」；② 这类资产的 row 补丁全部落 `MODEL_REQUIRED`，等于「有草稿却应用不了任何提议」；③ `modelSource` 退化成 `none`，前端的「源表来源」提示错。`/quality/scan` 与 `/enhance/proposals` 共用这条链，同样受影响 | 补 `SourceModel.fromGraphDocument`，`resolveContext` 加 derived 分支与 4 参 `allowDerived` 重载；发布门禁 `qualityScanGate` 传 `false`，保持 Node 的「门禁不允许反推，避免自证式误报」。`dump-apply.js` 的 `asset-c` 夹具 + `applyDerivedModel` 场景是这条分支唯一的看门狗，`QualityPipelineServiceTest.resolveContextExposesModelSource` 另断言两种 `allowDerived` 取值 |
| 62 | 落盘树归一正则写死 `^(proposals/)ep-[^/]+\.json$`（按 `dump-enhance.js` 的 `treeOf` 根写的） | 两个脚本的 `treeOf` 根不同：`dump-enhance.js` 从 `quality/` 起算，`dump-apply.js` 从**资产目录**起算，同一条落盘记录是 `quality/proposals/ep-….json`。正则不匹配 ⇒ 文件名里的随机 ID 没被归一 ⇒ `applySaved` 等 8 个写盘场景的 `after.tree` 每次跑都不同。它红得像「多落了一个文件」，很容易往错方向查半天 | 目录前缀做成可选捕获组 `^((?:quality/)?proposals/)ep-[^/]+\.json$`（`reviews/` 同理），归档草稿另加 `drafts/history/` 的两条（`.json` 与 `.source.json`）。一套正则同时服务两个脚本 |
| 63 | golden 串比对的两处「差一点」：① 时间戳归一写成 `replace(FIXED_NOW, "<ts>")`；② 语义边条目的 `target` 键序按 Java 习惯排成 `kind, targetId, sourceId, …` | ① Node 侧所有时间戳都等于 `FIXED_NOW`，替换看着够用；Java 侧走真实时钟，`generatedAt` / `updatedAt` / `appliedAt` / `decidedAt` 是**四个不同的串**，只替换 `FIXED_NOW` 等于没归一 ⇒ D 段大面积红。更麻烦的是它还会**间歇性绿**：显式传入时间戳的那段（`generatedAt` 选项）恰好两边相同，于是「归一生效了」的错觉会掩盖其余段落。② 键序不影响语义、不影响 Jackson 反序列化，只影响 `JSON.stringify` 原文比对 ⇒ `edgeWithModel` / `edgeWithoutModel` 两段红，而「边的内容」肉眼看起来完全正确，最容易误判成 golden 过期而去重算 golden，把错误固化进去 | ① 归一改按 **ISO 形状**整体替换（`\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\.\d{3}Z` → `"<ts>"`，`applyId` / `scanId` 另按前缀归一），显式时间戳那条分支由 `GraphProjectorProjectTest.generatedAtOption` 单独断言原值；② 键序一律按 Node 对象字面量的书写顺序 `put`（`kind, sourceId, targetId, sourceFuncId, targetFuncId`）。这也是本次移植的通则：**凡是要比字符串的地方，键序就是契约的一部分** |

> #60 与 #61 的教训是：**直译 JS 时不要因为「上游已经判过了」就简化下游的兜底或异常形态**。
> Node 的那些兜底往往是给别的调用方准备的，而移植是分批进行的——本批走不到的分支，
> 下一批的入口就会走到。异常形态尤其不能简化：`error.code || 'ORG_GRAPH_ERROR'` 这条兜底
> 意味着「有没有 code」本身就是契约的一部分。
>
> #62 与 #63 则是 golden 机制自身的坑：归一做得不够，用例红得像业务 bug；归一做得过头，
> 又会把真信号（归档文件名里的节点数、显式传入的时间戳）一起吃掉。判据只有一条——
> **这个值在 Node 侧是否可复现**：可复现的一律逐字节比，不可复现的才归一，
> 且尽量只归一其中不可复现的那几段。

### 7.4 Phase 2 批次 2D-1（CSV 严格解析 / 表格区段 / 源表导出 / 文档分诊 / 三个文档端点）

这一批的缺陷模式与前几批不同：**两条是上一轮移植自己埋的**（不是 Node 直译偏差），
另外两条是「JS 的两个分支被合并理解」。共同点是全都**不抛异常**——`parseTabularSections`
恒返回 `[]` 时，`/document-triage` 的 `structure` 只是变成 `null`，响应结构完全正常。

| # | 问题 | 影响 | 修法 |
| --- | --- | --- | --- |
| 64 | `IdTreeMapper.parseTabularSections` 用 `String.join("\\n", lines)` 拼行（字面反斜杠 + n，不是换行） | 方法**恒返回 `[]`**：拼出来的整段文本只有一个「行」，`CsvParser` 拿到的表头是 `a\nb\nc` 这种畸形串，于是任何多表输入都识别不出区段。`/document-triage` 的 `structure` 恒为 `null`、`idTree` 检测恒不命中，但响应结构与状态码全部正常 | 改成 `String.join("\n", lines)`，顺手删掉因此变成死代码的私有 `emptySection(name)`。B 段 17 个场景在修之前**全红** |
| 65 | `QualitySemanticTest` 用 `int[] calls; calls[0] += 1` 统计假 LLM 的调用次数 | `QualitySemantic.run` 把 R01–R04 丢进 4 线程池并发跑，`+=` 非原子 ⇒ 丢计数。全量跑时偶发 `expected: 4 but was: 3`，**单独跑这个类不复现**（典型的 flaky） | 换成 `AtomicInteger`。这是**既有缺陷**，与 2D 无关，是本轮把用例数从 425 抬到 513 后调度时序变化才稳定暴露出来的 |
| 66 | 相关性评估把「LLM 回包解析失败」与「LLM 调用抛异常」当成同一条降级分支 | 两者的 `relevance` 形状不同：前者 `parseLLMJson(out) \|\| {}` 归一后是 `{relevant:null, confidence:null, reasons:"", contentTypes:""}`（**空文案**），只有后者才用 fail-open 的降级文案。混为一谈会让「模型在线但回了垃圾」的场景产出 Node 侧根本不存在的文案 | 拆成两条分支，由 E 段的 `relGarbage` / `relFailed` 两段分别钉住 |
| 67 | `DocumentTriage.triage` 的 `structure[].rows` 按「非整数即 0」实现 | Node 侧是 `Number(s.rows) \|\| 0`：数字**字符串** `'3'` 会被 `Number()` 收下得 3。前端传上来的 `sheets` 来自 `JSON.parse` 的响应体，`rows` 是字符串的情况真实存在 | 改走 `JsonValues.jsNumber` + `\|\| 0` 的同口径实现，由 `triageSheetsBadShape` 段钉住 |
| 68 | golden 段内的 `data` / `error` / `after` / `headers` 是 **`JSON.stringify` 后的字符串**，`DocParseRoutes.goldenTree` 初版直接当对象取子键 | 取到 `null`，断言变成「null == null」恒真——**假绿**，比红更危险 | 统一先 `Json.read(...)` 再取子键；同时给 `goldenTree` 补一条「非空」前置断言，让「取不到」和「确实为空」分得开 |

> #64 是本批最值得记的一条：它证明了「**上一轮的移植也要对拍**」。`parseTabularSections`
> 是批次 2B-2 期间就写好的，当时没有 golden 覆盖它，静态读代码也看不出 `"\\n"` 与
> `"\n"` 的差别（在 Java 源码里两者只差一个反斜杠）。整整一轮之后，B 段 17 个场景一上来
> 全红才暴露。教训：**没有对拍覆盖的移植代码，状态应当记作「未知」而不是「已移植」**。
>
> #65 则是 flaky 测试的教科书案例：并发被测代码 + 非原子测试计数器。单类跑不复现、
> 全量跑偶发，最容易被判成「环境问题」而放过。
>
> #68 提醒的是 golden 机制自身的**假绿**风险：装载器取不到值时，
> 「断言通过」和「断言没跑」在输出上长得一样。装载器必须对「取不到」显式失败。

### 7.5 Phase 2 批次 2D-2（POI / PDFBox 解码适配器 + SheetJS SSF 移植）

这一批的缺陷密度是历批最高的，原因很具体：**它要复刻的不是业务逻辑，而是两个第三方库的
输出**（SheetJS 的 SSF 渲染 + mammoth 的 raw-text 规则），而「用现成的 Java 库顶上去」
这个最省事的方案实测不可行。23 条里只有一条是编译/构建问题（#89），其余全是
「不抛异常、只产出错误结果」——其中 #70 那条如果不做语料实测，会带着一整套
「看起来能用的」xlsx 解析上线。

| # | 问题 | 影响 | 修法 |
| --- | --- | --- | --- |
| 69 | Node 侧 `pdf-parse` 已升到 2.x（`package.json:25` 声明 `^2.4.5`，2.x 导出的是对象 `{PDFParse, Line, Table, …}`），而 `routes/org-graph.js:670-671` 仍按 1.x 写 `await pdfParse(buf)` | pdf 通道在 Node 侧**从未可用**：任何 pdf 上传恒抛 `TypeError: pdfParse is not a function` → 500 `ORG_GRAPH_ERROR` | **刻意偏离并双向登记**：Java 侧用 PDFBox 按设计意图返回 200 与真实文本；golden 照实记录 Node 的 500；测试在同一个用例里**同时**断言「golden status == 500」与「Java 200 + 精确文本」，任何一方变化都会红。Node 侧修法：`new (require('pdf-parse').PDFParse)({data: buf})` |
| 70 | 原计划用 POI 现成的 `DataFormatter` 渲染 xlsx 单元格（`cell.w`） | 1558 组语料实测 **40.37% 不一致、完全干净的格式数为 0**。典型分歧：`0.145→"0.14"`（POI 给 `0.15`）、日期格式 + 负值 → 空串（POI 照样出数）、`m/d/yy` + 0 → `1/0/00`、`[h]:mm:ss` + 1234.5678 → `29629:37:38`（POI 给 `37`）、`# ?/?` + 0 → `"0    "` 的补位空格、`General` 输出**大写 E**（`1E+21`）。另外 SSF 的 `rnd()` ≠ `toFixed`：`format("0.00", 2.675) === "2.68"` 而 `(2.675).toFixed(2) === "2.67"` | 放弃 `DataFormatter`，把 SSF 引擎逐行移植成 `core/text/SheetJsFormat`（2275 行）。移植后 9295 行 V8 实跑语料 **0 diff**（§3.9）。**这是本批最重要的一条**：省事方案不是「差一点」，而是「差四成」 |
| 71 | SSF 的四张内建表想靠肉眼从 `xlsx.js` 抄进 Java | `SSFImplicit[41]` = `_(* #,##0_);_(* (#,##0);…`（单引号串里 `\(` 塌成 `(`），而 `SSF_default_str[41]` = `_(* #,##0_);_(* \(#,##0\);…`（保留反斜杠）。**同一张表在不同来源里转义不同**，手抄必错，且错出来的是「渲染值差一个括号」这种极难定位的差异 | `parity/tables.js` 从源码正则抠出对象字面量再 `eval`，机械落盘成 `ssf-table-golden.tsv`（table 29 + implicit 53 = 82 行），Java 侧只比对表结构 |
| 72 | SSF 的 id 解析链被当成一条 | 实际有两条：`safe_format`（xlsx 读取路径）走 `table_fmt → SSFImplicit → "General"`；`SSF_format(id,…)` 直调走 `table_fmt → table_fmt[SSF_default_map[id]] → SSF_default_str[id] → "General"`（**不含 SSFImplicit**）。id 5~8、32~36 两条链解出的格式串不同；id 56 是唯一同时在两张表里的（`table_fmt` 优先） | 语料分 `str` / `id` 两段分别覆盖两条链；`SheetJsFormat` 暴露 `format`（id 链）与 `tableFormat`（safe_format 链）两个入口 |
| 73 | POI 的 `FormulaError` 枚举缺 `#GETTING_DATA`(0x2B) | `XSSFCell.getErrorCellValue()` 抛 `IllegalArgumentException: Unknown error code` → 整份文档 500，而 Node 侧照常渲染出错误串 | 改用 `getErrorCellString()` 取**文件字面量**（= SheetJS 的 `p.w`）；HSSF 才用字节码查 `SheetJsFormat.errorText`（为此把 BErr 表公开）。AOA 侧另有口径：只有 `#NULL!`（码 0）出 `"null"`，其余（含未知错误串，因为 `undefined == 0` 为假）出 `""` |
| 74 | 「只有 `<f>` 没有 `<v>`」的公式格：POI 报 FORMULA + cached **NUMERIC** 值 0（不是 BLANK！） | CSV 里凭空多一个 `0`。SheetJS 先补 `p.v=0; p.t="n"`，随后 `case 'n'` 判 `p.v == ""`——JS 里 **`0 == ""` 为真** → `continue`，整格丢弃 | 查 `XSSFCell.getCTCell().isSetV()` / `isSetT()` 判「公式无缓存值」，命中就当「格子不存在」（`Modelled.formulaWithoutCachedValue`） |
| 75 | `!ref` 直接采信 POI 的 sheet dimension | SheetJS 只在 `parse_ws_xml_dim` 的**四条**检查（`s.r<=e.r && s.c<=e.c && s.r>=0 && s.c>=0`，注意**不查 e 的负值**）全过时才采纳 `<dimension>`；否则用存活格子的包围盒 refguess；一个格子都没有时**没有** `!ref` → aoa `[]` / csv `""`（但 `parts` 仍 push `## Sheet: <名>\n`） | 复刻四条检查 + refguess + 无格子分支。`safe_decode_range` 是**宽松**解码（非法字符就地停），照抄而不用正则；无 `:` 时退化成单格 |
| 76 | 空白格按 POI 报的 `BLANK` 处理 | `sheetStubs` 默认关 ⇒ SheetJS **不存**空白格。两条出口（aoa 的 `defval:''` / csv 的 `""`）本来就一致，但多存一份会让 refguess 的包围盒变大 | POI 的 `BLANK` 一律映射成「格子不存在」 |
| 77 | numFmt 无条件从 POI 取来传给渲染器 | POI 的内建表与 SheetJS **不同**（id 47：POI `mm:ss.0` vs SheetJS `mmss.0`），一律传过去会用错表 | 只有**文件显式声明**的 numFmt 才传给 `safeFormat`：XSSF 用 `getStylesSource().getNumberFormatAt(id)`（非 null ⟺ 声明过），HSSF 用 `getDataFormatString()` vs `BuiltinFormats.getBuiltinFormat(id)` 比较；否则传 `null`，让 `SheetJsFormat` 用**自己的**内建表 |
| 78 | AOA 里每格直接放 Jackson 数字节点 | `DocumentParse.sheetEntry` 内部调 `JsonValues.jsString`，数字会走 `Json.numberText` = JDK `Double.toString`，在 `≥1e21` / `<1e-6` 上与 JS 分叉 | 每格**预字符串化**成 TextNode（数字走 `JsNumbers.toString`），让 sheetEntry 拿到的是已经按 JS 口径渲染好的字符串 |
| 79 | 夹具里的隐藏行列想用 SheetJS `XLSX.write` 写 `!rows` / `!cols` | SheetJS 的 write 路径**本身就会丢掉** hidden 标记 ⇒ 造不出「隐藏行列不跳过」的用例（路由没传 `skipHidden`，隐藏的行列照样进 `sheets` 与 `text`） | `parity/build-binary-fixtures.js` 写完后再用 JSZip 回头 patch `xl/worksheets/sheet5.xml` 打上 hidden |
| 80 | `sample-corrupt.xlsx` 起初用随机文本 | SheetJS 读不出 ZIP 魔数时会**退回把字节当 CSV/PRN 猜**，随手一段文本反而「解析成功」返回 200，逼不出 500 分支 | corrupt 夹具必须是**截断的合法 ZIP**（保留魔数与部分条目） |
| 81 | mammoth 的 raw-text 分隔符被理解成「每个节点都补 `\n\n`」 | 实际只有**段落**贡献分隔符：`text`→value、`tab`→`"\t"`、其它→children 拼接 +（paragraph ? `"\n\n"` : `""`）。`w:br`（任意 type）→ `""`，空 `<w:p/>` 也出 `"\n\n"`（于是有连续四个 `\n`）；未识别元素**不递归**、产出 `""` | 按这三行规则复刻；透传容器白名单逐个列出（`w:body w:r w:hyperlink w:tbl w:tr w:tc w:ins w:object w:smartTag w:drawing v:roundrect v:shape v:textbox w:txbxContent v:group v:rect`），`w:sdt` 只读 `w:sdtContent`、`mc:AlternateContent` 只读 `mc:Fallback`。另注 `w:noBreakHyphen`→`\u2011`、`w:softHyphen`→`\u00AD`、`w:delText` 无处理器（丢弃 + warning）、`w:instrText` 只累积不产出 |
| 82 | `w:pict`（VML 文本框）的内容按内联拼接 | mammoth 走 `toExtra()`：内容冒泡后作为**兄弟节点补在外层段落之后**，即 `inline + "\n\n" + extra`。实测 `"文本框外层\n\n文本框里的段落\n\n"`，不是内联拼接；body 层未被吸收的 extra 直接丢弃 | `Walker` 返回 `Piece(inline, extra)` 两段，由父级决定怎么拼 |
| 83 | 段落标记被删除（`w:pPr/w:rPr/w:del`）的段落按「正常段落」处理 | mammoth 让该段**不产出**分隔符，但孩子**阅读器级累积**并前置到下一个正常段落；到文档结束都没等到就丢弃。实测 `"段落尾巴紧随其后的段落\n\n"` | 复刻「累积 + 前置 + 文档结束时丢弃」三步 |
| 84 | `PDFTextStripper` 用默认分隔符 | `lineSeparator` 与 `pageEnd` 默认都取 `System.lineSeparator()`（Windows 上是 `\r\n`），而 `pageEnd` 才是**页间**那个换行的来源（PDFBox 3 没有 `setPageSeparator`）。不钉的话同一份 pdf 在不同平台给出不同文本，而 CI 只在一个平台上跑——**开发机上不复现** | 显式钉 `setLineSeparator("\n")` / `setPageEnd("\n")`，另设 word / paragraph / article 分隔符为 `""`、`setSortByPosition(false)`、`setAddMoreFormatting(false)` |
| 85 | 用 `String.format("%.2f", 0.145)` 当 `toFixed` | JDK 走最短十进制给 `0.15`，V8 走 IEEE754 精确值给 `0.14` | 必须 `new BigDecimal(double).round(MathContext(p, HALF_UP))`。另两个坑：`MathContext(p)` 位数够用时**原样返回**，要手工补尾随零到恰好 p 位；`toFixed` 的负号要自己带（BigDecimal 没有负零，`(-0.001).toFixed(2)` = `"-0.00"`），`\|x\| ≥ 1e21` 时退回 `toString` |
| 86 | 用 JDK17 的 `Double.toString` 当 JS 的 `String(v)` | JDK17 **不是**最短表示（Ryu 最短算法 JDK19 才落地），`1e21` / 次正规数 / `1e-7` 都会分叉 | 逐位 d=1..17 舍入 + `parseDouble` 往返校验，取能往返的最小 d（`JsNumbers.toString`）。64 个值 × 7 个 kind 共 3264 行语料 0 diff |
| 87 | `Math.round` 用 `floor(x+0.5)`；`toInt32` 用钳位；`toPrecision` 的指数分界记成 `e > 21` | `Math.round(9007199254740991)` = 9007199254740991，而 `floor(x+0.5)` 会给 …992（超出 2^53 后加法丢精度）；`toInt32` 是**回绕不是钳位**（`1e21\|0 === -559939584`）；`toPrecision` 的分界是 `e ≤ −6 \|\| e > p` | `round` 先判整数原样返回、且返回 `double` 不返回 `long`；`toInt32` 走位运算语义；`toPrecision` 按 `p` 判分界 |
| 88 | SSF 的 JS 正则与替换串直接搬进 Java | JS 的 `$`（串尾）在 Java 要写 `\z`（`$` 在 Java 是「行尾」，多行模式下语义不同）；JS 替换串里的 `$10`（= group1 + 字面量 `"0"`）在 Java 会被当成 group 10 | SSF 的所有替换改成**手工拼接**，不依赖 `Matcher.appendReplacement` 的 `$n` 语法 |
| 89 | `commons-codec` 交给 `spring-boot-dependencies` BOM 管 | BOM 把它压到 1.16.1，而 POI 5.3.0 要 1.17.0；离线机仓库里只有 1.17.0 → **构建直接失败**，报错信息还指向 POI 而不是 codec | parent pom 显式钉 `commons-codec:1.17.0`（本 POM 直接声明的 `dependencyManagement` 条目优先于 import 进来的 BOM），并在 pom 注释里写明理由 |
| 90 | `ReviewApplyEndpointTest` 4 例跨日失败（**接手时基线就是红的**） | 根因在测试归一化而不是生产代码：`EnhanceRoutes` 的归一正则只认 ISO 时间戳，不认 `DOC_NAME_DATE` 那种裸日期（`AssetStore.java:317` 会把文档名写成「资产名 - yyyy-MM-dd」），于是「昨天铺的夹具」与「今天算的期望」对不上 | 给 `EnhanceRoutes` 补 `DOC_NAME_DATE` 归一（**只改测试**，生产代码是忠实移植，不动）。教训：跨日敏感的用例必须把「日期」也归一化，否则每隔一天红一次 |
| 91 | `parity/tables.js` 顺手把 `SSF_default_map` / `SSF_default_str` 也 dump 出来 | `ssf-table-golden.tsv` 从 82 行变 136 行，而 `SheetJsFormatTest.builtinTablesMatchTheDrop` 断言**恰好 82 行**、且对未知 kind 抛 `AssertionError` | 只 emit `table` + `implicit` 两种 kind。那两张表的效果已被 `ssf-golden.tsv` 的 `id` 段（83 个 id × 55 个值）端到端覆盖，单独比结构是重复劳动 |

> #70 是本批的方法论收获：**「用现成的 Java 库顶替 JS 库」这个默认假设必须先证伪再动手**。
> SSF 与 `DataFormatter` 表面上做的是同一件事（数字 → 显示串），实测差四成。
> 如果没有那 1558 组语料，最省事的方案会顺利编译、顺利跑通、顺利上线，
> 然后在某张源表的「金额」列上安静地差一分钱。
>
> #69 则是反向的：**Node 侧也会坏**。对拍的目的是「与 Node 一致」，但当 Node 自己恒 500 时，
> 一致就成了「一致地坏」。这种情况要显式登记偏离、双向断言，而不是偷偷对齐或偷偷修好。
>
> #84 / #90 提醒的是两类**不会在开发机上复现**的缺陷：平台相关的默认分隔符，
> 和跨日才触发的时间归一化。前者靠「所有默认值一律显式钉死」，后者靠「归一化要覆盖
> 全部时间形态，不只是 ISO 时间戳」。

### 7.6 Phase 2 批次 2C-1（图后端只读内核 + 部署目标解析 + 两个只读端点）

| # | 问题 | 影响 | 修法 |
| --- | --- | --- | --- |
| 92 | 非数字端口（如 `NEO4J_SSH_LISTEN_PORT=abc`）：Node 是 `Number('abc') \|\| 默认`，**静默回落**；Java 的 `int` 绑定会在 **Spring 启动阶段**直接失败 | 「配置写错时的暴露时机」两侧不同。可观察的回落**结果**一致，但 Java 侧是启动失败而不是运行时降级 | 登记为刻意偏离（`01-module-mapping.md` §6）。对拍夹具 `DeployRoutes.number()` 把非数字归一成 `0`，再由 `DeployTargets` 的 `!= 0` 分支回落，于是 golden 的 `neo4jSshBadPort` 段仍然逐字节对齐。宿主视角：写错端口会在启动日志里立刻看到，比 Node 的静默回落**更好**，但要在集成文档里写明 |
| 93 | `GraphBuilderProperties.Deploy.Milvus.upsertBatch` 的默认值是 **100**（早期骨架值），而 Node 是 `Number(MILVUS_UPSERT_BATCH) \|\| 500` | 静默偏差：此前没有任何端点读它。`/deploy-targets` 一落地就会把 `vector.upsertBatch:100` 透出到 HTTP 面，2C-2 的批量写入也会按 100 分批（比 Node 多 5 倍请求数） | 字段初始化值与 `application.yml` 同步改成 **500**，并在 `hugeSshDefaults` / `hugeZeroNumbers` 两组 golden 里被逐字节钉住 |
| 94 | 对拍夹具里的凭据常量用了 `Map.of(...)` | `Map.of` 的**迭代顺序未定义**（按 hash 分散），而 golden 的 `env` 字段是 JS 对象字面量的键序串化出来的 → 整段逐字节比对**随机**失败，且换 JDK 小版本就可能换一种失败法 | 改成有序 `LinkedHashMap`（夹具里的 `ordered(...)` 助手）。教训：只要断言口径含「键序」，夹具里就**不能出现** `Map.of` / `Set.of` |
| 95 | 夹具的 `env(base, keyValues...)` 先放 base 再放显式键 | 与 JS 的 `Object.assign({...显式}, CREDS)` **顺序相反** → golden 的 `env` 段键序对不上。#94 修好后这条才暴露出来（先前被随机顺序掩盖） | 助手改成「显式键在前、凭据在后」，并在 javadoc 里写明这份顺序本身就是被钉住的契约 |
| 96 | `/deploy-progress` 的早期 501 桩把查询参数写成 `job`，Node 侧是 `url.searchParams.get('asset')` + `get('deployId')` | **契约级**静默故障：两个参数都是 `required=false`，所以任何请求都不会 400，而是恒走「查不到 → `idle`」分支。前端轮询会永远显示「没有进行中的部署」，且没有任何错误可看 | 参数名改成 `asset` + `deployId`，`asset` 缺失/空串按 Node 语义 400 `ORG_GRAPH_ASSET_REQUIRED`；golden 的 7 个路由场景把 `url` 原文也一并断言，参数名再写错会直接对不上 |

> #94 / #95 是同一类问题的两幕，也是本批的方法论收获：**逐字节对拍的夹具本身也要被对拍**。
> 键序、`Map.of` 的迭代顺序、`Object.assign` 的参数顺序这些「测试基础设施的细节」，
> 一旦被断言口径覆盖，就必须和生产代码一样严格。两条都是先加「表本身齐不齐」的守卫断言
> （`hasSize(17)` / `hasSize(7)` / golden 的键数）才暴露出来的——没有守卫，
> 一个空表或一个错序的表会让 `forEach` **静默通过**。
>
> #93 / #96 则是「桩期的默认值与参数名没人管」的典型：501 桩不读配置、不解析参数，
> 所以骨架阶段写错的东西不会有任何症状，直到端点真的落地。
> 结论是**桩也要按最终契约写签名**，哪怕实现是 `throw NotPorted.raise(...)`。

### 7.7 Phase 2 批次 2C-2a（向量库 Milvus REST + 语义向量化 embedding）

| # | 问题 | 影响 | 修法 |
| --- | --- | --- | --- |
| 97 | `MilvusClient.normalizeCount` 漏移植了「数组分支」：JS 里 `Object.values([3]) === [3]`，**数组也是 object**，所以 `{data:[[3]]}` 这种回包 Node 能读出 3 | 静默返回 0。`count()` 是 `graph-deployer` 闭合校验（`SceneText 顶点数 === 向量数`）的一侧，恒 0 会让**每一次部署都报「向量缺失」**，而向量其实写进去了——症状指向错误的模块 | 补数组分支：先判 `isArray`，取 `data[0]`；再判 `isObject` 走 `Object.values` 递归。golden 的 `milvusNormalize` 段有 6 条专打这个形状（§3.11 段 A） |
| 98 | `MilvusClient.normalizeHits` 把 falsy hit 的 score 落成 `null`，而 Node 是 `hit && (hit.distance !== undefined ? hit.distance : hit.score)` —— 短路结果是 **JS 的 `null`**，再经 `Number(null) === 0` 得 **0** | `/vector-qa` 之外的检索面（`store.search`）在回包含 `{data:[null]}` 时 score 两侧不同：Node `0`、Java `null`。前端按 score 排序时 `null` 会排到最前，命中列表顺序整段错位 | 加 `scoreIsNull` 标志位复刻「短路得 null」这一步，再走 `jsNumber`（`null`→0、`undefined`→NaN）。同源教训写进 `01-module-mapping.md` §6：**`Number(null)===0` 但 `Number(undefined)===NaN`**，两者在 JS 里不是一回事 |
| 99 | `VectorStores.validateStore` / `registerVectorStore` 的形参声明成 `VectorStore` | 编译期就**表达不出** Node 的两级校验：`null` / 字符串 / 数字 / 布尔 → `向量存储实现必须是非空对象: <id>`；是对象但缺契约方法 → `向量存储 <id> 缺少契约方法: <first>`。形参一旦是 `VectorStore`，第二类错误在 Java 侧无从触发，golden 的 G 段直接对不上 | 形参改成 `Object`，在方法体里分两级判定。代价是「非 `VectorStore` 对象」只能统一报第一个契约方法名 `ensure`（Java 反射不出 JS 的动态方法名），已登记为刻意偏离 |
| 100 | 对拍夹具 `VectorStoreGolden.FakeTransport` 的 `exchange` 与 calls 列表**非线程安全**（普通 `ArrayList` + 无同步） | `EmbeddingService` 的并发上限是 2，两条 flow 用例（`embedTexts:batching` / `embedTexts:threeGroups`）会真并发打桩 → `ArrayList` 扩容竞争，实测约 **1/3 概率**红在 `threeGroups`（丢一次 call 或抛 `ArrayIndexOutOfBounds`），且失败信息看起来像「生产代码顺序错了」，极易误判 | `exchange` 与所有 calls 读取全部 `synchronized`；同时把这两条用例的比对口径换成 `flowConcurrent`（两侧 calls 各自 canonicalize 排序后比对，见 §3.11.1 末尾的刻意偏离）。修完 `EmbeddingServiceTest` 连跑 12 次 0 失败 |

> #97 / #98 是**同一类 JS 语义陷阱的两幕**，也是这批最值钱的收获：`Object.values` 与 `Number()`
> 这两个「看起来人畜无害」的内建函数，在 `null` / `undefined` / 数组上的行为与 Java 的直觉**全都不同**。
> 两条都是 golden 揪出来的，单测（照着 Java 实现写的那种）一条都发现不了——
> 因为写单测的人和写实现的人是同一个脑子。
>
> #99 反过来是**类型系统帮倒忙**：Java 的强类型让「非法输入」在编译期就不可表达，
> 于是「对非法输入的错误文案」这条契约面直接消失。凡 Node 侧有 `typeof x !== 'object'` 这类
> 运行时守卫的地方，Java 形参都必须放宽到 `Object` / `JsonNode`，否则契约对不齐。
>
> #100 是 #94 / #95 的第三幕：**夹具本身也要被对拍**。前两幕是键序与迭代顺序，这一幕是并发可见性。
> 判据很简单——只要生产代码里有真并发（`runPair` / 线程池），夹具里的每个共享容器就必须同步，
> 否则失败率是概率性的，而概率性失败在 CI 上等于「随机红一次然后重跑就过」，最坏情况是被人当成 flaky 忽略掉。


### 7.8 Phase 2 批次 2C-2b-1（HugeGraph 客户端 + schema）

| # | 问题 | 影响 | 修法 |
| --- | --- | --- | --- |
| 101 | `HugeGraphClient.getTask` 漏了 Node 的 `allowErrorBody: true`（`hugegraph-client.js:258`），走了默认 `Call.get(15000)` | 404 时不是返回 `{found:false, taskId}` 而是抛 `HG_HTTP_404`。连带**`waitTask` 的 `not-found` 出口整条消失**——而 `ensureSchema` / `resetGraph` / `dropVertices` 全靠 `waitTask` 兜异步 Task，任何一次 Task 查询 404（服务重启后 task 表被清）都会让部署从「跳过等待」变成「整条失败」 | 新增 `Call.get(Double timeoutMs, boolean allowErrorBody)` 工厂并改用之。golden 的 `getTaskNotFound` / `waitTaskNotFound` 两条当场揪出来（B 段） |
| 102 | `HugeGraphSchema` 的四张属性表（`FUNCTION_NODE_PROPERTIES` / `SCENE_BASE_PROPERTIES` / `SCENE_TEXT_PROPERTIES` / `SCENE_META_LIST`）声明在 `PROPERTY_KEYS` / `SCENE_PROPERTIES` / `VERTEX_LABELS` 等 `ArrayNode` 常量**之后** | `ExceptionInInitializerError`：Java 的静态初始化按**声明顺序**执行，`propertyKeys()` / `sceneProperties()` / `vertexLabels()` 在方法体里前向引用了那四张表 → 运行到那里时它们还是 `null` → NPE。**方法体内的前向引用编译期不报错**，而 `mvn test-compile` 与 `mvn -DskipTests package` 都不会触发类初始化，所以整个 2C-2b-1 主代码「编译通过」的那一轮里这个类压根没被加载过 | 把四张表移到 `ArrayNode` 常量之前，并留注释说明为什么顺序不能动。第一条真正 `import` 这个类的测试（`HugeGraphSchemaTest`）立刻暴露 |
| 103 | dump 脚本 B 段的 `run` 助手写的是 `JSON.parse(JSON.stringify(await action(client)))`，没有 C/D 段那句 `value === undefined ? null : value` | `gremlinResultWithoutData` 的 golden 变成了 `{"error":{"message":"\"undefined\" is not valid JSON","name":"SyntaxError"}}`——记下来的是**生成器自己的序列化崩溃**，不是被测行为（Node 的 `gremlin()` 返回 `undefined`，Java 返回 `null`，两边语义其实一致） | 与 C/D 段统一成 `value === undefined ? null : value`，重算 golden（md5 `44c88ea2…` → `ebda7c8f…`，diff 只有这一条）。教训：**生成器内部的口径也要统一**，否则 golden 里会混进「引擎报错」，Java 侧再怎么改都对不上 |
| 104 | `planSchema(null)`：Node 侧 `existing[kind]` 直接空引用崩溃，golden 如实记下 V8 的 `Cannot read properties of null (reading 'propertykeys')`；Java 侧把 null 当「什么都没有」 | 引擎内部的报错文本不构成契约，逐字复刻等于在 Java 里硬写一句 V8 文案 | 按 #69 的手法**双向登记**：同一个测试方法里既断言「golden 的 `error.name === 'TypeError'` 与那句原文」，又断言「Java 的 `planSchema(null)` 等价 `planSchema({})`」，任一侧变化都会红。见 `HugeGraphSchemaTest.planNullTolerated` |
| 105 | `Object.fromEntries` 的**整数样式键会被 JS 重排**：`isRetryableStatus` 段按字面量顺序 `[200,201,400,404,408,429,500,501,502,503,504,0,-1]` 建对象，golden 里却是 `0,200,201,400,404,408,429,500,501,502,503,504,-1`（数组索引样式键升序在前，`-1` 不是合法索引故排最后） | Java 若照字面量顺序写 `ObjectNode`，`Json.stringify` 出来的键序与 golden 不同 → 整条用例红，而错误信息看起来像「重试状态码判错了」 | 按 golden 的顺序写，并在测试里留注释。与 #94（`Map.of` 迭代顺序）、#95（env/headers 键序）同源：**JS 对象的键序不是插入序，是「整数索引键升序 + 其余插入序」** |
| 106 | Node 的 `readVertices` / `readEdges` / `dropVertices` / `dropVerticesByIds` 都写成 `gremlin(script, 180000)` / `gremlin(script, 120000)`——把超时误当第二参（bindings）传了进去 | `Object.keys(180000)` 是空数组 → 参数被**静默忽略**，实际超时仍是 `gremlin` 内建的 120000。看起来像是「这几个方法有更长的超时」，其实没有 | Java 侧不提供「数字第二参」这个入口（`gremlin(String, JsonNode)` 只认对象 bindings），行为与 Node 的**实际**效果一致；javadoc 里写明这是 Node 的死参数。已登记进 `01-module-mapping.md` §6 |
| 107 | 三处 Node 的缺陷/怪癖需要**忠实保留**而不是「顺手修好」：① `maxBatch = Math.min(Number(x) \|\| 500, 500)` 不夹下界，`-5` 会让 `writeVertices` 的 `i += batch` **死循环**；② `waitTask` 的 `Number(options.timeoutMs) \|\| 180000` 让 `timeoutMs:0` 回落成 180000（不是「立刻超时」）；③ `retries` 走 `Number.isFinite`（不做字符串强转），所以 `retries:'1'` 回落 2 而 `retries:0` 是合法值 | 修好任何一条都会让 golden 对不上，且会让「Java 版比 Node 版行为更好」这种最难查的差异混进移植期 | 三条全部照抄，并各配一条 golden 用例（`maxBatchNegative` / `waitTaskZeroTimeoutFallsBack` / B 段各 `retries` 用例）钉住。已登记进 `01-module-mapping.md` §6 |
| 108 | `FETCH_UNAVAILABLE` 的文案是「当前 **Node** 运行时不支持 fetch」，Java 侧说这句话很怪 | 这条错误会直接透到前端与部署日志里 | **保留 Node 原文**：对拍口径要求文案逐字一致，改成「Java 未配置 HTTP 传输」会让 golden 红，而且宿主前端可能已经在按这句话做提示。已登记进 `01-module-mapping.md` §6 |
| 109 | `UriEncoding`（`encodeURIComponent` 的等价物）原先只在 `server/web` 下 | `HugeGraphClient` 拼 REST 路径要用它（`basePath` / `deleteSchema` / `getTask` 都得编码 label 与 task id），而 core 不能依赖 server | 下移到 `core/text/UriEncoding`，测试同步移到 `core/text/UriEncodingTest`，`OrgGraphController` 改 import。**server 的测试类数与用例数因此各减 1 类 / 3 例**（22→21、223→220），文档里的计数已按新口径统一 |

> #101 / #102 是这一轮最值钱的两条：**它们都是「编译通过 + 上一轮全绿」也发现不了的缺陷**。
> #101 是行为缺失（少传一个 flag，只有走到 404 才暴露），#102 是类初始化顺序（只有第一次
> 真正加载这个类才暴露）。共同点是——上一轮只做到 `mvn test-compile`，主代码一行都没被执行过。
> 这也印证了「先写实现、后补对拍」的流程里，**对拍测试必须尽快接上**：隔一轮再补，
> 中间那轮的所有断言（"编译通过"）都是空的。
>
> #103 / #105 是**生成器侧**的坑，不是生产代码的坑。判据：如果 Java 怎么改都对不上，
> 先怀疑 golden 本身——把那条用例的 Node 求值单独跑一遍，看它记的到底是被测行为还是引擎噪声。


### 7.9 Phase 2 批次 2C-2b-2a（HugeGraph 后端主体 + Neo4j 常量层 + 后端注册表）

| # | 问题 | 影响 | 修法 |
| --- | --- | --- | --- |
| 110 | Node 在 `summary.counts` **还没赋值**时就写了 `if (summary.counts) summary.counts.edgeProps = expectedEdgeProps;`（`hugegraph-backend.js`）→ 条件恒假，那一行永远不执行 | `summary.counts` 里少一个 `edgeProps` 键。这是 Node 的缺陷而不是契约 | **忠实保留**：Java 用 `if (JsonValues.truthy(summary.get("counts")))` 复刻同一条件。「顺手修好」会让 H 段 7 条闭合成功用例全红，也会把「Java 版比 Node 版更好」这种最难查的差异混进移植期（同 #107） |
| 111 | 生成器里的最小 HugeGraph 模拟器最初让 gremlin 的 `.count()` 回**裸数字** | 客户端读的是 `Number(data[0])`，`data` 是数字时 `data[0]` 为 `undefined` → 所有计数变 0 → **闭合假失败**，7 条成功路径全部退化成 `HG_CLOSURE_FAILED` | 一律回数组 `[N]`（真实响应就是 `{result:{data:[N]}}`）。Java 侧 `HgSimulator.count(int)` 同口径 |
| 112 | 模拟器最初把 `/graph/edges/batch` 实现成 upsert（覆盖属性） | 真实 HugeGraph 的批量边接口对已存在的 `(label,outV,inV)` 是**幂等跳过且不覆盖属性**——这正是 `replaceEdgeWithProps` 必须先 `drop()` 再单条写的原因。按 upsert 实现会让 `deployIncremental` 的边属性「凭空被覆盖」，掩盖掉那条 drop+单写的路径 | 批量接口改成「存在即跳过」，单条 `/graph/edges`（`writeEdgeOne`）保持 upsert 覆盖属性 |
| 113 | 模拟器最初只认 `hasLabel("X")`（双引号） | backend 里 `childIds` 那条脚本**硬编码单引号**（`hasLabel('FunctionNode')`），只认双引号会让孤儿检测恒返回空集 → `orphan` 计数错 | 正则改成 `hasLabel\((["'])([^"']*)\1\)`，两种引号都认 |
| 114 | **主代码缺陷**：Java 的 `prune` 进度事件写成 `vectorEvent(store, 0d, 0d, null)`，多出 `done:0, total:0` 两个键 | Node 那一条是字面量 `{ provider: store.provider }`（**没有** done/total）。前端按事件键集切文案，多两个键会让「清理陈旧向量」那一步的进度条显示成 `0/0` | 改成 `payload("provider", store.provider())`。7 条 deploy 用例（`deployFull` / `deployTreeOnly` / `deployNoClean` / `deployEmptySchema` / `deployStoreEmbedding` / `deployWithTemplate` / `deployIncremental`）**同时**报这一处，是本轮最集中的信号 |
| 115 | **主代码缺陷**：`HugeGraphBackend.capabilities()` 每次 `new` 一个 `ObjectNode` 返回 | Node 用 `Object.freeze` 锁死了这个对象；golden 的 `constants.frozen` 与 `builtinShapes` 都要它。可变的能力声明被调用方改掉，会让后续所有部署走错分支 | 改成 `private static final ObjectNode CAPABILITIES`，`capabilities()` 返回共享实例（`Neo4jBackend` 同口径）。`Object.freeze` 在 Java 里没有直接对应物，见 `01-module-mapping.md` §6 |
| 116 | **主代码缺陷**：`deployDocument` 的批大小写成 `clampBatch(orZero(request.batch()), MAX_BATCH)`，而 `clampBatch` 内部对 `null/NaN/0` 回落 **1** | Node 是 `clampBatch(Number(opts.batch) \|\| 300, MAX_BATCH)`——回落值是 **300**，`clampBatch` 内部的 `\|\| 1` 只是它自己的下界保护。写成 1 会让「没传 batch」的部署退化成**每批一行**，几万个顶点就是几万个请求 | 补一个 `orDefault(Double, double)` 重载表达 `Number(x) \|\| 300`，`clampBatch` 只负责夹取 |
| 117 | `VectorStore` 里出现了**两个** `sample(ObjectNode)` 默认方法（一个返回 null、一个抛 `UnsupportedOperationException`） | 编译失败：`method sample(ObjectNode) is already defined` | 保留一个，语义定为**返回 null**。Node 的判据是 `typeof store.sample === 'function'`（只有 `milvus-store` 导出 sample），Java 的接口方法恒存在、无法「探测不到」，返回 null 就等价于「这个 provider 没有 sample」 |
| 118 | `assertSectionCovered` 的覆盖状态是 `GraphBackendGolden` 的**跨类静态 Map**，而 JUnit 不保证测试类的执行顺序 | G 段的 `defer` 撤销后，若守卫仍留在 `HugeGraphSchemaTest` 而 `markCovered` 发生在 `GraphBackendsTest`，先跑的那个类会报「有未对拍的用例」 | 每一段 golden 的 `assertSectionSize` + `assertSectionCovered` **只放在一个测试类**的 `@AfterAll` 里：G 段从 `HugeGraphSchemaTest` 迁到 `GraphBackendsTest` |

> #114 / #115 / #116 三条都是**「编译通过 + 单看代码也看不出问题」**的缺陷，且全部由 H 段的
> 整体载荷比对当场揪出——这正是「先写实现、后接对拍」必须尽快接上的理由（同 #101 / #102）。
> #116 尤其阴险：它不会让任何测试报错，只会让线上部署慢两个数量级。
>
> #111–#113 是**生成器侧**的坑（同 #103 / #105）：模拟器不是被测对象，但它一旦与真实
> HugeGraph 语义漂移，golden 记下的就是「模拟器的行为」而不是「后端的契约」。判据同前：
> Java 怎么改都对不上时，先怀疑 golden 本身。


### 7.10 Phase 2 批次 2C-2c（SSH 隧道 + 部署编排 + 两个写端点）

| # | 问题 | 影响 | 修法 |
| --- | --- | --- | --- |
| 119 | **主代码缺陷**：`GraphDeployer.deployGraph` 给 per-target 的 `DeployRequest` **多转发了 `template` 键** | Node 的入参字面量里没有这个键。多转发会让 `steps.tree=false`（只写向量、不写树）的目标多出一份 Node 不存在的模板裁剪——`orchestrate` 段的 `hasTemplate` 与 `prebuiltKeys` 当场对不上 | 删掉那个键。golden 的 `hasTemplate:false` 是唯一判据；**不要**因为「Java 侧带着 template 看起来更有用」就留下（同 #107 / #110 的纪律：移植期不夹带改进） |
| 120 | ~~Neo4j 的服务器基线回读（`readGraphState`）属批次 2C-2b-2b，Java 侧抛 `UnsupportedOperationException`~~（**已收口**，见 §7.11） | E 段 `previewRemoteBaselineOk_DEFERRED_2C2b2b` 那条要 Node **真读出基线并算出 diff**，当时 Java 复现不了 | 当时用 `defer("routes", …)` 显式登记（名字写错照样红）。**可观察等价性有据可查**：同段的 `previewRemoteBaselineFails`（读失败）与 `previewRemoteBaselineEmpty`（读到空）两条 golden 响应**逐字节相同**，而两个调用方都把异常 catch 成「无基线」，所以 Java 的 UOE 与 Node 的「读失败」在路由面上不可区分。**2C-2b-2b 已撤销这条 defer 并真跑通**；golden 键名里的 `_DEFERRED_2C2b2b` 后缀沿用不改（改名会动 golden 字节与 md5） |
| 121 | **主代码缺陷**：`ServerBaselineReader.readHugeGraph` 顺序读四个数据集，第一次抛错就返回 | Node 是 `Promise.all([四读])`——数组字面量在 `Promise.all` 之前就把四个请求**全部发起**了，所以即便第一个就失败，四次 Gremlin 也已经打到服务器上。Java 只发出 1 次：golden 的 `hgClientCalls` 记 5 条（1 次 create + 4 次读），Java 只有 2 条 | 改成「按源码顺序依次全部发起、记住第一个失败、最后再抛」。真实环境里这不只影响日志：少打三条查询会让「连接失败」与「库为空」在服务端无法区分，排查增量误判时缺证据 |
| 122 | **主代码缺陷**：`createHugeGraphClient` 的 `opts.url` 在未配置时写成空串 | Node 那六个入参里**只有 `url` 没有 `\|\| ''` 兜底**，环境变量没配时它是 `undefined`，`JSON.stringify` 会把整个键丢掉。golden 里那条记录**没有 `url` 键**；Java 记成 `"url":""`，逐字节比对直接红 | 值为 null / 空时**不放这个键**（其余五个键都有兜底，恒在）。同时修夹具：`ScriptedBaseline.open` 记录入参时必须跳过不存在的键，而不是 `set(key, null)`——Jackson 的 `ObjectNode.set(…, null)` 会落成 `NullNode`，与 JS 的 `undefined` 不是一回事 |
| 123 | 审计时间戳 `audit.at` 走的是 `Timestamps.now()`，**不可注入** | `manifestAfter()` 要逐字节比对整段 manifest，而 `at` 每次都不同 ⇒ 永远红 | 夹具在比对前**按注入时钟把 `at` 复原**（Node 侧同一时刻的 `Date.now()` 就是夹具的 clock）。复原之后整段可比。**这条要写在夹具注释里**：将来 `manifest` 段莫名对不上时，第一个该怀疑的就是这里，而不是主代码 |
| 124 | golden 的 `hasDebug` 结构性恒为 `false` | Node 把 debug 钩子挂在 `new Client({debug})` 上，而假 `ssh2` 只记录 `connect(cfg)` 的入参 ⇒ 这一项永远照不到真值。若照字面理解 golden，会以为「debug 开关没移植」 | 假 transport 照抄同一口径（恒记 `false`），另用一条**非 golden** 单测 `SshTunnelsTest.debugFlagIsStrictStringEquality` 钉住 `=== 'true'` 的严格相等：`"yes"` / `"TRUE"` 都不算开，`" true "` 算（Node 侧先 trim）。`SshTunnel.debug` 刻意用 **String** 而不是 boolean 承接，否则 Spring 的宽松绑定会把 `yes`/`on`/`1` 也当成 true |
| 125 | **生成器侧缺陷**：core 夹具的假后端在「脚本只给 summary」时漏发 `connecting` / `done` 两个事件 | Node 的 `else` 分支只看 `script.events`，**与 summary 无关**——漏发会让 `orchestrate` 段里所有「只指定 summary」的用例少两步进度 | 改成**无条件 emit** 默认事件流，再由 `script.events` 覆盖。同 #111–#113：假实现不是被测对象，但它一旦与真实语义漂移，golden 记下的就是「假实现的行为」 |
| 126 | **夹具侧两处**：`Harness` 构造时漏了 `properties.setDataDir(workDir/data)`；`call()` 把控制器返回值又包了一层 `Api.ok(...)` | 前者让所有用例撞 404 `ORG_GRAPH_ASSET_NOT_FOUND`（资产注册表读的是默认目录）；后者让响应壳变成 `{success,data:{success,data:{…}}}`，`routeRecord` 记下的是双层壳 | 补 `setDataDir`（Node 侧 `DATA_DIR == workDir/data`，是沙箱副本的 `__dirname/../data`）；`call()` 直接返回控制器的响应壳——**控制器方法本身就返回 `Api.ok(...)`**，异常路径经 `GlobalExceptionHandler` 渲染后也是完整壳，两条路径口径必须一致 |
| 127 | Node 缺陷：`runDeployJob` 组装 `deployGraph` 入参时**漏了** `baseMaterialsByTarget` 与 `baseSources` 两个键 | 路由层算出来的服务器基线素材与「基线来源」标记传不进编排层。这是 Node 的既有缺陷而不是契约 | **忠实保留**。golden 的 `droppedKeys` 字段专门钉住它（`ScriptedOrchestrator` 会检查这两个键是否出现在 opts 里）。修好它会让增量部署的行为与 Node 分叉——那是独立的一次行为变更，不该混进移植期 |
| 128 | Node 死代码：`graph-deployer.js:291` 的「向量化不闭合」守卫（`embedded.length !== materials.length`）恒不成立 | 无——`vectorizeMaterials` 保证等长 | 原样保留（`GraphDeployer.java:367`）。删掉它会让两侧的源码结构对不上，将来 Node 侧改动时更难定位 |
| 129 | `GraphDeployer` 的 `Embedder` **没有缺省实现**，传 null 会在 `vectorizeMaterials` 里 NPE | 宿主如果只装配了图后端、没接 embedding 服务，部署会在向量阶段炸出一个没有上下文的 NPE | 刻意不给缺省：`core` 零依赖，拿不到任何 embedding 实现；而「静默跳过向量化」会让部署产出一个**没有场景向量的图**，比明确失败更糟。装配侧由 `GraphBuilderServerConfiguration.embeddingService` 保证非 null（离线路由未配时是 `HttpEmbeddingClient`） |
| 130 | 宿主没引 `org.apache.sshd:sshd-core` 时 `SshTunnels` 拿到 null transport，抛 `IllegalStateException`，文案与 Node 不同 | Node 侧**不存在**「ssh2 缺失」这个状态（它是 `dependencies` 里的硬依赖），所以这条文案没有对拍基准 | 登记为偏离：文案写明「未找到 `SshTunnelTransport` 实现（宿主未提供 `org.apache.sshd:sshd-core`，也未注册自定义隧道 Bean）。请改配直连地址 `<directKey>`」——**给出可操作的下一步**，并由路由层收成 502 `ORG_GRAPH_DEPLOY_*_TUNNEL_FAILED`。配了直连 URL 时整条路径不碰 transport，因此退避不影响直连部署。由非 golden 单测 `SshTunnelsTest.missingTransportFailsLoudly` 钉住 |
| 131 | SSHD 传输层（建连 / 端口转发 / 保活 / 重连）**无法在沙箱里对拍** | 沙箱禁一切 socket，MINA SSHD 的行为拿不到 golden；Node 侧的 `ssh2` 同样只能靠假模块 | 对拍口径**定在 SPI 边界之上**：`SshTunnelTransport` 的三个方法刻意一一对应 Node 的三次 socket 操作（`net.connect` 探端口 / `net.createServer().listen()` / `server.close()`+`client.end()`），golden 逐字段记录传给 `ssh2` 的 `connectCfg`，Java 侧对应记录传给 SPI 的 `SshTunnelSpec`。**状态机与配置推导全对拍，传输层本身不对拍**，真正连隧道的验收放到宿主环境冒烟（与 Neo4j Bolt→HTTP 同一处置，见 `00-migration-plan.md` §6） |

> #119 / #121 / #122 三条都是**主代码缺陷**，且全部由「整段载荷逐字节比对」当场揪出——
> 单看代码都看不出问题（#121 甚至要读懂 `Promise.all` 的求值时机才知道错了）。
> 这与 #101 / #102 / #114–#116 是同一模式：**编译通过 ≠ 行为对**，对拍必须尽快接上。
>
> #125 / #126 是**生成器与夹具侧**的坑（同 #103 / #105 / #111–#113）。判据仍然是那句：
> Java 怎么改都对不上时，先怀疑 golden 本身与夹具，再怀疑主代码。
>
> #127 / #128 是**忠实保留 Node 缺陷**的两例（同 #107 / #110）。移植期的判据只有一条：
> 与 Node 可观察等价。「Java 版比 Node 版更好」是最难查的一类差异，一律留到移植完成后再做。

### 7.11 Phase 2 批次 2C-2b-2b（Neo4j 写入主体 + `Neo4jDriver` SPI + HTTP tx 通道）

| # | 问题 | 影响 | 修法 |
| --- | --- | --- | --- |
| 132 | **Node 缺陷 + 刻意偏离**：`neo4j-backend.js:692` 在 `if (steps.sceneMeta)` 块里引用 `vectorRows`，而那个 `const` 是在 `if (steps.vectors)` 块内解构的（该块 621 行就闭合了） | `steps.vectors=false` + `prebuilt.tree` 缺席 + `steps.tree=false` 三者同时成立时必然 `ReferenceError: vectorRows is not defined`。这是一个**合法配置组合**（「不写向量、不写树，只补场景元数据」），却崩在一个与配置无关的变量名上，报错信息完全指不到根因 | Java 改读方法作用域的 `prebuilt.vectorRows`（`Neo4jBackend.java:1023` 留了注释）——那段 Node 注释写的是「用向量行里的 `leafRef` 反查」，设计意图明确。**忠实保留会让合法组合直接崩**，因此这一条按 #69 / #104 的手法登记为**刻意偏离**而不是照抄。golden 里没有这条组合（Node 跑不出来），正常路径由 `deploySceneMetaOnly` / `deployFullWithoutPrebuiltTree` 等用例覆盖 |
| 133 | **主代码缺陷**：`Neo4jHttpDriver.postRaw` 拼 `statements` 数组时，循环里建好了 `item`（`statement` + `parameters`）却**漏了 `body.add(item)`** | 每一条 HTTP 请求发出的都是 `{"statements":[]}`——空语句数组。Neo4j 会正常回 200 与空 `results`，于是**连得上、不报错、什么都写不进去**：`deployDocument` 会一路「成功」到底，只在闭合校验时炸出计数全 0，排查方向会被彻底带偏（看起来像行构建错了） | 补 `body.add(item)`。揪出它的是新写的 `Neo4jHttpDriverTest.autoCommitRun`——**不是 golden**：I-2 段的接缝在 `Neo4jDriver`，假 driver 压根不经过 HTTP 层。这正是「换了传输实现 ⇒ 传输层没有对拍基准」的代价，必须用非 golden 的传输自检补上 |
| 134 | **主代码缺陷**：`httpBaseUrl("bolt://")` 的空 authority 被 `rewritePort` 拼成 `":7474"`，最终返回 `http://:7474` | 空主机名的地址不会在构造期报错，而是拖到第一次请求才失败，且失败信息是一个畸形 URL——`NEO4J_URL_REQUIRED` 这条本该在装配阶段就给出的错误码永远不触发 | `rewritePort` 在 authority 为空时**不补端口**、原样返回，让上层的 `rest.isEmpty()` 检查兜住并报 `NEO4J_URL_REQUIRED`。`Neo4jHttpDriverTest.rejectsUnusableUrls` 钉住 null / 空白 / `bolt://` 三种输入 |
| 135 | 一致性自检的余弦相似度是浮点除法：`[0.5,0.5]` 与自身算出 `0.9999999999999998` 而不是 `1` | 非 golden 用例 `embeddingConsistencySuccess` 断言 `similarity == 1d` 直接红。**两侧行为其实一致**（JS 同值），Node 判 `ok` 的依据是 `rounded === 1`（`Number(similarity.toFixed(4))`），不是 `similarity === 1` | 断言改成 `isCloseTo(1d, within(1e-9))`，`rounded` 仍按 `== 1d` 严格断言，并在测试里写明判据来源。教训：**照抄 Node 的判据，不要照抄自己对判据的想象** |
| 136 | **夹具侧缺陷**：`deployClosureFailed` 那条例子要把计数队列首项 `+7`，最初写成 `Json.putNumber(counts.set(0, …), 0, …)` | `Json.putNumber(ArrayNode, double)` 是**尾部追加**而不是按索引覆写，于是队列多出一项、编译还过不去（`set` 返回 `JsonNode` 而非 `ArrayNode`）。若侥幸编译通过，这条用例记下的会是「队列长度变了」而不是「闭合差 7」 | 改成一句 `counts.set(0, number(旧值 + 7d))`。同 #103 / #126：**夹具里的助手语义也要按名字读一遍**，`putNumber` 的两个重载（对象字段 / 数组追加）差得很远 |

| 137 | **生成器夹具失真**：`dump-offlinemodel.js` 的 `httpError(status, body)` 是**手搓**的 `new Error(...)` 再挂 `httpStatus` 字段，没走真实的 `errors.offlineError('HTTP_ERROR', …)` + `errors.snippet(…)` | 产出的 message 缺 `OFFLINE_MODEL_HTTP_ERROR：` 前缀、缺 `name`，是**生产中不可能出现的形状**——真实的 `transport.postForm` 就是这么抛的（对照 I 段 `callOfflineFailurePropagates`，它走真实 `postForm`，前缀就在）。影响 4 例：`chat.completionHttpError`、`chat.transportFailureMapsStatus`、`embedding.transportFailureMapsStatus`、`transport.sendEnvelopeExhaustsRetries`。Java 侧照这份 golden 实现就会**少一个错误码前缀**，而 golden 本身还是绿的 | 改成调用真实 `errors.offlineError(...)` + `errors.snippet(...)`。判据同 #69：**夹具里的错误必须走生产代码的同一条构造路径**，手搓出来的错误只能证明「我理解得和自己一致」。golden md5 `adcc6254…` → `5a675c48…` |
| 138 | **生成器夹具失真**：`scrubPaths` 只擦了绝对路径，**没擦变体配置文件的自增序号** `offline-model-case-\d+.json` | N 取决于「本次运行第几次写变体配置」，是生成器的执行顺序产物而**不是契约**。Java 侧的用例分组与调用顺序不同，编号必然对不上——`config.offlineMalformedFile` / `fileConfigOverridesBuiltin` / `cacheKeyHitsOnSecondRead` 三例共 6 处字符串会随机红 | `scrubPaths` 增加一条 `offline-model-case-\d+\.json` → `offline-model-case.json` 的归一。判据：**凡是「第几次」类的自增量都不能进 golden**，与 #107 的 `waitTask` 轮询次数不同——那个是**确定性**地绑到语句条数上的 |
| 139 | **生成器夹具失真**：`embeddingInner(vectors, options)` 只认 `idField` / `ids` 两个 option，**静默丢弃**传进来的 `codeid` | `parseEmbeddingWithStrayCodeid` 这条例子的内层里**根本没有 stray codeid**，用例名与内容不符。它要证明的是「embedding 段的 `parse.codePath === ''` 所以**不查业务码**」，而夹具造不出这个前提 → 这条 golden 什么都没钉住 | 给 `embeddingInner` 加 `opts.extra` 浅合并，调用点改 `{ extra: { codeid: '99999' } }`。判据：**用例名就是断言**，名字里写了什么夹具就必须造得出来；对不上的时候先用例名可疑还是夹具可疑，看 golden 记到的值 |
| 140 | **生成器夹具失真（最严重的一处）**：10 个 `inner*` 用例的 payload **漏了 `messages`** | `buildInnerPayload` 的最后一步是 `normalizeMessages`，没有 `messages` 直接抛错 → 采样参数覆盖、passthrough 白名单、`model_config`、四个开关（`enable_thinking` / `stream` / `echo` / `user_id`）**一个分支都走不到**，golden 里记了 **11 条一模一样的报错**。这一整段（chat 内层 payload 的组装契约）实际上是**零覆盖**的，而用例数看着是满的 | 新增 `withMessages(payload)` 辅助并套用到除 `innerMinimal` 外的全部 `inner*` 用例（`innerMinimal` 刻意留空 payload，专门钉「messages 必填」）。修完后 `innerSamplingHonored` / `innerPassthroughWhitelist` / `innerFlags` / `innerModelConfigIncludesModel` / `innerPassthroughAlwaysStripped` 才记到真实产物。**这是 #94「段大小守卫证明不了没漏用例」的加强版**：段大小对、用例名对、连报错都对，但 11 条报错互为副本——所以覆盖守卫之外还要看**golden 值的多样性** |
| 141 | **主代码缺陷**：`OfflineModelSettings.channelDescription` 把 `origin` / `pathname` / `model` / `mode` / `txCode` 五个字段过了 `JsonValues.jsText(...)` | Node 的 `describe()` 是**原样透传**（`endpoint.origin` 是什么就写什么）。配置里写 `"txCode": null` 时 Java 给 `""`、Node 给 `null`——而 `describe()` 的产物直接进 `GET /status` 的健康检查，`""` 与 `null` 在「这个字段配了没有」上是两个答案 | 新增私有 `copyRaw(target, field, source)`：键不存在则不写、JSON null 保留原样。只有 `enabled` / `stream` / `enableThinking` 三个字段走 `!!` 布尔化（Node 侧确实写了 `!!`）。判据：**`jsText` 是「拿来当字符串用」的助手，不是「照抄一个值」的助手**——照抄要用 `set(field, node)` |
| 142 | **测试夹具缺陷**：E 段的私有辅助 `merge(baseJson, extraJson)` 声明返回 `JsonNode`，但 8 个调用点把它当**第三个 `String` 形参**传给 `inner(name, inlineJson, payloadJson)` | 8 处 `incompatible types: JsonNode cannot be converted to String`，整个 E 段（53 例）编译不过。同文件里还有一个**从未被调用**的 `inner(String content, String resultJson)` 重载，与三参版同名，是写混的根源 | `merge` 改成返回 `Json.stringify(merged)`，删掉那个死重载。连带一处真缺陷：`shapeUpstreamRaw` 原先复用 `shapeUpstream` 再覆写 `body`，于是**先把 SSE 正文当 JSON 解析**（`transportStream` 恒红）——生成器的 `shapeUpstreamRaw` 压根不解析，Java 侧也不能解析 |
| 143 | **测试夹具缺陷**：G 段限流用例最初用「每个任务睡 ordinal 毫秒」来稳定 `completions` 次序 | 1ms 级 stagger 实测约**四分之一概率翻序**；改成「入场即开完成闸」后更糟——线程启动快慢会让**后提交的任务先抢到名额**，协调方按提交序等第 1 个任务完成，而第 1 个任务正堵在公平信号量的队列里等第 3 个任务让位 → **死锁**（10s 超时后报「任务未在时限内完成」）。公平信号量的 FIFO 只约束「已经排进队列的线程」，约束不了「谁先到队列」 | 改成两级放行：**① 逐个入场**——提交第 i 个任务后自旋等它真的拿到名额（`inFlight` 涨到 i）或排进等待队列（`getQueueLength()` 涨到 `i-limit`），再提交第 i+1 个；**② 全部就位后按提交序开完成闸**。改完连跑 15 轮 0 flake。判据：**并发夹具的确定性只能靠显式的会合点，不能靠时长差** |
| 144 | **装配缺口（批次 3A 主体漏的）**：内置离线配置在 Java 的 jar 里**无处可寻**。Node 的 `BUILTIN_CONFIG_PATH` 是 `path.join(__dirname,'..','..','config','offline-model.json')`，随仓库发布（Dockerfile `COPY config ./config`），所以只配 `MODEL_MODE=offline` 就能跑；Java 侧 `offlineBuiltinConfigPath` 的默认值 `config/offline-model.json` 是个**文件系统相对路径**，而 `graph-builder-server/src/main/resources/` 下当时只有 `application.yml` | `PathOfflineConfigStore.load()` 读不到 ⇒ `problems:["配置文件不存在：config/offline-model.json（…）"]` ⇒ `Loaded.config() == null` ⇒ `channelEnabled()` 恒 false ⇒ **chat 与 embedding 两条离线通道全禁用**。且内置文件与 `DEFAULTS` 的**唯一**实质差别就是 `endpoint.timeoutMs`（300000 vs 120000），所以就算哪天有人把 `DEFAULTS` 当兜底也仍然是错的超时。整条内网信封协议在 Java 侧「配置就位、开箱不可用」 | ① 把 Node 那份 `config/offline-model.json` 逐字节复制进 `graph-builder-server/src/main/resources/config/`；② 新增 `server/adapter/ClasspathOfflineConfigStore` 承接第三级来源（文件系统优先，**只有路径逐字等于 `builtinPath` 才回落 classpath**，缓存键 `classpath:<资源名>:<字节数>`）；③ `GraphBuilderServerConfiguration` 加 `@Bean @ConditionalOnMissingBean OfflineConfigStore`（`offlineModel(…)` 本来就用 `ObjectProvider` 收口，`getIfAvailable()` 自动拿到）。**回落只认内置路径**是刻意的设计约束：宿主显式配的 `OFFLINE_MODEL_CONFIG` 读不到时**原样透传**文件系统那条错误，绝不悄悄换成 jar 里的默认端点——否则 ConfigMap 挂载失败完全不可见。看门狗是 `ClasspathOfflineConfigStoreTest`（10 例，见 §3.15），**已实测反向验证**：把 jar 内那份资源移走后 4 条立刻红 |
| 145 | **装配缺口**：`application.yml` 里 3A 的 env 绑定**一个都没有**。文档 §7 承诺「环境变量名已对齐 Node 版，可直接复用现有 `.env` / docker-compose 清单」，但 `OFFLINE_MODEL_CONFIG` / `OFFLINE_MODEL_CONFIG_JSON` / `OFFLINE_MODEL_DEBUG` 与路由表认的 12 个厂商密钥键（`DEEPSEEK_KEY` / `QWEN_KEY` / … / `INTENT_EMBEDDING_ROUTE`）全都没绑 | Spring 的宽松绑定只认 `GRAPH_BUILDER_LLM_OFFLINE_CONFIG_PATH` 这种「前缀 + 驼峰转下划线」的形式，**不会**把 `OFFLINE_MODEL_CONFIG` 绑到 `graph-builder.llm.offline-config-path` 上。所以宿主沿用 Node 的 `.env` 直接起 Java 服务时：离线配置路径拿不到、内联 JSON 拿不到、密钥一个都进不了 `providerKeys` ⇒ `modelEnv()` 的 `putIfFilled` 全跳过 ⇒ `LlmRoutes` 逐条路由**静默降级**（没有 key 的路由直接不注册，不报错） | `application.yml` 的 `graph-builder.llm` 下补齐 5 个绑定 + `provider-keys` 的 12 个键（逐个 `${KEY:}` 显式列出，不用通配——Spring 没有「把任意 env 灌进 Map」的写法）。空串等价于未配置：`putIfFilled` 会把空值整个跳过，所以默认全空时行为与「什么都没配」逐字节相同。`ClasspathOfflineConfigStoreTest.ymlDefaultMatchesPropertyDefault` 把 12 个键名逐个断言，漏一个就红 |
| 146 | **文档写了、代码没有**：`docs/04-integration-guide.md` §7 的配置表里有 `llm.offline-debug`（对应 env `OFFLINE_MODEL_DEBUG`），但 `GraphBuilderProperties.Llm` **没有** `offlineDebug` 字段，`modelEnv()` 也不 put 这个键 | 宿主照文档配 `graph-builder.llm.offline-debug=true` 会直接**启动失败**（Spring 的未知属性绑定），或者在宽松模式下被静默忽略——两种都比「文档没写」更难查。而且就算当时把它塞进 `provider-keys` 直传表，`boolean` 语义也是错的：Node 的判据是「**非空即真**」（`"0"` 也算真），Spring 会把 `"0"` 绑成 `false` | 补成真属性 `Llm.offlineDebug`，类型刻意用 **`String`** 而不是 `boolean`，由 `OfflineModelSettings.debug()` 自己按 JS 口径判真值；`modelEnv()` 加 `putIfFilled(env,"OFFLINE_MODEL_DEBUG",…)`；yml 绑 `${OFFLINE_MODEL_DEBUG:}`。与 `Deploy.SshTunnel.debug`（`NEO4J_SSH_DEBUG === 'true'` 严格相等）是**同一个取舍**：凡是 Node 侧对字符串做真值/相等判定的开关，Java 一律用 `String` 承接原始文本再自己比，否则 Spring 的宽松绑定会替我们做决定 |
| 147 | **已交付端点的响应壳差异**：Node 的 `server.js:82` 是 `if (offlineModel.isOfflineMode()) health.models = offlineModel.describe()`，而 Java 的 `HealthController` 只返回 `{ok, service, time}` 三键，**离线模式也不多给 `models`** | `/healthz` 是探针唯一能看到「内网模型通道到底通不通」的地方。3A 主体把 `describe()` 接到了两处（`LlmRoutes` 的离线伪路由取 `origin`、`chat.js` / `embedding.js` 的 `NOT_CONFIGURED` 错误取 `reason`），**唯独漏了这个出口**。后果与 #144 叠加成最坏组合：内置配置读不到 ⇒ 两条通道全禁用 ⇒ 而健康检查仍返回一个**正常的 200 三键响应**，K8s 探针绿、运维看不出任何异常，直到第一次调 AI 端点才炸 `NOT_CONFIGURED` | `HealthController` 注入 `OfflineModel`，`isOfflineMode()` 为真时追加 `models` 键（**键序即契约**：恒在 `time` 之后）。看门狗是 `HealthControllerTest`（5 例，见 §3.15），三种形状全钉：公网三键 / 离线四键且通道 enabled / 离线但配置读不到时 `problems` 非空且通道 disabled（**反静默**断言）。⚠ `/healthz` 不在 `routes/org-graph.js` 里，`drive-endpoints.js` 的 golden 语料**照不到它**——这类「不在路由表里的出口」只能靠专门的自检 |

> #133 / #134 都是**主代码缺陷**，且都由「非 golden 的传输层自检」揪出——这与 #101 / #114–#116 /
> #119 / #121 / #122 那批「由 golden 逐字节比对揪出」的路径不同。判据值得记下来：
> **凡是按选型换掉了实现的那一层（这里是 Bolt → HTTP tx），对拍基准就没了，
> 必须另写一层非 golden 的自检把「实现选择本身」钉住**，否则缺陷会一路溜到宿主环境。
>
> #132 是本项目第 4 例「Node 缺陷不照抄」的**刻意偏离**（前三例：#69 的 pdf-parse、
> #104 的 `planSchema(null)`、#106 的死参数）。与 #107 / #110 / #127 / #128 那批
> 「忠实保留」的分界线只有一条：**照抄会不会让一个合法输入直接崩**。会崩就偏离并登记，
> 只是「行为不够好」就照抄。
>
> #135 / #136 是**测试与夹具侧**的坑（同 #103 / #105 / #111–#113 / #125 / #126）。
>
> #137–#140 是**生成器侧**的四条夹具失真，本轮一次性重算 golden 才修掉（md5 五连跳：
> `adcc6254…` → `5a675c48…`(#137) → `196d1d1a…`(#138) → `8b84bdb5…`(#139) →
> **`667f28fa013e0fe1f9177d0b91a5e0fb`**(#140，当前落盘值)；每次改动后都验过两跑逐字节相同）。
> 这四条的共同点是「golden 是绿的，但钉不住东西」：#137 钉了一个生产中不存在的错误形状、
> #138 钉了一个执行顺序产物、#139 用例名与内容不符、#140 一整段 11 条记录互为副本。
> **#140 值得单独记**：它说明「段大小守卫 + 覆盖守卫」这两道防线仍然漏得掉
> 「用例跑了、但跑的全是同一条报错」这种失效模式。
>
> #141 是本轮唯一的**主代码缺陷**，由 golden 的 `config.channelDescription` 段逐字节比对揪出
> （与 #101 / #114–#116 / #133 / #134 同一类路径）。#142 / #143 是 Java 侧测试夹具的坑
> （同 #103 / #136），#143 那条尤其值得记：**并发对拍夹具必须用显式会合点，
> 不能用时长差**——1ms 的 stagger 在 CI 上就是四分之一概率的偶发红。
>
> #144–#147 是**批次 3A-2**（装配面与出口层收尾）补的四条，性质与前 143 条都不同：
> **它们不是「算错了」，而是「算对了但接不上」**——`core` 的 287 例 golden 全绿、
> md5 一字未动，可宿主真按 `docs/04` 接进去，内网离线通道仍然是死的。
> 三条的共同根因是「对拍只覆盖了纯函数层，装配层没有对拍基准」：
> golden 语料一律通过**直接 `new`** 构造 `OfflineModelSettings`（env / store / builtinPath
> 三个参数都由夹具给），于是「Spring 会把哪个 env 绑到哪个属性」「jar 里到底有没有那份资源」
> 「探针从哪个出口看得见这些」这三件事**没有任何一条用例经过**。#147 是同一个根因的
> 另一个断面：`describe()` 在 `core` 里被对拍得极其充分（C 段 33 例），可它在 Java 侧
> **压根没有 HTTP 出口**，所以对拍全绿也照不到「探针看不见」。判据值得记下来：
> **凡是「配置 → 装配 → 行为 → 出口」这条链上换过实现形态的地方（文件路径 → classpath
> 资源、`process.env` → `@ConfigurationProperties`、`server.js` 的手写路由 → Spring 控制器），
> 都必须另写一层非 golden 的装配自检**，与 #133 / #134 那条「换了传输实现就要补传输自检」
> 是同一个道理。更具体的一条：**golden 语料的覆盖面 = 生成器驱动得到的那部分路由**，
> 不在 `routes/*.js` 里的出口（`/healthz`、`/favicon.ico`、404 兜底）天生照不到，
> 移交前必须逐个点名核对。
> #146 另有一层教训：**文档里写下的每一个配置项都是契约**，写完要回头核一遍字段真的存在——
> `docs/04` §7 那张表是宿主唯一的接入依据，写一个不存在的属性比不写更糟。

### 7.12 Phase 3 批次 3B-1（缺口填充 + 确定性实体消解）

| # | 问题 | 影响 | 修法 |
| --- | --- | --- | --- |
| 148 | **JS 的宽空白集与 Java 不同**：JS 的 `\s` 与 `String.prototype.trim()` 认 U+00A0（不换行空格）/ U+1680 / U+2000–U+200A / U+2028 / U+2029 / U+202F / U+205F / U+3000 / U+FEFF，而 Java 的 `\s` 与 `String.trim()` **都不认**（U+200B 零宽空格则两侧都不算空白） | `normalizeNodeName` 与 `isPlaceholderValue` 会**静默分叉**：名字里带不换行空格的两个节点，Node 归一后相同（该合并）、Java 归一后不同（不合并）⇒ `/resolve-entities` 的 `merges` 少几条；值是 `"待补充\u00a0"` 时 Node 判**占位**（进缺口清单）、Java 判**有值**（跳过）⇒ `/fill-gaps` 的 `gaps` 少几个。两处都不抛异常，前端只看到「合并/填充少了」，排查方向会指向数据而不是运行时差异——与 §4.1 的数字口径、§4.3 的排序口径同一类「语言运行时差异」 | `GraphQualityTools` 里自建 `JS_SPACE` 常量（JS 认的全部宽空白字符集）+ `jsTrim()`，并用 `JS_SPACE` 拼 `TRAILING_PUNCT`（尾标点剥离）与连续空白折叠的正则。**已实测反向验证**：把 `jsTrim` 换成 `String.trim()` 后 `GraphQualityToolsPlaceholderTest` 立刻 2 红（`javaWideWhitespace` 断在 golden 用例 `placeholder.nbspOnly` 上 + `guardSection` 覆盖守卫）；A 段为此新增 6 例、B 段新增 9 例专门钉这条（含 U+3000 / U+FEFF / U+2028 与「U+200B 两侧都不算空白」的边界） |
| 149 | **`JSON.parse` 的严格性**：Jackson 默认 `FAIL_ON_TRAILING_TOKENS=false`，读完第一个合法值就停；JS 的 `JSON.parse` 要求**整串恰好是一个值** | `parseFillResponse` 的「大括号切片兜底」正是靠这次**解析失败**才触发的。放宽之后会走错分支：`'{"fills":[…]} 后面还有 } 干扰'` 这类回包在 Node 侧整串解析失败 → 切片后末花括号落到干扰字符上 → 仍失败 → 回 `[]`（一个 fill 都不套用）；Jackson 宽松模式会**直接返回那批 fills** 并真的写进文档。表现是「模型回了一段带解释的 JSON，Java 全采纳、Node 一个不采纳」，而 `/fill-gaps` 是**写路径**，多套用的值会落进草稿 | 专用 `ObjectReader`（`STRICT_JSON`）打开 `FAIL_ON_TRAILING_TOKENS`，只用于 `parseFillResponse` 的两处解析；`Json` 门面的全局 mapper 不动（别处仍要宽松读）。**已实测反向验证**：关掉该 feature 后 `GraphQualityToolsFillTest` 立刻 2 红（`braceSliceFallback` 断在 golden 用例 `parseFill.brokenJsonBraceSlice` 上 + `guardSections` 覆盖守卫） |
| 150 | **生成器侧四处失真**（同 #137–#140 那一类：「golden 是绿的，但钉不住东西」）：① `scrub()` 只处理字符串、**不递归**；② `record.data = compact(scrub(record.data))` 对**已是 compact 串**的值又包了一层；③ C/F/G 三段各有一条用例喂 `null`；④ 三条 G 段用例（`keptNameChangesAfterMerge` 等）设计得**触发不了自己想钉的现象** | ① `ORG_GRAPH_TEMPLATE_MISSING` 的 500 文案里留着 `/tmp/gb-qtN/data/...` 绝对路径，golden 一落盘就**绑死机器**，换台机器重跑必然 diff；② `data` 变成「字符串套字符串」，Java 侧没法直接比结构（要比就得先 `readTree` 两次，而那种断言写错了也看不出来）；③ `nullNodeInList` / `fillEntryNull` / `nullDocument` 让 Node 直接抛 `TypeError`，**生成器整个崩掉**，后面几段一条都产不出来；④ kept 节点选错了（只有一个非空属性且带 `name`），合并根本没改到 `name`，于是 `keptNameChangesAfterMerge` 里的 `inputUnchanged` **恒为 true**——用例名与内容不符，`merges[].keptName`「合并之后才算」这条语义**一条都没钉住** | ① `scrub` 改成对数组与对象都下钻的递归版；② 先 `JSON.parse` 再 `scrub` 再 `compact`，只包一层；③ 三处改成 `capture()` 如实记下 V8 的 `{name, message}`（**双向登记**，手法同 #104）；④ 重设计夹具——kept 给**两个**非空属性 + **空** `name`、dropped 只有**一个**非空属性但**带** `name`，这才真的产出「合并后才算的 `keptName`」与 `inputUnchanged:false`，并补 `secondMergeSeesUpdatedKeptName`、`mergeCreatesPropertiesOnKept` 两条。四处修完重算 golden，两跑逐字节相同（md5 见 §3.16） |
| 151 | **H 段的输入取自 golden 本身**：`QualityToolsRoutes.call()` 的 `requestBody` 与 `url` 都是从 `qualitytools-routes-golden.json` 读的 | 扰动 golden 的**输入**字段（`requestBody` / `llmCalls[].prompt`）**不会**让任何测试变红——两侧一起变。这是数据驱动对拍的**固有属性**，不是缺陷，但**必须显式登记**：否则后来人做反向验证时会误以为 H 段把输入也钉住了，从而以为「路由面 33 场景」覆盖得比实际更严 | 登记为已知边界，写进 §3.16。H 段真正钉住的是**输出**（`status` / `envelopeKeys` / `data` / `error`）与**模型调用序列**；输入的正确性由 A–G 段在 core 侧独立钉住（同一批纯函数、同一份夹具文档，两侧各自算）。反向验证时只扰动输出字段——本轮改 `fillNoGapsUnknownTypeWarning` 的 `data.warnings` 计数，2 红 |

> #148 / #149 是本轮**在侦察阶段就识别、由 golden 事后证实**的两处 JS 语义陷阱
> （不是先写错再修）：读 `graph-quality-tools.js` 时看到 `.trim()` 与 `JSON.parse`
> 就分别去核了 JDK 的对应行为，两处都不同，于是直接写进实现并**专门加用例**钉住。
> 这与 §4 那五条「语言运行时差异」是同一类，判据也一样——
> **凡是 Node 侧用了 JS 内建字符串/JSON 语义的地方，都要先问一句「JDK 的默认行为一样吗」**，
> 一样才敢直接换 API。两处都已实测反向验证（改回 JDK 默认行为立刻红），
> 证明用例钉的是语义而不是实现。
>
> #150 是**生成器侧**的四条夹具失真，与 #137–#140 完全同源，其中 ④ 与 #139
> （「用例名与内容不符」）是同一个失效模式：**用例跑了、断言也过了，但它想钉的现象压根没发生**。
> 段大小守卫与覆盖守卫都抓不到这类问题，唯一的办法是**给每条用例做一次「反向验证」**——
> 故意破坏被测语义，看它红不红。本轮抽了四处做（见 §3.16 末表），四处全红。
>
> #151 是一条**边界登记**而不是缺陷：它说明「数据驱动对拍」这个手法有一个必须写下来的盲区。
> 与 #140 的教训合起来读：**golden 的段大小与覆盖率只能证明「用例存在且被断言过」，
> 不能证明「断言钉住了想钉的东西」**——前者靠守卫，后者只能靠反向验证。


### 7.13 Phase 3 批次 3B-2（AI 质检：确定性规则 + 分治编排 + `/audit` 路由）

> ⚠ **已下线（撤回）**：`POST /audit` 端点与 `GraphAuditService`、`graphaudit-routes-golden.json`
> 及其 24 个路由场景已删除；`graphaudit-golden.json` 的 A–K 内核段仍随仓保留。
> 本节及 #152–#161 作为迁移历史保留，审核内核现由 `/audit-stream` 复用。

| # | 问题 | 影响 | 修法 |
| --- | --- | --- | --- |
| 152 | **`partitionGraph` 对「大图 + 悬挂边」崩成 500——Node 侧真实缺陷**：边分派处写着 `if (si === undefined \|\| ti === undefined) return; // 悬挂端点由 schema 校验器负责`，但连通片 BFS 在它**之前**就执行 `adj['ghost'].forEach(...)`，对未声明端点抛 `TypeError: Cannot read properties of undefined (reading 'forEach')` ⇒ 那句守卫在绝大多数输入下是**死代码** | 大图（`nodes > 1000 \|\| edges > 1000`）里只要有一条边的端点不在 `nodes` 里，`/audit` 就是 **500 `ORG_GRAPH_ERROR`**，而不是一条 `invalid_edge_endpoint` finding。小图路径**不受影响**（`deterministicAudit` 照常产出 `invalid_edge_endpoint`），于是同一份文档「小的时候有质检结果、长大了直接 500」，前端只看到一个内部错误，排查方向会指向部署而不是数据规模 | **照抄**（判据同 §7 表尾：修掉它会让两侧在同一输入上分叉，且这是 Node 既有行为、不是移植引入）。golden **双向登记**：core `partition.danglingEdgeThrows` 记 `{throws:{name:"TypeError",…}}`、routes `auditPartitionedDanglingEdge` 记 500 / `ORG_GRAPH_ERROR`（message 用生成器的 `{scrubMessage:true}` 折成哨兵 `"<internal>"`——V8 的 `TypeError` 文案带内部细节，不宜逐字入库）。Java 侧 `AuditPartition.partitionGraph` 的 `adj.get(id)` 返回 `null` → NPE，由 `GlobalExceptionHandler.java:63` 的 `@ExceptionHandler(Exception.class)` 映射成同一 500 / `ORG_GRAPH_ERROR`。另用 `partition.danglingEdgeDeterministicSurvives`（= `["unused_type","invalid_edge_endpoint"]`）钉住小图路径确实不受影响 |
| 153 | **`Object.keys` 与 `JSON.stringify` 在 JS 内部自相矛盾**：`AssetRules` 派生的字段对象在 Node 是字面量 `{key, label, type: f.type, required, options}`，五个键**恒被声明**；模板没写 `type` 时它的值是 `undefined` ⇒ `Object.keys` **看得见**这个键、`JSON.stringify` **丢掉**它 | golden 能钉住的是 `Object.keys` 那一侧（`assetRules.entityFieldKeysFull`），而 Java 侧只有 Jackson 序列化后的形状（键直接不存在）。若照 golden 字面比键列表，Java **恒红**；若改成两边都比 JSON，就把「Node 的字段对象声明了 5 个键」这条语义**丢了** | 两个口径**各自对拍**：`GraphAuditLimitsTest.fieldKeyLists` 按 Node 的声明序把 `type` **插回第 3 位**再比 `Object.keys` 口径，其余断言走 JSON 口径。同类问题在 §4.1（数字）与 #148（宽空白）里也出现过——**凡是 JS 的「键存在但值是 undefined」，Java 都没有对应状态**，必须选一个口径并写明 |
| 154 | **生成器的 `concat` 夹具事故**：`chain(20).nodes.concat(chain(15, 'm'))` 里第二个实参**不是数组**，`Array.prototype.concat` 对非数组实参**不展开**，于是 nodes 的末项是**整份文档对象**（没有 `id`） | 这条输入本该被当成 bug 修掉，但实测发现它是**唯一**能让 `partitionGraph` 的「悬挂端点 → return」分支真正走到的用例（其余场景该分支被 #152 的 BFS 崩溃挡在前面）。修掉它等于同时失去「节点缺 id」与「死代码分支被激活」两处覆盖 | **刻意保留**并双向登记：`GraphAuditGolden.concatQuirkDoc(firstChain, secondChain, secondPrefix)` 在 Java 侧复刻同一份怪文档；`partitionFull` 的私有 `rawId(item)` 把 id 缺失（JS 的 `undefined`）折成 JSON `null`，因此 `partition.twoMediumComponents` 的第 2 批 nodeIds 正是 `[null]`。⚠ 后来人重算 golden 时**不要**「顺手修正」这个 `concat`——它一变，H 段两条用例的期望值就全错 |
| 155 | **两个 `null` 口径相反**：`buildContentIndex(null)` **不抛**（Node 是 `(document && document.nodes) \|\| []`），而 `deterministicAudit(null, …)` **抛** | Java 移植时给两者都加了 `Objects.requireNonNull` 风格的守卫，于是 `contentIndex.nullDocument` 恒红；反过来若都不加守卫，D 段的抛错用例又红。这处不对称在 Node 里是**偶然形成**的（两个函数各自写各自的判空），但 golden 一旦钉住就成了契约 | 按 Node 分别处理：`GraphAudit.buildContentIndex` 用 `document == null ? List.of() : nodesOf(document)`（golden `contentIndex.nullDocument` = `modelSource:"derived"` / rowCount 0），`deterministicAudit` 保持抛。**本轮修的是前者**——它是 3B-2 三处主代码修改之一 |
| 156 | **`auditPreambleLines(null)` 必须抛**：Node 直接解引用 `template.node_types`，null 模板是 `TypeError` | Java 侧一开始写了 `template == null ? null : template.get("node_types")` 的「防御式」守卫，于是 golden 的 `preamble.nullTemplate`（记着 `{throws:{name:"TypeError",…}}`）恒红。这类**善意的空值守卫是 parity 的敌人**：它把一个「两侧都该崩」的输入变成「一侧崩一侧不崩」 | 去掉两处守卫，改为直接 `template.get(...)`，null 模板抛 NPE，并在 javadoc 里写明「刻意不判空，对齐 Node 的解引用语义」。同类判据见 #104 / #150 ③：**照抄会不会让一个合法输入直接崩**——null 模板不是合法输入（路由面在它之前就已 500），所以照抄 |
| 157 | **`callLlm` 不能预判路由**：Node 的假 `llm-client` 是「**先 push 进 `llmCalls`、再判 route 抛**」，Java 侧若在 `GraphAuditService.callLlm()` 里先检查 `llmClient.route() == null` 就抛，模型调用记录会少一批 | golden `routes.auditPartitionedLlmUnavailable` 因此记了 **6 次调用**（3 个批次各重试一次 + 全局层再重试 3 次）；加了预判后 Java 记 **0 次**，`llmCallCount` 从 21 掉到 15，**场景断言与系统提示词断言一起红**。真实宿主上这不影响功能，但「模型不可用时到底重试了几次」正是分治编排的成本契约 | 去掉 `route() == null` 预判，只保留 `llmClient == null` 守卫，其余交给 `LlmClient.chat()` 内部抛（`RoutedLlmClient.java:92` / `OpenAiCompatibleLlmClient.java:69` 都抛 `GraphBuilderException("LLM_UNAVAILABLE", "未配置 LLM API Key", 503)`），javadoc 已改写说明「刻意不预判，对齐 Node 的调用计数」 |
| 158 | **不复刻 `CONTENT_CACHE`（`WeakMap`）**，且 `modelSource:'none'` 在 Java **不可达** | ① Node 用 `WeakMap` 把 `document → index` 缓存起来（反推源表约 40ms/次）；Java 不缓存，同一文档重复审查会多算几次。② Node 的 `'none'` 只能靠「访问 `document.edges` 就抛」的**敌意对象**触发（golden `contentIndex.noneModelHostileEdges`），Jackson 的 `JsonNode` 造不出这种对象 ⇒ Java 恒为 `'derived'` | ① 登记为**刻意偏离**：index 是 `(document, model)` 的纯函数，缓存只影响性能，而调用方（`GraphAuditService` 与 `PartitionedAudit`）本来就**只建一次并显式传递**，缓存收益为零。② Java 保留 `try/catch → "none"` 分支（不删，删了就是「按不可达裁剪语义」），测试 `GraphAuditContentIndexTest.noneModelSourceIsUnreachableInJava` 按 #104 **双向登记**：断言 golden 是 `none`、Java 同形状文档是 `derived` |
| 159 | **`onProgress` 是确定的，`onBatch` 不是**：`completed++` 与进度字符串拼接之间**没有 `await`**，而 `onBatch` 的调用点在各批次自己的微任务里 | `onProgress` 恒为 `[[0,N,'分批并行审查中'], [1,N,'已完成 1/N 批'], …, [N,N,'跨批一致性汇总中']]`（**最后一条在 global 调用之后**），可以逐字整段比；`onBatch` 的次序依赖微任务调度，**不能**逐字比。若把首条进度挪到提交任务之后，序列就变成 `[[1,N,…], …]`，`progressSequenceConcurrencyOne` 等 **8 条**用例立刻红（反向验证 M3 已实测） | golden 一律把 `onBatch` **按 batchNo 排序后**记录，`onProgress` 原序记录；Java 侧注入 `Runnable::run` 的 executor 复现同一序列，前提是「分批并行审查中」必须在**提交任务之前**发出。这条也解释了为什么 `PartitionedAudit` 的 `Options` 要同时暴露 `sleeper` 与 `executor`：**两个都是编排语义的一部分**，不是测试便利 |
| 160 | **V8 的整数键序**：`Object.create(null)` / 字面量对象上的**纯数字键**会被 V8 提前并按升序排，与插入序无关 | `uttOwner` / `descOwner` / `firstWords` / `buckets` / `byType` / `typeDist` / `funcIdOf` / `indexRecord` 的 `content` + `hasContent` 都可能是纯数字键（节点 id 是 `"1"` / `"10"` 这种），一旦提前，prompt 的行序、类型分布串、finding 的 `node_ids` 顺序**全部漂移**。这类分叉不抛异常，只让 prompt 逐字比对恒红 | 一律走 `JsonValues.jsObjectKeys`（§4.4 的既有工具）。golden 为此**专钉 8 条**：`deterministic.numericAliasOwnerOrder`、`numericDescOwnerOrder`、`monotoneNumericFirstWord`、`contentIndex.funcIdOfNumericNodeIds`、`prompt.numericEdgeTypeOrder`、`partitionPrompt.globalNumericTypeOrder`（实测 `一、类型分布：2 ×1，10 ×1，zz ×2`）、`partition.numericNodeIds`、`lines.numericNodeIds`。**新增任何按 id / type 建映射的地方都要过一遍这个函数** |
| 161 | **`parseAuditResponse` 的三例非字符串输入**：Node 靠 `String(text \|\| '')` 归一，于是 `12345` → `"12345"`、`{…}` → `"[object Object]"`、`[{…}]` → `"[object Object]"`（**数组也是这个串**，不是 `""`） | Java 的方法签名只收 `String`，无法表达「传进来一个数字/对象」。若把签名放宽成 `JsonNode` 去复刻 `String()`，就要在 core 里重写一遍 JS 的 `ToString` 语义（§4.1 那套），成本远大于收益 | 签名保持 `String`，测试传**等价字面量** `"12345"` / `"[object Object]"` / `"[object Object]"`，并在夹具注释里写明「Node 侧的原始输入是数字/对象/数组，`String()` 归一后就是这三个串」。K 段其余 34 例是真实字符串输入，覆盖不受影响 |

> #152 是本轮**唯一的 Node 侧真实缺陷**，也是「照抄还是修掉」这条判据最典型的例子：
> 修掉它，Java 的 `/audit` 在大图上会比 Node **更好用**，但两侧就此分叉，
> 灰度期的 A/B 对比会出现「同一份文档 Node 500、Java 200」的假差异。
> 结论仍是照抄 + **双向登记**（golden 记 `{throws:…}` 与 500，Java 用 NPE + 全局兜底映射到同一出口），
> 并把缺陷本身写进台账交给宿主侧决定是否上游修。
>
> #153 / #155 / #156 / #158 / #161 是同一类问题的五个面：**JS 有而 Java 没有的状态**
> （`undefined` 键、`null` 与「不存在」的区别、敌意对象的 getter、`String()` 的万物可转）。
> 处理口径统一为「保留分支 + 双向登记 + 在测试名里写明不可达」，
> **绝不**为了让测试变绿而删掉 Node 有的分支。
>
> #154 / #157 / #159 是**生成器与夹具侧**的三条纪律，与 #137–#140、#150 同源：
> golden 的价值不在「跑通了」，而在「钉住了」。#157 尤其值得记住——
> **假实现的调用计数也是契约**，任何「提前短路」的优化都会让 `llmCallCount` 分叉，
> 而 `llmCallCount` 直接对应宿主侧的模型账单。
> #160 则是 §4.4 那条既有纪律的又一次验证：**只要映射的键可能来自用户数据，就必须过 `jsObjectKeys`**。


### 7.14 Phase 3 批次 3C-1（图谱知识测试集：确定性派生 + 有序落盘脚本 + `/eval-dataset` 路由）

> ⚠ **已下线（撤回）**：`POST /eval-dataset`、`EvalDatasetTools` / `EvalDatasetService`、
> 两份 eval golden 与全部相关测试已删除；本节 #162–#166 仅作迁移历史保留。

| # | 问题 | 影响 | 修法 |
| --- | --- | --- | --- |
| 162 | **`buildCases` 的 MULTI 段对空 `domains` 取下标——Node 侧真实缺陷**：多意图配对那一段写的是 `domains[i % domains.length]`，当图里**没有任何 `is_executable_leaf:true` 的意图**时 `byDomain` 为空 ⇒ `domains.length === 0` ⇒ `i % 0` 是 `NaN` ⇒ `domains[NaN]` 是 `undefined`，紧接着读 `pool.length` 抛 `TypeError: Cannot read properties of undefined (reading 'length')` | **空图、或一张没有任何可执行叶子意图的图，`derive` 与 `save` 两个动作一律 500** `ORG_GRAPH_ERROR`（`scaffold` 与 `validate` 不受影响，因为它们不走 `buildCases`；小图只要有 **1 个**可执行叶子就完全正常）。前端拿到的是一个没有任何线索的内部错误，排查方向会指向服务而不是数据。⚠ 这条路径在真实数据上**很容易踩到**：fresh 部署时图还没建完、或整张图全是知识意图（`is_knowledge_intent` 而 `is_executable_leaf:false`） | **照抄**（判据同 §7 表尾：修掉它会让灰度期出现「同一份图 Node 500、Java 200」的假差异，且这是 Node 既有行为、不是移植引入）。Java 侧用 `modIndex(i, 0)` 返回 **`-1`**、`lengthOf(null)` 抛 **NPE** 复现同一条路径，由 `GlobalExceptionHandler` 的 `@ExceptionHandler(Exception.class)` 映射成同一个 500 / `ORG_GRAPH_ERROR`。golden **双向登记**：core 记 `cases.emptyGraphCrashes` / `cases.noExecutableCrashes` / `derive.emptyGraphThrows`（`{throws:{name:"TypeError",…}}`，Java 侧断言 NPE **且文案照抄 Node 的措辞** `Cannot read properties of …`）、routes 记 `deriveEmptyGraphCrashes` / `deriveNoExecutableCrashes`（500，message 按 `{scrubMessage:true}` 折成 `<internal>`）。同类还有一条：`validateEvalDataset(dataset, null)` 里 `doc.nodes` **没有**真值守卫（`dataset.graph` 有），`doc` 为 `null` 时同样 Node 抛 `TypeError` / Java 抛 NPE（golden `validate.docNullCrashes` / `cases.nullDocCrashes`） |
| 163 | **`undefined` 的三态在 Jackson 里表达不出**（#153 同源，但这一批有**四处**同时中招）：①对象里值为 `undefined` 的键——Node 的 `canonicalJson` 会写出字面量 `undefined`（于是那串 canonical **不是合法 JSON**），Java 侧键**直接不存在**；②**数组里**的 `undefined` 元素——Node 走 `Array.prototype.join(',')` 变成**空串**（`turns: []` 而不是 `[null]`），Java 是 `[null]`；③顶层 `undefined`——Node 的 `canonicalJson(undefined)` 返回 JS 的 `undefined`、`digest(undefined)` 直接抛 `TypeError`，Java 的 `canonicalize(MissingNode)` 返回 `""` | ①③ 让 canonical 串与 digest **两侧分叉**；②只在 `turns` 全为 `undefined` 时可见。更要紧的是**第四条**：`Object.keys` **看得见**值为 `undefined` 的键，于是 `derive.undefQuirk.graphKeys`、`cases.undefQuirk.caseKeys`、`action.validateWithoutDataset.keys`、`summarize.datasetWithoutCategories.keys` **四处的键数不同**（值与 JSON 全文两侧一致）。若照 golden 字面比键列表，Java 恒红；若改成两边都比 JSON，就把「Node 声明了这个键」的语义丢了 | 一律**双向登记**（`assertDeviation`：断言 golden 与 Java 的值**确实不同**、并把 Java 的值钉死，将来有人「顺手对齐」会立刻红）。其中 `derive.undefQuirk.digest` 那一例做了更强的一件事：在 Java 侧**逐字复现 Node 的 canonical**（三处 `replace`：`templateId:undefined`、`query:undefined`、`turns:[]`）并验证 sha256 == golden 的 `0f95ba6c…c3210a1`，**证明分叉点就是 `templateId:undefined`** 而不是别的地方。影响面写清楚：只有**缺 `template_ref`**、或叶子意图**既无 `scope_in` 又无 `name`** 的图会让 digest 分叉，而两者都是模板必填项 ⇒ 生产数据不会走到。数组那一态反而是**逐字相同**的（`MissingNode` 落到 `Json.numberText` 的 `asText()` 兜底得 `""`，于是 `[,1]` 两侧一致），已当正常用例对拍 |
| 164 | **大整数的 canonical 写法**：`canonicalJson(12345678901234567890)` 在 Node 是 `12345678901234567000`（double 的十进制最短表示），Java 是 `1.2345678901234567E19`（`Json.numberText` 对 `\|x\| ≥ 9e15` 走 `Double.toString`） | 只影响「评测集里出现超过 2^53 的整数」这种输入——`caseId` / `query` 都是字符串，`counts` 是小整数，实际不会走到 | 按 **#158②** 的既有口径登记为**已知偏离**，不改 `Json.numberText`（它是全局口径，为一条走不到的用例改动会波及所有 digest）。golden `canonical.bigInteger` 用 `assertDeviation` 双向登记 |
| 165 | **请求体直通文件路径（Node 本来就有，照抄 + 大声登记）**：`save` / `load` 的 `outputDir`、`save` / `load` 的 `version` 与 `datasetId` 都从**请求体**取值，直接拼进 `<data>/evals/<datasetId>.<version>.json` 或 `outputDir`。净化只做在**文件名那一段**（`/[^a-z0-9.-]/gi`），而 `outputDir` **完全不净化** | 调用方可以让服务往**任意目录**写文件、读**任意目录**里的 JSON。这不是移植引入的，Node 侧一模一样；但在 Java 侧它跑在宿主平台的进程里，权限通常比 Node 微服务大 | **照抄**（改行为就是改契约，且会让 golden 分叉），但把它写进三处文档：`02-api-contract.md` §2.6 的 ⚠ 条目、`04-integration-guide.md` §8 的冒烟清单旁、以及 `EvalDatasetService` 的类注释。给宿主的建议是**在网关按白名单剥掉 `outputDir`**（`version` / `datasetId` 因为过了净化正则，只能写出 `-`/空串，风险低一档）。golden 的 `routes.loadDirMissing` 刻意用了 `<work>/never-created` 这个**外部目录**，把「`outputDir` 真的生效」这条行为钉死，免得后来人以为它已经被拦掉了 |
| 166 | **`saveEvalDataset` 的落盘方式**：Node 是裸 `writeFileSync`（非原子），Java 改成**原子写**（临时文件 + `Files.move(…, REPLACE_EXISTING)`） | 落盘**字节完全相同**（`Json.writePretty(dataset) + "\n"`，两空格缩进 + 末尾换行），差别只在「写到一半被并发读走」的窗口。§4 的红线本来就要求「写盘一律原子写」，这里跟红线走 | 登记为**刻意改进**（不是偏离：可观察的字节与 `loadEvalDataset` 的结果都相同）。`EvalSaveLoadTest` 的 `@Order(7)` 额外断言**不留 `.tmp` 残留**——否则 `loadEvalDataset` 的目录扫描会看见它（虽然它过不了 datasetId 前缀过滤，但残留文件会污染 `filesAfter`） |
| 167 | **J 段的 `reset` / `prepare` 是生成器里的脚本状态，golden 里没记**：`route(name, body, {reset, prepare, files})` 的三个开关只存在于 `parity/dump-evaldataset.js` 的调用点上，写进 golden 的只有 `filesAfter`（结果） | Java 侧必须**手工照抄**这两个集合（`EvalDatasetRoutes.RESET` / `PREPARE_CORRUPT`）与 27 个场景的**执行次序**。重算 golden 时若调整了场景顺序或增删了 `reset`，Java 侧不会「编译失败」，而是以**莫名的 404 / 422** 变红，排查方向会先怀疑移植逻辑而不是脚本状态 | 三道防线：①`RESET` / `PREPARE_CORRUPT` 的每个名字都必须真实存在于 golden（`assertScriptConsistent()`）；②`filesAfter` 的有无**直接读 golden 字段**（不硬编码），于是「该记目录却没记」会红；③测试类用 `@TestMethodOrder(OrderAnnotation)` + `@Order(1..6)` 把 27 个场景**按 golden 顺序**分成 6 个方法，且整个类共用一个 `@TempDir`（`evals/` 的状态跨方法保留）。同类纪律见 #159（`onProgress` 确定而 `onBatch` 需排序）与 #154（生成器夹具事故刻意保留）：**「生成器里的顺序也是契约」** |
| 168 | **`/generate` 的 `maxTokens` 原值透传**：Node 是 `{maxTokens: body.maxTokens \|\| 8000}`，把请求体里的**原值**一路透传进 HTTP 载荷——`"999"` 发字符串、`1234.7` 发小数、`-5` 发负数（`callLLMJson` 不做任何归一） | `LlmClient.Options` 只有 `int maxTokens`，表达不出「字符串 999」与「小数 1234.7」⇒ golden 的 `llmOpts` 去重集（5 项）与 Java 侧逐字比会**恒红** | 按「JS 真值 → `Number()` → int 截断」折算（`GenerateService.maxTokens` 与 `GenerateRoutes.foldMaxTokens` **同一口径**，不各写一份），非有限值回落 8000、非正数再由 `maxTokensOr` 回落 8192。比对时把 golden 的 5 项**按同一口径折算**后再比（5 项 → 4 项，`1234` 与 `1234.7` 同值）。**判据**：整数额度（8000 / 1234）两侧完全一致，所以这条折算**不会**掩盖服务层回归——`DEFAULT_MAX_TOKENS` 8000→8192 的反向验证 9 红即为证；分叉只发生在客户端本来就在乱传的时候。与 #140 / 3B-2 的 `opts` 登记同类，但那两处是「Node 不传第三参」，这里是「Node 传了个不该传的类型」 |
| 169 | **模型回复非字符串**：golden 的 `parse.nonStringReply` 记的是 Node 侧 `extractJsonText(123)` 抛 `text.trim is not a function`（TypeError） | `OrgDocumentGenerator.LlmCall` 的返回类型是 `String`，**「模型回了个数字」这件事在 Java 的类型系统里不存在**（编译期就挡掉了），无法复刻那条 TypeError | 登记为 `NOT_APPLICABLE`：Java 侧只断言「`replyType != "string"` 且 Node 记了 `ok:false`」，**不复刻**异常类型与文案。判据同 #161（`parseAuditResponse` 的非字符串输入按等价字面量对拍）——**「Java 更强的类型系统」本身就是一种偏离，要登记而不是假装对齐**。这也是全套 golden 里唯一一条 `NOT_APPLICABLE` |
| 170 | **`/generate` 的大整数**（#164 的**新站点**）：`parse.bigNumbers` 的回复含 `12345678901234567890`，Node 的 `JSON.parse` 折成 double `12345678901234567000` | Jackson 保 `BigInteger` 全精度 ⇒ 产物里的数字**字面量不同**，整串 `document` 比对恒红 | 按 #158② / #164 的既定口径**照抄不修**（折成 double 会让 Java 侧丢精度，且与其它端点不一致）。比对时 Java 侧用一份**全精度期望串**（`GenerateParseTest.BIG_INTEGER`），并**额外断言 golden 里含 Node 那个折损值** `12345678901234567000` ⇒ 「两侧各自记了什么」是双向钉住的，不是单边放行 |
| 171 | **数组回复的 `wire` 与 `effective` 分家**：模型回 `[1,2]` 时，七键骨架挂在数组上是**隐藏属性**（JS 给数组加非下标属性，`JSON.stringify` 看不见）⇒ 响应 `document` 是 `[1,2]`，而 `validateDocument` / `validateGraph` 读到的是**刚补齐的空** `nodes`/`edges` ⇒ 资产校验反而**通过**、模板校验不通过 ⇒ **200 + `success:false`** | Java 的 `ObjectNode` 与 `ArrayNode` 是两个类型，「一个既是数组又带七个对象键的值」在 Jackson 里**不可表达** | 用 `GeneratedDocument(JsonNode wire, ObjectNode effective)` 显式表达这一对：响应写 `wire`、校验跑 `effective`、metadata 合并只改 `effective`。**不做「统一成一个对象」的简化**——那会让「模型回了个数组」这条错误输入静默变成一张空图的合法产物（`success` 反而可能变 `true`）。反向验证里「校验跑 `wire`」与「响应写 `effective`」两处变异**各红 2 例**，证明这一对拆分的两侧都承重 |

> #168–#171 是同一类的四条：**「JS 有而 Java 没有的表达」在生成链路上的四种落点**
> （#153 / #158 / #163 / #164 的延续）。共同判据是——**照抄行为 + 双向登记 + 给出「为什么这条折算
> 不会掩盖回归」的可验证理由**，绝不在 Java 侧偷偷「修好」：
> #168 的理由由反向验证承担（`DEFAULT_MAX_TOKENS` 8000→8192 是 9 红，不是 0 红），
> #170 的理由由「额外断言 golden 里含 Node 的折损值」承担，
> #169 / #171 的理由由「Java 的类型系统本来就更强 / 显式拆成一对」承担。
>
> 本轮还有一条**流程性教训**（不进台账，记在 §3.19 末尾）：反向验证跑出**绿**时，
> 第一反应应该是**怀疑夹具退化**而不是「这个变异太弱」。两处 `putUnlessUndefined` 一开始都绿，
> 根因是 12 份模板夹具**全都带** `template_id` + `template_version`——
> 「`JSON.stringify` 丢掉值为 `undefined` 的键」这条语义**没有输入能激活**。
> 补两份缺键模板（`noVersion` / `noId`）与 5 个用例后立刻都红，
> 且 **routes golden 的 md5 未变**（D 段逐字节相同），既有两份 golden 的 md5 也未变。


> #162 是本轮**唯一的 Node 侧真实缺陷**，与 #152 是同一类：一句看似合理的代码在
> **退化输入**（空 `domains` / 悬挂端点）上崩掉，而正常输入下完全看不出来。
> 判据也一样——照抄 + 双向登记 + 把缺陷本身写进台账交给宿主侧决定是否上游修。
> 值得注意的是它比 #152 **更容易踩到**：`/audit` 要「大图 + 悬挂边」两个条件同时成立，
> 而这里只要图里**一个可执行叶子意图都没有**就够了（fresh 部署、纯知识图谱都会中）。
>
> #163 / #164 是 #153 / #158 的延续：**JS 有而 Java 没有的状态**。这一批的新东西是
> 「同一个根因在四处同时中招」，以及**用 sha256 反证分叉点**这个手法——
> 与其登记「digest 不同」，不如把 Node 的 canonical 串在 Java 侧逐字拼出来再哈希，
> 这样登记的就不是「有差异」而是「差异**恰好**来自 `templateId:undefined`」。
>
> #165 是本轮**唯一的安全类登记**：不是移植缺陷、也不是刻意偏离，而是 Node 既有设计在
> 宿主环境里被放大的一条风险。判据是「照抄行为 + 大声登记 + 给网关一条可执行的缓解措施」，
> **不**在 Java 侧偷偷加白名单（那会造成两侧行为分叉，且让宿主误以为已经安全了）。
>
> #166 / #167 是两条纪律：#166 说明「§4 的红线优先于逐字复刻实现细节，前提是可观察字节不变」；
> #167 说明**数据驱动对拍的一个盲区**——golden 记的是「结果」，而生成器里的「脚本」
> （顺序、reset、prepare）不会自动进 golden，必须在 Java 侧重写一遍并加守卫。

### 7.15 Phase 3 批次 3D-1a（抽取地基：分块 / 摘要 / 断点缓存 / 进度表 / `/extract-progress`）

| # | 问题 | 影响 | 修法 |
| --- | --- | --- | --- |
| 172 | **`Object.keys` 看得见值为 `undefined` 的键**（#153 / #163 家族的**新站点**，这次落在进度查询的响应面）：`setExtractProgress(jobId, undefined, 5, …)` 之后，Node 的 `Object.keys(progress)` 是 **4 项**（`completed` / `total` / `phase` / `updatedAt`），而 `JSON.stringify(progress)` 只有 **2 键**——`completed:undefined` 被序列化丢掉、但键还在 | golden 的 `progress.undefinedCompleted` 同时记 `result`（序列化串）与 `keys`（`Object.keys`），Java 的 `ObjectNode` **表达不出「值为 undefined 的键」**：键不存在 ⇒ 两边键列表恒不同。若照 golden 字面比 `keys`，Java 恒红；若不比 `keys`，就丢了「Node 声明过这个键」的语义 | **`result` 逐字全比**（这一侧两侧真的一致），`keys` 单独用一张**显式剔除表**比：`ExtractProgressRegistryTest.UNDEFINED_KEYS = Map.of("undefinedCompleted", List.of("completed","total"))` 记的是「这几例里 Node 有而 Java 不可能有的键」，比对时先剔掉再比顺序。**剔除表本身是断言的一部分**——将来 Node 修了这个怪癖，golden 的 `keys` 会变短，剔除表就对不上而红 |
| 173 | **`assignUnlessUndefined` 必须用 `remove` 而不是 `skip`**：`upsertExtractCheckpoint` 的「自定义键与既有键位全保」里，`entry` 的某个键值为 `undefined` 时，Node 的 `Object.assign` 会**把目标上已有的同名键删掉**（`JSON.stringify` 里消失），而不是「保持原值」 | 只 `skip` 的话，`upsertUndefinedTotalDropsPrevTotal`（prev 有 `total:7`、entry 的 `total` 是 `undefined`）在 Java 侧会留下 `total:7`、Node 侧整键消失 ⇒ 落盘字节不同 ⇒ **缓存续跑的判定跟着不同**（`read` 认 `docs`，但 `total` 会回写进响应） | `ExtractCacheStore.assignUnlessUndefined` 在值为 `undefined` 哨兵时调 `remove(key)`。这与 `GenerateService` 那两处 `putUnlessUndefined`（#168 邻域）**方向相反**：那边是「新键不出现」，这边还要多管「已有键被抹掉」。两处的分叉面**都只在 `Object.keys`**，序列化后一致——所以两侧都用「先比序列化串、再单独比键列表」的双轨口径 |
| 174 | **`prune` 的正则必须写 `\.json\z`，不能写 `\.json$`**：JS 的 `/\.json$/`（无 `m`）只认**输入末尾**，Java 的 `$` 还认「**末尾换行之前**」 | 缓存目录里出现名为 `stale.json\n` 的文件时（Windows 侧工具、或误用 `println` 写文件名都会产生），Java 会把它**当成缓存删掉**，Node 不会 ⇒ 灰度期两边 prune 的结果集不同 | Java 侧写 `Pattern.compile("\\.json\\z")`。golden 用 `pruneNewlineInNameIsNotJson` 钉住（该例由 §3.20 的生成器事故 #4 补出）。**同类既有站点**：`ASSET_ID_PATTERN` 的 `\A…\z`（§3.18 的反向验证里那条「等价变异」是因为用了 `Matcher.matches()`；这里用的是 `Matcher.find()`，`$` **不等价**） |
| 175 | **非对象 `docs` 桶**：`upsert` 出来的 checkpoint 若 `docs` 是个字符串 / 数字，Node 在 `'use strict'` 下执行 `checkpoint.docs[docId] = …` 抛 `TypeError: Cannot create property … on string` → **500**；Java 侧对应的是 `ClassCastException` → **500** | 两侧**状态码与错误码都相同**（`ORG_GRAPH_ERROR`），只有 message 不同（V8 文案不是契约，golden 折成 `<internal>`） | 按 **#166** 的既定口径处理：**照抄行为、不预先校验**。让 `ClassCastException` 一样冒到 `GlobalExceptionHandler`，不加「非对象就回 400」这类自作聪明的守卫——那会造成两侧状态码分叉 |
| 176 | **`ExtractProgressRegistry.key()` 的数字归一是防御性的**：JS 的 Map 键用 `SameValueZero`，`set(123)` 与 `set(123.0)` 是**同一个 Number**；Jackson 的 `IntNode(123)` / `LongNode(123)` / `DoubleNode(123.0)` **互不相等** | golden 的 D/E 两段只用到**字符串** jobId（HTTP 查询参数天然是字符串），所以这条归一在 golden 里**没有承重** | 归一保留（`JsonNode` 是数字节点时折成 `DoubleNode`），并由**非 golden 用例** `numericJobIdsAreTheSameMapKey` 钉住（`set(123)` 后 `get(123.0)` 能查到、`get("123")` 查不到）。这是全套 golden 里少数几条「golden 照不到、必须另写自检」的地方之一——**登记出来是为了下次有人删它时知道删掉的是哪条契约** |

> #172 / #173 是 **#153 → #163 → #168 邻域**那条主线的延续：**JS 有而 Java 没有的状态**。
> 这一批的新东西是「同一条 `undefined` 语义在**两个方向**上都要复现」——
> #172 是「键在而值不在」（序列化看不见、`Object.keys` 看得见），
> #173 是「赋 `undefined` 等于删键」（`Object.assign` 的既有语义，`putUnlessUndefined` 只覆盖了一半）。
> 两处都**不**在 Java 侧「修好」，而是照抄 + 双轨比对 + 把剔除表本身变成断言。
>
> #174 与 §3.18 那条「`^…$` 与 `\A…\z` 在 `Matcher.matches()` 下等价」的**绿**是一对镜像：
> **同一个正则差异，在 `matches()` 下等价、在 `find()` 下不等价**。
> 判据是「先看用哪个匹配方法，再决定 `$` 能不能用」，不能凭上一次的结论类推。
>
> 本轮**没有 Node 侧真实缺陷**（对比 #152 / #162）。有一条流程性教训记在 §3.20 末尾：
> 反向验证跑绿时先怀疑**夹具退化**——这是第三次撞上（§3.18 的排序口径、§3.19 的两处
> `putUnlessUndefined`、本轮的四处路径未激活）。

### 7.16 Phase 3 批次 3D-1b（源模型构建 `fromRows` / `fromPathRows` / `validate` / `normalize` + 路径前缀建树）

| # | 问题 | 影响 | 修法 |
| --- | --- | --- | --- |
| 177 | **`JsonValues.jsText` 用了 `String.trim()` 而不是 `jsTrim()`**；连带 `SourceModel.text` 原先走 `JsonValues.asText(v).trim()` | JS 的 `String(v).trim()` 剥的是 ECMA-262 的 WhiteSpace + LineTerminator（含 `U+00A0` / `U+2028` / `U+2029` / `U+FEFF` / `U+3000`），而 `String.trim()` 只吃 `<= U+0020`；`String({})` 是 `"[object Object]"`、`String([1,2])` 是 `"1,2"`，而 `asText` 对对象 / 数组一律返回 `""` ⇒ 脏数据（功能ID 尾部带 BOM、单元格是对象）在两侧走出**不同的 `rowStatus`**、并让 `generatedFuncId` / `document_id` 的哈希分叉 | `jsText` 改走 `jsTrim(jsString(v))`；`SourceModel.text` 改走 `jsText`。golden 用 `fromRows.cellObjectBecomesObjectObject` / `normalize.headersCoercedAndFiltered` / `fromRows.rowStatusIdWithNelTerminator` 三例钉住。**这是移植期潜在缺陷的主动修复**：全量 1315 例零回归（既有 golden 从未用过宽空白与对象单元格）。与 **#148** 是同一条口径的两个站点 |
| 178 | **`normalize` 的 `derived` 键序**：Node 是 `Object.assign({sceneType:{},relationMeta:{},capabilityMeta:{}}, src)`——**目标已有的三个键留在原位**、源里多出来的键**追加到末尾**；Java 原先写成「先深拷贝源、再补缺失的默认键」 | `derived:{sceneType:{…},extra:1}` 归一后 Node 是 `sceneType,relationMeta,capabilityMeta,extra`，Java 是 `sceneType,extra,relationMeta,capabilityMeta` ⇒ 草稿文件字节不同，`derived` 里的自定义键（`enhance-proposals` 会往里写 `relationMeta`）位置漂移 | 改成三步照抄 `Object.assign` 语义：先铺三个默认键、再用源字段覆盖（**`set` 不改位置**）、最后就地把非对象值重置成 `{}`。golden `normalize.derivedUnknownKeyAppended` / `derivedDefaultsKeepTheirSlots` / `fromRows.derivedPassthrough` 三例钉住 |
| 179 | **`normalize` 的 `pending` 口径**：Node **不给已存在的 pending 补 `schema` / `batchId`**（只在假值时回落成三键字面量），且 `typeof [] === 'object'` + `[]` 为真值 ⇒ **数组整体透传**（随后那行 `pending.items = []` 挂的是数组上的命名属性，`JSON.stringify` 直接忽略）；Java 原先无条件补两个键、且把数组当假值。`pendingDigest` 的回落判定同样写成了 `isObject` 而不是 JS 的 `\|\|` 真值 | `pendingDigest = sha256(stableStringify(pending))` 跟着变 ⇒ **草稿源模型落盘再 normalize 时摘要分叉**，而 `review-apply` 用 `canonicalDigest` / `pendingDigest` 判 `sourceChanged` ⇒ 会把**已应用**的审核项重跑一遍冲突检测（用户看到「明明应用过了又说源变了」）。⚠ 这条**不在任何已交付端点的路径上**，是被「给 `normalize` 本体补一段 golden」照出来的 | `normalizePending` 只在 pending 为假值时回落三键字面量；对象只补非数组的 `items`；数组原样返回。`pendingDigest` 的回落判定同步改成 JS `\|\|` 的真值口径（数组也算「有 pending」），且**回落字面量没有 `batchId`**（与 `normalize` 那个三键回落不同）。golden **新增 E 段 28 例**专门钉这条——A/B/C/D 四段都传不到 pending（见 §3.21） |
| 180 | **`SourceModel.defaultColumns()` 返回 `Map.copyOf(...)`**，而它的 javadoc 与 `COLUMN_KEYS` 都承诺「顺序即 COLUMN_KEYS」 | `Map.copyOf` 的迭代顺序**未定义**（JDK 内部加了随机盐）⇒ 任何按它铺键的调用方（导出 Excel 的表头、`ApplyGolden` 的列映射夹具）都会拿到**每次 JVM 启动都可能不同**的键序。属于「偶发 flake」的温床 | 改成 `Collections.unmodifiableMap(new LinkedHashMap<>(DEFAULT_COLUMNS))`。golden 的 `defaultColumns` 全局量按 COLUMN_KEYS 顺序**逐字**比 |
| 181 | **`fromPathRows` 合成行的 `rowNumber` 恒为 2**：Node 传的是 `normalizeRow({rowNumber:null,…}, 0)`，而 `Number.isFinite(null)` 是 false ⇒ 回落 `index + 2 = 2`。**不是 `null`、也不是每个合成节点各自递增** | 写成 `null` 会让合成节点在源表里对不上行号（前端按 `rowNumber` 定位高亮），写成递增会让两个版本的**行内容哈希**分叉（`canonicalDigest` 吃 `rows`） | 照抄 `normalizeRow(input, 0)`；golden `fromPathRows.synthesizedRowNumberIsTwo` + `SourceModelFromPathRowsTest.synthesizesIntermediateNodes` 的 `containsOnly(2)` 双向钉住。**同一条里的死分支**（`else if (record.funcId && ID_FORMAT.test(…) && !usedIds[…])`）**照抄不删**并登记为**等价变异**：`rowStatus !== 'valid'` 且 ID 合法 ⇒ 只可能是 `usedIds[rawId]` 已为真 ⇒ `!usedIds[…]` 恒假（`deadBranchIsUnreachable` 钉住它的可观察后果：两行同一个合法 ID ⇒ 一个保留、一个换成 `__sm_` 生成 ID） |
| 182 | **路径树的 `relations.unresolved` / `ambiguous` 恒为 0**：路径兜底解析是「整串 segments **精确**匹配 `nodeByPath`」，不像 ID 树那样自根逐段下走 ⇒ 既没有「解析不到」也没有「匹配到多个」两种出口；`addPathRelation` 里那个 `target == null` 分支因此**不可达**（两个调用方都已把 null 过滤掉了） | 键仍必须在——`relations` 的**六键形状是契约**（前端与质检按名读值）。反过来，把兜底「顺手优化」成逐段下走会**凭空多出边**：`甲>不存在` 的首段 `甲` 是个真节点，于是多一条指向 `甲` 的 `same_as` | 照抄分支不删（并写明不可达的理由）；`PathTreeMapperTest.relationsShapeIsInvariant` **扫全部 74 例**断言六键键序 + 两个恒零键；`relationPathFallbackRequiresExactMatch` 钉住「不退回首段」。删掉不可达分支是**等价变异**（已实测绿） |
| 183 | **`Object.keys` 与 `value[key]` 对字符串取下标**：`Object.keys('abc')` 是 `['0','1','2']`、`'abc'['1']` 是 `'b'`；且键必须是**规范数组下标**（`^(?:0\|[1-9][0-9]*)$`，**≤9 位**）才取得到 | `resolveHeaders`（`headers` 缺省时取 `Object.keys(rows[0] \|\| {})`）、`rawCopy`、`readCell` 三处都会遇到「行是字符串」的脏数据。9 位上限**不是学究细节**：`'9999999999'` 超出 int32，把上限放宽到 10 就会在 `Integer.parseInt` 上抛 `NumberFormatException`（Node 只是得到 `undefined`）⇒ 两侧一个 500 一个正常返回 | `objectKeysOf` / `jsProperty` / `canonicalIndex` 三件套照抄 JS 口径；golden `fromRows.rowScalar` + `rowScalarWithHugeIndexColumn` 两例钉住。**与 §3.20 的 `remaining[j]` 是同一条口径的两个站点** |
| 184 | **`ID_FORMAT.matcher(x).matches()` 不能换成 `.find()`**：Java 默认模式下 `$` 还认「**末尾的最后一个行终止符之前**」，行终止符集含 `U+0085`(NEL) / `U+2028` / `U+2029`；而 JS 的 `$`（无 `m` 标志）只认字符串末尾 | `'ABC\u0085'` 两侧 trim 都不吃 U+0085（JS 不认它是空白，`jsTrim` 的集合里也没有）⇒ Node 判**非法**、Java 的 `matches()` 也判非法，但 `find()` 会判**合法** ⇒ 该行从 `invalid_id` 变成 `valid`，一路影响 `validate` 的报错、去重索引与投影出的节点身份 | 全库统一 `matches()`；golden `fromRows.rowStatusIdWithNelTerminator` 同时钉住 `U+0085`（不剥 ⇒ 非法）与 `U+2028`（JS 的 trim **剥掉** ⇒ 合法），后者还顺带钉住 #177 的 `jsTrim`。**与 #174 是同一对镜像的另一半**：#174 是「`find()` 下 `$` 不等价 ⇒ 写 `\z`」，本条是「`matches()` 下 `$` 也会因为 NEL 而不等价 ⇒ 别换成 `find()`」 |
| 185 | **`asset_id` / `importedAt` 的原值透传**（#168 家族的新站点）+ **`template_ref` 的 `setUnlessMissing`**：Node 是 `(template && template.template_id) \|\| 'path-tree'` 与 `opts.importedAt \|\| new Date().toISOString()`，**都不做 `String()` 归一**；`template_ref` 在「模板存在但缺 id/version」时是 `{}`（值为 `undefined` 的键被 `JSON.stringify` 丢掉）而**不是** `null` | 模板的 `template_id` 是数字时 `asset_id` 就是数字（写成字符串会让部署侧按 `asset_id` 找资产的口径分叉）；把 `template_ref` 写成 `null`、或补上值为 `null` 的键，会让下游「模板引用缺失」与「模板引用为空」两种判定混成一件事 | `document.set("asset_id", templateId.deepCopy())` / `sourceFile.set("importedAt", importedAt.deepCopy())` 原值透传；`setUnlessMissing` 只在节点非 `MissingNode` 时写键。golden 四例钉住：`pathTree.assetIdFromTemplate` / `templateRefKeysFromTemplateEvenWhenMissing` / `fromRows.importedAtExplicit` / `normalize.sourceFileImportedAtExplicit`，其中两例走**不归一时钟**的 `assertCaseRaw`（逐字全比） |

> **#177–#180 是同一类问题的四个站点：「Java 的默认写法看起来对、但比 JS 少一层语义」**——
> `String.trim()` vs JS 的 trim 集（#177）、`Map` 的迭代序 vs `Object.assign` 的落键序（#178、#180）、
> `isObject` vs JS 的真值判定（#179）。四条**都不抛异常、只产出错误结果**，
> 而且**三条是在给已有函数补 golden 时才照出来的**（不是新写的代码）：
> `normalize` / `defaultColumns` / `jsText` 在批次 2B 就落地了，跑了 900 多个用例都没红——
> 因为既有 golden 的输入**恰好都不激活**那几条分支。这正是 §1 那句
> 「**编译通过不等于行为对**、对拍全绿也不等于行为对」的又一例：**绿只证明「已覆盖的输入」对**。
>
> **#179 是本轮最有价值的一条**：它不在任何已交付端点的路径上（`fromRows` / `fromPathRows`
> 都不传 pending），是**因为给 `normalize` 本体单开了一段 golden（E 段）才发现的**。
> 教训是「**被间接调用的公共函数也要有自己的对拍段**」——`normalize` 被 24 处调用，
> 但它的 `pending` 分支在 3D-1b 之前**一次都没被 golden 照到**。
>
> **#181 / #182 是「照抄死代码」的两条判据**：Node 侧不可达的分支（#181 的 `else if`、
> #182 的 `target == null`）**一律照抄 + 注释写明不可达的理由 + 登记为等价变异**，
> 不删。理由与 #166 一致：删掉它就无法证明「两侧是同一段逻辑」，
> 而等价变异的实测绿恰恰**是**这个证明（删掉后测试仍然全绿 ⇒ 它真的不影响可观察行为）。
>
> 本轮**没有 Node 侧真实缺陷**（对比 #152 / #162）。流程性教训记在 §3.21 末尾：
> 反向验证跑绿时先怀疑**夹具 / golden 缺例**——这是**第四次**撞上（§3.18 的排序口径、
> §3.19 的两处 `putUnlessUndefined`、§3.20 的四处路径未激活、本轮的**五处输入未激活**），
> 且本轮首次出现「**用例名与内容不符**」的批量失效（§3.21 那张 9 例的表）：
> 段大小守卫与覆盖守卫都抓不到它，只有「每条用例都做一次反向验证」能抓到。

### 7.17 Phase 3 批次 3D-2a（`GraphExtractor` 确定性内核 23 个方法 + 254 例 golden）

| # | 问题 | 影响 | 修法 |
| --- | --- | --- | --- |
| 186 | **`_resolveEntities` 的 `if (e.name.length > existE.name)`**：左边是**数字**、右边是**字符串** ⇒ JS 把右边 `ToNumber` 成 `NaN` ⇒ 比较**恒为假** | 紧挨着它的注释「保留更长的名称作为规范名（更具体）」**从没生效过**：模糊合并（去后缀基名相同）的规范名恒为**既有实体**的名。唯一能让它为真的形状是既有实体的原始名恰好是**纯数字串**（`'0004'` → `4`），此时比的是「新名长度 > 4」 | 照抄成恒假分支（**不删**，理由同 #181 / #182）。golden 用 `resolve.fuzzyMergeKeepsShorterExistingName`（新名更长也**不**改）与 `resolve.numericExistingNameEnablesLengthCompare`（既有名 `'0004'` ⇒ 分支**真能**触发）把**两个方向**都钉住 |
| 187 | **普通对象字面量的原型链**：Node 侧 18 张索引表都是 `var x = {}`，且**大量位置直接 `x[key]` 读**（无 `hasOwnProperty` 守卫）⇒ 名字归一成 `toString` / `constructor` / `valueOf` 这类 `Object.prototype` 上的 **12 个键**时，读到的是**继承来的函数** | 那个函数是**真值**（`!typeByName[norm]` 为假 ⇒ 不登记）又**永不等于任何字符串**（`source_types.indexOf(fn) === -1`）⇒ Node 把这条边当**非法组合丢弃**；Java 的 `HashMap` 没有原型链、读到 `null` ⇒ **原样保留**。**方向是「Java 更宽松」** | **不模拟原型链**：抽取对象是中文菜单功能名，归一后撞上这 12 个 ASCII 标识符的概率为零，而模拟要在 18 张表上逐处加分支，收益与风险不成比例（口径同 #176：golden 照不到 ⇒ 写进类注释、不另做自检）。⚠ 唯一**有**守卫的是 `_matchType` 的精确命中（`Object.prototype.hasOwnProperty.call`），golden `nameNorm.matchTypePrototypeKeyNotOwn`（`raw: 'toString'` ⇒ `null`）把这条守卫钉住 |
| 188 | **`confidence` 的 NaN 会一路走到落盘**：`Math.min(1, Math.max(0, e.confidence \|\| 0.7))` 遇到 `'abc'` 时 `\|\|` 取到 `'abc'`（真值）⇒ `Math.max(0,'abc')` 是 **NaN** ⇒ `Math.min(1,NaN)` 还是 NaN | `JSON.stringify(NaN)` 写成 **`null`** ⇒ golden 里那个字段是 `"confidence": null`；而 Jackson 的 `Json.write` 会写成 `"NaN"` ⇒ **比对必须走 `Json.stringify`**（夹具 `expected()` 用 `Json.stringify` 重算期望串，`Json.write` 一律不用）。落到文档里也真会出现 `"confidence": null`，下游按数字读会拿到 `null` | 照抄 NaN 语义（`jsNum` 返回 `Double.NaN`、`clamp01` **不吞** NaN），序列化侧由 `Json.stringify` 写 `null`。golden `coerce.entityConfidenceNaNBecomesNull` 钉住。**与 #164 / #170 是同一条口径的第三个站点**（JS 的数字折叠 vs Jackson 的保真） |
| 189 | **两套关系去重键序**：`_detectAndResolveConflicts` 是 `src::tgt::type`（全小写），`_discoverCrossChunkRelations` 是 `src::type::tgt` | 「同一对端点、不同关系类型」时两者的**键**不同 ⇒ 与 3D-2b 的跨块补抽去重**互不认账**（一边补的边另一边可能再补一次）。统一成一套会让跨块补抽的去重范围**悄悄变大**（少补边） | 两套都照抄、**不统一**，类注释与方法 javadoc 各写明一次。⚠ 单看 `detectAndResolveConflicts` 这一段，键序换位是**等价变异**（`E4` 实测绿：碰撞集同构）；能分辨两套口径的只有 3D-2b 的 `_discoverCrossChunkRelations`。golden `resolve.conflictRelationDedupKeyTypeSwapped` 钉住「键序换位在本段不可观察」这条性质本身 |
| 190 | **`allowHasChild` 的门槛**：Node 写 `!hcDef.source_types \|\| !hcDef.source_types.length` ⇒ `source_types` **不是数组**时 `.length` 是 `undefined` ⇒ 同样走「放行」支路 | Java 的 `jsLength` 对非字符串 / 非数组返回 **NaN**，而 `NaN == 0` 为假 ⇒ 若照字面写 `length == 0`，非数组会走到**检查**支路（Node 是放行）⇒ 补边被无理由拦掉 | 写成 `!(jsLength(x) > 0d)` 才能把 NaN 归到「放行」那一侧。golden `orphans.noHasChildInSchemaNoOp`（`relationTypes: '@schema:none'`）与 `endpoints.noConstraintDeclarationPassesThrough`（模板里没有那个 `type` ⇒ 原样透传）钉住 |
| 191 | **`_repairMojibakeNames` ① 的 `menu.split('>')` 不做 `filter(Boolean)`**（本类其它三处切法都滤空段） | `'手机银行>'` 的末段是**空串** ⇒ `tail` 为假 ⇒ 落到 ② 的通配匹配；若「顺手统一」加上 `filter(Boolean)`，末段就变成 `'手机银行'` ⇒ ① 直接命中，**两条恢复路径的优先级翻转**（产物不同、日志也不同） | 保留第四种切法 `splitGt`（**不滤空**），javadoc 写明与其它三处的差别。golden `rename.mojibakeMenuTailAlsoMojibakeKept`（尾段本身也是乱码 ⇒ 不修）与 `mojibakeRepairedFromMenuTail` 钉住 |
| 192 | **`pathRe` 的尾部是先行断言** `(?=[\n,])`：路径后面必须紧跟换行或逗号才算命中，且 `{1,20}` / `{1,7}` 限死「每段 ≤20 字符、最多 8 段」 | **最后一行若无尾换行则整条路径不参与索引**——`_fillFieldsFromPaths` / `_attachOrphansFromPaths` / `_dropRedundantAncestorEdges` 三处共用这条正则。这是本轮 **20 处 golden 空测里最隐蔽的一处**：`fillDeepestAncestorChainWins` 原本把最深那条路径放在**末行**⇒ 它压根没进索引，用例名与内容相反 | 照抄（Java 侧同样用先行断言 + 同一组量词）；生成器给所有 CSV 语料**补尾行**。golden `fields.fillLastLineWithoutTrailingNewlineNotMatched`（末行不命中 ⇒ 次深那条胜出）与 `fields.fillPathNeedsTrailingBoundary` 正面钉住这条 |
| 193 | ```` ```json ```` **围栏正则里的 `\s*` 用 Java 的窄集是等价的** | 紧跟其后的 `group(1)` 一定会被 `jsTrim` 一次，而 `jsTrim` 的字符集**就是** JS 的 `\s` ⇒ 少剥的那几个宽空白字符会在 trim 时被剥掉，两侧产物相同 | 登记为**等价变异**（反向验证 `EQ3` 实测绿），golden `parse.fencedNbspAfterTag` 钉住这条等价性；与 `GraphQualityTools.FENCED_JSON` 保持**同一写法**，避免同一条 Node 正则在 Java 侧有两副面孔（#148 的同源纪律） |
| 194 | **`_attachOrphansFromPaths` 的 `entity !== rootEntity` 是一道死守卫**（反向验证 `X2` 实测绿） | 去掉它产物**完全不变**：`rootEntity` 只在 `type == "ROOT"` 的实体里选，而同一分支上已经有 `!"ROOT".equals(orEmpty(entity.get("type")))` ⇒ 走到这一行的 `entity` **必然不是** `rootEntity` | **照抄**（不删，理由同 #181 / #182），并**登记为等价变异** `X2`。⚠ 这类「Node 写了但恒真/恒假的守卫」只能靠反向验证识别：跑绿时先证明它等价，而不是先怀疑夹具 |
| 195 | **`_dropRedundantAncestorEdges` 的 `nodeByName` 取首个还是末个不可分辨**（反向验证 `X4` 实测绿） | `nodeByName` 的键**就是** `jsStr(entity.get("name"))`，而它唯一的读法是 `jsStr(parentNode.get("name"))`（`GraphExtractor.java:2250` / `:2259` / `:2262`）⇒ 「同名实体」在这张表里**名字必然相同**，`putIfAbsent` 与 `put` 产出同一个字符串 | 保持 Node 的 `putIfAbsent`（首个胜出），并**登记为等价变异** `X4`。⚠ 与 #194 同一判据：**等价性来自「只按键读值」**，一旦 3D-2b 之后有人改成读别的字段（如 `type` / `fields.menu`），这条等价性**立刻失效**——javadoc 已写明 |

> **#194 / #195 是本轮新增的「可证明等价」家族**（与 #181 / #182 同口径）：
> 反向验证跑绿时，**先尝试证明等价**（死守卫 / 只按键读值），证不出来才回去补夹具。
> 两条都写进了 `GraphExtractor` 的 javadoc，避免后人「顺手清理」。
>
> **#186 / #189 / #191 是同一类问题的三个站点：「Node 的写法看起来是 bug，但必须照抄」**——
> 数字与字符串比大小（#186）、两套去重键序（#189）、四处切分里有一处不滤空段（#191）。
> 三条都**不抛异常、只产出不同结果**，且都带着「看起来该修」的注释。判据与 #181 / #182 一致：
> **照抄 + 注释写明为什么不能修 + 登记为反向验证的一处变异**（修了就红）。
>
> **#187 是本轮唯一「明知不对齐、刻意不对齐」的一条**，方向是 **Java 更宽松**：
> Node 会因原型链上的 12 个键把边**丢弃**，Java 会**保留**。之所以敢这么做，
> 是因为触发它需要「实体名归一后恰好是 `toString` 这类 ASCII 标识符」，
> 而这个抽取器的输入域是中文菜单功能名。与 #176 同口径：**golden 照不到 ⇒ 写进类注释**。
>
> **#192 是本轮的流程性教训**：它是 20 处 golden 空测里唯一**由正则的断言形态**造成的一处
> （其余 19 处是「输入长度不够 / 门槛没跨过 / 并列没构造出来 / 同名同键的覆盖序没构造出来」）。
> 判据仍然是 §3.20 末尾那条纪律——**每条新用例都该能做一次反向验证**；
> 段大小守卫与覆盖守卫都抓不到「用例名与内容不符」（这是**第五次**撞上，见 §3.22）。

### 7.18 Phase 3 批次 3D-2b（`GraphExtractor` 的 7 个出网方法 + K–R 八段 127 例 golden）

| # | 问题 | 影响 | 修法 |
| --- | --- | --- | --- |
| 196 | **gleaning 合并时「已有边」那侧的 `jsStr(...)` 与 `orEmpty(...)` 等价**（反向验证 `M4` 实测绿） | 进入这个合并的 `allRelations` **全部**来自 `_coerceRelation`（`tools/graph-extractor.js:537`），它产出的三个端点恒为 JS 字符串：`source: (r.source\|\|'').trim()`、`type: _matchType(...)` 返回的**表键**、`target: (r.target\|\|'').trim()`。对任何字符串 `s` 都有 `String(s) === (s \|\| '')`（含 `s === ''` 时两边都是 `''`）⇒ 两种写法产出的去重 key **逐字相同** | 登记为**可证明等价变异**，golden `parse` / `pipeline` 两段都不需要补例。⚠ 但这是一条**潜在**分叉：若哪天有非 `_coerceRelation` 的产物混进 `allRelations`（例如宿主自己注入边），它就会显现 ⇒ 判据写进 `GraphExtractor` 的类注释，与 #194 / #195 同口径 |
| 197 | **`_discoverCrossChunkRelations` 的 `r.source !== r.target` 自环守卫是死守卫**（反向验证 `P7` 实测绿） | 上游 `_parseExtractionResult` 在**正常解析**（`tools/graph-extractor.js:492`）与**截断抢救**（`:500`）两条路径上都已 `filter(r => r && r.source.length > 1 && r.target.length > 1 && r.source !== r.target)` ⇒ 自环**到不了**跨块发现这一步 | 登记为**等价变异**（与 #194 `entity != rootEntity` / #195 `nodeByName` 首末不可分辨同类）。**已实测**：给 `_parseExtractionResult` 喂一条 `甲功能 related_to 甲功能` 得到 `{"entities":[],"relations":[],"discardedTypeItems":0}` ⇒ ⚠ 自环**不计入** `discardedTypeItems`（它只统计 type 不匹配），这条口径本身已由 `parse` 段钉住 |
| 198 | **`parentNorms` 的「首见优先」与「末个覆盖」不可分辨**（反向验证 `Q12` 实测绿） | `parentNorms[pNorm]` 只被两处消费：真值门禁 `if (pNorm && parentNorms[pNorm])` 与 `var pType = parentNorms[pNorm]` 后喂给 `allowHasChild(pType, oType)`。它的值恒是某个 `parents` 成员的 `type`，即 ∈ `parentTypes`。①`hcDef.source_types` 非空 ⇒ `parentTypes = source_types 去 ROOT ⊆ source_types` ⇒ `source_types.indexOf(pType) >= 0` **恒成立**；②回落到 `['CATEGORY','DOMAIN']` 只发生在 `source_types` 缺失/为空（⇒ `allowHasChild` 第一行就 `return true`）或恰为 `['ROOT']`（⇒ 任何 pType 都 `indexOf === -1`，两种写法**都拒**）。类型串恒非空 ⇒ 真值门禁也不受影响 | 登记为**等价变异**。Java 侧保留 `putIfAbsent`（首见优先），因为 `parents` 的遍历序在两侧都是插入序 ⇒ 保留哪个都不改变行为，但「首见」与 `_dropRedundantAncestorEdges` 的 `nodeByName`（#195）口径一致，读起来不歧义 |
| 199 | **对拍夹具的 `RecordingOffline` 压根不记 `ChatOptions` 的第三参 `topP`** | 把 `new OfflineChat.ChatOptions(MAX_TOKENS, TEMPERATURE, null, TIMEOUT_MILLIS)` 里的 `null` 改成 `0.9d`，**整个 golden 一字不变**（反向验证 `K10` 实测绿）。而这不是无关紧要的字段：Node 侧**压根不发** `top_p`，`OfflineChat` 只在 `topP != null` 时才落 `top_p` 键 ⇒ 传 `0.9` 会让内网信封**多出一个 Node 没有的字段**，网关可能因此改变采样行为，而**两侧产物完全相同**（信封不参与 golden 比对） | `GraphExtractorNetwork.RecordingOffline.chatContent` 改成**只在非 null 时追加** `topP` 键（`if (options.topP() != null) Json.putNumber(recorded, "topP", options.topP());`）。⚠ 这样改的关键是**既有 golden 字节不变**——缺省用例本来就没这个键，只有真传了 `topP` 的用例才多一个键 ⇒ 不需要重算 344 例。判据：**夹具的记录面必须覆盖被测方法的每一个出参**，「比对没红」不等于「记了」 |
| 200 | **`extractFromDocsResumable` 的 worker 池宽度是「不可观测量」**：并发度既不改调用序（两侧都是 doc 下标序）、也不改产物、也不改 `hooks`（FIFO executor 下完成序 == 提交序），而 Java 对拍注入的还是**单线程 FIFO executor**（`Runnable::run`） | 「`Number(opts.concurrency) \|\| 3` 的 0 分支」与「上限 `8 → 4`」两处变异（`O1` / `O2`）**双双跑绿**，而且**加多少功能用例都救不回来**。硬造真实并发时序必然 flaky（见 #143 的教训：并发夹具的确定性只能靠显式会合点，而这里根本没有会合点可对） | 把口径**从「行为对拍」降级成「源码表达式对拍」**：R 段（`concurrency` 25 例）用正则从 `tools/graph-extractor.js` **机械抽出**那两行表达式再 `new Function` eval，记下 `for (w = 0; w < concurrency; w++)` 真正起到的 **worker 数**（= `ceil` 之后的整数），与 Java 的 `clampConcurrency` 直接返回 `(int) Math.ceil(...)` 对齐；**正则不匹配就 `throw`** ⇒ Node 改了那两行，生成器立刻炸而不是悄悄产新 golden。golden 顶层落 `concurrencyExpr` / `gleaningExpr` 两个**纯字符串**，Java 侧 `assertExtractedExpressions()` 逐字对拍。与 `parity/tables.js` 机械抽取 SheetJS SSF 内建表同法 |
| 201 | **`cp -a` 保留 mtime ⇒ 还原源文件后 Maven 不重编，陈旧变异体假装 RED** | 变异 harness 在 `/tmp` 副本里跑，还原时用 `cp -a 主仓/src/. 副本/src/`。`cp -a` = `--preserve=all` **连 mtime 一起保**，而主仓那份 `.java` 的 mtime **早于**副本 `target/classes` 里那个变异体 class ⇒ Maven 的增量编译认为「class 比源码新」，**跳过重编**。实测：还原后 `GraphExtractor.java` 的 **md5 与主仓完全一致**，`GraphExtractor*Test` 却仍报 `Tests run: 83, Failures: 2`（还是变异那两处的失败），极易被误读成「夹具没修好」而反复改夹具 | 还原后必须 **`touch` 那个 `.java`**（或 `mvn clean`）。`touch` 后立刻 **82 例全绿**。⇒ 判据：**「md5 一致」只能证明源码已还原，不能证明 class 已还原**；变异 harness 的还原步骤要把「强制重编」当成还原的一部分，收尾复核也不能只看 md5 |

> **#196–#198 是三条可证明等价变异**（反向验证 72 处里剩下的 3 处 GREEN，判据逐条见上表），
> 与 #194 / #195 / `EQ1`–`EQ6` 同口径：**登记而不补例**。
>
> **#199–#201 是本轮的三条基础设施教训**，性质与前三条完全不同——它们照出来的都不是
> 「Node 语义没对齐」，而是**「对拍设施本身有盲区」**：#199 是夹具记录面漏了一个出参、
> #200 是有一类口径在行为面**根本不可观测**、#201 是构建系统的增量编译让**还原失效**。
> 三条合起来指向同一条纪律：**「反向验证跑绿」这个信号本身也需要被验证**——
> 先确认夹具真的记了、口径真的可观测、还原真的生效，再下「等价」的结论。
>
> ⚠ 另有四条**夹具陷阱**（`pathRe` 尾先行断言的复发 / 顶级段单独一行 CSV 会毁掉规则 0 /
> `_detectAndResolveConflicts` 会掩盖消解顺序差异 / 并发不可观测）写在 §3.22 的
> 「四条夹具陷阱」表里，不进台账——它们是**造用例时的操作要点**，不是产品语义缺陷。

### 7.19 Phase 3 批次 3D-3（`POST /extract` 路由本体 + F 段 96 例 golden）

| # | 问题 | 影响 | 修法 |
| --- | --- | --- | --- |
| 202 | **`Number(body.maxChunks) \|\| 10` 的假值回落是死代码**（反向验证 `M5` 实测绿） | Node 原文是 `Math.min(Math.max(Number(body.maxChunks) \|\| 10, 10), 80)`。`\|\| 10` 只在 `Number(x)` 为假值（`0` / `NaN` / `''` / `null` / `false`）时生效，而**这五种情况回落成 10 之后立刻被 `Math.max(…, 10)` 再兜一次**，结果恒为 10 ⇒ 删掉 `\|\| 10` 与保留它**逐字节等价**（`NaN` 那一支：`Math.max(NaN,10)` 是 `NaN`，但 `\|\|` 先把 `NaN` 拦掉了，所以两侧的**唯一**差别只在「保留时不会出 `NaN`」——而删掉才会出 `NaN`，故 Java 侧必须保留） | 登记为**可证明等价变异**，不补例。⚠ Java 侧**照抄保留** `\|\| 10`：它是「不出 `NaN`」的唯一保障，删掉就会让 `maxChunks` 变 `NaN` 并向下游 `chunkContent` 传播。判据与 #194 / #195 / #196–#198 同口径：**等价但必须保留，且保留的理由要写进注释** |
| 203 | **ID 直连与路径前缀两条通道「换序」不可分辨**（反向验证 `M16` 实测绿） | 把 `buildZeroModelTree(…, true)` 与 `buildZeroModelTree(…, false)` 两次调用的先后互换，96 例**一字不变**。原因是两个列检测器**互斥**：`detectPathTreeColumns` 见到父列（`ID_HEADERS` 里的那 19 张别名表命中）**一律返回 `null`**（`IdTreeMapper.java:216-218`），而 `detectIdTreeColumns` **要求**必须有父列（`:178-181`）⇒ 同一份表头**至多命中一个**检测器。**已实测**：`detectPathTreeColumns(ID_HEADERS) === null` 且 `detectIdTreeColumns(PATH_HEADERS) === null` | 登记为**可证明等价变异**，不补例。⚠ 但**次序仍是契约**：它是「两个检测器互斥」这条性质的**下游结论**，若哪天给 `PATH_HEADERS` 加一个与父列同名的别名，换序就会显现 ⇒ 判据写进 `ExtractService.buildZeroModelTree` 的方法注释，Java 侧**保持 Node 的原始次序**（ID 先、路径后） |
| 204 | **`stageSourceModel` 的失败日志文案在路由面不可观测**（反向验证 `M23` 实测绿） | 把 `"[org-graph] SourceModel 暂存失败（不阻塞建图）: "` 改成任意别的文案，96 例**一字不变**。原因是**这 96 例里没有一个能让 `stageSourceModel` 抛异常**——它内部只有 `SourceModel.fromRows` / `fromPathRows`、`writeStagedSourceModel` 与 `draftContentDigest` 三处可能抛，而从**路由侧**（请求体 + 夹具树）造不出这三种失败：源模型构建是纯函数（3D-1b 的 218 例已证明它对合法表头恒成功），写盘失败需要注入 I/O 故障，摘要失败需要非法文档 | 登记为**不可观测**（与 #200「并发度不可观测」同类，但更弱：#200 是**原理上**不可观测，本条是**从路由面**不可观测）。⚠ 处置**不同于 #200**：不降级成「源码表达式对拍」，而是**保留 Node 原文案**并在 `ExtractService.stageSourceModel` 的 Javadoc 里写明「整段包在 try 里、失败只记日志不阻塞建图」——这条**行为**（200 而不是 500）本身是**可观测的**，只是**文案**不可观测。若宿主要接自己的可观测体系，注入 `Consumer<String> logSink`（7 参测试构造的末位）即可逐字断言 |

> **#202 / #203 是两条可证明等价变异**，**#204 是一条不可观测量**——三处合起来是
> 3D-3 那 30 处反向验证里**剩下的全部 3 处 GREEN**，每处都逐条给出判据，
> **零真实盲区**（另外 4 处 GREEN 是缺用例，已补 5 例 golden 杀掉，见 §3.20 段 F 的反向验证表）。
>
> ⚠ 三条的共同点是**「不可分辨」的来源都在被测代码之外**：#202 在 `Math.max` 的兜底里、
> #203 在两个列检测器的互斥性里、#204 在「路由侧造不出 I/O 故障」这条夹具能力边界里。
> 这与 #199（夹具记录面漏出参）性质不同——**那一条是夹具的缺陷，这三条是变异选点的缺陷**。
> 判据因此也不同：#199 必须**改夹具**，这三条只需**登记 + 把保留理由写进注释**。
>
> **第七次「跑绿先怀疑夹具」的完整处置**：首轮 7 处 GREEN ⇒ 先按「夹具退化」查（补出 5 例、
> 杀掉 4 处），**剩下 3 处才去查变异选点**（证明等价 / 不可观测）。顺序不能反：
> 若一开始就假定「变异太弱」，那 4 处真实盲区会被当成等价变异登记掉。

### 7.20 Phase 3 批次 3E-1（`POST /api/graph-builder/tools/node-review` + 102 例 golden）

| # | 问题 | 影响 | 修法 |
| --- | --- | --- | --- |
| 205 | **`reviews` 数组里的 `null` 条目 / 回复正文是字面量 `null` ⇒ Node 侧响应永不写出、客户端挂起** | `handleNodeReview` 是 `async` 函数，但 `handleGraphBuilderToolsRequest` 调它时**既不 `await` 也不 `.catch`**（`routes/graph-builder-tools.js:287`）⇒ `rawReviews.forEach(rv => rv.field)` 在 `rv === null` 上抛的 TypeError、以及 `parsed === null` 时 `parsed.reviews` 抛的 TypeError，都变成一个**未处理的 rejected promise**，`res.end()` 永远不被调用 ⇒ 客户端只能等超时 | Java 侧**刻意宽松**：`NodeReview.propertyOf(null, key)` 返回 null ⇒ `null` 条目按「没有 `field`」被第一道门禁跳过、字面量 `null` 回复按「无发现」返回 **200 + 空 `items`**。⚠ **golden 刻意不覆盖这两条**——生成器驱动真路由，覆盖它们会让 `node` 进程**挂死**（`call()` 的 Promise 永不 resolve）。两条都写进 `NodeReview` 的类 Javadoc |
| 206 | **模板的 `node_types` / `edge_types` 是「真值但不是数组」时，Node 会 404 泄露 V8 内部文案** | `types.find(...)` 在字符串 / 数字上是 `not a function` ⇒ TypeError 被 `handleNodeReview` 外层那个 `try/catch` 接成 `404 {error:"types.find is not a function"}`（`e.statusCode \|\| 404`） | Java 折成**空串**（模板小节整个从 prompt 里消失、审核继续 200）。理由：这条只在有人**手改磁盘上的 template.json** 时才可达（注册通道的 `validateTemplateShape` 要求 `node_types` 是非空数组），而 Node 那边泄露的是 V8 的内部文案——逐字复刻它既不可能也没意义。`NodeReviewFieldLinesTest.nonArrayTypeListDegradesToEmptySpec` 把 Java 的选择钉住，免得后来的重构悄悄改成抛异常 |
| 207 | **响应头的 `Content-Type` 差一个空格** | Node 的 `sendJSON` 写死 `application/json; charset=utf-8`（分号后**有空格**），而 `MediaType.valueOf(...).toString()` 会规范化成 `application/json;charset=utf-8` ⇒ golden 的 `contentType` 断言面**每例都红** | 控制器改用 `.header(HttpHeaders.CONTENT_TYPE, "application/json; charset=utf-8")` 存**字面量**（Spring 对「已经给定的具体 Content-Type」不再覆写），于是逐字节一致。⚠ 两者按 RFC 9110 的 OWS 规则**语义等价**，本条不是行为差异，只是「既然能一字不差就一字不差」 |
| 208 | **`e.statusCode \|\| 404` 折成恒 404 不可分辨**（反向验证 `M39` 实测绿） | `resolve` 只在 `assetId` trim 后**非空**时才被调用，而 `AssetRegistryStore.resolve` 的 400 分支（`ASSET_REQUIRED`）要求「`assetId` 空白**且**注册表为空」⇒ 从路由侧造不出非 404 的状态码；注册表损坏时抛的是 `UncheckedIOException`（不是 `GraphBuilderException`），两侧都落 404 | 登记为**不可观测**（与 #204 同类）。⚠ Java 侧**照抄保留** `statusOf`：它是「资产解析抛 400 时原样透传」这条 Node 语义的唯一载体，删掉就会在宿主改了 `resolve` 之后静默分叉 |
| 209 | **`readRequest` 里把非数组的 `fieldKeys` 折成 `Json.arr()` 是冗余归一**（反向验证 `M49` 实测绿） | 它的**唯一**消费方 `NodeReview.fieldLines` 自己就写着 `isArray(fieldKeys) && size() > 0` 的门禁 ⇒ 传原值与传空数组走的是同一条回落分支，逐字节等价 | 登记为**可证明等价变异**，不补例。判据与 #194 / #195 / #202 同口径：**等价但保留**（`Request.fieldKeys()` 是 public record 访问器，宿主若自己消费它，「非数组 ⇒ 空数组」这条归一是它唯一能依赖的契约），保留理由写进 Javadoc |
| 210 | **`issueType` 的回落值不 trim 不可分辨**（反向验证 `M55` 实测绿） | `firstTrimmedWithDefault` 的回落值是编译期字面量 `NodeReviewText.ISSUE_TYPE_DEFAULT = "style"`，不含任何空白 ⇒ `jsTrim` 是恒等映射 | 登记为**可证明等价变异**。⚠ Java 侧**照抄保留** `jsTrim(fallback)`：Node 原文是 `String(rv.issueType \|\| rv.type \|\| 'style').trim()`——`.trim()` 作用在**整个 `\|\|` 链的结果**上，回落值也在它的作用域里；哪天 Node 把回落值改成带空白的文案，少这一次 trim 就会分叉 |

> **#205 / #206 / #207 是三条刻意登记的偏离**（前两条 Java 比 Node 宽松、第三条是格式对齐），
> **#208 是一条不可观测量**，**#209 / #210 是两条可证明等价变异**——六处合起来是
> 3E-1 那 57 处反向验证里**剩下的全部 3 处 GREEN** 加上三条「Node 侧行为无法逐字复刻」的处置，
> 每处都逐条给出判据，**零真实盲区**。
>
> ⚠ 六条的共同点是**「不可分辨 / 不可复刻」的来源都在被测代码之外**：#205 在 Node 的
> 「不 await 不 catch」里、#206 在 V8 的 TypeError 文案里、#207 在 Spring 的 header 规范化里、
> #208 在「路由侧造不出非 404」这条夹具能力边界里、#209 / #210 在下游门禁与编译期字面量里。
> 判据因此统一：**登记 + 把保留理由写进注释**，一条都不「顺手修好」。
>
> **第八次「跑绿先怀疑夹具」的完整处置**：首轮 3 处 GREEN ⇒ 先按「夹具退化」查
> （`M22c` 补出 1 例、转红），**剩下 2 处才去查变异选点**（证明等价），第 3 处判不可观测。
> 顺序不能反：若一开始就假定「变异太弱」，那处真实盲区会被当成等价变异登记掉。

### 7.21 Phase 3 批次 3E-2（SSE 流式审核 + 49 例 golden；台账 #297 起路径迁到 `/api/org-graph/audit-stream`、41 例）

| # | 问题 | 影响 | 修法 |
| --- | --- | --- | --- |
| 211 | **`GraphAudit.deterministicAudit` 对「真值但不是数组」的 `nodes` / `edges` 一律折成空表**（批次 3B-2 遗留的**潜在分叉**，被本批的 `edgesNotArrayStillAudits` 照出来） | Node 原文是 `var nodes = document.nodes \|\| []; nodes.forEach(...)`（`tools/graph-audit.js:141`）⇒ `edges:'nope'` 在 V8 里抛 `TypeError: edges.forEach is not a function`：`POST /audit` 变成 **500**、`audit-stream` 变成**只有 1 帧 `progress` 就断流**。Java 折成空表 ⇒ `/audit` 返回 **200 + 一份看起来正常的审查结果**、流式端点跑完 4 帧。**这是「静默成功」类分叉里最坏的一种**：调用方拿到的是「这份图没问题」，而 Node 拿到的是错误 | 新增 `GraphAudit.iterableOf(document, field)`：假值 → 空表（`\|\| []` 的兜底）、真值非数组 → **抛 `UnsupportedOperationException("<field>.forEach is not a function")`**、null 文档 → NPE（同 #104）。`deterministicAudit` 的前两行改用它。⚠ **与 `listOf` 刻意并存不合并**：`listOf`（非数组一律空表）服务的是 `needsPartitionedAudit` 那类只读 `.length` 的调用方——Node 那边 `'nope'.length === 4`，**不抛**。合并成「都抛」会给 `needsPartitionedAudit` 多出一条 Node 没有的失败路径，合并成「都折空表」就是本条缺陷。看门狗两条：`GraphAuditDeterministicTest.truthyNonArrayFieldsThrowOnlyInDeterministicAudit`（含 `nodes` 先于 `edges` 的次序）+ golden 的 `edgesNotArrayStillAudits`（**回归面已扫**：`graphaudit-golden.json` 的 `deterministic` / `contentIndex` / `partition` / `orchestrate` / `prompt` / `lines` / `preamble` 七段没有任何用例传真值非数组，24 处正则命中全是 `stats.nodes` 这类数字 ⇒ 全量 1438 例无回归） |
| 212 | **Java 不实现 `proxyBuilderAgent`**（刻意偏离） | Node 在 `routes/org-graph.js:2435` 先拦下 `POST …/audit-stream`，**其余** `builder-agent/**` 才在 `:2444` 代理给 Python 的 graph-builder-agent；代理失败给 **503** + `{"error":"builder_agent_unavailable","message":"图谱构建 Agent 服务不可用：<err>"}` + `application/json;charset=utf-8`（**无空格**）。Java 侧这条前缀落 `OrgGraphController` 的 `/**` 兜底 ⇒ **404** `ORG_GRAPH_ROUTE_NOT_FOUND` | 登记为偏离：Python 服务的反向代理**不属于移植范围**（`services/builder-agent/` 在「明确不移植」清单里），宿主网关本来就要直连它。golden 的 6 例 503 **两头都钉**——Node 侧钉状态码与 `error` 字段（`message` 擦成 `<proxy-error>`，DNS 文案不是契约），Java 侧钉「SSE 映射不匹配」+「兜底真的接住了（404 `ORG_GRAPH_ROUTE_NOT_FOUND`）」。⚠ **网关配置因此有一条硬约束**：`location ~ ^/api/org-graph/builder-agent/v1/sessions/[^/]+/audit-stream$` 必须排在 `location /api/org-graph/builder-agent/` **之前**（`02-api-contract.md` §6 的 D 组），把整个前缀直连 Python 会让 SSE 端点回到「404 ⇒ 前端永远显示服务不可用」的老 bug。⚠ **台账 #297 起本条整体失效**：对话建图与 `builder-agent/**` 透传一并移除，SSE 审核迁到 `POST /api/org-graph/audit-stream` ⇒ 上面那条网关硬约束、以及 golden 的 6 例 503 场景都**不再存在** |
| 213 | **`asset` 是纯空白串时两侧分叉**（反向验证第 25 条实测绿；**既有分叉**，与 `POST /audit` 同源，非本批引入） | Node 的 `resolveAsset` 只把 `undefined` / `null` / `''` 三种值回落默认资产，**不 trim** ⇒ `'   '` 原样进注册表严格查找 ⇒ **404 ⇒ 零帧**。Java 的 `AssetRegistryStore.resolve` 会 `assetId.trim().isEmpty()` ⇒ 回落 `defaultAssetId()` ⇒ **正常 4 帧**（审的是**默认资产**，不是调用方指定的那个） | 本轮**刻意不改**：改法只能是在共享的 `resolve` 上去掉 trim，而那会动到十几个端点的既有 golden（3B-1 / 3B-2 / 3C / 3D 全都走它）。改成**特征测试**守着：`AuditStreamEndpointTest.blankAssetStringDivergesFromNode` 断言 Java 当前是 4 帧、并对照 golden 的零帧用例，Javadoc 里写明「哪天有人顺手把 trim 去掉这条会红，届时应连带 `/audit` 一起对齐并更新本条」。⚠ 这是**已知分叉清单里唯一一条会让调用方拿到别的资产的结果**的条目，优先级高于其它 trim 类差异。**⇒ 本条已于 §7.22 收口**：共享的 `resolve` 去掉 `trim`，两侧现在都是 404，特征测试也升级成对齐看门狗 |
| 214 | **`onBatch` 门禁里的 `r.ok` 是冗余项**（反向验证第 15 条实测绿） | Node 的门禁是 `if (r.ok && r.findings.length)`。但两侧的批次结果构造都保证「`ok === false` ⇒ `findings` 是空数组」：Node `results[idx] = {findings: [], ok: false, error: lastError}`（`tools/graph-audit.js:1088`）、Java 的 `findings` 只在 `parsed != null` 时才被赋值且同时置 `settled = true`（`PartitionedAudit.auditOneBatch`）⇒ 去掉 `ok()` 与保留它**逐字节等价** | 登记为**可证明等价变异**（判据同 #194 / #209 / #210）。⚠ Java 侧**照抄保留** `event.ok() &&`：它是「失败批不推帧」这条语义的唯一显式载体，若哪天 `PartitionedAudit` 改成「失败批也带上部分解析结果」，少了这一项就会把半截发现推给前端。保留理由写进 `AuditStreamService` 的方法注释 |
| 215 | **`jsLength` 的「真值非数组 → `undefined`」支在流上不可观测** | Node 的 `done.summary` 用 `(doc.edges \|\| []).length`：`edges` 是字符串时给**码元数**、是对象时给 `undefined`（`JSON.stringify` 会把整个键**丢掉**）。Java 的 `jsLength` 照抄了这四支（返回 `null` ⇒ `doneEvent` 跳过该键），但**这一支永远走不到**：`edges` 是真值非数组时 `deterministicAudit` 先抛（#211），流在 `progress` 之后就断了 | 登记为**不可观测**（同 #204 / #208）。⚠ Java 侧**照抄保留**：`jsLength` 是包可见静态助手，`AuditStreamEndpointTest.jsLengthMirrorsJsLengthOperator` 直接对它四支逐个断言（含 `null` 那支），于是「照抄但不可观测」这件事有红灯守着，不会因为不可达就被后来的重构当成死代码删掉 |
| 216 | **有批次重试时，「已完成 N/M 批」计数帧相对 `findings` 的位置依赖真实计时**（对拍口径，不是实现偏离） | Node 的退避是 `setTimeout(1200 * (attempt + 1))` 宏任务 ⇒ 失败批会被其余批次**超车**（golden 里 `partitionedBatchTwoFails` 的完成序是 1、3、4、2）。Java 生产走 4 线程池，同样会被超车；但**对拍夹具注入的是同步执行器**（`Runnable::run`），完成序恒为 1、2、3、4 ⇒ 计数帧落点不同，逐帧原序比对必红 | 夹具改**两级比对**（见 §3.24）：先按原序逐字比；不过则要求 golden 的这一例**确有重试**（同一 `promptSha1` 出现两次以上，从 golden 数据算出来、不写死用例名），再把计数帧从两侧同时摘出来分别按原序比。判据：**生产里这个次序本来就不确定**（取决于各批模型时延），钉死它等于钉一个计时假象；而摘掉之后剩下的帧仍须逐字逐序相同，计数帧自身的字节也仍逐字钉住。⚠ 反向验证第 11 条（把解析失败的 `warning` 挪到 `merged` 之前）与第 16 条（起手 `progress` 的 `current`）**都是红的** ⇒ 两级比对没有削弱「帧序即契约」这件事 |

> **#211 是一条真实缺陷（已修）**，#212 是**一条刻意偏离**，#213 是**一条既有分叉**（本批第一次
> 给它上红灯，**已于 §7.22 收口**），#214 / #215 分别是**可证明等价**与**不可观测**，#216 是**一条对拍口径**。
> 六条合起来覆盖了 3E-2 那 35 处反向验证里**剩下的全部 2 处 GREEN**（#213 / #214），
> **零真实盲区**。
>
> ⚠ **本批最值得记住的是 #211 的形状**：它不是「Java 少实现了一条规则」，而是
> 「Java 把 Node 的**崩溃**折成了**成功**」。这类分叉在 golden 对拍里天然隐形——
> 因为**两侧都跑绿的用例压根不会去传畸形输入**，只有当另一个端点（这里是 `audit-stream`
> 的 `edges:'nope'`）把畸形输入带进同一个内核时才会暴露。推论：**共用内核每多一个调用方，
> 就该重跑一遍「畸形输入」这一维**，而不是只对新端点补用例。
>
> ⚠ 另一条方法论：**触发条件要先算清楚**。`partitionedBatchTwoFails` 首版用 `wide(1001)`，
> 而它只切出 **1 批** ⇒ 「第 2 批失败」不可达，用例跑绿但什么都没钉（与 #150 ④ 同类）。
> 段大小守卫与覆盖守卫都抓不到这种失效，只有「反向验证 + 先算批数」能抓到。

### 7.22 遗留收口（Phase 3 之后：#213 收口 + 三条新登记 #217–#219）

Phase 3 收尾之后专门跑了一轮「遗留清单」，把此前**登记但未修**的几条一并收口。
全量 `mvn -B -o test` **BUILD SUCCESS**：**149 类 / 1440 例**（core 109/1097 + server 40/343）。

| # | 问题 | 影响 | 修法 |
| --- | --- | --- | --- |
| 213（**收口**） | `AssetRegistryStore.resolve` 会 `trim`，Node 的 `resolveAsset` 不 trim | `asset:"   "` 在 Java 回落**默认资产**并返回其数据、在 Node 是 404（`audit-stream` 上是零帧）。这是已知分叉里唯一一条「调用方拿到**别的资产**的结果」的条目 | 共享的 `resolve` 去掉两处 `trim`：只有 `null` / `''` 回落 `defaultAssetId()`，其余**原样**进注册表严格查找，404 文案里也保留原样空白（`图谱资产不存在：  `，与 Node 的 `'图谱资产不存在：' + assetId` 逐字相同）。⚠ 与 Phase 1.5 的 `/assets/{id}/**`「全线改用严格解析」是同一口径的延伸。看门狗两条：`OrgGraphServiceAssetTest.resolveUnknownAssetFails`（新增纯空白 404 断言）+ `AuditStreamEndpointTest.blankAssetStringIsNotFoundLikeNode`（原 `blankAssetStringDivergesFromNode`，**从特征测试升级为对齐看门狗**：谁把 trim 加回去这条就红）。**回归面**：`/deploy-progress` 不走 `resolve`（Node 侧也是直接用原串），`/deploy-graph` 与其余十几个端点走它 ⇒ 全量 1440 例无回归 |
| 217 | **`JsonValues.isJsWhitespace` 比 ECMA-262 的空白集宽**：旧实现是 `Character.isWhitespace(c) \|\| Character.isSpaceChar(c) \|\| c == '\ufeff'`，而 `Character.isWhitespace` 额外把 `U+001C`–`U+001F`（FS/GS/RS/US）算成空白，JS **不算**；同一份语义在类里还有第二套实现（`jsTrim` 查 `JS_TRIM_SPACES` 表） | 两处**可观测**分叉：`parseInt("\u001c12", 10)` 在 V8 是 **NaN**、Java 得到 **12**（分页 `limit` 与各类数字查询参数因此走不同分支）；`Number("\u001c12")` 同理（NaN vs 12）。`trimmed` / `text` 另有一处**反向**分叉：它们走 `String.trim()`，会剥 C0 控制符而 JS 不剥 ⇒ `"\u0001"` 在 Node 是**真值**、Java 判成**空白** | 三处统一到**同一个字符集**：`isJsWhitespace` 改成查 `JS_TRIM_SPACES`（就是 `jsTrim` 用的那张表 = ECMA-262 的 WhiteSpace + LineTerminator），`trimmed` / `text` 改走 `jsTrim`，并**删掉重复的私有 `trimJsWhitespace`**（`parseNumericLiteral` 改用 `jsTrim`）⇒ 全类只剩一张空白表。看门狗两条：`JsonValuesTest.trimmedUsesJsTrimCharacterSet`（NBSP / LS / BOM / U+3000 剥，C0 与 U+200B **不**剥）+ `controlSeparatorsAreNotJsWhitespace`（`parseIntOr` 回落 fallback、`jsNumber` NaN；期望值先在 Node 上实跑确认过）。⚠ 判据同 #148 / #177：**宽空白集只能有一个来源**，两套实现并存迟早再次分叉 |
| 218 | **`QualitySemanticTest.promptCarriesExplicitIndex` 偶发 flake 的根因是数据竞争**，不是断言写松了 | `QualitySemantic.run` 按规则**并发**（`POOL.submit`，4 线程池），而这条用例的 LLM 回调把 prompt 收进 `HashMap`、system 收进 `ArrayList` ⇒ 池线程并发 `put` / `add` 偶发丢条目，`assertThat(prompts).hasSize(4)` 时不时红。跑绿时看不出任何异常，红的时候像「golden 漂了」，很容易误判成对拍问题去查生成器 | 收集容器换成线程安全的：`ConcurrentHashMap` + `Collections.synchronizedList(new ArrayList<>())`（断言发生在 `run` 返回之后、所有 future 已 join ⇒ 读侧不需要额外同步）。⚠ **方法论**：被测代码里有线程池，测试的收集容器就必须按并发写来选；这类 flake 与 golden 无关，**不要**用「重跑一次就绿了」掩盖 |
| 219 | **`golden.json`（Phase 1 那份）在本机不可复算** | `parity/dump-golden.js` 扫的是 `data/graphs/org/custom/` 下的**散装**文件（`org-graph-v*.json` / `org-graph-draft.json` / `*.source.json`），而现在资产都住在 per-asset 子目录里（`custom/ccb-intent/…`）⇒ 重跑得到 `documents=0 / sourceModels=0`（1311 字节），与已提交的 `documents=2 / sourceModels=2`（8493 字节）不同。**不是生成器坏了、也不是 Node 实现漂了**，是那份 golden 依赖宿主机 `data/` 的历史布局 | **不改 golden**（它是 Java 侧若干测试的事实来源，重算要连带改一批断言），改成**显式标注环境依赖**：`parity/verify-goldens.sh` 把它归进 `ENV_DEPENDENT`，默认跳过、`--with-env-dependent` 才校验（§3.25）。⚠ 推论：**读真实 `data/` 的生成器不适合进 CI 的漂移门禁**；要进就得先给它一个 `--work-dir` 沙箱（其余 26 个生成器都满足这条，含批次 V1a 新增的 `dump-vectorqa.js`） |
| 220 | **JDK 的 `Files.move(…, REPLACE_EXISTING)` 会把「空目录」目标先 `rmdir` 再 rename，Node 的 `renameSync` 抛 `EISDIR`**（批次 V1a 发现） | golden 用例 `atomic.writeJsonAtomicOntoDirectoryThrows` 原先把目标做成**空目录**：Node 侧 `writeJsonAtomic` 抛 `EISDIR`、tmp 留在原地；Java 侧却**成功**了（目标目录被替换成文件），于是 `threw:false` / `targetStillDirectory:false` 与 golden 逐字不符。根因是 JDK 在 `REPLACE_EXISTING` 下会替调用方清掉空目录目标，而 POSIX 的 `rename(2)` 不会 | **不改实现**（加一次 `isDirectory` 预检会给每次原子写多一个 syscall，还开一个 TOCTOU 窗口），改**用例**：目标目录里放一个文件（`keep`）⇒ 两侧都失败，并且顺带多钉一个 `sentinelIntact`（失败时目标里的东西分毫不动）。差异登记为**已知偏离**：真实数据卷上 `task.json` 变成目录只可能是被外部工具写坏，两种处置（Node 报错 / Java 自愈成文件）都不影响正确性。⚠ 顺带钉住的既有事实：**rename 失败时 tmp 留在原地**，两侧都不回滚（清理靠 TTL 整目录删除） |
| 221 | **V1a golden 生成器自身有 4 处缺陷，其中 3 处让用例退化成空断言**（跑绿但什么都没测） | ① `vectors.writeReadRoundtrip` 写成 `Array.from(back.data.data)`（`readVectors` 返回的 `data` 本身就是 `Float32Array`）⇒ 抛 `TypeError: undefined is not iterable`，**最要紧的一例**只记了个异常；② `atomic` 段两例调 `store.renameWithRetry`，而它**不在 `module.exports` 里** ⇒ golden 钉住的是 `store.renameWithRetry is not a function` 这句 TypeError；③ `ttl.pruneRemovesExpiredKeepsFreshSkipsBusy` 的目录名用 `name.length` 当十六进制尾巴（`'fresh'` → `00005`，只有 **5** 位）⇒ 过不了 `TASK_ID_RE`，`listTaskIds` 把三个目录全过滤掉，「删掉过期的、跳过 isBusy 的」退化成 `removedNames:[]`；④ `task.cloneTaskCopiesConfigAndResetsTtl` 在固定时钟 + 固定随机源下副本 ID 与原任务**撞车** ⇒ 副本目录原地盖掉原任务，`taskIdDiffers:false`、`originalListing` 其实是副本的 | 全部**修生成器 + 重算 golden**（md5 → `d4ac4377df6c7f7ed9c7a9ede8a30554`；⚠ 那轮文档里写的 `7bc22c1d…` 是**记错的**，V1b 复核时按实跑值订正，见 #223）：① 改 `Array.from(back.data, String)`，并让 `-0`/`NaN`/`Infinity` 在 `args` 与 `result` 里都走字符串；② 两例换成能从公开 API 观察到的原子写行为（jsonl 截断、rename 失败留 tmp），`renameWithRetry` 的口径改由机械抽取的 `renameRetrySource` + `renameAttemptsSource` 钉；③ 尾巴改成 6 位十六进制；④ 加 `withTickingRandom`（最后一个字节按调用次数异或）。**两条纪律**：ⓐ 生成器跑完要**逐条读 `throws`**——`name` 是 `TypeError` 且 message 含 `is not a function` / `is not iterable` 的一律当**生成器缺陷**，不是 Node 行为（这类条目会让 Java 侧「照着断言异常」而实际什么也没比）；ⓑ 凡是「期望值为空表 / 期望值与入参无关」的用例，先怀疑**夹具根本没走到那条分支**（第十次撞上「跑绿先怀疑夹具」，累计 61 → **63** 处） |

| 222 | **`JsonValues.jsString` 对 `\|x\| >= 1e21` 的数字给出 `"1.0E21"`，而 JS 的 `String(1e21)` 是 `"1e+21"`**（批次 V1b 发现） | `jsString` 的数字分支复用 `Json.numberText`，而后者只对「整值且 `\|x\| < 9e15`」做 JS 口径，其余一律 `Double.toString` ⇒ 大量级走科学计数法时两侧分叉。`Json.numberText` 的 Javadoc 早就写明「极端量级在**图文档**里不存在」，所以它在原语境下不算错；但 `texts.js` 的 `cellText` 是 `String(value)`，入参来自 **xlsx 单元格**，大数是可能的（15 位以上的编号被 Excel 存成数值就会到 `1e15` 量级，再往上就是 `1e21`） | **不改 `Json.numberText`**（它是 `Json.canonicalize` / 图文档摘要 / `GraphDigests` 的共同底座，改它要重验一大片既有 golden，收益不抵风险），改**调用点**：`VectorQaTexts.cellText` 对数值走 `JsNumbers.toString`（完整的 ECMA `Number::toString`，本来就是为 xlsx AOA 预字符串化写的）。golden `texts.splitCellNumberExponential` 钉住（反向验证第 3 条实测 RED）。⚠ 推论：**`JsonValues.jsString` 不要在「数字可能很大」的新场景里直接用**；要 JS 的 `String(number)` 就用 `JsNumbers.toString` |
| 223 | **V1a 交付有两处收尾缺陷：golden md5 记错 + `assertTotal()` 只定义未调用** | ① V1a 那轮在 README、`docs/00`、`docs/01`、`docs/03` §3.25/§3.26、`docs/05` §7.1/§9 共 **7 处**写下 golden md5 `7bc22c1d96d0f83ee0cbc3f2d998aea4`，而实跑复算值是 `d4ac4377df6c7f7ed9c7a9ede8a30554`（文件本身**逐字节可复算**，`verify-goldens.sh` 也是绿的 ⇒ 门禁没漏，纯粹是文档里的数字抄错）；② `VectorQaGolden.assertTotal()`（守 `caseCounts.total == 各段之和 == 夹具写死的 TOTAL`）**没有任何调用点**，六个对拍类的 `@AfterAll` 只跑 `assertSectionSize` + `assertSectionCovered` ⇒ `total` 这条守卫当时是空的：真有人往生成器里加一整段而忘了改夹具，段守卫会红（`CASE_COUNTS.get(section)` 返回 null），但**「总数对不上」这件事没人查** | ① md5 全部按实跑值订正（V1b 之后是 `3cd6046b225c2ba4be45d7b898238f6e`）；② `assertTotal()` 接进 `VectorQaIdsTest.nodeSourceExpressions`（它已经是「顶层不变量」那一类断言的家）。**两条纪律**：ⓐ 文档里的 md5 **必须是命令输出直接粘的**，不能凭记忆写——`verify-goldens.sh` 只保证「可复算」，不保证「文档里那个数字对」；ⓑ 夹具里**每个 public 守卫方法都要有调用点**，新加守卫时顺手 `grep` 一遍自己的方法名，「定义了没人调」等于没写（同类：#221 的 ⓑ「期望值为空表先怀疑夹具」） |
| 224 | **反向验证 24 处里有 4 处第一轮 GREEN，且没有一条是等价变异——全是语料盲区** | ① `splitLiteral` 换成 `String.split(Pattern.quote(…))`（丢尾部空段）全绿：`splitCell` 的产物在旧语料里只被 `extractTexts` 消费，而后者会把空串滤掉 ⇒ 尾部空段「有没有」在下游不可见，可 `splitCell` 是**公开导出**、`parts` 本身就是可观察产物；② `validateConfig` 的重复 ID 扫描挪出 `if (!errors.length)` 全绿：那一例把 `idColumn` 设成不存在的「编号」⇒ `headers.indexOf` 得 -1 ⇒ `row[-1]` 是 `undefined` ⇒ 每行 ID 都空 ⇒ 扫描即使跑了也扫不出东西，「跳过」与「不跳过」不可分辨；③ `buildPreview` 的 `libraryTexts` 从 `anyMatch` 改 `allMatch` 全绿：旧语料里每条文本的来源列要么全 `inLibrary` 要么只有一个来源；④ `uniqueTexts` 不再去重全绿：那张表 6 条文本本来就互不相同 | 补 **4 例**（`splitCellTrailingSeparatorKeepsEmptyPart` / `splitCellConsecutiveSeparatorsKeepEmptyParts` / `buildPreviewMixedFlagSources` / `uniqueTextsDedupesAcrossIds`）+ 改 1 例（`validateConfigSkipsDuplicateScanWhenErrorsExist` 的错误换成**不影响 `idColumn`** 的「名称列不在表头」），D 段 109 → **113** 例、全表 198 → **202** 例，四条全部转红 ⇒ **24/24 真 RED**。**判定法（新立）**：一处变异 GREEN 时，先问「**这个改动的可观察产物，在本批语料里到底有没有被记下来**」——分三种情形：ⓐ 产物**根本没进 golden**（如 ①，公开导出的中间值只被下游消费）⇒ 直接钉那个导出；ⓑ 产物进了 golden，但**这一例的入参让两支收敛到同一个值**（如 ②③④）⇒ 换/加入参把两支拉开；ⓒ 两支**可证明恒等**（如 #193 / #196）⇒ 才登记为等价变异并给判据。ⓐ 与 ⓑ 都属「跑绿先怀疑夹具」，累计 63 → **67** 处 |
| 225 | **`readCsv` 的语义几乎全在第三方依赖 `node_modules/xlsx/xlsx.js` 里，被测模块 `workbook.js` 只有三行**（批次 V2a 发现） | 既有 19 条机械抽取串抠的都是**被测模块**的源码（`store.js` / `texts.js`），因为「Node 一改实现，golden 变、Java 侧就红」这条早期信号只对被测模块有效。但 CSV 通道的口径（首字节分发 / `read_plaintext` / `parse_xlml` 的 opening 嗅探 / `guess_sep` / `finish_cell` 的 raw 短路与引号剥离与收尾条件）一条都不在 `workbook.js` 里 ⇒ **宿主升级 xlsx 依赖时，既有做法完全静默**：`workbook.js` 那三行一字未改，Java 侧的 577 行复刻却可能已经全错 | 新立**纪律 10**：对拍第三方依赖时，把依赖内部的关键函数**原文机械抽取进 golden**。C 段加了 **8 条** `*Source`，其中 **6 条来自 `node_modules/xlsx/xlsx.js`**（`guessSepSource` / `dsvRawCellSource` / `dsvQuoteStripSource` / `dsvTailCellSource` / `readPlaintextSource` / `xlmlSniffSource`），2 条来自 `workbook.js`（`workbookExportsSource` / `readCsvSource`），累计 **19** 条，由 `VectorQaGolden.assertSources()` 逐字比对。⚠ 抠依赖源码时**必须连缩进（xlsx.js 用 TAB）一起抠**：`compact()` 会归一空白，但「抠的是哪一行」要靠原文才认得出来（§3.28 那张表） |
| 226 | **`.csv` 里装 HTML 表格或 SocialCalc 存档时，Node 走 SheetJS 的旁路解析器成功返回、Java 侧明确拒绝**（已登记的行为分叉，批次 V2a） | SheetJS 的 `readSync` 首字节分发会把 `<table>…` 交给 `html_to_sheet`、把 `socialcalc:version:` 前缀交给 `eth_to_workbook`。这两条是**另外两个解析器**（HTML 表格解析 + SocialCalc 存档解析），V2a 没有移植，而 `.csv` 里装 HTML 属于病态输入 ⇒ Java 侧抛 `VectorQaTextFormatException`，`branch()` 报出 SheetJS 的分发名（`html` / `eth`）。真 xlsx 改名 `.csv`（`PK\x03\x04`）同理落 `zip` 分支 | golden **照实记 Node 的产物**（不记 Java 的），测试 `documentedDivergences()` **同时**断言两边（#69 同法）：① golden 里那一例确实是 Node 的成功产物（否则「Node 也拒绝」就不叫分叉）；② Java 抛、且 `branch()` 是那条旁路的名字——路由层要靠这个 label 决定回什么错，不能只靠「抛了」。⚠ HTML 那支的**两个出口必须分开**：找不到 `<table>` 时 Node **本来就抛**，文案逐字照抄（`Invalid HTML: could not find <table>`），因为 `assertThrows` 对 `name === 'Error'` 的域内错误是**比文案**的；找到表时才是「未移植」。**V2b 会把 `zip` / `cfb` 两支改成转交 POI 的 `WorkbookReader`**（那正是 Node 的实际行为），其余分支保持拒绝 |
| 227 | **JDK 的 `new String(bytes, UTF_8)` 与 Node 的 `Buffer#toString('utf8')` 在代理区上替换粒度不同**（批次 V2a 发现） | `readCsv` 的 Buffer 通道是 `buffer.toString('utf8')`，Node 走 **WHATWG「UTF-8 decode」**：畸形字节一律替换成 U+FFFD，且**不吞掉**后面本来合法的字节。JDK 的解码器在遇到代理区三字节序列 `ED A0 80` 时只给 **1** 个 U+FFFD（它把整段当「一个非法序列」），Node 给 **3** 个（逐字节重试）。已实测钉死（`/tmp/utf8probe/P.java`） | 新增 `core/text/JsUtf8`（123 行，WHATWG 逐字节状态机，含 `0xE0` / `0xED` / `0xF0` / `0xF4` 四个首字节的续字节上下界收紧），**不复用** `new String`。golden 的 `readCsvSurrogateSequenceBecomesThreeReplacements` / `readCsvOverlongSequenceBecomesTwoReplacements` / `readCsvTruncatedSequenceBecomesOneReplacement` / `readCsvInvalidByteBecomesReplacement` + Java-only 的 `jsUtf8MatchesNodeReplacementGranularity` 钉住（反向验证第 28、29 条实测 RED）。⚠ 推论：**凡是复刻 Node 的 `Buffer#toString('utf8')` 都要走 `JsUtf8`**；V2b 的 xlsx 通道同样适用（POI 读出来的字符串不经过这一步，但 sharedStrings 之外的二进制旁路会） |
| 228 | **V2a 反向验证 46 处里有 5 处第一轮 GREEN，且没有一条是等价变异——全是语料盲区**（同 #224） | ① `sniffWindow` 返回全串（不截断到 1024）全绿：那一例前 1024 字符里逗号/分号各 1（打平 ⇒ 权重选逗号），1024 之后又多**一个逗号**（⇒ 计数也是逗号赢），两支收敛；② `instr` 翻转去掉「格子首字符是引号」前置全绿：既有三例的引号都是**成对**的，翻转两次等于没翻转；③ `parse` 不再剥 BOM 全绿：debom 与「表头 trim 吃 U+FEFF」在**表头首格**上等价，两条路都把 BOM 抹掉；④ `firstEight` 不做 `& 0xFF`（符号扩展）全绿：既有双 BOM 那例是 `<a,`，opening 里 `>` 缺席 ⇒ 0xEF 分支转 `parse_xlml` 后照样落 PRN，与落 default 直接 PRN 同果；⑤ `Workbook.toJson` 无条件写 `sheets` 键全绿：Node 侧没有任何导出会产出「`sheets` 缺失的工作簿」再序列化它 ⇒ 产物**根本没进 golden**（ⓐ） | ①②③④ 属 ⓑ（入参让两支收敛）⇒ 补 **4 例** golden：`readCsvGuessSepLateSeparatorsDoNotVote`（窗口外的票换成**分号**）/ `readCsvOddQuoteNotAtCellStartDoesNotOpenQuote`（**落单**引号）/ `readCsvBomBeforeQuoteEnablesQuoting`（BOM 紧挨引号 ⇒ debom 决定「引号是不是字面量」）/ `readCsvDoubleBomThenAngleGoesXlml`（`<x>,` 让 0xEF 分支**拒收**）；⑤ 属 ⓐ ⇒ 补 Java-only 测试 `nullSheetsWorkbookOmitsKeyFromJson`（`toJson()` 是 C 段全部 `assertCase` 的唯一出口，这条口径一破整段对拍都跟着错）。`csv` 段 83 → **87** 例、全表 307 → **311** 例，五条全部转红 ⇒ **46/46 真 RED**。**判定法沿用 #224 的三分法**；ⓐ 与 ⓑ 都属「跑绿先怀疑夹具」，累计 67 → **72** 处。⚠ 本批的具体教训：**「两支是否收敛」要按产物算，不能按代码看**——③ 与 ④ 都是「两条不同的路径最后落到同一个 `prn()`」，读代码时很容易以为已经钉住了 |

| 229 | **`raw` 在 vector-qa 的两条通道里指的是「不同调用的不同参数」，而 V2a 交付时写下的「xlsx 走 SSF、csv 不走」这句判断把两边都弄反了**（批次 V2b 发现） | `workbook.js` 只有两个读入函数，各自给 `XLSX.read` 与 `sheet_to_json` 传**不同**的选项：`readCsv` 给 **`XLSX.read`** 传 `raw:true`（DSV 解析器在 `finish_cell` 的 `else if(o.raw)` 处短路 ⇒ 每格都是字符串），给 `sheet_to_json` 传 `raw:false`（**无事可做**，值已经是字符串）；`readWorkbook` **两个调用都不传** ⇒ `make_json_row` 第一行 `raw = o.raw \|\| !hasOwnProperty(o,"raw")` 求值为 **true** ⇒ 走 `row[hdr[C]] = v`（**原始值**）⇒ **SSF 同样不参与**。原估「xlsx 通道 `raw:false` 时才走 SSF、可复用 `core/text/SheetJsFormat`」是**错的**，若照此设计会白移植一整套格式化引擎、并把数字/日期/布尔**全部渲染成字符串**（与 Node 的产物完全相反） | 结论落三处：① `core/text/SheetJsFormat` 在 vector-qa 里**一处都不用**（`docs/05` §4.1 那一行与 §5 D2 第 3 条已订正）；② golden 抠原文 **`jsonRowRawPickSource`**（`make_json_row` 的 `raw` 取值那一行）当证据，依赖一改就红；③ B 段专设 4 例钉原始类型：`readWorkbookNumericKindsKeepsRawTypes`（数字是 JSON 数字）/ `readWorkbookDateSerialNotFormatted`（日期是**序列号** `45306.33…` 不是格式化串）/ `readWorkbookTextLikeCellsStayStrings`（`"007"` 仍是字符串、**不会**被当数字）/ `readWorkbookErrorCodeCells`。⚠ 另记一条**推论**：`readCsv` 的 `raw:true` 与 `readWorkbook` 的「不传」在 `sheet_to_json` 那一层**结果相同**（都取原始值），差别全在 `XLSX.read` 那一层——所以「两条通道的产物为什么不同」要往**解析器**里找，不是往 `sheet_to_json` 里找 |
| 230 | **`readWorkbook` 拿到「不是表格的字节」时会回落到别的解析器并成功返回，共 8 条；且它的首字节分发与 `readCsv` 是两套（一套看原始字节、一套看 `bstrify` 之后的字节）**（已登记的行为分叉，批次 V2b） | `readWorkbook` 是 `type:'buffer'` ⇒ `firstbyte` 的 `case 'buffer'` 返回**原始字节** `f[0..7]`；而 `readCsv` 是 `type:'string'` ⇒ 先 `bstrify`（非 ASCII 会重新按 UTF-8 编码）⇒ **`0xD0`(cfb) / `0xFF`(utf16) / `0x89`(png) 三支只在 `readWorkbook` 上可达**。这 8 条回落支分别是 DSV（csv / tsv / 带 BOM 的 csv / **pdf** / 空 Buffer → `prn`）、HTML 表格与 XLML（→ `xlml`）、UTF-16（→ `utf16`），Java 侧一律抛 `VectorQaTextFormatException`。⚠ 更要紧的是**回落支带 SheetJS 的类型猜测**（`"TRUE"` → `t:'b'`、数字串 → `t:'n'`）⇒ 同一份 CSV 字节经 `readWorkbook` 得到的数字**是数字**、经 `readCsv` 得到的**全是字符串**，两边**不能互推** | golden **照实记 Node 的产物**，测试**三条同时**断言（#226 / #69 同法）：`nonSpreadsheetBytesAreRejected`（Java 抛 + `branch()` 说得出是哪条）、`divergentNodeResultsReallyDoGuessTypes`（golden 里记的确实是 Node 的**成功**产物，含 `[[1,true,"x"]]` 这种类型猜测证据）、`divergentBranches`（这 8 条都落在 `isPoiReadable == false` 上，否则会退化成**漏移植**而不是分叉）。**可接受的理由**：`routes/vector-qa.js` 的 `parseTable` 在调 `readWorkbook` **之前**就用 `XLSX_MAGIC`（`50 4B 03 04`）挡掉了非 zip 字节 ⇒ 8 条支**在生产上不可达**；这个前提本身被抠成 **`routeMagicGuardSource`** 进了 golden（宿主删掉那行守卫 ⇒ 串变 ⇒ `assertSources()` 红）。另 2 例**不是**分叉：`docx` 字节两侧都抛（且 Java 必须是**试过 POI 之后**才炸，不是在首字节分发被拒）、`null` 入参 Node `TypeError` ↔ Java **NPE**（见 #233 ②） |
| 231 | **「V2b 把 `readCsv` 的 `zip` / `cfb` 两支改成转交 POI」这条 V2a 交付时写下的计划被彻底证伪——Node 在这两支上并不成功，`.xls` 那条虽然成功但走的是 DSV 支**（批次 V2b） | 原计划的前提是「`readCsv` 拿到 xlsx/xls 字节时会落 `zip` / `cfb` 支，而 Node 会把它们交给对应的解析器成功返回，所以 Java 也该转交 POI」。实测**两条都不成立**：① `zip` 支 Node **抛**（真 xlsx 因为 `Buffer→utf8 字符串→bstrify` 的往返把 deflate 流打烂 ⇒ `Bad compressed size: 0 != 54667068`；坏 xlsx ⇒ `Unsupported ZIP file`；docx ⇒ `Unsupported ZIP Compression method NaN`）；② `cfb` 支**压根到不了**——`bstrify` 的实现是 `!data.match(/[^\x00-\x7F]/) ? data : utf8write(data)`，`D0` 解出来的 U+FFFD 是非 ASCII ⇒ 重新按 UTF-8 编码 ⇒ **首字节变成 `EF BF BD`** ⇒ 分发落 `case 0xEF` 的 `read_prn`。若真按计划转交 POI，`.xls` 会得到一份**干净**的解析结果，与 Node 那份**乱码**不同 ⇒ **凭空造出一个新分叉**（比现状更远离 Node） | `readCsv` 的 `zip` / `cfb` 两支**保持 V2a 的明确拒绝**，`docs/05` §4.2 与 §5 D2、`docs/02` #226、README 的 V2a 段四处「V2b 会改」的措辞**全部改成已证伪**。B4 组 4 例把这件事钉死：3 条 `zip` 支断言「Node 也抛 + Java 的 `branch() == "zip"`」（V7b 的路由要靠这个 label 分流）；第 4 条 `readCsvOnLegacyXlsBytesProjection` 断言**两侧投影逐字相等**（⚠ 是**相等**不是「不同」），并额外钉 `name == "Sheet1"`（DSV 支的表名恒为 `Sheet1`，CFB 支会给真实表名）与 `asciiOnly == false`（乱码表头里有 U+FFFD，正好证明走的是 DSV 而不是 BIFF 解析）。产物 20KB 量级 ⇒ 只记 6 项投影 |
| 232 | **`<dimension>` 的 ref 要被 SheetJS 采纳得同时过三道门槛（有冒号 / 50 字符窗口 / 有效性检查），于是「单元格 dimension」`ref="A1"` 与「倒序 ref」`B1:A2` 都不被采纳；而 2D-2 那批的出口把这件事完全掩盖了**（批次 V2b 发现） | `parse_ws_xml` 里是 `var ref = data1.slice(ridx, ridx+50).match(dimregex); if(ref) parse_ws_xml_dim(s, ref[1]);`，而 `dimregex = /"(\w*:\w*)"/` **要求 ref 里有冒号** ⇒ `ref="A1"` 匹不上 ⇒ `!ref` 保持 `undefined` ⇒ `sheet_to_json` 第一行短路返回 `[]`；`parse_ws_xml_dim` 还要过 `d.s.r<=d.e.r && d.s.c<=d.e.c && d.s.r>=0 && d.s.c>=0` ⇒ 倒序的 `B1:A2` 被挡掉、同样回落到「无 `!ref`」。**2D-2 为什么没发现**：它的出口 `sheetEntry` 会**把表头行切掉再滤掉空表头**，于是「1×1 全空」与「零行」两种情况产物**完全相同**，`toCsv` 两边都给 `""` ⇒ 只有 V2b 这种**直接钉 AOA 形状**（`headers` / `rows` 的长度与内容）的出口才分辨得出来 | 修在 `SheetJsRange.dimension()`（**冒号检查**）+ `SheetJsRange.accept()`（**有效性检查**）；`dimRegexSource` / `dimWindowSource` / `dimValiditySource` **三条原文**抠进 golden（server 侧机械抽取串 13 → **16** 条）。⚠ **2D-2 的 docparse golden md5 逐字节未变**（`verify-goldens.sh` 实跑）⇒ 这条口径在渲染面上确实不可观察，不是「2D-2 错了」。⚠ 连带新立**生成器纪律 11**：`XLSX.write` 写出的 ref **恒为升序** ⇒ 「倒序 ref」「零格但有 `!ref`」「单元格 dimension」三种夹具**用生成器造不出来**，第一种只能在测试里用**内存工作簿**手写 `<dimension ref="B1:A2"/>`（`reversedDimensionReferenceIsRejected`），第三种**根本造不出来**、只能靠那三条抽取串当早期信号。「造不出来的夹具要写成**造不出来的理由**，不能悄悄少一例」 |
| 233 | **V2b 反向验证 26 处里有 4 处第一轮 GREEN：3 处属 ⓐ（产物根本没进 golden）已补测转红，1 处给出等价证明 ⇒ vector-qa 系列的第一条 ⓒ**（同 #224 / #228） | ① `SheetJsRange.accept` 去掉 `s<=e` 检查全绿：`XLSX.write` 永远输出**升序** ref ⇒ **没有任何夹具**能带倒序 ref（ⓐ，且是「造不出来」而不是「没想到」，见 #232）；② 去掉 `Objects.requireNonNull(content, "content")` 全绿：`assertThrowsAny` 只比「抛了没有」，而没有 `requireNonNull` 时 `null` 会退化成 `VectorQaTextFormatException(prn)`——**照样抛**，只是**抛错了种类**（ⓐ/断言太松）；③ `VectorQaBinaryFormats` 的 zip 判定丢掉 `n[2]<9 && n[3]<9` 全绿：B 段 18 个 `vq-*` 夹具都是**真 xlsx/xls** ⇒ `firstbyte` 的 **14 条分支里只有 2 条可达**（ⓐ）；④ `SheetJsRange.guess` 的空表判定从 `endRow < startRow \|\| endColumn < startColumn` 放宽成 `endRow < 0` 全绿 | ① 补 Java-only 测试 `reversedDimensionReferenceIsRejected`（**内存** `XSSFWorkbook` + 直接改 `<dimension ref="B1:A2"/>`，断言 `headerStrings()` 与 `rawRows()` **都空**；少了检查时会解出「2 行 × 0 列」⇒ `rawRows() == [[]]` 而不是 `[]`）；② 把 `nullContentThrows` 收紧成「**NPE** 且 **不是** `VectorQaTextFormatException`」——否则 V7b 靠异常类型分 400/500 会**回错状态码**；③ 新增 core 测试类 `VectorQaBinaryFormatsTest`（233 行 / **6 例**，把 `xlsx.js:23706` 那 14 条分支**机械照抄成穷举表** `labelOf`，期望值另用真 `XLSX.read` 逐条复核过：`50 4B 09 09 …` → **OK 且是 DSV**（证明不是 zip）、`49 49 2A 00` → 抛 `TIFF Image File is not a spreadsheet`、`89 50 4E 47` → 抛 `PNG …`、`09 08 00 10` → 抛（`parse_xlscfb`）、`09` 单字节 → **OK `[[""]]`**（证明 `undefined <= 8` 为假 ⇒ 哨兵必须是 `0x100`）、`[]` → OK）。四条转红后 **25 RED**；④ **可证明恒等**：`startRow`/`startColumn` 是对**同一个** `SheetJsCell.exists` 过滤集取 `min`、`endRow`/`endColumn` 取 `max` ⇒ 非空时 `min ≤ max`（两式同假）、空集时 `start=MAX_VALUE`/`end=-1`（两式同真）⇒ 登记为 **ⓒ**（#193 / #196 同法）。**「跑绿先怀疑夹具」累计 72 → 75 处**（3 条新 ⓐ）。⚠ 另记一条**判定坑**：`-Dtest=` 混了 core 与 server 的类时，打在 **core 文件**上的变异会让 reactor **停在 core** ⇒ server 报告不生成 ⇒ 被判 `INVALID`；`EXPECT` 必须与变异文件所在模块匹配（第 ③ 条因此另用 `mutv2b_20.py` 单跑） |

| 234 | **`round4` 的「先除后舍」在 1e12 量级与「先乘后舍」分叉，而 F 段的语料够不到那个量级**（批次 V3a 反向验证第 32 条实测绿） | 变异体 `JsNumbers.round(v / 10000 * 10000 * 10000) / 10000` 与原式 `JsNumbers.round(v * 10000) / 10000` 在**原表 17 行**上逐字相同。根因是 `(v / 10000) * 10000 === v` 这个恒等式在 IEEE 754 下**不成立**（200 万个随机位模式里实测 **29 万个反例**），但反例集中在 `\|v\| ≥ 1e11`；而 `round4` 在生产上只作用于 `[-1, 1]` 的余弦分与准确率比值 ⇒ 属 **ⓐ 语料盲区**，**不是**等价变异。实测反例：`-6389043493914.1875` → 原式 `-6389043493914.1875`、变异体 `-6389043493914.187` | `ROUND4_VALUES` 补一行 `-6389043493914.1875`（表变成 **18 行**），golden 重算 ⇒ 第 32 条转 **RED**（`round4Table` 抓红）。⚠ 补例时**只改这一个用例**：新旧 golden 的子对象比对显示唯一变化的顶层键是 `maths`、其中唯一变化的用例是 `round4Table`，**A/C/D 三段 311 例逐字未变**。⚠ 一并记一条判据：**「生产够不到的量级」不等于「可以不钉」**——`round4Table` 这张表的用途本来就是钉**舍入语义**（表里早有 `123456.7891234` 与 `1e21` 两个生产够不到的值），而「乘除换序」是真实的重构风险。「跑绿先怀疑夹具」累计 75 → **76** 处 |
| 235 | **`HIST_BINS` 写死 `100` 与 `(int) JsNumbers.round(2.0d / 0.02d)` 可证明恒等 ⇒ vector-qa 系列的第二条 ⓒ**（批次 V3a 反向验证第 2 条实测绿；同 #233 ④） | `0.02` 的 double 真值是 `0.0200000000000000004163…`，`2 / 0.02` 的**精确商**是 `99.999999999999997918…`，而 `100` 附近的 ulp 是 `1.42e-14` ⇒ 偏差 `2.08e-15 < ulp/2` ⇒ **商舍入到恰好 `100.0`**（Node 侧实测 `(2/0.02) === 100` 为 `true`）⇒ `round(100.0) == 100.0`、`(int)` 得 `100`。两个表达式**长得完全不像**但在 IEEE 754 下恒等 ⇒ 登记为等价变异而**不是**补夹具（同 #233 ④ 的判据） | **不改**。⚠「算出来而不是写死」的价值**不在可观测行为**，而在两条：① **依赖显式**——`HIST_BINS` 与 `HIST_BIN` 必须一起改，写死会把这层依赖藏起来；② 变异 **2b**（`+1`，上界夹取跟着从 99 变 100）**立刻红**（`checksConstants` / `histogramIndexBinTable` / `javaOnlyHistBinsIsDerived` 三处抓红）⇒ 说明这个量**是被钉住的**，只是「写死成同一个值」这一种改法恰好不可观测。`VectorQaMaths.HIST_BINS` 的 Javadoc 里补上这条等价证明 |
| 236 | **JS 的「整数样对象键」会被提到最前面并按数值升序排，而 Jackson 的 `ObjectNode` 保插入序 ⇒ `quantile` / `histogramIndex` / `round4` 三张结果表必须记成数组**（批次 V3a 造语料时发现） | 三张表最初想记成 `{ "0": …, "0.05": … }` 这样的对象，但 **JS 规范规定对象键里「数组索引样键」（`"0"` / `"1"` / `"2"`）先按数值升序遍历、其余字符串键才按插入序**，而 Jackson 的 `ObjectNode` 一律保插入序 ⇒ `QUANTILES = [0, 0.05, 0.1, …]` 在 Node 侧会被重排成 `["0", "1", "0.05", …]`，两侧**键序必然分叉**。这是「同一个数据结构在两侧的遍历序不同」的又一条，但比 `Map` 那一类更隐蔽：**只有键恰好长得像整数时才发作**，用标识符当键的表（例如 `describeSorted` 的 `stats`）压根不会出问题 ⇒ 靠 review 看不出来，只能撞一次才知道 | 三张表一律记成 **`[输入, 输出]` 二元组的数组**（`quantileTable` 16 行、`histogramIndexBinTable` 16 行、`round4Table` 18 行），Java 侧用 `ArrayNode` 逐项构建。⚠ 生成器里**留了注释说明为什么不能用对象**，免得日后有人「优化」回去。另立**生成器纪律 12**：**结果表不要用对象，一律用数组**——只要有一个键是整数样字符串，两侧的键序就没有共同基准（`describeSorted` 的 `stats` 之所以能用对象，是因为八个键全是标识符样） |
| 237 | **生成器的 `knownIds` 包装把「三态」折叠成「两态」⇒ golden 与用例名互相矛盾**（批次 V3b-1 造语料时发现） | Node 侧是 `revive(knownIds) === undefined ? undefined : new Set(knownIds)`，而 **`new Set(null)` 在 JS 里等于 `new Set()`（空集合）**、不是 `null` ⇒ 用例 `parseEquivalenceNullKnownIdsSkipsCheck` 记下来的其实是「**空集合照样检查**」的行为，与它的名字**正好相反**。Java 侧照着 golden 写就会把 `null` 与 `Set.of()` 当成同一支，`parseEquivalenceText` 的三态判据（`undefined` / `null` 跳过、空集合检查）被抹平成两态。⚠ 这类缺陷**跑绿看不出来**：golden 与 Java 同源同错 ⇒ 两侧一致 | 生成器改成 `revived === undefined \|\| revived === null ? revived : new Set(revived)`（**三态照搬**），只影响这一条用例的 result。Java 侧 `parseEquivalenceText` 的判据写成 `knownIds != null`（`null` 与 `undefined` 都跳过），并在 Javadoc 里点明「空集合 ⇒ 全部 ID 都算未知」。⚠ 与 #77（「跑绿先怀疑夹具」）同一条纪律：**语料本身要先自证**，尤其是「包装函数替被测函数做了决定」的地方 |
| 238 | **`JSON.stringify` 在「入参侧」也丢 `-0` 的符号位**（批次 V3b-1，`normalizeRunParamsNumNegativeZero` 复现不出来） | F 段只在**产物侧**处理过 `-0`（`outnum` 折成 `"0"`、`jsnum` 保符号）。G0 段第一次遇到「**入参**里就有 `-0`」：`numIn(-0, 0, 50, 5)` 的 `-0 >= 0` 为真 ⇒ **原样返回 `-0`**，而 `JSON.stringify({pairLowMarginPct: -0})` 写出来是 `{"pairLowMarginPct":0}` ⇒ Java 侧读到的是 `+0`，产物从符号位起就分叉（且分叉**不可见**，因为序列化时又折回 `"0"`） | 新增 `NEG_ZERO = '@-0'` 哨兵与 `encodeRaw()`：记录时把 `raw` 里的 `-0` 换成哨兵串、**真正传给 Node 的还是 `-0`**（记录与求值分离）。与既有的 `@undefined` 哨兵是同一套设计 ⇒ 夹具侧 `revive()` 认这两个哨兵。⚠ 生成器里**留了注释**说明「记的和喂的不是同一个值」，免得日后被当成 bug「修」掉 |
| 239 | **`rankIdsIdTieBreakOverridesInsertionOrder` 原本是空转用例**（批次 V3b-1 反向验证 C12 之前自查发现） | 原语料是 `sorted = [[1,'0.9'], [0,'0.9']]` + `items = [['A','a'], ['B','b']]`：插入序是 **A、B**，ID 序也是 **A、B** ⇒ 「兜底压过插入序」这件事**压根没被观察到**。变异 C12（整条删掉 `a.id < b.id ? -1 : …` 的兜底）会**照样绿**，而它其实是 `rankIds` 唯一一处「顺序契约」 | 改成 `sorted = [[0,'0.9'], [1,'0.9']]` + `items = [['B','b'], ['A','a']]` ⇒ 插入序 **B、A** 而产物必须是 **A、B**（result 的 JSON 恰好逐字节不变，只有 args 变）。⚠ 顺手补了一条 `judgeVoteModeNaNScoreFallsToMax`（ranking 46 → 47）钉住 `compareFor('vote')` 的 `\|\|` 在 **NaN** 上也要短路。这是「跑绿先怀疑夹具」的第 **78** 处：**用例名承诺的东西，语料必须真的能观察到** |
| 240 | **Java 的条件表达式会「拆箱」另一个分支 ⇒ `intIn` 的 `null` 默认值变成 NPE**（批次 V3b-1，Java-only 陷阱） | `intIn` 的签名是 `Integer intIn(JsonNode, int, int, Integer fallback)`，写成 `return isOk ? (int) number : fallback;` 时**条件表达式的类型是 `int`**（二元数值提升）⇒ `fallback` 被拆箱。而 `minQueries` 的默认值**恰恰是 `null`**（「不设下限」）⇒ 越界那一支直接 NPE，把「静默变成不设下限」这条口径变成崩溃。⚠ Node 侧**看不见**这个问题（`undefined` 不参与装箱），golden 也不会红——它只在 Java 侧炸 | 改成显式装箱 `? Integer.valueOf((int) number) : fallback`，并在方法 Javadoc 里写明原因。⚠ 这是**第三个**「Java 独有的空值陷阱」类缺陷（前两个是 #199 的 `Integer` 缓存与 #226 的 `Optional.orElse` 求值），规律是：**只要三元/条件表达式的一侧是包装类型、另一侧是基本类型，就会拆箱** ⇒ 移植「默认值可能是 null」的函数时一律显式装箱 |
| 241 | **`revive()` 必须递归：哨兵可能嵌在入参的里层**（批次 V3b-1，与 #238 同一条链） | 第一版 `revive` 只处理**顶层**节点（`if (node.isTextual() && UNDEF.equals(...))`），而 `@-0` 哨兵出现在 `raw.pairLowMarginPct`、`@undefined` 出现在 `config.fields` 的**里层** ⇒ 里层哨兵原样以字符串 `"@-0"` 传进 Java 的 `numIn`，被当成 `Number("@-0")` = NaN 处理 ⇒ 回落默认值，与 golden（真的 `-0`）分叉 | `revive` 改成**递归**下钻对象与数组（用 `fields().forEachRemaining`，与工程既有风格一致），命中哨兵就换成 `NullNode` / `Double.NEGATIVE_ZERO` 的承载节点。⚠ 夹具侧的还原函数是「**语料格式**」的一部分：加了新哨兵就必须同时检查它能不能出现在嵌套位置 |
| 242 | **报错文案里的「顿号连接符」没有语料看守 ⇒ 变异 R23 跑绿**（批次 V3b-1 反向验证） | `ERROR_UNSPLITTABLE_QUERY_PREFIX` 后面接的是 `String.join(COLUMN_JOINER, unsplittable)`（`COLUMN_JOINER` = `、`）。既有唯一一条用例 `normalizeRunParamsQueryFieldsUnsplittable` 只勾了**一个**不可拆列 ⇒ 连接符**压根不出现**，把它改成半角逗号仍然全绿。而这条文案是**用户可见**的（前端直接把 `errors` 渲染出来），也是红线 #11「label 文字照抄」的一部分 | 补 `normalizeRunParamsQueryFieldsUnsplittableTwoColumns`（runparams 55 → 56）：入参故意写成 `["备注","答案"]`，产物必须是「答案、备注」⇒ 一条用例同时钉住**连接符**与 `pick` 的**配置序**（红线 #18）。重跑 R23 → **RED**（`normalizeRunParamsPinsContract` 抓红）。「跑绿先怀疑夹具」第 **79** 处 |
| 243 | **`judge` 的「组内条目不计入 rank」过滤条件没有语料看守 ⇒ 变异 C17 跑绿**（批次 V3b-1 反向验证） | `rank` 的算式是 `ranked.forEach((e) => { if (!group.has(e.id) && cmp(e, correct) > 0) rank++; })`。既有 `judgeRankCountsOnlyOutsideGroup` 的输入是**降序**的，而 `correct` 是 `find` 到的**第一个**组内条目 ⇒ 其余组内条目的分数**必然不高于** `correct`，去掉 `!group.has(...)` 也数不出来 ⇒ 全绿。但 `judge` 在 Java 侧是 `public`，`rankIds` 的产物有序**不是它的契约** | 补 `judgeRankSkipsInGroupEvenWhenUnsorted`（ranking 47 → 48）：喂**刻意无序**的 `[A 0.5, B 0.9, C 0.4]` + 组 `{A,B}` ⇒ Node 的 `rank` 是 **1**（B 在组内不数），去掉过滤就变 2。重跑 C17 → **RED**（`judgeVerdicts` 抓红）。「跑绿先怀疑夹具」第 **80** 处。⚠ 与 #239 同一类：**既有用例的输入形状让某个条件恒真/恒假**，只有换一组「违反隐含前提」的输入才照得到 |
| 244 | **变异体本身也要验收：93 条里有 2 条是坏的**（批次 V3b-1 反向验证，新立纪律） | ① **E01** 把 `null` 兜底换成 `groups = List.of(List.of())`——一个**空组**在循环体里三个内层循环全跑零次 ⇒ 与「直接返回空索引」**可证明等价**，等于没测（跑绿是**应该**的，但它冒充了「兜底被看守住了」）；② **C05** 写成 `new LinkedHashSet<>(kinds)`，而 `VectorQaChecks` **没有 import** `LinkedHashSet` ⇒ **编译不过**（`ran=0`），脚本把它记成 INVALID 而不是 RED。两条都不是「语料缺口」，是**变异体的质量问题**：一条恒等、一条恒失败，都在**假装**参与统计 | ① E01 改成**整条删掉兜底**（`null` 直接 NPE）→ **RED**（`equivalenceIndexNullGroups` 抓红）；② C05 改成全限定名 `java.util.LinkedHashSet` → **RED**（`nearestCombosDuplicateKinds` 抓红）。⚠ 新立**反向验证纪律 3**：**变异体跑绿时先怀疑变异体**，其次才怀疑语料——判据是 `ran` 必须 > 0（编译不过 ⇒ 无效），且变异必须**可观测**（若能用「按产物证明恒等」说清，就登记为 ⓒ 而不是改语料）。`--preflight` 只查锚点唯一性，**查不出这两类**，所以每条 GREEN / INVALID 都必须人工定性 |
| 245 | **生成器的 I 段夹具「没展开」⇒ `JSON.stringify` 静默丢掉值为 `undefined` 的键 ⇒ golden 合法却是错的**（批次 V3b-2，新立**生成器纪律 13**） | `parity/dump-vectorqa.js` 的 `rec()` 把 `placeholders` **原样**当 `[column, value]` 二元数组写进 `args`，而 Node 的 `textChecks` 读的是 `p.column` / `p.value` ⇒ 两个都是 `undefined`。`thin` 行因此只写出 **5** 个键（`column` / `kind` 那两个 `undefined` 被 `JSON.stringify` **整键丢掉**，不是写成 `null`）。于是 golden「自洽且可复算」，漂移门禁 **23/23 全绿**，而 Java 侧照 Node 源码老老实实写了 7 个键 ⇒ **红的是 Java、错的是夹具**。⚠ 这一类比 #221 / #237 更隐蔽：那两条是「用例退化成空断言」或「golden 与用例名互相矛盾」，**至少有一处看得出来**；这条是**两侧都看不出**，只有把 Java 实现与 Node 源码逐行对读才撞得到 | ① `rec()` 里把 `placeholders` **展开**成 `{column, value}`（与 `texts` 的四元组展开同一手法），并加**形状断言**；② 新增**递归**的 `assertNoUndefined(value, path)`，由 `recordText` 在**每一份编码后的产物**上调用一次 ⇒ 以后再出现 `undefined` 会**当场抛**而不是静默丢键；③ 新立**生成器纪律 13**：**编码后的产物必须递归断言「没有 `undefined`」**——因为 `JSON.stringify` 对「值为 `undefined` 的键」的处理是**删除**，而删除是**不可见**的（golden 里既没有 `null` 也没有缺键的标记，读的人只会以为「这个函数就产 5 个键」）。⚠ 显式 `null` 必须**照原样通过**这条断言（`null` 是合法 JSON 值），`thinNullPlaceholdersTreatedAsEmpty` 钉的正是 Node 的 `\|\| []` 兜底 ⇒ 断言只拦 `undefined`、不拦 `null`。⚠ 推论：**门禁绿 ≠ 语料对**，它只证「可复算」，不证「语义是我以为的那个」 |
| 246 | **`kindOf` 的「后写胜」只经占位词行可观测 ⇒ 变异 T11 跑绿**（批次 V3b-2 反向验证） | `textChecks` 先建一张 `kindOf`（列名 → kind），重复列名时 `kindOf[col] = kind` 是**后写胜**。但 `kindOf` **只被占位词行读**（`kindOf.get(col) \|\| ''`）；`short` / `same_as_name` 两种行用的是**文本自带的** `t.kind`。既有的 `fieldMissingDuplicateColumnRowsDoubled` 虽然造了重复列名，记录里却**没有占位词** ⇒ 把 `put` 改成 `putIfAbsent`（首者胜）照样全绿。而「重复列名时哪个 kind 生效」是**用户可见**的（前端按 `kind` 分组渲染） | 改写 `fieldMissingDuplicateColumnRowsDoubled`：记录带 `fieldCounts: {}` + 占位词 `[['答案','XX']]`，文本的 `kind` 是 `answer`，而 config 里两列都叫 `答案`（kind 分别是 `answer` / `answer2`）⇒ **一条用例同时钉三件事**：占位词行的 kind 是 `answer2`（后写胜）、`short` 行的 kind 是 `answer`（`t.kind`，两个来源**并存**）、`pick` **不去重**（`summary.thin.fields` = `["答案","答案"]`）。重跑 T11 → **RED**（`fieldMissingScansColumnsOutermost` 抓红）。「跑绿先怀疑夹具」第 **81** 处。⚠ 与 #243 同一类：**中间变量只有一条可观测路径**，语料必须踩到那条路径 |
| 247 | **「UTF-16 码元 vs 码点」的门槛没卡在分界点上 ⇒ 变异 T17 跑绿**（批次 V3b-2 反向验证） | `thin` 的判据是 `t.text.length < params.minTextLength`，`length` 是 **UTF-16 码元数** ⇒ 一个代理对（emoji）算 **2**。既有的 `thinUtf16LengthCountsSurrogatePairAsTwo` 用 `minTextLength: 3`，而那条文本的码元数是 2、码点数是 1 ⇒ **两种算法都满足 `< 3`**，把 `String.length()` 换成 `codePointCount()` 照样出同一行、照样全绿。⚠ 用例名已经写着「算两个」，但**输入形状让它证不了这件事**（与 #239 的「空转用例」同源） | 把门槛改成 **`minTextLength: 2`** ⇒ 码元算法是 `2 < 2` **假**（不出行）、码点算法是 `1 < 2` **真**（出行），**门槛恰好等于码元数**才分得开两者。重跑 T17 → **RED**（`thinScansPlaceholdersThenTexts` 抓红）。「跑绿先怀疑夹具」第 **82** 处。⚠ 一般化判据：**要区分两种度量，门槛必须落在两个度量值之间**（含端点），落在区间外就恒真/恒假 |
| 248 | **变异体又坏了一条（T04 编译不过），另有一条是可证明等价（T38）**（批次 V3b-2 反向验证，沿用 #244 的**反向验证纪律 3**） | ① **T04** 原先直接**交换两层循环**，但 `missingSummary.put(field.column(), …)` 写在 `field` 的循环体内 ⇒ 翻面后 `field` **出了作用域**、**编译不过**（`ran=0`），脚本记 INVALID；② **T38**（`kinds` 不去重）跑绿，但**不是**语料缺口：`kinds` 唯一的用途是 `byKind.put(k, …)`，重复键 `put` 用**完全相同的值**覆盖、`LinkedHashMap` **保留首次插入位置**，Node 的 `byKind[k] = …` 同理 ⇒ **按产物可证明恒等**（差别只是 O(n²) → O(n)）。首跑因此是 **53 RED / 3 GREEN / 1 INVALID**，四条都要人工定性 | ① T04 改写成**记录优先**的版本、汇总另用一张 `Map<String, int[]> tally` 累加 ⇒ 汇总**值**与原版逐项相同、只有 `fieldMissing` 的**行序**变，是可观测变异 → **RED**（三个用例抓红）；② T11 / T17 改语料（见 #246 / #247）→ **RED**；③ T38 登记为 **ⓒ**，附上面那段按产物的证明。终局 **57 条 → 56 RED + 1 ⓒ**，`/tmp/v3b/mut3.py` 复验 T04 / T11 / T17 三条 **3/3 RED**。⚠ 纪律 3 的两个判据这次都用上了：**`ran` 必须 > 0**（编译不过 ⇒ 无效变异，不是「没测到」）、**变异必须能用产物说清哪里变了**（说不清且能证明恒等 ⇒ 记 ⓒ，不要去改语料硬凑红） |
| 249 | **`buildPairs` 有隐式前置条件：`bestOtherId` 非空时 `bestOtherKinds` 必须非 `null`**（批次 V3b-3） | conflict 段的 `ka.join("/")`（`checks.js:765`）里，`ka` / `kb` 分别取 `e.kinds` 与 `e.otherKinds`（来自留一法行的 `kinds` / `bestOtherKinds`），**没有**任何 null 兜底。真实数据不会出现：`checks.js:509` 那句 `bestOtherKinds: v.bestOther ? items[v.bestOtherJ].kinds : null` 保证「`bestOtherId` 非空」与「`bestOtherKinds` 非 null」**同生同灭**。但 `buildPairs` 是**导出**的、谁都能调 ⇒ 若 Java 侧顺手兜成空串或跳过那一条，就会**静默**产出「冲突列少一种组合 / `kinds` 变空串」的错产物，而 H 段的产物是**直接进 API 响应**的 | Java 侧**同样抛**（`String.join` 的 **NPE**，对齐 Node 的 `TypeError: Cannot read properties of null (reading 'join')`），不兜不跳。⚠ 抛点在 **conflict 段**、不在证据构造段 ⇒ 证据数组已经建好了才炸，于是 `evidence` 里的 `kinds: null` **本身是合法的**（`typeLabel` 也照常给）。H 段两条 throws 用例 `buildPairsNullBestOtherKindsThrows` / `buildPairsNullKindsThrows` 看守。⚠ **生成器侧的连带修法**：`loo()` 让 `bestOtherKinds` 的缺省**跟着 `bestOtherId` 走**（非空而调用方没写时默认 `['query']`），否则首跑 **19/40 例全抛**、语料根本造不出来 |
| 250 | **`ConflictTally.count` 初值写成 1 + 循环里又无条件自增 ⇒ 冲突列每种组合的计数整体多 1**（批次 V3b-3，**Java 侧先红、golden 是对的**） | Node 是 `const c = conflictMap.get(key) \|\| { a, b, count: 0 }; c.count++; conflictMap.set(key, c)` ⇒ **新建与命中走的是同一条自增**。Java 侧把初值放进构造器写成 `this.count = 1`、`computeIfAbsent` 之后又无条件 `tally.count++` ⇒ 首条证据被数成 **2**。「易混淆 ID 对」面板的**冲突列数字全错**（每种组合都 +1）。⚠ 这条缺陷**保序**（每种组合都 +1 ⇒ `sort((x,y) => y.count - x.count)` 的结果不变），所以「只有一个组合」的语料看不出**相对**差别——只有**逐字全比**才抓得住绝对值。⚠ 与 #245 方向相反：#245 是**夹具错、实现对**，这条是**实现错、夹具对** | 第一例 `buildPairsIdenticalTwoIds` 就红（`conflict[0].count` 期望 1、实得 2）。修法：构造器改回 `this.count = 0`，并在 `ConflictTally` 的类注释里写清「Node 侧新建与命中是**同一条**自增，所以初值必须是 0」这件事，免得日后又被「顺手」改回 1。变异体 **P39**（初值 0 → 1）现在看守它 |
| 251 | **9 处变异跑绿全是「分支存在、语料没走到」⇒ 补 9 例 golden 后 9/9 转红**（批次 V3b-3 反向验证，「跑绿先怀疑夹具」累计 82 → **91**） | 第一轮 96 处只 83 RED + 13 GREEN。13 条里 4 条可证明等价（**P03** 单 ID 的文本恒在自己的等价组里 ⇒ `ids.size() < 2` 那道闸永远轮不到；**P19** `x.problems &&` 冗余：problems 为 0 ⇒ rate 必为 0，而 `pairWrongRatePct` 归一化下界是 1 ⇒ `0 >= 0.01` 本来就假；**P37** conflict 的 key 从 `(ka,kb)` 换成 `(kb,ka)`：`swap` 是**双射** ⇒ 分块与插入序都不变、tally 内容恒取首条证据的 `(ka,kb)` ⇒ 产物恒等；**B02** `topK != 0 &&` 只影响 `tally.topkHits` 这个**被丢弃的值**）。另 **9 条是语料缺口** ⇒ 那 9 条分支在补语料之前**无看守**，改坏了照样绿 | 逐条补例（`docs/03` §3.33 那张表给了每条的「原语料为什么照不到」与「补后的判据」）：`buildPairsSharedRowsTextTieBreak`（**P08** 原语料两条 sharedRows 的 idCount 是 4 与 3、text 那一级从没走到）、`buildPairsMutualWithoutRateHit`（**P20** 原语料 evaluated 只有 1 ⇒ rate 1 ≥ 0.5，`rateHit` 把 `mutual` 整个掩盖）、`buildPairsHeavierRateVersusProblems`（**P26** 原语料里 rate 差与 problems 差的符号总是一致）、`buildPairsEvidenceNullMarginSortsFirst`（**P32** 原语料同类型证据的 margin 要么都 null（`-Inf - -Inf` 是 NaN ⇒ 落到 text）要么都有值）、`buildPairsConflictMultiKindJoinedWithSlash`（**P40** 原语料 kinds 一律单元素 ⇒ `join("/")` 与 `[0]` 同产物）、`buildPairsSortIdenticalCountBreaksTie`（**P45** 原语料两行 ID 对的 `_sort` 前两位从没打平）、`buildPairsSortOtherSideLowMarginBreaksTie`（**P46** 原语料 `_sort` 前四位从没同时打平 ⇒ 唯一一处把 **db** 侧算进去的第五位从没被走到）、`buildPairsLowMarginMaxIsRound4`（**P51** 原语料的 `lowMarginMax` 都 ≤4 位小数 ⇒ `round4` 是恒等）、`idHealthConfusedWithTieByIdAscending`（**H05** 原语料 `confused` 的插入序恰好就是 ID 升序 ⇒ 「真排序」与「碰巧稳定」不可分）。补完重跑 **9/9 RED**、总账 **92 RED + 4 ⓒ / 96**。⚠ 共性判据（纪律 3）：`ran` 必须 > 0，且**必须能说清产物哪里变了**；说得清恒等的记 ⓒ，**不要**去改语料硬凑红 |
> 另有两处**不属于对拍缺陷**的收口，记在这里免得日后看不懂 diff：
> ① `NotPorted` 拆出 `capability(endpoint, requirement)`。`DocumentParseService.java:102` 那处
> **条件性** 501 的文案原先是「规划批次：Phase 2 批次 2D-2」，而 2D-2 早已交付 ⇒ 读起来像
> 「还没移植」；现在写「缺少运行期能力：宿主未注册 `DocumentTextExtractor` 适配器
> （POI / PDFBox 缺席）」。**状态码与错误码都没变**（501 + `ORG_GRAPH_NOT_PORTED`），
> 只有 message 文案变（契约见 `02-api-contract.md` §5，冒烟见 `04-integration-guide.md` §8 的 ⑩a）。
> ② `graph-builder-server/pom.xml` 把 `spring-boot-maven-plugin` 收进**默认激活**的 `boot-jar`
> profile ⇒ 离线环境可以用 `mvn -o -DskipTests -DskipBootJar package` 出**普通 jar**。
> 原因：`repackage` 这个 goal 自己要拉 `spring-boot-loader-tools` / `spring-boot-buildpack-platform` /
> `maven-shade-plugin` 等七八个构件，缺件时**整个 package 阶段**都失败（连普通 jar 也出不来），
> 而 `-Dspring-boot.repackage.skip=true` **救不了**——Maven 得先解析插件才读得到这个参数。
> 默认行为（打 fat jar）没变。
> ⚠ **后续更新（2026-11-11，已实测关闭）**：那七个构件现已全部在本地仓库 ⇒
 `mvn -B -o -DskipTests package` **完全离线也能出 fat jar**（BUILD SUCCESS，14.5 s，
 **46019817 字节 ≈ 44 MB**、`BOOT-INF/lib` **49** 个嵌套 jar、`Main-Class` 是
 `org.springframework.boot.loader.launch.JarLauncher`、`Start-Class` 是
 `com.graphbuilder.server.GraphBuilderApplication`，原 jar 留成 `…jar.original`）。
 `plexus-utils:1.1` **只有 POM 没有 jar**——这**不是缺件**，`repackage` 对它只解析 POM。
 ⇒ `-DskipBootJar` 从「缺件兜底」退回成「宿主只要普通 jar 时的更快出口」，
 Phase 4 的 V6（fork JVM）**不再有构建前置**。

> **本轮 3 处反向验证（全部 RED，且都实证「测试确实跑到了」）**：
> **A** 把 `AssetRegistryStore.resolve` 的 `trim` 加回去（#213 复发）⇒
> `OrgGraphServiceAssetTest.resolveUnknownAssetFails:127` +
> `AuditStreamEndpointTest.blankAssetStringIsNotFoundLikeNode:294` 双红（实跑 27 例 / 2 类）；
> **B** 把 `isJsWhitespace` 退回 `Character.isWhitespace || isSpaceChar || \ufeff`（#217 复发）⇒
> `JsonValuesTest.controlSeparatorsAreNotJsWhitespace:164` 红；**C** 把 `trimmed` 退回
> `asText(value).trim()` ⇒ `JsonValuesTest.trimmedUsesJsTrimCharacterSet:145` 红。
>
> ⚠ 方法论（**「BUILD SUCCESS 不足以判定 GREEN」这条纪律的第三次复现**）：A 条首轮报的是
> **假 GREEN**——`-Dtest=OrgGraphServiceAssetTest+AuditStreamEndpointTest` 里的 `+`
> **不是 surefire 的分隔符**（必须用逗号），配上 `-Dsurefire.failIfNoSpecifiedTests=false`
> ⇒ 一个测试都没匹配上，却照样 BUILD SUCCESS。两条修法：① 多类定向跑一律用
> `-Dtest=A,B`；② RED/GREEN 判定**必须解析 `target/surefire-reports/*.xml`**，
> 要求「预期的测试类确实出现且 `tests > 0`」，否则记 `INVALID`（既不算红也不算绿）。

### 7.23 真机冒烟揪出的传输层 bug（#220：Neo4j HTTP 响应壳的行数组键是 `data`，不是 `rows`）

Phase 2 交付时登记为「宿主侧才能验收」的两条之一（§7 #131、`00-migration-plan.md` §6：
Neo4j 的 HTTP tx 通道**从未连过真库**）在真实部署里当场炸了：资产 `ccb-intent` 向
`targets:["remote"]` 部署，进度停在 `indexing`（前端显示「创建 id 索引」），审计 `results` 里是
`索引 scene_text_id_ccb_intent 不存在`（`deploy-mwbyci99-enll`，见 manifest 的 `auditLog`）。

| # | 问题 | 影响 | 修法 |
| --- | --- | --- | --- |
| 220 | **`Neo4jHttpDriver.toResult` 读的是 `results[0].rows`，而 Neo4j 的 HTTP transactional API 用的是 `results[0].data`**（`{"columns":[…],"data":[{"row":[…],"meta":[…]}]}`，5.26.32 抓包确认；该键名自 2.x 起未变） | **静默失效**：每条查询都返回 0 行，写入照发不误 ⇒ 只有「必须读到一行才能往下走」的地方才炸。实测症状是 `CREATE INDEX` 其实**已经成功**（库里 `scene_text_id_ccb_intent` 为 ONLINE / 100%），而 `waitIndexOnline` 的 `SHOW INDEXES … WHERE name=$name` 读回 0 行 ⇒ 抛「索引 X 不存在」。同一个 bug 还会让 `preClean` 恒判「删了 0 个」、`readGraphState` 基线恒空（增量 diff 失真 ⇒ 永远全量部署）、闭合校验计数全 0（必报计数不符）、`probeEmbeddingConsistency` 恒跳过 | 改读 `data`（提为常量 `Neo4jHttpDriver.DATA_KEY`，键名来历与静默后果写进类注释）。⚠ **为什么 21 例传输层自检当时全绿**：夹具自己把响应壳写成了 `rows`——`Neo4jHttpDriverTest` 的三处 stub 就是「错误的事实来源」，而 golden 对拍的接缝在 `Neo4jDriver` 之上（注入假 driver），**两层都碰不到真壳**。三处 stub 已改成真壳，并新增 `readsRowsFromRealServerEnvelope`（5.26.32 抓包原文，含 `meta` 与 `lastBookmarks`）把键名钉死 |

> **真机冒烟记录**（Neo4j 5.26.32 community，`POST /db/neo4j/tx/commit`；全程只读，
> 外加一个即建即删的探针索引）：① `MATCH (n) RETURN count(n)` 经驱动读回 `0`
> （修复前 `first()` 是 `null`）；② `waitIndexOnline(session, "scene_text_id_ccb_intent")` 通过；
> ③ `ensureIdIndex(session, "SceneText", …)` → `{"reused":true,"name":"scene_text_id_ccb_intent"}`
> （走复用分支、不新建）；④ `findVectorIndex(session, "SceneText")` → `null`
> （部署会新建 `scene_text_vec_ccb_intent`）；⑤ **community 版支持向量索引**：
> `CREATE VECTOR INDEX`（dim 4 / cosine，探针标签）→ ONLINE，随后 `DROP INDEX` 清理并复查为空
> ⇒ `vectorIndex` 步骤不会被版次挡住。
>
> ⚠ 方法论（**「夹具即事实来源」的风险，与 #216 的「计时假象」同类**）：传输层没有对拍语料时，
> 自检夹具的**响应壳必须取自抓包原文**，不能凭印象写——凭印象写的夹具会把 bug 一起钉绿。
> 这类「宿主侧才能验收」的项，交付时就必须在 README「已知限制」里标成**未验证**（该条已更新）。

### 7.24 `golden.json` 里两组含时钟的期望值在活数据上永不可能对上（#221：删断言，不删用例、不改 golden）

`mvn -B test` 在**有 `data/` 的机器上**恒定 2 红：`NodeParityTest.documentDigestsMatchNode` 与
`sourceModelDigestsMatchNode`。红的不是算法，是期望值本身的口径——它们把「导入时刻」也算进了哈希。

| # | 问题 | 影响 | 修法 |
| --- | --- | --- | --- |
| 221 | **`documentDigest` 与 `normalizedSha256` 的输入含时钟**：`canonicalGraphValue` 只剔 `published_at` / `publish_note` / `updated_at` / `sourceDigest`，**留着 `metadata.generated_at`**；`SourceModel.normalize` 的产物带 `sourceFile.importedAt` ⇒ 源表重导入一次，两个哈希必变。而 golden 已冻结、生成器已删（#219），冻结时那份数据快照也不在仓里（扫遍 `data/` 下全部 JSON，无一份的 `documentDigest` 等于 `92a4c93f…`）⇒ 期望值既对不上、也重算不了 | 每轮 `mvn -B test` 报 2 红，把「数据被重导入过」误读成「Java 摘要算法漂了」。本轮即是：把改动前的 `a9d75a1` 导出到 `/tmp` 用**同一份** `data/` 复跑，红的断言与摘要值**逐字节相同**（`3948be9c…` / `ac02a98f…`）⇒ 与当轮代码无关 | **删断言、不删用例、不改 golden**：两条含时钟的断言从 `NodeParityTest` 摘掉（`golden.json` 保持冻结原样，字段留着但不再参与断言），其余 **20 条**继续在真实生产图（373 节点 / 372 边）上跑：`draftContentDigest`（剔掉整个 metadata）/ `semanticDigest` / 源模型 `digest` + `pendingDigest`（只覆盖 schema/columns/headers/rows/derived）/ 连通性指标 / id 排序口径 / 行数，外加模板库清单、模板与图校验、部署差异三个整绿的用例。实测 `NodeParityTest` 6 例全绿、全量 1370 例 BUILD SUCCESS |

> ⚠ 方法论（#219 的推论再收紧一格）：**读真实 `data/` 的对拍不能钉含时钟的哈希**。
> 判这类红灯的口径是「同一份数据在改动前后算出的摘要值是否相同」——相同即数据漂移、与代码无关。
> 断言级实测（改动前）：这两个方法共 24 条断言，**20 绿 / 4 红**，红的 4 条全部是
> `documentDigest`（2 份文档）与 `normalizedSha256`（2 份源模型）。要钉整文档摘要就得先有
> **冻结快照**（把当时那份 `data/` 一起进仓），否则只能钉语义面。

### 7.25 上游同步轮（Node 侧 4 个 commit：`1f32784` / `044e394` / `338b6c6` / `2762ce2`）

本轮**不是新批次**，而是把上游 Node 仓新增的 4 个 commit **依次**合进 Java（移植基线 `59641ad`，
上游 HEAD `2762ce2`）。四个 commit 的主题与 Java 侧落点、7 条新增映射行、10 条刻意偏离见
`01-module-mapping.md` §1 / §4 / §6；HTTP 面的两处变化（409 `ORG_GRAPH_DEPLOY_BASELINE_UNAVAILABLE`
与响应头 `X-Request-Id`）见 `02-api-contract.md` §1 / §2.7.4 / §5；宿主接管日志的三条路见
`04-integration-guide.md` §5.6。这里只记**对拍面**的变化。

**golden 重刷了 7 份**——README 与本文「golden 已冻结、生成器已删 ⇒ 不能再重刷」那句话在本轮
**临时失效**：上游改了实现，冻结语料就成了**错的期望值**，比重刷更危险。生成器从删除前的那份
副本取回（`/lqh/code/java/graph-builder-java/parity/`），按**四个 commit 逐个**重跑
（每个 commit 一份产物目录，便于定位差异是哪一步引入的），最终取上游 HEAD 那一轮的产物：

| golden | 变化量 | 起因 |
| --- | --- | --- |
| `graphbackend-golden.json` | ±796 行 | `1f32784`：HugeGraph 清边/清属性/顶点全量重写、Neo4j 小表全量重写与 SceneText 引用校准 ⇒ 语句序列整段变 |
| `graphextractor-golden.json` | ±583 行 | `338b6c6`：抽取链路补日志（两条改成 `log.timer()` 出口 ⇒ `logs` 多 `durationMs`），另有 LLM 状态码校验 |
| `deployer-golden.json` | ±68 行 | `1f32784` 的增量 diff 参数 + `2762ce2` 的 `refreshTargetUri` |
| `deployer-routes-golden.json` | ±58 行 | `2762ce2`：5 例受 409 影响（见 #225） |
| `extract-routes-golden.json` | ±26 行 | `338b6c6`：`logs` 段首次出现 `org-graph 请求失败` / `文档抽取全部失败` 两种整行日志（见 #227） |
| `deploy-golden.json` | ±6 行 | `044e394`：素材两类 ⇒ D 段的 `materials` 少一类 |
| `vectorstore-golden.json` | ±6 行 | `044e394` + `338b6c6`：素材两类、`configWarning()` 改交整行日志（见 #223） |

其余 **24 份**（core 13 + server 11，含 `golden.json` / `auditstream-golden.json` /
`nodereview-golden.json` 与三份 TSV 语料）md5 **一字未动**。

⚠ **只有 `dump-vectorstore.js` 需要改生成器**（加一行把 `tools/logger.js` symlink 进 work dir）：
统一日志改造后 `tools/embedding-service.js` 顶部多了 `require('./logger')`，而生成器的 work dir
只 stage 它认识的那几个文件 ⇒ 不改就是 `MODULE_NOT_FOUND`。**推论：上游每新增一个被 `require`
的模块，所有「stage 式」生成器都要过一遍**，否则重刷会在第一个用例之前就炸。

| # | 问题 | 影响 | 修法 |
| --- | --- | --- | --- |
| 222 | `graphextractor-golden.json` 的 `logs` 里多出 `"durationMs":N`（上游把「LLM 调用失败」与「响应解析失败」两条日志改成 `log.timer()` 出口） | `eraseVolatile` 只擦时间戳与 stack ⇒ `durationMs` 是**实测耗时**，每次跑都不一样，golden 恒红；且红得像是「实现漂了」而不是「擦得不干净」，很容易误查生成器 | `GraphExtractorGolden` 补第三个 pattern `LOG_DURATION`（`"durationMs":-?\d+(?:\.\d+)?` → `"durationMs":<ms>`），插在 `LOG_STACK` 之后、`LOG_ERROR_VALUE` 之前。⚠ **期望值与实际值都要过**——Node 侧那个数同样是实测的（与 #216「计时假象」同源：凡是实测耗时进了 golden，就得在**比对之前**从两侧同时抹掉） |
| 223 | 统一日志改造后 `EmbeddingService.configWarning()` 交出的是**整行日志**（行首就是 ISO 时间戳），而 `vectorstore-golden.json` 的 `fixedNow` 是生成器钉死的那一刻 | Java 侧读真实墙钟 ⇒ 每次跑时间戳都不同，那几例恒红 | 新增 `VectorStoreGolden.pinLogClock()` / `releaseLogClock()`：把 `AppLog` 的时钟钉到 golden 的 `fixedNow`（`AppLog.install(new Runtime(Map.of(), () -> millis, null))`），`EmbeddingRoutesTest` 用 `@BeforeAll` / `@AfterAll` 成对调用。⚠ 这正是 `AppLog.Runtime` 那个「env 视图 + 时钟 + sink」三分量接缝存在的理由：**日志行一旦进了 golden，时钟就必须可注入**（`04-integration-guide.md` §5.6 的第 2 条路） |
| 224 | `HttpEmbeddingClient` 非 200 时原来只抛 `IllegalStateException("向量化服务返回 <status>")`；上游给它挂了 `statusCode` 与 `responseSnippet`（重试日志要据此区分限流 429 / 鉴权 401 / 网关 5xx，不再退化成 `TypeError`） | 直接改用 `RemoteServiceException` 会**换掉异常类型**：它 extends `RuntimeException`（不是 `IllegalStateException` 那一支），且构造器强制要 `errorName` + `code`——而 Node 侧这里是**裸 `new Error(msg)`**（`name === 'Error'`、无 code），凭空造一个 JS 名字会让日志的 `error` 字段多一段前缀，golden 对不上 | 新增 `EmbeddingClient.HttpStatusException extends IllegalStateException implements JsErrorName`：`jsName()` 恒 `Error`、`jsCode()` 恒 null、`jsStatus()` 返回状态码，另带 `statusCode()` / `responseSnippet()` 两个访问器（截断上限 `RESPONSE_SNIPPET_CHARS = 200`，对齐 Node 的 `String(text \|\| '').slice(0, 200)`）。既有 catch 面一个都不用改；SPI 的 javadoc 补了「非 200 请抛 `HttpStatusException`，抛别的 `RuntimeException` **不会失败**、只是那两个字段在日志里缺席」 |
| 225 | `deployer-routes-golden.json` 有 **5 例**受 409 影响：`deployModeCaseInsensitive` / `deployIncrementalNoBaseline` / `deployIncrementalWithBaseline` / `deployIncrementalBaselineThrows` 从 200 变 **409**，`deployIncrementalBaselinePopulated` 仍 200 但 `baselines` 只剩 `{hg-remote:"服务器实际数据"}` | 夹具 `DeployerRoutes.neo4jReader()` 抛的文案是自己写的（`Neo4j 基线读取失败`），而生成器 `dump-deployer.js:1154` 写的是另一句 ⇒ 409 的 message 逐字对不上 | 夹具文案改成 **`Neo4j 基线读取未移植`**（与生成器同源），`ServerBaselineReaderTest.java:108` 同步改。⚠ 这次是「跑绿先怀疑夹具」的**反面**——夹具自己就是错的期望值：409 的 message 由「逐目标明细」拼成，其中 `remote` 那一段**直接取 reader 抛出的 message**，夹具写什么就进 golden 什么。⇒ 凡是「异常 message 会拼进响应体」的夹具，文案必须与生成器**共用同一个字符串**，不能各写一份。另记一条 golden 事实：409 那几例的 `randomCalls` 恒为 **0** ⇒ fail 发生在 `newDeployId()` 之前，响应体里也就没有 `deployId` |
| 226 | hugegraph / milvus 两条隧道的 `singleton` 段与 golden 有一处偏离：上游 `2762ce2` 只给 `neo4j-ssh-tunnel.js` 加了 `tunnel.server.listening` 存活校验，另两份仍是 `if (tunnel) return url` | 照抄就把同一个失效模式（SSH 被静默断开后本地监听已关 ⇒ 旧地址指向没人监听的端口 ⇒ `ECONNREFUSED`）在另两个通道上留着；改成三通道统一又会让 golden 变红 | 登记为**刻意偏离**，并用「**变换 golden**」而不是「写死 Java 的期望」钉住：`SshTunnelsTest.withLivenessRebuild(golden)` 把「第二次 ensure 直接命中单例」改写成「先销毁再重建」（`net` 插 `server.close` + `probe` + `listen`，`ssh` 插 `client.end` + `connectCfg`），只对 `hugegraph` / `milvus` 生效。⚠ 这个变换**自带过期提示**：Node 哪天给另两份文件补上存活校验，golden 就变成三轮，变换会多插一轮 ⇒ 断言变红，提示删掉该方法（`01-module-mapping.md` §6 同步登记） |
| 227 | `extract-routes-golden.json` 的 `logs` 段只有 **8 行 / 5 个用例**（`llmRouteMissingIs503` 1、`allChunksFailedIs502` 2、`allFailedMessageUsesFirstError` 2、`allFailedWithoutErrorText` 2、`extractorRejectionPropagates` 1），且只有两种消息：`org-graph 请求失败`（5）、`文档抽取全部失败`（3） | 若在 `ExtractRoutes.invokeProgress` 里也调 `OrgGraphRequestLogs.failure`，`/extract-progress` 那几个用例会多出 Node 侧不存在的行 ⇒ golden 变红，且红得像是「Java 多打了日志」 | 生成器的 `console.error` 打桩**只包住 POST `/extract`** ⇒ `invokeProgress` 刻意**不**记失败行。⚠ 顺带钉住两条 golden 事实：`org-graph 请求失败` 那几行**没有 `requestId` 键**（生成器不经过 HTTP 层，`req.requestId` 是 `undefined` ⇒ 被 `JSON.stringify` 丢掉，Java 侧靠 `AppLog.Fields.putIfPresent` 对齐）；`allFailedWithoutErrorText` 的 `文档抽取全部失败` **没有 `firstError` 键**（同理）。⇒ `ExtractHarness` 因此多一个组件 `AppLogger routeLog`（只收 error 级的 org-graph logger，追加进同一个 `logs`），让对拍走的是**生产那段渲染代码**而不是另写一份期望。**golden 覆盖不到的那部分**（warn 分支、带 `requestId` 的行、`code` 回落 `ORG_GRAPH_ERROR`、`asset` 兜成空串）由 Java-only 的 `server/web/OrgGraphRequestLogsTest`（10 例）补，见 §2 |
| 228 | `AppLog` / `AppLogger` 在 Node 侧**零测试覆盖**（`tests/` 下没有 `logger.test.js`），而它的行格式是 golden 逐字比对的契约 | 没有对拍语料能兜住它：改一个空格、换一个键序、多写一个 null 键，红的是**十几个别的类**，排查成本极高（`eraseVolatile` 只擦时间戳 / stack / durationMs，**键序与空格擦不掉**） | 新增 **Java-only** 的 `core/logging/AppLogTest`（**20 例**）把口径钉死：行格式与级别左对齐宽度、meta 为空时行尾不留空格、模块名空 → `app`、级别阈值与 `silent` / 非法级别回落、`installLevel` 只换级别不顶掉 sink、12 个凭据键脱敏 + 3 个用量键**不**脱敏、嵌套脱敏、300 字截断 / 20 项折叠 / 3 层折叠、`errorFields` 四键序与「裸 `Error` 不带名字前缀」、`putIfPresent` 丢键 vs `put(null)` 留键、`timer` 的 `durationMs` 恒排第一且可被覆盖。⚠ 两条注入坑：① 时钟要用 `clock::get` 而**不是** `clock::getAndIncrement`——同一个 logger 连打两行时后者会让第二行时间戳 +1ms，多行断言全红；② `AppLogger.timer()` 走的是 `System::currentTimeMillis` 而**不是** `AppLog.Runtime` 的注入时钟（对齐 Node 的 `Date.now()`），要固定 `durationMs` 必须走 `timer(LongSupplier)` 重载 |

> ⚠ **环境记录（不是缺陷）**：`NodeParityTest` 的 6 例本轮**整组跳过**（surefire 报
> `Tests run: 0`），因为 Node 仓从 `/lqh/code/graph-builder` 挪到了 `/lqh/code/temp/graph-builder`，
> 而 `resolveDataDir()` 是从 cwd **逐级向上**找 `<ancestor>/graph-builder/data`。
> 要跑它请显式指定：`mvn -B test -Dgraphbuilder.parity.dataDir=/lqh/code/temp/graph-builder/data`。
> 本轮的 server 用例数（**384**）因此**不含**那 6 例，与 README 里「358 通过 + 6 跳过 = 364」
> 那组旧数字**不可直接相减**比对。

### 7.26 运行期实测：向量缓存落盘 `OutOfMemoryError`（本机 4GB 内存）

上游同步轮之后在**本机实跑部署**时撞到的第一个运行期缺陷。它不是对拍发现的——golden 的
`cacheFile` / `cacheKeys` 比的是解析后的内容，几百 MB 的中间字符串在语料里完全不可见。

| # | 问题 | 影响 | 修法 |
| --- | --- | --- | --- |
| 229 | **向量缓存落盘把整份 JSON 拼成一个 String**：`EmbeddingService.flushDiskCache` 照搬 Node 的 `fs.writeFileSync(CACHE_PATH, JSON.stringify(...))`，而上限是磁盘 50000 条 / 内存默认 20000 条，1024 维单条 JSON 约 21KB ⇒ 字符串几百 MB，`StringBuilder` 每次扩容还要再复制一份（峰值是文件体积的 2~3 倍）。**同一台机器上那个救命开关还是死的**：`EMBEDDING_CACHE_MAX_ENTRIES` 既不在 `modelEnv` 的固定映射里，也不在 `application.yml` 的 `provider-keys` 直传表里 ⇒ 恒用默认 20000 条（与 #145 同一类「yml 少绑一个键就静默降级」） | 本机实测（4GB 内存 ⇒ JVM 默认最大堆约 930MB）：部署跑到向量化结束、`GraphDeployer.deployGraph` 调 `flushDiskCache` 时 `OutOfMemoryError: Java heap space`，栈顶是 `Json.appendStringify` → `StringBuilder.append` → `Arrays.copyOf`。部署线程（`deploy-2`）直接死掉，前端只看到进度停住；缓存写不出来 ⇒ 下次部署**全部向量重算**，再炸一次 | ① **落盘改成逐条流式写**（新私有方法 `writeCacheFile`）：`{` + 每条 `Json.quote(key) + ":" + Json.stringify(value)` 用逗号相连 + `}`，写进 `<cache>.tmp` 再 `Files.move(REPLACE_EXISTING)`。产出字节与 `Json.stringify(payload)` **完全相同**（对象分支本来就是这个形状），由 Java-only 的 `EmbeddingRoutesTest.flushWritesSameBytesAsStringify` 用参考渲染器复算盘上字节钉住。⚠ `tmp + move` 不是可选项：流式写的窗口是**整个写过程**，半份 JSON 会被 `loadDiskCache` 静默当空缓存（本仓 `ReviewStore` 已有同款写法）。② `EMBEDDING_CACHE_MAX_ENTRIES` 补进 `provider-keys` 直传表，`ServerConfigurationWiringTest.ymlBindsNodeStyleEnvNames` 断言它真能走到 `EmbeddingService.memCacheLimit()`。③ `scripts/dev-up.sh` 支持 `JAVA_OPTS` 透传；文档给出经验公式「条数 × 29KB × 1.4 < -Xmx」与小内存机器建议值 3000~5000（Node 侧对 1g 容器的建议是 2000~3000，见 `tools/embedding-service.js` 的注释）。⚠ **常驻堆没有一起降**：Java 的向量是装箱 `DoubleNode`，单条常驻约 29KB（Node 的紧凑 double 数组约 8KB），真要追平 Node 的内存占用得换缓存的表示，而 `ArrayNode` 出现在 `embedTexts` 的返回值与 golden 里 ⇒ 属另一个量级的改动，先用条数上限兜住 |

### 7.27 上游同步轮 2（Node 侧 3 个 commit：`7b1d6c1` / `935125f` / `d4dfe35`）

移植基线是上一轮的上游 HEAD `2762ce2`；本轮把此后新增的 3 个 commit **依次**合进 Java（上游 HEAD 即 `d4dfe35`）。三个 commit 的主题、2 个新模块的映射行与 4 条刻意偏离见`01-module-mapping.md` §4 / §5 / §6；HTTP 面的唯一变化（`/deploy-preview` 的 `targets[].content`）见 `02-api-contract.md` §2.7.3；三个新 env 的配置口径见 `04-integration-guide.md` §7。这里只记**对拍面**。

**3 个 commit 里只有 1 个真的改了行为**：`7b1d6c1`（闭合校验升级为内容级 + 增量预演内容体检，上游 19 个文件 / +2174 行，新增 `property-registry.js` 与 `content-check.js` 两个模块）。`935125f` 只改了 `docker-compose.yml` / `deploy/k8s/*.yaml` / `.env.example` 里的**建议值**（`HUGEGRAPH_CLEAN_BATCH` 1000 → 500、`BUILDER_AGENT_MAX_ITERATIONS` 25 → 20），**两侧的代码默认值都没动** ⇒ Java 侧只落一行配置样例（`config/config.yml.example` 第 8 节）；`d4dfe35` 是 `.env.example` 的章节重排，逐行核对后**没有任何新键** ⇒ Java no-op。两条的理由都登记在 `01-module-mapping.md` §6，不在这里重复。

**golden 重刷了 3 份**。⚠ 生成器**仍然在仓外**：`/tmp/gbpar/parity/`（31 个脚本，`README.md` / `data` / 两个模块目录都是指向本仓的 symlink），它是 §7.25 取回的那份副本`/lqh/code/java/graph-builder-java/parity/` 的工作拷贝。README 与本文开头那句「`parity/` 已删除 ⇒ 不能重刷 golden」**在两轮上游同步里都是失真的**，见本节末尾。

| golden | 变化量 | 起因 |
| --- | --- | --- |
| `graphbackend-golden.json` | +6579 / −417 行 | `7b1d6c1`：闭合校验多读四类内容 ⇒ `neo4jDeploy` 每例的语句数与调用数上升（`deployFullHappy` / `deployClosureFailed` 都是 37 → **45** cyphers、42 → **50** calls）；`hgDeploy` 多出「Scene 先清后写 / 关系边整表重建 / 端点身份校验」的请求 |
| `deploy-golden.json` | ±66 行 | `7b1d6c1`：`treeRows` 每段多 `edgeFieldKeys`、`sceneRows` 每行多 `title`、`closure` 段多内容期望 |
| `deployer-routes-golden.json` | ±14 行 | `7b1d6c1`：5 个 preview 用例的 `targets[id]` 多 `content`，`baseline` 多 `raw` |

⚠ **用例条数一条未变**：`graphbackend-golden.json` 的 `caseCounts` 与上一轮逐字节相同（B 76 / C 23 / D 49 / E 29 / F 24 / G 5 / H 27 / I 6 / I-2 42 / 契约 5），`deploy-golden.json` 仍是 45 段闭合 + 14 段树行 + 19 段场景行 + 10 段向量行 + 11 段素材 + 9 段基线。其余 **28 份** md5 未动。⇒ 本轮所有变化都是「同一条用例里多了语句 / 多了键」，**没有**新增或删除用例；这也是「条数守卫」（`assertSectionSize` / `assertSectionCovered`）本轮一次都没响的原因。

**上游新增测试在 Java 侧的落点**：

- `tests/graph-content-check.test.js`（209 行 / 9 例）→ **2 个新测试类**：`core/backend/ContentCheckTest`（9）+ `PropertyRegistryTest`（3），非 golden 的行为测试，夹具逐条对应（判据见 `01-module-mapping.md` §7）
- `tests/hugegraph-backend.test.js`（+180 行）→ 只有 `computeOrphans` 那一例单独补进 `HugeGraphBackendTest`（纯函数、golden 覆盖不到入参组合）；其余 6 例是「篡改 `readEdges` 返回值 → 断言 `HG_CLOSURE_FAILED` 的文案」，在 Java 侧由`HgSimulator` + 重刷后的 golden 覆盖
- `tests/graph-backend-closure.test.js`（+157）/ `tests/neo4j-backend-deploy.test.js`（+48）/ `tests/org-graph-deploy-preview.test.js`（119）→ **全部由 golden 覆盖**，无需新写（语句序列与响应体都是逐字节比对）
- `tests/quality-pipeline-routes.test.js`（+53，改临时目录夹具）→ Java 本来就用 `@TempDir` + `DATA_DIR`，无需改动；上游为此新增的 `ORG_GRAPH_ASSETS_DIR` / `ORG_GRAPH_REGISTRY_PATH` **不移植**（`01-module-mapping.md` §6）
- 上游的 `docs/incremental-refresh-closure-design.md`（324 行 / 11 节设计方案）→ **未整篇搬运**。它是「这次要做什么」的设计稿，做完之后有长期价值的只有口径部分，已折进`01-module-mapping.md` §4 的两行映射（`PropertyRegistry` / `ContentCheck`）、§6 的 4 条偏离、`04-integration-guide.md` §7 的 3 个 env 行，以及两个新类的 javadoc。本仓 docs 只有 00–04 且编号连续，为一份上游设计稿单开 05 不划算

**5 处假驱动升级**（`parity/dump-graphbackend.js` + Java 侧镜像；不改主代码，只改「假装是数据库」的那一半）。这是本轮最花时间的一段：上游给闭合校验加了 4 类新读回语句，而假驱动不认识它们，于是**重刷出来的 golden 整体退化**——见 #230。

1. **`hgSimulator` 补边的 `elementMap`**：`g.E()…elementMap()` 此前落在 `matchVertices` 分支 ⇒ 恒空数组。新增分支解析 `hasLabel("A","B",…)` 多标签（新 `HAS_LABELS` 正则）+ `graph_id`，返回 `{id: label|outV|inV, label, outV, inV, …properties}`
2. **夹具失真修正**：`deployEmbedded()` 第二条素材的 `sceneType` 从 `'description'` 改成 `'查询'`。真实管线的素材由 `scenes[]` 展开（`tools/scene-text-exporter.js:47`），同一场景不可能有两种类型；而 `buildHugeGraphRows` 的 Scene 顶点是**首素材胜出**、`buildExpectedContent` 是**末素材胜出** ⇒ 混用会让所有 deploy 用例恒失败（#231）
3. **neo4j 假驱动新增 8 类语句**（`neoClassOf`，⚠ 顺序有意义：`AS badText` 必须先于 `AS bad`，三条 `count(…)` 必须先于通用 `RETURN count(`）：`textAnchorBad` / `sceneAnchorBad` / `dimBad`（`size(t.embedding) <> $dim`）/ `sceneTitles` / `nodeTitles` / `sceneFields` / `edgePairs`（`WHERE type(r) IN [`）/ `closureTexts`（分页分支内的 `t.text AS text ORDER BY t.id`）；`neoRecords` 另加三条具名计数 `{bad:N}` / `{badText:N}` / `{n:N}`（`wrapNumbers=true`）
4. **新增 `contentQueues(expected)`**：从期望反推 5 个分页队列 + 三条计数恒 0，spread 进 `closedFake` 的 `fake`。⚠ `sceneFields` 的 `leaf_key` 在期望里没有时必须**显式给 null**（Bolt 读不存在的属性返回 null，Java 的 `putRaw(null)` 写 `"leaf_key":null`，两侧才一致）
5. **`countQueue` 的边属性计数改走写入侧 `tree.edgeProps`**：`7b1d6c1` 之后 `expected.edgeProps` 会先按 `tree.edgeFieldKeys` 把模板字段全补 0（9 键），用它反推会多塞 2×N 个计数、把后面所有 `scalar()` 错位（#233）。签名改成 `countQueue(expected, steps, leafRowCount, edgeProps)`

升级后的语句覆盖**超过**上游 HEAD 之前那一轮：hgDeploy 的 7 个 deploy 用例全 `ok=true`，neo4jDeploy 只剩 `deployClosureFailed`（本该失败）与 `deploySceneMetaStrict`（严格模式）两条报错用例。

| # | 问题 | 影响 | 修法 |
| --- | --- | --- | --- |
| 230 | **对拍假驱动没跟上上游的新读回语句**：`7b1d6c1` 给闭合校验加了标题 / 场景字段 / 文本 / 端点四类读回，而 `dump-graphbackend.js` 的假驱动不认识它们，一律回「记录里没有字段 bad」这类错误 | **重刷出来的 golden 是错的期望值**，比不重刷更危险：`neo4jDeploy.deployFullHappy` 从 37 条语句的成功用例退化成 27 条即报错，`hgDeploy` 6 个 deploy 用例**全部**变成闭合失败。表面看像「Java 实现没跟上上游」，实际是「Node 侧的假数据库没跟上上游」——两侧都不写库，谁也没法用真库纠正它 | 升级假驱动 5 处（见上），**先让 Node 侧自己跑出成功用例，再拿它的产物当 golden**。判据：`deployFullHappy` 的 `result.closure.ok` 必须是 `true`、语句数必须**不少于**上一轮（内容级校验是**加**语句而不是替换）。⚠ 通用教训：**上游每次给读回侧加语句，假驱动就得同步加分类**，否则重刷等于把 golden 清空 |
| 231 | 对拍夹具 `deployEmbedded()` 的第二条素材写着 `sceneType: 'description'`，与第一条的 `'查询'` 同属一个 `sceneId` | 真实管线不可能产出这种素材（同一场景的类型只有一个来源），但 `buildHugeGraphRows` 的 Scene 顶点是**首素材胜出**、`buildExpectedContent` 的场景字段是**末素材胜出** ⇒ 期望与实际恒差一个 `scene_type`，所有 deploy 用例恒失败 | 夹具改成两条素材同为 `'查询'`（Node 与 Java 两侧同时改）。⚠ **不改实现去迁就夹具**：两种「胜出」口径都是上游的既有行为，统一它们属于行为变更，会让真实数据上的 Scene 顶点内容跟着变 |
| 232 | `ContentCheck.compareContent(null, raw, options)` 的早退语义与 Node 不同：Java 把 `expected == null` 折成三个**空 `ObjectNode`**，而 Node 写的是 `expected && expected.texts` ⇒ 传 `null`，被 `!(x instanceof Map)` 守卫直接早退 | 空对象能过 `isObject` 守卫，于是 `compareTexts` 把**库里所有文本**都算成 `extra`（`SceneText.text 不一致=0，缺失=0，多余=2`）、`compareSceneFields` 的 `fields` 从 `{}` 变成「每字段 `{mismatch:0, missing:0}`」⇒ 预演响应体多键、`ok` 由 true 变 false。当前**不可达**（`DeployService` 用 `pvExpectedContent != null` 挡住了），但类 javadoc 明写「null 等价于没有期望，各段都判 ok」，属于**文档承诺与实现不符** | `compareContent` 内改成按 `expected == null` 传 `null`（三处），javadoc 改成「标题 / 场景字段 / 文本三段直接判 ok，HAS_SCENE 自洽性仍按库内数据校验」；新增 `ContentCheckTest.comparesContentWithoutExpected` 把 `fields == {}` 与 `extra == 0` 钉住。**这条是本轮唯一一处「实测才暴露」的主代码偏离**（新写的行为测试当场揪出） |
| 233 | `countQueue` 用 `expected.edgeProps` 反推「边属性存在性计数」的条数 | `7b1d6c1` 之后 `buildExpectedClosure` 会先按 `tree.edgeFieldKeys` 把模板声明的边字段**全补 0**（9 键），于是反推出的计数条数比写入侧多 2×N，把后面所有 `scalar()` 的取值**错位**一位（表现：边属性 `confusable_note=0/1`，实际应是 `1/1`） | 计数队列改从**写入侧** `tree.edgeProps` 反推（签名加第 4 参），Node 与 Java 两侧同步。判据同 #230：**期望侧一旦开始「补默认值」，就不能再拿它反推「实际发了几条查询」** |
| 234 | `Neo4jBackend.readGraphState` 的 scenes 行里，顶点上**没写过**的属性在 Node 侧读回是 `undefined`（`JSON.stringify` 整键省略），Java 侧写 `null` 就多一个键 | `sceneFields` / 场景读回的 golden 逐字节比对必红；更隐蔽的是它会流进预演的 `content.samples`，让「库内 `null`」与「库内没有这个属性」在前端看起来一样 | 新增私有助手 `putDefined(target, key, value)`（`null` 时**不写键**），scenes 的五个字段全部改用它。⚠ 与 `putRaw` 的分工要记牢：`RETURN n.x AS x` 拿到的是 **null**（Bolt 语义，键一定在）⇒ 仍走 `putRaw`；`elementMap()` / 顶点属性映射里**缺席**的键才是 `undefined` ⇒ 走 `putDefined` |
| 235 | `HUGEGRAPH_CLEAN_BATCH` 在 `application.yml` 里绑成 `int` 会让「未配置」变成 `0` | `GraphBuilderProperties` 的 `int` 字段缺省是 `0`，而 `0` 会被 `HugeGraphBackend.clampBatch` **抬到下限**而不是回落 Node 的默认 1000 ⇒ 宿主什么都没配，清理批量却静默变成另一个值（与 #145「yml 少绑一个键就静默降级」同一族，只是方向相反：**绑了但类型错**） | 三个新键（`CLOSURE_CONTENT_STRICT` / `CLOSURE_STRICT_LEAF` / `HUGEGRAPH_CLEAN_BATCH`）一律绑成 `String` + `putIfFilled`（空串不写进 env 视图）⇒ 未配置时该键**整个缺席**，core 的 `envInt(…, 1000)` 正常回落。`ServerConfigurationWiringTest.ymlBindsNodeStyleEnvNames` 加 3 条断言钉住「env 名真能走到属性」 |

> ⚠⚠ **`parity/` 的存放位置现在是本项目的一个真实风险**（README 与本文件开头都写着「已删除」）。两轮上游同步都证明：只要 Node 侧还在演进，golden 就**必须**能重刷，而重刷依赖那 31 个脚本 + 它们对假驱动的持续维护（#230 就是维护断档的直接后果）。目前的现实是——脚本躺在 `/lqh/code/java/graph-builder-java/parity/`（§7.25 取回的副本，非 git 仓）与 `/tmp/gbpar/parity/`（本轮升级过的工作拷贝，**`/tmp` 不持久**）两处，两份已经不同步（`dump-graphbackend.js` / `dump-deploy.js` / `build-binary-fixtures.js` 有差异），**仓内一份都没有**。建议二选一：① 把升级过的脚本同步回那份副本并在本节记下路径与 md5；② 承认现实，把 `parity/` 重新纳管进本仓（README 的「已删除 / 不能重刷」整段随之改写）。在做出选择之前，本节所有重刷命令都只在**这台机器、这个 `/tmp`** 上可复现：

```bash
cd /tmp/gbpar          # 目录内的 README.md / data / graph-builder-{core,server} 都是指向本仓的 symlink
NR=/lqh/code/temp/graph-builder
node parity/dump-deploy.js --node-repo=$NR --work-dir=/tmp/gbw-n2-deploy --out=/tmp/new/deploy-all.json \
  --core-out=/tmp/new/deploy-golden.json --routes-out=/tmp/new/deploy-routes-golden.json
node parity/dump-graphbackend.js --node-repo=$NR --out=/tmp/new3/graphbackend-all.json \
  --core-out=/tmp/new3/graphbackend-golden.json
node parity/dump-deployer.js --node-repo=$NR --work-dir=/tmp/gbw-n2-deployer \
  --core-out=/tmp/new/deployer-golden.json --server-out=/tmp/new/deployer-routes-golden.json
```

> 本轮**既有漂移**（与本次改动无关，不要顺手「修」）：`extract-routes-golden.json` 的 `logs` 里有真实墙钟时间戳泄入（非确定性）、`graphextractor-golden.json` 的仓内版本被上一轮的后处理脚本改过（与新生成的产物不等价）、`golden.json` 依赖真实 `data/`（默认排除）。三者的判据见 #219 / #221 / §7.25。

### 7.28 上游同步轮 3（Node 侧 3 个 commit：`b840d5e` / `e8ff8d2` / `4c13a11`）

移植基线是上一轮的上游 HEAD `d4dfe35`；本轮把此后新增的 3 个 commit **依次**合进 Java（上游 HEAD 即 `4c13a11`）。三个 commit 全部围绕**同一件事**：HugeGraph 整库清理在真实 33k 顶点库上超时。映射行与刻意偏离见 `01-module-mapping.md` §4 / §6；三个配置口径见 `04-integration-guide.md` §7、`config/config.yml.example` 第 8 节与 README 快速开始。这里只记**对拍面**。

| commit | 主题 | 上游改动 | Java 落点 |
| --- | --- | --- | --- |
| `b840d5e` | 清理批默认值 1000 → **100** | `tools/graph-backend/hugegraph-backend.js:266` 的 `envInt('HUGEGRAPH_CLEAN_BATCH', 1000)` → `100`；`docker-compose.yml` 与 `deploy/k8s/graph-service-config.yaml` 的**建议值** 500 → 100 | `HugeGraphBackend` 的 `clampBatch(envInt("HUGEGRAPH_CLEAN_BATCH", 100d), 1000d)`。本仓没有 compose / k8s 清单 ⇒ 那两处建议值改落 `config/config.yml.example` |
| `e8ff8d2` | 同步实测数据（**纯文档，零行为改动**） | `.env.example` + `docs/hugegraph-milvus-design.md`：把「单批 1000 会超时、500 稳定」换成「实测（33k 顶点库）100≈0.3s / 300≈29.5s / 500 直接超时并整批回滚」，并把示例值 500 → 100 | 本仓没有 `.env.example` ⇒ 同一组数字落 `config/config.yml.example`、`docs/04` §7、`GraphBuilderProperties.HugeGraph.cleanBatch` 的 javadoc、`application.yml` 的行内注释与 README 快速开始（上一轮 `935125f` 写下的「建议配 500」全部按本轮重写） |
| `4c13a11` | 清理轮次上限**按数据量自适应** | `tools/graph-backend/hugegraph-client.js` 的 `dropVertices`：`maxRounds` 从静态 `50` 改成 `Math.ceil(initial / batch) + 20`，且 `const initial = …` 被**提到 `maxRounds` 之前**（顺序也是这次改动的一部分，见 #237） | `HugeGraphClient.dropVertices` 同步公式**与顺序**，javadoc 补「`initial` 必须先算」的原因 |

三个 commit 加起来上游只动了 **6 个文件 / 11 行**（3 行行为 + 8 行文档与部署清单），是三轮同步里最小的一轮；HTTP 面**零变化**（无新端点、无新响应字段、无状态码改动）。

**golden 重刷了 0 份**——三轮同步里第一次「上游改了实现，golden 却一个字都没变」。重跑了与本轮改动面相关的三个生成器（`dump-graphbackend.js` / `dump-deploy.js` / `dump-deployer.js`），产物与仓内 **5 份** golden `diff` **无输出（逐字节相同）**，`caseCounts` 也一条未变（`hgClientConfig` 24 / `hgRequest` 76 / `hgGremlinScripts` 23 / `hgBatch` 49 / `hgSchemaStatic` 29 / `hgSchemaFlow` 24 / `hgDeploy` 27 / `neo4jStatic` 6 / `neo4jDeploy` 42 / `backendContract` 5；deploy 侧 treeRows 14 / sceneRows 19 / vectorRows 10 / materials 11 / closure 45 / targets 17 / routes 14 / baseline 4；deployer 侧 resolve 15 / orchestrate 44 / tunnels 3 / steps 8 / routes 43）。其余 26 份未重跑——本轮没有任何改动能波及它们。

```bash
cd /tmp/gbpar          # 目录内的 README.md / data / graph-builder-{core,server} 都是指向本仓的 symlink
NR=/lqh/code/temp/graph-builder
node parity/dump-graphbackend.js --node-repo=$NR --out=/tmp/n5/graphbackend-all.json \
  --core-out=/tmp/n5/graphbackend-golden.json
node parity/dump-deploy.js --node-repo=$NR --work-dir=/tmp/gbw-n3-deploy --out=/tmp/n5/deploy-all.json \
  --core-out=/tmp/n5/deploy-golden.json --routes-out=/tmp/n5/deploy-routes-golden.json
node parity/dump-deployer.js --node-repo=$NR --work-dir=/tmp/gbw-n3-deployer \
  --core-out=/tmp/n5/deployer-golden.json --server-out=/tmp/n5/deployer-routes-golden.json
# 5 份产物 vs 仓内 golden：graphbackend / deploy / deployer（core 三份）
#                        + deploy-routes / deployer-routes（server 两份）→ 全部 SAME
```

⚠⚠ **但「golden 没变」不等于「行为没变」**：本轮两处真改动**都恰好落在对拍语料的盲点里**，靠 golden 一条也拦不住。

1. **H 段（`hgDeploy`）看不见清理批量**：语料的假库在清理阶段是**空的**（`initial=0` ⇒ `while (remaining > 0)` 一轮都不进）⇒ `limit(<batch>).drop()` 那条 Gremlin **根本不会发出**，批量是 100 还是 1000，产出的 JSON 逐字节相同。
2. **D 段（`dropVertices` 8 例）看不见轮次上限**：静态 `50` 与 `ceil(initial / batch) + 20` 只在「需要 **51 轮以上**才能清空」时才有区别，而语料里最大的库只有 **9 个顶点**；且 8 例中唯一跑到上限的那条是**显式传** `maxRounds: 2` 的。

⇒ 补 **2 条 Java-only 的行为测试**（都是非 golden 的），并各做 **1 次反向验证**（把改动退回去、确认测试真的会红，红的原因还要对得上）：

| 新测试 | 钉住什么 | 反向验证（退回改动后的原始报错） |
| --- | --- | --- |
| `HugeGraphClientTest.dropVerticesAdaptiveMaxRounds`（类内 22 → **23** 例） | 5100 顶点 / 批 100 ⇒ 必须跑满 **51 轮**并成功：断言 `initial=5100`、`dropped=5100`、`rounds=51`，且 51 条出站脚本**都**含 `limit(100).drop()`（批量取调用方给的 100，不是回落值 1000）。私有助手 `dropScripts(FakeTransport)` 从出站 `/gremlin` 请求体里捞脚本文本 | 退回静态 `50` → `RemoteService drop 超过最大轮次仍未清空: Scene 剩余 100` |
| `HugeGraphBackendTest.cleaningBatchDefaultsTo100`（类内 25 → **26** 例） | **先 `clean=false` 铺库、再全量部署**，收第二次部署发出的 3 条 `.drop()` 脚本：都含 `limit(100).drop()`，`get(0)` 是 `hasLabel("SceneText")`、`get(2)` 是 `hasLabel("FunctionNode")`（`CLEAN_ORDER`）；给 `HUGEGRAPH_CLEAN_BATCH=250` 时变 `limit(250).drop()`。另断言 `result.closure.ok` 为真、`result.cleaned.FunctionNode.initial > 0`——后者是「这次真删到了东西、不是又一次空库」的守卫 | 退回默认 `1000` → 脚本是 `limit(1000).drop()`，`contains("limit(100).drop()")` 断言红 |

**上游这三个 commit 没有新增或修改任何测试文件**（`git show --stat` 里 0 个 `tests/*.test.js`）⇒ 上游自己也没覆盖这两处，Java 侧这 2 条是**唯一**防线。

| # | 问题 | 影响 | 修法 |
| --- | --- | --- | --- |
| 236 | **两处改动同时落在对拍盲点**：① H 段的假库在清理阶段恒空 ⇒ 清理脚本压根不发出，`CLEAN_BATCH` 默认值 1000 → 100 对 golden **零影响**；② D 段语料最大库只有 9 个顶点、唯一触顶的用例还显式传了 `maxRounds` ⇒ 静态 50 与 `ceil+20` 对 golden **同样零影响** | 重刷之后 **0 diff**、全量 **1433 例照样全绿** ⇒ 一种很危险的假安全感（「golden 没变 = 我没改坏」）。而这两处恰恰都是**只在线上才炸**的类型：清理批 1000 撞服务端 `evaluationTimeout=30s` 整批回滚（用户看到的现象是「清理好像没生效」），静态轮次 50 在 33k 顶点库上（按 100 一批要 330 轮）必然报 `HG_DROP_INCOMPLETE`——正是 `b840d5e` 把批量降到 100 之后**才会**暴露的组合 | ① 补上表那 2 条 Java-only 行为测试，并各做 1 次反向验证（退回去必须红、且红的原因要对得上）；② **通用判据**：重刷之后若是 **0 diff**，必须追问一句「这条改动**能被语料看见吗**」——答不上来，就说明它**没有被任何对拍覆盖**，得显式补行为测试，不能拿「全绿」当验收。⚠ 这条判据与「条数守卫」（`assertSectionSize` / `assertSectionCovered`）互补：守卫只能发现**用例增删**，发现不了「用例还在、但走不到新分支」 |
| 237 | **`initial` 与 `maxRounds` 的计算顺序成了语义的一部分**：`4c13a11` 的 diff 里 `const initial = …` 被**移到 `maxRounds` 之前**，这不是单纯的公式替换，而是公式能成立的前提 | 照抄公式而**不调顺序**，`maxRounds` 会拿「还没算出来的 `initial`」算：JS 里是 `undefined` ⇒ `NaN` ⇒ `\|\|` 回落到 `Math.max(1, …)`；Java 里若先声明后赋值则是 `0` ⇒ `ceil(0/100)+20 = 20`，上限比原来的 50 **更小**，小批量下**更容易**误判「未清空」——比不改还糟。而 golden **同样看不见**（同 #236） | `HugeGraphClient.dropVertices` 里把 `countByLabel(label, graphId)` 提到 `maxRounds` 之前（与上游逐行同序），并在 javadoc 写明「`initial` 必须在 `maxRounds` 之前算，两者顺序不能换」。⚠ 另外两个口径：`Math.ceil` 用 **double** 入参（与 JS `Math.ceil` 同口径，别写成整除）；`orDefault` 保持 JS `\|\|` 的 **falsy** 语义 ⇒ 显式传 `maxRounds: 0` 也走自适应（Node 侧 `Number(0) \|\| 50` 同样回落），不是「0 = 不限」 |

> `parity/` 生成器**仍然在仓外**（`/tmp/gbpar/parity/`，31 个脚本；副本 `/lqh/code/java/graph-builder-java/parity/`），本轮 0 diff 只是说明「上游这三处改动落不进语料」，**不说明**生成器可以不要——#236 的两条新测试正是靠「重刷 + 逐字节比对 + 追问可见性」这套流程才逼出来的。存放位置的二选一建议见 §7.27 末尾，本轮**无新增差异**（三个脚本本轮都没改）。

### 7.29 上游同步轮 4（Node 侧 3 个 commit：`e6a6ce5` / `f07499e` / `e8b640e`）

移植基线是上一轮的上游 HEAD `4c13a11`；本轮把此后新增的 3 个 commit **依次**合进 Java（上游 HEAD 即 `e8b640e`）。这是四轮同步里**最大的一轮**：`f07499e` 单个 commit 就动了上游 **24 个文件 / +2838 −77 行**，给增量部署加了一整套「内容摘要基线 + 闭合对账」。映射行与刻意偏离见 `01-module-mapping.md` §4 / §6；6 个新配置口径见 `04-integration-guide.md` §7 与 `config/config.yml.example`；HTTP 面的 4 处响应字段变化见 `02-api-contract.md` 的 `deploy-preview` 段。这里只记**对拍面**。

| commit | 主题 | 上游改动 | Java 落点 |
| --- | --- | --- | --- |
| `e6a6ce5` | docs 体系重排（**纯文档，零行为改动**） | 65 files / +6445 −5175：总入口重写为六段式，新增 8 份业务模块说明 + 2 份运维专项，合并重复设计稿并删 8 份旧文档，26 张 SVG 统一到 `docs/assets`、Excel 模板移入 `docs/templates` | **本仓无对应物**（`docs/00–05` 是本仓自己的编号体系，不与上游 docs 一一对应）⇒ 只同步**失效引用**：`DeployTargets.java:146` 与 `DeployManifest` 的 javadoc 改指 `docs/modules/graph-database-sync.md` 的「部署清单」一节。理由见 #296 |
| `f07499e` | 增量部署加**内容摘要基线**与**闭合对账**（本轮主体） | 24 files / +2838 −77：新增 `content-hash.js`（93）/ `closure-hash.js`（352）/ `deploy-manifest.js`（391）/ `vector-closure.js`（215）四个基础模块；`closure.js` +302（五类检查 + 灰度）；`graph-deploy-diff.js` +125（向量四态）；`neo4j-backend.js` +224 / `hugegraph-backend.js` +183 / `milvus-store.js` +159（对账与清单指纹）；`property-registry.js` +72；前端 `orgGraph.ts` +78 / `AssetDetailDrawer.tsx` +79（部署进度加对账阶段）；新增 `tests/incremental-closure-hardening.test.js`（549） | **4 个新主类** `core/backend/{ContentHash 213, ClosureHash 626, DeployManifest 809, VectorClosure 405}`（core 主类 **130 → 134**）+ **17 个既有主类**改动（core 13 + server 4，其中 `DeployStepPlan` 的 hugegraph 步骤序列在 `prune` 之后插入 `reconcile`；⚠ `DeployTargets` 只改了一行注释，属 `e6a6ce5` 不计入）；前端两个文件**直接取上游原文**（本仓前端就是上游那一份） |
| `e8b640e` | 基线边数**只统计业务关系**（修「增量永久降级全量」） | 2 files / +42 −3：`deploy-manifest.js` 的边数口径收成「层级边 + `same_as` + `confusable_with`」，`tests/incremental-closure-hardening.test.js` +28 补回归 | 并入 `DeployManifest.COUNTED_EDGE_TYPES` + `countBusinessEdges`（与清单**同口径**）。⚠ 症状是「只要图里有场景，`HAS_SCENE` 锚定边就必然让回读边数 > 清单边数 ⇒ 每轮判 `baseline_count_mismatch:edges` ⇒ 增量永久降级全量」；**上一轮基线里两侧同错**，是本轮按上游 HEAD 重刷才对齐的（#292） |

**golden 重刷了 5 份**（四轮同步里最多的一次）：core 的 `deploy`（±43 行）/ `deployer`（±3）/ `graphbackend`（**+14949 / −700**）/ `vectorstore`（+22 / −11）+ server 的 `deployer-routes`（±14）。`caseCounts` **一条未变**（`hgClientConfig` 24 / `hgRequest` 76 / `hgGremlinScripts` 23 / `hgBatch` 49 / `hgSchemaStatic` 29 / `hgSchemaFlow` 24 / `hgDeploy` 27 / `neo4jStatic` 6 / `neo4jDeploy` 42 / `backendContract` 5），改的全是**既有用例的期望值内容**——上游给闭合校验加了分页哈希回读 / 向量新鲜度 / 边属性三类语句、给部署加了清单读写，语句序列与响应体因此变长。其余 26 份未重跑（本轮没有改动能波及它们）。**各段条数也一条未变**：deploy 侧 `treeRows` 14 / `sceneRows` 19 / `vectorRows` 10 / `materials` 11 / `closure` 45 / `baseline` 9，deployer 侧 `resolve` 15 / `orchestrate` 44 / `tunnels` 3 / `steps` **8** / `routes` 43 / `baseline` 4，deploy-routes 侧 `targets` 17 / `routes` 14，vectorstore 侧 `milvusNormalize` 51 / `milvusSchema` 14 / `milvusEntity` 28 / `milvusClient` 35 / `milvusPaging` 14 / `milvusStore` 57 / `contract` 20 / `embeddingPure` 66 / `embeddingFlow` 43。

```bash
cd /tmp/gbpar          # 目录内的 README.md / data / graph-builder-{core,server} 都是指向本仓的 symlink
NR=/lqh/code/temp/graph-builder
node parity/dump-graphbackend.js --node-repo=$NR --out=/tmp/n8/graphbackend-all.json \
  --core-out=/tmp/n8/graphbackend-golden.json
node parity/dump-deploy.js --node-repo=$NR --work-dir=/tmp/gbw-n4-deploy --out=/tmp/n8/deploy-all.json \
  --core-out=/tmp/n8/deploy-golden.json --routes-out=/tmp/n8/deploy-routes-golden.json
node parity/dump-deployer.js --node-repo=$NR --work-dir=/tmp/gbw-n4-deployer \
  --core-out=/tmp/n8/deployer-golden.json --server-out=/tmp/n8/deployer-routes-golden.json
node parity/dump-vectorstore.js --node-repo=$NR --core-out=/tmp/n8/vectorstore-golden.json
# 5 份产物覆盖进仓后与 Node 真值 cmp 逐字节相同
# ⚠ 产物末尾无换行，别用会补 trailing newline 的回填脚本覆盖它们
```

重刷后 `graphbackend-golden.json` 的判据（全部实测）：`grep -c '记录里没有字段'` = **0**；`"fileOk": false` = **0** / `"fileOk": true` = **42**；`neo4jDeploy` 42 例里 **27** 例带 `result`（其中 **17** 例带 `closure`、**全部 `ok === true`**，另 10 例是 pre-clean / 索引 / `readGraphState` 用例，本来就没有闭合段）+ **15** 例预期报错；`hgDeploy` 27 例里 **18** 例带 `result`（**7** 例带 `closure`、**全部 `ok === true`**，另 11 例是 config / `buildRows` / `collectCounts`）+ **9** 例预期报错；`sleeps` 只剩两条真实的（`waitIndexTimeout` 的 120×2000、`readGraphStateRetryThenOk` 的 1×1500），**没有**那条幻影 `3000`。⚠ hgDeploy 的 6 个成功部署用例仍带**既有**的 `textsHashed:false`（`g-hg:st:20002:0:undefined:0` 的 `text_kind` 期望「」实际「alias」）——**两侧一致，别动**。

**7 处假驱动升级**（`parity/dump-graphbackend.js` + Java 侧镜像；不改主代码，只改「假装是数据库」的那一半）。#230 的教训**第二次应验**：上游给闭合校验新加了三类读回语句，假驱动不认识 ⇒ **重刷出来的 golden 整体退化**。按 #230 立的规矩办：先让 Node 侧自己跑出成功用例，再拿它的产物当 golden。

1. **`EventClockDate` 的无参构造跟着 tick 走**：`super(...(args.length === 0 ? [CLOCK_BASE + clockTicks * CLOCK_STEP] : args))`。`deploy-manifest.js` 用 `new Date().toISOString()`（`rg "new Date\(" tools/graph-backend/*.js tools/graph-deploy*.js` 实测**只有它**用，blast radius 可控），而 Java 只有一套注入时钟 ⇒ 原来 Node 侧恒为 `CLOCK_BASE`（`…22:13:20.000Z`）、Java 是 `.027Z`，**必红**
2. **`runNeo` 开头 `clockTicks = 0`**：原来它在 neo4j 段内**跨用例累加**（`now` 漂到 `22:13:21.178Z` = 1178 ticks），而 Java 每例 `EventClock.reset()`。⚠ `ticks` / `durationMs` 都是 delta，不受影响
3. **`patchedSetTimeout` 改成「触发时才记账」**：`realSetTimeout((...args) => { neoSleeps.push(delay); return fn(...args); }, 0, ...rest)`。`withTimeout(…, 3000)` 是 `Promise.race` + `.finally(clearTimeout)`，那 3000ms 定时器**从不触发**；按注册记账会塞一条 Java 永远复现不了的幻影 `sleeps:[3000]`（Java 用 `Future.get(timeout)`，见 `01-module-mapping.md` §6 偏离 ⑦）
4. **`ORG_GRAPH_MANIFEST_PATH` 指向 tmp + 每例清空**：Node 仓在本沙箱是**只读挂载** ⇒ 写 L1 清单 `EROFS` ⇒ `fileOk` 恒 false；且用例间互相污染（`source` 从 `missing` 变 `file`）
5. **`neoClassOf` 新增两类归类**：`WHERE t.id IN $ids` → `freshness`（放 `dimBad` 之后）；SKIP 分支**最末尾**加 `^MATCH \(n:(\w+) \{graph_id:\$gid\}\) RETURN n\.id AS id` → `hash<Label>`（`hashFunctionNode` / `hashScene` / `hashSceneText`）。⚠ **必须排最后**：`readGraphState` 的 `pageNodes` 也是这个开头，靠 `n.biz_id AS biz_id` 才分得开（哈希白名单里永远没有 `biz_id`），放前面会砸掉 `readGraphStateShapes` / `readGraphStateRetryThenOk`
6. **`contentQueues(expected, vectorRows)` 扩四组队列**：新增 `hashFunctionNode` / `hashScene` / `hashSceneText` / `freshness`。`hashRows(label, map)` 用 `closureHash.actualHashFields('neo4j', label)` **逐字段显式建行**（缺的一律给 `null`——Bolt 读不存在的属性就是 null，`content-hash.normalize` 里 null ≡ undefined），`__propKeys` 给 `propertyRegistry.allowedPropKeys('neo4j', label)` 全集 ⇒ `countExtraProps` 恒 0；`freshness` 直接回期望里的 `embedding` ⇒ 余弦 1 ⇒ pass
7. **`edgePairs` 行加 `props`**：`props: nullify(expected.hashRecords.edges.get(key) || {})`。假 driver 的 `record.get()` 对**未知字段抛错**（`记录里没有字段 props`），不给就整个部署当场失败。配套新增模块级 `nullify()`（`undefined → null` 深拷贝，绕开 `clone()` 的 JSON 往返丢键），`sectionNeo4jDeploy` 开头补 `property-registry.js` / `closure-hash.js` 两个 require

**Java 侧镜像了 5 处**（`Neo4jBackendDeployTest` / `HugeGraphBackendTest`）：`putContentQueues` 扩成三参 `(fake, closureExpected, vectorRows)`、`edgePairs` 行加 `props`、新增 `freshness` 队列与私有助手 `hashRows(label, records)`（走 `ClosureHash.actualHashFields` + `PropertyRegistry.allowedPropKeys`）、`FakeNeo4j.classOf` 同步两类归类、`runNeo` / `runDeploy` 开头 `resetManifestFile()`。⚠ Java 侧那条正则常量**必须写全 `n:` 前缀**（`Pattern.compile("^MATCH \\(n:(\\w+) \\{graph_id:\\$gid\\}\\) RETURN n\\.id AS id")`），漏写 `n:` 当场 **14 例红**。

**用真值重刷揪出 3 处主代码偏差**（#292），本轮修的是第 3 处：

| 偏差 | 症状 | 修法 |
| --- | --- | --- |
| `DeployService.previewEmbeddingStatus()` 兜底状态编错（上一轮修） | 预演的 `targets[].manifest` 的 `embeddingKey` / `model` / `dim` 与真值不同 | 兜底实例按 env 现造，与 Node 的模块级 `embeddingStatus()` 同源 |
| `DeployClosure.Expected.json()` 少 4 个键（上一轮修） | `expectedOut` 逐字节比对红 | 补齐 4 键（`actual` 侧另走 `ActualSide` 旁路，见 §6 偏离 ③） |
| **`embeddingFingerprint(null)` 指纹退化**（本轮修） | `hgDeploy.deployIncremental` 的 `manifest.currentKey` / `previousKey` **全错** | `HugeGraphBackend` / `Neo4jBackend` 各加一个 `private final EmbeddingService statusFallback`（构造器里 `new EmbeddingService(null, this.env, null, null)`）+ 私有 `embeddingStatus()` 兜底（HG 3 处 / Neo4j 2 处） |

第 3 处的根因值得单记：Node 的 `embeddingFingerprint()` **永远**调模块级 `embeddingStatus()`（读 `process.env`），与「有没有注入 embedding 实例」**无关**；Java 原来写的是 `embedding == null ? null : embedding.embeddingStatus()`，传 null 时指纹退化成 `sha16("undefined|undefined|NaN|undefined")` = `84a683ee2c5d008c`，而真值是 `sha16("siliconflow|Qwen/Qwen3-Embedding-4B|1024|openai")` = `8d49ffb87464115e`。⚠ **兜底只覆盖「取状态」**：`verifyEmbeddingConsistency` 仍要求真注入（它要打模型端点），那条差异保留在 `01-module-mapping.md` §6。

**上游新增测试在 Java 侧的落点**：

- `tests/incremental-closure-hardening.test.js`（**573 行 / 21 个 `test()`**，`f07499e` 新增 549 + `e8b640e` 补 28）→ **1 个新测试类** `core/backend/IncrementalClosureHardeningTest`（**21 例 / 947 行**，非 golden 的行为测试）。⚠ 是 **21 : 21 的 1:1 对位**（不是「30 个里挑 21 个」），夹具逐条对应，方法名沿用上游 `test()` 的语义
- `tests/hugegraph-backend.test.js`（+4）/ `tests/hugegraph-schema.test.js`（±2）/ `tests/neo4j-backend-deploy.test.js`（+4）/ `tests/org-graph-deploy-progress.test.js`（±2）→ **全部由 golden 覆盖**，无需新写（语句序列与响应体都是逐字节比对）

**全量连续三轮 `mvn -B -o test -pl graph-builder-core,graph-builder-server` BUILD SUCCESS、0 失败**：core **1374** 例 / server **657** 例 = **189 类 / 2031 例**（core **134** 主类 / **132** 测试类 + server **83** 主类 / **57** 测试类），**2026-11-16** 实测。

| # | 问题 | 影响 | 修法 |
| --- | --- | --- | --- |
| 290 | **#230 的教训第二次应验：对拍假驱动又没跟上上游的新读回语句**。`f07499e` 给闭合校验加了三类新语句（分页哈希回读 `MATCH (n:<Label> {graph_id:$gid}) RETURN n.id AS id, … SKIP $skip LIMIT $limit`、向量新鲜度 `WHERE t.id IN $ids`、边属性 `properties(r) AS props`），`dump-graphbackend.js` 的假驱动一条都不认识 | 拿上游 HEAD 重刷 ⇒ **重刷出来的 golden 是「错的期望值」**，比不重刷更危险：`neo4jDeploy` 的部署用例因为 `record.get('props')` 抛「记录里没有字段 props」**当场整例失败**，`hashes.*.missing` 全中、`idSetsClosed=false`。表面看像「Java 实现没跟上上游」，实际是「Node 侧的假数据库没跟上上游」——**两侧都不写库，谁也没法用真库纠正它** | 升级假驱动 **7 处** + Java 侧镜像 **5 处**（见上），仍按 #230 的规矩：**先让 Node 侧自己跑出成功用例，再拿它的产物当 golden**。**判据四条**：① `grep -c '记录里没有字段'` 必须为 **0**；② `closure.ok` 必须 `true`（`neo4jDeploy` 17 例 / `hgDeploy` 7 例全中）；③ 语句数**只增不减**（内容级校验是**加**语句）；④ `caseCounts` 一条未变（变了就是用例增删，另说）。⚠ 与 #230 的差别：那轮是**计数类**读回不认识，这轮是**内容类**读回不认识 + 假 driver 对未知字段**抛错**而不是回 null ⇒ 退化更彻底（整例失败而不是只漂几个字段） |
| 291 | **`parity/` 生成器「已删除 ⇒ 不能重刷」这句话第四次被证伪**：README / `docs/03` 开头那段仍写着「删除 `parity/` 后实测 1469 用例全绿」，读起来像生成器已经不在；实际 `/tmp/gbpar/parity/` 有 31 个脚本、**本轮真的重刷了 5 份 golden** | 接手的人若信了那句话，遇到「上游改了实现」只会去手改 golden（等于自己造期望值），或者干脆不重刷（等于对拍面停在三轮之前）。⚠ 还有第二份**过期副本** `/lqh/code/java/graph-builder-java/parity/`（不在 writable roots），本轮起它对 `dump-graphbackend.js` 已与 `/tmp/gbpar/` 那份**不同步** | 台账里**每次都重记一遍**「生成器在哪、这轮刷了几份、判据是什么」（§7.27 / §7.28 / §7.29 各一段），并把重刷命令连 `--node-repo` / `--work-dir` / `--core-out` / `--server-out` 全参数写进代码块，可复制执行。⚠ 那份过期副本要么同步、要么在台账写明「已过期」——本轮选**写明**（同步需要 escalation 且它对另外 30 个脚本仍是好的） |
| 292 | **「用 Node 真值重刷」这件事本身揪出了 3 处主代码偏差**（`previewEmbeddingStatus()` 兜底状态编错、`DeployClosure.Expected.json()` 少 4 个键、**`embeddingFingerprint(null)` 指纹退化**）。第 3 处的根因是 Node 的 `embeddingFingerprint()` **永远**调模块级 `embeddingStatus()`（读 `process.env`），Java 却写成 `embedding == null ? null : …` | 指纹退化 ⇒ `sha16("undefined\|undefined\|NaN\|undefined")` = `84a683ee2c5d008c`，真值是 `sha16("siliconflow\|Qwen/Qwen3-Embedding-4B\|1024\|openai")` = `8d49ffb87464115e` ⇒ `hgDeploy.deployIncremental` 的 `manifest.currentKey` / `previousKey` **全错**，`decideVectorRewrite` 判成 `embedding_changed` ⇒ **每次增量都全量重写向量**。线上症状是「向量库每轮都被推平」，而**部署仍然报成功** | 两个 backend 各加 `private final EmbeddingService statusFallback`（构造器里 `new EmbeddingService(null, this.env, null, null)`）+ 私有 `embeddingStatus()` 兜底，替换全部 5 处 `embedding == null ? null : embedding.embeddingStatus()`；HG 的 `dim` 顺手改成上游 `const dim = (embeddingStatus() && embeddingStatus().dim) \|\| 1024;` 的直译。⇒ **这条与 #236 互为镜像，得合起来记**：#236 是「**0 diff ≠ 没改坏**」（改动落在语料盲点），本条是「**diff 非 0 ≠ 是 golden 错**」（先假定 Java 错、去读上游源码，别急着改 golden）。**判据**：重刷出的期望值与 Java actual 不一致时，先去上游找那行**原文**，能对上原文的才算 golden 对 |
| 293 | **`Map.of(...)` 有每 JVM 随机盐 ⇒ 键序在不同 run 之间变**：`DeployManifest` 里两处参数表用了 `Map.of`，`orderedParams` 的产物键序因此不稳定 | **同一份 golden 在「2 例失败」与「15 例失败」之间完美交替**，看起来像间歇性竞态，实际是确定性的（同一 JVM 内稳定、跨 JVM 不稳定）。排查成本极高：`expected` 与 `actual` **等长**、`flat()` 之后**零字段差异** ⇒ 常规 diff 工具报「无差异」 | `DeployManifest.orderedParams` 改用 `LinkedHashMap`（插入序 = 迭代序，与 JS 对象字面量同口径）。⇒ **新立纪律：凡是要进 golden 的 `Map` 一律 `LinkedHashMap`**（`Map.of` / `Map.copyOf` / `HashMap` 都不行）。**症状识别法**：expected/actual 等长 + 逐字段零差异 ⇒ **一定是键序**，直接上 `/tmp/chardiff.py` 而不是继续看字段 |
| 294 | **harness 三处口径必须两侧同源，而这三处都不在主代码里**：① `new Date()` 要不要跟 tick；② `clockTicks` 要不要每例归零；③ `setTimeout` 记「注册」还是「触发」 | 三处任一不同源 ⇒ golden 里的时间戳 / `sleeps` 数组**系统性**偏离，且**偏离量看着像真实数据**（`22:13:21.178Z` 完全像个合法时间戳、`sleeps:[3000]` 完全像个合法退避），review 时极难发现。①② 影响 `manifest` 的 `now` / `updated_at`，③ 影响所有带超时的用例 | 三条口径按 Java 的实现反推、写进生成器：① **Java 只有一套注入时钟** ⇒ Node 侧的 `new Date()` 必须也跟着 tick（`EventClockDate` 无参构造）；② **Java 每例 `EventClock.reset()`** ⇒ `runNeo` 开头 `clockTicks = 0`；③ **Java 用 `Future.get(timeout)`、超时定时器不产生「sleep」语义** ⇒ 只在**回调真被调用**时记账。⇒ **判据**：新增一类「时间 / 退避」相关的期望值时，先问「Java 侧这个值是**谁**产生的」，再让 Node 侧的假设施**模仿那个产生方式**，而不是模仿 JS 的语言语义 |
| 295 | **清单文件的清理粒度写成了「每个 `@Test` 方法」，实际必须是「每个 golden 用例」**：首版把 `resetManifestFile()` 放在 `@BeforeEach` | 一个 `@Test` 方法里常**连着对拍好几例**（`deployIncremental` 方法里有 `deployIncremental` + `deployIncrementalNoDrift` 两例）⇒ 第二例读到第一例写下的 L1 清单，`manifest.source` 从 `missing` 变 `file`，连带 `rewriteAll` / `vector.pending` **全漂**，报错信息指向完全不相干的字段 | `resetManifestFile()` 挪到 `runNeo(script, invocation)` / `runDeploy(name, configure)` 的**开头**（这两个方法就是「一个 golden 用例」的边界）。⇒ **纪律**：凡「每个用例都要干净的**外部状态**」（临时文件、env、全局时钟），清理钩子一律挂在**驱动函数的入口**，不挂 JUnit 生命周期注解——生命周期注解的粒度是**方法**，而对拍语料的粒度是**用例**，两者不重合 |
| 296 | **`e6a6ce5`（65 files / +6445 −5175 的 docs 重排）在本仓几乎无从落地**：它把上游 `docs/` 整体重排成「模块 + 运维专项」两层，而本仓 `docs/00–05` 是**迁移工作区自己的编号体系**，两份文档树没有对应关系 | 若照搬 ⇒ 本仓会同时存在两套互不引用的 docs 树；若不搬 ⇒ 代码里指向旧路径的注释会**静默失效**（指向一份上游已删除的文档） | **只同步失效引用**：全仓 `rg` 上游被删/被移的文档路径，命中 2 处（`DeployTargets.java:146` 的注释、`DeployManifest` 的 javadoc）⇒ 改指 `docs/modules/graph-database-sync.md`（上游新路径）的「部署清单」一节。⇒ **判据**：上游的**纯文档** commit 在移植仓里的可落地部分 = 「本仓代码/配置里引用了上游文档路径的那些行」，用 `rg` 扫引用即可，**不需要**通读那 6445 行 |
| 297 | **「对话建图」整条链路的 P0 缺口**：Java 从未实现 `routes/org-graph.js:2305` 的 `proxyBuilderAgent`（8 个 `builder-agent/**` 透传端点），而前端 `/auto-build`、`BuilderAgentChat`、以及手动编辑器 `AiAssistDrawer` 的「AI 补全 / AI 对话」两个页签全部依赖它 | 只补代理 ⇒ 要连同 Python `services/builder-agent/` 一起交付；只删 `/auto-build` ⇒ `AiAssistDrawer` 三个页签都失去后端。**真正的耦合点是 `AiAssistDrawer`**：补全与对话共用 `builder-agent` session，删对话却不改它 ⇒ 抽屉整体不可用 | **整体移除（方案 C：移除对话建图、保留本地 SSE 审核并改路径）**：① 前端只删对话相关组件（`BuilderAgentChat`、`G6PreviewCanvas`）与 AI 抽屉的补全/对话页签；**保留** `AutoBuilderPage`、`auto/*`、`lib/materials.ts`、`lib/tabular.ts` 与 `/auto-build` 菜单/路由（页面改为纯文件导入驱动，深链与根路径仍落 `/auto-build`）；② `api/orgGraph.ts` 删 6 个 `builder-agent` 函数与 5 个类型；③ 后端删 `GraphBuilderProperties.BuilderAgent` 与 `application.yml` 的 `builder-agent.url`（`BUILDER_AGENT_URL` 作废）；④ **保留**本地 SSE 语义审核，端点从 `…/builder-agent/v1/sessions/{id}/audit-stream` 摘到 **`POST /api/org-graph/audit-stream`**（`AuditStreamController` / `BodyLimitFilter` 放行正则同步）。⚠ **刻意偏离 Node**：Node 仍把审核留在 `builder-agent` 前缀下；Java 侧该前缀的 8 个透传端点落 `/**` 兜底 ⇒ **404** `ORG_GRAPH_ROUTE_NOT_FOUND`。golden 删掉 6 例 503 代理场景 + 2 例 session-id 场景 ⇒ `streams` **49 → 41 例**、LLM 调用 **71 → 69**（md5 `6a6e5e68f79f90dacc5aeebec93bd5ab`、356236 字节）；路由守卫从「Node 正则对拍」改为 `assertRouteGuards()` 的精确路径 + 4 条负例（GET / 尾斜杠 / 多一段 / 旧前缀）；网关 `02-api-contract.md` §6 的 **D2 组撤销**，`builder-agent/` 前缀不再写 `location` |
| 298 | **首轮全仓死代码清理**：前端 2 个孤儿文件 + 一批无引用导出 + `@antv/g6`；Java 5 个私有方法 / 2 个私有常量 / 18 处未用 import / 14 个无调用方的 public 方法 / 4 个无消费方配置键 | `tsc`（`noUnusedLocals:false`）与 `javac` 都不报未用代码 ⇒ 死代码长期留存，误导读者以为 `intentGraphV4` 的 V4 导出/导入、`GraphDocument.nodesArray`、`NotPorted.raise` 仍在契约内；`@antv/g6` 是只被一个孤儿组件使用的重依赖 | ① 前端删 `G6PreviewCanvas.tsx`（`lib/tabular.ts`、`lib/materials.ts` 与 `extractResultToDocument/hashText/defaultForField` **保留**，`AutoBuildPanel` 仍依赖）；`orgGraph.ts` 删 `extractGraph/parseDocument/documentTriage` 及 8 个类型；`graphDoc.ts` 只删 `analyzeCandidates/applyCandidates`；`intentGraphV4.ts` 只留 `V4_CAPABILITY_KINDS/V41Registries/deriveV4NodeId/readRegistries`（`graphDocumentToV4/v4ToGraphDocument/parseScenesProp` 整条链随之删除）；② Java 删 `HugeGraphSchema.definitionCount`、`OrgDocumentGenerator.GeneratedDocument.isArrayShaped`、`GraphDocument.{nodesArray,edgesArray,hasNodeEdgeArrays}`、`GraphNode.propertyText`、`EnhanceProposals.Options.{withReport,withIds,withLlmOptions}`、`GraphAudit.AuditOptions.withModel`、`X6GraphTemplateValidator.assertTemplate`、`Neo4jNativeVectorStore.describeError`、`VectorQaMatrixWriter.tmpFile`、`NotPorted.raise`；**同时整体删除 `/generate` 端点、`core/generate/`、`GenerateService` 及四个对拍类与两份 generate golden**（详见 `02-api-contract.md` §2 统计）；③ 删 `GraphBuilderProperties` 的 `batch/batchVertices/batchEdges/maxBatch` 与 `application.yml` 同名四键（`HUGEGRAPH_BATCH_*` 仍由 core `envInt` 直读，行为不变）；④ `SshTunnels.closeAll` 补 `@PreDestroy`（此前无人调用，隧道不会在关停时释放）。**删前逐个核对**「接口实现 / Spring 回调 / Jackson getter / 路由入口」——`closeAll` 正是因 `@PreDestroy` 才保留。**判据**：`mvn test-compile` 与 `web build` 全绿；全量测试只剩 **44 处**既有 Windows 平台失败（core 13 + server 31：golden `\` vs `/`、TSV CRLF、`Path.of("   ")`、`'other' has different root`、`NodeParityTest` 1 例），与本轮无关 |

> `parity/` 生成器**仍然在仓外**（`/tmp/gbpar/parity/` 是权威副本，31 个脚本；`/lqh/code/java/graph-builder-java/parity/` 是旧副本，本轮起对 `dump-graphbackend.js` **已过期**），本轮**重刷了 5 份**。存放位置的二选一建议见 §7.27 末尾；本轮**改动了 1 个脚本**（`dump-graphbackend.js`，7 处升级，见 #290），其余 30 个未动。


## 8. 新增一条 golden

1. 在 `parity/dump-golden.js` 里加字段：一律调用 **Node 版的导出函数**，不要复刻算法
   （复刻出来的 golden 只能证明「我理解得和自己一致」）。
   确实未导出的（如 `draftContentDigest`），只复刻「组装入参」的部分，摘要本身仍调
   `orgGraph.graphDocumentDigest`。
2. `node parity/dump-golden.js` 重新生成，确认 diff 只包含你新加的字段。
3. 在 `NodeParityTest` 里加对应断言，`.as("%s …", label)` 带上文件路径，方便定位是哪份数据不一致。
4. 提交 `golden.json`。它只有 KB 量级，进版本库没有负担，且能让 CI 在没有 Node 环境时至少校验格式。

> golden 与 `data/` 是绑定的：数据变了就要重新生成。因此 `NodeParityTest` 对
> golden 里列出但磁盘上不存在的文件**跳过**而不是失败，允许两边不同步时仍能跑通其余部分。
> ⚠ 但「跳过」只覆盖**文件缺失**，覆盖不了**文件还在、内容被重导入过**：那种情况会红，
> 含时钟的期望值尤其必红（#221）。加新断言前先问一句「它依赖导入时刻吗」，依赖就别加。

> **route 级 golden** 走另一条路（§3.4）：在 `parity/fixture-tree.js` 的 `build()` 里加一份
> 资产夹具，在 `parity/drive-endpoints.js` 的 `main()` 里加一条 `scenario(results, 名字, 方法,
> 路径, 请求体, after 快照函数)`，重跑后把输出里 `body` 与 `after` 的 `JSON.stringify` 原文
> 抄进 Java 测试常量。写端点场景要连带断言落盘结果，不能只看响应体。

> **语义面与 `review-state`** 各有独立脚本（§3.5）：`dump-semantic.js` 加段落在 `main()` 里
> 往 `out` 上挂字段，`dump-review-state.js` 加场景同样调 `scenario(...)`。两者都要求
> 「先铺夹具、再 `require` 路由」（§7 #52），且期望值一律取脚本输出的**紧凑串原文**。
>
> **增强与审核面**走 `dump-enhance.js`（§3.6），加段落往 `out.edgeProperties` / `out.tasks` /
> `out.propose` / `out.reviewStore` 上挂字段，加路由场景调 `route(名字, 方法, url, body, after)`。
> 与前两个脚本的差别是它**同时写三份输出**（全量 + core 子集 + server 子集），改完要用
> `--core-out` / `--routes-out` 一起重跑，否则两个模块的 golden 会各自漂移到不同版本。
> 期望值不再抄进断言常量，而是从 `src/test/resources/parity/enhance*.json` 读，
> 比对前过一遍 `EnhanceRoutes.normalized`（归一口径见 §3.6 末段与 §7 #58）。
>
> **文档解析与源表导出**走 `dump-docparse.js`（§3.8），三份输出的写法同上。加纯函数段落往
> `out.csv` / `out.sections` / `out.sourceExcel` / `out.triage` / `out.relevance` 上挂字段，
> 加路由场景调 `route(名字, 方法, url, body, {binary, after, asset, llm})`。四条纪律：
> **二进制响应要标 `binary:true`**（否则脚本会把 xlsx 字节当 JSON 解析）、
> **导出场景要带 `after` 快照**（证明无写副作用）、**LLM 场景用 `llm:{reply,fail}` 设定桩**
> （别去动环境变量）、**新加的路径若含随机文件名先进 `DocParseRoutes` 的归一正则**。
> 本批唯一不能逐字节比的是 xlsx 容器本身，口径见 §3.8 末段。
>
> 批次 2D-2 的 **G 段**（二进制通道）加场景调 `binaryRoute(名字, 夹具名)`，它是
> `route(...)` 的一层薄封装，负责把 `fixtures/<夹具名>` 读成 base64 塞进请求体。三条纪律：
> **夹具必须是提交进仓库的那一份**（Node 与 Java 读同一份字节，现场造等于对拍两个文件）、
> **新夹具先进 `parity/build-binary-fixtures.js`**（生成器是确定的，重跑不会让 golden 失效）、
> **pdf 与 corrupt 场景按 §3.8.1 的口径断言**（pdf 双向断言「Node 500 + Java 200」，
> corrupt 只比 status 与 code）。
>
> **JS 数字口径与 SSF 渲染**走另一类载体（§3.9）：`parity/nums.js` / `parity/tables.js` /
> `parity/ssf.js` 产出的是 **TSV 语料**（一行一条「输入 → 期望字符串」）而不是场景 golden。
> 三个脚本共用 `parity/node-repo.js` 的 `arg` / `resolveNodeRepo` / `parityDir` / `write` / `key`
> （`key()` 负责把 `-0` 与 `0` 区分开，否则 `-0` 的用例等于没测）。加值往脚本的 `VALUES` 里加、
> 加格式串往 `FORMATS` 里加，然后**按 `tables.js` → `ssf.js` 的顺序**重跑
> （`ssf.js` 依赖 `ssf-table-golden.tsv`，缺文件会直接抛错）。
> 改完记得同步 `SheetJsFormatTest.GOLDEN_ROWS` 与「82 行 / 两种 kind」那两条断言（§7 #91）。
>
> **二进制夹具**走 `parity/build-binary-fixtures.js`（独立于 golden 生成器）：
> `--node-repo=` 定位 SheetJS 与 jszip，`--fixtures-dir=` 改输出目录
> （默认 `graph-builder-server/src/test/resources/fixtures`）。
> 它是**唯一**能造出某些分支的地方——删掉 `<dimension>` 逼出 refguess、用 JSZip 回patch
> hidden 标记、把合法 ZIP 截断成 corrupt（随机文本不行，SheetJS 会退回当 CSV 猜，§7 #79–#80）。
>
> **源表 ↔ 图谱映射与审核应用**走 `dump-apply.js`（§3.7），三份输出的写法与 `dump-enhance.js`
> 相同（`--out` / `--core-out` / `--routes-out` 必须一起重跑）。加纯函数段落往
> `out.sourceRows` / `out.idTree` / `out.projector` / `out.apply` 上挂字段，加路由场景调
> `route(名字, body 或 body 工厂, {after, copySessionTo, fullDocument, reset, session})`。
> 三条纪律别破：**写盘场景各自重铺夹具**（`reset` 默认 true）、**会话一律先真跑
> `/enhance/proposals`**（`ensureSession`，别手搓条目）、**新加的随机文件名先进
> `EnhanceRoutes` 的归一正则**（§7 #62）。core 侧读取入口是 `source/ApplyGolden`，
> server 侧是 `service/ApplyRoutes`。
>
> **2C 的四个生成器**（`dump-deploy.js` §3.10 / `dump-vectorstore.js` §3.11 /
> `dump-graphbackend.js` §3.12 / `dump-deployer.js` §3.13）里前三个只写 core 子集
> （那三批要么是纯内核，要么端点还是 501 桩）；`dump-deployer.js` 与 `dump-deploy.js`
> 同款一次写**两份**（`--core-out` 的 B+C 段 / `--server-out` 的 A+D+E+F 段），
> 因为它同时覆盖 `core/deploy/GraphDeployer` 与 server 的路由面。
> 加段落往 `out.<golden 键>` 上挂字段，并**同步改 `main()` 里的
> `caseCounts`**（Java 的 `assertSectionSize` 直接读它，漏改就是「golden 有用例没人管」）。
> 三条纪律：**每个 `run()` 开头把 `clockTicks` 归零**（事件时钟是全局的）、
> **注入式 fake 一律走参数而不 monkey-patch 全局**（`fetchImpl` / `httpRequest`，
> 见 §3.11.1 第 1 条的串台教训）、**新段落的 Java 侧必须在 `@AfterAll` 里同时调
> `assertSectionSize(...)` 与 `assertSectionCovered(...)`**；本轮不打算移植的用例走
> `defer(section, reason, names...)` 显式登记，别静默漏掉。
>
> **`dump-graphbackend.js` 的 I-2 段（`neo4jDeploy`）另加三条**（批次 2C-2b-2b，§3.12）：
> ① 加用例一律走 `deployCase(spec, opts, document)`，`spec.fake` 是**响应脚本**而不是响应值——
> 每类语句一个队列，耗尽回中性默认值，别手填「刚好够跑完」的长度；
> ② 想让闭合通过就用 `countQueue(...)` 从 `buildExpectedClosure` 的产物**反推**计数队列，
> 手调魔数会与行构建口径漂移；③ 换传输实现的那一层（Bolt → HTTP tx）**没有对拍基准**，
> 新增传输行为要在 `Neo4jHttpDriverTest` 里另写非 golden 自检，否则缺陷会一路溜到宿主环境
> （§7 #133 就是这么漏出来的）。
>
> **批次 3B-1 的 `dump-qualitytools.js`（§3.16）另加四条**：
> ① **`capture()` 包裹任何可能踩 `null` 的纯函数调用**——Node 侧的 `TypeError` 会让生成器
> 整个崩掉，后面的段一条都产不出来；如实记下 `{name, message}` 就是双向登记（同 #104 / #150 ③）。
> ② **`scrub` 必须递归**（数组与对象都下钻），否则错误文案里的绝对路径会让 golden 绑死机器（#150 ①）。
> ③ **段用例数一律写进 `caseCounts`**（`sectionNames` 那份列表 + `routes`），
> Java 侧的 `assertSectionSize` 直接读它，漏改就是「golden 有用例没人管」。
> ④ **Java 侧的 `@AfterAll` 同时调 `assertSectionSize` 与 `assertSectionCovered` /
> `assertPrefixCovered`**；一份 golden 被多个测试类分段消费时（H 段按 `resolve` / `fill`
> 两个前缀拆给两个类），用**前缀守卫**而不是整段守卫，否则「另一个类漏了一条」看不出来。
> 另记一条本轮的做法：**每条新用例都该能做一次反向验证**——故意破坏被测语义看它红不红。
> #150 ④ 那类「用例名与内容不符、想钉的现象压根没发生」的失效模式，
> 段大小守卫与覆盖守卫都抓不到，只有反向验证能抓到。

> **批次 3B-2 的 `dump-graphaudit.js`（§3.17）另加五条**：
> ① 想拍 Node 的**模块内私有函数**（`deriveEntityTypes` / `deriveRelationTypes`）就用
> **追加导出**——把路由文件复制进 `<work-dir>` 后 `appendFileSync` 一行 `module.exports.__derive = {…}`，
> 原件只读所以只能改副本，且这行必须在 `require` 之前写好。
> ② **异步编排的退避要变成数据**：用假 `setTimeout`（记 ms + `setImmediate` 立即触发）把
> `sleeps` 数组写进 golden，Java 侧对应注入式 `Sleeper` + `Runnable::run` 的 executor，
> 编排因此在测试里同步跑完（同 §3.13 的「注入式 fake 走参数而不 monkey-patch 全局」）。
> ③ **超长 prompt 设入库门槛**（`promptRecord` 的 150 行：全文或「行数 + 头 20 + 尾 5」），
> 否则分治路径的 golden 会膨胀到没法 review；门槛常量两侧要同一个值。
> ④ **触发昂贵路径要用最便宜的输入**：`needsPartitionedAudit` 只看计数，
> 于是「2 节点 + 1001 条平行边」就能进分治，不必真造一千个节点。
> ⑤ M 段的**输入取自 golden 本身**，所以扰动 `requestBody` 不会红（两侧一起变，同 #151）；
> 反向验证只扰动**输出**——本轮篡改 `deterministic.nearDuplicateAboveThreshold` 的
> `相似度0.89` → `0.88`，2 红 + 覆盖守卫红，还原后 md5 回到 `37adabe2834d14fc837883a6ecee8a38`。
| 252 | **相似度矩阵的前两行表头写了三个前导逗号，Node 只有两个**（批次 V3b-4，**Java 侧先红、golden 是对的**） | Node 的 `openMatrixWriter` 两行表头是 `['', '', ...items.map(...)].join(',')`（`checks.js:352` / `:355`）⇒ **两个**空单元格打头；Java 侧 `VectorQaMatrixWriter` 一度写成 `",,,"`（三个）。**这是字节级缺陷**——矩阵文件是给 v0.1 的 `similarity_matrix.py` 同款消费者读的，多一列会让整张表**列错位**、而文件照样能打开、不抛任何异常 | `VectorQaMatrixWriter` 的两行表头改成「两个空单元格 + 每个条目一列」，G 段的 `matrixWriterHeaderOnly` / `matrixWriterCsvEscapes` 两例逐字节看守（`csvCell('')` **原样不加引号** ⇒ 表头里必然出现**连续两个逗号**，写成三个立刻红）。⚠ 判据同 #250：**保序/保形缺陷只有逐字全比才抓得住**，「产物不编码」这条纪律在本批第二次兑现 |
| 253 | **13 处变异跑绿：4 条可证明等价 + 1 条 golden 结构上照不到 + 8 条夹具缺口 ⇒ 补 5 例语料 + 1 条 Java-only 断言后 9/9 转红**（批次 V3b-4 反向验证，「跑绿先怀疑夹具」累计 91 → **99**） | 第一轮 74 处只 61 RED + 13 GREEN。**4 条可证明等价（ⓒ）**：R02 `kindOf` 的空串 kind 退回列名（`normalizeConfig` 就是 `kind: str(f && f.kind) \|\| column` ⇒ 归一后永不为空串）、R09 分布循环 `j = i + 1` → `j = i`（`j == i` 立刻被「同 ID 跳过」吃掉）、R27 候选排序改 `Double.compare`（`buildDataset` 对零范数**直接抛错** ⇒ 余弦恒有限 ⇒ 比较器拿不到 NaN）、R29 `bestOtherName` 不再 `orEmpty`（`names` 由 `rec.name \|\| ''` 建 ⇒ 永不为 null）。**1 条编码盲区**：R37 `rate` 的零除保护——`JSON.stringify(NaN)` 与 `Json.jsNumber(NaN)` **都折成 `null`** ⇒ golden 逐字比**结构上**分不出 `null` 与 `NaN`。**8 条夹具缺口**：R05 / R07 / R14 / R42 / R45 / R47 / R49 / R56 ⇒ 那 8 条分支在补语料之前**无看守**，改坏了照样绿 | ① 4 条 ⓒ 都给了「按产物证明」的判据（`docs/03` §3.34 那张表），**不去改语料硬凑红**（纪律 3）；② R37 补一条 **Java-only 断言** `rateIsNullWhenNothingEvaluated`（`evaluated == 0` 时 `NearestSummary.rate()` 必须是 `null`，非 null 时必须**有限**）——⚠ 这是 vector-qa 系列**第一处「golden 结构上照不到」的变异**：凡产物要过 JSON 的量，`NaN` / `Infinity` / `-0` 三个值都得另想办法；③ 8 条缺口补 **5 例**语料（**只加不改**，C1 被 17 条用例共用 ⇒ 动它会让十几例一起漂）：`runChecksFixtureGapCorpus`（C2，一例关掉 R45 / R47 / R49 / R56）、`runChecksIntraMedianNull`（C3，R05）、`runChecksExactPairLimitBoundary`（C3 + `exactPairLimit` **恰等于** `interCount`，R07）、`runChecksSameIdEqualScores`（C4 同 ID 两条候选**等分**，R14）、`runChecksSeverityAtThreshold`（C5 `gap` **恰等于** `outlierStrongGap`，R42）。补完 `checks` 段 27 → **32** 例、`TOTAL` 704 → **709**、md5 → `029ce51d…`，重跑 **RED 9 / 13**、总账 **70 RED + 4 ⓒ / 74**。⚠ 共性判据同 #251：`ran` 必须 > 0，且**必须能说清产物哪里变了** |
| 254 | **六处文档把 `DETAIL_COLUMNS` 写成「十张」导出表，实测是 11 张 / 101 列**（批次 V3b-5 开工前侦察发现的**文档缺陷**，`Object.keys(c.DETAIL_COLUMNS).length === 11` 已用 node 跑过） | 六处：`README.md` 的目录树（`VectorQaCsvExport` 那段）与 V3b-4 交付日志、`docs/01-module-mapping.md:112`、`docs/02-api-contract.md:1845`、`docs/05-vector-qa-migration-plan.md` §7.1 与 §8.1 各一处。⚠ 「十」这个数字的真实来源大概率是 `BY_ID_COLUMNS` 的 **10 列**被混成了**表数**——`looById` 就是 `['column', ...BY_ID_COLUMNS, …]` 的展开 ⇒ 两个数字天然出现在同一个上下文里。⚠ 它虽不改变 Node 的行为，却会**反向污染实现**：照「十张」写 Java 就会漏一张表（最可能漏的是与 `duplicates` **同形不同源**的 `sharedTexts`），而 `routes/vector-qa.js:791` 的表名白名单是 **11 项** ⇒ 少一张就是**导出按钮 500**，且 K 段之前这一面**根本没有 golden** ⇒ 对拍全绿也看不出来 | V3b-5 落地时**顺手改掉六处**，并把 **11 张表的逐表列数**写进三处可反查的地方：`docs/05` §7.1 的 K 段行、`docs/03` §3.35 的「十一张表 / 101 列」逐表口径表、以及 K 段的 `csvDetailColumnsTableOrder` / `csvDetailColumnsSurface` 两例（**键序** + 101 列的 `[key, label, 有无 getter]` 三元组**逐列**钉死）+ Java-only 断言 1（`containsExactly` 十一个表名 + 逐表列数 `13, 5, 16, 13, 15, 5, 13, 8, 4, 5, 4` + 合计 **101**）。⇒ 纪律：**「N 张表 / N 列」这类计数一律现场数**（`Object.keys(...).length`），不靠记忆或上下文推断；文档里出现的每一个计数都必须能被**一条 golden 用例或一条断言反查** |
| 255 | **CSV 面的值只记 `String(v)` 会让七个值两两撞车 ⇒ 新立生成器纪律 14：一律编成 `[类型标签, 字面量]` 二元组**（批次 V3b-5，K 段的 `toCsv` / `pct` 用例） | `toCsv` 的入参要覆盖 `undefined` / `null` / `''` / `0` / `'0'` / `-0` / `NaN` / `±Infinity` / 布尔，而这些**两两之间**都有一种编码撞车：`JSON.stringify` **装不下** `undefined`（静默丢键，纪律 13 的同一成因）、`String(0) === '0' === String('0')`（数字 `0` 与字符串 `'0'` 同形）、`JSON.stringify(-0)` 给 `0`（丢符号位）、`JSON.stringify(NaN)` 与 `JSON.stringify(±Infinity)` **都给 `null`**（与真 `null` 同形）。⚠ 而 `pct` 的返回值**不是字符串**（非空值**原样**返回、数字仍是数字）⇒ 少记一个类型标签，就等于把「`pct(0)` 返回数字 `0`」与「`pct('')` 返回空串」钉成同一件事，**红线 #11 的另一半**（`pct` 折的是空串而**不是** `null`）当场失效，而 golden 看着完全合法 | 生成器加 `valueSpec(value)` / `reviveValue(spec)` **一对镜像**函数：一律编成 `[类型标签, 字面量]`，五个标签 = `undefined`（**只有一元**）/ `null`（只有一元）/ `number`（字面量走 `jsnum`，保 `-0` 与 `NaN`）/ `boolean` / `string`；`csvToCsvValueTypes` 一例把九种入参逐个过 `toCsv` 并**同时**记 `typeof` 与产物，Java 侧 `reviveValue` 还原后逐字比。⇒ **生成器纪律 14**：凡产物要同时区分「类型」与「字符串形式」的面（CSV / TSV / query string / 表单编码），值一律编成 `[类型标签, 字面量]` 二元组，**不许**只记 `String(v)`；纪律 13（`undefined` 必须显式断言）是它的**特例**。⚠ 与 G0 段的 `UNDEF` 哨兵是**同源问题、不同成因**（那边是「键存在性」，这边是「值的类型」）⇒ 两套机制并存，不要合并 |
| 256 | **4 处变异跑绿：3 条可证明等价（`pct` 在 CSV 路径上冗余 ×2 + `topk` 的得分恒非 nullish）+ 1 条测试缺口（`widen` 的副本不可变性没被看守）⇒ 补一条断言后 M03 转红**（批次 V3b-5 反向验证，「跑绿先怀疑夹具」累计 99 → **103**） | 89 处变异第一轮 **85 RED + 4 GREEN**。**3 条可证明等价（ⓒ）**：**N01** / **N02**（`BY_ID_COLUMNS.accuracy` 与 `pairs.maxRate` 两处 getter 去掉 `pct`）、**I02**（`loo.topk` 的得分把模板插值换成 `csvCell`）。**1 条测试缺口**：**M03**（`widen` 的 `List.copyOf(columns)` 换成 `new ArrayList<>(columns)`）。⚠ M03 跑绿的原因最值得记：Java-only 断言 1 只钉了**源表**（`NEAREST_COLUMNS` / `BY_ID_COLUMNS` / `LOO_BY_ID_COLUMNS`）不可变，**没钉 `widen` 抬进 `DETAIL_COLUMNS` 的那 11 份副本** ⇒ 「不可变」这个性质**只被钉了一层**，改坏了照样绿 | ① 三条 ⓒ 都给了「按产物证明」的判据（`docs/03` §3.35 那张表）：`csvCell(null)` 与 `csvCell('')` **都给空串** ⇒ N01/N02 字节级恒等；`topk[].score` **恒非 nullish**（`topList` 是 `score: round4(e.score)`，而 `rankIds` 的三种聚合 `e.max` / `e.sum / e.n` / `e.votes / aggregateK` **都是算术表达式** ⇒ 最差是 `NaN`，而 `NaN` 不是 `null`）且 JS 数字串不含 `"` / `,` / 换行 ⇒ `csvCell` 的加引号支不可达 ⇒ I02 恒等。**不去改语料硬凑红**（纪律 3）。⚠ **同一手法在 B10 上是 RED**（`evidenceText` 的 `ownScore` / `otherScore` **真的可以是 `null`**）⇒ 判据靠「入参能不能取到 nullish」，不是「看起来一样」。⚠ 但 `pct` **仍必须照抄**：`BY_ID_COLUMNS` 是**跨文件共享**定义（`evaluate.js:167` 的 `oosById` 也 `concat` 它），且「有没有 getter」本身就是 K 段钉住的契约 ⇒ V4 落地 `evaluate.js` 时这条 getter 会**在另一条路径上变得可观测**。② M03 补一段 `DETAIL_COLUMNS.forEach` 的不可变断言（`remove(0)` 与 `set(0, …)` 都要抛 `UnsupportedOperationException`），补完 **M03 RED**（连带 `columnGetAndPlainAreExclusive` / `detailLookupRejectsUnknownTable` 也红）⇒ 总账 **86 RED + 3 ⓒ / 89**、累计反向验证 **476 → 565 处**（**548 RED + 17 ⓒ**）。⚠ 共性同 #253：**性质类断言（不可变 / 有序 / 纯函数）必须逐层钉**——源表不可变 **≠** 表里那份副本不可变 |
| 257 | **两条反向验证 harness 事故：跨 turn 的后台进程被杀 ⇒ 变异体残留在源文件里；`countOf("")` 让测试 JVM 死循环 ⇒ `mvn` 永不返回**（批次 V3b-5） | ① 扫描 session 在 **#34（E07）** 处被回收，`finally` 没执行 ⇒ 那条变异体（`BOM = ""`）**留在了 `VectorQaCsvExport.java` 里**；`ps` / `pgrep` **看不到**别的 tty session 的进程（PID namespace 隔离）⇒ 无法判断它是否还活着，只能看日志行数是否增长。若不核对 md5 就继续交付，**变异体会被当成成品**（这一批的干净版 md5 恒为 `2503d73adce80f9149c2b8788dfd8bd1`；`BOM = ""` 会让 K 段的 3 例 `toCsv` 与 15 例明细表全红，现象**看起来像「golden 漂了」**）。harness 开跑前那道「比对 `backup/*.java`、不一致就 `ABORT`」的闸只在**下一次**开跑时生效，挡不住「这一轮已经带着变异体交付」。② E07 之后测试类的 `countOf(haystack, needle)` 用 `indexOf(needle, at + needle.length())` 步进，`needle == ""` 时**步长为 0** ⇒ 无限循环、`mvn` **挂死**（不是失败，是**不返回**），日志上只表现为「这一条特别慢」⇒ 没有超时的 harness 会**无限等** | ① 从 `/tmp/v3b5/mut/backup/` 还原并 `md5sum` 核对。⇒ 纪律：**扫描 session 绝不跨 turn**（长任务必须在同一轮内跑完，`nohup &` 与 exec session 都会在 turn 结束时被杀并留下变异体）、每轮**开跑前与跑完都核对源文件 md5**、跑变异扫描期间**绝不碰**被扫描的源文件。② 两处修：测试侧 `countOf` 开头加**空串闸**抛 `IllegalArgumentException`（⚠ 这是**测试自身的真实缺陷**、不是为变异体开脱——`String.indexOf("", i)` 恒返回 `i`，任何调用方传空串都会挂）；harness 侧 `run()` 加 `timeout=600`（超时返回 `-999` ⇒ verdict 打成 `TIMEOUT(!!)`）。⇒ 纪律：**变异体可以把测试打进死循环**，harness 必须有超时；「工具方法对退化入参的行为」本身也在看守范围内 |
| 258 | **V4 交付：`evaluate.js` 整文件清零 ⇒ 五处「跨面」结论一次记清（`oosById` 真共享 `BY_ID_COLUMNS`、`joinTopk` 放宽成包内可见、`JsonPaths.resolve` 补数组下标兜底、N01 由 ⓒ 转 RED 兑现 #256 的预言）**（批次 V4） | ① **`oosById` 不抄第二份**：Node 是 `C.BY_ID_COLUMNS.concat([['topkHits', '前k名命中']])`，`.concat` 复制的是**数组元素引用** ⇒ Java 侧 `oosByIdColumns()` 直接 `addAll(VectorQaCsvExport.BY_ID_COLUMNS)`，**前 10 列是同一批 `Column` 实例**；⚠ 且**不需要** V3b-5 的 `lift`——`lift` 存在只是为了换行类型（`looById` 的行是 `LooByIdRow`），而 `oosById` 的行类型**同为 `IdAccuracy`** ⇒ 「展开 vs `.concat`」这个差别在 Java 侧**退化成要不要换行类型**。② **一处刻意的可见性放宽**：`toCsv` **不在** `VectorQaEvaluate` 里（Node 侧 `evaluate.js` 也没有自己的 `toCsv`，走 `C.toCsv`）⇒ `detailCsv` 委托 `VectorQaCsvExport.toCsv`，而 `oos.topk` 那一列的 getter 要调 `joinTopk` ⇒ 把它从 `private` 放宽成**包内可见**（`lift` / `joinConfused` / `joinEvidence` 仍 private）。⚠ 于是 V3b-5 那条「四个文案函数都是 private」的 Java-only 断言**必须改**（`VectorQaCsvExportTest` 的 `isPrivateStatic("joinTopk")` → 新增的 `isPackagePrivateStatic`），否则本批自己就红。③ **测试侧共享件也要扩**：J 段的投影路径写成 `details.oos.0`（**数组下标**），而 `JsonPaths.resolve` 原来只认对象字段 ⇒ 补「`current` 是数组且字段名**全是数字** ⇒ 走 `get(int)`」的兜底（JS 的 `arr['0'] === arr[0]`）。⚠ 这是**测试侧**共享件、不是主代码，但同样要「只加不改」：既有的对象路径行为一字未动。④ **#256 的预言兑现**：那条 ⓒ 当时写的是「`pct` 仍必须照抄，因为 `evaluate.js:167` 的 `oosById` 也 `concat` 它 ⇒ V4 落地时这条 getter 会**在另一条路径上变得可观测**」⇒ 本批 J4 的 `evaluateDetailDisplayProjection` 让它**转 RED**（`display` 走 `get ? get(r) : r[key]` 而**不过** `csvCell` ⇒ `null` 与 `''` 可区分）。 | ①–③ 都落成**可反查的断言**：J0 的 `evaluateOosByIdConcatsById`（golden 里 `sharedElements` 那一组全 `true`）+ Java-only 断言 3（`isSameAs` 逐个比引用，**连 `widen` 抬进 `DETAIL_COLUMNS` 的那份副本一起钉**）；Java-only 断言 2 钉 `detailCsv ≡ toCsv`；`VectorQaCsvExportTest` 两侧都钉「哪些是 private、`joinTopk` 自 V4 起是例外」。④ 记进 §3.36 的反向验证小节，并把「**同一条 getter 有几条消费路径**决定它可不可观测」提炼成判据（同一条变异在 K 段是 ⓒ、在 J 段是 RED）。⚠ 另记一条**倍率**观察：本批 **≈6.3×**（1013 行 Java / 161 行 Node）明显低于 V3b-3 与 V3b-5（≈12.0×），原因是 `runEvaluate` 把算余弦、聚合、判定、汇总、导出**全部委托**前几批已钉住的公共件 ⇒ 新写的只有「装配」与「形状」。**倍率可以当作「这一面有没有算法」的粗判据**。 |
| 259 | **反向验证 115 处 → 109 RED + 6 ⓒ：16 条 GREEN 里 10 条是语料缺口（补 9 例后全部转红）、6 条给出等价证明；另抓出两条「golden 合法却什么都没观测到」的夹具缺陷**（批次 V4，「跑绿先怀疑夹具」累计 103 → **119**） | **第一轮 99 RED + 16 GREEN**。按纪律 3「先怀疑变异体、其次才怀疑语料」逐条定性 ⇒ **10 条真语料缺口**（J05 / J07 / J11 / J12 / J14 / J17 / K15 / E03 / F04 / B01）、**6 条可证明等价**（A04 / A05 / G03 / G04 / I01 / J04）。⚠ **为什么补语料而不是改断言**：这 10 条 guarding 的都是**真实分支**（`errors.push('测试集没有有效的 query')`、`if (skipped)` 的真值判、`unknown.size > 20` 的严格大于、`negatives.length ? … : []` 的假支、`ceil(max*100)+1`、`libraryIdx` 的 `break`），只是既有语料**取不到让它们分道的入参**——不是断言写得松，而是**语料的取值域不够宽**。改断言等于把「分支存在」这件事从契约里删掉；补语料则是**只加不改**（既有 44 例与综合语料 C1 / EV1 / EV2 **一字未动**）。⚠ **两条夹具缺陷**：① 生成器把 `runEvaluateWideLibraryVote` 的投影写成 `result.summary.judged`——`runEvaluate` 用 `...judged` **展开**，产物上压根没有 `judged` 这个键 ⇒ `assertNoUndefined` 抛错 ⇒ 整例被记成一条 **`throws`**（golden 里那句 `message` 是**生成器自己的**文案，不是 Node 的）⇒ Java 侧 `assertThrows` 只要求「抛了」⇒ **照旧全绿**，B01 也就照旧绿。与 **#245** 同源而**方向相反**：那次是 `JSON.stringify` **静默丢键**，这次是**断言把整例改判成 throws**。② **B01 在 C1 上结构性不可观测**：`extractTexts` 的 `byText` 是**按行（按 ID）**建的（`texts.js:216`）⇒ C1 的「人工客服」是 H 的 `问题` 与 I 的 `答案` **两个各自单列**的 item，`fields` 都只有一个元素 ⇒ 去不去 `break` 产物完全一样。 | ① **补 9 例 golden**（J1 五例 + J2 三例 + J3 一例），core golden **783 → 792 例 / 1217853 字节**、md5 `ec05d1daf841560548a3f14ce78b83ad`；子对象比对实证既有 791 例**一个没动**（只有 `evaluate` 与 `caseCounts` 两个顶层键变，且 `runEvaluateWideLibraryVote` 只差 `args.note`、`result` 逐字节相同）。**10 条全部转红**，且**逐条实测**了「是哪一例抓住的」（另跑一轮带 `golden.<段>.<用例名>` 提取的 harness，从失败消息反查，不靠推断）：J11 / J12 / K15 三条**同一例**（`parseTestsetNoValidQuery`）关掉。② **修投影**：`judged: result.summary.judged` → `summary: result.summary`（十九键整份）。⚠ **新立一条读盘纪律**：`throws` 用例的 `message` **必须人读一遍**——凡是「产物里出现 undefined」这种**生成器自己的**文案混进 golden，就是投影写错了（真 Node 错误文案不会长这样）。③ **补新语料 MF1**（2 维 / 3 条去重文本 / 2 个 ID）：A 的 `问题` 与 `答案` 写**同一条**文本 ⇒ 那个 item 的 `fields` 是 `["问题","答案"]` ⇒ 「命中多列的条目**只入库一次**」**第一次变得可观测**。⚠ **只有 `topkMean` 观测得到**（`max` 与位置无关；`vote` 下 A 两例都拿满票，用 Node 副本把 `filter` 换成 `flatMap` 模拟「去掉 break」实测过 `vote SAME? true`）。教训：「同一条文本出现在两列」有**两种读法**——跨 ID（分成两个 item）与**同一个 ID 的两列**（才合成一个 `fields` 两元素的 item），开工包按前一种选语料 ⇒ 白跑一轮。④ **6 条 ⓒ 都给了「按产物证明」的判据**（§3.36 那张表）：其中 **A05** 最值得记——裸减法与 `Double.compare` 只在 **NaN** 与 **`-0`** 上分道，而 `cosineToRows` 的累加器是 `let s = 0`（**+0** 起）⇒ `+0 + x` **永不产生 `-0`**，加上零范数直接抛错与 clamp 到 `[-1,1]` ⇒ **恒非 NaN** ⇒ 两个比较器**同号恒等**（比 V3b-4 的 R27 多用到「恒非 `-0`」这一半）。⚠ 红线 #6 的口径**仍然照抄**，只是这一处当前不可观测。⑤ 账面：本轮 **115 处 → 109 RED + 6 ⓒ**；累计 **565 → 680 处 = 657 RED + 23 ⓒ**；「跑绿先怀疑夹具」累计 **103 → 119**；Java-only 累计 **94 → 106**。⚠ V3b-5 留下的 3 条 ⓒ 现在只剩 **I02** 一条（N01 转 RED、N02 本轮也是 RED）。 |
| 260 | **V5 交付：`embed.js` 整文件清零 ⇒ 六处「跨面」结论一次记清（三个原计划里没有的类、端口存在的唯一理由是语料、`segmentHash` 的两个空值口径、`statusCode` 只在同步路径可观测、`DIM_MISMATCH` 是 400 而不是 500、`saved` 是八键不是七键）**（批次 V5） | ① **`VectorQaException` / `VectorQaEmbeddingPort` / `VectorQaEmbeddingAdapter` 三个类原计划里都没有**：`VectorQaException` 原先被算在 `VectorQaEmbed` 里，实测它的 `code` / `statusCode` / `jsString()` 三件套是 **V6 的 worker 终态**与 **V7 的错误外壳**都要复用的东西 ⇒ 单独成类；后两个是**语料逼出来的**（见 ②）。② **端口存在的唯一理由是语料**：E 段那 **34 例**错误 / 取消 / 抽检路径要逐字复现「第 N 次调用抛错 / 第 M 次调用后取消 / `stats` 的键序」，而生产的 `EmbeddingService` 会**真打模型** ⇒ **只有假实现能做到**，必须先把 `EmbeddingService` 抽成**三方法**只读接口。⚠ 原计划那句「只写适配层，不动内核」**低估了这一笔**（114 行）。③ **`segmentHash` 的两个空值口径拍不进语料**：Node 侧真传 `null` 进 `model` / `texts`，产物会带 `undefined` ⇒ 直接撞生成器纪律 **13** 的 `assertNoUndefined` ⇒ 只能走 **2 条 Java-only**（`model` 为 null 折成字面量 `"null"` 而**不是** `"undefined"`；`texts` 里的 null 按 `Array.prototype.join` 折成**空串**）。⚠ **推论**：凡是「JS 的 `null` / `undefined` 参与**字符串拼接或 `join`**」的口径都只能走 Java-only，别试图造语料——这是 vector-qa 系列**第一处「因为纪律 13 而必须走 Java-only」**的断言（此前的 Java-only 都是因为 golden **结构上**表达不了）。④ **`statusCode` 只在同步路径可观测**：`embed.js` 的五个错误有**两条出口**——**异步 job 路径**（`routes/vector-qa.js:405–:417` / `:436–:439`）上被 route 的 `catch` 吃掉、写进**任务记录**（`t.error = {code, message}` + `t.embedding.consistency = e.consistency \|\| null`；测试集那条更简，只有 `s.error` / `s.errorCode`、**没有 `consistency`**）⇒ `statusCode` 压根用不到；**同步路径**（`:858` / `:859` 上传测试集的两个守卫）才走 `fail` → `sendError` 按 `statusCode` 定 HTTP 码。⑤ **`DIM_MISMATCH` 实测是 400 而不是 500**（`docs/02` §7.3 原先归错档 ⇒ 本轮据实修正）：Node 侧**四个**抛出点（`embed.js:87` / `:116` / `:129` + `routes:859`）**一个都没传第三个实参** ⇒ 全部落到 JS 默认参数 `statusCode = 400`。⚠ 五个码的实测状态码：`EMBEDDING_DISABLED` **400** / `CANCELLED` **409** / `EMBED_FAILED` **500** / `DIM_MISMATCH` **400** / `CACHE_INCONSISTENT` **500**；⚠ **V5 零新增错误码**（五个全在既有 15 个之内）⇒ **HTTP 契约面一个字节没变**，变的是「哪些数字是**实测**的、哪些还是**推断**的」。⑥ **`saved` 是八键**（`hash` / `model` / `texts` / `vectors` / `hitIndexes` / `cacheHits` / `fetched` / `at`），`meta` 是**十键**、`embedQueries` 的 `meta` 是**四键**、`consistency` 是**五键**（`text` / `ok` / `similarity` / `rounded` / `reason`，⚠ `reason: v.reason \|\| null` 走**真值** ⇒ `0` / `''` / `false` / `null` / 缺席**五种**都落成 `null`） | ① 四个类各自成文登记进 `docs/05` §4.2 与 `docs/01` 的文件映射表，**三个「原计划里没有的」据实标注**（`docs/05` §4.2 的「比原计划多出的类」从 **4** 个改成 **7** 个、§8.2 合计行从「已落地 27 个」改成「**31** 个」）；② `docs/04` **不需要改**——V5 **零新 Bean、零新 SPI 注册**（`VectorQaEmbeddingAdapter` 只是普通类、**尚未装配**，注册成 Bean 是 **V7b** 的事）⇒ `@Bean` 仍 **19** / Bean 覆盖点仍 **17**，已 grep 复核；③ 2 条 Java-only 断言落在 `VectorQaEmbedTest.assertSegmentHashNullSemantics`（Java-only 累计 **106 → 108**），判据写在方法的 Javadoc 里（含「为什么拍不进语料」）；④⑤ `docs/02` §7.3 那一行**据实改写**（把 `DIM_MISMATCH` 从 500 档挪到 400 档，并补上「两条出口」的读法与五个码的实测状态码一览）；⑥ 四组键序全由 E 段语料逐字钉（`embedAllMetaKeyOrder` / `embedQueriesMetaKeyOrder` / `embedAllSegFileByteLayout` / `embedConsistencyOkShape`），`VectorQaException.ownKeys()` 钉「Java 没多挂字段」。⚠ 账面：core golden **792 → 871 例 / 1426195 字节**、md5 `3c4afdadaf853f9e38829234affd3d38`；机械抽取串 core **81 → 109** / 全工程 **97 → 125**；生成器 5989 → **7088** 行；夹具 `VectorQaGolden` 2757 → **2938** 行；`mvn -B -o test` **173 类 / 1738 例**；门禁 **23/23**。 |
| 261 | **反向验证 118 处 → 106 RED + 6 ⓒ + 3 ⓓ + 3「变异面已消除」：「跑绿」的处置从两类扩到四类（新立 ⓓ「防御分支不可达」与「变异面已消除」）**（批次 V5 反向验证，「跑绿先怀疑夹具」累计 119 → **125**） | 第一轮 **114 处 → 97 RED + 17 GREEN**；那 17 条 GREEN **不是一类而是四类**。① **6 条语料缺口** ⇒ 补 **6 例** golden（E3 **+5** / E5 **+1**，**只加不改**：既有 73 例与 `HASH_INPUTS` / 断点种子语料一字未动）后第二轮逐条复跑**全部转红**，每条都实测了「是哪一例抓住的」：`embedAllResumeMissOnHashCase`（`hash` 比较改成大小写不敏感——原语料的 `hash` 全小写且没有近似命中）、`…MissOnModelTypeCoercion`（`model` 比较改成类型强制——原语料两侧同为字符串）、`…MissOnVectorsLonger`（长度判据只留 `isArray`——原语料要么不是数组要么长度恰好相等）、`…MissOnVectorsObjectSameSize`（长度判据只留 `size()`——原语料没有「是对象、`size()` 相同、但不是数组」的种子）、`…HitRowsCarrySegmentBase`（`hitRows` 下标不加段基址——原命中语料只有一段 ⇒ 基址恒 0）、`embedConsistencyRoundedIntegralInMessage`（`rounded` 的模板插值——原语料全是两位小数 ⇒ 整数样那一支的 `"1"` vs `"1.0"` 从没被照到）。② **6 条 ⓒ**（`C07` / `C09` / `E05` / `J03` / `J05` / `J07`，判据见 §3.37 那张表，**不去改语料硬凑红**）。③ **3 条 ⓓ（防御分支不可达）**：`F12`（被抽检文本越界的兜底）/ `J04`（`orNull` 的缺键兜底）/ `J02b`（`configuredDim` 缺键时兜 `0`）——判据是**同一个**：`tools/embedding-service.js:290–307` 的 `verifyEmbeddingConsistency` **四个出口恒含 `similarity` / `rounded`**，`hitIndexes` 由 `EmbeddingService` 保证落在段内，且 Node 侧真跑出这些分支产物会带 `undefined` ⇒ **直接撞纪律 13** ⇒ **结构上不可能入语料**。④ **3 处「变异面已消除」**：`A03`（`segmentHash` 的空值兜底原先写成 `"undefined"` ⇒ **改成与 JS 逐字一致**，另补 `A03a` / `A03b` / `A03c` 三处替代变异体、**全 RED**）、`A10`（`PARTIAL_DIR_NAME` 是与 `VectorQaStore.partialDir` 重复的**死常量**、全仓零引用 ⇒ **已删**）、`J02`（`numberOf` **已删** ⇒ **变异体的行为被采纳为正确实现**：`configuredDim` 缺键给 **NaN** 与 JS 模板插值同形，原先兜 `0` 反而分叉） | **新立两类处置，并把判据写死**：⚠ **ⓒ 与 ⓓ 的区别**——ⓒ 是「变异体与原码**在全部可达输入上恒等**」（⇒ 测试没白写，只是这条变异**不可观测**），ⓓ 是「变异体看守的**那条分支本身不可达**」（⇒ **代码白写了**）；⚠ **「消除」与前两者的区别**——跑绿的原因**不是**等价、**也不是**不可达，而是**那段代码在扫描之前就已经被改掉了**、变异面本身不存在。⚠ **只有 ① 需要动 golden，②③④ 都是「据实登记」**；把它们混成一条「等价证明」会让台账失真（ⓒ 说「测试没白写」、ⓓ 说「代码白写了」、消除说「代码已经改对了」）。⚠ **四类相加恒等于本批处数**：106 + 6 + 3 + 3 = **118**（第二轮那 18 处里 **4 处是新变异体**、**14 处是复跑** ⇒ 114 + 4 = 118，**不重复计数**）。⚠ **V5 对 ⓓ 的处置是「照抄不删」**：删了就与 Node 的**字节级形状**分叉（那个兜底表达式**在源码里**，`embedAll*Source` 那 16 条抽取串会立刻红），且 **V7 接线后宿主可能换一个 `EmbeddingService` 实现** ⇒ 防御仍在契约内。⚠ 账面：累计 **680 → 798 处** = **763 RED + 29 ⓒ + 3 ⓓ + 3 消除**；「跑绿先怀疑夹具」累计 **119 → 125**（+6 语料缺口）；Java-only 累计 **106 → 108**（+2）。⚠ harness：`TESTS=` 只选 `VectorQaEmbedTest` **一个**同模块 core 类（每条实跑 6 方法 / 79 例 / 约 **12 s**，十一批里最快）；判定**解析 surefire XML**、`ran` 必须 > 0；开跑前与跑完都核对被扫源文件 md5。 |
| 262 | **两条反向验证 harness 事故：跨 turn 的孤儿扫描进程在交付后一直活着、每 25 s 把源文件还原成旧备份 ⇒ core 编译不过；`mutv4.py` 的 `RED x / y` 计数器判据写成 `endswith("RED")` 恒假**（批次 V5，是 **#257 ① 的同一根因第二次撞上**） | ① **孤儿扫描进程**。**V3b-5** 那轮的 `python3 /tmp/v3b5/mut/mutv3b5.py` 在**交付之后一直活着**（沙箱内 `ps` / `pgrep` **看不见**它，PID namespace 隔离；判断存活只能看日志行数是否增长）。用户手工 kill 掉它**阻塞中的 surefire 子进程**后，它从阻塞里返回、跑完剩下 **89** 处（全 `INVALID`，日志尾巴 `RED 0 / 89`、`EXIT=0`），期间**每 25 s 把 `VectorQaCsvExport.java` 还原成它自己那份 22:50 的旧备份**（668 行、`joinTopk` 还是 `private`）⇒ **core 编译不过**（`VectorQaEvaluate.java:946` 调它，V4 已放宽成包内可见、7 份文档都这么写）。发现靠**收尾前核对 5 个源文件的 md5**，还原靠 `/tmp/v4/mut/backup/` 里那份**正确的 673 行版**。⚠ 与 #257 ① 的区别：那次是**进程被杀 ⇒ `finally` 没执行 ⇒ 变异体残留**，这次是**进程没死 ⇒ 它自己的还原逻辑在覆盖正确版本**——两次都指向同一件事：**harness 那道「比对 `backup/*.java`、不一致就 `ABORT`」的闸只在下一次开跑时生效，挡不住「这一轮已经带着错误内容交付」**。② **计数器判据写反**。`mutv4.py` 末尾那句统计写成 `line.endswith("RED")`，而实际日志行是 `RED rc=1 ran=7 bad=3` ⇒ **恒假**、计数恒 0（V4 那一轮的「109 RED」是**人工数日志**得来的，不是脚本算的） | ① **新立两条纪律**：**(a)** 每批收尾前**必须核对被扫源文件的 md5**（本批核了 5 个：`VectorQaCsvExport` `90e83c71…` / `VectorQaEmbed` `75c4eb3a…` / `VectorQaException` `d9dc63bf…` / `VectorQaChecks` `df4a0ca4…` / `VectorQaEvaluate` `898df9a7…`，全对），并**在收尾前再跑一次全量 `mvn -B -o test`**；**(b)** **长任务绝不 `nohup &`**——本轮 nohup 起的扫描随父 shell 僵死、日志 **0 字节**、源文件停在被变异状态；改用 `exec_command`（`yield_time_ms ≤ 30000`，超时返回 session id）+ `write_stdin` 轮询（`yield_time_ms` 可到 300000），**在同一 turn 内跑完**。⚠ 另建议**把 `/tmp/*/mut/*.py` 里陈旧的 harness 改名或删掉**，防止再被误起（沙箱内看不到外部进程 ⇒ 只能靠用户配合）。② `mutv5.py` 改成 `startswith("RED")` ⇒ 两轮日志的 `RED 97 / 114`、`RED 9 / 18` 都是**修好之后**的数；⚠ **抄 harness 时要连这个判据一起抄**（`mutv4.py` 是 V4 那轮的模板，直接抄会把坏计数器带过去）。⚠ 其余 harness 纪律照旧：`TESTS=` 只放**同模块**的类、判定**解析 surefire XML**（`ran` 必须 > 0 否则 `INVALID`）、`run()` 带 `timeout`、每条 `finally` 还原、整轮结束按备份 `shutil.copyfile` 还原、保留「源文件 != 备份就 ABORT」的前置检查。 |
| 263 | **V6 交付：`worker.js` 整文件清零 ⇒ Node 的四个「进程级钉子」在 Java 侧落成 `VectorQaWorker.Options` 的四个接缝，其中 `millis()` 必须与 store 的时钟刻意分开**（批次 V6） | ① **四个钉子**：`process.pid` → `pid()`（`LongSupplier`）、`process.send` + `process.connected` → `channel()`（`null` = 不连）、被 monkeypatch 的 `writeJsonAtomic` → `onRunWrite()`（`BiConsumer<Path, ObjectNode>`）、被 `FixedDate.now` 钉死的 `Date.now()` → `millis()`。装齐这四个之后，「进程内跑完一次质检」是**可复现**的 ⇒ `docs/05` §7.1 纪律 3 那句「子进程不进 golden」**被推翻了一半**（业务全过程进、进程边界不进）。② **`millis()` 与 store 时钟必须分开**：前者只管**进度节流**（`now - lastSent > 500`），后者管落盘的 `startedAt` / `finishedAt`（`store.nowIso()`）。Node 侧本来就是两套，合并成一个会让「节流窗口」与「时间戳」互相污染，M6 那 **7 例**立刻失真。③ **反向验证逼出一处真修（`ParentRef`）**：父死子亡的看门狗原先**每轮重新问** `ProcessHandle.current().parent()`，而**父进程一死本进程立刻被 reparent 到 PID 1** ⇒ 问到的恒是 init（永远活着）、看门狗**永不触发**、孤儿进程照跑。改成**启动时一次性**抓 `ParentRef(pid, startedAt)` 再轮询比对，`startInstant` 兼防 **PID 复用**。④ 三句错误文案逐字照抄（连 CLI 那句 `用法：node tools/vector-qa/worker.js <任务目录> <运行ID>` 都照抄——它是给人看的**复现命令**），**V6 零新增错误码**：worker 抛的是普通 `Error` 而不是 `VectorQaError`，Java 对位 `IllegalStateException`。另有一句 Java 独有的 `运行记录不是对象`（Node 是 `TypeError`，两侧只比「抛了没有」）。 M 段 **52 例** golden 0 diff + **4 个 Java-only 方法**；机械抽取串 core **109 → 141** 条（M 段 **32** 条 / 105 行，是二十二段里密度最高的一段）；生成器 **7088 → 7641 行**；core golden **871 → 923 例 / 1743187 字节**、md5 `5f80e76f7b56b82921fd5d0ed1edbae2`；server 那份 **40 例 `cmp` 逐字节相同**。⇒ `tools/vector-qa/` 七个文件**全部移植完毕**，Phase 4 只剩 `routes/vector-qa.js`（998 行 / 19 个端点）属 **V7a + V7b**。| 见 §3.38。⚠ `Options` 的四个接缝都是**可选**的（`null` 走真实实现）⇒ 生产代码路径与对拍路径共用同一份 `main`。⚠ 观测面 `wkObserve` 是 **20 键 + 1 个可选键**（`args.fullRun` 时最后追加 `run`），键序在 `VectorQaWorkerTest.observe` 里逐字复刻。 |
| 264 | **红线 #12 关闭：`worker.js:59` 那一行 `matrixFile: fs.existsSync(matrixFile) \|\| excluded.size ? null : matrixFile` 就是 20 条红线里最后一处未落地的三值逻辑**（批次 V6） | 这条红线从 V0 一直挂到 V5，原因是它的判据**跨三个面**：`fs.existsSync` 的副作用（首次运行为假、重跑为真）、`excluded.size` 的**真值**语义（`Set` 非空 ⇒ 排除过 ⇒ 不生成）、以及 `\|\|` 的**短路**（第一项为真时第二项压根不求值）。任何一处抄错都不会抛异常，只会**多生成或少生成**一个 `similarity-matrix.csv`，而下游的下载端点是「文件不在就 404」⇒ 静默降级。 **M5 那 3 例**专门钉这三值：首次 + 未排除 ⇒ **生成**；重跑（文件已存在）⇒ **不生成**；有排除 ⇒ **不生成**。三例的 `matrixExists` / `matrixLines` / `matrixText` 三面都进观测面。⇒ **20 条红线到此全部落地**，V6 **不新增红线**。| 见 §3.38 的 M5 分组。⚠ 三值逻辑在 Java 侧写成 `Files.exists(matrixFile) \|\| !excluded.isEmpty() ? null : matrixFile`——**`Set.size() > 0` 与 `!isEmpty()` 在 JS/Java 两侧都是同一真值**，但 `excluded.size` 在 JS 里是**数字**参与真值判断，直译成 `excluded.size()` 会编译不过 ⇒ 必须显式 `!isEmpty()`。 |
| 265 | **真 fork 冒烟四种形态实测通过，且 fat jar 的判据必须「往 jar 里看一眼」——只看「单个条目 + `.jar` 后缀」会被 surefire 的 `surefirebooter*.jar` 骗过**（批次 V6） | ① **fat jar + `PropertiesLauncher` + `env -i` 清空环境** ⇒ 退出码 **0**、盘上 `done`；② **exploded classes 朴素 `-cp`** ⇒ 退出码 **0**；③ **SIGTERM** ⇒ 退出码 **143**（= 128 + 15）且盘上**停在 `running`**（终态没机会写）；④ **父死子亡** ⇒ 退出码 **2**（对齐 Node 的 `process.on('disconnect', () => process.exit(2))`）。⚠ **fat jar 判据的坑**：`springBootFatJar` 只看「`java.class.path` 只有一个非空条目且以 `.jar` 结尾」的话，**surefire 的 `surefirebooter*.jar` 也满足**，于是测试环境会拼出一条 `-Dloader.main=… PropertiesLauncher` 的命令然后 `ClassNotFoundException` ⇒ fat jar 场景与测试场景**永远只能验一个**。 判据改成**三条同时成立**：只有一个非空条目、以 `.jar` 结尾、**且这个 jar 里真有 `org/springframework/boot/loader/launch/PropertiesLauncher.class`**。实测：fat jar **46162963 字节**、`BOOT-INF/lib` **49** 个、该条目**在 jar 里**（随默认的 `JarLauncher` 布局一起打进去，**不用改 pom**）。⇒ `docs/05` §12 的 **OQ-1 与 R2 据此翻 ✅**。| 复现命令五条已写进 `04-integration-guide.md` **§8.1**（含宿主机上的 `mvn spring-boot:run` 形态——沙箱禁绑端口，那一条**没跑**，属遗留）。⚠ `PropertiesLauncher` 是 Boot 3.2+ 的**新包名**（多一层 `launch`），写错一层就是 `F04` / `F05` 那两处变异。 |
| 266 | **反向验证 130 处 → 124 RED + 5 条可证明等价/不可达 + 1 条变异体自身编译不过；23 条 GREEN 里 18 条补断言后转红，其中 11 条是同一个新根因「拿被测常量当期望值」⇒ 新立纪律**（批次 V6，「跑绿先怀疑夹具」累计 **125 → 143**） | 第一轮 **106 RED + 23 GREEN + 1 INVALID**。⚠ **新根因**：`M01`–`M03`（`ERROR_USAGE` / `STATUS_FAILED` / `EXIT_FAILED`）与 `F04`–`F06`（`PROPERTIES_LAUNCHER_ENTRY` / `PROPERTIES_LAUNCHER_CLASS` / `LOADER_MAIN_PROPERTY`）**六处**都是「测试写 `isEqualTo(SomeClass.CONSTANT)`」⇒ 常量被改错时**断言与 fixture 一起跟着错**，测试照样绿。此前各批也大量这么写，但那些常量本身被**机械抽取串**钉着（改了就与 Node 源码串不符 ⇒ 会红）；V6 这六个常量**没有对应的抽取串**（Node 侧压根没有 `PropertiesLauncher`）⇒ 自引断言在这里**第一次失去了外部锚**。另 **5 条**（`W07`–`W09`、`V02`、`V03`）是「V6 新加的方法没有被任何测试引用」、**3 条**（`F21`、`F24`、`F25`）是「逻辑在 `private static` 或 `ProcessBuilder` 的副作用里，测试够不着」、**1 条**（`F27`）是「夹具用 `"y".repeat(100)` 填充 ⇒ 首尾同字，头截与尾截结果一样」。 **18 条全部转红**（定向复跑逐条验过 `RED 18 / 18`）。**5 条登记保留**：`W11`（种子记录已含 `startedAt:null` ⇒ `put` 不移动既有键、`pid` 是新键两种顺序都追加在末尾）/ `W36`（变异面被夹具吸收：两侧都在回调里立即拷贝）/ `I05`（变异体是**加** `setDaemon(false)`，而原码压根没调 `setDaemon` ⇒ 空操作）/ `F08`（去掉 `Files.isRegularFile` 后 `new ZipFile` 抛 `FileNotFoundException`，既有 `catch (IOException)` 已折成 `false`）四条 ⓒ + `F31`（cancel 直接 SIGKILL）一条 ⓓ。**1 条无效变异**：`M19` 的变异体**自身编译不过**（把 `VectorQaWorker.MESSAGE_PROGRESS` 当 `VectorQaWorkerMain` 的常量用）⇒ `ran=0` 判 `INVALID`，不计入 RED 也不计入等价。⇒ 累计 **798 → 928 处**（**887 RED + 33 ⓒ + 4 ⓓ + 3 消除 + 1 无效变异**）。| ① **新立一条测试侧纪律**（下称「**字面量纪律**」，⚠ 它**不占**「生成器纪律 1–14」那个编号序列）：**凡是「Java 侧独有、无机械抽取串可对」的常量，测试的期望值一律写字面量、不许引被测常量。** ② 「够不着」一律**抽包内 seam**（`parentRefOf` / `applyChildEnvironment` / `handleStdoutLine` / `tryParse`）而**不是**放宽到 `public`。③ 夹具的填充块必须**首尾可区分**（`"ABCDEFGHIJ" + "y".repeat(90)`），否则「截头还是截尾」这类变异测不出来。④ ⚠ **harness 事故第三次**：`exec_command` 的 session 被回收时 `python3 mutv6.py` 变成**宿主机上的孤儿进程**、继续每 25 s 把源文件还原成旧备份，而沙箱内 `ps` / `pgrep` **看不到它**（#257 ①、#262 ① 同一根因）⇒ 纪律：**反向验证扫描必须在同一个 turn 内跑完**（`exec_command` + `write_stdin` 轮询），**绝不 `nohup &`**。 |
| 267 | **V7 交付：`routes/vector-qa.js` 998 行整文件清零 ⇒ Phase 4 的 Node 侧一行不剩；19 个端点全部实现（端点数 0 → 19、全工程 52 → 71）、`@Bean` 20 → 26、Bean 覆盖点 18 → 24；L 段 182 例 golden 0 diff**（批次 V7，`03-parity-testing.md` §3.39） | server 侧新增 **11 个类 / 3580 行**（`VectorQaService` **1380** / `VectorQaJobRegistry` **1135** / `VectorQaRouter` **393** / `VectorQaQuery` **120** / `VectorQaController` **104** / `VectorQaRouteException` **89** / `VectorQaHttpResponse` **88** / `VectorQaRouteContext` **87** / `VectorQaMaintenance` **86** / `VectorQaLogSink` **60** / `VectorQaHttpRequest` **38**）+ core 侧 **1 个类** `VectorQaDetailRows`（**169**，⚠ V8 抽 `jsonValue` 包内 seam 后 **177**）⇒ **998 → 3757 行 ≈ 3.8×**（按 **855** 行纯代码算 ≈ **4.4×**，是 Phase 4 各批里**最低**的倍率——路由层没有数值口径要复刻，倍率可以当「这一面有没有算法」的粗判据）。V6 的三个类被 V7 各扩一点（`VectorQaWorkerLauncher` 95 → **148** / `ForkedJvmVectorQaWorker` 371 → **416** / `InProcessVectorQaWorker` 109 → **131**，⚠ V8 修 `alive()` 竞态后 **139**）。golden **加第三份产物**（`--routes-out`：**182 例 / 471825 字节**，md5 `b70b488032ccd063d1d799c7241624e6`；⚠ **core 与 workbook 那两份逐字未变**）、机械抽取串 **157 → 250** 条、生成器 **7641 → 10374 行**。⚠ **两处原计划里的东西刻意没做**：① `VectorQaBodyLimitFilter` **不该做**——20MB 上限必须留在 `VectorQaRouteContext.body()` 里，因为 Node 的 `parseBody` 是「**先累积再判长度**」（`bodyOver20MbIs413` 与 `bodyChunksAfterTooLargeAreIgnored` 两例钉的就是这个**次序**），挪进 Servlet `Filter` 会变成「读之前就拒」⇒ 与 golden 分叉；② 原计划的「两个 Runner」**没有独立成类**——`VectorQaEmbedRunner` / `VectorQaRunLauncher` 那两半分别落在 `VectorQaJobRegistry` 的**两条队列**里（Node 侧本来就是同一个文件的模块级状态，拆成类反而要再造一层共享）。⚠ **两处 `Content-Type` 刻意不同**：JSON 是 `application/json;charset=utf-8`（分号后**无**空格）、CSV 下载是 `text/csv; charset=utf-8`（**有**空格）。⚠ **配置口只落地 3 个键**（`vector-qa.data-dir` / `…worker.jvm-args` / `…worker.kill-wait-millis`）——原计划的 8 个键里另 5 个被 `routeSources` 的机械抽取串**逐字钉住**，开了就会与 golden 分叉。 | ① 六个新 Bean 覆盖点逐个登记进 `04-integration-guide.md` §4（`vectorQaStore` / `vectorQaEmbeddingPort` / `vectorQaJobRegistry` / `vectorQaService` / `vectorQaRouter` / `vectorQaMaintenance`，加 V6 的 `vectorQaWorkerLauncher` 共 **7** 个 vector-qa 覆盖点），并新增 §8.2「vector-qa HTTP 冒烟」①–⑨ 的 curl 链。② `02-api-contract.md` §7 从「契约冻结」翻成「**已实现的验收记录**」，§2.8 那行 `ANY \| /api/vector-qa/** \| ➖ \| 不移植` 与 §6 的 nginx「C 组：…、`/api/vector-qa/**` 继续走 Node」注释**据实改写**（新增「E 组：整条前缀一次切、**不可双跑**、网关别再注入 CORS」）。③ `01-module-mapping.md` 的 `routes/vector-qa.js` 行 ⬜ → ✅（12 个类逐个带行数）。④ 三份 golden 一次写全 ⇒ `verify-goldens.sh` **一行没改**（它的命令清单**直接从 README 的 bash 块里抽**，只要 README 写全了第三份自动进门禁）；⚠ 反过来讲，**漏写就是静默漏检**。⑤ `05-vector-qa-migration-plan.md` §7.4 新增 **C8 对照表**（Node 侧 54 个既有测试 → golden 段/例名，247 个例名已脚本核对全部真实存在）。 |
| 268 | **V7 自己撞出的两条真 bug：都是「Node 的 `undefined` 安全」在 Java 侧变成静默错误或 NPE**（批次 V7） | ① `intentScopeOf` 原先把 `excludedIds` **也剥掉**（剥三个键：`valueCounts` / `distinctValues` / `excludedIds`），而 worker 的排除集**正是取自** `run.intent.excludedIds` ⇒ 剥掉等于让「**排除非意图节点**」**静默失效**：结果照出、范围是错的，golden 对拍**照不出来**（因为两侧跑的是同一份被剥过的 scope），是靠**读 Node 源码逐行对位**发现的。② `reconcileTask` 里一度写成 `!status.equals("queued")`，而 `VectorQaJobRegistry.text(JsonNode)` 对**缺键 / null 值一律返回 `null`** ⇒ 运行摘要少写一个 `status` 就 **NPE**（Node 的 `r.status !== 'queued'` 对 `undefined` 是**安全**的）。 | ① `intentScopeOf` 只 `remove("valueCounts")` + `remove("distinctValues")`，**保留 `excludedIds`**；并在 `VectorQaService` 的方法注释里写明「这一份 scope 会落盘、worker 从 `run.intent.excludedIds` 取排除集 ⇒ 不能剥」。② 一律用包内助手 `eq(a, b)`（`VectorQaJobRegistry.java:1128`）而不是 `a.equals(b)`。⇒ **纪律**：凡是「Node 侧拿 `!==` / `===` 比一个可能缺席的字段」的地方，Java 侧**禁止**直接 `.equals()`，必须走 null-safe 助手。③ V8 各留一条**反向变异体**钉住这两处（`V8-S14` = 再把 `excludedIds` 剥掉、`V8-J05` = 再写回 `!status.equals(...)`），**都已 RED** ⇒ 两条真 bug 从此有看守。 |
| 269 | **L 段的四条跨语言取舍：语料是「回放脚本」而不是「回放入参」，于是夹具本身成了被测面的一半**（批次 V7，正本在 `VectorQaRoutesGolden` 的类注释与 §3.39） | ① **假 embedding 服务的状态是「全局」的、且刻意跨例继承**：Node 的 `rtEmbed` 是生成器**模块级**变量，`rtCase` 只重置 `rtSpawn` 与 `rtLogs`、**不**重置 `rtEmbed` ⇒ 一条没装假件的用例会**继承上一条**的 `calls` 与 `spec`。② **沙箱目录名里的全局序号**是生成器**整轮**累加的（A…K 段也在用）⇒ Java 侧无从复现。③ Node 的假 child 在 `setImmediate` 里跑完整个身子，而 `rtCall` 的 Promise 在 `res.end()` 里**同步** resolve ⇒「响应已发出、子进程还没退」这个先后关系在 Node 是**确定**的，Java 没有 `setImmediate`。④ ⭐ **Node 的两级延迟必须分成两种等待**（本批最贵的一条洞察）：向量化是**微任务级**（任何一次 `await` 都会把它排空 ⇒ `uploadTestsetCsvIsAccepted` 的脚本里**一个 `settle` 都没有**、`stateAfter` 却是四个 false），假子进程是 **`setImmediate` 级**（**只有走完整整一轮事件循环才推进**，而脚本里唯一会走完一轮的地方是 `settle`）⇒ `cancelQueuedRunWritesCancelledFileAtOnce` 能把「`kill('SIGTERM')` 已发出、子进程还没退」拍下来。 | ① Java 侧**照抄这个泄漏**：`EMBEDDING` 是**静态单例**，182 例必须**按 golden 的插入序在同一个 JVM 里连着跑** ⇒ **这也是 L 段只有一个测试类的原因**（拆成读 / 写两个类，JUnit 不保证类间顺序，第 94 例继承到的状态就不对了）；读 / 写的划分改由**两份写死名单**（`READ_CASES` **93** / `WRITE_CASES` **89**）+ `assertPartition()` 的**双向**守卫表达。② 两侧同时把 `sandbox/\d+-rt-` 归一成 `sandbox/rt-`（`SANDBOX_COUNTER`）；⚠ 归一的**只是目录名里的序号**——任务 ID 两侧都由钉死的时钟 + ticking 随机源给出，**逐字相同**。③ 用 `CHILD_EXIT_DELAY_MS = 120` 的**延时**近似（⚠ **时间近似，不是语义等价**）；取值必须同时满足「大于一次观测的耗时」与「小于 `SETTLE_SHORT_MILLIS`（400）」。④ 对位成**两种等待**：`call` 之后只等**向量化**一侧静默（`DRAIN_AFTER_CALL_MILLIS = 250`，见 `drainEmbeds()`），**运行那一侧一律留给 `settle`**；子进程的退出（自然的与被 `kill` 的）**统一**延时。⚠ **两条不变量已按 golden 全量核过**：凡 `stateAfter` 非静默的 **16** 例，脚本里必有 `hang` 或 `neverExit`；凡子进程自然退出的例，`launch` 与 `observe` 之间必有一次 `settle` ⇒ 反向验证的 `V8-H01`…`V8-H05` 五条就是**专门打这两种等待**的，**全 RED**。 |
| 270 | **`InProcessVectorQaWorker.alive()` 与 `await()` / `exit()` 挂在两个不同的栅栏上 ⇒ 一条竞态 flaky 用例，V6 交付时就带着、直到 V8 才暴露**（批次 V8，新纪律「**跑红也要先怀疑夹具**」） | `InProcess` 的 `await()` / `exit()` 挂在 `finished` 这个 `CountDownLatch` 上，而 `alive()` 返回 `thread.isAlive()`；闩是在 worker 主体的 `finally` 里落下的，线程**还要再过一会儿**才真死 ⇒「`await()` 已经带着退出码返回了、`alive()` 却答 `true`」。fork 版没有这个窗口（`Process.waitFor()` 返回即 `isAlive() == false`）⇒ 两个实现的 `Run` 契约**不一致**。表现是 `VectorQaWorkerLauncherTest` 的 `inProcessFailureWritesTerminalRun:255` 与 `exitSurfaceAndSignalNoOpOnFinishedRuns:345` **间歇性**红（同一份**未变异**的源码单跑 **8** 次挂 **2** 次）。⚠ 它先是以「**假 RED**」的身份出现的：V8 第二轮全面复跑时 `V8-G05` 被判 RED、凶手正是这条用例，而 `G05` 改的是 `GraphBuilderProperties` 的 `jvmArgs` **字段缺省值**，与它八竿子打不着 ⇒ 差点把一条 flaky 当成「变异被杀」记进台账。 | ① **根因修**：让三个方法**挂在同一个栅栏上**——`alive()` 改成 `finished.getCount() > 0`（而不是给 `await()` 补一个 `thread.join()`，那样 `awaitExited(millis)` + `alive()` 的组合仍然是竞态的）。改完 **14 / 14** 单跑全绿。② **新立一条判定纪律**：一条 RED 必须能说出「**是哪个断言、为什么这个变异会让它红**」；说不出来就先怀疑 flaky，判据是「**同一份未变异的源码连跑几次**」或「**换一个不相干的变异看它是否照样红**」。③ 连带两条 harness 维护动作：`V8-L10`（`InProcess.alive` 取反）的**锚点必须跟着改写**（`return thread.isAlive();` → `return finished.getCount() > 0;`），否则 `--preflight` 直接 BAD；harness 的 `finally` 是**按开跑前的备份还原**的 ⇒ **补断言期间改过的源文件必须同步刷新备份**（本轮 `VectorQaRoutesGolden.java` 的注释就被还原过一次，靠 **md5 核对**发现）。④ 与「跑绿先怀疑夹具」互为反面：那条说的是**绿了不一定对**，这条说的是**红了不一定对**。 |
| 271 | **反向验证 92 处 → 86 RED + 2 条可证明等价（ⓒ）+ 4 条无观测点（ⓓ）；18 条 GREEN 里 12 条转红（2 条靠改判测试面、10 条靠补断言）⇒ 新立「测试面纪律」**（批次 V8，「跑绿先怀疑夹具」累计 **143 → 155**） | 扫描面 = V7 落地的 **13 个源文件**（⚠ **本仓第一次把测试夹具 `VectorQaRoutesGolden` 也列进扫描面**：L 段的时序与沙箱归一全在夹具里，它写错了一样会让 182 例「合法却错」）。**跑了三轮才收敛**（本仓第一次「同一批变异跑三遍」）：第一轮按面分派 **74 RED + 18 GREEN**；第二轮把那 18 条**全部改用全面复跑**（`-pl graph-builder-server -am` **不带 `-Dtest`**、同时解析两个 surefire 目录）⇒ **2 条转红**（`V8-G05` / `V8-D10`）；第三轮补断言之后复跑 12 条 ⇒ **`RED 12 / 12`**。⚠ **2 条不是夹具缺例、是 harness 的 `EXPECT` 选窄了**：`V8-G05` 第一轮只跑 `ServerConfigurationWiringTest` 的 **5** 例、`V8-D10` 只跑 `VectorQaDetailRowsTest` 的 **8** 例 ⇒ 与 V2b 撞过的「reactor 停在 core ⇒ server 报告不生成」是**同一类错误的第三面**（那一面是「假 INVALID」，这一面是「假 GREEN」）。**10 条补断言**：`V8-C05`（`parseStrict` 与 `read` 的唯一可观测差别是**尾随内容**，语料里那条坏 JSON 是 `"{"`、两种解析器都抛）/ `V8-S07`（两个调用点的 `low` 都是 1、`Number('') === 0 < 1` ⇒ 那一支当前**冗余**，但它是 javadoc 明写的契约）/ `V8-S15`（golden 里 4 处 `"actualDim":null` 全走「键**缺席**」那条路，缺席时 `falsyToNull(null)` 与 `set(k,null)` **同样**写出 `null` ⇒ 不可区分）/ `V8-T02`（`scheduled()` 是 public 但 routes 面从不读它）/ `V8-G03`（⚠ **走容器永远照不到**：实测 Spring Boot 的 binder 在 `String → Path` 时**自己就归一过了**，`/a/elsewhere/../nested` 绑进来是 `/a/nested`）/ `V8-G05`+`V8-G06`（既有断言拿到的字面量来自 `application.yml` ⇒ **yml 盖住了 Java 字段缺省值**，而形态 B 不加载本仓 yml）/ `V8-G07`（既有用例只断到 properties 那一层 ⇒ Bean 里写死常量也绿）/ `V8-G09`（既有用例只断「Bean 在」⇒ 去掉 `initMethod` 也绿）/ `V8-D09`+`V8-D11`（⚠ **14 张表的列定义里没有一个 getter 交出裸 `Boolean`**——唯一的布尔字段 `OutlierRow.looWrong` 已被列的 getter 翻成「是 / 否」文案 ⇒ `display` 那半的语料**结构上碰不到**）。**2 条 ⓒ**：`V8-T01`（`start()` 不再 `reconcileAll`——`reconcileAll` 的**唯一观测点** `GET /tasks` 自己就先 `prune()` 再逐任务 `reconcileTask(t)` 且会落盘 ⇒ 变异面被观测路径吸收）/ `V8-G04`（`setDataDir` 不把空串折 null——**binder 对非 `String` 类型已经把空串折成 `null`**，既有用例早就断过却照样绿 ⇒ 容器路径上是死支）。**4 条 ⓓ**：`V8-J03`（golden 的 **21 处 `activity`** 里 `runs` **恒为 `[]`**）/ `V8-L09`（`terminate/destroy/cancel` **从没在线程活着时被调用过**）/ `V8-H03`+`V8-H04`（改的是**夹具**的 `CHILD_EXIT_DELAY_MS`，跑绿**不等于等价**：去掉延时只是把竞态窗口关小、让判定变**不稳定**）。⇒ 累计 **928 → 1020 处**（**973 RED + 35 ⓒ + 8 ⓓ + 3 消除 + 1 无效变异**）。 | ① **新立「测试面纪律」**：`GREEN` 先怀疑**测试面选窄了**，再怀疑夹具；判据是「换成不带 `-Dtest` 的**全面复跑**再看一次」——⚠ 全面复跑约 **1.8 min/条**，只对**判不清的少数几条**用，别整批用。② **补 7 条断言**（`1961 → 1968` 例，测试类仍 **178** 个）：`VectorQaControllerTest.bodyRejectsTrailingContentAfterFirstValue`、`VectorQaRoutesEndpointTest.intParamFoldsEmptyStringToFallback` / `…taskListItemFoldsFalsyActualDimToNull`、`ServerConfigurationWiringTest.vectorQaDataDirIsNormalized` / `…vectorQaWorkerDefaultsLiveInJavaToo` / `…vectorQaWorkerKnobsReachTheLauncherAndMaintenanceStarts`、`VectorQaDetailRowsTest.jsonValueCoversAllFourBranches`。③ **抽一个包内 seam**：`VectorQaDetailRows.jsonValue` 从 `private static` 放宽到**包内可见**（纪律同 V6 的 `tryParse` / `parentRefOf` / `handleStdoutLine`，**不是**放宽到 `public`）——`D09` / `D10` / `D11` 三支靠语料**够不着或照不全**，直接钉四个支的产物形状比在语料上间接推断可靠。④ **`V8-G03` 的断言必须绕开容器**：直接 `new DataPaths(properties)`，`override` 与缺省**两支**各喂一份带 `..` 的 `data-dir`；⚠ `normalize()` **不是白写的**（形态 B 里宿主用 Java 代码 `setDataDir(Paths.get("a/../b"))` 时靠它）⇒ 照抄不删。⑤ 2 条 ⓒ 与 4 条 ⓓ **一律不改断言、不删代码**，逐条给判据登记（详表见 §3.39）。⑥ 三份 golden 的 md5 **逐字未变**（本批**零语料改动**，是 vector-qa 系列第一个「纯验证批」）。 |
| 272 | **六处文档账面据实修正（都是「历轮漏改 / 写错」而不是本轮新错）**（批次 V8 收尾） | ① `05-vector-qa-migration-plan.md` 头部状态块写「server 侧 **19** 个类（V2b 的 **5** 个 + V6 的 3 个 + V7 的 11 个）」——**V2b 落地的是 6 个**（`WorkbookReader` SPI 42 / `PoiWorkbookReader` 92 / `SheetJsCell` 219 / `SheetJsRange` 150 / `SheetJsGrid` 172 / `WorkbookReaderConfiguration` 41），19 = 5+3+11 是**按错的加数算出来的**；实测 server 侧 vector-qa 相关 **20 个类 / 4999 行**（716 + 703 + 3580）。② `05` §7.2「反向验证」的**已落地清单停在 V5**——V6 那 130 处**整块缺失**（只在 §3.38 与 #266 里有），于是 §13 DoD 第 4 条的「累计 928」在 §7.2 里**找不到对应段落**。③ `02-api-contract.md` §2.8 那行 `ANY \| /api/vector-qa/** \| ➖ \| 不移植` 与 §6 的 nginx「**C 组**：其余（…、`/api/vector-qa/**`）继续走 Node」注释在 §7 翻成「已全部实现」之后**没有跟着改** ⇒ 同一份文档里两处口径互相打脸。④ `README.md` 的**规模块**停在 V6（主代码 200 文件 / 69782 行、测试 209 / 68851、二进制夹具 32 个 / 786656 字节、`parity/*.js` 30065 行）。⑤ `README.md` 的**验证状态块**停在「1756 例 / 175 类」、批次串停在 V6、`dump-vectorqa.js` 那行还写着「**一次跑写两份**（**7641** 行）」。⑥ `parity/build-binary-fixtures.js` 的头部注释写「批次 V7 追加的 **2** 个夹具」，实际 `write()` 了 **3** 个（`vq-routes.xlsx` / `vq-routes-testset.xlsx` / `vq-routes-blank.xlsx`，第三个只在文件后半段的函数注释里出现）。 | ① 头部改成「server 侧 **20 个类 / 4999 行**」并把 V2b 的 6 个逐个带行数列出、就地注明「原写 19 个是错的」。② §7.2 补上**整块 V6**（130 处 → 124 RED + 5 条等价/不可达 + 1 条变异体自身编译不过、字面量纪律的由来、harness 事故第三次）与**整块 V7 + V8**（92 处 → 86 RED + 2 ⓒ + 4 ⓓ、三轮收敛、测试面纪律、`alive()` 竞态）。③ §2.8 那行翻 ✅ 并写清「404 是 `VECTOR_QA_NOT_FOUND`、响应壳三处不同、OPTIONS 在匹配路由**之前**就 204 + 三条 CORS 头」；nginx 块把 `/api/vector-qa/**` 从 C 组挪出来、**新增 E 组**（整条前缀一次切、**不可双跑**——两侧的 `prune` 会互删任务目录、网关别再注入 CORS、413 形状两侧不同）。④⑤ 规模块按 `wc -l` / `find` 实测回填（主代码 **212** 文件 / **73841** 行 = core **136** / **56037** + server **76** / **17804**；测试 **214** / **72454**；`parity/*.js` **28** 个 / **32864** 行、对拍脚本合计 **32** 个 / **34236** 行（⚠ 比 V7 收尾时各 +2：⑥ 那两行注释就是加在 `parity/build-binary-fixtures.js` 里的）；二进制夹具 **35** 个 / **841371** 字节；验证状态 **1968 例 / 178 类** = core **133** / **1399** + server **45** / **569**；生成器「一次跑写**三份**（**10374** 行）」），并在 V6 交付块之后补 **V7 / V8 两个交付块**。⑥ 头部注释改成 **3** 个并把 `vq-routes-blank.xlsx` 补进清单。⚠ **纪律提炼**：文档里的**每一个计数**都必须能由一条命令复算（`wc -l` / `find … \| wc -l` / `grep -c`），凡是「上一轮的数 + 本轮增量」这种**递推式**写法迟早对不上——本轮 ①④⑤ 三处全是递推错了。 |
| 273 | **V8b 交付：父进程关停面（`VectorQaMaintenance` 装/摘 shutdown hook + `VectorQaJobRegistry.cancelAllInFlight()`）⇒ 顺带撞出一条与 #270 同族的竞态，并第一次用「删代码」处置一条 GREEN**（批次 V8b，详见 §3.40） | ① **竞态**：`cancelAllInFlight()` 原先写 `if (active != null && !active.finished) { await(active.exited, …) }`，而 `finishRun` 是**先**置 `finished=true`、**再**写终态、**最后**才 `exited.countDown()` ⇒ 子进程「一发 SIGTERM 就退」时 waiter 线程抢先置标志、**整段等待被跳过**，方法在终态落盘前就返回（表现 `expected "cancelled" but was "queued"`）。⚠ 它**只在与别的测试类同 JVM 跑时稳定复现**：单独跑 7/7 绿、在被测方法里加一行 `System.out` 也绿 ⇒ 典型「靠竞态才红」，与 #270 的 `InProcessVectorQaWorker.alive()` **同一族**。⚠ `deleteTaskFully` 里的**同款写法照不到**（它传 `deleted=true`，`finalizeRun` 一进来就 `return`，根本没有终态要等）⇒「同样的代码在别处不出事」不是判据。② **一条 GREEN**：`M07`「去掉『只取消一次』的闸门」跑绿。③ **harness 事故第五次**：删掉闸门之后**忘了刷新 `/tmp/v8b/backup/`** ⇒ 复跑时 harness 的 `finally` 把**带闸门的旧版**还原回工作区，`M07` / `M09` 两条判定作废、工作区被**静默回退**（靠 `md5sum` + `grep -c cancelRan` 才发现）。 | ① 判据一律挂**闩**：`if (active != null && !await(active.exited, KILL_WAIT_MILLIS))`。**纪律**：`finished` = 「已经开始收尾」，`exited` = 「收尾完了（含落盘）」；要等**盘上终态**就必须等闩、不能看标志（与 #270 合成一条）。② 处置**不是补断言、也不是判 ⓒ**，而是**把被变异的那段代码删掉**：`cancelAllInFlight()` 本身幂等（第二路进来时队列已空 ⇒ 返回 0 ⇒ 连日志都不打），闸门没有收益，反而留一个洞——两路之间**新排进来**的作业会永远没人取消，正好留下本类要消灭的那个孤儿。删掉后 `M07` 与随它消失的 `M09`（闸门复位）**两个变异面已消除**（`--preflight` 报 `ANCHOR-BAD count=0`），`M04` / `M08` 复跑**仍 RED** ⇒ 收尾口径 **17 处 = 15 RED + 2 处变异面已消除**，累计 **1020 → 1037**（988 RED + 35 ⓒ + 8 ⓓ + 5 处变异面已消除 + 1 处变异体自身编译不过）、「跑绿先怀疑夹具」**155 → 156**。⇒ **新立 GREEN 的处置次序**：先问「这段代码能不能干脆不要」（变异面消除），再考虑「补一条断言把它钉住」。③ 纪律重申：**改完被扫源文件立刻 `cp` 到 `backup/` 并核 md5**；复跑前先 `--preflight`（锚点计数会当场暴露「文件不是你以为的那一版」）。⚠ 关停面**不进 golden**（Node 的 fork 子进程靠 `process.on('disconnect')` 自己退 ⇒ 父进程侧**没有对位物**）⇒ 零语料改动、三份 md5 逐字未变，验收 = `VectorQaMaintenanceTest` **9 例** + **17 处**变异；⚠ 真机 `kill -TERM` / `kill -9` 仍未验（沙箱禁绑端口），步骤见 `../V9-host-runbook.md` §5。 |
| 274 | **`docs/02-api-contract.md` §7.6 的 nginx「E 组」注释把 413 的错误码写成 `PAYLOAD_TOO_LARGE`，实测两侧都是 `REQUEST_TOO_LARGE`**（批次 V8b 收尾时顺带发现的**文档缺陷**，同 #254 那一类） | 出处逐条核过：Node `graph-builder/routes/vector-qa.js:87` 是 `fail("REQUEST_TOO_LARGE", "请求体超过 " + MAX_BODY_BYTES / 1024 / 1024 + " MB", 413)`（原文是 JS 模板串），Java `server/web/VectorQaRouteContext.java:72` 是 `VectorQaRouteException.fail("REQUEST_TOO_LARGE", …, 413)` ⇒ **两侧同一个 code**，`PAYLOAD_TOO_LARGE` 这个串**全工程不存在**（`grep -rn PAYLOAD_TOO_LARGE` 只命中那一行文档）。⚠ 危害不是「文档不好看」：E 组那段是 **V9 第①步 nginx 切换的施工图**，运维照它配**按 `code` 分流的告警/统计**就会**漏掉真的 413**（网关按 `PAYLOAD_TOO_LARGE` 建的规则永远不触发），而 413 恰恰是「`client_max_body_size` 配小了」这条最常见故障的**唯一信号**。⚠ 同一份文档的 §7.3 写的**是对的**（「复用既有码：413 `REQUEST_TOO_LARGE`」）⇒ 属于**同一份文档内两处口径互相打脸**，与 #272 ③ 同一形态。 | ① 把 E 组那条注释改成**「413 有两个来源、形状不同」**并写清 code：网关先拦下的是 nginx 自己的 HTML 413，应用层那一发才是 `{success:false,error:{code:'REQUEST_TOO_LARGE'}}`（20MB 上限在 `VectorQaRouteContext.body()` 里判，与 Node **同一个 code**）⇒ `client_max_body_size` 要 **≥20M**，否则网关那份会把应用层的壳顶掉；就地注明「原写 `PAYLOAD_TOO_LARGE` 是文档错」。② §7.6 另补一条**关停面**说明（V8b）：`TimeoutStopSec` 要 **> 10 s**（SIGTERM 等 5 s + 升级 SIGKILL 后再等 5 s；⚠ 两条队列都是**全局串行**的 ⇒ 同时至多**一个**计算子进程，**不是** 5 s × N），建议 **60**，否则 systemd 会在 hook 跑完之前把整个进程组 `SIGKILL` 掉 ⇒ 又变回孤儿；`kill -9` 打给父进程时 hook **不会跑**，靠子进程轮询父 PID 退（**2**）。⇒ **纪律**（同 #254）：**文档里出现的每一个字面量（错误码 / 文案 / 键名）都必须能被一条 `grep` 反查到源码**，「凭印象写 code」与「凭印象数表数」是同一个错。 |
| 275 | **三处文档缺陷据实修正（`V8b` 收尾时发现，都是历轮遗留、不是本轮新错）**：① `docs/05` 的「§4.4」是**死链**——该文档只有 §4.1 / §4.2，「父死子亡」那张进程表与三条实测偏差都在 **§5 的 D1**，而 `README`（2 处）/ `docs/00`（2 处）/ `docs/05` 自己（8 处）共 **12 处**引用全指着 §4.4；② `README` 的**工作量口径**与 `docs/05` §8.3 自相矛盾——§8.3 的合计行早已声明「≈41.5 那套推算基数**作废**、改以**逐批实测相加 ≈28.5 人日**（含 V8b 的 1）为准」，而 README 一处仍把 **≈41.5** 当现值、另一处把上一轮已判定「算术不自洽」的 **≈39.5** 当原估；③ README 规模块末尾那句「文档（README + `docs/` 6 份）**20373** 行」实测是 **20375** | ① 按 §4.4 翻不到任何内容 ⇒ 「父死子亡」这条决策与 V6/V8b 的三条实测偏差**查无实据**；⚠ 更糟的是 `V9-host-runbook.md` 上一轮已改指 §5 D1 ⇒ 手册与文档**互相打脸**；② 两套人日数并存且都没标作废 ⇒ 下一轮会继续拿作废的那套递推（#272 那六处账面错误正是这么来的）；③ 合计行是 in-place 替换、**不会自涨**，漏改就是永久错 | ① 12 处统一改成 **§5 D1**，且跨文档引用一律带文档名（README 写 `docs/05` §5 D1、`docs/00` 写 `05` §5 D1），免得与各自的 §5 撞号；② README 两处改成「原估 **≈41.5** 那套推算基数已作废 ⇒ **逐批实测相加 ≈28.5 人日**（见 `docs/05` §8.3 的合计行）」；③ 回填实测值 **20375**（⚠ 登记本行之后合计再 +1 ⇒ `README` 现值 **20376**），改完再 `cat README.md docs/*.md \| wc -l` 复核一遍。⇒ **纪律**（同 #254 / #272 / #274）：**章节号也是计数**——重排过标题就必须全仓 `grep` 一遍旧号；**「原估 / 实测」两套数并存时必须写明哪一套作废**。⚠ 同轮**刻意未动**两类：`.java` javadoc 里还有 **8 处** `§4.4`（其中 **7 处**明确指 `docs/05` 的 D1：`VectorQaWorkerMain:49` / `ForkedJvmVectorQaWorker:29,51` / `GraphBuilderServerConfiguration:388` / `VectorQaJobRegistry:1046` / `VectorQaMaintenance:28` / `VectorQaWorkerLauncher:12`；第 8 处 `VectorQaTexts:204`「规模表（§4.4，与 v0.1 §3.1 同口径）」目标另说）——改注释就得重跑全量 + 刷新 `/tmp/v8b/backup/` 的两份 md5，收益不抵风险；`docs/01` 与 `docs/03` 的 #160 那两处「§4.4」指的是 `docs/03` 自己的 §4.x，而 §4.4 是「`undefined` vs `null`」、`jsObjectKeys` 那条纪律并不落在任何 §4.x 里 ⇒ 真实目标不明，记为遗留 |
| 276 | **V8c 交付：Spring 注册路径面的双前缀 bug ⇒ 19 个端点在真机上全部 404，而 `1977 例全绿` 的门禁一声不响**（**V9 宿主机冒烟第①步撞出来的第一条真 bug**）：`VectorQaController` 类级 `@RequestMapping(VectorQaRouter.PREFIX)`（= `/api/vector-qa`）+ 方法级 `@RequestMapping({"/api/vector-qa", "/api/vector-qa/**"})` ⇒ Spring 把两级**拼接**成 `/api/vector-qa/api/vector-qa/**`（V7 交付时就带着，历 V7/V8/V8b 三轮全绿都没发现） | ① 真机 `GET /api/vector-qa/env` → **404 `ORG_GRAPH_ROUTE_NOT_FOUND`**、日志 `No mapping for GET /api/vector-qa/env`；打**双前缀** `/api/vector-qa/api/vector-qa/env` 反而命中 router（返回 `VECTOR_QA_NOT_FOUND`）⇒ 一度被误读成「这条前缀被指到 org-graph 的兜底控制器」，其实是**自己没注册上**（工程设了 `throw-exception-if-no-handler-found: true` + `add-mappings: false`，全工程只有那一个 404 壳）。② **逃逸路径**：L 段 **182** 例 golden 与 `VectorQaControllerTest` **8** 例驱动的都是**直接构造**的 `VectorQaHttpRequest`（喂给 `router.handle(...)`），**绕开了 Spring 的注册与派发**；`ServerConfigurationWiringTest` 只断 Bean 存在、不断路径 ⇒ 三层都照不到。③ 若 V9 直接切 nginx，vector-qa **全域不可用**，且故障现场极具误导性 | ① 方法级改成**相对**路径 `@RequestMapping({"", "/**"})`（`""` = 前缀本身，`"/**"` = 前缀下所有子路径），拼出来正好 `{"/api/vector-qa", "/api/vector-qa/**"}`；`VectorQaController` **104 → 119** 行（+15 全是类注释里「拼接不是覆盖」的警示段，含 V7 的错写法与逃逸原因）。② 新增 `VectorQaControllerMappingTest`（**6 例 / 341 行**，**Java-only**）钉住注册面：用 Spring 自己的 `RequestMappingInfo.combine` 拼两级注解并断言结果（`PathPatternParser` 与 `AntPathMatcher` 两种策略都钉）、真起 `RequestMappingHandlerMapping` 把 **19** 条端点逐个 `getHandler`、`OPTIONS` 三发（裸前缀 / `tasks` / 深路径）⇒ 204 + 三条 CORS 头 + 空体 + 无 `Content-Type`、裸前缀的 404 壳逐字是 `VECTOR_QA_NOT_FOUND`、前缀外 6 条一条都不吃。③ 反向验证 **4 处 → 4 RED**（`M01` 改回 V7 写法 6 红 / `M02` 去掉 `""` 1 红 / `M03` 降级 `/*` 3 红 / `M04` 删类级 2 红），无 GREEN、无 ⓒ/ⓓ ⇒ 累计 **1037 → 1041**；⚠ `M01` 跑时既有 8 例**全绿** ⇒ 逃逸路径当场坐实。④ 全工程扫同类错**只有这一处**（`OrgGraphController` 52 个与其余三个控制器的方法级都是相对路径）。⇒ **新立纪律**：**注册面也是被测面**——注解拼出来的路径必须有测试钉住，「直接构造入参」的对拍**永远**照不到 Spring 的派发（与 #271「测试面纪律」同族：那族讲断言要挂在出口，这条讲入口本身就是一段配置）。详见 **§3.41** |
| 277 | **跨域真预检在 Spring 侧是 403 `Invalid CORS request`，Node 侧是 204 + 三条 CORS 头 ⇒ 一条已知分歧**（V8c 写 `crossOriginPreflightNeverReachesDispatch` 时实测出来，**本轮刻意不修**）：spring-webmvc **6.1.14** 的 `AbstractHandlerMapping.getHandler` 遇到带 `Origin` + `Access-Control-Request-Method` 的请求会换成 `PreFlightHandler`，**并同时**用 `addInterceptor(0, …)` 把它插到拦截器**第 0 位** ⇒ `DispatcherServlet` 先跑它的 `preHandle` → `DefaultCorsProcessor.processRequest(config = null, …)` → `rejectRequest` ⇒ **403**；而 `PreFlightHandler.handleRequest` **本体是空方法**（`javap` 显示 `Code: 0: return`），我们的 `dispatch` 永远不会被调到 | ① Node 对同一发是 **204 + 三条 CORS 头**（`graph-builder/routes/vector-qa.js:973`；全仓只有 vector-qa 处理 `OPTIONS`，org-graph 没有），Java 侧那三条头只存在于 `VectorQaRouter.java:388`–`:390` ⇒ 跨域前端会被**浏览器**挡住（预检失败就不发真请求）。② 全工程**没有**任何 `CorsConfiguration` / `@CrossOrigin` ⇒ Spring 拿不到配置只能拒，这不是「配漏了」而是「刻意没配」。③ **影响面很窄**：**同源部署不受影响**（nginx 同时发前端 + 代理 `/api`，浏览器不发预检）、`curl -X OPTIONS`（不带 `Origin`）也不受影响 ⇒ 手册 §6 的冒烟第②步照过；**只有跨域前端会挂** | ① 本轮**登记 + 用测试钉住现状**（`crossOriginPreflightNeverReachesDispatch`：断言预检**到不了** `dispatch`、拿到 403，并断言同一发不带 `Origin` 时仍是 204 + 三条头）⇒ 将来谁改了装配，这条会立刻红。② 要**逐字节对齐 Node** 得开一个新批次（两条路都会动装配面 ⇒ `@Bean` **26** 与覆盖点 **24** 的账面要跟着改）：**推荐**加一个只拦 `/api/vector-qa/*` 的 `Filter`，在进 `DispatcherServlet` **之前**把预检写成 204 + 那三条头；另一条路是注册 `CorsConfiguration` 让 Spring 自己答，但那会是 **200** + 多出 `Vary` / `Access-Control-Max-Age`，**不是** Node 的形状 ⇒ 等于承认一条新分歧。③ **请用户确认前端是否同源**：同源就什么都不用做，跨域则按 ② 的第一条开批。⇒ **纪律**：**「Spring 的框架层会抢在 handler 前面答」也是一条语义差异**，与 §4 那些 JS↔Java 差异同级，必须登记、不能当成「配置问题」放过去（✅ **已由 V8d 关闭**：用户拍板同源部署，按上面 ② 的第一条路加了 `VectorQaOptionsFilter`，跨域真预检现在也是 204 + 三条头，见 **#279** 与 **§3.42**） |
| 278 | **三处「现值位置」的账面停在旧数（`V8c` 收尾门禁扫出来的历轮漏改，不是本轮新错）**：① `README.md` 的目录树把 server 测试类写成 **45**（`V8b` 加 `VectorQaMaintenanceTest`、`V8c` 加 `VectorQaControllerMappingTest` 之后应是 **47** ⇒ **整整错了一个批次**）；② `docs/04` §3 的 `mvn -B test` 命令注释写「core 133 个测试类 + server **46** 个测试类，共 **1977** 用例」（现值 server **47** / **1983**）；③ `docs/03` §1「三层验证」表的 L1 载体写「`core/src/test`（**115** 个）+ `server/src/test`（**40** 个）」（现值 **133** / **47**，是 Phase 3 那阵的数，错了约 **4** 个批次） | 三处都在**现值位置**而不是批次历史段落 ⇒ 照抄的人会以为工程只有 1977 例 / server 只有 45 个测试类。②最刺眼：它与**正下方 17 行**的「验证状态：**1983** 个用例全绿（**180** 个测试类：core **133** + server **47**）」**自相矛盾**——同一份文档里两个数打架。③错得最久也最隐蔽，因为它长在一张讲方法论的表里、谁都不会去核。⚠ 共同根因：**批次收尾只更新「批次段落 + 验证状态块」，而目录树 / 命令注释 / 方法论表这三类「不在手边」的现值位置没人扫** | ①`README.md:829` 的 45 → **47**；②`docs/04:163` → 「core 133 个测试类 + server **47** 个测试类，共 **1983** 用例」；③`docs/03:14` → 「（**133** 个）+（**47** 个）」（口径 = `surefire-reports` 里的**测试类**数，与全工程其它地方一致；⚠ 测试**文件**数是另一个口径：core **153** / server **63**（**V8d** 加 `VectorQaOptionsFilterTest` 之后是 **64**），两者别混）。⇒ **新立收尾纪律（补 #272 / #275）**：门禁里加一条「**扫现值位置**」——`grep -rn "个测试类\|共 [0-9]* 用例" README.md docs/*.md`，逐条判「现值还是历史」，凡现值一律与 `surefire-reports` 的复算值对齐（复算命令见 `01-module-mapping.md` 与本文 §1） |
| 279 | **V8d 交付：`OPTIONS` 在 Spring 那一层就被截胡 ⇒ 冒烟第②步拿到 `200 + Allow` 而不是契约的 `204 + 三条 CORS 头`，而 `1983 例全绿` 的门禁同样一声不响**（**V9 宿主机复验 V8c 时撞出来的第二条真 bug**；同发带 `Origin` 的真预检是 **403**）：spring-webmvc **6.1.14** 的 `RequestMethodsRequestCondition.getMatchingCondition` 对「**空** methods 列表 + `OPTIONS` + 非 ERROR 派发」硬编码**返回 null**（判不匹配）⇒ `RequestMappingInfoHandlerMapping.handleNoMatch` 把这一发交给 Spring 自己的 `HttpOptionsHandler`，`VectorQaController.dispatch` **一次都不跑** | ① **19 个端点里唯一一条与 golden 逐字对不上的线上行为**：契约是 `204` + `Access-Control-Allow-Origin:*` / `-Methods:GET, POST, PUT, DELETE, OPTIONS` / `-Headers:Content-Type` 三条且**无** `Content-Type`，实测是 `200` + `Allow: GET,HEAD,POST,PUT,PATCH,DELETE,OPTIONS` + `Accept-Patch:`。② **V8c 那条 `optionsResolvesToDispatchUnderTheSinglePrefix` 是假保险**：`getHandler` 对这一发返回的**也是** `HandlerMethod`（bean 换成 `HttpOptionsHandler`）⇒ 只断 `isInstanceOf(HandlerMethod.class)` 恒绿，绿了 V7/V8b/V8c **三轮**。③ 带 `Origin` + `Access-Control-Request-Method` 的**浏览器真预检**是 **403 `Invalid CORS request`**（#277）⇒ 跨域前端全挂。④ **逃逸原因与 #276 同族但更深一层**：`VectorQaControllerMappingTest` 的夹具只起 `RequestMappingHandlerMapping`、**没有** `DispatcherServlet` ⇒ 照得到「注册面」，照不到「Servlet 派发面」 | ① 新增 `server/web/VectorQaOptionsFilter`（**108 行**，`extends OncePerRequestFilter`），在进 `DispatcherServlet` **之前**把这一发交回 `VectorQaRouter`：**不抄一份头**（状态码与三条头全部来自 `router.handle` 的捕获结果）、**不读请求体**（`body` 恒 `null`，对位 Node 在 `parseBody` 之前就 `writeHead`）、**只拦这一条前缀**（`shouldNotFilter` 双重把关：方法必须是 `OPTIONS` + 路径 `underPrefix()`，判定与 router 同口径）、router 说不管就 `chain.doFilter` 交回宿主（= Node 的 `return false`）。② 装配成 `GraphBuilderServerConfiguration` 的**第 27 个** `@Bean @ConditionalOnMissingBean`（Bean 名 `vectorQaOptionsFilter` = 覆盖点，只依赖 `VectorQaRouter`）⇒ `@Bean` **26 → 27**、Bean 覆盖点 **24 → 25**、vector-qa 覆盖点 **7 → 8**。③ 两条「只改注解」的路都实测**不通**：不写 method 列表 = 被 `HttpOptionsHandler` 截胡；写全 method 列表**能**进 `dispatch`，但 `FrameworkServlet.doOptions` 会**补一条** `Allow: GET, HEAD, POST, PUT, DELETE, OPTIONS, TRACE, PATCH`（「响应里没有 `Allow` 就再跑一遍 `HttpServlet.doOptions`」）⇒ 违反「正好三条头」。⚠ 另排掉一个嫌疑：`WebMvcProperties.dispatchOptionsRequest` 缺省实测就是 `true`（`iconst_1`），不是这个开关。④ 新增 `VectorQaOptionsFilterTest`（**310 行 / 9 例**，Java-only）：前缀内四发 204 + `containsExactlyElementsOf` 三条头（含插入序）+ 空体 + 无 `Content-Type` + chain 0 次；**真预检同样 204**；六种别的方法与前缀外五发一律放行（`isSameAs`）；router 不管时交回 chain；1MB 体不缓冲；**真起 `DispatcherServlet`** 钉「没 Filter = 200 + Allow、`dispatch` 不跑」与「串上 Filter = 204 + 三条头、无 `Allow`/`Accept-Patch`」；反射钉第 27 个 `@Bean`。⑤ **修掉 V8c 那条假保险**：`optionsResolvesToDispatchUnderTheSinglePrefix` 改成先断 `getBeanType().getSimpleName()` == `"HttpOptionsHandler"`；`crossOriginPreflightNeverReachesDispatch` 从「钉已知分歧」改成「钉 Spring 那一层的原始行为 = Filter 被摘掉时的报警器」⇒ **#277 / `docs/05` §12 R10 关闭**。⑥ 反向验证 **8 处全 RED**（`/tmp/v8d/mutv8d.py`，`ran=31`，两轮、第二轮对最终源码）：`M04`（改 router 里那条头的值）**同时打穿三个测试类** ⇒ 坐实「委托而不是抄一份」；`M07`（`underPrefix` 放宽）**只有直断那颗钉子红**、循环那层照不到 ⇒ 「同一条性质要挂两个观测点」。累计 **1041 → 1049**（**1000 RED** + 35 ⓒ + 8 ⓓ + 5 消除 + 1 编译不过），「跑绿先怀疑夹具」仍 **156**。⑦ **零语料改动** ⇒ 三份 golden md5 逐字未变（连续第四个）；测试 **1983 → 1992 例 / 180 → 181 类**（server **47 → 48** 类、**584 → 593** 例）。⇒ **新立纪律**：**注册面对了 ≠ Servlet 派发面对了**——`@RequestMapping` 只决定「Spring 会不会把这一发交给你的方法」，框架自己还有一层默认应答（`OPTIONS` / CORS / `Allow`）会抢在 handler 前面；钉派发面必须**真起 `DispatcherServlet`**。⚠ 运维口径：宿主若**覆盖** `vectorQaOptionsFilter`，`OPTIONS` 会退回 **200 + `Allow`**（排查见 `04-integration-guide.md` §4 与 `../V9-host-runbook.md` §10）。详见 **§3.42** |
| 280 | **五处「现值位置」的账面停在 `V8c`（`V8d` 收尾门禁扫出来的*本轮*漏改，不是历轮遗留）**：① `docs/05` §8.1 那条长 bullet 的**中段**写「server 已落地**实测 5175 行**（V2b 的 6 个 716 + V6 的 3 个 705 + V7 的 **11** 个 **3754**）」（`V8d` 之后那组是 **12** 个 **3867** ⇒ server **5288**）；② 同段「**全域 vector-qa 合计实测 16580 行 / 51 个类**」（现值 **16693 行 / 52 个类**）；③ 同段「（实测 **5175** 是它的 **2.6×**）」；④ 同段「`web/` 那**五个**只为对拍而存在的类…合计 **437** 行」（`VectorQaController` 104 → 119（V8c）→ **124**（V8d 抽出 `urlOf`）⇒ **457**）；⑤ `README` 的 Phase 4 规模块写「+ **V7 的 11 个 3754 行**」 | ①②③④与**同一条 bullet 的开头**直接打架——开头已按 V8d 改成「主代码 **74160** 行 / **2.85×**」「那 **12** 个类的合计 …→ **4044**（= server 的 12 个类 **3867** + core 的 `VectorQaDetailRows` **177**）」，中段还停在 11 个 / 3754 / 5175 / 16580 / 51；⑤与它**上方 2 行**的「server 侧 **21** 个类 / **5288** 行」和**下方 12 行**的「上面**每一个合计数**都已按 V8d 之后的实测值回填」自相矛盾（716 + 705 + 3754 = **5175** ≠ **5288**）⇒ 照抄的人算不平这笔账。⚠ 根因与 #278 同族但**更隐蔽**：#278 那三处长在「目录树 / 命令注释 / 方法论表」，这一处长在**一条 40 行长 bullet 的中段**——收尾时手上改的是**同一条 bullet 的开头**（分子 / 分母 / 倍率），中段那几个「实测 N 行」不在视线里；⚠ 而且 #278 新立的那条门禁 `grep -rn "个测试类\|共 [0-9]* 用例"` **扫不到它们**（这几处不含这两个计数词） | ①`docs/05:1439` → 「实测 **5288** 行（… + V7 的那一组 **3867**（**V8d 起是 12 个类**）」；②`:1442` → 「**16693** 行 / **52** 个类」；③`:1444` → 「实测 **5288** 是它的 **2.6×**」；④`:1448` → 「合计 **457** 行」；⑤`README:2455` → 「+ **V7 的那一组 12 个 3867 行**」。⇒ **收尾纪律再补三条（补 #272 / #275 / #278）**：① 扫「现值位置」**不能只 grep 计数词**，**长 bullet 要整条读完**（开头改了、中段没改 = 自相矛盾）；② 门禁里那条**旧值清单** `grep` 每批都要把**上一批的现值**追加进去（本轮正是把 `5175`/`16580`/`51 个类`/`437 行` 加进清单才扫出来的）；③ 凡写下「**每一个合计数都已按 X 之后的实测值回填**」这类**全称断言**，收尾时必须**逐个把加法真加一遍**（`716 + 705 + 3867 = 5288`），别只改被点名的那几个数 |
| 281 | **V8e 交付：CSV 下载与 SSE 的 `Content-Type` 在真机 wire 上少一个空格（`text/csv;charset=utf-8` 而不是契约的 `text/csv; charset=utf-8`），而 `1992 例全绿` 的门禁一声不响**（**V9 宿主机复验 V8d 时撞出来的第三条真 bug**）：Tomcat 对 `Content-Type` 有**特例**——不把它当普通头存，而是先**解析**成 `contentInfo`（媒体类型 + charset 两段）、提交时再**重新序列化**写回头表 ⇒ 分号后那个空格被吃掉。⚠ **用户原本猜「源码用了 `setContentType`，改成 `setHeader/addHeader` 就能绕过」，这个猜想是错的**：源码本来就在走 `setHeader`，而探针实测（tomcat-embed-core **10.1.31**）**四条标准 API 全部归一化**（`setContentType` / `setHeader` / `addHeader` / 小写 `content-type` ⇒ `getContentType()` 一律 `text/csv;charset=utf-8`，而且此刻 `MimeHeaders` 里**根本没有**这个头、`getHeader("Content-Type")` 返回 `null`）；输入侧变体（`charset =utf-8` / `charset= utf-8` / `CharSet` / 加引号 / 尾空格 / `text/csv ;` / 重复 charset）**一个都救不回来**，唯一原样保留的是 charset 参数**不被识别**的情况 ⇒ **纯 Servlet API 表达不出带空格的字面量**。Node 侧 `routes/vector-qa.js:829`（export）与 `:841`（matrix）都是 `res.writeHead(200, {'Content-Type': 'text/csv; charset=utf-8', …})` ⇒ 逐字上 wire | ① **既有测试全跑在 `MockHttpServletResponse` 上，而 Mock 不归一化** ⇒ 字面量在单测里「看起来一直是对的」，golden 对拍驱动的是**直接构造**的 `VectorQaHttpRequest`、比的是**捕获层**的头 ⇒ 两面都照不到容器那一次重新序列化；② 影响**三处**：vector-qa 的 CSV 下载（`checks.js:975`–`1026` 那个导出面）与相似度矩阵下载、以及 org-graph 的 SSE（`AuditStreamController` 的 `text/event-stream; charset=utf-8`，批次 3E-2，**同一批人从没验过它的 wire**）；③ 按 RFC 9110 的 OWS 规则两者**语义等价**，所以浏览器与 `curl` 都不报错 ⇒ 只有**逐字对拍**才会红，是「对得上语义、对不上字节」那一类最贵的偏差；④ `GraphBuilderToolsController` 的 `application/json; charset=utf-8`（`POST /api/graph-builder/tools/node-review`）是**同族第四处**，走 `ResponseEntity` ⇒ 本轮**刻意没修**，而且它那条 javadoc 原本写着「既然能一字不差就一字不差」——**这句在真机上是假的** | 新增 `server/web/ContentTypeWriter`（**155 行**，**全程反射、不 import 任何 `org.apache.catalina.*`**）：① 标准 `setHeader`（charset 照常登记，`getCharacterEncoding()` 不失真）；② 字面量与 `getContentType()` 逐字相同就**短路**返回（JSON 那条与**全部 Mock 场景** ⇒ 零行为变化）；③ 否则剥 `ServletResponseWrapper` 链 → `ResponseFacade#response`（反射那个 `protected` 字段）→ `getCoyoteResponse()` → `getMimeHeaders()`，**先 `setContentType(null)`** 清空两侧 `contentInfo`、再 `setValue("Content-Type").setString(字面量)`。⚠ 「清 `contentInfo`」**不能省**：`Http11Processor.prepareResponse`（字节码偏移 **223–243**）是「`coyote.getContentType() != null` 就 `mimeHeaders.setValue(...)`」而 `setValue` 是**覆盖** ⇒ 只补写头表会被盖回去（探针第 ④ 组实证）。反射任一步失败**静默降级**成「保留容器归一化后的值」——绝不让响应少一个头。接入 `VectorQaController.write`（`equalsIgnoreCase` 认键）与 `AuditStreamController`；回归钉是 `ContentTypeWriterTest`（**9 例 / 317 行**，真 connector `Response` + `ResponseFacade` **不绑端口**，按 `prepareResponse` 的规则投影出「wire 值」再断言，含**根因对照组**「只用 `setHeader` ⇒ 少空格」）。⇒ **新立纪律：wire 面 ≠ 容器 API 面**，钉 wire 必须搭一层**真容器对象**。详见 **§3.43** |
| 282 | **V8e 交付：优雅关停的行为全对，但那行「`[vector-qa] 关停：已取消在跑/排队作业 1 个`」在真机 stdout 里凭空消失、整个日志文件无任何 shutdown 痕迹**（**V9 宿主机跑手册 §5.1 时撞出来的第四条真 bug**）：`VectorQaLogSink.SYSTEM` 走 `System.Logger`，而 JDK 的 `System.Logger` 由 `sun.util.logging.internal.LoggingProviderImpl$JULWrapper` 实现（`ServiceLoader.load(System.LoggerFinder.class)` 实测**为空** ⇒ 用的就是 JDK 内建那个）⇒ **两跳** `System.Logger → JUL → SLF4JBridgeHandler → logback`；而 `java.util.logging.LogManager` **自己**注册了关停钩子（`LogManager$Cleaner`），JVM 关停时它先 `reset()` 掉**所有** JUL handler ⇒ **桥被拆**。⚠ **用户原本猜「logback 没注册 shutdownHook ⇒ 关停日志没 flush，或走了别的 appender」，这个猜想也是错的**：探针实测（run1/2/3 各 3 次 + run4/5 各 2 次，**全部一致 ⇒ 不是竞态偶发**）运行期 JUL 根 handler 是 `1[org.slf4j.bridge.SLF4JBridgeHandler]`、**关停时刻变成 `0[]`**，同一时刻**直接走 SLF4J 的那条每次都落盘**（`vector-qa-shutdown` 与 `SpringApplicationShutdownHook` 两个线程都落），`logging.register-shutdown-hook` 两种取值下结论**相同** | ① 关停路径上的 `System.Logger` 日志**一个字都不落**，而两条关停路径（我们自己的 hook 与 Spring 的 `destroyMethod`）在关停时刻 `jul` 都是 `0[]` ⇒ **两条路都会丢**；② 现象极难归因：**行为全对**（12 s 内父子全退、盘上 `cancelled` + `已取消` + 无 `pid` 键、子进程消失）只有日志缺失，看日志的人会以为「hook 没跑」而实际上跑了；③ 手册 **§5.1 的验收判据之一就是这行日志** ⇒ 判据本身失效；④ **既有测试照不到**：`VectorQaMaintenanceTest` 与对拍侧**全都把 sink 换成收集器**，「走哪个日志框架、关停时能不能落盘」一例都没经过；⑤ 这是一条**通用陷阱**，不止 vector-qa：任何在关停路径上用 `System.Logger`（或 JUL）的代码都会静默丢日志 | `VectorQaLogSink.SYSTEM` 从 `System.Logger` 换成 **SLF4J** `LoggerFactory.getLogger`（`VectorQaLogSink` **60 → 84** 行），**logger 名保持 `com.graphbuilder.server.vectorqa` 这个字面量**（刻意不是类名：它对齐 Node 侧 `console.log('[vector-qa]', …)` 的**子系统**，而 vector-qa 的日志分散在 service / web 两个包的多个类里）⇒ 运行期输出形状与 `logging.level.com.graphbuilder` 的过滤逐字不变、宿主按名字配的 appender 也不用改。⚠ **core 侧的 `System.Logger` 一律不动**（core 零第三方依赖这条线要守）；其它 server 类（`AuditStreamService` / `DeployService` / `SshTunnels` / `MinaSshTunnelTransport`）也用 `System.Logger` 但都**不在关停路径**上 ⇒ 刻意不动。回归钉是 `VectorQaLogSinkTest`（**4 例 / 149 行**）：logback `ListAppender` 挂在**字面量**名上，根因那颗把 JUL 根 handler **全摘掉**复现关停时刻（`@AfterEach` 逐个装回去，别把同 JVM 后面的测试弄哑）⇒ 旧实现必红；另钉 `{}` / `{0}` 逐字透传与 `stackTraceOf` 的第一行形状。装配面另有交叉钉：`ServerConfigurationWiringTest` 断 `registry.logSink()` **`isSameAs(VectorQaLogSink.SYSTEM)`**。⇒ **新立纪律：关停路径上别用 `System.Logger`**。详见 **§3.44** |
| 283 | **一处「现值位置」的账面停在 `V8c`（`V8e` 收尾门禁扫出来的 **V8d** 漏改，不是本轮新错）**：`README.md` 目录树里 `config/` 那行写「**26** 个 `@Bean`」，而 **V8d** 已经加了第 **27** 个（`vectorQaOptionsFilter`）⇒ 同一份 `README` 的 V8d 段落里明写「第 **27** 个 `@Bean`」、`docs/03` §3.42 的账面也写「`@Bean` 装配总数 **26 → 27**」⇒ **自相矛盾**。⚠ 根因与 **#278 / #280** 同族（目录树 / 命令注释 / 方法论表这三类最容易漏），但**这一处更刁**：#280 立的三条纪律里第 ② 条要求「旧值清单每批把上一批的现值追加进去」，而 `26` 这个数**从来没进过任何清单**（它上一次被改是 V7，此后三批都写「`@Bean` 总数不变」⇒ 谁都没去 `grep` 它一眼） | 只影响文档，**不影响代码**（`@Bean` 实际就是 **27** 个，`grep -c "@Bean" GraphBuilderServerConfiguration.java` = 27）。但它是**给宿主看的集成说明**里的一句错话：宿主按「26 个覆盖点」去核对会少数一个，而少数的那个恰好是 V8d 新加的 `vectorQaOptionsFilter`（覆盖它 = 换掉平台的统一 CORS 网关），排查成本不低 | 已据实改成 **27**。⇒ **收尾纪律再补一条（补 #280 的三条）**：写下「`@Bean` 总数**不变**」这类**否定式全称断言**时，收尾必须**真 `grep -c` 一遍**再写——「不变」也是一个需要验证的**数值主张**，而且它比「变成 N」更容易被跳过，因为手上没有需要改的数 |
| 284 | **V8f 交付：真机 SIGTERM 时那行「`[vector-qa] 关停：已取消在跑/排队作业 1 个`」打了**两行**（同一毫秒、线程名分别是 `[tor-qa-shutdown]` 与 `[ionShutdownHook]`），而 `1992 例全绿`（含 V8b 那 9 例）一声不响**（**V9 宿主机复验 V8e 时撞出来的第五条真 bug**；⚠ 这次**用户的猜测是对的**——确实是两条路径都触发了取消 + 日志）：`VectorQaMaintenance` 有**两条**关停路径——`start()` 装的 JVM shutdown hook（`vector-qa-shutdown`）与 Spring 的 `@Bean(initMethod = "start", destroyMethod = "stop")`，真机 SIGTERM 下 `SpringApplicationShutdownHook` 正在关上下文 ⇒ 两路**同一毫秒并发**；而 `VectorQaJobRegistry.cancelTaskWork(taskId, false)` 对**活跃**运行只置 `cancelled` 标志、**不清** `runActive`（清它是 waiter 线程在子进程退出**之后**的事）⇒ 两路**都**数到同一个作业、各返回 1、各打一行、各发一发 `terminate()`、各等一轮 `KILL_WAIT_MILLIS`（5 s）。⚠ **V8b 当时写下并写进 javadoc 的那条不变式是假的**：「`cancelAllInFlight()` 天然幂等——第一路收完之后队列已空、`runActive` 已清 ⇒ 第二路返回 0、连日志都不打」**只在顺序调用时成立**；旧测试 `hookAndDestroyPathDoNotCancelTwice` 钉的正是**顺序**交错 ⇒ 与 **#276 / #279 / #281 / #282 同一族**逃逸：「测试钉住一个交错，真机跑另一个交错」。向量化那一侧是**同一个形状**（`cancelTaskWork` 对活跃 embed 也只置标志、不清 `embedActive`） | ① 手册 **§5.1 的验收判据是「一行」** ⇒ 判据当场失效（真机是两行）；② SIGTERM 与 5 s 等待**各来一遍** ⇒ **关停墙钟可能翻倍**，而 `TimeoutStopSec > 10 s` 那个运维口径是按**一轮**算的；③ 取消本身**幂等** ⇒ 盘上照样 `cancelled`、子进程照样收干净、**行为无害**——所以三轮全绿 + 一次真机 §5.1「✅」都没拦住它，只有**日志行数**露了馅；④ 那条假不变式**写在 javadoc 里** ⇒ 后面接手的人会照着它推理，比没有注释更危险；⑤ **既有 9 例照不到**：唯一那颗「两路撞车」的用例是**顺序**调的（`shutdownHook().run()` 跑完再 `stop()`） | 在 `VectorQaJobRegistry` 里做**逐 job 认领**：`EmbedJob` / `RunJob` 各加一个 `volatile boolean shutdownClaimed`，`cancelAllInFlight()` 在 `lock` 里逐 job 认领——**认领到的才取消、才等 `exited` 闩、才计数**，没认领到的**立刻返回 0**（于是调用方 `cancelled > 0` 那个判定让日志只打一行）⇒ `VectorQaJobRegistry` **1202 → 1265**、`VectorQaMaintenance` **178 → 188**（两处假 javadoc **据实纠正**）。⚠ **刻意不做「只取消一次」的一次性闸门**：闸门会留下 V8b 早就点出的那个洞（两路之间**新排进来**的作业永远没人取消），而认领挂在 **job 对象**上 ⇒ 新作业是新对象、标志天然 `false`、后到那一路照样认领，`stop()` → `start()` 之后同理；唯一还会双计数的窄口是「**同一个** `taskId` 在两路之间又排进一个**新**作业」，那时多打一行是**据实**的（已写进 javadoc）。⚠ 新增私有 `releaseClaims(...)`：**只在半途抛 `RuntimeException` 时**回滚认领（认领了却没真取消 ⇒ 把机会还给另一路，双保险不能少一重）。⚠ `VectorQaMaintenance.cancelInFlight()` **仍不走 `synchronized`**：抢 `this` 的监视器会让后到那一路**阻塞着**等前一路把 5 s + 5 s 走完 ⇒ 墙钟翻倍，**别改成 `synchronized`「顺手去重」**。⚠ `cancelTaskWork` **一行未动**（它是 golden 对拍面，`routes/vector-qa.js:552`），而 `cancelAllInFlight()` **零 golden 覆盖**（Node 侧无对位物）⇒ **零语料改动**。回归钉是 `VectorQaMaintenanceTest` **9 → 11 例**（**零新增测试类**）：`hookAndDestroyPathRacingCancelOnlyOnce`（`CyclicBarrier` 让两路**同一毫秒**放闸 + `launcher.ignoreSigterm = true` 让 `runActive` **挂住** ⇒ **确定性**复现真机交错；断 `signals` `containsExactly("SIGTERM","SIGKILL")`、日志 `containsExactly` **一行**、盘上 `cancelled`、活跃位已清）与 `racingPathsClaimAnInFlightEmbeddingJobOnlyOnce`（embed 侧同款 = **第二个观测点**）。反向验证 **6 处 → 5 RED + 1 ⓒ**（`M04` 去掉 `releaseClaims` 的回滚 = **无观测点**：要让 `cancelTaskWork` 抛得往 store 做故障注入，而沙箱是 **root**、`chmod` 那套失效）；⚠ `M01`（去掉 embed 侧认领）**第一版也是 GREEN** ⇒ 按「GREEN 先怀疑测试面选窄」补上那颗钉子才转红。⇒ **新立纪律：并发面也是被测面**——双路径/多线程的**互斥**不能用**顺序**调用钉。详见 **§3.45** |
| 285 | **一处「现值位置」的账面停在 `V8d`（`V8f` 收尾门禁扫出来的 **V8e** 漏改，不是本轮新错）**：`docs/03-parity-testing.md:14`（§1 三层验证表的 **L1 载体**那一行）写「`graph-builder-core/src/test`（**133** 个）+ `graph-builder-server/src/test`（**48** 个）」，而 **V8e** 新增了 `ContentTypeWriterTest` + `VectorQaLogSinkTest` 两个类 ⇒ 应是 **50**。⚠ 与 **#278** 是**同一处第二次漏改**（#278 当时把这一行从 `115 / 40` 改成 `133 / 47`），而且 #278 立的那条门禁 `grep -rn "个测试类\|共 [0-9]* 用例"` **扫不到它**——这一行写的是「（**48** 个）」，**不带单位** | 只影响文档、**不影响代码**（surefire 复算 server 就是 **50** 个测试类）。但 §1 那张表是**方法论的入口**：接手的人照它核对会以为「server 少两个类没跑」；而且**同一份文件**正下方 14 行的验证状态块写的是 `server **50** 类 / **608** 用例` ⇒ **自相矛盾**（与 #278 里 `docs/04:163` 那个形状同族） | 已据实改成 **50**。⇒ **收尾纪律再补一条（补 #278 / #280 / #283 那几条）**：现值位置的扫描**不能只靠带单位的计数词 `grep`**，「**（NN 个）**」这种**不带单位**的写法要一起扫；更省事的办法是每批把 §1 那张表的**两个数**直接按 surefire 复算值回填一遍——它只有两个数，成本远低于漏改一次的排查 |
| 286 | **V8g 交付：`cancelAllInFlight()` 的取消循环在**锁外**按 `taskId` 逐个跑，取消活跃运行会让 waiter 走 `finishRun` → `runActive = null` → **`pumpRuns()`**，把**排队那条提起来并真启动子进程**；第二轮 `cancelTaskWork` 若恰好在 `job.child` 还没赋值那一刻看到它 ⇒ 置了 `cancelled` 却**一发 `terminate()` 都发不出去**。而 `1992 例` / `2007 例` 全绿**一声不响**——V8b 那颗 `stopCancelsQueuedRunsAtOnceAndNeverLaunchesThem` **本来就冲着这个性质写**（断言「排队的作业不会被顺手启动」），只是窗口只有几微秒 ⇒ 沙箱实测约 **1/11** 才撞上（**V8f 收尾自证时撞出来的间歇性失败**：`expected: "cancelled" but was: "queued"`、整例 **10.04 s**；单跑那 1 例 **0.379 s 全绿**、整类连跑 **10 次全绿**、三份源码与 V8f 收尾时**逐字节相同**（md5 与 mtime 都对得上）⇒ 不是本轮引入、是**一直存在**的竞态） | ① 关停期间**白起一个计算子进程**（真机上父进程正在退 ⇒ 它成了孤儿，只能靠 `V6` 那个「worker 轮询父 PID」的看门狗 ≤3 s 自退）；② 盘上那条运行**永远停在 `queued`**（要等下次启动的 `StartupReconciler` 才收敛成 `interrupted` = 手册 **§5.3** 判据的**误触发**）；③ 测试里 `tearDown` 的 `awaitIdle` 空转满 **10 s**。⚠ **不影响 golden**：Node 单线程 ⇒ 那个循环**天生原子**，这一面**没有对位物**（同 V8b / V8f）⇒ 零 golden 覆盖、零语料改动。 | 把**认领 + 取消**并进**同一次** `synchronized (lock)`（`lock` 可重入；段内无任何等闩动作 ⇒ 不自锁），waiter 于是卡在 `finishRun` 的 `synchronized(lock)` 上、`pumpRuns()` 只会看到**已清空**的队列；等子进程退出那段（`await(active.exited, …)` + 升级 SIGKILL）**刻意留在锁外**（挪进去就是自锁，变异 `G02` 实测 **5 红 / 整类 81.32 s**）⇒ `VectorQaJobRegistry` **1265 → 1280**。新钉 `cancellingTheActiveRunMustNotPumpTheQueuedOne` 给假启动器加 `signalDelayMillis`（发完信号后卡在调用方线程里 400 ms）把窗口放大成**必然命中**（修前确定性 RED、修后确定性 GREEN），`VectorQaMaintenanceTest` **11 → 12 例 / 541 → 580 行**、反向验证 **4 处 → 3 RED + 1 ⓒ**（累计 **1067 → 1071**）。⇒ **新立纪律：间歇性失败一律当缺陷查到底、不许靠复跑洗绿**（「复跑十次全绿」恰恰是窄窗口真竞态的特征）；钉法 = 给假协作者加**延时旋钮**。详见 **§3.46** |
| 287 | **一处「现值位置」的期望值写错、且从未实测过（`V8g` 收尾门禁扫出来的 **V8f** 新错，不是漏改）**：`../../HANDOFF-graph-builder-java.md` §0 的自证命令块里，`cat README.md docs/*.md \| wc -l` 那条注着「期望 **22314**」，而**同一份文件**下面两处（§0 的对账基线块与 §7 的常用计数命令）写的都是 **21992** ⇒ **自相矛盾**；22314 既不是 `V8f` 收尾时的实测值（实测 **21992**）、也不是任何一批的历史值，是**按「上一批 +Δ」推算出来的**。⚠ 与 **#283 / #285** 同族（「现值位置的账面停更 / 写错」），但**性质更坏一档**：#285 是漏改（旧值本身曾经对过），本条是**从来没对过**。⚠ `HANDOFF` 刻意不在 `docs/` 里 ⇒ 不进 `tblcheck`、也不在 #278 那条 `grep -rn "个测试类\|共 [0-9]* 用例"` 的扫描面里，所以**七份文档的门禁一条都扫不到它** | ① 接手的人照 §0 自证时，这一条**必然对不上**（实测 21992 ≠ 期望 22314），而 §0 的标题恰恰是「**先自证，不要相信本文的数字**」⇒ 第一道门禁就给出假信号，会让人怀疑「是不是工作区被动过」而白查一轮；② 更坏的情况是**反过来相信那个错值**、去「修」本来正确的 `README`（把 21992 改成 22314）⇒ 一处错值污染两处；③ 本文 §0 那条 grep「旧值清单」也因为**同一轮漏追加**（`V8f` 的现值一个都没进那条 grep）而少扫一批 | 据实改成**本轮实测值**（`V8g` 收尾 = **22310**，⚠ 含本条台账自己那 1 行），并把 §0 的两处与 §7 的一处统一到同一个数。⇒ **纪律再补一条**：**写进文档的期望值必须是本轮真跑出来的**，不许「按上一批 +Δ 推算」——`README` 规模块末尾那句「文档 …N 行」与 `cat README.md docs/*.md \| wc -l` 是**同一个不动点**（只改数字不改行数），所以两边必须**同时**回填、且**回填后再跑一次**确认相等。⚠ 顺手把 `V8f` 那批的现值（`2007` / `608` / `74442` / `18404` / `74163` / `24262` / `5555` / `16960` / `4134` / `4311` / `1265` / `541` / `1067` / `21992` / `46260269` 等）补进 §0 那条「旧值清单」grep |
| 288 | **V8h 交付：关停那行日志在真机 `SIGTERM` 下变成 **0 行**（行为面全对：12 s 内父子全退、盘上 `cancelled`+已取消+无 `pid` 键、零孤儿、重启 reconcile 正常），而且**整个关停阶段无任何日志输出**；用户的两条猜测（「日志路径没走到」/「logback 没 flush」）**都被实证否证** | 手册 §5.1 的验收判据之一（那行 `grep -c` 应为 **1**）**无法通过**；运维在真机上**看不到「关停时取消了几个作业」**，只能靠盘上终态反推；≤ `V8e` 时这行是**能**落盘的（当时是同一毫秒的**两行**）⇒ 是 `V8f` 引入的**回归** | **根因**：`logging.register-shutdown-hook` 缺省 **true** ⇒ `LogbackLoggingSystem.getShutdownHandler()`（= `LoggerContext.stop()`）被挂进 `SpringApplicationShutdownHook`，而那个 hook 是**三步顺序**的（① `closeAndWait` 关上下文 → ② … → ③ 停日志系统）；`V8f` 的逐 job 认领让 hook 那一路**几乎总是先抢到**作业 ⇒ `destroyMethod=stop` 数到 `0`、**毫秒级返回** ⇒ `context.close()` 立刻走完 ⇒ logback 先死；而 hook 那一路要等满 `KILL_WAIT` 才写日志 ⇒ **写进死 appender**。⚠ `V8e` 时看得见是因为两路各跑完整一轮、`stop()` 把 `context.close()` **阻塞了 ~10 s**：`V8f` 修掉「两行」时**顺手拆掉了这个副作用**。**证据**：`javap -p -c` 三连（缺省值 / handler = `LoggerContext.stop()` / `run()` 三次顺序 `forEach`、`closeAndWait` 同步且 `TIMEOUT = 10 min`）+ 沙箱内**真 JVM + 真 `SIGTERM`** 探针 `r1`：stdout `grep -c` = **0**、而旁路 trace 里 `logSink.info CALLED` **明明发生了**。**修法**：把那个副作用**升格成显式契约**——`VectorQaMaintenance` 加「**关停轮次闩**」（`roundLock` + `roundLatch`）：**后到那一路必须 join 先到那一路的完整一轮（含日志语句本身）才返回**；`enterRound()` **先换闩再 await**、`exitRound()` 的 `countDown` **刻意放在日志之后**、join **有上界** `ROUND_JOIN_MILLIS = KILL_WAIT_MILLIS * 2 + 1000` ≈ **11 s** ≪ Spring 的 10 分钟、join 之后**仍跑自己那一遍**（不重新打开 `V8f` 那个闸门洞）；`cancelInFlight()` 仍**不 `synchronized`**、`roundLock` 段内**绝不 await** ⇒ 无死锁。`VectorQaJobRegistry` **一行未改**（md5 仍 `e5edf72c…`）⇒ `V8g` 的锁边界全保持；**零语料改动**（连续第**八**个）、三份 md5 逐字未变。**钉子**：`VectorQaMaintenanceTest` **12 → 13 例**（零新增测试类，新钉 `theLatePathMustNotReturnBeforeTheShutdownLogLineIsWritten` 断的是**顺序**性质：`stop()` 返回的**那一刻**那行已在盘上；修前确定性 RED，`stop()` **0.023 s** 就返回了）；反向验证**新增 5 处 → 3 RED + 1 ⓒ + 1 ⓓ**，另**重跑前批 7 处**（`H06`/`G01`/`M03r`/`M05r`/`G02r` 仍 RED；⚠ `G03`（run 侧认领）与 `M02r`（不等认领一律等活跃运行）**由 RED 转 GREEN ⇒ 登记「变异面已消除」**：join 把两轮**串行化**后，第二轮进来时 `runActive` 已被 waiter 清掉、子进程早已退出 ⇒ 那两个变异体**没有可观测差别**；⚠ 认领**仍承重**（join 超界 / 子进程连 `SIGKILL` 都不理时），但钉它要花 10 s 且与 11 s 上界只差 1 s ⇒ 会引入间歇性，**刻意不加**；embed 侧认领 `H06` 仍**确定性 RED**）；累计 **1071 → 1078 处**、「跑绿先怀疑夹具」**159 → 164**。⇒ **新立纪律两条**：① **「日志能不能落盘」是发生顺序问题、不是门面选择问题**（`V8e` 换到 SLF4J 只保证「有人接」，不保证「接的时候还活着」）；② **给重复副作用去重时，先查它是不是顺带承担着另一个隐性职责**。详见 §3.47、`05-vector-qa-migration-plan.md` §7.2 末段与 `04-integration-guide.md` §5.6 第五条陷阱 |
| 289 | **一处「现值位置」的账面停在 `V8f`（`V8h` 收尾门禁扫出来的：表头那一处是 **V8h** 漏改、末尾例数链断在 V8f 是 **V8g** 起的漏改，⚠ 都不是本轮新错）**：`README.md:563`（`mvn -B test` 那张状态表的 **server 行**）表头仍写「**78** 主类 / **50** 测试类 / **609** 用例」，而 V8h 实测是 **610**；**同一格**末尾那条 `NodeParityTest` 例数链停在「→ V8f 的 **608**」，**V8g 的 609 与 V8h 的 610 两级都没接上**。⚠ 与 **#278 / #280 / #283 / #285 / #287** 同族（「现值位置账面停更」），但⚠ **这一处门禁本身是命中了的**：`609` 正是本轮追加进「旧值清单」`grep` 的 V8g 现值之一，那条 grep **确实打到了这一行**，却因为「同一个数字在 `docs/05` §9 的 V8g 行里是历史句」而被**整条放过** | 状态表是「当前验证结论」的**权威面**，停更 ⇒ 接手的人按 `609` 复算会把**多出的一例当成回归**；例数链断在 V8f ⇒ 看不出 V8g / V8h 各净增 **1** 例（两批都是「零新增测试类、+1 例」，那条链正是它们唯一的逐批账面证据）。⚠ 而且 #278 立的那条 `grep -rn "个测试类\|共 [0-9]* 用例"` **扫不到这一行**（它写的是「**609** 用例」，既不带「个测试类」也不带「共 … 用例」）⇒ 与 #285 同一个盲区 | ① 表头据实改 **610**；② 例数链补上「→ V8g 的 **609** → V8h 的 **610**」。⇒ **纪律再补一条**：旧值清单 `grep` **命中之后逐条判「现值还是历史」时，判据必须是「这一格 / 这一行本身是不是当前结论」**，⚠ 不能因为同一个数字在**别处**是历史句就把整条命中放过（`609` 在 `docs/05` §9 的 V8g 行里是历史、在 README 状态表表头里是**现值**）。⚠ 扫描口径随之扩大：`mvn -B test` 状态表的**表头计数**与**末尾例数链**每批都要复算（`grep -n "主类 / \*\*[0-9]*\*\* 测试类" README.md`），与 #285 那条「不带单位的（NN 个）也要扫」合成一条 |
| 290 | **上游同步：Node `7a12af5`（部署预演复用基线连接读 DeployMeta）未移植**——Java 侧预演只读 L1 本地清单，会把「库内清单可用」误报成「图库元数据不可用」；同时 `DeployMeta` 是 `CUSTOMIZE_STRING` 主键策略，旧 Gremlin `addV('DeployMeta')` 缺 `T.id` ⇒ HugeGraph 直接报错、清单永远写不进去（Node 本轮同修） | ① 预演（`GET /deploy-preview`）与真实部署（`POST /deploy-graph`）的清单判定不一致：前者永远 `manifest_missing` / `file`，后者 `graph`；② HugeGraph 目标下**清单写入必失败**，只是被 `writeDeployManifest` 降级成告警 ⇒ 线上一直静默无清单 | ① `DeployManifest.HUGEGRAPH_WRITE_META` 的 `addV` 补 `.property(T.id, k)`；② `ReadArgs` 增加「预置 L2 原文」语义（`presetPresent` + `presetGraphPayload`，null 表示读过但没有），预演把基线连接里读到的 payload 预置进来；③ `ServerBaselineReader.Context` 增加 `manifestKey`，HugeGraph 分支借 `BaselineSource.rawClient()` 同连接读清单、Neo4j 分支把 `metaKey` 透传 `readGraphState`（`opts` 键序 `uri,user,password,graphId,metaKey`）；读失败仅告警、不阻断基线（与 Node 同口径）；④ `DeployService` 预演把 `manifestKey` 与 `baseManifestPayload` 一起传入。⚠ **golden F 段仍停在 `e8b640e` 的 4 次 Gremlin**：假 `BaselineSource` 的 `rawClient()` 返回 null ⇒ 不产生第 5 次元数据查询，且生成器已删、golden 冻结 ⇒ 本轮只加**非 golden** 单测（预置三态 + `metaKey` 透传），真实 HugeGraph 元数据回读仅由代码路径保证。⚠ **补记（P0 收尾时全量 `mvn test` 暴露）**：`graphbackend-golden.json` 的 `hgDeploy` 六处 `addV('DeployMeta')` 已补 `property(T.id, k)`、`neo4jDeploy.readGraphState*` 三例补 `"manifestPayload": null`（`readGraphStateFatal` 无 `result`，不动）；改前 `HugeGraphBackendTest` / `Neo4jBackendDeployTest` 共 7 例 RED，改后全绿 |
| 291 | **P2 静态路由缺口**：Node `server.js` 托管 `/docs/*`（仓内 `docs/`）、`/tools/*`（`web/public/tools`，不依赖 dist 构建）、`/favicon.ico` 固定 204；Java 只托管 `web/dist` ⇒ ① `/docs/*` 落到 SPA 回落或 404；② 未构建前端时 `/tools/*` 完全不可用（Node 可直接打开工具页）；③ `/favicon.ico` 走静态资源 404 | 运行期文档页与独立工具页失效，属于「有页面入口、打不开」的可见缺口 | `GraphBuilderProperties.Web` 增加 `docsDir` / `toolsDir`（`application.yml` 默认 `DOCS_DIR:docs`、`TOOLS_DIR:web/public/tools`），`WebStaticConfiguration` 在 `/**` 之前分别注册 `/docs/**`、`/tools/**` 资源 handler（`DirectoryIndexResolver` 负责目录 → `index.html`，`PathResourceResolver` 负责穿越防护）；新增 `StaticExtrasController#favicon` 返回 204。⚠ **已知偏离**（登记、不再追平）：路径穿越在 Java 侧由 Spring 返回 **404**（Node 是 403 `FORBIDDEN`）；`/tools/*` 的未命中 404 体不带 `path` 字段。两者都属于「错误面文案」，不影响正常访问 |
| 292 | **P3 路径参数正则未复刻**：Node 资产路由用 `([a-z0-9-]+)` 约束 `assetId` / `version` / 请求 id，非法字符**在路由层就不匹配** ⇒ 404 `ORG_GRAPH_ROUTE_NOT_FOUND`；Java 用裸 `{assetId}` ⇒ 会进入业务层后返回 `ORG_GRAPH_ASSET_NOT_FOUND` / `ORG_GRAPH_VERSION_NOT_FOUND`，同一请求两种错误码 | 契约层面可观测的差异（前端只在极端输入下才会遇到，但 golden 之外的错误码对拍会红） | 给 `OrgGraphController` 全部资产类映射加正则：`{assetId:[a-z0-9-]+}`、`{version:[a-z0-9-]+}`、`{requestId:[a-z0-9-]+}`；非法字符落到 `/**` 兜底 ⇒ 404 `ORG_GRAPH_ROUTE_NOT_FOUND`（与 Node 一致）。`{nodeId}` 保持单段匹配（Spring 默认不跨 `/`，与 Node 的 `[^/]+` 等价） |

